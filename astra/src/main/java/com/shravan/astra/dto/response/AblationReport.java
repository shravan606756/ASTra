package com.shravan.astra.dto.response;

import com.shravan.astra.service.evaluation.ablation.AblationArm;
import com.shravan.astra.service.evaluation.ablation.QueryObservation;
import io.swagger.v3.oas.annotations.media.Schema;


import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Strongly typed reports, pinned provenance metadata, failure/fallback counts, and formatted
 * comparison tables for controlled multi-arm ablation evaluation ({@code A2} through {@code A10}).
 */
public final class AblationReport {

    private AblationReport() {}

    public enum WarmColdState {
        COLD,
        WARM
    }

    public record HardwareFingerprint(
            String osName,
            String osArch,
            String javaVersion,
            int availableProcessors,
            long maxHeapBytes
    ) {
        public static HardwareFingerprint captureCurrent() {
            return new HardwareFingerprint(
                    System.getProperty("os.name", "unknown"),
                    System.getProperty("os.arch", "unknown"),
                    System.getProperty("java.version", "unknown"),
                    Runtime.getRuntime().availableProcessors(),
                    Runtime.getRuntime().maxMemory()
            );
        }
    }

    public record JudgeSettings(
            String judgeModel,
            double temperature,
            boolean revisionAwareCitationValidation,
            String judgeTemplateDigest
    ) {}

    public record ArmInvariantConfig(
            String repositoryId,
            String indexedContentDigest,
            String rerankingStrategy,
            int finalTopK,
            int maxContextDocuments,
            int maxContextSize,
            int reservedResponseSize,
            String sourceRoot,
            String sourceRevision,
            String embeddingModel,
            String generationModel,
            JudgeSettings judgeSettings,
            WarmColdState warmColdState,
            long indexTimeMs,
            long peakHeapBytes,
            boolean evaluateGeneration
    ) {
        public ArmInvariantConfig {
            if (repositoryId == null || repositoryId.isBlank()) {
                throw new IllegalArgumentException("repositoryId must not be null or blank");
            }
            if (indexedContentDigest == null || indexedContentDigest.isBlank()) {
                throw new IllegalArgumentException("indexedContentDigest must be pinned across arms");
            }
            if (rerankingStrategy == null || rerankingStrategy.isBlank()) {
                rerankingStrategy = "heuristic";
            }
            if (finalTopK <= 0) {
                throw new IllegalArgumentException("finalTopK must be > 0");
            }
            if (maxContextDocuments <= 0 || maxContextSize <= 0 || reservedResponseSize < 0) {
                throw new IllegalArgumentException("Prompt limits must be positive");
            }
            warmColdState = warmColdState != null ? warmColdState : WarmColdState.COLD;
        }
    }

    /**
     * Pinned provenance and effective per-arm policy metadata emitted alongside each arm's results.
     * {@code graphMinScoreThreshold} and {@code legacyRankOnly} record the arm's actual resolved
     * threshold and rank-only {@code LEGACY} flag; older manifests may omit them ({@code null}).
     */
    public record PinnedRunMetadata(
            String armId,
            String armDescription,
            String policyChecksum,
            String indexedContentDigest,
            String rerankingStrategy,
            int finalTopK,
            int maxContextDocuments,
            int maxContextSize,
            int reservedResponseSize,
            String embeddingModel,
            String generationModel,
            JudgeSettings judgeSettings,
            String sourceRevision,
            String revisionStatus,
            HardwareFingerprint hardware,
            WarmColdState warmColdState,
            long indexTimeMs,
            long peakHeapBytes,
            @Schema(types = {"number", "null"},
                    description = "Effective graph minimum score threshold applied to this arm. Tier-3 relaxation applies only to arms with graphMaxTier >= 3.")
            Double graphMinScoreThreshold,
            @Schema(types = {"boolean", "null"},
                    description = "Whether isolated rank-only LEGACY scoring was active for this arm.")
            Boolean legacyRankOnly
    ) {
        /** Backward-compatible constructor omitting {@code graphMinScoreThreshold} and {@code legacyRankOnly}. */
        public PinnedRunMetadata(
                String armId,
                String armDescription,
                String policyChecksum,
                String indexedContentDigest,
                String rerankingStrategy,
                int finalTopK,
                int maxContextDocuments,
                int maxContextSize,
                int reservedResponseSize,
                String embeddingModel,
                String generationModel,
                JudgeSettings judgeSettings,
                String sourceRevision,
                String revisionStatus,
                HardwareFingerprint hardware,
                WarmColdState warmColdState,
                long indexTimeMs,
                long peakHeapBytes
        ) {
            this(armId, armDescription, policyChecksum, indexedContentDigest, rerankingStrategy,
                    finalTopK, maxContextDocuments, maxContextSize, reservedResponseSize,
                    embeddingModel, generationModel, judgeSettings, sourceRevision, revisionStatus,
                    hardware, warmColdState, indexTimeMs, peakHeapBytes, null, null);
        }
    }

