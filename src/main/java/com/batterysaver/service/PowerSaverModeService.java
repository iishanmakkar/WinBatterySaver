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
    public synchronized boolean isActive() { return appliedPlan != null || appliedBrightness >= 0 || isActiveReal(); }

    public boolean isActiveReal() {
        return powerPlanService.isPowerSaverGuid(powerPlanService.getActivePlanGuid());
    }

    public PowerPlanService getPowerPlanService() { return powerPlanService; }
}
