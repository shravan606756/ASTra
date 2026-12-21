package com.shravan.jcode_intelligence.controller;

import com.shravan.jcode_intelligence.dto.request.BenchmarkRequest;
import com.shravan.jcode_intelligence.dto.response.BenchmarkResponse;
import com.shravan.jcode_intelligence.service.RetrievalBenchmark;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

/**
 * REST endpoint for executing retrieval evaluation benchmarks.
 *
 * <p>Usage:
 * <pre>
 *   POST /api/v1/benchmark/run
 *   Body: {
 *     "repositoryId": "javaparser",
 *     "suiteName": "default",
 *     "topK": 5,
 *     "retrievalConfiguration": "DENSE_ONLY",
 *     "async": false
 *   }
 * </pre>
 */
@RestController
@RequestMapping("/api/v1/benchmark")
public class BenchmarkController {

    private final RetrievalBenchmark benchmark;

    public BenchmarkController(RetrievalBenchmark benchmark) {
        this.benchmark = benchmark;
    }

    @PostMapping("/run")
    public ResponseEntity<BenchmarkResponse> runBenchmark(@Valid @RequestBody BenchmarkRequest request) {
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
