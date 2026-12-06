package com.batterysaver.service;

import com.batterysaver.service.SafetyPolicy.Context;
import com.batterysaver.service.SafetyPolicy.ProcessFacts;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The deterministic, gaming-safe policy must NEVER throttle anything unsafe.
 * Pure logic - no OS, no ordering, no hidden state.
 */
public class SafetyPolicyTest {

    private static final Context BASE = new Context(1000, "windowsbatterysaver.exe", 500, "chrome.exe", false, Set.of());

    private static ProcessFacts facts(long pid, String name) {
        return new ProcessFacts(pid, name, 1, true, false, false, false);
    }

    @Test
    void throttlesPlainBackgroundProcess() {
        assertTrue(SafetyPolicy.shouldThrottle(facts(2000, "someapp.exe"), BASE));
    }

    @Test
    void neverThrottlesSelf() {
        assertFalse(SafetyPolicy.shouldThrottle(facts(1000, "whatever.exe"), BASE));
    }

    @Test
    void neverThrottlesOwnExeSibling() {
        assertFalse(SafetyPolicy.shouldThrottle(facts(2000, "windowsbatterysaver.exe"), BASE));
    }

    @Test
    void neverThrottlesSystemIdleOrSystem() {
        assertFalse(SafetyPolicy.shouldThrottle(facts(0, "system idle process"), BASE));
        assertFalse(SafetyPolicy.shouldThrottle(facts(4, "system"), BASE));
        assertFalse(SafetyPolicy.shouldThrottle(facts(1, "system"), BASE));
    }

    @Test
    void neverThrottlesUnknownName() {
        assertFalse(SafetyPolicy.shouldThrottle(facts(2000, ""), BASE));
        assertFalse(SafetyPolicy.shouldThrottle(facts(2000, null), BASE));
        assertFalse(SafetyPolicy.shouldThrottle(facts(2000, "   "), BASE));
    }

    @Test
    void neverThrottlesSessionZero() {
        ProcessFacts f = new ProcessFacts(2000, "someservice.exe", 0, true, false, false, false);
        assertFalse(SafetyPolicy.shouldThrottle(f, BASE));
    }

    @Test
    void neverThrottlesAnotherSessionWhenSelfSessionKnown() {
        Context ctx = new Context(1000, "wbs.exe", 500, "chrome.exe", false, Set.of(), 1);
        ProcessFacts otherSession = new ProcessFacts(2000, "someapp.exe", 2, true, false, false, false);
        assertFalse(SafetyPolicy.shouldThrottle(otherSession, ctx));
        assertTrue(SafetyPolicy.shouldThrottle(facts(2000, "someapp.exe"), ctx));
    }

    @Test
    void neverThrottlesForegroundAndSiblingsAndTree() {
        // foreground pid itself
        assertFalse(SafetyPolicy.shouldThrottle(facts(500, "chrome.exe"), BASE));
        // exe-name sibling of foreground
        assertFalse(SafetyPolicy.shouldThrottle(facts(9999, "chrome.exe"), BASE));
        // in foreground tree
        ProcessFacts inTree = new ProcessFacts(2000, "conhost.exe", 1, true, true, false, false);
        assertFalse(SafetyPolicy.shouldThrottle(inTree, BASE));
    }

    @Test
    void neverThrottlesVisibleWindow() {
        ProcessFacts vis = new ProcessFacts(2000, "notepad.exe", 1, true, false, true, false);
        assertFalse(SafetyPolicy.shouldThrottle(vis, BASE));
    }

    @Test
    void neverThrottlesProtectedAndAntiCheat() {
        for (String p : new String[]{"dwm.exe","explorer.exe","csrss.exe","lsass.exe","svchost.exe",
                "audiodg.exe","taskmgr.exe","obs64.exe","discord.exe","conhost.exe",
                "easyanticheat.exe","beservice.exe","vanguard.exe","vgc.exe","battleye.exe",
                "startallback.exe","steam.exe","nvcontainer.exe","windowsbatterysaver.exe","java.exe"}) {
            assertFalse(SafetyPolicy.shouldThrottle(facts(2000, p), BASE), p + " must be protected");
        }
    }

    @Test
    void neverThrottlesUserExcluded() {
        Context ctx = new Context(1000, "wbs.exe", 500, "chrome.exe", false, Set.of("mygame.exe"));
        assertFalse(SafetyPolicy.shouldThrottle(facts(2000, "mygame.exe"), ctx));
    }

    @Test
    void gamingFullscreenThrottlesNothing() {
        Context gaming = new Context(1000, "wbs.exe", 500, "game.exe", true, Set.of());
        assertFalse(SafetyPolicy.shouldThrottle(facts(2000, "someapp.exe"), gaming));
    }

    @Test
    void nullInputsAreSafe() {
        assertFalse(SafetyPolicy.shouldThrottle(null, BASE));
        assertFalse(SafetyPolicy.shouldThrottle(facts(2000, "x.exe"), null));
    }

    @Test
    void caseInsensitiveNames() {
        assertTrue(SafetyPolicy.shouldThrottle(facts(2000, "SomeApp.EXE"), BASE));
        assertFalse(SafetyPolicy.shouldThrottle(facts(2000, "DWM.EXE"), BASE));
    }
}
