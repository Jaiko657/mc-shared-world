package com.sharedworld.core;

/**
 * Validation rules for paths inside a {@link Manifest}. Applied on both the
 * client (when building a manifest from disk) and the server (when accepting
 * one). Rejects anything that could escape the world root or confuse the
 * cross-platform storage layout.
 */
public final class ManifestPaths {

    private ManifestPaths() {}

    /**
     * Returns null if the path is acceptable, otherwise a short reason string.
     * Callers should reject the manifest as malformed on any non-null result.
     */
    public static String validate(String path) {
        if (path == null || path.isEmpty()) return "empty path";
        if (path.length() > 1024) return "path too long";
        if (path.charAt(0) == '/') return "leading slash";
        if (path.endsWith("/")) return "trailing slash";
        if (path.contains("//")) return "double slash";
        if (path.contains("\\")) return "backslash";
        if (path.indexOf('\0') >= 0) return "nul byte";
        if (path.length() >= 2 && path.charAt(1) == ':') return "drive letter";
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty()) return "empty segment";
            if (segment.equals(".") || segment.equals("..")) return "dot segment";
        }
        return null;
    }
}
