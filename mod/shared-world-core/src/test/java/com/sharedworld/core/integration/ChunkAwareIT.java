package com.sharedworld.core.integration;

import com.sharedworld.core.Hashing;
import com.sharedworld.core.Lease;
import com.sharedworld.core.Manifest;
import com.sharedworld.core.ManifestBuilder;
import com.sharedworld.core.RegionFile;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.WorldSync;
import com.sharedworld.core.protocol.Protocol;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end validation of the chunk-aware (1.1.0) upload/download path.
 *
 * <p>The whole point of chunk-awareness is that a single-block edit between
 * two commits re-uploads only the changed chunk, not the whole 5 MiB region
 * file. These tests prove that the missing-list shrinks accordingly on the
 * second commit, and that a round trip survives a chunk-level edit.
 */
class ChunkAwareIT extends AbstractIntegrationTest {

    /** Count files under {@code objects/<aa>/<sha>}. Object storage is a
     *  two-level fan-out, so we recurse one level deep and total the leaves. */
    private static long countObjects(Path objectsRoot) throws java.io.IOException {
        if (!Files.isDirectory(objectsRoot)) return 0L;
        long count = 0L;
        try (var walk = Files.walk(objectsRoot)) {
            count = walk.filter(Files::isRegularFile).count();
        }
        return count;
    }

    private static byte[] payloadOf(int seed, int dataLen) {
        // [length:int32 BE][comp:1][data:N]. Total bytes = 5 + N.
        byte[] out = new byte[5 + dataLen];
        int hdr = 1 + dataLen;
        out[0] = (byte) ((hdr >> 24) & 0xff);
        out[1] = (byte) ((hdr >> 16) & 0xff);
        out[2] = (byte) ((hdr >> 8) & 0xff);
        out[3] = (byte) (hdr & 0xff);
        out[4] = 2; // zlib
        for (int i = 0; i < dataLen; i++) {
            out[i + 5] = (byte) (seed * 31 + i);
        }
        return out;
    }

    /** Build a fake world with one region file at the given path. */
    private static void writeRegion(Path worldRoot, String rel,
                                    List<RegionFile.ChunkSlot> slots) throws Exception {
        Path mca = worldRoot.resolve(rel);
        Files.createDirectories(mca.getParent());
        RegionFile.write(mca, slots);
    }

    @Test
    void region_with_chunks_uploads_only_changed_chunks_on_second_commit() throws Exception {
        SyncClient client = harness.client();
        Protocol.CreateWorldResponse world = client.createWorld("Chunky");

        // v1: world with one region file containing 5 chunks.
        Path dir = tmp("world");
        Files.write(dir.resolve("level.dat"), new byte[]{1, 2, 3});
        List<RegionFile.ChunkSlot> v1Slots = new ArrayList<>();
        v1Slots.add(new RegionFile.ChunkSlot(0, 0, payloadOf(1, 1000), 100));
        v1Slots.add(new RegionFile.ChunkSlot(1, 0, payloadOf(2, 1100), 101));
        v1Slots.add(new RegionFile.ChunkSlot(2, 0, payloadOf(3, 1200), 102));
        v1Slots.add(new RegionFile.ChunkSlot(3, 0, payloadOf(4, 1300), 103));
        v1Slots.add(new RegionFile.ChunkSlot(0, 1, payloadOf(5, 1400), 104));
        writeRegion(dir, "region/r.0.0.mca", v1Slots);

        Lease lease1 = client.acquireLease(world.world_id(), "matt", "Matt", 0L);
        Manifest v1 = WorldSync.uploadFromDir(client, dir, msg -> {});
        // The manifest must carry a region entry, not a file entry, for the .mca.
        assertEquals(1, v1.regions().size(), "expected one region entry");
        assertEquals("region/r.0.0.mca", v1.regions().get(0).path());
        assertEquals(5, v1.regions().get(0).chunks().size());
        client.commit(world.world_id(), lease1.token(), 0L, v1.hash(), null);

        // v2: change just chunk (1,0). All others unchanged.
        List<RegionFile.ChunkSlot> v2Slots = new ArrayList<>(v1Slots);
        v2Slots.set(1, new RegionFile.ChunkSlot(1, 0, payloadOf(99, 1100), 200));
        writeRegion(dir, "region/r.0.0.mca", v2Slots);

        Lease lease2 = client.acquireLease(world.world_id(), "matt", "Matt", 1L);
        // Build v2 manifest first (without uploading) so we can probe the
        // missing-list shape before the upload happens.
        Manifest v2 = ManifestBuilder.manifestFor(dir);
        // The new chunk's hash should be one of the manifest's referenced hashes.
        String newChunkHash = Hashing.hex(Hashing.sha256().digest(v2Slots.get(1).rawPayload()));
        assertTrue(v2.distinctHashes().contains(newChunkHash),
                "manifest should reference the new chunk's hash");

        List<String> missing = client.objectsMissing(v2.distinctHashes());
        // Exactly the changed chunk should be missing on the server.
        assertEquals(List.of(newChunkHash), missing,
                "only the changed chunk should be missing on v2 commit");

        // Finish v2 upload + commit.
        Manifest v2Uploaded = WorldSync.uploadFromDir(client, dir, msg -> {});
        assertEquals(v2.hash(), v2Uploaded.hash());
        client.commit(world.world_id(), lease2.token(), 1L, v2Uploaded.hash(), null);
    }

