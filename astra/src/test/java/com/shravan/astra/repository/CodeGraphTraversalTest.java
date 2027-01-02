package com.shravan.astra.repository;

import com.shravan.astra.model.graph.EdgeTraversalProfile;
import com.shravan.astra.model.graph.GraphEdgeKind;
import com.shravan.astra.model.graph.GraphEdgeRecord;
import com.shravan.astra.model.graph.GraphNodeRecord;
import com.shravan.astra.model.graph.GraphPath;
import com.shravan.astra.model.graph.GraphTraversalHit;
import com.shravan.astra.model.graph.GraphTraversalOptions;
import com.shravan.astra.model.graph.WeightedGraphSeed;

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
        // Parallel best weight (1.0) wins over 0.30 duplicate; HUB sourceDegree=40 (> pivot 8) applies hubMultiplier
        double hubMult = 1.0 / (1.0 + 0.15 * Math.log1p(40 - 8));
        double expectedTopScore = 1.0 * hubMult * 0.85;
        assertEquals(expectedTopScore, hits.get(0).score(), 1e-6,
                "Parallel best weight (1.0) must win over 0.30 duplicate with source-hub dampening");
        assertTrue(hits.get(0).score() > 0.30 * hubMult * 0.85);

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

    @Test
    @DisplayName("(a) Directional weighting + hub dampening suppress reverse EXTENDS/CALLS flood on AST hubs while preserving direct outgoing callees")
    void testDirectionalWeightingAndHubDampeningOnAstHubs() {
        Map<String, GraphNodeRecord> nodes = new HashMap<>();
        nodes.put("ASTNode", new GraphNodeRecord(REPO, GEN, "ASTNode", "ASTNode::CLASS", "ASTNode::L", null,
                "CLASS", "com.ast", "ASTNode", "ASTNode", "ASTNode", "ASTNode",
                "ASTNode.java", 1, 50, null, List.of(), List.of("public")));
        nodes.put("DomainSvc", node("DomainSvc", "DomainSvc", "run"));
        nodes.put("DomainRepo", node("DomainRepo", "DomainRepo", "save"));
        nodes.put("Printable", new GraphNodeRecord(REPO, GEN, "Printable", "Printable::IFACE", "Printable::L", null,
                "INTERFACE", "com.ast", "Printable", "Printable", "Printable", "Printable",
                "Printable.java", 1, 10, null, List.of(), List.of("public")));

        List<GraphEdgeRecord> edges = new ArrayList<>();
        // Outgoing direct edges from ASTNode (IMPLEMENTS) and DomainSvc (CALLS)
        edges.add(edge("e-impl", "ASTNode", "Printable", GraphEdgeKind.IMPLEMENTS, "EXACT", 1, 0.95));
        edges.add(edge("e-svc", "DomainSvc", "DomainRepo", GraphEdgeKind.CALLS, "EXACT", 1, 1.0));

        // 20 incoming Sub_i -[EXTENDS]-> ASTNode edges + 10 incoming Caller_j -[CALLS]-> ASTNode edges
        for (int i = 0; i < 20; i++) {
            String subId = String.format("Sub%02d", i);
            nodes.put(subId, new GraphNodeRecord(REPO, GEN, subId, subId + "::C", subId + "::L", null,
                    "CLASS", "com.ast", subId, subId, subId, subId,
                    subId + ".java", 1, 10, "ASTNode", List.of(), List.of("public")));
            edges.add(edge("e-ext-" + i, subId, "ASTNode", GraphEdgeKind.EXTENDS, "EXACT", 1, 0.95));
        }
        for (int j = 0; j < 10; j++) {
            String callerId = String.format("Caller%02d", j);
            nodes.put(callerId, node(callerId, callerId, "call" + j));
            edges.add(edge("e-call-" + j, callerId, "ASTNode", GraphEdgeKind.CALLS, "EXACT", 1, 1.0));
        }

        // Single-seed ASTNode: outgoing IMPLEMENTS (0.95*1.0*0.85 = 0.8075) outranks
        // incoming CALLS callers (1.0*0.55*0.85 = 0.4675) and incoming EXTENDS subtypes (0.95*0.35*0.85 = 0.2826)
        GraphTraversalOptions opts = new GraphTraversalOptions(1, 0.85, 0.30, 2, 10, 20, 10);
        List<GraphTraversalHit> hubHits = traverse(nodes, edges, Set.of("ASTNode"), opts);
        assertFalse(hubHits.isEmpty());
        assertEquals("Printable", hubHits.get(0).nodeId(),
                "Outgoing edge from ASTNode must outrank all reverse EXTENDS/CALLS edges");
        assertTrue(hubHits.stream().noneMatch(h -> h.nodeId().startsWith("Sub")),
                "Reverse EXTENDS subclasses on ASTNode hub must stay below threshold/outgoing edge");

        // Multi-seed {ASTNode, DomainSvc}: focused DomainSvc -> DomainRepo must beat hub neighbors
        List<GraphTraversalHit> multiHits = traverse(nodes, edges, Set.of("ASTNode", "DomainSvc"), opts);
        assertEquals("DomainRepo", multiHits.get(0).nodeId(),
                "Focused DomainSvc -> DomainRepo callee must outrank ASTNode hub neighbors");
        assertEquals(0.85, multiHits.get(0).score(), 1e-6,
                "Low-degree DomainSvc -> DomainRepo (deg=1 <= pivot) must not be dampened");
    }

    @Test
    @DisplayName("(b) Symbol seed resolution selects type declarations instead of flooding all fields/methods of hub classes")
    void testSymbolSeedResolutionAvoidsFieldAndHelperFlooding() {
        List<GraphNodeRecord> nodes = new ArrayList<>();
        nodes.add(new GraphNodeRecord(REPO, GEN, "cls-node", "com.ast.Node::CLASS", "L_CLS", null,
                "CLASS", "com.ast", "Node", "Node", "Node", "Node",
                "Node.java", 1, 200, null, List.of(), List.of("public")));
        for (int i = 0; i < 10; i++) {
            nodes.add(new GraphNodeRecord(REPO, GEN, "fld-" + i, "com.ast.Node::FIELD::f" + i, "L_F" + i, "cls-node",
                    "FIELD", "com.ast", "Node", "f" + i, "f" + i, "f" + i,
                    "Node.java", 10 + i, 10 + i, null, List.of(), List.of("private")));
            nodes.add(new GraphNodeRecord(REPO, GEN, "mtd-" + i, "com.ast.Node::METHOD::m" + i, "L_M" + i, "cls-node",
                    "METHOD", "com.ast", "Node", "m" + i, "m" + i + "()", "m" + i + "()",
                    "Node.java", 30 + i, 35 + i, null, List.of(), List.of("public")));
        }

        // Resolving symbol "Node" must match ONLY cls-node, leaving Node's methods available as graph targets
        Set<String> resolved = CodeGraphStore.selectSymbolSeedNodeIds(nodes, List.of("Node"));
        assertEquals(Set.of("cls-node"), resolved,
                "Type query must resolve only the CLASS node, not flood seeds with every member matching className=Node");

        // Resolving explicit method elementName still selects that method directly
        Set<String> methodResolved = CodeGraphStore.selectSymbolSeedNodeIds(nodes, List.of("m3"));
        assertEquals(Set.of("mtd-3"), methodResolved);

        // Fallback when only non-FIELD members exist without a CLASS declaration node
        List<GraphNodeRecord> noClassNodes = nodes.stream().filter(n -> !"cls-node".equals(n.nodeId())).toList();
        Set<String> fallbackResolved = CodeGraphStore.selectSymbolSeedNodeIds(noClassNodes, List.of("Node"));
        assertEquals(10, fallbackResolved.size());
        assertTrue(fallbackResolved.stream().noneMatch(id -> id.startsWith("fld-")),
                "Fallback must still exclude FIELD nodes");

        // RetrievalStrategySelector.extractSeedIds deduplicates and filters FIELD docs
        List<org.springframework.ai.document.Document> mixedDocs = List.of(
                org.springframework.ai.document.Document.builder().id("f1").text("int x;").metadata(Map.of("type", "FIELD")).build(),
                org.springframework.ai.document.Document.builder().id("c1").text("class Node").metadata(Map.of("type", "CLASS")).build(),
                org.springframework.ai.document.Document.builder().id("m1").text("void run()").metadata(Map.of("type", "METHOD")).build(),
                org.springframework.ai.document.Document.builder().id("c1").text("class Node dup").metadata(Map.of("type", "CLASS")).build()
        );
        assertEquals(List.of("c1", "m1"),
                com.shravan.astra.service.retrieval.RetrievalStrategySelector.extractSeedIds(mixedDocs));

        // Falls back to FIELD IDs only when zero non-FIELD documents exist
        List<org.springframework.ai.document.Document> fieldOnlyDocs = List.of(
                org.springframework.ai.document.Document.builder().id("f1").text("int x;").metadata(Map.of("type", "FIELD")).build()
        );
        assertEquals(List.of("f1"),
                com.shravan.astra.service.retrieval.RetrievalStrategySelector.extractSeedIds(fieldOnlyDocs));
    }

    @Test
    @DisplayName("(c)(d) Cached and uncached SQL traversals agree identically with dominance pruning, tier-filtered degrees, hubs, and boundary cases")
    void testCachedVsUncachedParityAndBoundariesWithTierFilteredDegree() {
        List<GraphNodeRecord> allNodes = new ArrayList<>();
        allNodes.add(new GraphNodeRecord(REPO, GEN, "Hub", "Hub::CLASS", "Hub::L", null,
                "CLASS", "com.acme", "Hub", "Hub", "Hub", "Hub",
                "Hub.java", 1, 50, null, List.of(), List.of("public")));
        allNodes.add(node("A1", "Hub", "a1"));
        allNodes.add(node("A2", "Other", "a2"));
        allNodes.add(node("X", "Mid", "x"));
        allNodes.add(node("B", "Target", "b"));
        allNodes.add(node("C", "Deep", "c"));
        allNodes.add(node("Caller", "Caller", "callHub"));
        for (int i = 0; i < 12; i++) {
            String subId = String.format("Tier2Sub%02d", i);
            allNodes.add(new GraphNodeRecord(REPO, GEN, subId, subId + "::C", subId + "::L", null,
                    "CLASS", "com.acme", subId, subId, subId, subId,
                    subId + ".java", 1, 10, "Hub", List.of(), List.of("public")));
        }
        for (int i = 0; i < 15; i++) {
            String t3Id = String.format("Tier3Only%02d", i);
            allNodes.add(node(t3Id, t3Id, "t3"));
        }

        List<GraphEdgeRecord> allEdges = new ArrayList<>();
        allEdges.add(edge("e-hub-hub-self", "Hub", "Hub", GraphEdgeKind.CALLS, "EXACT", 1, 1.0)); // self-loop ignored
        allEdges.add(edge("e-hub-a2", "Hub", "A2", GraphEdgeKind.CALLS, "EXACT", 1, 1.0));
        allEdges.add(edge("e-hub-b-weak", "Hub", "B", GraphEdgeKind.CALLS, "EXACT", 2, 0.45));
        allEdges.add(edge("e-a2-x", "A2", "X", GraphEdgeKind.CALLS, "EXACT", 1, 1.0));
        allEdges.add(edge("e-x-b", "X", "B", GraphEdgeKind.CALLS, "EXACT", 1, 1.0));
        allEdges.add(edge("e-b-c", "B", "C", GraphEdgeKind.CALLS, "EXACT", 1, 1.0));
        allEdges.add(edge("e-caller-hub", "Caller", "Hub", GraphEdgeKind.CALLS, "EXACT", 1, 1.0));
        for (int i = 0; i < 12; i++) {
            String subId = String.format("Tier2Sub%02d", i);
            allEdges.add(edge("e-t2-" + i, subId, "Hub", GraphEdgeKind.EXTENDS, "EXACT", 2, 0.95));
        }
        for (int i = 0; i < 15; i++) {
            String t3Id = String.format("Tier3Only%02d", i);
            allEdges.add(edge("e-t3-" + i, "Hub", t3Id, GraphEdgeKind.CALLS, "HEURISTIC", 3, 0.90));
        }

        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        allNodes.forEach(n -> nodeById.put(n.nodeId(), n));

        org.springframework.jdbc.core.JdbcTemplate jdbc = mockParityJdbcTemplate(allNodes, allEdges, nodeById);
        CodeGraphStore store = new CodeGraphStore(jdbc);

        List<GraphTraversalOptions> variants = List.of(
                new GraphTraversalOptions(1, 0.85, 0.10, 2, 32, 200, 20), // maxHops=1
                new GraphTraversalOptions(2, 0.85, 0.10, 2, 32, 200, 20), // maxTier=2 (Tier 3 excluded from degree too)
                new GraphTraversalOptions(2, 0.85, 0.10, 3, 32, 200, 20), // maxTier=3 (Tier 3 changes Hub degree from 15->30)
                new GraphTraversalOptions(2, 0.85, 0.10, 2, 3, 4, 4)      // tight fanout, visited, and candidate caps
        );

        for (GraphTraversalOptions opts : variants) {
            store.clearCache();
            List<GraphTraversalHit> cached = store.traverseGeneration(
                    REPO, GEN, Set.of(), List.of("Hub"), opts, true);
            List<GraphTraversalHit> uncached = store.traverseGeneration(
                    REPO, GEN, Set.of(), List.of("Hub"), opts, false);

            assertEquals(cached, uncached, "Cached and uncached SQL traversal must match identically for " + opts);
            assertFalse(cached.isEmpty());
            assertTrue(cached.stream().noneMatch(h -> "Hub".equals(h.nodeId())), "Seed/self-loop must not appear in hits");
            assertEquals("A2", cached.get(0).nodeId(), "Direct outgoing A2 must lead over incoming Caller & Tier2Sub nodes");
        }

        // Empty seeds/symbols boundary in both cached and uncached paths
        assertTrue(store.traverseGeneration(REPO, GEN, Set.of(), List.of(), variants.get(0), true).isEmpty());
        assertTrue(store.traverseGeneration(REPO, GEN, Set.of(), List.of(), variants.get(0), false).isEmpty());
        assertTrue(store.traverseGeneration(REPO, GEN, Set.of(), List.of("MissingSymbol"), variants.get(0), true).isEmpty());
        assertTrue(store.traverseGeneration(REPO, GEN, Set.of(), List.of("MissingSymbol"), variants.get(0), false).isEmpty());
    }

    @Test
    @DisplayName("(a) HIERARCHY profile ranks outgoing and incoming IMPLEMENTS above CALLS callers on interface/class queries")
    void testHierarchyProfilePrefersImplementsOverCallsForIncomingAndOutgoing() {
        Map<String, GraphNodeRecord> nodes = new HashMap<>();
        nodes.put("GenericVisitor", new GraphNodeRecord(REPO, GEN, "GenericVisitor", "GV::I", "GV::L", null,
                "INTERFACE", "com.ast.visitor", "GenericVisitor", "GenericVisitor", "GenericVisitor", "GenericVisitor",
                "GenericVisitor.java", 1, 20, null, List.of(), List.of("public")));
        nodes.put("GenericVisitorAdapter", new GraphNodeRecord(REPO, GEN, "GenericVisitorAdapter", "GVA::C", "GVA::L", null,
                "CLASS", "com.ast.visitor", "GenericVisitorAdapter", "GenericVisitorAdapter", "GenericVisitorAdapter", "GenericVisitorAdapter",
                "GenericVisitorAdapter.java", 1, 50, null, List.of("GenericVisitor"), List.of("public")));
        nodes.put("BodyDeclaration", new GraphNodeRecord(REPO, GEN, "BodyDeclaration", "BD::C", "BD::L", null,
                "CLASS", "com.ast.body", "BodyDeclaration", "BodyDeclaration", "BodyDeclaration", "BodyDeclaration",
                "BodyDeclaration.java", 1, 50, "Node", List.of("NodeWithAnnotations"), List.of("public")));
        nodes.put("NodeWithAnnotations", new GraphNodeRecord(REPO, GEN, "NodeWithAnnotations", "NWA::I", "NWA::L", null,
                "INTERFACE", "com.ast.nodeTypes", "NodeWithAnnotations", "NodeWithAnnotations", "NodeWithAnnotations", "NodeWithAnnotations",
                "NodeWithAnnotations.java", 1, 20, null, List.of(), List.of("public")));
        nodes.put("ModifierAccept", node("ModifierAccept", "Modifier", "accept"));
        nodes.put("BodyHelper", node("BodyHelper", "BodyDeclaration", "checkHelper"));

        List<GraphEdgeRecord> edges = List.of(
                // Incoming IMPLEMENTS vs higher-base-weight incoming CALLS on GenericVisitor (Q30 pattern)
                edge("e-gva-impl", "GenericVisitorAdapter", "GenericVisitor", GraphEdgeKind.IMPLEMENTS, "EXACT", 1, 0.95),
                edge("e-mod-call", "ModifierAccept", "GenericVisitor", GraphEdgeKind.CALLS, "EXACT", 1, 1.00),
                // Outgoing IMPLEMENTS vs higher-base-weight outgoing CALLS on BodyDeclaration (Q29 pattern)
                edge("e-bd-impl", "BodyDeclaration", "NodeWithAnnotations", GraphEdgeKind.IMPLEMENTS, "EXACT", 1, 0.95),
                edge("e-bd-call", "BodyDeclaration", "BodyHelper", GraphEdgeKind.CALLS, "EXACT", 1, 1.00)
        );

        // Baseline BALANCED lets incoming CALLS (0.55) beat incoming IMPLEMENTS (0.35), and outgoing CALLS (1.0) beat outgoing IMPLEMENTS (0.95)
        GraphTraversalOptions balancedOpts = new GraphTraversalOptions(1, 0.85, 0.15, 2, 10, 20, 10, EdgeTraversalProfile.BALANCED);
        assertEquals(List.of("ModifierAccept", "GenericVisitorAdapter"),
                traverse(nodes, edges, Set.of("GenericVisitor"), balancedOpts).stream().map(GraphTraversalHit::nodeId).toList());
        assertEquals(List.of("BodyHelper", "NodeWithAnnotations"),
                traverse(nodes, edges, Set.of("BodyDeclaration"), balancedOpts).stream().map(GraphTraversalHit::nodeId).toList());

        // HIERARCHY profile lifts both incoming IMPLEMENTS and outgoing IMPLEMENTS strictly above CALLS
        GraphTraversalOptions hierarchyOpts = balancedOpts.withProfile(EdgeTraversalProfile.HIERARCHY);
        assertEquals(List.of("GenericVisitorAdapter", "ModifierAccept"),
                traverse(nodes, edges, Set.of("GenericVisitor"), hierarchyOpts).stream().map(GraphTraversalHit::nodeId).toList());
        assertEquals(List.of("NodeWithAnnotations", "BodyHelper"),
                traverse(nodes, edges, Set.of("BodyDeclaration"), hierarchyOpts).stream().map(GraphTraversalHit::nodeId).toList());
    }

    @Test
    @DisplayName("(b) CALLERS profile ranks incoming CALLS/CONSTRUCTOR_CALL callers strictly above EXTENDS subclasses")
    void testCallersProfilePrefersIncomingCallersOverExtendsSubclasses() {
        Map<String, GraphNodeRecord> nodes = new HashMap<>();
        nodes.put("NodeList", new GraphNodeRecord(REPO, GEN, "NodeList", "NL::C", "NL::L", null,
                "CLASS", "com.ast", "NodeList", "NodeList", "NodeList", "NodeList",
                "NodeList.java", 1, 30, null, List.of(), List.of("public")));
        nodes.put("CallerMethod", node("CallerMethod", "CompilationUnit", "getImports"));
        nodes.put("CtorCaller", node("CtorCaller", "ParserHelper", "createList"));
        nodes.put("SubNodeList", new GraphNodeRecord(REPO, GEN, "SubNodeList", "SNL::C", "SNL::L", null,
                "CLASS", "com.ast", "SubNodeList", "SubNodeList", "SubNodeList", "SubNodeList",
                "SubNodeList.java", 1, 15, "NodeList", List.of(), List.of("public")));
        nodes.put("ParentType", new GraphNodeRecord(REPO, GEN, "ParentType", "PT::I", "PT::L", null,
                "INTERFACE", "com.ast", "ParentType", "ParentType", "ParentType", "ParentType",
                "ParentType.java", 1, 15, null, List.of(), List.of("public")));

        List<GraphEdgeRecord> edges = List.of(
                edge("e-in-call", "CallerMethod", "NodeList", GraphEdgeKind.CALLS, "EXACT", 1, 1.00),
                edge("e-in-ctor", "CtorCaller", "NodeList", GraphEdgeKind.CONSTRUCTOR_CALL, "EXACT", 1, 0.95),
                edge("e-in-ext", "SubNodeList", "NodeList", GraphEdgeKind.EXTENDS, "EXACT", 1, 0.95),
                edge("e-out-ext", "NodeList", "ParentType", GraphEdgeKind.EXTENDS, "EXACT", 1, 0.95)
        );

        GraphTraversalOptions callersOpts = new GraphTraversalOptions(1, 0.85, 0.10, 2, 10, 20, 10, EdgeTraversalProfile.CALLERS);
        List<String> callerRanked = traverse(nodes, edges, Set.of("NodeList"), callersOpts).stream()
                .map(GraphTraversalHit::nodeId).toList();
        assertEquals(List.of("CallerMethod", "CtorCaller", "ParentType", "SubNodeList"), callerRanked);
        assertTrue(callerRanked.indexOf("CallerMethod") < callerRanked.indexOf("SubNodeList"));
        assertTrue(callerRanked.indexOf("CtorCaller") < callerRanked.indexOf("SubNodeList"));
    }

    @Test
    @DisplayName("(c) WORKFLOW_FLOW follows execution call pipelines without AST EXTENDS/IMPLEMENTS subtype flood")
    void testWorkflowFlowFollowsCallsWithoutExtendsFlood() {
        Map<String, GraphNodeRecord> nodes = new HashMap<>();
        nodes.put("VoidVisitorAdapter", new GraphNodeRecord(REPO, GEN, "VoidVisitorAdapter", "VVA::C", "VVA::L", null,
                "CLASS", "com.ast.visitor", "VoidVisitorAdapter", "VoidVisitorAdapter", "VoidVisitorAdapter", "VoidVisitorAdapter",
                "VoidVisitorAdapter.java", 1, 50, null, List.of("VoidVisitor"), List.of("public", "abstract")));
        nodes.put("NodeAccept", node("NodeAccept", "Node", "accept"));
        nodes.put("CloneStep", node("CloneStep", "CloneVisitor", "visit"));
        List<GraphEdgeRecord> edges = new ArrayList<>();
        edges.add(edge("e-vva-accept", "VoidVisitorAdapter", "NodeAccept", GraphEdgeKind.INTERFACE_DISPATCH, "EXACT", 1, 1.0));
        edges.add(edge("e-accept-clone", "NodeAccept", "CloneStep", GraphEdgeKind.CALLS, "EXACT", 1, 1.0));
        for (int i = 0; i < 15; i++) {
            String subId = String.format("AstSubVisitor%02d", i);
            nodes.put(subId, new GraphNodeRecord(REPO, GEN, subId, subId + "::C", subId + "::L", null,
                    "CLASS", "com.ast.visitor", subId, subId, subId, subId,
                    subId + ".java", 1, 20, "VoidVisitorAdapter", List.of(), List.of("public")));
            edges.add(edge("e-sub-" + i, subId, "VoidVisitorAdapter", GraphEdgeKind.EXTENDS, "EXACT", 1, 0.95));
        }

        GraphTraversalOptions workflowOpts = new GraphTraversalOptions(2, 0.85, 0.25, 2, 10, 30, 10, EdgeTraversalProfile.WORKFLOW_FLOW);
        List<GraphTraversalHit> workflowHits = traverse(nodes, edges, Set.of("VoidVisitorAdapter"), workflowOpts);
        assertEquals(List.of("NodeAccept", "CloneStep"),
                workflowHits.stream().map(GraphTraversalHit::nodeId).toList(),
                "WORKFLOW_FLOW must trace execution CALLS/INTERFACE_DISPATCH pipeline and damp EXTENDS subtypes below threshold");
    }

    @Test
    @DisplayName("(d) Cached vs uncached SQL traversal parity holds across all EdgeTraversalProfile modes and query resolver")
    void testProfileParityAcrossCacheAndSqlAndQueryResolution() {
        List<GraphNodeRecord> allNodes = List.of(
                new GraphNodeRecord(REPO, GEN, "Seed", "Seed::I", "Seed::L", null,
                        "INTERFACE", "com.acme", "Seed", "Seed", "Seed", "Seed",
                        "Seed.java", 1, 30, null, List.of(), List.of("public")),
                node("ImplA", "ImplA", "ImplA"),
                node("SubB", "SubB", "SubB"),
                node("CallerC", "CallerC", "callSeed"),
                node("CalleeD", "CalleeD", "runStep"),
                node("DeepE", "DeepE", "finish")
        );
        List<GraphEdgeRecord> allEdges = List.of(
                edge("e1", "ImplA", "Seed", GraphEdgeKind.IMPLEMENTS, "EXACT", 1, 0.95),
                edge("e2", "Seed", "SubB", GraphEdgeKind.EXTENDS, "EXACT", 1, 0.95),
                edge("e3", "CallerC", "Seed", GraphEdgeKind.CALLS, "EXACT", 1, 1.00),
                edge("e4", "Seed", "CalleeD", GraphEdgeKind.CALLS, "EXACT", 1, 1.00),
                edge("e5", "CalleeD", "DeepE", GraphEdgeKind.INTERFACE_DISPATCH, "EXACT", 1, 1.00)
        );
        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        allNodes.forEach(n -> nodeById.put(n.nodeId(), n));

        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(allNodes, allEdges, nodeById));
        GraphTraversalOptions base = new GraphTraversalOptions(2, 0.85, 0.10, 2, 16, 50, 20);

        for (EdgeTraversalProfile profile : EdgeTraversalProfile.values()) {
            GraphTraversalOptions opts = base.withProfile(profile);
            store.clearCache();
            List<GraphTraversalHit> cached = store.traverseGeneration(REPO, GEN, Set.of(), List.of("Seed"), opts, true);
            List<GraphTraversalHit> uncached = store.traverseGeneration(REPO, GEN, Set.of(), List.of("Seed"), opts, false);
            assertEquals(cached, uncached, "SQL vs cache parity failed for profile " + profile);
            assertFalse(cached.isEmpty());
        }

        // Verify query/intent/seed-type profile resolution
        assertEquals(EdgeTraversalProfile.HIERARCHY,
                EdgeTraversalProfile.resolve("Which classes implement GenericVisitor?",
                        com.shravan.astra.model.retrieval.QueryIntent.RELATIONSHIP, false));
        assertEquals(EdgeTraversalProfile.HIERARCHY,
                EdgeTraversalProfile.resolve("What interfaces does BodyDeclaration implement?",
                        com.shravan.astra.model.retrieval.QueryIntent.RELATIONSHIP, false));
        assertEquals(EdgeTraversalProfile.CALLERS,
                EdgeTraversalProfile.resolve("Which classes use NodeList?",
                        com.shravan.astra.model.retrieval.QueryIntent.RELATIONSHIP, false));
        assertEquals(EdgeTraversalProfile.CALLERS,
                EdgeTraversalProfile.resolve("Which classes call ParserConfiguration?",
                        com.shravan.astra.model.retrieval.QueryIntent.RELATIONSHIP, false));
        assertEquals(EdgeTraversalProfile.WORKFLOW_FLOW,
                EdgeTraversalProfile.resolve("Trace the visitor traversal flow in VoidVisitorAdapter",
                        com.shravan.astra.model.retrieval.QueryIntent.WORKFLOW, true));
        assertEquals(EdgeTraversalProfile.WORKFLOW_FLOW,
                EdgeTraversalProfile.resolve("How does symbol solving resolve a method call expression?",
                        com.shravan.astra.model.retrieval.QueryIntent.WORKFLOW, false));
        assertEquals(EdgeTraversalProfile.HIERARCHY,
                EdgeTraversalProfile.resolve("Explain Visitable AST contract",
                        com.shravan.astra.model.retrieval.QueryIntent.DESIGN, true));
        assertEquals(EdgeTraversalProfile.BALANCED,
                EdgeTraversalProfile.resolve("Explain OrderService",
                        com.shravan.astra.model.retrieval.QueryIntent.CLASS, false));
        assertEquals(EdgeTraversalProfile.BALANCED,
                EdgeTraversalProfile.resolve("Explain findAll() method implementation",
                        com.shravan.astra.model.retrieval.QueryIntent.METHOD, false));
    }

    @Test
    @DisplayName("Damped 1-hop secondary edge families survive minScoreThreshold (0.25) while ranking strictly below primary edges")
    void testDampedOneHopSecondaryEdgesSurviveThresholdBelowPrimaryEdges() {
        List<GraphNodeRecord> allNodes = List.of(
                node("Seed", "Seed", "Seed"),
                node("ImplNode", "ImplNode", "ImplNode"),
                node("CallerNode", "CallerNode", "call"),
                node("CalleeNode", "CalleeNode", "callee"),
                node("DispatchNode", "DispatchNode", "dispatch"),
                node("SuperNode", "SuperNode", "SuperNode"),
                node("SubNode", "SubNode", "SubNode"),
                node("OverrideNode", "OverrideNode", "override")
        );
        List<GraphEdgeRecord> allEdges = List.of(
                edge("e-impl", "ImplNode", "Seed", GraphEdgeKind.IMPLEMENTS, "EXACT", 1, 0.95),
                edge("e-ext-out", "Seed", "SuperNode", GraphEdgeKind.EXTENDS, "EXACT", 1, 0.95),
                edge("e-ext-in", "SubNode", "Seed", GraphEdgeKind.EXTENDS, "EXACT", 1, 0.95),
                edge("e-call-in", "CallerNode", "Seed", GraphEdgeKind.CALLS, "EXACT", 1, 1.0),
                edge("e-call-out", "Seed", "CalleeNode", GraphEdgeKind.CALLS, "EXACT", 1, 1.0),
                edge("e-disp-out", "Seed", "DispatchNode", GraphEdgeKind.INTERFACE_DISPATCH, "EXACT", 1, 0.80),
                edge("e-ovr-in", "OverrideNode", "Seed", GraphEdgeKind.OVERRIDES, "EXACT", 1, 1.0)
        );
        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        allNodes.forEach(n -> nodeById.put(n.nodeId(), n));
        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(allNodes, allEdges, nodeById));

        // 1. HIERARCHY: primary IMPLEMENTS/EXTENDS must beat damped incoming/outgoing CALLS and INTERFACE_DISPATCH,
        // and all damped 1-hop secondary edges must survive >= 0.25.
        GraphTraversalOptions hierarchyOpts = new GraphTraversalOptions(
                1, 0.85, 0.25, 1, 16, 100, 10, EdgeTraversalProfile.HIERARCHY);
        List<GraphTraversalHit> hierarchyHits = store.traverseGeneration(
                REPO, GEN, Set.of("Seed"), List.of(), hierarchyOpts, false);
        Map<String, Double> hierarchyScores = new HashMap<>();
        hierarchyHits.forEach(h -> hierarchyScores.put(h.nodeId(), h.score()));
        assertTrue(hierarchyScores.getOrDefault("CallerNode", 0.0) >= 0.25,
                "HIERARCHY must retain damped incoming CALLS >= 0.25: " + hierarchyHits);
        assertTrue(hierarchyScores.getOrDefault("CalleeNode", 0.0) >= 0.25,
                "HIERARCHY must retain damped outgoing CALLS >= 0.25: " + hierarchyHits);
        assertTrue(hierarchyScores.getOrDefault("DispatchNode", 0.0) >= 0.25,
                "HIERARCHY must retain damped INTERFACE_DISPATCH >= 0.25: " + hierarchyHits);
        assertTrue(hierarchyScores.get("ImplNode") > hierarchyScores.get("CallerNode"),
                "Primary IMPLEMENTS must rank strictly above damped CALLS in HIERARCHY");

        // 2. CALLERS: incoming CALLS must beat damped EXTENDS/OVERRIDES, while damped edges survive >= 0.25
        GraphTraversalOptions callersOpts = new GraphTraversalOptions(
                1, 0.85, 0.25, 1, 16, 100, 10, EdgeTraversalProfile.CALLERS);
        List<GraphTraversalHit> callersHits = store.traverseGeneration(
                REPO, GEN, Set.of("Seed"), List.of(), callersOpts, false);
        Map<String, Double> callersScores = new HashMap<>();
        callersHits.forEach(h -> callersScores.put(h.nodeId(), h.score()));
        assertTrue(callersScores.getOrDefault("SuperNode", 0.0) >= 0.25,
                "CALLERS must retain damped outgoing EXTENDS >= 0.25: " + callersHits);
        assertTrue(callersScores.getOrDefault("SubNode", 0.0) >= 0.25,
                "CALLERS must retain damped incoming EXTENDS >= 0.25: " + callersHits);
        assertTrue(callersScores.getOrDefault("OverrideNode", 0.0) >= 0.25,
                "CALLERS must retain damped incoming OVERRIDES >= 0.25: " + callersHits);
        assertTrue(callersScores.get("CallerNode") > callersScores.get("SuperNode"),
                "Primary incoming CALLS must rank strictly above damped EXTENDS in CALLERS");

        // 3. WORKFLOW_FLOW: outgoing EXTENDS & incoming OVERRIDES survive >= 0.25 below outgoing CALLS,
        // while incoming EXTENDS subtypes remain suppressed below 0.25 to avoid subtype flood
        GraphTraversalOptions workflowOpts = new GraphTraversalOptions(
                1, 0.85, 0.25, 1, 16, 100, 10, EdgeTraversalProfile.WORKFLOW_FLOW);
        List<GraphTraversalHit> workflowHits = store.traverseGeneration(
                REPO, GEN, Set.of("Seed"), List.of(), workflowOpts, false);
        Map<String, Double> workflowScores = new HashMap<>();
        workflowHits.forEach(h -> workflowScores.put(h.nodeId(), h.score()));
        assertTrue(workflowScores.getOrDefault("SuperNode", 0.0) >= 0.25,
                "WORKFLOW_FLOW must retain outgoing EXTENDS >= 0.25: " + workflowHits);
        assertTrue(workflowScores.getOrDefault("OverrideNode", 0.0) >= 0.25,
                "WORKFLOW_FLOW must retain incoming OVERRIDES >= 0.25: " + workflowHits);
        assertFalse(workflowScores.containsKey("SubNode"),
                "WORKFLOW_FLOW must continue suppressing incoming EXTENDS subtype flood");
        assertTrue(workflowScores.get("CalleeNode") > workflowScores.get("SuperNode"),
                "Primary outgoing CALLS must rank strictly above outgoing EXTENDS in WORKFLOW_FLOW");
    }

    @Test
    @DisplayName("Caller/usage queries mentioning interfaces or implementations route to CALLERS and retain CALLS + INTERFACE_DISPATCH")
    void testCallerAndUsageInterfaceQueriesRetainCallsAndDispatchCandidates() {
        EdgeTraversalProfile useVisitorProfile = EdgeTraversalProfile.resolve(
                "which classes use the Visitor interface",
                com.shravan.astra.model.retrieval.QueryIntent.RELATIONSHIP, true);
        EdgeTraversalProfile callImplProfile = EdgeTraversalProfile.resolve(
                "who calls implementations of Foo",
                com.shravan.astra.model.retrieval.QueryIntent.RELATIONSHIP, true);
        assertEquals(EdgeTraversalProfile.CALLERS, useVisitorProfile);
        assertEquals(EdgeTraversalProfile.CALLERS, callImplProfile);

        List<GraphNodeRecord> allNodes = List.of(
                node("VisitorIface", "Visitor", "visit"),
                node("ClientCaller", "AstDriver", "runVisitor"),
                node("ConcreteDispatch", "PrettyVisitor", "visit")
        );
        List<GraphEdgeRecord> allEdges = List.of(
                edge("e-in-call", "ClientCaller", "VisitorIface", GraphEdgeKind.CALLS, "EXACT", 1, 1.0),
                edge("e-disp", "VisitorIface", "ConcreteDispatch", GraphEdgeKind.INTERFACE_DISPATCH, "EXACT", 1, 0.80)
        );
        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        allNodes.forEach(n -> nodeById.put(n.nodeId(), n));
        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(allNodes, allEdges, nodeById));

        GraphTraversalOptions opts = new GraphTraversalOptions(
                1, 0.85, 0.25, 1, 16, 100, 10, useVisitorProfile);
        List<GraphTraversalHit> hits = store.traverseGeneration(
                REPO, GEN, Set.of("VisitorIface"), List.of(), opts, false);

        assertTrue(hits.stream().anyMatch(h -> "ClientCaller".equals(h.nodeId())),
                "Expected incoming CALLS candidate ClientCaller to survive in CALLERS profile: " + hits);
        assertTrue(hits.stream().anyMatch(h -> "ConcreteDispatch".equals(h.nodeId())),
                "Expected INTERFACE_DISPATCH candidate ConcreteDispatch to survive in CALLERS profile: " + hits);
    }

    @Test
    @DisplayName("High-degree hub seeds retain 1-hop IMPLEMENTS/CALLS neighbors >= 0.25 while dampening ultra-hub targets below specific collaborators")
    void testHighDegreeSeedRetainsOneHopNeighborsAndDampensHubTargetsWithParity() {
        List<GraphNodeRecord> allNodes = new ArrayList<>();
        List<GraphEdgeRecord> allEdges = new ArrayList<>();
        allNodes.add(new GraphNodeRecord(REPO, GEN, "TypeSolverHub", "TS::I", "TS::L", null,
                "INTERFACE", "com.ast", "TypeSolverHub", "TypeSolverHub", "TypeSolverHub", "TypeSolverHub",
                "TypeSolverHub.java", 1, 30, null, List.of(), List.of("public")));
        allNodes.add(node("SpecificImpl", "SpecificImpl", "SpecificImpl"));
        allNodes.add(node("SpecificCollab", "SpecificCollab", "solveType"));
        allNodes.add(node("UtilsHub", "UtilsHub", "log"));

        // 110 edges out of/into TypeSolverHub -> sourceDegree = 113 (>= 93)
        allEdges.add(edge("e-spec", "SpecificImpl", "TypeSolverHub", GraphEdgeKind.IMPLEMENTS, "EXACT", 1, 0.95));
        allEdges.add(edge("e-spec-call", "TypeSolverHub", "SpecificCollab", GraphEdgeKind.CALLS, "EXACT", 1, 0.95));
        allEdges.add(edge("e-utils-from-hub", "TypeSolverHub", "UtilsHub", GraphEdgeKind.CALLS, "EXACT", 1, 0.95));
        for (int i = 0; i < 110; i++) {
            String extraId = String.format("Noise%03d", i);
            allNodes.add(node(extraId, extraId, extraId));
            allEdges.add(edge("e-noise-" + i, "TypeSolverHub", extraId, GraphEdgeKind.CALLS, "EXACT", 1, 0.45));
        }
        // Make UtilsHub an ultra-hub target (neighborDegree = 120 >> 8)
        for (int i = 0; i < 120; i++) {
            String clientId = String.format("UtilsClient%03d", i);
            allNodes.add(node(clientId, clientId, "call"));
            allEdges.add(edge("e-u-" + i, clientId, "UtilsHub", GraphEdgeKind.CALLS, "EXACT", 1, 0.90));
        }

        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        allNodes.forEach(n -> nodeById.put(n.nodeId(), n));

        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(allNodes, allEdges, nodeById));
        GraphTraversalOptions hierarchyOpts = new GraphTraversalOptions(
                1, 0.85, 0.25, 1, 16, 100, 10, EdgeTraversalProfile.HIERARCHY);

        store.clearCache();
        List<GraphTraversalHit> cached = store.traverseGeneration(
                REPO, GEN, Set.of("TypeSolverHub"), List.of(), hierarchyOpts, true);
        List<GraphTraversalHit> uncached = store.traverseGeneration(
                REPO, GEN, Set.of("TypeSolverHub"), List.of(), hierarchyOpts, false);

        assertEquals(cached, uncached, "SQL vs cache parity must hold on high-degree hub seed with neighborDegree dampening");
        assertTrue(cached.stream().anyMatch(h -> "SpecificImpl".equals(h.nodeId()) && h.score() >= 0.25),
                "High-degree seed (deg >= 113) must NOT prune 1-hop IMPLEMENTS neighbor below 0.25: " + cached);

        // Balanced CALLS from TypeSolverHub: SpecificCollab (deg=1) must beat UtilsHub (deg=121), while UtilsHub stays >= 0.25
        GraphTraversalOptions balancedOpts = new GraphTraversalOptions(
                1, 0.85, 0.25, 1, 16, 100, 10, EdgeTraversalProfile.BALANCED);
        List<GraphTraversalHit> balancedHits = store.traverseGeneration(
                REPO, GEN, Set.of("TypeSolverHub"), List.of(), balancedOpts, false);
        assertEquals("SpecificCollab", balancedHits.get(0).nodeId());
        double utilsScore = balancedHits.stream()
                .filter(h -> "UtilsHub".equals(h.nodeId()))
                .mapToDouble(GraphTraversalHit::score).findFirst().orElse(0.0);
        assertTrue(utilsScore >= 0.25 && utilsScore < 0.95 * 0.85,
                "Ultra-hub target UtilsHub must stay >= 0.25 yet be dampened below un-dampened edge: " + utilsScore);
    }

    @Test
    @DisplayName("Higher-scoring longer-hop path does not dominate shorter-hop path needed to reach maxHops target (SQL & cache parity)")
    void testShorterHopPathNotDominatedByHigherScoreLongerHopPath() {
        List<GraphNodeRecord> allNodes = List.of(
                node("S", "S", "seed"),
                node("P1", "P1", "relay"),
                node("X", "X", "pivot"),
                node("Y", "Y", "bridge"),
                node("Goal", "Goal", "target")
        );
        // S -> P1 -> X has higher score (0.95 * 0.95 * 0.85 = 0.767 at hops=2),
        // while S -> X has lower score (0.35 at hops=1) but leaves 2 hops to reach Goal via X -> Y -> Goal at maxHops=3.
        List<GraphEdgeRecord> allEdges = List.of(
                edge("e-s-p1", "S", "P1", GraphEdgeKind.CALLS, "EXACT", 1, 0.95),
                edge("e-p1-x", "P1", "X", GraphEdgeKind.CALLS, "EXACT", 1, 0.95),
                edge("e-s-x", "S", "X", GraphEdgeKind.CALLS, "EXACT", 1, 0.35),
                edge("e-x-y", "X", "Y", GraphEdgeKind.CALLS, "EXACT", 1, 0.95),
                edge("e-y-goal", "Y", "Goal", GraphEdgeKind.CALLS, "EXACT", 1, 0.95)
        );
        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        allNodes.forEach(n -> nodeById.put(n.nodeId(), n));

        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(allNodes, allEdges, nodeById));
        GraphTraversalOptions opts = new GraphTraversalOptions(
                3, 0.85, 0.05, 1, 20, 10, 10, EdgeTraversalProfile.BALANCED);

        store.clearCache();
        List<GraphTraversalHit> cached = store.traverseGeneration(
                REPO, GEN, Set.of("S"), List.of(), opts, true);
        List<GraphTraversalHit> uncached = store.traverseGeneration(
                REPO, GEN, Set.of("S"), List.of(), opts, false);

        assertEquals(cached, uncached, "SQL and cached traversal must both preserve non-dominated shorter-hop path");
        assertTrue(cached.stream().anyMatch(h -> "Goal".equals(h.nodeId()) && h.hops() == 3),
                "Shorter-hop S -> X -> Y -> Goal must survive higher-scoring S -> P1 -> X at hops=2: " + cached);
    }

    @Test
    @DisplayName("Default maxFanoutPerNode=16 and source-degree hub damping attenuates pervasive AST hub fanout")
    void testDefaultFanoutCap16AndSourceDegreeHubDampening() {
        GraphTraversalOptions defaults = GraphTraversalOptions.defaults();
        assertEquals(16, defaults.maxFanoutPerNode(), "Default maxFanoutPerNode must be tightened to 16");

        Map<String, GraphNodeRecord> nodes = new HashMap<>();
        nodes.put("HUB_NODE", node("HUB_NODE", "Node", "accept"));
        nodes.put("LEAF_CALLER", node("LEAF_CALLER", "MyParser", "parse"));
        nodes.put("FOCUSED_CALLEE", node("FOCUSED_CALLEE", "TokenStream", "next"));
        List<GraphEdgeRecord> edges = new ArrayList<>();
        edges.add(edge("e-leaf", "LEAF_CALLER", "FOCUSED_CALLEE", GraphEdgeKind.CALLS, "EXACT", 1, 1.0));
        for (int i = 0; i < 30; i++) {
            String nid = String.format("HUB_NEIGHBOR_%02d", i);
            nodes.put(nid, node(nid, "AstSub" + i, "visit"));
            edges.add(edge("e-hub-" + i, "HUB_NODE", nid, GraphEdgeKind.CALLS, "EXACT", 1, 1.0));
        }

        List<GraphTraversalHit> hits = traverse(nodes, edges, Set.of("HUB_NODE", "LEAF_CALLER"), defaults);
        long hubNeighborCount = hits.stream().filter(h -> h.nodeId().startsWith("HUB_NEIGHBOR_")).count();
        assertTrue(hubNeighborCount <= 16, "HUB_NODE fanout must be bounded by default maxFanoutPerNode=16");
        assertEquals("FOCUSED_CALLEE", hits.get(0).nodeId(),
                "Low-degree seed LEAF_CALLER -> FOCUSED_CALLEE must outrank source-degree dampened HUB_NODE neighbors");
        double hubNeighborScore = hits.stream()
                .filter(h -> h.nodeId().startsWith("HUB_NEIGHBOR_"))
                .mapToDouble(GraphTraversalHit::score)
                .findFirst().orElse(0.0);
        assertTrue(hubNeighborScore < 0.85 && hubNeighborScore >= 0.25,
                "Source-degree hub damping must attenuate HUB_NODE edge strictly below 0.85 while keeping >= 0.25: " + hubNeighborScore);
    }

    @Test
    @DisplayName("Production seeds exclude >512 high-weight test neighbors before retention cap while test-only seeds keep test traversal")
    void testProductionSeedExcludesTestNeighborsBeforeRetentionCap() {
        List<GraphNodeRecord> allNodes = new ArrayList<>();
        allNodes.add(node("PROD_SEED", "ProdService", "entry"));
        allNodes.add(node("PROD_TARGET_A", "ProdWorkerA", "stepA"));
        allNodes.add(node("PROD_TARGET_B", "ProdWorkerB", "stepB"));

        List<GraphEdgeRecord> allEdges = new ArrayList<>();
        allEdges.add(edge("e-prod-a", "PROD_SEED", "PROD_TARGET_A", GraphEdgeKind.CALLS, "EXACT", 1, 0.50));
        allEdges.add(edge("e-prod-b", "PROD_SEED", "PROD_TARGET_B", GraphEdgeKind.CALLS, "EXACT", 1, 0.45));

        for (int i = 0; i < 600; i++) {
            String tid = String.format("TEST_NEIGHBOR_%03d", i);
            allNodes.add(new GraphNodeRecord(
                    REPO, GEN, tid, tid + "::CHUNK", tid + "::LOGICAL", null,
                    "METHOD", "com.acme", "ProdServiceTest" + i, "testCase" + i, "testCase" + i + "()",
                    "testCase" + i + "()",
                    "src/test/java/com/acme/ProdServiceTest" + i + ".java",
                    1, 10, null, List.of(), List.of("public")));
            allEdges.add(edge("e-test-" + i, tid, "PROD_SEED", GraphEdgeKind.CALLS, "EXACT", 1, 1.0));
        }

        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        allNodes.forEach(n -> nodeById.put(n.nodeId(), n));

        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(allNodes, allEdges, nodeById));
        GraphTraversalOptions opts = new GraphTraversalOptions(
                1, 0.85, 0.05, 1, 16, 20, 20, EdgeTraversalProfile.BALANCED);

        store.clearCache();
        List<GraphTraversalHit> uncachedProd = store.traverseGeneration(
                REPO, GEN, Set.of("PROD_SEED"), List.of(), opts, false);
        List<GraphTraversalHit> cachedProd = store.traverseGeneration(
                REPO, GEN, Set.of("PROD_SEED"), List.of(), opts, true);

        Set<String> uncachedIds = uncachedProd.stream().map(GraphTraversalHit::nodeId).collect(java.util.stream.Collectors.toSet());
        Set<String> cachedIds = cachedProd.stream().map(GraphTraversalHit::nodeId).collect(java.util.stream.Collectors.toSet());
        assertEquals(Set.of("PROD_TARGET_A", "PROD_TARGET_B"), uncachedIds,
                "Production neighbors must not be crowded out by >512 high-weight test neighbors");
        assertEquals(cachedIds, uncachedIds);

        // When only test seeds exist, test exclusion stays inactive and traverses normally
        List<GraphTraversalHit> testOnlyHits = store.traverseGeneration(
                REPO, GEN, Set.of("TEST_NEIGHBOR_000"), List.of(), opts, false);
        assertEquals(List.of("PROD_SEED"), testOnlyHits.stream().map(GraphTraversalHit::nodeId).toList());
    }

    @Test
    void retentionUsesNeighborDegreeBeforeTruncating() {
        List<GraphNodeRecord> nodes = new ArrayList<>();
        List<GraphEdgeRecord> edges = new ArrayList<>();
        Map<String, Integer> degrees = new HashMap<>();
        nodes.add(node("SEED", "Seed", "entry"));
        nodes.add(node("TARGET", "Target", "step"));
        for (int i = 0; i < 512; i++) {
            String hub = "HUB_" + i;
            nodes.add(node(hub, "Hub" + i, "step"));
            edges.add(edge("e-hub-" + i, "SEED", hub, GraphEdgeKind.CALLS, "EXACT", 1, 1.0));
            // Model the degrees from the DB without materializing millions of unrelated edges.
            degrees.put(hub, 10_000);
        }
        edges.add(edge("e-target", "SEED", "TARGET", GraphEdgeKind.CALLS, "EXACT", 1, 0.98));
        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        nodes.forEach(n -> nodeById.put(n.nodeId(), n));
        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(nodes, edges, nodeById, degrees));
        GraphTraversalOptions opts = new GraphTraversalOptions(
                1, 0.85, 0.05, 1, 1, 20, 20, EdgeTraversalProfile.BALANCED);

        List<GraphTraversalHit> hits = store.traverseGeneration(
                REPO, GEN, Set.of("SEED"), List.of(), opts, false);
        assertEquals(List.of("TARGET"), hits.stream().map(GraphTraversalHit::nodeId).toList());
    }

    static org.springframework.jdbc.core.JdbcTemplate mockParityJdbcTemplate(
            List<GraphNodeRecord> allNodes,
            List<GraphEdgeRecord> allEdges,
            Map<String, GraphNodeRecord> nodeById) {
        return mockParityJdbcTemplate(allNodes, allEdges, nodeById, Map.of());
    }

    @SuppressWarnings("unchecked")
    private static org.springframework.jdbc.core.JdbcTemplate mockParityJdbcTemplate(
            List<GraphNodeRecord> allNodes,
            List<GraphEdgeRecord> allEdges,
            Map<String, GraphNodeRecord> nodeById,
            Map<String, Integer> degreeOverrides) {
        return new org.springframework.jdbc.core.JdbcTemplate() {
            @Override
            public void execute(String sql) {}

            @Override
            public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> rowMapper, Object... args) {
                if (sql != null && sql.contains("code_graph_generations")) {
                    return (List<T>) List.of(1);
                }
                if (sql != null && sql.contains("FROM code_graph_nodes")) {
                    List<GraphNodeRecord> sorted = new ArrayList<>(allNodes);
                    sorted.sort(Comparator.comparing(GraphNodeRecord::chunkId).thenComparing(GraphNodeRecord::nodeId));
                    return (List<T>) sorted;
                }
                if (sql != null && sql.contains("FROM code_graph_edges")) {
                    List<GraphEdgeRecord> sorted = new ArrayList<>(allEdges);
                    sorted.sort(Comparator.comparing(GraphEdgeRecord::sourceNodeId)
                            .thenComparing(GraphEdgeRecord::targetNodeId)
                            .thenComparing(e -> e.edgeKind().name())
                            .thenComparingInt(GraphEdgeRecord::callLine)
                            .thenComparingInt(GraphEdgeRecord::callColumn)
                            .thenComparing(GraphEdgeRecord::edgeId));
                    return (List<T>) sorted;
                }
                return List.of();
            }

            @Override
            public <T> List<T> query(String sql, org.springframework.jdbc.core.PreparedStatementSetter pss,
                                     org.springframework.jdbc.core.RowMapper<T> rowMapper) {
                try {
                    List<Object> params = new ArrayList<>();
                    java.sql.Connection c = org.mockito.Mockito.mock(java.sql.Connection.class);
                    org.mockito.Mockito.when(c.createArrayOf(org.mockito.ArgumentMatchers.eq("text"),
                            org.mockito.ArgumentMatchers.any(Object[].class))).thenAnswer(inv -> {
                        Object[] objs = inv.getArgument(1);
                        return new MockSqlArray(Arrays.copyOf(objs, objs.length, String[].class));
                    });
                    java.sql.PreparedStatement ps = org.mockito.Mockito.mock(java.sql.PreparedStatement.class);
                    org.mockito.Mockito.when(ps.getConnection()).thenReturn(c);
                    org.mockito.Mockito.doAnswer(inv -> { params.add(inv.getArgument(1)); return null; })
                            .when(ps).setInt(org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt());
                    org.mockito.Mockito.doAnswer(inv -> { params.add(inv.getArgument(1)); return null; })
                            .when(ps).setString(org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyString());
                    org.mockito.Mockito.doAnswer(inv -> { params.add(inv.getArgument(1)); return null; })
                            .when(ps).setArray(org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any());
                    pss.setValues(ps);

                    if (sql.contains("AND source_node_id = ANY (?)") && !sql.contains("edge_tier <= ?")) {
                        assertTrue(sql.contains("repository_id = ? AND generation_id = ?"));
                        assertEquals(REPO, params.get(0));
                        assertEquals(GEN, params.get(1));
                        Set<String> callers = Set.of(((MockSqlArray) params.get(2)).values);
                        int limit = (int) params.get(3);
                        return (List<T>) allEdges.stream()
                                .filter(e -> e.repositoryId().equals(params.get(0)) && e.generationId().equals(params.get(1))
                                        && callers.contains(e.sourceNodeId()))
                                .sorted(Comparator.comparing(GraphEdgeRecord::sourceNodeId).thenComparing(GraphEdgeRecord::edgeId))
                                .limit(limit).toList();
                    }
                    if (sql != null && sql.contains("AS neighbor_degree")) {
                        int maxTier = params.stream().filter(p -> p instanceof Integer).map(Integer.class::cast).findFirst().orElse(2);
                        Set<String> targetNodes = new HashSet<>();
                        params.stream().filter(p -> p instanceof MockSqlArray).map(MockSqlArray.class::cast)
                                .forEach(a -> targetNodes.addAll(Arrays.asList(a.values)));
                        Map<String, Set<String>> neighborsByNode = new HashMap<>();
                        for (GraphEdgeRecord e : allEdges) {
                            if (e == null || e.edgeTier() > maxTier || e.edgeWeight() <= 0.0) {
                                continue;
                            }
                            if (e.sourceNodeId() == null || e.targetNodeId() == null
                                    || e.sourceNodeId().equals(e.targetNodeId())) {
                                continue;
                            }
                            if (targetNodes.contains(e.sourceNodeId())) {
                                neighborsByNode.computeIfAbsent(e.sourceNodeId(), k -> new HashSet<>()).add(e.targetNodeId());
                            }
                            if (targetNodes.contains(e.targetNodeId())) {
                                neighborsByNode.computeIfAbsent(e.targetNodeId(), k -> new HashSet<>()).add(e.sourceNodeId());
                            }
                        }
                        List<Map.Entry<String, Integer>> rows = new ArrayList<>();
                        for (Map.Entry<String, Set<String>> e : neighborsByNode.entrySet()) {
                            rows.add(Map.entry(e.getKey(), degreeOverrides.getOrDefault(e.getKey(), e.getValue().size())));
                        }
                        return (List<T>) rows;
                    }
                    if (sql != null && sql.contains("AND edge_tier <= ?")) {
                        int maxTier = params.stream().filter(p -> p instanceof Integer).map(Integer.class::cast).findFirst().orElse(2);
                        Set<String> ids = new HashSet<>();
                        params.stream().filter(p -> p instanceof MockSqlArray).map(MockSqlArray.class::cast)
                                .forEach(a -> ids.addAll(Arrays.asList(a.values)));
                        List<GraphEdgeRecord> matched = allEdges.stream()
                                .filter(e -> e.edgeTier() <= maxTier
                                        && (ids.contains(e.sourceNodeId()) || ids.contains(e.targetNodeId())))
                                .sorted(Comparator.comparingDouble(GraphEdgeRecord::edgeWeight).reversed()
                                        .thenComparingInt(GraphEdgeRecord::edgeTier)
                                        .thenComparing(e -> e.edgeKind().name())
                                        .thenComparing(GraphEdgeRecord::edgeId))
                                .toList();
                        if (sql.contains("AND edge_id > ?")) {
                            String cursor = (String) params.get(sql.contains("UNION ALL") ? 4 : 5);
                            matched = matched.stream().filter(e -> e.edgeId().compareTo(cursor) > 0)
                                    .sorted(Comparator.comparing(GraphEdgeRecord::edgeId)).limit(512).toList();
                        }
                        return (List<T>) matched;
                    }
                    if (sql != null && sql.contains("node_id = ANY (?)")) {
                        Set<String> ids = new HashSet<>();
                        params.stream().filter(p -> p instanceof MockSqlArray).map(MockSqlArray.class::cast)
                                .forEach(a -> ids.addAll(Arrays.asList(a.values)));
                        return (List<T>) ids.stream().map(nodeById::get).filter(Objects::nonNull).toList();
                    }
                    if (sql != null && sql.contains("logical_id = ANY (?)")) {
                        Set<String> logicalIds = new HashSet<>();
                        params.stream().filter(p -> p instanceof MockSqlArray).map(MockSqlArray.class::cast)
                                .forEach(a -> logicalIds.addAll(Arrays.asList(a.values)));
                        String targetRepo = String.valueOf(params.get(0));
                        String targetGen = String.valueOf(params.get(1));
                        return (List<T>) allNodes.stream()
                                .filter(n -> targetRepo.equals(n.repositoryId()) && targetGen.equals(n.generationId())
                                        && "METHOD_FRAGMENT".equalsIgnoreCase(n.nodeType())
                                        && n.logicalId() != null && logicalIds.contains(n.logicalId()))
                                .sorted(Comparator.comparingInt(GraphNodeRecord::startLine)
                                        .thenComparing(GraphNodeRecord::chunkId)
                                        .thenComparing(GraphNodeRecord::nodeId))
                                .toList();
                    }
                    if (sql != null && sql.contains("parent_chunk_id = ANY (?)")) {
                        List<MockSqlArray> arrays = params.stream()
                                .filter(p -> p instanceof MockSqlArray).map(MockSqlArray.class::cast).toList();
                        Set<String> parents = arrays.size() > 0 ? Set.of(arrays.get(0).values) : Set.of();
                        Set<String> classes = arrays.size() > 1 ? Set.of(arrays.get(1).values) : Set.of();
                        String targetRepo = String.valueOf(params.get(0));
                        String targetGen = String.valueOf(params.get(1));
                        return (List<T>) allNodes.stream()
                                .filter(n -> targetRepo.equals(n.repositoryId()) && targetGen.equals(n.generationId())
                                        && ("METHOD".equalsIgnoreCase(n.nodeType())
                                                || "METHOD_FRAGMENT".equalsIgnoreCase(n.nodeType()))
                                        && ((n.parentChunkId() != null && parents.contains(n.parentChunkId()))
                                                || (n.className() != null && classes.contains(n.className()))))
                                .sorted(Comparator.comparing(GraphNodeRecord::chunkId).thenComparing(GraphNodeRecord::nodeId))
                                .toList();
                    }
                    if (sql != null && sql.contains("element_name = ANY (?)")) {
                        Set<String> syms = new HashSet<>();
                        params.stream().filter(p -> p instanceof MockSqlArray).map(MockSqlArray.class::cast)
                                .forEach(a -> syms.addAll(Arrays.asList(a.values)));
                        List<String> strParams = params.stream().filter(p -> p instanceof String)
                                .map(String.class::cast).toList();
                        String targetRepo = strParams.get(0);
                        String targetGen = strParams.get(1);
                        List<String> likeColumns = new ArrayList<>();
                        var likeColMatcher = java.util.regex.Pattern
                                .compile("(element_name|identity_key|class_name)\\s+LIKE\\s+\\?")
                                .matcher(sql);
                        while (likeColMatcher.find()) {
                            likeColumns.add(likeColMatcher.group(1));
                        }
                        List<String> likeValues = strParams.size() > 2
                                ? strParams.subList(2, strParams.size()) : List.of();
                        return (List<T>) allNodes.stream()
                                .filter(n -> targetRepo.equals(n.repositoryId()) && targetGen.equals(n.generationId()))
                                .filter(n -> syms.contains(n.elementName()) || syms.contains(n.className())
                                        || syms.contains(n.chunkId())
                                        || matchesAnySqlLikePredicate(n, likeColumns, likeValues))
                                .sorted(Comparator.comparing(GraphNodeRecord::chunkId).thenComparing(GraphNodeRecord::nodeId))
                                .toList();
                    }
                    return List.of();
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            }
        };
    }

    @Test
    @DisplayName("Pass 2: Path tier, separate pathConfidence, missing tier unknown, relation policy, hub anchor relaxation, seed corroboration, and cache key parity")
    void testPass2StructuredPathsRelationPolicySeedCorroborationAndCacheKeyParity() {
        List<GraphNodeRecord> allNodes = new ArrayList<>();
        allNodes.add(node("AnchorHub", "AnchorHub", "accept"));
        allNodes.add(node("Caller1", "Caller1", "runCaller1"));
        allNodes.add(node("Caller2", "Caller2", "runCaller2"));
        allNodes.add(node("CalleeOut", "CalleeOut", "finish"));
        allNodes.add(node("DispatchImpl", "DispatchImpl", "visit"));
        allNodes.add(node("Tier2Bridge", "Tier2Bridge", "bridge"));
        allNodes.add(node("MissingTierTarget", "MissingTierTarget", "mystery"));
        allNodes.add(node("OtherSeed", "OtherSeed", "sink"));
        for (int i = 0; i < 20; i++) {
            String hId = "NoiseHub_" + i;
            allNodes.add(node(hId, "NoiseHub" + i, "noisy"));
        }

        List<GraphEdgeRecord> allEdges = new ArrayList<>();
        // Directed 2-hop incoming CALLERS chain: Caller2 -> Caller1 -> AnchorHub
        allEdges.add(edge("e-in-1", "Caller1", "AnchorHub", GraphEdgeKind.CALLS, "DIRECT", 1, 0.90));
        allEdges.add(edge("e-in-2", "Caller2", "Caller1", GraphEdgeKind.CALLS, "DIRECT", 1, 0.90));
        // Mixed-tier 2-hop incoming path via Tier2Bridge (tier 2) and MissingTierTarget (tier 0 = missing/unknown)
        allEdges.add(edge("e-in-t2", "Tier2Bridge", "AnchorHub", GraphEdgeKind.CALLS, "INHERITED", 2, 0.85));
        allEdges.add(edge("e-in-missing", "MissingTierTarget", "AnchorHub", GraphEdgeKind.CALLS, "DIRECT", 0, 0.95));
        // Outgoing callee + verified INTERFACE_DISPATCH
        allEdges.add(edge("e-out-call", "AnchorHub", "CalleeOut", GraphEdgeKind.CALLS, "DIRECT", 1, 0.95));
        allEdges.add(edge("e-out-disp", "AnchorHub", "DispatchImpl", GraphEdgeKind.INTERFACE_DISPATCH, "EXACT", 1, 0.92));
        // Seed-to-seed corroboration: Caller1 -> OtherSeed (hops >= 1), self-loop/cycle blocked
        allEdges.add(edge("e-corrob", "Caller1", "OtherSeed", GraphEdgeKind.CALLS, "DIRECT", 1, 0.88));
        allEdges.add(edge("e-self-cycle", "Caller1", "AnchorHub", GraphEdgeKind.CALLS, "DIRECT", 1, 0.50));
        // Hub noise edges giving AnchorHub high degree (> 8 pivot)
        for (int i = 0; i < 20; i++) {
            allEdges.add(edge("e-noise-" + i, "AnchorHub", "NoiseHub_" + i, GraphEdgeKind.CALLS, "DIRECT", 1, 0.40));
        }

        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        allNodes.forEach(n -> nodeById.put(n.nodeId(), n));
        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(allNodes, allEdges, nodeById));

        // 1. CALLERS_INCOMING traverses directed 2-hop incoming callers (Caller1, Caller2), ignores outgoing CalleeOut,
        // and derives pathConfidence separately from direction/degree-adjusted traversal score while treating tier 0 as null.
        List<WeightedGraphSeed> weighted = List.of(
                new WeightedGraphSeed("AnchorHub", "AnchorHub", "AnchorHub", "AnchorHub", "AnchorHub",
                        WeightedGraphSeed.SeedOrigin.EXACT_QUALIFIED_DECLARATION, 0.95, true),
                new WeightedGraphSeed("OtherSeed", "OtherSeed", "OtherSeed", "OtherSeed", "OtherSeed",
                        WeightedGraphSeed.SeedOrigin.DENSE_SPARSE_CONSENSUS, 0.90, false)
        );
        GraphTraversalOptions callersOpts = new GraphTraversalOptions(
                2, 0.85, 0.15, 2, 16, 100, 20,
                EdgeTraversalProfile.CALLERS,
                EdgeTraversalProfile.TraversalRelationPolicy.CALLERS_INCOMING,
                weighted, Set.of("AnchorHub"));

        store.clearCache();
        List<GraphTraversalHit> cachedCallers = store.traverseGeneration(
                REPO, GEN, Set.of("AnchorHub", "OtherSeed"), List.of(), callersOpts, true);
        List<GraphTraversalHit> uncachedCallers = store.traverseGeneration(
                REPO, GEN, Set.of("AnchorHub", "OtherSeed"), List.of(), callersOpts, false);
        assertEquals(cachedCallers, uncachedCallers, "SQL vs cached traversal must match identically for weighted CALLERS_INCOMING");

        assertTrue(cachedCallers.stream().anyMatch(h -> "Caller1".equals(h.nodeId()) && h.hops() == 1));
        assertTrue(cachedCallers.stream().anyMatch(h -> "Caller2".equals(h.nodeId()) && h.hops() == 2));
        assertFalse(cachedCallers.stream().anyMatch(h -> "CalleeOut".equals(h.nodeId())),
                "CALLERS_INCOMING must exclude outgoing callees: " + cachedCallers);

        GraphTraversalHit t2Hit = cachedCallers.stream().filter(h -> "Tier2Bridge".equals(h.nodeId())).findFirst().orElseThrow();
        assertEquals(2, t2Hit.edgeTier(), "Tier-2 step must yield pathTier=2");
        assertTrue(t2Hit.pathConfidence() > 0.0 && t2Hit.pathConfidence() <= 1.0);
        assertEquals(t2Hit.paths().get(0).toTriplets(), t2Hit.triplets());

        GraphTraversalHit missingHit = cachedCallers.stream().filter(h -> "MissingTierTarget".equals(h.nodeId())).findFirst().orElseThrow();
        assertNull(missingHit.edgeTier(), "Missing/0 edgeTier must stay null (unknown) rather than injecting default tier");
        assertFalse(missingHit.paths().isEmpty());
        assertNull(missingHit.paths().get(0).pathTier());

        GraphTraversalHit caller = cachedCallers.stream().filter(h -> h.nodeId().equals("Caller1")).findFirst().orElseThrow();
        assertEquals(Set.of("AnchorHub", "OtherSeed"), caller.paths().stream().map(GraphPath::seedNodeId)
                .collect(java.util.stream.Collectors.toSet()));
        var terminalOptions = new GraphTraversalOptions(1, 0.85, 0.15, 2, 16, 100, 20,
                EdgeTraversalProfile.CALLERS, EdgeTraversalProfile.TraversalRelationPolicy.CALLERS_INCOMING, weighted, Set.of("AnchorHub"));
        var terminal = store.traverseGeneration(REPO, GEN, Set.of("AnchorHub", "OtherSeed"), List.of(), terminalOptions, false)
                .stream().filter(h -> h.nodeId().equals("Caller1")).findFirst().orElseThrow();
        assertEquals(Set.of("AnchorHub", "OtherSeed"), terminal.paths().stream().map(GraphPath::seedNodeId)
                .collect(java.util.stream.Collectors.toSet()));
        var firstToken = new WeightedGraphSeed("key", "a", "symbol", null, null, WeightedGraphSeed.SeedOrigin.SYMBOL_FALLBACK, 0.6, false);
        var secondToken = new WeightedGraphSeed("key", "b", "symbol", null, null, WeightedGraphSeed.SeedOrigin.SYMBOL_FALLBACK, 0.6, false);
        var thirdToken = new WeightedGraphSeed("key", "a", "different", null, null, WeightedGraphSeed.SeedOrigin.SYMBOL_FALLBACK, 0.6, false);
        assertNotEquals(firstToken.canonicalCacheToken(), secondToken.canonicalCacheToken());
        assertNotEquals(firstToken.canonicalCacheToken(), thirdToken.canonicalCacheToken());

        // 2. WORKFLOW_MIXED on the SAME (REPO, GEN) must NOT collide in traversal cache with CALLERS_INCOMING,
        // permits verified INTERFACE_DISPATCH, and attaches nonzero-length corroboration path Caller1 -> OtherSeed or AnchorHub -> ... -> OtherSeed.
        GraphTraversalOptions workflowOpts = callersOpts
                .withProfile(EdgeTraversalProfile.WORKFLOW_FLOW)
                .withRelationPolicy(EdgeTraversalProfile.TraversalRelationPolicy.WORKFLOW_MIXED);
        List<GraphTraversalHit> workflowCached = store.traverseGeneration(
                REPO, GEN, Set.of("AnchorHub", "OtherSeed"), List.of(), workflowOpts, true);
        List<GraphTraversalHit> workflowSql = store.traverseGeneration(
                REPO, GEN, Set.of("AnchorHub", "OtherSeed"), List.of(), workflowOpts, false);
        assertEquals(workflowCached, workflowSql);
        assertTrue(workflowCached.stream().anyMatch(h -> "DispatchImpl".equals(h.nodeId()) && Integer.valueOf(1).equals(h.edgeTier())),
                "WORKFLOW_MIXED must admit verified tier-1 INTERFACE_DISPATCH and invalidate traversal cache by policy");
        assertTrue(workflowCached.stream().anyMatch(h -> "OtherSeed".equals(h.nodeId()) && h.hops() >= 1 && !h.paths().isEmpty()),
                "Nonzero-length path ending at AnotherSeed must attach corroborating evidence: " + workflowCached);
        assertFalse(workflowCached.stream()
                        .filter(h -> "AnchorHub".equals(h.nodeId()))
                        .flatMap(h -> h.paths().stream())
                        .anyMatch(p -> "AnchorHub".equals(p.seedNodeId())),
                "Self-support path ending back at origin AnchorHub must never be recorded");
        // Verify AnchorHub relaxed source degree damping (Caller1 -> AnchorHub or AnchorHub -> CalleeOut > hub-dampened threshold)
        double calleeScore = workflowCached.stream().filter(h -> "CalleeOut".equals(h.nodeId()))
                .mapToDouble(GraphTraversalHit::score).findFirst().orElse(0.0);
        assertTrue(calleeScore > 0.70,
                "Explicit query anchor AnchorHub must relax source-degree damping on outgoing edge: score=" + calleeScore);
    }

    @Test
    void qualifiedSymbolResolutionRetainsOverloadAndCannotOverflowAllocatedFrontier() {
        List<GraphNodeRecord> nodes = new ArrayList<>();
        nodes.add(new GraphNodeRecord(REPO, GEN, "wrong", "wrong", "wrong", null, "METHOD", "p",
                "Parser", "parse", "parse(int)", "parse(int)", "Parser.java", 1, 5, null, List.of(), List.of()));
        nodes.add(new GraphNodeRecord(REPO, GEN, "right", "right", "right", null, "METHOD", "p",
                "Parser", "parse", "parse(String)", "parse(String)", "Parser.java", 6, 10, null, List.of(), List.of()));
        for (int i = 0; i < 20; i++) nodes.add(node("noise-" + i, "Noise", "noise"));
        var seed = new WeightedGraphSeed("symbol", null, "p.Parser.parse(String)", "p.Parser.parse(String)",
                "p.Parser", WeightedGraphSeed.SeedOrigin.SYMBOL_FALLBACK, 0.6, true);
        var options = GraphTraversalOptions.defaults().withFrontier(List.of(seed), Set.of());
        var resolved = CodeGraphStore.assembleFrontierFromCandidateNodes(Set.of("wrong"), List.of("Parser", "parse", "noise"), nodes, options);
        assertEquals(Set.of("right"), resolved.keySet());
        assertTrue(resolved.get("right").explicitAnchor());
    }

    @Test
    @DisplayName("Resolved named anchor relaxes source hub damping, distinct origin seeds survive shared bridge dominance, traversalCache respects epoch eviction, and constructor bindings keep signatures")
    void testNamedAnchorHubRelaxationOriginSeedDominanceEpochFenceAndConstructorBindings() {
        // 1. Named explicit constructor anchor (nodeId == null) resolves, relaxes source hub damping,
        //    preserves neighbor hub damping, and emits distinct constructor overload canonicalSeedKeys.
        List<GraphNodeRecord> nodes = new ArrayList<>();
        nodes.add(new GraphNodeRecord(REPO, GEN, "CtorZero", "CtorZero::C", "CtorZero::L", null,
                "CONSTRUCTOR", "com.acme", "BackupStrategy", "BackupStrategy", "BackupStrategy()", "BackupStrategy()",
                "src/main/java/com/acme/BackupStrategy.java", 1, 5, null, List.of(), List.of("public")));
        nodes.add(new GraphNodeRecord(REPO, GEN, "CtorStr", "CtorStr::C", "CtorStr::L", null,
                "CONSTRUCTOR", "com.acme", "BackupStrategy", "BackupStrategy", "BackupStrategy(java.lang.String)", "BackupStrategy(java.lang.String)",
                "src/main/java/com/acme/BackupStrategy.java", 6, 10, null, List.of(), List.of("public")));
        nodes.add(node("SeedB", "SeedB", "runB"));
        nodes.add(node("Bridge", "Bridge", "bridge"));
        nodes.add(node("SharedTarget", "SharedTarget", "target"));
        for (int i = 0; i < 16; i++) {
            nodes.add(node("HubOut_" + i, "HubOut" + i, "h" + i));
        }

        List<GraphEdgeRecord> edges = new ArrayList<>();
        // CtorZero is a hub (16 outgoing edges > HUB_DEGREE_PIVOT) with an edge to Bridge -> SharedTarget
        for (int i = 0; i < 16; i++) {
            edges.add(edge("e-hub-" + i, "CtorZero", "HubOut_" + i, GraphEdgeKind.CALLS, "DIRECT", 1, 0.50));
        }
        edges.add(edge("e-a-bridge", "CtorZero", "Bridge", GraphEdgeKind.CALLS, "DIRECT", 1, 0.90));
        edges.add(edge("e-str-bridge", "CtorStr", "Bridge", GraphEdgeKind.CALLS, "DIRECT", 1, 0.88));
        edges.add(edge("e-b-bridge", "SeedB", "Bridge", GraphEdgeKind.CALLS, "DIRECT", 1, 0.85));
        edges.add(edge("e-bridge-target", "Bridge", "SharedTarget", GraphEdgeKind.CALLS, "DIRECT", 1, 0.90));

        // Also add 16 hub edges on CtorStr so both resolved constructor overloads are hubs (degree 17 > pivot 8)
        for (int i = 0; i < 16; i++) {
            edges.add(edge("e-hub-str-" + i, "CtorStr", "HubOut_" + i, GraphEdgeKind.CALLS, "DIRECT", 1, 0.50));
        }

        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        nodes.forEach(n -> nodeById.put(n.nodeId(), n));
        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(nodes, edges, nodeById));

        List<WeightedGraphSeed> seeds = List.of(
                new WeightedGraphSeed("sym:BackupStrategy::new()", null, "BackupStrategy::new()", "BackupStrategy::new()",
                        "BackupStrategy", WeightedGraphSeed.SeedOrigin.EXACT_QUALIFIED_DECLARATION, 0.95, true),
                new WeightedGraphSeed("sym:BackupStrategy::new(java.lang.String)", null,
                        "BackupStrategy::new(java.lang.String)", "BackupStrategy::new(java.lang.String)",
                        "BackupStrategy", WeightedGraphSeed.SeedOrigin.EXACT_QUALIFIED_DECLARATION, 0.92, true),
                new WeightedGraphSeed("SeedB", "SeedB", "SeedB", "SeedB",
                        "SeedB", WeightedGraphSeed.SeedOrigin.DENSE_SPARSE_CONSENSUS, 0.85, false)
        );
        GraphTraversalOptions opts = new GraphTraversalOptions(
                2, 0.85, 0.15, 2, 16, 100, 25,
                EdgeTraversalProfile.WORKFLOW_FLOW,
                EdgeTraversalProfile.TraversalRelationPolicy.WORKFLOW_MIXED,
                seeds, Set.of());

        List<GraphTraversalHit> uncached = store.traverseGeneration(
                REPO, GEN, Set.of(), List.of("BackupStrategy::new()", "BackupStrategy::new(java.lang.String)", "SeedB"), opts, false);
        // CtorZero was a named explicit anchor (nodeId == null) with degree 17; source damping must be relaxed
        double bridgeScore = uncached.stream().filter(h -> "Bridge".equals(h.nodeId()))
                .mapToDouble(GraphTraversalHit::score).findFirst().orElse(0.0);
        List<WeightedGraphSeed> nonAnchorSeeds = seeds.stream()
                .map(s -> new WeightedGraphSeed(s.seedKey(), s.nodeId(), s.symbol(), s.targetKey(), s.ownerKey(), s.origin(), s.weight(), false))
                .toList();
        double nonAnchorBridgeScore = store.traverseGeneration(
                        REPO, GEN, Set.of(), List.of("BackupStrategy::new()", "BackupStrategy::new(java.lang.String)", "SeedB"),
                        opts.withFrontier(nonAnchorSeeds, Set.of()), false)
                .stream().filter(h -> "Bridge".equals(h.nodeId()))
                .mapToDouble(GraphTraversalHit::score).findFirst().orElse(0.0);
        assertTrue(bridgeScore > 0.70 && bridgeScore > nonAnchorBridgeScore,
                "Resolved named explicit anchor (nodeId == null) must relax source hub damping vs non-anchor ("
                        + bridgeScore + " vs " + nonAnchorBridgeScore + ")");

        // Origin-seed dominance isolation: SeedB (lower weight) must NOT be pruned by CtorZero at Bridge,
        // so SharedTarget receives independent paths from both CtorZero and SeedB.
        GraphTraversalHit sharedHit = uncached.stream().filter(h -> "SharedTarget".equals(h.nodeId()))
                .findFirst().orElseThrow();
        Set<String> originSeeds = sharedHit.paths().stream().map(GraphPath::seedNodeId)
                .collect(java.util.stream.Collectors.toSet());
        assertTrue(originSeeds.contains("CtorZero") && originSeeds.contains("SeedB"),
                "Higher-weight seed A must not dominate seed B at shared intermediate Bridge node: " + originSeeds);

        // Constructor binding preserves overload identity in canonicalSeedKey
        Set<String> canonicalKeys = sharedHit.paths().stream().map(GraphPath::canonicalSeedKey)
                .collect(java.util.stream.Collectors.toSet());
        assertTrue(canonicalKeys.contains("com.acme.BackupStrategy::new()")
                        && canonicalKeys.contains("com.acme.BackupStrategy::new(java.lang.String)"),
                "Distinct constructor overloads must preserve distinct canonicalSeedKeys: " + canonicalKeys);

        // traversalCache epoch fence check via evictCache increments epoch cleanly
        long beforeEpoch = store.getCacheEpoch(REPO);
        store.evictCache(REPO);
        assertTrue(store.getCacheEpoch(REPO) > beforeEpoch);
    }

    @Test
    @DisplayName("IMPLEMENTATIONS_OUTGOING traverses intermediate EXTENDS superclass edges to reach implemented interfaces")
    void testImplementationsOutgoingTraversesIntermediateSuperclass() {
        GraphNodeRecord foo = new GraphNodeRecord(REPO, GEN, "Foo", "Foo::C", "Foo::L", null,
                "CLASS", "com.acme", "Foo", "Foo", "Foo", "Foo",
                "src/main/java/com/acme/Foo.java", 1, 10, null, List.of(), List.of("public"));
        GraphNodeRecord base = new GraphNodeRecord(REPO, GEN, "Base", "Base::C", "Base::L", null,
                "CLASS", "com.acme", "Base", "Base", "Base", "Base",
                "src/main/java/com/acme/Base.java", 1, 10, null, List.of(), List.of("public"));
        GraphNodeRecord bar = new GraphNodeRecord(REPO, GEN, "Bar", "Bar::C", "Bar::L", null,
                "INTERFACE", "com.acme", "Bar", "Bar", "Bar", "Bar",
                "src/main/java/com/acme/Bar.java", 1, 10, null, List.of(), List.of("public"));
        List<GraphNodeRecord> nodes = List.of(foo, base, bar);
        List<GraphEdgeRecord> edges = List.of(
                edge("e-ext", "Foo", "Base", GraphEdgeKind.EXTENDS, "DIRECT", 1, 0.90),
                edge("e-impl", "Base", "Bar", GraphEdgeKind.IMPLEMENTS, "DIRECT", 1, 0.95)
        );
        Map<String, GraphNodeRecord> nodeById = Map.of("Foo", foo, "Base", base, "Bar", bar);
        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(nodes, edges, nodeById));
        var opts = GraphTraversalOptions.defaults()
                .withProfile(EdgeTraversalProfile.HIERARCHY)
                .withRelationPolicy(EdgeTraversalProfile.TraversalRelationPolicy.IMPLEMENTATIONS_OUTGOING);

        List<GraphTraversalHit> hits = store.traverseGeneration(REPO, GEN, Set.of("Foo"), List.of(), opts, false);
        assertTrue(hits.stream().anyMatch(h -> "Bar".equals(h.nodeId()) && h.hops() == 2),
                "IMPLEMENTATIONS_OUTGOING must preserve EXTENDS traversal so Base leads to Bar: " + hits);
    }

    @Test
    @DisplayName("Snapshot and SQL fallback preserve identical depth-diverse candidate cutoff when 1-hop hits exceed maxCandidates")
    void testDepthDiverseCutoffParityBetweenSnapshotAndSqlFallback() {
        List<GraphNodeRecord> nodes = new java.util.ArrayList<>();
        Map<String, GraphNodeRecord> nodeById = new java.util.LinkedHashMap<>();
        List<GraphEdgeRecord> edges = new java.util.ArrayList<>();

        GraphNodeRecord seed = new GraphNodeRecord(REPO, GEN, "Seed", "Seed::M", "Seed::L", null,
                "METHOD", "com.acme", "App", "seed", "seed()", "seed()",
                "src/main/java/com/acme/App.java", 1, 10, null, List.of(), List.of("public"));
        nodes.add(seed);
        nodeById.put(seed.nodeId(), seed);

        for (int i = 1; i <= 8; i++) {
            String id = "H1_" + i;
            GraphNodeRecord n = new GraphNodeRecord(REPO, GEN, id, id + "::M", id + "::L", null,
                    "METHOD", "com.acme", "Service" + i, "step" + i, "step" + i + "()", "step" + i + "()",
                    "src/main/java/com/acme/Service" + i + ".java", 1, 10, null, List.of(), List.of("public"));
            nodes.add(n);
            nodeById.put(id, n);
            edges.add(edge("e1_" + i, "Seed", id, GraphEdgeKind.CALLS, "DIRECT", 1, 0.99 - i * 0.01));
        }
        for (int i = 1; i <= 2; i++) {
            String id = "H2_" + i;
            GraphNodeRecord n = new GraphNodeRecord(REPO, GEN, id, id + "::M", id + "::L", null,
                    "METHOD", "com.acme", "Leaf" + i, "deep" + i, "deep" + i + "()", "deep" + i + "()",
                    "src/main/java/com/acme/Leaf" + i + ".java", 1, 10, null, List.of(), List.of("public"));
            nodes.add(n);
            nodeById.put(id, n);
            edges.add(edge("e2_" + i, "H1_1", id, GraphEdgeKind.CALLS, "DIRECT", 1, 0.70 - i * 0.05));
        }

        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(nodes, edges, nodeById));
        var opts = new GraphTraversalOptions(2, 0.85, 0.10, 2, 16, 20, 6);
        assertNotNull(store.getOrLoadSnapshot(REPO, GEN));
        assertTrue(store.hasCachedSnapshot(REPO, GEN));
        List<GraphTraversalHit> snapshotHits = store.traverseGeneration(REPO, GEN, Set.of("Seed"), List.of(), opts, true);
        List<GraphTraversalHit> sqlHits = store.traverseGeneration(REPO, GEN, Set.of("Seed"), List.of(), opts, false);

        assertEquals(snapshotHits, sqlHits, "Snapshot and SQL fallback must produce identical depth-diverse hits");
        assertEquals(6, snapshotHits.size());
        Set<String> ids = snapshotHits.stream().map(GraphTraversalHit::nodeId).collect(java.util.stream.Collectors.toSet());
        assertTrue(ids.contains("H1_1") && ids.contains("H1_2") && ids.contains("H1_3") && ids.contains("H1_4"),
                "Top 1-hop hits must remain protected: " + ids);
        assertTrue(ids.contains("H2_1") && ids.contains("H2_2"),
                "Valid 2-hop hits must survive cutoff in both snapshot and SQL fallback: " + ids);
    }

    private record MockSqlArray(String[] values) implements java.sql.Array {
        @Override public String getBaseTypeName() { return "text"; }
        @Override public int getBaseType() { return java.sql.Types.VARCHAR; }
        @Override public Object getArray() { return values; }
        @Override public Object getArray(Map<String, Class<?>> map) { return values; }
        @Override public Object getArray(long index, int count) { return values; }
        @Override public Object getArray(long index, int count, Map<String, Class<?>> map) { return values; }
        @Override public java.sql.ResultSet getResultSet() { return null; }
        @Override public java.sql.ResultSet getResultSet(Map<String, Class<?>> map) { return null; }
        @Override public java.sql.ResultSet getResultSet(long index, int count) { return null; }
        @Override public java.sql.ResultSet getResultSet(long index, int count, Map<String, Class<?>> map) { return null; }
        @Override public void free() {}
    }

    @Test
    void dispatchCountsRequireCompleteOutgoingSitesBeforeTestFiltering() {
        var nodes = Map.of("S", node("S", "Caller", "go"), "A", node("A", "Prod", "go"),
                "B", testImplementation("B"), "C", testImplementation("C"),
                "D", node("D", "Second", "go"));
        List<CodeGraphStore.IncidentEdge> outgoing = new ArrayList<>();
        for (String id : List.of("A", "B", "C", "D")) {
            int line = id.equals("D") ? 20 : 10;
            var edge = new GraphEdgeRecord(REPO, GEN, id, "S", id, GraphEdgeKind.INTERFACE_DISPATCH,
                    "FAN_OUT", "S", id, "Caller.java", line, 1, "Target", "go()", null, 2, 0.9);
            outgoing.add(new CodeGraphStore.IncidentEdge(id, edge));
        }
        var options = new GraphTraversalOptions(1, 0.85, 0.01, 2, 10, 50, 20);
        var frontier = Map.of("S", new CodeGraphStore.WeightedSeedState("S", 1.0, "EXPLICIT", true));
        var tests = Map.of("B", true, "C", true, "S", false);
        var snapshot = CodeGraphStore.runBoundedTraversal(GEN, nodes, Map.of("S", outgoing),
                frontier, options, null, tests);
        assertEquals(3, snapshot.stream().filter(h -> h.nodeId().equals("A")).findFirst().orElseThrow()
                .paths().getFirst().steps().getFirst().dispatchFanOutCount());
        assertEquals(1, snapshot.stream().filter(h -> h.nodeId().equals("D")).findFirst().orElseThrow()
                .paths().getFirst().steps().getFirst().dispatchFanOutCount());
        var edges = new ArrayList<>(outgoing.stream().map(CodeGraphStore.IncidentEdge::edge).toList());
        var broadStore = new CodeGraphStore(mockParityJdbcTemplate(List.copyOf(nodes.values()), List.copyOf(edges), nodes));
        assertNotNull(broadStore.getOrLoadSnapshot(REPO, GEN));
        for (boolean cached : List.of(true, false)) {
            var hits = broadStore.traverseGeneration(REPO, GEN, Set.of("S"), List.of(), options, cached);
            assertEquals(Set.of("A", "D"), hits.stream().map(GraphTraversalHit::nodeId).collect(java.util.stream.Collectors.toSet()));
            assertEquals(3, hits.stream().filter(hit -> hit.nodeId().equals("A")).findFirst().orElseThrow()
                    .paths().getFirst().steps().getFirst().dispatchFanOutCount());
        }

        edges.add(new GraphEdgeRecord(REPO, GEN, "self", "S", "S", GraphEdgeKind.INTERFACE_DISPATCH,
                "FAN_OUT", "S", "S", "Caller.java", 10, 1, "Target", "go()", null, 2, 0.9));
        var store = new CodeGraphStore(mockParityJdbcTemplate(List.copyOf(nodes.values()), edges, nodes));
        var loaded = store.getOrLoadSnapshot(REPO, GEN);
        assertNotNull(loaded);
        assertTrue(loaded.incidentEdgesByNode().get("S").stream().noneMatch(e -> e.neighborNodeId().equals("S")));
        var cached = store.traverseGeneration(REPO, GEN, Set.of("S"), List.of(), options, true);
        assertEquals(4, cached.stream().filter(h -> h.nodeId().equals("A")).findFirst().orElseThrow()
                .paths().getFirst().steps().getFirst().dispatchFanOutCount());
        assertEquals(1, cached.stream().filter(h -> h.nodeId().equals("D")).findFirst().orElseThrow()
                .paths().getFirst().steps().getFirst().dispatchFanOutCount());
        var sql = store.traverseGeneration(REPO, GEN, Set.of("S"), List.of(), options, false);
        assertEquals(cached, sql);
    }

    private static GraphNodeRecord testImplementation(String id) {
        return new GraphNodeRecord(REPO, GEN, id, id + "::CHUNK", id + "::LOGICAL", null,
                "METHOD", "com.acme", id, "go", "go()", "go()", "src/test/java/" + id + ".java",
                1, 2, null, List.of(), List.of("public"));
    }

    private static GraphEdgeRecord invocation(String target, GraphEdgeKind kind, String mode,
                                              int column, String member) {
        return new GraphEdgeRecord(REPO, GEN, mode + target, "caller", target, kind, mode,
                "caller::CHUNK", target + "::CHUNK", "Caller.java", 15, column, target, member, null);
    }

    @Test
    void incomingSqlStepHydratesTheUnvisitedDeclarationAndFailsClosedOnTruncation() {
        var nodes = Map.of("caller", node("caller", "Caller", "run"), "A", node("A", "First", "go"),
                "B", node("B", "Second", "go"), "base", node("base", "Interface", "go"));
        var edges = List.of(
                invocation("A", GraphEdgeKind.INTERFACE_DISPATCH, "FAN_OUT", 5, "go()"),
                invocation("B", GraphEdgeKind.INTERFACE_DISPATCH, "FAN_OUT", 5, "go()"),
                invocation("base", GraphEdgeKind.INTERFACE_DISPATCH, "INTERFACE_DISPATCH", 5, "go()"));
        var jdbc = mockParityJdbcTemplate(List.copyOf(nodes.values()), edges, nodes);
        var store = new CodeGraphStore(jdbc);
        var options = new GraphTraversalOptions(1, 0.85, 0.01, 2, 12, 50, 20);
        // Incoming adjacency sees only caller -> A. Without the base node's metadata
        // the implicit interface declaration would be counted as a third implementation.
        assertNotNull(store.getOrLoadSnapshot(REPO, GEN));
        var cached = store.traverseGeneration(REPO, GEN, Set.of("A"), List.of(), options, true);
        var sql = store.traverseGeneration(REPO, GEN, Set.of("A"), List.of(), options, false);
        assertEquals(List.of("caller"), sql.stream().map(GraphTraversalHit::nodeId).toList());
        assertEquals(2, sql.getFirst().paths().getFirst().steps().getFirst().dispatchFanOutCount());
        assertEquals(cached, sql);

        jdbc.setMaxRows(2);
        var truncated = store.traverseGeneration(REPO, GEN, Set.of("A"), List.of(), options, false);
        assertEquals(List.of("caller"), truncated.stream().map(GraphTraversalHit::nodeId).toList());
        assertNull(truncated.getFirst().paths().getFirst().steps().getFirst().dispatchFanOutCount());
    }

    private static void assertDispatchCount(int expected, GraphEdgeKind kind, String declarationMode,
                                            List<String> modifiers, int implementations) {
        var nodes = new HashMap<String, GraphNodeRecord>();
        nodes.put("caller", node("caller", "Caller", "run"));
        nodes.put("base", new GraphNodeRecord(REPO, GEN, "base", "base::CHUNK", "base::LOGICAL", null,
                "METHOD", "com.acme", "Base", "go", "go()", "go()", "Base.java", 1, 2, null, List.of(), modifiers));
        List<GraphEdgeRecord> edges = new ArrayList<>();
        edges.add(invocation("base", kind, declarationMode, 5, "go()"));
        String mode = kind == GraphEdgeKind.CALLS ? "OVERRIDE_FAN_OUT" : "FAN_OUT";
        for (String id : List.of("A", "B").subList(0, implementations)) {
            nodes.put(id, node(id, id, "go"));
            edges.add(invocation(id, kind, mode, 5, "go()"));
        }
        // Same line, same member at another column, and colliding coordinates with other callables.
        nodes.put("helper", node("helper", "Helper", "log"));
        nodes.put("other", node("other", "Other", "go"));
        nodes.put("overload", node("overload", "Other", "go"));
        edges.add(invocation("helper", GraphEdgeKind.CALLS, "DIRECT", 5, "log()"));
        edges.add(invocation("other", GraphEdgeKind.CALLS, "DIRECT", 18, "go()"));
        edges.add(invocation("overload", GraphEdgeKind.CALLS, "OVERLOAD", 5, "go(int)"));
        var store = new CodeGraphStore(mockParityJdbcTemplate(List.copyOf(nodes.values()), edges, nodes));
        assertNotNull(store.getOrLoadSnapshot(REPO, GEN));
        var options = new GraphTraversalOptions(1, 0.85, 0.01, 2, 12, 50, 20);
        for (boolean cached : List.of(true, false)) {
            var hits = store.traverseGeneration(REPO, GEN, Set.of("caller"), List.of(), options, cached);
            for (String id : List.of("A", "B").subList(0, implementations)) {
                var step = hits.stream().filter(hit -> hit.nodeId().equals(id)).findFirst().orElseThrow()
                        .paths().getFirst().steps().getFirst();
                assertEquals(mode, step.resolutionMode());
                assertEquals(expected, step.dispatchFanOutCount());
            }
        }
    }

    @Test
    void concreteBaseAndTwoOverridesExceedConstrainedDispatchLimit() {
        assertDispatchCount(3, GraphEdgeKind.CALLS, "DIRECT", List.of("public"), 2);
    }

    @Test
    void singleOverrideSharesOnlyItsOwnDeclarationAcrossModes() {
        assertDispatchCount(2, GraphEdgeKind.CALLS, "DIRECT", List.of("public"), 1);
        assertDispatchCount(2, GraphEdgeKind.CALLS, "INHERITED", List.of("public"), 1);
    }

    @Test
    void abstractDeclarationsDoNotAddImplementationsButDefaultsDo() {
        assertDispatchCount(2, GraphEdgeKind.CALLS, "DIRECT", List.of("abstract"), 2);
        assertDispatchCount(2, GraphEdgeKind.INTERFACE_DISPATCH, "INTERFACE_DISPATCH", List.of(), 2);
        assertDispatchCount(3, GraphEdgeKind.INTERFACE_DISPATCH, "INTERFACE_DISPATCH", List.of("default"), 2);
    }

    @Test
    @DisplayName("Nested enclosing types isolate Alpha$Builder, Beta$Builder, and legacy chunk-backed nodes across snapshot and SQL")
    void nestedEnclosingTypesIsolateSeedsBindingsLabelsAndLegacyNodes() {
        List<GraphNodeRecord> allNodes = List.of(
                new GraphNodeRecord(REPO, GEN, "n-alpha-type", "com.acme.Alpha.Builder::CLASS",
                        "com.acme.Alpha.Builder::CLASS", "com.acme.Alpha::CLASS",
                        "CLASS", "com.acme", "Alpha$Builder", "Builder", null, null,
                        "src/main/java/com/acme/Alpha.java", 2, 20, null, List.of(), List.of("public")),
                new GraphNodeRecord(REPO, GEN, "n-alpha-caller", "com.acme.Alpha.Builder::METHOD::caller()",
                        "com.acme.Alpha.Builder::METHOD::caller()", "com.acme.Alpha.Builder::CLASS",
                        "METHOD", "com.acme", "Alpha$Builder", "caller", "void caller()", "caller()",
                        "src/main/java/com/acme/Alpha.java", 5, 10, null, List.of(), List.of("public")),
                new GraphNodeRecord(REPO, GEN, "n-alpha-target", "com.acme.AlphaTarget::METHOD::hit()",
                        "com.acme.AlphaTarget::METHOD::hit()", "com.acme.AlphaTarget::CLASS",
                        "METHOD", "com.acme", "AlphaTarget", "hit", "void hit()", "hit()",
                        "src/main/java/com/acme/AlphaTarget.java", 1, 5, null, List.of(), List.of("public")),
                new GraphNodeRecord(REPO, GEN, "n-beta-type", "com.acme.Beta.Builder::CLASS",
                        "com.acme.Beta.Builder::CLASS", "com.acme.Beta::CLASS",
                        "CLASS", "com.acme", "Beta$Builder", "Builder", null, null,
                        "src/main/java/com/acme/Beta.java", 2, 20, null, List.of(), List.of("public")),
                new GraphNodeRecord(REPO, GEN, "n-beta-caller", "com.acme.Beta.Builder::METHOD::caller()",
                        "com.acme.Beta.Builder::METHOD::caller()", "com.acme.Beta.Builder::CLASS",
                        "METHOD", "com.acme", "Beta$Builder", "caller", "void caller()", "caller()",
                        "src/main/java/com/acme/Beta.java", 5, 10, null, List.of(), List.of("public")),
                new GraphNodeRecord(REPO, GEN, "n-beta-target", "com.acme.BetaTarget::METHOD::miss()",
                        "com.acme.BetaTarget::METHOD::miss()", "com.acme.BetaTarget::CLASS",
                        "METHOD", "com.acme", "BetaTarget", "miss", "void miss()", "miss()",
                        "src/main/java/com/acme/BetaTarget.java", 1, 5, null, List.of(), List.of("public")),
                // Legacy persisted node carrying only simple leaf className="Entry" while chunkId holds full chain
                new GraphNodeRecord(REPO, GEN, "n-legacy-outer-entry", "com.acme.Outer.Entry::CLASS",
                        "com.acme.Outer.Entry::CLASS", "com.acme.Outer::CLASS",
                        "CLASS", "com.acme", "Entry", "Entry", null, null,
                        "src/main/java/com/acme/Outer.java", 3, 15, null, List.of(), List.of("public")),
                new GraphNodeRecord(REPO, GEN, "n-legacy-other-entry", "com.acme.Other.Entry::CLASS",
                        "com.acme.Other.Entry::CLASS", "com.acme.Other::CLASS",
                        "CLASS", "com.acme", "Entry", "Entry", null, null,
                        "src/main/java/com/acme/Other.java", 3, 15, null, List.of(), List.of("public")),
                new GraphNodeRecord(REPO, GEN, "n-outer-entry-user", "com.acme.OuterEntryUser::CLASS",
                        "com.acme.OuterEntryUser::CLASS", null,
                        "CLASS", "com.acme", "OuterEntryUser", "OuterEntryUser", null, null,
                        "src/main/java/com/acme/OuterEntryUser.java", 1, 5, null, List.of(), List.of("public")),
                new GraphNodeRecord(REPO, GEN, "n-other-entry-user", "com.acme.OtherEntryUser::CLASS",
                        "com.acme.OtherEntryUser::CLASS", null,
                        "CLASS", "com.acme", "OtherEntryUser", "OtherEntryUser", null, null,
                        "src/main/java/com/acme/OtherEntryUser.java", 1, 5, null, List.of(), List.of("public"))
        );
        List<GraphEdgeRecord> allEdges = List.of(
                new GraphEdgeRecord(REPO, GEN, "e-alpha", "n-alpha-caller", "n-alpha-target",
                        GraphEdgeKind.CALLS, "DIRECT", "com.acme.Alpha.Builder::METHOD::caller()",
                        "com.acme.AlphaTarget::METHOD::hit()", "Alpha.java", 6, 1, "AlphaTarget", "hit()", null, 1, 0.95),
                new GraphEdgeRecord(REPO, GEN, "e-beta", "n-beta-caller", "n-beta-target",
                        GraphEdgeKind.CALLS, "DIRECT", "com.acme.Beta.Builder::METHOD::caller()",
                        "com.acme.BetaTarget::METHOD::miss()", "Beta.java", 6, 1, "BetaTarget", "miss()", null, 1, 0.95),
                new GraphEdgeRecord(REPO, GEN, "e-legacy-outer", "n-outer-entry-user", "n-legacy-outer-entry",
                        GraphEdgeKind.EXTENDS, "EXACT", "com.acme.OuterEntryUser::CLASS",
                        "com.acme.Outer.Entry::CLASS", "OuterEntryUser.java", 1, 1, "Entry", "Entry", null, 1, 0.95),
                new GraphEdgeRecord(REPO, GEN, "e-legacy-other", "n-other-entry-user", "n-legacy-other-entry",
                        GraphEdgeKind.EXTENDS, "EXACT", "com.acme.OtherEntryUser::CLASS",
                        "com.acme.Other.Entry::CLASS", "OtherEntryUser.java", 1, 1, "Entry", "Entry", null, 1, 0.95)
        );
        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        allNodes.forEach(n -> nodeById.put(n.nodeId(), n));
        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(allNodes, allEdges, nodeById));
        assertNotNull(store.getOrLoadSnapshot(REPO, GEN));

        for (String alphaQuerySym : List.of("Alpha$Builder", "Alpha.Builder", "com.acme.Alpha$Builder")) {
            List<WeightedGraphSeed> seeds = List.of(new WeightedGraphSeed(
                    "sym:" + alphaQuerySym, null, alphaQuerySym, alphaQuerySym, alphaQuerySym,
                    WeightedGraphSeed.SeedOrigin.SYMBOL_FALLBACK, 0.85, true));
            GraphTraversalOptions wfOpts = new GraphTraversalOptions(
                    2, 0.85, 0.10, 2, 10, 50, 20,
                    EdgeTraversalProfile.WORKFLOW_FLOW,
                    EdgeTraversalProfile.TraversalRelationPolicy.WORKFLOW_MIXED,
                    seeds, Set.of());
            List<GraphTraversalHit> cached = store.traverseGeneration(
                    REPO, GEN, Set.of(), List.of(alphaQuerySym), wfOpts, true);
            List<GraphTraversalHit> sql = store.traverseGeneration(
                    REPO, GEN, Set.of(), List.of(alphaQuerySym), wfOpts, false);
            assertEquals(cached, sql, "Snapshot vs SQL must match for " + alphaQuerySym);
            assertTrue(cached.stream().anyMatch(h -> "n-alpha-target".equals(h.nodeId())),
                    "Must traverse Alpha$Builder owned entry method for " + alphaQuerySym + ": " + cached);
            assertFalse(cached.stream().anyMatch(h -> "n-beta-target".equals(h.nodeId()) || "n-beta-caller".equals(h.nodeId())),
                    "Alpha$Builder query must never cross-bind Beta$Builder: " + cached);
            var targetStep = cached.stream().filter(h -> "n-alpha-target".equals(h.nodeId()))
                    .findFirst().orElseThrow().paths().getFirst().steps().getFirst();
            assertEquals("Alpha$Builder.caller", targetStep.sourceLabel());
            assertEquals("com.acme.Alpha$Builder.caller()", targetStep.targetBinding().isEmpty() ? "" : targetStep.sourceBinding());
        }

        // Legacy outer.inner isolation across snapshot and SQL without WeightedGraphSeed
        GraphTraversalOptions hierOpts = new GraphTraversalOptions(
                1, 0.85, 0.10, 2, 10, 50, 20, EdgeTraversalProfile.HIERARCHY)
                .withRelationPolicy(EdgeTraversalProfile.TraversalRelationPolicy.IMPLEMENTATIONS_INCOMING);
        List<GraphTraversalHit> legacyCached = store.traverseGeneration(
                REPO, GEN, Set.of(), List.of("Outer$Entry"), hierOpts, true);
        List<GraphTraversalHit> legacySql = store.traverseGeneration(
                REPO, GEN, Set.of(), List.of("Outer$Entry"), hierOpts, false);
        assertEquals(legacyCached, legacySql);
        assertEquals(List.of("n-outer-entry-user"), legacyCached.stream().map(GraphTraversalHit::nodeId).toList());
        var legacyStep = legacyCached.getFirst().paths().getFirst().steps().getFirst();
        assertEquals("Outer$Entry", legacyStep.targetLabel());
        assertEquals("com.acme.Outer$Entry", legacyStep.targetBinding());
    }

    @Test
    @DisplayName("Fragmented callable continuity traverses across fragments, preserves DispatchCounts and overloads, and matches SQL vs snapshot")
    void fragmentedMethodsBridgeMultiHopWithoutOverloadBleedOrDispatchDrift() {
        GraphNodeRecord caller = node("root-caller", "Caller", "run");
        GraphNodeRecord frag0 = new GraphNodeRecord(
                REPO, GEN, "frag-int-0", "com.acme.Worker::METHOD_FRAGMENT::METHOD::work(int)#fragment0",
                "com.acme.Worker::METHOD::work(int)", "com.acme.Worker::CLASS",
                "METHOD_FRAGMENT", "com.acme", "Worker", "work#fragment0", "void work(int)", "work(int)",
                "src/main/java/com/acme/Worker.java", 10, 30, null, List.of(), List.of("public"));
        GraphNodeRecord frag1 = new GraphNodeRecord(
                REPO, GEN, "frag-int-1", "com.acme.Worker::METHOD_FRAGMENT::METHOD::work(int)#fragment1",
                "com.acme.Worker::METHOD::work(int)", "com.acme.Worker::CLASS",
                "METHOD_FRAGMENT", "com.acme", "Worker", "work#fragment1", "void work(int)", "work(int)",
                "src/main/java/com/acme/Worker.java", 31, 60, null, List.of(), List.of("public"));
        GraphNodeRecord overloadStr = new GraphNodeRecord(
                REPO, GEN, "frag-str-0", "com.acme.Worker::METHOD_FRAGMENT::METHOD::work(String)#fragment0",
                "com.acme.Worker::METHOD::work(String)", "com.acme.Worker::CLASS",
                "METHOD_FRAGMENT", "com.acme", "Worker", "work#fragment0", "void work(String)", "work(String)",
                "src/main/java/com/acme/Worker.java", 65, 90, null, List.of(), List.of("public"));
        GraphNodeRecord implA = node("impl-a", "HandlerA", "handle");
        GraphNodeRecord implB = node("impl-b", "HandlerB", "handle");
        GraphNodeRecord wrong = node("wrong-target", "Wrong", "fail");

        List<GraphNodeRecord> allNodes = List.of(caller, frag0, frag1, overloadStr, implA, implB, wrong);
        List<GraphEdgeRecord> allEdges = List.of(
                new GraphEdgeRecord(REPO, GEN, "e-call-frag0", "root-caller", "frag-int-0",
                        GraphEdgeKind.CALLS, "DIRECT", caller.chunkId(), frag0.chunkId(),
                        "Caller.java", 5, 1, "Worker", "work(int)", null, 1, 0.95),
                new GraphEdgeRecord(REPO, GEN, "e-frag1-a", "frag-int-1", "impl-a",
                        GraphEdgeKind.INTERFACE_DISPATCH, "FAN_OUT", frag1.chunkId(), implA.chunkId(),
                        "Worker.java", 45, 5, "Handler", "handle()", null, 2, 0.85),
                new GraphEdgeRecord(REPO, GEN, "e-frag1-b", "frag-int-1", "impl-b",
                        GraphEdgeKind.INTERFACE_DISPATCH, "FAN_OUT", frag1.chunkId(), implB.chunkId(),
                        "Worker.java", 45, 5, "Handler", "handle()", null, 2, 0.85),
                new GraphEdgeRecord(REPO, GEN, "e-overload-str", "frag-str-0", "wrong-target",
                        GraphEdgeKind.CALLS, "DIRECT", overloadStr.chunkId(), wrong.chunkId(),
                        "Worker.java", 75, 5, "Wrong", "fail()", null, 1, 0.95)
        );
        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        allNodes.forEach(n -> nodeById.put(n.nodeId(), n));
        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(allNodes, allEdges, nodeById));
        assertNotNull(store.getOrLoadSnapshot(REPO, GEN));

        // 1. Outgoing 2-hop continuity: root-caller -> frag-int-0 == frag-int-1 -> impl-a / impl-b
        GraphTraversalOptions calleesOpts = new GraphTraversalOptions(
                2, 0.85, 0.10, 2, 10, 50, 20,
                EdgeTraversalProfile.BALANCED,
                EdgeTraversalProfile.TraversalRelationPolicy.CALLEES_OUTGOING,
                List.of(), Set.of("root-caller"));
        List<GraphTraversalHit> outCached = store.traverseGeneration(REPO, GEN, Set.of("root-caller"), List.of(), calleesOpts, true);
        List<GraphTraversalHit> outSql = store.traverseGeneration(REPO, GEN, Set.of("root-caller"), List.of(), calleesOpts, false);
        assertEquals(outCached, outSql, "Fragmented 2-hop SQL vs snapshot must match identically");
        var hitImplA = outCached.stream().filter(h -> "impl-a".equals(h.nodeId())).findFirst().orElseThrow();
        assertEquals(2, hitImplA.hops());
        var secondStep = hitImplA.paths().getFirst().steps().get(1);
        assertEquals("frag-int-1", secondStep.sourceNodeId(),
                "Physical step sourceNodeId must remain frag-int-1");
        assertEquals(2, secondStep.dispatchFanOutCount(),
                "Tier-2 DispatchCounts must be computed on physical fragment frag-int-1 across both snapshot and SQL");
        assertNotNull(secondStep.sourceFragmentGroup());
        assertEquals(hitImplA.paths().getFirst().steps().get(0).targetFragmentGroup(), secondStep.sourceFragmentGroup());
        assertFalse(outCached.stream().anyMatch(h -> "wrong-target".equals(h.nodeId())),
                "Overloaded work(String) must never bridge from work(int) fragments");

        // 2. Incoming 2-hop continuity: impl-a <- frag-int-1 == frag-int-0 <- root-caller
        GraphTraversalOptions callersOpts = new GraphTraversalOptions(
                2, 0.85, 0.10, 2, 10, 50, 20,
                EdgeTraversalProfile.CALLERS,
                EdgeTraversalProfile.TraversalRelationPolicy.CALLERS_INCOMING,
                List.of(), Set.of("impl-a"));
        List<GraphTraversalHit> inCached = store.traverseGeneration(REPO, GEN, Set.of("impl-a"), List.of(), callersOpts, true);
        List<GraphTraversalHit> inSql = store.traverseGeneration(REPO, GEN, Set.of("impl-a"), List.of(), callersOpts, false);
        assertEquals(inCached, inSql, "Incoming fragmented 2-hop SQL vs snapshot must match identically");
        var callerHit = inCached.stream().filter(h -> "root-caller".equals(h.nodeId())).findFirst().orElseThrow();
        assertEquals(2, callerHit.hops());
        assertEquals("INCOMING", callerHit.paths().getFirst().steps().get(0).direction());
        assertEquals("INCOMING", callerHit.paths().getFirst().steps().get(1).direction());
    }

    @Test
    @DisplayName("Bounded type-to-entry-method resolution ranks non-boilerplate, query tokens, and visibility across snapshot and SQL")
    void typeOnlyEntryMethodResolutionRespectsBudgetRankingProvenanceAndPolicyScope() {
        GraphNodeRecord orderType = new GraphNodeRecord(
                REPO, GEN, "t-order", "com.acme.OrderService::CLASS", "com.acme.OrderService::CLASS", null,
                "CLASS", "com.acme", "OrderService", "OrderService", null, null,
                "src/main/java/com/acme/OrderService.java", 1, 100, null, List.of(), List.of("public"));
        // Higher-degree boilerplate methods that must lose to non-boilerplate domain methods
        GraphNodeRecord getter = new GraphNodeRecord(
                REPO, GEN, "m-get", "com.acme.OrderService::METHOD::getStatus()",
                "com.acme.OrderService::METHOD::getStatus()", "com.acme.OrderService::CLASS",
                "METHOD", "com.acme", "OrderService", "getStatus", "String getStatus()", "getStatus()",
                "src/main/java/com/acme/OrderService.java", 5, 10, null, List.of(), List.of("public"));
        GraphNodeRecord toStringM = new GraphNodeRecord(
                REPO, GEN, "m-str", "com.acme.OrderService::METHOD::toString()",
                "com.acme.OrderService::METHOD::toString()", "com.acme.OrderService::CLASS",
                "METHOD", "com.acme", "OrderService", "toString", "String toString()", "toString()",
                "src/main/java/com/acme/OrderService.java", 12, 18, null, List.of(), List.of("public"));
        // Domain methods: submit (2 edges, query-token hit), authorize (2 edges, public),
        // internalDispatch (2 edges, private), archive (1 edge, public).
        GraphNodeRecord submit = new GraphNodeRecord(
                REPO, GEN, "m-submit", "com.acme.OrderService::METHOD::submit()",
                "com.acme.OrderService::METHOD::submit()", "com.acme.OrderService::CLASS",
                "METHOD", "com.acme", "OrderService", "submit", "void submit()", "submit()",
                "src/main/java/com/acme/OrderService.java", 40, 50, null, List.of(), List.of("public"));
        GraphNodeRecord authorize = new GraphNodeRecord(
                REPO, GEN, "m-auth", "com.acme.OrderService::METHOD::authorize()",
                "com.acme.OrderService::METHOD::authorize()", "com.acme.OrderService::CLASS",
                "METHOD", "com.acme", "OrderService", "authorize", "void authorize()", "authorize()",
                "src/main/java/com/acme/OrderService.java", 20, 30, null, List.of(), List.of("public"));
        GraphNodeRecord internalDispatch = new GraphNodeRecord(
                REPO, GEN, "m-priv", "com.acme.OrderService::METHOD::internalDispatch()",
                "com.acme.OrderService::METHOD::internalDispatch()", "com.acme.OrderService::CLASS",
                "METHOD", "com.acme", "OrderService", "internalDispatch", "void internalDispatch()", "internalDispatch()",
                "src/main/java/com/acme/OrderService.java", 22, 32, null, List.of(), List.of("private"));
        GraphNodeRecord archive = new GraphNodeRecord(
                REPO, GEN, "m-arch", "com.acme.OrderService::METHOD::archive()",
                "com.acme.OrderService::METHOD::archive()", "com.acme.OrderService::CLASS",
                "METHOD", "com.acme", "OrderService", "archive", "void archive()", "archive()",
                "src/main/java/com/acme/OrderService.java", 55, 65, null, List.of(), List.of("public"));

        List<GraphNodeRecord> targets = List.of(
                node("t-get-1", "Helper", "h1"), node("t-get-2", "Helper", "h2"), node("t-get-3", "Helper", "h3"),
                node("t-str-1", "Helper", "s1"), node("t-str-2", "Helper", "s2"), node("t-str-3", "Helper", "s3"), node("t-str-4", "Helper", "s4"),
                node("t-sub-1", "Gateway", "charge"), node("t-sub-2", "Ledger", "record"),
                node("t-auth-1", "Policy", "check"), node("t-auth-2", "Audit", "log"),
                node("t-priv-1", "Queue", "push"), node("t-priv-2", "Clock", "now"),
                node("t-arch-1", "Store", "save")
        );
        List<GraphNodeRecord> allNodes = new ArrayList<>();
        allNodes.addAll(List.of(orderType, getter, toStringM, submit, authorize, internalDispatch, archive));
        allNodes.addAll(targets);

        List<GraphEdgeRecord> allEdges = new ArrayList<>();
        int eSeq = 0;
        for (String t : List.of("t-get-1", "t-get-2", "t-get-3")) {
            allEdges.add(new GraphEdgeRecord(REPO, GEN, "eg-" + (++eSeq), "m-get", t,
                    GraphEdgeKind.CALLS, "DIRECT", getter.chunkId(), t + "::CHUNK", "OrderService.java", 6, 1, "Helper", "h()", null, 1, 0.90));
        }
        for (String t : List.of("t-str-1", "t-str-2", "t-str-3", "t-str-4")) {
            allEdges.add(new GraphEdgeRecord(REPO, GEN, "es-" + (++eSeq), "m-str", t,
                    GraphEdgeKind.CALLS, "DIRECT", toStringM.chunkId(), t + "::CHUNK", "OrderService.java", 14, 1, "Helper", "s()", null, 1, 0.90));
        }
        for (String t : List.of("t-sub-1", "t-sub-2")) {
            allEdges.add(new GraphEdgeRecord(REPO, GEN, "esu-" + (++eSeq), "m-submit", t,
                    GraphEdgeKind.CALLS, "DIRECT", submit.chunkId(), t + "::CHUNK", "OrderService.java", 42, 1, "Gateway", "charge()", null, 1, 0.90));
        }
        for (String t : List.of("t-auth-1", "t-auth-2")) {
            allEdges.add(new GraphEdgeRecord(REPO, GEN, "eau-" + (++eSeq), "m-auth", t,
                    GraphEdgeKind.CALLS, "DIRECT", authorize.chunkId(), t + "::CHUNK", "OrderService.java", 22, 1, "Policy", "check()", null, 1, 0.90));
        }
        for (String t : List.of("t-priv-1", "t-priv-2")) {
            allEdges.add(new GraphEdgeRecord(REPO, GEN, "ep-" + (++eSeq), "m-priv", t,
                    GraphEdgeKind.CALLS, "DIRECT", internalDispatch.chunkId(), t + "::CHUNK", "OrderService.java", 24, 1, "Queue", "push()", null, 1, 0.90));
        }
        allEdges.add(new GraphEdgeRecord(REPO, GEN, "ear-" + (++eSeq), "m-arch", "t-arch-1",
                GraphEdgeKind.CALLS, "DIRECT", archive.chunkId(), "t-arch-1::CHUNK", "OrderService.java", 57, 1, "Store", "save()", null, 1, 0.90));

        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        allNodes.forEach(n -> nodeById.put(n.nodeId(), n));
        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(allNodes, allEdges, nodeById));
        assertNotNull(store.getOrLoadSnapshot(REPO, GEN));

        List<WeightedGraphSeed> typeSeeds = List.of(new WeightedGraphSeed(
                "sym:OrderService", null, "OrderService", "OrderService", "OrderService",
                WeightedGraphSeed.SeedOrigin.SYMBOL_FALLBACK, 0.85, true));
        GraphTraversalOptions wfOpts = new GraphTraversalOptions(
                2, 0.85, 0.10, 2, 10, 50, 20,
                EdgeTraversalProfile.WORKFLOW_FLOW,
                EdgeTraversalProfile.TraversalRelationPolicy.WORKFLOW_MIXED,
                typeSeeds, Set.of())
                .withQueryTokens(List.of("submit"));

        List<GraphTraversalHit> cached = store.traverseGeneration(
                REPO, GEN, Set.of(), List.of("OrderService"), wfOpts, true);
        List<GraphTraversalHit> sql = store.traverseGeneration(
                REPO, GEN, Set.of(), List.of("OrderService"), wfOpts, false);
        assertEquals(cached, sql, "Type-to-entry-method snapshot vs SQL must match identically");

        Set<String> reached = cached.stream().map(GraphTraversalHit::nodeId).collect(java.util.stream.Collectors.toSet());
        assertEquals(Set.of("t-sub-1", "t-sub-2", "t-auth-1", "t-auth-2", "t-priv-1", "t-priv-2"), reached,
                "Must select exactly MAX_ENTRY_METHODS_PER_TYPE=3 domain methods skipping boilerplate and weaker archive(): " + reached);
        var submitHit = cached.stream().filter(h -> "t-sub-1".equals(h.nodeId())).findFirst().orElseThrow();
        var authHit = cached.stream().filter(h -> "t-auth-1".equals(h.nodeId())).findFirst().orElseThrow();
        assertTrue(submitHit.score() > authHit.score(),
                "Query token 'submit' must outrank tied-connectivity 'authorize': submit=" + submitHit.score() + " auth=" + authHit.score());
        GraphPath p = submitHit.paths().getFirst();
        assertEquals(WeightedGraphSeed.SeedOrigin.TYPE_OWNED_ENTRY_METHOD.name(), p.seedOrigin());
        assertTrue(p.usesSyntheticTypeOwnership());
        assertEquals(1, p.hops(), "Must start at entry method AST edge without forging a synthetic CALLS step");

        // IMPLEMENTATIONS_INCOMING must NOT expand type declaration into entry methods
        GraphTraversalOptions implOpts = wfOpts
                .withProfile(EdgeTraversalProfile.HIERARCHY)
                .withRelationPolicy(EdgeTraversalProfile.TraversalRelationPolicy.IMPLEMENTATIONS_INCOMING);
        assertTrue(store.traverseGeneration(REPO, GEN, Set.of(), List.of("OrderService"), implOpts, true).isEmpty());

        // Member-specific anchor OrderService.archive() must NOT expand sibling methods
        List<WeightedGraphSeed> memberSeeds = List.of(new WeightedGraphSeed(
                "m-arch", "m-arch", "OrderService.archive()", "OrderService.archive()", "OrderService",
                WeightedGraphSeed.SeedOrigin.EXACT_QUALIFIED_DECLARATION, 1.0, true));
        GraphTraversalOptions memberOpts = wfOpts.withFrontier(memberSeeds, Set.of("m-arch"));
        List<GraphTraversalHit> memberHits = store.traverseGeneration(
                REPO, GEN, Set.of("m-arch"), List.of("OrderService.archive()"), memberOpts, true);
        assertEquals(List.of("t-arch-1"), memberHits.stream().map(GraphTraversalHit::nodeId).toList());
    }

    @Test
    @DisplayName("Identical parentChunkId across different module filePaths never cross-binds type entry methods")
    void identicalParentChunkIdAcrossModulesDoesNotCrossBindTypeEntryMethods() {
        String sharedChunkId = "com.acme.Foo::CLASS";
        GraphNodeRecord fooA = new GraphNodeRecord(
                REPO, GEN, "t-foo-a", sharedChunkId, sharedChunkId, null,
                "CLASS", "com.acme", "Foo", "Foo", null, null,
                "mod-a/src/main/java/com/acme/Foo.java", 1, 20, null, List.of(), List.of("public"));
        GraphNodeRecord fooB = new GraphNodeRecord(
                REPO, GEN, "t-foo-b", sharedChunkId, sharedChunkId, null,
                "CLASS", "com.acme", "Foo", "Foo", null, null,
                "mod-b/src/main/java/com/acme/Foo.java", 1, 20, null, List.of(), List.of("public"));
        GraphNodeRecord methodA = new GraphNodeRecord(
                REPO, GEN, "m-run-a", "com.acme.Foo::METHOD::runA()", "com.acme.Foo::METHOD::runA()", sharedChunkId,
                "METHOD", "com.acme", "Foo", "runA", "void runA()", "runA()",
                "mod-a/src/main/java/com/acme/Foo.java", 5, 10, null, List.of(), List.of("public"));
        GraphNodeRecord methodB = new GraphNodeRecord(
                REPO, GEN, "m-run-b", "com.acme.Foo::METHOD::runB()", "com.acme.Foo::METHOD::runB()", sharedChunkId,
                "METHOD", "com.acme", "Foo", "runB", "void runB()", "runB()",
                "mod-b/src/main/java/com/acme/Foo.java", 5, 10, null, List.of(), List.of("public"));
        GraphNodeRecord sinkA = node("sinkA", "SinkA", "execA");
        GraphNodeRecord sinkB = node("sinkB", "SinkB", "execB");

        List<GraphNodeRecord> allNodes = List.of(fooA, fooB, methodA, methodB, sinkA, sinkB);
        List<GraphEdgeRecord> allEdges = List.of(
                new GraphEdgeRecord(REPO, GEN, "e-mod-a", "m-run-a", "sinkA",
                        GraphEdgeKind.CALLS, "DIRECT", methodA.chunkId(), sinkA.chunkId(),
                        "mod-a/src/main/java/com/acme/Foo.java", 6, 1, "SinkA", "execA()", null, 1, 0.95),
                new GraphEdgeRecord(REPO, GEN, "e-mod-b", "m-run-b", "sinkB",
                        GraphEdgeKind.CALLS, "DIRECT", methodB.chunkId(), sinkB.chunkId(),
                        "mod-b/src/main/java/com/acme/Foo.java", 6, 1, "SinkB", "execB()", null, 1, 0.95)
        );
        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        allNodes.forEach(n -> nodeById.put(n.nodeId(), n));
        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(allNodes, allEdges, nodeById));
        assertNotNull(store.getOrLoadSnapshot(REPO, GEN));

        List<WeightedGraphSeed> seedModA = List.of(new WeightedGraphSeed(
                "explicit:t-foo-a", "t-foo-a", "Foo", "Foo", "Foo",
                WeightedGraphSeed.SeedOrigin.EXACT_QUALIFIED_DECLARATION, 1.0, true));
        GraphTraversalOptions opts = new GraphTraversalOptions(
                2, 0.85, 0.10, 2, 10, 50, 20,
                EdgeTraversalProfile.WORKFLOW_FLOW,
                EdgeTraversalProfile.TraversalRelationPolicy.WORKFLOW_MIXED,
                seedModA, Set.of("t-foo-a"));

        List<GraphTraversalHit> cached = store.traverseGeneration(REPO, GEN, Set.of("t-foo-a"), List.of(), opts, true);
        List<GraphTraversalHit> sql = store.traverseGeneration(REPO, GEN, Set.of("t-foo-a"), List.of(), opts, false);
        assertEquals(cached, sql, "Module-scoped type expansion must match between snapshot and SQL");
        assertEquals(List.of("sinkA"), cached.stream().map(GraphTraversalHit::nodeId).toList(),
                "Shared parentChunkId from mod-b must never admit sinkB for mod-a type seed: " + cached);
    }

    @Test
    @DisplayName("Identically named fragmented callables in different files keep separate fragment groups and never bridge")
    void fragmentedCallablesInDifferentFilesDoNotBridge() {
        String logicalWork = "com.acme.Worker::CLASS::METHOD::work()";
        GraphNodeRecord callerA = new GraphNodeRecord(
                REPO, GEN, "caller-a", "com.acme.Caller::METHOD::go()", "com.acme.Caller::METHOD::go()", null,
                "METHOD", "com.acme", "Caller", "go", "void go()", "go()",
                "mod-a/src/main/java/com/acme/Caller.java", 1, 10, null, List.of(), List.of());
        GraphNodeRecord fragA0 = new GraphNodeRecord(
                REPO, GEN, "frag-a-0", logicalWork + "::METHOD_FRAGMENT#fragment0", logicalWork,
                "com.acme.Worker::CLASS", "METHOD_FRAGMENT", "com.acme", "Worker", "work#fragment0",
                "void work()", "work()", "mod-a/src/main/java/com/acme/Worker.java", 5, 20, null, List.of(), List.of());
        GraphNodeRecord fragB1 = new GraphNodeRecord(
                REPO, GEN, "frag-b-1", logicalWork + "::METHOD_FRAGMENT#fragment1", logicalWork,
                "com.acme.Worker::CLASS", "METHOD_FRAGMENT", "com.acme", "Worker", "work#fragment1",
                "void work()", "work()", "mod-b/src/main/java/com/acme/Worker.java", 21, 40, null, List.of(), List.of());
        GraphNodeRecord targetB = node("target-b", "HelperB", "finish");

        List<GraphNodeRecord> allNodes = List.of(callerA, fragA0, fragB1, targetB);
        List<GraphEdgeRecord> allEdges = List.of(
                new GraphEdgeRecord(REPO, GEN, "e-to-a0", "caller-a", "frag-a-0",
                        GraphEdgeKind.CALLS, "DIRECT", callerA.chunkId(), fragA0.chunkId(),
                        "mod-a/src/main/java/com/acme/Caller.java", 5, 1, "Worker", "work()", null, 1, 0.95),
                new GraphEdgeRecord(REPO, GEN, "e-b1-out", "frag-b-1", "target-b",
                        GraphEdgeKind.CALLS, "DIRECT", fragB1.chunkId(), targetB.chunkId(),
                        "mod-b/src/main/java/com/acme/Worker.java", 30, 1, "HelperB", "finish()", null, 1, 0.95)
        );
        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        allNodes.forEach(n -> nodeById.put(n.nodeId(), n));
        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(allNodes, allEdges, nodeById));
        assertNotNull(store.getOrLoadSnapshot(REPO, GEN));

        GraphTraversalOptions opts = new GraphTraversalOptions(
                2, 0.85, 0.10, 2, 10, 50, 20,
                EdgeTraversalProfile.BALANCED,
                EdgeTraversalProfile.TraversalRelationPolicy.CALLEES_OUTGOING,
                List.of(), Set.of("caller-a"));
        List<GraphTraversalHit> cached = store.traverseGeneration(REPO, GEN, Set.of("caller-a"), List.of(), opts, true);
        List<GraphTraversalHit> sql = store.traverseGeneration(REPO, GEN, Set.of("caller-a"), List.of(), opts, false);
        assertEquals(cached, sql);
        assertEquals(List.of("frag-a-0"), cached.stream().map(GraphTraversalHit::nodeId).toList(),
                "Cross-file fragments must never bridge to target-b: " + cached);
    }

    @Test
    @DisplayName("SQL seed resolution matches nested relative-owner fragment Alpha$Builder/build#fragment0 with snapshot parity")
    void sqlAndSnapshotSeedResolutionParityForNestedRelativeOwnerFragment() {
        String fragChunk = "com.acme.Alpha.Builder::CLASS::METHOD_FRAGMENT::METHOD::build()#fragment0";
        String fragLogical = "com.acme.Alpha.Builder::CLASS::METHOD::build()";
        GraphNodeRecord fragBuild0 = new GraphNodeRecord(
                REPO, GEN, "frag-alpha-build0", fragChunk, fragLogical, "com.acme.Alpha.Builder::CLASS",
                "METHOD_FRAGMENT", "com.acme", "Alpha$Builder", "build#fragment0", "Alpha.Builder build()", "build()",
                "src/main/java/com/acme/Alpha.java", 10, 25, null, List.of(), List.of("public"));
        GraphNodeRecord builtSink = node("built-sink", "BuiltProduct", "create");
        GraphNodeRecord unrelated = new GraphNodeRecord(
                REPO, GEN, "other-m", "com.acme.Beta$Other::CLASS::METHOD::unrelated()",
                "com.acme.Beta$Other::CLASS::METHOD::unrelated()", "com.acme.Beta$Other::CLASS",
                "METHOD", "com.acme", "Beta$Other", "unrelated", "void unrelated()", "unrelated()",
                "src/main/java/com/acme/Beta.java", 1, 5, null, List.of(), List.of());

        List<GraphNodeRecord> allNodes = List.of(fragBuild0, builtSink, unrelated);
        List<GraphEdgeRecord> allEdges = List.of(
                new GraphEdgeRecord(REPO, GEN, "e-build-sink", "frag-alpha-build0", "built-sink",
                        GraphEdgeKind.CALLS, "DIRECT", fragChunk, builtSink.chunkId(),
                        "src/main/java/com/acme/Alpha.java", 15, 1, "BuiltProduct", "create()", null, 1, 0.95)
        );
        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        allNodes.forEach(n -> nodeById.put(n.nodeId(), n));
        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(allNodes, allEdges, nodeById));
        assertNotNull(store.getOrLoadSnapshot(REPO, GEN));

        // 1. Querying nested relative-owner Builder.build (enclosing Alpha$ unknown)
        List<WeightedGraphSeed> nestedRelSeeds = List.of(new WeightedGraphSeed(
                "sym:Builder.build", null, "Builder.build", "Builder.build", "Builder",
                WeightedGraphSeed.SeedOrigin.EXACT_QUALIFIED_DECLARATION, 0.95, true));
        GraphTraversalOptions relOpts = new GraphTraversalOptions(
                1, 0.85, 0.10, 2, 10, 50, 20,
                EdgeTraversalProfile.BALANCED,
                EdgeTraversalProfile.TraversalRelationPolicy.CALLEES_OUTGOING,
                nestedRelSeeds, Set.of());
        List<GraphTraversalHit> relCached = store.traverseGeneration(
                REPO, GEN, Set.of(), List.of("Builder.build"), relOpts, true);
        List<GraphTraversalHit> relSql = store.traverseGeneration(
                REPO, GEN, Set.of(), List.of("Builder.build"), relOpts, false);
        assertEquals(relCached, relSql, "Nested relative-owner fragment SQL vs snapshot must match");
        assertEquals(List.of("built-sink"), relCached.stream().map(GraphTraversalHit::nodeId).toList());

        // 2. Unweighted bare "build" without weighted seeds must also resolve build#fragment0 equally
        GraphTraversalOptions bareOpts = new GraphTraversalOptions(
                1, 0.85, 0.10, 2, 10, 50, 20,
                EdgeTraversalProfile.BALANCED,
                EdgeTraversalProfile.TraversalRelationPolicy.CALLEES_OUTGOING,
                List.of(), Set.of());
        List<GraphTraversalHit> bareCached = store.traverseGeneration(
                REPO, GEN, Set.of(), List.of("build"), bareOpts, true);
        List<GraphTraversalHit> bareSql = store.traverseGeneration(
                REPO, GEN, Set.of(), List.of("build"), bareOpts, false);
        assertEquals(bareCached, bareSql, "Bare fragment symbol 'build' SQL vs snapshot must match");
        assertEquals(List.of("built-sink"), bareCached.stream().map(GraphTraversalHit::nodeId).toList());
    }

    @Test
    @DisplayName("Multiple fragments of one method count as one requested symbol and do not suppress fallback for another symbol")
    void selectSymbolSeedNodeIdsMultipleFragmentsDoNotSuppressUnmatchedFallback() {
        GraphNodeRecord frag0 = new GraphNodeRecord(
                REPO, GEN, "frag-build-0", "com.acme.Builder::METHOD_FRAGMENT::METHOD::build()#fragment0",
                "com.acme.Builder::METHOD::build()", "com.acme.Builder::CLASS",
                "METHOD_FRAGMENT", "com.acme", "Builder", "build#fragment0", "void build()", "build()",
                "src/main/java/com/acme/Builder.java", 10, 20, null, List.of(), List.of("public"));
        GraphNodeRecord frag1 = new GraphNodeRecord(
                REPO, GEN, "frag-build-1", "com.acme.Builder::METHOD_FRAGMENT::METHOD::build()#fragment1",
                "com.acme.Builder::METHOD::build()", "com.acme.Builder::CLASS",
                "METHOD_FRAGMENT", "com.acme", "Builder", "build#fragment1", "void build()", "build()",
                "src/main/java/com/acme/Builder.java", 21, 35, null, List.of(), List.of("public"));
        GraphNodeRecord buildSink = node("build-sink", "BuildSink", "consume");
        // Method-only class without a CLASS node so FallbackClass requires className fallback
        GraphNodeRecord fallbackMethod = new GraphNodeRecord(
                REPO, GEN, "fallback-run", "com.acme.FallbackClass::METHOD::run()",
                "com.acme.FallbackClass::METHOD::run()", null,
                "METHOD", "com.acme", "FallbackClass", "run", "void run()", "run()",
                "src/main/java/com/acme/FallbackClass.java", 5, 15, null, List.of(), List.of("public"));
        GraphNodeRecord fallbackSink = node("fallback-sink", "FallbackSink", "finish");

        List<GraphNodeRecord> allNodes = List.of(frag0, frag1, buildSink, fallbackMethod, fallbackSink);
        List<GraphEdgeRecord> allEdges = List.of(
                new GraphEdgeRecord(REPO, GEN, "e-build-sink", "frag-build-1", "build-sink",
                        GraphEdgeKind.CALLS, "DIRECT", frag1.chunkId(), buildSink.chunkId(),
                        "Builder.java", 25, 1, "BuildSink", "consume()", null, 1, 0.95),
                new GraphEdgeRecord(REPO, GEN, "e-fallback-sink", "fallback-run", "fallback-sink",
                        GraphEdgeKind.CALLS, "DIRECT", fallbackMethod.chunkId(), fallbackSink.chunkId(),
                        "FallbackClass.java", 8, 1, "FallbackSink", "finish()", null, 1, 0.95)
        );
        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        allNodes.forEach(n -> nodeById.put(n.nodeId(), n));
        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(allNodes, allEdges, nodeById));
        assertNotNull(store.getOrLoadSnapshot(REPO, GEN));

        GraphTraversalOptions opts = new GraphTraversalOptions(
                1, 0.85, 0.10, 2, 10, 50, 20,
                EdgeTraversalProfile.BALANCED,
                EdgeTraversalProfile.TraversalRelationPolicy.CALLEES_OUTGOING,
                List.of(), Set.of());
        List<GraphTraversalHit> cached = store.traverseGeneration(
                REPO, GEN, Set.of(), List.of("build", "FallbackClass"), opts, true);
        List<GraphTraversalHit> sql = store.traverseGeneration(
                REPO, GEN, Set.of(), List.of("build", "FallbackClass"), opts, false);

        assertEquals(cached, sql, "Snapshot vs SQL must match when fragment symbol and fallback class co-occur");
        Set<String> hitIds = cached.stream().map(GraphTraversalHit::nodeId).collect(java.util.stream.Collectors.toSet());
        assertEquals(Set.of("build-sink", "fallback-sink"), hitIds,
                "Multiple fragments for 'build' must not suppress class fallback for 'FallbackClass'");
    }

    @Test
    @DisplayName("Weak parent type seed clamps synthetic entry-method floor and attenuated symbol floor to cap")
    void weakParentTypeSeedClampsSyntheticEntryWeightToBaseCap() {
        GraphNodeRecord weakType = new GraphNodeRecord(
                REPO, GEN, "weak-type", "com.acme.WeakService::CLASS",
                "com.acme.WeakService::CLASS", null,
                "CLASS", "com.acme", "WeakService", "WeakService", null, null,
                "src/main/java/com/acme/WeakService.java", 1, 40, null, List.of(), List.of("public"));
        GraphNodeRecord weakEntry = new GraphNodeRecord(
                REPO, GEN, "weak-entry", "com.acme.WeakService::METHOD::handle()",
                "com.acme.WeakService::METHOD::handle()", "com.acme.WeakService::CLASS",
                "METHOD", "com.acme", "WeakService", "handle", "public void handle()", "handle()",
                "src/main/java/com/acme/WeakService.java", 10, 25, null, List.of(), List.of("public"));
        GraphNodeRecord weakSink = node("weak-sink", "WeakSink", "persist");

        GraphNodeRecord multiA = node("multi-a", "Multi", "ping");
        GraphNodeRecord multiB = node("multi-b", "OtherMulti", "ping");
        GraphNodeRecord multiSink = node("multi-sink", "MultiSink", "pong");

        List<GraphNodeRecord> allNodes = List.of(weakType, weakEntry, weakSink, multiA, multiB, multiSink);
        List<GraphEdgeRecord> allEdges = List.of(
                new GraphEdgeRecord(REPO, GEN, "e-weak", "weak-entry", "weak-sink",
                        GraphEdgeKind.CALLS, "DIRECT", weakEntry.chunkId(), weakSink.chunkId(),
                        "WeakService.java", 15, 1, "WeakSink", "persist()", null, 1, 0.95),
                new GraphEdgeRecord(REPO, GEN, "e-multi-a", "multi-a", "multi-sink",
                        GraphEdgeKind.CALLS, "DIRECT", multiA.chunkId(), multiSink.chunkId(),
                        "Multi.java", 5, 1, "MultiSink", "pong()", null, 1, 0.95),
                new GraphEdgeRecord(REPO, GEN, "e-multi-b", "multi-b", "multi-sink",
                        GraphEdgeKind.CALLS, "DIRECT", multiB.chunkId(), multiSink.chunkId(),
                        "OtherMulti.java", 5, 1, "MultiSink", "pong()", null, 1, 0.95)
        );
        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        allNodes.forEach(n -> nodeById.put(n.nodeId(), n));
        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(allNodes, allEdges, nodeById));
        assertNotNull(store.getOrLoadSnapshot(REPO, GEN));

        double weakTypeWeight = 0.30;
        double expectedTypeCap = weakTypeWeight * 0.92;
        double weakMultiWeight = 0.25;
        List<WeightedGraphSeed> weightedSeeds = List.of(
                new WeightedGraphSeed("sym:WeakService", null, "WeakService", "WeakService", "WeakService",
                        WeightedGraphSeed.SeedOrigin.SYMBOL_FALLBACK, weakTypeWeight, true),
                new WeightedGraphSeed("sym:ping", null, "ping", null, null,
                        WeightedGraphSeed.SeedOrigin.SYMBOL_FALLBACK, weakMultiWeight, false)
        );
        GraphTraversalOptions opts = new GraphTraversalOptions(
                2, 0.85, 0.05, 2, 10, 50, 20,
                EdgeTraversalProfile.WORKFLOW_FLOW,
                EdgeTraversalProfile.TraversalRelationPolicy.WORKFLOW_MIXED,
                weightedSeeds, Set.of());
        List<GraphTraversalHit> cached = store.traverseGeneration(
                REPO, GEN, Set.of(), List.of("WeakService", "ping"), opts, true);
        List<GraphTraversalHit> sql = store.traverseGeneration(
                REPO, GEN, Set.of(), List.of("WeakService", "ping"), opts, false);

        assertEquals(cached, sql, "Snapshot vs SQL must match for weak seed weight clamping");
        GraphTraversalHit sinkHit = cached.stream()
                .filter(h -> "weak-sink".equals(h.nodeId()))
                .findFirst().orElseThrow(() -> new AssertionError("Expected weak-sink in " + cached));
        for (GraphPath path : sinkHit.paths()) {
            assertTrue(path.seedConfidence() <= expectedTypeCap + 1e-9,
                    "Synthetic entry seed weight must not exceed parent baseCap " + expectedTypeCap + ", got " + path.seedConfidence());
        }
        GraphTraversalHit multiHit = cached.stream()
                .filter(h -> "multi-sink".equals(h.nodeId()))
                .findFirst().orElseThrow(() -> new AssertionError("Expected multi-sink in " + cached));
        for (GraphPath path : multiHit.paths()) {
            assertTrue(path.seedConfidence() <= weakMultiWeight + 1e-9,
                    "Attenuated symbol weight must not exceed input weight " + weakMultiWeight + ", got " + path.seedConfidence());
        }
    }

    @Test
    @DisplayName("SQL traversal excludes recursive sibling-fragment return under tight visit budget matching snapshot")
    void sqlTraversalExcludesRecursiveSiblingFragmentReturnUnderTightVisitCap() {
        GraphNodeRecord root = node("n-root", "Root", "enter");
        GraphNodeRecord frag0 = new GraphNodeRecord(
                REPO, GEN, "n-frag-0", "com.acme.Worker::METHOD_FRAGMENT::METHOD::process()#fragment0",
                "com.acme.Worker::METHOD::process()", "com.acme.Worker::CLASS",
                "METHOD_FRAGMENT", "com.acme", "Worker", "process#fragment0", "void process()", "process()",
                "src/main/java/com/acme/Worker.java", 10, 25, null, List.of(), List.of("public"));
        GraphNodeRecord frag1 = new GraphNodeRecord(
                REPO, GEN, "n-frag-1", "com.acme.Worker::METHOD_FRAGMENT::METHOD::process()#fragment1",
                "com.acme.Worker::METHOD::process()", "com.acme.Worker::CLASS",
                "METHOD_FRAGMENT", "com.acme", "Worker", "process#fragment1", "void process()", "process()",
                "src/main/java/com/acme/Worker.java", 26, 45, null, List.of(), List.of("public"));
        GraphNodeRecord helper = node("n-helper", "Helper", "assist");
        GraphNodeRecord downstream = node("n-downstream", "Downstream", "finish");

        List<GraphNodeRecord> allNodes = List.of(root, frag0, frag1, helper, downstream);
        List<GraphEdgeRecord> allEdges = List.of(
                new GraphEdgeRecord(REPO, GEN, "e-root-frag0", "n-root", "n-frag-0",
                        GraphEdgeKind.CALLS, "DIRECT", root.chunkId(), frag0.chunkId(),
                        "Root.java", 5, 1, "Worker", "process()", null, 1, 1.0),
                new GraphEdgeRecord(REPO, GEN, "e-frag1-helper", "n-frag-1", "n-helper",
                        GraphEdgeKind.CALLS, "DIRECT", frag1.chunkId(), helper.chunkId(),
                        "Worker.java", 30, 1, "Helper", "assist()", null, 1, 1.0),
                // Higher-weight recursive edge back to sibling frag1 would steal slot 3 if fragGroup was missing
                new GraphEdgeRecord(REPO, GEN, "e-helper-frag1", "n-helper", "n-frag-1",
                        GraphEdgeKind.CALLS, "DIRECT", helper.chunkId(), frag1.chunkId(),
                        "Helper.java", 6, 1, "Worker", "process()", null, 1, 0.95),
                new GraphEdgeRecord(REPO, GEN, "e-helper-downstream", "n-helper", "n-downstream",
                        GraphEdgeKind.CALLS, "DIRECT", helper.chunkId(), downstream.chunkId(),
                        "Helper.java", 8, 1, "Downstream", "finish()", null, 1, 0.75)
        );
        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        allNodes.forEach(n -> nodeById.put(n.nodeId(), n));
        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(allNodes, allEdges, nodeById));
        assertNotNull(store.getOrLoadSnapshot(REPO, GEN));

        // Visit budget 3 holds n-frag-0 (hop 1), n-helper (hop 2), and n-downstream (hop 3)
        GraphTraversalOptions tightOpts = new GraphTraversalOptions(
                3, 0.85, 0.10, 2, 10, 3, 10,
                EdgeTraversalProfile.BALANCED,
                EdgeTraversalProfile.TraversalRelationPolicy.CALLEES_OUTGOING,
                List.of(), Set.of());
        List<GraphTraversalHit> cached = store.traverseGeneration(
                REPO, GEN, Set.of("n-root"), List.of(), tightOpts, true);
        List<GraphTraversalHit> sql = store.traverseGeneration(
                REPO, GEN, Set.of("n-root"), List.of(), tightOpts, false);

        assertEquals(cached, sql, "SQL traversal must match snapshot traversal under tight visit cap");
        List<String> hitIds = sql.stream().map(GraphTraversalHit::nodeId).toList();
        assertTrue(hitIds.contains("n-downstream"),
                "Legitimate downstream hit must not be displaced by recursive sibling-fragment return: " + hitIds);
        assertFalse(hitIds.contains("n-frag-1"),
                "Recursive return to sibling fragment must be excluded: " + hitIds);
        assertEquals(List.of("n-frag-0", "n-helper", "n-downstream"), hitIds);
    }

    @Test
    @DisplayName("Production entry-method ranking excludes test callers in snapshot and SQL while preserving test-only seeds")
    void productionEntryMethodRankingExcludesTestNeighborsAcrossSnapshotAndSqlWhilePreservingTestOnlySeeds() {
        GraphNodeRecord prodType = new GraphNodeRecord(
                REPO, GEN, "t-svc", "com.acme.WorkflowService::CLASS", "com.acme.WorkflowService::CLASS", null,
                "CLASS", "com.acme", "WorkflowService", "WorkflowService", null, null,
                "src/main/java/com/acme/WorkflowService.java", 1, 100, null, List.of(), List.of("public"));
        GraphNodeRecord testHeavy = new GraphNodeRecord(
                REPO, GEN, "m-test-heavy", "com.acme.WorkflowService::METHOD::testHeavy()",
                "com.acme.WorkflowService::METHOD::testHeavy()", "com.acme.WorkflowService::CLASS",
                "METHOD", "com.acme", "WorkflowService", "testHeavy", "void testHeavy()", "testHeavy()",
                "src/main/java/com/acme/WorkflowService.java", 5, 10, null, List.of(), List.of("public"));
        GraphNodeRecord prodA = new GraphNodeRecord(
                REPO, GEN, "m-a", "com.acme.WorkflowService::METHOD::handleA()",
                "com.acme.WorkflowService::METHOD::handleA()", "com.acme.WorkflowService::CLASS",
                "METHOD", "com.acme", "WorkflowService", "handleA", "void handleA()", "handleA()",
                "src/main/java/com/acme/WorkflowService.java", 12, 20, null, List.of(), List.of("public"));
        GraphNodeRecord prodB = new GraphNodeRecord(
                REPO, GEN, "m-b", "com.acme.WorkflowService::METHOD::handleB()",
                "com.acme.WorkflowService::METHOD::handleB()", "com.acme.WorkflowService::CLASS",
                "METHOD", "com.acme", "WorkflowService", "handleB", "void handleB()", "handleB()",
                "src/main/java/com/acme/WorkflowService.java", 22, 30, null, List.of(), List.of("public"));
        GraphNodeRecord prodC = new GraphNodeRecord(
                REPO, GEN, "m-c", "com.acme.WorkflowService::METHOD::handleC()",
                "com.acme.WorkflowService::METHOD::handleC()", "com.acme.WorkflowService::CLASS",
                "METHOD", "com.acme", "WorkflowService", "handleC", "void handleC()", "handleC()",
                "src/main/java/com/acme/WorkflowService.java", 32, 40, null, List.of(), List.of("public"));
        // handleC (2 prod callees) must outrank noisy (1 prod callee + 5 test callers)
        GraphNodeRecord noisy = new GraphNodeRecord(
                REPO, GEN, "m-noisy", "com.acme.WorkflowService::METHOD::noisy()",
                "com.acme.WorkflowService::METHOD::noisy()", "com.acme.WorkflowService::CLASS",
                "METHOD", "com.acme", "WorkflowService", "noisy", "void noisy()", "noisy()",
                "src/main/java/com/acme/WorkflowService.java", 42, 50, null, List.of(), List.of("public"));

        GraphNodeRecord sinkA1 = node("sink-a1", "SinkA", "a1");
        GraphNodeRecord sinkA2 = node("sink-a2", "SinkA", "a2");
        GraphNodeRecord sinkB1 = node("sink-b1", "SinkB", "b1");
        GraphNodeRecord sinkB2 = node("sink-b2", "SinkB", "b2");
        GraphNodeRecord sinkC1 = node("sink-c1", "SinkC", "c1");
        GraphNodeRecord sinkC2 = node("sink-c2", "SinkC", "c2");
        GraphNodeRecord sinkNoisy = node("sink-noisy", "SinkNoisy", "n1");

        GraphNodeRecord testType = new GraphNodeRecord(
                REPO, GEN, "t-svc-test", "com.acme.WorkflowServiceTest::CLASS", "com.acme.WorkflowServiceTest::CLASS", null,
                "CLASS", "com.acme", "WorkflowServiceTest", "WorkflowServiceTest", null, null,
                "src/test/java/com/acme/WorkflowServiceTest.java", 1, 80, null, List.of(), List.of("public"));

        List<GraphNodeRecord> allNodes = new ArrayList<>(List.of(
                prodType, testHeavy, prodA, prodB, prodC, noisy,
                sinkA1, sinkA2, sinkB1, sinkB2, sinkC1, sinkC2, sinkNoisy,
                testType));
        List<GraphEdgeRecord> allEdges = new ArrayList<>();
        int eSeq = 0;

        for (int i = 1; i <= 6; i++) {
            GraphNodeRecord caller = new GraphNodeRecord(
                    REPO, GEN, "tc-" + i, "com.acme.WorkflowServiceTest::METHOD::testCase" + i + "()",
                    "com.acme.WorkflowServiceTest::METHOD::testCase" + i + "()", "com.acme.WorkflowServiceTest::CLASS",
                    "METHOD", "com.acme", "WorkflowServiceTest", "testCase" + i, "void testCase" + i + "()", "testCase" + i + "()",
                    "src/test/java/com/acme/WorkflowServiceTest.java", 10 + i, 10 + i, null, List.of(), List.of("public"));
            allNodes.add(caller);
            allEdges.add(new GraphEdgeRecord(REPO, GEN, "e-th-" + (++eSeq), caller.nodeId(), testHeavy.nodeId(),
                    GraphEdgeKind.CALLS, "DIRECT", caller.chunkId(), testHeavy.chunkId(),
                    caller.filePath(), 10 + i, 1, "WorkflowService", "testHeavy()", null, 1, 0.95));
            allEdges.add(new GraphEdgeRecord(REPO, GEN, "e-ns-" + (++eSeq), caller.nodeId(), noisy.nodeId(),
                    GraphEdgeKind.CALLS, "DIRECT", caller.chunkId(), noisy.chunkId(),
                    caller.filePath(), 10 + i, 2, "WorkflowService", "noisy()", null, 1, 0.95));
        }

        allEdges.add(new GraphEdgeRecord(REPO, GEN, "e-p-" + (++eSeq), prodA.nodeId(), sinkA1.nodeId(),
                GraphEdgeKind.CALLS, "DIRECT", prodA.chunkId(), sinkA1.chunkId(), prodA.filePath(), 14, 1, "SinkA", "a1()", null, 1, 0.90));
        allEdges.add(new GraphEdgeRecord(REPO, GEN, "e-p-" + (++eSeq), prodA.nodeId(), sinkA2.nodeId(),
                GraphEdgeKind.CALLS, "DIRECT", prodA.chunkId(), sinkA2.chunkId(), prodA.filePath(), 15, 1, "SinkA", "a2()", null, 1, 0.90));
        allEdges.add(new GraphEdgeRecord(REPO, GEN, "e-p-" + (++eSeq), prodB.nodeId(), sinkB1.nodeId(),
                GraphEdgeKind.CALLS, "DIRECT", prodB.chunkId(), sinkB1.chunkId(), prodB.filePath(), 24, 1, "SinkB", "b1()", null, 1, 0.90));
        allEdges.add(new GraphEdgeRecord(REPO, GEN, "e-p-" + (++eSeq), prodB.nodeId(), sinkB2.nodeId(),
                GraphEdgeKind.CALLS, "DIRECT", prodB.chunkId(), sinkB2.chunkId(), prodB.filePath(), 25, 1, "SinkB", "b2()", null, 1, 0.90));
        allEdges.add(new GraphEdgeRecord(REPO, GEN, "e-p-" + (++eSeq), prodC.nodeId(), sinkC1.nodeId(),
                GraphEdgeKind.CALLS, "DIRECT", prodC.chunkId(), sinkC1.chunkId(), prodC.filePath(), 34, 1, "SinkC", "c1()", null, 1, 0.90));
        allEdges.add(new GraphEdgeRecord(REPO, GEN, "e-p-" + (++eSeq), prodC.nodeId(), sinkC2.nodeId(),
                GraphEdgeKind.CALLS, "DIRECT", prodC.chunkId(), sinkC2.chunkId(), prodC.filePath(), 35, 1, "SinkC", "c2()", null, 1, 0.90));
        allEdges.add(new GraphEdgeRecord(REPO, GEN, "e-p-" + (++eSeq), noisy.nodeId(), sinkNoisy.nodeId(),
                GraphEdgeKind.CALLS, "DIRECT", noisy.chunkId(), sinkNoisy.chunkId(), noisy.filePath(), 44, 1, "SinkNoisy", "n1()", null, 1, 0.90));

        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        allNodes.forEach(n -> nodeById.put(n.nodeId(), n));
        CodeGraphStore store = new CodeGraphStore(mockParityJdbcTemplate(allNodes, allEdges, nodeById));
        assertNotNull(store.getOrLoadSnapshot(REPO, GEN));

        List<WeightedGraphSeed> prodSeeds = List.of(new WeightedGraphSeed(
                "sym:WorkflowService", prodType.nodeId(), "WorkflowService", "WorkflowService", "WorkflowService",
                WeightedGraphSeed.SeedOrigin.EXACT_QUALIFIED_DECLARATION, 0.85, true));
        GraphTraversalOptions opts = new GraphTraversalOptions(
                2, 0.85, 0.10, 2, 10, 50, 20,
                EdgeTraversalProfile.WORKFLOW_FLOW,
                EdgeTraversalProfile.TraversalRelationPolicy.WORKFLOW_MIXED,
                prodSeeds, Set.of(prodType.nodeId()));

        List<GraphTraversalHit> cached = store.traverseGeneration(
                REPO, GEN, Set.of(prodType.nodeId()), List.of("WorkflowService"), opts, true);
        List<GraphTraversalHit> sql = store.traverseGeneration(
                REPO, GEN, Set.of(prodType.nodeId()), List.of("WorkflowService"), opts, false);
        assertEquals(cached, sql, "Snapshot and SQL entry-method test-path filtering must match identically");

        Set<String> reached = cached.stream().map(GraphTraversalHit::nodeId).collect(java.util.stream.Collectors.toSet());
        assertEquals(Set.of("sink-a1", "sink-a2", "sink-b1", "sink-b2", "sink-c1", "sink-c2"), reached,
                "Test-called methods must neither consume entry slots nor inflate rank over handleA/handleB/handleC: " + reached);
        assertFalse(reached.contains("sink-noisy"),
                "Test callers must not boost noisy() above 2-prod-edge handleC(): " + reached);

        // Test-only seed must preserve test entry-method expansion and test traversal
        List<WeightedGraphSeed> testOnlySeeds = List.of(new WeightedGraphSeed(
                "sym:WorkflowServiceTest", testType.nodeId(), "WorkflowServiceTest", "WorkflowServiceTest", "WorkflowServiceTest",
                WeightedGraphSeed.SeedOrigin.EXACT_QUALIFIED_DECLARATION, 0.85, true));
        GraphTraversalOptions testOnlyOpts = opts.withFrontier(testOnlySeeds, Set.of(testType.nodeId()));
        List<GraphTraversalHit> testCached = store.traverseGeneration(
                REPO, GEN, Set.of(testType.nodeId()), List.of("WorkflowServiceTest"), testOnlyOpts, true);
        List<GraphTraversalHit> testSql = store.traverseGeneration(
                REPO, GEN, Set.of(testType.nodeId()), List.of("WorkflowServiceTest"), testOnlyOpts, false);
        assertEquals(testCached, testSql, "Test-only seed snapshot and SQL traversal must match identically");
        Set<String> testReached = testCached.stream().map(GraphTraversalHit::nodeId).collect(java.util.stream.Collectors.toSet());
        assertTrue(testReached.contains("m-test-heavy") && testReached.contains("m-noisy"),
                "Test-only seeds must traverse from test methods into targets: " + testReached);
    }

    private static boolean matchesAnySqlLikePredicate(GraphNodeRecord n, List<String> cols, List<String> pats) {
        int count = Math.min(cols.size(), pats.size());
        for (int i = 0; i < count; i++) {
            String col = cols.get(i);
            String val = switch (col) {
                case "element_name" -> n.elementName();
                case "identity_key" -> n.identityKey();
                case "class_name" -> n.className();
                default -> null;
            };
            if (val != null && sqlLikeMatches(val, pats.get(i))) {
                return true;
            }
        }
        return false;
    }

    private static boolean sqlLikeMatches(String value, String pattern) {
        StringBuilder regex = new StringBuilder("^");
        boolean escaped = false;
        for (int i = 0; i < pattern.length(); i++) {
            char ch = pattern.charAt(i);
            if (escaped) {
                regex.append(java.util.regex.Pattern.quote(String.valueOf(ch)));
                escaped = false;
            } else if (ch == '\\') {
                escaped = true;
            } else if (ch == '%') {
                regex.append(".*");
            } else if (ch == '_') {
                regex.append('.');
            } else {
                regex.append(java.util.regex.Pattern.quote(String.valueOf(ch)));
            }
        }
        regex.append('$');
        return java.util.regex.Pattern.compile(regex.toString(), java.util.regex.Pattern.DOTALL)
                .matcher(value).matches();
    }
}
