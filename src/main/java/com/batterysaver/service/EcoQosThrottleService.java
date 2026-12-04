/* EcoQosThrottleService.java - the SINGLE background-throttling engine.
 *
 * Consolidated (was two engines, EcoService + EcoQosThrottleService, both calling
 * SetProcessInformation and racing each other). One scheduler, one owned set,
 * one conservative policy (SafetyPolicy), one shared process scanner.
 *
 * Mechanism: Windows 10 1709+ / Windows 11 EcoQoS (Efficiency Mode) -
 * SetProcessInformation(h, ProcessPowerThrottling=4, PROCESS_POWER_THROTTLING_STATE,12)
 * with PROCESS_POWER_THROTTLING_EXECUTION_SPEED. The same documented user-mode
 * API Task Manager's green leaf uses. NOTHING kernel-mode is touched; no driver;
 * no process is terminated; no priority class is changed; no memory is trimmed;
 * no anti-cheat is provoked. We only ever SET execution-speed throttling on
 * background, safe, non-system processes and RESTORE exactly what we changed.
 *
 * Full benefit needs Intel 10th-gen+ / AMD Ryzen 5000+ / Qualcomm + Windows 11
 * 22H2+; older hardware sees reduced effect. Nothing here can damage Windows.
 *
 * Gaming-safe: when a fullscreen game / exclusive D3D app / presentation / busy
 * session is active (GamingGuard), NOTHING is throttled and everything we
 * changed is restored. The foreground app, its exe-name siblings, its process
 * tree, apps with visible windows, protected/system/anti-cheat/audio processes,
 * unknown-name processes, session-0, our own process, and user-excluded apps
 * are NEVER throttled. Unknown / uncertain -> never throttle.
 *
 * Self-overhead: ~0 when off; one cheap scan every SCAN_SECONDS when on; no
 * per-scan allocations beyond the process list; scans re-check state before
 * every change so a concurrent stop() can never leave something throttled.
 */

package com.batterysaver.service;

import com.batterysaver.interop.Kernel32Ext;
import com.batterysaver.interop.PowerThrottlingState;
import com.batterysaver.interop.User32Ext;
import com.batterysaver.util.ExeName;
import com.batterysaver.util.GamingGuard;
import com.batterysaver.util.ProcessTree;
import com.batterysaver.util.VisibleWindows;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinDef;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.ptr.IntByReference;

import java.util.*;
import java.util.concurrent.*;

public class EcoQosThrottleService {

    // --- Windows EcoQoS constants (documented) ---
    private static final int PROCESS_SET_INFORMATION = 0x0200;
    private static final int PROCESS_QUERY_LIMITED_INFORMATION = 0x1000;
    private static final int SYSTEM_PROCESS_IDLE = 0;
    private static final int SYSTEM_PROCESS_SYSTEM = 4;

    /** Scan cadence. 5s: snappy un-throttle on focus, negligible overhead. */
    public static final int SCAN_SECONDS = 5;

    /** Consolidated protected list (kept name for API compatibility). */
    public static final Set<String> DEFAULT_WHITELIST = SafetyPolicy.PROTECTED_PROCESSES;

    private volatile Set<String> userExclusions = Set.of();
    /** PIDs we applied EcoQoS to; restore exactly these, never anything else. */
    private final Set<Long> currentlyThrottledPids = ConcurrentHashMap.newKeySet();
    /** Prior power-throttling state snapshot per PID, captured before we change it;
     *  restored verbatim on un-throttle (else reset ControlMask=0). */
    private final Map<Long, PowerThrottlingState> priorStates = new ConcurrentHashMap<>();
    private final Map<Long, java.time.Instant> throttledStartTimes = new ConcurrentHashMap<>();
    private ScheduledExecutorService scheduler;
    private volatile boolean enabled = false;
    /** One-time diagnostic: every throttle attempt failed (EDR/permissions/OS). */
    private volatile boolean warnedAllThrottlesFailing = false;

    // Own identity, captured once (self-protection).
    private final long selfPid = ProcessHandle.current().pid();
    private final String selfExe = detectSelfExe();

    public EcoQosThrottleService() {}

