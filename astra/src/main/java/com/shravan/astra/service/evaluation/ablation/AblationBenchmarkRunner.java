package com.shravan.astra.service.evaluation.ablation;

import com.shravan.astra.config.IntentRetrievalConfig;
import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.dto.request.BenchmarkRequest;
import com.shravan.astra.dto.request.ChatMode;
import com.shravan.astra.dto.response.BenchmarkGenerationSummaryDTO;
import com.shravan.astra.dto.response.BenchmarkSummaryDTO;
import com.shravan.astra.dto.response.CitationValidationDTO;
import com.shravan.astra.dto.response.QueryBenchmarkResultDTO.QueryOperationalMetricsDTO;
import com.shravan.astra.dto.response.QueryBenchmarkResultDTO.QueryQualityMetricsDTO;
import com.shravan.astra.dto.response.QueryBenchmarkResultDTO.RetrievedChunkDTO;
import com.shravan.astra.dto.response.QueryBenchmarkResultDTO;
import com.shravan.astra.llm.LLMClient;
import com.shravan.astra.llm.PromptBuilder;
import com.shravan.astra.llm.PromptContextResult;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.retrieval.RetrievalStrategy;
import com.shravan.astra.model.benchmark.BenchmarkQueryDefinition;
import com.shravan.astra.model.benchmark.BenchmarkSuite;
import com.shravan.astra.model.benchmark.RelevantChunkDefinition;
import com.shravan.astra.model.enrichment.EnrichmentStatus;
import com.shravan.astra.model.graph.GraphGenerationRecord;
import com.shravan.astra.repository.CodeGraphStore;
import com.shravan.astra.repository.RepositoryEnrichmentStateStore;
import com.shravan.astra.service.RetrievalService;
import com.shravan.astra.service.evaluation.RetrievalEvaluator;
import com.shravan.astra.service.retrieval.RetrievalConstants;
import com.shravan.astra.dto.response.AblationReport.*;
import com.shravan.astra.service.evaluation.generation.GenerationBenchmarkRunner;
import com.shravan.astra.service.evaluation.generation.GenerationEvaluator;
import com.shravan.astra.sparse.store.LuceneGenerationStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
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
@org.springframework.stereotype.Component
public class AblationBenchmarkRunner {

    private static final Logger log = LoggerFactory.getLogger(AblationBenchmarkRunner.class);

    private final RetrievalService retrievalService;
    private final RetrievalEvaluator evaluator;
    private final PromptBuilder promptBuilder;
    private final RetrievalConfig retrievalConfig;
    private final IntentRetrievalConfig intentConfig;
    private final CodeGraphStore codeGraphStore;
    private final GenerationBenchmarkRunner generationBenchmarkRunner;
    private final LuceneGenerationStore luceneGenerationStore;
    private final String configuredEmbeddingModel;
    private final RepositoryEnrichmentStateStore repositoryEnrichmentStateStore;

    public AblationBenchmarkRunner(
            RetrievalService retrievalService,
            RetrievalEvaluator evaluator,
            PromptBuilder promptBuilder,
            RetrievalConfig retrievalConfig,
            IntentRetrievalConfig intentConfig,
            CodeGraphStore codeGraphStore,
            GenerationBenchmarkRunner generationBenchmarkRunner
    ) {
        this(retrievalService, evaluator, promptBuilder, retrievalConfig, intentConfig,
                codeGraphStore, generationBenchmarkRunner, null, null, null);
    }

