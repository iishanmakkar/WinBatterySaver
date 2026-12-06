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
    private long brightnessToken = -1;
    // If WBS owned a power change when a fullscreen game starts, temporarily undo
    // it and resume only if the user left the restored plan/brightness untouched.
    private boolean gamingSuspended;
    private boolean resumeOwnedPlan;
    private String expectedPlanAfterGame;
    private int resumeBrightness = -1;
    private int expectedBrightnessAfterGame = -1;
    // Gaming restore backoff: retry a failed restore at most once a minute while
    // gaming (a final attempt is made when the game ends) so a permanently
    // rejecting powercfg/WMI cannot spawn processes every 5s forever.
    private long gamingRestoreLastAttemptMs;
    private boolean gamingResumeFinalAttemptDone;

    public PowerSaverModeService() {
        this(new PowerPlanService(), new BrightnessService(), GamingGuard::isGamingFullscreen);
    }

    PowerSaverModeService(PowerPlanService plans, BrightnessService brightness, BooleanSupplier gaming) {
        this.powerPlanService = plans;
        this.brightnessService = brightness;
        this.gaming = gaming;
    }

    /**
     * Enables each component independently so a transient failure in one half
     * can be retried without being blocked by the already-applied other half.
     *
     * @return true when the plan is on Power Saver (or already was) and the
     *         requested brightness is applied, already satisfied, or invalid.
     */
    public synchronized boolean enable(int target) {
        if (gaming.getAsBoolean()) return false;
        boolean planOk = appliedPlan != null;
        if (!planOk) {
            try {
                String before = powerPlanService.getActivePlanGuid();
                if (before != null && !before.isBlank() && powerPlanService.isPowerSaverGuid(before)) {
                    planOk = true; // already on a saver plan: brightness can still be owned
                } else if (before != null && !before.isBlank()) {
                    String applied = powerPlanService.ensureAndActivatePowerSaver();
                    if (applied != null) {
                        previousPlan = before;
                        appliedPlan = applied;
                        // Journal BEFORE anything else can crash: this is what
                        // lets the next launch restore the user's plan.
                        PowerOwnershipJournal.recordPlan(before, applied);
                        planOk = true;
                    } else {
                        // Activation may have happened even though the read-back
                        // failed: record ownership so exit/crash still restores it.
                        String nowGuid = powerPlanService.getActivePlanGuid();
                        if (nowGuid != null && !nowGuid.equalsIgnoreCase(before)) {
                            previousPlan = before;
                            appliedPlan = nowGuid;
                            PowerOwnershipJournal.recordPlan(before, nowGuid);
                        }
                    }
                }
            } catch (Exception e) {
                System.err.println("Power plan activation failed: " + e.getMessage());
            }
        }
        if (target < 0 || target > 100) return planOk;
        boolean brightnessOk = applyBrightnessComponent(target);
        return planOk && brightnessOk;
    }

    /** Dims brightness without touching the power plan (brightness-only optimize). */
    public synchronized boolean enableBrightnessOnly(int target) {
        if (gaming.getAsBoolean()) return false;
        return applyBrightnessComponent(target);
    }

    private boolean applyBrightnessComponent(int target) {
        if (target < 0 || target > 100) return true;
        if (appliedBrightness >= 0 && appliedBrightness <= target) return true;
        if (appliedBrightness >= 0 && !restoreBrightnessOwnership()) return false;
        try {
            int before = brightnessService.getBrightness();
            if (before <= target) return true; // already at/below the requested dim level
            if (before > 100) return false;
            // Journal before the write: it can succeed and still time out afterwards.
            PowerOwnershipJournal.recordBrightness(before, target);
            brightnessService.setBrightness(target);
            previousBrightness = before;
            appliedBrightness = target;
            brightnessToken = BrightnessOwnership.claim("power-saver", target, before);
            return true;
        } catch (UnsupportedOperationException ignored) {
            return false;
        }
    }

    public synchronized void disable() {
        if (appliedPlan != null) {
            String current = powerPlanService.getActivePlanGuid();
            if (current == null) {
                System.err.println("PowerSaver: cannot read the active plan - keeping restore state for a later retry");
            } else if (!appliedPlan.equalsIgnoreCase(current)
                    || powerPlanService.activatePlanVerified(previousPlan)) {
                appliedPlan = null;
                previousPlan = null;
                PowerOwnershipJournal.clearPlan(); // restored - nothing left to recover
            } else {
                // Keep the state so a later disable (plug-in / exit) retries.
                System.err.println("PowerSaver: failed to restore the previous power plan " + previousPlan);
            }
        }
        if (appliedBrightness >= 0 && !restoreBrightnessOwnership()) {
            System.err.println("PowerSaver: brightness restore failed - will retry on the next disable");
        }
    }

    /**
     * Releases this service's brightness layer. Writes only when this layer is
     * on top and the current value is still the one we applied; a manual user
     * change (or another owner's layer on top) is never overwritten.
     *
     * @return false when the display could not be read/written yet (retry later)
     */
    private boolean restoreBrightnessOwnership() {
        if (appliedBrightness < 0) return true;
        try {
            int current = brightnessService.getBrightness();
            if (current == appliedBrightness) {
                long token = brightnessToken;
                BrightnessOwnership.Release rel = BrightnessOwnership.release(token);
                brightnessToken = -1;
                if (rel.write()) {
                    brightnessService.setBrightness(rel.value());
                } else if (token < 0) {
                    // Retry after a previous release whose write failed.
                    brightnessService.setBrightness(previousBrightness);
                }
                // else: a lower layer released under another owner - do not write.
            } else {
                BrightnessOwnership.releaseOnly(brightnessToken);
                brightnessToken = -1;
            }
            previousBrightness = appliedBrightness = -1;
            PowerOwnershipJournal.clearBrightness();
            return true;
        } catch (UnsupportedOperationException ignored) {
            return false; // Retry on the next disable.
        }
    }

    public synchronized boolean isBrightnessChanged() { return appliedBrightness >= 0; }
    public synchronized boolean hasAppliedChanges() { return appliedPlan != null || appliedBrightness >= 0; }

    /** On game start, restore WBS-owned power/brightness changes; retry failures at most once a minute while gaming. */
    public synchronized void suspendForGaming() {
        if (gamingSuspended) {
            long now = System.currentTimeMillis();
            if (hasAppliedChanges() && now - gamingRestoreLastAttemptMs >= 60_000) {
                gamingRestoreLastAttemptMs = now;
                disable();
            }
            return;
        }
        if (!hasAppliedChanges()) return;
        resumeOwnedPlan = appliedPlan != null;
        resumeBrightness = appliedBrightness;
        expectedPlanAfterGame = resumeOwnedPlan ? previousPlan : powerPlanService.getActivePlanGuid();
        expectedBrightnessAfterGame = previousBrightness;
        gamingRestoreLastAttemptMs = System.currentTimeMillis();
        gamingResumeFinalAttemptDone = false;
        disable();
        // Keep the resume bookkeeping even if disable() only partially succeeded:
        // resumeAfterGaming() finishes the restore instead of stranding the machine
        // on the saver plan with no memory of the plan to go back to.
        gamingSuspended = true;
    }

    /** Resume only if the user hasn't changed the underlying plan/brightness while gaming. */
    public synchronized void resumeAfterGaming() { resumeAfterGaming(false); }

    /**
     * @param onAc true when AC is connected now. Battery-saving settings are never
     *             re-applied on AC, even if the game started while on battery.
     */
    public synchronized void resumeAfterGaming(boolean onAc) {
        if (!gamingSuspended) return;
        if (hasAppliedChanges()) {
            // Suspend-time restore was incomplete: finish it with one final attempt
            // now, then at most once a minute. Ownership fields are retained until
            // a restore actually succeeds, so exit/manual disable can still retry.
            long now = System.currentTimeMillis();
            boolean due = !gamingResumeFinalAttemptDone || now - gamingRestoreLastAttemptMs >= 60_000;
            if (due) {
                gamingResumeFinalAttemptDone = true;
                gamingRestoreLastAttemptMs = now;
                disable();
            }
            if (hasAppliedChanges()) return;
        }
        gamingRestoreLastAttemptMs = 0;
        gamingResumeFinalAttemptDone = false;
        if (onAc) { clearGamingResumeState(); return; }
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
        applyBrightnessComponent(target);
    }

    private void clearGamingResumeState() {
        gamingSuspended = false;
        resumeOwnedPlan = false;
        expectedPlanAfterGame = null;
        resumeBrightness = -1;
        expectedBrightnessAfterGame = -1;
        gamingRestoreLastAttemptMs = 0;
        gamingResumeFinalAttemptDone = false;
    }

    /** Explicit UI OFF: restore our snapshot, or switch an independently selected
     *  Windows Power Saver plan back to Balanced. Automatic restore remains owned-only. */
    public synchronized boolean disableExplicitly() {
        clearGamingResumeState();
        if (hasAppliedChanges()) {
            disable();
            if (hasAppliedChanges()) return false;
            // Owned changes are gone; fall through so an independently selected
            // saver plan is also turned off by this explicit action.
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
