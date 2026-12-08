package com.shravan.jcode_intelligence.graph;

import java.util.List;

/**
 * Ranked candidate node reached during bounded multi-hop graph traversal, carrying
 * its best path score, hop distance, and formatted path triplets.
 */
public record GraphTraversalHit(
        String nodeId,
        double score,
        int hops,
        GraphNodeRecord node,
        List<String> triplets
) {
    public GraphTraversalHit {
        triplets = triplets != null ? List.copyOf(triplets) : List.of();
    }
}