    public AblationBenchmarkRunner(
            RetrievalService retrievalService,
            RetrievalEvaluator evaluator,
            PromptBuilder promptBuilder,
            RetrievalConfig retrievalConfig,
            IntentRetrievalConfig intentConfig,
            CodeGraphStore codeGraphStore,
            GenerationBenchmarkRunner generationBenchmarkRunner,
            LuceneGenerationStore luceneGenerationStore,
            String configuredEmbeddingModel
    ) {
        this(retrievalService, evaluator, promptBuilder, retrievalConfig, intentConfig,
                codeGraphStore, generationBenchmarkRunner, luceneGenerationStore, configuredEmbeddingModel, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AblationBenchmarkRunner(
            RetrievalService retrievalService,
            RetrievalEvaluator evaluator,
            PromptBuilder promptBuilder,
            RetrievalConfig retrievalConfig,
            IntentRetrievalConfig intentConfig,
            CodeGraphStore codeGraphStore,
            GenerationBenchmarkRunner generationBenchmarkRunner,
            LuceneGenerationStore luceneGenerationStore,
            @org.springframework.beans.factory.annotation.Value("${spring.ai.ollama.embedding.options.model:#{null}}") String configuredEmbeddingModel,
            RepositoryEnrichmentStateStore repositoryEnrichmentStateStore
    ) {
        this.retrievalService = Objects.requireNonNull(retrievalService, "retrievalService must not be null");
        this.evaluator = evaluator != null ? evaluator : new RetrievalEvaluator();
        this.promptBuilder = Objects.requireNonNull(promptBuilder, "promptBuilder must not be null");
        this.retrievalConfig = retrievalConfig != null ? retrievalConfig : new RetrievalConfig();
        this.intentConfig = intentConfig != null ? intentConfig : new IntentRetrievalConfig();
        this.codeGraphStore = codeGraphStore;
        this.generationBenchmarkRunner = generationBenchmarkRunner;
        this.luceneGenerationStore = luceneGenerationStore;
        this.configuredEmbeddingModel = (configuredEmbeddingModel != null && !configuredEmbeddingModel.isBlank())
                ? configuredEmbeddingModel.trim()
                : null;
        this.repositoryEnrichmentStateStore = repositoryEnrichmentStateStore;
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
        ConfigSnapshot snapshot = ConfigSnapshot.capture(retrievalConfig, intentConfig, promptBuilder);
        try {
            return runArms(suite, arms, invariants, null);
        } finally {
            snapshot.restore(retrievalConfig, intentConfig, promptBuilder);
        }
    }

    public AblationSuiteReport runArms(BenchmarkSuite suite, List<AblationArm> arms, ArmInvariantConfig invariants,
                                      AblationRunOptions options) {
        Objects.requireNonNull(suite, "suite must not be null");
        Objects.requireNonNull(invariants, "invariants must not be null");
        if (arms == null || arms.isEmpty()) {
            throw new IllegalArgumentException("At least one AblationArm is required");
        }
        if (invariants.evaluateGeneration() && generationBenchmarkRunner == null) {
            throw new IllegalStateException(
                    "evaluateGeneration=true requires a configured GenerationBenchmarkRunner");
        }
        List<BenchmarkQueryDefinition> queries = suite.getQueries() != null ? suite.getQueries() : List.of();
        if (queries.isEmpty()) {
            throw new IllegalArgumentException("BenchmarkSuite must contain at least one query");
        }

        HardwareFingerprint hardware = HardwareFingerprint.captureCurrent();
        List<ArmEvaluationResult> armResults = new ArrayList<>(arms.size());
        List<ArmExecutionTiming> executionOrder = new ArrayList<>(arms.size() * queries.size());

        int effectiveMaxDocs = Math.min(PromptBuilder.GRAPH_MAX_CONTEXT_DOCUMENTS, invariants.maxContextDocuments());
        int effectiveCharBudget = Math.min(PromptBuilder.GRAPH_MAX_RENDERED_CONTEXT_CHARS,
                Math.max(0, invariants.maxContextSize() - invariants.reservedResponseSize()));
        int effectiveMaxContextSize = Math.min(invariants.maxContextSize(),
                effectiveCharBudget + invariants.reservedResponseSize());

        ArmInvariantConfig baseEffectiveInvariants = new ArmInvariantConfig(
                invariants.repositoryId(),
                invariants.indexedContentDigest(),
                invariants.rerankingStrategy(),
                invariants.finalTopK(),
                effectiveMaxDocs,
                effectiveMaxContextSize,
                invariants.reservedResponseSize(),
                invariants.sourceRoot(),
                invariants.sourceRevision(),
                firstNonBlank(configuredEmbeddingModel, invariants.embeddingModel()),
                invariants.generationModel(),
                invariants.judgeSettings(),
                invariants.warmColdState(),
                invariants.indexTimeMs(),
                invariants.peakHeapBytes(),
                invariants.evaluateGeneration()
        );

        boolean usesGraphArms = arms.stream().anyMatch(AblationArm::isGraphEnabled);
        boolean usesCallSiteArms = arms.stream().anyMatch(AblationArm::isCallSitesEnabled);
        if ((usesGraphArms || usesCallSiteArms) && repositoryEnrichmentStateStore != null) {
            String repoId = invariants.repositoryId();
            String liveSparseGen = (luceneGenerationStore != null && LuceneGenerationStore.isValidRepositoryId(repoId))
                    ? luceneGenerationStore.getCurrentGeneration(repoId).orElse(null)
                    : null;
            EnrichmentStatus status = repositoryEnrichmentStateStore.getEffectiveStatus(repoId, liveSparseGen);
            if (status == EnrichmentStatus.ABSENT
                    || status == EnrichmentStatus.FAILED
                    || status == EnrichmentStatus.BUILDING
                    || status == EnrichmentStatus.PROVENANCE_MISSING) {
                throw new GenerationInvariantException(
                        "Stage 2 structural enrichment has not been built for repository '" + repoId
                                + "' (status=" + status + "). Run structural enrichment before evaluating arms requiring call-sites or code-graph (A6-A10).");
            }
        }
        StorePublicationState initialStorePub = captureStorePublication(invariants.repositoryId(), usesGraphArms);
        Set<String> baselineDocGenerations = null;
        String resolvedPreRunDigest;
        if (initialStorePub.hasObservedDataForArms(usesGraphArms)) {
            resolvedPreRunDigest = computePublicationDigest(invariants.repositoryId(), initialStorePub, Set.of());
        } else if (initialStorePub.isRequiredStoreUnavailable(usesGraphArms)) {
            resolvedPreRunDigest = "UNAVAILABLE:" + computePublicationDigest(invariants.repositoryId(), initialStorePub, Set.of());
        } else {
            resolvedPreRunDigest = baseEffectiveInvariants.indexedContentDigest();
        }

        ArmInvariantConfig preRunInvariants = new ArmInvariantConfig(
                baseEffectiveInvariants.repositoryId(),
                resolvedPreRunDigest,
                baseEffectiveInvariants.rerankingStrategy(),
                baseEffectiveInvariants.finalTopK(),
                effectiveMaxDocs,
                effectiveMaxContextSize,
                baseEffectiveInvariants.reservedResponseSize(),
                baseEffectiveInvariants.sourceRoot(),
                baseEffectiveInvariants.sourceRevision(),
                baseEffectiveInvariants.embeddingModel(),
                baseEffectiveInvariants.generationModel(),
                baseEffectiveInvariants.judgeSettings(),
                baseEffectiveInvariants.warmColdState(),
                baseEffectiveInvariants.indexTimeMs(),
                baseEffectiveInvariants.peakHeapBytes(),
                baseEffectiveInvariants.evaluateGeneration()
        );
        String effectiveSuiteDigest = resolvedPreRunDigest;

        String tier3ComparisonStatus = null;
        if (usesGraphArms && initialStorePub.graphStoreUnavailable()) {
            tier3ComparisonStatus = "UNAVAILABLE (graph store publication check failed: "
                    + initialStorePub.publicationError() + ")";
        } else if (usesGraphArms && arms.contains(AblationArm.A10) && codeGraphStore != null && initialStorePub.graphGenId() != null) {
            try {
                int tier3Edges = codeGraphStore.countEdgesByTier(
                        invariants.repositoryId(), initialStorePub.graphGenId(), 3);
                tier3ComparisonStatus = tier3Edges > 0
                        ? "AVAILABLE (" + tier3Edges + " Tier 3 edge(s) in pinned index)"
                        : "UNAVAILABLE (no Tier 3 edges in pinned index)";
            } catch (Exception e) {
                log.warn("Failed to count Tier 3 edges for repository '{}': {}",
                        invariants.repositoryId(), e.getMessage());
                tier3ComparisonStatus = "UNAVAILABLE (Tier 3 edge check failed: " + e.getMessage() + ")";
            }
        }

        Boolean priorBudget = promptBuilder.getBenchmarkUniformBudgetOverride();
        var effectiveOptions = options == null ? new AblationRunOptions(1, 0, 0, false, false, null) : options;
        // Capture the configured threshold BEFORE creating EvaluationScope so selecting a Tier-3 arm (A10)
        // never feeds its relaxed scope.threshold back into subsequent arms' threshold lookups.
        double configuredMinScoreThreshold = retrievalConfig.getGraphMinScoreThreshold();
        try (var scope = new EvaluationScope(effectiveOptions, effectiveMaxDocs, effectiveMaxContextSize,
                invariants.reservedResponseSize())) {
            promptBuilder.setBenchmarkUniformBudgetOverride(Boolean.TRUE);
            scope.graphGeneration = initialStorePub.graphGenId();
            // Scope Tier-3 threshold relaxation strictly to Tier-3-eligible arms (e.g., A10 / graphMaxTier >= 3).
            // Non-Tier-3 arms (A2-A9) always run with configuredMinScoreThreshold regardless of whether A10 is present.
            if (tier3ComparisonStatus != null && tier3ComparisonStatus.startsWith("AVAILABLE")) {
                double tier3PathWeight = tier3PathScoreForArm(AblationArm.A10);
                double a10Threshold = armMinScoreThreshold(AblationArm.A10, configuredMinScoreThreshold);
                if (a10Threshold <= 0.0 || a10Threshold > tier3PathWeight + 1e-9) {
                    tier3ComparisonStatus = "INELIGIBLE (" + tier3ComparisonStatus
                            + "; A10 minScoreThreshold=" + a10Threshold
                            + " > tier3PathScore=" + round4(tier3PathWeight) + ")";
                }
            }
            String repoId = invariants.repositoryId();
            int armCount = arms.size();
            List<ArmExecutionAccumulator> accumulators = new ArrayList<>(armCount);
            for (AblationArm arm : arms) {
                double armThreshold = armMinScoreThreshold(arm, configuredMinScoreThreshold);
                scope.select(arm, armThreshold);
                scope.trace = new EvaluationScope.Trace();
                String policyChecksum = arm.computePolicyChecksum(retrievalConfig, intentConfig, preRunInvariants);
                accumulators.add(new ArmExecutionAccumulator(arm, policyChecksum, queries.size()));

                if (usesGraphArms && baseEffectiveInvariants.warmColdState() == WarmColdState.COLD && codeGraphStore != null) {
                    codeGraphStore.evictCache(repoId);
                } else if (baseEffectiveInvariants.warmColdState() == WarmColdState.WARM) {
                    int warmCount = Math.min(2, queries.size());
                    for (int wi = 0; wi < warmCount; wi++) {
                        try {
                            retrievalService.retrieveWithDiagnostics(
                                    queries.get(wi).getQuery(),
                                    retrievalConfig.getMaxCandidateDepth(),
                                    baseEffectiveInvariants.finalTopK(),
                                    repoId,
                                    ChatMode.AUTO,
                                    arm.getStrategy(),
                                    baseEffectiveInvariants.rerankingStrategy()
                            );
                        } catch (Exception ignored) {
                            // Warm-up failure is non-fatal; timed run records actual failures
                        }
                    }
                }
            }

            int execSeq = 0;
            int retrievalDepth = baseEffectiveInvariants.finalTopK();
            // Keep the original one-pass Java API. Explicit experiments use complete Latin squares.
            int repetitions = options == null ? 1 : Math.multiplyExact(armCount, options.cycles());
            List<Integer> permutation = new ArrayList<>();
            for (int i = 0; i < armCount; i++) permutation.add(i);
            Random random = new Random(effectiveOptions.seed());
            for (int repetition = 0; repetition < repetitions; repetition++) {
                if (options != null && repetition % armCount == 0) Collections.shuffle(permutation, random);
                for (int qIdx = 0; qIdx < queries.size(); qIdx++) {
                    BenchmarkQueryDefinition bq = queries.get(qIdx);
                    for (int step = 0; step < armCount; step++) {
                        int armIdx = permutation.get((qIdx + step + repetition) % armCount);
                        ArmExecutionAccumulator acc = accumulators.get(armIdx);
                        scope.select(acc.arm, armMinScoreThreshold(acc.arm, configuredMinScoreThreshold));
                        if (usesGraphArms && baseEffectiveInvariants.warmColdState() == WarmColdState.COLD && codeGraphStore != null) {
                            codeGraphStore.evictCache(repoId);
                        }
                        scope.trace = new EvaluationScope.Trace();
                        long rawLatency = executeSingleQueryForArm(
                                bq, acc, baseEffectiveInvariants, retrievalDepth);
                        executionOrder.add(new ArmExecutionTiming(
                                acc.arm.getArmId(), bq.getQueryId(), execSeq++, rawLatency));
                    }
                }
            }

            scope.trace = null;
            StorePublicationState afterRunPub = captureStorePublication(repoId, usesGraphArms);
            if (!afterRunPub.sameObservedPublication(initialStorePub, usesGraphArms)) {
                throw new IllegalStateException("Indexed publication changed during ablation run for repository '"
                        + repoId + "': expected=" + initialStorePub + ", observed=" + afterRunPub);
            }

            Set<String> pinnedStoreGenerations = initialStorePub.pinnedGenerationIds(usesGraphArms);
            for (ArmExecutionAccumulator acc : accumulators) {
                if (acc.observedDocGenerations.size() > 1) {
                    throw new IllegalStateException("Mixed indexed generations observed during arm "
                            + acc.arm.getArmId() + " for repository '" + repoId + "': " + acc.observedDocGenerations);
                }
                if (!acc.observedDocGenerations.isEmpty()) {
                    if (!pinnedStoreGenerations.isEmpty()) {
                        if (!pinnedStoreGenerations.containsAll(acc.observedDocGenerations)) {
                            throw new IllegalStateException("Indexed document generation mismatch during arm "
                                    + acc.arm.getArmId() + " for repository '" + repoId + "': pinned="
                                    + pinnedStoreGenerations + ", observed=" + acc.observedDocGenerations);
                        }
                    } else if (baselineDocGenerations == null) {
                        baselineDocGenerations = new TreeSet<>(acc.observedDocGenerations);
                    } else if (!baselineDocGenerations.equals(acc.observedDocGenerations)) {
                        throw new IllegalStateException("Indexed document generation changed during arm "
                                + acc.arm.getArmId() + " for repository '" + repoId + "': expected="
                                + baselineDocGenerations + ", observed=" + acc.observedDocGenerations);
                    }
                }
            }

            if (!initialStorePub.hasObservedDataForArms(usesGraphArms)
                    && !initialStorePub.isRequiredStoreUnavailable(usesGraphArms)
                    && baselineDocGenerations != null
                    && !baselineDocGenerations.isEmpty()) {
                effectiveSuiteDigest = computePublicationDigest(repoId, initialStorePub, baselineDocGenerations);
            }

            ArmInvariantConfig finalDigestInvariants = new ArmInvariantConfig(
                    preRunInvariants.repositoryId(),
                    effectiveSuiteDigest,
                    preRunInvariants.rerankingStrategy(),
                    preRunInvariants.finalTopK(),
                    effectiveMaxDocs,
                    effectiveMaxContextSize,
                    preRunInvariants.reservedResponseSize(),
                    preRunInvariants.sourceRoot(),
                    preRunInvariants.sourceRevision(),
                    preRunInvariants.embeddingModel(),
                    preRunInvariants.generationModel(),
                    preRunInvariants.judgeSettings(),
                    preRunInvariants.warmColdState(),
                    preRunInvariants.indexTimeMs(),
                    preRunInvariants.peakHeapBytes(),
                    preRunInvariants.evaluateGeneration()
            );

            for (ArmExecutionAccumulator acc : accumulators) {
                double armThreshold = armMinScoreThreshold(acc.arm, configuredMinScoreThreshold);
                scope.select(acc.arm, armThreshold);
                String alignedChecksum = acc.arm.computePolicyChecksum(retrievalConfig, intentConfig, finalDigestInvariants);
                ArmEvaluationResult armRes = finalizeArmResult(
                        suite, queries, acc, finalDigestInvariants, hardware,
                        initialStorePub, afterRunPub, effectiveSuiteDigest, alignedChecksum,
                        armThreshold, EvaluationScope.rankOnly());
                armResults.add(armRes);
            }
        } finally {
            promptBuilder.setBenchmarkUniformBudgetOverride(priorBudget);
        }

        PinnedRunMetadata firstPinned = !armResults.isEmpty() ? armResults.get(0).pinnedMetadata() : null;
        ArmInvariantConfig finalReportInvariants = new ArmInvariantConfig(
                baseEffectiveInvariants.repositoryId(),
                effectiveSuiteDigest,
                baseEffectiveInvariants.rerankingStrategy(),
                baseEffectiveInvariants.finalTopK(),
                effectiveMaxDocs,
                effectiveMaxContextSize,
                baseEffectiveInvariants.reservedResponseSize(),
                baseEffectiveInvariants.sourceRoot(),
                baseEffectiveInvariants.sourceRevision(),
                firstPinned != null ? firstPinned.embeddingModel() : baseEffectiveInvariants.embeddingModel(),
                firstPinned != null ? firstPinned.generationModel() : baseEffectiveInvariants.generationModel(),
                firstPinned != null && firstPinned.judgeSettings() != null
                        ? firstPinned.judgeSettings() : baseEffectiveInvariants.judgeSettings(),
                baseEffectiveInvariants.warmColdState(),
                baseEffectiveInvariants.indexTimeMs(),
                baseEffectiveInvariants.peakHeapBytes(),
                baseEffectiveInvariants.evaluateGeneration()
        );

        return new AblationSuiteReport(
                suite.getSuiteName() != null ? suite.getSuiteName() : "ablation",
                invariants.repositoryId(),
                finalReportInvariants,
                armResults,
                executionOrder,
                tier3ComparisonStatus
        );
    }

    private double tier3PathScoreForArm(AblationArm arm) {
        int effectiveGraphMaxHops = (arm != null && arm.isGraphEnabled())
                ? arm.getGraphMaxHops()
                : retrievalConfig.getGraphMaxHops();
        double hopDecay = Math.max(0.0, Math.min(1.0, retrievalConfig.getGraphHopDecay()));
        double tier3BaseWeight = com.shravan.astra.model.graph.GraphEdgeRecord.defaultWeight(
                com.shravan.astra.model.graph.GraphEdgeKind.CALLS, "HEURISTIC");
        return tier3BaseWeight * Math.pow(hopDecay, Math.min(2, Math.max(1, effectiveGraphMaxHops)));
    }

    Map<String, Object> effectivePolicy(AblationArm arm, List<AblationArm> arms,
                                        AblationRunOptions options, ArmInvariantConfig limits) {
        // Capture base threshold before entering EvaluationScope so no active arm threshold leaks in.
        double configured = retrievalConfig.getGraphMinScoreThreshold();
        try (var scope = new EvaluationScope(options, limits.maxContextDocuments(), limits.maxContextSize(),
                limits.reservedResponseSize())) {
            scope.select(arm, armMinScoreThreshold(arm, configured));
            return arm.resolvedPolicy(retrievalConfig, intentConfig, limits);
        }
    }

    double armMinScoreThreshold(AblationArm arm, double configuredThreshold) {
        if (arm == null || arm.getGraphMaxTier() < 3) {
            return configuredThreshold;
        }
        double tier3PathWeight = tier3PathScoreForArm(arm);
        double derivedTier3Threshold = Math.max(0.0, tier3PathWeight - 1e-4);
        return Math.min(configuredThreshold, derivedTier3Threshold);
    }

    private static final class ArmExecutionAccumulator {
        final AblationArm arm;
        final String policyChecksum;
        final List<QueryBenchmarkResultDTO> queryResults;
        final List<GenerationBenchmarkRunner.RetainedBenchmarkQuery> retainedForGen = new ArrayList<>();
        final Set<String> observedDocGenerations = new TreeSet<>();
        int timeoutCount = 0;
        int degradedDenseFallbacks = 0;
        int degradedSparseFallbacks = 0;
        int graphFallbacks = 0;
        int graphNotRunCount = 0;
        int rerankerFallbacks = 0;
        long totalEstimatedPromptTokens = 0L;
        int totalSigOnlyMatches = 0;
        long totalElapsedMs = 0L;

        ArmExecutionAccumulator(AblationArm arm, String policyChecksum, int queryCount) {
            this.arm = arm;
            this.policyChecksum = policyChecksum;
            this.queryResults = new ArrayList<>(queryCount);
        }
    }

    public static final class GenerationInvariantException extends IllegalStateException {
        public GenerationInvariantException(String message) {
            super(message);
        }
    }

    private long executeSingleQueryForArm(BenchmarkQueryDefinition bq,
                                        ArmExecutionAccumulator acc,
                                        ArmInvariantConfig invariants,
                                        int retrievalDepth) {
        String repoId = invariants.repositoryId();
        AblationArm arm = acc.arm;
        long qStart = System.currentTimeMillis();
        List<RetrievedChunkDTO> chunkDtos = new ArrayList<>();
        boolean hasGroundTruth = bq.getRelevantChunks() != null && !bq.getRelevantChunks().isEmpty();

        try {
            var trace = EvaluationScope.trace();
            trace.requestedDepth = retrievalDepth;
            long startNanos = System.nanoTime();
            trace.inputCap = retrievalConfig.getMaxCandidateDepth();
            trace.sampleHeap();
            RetrievalService.RetrievalDiagnostics diag = retrievalService.retrieveWithDiagnostics(
                    bq.getQuery(),
                    retrievalConfig.getMaxCandidateDepth(),
                    retrievalDepth,
                    repoId,
                    ChatMode.AUTO,
                    arm.getStrategy(),
                    invariants.rerankingStrategy()
            );

            if (trace.inputCap > 0 && diag.rawDocuments() != null && diag.rawDocuments().size() > trace.inputCap) {
                throw new GenerationInvariantException("Candidate cap exceeded for " + arm + " / " + bq.getQueryId());
            }
            long qLatency = Math.max(diag.durationMs(), System.currentTimeMillis() - qStart);
            acc.totalElapsedMs += qLatency;
            List<Document> rankedDocs = diag.documents() != null ? diag.documents() : List.of();
            List<Document> rawDocs = diag.rawDocuments() != null ? diag.rawDocuments() : List.of();
            collectGenerationIds(rankedDocs, acc.observedDocGenerations);
            collectGenerationIds(rawDocs, acc.observedDocGenerations);
            if (acc.observedDocGenerations.size() > 1) {
                throw new GenerationInvariantException("Mixed indexed generations observed during arm "
                        + arm.getArmId() + " for repository '" + repoId + "': " + acc.observedDocGenerations);
            }
            QueryIntent intent = diag.intent() != null ? diag.intent() : QueryIntent.UNKNOWN;

            // Track fallback counts accurately (graphStatus == null on graph-enabled arm is NOT_RUN fallback;
            // explicit SKIPPED_BY_INTENT / NOT_APPLICABLE_FOR_INTENT is intentional non-failure gating)
            if (diag.fallbackReason() != null
                    || (!invariants.rerankingStrategy().equalsIgnoreCase(diag.actualReranker())
                    && "cross-encoder".equalsIgnoreCase(invariants.rerankingStrategy()))) {
                acc.rerankerFallbacks++;
                trace.rerankerFallback = true;
            }
            String effectiveQueryGraphStatus;
            String rawGraphStatus = (diag.graphStatus() != null)
                    ? diag.graphStatus().trim().toUpperCase(Locale.ROOT)
                    : null;
            if (!arm.isGraphEnabled()) {
                effectiveQueryGraphStatus = "DISABLED";
            } else if (rawGraphStatus == null || rawGraphStatus.isBlank()) {
                acc.graphFallbacks++;
                acc.graphNotRunCount++;
                effectiveQueryGraphStatus = "NOT_RUN";
            } else if ("SKIPPED_BY_INTENT".equals(rawGraphStatus) || "NOT_APPLICABLE_FOR_INTENT".equals(rawGraphStatus)) {
                effectiveQueryGraphStatus = rawGraphStatus;
            } else if (!"COHERENT".equals(rawGraphStatus)) {
                acc.graphFallbacks++;
                effectiveQueryGraphStatus = rawGraphStatus;
            } else {
                effectiveQueryGraphStatus = "COHERENT";
            }
            if (hasRouteStatus(rankedDocs, RetrievalConstants.STATUS_DEGRADED_DENSE_FAILED)) {
                acc.degradedDenseFallbacks++;
                trace.degradedDenseFallback = true;
            }
            if (hasRouteStatus(rankedDocs, RetrievalConstants.STATUS_DEGRADED_SPARSE_UNAVAILABLE)) {
                acc.degradedSparseFallbacks++;
                trace.degradedSparseFallback = true;
            }

            // Enforce identical final top K boundary before evaluation & prompt building
            int topKLimit = EvaluationScope.current().options.productionDepth() ? rankedDocs.size()
                    : Math.min(invariants.finalTopK(), rankedDocs.size());
            List<Document> finalTopKDocs = new ArrayList<>(rankedDocs.subList(0, topKLimit));

            // Evaluate retrieval metrics (Recall@5/10/20, MRR, nDCG@10, Context Precision, All-Evidence Hit Rate)
            QueryQualityMetricsDTO qm = hasGroundTruth
                    ? evaluator.evaluateQuery(finalTopKDocs, bq.getRelevantChunks(), chunkDtos, invariants.finalTopK())
                    : new QueryQualityMetricsDTO();
            if (!hasGroundTruth) {
                evaluator.populateRetrievedChunks(finalTopKDocs, chunkDtos, invariants.finalTopK());
            }

            // Build prompt under uniform benchmark limits (<=20 docs, <=16,000 rendered chars)
            PromptContextResult promptResult = EvaluationScope.timed("promptAssembly", () -> promptBuilder.buildBenchmarkPromptContext(
                    bq.getQuery(), finalTopKDocs, repoId, intent, true));
            List<Document> suppliedDocs = promptResult.suppliedDocuments();

            RetrievalEvaluator.SuppliedAndEdgeMetrics suppliedMetrics = evaluator.evaluateSuppliedAndEdges(
                    suppliedDocs, promptResult.renderedTriplets(), bq.getRelevantChunks(),
                    bq.getExpectedEdges(), bq.getAlternativeExpectedEdgePaths());

            qm.setSuppliedSpanFraction(suppliedMetrics.suppliedSpanFraction());
            qm.setSuppliedAllEvidenceHit(suppliedMetrics.suppliedAllEvidenceHit());
            qm.setEdgePrecision(suppliedMetrics.edgePrecision());
            qm.setEdgeRecall(suppliedMetrics.edgeRecall());
            qm.setSignatureOnlyMatchedCount(suppliedMetrics.signatureOnlyMatchedCount());
            acc.totalSigOnlyMatches += suppliedMetrics.signatureOnlyMatchedCount();

            int availableContextBudget = Math.max(0, invariants.maxContextSize() - invariants.reservedResponseSize());
            if (suppliedDocs.size() > invariants.maxContextDocuments()
                    || trace.renderedContextChars > availableContextBudget) {
                throw new GenerationInvariantException("Delivered context budget exceeded");
            }
            int estPromptTokens = estimatePromptTokens(promptResult.promptText());
            acc.totalEstimatedPromptTokens += estPromptTokens;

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
                    hasGroundTruth || suppliedMetrics.edgeRecall() != null ? qm : null,
                    op
            );
            trace.nanos.put("endToEnd", System.nanoTime() - startNanos);
            if (codeGraphStore != null && arm.isGraphEnabled()) {
                trace.graphCacheBytes = codeGraphStore.estimatedCachedBytes(repoId);
                trace.cachedSnapshots = codeGraphStore.getSnapshotCacheSize();
                trace.graphSnapshotOversized = codeGraphStore.isGenerationMarkedOversized(repoId, EvaluationScope.current().graphGeneration);
            }
            resDto.setReturnedDepth(finalTopKDocs.size());
            resDto.setObservation(QueryObservation.measure(evaluator, bq, diag, finalTopKDocs,
                    promptResult, estPromptTokens, trace));
            resDto.setHasGroundTruth(hasGroundTruth);
            if (!invariants.evaluateGeneration()) {
                resDto.setPromptTokens(estPromptTokens);
            }
            resDto.setGraphStatus(effectiveQueryGraphStatus);
            acc.queryResults.add(resDto);

            if (invariants.evaluateGeneration() && generationBenchmarkRunner != null) {
                acc.retainedForGen.add(new GenerationBenchmarkRunner.RetainedBenchmarkQuery(
                        bq, resDto, finalTopKDocs, intent, repoId));
            }
            return qLatency;
        } catch (GenerationInvariantException gie) {
            throw gie;
        } catch (Exception ex) {
            long qLatency = Math.max(0L, System.currentTimeMillis() - qStart);
            acc.totalElapsedMs += qLatency;
            if (isTimeout(ex.getMessage())) {
                acc.timeoutCount++;
            }
            log.warn("[ABLATION {}] Query '{}' failed: {}", arm.getArmId(), bq.getQueryId(), ex.getMessage());
            List<RelevantChunkDefinition> safeGroundTruths = (bq.getRelevantChunks() != null)
                    ? bq.getRelevantChunks().stream().filter(Objects::nonNull).toList()
                    : List.of();
            boolean hasValidGroundTruth = !safeGroundTruths.isEmpty();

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
                    hasValidGroundTruth ? RetrievalEvaluator.zeroMetricsForGroundTruths(safeGroundTruths) : null,
                    new QueryOperationalMetricsDTO(qLatency, 0L, 0L, 0L, 0, null)
            );
            failDto.setReturnedDepth(0);
            failDto.setHasGroundTruth(hasValidGroundTruth);
            if (hasValidGroundTruth) failDto.setUnmatchedGroundTruths(safeGroundTruths);
            RetrievalEvaluator.SuppliedAndEdgeMetrics emptySupplied = evaluator.evaluateSuppliedAndEdges(
                    List.of(), null, safeGroundTruths, bq.getExpectedEdges(), bq.getAlternativeExpectedEdgePaths());
            if (failDto.getQualityMetrics() != null || emptySupplied.edgeRecall() != null) {
                QueryQualityMetricsDTO failedQuality = failDto.getQualityMetrics() != null
                        ? failDto.getQualityMetrics() : new QueryQualityMetricsDTO();
                failedQuality.setSuppliedSpanFraction(emptySupplied.suppliedSpanFraction());
                failedQuality.setSuppliedAllEvidenceHit(emptySupplied.suppliedAllEvidenceHit());
                failedQuality.setEdgePrecision(emptySupplied.edgePrecision());
                failedQuality.setEdgeRecall(emptySupplied.edgeRecall());
                failDto.setQualityMetrics(failedQuality);
            }
            acc.queryResults.add(failDto);
            return qLatency;
        }
    }

