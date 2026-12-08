package com.shravan.jcode_intelligence.graph;

/**
 * Outcome of assessing whether a repository's active/expected generation can supply a coherent code graph.
 */
public record GraphCoherenceResult(
        boolean usable,
        String status,
        String reason,
        String activeGenerationId,
        String expectedGenerationId
) {
    public static GraphCoherenceResult coherent(String activeGenerationId, String expectedGenerationId) {
        return new GraphCoherenceResult(true, "COHERENT", null, activeGenerationId, expectedGenerationId);
    }

    public static GraphCoherenceResult unavailable(String reason) {
        return new GraphCoherenceResult(false, "UNAVAILABLE", reason, null, null);
    }

    public static GraphCoherenceResult incoherent(String activeGenerationId,
                                                  String expectedGenerationId,
                                                  String reason) {
        return new GraphCoherenceResult(false, "INCOHERENT", reason, activeGenerationId, expectedGenerationId);
    }

    public static GraphCoherenceResult mismatch(String activeGenerationId,
                                                String expectedGenerationId,
                                                String reason) {
        return new GraphCoherenceResult(false, "GENERATION_MISMATCH", reason, activeGenerationId, expectedGenerationId);
    }

    public static GraphCoherenceResult failed(String reason) {
        return new GraphCoherenceResult(false, "FAILED", reason, null, null);
    }

    public static GraphCoherenceResult skippedByIntent(String reason) {
        return new GraphCoherenceResult(false, "SKIPPED_BY_INTENT", reason, null, null);
    }
}
