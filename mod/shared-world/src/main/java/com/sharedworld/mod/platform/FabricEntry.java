package com.sharedworld.mod.platform;

//? if fabric {
/*import com.sharedworld.mod.CheckpointScheduler;
import com.sharedworld.mod.SharedWorldCommands;
import com.sharedworld.mod.SharedWorldEvents;
import com.sharedworld.mod.SharedWorldMod;
import com.sharedworld.mod.client.ClientHooks;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
//? if >=1.21.6 {
/^import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.resources.Identifier;
^///?} else
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;

/^* Connects the mod to Fabric API's events. ^/
public final class FabricEntry implements ModInitializer {

    @Override
    public void onInitialize() {
        SharedWorldMod.init();
        ServerLifecycleEvents.SERVER_STARTING.register(SharedWorldEvents::onAboutToStart);
        ServerLifecycleEvents.SERVER_STOPPED.register(SharedWorldEvents::onServerStopped);
        ServerTickEvents.END_SERVER_TICK.register(CheckpointScheduler::onServerTick);
        CommandRegistrationCallback.EVENT.register(
                (dispatcher, registries, environment) -> SharedWorldCommands.register(dispatcher));
    }

    public static final class Client implements ClientModInitializer {

        @Override
        public void onInitializeClient() {
            ClientHooks.start();
            ScreenEvents.AFTER_INIT.register((minecraft, screen, width, height) -> {
                //? if >=26.1 {
                /^var widgets = Screens.getWidgets(screen);
                ^///?} else
                var widgets = Screens.getButtons(screen);
                ClientHooks.onScreenInit(screen, widgets::add, widgets::remove);
                //? if >=26.1 {
                /^ScreenEvents.afterExtract(screen).register((s, graphics) ->
                        ClientHooks.onScreenRender(s, graphics, graphics.mouseX(), graphics.mouseY()));
                ^///?} else {
                ScreenEvents.afterRender(screen).register((s, graphics, mouseX, mouseY, delta) ->
                        ClientHooks.onScreenRender(s, graphics, mouseX, mouseY));
                //?}
                //? if >=1.21.9 {
                /^ScreenMouseEvents.allowMouseClick(screen).register((s, click) ->
                        !ClientHooks.onMouseClick(s, click.x(), click.y(), click.button()));
                ^///?} else {
                ScreenMouseEvents.allowMouseClick(screen).register((s, mouseX, mouseY, button) ->
                        !ClientHooks.onMouseClick(s, mouseX, mouseY, button));
                //?}
            });
            //? if >=26.1 {
            /^HudElementRegistry.addLast(Identifier.fromNamespaceAndPath(SharedWorldMod.MODID, "status"),
                    ClientHooks::onHudRender);
            ^///?} else if >=1.21.6 {
            /^HudElementRegistry.addLast(Identifier.fromNamespaceAndPath(SharedWorldMod.MODID, "status"),
                    (graphics, delta) -> ClientHooks.onHudRender(graphics));
            ^///?} else
            HudRenderCallback.EVENT.register((graphics, delta) -> ClientHooks.onHudRender(graphics));
            ClientTickEvents.END_CLIENT_TICK.register(minecraft -> ClientHooks.onClientTick());
        }
    }
}
*///?}
