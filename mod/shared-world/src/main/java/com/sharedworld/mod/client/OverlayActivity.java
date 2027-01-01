package com.sharedworld.mod.client;

/**
 * Process-wide pointer to whatever background sync activity (upload,
 * download, share, recovery) is currently running. The DebugOverlay
 * polls this every render frame; the activity sites publish to it.
 *
 * <p>Both fields are volatile so a write on a background thread is
 * visible to the render thread on the next read. The values are
 * effectively immutable strings — there's no need to lock.
 */
public final class OverlayActivity {

    private static volatile String label = null;     // e.g. "checkpoint", "share", "download"
    private static volatile String message = null;   // e.g. "Uploading object 7/13"

    private OverlayActivity() {}

    public static void set(String labelText, String messageText) {
        label = labelText;
        message = messageText;
    }

    public static void clear() {
        label = null;
        message = null;
    }

    public static String label()   { return label; }
    public static String message() { return message; }
    public static boolean active() { return label != null; }
}
