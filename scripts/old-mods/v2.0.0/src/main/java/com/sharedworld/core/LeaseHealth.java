package com.sharedworld.core;

/**
 * Decides whether a play session still holds its lease, from how its
 * check-ins with the server have gone.
 *
 * <p>A check-in that gets no answer proves nothing: the server keeps the lease
 * until it runs out, so the session is only {@link State#RETRYING} until then.
 * It is {@link State#LOST} once the server says so, or once the lease has run
 * out without a successful check-in.
 *
 * <p>Times are {@link System#nanoTime} values, so changing the computer's
 * clock has no effect. Not thread-safe; callers synchronise.
 */
public final class LeaseHealth {

    public enum State { HEALTHY, RETRYING, LOST }

    private final long leaseNanos;
    private long validUntil;
    private boolean failing;
    private boolean refused;

    public LeaseHealth(int leaseSeconds, long nowNanos) {
        this.leaseNanos = leaseSeconds * 1_000_000_000L;
        this.validUntil = nowNanos + leaseNanos;
    }

    /** The server extended the lease in answer to a request sent at
     *  {@code sentAtNanos}. Measuring from when it was sent means we never
     *  think the lease lasts longer than the server does. */
    public void renewed(long sentAtNanos) {
        validUntil = sentAtNanos + leaseNanos;
        failing = false;
        refused = false;
    }

    /** A check-in failed with this HTTP status, or 0 if there was no answer. */
    public void failed(int statusCode) {
        failing = true;
        if (isRefusal(statusCode)) refused = true;
    }

    public State state(long nowNanos) {
        if (refused || nowNanos - validUntil >= 0) return State.LOST;
        return failing ? State.RETRYING : State.HEALTHY;
    }

    /** 409: the lease ended or someone else has it. 404: the world is gone.
     *  Anything else (no answer, a proxy error, a busy server) may pass. */
    private static boolean isRefusal(int statusCode) {
        return statusCode == 409 || statusCode == 404;
    }
}
