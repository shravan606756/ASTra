package com.shravan.astra.controller;

import com.shravan.astra.dto.request.AblationRequest;
import com.shravan.astra.dto.request.BenchmarkRequest;
import com.shravan.astra.dto.response.BenchmarkResponse;
import com.shravan.astra.dto.response.BenchmarkSummaryDTO;
import com.shravan.astra.dto.response.QueryBenchmarkResultDTO;
import com.shravan.astra.exception.BenchmarkConflictException;
import com.shravan.astra.service.evaluation.BenchmarkDatasetProvider;
import com.shravan.astra.service.evaluation.RetrievalBenchmark;
import com.shravan.astra.service.evaluation.ablation.AblationExperimentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BenchmarkControllerTest {

    private BenchmarkController controller;
    private AtomicReference<BenchmarkRequest> capturedRequest;
    private boolean shouldThrowConflict = false;
    private boolean shouldThrowUnindexed = false;

    @BeforeEach
    void setUp() {
        capturedRequest = new AtomicReference<>();
        shouldThrowConflict = false;
        shouldThrowUnindexed = false;

        RetrievalBenchmark stubBenchmark = new RetrievalBenchmark(null, null) {
            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                capturedRequest.set(request);
                if (shouldThrowConflict) {
                    throw new BenchmarkConflictException("A benchmark suite is already currently executing.");
                }
                if (shouldThrowUnindexed) {
                    throw new IllegalArgumentException("Repository '" + request.getRepositoryId() + "' is not indexed.");
                }

                BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
                summary.setTotalQueries(1);
                summary.setSuccessfulQueries(1);
                summary.setHitRateAt5(1.0);
                summary.setMrr(1.0);

                QueryBenchmarkResultDTO queryResult = new QueryBenchmarkResultDTO();
                queryResult.setQueryId("Q01");
                queryResult.setStatus("SUCCESS");

                return new BenchmarkResponse(
                        request.getRepositoryId(),
                        request.getSuiteName(),
                        request.getRetrievalConfiguration(),
                        request.getTopK(),
                        summary,
                        List.of(queryResult)
                );
            }
        };

        controller = new BenchmarkController(stubBenchmark);
    }

    @Test
    @DisplayName("runBenchmark returns HTTP 200 with typed BenchmarkResponse")
    void testRunBenchmarkSuccess() {
        BenchmarkRequest request = new BenchmarkRequest("test-repo", "javaparser-graph-rag", 10, "DENSE_ONLY", false);

        ResponseEntity<BenchmarkResponse> response = controller.runBenchmark(request);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("test-repo", response.getBody().getRepositoryId());
        assertEquals("javaparser-graph-rag", response.getBody().getSuiteName());
        assertEquals(10, response.getBody().getTopK());
        assertEquals(1, response.getBody().getSummary().getTotalQueries());
        assertEquals(1.0, response.getBody().getSummary().getHitRateAt5(), 0.0001);

        assertNotNull(capturedRequest.get());
        assertEquals("test-repo", capturedRequest.get().getRepositoryId());
        assertEquals(10, capturedRequest.get().getTopK());
    }

    @Test
    @DisplayName("Propagates BenchmarkConflictException when another suite is executing")
    void testRunBenchmarkConflict() {
        shouldThrowConflict = true;
        BenchmarkRequest request = new BenchmarkRequest("test-repo");

        assertThrows(BenchmarkConflictException.class, () -> controller.runBenchmark(request));
    }

    @Test
    @DisplayName("Propagates IllegalArgumentException when repository is not indexed")
    void testRunBenchmarkUnindexedRepository() {
        shouldThrowUnindexed = true;
        BenchmarkRequest request = new BenchmarkRequest("non-existent-repo");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> controller.runBenchmark(request));
        assertTrue(ex.getMessage().contains("is not indexed"));
    }

    @Test
    @DisplayName("BenchmarkRequest binds suiteName, suite, and dataset aliases while defaulting to JavaParser Graph RAG")
    void testBenchmarkRequestSuiteAliasesAndDefault() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        BenchmarkRequest omitted = mapper.readValue("{\"repositoryId\":\"jpAftGraphImpl\"}", BenchmarkRequest.class);
        assertEquals("javaparser-graph-rag", omitted.getSuiteName());

        BenchmarkRequest bySuite = mapper.readValue("{\"repositoryId\":\"jpAftGraphImpl\",\"suite\":\"javaparser-graph-rag\"}", BenchmarkRequest.class);
        assertEquals("javaparser-graph-rag", bySuite.getSuiteName());

        BenchmarkRequest byDataset = mapper.readValue("{\"repositoryId\":\"jpAftGraphImpl\",\"dataset\":\"javaparser\"}", BenchmarkRequest.class);
        assertEquals("javaparser", byDataset.getSuiteName());

        BenchmarkRequest structuredReq = mapper.readValue(
                "{\"repositoryId\":\"jpAftGraphImpl\",\"rankingMode\":\"structured\"}", BenchmarkRequest.class);
        assertEquals("STRUCTURED", structuredReq.getHeuristicRankingMode());

        BenchmarkRequest snakeReq = mapper.readValue(
                "{\"repositoryId\":\"jpAftGraphImpl\",\"ranking_mode\":\"legacy\"}", BenchmarkRequest.class);
        assertEquals("LEGACY", snakeReq.getHeuristicRankingMode());
    }

    @Test
    @DisplayName("compare preserves legacyRankOnly when constructing an uploaded suite request")
    void testComparePreservesLegacyRankOnlyForUploadedSuite(@TempDir Path directory) throws Exception {
        var reqRankOnly = new AblationRequest("repo", "unit", null, "A6,A9", null, 1, 7L,
                75, 50, null, null, null, "LEGACY", "fixed", "fixed", false, true);
        var service = mock(AblationExperimentService.class);
        var datasets = mock(BenchmarkDatasetProvider.class);
        when(datasets.withUploadedSuite(anyString(), any(), any())).thenAnswer(inv -> {
            Callable<?> call = inv.getArgument(2);
            return call.call();
        });
        var expDir = directory.resolve("compare-exp");
        Files.createDirectories(expDir);
        Files.writeString(expDir.resolve("experiment-manifest.json"), "{\"comparisons\":[]}");
        when(service.run(any())).thenReturn(new AblationExperimentService.Export(expDir.toString(), 0, 0));

        var ablationController = new BenchmarkController(mock(RetrievalBenchmark.class), service, datasets);
        var encoded = Base64.getEncoder().encodeToString("{}".getBytes(StandardCharsets.UTF_8));
        ablationController.compare(new BenchmarkController.ComparisonRequest(reqRankOnly, encoded));

        var uploadedCapture = ArgumentCaptor.forClass(AblationRequest.class);
        verify(service, times(1)).run(uploadedCapture.capture());
        assertEquals(Boolean.TRUE, uploadedCapture.getValue().legacyRankOnly());
    }
}

