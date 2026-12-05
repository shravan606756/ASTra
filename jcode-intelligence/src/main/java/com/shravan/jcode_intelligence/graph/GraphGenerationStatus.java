package com.shravan.jcode_intelligence.graph;

/**
 * Lifecycle state of a code-graph generation in PostgreSQL.
 */
public enum GraphGenerationStatus {
    STAGING,
    ACTIVE,
    SUPERSEDED,
    FAILED,
    INCOHERENT
}
