package com.shravan.jcode_intelligence.graph;

/**
 * Outcome of assessing whether a repository's active/expected generation can supply a coherent code graph.
 */
public record GraphCoherenceResult(
        boolean usable,
        String status,
        String reason,
        String activeGenerationId,
        String expectedGenerationId,
        String detailStatus
) {
    public static final String STATUS_DETAIL_STALE_SPARSE_GENERATION = "STALE_SPARSE_GENERATION";

    public GraphCoherenceResult(boolean usable,
                                String status,
                                String reason,
                                String activeGenerationId,
                                String expectedGenerationId) {
        this(usable, status, reason, activeGenerationId, expectedGenerationId, null);
    }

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

    public static GraphCoherenceResult staleSparseGeneration(String activeGenerationId,
                                                             String expectedGenerationId,
                                                             String reason) {
        return new GraphCoherenceResult(
                false, "GENERATION_MISMATCH", reason, activeGenerationId, expectedGenerationId,
                STATUS_DETAIL_STALE_SPARSE_GENERATION);
    }

    public static GraphCoherenceResult failed(String reason) {
        return new GraphCoherenceResult(false, "FAILED", reason, null, null);
    }

    public static GraphCoherenceResult skippedByIntent(String reason) {
        return new GraphCoherenceResult(false, "SKIPPED_BY_INTENT", reason, null, null);
    }

    /** Returns a diagnostic result indicating Stage 2 structural enrichment has not been built yet ({@code ABSENT}). */
    public static GraphCoherenceResult skippedUnenriched(String reason) {
        return new GraphCoherenceResult(false, "SKIPPED_UNENRICHED", reason, null, null);
    }

    /** Returns {@code true} when the graph failed specifically because live sparse generation moved ahead. */
    public boolean isStaleSparseGeneration() {
        return STATUS_DETAIL_STALE_SPARSE_GENERATION.equals(detailStatus);
    }

    public String effectiveDetailStatus() {
        return (detailStatus != null && !detailStatus.isBlank()) ? detailStatus : status;
    }
}
