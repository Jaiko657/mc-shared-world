package com.sharedworld.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.InflaterInputStream;

/**
 * Normalises a chunk's raw payload bytes so that a "load world / do nothing /
 * exit" cycle doesn't produce a different chunk hash every time.
 *
 * <p>Minecraft bumps two long fields inside every loaded chunk's NBT on every
 * save — {@code LastUpdate} and {@code InhabitedTime} — even when no block or
 * entity actually changed. A single byte's worth of difference inside the
 * uncompressed NBT cascades through zlib into completely different compressed
 * bytes and therefore a different sha256, which defeats the entire point of
 * chunk-level dedup.
 *
 * <p>What this class does:
 * <ol>
 *   <li>Decompress the chunk's compressed NBT (zlib by default; gzip and raw
 *       are also handled).</li>
 *   <li>Walk the NBT and zero any {@code TAG_Long} named {@code LastUpdate}
 *       or {@code InhabitedTime}.</li>
 *   <li>Re-compress with the JDK's default-level deflate, which is
 *       deterministic given identical input — same content in, same bytes out.</li>
 * </ol>
 *
 * <p>The resulting "normalised" payload is what gets hashed and stored. When
 * the server hands these bytes back on download, Minecraft happily loads a
 * chunk whose {@code LastUpdate} reads 0; the engine bumps it on the next save
 * anyway, so there's no visible side-effect.
 *
 * <p>If anything in the pipeline misbehaves (unknown compression scheme,
 * malformed NBT, decompression failure) the normaliser silently returns the
 * input unchanged. Dedup loses on that chunk; correctness doesn't.
 */
public final class ChunkNormalizer {

    private ChunkNormalizer() {}

    private static final int TAG_END        = 0;
    private static final int TAG_BYTE       = 1;
    private static final int TAG_SHORT      = 2;
    private static final int TAG_INT        = 3;
    private static final int TAG_LONG       = 4;
    private static final int TAG_FLOAT      = 5;
    private static final int TAG_DOUBLE     = 6;
    private static final int TAG_BYTE_ARRAY = 7;
    private static final int TAG_STRING     = 8;
    private static final int TAG_LIST       = 9;
    private static final int TAG_COMPOUND   = 10;
    private static final int TAG_INT_ARRAY  = 11;
    private static final int TAG_LONG_ARRAY = 12;

    /** Minecraft's own limit. Deeper than this, the chunk is damaged. */
    private static final int MAX_DEPTH = 512;

    /**
     * Normalise a chunk-block payload as it appears inside a {@code .mca}
     * file. Returns either a new payload (volatile longs zeroed, recompressed)
     * or the original input on any error.
     *
     * @param rawPayload the chunk block: {@code [length:int32 BE]
     *                   [compression-type:int8] [compressed NBT]}
     */
    public static byte[] normalize(byte[] rawPayload) {
        if (rawPayload == null || rawPayload.length < 6) return rawPayload;
        int comp = rawPayload[4] & 0xff;
        byte[] data = new byte[rawPayload.length - 5];
        System.arraycopy(rawPayload, 5, data, 0, data.length);

        byte[] decompressed;
        try {
            switch (comp) {
                case 1: decompressed = gunzip(data); break;
                case 2: decompressed = inflate(data); break;
                case 3: decompressed = data; break;
                default: return rawPayload;
            }
        } catch (IOException e) {
            return rawPayload;
        }

        try {
            zeroVolatileLongs(decompressed);
        } catch (RuntimeException e) {
            return rawPayload;
        }

        byte[] recompressed;
        try {
            switch (comp) {
                case 1: recompressed = gzip(decompressed); break;
                case 2: recompressed = deflate(decompressed); break;
                case 3: recompressed = decompressed; break;
                default: return rawPayload;
            }
        } catch (IOException e) {
            return rawPayload;
        }

        int newLen = recompressed.length + 1;
        byte[] out = new byte[5 + recompressed.length];
        out[0] = (byte) ((newLen >>> 24) & 0xff);
        out[1] = (byte) ((newLen >>> 16) & 0xff);
        out[2] = (byte) ((newLen >>> 8) & 0xff);
        out[3] = (byte) (newLen & 0xff);
        out[4] = (byte) comp;
        System.arraycopy(recompressed, 0, out, 5, recompressed.length);
        return out;
    }

