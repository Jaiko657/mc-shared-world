package com.sharedworld.core.integration;

import com.sharedworld.core.Lease;
import com.sharedworld.core.Manifest;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.WorldSync;
import com.sharedworld.core.protocol.Protocol;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Sanity check on the enriched {@code /api/health} payload. Uptime
 * monitors poll this; an accidental field-rename or wrong-type would
 * silently break their alerting.
 */
class HealthIT extends AbstractIntegrationTest {

    @Test
    void health_payload_includes_enriched_counts() throws Exception {
        SyncClient client = harness.client();

        // Fresh server: zero of everything, no last commit.
        Protocol.HealthResponse h0 = client.health();
        assertTrue(h0.ok());
        assertEquals(0, h0.leased_count(), "no worlds yet so nothing leased");
        assertEquals(0, h0.dirty_count(), "no worlds yet so nothing dirty");
        assertNotNull(h0.live_bytes(), "live_bytes field must be present");

        // Create + commit a world; live_bytes goes up, last_commit_at is set.
        Protocol.CreateWorldResponse w = client.createWorld("HealthCheck");
        Path dir = tmp("hc");
        IntegrationHarness.populateFakeWorld(dir, 2, 77L);
        Lease lease = client.acquireLease(w.world_id(), "matt", "Matt", 0L);
        Manifest m = WorldSync.uploadFromDir(client, dir, msg -> {});
        client.commit(w.world_id(), lease.token(), 0L, m.hash(), null);

        Protocol.HealthResponse h1 = client.health();
        assertEquals(0, h1.leased_count(),
                "lease was cleared by the commit; nothing leased now");
        assertTrue(h1.live_bytes() > 0, "should have bytes on disk after a commit");
        assertNotNull(h1.last_commit_at(), "last_commit_at should be set after a commit");
    }

    @Test
    void leased_count_reflects_active_leases() throws Exception {
        SyncClient client = harness.client();
        Protocol.CreateWorldResponse w = client.createWorld("LeasedCheck");
        client.acquireLease(w.world_id(), "matt", "Matt", 0L);
        Protocol.HealthResponse h = client.health();
        assertEquals(1, h.leased_count());
    }
}
