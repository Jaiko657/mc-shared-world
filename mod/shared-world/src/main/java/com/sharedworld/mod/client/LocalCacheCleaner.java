package com.sharedworld.mod.client;

import com.sharedworld.core.LocalCacheMetadata;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * Shared cleanup helper: empty a save directory before extracting a freshly
 * downloaded version, but keep the two files Minecraft and the mod still need
 * intact — the {@code sharedworld.json} marker (so we can tell on the next
 * boot that this folder is a shared cache) and {@code session.lock} (which
 * the integrated server may already be holding for the in-progress open).
 *
 * <p>Used by both the background auto-update path
 * ({@link WorldStateCache#refreshOne}) and the cold-cache foreground path
 * ({@link UpdatingScreen}). Was duplicated in both files — extracted here so
 * there's exactly one definition of "what counts as preserved".
 */
public final class LocalCacheCleaner {

    private LocalCacheCleaner() {}

    public static void cleanPreservingMarkers(Path worldDir) throws IOException {
        if (!Files.isDirectory(worldDir)) return;
        try (Stream<Path> walk = Files.walk(worldDir)) {
            walk.sorted(Comparator.reverseOrder())
                .filter(p -> !p.equals(worldDir))
                .filter(p -> {
                    String name = p.getFileName().toString();
                    return !name.equals(LocalCacheMetadata.FILENAME)
                            && !name.equals("session.lock");
                })
                .forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
        }
    }
}
