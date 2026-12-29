package com.shravan.astra.model.graph;

/**
 * Single edge transition within a bounded graph traversal path.
 *
 * <p>Stores the edge identity, kind, traversal direction, resolution mode, stored confidence tier
 * ({@code null} when unknown/missing), bounded stored edge weight reliability, endpoints,
 * per-site distinct outgoing target count (null for incomplete adjacency or unknown sites), and
 * human-readable source/target labels used to derive triplet lines directly.
 */
public record GraphPathStep(
        String edgeId,
        GraphEdgeKind edgeKind,
        String direction,
        String resolutionMode,
        Integer edgeTier,
        double edgeWeight,
        String sourceNodeId,
        String targetNodeId,
        String sourceLabel,
        String targetLabel,
        String sourceBinding,
        String targetBinding,
        Integer dispatchFanOutCount
) {
    /** Builds a step without a verified dispatch count. */
    public GraphPathStep(String edgeId, GraphEdgeKind edgeKind, String direction, String resolutionMode,
                         Integer edgeTier, double edgeWeight, String sourceNodeId, String targetNodeId,
                         String sourceLabel, String targetLabel, String sourceBinding, String targetBinding) {
        this(edgeId, edgeKind, direction, resolutionMode, edgeTier, edgeWeight, sourceNodeId, targetNodeId,
                sourceLabel, targetLabel, sourceBinding, targetBinding, null);
    }

    public GraphPathStep(String edgeId, GraphEdgeKind edgeKind, String direction, String resolutionMode,
                         Integer edgeTier, double edgeWeight, String sourceNodeId, String targetNodeId,
                         String sourceLabel, String targetLabel) {
        this(edgeId, edgeKind, direction, resolutionMode, edgeTier, edgeWeight, sourceNodeId, targetNodeId,
                sourceLabel, targetLabel, sourceLabel, targetLabel);
    }

    public GraphPathStep {
        if (!Integer.valueOf(2).equals(edgeTier) || dispatchFanOutCount != null && dispatchFanOutCount <= 0) {
            dispatchFanOutCount = null;
        }
        edgeId = edgeId != null ? edgeId : "";
        direction = direction != null ? direction : "";
        resolutionMode = resolutionMode != null ? resolutionMode : "";
        edgeTier = (edgeTier != null && edgeTier > 0) ? edgeTier : null;
        edgeWeight = clampWeight(edgeWeight);
        sourceNodeId = sourceNodeId != null ? sourceNodeId : "";
        targetNodeId = targetNodeId != null ? targetNodeId : "";
        sourceLabel = sanitizeLine(sourceLabel != null && !sourceLabel.isBlank() ? sourceLabel : sourceNodeId);
        sourceBinding = sanitizeLine(sourceBinding);
        targetBinding = sanitizeLine(targetBinding);
        targetLabel = sanitizeLine(targetLabel != null && !targetLabel.isBlank() ? targetLabel : targetNodeId);
    }

    /**
     * Derives the human-readable triplet line directly from this path step.
     */
    public String toTriplet() {
        String predicate = edgeKind != null ? edgeKind.name() : "RELATED_TO";
        return sourceLabel + " -[" + predicate + "]-> " + targetLabel;
    }

    private static double clampWeight(double value) {
        if (Double.isNaN(value) || value <= 0.0) {
            return 0.0;
        }
        return Math.min(1.0, value);
    }

    private static String sanitizeLine(String value) {
        return value == null ? "" : value.replace('\r', ' ').replace('\n', ' ').trim();
    }
}
