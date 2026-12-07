package com.shravan.jcode_intelligence.graph;

/**
 * Bounded traversal configuration for multi-hop graph candidate expansion.
 */
public record GraphTraversalOptions(
        int maxHops,
        double hopDecay,
        double minScoreThreshold,
        int maxTier,
        int maxFanoutPerNode,
        int maxVisitedNodes,
        int maxCandidates,
        EdgeTraversalProfile profile
) {
    /**
     * Backward-compatible 7-argument constructor defaulting to {@link EdgeTraversalProfile#BALANCED}.
     */
    public GraphTraversalOptions(
            int maxHops,
            double hopDecay,
            double minScoreThreshold,
            int maxTier,
            int maxFanoutPerNode,
            int maxVisitedNodes,
            int maxCandidates
    ) {
        this(maxHops, hopDecay, minScoreThreshold, maxTier, maxFanoutPerNode, maxVisitedNodes, maxCandidates,
                EdgeTraversalProfile.BALANCED);
    }

    public static GraphTraversalOptions defaults() {
        return new GraphTraversalOptions(2, 0.85, 0.25, 2, 32, 200, 20, EdgeTraversalProfile.BALANCED);
    }

    public GraphTraversalOptions withProfile(EdgeTraversalProfile targetProfile) {
        return new GraphTraversalOptions(
                maxHops, hopDecay, minScoreThreshold, maxTier, maxFanoutPerNode, maxVisitedNodes, maxCandidates,
                targetProfile != null ? targetProfile : EdgeTraversalProfile.BALANCED
        );
    }

    public GraphTraversalOptions {
        if (maxHops < 1) {
            throw new IllegalArgumentException("maxHops must be >= 1");
        }
        if (Double.isNaN(hopDecay) || hopDecay <= 0.0 || hopDecay >= 1.0) {
            throw new IllegalArgumentException("hopDecay must be in (0.0, 1.0)");
        }
        if (Double.isNaN(minScoreThreshold) || minScoreThreshold < 0.0) {
            throw new IllegalArgumentException("minScoreThreshold must be >= 0.0");
        }
        if (maxTier < 1) {
            throw new IllegalArgumentException("maxTier must be >= 1");
        }
        if (maxFanoutPerNode < 1) {
            throw new IllegalArgumentException("maxFanoutPerNode must be >= 1");
        }
        if (maxVisitedNodes < 1) {
            throw new IllegalArgumentException("maxVisitedNodes must be >= 1");
        }
        if (maxCandidates < 1) {
            throw new IllegalArgumentException("maxCandidates must be >= 1");
        }
        profile = (profile != null) ? profile : EdgeTraversalProfile.BALANCED;
    }
}
