package com.batterysaver.service;

import com.batterysaver.util.SystemCommands;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.concurrent.TimeUnit;

/**
 * Detects Modern Standby (S0 low-power idle) via powercfg /a.
 * 2020+ ultrabooks use S0 instead of S3; Power Saver scheme behaves slightly differently.
 */
public class ModernStandbyService {

    private Boolean cachedResult;

    public synchronized boolean isModernStandby() {
        if (cachedResult != null) return cachedResult;
        String out = runCapture("powercfg", "/a");
        // Cache only a successful read: a timeout/EDR block must not become a
        // permanent "no Modern Standby" answer for the whole session.
        if (out == null) return false;
        cachedResult = parseModernStandby(out);
        return cachedResult;
    }

    /**
     * True only when "Standby (S0 Low Power Idle)" is listed in the AVAILABLE
     * section. powercfg /a also lists it under "not available" on S3-only
     * hardware ("The system firmware does not support this"), which the old
     * substring check misread as Modern Standby. Section headers are unindented
     * and the available section always comes first, so this works without
     * depending on the localized header text.
     */
    static boolean parseModernStandby(String out) {
        if (out == null) return false;
        boolean availableSection = false;
        boolean firstSection = true;
        for (String raw : out.split("\\R")) {
            if (raw.isBlank()) continue;
            if (!Character.isWhitespace(raw.charAt(0))) {
                // Section header: the first one is "available", the rest are not.
                availableSection = firstSection;
                firstSection = false;
                continue;
            }
            if (!availableSection) continue;
            String line = raw.toLowerCase(java.util.Locale.ROOT);
            // "(S0" is a language-neutral state token; "Low Power Idle" is localized.
            if (line.contains("(s0")) return true;
        }
        return false;
    }

    public String getNote() {
        if (isModernStandby()) {
            return "Modern Standby (S0 Low Power Idle) detected - brightness/throttle behavior may differ slightly on this device.";
        }
        return null;
    }

    private String runCapture(String... cmd) {
        try {
            ProcessBuilder pb = SystemCommands.builder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            StringBuilder sb = new StringBuilder();
            // Drain on a daemon thread so the timeout can actually fire
            Thread reader = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line).append("\n");
                } catch (Exception ignored) {}
            }, "standby-io");
            reader.setDaemon(true);
            reader.start();
            boolean finished = p.waitFor(3, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                p.waitFor(2, TimeUnit.SECONDS); // reap - no zombie child
                return null;
            }
            reader.join(300);
            return sb.toString();
        } catch (Exception e) {
            System.err.println("ModernStandby check failed: " + e.getMessage());
            return null;
        }
    }
}
