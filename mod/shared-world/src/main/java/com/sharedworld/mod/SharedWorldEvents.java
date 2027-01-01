package com.sharedworld.mod;

import com.sharedworld.core.LocalCacheMetadata;
import com.sharedworld.core.Manifest;
import com.sharedworld.core.PlayerMessage;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.WorldSync;
import com.sharedworld.core.protocol.Protocol;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;

/**
 * Server-lifecycle hooks that enforce the lease/commit protocol (spec §1, §2.5, §2.6).
 *
 * <p>Critical invariants enforced here:
 * <ul>
 *   <li>{@code ServerAboutToStart} acquires the lease before the world fully loads.
 *       If acquisition fails, a {@link RuntimeException} aborts the server start —
 *       satisfying invariant "may only open/play a managed shared world after the
 *       server grants a valid lease".</li>
 *   <li>{@code ServerStopped} fires after the world has been saved and unloaded,
 *       so file reads see consistent state (spec §2.7 hook guidance).
 *       Upload/commit/release runs synchronously on the server thread.</li>
 * </ul>
 */
public final class SharedWorldEvents {

    private SharedWorldEvents() {}

    public static void onAboutToStart(MinecraftServer server) {
        Path worldDir = server.getWorldPath(LevelResource.ROOT);

        LocalCacheMetadata meta;
        try {
            meta = LocalCacheMetadata.read(worldDir);
        } catch (IOException e) {
            abortStart(server, "Failed to read sharedworld.json",
                    "Marker file unreadable: " + e.getMessage());
            return;
        }
        if (meta == null || !meta.managed()) {
            return; // ordinary local world — vanilla Play handled it
        }

        // The lease must already be in LeaseManager from PreLaunchScreen.
        // Doing the probe / download / acquire here used to be where the
        // bugs lived: by the time this event fires, the world is mid-load
        // and refusing the lease leaves the client hung at "100% loaded"
        // (level.dat is already in memory, the handshake to "server ready"
        // is mid-flight). PreLaunchScreen does everything HTTP-related
        // *before* calling joinWorld(); this event just confirms the
        // result and aborts otherwise.
        LeaseManager.Active active = LeaseManager.current();
        if (active == null) {
            abortStart(server, "Shared World needs the Launch button",
                    meta.display_name() + ": shared worlds must be launched via the "
                            + "\"Launch Shared World\" button so the lease is acquired first.");
            return;
        }
        if (!active.metadata().world_id().equals(meta.world_id())) {
            abortStart(server, "Lease world mismatch",
                    "Holding lease for " + active.metadata().world_id()
                            + " but loading " + meta.world_id() + ".");
            return;
        }
        try {
            LeaseManager.markOpened(worldDir);
        } catch (RuntimeException e) {
            abortStart(server, "Can't write to the world's folder", String.valueOf(e.getMessage()));
            return;
        }
        SharedWorldMod.LOGGER.info(
                "Pre-acquired lease confirmed for {} at v{} (expires epoch {})",
                meta.world_id(), active.metadata().local_version(),
                active.lease().expiresAtEpochSec());
    }

    /**
     * Pre-load abort: toast the user, then throw to unwind the server start.
     *
     * <p>Earlier this called {@code server.halt(false)} instead of throwing,
     * to avoid the vanilla "level loading failed" crash dialog. That looked
     * cleaner on paper but in practice left the client hung at "100% loaded":
     * {@code halt(false)} only sets the {@code running} flag, and
     * {@code ServerAboutToStartEvent} fires inside {@code initServer()}
     * before the tick loop ever checks {@code running}. The server finishes
     * initialisation, signals "ready" to the client, then exits the tick
     * loop immediately — and the client sits there waiting for state
     * transitions the half-dead server can't produce.
     *
     * <p>Throwing surfaces a crash dialog, but the dialog text contains our
     * {@code message}, and the toast we fired first usually renders before
     * the dialog. It's the only definitive way to abort from this event.
     */
    private static void abortStart(MinecraftServer server, String title, String message) {
        SharedWorldMod.LOGGER.warn("Pre-launch abort — {}: {}", title, message);
        SharedWorldMod.toast("Shared World — " + title, message);
        LeaseManager.clear();
        throw new RuntimeException("Shared World — " + title + ": " + message);
    }

