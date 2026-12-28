package com.shravan.astra.config;

import com.shravan.astra.service.evaluation.ablation.EvaluationScope;

import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.retrieval.RetrievalStrategy;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

import java.util.EnumMap;
import java.util.Map;

/**
 * Configuration for sparse BM25 and hybrid retrieval.
 *
 * <p>Controls BM25 tuning parameters (k1, b), fuzzy matching thresholds, field boosts,
 * storage directories for Lucene index generations, and retrieval strategy selection.
 */
@Configuration
public class RetrievalConfig {

    public static final int BASELINE_RRF_K = 60;
    public static final double BASELINE_DENSE_WEIGHT = 0.5;
    public static final double BASELINE_SPARSE_WEIGHT = 0.5;
    public static final double BASELINE_GRAPH_WEIGHT = 0.4;
    public static final double BASELINE_GRAPH_WEIGHT_CLASS = 0.0;
    public static final double BASELINE_GRAPH_WEIGHT_METHOD = 0.0;
    public static final double BASELINE_GRAPH_WEIGHT_SEARCH = 0.0;
    public static final double BASELINE_GRAPH_WEIGHT_PACKAGE = 0.25;
    public static final double BASELINE_GRAPH_WEIGHT_ARCHITECTURE = 0.30;
    public static final double BASELINE_GRAPH_WEIGHT_DESIGN = 0.35;
    public static final double BASELINE_GRAPH_WEIGHT_WORKFLOW = 0.30;
    public static final double BASELINE_GRAPH_WEIGHT_RELATIONSHIP = 0.32;
    public static final double BASELINE_GRAPH_WEIGHT_UNKNOWN = 0.20;
    public static final double SELECTIVE_CLASS_METHOD_GRAPH_WEIGHT = 0.20;
    public static final int BASELINE_MAX_CANDIDATE_DEPTH = 100;
    public static final float BASELINE_PACKAGE_NAME_BOOST = 1.0f;
    public static final int BASELINE_GRAPH_MAX_HOPS = 2;
    public static final double BASELINE_GRAPH_HOP_DECAY = 0.85;
    public static final double BASELINE_GRAPH_MIN_SCORE = 0.25;
    public static final int BASELINE_GRAPH_MAX_TIER = 2;
    public static final int BASELINE_GRAPH_MAX_FANOUT_PER_NODE = 16;
    public static final int BASELINE_GRAPH_MAX_VISITED_NODES = 200;
    public static final int BASELINE_GRAPH_MAX_CANDIDATES = 20;
    public static final double BASELINE_STRUCTURED_RESERVED_GRAPH_SHARE = 0.25;
    public static final double BASELINE_STRUCTURED_PROTECTED_BASELINE_SHARE = 0.50;
    public static final int BASELINE_STRUCTURED_MAX_GRAPH_ONLY_SLOTS = 8;
    public static final int BASELINE_STRUCTURED_VERIFIED_TIER_CEILING = 2;

    public enum HeuristicRankingMode {
        LEGACY,
        STRUCTURED
    }

    @Value("${astra.retrieval.strategy:HYBRID}")
    private RetrievalStrategy strategy = RetrievalStrategy.HYBRID;

    @Value("${astra.retrieval.sparse.enabled:true}")
    private boolean sparseEnabled = true;

    @Value("${astra.retrieval.sparse.index-dir:data/sparse-index}")
    private String indexDir = "data/sparse-index";

    @Value("${astra.retrieval.sparse.k1:1.2}")
    private float k1 = 1.2f;

    @Value("${astra.retrieval.sparse.b:0.75}")
    private float b = 0.75f;

    @Value("${astra.retrieval.sparse.fuzzy-min-term-length:4}")
    private int fuzzyMinTermLength = 4;

    @Value("${astra.retrieval.sparse.fuzzy-max-edits:1}")
    private int fuzzyMaxEdits = 1;

    @Value("${astra.retrieval.sparse.boost.content:1.0}")
    private float contentBoost = 1.0f;

    @Value("${astra.retrieval.sparse.boost.element-name:4.0}")
    private float elementNameBoost = 4.0f;

    @Value("${astra.retrieval.sparse.boost.class-name:2.0}")
    private float classNameBoost = 2.0f;

    @Value("${astra.retrieval.sparse.boost.file-path:1.5}")
    private float filePathBoost = 1.5f;

    @Value("${astra.retrieval.sparse.boost.signature:1.5}")
    private float signatureBoost = 1.5f;

    @Value("${astra.retrieval.sparse.boost.package-name:1.0}")
    private float packageNameBoost = BASELINE_PACKAGE_NAME_BOOST;

    @Value("${astra.retrieval.rrf.k:60}")
    private int rrfK = BASELINE_RRF_K;

    @Value("${astra.retrieval.rrf.weight.dense:0.5}")
    private double defaultDenseWeight = BASELINE_DENSE_WEIGHT;

    @Value("${astra.retrieval.rrf.weight.sparse:0.5}")
    private double defaultSparseWeight = BASELINE_SPARSE_WEIGHT;

    private double defaultGraphWeight = BASELINE_GRAPH_WEIGHT;

    private boolean defaultGraphWeightExplicit = false;

    @Value("${astra.retrieval.graph.enabled:true}")
    private boolean graphEnabled = true;

    private final ThreadLocal<Boolean> graphEnabledThreadOverride = new ThreadLocal<>();

    @Value("${astra.retrieval.call-sites.enabled:true}")
    private boolean callSitesEnabled = true;

