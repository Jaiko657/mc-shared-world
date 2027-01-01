package com.sharedworld.core.integration;

import com.sharedworld.core.LocalCacheMetadata;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.SyncException;
import com.sharedworld.core.WorldClaim;
import com.sharedworld.core.WorldSync;
import com.sharedworld.core.protocol.Protocol;
import com.sharedworld.core.protocol.Protocol.Game;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A friend whose game would damage the world. The server's own tests cover
 *  the rules; this is about the client speaking the same language. */
class WorldNeedsIT extends AbstractIntegrationTest {

    private static final Game WITH_CREATE = new Game(List.of("create"), 3955, "1.21.1");
    private static final Game WITHOUT = new Game(List.of("sophisticatedbackpacks"), 3955, "1.21.1");

    private SyncClient player(String name) throws Exception {
        String[] lines = harness.runCommand("create-user", name).strip().split("\n");
        return new SyncClient(harness.baseUrl(), lines[lines.length - 1].strip());
    }

    private static Optional<WorldClaim> claim(SyncClient client, LocalCacheMetadata meta, Game game,
                                              boolean resumes) throws Exception {
        return WorldClaim.claim(client, meta, "", "", 45, 180, game, resumes, null, m -> {});
    }

    @Test
    void a_friend_without_the_mod_can_upload_but_not_play() throws Exception {
        SyncClient owner = player("owner");
        SyncClient friend = player("friend");
        String id = owner.createWorld("World").world_id();
        Path dir = tmp("world");
        Files.writeString(dir.resolve("level.dat"), "one");
        String lease = owner.acquireLeaseWithContract(id, "", "", 0, 45, 180, WITH_CREATE, null)
                .lease().token();
        var saved = WorldSync.commit(owner, id, lease, 0,
                WorldSync.uploadFromDir(owner, dir, m -> {}).hash(), List.of(), m -> {});
        friend.redeemInvite(owner.createInvite(id).code());
        var meta = new LocalCacheMetadata(id, "", "World", 0, "", true)
                .withVersion(saved.new_version(), saved.manifest_hash());

        var status = friend.getWorldStatus(id);
        assertEquals(false, status.can_change_needs());
        assertEquals(List.of("create"), WITHOUT.missingFrom(status.needs()));
        assertEquals(List.of(), WITH_CREATE.missingFrom(status.needs()));
        assertEquals(true, owner.getWorldStatus(id).can_change_needs());

        var refused = assertThrows(SyncException.class, () -> claim(friend, meta, WITHOUT, false));
        assertEquals(412, refused.statusCode());
        assertTrue(refused.getMessage().contains("create"), refused.getMessage());
        assertEquals("AVAILABLE", friend.getWorldStatus(id).state());

        assertTrue(claim(friend, meta, WITH_CREATE, false).isPresent());
        // The game crashed, and the mod is gone when they come back.
        assertTrue(claim(friend, meta.withOpened(), WITHOUT, true).isPresent());
    }

    @Test
    void the_owner_decides_when_everyone_needs_a_newer_mod() throws Exception {
        SyncClient owner = player("owner");
        SyncClient friend = player("friend");
        String id = owner.createWorld("World").world_id();
        friend.redeemInvite(owner.createInvite(id).code());
        Path dir = tmp("world");
        Files.writeString(dir.resolve("level.dat"), "one");
        String manifest = WorldSync.uploadFromDir(owner, dir, m -> {}).hash();
        for (int version = 0; version < 2; version++) {
            Integer update = owner.getWorldStatus(id).api_update();
            assertEquals(Protocol.API, update, "offered until it is accepted");
            String lease = owner.acquireLeaseWithContract(id, "", "", version, 45, 180, WITH_CREATE,
                    version == 0 ? null : update).lease().token();
            WorldSync.commit(owner, id, lease, version, manifest, List.of(), m -> {});
            assertEquals(version + 1, owner.getWorldStatus(id).api());
        }
        assertNull(owner.getWorldStatus(id).api_update());
        assertFalse(friend.getWorldStatus(id).needsNewerMod());
        assertFalse(friend.listWorlds().worlds().get(0).needsNewerMod());
    }
}
