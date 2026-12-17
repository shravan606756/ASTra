package com.shravan.jcode_intelligence.model.enrichment;

/**
 * Lifecycle state of Stage 2 structural enrichment (call-site index + code graph)
 * bound to a repository's active Stage 1 sparse generation.
 */
public enum EnrichmentStatus {
    ABSENT,
    BUILDING,
    READY,
    DEGRADED,
    FAILED,
    PROVENANCE_MISSING
}
