package com.sharedworld.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Read/write helpers for Minecraft's Anvil {@code .mca} region file format.
 *
 * <p>Each region file holds up to 32×32 = 1024 chunks. The first 8 KiB is a
 * header (4 KiB location table + 4 KiB timestamp table); chunk payloads
 * follow, each padded to a 4 KiB sector boundary.
 *
 * <p>This class only needs to read raw chunk payloads (length-prefixed
 * compressed NBT) — never to interpret them. We hash the payload bytes
 * verbatim, which dedupes against future saves provided Minecraft re-emits
 * byte-identical compressed bytes for an unchanged chunk (true in practice
 * on 1.21.1).
 *
 * <p>Oversized chunks (location entry {@code length=0} marking an external
 * {@code c.x.z.mcc} sidecar) are not currently supported — {@link #read}
 * throws on them so the caller can fall back to whole-file upload.
 */
public final class RegionFile {

    public static final int SECTOR_BYTES = 4096;
    public static final int CHUNKS_PER_REGION = 1024;
    private static final int HEADER_SECTORS = 2;

    /**
     * One chunk slot inside a region file.
     *
     * @param x local chunk X within the region (0..31)
     * @param z local chunk Z within the region (0..31)
     * @param rawPayload the on-disk bytes of the chunk block as they appear
     *                   inside the .mca file: {@code [length:int32 BE]
     *                   [compression-type:int8] [compressed-NBT-bytes]}. Hashing
     *                   these bytes gives chunk content identity.
     * @param timestamp the last-modified value the region header carries for
     *                  this slot (seconds since epoch); kept in the manifest
     *                  rather than in the payload so timestamp churn doesn't
     *                  break dedup
     */
    public record ChunkSlot(int x, int z, byte[] rawPayload, int timestamp) {
        public ChunkSlot {
            if (x < 0 || x >= 32) throw new IllegalArgumentException("x out of range: " + x);
            if (z < 0 || z >= 32) throw new IllegalArgumentException("z out of range: " + z);
            if (rawPayload == null) throw new IllegalArgumentException("rawPayload null");
            if (rawPayload.length < 5) {
                throw new IllegalArgumentException("rawPayload too short: " + rawPayload.length);
            }
        }
    }

    private RegionFile() {}

    /** Read all non-empty chunk slots from a region file. */
    public static List<ChunkSlot> read(Path mca) throws IOException {
        byte[] all = Files.readAllBytes(mca);
        if (all.length < SECTOR_BYTES * HEADER_SECTORS) {
            return List.of();
        }
        List<ChunkSlot> out = new ArrayList<>();
        for (int idx = 0; idx < CHUNKS_PER_REGION; idx++) {
            int locOffset = idx * 4;
            int b0 = all[locOffset] & 0xff;
            int b1 = all[locOffset + 1] & 0xff;
            int b2 = all[locOffset + 2] & 0xff;
            int sectorCount = all[locOffset + 3] & 0xff;
            int sectorOffset = (b0 << 16) | (b1 << 8) | b2;
            if (sectorOffset == 0 || sectorCount == 0) continue;

            int byteOffset = sectorOffset * SECTOR_BYTES;
            if (byteOffset + 4 > all.length) {
                throw new IOException("region " + mca.getFileName()
                        + " slot " + idx + " offset beyond file");
            }
            int length = ((all[byteOffset] & 0xff) << 24)
                       | ((all[byteOffset + 1] & 0xff) << 16)
                       | ((all[byteOffset + 2] & 0xff) << 8)
                       | (all[byteOffset + 3] & 0xff);
            if (length <= 0) {
                throw new IOException("region " + mca.getFileName()
                        + " slot " + idx + " has length=" + length
                        + " (external .mcc chunks not supported)");
            }
            int totalBlockBytes = 4 + length;
            if (byteOffset + totalBlockBytes > all.length) {
                throw new IOException("region " + mca.getFileName()
                        + " slot " + idx + " block extends beyond file");
            }
            byte[] payload = new byte[totalBlockBytes];
            System.arraycopy(all, byteOffset, payload, 0, totalBlockBytes);

            int tsOffset = SECTOR_BYTES + idx * 4;
            int timestamp = ((all[tsOffset] & 0xff) << 24)
                          | ((all[tsOffset + 1] & 0xff) << 16)
                          | ((all[tsOffset + 2] & 0xff) << 8)
                          | (all[tsOffset + 3] & 0xff);

            int x = idx & 0x1f;
            int z = (idx >> 5) & 0x1f;
            out.add(new ChunkSlot(x, z, payload, timestamp));
        }
        return out;
    }

    /** Rebuild a valid .mca on disk from chunk slots. Slots are placed in
     *  (z, x) order from sector 2 onwards; the file is sector-aligned.
     *  Writes via a sibling tmp file + atomic rename. */
    public static void write(Path mca, List<ChunkSlot> slots) throws IOException {
        List<ChunkSlot> sorted = new ArrayList<>(slots);
        sorted.sort(Comparator.<ChunkSlot>comparingInt(ChunkSlot::z)
                .thenComparingInt(ChunkSlot::x));

        byte[] locTable = new byte[SECTOR_BYTES];
        byte[] tsTable = new byte[SECTOR_BYTES];

        record Placement(ChunkSlot slot, int sectorOffset, int sectorCount) {}
        List<Placement> placements = new ArrayList<>(sorted.size());

        int curSector = HEADER_SECTORS;
        int totalSectors = HEADER_SECTORS;
        for (ChunkSlot s : sorted) {
            int payloadLen = s.rawPayload().length;
            int sectors = (payloadLen + SECTOR_BYTES - 1) / SECTOR_BYTES;
            if (sectors > 255) {
                throw new IOException("chunk too large for header (>1 MiB) at "
                        + s.x() + "," + s.z());
            }
            placements.add(new Placement(s, curSector, sectors));
            curSector += sectors;
            totalSectors += sectors;
        }

        byte[] result = new byte[totalSectors * SECTOR_BYTES];

        for (Placement p : placements) {
            int idx = p.slot().x() + p.slot().z() * 32;
            int locOff = idx * 4;
            int so = p.sectorOffset();
            locTable[locOff]     = (byte) ((so >> 16) & 0xff);
            locTable[locOff + 1] = (byte) ((so >> 8) & 0xff);
            locTable[locOff + 2] = (byte) (so & 0xff);
            locTable[locOff + 3] = (byte) (p.sectorCount() & 0xff);

            int tsOff = idx * 4;
            int ts = p.slot().timestamp();
            tsTable[tsOff]     = (byte) ((ts >> 24) & 0xff);
            tsTable[tsOff + 1] = (byte) ((ts >> 16) & 0xff);
            tsTable[tsOff + 2] = (byte) ((ts >> 8) & 0xff);
            tsTable[tsOff + 3] = (byte) (ts & 0xff);

            int byteOff = p.sectorOffset() * SECTOR_BYTES;
            System.arraycopy(p.slot().rawPayload(), 0, result, byteOff, p.slot().rawPayload().length);
        }

        System.arraycopy(locTable, 0, result, 0, SECTOR_BYTES);
        System.arraycopy(tsTable, 0, result, SECTOR_BYTES, SECTOR_BYTES);

        Files.createDirectories(mca.getParent());
        Path tmp = mca.resolveSibling(mca.getFileName().toString()
                + ".sw-tmp." + Long.toHexString(System.nanoTime()));
        Files.write(tmp, result);
        try {
            Files.move(tmp, mca, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            throw e;
        }
    }

    /** True if {@code rel} looks like a Minecraft region file
     *  (either {@code region/r.X.Z.mca} at the world root or
     *  {@code DIM<N>/region/r.X.Z.mca} for a non-overworld dimension). */
    public static boolean isRegionPath(String rel) {
        String p = rel.replace('\\', '/');
        if (!p.endsWith(".mca")) return false;
        int slash = p.lastIndexOf('/');
        if (slash < 0) return false;
        String name = p.substring(slash + 1);
        if (!name.startsWith("r.")) return false;
        String dir = p.substring(0, slash);
        return dir.equals("region") || dir.endsWith("/region");
    }
}
