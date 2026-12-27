package com.shravan.astra.service.evaluation.ablation;

import com.shravan.astra.config.IntentRetrievalConfig;
import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.dto.response.AblationReport;
import com.shravan.astra.model.retrieval.RetrievalStrategy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.TreeMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Controlled experimental ablation arms {@code A2} through {@code A10}, holding indexed
 * content, reranker, final top-K, and prompt limits constant while isolating each retrieval
 * and code-graph mechanism.
 */
public enum AblationArm {

    A2("A2", "Dense vector retrieval baseline", RetrievalStrategy.DENSE, false, false, false, 1, 1),
    A3("A3", "Sparse BM25 retrieval baseline", RetrievalStrategy.SPARSE, false, false, false, 1, 1),
    A4("A4", "Hybrid RRF (Dense + Sparse, no enrichment)", RetrievalStrategy.HYBRID, false, false, false, 1, 1),
    A5("A5", "Hybrid RRF + parent class enrichment", RetrievalStrategy.HYBRID, true, false, false, 1, 1),
    A6("A6", "Hybrid RRF + parent enrichment + call-site index", RetrievalStrategy.HYBRID, true, true, false, 1, 1),
    A7("A7", "Hybrid + Code Graph 1-hop (Tier 1 exact edges)", RetrievalStrategy.HYBRID, true, true, true, 1, 1),
    A8("A8", "Hybrid + Code Graph 2-hop (Tier 1 exact edges)", RetrievalStrategy.HYBRID, true, true, true, 2, 1),
    A9("A9", "Hybrid + Code Graph 2-hop (Tier 1-2 dispatch & fanout)", RetrievalStrategy.HYBRID, true, true, true, 2, 2),
    A10("A10", "Hybrid + Code Graph 2-hop (Tier 1-3 including heuristic)", RetrievalStrategy.HYBRID, true, true, true, 2, 3),
    PRODUCTION_HYBRID("PRODUCTION_HYBRID", "production hybrid", RetrievalStrategy.HYBRID, true, false, false, 2, 2),
    UNWEIGHTED_SEEDS("UNWEIGHTED_SEEDS", "unweighted seeds", RetrievalStrategy.HYBRID, true, true, true, 2, 2),
    NO_QUERY_PLAN("NO_QUERY_PLAN", "no query plan", RetrievalStrategy.HYBRID, true, true, true, 2, 2),
    UNIFORM_CONFIDENCE("UNIFORM_CONFIDENCE", "uniform confidence", RetrievalStrategy.HYBRID, true, true, true, 2, 2),
    NO_CONFIDENCE_RERANK("NO_CONFIDENCE_RERANK", "no confidence rerank", RetrievalStrategy.HYBRID, true, true, true, 2, 2),
    NO_FOCUSED_ARCHITECTURE("NO_FOCUSED_ARCHITECTURE", "no focused architecture", RetrievalStrategy.HYBRID, true, true, true, 2, 2),
    CALLS_ONLY("CALLS_ONLY", "calls only", RetrievalStrategy.HYBRID, true, true, true, 2, 2),
    NO_OVERRIDE("NO_OVERRIDE", "no override", RetrievalStrategy.HYBRID, true, true, true, 2, 2),
    NO_INHERITANCE("NO_INHERITANCE", "no inheritance", RetrievalStrategy.HYBRID, true, true, true, 2, 2);

    private final String armId;
    private final String description;
    private final RetrievalStrategy strategy;
    private final boolean parentEnrichmentEnabled;
    private final boolean callSitesEnabled;
    private final boolean graphEnabled;
    private final int graphMaxHops;
    private final int graphMaxTier;

    AblationArm(String armId,
                String description,
                RetrievalStrategy strategy,
                boolean parentEnrichmentEnabled,
                boolean callSitesEnabled,
                boolean graphEnabled,
                int graphMaxHops,
                int graphMaxTier) {
        this.armId = armId;
        this.description = description;
        this.strategy = strategy;
        this.parentEnrichmentEnabled = parentEnrichmentEnabled;
        this.callSitesEnabled = callSitesEnabled;
        this.graphEnabled = graphEnabled;
        this.graphMaxHops = graphMaxHops;
        this.graphMaxTier = graphMaxTier;
    }

