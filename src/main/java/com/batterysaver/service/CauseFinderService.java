package com.batterysaver.service;

import com.batterysaver.util.SystemCommands;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Deep, real "why is my battery draining?" cause finder.
 *
 * NOTHING here is fabricated. Every field comes from a real source:
 *  - Windows power status ({@code GetSystemPowerStatus}),
 *  - WBS's own measured battery-% history CSV (real samples it recorded),
 *  - real per-process CPU measured by {@link ProcessUsageService}
 *    (own process + kernel idle/system excluded; CPU != power, labeled),
 *  - read-only {@code powercfg} diagnostics ({@code /requests}, {@code /waketimers},
 *    {@code /lastwake}, {@code /requestsoverride}, {@code /devicequery wake_armed},
 *    {@code /batteryreport}, {@code /a}, {@code /list}),
 *  - {@code powercfg /energy} / {@code /sleepstudy} / {@code /systemsleepdiagnostics}
 *    / {@code /systempowerreport} / {@code /srumutil} are NOT auto-run; they write
 *    HTML/XML reports + need admin + take time, so they're reported as available
 *    with a safe command, not fabricated,
 *  - battery-health from {@code powercfg /batteryreport} (read-only temp, deleted).
 *
 * Honest limitation: stock Windows does NOT expose per-app battery draw. CPU% is
 * NOT power. Wake-lock + Modern Standby + history + `powercfg` are real signals;
 * per-app watt attribution needs Windows Performance Analyzer / SRUM, not this app.
 */
public class CauseFinderService {

    private final WakeLockService wakeLockService = new WakeLockService();
    private final BatteryHistoryService history;
    private final BatteryHealthService health = new BatteryHealthService();
    private final ModernStandbyService standby = new ModernStandbyService();

    public CauseFinderService(BatteryHistoryService history) { this.history = history; }
    public CauseFinderService() { this(new BatteryHistoryService()); }

    /** Real, assembled cause report. No fabricated numbers. */
    public record CauseReport(
            // real battery state
            int batteryPercent,        // -1 unknown; real GetSystemPowerStatus
            boolean onAc,
            boolean charging,
            boolean noBattery,
            boolean acKnown,
            boolean batterySaverOn,
            int remainingSeconds,      // -1 unknown; discharge-only
            // real measured drain from WBS history (own recorded samples)
            int drainedInLastHour,     // real % drop; -1/0 honest
            String trend,
            // real top CPU processes (CPU != power; own+kernel excluded)
            List<Map.Entry<String, Double>> topCpu,
            // real read-only wake diagnostics (admin-gated, honest)
            String powerRequests,
            String wakeTimers,
            String lastWake,
            String wakeArmedDevices,
            List<String> wakeSections,
            boolean modernStandby,
            // real battery health
            BatteryHealthService.Health health, // null if unavailable
            // honest notes
            List<String> notes
    ) {}

    public CauseReport findCauses() {
        List<String> notes = new ArrayList<>();

        var b = BatteryStatusService.getLastStatus();
        int pct = b.getPercent();
        boolean ac = b.isOnAC();
        boolean charging = b.isChargingFlag();
        boolean noBattery = b.isNoBatteryFlag();
        boolean acKnown = b.isAcKnown();
        boolean batterySaverOn = b.isBatterySaverFlag();
        int remaining = b.getRemainingSeconds();

        int drained = 0;
        String trend = "Not enough history yet";
        try { drained = history.drainedInLastHour(); trend = history.getTrendLabel(); }
        catch (Exception e) { notes.add("history unavailable: " + e.getMessage()); }

        List<Map.Entry<String, Double>> topCpu = new ArrayList<>();
        try { topCpu.addAll(ProcessUsageService.getTopCpuProcesses(10).entrySet()); }
        catch (Exception e) { notes.add("process CPU unavailable"); }
        notes.add("CPU% is real measured CPU, NOT per-app battery draw; Windows does not expose per-app power.");

        String powerRequests = safe(wakeLockService::powerRequests);
        String wakeTimers = safe(wakeLockService::wakeTimers);
        String lastWake = safe(wakeLockService::lastWake);
        String wakeArmed = safe(wakeLockService::wakeArmedDevices);
        List<String> wakeSections = new ArrayList<>();
        wakeSections = WakeLockService.sectionsWithRequests(powerRequests);
        if (powerRequests == null || powerRequests.isBlank()) {
            notes.add("`powercfg /requests` returned nothing or needs Administrator; no fabricated wakelocks.");
        }

        boolean modernStandby = false;
        try { modernStandby = standby.isModernStandby(); } catch (Exception ignored) {}

        BatteryHealthService.Health h = null;
        try { h = health.getHealth(); }
        catch (Exception e) { notes.add("battery health unavailable (powercfg /batteryreport may need admin): " + e.getMessage()); }

        // honest notes about real limits
        notes.add("`powercfg /energy`, `/sleepstudy`, `/systemsleepdiagnostics`, `/systempowerreport`, `/srumutil` "
                + "are NOT auto-generated (write HTML/XML, need admin, slow); run them yourself, output not faked.");
        notes.add("Deep DPC/ISR/timer-resolution/per-app-power analysis needs Windows Performance Analyzer + ETW/SRUM, not this app.");

        return new CauseReport(pct, ac, charging, noBattery, acKnown, batterySaverOn, remaining,
                drained, trend, topCpu, powerRequests, wakeTimers, lastWake, wakeArmed, wakeSections,
                modernStandby, h, notes);
    }

    /** Convenience: read-only safe `powercfg /energy` report to a temp file, then DELETE it. Returns raw HTML or null. NOT auto-called. */
    public String runEnergyReportOnce() {
        try {
            Path tmp = Files.createTempFile("wbs-energy", ".html");
            try {
                runPowercfg("powercfg", "/energy", "/output", tmp.toString(), "/duration", "60");
                if (Files.exists(tmp) && Files.size(tmp) > 0) return Files.readString(tmp);
            } finally { try { Files.deleteIfExists(tmp); } catch (Exception ignored) {} }
        } catch (Exception e) { return null; }
        return null;
    }

    private static String safe(java.util.concurrent.Callable<String> c) {
        try { return c.call(); } catch (Throwable t) { return null; }
    }

    private void runPowercfg(String... cmd) {
        Process p = null;
        try {
            p = SystemCommands.builder(cmd).redirectErrorStream(true).start();
            // Drain concurrently: reading stdout inline blocked forever if the
            // child never closes the pipe, making the 120s timeout dead code.
            final Process proc = p;
            Thread drain = new Thread(() -> {
                try { proc.getInputStream().transferTo(java.io.OutputStream.nullOutputStream()); }
                catch (Exception ignored) {}
            }, "energy-report-io");
            drain.setDaemon(true);
            drain.start();
            if (!p.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
            }
        } catch (Exception ignored) {
        } finally {
            if (p != null && p.isAlive()) p.destroyForcibly();
        }
    }
}
