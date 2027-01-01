package com.sharedworld.mod.client;

import com.sharedworld.core.Lease;
import com.sharedworld.core.LeaseGrant;
import com.sharedworld.core.LeaseKeeper;
import com.sharedworld.core.LocalCacheMetadata;
import com.sharedworld.core.PlayerMessage;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.WorldClaim;
import com.sharedworld.core.protocol.Protocol;
import com.sharedworld.mod.Config;
import com.sharedworld.mod.Identity;
import com.sharedworld.mod.SharedWorldMod;
import com.sharedworld.mod.WorldStripper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Three-button modal for a DIRTY world owned by the current account. The
 * server is in {@code DIRTY} state, holding the lock so no other account
 * can play, and waiting for us to choose:
 *
 * <ul>
 *   <li><b>Resume upload</b> — re-acquire the lease in recovery mode and
 *       run the existing share/upload pipeline against the local save.
 *       Same path Save & Quit would have taken if the network hadn't
 *       dropped, but driven explicitly from here.</li>
 *   <li><b>Save private copy</b> — file-copy the save dir to a sibling
 *       {@code <name>-recovered-<timestamp>/} folder (unmanaged), then
 *       discard the dirty state server-side, then re-download the server's
 *       current committed version into the original folder. The unsaved
 *       changes survive as a normal singleplayer world.</li>
 *   <li><b>Discard local</b> — same as above but skip the copy step.
 *       Local unsaved changes are lost; server returns to AVAILABLE.</li>
 * </ul>
 *
 * <p>All three operations run on a daemon thread so the render path never
 * blocks on HTTP. Status text updates via {@code state}.
 */
public final class RecoveryScreen extends SharedScreen {

    private final Screen parent;
    private final LocalCacheMetadata meta;
    private final Path saveDir;
    private final String levelId;

    private final AtomicBoolean working = new AtomicBoolean(false);
    private volatile String status = null;
    private volatile String error = null;

    private Button resumeBtn;
    private Button copyBtn;
    private Button discardBtn;
    private Button cancelBtn;

    public RecoveryScreen(Screen parent, LocalCacheMetadata meta, Path saveDir, String levelId) {
        super(Component.literal("Shared World — Recovery"));
        this.parent = parent;
        this.meta = meta;
        this.saveDir = saveDir;
        this.levelId = levelId;
    }

    @Override
    protected void init() {
        int cx = this.width / 2;
        int cy = this.height / 2;

        resumeBtn = Button.builder(
                Component.literal("Resume upload"),
                b -> runOnce(this::resume)
        ).bounds(cx - 110, cy + 10, 220, 20).build();

        copyBtn = Button.builder(
                Component.literal("Save private copy + discard"),
                b -> runOnce(this::savePrivateAndDiscard)
        ).bounds(cx - 110, cy + 34, 220, 20).build();

        discardBtn = Button.builder(
                Component.literal("Discard local changes"),
                b -> runOnce(this::discard)
        ).bounds(cx - 110, cy + 58, 220, 20).build();

        cancelBtn = Button.builder(
                Component.literal("Cancel"),
                b -> Minecraft.getInstance().setScreen(parent)
        ).bounds(cx - 50, cy + 90, 100, 20).build();

        addRenderableWidget(resumeBtn);
        addRenderableWidget(copyBtn);
        addRenderableWidget(discardBtn);
        addRenderableWidget(cancelBtn);
    }

    @Override
    protected void draw(GuiGraphics g, int mouseX, int mouseY) {
        int cx = this.width / 2;
        int cy = this.height / 2;
        g.drawCenteredString(this.font, this.title, cx, cy - 60, 0xFFFFFFFF);
        g.drawCenteredString(this.font,
                Component.literal(meta.display_name() + " has unsaved changes"),
                cx, cy - 40, 0xFFFFCC55);
        if (error != null) {
            drawWrapped(g, error, cy - 26, 0xFFFF5555);
            return;
        }
        g.drawCenteredString(this.font,
                Component.literal("No one else can play until you resolve this."),
                cx, cy - 24, 0xFFAAAAAA);
        if (status != null) {
            g.drawCenteredString(this.font, Component.literal(status),
                    cx, cy - 4, 0xFFFFEE55);
        }
    }

    private void runOnce(Runnable action) {
        if (!working.compareAndSet(false, true)) return;
        error = null;
        resumeBtn.active = false;
        copyBtn.active = false;
        discardBtn.active = false;
        cancelBtn.active = false;
        Thread t = new Thread(action, "sharedworld-recovery");
        t.setDaemon(true);
        t.start();
    }

