package com.sharedworld.mod.client;

import com.sharedworld.core.LeaseHealth;
import com.sharedworld.mod.Config;
import com.sharedworld.mod.LeaseManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;

/**
 * Combined top-left status overlay. Optional; off by default. Replaces
 * the old UuidDebugOverlay. Renders three blocks when each is relevant:
 *
 * <ul>
 *   <li><b>Identity</b> — player name + offline UUID. Always shown when
 *       the overlay is enabled.</li>
 *   <li><b>Lease</b> — color-coded "held v37 · renews 23s" / "⚠ degraded"
 *       / "none". Only shown when a {@link LeaseManager} active lease
 *       exists OR was recently degraded so the user sees the warning.</li>
 *   <li><b>Activity</b> — current background-thread sync work, e.g.
 *       "checkpoint: Uploading object 7/13" or "share: Hashing world".
 *       Driven by {@link OverlayActivity}.</li>
 * </ul>
 *
 * <p>The bottom-right 'Uploading checkpoint…' indicator
 * ({@link CheckpointOverlay}) is independent — it's always on so a
 * user can see autosaves firing even with the debug overlay off.
 */
public final class DebugOverlay {

    // Colors — ARGB, alpha-premul'd.
    private static final int COLOR_IDENTITY = 0xFFFFFF00;  // amber
    private static final int COLOR_LEASE_OK = 0xFF57C187;  // green
    private static final int COLOR_LEASE_BAD = 0xFFE5736C; // red
    private static final int COLOR_LEASE_DIM = 0xFFAAAAAA; // muted
    private static final int COLOR_ACTIVITY = 0xFF4FA3FF;  // accent blue

    private static final int X = 4;
    private static final int LINE_GAP = 2;

    private DebugOverlay() {}

    public static void onHudRender(GuiGraphics g) {
        if (!Config.SHOW_DEBUG_OVERLAY.get()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.options.hideGui) return;
        draw(g, mc);
    }

    public static void onScreenRender(GuiGraphics g) {
        if (!Config.SHOW_DEBUG_OVERLAY.get()) return;
        draw(g, Minecraft.getInstance());
    }

    private static void draw(GuiGraphics g, Minecraft mc) {
        Font font = mc.font;
        int y = 4;

        // 1. Identity.
        User user = mc.getUser();
        if (user != null) {
            g.drawString(font, "Name: " + user.getName(), X, y, COLOR_IDENTITY, true);
            y += font.lineHeight + LINE_GAP;
            g.drawString(font, "UUID: " + user.getProfileId(), X, y, COLOR_IDENTITY, true);
            y += font.lineHeight + LINE_GAP;
        }

        // 2. Lease health.
        LeaseManager.Active active = LeaseManager.current();
        if (active != null) {
            String text;
            int color;
            LeaseHealth.State health = LeaseManager.state();
            if (health == LeaseHealth.State.LOST) {
                text = "Lease: ⚠ lost — Save & Quit will not upload";
                color = COLOR_LEASE_BAD;
            } else if (health == LeaseHealth.State.RETRYING) {
                text = "Lease: server not answering — retrying";
                color = COLOR_LEASE_BAD;
            } else {
                long expires = active.lease().expiresAtEpochSec();
                long remaining = expires - (System.currentTimeMillis() / 1000L);
                text = "Lease: held v" + active.metadata().local_version()
                        + " · renews " + Math.max(0, remaining) + "s";
                color = COLOR_LEASE_OK;
            }
            g.drawString(font, text, X, y, color, true);
            y += font.lineHeight + LINE_GAP;
        } else {
            g.drawString(font, "Lease: none", X, y, COLOR_LEASE_DIM, true);
            y += font.lineHeight + LINE_GAP;
        }

        // 3. Current activity (if any).
        if (OverlayActivity.active()) {
            String label = OverlayActivity.label();
            String msg = OverlayActivity.message();
            String line = label == null ? msg : (label + ": " + (msg == null ? "" : msg));
            g.drawString(font, line, X, y, COLOR_ACTIVITY, true);
        }
    }
}