    public record FailureAndFallbackCounts(
            int failedQueries,
            int timeoutQueries,
            int failedGenerations,
            int degradedDenseFallbacks,
            int degradedSparseFallbacks,
            int graphFallbacks,
            int rerankerFallbacks,
            int skippedCitations,
            int graphNotRunCount
    ) {
        public FailureAndFallbackCounts(
                int failedQueries,
                int timeoutQueries,
                int failedGenerations,
                int degradedDenseFallbacks,
                int degradedSparseFallbacks,
                int graphFallbacks,
                int rerankerFallbacks,
                int skippedCitations
        ) {
            this(failedQueries, timeoutQueries, failedGenerations, degradedDenseFallbacks,
                    degradedSparseFallbacks, graphFallbacks, rerankerFallbacks, skippedCitations, 0);
        }

        public int totalFallbacks() {
            return degradedDenseFallbacks + degradedSparseFallbacks + graphFallbacks + rerankerFallbacks;
        }
    }

    public record ArmEvaluationMetrics(
            Double recallAt5,
            Double recallAt10,
            Double recallAt20,
            Double mrr,
            Double ndcgAt10,
            Double suppliedSpanFraction,
            Double allEvidenceHitRate,
            Double suppliedAllEvidenceHitRate,
            Double contextPrecision,
            Double edgePrecision,
            Double edgeRecall,
            Double faithfulness,
            Double citationPrecision,
            Double citationRecall,
            double p50LatencyMs,
            double p95LatencyMs,
            long totalPromptTokens,
            double avgPromptTokens,
            long indexTimeMs,
            long peakHeapBytes,
            int signatureOnlyMatchedCount,
            Double citationCorrectness,
            Double map,
            Map<Integer, CutoffMetricsDTO> cutoffMetrics
    ) {
        public ArmEvaluationMetrics(
                Double recallAt5,
                Double recallAt10,
                Double recallAt20,
                Double mrr,
                Double ndcgAt10,
                Double suppliedSpanFraction,
                Double allEvidenceHitRate,
                Double suppliedAllEvidenceHitRate,
                Double contextPrecision,
                Double edgePrecision,
                Double edgeRecall,
                Double faithfulness,
                Double citationPrecision,
                Double citationRecall,
                double p50LatencyMs,
                double p95LatencyMs,
                long totalPromptTokens,
                double avgPromptTokens,
                long indexTimeMs,
                long peakHeapBytes,
                int signatureOnlyMatchedCount
        ) {
            this(recallAt5, recallAt10, recallAt20, mrr, ndcgAt10,
                    suppliedSpanFraction, allEvidenceHitRate, suppliedAllEvidenceHitRate,
                    contextPrecision, edgePrecision, edgeRecall,
                    faithfulness, citationPrecision, citationRecall,
                    p50LatencyMs, p95LatencyMs, totalPromptTokens, avgPromptTokens,
                    indexTimeMs, peakHeapBytes, signatureOnlyMatchedCount, null, null, null);
        }

        public ArmEvaluationMetrics(
                Double recallAt5,
                Double recallAt10,
                Double recallAt20,
                Double mrr,
                Double ndcgAt10,
                Double suppliedSpanFraction,
                Double allEvidenceHitRate,
                Double suppliedAllEvidenceHitRate,
                Double contextPrecision,
                Double edgePrecision,
                Double edgeRecall,
                Double faithfulness,
                Double citationPrecision,
                Double citationRecall,
                double p50LatencyMs,
                double p95LatencyMs,
                long totalPromptTokens,
                double avgPromptTokens,
                long indexTimeMs,
                long peakHeapBytes,
                int signatureOnlyMatchedCount,
                Double citationCorrectness
        ) {
            this(recallAt5, recallAt10, recallAt20, mrr, ndcgAt10,
                    suppliedSpanFraction, allEvidenceHitRate, suppliedAllEvidenceHitRate,
                    contextPrecision, edgePrecision, edgeRecall,
                    faithfulness, citationPrecision, citationRecall,
                    p50LatencyMs, p95LatencyMs, totalPromptTokens, avgPromptTokens,
                    indexTimeMs, peakHeapBytes, signatureOnlyMatchedCount, citationCorrectness, null, null);
        }
    }

    public record ArmExecutionTiming(
            String armId,
            String queryId,
            int executionIndex,
            long rawLatencyMs
    ) {}

