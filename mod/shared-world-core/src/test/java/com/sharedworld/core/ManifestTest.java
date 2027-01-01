package com.sharedworld.core;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManifestTest {

    private static final String H_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String H_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String H_C = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";

    @Test
    void canonicalJsonHasFixedShape() {
        Map<String, ObjectRef> m = new HashMap<>();
        m.put("level.dat", new ObjectRef(H_A, 100));
        m.put("region/r.0.0.mca", new ObjectRef(H_B, 4096));

        String json = Manifest.of(m).canonicalJson();
        // Expected: keys in fixed order, entries sorted by path, no whitespace.
        String expected = "{\"format\":1,\"entries\":["
                + "{\"path\":\"level.dat\",\"hash\":\"" + H_A + "\",\"size\":100},"
                + "{\"path\":\"region/r.0.0.mca\",\"hash\":\"" + H_B + "\",\"size\":4096}"
                + "]}";
        assertEquals(expected, json);
    }

    @Test
    void hashIsDeterministicRegardlessOfInputOrder() {
        Map<String, ObjectRef> a = new HashMap<>();
        a.put("region/r.0.0.mca", new ObjectRef(H_B, 100));
        a.put("level.dat", new ObjectRef(H_A, 200));

        Map<String, ObjectRef> b = new HashMap<>();
        b.put("level.dat", new ObjectRef(H_A, 200));
        b.put("region/r.0.0.mca", new ObjectRef(H_B, 100));

        assertEquals(Manifest.of(a).hash(), Manifest.of(b).hash());
    }

    @Test
    void hashChangesWithAnyField() {
        Map<String, ObjectRef> base = new HashMap<>();
        base.put("level.dat", new ObjectRef(H_A, 100));
        String baseHash = Manifest.of(base).hash();

        Map<String, ObjectRef> diffHash = new HashMap<>(base);
        diffHash.put("level.dat", new ObjectRef(H_B, 100));
        assertNotEquals(baseHash, Manifest.of(diffHash).hash());

        Map<String, ObjectRef> diffSize = new HashMap<>(base);
        diffSize.put("level.dat", new ObjectRef(H_A, 101));
        assertNotEquals(baseHash, Manifest.of(diffSize).hash());

        Map<String, ObjectRef> diffPath = new HashMap<>(base);
        diffPath.put("level.dat_old", new ObjectRef(H_A, 100));
        assertNotEquals(baseHash, Manifest.of(diffPath).hash());
    }

    @Test
    void emptyManifestIsValidAndStable() {
        Manifest empty = Manifest.of(new HashMap<>());
        assertEquals("{\"format\":1,\"entries\":[]}", empty.canonicalJson());
        assertEquals(0, empty.totalBytes());
        // sha256 of the empty-manifest JSON.
        String expected = Hashing.hex(Hashing.sha256().digest(empty.canonicalJsonBytes()));
        assertEquals(expected, empty.hash());
    }

    @Test
    void totalBytesSumsEntries() {
        Map<String, ObjectRef> m = new HashMap<>();
        m.put("a", new ObjectRef(H_A, 10));
        m.put("b", new ObjectRef(H_B, 25));
        m.put("c", new ObjectRef(H_C, 0));
        assertEquals(35, Manifest.of(m).totalBytes());
    }

    @Test
    void distinctHashesDedupes() {
        Map<String, ObjectRef> m = new HashMap<>();
        m.put("a.dat", new ObjectRef(H_A, 100));
        m.put("b.dat", new ObjectRef(H_A, 100));   // same content, different name
        m.put("c.dat", new ObjectRef(H_B, 200));
        var distinct = Manifest.of(m).distinctHashes();
        assertEquals(2, distinct.size());
        assertTrue(distinct.contains(H_A));
        assertTrue(distinct.contains(H_B));
    }

    @Test
    void roundTripsThroughCanonicalJson() {
        Map<String, ObjectRef> m = new HashMap<>();
        m.put("level.dat", new ObjectRef(H_A, 100));
        m.put("region/r.0.0.mca", new ObjectRef(H_B, 4096));
        m.put("DIM-1/region/r.-1.-1.mca", new ObjectRef(H_C, 8192));

        Manifest original = Manifest.of(m);
        Manifest reparsed = Manifest.fromCanonicalJson(original.canonicalJson());

        assertEquals(original.canonicalJson(), reparsed.canonicalJson());
        assertEquals(original.hash(), reparsed.hash());
        assertEquals(original.entries(), reparsed.entries());
    }

    @Test
    void roundTripsEmpty() {
        Manifest empty = Manifest.of(new HashMap<>());
        Manifest reparsed = Manifest.fromCanonicalJson(empty.canonicalJson());
        assertEquals(empty.hash(), reparsed.hash());
    }

    @Test
    void escapesQuoteAndBackslashAndControlInPaths() {
        // Backslashes are rejected by ManifestPaths.validate, so test the
        // escape directly via a manually-built JSON round-trip with a quote.
        // (Actual MC paths never contain these, but the encoder/decoder must
        // be symmetric so future versions stay forward-compatible.)
        String json = "{\"format\":1,\"entries\":[{\"path\":\"weird\\\"name.dat\",\"hash\":\""
                + H_A + "\",\"size\":1}]}";
        Manifest m = Manifest.fromCanonicalJson(json);
        assertEquals("weird\"name.dat", m.entries().get(0).path());
        assertEquals(json, m.canonicalJson());
    }

    @Test
    void rejectsDuplicatePaths() {
        assertThrows(IllegalArgumentException.class, () -> new Manifest(List.of(
                new Manifest.Entry("a.dat", new ObjectRef(H_A, 1)),
                new Manifest.Entry("a.dat", new ObjectRef(H_B, 2))
        )));
    }

    @Test
    void rejectsInvalidPathAtConstruction() {
        assertThrows(IllegalArgumentException.class, () -> new Manifest.Entry(
                "../etc/passwd", new ObjectRef(H_A, 1)));
    }

    @Test
    void parserRejectsTrailingGarbage() {
        Manifest m = Manifest.of(new HashMap<>());
        assertThrows(IllegalArgumentException.class,
                () -> Manifest.fromCanonicalJson(m.canonicalJson() + " "));
    }

    @Test
    void parserRejectsUnsortedEntries() {
        String json = "{\"format\":1,\"entries\":["
                + "{\"path\":\"b\",\"hash\":\"" + H_A + "\",\"size\":1},"
                + "{\"path\":\"a\",\"hash\":\"" + H_B + "\",\"size\":1}"
                + "]}";
        assertThrows(IllegalArgumentException.class, () -> Manifest.fromCanonicalJson(json));
    }

    @Test
    void parserRejectsUnsupportedFormatVersion() {
        String json = "{\"format\":999,\"entries\":[]}";
        assertThrows(IllegalArgumentException.class, () -> Manifest.fromCanonicalJson(json));
    }

    // ----- region (chunk-aware) entries -----

    @Test
    void regionEntrySerializesAndRoundTrips() {
        var chunks = List.of(
                new Manifest.ChunkRef(0, 0, H_A, 100, 1_700_000_000),
                new Manifest.ChunkRef(1, 0, H_B, 200, 1_700_000_001),
                new Manifest.ChunkRef(0, 1, H_C, 300, 1_700_000_002)
        );
        var region = new Manifest.RegionEntry("region/r.0.0.mca", 12345, chunks);
        Manifest m = new Manifest(List.of(), List.of(region));

        String json = m.canonicalJson();
        String expected = "{\"format\":1,\"entries\":["
                + "{\"path\":\"region/r.0.0.mca\",\"kind\":\"region\",\"size\":12345,\"chunks\":["
                + "{\"x\":0,\"z\":0,\"h\":\"" + H_A + "\",\"s\":100,\"t\":1700000000},"
                + "{\"x\":1,\"z\":0,\"h\":\"" + H_B + "\",\"s\":200,\"t\":1700000001},"
                + "{\"x\":0,\"z\":1,\"h\":\"" + H_C + "\",\"s\":300,\"t\":1700000002}"
                + "]}"
                + "]}";
        assertEquals(expected, json);

        Manifest reparsed = Manifest.fromCanonicalJson(json);
        assertEquals(1, reparsed.regions().size());
        assertEquals(0, reparsed.entries().size());
        assertEquals(m.hash(), reparsed.hash());
        assertEquals(m.canonicalJson(), reparsed.canonicalJson());
    }

    @Test
    void manifestMergesFilesAndRegionsByPath() {
        var file = new Manifest.Entry("level.dat", new ObjectRef(H_A, 64));
        var region = new Manifest.RegionEntry("region/r.0.0.mca", 8192, List.of(
                new Manifest.ChunkRef(0, 0, H_B, 50, 0)));
        Manifest m = new Manifest(List.of(file), List.of(region));
        String json = m.canonicalJson();
        // level.dat sorts before region/... so file entry should come first.
        assertTrue(json.indexOf("level.dat") < json.indexOf("region/r.0.0.mca"));
        // Round trip survives both entry kinds.
        Manifest reparsed = Manifest.fromCanonicalJson(json);
        assertEquals(1, reparsed.entries().size());
        assertEquals(1, reparsed.regions().size());
        assertEquals(m.hash(), reparsed.hash());
    }

    @Test
    void distinctHashesSpansFilesAndChunks() {
        var file = new Manifest.Entry("level.dat", new ObjectRef(H_A, 64));
        var region = new Manifest.RegionEntry("region/r.0.0.mca", 8192, List.of(
                new Manifest.ChunkRef(0, 0, H_B, 50, 0),
                new Manifest.ChunkRef(1, 0, H_C, 60, 0)
        ));
        Manifest m = new Manifest(List.of(file), List.of(region));
        var distinct = m.distinctHashes();
        assertEquals(3, distinct.size());
        assertTrue(distinct.contains(H_A));
        assertTrue(distinct.contains(H_B));
        assertTrue(distinct.contains(H_C));
    }

    @Test
    void totalEntryCountSumsFilesAndRegions() {
        var file = new Manifest.Entry("level.dat", new ObjectRef(H_A, 64));
        var region = new Manifest.RegionEntry("region/r.0.0.mca", 8192, List.of(
                new Manifest.ChunkRef(0, 0, H_B, 50, 0)));
        Manifest m = new Manifest(List.of(file), List.of(region));
        assertEquals(2, m.totalEntryCount());
        // totalBytes counts region's assembled size, not chunks individually.
        assertEquals(64 + 8192, m.totalBytes());
    }

    @Test
    void duplicatePathAcrossFilesAndRegionsRejected() {
        var file = new Manifest.Entry("region/r.0.0.mca", new ObjectRef(H_A, 1));
        var region = new Manifest.RegionEntry("region/r.0.0.mca", 8192, List.of(
                new Manifest.ChunkRef(0, 0, H_B, 50, 0)));
        assertThrows(IllegalArgumentException.class,
                () -> new Manifest(List.of(file), List.of(region)));
    }

    @Test
    void regionRejectsUnsortedChunks() {
        assertThrows(IllegalArgumentException.class, () -> new Manifest.RegionEntry(
                "region/r.0.0.mca", 8192, List.of(
                        new Manifest.ChunkRef(1, 0, H_A, 1, 0),
                        new Manifest.ChunkRef(0, 0, H_B, 1, 0)
                )));
    }

    @Test
    void chunkRefRejectsOutOfRangeCoords() {
        assertThrows(IllegalArgumentException.class,
                () -> new Manifest.ChunkRef(32, 0, H_A, 1, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new Manifest.ChunkRef(0, -1, H_A, 1, 0));
    }
}
