package com.batterysaver.service;

import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef.HINSTANCE;
import com.sun.jna.platform.win32.WinDef.HWND;
import com.sun.jna.platform.win32.WinDef.LRESULT;
import com.sun.jna.platform.win32.WinDef.WPARAM;
import com.sun.jna.platform.win32.WinDef.LPARAM;
import com.sun.jna.platform.win32.WinUser;
import com.sun.jna.platform.win32.WinUser.MSG;
import com.sun.jna.platform.win32.WinUser.WNDCLASSEX;
import com.sun.jna.platform.win32.WinUser.WindowProc;
import javafx.application.Platform;

/**
 * Real hotkey implementation using a hidden native window via JNA.
 * RegisterHotKey requires a window message loop - JavaFX has no native pump.
 * Pattern: hidden window + dedicated daemon thread + GetMessage/DispatchMessage loop.
 */
public class HotkeyService {
    private static final int HOTKEY_ID = 1;
    private static final String CLASS_NAME = "BatterySaverHotkeyWnd";

    private volatile HWND hwnd; // written by pump thread, read by unregister() - must be volatile
    private Thread pumpThread;
    private volatile boolean running = false;
    // Per-registration ownership: an old pump thread must never keep looping
    // (or clean up a newer registration's window) after register() replaces it.
    private volatile java.util.concurrent.atomic.AtomicBoolean registrationActive;
    // JNA callbacks need a strong reference: RegisterClassEx keeps the FIRST
    // callback pointer, but a field overwritten by the next registration could
    // be GC'd and crash on the next WM_HOTKEY.
    private static final java.util.List<WindowProc> WND_PROCS = new java.util.concurrent.CopyOnWriteArrayList<>();
    // Serializes the active-check + RegisterHotKey window so a superseded pump
    // can never register after unregister() has timed out its join.
    private final Object registrationLock = new Object();
    private volatile Runnable onPress;
    // Last combo that actually registered: a failed change must not leave the
    // app with no hotkey at all.
    private volatile int lastGoodModifiers;
    private volatile int lastGoodVk;
    private static final int MOD_NOREPEAT = 0x4000;

    // Legacy constructor for backward compat
    public HotkeyService(Runnable onPress) {
        this.onPress = onPress;
    }

    public HotkeyService() {
    }

