package com.sharedworld.core;

import com.sharedworld.core.protocol.Protocol;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.ToLongFunction;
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
        Manifest manifest = ManifestBuilder.manifestFor(worldRoot);

        if (baseManifestHash != null && baseManifestHash.equals(manifest.hash())) {
            // Manifest is byte-identical to the version the lease was
            // acquired against. Skip everything — the server already has
            // the manifest and every object it references.
            p.accept("No changes since last commit");
            return manifest;
        }

        // The server has everything in the last manifest we exchanged, so only
        // ask about, and send, what is different. It checks the result.
        Manifest last = client.lastManifest();
        uploadMissing(client, worldRoot, manifest, last, p);
        p.accept("Uploading manifest…");
        if (last == null || !postChanges(client, manifest, last, p)) {
            try {
                Retry.run(p, () -> client.postManifest(manifest.canonicalJsonBytes()));
            } catch (SyncException e) {
                if (e.statusCode() != 409) throw e;
                // The server's cleanup removed something between our asking what
                // was missing and now. Nothing was saved, so send it again.
                client.setLastManifest(null);
                uploadMissing(client, worldRoot, manifest, null, p);
                Retry.run(p, () -> client.postManifest(manifest.canonicalJsonBytes()));
            }
        }
        client.setLastManifest(manifest);
        return manifest;
    }

    /** False if the whole manifest has to be sent instead. */
    private static boolean postChanges(SyncClient client, Manifest manifest, Manifest last,
                                       Consumer<String> p) throws IOException {
        byte[] changes = manifest.changesSince(last).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (changes.length >= manifest.canonicalJsonBytes().length) return false;
        try {
            Retry.run(p, () -> client.postManifestChanges(changes));
            return true;
        } catch (SyncException e) {
            if (Retry.isTemporary(e)) throw e;
            return false;
        }
    }

    /** Most object bytes held in memory, or sent, at once by each transfer. */
    private static final long BATCH_BYTES = 4L * 1024 * 1024;
    /** The server accepts 1000 objects per request. Tiny ones (sparse chunks)
     *  reach that long before {@link #BATCH_BYTES}. */
    private static final int BATCH_COUNT = 900;

    /** Where to find an object on disk: a whole file, or one chunk of a
     *  region file. {@code chunk} is null for a file. */
    private record Source(String hash, long size, Path path, Manifest.ChunkRef chunk) {}

    /** {@code stored} is a manifest whose objects the server has, or null. */
    private static void uploadMissing(SyncClient client, Path worldRoot, Manifest manifest,
                                      Manifest stored, Consumer<String> p) throws IOException {
        List<String> distinct = manifest.distinctHashes();
        if (stored != null) {
            Set<String> have = new HashSet<>(stored.distinctHashes());
            distinct = distinct.stream().filter(h -> !have.contains(h)).toList();
        }
        List<String> unsure = distinct;
        p.accept("Checking " + distinct.size() + " objects…");
        Set<String> missing = new HashSet<>(Retry.run(p, () -> client.objectsMissing(unsure)));
        if (missing.isEmpty()) return;

        // In manifest order, so a batch rarely needs more than one region file.
        Map<String, Source> sources = new LinkedHashMap<>();
        for (Manifest.Entry e : manifest.entries()) {
            if (missing.contains(e.hash())) {
                sources.putIfAbsent(e.hash(),
                        new Source(e.hash(), e.size(), worldRoot.resolve(e.path()), null));
            }
        }
        for (Manifest.RegionEntry r : manifest.regions()) {
            Path region = worldRoot.resolve(r.path());
            for (Manifest.ChunkRef c : r.chunks()) {
                if (missing.contains(c.hash())) {
                    sources.putIfAbsent(c.hash(), new Source(c.hash(), c.size(), region, c));
                }
            }
        }

        long totalBytes = 0L;
        for (Source s : sources.values()) totalBytes += s.size();
        Progress sent = new Progress("Uploading", sources.size(), totalBytes, p);
        sent.add(0, 0L);
        Parallel.forEach(batches(sources.values(), Source::size), client.parallelRequests(), batch -> {
            Source first = batch.get(0);
            if (isLarge(first.size()) && first.chunk() == null) {
                try {
                    Retry.run(p, () -> {
                        client.putObject(first.hash(), first.path());
                        return null;
                    });
                } catch (SyncException e) {
                    if (e.statusCode() != 413) throw e;
                    throw new SyncException(worldRoot.relativize(first.path()) + " is "
                            + formatBytes(first.size()) + ", more than the server accepts for one file",
                            413, e);
                }
            } else {
                List<Map.Entry<String, byte[]>> objects = load(batch);
                Retry.run(p, () -> {
                    client.putObjectsBatch(objects);
                    return null;
                });
            }
            long bytes = 0L;
            for (Source s : batch) bytes += s.size();
            sent.add(batch.size(), bytes);
        });
    }

    private static boolean isLarge(long size) {
        return size >= BATCH_BYTES;
    }

    /** Group objects into requests. Large ones come first and go alone. */
    private static <T> List<List<T>> batches(Collection<T> objects, ToLongFunction<T> size) {
        List<List<T>> large = new ArrayList<>();
        List<List<T>> small = new ArrayList<>();
        List<T> batch = new ArrayList<>();
        long bytes = 0L;
        for (T o : objects) {
            long n = size.applyAsLong(o);
            if (isLarge(n)) {
                large.add(List.of(o));
                continue;
            }
            if (!batch.isEmpty() && (bytes + n > BATCH_BYTES || batch.size() >= BATCH_COUNT)) {
                small.add(batch);
                batch = new ArrayList<>();
                bytes = 0L;
            }
            batch.add(o);
            bytes += n;
        }
        if (!batch.isEmpty()) small.add(batch);
        large.addAll(small);
        return large;
    }

    /** Read one batch of objects into memory, opening each region file once.
     *
     *  <p>Chunks are normalised the same way as when they were hashed, and
     *  checked against that hash: a mismatch means a hash cache collision or
     *  a file that changed meanwhile, and must not be uploaded. */
    private static List<Map.Entry<String, byte[]>> load(List<Source> batch) throws IOException {
        List<Map.Entry<String, byte[]>> out = new ArrayList<>(batch.size());
        Map<Path, List<Source>> byRegion = new LinkedHashMap<>();
        for (Source s : batch) {
            if (s.chunk() == null) {
                out.add(Map.entry(s.hash(), Files.readAllBytes(s.path())));
            } else {
                byRegion.computeIfAbsent(s.path(), k -> new ArrayList<>()).add(s);
            }
        }
        for (var e : byRegion.entrySet()) {
            try (var region = new RegionFile.Reader(e.getKey())) {
                Map<Integer, RegionFile.Slot> slots = new HashMap<>();
                for (RegionFile.Slot slot : region.slots()) slots.put(slot.index(), slot);
                for (Source s : e.getValue()) {
                    String at = e.getKey() + " (" + s.chunk().x() + "," + s.chunk().z() + ")";
                    RegionFile.Slot slot = slots.get(
                            RegionFile.slotIndex(s.chunk().x(), s.chunk().z()));
                    if (slot == null) throw new IOException("chunk not found in " + at);
                    byte[] normalized = ChunkNormalizer.normalize(region.read(slot));
                    String actual = Hashing.hex(Hashing.sha256().digest(normalized));
                    if (!actual.equals(s.hash())) {
                        throw new IOException("chunk changed while uploading " + at
                                + ": expected " + s.hash().substring(0, 16)
                                + "… got " + actual.substring(0, 16) + "…");
                    }
                    out.add(Map.entry(s.hash(), normalized));
                }
            }
        }
        return out;
    }

    /**
     * {@link SyncClient#commit}, repeated if the connection drops. The
     * connection can drop after the server saved the version but before we
     * hear so, and then the repeat is refused because the lease has ended.
     * That counts as success if the server's version is the one we sent.
     */
    public static Protocol.CommitResponse commit(SyncClient client, String worldId,
                                                 String leaseToken, long baseVersion,
                                                 String manifestHash, List<String> modSet,
                                                 Consumer<String> progress) throws IOException {
        AtomicBoolean mayHaveLanded = new AtomicBoolean(false);
        return Retry.run(progress == null ? SILENT : progress, () -> {
            try {
                return client.commit(worldId, leaseToken, baseVersion, manifestHash, modSet);
            } catch (SyncException e) {
                if (Retry.isTemporary(e)) {
                    mayHaveLanded.set(true);
                } else if (e.statusCode() == 409 && mayHaveLanded.get()) {
                    Protocol.WorldStatus now = client.getWorldStatus(worldId);
                    if (now.current_version() == baseVersion + 1
                            && manifestHash.equals(now.current_manifest_hash())) {
                        return new Protocol.CommitResponse(now.current_version(), manifestHash);
                    }
                }
                throw e;
            }
        });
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

    /** Everything is downloaded into this folder inside the world first.
     *  {@link ExcludeRules} keeps it out of uploads. */
    private static final String STAGING_DIR = ".sharedworld-temp-download";

    /** Where a downloaded object goes: a whole file, or one chunk of a region
     *  file. {@code region} is null for a file. */
    private record Target(Path file, RegionFile.Writer region, int slot) {}

    /** One object to download, and every place that needs it. */
    private record Wanted(String hash, long size, List<Target> targets) {}

    /**
     * Turn {@code localRoot} into the world {@code targetManifestHash}
     * describes. Files and chunks that are already there are reused and the
     * rest is fetched.
     *
     * <p>Nothing in the world is touched until everything has arrived, so a
     * failed download leaves it as it was. Chunks are written to disk as they
     * arrive, so memory use doesn't depend on the size of the world.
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

        p.accept("Fetching manifest…");
        byte[] json = Retry.run(p, () -> client.getManifestBytes(targetManifestHash));
        Manifest target = Manifest.fromCanonicalJson(
                new String(json, java.nio.charset.StandardCharsets.UTF_8));

        Path staging = localRoot.resolve(STAGING_DIR);
        deleteRecursive(staging); // left behind by a crash
        Files.createDirectories(staging);
        try {
            p.accept("Comparing with local files…");
            // Final path of each staged file.
            Map<Path, Path> staged = new ConcurrentHashMap<>();
            Map<String, Wanted> wanted = new LinkedHashMap<>();
            for (Manifest.Entry e : target.entries()) {
                // Saved by an older version of the mod, which still uploaded
                // it. The player's own copy must stay as it is.
                if (ExcludeRules.isExcluded(e.path())) continue;
                Path local = localRoot.resolve(e.path());
                if (Files.isRegularFile(local) && Files.size(local) == e.size()
                        && Hashing.sha256Hex(local).equals(e.hash())) {
                    continue;
                }
                Path file = staging.resolve("f" + staged.size());
                staged.put(file, local);
                want(wanted, e.hash(), e.size(), new Target(file, null, 0));
            }
            List<Integer> regionNumbers = new ArrayList<>();
            for (int i = 0; i < target.regions().size(); i++) regionNumbers.add(i);
            // Mostly decompressing and hashing, so use the processor fully.
            Parallel.forEach(regionNumbers, Runtime.getRuntime().availableProcessors(), i -> {
                Manifest.RegionEntry r = target.regions().get(i);
                Path local = localRoot.resolve(r.path());
                Path file = staging.resolve("r" + i);
                if (stageRegion(r, local, file, wanted)) staged.put(file, local);
            });

            fetch(client, wanted.values(), p);

            // Downloaded slots all carry timestamp 0, so hashes cached for the
            // previous contents would wrongly match the new chunks.
            ChunkHashCache.delete(localRoot);
            for (var e : staged.entrySet()) {
                Files.createDirectories(e.getValue().getParent());
                Files.move(e.getKey(), e.getValue(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            }
            prune(target, localRoot, preserved);
            client.setLastManifest(target);
        } finally {
            deleteRecursive(staging);
        }
        return target;
    }

    private static void want(Map<String, Wanted> wanted, String hash, long size, Target target) {
        wanted.computeIfAbsent(hash, h -> new Wanted(h, size, new ArrayList<>()))
                .targets().add(target);
    }

    /**
     * Build the new version of one region at {@code file} from the chunks the
     * local one already has, and add the others to {@code wanted}. Returns
     * false, leaving no file, if the local region has the right content.
     */
    private static boolean stageRegion(Manifest.RegionEntry r, Path local, Path file,
                                       Map<String, Wanted> wanted) throws IOException {
        List<RegionFile.NewSlot> slots = new ArrayList<>(r.chunks().size());
        Map<String, List<Integer>> places = new HashMap<>();
        for (Manifest.ChunkRef c : r.chunks()) {
            slots.add(new RegionFile.NewSlot(c.x(), c.z(), Math.toIntExact(c.size()), c.timestamp()));
            places.computeIfAbsent(c.hash(), k -> new ArrayList<>())
                    .add(RegionFile.slotIndex(c.x(), c.z()));
        }
        RegionFile.Writer writer = RegionFile.Writer.create(file, slots);

        Set<String> have = new HashSet<>();
        boolean same = false;
        if (Files.isRegularFile(local)) {
            try (var region = new RegionFile.Reader(local)) {
                same = region.slots().size() == r.chunks().size() && !r.chunks().isEmpty();
                for (RegionFile.Slot slot : region.slots()) {
                    // The server stores normalised chunks, so compare those.
                    byte[] normalized = ChunkNormalizer.normalize(region.read(slot));
                    String hash = Hashing.hex(Hashing.sha256().digest(normalized));
                    List<Integer> at = places.get(hash);
                    same &= at != null && at.contains(slot.index());
                    if (at == null || !have.add(hash)) continue;
                    Map<Integer, byte[]> copies = new HashMap<>();
                    for (int index : at) copies.put(index, normalized);
                    writer.put(copies);
                }
            } catch (IOException damaged) {
                // Fetch what we couldn't read.
                same = false;
            }
        }
        if (same) {
            Files.delete(file);
            return false;
        }
        synchronized (wanted) {
            for (Manifest.ChunkRef c : r.chunks()) {
                if (!have.contains(c.hash())) {
                    want(wanted, c.hash(), c.size(),
                            new Target(null, writer, RegionFile.slotIndex(c.x(), c.z())));
                }
            }
        }
        return true;
    }

    private static void fetch(SyncClient client, Collection<Wanted> wanted, Consumer<String> p)
            throws IOException {
        long totalBytes = 0L;
        for (Wanted w : wanted) totalBytes += w.size();
        // Cleared for good the first time the server answers 404: it is older
        // than v1.1.3 and only has the per-object endpoint.
        AtomicBoolean fetchEndpointSupported = new AtomicBoolean(true);
        Progress received = new Progress("Downloading", wanted.size(), totalBytes, p);
        Parallel.forEach(batches(wanted, Wanted::size), client.parallelRequests(), batch -> {
            Wanted first = batch.get(0);
            if (isLarge(first.size()) && first.targets().stream().allMatch(t -> t.region() == null)) {
                Path file = first.targets().get(0).file();
                Retry.run(p, () -> {
                    client.getObject(first.hash(), file);
                    return null;
                });
                for (Target copy : first.targets().subList(1, first.targets().size())) {
                    Files.copy(file, copy.file(), StandardCopyOption.REPLACE_EXISTING);
                }
                received.add(1, first.size());
                return;
            }

            Map<String, byte[]> got = Map.of();
            if (fetchEndpointSupported.get()) {
                try {
                    got = Retry.run(p, () -> client.fetchObjects(
                            batch.stream().map(Wanted::hash).toList()));
                } catch (SyncException ex) {
                    if (ex.statusCode() != 404) throw ex;
                    fetchEndpointSupported.set(false);
                }
            }
            Map<RegionFile.Writer, Map<Integer, byte[]>> chunks = new HashMap<>();
            long bytes = 0L;
            for (Wanted w : batch) {
                byte[] payload = got.get(w.hash());
                if (payload == null) {
                    // Either a zero-length frame from a v1.1.3 server
                    // (object missing on disk) or the server doesn't
                    // support the batch endpoint at all. Per-object
                    // GET handles both — surfaces a real 404 if the
                    // object genuinely isn't there.
                    payload = Retry.run(p, () -> fetchOneIntoMemory(client, w.hash()));
                }
                for (Target t : w.targets()) {
                    if (t.region() == null) {
                        Files.write(t.file(), payload);
                    } else {
                        chunks.computeIfAbsent(t.region(), k -> new HashMap<>())
                                .put(t.slot(), payload);
                    }
                }
                bytes += w.size();
            }
            for (var e : chunks.entrySet()) e.getKey().put(e.getValue());
            received.add(batch.size(), bytes);
        });
    }

    /** Delete local files the manifest doesn't mention. */
    private static void prune(Manifest target, Path localRoot, Set<String> preserved)
            throws IOException {
        Set<String> wantedPaths = new HashSet<>();
        for (Manifest.Entry e : target.entries()) wantedPaths.add(e.path());
        for (Manifest.RegionEntry r : target.regions()) wantedPaths.add(r.path());
        List<Path> toDelete = new ArrayList<>();
        if (Files.isDirectory(localRoot)) {
            try (Stream<Path> walk = Files.walk(localRoot)) {
                walk.filter(Files::isRegularFile).forEach(file -> {
                    String rel = localRoot.relativize(file).toString().replace('\\', '/');
                    if (wantedPaths.contains(rel)) return;
                    if (preserved.contains(rel)) return;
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
    }
}
