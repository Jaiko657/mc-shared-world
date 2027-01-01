package com.sharedworld.core;

import com.sharedworld.core.LeaseHealth.State;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LeaseHealthTest {

    private static final long SECOND = 1_000_000_000L;
    /** nanoTime can be negative, and can wrap during a session. */
    private static final long START = Long.MAX_VALUE - 100 * SECOND;

    private final LeaseHealth health = new LeaseHealth(180, START);

    private State after(long seconds) {
        return health.state(START + seconds * SECOND);
    }

    @Test
    void one_missed_check_in_is_forgotten_when_the_next_works() {
        health.failed(0);
        assertEquals(State.RETRYING, after(45));
        assertEquals(State.RETRYING, after(100), "the server still holds the lease");
        health.renewed(START + 100 * SECOND);
        assertEquals(State.HEALTHY, after(101));
        assertEquals(State.HEALTHY, after(279));
    }

    @Test
    void lost_once_the_lease_runs_out() {
        health.failed(0);
        assertEquals(State.RETRYING, after(179));
        assertEquals(State.LOST, after(180));
    }

    @Test
    void lost_at_once_when_the_server_refuses() {
        health.failed(409);
        assertEquals(State.LOST, after(45));
        health.failed(0);
        assertEquals(State.LOST, after(50), "no answer doesn't undo a refusal");
    }

    @Test
    void a_busy_server_or_proxy_error_is_not_a_refusal() {
        for (int status : new int[]{0, 429, 500, 502, 503}) health.failed(status);
        assertEquals(State.RETRYING, after(45));
    }
}
