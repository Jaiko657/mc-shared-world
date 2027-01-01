package com.sharedworld.core.integration;

import com.sharedworld.core.Lease;
import com.sharedworld.core.LeaseGrant;
import com.sharedworld.core.Manifest;
import com.sharedworld.core.RecoveryPendingException;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.WorldSync;
import com.sharedworld.core.protocol.Protocol;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises the LEASED → DIRTY → recovery state transitions, plus the
 * mod-set drift comparison wire-level.
 *
 * <p>The lease-expiry path uses the server's minimum-allowed contract
 * (10 s heartbeat / 10 s lease) so the test only has to wait ~12 s for
 * the transition to fire.
 */
class RecoveryAndModSetIT extends AbstractIntegrationTest {

    @Test
    void expired_lease_goes_dirty_and_same_account_recovers() throws Exception {
        SyncClient client = harness.client();
        Protocol.CreateWorldResponse created = client.createWorld("RecoverMe");

        // v1 baseline.
        Path saveDir = tmp("worldRecover");
        IntegrationHarness.populateFakeWorld(saveDir, 3, 11L);
        Lease lease = client.acquireLease(created.world_id(), "dan", "Dan", 0L);
        Manifest v1 = WorldSync.uploadFromDir(client, saveDir, msg -> {});
        client.commit(created.world_id(), lease.token(), 0L, v1.hash(), null);

        // Acquire with the server's minimum-allowed contract (clamped to
        // 10/10). Don't renew. Wait it out.
        LeaseGrant grant = client.acquireLeaseWithContract(
                created.world_id(), "dan", "Dan", 1L, 10, 10);
        Thread.sleep(12_000);

        // _lazy_transition runs at the top of every endpoint that needs a
        // current view — querying status is enough to trip the transition.
        Protocol.WorldStatus dirty = client.getWorldStatus(created.world_id());
        assertEquals("DIRTY", dirty.state(),
                "lease should have expired into DIRTY");
        assertEquals("dan", dirty.recovery_owner_account());

        // Foreign account can't acquire a DIRTY world — 423 Locked.
        RecoveryPendingException rpe = assertThrows(RecoveryPendingException.class,
                () -> client.acquireLease(created.world_id(), "eve", "Eve", 1L));
        assertNotNull(rpe.ownerDisplay());

        // Same account re-acquires; flag flips to recovery=true.
        LeaseGrant recover = client.acquireLeaseWithContract(
                created.world_id(), "dan", "Dan", 1L, 30, 90);
        assertTrue(recover.recovery(), "same-account re-acquire on DIRTY must report recovery");

        // World is back to LEASED.
        Protocol.WorldStatus afterAcquire = client.getWorldStatus(created.world_id());
        assertEquals("LEASED", afterAcquire.state());
        // Suppress unused-warning; grant is the original token that just
        // expired — we never used it to commit.
        assertNotNull(grant);
    }

    @Test
    void renewing_lease_keeps_world_leased_past_natural_expiry() throws Exception {
        SyncClient client = harness.client();
        Protocol.CreateWorldResponse world = client.createWorld("RenewMe");

        // 10/10 contract. We renew every ~3 s for 15 s — without the
        // renewals it would have expired into DIRTY by now.
        LeaseGrant grant = client.acquireLeaseWithContract(
                world.world_id(), "matt", "Matt", 0L, 10, 10);
        Lease lease = grant.lease();
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            long newExpiry = client.renewLease(world.world_id(), lease.token());
            assertTrue(newExpiry > 0);
            Thread.sleep(3_000);
        }

