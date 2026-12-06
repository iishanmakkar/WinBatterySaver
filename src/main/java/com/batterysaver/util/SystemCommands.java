package com.batterysaver.util;

import com.batterysaver.interop.Kernel32Ext;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Absolute Windows system-tool paths and hardened child-process creation.
 *
 * Bare names such as {@code powercfg} are resolved through the caller's
 * current directory and PATH. That is unsafe for a tray utility that can run
 * elevated from a portable/user-writable folder: a planted executable could
 * inherit an Administrator token. Always launch the in-box binaries by their
 * absolute path and run the child from System32.
 */
public final class SystemCommands {
    private static volatile String cachedWindowsDir;

    private SystemCommands() {}

    /** Absolute path/name for powercfg.exe (falls back to the bare name off-Windows). */
    public static String powercfg() {
        return tool("powercfg.exe", Path.of("System32", "powercfg.exe"));
    }

    /** Absolute path/name for the inbox Windows PowerShell host. */
    public static String powershell() {
        return tool("powershell.exe",
                Path.of("System32", "WindowsPowerShell", "v1.0", "powershell.exe"));
    }

    /**
     * Creates a process builder for a system tool caller. The first argument
     * may be {@link #powercfg()} / {@link #powershell()} or a bare system-tool
     * name; bare names are rewritten to the absolute inbox path.
     */
    public static ProcessBuilder builder(String... args) {
        if (args == null || args.length == 0) throw new IllegalArgumentException("command is required");
        String exe = args[0];
        String resolved = exe;
        if ("powercfg".equalsIgnoreCase(exe) || "powercfg.exe".equalsIgnoreCase(exe)) {
            resolved = powercfg();
        } else if ("powershell".equalsIgnoreCase(exe) || "powershell.exe".equalsIgnoreCase(exe)) {
            resolved = powershell();
        }
        java.util.List<String> cmd = new java.util.ArrayList<>(args.length);
        cmd.add(resolved);
        for (int i = 1; i < args.length; i++) cmd.add(args[i]);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        Path system32 = system32Dir();
        if (system32 != null && Files.isDirectory(system32)) pb.directory(system32.toFile());
        return pb;
    }

    /** Convenience overload for list-based commands (SleepStudy). */
    public static ProcessBuilder builder(List<String> args) {
        if (args == null || args.isEmpty()) throw new IllegalArgumentException("command is required");
        return builder(args.toArray(new String[0]));
    }

    private static String tool(String bareName, Path relativeToWindows) {
        Path windows = windowsDir();
        if (windows == null) return bareName;
        Path candidate = windows.resolve(relativeToWindows);
        return Files.isRegularFile(candidate) ? candidate.toString() : bareName;
    }

    private static Path system32Dir() {
        Path windows = windowsDir();
        if (windows == null) return null;
        Path dir = windows.resolve("System32");
        return Files.isDirectory(dir) ? dir : null;
    }

    /** Windows directory via the Win32 API (ignores a spoofed SystemRoot env var). */
    static Path windowsDir() {
        String cached = cachedWindowsDir;
        if (cached != null && !cached.isBlank()) return Path.of(cached);
        String resolved = null;
        try {
            char[] buffer = new char[260];
            int len = Kernel32Ext.INSTANCE.GetSystemWindowsDirectory(buffer, buffer.length);
            if (len > 0) {
                int end = 0;
                while (end < buffer.length && buffer[end] != '\0') end++;
                resolved = new String(buffer, 0, Math.min(end, len)).trim();
            }
        } catch (Throwable ignored) {
            // Native API unavailable (tests/non-Windows): fall through to env/default.
        }
        if (resolved == null || resolved.isBlank()) {
            resolved = System.getenv("SystemRoot");
            if (resolved == null || resolved.isBlank()) resolved = System.getenv("windir");
            if (resolved == null || resolved.isBlank()) resolved = "C:\\Windows";
        }
        cachedWindowsDir = resolved;
        return Path.of(resolved);
    }
}