    /**
     * Register a system-wide hotkey. Must be called once.
     *
     * @param modifiers WinUser MOD_* flags (e.g. MOD_CONTROL|MOD_ALT = 0x0003)
     * @param vk        virtual key code (e.g. 0x42 = 'B')
     * @param onPress   callback on hotkey press (dispatched to FX thread)
     */
    public synchronized void register(int modifiers, int vk, Runnable onPress) {
        if (modifiers == 0 || vk == 0) {
            System.err.println("HotkeyService: refusing bare-key hotkey (modifiers=0 or vk=0)");
            return;
        }
        if (running) unregister();
        final int previousMods = lastGoodModifiers;
        final int previousVk = lastGoodVk;
        this.onPress = onPress;
        java.util.concurrent.atomic.AtomicBoolean active = new java.util.concurrent.atomic.AtomicBoolean(true);
        registrationActive = active;
        running = true;

        pumpThread = new Thread(() -> {
            // Thread-confined: each pump thread owns exactly one window. The shared
            // `hwnd` field is only published for unregister()'s PostMessage - the
            // old thread's cleanup must never touch a newer registration's window.
            HWND localHwnd = null;
            try {
                HINSTANCE hInst = Kernel32.INSTANCE.GetModuleHandle(null);

                WindowProc proc = new WindowProc() {
                    @Override
                    public LRESULT callback(HWND hWnd, int uMsg, WPARAM wParam, LPARAM lParam) {
                        if (uMsg == WinUser.WM_HOTKEY) {
                            int id = wParam.intValue();
                            if (id == HOTKEY_ID && HotkeyService.this.onPress != null) {
                                // Ensure FX thread for UI mutations
                                if (Platform.isFxApplicationThread()) {
                                    HotkeyService.this.onPress.run();
                                } else {
                                    Platform.runLater(HotkeyService.this.onPress);
                                }
                            }
                            return new LRESULT(0);
                        } else if (uMsg == WinUser.WM_DESTROY) {
                            User32.INSTANCE.PostQuitMessage(0);
                            return new LRESULT(0);
                        }
                        return User32.INSTANCE.DefWindowProc(hWnd, uMsg, wParam, lParam);
                    }
                };

                // Only the FIRST proc is ever used by the registered window class;
                // retain just that one for the process lifetime (no growth per save).
                synchronized (WND_PROCS) { if (WND_PROCS.isEmpty()) WND_PROCS.add(proc); }
                WNDCLASSEX wc = new WNDCLASSEX();
                wc.cbSize = wc.size();
                wc.lpfnWndProc = proc;
                wc.hInstance = hInst;
                wc.lpszClassName = CLASS_NAME;

                // RegisterClassEx may fail if already registered - that's ok
                User32.INSTANCE.RegisterClassEx(wc);

                localHwnd = User32.INSTANCE.CreateWindowEx(
                        0, CLASS_NAME, "BatterySaverHiddenWnd",
                        0, 0, 0, 0, 0,
                        null, null, hInst, null);

                if (localHwnd == null) {
                    System.err.println("HotkeyService: CreateWindowEx failed");
                    if (registrationActive == active) running = false;
                    return;
                }
                // Superseded while starting up: never steal the hotkey ID from the
                // registration that replaced us. Check + register are atomic
                // against unregister()'s active=false under registrationLock.
                synchronized (registrationLock) {
                    if (!active.get()) return;
                    hwnd = localHwnd; // publish for unregister()'s PostMessage
                    // MOD_NOREPEAT: without it, holding the combo toggles repeatedly.
                    boolean ok = User32.INSTANCE.RegisterHotKey(localHwnd, HOTKEY_ID, modifiers | MOD_NOREPEAT, vk);
                    if (ok) {
                        lastGoodModifiers = modifiers;
                        lastGoodVk = vk;
                    } else {
                        System.err.println("HotkeyService: RegisterHotKey failed - hotkey already in use?");
                        // Restore the previously working combo: the old binding
                        // was already released, so otherwise NO hotkey works.
                        boolean restored = previousMods != 0 && previousVk != 0
                                && User32.INSTANCE.RegisterHotKey(localHwnd, HOTKEY_ID, previousMods | MOD_NOREPEAT, previousVk);
                        if (restored) {
                            System.err.println("HotkeyService: previous hotkey restored");
                        } else if (registrationActive == active) {
                            running = false; // no hotkey is active - do not claim otherwise
                        }
                    }
                }

                MSG msg = new MSG();
                while (active.get()) {
                    int ret = User32.INSTANCE.GetMessage(msg, null, 0, 0);
                    if (ret == 0 || ret == -1) break; // WM_QUIT or error
                    User32.INSTANCE.TranslateMessage(msg);
                    User32.INSTANCE.DispatchMessage(msg);
                }
            } catch (Throwable e) {
                System.err.println("HotkeyService pump error: " + e.getMessage());
            } finally {
                // Cleanup ONLY this thread's window, on this thread (Windows requires
                // DestroyWindow from the creating thread)
                cleanupNative(localHwnd);
                // Don't clobber a newer registration's published handle/state
                if (localHwnd != null && localHwnd.equals(hwnd)) hwnd = null;
                if (registrationActive == active) running = false;
            }
        }, "hotkey-pump");
        pumpThread.setDaemon(true);
        pumpThread.start();
    }

    private void cleanupNative(HWND h) {
        if (h == null) return;
        try {
            User32.INSTANCE.UnregisterHotKey(h.getPointer(), HOTKEY_ID);
            User32.INSTANCE.DestroyWindow(h);
        } catch (Exception ignored) {}
    }

    public synchronized void unregister() {
        java.util.concurrent.atomic.AtomicBoolean active = registrationActive;
        synchronized (registrationLock) {
            if (active != null) active.set(false); // the pump's own loop now exits
        }
        running = false;
        // WM_CLOSE is dispatched on the pump thread, where WM_DESTROY posts
        // WM_QUIT to the correct (pump) thread's queue and cleanupNative() runs
        // on the window-owning thread.
        HWND h = hwnd;
        if (h != null) {
            try { User32.INSTANCE.PostMessage(h, WinUser.WM_CLOSE, new WPARAM(0), new LPARAM(0)); } catch (Exception ignored) {}
        }
        if (pumpThread != null) {
            pumpThread.interrupt();
            try { pumpThread.join(1000); } catch (InterruptedException ignored) {}
            pumpThread = null;
        }
        // Never call DestroyWindow from this thread - Windows requires the
        // window-owning thread. If the pump is stuck it is a daemon and cleans up
        // its own window when it wakes.
        registrationActive = null;
    }

    public boolean isRunning() { return running; }
}
