package com.batterysaver.service;

import com.sun.jna.platform.win32.Advapi32Util;
import com.sun.jna.platform.win32.WinReg;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Manages Windows startup registration via HKCU\Software\Microsoft\Windows\CurrentVersion\Run.
 * HKCU is user-writable without admin, so this works on standard accounts.
 * Disabled/greyed out in portable mode.
 */
public class StartupService {
    private final String KEY;
    private final String APPROVED_KEY;

    public StartupService() {
        this("Software\\Microsoft\\Windows\\CurrentVersion\\Run",
                "Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\StartupApproved\\Run");
    }

    StartupService(String runKey, String approvalKey) {
        KEY = runKey;
        APPROVED_KEY = approvalKey;
    }
    // Must match the name used by build.gradle's generateAutoStartScript, otherwise
    // two different Run entries can coexist and double-start the app.
    private static final String VALUE = "WindowsBatterySaver";
    // Legacy entry written by older builds of this app
    private static final String LEGACY_VALUE = "BatterySaver";

    public void enable(String exePath) {
        enableInternal(exePath, true);
    }

    /**
     * @param clearApproval true only for an explicit user enable. Automatic
     *                      self-heal passes false so a Task Manager disable
     *                      preference is never silently overridden.
     */
    private void enableInternal(String exePath, boolean clearApproval) {
        if (exePath == null || exePath.isBlank()) {
            throw new IllegalArgumentException("exePath must not be blank");
        }
        // Reject quote injection into the Run entry.
        if (exePath.contains("\"")) throw new IllegalArgumentException("exePath must not contain a quote");
        // Quote path and add --minimized so Main starts to tray without flashing window
        String cmd = "\"" + exePath + "\" --minimized";
        Advapi32Util.registrySetStringValue(WinReg.HKEY_CURRENT_USER, KEY, VALUE, cmd);
        if (clearApproval) {
            // Explicit enable: clear Task Manager's disabled flag. Without this the
            // checkbox could say ON while Windows silently skips the launch forever.
            removeApprovalFlag(VALUE);
        }
        // Clean up a legacy entry only when it actually points at this app.
        try {
            if (legacyPointsAtUs()) {
                Advapi32Util.registryDeleteValue(WinReg.HKEY_CURRENT_USER, KEY, LEGACY_VALUE);
                removeApprovalFlag(LEGACY_VALUE);
            }
        } catch (Exception ignored) {}
    }