    private final ThreadLocal<Boolean> callSitesEnabledThreadOverride = new ThreadLocal<>();

    @Value("${astra.retrieval.heuristic-ranking-mode:LEGACY}")
    private HeuristicRankingMode heuristicRankingMode = HeuristicRankingMode.LEGACY;

    private final ThreadLocal<HeuristicRankingMode> heuristicRankingModeThreadOverride = new ThreadLocal<>();

    private final ThreadLocal<RetrievalStrategy> effectiveStrategyThreadOverride = new ThreadLocal<>();

    @Value("${astra.retrieval.structured.reserved-graph-share:0.25}")
    private double structuredReservedGraphShare = BASELINE_STRUCTURED_RESERVED_GRAPH_SHARE;

    @Value("${astra.retrieval.structured.protected-baseline-share:0.50}")
    private double structuredProtectedBaselineShare = BASELINE_STRUCTURED_PROTECTED_BASELINE_SHARE;

    @Value("${astra.retrieval.structured.max-graph-only-slots:8}")
    private int structuredMaxGraphOnlySlots = BASELINE_STRUCTURED_MAX_GRAPH_ONLY_SLOTS;

    @Value("${astra.retrieval.structured.verified-tier-ceiling:2}")
    private int structuredVerifiedTierCeiling = BASELINE_STRUCTURED_VERIFIED_TIER_CEILING;

    @Value("${astra.retrieval.graph.max-hops:2}")
    private int graphMaxHops = BASELINE_GRAPH_MAX_HOPS;

    @Value("${astra.retrieval.graph.hop-decay:0.85}")
    private double graphHopDecay = BASELINE_GRAPH_HOP_DECAY;

    @Value("${astra.retrieval.graph.min-score:0.25}")
    private double graphMinScoreThreshold = BASELINE_GRAPH_MIN_SCORE;

    @Value("${astra.retrieval.graph.max-tier:2}")
    private int graphMaxTier = BASELINE_GRAPH_MAX_TIER;

    @Value("${astra.retrieval.graph.max-fanout-per-node:16}")
    private int graphMaxFanoutPerNode = BASELINE_GRAPH_MAX_FANOUT_PER_NODE;

    @Value("${astra.retrieval.graph.max-visited-nodes:200}")
    private int graphMaxVisitedNodes = BASELINE_GRAPH_MAX_VISITED_NODES;

    @Value("${astra.retrieval.graph.max-candidates:20}")
    private int graphMaxCandidates = BASELINE_GRAPH_MAX_CANDIDATES;

    @Value("${astra.retrieval.max-candidate-depth:100}")
    private int maxCandidateDepth = BASELINE_MAX_CANDIDATE_DEPTH;

    @Value("${astra.retrieval.executor.core-pool-size:4}")
    private int executorCorePoolSize = 4;

    private final Map<QueryIntent, Double> denseIntentWeights = new EnumMap<>(QueryIntent.class);
    private final Map<QueryIntent, Double> sparseIntentWeights = new EnumMap<>(QueryIntent.class);
    private final Map<QueryIntent, Double> graphIntentWeights = new EnumMap<>(QueryIntent.class);
    private final java.util.Set<QueryIntent> explicitGraphIntentWeights = java.util.EnumSet.noneOf(QueryIntent.class);

    public RetrievalConfig() {
        denseIntentWeights.put(QueryIntent.SEARCH, 0.3);
        sparseIntentWeights.put(QueryIntent.SEARCH, 0.7);
        denseIntentWeights.put(QueryIntent.ARCHITECTURE, 0.6);
        sparseIntentWeights.put(QueryIntent.ARCHITECTURE, 0.4);
        denseIntentWeights.put(QueryIntent.WORKFLOW, 0.6);
        sparseIntentWeights.put(QueryIntent.WORKFLOW, 0.4);

        graphIntentWeights.put(QueryIntent.CLASS, BASELINE_GRAPH_WEIGHT_CLASS);
        graphIntentWeights.put(QueryIntent.METHOD, BASELINE_GRAPH_WEIGHT_METHOD);
        graphIntentWeights.put(QueryIntent.SEARCH, BASELINE_GRAPH_WEIGHT_SEARCH);
        graphIntentWeights.put(QueryIntent.PACKAGE, BASELINE_GRAPH_WEIGHT_PACKAGE);
        graphIntentWeights.put(QueryIntent.ARCHITECTURE, BASELINE_GRAPH_WEIGHT_ARCHITECTURE);
        graphIntentWeights.put(QueryIntent.DESIGN, BASELINE_GRAPH_WEIGHT_DESIGN);
        graphIntentWeights.put(QueryIntent.WORKFLOW, BASELINE_GRAPH_WEIGHT_WORKFLOW);
        graphIntentWeights.put(QueryIntent.RELATIONSHIP, BASELINE_GRAPH_WEIGHT_RELATIONSHIP);
        graphIntentWeights.put(QueryIntent.UNKNOWN, BASELINE_GRAPH_WEIGHT_UNKNOWN);
    }

    @Value("${astra.retrieval.rrf.weight.graph:#{null}}")
    void configureDefaultGraphWeight(Double weight) {
        if (weight != null) {
            setDefaultGraphWeight(weight);
        }
    }

    @Value("${astra.retrieval.rrf.weight.graph.class:#{null}}")
    void configureClassGraphWeight(Double weight) {
        if (weight != null) {
            setClassGraphWeight(weight);
        }
    }

