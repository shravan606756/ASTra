package com.shravan.jcode_intelligence.service.evaluation.ablation;

import com.shravan.jcode_intelligence.config.IntentRetrievalConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.dto.request.BenchmarkRequest;
import com.shravan.jcode_intelligence.dto.request.ChatMode;
import com.shravan.jcode_intelligence.dto.response.BenchmarkGenerationSummaryDTO;
import com.shravan.jcode_intelligence.dto.response.BenchmarkSummaryDTO;
import com.shravan.jcode_intelligence.dto.response.CitationValidationDTO;
import com.shravan.jcode_intelligence.dto.response.QueryBenchmarkResultDTO;
import com.shravan.jcode_intelligence.dto.response.QueryBenchmarkResultDTO.QueryOperationalMetricsDTO;
import com.shravan.jcode_intelligence.dto.response.QueryBenchmarkResultDTO.QueryQualityMetricsDTO;
import com.shravan.jcode_intelligence.dto.response.QueryBenchmarkResultDTO.RetrievedChunkDTO;
import com.shravan.jcode_intelligence.graph.CodeGraphStore;
import com.shravan.jcode_intelligence.llm.PromptBuilder;
import com.shravan.jcode_intelligence.llm.PromptContextResult;
import com.shravan.jcode_intelligence.model.QueryIntent;
import com.shravan.jcode_intelligence.model.RetrievalStrategy;
import com.shravan.jcode_intelligence.model.benchmark.BenchmarkQueryDefinition;
import com.shravan.jcode_intelligence.model.benchmark.BenchmarkSuite;
import com.shravan.jcode_intelligence.service.RetrievalConstants;
import com.shravan.jcode_intelligence.service.RetrievalEvaluator;
import com.shravan.jcode_intelligence.service.RetrievalService;
import com.shravan.jcode_intelligence.service.evaluation.ablation.AblationReport.*;
import com.shravan.jcode_intelligence.service.evaluation.generation.GenerationBenchmarkRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.*;

/**
 * Controlled multi-arm evaluation runner comparing {@link AblationArm#A2} through
 * {@link AblationArm#A10} under strictly pinned shared invariants:
 * identical indexed content, reranker, final top-K, and prompt limits.
 *
 * <p>Computes retrieval quality (Recall@5/10/20, MRR, nDCG@10, all-evidence hit rate,
 * context precision), post-trim prompt coverage (fraction of required spans supplied after
 * prompt trimming with signature-only evidence restricted to shown spans), code-graph
 * edge precision/recall, operational telemetry (p50/p95 latency, prompt tokens, index time,
 * peak heap), failure/fallback counts, and optionally delegates citation and faithfulness
 * judging to the existing revision-aware {@link GenerationBenchmarkRunner}.
 */
public class AblationBenchmarkRunner {

    private static final Logger log = LoggerFactory.getLogger(AblationBenchmarkRunner.class);

    private final RetrievalService retrievalService;
    private final RetrievalEvaluator evaluator;
    private final PromptBuilder promptBuilder;
    private final RetrievalConfig retrievalConfig;
    private final IntentRetrievalConfig intentConfig;
    private final CodeGraphStore codeGraphStore;
    private final GenerationBenchmarkRunner generationBenchmarkRunner;

    public AblationBenchmarkRunner(
            RetrievalService retrievalService,
            RetrievalEvaluator evaluator,
            PromptBuilder promptBuilder,
            RetrievalConfig retrievalConfig,
            IntentRetrievalConfig intentConfig,
            CodeGraphStore codeGraphStore,
            GenerationBenchmarkRunner generationBenchmarkRunner
    ) {
        this.retrievalService = Objects.requireNonNull(retrievalService, "retrievalService must not be null");
        this.evaluator = evaluator != null ? evaluator : new RetrievalEvaluator();
        this.promptBuilder = Objects.requireNonNull(promptBuilder, "promptBuilder must not be null");
        this.retrievalConfig = retrievalConfig != null ? retrievalConfig : new RetrievalConfig();
        this.intentConfig = intentConfig != null ? intentConfig : new IntentRetrievalConfig();
        this.codeGraphStore = codeGraphStore;
        this.generationBenchmarkRunner = generationBenchmarkRunner;
    }

