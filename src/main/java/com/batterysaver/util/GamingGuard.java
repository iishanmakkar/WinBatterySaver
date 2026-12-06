package com.batterysaver.util;

import com.batterysaver.interop.Shell32Ext;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef;
import com.sun.jna.platform.win32.WinUser;
import com.sun.jna.ptr.IntByReference;

/**
 * Detects "do not disturb" / gaming states so a battery saver can be maximally
 * SAFE on gaming laptops: when a fullscreen game, exclusive-fullscreen D3D app,
 * presentation, or busy session is active, we throttle nothing and change
 * nothing.
 *
 * Uses only documented user-mode APIs:
 *  - shell32!SHQueryUserNotificationState (public, read-only)
 *  - user32!MonitorFromWindow + GetMonitorInfo + GetWindowRect (public, read-only)
 *
 * No kernel access, no driver, no anti-cheat interaction, no window tampering.
 * Everything fails safe: on any error it reports "not gaming" for the pure
 * fullscreen checks, and callers combine it conservatively.
 */
public final class GamingGuard {

    private GamingGuard() {}

    /** SHQueryUserNotificationState values (winuser.h). */
    public enum UserNotificationState {
        UNKNOWN(-1),
        NOT_PRESENT(1),            // QUNS_NOT_PRESENT - screen locked / not in use
        BUSY(2),                   // QUNS_BUSY - fullscreen app / critical operation
        RUNNING_D3D_FULL_SCREEN(3),// QUNS_RUNNING_D3D_FULL_SCREEN - exclusive fullscreen D3D
        PRESENTATION_MODE(4),      // QUNS_PRESENTATION_MODE
        ACCEPTS_NOTIFICATIONS(5),  // QUNS_ACCEPTS_NOTIFICATIONS
        QUIET_TIME(6),             // QUNS_QUIET_TIME
        APP(7);                    // QUNS_APP - a fullscreen (Metro-style) app

        private final int value;
        UserNotificationState(int value) { this.value = value; }
        public int value() { return value; }

        static UserNotificationState from(int v) {
            for (UserNotificationState s : values()) if (s.value == v) return s;
            return UNKNOWN;
        }
    }

    private static final int MONITOR_DEFAULTTONEAREST = 2;
    private static final int SM_CXSCREEN = 0;
    private static final int SM_CYSCREEN = 1;

    /** Current shell notification state; UNKNOWN on any failure. */
    public static UserNotificationState userNotificationState() {
        try {
            IntByReference ref = new IntByReference(-1);
            int hr = Shell32Ext.INSTANCE.SHQueryUserNotificationState(ref);
            if (hr != 0) return UserNotificationState.UNKNOWN; // S_OK == 0
            return UserNotificationState.from(ref.getValue());
        } catch (Throwable t) {
            return UserNotificationState.UNKNOWN;
        }
    }

    /**
     * True when Windows reports exclusive fullscreen D3D, presentation mode,
     * busy, or a fullscreen app - i.e. a performance-sensitive session where a
     * battery saver should change nothing and throttle nothing.
     */
    private static volatile boolean cachedGaming;
    private static volatile long cachedGamingAtMs;

    public static boolean isGamingFullscreen() {
        long now = System.currentTimeMillis();
        if (now - cachedGamingAtMs < 2_000) return cachedGaming;
        boolean result = computeGamingFullscreen();
        cachedGaming = result;
        cachedGamingAtMs = now;
        return result;
    }

    private static boolean computeGamingFullscreen() {
        UserNotificationState s = userNotificationState();
        if (s == UserNotificationState.RUNNING_D3D_FULL_SCREEN
                || s == UserNotificationState.PRESENTATION_MODE
                || s == UserNotificationState.BUSY
                || s == UserNotificationState.APP) {
            return true;
        }
        return isForegroundFullscreen();
    }

    /** True when the foreground window's rect covers its entire monitor. */
    public static boolean isForegroundFullscreen() {
        try {
            User32 user32 = User32.INSTANCE;
            WinDef.HWND hwnd = user32.GetForegroundWindow();
            if (hwnd == null) return false;
            return isFullscreenWindow(user32, hwnd);
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean isFullscreenWindow(User32 user32, WinDef.HWND hwnd) {
        try {
            // A maximized window covers the whole monitor on displays without a
            // taskbar (secondary monitors, auto-hide) but is no game. The desktop
            // and shell windows cover it too.
            com.batterysaver.interop.User32Ext ext = com.batterysaver.interop.User32Ext.INSTANCE;
            if (ext.IsIconic(hwnd) || ext.IsZoomed(hwnd)) return false;
            char[] cls = new char[256];
            int n = ext.GetClassName(hwnd, cls, cls.length);
            String className = n > 0 ? new String(cls, 0, n) : "";
            if (className.equals("Progman") || className.equals("WorkerW")
                    || className.equals("Shell_TrayWnd") || className.equals("Screensaver")) {
                return false;
            }
            WinDef.RECT win = new WinDef.RECT();
            if (!user32.GetWindowRect(hwnd, win)) return false;

            WinUser.HMONITOR monitor = user32.MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST);
            WinDef.RECT monRect = null;
            if (monitor != null) {
                WinUser.MONITORINFO info = new WinUser.MONITORINFO();
                info.cbSize = info.size();
                if (user32.GetMonitorInfo(monitor, info).booleanValue()) {
                    monRect = info.rcMonitor;
                }
            }
            if (monRect == null) {
                // Fallback: primary screen size
                int sw = user32.GetSystemMetrics(SM_CXSCREEN);
                int sh = user32.GetSystemMetrics(SM_CYSCREEN);
                WinDef.RECT r = new WinDef.RECT();
                r.left = 0; r.top = 0; r.right = sw; r.bottom = sh;
                monRect = r;
            }
            // Covered the whole monitor (allow a 1px slack for rounding)?
            return win.left <= monRect.left + 1
                    && win.top <= monRect.top + 1
                    && win.right >= monRect.right - 1
                    && win.bottom >= monRect.bottom - 1;
        } catch (Throwable t) {
            return false;
        }
    }
}