    public static List<AblationArm> mechanisms() {
        return List.of(A9, UNWEIGHTED_SEEDS, NO_QUERY_PLAN, UNIFORM_CONFIDENCE, NO_CONFIDENCE_RERANK,
                NO_FOCUSED_ARCHITECTURE, CALLS_ONLY, NO_OVERRIDE, NO_INHERITANCE);
    }

    public static List<AblationArm> standardSequence() {
        return List.of(A2, A3, A4, A5, A6, A7, A8, A9, A10);
    }

    public String getArmId() { return armId; }
    public String getDescription() { return description; }
    public RetrievalStrategy getStrategy() { return strategy; }
    public boolean isParentEnrichmentEnabled() { return parentEnrichmentEnabled; }
    public boolean isCallSitesEnabled() { return callSitesEnabled; }
    public boolean isGraphEnabled() { return graphEnabled; }
    public int getGraphMaxHops() { return graphMaxHops; }
    public int getGraphMaxTier() { return graphMaxTier; }

    public void applyTo(RetrievalConfig retrievalConfig, IntentRetrievalConfig intentConfig) {
        if (retrievalConfig != null) {
            retrievalConfig.setStrategy(strategy);
            retrievalConfig.setCallSitesEnabled(callSitesEnabled);
            retrievalConfig.setGraphEnabled(graphEnabled);
            retrievalConfig.setGraphMaxHops(graphMaxHops);
            retrievalConfig.setGraphMaxTier(graphMaxTier);
        }
        if (intentConfig != null) {
            intentConfig.setParentEnrichmentEnabled(parentEnrichmentEnabled);
        }
    }

