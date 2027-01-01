package com.sharedworld.mod.client;

import com.sharedworld.mod.platform.Platform;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.List;
import java.util.function.Consumer;

/**
 * Modal warning shown when the playing client's loaded mod IDs don't match
 * the IDs the world was last committed with. The world will still load —
 * Minecraft tolerates mismatched mods loosely — but unknown blocks/items
 * may revert to vanilla or vanish entirely. Surfacing the diff up front
 * keeps the symptom from being a silent corruption later.
 */
public final class ModSetWarningScreen extends SharedScreen {

    private final Screen parent;
    private final List<String> missingLocally; // in world, not loaded
    private final List<String> extraLocally;   // loaded, not in world
    private final Consumer<Boolean> onChoice;

    public ModSetWarningScreen(Screen parent,
                               List<String> missingLocally,
                               List<String> extraLocally,
                               Consumer<Boolean> onChoice) {
        super(Component.literal("Mod set mismatch"));
        this.parent = parent;
        this.missingLocally = missingLocally;
        this.extraLocally = extraLocally;
        this.onChoice = onChoice;
    }

    @Override
    protected void init() {
        int cx = this.width / 2;
        int by = this.height - 36;
        addRenderableWidget(Button.builder(
                Component.literal("Play anyway"),
                b -> {
                    onChoice.accept(true);
                    // Caller swaps the screen; do nothing more here.
                }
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
        int top = 32;
        g.drawCenteredString(this.font, this.title, cx, top, 0xFFFFAA55);
        g.drawCenteredString(this.font,
                Component.literal("This world was last saved with a different mod set."),
                cx, top + 18, 0xFFCCCCCC);
        if (missingLocally.isEmpty()) {
            g.drawCenteredString(this.font,
                    Component.literal("Others will need the extra mods to keep what you build with them."),
                    cx, top + 32, 0xFFCCCCCC);
        } else {
            g.drawCenteredString(this.font,
                    Component.literal("If you play now, everything from the missing mods is removed"),
                    cx, top + 32, 0xFFFF8888);
            g.drawCenteredString(this.font,
                    Component.literal("for everyone. Install them first to keep it."),
                    cx, top + 43, 0xFFFF8888);
        }

        int colLeft = Math.max(20, cx - 200);
        int colRight = Math.min(this.width - 20, cx + 20);
        int listTop = top + 60;
        drawColumn(g, colLeft, listTop, "Missing here (in the world):", missingLocally, 0xFFFF8888);
        drawColumn(g, colRight, listTop, "Extra here (not in the world):", extraLocally, 0xFF88FF88);
    }

    private void drawColumn(GuiGraphics g, int x, int y, String header, List<String> ids, int colour) {
        g.drawString(this.font, header, x, y, 0xFFFFFFFF, false);
        int maxRows = Math.max(0, (this.height - y - 60) / 10);
        if (ids.isEmpty()) {
            g.drawString(this.font, "(none)", x, y + 14, 0xFF888888, false);
            return;
        }
        for (int i = 0; i < ids.size() && i < maxRows; i++) {
            g.drawString(this.font, "• " + prettyModLabel(ids.get(i)),
                    x, y + 14 + i * 10, colour, false);
        }
        if (ids.size() > maxRows) {
            g.drawString(this.font, "…and " + (ids.size() - maxRows) + " more",
                    x, y + 14 + maxRows * 10, 0xFFAAAAAA, false);
        }
    }

    /** Resolve a mod ID to a human-readable label when the mod is loaded
     *  locally. Falls back to the bare ID for mods that aren't installed
     *  here (the common case for the "missing" column — by definition we
     *  don't have those, so all we know is the ID the server recorded). */
    private static String prettyModLabel(String modId) {
        String name = Platform.modName(modId);
        return name.isBlank() || name.equals(modId) ? modId : name + " (" + modId + ")";
    }
}
