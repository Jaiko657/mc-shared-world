package com.sharedworld.mod;

import com.sharedworld.core.LeaseGrant;
import com.sharedworld.core.LeaseKeeper;
import com.sharedworld.core.LocalCacheMetadata;
import com.sharedworld.core.Manifest;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.WorldSync;
import com.sharedworld.core.protocol.Protocol;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/**
 * "Mark as Shared" for a world that is currently <em>closed</em>. Runs the
 * full pipeline end-to-end in one call — there is no later Save & Quit
 * hook for these worlds because the integrated server is not running:
 *
 * <pre>
 *   pre-share backup → createWorld → acquireLease → stage+strip →
 *   manifest+objects upload → commit → write sharedworld.json
 * </pre>
 *
 * <p>Failure handling: if any step after {@code createWorld} fails before
 * the commit lands, the in-save marker and external index entry are
 * deleted so the world reverts to unshared state and can be retried.
 * The empty world is deleted from the server, now or after a week if the
 * server can't be reached.
 *
 * <p>If the JVM is killed mid-flight (not a caught exception), the
 * marker may survive — manual cleanup is documented in the user-facing
 * error path. The pre-share backup zip is the always-on safety net.
 */
public final class ShareWorkflow {

    private ShareWorkflow() {}

    public static void shareClosedWorld(Path saveDir, String displayName, UUID hostUuid) throws IOException {
        shareClosedWorld(saveDir, displayName, hostUuid, msg -> {});
    }

    /** Variant that surfaces progress messages to the caller — used by
     *  the ShareProgressScreen to render live status while the upload
     *  runs (preparing… → uploading 7/13 · 12.3 MiB / 24.1 MiB → …). */
    public static void shareClosedWorld(Path saveDir, String displayName, UUID hostUuid,
                                        java.util.function.Consumer<String> progress) throws IOException {
        if (!Files.isDirectory(saveDir)) {
            throw new IOException("save folder does not exist: " + saveDir);
        }
        LocalCacheMetadata existing = LocalCacheMetadata.read(saveDir);
        if (existing != null && existing.managed()) {
            throw new IOException("world is already shared (id " + existing.world_id() + ")");
        }

        java.util.function.Consumer<String> p = progress == null ? msg -> {} : progress;

        // Always back up before touching the share pipeline. The backup
        // is also the user's escape hatch if anything goes sideways
        // later (recovery, mod removal, etc.).
        Path backup = PreShareBackup.run(saveDir, p);
        SharedWorldMod.LOGGER.info("Pre-share backup written: {}", backup);

        SyncClient client = Config.syncClient();
        String account = Identity.account();
        String display = Identity.display();

        p.accept("Registering world…");
        Protocol.CreateWorldResponse created = client.createWorld(displayName);
        String worldId = created.world_id();

        LocalCacheMetadata meta = new LocalCacheMetadata(
                worldId, Config.SERVER_URL.get(), displayName, 0L, "", true);
        ExternalMetadata.writeBoth(meta, saveDir);

        Path staging = null;
        boolean committed = false;
        LeaseGrant grant = null;
        // A large world or slow connection can take longer than the lease.
        try (LeaseKeeper keeper = new LeaseKeeper(client,
                grant = client.acquireLeaseWithContract(worldId, account, display, 0L, 45, 180,
                        WorldContent.current(), Protocol.API))) {
            // Stage a copy with the host's Data/Player promoted to
            // playerdata/<hostUuid>.dat and stripped from level.dat, so the
            // golden world never carries singleplayer host inventory.
            p.accept("Preparing files…");
            staging = WorldStripper.stageStripped(saveDir, hostUuid);

            com.sharedworld.mod.client.OverlayActivity.set("share", "preparing");
            Manifest manifest;
            try {
                manifest = WorldSync.uploadFromDir(client, staging, msg -> {
                    com.sharedworld.mod.client.OverlayActivity.set("share", msg);
                    p.accept(msg);
                    SharedWorldMod.LOGGER.info("[initial-share] {}", msg);
                });
            } finally {
                com.sharedworld.mod.client.OverlayActivity.clear();
            }
            p.accept("Committing v1…");
            Protocol.CommitResponse commit = WorldSync.commit(
                    client, worldId, grant.lease().token(), 0L, manifest.hash(),
                    ModSet.current().ids(), p);
            committed = true;

            ExternalMetadata.writeBoth(
                    meta.withVersion(commit.new_version(), commit.manifest_hash()),
                    saveDir);

            SharedWorldMod.LOGGER.info("Closed-world share complete: {} v{} ({} entries, {} bytes)",
                    worldId, commit.new_version(),
                    manifest.totalEntryCount(), manifest.totalBytes());
        } catch (RuntimeException | IOException e) {
            // Best effort: the server also deletes empty worlds after a week.
            if (grant != null) {
                try { client.cancelShare(worldId, grant.lease().token()); }
                catch (RuntimeException ignored) {}
            }
            if (!committed) {
                // Roll back the local "managed" marker + external index
                // entry so the user can retry from a clean state. The
                // pre-share backup zip remains in <gameDir>/backups/
                // either way as the durable safety net.
                try { LocalCacheMetadata.delete(saveDir); }
                catch (IOException ioe) {
                    SharedWorldMod.LOGGER.warn(
                            "Failed to roll back sharedworld.json after share error: {}",
                            ioe.getMessage());
                }
                ExternalMetadata.delete(worldId);
                SharedWorldMod.LOGGER.info(
                        "Share aborted; world reverted to unshared state. Backup: {}", backup);
            }
            throw e;
        } finally {
            WorldStripper.deleteRecursive(staging);
        }
    }
}
