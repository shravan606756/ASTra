package com.shravan.astra.model.graph;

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
