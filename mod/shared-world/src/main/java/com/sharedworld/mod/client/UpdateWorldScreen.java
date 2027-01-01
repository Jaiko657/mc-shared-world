package com.sharedworld.mod.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.List;
import java.util.function.Consumer;

/** Asks a world's owner whether everyone should need a newer version of the
 *  mod from now on. The game starts either way. */
public final class UpdateWorldScreen extends SharedScreen {

    private static final int LINE = 12;

    private final Screen parent;
    private final String world;
    private final List<String> players;
    private final Consumer<Boolean> onChoice;

    /** @param players those who weren't seen with a new enough mod yet */
    public UpdateWorldScreen(Screen parent, String world, List<String> players,
                             Consumer<Boolean> onChoice) {
        super(Component.literal("Update this shared world?"));
        this.parent = parent;
        this.world = world;
        this.players = players == null ? List.of() : players;
        this.onChoice = onChoice;
    }

    @Override
    protected void init() {
        int cx = this.width / 2;
        int by = this.height - 36;
        addRenderableWidget(Button.builder(
                Component.literal("Update world and play"),
                b -> onChoice.accept(true)
        ).bounds(cx - 160, by, 150, 20).build());
        addRenderableWidget(Button.builder(
                Component.literal("Not now, just play"),
                b -> {
                    // First, or the answer could open the next question before this.
                    Minecraft.getInstance().setScreen(parent);
                    onChoice.accept(false);
                }
        ).bounds(cx + 10, by, 150, 20).build());
    }

    @Override
    public boolean shouldCloseOnEsc() { return false; }

    @Override
    protected void draw(GuiGraphics g, int mouseX, int mouseY) {
        int y = this.height / 2 - 56;
        y = centered(g, this.title.getString(), y, 0xFFFFAA55) + 4;
        y = centered(g, world, y, 0xFFFFFFFF) + 4;
        y = centered(g, "Once you save, nobody can open it without the mods it needs,", y, 0xFFCCCCCC);
        y = centered(g, "and everyone needs a new version of the Shared World mod.", y, 0xFFCCCCCC) + 6;
        if (!players.isEmpty()) {
            y = centered(g, "These players may have to update the mod first:", y, 0xFFCCCCCC);
            int shown = Math.min(players.size(), 4);
            String names = String.join(", ", players.subList(0, shown));
            if (shown < players.size()) names += " and " + (players.size() - shown) + " more";
            centered(g, names, y, 0xFFFF8888);
        }
    }

    private int centered(GuiGraphics g, String line, int y, int colour) {
        g.drawCenteredString(this.font, Component.literal(line), this.width / 2, y, colour);
        return y + LINE;
    }
}
