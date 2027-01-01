package com.sharedworld.core.integration;

import com.sharedworld.core.SyncClient;
import com.sharedworld.core.SyncException;
import com.sharedworld.core.protocol.Protocol;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises invite minting/redemption and the multi-object batch PUT
 * endpoint end-to-end against the real server.
 */
class InvitesAndBatchIT extends AbstractIntegrationTest {

    @Test
    void invite_code_is_5_digits_and_can_be_redeemed_once() {
        SyncClient client = harness.client();
        Protocol.CreateWorldResponse world = client.createWorld("InviteWorld");

        Protocol.InviteCreateResponse invite = client.createInvite(world.world_id());
        assertEquals(5, invite.code().length());
        assertTrue(invite.code().chars().allMatch(Character::isDigit),
                "code must be all-digits");
        assertTrue(invite.expires_at() > 0);

        Protocol.InviteRedeemResponse redeem = client.redeemInvite(invite.code());
        assertEquals(world.world_id(), redeem.world_id());
        assertEquals("InviteWorld", redeem.display_name());

        // Same code is single-use.
        SyncException second = assertThrows(SyncException.class,
                () -> client.redeemInvite(invite.code()));
        assertEquals(404, second.statusCode());
    }

    @Test
    void issuing_new_invite_invalidates_previous_active_one() {
        SyncClient client = harness.client();
        Protocol.CreateWorldResponse world = client.createWorld("OneActiveOnly");
        Protocol.InviteCreateResponse first = client.createInvite(world.world_id());
        Protocol.InviteCreateResponse second = client.createInvite(world.world_id());

        // First code must no longer redeem.
        SyncException stale = assertThrows(SyncException.class,
                () -> client.redeemInvite(first.code()));
        assertEquals(404, stale.statusCode());

        // Second still works.
        Protocol.InviteRedeemResponse ok = client.redeemInvite(second.code());
        assertEquals(world.world_id(), ok.world_id());
    }

    @Test
    void repeated_bad_codes_eventually_lock_out_the_caller() {
        SyncClient client = harness.client();
        // No need to even mint a code — just feed bogus ones.
        // Five bad attempts trip the rate limiter.
        for (int i = 0; i < 5; i++) {
            try {
                client.redeemInvite(String.format("%05d", 50000 + i));
            } catch (SyncException ignored) {
                // expected 404 ("code not valid")
            }
        }
        SyncException lockout = assertThrows(SyncException.class,
                () -> client.redeemInvite("12345"));
        assertEquals(429, lockout.statusCode());
    }

    @Test
    void batch_put_with_mixed_stored_and_new_handles_both_paths() throws Exception {
        SyncClient client = harness.client();
        Path dir = tmp("mixedBatch");
        java.util.Random rng = new java.util.Random(99);

        // 1. Pre-store 3 objects via single PUT.
        java.util.List<Map.Entry<String, Path>> alreadyStored = new ArrayList<>();
        java.util.List<String> storedHashes = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            byte[] b = new byte[128];
            rng.nextBytes(b);
            Path f = dir.resolve("pre-" + i + ".bin");
            Files.write(f, b);
            String h = sha256Hex(b);
            client.putObject(h, f);
            alreadyStored.add(new java.util.AbstractMap.SimpleEntry<>(h, f));
            storedHashes.add(h);
        }
        // 2. Now batch upload a mix: same 3 already-stored + 3 brand-new.
        java.util.List<Map.Entry<String, Path>> batch = new ArrayList<>(alreadyStored);
        java.util.List<String> newHashes = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            byte[] b = new byte[128];
            rng.nextBytes(b);
            Path f = dir.resolve("new-" + i + ".bin");
            Files.write(f, b);
            String h = sha256Hex(b);
            batch.add(new java.util.AbstractMap.SimpleEntry<>(h, f));
            newHashes.add(h);
        }
        client.putObjectsBatch(batch);

        // Both sets should now be present. The already-stored branch
        // drains its frame bytes without rewriting; the new branch
        // writes them. Either bug (no drain → bad offset / no write →
        // missing object) would show up here.
        java.util.List<String> all = new ArrayList<>(storedHashes);
        all.addAll(newHashes);
        assertTrue(client.objectsMissing(all).isEmpty(),
                "after mixed batch every hash should be stored");
    }

    @Test
    void batch_put_stores_every_object_in_one_request() throws Exception {
        SyncClient client = harness.client();
        Path dir = tmp("batchObjects");

        // Generate 20 small distinct objects so the batch path is exercised
        // rather than the single-PUT fallback for large files.
        List<Map.Entry<String, Path>> objects = new ArrayList<>();
        List<String> hashes = new ArrayList<>();
        java.util.Random rng = new java.util.Random(17);
        for (int i = 0; i < 20; i++) {
            byte[] b = new byte[64 + rng.nextInt(256)];
            rng.nextBytes(b);
            Path f = dir.resolve("obj-" + i + ".bin");
            Files.write(f, b);
            String hex = sha256Hex(b);
            objects.add(new java.util.AbstractMap.SimpleEntry<>(hex, f));
            hashes.add(hex);
        }
        // Pre-condition: server doesn't have any of these yet.
        assertEquals(hashes.size(), client.objectsMissing(hashes).size(),
                "fresh server should report every object as missing");

        client.putObjectsBatch(objects);

        // Post-condition: every object is now present.
        assertTrue(client.objectsMissing(hashes).isEmpty(),
                "after batch upload every hash should be stored");
    }

    /** Regression test for the v1.1.5 bugfix: very large worlds carry
     *  more distinct objects than the server's per-request hash cap
     *  (100k), and the client must split the missing-list query into
     *  multiple POSTs transparently. Before v1.1.5 this threw a 413. */
    @Test
    void objects_missing_chunks_oversized_inputs() {
        SyncClient client = harness.client();
        // 130k synthetic well-formed hashes, none stored on the server.
        // Server returns "all missing" for each chunk; we verify the
        // concatenated response covers every input.
        int n = 130_000;
        List<String> hashes = new ArrayList<>(n);
        StringBuilder sb = new StringBuilder(64);
        for (int i = 0; i < n; i++) {
            sb.setLength(0);
            String s = Integer.toHexString(i);
            for (int p = s.length(); p < 64; p++) sb.append('0');
            sb.append(s);
            hashes.add(sb.toString());
        }
        List<String> missing = client.objectsMissing(hashes);
        assertEquals(n, missing.size(),
                "every synthetic hash should be reported missing");
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest d = MessageDigest.getInstance("SHA-256");
        d.update(data);
        byte[] out = d.digest();
        StringBuilder sb = new StringBuilder(out.length * 2);
        for (byte b : out) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
