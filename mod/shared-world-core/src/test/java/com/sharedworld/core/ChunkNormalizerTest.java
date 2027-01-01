package com.sharedworld.core;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.DeflaterOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ChunkNormalizerTest {

    /** Hand-construct a minimal chunk NBT payload that looks like Minecraft's
     *  region-chunk format: a root TAG_Compound holding {@code LastUpdate} and
     *  {@code InhabitedTime} TAG_Long fields plus an arbitrary string for ballast.
     *  Wrap it in the .mca per-chunk framing: {@code [length:int32][comp:1][zlib-data]}. */
    private static byte[] buildChunkPayload(long lastUpdate, long inhabitedTime,
                                            String ballast) throws IOException {
        ByteArrayOutputStream nbt = new ByteArrayOutputStream();
        // Root TAG_Compound, name "Level"
        nbt.write(10);                 // TAG_Compound
        writeShort(nbt, 5);
        nbt.write("Level".getBytes(StandardCharsets.UTF_8));

        // TAG_Long "LastUpdate"
        nbt.write(4);
        writeShort(nbt, "LastUpdate".length());
        nbt.write("LastUpdate".getBytes(StandardCharsets.UTF_8));
        writeLong(nbt, lastUpdate);

        // TAG_Long "InhabitedTime"
        nbt.write(4);
        writeShort(nbt, "InhabitedTime".length());
        nbt.write("InhabitedTime".getBytes(StandardCharsets.UTF_8));
        writeLong(nbt, inhabitedTime);

        // TAG_String "tag" = ballast (so the payload isn't trivially small)
        nbt.write(8);
        writeShort(nbt, 3);
        nbt.write("tag".getBytes(StandardCharsets.UTF_8));
        byte[] bb = ballast.getBytes(StandardCharsets.UTF_8);
        writeShort(nbt, bb.length);
        nbt.write(bb);

        // TAG_End
        nbt.write(0);

        byte[] uncompressed = nbt.toByteArray();
        ByteArrayOutputStream zlibbed = new ByteArrayOutputStream();
        try (DeflaterOutputStream dos = new DeflaterOutputStream(zlibbed)) {
            dos.write(uncompressed);
        }
        byte[] data = zlibbed.toByteArray();

        int length = data.length + 1;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write((length >>> 24) & 0xff);
        out.write((length >>> 16) & 0xff);
        out.write((length >>> 8)  & 0xff);
        out.write(length          & 0xff);
        out.write(2);   // compression: 2 = zlib
        out.write(data);
        return out.toByteArray();
    }

    private static void writeShort(ByteArrayOutputStream out, int v) {
        out.write((v >>> 8) & 0xff);
        out.write(v & 0xff);
    }

    private static void writeLong(ByteArrayOutputStream out, long v) {
        for (int i = 7; i >= 0; i--) out.write((int) ((v >>> (i * 8)) & 0xffL));
    }

    @Test
    void a_damaged_chunk_nested_too_deeply_is_returned_unchanged() {
        int levels = 100_000;
        byte[] chunk = new byte[5 + 3 + 3 + levels * 5];
        int length = chunk.length - 4;
        chunk[1] = (byte) (length >>> 16);
        chunk[2] = (byte) (length >>> 8);
        chunk[3] = (byte) length;
        chunk[4] = 3;   // not compressed
        chunk[5] = 10;  // root compound without a name
        chunk[8] = 9;   // a list without a name
        for (int i = 11; i < chunk.length; i += 5) {
            chunk[i] = 9;      // of lists
            chunk[i + 4] = 1;  // holding one item
        }
        assertSame(chunk, ChunkNormalizer.normalize(chunk));
    }

    @Test
    void same_logical_chunk_normalizes_to_same_hash_regardless_of_lastupdate()
            throws Exception {
        // Same world content, different "save tick" timestamps — must hash equal.
        byte[] a = buildChunkPayload(12345L, 6789L,    "world-content-A");
        byte[] b = buildChunkPayload(99999L, 88888L,   "world-content-A");

        byte[] aNorm = ChunkNormalizer.normalize(a);
        byte[] bNorm = ChunkNormalizer.normalize(b);

        String aHash = Hashing.hex(Hashing.sha256().digest(aNorm));
        String bHash = Hashing.hex(Hashing.sha256().digest(bNorm));
        assertEquals(aHash, bHash,
                "two saves of the same chunk must produce the same normalized hash");
    }

    @Test
    void different_logical_chunks_still_hash_differently() throws Exception {
        // Same volatile fields, different ballast — different content should differ.
        byte[] a = buildChunkPayload(12345L, 6789L, "world-content-A");
        byte[] b = buildChunkPayload(12345L, 6789L, "world-content-B");

        String aHash = Hashing.hex(Hashing.sha256().digest(ChunkNormalizer.normalize(a)));
        String bHash = Hashing.hex(Hashing.sha256().digest(ChunkNormalizer.normalize(b)));
        assertNotEquals(aHash, bHash,
                "different chunk content must still produce different hashes");
    }

    @Test
    void normalize_is_idempotent() throws Exception {
        byte[] a = buildChunkPayload(12345L, 6789L, "world-content");
        byte[] once  = ChunkNormalizer.normalize(a);
        byte[] twice = ChunkNormalizer.normalize(once);
        assertArrayEquals(once, twice,
                "normalize(normalize(x)) must equal normalize(x)");
    }

    @Test
    void empty_or_garbage_payload_returns_input_unchanged() {
        // Below minimum framing length — return input untouched.
        byte[] tiny = new byte[]{1, 2, 3};
        assertSame(tiny, ChunkNormalizer.normalize(tiny));

        // Plausible framing but garbage compressed data — also fall through.
        byte[] garbage = new byte[]{0, 0, 0, 3, 2, (byte) 0xff, (byte) 0xff};
        byte[] out = ChunkNormalizer.normalize(garbage);
        assertSame(garbage, out);
    }

    @Test
    void unknown_compression_type_returns_input_unchanged() throws Exception {
        // Build a payload with compression byte = 99 (unsupported).
        byte[] payload = buildChunkPayload(1, 1, "x");
        payload[4] = 99;
        assertSame(payload, ChunkNormalizer.normalize(payload));
    }

    @Test
    void nbt_without_volatile_fields_round_trips_to_stable_form() throws Exception {
        // Build a chunk-like NBT that has neither LastUpdate nor InhabitedTime —
        // normalize should still succeed and produce a deterministic output.
        ByteArrayOutputStream nbt = new ByteArrayOutputStream();
        nbt.write(10);                 // TAG_Compound root
        writeShort(nbt, 0);            // empty name
        nbt.write(8);                  // TAG_String "DataVersion" (fake)
        writeShort(nbt, "DataVersion".length());
        nbt.write("DataVersion".getBytes(StandardCharsets.UTF_8));
        writeShort(nbt, 4);
        nbt.write("3953".getBytes(StandardCharsets.UTF_8));
        nbt.write(0); // TAG_End
        byte[] uncompressed = nbt.toByteArray();
        ByteArrayOutputStream zlibbed = new ByteArrayOutputStream();
        try (DeflaterOutputStream dos = new DeflaterOutputStream(zlibbed)) {
            dos.write(uncompressed);
        }
        byte[] data = zlibbed.toByteArray();
        int length = data.length + 1;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write((length >>> 24) & 0xff);
        out.write((length >>> 16) & 0xff);
        out.write((length >>> 8)  & 0xff);
        out.write(length & 0xff);
        out.write(2);
        out.write(data);
        byte[] payload = out.toByteArray();

        byte[] a = ChunkNormalizer.normalize(payload);
        byte[] b = ChunkNormalizer.normalize(payload);
        assertArrayEquals(a, b);
    }
}
