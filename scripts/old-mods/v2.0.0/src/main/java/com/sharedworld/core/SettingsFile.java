package com.sharedworld.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reads the mod's settings file, a flat list of {@code key = value} lines in
 * TOML syntax. Values are strings, whole numbers and booleans.
 *
 * <p>Forge and NeoForge can manage such a file for a mod but Fabric can't, so
 * the mod reads its own. The format matches the file that NeoForge wrote for
 * earlier releases, so players keep their server address and token.
 */
public final class SettingsFile {

    private SettingsFile() {}

    /** Read {@code file} into {@link String}, {@link Long} and {@link Boolean}
     *  values. Lines that can't be understood are left out. */
    public static Map<String, Object> read(Path file) throws IOException {
        return parse(Files.readString(file, StandardCharsets.UTF_8));
    }

    static Map<String, Object> parse(String text) {
        Map<String, Object> values = new LinkedHashMap<>();
        for (String line : text.split("\\R")) {
            line = line.strip();
            int equals = line.indexOf('=');
            if (line.startsWith("#") || line.startsWith("[") || equals < 1) continue;
            String key = line.substring(0, equals).strip();
            if (key.length() > 1 && key.startsWith("\"") && key.endsWith("\"")) {
                key = key.substring(1, key.length() - 1);
            }
            Object value = parseValue(line.substring(equals + 1).strip());
            if (value != null) values.put(key, value);
        }
        return values;
    }

    private static Object parseValue(String raw) {
        if (raw.startsWith("\"")) return parseQuoted(raw);
        if (raw.startsWith("'")) {
            int end = raw.indexOf('\'', 1);
            return end < 0 ? null : raw.substring(1, end);
        }
        int comment = raw.indexOf('#');
        if (comment >= 0) raw = raw.substring(0, comment).strip();
        if (raw.equals("true")) return Boolean.TRUE;
        if (raw.equals("false")) return Boolean.FALSE;
        try {
            return Long.valueOf(raw.replace("_", ""));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String parseQuoted(String raw) {
        StringBuilder out = new StringBuilder();
        for (int i = 1; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '"') return out.toString();
            if (c != '\\') {
                out.append(c);
                continue;
            }
            if (++i >= raw.length()) return null;
            char escape = raw.charAt(i);
            switch (escape) {
                case '"', '\\' -> out.append(escape);
                case 'b' -> out.append('\b');
                case 't' -> out.append('\t');
                case 'n' -> out.append('\n');
                case 'f' -> out.append('\f');
                case 'r' -> out.append('\r');
                case 'u', 'U' -> {
                    int digits = escape == 'u' ? 4 : 8;
                    if (i + digits >= raw.length()) return null;
                    try {
                        out.appendCodePoint(
                                Integer.parseInt(raw.substring(i + 1, i + 1 + digits), 16));
                    } catch (IllegalArgumentException e) {
                        return null;
                    }
                    i += digits;
                }
                default -> {
                    return null;
                }
            }
        }
        return null; // no closing quote
    }

    /** Write one value the way {@link #read} expects it. */
    public static String format(Object value) {
        if (!(value instanceof String text)) return String.valueOf(value);
        StringBuilder out = new StringBuilder("\"");
        for (char c : text.toCharArray()) {
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < 0x20 || c == 0x7f) out.append(String.format("\\u%04x", (int) c));
            else out.append(c);
        }
        return out.append('"').toString();
    }
}
