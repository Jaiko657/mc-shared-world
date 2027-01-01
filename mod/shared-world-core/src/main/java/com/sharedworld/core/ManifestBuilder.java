package com.sharedworld.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Walks a world directory into a {@link Manifest}.
 *
 * <p>Skips files matched by {@link ExcludeRules} (session.lock, marker file,
 * logs, etc.) and any path rejected by {@link ManifestPaths#validate}.
 *
 * <p>A file of chunks (see {@link RegionFile#isRegionPath}) is decomposed via {@link RegionFile#read} into per-chunk objects.
 * That keeps a single-block edit from re-uploading a whole 5 MiB region — only
 * the changed chunks are missing on the server next commit. Only
 * hashes are kept, one chunk in memory at a time; {@link WorldSync} reads the
 * chunks it has to upload again.
 *
 * <p>If chunk parsing fails for a region file (corrupt header, externalized
 * {@code .mcc} chunk, etc.) the region is silently downgraded to a plain file
 * entry — the world still uploads correctly, it just doesn't benefit from
 * chunk-level dedup on that one file.
 */
public final class ManifestBuilder {

    private ManifestBuilder() {}

    public static Manifest manifestFor(Path worldRoot) throws IOException {
        // Thread-safe accumulators — the per-chunk normalize+hash work
        // is CPU-bound and trivially parallelisable.
        Map<String, ObjectRef> fileEntries = new ConcurrentHashMap<>();
        List<Manifest.RegionEntry> regions = java.util.Collections.synchronizedList(new ArrayList<>());

        // v1.1.4 chunk hash cache. Read on entry, write on exit. Keyed
        // by (region_path, slot_x, slot_z, slot_timestamp); if the
        // cache says we've seen this slot before with the same
        // timestamp, the normalised bytes can't have changed (MC
        // re-stamps timestamps on every save of a given chunk), so the
        // cached hash is still valid — skip the expensive
        // normalize+sha256.
        ChunkHashCache cache = ChunkHashCache.load(worldRoot);
        // Track which entries we touched this build so we can prune
        // stale entries (chunks that no longer exist) from the saved
        // file — otherwise the cache grows forever.
        ConcurrentHashMap<ChunkHashCache.Key, ChunkHashCache.Entry> nextCache = new ConcurrentHashMap<>();

        try (Stream<Path> walk = Files.walk(worldRoot)) {
            walk.filter(Files::isRegularFile).parallel().forEach(file -> {
                String rel = worldRoot.relativize(file).toString().replace('\\', '/');
                if (ExcludeRules.isExcluded(rel)) return;
                if (ManifestPaths.validate(rel) != null) return;
                try {
                    if (RegionFile.isRegionPath(rel) && Files.size(file) >= 8192) {
                        try (var region = new RegionFile.Reader(file)) {
                            long fileSize = Files.size(file);
                            // Mobs move all the time, so two saves within the
                            // same second can differ, and the cache can't tell
                            // them apart. These chunks are small anyway.
                            boolean useCache = rel.startsWith("region/") || rel.contains("/region/");
                            final String regionRel = rel;
                            var chunkRefs = region.slots().parallelStream().map(slot -> {
                                ChunkHashCache.Key key = new ChunkHashCache.Key(
                                        regionRel, slot.x(), slot.z(), slot.timestamp());
                                ChunkHashCache.Entry cached = useCache ? cache.lookup(key) : null;
                                String h;
                                int normalizedSize;
                                if (cached != null) {
                                    h = cached.hash();
                                    normalizedSize = cached.size();
                                } else {
                                    byte[] normalized = ChunkNormalizer.normalize(readChunk(region, slot));
                                    h = Hashing.hex(Hashing.sha256().digest(normalized));
                                    normalizedSize = normalized.length;
                                }
                                if (useCache) nextCache.put(key, new ChunkHashCache.Entry(h, normalizedSize));
                                // Always emit timestamp=0 in the manifest.
                                // The .mca slot timestamp is informational
                                // and bumps on every save even for unchanged
                                // chunks; zeroing it in the manifest keeps
                                // the manifest hash stable across idle saves.
                                return new Manifest.ChunkRef(
                                        slot.x(), slot.z(), h, normalizedSize, 0);
                            }).sorted(Comparator.<Manifest.ChunkRef>comparingInt(
                                    c -> c.z() * 32 + c.x()))
                              .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
                            regions.add(new Manifest.RegionEntry(rel, fileSize, chunkRefs));
                            return;
                        } catch (IOException | UncheckedIOException chunkErr) {
                            // Fall through to whole-file upload so a corrupt
                            // or externalized region doesn't fail the commit.
                        }
                    }
                    long size = Files.size(file);
                    String sha = Hashing.sha256Hex(file);
                    fileEntries.put(rel, new ObjectRef(sha, size));
                } catch (IOException e) {
                    throw new RuntimeException("failed to process " + rel, e);
                }
            });
        }
        regions.sort(Comparator.comparing(Manifest.RegionEntry::path));
        // Replace the cache file with a fresh snapshot built from the
        // chunks we just saw — implicitly prunes entries for chunks that
        // were deleted between manifest builds.
        ChunkHashCache toSave = ChunkHashCache.empty();
        for (var e : nextCache.entrySet()) toSave.put(e.getKey(), e.getValue());
        toSave.saveQuietly(worldRoot, msg -> { /* silently swallow */ });
        return Manifest.of(fileEntries, regions);
    }

    private static byte[] readChunk(RegionFile.Reader region, RegionFile.Slot slot) {
        try {
            return region.read(slot);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
