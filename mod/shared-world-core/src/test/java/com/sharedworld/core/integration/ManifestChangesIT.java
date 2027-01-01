package com.sharedworld.core.integration;

import com.sharedworld.core.FlakyProxy;
import com.sharedworld.core.FlakyProxy.Fault;
import com.sharedworld.core.Manifest;
import com.sharedworld.core.RegionFile;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.WorldSync;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** After the first save, only changes to the list of chunks are sent. */
class ManifestChangesIT extends AbstractIntegrationTest {

    private final List<String> requests = new CopyOnWriteArrayList<>();

    private SyncClient recorded() throws Exception {
        return new SyncClient(new FlakyProxy(harness::port, line -> {
            if (line.startsWith("POST")) requests.add(line.split(" ")[1]);
            return Fault.NONE;
        }).url(), "");
    }

    private static List<RegionFile.ChunkSlot> chunks(int count, int firstSeed) {
        List<RegionFile.ChunkSlot> slots = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            byte[] payload = new byte[50];
            payload[3] = 46;
            payload[4] = 3;
            payload[5] = (byte) (firstSeed + i);
            slots.add(new RegionFile.ChunkSlot(i % 32, i / 32, payload, firstSeed + i));
        }
        return slots;
    }

    private Path world() throws Exception {
        Path dir = tmp("world");
        Files.writeString(dir.resolve("level.dat"), "one");
        Files.writeString(dir.resolve("old.dat"), "old");
        RegionFile.write(dir.resolve("region/r.0.0.mca"), chunks(40, 1));
        RegionFile.write(dir.resolve("region/r.1.0.mca"), chunks(5, 60));
        return dir;
    }

    /** A file, a region and some chunks go, and others change or appear. */
    private static void change(Path dir) throws Exception {
        Files.writeString(dir.resolve("level.dat"), "two");
        Files.delete(dir.resolve("old.dat"));
        Files.delete(dir.resolve("region/r.1.0.mca"));
        var slots = chunks(40, 1);
        slots.remove(39);
        slots.remove(3);
        slots.set(0, chunks(1, 100).get(0));
        RegionFile.write(dir.resolve("region/r.0.0.mca"), slots);
        RegionFile.write(dir.resolve("entities/r.0.0.mca"), chunks(2, 110));
    }

    private void assertDownloadsAs(Path dir, Manifest m) throws Exception {
        Path copy = tmp("copy");
        WorldSync.downloadToDir(harness.client(), m.hash(), copy, Set.of(), null);
        for (String f : List.of("level.dat")) {
            assertArrayEquals(Files.readAllBytes(dir.resolve(f)), Files.readAllBytes(copy.resolve(f)));
        }
        assertFalse(Files.exists(copy.resolve("old.dat")));
        assertFalse(Files.exists(copy.resolve("region/r.1.0.mca")));
        for (String f : List.of("region/r.0.0.mca", "entities/r.0.0.mca")) {
            var want = RegionFile.read(dir.resolve(f));
            var got = RegionFile.read(copy.resolve(f));
            assertEquals(want.size(), got.size());
            for (int i = 0; i < want.size(); i++) {
                assertEquals(want.get(i).x(), got.get(i).x());
                assertArrayEquals(want.get(i).rawPayload(), got.get(i).rawPayload());
            }
        }
    }

    @Test
    void second_save_sends_only_changes() throws Exception {
        SyncClient client = recorded();
        Path dir = world();
        WorldSync.uploadFromDir(client, dir, null);
        requests.clear();
        change(dir);
        Manifest m = WorldSync.uploadFromDir(client, dir, null);
        assertEquals(List.of("/api/objects/missing", "/api/objects/_batch", "/api/manifests/_changes"), requests);
        assertDownloadsAs(dir, m);
    }

    @Test
    void save_after_a_download_sends_only_changes() throws Exception {
        Path dir = world();
        Manifest first = WorldSync.uploadFromDir(harness.client(), dir, null);
        SyncClient friend = recorded();
        Path theirs = tmp("theirs");
        WorldSync.downloadToDir(friend, first.hash(), theirs, Set.of(), null);
        requests.clear();
        change(theirs);
        Manifest m = WorldSync.uploadFromDir(friend, theirs, null);
        assertTrue(requests.contains("/api/manifests/_changes"), requests.toString());
        assertFalse(requests.contains("/api/manifests"), requests.toString());
        assertDownloadsAs(theirs, m);
    }

    @Test
    void everything_is_sent_again_if_the_server_lost_the_earlier_save() throws Exception {
        SyncClient client = recorded();
        Path dir = world();
        WorldSync.uploadFromDir(client, dir, null);
        // As cleanup does with a save nobody needs any more.
        harness.kill();
        try (Stream<Path> files = Files.walk(harness.dataDir())) {
            for (Path p : (Iterable<Path>) files.sorted(java.util.Comparator.reverseOrder())::iterator) {
                if (!p.equals(harness.dataDir())) Files.delete(p);
            }
        }
        harness.start();
        change(dir);
        Manifest m = WorldSync.uploadFromDir(client, dir, null);
        assertTrue(requests.containsAll(List.of("/api/manifests/_changes", "/api/manifests")));
        assertDownloadsAs(dir, m);
    }
}