    private ArmEvaluationResult finalizeArmResult(BenchmarkSuite suite,
                                                List<BenchmarkQueryDefinition> queries,
                                                ArmExecutionAccumulator acc,
                                                ArmInvariantConfig invariants,
                                                HardwareFingerprint hardware,
                                                StorePublicationState initialStorePub,
                                                StorePublicationState afterArmPub,
                                                String effectiveSuiteDigest,
                                                String policyChecksum,
                                                double effectiveMinScoreThreshold,
                                                boolean effectiveLegacyRankOnly) {
        AblationArm arm = acc.arm;
        String repoId = invariants.repositoryId();
        List<QueryBenchmarkResultDTO> queryResults = acc.queryResults;

        String armContentDigest = effectiveSuiteDigest;

        BenchmarkSummaryDTO summary = evaluator.aggregateSummary(queryResults, acc.totalElapsedMs, acc.timeoutCount);

        // Optional revision-aware generation, faithfulness, and citation judging
        BenchmarkGenerationSummaryDTO genSummary = null;
        int skippedCitations = 0;
        boolean hasPinnedRoot = invariants.sourceRoot() != null && !invariants.sourceRoot().isBlank();
        boolean sawEvaluatedQuery = false;
        boolean allEvaluatedQueriesVerified = hasPinnedRoot;
        boolean sawUnpinnedRevision = false;

        if (invariants.evaluateGeneration() && generationBenchmarkRunner != null && !acc.retainedForGen.isEmpty()) {
            BenchmarkRequest genReq = new BenchmarkRequest(
                    repoId, suite.getSuiteName(), invariants.finalTopK(), arm.getStrategy().name(), false);
            genReq.setEvaluateGeneration(true);
            genReq.setSourceRoot(invariants.sourceRoot());
            genReq.setSourceRevision(invariants.sourceRevision());
            genReq.setRerankingStrategy(invariants.rerankingStrategy());

            genSummary = generationBenchmarkRunner.runGenerationEvaluation(
                    acc.retainedForGen, genReq, suite.getSourceRevision());
            summary.setGenerationSummary(genSummary);

            Map<String, BenchmarkQueryDefinition> queryById = new HashMap<>(queries.size());
            for (BenchmarkQueryDefinition bq : queries) {
                queryById.put(bq.getQueryId(), bq);
            }

            for (QueryBenchmarkResultDTO r : queryResults) {
                CitationValidationDTO cv = r.getCitationValidation();
                var gen = r.getGenerationResult();
                if (cv == null && gen == null) {
                    continue;
                }
                sawEvaluatedQuery = true;
                BenchmarkQueryDefinition bq = queryById.get(r.getQueryId());
                String effectiveExpectedRevision = firstNonBlank(
                        invariants.sourceRevision(),
                        bq != null ? bq.getSourceRevision() : null,
                        suite.getSourceRevision());
                boolean hasNonBlankExpectedRevision = effectiveExpectedRevision != null;
                boolean cvMatched = cv != null && "MATCHED".equalsIgnoreCase(cv.getRevisionStatus());
                boolean queryVerifiedClean = hasPinnedRoot && hasNonBlankExpectedRevision && cvMatched;

                if (!queryVerifiedClean) {
                    allEvaluatedQueriesVerified = false;
                    if (!hasNonBlankExpectedRevision) {
                        sawUnpinnedRevision = true;
                    }
                    if (cv != null) {
                        if ((!hasNonBlankExpectedRevision || !hasPinnedRoot)
                                && "MATCHED".equalsIgnoreCase(cv.getRevisionStatus())) {
                            cv.setRevisionStatus("UNPINNED");
                        }
                        cv.setCitationCorrectness(null);
                        cv.setExpectedSourceRecall(null);
                        cv.setVerdicts(List.of());
                        if (cv.getTotalCitations() > 0) {
                            skippedCitations++;
                        }
                    }
                    if (gen != null) {
                        gen.setFaithfulness(null);
                        gen.setUngroundedClaims(null);
                        gen.setTotalClaims(null);
                        gen.setRelevancy(null);
                        gen.setCorrectness(null);
                        gen.setCitationPrecision(null);
                        gen.setClaimVerdicts(List.of());
                        gen.setCitationVerdicts(List.of());
                    }
                }
            }
        }

        Double faithfulness = null;
        Double citationPrecision = null;
        Double citationRecall = null;
        Double citationCorrectness = null;
        String revisionStatus = genSummary != null ? genSummary.getRevisionStatus() : null;
        if (genSummary != null) {
            boolean armVerifiedClean = hasPinnedRoot && sawEvaluatedQuery && allEvaluatedQueriesVerified
                    && "MATCHED".equalsIgnoreCase(genSummary.getRevisionStatus());
            if (armVerifiedClean) {
                revisionStatus = "MATCHED";
                faithfulness = genSummary.getAverageFaithfulness();
                citationPrecision = genSummary.getAverageCitationPrecision();
                citationCorrectness = genSummary.getAverageCitationCorrectness();
                citationRecall = genSummary.getAverageExpectedSourceRecall();
            } else if ((sawUnpinnedRevision || !hasPinnedRoot)
                    && (revisionStatus == null || "MATCHED".equalsIgnoreCase(revisionStatus))) {
                revisionStatus = "UNPINNED";
            }
        }

        long finalPromptTokens = (genSummary != null && genSummary.getTotalPromptTokens() != null)
                ? genSummary.getTotalPromptTokens()
                : acc.totalEstimatedPromptTokens;
        double avgPromptTokens = (genSummary != null && genSummary.getAveragePromptTokens() != null)
                ? genSummary.getAveragePromptTokens()
                : (!queryResults.isEmpty() ? (double) finalPromptTokens / queryResults.size() : 0.0);

        // Derive provenance from active delegates and GenerationEvaluator template
        LLMClient genLlm = generationBenchmarkRunner != null ? generationBenchmarkRunner.getLlmClient() : null;
        GenerationEvaluator evalDelegate = generationBenchmarkRunner != null
                ? generationBenchmarkRunner.getGenerationEvaluator() : null;
        LLMClient evalLlm = evalDelegate != null ? evalDelegate.getLlmClient() : null;

        String effectiveEmbeddingModel = firstNonBlank(configuredEmbeddingModel, invariants.embeddingModel());
        String effectiveGenerationModel = firstNonBlank(
                genSummary != null ? genSummary.getObservedGenerationModel() : null,
                genLlm != null ? genLlm.getConfiguredModelName() : null,
                invariants.generationModel());
        JudgeSettings callerJudge = invariants.judgeSettings();
        String effectiveJudgeModel = firstNonBlank(
                genSummary != null ? genSummary.getObservedJudgeModel() : null,
                evalLlm != null ? evalLlm.getConfiguredModelName() : null,
                callerJudge != null ? callerJudge.judgeModel() : null);
        double effectiveJudgeTemp = evalDelegate != null
                ? evalDelegate.getTemperature()
                : (callerJudge != null ? callerJudge.temperature() : 0.0);
        boolean effectiveRevAware = (invariants.evaluateGeneration() && generationBenchmarkRunner != null)
                || (callerJudge != null && callerJudge.revisionAwareCitationValidation());
        String effectiveTemplateDigest = firstNonBlank(
                evalDelegate != null ? evalDelegate.getJudgeTemplateDigest() : null,
                callerJudge != null ? callerJudge.judgeTemplateDigest() : null);
        JudgeSettings effectiveJudgeSettings = new JudgeSettings(
                effectiveJudgeModel, effectiveJudgeTemp, effectiveRevAware, effectiveTemplateDigest);

        PinnedRunMetadata pinned = new PinnedRunMetadata(
                arm.getArmId(),
                arm.getDescription(),
                policyChecksum != null ? policyChecksum : acc.policyChecksum,
                armContentDigest,
                invariants.rerankingStrategy(),
                invariants.finalTopK(),
                invariants.maxContextDocuments(),
                invariants.maxContextSize(),
                invariants.reservedResponseSize(),
                effectiveEmbeddingModel,
                effectiveGenerationModel,
                effectiveJudgeSettings,
                invariants.sourceRevision(),
                revisionStatus,
                hardware,
                invariants.warmColdState(),
                invariants.indexTimeMs(),
                invariants.peakHeapBytes(),
                effectiveMinScoreThreshold,
                effectiveLegacyRankOnly
        );

        FailureAndFallbackCounts ff = new FailureAndFallbackCounts(
                summary.getFailedQueries(),
                acc.timeoutCount,
                genSummary != null ? genSummary.getFailedGenerations() : 0,
                acc.degradedDenseFallbacks,
                acc.degradedSparseFallbacks,
                acc.graphFallbacks,
                acc.rerankerFallbacks,
                skippedCitations,
                acc.graphNotRunCount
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
                acc.totalSigOnlyMatches,
                citationCorrectness,
                summary.getMap(),
                summary.getCutoffMetrics()
        );

        return new ArmEvaluationResult(arm, pinned, metrics, ff, queryResults);
    }

