package com.shravan.astra.graph;

import com.shravan.astra.model.graph.GraphEdgeKind;
import com.shravan.astra.model.graph.GraphPath;
import com.shravan.astra.model.graph.GraphPathStep;
import com.shravan.astra.model.graph.WeightedGraphSeed;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class GraphProvenanceTest {

    @Test
    void pathRetainsOrderedStepsAndSeparatesReliabilityFromTraversalScore() {
        var first = new GraphPathStep("first", GraphEdgeKind.CALLS, "OUTGOING", "RESOLVED", 1, 0.5,
                "entry", "helper", "Entry.run", "Helper.load");
        var second = new GraphPathStep("second", GraphEdgeKind.CALLS, "OUTGOING", "RESOLVED", 2, 0.5,
                "helper", "store", "Helper.load", "Store.read");
        var steps = new ArrayList<>(List.of(first, second));
        var path = GraphPath.of("entry", "EXPLICIT", 0.8, "graph-index", steps, 0.9, 0.5);
        steps.clear();

        assertEquals(2, path.hops());
        assertEquals(2, path.pathTier());
        assertEquals(0.05, path.pathConfidence(), 1e-12);
        assertEquals(0.9, path.traversalScore(), 1e-12);
        assertEquals(List.of("Entry.run -[CALLS]-> Helper.load", "Helper.load -[CALLS]-> Store.read"),
                path.toTriplets());
    }

    @Test
    void missingTierOnIntermediateEdgeLeavesWholePathUnverified() {
        var first = new GraphPathStep("unknown", GraphEdgeKind.CALLS, "OUTGOING", "", null, 0.9,
                "entry", "helper", "Entry.run", "Helper.load");
        var second = new GraphPathStep("resolved", GraphEdgeKind.CALLS, "OUTGOING", "RESOLVED", 1, 1.0,
                "helper", "store", "Helper.load", "Store.read");
        var path = GraphPath.of("entry", "EXPLICIT", 1.0, "graph-index", List.of(first, second), 0.95, 1.0);

        assertNull(path.pathTier());
        assertEquals(0.9, path.pathConfidence(), 1e-12);
    }

    @Test
    void cacheIdentityPreservesFieldBoundariesAndAnchorStatus() {
        var origin = WeightedGraphSeed.SeedOrigin.SYMBOL_FALLBACK;
        var first = new WeightedGraphSeed("seed", "node|symbol", "next", null, null, origin, 0.8, false);
        var shifted = new WeightedGraphSeed("seed", "node", "symbol|next", null, null, origin, 0.8, false);
        var anchor = new WeightedGraphSeed("seed", "node|symbol", "next", null, null, origin, 0.8, true);

        assertNotEquals(first.canonicalCacheToken(), shifted.canonicalCacheToken());
        assertNotEquals(first.canonicalCacheToken(), anchor.canonicalCacheToken());
    }
}
