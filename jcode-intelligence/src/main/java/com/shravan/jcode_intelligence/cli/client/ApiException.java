package com.shravan.jcode_intelligence.cli.client;

/**
 * Custom runtime exception wrapping HTTP, serialization, and timeout errors
 * encountered when communicating with the backend.
 */
public class ApiException extends RuntimeException {

    private final int statusCode;
    private final String errorCode;

    public ApiException(String message) {
        this(message, -1, null);
    }

    public ApiException(String message, Throwable cause) {
        super(message, cause);
        this.statusCode = -1;
        this.errorCode = null;
    }

    public ApiException(String message, int statusCode) {
        this(message, statusCode, null);
    }

    public ApiException(String message, int statusCode, String errorCode) {
        super(message);
        this.statusCode = statusCode;
        this.errorCode = errorCode;
    }

    public int getStatusCode() {
        return statusCode;
    }

    public String getErrorCode() {
        return errorCode;
    }
}
