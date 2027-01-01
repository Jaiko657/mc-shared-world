package com.sharedworld.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HashingTest {

    /** Empty SHA-256 is a well-known value — guards against accidental algorithm changes. */
    @Test
    void emptyInputMatchesPublishedSha256() throws IOException {
        Path empty = Files.createTempFile("sw-empty-", ".bin");
        try {
            assertEquals(
                    "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                    Hashing.sha256Hex(empty));
        } finally {
            Files.deleteIfExists(empty);
        }
    }

    /** "abc" → known SHA-256. */
    @Test
    void abcMatchesPublishedSha256(@TempDir Path dir) throws IOException {
        Path f = dir.resolve("abc.txt");
        Files.writeString(f, "abc");
        assertEquals(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                Hashing.sha256Hex(f));
    }

    @Test
    void hexEncodesAllBytes() {
        byte[] bytes = new byte[] { 0x00, 0x0f, (byte) 0xff, 0x10 };
        assertEquals("000fff10", Hashing.hex(bytes));
    }
}
