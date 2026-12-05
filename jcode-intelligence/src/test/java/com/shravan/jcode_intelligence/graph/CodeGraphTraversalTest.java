package com.shravan.jcode_intelligence.graph;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies bounded weighted graph traversal behavior in {@link CodeGraphStore#runBoundedTraversal}:
 * cycles, stronger deeper vs weaker shallower paths, stable ties, high-degree fanout caps,
 * threshold and cap boundaries, and default tier filtering.
 */
class CodeGraphTraversalTest {

    private static final String REPO = "repo-traversal";
    private static final String GEN = "gen-1";

    private static GraphNodeRecord node(String id, String cls, String elem) {
        return new GraphNodeRecord(
                REPO, GEN, id, id + "::CHUNK", id + "::LOGICAL", null,
                "METHOD", "com.acme", cls, elem, elem + "()", elem + "()",
                "src/main/java/com/acme/" + cls + ".java", 1, 10, null, List.of(), List.of("public")
        );
    }

    private static GraphEdgeRecord edge(String id, String src, String dst, GraphEdgeKind kind,
                                        String mode, int tier, double weight) {
        return new GraphEdgeRecord(
                REPO, GEN, id, src, dst, kind, mode,
                src + "::CHUNK", dst + "::CHUNK",
                "src/main/java/com/acme/A.java", 10, 5, "com.acme.B", dst + "()", null,
                tier, weight
        );
    }

    private static List<GraphTraversalHit> traverse(Map<String, GraphNodeRecord> nodes,
                                                    List<GraphEdgeRecord> edges,
                                                    Set<String> seeds,
                                                    GraphTraversalOptions opts) {
        Map<String, List<CodeGraphStore.IncidentEdge>> adj = new HashMap<>();
        for (GraphEdgeRecord e : edges) {
            if (e.sourceNodeId().equals(e.targetNodeId())) {
                continue;
            }
            adj.computeIfAbsent(e.sourceNodeId(), k -> new ArrayList<>())
                    .add(new CodeGraphStore.IncidentEdge(e.targetNodeId(), e));
            adj.computeIfAbsent(e.targetNodeId(), k -> new ArrayList<>())
                    .add(new CodeGraphStore.IncidentEdge(e.sourceNodeId(), e));
        }
        return CodeGraphStore.runBoundedTraversal(nodes, adj, seeds, opts);
    }

    @Test
    @DisplayName("Cycles: handles self-loops, 2-cycles, and 3-cycles without infinite loops or duplicates")
    void testCyclesTerminateDeterministicallyWithoutDuplicates() {
        Map<String, GraphNodeRecord> nodes = Map.of(
                "S", node("S", "Entry", "start"),
                "A", node("A", "Worker", "stepA"),
                "B", node("B", "Worker", "stepB"),
                "C", node("C", "Worker", "stepC")
        );
        List<GraphEdgeRecord> edges = List.of(
                edge("e0", "A", "A", GraphEdgeKind.CALLS, "EXACT", 1, 1.0), // self-loop
                edge("e1", "S", "A", GraphEdgeKind.CALLS, "EXACT", 1, 1.0),
                edge("e2", "A", "B", GraphEdgeKind.CALLS, "EXACT", 1, 1.0),
                edge("e3", "B", "A", GraphEdgeKind.CALLS, "EXACT", 1, 1.0), // 2-cycle
                edge("e4", "B", "S", GraphEdgeKind.CALLS, "EXACT", 1, 1.0), // cycle back to seed
                edge("e5", "B", "C", GraphEdgeKind.CALLS, "EXACT", 1, 1.0),
                edge("e6", "C", "S", GraphEdgeKind.CALLS, "EXACT", 1, 1.0)
        );

        GraphTraversalOptions opts = new GraphTraversalOptions(4, 0.85, 0.1, 2, 10, 50, 20);
        List<GraphTraversalHit> hits = traverse(nodes, edges, Set.of("S"), opts);

        // B reachable at hop 1 via reversed e4(B->S) = 0.85; A reachable at hop 1 via e1 = 0.85; C via e6(C->S) at hop 1 = 0.85
        assertEquals(3, hits.size());
        Set<String> hitIds = new HashSet<>();
        for (GraphTraversalHit hit : hits) {
            assertTrue(hitIds.add(hit.nodeId()), "Each node must appear at most once");
            assertNotEquals("S", hit.nodeId(), "Seed node must never be re-emitted via cycle");
        }
    }

    @Test
    @DisplayName("Stronger deeper vs weaker shallower paths: 2-hop strong path beats 1-hop weak path")
    void testStrongerDeeperVersusWeakerShallowerPaths() {
        Map<String, GraphNodeRecord> nodes = Map.of(
                "S", node("S", "Controller", "entry"),
                "W", node("W", "Legacy", "weakShortcut"),
                "B", node("B", "Service", "bridge"),
                "T", node("T", "Target", "destination")
        );
        List<GraphEdgeRecord> edges = List.of(
                // Weak 1-hop edge S -> T (0.30 * 0.85 = 0.255)
                edge("e-weak", "S", "T", GraphEdgeKind.CALLS, "INHERITED", 2, 0.30),
                // Weak 1-hop distractor S -> W (0.35 * 0.85 = 0.2975)
                edge("e-distractor", "S", "W", GraphEdgeKind.CALLS, "INHERITED", 2, 0.35),
                // Strong 2-hop S -> B -> T (1.0 * 0.85 * 1.0 * 0.85 = 0.7225)
                edge("e-b1", "S", "B", GraphEdgeKind.CALLS, "EXACT", 1, 1.0),
                edge("e-b2", "B", "T", GraphEdgeKind.CALLS, "EXACT", 1, 1.0)
        );

        GraphTraversalOptions opts = new GraphTraversalOptions(2, 0.85, 0.25, 2, 16, 20, 10);
        List<GraphTraversalHit> hits = traverse(nodes, edges, Set.of("S"), opts);

        assertEquals(List.of("B", "T", "W"), hits.stream().map(GraphTraversalHit::nodeId).toList());
        GraphTraversalHit tHit = hits.get(1);
        assertEquals("T", tHit.nodeId());
        assertEquals(2, tHit.hops(), "Stronger 2-hop path must replace weaker 1-hop path to T");
        assertEquals(0.85 * 0.85, tHit.score(), 1e-6);
        assertEquals(2, tHit.triplets().size(), "Must preserve 2-hop path triplets");
        assertTrue(tHit.triplets().get(0).contains("Service.bridge"));
        assertTrue(tHit.triplets().get(1).contains("Target.destination"));

        // Even under tight maxCandidates=2 & maxVisitedNodes=2, B (0.85) and T (0.7225, 2 hops) must beat W (0.2975, 1 hop)
        GraphTraversalOptions tight = new GraphTraversalOptions(2, 0.85, 0.25, 2, 16, 2, 2);
        List<GraphTraversalHit> tightHits = traverse(nodes, edges, Set.of("S"), tight);
        assertEquals(List.of("B", "T"), tightHits.stream().map(GraphTraversalHit::nodeId).toList());
    }

    @Test
    @DisplayName("Stable ties: equal score breaks by shorter hops ascending then nodeId ascending")
    void testStableTieOrdering() {
        Map<String, GraphNodeRecord> nodes = Map.of(
                "S", node("S", "S", "s"),
                "N_BETA", node("N_BETA", "Beta", "b"),
                "N_ALPHA", node("N_ALPHA", "Alpha", "a"),
                "N_MID", node("N_MID", "Mid", "m"),
                "N_DEEP", node("N_DEEP", "Deep", "d")
        );
        // N_MID weight = 1.0 (score 0.85) -> N_DEEP weight = 0.5/0.85? Instead let:
        // hopDecay = 0.5:
        // S -> N_ALPHA (w=0.25) -> score 0.25 * 0.5 = 0.125 (hop 1)
        // S -> N_BETA (w=0.25) -> score 0.25 * 0.5 = 0.125 (hop 1)
        // S -> N_MID (w=0.50 -> 0.25, hop 1) -> N_DEEP (w=1.0 -> 0.25 * 1.0 * 0.5 = 0.125, hop 2)
        // Expected tie at score=0.125: N_ALPHA (hop 1), N_BETA (hop 1), N_DEEP (hop 2)!
        List<GraphEdgeRecord> edges = List.of(
                edge("e1", "S", "N_BETA", GraphEdgeKind.CALLS, "EXACT", 1, 0.25),
                edge("e2", "S", "N_ALPHA", GraphEdgeKind.CALLS, "EXACT", 1, 0.25),
                edge("e3", "S", "N_MID", GraphEdgeKind.CALLS, "EXACT", 1, 0.50),
                edge("e4", "N_MID", "N_DEEP", GraphEdgeKind.CALLS, "EXACT", 1, 1.0)
        );

        GraphTraversalOptions opts = new GraphTraversalOptions(2, 0.5, 0.1, 2, 10, 20, 10);
        List<GraphTraversalHit> hits = traverse(nodes, edges, Set.of("S"), opts);

        assertEquals(List.of("N_MID", "N_ALPHA", "N_BETA", "N_DEEP"),
                hits.stream().map(GraphTraversalHit::nodeId).toList());
        assertEquals(0.125, hits.get(1).score(), 1e-9);
        assertEquals(1, hits.get(1).hops());
        assertEquals(1, hits.get(2).hops());
        assertEquals(0.125, hits.get(3).score(), 1e-9);
        assertEquals(2, hits.get(3).hops());
    }

    @Test
    @DisplayName("High-degree node: deduplicates parallel edges and deterministically applies maxFanoutPerNode & maxVisitedNodes")
    void testHighDegreeNodeDeterministicFanoutAndVisitedCap() {
        Map<String, GraphNodeRecord> nodes = new HashMap<>();
        nodes.put("HUB", node("HUB", "Hub", "dispatch"));
        List<GraphEdgeRecord> edges = new ArrayList<>();

        // Create 40 distinct neighbors with varying weights + parallel lower-weight edge on N00
        edges.add(edge("e-dup-low", "HUB", "N00", GraphEdgeKind.CALLS, "INHERITED", 2, 0.30));
        for (int i = 0; i < 40; i++) {
            String id = String.format("N%02d", i);
            nodes.put(id, node(id, "Worker", "work" + i));
            double weight = 1.0 - (i * 0.01); // N00 highest (1.0), N39 lowest (0.61)
            edges.add(edge("e-" + i, "HUB", id, GraphEdgeKind.CALLS, "EXACT", 1, weight));
        }

        GraphTraversalOptions opts = new GraphTraversalOptions(1, 0.85, 0.1, 2, 5, 10, 10);
        List<GraphTraversalHit> hits = traverse(nodes, edges, Set.of("HUB"), opts);

        // maxFanoutPerNode = 5 restricts HUB to top 5 distinct neighbors (N00..N04)
        assertEquals(List.of("N00", "N01", "N02", "N03", "N04"),
                hits.stream().map(GraphTraversalHit::nodeId).toList());
        assertEquals(0.85, hits.get(0).score(), 1e-6, "Parallel best weight (1.0) must win over 0.30 duplicate");

        // Now raise maxFanoutPerNode=40, bind maxVisitedNodes=3
        GraphTraversalOptions visitedBounded = new GraphTraversalOptions(1, 0.85, 0.1, 2, 40, 3, 20);
        List<GraphTraversalHit> visitedHits = traverse(nodes, edges, Set.of("HUB"), visitedBounded);
        assertEquals(List.of("N00", "N01", "N02"),
                visitedHits.stream().map(GraphTraversalHit::nodeId).toList());
    }

    @Test
    @DisplayName("Threshold, hop, and cap boundaries: inclusive >= minScoreThreshold and exact maxHops/maxCandidates")
    void testThresholdHopAndCapBoundaries() {
        Map<String, GraphNodeRecord> nodes = Map.of(
                "S", node("S", "S", "s"),
                "EXACT_THRESH", node("EXACT_THRESH", "C1", "exact"),
                "BELOW_THRESH", node("BELOW_THRESH", "C2", "below"),
                "H1", node("H1", "H1", "h1"),
                "H2", node("H2", "H2", "h2"),
                "H3", node("H3", "H3", "h3")
        );
        // hopDecay = 0.5, minScoreThreshold = 0.25
        // w=0.50 -> 0.50 * 0.5 = 0.25 (EXACT equality -> INCLUDED)
        // w=0.49 -> 0.49 * 0.5 = 0.245 (BELOW -> EXCLUDED)
        List<GraphEdgeRecord> edges = List.of(
                edge("e1", "S", "EXACT_THRESH", GraphEdgeKind.CALLS, "EXACT", 1, 0.50),
                edge("e2", "S", "BELOW_THRESH", GraphEdgeKind.CALLS, "EXACT", 1, 0.49),
                edge("e3", "S", "H1", GraphEdgeKind.CALLS, "EXACT", 1, 1.0),    // 0.50 (hop 1)
                edge("e4", "H1", "H2", GraphEdgeKind.CALLS, "EXACT", 1, 1.0),   // 0.25 (hop 2)
                edge("e5", "H2", "H3", GraphEdgeKind.CALLS, "EXACT", 1, 1.0)    // 0.125 < threshold AND hop 3 > maxHops=2
        );

        GraphTraversalOptions opts = new GraphTraversalOptions(2, 0.5, 0.25, 2, 10, 50, 2);
        List<GraphTraversalHit> top2 = traverse(nodes, edges, Set.of("S"), opts);
        assertEquals(2, top2.size(), "maxCandidates=2 must cap returned hits");
        assertEquals(List.of("H1", "EXACT_THRESH"), top2.stream().map(GraphTraversalHit::nodeId).toList());

        GraphTraversalOptions all3 = new GraphTraversalOptions(2, 0.5, 0.25, 2, 10, 50, 10);
        List<GraphTraversalHit> hits = traverse(nodes, edges, Set.of("S"), all3);
        assertEquals(List.of("H1", "EXACT_THRESH", "H2"), hits.stream().map(GraphTraversalHit::nodeId).toList());
        assertFalse(hits.stream().anyMatch(h -> "BELOW_THRESH".equals(h.nodeId())));
        assertFalse(hits.stream().anyMatch(h -> "H3".equals(h.nodeId())));

        // Lower threshold so score passes, verify maxHops=2 still blocks H3
        GraphTraversalOptions hopCap = new GraphTraversalOptions(2, 0.5, 0.05, 2, 10, 50, 10);
        List<GraphTraversalHit> hopBounded = traverse(nodes, edges, Set.of("S"), hopCap);
        assertFalse(hopBounded.stream().anyMatch(h -> "H3".equals(h.nodeId())), "maxHops=2 must exclude 3-hop H3");
    }

    @Test
    @DisplayName("Default tier filtering excludes Tier 3 heuristic edges at maxTier=2 and allows them at maxTier=3")
    void testDefaultTierFiltering() {
        Map<String, GraphNodeRecord> nodes = Map.of(
                "S", node("S", "S", "s"),
                "T1", node("T1", "T1", "tier1"),
                "T2", node("T2", "T2", "tier2"),
                "T3", node("T3", "T3", "tier3")
        );
        List<GraphEdgeRecord> edges = List.of(
                edge("e1", "S", "T1", GraphEdgeKind.CALLS, "EXACT", 1, 1.0),
                edge("e2", "S", "T2", GraphEdgeKind.INTERFACE_DISPATCH, "FAN_OUT", 2, 0.80),
                edge("e3", "S", "T3", GraphEdgeKind.CALLS, "HEURISTIC", 3, 0.99) // high weight but Tier 3!
        );

        // Default options have maxTier = 2
        List<GraphTraversalHit> defaultHits = traverse(nodes, edges, Set.of("S"), GraphTraversalOptions.defaults());
        assertEquals(List.of("T1", "T2"), defaultHits.stream().map(GraphTraversalHit::nodeId).toList(),
                "Default maxTier=2 must filter out Tier 3 edges regardless of weight");

        GraphTraversalOptions tier3Opts = new GraphTraversalOptions(2, 0.85, 0.25, 3, 32, 200, 20);
        List<GraphTraversalHit> tier3Hits = traverse(nodes, edges, Set.of("S"), tier3Opts);
        assertEquals(List.of("T1", "T3", "T2"), tier3Hits.stream().map(GraphTraversalHit::nodeId).toList());
    }
}
