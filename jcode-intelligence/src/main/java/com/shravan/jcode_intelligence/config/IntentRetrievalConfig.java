package com.shravan.jcode_intelligence.config;

import com.shravan.jcode_intelligence.service.evaluation.ablation.EvaluationScope;

import com.shravan.jcode_intelligence.model.QueryIntent;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

import java.util.EnumMap;
import java.util.Map;

/**
 * Centralized configuration for intent-aware retrieval and heuristic reranking.
 *
 * <p>Provides per-intent:
 * <ul>
 *   <li>Chunk-type weights for reranking</li>
 *   <li>Adaptive Top-K values (raw fetch + final return)</li>
 *   <li>Configurable heuristic reranking weights (w_retrieval, w_symbol, w_completeness, neutral score)</li>
 *   <li>Default reranking strategy selection</li>
 * </ul>
 *
 * <p>All values are configurable via {@code application.properties}.
 */
@Configuration
public class IntentRetrievalConfig {

    // ── Heuristic Reranking & Strategy Configuration ─────────

    @Value("${astra.retrieval.rerank.strategy:heuristic}")
    private String rerankingStrategy = "heuristic";

    @Value("${astra.retrieval.rerank.w-retrieval:10.0}")
    private double wRetrieval = 10.0;

    @Value("${astra.retrieval.rerank.w-symbol:1.0}")
    private double wSymbol = 1.0;

    @Value("${astra.retrieval.rerank.w-completeness:1.0}")
    private double wCompleteness = 1.0;

    @Value("${astra.retrieval.rerank.neutral-retrieval-score:0.5}")
    private double neutralRetrievalScore = 0.5;

    public static final double BASELINE_W_STRUCTURAL_RELATION = 0.14;
    public static final double BASELINE_W_STRUCTURAL_PATH = 0.12;
    public static final double BASELINE_W_STRUCTURAL_SEED_SUPPORT = 0.08;
    public static final double BASELINE_W_STRUCTURAL_ROLE = 0.08;
    public static final double BASELINE_W_STRUCTURAL_CALL_SITE = 0.10;
    public static final double BASELINE_W_STRUCTURAL_REDUNDANCY = 0.08;

    @Value("${astra.retrieval.rerank.w-structural-relation:0.14}")
    private double wStructuralRelation = BASELINE_W_STRUCTURAL_RELATION;

    @Value("${astra.retrieval.rerank.w-structural-path:0.12}")
    private double wStructuralPath = BASELINE_W_STRUCTURAL_PATH;

    @Value("${astra.retrieval.rerank.w-structural-seed-support:0.08}")
    private double wStructuralSeedSupport = BASELINE_W_STRUCTURAL_SEED_SUPPORT;

    @Value("${astra.retrieval.rerank.w-structural-role:0.08}")
    private double wStructuralRole = BASELINE_W_STRUCTURAL_ROLE;

    /** Compatibility property retained for existing deployments. Structured scoring now
     * uses call sites as alternative witnesses in relation/confidence/role. */
    @Deprecated
    @Value("${astra.retrieval.rerank.w-structural-call-site:0.10}")
    private double wStructuralCallSite = BASELINE_W_STRUCTURAL_CALL_SITE;

    @Value("${astra.retrieval.rerank.w-structural-redundancy:0.08}")
    private double wStructuralRedundancy = BASELINE_W_STRUCTURAL_REDUNDANCY;

    // ── Adaptive Top-K per Intent ─────────────────────────────

    @Value("${astra.retrieval.topk.method:5}")
    private int methodTopK = 5;

    @Value("${astra.retrieval.topk.class:8}")
    private int classTopK = 8;

    @Value("${astra.retrieval.topk.package:15}")
    private int packageTopK = 15;

    @Value("${astra.retrieval.topk.architecture:20}")
    private int architectureTopK = 20;

    @Value("${astra.retrieval.topk.workflow:10}")
    private int workflowTopK = 10;

    @Value("${astra.retrieval.topk.relationship:12}")
    private int relationshipTopK = 12;

    @Value("${astra.retrieval.topk.search:5}")
    private int searchTopK = 5;

