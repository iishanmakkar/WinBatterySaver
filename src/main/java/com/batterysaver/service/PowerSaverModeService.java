package com.batterysaver.service;

import com.batterysaver.util.GamingGuard;
import java.util.function.BooleanSupplier;

/** Captures and restores only the settings changed by this instance. */
public class PowerSaverModeService {
    private final PowerPlanService powerPlanService;
    private final BrightnessService brightnessService;
    private final BooleanSupplier gaming;
    private String previousPlan;
    private String appliedPlan;
    private int previousBrightness = -1;
    private int appliedBrightness = -1;
    // If WBS owned a power change when a fullscreen game starts, temporarily undo
    // it and resume only if the user left the restored plan/brightness untouched.
    private boolean gamingSuspended;
    private boolean resumeOwnedPlan;
    private String expectedPlanAfterGame;
    private int resumeBrightness = -1;
    private int expectedBrightnessAfterGame = -1;

    public PowerSaverModeService() {
        this(new PowerPlanService(), new BrightnessService(), GamingGuard::isGamingFullscreen);
    }

    PowerSaverModeService(PowerPlanService plans, BrightnessService brightness, BooleanSupplier gaming) {
        this.powerPlanService = plans;
        this.brightnessService = brightness;
        this.gaming = gaming;
    }

    public synchronized void enable(int target) {
        if (appliedPlan != null || appliedBrightness >= 0 || gaming.getAsBoolean()) return;
        try {
            String before = powerPlanService.getActivePlanGuid();
            if (before != null && !before.isBlank() && !powerPlanService.isPowerSaverGuid(before)) {
                String applied = powerPlanService.ensureAndActivatePowerSaver();
                if (applied != null) {
                    previousPlan = before;
                    appliedPlan = applied;
                }
            }
        } catch (Exception e) {
            System.err.println("Power plan activation failed: " + e.getMessage());
        }
        if (target < 0 || target > 100) return;
        try {
            int before = brightnessService.getBrightness();
            if (before > target && before <= 100) {
                brightnessService.setBrightness(target);
                previousBrightness = before;
                appliedBrightness = target;
            }
        } catch (UnsupportedOperationException ignored) {}
    }

    public synchronized void disable() {
        if (appliedPlan != null) {
            String current = powerPlanService.getActivePlanGuid();
            if (current != null && (!appliedPlan.equalsIgnoreCase(current)
                    || powerPlanService.activatePlanVerified(previousPlan))) {
                appliedPlan = null;
                previousPlan = null;
            }
        }
        if (appliedBrightness >= 0) {
            try {
                if (brightnessService.getBrightness() == appliedBrightness) {
                    brightnessService.setBrightness(previousBrightness);
                }
                previousBrightness = appliedBrightness = -1;
            } catch (UnsupportedOperationException ignored) { /* Retry on the next disable. */ }
        }
    }

    public synchronized boolean isBrightnessChanged() { return appliedBrightness >= 0; }
    public synchronized boolean hasAppliedChanges() { return appliedPlan != null || appliedBrightness >= 0; }

    /** On game start, restore WBS-owned power/brightness changes; retry failures on next poll. */
    public synchronized void suspendForGaming() {
        if (gamingSuspended) { disable(); return; }
        if (!hasAppliedChanges()) return;
        resumeOwnedPlan = appliedPlan != null;
        resumeBrightness = appliedBrightness;
        expectedPlanAfterGame = resumeOwnedPlan ? previousPlan : powerPlanService.getActivePlanGuid();
        expectedBrightnessAfterGame = previousBrightness;
        disable();
        gamingSuspended = !hasAppliedChanges();
        if (!gamingSuspended) clearGamingResumeState();
    }

    /** Resume only if the user hasn't changed the underlying plan/brightness while gaming. */
    public synchronized void resumeAfterGaming() {
        if (!gamingSuspended) return;
        String currentPlan = powerPlanService.getActivePlanGuid();
        if (expectedPlanAfterGame == null || currentPlan == null
                || !expectedPlanAfterGame.equalsIgnoreCase(currentPlan)) {
            clearGamingResumeState();
            return;
        }
        boolean brightnessStillExpected = expectedBrightnessAfterGame < 0;
        if (expectedBrightnessAfterGame >= 0) {
            try { brightnessStillExpected = brightnessService.getBrightness() == expectedBrightnessAfterGame; }
            catch (RuntimeException unavailable) { brightnessStillExpected = false; }
        }
        if (resumeOwnedPlan) enable(brightnessStillExpected ? resumeBrightness : -1);
        else if (resumeBrightness >= 0 && brightnessStillExpected) applyBrightnessOnly(resumeBrightness);
        clearGamingResumeState();
    }

    private void applyBrightnessOnly(int target) {
        try {
            int before = brightnessService.getBrightness();
            if (before > target && before <= 100) {
                brightnessService.setBrightness(target);
                previousBrightness = before;
                appliedBrightness = target;
            }
        } catch (RuntimeException ignored) {}
    }

    private void clearGamingResumeState() {
        gamingSuspended = false;
        resumeOwnedPlan = false;
        expectedPlanAfterGame = null;
        resumeBrightness = -1;
        expectedBrightnessAfterGame = -1;
    }

    /** Explicit UI OFF: restore our snapshot, or switch an independently selected
     *  Windows Power Saver plan back to Balanced. Automatic restore remains owned-only. */
    public synchronized boolean disableExplicitly() {
        clearGamingResumeState();
        if (hasAppliedChanges()) {
            disable();
            return !hasAppliedChanges();
        }
        String current = powerPlanService.getActivePlanGuid();
        if (current == null || !powerPlanService.isPowerSaverGuid(current)) return true;
        return powerPlanService.activatePlanVerified(PowerPlanService.BALANCED);
    }

    public synchronized boolean isActive() { return appliedPlan != null || appliedBrightness >= 0 || isActiveReal(); }

    public boolean isActiveReal() {
        return powerPlanService.isPowerSaverGuid(powerPlanService.getActivePlanGuid());
    }

    public PowerPlanService getPowerPlanService() { return powerPlanService; }
}
