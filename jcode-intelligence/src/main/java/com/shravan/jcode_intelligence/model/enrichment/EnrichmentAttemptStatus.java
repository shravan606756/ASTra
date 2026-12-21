package com.shravan.jcode_intelligence.model.enrichment;

/**
 * Outcome of the latest Stage 2 structural enrichment attempt for the active
 * {@code sparse_generation_id}, kept separate from reader-facing published readiness
 * ({@link EnrichmentStatus}).
 */
public enum EnrichmentAttemptStatus {
    IDLE,
    BUILDING,
    SUCCEEDED,
    FAILED
}
