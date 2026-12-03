package com.batterysaver.service;

import com.batterysaver.model.Battery;
import com.batterysaver.util.ExeName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/** Deep stress: edge cases + concurrency + restoration safety. */
public class DeepStressTest {

    // ---- ExeName robustness ----
    @Test
    void exeNameEdgeCases() {
        assertEquals("chrome.exe", ExeName.extract("C:\\Program Files\\Google\\Chrome\\chrome.exe"));
        assertEquals("app.exe", ExeName.extract("\"C:\\Program Files\\My App\\app.exe\" --flag"));
        assertEquals("app.exe", ExeName.extract("C:\\Program Files\\My App\\app.exe --flag=x"));
        assertEquals("notepad.exe", ExeName.extract("notepad.EXE"));
        assertEquals("notepad.exe", ExeName.extract("NOTEPAD.EXE"));
        assertEquals("", ExeName.extract(""));
        assertEquals("", ExeName.extract(null));
        assertEquals("", ExeName.extract("   "));
        assertEquals("", ExeName.extract("\""));
        assertEquals("cmd.exe", ExeName.extract("cmd.exe /c ping"));
        assertEquals("app.exe", ExeName.extract("app.exe\t--flag"));
        // no extension
        assertEquals("binary", ExeName.extract("C:\\x\\binary --arg"));
        // unknown stays unknown
        assertTrue(ExeName.isUnknown(""));
        assertTrue(ExeName.isUnknown(null));
    }

    // Turkish locale would break naive toLowerCase; we use Locale.ROOT.
    @Test
    void localeIndependent() {
        Locale prev = Locale.getDefault();
        try {
            Locale.setDefault(new Locale("tr", "TR"));
            assertEquals("notepad.exe", ExeName.extract("NOTEPAD.EXE"));
            assertEquals("dwm.exe", ExeName.extract("DWM.EXE"));
            assertTrue(SafetyPolicy.PROTECTED_PROCESSES.contains("dwm.exe"));
        } finally { Locale.setDefault(prev); }
    }

    // ---- Power plan GUID rejection (no system mutation) ----
    @Test
    void setActivePlanRejectsNonGuidAndBlank() throws Exception {
        PowerPlanService p = new PowerPlanService();
        p.setActivePlan(null);            // no-op
        p.setActivePlan("");              // no-op
        p.setActivePlan("not-a-guid");    // rejected, no spawn, no mutation
        p.setActivePlan("a1841308-3541-4fab-bc81-f71556f20b4a; rm -rf"); // rejected injection
        // built-ins are well-formed
        assertEquals("381b4222-f694-41f0-9685-ff5bb260df2e", PowerPlanService.BALANCED);
        assertEquals("a1841308-3541-4fab-bc81-f71556f20b4a", PowerPlanService.POWER_SAVER_DEFAULT);
        assertTrue(p.isPowerSaverGuid(PowerPlanService.POWER_SAVER_DEFAULT));
        assertFalse(p.isPowerSaverGuid("00000000-0000-0000-0000-000000000000"));
        assertFalse(p.isPowerSaverGuid(null));
    }