    public record Percentiles(double p50, double p95, double p99) {
        public static Percentiles of(List<Double> samples) {
            var sorted = samples.stream().sorted().toList();
            if (sorted.isEmpty()) throw new IllegalArgumentException("Empty sample");
            return new Percentiles(at(sorted, 50), at(sorted, 95), at(sorted, 99));
        }

        private static double at(List<Double> sorted, int percentile) {
            return sorted.get((int) Math.ceil(sorted.size() * percentile / 100.0) - 1);
        }
    }

    public record ArmEvaluationResult(
            AblationArm arm,
            PinnedRunMetadata pinnedMetadata,
            ArmEvaluationMetrics metrics,
            FailureAndFallbackCounts failuresAndFallbacks,
            List<QueryBenchmarkResultDTO> queryResults
    ) {
        @com.fasterxml.jackson.annotation.JsonProperty("stageLatencyMs")
        public Map<String, Percentiles> stageLatencyMs() {
            Map<String, List<Double>> samples = new java.util.TreeMap<>();
            queryResults.stream().map(QueryBenchmarkResultDTO::getObservation)
                    .filter(java.util.Objects::nonNull).forEach(o -> o.latencyMs().forEach((stage, value) ->
                        samples.computeIfAbsent(stage, ignored -> new java.util.ArrayList<>()).add(value)));
            Map<String, Percentiles> result = new java.util.TreeMap<>();
            samples.forEach((stage, values) -> result.put(stage, Percentiles.of(values)));
            return result;
        }

        @com.fasterxml.jackson.annotation.JsonProperty("memoryHighWater")
        public Map<String, Long> memoryHighWater() {
            var samples = queryResults.stream().map(QueryBenchmarkResultDTO::getObservation)
                    .filter(java.util.Objects::nonNull).toList();
            return Map.of("sampledHeapBytes", samples.stream().mapToLong(QueryObservation::sampledPeakHeapBytes).max().orElse(0),
                    "estimatedGraphCacheBytes", samples.stream().mapToLong(QueryObservation::estimatedGraphCacheBytes).max().orElse(0));
        }

        public ArmEvaluationResult {
            queryResults = queryResults != null ? List.copyOf(queryResults) : List.of();
        }
    }

