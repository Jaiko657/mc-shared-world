package com.sharedworld.mod.client;

import com.sharedworld.core.Lease;
import com.sharedworld.core.LeaseGrant;
import com.sharedworld.core.LocalCacheMetadata;
import com.sharedworld.core.PlayerMessage;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.WorldClaim;
import com.sharedworld.core.WorldVersion;
import com.sharedworld.core.protocol.Protocol;
import com.sharedworld.mod.Config;
import com.sharedworld.mod.LeaseManager;
import com.sharedworld.mod.ModSet;
import com.sharedworld.mod.SharedWorldMod;
import com.sharedworld.mod.WorldContent;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.WorldSelectionList;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The single launch path for shared worlds. Runs on a daemon thread so the
 * Minecraft render thread never blocks on HTTP. Order is the spec §2.5
 * ordering (download → claim → open):
 *
 * <ol>
 *   <li>Probe the sync server for the world's current status.</li>
 *   <li>Refuse a player whose mods or Minecraft version would damage the
 *       world, or ask if it is theirs to change.</li>
 *   <li>If local is stale, download + extract the current version before
 *       any in-memory Minecraft state touches the save folder.</li>
 *   <li>Refuse a world saved by a newer Minecraft, and ask before opening
 *       one that this Minecraft would upgrade.</li>
 *   <li>Acquire the lease. If the server refuses (409 — held by someone
 *       else, etc.), abort cleanly and never call {@code joinWorld()}.</li>
 *   <li>Install the lease in {@link LeaseManager} so the heartbeat starts
 *       and {@link com.sharedworld.mod.SharedWorldEvents#onAboutToStart}
 *       can confirm it.</li>
 *   <li>Call {@link WorldSelectionList.WorldListEntry#joinWorld()} on the
 *       main thread — vanilla drives world load from here.</li>
 * </ol>
 *
 * <p>Doing the acquire before {@code joinWorld()} eliminates the race that
 * produced the "freeze at 100%" symptom when two clients clicked Play
 * simultaneously: the loser's lease 409 used to land inside
 * {@code ServerAboutToStartEvent}, mid-handshake, with the world already
 * fully loaded. Now the loser sees a clean toast and never starts loading.
 */
public final class PreLaunchScreen extends SharedScreen {

    private final Screen parent;
    private final WorldSelectionList.WorldListEntry entry;
    private final LocalCacheMetadata meta;
    private final Path saveDir;

    private final AtomicBoolean started = new AtomicBoolean(false);
    private volatile String state = "Checking sync server…";
    private volatile String error = null;

    public PreLaunchScreen(Screen parent,
                           WorldSelectionList.WorldListEntry entry,
                           LocalCacheMetadata meta,
                           Path saveDir) {
        super(Component.literal("Preparing Shared World"));
        this.parent = parent;
        this.entry = entry;
        this.meta = meta;
        this.saveDir = saveDir;
    }

    @Override
    protected void init() {
        addRenderableWidget(Button.builder(
                Component.literal("Cancel"),
                b -> Minecraft.getInstance().setScreen(parent)
        ).bounds(this.width / 2 - 50, this.height - 28, 100, 20).build());

        if (started.compareAndSet(false, true)) {
            Thread t = new Thread(this::run, "sharedworld-prelaunch");
            t.setDaemon(true);
            t.start();
        }
    }

    @Override
    protected void draw(GuiGraphics g, int mouseX, int mouseY) {
        int cx = this.width / 2;
        int cy = this.height / 2;
        g.drawCenteredString(this.font, this.title, cx, cy - 40, 0xFFFFFFFF);
        g.drawCenteredString(this.font, Component.literal(meta.display_name()),
                cx, cy - 20, 0xFFAAAAAA);

        if (error != null) {
            int y = drawWrapped(g, error, cy, 0xFFFF5555);
            drawWrapped(g, "Your copy on this computer is safe.", y + 6, 0xFFAAAAAA);
        } else {
            g.drawCenteredString(this.font, Component.literal(state), cx, cy, 0xFFFFEE55);
        }
    }

    private void run() {
        try {
            SyncClient client = Config.syncClient();

            state = "Checking sync server…";
            Protocol.WorldStatus status = client.getWorldStatus(meta.world_id());

            // ---- 0. Would this game damage the world? ----
            Protocol.Game game = WorldContent.current();
            if (status.needsNewerMod()) {
                refuse(new ModTooOldScreen(parent, status.api_mod()));
                return;
            }
            if (isRefused(status, game)) return;
            if (!confirmModSetOrAbort(status, game)) {
                error = "Cancelled — mod set differs from the world's recorded mods.";
                return;
            }

            Integer worldApi = askToUpdateWorld(status);

            LocalCacheMetadata current = LocalCacheMetadata.read(saveDir);
            if (current == null) current = meta;
            WorldClaim claim = null;
            // More than once if somebody saves while we download or while a
            // question is on the screen.
            for (int attempt = 0; claim == null; attempt++) {
                if (attempt == 3) {
                    error = "The world keeps changing. Try again in a moment.";
                    return;
                }
                if (attempt > 0) status = client.getWorldStatus(meta.world_id());

                // ---- 1. Download if stale ----
                if (current.needsDownload(status)) {
                    SharedWorldMod.toast("Shared World — updating",
                            meta.display_name() + " · "
                                    + WorldStateCache.change(current.local_version(), status.current_version()));
                    LocalUpdater.applyVersion(saveDir, current,
                            status.current_version(), status.current_manifest_hash(),
                            msg -> state = msg);
                    WorldStateCache.invalidate(saveDir.getFileName().toString());
                    // Pick up the marker applyVersion just wrote so the lease request
                    // sends the correct base_version.
                    LocalCacheMetadata refreshed = LocalCacheMetadata.read(saveDir);
                    current = refreshed != null ? refreshed
                            : meta.withVersion(status.current_version(),
                                                status.current_manifest_hash());
                }

                // ---- 2. Minecraft version check ----
                // After the download, so it looks at the version about to be
                // opened, and before the lease, so refusing leaves the world free.
                if (!confirmVersionOrAbort(status, game)) return;

                // ---- 3. Acquire lease ----
                state = "Claiming lease…";
                claim = WorldClaim.claim(client, current,
                        com.sharedworld.mod.Identity.account(),
                        com.sharedworld.mod.Identity.display(),
                        Config.HEARTBEAT_INTERVAL_SECONDS.get(), Config.LEASE_SECONDS.get(),
                        game, false, worldApi, msg -> state = msg).orElse(null);
            }
            LeaseGrant grant = claim.grant();
            Lease lease = grant.lease();
            LeaseManager.setActive(client, current, grant, claim.checkedInAtNanos());
            SharedWorldMod.LOGGER.info(
                    "Pre-launch lease acquired for {} at v{} (expires epoch {}, "
                    + "hb={}s, lease={}s, recovery={})",
                    current.world_id(), current.local_version(), lease.expiresAtEpochSec(),
                    grant.agreedHeartbeatSeconds(), grant.agreedLeaseSeconds(), grant.recovery());

            // ---- 4. Hand off to vanilla load on the main thread ----
            state = "Launching…";
            Minecraft.getInstance().execute(() -> {
                if (Minecraft.getInstance().screen == this) entry.joinWorld();
                else LeaseManager.releaseUnused(); // cancelled while it was being claimed
            });
        } catch (Exception e) {
            // 404 means the world was deleted from the server while this
            // client still has a local copy, and 403 that the player was
            // removed from it. The save folder will keep failing every
            // subsequent Play attempt until the user detaches it; route
            // them into WorldGoneScreen which offers exactly that.
            if (e instanceof com.sharedworld.core.SyncException sx
                    && (sx.statusCode() == 404 || sx.statusCode() == 403)
                    && isGone(sx.statusCode())) {
                boolean deleted = sx.statusCode() == 404;
                SharedWorldMod.LOGGER.info("{} on the server: {}", meta.world_id(),
                        deleted ? "deleted" : "no access any more");
                Minecraft.getInstance().execute(() ->
                        Minecraft.getInstance().setScreen(
                                new WorldGoneScreen(parent, meta, saveDir, deleted)));
                return;
            }
            SharedWorldMod.LOGGER.error("Pre-launch failed for {}", meta.world_id(), e);
            error = friendlyError(e, meta);
            SharedWorldMod.toast("Shared World — can't launch",
                    meta.display_name() + ": " + error);
            // No lease was installed if acquireLease threw; if it was installed,
            // the server's expiry handles cleanup. Local files are untouched.
        }
    }

    /** Whether the server gives the same answer, 404 or 403, for the world
     *  itself. Any other request can get a 404 too, for example from a proxy
     *  that doesn't know its path. */
    private boolean isGone(int answer) {
        try {
            Config.syncClient().getWorldStatus(meta.world_id());
            return false;
        } catch (com.sharedworld.core.SyncException e) {
            return e.statusCode() == answer;
        }
    }

    /** Show what to install, and return true, if the server is going to refuse
     *  this player because their game would damage the world. */
    private boolean isRefused(Protocol.WorldStatus status, Protocol.Game game) {
        Protocol.Game needs = status.needs();
        if (needs == null || !Boolean.FALSE.equals(status.can_change_needs())) return false;
        List<String> missing = game.missingFrom(needs);
        boolean otherVersion = needs.data_version() != game.data_version();
        if (missing.isEmpty() && !otherVersion) return false;
        refuse(new WorldNeedsScreen(parent, needs, missing, otherVersion ? game : null));
        return true;
    }

    /** Worlds whose owner chose "Not now", until the game is closed. */
    private static final java.util.Set<String> NOT_NOW =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Ask the owner whether everyone should need a newer mod from now on, if
     *  the server offers that. Returns the version to ask for, or null to
     *  leave the world as it is, which never stops anyone from playing. */
    private Integer askToUpdateWorld(Protocol.WorldStatus status) throws InterruptedException {
        if (status.api_update() == null || NOT_NOW.contains(meta.world_id())
                || !"AVAILABLE".equals(status.state())) return null;
        state = "This world can be updated…";
        if (ask(onChoice -> new UpdateWorldScreen(this, meta.display_name(),
                status.players_to_update(), onChoice))) {
            return status.api_update();
        }
        NOT_NOW.add(meta.world_id());
        return null;
    }

    private void refuse(Screen reason) {
        Minecraft.getInstance().execute(() -> {
            if (Minecraft.getInstance().screen == this) Minecraft.getInstance().setScreen(reason);
        });
    }

    /** Compare the world's recorded mod set against the loaded one. If they
     *  differ, open a modal warning on the main thread and block until the
     *  user picks Continue or Cancel. Returns false if the user cancelled.
     *  Returns true (without prompting) when the server has no recorded
     *  mod set yet, or the mods match. Mods that add nothing to a world only
     *  count if the server doesn't know which ones those are. */
    private boolean confirmModSetOrAbort(Protocol.WorldStatus status, Protocol.Game game)
            throws InterruptedException {
        java.util.Set<String> remote;
        java.util.Set<String> local;
        Protocol.Game needs = status.needs();
        if (needs != null) {
            remote = new java.util.HashSet<>(needs.mods());
            if (needs.extra() != null) remote.addAll(needs.extra());
            local = java.util.Set.copyOf(game.mods());
        } else {
            if (status.mod_set() == null || status.mod_set().isEmpty()) return true;
            remote = ModSet.withoutLoader(status.mod_set());
            local = ModSet.withoutLoader(ModSet.current().ids());
        }
        if (remote.equals(local)) return true;

        List<String> missing = new ArrayList<>(remote);
        missing.removeAll(local);
        java.util.Collections.sort(missing);
        List<String> extra = new ArrayList<>(local);
        extra.removeAll(remote);
        java.util.Collections.sort(extra);

        state = "Mod set differs from world's recorded mods…";
        return ask(onChoice -> new ModSetWarningScreen(this, missing, extra, onChoice));
    }

    /** Compare the Minecraft version that last saved the world with the
     *  running one. Returns false, with {@link #error} set, if the world must
     *  not be opened here. A world that doesn't say its version is let
     *  through, as it was before this check existed. */
    private boolean confirmVersionOrAbort(Protocol.WorldStatus status, Protocol.Game game)
            throws IOException, InterruptedException {
        WorldVersion world = WorldVersion.read(saveDir);
        if (world == null) return true;
        String gameName = game.version();
        if (world.dataVersion() == game.data_version()) return true;

        String worldName = world.name().isEmpty() ? "another version" : world.name();
        if (world.dataVersion() > game.data_version()) {
            error = "This world was saved with Minecraft " + worldName + ", and you have " + gameName + ". "
                    + "Start the newer one to play it.";
            return false;
        }
        if (Boolean.FALSE.equals(status.can_change_needs())) {
            // The server doesn't know yet which version the world is in.
            refuse(new WorldNeedsScreen(parent,
                    new Protocol.Game(List.of(), world.dataVersion(), worldName), List.of(), game));
            return false;
        }
        state = "World is from an older Minecraft…";
        if (ask(onChoice -> new WorldUpgradeScreen(this, worldName, gameName, onChoice))) {
            return true;
        }
        error = "Cancelled — the world was not upgraded.";
        return false;
    }

    /** Show a yes/no screen and block this background thread until the user
     *  answers it. */
    private boolean ask(Function<Consumer<Boolean>, Screen> screen) throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean ok = new AtomicBoolean(false);
        Screen warn = screen.apply(choice -> {
            ok.set(choice);
            latch.countDown();
        });
        Minecraft.getInstance().execute(() -> Minecraft.getInstance().setScreen(warn));
        latch.await();
        // Return the user to the prelaunch screen if they continued; the
        // question screen sets its own follow-up screen for cancel.
        if (ok.get()) {
            Minecraft.getInstance().execute(() -> Minecraft.getInstance().setScreen(this));
            return true;
        }
        return false;
    }

    /** Turn a raw acquire/download failure into a human sentence. The
     *  raw exception message is fine in the log; the screen text should
     *  be plain English about WHY launch isn't possible right now,
     *  with a re-fetched WorldStatus as the context source.
     *
     *  Heuristic: on a 409 (lease contention) or a wrapped recovery-pending,
     *  ask the server who has the world and what state it's in, then
     *  produce a sentence describing the blocker. On any other failure
     *  (network, auth, etc.) fall back to {@link PlayerMessage}. */
    private String friendlyError(Exception e, com.sharedworld.core.LocalCacheMetadata meta) {
        if (e instanceof com.sharedworld.core.RecoveryPendingException rpe) {
            String who = rpe.ownerDisplay() == null ? "someone" : rpe.ownerDisplay();
            return who + " has unsaved changes. They need to resume or discard them first.";
        }
        boolean isConflict = (e instanceof com.sharedworld.core.SyncException sx
                && sx.statusCode() == 409);
        if (isConflict) {
            // Re-query world status with a fresh client (no lease ownership
            // required). Quick best-effort; falls through to the raw
            // message if anything goes wrong.
            try {
                com.sharedworld.core.protocol.Protocol.WorldStatus s =
                        com.sharedworld.mod.Config.syncClient().getWorldStatus(meta.world_id());
                String st = s.state();
                if ("LEASED".equals(st) || "UPLOADING".equals(st) || "COMMITTING".equals(st)) {
                    String holder = s.lease_owner_display_name() != null
                            ? s.lease_owner_display_name() : s.lease_owner_account();
                    String when = "";
                    if (s.lease_expires_at() != null) {
                        long secs = s.lease_expires_at() - (System.currentTimeMillis() / 1000L);
                        if (secs > 0) when = " · try again in " + secs + "s if they finish";
                    }
                    return (holder == null ? "Someone is" : holder + " is")
                            + " playing this world right now" + when + ".";
                }
                if ("DIRTY".equals(st)) {
                    String owner = s.recovery_owner_display() != null
                            ? s.recovery_owner_display() : s.recovery_owner_account();
                    return (owner == null ? "Someone" : owner)
                            + " has unsaved changes. They need to resume or discard them first.";
                }
                // Server said 409 but state isn't LEASED/DIRTY — likely a
                // base_version mismatch from a race with another commit.
                return "Someone saved a newer version just now. Try again to get it.";
            } catch (Exception ignore) {
                // fall through to generic
            }
        }
        return PlayerMessage.of(e);
    }
}
