package com.batterysaver.service;

import com.sun.jna.platform.win32.Advapi32Util;
import com.sun.jna.platform.win32.WinReg;
import com.batterysaver.util.SystemCommands;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Detection-only OEM charge-control probe.
 * <p>
 * READ-ONLY by construction: registry reads only, documented BIOS
 * <em>enumeration</em> WMI classes queried with Get-CimInstance only, and
 * vendor-app presence checks. It never invokes a vendor WMI method, never opens
 * an EC/ACPI device, and never writes a registry value. The threshold itself is
 * always changed by the user in the vendor's own tool or firmware setup.
 */
public final class OemChargeControlService {

    public enum Confidence { HIGH, MEDIUM, LOW }

    public record Capability(String vendor, boolean interfaceDetected, boolean vendorToolInstalled,
                             String mechanism, String currentValue, String guidance, Confidence confidence) {
        public String summary() {
            if (interfaceDetected) {
                String v = currentValue == null ? "" : " (" + currentValue + ")";
                return vendor + " charge control detected" + v + ". " + guidance;
            }
            if (vendorToolInstalled) {
                return vendor + " vendor tool is installed. If your model supports a charge limit, look in it. " + guidance;
            }
            return "No OEM charge-control interface detected. The charge reminder still works on any laptop.";
        }
    }

    private static final long CACHE_MS = 30 * 60 * 1000L;
    private static volatile Capability cached;
    private static volatile long cachedAtMs;

    private OemChargeControlService() {}

    /** Cached detection. May spawn one bounded PowerShell probe - never call on the FX thread. */
    public static Capability detect(boolean forceRefresh) {
        long now = System.currentTimeMillis();
        Capability c = cached;
        if (!forceRefresh && c != null && now - cachedAtMs < CACHE_MS) return c;
        c = probe();
        cached = c;
        cachedAtMs = now;
        return c;
    }

    private static Capability probe() {
        String manufacturer = registryString("HARDWARE\\DESCRIPTION\\System\\BIOS", "SystemManufacturer");
        String model = registryString("HARDWARE\\DESCRIPTION\\System\\BIOS", "SystemProductName");
        String m = manufacturer == null ? "" : manufacturer.toLowerCase(Locale.ROOT);
        try {
            if (m.contains("hp") || m.contains("hewlett")) return hp(model);
            if (m.contains("dell")) return dell(model);
            if (m.contains("lenovo")) return lenovo(model);
            if (m.contains("asus")) return appOnly("ASUS", model, "MyASUS", "MyASUS > Customization > Battery health charging.");
            if (m.contains("msi") || m.contains("micro-star")) return appOnly("MSI", model, "MSI Center", "MSI Center > Battery Master (supported models only).");
            if (m.contains("acer")) return appOnly("Acer", model, "Acer Care Center", "Acer Care Center > Checkup > Battery health.");
        } catch (RuntimeException | LinkageError ignored) {
            // A failed probe is "not detected", never "not supported".
        }
        return new Capability(manufacturer, false, false, "No known OEM interface", null,
                "Set a limit in your vendor's battery app or BIOS setup if your model offers one.", Confidence.LOW);
    }

    private static Capability hp(String model) {
        List<String> lines = runPowerShell(
                "$ErrorActionPreference='SilentlyContinue'; " +
                "Get-CimInstance -Namespace root\\HP\\InstrumentedBIOS -ClassName HP_BIOSEnumeration " +
                "| Where-Object { $_.Name -match 'Battery' } " +
                "| ForEach-Object { 'HP|' + $_.Name + '|' + $_.Value }");
        String current = firstValue(lines, "HP");
        boolean tool = installedApp("HP Support Assistant", "HP Power Manager");
        return new Capability("HP", current != null || tool, tool,
                "HP BIOS battery settings (InstrumentedBIOS)",
                current,
                "Change it in HP Support Assistant > Battery, or BIOS setup (F10) > Power Management.",
                current != null ? Confidence.HIGH : Confidence.LOW);
    }

    private static Capability dell(String model) {
        List<String> lines = runPowerShell(
                "$ErrorActionPreference='SilentlyContinue'; " +
                "Get-CimInstance -Namespace root\\dcim\\sysman\\biosattributes -ClassName EnumerationAttribute " +
                "| Where-Object { $_.AttributeName -match 'Battery|Charge' } " +
                "| ForEach-Object { 'DELL|' + $_.AttributeName + '|' + $_.CurrentValue }; " +
                "Get-CimInstance -Namespace root\\dcim\\sysman\\biosattributes -ClassName IntegerAttribute " +
                "| Where-Object { $_.AttributeName -match 'Battery|Charge' } " +
                "| ForEach-Object { 'DELL|' + $_.AttributeName + '|' + $_.CurrentValue }");
        String current = firstValue(lines, "DELL");
        boolean tool = installedApp("Dell Power Manager", "Dell Command | Power Manager", "Dell Optimizer");
        return new Capability("Dell", current != null || tool, tool,
                "Dell BIOS attributes (sysman\\biosattributes)",
                current,
                "Change it in Dell Power Manager / Dell Command | Power Manager, or BIOS setup.",
                current != null ? Confidence.HIGH : Confidence.LOW);
    }

