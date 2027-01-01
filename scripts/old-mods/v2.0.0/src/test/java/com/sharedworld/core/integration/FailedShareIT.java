package com.sharedworld.core.integration;

import com.sharedworld.core.Lease;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.SyncException;
import com.sharedworld.core.WorldSync;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** A first share that can't work says why, and leaves nothing behind. */
class FailedShareIT extends AbstractIntegrationTest {

    @Override
    protected Map<String, String> extraServerEnv() {
        return Map.of("SHARED_WORLD_MAX_OBJECT_BYTES", String.valueOf(5 * 1024 * 1024));
    }

    @Test
    void oversized_file_is_named_and_the_empty_world_removed() throws Exception {
        SyncClient client = harness.client();
        String world = client.createWorld("TooBig").world_id();
        Lease lease = client.acquireLease(world, "matt", "Matt", 0L);
        Path dir = tmp("world");
        Files.createDirectories(dir.resolve("data"));
        Files.write(dir.resolve("data/huge.dat"), new byte[6 * 1024 * 1024]);

        SyncException e = assertThrows(SyncException.class,
                () -> WorldSync.uploadFromDir(client, dir, msg -> {}));
        assertEquals(413, e.statusCode());
        assertTrue(e.getMessage().contains("huge.dat is 6.0 MiB"), e.getMessage());

        client.cancelShare(world, lease.token());
        assertEquals(404, assertThrows(SyncException.class,
                () -> client.getWorldStatus(world)).statusCode());
    }
}
