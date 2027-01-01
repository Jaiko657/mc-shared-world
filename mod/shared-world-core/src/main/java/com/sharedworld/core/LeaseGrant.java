package com.sharedworld.core;

/**
 * The full server response to a successful lease acquire. Wraps the bare
 * {@link Lease} (token + expiry) with the contract the server agreed to,
 * a flag indicating whether this acquire transitioned the world out
 * of DIRTY state into a recovery session, and the manifest hash of
 * the current version (if any).
 *
 * <p>The renewal cadence used by {@code LeaseManager} reads
 * {@link #agreedHeartbeatSeconds} from here — the server may have clamped
 * the client's declared interval, so the client must use the agreed value
 * to stay inside the contract.
 *
 * <p>{@link #baseManifestHash} is the hash of the manifest the client
 * starts from. The mod uses it to diff the local cache against the
 * server's golden state and upload only the missing objects. Null on
 * fresh worlds (no committed version yet).
 */
public record LeaseGrant(
        Lease lease,
        int agreedHeartbeatSeconds,
        int agreedLeaseSeconds,
        boolean recovery,
        String baseManifestHash
) {}
