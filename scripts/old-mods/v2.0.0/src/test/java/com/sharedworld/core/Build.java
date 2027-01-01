package com.sharedworld.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What the players have built in a small world, as the list of every change
 * ever made to it. The list is in one file, and each change also rewrites
 * {@code level.dat} and one chunk, so a world put together from two different
 * saves is noticed.
 */
record Build(List<String> changes) {

    private static final int CHUNKS = 4;
    private static final String LIST = "data/changes.txt";
    private static final String REGION = "region/r.0.0.mca";

    static Build read(Path world) throws IOException {
        var build = new Build(List.copyOf(Files.readAllLines(world.resolve(LIST))));
        List<String> problems = new ArrayList<>();
        if (!Files.readString(world.resolve("level.dat")).equals(build.last())) {
            problems.add("level.dat");
        }
        Map<Integer, String> chunks = new HashMap<>();
        for (RegionFile.ChunkSlot s : RegionFile.read(world.resolve(REGION))) {
            byte[] payload = s.rawPayload();
            chunks.put(s.x(), new String(Arrays.copyOfRange(payload, 5, payload.length),
                    StandardCharsets.UTF_8).strip());
        }
        if (!chunks.equals(build.chunks())) problems.add(REGION + " " + chunks);
        if (!problems.isEmpty()) {
            throw new AssertionError("the world mixes different saves: " + problems
                    + " don't match " + build);
        }
        return build;
    }

    /** Make one more change to the world in this folder. */
    static void change(Path world, String change) throws IOException {
        List<String> changes = new ArrayList<>();
        if (Files.exists(world.resolve(LIST))) changes.addAll(Files.readAllLines(world.resolve(LIST)));
        changes.add(change);
        var build = new Build(changes);
        Files.createDirectories(world.resolve("data"));
        Files.write(world.resolve(LIST), changes);
        Files.writeString(world.resolve("level.dat"), build.last());
        List<RegionFile.ChunkSlot> slots = new ArrayList<>();
        // The timestamp changes with the content, as in Minecraft.
        build.chunks().forEach((x, text) -> slots.add(
                new RegionFile.ChunkSlot(x, 0, payload(text), 1 + changes.lastIndexOf(text))));
        RegionFile.write(world.resolve(REGION), slots);
    }

    private String last() {
        return changes.get(changes.size() - 1);
    }

    private Map<Integer, String> chunks() {
        Map<Integer, String> chunks = new HashMap<>();
        for (int i = 0; i < changes.size(); i++) chunks.put(i % CHUNKS, changes.get(i));
        return chunks;
    }

    private static byte[] payload(String text) {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        return java.nio.ByteBuffer.allocate(5 + data.length)
                .putInt(1 + data.length).put((byte) 3 /* not compressed */).put(data).array();
    }
}
