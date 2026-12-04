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

    @Test void fullscreenSuspendsOwnedChangesAndResumesOnlyIfUserDidNotChangePlan() {
        saver.enable(30);
        assertEquals("saver", plans.current);
        assertEquals(30, display.level);
        saver.suspendForGaming();
        assertEquals("original", plans.current);
        assertEquals(65, display.level);
        saver.resumeAfterGaming();
        assertEquals("saver", plans.current);
        assertEquals(30, display.level);

        saver.suspendForGaming();
        plans.current = "user choice during game";
        saver.resumeAfterGaming();
        assertEquals("user choice during game", plans.current);
        assertEquals(65, display.level);
    }

    @Test void fullscreenDoesNotReapplyDimAfterUserChangedBrightness() {
        display.level = 80;
        saver.enable(30);
        saver.suspendForGaming();
        display.level = 55;
        saver.resumeAfterGaming();
        assertEquals("saver", plans.current);
        assertEquals(55, display.level);
    }

    @Test void explicitOffCanDisablePreexistingWindowsPowerSaver() {
        plans.current = "saver"; // selected before WBS started; WBS does not own it
        saver.disable(); // automatic restore remains ownership-only
        assertEquals("saver", plans.current);
        assertTrue(saver.disableExplicitly()); // explicit user action can turn it off
        assertEquals(PowerPlanService.BALANCED, plans.current);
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
