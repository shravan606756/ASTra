package com.shravan.jcode_intelligence.service;

import com.shravan.jcode_intelligence.graph.*;
import com.shravan.jcode_intelligence.model.*;
import com.shravan.jcode_intelligence.service.evaluation.ablation.*;
import com.shravan.jcode_intelligence.config.IntentRetrievalConfig;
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
}
