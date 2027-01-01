package com.sharedworld.mod.platform;

//? if neoforge {
import com.sharedworld.mod.CheckpointScheduler;
import com.sharedworld.mod.SharedWorldCommands;
import com.sharedworld.mod.SharedWorldEvents;
import com.sharedworld.mod.SharedWorldMod;
import com.sharedworld.mod.client.ClientHooks;
import com.sharedworld.mod.client.ConfigScreen;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
//? if >=26.1 {
/*import net.neoforged.neoforge.client.event.RenderHudEvent;
*///?} else
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/** Connects the mod to NeoForge's events. */
@Mod(SharedWorldMod.MODID)
public final class NeoForgeEntry {

    public NeoForgeEntry() {
        SharedWorldMod.init();
        IEventBus bus = NeoForge.EVENT_BUS;
        bus.addListener((ServerAboutToStartEvent e) -> SharedWorldEvents.onAboutToStart(e.getServer()));
        bus.addListener((ServerStoppedEvent e) -> SharedWorldEvents.onServerStopped(e.getServer()));
        bus.addListener((ServerTickEvent.Post e) -> CheckpointScheduler.onServerTick(e.getServer()));
        bus.addListener((RegisterCommandsEvent e) -> SharedWorldCommands.register(e.getDispatcher()));
    }

    /** Only loaded by the game client, so it may name client classes. */
    @Mod(value = SharedWorldMod.MODID, dist = Dist.CLIENT)
    public static final class Client {

        public Client(IEventBus modBus, ModContainer container) {
            modBus.addListener((FMLClientSetupEvent e) -> ClientHooks.start());
            container.registerExtensionPoint(IConfigScreenFactory.class,
                    (mod, parent) -> new ConfigScreen(parent));

            IEventBus bus = NeoForge.EVENT_BUS;
            bus.addListener((ScreenEvent.Init.Post e) ->
                    ClientHooks.onScreenInit(e.getScreen(), e::addListener, e::removeListener));
            //? if >=26.1 {
            /*bus.addListener((ScreenEvent.Render.Post e) -> ClientHooks.onScreenRender(e.getScreen(),
                    e.getGuiGraphics(), e.getGuiGraphics().mouseX(), e.getGuiGraphics().mouseY()));
            *///?} else {
            bus.addListener((ScreenEvent.Render.Post e) -> ClientHooks.onScreenRender(
                    e.getScreen(), e.getGuiGraphics(), e.getMouseX(), e.getMouseY()));
            //?}
            bus.addListener((ScreenEvent.MouseButtonPressed.Pre e) -> {
                if (ClientHooks.onMouseClick(
                        e.getScreen(), e.getMouseX(), e.getMouseY(), e.getButton())) {
                    e.setCanceled(true);
                }
            });
            //? if >=26.1 {
            /*bus.addListener((RenderHudEvent.Post e) -> ClientHooks.onHudRender(e.getGuiGraphics()));
            *///?} else
            bus.addListener((RenderGuiEvent.Post e) -> ClientHooks.onHudRender(e.getGuiGraphics()));
            bus.addListener((ClientTickEvent.Post e) -> ClientHooks.onClientTick());
        }
    }
}
//?}
