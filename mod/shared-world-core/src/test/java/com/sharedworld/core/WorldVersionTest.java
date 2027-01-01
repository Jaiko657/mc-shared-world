package com.sharedworld.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class WorldVersionTest {

    @TempDir Path world;

    private interface Body { void write(DataOutputStream out) throws IOException; }

    private void levelDat(Body data) throws IOException {
        try (DataOutputStream out = new DataOutputStream(
                new GZIPOutputStream(Files.newOutputStream(world.resolve("level.dat"))))) {
            tag(out, 10, "");
            tag(out, 10, "Data");
            data.write(out);
            out.writeByte(0);
            out.writeByte(0);
        }
    }

    private static void tag(DataOutputStream out, int type, String name) throws IOException {
        out.writeByte(type);
        out.writeUTF(name);
    }

    private static void version(DataOutputStream out, int id, String name) throws IOException {
        tag(out, 10, "Version");
        tag(out, 3, "Id");
        out.writeInt(id);
        tag(out, 8, "Name");
        out.writeUTF(name);
        out.writeByte(0);
        tag(out, 3, "DataVersion");
        out.writeInt(id);
    }

    @Test
    void readsNumberAndName() throws IOException {
        levelDat(out -> version(out, 3955, "1.21.1"));
        assertEquals(new WorldVersion(3955, "1.21.1"), WorldVersion.read(world));
    }

    @Test
    void skipsEveryOtherTagTypeAndNestedLookalikes() throws IOException {
        levelDat(out -> {
            tag(out, 1, "b"); out.writeByte(1);
            tag(out, 2, "s"); out.writeShort(1);
            tag(out, 4, "l"); out.writeLong(1);
            tag(out, 5, "f"); out.writeFloat(1);
            tag(out, 6, "d"); out.writeDouble(1);
            tag(out, 7, "ba"); out.writeInt(3); out.write(new byte[3]);
            tag(out, 11, "ia"); out.writeInt(2); out.write(new byte[8]);
            tag(out, 12, "la"); out.writeInt(2); out.write(new byte[16]);
            tag(out, 8, "str"); out.writeUTF("DataVersion");
            tag(out, 9, "empty"); out.writeByte(0); out.writeInt(0);
            tag(out, 9, "strings"); out.writeByte(8); out.writeInt(2);
            out.writeUTF("a"); out.writeUTF("b");
            // The host's player data carries a DataVersion of its own.
            tag(out, 10, "Player");
            tag(out, 3, "DataVersion"); out.writeInt(1);
            out.writeByte(0);
            version(out, 3465, "1.20.1");
        });
        assertEquals(new WorldVersion(3465, "1.20.1"), WorldVersion.read(world));
    }

    @Test
    void missingFileOrVersionIsUnknown() throws IOException {
        assertNull(WorldVersion.read(world));
        levelDat(out -> { });
        assertNull(WorldVersion.read(world));
    }

    @Test
    void damagedFileThrows() throws IOException {
        Files.write(world.resolve("level.dat"), new byte[] {1, 2, 3});
        assertThrows(IOException.class, () -> WorldVersion.read(world));

        levelDat(out -> { tag(out, 7, "ba"); out.writeInt(1000); });
        assertThrows(IOException.class, () -> WorldVersion.read(world));
    }
}