    private void resume() {
        try {
            // The existing ShareWorkflow pipeline assumes a fresh share, so
            // for resume we do the lease + upload + commit directly here.
            // Same account on a DIRTY world gets a recovery lease back.
            status = "Acquiring recovery lease…";
            // The player may have tried to discard first and changed their mind.
            meta.withDiscardPending(false).write(saveDir);
            SyncClient client = Config.syncClient();
            String account = Identity.account();
            String display = Identity.display();
            int hb  = Config.HEARTBEAT_INTERVAL_SECONDS.get();
            int lsc = Config.LEASE_SECONDS.get();
            LeaseGrant grant = WorldClaim.claim(client, meta, account, display, hb, lsc,
                            com.sharedworld.mod.WorldContent.current(), true, null, msg -> status = msg)
                    .orElseThrow(() -> new IOException("The server has a different version now. "
                            + "Choose \"Save private copy\" to keep your changes."))
                    .grant();
            Lease lease = grant.lease();
            SharedWorldMod.LOGGER.info("Recovery lease acquired for {} (recovery={})",
                    meta.world_id(), grant.recovery());

            status = "Uploading…";
            UUID hostUuid = Minecraft.getInstance().getUser().getProfileId();
            Path staging = WorldStripper.stageStripped(saveDir, hostUuid);
            // A large world or slow connection can take longer than the lease.
            try (LeaseKeeper keeper = new LeaseKeeper(client, grant)) {
                OverlayActivity.set("recovery", "preparing");
                com.sharedworld.core.Manifest manifest;
                try {
                    manifest = com.sharedworld.core.WorldSync.uploadFromDir(client, staging, msg -> {
                        OverlayActivity.set("recovery", msg);
                        status = msg;
                    });
                } finally {
                    OverlayActivity.clear();
                }
                Protocol.CommitResponse resp = com.sharedworld.core.WorldSync.commit(
                        client, meta.world_id(), lease.token(), meta.local_version(), manifest.hash(),
                        com.sharedworld.mod.ModSet.current().ids(), msg -> status = msg);
                com.sharedworld.mod.ExternalMetadata.writeBoth(
                        meta.withVersion(resp.new_version(), resp.manifest_hash()), saveDir);
                SharedWorldMod.LOGGER.info("Recovery committed v{} for {}",
                        resp.new_version(), meta.world_id());
            } finally {
                WorldStripper.deleteRecursive(staging);
            }

            WorldStateCache.invalidate(levelId);
            SharedWorldMod.toast("Shared World — recovered",
                    meta.display_name() + " is back in sync.");
            Minecraft.getInstance().execute(() -> Minecraft.getInstance().setScreen(parent));
        } catch (Exception e) {
            failed("Your changes are still on this computer, but not uploaded. " + summarise(e), e);
        }
    }

    private void savePrivateAndDiscard() {
        boolean copied = false;
        try {
            status = "Copying save to private folder…";
            PrivateCopy.make(saveDir);
            copied = true;
            discardAndRedownload();

            WorldStateCache.invalidate(levelId);
            Minecraft.getInstance().execute(() -> Minecraft.getInstance().setScreen(parent));
        } catch (Exception e) {
            failed((copied ? "Your private copy is saved, but the changes aren't discarded yet. "
                    : "The private copy wasn't saved. ") + summarise(e), e);
        }
    }

    private void discard() {
        try {
            discardAndRedownload();

            WorldStateCache.invalidate(levelId);
            SharedWorldMod.toast("Shared World — discarded",
                    meta.display_name() + ": local changes dropped.");
            Minecraft.getInstance().execute(() -> Minecraft.getInstance().setScreen(parent));
        } catch (Exception e) {
            failed("The discard isn't finished. " + summarise(e), e);
        }
    }

    /** Replace the folder with the server's version. */
    private void discardAndRedownload() throws IOException {
        PendingDiscard.mark(meta, saveDir);

        status = "Discarding local changes…";
        SyncClient client = Config.syncClient();
        PendingDiscard.tellServer(client, client.getWorldStatus(meta.world_id()));

        status = "Re-downloading server version…";
        // Asked again, as someone may have played since.
        PendingDiscard.download(meta, saveDir, client.getWorldStatus(meta.world_id()),
                msg -> status = msg);
    }

    private void failed(String msg, Throwable t) {
        SharedWorldMod.LOGGER.error("Recovery action failed", t);
        error = msg;
        Minecraft.getInstance().execute(() -> {
            resumeBtn.active = true;
            copyBtn.active = true;
            discardBtn.active = true;
            cancelBtn.active = true;
            working.set(false);
        });
    }

    private static String summarise(Throwable t) {
        return PlayerMessage.of(t);
    }
}
