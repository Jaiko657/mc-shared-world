package com.sharedworld.mod.client;

import com.sharedworld.core.LocalCacheMetadata;
import com.sharedworld.mod.SharedWorldMod;
import com.sharedworld.mod.WorldStripper;
import com.sharedworld.mod.platform.NbtFiles;
import net.minecraft.nbt.CompoundTag;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.stream.Stream;

/** Keeps changes that never reached the server as an ordinary world. */
final class PrivateCopy {

    private PrivateCopy() {}

    /** Copy a shared world's folder next to it. Returns the new folder. */
    static Path make(Path saveDir) throws IOException {
        String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(LocalDateTime.now());
        Path target = saveDir.resolveSibling(saveDir.getFileName() + "-recovered-" + stamp);
        // Under another name until it is complete, so that a full disk doesn't
        // leave half a world in the list.
        Path partial = target.resolveSibling(target.getFileName() + ".partial");
        try {
            copyTreeExcludingMarker(saveDir, partial);
            markRecovered(partial);
            Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            WorldStripper.deleteRecursive(partial);
        }
        SharedWorldMod.toast("Shared World — saved copy",
                "Private copy in saves/" + target.getFileName());
        return target;
    }

    private static void copyTreeExcludingMarker(Path src, Path dst) throws IOException {
        try (Stream<Path> walk = Files.walk(src)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                String rel = src.relativize(p).toString();
                if (rel.equals(LocalCacheMetadata.FILENAME)) continue; // private copy is unmanaged
                Path target = dst.resolve(rel);
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /** Name the copy "… (recovered)", so the world list shows which is which.
     *  The copy is worth keeping under its old name if this fails. */
    private static void markRecovered(Path copy) {
        try {
            Path levelDat = copy.resolve("level.dat");
            CompoundTag root = NbtFiles.read(levelDat);
            CompoundTag data = NbtFiles.compound(root, "Data");
            data.putString("LevelName", NbtFiles.string(data, "LevelName") + " (recovered)");
            Path edited = copy.resolve("level.dat_renamed");
            NbtFiles.write(root, edited);
            Files.move(edited, levelDat, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            SharedWorldMod.LOGGER.warn("Could not rename the private copy in {}", copy, e);
        }
    }
}
