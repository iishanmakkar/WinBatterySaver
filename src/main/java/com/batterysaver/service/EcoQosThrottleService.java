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
 * The effect varies by hardware and Windows version (EcoQoS is an advisory
 * scheduling hint; Windows decides how to honor it). Nothing here can damage Windows.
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
    private final Map<Long, PowerThrottlingState> appliedStates = new ConcurrentHashMap<>();
    private final Map<Long, java.time.Instant> throttledStartTimes = new ConcurrentHashMap<>();
    // Per-scan cost was dominated by re-reading command()/sessionId for ~300
    // processes every 5s. Cache them keyed by PID + process start instant so a
    // reused PID can never inherit the previous process's identity.
    private static final long PROC_CACHE_TTL_MS = 60_000;
    private record CachedProc(String exe, int session, long at, java.time.Instant start) {}
    private final Map<Long, CachedProc> procCache = new ConcurrentHashMap<>();
    private long treePid = -1;
    private java.time.Instant treeStart;
    private Set<Long> treePids = Set.of();
    private long treeAt;
    private List<ProcessHandle> lastProcesses = List.of();
    private long lastProcessesAt;
    private ScheduledExecutorService scheduler;
    private volatile boolean enabled = false;
    /** One-time diagnostic: every throttle attempt failed (EDR/permissions/OS). */
    private volatile boolean warnedAllThrottlesFailing = false;
    /** One-time diagnostic: foreground process/window state unreadable. */
    private volatile boolean foregroundUnknownWarned = false;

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
        scheduler.scheduleWithFixedDelay(this::scanAndApply, 0, SCAN_SECONDS, TimeUnit.SECONDS);
    }

    public synchronized void stop() {
        enabled = false;
        if (scheduler != null) { scheduler.shutdownNow(); scheduler = null; }
        // Restore with bounded retries: after stop() there is no scan left to
        // retry, and the throttling setting outlives our process.
        for (int attempt = 0; attempt < 3 && !currentlyThrottledPids.isEmpty(); attempt++) {
            if (attempt > 0) {
                try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            restoreAll(); // restore everything we changed; never touch others
        }
        if (!currentlyThrottledPids.isEmpty()) {
            System.err.println("EcoQoS: could not restore " + currentlyThrottledPids.size()
                    + " process(es) after 3 attempts: " + currentlyThrottledPids);
        }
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
            CachedProc foregroundInfo = foregroundPid > 0
                    ? cachedProc(foregroundPid)
                    : new CachedProc("", -1, 0, null);
            String foregroundExe = foregroundInfo.exe();
            // Unknown foreground PID or unreadable foreground exe (lock screen,
            // elevated app, LogonUI): cannot prove a candidate is not the
            // foreground app/sibling, so add nothing new this scan but hold
            // existing throttles unless independently exempt.
            boolean foregroundUnknown = foregroundPid <= 0 || foregroundExe.isBlank();
            if (foregroundUnknown && !foregroundUnknownWarned) {
                foregroundUnknownWarned = true;
                System.err.println("EcoQoS: foreground process unreadable (lock screen, elevated app?) - holding existing throttles, skipping new ones this scan.");
            } else if (!foregroundUnknown) {
                foregroundUnknownWarned = false; // recovered - allow the warning again later
            }
            Set<Long> visiblePids = VisibleWindows.visibleWindowPids();
            if (visiblePids == null) {
                restoreAll();
                return;
            }
            int selfSession = currentSessionId();

            int throttleAttempts = 0;
            int throttleSuccesses = 0;

            List<ProcessHandle> processes = processSnapshot();
            if (processes == null) return; // can't enumerate safely -> change nothing

            Set<Long> foregroundTree = foregroundPid <= 0
                    ? Set.of()
                    : foregroundTreeFor(foregroundPid, foregroundInfo.start());
            if (foregroundTree == null) { restoreAll(); return; }

            // Hoisted: identical for every process in the scan (was allocated 321x)
            SafetyPolicy.Context ctx = new SafetyPolicy.Context(
                    selfPid, selfExe, foregroundPid, foregroundExe, gaming, userExclusions, selfSession);
            Set<Long> seenPids = new HashSet<>();

            for (ProcessHandle p : processes) {
                if (!enabled) break;
                long pid = p.pid();
                seenPids.add(pid);
                try {
                    CachedProc cp = cachedProc(pid);
                    String exeName = cp.exe(); // "" when unknown
                    boolean nameKnown = !exeName.isEmpty();

                    boolean inForegroundTree = foregroundTree.contains(pid);
                    boolean hasVisibleWindow = visiblePids.contains(pid);
                    boolean protectedName = !nameKnown; // unknown handled in policy; also guard here
                    int sessionId = cp.session();
                    boolean sessionKnown = sessionId >= 0;

                    SafetyPolicy.ProcessFacts facts = new SafetyPolicy.ProcessFacts(
                            pid, exeName, sessionId, sessionKnown, inForegroundTree,
                            hasVisibleWindow, protectedName);

                    // Only throttle processes in OUR interactive session (never session-0
                    // services or another user's session).
                    boolean sameSession = selfSession >= 0 && sessionKnown && sessionId == selfSession;

                    boolean shouldThrottle = nameKnown
                            && pid != SYSTEM_PROCESS_IDLE && pid != SYSTEM_PROCESS_SYSTEM
                            && sameSession
                            && SafetyPolicy.shouldThrottle(facts, ctx);

                    // Unknown-process protection: never throttle what we can't identify.
                    if (!nameKnown) shouldThrottle = false;

                    boolean currentlyThrottled = currentlyThrottledPids.contains(pid);
                    if (shouldThrottle && !currentlyThrottled && !foregroundUnknown) {
                        if (!enabled) break; // a stop() raced us; don't ADD after stop
                        throttleAttempts++;
                        if (setThrottle(pid, true, cp.start())) {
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
            // Re-arm the one-time warning after any success, so a later genuine
            // all-fail episode is not silent.
            if (throttleSuccesses > 0) warnedAllThrottlesFailing = false;
            if (throttleAttempts >= 10 && throttleSuccesses == 0 && !warnedAllThrottlesFailing) {
                warnedAllThrottlesFailing = true;
                System.err.println("EcoQoS: all " + throttleAttempts + " throttle attempts failed this scan - "
                        + "OpenProcess/SetProcessInformation blocked (EDR, permissions, or unsupported OS). "
                        + "Efficiency Mode is NOT being applied. Try Restart as Administrator.");
            }

            // Prune dead pids (PID-reuse safety).
            currentlyThrottledPids.removeIf(pid -> !ProcessHandle.of(pid).isPresent());
            priorStates.keySet().removeIf(pid -> !ProcessHandle.of(pid).isPresent());
            appliedStates.keySet().removeIf(pid -> !ProcessHandle.of(pid).isPresent());
            throttledStartTimes.keySet().retainAll(currentlyThrottledPids);
            procCache.keySet().retainAll(seenPids); // free: only PIDs seen this scan stay cached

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
        // Failed restores remain tracked: the next scan retries them, and stop()
        // does a final bounded retry loop.
        priorStates.keySet().removeIf(pid -> !currentlyThrottledPids.contains(pid));
        appliedStates.keySet().removeIf(pid -> !currentlyThrottledPids.contains(pid));
        throttledStartTimes.keySet().removeIf(pid -> !currentlyThrottledPids.contains(pid));
    }

    /** Apply/remove execution-speed throttling. Always opens+closes a fresh handle.
     *  On throttle-on we snapshot the prior state; on throttle-off we merge -
     *  reverting only bits still equal to what we applied, preserving any
     *  intervening user/system change to those bits. Never touches anything
     *  but execution-speed throttling, and only on processes we set. */
    private boolean setThrottle(long pid, boolean on) {
        return setThrottle(pid, on, throttledStartTimes.get(pid));
    }

    private boolean setThrottle(long pid, boolean on, java.time.Instant expectedStart) {
        if (pid <= 4) return false; // never touch idle/System
        Kernel32Ext kernel32 = Kernel32Ext.INSTANCE;
        WinNT.HANDLE h = null;
        try {
            h = kernel32.OpenProcess(PROCESS_SET_INFORMATION | PROCESS_QUERY_LIMITED_INFORMATION, false, checkedPid(pid));
            if (h == null || WinBase.INVALID_HANDLE_VALUE.equals(h)) return false; // access denied / protected / gone

            if (on) {
                java.time.Instant start = ProcessHandle.of(pid).flatMap(ph -> ph.info().startInstant()).orElse(null);
                if (start == null) return false;
                // Identity revalidation: never throttle a PID successor that
                // reused the PID after the policy decision was cached.
                if (expectedStart != null && !expectedStart.equals(start)) return false;
                // Snapshot prior state (so restore can't clobber user/system settings).
                PowerThrottlingState prior = new PowerThrottlingState();
                if (!kernel32.GetProcessInformation(h, Kernel32Ext.ProcessPowerThrottling, prior, prior.size())) return false;
                // Top-class: EcoQoS execution-speed + stop honoring timer-resolution requests.
                // Falls back to execution-speed only where unsupported; restoration uses the snapshot.
                PowerThrottlingState timer = PowerThrottlingState.throttleOnWithTimerResolution();
                if (kernel32.SetProcessInformation(h, Kernel32Ext.ProcessPowerThrottling, timer, timer.size())) {
                    throttledStartTimes.put(pid, start);
                    priorStates.put(pid, prior.copy());
                    appliedStates.put(pid, timer.copy());
                    return true;
                }
                PowerThrottlingState onState = PowerThrottlingState.throttleOn();
                boolean ok = kernel32.SetProcessInformation(h, Kernel32Ext.ProcessPowerThrottling, onState, onState.size());
                if (ok) {
                    throttledStartTimes.put(pid, start);
                    priorStates.put(pid, prior.copy());
                    appliedStates.put(pid, onState.copy());
                }
                return ok;
            } else {
                java.time.Instant expected = throttledStartTimes.get(pid);
                java.time.Instant current = ProcessHandle.of(pid).flatMap(ph -> ph.info().startInstant()).orElse(null);
                if (current == null || expected == null) return false;
                if (!expected.equals(current)) {
                    priorStates.remove(pid);
                    appliedStates.remove(pid);
                    throttledStartTimes.remove(pid);
                    return true; // old process exited; never touch the PID successor
                }
                PowerThrottlingState prior = priorStates.get(pid);
                if (prior == null) prior = PowerThrottlingState.reset(); // ControlMask=0: system-managed
                PowerThrottlingState applied = appliedStates.get(pid);
                PowerThrottlingState restore;
                if (applied == null) {
                    restore = prior.copy();
                } else {
                    // Re-read: revert only bits still equal to what we applied.
                    PowerThrottlingState now = new PowerThrottlingState();
                    if (!kernel32.GetProcessInformation(h, Kernel32Ext.ProcessPowerThrottling, now, now.size())) return false;
                    restore = mergeRestore(now, applied, prior);
                }
                boolean ok = kernel32.SetProcessInformation(h, Kernel32Ext.ProcessPowerThrottling, restore, restore.size());
                if (ok) { priorStates.remove(pid); appliedStates.remove(pid); throttledStartTimes.remove(pid); }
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

    /**
     * Merge a restore: for bits this service controlled, revert to the prior
     * value only where the current value still equals what we applied;
     * preserve intervening external changes to those bits and all other bits.
     * Package-private for testing.
     */
    static PowerThrottlingState mergeRestore(PowerThrottlingState current,
                                             PowerThrottlingState applied,
                                             PowerThrottlingState prior) {
        int revertControl = applied.ControlMask & ~(current.ControlMask ^ applied.ControlMask);
        int revertState = applied.StateMask & ~(current.StateMask ^ applied.StateMask);
        PowerThrottlingState out = new PowerThrottlingState();
        out.Version = current.Version;
        out.ControlMask = (current.ControlMask & ~revertControl) | (prior.ControlMask & revertControl);
        out.StateMask = (current.StateMask & ~revertState) | (prior.StateMask & revertState);
        return out;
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

    /** Cached exe name + session id + start instant; refreshed at most every PROC_CACHE_TTL_MS. */
    private CachedProc cachedProc(long pid) {
        if (pid <= 0) return new CachedProc("", -1, 0, null);
        long now = System.currentTimeMillis();
        CachedProc c = procCache.get(pid);
        if (c != null && now - c.at() < PROC_CACHE_TTL_MS) {
            // Validate the cached identity: a reused PID must not inherit the
            // previous process's exe/session for up to a minute.
            java.time.Instant live = null;
            try { live = ProcessHandle.of(pid).flatMap(ph -> ph.info().startInstant()).orElse(null); } catch (Throwable ignored) {}
            if (live == null || c.start() == null || c.start().equals(live)) return c;
        }
        String exe = "";
        java.time.Instant start = null;
        var ph = ProcessHandle.of(pid);
        if (ph.isPresent()) {
            exe = processExeName(ph.get());
            try { start = ph.get().info().startInstant().orElse(null); } catch (Throwable ignored) {}
        }
        CachedProc fresh = new CachedProc(exe, processSessionId(pid), now, start);
        procCache.put(pid, fresh);
        return fresh;
    }

    /** Process list refreshed every 10s; dead handles filtered out in between. */
    private List<ProcessHandle> processSnapshot() {
        long now = System.currentTimeMillis();
        try {
            if (lastProcesses.isEmpty() || now - lastProcessesAt >= 10_000) {
                lastProcesses = ProcessHandle.allProcesses().toList();
                lastProcessesAt = now;
            }
            return lastProcesses.stream().filter(ProcessHandle::isAlive).toList();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Foreground descendants cached per foreground PID + start instant for at
     * most one scan interval, so children spawned by the foreground app are
     * picked up on the next scan instead of being throttled for up to 30s.
     */
    private Set<Long> foregroundTreeFor(long pid, java.time.Instant foregroundStart) {
        long now = System.currentTimeMillis();
        if (foregroundStart != null && pid == treePid && foregroundStart.equals(treeStart)
                && now - treeAt < SCAN_SECONDS * 1000L) return treePids;
        var fg = ProcessHandle.of(pid);
        if (fg.isEmpty()) return null;
        Set<Long> tree = new HashSet<>();
        try (var descendants = fg.get().descendants()) {
            descendants.forEach(child -> tree.add(child.pid()));
        } catch (RuntimeException ex) {
            return null;
        }
        treePid = pid;
        treeStart = foregroundStart;
        treePids = tree;
        treeAt = now;
        return tree;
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
