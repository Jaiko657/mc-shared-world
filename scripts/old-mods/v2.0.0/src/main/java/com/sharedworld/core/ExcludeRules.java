package com.sharedworld.core;

import java.util.List;

/**
 * Spec §2.9 — include/exclude policy for files inside a Minecraft world folder.
 *
 * <p>Implemented as a static allow-everything-except list so the MVP doesn't
 * silently drop unknown content. Refine after testing what actually appears in
 * shared worlds.
 */
public final class ExcludeRules {

    private static final List<String> EXCLUDED_NAMES = List.of(
            "session.lock",
            "sharedworld.json",
            // Distant Horizons' cache of far-away terrain, one per dimension.
            // It grows past the server's limit for one file, and the mod
            // builds it again from the world.
            "DistantHorizons.sqlite",
            "DistantHorizons.sqlite-wal",
            "DistantHorizons.sqlite-shm",
            "DistantHorizons.sqlite-journal"
    );

    private static final List<String> EXCLUDED_PREFIXES = List.of(
            ".sharedworld-temp",
            // Client-side per-world chunk-hash cache (v1.1.4). Lives in
            // the world dir so it travels with the save, but is never
            // uploaded — it's derived from local .mca bytes and would
            // be regenerated on the next mod that doesn't have it.
            ".sharedworld-cache",
            "crash-reports/",
            "logs/"
    );

    private ExcludeRules() {}

    /**
     * @param relativePath path relative to the world root, using forward slashes
     */
    public static boolean isExcluded(String relativePath) {
        String normalized = relativePath.replace('\\', '/');
        int lastSlash = normalized.lastIndexOf('/');
        String fileName = lastSlash >= 0 ? normalized.substring(lastSlash + 1) : normalized;
        if (EXCLUDED_NAMES.contains(fileName)) return true;
        for (String prefix : EXCLUDED_PREFIXES) {
            if (normalized.startsWith(prefix) || normalized.contains("/" + prefix)) return true;
        }
        return false;
    }
}
