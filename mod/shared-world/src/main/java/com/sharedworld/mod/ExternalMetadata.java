package com.sharedworld.mod;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.sharedworld.core.LocalCacheMetadata;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Side index of locally-cached shared worlds, keyed by world_id rather
 * than by save-folder name. Lives at
 * {@code <gameDir>/sharedworld/worlds/<world_id>/meta.json}.
 *
 * <p>The marker file inside each save folder ({@link LocalCacheMetadata})
 * is still the per-save source of truth — the file alongside the world
 * data is the simplest thing that can't drift if a player moves the
 * folder elsewhere. The external index is the inverse lookup: "where on
 * disk is the canonical local copy of world ABC?". That makes:
 *
 * <ul>
 *   <li><b>Copies of the save folder visible.</b> If the user duplicates
 *   {@code COOL_WORLD/} to {@code COOL_WORLD_backup/}, both will have a
 *   marker file claiming the same world id, but the external index
 *   points at exactly one of them — the canonical one. The other is
 *   treated as a vanilla world (not "shared").</li>
 *   <li><b>Orphan detection.</b> If the save folder is deleted, the
 *   external entry stays put. We can detect "user used to have this
 *   shared world; offer to re-download".</li>
 *   <li><b>O(1) reverse lookup.</b> No more walking every folder under
 *   {@code saves/} to find the one whose marker holds a given id.</li>
 * </ul>
 *
 * <p>Lives in the neoforge module because the location depends on
 * Minecraft's game directory — pure-Java core doesn't know about that.
 */
public final class ExternalMetadata {

    public static final String DIR = "sharedworld";
    public static final String META_FILE = "meta.json";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /** Mirror of {@link LocalCacheMetadata} fields plus the relative
     *  path to the save folder this index entry points at. The path is
     *  stored relative to the saves root so the index remains portable
     *  if the whole game directory is moved. */
    public record Entry(
            String world_id,
            String server_url,
            String display_name,
            String local_relative_path,   // e.g. "COOL_WORLD"
            long   local_version,
            String last_manifest_hash,
            long   updated_at
    ) {}

    private ExternalMetadata() {}

