package com.sharedworld.mod;

import com.sharedworld.core.Hashing;
import com.sharedworld.mod.platform.Platform;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Snapshot of the currently-loaded mod IDs. Used to detect mod-set drift
 * between the world's recorded mod set (sent by the lease-holder at commit
 * or checkpoint time) and the playing client's mod set.
 *
 * <p>The hash is {@code sha256(joined)} where {@code joined} is the sorted
 * mod IDs separated by {@code \n}. Stable across runs as long as the same
 * mod IDs are loaded — version bumps of the same mod don't trip the alarm
 * (deliberately: every mod update would otherwise look like drift).
 */
public record ModSet(List<String> ids, String hash) {

    private static volatile ModSet CACHED;

    /** Sorted list of loaded mod IDs + their content-addressed hash. Cached
     *  for the lifetime of the JVM; mods don't change without a restart. */
    public static ModSet current() {
        ModSet c = CACHED;
        if (c != null) return c;
        List<String> ids = new ArrayList<>();
        try {
            ids.addAll(Platform.modIds());
        } catch (Throwable ignored) {
            // Forge and NeoForge list the mods only once they are loaded. Callers
            // ask only during gameplay / share, well after that.
        }
        Collections.sort(ids);
        List<String> sorted = List.copyOf(ids);
        var d = Hashing.sha256();
        d.update(String.join("\n", sorted).getBytes(StandardCharsets.UTF_8));
        c = new ModSet(sorted, Hashing.hex(d.digest()));
        CACHED = c;
        return c;
    }

    /** The ids without the mod loader's own parts. Friends may use different
     *  loaders for the same world, and those parts add nothing to a world. */
    public static Set<String> withoutLoader(Collection<String> ids) {
        return ids.stream()
                .filter(id -> !LOADER_PARTS.contains(id) && !id.startsWith("fabric-"))
                .collect(Collectors.toSet());
    }

    private static final Set<String> LOADER_PARTS =
            Set.of("forge", "neoforge", "fabricloader", "java", "mixinextras");
}
