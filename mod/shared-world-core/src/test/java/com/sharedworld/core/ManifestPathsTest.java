package com.sharedworld.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class ManifestPathsTest {

    @Test
    void acceptsTypicalWorldPaths() {
        assertNull(ManifestPaths.validate("level.dat"));
        assertNull(ManifestPaths.validate("region/r.0.0.mca"));
        assertNull(ManifestPaths.validate("playerdata/abc-123.dat"));
        assertNull(ManifestPaths.validate("DIM-1/region/r.-1.-1.mca"));
        assertNull(ManifestPaths.validate("a/b/c/d/e/f.nbt"));
    }

    @Test
    void rejectsTraversal() {
        assertNotNull(ManifestPaths.validate(".."));
        assertNotNull(ManifestPaths.validate("../etc/passwd"));
        assertNotNull(ManifestPaths.validate("region/../level.dat"));
        assertNotNull(ManifestPaths.validate("./level.dat"));
    }

    @Test
    void rejectsAbsoluteAndDriveLetterPaths() {
        assertNotNull(ManifestPaths.validate("/etc/passwd"));
        assertNotNull(ManifestPaths.validate("C:/Windows/System32"));
        assertNotNull(ManifestPaths.validate("D:foo"));
    }

    @Test
    void rejectsBackslashes() {
        assertNotNull(ManifestPaths.validate("region\\r.0.0.mca"));
    }

    @Test
    void rejectsEmptyAndOddSegments() {
        assertNotNull(ManifestPaths.validate(""));
        assertNotNull(ManifestPaths.validate(null));
        assertNotNull(ManifestPaths.validate("a//b"));
        assertNotNull(ManifestPaths.validate("a/"));
        assertNotNull(ManifestPaths.validate("/a"));
    }

    @Test
    void rejectsNulByte() {
        assertNotNull(ManifestPaths.validate("level\0.dat"));
    }

    @Test
    void rejectsOverlyLongPaths() {
        assertNotNull(ManifestPaths.validate("a".repeat(2048)));
    }
}
