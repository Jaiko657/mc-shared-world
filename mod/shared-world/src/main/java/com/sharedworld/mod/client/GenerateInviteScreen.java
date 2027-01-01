package com.sharedworld.mod.client;

import com.sharedworld.core.PlayerMessage;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.protocol.Protocol;
import com.sharedworld.mod.Config;
import com.sharedworld.mod.SharedWorldMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * Owner / admin view: requests a 5-digit invite code from the server and
 * shows it in a large monospace block with a live countdown. Single use;
 * generating a new code on the same world from anywhere invalidates this
 * one.
 */
public final class GenerateInviteScreen extends SharedScreen {

    private final Screen parent;
    private final String worldId;
    private final String worldDisplayName;

    private volatile String code = null;
    private volatile long expiresAt = 0L;
    private volatile String error = null;
    private volatile boolean loading = true;

    public GenerateInviteScreen(Screen parent, String worldId, String worldDisplayName) {
        super(Component.literal("Invite to " + worldDisplayName));
        this.parent = parent;
        this.worldId = worldId;
        this.worldDisplayName = worldDisplayName;
    }

    @Override
    protected void init() {
        int cx = this.width / 2;
        int by = this.height - 36;
        addRenderableWidget(Button.builder(
                Component.literal("Copy"),
                b -> {
                    if (code != null) {
                        Minecraft.getInstance().keyboardHandler.setClipboard(code);
                        SharedWorldMod.toast("Shared World — invite",
                                "Copied " + code + " to clipboard.");
                    }
                }
        ).bounds(cx - 160, by, 150, 20).build());
        addRenderableWidget(Button.builder(
                Component.literal("Done"),
                b -> Minecraft.getInstance().setScreen(parent)
        ).bounds(cx + 10, by, 150, 20).build());

        if (code == null && error == null && loading) {
            Thread t = new Thread(this::fetch, "sharedworld-invite-create");
            t.setDaemon(true);
            t.start();
        }
    }

    private void fetch() {
        try {
            SyncClient client = Config.syncClient();
            Protocol.InviteCreateResponse resp = client.createInvite(worldId);
            Minecraft.getInstance().execute(() -> {
                code = resp.code();
                expiresAt = resp.expires_at();
                loading = false;
            });
        } catch (Exception e) {
            SharedWorldMod.LOGGER.warn("Invite create failed for {}", worldId, e);
            Minecraft.getInstance().execute(() -> {
                error = PlayerMessage.of(e);
                loading = false;
            });
        }
    }

    @Override
    protected void draw(GuiGraphics g, int mouseX, int mouseY) {
        int cx = this.width / 2;
        int top = this.height / 2 - 60;
        g.drawCenteredString(this.font, this.title, cx, top, 0xFFFFFFFF);
        g.drawCenteredString(this.font,
                Component.literal("Share this code — the holder gets player access."),
                cx, top + 14, 0xFFAAAAAA);

        int boxY = top + 36;
        if (loading) {
            g.drawCenteredString(this.font, Component.literal("Generating…"),
                    cx, boxY + 10, 0xFFFFEE55);
            return;
        }
        if (error != null) {
            drawWrapped(g, error, boxY + 10, 0xFFFF6666);
            return;
        }

        // Big code panel.
        int panelW = 220, panelH = 44;
        g.fill(cx - panelW / 2, boxY, cx + panelW / 2, boxY + panelH, 0x80303642);
        // Draw the digits at 3x scale for emphasis.
        //? if >=1.21.6 {
        /*g.pose().pushMatrix();
        g.pose().translate(cx, boxY + panelH / 2f - 14);
        g.pose().scale(3.0f, 3.0f);
        *///?} else {
        g.pose().pushPose();
        g.pose().translate(cx, boxY + panelH / 2f - 14, 0);
        g.pose().scale(3.0f, 3.0f, 1.0f);
        //?}
        g.drawString(this.font, code, -this.font.width(code) / 2, 0, 0xFFFFFFFF, true);
        //? if >=1.21.6 {
        /*g.pose().popMatrix();
        *///?} else
        g.pose().popPose();

        // Countdown line.
        long secs = expiresAt - (System.currentTimeMillis() / 1000L);
        String when;
        int colour;
        if (secs <= 0) {
            when = "expired — generate a new one";
            colour = 0xFFFF6666;
        } else {
            long mm = secs / 60, ss = secs % 60;
            when = "expires in " + mm + ":" + String.format("%02d", ss);
            colour = secs < 30 ? 0xFFFFAA55 : 0xFFAAAAAA;
        }
        g.drawCenteredString(this.font, Component.literal(when),
                cx, boxY + panelH + 10, colour);
    }
}
