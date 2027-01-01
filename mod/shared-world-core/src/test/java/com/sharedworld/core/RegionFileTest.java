package com.sharedworld.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RegionFileTest {

    /** Build a synthetic .mca byte buffer with the given chunks. Matches MC's
     *  Anvil layout so we can round-trip without depending on a captured
     *  fixture file. */
    private static byte[] buildMca(List<RegionFile.ChunkSlot> slots) {
        // Mirror RegionFile.write so the test is honest about the layout.
        slots = new ArrayList<>(slots);
        slots.sort(Comparator.<RegionFile.ChunkSlot>comparingInt(s -> s.z())
                .thenComparingInt(s -> s.x()));
        int totalSectors = 2;
        int[] offsets = new int[slots.size()];
        int[] sectorCounts = new int[slots.size()];
        int cur = 2;
        for (int i = 0; i < slots.size(); i++) {
            int sz = (slots.get(i).rawPayload().length + 4095) / 4096;
            offsets[i] = cur;
            sectorCounts[i] = sz;
            cur += sz;
            totalSectors += sz;
        }
        byte[] out = new byte[totalSectors * 4096];
        for (int i = 0; i < slots.size(); i++) {
            int idx = slots.get(i).x() + slots.get(i).z() * 32;
            int lo = idx * 4;
            int so = offsets[i];
            out[lo] = (byte) ((so >> 16) & 0xff);
            out[lo + 1] = (byte) ((so >> 8) & 0xff);
            out[lo + 2] = (byte) (so & 0xff);
            out[lo + 3] = (byte) (sectorCounts[i] & 0xff);
            int tsOff = 4096 + idx * 4;
            int ts = slots.get(i).timestamp();
            out[tsOff] = (byte) ((ts >> 24) & 0xff);
            out[tsOff + 1] = (byte) ((ts >> 16) & 0xff);
            out[tsOff + 2] = (byte) ((ts >> 8) & 0xff);
            out[tsOff + 3] = (byte) (ts & 0xff);
            System.arraycopy(slots.get(i).rawPayload(), 0, out, offsets[i] * 4096,
                    slots.get(i).rawPayload().length);
        }
        return out;
    }

    private static byte[] payload(int len) {
        // Synthetic payload: [length:int32 BE][comp:1][data of N bytes].
        // length = (1 + N).
        int n = len - 5;
        if (n < 0) throw new IllegalArgumentException();
        byte[] out = new byte[len];
        int hdr = 1 + n;
        out[0] = (byte) ((hdr >> 24) & 0xff);
        out[1] = (byte) ((hdr >> 16) & 0xff);
        out[2] = (byte) ((hdr >> 8) & 0xff);
        out[3] = (byte) (hdr & 0xff);
        out[4] = 2; // zlib
        for (int i = 0; i < n; i++) out[i + 5] = (byte) (i & 0xff);
        return out;
    }

    @Test
    void readEmptyRegionReturnsEmpty(@TempDir Path tmp) throws Exception {
        // All-zero 8 KiB file = valid empty region (no slots populated).
        Path mca = tmp.resolve("region/r.0.0.mca");
        Files.createDirectories(mca.getParent());
        Files.write(mca, new byte[8192]);
        assertEquals(0, RegionFile.read(mca).size());
    }

    @Test
    void readAndWriteRoundTripPreservesChunkBytes(@TempDir Path tmp) throws Exception {
        Path mca = tmp.resolve("region/r.0.0.mca");
        Files.createDirectories(mca.getParent());
        List<RegionFile.ChunkSlot> input = List.of(
                new RegionFile.ChunkSlot(0, 0, payload(123), 1_700_000_000),
                new RegionFile.ChunkSlot(5, 0, payload(4097), 1_700_000_001),
                new RegionFile.ChunkSlot(0, 1, payload(8200), 1_700_000_002),
                new RegionFile.ChunkSlot(31, 31, payload(7), 1_700_000_003)
        );
        Files.write(mca, buildMca(input));

        List<RegionFile.ChunkSlot> read = RegionFile.read(mca);
        assertEquals(input.size(), read.size());
        // Sort both by (z,x) for comparison; read returns in slot-index order.
        var sortedIn = new ArrayList<>(input);
        sortedIn.sort(Comparator.<RegionFile.ChunkSlot>comparingInt(s -> s.z() * 32 + s.x()));
        for (int i = 0; i < read.size(); i++) {
            assertEquals(sortedIn.get(i).x(), read.get(i).x());
            assertEquals(sortedIn.get(i).z(), read.get(i).z());
            assertEquals(sortedIn.get(i).timestamp(), read.get(i).timestamp());
            assertArrayEquals(sortedIn.get(i).rawPayload(), read.get(i).rawPayload());
        }
    }

    @Test
    void writeProducesReadableMca(@TempDir Path tmp) throws Exception {
        Path mca = tmp.resolve("region/r.0.0.mca");
        List<RegionFile.ChunkSlot> input = List.of(
                new RegionFile.ChunkSlot(2, 3, payload(50), 1),
                new RegionFile.ChunkSlot(10, 15, payload(5000), 2)
        );
        RegionFile.write(mca, input);
        List<RegionFile.ChunkSlot> read = RegionFile.read(mca);
        assertEquals(2, read.size());
        // Find back by (x,z).
        boolean found23 = false, found1015 = false;
        for (var s : read) {
            if (s.x() == 2 && s.z() == 3) {
                found23 = true;
                assertArrayEquals(payload(50), s.rawPayload());
            }
            if (s.x() == 10 && s.z() == 15) {
                found1015 = true;
                assertArrayEquals(payload(5000), s.rawPayload());
            }
        }
        assertTrue(found23 && found1015);
    }

    @Test
    void writeIsDeterministic(@TempDir Path tmp) throws Exception {
        // Two writes of the same slot list produce byte-identical files —
        // dedup against unchanged chunks works only if a no-op resave produces
        // the same chunk byte slices. We can't test MC's actual behaviour
        // here, but our writer's contribution to that pipeline must be stable.
        Path a = tmp.resolve("a.mca");
        Path b = tmp.resolve("b.mca");
        List<RegionFile.ChunkSlot> input = List.of(
                new RegionFile.ChunkSlot(0, 0, payload(100), 42),
                new RegionFile.ChunkSlot(7, 7, payload(8200), 99)
        );
        RegionFile.write(a, input);
        RegionFile.write(b, input);
        assertArrayEquals(Files.readAllBytes(a), Files.readAllBytes(b));
    }

    @Test
    void isRegionPathRecognisesOverworldAndDimensions() {
        assertTrue(RegionFile.isRegionPath("region/r.0.0.mca"));
        assertTrue(RegionFile.isRegionPath("region/r.-1.2.mca"));
        assertTrue(RegionFile.isRegionPath("DIM-1/region/r.0.0.mca"));
        assertTrue(RegionFile.isRegionPath("DIM1/region/r.5.5.mca"));
        assertFalse(RegionFile.isRegionPath("level.dat"));
        assertFalse(RegionFile.isRegionPath("playerdata/abc.dat"));
        assertTrue(RegionFile.isRegionPath("entities/r.0.0.mca"));
        assertTrue(RegionFile.isRegionPath("DIM1/poi/r.0.0.mca"));
        assertFalse(RegionFile.isRegionPath("data/r.0.0.mca"));
        assertFalse(RegionFile.isRegionPath("region/notaregion.dat"));
    }
}
