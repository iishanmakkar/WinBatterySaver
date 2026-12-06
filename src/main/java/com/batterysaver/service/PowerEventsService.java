package com.batterysaver.service;

import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef.HINSTANCE;
import com.sun.jna.platform.win32.WinDef.HWND;
import com.sun.jna.platform.win32.WinDef.LPARAM;
import com.sun.jna.platform.win32.WinDef.LRESULT;
import com.sun.jna.platform.win32.WinDef.WPARAM;
import com.sun.jna.platform.win32.WinUser;
import com.sun.jna.platform.win32.WinUser.MSG;
import com.sun.jna.platform.win32.WinUser.WNDCLASSEX;
import com.sun.jna.platform.win32.WinUser.WindowProc;

import com.batterysaver.interop.User32Ext;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Event-driven power notifications from a hidden message window.
 * <p>
 * Documented API only: {@code RegisterPowerSettingNotification} for
 * AC/battery/display/away-mode/saver/personality changes plus
 * {@code RegisterSuspendResumeNotification}. Replaces polling for these
 * transitions; a slow poll remains as a safety net elsewhere.
 * <p>
 * The callback runs on the pump thread, so events are handed to a single
 * dispatcher thread - never touch JavaFX state from here.
 */
public class PowerEventsService {

    public enum PowerEvent {
        AC_OR_BATTERY, BATTERY_PERCENT, DISPLAY_STATE, AWAY_MODE,
        BATTERY_SAVER, PLAN_PERSONALITY, SUSPEND, RESUME, POWER_STATUS_CHANGED
    }

    private static final String CLASS_NAME = "PacekilnPowerEventsWnd";

    // Documented power setting GUIDs.
    private static final String GUID_ACDC_POWER_SOURCE = "5d3e9a59-e9d5-4b00-a6bd-ff34ff516548";
    private static final String GUID_BATTERY_PERCENTAGE_REMAINING = "a7ad8041-b45a-4cae-87a3-eecbb468a9e1";
    private static final String GUID_SESSION_DISPLAY_STATUS = "2b84c20e-ad23-4ddf-93db-05ffbd7efca5";
    private static final String GUID_SYSTEM_AWAYMODE = "98a7f580-01f7-48aa-9c0f-44352c29e5c0";
    private static final String GUID_POWER_SAVING_STATUS = "e00958c0-c213-4ace-ac77-fecced2eeea5";
    private static final String GUID_POWERSCHEME_PERSONALITY = "245d8541-3943-4422-b025-13a784f679b7";

    private static final int WM_POWERBROADCAST = 0x0218;
    private static final int PBT_APMPOWERSTATUSCHANGE = 0x000A;
    private static final int PBT_APMSUSPEND = 0x0004;
    private static final int PBT_APMRESUMEAUTOMATIC = 0x0012;
    private static final int PBT_POWERSETTINGCHANGE = 0x8013;

    // The registered window class keeps the FIRST callback forever.
    private static final List<WindowProc> WND_PROCS = new java.util.concurrent.CopyOnWriteArrayList<>();

    private volatile HWND hwnd;
    private Thread pumpThread;
    private volatile boolean running;
    private volatile java.util.concurrent.atomic.AtomicBoolean registrationActive;
    private final Object registrationLock = new Object();
    private final List<Pointer> registrations = new ArrayList<>();
    private ExecutorService dispatcher;
    private volatile Consumer<PowerEvent> listener;

