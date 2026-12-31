package com.shravan.astra.repository;

import com.shravan.astra.model.graph.EdgeTraversalProfile;
import com.shravan.astra.model.graph.GraphEdgeKind;
import com.shravan.astra.model.graph.GraphEdgeRecord;
import com.shravan.astra.model.graph.GraphNodeRecord;
import com.shravan.astra.model.graph.GraphTraversalHit;
import com.shravan.astra.model.graph.GraphTraversalOptions;
import com.shravan.astra.service.evaluation.ablation.EvaluationScope;
import com.shravan.astra.service.evaluation.ablation.QueryObservation.GraphTraversalCounters;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests confirming {@link CodeGraphStore} traversal and seed-resolution counters are
 * strictly read-only and match pruning/resolution boundaries exactly.
 */
class CodeGraphStoreTelemetryTest {

    @Test
    void tierOneSqlTraversalSkipsTheDispatchCensus() {
        var nodes = Map.of("seed", node("seed", "Alpha", "start"), "n1", node("n1", "Beta", "call"));
        var jdbc = org.mockito.Mockito.spy(CodeGraphTraversalTest.mockParityJdbcTemplate(
                List.copyOf(nodes.values()), List.of(edge("direct", "seed", "n1", 0.9).edge()), nodes));
        var store = new CodeGraphStore(jdbc);
        var options = new GraphTraversalOptions(1, 0.85, 0.01, 2, 10, 50, 20);
        var hits = store.traverseGeneration("repo", "g1", Set.of("seed"), List.of(), options, false);
        assertEquals(List.of("n1"), hits.stream().map(GraphTraversalHit::nodeId).toList());
        org.mockito.Mockito.verify(jdbc, org.mockito.Mockito.never()).query(
                org.mockito.ArgumentMatchers.argThat((String sql) ->
                        sql.contains("FROM code_graph_edges") && !sql.contains("edge_tier")),
                org.mockito.ArgumentMatchers.any(org.springframework.jdbc.core.PreparedStatementSetter.class),
                org.mockito.ArgumentMatchers.any(org.springframework.jdbc.core.RowMapper.class));
    }

    @Test
    void graphCountersAreReadOnlyAndTrackSeedsAndPruningAccurately() {
        GraphNodeRecord seed = node("n0", "Alpha", "entry");
        GraphNodeRecord n1 = node("n1", "Beta", "call1");
        GraphNodeRecord n2 = node("n2", "Gamma", "call2");
        GraphNodeRecord n3 = node("n3", "Delta", "call3");
        GraphNodeRecord n4 = node("n4", "Epsilon", "call4");
        Map<String, GraphNodeRecord> nodes = Map.of(
                "n0", seed, "n1", n1, "n2", n2, "n3", n3, "n4", n4);
        Map<String, List<CodeGraphStore.IncidentEdge>> adj = Map.of(
                "n0", List.of(
                        edge("e1", "n0", "n1", 0.90),
                        edge("e2", "n0", "n2", 0.80),
                        edge("e3", "n0", "n3", 0.70),
                        edge("e4", "n0", "n4", 0.20)),
                "n1", List.of(),
                "n2", List.of(),
                "n3", List.of(),
                "n4", List.of());

        // fanoutCap=3 drops e4; hopDecay=0.8 with threshold=0.65 drops e2 (0.64) and e3 (0.56).
        GraphTraversalOptions opts = new GraphTraversalOptions(
                1, 0.8, 0.65, 2, 3, 10, 10,
                EdgeTraversalProfile.BALANCED, EdgeTraversalProfile.TraversalRelationPolicy.PROFILE_DEFAULT,
                List.of(), Set.of());
        Map<String, CodeGraphStore.WeightedSeedState> frontier = Map.of(
                "n0", new CodeGraphStore.WeightedSeedState("n0", 1.0, "EXACT_QUALIFIED_DECLARATION", true));

        List<GraphTraversalHit> withoutCounters = CodeGraphStore.runBoundedTraversal(
                "g1", nodes, adj, frontier, opts, null, null);
        var counters = new EvaluationScope.GraphTraceCounters();
        List<GraphTraversalHit> withCounters = CodeGraphStore.runBoundedTraversal(
                "g1", nodes, adj, frontier, opts, null, null, counters);

        assertEquals(withoutCounters, withCounters, "Observability counters must not alter traversal output");
        GraphTraversalCounters snap = counters.snapshotTraversal();
        assertEquals(1, snap.prunedByFanOut());
        assertEquals(2, snap.prunedByThreshold());
        assertEquals(0, snap.prunedByVisitCap());
        assertEquals(0, snap.prunedByCandidateCap());

        // Verify visit cap and candidate cap counters independently
        GraphTraversalOptions cappedOpts = new GraphTraversalOptions(
                1, 0.9, 0.1, 2, 10, 2, 1,
                EdgeTraversalProfile.BALANCED, EdgeTraversalProfile.TraversalRelationPolicy.PROFILE_DEFAULT,
                List.of(), Set.of());
        var capCounters = new EvaluationScope.GraphTraceCounters();
        List<GraphTraversalHit> cappedHits = CodeGraphStore.runBoundedTraversal(
                "g1", nodes, adj, frontier, cappedOpts, null, null, capCounters);
        assertEquals(1, cappedHits.size());
        assertTrue(capCounters.snapshotTraversal().prunedByVisitCap() >= 1);
        assertEquals(1, capCounters.snapshotTraversal().prunedByCandidateCap());

        // Verify unweighted seed resolution counters (1 explicit + 1 ambiguous + 1 missing)
        GraphNodeRecord dup1 = node("d1", "Dup", "run");
        GraphNodeRecord dup2 = node("d2", "Dup", "run");
        var seedCounters = new EvaluationScope.GraphTraceCounters();
        var resolved = CodeGraphStore.assembleFrontierFromCandidateNodes(
                Set.of("n0"),
                List.of("run", "DoesNotExist"),
                List.of(seed, dup1, dup2),
                opts,
                seedCounters);
        assertEquals(3, resolved.size());
        GraphTraversalCounters seedSnap = seedCounters.snapshotTraversal();
        assertEquals(3, seedSnap.intendedSeeds());
        assertEquals(3, seedSnap.resolvedSeeds());
        assertEquals(1, seedSnap.ambiguousSeeds());
        assertEquals(1, seedSnap.missingSeeds());
    }

