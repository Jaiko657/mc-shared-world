package com.sharedworld.mod.platform;

//? if forge {
/*import com.sharedworld.mod.CheckpointScheduler;
import com.sharedworld.mod.SharedWorldCommands;
import com.sharedworld.mod.SharedWorldEvents;
import com.sharedworld.mod.SharedWorldMod;
import com.sharedworld.mod.client.ClientHooks;
import com.sharedworld.mod.client.ConfigScreen;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.ConfigScreenHandler;
import net.minecraftforge.client.event.RenderGuiEvent;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLEnvironment;

/^* Connects the mod to Forge's events. ^/
@Mod(SharedWorldMod.MODID)
public final class ForgeEntry {

    public ForgeEntry() {
        SharedWorldMod.init();
        IEventBus bus = MinecraftForge.EVENT_BUS;
        bus.addListener((ServerAboutToStartEvent e) -> SharedWorldEvents.onAboutToStart(e.getServer()));
        bus.addListener((ServerStoppedEvent e) -> SharedWorldEvents.onServerStopped(e.getServer()));
        bus.addListener((TickEvent.ServerTickEvent e) -> {
            if (e.phase == TickEvent.Phase.END) CheckpointScheduler.onServerTick(e.getServer());
        });
        bus.addListener((RegisterCommandsEvent e) -> SharedWorldCommands.register(e.getDispatcher()));

        if (FMLEnvironment.dist == Dist.CLIENT) Client.register(bus);
    }

    /^* Separate class, so a dedicated server never loads the client classes. ^/
    private static final class Client {

        static void register(IEventBus bus) {
            FMLJavaModLoadingContext.get().getModEventBus()
                    .addListener((FMLClientSetupEvent e) -> ClientHooks.start());
            ModLoadingContext.get().registerExtensionPoint(
                    ConfigScreenHandler.ConfigScreenFactory.class,
                    () -> new ConfigScreenHandler.ConfigScreenFactory(
                            (minecraft, parent) -> new ConfigScreen(parent)));

            bus.addListener((ScreenEvent.Init.Post e) ->
                    ClientHooks.onScreenInit(e.getScreen(), e::addListener, e::removeListener));
            bus.addListener((ScreenEvent.Render.Post e) -> ClientHooks.onScreenRender(
                    e.getScreen(), e.getGuiGraphics(), e.getMouseX(), e.getMouseY()));
            bus.addListener((ScreenEvent.MouseButtonPressed.Pre e) -> {
                if (ClientHooks.onMouseClick(
                        e.getScreen(), e.getMouseX(), e.getMouseY(), e.getButton())) {
                    e.setCanceled(true);
                }
            });
            bus.addListener((RenderGuiEvent.Post e) -> ClientHooks.onHudRender(e.getGuiGraphics()));
            bus.addListener((TickEvent.ClientTickEvent e) -> {
                if (e.phase == TickEvent.Phase.END) ClientHooks.onClientTick();
            });
        }
    }
}
*///?}
