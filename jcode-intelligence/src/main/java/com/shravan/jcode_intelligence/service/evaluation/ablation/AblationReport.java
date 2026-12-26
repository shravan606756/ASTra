package com.shravan.jcode_intelligence.service.evaluation.ablation;

import com.shravan.jcode_intelligence.dto.response.QueryBenchmarkResultDTO;
import com.shravan.jcode_intelligence.dto.response.CutoffMetricsDTO;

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
            long peakHeapBytes
    ) {}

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

    public record ArmEvaluationResult(
            AblationArm arm,
            PinnedRunMetadata pinnedMetadata,
            ArmEvaluationMetrics metrics,
            FailureAndFallbackCounts failuresAndFallbacks,
            List<QueryBenchmarkResultDTO> queryResults
    ) {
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