    /** Walks NBT bytes in-place. Where it finds a TAG_Long named LastUpdate
     *  or InhabitedTime, writes 8 zero bytes over the value. Anything weird
     *  in the byte stream throws and the caller falls back to the original. */
    static void zeroVolatileLongs(byte[] nbt) {
        Cursor c = new Cursor(nbt);
        int rootType = c.readU8();
        if (rootType != TAG_COMPOUND) return;
        int nameLen = c.readU16();
        c.i += nameLen;
        readPayload(c, TAG_COMPOUND, "", 0);
    }

    private static void readPayload(Cursor c, int type, String name, int depth) {
        if (depth > MAX_DEPTH) throw new IllegalArgumentException("NBT nested too deeply");
        switch (type) {
            case TAG_BYTE:   c.i += 1; break;
            case TAG_SHORT:  c.i += 2; break;
            case TAG_INT:    c.i += 4; break;
            case TAG_LONG: {
                if ("LastUpdate".equals(name) || "InhabitedTime".equals(name)) {
                    for (int k = 0; k < 8; k++) c.bytes[c.i + k] = 0;
                }
                c.i += 8;
                break;
            }
            case TAG_FLOAT:  c.i += 4; break;
            case TAG_DOUBLE: c.i += 8; break;
            case TAG_BYTE_ARRAY: {
                int len = c.readI32();
                c.i += len;
                break;
            }
            case TAG_STRING: {
                int len = c.readU16();
                c.i += len;
                break;
            }
            case TAG_LIST: {
                int itemType = c.readU8();
                int count = c.readI32();
                if (itemType == TAG_END) break;
                for (int k = 0; k < count; k++) readPayload(c, itemType, "", depth + 1);
                break;
            }
            case TAG_COMPOUND: {
                while (true) {
                    if (c.i >= c.bytes.length) return;
                    int subType = c.readU8();
                    if (subType == TAG_END) return;
                    int subNameLen = c.readU16();
                    String subName = new String(c.bytes, c.i, subNameLen, StandardCharsets.UTF_8);
                    c.i += subNameLen;
                    readPayload(c, subType, subName, depth + 1);
                }
            }
            case TAG_INT_ARRAY: {
                int len = c.readI32();
                c.i += len * 4;
                break;
            }
            case TAG_LONG_ARRAY: {
                int len = c.readI32();
                c.i += len * 8;
                break;
            }
            default:
                throw new IllegalArgumentException("unknown NBT tag type: " + type);
        }
    }

    private static final class Cursor {
        final byte[] bytes;
        int i = 0;
        Cursor(byte[] b) { bytes = b; }
        int readU8()  { return bytes[i++] & 0xff; }
        int readU16() {
            int v = ((bytes[i] & 0xff) << 8) | (bytes[i + 1] & 0xff);
            i += 2;
            return v;
        }
        int readI32() {
            int v =  ((bytes[i]     & 0xff) << 24)
                   | ((bytes[i + 1] & 0xff) << 16)
                   | ((bytes[i + 2] & 0xff) << 8)
                   |  (bytes[i + 3] & 0xff);
            i += 4;
            return v;
        }
    }

    // ---------- compression helpers ----------

    private static byte[] inflate(byte[] in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length * 4);
        try (InflaterInputStream iis = new InflaterInputStream(new ByteArrayInputStream(in))) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = iis.read(buf)) > 0) out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static byte[] deflate(byte[] in) throws IOException {
        Deflater def = new Deflater(Deflater.DEFAULT_COMPRESSION);
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length);
        try (DeflaterOutputStream dos = new DeflaterOutputStream(out, def)) {
            dos.write(in);
        } finally {
            def.end();
        }
        return out.toByteArray();
    }

    private static byte[] gunzip(byte[] in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length * 4);
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(in))) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = gis.read(buf)) > 0) out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static byte[] gzip(byte[] in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length);
        try (GZIPOutputStream gos = new GZIPOutputStream(out)) {
            gos.write(in);
        }
        return out.toByteArray();
    }
}