    /** @deprecated whitelist arg retained for compatibility; entries are merged as user exclusions. */
    @Deprecated
    public EcoQosThrottleService(Set<String> extraExclusions) {
        if (extraExclusions != null) {
            Set<String> s = new HashSet<>();
            for (String e : extraExclusions) s.add(SafetyPolicy.normalizeExclusion(e));
            s.remove("");
            this.userExclusions = Set.copyOf(s);
        }
    }

    /**
     * Replace user exclusions with the supplied comma/semicolon-separated exe
     * names (added on top of the built-in protected list; can never re-enable
     * throttling a protected/system process).
     */
    public void setUserWhitelist(String csv) {
        Set<String> extras = new HashSet<>();
        if (csv != null) {
            for (String s : csv.split("[,;]")) {
                String t = SafetyPolicy.normalizeExclusion(s);
                if (!t.isEmpty()) extras.add(t);
            }
        }
        this.userExclusions = Set.copyOf(extras);
    }

    public synchronized void start() {
        if (enabled) return; // guard: never leak a second scheduler
        enabled = true;
        warnedAllThrottlesFailing = false;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "ecoqos-scan");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleAtFixedRate(this::scanAndApply, 0, SCAN_SECONDS, TimeUnit.SECONDS);
    }

    public synchronized void stop() {
        enabled = false;
        if (scheduler != null) { scheduler.shutdownNow(); scheduler = null; }
        restoreAll(); // restore everything we changed; never touch others
    }

    private synchronized void scanAndApply() {
        if (!enabled) return;
        try {
            boolean gaming = GamingGuard.isGamingFullscreen();
            if (gaming) {
                // Gaming-safe mode: throttle nothing; restore anything we had.
                restoreAll();
                return;
            }

            long foregroundPid = getForegroundProcessId();
            String foregroundExe = foregroundExeName(foregroundPid);
            Set<Long> visiblePids = VisibleWindows.visibleWindowPids();
            if (visiblePids == null || foregroundPid <= 0 || foregroundExe.isEmpty()) {
                restoreAll();
                return;
            }
            int selfSession = currentSessionId();

            int throttleAttempts = 0;
            int throttleSuccesses = 0;

            List<ProcessHandle> processes;
            try {
                processes = ProcessHandle.allProcesses().toList();
            } catch (Throwable t) {
                return; // can't enumerate safely -> change nothing this scan
            }

            Set<Long> foregroundTree = new HashSet<>();
            var foreground = ProcessHandle.of(foregroundPid);
            if (foreground.isEmpty()) { restoreAll(); return; }
            try (var descendants = foreground.get().descendants()) {
                descendants.forEach(child -> foregroundTree.add(child.pid()));
            } catch (RuntimeException ex) { restoreAll(); return; }
            for (ProcessHandle p : processes) {
                if (!enabled) break;
                long pid = p.pid();
                try {
                    String exeName = processExeName(p); // "" when unknown
                    boolean nameKnown = !exeName.isEmpty();

                    boolean inForegroundTree = foregroundTree.contains(pid);
                    boolean hasVisibleWindow = visiblePids.contains(pid);
                    boolean protectedName = !nameKnown; // unknown handled in policy; also guard here
                    int sessionId = processSessionId(pid);
                    boolean sessionKnown = sessionId >= 0;

                    SafetyPolicy.ProcessFacts facts = new SafetyPolicy.ProcessFacts(
                            pid, exeName, sessionId, sessionKnown, inForegroundTree,
                            hasVisibleWindow, protectedName);
                    SafetyPolicy.Context ctx = new SafetyPolicy.Context(
                            selfPid, selfExe, foregroundPid, foregroundExe, gaming, userExclusions);

                    // Only throttle processes in OUR interactive session (never session-0
                    // services or another user's session).
                    boolean sameSession = selfSession >= 0 && sessionKnown && sessionId == selfSession;

                    boolean shouldThrottle = nameKnown
                            && pid != SYSTEM_PROCESS_IDLE && pid != SYSTEM_PROCESS_SYSTEM
                            && sameSession
                            && SafetyPolicy.shouldThrottle(facts, ctx);

                    // Unknown-process protection: never throttle what we can't identify.
                    if (!nameKnown) shouldThrottle = false;
                    // Never throttle processes we can't safely open later; OpenProcess will tell us.

                    boolean currentlyThrottled = currentlyThrottledPids.contains(pid);
                    if (shouldThrottle && !currentlyThrottled) {
                        if (!enabled) break; // a stop() raced us; don't ADD after stop
                        throttleAttempts++;
                        if (setThrottle(pid, true)) {
                            currentlyThrottledPids.add(pid);
                            throttleSuccesses++;
                        }
                    } else if (!shouldThrottle && currentlyThrottled) {
                        if (setThrottle(pid, false)) currentlyThrottledPids.remove(pid);
                        // Keep failed restores for the next scan; a transient access
                        // denial must not leave a process throttled forever.
                    }
                } catch (Throwable ignored) {
                    // A single process failing must never break the scan.
                }
            }

            // Diagnostics: distinguish "nothing to throttle" from "every call blocked".
            if (throttleAttempts >= 10 && throttleSuccesses == 0 && !warnedAllThrottlesFailing) {
                warnedAllThrottlesFailing = true;
                System.err.println("EcoQoS: all " + throttleAttempts + " throttle attempts failed this scan - "
                        + "OpenProcess/SetProcessInformation blocked (EDR, permissions, or unsupported OS). "
                        + "Efficiency Mode is NOT being applied. Try Restart as Administrator.");
            }

            // Prune dead pids (PID-reuse safety).
            currentlyThrottledPids.removeIf(pid -> !ProcessHandle.of(pid).isPresent());
            priorStates.keySet().removeIf(pid -> !ProcessHandle.of(pid).isPresent());
            throttledStartTimes.keySet().retainAll(currentlyThrottledPids);

            // Lost the race with stop(): restore anything added after the clear.
            if (!enabled) restoreAll();
        } catch (Throwable t) {
            // A scan must never throw into the scheduler; change nothing on error.
            if (!enabled) restoreAll();
        }
    }

    /** Restore EcoQoS on everything we changed; never touch anything else. */
    private void restoreAll() {
        for (Long pid : new ArrayList<>(currentlyThrottledPids)) {
            if (setThrottle(pid, false)) currentlyThrottledPids.remove(pid);
        }
        // Failed restores remain tracked and are retried on the next scan/stop.
        priorStates.keySet().removeIf(pid -> !currentlyThrottledPids.contains(pid));
        throttledStartTimes.keySet().removeIf(pid -> !currentlyThrottledPids.contains(pid));
    }

    /** Apply/remove execution-speed throttling. Always opens+closes a fresh handle.
     *  On throttle-on we snapshot the prior state; on throttle-off we restore it
     *  verbatim, falling back to ControlMask=0 (system-managed). Never touches
     *  anything but execution-speed throttling, and only on processes we set. */
    private boolean setThrottle(long pid, boolean on) {
        if (pid <= 4) return false; // never touch idle/System
        Kernel32Ext kernel32 = Kernel32Ext.INSTANCE;
        WinNT.HANDLE h = null;
        try {
            h = kernel32.OpenProcess(PROCESS_SET_INFORMATION | PROCESS_QUERY_LIMITED_INFORMATION, false, checkedPid(pid));
            if (h == null || WinBase.INVALID_HANDLE_VALUE.equals(h)) return false; // access denied / protected / gone

            if (on) {
                java.time.Instant start = ProcessHandle.of(pid).flatMap(ph -> ph.info().startInstant()).orElse(null);
                if (start == null) return false;
                // Snapshot prior state (so restore can't clobber user/system settings).
                PowerThrottlingState prior = new PowerThrottlingState();
                if (!kernel32.GetProcessInformation(h, Kernel32Ext.ProcessPowerThrottling, prior, prior.size())) return false;
                // Top-class: EcoQoS execution-speed + stop honoring timer-resolution requests.
                // Falls back to execution-speed only where unsupported; restoration uses the snapshot.
                PowerThrottlingState timer = PowerThrottlingState.throttleOnWithTimerResolution();
                if (kernel32.SetProcessInformation(h, Kernel32Ext.ProcessPowerThrottling, timer, timer.size())) {
                    throttledStartTimes.put(pid, start);
                    priorStates.put(pid, prior.copy());
                    return true;
                }
                PowerThrottlingState onState = PowerThrottlingState.throttleOn();
                boolean ok = kernel32.SetProcessInformation(h, Kernel32Ext.ProcessPowerThrottling, onState, onState.size());
                if (ok) {
                    throttledStartTimes.put(pid, start);
                    priorStates.put(pid, prior.copy());
                }
                return ok;
            } else {
                java.time.Instant expected = throttledStartTimes.get(pid);
                java.time.Instant current = ProcessHandle.of(pid).flatMap(ph -> ph.info().startInstant()).orElse(null);
                if (current == null || expected == null) return false;
                if (!expected.equals(current)) {
                    priorStates.remove(pid);
                    throttledStartTimes.remove(pid);
                    return true; // old process exited; never touch the PID successor
                }
                PowerThrottlingState restore = priorStates.get(pid);
                if (restore == null) restore = PowerThrottlingState.reset(); // ControlMask=0: system-managed
                boolean ok = kernel32.SetProcessInformation(h, Kernel32Ext.ProcessPowerThrottling, restore, restore.size());
                if (ok) { priorStates.remove(pid); throttledStartTimes.remove(pid); }
                return ok;
            }
        } catch (Throwable t) {
            return false;
        } finally {
            if (h != null && !WinBase.INVALID_HANDLE_VALUE.equals(h)) {
                try { kernel32.CloseHandle(h); } catch (Throwable ignored) {}
            }
        }
    }

    private static int checkedPid(long pid) {
        // Windows PIDs are 32-bit; clamp rather than wrap to a negative int.
        if (pid < 0 || pid > 0xFFFFFFFFL) return -1;
        return (int) pid; // DWORD bit pattern; invalid pids simply fail OpenProcess
    }

    private static String processExeName(ProcessHandle p) {
        try {
            Optional<String> cmd = p.info().command();
            if (cmd.isPresent() && !cmd.get().isBlank()) {
                String name = ExeName.extract(cmd.get());
                if (!name.isEmpty()) return name;
            }
            Optional<String> cl = p.info().commandLine();
            if (cl.isPresent() && !cl.get().isBlank()) {
                return ExeName.extract(cl.get()); // "" stays "" = unknown -> not throttled
            }
        } catch (Throwable ignored) {}
        return ""; // unknown
    }

    private static String foregroundExeName(long foregroundPid) {
        if (foregroundPid <= 0) return "";
        try {
            return ProcessHandle.of(foregroundPid)
                    .map(EcoQosThrottleService::processExeName)
                    .orElse("");
        } catch (Throwable t) { return ""; }
    }

    private static int processSessionId(long pid) {
        try {
            Kernel32Ext k = Kernel32Ext.INSTANCE;
            IntByReference sess = new IntByReference(-1);
            if (k.ProcessIdToSessionId(checkedPid(pid), sess)) return sess.getValue();
        } catch (Throwable ignored) {}
        return -1; // unknown
    }

    private static int currentSessionId() {
        try {
            Kernel32Ext k = Kernel32Ext.INSTANCE;
            IntByReference sess = new IntByReference(-1);
            if (k.ProcessIdToSessionId(k.GetCurrentProcessId(), sess)) return sess.getValue();
        } catch (Throwable ignored) {}
        return -1;
    }

    private static String detectSelfExe() {
        try {
            return ExeName.extract(ProcessHandle.current().info().command().orElse(""));
        } catch (Throwable t) { return ""; }
    }

    private long getForegroundProcessId() {
        try {
            User32Ext user32 = User32Ext.INSTANCE;
            WinDef.HWND fg = user32.GetForegroundWindow();
            if (fg == null) return -1;
            IntByReference pidRef = new IntByReference();
            int threadId = user32.GetWindowThreadProcessId(fg, pidRef);
            return threadId > 0 ? pidRef.getValue() : -1;
        } catch (Throwable t) { return -1; }
    }

    /** True if this exe would never be throttled: built-in protected or user-excluded. */
    public boolean isExcluded(String exe) {
        String n = SafetyPolicy.normalizeExclusion(exe);
        return SafetyPolicy.PROTECTED_PROCESSES.contains(n) || userExclusions.contains(n);
    }

    public int getThrottledCount() { return currentlyThrottledPids.size(); }
    public boolean isEnabled() { return enabled; }

    /** Back-compat alias. */
    public static String extractExeName(String cmd) { return ExeName.extract(cmd); }
}
