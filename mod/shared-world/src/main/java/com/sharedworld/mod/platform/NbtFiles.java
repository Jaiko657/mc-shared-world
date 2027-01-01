package com.sharedworld.mod.platform;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
//? if >=1.20.3
import net.minecraft.nbt.NbtAccounter;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;

/** Reading and writing Minecraft's compressed data files. The calls for it
 *  differ between Minecraft versions. */
public final class NbtFiles {

    private NbtFiles() {}

    public static CompoundTag read(Path file) throws IOException {
        //? if >=1.20.3 {
        return NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap());
        //?} else
        /*return NbtIo.readCompressed(file.toFile());*/
    }

    public static void write(CompoundTag tag, Path file) throws IOException {
        //? if >=1.20.3 {
        NbtIo.writeCompressed(tag, file);
        //?} else
        /*NbtIo.writeCompressed(tag, file.toFile());*/
    }

    /** The compound called {@code key}, or an empty one if there is none. */
    public static CompoundTag compound(CompoundTag tag, String key) {
        //? if >=1.21.5 {
        /*return tag.getCompoundOrEmpty(key);
        *///?} else
        return tag.getCompound(key);
    }

    /** The text called {@code key}, or an empty string if there is none. */
    public static String string(CompoundTag tag, String key) {
        //? if >=1.21.5 {
        /*return tag.getStringOr(key, "");
        *///?} else
        return tag.getString(key);
    }

    /** The player id called {@code key}, or null if there is none. Minecraft
     *  stores one as four whole numbers. */
    public static UUID uuid(CompoundTag tag, String key) {
        //? if >=1.21.5 {
        /*int[] parts = tag.getIntArray(key).orElse(new int[0]);
        *///?} else
        int[] parts = tag.getIntArray(key);
        if (parts.length != 4) return null;
        return new UUID(((long) parts[0] << 32) | (parts[1] & 0xFFFFFFFFL),
                ((long) parts[2] << 32) | (parts[3] & 0xFFFFFFFFL));
    }
}
