package com.sharedworld.mod;

import com.sharedworld.core.Lease;
import com.sharedworld.core.LeaseGrant;
import com.sharedworld.core.LeaseHealth;
import com.sharedworld.core.LocalCacheMetadata;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.SyncException;
import com.sharedworld.core.WorldClaim;

import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Holds the currently-active lease for the integrated server's open world.
 *
 * <p>At most one {@link Active} exists at a time. {@link #setActive} starts a
 * daemon heartbeat thread that renews the lease at the configured interval;
 * {@link #clear} stops it. The heartbeat exists only to prevent stale locks
 * after crashes (spec §1.7) — it does not perform file sync.
 *
 * <p>A failed heartbeat is retried every {@link #RETRY_SECONDS} seconds, and
 * the session carries on as normal once one succeeds. {@link LeaseHealth}
 * decides when the lease is really gone. From then on {@code Save & Quit}
 * skips the upload, because the server would refuse it.
 *
 * <p>{@link #setOnLost} lets the client UI show a toast without this class
 * depending on Minecraft client classes, which would break dedicated servers.
 */
public final class LeaseManager {

    public record Active(SyncClient client, LocalCacheMetadata metadata, Lease lease,
                         int agreedHeartbeatSeconds) {}

    private static final int RETRY_SECONDS = 5;

    private static final AtomicReference<Active> CURRENT = new AtomicReference<>();
    /** Null when there is no lease. Guarded by this class's lock. */
    private static LeaseHealth health;
    private static boolean lostReported;
    private static volatile Runnable onLost = () -> {};
    private static ScheduledExecutorService scheduler;
    // Monotonic clock at the last successful checkpoint (or at setActive
    // if no checkpoint has fired yet). Drives CheckpointScheduler so the
    // first checkpoint fires {@code interval} seconds after the lease was
    // taken, not immediately on the first tick.
    private static volatile long lastCheckpointAtMillis = 0L;

    private LeaseManager() {}

    /**
     * Install a freshly acquired lease. The heartbeat cadence comes from the
     * server-agreed value in the acquire response, not from local config —
     * the server may have clamped what we asked for, and we must stay
     * inside the contract or the lease will expire on us.
     *
     * @param askedAtNanos {@link System#nanoTime} from just before the lease
     *                     was requested
     */
    public static synchronized void setActive(SyncClient client, LocalCacheMetadata metadata,
                                              LeaseGrant grant, long askedAtNanos) {
        stopHeartbeat();
        health = new LeaseHealth(grant.agreedLeaseSeconds(), askedAtNanos);
        lostReported = false;
        CURRENT.set(new Active(client, metadata, grant.lease(), grant.agreedHeartbeatSeconds()));
        lastCheckpointAtMillis = System.currentTimeMillis();
        startHeartbeat(grant.agreedHeartbeatSeconds());
    }

    /**
     * Record, in the world's folder too, that the world is being opened. From
     * now on the folder may hold changes that the server doesn't have.
     */
    public static synchronized void markOpened(Path worldDir) {
        Active active = CURRENT.get();
        LocalCacheMetadata opened = active.metadata().withOpened();
        opened.write(worldDir);
        CURRENT.set(new Active(active.client(), opened, active.lease(),
                active.agreedHeartbeatSeconds()));
    }

    /** Monotonic clock of the last successful checkpoint (or lease acquire). */
    public static long lastCheckpointAtMillis() {
        return lastCheckpointAtMillis;
    }

    /** Restart the checkpoint clock, after a checkpoint or a failed attempt.
     *  Does NOT modify the active metadata: checkpoints don't
     *  bump the published version, so {@code base_version} for the next
     *  checkpoint or commit stays at the last committed value. */
    public static void recordCheckpoint() {
        lastCheckpointAtMillis = System.currentTimeMillis();
    }

    public static Active current() {
        return CURRENT.get();
    }

    public static boolean hasActive() {
        return CURRENT.get() != null;
    }

    /** How the current lease is doing. Healthy when there is none. */
    public static synchronized LeaseHealth.State state() {
        return health == null ? LeaseHealth.State.HEALTHY : health.state(System.nanoTime());
    }

    /** True once the lease is gone and this session can no longer upload. */
    public static boolean isLost() {
        return state() == LeaseHealth.State.LOST;
    }

    public static synchronized void clear() {
        CURRENT.set(null);
        health = null;
        lastCheckpointAtMillis = 0L;
        stopHeartbeat();
    }

    /**
     * Hand back the lease of a world that was claimed but never opened. The
     * player can still back out after the claim, for example when Minecraft
     * asks whether to join a world it has just upgraded. Keeping the lease
     * would lock everyone else out until the game closes.
     */
    public static synchronized void releaseUnused() {
        Active active = CURRENT.get();
        if (active == null) return;
        clear();
        Thread t = new Thread(() -> {
            WorldClaim.giveBack(active.client(), active.metadata(), active.lease());
        }, "sharedworld-release-lease");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Register a callback fired once per session when the lease is lost. It
     * runs on the heartbeat thread — the client side dispatches to the
     * Minecraft main thread itself. Optional: dedicated servers leave it unset.
     */
    public static void setOnLost(Runnable callback) {
        onLost = callback == null ? () -> {} : callback;
    }

    private static void startHeartbeat(int interval) {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "sharedworld-heartbeat");
            t.setDaemon(true);
            return t;
        });
        scheduleNext(scheduler, interval);
    }

    private static void scheduleNext(ScheduledExecutorService on, int seconds) {
        try {
            on.schedule(() -> {
                int next = RETRY_SECONDS;
                try {
                    next = heartbeat();
                } finally {
                    scheduleNext(on, next);
                }
            }, seconds, TimeUnit.SECONDS);
        } catch (RejectedExecutionException stopped) {
            // The lease was cleared while this heartbeat ran.
        }
    }

    private static synchronized void stopHeartbeat() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    /** Renew once. Returns how many seconds to wait before the next one. */
    private static int heartbeat() {
        Active active = CURRENT.get();
        if (active == null) return RETRY_SECONDS;
        long sentAt = System.nanoTime();
        int status = 0;
        Throwable failure;
        try {
            long newExpiry = active.client().renewLease(
                    active.metadata().world_id(), active.lease().token());
            renewed(active, newExpiry, sentAt);
            return active.agreedHeartbeatSeconds();
        } catch (SyncException e) {
            status = e.statusCode();
            failure = e;
        } catch (Throwable t) {
            failure = t;
        }
        failed(active, status, failure);
        return Math.min(RETRY_SECONDS, active.agreedHeartbeatSeconds());
    }

    private static synchronized void renewed(Active active, long newExpiry, long sentAt) {
        Active renewed = new Active(
                active.client(),
                active.metadata(),
                new Lease(active.lease().worldId(), active.lease().token(), newExpiry),
                active.agreedHeartbeatSeconds());
        // Does nothing if the lease was cleared or replaced in the meantime.
        if (!CURRENT.compareAndSet(active, renewed)) return;
        if (health.state(System.nanoTime()) != LeaseHealth.State.HEALTHY) {
            SharedWorldMod.LOGGER.info("Lease heartbeat is working again");
        }
        health.renewed(sentAt);
        lostReported = false;
    }

    private static synchronized void failed(Active active, int status, Throwable cause) {
        // Cleared or replaced while the request was in flight, for example
        // by the commit at the end of Save & Quit.
        if (CURRENT.get() != active) return;
        boolean first = health.state(System.nanoTime()) == LeaseHealth.State.HEALTHY;
        health.failed(status);
        if (first) SharedWorldMod.LOGGER.warn("Lease heartbeat failed, retrying", cause);
        if (isLost() && !lostReported) {
            lostReported = true;
            SharedWorldMod.LOGGER.warn("Lease lost: {}", cause.getMessage());
            try { onLost.run(); } catch (Throwable ignore) {}
        }
    }
}
