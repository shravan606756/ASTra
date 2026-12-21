package com.shravan.jcode_intelligence.model.enrichment;

import java.net.URI;
import java.time.Instant;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
    private static final Pattern AUTHORITY_USERINFO_PATTERN =
            Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*://([^/?#]+)@[^/?#]+");
    private static final Pattern SCP_USERINFO_PATTERN =
            Pattern.compile("^[^/\\\\:@\\s]+@[^:/\\\\\\s]+:.*");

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
     * Validates that {@code gitUrl} does not embed userinfo credentials (`user@` or `user:token@`)
     * before cloning or persisting provenance manifests.
     */
    public static void rejectEmbeddedCredentials(String gitUrl) {
        String trimmed = trimToNull(gitUrl);
        if (trimmed == null) {
            return;
        }
        if (containsEmbeddedCredentials(trimmed)) {
            throw new IllegalArgumentException(
                    "Git URL must not contain embedded credentials or userinfo; use a credential-free URL.");
        }
    }

    /**
     * Returns {@code true} when {@code gitUrl} embeds authority userinfo or SCP-style {@code user@host:} syntax.
     */
    public static boolean containsEmbeddedCredentials(String gitUrl) {
        String trimmed = trimToNull(gitUrl);
        if (trimmed == null) {
            return false;
        }
        if (SCP_USERINFO_PATTERN.matcher(trimmed).matches()) {
            return true;
        }
        Matcher auth = AUTHORITY_USERINFO_PATTERN.matcher(trimmed);
        if (auth.find()) {
            return true;
        }
        try {
            URI parsed = URI.create(trimmed);
            if (parsed.getRawUserInfo() != null) {
                return true;
            }
        } catch (IllegalArgumentException ignored) {
            // Covered by authority/SCP patterns above for non-strict URIs
        }
        return false;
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
            rejectEmbeddedCredentials(location);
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
