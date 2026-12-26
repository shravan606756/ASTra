package com.shravan.jcode_intelligence.cli.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import com.shravan.jcode_intelligence.dto.request.EnrichRequest;
import com.shravan.jcode_intelligence.dto.response.EnrichResponse;

import com.shravan.jcode_intelligence.service.evaluation.ablation.AblationRequest;
import com.shravan.jcode_intelligence.controller.BenchmarkController.AblationComparison;
import com.shravan.jcode_intelligence.controller.BenchmarkController.ArmComparison;
import com.shravan.jcode_intelligence.service.evaluation.ablation.AblationExperimentService.Export;
import com.shravan.jcode_intelligence.controller.BenchmarkController.ComparisonRequest;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Centralized HTTP client for communicating with the ASTra REST backend.
 * Uses java.net.http.HttpClient and Gson.
 */
public class ApiClient {

    private static final Duration DEFAULT_ABLATION_TIMEOUT = Duration.ofMinutes(30);

    private final String baseUrl;
    private final HttpClient httpClient;
    private final Gson gson;
    private final Duration requestTimeout;
    private final Duration indexTimeout;
    private final Duration benchmarkTimeout;
    private final Duration generationBenchmarkTimeout;
    private final Duration enrichTimeout;
    private final Duration ablationTimeout;

    public ApiClient(String baseUrl) {
        this(baseUrl, Duration.ofSeconds(30), Duration.ofMinutes(25), Duration.ofMinutes(10),
                Duration.ofMinutes(30), Duration.ofMinutes(25), DEFAULT_ABLATION_TIMEOUT);
    }

    public ApiClient(String baseUrl, Duration requestTimeout, Duration indexTimeout, Duration benchmarkTimeout, Duration generationBenchmarkTimeout) {
        this(baseUrl, requestTimeout, indexTimeout, benchmarkTimeout, generationBenchmarkTimeout,
                Duration.ofMinutes(25), DEFAULT_ABLATION_TIMEOUT);
    }

    public ApiClient(String baseUrl, Duration requestTimeout, Duration indexTimeout, Duration benchmarkTimeout, Duration generationBenchmarkTimeout, Duration enrichTimeout) {
        this(baseUrl, requestTimeout, indexTimeout, benchmarkTimeout, generationBenchmarkTimeout,
                enrichTimeout, DEFAULT_ABLATION_TIMEOUT);
    }

    /**
     * Constructs an API client with explicit per-endpoint HTTP timeouts.
     */
    public ApiClient(String baseUrl, Duration requestTimeout, Duration indexTimeout, Duration benchmarkTimeout,
                     Duration generationBenchmarkTimeout, Duration enrichTimeout, Duration ablationTimeout) {
        this.baseUrl = baseUrl.replaceAll("/$", "");
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        this.gson = new GsonBuilder().create();
        this.requestTimeout = (requestTimeout != null) ? requestTimeout : Duration.ofSeconds(30);
        this.indexTimeout = (indexTimeout != null) ? indexTimeout : Duration.ofMinutes(25);
        this.benchmarkTimeout = (benchmarkTimeout != null) ? benchmarkTimeout : Duration.ofMinutes(10);
        this.generationBenchmarkTimeout = (generationBenchmarkTimeout != null) ? generationBenchmarkTimeout : Duration.ofMinutes(30);
        this.enrichTimeout = (enrichTimeout != null) ? enrichTimeout : Duration.ofMinutes(25);
        this.ablationTimeout = (ablationTimeout != null) ? ablationTimeout : DEFAULT_ABLATION_TIMEOUT;
    }

    public Duration getEnrichTimeout() {
        return enrichTimeout;
    }

    /**
     * Returns the HTTP request timeout used for synchronous ablation comparison calls.
     */
    public Duration getAblationTimeout() {
        return ablationTimeout;
    }