        Protocol.WorldStatus status = client.getWorldStatus(world.world_id());
        assertEquals("LEASED", status.state(),
                "with regular renewals the world must still be LEASED");
        assertEquals("matt", status.lease_owner_account());
    }

    @Test
    void recovery_discard_returns_world_to_available() throws Exception {
        SyncClient client = harness.client();
        Protocol.CreateWorldResponse world = client.createWorld("DiscardMe");

        // Get a v1 down then immediately drive to DIRTY via a short lease.
        Path saveDir = tmp("worldDiscard");
        IntegrationHarness.populateFakeWorld(saveDir, 2, 88L);
        Lease leaseV1 = client.acquireLease(world.world_id(), "matt", "Matt", 0L);
        Manifest v1 = WorldSync.uploadFromDir(client, saveDir, msg -> {});
        client.commit(world.world_id(), leaseV1.token(), 0L, v1.hash(), null);

        client.acquireLeaseWithContract(world.world_id(), "matt", "Matt", 1L, 10, 10);
        Thread.sleep(12_000);

        // Drive lazy_transition by querying status.
        assertEquals("DIRTY", client.getWorldStatus(world.world_id()).state());

        // Same-account discard — abandons local changes, world goes AVAILABLE.
        client.recoveryDiscard(world.world_id(), "matt");
        Protocol.WorldStatus afterDiscard = client.getWorldStatus(world.world_id());
        assertEquals("AVAILABLE", afterDiscard.state(),
                "discard must drop the recovery and unlock the world");
        assertNull(afterDiscard.recovery_owner_account());
    }

    @Test
    void mod_set_changes_are_reflected_on_each_commit() throws Exception {
        SyncClient client = harness.client();
        Protocol.CreateWorldResponse created = client.createWorld("ModDrift");

        Path saveDir = tmp("worldModset");
        IntegrationHarness.populateFakeWorld(saveDir, 2, 99L);

        // Commit v1 with mod set A.
        Lease lease1 = client.acquireLease(created.world_id(), "matt", "Matt", 0L);
        Manifest v1 = WorldSync.uploadFromDir(client, saveDir, msg -> {});
        client.commit(created.world_id(), lease1.token(), 0L, v1.hash(),
                List.of("neoforge", "sharedworld", "jei"));

        Protocol.WorldStatus afterV1 = client.getWorldStatus(created.world_id());
        String hashA = afterV1.mod_set_hash();
        assertNotNull(hashA);
        assertEquals(List.of("jei", "neoforge", "sharedworld"), afterV1.mod_set(),
                "server should normalise mod ids: sorted + lowercased");

        // Commit v2 with mod set B (added one mod, kept the rest).
        java.nio.file.Files.write(saveDir.resolve("level.dat"), new byte[]{4, 4, 4, 4});
        Lease lease2 = client.acquireLease(created.world_id(), "matt", "Matt", 1L);
        Manifest v2 = WorldSync.uploadFromDir(client, saveDir, msg -> {});
        client.commit(created.world_id(), lease2.token(), 1L, v2.hash(),
                List.of("neoforge", "sharedworld", "jei", "iris"));

        Protocol.WorldStatus afterV2 = client.getWorldStatus(created.world_id());
        assertNotEquals(hashA, afterV2.mod_set_hash(),
                "different mod set must produce a different hash");
        assertEquals(List.of("iris", "jei", "neoforge", "sharedworld"), afterV2.mod_set());
    }

    @Test
    void commit_without_mod_set_preserves_previous_value() throws Exception {
        SyncClient client = harness.client();
        Protocol.CreateWorldResponse created = client.createWorld("ModPreserve");
        Path saveDir = tmp("worldPreserve");
        IntegrationHarness.populateFakeWorld(saveDir, 2, 33L);

        Lease lease1 = client.acquireLease(created.world_id(), "matt", "Matt", 0L);
        Manifest v1 = WorldSync.uploadFromDir(client, saveDir, msg -> {});
        client.commit(created.world_id(), lease1.token(), 0L, v1.hash(),
                List.of("neoforge", "sharedworld"));
        String hashV1 = client.getWorldStatus(created.world_id()).mod_set_hash();

        // v2 ships without a mod set (e.g. older mod that pre-dates the
        // field). Server should leave the previous value in place rather
        // than wiping it.
        java.nio.file.Files.write(saveDir.resolve("level.dat"), new byte[]{7, 7});
        Lease lease2 = client.acquireLease(created.world_id(), "matt", "Matt", 1L);
        Manifest v2 = WorldSync.uploadFromDir(client, saveDir, msg -> {});
        client.commit(created.world_id(), lease2.token(), 1L, v2.hash(), null);

        Protocol.WorldStatus afterV2 = client.getWorldStatus(created.world_id());
        assertEquals(hashV1, afterV2.mod_set_hash(),
                "absent mod_set must not erase the recorded one");
    }
}
