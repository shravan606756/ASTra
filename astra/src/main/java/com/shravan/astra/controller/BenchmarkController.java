package com.shravan.astra.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import com.shravan.astra.dto.request.AblationRequest;
import com.shravan.astra.dto.request.BenchmarkRequest;
import com.shravan.astra.dto.response.BenchmarkResponse;
import com.shravan.astra.service.evaluation.RetrievalBenchmark;
import com.shravan.astra.service.evaluation.ablation.AblationExperimentService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shravan.astra.service.evaluation.BenchmarkDatasetProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

/**
 * REST endpoint for executing retrieval evaluation benchmarks.
 *
 * <p>Usage:
 * <pre>
 *   POST /api/benchmark/run
 *   Body: {
 *     "repositoryId": "javaparser",
 *     "suiteName": "javaparser-graph-rag",
 *     "topK": 5,
 *     "retrievalConfiguration": "DENSE_ONLY",
 *     "async": false
 *   }
 * </pre>
 */
@Tag(name = "Evaluation", description = "Evaluate retrieval and generation.")
@RestController
@RequestMapping("/api/benchmark")
public class BenchmarkController {

    private final RetrievalBenchmark benchmark;
    private final BenchmarkDatasetProvider datasets;

    public BenchmarkController(RetrievalBenchmark benchmark) {
        this(benchmark, null);
    }

    public BenchmarkController(RetrievalBenchmark benchmark, AblationExperimentService experiments) {
        this(benchmark, experiments, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public BenchmarkController(RetrievalBenchmark benchmark, AblationExperimentService experiments,
                               BenchmarkDatasetProvider datasets) {
        this.datasets = datasets;
        this.benchmark = benchmark;
        this.experiments = experiments;
    }

    private final AblationExperimentService experiments;

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> invalidParameters(IllegalArgumentException error) {
        return ResponseEntity.badRequest().body(Map.of("message", String.valueOf(error.getMessage())));
    }

    @Operation(summary = "Run an ablation", description = "Export results for the selected experiment arms.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "OK", useReturnTypeSchema = true),
            @ApiResponse(responseCode = "400", description = "Invalid input",
                    content = @Content(schema = @Schema(type = "object"))),
            @ApiResponse(responseCode = "409", description = "Conflicting repository state",
                    content = @Content(schema = @Schema(type = "object"))),
            @ApiResponse(responseCode = "500", description = "Internal server error",
                    content = @Content(schema = @Schema(type = "object")))
    })
    @PostMapping("/ablation/run")
    public AblationExperimentService.Export runAblation(@RequestBody AblationRequest request)
            throws java.io.IOException {
        return experiments.run(request);
    }

    public record ArmComparison(String arm, Double answerMrr, Double hit5, Double ndcg10,
                                Double recall25, Long p50, Long p95) {}
    public record AblationComparison(AblationExperimentService.Export export, List<ArmComparison> rows) {}
    public record ComparisonRequest(AblationRequest request, String datasetBase64) {}

    @Operation(summary = "Compare ablation arms", description = "Return per-arm metrics alongside the experiment export.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "OK", useReturnTypeSchema = true),
            @ApiResponse(responseCode = "400", description = "Invalid input",
                    content = @Content(schema = @Schema(type = "object"))),
            @ApiResponse(responseCode = "409", description = "Conflicting repository state",
                    content = @Content(schema = @Schema(type = "object"))),
            @ApiResponse(responseCode = "500", description = "Internal server error",
                    content = @Content(schema = @Schema(type = "object")))
    })
    @PostMapping("/ablation/compare")
    public AblationComparison compare(@RequestBody ComparisonRequest input) throws Exception {
        var request = input.request();
        if (request == null) throw new IllegalArgumentException("Missing ablation request");
        if (input.datasetBase64() == null) return summarize(runAblation(request));
        String key = "upload-" + java.util.UUID.randomUUID();
        var uploaded = new AblationRequest(request.repositoryId(), key, null, request.arms(),
                request.cacheMode(), request.cycles(), request.seed(), request.candidateCap(), request.topK(),
                request.contextDocuments(), request.contextCharacters(), request.outputDirectory(),
                request.scoring(), request.traversal(), request.depth(), request.persist(), request.legacyRankOnly());
        return datasets.withUploadedSuite(key, java.util.Base64.getDecoder().decode(input.datasetBase64()),
                () -> summarize(runAblation(uploaded)));
    }