    @Test
    void region_round_trip_preserves_chunk_payloads() throws Exception {
        SyncClient client = harness.client();
        Protocol.CreateWorldResponse world = client.createWorld("RoundTripChunks");

        Path uploadDir = tmp("upload");
        Files.write(uploadDir.resolve("level.dat"), new byte[]{1, 2, 3, 4});
        List<RegionFile.ChunkSlot> input = List.of(
                new RegionFile.ChunkSlot(0, 0, payloadOf(1, 500), 1700000000),
                new RegionFile.ChunkSlot(5, 7, payloadOf(2, 5000), 1700000001),
                new RegionFile.ChunkSlot(31, 31, payloadOf(3, 100), 1700000002)
        );
        writeRegion(uploadDir, "region/r.0.0.mca", input);

        Lease lease = client.acquireLease(world.world_id(), "matt", "Matt", 0L);
        Manifest m = WorldSync.uploadFromDir(client, uploadDir, msg -> {});
        client.commit(world.world_id(), lease.token(), 0L, m.hash(), null);

        Path downloadDir = tmp("download");
        WorldSync.downloadToDir(client, m.hash(), downloadDir, Set.of(), msg -> {});

        Path downloadedMca = downloadDir.resolve("region/r.0.0.mca");
        assertTrue(Files.isRegularFile(downloadedMca),
                "downloaded region file should exist");
        // Parse and compare chunk payloads — every input chunk should round-trip
        // byte-identically, even if the file's sector layout differs.
        List<RegionFile.ChunkSlot> roundtripped = RegionFile.read(downloadedMca);
        assertEquals(input.size(), roundtripped.size());
        for (var in : input) {
            boolean found = false;
            for (var rt : roundtripped) {
                if (rt.x() == in.x() && rt.z() == in.z()) {
                    found = true;
                    assertArrayEquals(in.rawPayload(), rt.rawPayload(),
                            "chunk (" + in.x() + "," + in.z() + ") payload differs");
                    // Slot timestamps are intentionally zeroed during upload
                    // (so a no-op resave doesn't churn the manifest hash); MC
                    // re-stamps them on next save, so the value after a
                    // round-trip is 0 regardless of the input.
                    assertEquals(0, rt.timestamp(),
                            "chunk (" + in.x() + "," + in.z() + ") timestamp should be zeroed");
                    break;
                }
            }
            assertTrue(found, "chunk (" + in.x() + "," + in.z() + ") missing after round trip");
        }
        // level.dat should also have come through as a normal file entry.
        assertArrayEquals(new byte[]{1, 2, 3, 4},
                Files.readAllBytes(downloadDir.resolve("level.dat")));
    }