    public void setClassGraphWeight(double weight) {
        graphIntentWeights.put(QueryIntent.CLASS, weight);
        explicitGraphIntentWeights.add(QueryIntent.CLASS);
    }

    @Value("${astra.retrieval.rrf.weight.graph.method:#{null}}")
    void configureMethodGraphWeight(Double weight) {
        if (weight != null) {
            setMethodGraphWeight(weight);
        }
    }

    public void setMethodGraphWeight(double weight) {
        graphIntentWeights.put(QueryIntent.METHOD, weight);
        explicitGraphIntentWeights.add(QueryIntent.METHOD);
    }

    @Value("${astra.retrieval.rrf.weight.graph.search:#{null}}")
    void configureSearchGraphWeight(Double weight) {
        if (weight != null) {
            setSearchGraphWeight(weight);
        }
    }

    public void setSearchGraphWeight(double weight) {
        graphIntentWeights.put(QueryIntent.SEARCH, weight);
        explicitGraphIntentWeights.add(QueryIntent.SEARCH);
    }

    @Value("${astra.retrieval.rrf.weight.graph.package:#{null}}")
    void configurePackageGraphWeight(Double weight) {
        if (weight != null) {
            setPackageGraphWeight(weight);
        }
    }

    public void setPackageGraphWeight(double weight) {
        graphIntentWeights.put(QueryIntent.PACKAGE, weight);
        explicitGraphIntentWeights.add(QueryIntent.PACKAGE);
    }

    @Value("${astra.retrieval.rrf.weight.graph.architecture:#{null}}")
    void configureArchitectureGraphWeight(Double weight) {
        if (weight != null) {
            setArchitectureGraphWeight(weight);
        }
    }

    public void setArchitectureGraphWeight(double weight) {
        graphIntentWeights.put(QueryIntent.ARCHITECTURE, weight);
        explicitGraphIntentWeights.add(QueryIntent.ARCHITECTURE);
    }

    @Value("${astra.retrieval.rrf.weight.graph.design:#{null}}")
    void configureDesignGraphWeight(Double weight) {
        if (weight != null) {
            setDesignGraphWeight(weight);
        }
    }

    public void setDesignGraphWeight(double weight) {
        graphIntentWeights.put(QueryIntent.DESIGN, weight);
        explicitGraphIntentWeights.add(QueryIntent.DESIGN);
    }

    @Value("${astra.retrieval.rrf.weight.graph.workflow:#{null}}")
    void configureWorkflowGraphWeight(Double weight) {
        if (weight != null) {
            setWorkflowGraphWeight(weight);
        }
    }

    public void setWorkflowGraphWeight(double weight) {
        graphIntentWeights.put(QueryIntent.WORKFLOW, weight);
        explicitGraphIntentWeights.add(QueryIntent.WORKFLOW);
    }

    @Value("${astra.retrieval.rrf.weight.graph.relationship:#{null}}")
    void configureRelationshipGraphWeight(Double weight) {
        if (weight != null) {
            setRelationshipGraphWeight(weight);
        }
    }

    public void setRelationshipGraphWeight(double weight) {
        graphIntentWeights.put(QueryIntent.RELATIONSHIP, weight);
        explicitGraphIntentWeights.add(QueryIntent.RELATIONSHIP);
    }

    @Value("${astra.retrieval.rrf.weight.graph.unknown:#{null}}")
    void configureUnknownGraphWeight(Double weight) {
        if (weight != null) {
            setUnknownGraphWeight(weight);
        }
    }

    public void setUnknownGraphWeight(double weight) {
        graphIntentWeights.put(QueryIntent.UNKNOWN, weight);
        explicitGraphIntentWeights.add(QueryIntent.UNKNOWN);
    }