    @Value("${astra.retrieval.topk.design:15}")
    private int designTopK = 15;

    @Value("${astra.retrieval.topk.unknown:5}")
    private int unknownTopK = 5;

    public static final double BASELINE_SIMILARITY_THRESHOLD = 0.50;
    public static final int BASELINE_RAW_FETCH_MULTIPLIER = 2;
    public static final int BASELINE_ARCHITECTURE_CANDIDATE_CAP = 5;
    public static final boolean BASELINE_PARENT_ENRICHMENT_ENABLED = true;
    public static final String BASELINE_PARENT_SLOT_STRATEGY = "PREPEND";
    public static final int BASELINE_MAX_PARENT_SLOTS = 1;
    public static final double BASELINE_TEST_DEMOTION = 35.0;
    public static final double BASELINE_SYMBOL_BONUS_ELEMENT = 100.0;
    public static final double BASELINE_SYMBOL_BONUS_FRAGMENT = 90.0;
    public static final double BASELINE_SYMBOL_BONUS_CLASS = 80.0;
    public static final boolean BASELINE_DIVERSITY_ENABLED = false;
    public static final int BASELINE_MAX_SIBLING_CHUNKS = 2;
    public static final int BASELINE_MAX_CLASS_HELPER_CHUNKS = 6;
    public static final int BASELINE_MAX_GRAPH_EVIDENCE_SLOTS = 3;
    public static final int BASELINE_PRIMARY_ANCHOR_FLOOR = 5;
    public static final double BASELINE_STRONG_GRAPH_MIN_SCORE = 0.40;

    @Value("${astra.retrieval.raw-fetch-multiplier:2}")
    private int rawFetchMultiplier = BASELINE_RAW_FETCH_MULTIPLIER;

    @Value("${astra.retrieval.similarity-threshold:0.50}")
    private double similarityThreshold = BASELINE_SIMILARITY_THRESHOLD;

    @Value("${astra.retrieval.architecture-candidate-cap:5}")
    private int architectureCandidateCap = BASELINE_ARCHITECTURE_CANDIDATE_CAP;

    @Value("${astra.retrieval.parent-enrichment.enabled:true}")
    private boolean parentEnrichmentEnabled = BASELINE_PARENT_ENRICHMENT_ENABLED;

    @Value("${astra.retrieval.parent-slot-strategy:PREPEND}")
    private String parentSlotStrategy = BASELINE_PARENT_SLOT_STRATEGY;

    @Value("${astra.retrieval.max-parent-slots:1}")
    private int maxParentSlots = BASELINE_MAX_PARENT_SLOTS;

    @Value("${astra.retrieval.rerank.test-demotion:35.0}")
    private double testDemotion = BASELINE_TEST_DEMOTION;

    @Value("${astra.retrieval.rerank.symbol-bonus-element:100.0}")
    private double symbolBonusElement = BASELINE_SYMBOL_BONUS_ELEMENT;

    @Value("${astra.retrieval.rerank.symbol-bonus-fragment:90.0}")
    private double symbolBonusFragment = BASELINE_SYMBOL_BONUS_FRAGMENT;

    @Value("${astra.retrieval.rerank.symbol-bonus-class:80.0}")
    private double symbolBonusClass = BASELINE_SYMBOL_BONUS_CLASS;

    @Value("${astra.retrieval.rerank.diversity.enabled:false}")
    private boolean diversityEnabled = BASELINE_DIVERSITY_ENABLED;

    @Value("${astra.retrieval.rerank.max-sibling-chunks:2}")
    private int maxSiblingChunks = BASELINE_MAX_SIBLING_CHUNKS;

    @Value("${astra.retrieval.rerank.max-class-helper-chunks:6}")
    private int maxClassHelperChunks = BASELINE_MAX_CLASS_HELPER_CHUNKS;

    @Value("${astra.retrieval.rerank.max-graph-evidence-slots:3}")
    private int maxGraphEvidenceSlots = BASELINE_MAX_GRAPH_EVIDENCE_SLOTS;

    @Value("${astra.retrieval.rerank.primary-anchor-floor:5}")
    private int primaryAnchorFloor = BASELINE_PRIMARY_ANCHOR_FLOOR;

