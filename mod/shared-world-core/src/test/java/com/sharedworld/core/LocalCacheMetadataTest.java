package com.sharedworld.core;

import com.sharedworld.core.protocol.Protocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class LocalCacheMetadataTest {

    @Test
    void write_then_read_roundtrips_fields(@TempDir Path saveDir) throws IOException {
        LocalCacheMetadata meta = new LocalCacheMetadata(
                "world-abc", "https://srv", "Cool World", 7L, "deadbeef", true);
        meta.write(saveDir);

        LocalCacheMetadata back = LocalCacheMetadata.read(saveDir);
        assertNotNull(back);
        assertEquals("world-abc", back.world_id());
        assertEquals(7L, back.local_version());
        assertTrue(back.managed());
    }

    /** v1.1.5 rollback primitive: a failed initial share must remove the
     *  marker so the world reverts to unshared state. */
    @Test
    void delete_removes_marker_and_is_idempotent(@TempDir Path saveDir) throws IOException {
        LocalCacheMetadata meta = new LocalCacheMetadata(
                "world-xyz", "https://srv", "X", 0L, "", true);
        meta.write(saveDir);
        assertTrue(Files.exists(saveDir.resolve(LocalCacheMetadata.FILENAME)));

        LocalCacheMetadata.delete(saveDir);
        assertNull(LocalCacheMetadata.read(saveDir),
                "after delete, read() must return null (no marker)");

        // Second delete is a no-op — must not throw.
        LocalCacheMetadata.delete(saveDir);
    }

    @Test
    void discarded_changes_need_a_download_even_at_the_current_version(@TempDir Path saveDir)
            throws IOException {
        LocalCacheMetadata synced = new LocalCacheMetadata(
                "w", "https://srv", "W", 7L, "deadbeef", true);
        assertFalse(synced.needsDownload(server(7, "deadbeef")));
        assertTrue(synced.needsDownload(server(8, "deadbeef")));

        synced.withDiscardPending(true).write(saveDir);
        LocalCacheMetadata marked = LocalCacheMetadata.read(saveDir);
        assertTrue(marked.needsDownload(server(7, "deadbeef")), "the folder still holds the discarded changes");
        assertFalse(marked.withVersion(7L, "deadbeef").needsDownload(server(7, "deadbeef")),
                "a finished download completes the discard");
    }

    @Test
    void reads_a_marker_written_before_discards_were_recorded(@TempDir Path saveDir)
            throws IOException {
        Files.writeString(saveDir.resolve(LocalCacheMetadata.FILENAME),
                "{\"world_id\":\"w\",\"local_version\":3,\"managed\":true}");
        LocalCacheMetadata meta = LocalCacheMetadata.read(saveDir);
        assertTrue(meta.managed());
        assertFalse(meta.needsDownload(server(3, "deadbeef")));
    }

    private static Protocol.WorldStatus server(long version, String manifestHash) {
        return new Protocol.WorldStatus("w", "W", version, manifestHash, "AVAILABLE",
                null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null);
    }

    @Test
    void a_restored_backup_makes_the_folder_need_a_download() {
        LocalCacheMetadata v7 = new LocalCacheMetadata("w", "https://srv", "W", 7L, "deadbeef", true);
        assertTrue(v7.needsDownload(server(5, "cafe")), "the server went back");
        assertTrue(v7.needsDownload(server(7, "cafe")), "and somebody saved since");
        assertFalse(v7.needsDownload(server(0, "")), "there is nothing to download");
    }

    @Test
    void knows_whether_the_folder_may_hold_unsaved_changes(@TempDir Path saveDir)
            throws IOException {
        LocalCacheMetadata synced = new LocalCacheMetadata(
                "w", "https://srv", "W", 6L, "cafe", true).withVersion(7L, "deadbeef");
        assertTrue(synced.nothingToSave());
        assertFalse(synced.mayHaveUnsavedChanges());

        synced.withOpened().write(saveDir);
        LocalCacheMetadata opened = LocalCacheMetadata.read(saveDir);
        assertFalse(opened.nothingToSave());
        assertTrue(opened.mayHaveUnsavedChanges());
        assertFalse(opened.withDiscardPending(true).mayHaveUnsavedChanges(),
                "the player already gave them up");
        assertTrue(opened.withVersion(8L, "beef").nothingToSave());
    }

    @Test
    void does_not_guess_about_a_marker_from_an_older_mod(@TempDir Path saveDir)
            throws IOException {
        Files.writeString(saveDir.resolve(LocalCacheMetadata.FILENAME),
                "{\"world_id\":\"w\",\"local_version\":3,\"managed\":true}");
        LocalCacheMetadata meta = LocalCacheMetadata.read(saveDir);
        assertFalse(meta.nothingToSave());
        assertFalse(meta.mayHaveUnsavedChanges());
    }
}
