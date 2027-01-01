package com.sharedworld.mod.client;

import com.sharedworld.core.LocalCacheMetadata;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.SyncException;
import com.sharedworld.core.protocol.Protocol;
import com.sharedworld.mod.ExternalMetadata;
import com.sharedworld.mod.Identity;
import com.sharedworld.mod.LeaseManager;
import com.sharedworld.mod.SharedWorldMod;

import java.io.IOException;
import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * Throwing away local changes to a shared world.
 *
 * <p>That takes two steps that can each fail: telling the server, and
 * downloading its version over the folder. If only the first one happened, the
 * folder would still hold the discarded changes while its version number said
 * it was in sync, and the next save would publish them. So the folder is
 * {@linkplain #mark marked} before either step, and the mark only goes away
 * when the download finishes. {@link WorldStateCache} picks up marked folders
 * and finishes the job.
 */
final class PendingDiscard {

    private PendingDiscard() {}

    /** Record that this folder's changes are to be replaced. */
    static LocalCacheMetadata mark(LocalCacheMetadata meta, Path saveDir) {
        LocalCacheMetadata marked = meta.withDiscardPending(true);
        marked.write(saveDir);
        return marked;
    }

    /** Free the world on the server after quitting a session whose changes
     *  were discarded. Best effort. */
    static void releaseAfterSession(LeaseManager.Active active) {
        String worldId = active.metadata().world_id();
        try {
            try {
                active.client().releaseLease(worldId, active.lease().token());
            } catch (SyncException e) {
                if (e.statusCode() != 409) throw e;
                // The lease already ran out, so the world is waiting for recovery.
                active.client().recoveryDiscard(worldId, Identity.account());
            }
            SharedWorldMod.LOGGER.info("Released {} after discarding changes", worldId);
        } catch (RuntimeException e) {
            SharedWorldMod.LOGGER.warn("Could not release {} after discarding changes: {}",
                    worldId, e.getMessage());
        }
    }

    /** Tell the server the changes are gone, if it is still holding the world
     *  for them. */
    static void tellServer(SyncClient client, Protocol.WorldStatus status) {
        if ("DIRTY".equals(status.state())
                && Identity.account().equals(status.recovery_owner_account())) {
            client.recoveryDiscard(status.world_id(), Identity.account());
        }
    }

    /** Replace a marked folder with the server's version, which also removes
     *  the mark. */
    static void download(LocalCacheMetadata meta, Path saveDir, Protocol.WorldStatus status,
                         Consumer<String> progress) throws IOException {
        if (status.current_version() <= 0) {
            // Nothing was ever published, so there is nothing to go back to.
            // The folder becomes an ordinary world that was never shared.
            LocalCacheMetadata.delete(saveDir);
            ExternalMetadata.delete(meta.world_id());
            return;
        }
        LocalUpdater.applyVersion(saveDir, meta.withDiscardPending(true), status.current_version(),
                status.current_manifest_hash(), progress);
    }
}
