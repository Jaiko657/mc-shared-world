package com.sharedworld.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ObjectRefTest {

    private static final String VALID = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    @Test
    void acceptsValidHashAndSize() {
        var ref = new ObjectRef(VALID, 0);
        assertEquals(VALID, ref.hash());
        assertEquals(0, ref.size());
    }

    @Test
    void rejectsWrongLengthHash() {
        assertThrows(IllegalArgumentException.class, () -> new ObjectRef("abc", 1));
        assertThrows(IllegalArgumentException.class, () -> new ObjectRef(VALID + "0", 1));
    }

    @Test
    void rejectsUppercaseHexBecauseCanonIsLower() {
        assertThrows(IllegalArgumentException.class, () -> new ObjectRef(VALID.toUpperCase(), 1));
    }

    @Test
    void rejectsNonHex() {
        var bad = "g".repeat(64);
        assertThrows(IllegalArgumentException.class, () -> new ObjectRef(bad, 1));
    }

    @Test
    void rejectsNegativeSize() {
        assertThrows(IllegalArgumentException.class, () -> new ObjectRef(VALID, -1));
    }
}
