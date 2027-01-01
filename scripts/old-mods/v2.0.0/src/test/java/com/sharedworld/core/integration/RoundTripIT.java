package com.sharedworld.core.integration;

import com.sharedworld.core.Hashing;
import com.sharedworld.core.Lease;
import com.sharedworld.core.Manifest;
import com.sharedworld.core.ObjectRef;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.WorldSync;
import com.sharedworld.core.protocol.Protocol;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Upload-then-download round-trip: the byte tree that came back must be
 * identical to the one we sent up. Catches the {@code ofFileDownload} /
 * {@code Content-Disposition} class of bugs that pytest's Flask test
 * client missed, because that bug only surfaces when a real HTTP client
 * tries to write the response body to disk.
 */
class RoundTripIT extends AbstractIntegrationTest {

    @Test
    void upload_then_download_reproduces_identical_byte_tree() throws Exception {
        SyncClient client = harness.client();
        Protocol.CreateWorldResponse world = client.createWorld("RoundTrip");

        Path uploadDir = tmp("upload");
        IntegrationHarness.populateFakeWorld(uploadDir, 8, 123L);
        Map<String, byte[]> expected = snapshotTree(uploadDir);

        Lease lease = client.acquireLease(world.world_id(), "matt", "Matt", 0L);
        Manifest manifest = WorldSync.uploadFromDir(client, uploadDir, msg -> {});
        client.commit(world.world_id(), lease.token(), 0L, manifest.hash(), null);

        // Download to a fresh empty dir.
        Path downloadDir = tmp("download");
        Manifest applied = WorldSync.downloadToDir(
                client, manifest.hash(), downloadDir, java.util.Set.of(), msg -> {});
        assertEquals(manifest.hash(), applied.hash(),
                "downloaded manifest hash must equal uploaded");

        Map<String, byte[]> actual = snapshotTree(downloadDir);
        assertEquals(expected.keySet(), actual.keySet(),
                "every uploaded path must reappear after download");
        for (String path : expected.keySet()) {
            assertArrayEquals(expected.get(path), actual.get(path),
                    "byte content drift on " + path);
        }
    }

    @Test
    void download_prunes_extra_local_files_not_in_manifest() throws Exception {
        SyncClient client = harness.client();
        Protocol.CreateWorldResponse world = client.createWorld("PruneOnDownload");

        Path uploadDir = tmp("originalUpload");
        IntegrationHarness.populateFakeWorld(uploadDir, 3, 5L);
        Lease lease = client.acquireLease(world.world_id(), "matt", "Matt", 0L);
        Manifest manifest = WorldSync.uploadFromDir(client, uploadDir, msg -> {});
        client.commit(world.world_id(), lease.token(), 0L, manifest.hash(), null);

        // Local dir starts with extra files that the manifest does not
        // reference. These should be pruned by downloadToDir.
        Path local = tmp("localWithExtras");
        Files.write(local.resolve("stray-file.txt"), "boo".getBytes());
        Files.createDirectories(local.resolve("stray-dir"));
        Files.write(local.resolve("stray-dir/junk.bin"), new byte[]{1, 2, 3});

        WorldSync.downloadToDir(client, manifest.hash(), local,
                java.util.Set.of(), msg -> {});

        assertFalse(Files.exists(local.resolve("stray-file.txt")),
                "stray top-level file should be pruned");
        assertFalse(Files.exists(local.resolve("stray-dir/junk.bin")),
                "stray nested file should be pruned");
    }

    @Test
    void download_preserves_caller_listed_paths() throws Exception {
        SyncClient client = harness.client();
        Protocol.CreateWorldResponse world = client.createWorld("PreservedFiles");

        Path uploadDir = tmp("baseUpload");
        IntegrationHarness.populateFakeWorld(uploadDir, 2, 6L);
        Lease lease = client.acquireLease(world.world_id(), "matt", "Matt", 0L);
        Manifest manifest = WorldSync.uploadFromDir(client, uploadDir, msg -> {});
        client.commit(world.world_id(), lease.token(), 0L, manifest.hash(), null);

        // The shared mod uses this exact mechanism to keep the
        // sharedworld.json marker around through download passes.
        Path local = tmp("localWithMarker");
        Files.write(local.resolve("sharedworld.json"), "{\"managed\":true}".getBytes());

        WorldSync.downloadToDir(client, manifest.hash(), local,
                java.util.Set.of("sharedworld.json"), msg -> {});

        assertTrue(Files.exists(local.resolve("sharedworld.json")),
                "preserved path must survive the download prune");
    }

    private static Map<String, byte[]> snapshotTree(Path root) throws IOException {
        Map<String, byte[]> out = new HashMap<>();
        try (Stream<Path> walk = Files.walk(root)) {
            walk.filter(Files::isRegularFile).forEach(p -> {
                String rel = root.relativize(p).toString().replace('\\', '/');
                try {
                    out.put(rel, Files.readAllBytes(p));
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
        }
        return out;
    }

    /** Distant Horizons' cache stays on each player's own computer, even if
     *  an older version of the mod uploaded one. */
    @Test
    void distant_horizons_cache_is_never_shared_or_replaced() throws Exception {
        SyncClient client = harness.client();
        String cache = "data/DistantHorizons.sqlite";
        Path sender = tmp("dhSender");
        IntegrationHarness.populateFakeWorld(sender, 3, 17L);
        Files.createDirectories(sender.resolve("data"));
        Files.write(sender.resolve(cache), new byte[] {1, 2, 3});
        Manifest clean = WorldSync.uploadFromDir(client, sender, msg -> {});
        assertTrue(clean.entries().stream().noneMatch(e -> e.path().equals(cache)));

        // What an older version would have uploaded.
        Path file = sender.resolve(cache);
        String hash = Hashing.sha256Hex(file);
        client.putObject(hash, file);
        var entries = new java.util.ArrayList<>(clean.entries());
        entries.add(new Manifest.Entry(cache, new ObjectRef(hash, 3)));
        entries.sort(java.util.Comparator.comparing(Manifest.Entry::path));
        Manifest old = new Manifest(entries, clean.regions());
        client.postManifest(old.canonicalJsonBytes());

        Path player = tmp("dhPlayer");
        Files.createDirectories(player.resolve("data"));
        Files.write(player.resolve(cache), new byte[] {9});
        Files.write(player.resolve(cache + "-wal"), new byte[] {8});
        for (Manifest m : java.util.List.of(old, clean)) {
            WorldSync.downloadToDir(client, m.hash(), player, java.util.Set.of(), msg -> {});
            assertArrayEquals(new byte[] {9}, Files.readAllBytes(player.resolve(cache)));
            assertArrayEquals(new byte[] {8}, Files.readAllBytes(player.resolve(cache + "-wal")));
            assertTrue(Files.exists(player.resolve("level.dat")));
        }
    }

    /** Sanity: hashing a file via {@link Hashing#sha256Hex(Path)} matches
     *  the manifest's recorded hash. Catches subtle stream-handling bugs
     *  in the file hashing helper. */
    @Test
    void manifest_hashes_match_disk_hashes() throws Exception {
        Path dir = tmp("hashSanity");
        IntegrationHarness.populateFakeWorld(dir, 3, 91L);
        Manifest m = com.sharedworld.core.ManifestBuilder.manifestFor(dir);
        for (Manifest.Entry e : m.entries()) {
            String diskHash = Hashing.sha256Hex(dir.resolve(e.path()));
            assertEquals(e.hash(), diskHash,
                    "manifest hash for " + e.path() + " disagrees with on-disk file");
        }
    }
}
