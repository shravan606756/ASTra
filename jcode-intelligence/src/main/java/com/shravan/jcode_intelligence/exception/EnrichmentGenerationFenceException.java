package com.shravan.jcode_intelligence.exception;

/**
 * Thrown when a concurrent Stage 1 re-index advances {@code sparse_generation_id} while Stage 2
 * structural enrichment is running, fencing off stale publication.
 */
public class EnrichmentGenerationFenceException extends RuntimeException {

    public EnrichmentGenerationFenceException(String message) {
        super(message);
    }
}
