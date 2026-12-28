package com.shravan.astra.service.evaluation.ablation;

import com.shravan.astra.llm.PromptContextResult;
import com.shravan.astra.model.benchmark.BenchmarkQueryDefinition;
import com.shravan.astra.model.benchmark.EvidenceRole;
import com.shravan.astra.model.benchmark.ExpectedQueryPlan;
import com.shravan.astra.model.benchmark.RelevantChunkDefinition;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.retrieval.RetrievalStrategy;
import com.shravan.astra.service.RetrievalService.RetrievalDiagnostics;
import com.shravan.astra.service.evaluation.RetrievalEvaluator;
import com.shravan.astra.service.evaluation.RetrievalEvaluator.EvidenceScore;
import com.shravan.astra.service.evaluation.ablation.QueryObservation.GraphExecutionPath;
import com.shravan.astra.service.evaluation.ablation.QueryObservation.GraphTraversalCounters;
import com.shravan.astra.service.evaluation.ablation.QueryObservation.HydrationMissCounters;
import com.shravan.astra.service.evaluation.ablation.QueryObservation.StageHistory;
import com.shravan.astra.service.evaluation.ablation.QueryObservation.StructuralAdmissionCounters;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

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

    @Test
    void measureComputesAllEvidenceDepthCappedFromQualifyingJudgmentsOnly() {
        RetrievalEvaluator evaluator = new RetrievalEvaluator();
        int threshold = evaluator.getRelevanceThreshold();

        RelevantChunkDefinition below = judgment("src/Irrelevant.java", "ignored", Math.max(0, threshold - 1));
        RelevantChunkDefinition rel1 = judgment("src/A.java", "a", threshold);
        RelevantChunkDefinition rel2 = judgment("src/B.java", "b", threshold);
        RelevantChunkDefinition rel3 = judgment("src/C.java", "c", threshold + 1);

        List<Document> twoRankedDocs = List.of(
                new Document("d1", "void a() {}", Map.of("filePath", "src/A.java", "startLine", 1, "endLine", 5)),
                new Document("d2", "void b() {}", Map.of("filePath", "src/B.java", "startLine", 1, "endLine", 5)));
        RetrievalDiagnostics diag = new RetrievalDiagnostics(
                twoRankedDocs, twoRankedDocs, Map.of(),
                QueryIntent.WORKFLOW, RetrievalStrategy.HYBRID, "heuristic", 5L, 2L, 1L);
        PromptContextResult prompt = new PromptContextResult("ctx", twoRankedDocs, List.of());

        var opts = new AblationRunOptions(1, 1, 50, false, false, null);
        try (var scope = new EvaluationScope(opts, 10, 10000, 0)) {
            scope.select(AblationArm.A9, 0.4);
            scope.trace = new EvaluationScope.Trace();

            // 3 qualifying + 1 below-threshold vs returnedDepth=2 -> 3 > 2 -> true
            BenchmarkQueryDefinition cappedQuery = new BenchmarkQueryDefinition();
            cappedQuery.setQueryId("Q-cap");
            cappedQuery.setRelevantChunks(List.of(rel1, rel2, rel3, below));
            QueryObservation cappedObs = QueryObservation.measure(
                    evaluator, cappedQuery, diag, twoRankedDocs, prompt, 10, scope.trace);
            assertTrue(cappedObs.allEvidenceDepthCapped(),
                    "3 qualifying relevant judgments exceed returnedDepth=2");
            assertEquals(3, cappedObs.candidateVsRankedVsDelivered().size());

            // 2 qualifying + 2 below-threshold vs returnedDepth=2 -> 2 <= 2 -> false
            BenchmarkQueryDefinition uncappedQuery = new BenchmarkQueryDefinition();
            uncappedQuery.setQueryId("Q-uncap");
            uncappedQuery.setRelevantChunks(List.of(rel1, rel2, below, below));
            QueryObservation uncappedObs = QueryObservation.measure(
                    evaluator, uncappedQuery, diag, twoRankedDocs, prompt, 10, scope.trace);
            assertFalse(uncappedObs.allEvidenceDepthCapped(),
                    "Below-threshold judgments must not trigger allEvidenceDepthCapped");
            assertEquals(2, uncappedObs.candidateVsRankedVsDelivered().size());
        }
    }

    private static RelevantChunkDefinition judgment(String filePath, String symbol, int relevance) {
        RelevantChunkDefinition def = new RelevantChunkDefinition();
        def.setFilePath(filePath);
        def.setSymbol(symbol);
        def.setStartLine(1);
        def.setEndLine(5);
        def.setRelevance(relevance);
        def.setRole(EvidenceRole.ANSWER);
        return def;
    }
}
