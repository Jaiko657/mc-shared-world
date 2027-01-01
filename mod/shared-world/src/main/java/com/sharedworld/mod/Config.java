package com.sharedworld.mod;

import com.sharedworld.core.SettingsFile;
import com.sharedworld.core.SyncClient;
import com.sharedworld.mod.platform.Platform;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The mod's settings, stored in {@code config/sharedworld-common.toml}.
 *
 * <p>Each value's label on the settings screen is the translation
 * {@code sharedworld.config.<key>} in {@code assets/sharedworld/lang/en_us.json}.
 */
public final class Config {

    private static final String FILE = "sharedworld-common.toml";
    private static final List<Value<?>> VALUES = new ArrayList<>();

    /** One setting. {@code min} and {@code max} only apply to numbers. */
    public static final class Value<T> {
        public final String key;
        private final String comment;
        private final T defaultValue;
        public final int min;
        public final int max;
        private volatile T value;

        private Value(String key, T defaultValue, int min, int max, String comment) {
            this.key = key;
            this.comment = comment;
            this.defaultValue = defaultValue;
            this.min = min;
            this.max = max;
            this.value = defaultValue;
            VALUES.add(this);
        }

        public T get() { return value; }

        /** Change the value for this session. Call {@link #save} to keep it. */
        public void set(T newValue) { value = newValue; }

        /** Take a value from the file, or the default if it doesn't fit. */
        @SuppressWarnings("unchecked")
        private void load(Object raw) {
            Object parsed = raw;
            if (defaultValue instanceof Integer && raw instanceof Long number) {
                parsed = number >= min && number <= max ? number.intValue() : null;
            }
            if (parsed != null && parsed.getClass() == defaultValue.getClass()) {
                value = (T) parsed;
                return;
            }
            value = defaultValue;
            if (raw != null) {
                SharedWorldMod.LOGGER.warn("Setting {} in {} is not valid, using {}",
                        key, FILE, defaultValue);
            }
        }
    }

    public static final Value<String> SERVER_URL = text("server_url", "http://127.0.0.1:5000",
            "Base URL of the Shared World sync server (e.g. http://127.0.0.1:5000). "
                    + "Prefer 127.0.0.1 over localhost: on Windows, Java often resolves "
                    + "localhost to IPv6, but the development server only listens on IPv4.");

    public static final Value<String> AUTH_TOKEN = text("auth_token", "",
            "Bearer token authenticating this client to the sync server. "
                    + "Leave empty for unauthenticated dev mode (only safe on localhost / LAN).");

    public static final Value<Integer> HEARTBEAT_INTERVAL_SECONDS =
            number("heartbeat_interval_seconds", 45, 10, 600,
                    "How often the client renews its lease while playing, in seconds. "
                            + "Sent to the server at lease acquire time as part of the lease contract.");

    public static final Value<Integer> LEASE_SECONDS = number("lease_seconds", 180, 10, 3600,
            "How long the server should hold our lease without a heartbeat, in seconds. "
                    + "Must be >= heartbeat_interval_seconds. Server clamps to at most 10x the "
                    + "heartbeat interval; the agreed value comes back in the acquire response.");

    public static final Value<Integer> CHECKPOINT_INTERVAL_SECONDS =
            number("checkpoint_interval_seconds", 300, 0, 3600,
                    "How often to auto-checkpoint the world to the sync server while playing, "
                            + "in seconds. Set to 0 to disable (Save & Quit will still upload). A "
                            + "checkpoint saves the world to disk and uploads only the changed "
                            + "objects. With 300, a network or power loss costs at most about 5 "
                            + "minutes of progress.");

    public static final Value<Boolean> SHOW_DEBUG_OVERLAY =
            new Value<>("show_debug_overlay", false, 0, 0,
                    "Show the top-left debug overlay (player UUID, lease health, upload/download "
                            + "progress). The bottom-right checkpoint indicator is independent and "
                            + "always on.");

    public static final Value<Integer> STATE_POLL_INTERVAL_SECONDS =
            number("state_poll_interval_seconds", 2, 1, 3600,
                    "How often the world-list state badge re-queries the sync server for each "
                            + "shared world, in seconds. Lower = more responsive, more traffic.");

    public static final Value<Integer> PARALLEL_TRANSFERS =
            number("parallel_transfers", 0, 0, SyncClient.MAX_PARALLEL_REQUESTS,
                    "How many uploads or downloads to run at once. 0 = use what the server "
                            + "recommends for its hardware, which suits almost everyone. 1 leaves "
                            + "the most bandwidth for other things on your connection; higher "
                            + "mostly helps downloads from a server that is far away.");

    private static Value<String> text(String key, String defaultValue, String comment) {
        return new Value<>(key, defaultValue, 0, 0, comment);
    }

    private static Value<Integer> number(String key, int defaultValue, int min, int max,
                                         String comment) {
        return new Value<>(key, defaultValue, min, max, comment);
    }

    private static volatile SyncClient cached;
    private static volatile String cachedUrl = "";
    private static volatile String cachedBearer = "";

    private Config() {}

    /** Every setting, in the order the file and the settings screen show them. */
    public static List<Value<?>> values() {
        return List.copyOf(VALUES);
    }

    /** Read the settings file, creating it with the defaults on first launch. */
    static void load() {
        Path file = Platform.configDir().resolve(FILE);
        try {
            if (Files.exists(file)) {
                Map<String, Object> raw = SettingsFile.read(file);
                for (Value<?> value : VALUES) value.load(raw.get(value.key));
            } else {
                save();
            }
        } catch (IOException e) {
            SharedWorldMod.LOGGER.error("Could not read {}, using the default settings", file, e);
        }
    }

    public static void save() throws IOException {
        StringBuilder out = new StringBuilder();
        for (Value<?> value : VALUES) {
            out.append("# ").append(value.comment).append('\n');
            if (value.defaultValue instanceof Integer) {
                out.append("# Range: ").append(value.min).append(" to ").append(value.max)
                        .append('\n');
            }
            out.append(value.key).append(" = ").append(SettingsFile.format(value.get()))
                    .append("\n\n");
        }
        // Replace the file in one step, so a crash can't lose the token.
        Path file = Platform.configDir().resolve(FILE);
        Path temporary = file.resolveSibling(FILE + ".tmp");
        Files.createDirectories(file.getParent());
        Files.writeString(temporary, out.toString().stripTrailing() + "\n");
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * Check that the mod config is filled in well enough to talk to a
     * sync server. Returns {@code null} on OK, or a short human-readable
     * reason on failure. The reason is intended for direct display in a
     * toast — call sites must gate "Mark as Shared World" / browse on
     * this returning null so users don't get an obscure HTTP error from
     * the default placeholder values.
     */
    public static String validateForOnline() {
        String url = SERVER_URL.get();
        if (url == null || url.isBlank()) {
            return "Set the sync server URL in the Shared World settings first.";
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return "Sync server URL must start with http:// or https:// — got: " + url;
        }
        return null;
    }

    public static synchronized SyncClient syncClient() {
        String url = SERVER_URL.get();
        String bearer = AUTH_TOKEN.get();
        if (cached == null || !url.equals(cachedUrl) || !bearer.equals(cachedBearer)) {
            cached = new SyncClient(url, bearer);
            cachedUrl = url;
            cachedBearer = bearer;
        }
        cached.setParallelRequests(PARALLEL_TRANSFERS.get());
        return cached;
    }
}
