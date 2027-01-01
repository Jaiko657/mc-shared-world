package com.sharedworld.core.integration;

import com.sharedworld.core.Manifest;
import com.sharedworld.core.RegionFile;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.SyncException;
import com.sharedworld.core.WorldSync;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** World size must be limited by the disk, not by the game's memory. */
class LargeWorldIT extends AbstractIntegrationTest {

    private static final int REGIONS = 12;
    private static final int BIG_FILE = 24 * 1024 * 1024;
    private static final String HEAP = "-Xmx48m";

    /** Chunks that don't compress and that normalising leaves alone. */
    private static byte[] chunk(Random random, int length) {
        byte[] body = new byte[length];
        random.nextBytes(body);
        body[0] = 0;
        return ByteBuffer.allocate(5 + length).putInt(length + 1).put((byte) 3).put(body).array();
    }

    private static void writeRegion(Path world, String rel, int chunks, long seed) throws Exception {
        Random random = new Random(seed);
        List<RegionFile.ChunkSlot> slots = new ArrayList<>();
        for (int i = 0; i < chunks; i++) {
            slots.add(new RegionFile.ChunkSlot(i % 32, i / 32, chunk(random, 7000), 0));
        }
        RegionFile.write(world.resolve(rel), slots);
    }

    private static Map<String, String> hashes(Path world) throws Exception {
        Map<String, String> out = new HashMap<>();
        try (Stream<Path> files = Files.walk(world)) {
            for (Path f : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                String rel = world.relativize(f).toString();
                if (!rel.startsWith(".sharedworld-cache")) {
                    out.put(rel, com.sharedworld.core.Hashing.sha256Hex(f));
                }
            }
        }
        return out;
    }

    /** Runs in a process of its own with a small heap. */
    public static final class Copy {
        public static void main(String[] args) throws Exception {
            SyncClient client = new SyncClient(args[0], "");
            client.setParallelRequests(2);
            Manifest m = WorldSync.uploadFromDir(client, Path.of(args[1]), msg -> {});
            WorldSync.downloadToDir(client, m.hash(), Path.of(args[2]), Set.of(), null);
        }
    }

    @Test
    void world_larger_than_the_heap_uploads_and_downloads() throws Exception {
        Path up = tmp("up");
        Path down = tmp("down");
        for (int r = 0; r < REGIONS; r++) writeRegion(up, "region/r." + r + ".0.mca", 1024, r);
        byte[] big = new byte[BIG_FILE];
        new Random(1).nextBytes(big);
        Files.write(up.resolve("big.bin"), big);

        Process p = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), HEAP,
                "-cp", System.getProperty("java.class.path"), Copy.class.getName(),
                harness.baseUrl(), up.toString(), down.toString())
                .redirectErrorStream(true).start();
        var output = new ByteArrayOutputStream();
        p.getInputStream().transferTo(output);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), output.toString());
        assertEquals(hashes(up), hashes(down));
    }

    @Test
    void failed_download_leaves_the_world_as_it_was() throws Exception {
        SyncClient client = harness.client();
        Path theirs = tmp("theirs");
        writeRegion(theirs, "region/r.0.0.mca", 20, 1);
        writeRegion(theirs, "region/r.1.0.mca", 20, 2);
        Files.write(theirs.resolve("level.dat"), new byte[]{9, 9});
        Manifest m = WorldSync.uploadFromDir(client, theirs, msg -> {});

        Path mine = tmp("mine");
        writeRegion(mine, "region/r.0.0.mca", 20, 1);
        writeRegion(mine, "region/r.1.0.mca", 20, 3);
        Files.write(mine.resolve("level.dat"), new byte[]{1});
        Files.write(mine.resolve("extra.dat"), new byte[]{2});
        Map<String, String> before = hashes(mine);

        // Lose one of the chunks it needs.
        String lost = m.regions().get(1).chunks().get(7).hash();
        Path object = harness.dataDir().resolve("objects").resolve(lost.substring(0, 2)).resolve(lost);
        byte[] bytes = Files.readAllBytes(object);
        Files.delete(object);
        assertThrows(SyncException.class,
                () -> WorldSync.downloadToDir(client, m.hash(), mine, Set.of(), null));
        assertEquals(before, hashes(mine));

        // And it works once the server is whole again.
        Files.write(object, bytes);
        WorldSync.downloadToDir(client, m.hash(), mine, Set.of(), null);
        assertEquals(hashes(theirs), hashes(mine));
    }
}