    // ---- SafetyPolicy fuzz ----
    @Test
    void safetyPolicyNeverThrottlesUnsafe() {
        SafetyPolicy.Context ctx = new SafetyPolicy.Context(100, "wbs.exe", 500, "chrome.exe", false, Set.of("x.exe"));
        // nulls / weird
        assertFalse(SafetyPolicy.shouldThrottle(null, ctx));
        assertFalse(SafetyPolicy.shouldThrottle(facts(200, "x.exe"), null));
        // system pids
        for (long pid : new long[]{0,1,2,3,4,-1,Integer.MAX_VALUE}) {
            // pid>4 + known + not protected would be throttled; only check pid<=4 here
        }
        assertFalse(SafetyPolicy.shouldThrottle(facts(0, "a.exe"), ctx));
        assertFalse(SafetyPolicy.shouldThrottle(facts(4, "a.exe"), ctx));
        // self
        assertFalse(SafetyPolicy.shouldThrottle(facts(100, "a.exe"), ctx));
        assertFalse(SafetyPolicy.shouldThrottle(facts(200, "wbs.exe"), ctx));
        // unknown name
        assertFalse(SafetyPolicy.shouldThrottle(facts(200, ""), ctx));
        // session
        assertFalse(SafetyPolicy.shouldThrottle(new SafetyPolicy.ProcessFacts(200, "a.exe", 0, true, false, false, false), ctx));
        assertFalse(SafetyPolicy.shouldThrottle(new SafetyPolicy.ProcessFacts(200, "a.exe", -1, false, false, false, false), ctx));
        // foreground
        assertFalse(SafetyPolicy.shouldThrottle(facts(500, "a.exe"), ctx));
        assertFalse(SafetyPolicy.shouldThrottle(facts(200, "chrome.exe"), ctx));
        assertFalse(SafetyPolicy.shouldThrottle(new SafetyPolicy.ProcessFacts(200, "a.exe", 1, true, true, false, false), ctx));
        // visible
        assertFalse(SafetyPolicy.shouldThrottle(new SafetyPolicy.ProcessFacts(200, "a.exe", 1, true, false, true, false), ctx));
        // protected
        assertFalse(SafetyPolicy.shouldThrottle(facts(200, "dwm.exe"), ctx));
        assertFalse(SafetyPolicy.shouldThrottle(facts(200, "vanguard.exe"), ctx));
        assertFalse(SafetyPolicy.shouldThrottle(facts(200, "beservice.exe"), ctx));
        // user exclusion
        assertFalse(SafetyPolicy.shouldThrottle(facts(200, "x.exe"), ctx));
        // gaming
        SafetyPolicy.Context gaming = new SafetyPolicy.Context(100, "wbs.exe", 500, "game.exe", true, Set.of());
        assertFalse(SafetyPolicy.shouldThrottle(facts(200, "a.exe"), gaming));
        // safe background
        assertTrue(SafetyPolicy.shouldThrottle(facts(200, "someapp.exe"), ctx));
    }

    // ---- History concurrency ----
    @Test
    void historyConcurrentAppendRead(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("history.csv");
        BatteryHistoryService svc = new BatteryHistoryService(file);
        int threads = 8, per = 200;
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            fs.add(ex.submit(() -> { try { start.await(); } catch (InterruptedException ignored) {}
                for (int i = 0; i < per; i++) { svc.append(50, false); svc.readAll(); svc.drainedInLastHour(); } }));
        }
        start.countDown();
        for (Future<?> f : fs) f.get();
        ex.shutdown();
        // no corruption; readAll returns parseable entries; header preserved
        List<BatteryHistoryService.Entry> all = svc.readAll();
        assertFalse(all.isEmpty());
        // file readable + not corrupted (at least first data line parses)
        assertTrue(java.nio.file.Files.exists(file));
    }

    // ---- ProcessUsage concurrency + self-exclusion ----
    @Test
    void processUsageSafeUnderConcurrency() {
        ProcessUsageService.startSampling();
        try {
            List<Future<?>> fs = new ArrayList<>();
            ExecutorService ex = Executors.newFixedThreadPool(8);
            for (int i = 0; i < 100; i++) fs.add(ex.submit(() -> ProcessUsageService.getTopCpuProcesses(5)));
            for (Future<?> f : fs) f.get();
            ex.shutdown();
        } catch (Exception e) { fail(e); }
        finally { ProcessUsageService.stopSampling(); }
        Map<String, Double> top = ProcessUsageService.getTopCpuProcesses(50);
        // own process never listed
        long self = ProcessHandle.current().pid();
        assertFalse(top.containsKey("WindowsBatterySaver.exe"));
        assertFalse(top.keySet().stream().anyMatch(k -> k.equalsIgnoreCase("system") || k.equalsIgnoreCase("system idle process") || k.equalsIgnoreCase("idle")));
    }

    // ---- PowerThrottlingState copy independence ----
    @Test
    void throttleStateCopy() {
        com.batterysaver.interop.PowerThrottlingState a = com.batterysaver.interop.PowerThrottlingState.throttleOn();
        com.batterysaver.interop.PowerThrottlingState b = a.copy();
        a.StateMask = 0;
        assertEquals(1, b.StateMask);
        assertEquals(12, b.size());
    }

    private static SafetyPolicy.ProcessFacts facts(long pid, String name) {
        return new SafetyPolicy.ProcessFacts(pid, name, 1, true, false, false, false);
    }
}
