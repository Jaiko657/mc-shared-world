package com.sharedworld.mod.client;

import com.sharedworld.mod.LeaseManager;
import com.sharedworld.mod.SharedWorldMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/**
 * Force-disconnect modal shown once the lease is gone. Locks the player out of further play —
 * any work since the lease dropped will be handled by the recovery
 * flow on next launch.
 *
 * <p>Two terminal actions:
 * <ul>
 *   <li><b>Quit — recover on next launch.</b> Disconnects via the normal
 *       Save & Quit path. {@code onServerStopped} sees that the
 *       lease is lost and skips upload (the lease is gone server-side anyway).
 *       Local files keep every change since the drop; next launch's
 *       Recovery screen lets the player Resume / Save private / Discard.</li>
 *   <li><b>Quit — discard local changes.</b> Same disconnect, but the
 *       folder is first marked so that the server's version replaces it
 *       before it can be opened again. See {@link PendingDiscard}.</li>
 * </ul>
 */
public final class LeaseLostScreen extends SharedScreen {

    public LeaseLostScreen() {
        super(Component.literal("Connection lost — session ended"));
    }

    @Override
    protected void init() {
        int cx = this.width / 2;
        int by = buttonsTop();
        int btnW = 360;

        addRenderableWidget(Button.builder(
                Component.literal("Quit — recover on next launch"),
                b -> saveAndQuit()
        ).bounds(cx - btnW / 2, by, btnW, 20).build());

        addRenderableWidget(Button.builder(
                Component.literal("Quit — discard this session's changes"),
                b -> discardAndQuit()
        ).bounds(cx - btnW / 2, by + 26, btnW, 20).build());
    }

    private int buttonsTop() { return this.height - 52; }

    private void saveAndQuit() {
        // Standard disconnect. ServerStoppedEvent fires, our handler
        // sees the lease is lost, skips upload, falls through to title.
        quitToTitle();
    }

    private static void quitToTitle() {
        Minecraft mc = Minecraft.getInstance();
        //? if >=1.21.9 {
        /*mc.disconnectFromWorld(net.minecraft.client.multiplayer.ClientLevel.DEFAULT_QUIT_MESSAGE);
        *///?} else {
        if (mc.level != null) {
            mc.level.disconnect();
        }
        //? if >=1.20.5 {
        mc.disconnect();
        //?} else
        /*mc.clearLevel();*/
        mc.setScreen(new TitleScreen());
        //?}
    }

    private void discardAndQuit() {
        LeaseManager.Active active = LeaseManager.current();
        MinecraftServer server = Minecraft.getInstance().getSingleplayerServer();
        if (active == null || server == null) {
            quitToTitle();
            return;
        }
        try {
            // Before anything else, so nothing that fails from here on can
            // make the discarded changes look synced.
            PendingDiscard.mark(active.metadata(), server.getWorldPath(LevelResource.ROOT));
        } catch (RuntimeException e) {
            SharedWorldMod.LOGGER.error("Could not discard changes to {}",
                    active.metadata().world_id(), e);
            SharedWorldMod.toast("Shared World — couldn't discard",
                    "Your changes are kept. You can discard them on next launch.");
            quitToTitle();
            return;
        }
        // Without a lease, quitting saves the world locally and uploads nothing.
        LeaseManager.clear();
        quitToTitle();
        // Free the world for others now if the server can be reached. If not,
        // the world list does it later.
        Thread t = new Thread(() -> PendingDiscard.releaseAfterSession(active),
                "sharedworld-discard-on-leaselost");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public boolean shouldCloseOnEsc() { return false; }

    @Override
    protected void draw(GuiGraphics g, int mouseX, int mouseY) {
        int cx = this.width / 2;
        // Everything drawn here is 163 high. Keep it clear of the buttons even
        // in the smallest window.
        int top = Math.min(Math.max(28, this.height / 2 - 110), buttonsTop() - 169);

        g.drawCenteredString(this.font, this.title, cx, top, 0xFFFFAA55);
        g.drawCenteredString(this.font,
                Component.literal("Connection to the sync server was lost during play."),
                cx, top + 20, 0xFFCCCCCC);
        g.drawCenteredString(this.font,
                Component.literal("Your changes from this session cannot be uploaded right now."),
                cx, top + 34, 0xFFCCCCCC);
        g.drawCenteredString(this.font,
                Component.literal("Pick how to end this session — you cannot keep playing."),
                cx, top + 54, 0xFFAAAAAA);

        int infoX = Math.max(8, cx - 200);
        int infoY = top + 86;
        g.drawString(this.font, Component.literal("• Recover on next launch"),
                infoX, infoY, 0xFFFFFFFF, false);
        g.drawString(this.font,
                Component.literal("  Local progress kept. Next launch shows the Recovery"),
                infoX, infoY + 12, 0xFF888888, false);
        g.drawString(this.font,
                Component.literal("  screen so you can Resume, Save private, or Discard."),
                infoX, infoY + 24, 0xFF888888, false);

        g.drawString(this.font, Component.literal("• Discard this session's changes"),
                infoX, infoY + 44, 0xFFFFFFFF, false);
        g.drawString(this.font,
                Component.literal("  Next time, the world is downloaded again as it was last"),
                infoX, infoY + 56, 0xFF888888, false);
        g.drawString(this.font,
                Component.literal("  saved to the server. Everything since then is lost."),
                infoX, infoY + 68, 0xFF888888, false);
    }
}