    /**
     * Captures elapsed indexing duration and peak JVM heap usage while executing {@code indexingAction}.
     */
    public static IndexingMeasurement measureIndexing(Runnable indexingAction) {
        Objects.requireNonNull(indexingAction, "indexingAction must not be null");
        resetHeapPeaks();
        long peakBefore = readHeapUsedOrPeakBytes();
        long start = System.currentTimeMillis();
        indexingAction.run();
        long elapsed = Math.max(0L, System.currentTimeMillis() - start);
        long peakAfter = Math.max(peakBefore, readHeapUsedOrPeakBytes());
        return new IndexingMeasurement(elapsed, peakAfter);
    }

    public record IndexingMeasurement(long indexTimeMs, long peakHeapBytes) {}

    /**
     * Executes all standard arms ({@code A2} through {@code A10}) against {@code suite} using
     * the same indexed content, reranker, final top-K, and prompt limits.
     */
    public AblationSuiteReport runStandardSuite(BenchmarkSuite suite, ArmInvariantConfig invariants) {
        return runArms(suite, AblationArm.standardSequence(), invariants);
    }

    /**
     * Executes the requested list of {@link AblationArm}s against {@code suite} under identical invariants.
     */
    public AblationSuiteReport runArms(BenchmarkSuite suite, List<AblationArm> arms, ArmInvariantConfig invariants) {
        Objects.requireNonNull(suite, "suite must not be null");
        Objects.requireNonNull(invariants, "invariants must not be null");
        if (arms == null || arms.isEmpty()) {
            throw new IllegalArgumentException("At least one AblationArm is required");
        }
        List<BenchmarkQueryDefinition> queries = suite.getQueries() != null ? suite.getQueries() : List.of();
        if (queries.isEmpty()) {
            throw new IllegalArgumentException("BenchmarkSuite must contain at least one query");
        }

        HardwareFingerprint hardware = HardwareFingerprint.captureCurrent();
        List<ArmEvaluationResult> armResults = new ArrayList<>(arms.size());

        // Snapshot caller configuration so shared beans are always cleanly restored
        ConfigSnapshot origSnapshot = ConfigSnapshot.capture(retrievalConfig, intentConfig, promptBuilder);
        try {
            // Pin prompt limits once across ALL arms A2..A10
            promptBuilder.setMaxContextDocuments(invariants.maxContextDocuments());
            promptBuilder.setMaxContextSize(invariants.maxContextSize());
            promptBuilder.setReservedResponseSize(invariants.reservedResponseSize());

            for (AblationArm arm : arms) {
                armResults.add(runSingleArm(suite, queries, arm, invariants, hardware));
            }
        } finally {
            origSnapshot.restore(retrievalConfig, intentConfig, promptBuilder);
        }

        return new AblationSuiteReport(
                suite.getSuiteName() != null ? suite.getSuiteName() : "ablation",
                invariants.repositoryId(),
                invariants,
                armResults
        );
    }

