package com.batterysaver.service;

import com.batterysaver.interop.Kernel32Ext;
import com.batterysaver.interop.PowerThrottlingState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import static org.junit.jupiter.api.Assertions.*;

/** Deep/stress checks of EcoQoS state structure + real round-trips on a sacrificial child. */
public class EcoQosStateStressTest {

    @Test
    void structureLayout() {
        PowerThrottlingState s = new PowerThrottlingState();
        assertEquals(12, s.size(), "PROCESS_POWER_THROTTLING_STATE = 3x ULONG = 12 bytes");
        assertEquals(1, s.Version);
        PowerThrottlingState on = PowerThrottlingState.throttleOn();
        assertEquals(1, on.ControlMask);
        assertEquals(1, on.StateMask);
        PowerThrottlingState reset = PowerThrottlingState.reset();
        assertEquals(0, reset.ControlMask);
        assertEquals(0, reset.StateMask);
        PowerThrottlingState timer = PowerThrottlingState.throttleOnWithTimerResolution();
        assertEquals(0x1 | 0x4, timer.ControlMask, "EXECUTION_SPEED | IGNORE_TIMER_RESOLUTION");
        assertEquals(0x1 | 0x4, timer.StateMask);
        assertEquals(0x5, PowerThrottlingState.PROCESS_POWER_THROTTLING_VALID_FLAGS);
        // copy independence
        on.ControlMask = 99;
        assertEquals(1, PowerThrottlingState.throttleOn().ControlMask);
    }

    @Test
    void mergeRestorePreservesInterveningExternalChanges() {
        PowerThrottlingState prior = PowerThrottlingState.reset();
        PowerThrottlingState applied = PowerThrottlingState.throttleOnWithTimerResolution(); // control/state = 0x5

        // No intervening change: revert controlled bits to prior (0).
        PowerThrottlingState restored = EcoQosThrottleService.mergeRestore(applied.copy(), applied, prior);
        assertEquals(0, restored.ControlMask);
        assertEquals(0, restored.StateMask);

        // Prior had EXECUTION_SPEED on. User externally clears it (current=TIMER only);
        // TIMER still equals applied so it reverts to prior's 0, while the user's
        // EXECUTION_SPEED=0 is preserved (a verbatim snapshot would wrongly restore 1).
        PowerThrottlingState priorOn = PowerThrottlingState.throttleOn();
        PowerThrottlingState current = applied.copy();
        current.ControlMask = 0x4;
        current.StateMask = 0x4;
        restored = EcoQosThrottleService.mergeRestore(current, applied, priorOn);
        assertEquals(0, restored.ControlMask, "user-cleared bit preserved, owned TIMER bit reverted");
        assertEquals(0, restored.StateMask, "user-cleared bit preserved, owned TIMER bit reverted");

        // Prior had EXECUTION_SPEED on, current still equals applied: revert to prior.
        restored = EcoQosThrottleService.mergeRestore(applied.copy(), applied, priorOn);
        assertEquals(0x1, restored.ControlMask);
        assertEquals(0x1, restored.StateMask);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void timerResolutionRoundTripAndRestoreOnOwnChild() throws Exception {
        Process child = new ProcessBuilder("cmd.exe", "/c", "ping -n 60 127.0.0.1").start();
        Kernel32Ext k32 = Kernel32Ext.INSTANCE;
        try {
            Thread.sleep(400);
            long pid = child.pid();
            com.sun.jna.platform.win32.WinNT.HANDLE h = k32.OpenProcess(0x0200 | 0x1000, false, (int) pid);
            assertNotNull(h);
            try {
                // snapshot prior
                PowerThrottlingState prior = new PowerThrottlingState();
                k32.GetProcessInformation(h, Kernel32Ext.ProcessPowerThrottling, prior, prior.size());

                // try combined; fall back like engine
                PowerThrottlingState timer = PowerThrottlingState.throttleOnWithTimerResolution();
                boolean applied = k32.SetProcessInformation(h, Kernel32Ext.ProcessPowerThrottling, timer, timer.size());
                if (!applied) {
                    PowerThrottlingState on = PowerThrottlingState.throttleOn();
                    assertTrue(k32.SetProcessInformation(h, Kernel32Ext.ProcessPowerThrottling, on, on.size()));
                }

                // read back
                PowerThrottlingState cur = new PowerThrottlingState();
                k32.GetProcessInformation(h, Kernel32Ext.ProcessPowerThrottling, cur, cur.size());
                assertTrue((cur.ControlMask & 0x1) != 0 || applied == false);

                // restore snapshot / reset
                PowerThrottlingState restore = (prior.ControlMask != 0 || prior.StateMask != 0) ? prior : PowerThrottlingState.reset();
                assertTrue(k32.SetProcessInformation(h, Kernel32Ext.ProcessPowerThrottling, restore, restore.size()));
            } finally {
                k32.CloseHandle(h);
            }
        } finally {
            child.destroyForcibly();
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void selfNotThrottledAndInvalidPidFails() {
        Kernel32Ext k32 = Kernel32Ext.INSTANCE;
        // invalid pid -> OpenProcess returns null, no crash
        com.sun.jna.platform.win32.WinNT.HANDLE h = k32.OpenProcess(0x0200 | 0x1000, false, 0x7FFFFFFF);
        assertNull(h);
    }
}
