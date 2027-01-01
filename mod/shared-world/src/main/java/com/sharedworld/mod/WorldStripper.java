package com.sharedworld.mod;

import com.mojang.logging.LogUtils;
import com.sharedworld.mod.platform.NbtFiles;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Pre-upload sanitiser: stages a copy of a live world folder in which
 * {@code level.dat} no longer says who the single player is. Otherwise the
 * next person to open the world would get the host's inventory and location.
 * Everyone's own state stays in the world, in one file for each player.
 *
 * <p>Minecraft has stored the single player in two ways, and both are handled
 * by what the file holds:
 * <ul>
 *   <li><b>Before 26.1</b>, the whole player is in {@code Data/Player}. It is
 *       moved into {@code playerdata/<hostUuid>.dat}.</li>
 *   <li><b>From 26.1</b>, {@code Data/singleplayer_uuid} names a file in
 *       {@code players/data}, and Minecraft gives that file to whoever opens
 *       the world. It normally is the host's own file already. If it isn't,
 *       it is copied to the host's, as Minecraft would on the next save.</li>
 * </ul>
 *
 * <p>Conservative by design: never mutates the live world. The caller
 * zips the returned staging directory and deletes it via
 * {@link #deleteRecursive}.
 */
public final class WorldStripper {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final String PLAYER = "Player";
    private static final String PLAYER_ID = "singleplayer_uuid";

    private WorldStripper() {}

    /** The id of the person playing on {@code server}, or null if it isn't a
     *  single-player world. */
    public static UUID hostUuid(MinecraftServer server) {
        var profile = server.getSingleplayerProfile();
        if (profile == null) return null;
        //? if >=1.21.9 {
        /*return profile.id();
        *///?} else
        return profile.getId();
    }

    /**
     * Copy {@code liveWorldDir} into a fresh temp directory and strip the
     * single player from every {@code level.dat} / {@code level.dat_old}
     * found. The one in the root {@code level.dat} is kept as the host's own
     * player file, overwriting any prior file.
     *
     * @param hostUuid the local player's UUID; if {@code null} (e.g. dedicated
     *                 server with no singleplayer profile), the single player
     *                 is still stripped but not kept.
     * @return the staging directory; caller deletes via {@link #deleteRecursive}.
     */
    public static Path stageStripped(Path liveWorldDir, UUID hostUuid) throws IOException {
        Path staging = Files.createTempDirectory("sharedworld-stage-");
        try {
            copyTree(liveWorldDir, staging);
            stripLevelDats(staging, hostUuid);
            return staging;
        } catch (IOException | RuntimeException e) {
            deleteRecursive(staging);
            throw e;
        }
    }

    public static void deleteRecursive(Path root) {
        if (root == null || !Files.exists(root)) return;
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.delete(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    private static void copyTree(Path src, Path dst) throws IOException {
        try (Stream<Path> walk = Files.walk(src)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                String rel = src.relativize(p).toString().replace('\\', '/');
                // Skip the same set the manifest excludes. The big win here
                // is session.lock — Minecraft holds an exclusive lock on
                // that file the entire time the world is open, so a
                // mid-play checkpoint that tries to copy it fails with
                // FileSystemException on Windows. Other excluded files
                // (logs/, marker) are skipped for consistency: there's no
                // point staging files we'd just leave out of the manifest.
                if (!rel.isEmpty() && com.sharedworld.core.ExcludeRules.isExcluded(rel)) {
                    continue;
                }
                Path target = dst.resolve(src.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static void stripLevelDats(Path staging, UUID hostUuid) throws IOException {
        try (Stream<Path> walk = Files.walk(staging)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                if (!Files.isRegularFile(p)) continue;
                String name = p.getFileName().toString();
                if (!name.equals("level.dat") && !name.equals("level.dat_old")) continue;

                CompoundTag root;
                try {
                    root = NbtFiles.read(p);
                } catch (IOException e) {
                    LOGGER.warn("WorldStripper: could not read {} — leaving as-is ({})",
                            p, e.getMessage());
                    continue;
                }

                CompoundTag data = NbtFiles.compound(root, "Data");
                if (!data.contains(PLAYER) && !data.contains(PLAYER_ID)) continue;

                // Only the root-level live level.dat carries the canonical current
                // host state. level.dat_old is a previous-save snapshot and other
                // dimension-scoped level.dats (if any mod creates them) are not
                // authoritative, so we don't overwrite playerdata from those.
                boolean isRootLive = name.equals("level.dat") && staging.equals(p.getParent());
                if (isRootLive && hostUuid != null) {
                    if (data.contains(PLAYER)) {
                        keepEmbeddedPlayer(staging, data, hostUuid);
                    } else {
                        keepNamedPlayer(staging, NbtFiles.uuid(data, PLAYER_ID), hostUuid);
                    }
                }

                data.remove(PLAYER);
                data.remove(PLAYER_ID);
                NbtFiles.write(root, p);
                LOGGER.info("WorldStripper: stripped the single player from {}",
                        staging.relativize(p));
            }
        }
    }

    private static void keepEmbeddedPlayer(Path staging, CompoundTag data, UUID hostUuid)
            throws IOException {
        Path playerdata = staging.resolve("playerdata");
        Files.createDirectories(playerdata);
        NbtFiles.write(NbtFiles.compound(data, PLAYER).copy(), playerdata.resolve(hostUuid + ".dat"));
        LOGGER.info("WorldStripper: promoted Data/Player -> playerdata/{}.dat", hostUuid);
    }

    private static void keepNamedPlayer(Path staging, UUID named, UUID hostUuid)
            throws IOException {
        if (named == null || named.equals(hostUuid)) return;
        Path players = staging.resolve("players").resolve("data");
        Path source = players.resolve(named + ".dat");
        if (!Files.isRegularFile(source)) return;
        Files.copy(source, players.resolve(hostUuid + ".dat"), StandardCopyOption.REPLACE_EXISTING);
        LOGGER.info("WorldStripper: copied players/data/{}.dat to the host's own {}.dat",
                named, hostUuid);
    }
}
