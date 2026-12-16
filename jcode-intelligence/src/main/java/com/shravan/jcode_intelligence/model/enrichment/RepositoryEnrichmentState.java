package com.shravan.jcode_intelligence.model.enrichment;

import java.time.Instant;

/**
 * Persisted state of a repository's Stage 1 provenance and Stage 2 enrichment readiness.
 */
public record RepositoryEnrichmentState(
        String repositoryId,
        String sparseGenerationId,
        EnrichmentSourceType sourceType,
        String sourceLocation,
        String gitBranch,
        String commitSha,
        EnrichmentStatus enrichmentStatus,
        String callSitesGenerationId,
        String graphGenerationId,
        String lastError,
        Instant startedAt,
        Instant updatedAt
) {
}
