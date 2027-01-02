package com.shravan.astra.config;

import com.shravan.astra.model.retrieval.RetrievalStrategy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RetrievalConfigTest {

    @Test
    @DisplayName("Default configuration satisfies validation and matches specified defaults")
    void testDefaults() {
        RetrievalConfig config = new RetrievalConfig();
        assertDoesNotThrow(config::validate);

        assertEquals(RetrievalStrategy.HYBRID, config.getStrategy());
        assertTrue(config.isSparseEnabled());
        assertEquals("data/sparse-index", config.getIndexDir());
        assertEquals(1.2f, config.getK1(), 0.001f);
        assertEquals(0.75f, config.getB(), 0.001f);
        assertEquals(4, config.getFuzzyMinTermLength());
        assertEquals(1, config.getFuzzyMaxEdits());
        assertEquals(1.0f, config.getContentBoost(), 0.001f);
        assertEquals(4.0f, config.getElementNameBoost(), 0.001f);
        assertEquals(2.0f, config.getClassNameBoost(), 0.001f);
        assertEquals(1.5f, config.getFilePathBoost(), 0.001f);
        assertEquals(1.5f, config.getSignatureBoost(), 0.001f);
        assertEquals(1.0f, config.getPackageNameBoost(), 0.001f);
        assertEquals(60, config.getRrfK());
        assertEquals(0.5, config.getDefaultDenseWeight(), 0.001);
        assertEquals(0.5, config.getDefaultSparseWeight(), 0.001);
        assertEquals(100, config.getMaxCandidateDepth());
        assertEquals(4, config.getExecutorCorePoolSize());

        // Check baseline constants
        assertEquals(60, RetrievalConfig.BASELINE_RRF_K);
        assertEquals(0.5, RetrievalConfig.BASELINE_DENSE_WEIGHT, 0.001);
        assertEquals(0.5, RetrievalConfig.BASELINE_SPARSE_WEIGHT, 0.001);
        assertEquals(0.32, RetrievalConfig.BASELINE_GRAPH_WEIGHT_RELATIONSHIP, 0.001);
        assertEquals(16, RetrievalConfig.BASELINE_GRAPH_MAX_FANOUT_PER_NODE);
        assertEquals(16, config.getGraphMaxFanoutPerNode());
        assertEquals(100, RetrievalConfig.BASELINE_MAX_CANDIDATE_DEPTH);
        assertEquals(1.0f, RetrievalConfig.BASELINE_PACKAGE_NAME_BOOST, 0.001f);
    }

    @Test
    @DisplayName("Validation rejects null strategy")
    void testValidationNullStrategy() {
        RetrievalConfig config = new RetrievalConfig();
        config.setStrategy(null);
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, config::validate);
        assertTrue(ex.getMessage().contains("strategy"));
    }

    @Test
    @DisplayName("Validation rejects blank indexDir")
    void testValidationBlankIndexDir() {
        RetrievalConfig config = new RetrievalConfig();
        config.setIndexDir("   ");
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, config::validate);
        assertTrue(ex.getMessage().contains("index-dir"));
    }

    @Test
    @DisplayName("Validation rejects negative k1")
    void testValidationNegativeK1() {
        RetrievalConfig config = new RetrievalConfig();
        config.setK1(-0.1f);
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, config::validate);
        assertTrue(ex.getMessage().contains("k1"));
    }

    @Test
    @DisplayName("Validation rejects out of range b")
    void testValidationOutOfRangeB() {
        RetrievalConfig config = new RetrievalConfig();
        config.setB(-0.01f);
        assertThrows(IllegalArgumentException.class, config::validate);

        config.setB(1.01f);
        assertThrows(IllegalArgumentException.class, config::validate);

        config.setB(0.0f);
        assertDoesNotThrow(config::validate);

        config.setB(1.0f);
        assertDoesNotThrow(config::validate);
    }

    @Test
    @DisplayName("Validation rejects invalid fuzzy parameters")
    void testValidationFuzzyParameters() {
        RetrievalConfig config = new RetrievalConfig();
        config.setFuzzyMinTermLength(0);
        assertThrows(IllegalArgumentException.class, config::validate);

        config.setFuzzyMinTermLength(3);
        config.setFuzzyMaxEdits(-1);
        assertThrows(IllegalArgumentException.class, config::validate);

        config.setFuzzyMaxEdits(3);
        assertThrows(IllegalArgumentException.class, config::validate);

        config.setFuzzyMaxEdits(2);
        assertDoesNotThrow(config::validate);
    }

    @Test
    @DisplayName("Validation rejects negative boost values")
    void testValidationNegativeBoost() {
        RetrievalConfig config = new RetrievalConfig();
        config.setContentBoost(-0.5f);
        assertThrows(IllegalArgumentException.class, config::validate);

        config = new RetrievalConfig();
        config.setPackageNameBoost(-0.1f);
        assertThrows(IllegalArgumentException.class, config::validate);
    }

    @Test
    @DisplayName("Validation rejects invalid RRF and executor parameters")
    void testValidationRrfAndExecutorParameters() {
        RetrievalConfig config = new RetrievalConfig();
        config.setRrfK(0);
        assertThrows(IllegalArgumentException.class, config::validate);

        config = new RetrievalConfig();
        config.setMaxCandidateDepth(0);
        assertThrows(IllegalArgumentException.class, config::validate);

        config = new RetrievalConfig();
        config.setDefaultDenseWeight(-0.1);
        assertThrows(IllegalArgumentException.class, config::validate);

        config = new RetrievalConfig();
        config.setDefaultSparseWeight(-0.1);
        assertThrows(IllegalArgumentException.class, config::validate);

        config = new RetrievalConfig();
        config.setExecutorCorePoolSize(0);
        assertThrows(IllegalArgumentException.class, config::validate);
    }

    @Test
    @DisplayName("Calibrated per-intent graph weights disable single-entity lookups and validate bounds")
    void testIntentGraphWeightDefaultsAndValidation() {
        RetrievalConfig config = new RetrievalConfig();
        assertDoesNotThrow(config::validate);

        // Single-entity intents disable graph expansion by default
        assertEquals(0.0, config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.CLASS), 1e-9);
        assertEquals(0.0, config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.METHOD), 1e-9);
        assertEquals(0.0, config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.SEARCH), 1e-9);

        // Multi-hop / structural intents retain calibrated positive weights;
        // WORKFLOW graph weight stays strictly below sparseWeight (0.40) so peripheral graph hubs do not outvote sparse matches
        assertEquals(0.30, config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.WORKFLOW), 1e-9);
        assertTrue(config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.WORKFLOW)
                < config.getSparseWeight(com.shravan.astra.model.retrieval.QueryIntent.WORKFLOW));
        assertEquals(0.32, config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.RELATIONSHIP), 1e-9);
        assertTrue(config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.RELATIONSHIP)
                < config.getDenseWeight(com.shravan.astra.model.retrieval.QueryIntent.RELATIONSHIP)
                + config.getSparseWeight(com.shravan.astra.model.retrieval.QueryIntent.RELATIONSHIP));
        assertTrue(config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.DESIGN) > 0.0);
        assertTrue(config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.ARCHITECTURE) > 0.0);

        // Setter override + snapshot restoration work cleanly
        config.setMethodGraphWeight(0.35);
        assertEquals(0.35, config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.METHOD), 1e-9);
        assertDoesNotThrow(config::validate);

        // Invalid per-intent graph weights (negative, NaN, Infinity) must fail validate()
        config.setGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.CLASS, -0.05);
        IllegalArgumentException negEx = assertThrows(IllegalArgumentException.class, config::validate);
        assertTrue(negEx.getMessage().contains("class"));

        config = new RetrievalConfig();
        config.setGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.WORKFLOW, Double.NaN);
        assertThrows(IllegalArgumentException.class, config::validate);

        config = new RetrievalConfig();
        config.setGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.RELATIONSHIP, Double.POSITIVE_INFINITY);
        assertThrows(IllegalArgumentException.class, config::validate);

        config = new RetrievalConfig();
        config.setDefaultGraphWeight(Double.POSITIVE_INFINITY);
        assertThrows(IllegalArgumentException.class, config::validate);
    }

    @Test
    @DisplayName("Thread-local call-sites override takes precedence without leaking across clear or threads")
    void testCallSitesThreadLocalOverride() throws Exception {
        RetrievalConfig config = new RetrievalConfig();
        assertTrue(config.isCallSitesEnabled());
        assertNull(config.getCallSitesEnabledOverride());

        config.setCallSitesEnabledOverride(Boolean.FALSE);
        assertFalse(config.isCallSitesEnabled());
        assertEquals(Boolean.FALSE, config.getCallSitesEnabledOverride());

        // Must not affect another thread
        java.util.concurrent.atomic.AtomicBoolean otherThreadValue = new java.util.concurrent.atomic.AtomicBoolean(false);
        Thread other = new Thread(() -> otherThreadValue.set(config.isCallSitesEnabled()));
        other.start();
        other.join();
        assertTrue(otherThreadValue.get());

        config.clearCallSitesEnabledOverride();
        assertNull(config.getCallSitesEnabledOverride());
        assertTrue(config.isCallSitesEnabled());

        // Underlying boolean false can also be overridden true on thread and restored
        config.setCallSitesEnabled(false);
        assertFalse(config.isCallSitesEnabled());
        config.setCallSitesEnabledOverride(Boolean.TRUE);
        assertTrue(config.isCallSitesEnabled());
        config.setCallSitesEnabledOverride(null);
        assertFalse(config.isCallSitesEnabled());
    }

    @Test
    @DisplayName("Global astra.retrieval.rrf.weight.graph (defaultGraphWeight) acts as effective fallback when unset per-intent, while per-intent overrides take precedence and snapshots restore state")
    void testGlobalGraphWeightFallbackOverrideAndSnapshot() {
        RetrievalConfig config = new RetrievalConfig();
        // Default constructor leaves defaultGraphWeight non-explicit -> per-intent calibrated defaults active
        assertEquals(0.0, config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.METHOD), 1e-9);
        assertEquals(0.30, config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.WORKFLOW), 1e-9);

        // Setting explicit global graph weight applies to intents without explicit per-intent overrides
        config.setDefaultGraphWeight(0.22);
        assertEquals(0.22, config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.METHOD), 1e-9);
        assertEquals(0.22, config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.WORKFLOW), 1e-9);
        assertEquals(0.22, config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.RELATIONSHIP), 1e-9);

        // Explicit per-intent override takes precedence over global defaultGraphWeight
        config.setWorkflowGraphWeight(0.35);
        assertEquals(0.35, config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.WORKFLOW), 1e-9);
        assertEquals(0.22, config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.METHOD), 1e-9);

        // Snapshot capture & restore preserves explicit flags
        RetrievalConfig.GraphWeightSnapshot snapshot = config.captureGraphWeightSnapshot();
        config.setDefaultGraphWeight(0.0);
        config.setWorkflowGraphWeight(0.0);
        assertEquals(0.0, config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.METHOD), 1e-9);
        assertEquals(0.0, config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.WORKFLOW), 1e-9);

        config.restoreGraphWeightSnapshot(snapshot);
        assertEquals(0.22, config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.METHOD), 1e-9);
        assertEquals(0.35, config.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.WORKFLOW), 1e-9);

        // Null @Value configuration does not mark global or per-intent weights explicit
        RetrievalConfig fresh = new RetrievalConfig();
        fresh.configureDefaultGraphWeight(null);
        fresh.configureWorkflowGraphWeight(null);
        assertEquals(0.0, fresh.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.METHOD), 1e-9);
        assertEquals(0.30, fresh.getGraphWeight(com.shravan.astra.model.retrieval.QueryIntent.WORKFLOW), 1e-9);
    }

    @Test
    @DisplayName("Resolves OFF / SELECTIVE / ON graph activation from structural plan while honoring explicit overrides")
    void testResolveGraphActivationPrecedence() {
        var callerMethodPlan = com.shravan.astra.service.retrieval.StructuralQueryPlanner.plan(
                "Who calls Foo.bar()?", com.shravan.astra.model.retrieval.QueryIntent.METHOD);
        var callerUnboundPlan = com.shravan.astra.service.retrieval.StructuralQueryPlanner.plan(
                "Which classes call something?", com.shravan.astra.model.retrieval.QueryIntent.CLASS);
        var ambiguousPlan = new com.shravan.astra.model.retrieval.StructuralQueryPlan(
                "possible callers",
                com.shravan.astra.model.retrieval.QueryIntent.CLASS,
                java.util.List.of(),
                java.util.List.of(new com.shravan.astra.model.retrieval.StructuralQueryPlan.RelationshipClause(
                        java.util.List.of(),
                        com.shravan.astra.model.retrieval.StructuralQueryPlan.Relation.CALLERS,
                        com.shravan.astra.model.retrieval.StructuralQueryPlan.Direction.INCOMING,
                        java.util.Set.of(com.shravan.astra.model.retrieval.QualifiedTarget.EntityKind.METHOD),
                        0.6,
                        "ambiguous")));
        var localizationClassPlan = com.shravan.astra.service.retrieval.StructuralQueryPlanner.plan(
                "Where is Foo located?", com.shravan.astra.model.retrieval.QueryIntent.CLASS);
        var localizationDesignPlan = com.shravan.astra.service.retrieval.StructuralQueryPlanner.plan(
                "Where is InvoiceFactory defined?", com.shravan.astra.model.retrieval.QueryIntent.DESIGN);
        var callerSearchPlan = com.shravan.astra.service.retrieval.StructuralQueryPlanner.plan(
                "find references to Foo", com.shravan.astra.model.retrieval.QueryIntent.SEARCH);
        var workflowPlan = com.shravan.astra.service.retrieval.StructuralQueryPlanner.plan(
                "Trace workflow of Foo", com.shravan.astra.model.retrieval.QueryIntent.WORKFLOW);

        // 1. Confident bound structural clause promotes CLASS/METHOD to ON with relationship weight
        RetrievalConfig cfg = new RetrievalConfig();
        var promoted = cfg.resolveGraphActivation(callerMethodPlan, RetrievalStrategy.HYBRID);
        assertEquals(RetrievalConfig.GraphActivation.ON, promoted.activation());
        assertEquals(RetrievalConfig.BASELINE_GRAPH_WEIGHT_RELATIONSHIP, promoted.weight(), 1e-9);

        // 1b. Unbound or ambiguous structural wording stays bounded at SELECTIVE
        var unbound = cfg.resolveGraphActivation(callerUnboundPlan, RetrievalStrategy.HYBRID);
        assertEquals(RetrievalConfig.GraphActivation.SELECTIVE, unbound.activation());
        assertEquals(RetrievalConfig.SELECTIVE_CLASS_METHOD_GRAPH_WEIGHT, unbound.weight(), 1e-9);
        var ambiguous = cfg.resolveGraphActivation(ambiguousPlan, RetrievalStrategy.HYBRID);
        assertEquals(RetrievalConfig.GraphActivation.SELECTIVE, ambiguous.activation());
        assertEquals(RetrievalConfig.SELECTIVE_CLASS_METHOD_GRAPH_WEIGHT, ambiguous.weight(), 1e-9);

        // 2. Explicit localization suppresses graph expansion even for DESIGN with positive default weight
        assertEquals(RetrievalConfig.GraphActivation.OFF,
                cfg.resolveGraphActivation(localizationClassPlan, RetrievalStrategy.HYBRID).activation());
        assertEquals(RetrievalConfig.GraphActivation.OFF,
                cfg.resolveGraphActivation(localizationDesignPlan, RetrievalStrategy.HYBRID).activation());
        assertEquals(RetrievalConfig.GraphActivation.OFF,
                cfg.resolveGraphActivation(callerSearchPlan, RetrievalStrategy.HYBRID).activation());

        // 3. Positive effective weight -> ON
        var on = cfg.resolveGraphActivation(workflowPlan, RetrievalStrategy.HYBRID);
        assertEquals(RetrievalConfig.GraphActivation.ON, on.activation());
        assertEquals(0.30, on.weight(), 1e-9);

        // 4. Explicit per-intent zero NEVER triggers SELECTIVE or promotion
        cfg.setMethodGraphWeight(0.0);
        assertEquals(RetrievalConfig.GraphActivation.OFF,
                cfg.resolveGraphActivation(callerMethodPlan, RetrievalStrategy.HYBRID).activation());

        // 5. Explicit global zero suppresses default intents AND selective/promoted expansion, but explicit intent > 0 wins
        RetrievalConfig globalZero = new RetrievalConfig();
        globalZero.setDefaultGraphWeight(0.0);
        assertEquals(RetrievalConfig.GraphActivation.OFF,
                globalZero.resolveGraphActivation(callerMethodPlan, RetrievalStrategy.HYBRID).activation());
        assertEquals(RetrievalConfig.GraphActivation.OFF,
                globalZero.resolveGraphActivation(workflowPlan, RetrievalStrategy.HYBRID).activation());
        globalZero.setMethodGraphWeight(0.25);
        var intentWins = globalZero.resolveGraphActivation(callerMethodPlan, RetrievalStrategy.HYBRID);
        assertEquals(RetrievalConfig.GraphActivation.ON, intentWins.activation());
        assertEquals(0.25, intentWins.weight(), 1e-9);

        // 6. Strategy ineligible or graph disabled -> OFF even with positive weight
        assertEquals(RetrievalConfig.GraphActivation.OFF,
                cfg.resolveGraphActivation(workflowPlan, RetrievalStrategy.DENSE).activation());
        assertEquals(RetrievalConfig.GraphActivation.OFF,
                cfg.resolveGraphActivation(workflowPlan, RetrievalStrategy.SPARSE).activation());
        cfg.setGraphEnabled(false);
        assertEquals(RetrievalConfig.GraphActivation.OFF,
                cfg.resolveGraphActivation(workflowPlan, RetrievalStrategy.HYBRID).activation());

        // 7. Exhaustive check across every QueryIntent value for confident bound callers plan
        RetrievalConfig defaults = new RetrievalConfig();
        for (com.shravan.astra.model.retrieval.QueryIntent qIntent :
                com.shravan.astra.model.retrieval.QueryIntent.values()) {
            var callersPlan = com.shravan.astra.service.retrieval.StructuralQueryPlanner.plan(
                    "Who calls Foo.bar()?", qIntent);
            var decision = defaults.resolveGraphActivation(callersPlan, RetrievalStrategy.HYBRID);
            assertEquals(RetrievalConfig.GraphActivation.ON, decision.activation(),
                    qIntent + " with confident bound structural clause should promote to ON");
            assertTrue(decision.weight() > 0.0);
        }
        // Explicit per-intent 0.0 disables CLASS, METHOD, SEARCH, and normally-ON intents alike
        defaults.setClassGraphWeight(0.0);
        defaults.setMethodGraphWeight(0.0);
        defaults.setSearchGraphWeight(0.0);
        defaults.setPackageGraphWeight(0.0);
        defaults.setArchitectureGraphWeight(0.0);
        defaults.setDesignGraphWeight(0.0);
        defaults.setWorkflowGraphWeight(0.0);
        defaults.setRelationshipGraphWeight(0.0);
        defaults.setUnknownGraphWeight(0.0);
        for (com.shravan.astra.model.retrieval.QueryIntent qIntent :
                com.shravan.astra.model.retrieval.QueryIntent.values()) {
            var callersPlan = com.shravan.astra.service.retrieval.StructuralQueryPlanner.plan(
                    "Who calls Foo.bar()?", qIntent);
            assertEquals(RetrievalConfig.GraphActivation.OFF,
                    defaults.resolveGraphActivation(callersPlan, RetrievalStrategy.HYBRID).activation(),
                    "Explicit 0.0 on " + qIntent + " must force OFF");
        }
    }

    @Test
    @DisplayName("Defaults heuristicRankingMode to LEGACY, scopes ThreadLocal override, and validates structured bounds")
    void testHeuristicRankingModeAndStructuredValidation() {
        RetrievalConfig cfg = new RetrievalConfig();
        assertEquals(RetrievalConfig.HeuristicRankingMode.LEGACY, cfg.resolveHeuristicRankingMode());

        cfg.setHeuristicRankingModeOverride(RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        assertEquals(RetrievalConfig.HeuristicRankingMode.STRUCTURED, cfg.resolveHeuristicRankingMode());
        cfg.clearHeuristicRankingModeOverride();
        assertEquals(RetrievalConfig.HeuristicRankingMode.LEGACY, cfg.resolveHeuristicRankingMode());

        cfg.validate();

        IntentRetrievalConfig intentCfg = new IntentRetrievalConfig();
        intentCfg.validateStructuralWeights();
        intentCfg.setWStructuralRelation(-0.5); // setter ignores invalid negative input
        assertEquals(IntentRetrievalConfig.BASELINE_W_STRUCTURAL_RELATION, intentCfg.getWStructuralRelation(), 1e-9);
    }
}
