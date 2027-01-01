package com.sharedworld.core;

/**
 * Active lease handed out by the server. The token is presented on every
 * subsequent heartbeat/upload/commit/release (spec §1.2).
 *
 * @param worldId          server world identifier
 * @param token            opaque secret; never log this in full
 * @param expiresAtEpochSec absolute expiry timestamp from the server
 */
public record Lease(String worldId, String token, long expiresAtEpochSec) {

    public boolean isExpired(long nowEpochSec) {
        return nowEpochSec >= expiresAtEpochSec;
    }
}
