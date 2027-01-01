package com.sharedworld.core;

import java.io.Closeable;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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

    /** Read all non-empty chunk slots from a region file at once. A full
     *  region can be tens of megabytes; use {@link Reader} to go through one
     *  chunk at a time. */
    public static List<ChunkSlot> read(Path mca) throws IOException {
        List<ChunkSlot> out = new ArrayList<>();
        try (Reader reader = new Reader(mca)) {
            for (Slot s : reader.slots()) {
                out.add(new ChunkSlot(s.x(), s.z(), reader.read(s), s.timestamp()));
            }
        }
        return out;
    }

    /** Rebuild a valid .mca on disk from chunk slots, through a sibling tmp
     *  file and an atomic rename. */
    public static void write(Path mca, List<ChunkSlot> slots) throws IOException {
        Files.createDirectories(mca.getParent());
        Path tmp = mca.resolveSibling(mca.getFileName().toString()
                + ".sw-tmp." + Long.toHexString(System.nanoTime()));
        try {
            List<NewSlot> sizes = new ArrayList<>(slots.size());
            Map<Integer, byte[]> payloads = new HashMap<>();
            for (ChunkSlot s : slots) {
                sizes.add(new NewSlot(s.x(), s.z(), s.rawPayload().length, s.timestamp()));
                payloads.put(slotIndex(s.x(), s.z()), s.rawPayload());
            }
            Writer.create(tmp, sizes).put(payloads);
            Files.move(tmp, mca, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            throw e;
        }
    }

    public static int slotIndex(int x, int z) {
        return z * 32 + x;
    }

    /** Where a chunk is inside an existing region file. */
    public record Slot(int x, int z, int timestamp, long offset, int sectors) {
        public int index() {
            return slotIndex(x, z);
        }
    }

    /** Reads single chunks out of a region file. Safe to share between threads. */
    public static final class Reader implements Closeable {
        private final Path mca;
        private final FileChannel file;
        private final List<Slot> slots = new ArrayList<>();

        public Reader(Path mca) throws IOException {
            this.mca = mca;
            this.file = FileChannel.open(mca, StandardOpenOption.READ);
            try {
                if (file.size() < SECTOR_BYTES * HEADER_SECTORS) return;
                ByteBuffer header = readAt(0, SECTOR_BYTES * HEADER_SECTORS);
                for (int i = 0; i < CHUNKS_PER_REGION; i++) {
                    int location = header.getInt(i * 4);
                    int sectorOffset = location >>> 8;
                    int sectorCount = location & 0xff;
                    if (sectorOffset == 0 || sectorCount == 0) continue;
                    slots.add(new Slot(i & 0x1f, i >> 5, header.getInt(SECTOR_BYTES + i * 4),
                            (long) sectorOffset * SECTOR_BYTES, sectorCount));
                }
            } catch (IOException | RuntimeException e) {
                file.close();
                throw e;
            }
        }

        /** All populated slots, in {@link #slotIndex} order. */
        public List<Slot> slots() {
            return slots;
        }

        /** The chunk block as described in {@link ChunkSlot#rawPayload}. */
        public byte[] read(Slot slot) throws IOException {
            long left = file.size() - slot.offset();
            if (left < 4) throw broken(slot, "offset beyond file");
            ByteBuffer sectors = readAt(slot.offset(),
                    (int) Math.min(left, (long) slot.sectors() * SECTOR_BYTES));
            int length = sectors.getInt(0);
            if (length <= 0) {
                throw broken(slot, "has length=" + length + " (external .mcc chunks not supported)");
            }
            long total = 4L + length;
            if (total > left) throw broken(slot, "block extends beyond file");
            if (total > sectors.limit()) sectors = readAt(slot.offset(), (int) total);
            return Arrays.copyOf(sectors.array(), (int) total);
        }

        private IOException broken(Slot slot, String why) {
            return new IOException("region " + mca.getFileName() + " slot " + slot.index() + " " + why);
        }

        private ByteBuffer readAt(long offset, int length) throws IOException {
            ByteBuffer buffer = ByteBuffer.allocate(length);
            while (buffer.hasRemaining()) {
                if (file.read(buffer, offset + buffer.position()) < 0) {
                    throw new IOException("region " + mca.getFileName() + " is cut short");
                }
            }
            return buffer.flip();
        }

        @Override
        public void close() throws IOException {
            file.close();
        }
    }

    /** A chunk that will be written to a new region file. */
    public record NewSlot(int x, int z, int length, int timestamp) {}

    /**
     * Builds a region file from chunks that arrive in any order, without
     * holding them in memory. The sizes are needed up front, because they
     * decide where each chunk goes: in (z, x) order from sector 2 onwards.
     * Safe to share between threads.
     */
    public static final class Writer {
        private record Place(long offset, int length) {}

        private final Path file;
        private final Map<Integer, Place> places = new HashMap<>();

        private Writer(Path file) {
            this.file = file;
        }

        /** Create {@code file} with a complete header and room for every chunk. */
        public static Writer create(Path file, List<NewSlot> slots) throws IOException {
            List<NewSlot> sorted = new ArrayList<>(slots);
            sorted.sort(Comparator.comparingInt(s -> slotIndex(s.x(), s.z())));
            Writer writer = new Writer(file);
            ByteBuffer header = ByteBuffer.allocate(SECTOR_BYTES * HEADER_SECTORS);
            int sector = HEADER_SECTORS;
            for (NewSlot s : sorted) {
                int sectors = (s.length() + SECTOR_BYTES - 1) / SECTOR_BYTES;
                if (sectors > 255) {
                    throw new IOException("chunk too large for header (>1 MiB) at "
                            + s.x() + "," + s.z());
                }
                int index = slotIndex(s.x(), s.z());
                header.putInt(index * 4, sector << 8 | sectors);
                header.putInt(SECTOR_BYTES + index * 4, s.timestamp());
                writer.places.put(index, new Place((long) sector * SECTOR_BYTES, s.length()));
                sector += sectors;
            }
            try (RandomAccessFile out = new RandomAccessFile(file.toFile(), "rw")) {
                out.setLength(0);
                out.write(header.array());
                out.setLength((long) sector * SECTOR_BYTES);
            }
            return writer;
        }

        /** Fill in some chunks, keyed by {@link #slotIndex}. */
        public void put(Map<Integer, byte[]> payloads) throws IOException {
            try (FileChannel out = FileChannel.open(file, StandardOpenOption.WRITE)) {
                for (var e : payloads.entrySet()) {
                    Place place = places.get(e.getKey());
                    if (place == null || place.length() != e.getValue().length) {
                        throw new IOException("chunk " + e.getKey() + " has an unexpected size");
                    }
                    ByteBuffer payload = ByteBuffer.wrap(e.getValue());
                    while (payload.hasRemaining()) {
                        out.write(payload, place.offset() + payload.position());
                    }
                }
            }
        }
    }

    /** True if {@code rel} is a file of chunks: blocks ({@code region/}), mobs
     *  and dropped items ({@code entities/}) or villager sites ({@code poi/}),
     *  for any dimension. */
    public static boolean isRegionPath(String rel) {
        String p = rel.replace('\\', '/');
        if (!p.endsWith(".mca")) return false;
        int slash = p.lastIndexOf('/');
        if (slash < 0) return false;
        String name = p.substring(slash + 1);
        if (!name.startsWith("r.")) return false;
        String dir = p.substring(0, slash);
        String kind = dir.substring(dir.lastIndexOf('/') + 1);
        return kind.equals("region") || kind.equals("entities") || kind.equals("poi");
    }
}
