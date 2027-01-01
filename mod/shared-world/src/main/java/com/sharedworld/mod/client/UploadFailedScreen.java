package com.sharedworld.mod.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * Shown on the way back to the title screen after Save &amp; Quit couldn't
 * upload. A toast is gone in seconds, and a player who misses it believes that
 * their friends have the new build.
 */
public final class UploadFailedScreen extends SharedScreen {

    private record Failure(String worldName, String reason) {}

    private static volatile Failure pending;

    private final Screen parent;
    private final Failure failure;

    private UploadFailedScreen(Screen parent, Failure failure) {
        super(Component.literal("Your changes weren't uploaded"));
        this.parent = parent;
        this.failure = failure;
    }

    /** Called from the server thread, while the client is still saving and
     *  can't change screens. */
    public static void showLater(String worldName, String reason) {
        pending = new Failure(worldName, reason);
    }

    /** Open the screen over {@code parent} if an upload has failed. */
    static void openIfPending(Screen parent) {
        Failure failure = pending;
        if (failure == null) return;
        Minecraft.getInstance().execute(() -> {
            if (Minecraft.getInstance().screen != parent) return;
            pending = null;
            Minecraft.getInstance().setScreen(new UploadFailedScreen(parent, failure));
        });
    }

    @Override
    protected void init() {
        addRenderableWidget(Button.builder(Component.literal("OK"), b -> onClose())
                .bounds(this.width / 2 - 75, this.height - 36, 150, 20).build());
    }

    @Override
    public void onClose() {
        Minecraft.getInstance().setScreen(parent);
    }

    @Override
    protected void draw(GuiGraphics g, int mouseX, int mouseY) {
        int y = Math.max(20, this.height / 2 - 75);
        y = drawWrapped(g, getTitle().getString(), y, 0xFFFFAA55) + 4;
        y = drawWrapped(g, failure.worldName(), y, 0xFFAAAAAA) + 8;
        y = drawWrapped(g, failure.reason(), y, 0xFFFF5555) + 8;
        y = drawWrapped(g, "Your build is safe on this computer, but your friends can't see it yet.",
                y, 0xFFFFFFFF) + 8;
        drawWrapped(g, "Once the problem is fixed, play this world again on this computer. If you "
                + "are asked about unsaved changes, choose Resume upload.", y, 0xFFCCCCCC);
    }
}