    @PostConstruct
    public void validate() {
        if (strategy == null) {
            throw new IllegalArgumentException("astra.retrieval.strategy must not be null");
        }
        if (indexDir == null || indexDir.isBlank()) {
            throw new IllegalArgumentException("astra.retrieval.sparse.index-dir must not be blank");
        }
        if (Float.isNaN(k1) || k1 < 0.0f) {
            throw new IllegalArgumentException("astra.retrieval.sparse.k1 must be non-negative, got: " + k1);
        }
        if (Float.isNaN(b) || b < 0.0f || b > 1.0f) {
            throw new IllegalArgumentException("astra.retrieval.sparse.b must be between 0.0 and 1.0, got: " + b);
        }
        if (fuzzyMinTermLength < 1) {
            throw new IllegalArgumentException(
                    "astra.retrieval.sparse.fuzzy-min-term-length must be >= 1, got: " + fuzzyMinTermLength);
        }
        if (fuzzyMaxEdits < 0 || fuzzyMaxEdits > 2) {
            throw new IllegalArgumentException(
                    "astra.retrieval.sparse.fuzzy-max-edits must be between 0 and 2, got: " + fuzzyMaxEdits);
        }
        if (Float.isNaN(contentBoost) || contentBoost < 0.0f
                || Float.isNaN(elementNameBoost) || elementNameBoost < 0.0f
                || Float.isNaN(classNameBoost) || classNameBoost < 0.0f
                || Float.isNaN(filePathBoost) || filePathBoost < 0.0f
                || Float.isNaN(signatureBoost) || signatureBoost < 0.0f
                || Float.isNaN(packageNameBoost) || packageNameBoost < 0.0f) {
            throw new IllegalArgumentException("Field boosts must be non-negative");
        }
        if (rrfK < 1) {
            throw new IllegalArgumentException("astra.retrieval.rrf.k must be >= 1, got: " + rrfK);
        }
        if (maxCandidateDepth < 1) {
            throw new IllegalArgumentException("astra.retrieval.max-candidate-depth must be >= 1, got: " + maxCandidateDepth);
        }
        if (Double.isNaN(defaultDenseWeight) || defaultDenseWeight < 0.0) {
            throw new IllegalArgumentException("defaultDenseWeight must be non-negative, got: " + defaultDenseWeight);
        }
        if (Double.isNaN(defaultSparseWeight) || defaultSparseWeight < 0.0) {
            throw new IllegalArgumentException("defaultSparseWeight must be non-negative, got: " + defaultSparseWeight);
        }
        if (!Double.isFinite(defaultGraphWeight) || defaultGraphWeight < 0.0) {
            throw new IllegalArgumentException("defaultGraphWeight must be finite and non-negative, got: " + defaultGraphWeight);
        }
        for (Map.Entry<QueryIntent, Double> entry : graphIntentWeights.entrySet()) {
            QueryIntent intent = entry.getKey();
            Double w = entry.getValue();
            if (w == null || !Double.isFinite(w) || w < 0.0) {
                throw new IllegalArgumentException(
                        "astra.retrieval.rrf.weight.graph."
                                + (intent != null ? intent.name().toLowerCase(java.util.Locale.ROOT) : "null")
                                + " must be finite and non-negative, got: " + w);
            }
        }
        if (graphMaxHops < 1) {
            throw new IllegalArgumentException("astra.retrieval.graph.max-hops must be >= 1, got: " + graphMaxHops);
        }
        if (Double.isNaN(graphHopDecay) || graphHopDecay <= 0.0 || graphHopDecay >= 1.0) {
            throw new IllegalArgumentException("astra.retrieval.graph.hop-decay must be in (0.0, 1.0), got: " + graphHopDecay);
        }
        if (Double.isNaN(graphMinScoreThreshold) || graphMinScoreThreshold < 0.0) {
            throw new IllegalArgumentException("astra.retrieval.graph.min-score must be >= 0.0, got: " + graphMinScoreThreshold);
        }
        if (graphMaxTier < 1) {
            throw new IllegalArgumentException("astra.retrieval.graph.max-tier must be >= 1, got: " + graphMaxTier);
        }
        if (graphMaxFanoutPerNode < 1) {
            throw new IllegalArgumentException("astra.retrieval.graph.max-fanout-per-node must be >= 1, got: " + graphMaxFanoutPerNode);
        }
        if (graphMaxVisitedNodes < 1) {
            throw new IllegalArgumentException("astra.retrieval.graph.max-visited-nodes must be >= 1, got: " + graphMaxVisitedNodes);
        }
        if (graphMaxCandidates < 1) {
            throw new IllegalArgumentException("astra.retrieval.graph.max-candidates must be >= 1, got: " + graphMaxCandidates);
        }
        if (executorCorePoolSize < 1) {
            throw new IllegalArgumentException("astra.retrieval.executor.core-pool-size must be >= 1, got: " + executorCorePoolSize);
        }
        if (heuristicRankingMode == null) {
            throw new IllegalArgumentException("astra.retrieval.heuristic-ranking-mode must not be null");
        }
        if (!Double.isFinite(structuredReservedGraphShare)
                || structuredReservedGraphShare < 0.0 || structuredReservedGraphShare > 1.0) {
            throw new IllegalArgumentException(
                    "astra.retrieval.structured.reserved-graph-share must be in [0.0, 1.0], got: "
                            + structuredReservedGraphShare);
        }
        if (!Double.isFinite(structuredProtectedBaselineShare)
                || structuredProtectedBaselineShare < 0.0 || structuredProtectedBaselineShare > 1.0) {
            throw new IllegalArgumentException(
                    "astra.retrieval.structured.protected-baseline-share must be in [0.0, 1.0], got: "
                            + structuredProtectedBaselineShare);
        }
        if (structuredMaxGraphOnlySlots < 0) {
            throw new IllegalArgumentException(
                    "astra.retrieval.structured.max-graph-only-slots must be >= 0, got: "
                            + structuredMaxGraphOnlySlots);
        }
        if (structuredVerifiedTierCeiling < 1) {
            throw new IllegalArgumentException(
                    "astra.retrieval.structured.verified-tier-ceiling must be >= 1, got: "
                            + structuredVerifiedTierCeiling);
        }
    }

    public RetrievalStrategy getStrategy() {
        var evaluation = EvaluationScope.current();
        if (evaluation != null && evaluation.arm != null) return evaluation.arm.getStrategy();
        return strategy;
    }

    public void setStrategy(RetrievalStrategy strategy) {
        this.strategy = strategy;
    }

    public boolean isSparseEnabled() {
        return sparseEnabled;
    }

    public void setSparseEnabled(boolean sparseEnabled) {
        this.sparseEnabled = sparseEnabled;
    }

    public String getIndexDir() {
        return indexDir;
    }

    public void setIndexDir(String indexDir) {
        this.indexDir = indexDir;
    }

    public float getK1() {
        return k1;
    }

    public void setK1(float k1) {
        this.k1 = k1;
    }

    public float getB() {
        return b;
    }

    public void setB(float b) {
        this.b = b;
    }

    public int getFuzzyMinTermLength() {
        return fuzzyMinTermLength;
    }

    public void setFuzzyMinTermLength(int fuzzyMinTermLength) {
        this.fuzzyMinTermLength = fuzzyMinTermLength;
    }

