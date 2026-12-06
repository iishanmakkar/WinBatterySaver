package com.batterysaver.service;

import com.batterysaver.interop.Kernel32Ext;
import com.batterysaver.interop.SystemPowerStatus;
import com.batterysaver.model.Battery;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class BatteryStatusService {
    private static final int POLL_INTERVAL_SECONDS = 5;
    private static volatile Battery lastBattery = new Battery();
    private final ScheduledExecutorService scheduler;

    public BatteryStatusService() {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "battery-poller");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleAtFixedRate(() -> {
            try {
                refreshNow();
                // On API failure keep the last known status instead of replacing it
                // with a default object (ac=false would look like "unplugged").
            } catch (Throwable e) {
                // Throwable: scheduleAtFixedRate silently cancels the whole poller
                // forever on an Error (JNA linkage, OOM).
                System.err.println("BatteryStatus poll error: " + e.getMessage());
            }
        }, 0, POLL_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    /** Reads the native status immediately (called by power-event notifications). */
    public static void refreshNow() {
        SystemPowerStatus status = new SystemPowerStatus();
        if (!Kernel32Ext.INSTANCE.GetSystemPowerStatus(status)) return;
        Battery b = new Battery();

        // BatteryLifePercent is a BYTE: 0-100 = actual %, 255 = unknown
        // Java byte is signed so 255 becomes -1; use toUnsignedInt()
        int pctRaw = Byte.toUnsignedInt(status.BatteryLifePercent);
        b.setPercent(pctRaw <= 100 ? pctRaw : -1);

        // ACLineStatus: 0=offline, 1=online, 255=unknown.
        // Treat 255 as "no change" (keep last known) so a glitch doesn't
        // spuriously fire the unplug auto-saver.
        int acRaw = Byte.toUnsignedInt(status.ACLineStatus);
        Battery last = lastBattery;
        if (acRaw == 1) b.setOnAC(true);
        else if (acRaw == 0) b.setOnAC(false);
        else b.setOnAC(last != null && last.isOnAC());
        // acKnown: ACLineStatus 255 = unknown; keep last known
        b.setAcKnown(acRaw == 0 || acRaw == 1);

        if (status.BatteryLifeTime >= 0) {
            b.setRemainingSeconds(status.BatteryLifeTime);
        }

        // BatteryFlag is a BYTE bitmask - must use unsigned int for bitwise ops
        int flag = Byte.toUnsignedInt(status.BatteryFlag);
        if (flag == 255) flag = 0; // unknown, not every flag at once
        b.setHighFlag((flag & 1) != 0);
        b.setLowFlag((flag & 2) != 0);
        b.setCriticalFlag((flag & 4) != 0);
        b.setChargingFlag((flag & 8) != 0);
        b.setNoBatteryFlag((flag & 128) != 0);
        // SystemStatusFlag bit0 = Windows Battery/Energy Saver active (Win10+)
        int sysFlag = Byte.toUnsignedInt(status.SystemStatusFlag);
        b.setBatterySaverFlag((sysFlag & 1) != 0);

        lastBattery = b;
    }

    public static Battery getLastStatus() {
        return lastBattery;
    }

    public void stop() {
        scheduler.shutdownNow();
    }
}
