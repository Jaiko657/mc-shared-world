package com.sharedworld.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/** Which paths a server set up with {@code deploy/Caddyfile} lets players use.
 *  The server itself answers many more. */
final class EdgeRules {

    private static final Pattern PLAYER = read();

    private EdgeRules() {}

    static boolean allow(String path) {
        return PLAYER.matcher(path).find();
    }

    private static Pattern read() {
        try {
            var rule = Pattern.compile("@player vars_regexp \\{http\\.request\\.uri} \"(.+)\"")
                    .matcher(Files.readString(Path.of("../../deploy/Caddyfile")));
            if (!rule.find()) throw new IllegalStateException("no @player rule in deploy/Caddyfile");
            return Pattern.compile(rule.group(1));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
