package com.sharedworld.mod.client;

import com.sharedworld.mod.SharedWorldEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
//? if >=1.20.5 {
import net.minecraft.client.gui.screens.GenericMessageScreen;
//?} else
/*import net.minecraft.client.gui.screens.GenericDirtMessageScreen;*/
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * Draws live upload status over vanilla's "Saving world…" screen during
 * Save &amp; Quit on a shared world.
 *
 * <p>This is a screen-render hook rather than a screen replacement
 * because the client main thread is blocked inside {@code mc.clearLevel()}
 * for the duration of the upload — any {@code mc.execute(() -> setScreen)}
 * task would only run after the upload finished (too late). The screen
 * render event, on the other hand, fires every frame regardless of what
 * the main thread is doing.
 *
 * <p>We compose on top of vanilla's existing message instead of trying
 * to hide it: vanilla draws "Saving world…", we add the live status +
 * elapsed-seconds line just below it.
 */
public final class SaveQuitOverlay {

    private SaveQuitOverlay() {}

    public static void onScreenRender(Screen screen, GuiGraphics g) {
        if (!SharedWorldEvents.SAVE_QUIT_UPLOADING) return;
        // Vanilla's saving-world UI is a GenericMessageScreen. Limiting
        // the overlay to that screen keeps us from accidentally painting
        // over (e.g.) a recovery dialog if the user opens something
        // weird mid-upload.
        //? if >=1.20.5 {
        if (!(screen instanceof GenericMessageScreen)) return;
        //?} else
        /*if (!(screen instanceof GenericDirtMessageScreen)) return;*/

        Font font = Minecraft.getInstance().font;
        int cx = screen.width / 2;
        int cy = screen.height / 2;

        // Vanilla's text sits roughly at the screen centre. We draw our
        // panel a comfortable distance below so the two don't collide.
        int panelTop = cy + 18;

        String world = SharedWorldEvents.SAVE_QUIT_WORLD_NAME;
        String msg = OverlayActivity.message();
        if (msg == null || msg.isBlank()) msg = "Preparing…";

        // Background panel — semi-transparent so the user can still see
        // vanilla's text bleeding through. Width sized to the longer of
        // the two lines we draw inside.
        String topLine = "Shared World — " + (world == null || world.isBlank() ? "syncing" : world);
        long secs = (System.currentTimeMillis() - SharedWorldEvents.SAVE_QUIT_STARTED_AT) / 1000L;
        String elapsed = secs + "s elapsed";
        int panelW = Math.max(font.width(msg), Math.max(font.width(topLine), font.width(elapsed))) + 24;
        int panelH = 12 * 3 + 12;
        int panelX = cx - panelW / 2;
        g.fill(panelX, panelTop, panelX + panelW, panelTop + panelH, 0xB0181C24);
        g.fill(panelX, panelTop, panelX + panelW, panelTop + 1, 0xFF303642);
        g.fill(panelX, panelTop + panelH - 1, panelX + panelW, panelTop + panelH, 0xFF303642);

        g.drawCenteredString(font, Component.literal(topLine),
                cx, panelTop + 6, 0xFFAAAAAA);

        // Pulsing status so the user can tell it's live even when bytes
        // aren't changing (manifest POST, commit POST).
        float t = (System.currentTimeMillis() % 1400L) / 1400f;
        float alpha = 0.65f + 0.35f * (float) Math.sin(t * Math.PI * 2);
        int color = ((int) (alpha * 255) << 24) | 0x00FFEE55;
        g.drawCenteredString(font, Component.literal(msg),
                cx, panelTop + 18, color);

        g.drawCenteredString(font, Component.literal(elapsed),
                cx, panelTop + 30, 0xFF707888);
    }
}
