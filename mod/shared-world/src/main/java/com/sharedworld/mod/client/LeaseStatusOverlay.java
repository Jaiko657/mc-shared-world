package com.sharedworld.mod.client;

import com.sharedworld.core.LeaseHealth;
import com.sharedworld.mod.LeaseManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;

/**
 * Top-of-screen HUD pill that appears only when something is wrong with
 * the active lease: amber while the server isn't answering, red once the
 * lease is gone and Save &amp; Quit can't upload.
 *
 * <p>Renders in the top-center so it's hard to miss without being in the
 * way of the action bar. Uses a steady color so it doesn't compete visually
 * with the gentler pulse of {@link CheckpointOverlay}.
 */
public final class LeaseStatusOverlay {

    private static final Component LOST =
            Component.literal("Connection lost — Save & Quit will NOT upload");
    private static final Component RETRYING =
            Component.literal("Sync server not answering — retrying, you can keep playing");
    private static final int PAD_X = 8;
    private static final int PAD_Y = 4;
    private static final int TOP_MARGIN = 6;
    private LeaseStatusOverlay() {}

    public static void onHudRender(GuiGraphics g) {
        LeaseHealth.State health = LeaseManager.state();
        if (health == LeaseHealth.State.HEALTHY) return;
        boolean lost = health == LeaseHealth.State.LOST;
        Component label = lost ? LOST : RETRYING;
        Minecraft mc = Minecraft.getInstance();
        if (mc.options.hideGui) return;
        Font font = mc.font;

        int textWidth = font.width(label);
        int pillW = textWidth + PAD_X * 2;
        int pillH = font.lineHeight + PAD_Y * 2;
        int x = (g.guiWidth() - pillW) / 2;
        int y = TOP_MARGIN;

        // Solid background; outline a touch darker so it reads as a
        // single shape even against bright skies. Slight horizontal pulse
        // on the alpha so the eye catches it the first time it appears.
        float t = (System.currentTimeMillis() % 1800L) / 1800f;
        int alpha = (int) (220 + 35 * Math.sin(t * Math.PI * 2)) & 0xFF;
        int bg = (alpha << 24) | (lost ? 0x00C8302A : 0x00A86A10);
        g.fill(x, y, x + pillW, y + pillH, bg);
        g.fill(x, y, x + pillW, y + 1, lost ? 0xFFFF6B65 : 0xFFE0A040); // top highlight
        g.fill(x, y + pillH - 1, x + pillW, y + pillH, lost ? 0xFF6E1612 : 0xFF5E3A08); // bottom shadow

        g.drawString(font, label, x + PAD_X, y + PAD_Y, 0xFFFFFFFF, true);
    }

    /** Once the lease is gone, force the player into {@link LeaseLostScreen}
     *  so they choose how to end the session. Runs on the client tick because
     *  that's the safe place to call {@code setScreen} from a non-UI handler. */
    public static void onClientTick() {
        Minecraft mc = Minecraft.getInstance();
        boolean showing = mc.screen instanceof LeaseLostScreen;
        if (!LeaseManager.isLost()) {
            // The server took us back after all, so let the player carry on.
            if (showing && LeaseManager.hasActive()) mc.setScreen(null);
            return;
        }
        if (mc.level == null || showing) return;   // at the title, or already asked
        mc.setScreen(new LeaseLostScreen());
    }
}