    @Value("${astra.retrieval.rerank.strong-graph-min-score:0.40}")
    private double strongGraphMinScore = BASELINE_STRONG_GRAPH_MIN_SCORE;

    @Value("${astra.debug.intent:true}")
    private boolean debugIntentEnabled;

    /**
     * Immutable profile exposing the complete effective retrieval and fusion parameters
     * for a given query intent.
     */
    public record IntentRetrievalProfile(
            QueryIntent intent,
            int finalTopK,
            int rawTopK,
            int effectiveCandidateDepth,
            int denseBranchDepth,
            int sparseBranchDepth,
            int rrfDepth,
            double similarityThreshold,
            int architectureCandidateCap,
            boolean parentEnrichmentEnabled,
            String parentSlotStrategy,
            int maxParentSlots
    ) {
        public IntentRetrievalProfile(
                QueryIntent intent,
                int finalTopK,
                int rawTopK,
                int effectiveCandidateDepth,
                int denseBranchDepth,
                int sparseBranchDepth,
                int rrfDepth,
                double similarityThreshold,
                int architectureCandidateCap
        ) {
            this(intent, finalTopK, rawTopK, effectiveCandidateDepth, denseBranchDepth,
                    sparseBranchDepth, rrfDepth, similarityThreshold, architectureCandidateCap,
                    BASELINE_PARENT_ENRICHMENT_ENABLED, BASELINE_PARENT_SLOT_STRATEGY, BASELINE_MAX_PARENT_SLOTS);
        }
    }

    /**
     * Returns the full effective retrieval profile for the given intent.
     */
    public IntentRetrievalProfile getProfile(QueryIntent intent) {
        int finalK = getFinalTopK(intent);
        int rawK = getRawTopK(intent);
        int candDepth = getEffectiveCandidateDepth(intent);
        return new IntentRetrievalProfile(
                intent,
                finalK,
                rawK,
                candDepth,
                candDepth,
                candDepth,
                candDepth,
                similarityThreshold,
                architectureCandidateCap,
                parentEnrichmentEnabled,
                parentSlotStrategy,
                maxParentSlots
        );
    }

    /**
     * Returns the effective candidate depth fetched upstream for this intent.
     * For ARCHITECTURE, candidate searches are capped by {@code architectureCandidateCap} (default 5)
     * to prevent broad term searches from overwhelming structural architectural context.
     * For other intents, candidate depth equals {@code getRawTopK(intent)}.
     */
    public int getEffectiveCandidateDepth(QueryIntent intent) {
        return getEffectiveCandidateDepth(intent, getRawTopK(intent));
    }

    /**
     * Returns the effective candidate depth given a requested raw top-K.
     * Applies the architecture candidate cap when intent is ARCHITECTURE.
     */
    public int getEffectiveCandidateDepth(QueryIntent intent, int requestedRawTopK) {
        int baseDepth = requestedRawTopK > 0 ? requestedRawTopK : getRawTopK(intent);
        if (intent == QueryIntent.ARCHITECTURE) {
            return Math.min(baseDepth, architectureCandidateCap);
        }
        return baseDepth;
    }

    /**
     * Effective dense branch fetch depth for the given intent.
     */
    public int getEffectiveDenseBranchDepth(QueryIntent intent) {
        return getEffectiveCandidateDepth(intent);
    }

    /**
     * Effective sparse branch fetch depth for the given intent.
     */
    public int getEffectiveSparseBranchDepth(QueryIntent intent) {
        return getEffectiveCandidateDepth(intent);
    }

    /**
     * Effective RRF fusion depth for the given intent.
     */
    public int getEffectiveRrfDepth(QueryIntent intent) {
        return getEffectiveCandidateDepth(intent);
    }

    /**
     * Effective final return depth after reranking for the given intent.
     */
    public int getEffectiveFinalDepth(QueryIntent intent) {
        return getFinalTopK(intent);
    }

    /**
     * Effective dense similarity threshold.
     */
    public double getEffectiveThreshold(QueryIntent intent) {
        return similarityThreshold;
    }

