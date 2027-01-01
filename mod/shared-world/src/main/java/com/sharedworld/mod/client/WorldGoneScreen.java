package com.sharedworld.mod.client;

import com.sharedworld.core.LocalCacheMetadata;
import com.sharedworld.core.PlayerMessage;
import com.sharedworld.mod.ExternalMetadata;
import com.sharedworld.mod.SharedWorldMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Shown when {@link PreLaunchScreen} tries to query a world that no
 * longer exists on the server (HTTP 404 on {@code GET /api/worlds/<id>/status}),
 * or that they were removed from (403).
 * The save folder on disk still has the {@code sharedworld.json} marker
 * and an external-metadata index entry pointing at a now-vanished world
 * id, so the world isn't usable as either a shared world (lease 404)
 * or a vanilla world (badge tries to refresh and 404s again).
 *
 * <p>The user gets one constructive action: <b>Keep as my own world</b> —
 * delete the in-save marker + external index entry, leaving the world
 * data intact as a normal singleplayer save.
 */
public final class WorldGoneScreen extends SharedScreen {

    private final Screen parent;
    private final LocalCacheMetadata meta;
    private final Path saveDir;
    private final boolean deleted;
    private volatile boolean working = false;
    private volatile String error = null;

    public WorldGoneScreen(Screen parent, LocalCacheMetadata meta, Path saveDir,
                           boolean deleted) {
        super(Component.literal(deleted ? "Shared world no longer exists"
                : "You no longer have access to this world"));
        this.parent = parent;
        this.meta = meta;
        this.saveDir = saveDir;
        this.deleted = deleted;
    }

    @Override
    protected void init() {
        int cx = this.width / 2;
        int by = this.height - 64;

        addRenderableWidget(Button.builder(
                Component.literal("Keep as my own world"),
                b -> detach()
        ).bounds(cx - 200, by, 400, 20).build());

        addRenderableWidget(Button.builder(
                Component.literal("Cancel"),
                b -> Minecraft.getInstance().setScreen(parent)
        ).bounds(cx - 100, by + 26, 200, 20).build());
    }

    private void detach() {
        if (working) return;
        working = true;
        Thread t = new Thread(() -> {
            try {
                // Remove the in-save marker. Future SelectWorldScreen
                // renders treat the folder as a plain vanilla world.
                Path marker = saveDir.resolve(LocalCacheMetadata.FILENAME);
                Files.deleteIfExists(marker);

                // Remove the external-index entry for this world id so
                // the Shared Worlds browser doesn't keep finding it.
                Path indexRoot = ExternalMetadata.indexRoot();
                if (indexRoot != null) {
                    Path worldIdDir = indexRoot.resolve(meta.world_id());
                    Path metaFile   = worldIdDir.resolve(ExternalMetadata.META_FILE);
                    Files.deleteIfExists(metaFile);
                    try { Files.deleteIfExists(worldIdDir); } catch (IOException ignored) {}
                }

                // Invalidate the badge cache so the SelectWorldScreen
                // row drops its colour bar on the next paint.
                WorldStateCache.invalidate(saveDir.getFileName().toString());

                SharedWorldMod.LOGGER.info("Detached {} from shared-world tracking", meta.world_id());
                SharedWorldMod.toast("Shared World — detached",
                        "\"" + meta.display_name() + "\" is now a normal singleplayer world.");
                Minecraft.getInstance().execute(() ->
                        Minecraft.getInstance().setScreen(parent));
            } catch (Exception e) {
                SharedWorldMod.LOGGER.error("Detach failed for {}", meta.world_id(), e);
                error = PlayerMessage.of(e);
                working = false;
            }
        }, "sharedworld-detach");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public boolean shouldCloseOnEsc() { return true; }

    @Override
    protected void draw(GuiGraphics g, int mouseX, int mouseY) {
        int cx = this.width / 2;
        int top = Math.max(28, this.height / 2 - 100);

        g.drawCenteredString(this.font, this.title, cx, top, 0xFFFFAA55);
        g.drawCenteredString(this.font,
                Component.literal(deleted
                        ? "\"" + meta.display_name() + "\" was deleted from the sync server."
                        : "To keep sharing \"" + meta.display_name() + "\", ask its owner to invite you again."),
                cx, top + 20, 0xFFCCCCCC);
        g.drawCenteredString(this.font,
                Component.literal("Your copy on this computer is safe."),
                cx, top + 34, 0xFFAAAAAA);

        drawWrapped(g, "You can keep it as a normal singleplayer world. It then no longer gets "
                + "changes from the server or sends any.", top + 60, 0xFFCCCCCC);

        if (working) {
            g.drawCenteredString(this.font, Component.literal("Working…"),
                    cx, top + 110, 0xFFFFEE55);
        } else if (error != null) {
            drawWrapped(g, error, top + 110, 0xFFFF6666);
        }
    }
}