    private ArmEvaluationResult runSingleArm(BenchmarkSuite suite,
                                             List<BenchmarkQueryDefinition> queries,
                                             AblationArm arm,
                                             ArmInvariantConfig invariants,
                                             HardwareFingerprint hardware) {
        arm.applyTo(retrievalConfig, intentConfig);
        String repoId = invariants.repositoryId();
        String policyChecksum = arm.computePolicyChecksum(retrievalConfig, intentConfig, invariants);

        if (invariants.warmColdState() == WarmColdState.COLD && codeGraphStore != null) {
            codeGraphStore.evictCache(repoId);
        } else if (invariants.warmColdState() == WarmColdState.WARM) {
            int warmCount = Math.min(2, queries.size());
            for (int i = 0; i < warmCount; i++) {
                try {
                    retrievalService.retrieveWithDiagnostics(
                            queries.get(i).getQuery(),
                            Math.max(invariants.finalTopK(), 20),
                            repoId,
                            ChatMode.AUTO,
                            arm.getStrategy(),
                            invariants.rerankingStrategy()
                    );
                } catch (Exception ignored) {
                    // Warm-up failure is non-fatal; timed run records actual failures
                }
            }
        }

        List<QueryBenchmarkResultDTO> queryResults = new ArrayList<>(queries.size());
        List<GenerationBenchmarkRunner.RetainedBenchmarkQuery> retainedForGen = new ArrayList<>();
        int timeoutCount = 0;
        int degradedDenseFallbacks = 0;
        int degradedSparseFallbacks = 0;
        int graphFallbacks = 0;
        int rerankerFallbacks = 0;
        long totalEstimatedPromptTokens = 0L;
        int totalSigOnlyMatches = 0;
        int retrievalDepth = Math.max(invariants.finalTopK(), 20);

        long armStart = System.currentTimeMillis();
        for (BenchmarkQueryDefinition bq : queries) {
            long qStart = System.currentTimeMillis();
            List<RetrievedChunkDTO> chunkDtos = new ArrayList<>();
            boolean hasGroundTruth = bq.getRelevantChunks() != null && !bq.getRelevantChunks().isEmpty();

            try {
                RetrievalService.RetrievalDiagnostics diag = retrievalService.retrieveWithDiagnostics(
                        bq.getQuery(),
                        retrievalDepth,
                        repoId,
                        ChatMode.AUTO,
                        arm.getStrategy(),
                        invariants.rerankingStrategy()
                );

                long qLatency = Math.max(diag.durationMs(), System.currentTimeMillis() - qStart);
                List<Document> rankedDocs = diag.documents() != null ? diag.documents() : List.of();
                QueryIntent intent = diag.intent() != null ? diag.intent() : QueryIntent.UNKNOWN;

                // Track fallback counts accurately
                if (diag.fallbackReason() != null
                        || (!invariants.rerankingStrategy().equalsIgnoreCase(diag.actualReranker())
                        && "cross-encoder".equalsIgnoreCase(invariants.rerankingStrategy()))) {
                    rerankerFallbacks++;
                }
                if (arm.isGraphEnabled() && diag.graphStatus() != null
                        && !"COHERENT".equalsIgnoreCase(diag.graphStatus())) {
                    graphFallbacks++;
                }
                if (hasRouteStatus(rankedDocs, RetrievalConstants.STATUS_DEGRADED_DENSE_FAILED)) {
                    degradedDenseFallbacks++;
                }
                if (hasRouteStatus(rankedDocs, RetrievalConstants.STATUS_DEGRADED_SPARSE_UNAVAILABLE)) {
                    degradedSparseFallbacks++;
                }

                // Evaluate retrieval metrics (Recall@5/10/20, MRR, nDCG@10, Context Precision, All-Evidence Hit Rate)
                QueryQualityMetricsDTO qm = hasGroundTruth
                        ? evaluator.evaluateQuery(rankedDocs, bq.getRelevantChunks(), chunkDtos, invariants.finalTopK())
                        : new QueryQualityMetricsDTO();
                if (!hasGroundTruth) {
                    evaluator.populateRetrievedChunks(rankedDocs, chunkDtos, invariants.finalTopK());
                }

                // Enforce identical final top K boundary before prompt building
                int topKLimit = Math.min(invariants.finalTopK(), rankedDocs.size());
                List<Document> finalTopKDocs = new ArrayList<>(rankedDocs.subList(0, topKLimit));

                // Build prompt under pinned PromptBuilder limits and evaluate supplied span coverage + edges
                PromptContextResult promptResult = promptBuilder.buildPromptContext(
                        bq.getQuery(), finalTopKDocs, repoId, intent, true);
                List<Document> suppliedDocs = promptResult.suppliedDocuments();

                RetrievalEvaluator.SuppliedAndEdgeMetrics suppliedMetrics = evaluator.evaluateSuppliedAndEdges(
                        suppliedDocs, bq.getRelevantChunks(), bq.getExpectedEdges());

                qm.setSuppliedSpanFraction(suppliedMetrics.suppliedSpanFraction());
                qm.setSuppliedAllEvidenceHit(suppliedMetrics.suppliedAllEvidenceHit());
                qm.setEdgePrecision(suppliedMetrics.edgePrecision());
                qm.setEdgeRecall(suppliedMetrics.edgeRecall());
                qm.setSignatureOnlyMatchedCount(suppliedMetrics.signatureOnlyMatchedCount());
                totalSigOnlyMatches += suppliedMetrics.signatureOnlyMatchedCount();

                int estPromptTokens = estimatePromptTokens(promptResult.promptText());
                totalEstimatedPromptTokens += estPromptTokens;

                QueryOperationalMetricsDTO op = new QueryOperationalMetricsDTO(
                        qLatency,
                        0L,
                        diag.candidateRetrievalLatencyMs(),
                        diag.rerankingLatencyMs(),
                        finalTopKDocs.size(),
                        diag.rawDocuments() != null ? diag.rawDocuments().size() : null
                );

                QueryBenchmarkResultDTO resDto = new QueryBenchmarkResultDTO(
                        bq.getQueryId(),
                        bq.getQuery(),
                        bq.getCategory(),
                        bq.getExpectedIntent(),
                        intent.name(),
                        bq.getExpectedIntent() != null && bq.getExpectedIntent().equalsIgnoreCase(intent.name()),
                        "SUCCESS",
                        null,
                        chunkDtos,
                        hasGroundTruth || (bq.getExpectedEdges() != null && !bq.getExpectedEdges().isEmpty()) ? qm : null,
                        op
                );
                resDto.setHasGroundTruth(hasGroundTruth);
                resDto.setPromptTokens(estPromptTokens);
                queryResults.add(resDto);

                if (invariants.evaluateGeneration() && generationBenchmarkRunner != null) {
                    retainedForGen.add(new GenerationBenchmarkRunner.RetainedBenchmarkQuery(
                            bq, resDto, finalTopKDocs, intent, repoId));
                }
            } catch (Exception ex) {
                long qLatency = System.currentTimeMillis() - qStart;
                if (isTimeout(ex.getMessage())) {
                    timeoutCount++;
                }
                log.warn("[ABLATION {}] Query '{}' failed: {}", arm.getArmId(), bq.getQueryId(), ex.getMessage());
                QueryBenchmarkResultDTO failDto = new QueryBenchmarkResultDTO(
                        bq.getQueryId(),
                        bq.getQuery(),
                        bq.getCategory(),
                        bq.getExpectedIntent(),
                        "UNKNOWN",
                        false,
                        "FAILED",
                        ex.getMessage(),
                        chunkDtos,
                        null,
                        new QueryOperationalMetricsDTO(qLatency, 0L, 0L, 0L, 0, null)
                );
                failDto.setHasGroundTruth(hasGroundTruth);
                queryResults.add(failDto);
            }
        }

        long armDurationMs = System.currentTimeMillis() - armStart;
        BenchmarkSummaryDTO summary = evaluator.aggregateSummary(queryResults, armDurationMs, timeoutCount);

        // Optional revision-aware generation, faithfulness, and citation judging
        BenchmarkGenerationSummaryDTO genSummary = null;
        int skippedCitations = 0;
        if (invariants.evaluateGeneration() && generationBenchmarkRunner != null && !retainedForGen.isEmpty()) {
            BenchmarkRequest genReq = new BenchmarkRequest(
                    repoId, suite.getSuiteName(), invariants.finalTopK(), arm.getStrategy().name(), false);
            genReq.setEvaluateGeneration(true);
            genReq.setSourceRoot(invariants.sourceRoot());
            genReq.setSourceRevision(invariants.sourceRevision());
            genReq.setRerankingStrategy(invariants.rerankingStrategy());

            genSummary = generationBenchmarkRunner.runGenerationEvaluation(
                    retainedForGen, genReq, suite.getSourceRevision());
            summary.setGenerationSummary(genSummary);

            for (QueryBenchmarkResultDTO r : queryResults) {
                CitationValidationDTO cv = r.getCitationValidation();
                if (cv != null && cv.getTotalCitations() > 0 && !"MATCHED".equalsIgnoreCase(cv.getRevisionStatus())) {
                    skippedCitations++;
                }
            }
        }

        Double faithfulness = null;
        Double citationPrecision = null;
        Double citationRecall = null;
        String revisionStatus = genSummary != null ? genSummary.getRevisionStatus() : null;
        if (genSummary != null) {
            boolean hasPinnedRoot = invariants.sourceRoot() != null && !invariants.sourceRoot().isBlank();
            boolean cleanPinned = "MATCHED".equalsIgnoreCase(genSummary.getRevisionStatus());
            if (cleanPinned || !hasPinnedRoot) {
                faithfulness = genSummary.getAverageFaithfulness();
                citationPrecision = genSummary.getAverageCitationCorrectness() != null
                        ? genSummary.getAverageCitationCorrectness()
                        : genSummary.getAverageCitationPrecision();
                citationRecall = genSummary.getAverageExpectedSourceRecall();
            }
        }

        long finalPromptTokens = (genSummary != null && genSummary.getTotalPromptTokens() != null)
                ? genSummary.getTotalPromptTokens()
                : totalEstimatedPromptTokens;
        double avgPromptTokens = (genSummary != null && genSummary.getAveragePromptTokens() != null)
                ? genSummary.getAveragePromptTokens()
                : (!queryResults.isEmpty() ? (double) finalPromptTokens / queryResults.size() : 0.0);

        PinnedRunMetadata pinned = new PinnedRunMetadata(
                arm.getArmId(),
                arm.getDescription(),
                policyChecksum,
                invariants.indexedContentDigest(),
                invariants.rerankingStrategy(),
                invariants.finalTopK(),
                invariants.maxContextDocuments(),
                invariants.maxContextSize(),
                invariants.reservedResponseSize(),
                invariants.embeddingModel(),
                invariants.generationModel(),
                invariants.judgeSettings(),
                invariants.sourceRevision(),
                revisionStatus,
                hardware,
                invariants.warmColdState(),
                invariants.indexTimeMs(),
                invariants.peakHeapBytes()
        );

        FailureAndFallbackCounts ff = new FailureAndFallbackCounts(
                summary.getFailedQueries(),
                timeoutCount,
                genSummary != null ? genSummary.getFailedGenerations() : 0,
                degradedDenseFallbacks,
                degradedSparseFallbacks,
                graphFallbacks,
                rerankerFallbacks,
                skippedCitations
        );

        ArmEvaluationMetrics metrics = new ArmEvaluationMetrics(
                summary.getRecallAt5(),
                summary.getRecallAt10(),
                summary.getRecallAt20(),
                summary.getMrr(),
                summary.getNdcgAt10(),
                summary.getSuppliedSpanFraction(),
                summary.getAllEvidenceHitRate(),
                summary.getSuppliedAllEvidenceHitRate(),
                summary.getContextPrecision(),
                summary.getEdgePrecision(),
                summary.getEdgeRecall(),
                faithfulness,
                citationPrecision,
                citationRecall,
                summary.getP50LatencyMs(),
                summary.getP95LatencyMs(),
                finalPromptTokens,
                round4(avgPromptTokens),
                invariants.indexTimeMs(),
                invariants.peakHeapBytes(),
                totalSigOnlyMatches
        );

        return new ArmEvaluationResult(arm, pinned, metrics, ff, queryResults);
    }

