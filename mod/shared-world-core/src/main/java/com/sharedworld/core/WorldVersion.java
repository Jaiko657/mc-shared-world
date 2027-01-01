package com.sharedworld.core;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPInputStream;

/**
 * The Minecraft version that last saved a world, read from its
 * {@code level.dat}.
 *
 * <p>Opening a world in a newer Minecraft upgrades it for good, and an older
 * Minecraft can't safely open it afterwards. Shared worlds move between
 * players, so the mod compares this with the running game before it claims a
 * lease.
 *
 * <p>The parser is self-contained because Minecraft's own NBT classes differ
 * between versions.
 *
 * @param dataVersion Minecraft's world format number. Higher is newer.
 * @param name        version name such as {@code "1.21.1"}, or an empty string
 *                    if the file doesn't record one
 */
public record WorldVersion(int dataVersion, String name) {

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

    /** Real files nest a few dozen levels at most; Minecraft's limit is 512. */
    private static final int MAX_DEPTH = 512;

    /**
     * Read the version of the world in {@code worldDir}.
     *
     * @return the version, or {@code null} if {@code level.dat} is missing or
     *         has no version in it (worlds from before Minecraft 1.9)
     * @throws IOException if {@code level.dat} exists but can't be parsed
     */
    public static WorldVersion read(Path worldDir) throws IOException {
        Path levelDat = worldDir.resolve("level.dat");
        if (!Files.isRegularFile(levelDat)) return null;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(
                new GZIPInputStream(Files.newInputStream(levelDat))))) {
            if (in.readUnsignedByte() != TAG_COMPOUND) {
                throw new IOException("level.dat does not start with a compound tag");
            }
            in.readUTF(); // root name, normally empty
            Found found = new Found();
            readCompound(in, "", 0, found);
            return found.dataVersion == null
                    ? null : new WorldVersion(found.dataVersion, found.name);
        }
    }

    private static final class Found {
        Integer dataVersion;
        String name = "";
    }

    private static void readCompound(DataInputStream in, String path, int depth,
                                     Found found) throws IOException {
        checkDepth(depth);
        int type;
        while ((type = in.readUnsignedByte()) != TAG_END) {
            String child = path + "/" + in.readUTF();
            if (type == TAG_INT && child.equals("/Data/DataVersion")) {
                found.dataVersion = in.readInt();
            } else if (type == TAG_STRING && child.equals("/Data/Version/Name")) {
                found.name = in.readUTF();
            } else if (type == TAG_COMPOUND
                    && (child.equals("/Data") || child.equals("/Data/Version"))) {
                readCompound(in, child, depth + 1, found);
            } else {
                skip(in, type, depth + 1);
            }
        }
    }

    private static void skip(DataInputStream in, int type, int depth) throws IOException {
        checkDepth(depth);
        switch (type) {
            case TAG_BYTE -> skipBytes(in, 1);
            case TAG_SHORT -> skipBytes(in, 2);
            case TAG_INT, TAG_FLOAT -> skipBytes(in, 4);
            case TAG_LONG, TAG_DOUBLE -> skipBytes(in, 8);
            case TAG_BYTE_ARRAY -> skipBytes(in, in.readInt());
            case TAG_INT_ARRAY -> skipBytes(in, in.readInt() * 4L);
            case TAG_LONG_ARRAY -> skipBytes(in, in.readInt() * 8L);
            case TAG_STRING -> skipBytes(in, in.readUnsignedShort());
            case TAG_LIST -> {
                int itemType = in.readUnsignedByte();
                int count = in.readInt();
                if (itemType == TAG_END) return;
                for (int i = 0; i < count; i++) skip(in, itemType, depth + 1);
            }
            case TAG_COMPOUND -> {
                int childType;
                while ((childType = in.readUnsignedByte()) != TAG_END) {
                    skipBytes(in, in.readUnsignedShort());
                    skip(in, childType, depth + 1);
                }
            }
            default -> throw new IOException("unknown NBT tag type " + type + " in level.dat");
        }
    }

    private static void checkDepth(int depth) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("level.dat is nested too deeply");
    }

    private static void skipBytes(DataInputStream in, long count) throws IOException {
        if (count < 0) throw new IOException("negative length in level.dat");
        while (count > 0) {
            int skipped = in.skipBytes((int) Math.min(count, Integer.MAX_VALUE));
            if (skipped == 0) {
                in.readByte(); // throws at the end of the file
                skipped = 1;
            }
            count -= skipped;
        }
    }
}
