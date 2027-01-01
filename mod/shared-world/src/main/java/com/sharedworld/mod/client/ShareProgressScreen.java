package com.sharedworld.mod.client;

import com.sharedworld.core.PlayerMessage;
import com.sharedworld.mod.ShareWorkflow;
import com.sharedworld.mod.SharedWorldMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import net.minecraft.network.chat.Component;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Full-screen progress modal shown while a closed-world share is
 * uploading. Replaces the previous "fire a toast, return to nowhere,
 * silently grind for 30 s" behaviour. Takes over from EditWorldScreen
 * the moment Share is clicked so vanilla's screen-side LevelStorageAccess
 * (which holds session.lock) is released immediately — otherwise the
 * world ends up filtered out of the SelectWorldScreen list as "in use"
 * until the next launch.
 *
 * <p>Renders live status text from the share workflow's progress
 * callback, including the per-object byte progress emitted by
 * {@link com.sharedworld.core.WorldSync#uploadFromDir}.
 */
public final class ShareProgressScreen extends SharedScreen {

    private final Path saveDir;
    private final String displayName;
    private final UUID hostUuid;
    private final AtomicBoolean started = new AtomicBoolean(false);

    private volatile String status = "Starting share…";
    private volatile String error = null;
    private volatile boolean done = false;

    public ShareProgressScreen(Path saveDir, String displayName, UUID hostUuid) {
        super(Component.literal("Sharing \"" + displayName + "\""));
        this.saveDir = saveDir;
        this.displayName = displayName;
        this.hostUuid = hostUuid;
    }

    @Override
    protected void init() {
        // Two buttons, mutually exclusive by state:
        //   - while uploading: neither is added
        //   - on success: a green Continue button takes you to the world list
        //   - on error: a Back button goes back, the error text shows above
        // The user-controlled Continue is deliberate: by the time they
        // click, Windows has long released any lingering file handles
        // from the closed EditWorldScreen, so the SelectWorldScreen we
        // navigate to sees a clean filesystem and lists the shared world
        // on first paint.
        Button continueBtn = Button.builder(
                Component.literal("Continue to world list"),
                b -> Minecraft.getInstance().setScreen(
                        new SelectWorldScreen(new TitleScreen()))
        ).bounds(this.width / 2 - 100, this.height - 32, 200, 20).build();
        if (done && error == null) addRenderableWidget(continueBtn);

        Button back = Button.builder(
                Component.literal("Back"),
                b -> Minecraft.getInstance().setScreen(
                        new SelectWorldScreen(new TitleScreen()))
        ).bounds(this.width / 2 - 75, this.height - 32, 150, 20).build();
        if (error != null) addRenderableWidget(back);

        // Kick off the upload exactly once across init() invocations
        // (resize re-runs init()).
        if (started.compareAndSet(false, true)) {
            Thread t = new Thread(this::run, "sharedworld-share-progress");
            t.setDaemon(true);
            t.start();
        }
    }

    private void run() {
        try {
            ShareWorkflow.shareClosedWorld(saveDir, displayName, hostUuid, msg -> status = msg);
            status = "Done — \"" + displayName + "\" is shared as v1.";
            done = true;
            SharedWorldMod.toast("Shared World", "\"" + displayName + "\" is now shared.");
            // Drop any cached state for the freshly-shared folder so the
            // SelectWorldScreen badge picks the new world up on first paint.
            WorldStateCache.invalidate(saveDir.getFileName().toString());
            // No auto-navigate: re-run init() so the Continue button
            // appears. By the time the user clicks Continue, Windows has
            // long released any file handles lingering from the closed
            // EditWorldScreen — the world-list scan then sees a clean
            // filesystem and surfaces the shared world on first paint.
            Minecraft.getInstance().execute(() -> {
                this.clearWidgets();
                init();
            });
        } catch (Exception e) {
            SharedWorldMod.LOGGER.error("Share failed for {}", displayName, e);
            error = PlayerMessage.of(e);
            done = true;
            SharedWorldMod.toast("Shared World — failed", error);
            // Force re-init so the Back button appears.
            Minecraft.getInstance().execute(() -> {
                this.clearWidgets();
                init();
            });
        }
    }

    @Override
    public boolean shouldCloseOnEsc() { return false; }

    @Override
    protected void draw(GuiGraphics g, int mouseX, int mouseY) {
        int cx = this.width / 2;
        int cy = this.height / 2;

        g.drawCenteredString(this.font, this.title, cx, cy - 40, 0xFFFFFFFF);
        g.drawCenteredString(this.font,
                Component.literal(error != null ? "The world wasn't shared."
                        : "Uploading to the sync server…"),
                cx, cy - 22, 0xFFAAAAAA);

        if (error != null) {
            int y = drawWrapped(g, error, cy + 4, 0xFFFF5555);
            drawWrapped(g, "Your world is safe on this computer. You can share it again later.",
                    y + 6, 0xFFAAAAAA);
            return;
        }

        if (done) {
            // Steady green on success; no pulse — visually distinct from
            // "in progress" so the user knows it's terminal.
            g.drawCenteredString(this.font, Component.literal(status),
                    cx, cy + 6, 0xFF57C187);
            g.drawCenteredString(this.font,
                    Component.literal("Click Continue when ready to return to the world list."),
                    cx, cy + 22, 0xFFAAAAAA);
            return;
        }

        // Gently pulsing status so the user can tell it's live.
        float t = (System.currentTimeMillis() % 1400L) / 1400f;
        float alpha = 0.65f + 0.35f * (float) Math.sin(t * Math.PI * 2);
        int color = ((int) (alpha * 255) << 24) | 0x00FFEE55;
        g.drawCenteredString(this.font, Component.literal(status), cx, cy + 6, color);
    }
}
