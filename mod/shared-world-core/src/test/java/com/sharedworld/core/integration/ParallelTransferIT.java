package com.sharedworld.core.integration;

import com.sharedworld.core.LeaseGrant;
import com.sharedworld.core.LeaseKeeper;
import com.sharedworld.core.Manifest;
import com.sharedworld.core.RegionFile;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.SyncException;
import com.sharedworld.core.WorldSync;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Several uploads and downloads at once, and uploads slower than the lease. */
class ParallelTransferIT extends AbstractIntegrationTest {

    /** ~20 MiB of chunks: enough for several 4 MiB batches. */
    private static void writeRegions(Path world) throws Exception {
        Random random = new Random(7);
        for (int r = 0; r < 4; r++) {
            List<RegionFile.ChunkSlot> slots = new ArrayList<>();
            for (int i = 0; i < 1024; i++) {
                byte[] body = new byte[5000];
                random.nextBytes(body);
                // Compression type 3 (none) with bytes that aren't NBT, so
                // normalising leaves the payload alone.
                ByteBuffer payload = ByteBuffer.allocate(5 + body.length);
                body[0] = 0;
                payload.putInt(body.length + 1).put((byte) 3).put(body);
                slots.add(new RegionFile.ChunkSlot(i % 32, i / 32, payload.array(), 0));
            }
            RegionFile.write(world.resolve("region/r." + r + ".0.mca"), slots);
        }
        Files.write(world.resolve("level.dat"), new byte[]{1, 2, 3});
        Files.write(world.resolve("big.bin"), new byte[5 * 1024 * 1024]);
    }

    @Test
    void parallel_round_trip_is_byte_identical() throws Exception {
        SyncClient client = harness.client();
        client.setParallelRequests(4);
        Path up = tmp("up");
        writeRegions(up);

        List<String> progress = java.util.Collections.synchronizedList(new ArrayList<>());
        Manifest manifest = WorldSync.uploadFromDir(client, up, progress::add);
        int total = manifest.distinctHashes().size();
        assertTrue(progress.stream().anyMatch(m -> m.startsWith("Uploading " + total + "/" + total)),
                "progress should reach the total");

        Path down = tmp("down");
        WorldSync.downloadToDir(client, manifest.hash(), down, Set.of(), null);
        for (String rel : List.of("region/r.0.0.mca", "region/r.3.0.mca", "level.dat", "big.bin")) {
            assertArrayEquals(Files.readAllBytes(up.resolve(rel)),
                    Files.readAllBytes(down.resolve(rel)), rel);
        }
    }

    @Test
    void server_suggests_how_many_transfers_to_run() {
        Integer suggested = harness.client().health().parallel_transfers();
        assertNotNull(suggested);
        assertTrue(suggested >= 1);
    }

    @Test
    void lease_keeper_lets_a_slow_upload_commit() throws Exception {
        SyncClient client = harness.client();
        Path dir = tmp("slow");
        Files.write(dir.resolve("level.dat"), new byte[]{1});
        String kept = client.createWorld("Kept").world_id();
        String dropped = client.createWorld("Dropped").world_id();
        // 10 seconds is the shortest lease the server grants.
        LeaseGrant grant = client.acquireLeaseWithContract(kept, "matt", "Matt", 0, 10, 10);
        LeaseGrant other = client.acquireLeaseWithContract(dropped, "matt", "Matt", 0, 10, 10);
        LeaseGrant everySecond = new LeaseGrant(grant.lease(), 1, 10, false, null);
        Manifest manifest = WorldSync.uploadFromDir(client, dir, null);
        try (LeaseKeeper keeper = new LeaseKeeper(client, everySecond)) {
            Thread.sleep(12_000);
            assertEquals(1, client.commit(kept, grant.lease().token(), 0, manifest.hash()).new_version());
        }
        SyncException refused = assertThrows(SyncException.class,
                () -> client.commit(dropped, other.lease().token(), 0, manifest.hash()));
        assertEquals(409, refused.statusCode());
    }
}
