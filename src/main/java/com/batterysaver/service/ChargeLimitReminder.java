package com.batterysaver.service;

/**
 * Charge-limit reminder - notification-only, no OEM API to cap charging.
 * Default limit 80%, configurable 60-100 in Settings.
 */
public class ChargeLimitReminder {
    /** Re-arm only 5 points below the limit: an OEM cap oscillating at the limit must not spam. */
    private static final int REARM_HYSTERESIS = 5;
    private volatile boolean alreadyNotifiedThisSession = false;
    private volatile int notifiedLimit = -1;

    public void check(int batteryPercent, boolean isCharging, int limitPercent, NotificationService notifier) {
        if (batteryPercent < 0 || batteryPercent > 100) return;
        if (limitPercent < 60) limitPercent = 60;
        if (limitPercent > 100) limitPercent = 100;

        // A changed limit is a new intent: re-arm even while charging.
        if (limitPercent != notifiedLimit) alreadyNotifiedThisSession = false;
        // Hysteresis: a percent bounce at the limit must not re-toast.
        if (batteryPercent < limitPercent - REARM_HYSTERESIS) alreadyNotifiedThisSession = false;
        if (!isCharging) return;

        if (batteryPercent >= limitPercent && !alreadyNotifiedThisSession) {
            notifier.showInfo("Pacekiln",
                    "At " + batteryPercent + "% - consider unplugging to preserve battery health. (Limit: " + limitPercent + "%)");
            alreadyNotifiedThisSession = true;
            notifiedLimit = limitPercent;
        }
    }

    /** For tests */
    public boolean isAlreadyNotified() { return alreadyNotifiedThisSession; }
    public void reset() { alreadyNotifiedThisSession = false; }
}
