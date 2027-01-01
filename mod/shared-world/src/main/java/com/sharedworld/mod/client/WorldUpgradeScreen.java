package com.sharedworld.mod.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.function.Consumer;

/**
 * Asks before a shared world is opened in a newer Minecraft than the one that
 * last saved it. Minecraft upgrades the world without asking, and everyone
 * else who shares it would then have to update their game too.
 */
public final class WorldUpgradeScreen extends SharedScreen {

    private final Screen parent;
    private final String worldVersion;
    private final String gameVersion;
    private final Consumer<Boolean> onChoice;

    public WorldUpgradeScreen(Screen parent, String worldVersion, String gameVersion,
                              Consumer<Boolean> onChoice) {
        super(Component.literal("Upgrade this shared world?"));
        this.parent = parent;
        this.worldVersion = worldVersion;
        this.gameVersion = gameVersion;
        this.onChoice = onChoice;
    }

    @Override
    protected void init() {
        int cx = this.width / 2;
        int by = this.height - 36;
        addRenderableWidget(Button.builder(
                Component.literal("Upgrade and play"),
                b -> onChoice.accept(true)
        ).bounds(cx - 160, by, 150, 20).build());
        addRenderableWidget(Button.builder(
                Component.literal("Cancel"),
                b -> {
                    onChoice.accept(false);
                    Minecraft.getInstance().setScreen(parent);
                }
        ).bounds(cx + 10, by, 150, 20).build());
    }

    @Override
    public boolean shouldCloseOnEsc() { return false; }

    @Override
    protected void draw(GuiGraphics g, int mouseX, int mouseY) {
        int cx = this.width / 2;
        int cy = this.height / 2;
        g.drawCenteredString(this.font, this.title, cx, cy - 40, 0xFFFFAA55);
        g.drawCenteredString(this.font,
                Component.literal("It was last saved in Minecraft " + worldVersion
                        + ". You are playing " + gameVersion + "."),
                cx, cy - 16, 0xFFCCCCCC);
        g.drawCenteredString(this.font,
                Component.literal("Playing it here upgrades it for good."),
                cx, cy, 0xFFCCCCCC);
        g.drawCenteredString(this.font,
                Component.literal("Everyone who shares it will need " + gameVersion + " or newer."),
                cx, cy + 14, 0xFFCCCCCC);
    }
}
