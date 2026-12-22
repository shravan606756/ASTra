package com.shravan.jcode_intelligence.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Collections;

/**
 * Summary metrics for an entire benchmark evaluation run.
 * Cleanly separates retrieval quality metrics from operational performance
 * metrics.
 * Quality metrics are omitted when ground-truth annotations are unavailable.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class BenchmarkSummaryDTO {

    private boolean hasGroundTruth = true;

    // ── Retrieval Quality Metrics (Only populated when ground truth exists) ──
    private Map<Integer, CutoffMetricsDTO> cutoffMetrics;
    private Double hitRateAt3;
    private Double hitRateAt5;
    private Double hitRateAt25;

    private Double recallAt3;
    private Double recallAt5;
    private Double recallAt25;

    private Double precisionAt3;
    private Double precisionAt5;
    private Double precisionAt25;

    private Double mrr; // Mean Reciprocal Rank

    private Double ndcgAt3;
    private Double ndcgAt5;
    private Double ndcgAt25;

    private Double contextPrecision;
    private Double contextRecall;
    private Double hitRateAt10;
    private Double hitRateAt20;
    private Double recallAt10;
    private Double recallAt20;
    private Double ndcgAt10;
    private Double allEvidenceHitRate;
    private Double suppliedSpanFraction;
    private Double suppliedAllEvidenceHitRate;
    private Double edgePrecision;
    private Double edgeRecall;
    private Double answerHitRateAt3;
    private Double answerHitRateAt5;
    private Double answerHitRateAt10;
    private Double answerHitRateAt20;
    private Double answerHitRateAt25;
    private Double answerMrrAt3;
    private Double answerMrrAt5;
    private Double answerMrrAt10;
    private Double answerMrrAt20;
    private Double answerMrrAt25;
    private Double answerNdcgAt3;
    private Double answerNdcgAt5;
    private Double answerNdcgAt10;
    private Double answerNdcgAt20;
    private Double answerNdcgAt25;
    private Double map;

    private int totalQueries;
    private int successfulQueries;
    private int failedQueries;

    // ── Operational Performance Metrics (Always populated) ────
    private double avgTotalLatencyMs;
    private double p50LatencyMs;
    private double p95LatencyMs;
    private double maxLatencyMs;
    private double avgEmbeddingLatencyMs;
    private double avgVectorSearchLatencyMs;
    private double avgRerankingLatencyMs;
    private double avgRetrievedChunks;

    private long totalDurationMs;
    private int failureCount;
    private int timeoutCount;
    private Integer degradedDenseFallbackCount;
    private Integer degradedSparseFallbackCount;
    private Integer graphFallbackCount;
    private Integer rerankerFallbackCount;
    private String rerankingStrategy;
    private String heuristicRankingMode;

    public String getHeuristicRankingMode() { return heuristicRankingMode; }
    public void setHeuristicRankingMode(String mode) { this.heuristicRankingMode = mode; }
    private BenchmarkGenerationSummaryDTO generationSummary;

    public BenchmarkSummaryDTO() {
    }

    public boolean isHasGroundTruth() {
        return hasGroundTruth;
    }

    public void setHasGroundTruth(boolean hasGroundTruth) {
        this.hasGroundTruth = hasGroundTruth;
    }

    // Getters and setters for Retrieval Quality Metrics
    public Map<Integer, CutoffMetricsDTO> getCutoffMetrics() { return cutoffMetrics; }
    public void setCutoffMetrics(Map<Integer, CutoffMetricsDTO> cutoffMetrics) {
        this.cutoffMetrics = cutoffMetrics == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(cutoffMetrics));
        if (cutoffMetrics == null) return;
        cutoffMetrics.forEach((k, values) -> {
            switch (k) {
                case 3 -> {
                    if (values.hitRate() != null) hitRateAt3 = values.hitRate();
                    if (values.recall() != null) recallAt3 = values.recall();
                    if (values.precision() != null) precisionAt3 = values.precision();
                    if (values.ndcg() != null) ndcgAt3 = values.ndcg();
                    answerHitRateAt3 = values.answerHitRate();
                    answerMrrAt3 = values.answerReciprocalRank();
                    answerNdcgAt3 = values.answerNdcg();
                }
                case 5 -> {
                    if (values.hitRate() != null) hitRateAt5 = values.hitRate();
                    if (values.recall() != null) recallAt5 = values.recall();
                    if (values.precision() != null) precisionAt5 = values.precision();
                    if (values.ndcg() != null) ndcgAt5 = values.ndcg();
                    answerHitRateAt5 = values.answerHitRate();
                    answerMrrAt5 = values.answerReciprocalRank();
                    answerNdcgAt5 = values.answerNdcg();
                }
                case 10 -> {
                    if (values.hitRate() != null) hitRateAt10 = values.hitRate();
                    if (values.recall() != null) recallAt10 = values.recall();
                    if (values.ndcg() != null) ndcgAt10 = values.ndcg();
                    answerHitRateAt10 = values.answerHitRate();
                    answerMrrAt10 = values.answerReciprocalRank();
                    answerNdcgAt10 = values.answerNdcg();
                }
                case 20 -> {
                    if (values.hitRate() != null) hitRateAt20 = values.hitRate();
                    if (values.recall() != null) recallAt20 = values.recall();
                    answerHitRateAt20 = values.answerHitRate();
                    answerMrrAt20 = values.answerReciprocalRank();
                    answerNdcgAt20 = values.answerNdcg();
                }
                case 25 -> {
                    if (values.hitRate() != null) hitRateAt25 = values.hitRate();
                    if (values.recall() != null) recallAt25 = values.recall();
                    if (values.precision() != null) precisionAt25 = values.precision();
                    if (values.ndcg() != null) ndcgAt25 = values.ndcg();
                    answerHitRateAt25 = values.answerHitRate();
                    answerMrrAt25 = values.answerReciprocalRank();
                    answerNdcgAt25 = values.answerNdcg();
                }
                default -> { }
            }
        });
    }

    public Double getHitRateAt3() {
        return hitRateAt3;
    }

    public void setHitRateAt3(Double hitRateAt3) {
        this.hitRateAt3 = hitRateAt3;
    }

    public Double getHitRateAt5() {
        return hitRateAt5;
    }

    public void setHitRateAt5(Double hitRateAt5) {
        this.hitRateAt5 = hitRateAt5;
    }

    public Double getHitRateAt25() {
        return hitRateAt25;
    }

    public void setHitRateAt25(Double hitRateAt25) {
        this.hitRateAt25 = hitRateAt25;
    }

    public Double getRecallAt3() {
        return recallAt3;
    }

    public void setRecallAt3(Double recallAt3) {
        this.recallAt3 = recallAt3;
    }

    public Double getRecallAt5() {
        return recallAt5;
    }

    public void setRecallAt5(Double recallAt5) {
        this.recallAt5 = recallAt5;
    }

    public Double getRecallAt25() {
        return recallAt25;
    }

    public void setRecallAt25(Double recallAt25) {
        this.recallAt25 = recallAt25;
    }

    public Double getPrecisionAt3() {
        return precisionAt3;
    }

    public void setPrecisionAt3(Double precisionAt3) {
        this.precisionAt3 = precisionAt3;
    }

    public Double getPrecisionAt5() {
        return precisionAt5;
    }

    public void setPrecisionAt5(Double precisionAt5) {
        this.precisionAt5 = precisionAt5;
    }

    public Double getPrecisionAt25() {
        return precisionAt25;
    }

    public void setPrecisionAt25(Double precisionAt25) {
        this.precisionAt25 = precisionAt25;
    }

    public Double getMrr() {
        return mrr;
    }

    public void setMrr(Double mrr) {
        this.mrr = mrr;
    }

    public Double getNdcgAt3() {
        return ndcgAt3;
    }

    public void setNdcgAt3(Double ndcgAt3) {
        this.ndcgAt3 = ndcgAt3;
    }

    public Double getNdcgAt5() {
        return ndcgAt5;
    }

    public void setNdcgAt5(Double ndcgAt5) {
        this.ndcgAt5 = ndcgAt5;
    }

    public Double getNdcgAt25() {
        return ndcgAt25;
    }

    public void setNdcgAt25(Double ndcgAt25) {
        this.ndcgAt25 = ndcgAt25;
    }

    public Double getContextPrecision() {
        return contextPrecision;
    }

    public void setContextPrecision(Double contextPrecision) {
        this.contextPrecision = contextPrecision;
    }

    public Double getContextRecall() {
        return contextRecall;
    }

    public void setContextRecall(Double contextRecall) {
        this.contextRecall = contextRecall;
    }

    public int getTotalQueries() {
        return totalQueries;
    }

    public void setTotalQueries(int totalQueries) {
        this.totalQueries = totalQueries;
    }

    public int getSuccessfulQueries() {
        return successfulQueries;
    }

    public void setSuccessfulQueries(int successfulQueries) {
        this.successfulQueries = successfulQueries;
    }

    public int getFailedQueries() {
        return failedQueries;
    }

    public void setFailedQueries(int failedQueries) {
        this.failedQueries = failedQueries;
    }

    // Getters and setters for Operational Performance Metrics
    public double getAvgTotalLatencyMs() {
        return avgTotalLatencyMs;
    }

    public void setAvgTotalLatencyMs(double avgTotalLatencyMs) {
        this.avgTotalLatencyMs = avgTotalLatencyMs;
    }

    public double getP50LatencyMs() {
        return p50LatencyMs;
    }

    public void setP50LatencyMs(double p50LatencyMs) {
        this.p50LatencyMs = p50LatencyMs;
    }

    public double getP95LatencyMs() {
        return p95LatencyMs;
    }

    public void setP95LatencyMs(double p95LatencyMs) {
        this.p95LatencyMs = p95LatencyMs;
    }

    public double getMaxLatencyMs() {
        return maxLatencyMs;
    }

    public void setMaxLatencyMs(double maxLatencyMs) {
        this.maxLatencyMs = maxLatencyMs;
    }

    public double getAvgEmbeddingLatencyMs() {
        return avgEmbeddingLatencyMs;
    }

    public void setAvgEmbeddingLatencyMs(double avgEmbeddingLatencyMs) {
        this.avgEmbeddingLatencyMs = avgEmbeddingLatencyMs;
    }

    public double getAvgVectorSearchLatencyMs() {
        return avgVectorSearchLatencyMs;
    }

    public void setAvgVectorSearchLatencyMs(double avgVectorSearchLatencyMs) {
        this.avgVectorSearchLatencyMs = avgVectorSearchLatencyMs;
    }

    public double getAvgRerankingLatencyMs() {
        return avgRerankingLatencyMs;
    }

    public void setAvgRerankingLatencyMs(double avgRerankingLatencyMs) {
        this.avgRerankingLatencyMs = avgRerankingLatencyMs;
    }

    public double getAvgRetrievedChunks() {
        return avgRetrievedChunks;
    }

    public void setAvgRetrievedChunks(double avgRetrievedChunks) {
        this.avgRetrievedChunks = avgRetrievedChunks;
    }

    public long getTotalDurationMs() {
        return totalDurationMs;
    }

    public void setTotalDurationMs(long totalDurationMs) {
        this.totalDurationMs = totalDurationMs;
    }

    public int getFailureCount() {
        return failureCount;
    }

    public void setFailureCount(int failureCount) {
        this.failureCount = failureCount;
    }

    public int getTimeoutCount() {
        return timeoutCount;
    }

    public void setTimeoutCount(int timeoutCount) {
        this.timeoutCount = timeoutCount;
    }

    public String getRerankingStrategy() {
        return rerankingStrategy;
    }

    public void setRerankingStrategy(String rerankingStrategy) {
        this.rerankingStrategy = rerankingStrategy;
    }

    public BenchmarkGenerationSummaryDTO getGenerationSummary() {
        return generationSummary;
    }

    public void setGenerationSummary(BenchmarkGenerationSummaryDTO generationSummary) {
        this.generationSummary = generationSummary;
    }

    public Double getHitRateAt10() { return hitRateAt10; }
    public void setHitRateAt10(Double hitRateAt10) { this.hitRateAt10 = hitRateAt10; }
    public Double getHitRateAt20() { return hitRateAt20; }
    public void setHitRateAt20(Double hitRateAt20) { this.hitRateAt20 = hitRateAt20; }
    public Double getRecallAt10() { return recallAt10; }
    public void setRecallAt10(Double recallAt10) { this.recallAt10 = recallAt10; }
    public Double getRecallAt20() { return recallAt20; }
    public void setRecallAt20(Double recallAt20) { this.recallAt20 = recallAt20; }
    public Double getNdcgAt10() { return ndcgAt10; }
    public void setNdcgAt10(Double ndcgAt10) { this.ndcgAt10 = ndcgAt10; }
    public Double getAllEvidenceHitRate() { return allEvidenceHitRate; }
    public void setAllEvidenceHitRate(Double allEvidenceHitRate) { this.allEvidenceHitRate = allEvidenceHitRate; }
    public Double getSuppliedSpanFraction() { return suppliedSpanFraction; }
    public void setSuppliedSpanFraction(Double suppliedSpanFraction) { this.suppliedSpanFraction = suppliedSpanFraction; }
    public Double getSuppliedAllEvidenceHitRate() { return suppliedAllEvidenceHitRate; }
    public void setSuppliedAllEvidenceHitRate(Double suppliedAllEvidenceHitRate) { this.suppliedAllEvidenceHitRate = suppliedAllEvidenceHitRate; }
    public Double getEdgePrecision() { return edgePrecision; }
    public void setEdgePrecision(Double edgePrecision) { this.edgePrecision = edgePrecision; }
    public Double getEdgeRecall() { return edgeRecall; }
    public void setEdgeRecall(Double edgeRecall) { this.edgeRecall = edgeRecall; }
    public Double getAnswerHitRateAt3() { return answerHitRateAt3; }
    public void setAnswerHitRateAt3(Double answerHitRateAt3) { this.answerHitRateAt3 = answerHitRateAt3; }
    public Double getAnswerHitRateAt5() { return answerHitRateAt5; }
    public void setAnswerHitRateAt5(Double answerHitRateAt5) { this.answerHitRateAt5 = answerHitRateAt5; }
    public Double getAnswerHitRateAt10() { return answerHitRateAt10; }
    public void setAnswerHitRateAt10(Double answerHitRateAt10) { this.answerHitRateAt10 = answerHitRateAt10; }
    public Double getAnswerHitRateAt20() { return answerHitRateAt20; }
    public void setAnswerHitRateAt20(Double answerHitRateAt20) { this.answerHitRateAt20 = answerHitRateAt20; }
    public Double getAnswerHitRateAt25() { return answerHitRateAt25; }
    public void setAnswerHitRateAt25(Double answerHitRateAt25) { this.answerHitRateAt25 = answerHitRateAt25; }
    public Double getAnswerMrrAt3() { return answerMrrAt3; }
    public void setAnswerMrrAt3(Double answerMrrAt3) { this.answerMrrAt3 = answerMrrAt3; }
    public Double getAnswerMrrAt5() { return answerMrrAt5; }
    public void setAnswerMrrAt5(Double answerMrrAt5) { this.answerMrrAt5 = answerMrrAt5; }
    public Double getAnswerMrrAt10() { return answerMrrAt10; }
    public void setAnswerMrrAt10(Double answerMrrAt10) { this.answerMrrAt10 = answerMrrAt10; }
    public Double getAnswerMrrAt20() { return answerMrrAt20; }
    public void setAnswerMrrAt20(Double answerMrrAt20) { this.answerMrrAt20 = answerMrrAt20; }
    public Double getAnswerMrrAt25() { return answerMrrAt25; }
    public void setAnswerMrrAt25(Double answerMrrAt25) { this.answerMrrAt25 = answerMrrAt25; }
    public Double getAnswerNdcgAt3() { return answerNdcgAt3; }
    public void setAnswerNdcgAt3(Double answerNdcgAt3) { this.answerNdcgAt3 = answerNdcgAt3; }
    public Double getAnswerNdcgAt5() { return answerNdcgAt5; }
    public void setAnswerNdcgAt5(Double answerNdcgAt5) { this.answerNdcgAt5 = answerNdcgAt5; }
    public Double getAnswerNdcgAt10() { return answerNdcgAt10; }
    public void setAnswerNdcgAt10(Double answerNdcgAt10) { this.answerNdcgAt10 = answerNdcgAt10; }
    public Double getAnswerNdcgAt20() { return answerNdcgAt20; }
    public void setAnswerNdcgAt20(Double answerNdcgAt20) { this.answerNdcgAt20 = answerNdcgAt20; }
    public Double getAnswerNdcgAt25() { return answerNdcgAt25; }
    public void setAnswerNdcgAt25(Double answerNdcgAt25) { this.answerNdcgAt25 = answerNdcgAt25; }
    public Double getMap() { return map; }
    public void setMap(Double map) { this.map = map; }
    public Integer getDegradedDenseFallbackCount() { return degradedDenseFallbackCount; }
    public void setDegradedDenseFallbackCount(Integer degradedDenseFallbackCount) { this.degradedDenseFallbackCount = degradedDenseFallbackCount; }
    public Integer getDegradedSparseFallbackCount() { return degradedSparseFallbackCount; }
    public void setDegradedSparseFallbackCount(Integer degradedSparseFallbackCount) { this.degradedSparseFallbackCount = degradedSparseFallbackCount; }
    public Integer getGraphFallbackCount() { return graphFallbackCount; }
    public void setGraphFallbackCount(Integer graphFallbackCount) { this.graphFallbackCount = graphFallbackCount; }
    public Integer getRerankerFallbackCount() { return rerankerFallbackCount; }
    public void setRerankerFallbackCount(Integer rerankerFallbackCount) { this.rerankerFallbackCount = rerankerFallbackCount; }
}
