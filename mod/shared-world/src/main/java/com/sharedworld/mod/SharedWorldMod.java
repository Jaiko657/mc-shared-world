package com.sharedworld.mod;

import com.mojang.logging.LogUtils;
import org.slf4j.Logger;

import java.util.function.BiConsumer;

public final class SharedWorldMod {

    private SharedWorldMod() {}

    public static final String MODID = "sharedworld";
    public static final Logger LOGGER = LogUtils.getLogger();

    /**
     * Cross-cutting toast hook. Modules in {@code com.sharedworld.mod}
     * (including server-side lifecycle handlers) call {@link #toast} without
     * depending on Minecraft client classes. The client distribution wires
     * this to {@code SystemToast.add(...)} during construction; on a
     * dedicated server the default is a no-op.
     */
    public static volatile BiConsumer<String, String> toastFn = (t, m) -> {};

    public static void toast(String title, String message) {
        try { toastFn.accept(title, message); } catch (Throwable ignored) {}
    }

    /** Called once by the loader's entry class, on clients and servers. */
    public static void init() {
        Config.load();
        LOGGER.info("Shared World ready — sync server: {}", Config.SERVER_URL.get());
    }

    /** Check in the background that the sync server answers and accepts our
     *  token, and tell the player if not. Runs at startup and after the
     *  settings change. */
    public static void probeServer() {
        Thread t = new Thread(SharedWorldMod::runServerProbe, "sharedworld-health");
        t.setDaemon(true);
        t.start();
    }

    private static void runServerProbe() {
        String configError = Config.validateForOnline();
        if (configError != null) {
            toast("Shared World — setup needed", configError);
            return;
        }
        String url = Config.SERVER_URL.get();
        try {
            var health = Config.syncClient().health();
            // Server's /api/health reports whether it requires a bearer. If it
            // does and our token is blank, flag it now rather than at the
            // first share/play attempt — the symptom there is a confusing 401.
            if (Boolean.TRUE.equals(health.auth_required())
                    && Config.AUTH_TOKEN.get().isBlank()) {
                toast("Shared World — auth required",
                        "The server needs a token. Set auth_token in the Shared World settings.");
                return;
            }
            // Server may also report that auth_required AND our bearer didn't
            // match any user (user_id null on its side). Flag separately so
            // the user knows the token itself is the problem, not that the
            // field is empty.
            if (Boolean.TRUE.equals(health.auth_required()) && health.user_id() == null) {
                toast("Shared World — token rejected",
                        "The server doesn't accept your auth_token. Check it in the Shared World settings.");
                Identity.clear();
                return;
            }
            // Cache the server-resolved identity so the rest of the mod doesn't
            // have to ask again. In dev mode (auth_required=false) user_id
            // comes back null and Identity falls back to the OS username.
            Identity.set(health.user_id(), health.user_display());
            // No success toast: a green-when-healthy notification on every
            // game launch was the loudest source of routine startup noise.
            // The browser screen's status strip + the green dot on
            // EditWorldScreen's Share button already surface "server up"
            // when the user is somewhere that cares. Failures still toast.
            LOGGER.info("Sync server reachable at {} (auth_required={}, identity={})",
                    url, health.auth_required(), Identity.account());
        } catch (Exception e) {
            LOGGER.warn("Sync server unreachable at {}: {}", url, e.getMessage());
            toast("Shared World — server unreachable",
                    "No answer from " + url + ". It may be offline, or the address in the "
                            + "Shared World settings may be wrong.");
        }
    }
}