    @Test
    void preliminaryNeighborCapCountsEligibleNonSeedDropsWithoutDoubleCounting() {
        GraphNodeRecord seed = node("n0", "Alpha", "entry");
        GraphNodeRecord otherSeed = node("s1", "OtherSeed", "start");
        Map<String, GraphNodeRecord> nodes = new java.util.HashMap<>();
        nodes.put("n0", seed);
        nodes.put("s1", otherSeed);
        List<CodeGraphStore.IncidentEdge> outgoing = new java.util.ArrayList<>();
        // Add 1 non-origin seed neighbor (must NOT be counted as fanout drop) plus 515 eligible non-seed neighbors.
        // With maxFanoutPerNode=2, preliminary cap is max(2*64, 512) = 512:
        //   - preliminary pass keeps 512 (including s1 if high weight -> 511 eligible + 1 seed)
        //   - wait: keep s1 lowest weight so preliminary drops s1 (excluded) + 3 eligible non-seed neighbors,
        //     leaving exactly 512 eligible non-seed neighbors; fanoutCap=2 then drops 510 -> total 513.
        for (int i = 1; i <= 515; i++) {
            String id = "m" + i;
            nodes.put(id, node(id, "Callee" + i, "call" + i));
            double weight = 0.99 - (i * 0.0001);
            outgoing.add(edge("e" + i, "n0", id, weight));
        }
        outgoing.add(edge("es", "n0", "s1", 0.50));
        Map<String, List<CodeGraphStore.IncidentEdge>> adj = new java.util.HashMap<>();
        adj.put("n0", outgoing);
        adj.put("s1", List.of());
        for (int i = 1; i <= 515; i++) {
            adj.put("m" + i, List.of());
        }
        GraphTraversalOptions opts = new GraphTraversalOptions(
                1, 0.9, 0.1, 2, 2, 10, 10,
                EdgeTraversalProfile.BALANCED, EdgeTraversalProfile.TraversalRelationPolicy.PROFILE_DEFAULT,
                List.of(), Set.of());
        Map<String, CodeGraphStore.WeightedSeedState> frontier = Map.of(
                "n0", new CodeGraphStore.WeightedSeedState("n0", 1.0, "EXACT_QUALIFIED_DECLARATION", true),
                "s1", new CodeGraphStore.WeightedSeedState("s1", 1.0, "EXACT_QUALIFIED_DECLARATION", true));

        List<GraphTraversalHit> withoutCounters = CodeGraphStore.runBoundedTraversal(
                "g1", nodes, adj, frontier, opts, null, null);
        var counters = new EvaluationScope.GraphTraceCounters();
        List<GraphTraversalHit> withCounters = CodeGraphStore.runBoundedTraversal(
                "g1", nodes, adj, frontier, opts, null, null, counters);

        assertEquals(withoutCounters, withCounters, "Preliminary cap telemetry must not alter traversal output");
        assertEquals(513, counters.snapshotTraversal().prunedByFanOut());
    }

