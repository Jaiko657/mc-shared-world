package com.sharedworld.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.sharedworld.core.protocol.Protocol;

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
        boolean managed,
        /** The player threw away the changes in this folder, but the server's
         *  version hasn't replaced them yet. Until it has, the folder must not
         *  be opened or treated as synced, whatever {@code local_version} says. */
        boolean discard_pending,
        /** Whether the world has been opened since it was last in sync, so
         *  that the folder may hold changes the server doesn't have. Null if
         *  an older version of the mod wrote the marker and we can't tell. */
        Boolean opened
) {

    public LocalCacheMetadata(String world_id, String server_url, String display_name,
                              long local_version, String last_manifest_hash, boolean managed) {
        this(world_id, server_url, display_name, local_version, last_manifest_hash, managed, false, null);
    }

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

    /** The marker after the folder was synced to {@code newVersion}, which
     *  also completes any pending discard. */
    public LocalCacheMetadata withVersion(long newVersion, String newManifestHash) {
        return new LocalCacheMetadata(
                world_id, server_url, display_name,
                newVersion, newManifestHash, managed, false, false);
    }

    public LocalCacheMetadata withDiscardPending(boolean pending) {
        return new LocalCacheMetadata(
                world_id, server_url, display_name,
                local_version, last_manifest_hash, managed, pending, opened);
    }

    /** The marker for a world that is about to be opened. */
    public LocalCacheMetadata withOpened() {
        return new LocalCacheMetadata(
                world_id, server_url, display_name,
                local_version, last_manifest_hash, managed, discard_pending, true);
    }

    /** True if the folder is known to hold nothing that isn't on the server. */
    public boolean nothingToSave() {
        return Boolean.FALSE.equals(opened);
    }

    /** True if replacing the folder could destroy changes that the player
     *  hasn't saved or thrown away. */
    public boolean mayHaveUnsavedChanges() {
        return Boolean.TRUE.equals(opened) && !discard_pending;
    }

    /** True if the folder has to be replaced with the server's version before
     *  it can be played. The server can also be behind, or have another
     *  version with the same number, after an older backup was restored. */
    public boolean needsDownload(Protocol.WorldStatus server) {
        if (server.current_version() <= 0) return false; // it has nothing to offer
        return discard_pending
                || server.current_version() != local_version
                || isOtherThanMine(server.current_manifest_hash());
    }

    /**
     * Whether replacing the folder would destroy something that the server
     * doesn't have and the player didn't throw away: unsaved changes, or a
     * version that the server lost when an older backup was restored.
     */
    public boolean needsPrivateCopy(SyncClient client) throws IOException {
        if (discard_pending) return false;
        if (mayHaveUnsavedChanges()) return true;
        if (local_version <= 0) return false;
        Protocol.WorldStatus server =
                Retry.run(m -> {}, () -> client.getWorldStatus(world_id));
        if (local_version > server.current_version()) return true;
        if (local_version == server.current_version()) {
            return isOtherThanMine(server.current_manifest_hash());
        }
        if (last_manifest_hash == null || last_manifest_hash.isEmpty()) return false;
        // An old version that the server no longer keeps isn't worth a copy.
        if (server.oldest_version() != null && local_version < server.oldest_version()) return false;
        return !Retry.run(m -> {}, () -> client.hasManifest(last_manifest_hash));
    }

    private boolean isOtherThanMine(String manifestHash) {
        return manifestHash != null && !manifestHash.isEmpty()
                && last_manifest_hash != null && !last_manifest_hash.isEmpty()
                && !manifestHash.equals(last_manifest_hash);
    }
}
