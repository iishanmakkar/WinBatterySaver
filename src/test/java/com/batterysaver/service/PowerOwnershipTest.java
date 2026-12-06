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
    static class FlakyDisplay extends Display {
        boolean failSet;
        @Override public void setBrightness(int percent) {
            if (failSet) throw new UnsupportedOperationException("transient");
            super.setBrightness(percent);
        }
    }
    static class FlakyPlans extends Plans {
        boolean failFirst = true;
        @Override public String ensureAndActivatePowerSaver() {
            if (failFirst) { failFirst = false; return null; }
            return super.ensureAndActivatePowerSaver();
        }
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

    @Test void overlappingIdleDimKeepsOriginalBrightness() {
        try {
            display.level = 100;
            saver.enable(40);              // Power Saver: 100 -> 40
            display.setBrightness(20);     // idle dimming on top: 40 -> 20
            long idleToken = BrightnessOwnership.claim("idle-dim", 20, 40);
            saver.disable();               // lower layer releases without writing
            assertEquals(20, display.level, "idle layer is still on top");
            BrightnessOwnership.Release rel = BrightnessOwnership.release(idleToken);
            assertTrue(rel.write());
            assertEquals(100, rel.value(), "idle restore target updated to the original brightness");
        } finally {
            BrightnessOwnership.reset();
        }
    }

    @Test void manualBrightnessEqualToSaverValueIsNotClobbered() {
        try {
            display.level = 100;
            saver.enable(40);              // Power Saver: 100 -> 40
            display.setBrightness(20);
            long idleToken = BrightnessOwnership.claim("idle-dim", 20, 40);
            display.level = 40;            // user manually selects saver layer's value
            saver.disable();
            assertEquals(40, display.level, "manual value must survive lower-layer release");
            BrightnessOwnership.releaseOnly(idleToken); // idle sees a manual change, writes nothing
            assertEquals(40, display.level);
        } finally {
            BrightnessOwnership.reset();
        }
    }

    @Test void enableRetriesComponentsIndependently() {
        try {
            FlakyDisplay flakyDisplay = new FlakyDisplay();
            PowerSaverModeService s1 = new PowerSaverModeService(plans, flakyDisplay, () -> false);
            flakyDisplay.failSet = true;
            s1.enable(30);
            assertEquals("saver", plans.current);
            assertEquals(65, flakyDisplay.level);
            flakyDisplay.failSet = false;
            assertTrue(s1.enable(30), "brightness retry should now succeed");
            assertEquals(30, flakyDisplay.level);
            s1.disable();

            FlakyPlans flakyPlans = new FlakyPlans();
            PowerSaverModeService s2 = new PowerSaverModeService(flakyPlans, display, () -> false);
            s2.enable(30);
            assertEquals("original", flakyPlans.current);
            assertEquals(30, display.level);
            assertTrue(s2.enable(30), "plan retry should now succeed");
            assertEquals("saver", flakyPlans.current);
            s2.disable();
        } finally {
            BrightnessOwnership.reset();
        }
    }

    @Test void explicitOffAlsoDisablesPreexistingSaverWhenOnlyBrightnessOwned() {
        try {
            plans.current = "saver";
            saver.enable(30); // dims only; plan was not ours
            assertEquals(30, display.level);
            assertTrue(saver.disableExplicitly());
            assertEquals(PowerPlanService.BALANCED, plans.current);
            assertEquals(65, display.level);
        } finally {
            BrightnessOwnership.reset();
        }
    }

    @Test void acDuringGameDoesNotReapplyBatterySettings() {
        saver.enable(30);
        saver.suspendForGaming();
        saver.resumeAfterGaming(true); // game ends, charger connected meanwhile
        assertEquals("original", plans.current);
        assertEquals(65, display.level);
    }

    @Test void partialRestoreFailureDoesNotStrandPowerSaverAfterGame() {
        saver.enable(30);
        plans.rejectRestore = true;
        saver.suspendForGaming(); // brightness restored, plan restore rejected
        assertEquals("saver", plans.current);
        plans.rejectRestore = false;
        saver.resumeAfterGaming(true); // game over on AC: finish the restore
        assertEquals("original", plans.current);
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
