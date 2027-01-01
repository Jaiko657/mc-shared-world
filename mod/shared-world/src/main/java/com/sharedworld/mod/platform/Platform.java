package com.sharedworld.mod.platform;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

//? if fabric {
/*import net.fabricmc.loader.api.FabricLoader;
*///?} else if forge {
/*import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.loading.FMLPaths;
*///?} else {
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLPaths;
//?}

/** The few questions the mod asks its loader, answered on each of them. */
public final class Platform {

    private Platform() {}

    public static Path configDir() {
        //? if fabric {
        /*return FabricLoader.getInstance().getConfigDir();
        *///?} else
        return FMLPaths.CONFIGDIR.get();
    }

    public static List<String> modIds() {
        //? if fabric {
        /*// Libraries bundled inside other mods, such as the parts of Fabric API,
        // are not something a player installs or can act on.
        return FabricLoader.getInstance().getAllMods().stream()
                .filter(mod -> mod.getContainingMod().isEmpty())
                .map(mod -> mod.getMetadata().getId())
                .toList();
        *///?} else
        return ModList.get().getMods().stream().map(mod -> mod.getModId()).toList();
    }

    /** The mod's display name, or its id if it isn't installed here. */
    public static String modName(String modId) {
        //? if fabric {
        /*return FabricLoader.getInstance().getModContainer(modId)
                .map(mod -> mod.getMetadata().getName()).orElse(modId);
        *///?} else {
        return ModList.get().getModContainerById(modId)
                .map(mod -> mod.getModInfo().getDisplayName()).orElse(modId);
        //?}
    }

    /** The data pack files inside a mod, such as {@code data/create/tags/x.json}. */
    public static List<String> dataFiles(String modId) {
        List<String> files = new ArrayList<>();
        //? if fabric {
        /*FabricLoader.getInstance().getModContainer(modId).ifPresent(mod -> {
            for (Path root : mod.getRootPaths()) addDataFiles(root.resolve("data"), files);
        });
        *///?} else if neoforge && >=1.21.9 {
        /*ModList.get().getModFileById(modId).getFile().getContents()
                .visitContent("data", (path, resource) -> files.add(path));
        *///?} else {
        addDataFiles(ModList.get().getModFileById(modId).getFile().findResource("data"), files);
        //?}
        return files;
    }

    //? if fabric || <1.21.9 {
    private static void addDataFiles(Path data, List<String> files) {
        if (!Files.isDirectory(data)) return;
        try (var found = Files.walk(data)) {
            found.filter(Files::isRegularFile).forEach(file ->
                    files.add("data/" + data.relativize(file).toString().replace('\\', '/')));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
    //?}
}
