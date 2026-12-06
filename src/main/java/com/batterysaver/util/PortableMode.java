package com.batterysaver.util;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Portable mode detection: --portable flag or portable.flag file next to executable.
 * When portable, SettingsService writes config.json next to exe instead of %APPDATA%.
 * Startup registration is disabled/greyed out in this mode.
 */
public class PortableMode {
    private static Boolean cached = null;
    private static Path exeDirCached = null;

    public static boolean isPortable(List<String> rawArgs) {
        // An explicit --portable always wins: caching the arg-less false first
        // used to make a later --portable launch silently non-portable.
        if (rawArgs != null && rawArgs.stream().anyMatch(a -> a.equalsIgnoreCase("--portable"))) {
            cached = true;
            return true;
        }
        if (cached != null) return cached;
        // Check portable.flag next to the EXE only. A CWD flag would let any
        // folder the installed exe happens to be launched from silently switch
        // the config location (and split-brain with Preferences).
        Path dir = getExeDir();
        if (Files.exists(dir.resolve("portable.flag"))) {
            cached = true;
            return true;
        }
        cached = false;
        return false;
    }

    public static boolean isPortable() {
        return isPortable(null);
    }

    /** For tests: reset cache */
    static void reset() { cached = null; }

    public static Path getExeDir() {
        if (exeDirCached != null) return exeDirCached;
        Path cwd = Path.of("").toAbsolutePath();
        try {
            String cmd = ProcessHandle.current().info().command().orElse("").trim();
            if (cmd.length() > 1 && cmd.startsWith("\"") && cmd.endsWith("\"")) {
                cmd = cmd.substring(1, cmd.length() - 1).trim();
            }
            if (!cmd.isBlank()) {
                String name = cmd.substring(Math.max(cmd.lastIndexOf('\\'), cmd.lastIndexOf('/')) + 1)
                        .toLowerCase(java.util.Locale.ROOT);
                // Dev/JAR runs: the exe dir would be the JDK bin folder - use CWD
                // (where the JAR/dev portable.flag and config belong) instead.
                if (name.equals("java.exe") || name.equals("javaw.exe") || name.equals("java") || name.equals("javaw")) {
                    exeDirCached = cwd;
                    return cwd;
                }
                Path p = Path.of(cmd).getParent();
                if (p != null && Files.exists(p)) {
                    exeDirCached = p;
                    return p;
                }
            }
        } catch (Exception ignored) {}
        exeDirCached = cwd;
        return exeDirCached;
    }

    public static Path getConfigPath(List<String> rawArgs) {
        if (isPortable(rawArgs)) {
            return getExeDir().resolve("config.json");
        } else {
            String appData = System.getenv("APPDATA");
            if (appData == null || appData.isBlank()) appData = System.getProperty("java.io.tmpdir");
            return Path.of(appData, "BatterySaver", "config.json");
        }
    }

    public static Path getConfigPath() { return getConfigPath(null); }
}
