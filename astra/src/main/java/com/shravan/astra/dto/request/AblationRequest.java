package com.shravan.astra.dto.request;

import com.shravan.astra.dto.response.AblationReport.WarmColdState;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * Request payload defining a controlled multi-arm ablation experiment, dataset selection,
 * prompt/candidate budgets, scoring mode, and optional isolated rank-only {@code LEGACY} toggle.
 */
public record AblationRequest(String repositoryId, String suiteName, String datasetPath, String arms,
                              WarmColdState cacheMode, Integer cycles, Long seed, Integer candidateCap,
                              Integer topK, Integer contextDocuments, Integer contextCharacters,
                              String outputDirectory, String scoring, String traversal, String depth,
                              Boolean persist,
                              @Schema(types = {"boolean", "null"},
                                      description = "When true and scoring resolves to LEGACY, disables graph-only score extraction, graph consensus nudges, strong discovery slots, and selective 1-hop graph slots for isolated rank-only LEGACY evaluation. Defaults to false (production-faithful LEGACY).",
                                      example = "false")
                              Boolean legacyRankOnly) {
    /** Creates a request with default persistence and production-faithful {@code LEGACY} behavior. */
    public AblationRequest(String repositoryId, String suiteName, String datasetPath, String arms,
                           WarmColdState cacheMode, Integer cycles, Long seed, Integer candidateCap,
                           Integer topK, Integer contextDocuments, Integer contextCharacters,
                           String outputDirectory, String scoring, String traversal, String depth) {
        this(repositoryId, suiteName, datasetPath, arms, cacheMode, cycles, seed, candidateCap,
                topK, contextDocuments, contextCharacters, outputDirectory, scoring, traversal, depth, null, null);
    }

    /** Creates a request defaulting {@code legacyRankOnly} to {@code false} (production-faithful {@code LEGACY}). */
    public AblationRequest(String repositoryId, String suiteName, String datasetPath, String arms,
                           WarmColdState cacheMode, Integer cycles, Long seed, Integer candidateCap,
                           Integer topK, Integer contextDocuments, Integer contextCharacters,
                           String outputDirectory, String scoring, String traversal, String depth,
                           Boolean persist) {
        this(repositoryId, suiteName, datasetPath, arms, cacheMode, cycles, seed, candidateCap,
                topK, contextDocuments, contextCharacters, outputDirectory, scoring, traversal, depth, persist, null);
    }

    public boolean persistExport() {
        return persist == null || persist;
    }

    /** Returns whether isolated rank-only {@code LEGACY} scoring was explicitly requested (default {@code false}). */
    public boolean isLegacyRankOnly() {
        return Boolean.TRUE.equals(legacyRankOnly);
    }

    public AblationRequest {
        if (repositoryId == null || !repositoryId.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]*"))
            throw new IllegalArgumentException("Invalid repositoryId");
        if (datasetPath != null && suiteName != null) throw new IllegalArgumentException("Select one dataset");
        if (datasetPath == null && suiteName == null) suiteName = "javaparser-graph-rag";
        if (arms == null) arms = "standard";
        if (arms.equalsIgnoreCase("standard-suite")) arms = "standard";
        if (arms.equalsIgnoreCase("mechanism-ablation")) arms = "mechanisms";
        if (arms.equalsIgnoreCase("mechanism-suite")) arms = "mechanisms";
        if (arms.equalsIgnoreCase("mechanism")) arms = "mechanisms";
        if (arms.equalsIgnoreCase("legacy-vs-structured")) arms = "scoring";
        if (cacheMode == null) cacheMode = WarmColdState.WARM;
        cycles = bounded(cycles, 1, 100);
        seed = seed == null ? 83L : seed;
        if (candidateCap != null) bounded(candidateCap, 1, 10000);
        topK = bounded(topK, 50, 1000);
        if (candidateCap != null && topK > candidateCap && !"production".equalsIgnoreCase(depth))
            throw new IllegalArgumentException("Fixed topK exceeds candidate cap");
        contextDocuments = bounded(contextDocuments, 20, 20);
        contextCharacters = bounded(contextCharacters, 16000, 16000);
        if (outputDirectory == null) outputDirectory = "runs";
        if (scoring == null) scoring = arms.equalsIgnoreCase("scoring") ? "both"
                : arms.equalsIgnoreCase("mechanisms") ? "STRUCTURED" : "configured";
        if (traversal == null) traversal = "policy";
        if (depth == null) depth = "fixed";
    }

    private static int bounded(Integer value, int fallback, int max) {
        if (value == null) return fallback;
        if (value <= 0 || value > max) throw new IllegalArgumentException("Expected a value between 1 and " + max);
        return value;
    }

    private static List<Boolean> dimension(String value, String on, String off) {
        if ("both".equalsIgnoreCase(value)) return List.of(false, true);
        if (on.equalsIgnoreCase(value)) return List.of(true);
        if (off.equalsIgnoreCase(value)) return List.of(false);
        throw new IllegalArgumentException("Expected " + on + ", " + off + " or both");
    }

    public List<Boolean> fixedTraversalModes() { return dimension(traversal, "fixed", "policy"); }
    public List<Boolean> productionDepthModes() { return dimension(depth, "production", "fixed"); }
}
