package com.shravan.jcode_intelligence.model.enrichment;

/**
 * Origin acquisition mechanism recorded during Stage 1 indexing so Stage 2 enrichment
 * knows how to re-acquire or validate source files.
 */
public enum EnrichmentSourceType {
    LOCAL,
    GIT
}
