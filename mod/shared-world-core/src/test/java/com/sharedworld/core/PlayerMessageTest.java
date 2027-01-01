package com.sharedworld.core;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.nio.file.FileSystemException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerMessageTest {

    @Test
    void noAnswerIsToldApartFromLocalProblems() {
        String offline = PlayerMessage.of(new SyncException(
                "network error talking to http://example.test/api", new ConnectException("refused")));
        assertTrue(offline.startsWith("Can't reach the sync server."), offline);
        assertFalse(offline.contains("http"), offline);
        assertEquals("malformed JSON response",
                PlayerMessage.of(new SyncException("malformed JSON response")));
    }

    @Test
    void fullDisksSayWhoseDisk() {
        IOException local = new FileSystemException("region/r.0.0.mca", null, "No space left on device");
        assertTrue(PlayerMessage.of(local).startsWith("This computer's disk is full."));
        assertTrue(PlayerMessage.of(new SyncException("get-object IO failure", local))
                .startsWith("This computer's disk is full."));
        assertTrue(PlayerMessage.of(new SyncException("server error 507: x", 507))
                .startsWith("The sync server's disk is full."));
    }

    @Test
    void serverErrorsPointToWhoeverRunsIt() {
        String message = PlayerMessage.of(new SyncException("server error 500: KeyError", 500));
        assertTrue(message.contains("error 500"), message);
        assertTrue(message.contains("whoever runs the server"), message);
        assertFalse(message.contains("KeyError"), message);
    }

    @Test
    void whatAWorldNeedsIsSaidInTheServersWords() {
        assertEquals("This world needs Minecraft 1.21.1.", PlayerMessage.of(
                new SyncException("server error 412: This world needs Minecraft 1.21.1.", 412)));
    }

    @Test
    void longHashesAreCut() {
        assertEquals("missing abcdef01…",
                PlayerMessage.of(new IOException("missing abcdef01" + "0".repeat(56))));
    }
}
