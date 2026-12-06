package com.batterysaver.service;

import com.batterysaver.util.PortableMode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

/**
 * Write-ahead journal for the global power state this app changes.
 * <p>
 * The restore snapshots (previous power plan, previous brightness) used to live
 * only in heap, so a crash, {@code taskkill /F} or a logoff left the machine on
 * the Power Saver plan / dimmed forever with no record of the original values.
 * Every change is now recorded here BEFORE it is applied and cleared only after
 * a verified restore; {@link #reconcile(PowerPlanService, BrightnessService)}
 * runs at startup and undoes leftovers.
 * <p>
 * Single-slot by design: for brightness it keeps the earliest "previous" and
 * the latest "applied" value, which is enough to recover the pre-app baseline.
 */
public final class PowerOwnershipJournal {

    private static final Object LOCK = new Object();
    private static final String FILE_NAME = "power-ownership.properties";

    private PowerOwnershipJournal() {}

    public record Snapshot(String planPrevious, String planApplied,
                           int brightnessPrevious, int brightnessApplied) {
        public boolean hasPlan() {
            return planPrevious != null && !planPrevious.isBlank()
                    && planApplied != null && !planApplied.isBlank();
        }

        public boolean hasBrightness() {
            return brightnessPrevious >= 0 && brightnessApplied >= 0;
        }

        public boolean isEmpty() {
            return !hasPlan() && !hasBrightness();
        }
    }

    private static final Snapshot EMPTY = new Snapshot(null, null, -1, -1);

    private static volatile Path testFile;

    /** For tests only: redirect the journal to a temp path. */
    static void setFileForTest(Path p) {
        testFile = p;
    }

    private static Path file() {
        Path override = testFile;
        if (override != null) return override;
        Path dir = PortableMode.getConfigPath().getParent();
        return (dir != null ? dir : Path.of(".")).resolve(FILE_NAME);
    }

    /** Record a power-plan change BEFORE applying it (applied may be null until known). */
    public static void recordPlan(String previous, String applied) {
        synchronized (LOCK) {
            Snapshot s = readLocked();
            writeLocked(new Snapshot(previous, applied, s.brightnessPrevious(), s.brightnessApplied()));
        }
    }

    public static void clearPlan() {
        synchronized (LOCK) {
            Snapshot s = readLocked();
            if (s.hasBrightness()) {
                writeLocked(new Snapshot(null, null, s.brightnessPrevious(), s.brightnessApplied()));
            } else {
                deleteLocked();
            }
        }
    }

    /** Record a brightness change BEFORE writing it; keeps the earliest previous value. */
    public static void recordBrightness(int previous, int applied) {
        synchronized (LOCK) {
            Snapshot s = readLocked();
            int keepPrevious = s.hasBrightness() ? s.brightnessPrevious() : previous;
            writeLocked(new Snapshot(s.planPrevious(), s.planApplied(), keepPrevious, applied));
        }
    }

    public static void clearBrightness() {
        synchronized (LOCK) {
            Snapshot s = readLocked();
            if (s.hasPlan()) {
                writeLocked(new Snapshot(s.planPrevious(), s.planApplied(), -1, -1));
            } else {
                deleteLocked();
            }
        }
    }

    public static Snapshot read() {
        synchronized (LOCK) {
            return readLocked();
        }
    }

    /**
     * Undo leftovers from a previous crash/kill. Must run at startup, before the
     * pollers start. Only restores when the current value is still the one WE
     * applied - a user/system change since then is never overwritten.
     */
    public static void reconcile(PowerPlanService plans, BrightnessService brightness) {
        Snapshot s = read();
        if (s == null || s.isEmpty()) return;
        if (s.hasPlan()) {
            try {
                String now = plans.getActivePlanGuid();
                if (now == null || !s.planApplied().equalsIgnoreCase(now)) {
                    clearPlan(); // somebody else changed it - nothing of ours left
                } else if (plans.activatePlanVerified(s.planPrevious())) {
                    clearPlan();
                    System.err.println("Recovered the power plan left behind by a previous crash: " + s.planPrevious());
                } else {
                    System.err.println("Could not recover the previous power plan " + s.planPrevious()
                            + " - keeping the journal for the next launch");
                }
            } catch (Exception e) {
                System.err.println("Power ownership recovery failed: " + e.getMessage());
            }
        }
        if (s.hasBrightness()) {
            try {
                int current = brightness.getBrightness();
                if (current == s.brightnessApplied()) {
                    brightness.setBrightness(s.brightnessPrevious());
                    System.err.println("Recovered brightness left dimmed by a previous crash");
                }
                clearBrightness();
            } catch (UnsupportedOperationException ignored) {
                // No WMI brightness: nothing to restore, drop the entry.
                clearBrightness();
            } catch (Exception e) {
                System.err.println("Brightness recovery failed: " + e.getMessage());
            }
        }
    }

    private static Snapshot readLocked() {
        Path f = file();
        if (!Files.isRegularFile(f)) return EMPTY;
        Properties p = new Properties();
        try (var in = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
            p.load(in);
        } catch (IOException e) {
            return EMPTY;
        }
        return new Snapshot(
                p.getProperty("plan.previous"),
                p.getProperty("plan.applied"),
                parseInt(p.getProperty("brightness.previous")),
                parseInt(p.getProperty("brightness.applied")));
    }

    private static int parseInt(String v) {
        if (v == null) return -1;
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void writeLocked(Snapshot s) {
        Properties p = new Properties();
        if (s.hasPlan()) {
            p.setProperty("plan.previous", s.planPrevious());
            p.setProperty("plan.applied", s.planApplied());
        }
        if (s.hasBrightness()) {
            p.setProperty("brightness.previous", Integer.toString(s.brightnessPrevious()));
            p.setProperty("brightness.applied", Integer.toString(s.brightnessApplied()));
        }
        Path f = file();
        Path tmp = null;
        try {
            Path dir = f.getParent();
            if (dir != null) Files.createDirectories(dir);
            tmp = Files.createTempFile(f.getParent(), "power-ownership-", ".tmp");
            try (var out = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                p.store(out, "Pacekiln power ownership journal - do not edit");
            }
            try {
                Files.move(tmp, f, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
            }
            tmp = null;
        } catch (IOException e) {
            System.err.println("Power ownership journal write failed: " + e.getMessage());
        } finally {
            if (tmp != null) {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            }
        }
    }

    private static void deleteLocked() {
        try {
            Files.deleteIfExists(file());
        } catch (IOException ignored) {
        }
    }
}