    /**
     * Checks if the backend is reachable via the Actuator health endpoint.
     *
     * @return true if the backend responds and its status is UP
     * @throws ApiException if an error occurs while communicating
     */
    public boolean health() {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/v1/health"))
                    .timeout(requestTimeout)
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 200) {
                HealthResponse health = gson.fromJson(response.body(), HealthResponse.class);
                return "UP".equalsIgnoreCase(health.status);
            }
            return false;
        } catch (ConnectException e) {
            throw new ApiException("Backend is unavailable (Connection refused).", e);
        } catch (java.net.http.HttpTimeoutException e) {
            throw new ApiException("Request timed out.", e);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new ApiException("Failed to communicate with backend: " + e.getMessage(), e);
        } catch (JsonSyntaxException e) {
            throw new ApiException("Failed to parse backend response.", e);
        }
    }

    /**
     * Lists all distinct indexed repository IDs, validating that the backend returned
     * a JSON array containing only strings.
     */
    public java.util.List<String> listRepositories() {
        java.util.List<?> raw = get("/api/v1/repositories", java.util.List.class);
        if (raw == null) {
            return null;
        }
        java.util.List<String> validated = new java.util.ArrayList<>(raw.size());
        for (Object item : raw) {
            if (!(item instanceof String s)) {
                throw new ApiException("Backend returned an invalid repository list element.");
            }
            validated.add(s);
        }
        return java.util.Collections.unmodifiableList(validated);
    }

    /**
     * Authoritatively queries whether {@code repositoryId} has a usable index in the backend.
     */
    public boolean hasUsableIndex(String repositoryId) {
        if (repositoryId == null || repositoryId.isBlank()) {
            return false;
        }
        String encoded = encodePathSegment(repositoryId);
        Boolean usable = get("/api/v1/repositories/" + encoded + "/usable", Boolean.class);
        if (usable == null) {
            throw new ApiException("Backend returned an invalid usability response.");
        }
        return usable;
    }

    /**
     * Removes all indexed vectors for the given repository ID.
     * 
     * @return true if removed, false if not found.
     */
    public boolean removeRepository(String repositoryId) {
        return delete("/api/v1/repositories/" + encodePathSegment(repositoryId));
    }

    /**
     * Retrieves chunk counts and type breakdown for a repository.
     */
    @SuppressWarnings("unchecked")
    public com.shravan.jcode_intelligence.dto.response.RepositoryStatsDTO getRepositoryStats(String repositoryId) {
        return get("/api/v1/repositories/" + encodePathSegment(repositoryId) + "/stats",
                com.shravan.jcode_intelligence.dto.response.RepositoryStatsDTO.class);
    }

    /**
     * Triggers Stage 2 structural enrichment (call sites and code graph) for an indexed repository.
     */
    public EnrichResponse enrichRepository(String repositoryId, EnrichRequest request) {
        if (repositoryId == null || repositoryId.isBlank()) {
            throw new ApiException("Repository ID must not be blank.");
        }
        EnrichRequest payload = (request != null) ? request : new EnrichRequest();
        return post("/api/v1/repositories/" + encodePathSegment(repositoryId) + "/enrich",
                payload, EnrichResponse.class, enrichTimeout);
    }

    static String encodePathSegment(String value) {
        if (value == null) {
            return "";
        }
        return URLEncoder.encode(value.trim(), StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * Triggers backend indexing for a repository.
     */
    public com.shravan.jcode_intelligence.dto.response.IndexResponse index(
            com.shravan.jcode_intelligence.dto.request.IndexRequest request) {
        return post("/api/v1/index", request, com.shravan.jcode_intelligence.dto.response.IndexResponse.class,
                indexTimeout);
    }

    /**
     * Sends a chat query to the backend.
     */
    public com.shravan.jcode_intelligence.dto.response.ChatResponse ask(
            com.shravan.jcode_intelligence.dto.request.ChatRequest request) {
        return post("/api/v1/chat", request, com.shravan.jcode_intelligence.dto.response.ChatResponse.class);
    }

    /**
     * Requests a retrieval evaluation benchmark with configurable timeout based on generation evaluation.
     *
     * @throws ApiException if the backend returns an error or communication or
     *                      response parsing fails
     */
    public com.shravan.jcode_intelligence.dto.response.BenchmarkResponse runBenchmark(
            com.shravan.jcode_intelligence.dto.request.BenchmarkRequest request) {
        Duration timeout = (request != null && request.isEvaluateGeneration())
                ? generationBenchmarkTimeout
                : benchmarkTimeout;
        return post("/api/v1/benchmark/run", request,
                com.shravan.jcode_intelligence.dto.response.BenchmarkResponse.class, timeout);
    }

    public Export runAblation(AblationRequest request) {
        var result = compareAblation(request);
        if (result == null || result.export() == null) throw new ApiException("Missing ablation export");
        summaries.put(result.export(), result.rows());
        return result.export();
    }

    // Preserve runAblation's Export contract for existing callers without a second HTTP request.
    private final Map<Export, List<ArmComparison>> summaries =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    public List<ArmComparison> comparisonRows(Export export) {
        return summaries.getOrDefault(export, List.of());
    }

    /**
     * Submits a synchronous multi-arm ablation comparison request using {@link #ablationTimeout}.
     *
     * @throws ApiException if suite upload fails or the backend returns an error
     */
    public AblationComparison compareAblation(AblationRequest request) {
        String upload = null;
        if (request.datasetPath() != null) {
            var path = java.nio.file.Path.of(request.datasetPath());
            if (java.nio.file.Files.isRegularFile(path)) {
                try {
                    if (java.nio.file.Files.size(path) > 64L * 1024 * 1024)
                        throw new IllegalArgumentException("Suite exceeds 64 MiB");
                    upload = java.util.Base64.getEncoder().encodeToString(java.nio.file.Files.readAllBytes(path));
                } catch (IOException e) {
                    throw new ApiException("Cannot read suite: " + path, e);
                }
            }
        }
        return post("/api/v1/benchmark/ablation/compare", new ComparisonRequest(request, upload),
                AblationComparison.class, ablationTimeout);
    }


    /**
     * Reusable GET helper.
     */
    private <T> T get(String path, Class<T> responseType) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + path))
                    .timeout(requestTimeout)
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            handleErrorResponse(response);
            return gson.fromJson(response.body(), responseType);
        } catch (ConnectException e) {
            throw new ApiException("Backend is unavailable (Connection refused).", e);
        } catch (java.net.http.HttpTimeoutException e) {
            throw new ApiException("Request timed out.", e);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new ApiException("Failed to communicate with backend: " + e.getMessage(), e);
        } catch (JsonSyntaxException e) {
            throw new ApiException("Failed to parse backend response.", e);
        }
    }

    /**
     * Reusable POST helper with default timeout.
     */
    private <T> T post(String path, Object body, Class<T> responseType) {
        return post(path, body, responseType, requestTimeout);
    }

    /**
     * Reusable POST helper with explicit timeout.
     */
    private <T> T post(String path, Object body, Class<T> responseType, Duration timeout) {
        try {
            String jsonBody = gson.toJson(body);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + path))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            handleErrorResponse(response);
            return gson.fromJson(response.body(), responseType);
        } catch (ConnectException e) {
            throw new ApiException("Backend is unavailable (Connection refused).", e);
        } catch (java.net.http.HttpTimeoutException e) {
            throw new ApiException("Request timed out.", e);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new ApiException("Failed to communicate with backend: " + e.getMessage(), e);
        } catch (JsonSyntaxException e) {
            throw new ApiException("Failed to parse backend response.", e);
        }
    }

    /**
     * Reusable DELETE helper.
     */
    private boolean delete(String path) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + path))
                    .timeout(requestTimeout)
                    .DELETE()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                return false;
            }
            handleErrorResponse(response);
            return true;
        } catch (ConnectException e) {
            throw new ApiException("Backend is unavailable (Connection refused).", e);
        } catch (java.net.http.HttpTimeoutException e) {
            throw new ApiException("Request timed out.", e);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new ApiException("Failed to communicate with backend: " + e.getMessage(), e);
        }
    }

    private void handleErrorResponse(HttpResponse<String> response) {
        int status = response.statusCode();
        if (status >= 400) {
            String message = extractErrorMessage(status, response.body());
            String errorCode = extractErrorCode(response.body());
            throw new ApiException(message, status, errorCode);
        }
    }

    static String extractErrorCode(String rawBody) {
        if (rawBody != null && !rawBody.isBlank()) {
            try {
                JsonElement parsed = JsonParser.parseString(rawBody);
                if (parsed != null && parsed.isJsonObject()) {
                    return getNonBlankString(parsed.getAsJsonObject(), "errorCode");
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    static String extractErrorMessage(int statusCode, String rawBody) {
        if (rawBody != null && !rawBody.isBlank()) {
            try {
                JsonElement parsed = JsonParser.parseString(rawBody);
                if (parsed != null && parsed.isJsonObject()) {
                    JsonObject obj = parsed.getAsJsonObject();
                    String msg = getNonBlankString(obj, "message");
                    if (msg == null) {
                        msg = getNonBlankString(obj, "error");
                    }
                    String details = formatErrorDetails(obj.get("details"));
                    if (msg != null && !msg.isBlank()) {
                        return (details != null && !details.isBlank()) ? msg + " (" + details + ")" : msg;
                    }
                    if (details != null && !details.isBlank()) {
                        return details;
                    }
                }
            } catch (Exception ignored) {
                // Non-JSON or malformed error body: fall back to raw text below
            }
            return rawBody.trim();
        }
        return "HTTP " + statusCode;
    }

    private static String getNonBlankString(JsonObject obj, String member) {
        JsonElement el = obj.get(member);
        if (el != null && el.isJsonPrimitive()) {
            String val = el.getAsString();
            if (val != null && !val.isBlank()) {
                return val.trim();
            }
        }
        return null;
    }

    private static String formatErrorDetails(JsonElement detailsEl) {
        if (detailsEl == null || detailsEl.isJsonNull()) {
            return null;
        }
        if (detailsEl.isJsonObject()) {
            JsonObject detailsObj = detailsEl.getAsJsonObject();
            List<String> parts = new ArrayList<>();
            for (Map.Entry<String, JsonElement> entry : detailsObj.entrySet()) {
                String val = entry.getValue() != null && entry.getValue().isJsonPrimitive()
                        ? entry.getValue().getAsString()
                        : String.valueOf(entry.getValue());
                parts.add(entry.getKey() + ": " + val);
            }
            return parts.isEmpty() ? null : String.join("; ", parts);
        }
        if (detailsEl.isJsonPrimitive()) {
            String s = detailsEl.getAsString();
            return (s != null && !s.isBlank()) ? s.trim() : null;
        }
        return detailsEl.toString();
    }

    // Lightweight internal DTO for parsing Actuator /actuator/health response
    private static class HealthResponse {
        String status;
    }
}
