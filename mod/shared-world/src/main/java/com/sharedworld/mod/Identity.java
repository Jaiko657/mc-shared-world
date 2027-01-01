package com.sharedworld.mod;

import java.util.concurrent.atomic.AtomicReference;

/**
 * The current client's identity for Shared World purposes. Single source of
 * truth so callers don't have to know whether the server is in per-user
 * auth mode or dev mode.
 *
 * <ul>
 *   <li><b>Auth mode</b> — server resolved our bearer to a user, returned
 *       it in {@code /api/health}; {@link #set} stores it at startup and
 *       {@link #account()} returns the server's authoritative id.</li>
 *   <li><b>Dev mode</b> — server didn't return a user (no auth, or our
 *       token didn't match); we fall back to the OS username. The server
 *       trusts whatever we send as {@code account} on the unauthenticated
 *       path, so this is good enough for localhost testing.</li>
 * </ul>
 *
 * <p>The cached identity is only refreshed on startup. Changing
 * {@code auth_token} mid-session requires a Minecraft restart to take
 * effect — acceptable for an MVP and matches how the rest of the config
 * is treated.
 */
public final class Identity {

    private record Resolved(String account, String display) {}

    private static final AtomicReference<Resolved> CURRENT = new AtomicReference<>();

    /** Dev-mode fallback. Used only when {@link #set} hasn't been called
     *  (no authenticated identity from the server). OS-derived so two
     *  clients sharing a JVM still report the same thing — which is
     *  fine because dev mode is localhost-only and dev-mode identity
     *  is purely cosmetic on the server. */
    private static final String DEV_FALLBACK =
            System.getProperty("user.name", "player");

    private Identity() {}

    /**
     * Install the bearer-resolved identity from a successful authenticated
     * health probe. Pass nulls (or call {@link #clear}) when the probe
     * came back with no user — e.g. dev-mode server.
     */
    public static void set(String account, String display) {
        if (account == null) {
            CURRENT.set(null);
            return;
        }
        CURRENT.set(new Resolved(account, display == null ? account : display));
    }

    public static void clear() {
        CURRENT.set(null);
    }

    /** True when {@link #set} has been called with a non-null account. */
    public static boolean isAuthenticated() {
        return CURRENT.get() != null;
    }

    /** Caller's account id — the server's authoritative identity in auth
     *  mode, or the OS username in dev mode. */
    public static String account() {
        Resolved r = CURRENT.get();
        return r != null ? r.account() : DEV_FALLBACK;
    }

    /** Caller's human-readable name. Same fallback rule as {@link #account}. */
    public static String display() {
        Resolved r = CURRENT.get();
        return r != null ? r.display() : DEV_FALLBACK;
    }
}