    private static AblationComparison summarize(AblationExperimentService.Export export) throws java.io.IOException {
        var rows = new ArrayList<ArmComparison>();
        var mapper = new ObjectMapper();
        Path directory = Path.of(export.directory());
        var manifest = mapper.readTree(directory.resolve("experiment-manifest.json").toFile());
        int index = 0;
        for (var comparison : manifest.required("comparisons")) {
            var report = mapper.readTree(directory.resolve("queries-" + index++ + ".json").toFile());
            for (var arm : report.required("armResults")) {
                String label = arm.required("arm").asText();
                if (manifest.path("comparisons").size() > 1) {
                    var options = comparison.path("options");
                    label += "/" + options.path("scoringMode").asText()
                            + (options.path("fixedTraversal").asBoolean() ? "/fixed" : "/policy")
                            + (options.path("productionDepth").asBoolean() ? "/production" : "/fixed");
                }
                rows.add(comparisonRow(label, arm));
            }
        }
        return new AblationComparison(export, rows);
    }

    /** Prefer the exported arm means. Do not substitute the first query's metrics for a missing mean. */
    public static ArmComparison comparisonRow(String label, JsonNode arm) {
        var metrics = arm.path("metrics");
        var cutoffs = metrics.path("cutoffMetrics");
        var latencies = new ArrayList<Long>();
        for (var row : arm.required("queryResults")) {
            var ms = row.path("operationalMetrics").path("totalLatencyMs");
            if (ms.isNumber()) latencies.add(ms.longValue());
        }
        latencies.sort(null);
        return new ArmComparison(label,
                metric(metrics.path("answerMrrAt10"), cutoffs.path("10").path("answerReciprocalRank")),
                metric(metrics.path("hitRateAt5"), cutoffs.path("5").path("hitRate")),
                metric(metrics.path("ndcgAt10"), cutoffs.path("10").path("ndcg")),
                metric(metrics.path("recallAt25"), cutoffs.path("25").path("recall")),
                percentile(latencies, .50), percentile(latencies, .95));
    }

    private static Double metric(JsonNode aggregate, JsonNode cutoff) {
        if (aggregate.isNumber()) return aggregate.doubleValue();
        return cutoff.isNumber() ? cutoff.doubleValue() : null;
    }

    private static Long percentile(List<Long> sorted, double fraction) {
        return sorted.isEmpty() ? null : sorted.get((int) Math.ceil(fraction * sorted.size()) - 1);
    }

    @Operation(summary = "Run a benchmark", description = "Evaluate retrieval against a suite or custom questions.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "OK", useReturnTypeSchema = true),
            @ApiResponse(responseCode = "400", description = "Invalid input",
                    content = @Content(schema = @Schema(type = "object"))),
            @ApiResponse(responseCode = "409", description = "Conflicting repository state",
                    content = @Content(schema = @Schema(type = "object"))),
            @ApiResponse(responseCode = "500", description = "Internal server error",
                    content = @Content(schema = @Schema(type = "object")))
    })
    @PostMapping("/run")
    public ResponseEntity<BenchmarkResponse> runBenchmark(@Valid @RequestBody BenchmarkRequest request) {
        if (request.getSuiteBase64() != null) {
            String key = "upload-" + java.util.UUID.randomUUID();
            byte[] bytes = java.util.Base64.getDecoder().decode(request.getSuiteBase64());
            request.setSuiteBase64(null);
            request.setSuiteName(key);
            try {
                return datasets.withUploadedSuite(key, bytes, () -> ResponseEntity.ok(benchmark.runBenchmark(request)));
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalArgumentException("Cannot load benchmark suite: " + e.getMessage(), e);
            }
        }
        BenchmarkResponse response = benchmark.runBenchmark(request);
        return ResponseEntity.ok(response);
    }

    /**
     * Maps fail-fast benchmark precondition errors (for example running a graph-enabled benchmark
     * on an unenriched Stage 1 repository) to HTTP {@code 400 Bad Request}.
     */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, Object>> handleBenchmarkPreconditionFailure(IllegalStateException ex) {
        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now());
        body.put("status", 400);
        body.put("error", "Bad Request");
        body.put("message", ex.getMessage());
        return ResponseEntity.badRequest().body(body);
    }
}
