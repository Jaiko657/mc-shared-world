package com.sharedworld.mod.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.ConfirmLinkScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.net.URI;

/** Tells a player that a world has been updated, and which release of the mod
 *  they need to play it. */
public final class ModTooOldScreen extends SharedScreen {

    private static final String DOWNLOADS = "https://github.com/Jaiko657/mc-shared-world/releases";

    private final Screen parent;
    private final String version;

    /** @param version the first release that can play it, or null if the server didn't say */
    public ModTooOldScreen(Screen parent, String version) {
        super(Component.literal("Update the Shared World mod to play"));
        this.parent = parent;
        this.version = version;
    }

    @Override
    protected void init() {
        int cx = this.width / 2;
        int by = this.height - 36;
        addRenderableWidget(Button.builder(
                Component.literal("Open download page"),
                //? if >=1.20.3 {
                ConfirmLinkScreen.confirmLink(this, URI.create(DOWNLOADS))
                //?} else
                /*ConfirmLinkScreen.confirmLink(DOWNLOADS, this, true)*/
        ).bounds(cx - 160, by, 150, 20).build());
        addRenderableWidget(Button.builder(
                Component.literal("Back"),
                b -> onClose()
        ).bounds(cx + 10, by, 150, 20).build());
    }

    @Override
    public void onClose() {
        Minecraft.getInstance().setScreen(parent);
    }

    @Override
    protected void draw(GuiGraphics g, int mouseX, int mouseY) {
        int cx = this.width / 2;
        int cy = this.height / 2;
        g.drawCenteredString(this.font, this.title, cx, cy - 40, 0xFFFFAA55);
        g.drawCenteredString(this.font,
                Component.literal("This world now needs a newer version of the mod than yours."),
                cx, cy - 16, 0xFFCCCCCC);
        g.drawCenteredString(this.font,
                Component.literal(version == null ? "Install the newest version to play."
                        : "Install version " + version + " or newer to play."),
                cx, cy, 0xFFCCCCCC);
    }
}
