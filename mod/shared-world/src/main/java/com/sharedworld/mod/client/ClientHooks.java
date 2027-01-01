package com.sharedworld.mod.client;

import com.sharedworld.mod.LeaseManager;
import com.sharedworld.mod.SharedWorldMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.function.Consumer;

/**
 * Everything the mod does on the client, one method for each kind of event.
 * The loader entry classes in {@code com.sharedworld.mod.platform} call these.
 */
public final class ClientHooks {

    private ClientHooks() {}

    /** Called once while the game starts. */
    public static void start() {
        SharedWorldMod.toastFn = (title, message) ->
                Minecraft.getInstance().execute(() -> {
                    Minecraft mc = Minecraft.getInstance();
                    // On several lines, as a long one would run off the screen.
                    //? if >=26.1 {
                    /*SystemToast toast = new SystemToast(
                    *///?} else
                    SystemToast toast = SystemToast.multiline(mc,
                            //? if >=1.20.5 {
                            SystemToast.SystemToastId.PERIODIC_NOTIFICATION,
                            //?} else
                            /*SystemToast.SystemToastIds.PERIODIC_NOTIFICATION,*/
                            Component.literal(title), Component.literal(message));
                    //? if >=26.1 {
                    /*mc.gui.toastManager().addToast(toast);
                    *///?} else if >=1.21.2 {
                    /*mc.getToastManager().addToast(toast);
                    *///?} else
                    mc.getToasts().addToast(toast);
                });

        LeaseManager.setOnLost(() ->
                SharedWorldMod.toast(
                        "Shared World — connection lost",
                        "This session can't be uploaded right now. Your changes are kept on this computer."));

        SharedWorldMod.probeServer();
    }

    /** A screen has laid out its widgets. {@code add} and {@code remove}
     *  change which widgets it has. */
    public static void onScreenInit(Screen screen, Consumer<AbstractWidget> add,
                                    Consumer<AbstractWidget> remove) {
        SharedWorldClientEvents.onScreenInit(screen, add, remove);
    }

    /** A screen has been drawn. */
    public static void onScreenRender(Screen screen, GuiGraphics g, int mouseX, int mouseY) {
        SharedWorldClientEvents.onScreenRender(screen, g, mouseX, mouseY);
        SaveQuitOverlay.onScreenRender(screen, g);
        DebugOverlay.onScreenRender(g);
    }

    /** @return true if the mod handled the click and Minecraft must not. */
    public static boolean onMouseClick(Screen screen, double mouseX, double mouseY, int button) {
        return SharedWorldClientEvents.onMouseClick(screen, mouseX, mouseY, button);
    }

    /** The in-game HUD has been drawn. */
    public static void onHudRender(GuiGraphics g) {
        DebugOverlay.onHudRender(g);
        CheckpointOverlay.onHudRender(g);
        LeaseStatusOverlay.onHudRender(g);
    }

    public static void onClientTick() {
        LeaseStatusOverlay.onClientTick();
    }
}
