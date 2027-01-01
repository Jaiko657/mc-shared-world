package com.sharedworld.core.integration;

import com.sharedworld.core.FlakyProxy;
import com.sharedworld.core.FlakyProxy.Fault;
import com.sharedworld.core.Lease;
import com.sharedworld.core.Manifest;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.SyncException;
import com.sharedworld.core.WorldSync;
import com.sharedworld.core.protocol.Protocol;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** One dropped connection must not fail a save or a download. */
class DroppedConnectionIT extends AbstractIntegrationTest {

    private final List<String> broken = new CopyOnWriteArrayList<>();

    /** Breaks the first request whose first line contains each of {@code parts}. */
    private FlakyProxy proxy(Fault fault, String... parts) throws Exception {
        return new FlakyProxy(URI.create(harness.baseUrl()).getPort(), line -> {
            for (String part : parts) {
                if (line.contains(part) && !broken.contains(part)) {
                    broken.add(part);
                    return fault;
                }
            }
            return Fault.NONE;
        });
    }

    private static Protocol.CommitResponse commit(SyncClient client, String world, Lease lease,
                                                  Manifest m) throws Exception {
        return WorldSync.commit(client, world, lease.token(), 0L, m.hash(), null, null);
    }

    @Test
    void save_survives_a_drop_at_every_step() throws Exception {
        String world = harness.client().createWorld("Drops").world_id();
        Path dir = tmp("world");
        IntegrationHarness.populateFakeWorld(dir, 5, 3L);
        String[] steps = {"/missing", "/_batch", "/manifests", "/commit"};
        try (FlakyProxy proxy = proxy(Fault.DROP_REQUEST, steps)) {
            SyncClient client = new SyncClient(proxy.url(), "");
            client.setParallelRequests(1);
            Lease lease = client.acquireLease(world, "matt", "Matt", 0L);
            Manifest m = WorldSync.uploadFromDir(client, dir, msg -> {});
            assertEquals(1, commit(client, world, lease, m).new_version());
        }
        assertEquals(List.of(steps), broken, "every step should have been broken once");
    }

    @Test
    void commit_whose_answer_was_lost_counts_as_saved() throws Exception {
        String world = harness.client().createWorld("LostAnswer").world_id();
        Path dir = tmp("world");
        Files.write(dir.resolve("level.dat"), new byte[]{1, 2, 3});
        try (FlakyProxy proxy = proxy(Fault.DROP_REPLY, "/commit")) {
            SyncClient client = new SyncClient(proxy.url(), "");
            Lease lease = client.acquireLease(world, "matt", "Matt", 0L);
            Manifest m = WorldSync.uploadFromDir(client, dir, msg -> {});
            Protocol.CommitResponse saved = commit(client, world, lease, m);
            assertEquals(1, saved.new_version());
            assertEquals(m.hash(), saved.manifest_hash());
        }
        assertEquals(List.of("/commit"), broken);
        assertEquals(1, harness.client().getWorldStatus(world).current_version());
    }

    @Test
    void refused_commit_is_not_mistaken_for_a_lost_answer() throws Exception {
        String world = harness.client().createWorld("Refused").world_id();
        Path dir = tmp("world");
        Files.write(dir.resolve("level.dat"), new byte[]{1, 2, 3});
        try (FlakyProxy proxy = proxy(Fault.DROP_REQUEST, "/commit")) {
            SyncClient client = new SyncClient(proxy.url(), "");
            Lease lease = client.acquireLease(world, "matt", "Matt", 0L);
            Manifest m = WorldSync.uploadFromDir(client, dir, msg -> {});
            client.releaseLease(world, lease.token());
            SyncException e = assertThrows(SyncException.class,
                    () -> commit(client, world, lease, m));
            assertEquals(409, e.statusCode());
        }
        assertEquals(0, harness.client().getWorldStatus(world).current_version());
    }

    @Test
    void download_survives_a_drop() throws Exception {
        Path dir = tmp("world");
        IntegrationHarness.populateFakeWorld(dir, 5, 4L);
        Manifest m = WorldSync.uploadFromDir(harness.client(), dir, msg -> {});
        Path down = tmp("down");
        try (FlakyProxy proxy = proxy(Fault.DROP_REPLY, "/manifests", "/_fetch")) {
            SyncClient client = new SyncClient(proxy.url(), "");
            WorldSync.downloadToDir(client, m.hash(), down, Set.of(), null);
        }
        assertEquals(2, broken.size());
        for (Manifest.Entry e : m.entries()) {
            assertArrayEquals(Files.readAllBytes(dir.resolve(e.path())),
                    Files.readAllBytes(down.resolve(e.path())), e.path());
        }
    }
}
