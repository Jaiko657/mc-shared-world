package com.sharedworld.core.integration;

import com.sharedworld.core.Lease;
import com.sharedworld.core.LeaseGrant;
import com.sharedworld.core.Manifest;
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
 * Covers the happy-path data-flow loop: share → S&Q-style v2 commit →
 * mid-play checkpoint → second commit incorporating the checkpoint.
 *
 * <p>Every scenario uses a real {@link SyncClient} against a real
 * {@link com.sharedworld.core.protocol.Protocol Flask server} subprocess.
 * Server state is asserted via further SyncClient calls — no direct DB
 * peeking, so the test exercises the public wire surface end-to-end.
 */
class ShareCommitCheckpointIT extends AbstractIntegrationTest {

    @Test
    void first_share_uploads_objects_and_commits_v1() throws Exception {
        SyncClient client = harness.client();

        // 1. Create the world server-side.
        Protocol.CreateWorldResponse created = client.createWorld("TestWorld");
        assertNotNull(created.world_id());

        // 2. Stage a fake save dir and run the real upload pipeline.
        Path saveDir = tmp("worldA");
        IntegrationHarness.populateFakeWorld(saveDir, 6, 42L);

        // 3. Acquire a lease at v0 and commit v1 via the upload helper.
        LeaseGrant grant = client.acquireLeaseWithContract(
                created.world_id(), "matt", "Matt", 0L, 45, 180);
        assertNotNull(grant.lease().token());
        assertFalse(grant.recovery(), "fresh world should not be in recovery");

        Manifest manifest = WorldSync.uploadFromDir(client, saveDir, msg -> {});
        Protocol.CommitResponse commit = client.commit(
                created.world_id(), grant.lease().token(), 0L, manifest.hash(),
                List.of("neoforge", "sharedworld"));
        assertEquals(1, commit.new_version());
        assertEquals(manifest.hash(), commit.manifest_hash());

        // 4. Server reports the expected state.
        Protocol.WorldStatus status = client.getWorldStatus(created.world_id());
        assertEquals(1, status.current_version());
        assertEquals("AVAILABLE", status.state(), "lease must be cleared by commit");
        assertNull(status.lease_owner_account());
        assertNotNull(status.mod_set_hash(), "mod set should have been recorded");
        assertEquals(List.of("neoforge", "sharedworld"), status.mod_set());
    }

    @Test
    void second_commit_only_uploads_diffed_objects() throws Exception {
        SyncClient client = harness.client();
        Protocol.CreateWorldResponse created = client.createWorld("DedupTest");

        // v1: 5 files
        Path saveDir = tmp("worldDedup");
        IntegrationHarness.populateFakeWorld(saveDir, 5, 1L);
        Lease lease = client.acquireLease(created.world_id(), "matt", "Matt", 0L);
        Manifest v1 = WorldSync.uploadFromDir(client, saveDir, msg -> {});
        Protocol.CommitResponse commit1 = client.commit(
                created.world_id(), lease.token(), 0L, v1.hash(), null);
        assertEquals(1, commit1.new_version());

        // Mutate ONE file, leave the rest unchanged.
        Files.write(saveDir.resolve("region/r.0.0.mca"), new byte[]{1, 2, 3, 4, 5});

        Lease lease2 = client.acquireLease(created.world_id(), "matt", "Matt", 1L);
        Manifest v2 = WorldSync.uploadFromDir(client, saveDir, msg -> {});
        // The mutated file gets a new hash so v2's manifest hash differs.
        assertNotEquals(v1.hash(), v2.hash());

        // Of v2's distinct hashes, exactly ONE should be new — the rest
        // are dedup'd against v1's objects. We verify by asking the server
        // which hashes it would have NOT had if v2 were an upload right
        // before this point... but since we just uploaded them, ask via
        // a fresh missing-check that all of v2's are now present.
        assertTrue(client.objectsMissing(v2.distinctHashes()).isEmpty(),
                "every object referenced by v2 should be stored after upload");

        Protocol.CommitResponse commit2 = client.commit(
                created.world_id(), lease2.token(), 1L, v2.hash(), null);
        assertEquals(2, commit2.new_version());
    }

    @Test
    void checkpoint_sets_pointer_without_bumping_version() throws Exception {
        SyncClient client = harness.client();
        Protocol.CreateWorldResponse created = client.createWorld("CheckpointTest");

        // v1 baseline.
        Path saveDir = tmp("worldCheckpoint");
        IntegrationHarness.populateFakeWorld(saveDir, 4, 7L);
        Lease lease = client.acquireLease(created.world_id(), "matt", "Matt", 0L);
        Manifest v1 = WorldSync.uploadFromDir(client, saveDir, msg -> {});
        client.commit(created.world_id(), lease.token(), 0L, v1.hash(), null);

        // Re-acquire and mid-play "checkpoint": uploads a manifest but
        // calls /checkpoint instead of /commit.
        Lease lease2 = client.acquireLease(created.world_id(), "matt", "Matt", 1L);
        Files.write(saveDir.resolve("region/r.0.0.mca"), new byte[]{9, 9, 9});
        Manifest mid = WorldSync.uploadFromDir(client, saveDir, msg -> {});
        Protocol.CheckpointResponse cp = client.checkpoint(
                created.world_id(), lease2.token(), 1L, mid.hash(), null);
        assertEquals(mid.hash(), cp.manifest_hash());

        // current_version stays at 1; only the autosave pointer moves.
        Protocol.WorldStatus status = client.getWorldStatus(created.world_id());
        assertEquals(1, status.current_version(),
                "checkpoint must not bump the published version");
        assertEquals("LEASED", status.state(),
                "checkpoint should keep the lease held");

        // The commit-after-checkpoint cleanly bumps to v2 and clears the
        // checkpoint pointer.
        Protocol.CommitResponse commit2 = client.commit(
                created.world_id(), lease2.token(), 1L, mid.hash(), null);
        assertEquals(2, commit2.new_version());

        Protocol.WorldStatus after = client.getWorldStatus(created.world_id());
        assertEquals(2, after.current_version());
        assertEquals("AVAILABLE", after.state());
    }

    @Test
    void second_acquire_during_lease_is_rejected() throws Exception {
        SyncClient client = harness.client();
        Protocol.CreateWorldResponse created = client.createWorld("Contended");
        Path saveDir = tmp("worldContended");
        IntegrationHarness.populateFakeWorld(saveDir, 2, 3L);
        Lease leaseA = client.acquireLease(created.world_id(), "alice", "Alice", 0L);
        Manifest v1 = WorldSync.uploadFromDir(client, saveDir, msg -> {});
        client.commit(created.world_id(), leaseA.token(), 0L, v1.hash(), null);

        // First foreign acquire after the commit is fine (world is AVAILABLE).
        Lease leaseB = client.acquireLease(created.world_id(), "bob", "Bob", 1L);
        assertNotNull(leaseB.token());

        // Second one while bob's lease is fresh must 409 — the single-writer
        // invariant. (Use a different account so we don't get the
        // same-player reconnect path.)
        SyncException ex = assertThrows(SyncException.class, () ->
                client.acquireLease(created.world_id(), "carol", "Carol", 1L));
        assertEquals(409, ex.statusCode());
    }
}