    public record AblationSuiteReport(
            String suiteName,
            String repositoryId,
            ArmInvariantConfig invariants,
            List<ArmEvaluationResult> armResults,
            List<ArmExecutionTiming> executionOrder,
            String tier3ComparisonStatus
    ) {
        public AblationSuiteReport(String suiteName,
                                   String repositoryId,
                                   ArmInvariantConfig invariants,
                                   List<ArmEvaluationResult> armResults) {
            this(suiteName, repositoryId, invariants, armResults, List.of(), null);
        }

        /** Pair corresponding occurrences of the same query. A failed baseline is never treated as empty evidence. */
        @com.fasterxml.jackson.annotation.JsonProperty("graphExclusiveAnswers")
        public List<ExclusiveAnswers> graphExclusiveAnswers() {
            var arms = new EnumMap<AblationArm, ArmEvaluationResult>(AblationArm.class);
            armResults.forEach(result -> arms.put(result.arm(), result));
            var graph = arms.get(AblationArm.A9);
            List<ExclusiveAnswers> result = new ArrayList<>();
            if (graph == null) return result;
            for (var baseline : List.of(AblationArm.A5, AblationArm.A6)) {
                if (!arms.containsKey(baseline)) continue;
                var control = arms.get(baseline).queryResults();
                if (control.size() != graph.queryResults().size()) throw new IllegalStateException("Unpaired arms");
                for (int i = 0; i < control.size(); i++) {
                    var row = graph.queryResults().get(i);
                    var ref = control.get(i);
                    if (!java.util.Objects.equals(row.getQueryId(), ref.getQueryId()))
                        throw new IllegalStateException("Unpaired query identifiers");
                    var a = row.getObservation();
                    var b = ref.getObservation();
                    if (a == null || b == null) continue;
                    result.add(new ExclusiveAnswers(row.getQueryId(), i, baseline,
                            difference(a.candidates().answerIds(), b.candidates().answerIds()),
                            difference(a.ranked().answerIds(), b.ranked().answerIds()),
                            difference(a.delivered().answerIds(), b.delivered().answerIds())));
                }
            }
            return result;
        }

        private static java.util.Set<Integer> difference(java.util.Set<Integer> ids, java.util.Set<Integer> other) {
            var result = new java.util.TreeSet<>(ids);
            result.removeAll(other);
            return result;
        }

        public record ExclusiveAnswers(String queryId, int sampleIndex, AblationArm baseline,
                                       java.util.Set<Integer> candidates, java.util.Set<Integer> ranked,
                                       java.util.Set<Integer> delivered) {}

        public AblationSuiteReport {
            armResults = armResults != null ? List.copyOf(armResults) : List.of();
            executionOrder = executionOrder != null ? List.copyOf(executionOrder) : List.of();
        }

        public String formatMarkdownTable() {
            StringBuilder sb = new StringBuilder();
            sb.append("# Ablation Report: ").append(suiteName).append(" (repo=").append(repositoryId).append(")\n");
            sb.append("- IndexedContentDigest: ").append(invariants.indexedContentDigest()).append('\n');
            sb.append("- Reranker: ").append(invariants.rerankingStrategy())
                    .append(" | FinalTopK: ").append(invariants.finalTopK())
                    .append(" | PromptLimits: maxDocs=").append(invariants.maxContextDocuments())
                    .append(", maxChars=").append(invariants.maxContextSize())
                    .append(", reserve=").append(invariants.reservedResponseSize()).append('\n');
            sb.append("- SourceRevision: ").append(invariants.sourceRevision())
                    .append(" | Warm/Cold: ").append(invariants.warmColdState())
                    .append(" | IndexTimeMs: ").append(invariants.indexTimeMs())
                    .append(" | PeakHeapBytes: ").append(invariants.peakHeapBytes()).append('\n');
            if (tier3ComparisonStatus != null && !tier3ComparisonStatus.isBlank()) {
                sb.append("- Tier3Comparison (A10): ").append(tier3ComparisonStatus).append('\n');
            }
            if (!executionOrder.isEmpty()) {
                sb.append("- ExecutionOrderSamples: ").append(executionOrder.size())
                        .append(" (alternating/rotated across samples)\n");
            }
            sb.append("| Arm | R@5 | R@10 | R@20 | MRR | nDCG@10 | SuppliedSpan | AllEvHR | CtxPrec | EdgeP | EdgeR | Faith | CiteP | CiteCorr | CiteR | p50(ms) | p95(ms) | PromptTok | Fail | Fallbacks | PolicySHA |\n");
            sb.append("| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |\n");
            for (ArmEvaluationResult r : armResults) {
                ArmEvaluationMetrics m = r.metrics();
                FailureAndFallbackCounts f = r.failuresAndFallbacks();
                sb.append(String.format(Locale.ROOT,
                        "| %s | %s | %s | %s | %s | %s | %s | %s | %s | %s | %s | %s | %s | %s | %s | %.1f | %.1f | %d (%.1f) | %d | d=%d,s=%d,g=%d,r=%d | %s |\n",
                        r.arm().getArmId(),
                        fmt(m.recallAt5()), fmt(m.recallAt10()), fmt(m.recallAt20()),
                        fmt(m.mrr()), fmt(m.ndcgAt10()),
                        fmt(m.suppliedSpanFraction()), fmt(m.allEvidenceHitRate()), fmt(m.contextPrecision()),
                        fmt(m.edgePrecision()), fmt(m.edgeRecall()),
                        fmt(m.faithfulness()), fmt(m.citationPrecision()), fmt(m.citationCorrectness()), fmt(m.citationRecall()),
                        m.p50LatencyMs(), m.p95LatencyMs(),
                        m.totalPromptTokens(), m.avgPromptTokens(),
                        f.failedQueries() + f.failedGenerations(),
                        f.degradedDenseFallbacks(), f.degradedSparseFallbacks(), f.graphFallbacks(), f.rerankerFallbacks(),
                        r.pinnedMetadata().policyChecksum().substring(0, 12)));
            }
            if (armResults.stream().anyMatch(r -> r.metrics().cutoffMetrics() != null)) {
                sb.append("\n| Arm | Cutoff | Hit Rate | Recall | Precision | MRR | nDCG | MAP | Answer HR | Answer MRR | Answer nDCG |\n");
                sb.append("| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |\n");
                for (ArmEvaluationResult result : armResults) {
                    if (result.metrics().cutoffMetrics() == null) continue;
                    result.metrics().cutoffMetrics().entrySet().stream().sorted(Map.Entry.comparingByKey())
                            .forEach(entry -> {
                                CutoffMetricsDTO m = entry.getValue();
                                sb.append(String.format(Locale.ROOT, "| %s | %d | %s | %s | %s | %s | %s | %s | %s | %s | %s |%n",
                                        result.arm().getArmId(), entry.getKey(), fmt(m.hitRate()), fmt(m.recall()),
                                        fmt(m.precision()), fmt(m.reciprocalRank()), fmt(m.ndcg()), fmt(m.averagePrecision()),
                                        fmt(m.answerHitRate()), fmt(m.answerReciprocalRank()), fmt(m.answerNdcg())));
                            });
                }
            }
            return sb.toString();
        }

        private static String fmt(Double v) {
            return v != null ? String.format(Locale.ROOT, "%.4f", v) : "-";
        }
    }
}