    public int getFuzzyMaxEdits() {
        return fuzzyMaxEdits;
    }

    public void setFuzzyMaxEdits(int fuzzyMaxEdits) {
        this.fuzzyMaxEdits = fuzzyMaxEdits;
    }

    public float getContentBoost() {
        return contentBoost;
    }

    public void setContentBoost(float contentBoost) {
        this.contentBoost = contentBoost;
    }

    public float getElementNameBoost() {
        return elementNameBoost;
    }

    public void setElementNameBoost(float elementNameBoost) {
        this.elementNameBoost = elementNameBoost;
    }

    public float getClassNameBoost() {
        return classNameBoost;
    }

    public void setClassNameBoost(float classNameBoost) {
        this.classNameBoost = classNameBoost;
    }

    public float getFilePathBoost() {
        return filePathBoost;
    }

    public void setFilePathBoost(float filePathBoost) {
        this.filePathBoost = filePathBoost;
    }

    public float getSignatureBoost() {
        return signatureBoost;
    }

    public void setSignatureBoost(float signatureBoost) {
        this.signatureBoost = signatureBoost;
    }

    public float getPackageNameBoost() {
        return packageNameBoost;
    }

    public void setPackageNameBoost(float packageNameBoost) {
        this.packageNameBoost = packageNameBoost;
    }

    public int getMaxCandidateDepth() {
        var evaluation = EvaluationScope.current();
        if (evaluation != null && evaluation.options.candidateCap() > 0) return evaluation.options.candidateCap();
        return maxCandidateDepth;
    }

    public void setMaxCandidateDepth(int maxCandidateDepth) {
        this.maxCandidateDepth = maxCandidateDepth;
    }

    public int getRrfK() {
        return rrfK;
    }

    public void setRrfK(int rrfK) {
        this.rrfK = rrfK;
    }

    public double getDefaultDenseWeight() {
        return defaultDenseWeight;
    }

    public void setDefaultDenseWeight(double defaultDenseWeight) {
        this.defaultDenseWeight = defaultDenseWeight;
    }

    public double getDefaultSparseWeight() {
        return defaultSparseWeight;
    }

    public void setDefaultSparseWeight(double defaultSparseWeight) {
        this.defaultSparseWeight = defaultSparseWeight;
    }

    public int getExecutorCorePoolSize() {
        return executorCorePoolSize;
    }

    public void setExecutorCorePoolSize(int executorCorePoolSize) {
        this.executorCorePoolSize = executorCorePoolSize;
    }

    public double getDenseWeight(QueryIntent intent) {
        if (intent != null && denseIntentWeights.containsKey(intent)) {
            return denseIntentWeights.get(intent);
        }
        return defaultDenseWeight;
    }

    public double getSparseWeight(QueryIntent intent) {
        if (intent != null && sparseIntentWeights.containsKey(intent)) {
            return sparseIntentWeights.get(intent);
        }
        return defaultSparseWeight;
    }

    public void setDenseWeight(QueryIntent intent, double weight) {
        if (intent != null) {
            denseIntentWeights.put(intent, weight);
        }
    }

    public void setSparseWeight(QueryIntent intent, double weight) {
        if (intent != null) {
            sparseIntentWeights.put(intent, weight);
        }
    }

    public boolean isGraphEnabled() {
        var evaluation = EvaluationScope.current();
        if (evaluation != null && evaluation.arm != null) return evaluation.arm.isGraphEnabled();
        Boolean override = graphEnabledThreadOverride.get();
        return override != null ? override : graphEnabled;
    }

    public Boolean getGraphEnabledOverride() {
        var evaluation = EvaluationScope.current();
        if (evaluation != null && evaluation.arm != null) return evaluation.arm.isGraphEnabled();
        return graphEnabledThreadOverride.get();
    }

    /** Returns the raw thread-local graph override without reading an active {@link EvaluationScope} arm. */
    public Boolean getStoredGraphEnabledOverride() {
        return graphEnabledThreadOverride.get();
    }

    public void setGraphEnabledOverride(Boolean override) {
        if (override == null) {
            graphEnabledThreadOverride.remove();
        } else {
            graphEnabledThreadOverride.set(override);
        }
    }

    public void setGraphEnabled(boolean graphEnabled) {
        this.graphEnabled = graphEnabled;
    }

    public void clearGraphEnabledOverride() {
        graphEnabledThreadOverride.remove();
    }

    public boolean isCallSitesEnabled() {
        var evaluation = EvaluationScope.current();
        if (evaluation != null && evaluation.arm != null) return evaluation.arm.isCallSitesEnabled();
        Boolean override = callSitesEnabledThreadOverride.get();
        return override != null ? override : callSitesEnabled;
    }

    public Boolean getCallSitesEnabledOverride() {
        var evaluation = EvaluationScope.current();
        if (evaluation != null && evaluation.arm != null) return evaluation.arm.isCallSitesEnabled();
        return callSitesEnabledThreadOverride.get();
    }

    /** Returns the raw thread-local call-sites override without reading an active {@link EvaluationScope} arm. */
    public Boolean getStoredCallSitesEnabledOverride() {
        return callSitesEnabledThreadOverride.get();
    }

    public void setCallSitesEnabledOverride(Boolean override) {
        if (override == null) {
            callSitesEnabledThreadOverride.remove();
        } else {
            callSitesEnabledThreadOverride.set(override);
        }
    }

    public void clearCallSitesEnabledOverride() {
        callSitesEnabledThreadOverride.remove();
    }

