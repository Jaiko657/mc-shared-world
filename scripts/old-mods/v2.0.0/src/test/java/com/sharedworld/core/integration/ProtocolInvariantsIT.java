package com.sharedworld.core.integration;

import com.sharedworld.core.Hashing;
import com.sharedworld.core.Lease;
import com.sharedworld.core.Manifest;
import com.sharedworld.core.ObjectRef;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.SyncException;
import com.sharedworld.core.WorldSync;
import com.sharedworld.core.protocol.Protocol;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Per-route invariant checks. These are the rules the §15 "things to not
 * regress" list rests on — every one is a small adversarial scenario.
 */
class ProtocolInvariantsIT extends AbstractIntegrationTest {

    @Test
    void hash_mismatch_on_put_is_rejected_with_409() throws Exception {
        SyncClient client = harness.client();
        Path dir = tmp("hashCheck");
        Path liar = dir.resolve("liar.bin");
        // Real bytes for "hello world" but we'll claim a different hash.
        Files.write(liar, "hello world".getBytes());
        String fakeHash = "0".repeat(64);

        SyncException ex = assertThrows(SyncException.class,
                () -> client.putObject(fakeHash, liar));
        assertEquals(409, ex.statusCode(),
                "server must reject bodies whose hash doesn't match the URL");
    }

    @Test
    void commit_with_stale_base_version_is_rejected() throws Exception {
        SyncClient client = harness.client();
        Protocol.CreateWorldResponse world = client.createWorld("BaseDrift");

        Path dir = tmp("baseDrift");
        IntegrationHarness.populateFakeWorld(dir, 2, 14L);
        Lease lease = client.acquireLease(world.world_id(), "matt", "Matt", 0L);
        Manifest m = WorldSync.uploadFromDir(client, dir, msg -> {});

        // Claim base_version=5 when world is at v0. Optimistic concurrency
        // is enforced *at commit time* — even though we hold a valid lease,
        // the stale base_version must 409.
        SyncException ex = assertThrows(SyncException.class,
                () -> client.commit(world.world_id(), lease.token(), 5L, m.hash(), null));
        assertEquals(409, ex.statusCode());

        // Correct base_version still works.
        Protocol.CommitResponse ok = client.commit(
                world.world_id(), lease.token(), 0L, m.hash(), null);
        assertEquals(1, ok.new_version());
    }

    @Test
    void commit_with_bogus_lease_token_is_rejected() throws Exception {
        SyncClient client = harness.client();
        Protocol.CreateWorldResponse world = client.createWorld("StolenToken");

        Path dir = tmp("stolen");
        IntegrationHarness.populateFakeWorld(dir, 2, 19L);
        // Hold a real lease as alice — uploads succeed under it.
        Lease alice = client.acquireLease(world.world_id(), "alice", "Alice", 0L);
        Manifest m = WorldSync.uploadFromDir(client, dir, msg -> {});

        // Forge a "lease token" that was never issued. Commit must 409 —
        // the token re-check at commit time is what stops a stale or
        // spoofed token from publishing a version.
        SyncException ex = assertThrows(SyncException.class,
                () -> client.commit(world.world_id(),
                        "not-a-real-token-just-some-padding-xxxxxxxxxxxxxxxxxxxxxxxxxx",
                        0L, m.hash(), null));
        assertEquals(409, ex.statusCode());
        // Sanity: alice's real token still works.
        Protocol.CommitResponse ok = client.commit(
                world.world_id(), alice.token(), 0L, m.hash(), null);
        assertEquals(1, ok.new_version());
    }

    @Test
    void manifest_with_missing_object_is_rejected() throws Exception {
        SyncClient client = harness.client();
        // Build a manifest that references an object hash we never PUT.
        // Server must 409 the manifest, never store a dangling reference.
        byte[] body = "bytes-we-will-not-upload".getBytes();
        Path scratch = tmp("danglingSource").resolve("orphan.bin");
        java.nio.file.Files.write(scratch, body);
        String orphanHash = Hashing.sha256Hex(scratch);
        Manifest m = Manifest.of(java.util.Map.of(
                "orphan.bin", new ObjectRef(orphanHash, (long) body.length)));

        SyncException ex = assertThrows(SyncException.class,
                () -> client.postManifest(m.canonicalJsonBytes()));
        assertEquals(409, ex.statusCode());
    }

    @Test
    void put_object_is_idempotent_on_repeat() throws Exception {
        SyncClient client = harness.client();
        Path dir = tmp("idempotent");
        Path file = dir.resolve("blob.bin");
        Files.write(file, "stable bytes".getBytes());
        String hash = Hashing.sha256Hex(file);
        // First upload stores; second one is a no-op store but still 200.
        client.putObject(hash, file);
        client.putObject(hash, file);
        assertTrue(client.objectsMissing(List.of(hash)).isEmpty());
    }
}
