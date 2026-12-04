package com.batterysaver.service;

/**
 * Power Saver mode: activate Windows' Power Saver scheme + dim brightness, and
 * restore EXACTLY what was there before - safely.
 *
 * Restoration safety (never damage user settings / never clobber later changes):
 *  - snapshot the previous plan GUID + brightness ONCE on enable (re-entrant
 *    enable() while already active does NOT overwrite the snapshot),
 *  - if the previous plan can't be read, we still switch to Power Saver but
 *    remember we don't know the original -> on disable we restore to Balanced
 *    only as a last resort, never silently onto an unknown scheme,
 *  - if the previous plan was already Power Saver, leave it on Power Saver
 *    (don't "restore" onto saver), restore to Balanced only when it wasn't us,
 *  - restore brightness only if we actually changed it and we recorded a value,
 *  - a snapshot taken by us is restored at most once; enable()/disable() are
 *    synchronized so concurrent auto-saver + manual toggle can't interleave,
 *  - if we can't read current state we still try to restore our recorded value,
 *    and we never block indefinitely (services apply timeouts).
 */
public class PowerSaverModeService {

    private final PowerPlanService powerPlanService = new PowerPlanService();
    private final BrightnessService brightnessService = new BrightnessService();

    // Snapshot taken on enable; restored once on disable. Guarded by `this`.
    private String previousPlanGuid;      // null = we didn't record one
    private boolean previousPlanKnown;     // could we read the original plan?
    private boolean previousPlanWasSaver;  // original was already Power Saver
    private int previousBrightness = -1;   // -1 = unknown
    private int appliedBrightness = -1;    // value we actually asked Windows to apply
    private boolean brightnessChanged;     // did WE change brightness?
    private volatile boolean active = false;

    public synchronized void enable(int dimToPercent) {
        boolean reentering = active;

        // Capture original state ONCE (re-entrant enable doesn't clobber snapshot).
        if (!reentering) {
            resetSnapshot();
            String cur = null;
            try {
                cur = powerPlanService.getActivePlanGuid();
            } catch (Exception e) {
                System.err.println("OS Power Plan read skipped: " + e.getMessage());
            }
            previousPlanKnown = cur != null && !cur.isBlank();
            if (previousPlanKnown) {
                previousPlanWasSaver = powerPlanService.isPowerSaverGuid(cur);
                // Don't snapshot Power Saver as the thing to restore to.
                previousPlanGuid = previousPlanWasSaver ? null : cur;
            }
            try {
                int b = brightnessService.getBrightness();
                if (b >= 0 && b <= 100) previousBrightness = b;
            } catch (Exception ignored) { /* unsupported display: nothing to restore */ }
        }

        // Activate Power Saver (verified inside; non-fatal on failure).
        try {
            powerPlanService.ensureAndActivatePowerSaver();
        } catch (Exception e) {
            System.err.println("OS Power Plan enable skipped: " + e.getMessage());
        }

        // Dim brightness (non-fatal). Only remember we changed it if we had a value to restore.
        // Gaming-safe: never dim during a fullscreen game / presentation.
        if (dimToPercent >= 0 && dimToPercent <= 100
                && !com.batterysaver.util.GamingGuard.isGamingFullscreen()) {
            try {
                brightnessService.setBrightness(dimToPercent);
                appliedBrightness = dimToPercent;
                brightnessChanged = previousBrightness >= 0; // can only restore what we read
            } catch (Exception ignored) {}
        }

        // Do not claim ownership when Windows rejected the plan change.
        active = isActiveReal();
    }

    public synchronized void disable() {
        if (!active && previousPlanGuid == null && !brightnessChanged) { resetSnapshot(); return; }
        try {
            if (previousPlanWasSaver) {
                // We never moved off Power Saver; leave it. (Don't restore to Balanced.)
            } else if (previousPlanKnown && previousPlanGuid != null) {
                // Only restore if WE are still the one holding Power Saver on;
                // never clobber a plan the user switched to meanwhile.
                if (isCurrentlySaver()) powerPlanService.setActivePlan(previousPlanGuid);
            } else {
                // We switched to Power Saver but didn't capture the original.
                // Restore to Balanced (Windows default) - better than staying on saver
                // we forced, but we don't touch anything else.
                if (isCurrentlySaver()) powerPlanService.setActivePlan(PowerPlanService.BALANCED);
            }
        } catch (Exception e) {
            System.err.println("OS Power Plan restore skipped: " + e.getMessage());
        }
        // Restore brightness only if WE changed it and we recorded the original.
        if (brightnessChanged && previousBrightness >= 0) {
            try {
                // Preserve a later user adjustment instead of overwriting it.
                int current = brightnessService.getBrightness();
                if (appliedBrightness < 0 || current == appliedBrightness) {
                    brightnessService.setBrightness(previousBrightness);
                }
            }
            catch (Exception ignored) {}
        }
        active = false;
        resetSnapshot();
    }

    private boolean isCurrentlySaver() {
        try {
            String cur = powerPlanService.getActivePlanGuid();
            return cur != null && powerPlanService.isPowerSaverGuid(cur);
        } catch (Exception e) { return active; }
    }

    private void resetSnapshot() {
        previousPlanGuid = null;
        previousPlanKnown = false;
        previousPlanWasSaver = false;
        previousBrightness = -1;
        brightnessChanged = false;
        appliedBrightness = -1;
    }

    public boolean isBrightnessChanged() { return brightnessChanged; }
    public boolean isActive() { return active || isActiveReal(); }

    public boolean isActiveReal() {
        try {
            String cur = powerPlanService.getActivePlanGuid();
            if (cur != null) return powerPlanService.isPowerSaverGuid(cur);
        } catch (Exception ignored) {}
        return active;
    }

    public PowerPlanService getPowerPlanService() { return powerPlanService; }
}
