package com.shravan.astra.service.evaluation.ablation;

import com.shravan.astra.config.RetrievalConfig.HeuristicRankingMode;
import com.shravan.astra.model.graph.GraphEdgeKind;
import java.util.List;

/**
 * Execution options controlling ablation repetition, candidate budget, traversal/depth modes,
 * heuristic scoring mode, and optional isolated rank-only {@code LEGACY} scoring.
 *
 * <p>A cycle runs every cyclic permutation once per query. Zero candidate cap uses configured depth.
 * When {@code legacyRankOnly} is {@code false} (default), {@code LEGACY} scoring matches live
 * production behavior; when {@code true} and {@code scoringMode} is {@code LEGACY}, graph-only
 * score extraction, consensus nudges, strong discovery slots, and selective 1-hop slots are disabled.
 */
public record AblationRunOptions(int cycles, long seed, int candidateCap, boolean fixedTraversal,
                                 boolean productionDepth, HeuristicRankingMode scoringMode,
                                 boolean legacyRankOnly) {
    /**
     * Creates run options defaulting {@code legacyRankOnly} to {@code false} (production-faithful
     * {@code LEGACY} reranking).
     */
    public AblationRunOptions(int cycles, long seed, int candidateCap, boolean fixedTraversal,
                              boolean productionDepth, HeuristicRankingMode scoringMode) {
        this(cycles, seed, candidateCap, fixedTraversal, productionDepth, scoringMode, false);
    }

    public AblationRunOptions {
        if (cycles < 1 || candidateCap < 0) throw new IllegalArgumentException("Invalid cycles or candidate cap");
    }

    public static List<AblationArm> arms(String selection) {
        return switch (selection.toLowerCase(java.util.Locale.ROOT)) {
            case "paired", "matched" -> List.of(AblationArm.A5, AblationArm.A6, AblationArm.A9);
            case "standard", "suite" -> AblationArm.standardSequence();
            case "mechanisms", "mechanism" -> AblationArm.mechanisms();
            case "scoring", "legacy-vs-structured" -> List.of(AblationArm.A6, AblationArm.A9);
            default -> java.util.Arrays.stream(selection.split(",", -1))
                    .map(name -> AblationArm.valueOf(name.trim().toUpperCase(java.util.Locale.ROOT))).toList();
        };
    }

    public record Mechanisms(boolean weightedSeedsEnabled, boolean queryPlanningEnabled,
                             boolean edgeConfidenceAndCallSiteCategoryEnabled,
                             boolean confidenceDependentRerankingEnabled,
                             boolean focusedArchitectureRetrievalEnabled, List<GraphEdgeKind> excludedEdges) {
        public static Mechanisms forArm(AblationArm arm) {
            List<GraphEdgeKind> excluded = switch (arm) {
                case CALLS_ONLY -> List.of(GraphEdgeKind.EXTENDS, GraphEdgeKind.IMPLEMENTS, GraphEdgeKind.OVERRIDES);
                case NO_OVERRIDE -> List.of(GraphEdgeKind.OVERRIDES);
                case NO_INHERITANCE -> List.of(GraphEdgeKind.EXTENDS, GraphEdgeKind.IMPLEMENTS);
                default -> List.of();
            };
            return new Mechanisms(arm != AblationArm.UNWEIGHTED_SEEDS, arm != AblationArm.NO_QUERY_PLAN,
                    arm != AblationArm.UNIFORM_CONFIDENCE, arm != AblationArm.NO_CONFIDENCE_RERANK,
                    arm != AblationArm.NO_FOCUSED_ARCHITECTURE, excluded);
        }
    }
}
