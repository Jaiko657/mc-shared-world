package com.sharedworld.core;

import java.io.IOException;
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
 * <p>For {@code region/*.mca} files (and equivalents under {@code DIM<N>/region/}),
 * the file is decomposed via {@link RegionFile#read} into per-chunk objects.
 * That keeps a single-block edit from re-uploading a whole 5 MiB region — only
 * the changed chunks are missing on the server next commit. The raw chunk
 * payloads are returned alongside the manifest in {@link Result#chunkPayloads}
 * so {@link WorldSync} can upload them without re-reading the .mca.
 *
 * <p>If chunk parsing fails for a region file (corrupt header, externalized
 * {@code .mcc} chunk, etc.) the region is silently downgraded to a plain file
 * entry — the world still uploads correctly, it just doesn't benefit from
 * chunk-level dedup on that one file.
 */
public final class ManifestBuilder {

    private ManifestBuilder() {}

    /** Result of {@link #forWorldFolder(Path)}: the manifest itself, plus the
     *  raw chunk payload bytes keyed by their content hash. The payloads are
     *  needed when uploading missing chunk objects; callers that only want
     *  the manifest can use {@link Manifest#of(java.util.Map)} themselves or
     *  call {@link #manifestFor(Path)}. */
    public record Result(Manifest manifest, Map<String, byte[]> chunkPayloads) {}

    public static Result forWorldFolder(Path worldRoot) throws IOException {
        // Thread-safe accumulators — the per-chunk normalize+hash work
        // is CPU-bound and trivially parallelisable.
        Map<String, ObjectRef> fileEntries = new ConcurrentHashMap<>();
        List<Manifest.RegionEntry> regions = java.util.Collections.synchronizedList(new ArrayList<>());
        Map<String, byte[]> chunkPayloads = new ConcurrentHashMap<>();

        // v1.1.4 chunk hash cache. Read on entry, write on exit. Keyed
        // by (region_path, slot_x, slot_z, slot_timestamp); if the
        // cache says we've seen this slot before with the same
        // timestamp, the normalised bytes can't have changed (MC
        // re-stamps timestamps on every save of a given chunk), so the
        // cached hash is still valid — skip the expensive
        // normalize+sha256. Bytes for cache-hit chunks are NOT stored in
        // chunkPayloads; WorldSync handles the rare "server lost it"
        // case by re-normalising the specific slot on demand.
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
                        try {
                            var slots = RegionFile.read(file);
                            long fileSize = Files.size(file);
                            final String regionRel = rel;
                            var chunkRefs = slots.parallelStream().map(slot -> {
                                ChunkHashCache.Key key = new ChunkHashCache.Key(
                                        regionRel, slot.x(), slot.z(), slot.timestamp());
                                ChunkHashCache.Entry cached = cache.lookup(key);
                                String h;
                                int normalizedSize;
                                if (cached != null) {
                                    // Cache hit: reuse the stored hash. We
                                    // deliberately don't pre-populate
                                    // chunkPayloads — the bytes weren't
                                    // changed since we last uploaded this
                                    // chunk, so the server should still have
                                    // them. WorldSync re-normalises on demand
                                    // if that turns out to be wrong.
                                    h = cached.hash();
                                    normalizedSize = cached.size();
                                } else {
                                    byte[] normalized = ChunkNormalizer.normalize(slot.rawPayload());
                                    h = Hashing.hex(Hashing.sha256().digest(normalized));
                                    normalizedSize = normalized.length;
                                    chunkPayloads.putIfAbsent(h, normalized);
                                }
                                nextCache.put(key, new ChunkHashCache.Entry(h, normalizedSize));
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
                        } catch (IOException chunkErr) {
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
        return new Result(Manifest.of(fileEntries, regions), chunkPayloads);
    }

    /** Convenience for callers that only need the manifest itself (e.g. tests
     *  that don't exercise the upload path). Discards chunk payloads. */
    public static Manifest manifestFor(Path worldRoot) throws IOException {
        return forWorldFolder(worldRoot).manifest();
    }
}
