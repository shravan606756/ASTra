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
