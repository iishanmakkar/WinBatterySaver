package com.batterysaver.service;

import com.batterysaver.interop.Kernel32Ext;
import com.batterysaver.interop.LastInputInfo;
import com.batterysaver.interop.User32Ext;
import javafx.application.Platform;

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
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "idle-dim-poller");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean active = false;
    private volatile boolean isDimmed = false;
    private boolean checkedIdlePeriod;
    private volatile int savedBrightness = -1;
    // Set once WMI brightness proves unsupported - stops the 2-spawn PowerShell
    // attempt on every idle dim/restore cycle
    private volatile boolean brightnessUnsupported = false;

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

    public void start() {
        if (active) return;
        active = true;
        scheduler.scheduleAtFixedRate(() -> {
            try {
                LastInputInfo lii = new LastInputInfo();
                lii.cbSize = lii.size();
                lii.write(); // sync to native
                boolean ok = User32Ext.INSTANCE.GetLastInputInfo(lii);
                if (!ok) return;
                lii.read();
                long idleMs = idleMillis(lii.dwTime, currentTick());
                if (idleMs < 0) idleMs = 0;

                if (idleMs >= idleThresholdMs && !isDimmed && !brightnessUnsupported) {
                    if (!com.batterysaver.util.GamingGuard.isGamingFullscreen()) dimIfNeeded();
                } else if (idleMs < idleThresholdMs) {
                    checkedIdlePeriod = false;
                    restore();
                }
            } catch (Exception e) {
                // Don't spam stacktrace; log once
                System.err.println("IdleDimmingService poll error: " + e.getMessage());
            }
        }, 0, 2, TimeUnit.SECONDS);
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
            brightnessService.setBrightness(target);
            savedBrightness = before;
            appliedBrightness = target;
            isDimmed = true;
        } catch (UnsupportedOperationException e) { brightnessUnsupported = true; }
    }

    private synchronized void restore() {
        if (!isDimmed) return;
        try {
            if (brightnessService.getBrightness() == appliedBrightness) {
                brightnessService.setBrightness(savedBrightness);
            }
            isDimmed = false;
        } catch (UnsupportedOperationException ignored) {}
    }

    public synchronized void stop() {
        active = false;
        scheduler.shutdownNow();
        restore();
    }

    public boolean isDimmed() { return isDimmed; }
    public boolean isActive() { return active; }
}
