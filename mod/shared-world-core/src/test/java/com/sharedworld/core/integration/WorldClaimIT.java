package com.sharedworld.core.integration;

import com.sharedworld.core.LocalCacheMetadata;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.WorldClaim;
import com.sharedworld.core.WorldSync;
import com.sharedworld.core.protocol.Protocol;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorldClaimIT extends AbstractIntegrationTest {

    private Optional<WorldClaim> claim(LocalCacheMetadata meta, String account) throws IOException {
        return WorldClaim.claim(harness.client(), meta, account, account, 45, 180, null, false, null, m -> {});
    }

    private LocalCacheMetadata save(LocalCacheMetadata meta, String content) throws Exception {
        SyncClient client = harness.client();
        WorldClaim claim = claim(meta, "ann").orElseThrow();
        Path dir = tmp("world");
        Files.writeString(dir.resolve("level.dat"), content);
        Protocol.CommitResponse saved = WorldSync.commit(client, meta.world_id(),
                claim.grant().lease().token(), meta.local_version(),
                WorldSync.uploadFromDir(client, dir, m -> {}).hash(), List.of(), m -> {});
        return meta.withVersion(saved.new_version(), saved.manifest_hash());
    }

    private LocalCacheMetadata share() throws Exception {
        String id = harness.client().createWorld("World").world_id();
        return save(new LocalCacheMetadata(id, "", "World", 0, "", true), "one");
    }

    private String state(LocalCacheMetadata meta) {
        return harness.client().getWorldStatus(meta.world_id()).state();
    }

    @Test
    void a_folder_that_fell_behind_has_to_be_updated_first() throws Exception {
        LocalCacheMetadata v1 = share();
        LocalCacheMetadata v2 = save(v1, "two");
        assertTrue(claim(v1, "ben").isEmpty());
        assertEquals("AVAILABLE", state(v1));
        assertTrue(claim(v2, "ben").isPresent());
    }

    @Test
    void keeps_a_copy_of_a_version_that_the_server_lost() throws Exception {
        SyncClient client = harness.client();
        LocalCacheMetadata v1 = share();
        LocalCacheMetadata v2 = save(v1, "two");
        assertFalse(v1.needsPrivateCopy(client), "the server still has it");
        assertFalse(v2.needsPrivateCopy(client));
        assertTrue(v2.withVersion(3, "abc").needsPrivateCopy(client), "newer than the server's");
        assertTrue(v2.withVersion(2, "abc").needsPrivateCopy(client), "another version 2");
        assertTrue(v1.withVersion(1, "ab".repeat(32)).needsPrivateCopy(client),
                "an older number, but saved before the server went back");
        assertFalse(v2.withVersion(3, "abc").withDiscardPending(true).needsPrivateCopy(client));
        assertTrue(v1.withOpened().needsPrivateCopy(client), "unsaved changes");
        assertTrue(claim(v2.withVersion(3, "abc"), "ben").isEmpty());
    }

    @Test
    void a_world_that_was_not_opened_is_given_back() throws Exception {
        LocalCacheMetadata meta = share();
        WorldClaim claim = claim(meta, "ann").orElseThrow();
        WorldClaim.giveBack(harness.client(), meta, claim.grant().lease());
        assertEquals("AVAILABLE", state(meta));
    }

    @Test
    void a_world_with_unsaved_changes_is_not_given_back() throws Exception {
        LocalCacheMetadata crashed = share().withOpened();
        WorldClaim claim = claim(crashed, "ann").orElseThrow();
        WorldClaim.giveBack(harness.client(), crashed, claim.grant().lease());
        assertEquals("LEASED", state(crashed));
    }
}
