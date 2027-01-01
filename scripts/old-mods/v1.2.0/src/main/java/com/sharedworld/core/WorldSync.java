package com.sharedworld.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Orchestrates the manifest+objects flow for both upload and download.
 *
 * <p>Upload (caller has a staged world dir):
 * <ol>
 *   <li>Build a {@link Manifest} from the dir. Region files are decomposed
 *       into per-chunk objects on the fly (see {@link ManifestBuilder}).</li>
 *   <li>Ask the server which referenced object hashes it's missing.</li>
 *   <li>PUT each missing object — server hashes on receive and rejects
 *       mismatches, so a bug or a flipped bit can't poison the store.</li>
 *   <li>POST the manifest. Server verifies all referenced objects are
 *       present, then stores it content-addressed.</li>
 *   <li>Caller follows up with {@link SyncClient#commit}.</li>
 * </ol>
 *
 * <p>Download (caller has a local dir, possibly empty):
 * <ol>
 *   <li>GET the target manifest.</li>
 *   <li>For each file entry: keep matching local files; fetch the rest.</li>
 *   <li>For each region entry: parse the local .mca (if any), keep chunks
 *       whose payload hash already matches the manifest, fetch the rest,
 *       reassemble the .mca on disk.</li>
 *   <li>Prune anything local the manifest didn't reference.</li>
 * </ol>
 *
 * <p>The chunk-aware paths are the headline win on Raspberry Pi: a single-block
 * edit re-uploads ~1 chunk (~4 KiB) instead of a whole 5 MiB region file.
 */
public final class WorldSync {

    private static final Consumer<String> SILENT = m -> {};

    private WorldSync() {}

    /**
     * Compute the manifest for {@code worldRoot}, upload missing objects
     * (including chunks for region files), then upload the manifest.
     */
    public static Manifest uploadFromDir(SyncClient client, Path worldRoot,
                                         Consumer<String> progress) throws IOException {
        return uploadFromDir(client, worldRoot, null, progress);
    }

    /**
     * Variant that takes the {@code baseManifestHash} the world was at when
     * the lease was acquired. If the newly-built manifest hashes to the same
     * value, the server already has every byte we'd otherwise send: every
     * referenced object is reachable through the existing committed version,
     * and the manifest itself is content-addressed and already stored. We
     * short-circuit the missing-list call and the manifest POST entirely.
     *
     * <p>This is the lever that makes an "I went in, looked around, did
     * nothing, Save & Quit" cycle ship zero region/manifest bytes — combined
     * with chunk-content normalization and the always-zero slot-timestamp in
     * the manifest, the manifest body is byte-identical across no-op saves.
     */
    public static Manifest uploadFromDir(SyncClient client, Path worldRoot,
                                         String baseManifestHash,
                                         Consumer<String> progress) throws IOException {
        Consumer<String> p = progress == null ? SILENT : progress;
        p.accept("Hashing world…");
        ManifestBuilder.Result built = ManifestBuilder.forWorldFolder(worldRoot);
        Manifest manifest = built.manifest();
        Map<String, byte[]> chunkPayloads = built.chunkPayloads();

        if (baseManifestHash != null && baseManifestHash.equals(manifest.hash())) {
            // Manifest is byte-identical to the version the lease was
            // acquired against. Skip everything — the server already has
            // the manifest and every object it references.
            p.accept("No changes since last commit");
            return manifest;
        }

        List<String> distinct = manifest.distinctHashes();
        p.accept("Checking " + distinct.size() + " objects…");
        List<String> missing = client.objectsMissing(distinct);

        Path chunkTmp = null;
        try {
            if (!missing.isEmpty()) {
                // Resolve each missing hash to a local source on disk. File
                // entries point at their actual world path; chunk hashes get
                // staged out as tiny temp files so the existing
                // putObject / putObjectsBatch flow (which speaks Paths)
                // doesn't need a parallel byte[] code path.
                Map<String, Path> sources = new HashMap<>();
                for (Manifest.Entry e : manifest.entries()) {
                    sources.putIfAbsent(e.hash(), worldRoot.resolve(e.path()));
                }
                Map<String, Long> sizesByHash = new HashMap<>();
                for (Manifest.Entry e : manifest.entries()) {
                    sizesByHash.putIfAbsent(e.hash(), e.size());
                }
                for (Manifest.RegionEntry r : manifest.regions()) {
                    for (Manifest.ChunkRef c : r.chunks()) {
                        sizesByHash.putIfAbsent(c.hash(), c.size());
                    }
                }
                Set<String> missingSet = new HashSet<>(missing);
                Set<String> chunkHashesNeeded = new HashSet<>();
                for (Manifest.RegionEntry r : manifest.regions()) {
                    for (Manifest.ChunkRef c : r.chunks()) {
                        if (missingSet.contains(c.hash()) && !sources.containsKey(c.hash())) {
                            chunkHashesNeeded.add(c.hash());
                        }
                    }
                }
                if (!chunkHashesNeeded.isEmpty()) {
                    chunkTmp = Files.createTempDirectory("sharedworld-chunks-");
                    Set<String> unstaged = new HashSet<>(chunkHashesNeeded);
                    for (String h : chunkHashesNeeded) {
                        byte[] payload = chunkPayloads.get(h);
                        if (payload == null) continue;
                        stageChunk(chunkTmp, h, payload, sources);
                        unstaged.remove(h);
                    }
                    // Cache hits: ManifestBuilder reused these hashes without
                    // keeping the bytes, and the server is asking for them.
                    // Read each region file once, however many of its chunks
                    // are needed.
                    for (Manifest.RegionEntry r : manifest.regions()) {
                        if (unstaged.isEmpty()) break;
                        List<Manifest.ChunkRef> wanted = new ArrayList<>();
                        for (Manifest.ChunkRef c : r.chunks()) {
                            if (unstaged.remove(c.hash())) wanted.add(c);
                        }
                        if (!wanted.isEmpty()) {
                            stageFromRegion(chunkTmp, worldRoot.resolve(r.path()), wanted, sources);
                        }
                    }
                }

                long totalBytes = 0L;
                for (String h : missing) totalBytes += sizesByHash.getOrDefault(h, 0L);

                final long BATCH_MAX = 4L * 1024 * 1024;
                // Server caps /_batch at 1000 hashes per request. Tiny
                // objects (empty/sparse chunks) can pack >1000 entries
                // into 4 MiB, so keep a count cap below the server's
                // with headroom.
                final int  BATCH_MAX_COUNT = 900;
                List<List<Map.Entry<String, Path>>> batches = new ArrayList<>();
                List<Map.Entry<String, Path>> batch = new ArrayList<>();
                long batchBytes = 0L;
                for (String hash : missing) {
                    Path src = sources.get(hash);
                    if (src == null || !Files.isRegularFile(src)) {
                        throw new IOException("missing local object for hash " + hash);
                    }
                    long size = sizesByHash.getOrDefault(hash, 0L);
                    if (size >= BATCH_MAX) {
                        batches.add(List.of(Map.entry(hash, src)));
                        continue;
                    }
                    batch.add(Map.entry(hash, src));
                    batchBytes += size;
                    if (batchBytes >= BATCH_MAX || batch.size() >= BATCH_MAX_COUNT) {
                        batches.add(batch);
                        batch = new ArrayList<>();
                        batchBytes = 0L;
                    }
                }
                if (!batch.isEmpty()) batches.add(batch);

                Progress sent = new Progress("Uploading", missing.size(), totalBytes, p);
                sent.add(0, 0L);
                Parallel.forEach(batches, client.parallelRequests(), b -> {
                    long bytes = 0L;
                    for (var e : b) bytes += sizesByHash.getOrDefault(e.getKey(), 0L);
                    if (b.size() == 1 && bytes >= BATCH_MAX) {
                        client.putObject(b.get(0).getKey(), b.get(0).getValue());
                    } else {
                        client.putObjectsBatch(b);
                    }
                    sent.add(b.size(), bytes);
                });
            }

            p.accept("Uploading manifest…");
            client.postManifest(manifest.canonicalJsonBytes());
            return manifest;
        } finally {
            if (chunkTmp != null) deleteRecursive(chunkTmp);
        }
    }

    private static void deleteRecursive(Path root) {
        if (!Files.exists(root)) return;
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    /** Running "x/N · bytes / total" message, shared by parallel transfers. */
    private static final class Progress {
        private final String verb;
        private final int total;
        private final long totalBytes;
        private final Consumer<String> out;
        private int done;
        private long doneBytes;

        Progress(String verb, int total, long totalBytes, Consumer<String> out) {
            this.verb = verb;
            this.total = total;
            this.totalBytes = totalBytes;
            this.out = out;
        }

        synchronized void add(int count, long bytes) {
            done += count;
            doneBytes += bytes;
            out.accept(verb + " " + done + "/" + total
                    + " · " + formatBytes(doneBytes) + " / " + formatBytes(totalBytes));
        }
    }

    private static void stageChunk(Path chunkTmp, String hash, byte[] payload,
                                   Map<String, Path> sources) throws IOException {
        Path tmp = chunkTmp.resolve(hash);
        Files.write(tmp, payload);
        sources.put(hash, tmp);
    }

    /** Read and normalise {@code wanted} chunks from one region file and
     *  stage them for upload.
     *
     *  <p>Defensive: re-hashes each result and throws if it doesn't match —
     *  that would indicate a cache key collision or a corrupted .mca, both
     *  worth surfacing rather than silently uploading the wrong bytes. */
    private static void stageFromRegion(Path chunkTmp, Path regionFile,
                                        List<Manifest.ChunkRef> wanted,
                                        Map<String, Path> sources) throws IOException {
        Map<Integer, RegionFile.ChunkSlot> slots = new HashMap<>();
        for (var slot : RegionFile.read(regionFile)) {
            slots.put(slot.z() * 32 + slot.x(), slot);
        }
        for (Manifest.ChunkRef c : wanted) {
            String at = regionFile + " (" + c.x() + "," + c.z() + ")";
            var slot = slots.get(c.z() * 32 + c.x());
            if (slot == null) throw new IOException("chunk not found in " + at);
            byte[] normalized = ChunkNormalizer.normalize(slot.rawPayload());
            String actual = Hashing.hex(Hashing.sha256().digest(normalized));
            if (!actual.equals(c.hash())) {
                throw new IOException("cache-hit re-normalise mismatch for " + at
                        + ": expected " + c.hash().substring(0, 16)
                        + "… got " + actual.substring(0, 16) + "…");
            }
            stageChunk(chunkTmp, c.hash(), normalized, sources);
        }
    }

    /** Pull one object via per-hash GET into a byte array. Used as the
     *  fallback path inside the batched-download loop when either the
     *  server returns a zero-length frame for a hash or doesn't expose
     *  {@code /api/objects/_fetch} at all (server &lt; v1.1.3). The
     *  per-object endpoint is the original v1.1.0 behaviour and is
     *  always supported. */
    private static byte[] fetchOneIntoMemory(SyncClient client, String hashHex) throws IOException {
        Path tmp = Files.createTempFile("sharedworld-fetch-", ".bin");
        try {
            client.getObject(hashHex, tmp);
            return Files.readAllBytes(tmp);
        } finally {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
        }
    }

    /** Compact human size formatter. {@code 1342177} → {@code 1.3 MiB}.
     *  Always picks the largest unit where the value is &gt;= 1. */
    static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double kib = bytes / 1024.0;
        if (kib < 1024) return String.format("%.0f KiB", kib);
        double mib = kib / 1024.0;
        if (mib < 1024) return String.format("%.1f MiB", mib);
        return String.format("%.2f GiB", mib / 1024.0);
    }

    /**
     * Apply {@code targetManifestHash} into {@code localRoot}. File entries
     * are fetched/skipped/deleted the same way as before chunk-aware support.
     * Region entries are reassembled from chunks: any chunks whose hashes
     * already exist locally (in the current .mca) are reused; only missing
     * chunks are fetched from the server.
     *
     * <p>{@code preserved} is a small set of relative paths (e.g.
     * {@code sharedworld.json}, {@code session.lock}) that the caller wants
     * kept regardless of whether the manifest references them.
     */
    public static Manifest downloadToDir(SyncClient client, String targetManifestHash,
                                         Path localRoot, Set<String> preserved,
                                         Consumer<String> progress) throws IOException {
        Consumer<String> p = progress == null ? SILENT : progress;
        if (preserved == null) preserved = Set.of();
        Files.createDirectories(localRoot);

        p.accept("Fetching manifest…");
        byte[] json = client.getManifestBytes(targetManifestHash);
        Manifest target = Manifest.fromCanonicalJson(
                new String(json, java.nio.charset.StandardCharsets.UTF_8));

        // Step 1: walk file entries — index local files, decide what to fetch.
        Map<String, ObjectRef> localFileIndex = new HashMap<>();
        if (Files.isDirectory(localRoot)) {
            try (Stream<Path> walk = Files.walk(localRoot)) {
                walk.filter(Files::isRegularFile).forEach(file -> {
                    String rel = localRoot.relativize(file).toString().replace('\\', '/');
                    // Skip region files here — they're handled chunk-by-chunk below
                    // and their content hash isn't meaningful as a whole-file digest.
                    if (RegionFile.isRegionPath(rel)) return;
                    try {
                        localFileIndex.put(rel, new ObjectRef(
                                Hashing.sha256Hex(file), Files.size(file)));
                    } catch (IOException e) {
                        throw new RuntimeException("hash failed for " + rel, e);
                    }
                });
            }
        }

        Set<String> wantedPaths = new HashSet<>();
        List<Manifest.Entry> toFetch = new ArrayList<>();
        long fetchTotalBytes = 0L;
        for (Manifest.Entry entry : target.entries()) {
            wantedPaths.add(entry.path());
            ObjectRef have = localFileIndex.get(entry.path());
            if (have != null && have.hash().equals(entry.hash())
                    && have.size() == entry.size()) {
                continue;
            }
            toFetch.add(entry);
            fetchTotalBytes += entry.size();
        }
        // Also size the region work into the progress total: each missing chunk
        // counts toward "bytes to download".
        // Pre-scan regions to figure out missing chunks per file.
        record RegionPlan(Manifest.RegionEntry entry, Path localPath,
                          Map<String, byte[]> reuseLocal, List<Manifest.ChunkRef> missing,
                          long missingBytes) {}
        List<RegionPlan> regionPlans = new ArrayList<>();
        for (Manifest.RegionEntry r : target.regions()) {
            wantedPaths.add(r.path());
            Path local = localRoot.resolve(r.path());
            Map<String, byte[]> reuse = new HashMap<>();
            if (Files.isRegularFile(local)) {
                try {
                    var slots = RegionFile.read(local);
                    for (var slot : slots) {
                        // Normalize first — the server's stored chunks are
                        // normalized, so to recognise "already have this
                        // content locally" we must hash the normalized form.
                        byte[] normalized = ChunkNormalizer.normalize(slot.rawPayload());
                        String h = Hashing.hex(
                                Hashing.sha256().digest(normalized));
                        reuse.putIfAbsent(h, normalized);
                    }
                } catch (IOException ignored) {
                    // Corrupt local — we'll fetch every chunk fresh.
                }
            }
            List<Manifest.ChunkRef> missingChunks = new ArrayList<>();
            long missingBytes = 0L;
            for (Manifest.ChunkRef c : r.chunks()) {
                if (!reuse.containsKey(c.hash())) {
                    missingChunks.add(c);
                    missingBytes += c.size();
                }
            }
            regionPlans.add(new RegionPlan(r, local, reuse, missingChunks, missingBytes));
            fetchTotalBytes += missingBytes;
        }

        int totalFetch = toFetch.size();
        // Count chunk objects toward the visible "x/N" so the progress bar
        // reflects the real number of network round trips.
        for (RegionPlan rp : regionPlans) totalFetch += rp.missing().size();

        // Build a flat list of every hash we still need + per-hash size
        // so we can split into ~4 MiB / 500-hash batches the way the
        // upload side does. Two destinations possible per hash:
        //   - File entry: write the bytes straight to that file's path.
        //   - Chunk entry: stash the bytes in the per-region map for
        //     reassembly below.
        // A single hash can have BOTH destinations in pathological
        // cases (file and a chunk happen to share content) — handle
        // that by routing every (hash → target) edge.
        record Target(boolean isFile, Path filePath,
                      RegionPlan region, Manifest.ChunkRef chunkRef) {}
        Map<String, List<Target>> targetsByHash = new HashMap<>();
        Map<String, Long> sizeByHash = new HashMap<>();
        for (Manifest.Entry entry : toFetch) {
            Path dest = localRoot.resolve(entry.path());
            targetsByHash.computeIfAbsent(entry.hash(), k -> new ArrayList<>())
                    .add(new Target(true, dest, null, null));
            sizeByHash.putIfAbsent(entry.hash(), entry.size());
        }
        Map<RegionPlan, Map<String, byte[]>> regionChunkBytes = new HashMap<>();
        for (RegionPlan rp : regionPlans) {
            regionChunkBytes.put(rp, new HashMap<>(rp.reuseLocal()));
            for (Manifest.ChunkRef c : rp.missing()) {
                targetsByHash.computeIfAbsent(c.hash(), k -> new ArrayList<>())
                        .add(new Target(false, null, rp, c));
                sizeByHash.putIfAbsent(c.hash(), (long) c.size());
            }
        }

        // ~4 MiB OR 500 hashes per batch, matching the upload side's
        // convention. Walks the unique-hash list in insertion order so
        // progress reporting is monotonic.
        final int  MAX_HASHES_PER_BATCH = 500;
        final long MAX_BYTES_PER_BATCH = 4L * 1024 * 1024;
        List<String> uniqueHashes = new ArrayList<>(targetsByHash.keySet());

        List<List<String>> batches = new ArrayList<>();
        int batchStart = 0;
        while (batchStart < uniqueHashes.size()) {
            int batchEnd = batchStart;
            long batchBytes = 0L;
            while (batchEnd < uniqueHashes.size()
                    && batchEnd - batchStart < MAX_HASHES_PER_BATCH
                    && batchBytes < MAX_BYTES_PER_BATCH) {
                batchBytes += sizeByHash.getOrDefault(uniqueHashes.get(batchEnd), 0L);
                batchEnd++;
            }
            batches.add(uniqueHashes.subList(batchStart, batchEnd));
            batchStart = batchEnd;
        }

        // Cleared for good the first time the server answers 404: it is older
        // than v1.1.3 and only has the per-object endpoint.
        AtomicBoolean fetchEndpointSupported = new AtomicBoolean(true);
        Progress received = new Progress("Downloading", totalFetch, fetchTotalBytes, p);
        Parallel.forEach(batches, client.parallelRequests(), batch -> {
            Map<String, byte[]> got = Map.of();
            if (fetchEndpointSupported.get()) {
                try {
                    got = client.fetchObjects(batch);
                } catch (SyncException ex) {
                    if (ex.statusCode() != 404) throw ex;
                    fetchEndpointSupported.set(false);
                }
            }
            for (String h : batch) {
                byte[] payload = got.get(h);
                if (payload == null) {
                    // Either a zero-length frame from a v1.1.3 server
                    // (object missing on disk) or the server doesn't
                    // support the batch endpoint at all. Per-object
                    // GET handles both — surfaces a real 404 if the
                    // object genuinely isn't there.
                    payload = fetchOneIntoMemory(client, h);
                }
                // Apply the bytes to every target this hash maps to.
                for (Target t : targetsByHash.getOrDefault(h, List.of())) {
                    if (t.isFile()) {
                        Files.createDirectories(t.filePath().getParent());
                        Path tmp = t.filePath().resolveSibling(
                                t.filePath().getFileName().toString()
                                        + ".sw-tmp." + Long.toHexString(System.nanoTime()));
                        Files.write(tmp, payload);
                        Files.move(tmp, t.filePath(),
                                StandardCopyOption.REPLACE_EXISTING,
                                StandardCopyOption.ATOMIC_MOVE);
                    } else {
                        Map<String, byte[]> chunks = regionChunkBytes.get(t.region());
                        synchronized (chunks) {
                            chunks.put(h, payload);
                        }
                    }
                }
                received.add(1, sizeByHash.getOrDefault(h, (long) payload.length));
            }
        });

        // Downloaded slots all carry timestamp 0, so hashes cached for the
        // previous contents would wrongly match the new chunks.
        ChunkHashCache.delete(localRoot);

        // Reassemble each region from its now-populated chunk-bytes map.
        for (RegionPlan rp : regionPlans) {
            Map<String, byte[]> chunkBytes = regionChunkBytes.get(rp);
            List<RegionFile.ChunkSlot> slots = new ArrayList<>(rp.entry().chunks().size());
            for (Manifest.ChunkRef c : rp.entry().chunks()) {
                byte[] payload = chunkBytes.get(c.hash());
                if (payload == null) {
                    throw new IOException("chunk payload missing for hash " + c.hash());
                }
                slots.add(new RegionFile.ChunkSlot(c.x(), c.z(), payload, c.timestamp()));
            }
            Files.createDirectories(rp.localPath().getParent());
            RegionFile.write(rp.localPath(), slots);
        }

        // Step 3: prune local files the manifest didn't reference. Walk local
        // again because we excluded regions from localFileIndex.
        final Set<String> preservedFinal = preserved;
        List<Path> toDelete = new ArrayList<>();
        if (Files.isDirectory(localRoot)) {
            try (Stream<Path> walk = Files.walk(localRoot)) {
                walk.filter(Files::isRegularFile).forEach(file -> {
                    String rel = localRoot.relativize(file).toString().replace('\\', '/');
                    if (wantedPaths.contains(rel)) return;
                    if (preservedFinal.contains(rel)) return;
                    if (ExcludeRules.isExcluded(rel)) return;
                    toDelete.add(file);
                });
            }
        }
        for (Path victim : toDelete) {
            try { Files.deleteIfExists(victim); } catch (IOException ignored) {}
        }
        if (!toDelete.isEmpty() && Files.isDirectory(localRoot)) {
            try (Stream<Path> walk = Files.walk(localRoot)) {
                walk.sorted(java.util.Comparator.reverseOrder())
                    .filter(Files::isDirectory)
                    .filter(d -> !d.equals(localRoot))
                    .forEach(d -> {
                        try (Stream<Path> kids = Files.list(d)) {
                            if (kids.findAny().isEmpty()) Files.deleteIfExists(d);
                        } catch (IOException ignored) {}
                    });
            }
        }
        return target;
    }
}
