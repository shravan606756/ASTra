package com.shravan.jcode_intelligence.exception;

/**
 * Thrown when Stage 2 structural enrichment detects workspace drift or mismatch
 * against Stage 1's indexed source provenance/fingerprint (HTTP {@code 409 Conflict}).
 */
public class EnrichmentParityException extends RuntimeException {

    public enum ErrorCode {
        SOURCE_DRIFT_DETECTED,
        WORKSPACE_MISMATCH
    }

    private final ErrorCode errorCode;

    public EnrichmentParityException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }
}
