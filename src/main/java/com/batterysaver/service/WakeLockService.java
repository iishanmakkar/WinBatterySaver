package com.batterysaver.service;

import com.batterysaver.util.SystemCommands;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Read-only diagnostics for the #1 real-world battery complaint: "battery drains
 * while asleep / fast". Surfaces what's keeping the system awake WITHOUT changing
 * anything (no wake-lock forcing, no `powercfg /requestsoverride`, no registry).
 *
 * Uses documented `powercfg` read-only switches (output text is read; nothing is
 * modified): `/requests`, `/waketimers`, `/lastwake`, `/requestsoverride`,
 * `/devicequery wake_armed`. These may require admin on some systems; degrades
 * gracefully. `/sleepstudy` and `/energy` are user-triggered elsewhere, not here.
 */
public class WakeLockService {

    public record WakeReport(String requests, String note, boolean available) {}

    /** `powercfg /requests`: apps/drivers currently requesting SYSTEM/DISPLAY/AWAYMODE/EXECUTION. */
    public String powerRequests() {
        return runCapture("powercfg", "/requests");
    }

    /** `powercfg /waketimers`: scheduled wake timers (read-only). */
    public String wakeTimers() { return runCapture("powercfg", "/waketimers"); }

    /** `powercfg /lastwake`: what last woke the system (read-only). */
    public String lastWake() { return runCapture("powercfg", "/lastwake"); }

    /** `powercfg /requestsoverride` listing (read-only). NOTE: we never add/remove overrides. */
    public String requestOverrides() { return runCapture("powercfg", "/requestsoverride"); }

    /** `powercfg /devicequery wake_armed`: devices that can wake the system (read-only). */
    public String wakeArmedDevices() { return runCapture("powercfg", "/devicequery", "wake_armed"); }

    /** `powercfg /systemsleepdiagnostics` (SleepStudy-style; read-only; may need admin; writes its own HTML). */
    public boolean systemSleepDiagnosticsSupported() { return true; }

    /** `powercfg /sleepstudy` is NOT auto-generated (it writes an HTML file + can drain); call only on user action. */
    public boolean sleepStudySupported() {
        // We do not auto-generate sleepstudy; expose hint.
        return true;
    }

    /** Best-effort read-only wake report. Never blocks; safe. */
    public WakeReport report() {
        String req = powerRequests();
        boolean available = req != null && !req.isBlank()
                && !req.toLowerCase(java.util.Locale.ROOT).contains("requires administrator")
                && !req.toLowerCase(java.util.Locale.ROOT).contains("elevated");
        String note = available
                ? "These are apps/drivers asking Windows to stay awake. Closing or reconfiguring them saves sleep drain."
                : "No wake requests detected, or `powercfg /requests` needs Administrator.";
        return new WakeReport(available ? req : "", note, available);
    }

    /** Parse which sections have any request. */
    public List<String> sectionsWithRequests() {
        return sectionsWithRequests(powerRequests());
    }

    public static List<String> sectionsWithRequests(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) return out;
        String current = null;
        for (String line : raw.split("\\R")) {
            String l = line.trim();
            if (l.isEmpty()) { current = null; continue; }
            if (l.endsWith(":")) {
                // section header like "DISPLAY:", "SYSTEM:", "AWAYMODE:", "EXECUTION:"
                current = l.replace(":", "").trim();
                continue;
            }
            // powercfg output is localized ("None.", "Keine.", "Aucune."), so never
            // compare against an English sentinel. A real request line is a
            // [PROCESS]/[DRIVER]/[SERVICE] tag or a device path, which every
            // localized "none" marker lacks.
            if (current != null && looksLikeRequest(l)) {
                String key = current;
                if (!out.contains(key)) out.add(key);
            }
        }
        return out;
    }

    /** True when a section body line is an actual request entry, not a localized "none" marker. */
    static boolean looksLikeRequest(String line) {
        String l = line.toLowerCase(java.util.Locale.ROOT);
        return line.startsWith("[") || line.contains("\\")
                || l.endsWith(".exe") || l.endsWith(".sys") || l.endsWith(".dll");
    }

    private String runCapture(String... cmd) {
        try {
            ProcessBuilder pb = SystemCommands.builder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            StringBuilder sb = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line).append("\n");
                } catch (Exception ignored) {}
            }, "wakelock-io");
            reader.setDaemon(true);
            reader.start();
            boolean finished = p.waitFor(4, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                p.waitFor(2, TimeUnit.SECONDS); // reap - no zombie child
                return null;
            }
            reader.join(300);
            return p.exitValue() == 0 ? sb.toString() : null;
        } catch (Exception e) {
            return null;
        }
    }
}
