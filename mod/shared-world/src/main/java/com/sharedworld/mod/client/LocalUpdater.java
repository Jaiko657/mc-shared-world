package com.sharedworld.mod.client;

import com.sharedworld.core.LocalCacheMetadata;
import com.sharedworld.core.Manifest;
import com.sharedworld.core.WorldSync;
import com.sharedworld.mod.Config;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Centralised download + apply pipeline. Three call sites:
 *
 * <ul>
 *   <li>{@code WorldStateCache.spawnAutoUpdate} — background update when
 *       the badge sees the world is behind.</li>
 *   <li>{@code UpdatingScreen} — foreground cold-cache update when the
 *       user clicks Play on a stale local copy.</li>
 *   <li>{@code SharedWorldsBrowserScreen} — explicit first-time checkout
 *       from the Browse list.</li>
 * </ul>
 *
 * <p>All methods are blocking I/O — call them from background threads only.
 * The {@link Consumer} parameter surfaces per-object progress so each
 * caller can render its own status text (cache state, screen status, toast).
 *
 * <p>Downloads use the manifest+objects flow: the manifest tells us
 * the (path, hash) of every file the world should contain. Files already
 * present locally with the right hash are skipped; missing files are
 * fetched from {@code /api/objects/&lt;hash&gt;}; extra local files are
 * deleted (except the marker files protected by {@link #PRESERVED}).
 */
public final class LocalUpdater {

    /** Sink that ignores progress messages. */
    public static final Consumer<String> SILENT = m -> {};

    /** Files kept across a download regardless of whether the manifest
     *  references them. {@code sharedworld.json} is our own marker;
     *  {@code session.lock} is Minecraft's. */
    private static final Set<String> PRESERVED = Set.of("sharedworld.json", "session.lock");

    private LocalUpdater() {}

    /**
     * Replace the contents of an existing shared-world save folder with the
     * server's specified version. On success the marker is rewritten with
     * {@code (targetVersion, targetManifestHash)}.
     *
     * <p>Anything the server doesn't have is kept as a private copy first,
     * unless the player chose to discard it.
     */
    public static void applyVersion(Path saveDir, LocalCacheMetadata meta,
                                    long targetVersion, String targetManifestHash,
                                    Consumer<String> progress) throws IOException {
        if (targetManifestHash == null || targetManifestHash.isEmpty()) {
            throw new IOException("server has no manifest for this version yet");
        }
        Consumer<String> p = progress == null ? SILENT : progress;
        // Rare: the server's owner freed a world that was waiting for this
        // player's changes, or restored an older backup.
        if (meta.needsPrivateCopy(Config.syncClient())) {
            p.accept("Keeping a copy of your version…");
            PrivateCopy.make(saveDir);
            // So that trying again after a failed download doesn't make
            // another copy.
            meta.withDiscardPending(true).write(saveDir);
        }
        Consumer<String> withOverlay = msg -> {
            OverlayActivity.set("download", msg);
            p.accept(msg);
        };
        OverlayActivity.set("download", "preparing");
        Manifest applied;
        try {
            applied = WorldSync.downloadToDir(
                    Config.syncClient(), targetManifestHash, saveDir, PRESERVED, withOverlay);
        } finally {
            OverlayActivity.clear();
        }
        com.sharedworld.mod.ExternalMetadata.writeBoth(
                meta.withVersion(targetVersion, applied.hash()), saveDir);
    }

    /**
     * Initial checkout: create a fresh save folder (display-name derived,
     * de-duplicated against existing folders), download the manifest and
     * referenced objects, write a marker pinned to {@code currentVersion}.
     *
     * <p>Atomic: the world is downloaded into a sibling {@code .partial}
     * directory and renamed into place only after the marker has been
     * written. A mid-download failure (network drop, mod crash, user
     * abort) leaves no world directory under the final name — the
     * {@code .partial} sibling is removed in the failure branch. This
     * stops the "Bench A (2), Bench A (3), Bench A (5)" pile-up of
     * corrupted partial worlds when a download has to be retried.
     *
     * @return the path of the created save folder
     */
    public static Path checkoutFresh(Path savesRoot, String worldId, String displayName,
                                     long currentVersion, String currentManifestHash,
                                     Consumer<String> progress) throws IOException {
        if (currentManifestHash == null || currentManifestHash.isEmpty()) {
            throw new IOException("server has no manifest for this world yet");
        }
        Consumer<String> p = progress == null ? SILENT : progress;
        // Pick the final name now so directory-name collisions are
        // resolved deterministically. The .partial sibling reserves the
        // staging area: if a previous failed attempt left one behind
        // (mod crash, JVM killed mid-download), clear it first.
        Path finalDir = freshSaveDir(savesRoot, displayName);
        Path partialDir = finalDir.resolveSibling(finalDir.getFileName() + ".partial");
        deleteRecursively(partialDir);
        Files.createDirectories(partialDir);

        Consumer<String> withOverlay = msg -> {
            OverlayActivity.set("download", msg);
            p.accept(msg);
        };
        OverlayActivity.set("download", "preparing");
        Manifest applied;
        boolean success = false;
        try {
            applied = WorldSync.downloadToDir(
                    Config.syncClient(), currentManifestHash, partialDir, PRESERVED, withOverlay);
            com.sharedworld.mod.ExternalMetadata.writeBoth(
                    new LocalCacheMetadata(
                            worldId,
                            Config.SERVER_URL.get(),
                            displayName,
                            0,
                            "",
                            true).withVersion(currentVersion, applied.hash()),
                    partialDir);
            // Atomic publish — saves/<final> only ever exists when the
            // marker + every referenced blob is on disk.
            Files.move(partialDir, finalDir, StandardCopyOption.ATOMIC_MOVE);
            success = true;
        } finally {
            OverlayActivity.clear();
            if (!success) {
                // Best-effort cleanup. Errors here aren't fatal — leaving
                // a .partial behind is preferable to masking the real
                // download error, and the next attempt will clear it.
                try { deleteRecursively(partialDir); } catch (IOException ignored) {}
            }
        }
        return finalDir;
    }

    /** Recursively delete a directory tree if it exists. No-op if the
     *  path doesn't exist. Single-walk for cheapness. */
    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) return;
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }
            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * Pick a filesystem-safe save folder name derived from {@code displayName},
     * appending {@code " (N)"} on collision. Unicode is preserved — only
     * OS-illegal characters (Windows reserved set) are replaced. Trailing
     * dots and spaces are stripped because Windows refuses to create those.
     * The name is capped at 200 characters to leave headroom for the
     * {@code " (N)"} suffix and Windows' 255-char component limit.
     */
    public static Path freshSaveDir(Path savesRoot, String displayName) {
        String base = displayName == null ? "" : displayName;
        // Windows-illegal: <>:"/\|?* and ASCII control chars. Linux only forbids /.
        // Targeting the Windows set keeps things cross-platform safe.
        base = base.replaceAll("[<>:\"/\\\\|?*\\p{Cntrl}]", "_").trim();
        while (base.endsWith(".") || base.endsWith(" ")) {
            base = base.substring(0, base.length() - 1);
        }
        if (base.isEmpty()) base = "shared-world";
        if (base.length() > 200) base = base.substring(0, 200);

        Path candidate = savesRoot.resolve(base);
        int n = 2;
        while (Files.exists(candidate)) {
            candidate = savesRoot.resolve(base + " (" + n + ")");
            n++;
        }
        return candidate;
    }
}
