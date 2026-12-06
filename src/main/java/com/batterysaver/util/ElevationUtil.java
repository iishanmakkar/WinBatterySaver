package com.batterysaver.util;

import com.batterysaver.interop.Shell32Ext;
import com.sun.jna.Structure;
import com.sun.jna.platform.win32.Advapi32;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.ptr.IntByReference;

/** Elevation helpers: detect admin rights and relaunch the app elevated. */
public final class ElevationUtil {

    private static final int TOKEN_ELEVATION = 20;

    /** TOKEN_ELEVATION struct: a single DWORD (non-zero = elevated). */
    @Structure.FieldOrder({"TokenIsElevated"})
    public static class TokenElevationStruct extends Structure {
        public int TokenIsElevated;
    }

    private ElevationUtil() {}

    /**
     * True when the current process runs with an elevated (Administrator) token.
     * When NOT elevated, EcoQoS throttling is limited to normal-user processes:
     * Windows denies OpenProcess on elevated/system/service processes.
     */
    public static boolean isRunningElevated() {
        try {
            WinNT.HANDLEByReference token = new WinNT.HANDLEByReference();
            if (!Advapi32.INSTANCE.OpenProcessToken(Kernel32.INSTANCE.GetCurrentProcess(), WinNT.TOKEN_QUERY, token)) {
                return false;
            }
            try {
                TokenElevationStruct info = new TokenElevationStruct();
                IntByReference returnLength = new IntByReference();
                if (!Advapi32.INSTANCE.GetTokenInformation(token.getValue(), TOKEN_ELEVATION, info, info.size(), returnLength)) {
                    return false;
                }
                return info.TokenIsElevated != 0;
            } finally {
                Kernel32.INSTANCE.CloseHandle(token.getValue());
            }
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Launch an elevated copy of this application (UAC prompt).
     * Blocks until the user resolves the consent dialog.
     *
     * @return true when the elevated copy was actually launched (caller should
     *         exit this instance); false when declined/unavailable
     */
    public static boolean launchElevated() {
        WinNT.HANDLE guard = null;
        try {
            String exe = AppExe.currentExePath();
            // null for dev/JVM runs: java.exe can't be meaningfully relaunched
            // elevated (jar args would not survive)
            if (exe == null || exe.isBlank()) return false;
            java.nio.file.Path path = java.nio.file.Path.of(exe).toAbsolutePath().normalize();
            if (path.toString().startsWith("\\\\")) {
                // Never elevate a binary from a UNC/network path: it is not
                // under this machine's control.
                System.err.println("launchElevated: refusing to elevate from a network path");
                return false;
            }
            java.nio.file.Path parent = path.getParent();
            String dir = parent != null ? parent.toString() : null;
            // Hold the executable open with FILE_SHARE_READ only: while the UAC
            // prompt is up nobody can replace or delete the binary we are about
            // to elevate (TOCTOU between path check and launch).
            guard = Kernel32.INSTANCE.CreateFile(path.toString(),
                    WinNT.GENERIC_READ, WinNT.FILE_SHARE_READ, null,
                    WinNT.OPEN_EXISTING, WinNT.FILE_ATTRIBUTE_NORMAL, null);
            if (guard == null || WinNT.INVALID_HANDLE_VALUE.equals(guard)) {
                guard = null;
                System.err.println("launchElevated: cannot lock the executable - refusing to elevate");
                return false;
            }
            com.sun.jna.platform.win32.WinDef.HINSTANCE result = Shell32Ext.INSTANCE.ShellExecute(
                    null, "runas", path.toString(), currentArgs(), dir, Shell32Ext.SW_SHOWNORMAL);
            return result != null && com.sun.jna.Pointer.nativeValue(result.getPointer()) > 32;
        } catch (Throwable t) {
            System.err.println("launchElevated failed: " + t.getMessage());
            return false;
        } finally {
            if (guard != null) {
                try { Kernel32.INSTANCE.CloseHandle(guard); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * Explicit ALLOWLIST of arguments to forward across the UAC boundary - never
     * the raw caller-controlled command line. Only portable mode must survive
     * (the elevated copy starts in the exe dir); --minimized is intentionally
     * dropped because the user is interacting with a visible window.
     */
    private static String currentArgs() {
        return PortableMode.isPortable() ? "--portable" : "";
    }

    /** Windows command-line quoting: escape backslashes before quotes/end. */
    static String quoteArg(String a) {
        if (a.isEmpty()) return "\"\"";
        boolean needsQuotes = a.indexOf(' ') >= 0 || a.indexOf('\t') >= 0 || a.indexOf('"') >= 0;
        if (!needsQuotes) return a;
        StringBuilder sb = new StringBuilder(a.length() + 2);
        sb.append('"');
        int backslashes = 0;
        for (int i = 0; i < a.length(); i++) {
            char c = a.charAt(i);
            if (c == '\\') {
                backslashes++;
            } else if (c == '"') {
                sb.append("\\".repeat(backslashes * 2 + 1)).append('"');
                backslashes = 0;
            } else {
                sb.append("\\".repeat(backslashes)).append(c);
                backslashes = 0;
            }
        }
        sb.append("\\".repeat(backslashes * 2)).append('"');
        return sb.toString();
    }
}
