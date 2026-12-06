package com.batterysaver.service;

import com.batterysaver.interop.Kernel32Ext;
import com.batterysaver.interop.PowrProfExt;
import com.batterysaver.util.SystemCommands;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.PointerByReference;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.concurrent.TimeUnit;
import java.util.regex.*;

public class PowerPlanService {
    public static final String BALANCED = "381b4222-f694-41f0-9685-ff5bb260df2e";
    public static final String POWER_SAVER_DEFAULT = "a1841308-3541-4fab-bc81-f71556f20b4a";
    public static final String HIGH_PERFORMANCE = "8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c";
    private static final int TIMEOUT_SECONDS = 4;
    // powercfg /list output is only used to detect custom OEM saver schemes.
    // The list changes only when a scheme is added/removed, so cache it for an
    // hour instead of spawning powercfg 288x/day from the 5s poller.
    private static final long LIST_CACHE_MS = 60 * 60 * 1000L;
    private volatile String listCache;
    private volatile long lastSetActiveErrMs = 0;
    private volatile long listCacheAt = 0;
    private volatile java.util.Set<String> saverGuids = java.util.Set.of();
    private volatile long lastListRefreshAttemptMs = 0;
    private volatile String lastGoodPlanGuid;
    private volatile long lastNativeFallbackMs = 0;
    private static final long NATIVE_FALLBACK_CACHE_MS = 30_000;
    private static final long LIST_REFRESH_THROTTLE_MS = 60_000;