    /** Root of the external index for the current game directory.
     *  Lazily created the first time we write into it. Returns null on
     *  the dedicated server side, where there is no Minecraft client
     *  singleton — the integrated-server lifecycle events fire on the
     *  client too, so writeBoth() is reachable from common code. */
    public static Path indexRoot() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) return null;
        return mc.gameDirectory.toPath().resolve(DIR).resolve("worlds");
    }

    private static Path entryFile(String worldId) {
        Path root = indexRoot();
        return root == null ? null : root.resolve(worldId).resolve(META_FILE);
    }

    /** Read the index entry for a given world id, or null if none. */
    public static Entry read(String worldId) {
        Path file = entryFile(worldId);
        if (file == null || !Files.exists(file)) return null;
        try {
            return GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), Entry.class);
        } catch (IOException | RuntimeException e) {
            // A corrupted side file should not be fatal — fall back to
            // the in-save marker. Log so a real bug shows up in journals.
            SharedWorldMod.LOGGER.warn("External metadata corrupt for {}: {}", worldId, e.getMessage());
            return null;
        }
    }

    /** Write (or replace) the index entry. Atomic via tmp-rename so a
     *  crash mid-write never leaves a half-formed JSON file. */
    public static void write(Entry entry) {
        Path file = entryFile(entry.world_id());
        if (file == null) return;
        Path tmp  = file.resolveSibling(META_FILE + ".tmp");
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(tmp, GSON.toJson(entry), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Remove the external index entry (and its parent {@code worlds/<id>}
     *  directory if empty). Used by share-workflow rollback to keep a
     *  failed initial share from leaving stale index entries. Silent on
     *  missing files. */
    public static void delete(String worldId) {
        Path file = entryFile(worldId);
        if (file == null) return;
        try {
            Files.deleteIfExists(file);
            Path parent = file.getParent();
            if (parent != null && Files.isDirectory(parent)) {
                try (java.util.stream.Stream<Path> ls = Files.list(parent)) {
                    if (ls.findAny().isEmpty()) Files.deleteIfExists(parent);
                }
            }
        } catch (IOException e) {
            SharedWorldMod.LOGGER.warn("Failed to delete external metadata for {}: {}",
                    worldId, e.getMessage());
        }
    }

    /** Build an entry from a marker + the marker's owning save folder. */
    public static Entry fromMarker(LocalCacheMetadata meta, Path saveDir) {
        Minecraft mc = Minecraft.getInstance();
        Path savesRoot = mc == null ? saveDir.getParent() : mc.getLevelSource().getBaseDir();
        String rel = savesRoot.relativize(saveDir).toString().replace('\\', '/');
        return new Entry(
                meta.world_id(), meta.server_url(), meta.display_name(),
                rel, meta.local_version(), meta.last_manifest_hash(),
                System.currentTimeMillis() / 1000L);
    }

    /** Reverse-lookup table: world_id → canonical save folder, drawn
     *  from the external index. Falls back to a one-time scan of
     *  saves/&lowast;/sharedworld.json when the index is empty (e.g. on
     *  the first launch after this feature lands), populating the
     *  index as it goes. */
    public static Map<String, Path> allLocal() {
        Map<String, Path> out = new HashMap<>();
        Path savesRoot = Minecraft.getInstance().getLevelSource().getBaseDir();
        Path idx = indexRoot();

        // Primary source: read the side index.
        if (Files.isDirectory(idx)) {
            try (Stream<Path> stream = Files.list(idx)) {
                stream.filter(Files::isDirectory).forEach(worldDir -> {
                    Path meta = worldDir.resolve(META_FILE);
                    if (!Files.exists(meta)) return;
                    try {
                        Entry e = GSON.fromJson(
                                Files.readString(meta, StandardCharsets.UTF_8), Entry.class);
                        if (e == null || e.local_relative_path() == null) return;
                        Path resolved = savesRoot.resolve(e.local_relative_path());
                        // Only surface the entry if the folder still
                        // exists and still carries the marker. Orphans
                        // (folder gone) and movements (marker missing)
                        // are silently dropped here — a later pass can
                        // flag them for the user.
                        if (Files.isDirectory(resolved)
                                && Files.exists(resolved.resolve(LocalCacheMetadata.FILENAME))) {
                            out.put(e.world_id(), resolved);
                        }
                    } catch (IOException | RuntimeException ignored) {}
                });
            } catch (IOException ignored) {}
        }

        // Fallback / lazy migration: if nothing turned up in the index
        // but there are markers in saves/, scan them and seed the index.
        if (out.isEmpty() && Files.isDirectory(savesRoot)) {
            try (Stream<Path> stream = Files.list(savesRoot)) {
                stream.filter(Files::isDirectory).forEach(p -> {
                    try {
                        LocalCacheMetadata m = LocalCacheMetadata.read(p);
                        if (m == null || !m.managed()) return;
                        if (!out.containsKey(m.world_id())) {
                            out.put(m.world_id(), p);
                            try { write(fromMarker(m, p)); } catch (RuntimeException ignored) {}
                        }
                    } catch (IOException ignored) {}
                });
            } catch (IOException ignored) {}
        }
        return out;
    }

    /** Convenience: write both the in-save marker and the external
     *  index entry in one call so callers can't accidentally update
     *  one and forget the other. */
    public static void writeBoth(LocalCacheMetadata meta, Path saveDir) {
        meta.write(saveDir);
        try {
            write(fromMarker(meta, saveDir));
        } catch (RuntimeException e) {
            // External index is the secondary store — failure to update
            // it should not block the operation. Log loudly.
            SharedWorldMod.LOGGER.warn("Failed to update external metadata for {}: {}",
                    meta.world_id(), e.getMessage());
        }
    }
}