    /** Commit {@code dir} on top of {@code base}; returns the manifest hash. */
    private static String commitDir(SyncClient client, String worldId, Path dir,
                                    long base) throws Exception {
        Lease lease = client.acquireLease(worldId, "matt", "Matt", base);
        Manifest m = WorldSync.uploadFromDir(client, dir, msg -> {});
        client.commit(worldId, lease.token(), base, m.hash(), null);
        return m.hash();
    }

    /** Replace one chunk the way a Minecraft save would, keeping the rest. */
    private static void editChunk(Path dir, int x, byte[] payload, int timestamp) throws Exception {
        List<RegionFile.ChunkSlot> slots =
                new ArrayList<>(RegionFile.read(dir.resolve("region/r.0.0.mca")));
        slots.removeIf(s -> s.x() == x && s.z() == 0);
        slots.add(new RegionFile.ChunkSlot(x, 0, payload, timestamp));
        writeRegion(dir, "region/r.0.0.mca", slots);
    }

    @Test
    void other_players_chunk_edit_survives_download_then_commit() throws Exception {
        // Downloads stamp every slot with timestamp 0, so a hash cached for
        // one downloaded version must not be reused for the next one.
        SyncClient client = harness.client();
        String world = client.createWorld("TwoPlayers").world_id();
        Path alice = tmp("alice");
        Path bob = tmp("bob");
        Files.write(bob.resolve("level.dat"), new byte[]{1});
        writeRegion(bob, "region/r.0.0.mca", List.of(
                new RegionFile.ChunkSlot(0, 0, payloadOf(1, 500), 100),
                new RegionFile.ChunkSlot(1, 0, payloadOf(2, 500), 100)));
        String v1 = commitDir(client, world, bob, 0L);

        // Alice downloads v1 and plays in chunk 1 only, caching chunk 0's hash.
        WorldSync.downloadToDir(client, v1, alice, Set.of(), msg -> {});
        editChunk(alice, 1, payloadOf(3, 500), 200);
        String v2 = commitDir(client, world, alice, 1L);

        // Bob builds in chunk 0.
        WorldSync.downloadToDir(client, v2, bob, Set.of(), msg -> {});
        byte[] bobsBuild = payloadOf(50, 500);
        editChunk(bob, 0, bobsBuild, 300);
        String v3 = commitDir(client, world, bob, 2L);

        // Alice picks up Bob's build, then plays in chunk 1 again.
        WorldSync.downloadToDir(client, v3, alice, Set.of(), msg -> {});
        editChunk(alice, 1, payloadOf(4, 500), 400);
        String v4 = commitDir(client, world, alice, 3L);

        Path fresh = tmp("fresh");
        WorldSync.downloadToDir(client, v4, fresh, Set.of(), msg -> {});
        byte[] published = RegionFile.read(fresh.resolve("region/r.0.0.mca")).stream()
                .filter(s -> s.x() == 0 && s.z() == 0).findFirst().orElseThrow().rawPayload();
        assertArrayEquals(bobsBuild, published, "Bob's build was replaced by an older chunk");
    }

    @Test
    void noop_resave_skips_upload_when_base_manifest_matches() throws Exception {
        // The "I went in, did nothing, exited" path: rebuild manifest for an
        // unchanged world tree and pass the previous commit's manifest hash
        // as base. uploadFromDir must short-circuit — no objects/missing
        // call, no manifest POST. Verify by counting objects on the server
        // before and after the second upload — they must be unchanged.
        SyncClient client = harness.client();
        Protocol.CreateWorldResponse world = client.createWorld("NoopResave");

        Path dir = tmp("noop");
        Files.write(dir.resolve("level.dat"), new byte[]{1, 2, 3});
        List<RegionFile.ChunkSlot> slots = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            slots.add(new RegionFile.ChunkSlot(i, 0, payloadOf(i + 1, 400), 100 + i));
        }
        writeRegion(dir, "region/r.0.0.mca", slots);

        Lease lease1 = client.acquireLease(world.world_id(), "matt", "Matt", 0L);
        Manifest v1 = WorldSync.uploadFromDir(client, dir, msg -> {});
        client.commit(world.world_id(), lease1.token(), 0L, v1.hash(), null);

