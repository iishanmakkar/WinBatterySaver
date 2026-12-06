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
            int extEnd = findExtensionEnd(s);
            if (extEnd >= 0) {
                s = s.substring(0, extEnd);
            } else if (s.indexOf(' ') >= 0 || s.indexOf('\t') >= 0) {
                // No recognized extension: the argument delimiter is the whitespace
                // followed by a '-' flag. Without one, spaced paths are ambiguous
                // ("C:\Program Files\..." would guess "program") - fail safe unknown.
                int delim = -1;
                for (int i = 0; i < s.length(); i++) {
                    char ch = s.charAt(i);
                    if (ch == ' ' || ch == '\t') {
                        String rest = s.substring(i + 1).trim();
                        if (rest.startsWith("-")) { delim = i; break; }
                    }
                }
                if (delim < 0) return "";
                s = s.substring(0, delim);
            }
        }
        int slash = Math.max(s.lastIndexOf('\\'), s.lastIndexOf('/'));
        String name = slash >= 0 ? s.substring(slash + 1) : s;
        return name.toLowerCase(Locale.ROOT).trim();
    }

    private static final String[] EXTS = {".exe", ".com", ".bat", ".cmd", ".scr"};

    /**
     * Index just past the executable extension, or -1. Scans the ORIGINAL
     * string case-insensitively: lowercasing can change length (e.g. 'İ'),
     * which made indices from the lowercase copy point at the wrong chars.
     */
    private static int findExtensionEnd(String orig) {
        int best = -1;
        for (String ext : EXTS) {
            for (int i = 0; i + ext.length() <= orig.length(); i++) {
                if (!orig.regionMatches(true, i, ext, 0, ext.length())) continue;
                int after = i + ext.length();
                if (after >= orig.length() || orig.charAt(after) == ' ' || orig.charAt(after) == '"'
                        || orig.charAt(after) == '\t') {
                    if (best < 0 || after < best) best = after;
                    break;
                }
            }
        }
        return best;
    }

    /** True when we could not determine any executable name. */
    public static boolean isUnknown(String exeName) {
        return exeName == null || exeName.isBlank();
    }
}
