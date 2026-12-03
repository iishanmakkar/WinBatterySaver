package com.batterysaver.service;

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
 * modified): `/requests`, `/sleepstudy`, `/energy`. `/requests` + `/sleepstudy`
 * may require admin on some systems; degrades gracefully.
 */
public class WakeLockService {

    public record WakeReport(String requests, String note, boolean available) {}

    /** `powercfg /requests`: apps/drivers currently requesting SYSTEM/DISPLAY/AWAYMODE/EXECUTION. */
    public String powerRequests() {
        return runCapture("powercfg", "/requests");
    }

    /** `powercfg /sleepstudy` writes an HTML to temp + parses nothing; we just return raw text availability. */
    public boolean sleepStudySupported() {
        // We don't generate a sleep study automatically (it writes a file); expose hint.
        return true;
    }

    /** Best-effort read-only wake report. Never blocks; safe. */
    public WakeReport report() {
        String req = powerRequests();
        boolean available = req != null && !req.isBlank();
        String note = available
                ? "These are apps/drivers asking Windows to stay awake. Closing or reconfiguring them saves sleep drain."
                : "No wake requests detected, or `powercfg /requests` needs Administrator.";
        return new WakeReport(available ? req : "", note, available);
    }

    /** Parse which sections have any request. */
    public List<String> sectionsWithRequests() {
        List<String> out = new ArrayList<>();
        String raw = powerRequests();
        if (raw == null) return out;
        String current = null;
        for (String line : raw.split("\\R")) {
            String l = line.trim();
            if (l.isEmpty()) { current = null; continue; }
            if (l.endsWith(":") || l.toUpperCase().equals(l)) {
                // section header like "DISPLAY:", "SYSTEM:", "AWAYMODE:", "EXECUTION:"
                current = l.replace(":", "").trim();
                continue;
            }
            if (current != null && !l.equalsIgnoreCase("None.") && !l.equalsIgnoreCase("None")) {
                String key = current;
                if (!out.contains(key)) out.add(key);
            }
        }
        return out;
    }

    private String runCapture(String... cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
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
            if (!finished) { p.destroyForcibly(); return null; }
            reader.join(300);
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }
}
