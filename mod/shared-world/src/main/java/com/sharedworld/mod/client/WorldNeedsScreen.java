package com.sharedworld.mod.client;

import com.sharedworld.core.protocol.Protocol;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Tells a player that they can't open a shared world because their game would
 * damage it for everyone, and what to install. The server refuses them too.
 * The world's owner and server admins get a question instead.
 */
public final class WorldNeedsScreen extends SharedScreen {

    private static final int LINE = 11;

    private final Screen parent;
    private final List<String> text = new ArrayList<>();
    private final List<String> mods;

    /**
     * @param missing the mods the player has to install
     * @param here    their own game, or null if its version is fine
     */
    public WorldNeedsScreen(Screen parent, Protocol.Game needs, List<String> missing, Protocol.Game here) {
        super(Component.literal("You can't play this world yet"));
        this.parent = parent;
        this.mods = missing;
        if (here != null) {
            text.add("This world is on Minecraft " + needs.version()
                    + ", and you are playing " + here.version() + ".");
            text.add("Opening it here would change it for everyone. Use Minecraft "
                    + needs.version() + " to play.");
        }
        if (!missing.isEmpty()) {
            text.add("Opening it without these mods would remove everything");
            text.add("made with them, for everyone. Install them to play:");
        }
    }

    @Override
    protected void init() {
        addRenderableWidget(Button.builder(
                Component.literal("Back"),
                b -> onClose()
        ).bounds(this.width / 2 - 75, this.height - 36, 150, 20).build());
    }

    @Override
    public void onClose() {
        Minecraft.getInstance().setScreen(parent);
    }

    @Override
    protected void draw(GuiGraphics g, int mouseX, int mouseY) {
        int cx = this.width / 2;
        int y = 32;
        g.drawCenteredString(this.font, this.title, cx, y, 0xFFFFAA55);
        y += 20;
        for (String line : text) y = centered(g, line, y, 0xFFCCCCCC);
        y += 6;

        int bottom = this.height - 36 - 2 * LINE - 6;
        int fits = Math.max(1, (bottom - y) / LINE);
        int shown = mods.size() <= fits ? mods.size() : fits - 1;
        for (String mod : mods.subList(0, shown)) y = centered(g, mod, y, 0xFFFF8888);
        if (shown < mods.size()) centered(g, "and " + (mods.size() - shown) + " more", y, 0xFFAAAAAA);

        centered(g, "Only the world's owner or a server admin can change what it needs.",
                this.height - 36 - LINE - 6, 0xFFAAAAAA);
    }

    private int centered(GuiGraphics g, String line, int y, int colour) {
        g.drawCenteredString(this.font, Component.literal(line), this.width / 2, y, colour);
        return y + LINE;
    }
}