    @Test
    void depthDiverseCutoffRetainsBoundedMultiHopHitsAndPreservesCandidateCapTelemetry() {
        GraphNodeRecord seed = node("n0", "Alpha", "entry");
        Map<String, GraphNodeRecord> nodes = new java.util.HashMap<>();
        nodes.put("n0", seed);
        Map<String, List<CodeGraphStore.IncidentEdge>> adj = new java.util.HashMap<>();
        List<CodeGraphStore.IncidentEdge> seedOut = new java.util.ArrayList<>();
        // 8 direct 1-hop hits with higher scores than the 2-hop hits behind h1
        for (int i = 1; i <= 8; i++) {
            String id = "h" + i;
            nodes.put(id, node(id, "Hop1_" + i, "call" + i));
            seedOut.add(edge("e1-" + i, "n0", id, 0.99 - i * 0.01));
            adj.put(id, List.of());
        }
        // Attach 2 valid 2-hop discoveries behind h1
        nodes.put("d1", node("d1", "Hop2_1", "deep1"));
        nodes.put("d2", node("d2", "Hop2_2", "deep2"));
        adj.put("d1", List.of());
        adj.put("d2", List.of());
        adj.put("h1", List.of(
                edge("e2-1", "h1", "d1", 0.70),
                edge("e2-2", "h1", "d2", 0.65)));
        adj.put("n0", seedOut);

        Map<String, CodeGraphStore.WeightedSeedState> frontier = Map.of(
                "n0", new CodeGraphStore.WeightedSeedState("n0", 1.0, "EXACT_QUALIFIED_DECLARATION", true));

        // maxHops=2, maxCandidates=6 -> 10 discovered (8 hop-1 + 2 hop-2), reserve round(6*0.25)=2 (<=6/3)
        GraphTraversalOptions opts = new GraphTraversalOptions(
                2, 0.85, 0.10, 2, 16, 20, 6,
                EdgeTraversalProfile.BALANCED, EdgeTraversalProfile.TraversalRelationPolicy.PROFILE_DEFAULT,
                List.of(), Set.of());
        var counters = new EvaluationScope.GraphTraceCounters();
        List<GraphTraversalHit> hits = CodeGraphStore.runBoundedTraversal(
                "g1", nodes, adj, frontier, opts, null, null, counters);
        assertEquals(6, hits.size(), "Depth-diverse cutoff must never exceed maxCandidates");
        List<String> ids = hits.stream().map(GraphTraversalHit::nodeId).toList();
        assertTrue(ids.contains("h1") && ids.contains("h2") && ids.contains("h3") && ids.contains("h4"),
                "Top 1-hop hits must not be starved: " + ids);
        assertTrue(ids.contains("d1") && ids.contains("d2"),
                "Bounded 2-hop discoveries must survive flat score truncation: " + ids);
        assertEquals(4, counters.snapshotTraversal().prunedByCandidateCap(),
                "10 discovered minus maxCandidates=6 must record exact prunedByCandidateCap=4");

        // Single-hop traversal (maxHops=1) remains pure flat score order with zero multi-hop hits
        GraphTraversalOptions oneHopOpts = new GraphTraversalOptions(
                1, 0.85, 0.10, 2, 16, 20, 6,
                EdgeTraversalProfile.BALANCED, EdgeTraversalProfile.TraversalRelationPolicy.PROFILE_DEFAULT,
                List.of(), Set.of());
        var oneHopCounters = new EvaluationScope.GraphTraceCounters();
        List<GraphTraversalHit> oneHopHits = CodeGraphStore.runBoundedTraversal(
                "g1", nodes, adj, frontier, oneHopOpts, null, null, oneHopCounters);
        assertEquals(List.of("h1", "h2", "h3", "h4", "h5", "h6"),
                oneHopHits.stream().map(GraphTraversalHit::nodeId).toList());
        assertEquals(2, oneHopCounters.snapshotTraversal().prunedByCandidateCap());

        // Type-to-entry-method expansion counts synthetic seeds in resolvedSeeds across SQL and snapshot
        GraphNodeRecord orderType = new GraphNodeRecord(
                "repo", "g1", "t-order", "com.example.OrderService::CLASS", "com.example.OrderService::CLASS", null,
                "CLASS", "com.example", "OrderService", "OrderService", null, null,
                "src/main/java/com/example/OrderService.java", 1, 40, null, List.of(), List.of("public"));
        GraphNodeRecord mSubmit = new GraphNodeRecord(
                "repo", "g1", "m-submit", "com.example.OrderService::METHOD::submit()",
                "com.example.OrderService::METHOD::submit()", "com.example.OrderService::CLASS",
                "METHOD", "com.example", "OrderService", "submit", "void submit()", "submit()",
                "src/main/java/com/example/OrderService.java", 5, 15, null, List.of(), List.of("public"));
        GraphNodeRecord leaf = node("leaf-pay", "Payment", "charge");
        var wfStore = new CodeGraphStore(CodeGraphTraversalTest.mockParityJdbcTemplate(
                List.of(orderType, mSubmit, leaf),
                List.of(edge("e-pay", "m-submit", "leaf-pay", 0.90).edge()),
                Map.of("t-order", orderType, "m-submit", mSubmit, "leaf-pay", leaf)));
        GraphTraversalOptions wfOpts = new GraphTraversalOptions(
                1, 0.85, 0.10, 2, 10, 20, 10,
                EdgeTraversalProfile.WORKFLOW_FLOW,
                EdgeTraversalProfile.TraversalRelationPolicy.WORKFLOW_MIXED,
                List.of(new com.shravan.astra.model.graph.WeightedGraphSeed(
                        "sym:OrderService", null, "OrderService", "OrderService", "OrderService",
                        com.shravan.astra.model.graph.WeightedGraphSeed.SeedOrigin.SYMBOL_FALLBACK, 0.85, true)),
                Set.of());
        EvaluationScope.trace();
        try (var scope = new EvaluationScope(
                new com.shravan.astra.service.evaluation.ablation.AblationRunOptions(
                        1, 1, 0, false, true,
                        com.shravan.astra.config.RetrievalConfig.HeuristicRankingMode.STRUCTURED),
                8, 10000, 0)) {
            scope.trace = new EvaluationScope.Trace();
            var wfHits = wfStore.traverseGeneration("repo", "g1", Set.of(), List.of("OrderService"), wfOpts, false);
            assertEquals(List.of("leaf-pay"), wfHits.stream().map(GraphTraversalHit::nodeId).toList());
            assertEquals(1, scope.trace.graphCounters.snapshotTraversal().intendedSeeds());
            assertEquals(2, scope.trace.graphCounters.snapshotTraversal().resolvedSeeds(),
                    "resolvedSeeds must reflect both type node and synthesized entry method seed");
        }
    }

    private static GraphNodeRecord node(String id, String cls, String elem) {
        return new GraphNodeRecord(
                "repo", "g1", id, "repo::METHOD::" + cls + "#" + elem, "repo::METHOD::" + cls + "#" + elem,
                "repo::CLASS::" + cls, "METHOD", "com.example", cls, elem,
                elem + "()", elem + "()", "src/main/java/com/example/" + cls + ".java",
                1, 10, null, List.of(), List.of());
    }

    private static CodeGraphStore.IncidentEdge edge(String edgeId, String src, String dst, double weight) {
        GraphEdgeRecord record = new GraphEdgeRecord(
                "repo", "g1", edgeId, src, dst, GraphEdgeKind.CALLS,
                "DIRECT", src, dst, "src/main/java/com/example/Alpha.java",
                1, 1, "com.example.Beta", "call()", "call()", 1, weight);
        return new CodeGraphStore.IncidentEdge(dst, record, CodeGraphStore.EdgeDirection.OUTGOING);
    }
}
