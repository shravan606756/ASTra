package com.shravan.jcode_intelligence.cli.client;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import com.shravan.jcode_intelligence.dto.request.EnrichRequest;
import com.shravan.jcode_intelligence.dto.response.EnrichResponse;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ApiClientTest {

    @Test
    @DisplayName("Extracts clean JSON error message and statusCode across 400, 404, 409, and 422 without leaking raw JSON")
    void testExtractsCleanBackendErrors() throws Exception {
        int[] codes = {400, 404, 409, 422};
        String[] bodies = {
                "{\"status\":400,\"error\":\"Bad Request\",\"message\":\"Validation failed\",\"details\":{\"topK\":\"must be positive\"}}",
                "{\"status\":404,\"error\":\"Not Found\",\"message\":\"Repository 'missing-repo' is not indexed\"}",
                "{\"status\":409,\"error\":\"Conflict\",\"errorCode\":\"SOURCE_DRIFT_DETECTED\",\"message\":\"Workspace modified\"}",
                "{\"status\":422,\"error\":\"Unprocessable Entity\",\"message\":\"Source directory not found\"}"
        };

        for (int i = 0; i < codes.length; i++) {
            int code = codes[i];
            String body = bodies[i];
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            try {
                server.createContext("/api/v1/repositories", exchange -> {
                    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(code, bytes.length);
                    try (OutputStream os = exchange.getResponseBody()) {
                        os.write(bytes);
                    }
                });
                server.start();
                ApiClient client = new ApiClient("http://127.0.0.1:" + server.getAddress().getPort());
                ApiException ex = assertThrows(ApiException.class,
                        () -> client.enrichRepository("repo-1", new EnrichRequest()));
                assertEquals(code, ex.getStatusCode());
                if (code == 409) {
                    assertEquals("SOURCE_DRIFT_DETECTED", ex.getErrorCode());
                } else {
                    assertNull(ex.getErrorCode());
                }
                assertFalse(ex.getMessage().contains("{"));
                assertFalse(ex.getMessage().contains("\"status\""));
                if (code == 400) {
                    assertTrue(ex.getMessage().contains("Validation failed"));
                    assertTrue(ex.getMessage().contains("topK: must be positive"));
                } else {
                    assertFalse(ex.getMessage().isBlank());
                }
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    @DisplayName("URL-encodes repository ID across repository endpoints and serializes enrich request/response")
    void testEncodePathAndEnrichSerialization() throws Exception {
        AtomicReference<String> seenUri = new AtomicReference<>();
        AtomicReference<String> seenBody = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/api/v1/repositories", exchange -> {
                seenUri.set(exchange.getRequestURI().getRawPath());
                seenBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] resp = ("{\"repositoryId\":\"my repo\",\"status\":\"READY\","
                        + "\"sparseGenerationId\":\"s1\",\"callSitesGenerationId\":\"c1\",\"graphGenerationId\":\"g1\","
                        + "\"callSiteCount\":12,\"graphNodeCount\":30,\"graphEdgeCount\":45,\"durationMs\":820}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(resp);
                }
            });
            server.start();

            ApiClient client = new ApiClient("http://127.0.0.1:" + server.getAddress().getPort(),
                    Duration.ofSeconds(5), Duration.ofMinutes(25), Duration.ofMinutes(10),
                    Duration.ofMinutes(30), Duration.ofMinutes(15));
            assertEquals(Duration.ofMinutes(15), client.getEnrichTimeout());

            EnrichResponse response = client.enrichRepository("my repo", new EnrichRequest("/tmp/src"));
            assertEquals("/api/v1/repositories/my%20repo/enrich", seenUri.get());
            assertTrue(seenBody.get().contains("/tmp/src"));
            assertNotNull(response);
            assertEquals("READY", response.getStatus());
            assertEquals(12, response.getCallSiteCount());
            assertEquals(30, response.getGraphNodeCount());
            assertEquals(45, response.getGraphEdgeCount());

            assertEquals("my%20repo", ApiClient.encodePathSegment("my repo"));
        } finally {
            server.stop(0);
        }
    }
}