    public static void onServerStopped(MinecraftServer server) {
        LeaseManager.Active active = LeaseManager.current();
        if (active == null) return; // nothing to commit

        // Spec §1.7: if the lease is gone, the server will
        // reject the commit anyway. Skip the zip + upload (minutes of work
        // for a guaranteed 409) and keep local files intact so the user
        // can recover by re-sharing or via an admin recovery flow later.
        if (LeaseManager.isLost()) {
            SharedWorldMod.LOGGER.warn(
                    "Skipping upload/commit for {}: lease was lost during play. "
                  + "Local changes preserved on disk.",
                    active.metadata().world_id());
            SharedWorldMod.toast("Shared World — upload skipped",
                    active.metadata().display_name()
                            + ": lease was lost during play. Local changes are preserved.");
            LeaseManager.clear();
            return;
        }

        Path worldDir = server.getWorldPath(LevelResource.ROOT);
        SharedWorldMod.LOGGER.info("Finalizing Shared World {}: building manifest and uploading.",
                active.metadata().world_id());
        SharedWorldMod.toast("Shared World — uploading",
                active.metadata().display_name());

        // Flip the UPLOADING flag so SaveQuitOverlay starts drawing live
        // status text over vanilla's "Saving world…" screen. We can't
        // simply setScreen() to our own here — the client main thread is
        // already blocked inside Minecraft.clearLevel() waiting for
        // server stop to complete, so any queued setScreen task wouldn't
        // run until after this entire handler returns. A render overlay
        // hooks ScreenEvent.Render.Post which fires per frame regardless
        // of what's blocking the main thread.
        SAVE_QUIT_UPLOADING = true;
        SAVE_QUIT_STARTED_AT = System.currentTimeMillis();
        SAVE_QUIT_WORLD_NAME = active.metadata().display_name();

        Path staging = null;
        try {
            // Stage a copy of the live world with the singleplayer host's
            // Data/Player promoted to playerdata/<hostUuid>.dat and stripped
            // from every level.dat. The golden synced copy never carries
            // host inventory; the live save is untouched.
            UUID hostUuid = WorldStripper.hostUuid(server);
            staging = WorldStripper.stageStripped(worldDir, hostUuid);

            SyncClient client = active.client();
            String worldId = active.metadata().world_id();
            String token = active.lease().token();
            long base = active.metadata().local_version();

            com.sharedworld.mod.client.OverlayActivity.set("save & quit", "preparing");
            java.util.function.Consumer<String> status = msg -> {
                com.sharedworld.mod.client.OverlayActivity.set("save & quit", msg);
                SharedWorldMod.LOGGER.info("[upload] {}", msg);
            };
            Manifest manifest = WorldSync.uploadFromDir(client, staging,
                    active.metadata().last_manifest_hash(), status);
            SharedWorldMod.LOGGER.info(
                    "Manifest ready: {} entries, {} bytes, hash={}",
                    manifest.totalEntryCount(), manifest.totalBytes(), manifest.hash());

            Protocol.CommitResponse resp = WorldSync.commit(client, worldId, token, base,
                    manifest.hash(), ModSet.current().ids(), status);

            // Server has cleared the lease atomically with the version flip — update local marker.
            ExternalMetadata.writeBoth(
                    active.metadata().withVersion(resp.new_version(), resp.manifest_hash()),
                    worldDir);
            SharedWorldMod.LOGGER.info("Committed v{} for {}", resp.new_version(), worldId);
            SharedWorldMod.toast("Shared World — uploaded",
                    active.metadata().display_name() + " saved as v" + resp.new_version());

            // Drop the stale entry from the client-side state cache so the
            // SelectWorldScreen badge updates the next time it's drawn.
            com.sharedworld.mod.client.WorldStateCache.invalidate(
                    worldDir.getFileName().toString());
        } catch (Exception e) {
            SharedWorldMod.LOGGER.error(
                    "Upload/commit failed for {}. The lease will expire server-side; local changes preserved.",
                    active.metadata().world_id(), e);
            com.sharedworld.mod.client.UploadFailedScreen.showLater(
                    active.metadata().display_name(), PlayerMessage.of(e));
        } finally {
            com.sharedworld.mod.client.OverlayActivity.clear();
            WorldStripper.deleteRecursive(staging);
            LeaseManager.clear();
            SAVE_QUIT_UPLOADING = false;
        }
    }

    /** True while {@link #onServerStopped}'s upload phase is in flight.
     *  Read by {@code SaveQuitOverlay} every frame to decide whether
     *  to draw live progress on top of vanilla's saving-world screen. */
    public static volatile boolean SAVE_QUIT_UPLOADING = false;
    public static volatile long    SAVE_QUIT_STARTED_AT = 0L;
    public static volatile String  SAVE_QUIT_WORLD_NAME = "";

}