    public void setCallSitesEnabled(boolean callSitesEnabled) {
        this.callSitesEnabled = callSitesEnabled;
    }

    public double getDefaultGraphWeight() {
        return defaultGraphWeight;
    }

    public void setDefaultGraphWeight(double defaultGraphWeight) {
        this.defaultGraphWeight = defaultGraphWeight;
        this.defaultGraphWeightExplicit = true;
    }

    public boolean isDefaultGraphWeightExplicit() {
        return defaultGraphWeightExplicit;
    }

    public enum GraphActivation { OFF, SELECTIVE, ON }

    public record GraphActivationDecision(GraphActivation activation, double weight) {}

    /**
     * Resolves effective graph activation ({@code OFF}, {@code SELECTIVE}, or {@code ON}) and
     * fusion weight primarily from {@code plan}, while strictly honoring explicit graph-disable,
     * strategy, global-weight, and per-intent weight overrides.
     *
     * <p>Rules in precedence order:
     * <ol>
     *   <li>{@code null} plan, disabled graph, or non-{@code HYBRID} strategy returns {@code OFF}.</li>
     *   <li>Explicit per-intent weight overrides always win ({@code > 0} -> {@code ON}, {@code 0} -> {@code OFF}).</li>
     *   <li>Explicit global weight override ({@code defaultGraphWeightExplicit}) wins next
     *       ({@code > 0} -> {@code ON}, {@code 0} -> {@code OFF}).</li>
     *   <li>Explicit localization plans ({@link com.shravan.astra.model.retrieval.StructuralQueryPlan#isExplicitLocalization()})
     *       suppress graph expansion ({@code OFF}) even when broad intent defaults are positive.</li>
     *   <li>Confident bound structural clauses promote to {@code ON} using structural policy defaults
     *       (or the configured positive weight) regardless of broad {@code CLASS}/{@code METHOD} intent.</li>
     *   <li>Unbound or unqualified structural clauses on zero-default intents ({@code CLASS},
     *       {@code METHOD}, {@code SEARCH}) and medium-confidence ambiguous structural clauses
     *       remain bounded at {@code SELECTIVE}; high-confidence structural clauses on
     *       positive-default intents keep their default weight.</li>
     *   <li>All remaining plans fall back to the intent's default weight.</li>
     * </ol>
     */
    public GraphActivationDecision resolveGraphActivation(
            com.shravan.astra.model.retrieval.StructuralQueryPlan plan, RetrievalStrategy strategy) {
        if (plan == null || !isGraphEnabled() || strategy != RetrievalStrategy.HYBRID) {
            return new GraphActivationDecision(GraphActivation.OFF, 0.0);
        }
        QueryIntent intent = plan.intent();
        if (intent != null && explicitGraphIntentWeights.contains(intent)) {
            double explicitWeight = graphIntentWeights.getOrDefault(intent, 0.0);
            return explicitWeight > 0.0
                    ? new GraphActivationDecision(GraphActivation.ON, explicitWeight)
                    : new GraphActivationDecision(GraphActivation.OFF, 0.0);
        }
        if (defaultGraphWeightExplicit) {
            return defaultGraphWeight > 0.0
                    ? new GraphActivationDecision(GraphActivation.ON, defaultGraphWeight)
                    : new GraphActivationDecision(GraphActivation.OFF, 0.0);
        }
        if (plan.isExplicitLocalization()) {
            return new GraphActivationDecision(GraphActivation.OFF, 0.0);
        }
        double weight = getGraphWeight(intent);
        if (plan.hasConfidentBoundStructuralClause()) {
            double promotedWeight = weight > 0.0
                    ? weight
                    : (plan.isWorkflowOnly()
                            ? BASELINE_GRAPH_WEIGHT_WORKFLOW
                            : BASELINE_GRAPH_WEIGHT_RELATIONSHIP);
            return new GraphActivationDecision(GraphActivation.ON, promotedWeight);
        }
        if (plan.hasAmbiguousOrUnboundStructuralClause()) {
            boolean hasMediumConfidenceAmbiguity = plan.clauses().stream()
                    .anyMatch(c -> c.relation() != com.shravan.astra.model.retrieval.StructuralQueryPlan.Relation.LOCALIZATION
                            && c.relation() != com.shravan.astra.model.retrieval.StructuralQueryPlan.Relation.UNCERTAIN
                            && c.confidence() >= 0.5 && c.confidence() < 0.8);
            if (!hasMediumConfidenceAmbiguity && weight > 0.0) {
                return new GraphActivationDecision(GraphActivation.ON, weight);
            }
            return new GraphActivationDecision(GraphActivation.SELECTIVE, SELECTIVE_CLASS_METHOD_GRAPH_WEIGHT);
        }
        if (weight > 0.0) {
            return new GraphActivationDecision(GraphActivation.ON, weight);
        }
        return new GraphActivationDecision(GraphActivation.OFF, 0.0);
    }

    public double getGraphWeight(QueryIntent intent) {
        if (intent != null && explicitGraphIntentWeights.contains(intent) && graphIntentWeights.containsKey(intent)) {
            return graphIntentWeights.get(intent);
        }
        if (defaultGraphWeightExplicit) {
            return defaultGraphWeight;
        }
        if (intent != null && graphIntentWeights.containsKey(intent)) {
            return graphIntentWeights.get(intent);
        }
        return defaultGraphWeight;
    }

