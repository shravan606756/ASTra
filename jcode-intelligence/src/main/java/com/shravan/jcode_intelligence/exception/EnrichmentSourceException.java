package com.shravan.jcode_intelligence.exception;

/**
 * Thrown when Stage 2 source workspace resolution fails (e.g. missing local directory,
 * missing origin metadata, or remote Git commit SHA drift).
 */
public class EnrichmentSourceException extends RuntimeException {

    public EnrichmentSourceException(String message) {
        super(message);
    }

    public EnrichmentSourceException(String message, Throwable cause) {
        super(message, cause);
    }
}
