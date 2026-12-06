package com.batterysaver.service;

import java.util.Map;

/**
 * One-click "Save Battery Now" optimizer.
 *
 * Kernel-safe + gaming-safe by design. What it does:
 *  - enables Windows Power Saver (restorable snapshot; shares app-wide instance),
 *  - optionally dims brightness (non-fatal; skipped on unsupported displays /
 *    while a fullscreen game or presentation is active).
 *
 * What it deliberately does NOT do (removed; they hurt more than they help and
 * are not safe on gaming laptops):
 *  - NO RAM trimming / EmptyWorkingSet / SetProcessWorkingSetSize. Windows
 *    manages memory; forcing working-set trims causes hard-fault storms,
 *    disk thrash and stutters, and can hang fullscreen apps.
 *  - NO killing/closing user processes.
 *  - NO priority-class changes, NO thread suspension, NO kernel calls.
 *  - NO throttling itself (EcoQoS is handled by the consolidated engine).
 *
 * On a fullscreen game / presentation, brightness changes are skipped so the
 * player is never disturbed (battery saving must not cost frames).
 */
public class BatteryOptimizerService {

    public static class Result {
        public final boolean powerSaverEnabled;
        public final boolean brightnessLowered;
        public final boolean skippedForGaming;
        public Result(boolean ps, boolean bright, boolean gaming) {
            this.powerSaverEnabled = ps;
            this.brightnessLowered = bright;
            this.skippedForGaming = gaming;
        }
        public String summary() {
            String base = "Power Saver " + (powerSaverEnabled ? "ON" : "no change")
                    + ", Brightness " + (brightnessLowered ? "lowered" : "unchanged");
            if (skippedForGaming) base += " (brightness skipped - fullscreen app active)";
            return base;
        }
    }

    private final PowerSaverModeService saver;
    /** User-configured dim level; updatable live when Settings are saved. */
    private volatile int dimPercent;

    /** Shares the app-wide PowerSaverModeService (one restore snapshot). */
    public BatteryOptimizerService(PowerSaverModeService saver, int dimPercent) {
        this.saver = saver;
        setDimPercent(dimPercent);
    }

    public void setDimPercent(int dimPercent) {
        this.dimPercent = (dimPercent >= 0 && dimPercent <= 100) ? dimPercent : 40;
    }

    public int getDimPercent() { return dimPercent; }

    /** Standalone constructor (tests / one-off use) with the default dim level. */
    public BatteryOptimizerService(PowerSaverModeService saver) { this(saver, 40); }

    public BatteryOptimizerService() { this(new PowerSaverModeService(), 40); }

    /**
     * Optimize for battery. Runs on a background thread; never blocks FX.
     * @param doPowerSaver enable Windows Power Saver
     * @param doBrightness dim brightness to the configured dimPercent
     *                     (skipped during fullscreen gaming)
     */
    public Result optimize(boolean doPowerSaver, boolean doBrightness) {
        boolean gaming = com.batterysaver.util.GamingGuard.isGamingFullscreen();
        // F-2: route ALL power-saver + brightness through the shared PowerSaverModeService
        // (one restoration snapshot; no raw brightness bypass). Never claim success on error.
        // Brightness-only optimization dims without touching the power plan.
        int dim = (doBrightness && !gaming) ? dimPercent : -1;
        boolean psOn = safeActiveReal();
        if (doPowerSaver) {
            try { saver.enable(dim); } catch (Exception e) { System.err.println("Optimize Power Saver failed: " + e.getMessage()); }
            psOn = safeActiveReal();
        } else if (dim >= 0) {
            try { saver.enableBrightnessOnly(dim); } catch (Exception e) { System.err.println("Optimize brightness failed: " + e.getMessage()); }
            // psOn stays the pre-existing plan state; we did not change the plan.
        }
        // honest: "lowered" only if we attempted dimming AND not skipped for gaming;
        // actual verification isn't guaranteed on unsupported displays (non-fatal).
        boolean brightOk = (dim >= 0) && saver.isBrightnessChanged();
        return new Result(psOn, brightOk, gaming);
    }

    private boolean safeActiveReal() {
        try { return saver.isActiveReal(); } catch (Exception e) { return false; }
    }

    /**
     * Kept for API compatibility; RAM trimming has been removed (it harms
     * performance and cannot save meaningful power). Always optimizes without RAM.
     */
    @Deprecated
    public Result optimize(boolean doPowerSaver, boolean doBrightness, boolean doRam) {
        return optimize(doPowerSaver, doBrightness); // doRam ignored: RAM trimming removed
    }

    /** A safe, read-only suggestion. Never suggests killing system/self processes. */
    public String topDrainerSuggestion() {
        try {
            Map<String, Double> top = ProcessUsageService.getTopCpuProcesses(1);
            if (top.isEmpty()) return "CPU sample unavailable.";
            Map.Entry<String, Double> e = top.entrySet().iterator().next();
            String name = e.getKey();
            double cpu = e.getValue();
            if (cpu < 5.0) return String.format("Top: %s (%.1f%% CPU) - low impact, no need to close.", name, cpu);
            // Locale.ROOT: Turkish lowercases 'I' to 'ı' and would misclassify
            // protected process names in suggestions.
            String lower = name.toLowerCase(java.util.Locale.ROOT);
            if (isSystem(lower)) return String.format("Top: %s (%.1f%%) system - do not close. Check next.", name, cpu);
            if (isProtected(lower)) return String.format("Top: %s (%.1f%%) - leave it running.", name, cpu);
            return String.format("Top drainer: %s (%.1f%% CPU) - close it yourself if you don't need it.", name, cpu);
        } catch (Exception ex) {
            return "Unable to determine top drainer.";
        }
    }

    private static boolean isSystem(String lower) {
        return lower.equals("system") || lower.equals("registry") || lower.equals("wininit.exe")
                || lower.equals("csrss.exe") || lower.equals("services.exe") || lower.equals("svchost.exe")
                || lower.equals("system idle process") || lower.equals("memory compression") || lower.equals("idle");
    }

    private static boolean isProtected(String lower) {
        return SafetyPolicy.PROTECTED_PROCESSES.contains(lower);
    }
}