    private record StorePublicationState(
            String sparseGenId,
            String graphGenId,
            long graphSeq,
            String graphSparseGenId,
            int graphNodes,
            int graphEdges,
            boolean sparseStoreUnavailable,
            boolean graphStoreUnavailable,
            String publicationError
    ) {
        boolean hasObservedData() {
            return sparseGenId != null || graphGenId != null;
        }

        boolean hasObservedDataForArms(boolean includeGraph) {
            return includeGraph ? hasObservedData() : (sparseGenId != null);
        }

        boolean isAnyStoreUnavailable() {
            return sparseStoreUnavailable || graphStoreUnavailable;
        }

        boolean isRequiredStoreUnavailable(boolean includeGraph) {
            return includeGraph ? isAnyStoreUnavailable() : sparseStoreUnavailable;
        }

        Set<String> pinnedGenerationIds() {
            return pinnedGenerationIds(true);
        }

        Set<String> pinnedGenerationIds(boolean includeGraph) {
            Set<String> ids = new TreeSet<>();
            boolean hasSparse = sparseGenId != null && !sparseGenId.isBlank();
            if (hasSparse) {
                ids.add(sparseGenId.trim());
            }
            if ((includeGraph || (!hasSparse && !graphStoreUnavailable))
                    && graphSparseGenId != null && !graphSparseGenId.isBlank()) {
                ids.add(graphSparseGenId.trim());
            }
            if ((includeGraph || (!hasSparse && !graphStoreUnavailable))
                    && graphGenId != null && !graphGenId.isBlank()) {
                ids.add(graphGenId.trim());
            }
            return ids;
        }

        boolean sameObservedPublication(StorePublicationState other) {
            return sameObservedPublication(other, true);
        }

        boolean sameObservedPublication(StorePublicationState other, boolean includeGraph) {
            if (other == null) {
                return false;
            }
            boolean sparseSame = Objects.equals(sparseGenId, other.sparseGenId)
                    && sparseStoreUnavailable == other.sparseStoreUnavailable;
            if (!includeGraph) {
                return sparseSame;
            }
            return sparseSame
                    && Objects.equals(graphGenId, other.graphGenId)
                    && graphSeq == other.graphSeq
                    && Objects.equals(graphSparseGenId, other.graphSparseGenId)
                    && graphNodes == other.graphNodes
                    && graphEdges == other.graphEdges
                    && graphStoreUnavailable == other.graphStoreUnavailable;
        }
    }

