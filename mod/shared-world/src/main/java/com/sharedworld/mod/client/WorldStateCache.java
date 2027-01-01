package com.sharedworld.mod.client;

import com.sharedworld.core.LocalCacheMetadata;
import com.sharedworld.core.PlayerMessage;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.WorldClaim;
import com.sharedworld.core.protocol.Protocol;
import com.sharedworld.mod.Config;
import com.sharedworld.mod.LeaseManager;
import com.sharedworld.mod.SharedWorldMod;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;

import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lazy, per-save-folder cache of the displayable Shared World status seen on
 * the SelectWorldScreen.
 *
 * <p>First lookup for a level returns {@link State#CHECKING} and kicks off a
 * background HTTP query; the cached entry is replaced when the response lands.
 * The render path therefore never blocks on network I/O. Stale entries
 * (older than the configured poll interval) trigger a background re-fetch
 * but keep returning the previous value so the row doesn't flicker.
 *
 * <p>When a re-fetch reveals the server has a newer committed version than
 * the local copy, this class starts the download itself on a daemon thread
 * and surfaces {@link State#DOWNLOADING} until disk is in sync — see
 * {@link #refreshOne}. The SelectWorldScreen render hook reads the state
 * and disables the Play button while the download runs.
 */
public final class WorldStateCache {

    public enum State {
        CHECKING      (ChatFormatting.YELLOW,        "Checking…"),
        IN_SYNC       (ChatFormatting.GREEN,         "Synced"),
        DOWNLOADING   (ChatFormatting.YELLOW,        "Downloading…"),
        UPDATE_NEEDED (ChatFormatting.AQUA,          "Update"),
        HELD_BY_SELF  (ChatFormatting.LIGHT_PURPLE,  "Mine"),
        TAKEN         (ChatFormatting.RED,           "Taken"),
        // DIRTY world owned by us — local cache holds uncommitted changes
        // from a session that ended without a clean commit. The render
        // hook offers a Recover button; Play is disabled until resolved.
        RECOVERY_OURS (ChatFormatting.GOLD,          "Recover"),
        // DIRTY world owned by someone else — blocked from Play until
        // they finish their recovery flow.
        RECOVERY_LOCKED (ChatFormatting.RED,         "Locked"),
        MOD_TOO_OLD   (ChatFormatting.RED,           "Update the mod"),
        OFFLINE       (ChatFormatting.DARK_RED,      "Offline");

        public final ChatFormatting color;
        public final String shortLabel;

        State(ChatFormatting color, String shortLabel) {
            this.color = color;
            this.shortLabel = shortLabel;
        }
    }

    public record Status(State state, String detail, long fetchedAtMillis,
                         Protocol.WorldStatus raw, String progressDetail) {
        public Status(State state, String detail, long fetchedAtMillis) {
            this(state, detail, fetchedAtMillis, null, null);
        }
        public Status(State state, String detail, long fetchedAtMillis,
                      Protocol.WorldStatus raw) {
            this(state, detail, fetchedAtMillis, raw, null);
        }
        /** Inline label shown on the world-list row. Kept short — the
         *  detailed per-byte / per-object progress lives in
         *  {@link #progressDetail} and surfaces only in the hover
         *  tooltip so the row width doesn't blow out during downloads. */
        public String displayText() {
            return detail == null || detail.isEmpty()
                    ? state.shortLabel
                    : state.shortLabel + " · " + detail;
        }
    }

    private static final ConcurrentHashMap<String, Status> CACHE = new ConcurrentHashMap<>();
    private static final Set<String> NOT_SHARED  = ConcurrentHashMap.newKeySet();
    private static final Set<String> IN_FLIGHT   = ConcurrentHashMap.newKeySet();
    private static final Set<String> DOWNLOADING = ConcurrentHashMap.newKeySet();

    private WorldStateCache() {}

    /**
     * @return the cached status (possibly stale — a background re-fetch is
     *         kicked off if it's older than the configured poll interval),
     *         or a {@link State#CHECKING} status if this is the very first
     *         observation, or {@code null} if this save is not a shared world.
     */
    public static Status lookupOrRefresh(String levelId) {
        if (NOT_SHARED.contains(levelId)) return null;
        Status cached = CACHE.get(levelId);
        long pollMs = Config.STATE_POLL_INTERVAL_SECONDS.get() * 1000L;
        boolean stale = cached == null
                || (System.currentTimeMillis() - cached.fetchedAtMillis()) > pollMs;
        if (stale && IN_FLIGHT.add(levelId)) {
            Thread t = new Thread(() -> refreshOne(levelId), "sharedworld-state-" + levelId);
            t.setDaemon(true);
            t.start();
        }
        // Keep showing the previous value while the re-fetch is in flight —
        // returning CHECKING here would make every row flicker yellow on each
        // poll interval.
        if (cached != null) return cached;
        return new Status(State.CHECKING, null, 0L);
    }

    /** True iff a background download is currently rewriting this save folder. */
    public static boolean isDownloading(String levelId) {
        return DOWNLOADING.contains(levelId);
    }

    public static void invalidate(String levelId) {
        CACHE.remove(levelId);
        NOT_SHARED.remove(levelId);
    }

    public static void invalidateAll() {
        CACHE.clear();
        NOT_SHARED.clear();
    }

    private static void refreshOne(String levelId) {
        try {
            Path savesRoot = Minecraft.getInstance().getLevelSource().getBaseDir();
            Path saveDir = savesRoot.resolve(levelId);
            LocalCacheMetadata meta = LocalCacheMetadata.read(saveDir);
            if (meta == null || !meta.managed()) {
                NOT_SHARED.add(levelId);
                return;
            }
            SyncClient client = Config.syncClient();
            Protocol.WorldStatus s = client.getWorldStatus(meta.world_id());

            // Auto-download the moment we notice the local cache is behind.
            // The render hook will disable the Play button while this runs;
            // user just sees the badge flip to yellow "Downloading…" and
            // back to green "Synced" without any modal.
            //
            // Safety: never rewrite files for a world the integrated server
            // is currently playing. The render hook only runs while
            // SelectWorldScreen is visible (so this is hard to hit today),
            // but any future "open the world list while in-game" path
            // would otherwise let us shred level.dat + region/* under a
            // running save.
            // Never auto-download into a DIRTY local cache — the unsaved
            // changes belong to whoever is in recovery, and silently
            // overwriting them would defeat the recovery flow. Just
            // classify and let the user decide via the Recover dialog.
            if (meta.discard_pending() && "DIRTY".equals(s.state())
                    && com.sharedworld.mod.Identity.account().equals(s.recovery_owner_account())) {
                // Already decided: the player discarded these changes, but
                // the server couldn't be told at the time.
                PendingDiscard.tellServer(client, s);
                s = client.getWorldStatus(meta.world_id());
            }
            if (WorldClaim.nothingToRecover(s, meta, com.sharedworld.mod.Identity.account())) {
                // We claimed the world but it never opened, and the server
                // couldn't be told. Don't make others wait for that.
                client.recoveryDiscard(meta.world_id(), com.sharedworld.mod.Identity.account());
                s = client.getWorldStatus(meta.world_id());
            }
            if ("DIRTY".equals(s.state())) {
                CACHE.put(levelId, classify(s, meta, com.sharedworld.mod.Identity.account()));
                return;
            }
            if (meta.discard_pending() && "LEASED".equals(s.state())
                    && com.sharedworld.mod.Identity.account().equals(s.lease_owner_account())) {
                // The lease of the discarded session hasn't run out yet. Wait,
                // so that the branch above can free the world when it does.
                CACHE.put(levelId, classify(s, meta, com.sharedworld.mod.Identity.account()));
                return;
            }
            if (meta.discard_pending() && s.current_version() <= 0) {
                PendingDiscard.download(meta, saveDir, s, LocalUpdater.SILENT);
                CACHE.remove(levelId);
                return;
            }
            if (s.needsNewerMod()) {
                // This mod may not be able to read it.
                CACHE.put(levelId, classify(s, meta, com.sharedworld.mod.Identity.account()));
                return;
            }
            if (meta.needsDownload(s)) {
                LeaseManager.Active active = LeaseManager.current();
                if (active != null && active.metadata().world_id().equals(meta.world_id())) {
                    CACHE.put(levelId, classify(s, meta, com.sharedworld.mod.Identity.account()));
                    return;
                }
                if (DOWNLOADING.add(levelId)) {
                    // Mark cache state immediately so the next render shows the
                    // disabled-button + downloading badge even before disk work
                    // starts. "v1 → v2" makes it obvious what's happening.
                    CACHE.put(levelId, new Status(
                            State.DOWNLOADING,
                            change(meta.local_version(), s.current_version()),
                            System.currentTimeMillis()));
                    spawnAutoUpdate(levelId, saveDir, meta, s);
                }
                return;
            }

            CACHE.put(levelId, classify(s, meta, com.sharedworld.mod.Identity.account()));
        } catch (Exception e) {
            SharedWorldMod.LOGGER.debug("Shared World state probe failed for {}: {}",
                    levelId, e.getMessage());
            CACHE.put(levelId, new Status(State.OFFLINE, null, System.currentTimeMillis()));
        } finally {
            IN_FLIGHT.remove(levelId);
        }
    }

    /** What a download does, for the player. After a discard it fetches the
     *  version they already had. */
    static String change(long from, long to) {
        return from == to ? "v" + to + " again" : "v" + from + " → v" + to;
    }

    private static void spawnAutoUpdate(String levelId, Path saveDir,
                                        LocalCacheMetadata meta, Protocol.WorldStatus target) {
        String displayName = meta.display_name();
        long fromVersion = meta.local_version();
        long toVersion = target.current_version();

        SharedWorldMod.toast("Shared World — updating",
                displayName + " · " + change(fromVersion, toVersion));

        Thread t = new Thread(() -> {
            try {
                LocalUpdater.applyVersion(saveDir, meta, toVersion,
                        target.current_manifest_hash(),
                        // Inline label stays short ("v1 → v2"); per-step
                        // progress lives in progressDetail and surfaces
                        // only in the hover tooltip so the world-list row
                        // doesn't blow out wider than its neighbours.
                        msg -> CACHE.put(levelId, new Status(
                                State.DOWNLOADING,
                                change(fromVersion, toVersion),
                                System.currentTimeMillis(), null, msg)));
                CACHE.remove(levelId); // next poll re-classifies as IN_SYNC
                SharedWorldMod.LOGGER.info("Auto-updated {} to v{}",
                        meta.world_id(), toVersion);
                SharedWorldMod.toast("Shared World — updated",
                        displayName + " is now at v" + toVersion);
            } catch (Exception e) {
                SharedWorldMod.LOGGER.error("Auto-update failed for {}", meta.world_id(), e);
                CACHE.put(levelId, new Status(State.OFFLINE,
                        "update failed", System.currentTimeMillis()));
                SharedWorldMod.toast("Shared World — update failed",
                        displayName + ": " + PlayerMessage.of(e));
            } finally {
                DOWNLOADING.remove(levelId);
            }
        }, "sharedworld-autoupdate-" + levelId);
        t.setDaemon(true);
        t.start();
    }

    private static Status classify(Protocol.WorldStatus s, LocalCacheMetadata meta, String account) {
        long now = System.currentTimeMillis();
        String serverState = s.state();
        if ("DIRTY".equals(serverState)) {
            if (account.equals(s.recovery_owner_account())) {
                return new Status(State.RECOVERY_OURS, "unsaved changes", now, s);
            }
            String owner = s.recovery_owner_display() != null
                    ? s.recovery_owner_display()
                    : s.recovery_owner_account();
            return new Status(State.RECOVERY_LOCKED,
                    owner == null ? "recovery pending" : owner + " has unsaved changes", now, s);
        }
        if ("LEASED".equals(serverState)
                || "UPLOADING".equals(serverState)
                || "COMMITTING".equals(serverState)) {
            if (account.equals(s.lease_owner_account())) {
                return new Status(State.HELD_BY_SELF, null, now, s);
            }
            String owner = s.lease_owner_display_name() != null
                    ? s.lease_owner_display_name()
                    : s.lease_owner_account();
            return new Status(State.TAKEN, owner == null ? null : "by " + owner, now, s);
        }
        if (s.needsNewerMod()) return new Status(State.MOD_TOO_OLD, null, now, s);
        if (meta.needsDownload(s)) {
            // Defensive: refreshOne should have caught this and started a
            // download instead of reaching classify. Surface UPDATE_NEEDED so
            // the user at least sees something actionable.
            return new Status(State.UPDATE_NEEDED, "v" + s.current_version(), now, s);
        }
        return new Status(State.IN_SYNC, "v" + s.current_version(), now, s);
    }

}