    public boolean isParentEnrichmentEnabled() {
        var evaluation = EvaluationScope.current();
        if (evaluation != null && evaluation.arm != null) return evaluation.arm.isParentEnrichmentEnabled();
        return parentEnrichmentEnabled;
    }

    public void setParentEnrichmentEnabled(boolean parentEnrichmentEnabled) {
        this.parentEnrichmentEnabled = parentEnrichmentEnabled;
    }

    public String getParentSlotStrategy() {
        return parentSlotStrategy;
    }

    public void setParentSlotStrategy(String parentSlotStrategy) {
        this.parentSlotStrategy = (parentSlotStrategy != null && !parentSlotStrategy.isBlank())
                ? parentSlotStrategy.trim().toUpperCase(java.util.Locale.ROOT)
                : BASELINE_PARENT_SLOT_STRATEGY;
    }

    public int getMaxParentSlots() {
        return maxParentSlots;
    }

    public void setMaxParentSlots(int maxParentSlots) {
        this.maxParentSlots = Math.max(0, maxParentSlots);
    }

    public double getTestDemotion() {
        return testDemotion;
    }

    public void setTestDemotion(double testDemotion) {
        this.testDemotion = testDemotion;
    }

    public double getSymbolBonusElement() {
        return symbolBonusElement;
    }

    public void setSymbolBonusElement(double symbolBonusElement) {
        this.symbolBonusElement = symbolBonusElement;
    }

    public double getSymbolBonusFragment() {
        return symbolBonusFragment;
    }

    public void setSymbolBonusFragment(double symbolBonusFragment) {
        this.symbolBonusFragment = symbolBonusFragment;
    }

    public double getSymbolBonusClass() {
        return symbolBonusClass;
    }

    public void setSymbolBonusClass(double symbolBonusClass) {
        this.symbolBonusClass = symbolBonusClass;
    }

    public int getArchitectureCandidateCap() {
        return architectureCandidateCap;
    }

    public void setArchitectureCandidateCap(int architectureCandidateCap) {
        this.architectureCandidateCap = architectureCandidateCap;
    }

    public int getRawFetchMultiplier() {
        return rawFetchMultiplier;
    }

    public void setRawFetchMultiplier(int rawFetchMultiplier) {
        this.rawFetchMultiplier = rawFetchMultiplier;
    }

    public void setSimilarityThreshold(double similarityThreshold) {
        this.similarityThreshold = similarityThreshold;
    }

    public void setMethodTopK(int methodTopK) { this.methodTopK = methodTopK; }
    public void setClassTopK(int classTopK) { this.classTopK = classTopK; }
    public void setPackageTopK(int packageTopK) { this.packageTopK = packageTopK; }
    public void setArchitectureTopK(int architectureTopK) { this.architectureTopK = architectureTopK; }
    public void setWorkflowTopK(int workflowTopK) { this.workflowTopK = workflowTopK; }
    public void setRelationshipTopK(int relationshipTopK) { this.relationshipTopK = relationshipTopK; }
    public void setSearchTopK(int searchTopK) { this.searchTopK = searchTopK; }
    public void setDesignTopK(int designTopK) { this.designTopK = designTopK; }
    public void setUnknownTopK(int unknownTopK) { this.unknownTopK = unknownTopK; }

    /**
     * Returns the final Top-K for a given intent (how many results to return after reranking).
     */
    public int getFinalTopK(QueryIntent intent) {
        return switch (intent) {
            case METHOD -> methodTopK;
            case CLASS -> classTopK;
            case PACKAGE -> packageTopK;
            case ARCHITECTURE -> architectureTopK;
            case WORKFLOW -> workflowTopK;
            case RELATIONSHIP -> relationshipTopK;
            case SEARCH -> searchTopK;
            case DESIGN -> designTopK;
            case UNKNOWN -> unknownTopK;
        };
    }

    /**
     * Returns the raw Top-K for a given intent (how many candidates to fetch before reranking).
     */
    public int getRawTopK(QueryIntent intent) {
        return getFinalTopK(intent) * rawFetchMultiplier;
    }

    public double getSimilarityThreshold() {
        return similarityThreshold;
    }