    private StorePublicationState captureStorePublication(String repositoryId) {
        return captureStorePublication(repositoryId, true);
    }

    private StorePublicationState captureStorePublication(String repositoryId, boolean includeGraph) {
        String sparseGen = null;
        boolean sparseUnavailable = false;
        StringBuilder errBuf = new StringBuilder();
        if (luceneGenerationStore != null && LuceneGenerationStore.isValidRepositoryId(repositoryId)) {
            try {
                sparseGen = luceneGenerationStore.getCurrentGeneration(repositoryId).orElse(null);
            } catch (Exception e) {
                sparseUnavailable = true;
                errBuf.append("sparse=").append(e.getMessage());
                log.warn("Failed to query active sparse generation for repository '{}': {}",
                        repositoryId, e.getMessage());
            }
        }
        String graphGen = null;
        long graphSeq = 0L;
        String graphSparseGen = null;
        int graphNodes = 0;
        int graphEdges = 0;
        boolean graphUnavailable = false;
        if (includeGraph && codeGraphStore != null) {
            try {
                Optional<GraphGenerationRecord> active = codeGraphStore.getActiveGeneration(repositoryId);
                if (active.isPresent()) {
                    GraphGenerationRecord rec = active.get();
                    graphGen = rec.generationId();
                    graphSeq = rec.generationSeq();
                    graphSparseGen = rec.sparseGenerationId();
                    graphNodes = rec.nodeCount();
                    graphEdges = rec.edgeCount();
                }
            } catch (Exception e) {
                graphUnavailable = true;
                if (!errBuf.isEmpty()) {
                    errBuf.append("; ");
                }
                errBuf.append("graph=").append(e.getMessage());
                log.warn("Failed to query active code graph generation for repository '{}': {}",
                        repositoryId, e.getMessage());
            }
        }
        String errorText = !errBuf.isEmpty() ? errBuf.toString() : null;
        return new StorePublicationState(
                sparseGen, graphGen, graphSeq, graphSparseGen, graphNodes, graphEdges,
                sparseUnavailable, graphUnavailable, errorText);
    }