    private static Capability lenovo(String model) {
        Integer start = null;
        Integer stop = null;
        for (String root : new String[]{"SOFTWARE\\Lenovo\\PWRMGRV\\Data", "SOFTWARE\\WOW6432Node\\Lenovo\\PWRMGRV\\Data"}) {
            if (start == null) start = registryInt(root, "ChargeStartPercentage");
            if (stop == null) stop = registryInt(root, "ChargeStopPercentage");
        }
        boolean tool = installedApp("Lenovo Vantage", "Lenovo Commercial Vantage", "Lenovo Legion Space");
        String current = stop == null ? null : ("stop " + stop + "%" + (start == null ? "" : " / start " + start + "%"));
        return new Capability("Lenovo", stop != null || tool, tool,
                "Lenovo Vantage charge threshold (EC mirror)", current,
                "Open Lenovo Vantage (or Commercial Vantage) > Power > Battery charge threshold.",
                stop != null ? Confidence.MEDIUM : Confidence.LOW);
    }

    private static Capability appOnly(String vendor, String model, String app, String guidance) {
        boolean tool = installedApp(app);
        return new Capability(vendor, false, tool, "Vendor application", null, guidance, Confidence.LOW);
    }

    /** First "name|value" entry for a vendor tag, formatted for display. */
    static String firstValue(List<String> lines, String vendorTag) {
        if (lines == null) return null;
        for (String l : lines) {
            String[] parts = l.split("\\|", 3);
            if (parts.length == 3 && parts[0].equals(vendorTag)
                    && !parts[1].isBlank() && !parts[2].isBlank() && !parts[2].equalsIgnoreCase("null")) {
                return parts[1].trim() + ": " + parts[2].trim();
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- helpers

    private static String registryString(String key, String value) {
        try {
            return Advapi32Util.registryGetStringValue(WinReg.HKEY_LOCAL_MACHINE, key, value);
        } catch (RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    private static Integer registryInt(String key, String value) {
        try {
            return Advapi32Util.registryGetIntValue(WinReg.HKEY_LOCAL_MACHINE, key, value);
        } catch (RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    /** Read-only uninstall-key check: does any DisplayName contain one of the names? */
    static boolean installedApp(String... names) {
        String[] roots = {
                "SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Uninstall",
                "SOFTWARE\\WOW6432Node\\Microsoft\\Windows\\CurrentVersion\\Uninstall"
        };
        for (String root : roots) {
            for (WinReg.HKEY rootKey : new WinReg.HKEY[]{WinReg.HKEY_LOCAL_MACHINE, WinReg.HKEY_CURRENT_USER}) {
                try {
                    for (String sub : Advapi32Util.registryGetKeys(rootKey, root)) {
                        String display = Advapi32Util.registryGetStringValue(rootKey, root + "\\" + sub, "DisplayName");
                        if (display == null) continue;
                        for (String name : names) {
                            if (display.toLowerCase(Locale.ROOT).contains(name.toLowerCase(Locale.ROOT))) return true;
                        }
                    }
                } catch (RuntimeException | LinkageError ignored) {
                    // Missing root or inaccessible key: just keep looking.
                }
            }
        }
        return false;
    }

    /** Runs one READ-ONLY PowerShell script and returns its trimmed output lines. */
    static List<String> runPowerShell(String script) {
        Process p = null;
        try {
            p = SystemCommands.builder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script)
                    .redirectErrorStream(true).start();
            final Process proc = p;
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            Thread drain = new Thread(() -> {
                try { proc.getInputStream().transferTo(buf); } catch (Exception ignored) {}
            }, "oem-charge-io");
            drain.setDaemon(true);
            drain.start();
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                p.waitFor(2, TimeUnit.SECONDS);
                return List.of();
            }
            drain.join(1000); // process exited: EOF is imminent
            List<String> out = new ArrayList<>();
            for (String l : buf.toString(StandardCharsets.UTF_8).split("\\R")) {
                if (!l.isBlank()) out.add(l.trim());
            }
            return out;
        } catch (Exception ex) {
            if (p != null) p.destroyForcibly();
            return List.of();
        }
    }
}