    public void setGraphWeight(QueryIntent intent, double weight) {
        if (intent != null) {
            graphIntentWeights.put(intent, weight);
            explicitGraphIntentWeights.add(intent);
        }
    }

    public Map<QueryIntent, Double> getGraphIntentWeights() {
        return Map.copyOf(graphIntentWeights);
    }

    public void replaceGraphIntentWeights(Map<QueryIntent, Double> weights) {
        graphIntentWeights.clear();
        explicitGraphIntentWeights.clear();
        if (weights != null) {
            graphIntentWeights.putAll(weights);
        }
    }

    public record GraphWeightSnapshot(
            double defaultGraphWeight,
            boolean defaultGraphWeightExplicit,
            Map<QueryIntent, Double> graphIntentWeights,
            java.util.Set<QueryIntent> explicitGraphIntentWeights
    ) {}

    public GraphWeightSnapshot captureGraphWeightSnapshot() {
        return new GraphWeightSnapshot(
                defaultGraphWeight,
                defaultGraphWeightExplicit,
                Map.copyOf(graphIntentWeights),
                explicitGraphIntentWeights.isEmpty() ? java.util.Set.of() : java.util.EnumSet.copyOf(explicitGraphIntentWeights)
        );
    }

    public void restoreGraphWeightSnapshot(GraphWeightSnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        this.defaultGraphWeight = snapshot.defaultGraphWeight();
        this.defaultGraphWeightExplicit = snapshot.defaultGraphWeightExplicit();
        this.graphIntentWeights.clear();
        if (snapshot.graphIntentWeights() != null) {
            this.graphIntentWeights.putAll(snapshot.graphIntentWeights());
        }
        this.explicitGraphIntentWeights.clear();
        if (snapshot.explicitGraphIntentWeights() != null) {
            this.explicitGraphIntentWeights.addAll(snapshot.explicitGraphIntentWeights());
        }
    }

    public int getGraphMaxHops() {
        var evaluation = EvaluationScope.current();
        if (evaluation != null && evaluation.arm != null) return evaluation.arm.getGraphMaxHops();
        return graphMaxHops;
    }

    public void setGraphMaxHops(int graphMaxHops) {
        this.graphMaxHops = graphMaxHops;
    }

    public double getGraphHopDecay() {
        return graphHopDecay;
    }

    public void setGraphHopDecay(double graphHopDecay) {
        this.graphHopDecay = graphHopDecay;
    }

    public double getGraphMinScoreThreshold() {
        var evaluation = EvaluationScope.current();
        if (evaluation != null && evaluation.arm != null) return evaluation.threshold;
        return graphMinScoreThreshold;
    }

    public void setGraphMinScoreThreshold(double graphMinScoreThreshold) {
        this.graphMinScoreThreshold = graphMinScoreThreshold;
    }

    public int getGraphMaxTier() {
        var evaluation = EvaluationScope.current();
        if (evaluation != null && evaluation.arm != null) return evaluation.arm.getGraphMaxTier();
        return graphMaxTier;
    }

    public void setGraphMaxTier(int graphMaxTier) {
        this.graphMaxTier = graphMaxTier;
    }

    public int getGraphMaxFanoutPerNode() {
        return graphMaxFanoutPerNode;
    }

    public void setGraphMaxFanoutPerNode(int graphMaxFanoutPerNode) {
        this.graphMaxFanoutPerNode = graphMaxFanoutPerNode;
    }

    public int getGraphMaxVisitedNodes() {
        return graphMaxVisitedNodes;
    }

    public void setGraphMaxVisitedNodes(int graphMaxVisitedNodes) {
        this.graphMaxVisitedNodes = graphMaxVisitedNodes;
    }

    public int getGraphMaxCandidates() {
        return graphMaxCandidates;
    }

    public void setGraphMaxCandidates(int graphMaxCandidates) {
        this.graphMaxCandidates = graphMaxCandidates;
    }

    public HeuristicRankingMode getHeuristicRankingMode() {
        return resolveHeuristicRankingMode();
    }

    public HeuristicRankingMode resolveHeuristicRankingMode() {
        var evaluation = EvaluationScope.current();
        if (evaluation != null && evaluation.options.scoringMode() != null) return evaluation.options.scoringMode();
        HeuristicRankingMode override = heuristicRankingModeThreadOverride.get();
        if (override != null) {
            return override;
        }
        return heuristicRankingMode != null ? heuristicRankingMode : HeuristicRankingMode.LEGACY;
    }

    public void setHeuristicRankingMode(HeuristicRankingMode heuristicRankingMode) {
        this.heuristicRankingMode = heuristicRankingMode != null
                ? heuristicRankingMode
                : HeuristicRankingMode.LEGACY;
    }

    public HeuristicRankingMode getHeuristicRankingModeOverride() {
        return heuristicRankingModeThreadOverride.get();
    }

    public void setHeuristicRankingModeOverride(HeuristicRankingMode override) {
        if (override == null) {
            heuristicRankingModeThreadOverride.remove();
        } else {
            heuristicRankingModeThreadOverride.set(override);
        }
    }

    public void clearHeuristicRankingModeOverride() {
        heuristicRankingModeThreadOverride.remove();
    }

    public double getStructuredReservedGraphShare() {
        return structuredReservedGraphShare;
    }

    public void setStructuredReservedGraphShare(double structuredReservedGraphShare) {
        if (Double.isFinite(structuredReservedGraphShare)
                && structuredReservedGraphShare >= 0.0 && structuredReservedGraphShare <= 1.0) {
            this.structuredReservedGraphShare = structuredReservedGraphShare;
        }
    }

