package com.batterysaver.service;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Properties;
import com.batterysaver.util.SystemCommands;
import com.sun.jna.platform.win32.Advapi32Util;
import com.sun.jna.platform.win32.WinReg;

/** Local, on-demand diagnostics shared by the inspection view and its export. */
public final class WindowsInspection {
    private WindowsInspection() {}

    public static String report(BatteryHistoryService history) throws java.io.IOException {
        var result = new StringBuilder("Pacekiln for Windows\n").append(Instant.now()).append('\n');
        result.append(System.getProperty("os.name")).append(" ").append(System.getProperty("os.version"));
        result.append("\nLogical processors: ").append(Runtime.getRuntime().availableProcessors());
        var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        result.append("\nPacekiln Java heap used: ").append(heap.getUsed() >> 20).append(" MiB");
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
            result.append("\nPhysical memory free / total: ").append(os.getFreeMemorySize() >> 20)
                    .append(" / ").append(os.getTotalMemorySize() >> 20).append(" MiB");
        }
        var volume = Files.getFileStore(Path.of(System.getProperty("java.home")));
        result.append("\nApplication volume available / total: ").append(volume.getUsableSpace() >> 30)
                .append(" / ").append(volume.getTotalSpace() >> 30).append(" GiB");
        String build = windowsBuild();
        if (build != null) result.append("\nWindows build: ").append(build);
        result.append("\nWindows Energy Meter counters: ").append(energyMeterStatus());
        result.append('\n').append(WindowsHardwareCapabilities.format(WindowsHardwareCapabilities.read()));
        try {
            // The Windows volume serial distinguishes drives even when their letter changes.
            String serial = String.valueOf(volume.getAttribute("volume:vsn"));
            result.append(compareInspection(history.getHistoryFile().resolveSibling("inspection.properties"),
                    serial, volume.getTotalSpace() - volume.getUnallocatedSpace(), build, Instant.now()));
        } catch (java.io.IOException | RuntimeException ex) {
            result.append("\nInspection comparison unavailable.");
        }
        var samples = history.readAll();
        result.append("\nBattery history samples: ").append(samples.size());
        for (int i = samples.size() - 1; i > 0; i--) {
            var after = samples.get(i);
            var before = samples.get(i - 1);
            long hours = Duration.between(before.timestamp(), after.timestamp()).toHours();
            if (hours >= 4 && !after.timestamp().isAfter(before.timestamp().plus(Duration.ofHours(16))) && !before.onAC() && !after.onAC()
                    && before.percent() >= after.percent() && after.percent() >= 0 && before.percent() <= 100) {
                return result.append("\nLatest long gap with both endpoints on battery: ")
                        .append(before.percent()).append("% to ").append(after.percent()).append("% over ")
                        .append(hours).append(" whole hours. Sleep and charging during the gap are unknown.").toString();
            }
        }
        return result.append("\nNo qualifying 4–16 hour battery observation gap.").toString();
    }

    private static String windowsBuild() {
        String key = "SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion";
        try {
            String build = Advapi32Util.registryGetStringValue(WinReg.HKEY_LOCAL_MACHINE, key, "CurrentBuildNumber");
            int revision = Advapi32Util.registryGetIntValue(WinReg.HKEY_LOCAL_MACHINE, key, "UBR");
            return build + "." + revision;
        } catch (RuntimeException | LinkageError unavailable) { return null; }
    }

    /**
     * Capability probe only. Energy Meter counters are optional and hardware/OS
     * dependent. No wattage is estimated when Windows does not expose them.
     */
    static String energyMeterStatus() {
        if (!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")) {
            return "unavailable (Windows only)";
        }
        Process process = null;
        try {
            process = SystemCommands.builder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                    "if (Get-Counter -ListSet 'Energy Meter' -ErrorAction SilentlyContinue) { 'available' } else { 'unavailable' }")
                    .redirectErrorStream(true).start();
            // Drain concurrently: waiting first can deadlock on a full pipe.
            final Process proc = process;
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            Thread drain = new Thread(() -> {
                try { proc.getInputStream().transferTo(buf); } catch (Exception ignored) {}
            }, "energy-meter-io");
            drain.setDaemon(true);
            drain.start();
            if (!process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
                return "unavailable (probe timed out)";
            }
            drain.join(300);
            String output = buf.toString().trim();
            if (process.exitValue() == 0 && output.equalsIgnoreCase("available")) return "available";
            return "unavailable";
        } catch (Exception ex) {
            if (process != null) process.destroyForcibly();
            return "unavailable";
        }
    }

    static synchronized String compareInspection(Path file, String serial, long used, String build, Instant now)
            throws java.io.IOException {
        var previous = new Properties();
        if (Files.isRegularFile(file)) {
            try (var input = Files.newInputStream(file)) { previous.load(input); }
            catch (IllegalArgumentException malformed) { previous.clear(); }
        }
        String comparison = "\nVolume baseline recorded for the next inspection.";
        if (serial.equals(previous.getProperty("volume"))) {
            try {
                long oldUsed = Long.parseLong(previous.getProperty("used"));
                Instant observed = Instant.parse(previous.getProperty("time", ""));
                comparison = String.format(java.util.Locale.ROOT,
                        "\nVolume space used since %s: %+.1f MiB", observed, (used - oldUsed) / 1048576.0);
                String oldBuild = previous.getProperty("build");
                if (oldBuild != null && build != null && !oldBuild.equals(build)) {
                    comparison += "\nWindows build changed between inspections: " + oldBuild + " to " + build;
                }
            } catch (NumberFormatException | java.time.format.DateTimeParseException invalidBaseline) {
                // Replace a damaged baseline with the current observation.
            }
        }
        Properties current = new Properties();
        current.setProperty("time", now.toString());
        current.setProperty("volume", serial);
        current.setProperty("used", Long.toString(used));
        if (build != null) current.setProperty("build", build);
        Path directory = file.toAbsolutePath().getParent();
        Files.createDirectories(directory);
        Path temp = Files.createTempFile(directory, "inspection-", ".tmp");
        try {
            try (var output = Files.newOutputStream(temp)) { current.store(output, null); }
            try {
                Files.move(temp, file, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } finally { Files.deleteIfExists(temp); }
        return comparison;
    }
}
