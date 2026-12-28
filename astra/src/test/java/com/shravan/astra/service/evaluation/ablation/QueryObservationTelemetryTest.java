package com.shravan.astra.service.evaluation.ablation;

import com.shravan.astra.model.benchmark.ExpectedQueryPlan;
import com.shravan.astra.service.evaluation.RetrievalEvaluator.EvidenceScore;
import com.shravan.astra.service.evaluation.ablation.QueryObservation.GraphExecutionPath;
import com.shravan.astra.service.evaluation.ablation.QueryObservation.GraphTraversalCounters;
import com.shravan.astra.service.evaluation.ablation.QueryObservation.HydrationMissCounters;
import com.shravan.astra.service.evaluation.ablation.QueryObservation.StageHistory;
import com.shravan.astra.service.evaluation.ablation.QueryObservation.StructuralAdmissionCounters;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link QueryObservation} decomposed stage losses, depth-cap detection,
 * safe defaults, and {@link EvaluationScope.GraphTraceCounters} execution-path precedence.
 */
class QueryObservationTelemetryTest {

    private static QueryObservation observation(int returnedDepth,
                                                Set<Integer> preH,
                                                Set<Integer> postH,
                                                Set<Integer> candAnswers,
                                                Set<Integer> rankedAnswers,
                                                Set<Integer> deliveredAnswers,
                                                int judgmentCount) {
        Map<Integer, StageHistory> history = new TreeMap<>();
        for (int i = 1; i <= judgmentCount; i++) {
            history.put(i, new StageHistory(candAnswers.contains(i), rankedAnswers.contains(i), deliveredAnswers.contains(i)));
        }
        EvidenceScore empty = new EvidenceScore(Set.of(), Set.of(), null, false, null, null);
        EvidenceScore cand = new EvidenceScore(candAnswers, candAnswers, null, false, null, null);
        EvidenceScore ranked = new EvidenceScore(rankedAnswers, rankedAnswers, null, false, null, null);
        EvidenceScore delivered = new EvidenceScore(deliveredAnswers, deliveredAnswers, null, false, null, null);
        ExpectedQueryPlan emptyPlan = new ExpectedQueryPlan(List.of(), List.of());
        return new QueryObservation(
                returnedDepth, 10, 10, candAnswers.size(), 50, 0, 0L,
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                null, emptyPlan, emptyPlan, true,
                preH, postH, null, null, null,
                Set.of(), empty, cand, ranked, delivered, history,
                Map.of(), 0L, 0L, 0L, 0, false,
                false, false, false,
                judgmentCount > returnedDepth,
                GraphExecutionPath.NONE,
                GraphTraversalCounters.ZERO,
                HydrationMissCounters.ZERO,
                StructuralAdmissionCounters.ZERO
        );
    }

    @Test
    void decomposedLossesHoldAcrossEmptyPartialAndGraphExclusiveCases() {
        QueryObservation empty = observation(5, Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), 0);
        assertEquals(Set.of(), empty.graphHydrationLoss());
        assertEquals(Set.of(), empty.graphAdmissionLoss());
        assertEquals(Set.of(), empty.graphRerankingLoss());
        assertEquals(Set.of(), empty.graphDeliveryLoss());
        assertFalse(empty.allEvidenceDepthCapped());
        assertEquals(GraphExecutionPath.NONE, empty.executionPath());
        assertEquals(GraphTraversalCounters.ZERO, empty.graphTraversalCounters());
        assertEquals(HydrationMissCounters.ZERO, empty.hydrationMissCounters());
        assertEquals(StructuralAdmissionCounters.ZERO, empty.structuralAdmissionCounters());

        // P = {1,2,3,4,5}, H = {1,2,3,4}, C = {1,2,3,6}, R = {1,2,6}, D = {1,6}
        //   P \ H = {5}, H \ C = {4}, (H ∩ C) \ R = {3}, (H ∩ R) \ D = {2}
        //   legacy: candidateToRankingLoss = C \ R = {3}, graphToRankingLoss = H \ R = {3, 4}
        QueryObservation partial = observation(
                4,
                Set.of(1, 2, 3, 4, 5),
                Set.of(1, 2, 3, 4),
                Set.of(1, 2, 3, 6),
                Set.of(1, 2, 6),
                Set.of(1, 6),
                5);
        assertEquals(Set.of(5), partial.graphHydrationLoss());
        assertEquals(Set.of(4), partial.graphAdmissionLoss());
        assertEquals(Set.of(3), partial.graphRerankingLoss());
        assertEquals(Set.of(2), partial.graphDeliveryLoss());
        assertEquals(Set.of(3), partial.candidateToRankingLoss());
        assertEquals(Set.of(3, 4), partial.graphToRankingLoss());
        assertTrue(partial.allEvidenceDepthCapped());

        // Graph-exclusive answer 7 survives all stages; answer 8 dropped at delivery only.
        QueryObservation graphExclusive = observation(
                2,
                Set.of(7, 8),
                Set.of(7, 8),
                Set.of(7, 8),
                Set.of(7, 8),
                Set.of(7),
                2);
        assertEquals(Set.of(), graphExclusive.graphHydrationLoss());
        assertEquals(Set.of(), graphExclusive.graphAdmissionLoss());
        assertEquals(Set.of(), graphExclusive.graphRerankingLoss());
        assertEquals(Set.of(8), graphExclusive.graphDeliveryLoss());
        assertFalse(graphExclusive.allEvidenceDepthCapped());
    }

    @Test
    void executionPathPrecedencePrefersMostDegradedPath() {
        var counters = new EvaluationScope.GraphTraceCounters();
        assertEquals(GraphExecutionPath.NONE, counters.executionPath());
        counters.recordExecutionPath(GraphExecutionPath.TRAVERSAL_CACHE);
        assertEquals(GraphExecutionPath.TRAVERSAL_CACHE, counters.executionPath());
        counters.recordExecutionPath(GraphExecutionPath.SNAPSHOT);
        assertEquals(GraphExecutionPath.SNAPSHOT, counters.executionPath());
        counters.recordExecutionPath(GraphExecutionPath.TRAVERSAL_CACHE);
        assertEquals(GraphExecutionPath.SNAPSHOT, counters.executionPath());
        counters.recordExecutionPath(GraphExecutionPath.SQL_FALLBACK);
        assertEquals(GraphExecutionPath.SQL_FALLBACK, counters.executionPath());
        counters.recordExecutionPath(GraphExecutionPath.SNAPSHOT);
        assertEquals(GraphExecutionPath.SQL_FALLBACK, counters.executionPath());
    }
}
