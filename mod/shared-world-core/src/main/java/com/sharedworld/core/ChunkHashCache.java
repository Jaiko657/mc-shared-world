package com.sharedworld.core;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HexFormat;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Persistent per-world cache of chunk content hashes, keyed by .mca
 * slot identity.
 *
 * <p>Minecraft stamps each chunk slot in a region file with a Unix
 * timestamp on save: if the chunk's bytes change, the timestamp
 * changes. We exploit that to skip the expensive
 * {@code ChunkNormalizer.normalize() + sha256()} pipeline for chunks
 * whose timestamp matches what we recorded last manifest build —
 * their normalised bytes can't have changed, so their hash is the
 * same. The cache stores just the hash (32 bytes) + size, not the
 * payload bytes; if the server later reports a cache-hit hash as
 * "missing" on upload, the caller re-normalises that one slot from
 * the .mca on demand.
 *
 * <p>That only holds for saves made by Minecraft. Downloads write every
 * slot with timestamp 0, so two different downloaded versions of a chunk
 * share a key. {@link WorldSync#downloadToDir} therefore calls
 * {@link #delete(Path)} before it touches any region file.
 *
 * <p>File layout — written atomically via tmp + rename in
 * {@link #save(Path)}:
 * <pre>
 *   4 B  magic "SWCC"
 *   4 B  format version (currently 2; v1 files may hold stale
 *        hashes from before downloads cleared the cache, so are ignored)
 *   4 B  entry count N
 *   N × {
 *     2 B  region path length (UTF-8 byte length)
 *     L B  region path bytes (relative to world root, forward slashes)
 *     1 B  slot_x (0-31)
 *     1 B  slot_z (0-31)
 *     4 B  slot timestamp (Unix seconds)
 *     4 B  normalised size
 *    32 B  normalised sha256 (raw bytes, not hex)
 *   }
 * </pre>
 *
 * <p>If the file is missing, truncated, or has the wrong magic the
 * cache simply starts empty — never throws on read. Worst case is a
 * one-off rebuild of every chunk's hash, identical to the v1.1.3 cost.
 *
 * <p>Concurrency: the map is a {@link ConcurrentHashMap} so the
 * parallel chunk-processing in {@link ManifestBuilder} can update it
 * without explicit locking.
 */
public final class ChunkHashCache {

    private static final byte[] MAGIC = "SWCC".getBytes(StandardCharsets.US_ASCII);
    private static final int FORMAT_VERSION = 2;
    private static final String CACHE_FILE = "chunk-hashes.bin";
    private static final String CACHE_DIR  = ".sharedworld-cache";

    /** One cached chunk: the normalised hash + its size. We don't keep
     *  the bytes; the upload path can re-normalise on demand if needed. */
    public record Entry(String hash, int size) {}

    /** Map key: (region_path, slot_x, slot_z, slot_timestamp). Equality
     *  is value-based — same record value means cache hit. */
    public record Key(String regionPath, int x, int z, int timestamp) {
        public Key {
            Objects.requireNonNull(regionPath, "regionPath");
        }
    }

    private final ConcurrentHashMap<Key, Entry> map;

    private ChunkHashCache(ConcurrentHashMap<Key, Entry> map) {
        this.map = map;
    }

    /** Empty cache. Used by tests and by the load path when no file is
     *  present or it can't be parsed. */
    public static ChunkHashCache empty() {
        return new ChunkHashCache(new ConcurrentHashMap<>());
    }

    /** Load the cache from {@code worldRoot/.sharedworld-cache/chunk-hashes.bin}.
     *  Always returns a usable instance — missing / corrupt / truncated
     *  files quietly become an empty cache. */
    public static ChunkHashCache load(Path worldRoot) {
        Path file = worldRoot.resolve(CACHE_DIR).resolve(CACHE_FILE);
        if (!Files.isRegularFile(file)) return empty();
        try (DataInputStream in = new DataInputStream(Files.newInputStream(file))) {
            byte[] magic = in.readNBytes(4);
            if (magic.length != 4 || magic[0] != MAGIC[0] || magic[1] != MAGIC[1]
                    || magic[2] != MAGIC[2] || magic[3] != MAGIC[3]) {
                return empty();
            }
            int version = in.readInt();
            if (version != FORMAT_VERSION) return empty();
            int n = in.readInt();
            if (n < 0 || n > 10_000_000) return empty(); // sanity cap
            ConcurrentHashMap<Key, Entry> map = new ConcurrentHashMap<>(Math.max(16, n));
            HexFormat hex = HexFormat.of();
            for (int i = 0; i < n; i++) {
                int pathLen = in.readUnsignedShort();
                if (pathLen > 1024) return empty();
                byte[] pathBytes = in.readNBytes(pathLen);
                if (pathBytes.length != pathLen) return empty();
                String path = new String(pathBytes, StandardCharsets.UTF_8);
                int x = in.readUnsignedByte();
                int z = in.readUnsignedByte();
                int ts = in.readInt();
                int size = in.readInt();
                byte[] hashRaw = in.readNBytes(32);
                if (hashRaw.length != 32) return empty();
                map.put(new Key(path, x, z, ts), new Entry(hex.formatHex(hashRaw), size));
            }
            return new ChunkHashCache(map);
        } catch (IOException e) {
            return empty();
        }
    }

    /** Remove the cache file, if any. Must run before region files are
     *  replaced by a download. Throws rather than swallowing: carrying on
     *  with a stale cache could publish old chunks over newer ones. */
    public static void delete(Path worldRoot) throws IOException {
        Files.deleteIfExists(worldRoot.resolve(CACHE_DIR).resolve(CACHE_FILE));
    }

    /** @return cached entry or {@code null} if no hit. */
    public Entry lookup(Key key) {
        return map.get(key);
    }

    /** Record (or overwrite) a chunk's hash in the cache. */
    public void put(Key key, Entry entry) {
        map.put(key, entry);
    }

    public int size() { return map.size(); }

    /** Persist to {@code worldRoot/.sharedworld-cache/chunk-hashes.bin}
     *  via tmp + atomic rename. IOExceptions are logged-and-swallowed
     *  in the caller — losing the cache file is recoverable (we
     *  rebuild on next save), so don't propagate. */
    public void save(Path worldRoot) throws IOException {
        Path dir = worldRoot.resolve(CACHE_DIR);
        Files.createDirectories(dir);
        Path tmp = dir.resolve(CACHE_FILE + ".tmp." + Long.toHexString(System.nanoTime()));
        Path target = dir.resolve(CACHE_FILE);
        HexFormat hex = HexFormat.of();
        try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(tmp))) {
            out.write(MAGIC);
            out.writeInt(FORMAT_VERSION);
            out.writeInt(map.size());
            for (var e : map.entrySet()) {
                Key k = e.getKey();
                Entry v = e.getValue();
                byte[] pathBytes = k.regionPath().getBytes(StandardCharsets.UTF_8);
                if (pathBytes.length > 65535) {
                    throw new IOException("region path too long for cache: " + k.regionPath());
                }
                out.writeShort(pathBytes.length);
                out.write(pathBytes);
                out.writeByte(k.x());
                out.writeByte(k.z());
                out.writeInt(k.timestamp());
                out.writeInt(v.size());
                byte[] hashBytes;
                try {
                    hashBytes = hex.parseHex(v.hash());
                } catch (IllegalArgumentException ex) {
                    throw new IOException("bad hash in cache: " + v.hash(), ex);
                }
                if (hashBytes.length != 32) {
                    throw new IOException("hash not 32 bytes: " + v.hash());
                }
                out.write(hashBytes);
            }
        }
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicFailed) {
            // Some filesystems don't support ATOMIC_MOVE — fall back.
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
                throw e;
            }
        }
    }

    /** Convenience: catch + log instead of bubble. Caller is the
     *  manifest builder which doesn't have a logger handy. */
    public void saveQuietly(Path worldRoot, java.util.function.Consumer<String> logger) {
        try {
            save(worldRoot);
        } catch (IOException e) {
            if (logger != null) {
                logger.accept("chunk-hash cache save failed (next build will rebuild): " + e.getMessage());
            }
        } catch (UncheckedIOException e) {
            if (logger != null) {
                logger.accept("chunk-hash cache save failed: " + e.getMessage());
            }
        }
    }
}
