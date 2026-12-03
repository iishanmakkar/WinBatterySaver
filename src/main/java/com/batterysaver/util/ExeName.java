package com.batterysaver.util;

import java.util.Locale;

/**
 * Extracts the bare, lowercased executable name from a command line or full
 * path, with arguments stripped. Shared so the throttling engine, the process
 * sampler, and tests all normalize names identically.
 *
 * Handles:
 * - quoted paths containing spaces: {@code "C:\Program Files\My App\app.exe" --flag}
 * - unquoted paths with spaces (the exe ends at ".exe" followed by whitespace/quote/end)
 * - arguments after the exe
 * - forward or back slashes
 * - non-Windows separators
 *
 * Returns "" when no name can be determined. Callers MUST treat "" as
 * "unknown" and never throttle an unknown process (fail-safe).
 */
public final class ExeName {

    private ExeName() {}

    public static String extract(String cmd) {
        if (cmd == null) return "";
        String s = cmd.trim();
        if (s.isEmpty()) return "";
        if (s.startsWith("\"")) {
            // Quoted executable: take everything inside the first pair of quotes
            int end = s.indexOf('"', 1);
            s = end > 0 ? s.substring(1, end) : s.substring(1);
        } else {
            // Unquoted: the exe ends at ".exe" (or ".com"/".bat"/".cmd"/".scr") followed
            // by whitespace/quote/end. A naive first-space split turns "C:\Program Files\..."
            // into "program".
            String lower = s.toLowerCase(Locale.ROOT);
            int extEnd = findExtensionEnd(lower, s);
            if (extEnd >= 0) {
                s = s.substring(0, extEnd);
            } else {
                int sp = s.indexOf(' ');
                if (sp > 0) s = s.substring(0, sp);
                int tab = s.indexOf('\t');
                if (tab > 0) s = s.substring(0, tab);
            }
        }
        int slash = Math.max(s.lastIndexOf('\\'), s.lastIndexOf('/'));
        String name = slash >= 0 ? s.substring(slash + 1) : s;
        return name.toLowerCase(Locale.ROOT).trim();
    }

    private static final String[] EXTS = {".exe", ".com", ".bat", ".cmd", ".scr"};

    /** Index just past the executable extension, or -1. */
    private static int findExtensionEnd(String lower, String orig) {
        int best = -1;
        for (String ext : EXTS) {
            int dot = lower.indexOf(ext);
            while (dot >= 0) {
                int after = dot + ext.length();
                if (after >= orig.length() || orig.charAt(after) == ' ' || orig.charAt(after) == '"'
                        || orig.charAt(after) == '\t') {
                    if (best < 0 || after < best) best = after;
                    break;
                }
                dot = lower.indexOf(ext, dot + 1);
            }
        }
        return best;
    }

    /** True when we could not determine any executable name. */
    public static boolean isUnknown(String exeName) {
        return exeName == null || exeName.isBlank();
    }
}
