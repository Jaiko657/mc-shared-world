package com.sharedworld.core;

/**
 * Thrown by {@code SyncClient.acquireLeaseWithContract} when the server
 * returns 423 Locked — the world is in DIRTY state under a different
 * account. The owning account's display name and the timestamp at which
 * they went dirty are surfaced here so client UIs can render
 * "Sam has unsaved changes — locked pending recovery."
 */
public final class RecoveryPendingException extends SyncException {

    private final String ownerDisplay;
    private final Long recoveryStartedAt;

    public RecoveryPendingException(String ownerDisplay, Long recoveryStartedAt) {
        super("recovery pending — owned by " + (ownerDisplay == null ? "unknown" : ownerDisplay),
              423);
        this.ownerDisplay = ownerDisplay;
        this.recoveryStartedAt = recoveryStartedAt;
    }

    public String ownerDisplay() { return ownerDisplay; }
    public Long recoveryStartedAt() { return recoveryStartedAt; }
}