    public boolean isDebugIntentEnabled() {
        return debugIntentEnabled;
    }

    public String getRerankingStrategy() {
        return rerankingStrategy;
    }

    public void setRerankingStrategy(String rerankingStrategy) {
        this.rerankingStrategy = rerankingStrategy;
    }

    public double getWRetrieval() {
        return wRetrieval;
    }

    public void setWRetrieval(double wRetrieval) {
        this.wRetrieval = wRetrieval;
    }

    public double getWSymbol() {
        return wSymbol;
    }

    public void setWSymbol(double wSymbol) {
        this.wSymbol = wSymbol;
    }

    public double getWCompleteness() {
        return wCompleteness;
    }

    public void setWCompleteness(double wCompleteness) {
        this.wCompleteness = wCompleteness;
    }

    public double getNeutralRetrievalScore() {
        return neutralRetrievalScore;
    }

    public void setNeutralRetrievalScore(double neutralRetrievalScore) {
        this.neutralRetrievalScore = neutralRetrievalScore;
    }

    public boolean isDiversityEnabled() {
        return diversityEnabled;
    }

    public void setDiversityEnabled(boolean diversityEnabled) {
        this.diversityEnabled = diversityEnabled;
    }

    public int getMaxSiblingChunks() {
        return maxSiblingChunks;
    }

    public void setMaxSiblingChunks(int maxSiblingChunks) {
        this.maxSiblingChunks = maxSiblingChunks;
    }

    public int getMaxClassHelperChunks() {
        return maxClassHelperChunks;
    }

    public void setMaxClassHelperChunks(int maxClassHelperChunks) {
        this.maxClassHelperChunks = Math.max(1, maxClassHelperChunks);
    }

    public int getMaxGraphEvidenceSlots() {
        return maxGraphEvidenceSlots;
    }

    public void setMaxGraphEvidenceSlots(int maxGraphEvidenceSlots) {
        this.maxGraphEvidenceSlots = Math.max(0, maxGraphEvidenceSlots);
    }

    public int getPrimaryAnchorFloor() {
        return primaryAnchorFloor;
    }

    public void setPrimaryAnchorFloor(int primaryAnchorFloor) {
        this.primaryAnchorFloor = Math.max(1, primaryAnchorFloor);
    }

    public double getStrongGraphMinScore() {
        return strongGraphMinScore;
    }

    public void setStrongGraphMinScore(double strongGraphMinScore) {
        if (Double.isFinite(strongGraphMinScore) && strongGraphMinScore >= 0.0) {
            this.strongGraphMinScore = strongGraphMinScore;
        }
    }

    @jakarta.annotation.PostConstruct
    public void validateStructuralWeights() {
        validateNonNegativeFinite("astra.retrieval.rerank.w-structural-relation", wStructuralRelation);
        validateNonNegativeFinite("astra.retrieval.rerank.w-structural-path", wStructuralPath);
        validateNonNegativeFinite("astra.retrieval.rerank.w-structural-seed-support", wStructuralSeedSupport);
        validateNonNegativeFinite("astra.retrieval.rerank.w-structural-role", wStructuralRole);
        validateNonNegativeFinite("astra.retrieval.rerank.w-structural-call-site", wStructuralCallSite);
        validateNonNegativeFinite("astra.retrieval.rerank.w-structural-redundancy", wStructuralRedundancy);
    }

    private static void validateNonNegativeFinite(String property, double value) {
        if (!Double.isFinite(value) || value < 0.0) {
            throw new IllegalArgumentException(property + " must be finite and non-negative, got: " + value);
        }
    }

    public double getWStructuralRelation() {
        return wStructuralRelation;
    }

    public void setWStructuralRelation(double wStructuralRelation) {
        if (Double.isFinite(wStructuralRelation) && wStructuralRelation >= 0.0) {
            this.wStructuralRelation = wStructuralRelation;
        }
    }

    public double getWStructuralPath() {
        return wStructuralPath;
    }

    public void setWStructuralPath(double wStructuralPath) {
        if (Double.isFinite(wStructuralPath) && wStructuralPath >= 0.0) {
            this.wStructuralPath = wStructuralPath;
        }
    }

