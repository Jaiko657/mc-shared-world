package com.sharedworld.core;

/**
 * A single content-addressed blob: the sha256 hex of its bytes plus the byte
 * length. Used as the value type inside {@link Manifest} entries and as the
 * unit of upload/download in the incremental flow.
 */
public record ObjectRef(String hash, long size) {

    public ObjectRef {
        if (hash == null || hash.length() != 64) {
            throw new IllegalArgumentException("hash must be 64-char sha256 hex, got: " + hash);
        }
        for (int i = 0; i < hash.length(); i++) {
            char c = hash.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!ok) throw new IllegalArgumentException("hash has non-hex char at " + i + ": " + hash);
        }
        if (size < 0) {
            throw new IllegalArgumentException("size must be >= 0, got: " + size);
        }
    }
}