    /** Standard GUID format; rejects anything else before handing it to powercfg. */
    private static final Pattern GUID_RE = Pattern.compile("(?i)[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    /** "eco" as a word - plain substring matching made "Recommended" a saver plan. */
    private static final Pattern ECO_WORD = Pattern.compile("\\beco\\b");

    static boolean isSaverName(String lowerLine) {
        return lowerLine.contains("saver") || ECO_WORD.matcher(lowerLine).find();
    }

    public void setActivePlan(String guid) throws Exception {
        if (guid == null || guid.isBlank()) return;
        if (!GUID_RE.matcher(guid.trim()).matches()) { // no injection / no bogus scheme
            System.err.println("setActivePlan rejected non-GUID: " + guid);
            return;
        }
        int exit = run("powercfg", "/setactive", guid.trim());
        if (exit != 0) {
            long now=System.currentTimeMillis();
            if (now - lastSetActiveErrMs > 60_000) { System.err.println("powercfg /setactive " + guid + " exit code " + exit); lastSetActiveErrMs=now; }
        }
    }

    /** @return true when the activation actually took effect (verified via PowerGetActiveScheme). */
    public boolean activatePlanVerified(String guid) {
        if (guid == null || guid.isBlank()) return false;
        if (!GUID_RE.matcher(guid.trim()).matches()) return false; // no injection / no bogus scheme
        try {
            int exit = run("powercfg", "/setactive", guid.trim());
            if (exit != 0) {
                System.err.println("powercfg /setactive " + guid + " exit code " + exit);
            }
            // Fresh read: the 30 s fallback cache could return the PRE-change GUID
            // and report a successful activation as failed (losing ownership).
            String now = readActivePlanGuidNative();
            if (now == null) now = getActivePlanGuidViaPowercfg();
            return guid.equalsIgnoreCase(now);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Active plan GUID. Primary path is PowerGetActiveScheme via JNA (no process
     * spawn); powercfg /getactivescheme is only a fallback.
     */
    /** Native read only (no cache, no powercfg); null when the JNA call is unavailable. */
    private String readActivePlanGuidNative() {
        try {
            PointerByReference ref = new PointerByReference();
            int rc = PowrProfExt.INSTANCE.PowerGetActiveScheme(null, ref);
            if (rc == 0 && ref.getValue() != null) {
                Pointer p = ref.getValue();
                try {
                    long d1 = Integer.toUnsignedLong(p.getInt(0));
                    int d2 = p.getShort(4) & 0xFFFF;
                    int d3 = p.getShort(6) & 0xFFFF;
                    byte[] d4 = p.getByteArray(8, 8);
                    String guid = String.format("%08x-%04x-%04x-%02x%02x-%02x%02x%02x%02x%02x%02x",
                            d1, d2, d3, d4[0], d4[1], d4[2], d4[3], d4[4], d4[5], d4[6], d4[7]);
                    lastGoodPlanGuid = guid;
                    return guid;
                } finally {
                    try { Kernel32Ext.INSTANCE.LocalFree(p); } catch (Exception ignored) {}
                }
            }
        } catch (Throwable ignored) {
            // JNA unavailable or API blocked - caller falls back to powercfg
        }
        return null;
    }

    public String getActivePlanGuid() {
        String nativeGuid = readActivePlanGuidNative();
        if (nativeGuid != null) return nativeGuid;
        long now = System.currentTimeMillis();
        String lastGood = lastGoodPlanGuid;
        // Bound the degraded path: a broken JNA binding must not spawn powercfg
        // every 5s poll forever (17k spawns/day). Reuse the last known GUID for 30s.
        if (lastGood != null && now - lastNativeFallbackMs < NATIVE_FALLBACK_CACHE_MS) return lastGood;
        String viaPowercfg = getActivePlanGuidViaPowercfg();
        lastNativeFallbackMs = now;
        if (viaPowercfg != null) lastGoodPlanGuid = viaPowercfg;
        return viaPowercfg;
    }

    private String getActivePlanGuidViaPowercfg() {
        String out = runCapture("powercfg", "/getactivescheme");
        if (out == null) return null;
        Matcher m = GUID_RE.matcher(out);
        return m.find() ? m.group() : null;
    }

    /**
     * True if the GUID refers to a power-saver scheme. GUID match is the primary
     * (locale-independent) mechanism; the localized-name fallback only detects
     * custom schemes on English systems and is cached to avoid process spawns.
     */
    public boolean isPowerSaverGuid(String guid) {
        if (guid == null) return false;
        if (POWER_SAVER_DEFAULT.equalsIgnoreCase(guid)) return true;
        String needle = guid.toLowerCase(java.util.Locale.ROOT);
        if (saverGuids.contains(needle)) return true;
        try {
            String list = getListOutputCached();
            if (saverGuids.contains(needle)) return true;
            // Active GUID absent from the cached list: a scheme was created or
            // activated after the cache filled. Refresh once (throttled), not hourly-stale.
            if (list != null && !list.toLowerCase(java.util.Locale.ROOT).contains(needle)) {
                refreshListOnceThrottled();
            }
        } catch (Exception ignored) {}
        return saverGuids.contains(needle);
    }

    private static java.util.Set<String> parseSaverGuids(String list) {
        java.util.Set<String> out = new java.util.HashSet<>();
        if (list == null) return out;
        for (String line : list.split("\n")) {
            String lower = line.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains(POWER_SAVER_DEFAULT) || isSaverName(lower)) {
                Matcher m = GUID_RE.matcher(line);
                if (m.find()) out.add(m.group().toLowerCase(java.util.Locale.ROOT));
            }
        }
        return java.util.Set.copyOf(out);
    }

    private synchronized void refreshListOnceThrottled() {
        long now = System.currentTimeMillis();
        if (now - lastListRefreshAttemptMs < LIST_REFRESH_THROTTLE_MS) return;
        lastListRefreshAttemptMs = now;
        String out = runCapture("powercfg", "/list");
        if (out != null) {
            listCache = out;
            listCacheAt = now;
            saverGuids = parseSaverGuids(out);
        }
    }

    private synchronized String getListOutputCached() {
        String cache = listCache;
        if (cache != null && (System.currentTimeMillis() - listCacheAt) < LIST_CACHE_MS) {
            return cache;
        }
        String out = runCapture("powercfg", "/list");
        // Never cache a failed capture: one transient failure used to disable
        // custom-saver detection for the whole TTL.
        if (out != null) {
            listCache = out;
            listCacheAt = System.currentTimeMillis();
            saverGuids = parseSaverGuids(out);
        }
        return out != null ? out : cache;
    }

    public String ensureAndActivatePowerSaver() throws Exception {
        // 1. A saver-named scheme already registered? activate and VERIFY.
        //    (Don't trust the exit code alone - verify the active GUID changed.)
        String existingSaverGuid = findPowerSaverGuidInList();
        if (existingSaverGuid != null && activatePlanVerified(existingSaverGuid)) {
            return existingSaverGuid;
        }

        // 2. Try the built-in Power Saver GUID (hidden-but-valid on Modern Standby)
        return !POWER_SAVER_DEFAULT.equalsIgnoreCase(existingSaverGuid)
                && activatePlanVerified(POWER_SAVER_DEFAULT) ? POWER_SAVER_DEFAULT : null;
    }

    public String findPowerSaverGuidInList() {
        try {
            String list = getListOutputCached();
            if (list == null) return null;
            for (String line : list.split("\n")) {
                String lower = line.toLowerCase(java.util.Locale.ROOT);
                // Locale-independent: a line naming the built-in saver GUID counts regardless of localized name.
                boolean guidMatch = lower.contains(POWER_SAVER_DEFAULT);
                if (guidMatch || isSaverName(lower)) {
                    Matcher m = GUID_RE.matcher(line);
                    if (m.find()) return m.group();
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private int run(String... cmd) {
        Process p = null;
        try {
            ProcessBuilder pb = SystemCommands.builder(cmd);
            pb.redirectErrorStream(true);
            p = pb.start();
            drainTo(p, null);
            boolean finished = p.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                p.waitFor(1, TimeUnit.SECONDS);
                return -1;
            }
            return p.exitValue();
        } catch (Exception e) {
            return -1;
        }
    }

    private String runCapture(String... cmd) {
        Process p = null;
        try {
            ProcessBuilder pb = SystemCommands.builder(cmd);
            pb.redirectErrorStream(true);
            p = pb.start();
            StringBuilder sb = new StringBuilder();
            Thread reader = drainTo(p, sb);
            boolean finished = p.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                p.waitFor(1, TimeUnit.SECONDS);
                return null;
            }
            reader.join(500);
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** Drain output on a daemon thread so the waitFor timeout can actually fire
     *  even if the child process streams without exiting.
     *  NOTE: setDaemon MUST be called BEFORE start() - calling it after throws
     *  IllegalThreadStateException, which used to make run() return -1 even when
     *  the command had actually succeeded. */
    private Thread drainTo(Process p, StringBuilder sb) {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (sb != null) sb.append(line).append("\n");
                }
            } catch (Exception ignored) {}
        }, "powercfg-io");
        t.setDaemon(true);
        t.start();
        return t;
    }
}
