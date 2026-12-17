package com.shravan.jcode_intelligence.model.enrichment;

import java.time.Instant;

/**
 * Immutable durable Stage 1 source provenance manifest stored inside a Lucene
 * sparse generation directory prior to activating the generation pointer.
 */
public record Stage1Provenance(
        String sparseGenerationId,
        EnrichmentSourceType sourceType,
        String location,
        String branch,
        String commitSha,
        String workspaceFingerprint,
        int indexedFileCount,
        Instant createdAt
) {
    public Stage1Provenance {
        sparseGenerationId = trimToNull(sparseGenerationId);
        location = trimToNull(location);
        branch = trimToNull(branch);
        commitSha = trimToNull(commitSha);
        workspaceFingerprint = trimToNull(workspaceFingerprint);
        if (indexedFileCount < 0) {
            throw new IllegalArgumentException("indexedFileCount must not be negative");
        }
    }

    /**
     * Validates invariants required before activating {@code expectedGenerationId} as CURRENT.
     *
     * @param expectedGenerationId staging generation folder identifier being published
     */
    public void validateForPublication(String expectedGenerationId) {
        String expected = trimToNull(expectedGenerationId);
        if (expected == null || sparseGenerationId == null || !expected.equals(sparseGenerationId)) {
            throw new IllegalArgumentException(
                    "Stage1Provenance sparseGenerationId '" + sparseGenerationId
                            + "' does not match staged generation '" + expectedGenerationId + "'");
        }
        if (sourceType == null) {
            throw new IllegalArgumentException("Stage1Provenance sourceType must not be null");
        }
        if (sourceType == EnrichmentSourceType.GIT) {
            if (location == null) {
                throw new IllegalArgumentException(
                        "Non-legacy GIT Stage1Provenance requires a non-blank location");
            }
            if (commitSha == null) {
                throw new IllegalArgumentException(
                        "Non-legacy GIT Stage1Provenance requires a non-blank commitSha");
            }
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
