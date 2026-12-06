package com.batterysaver.service;

import com.batterysaver.interop.Kernel32Ext;
import com.batterysaver.interop.LastInputInfo;
import com.batterysaver.interop.User32Ext;

import java.util.concurrent.*;

/**
 * Dims screen after idle threshold, restores on activity.
 * Fixed: threshold is minutes*60_000 (was *1000), uses GetTickCount for idle calc,
 * and tracks dimmed state to avoid flicker (only dim/restore on transition).
 */
public class IdleDimmingService {
    private final BrightnessService brightnessService;
    // volatile: updatable at runtime via updateSettings() (Settings save)
    private volatile long idleThresholdMs;
    private volatile int dimToPercent;
    private int appliedBrightness = -1;
    private long brightnessToken = -1;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "idle-dim-poller");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean active = false;
    private volatile boolean isDimmed = false;
    private volatile boolean checkedIdlePeriod;
    private volatile int savedBrightness = -1;
    // Set only after WMI brightness proves unsupported repeatedly - a single
    // PowerShell timeout must not disable dimming for the whole session.
    private volatile boolean brightnessUnsupported = false;
    private int brightnessFailures = 0;
    private static final int MAX_BRIGHTNESS_FAILURES = 3;
    // A poll gap far larger than the 5 s cadence means the machine was asleep:
    // the tick count includes sleep time, so idle looks huge right after resume.
    private long lastPollWallMs = 0;
    private volatile long resumeGraceUntilMs = 0;

    public IdleDimmingService(BrightnessService brightnessService,
                              int idleMinutes,
                              int dimToPercent,
                              int restoreToPercent) {
        this.brightnessService = brightnessService;
        this.idleThresholdMs = Math.max(60_000L, (long) idleMinutes * 60_000L);
        this.dimToPercent = dimToPercent;
    }

    /** Live-update the idle threshold (minutes) and dim level from Settings. */
    public void updateSettings(int idleMinutes, int dimToPercent) {
        this.idleThresholdMs = Math.max(60_000L, (long) idleMinutes * 60_000L);
        this.dimToPercent = dimToPercent;
    }

    public synchronized void start() {
        if (active || scheduler.isShutdown()) return;
        active = true;
        scheduler.scheduleAtFixedRate(() -> {
            try {
                LastInputInfo lii = new LastInputInfo();
                lii.cbSize = lii.size();
                lii.write(); // sync to native
                boolean ok = User32Ext.INSTANCE.GetLastInputInfo(lii);
                if (!ok) return;
                lii.read();
                long nowWall = System.currentTimeMillis();
                long wallDelta = lastPollWallMs == 0 ? 0 : nowWall - lastPollWallMs;
                lastPollWallMs = nowWall;
                if (wallDelta > 60_000) {
                    // Sleep/standby (or a long stall): give the user a grace window
                    // instead of dimming the freshly woken screen.
                    resumeGraceUntilMs = nowWall + 30_000;
                    checkedIdlePeriod = false;
                }
                long idleMs = idleMillis(lii.dwTime, currentTick());
                if (idleMs < 0) idleMs = 0;
                boolean inResumeGrace = nowWall < resumeGraceUntilMs;

                if (idleMs >= idleThresholdMs && !isDimmed && !brightnessUnsupported && !inResumeGrace) {
                    if (!com.batterysaver.util.GamingGuard.isGamingFullscreen()) dimIfNeeded();
                } else if (idleMs < idleThresholdMs) {
                    checkedIdlePeriod = false;
                    restore();
                }
            } catch (Throwable e) {
                // Throwable: an Error would otherwise cancel the fixed-rate task forever.
                System.err.println("IdleDimmingService poll error: " + e.getMessage());
            }
        }, 0, 5, TimeUnit.SECONDS); // threshold is minutes; 2s was 43k wakeups/day
    }

    /** Current tick in the 32-bit wrap domain of LASTINPUTINFO.dwTime. */
    private static int currentTick() {
        long now64;
        try {
            now64 = Kernel32Ext.INSTANCE.GetTickCount64();
        } catch (UnsatisfiedLinkError | Exception e) {
            now64 = Integer.toUnsignedLong(Kernel32Ext.INSTANCE.GetTickCount());
        }
        return (int) now64; // low 32 bits - same wrap domain as dwTime
    }

    /**
     * Idle milliseconds between two 32-bit tick counters. LASTINPUTINFO.dwTime wraps
     * every ~49.7 days, so the delta MUST be computed mod 2^32 (mixing in the
     * unwrapped 64-bit counter breaks permanently after wrap and dims forever).
     * Package-private for testing.
     */
    static long idleMillis(int lastInputTick, int nowTick) {
        return Integer.toUnsignedLong(nowTick - lastInputTick);
    }

    synchronized void dimIfNeeded() {
        if (!active || isDimmed || brightnessUnsupported || checkedIdlePeriod) return;
        checkedIdlePeriod = true;
        try {
            int before = brightnessService.getBrightness();
            int target = dimToPercent;
            if (before < 0 || before > 100 || target < 0 || target >= before) return;
            // Journal before the write so a crash while dimmed is recoverable.
            PowerOwnershipJournal.recordBrightness(before, target);
            brightnessService.setBrightness(target);
            savedBrightness = before;
            appliedBrightness = target;
            brightnessToken = BrightnessOwnership.claim("idle-dim", target, before);
            isDimmed = true;
            brightnessFailures = 0;
        } catch (UnsupportedOperationException e) {
            if (++brightnessFailures >= MAX_BRIGHTNESS_FAILURES) brightnessUnsupported = true;
        }
    }

    private synchronized void restore() {
        if (!isDimmed) return;
        int current;
        try {
            current = brightnessService.getBrightness();
        } catch (UnsupportedOperationException readFailed) {
            // Current value unknown: never overwrite a possible manual change.
            // Release our layer without writing; the user can adjust brightness.
            BrightnessOwnership.releaseOnly(brightnessToken);
            brightnessToken = -1;
            appliedBrightness = -1;
            savedBrightness = -1;
            isDimmed = false;
            return;
        }
        try {
            if (current == appliedBrightness) {
                long token = brightnessToken;
                BrightnessOwnership.Release rel = BrightnessOwnership.release(token);
                brightnessToken = -1;
                if (rel.write()) {
                    brightnessService.setBrightness(rel.value());
                } else if (token < 0) {
                    brightnessService.setBrightness(savedBrightness);
                }
                // else: lower layer released under Power Saver - do not write.
                PowerOwnershipJournal.clearBrightness();
            } else {
                BrightnessOwnership.releaseOnly(brightnessToken);
                brightnessToken = -1;
            }
            isDimmed = false;
            appliedBrightness = -1;
            savedBrightness = -1;
        } catch (UnsupportedOperationException writeFailed) {
            // Keep the layer and isDimmed so the next activity tick retries the
            // restore; give up only after repeated failures.
            if (++brightnessFailures >= MAX_BRIGHTNESS_FAILURES) {
                BrightnessOwnership.releaseOnly(brightnessToken);
                brightnessToken = -1;
                brightnessUnsupported = true;
                isDimmed = false;
                appliedBrightness = -1;
                savedBrightness = -1;
            }
        }
    }

    /** Resume from sleep: forget the pre-sleep baseline so idle time isn't counted across it. */
    public void onResume() {
        lastPollWallMs = 0;
        resumeGraceUntilMs = System.currentTimeMillis() + 30_000;
        checkedIdlePeriod = false;
    }

    public synchronized void stop() {
        active = false;
        scheduler.shutdownNow();
        restore();
    }

    public boolean isDimmed() { return isDimmed; }
    public boolean isActive() { return active; }
}