    private static boolean hasRouteStatus(List<Document> docs, String status) {
        if (docs == null || docs.isEmpty()) {
            return false;
        }
        for (Document d : docs) {
            if (d != null && d.getMetadata() != null
                    && status.equals(d.getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_STATUS))) {
                return true;
            }
        }
        return false;
    }

    private static int estimatePromptTokens(String promptText) {
        if (promptText == null || promptText.isEmpty()) {
            return 0;
        }
        return (promptText.length() + 3) / 4;
    }

    private static boolean isTimeout(String message) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("timeout") || lower.contains("timed out");
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    private static void resetHeapPeaks() {
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) {
                try {
                    pool.resetPeakUsage();
                } catch (UnsupportedOperationException ignored) {}
            }
        }
    }

    private static long readHeapUsedOrPeakBytes() {
        long peakSum = 0L;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) {
                MemoryUsage peak = pool.getPeakUsage();
                if (peak != null && peak.getUsed() > 0) {
                    peakSum += peak.getUsed();
                }
            }
        }
        if (peakSum > 0L) {
            return peakSum;
        }
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        return Math.max(0L, heap.getUsed());
    }

    private record ConfigSnapshot(
            RetrievalStrategy strategy,
            boolean callSitesEnabled,
            boolean graphEnabled,
            int graphMaxHops,
            int graphMaxTier,
            boolean parentEnrichmentEnabled,
            int maxContextDocuments,
            int maxContextSize,
            int reservedResponseSize
    ) {
        static ConfigSnapshot capture(RetrievalConfig rc, IntentRetrievalConfig ic, PromptBuilder pb) {
            return new ConfigSnapshot(
                    rc.getStrategy(),
                    rc.isCallSitesEnabled(),
                    rc.isGraphEnabled(),
                    rc.getGraphMaxHops(),
                    rc.getGraphMaxTier(),
                    ic.isParentEnrichmentEnabled(),
                    pb.getMaxContextDocuments(),
                    pb.getMaxContextSize(),
                    pb.getReservedResponseSize()
            );
        }

        void restore(RetrievalConfig rc, IntentRetrievalConfig ic, PromptBuilder pb) {
            rc.setStrategy(strategy);
            rc.setCallSitesEnabled(callSitesEnabled);
            rc.setGraphEnabled(graphEnabled);
            rc.setGraphMaxHops(graphMaxHops);
            rc.setGraphMaxTier(graphMaxTier);
            ic.setParentEnrichmentEnabled(parentEnrichmentEnabled);
            pb.setMaxContextDocuments(maxContextDocuments);
            pb.setMaxContextSize(maxContextSize);
            pb.setReservedResponseSize(reservedResponseSize);
        }
    }
}
