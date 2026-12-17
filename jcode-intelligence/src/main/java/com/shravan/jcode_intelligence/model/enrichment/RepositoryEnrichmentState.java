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
        String workspaceFingerprint,
        EnrichmentStatus enrichmentStatus,
        String callSitesGenerationId,
        String graphGenerationId,
        String lastError,
        Instant startedAt,
        Instant updatedAt,
        EnrichmentAttemptStatus attemptStatus,
        String attemptError
) {
    /**
     * Backwards-compatible constructor omitting {@code attemptStatus} and {@code attemptError}.
     */
    public RepositoryEnrichmentState(
            String repositoryId,
            String sparseGenerationId,
            EnrichmentSourceType sourceType,
            String sourceLocation,
            String gitBranch,
            String commitSha,
            String workspaceFingerprint,
            EnrichmentStatus enrichmentStatus,
            String callSitesGenerationId,
            String graphGenerationId,
            String lastError,
            Instant startedAt,
            Instant updatedAt) {
        this(repositoryId, sparseGenerationId, sourceType, sourceLocation, gitBranch, commitSha,
                workspaceFingerprint, enrichmentStatus, callSitesGenerationId, graphGenerationId,
                lastError, startedAt, updatedAt, EnrichmentAttemptStatus.IDLE, null);
    }

    /**
     * Backwards-compatible constructor omitting {@code workspaceFingerprint}, {@code attemptStatus}, and {@code attemptError}.
     */
    public RepositoryEnrichmentState(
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
            Instant updatedAt) {
        this(repositoryId, sparseGenerationId, sourceType, sourceLocation, gitBranch, commitSha, null,
                enrichmentStatus, callSitesGenerationId, graphGenerationId, lastError, startedAt, updatedAt,
                EnrichmentAttemptStatus.IDLE, null);
    }
}