        long objectsBefore = countObjects(harness.dataDir().resolve("objects"));

        // Second pass: same dir, build new manifest claiming v1's hash as
        // base. uploadFromDir should not touch the network beyond what
        // hashing already did locally.
        Lease lease2 = client.acquireLease(world.world_id(), "matt", "Matt", 1L);
        Manifest v2 = WorldSync.uploadFromDir(client, dir, v1.hash(), msg -> {});
        assertEquals(v1.hash(), v2.hash(),
                "noop resave should produce a byte-identical manifest");

        long objectsAfter = countObjects(harness.dataDir().resolve("objects"));
        assertEquals(objectsBefore, objectsAfter,
                "noop resave should not store any new objects");

        // The commit itself still bumps version (server hasn't been told it's a noop).
        client.commit(world.world_id(), lease2.token(), 1L, v2.hash(), null);
    }

    @Test
    void large_manifest_uses_gzip_on_wire() throws Exception {
        // Indirect proof: gzipped POST must round-trip via the server. The
        // SyncClient enables gzip above ~4 KiB; a region with many chunks
        // easily exceeds that. We don't sniff headers here, just confirm
        // that the server accepts the gzipped form and the resulting
        // manifest is readable.
        SyncClient client = harness.client();
        Protocol.CreateWorldResponse world = client.createWorld("Gzipped");

        Path dir = tmp("gzworld");
        Files.write(dir.resolve("level.dat"), new byte[]{0});
        List<RegionFile.ChunkSlot> slots = new ArrayList<>();
        for (int i = 0; i < 80; i++) {
            int x = i % 32, z = i / 32;
            slots.add(new RegionFile.ChunkSlot(x, z, payloadOf(i + 1, 300), 0));
        }
        writeRegion(dir, "region/r.0.0.mca", slots);

        Lease lease = client.acquireLease(world.world_id(), "matt", "Matt", 0L);
        Manifest m = WorldSync.uploadFromDir(client, dir, msg -> {});
        // 80 chunks × ~120 bytes/entry = ~10 KiB JSON, comfortably above the
        // 4 KiB gzip threshold. The fact that the upload + commit succeeded
        // is the proof that the gzip path round-trips.
        assertTrue(m.canonicalJsonBytes().length > 4096,
                "expected manifest body to exceed gzip threshold");
        client.commit(world.world_id(), lease.token(), 0L, m.hash(), null);

        // Fetch and reparse — the server's GET returns the original
        // (uncompressed) canonical JSON, which must hash to the same value.
        byte[] fetched = client.getManifestBytes(m.hash());
        Manifest parsed = Manifest.fromCanonicalJson(
                new String(fetched, java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(m.hash(), parsed.hash());
    }

    @Test
    void mobs_upload_by_chunk_even_when_saved_twice_in_a_second() throws Exception {
        SyncClient client = harness.client();
        Path dir = tmp("mobs");
        String mobs = "DIM-1/entities/r.0.0.mca";
        List<RegionFile.ChunkSlot> slots = new ArrayList<>(List.of(
                new RegionFile.ChunkSlot(0, 0, payloadOf(1, 1000), 100),
                new RegionFile.ChunkSlot(1, 0, payloadOf(2, 1000), 100)));
        writeRegion(dir, mobs, slots);
        WorldSync.uploadFromDir(client, dir, msg -> {});

        // Same timestamp, different content.
        slots.set(1, new RegionFile.ChunkSlot(1, 0, payloadOf(3, 1000), 100));
        writeRegion(dir, mobs, slots);
        assertEquals(1, client.objectsMissing(ManifestBuilder.manifestFor(dir).distinctHashes()).size());
        Manifest saved = WorldSync.uploadFromDir(client, dir, msg -> {});

        Path copy = tmp("mobs-copy");
        WorldSync.downloadToDir(client, saved.hash(), copy, Set.of(), null);
        assertArrayEquals(slots.get(1).rawPayload(),
                RegionFile.read(copy.resolve(mobs)).get(1).rawPayload());
    }
}