    public double getStructuredProtectedBaselineShare() {
        return structuredProtectedBaselineShare;
    }

    public void setStructuredProtectedBaselineShare(double structuredProtectedBaselineShare) {
        if (Double.isFinite(structuredProtectedBaselineShare)
                && structuredProtectedBaselineShare >= 0.0 && structuredProtectedBaselineShare <= 1.0) {
            this.structuredProtectedBaselineShare = structuredProtectedBaselineShare;
        }
    }

    public int getStructuredMaxGraphOnlySlots() {
        return structuredMaxGraphOnlySlots;
    }

    public void setStructuredMaxGraphOnlySlots(int structuredMaxGraphOnlySlots) {
        this.structuredMaxGraphOnlySlots = Math.max(0, structuredMaxGraphOnlySlots);
    }

    public int getStructuredVerifiedTierCeiling() {
        return structuredVerifiedTierCeiling;
    }

    public void setStructuredVerifiedTierCeiling(int structuredVerifiedTierCeiling) {
        this.structuredVerifiedTierCeiling = Math.max(1, structuredVerifiedTierCeiling);
    }

    /**
     * Request-scoped immutable snapshot of the effective retrieval & ranking policy.
     */
    public record EffectiveRetrievalPolicy(
            RetrievalStrategy strategy,
            HeuristicRankingMode heuristicRankingMode,
            GraphActivation graphActivation,
            double effectiveGraphWeight,
            boolean graphTraversalPermitted,
            boolean callSitesPermitted,
            boolean structuredAdjustmentsApplicable,
            int candidateInputCapacity,
            int requestedOutputDepth
    ) {
        public boolean usesStructuredCandidatePool() {
            return structuredAdjustmentsApplicable;
        }
    }

    public RetrievalStrategy resolveEffectiveStrategy(RetrievalStrategy explicit) {
        if (explicit != null) {
            return explicit;
        }
        RetrievalStrategy threadStrategy = effectiveStrategyThreadOverride.get();
        if (threadStrategy != null) {
            return threadStrategy;
        }
        return this.strategy != null ? this.strategy : RetrievalStrategy.HYBRID;
    }

    public RetrievalStrategy getEffectiveStrategyOverride() {
        return effectiveStrategyThreadOverride.get();
    }

    public void setEffectiveStrategyOverride(RetrievalStrategy override) {
        if (override == null) {
            effectiveStrategyThreadOverride.remove();
        } else {
            effectiveStrategyThreadOverride.set(override);
        }
    }

    public EffectiveRetrievalPolicy resolveEffectivePolicy(
            com.shravan.astra.model.retrieval.StructuralQueryPlan plan,
            RetrievalStrategy strategyOverride,
            int candidateInputCapacity,
            int requestedOutputDepth) {
        RetrievalStrategy effectiveStrategy = resolveEffectiveStrategy(strategyOverride);
        HeuristicRankingMode effectiveMode = resolveHeuristicRankingMode();
        GraphActivationDecision graphDecision = resolveGraphActivation(plan, effectiveStrategy);
        boolean graphTraversalPermitted = graphDecision.activation() != GraphActivation.OFF
                && graphDecision.weight() > 0.0;
        boolean explicitCallSitesOverride = Boolean.TRUE.equals(getCallSitesEnabledOverride());
        boolean callSitesPermitted = isCallSitesEnabled() && (isGraphEnabled() || explicitCallSitesOverride);
        boolean independentCallSiteOnlyOverride = !isGraphEnabled() && explicitCallSitesOverride && isCallSitesEnabled();
        boolean structuredAdjustmentsApplicable = effectiveMode == HeuristicRankingMode.STRUCTURED
                && ((effectiveStrategy == RetrievalStrategy.HYBRID && graphTraversalPermitted)
                        || independentCallSiteOnlyOverride);
        int effectiveInputCap = candidateInputCapacity > 0
                ? candidateInputCapacity
                : (requestedOutputDepth > 0 ? requestedOutputDepth : maxCandidateDepth);
        int effectiveOutputDepth = requestedOutputDepth > 0 ? requestedOutputDepth : effectiveInputCap;
        return new EffectiveRetrievalPolicy(
                effectiveStrategy,
                effectiveMode,
                graphDecision.activation(),
                graphDecision.weight(),
                graphTraversalPermitted,
                callSitesPermitted,
                structuredAdjustmentsApplicable,
                effectiveInputCap,
                effectiveOutputDepth
        );
    }

    public static EffectiveRetrievalPolicy resolveEffectivePolicy(
            RetrievalConfig config,
            com.shravan.astra.model.retrieval.StructuralQueryPlan plan,
            RetrievalStrategy strategyOverride,
            int candidateInputCapacity,
            int requestedOutputDepth) {
        if (config != null) {
            return config.resolveEffectivePolicy(plan, strategyOverride, candidateInputCapacity, requestedOutputDepth);
        }
        RetrievalStrategy effStrat = strategyOverride != null ? strategyOverride : RetrievalStrategy.HYBRID;
        int effCap = candidateInputCapacity > 0 ? candidateInputCapacity : Math.max(1, requestedOutputDepth);
        int effOut = requestedOutputDepth > 0 ? requestedOutputDepth : effCap;
        return new EffectiveRetrievalPolicy(
                effStrat, HeuristicRankingMode.LEGACY, GraphActivation.OFF, 0.0,
                false, false, false, effCap, effOut);
    }
}
