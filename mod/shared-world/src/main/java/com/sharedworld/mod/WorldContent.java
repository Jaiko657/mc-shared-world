package com.sharedworld.mod;

import com.sharedworld.core.protocol.Protocol;
import com.sharedworld.mod.platform.Platform;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * What the running game can keep intact in a world. Minecraft deletes blocks,
 * items and creatures whose mod is missing, so the server compares this with
 * what the world needs before it lets someone play.
 *
 * <p>Unlike {@link ModSet} it leaves out the mods that add nothing to a world,
 * such as minimaps and performance mods, as players may differ in those.
 */
public final class WorldContent {

    private WorldContent() {}

    /** Data that shapes the land. A world made with it goes wrong without it:
     *  unknown biomes are replaced, and new land no longer fits the old. */
    private static final Pattern WORLD_SHAPE = Pattern.compile(
            "data/[^/]+/(dimension|worldgen/(biome|density_function|noise_settings))/.*");

    private static volatile Protocol.Game cached;

    /** Takes a moment the first time, so don't call it on the render thread. */
    public static Protocol.Game current() {
        Protocol.Game game = cached;
        if (game == null) {
            cached = game = read();
            SharedWorldMod.LOGGER.info("Worlds played here need Minecraft {} and: {}",
                    game.version(), game.mods());
        }
        return game;
    }

    private static Protocol.Game read() {
        // By the names that are saved in the world. They are nearly always
        // the mod's id, and the same on every loader.
        Set<String> mods = new TreeSet<>();
        for (var registry : List.of(BuiltInRegistries.BLOCK, BuiltInRegistries.ITEM,
                BuiltInRegistries.ENTITY_TYPE, BuiltInRegistries.BLOCK_ENTITY_TYPE)) {
            registry.keySet().forEach(name -> mods.add(name.getNamespace()));
        }
        Set<String> installed = ModSet.withoutLoader(Platform.modIds());
        installed.remove("minecraft");
        for (String mod : installed) {
            try {
                if (Platform.dataFiles(mod).stream().anyMatch(f -> WORLD_SHAPE.matcher(f).matches())) {
                    mods.add(mod);
                }
            } catch (RuntimeException e) {
                // Better to miss one mod than to keep the player out of every world.
                SharedWorldMod.LOGGER.warn("Could not look inside {}", mod, e);
            }
        }
        mods.remove("minecraft");

        var version = SharedConstants.getCurrentVersion();
        //? if >=1.21.6 {
        /*int dataVersion = version.dataVersion().version();
        String name = version.name();
        *///?} else {
        int dataVersion = version.getDataVersion().getVersion();
        String name = version.getName();
        //?}
        return new Protocol.Game(ModSet.withoutLoader(mods).stream().sorted().toList(),
                dataVersion, name);
    }
}
