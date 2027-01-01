package com.sharedworld.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Per-save cache marker (spec §1.5). Lives at {@code <save>/sharedworld.json}.
 *
 * <p>The save folder is a cache — this file just identifies which server-side
 * world it caches and what version was last successfully synced. The server
 * holds authoritative metadata.
 */
public record LocalCacheMetadata(
        String world_id,
        String server_url,
        String display_name,
        long   local_version,
        String last_manifest_hash,
        boolean managed
) {

    public static final String FILENAME = "sharedworld.json";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static LocalCacheMetadata read(Path saveDir) throws IOException {
        Path file = saveDir.resolve(FILENAME);
        if (!Files.exists(file)) return null;
        String json = Files.readString(file, StandardCharsets.UTF_8);
        return GSON.fromJson(json, LocalCacheMetadata.class);
    }

    /** Atomic write via temp-file rename so a crash never leaves a half-written marker. */
    public void write(Path saveDir) {
        Path file = saveDir.resolve(FILENAME);
        Path tmp = saveDir.resolve(FILENAME + ".tmp");
        try {
            Files.writeString(tmp, GSON.toJson(this), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Remove the marker file from {@code saveDir}. Used to roll back a
     *  failed initial share so the world isn't permanently flagged as
     *  managed. Silent on missing files; throws on real I/O errors so
     *  the caller can decide whether to surface them. */
    public static void delete(Path saveDir) throws IOException {
        Files.deleteIfExists(saveDir.resolve(FILENAME));
    }

    public LocalCacheMetadata withVersion(long newVersion, String newManifestHash) {
        return new LocalCacheMetadata(
                world_id, server_url, display_name,
                newVersion, newManifestHash, managed);
    }
}
