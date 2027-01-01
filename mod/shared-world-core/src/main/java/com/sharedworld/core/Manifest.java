package com.sharedworld.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Manifest of a world. The identity of the manifest is
 * {@code sha256(canonicalJsonBytes())}; the wire-format JSON is the canonical
 * form, so what the client uploads is byte-identical to what the server hashes.
 *
 * <p>Two entry kinds:
 * <ul>
 *   <li><b>File entries</b> — {@code {path, hash, size}}. One file → one
 *       content-addressed object. Used for everything except region files.</li>
 *   <li><b>Region entries</b> — {@code {path, kind:"region", size, chunks:[…]}}.
 *       A {@code .mca} region file is decomposed into up to 1024 chunk objects;
 *       the entry lists each chunk's hash and metadata. Used so a single-block
 *       edit only re-uploads the one chunk that actually changed.</li>
 * </ul>
 *
 * <p>Canonicalization rules (must stay stable across clients and time):
 * <ul>
 *   <li>Entries (both kinds) merged and sorted together by {@code path},
 *       byte-wise ascending.</li>
 *   <li>JSON has no whitespace; key order fixed per shape.</li>
 *   <li>File-entry JSON is unchanged from format v1, so manifests containing
 *       only file entries hash identically to the pre-chunking format.</li>
 *   <li>Chunks inside a region entry are listed in {@code (z * 32 + x)} order
 *       (i.e. slot index) and use short keys {@code h/s/t} to keep the wire
 *       compact — manifests with chunks are big, and the Pi parses one on
 *       every commit.</li>
 *   <li>Strings escape only what JSON requires: {@code "}, {@code \\}, and
 *       control chars below 0x20 as a six-char unicode escape.</li>
 * </ul>
 */
public record Manifest(List<Entry> entries, List<RegionEntry> regions) {

    public static final int FORMAT_VERSION = 1;

    /** Plain file entry — one path, one content-addressed object. */
    public record Entry(String path, ObjectRef ref) {
        public Entry {
            String why = ManifestPaths.validate(path);
            if (why != null) throw new IllegalArgumentException("invalid path '" + path + "': " + why);
            if (ref == null) throw new IllegalArgumentException("ref must not be null");
        }

        public String hash() { return ref.hash(); }
        public long size() { return ref.size(); }
    }

    /** A region-file entry. {@code size} is the assembled .mca file size in
     *  bytes (used for progress and validation). {@code chunks} lists every
     *  populated chunk slot, sorted by {@code (z*32 + x)}. */
    public record RegionEntry(String path, long size, List<ChunkRef> chunks) {
        public RegionEntry {
            String why = ManifestPaths.validate(path);
            if (why != null) throw new IllegalArgumentException("invalid path '" + path + "': " + why);
            if (size < 0) throw new IllegalArgumentException("size must be >= 0");
            if (chunks == null) throw new IllegalArgumentException("chunks must not be null");
            chunks = List.copyOf(chunks);
            int prev = -1;
            for (int i = 0; i < chunks.size(); i++) {
                ChunkRef c = chunks.get(i);
                int idx = c.z() * 32 + c.x();
                if (idx <= prev) {
                    throw new IllegalArgumentException(
                            "chunks not sorted by (z,x) at index " + i);
                }
                prev = idx;
            }
        }
    }

    /** One chunk inside a region entry. {@code hash} is the sha256 of the
     *  raw on-disk chunk block bytes (length-prefix + compression byte +
     *  compressed NBT). {@code timestamp} is the region header's per-slot
     *  timestamp; stored here so timestamp churn doesn't break dedup. */
    public record ChunkRef(int x, int z, String hash, long size, int timestamp) {
        public ChunkRef {
            if (x < 0 || x >= 32) throw new IllegalArgumentException("x out of range: " + x);
            if (z < 0 || z >= 32) throw new IllegalArgumentException("z out of range: " + z);
            if (hash == null || hash.length() != 64) {
                throw new IllegalArgumentException("hash must be 64-char sha256 hex: " + hash);
            }
            for (int i = 0; i < 64; i++) {
                char c = hash.charAt(i);
                boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
                if (!ok) throw new IllegalArgumentException("hash has non-hex char at " + i);
            }
            if (size < 0) throw new IllegalArgumentException("size must be >= 0");
        }
    }

    /** Files-only convenience constructor — kept so existing call sites that
     *  build a Manifest from a list of file entries continue to compile. */
    public Manifest(List<Entry> entries) {
        this(entries, List.of());
    }

    public Manifest {
        if (entries == null) entries = List.of();
        if (regions == null) regions = List.of();
        var entriesCopy = new ArrayList<>(entries);
        entriesCopy.sort(Comparator.comparing(Entry::path));
        var regionsCopy = new ArrayList<>(regions);
        regionsCopy.sort(Comparator.comparing(RegionEntry::path));
        Set<String> seen = new HashSet<>();
        for (Entry e : entriesCopy) {
            if (!seen.add(e.path())) {
                throw new IllegalArgumentException("duplicate path: " + e.path());
            }
        }
        for (RegionEntry r : regionsCopy) {
            if (!seen.add(r.path())) {
                throw new IllegalArgumentException("duplicate path: " + r.path());
            }
        }
        entries = List.copyOf(entriesCopy);
        regions = List.copyOf(regionsCopy);
    }

    /** Build a files-only manifest from a path -> ObjectRef map. Kept for
     *  callers that don't deal with regions (most tests, simple uploads). */
    public static Manifest of(Map<String, ObjectRef> entries) {
        return of(entries, List.of());
    }

    /** Build a manifest from a path -> ObjectRef map plus a list of region
     *  entries. The region paths and file paths must not overlap. */
    public static Manifest of(Map<String, ObjectRef> entries, List<RegionEntry> regions) {
        var sorted = new TreeMap<>(entries);
        var list = new ArrayList<Entry>(sorted.size());
        for (var e : sorted.entrySet()) list.add(new Entry(e.getKey(), e.getValue()));
        return new Manifest(list, regions == null ? List.of() : regions);
    }

    /** Total number of top-level entries across both file and region kinds.
     *  What you'd want for an "N entries in manifest" log line. */
    public int totalEntryCount() {
        return entries.size() + regions.size();
    }

    /** Sum of file sizes (file entries) and assembled .mca sizes (region
     *  entries). Approximates the world's on-disk footprint. */
    public long totalBytes() {
        long total = 0;
        for (var e : entries) total += e.size();
        for (var r : regions) total += r.size();
        return total;
    }

    /** Distinct content hashes referenced by this manifest, file entries
     *  and chunk refs together, in canonical-merge order. */
    public List<String> distinctHashes() {
        var seen = new LinkedHashMap<String, Boolean>();
        forEachInPathOrder(
                e -> seen.putIfAbsent(e.hash(), Boolean.TRUE),
                r -> { for (ChunkRef c : r.chunks()) seen.putIfAbsent(c.hash(), Boolean.TRUE); }
        );
        return List.copyOf(seen.keySet());
    }

    /** sha256 hex of {@link #canonicalJsonBytes()}. This IS the manifest's identity. */
    public String hash() {
        var digest = Hashing.sha256();
        digest.update(canonicalJsonBytes());
        return Hashing.hex(digest.digest());
    }

    public byte[] canonicalJsonBytes() {
        return canonicalJson().getBytes(StandardCharsets.UTF_8);
    }

    public String canonicalJson() {
        var sb = new StringBuilder(64 + (entries.size() + regions.size()) * 128);
        sb.append("{\"format\":").append(FORMAT_VERSION).append(",\"entries\":[");
        final boolean[] first = {true};
        forEachInPathOrder(
                e -> {
                    if (!first[0]) sb.append(',');
                    first[0] = false;
                    sb.append("{\"path\":\"");
                    escape(sb, e.path());
                    sb.append("\",\"hash\":\"").append(e.hash())
                      .append("\",\"size\":").append(e.size()).append('}');
                },
                r -> {
                    if (!first[0]) sb.append(',');
                    first[0] = false;
                    sb.append("{\"path\":\"");
                    escape(sb, r.path());
                    sb.append("\",\"kind\":\"region\",\"size\":").append(r.size())
                      .append(",\"chunks\":[");
                    var cs = r.chunks();
                    for (int j = 0; j < cs.size(); j++) {
                        if (j > 0) sb.append(',');
                        ChunkRef c = cs.get(j);
                        sb.append("{\"x\":").append(c.x())
                          .append(",\"z\":").append(c.z())
                          .append(",\"h\":\"").append(c.hash())
                          .append("\",\"s\":").append(c.size())
                          .append(",\"t\":").append(c.timestamp())
                          .append('}');
                    }
                    sb.append("]}");
                }
        );
        sb.append("]}");
        return sb.toString();
    }

    /**
     * What turns {@code base} into this manifest, as JSON for
     * {@code POST /api/manifests/_changes}. A changed region file lists only
     * its changed chunks, and the slots of chunks that are gone.
     */
    String changesSince(Manifest base) {
        Map<String, Entry> oldFiles = new HashMap<>();
        for (Entry e : base.entries) oldFiles.put(e.path(), e);
        Map<String, RegionEntry> oldRegions = new HashMap<>();
        for (RegionEntry r : base.regions) oldRegions.put(r.path(), r);

        var changed = new JsonArray();
        for (Entry e : entries) {
            if (e.equals(oldFiles.remove(e.path()))) continue;
            oldRegions.remove(e.path());
            var json = new JsonObject();
            json.addProperty("path", e.path());
            json.addProperty("hash", e.hash());
            json.addProperty("size", e.size());
            changed.add(json);
        }
        for (RegionEntry r : regions) {
            oldFiles.remove(r.path());
            RegionEntry old = oldRegions.remove(r.path());
            if (r.equals(old)) continue;
            Map<Integer, ChunkRef> oldChunks = new TreeMap<>();
            if (old != null) {
                for (ChunkRef c : old.chunks()) oldChunks.put(RegionFile.slotIndex(c.x(), c.z()), c);
            }
            var chunks = new JsonArray();
            for (ChunkRef c : r.chunks()) {
                if (c.equals(oldChunks.remove(RegionFile.slotIndex(c.x(), c.z())))) continue;
                var json = new JsonObject();
                json.addProperty("x", c.x());
                json.addProperty("z", c.z());
                json.addProperty("h", c.hash());
                json.addProperty("s", c.size());
                json.addProperty("t", c.timestamp());
                chunks.add(json);
            }
            var gone = new JsonArray();
            oldChunks.keySet().forEach(gone::add);
            var json = new JsonObject();
            json.addProperty("path", r.path());
            json.addProperty("kind", "region");
            json.addProperty("size", r.size());
            json.add("chunks", chunks);
            json.add("gone", gone);
            changed.add(json);
        }
        var removed = new JsonArray();
        oldFiles.keySet().forEach(removed::add);
        oldRegions.keySet().forEach(removed::add);

        var changes = new JsonObject();
        changes.addProperty("base", base.hash());
        changes.addProperty("hash", hash());
        changes.add("entries", changed);
        changes.add("removed", removed);
        return changes.toString();
    }

    /** Merge-iterate file entries + region entries by path order. Both
     *  underlying lists are already sorted by path. */
    private void forEachInPathOrder(java.util.function.Consumer<Entry> fileSink,
                                    java.util.function.Consumer<RegionEntry> regionSink) {
        int ei = 0, ri = 0;
        while (ei < entries.size() && ri < regions.size()) {
            if (entries.get(ei).path().compareTo(regions.get(ri).path()) < 0) {
                fileSink.accept(entries.get(ei++));
            } else {
                regionSink.accept(regions.get(ri++));
            }
        }
        while (ei < entries.size()) fileSink.accept(entries.get(ei++));
        while (ri < regions.size()) regionSink.accept(regions.get(ri++));
    }

    private static void escape(StringBuilder sb, String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"'  -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
    }

    /** Parse the canonical JSON. Strict — accepts only the exact shapes this
     *  class emits, with entries already in canonical sort order. */
    public static Manifest fromCanonicalJson(String json) {
        var p = new MiniJsonParser(json);
        p.expect('{');
        p.expectKey("format");
        long format = p.readLong();
        if (format != FORMAT_VERSION) {
            throw new IllegalArgumentException("unsupported manifest format: " + format);
        }
        p.expect(',');
        p.expectKey("entries");
        p.expect('[');
        var files = new ArrayList<Entry>();
        var regs = new ArrayList<RegionEntry>();
        String lastPath = null;
        if (p.peek() != ']') {
            while (true) {
                p.expect('{');
                p.expectKey("path");
                String path = p.readString();
                if (lastPath != null && path.compareTo(lastPath) <= 0) {
                    throw new IllegalArgumentException("entries not in canonical sort order at " + path);
                }
                lastPath = path;
                p.expect(',');
                // Discriminate file vs region by reading the next key name.
                String key = p.readKeyName();
                if (key.equals("hash")) {
                    String hash = p.readString();
                    p.expect(',');
                    p.expectKey("size");
                    long size = p.readLong();
                    p.expect('}');
                    files.add(new Entry(path, new ObjectRef(hash, size)));
                } else if (key.equals("kind")) {
                    String kind = p.readString();
                    if (!"region".equals(kind)) {
                        throw new IllegalArgumentException("unknown entry kind: " + kind);
                    }
                    p.expect(',');
                    p.expectKey("size");
                    long size = p.readLong();
                    p.expect(',');
                    p.expectKey("chunks");
                    p.expect('[');
                    var chunks = new ArrayList<ChunkRef>();
                    if (p.peek() != ']') {
                        while (true) {
                            p.expect('{');
                            p.expectKey("x"); int x = (int) p.readLong();
                            p.expect(','); p.expectKey("z"); int z = (int) p.readLong();
                            p.expect(','); p.expectKey("h"); String chash = p.readString();
                            p.expect(','); p.expectKey("s"); long csize = p.readLong();
                            p.expect(','); p.expectKey("t"); int ts = (int) p.readLong();
                            p.expect('}');
                            chunks.add(new ChunkRef(x, z, chash, csize, ts));
                            if (p.peek() == ',') { p.expect(','); continue; }
                            break;
                        }
                    }
                    p.expect(']');
                    p.expect('}');
                    regs.add(new RegionEntry(path, size, chunks));
                } else {
                    throw new IllegalArgumentException("unknown entry key after path: " + key);
                }
                if (p.peek() == ',') { p.expect(','); continue; }
                break;
            }
        }
        p.expect(']');
        p.expect('}');
        p.expectEnd();
        return new Manifest(files, regs);
    }

    /** Tiny single-pass parser. Only accepts the exact subset this class
     *  emits; refuses whitespace and unsupported escapes. */
    private static final class MiniJsonParser {
        private final String s;
        private int i = 0;
        MiniJsonParser(String s) { this.s = s; }

        char peek() {
            if (i >= s.length()) throw new IllegalArgumentException("unexpected end of input at " + i);
            return s.charAt(i);
        }
        void expect(char c) {
            if (i >= s.length() || s.charAt(i) != c) {
                throw new IllegalArgumentException("expected '" + c + "' at " + i);
            }
            i++;
        }
        void expectKey(String key) {
            expect('"');
            for (int k = 0; k < key.length(); k++) expect(key.charAt(k));
            expect('"');
            expect(':');
        }
        /** Read and return the JSON key name at the cursor (consumes the colon). */
        String readKeyName() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (peek() != '"') sb.append(s.charAt(i++));
            expect('"');
            expect(':');
            return sb.toString();
        }
        String readString() {
            expect('"');
            var sb = new StringBuilder();
            while (true) {
                if (i >= s.length()) throw new IllegalArgumentException("unterminated string");
                char c = s.charAt(i++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    char e = s.charAt(i++);
                    if (e == '"') sb.append('"');
                    else if (e == '\\') sb.append('\\');
                    else if (e == 'u') {
                        int cp = Integer.parseInt(s.substring(i, i + 4), 16);
                        i += 4;
                        sb.append((char) cp);
                    } else throw new IllegalArgumentException("unsupported escape \\" + e);
                } else {
                    sb.append(c);
                }
            }
        }
        long readLong() {
            int start = i;
            if (i < s.length() && s.charAt(i) == '-') i++;
            while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
            if (start == i) throw new IllegalArgumentException("expected number at " + start);
            return Long.parseLong(s.substring(start, i));
        }
        void expectEnd() {
            if (i != s.length()) throw new IllegalArgumentException("trailing data at " + i);
        }
    }
}
