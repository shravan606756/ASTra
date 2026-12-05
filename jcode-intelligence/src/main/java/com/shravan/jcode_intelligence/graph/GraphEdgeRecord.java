package com.shravan.jcode_intelligence.graph;

/**
 * Immutable code-graph edge connecting deterministic source and target node UUIDs
 * within a single generation, carrying confidence tier and traversal weight.
 */
public record GraphEdgeRecord(
        String repositoryId,
        String generationId,
        String edgeId,
        String sourceNodeId,
        String targetNodeId,
        GraphEdgeKind edgeKind,
        String resolutionMode,
        String sourceChunkId,
        String targetChunkId,
        String filePath,
        int callLine,
        int callColumn,
        String calleeOwnerFqn,
        String calleeIdentityKey,
        String snippet,
        int edgeTier,
        double edgeWeight
) {
    public GraphEdgeRecord(
            String repositoryId,
            String generationId,
            String edgeId,
            String sourceNodeId,
            String targetNodeId,
            GraphEdgeKind edgeKind,
            String resolutionMode,
            String sourceChunkId,
            String targetChunkId,
            String filePath,
            int callLine,
            int callColumn,
            String calleeOwnerFqn,
            String calleeIdentityKey,
            String snippet) {
        this(repositoryId, generationId, edgeId, sourceNodeId, targetNodeId, edgeKind, resolutionMode,
                sourceChunkId, targetChunkId, filePath, callLine, callColumn,
                calleeOwnerFqn, calleeIdentityKey, snippet,
                defaultTier(edgeKind, resolutionMode),
                defaultWeight(edgeKind, resolutionMode));
    }

    public static int defaultTier(GraphEdgeKind kind, String resolutionMode) {
        if ("FAN_OUT".equals(resolutionMode)
                || "OVERRIDE_FAN_OUT".equals(resolutionMode)
                || "INHERITED".equals(resolutionMode)) {
            return 2;
        }
        if ("HEURISTIC".equals(resolutionMode) || "WEAK".equals(resolutionMode)) {
            return 3;
        }
        return 1;
    }

    public static double defaultWeight(GraphEdgeKind kind, String resolutionMode) {
        if ("HEURISTIC".equals(resolutionMode) || "WEAK".equals(resolutionMode)) {
            return 0.25;
        }
        if ("FAN_OUT".equals(resolutionMode) || "OVERRIDE_FAN_OUT".equals(resolutionMode)) {
            return 0.80;
        }
        if ("INHERITED".equals(resolutionMode)) {
            return 0.85;
        }
        if (kind == GraphEdgeKind.EXTENDS || kind == GraphEdgeKind.IMPLEMENTS
                || kind == GraphEdgeKind.METHOD_REF || kind == GraphEdgeKind.INTERFACE_DISPATCH) {
            return 0.95;
        }
        return 1.0;
    }
}
