package com.sharedworld.mod;

import com.sharedworld.core.LeaseHealth;
import com.sharedworld.core.Manifest;
import com.sharedworld.core.PlayerMessage;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.WorldSync;
import com.sharedworld.core.protocol.Protocol;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Mid-play checkpoint scheduler. Watches the server tick loop; when
 * {@link Config#CHECKPOINT_INTERVAL_SECONDS} seconds have elapsed since
 * the last checkpoint (or lease acquire), runs:
 *
 * <ol>
 *   <li>{@link MinecraftServer#saveEverything} on the server thread, so
 *       the staged copy reads consistent on-disk files.</li>
 *   <li>{@link WorldStripper#stageStripped} on a daemon thread.</li>
 *   <li>{@link WorldSync#uploadFromDir} → {@link SyncClient#checkpoint}.</li>
 *   <li>{@link LeaseManager#recordCheckpoint} to reset the interval clock.</li>
 * </ol>
 *
 * <p>Checkpoints don't bump the published version — the server just
 * remembers the manifest as an autosave pointer on the world row. The
 * next checkpoint or final commit still uses the last committed version
 * as its {@code base_version}. So {@code sharedworld.json} doesn't need
 * a rewrite per checkpoint; it stays pointing at the last real commit
 * the client knows about.</p>
 *
 * <p>If a checkpoint fails (network drop, server rejects), the lease is
 * unaffected — heartbeat continues, the player keeps playing, and the
 * next interval tries again. Save & Quit will still upload at the end.
 * Worst case for a sustained failure: the user loses everything since
 * the last successful checkpoint when the lease eventually expires.
 *
 * <p>{@link #BUSY} prevents a slow upload from racing the next tick's
 * interval check — if an upload is still in flight when the timer fires
 * again, the new tick is a no-op.
 */
public final class CheckpointScheduler {

    private static final AtomicBoolean BUSY = new AtomicBoolean(false);
    // Timestamps used by the HUD overlay to render two brief flashes
    // (start + finish) rather than a continuous "Uploading checkpoint…"
    // label for the whole 3+ second duration. lastFailureAt > lastFinishAt
    // tells the overlay to render an error tone instead of "saved".
    private static volatile long lastStartAtMillis = 0L;
    private static volatile long lastFinishAtMillis = 0L;
    private static volatile long lastFailureAtMillis = 0L;

    /** True while a checkpoint upload is in flight. */
    public static boolean isUploading() {
        return BUSY.get();
    }

    /** Wall-clock millis when the most recent checkpoint upload was
     *  initiated. 0 if none has ever run. */
    public static long lastStartAtMillis() { return lastStartAtMillis; }

    /** Wall-clock millis when the most recent checkpoint upload completed
     *  successfully (i.e. {@code client.checkpoint(…)} returned). */
    public static long lastFinishAtMillis() { return lastFinishAtMillis; }

    /** Wall-clock millis of the most recent checkpoint failure. */
    public static long lastFailureAtMillis() { return lastFailureAtMillis; }

    private CheckpointScheduler() {}

    public static void onServerTick(MinecraftServer srv) {
        int intervalSec = Config.CHECKPOINT_INTERVAL_SECONDS.get();
        if (intervalSec <= 0) return;
        LeaseManager.Active active = LeaseManager.current();
        if (active == null) return;
        if (LeaseManager.state() != LeaseHealth.State.HEALTHY) return;
        if (BUSY.get()) return;
        long since = System.currentTimeMillis() - LeaseManager.lastCheckpointAtMillis();
        if (since < intervalSec * 1000L) return;

        // Claim the BUSY gate BEFORE saveEverything. Otherwise the
        // server thread keeps re-entering this handler every tick
        // (20 Hz) while the daemon thread is mid-upload, calling
        // saveEverything each time. The visible symptom is the vanilla
        // "Saving World" indicator pulsing continuously through the
        // entire upload window. Claiming BUSY here means at most one
        // saveEverything fires per checkpoint interval.
        if (!BUSY.compareAndSet(false, true)) return;
        lastStartAtMillis = System.currentTimeMillis();

        // saveEverything blocks the tick briefly (vanilla autosave does
        // the same), but produces a coherent on-disk world that the
        // staging copy can read without racing a half-written region.
        try {
            srv.saveEverything(true, true, false);
        } catch (Throwable t) {
            SharedWorldMod.LOGGER.warn("Checkpoint: saveEverything failed, skipping interval", t);
            // Rate-limit the retry to the next interval so a persistently
            // failing save doesn't fire saveEverything every tick.
            LeaseManager.recordCheckpoint();
            BUSY.set(false);
            return;
        }

        Path worldDir = srv.getWorldPath(LevelResource.ROOT);
        UUID hostUuid = WorldStripper.hostUuid(srv);

        Thread t = new Thread(() -> runUpload(worldDir, hostUuid), "sharedworld-checkpoint");
        t.setDaemon(true);
        t.start();
    }

    private static void runUpload(Path worldDir, UUID hostUuid) {
        Path staging = null;
        try {
            LeaseManager.Active active = LeaseManager.current();
            if (active == null) return; // lease cleared between scheduling and now
            SyncClient client = active.client();
            String worldId = active.metadata().world_id();
            String token = active.lease().token();
            long base = active.metadata().local_version();

            staging = WorldStripper.stageStripped(worldDir, hostUuid);
            com.sharedworld.mod.client.OverlayActivity.set("checkpoint", "preparing");
            Manifest manifest = WorldSync.uploadFromDir(client, staging,
                    active.metadata().last_manifest_hash(),
                    msg -> {
                        com.sharedworld.mod.client.OverlayActivity.set("checkpoint", msg);
                        SharedWorldMod.LOGGER.debug("[checkpoint] {}", msg);
                    });
            client.checkpoint(worldId, token, base, manifest.hash(),
                    ModSet.current().ids());
            LeaseManager.recordCheckpoint();
            lastFinishAtMillis = System.currentTimeMillis();
            SharedWorldMod.LOGGER.info(
                    "Checkpoint OK for {} ({} entries, {} bytes, manifest {})",
                    worldId, manifest.totalEntryCount(), manifest.totalBytes(),
                    manifest.hash().substring(0, 16));
        } catch (Throwable e) {
            SharedWorldMod.LOGGER.warn("Checkpoint failed (will retry next interval): {}",
                    e.getMessage(), e);
            // Even on failure, rate-limit the retry to the configured
            // interval. Without this, BUSY clears and the next tick
            // immediately re-enters and bangs saveEverything + the
            // upload pipeline again.
            LeaseManager.recordCheckpoint();
            // Once per run of failures. The player can go on, but should know
            // that only this computer has their latest changes.
            if (lastFailureAtMillis <= lastFinishAtMillis) {
                SharedWorldMod.toast("Shared World — autosave not uploaded",
                        PlayerMessage.of(e) + " You can keep playing. It will try again.");
            }
            lastFailureAtMillis = System.currentTimeMillis();
        } finally {
            WorldStripper.deleteRecursive(staging);
            com.sharedworld.mod.client.OverlayActivity.clear();
            BUSY.set(false);
        }
    }
}
