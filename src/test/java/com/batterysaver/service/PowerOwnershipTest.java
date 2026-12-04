package com.batterysaver.service;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PowerOwnershipTest {
    static class Plans extends PowerPlanService {
        String current = "original";
        boolean rejectRestore;
        @Override public String getActivePlanGuid() { return current; }
        @Override public boolean isPowerSaverGuid(String guid) { return "saver".equals(guid); }
        @Override public String ensureAndActivatePowerSaver() { return current = "saver"; }
        @Override public boolean activatePlanVerified(String guid) {
            if (rejectRestore) return false;
            current = guid;
            return true;
        }
    }
    static class Display extends BrightnessService {
        int level = 65;
        @Override public int getBrightness() { return level; }
        @Override public void setBrightness(int percent) { level = percent; }
    }
    final Plans plans = new Plans();
    final Display display = new Display();
    final PowerSaverModeService saver = new PowerSaverModeService(plans, display, () -> false);

    @Test void interruptedRestoreCanRetryAndPreservesManualBrightness() {
        saver.enable(30);
        assertEquals(30, display.level);
        display.level = 50;
        plans.rejectRestore = true;
        saver.disable();
        assertEquals("saver", plans.current);
        plans.rejectRestore = false;
        saver.disable();
        assertEquals("original", plans.current);
        assertEquals(50, display.level);
    }

    @Test void dimmerDisplayAndUserSelectedPlanArePreserved() {
        display.level = 15;
        saver.enable(40);
        plans.current = "user choice";
        saver.disable();
        assertEquals("user choice", plans.current);
        assertEquals(15, display.level);
    }

    @Test void gamingAndUnknownPlan() {
        new PowerSaverModeService(plans, display, () -> true).enable(20);
        assertEquals("original", plans.current);
        assertEquals(65, display.level);
        plans.current = null;
        saver.enable(20);
        assertNull(plans.current);
        saver.disable();
        assertEquals(65, display.level);
    }
}
