package com.sharedworld.core;

import java.io.IOException;
import java.util.Locale;

/** Says what went wrong, and what to do about it, in words for a player. The
 *  exceptions' own messages are for the log. */
public final class PlayerMessage {

    private PlayerMessage() {}

    public static String of(Throwable e) {
        if (e == null) return "Unknown error.";
        if (e instanceof RecoveryPendingException pending) {
            String who = pending.ownerDisplay() == null ? "Someone" : pending.ownerDisplay();
            return who + " has unsaved changes. They need to resume or discard them first.";
        }
        if (isDiskFull(e)) {
            return "This computer's disk is full. Free some space and try again.";
        }
        if (!(e instanceof SyncException sync)) return shortened(e);
        int code = sync.statusCode();
        return switch (code) {
            case 0 -> Retry.isTemporary(sync)
                    ? "Can't reach the sync server. It may be offline, or your connection may be down."
                    : shortened(e);
            case 401 -> "The sync server doesn't accept your token. Check auth_token in the Shared World "
                    + "settings, or ask whoever runs the server for a new one.";
            case 403 -> "You don't have access to this world. Ask its owner to invite you.";
            case 404 -> "The sync server doesn't have this any more.";
            case 409 -> "The world changed on the server in the meantime. Try again in a moment.";
            // The server names the mods or the Minecraft version that's missing.
            case 412 -> shortened(e).replaceFirst("^server error 412: ", "");
            case 423 -> "Someone has unsaved changes on this world. They need to resume or discard them first.";
            case 429 -> "Too many failed attempts. Wait 15 minutes and try again.";
            case 507 -> "The sync server's disk is full. Whoever runs the server needs to free some space.";
            default -> code >= 500 && code <= 599
                    ? "The sync server has a problem (error " + code + "). Try again in a few minutes. "
                            + "If it keeps happening, tell whoever runs the server."
                    : shortened(e);
        };
    }

    /** The exception's own message, with long hashes cut so that they don't
     *  push the rest off the screen. */
    public static String shortened(Throwable e) {
        if (e == null) return "unknown error";
        String msg = e.getMessage();
        if (msg == null || msg.isBlank()) return e.getClass().getSimpleName();
        return msg.replaceAll("([0-9a-f]{8})[0-9a-f]{56}", "$1…");
    }

    /** Java has no exception of its own for this, only what the system says. */
    private static boolean isDiskFull(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (!(t instanceof IOException) || t.getMessage() == null) continue;
            String message = t.getMessage().toLowerCase(Locale.ROOT);
            if (message.contains("no space left on device")
                    || message.contains("not enough space on the disk")) return true;
        }
        return false;
    }
}
