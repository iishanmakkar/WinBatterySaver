package com.batterysaver.interop;

import com.sun.jna.Native;
import com.sun.jna.platform.win32.WinDef.HWND;
import com.sun.jna.win32.StdCallLibrary;
import com.sun.jna.win32.W32APIOptions;

/**
 * shell32.dll binding for launching processes with elevation (runas verb).
 * Used by the "Restart as Administrator" feature so EcoQoS can throttle
 * elevated and background-service processes too.
 */
public interface Shell32Ext extends StdCallLibrary {
    Shell32Ext INSTANCE = Native.load("shell32", Shell32Ext.class, W32APIOptions.DEFAULT_OPTIONS);

    int SW_SHOWNORMAL = 1;

    /**
     * ShellExecuteW. With lpOperation="runas" this triggers the UAC consent flow
     * and launches the elevated copy; it returns only after the dialog is resolved.
     *
     * @return HINSTANCE (pointer-sized) - a value {@code > 32} means success;
     *         small values are error codes (5 = UAC declined, 2 = file not found).
     *         Declared as HINSTANCE, not Java long: long is 64-bit in JNA even on
     *         a 32-bit JVM, where the upper half of the return value is garbage.
     */
    com.sun.jna.platform.win32.WinDef.HINSTANCE ShellExecute(HWND hwnd, String lpOperation, String lpFile, String lpParameters, String lpDirectory, int nShowCmd);

    /**
     * shell32!SHQueryUserNotificationState (documented, read-only). Returns
     * S_OK (0); pNotificationState receives a QUNS_* value
     * (1 NOT_PRESENT, 2 BUSY, 3 RUNNING_D3D_FULL_SCREEN, 4 PRESENTATION_MODE,
     * 5 ACCEPTS_NOTIFICATIONS, 6 QUIET_TIME, 7 APP).
     */
    int SHQueryUserNotificationState(com.sun.jna.ptr.IntByReference pNotificationState);
}
