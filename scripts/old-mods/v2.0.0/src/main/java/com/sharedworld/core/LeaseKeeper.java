package com.sharedworld.core;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Keeps a lease alive during an upload that happens outside a play session
 * (first share, recovery). Without it, any upload slower than the lease is
 * refused when it tries to commit.
 *
 * <p>A failed renewal is ignored and tried again on the next beat. If the
 * lease really is gone, the commit reports it.
 */
public final class LeaseKeeper implements AutoCloseable {

    private final ScheduledExecutorService scheduler;

    public LeaseKeeper(SyncClient client, LeaseGrant grant) {
        Lease lease = grant.lease();
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "sharedworld-lease-keeper");
            t.setDaemon(true);
            return t;
        });
        long every = Math.max(1, grant.agreedHeartbeatSeconds());
        scheduler.scheduleAtFixedRate(() -> {
            try {
                client.renewLease(lease.worldId(), lease.token());
            } catch (RuntimeException ignored) {
                // Next beat retries; an uncaught exception would end the schedule.
            }
        }, every, every, TimeUnit.SECONDS);
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