    private static void collectGenerationIds(List<Document> docs, Set<String> out) {
        if (docs == null || docs.isEmpty()) {
            return;
        }
        for (Document doc : docs) {
            if (doc == null || doc.getMetadata() == null) {
                continue;
            }
            Object gen = doc.getMetadata().get(RetrievalConstants.METADATA_GENERATION_ID);
            if (gen == null) {
                gen = doc.getMetadata().get("generationId");
            }
            if (gen != null) {
                String s = gen.toString().trim();
                if (!s.isBlank()) {
                    out.add(s);
                }
            }
        }
    }

    private static String computePublicationDigest(String repositoryId,
                                                   StorePublicationState storePub,
                                                   Set<String> docGenerations) {
        String payload = String.join("|",
                repositoryId != null ? repositoryId : "",
                Objects.toString(storePub.sparseGenId(), ""),
                Objects.toString(storePub.graphGenId(), ""),
                String.valueOf(storePub.graphSeq()),
                Objects.toString(storePub.graphSparseGenId(), ""),
                String.valueOf(storePub.graphNodes()),
                String.valueOf(storePub.graphEdges()),
                String.join(",", docGenerations != null ? docGenerations : Set.of())
        );
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(payload.hashCode());
        }
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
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
            Boolean callSitesEnabledOverride,
            Boolean graphEnabledOverride,
            int graphMaxHops,
            int graphMaxTier,
            double graphMinScoreThreshold,
            double graphHopDecay,
            int graphMaxFanoutPerNode,
            int graphMaxVisitedNodes,
            int graphMaxCandidates,
            RetrievalConfig.GraphWeightSnapshot graphWeightSnapshot,
            boolean parentEnrichmentEnabled,
            int maxContextDocuments,
            int maxContextSize,
            int reservedResponseSize,
            Boolean benchmarkUniformBudgetOverride
    ) {
        static ConfigSnapshot capture(RetrievalConfig rc, IntentRetrievalConfig ic, PromptBuilder pb) {
            return new ConfigSnapshot(
                    rc.getStrategy(),
                    rc.isCallSitesEnabled(),
                    rc.isGraphEnabled(),
                    rc.getStoredCallSitesEnabledOverride(),
                    rc.getStoredGraphEnabledOverride(),
                    rc.getGraphMaxHops(),
                    rc.getGraphMaxTier(),
                    rc.getGraphMinScoreThreshold(),
                    rc.getGraphHopDecay(),
                    rc.getGraphMaxFanoutPerNode(),
                    rc.getGraphMaxVisitedNodes(),
                    rc.getGraphMaxCandidates(),
                    rc.captureGraphWeightSnapshot(),
                    ic.isParentEnrichmentEnabled(),
                    pb.getMaxContextDocuments(),
                    pb.getMaxContextSize(),
                    pb.getReservedResponseSize(),
                    pb.getBenchmarkUniformBudgetOverride()
            );
        }

        void restore(RetrievalConfig rc, IntentRetrievalConfig ic, PromptBuilder pb) {
            rc.setStrategy(strategy);
            rc.setCallSitesEnabled(callSitesEnabled);
            rc.setGraphEnabled(graphEnabled);
            rc.setCallSitesEnabledOverride(callSitesEnabledOverride);
            rc.setGraphEnabledOverride(graphEnabledOverride);
            rc.setGraphMaxHops(graphMaxHops);
            rc.setGraphMaxTier(graphMaxTier);
            rc.setGraphMinScoreThreshold(graphMinScoreThreshold);
            rc.setGraphHopDecay(graphHopDecay);
            rc.setGraphMaxFanoutPerNode(graphMaxFanoutPerNode);
            rc.setGraphMaxVisitedNodes(graphMaxVisitedNodes);
            rc.setGraphMaxCandidates(graphMaxCandidates);
            rc.restoreGraphWeightSnapshot(graphWeightSnapshot);
            ic.setParentEnrichmentEnabled(parentEnrichmentEnabled);
            pb.setMaxContextDocuments(maxContextDocuments);
            pb.setMaxContextSize(maxContextSize);
            pb.setReservedResponseSize(reservedResponseSize);
            pb.setBenchmarkUniformBudgetOverride(benchmarkUniformBudgetOverride);
        }
    }
}
