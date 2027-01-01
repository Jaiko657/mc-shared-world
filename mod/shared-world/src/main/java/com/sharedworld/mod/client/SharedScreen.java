package com.sharedworld.mod.client;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Renderable;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Base of the mod's screens. Minecraft changes how a screen draws itself
 *  between versions, so that is dealt with once, here. */
abstract class SharedScreen extends Screen {

    protected SharedScreen(Component title) {
        super(title);
    }

    /** Draw centred text, on as many lines as it needs to stay on the screen.
     *  Returns where the next line would go. */
    protected final int drawWrapped(GuiGraphics g, String text, int y, int colour) {
        for (var line : this.font.split(Component.literal(text), Math.min(this.width - 20, 420))) {
            g.drawCenteredString(this.font, line, this.width / 2, y, colour);
            y += 11;
        }
        return y;
    }

    /** Draw the text and panels, above the background and below the widgets. */
    protected abstract void draw(GuiGraphics g, int mouseX, int mouseY);

    //? if >=26.1 {
    /*@Override
    public final void extractRenderState(GuiGraphics g) {
        draw(g, g.mouseX(), g.mouseY());
        super.extractRenderState(g);
    }
    *///?} else {
    @Override
    public final void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        //? if >=1.21.6 {
        /*draw(g, mouseX, mouseY);
        super.render(g, mouseX, mouseY, partialTick);
        *///?} else {
        // super.render would put the background on top of what draw() drew.
        //? if >=1.20.2 {
        this.renderBackground(g, mouseX, mouseY, partialTick);
        //?} else
        /*this.renderBackground(g);*/
        draw(g, mouseX, mouseY);
        for (var child : children()) {
            if (child instanceof Renderable widget) widget.render(g, mouseX, mouseY, partialTick);
        }
        //?}
    }
    //?}
}