    private String legacyCommand() {
        try {
            if (Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, KEY, LEGACY_VALUE)) {
                return Advapi32Util.registryGetStringValue(WinReg.HKEY_CURRENT_USER, KEY, LEGACY_VALUE);
            }
        } catch (Exception ignored) {}
        return null;
    }

    /** True only when the generic legacy value points at a known Pacekiln executable. */
    private boolean legacyPointsAtUs() {
        String exe = extractExePath(legacyCommand());
        if (exe == null || exe.isBlank()) return false;
        String base = exe.substring(Math.max(exe.lastIndexOf('\\'), exe.lastIndexOf('/')) + 1)
                .toLowerCase(java.util.Locale.ROOT);
        return base.equals("pacekiln.exe") || base.equals("windowsbatterysaver.exe")
                || base.equals("batterysaver.exe") || base.equals("wbs.exe");
    }

    public void disable() {
        // Our own entry: always remove.
        removeApprovalFlag(VALUE);
        try {
            if (Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, KEY, VALUE)) {
                Advapi32Util.registryDeleteValue(WinReg.HKEY_CURRENT_USER, KEY, VALUE);
            }
        } catch (Exception e) {
            System.err.println("StartupService.disable failed: " + e.getMessage());
        }
        // Legacy generic name: touch it (value or approval flag) only if it is ours.
        if (legacyPointsAtUs()) {
            removeApprovalFlag(LEGACY_VALUE);
            try {
                Advapi32Util.registryDeleteValue(WinReg.HKEY_CURRENT_USER, KEY, LEGACY_VALUE);
            } catch (Exception e) {
                System.err.println("StartupService.disable legacy failed: " + e.getMessage());
            }
        }
    }

    public boolean isEnabled() {
        try {
            // The legacy value only counts when it points at US: a foreign
            // "BatterySaver" entry must not make the checkbox show ON.
            return Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, KEY, VALUE)
                    || (Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, KEY, LEGACY_VALUE)
                        && legacyPointsAtUs());
        } catch (Exception e) {
            return false;
        }
    }

    public String getRegisteredCommand() {
        try {
            if (Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, KEY, VALUE)) {
                return Advapi32Util.registryGetStringValue(WinReg.HKEY_CURRENT_USER, KEY, VALUE);
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * True when a Run entry exists but no longer points at a valid exe (app
     * moved, uninstalled copy deleted) - Windows would silently fail to launch
     * us at logon. The Settings checkbox shows ON in this state, so callers
     * repair it by re-registering with the current path.
     */
    public boolean isRegisteredStale() {
        String cmd = getRegisteredCommand();
        if (cmd == null || cmd.isBlank()) return false;
        String exe = extractExePath(cmd);
        return exe == null || !isRegularFileQuietly(exe);
    }

    /** Registry values are user-writable: a malformed path must read as stale, not crash the UI. */
    private static boolean isRegularFileQuietly(String exe) {
        try {
            return Files.isRegularFile(Path.of(exe));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * True when Task Manager's Startup tab has our entry toggled OFF. Windows
     * records that in Explorer\\StartupApproved\\Run without touching the Run
     * key itself - so isEnabled() can say "registered" while Windows silently
     * skips the launch at logon. Bit0 of the first byte set = disabled.
     */
    public boolean isDisabledByTaskManager() {
        return approvedFlagSet(VALUE);
    }

    /** True when the legacy value name has a leftover approval-flag entry. */
    public boolean hasLegacyApprovalEntry() {
        return approvedFlagSet(LEGACY_VALUE);
    }

    private boolean approvedFlagSet(String valueName) {
        try {
            if (!Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, APPROVED_KEY, valueName)) {
                return false;
            }
            byte[] flag = Advapi32Util.registryGetBinaryValue(WinReg.HKEY_CURRENT_USER, APPROVED_KEY, valueName);
            return flag != null && flag.length >= 1 && (flag[0] & 0x01) != 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** Deletes a StartupApproved flag entry, which re-enables the logon launch. */
    private void removeApprovalFlag(String valueName) {
        try {
            if (Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, APPROVED_KEY, valueName)) {
                Advapi32Util.registryDeleteValue(WinReg.HKEY_CURRENT_USER, APPROVED_KEY, valueName);
            }
        } catch (Exception e) {
            System.err.println("StartupService.removeApprovalFlag failed: " + e.getMessage());
        }
    }

    /**
     * Extract the exe path from a registered command: the first quoted token,
     * or the text before " --minimized" for unquoted legacy entries.
     */
    static String extractExePath(String cmd) {
        if (cmd == null) return null;
        String c = cmd.trim();
        if (c.startsWith("\"")) {
            int end = c.indexOf('"', 1);
            if (end > 1) return c.substring(1, end);
            return null;
        }
        int cut = c.indexOf(" --");
        return cut > 0 ? c.substring(0, cut).trim() : (c.isEmpty() ? null : c);
    }

    /**
     * Self-heal autostart at app launch. Runs automatically so the checkbox in
     * Settings stays truthful even if the user never opens Settings: a missing
     * entry (or one pointing at a moved/updated/old copy) is re-registered to
     * the CURRENT exe path, but only when the saved setting wants autostart.
     *
     * @return "enabled", "repaired", or "off" (diagnostic string, also logged)
     */
    public String ensureRegistered(String exePath, boolean wantsAutoStart) {
        String result;
        try {
            if (!wantsAutoStart) {
                // Setting is off - make sure no stale entry lingers from an old build
                if (isEnabled()) {
                    disable();
                    result = "off (removed stale entry)";
                } else {
                    result = "off";
                }
            } else if (exePath == null || exePath.isBlank()) {
                // Dev run (java.exe): never register a JVM; keep any real entry untouched
                result = isEnabled() ? "enabled (dev run - existing entry kept)" : "off (dev run)";
            } else {
                String cmd = getRegisteredCommand();
                String registeredExe = cmd != null ? extractExePath(cmd) : null;
                boolean pointsAtUs = registeredExe != null
                        && registeredExe.equalsIgnoreCase(exePath)
                        && isRegularFileQuietly(registeredExe);
                if (!pointsAtUs) {
                    // Self-heal repair must preserve a Task Manager disable.
                    enableInternal(exePath, false);
                    result = cmd == null ? "enabled (first run)" : "repaired (path changed)";
                } else {
                    result = "enabled";
                }
                if (isDisabledByTaskManager()) result += " (disabled in Task Manager)";
                // Clean a legacy approval flag only when that entry is ours.
                if (hasLegacyApprovalEntry() && legacyPointsAtUs()) {
                    removeApprovalFlag(LEGACY_VALUE);
                }
            }
        } catch (Exception e) {
            result = "failed: " + e.getMessage();
            System.err.println("StartupService.ensureRegistered: " + result);
        }
        System.out.println("Auto-start: " + result);
        return result;
    }
}
