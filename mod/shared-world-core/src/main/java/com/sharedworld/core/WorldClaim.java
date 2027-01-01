package com.sharedworld.core;

import com.sharedworld.core.protocol.Protocol;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * The lease of a world whose folder is ready to be played.
 *
 * @param checkedInAtNanos when the server was last asked to extend the lease,
 *                         for {@link LeaseHealth}
 */
public record WorldClaim(LeaseGrant grant, long checkedInAtNanos) {

    /**
     * Claim a world before opening it. Repeated if the connection drops.
     *
     * <p>Empty if the server has another version than the folder, usually
     * because somebody saved one after the folder was brought up to date. Bring it up to date and claim again: anything played on top
     * of this one could never be saved.
     *
     * <p>Don't open the world unless this succeeds. It ends with a check-in,
     * and if the folder had nothing to save, the server takes a lease without
     * one to mean that there still isn't.
     *
     * @param game    what the world is about to be opened in. The server
     *                refuses, with status 412, if that would damage the world
     *                and the player isn't its owner or an admin.
     * @param resumes true if the world won't be opened, only uploaded as an
     *                earlier session left it
     * @param worldApi the API version that everyone needs from now on to play
     *                the world, or null to leave that as it is
     */
    public static Optional<WorldClaim> claim(SyncClient client, LocalCacheMetadata meta,
                                             String account, String displayName,
                                             int heartbeatSeconds, int leaseSeconds,
                                             Protocol.Game game, boolean resumes, Integer worldApi,
                                             Consumer<String> progress) throws IOException {
        String worldId = meta.world_id();
        LeaseGrant grant;
        try {
            // Safe to repeat: the server lets a player replace their own lease.
            grant = Retry.run(progress, () -> client.acquireLease(worldId, account, displayName,
                    meta.local_version(), heartbeatSeconds, leaseSeconds, meta.nothingToSave(),
                    game, resumes, worldApi));
        } catch (SyncException e) {
            if (e.statusCode() == 409
                    && meta.needsDownload(client.getWorldStatus(worldId))) {
                return Optional.empty();
            }
            throw e;
        }
        // An older server doesn't compare the versions itself.
        String current = grant.baseManifestHash();
        if (current != null && !current.equals(meta.last_manifest_hash())) {
            giveBack(client, meta, grant.lease());
            return Optional.empty();
        }
        var sentAt = new AtomicLong();
        try {
            Retry.run(progress, () -> {
                sentAt.set(Retry.clock.nanoTime());
                return client.renewLease(worldId, grant.lease().token());
            });
        } catch (SyncException e) {
            giveBack(client, meta, grant.lease());
            throw e;
        }
        return Optional.of(new WorldClaim(grant, sentAt.get()));
    }

    /**
     * Hand back a lease without having opened the world.
     *
     * <p>Not if the folder may hold unsaved changes from an earlier session.
     * Then the lease has to run out, which makes the server keep the world
     * for this player until they have dealt with those.
     */
    public static void giveBack(SyncClient client, LocalCacheMetadata meta, Lease lease) {
        if (!meta.nothingToSave()) return;
        try {
            client.releaseLease(lease.worldId(), lease.token());
        } catch (SyncException ignored) {
            // It runs out by itself, and then nothingToRecover() applies.
        }
    }

    /**
     * True if the server keeps a world for this player's unsaved changes, but
     * there are none, because the world never opened. The client should
     * {@linkplain SyncClient#recoveryDiscard tell the server} so that others
     * can play.
     */
    public static boolean nothingToRecover(Protocol.WorldStatus status, LocalCacheMetadata meta,
                                        String account) {
        return "DIRTY".equals(status.state())
                && account.equals(status.recovery_owner_account())
                && meta.nothingToSave();
    }
}