    public synchronized void start(Consumer<PowerEvent> onEvent) {
        if (running) return;
        this.listener = onEvent;
        dispatcher = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "power-events-dispatch");
            t.setDaemon(true);
            return t;
        });
        java.util.concurrent.atomic.AtomicBoolean active = new java.util.concurrent.atomic.AtomicBoolean(true);
        registrationActive = active;
        running = true;

        pumpThread = new Thread(() -> {
            HWND localHwnd = null;
            try {
                HINSTANCE hInst = Kernel32.INSTANCE.GetModuleHandle(null);
                WindowProc proc = new WindowProc() {
                    @Override
                    public LRESULT callback(HWND hWnd, int uMsg, WPARAM wParam, LPARAM lParam) {
                        if (uMsg == WM_POWERBROADCAST) {
                            int type = wParam.intValue();
                            if (type == PBT_POWERSETTINGCHANGE && lParam != null) {
                                Pointer p = new Pointer(lParam.longValue());
                                String guid = guidToString(p);
                                PowerEvent ev = eventForGuid(guid);
                                if (ev != null) dispatch(ev);
                            } else if (type == PBT_APMPOWERSTATUSCHANGE) {
                                dispatch(PowerEvent.POWER_STATUS_CHANGED);
                            } else if (type == PBT_APMSUSPEND) {
                                dispatch(PowerEvent.SUSPEND);
                            } else if (type == PBT_APMRESUMEAUTOMATIC) {
                                dispatch(PowerEvent.RESUME);
                            }
                            return new LRESULT(0);
                        } else if (uMsg == WinUser.WM_DESTROY) {
                            User32.INSTANCE.PostQuitMessage(0);
                            return new LRESULT(0);
                        }
                        return User32.INSTANCE.DefWindowProc(hWnd, uMsg, wParam, lParam);
                    }
                };
                synchronized (WND_PROCS) { if (WND_PROCS.isEmpty()) WND_PROCS.add(proc); }
                WNDCLASSEX wc = new WNDCLASSEX();
                wc.cbSize = wc.size();
                wc.lpfnWndProc = proc;
                wc.hInstance = hInst;
                wc.lpszClassName = CLASS_NAME;
                User32.INSTANCE.RegisterClassEx(wc);

                localHwnd = User32.INSTANCE.CreateWindowEx(
                        0, CLASS_NAME, "PacekilnPowerEvents", 0,
                        0, 0, 0, 0, null, null, hInst, null);
                if (localHwnd == null) {
                    System.err.println("PowerEventsService: CreateWindowEx failed");
                    if (registrationActive == active) running = false;
                    return;
                }
                synchronized (registrationLock) {
                    if (!active.get()) return;
                    hwnd = localHwnd;
                    registerAll(localHwnd);
                }

                MSG msg = new MSG();
                while (active.get()) {
                    int ret = User32.INSTANCE.GetMessage(msg, null, 0, 0);
                    if (ret == 0 || ret == -1) break;
                    User32.INSTANCE.TranslateMessage(msg);
                    User32.INSTANCE.DispatchMessage(msg);
                }
            } catch (Throwable e) {
                System.err.println("PowerEventsService pump error: " + e.getMessage());
            } finally {
                unregisterAll();
                if (localHwnd != null) {
                    try { User32.INSTANCE.DestroyWindow(localHwnd); } catch (Throwable ignored) {}
                }
                if (localHwnd != null && localHwnd.equals(hwnd)) hwnd = null;
                if (registrationActive == active) running = false;
            }
        }, "power-events-pump");
        pumpThread.setDaemon(true);
        pumpThread.start();
    }

    private void registerAll(HWND h) {
        for (String guid : new String[]{GUID_ACDC_POWER_SOURCE, GUID_BATTERY_PERCENTAGE_REMAINING,
                GUID_SESSION_DISPLAY_STATUS, GUID_SYSTEM_AWAYMODE,
                GUID_POWER_SAVING_STATUS, GUID_POWERSCHEME_PERSONALITY}) {
            try {
                Pointer reg = User32Ext.INSTANCE.RegisterPowerSettingNotification(
                        h, com.sun.jna.platform.win32.Guid.GUID.fromString(guid),
                        User32Ext.DEVICE_NOTIFY_WINDOW_HANDLE);
                if (reg != null) registrations.add(reg);
            } catch (Throwable t) {
                System.err.println("PowerEventsService: register " + guid + " failed: " + t.getMessage());
            }
        }
        try {
            Pointer reg = User32Ext.INSTANCE.RegisterSuspendResumeNotification(h, User32Ext.DEVICE_NOTIFY_WINDOW_HANDLE);
            if (reg != null) registrations.add(reg);
        } catch (Throwable t) {
            System.err.println("PowerEventsService: suspend/resume registration failed: " + t.getMessage());
        }
    }

    private void unregisterAll() {
        synchronized (registrationLock) {
            for (Pointer p : registrations) {
                try { User32Ext.INSTANCE.UnregisterPowerSettingNotification(p); } catch (Throwable ignored) {}
            }
            registrations.clear();
        }
    }

    public synchronized void stop() {
        java.util.concurrent.atomic.AtomicBoolean active = registrationActive;
        synchronized (registrationLock) {
            if (active != null) active.set(false);
        }
        running = false;
        HWND h = hwnd;
        if (h != null) {
            try { User32.INSTANCE.PostMessage(h, WinUser.WM_CLOSE, new WPARAM(0), new LPARAM(0)); } catch (Throwable ignored) {}
        }
        if (pumpThread != null) {
            try { pumpThread.join(1000); } catch (InterruptedException ignored) {}
            pumpThread = null;
        }
        if (dispatcher != null) {
            dispatcher.shutdownNow();
            dispatcher = null;
        }
        registrationActive = null;
    }

    private void dispatch(PowerEvent ev) {
        Consumer<PowerEvent> l = listener;
        ExecutorService d = dispatcher;
        if (l == null || d == null) return;
        try {
            d.execute(() -> {
                try { l.accept(ev); } catch (Throwable t) {
                    System.err.println("PowerEventsService listener error: " + t.getMessage());
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // shutting down
        }
    }

    static PowerEvent eventForGuid(String guid) {
        if (guid == null) return null;
        switch (guid.toLowerCase(Locale.ROOT)) {
            case GUID_ACDC_POWER_SOURCE: return PowerEvent.AC_OR_BATTERY;
            case GUID_BATTERY_PERCENTAGE_REMAINING: return PowerEvent.BATTERY_PERCENT;
            case GUID_SESSION_DISPLAY_STATUS: return PowerEvent.DISPLAY_STATE;
            case GUID_SYSTEM_AWAYMODE: return PowerEvent.AWAY_MODE;
            case GUID_POWER_SAVING_STATUS: return PowerEvent.BATTERY_SAVER;
            case GUID_POWERSCHEME_PERSONALITY: return PowerEvent.PLAN_PERSONALITY;
            default: return null;
        }
    }

    /** POWERBROADCAST_SETTING.PowerSetting is a GUID at offset 0 of lParam. */
    static String guidToString(Pointer p) {
        if (p == null) return null;
        int d1 = p.getInt(0);
        int d2 = p.getShort(4) & 0xFFFF;
        int d3 = p.getShort(6) & 0xFFFF;
        byte[] d4 = p.getByteArray(8, 8);
        return String.format(Locale.ROOT, "%08x-%04x-%04x-%02x%02x-%02x%02x%02x%02x%02x%02x",
                d1, d2, d3, d4[0], d4[1], d4[2], d4[3], d4[4], d4[5], d4[6], d4[7]);
    }
}