    public double getWStructuralSeedSupport() {
        return wStructuralSeedSupport;
    }

    public void setWStructuralSeedSupport(double wStructuralSeedSupport) {
        if (Double.isFinite(wStructuralSeedSupport) && wStructuralSeedSupport >= 0.0) {
            this.wStructuralSeedSupport = wStructuralSeedSupport;
        }
    }

    public double getWStructuralRole() {
        return wStructuralRole;
    }

    public void setWStructuralRole(double wStructuralRole) {
        if (Double.isFinite(wStructuralRole) && wStructuralRole >= 0.0) {
            this.wStructuralRole = wStructuralRole;
        }
    }

    @Deprecated
    public double getWStructuralCallSite() {
        return wStructuralCallSite;
    }

    @Deprecated
    public void setWStructuralCallSite(double wStructuralCallSite) {
        if (Double.isFinite(wStructuralCallSite) && wStructuralCallSite >= 0.0) {
            this.wStructuralCallSite = wStructuralCallSite;
        }
    }

    public double getWStructuralRedundancy() {
        return wStructuralRedundancy;
    }

    public void setWStructuralRedundancy(double wStructuralRedundancy) {
        if (Double.isFinite(wStructuralRedundancy) && wStructuralRedundancy >= 0.0) {
            this.wStructuralRedundancy = wStructuralRedundancy;
        }
    }

    // ── Chunk-Type Weights per Intent ─────────────────────────

    /**
     * Returns the chunk-type weight map for a given intent.
     * Keys are chunk type strings (METHOD, CLASS, PACKAGE, FIELD, etc.).
     * Values are weight multipliers used in reranking.
     */
    public Map<String, Double> getChunkTypeWeights(QueryIntent intent) {
        return switch (intent) {
            case METHOD -> buildWeightMap(2.0, 1.2, 0.3, 0.2, 0.8, 0.5, 1.8);
            case CLASS -> buildWeightMap(1.0, 2.0, 0.5, 0.3, 1.2, 0.5, 0.8);
            case PACKAGE -> buildWeightMap(0.3, 1.5, 3.0, 0.0, 1.0, 0.0, 0.0);
            case ARCHITECTURE -> buildWeightMap(0.5, 2.5, 3.0, 0.0, 2.2, 0.2, 0.0);
            case WORKFLOW -> buildWeightMap(1.5, 1.5, 1.2, 0.2, 1.0, 0.5, 1.3);
            case RELATIONSHIP -> buildWeightMap(1.2, 1.8, 0.5, 0.2, 1.5, 0.3, 0.8);
            case SEARCH -> buildWeightMap(1.5, 1.5, 0.5, 0.5, 1.0, 0.5, 1.0);
            case DESIGN -> buildWeightMap(0.5, 1.8, 1.5, 0.0, 1.5, 0.0, 0.0);
            case UNKNOWN -> buildWeightMap(1.0, 1.0, 0.5, 0.3, 0.8, 0.4, 0.8);
        };
    }

    /**
     * Builds a weight map from ordered values.
     * Order: METHOD, CLASS, PACKAGE, FIELD, INTERFACE, CONSTRUCTOR, METHOD_FRAGMENT
     */
    private Map<String, Double> buildWeightMap(double method, double clazz, double pkg,
                                                double field, double iface,
                                                double constructor, double fragment) {
        Map<String, Double> weights = new java.util.HashMap<>();
        weights.put("METHOD", method);
        weights.put("CLASS", clazz);
        weights.put("PACKAGE", pkg);
        weights.put("FIELD", field);
        weights.put("INTERFACE", iface);
        weights.put("CONSTRUCTOR", constructor);
        weights.put("METHOD_FRAGMENT", fragment);
        weights.put("ENUM", clazz);    // Treat ENUM same as CLASS
        weights.put("RECORD", clazz);  // Treat RECORD same as CLASS
        return weights;
    }

    @org.springframework.context.annotation.Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public com.fasterxml.jackson.databind.ObjectMapper objectMapper() {
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        mapper.findAndRegisterModules();
        return mapper;
    }
}
