package com.shravan.astra.model.graph;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Bounded traversal configuration for multi-hop graph candidate expansion, optionally
 * carrying a plan-conditioned {@link EdgeTraversalProfile.TraversalRelationPolicy},
 * bounded weighted seed frontier, explicitly resolved hub anchor identities, and optional
 * normalized query tokens used to break ties among synthetic type-owned entry methods.
 */
public record GraphTraversalOptions(
        int maxHops,
        double hopDecay,
        double minScoreThreshold,
        int maxTier,
        int maxFanoutPerNode,
        int maxVisitedNodes,
        int maxCandidates,
        EdgeTraversalProfile profile,
        EdgeTraversalProfile.TraversalRelationPolicy relationPolicy,
        List<WeightedGraphSeed> weightedSeeds,
        Set<String> explicitAnchorIds,
        List<String> queryTokens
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
                EdgeTraversalProfile.BALANCED, EdgeTraversalProfile.TraversalRelationPolicy.PROFILE_DEFAULT,
                List.of(), Set.of(), List.of());
    }

    /**
     * Backward-compatible 8-argument constructor defaulting to {@code PROFILE_DEFAULT}.
     */
    public GraphTraversalOptions(
            int maxHops,
            double hopDecay,
            double minScoreThreshold,
            int maxTier,
            int maxFanoutPerNode,
            int maxVisitedNodes,
            int maxCandidates,
            EdgeTraversalProfile profile
    ) {
        this(maxHops, hopDecay, minScoreThreshold, maxTier, maxFanoutPerNode, maxVisitedNodes, maxCandidates,
                profile, EdgeTraversalProfile.TraversalRelationPolicy.PROFILE_DEFAULT,
                List.of(), Set.of(), List.of());
    }

    /**
     * Backward-compatible 11-argument constructor omitting query tokens.
     */
    public GraphTraversalOptions(
            int maxHops,
            double hopDecay,
            double minScoreThreshold,
            int maxTier,
            int maxFanoutPerNode,
            int maxVisitedNodes,
            int maxCandidates,
            EdgeTraversalProfile profile,
            EdgeTraversalProfile.TraversalRelationPolicy relationPolicy,
            List<WeightedGraphSeed> weightedSeeds,
            Set<String> explicitAnchorIds
    ) {
        this(maxHops, hopDecay, minScoreThreshold, maxTier, maxFanoutPerNode, maxVisitedNodes, maxCandidates,
                profile, relationPolicy, weightedSeeds, explicitAnchorIds, List.of());
    }

    public static GraphTraversalOptions defaults() {
        return new GraphTraversalOptions(2, 0.85, 0.25, 2, 16, 200, 20, EdgeTraversalProfile.BALANCED);
    }

    public GraphTraversalOptions withProfile(EdgeTraversalProfile targetProfile) {
        return new GraphTraversalOptions(
                maxHops, hopDecay, minScoreThreshold, maxTier, maxFanoutPerNode, maxVisitedNodes, maxCandidates,
                targetProfile != null ? targetProfile : EdgeTraversalProfile.BALANCED,
                relationPolicy, weightedSeeds, explicitAnchorIds, queryTokens
        );
    }

    public GraphTraversalOptions withRelationPolicy(EdgeTraversalProfile.TraversalRelationPolicy targetPolicy) {
        return new GraphTraversalOptions(
                maxHops, hopDecay, minScoreThreshold, maxTier, maxFanoutPerNode, maxVisitedNodes, maxCandidates,
                profile,
                targetPolicy != null ? targetPolicy : EdgeTraversalProfile.TraversalRelationPolicy.PROFILE_DEFAULT,
                weightedSeeds, explicitAnchorIds, queryTokens
        );
    }

    public GraphTraversalOptions withFrontier(Collection<WeightedGraphSeed> seeds, Collection<String> anchorIds) {
        List<WeightedGraphSeed> copySeeds = seeds != null ? List.copyOf(seeds) : List.of();
        Set<String> copyAnchors = new LinkedHashSet<>();
        if (anchorIds != null) {
            for (String a : anchorIds) {
                if (a != null && !a.isBlank()) {
                    copyAnchors.add(a.trim());
                }
            }
        }
        return new GraphTraversalOptions(
                maxHops, hopDecay, minScoreThreshold, maxTier, maxFanoutPerNode, maxVisitedNodes, maxCandidates,
                profile, relationPolicy, copySeeds, Set.copyOf(copyAnchors), queryTokens
        );
    }

    /** Returns a copy carrying normalized bounded query relevance tokens. */
    public GraphTraversalOptions withQueryTokens(Collection<String> tokens) {
        return new GraphTraversalOptions(
                maxHops, hopDecay, minScoreThreshold, maxTier, maxFanoutPerNode, maxVisitedNodes, maxCandidates,
                profile, relationPolicy, weightedSeeds, explicitAnchorIds, normalizeTokens(tokens)
        );
    }

    private static List<String> normalizeTokens(Collection<String> rawTokens) {
        if (rawTokens == null || rawTokens.isEmpty()) {
            return List.of();
        }
        Set<String> dedup = new LinkedHashSet<>();
        for (String token : rawTokens) {
            if (token != null && !token.isBlank()) {
                dedup.add(token.trim().toLowerCase(java.util.Locale.ROOT));
                if (dedup.size() >= 32) {
                    break;
                }
            }
        }
        return List.copyOf(dedup);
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
        relationPolicy = (relationPolicy != null)
                ? relationPolicy
                : EdgeTraversalProfile.TraversalRelationPolicy.PROFILE_DEFAULT;
        weightedSeeds = (weightedSeeds != null) ? List.copyOf(weightedSeeds) : List.of();
        explicitAnchorIds = (explicitAnchorIds != null) ? Set.copyOf(explicitAnchorIds) : Set.of();
        queryTokens = normalizeTokens(queryTokens);
    }
}
