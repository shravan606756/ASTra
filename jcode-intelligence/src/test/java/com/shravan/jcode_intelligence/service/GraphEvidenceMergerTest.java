package com.shravan.jcode_intelligence.service;

import com.shravan.jcode_intelligence.graph.GraphEdgeKind;
import com.shravan.jcode_intelligence.graph.GraphPath;
import com.shravan.jcode_intelligence.graph.GraphPathStep;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GraphEvidenceMergerTest {

    @Test
    void boundedMergeKeepsIndependentOverloadAheadOfHigherScoringAlias() {
        var primaryPaths = IntStream.range(0, 6)
                .mapToObj(i -> incomingPath("seed-string", "edge-" + i, "Parser.parse(String)", 0.90 - i * 0.01))
                .toList();
        var alias = incomingPath("alias-chunk", "alias-edge", "Parser.parse( String )", 0.80);
        var overload = incomingPath("seed-int", "int-edge", "Parser.parse(int)", 0.40);
        var additionalPaths = List.of(alias, overload);
        var expected = List.of(primaryPaths.get(0), primaryPaths.get(1), primaryPaths.get(2),
                primaryPaths.get(3), primaryPaths.get(4), overload);

        assertEquals(expected, GraphEvidenceMerger.mergePaths(primaryPaths, additionalPaths));
        assertEquals(expected, GraphEvidenceMerger.mergePaths(additionalPaths, primaryPaths));
    }

    @Test
    void repeatedPathKeepsHigherConfidenceWhenTraversalScoresTie() {
        var first = incomingPath("seed", "edge", "Parser.parse(String)", 0.7);
        var stronger = GraphPath.of(first.seedNodeId(), first.seedOrigin(), 1.0, first.generationId(),
                first.steps(), first.traversalScore(), 1.0);

        assertEquals(List.of(stronger), GraphEvidenceMerger.mergePaths(List.of(first), List.of(stronger)));
        assertEquals(List.of(stronger), GraphEvidenceMerger.mergePaths(List.of(stronger), List.of(first)));
    }

    private static GraphPath incomingPath(String seedId, String edgeId, String targetBinding, double score) {
        var step = new GraphPathStep(edgeId, GraphEdgeKind.CALLS, "INCOMING", "RESOLVED", 1, 0.8,
                "caller", seedId, "Importer.run", "Parser.parse", "Importer.run()", targetBinding);
        return GraphPath.of(seedId, "EXPLICIT", 0.9, "graph-index", List.of(step), score, 0.85);
    }
}
