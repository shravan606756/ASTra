package com.shravan.astra.model.graph;

import java.util.List;

/**
 * Immutable bounded path from a weighted seed node to a reached graph candidate (or corroborated seed).
 *
 * <p>Keeps path reliability confidence ({@code seedConfidence * product(edgeReliability) * hopDecay})
 * separate from the direction/degree-adjusted {@code traversalScore}, derives {@code pathTier}
 * as {@code max(edge.tier)} across steps ({@code null} if empty or any step lacks a valid tier),
 * and preserves optional {@code seedFragmentGroup} provenance when traversal begins from a
 * {@code METHOD_FRAGMENT} node.
 */
public record GraphPath(
        String seedNodeId,
        String seedOrigin,
        double seedConfidence,
        String generationId,
        List<GraphPathStep> steps,
        int hops,
        double traversalScore,
        double pathConfidence,
        Integer pathTier,
        String repositoryId,
        String seedFragmentGroup
) {
    /** Backward-compatible constructor omitting {@code repositoryId} and {@code seedFragmentGroup}. */
    public GraphPath(String seedNodeId, String seedOrigin, double seedConfidence, String generationId,
                     List<GraphPathStep> steps, int hops, double traversalScore, double pathConfidence, Integer pathTier) {
        this(seedNodeId, seedOrigin, seedConfidence, generationId, steps, hops, traversalScore, pathConfidence, pathTier, null, null);
    }

    /** Backward-compatible constructor omitting {@code seedFragmentGroup}. */
    public GraphPath(String seedNodeId, String seedOrigin, double seedConfidence, String generationId,
                     List<GraphPathStep> steps, int hops, double traversalScore, double pathConfidence, Integer pathTier,
                     String repositoryId) {
        this(seedNodeId, seedOrigin, seedConfidence, generationId, steps, hops, traversalScore, pathConfidence, pathTier, repositoryId, null);
    }

    public GraphPath {
        seedNodeId = seedNodeId != null ? seedNodeId : "";
        seedOrigin = (seedOrigin != null && !seedOrigin.isBlank()) ? seedOrigin : "EXPLICIT";
        seedConfidence = clamp01(seedConfidence);
        repositoryId = repositoryId != null && !repositoryId.isBlank() ? repositoryId.trim() : null;
        generationId = (generationId != null && !generationId.isBlank()) ? generationId.trim() : null;
        seedFragmentGroup = seedFragmentGroup != null && !seedFragmentGroup.isBlank() ? seedFragmentGroup.trim() : null;
        List<GraphPathStep> safeSteps = steps != null ? List.copyOf(steps) : List.of();
        steps = safeSteps;
        hops = safeSteps.size();
        traversalScore = Double.isNaN(traversalScore) ? 0.0 : Math.max(0.0, traversalScore);
        pathConfidence = clamp01(pathConfidence);
        pathTier = derivePathTier(safeSteps);
    }

    /**
     * Returns {@code true} when this path originated from a type-declaration-to-entry-method
     * synthetic ownership resolution rather than a direct AST call edge.
     */
    public boolean usesSyntheticTypeOwnership() {
        return WeightedGraphSeed.SeedOrigin.TYPE_OWNED_ENTRY_METHOD.name().equals(seedOrigin);
    }

    public static GraphPath of(String seedNodeId,
                               String seedOrigin,
                               double seedConfidence,
                               String generationId,
                               List<GraphPathStep> steps,
                               double traversalScore,
                               double hopDecay) {
        List<GraphPathStep> safeSteps = steps != null ? List.copyOf(steps) : List.of();
        double safeSeedConf = clamp01(seedConfidence);
        double reliability = safeSeedConf;
        for (GraphPathStep step : safeSteps) {
            reliability *= clamp01(step.edgeWeight());
        }
        double effectiveDecay = (!Double.isNaN(hopDecay) && hopDecay > 0.0 && hopDecay <= 1.0) ? hopDecay : 0.85;
        double confidence = clamp01(reliability * Math.pow(effectiveDecay, safeSteps.size()));
        Integer tier = derivePathTier(safeSteps);
        return new GraphPath(
                seedNodeId,
                seedOrigin,
                safeSeedConf,
                generationId,
                safeSteps,
                safeSteps.size(),
                traversalScore,
                confidence,
                tier
        );
    }

    public static Integer derivePathTier(List<GraphPathStep> steps) {
        if (steps == null || steps.isEmpty()) {
            return null;
        }
        int weakestTier = 0;
        for (GraphPathStep step : steps) {
            if (step == null || step.edgeTier() == null || step.edgeTier() <= 0) {
                return null;
            }
            if (step.edgeTier() > weakestTier) {
                weakestTier = step.edgeTier();
            }
        }
        return weakestTier > 0 ? weakestTier : null;
    }

    public List<String> edgeIds() {
        return steps.stream().map(GraphPathStep::edgeId).toList();
    }

    public List<GraphEdgeKind> edgeKinds() {
        return steps.stream().map(GraphPathStep::edgeKind).toList();
    }

    public List<String> directions() {
        return steps.stream().map(GraphPathStep::direction).toList();
    }

    public List<String> resolutionModes() {
        return steps.stream().map(GraphPathStep::resolutionMode).toList();
    }

    public List<Integer> edgeTiers() {
        return steps.stream().map(GraphPathStep::edgeTier).toList();
    }

    public List<Double> edgeWeights() {
        return steps.stream().map(GraphPathStep::edgeWeight).toList();
    }

    public List<String> toTriplets() {
        return steps.stream().map(GraphPathStep::toTriplet).toList();
    }

    /**
     * Canonical declaration identity for seed diversity. Production paths carry
     * fully qualified endpoint bindings including signatures. Legacy display labels
     * are a conservative fallback and an absent seed ID never supplies a witness.
     */
    public String canonicalSeedKey() {
        if (seedNodeId.isBlank()) return "";
        if (steps.isEmpty()) return seedNodeId;
        GraphPathStep first = steps.getFirst();
        String binding = "INCOMING".equalsIgnoreCase(first.direction()) ? first.targetBinding() : first.sourceBinding();
        return binding.isBlank() ? seedNodeId : binding.replaceAll("\\s+", "").replace("(void)", "()");
    }

    public String canonicalPathKey() {
        if (steps.isEmpty()) {
            return seedNodeId;
        }
        StringBuilder sb = new StringBuilder(seedNodeId).append(':');
        for (int i = 0; i < steps.size(); i++) {
            if (i > 0) {
                sb.append('|');
            }
            sb.append(steps.get(i).edgeId());
        }
        return sb.toString();
    }

    public String canonicalEdgeSequenceKey() {
        if (steps.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < steps.size(); i++) {
            if (i > 0) {
                sb.append('|');
            }
            sb.append(steps.get(i).edgeId());
        }
        return sb.toString();
    }

    private static double clamp01(double value) {
        if (Double.isNaN(value) || value <= 0.0) {
            return 0.0;
        }
        return Math.min(1.0, value);
    }
}
