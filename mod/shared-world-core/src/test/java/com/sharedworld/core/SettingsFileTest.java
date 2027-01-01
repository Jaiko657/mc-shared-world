package com.sharedworld.core;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SettingsFileTest {

    @Test
    void readsTheFileNeoForgeWrote() {
        Map<String, Object> values = SettingsFile.parse("""
                #Base URL of the Shared World sync server (e.g. http://127.0.0.1:5000).
                server_url = "https://example.org"
                auth_token = "abc=#def"
                # Default: 45
                # Range: 10 ~ 600
                heartbeat_interval_seconds = 45
                show_debug_overlay = false
                """);
        assertEquals(Map.of(
                "server_url", "https://example.org",
                "auth_token", "abc=#def",
                "heartbeat_interval_seconds", 45L,
                "show_debug_overlay", false), values);
    }

    @Test
    void textSurvivesWritingAndReading() {
        String awkward = "a \"quoted\" \\ back\tslash # é 世界 \n";
        assertEquals(Map.of("key", awkward),
                SettingsFile.parse("key = " + SettingsFile.format(awkward)));
        assertEquals("true", SettingsFile.format(true));
        assertEquals("12", SettingsFile.format(12));
    }

    @Test
    void skipsWhatItCannotRead() {
        assertEquals(Map.of("literal", "C:\\x", "count", 1000L), SettingsFile.parse("""
                [section]
                unfinished = "abc
                badescape = "\\q"
                word = hello
                nothing
                = 5
                literal = 'C:\\x'
                count = 1_000 # comment
                """));
    }
}
