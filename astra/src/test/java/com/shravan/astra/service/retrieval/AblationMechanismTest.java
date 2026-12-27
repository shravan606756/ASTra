package com.shravan.astra.service.retrieval;

import com.shravan.astra.service.architecture.ArchitectureContextBuilder;

import com.shravan.astra.graph.*;
import com.shravan.astra.model.architecture.ArchitectureContext;
import com.shravan.astra.model.retrieval.QualifiedTarget;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.retrieval.RetrievalStrategy;
import com.shravan.astra.model.retrieval.StructuralQueryPlan;
import com.shravan.astra.service.evaluation.ablation.*;
import com.shravan.astra.config.IntentRetrievalConfig;
import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.sparse.store.CallSiteIndexStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.junit.jupiter.api.Test;

import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AblationMechanismTest {
    private static EvaluationScope scope(AblationArm arm) {
        var scope = new EvaluationScope(new AblationRunOptions(1, 83, 50, false, false, null), 10, 5000, 0);
        scope.select(arm, 0.2);
        return scope;
    }

    private double firstWeight() {
        var target = new QualifiedTarget("p.X", "work", null, null);
        var plan = new StructuralQueryPlan("X.work", QueryIntent.METHOD, List.of(target), List.of());
        return RetrievalStrategySelector.buildWeightedSeedFrontier(plan, List.of(), List.of(), List.of(), false)
                .seeds().getFirst().weight();
    }

    @Test void seedIdentityRetainedWhilePriorIsFlattened() {
        double normal = firstWeight();
        assertTrue(normal < 1.0);
        try (var scope = scope(AblationArm.UNWEIGHTED_SEEDS)) {
            assertEquals(1.0, firstWeight());
            scope.select(AblationArm.A9, 0.3);
            assertEquals(normal, firstWeight());
        }
    }

    @Test void disablingFocusedArchitectureOnlyUsesTheRepositoryOverview() {
        var selector = mock(RetrievalStrategySelector.class, CALLS_REAL_METHODS);
        var builder = mock(ArchitectureContextBuilder.class);
        org.springframework.test.util.ReflectionTestUtils.setField(selector, "architectureContextBuilder", builder);
        when(builder.buildContext("repo")).thenReturn(new ArchitectureContext("repo"));
        var plan = new StructuralQueryPlan("where is the HTTP layer", QueryIntent.ARCHITECTURE, List.of(), List.of());
        try (var scope = scope(AblationArm.NO_FOCUSED_ARCHITECTURE)) {
            var outcome = selector.retrieveWithOutcome(plan, "repo", RetrievalStrategy.DENSE, 10);
            assertNotNull(outcome);
            verify(builder).buildContext("repo");
            verify(selector, never()).performVectorSearch(anyString(), anyInt(), anyString());
        }
    }

    @Test void isolatedPlanAndRerankingControlsReachTheirScorers() {
        var selector = mock(RetrievalStrategySelector.class, CALLS_REAL_METHODS);
        String question = "Who calls Parser.parse()?";
        var normal = selector.preparePlan(question, QueryIntent.RELATIONSHIP, "repo");
        assertFalse(normal.clauses().isEmpty());
        try (var scope = scope(AblationArm.NO_QUERY_PLAN)) {
            assertTrue(selector.preparePlan(question, QueryIntent.RELATIONSHIP, "repo").clauses().isEmpty());
        }
        assertEquals(normal, selector.preparePlan(question, QueryIntent.RELATIONSHIP, "repo"));
        var config = new IntentRetrievalConfig();
        config.setWStructuralPath(0.2);
        var reranker = new RetrievalReranker(config);
        var assessment = new StructuralEvidenceAssessment(0.8, 0.7, 0.4, 0.2, Set.of(), Set.of());
        double original = reranker.structuredScore(0.1, assessment, 0.0);
        try (var scope = scope(AblationArm.NO_CONFIDENCE_RERANK)) {
            assertEquals(original - 0.14, reranker.structuredScore(0.1, assessment, 0.0), 1e-9);
        }
        assertEquals(original, reranker.structuredScore(0.1, assessment, 0.0));
    }

    @Test void asyncStrategyExecutionRestoresStoredOverridesWithoutLeakingArmFlags() throws Exception {
        var rc = new RetrievalConfig();
        rc.setGraphEnabled(true);
        rc.setCallSitesEnabled(false);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var selector = new RetrievalStrategySelector(
                    mock(VectorStore.class),
                    mock(JdbcTemplate.class),
                    new SymbolExtractor(),
                    new IntentRetrievalConfig(),
                    mock(ArchitectureContextBuilder.class),
                    new ObjectMapper(),
                    executor,
                    null,
                    null,
                    rc,
                    null,
                    null,
                    mock(CallSiteIndexStore.class),
                    null,
                    null
            );

            try (var scope = scope(AblationArm.A6)) {
                var docs = selector.fetchCandidatesAsync(
                        "Who calls Parser.parse()?", 5, "repo", RetrievalStrategy.HYBRID, QueryIntent.RELATIONSHIP).join();
                assertNotNull(docs);
                assertNull(rc.getStoredGraphEnabledOverride(), "A6 graph=false must not leak into caller ThreadLocal");
                assertNull(rc.getStoredCallSitesEnabledOverride(), "A6 callSites=true must not leak into caller ThreadLocal");
            }

            assertNull(rc.getStoredGraphEnabledOverride());
            assertNull(rc.getStoredCallSitesEnabledOverride());
            assertNull(rc.getGraphEnabledOverride());
            assertNull(rc.getCallSitesEnabledOverride());

            Boolean workerGraph = java.util.concurrent.CompletableFuture.supplyAsync(
                    rc::getStoredGraphEnabledOverride, executor).join();
            Boolean workerCallSites = java.util.concurrent.CompletableFuture.supplyAsync(
                    rc::getStoredCallSitesEnabledOverride, executor).join();
            assertNull(workerGraph, "Executor worker thread must not retain arm graph override");
            assertNull(workerCallSites, "Executor worker thread must not retain arm callSites override");
        } finally {
            executor.shutdownNow();
        }
    }
}
