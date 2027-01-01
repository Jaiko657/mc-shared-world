package com.sharedworld.core;

/** Thrown for any protocol or transport failure when talking to the sync server. */
public class SyncException extends RuntimeException {

    private final int statusCode;

    public SyncException(String message) {
        this(message, 0, null);
    }

    public SyncException(String message, Throwable cause) {
        this(message, 0, cause);
    }

    public SyncException(String message, int statusCode) {
        this(message, statusCode, null);
    }

    public SyncException(String message, int statusCode, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
    }

    /** HTTP status code, or 0 if the failure happened before/without an HTTP response. */
    public int statusCode() {
        return statusCode;
    }
}