    public String computePolicyChecksum(RetrievalConfig retrievalConfig,
                                        IntentRetrievalConfig intentConfig,
                                        AblationReport.ArmInvariantConfig invariants) {
        Map<String, Object> canonical = resolvedPolicy(retrievalConfig, intentConfig, invariants);
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Object> e : canonical.entrySet()) {
            sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        }
        return sha256Hex(sb.toString());
    }

    public Map<String, Object> resolvedPolicy(RetrievalConfig retrievalConfig, IntentRetrievalConfig intentConfig,
                                               AblationReport.ArmInvariantConfig invariants) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("arm", armId);
        canonical.put("strategy", strategy.name());
        canonical.put("parentEnrichmentEnabled", parentEnrichmentEnabled);
        canonical.put("callSitesEnabled", callSitesEnabled);
        canonical.put("graphEnabled", graphEnabled);
        canonical.put("graphMaxHops", graphMaxHops);
        canonical.put("graphMaxTier", graphMaxTier);
        boolean structuredRanking = false;
        if (retrievalConfig != null) {
            var rankingMode = retrievalConfig.resolveHeuristicRankingMode();
            structuredRanking = rankingMode == RetrievalConfig.HeuristicRankingMode.STRUCTURED;
            canonical.put("heuristicRankingMode", rankingMode.name());
            canonical.put("rrfK", retrievalConfig.getRrfK());
            canonical.put("defaultDenseWeight", retrievalConfig.getDefaultDenseWeight());
            canonical.put("defaultSparseWeight", retrievalConfig.getDefaultSparseWeight());
            canonical.put("defaultGraphWeight", retrievalConfig.getDefaultGraphWeight());
            canonical.put("graphHopDecay", retrievalConfig.getGraphHopDecay());
            canonical.put("graphMinScoreThreshold", retrievalConfig.getGraphMinScoreThreshold());
            canonical.put("graphMaxFanoutPerNode", retrievalConfig.getGraphMaxFanoutPerNode());
            canonical.put("graphMaxVisitedNodes", retrievalConfig.getGraphMaxVisitedNodes());
            canonical.put("graphMaxCandidates", retrievalConfig.getGraphMaxCandidates());
            if (structuredRanking) {
                canonical.put("structuredReservedGraphShare", retrievalConfig.getStructuredReservedGraphShare());
                canonical.put("structuredProtectedBaselineShare", retrievalConfig.getStructuredProtectedBaselineShare());
                canonical.put("structuredMaxGraphOnlySlots", retrievalConfig.getStructuredMaxGraphOnlySlots());
                canonical.put("structuredVerifiedTierCeiling", retrievalConfig.getStructuredVerifiedTierCeiling());
            }
            for (com.shravan.astra.model.retrieval.QueryIntent intent : com.shravan.astra.model.retrieval.QueryIntent.values()) {
                canonical.put("intentDense." + intent.name(), retrievalConfig.getDenseWeight(intent));
                canonical.put("intentSparse." + intent.name(), retrievalConfig.getSparseWeight(intent));
                canonical.put("intentGraph." + intent.name(), retrievalConfig.getGraphWeight(intent));
            }
        }
        if (intentConfig != null) {
            canonical.put("similarityThreshold", intentConfig.getSimilarityThreshold());
            if (structuredRanking) {
                canonical.put("wStructuralRelation", intentConfig.getWStructuralRelation());
                canonical.put("wStructuralPath", intentConfig.getWStructuralPath());
                canonical.put("wStructuralSeedSupport", intentConfig.getWStructuralSeedSupport());
                canonical.put("wStructuralRole", intentConfig.getWStructuralRole());
                canonical.put("wStructuralCallSite", intentConfig.getWStructuralCallSite());
                canonical.put("wStructuralRedundancy", intentConfig.getWStructuralRedundancy());
            }
        }
        if (invariants != null) {
            canonical.put("rerankingStrategy", invariants.rerankingStrategy());
            canonical.put("finalTopK", invariants.finalTopK());
            canonical.put("maxContextDocuments", invariants.maxContextDocuments());
            canonical.put("maxContextSize", invariants.maxContextSize());
            canonical.put("reservedResponseSize", invariants.reservedResponseSize());
            canonical.put("indexedContentDigest", invariants.indexedContentDigest());
            canonical.put("sourceRevision", invariants.sourceRevision());
        }
        if (EvaluationScope.current() != null && intentConfig != null && retrievalConfig != null) {
            canonical.put("mechanisms", EvaluationScope.mechanisms());
            canonical.put("legacyRankOnly", EvaluationScope.rankOnly());
            canonical.put("graphMaxHops", retrievalConfig.getGraphMaxHops());
            canonical.put("graphMaxTier", retrievalConfig.getGraphMaxTier());
            canonical.put("fixedTraversal", EvaluationScope.current().options.fixedTraversal());
            canonical.put("productionDepth", EvaluationScope.current().options.productionDepth());
            canonical.put("candidateCap", retrievalConfig.getMaxCandidateDepth());
            canonical.put("parentSlotStrategy", intentConfig.getParentSlotStrategy());
            canonical.put("retrievalWeight", intentConfig.getWRetrieval());
            canonical.put("symbolWeight", intentConfig.getWSymbol());
            canonical.put("completenessWeight", intentConfig.getWCompleteness());
            for (var intent : com.shravan.astra.model.retrieval.QueryIntent.values()) {
                canonical.put("productionK." + intent, intentConfig.getFinalTopK(intent));
                canonical.put("threshold." + intent, intentConfig.getEffectiveThreshold(intent));
                canonical.put("rawK." + intent, intentConfig.getRawTopK(intent));
                canonical.put("chunkWeights." + intent, new TreeMap<>(intentConfig.getChunkTypeWeights(intent)));
                canonical.put("candidateDepth." + intent, intentConfig.getEffectiveCandidateDepth(intent));
            }
        }
        return Collections.unmodifiableMap(canonical);
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
