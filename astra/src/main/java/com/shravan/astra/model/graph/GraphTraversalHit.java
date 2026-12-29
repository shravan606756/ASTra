package com.shravan.astra.model.graph;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Ranked candidate node reached during bounded multi-hop graph traversal, carrying
 * its best traversal score, hop distance, formatted path triplets, bounded immutable
 * {@link GraphPath} provenance records, separate path confidence, effective path tier,
 * and source graph generation identity. Dispatch counts belong exclusively to path steps.
 */
public record GraphTraversalHit(
        String nodeId,
        double score,
        int hops,
        GraphNodeRecord node,
        List<String> triplets,
        List<GraphPath> paths,
        double pathConfidence,
        Integer edgeTier,
        String generationId
) {
    /**
     * Backward-compatible 5-argument constructor. Missing path records leave {@code edgeTier}
     * and step provenance unknown ({@code null}) without injecting fake defaults.
     */
    public GraphTraversalHit(String nodeId, double score, int hops, GraphNodeRecord node, List<String> triplets) {
        this(nodeId, score, hops, node, triplets, List.of(), clamp01(score), null, null);
    }

    public GraphTraversalHit {
        paths = paths != null ? List.copyOf(paths) : List.of();
        if ((triplets == null || triplets.isEmpty()) && !paths.isEmpty()) {
            // Derive primary hit triplets directly from the winning path so triplet count aligns with hit hops;
            // supporting multi-seed paths remain accessible on hit.paths() and are merged downstream by GraphEvidenceMerger.
            GraphPath primary = paths.get(0);
            triplets = primary != null ? List.copyOf(primary.toTriplets()) : List.of();
        } else {
            triplets = triplets != null ? List.copyOf(triplets) : List.of();
        }
        if ((generationId == null || generationId.isBlank()) && !paths.isEmpty()) {
            for (GraphPath path : paths) {
                if (path != null && path.generationId() != null && !path.generationId().isBlank()) {
                    generationId = path.generationId();
                    break;
                }
            }
        } else if (generationId != null) {
            generationId = generationId.isBlank() ? null : generationId.trim();
        }
        if (edgeTier != null && edgeTier <= 0) {
            edgeTier = null;
        }
        if (!paths.isEmpty()) {
            GraphPath best = paths.get(0);
            if (edgeTier == null && best.pathTier() != null) {
                edgeTier = best.pathTier();
            }
            double maxPathConf = 0.0;
            for (GraphPath p : paths) {
                if (p != null && p.pathConfidence() > maxPathConf) {
                    maxPathConf = p.pathConfidence();
                }
            }
            if (pathConfidence <= 0.0 && maxPathConf > 0.0) {
                pathConfidence = maxPathConf;
            }
        }
        pathConfidence = clamp01(pathConfidence);
    }

    public GraphTraversalHit withGenerationId(String targetGenerationId) {
        String cleanGen = (targetGenerationId != null && !targetGenerationId.isBlank())
                ? targetGenerationId.trim()
                : null;
        if (cleanGen == null && this.generationId == null) {
            return this;
        }
        List<GraphPath> updatedPaths = paths.stream()
                .map(p -> (p.generationId() == null && cleanGen != null)
                        ? new GraphPath(p.seedNodeId(), p.seedOrigin(), p.seedConfidence(), cleanGen,
                                p.steps(), p.hops(), p.traversalScore(), p.pathConfidence(), p.pathTier(), p.repositoryId())
                        : p)
                .toList();
        String effGen = this.generationId != null ? this.generationId : cleanGen;
        return new GraphTraversalHit(nodeId, score, hops, node, triplets, updatedPaths, pathConfidence,
                edgeTier, effGen);
    }

    private static double clamp01(double value) {
        if (Double.isNaN(value) || value <= 0.0) {
            return 0.0;
        }
        return Math.min(1.0, value);
    }
}
