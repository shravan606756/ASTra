package com.shravan.jcode_intelligence.exception;

/**
 * Thrown when Stage 2 structural enrichment is requested for a repository without an active Stage 1 index.
 */
public class EnrichmentNotIndexedException extends RuntimeException {

    public EnrichmentNotIndexedException(String message) {
        super(message);
    }
}
