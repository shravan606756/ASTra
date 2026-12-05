package com.shravan.jcode_intelligence.graph;

/**
 * Snapshot of a row in {@code code_graph_generations}.
 */
public record GraphGenerationRecord(
        String repositoryId,
        String generationId,
        String jobId,
        String sparseGenerationId,
        String revision,
        long generationSeq,
        GraphGenerationStatus status,
        boolean coherent,
        String incoherenceReason,
        boolean active,
        int nodeCount,
        int edgeCount
) {
}
