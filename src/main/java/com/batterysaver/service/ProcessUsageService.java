package com.batterysaver.service;

import com.batterysaver.util.ExeName;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * Process usage estimated via ProcessHandle CPU duration deltas.
 *
 * - samples every 15s, keeps a 4-sample ring (60s window), averages,
 * - excludes the app's OWN process (PID + exe name): this tool never reports
 *   itself as a "drain", so its overhead is honest and it can't be told to
 *   "close itself",
 * - excludes idle/System kernel processes,
 * - can be paused entirely when nothing is displaying the data (tray-only):
 *   zero scanning cost while the window is hidden,
 * - CPU% is a normalized share of total capacity (multi-core safe).
 */
public class ProcessUsageService {
    private static final ProcessCpuSampler sampler = new ProcessCpuSampler();

    /** Our own PID (exact self exclusion; never name-based - see isSelfOrKernel). */
    private static final long SELF_PID = ProcessHandle.current().pid();

    public static Map<String, Double> getTopCpuProcesses(int max) {
        return sampler.getTopAveraged(max);
    }

    public static void startSampling() { sampler.start(); }
    public static void stopSampling() { sampler.stop(); }

    /** Pause scanning and DISCARD current samples (used when the window is hidden,
     *  so a long hidden gap cannot produce a misleading averaged CPU reading). */
    public static void setSamplingPaused(boolean paused) { sampler.setPaused(paused); }
    public static boolean isSampling() { return sampler.isRunning(); }

    public static String getDisclaimer() {
        return "Estimated impact - Windows does not expose per-app battery draw.";
    }

    /** True for our own process or kernel idle/system entries - never shown. */
    private static boolean isSelfOrKernel(long pid, String name) {
        if (pid == SELF_PID) return true;
        if (pid == 0 || pid == 4) return true;
        String raw = name == null ? "" : name.toLowerCase(Locale.ROOT).trim();
        if (raw.equals("system idle process") || raw.equals("system") || raw.equals("idle")
                || raw.equals("memory compression") || raw.equals("registry")) return true;
        // NOTE: no name-based self exclusion. In dev/JAR runs SELF_EXE is
        // java.exe, which would hide every unrelated Java process. PID is exact.
        String n = ExeName.extract(raw);
        return !n.isEmpty() && (n.equals("system") || n.equals("idle"));
    }

    static class ProcessCpuSampler {
        private static final int INTERVAL_SECONDS = 15;
        private static final int WINDOW = 4;
        private volatile ScheduledExecutorService scheduler = newScheduler();
        private static ScheduledExecutorService newScheduler() {
            return Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cpu-sampler");
            t.setDaemon(true);
            return t;
            });
        }
        private final Map<Long, Deque<Double>> ring = new ConcurrentHashMap<>();
        private final Map<Long, Duration> prevCpu = new ConcurrentHashMap<>();
        private final Map<Long, String> names = new ConcurrentHashMap<>();
        private volatile boolean running = false;
        private volatile boolean paused = false;
        private long previousSampleNanos;
        private List<Map.Entry<String, Double>> cachedRanking;
        private long cachedRankingAtMs;

        synchronized void start() {
            if (running) return;
            if (scheduler.isShutdown() || scheduler.isTerminated()) scheduler = newScheduler();
            running = true;
            scheduler.scheduleWithFixedDelay(this::snapshot, 0, INTERVAL_SECONDS, TimeUnit.SECONDS);
        }

        synchronized void stop() {
            running = false;
            scheduler.shutdownNow();
            clearSamples();
        }

        boolean isRunning() { return running; }

        synchronized void setPaused(boolean p) {
            if (p && !paused) clearSamples();
            paused = p;
        }

        private void clearSamples() {
            previousSampleNanos = 0;
            ring.clear();
            prevCpu.clear();
            names.clear();
            // The memoized ranking would otherwise keep serving pre-pause samples for up to 10 s.
            cachedRanking = null;
            cachedRankingAtMs = 0;
        }

        private synchronized void snapshot() {
            if (!running || paused) return;
            try {
                int cpus = Math.max(1, Runtime.getRuntime().availableProcessors());
                long now = System.nanoTime();
                long intervalMs = TimeUnit.NANOSECONDS.toMillis(now - previousSampleNanos);
                previousSampleNanos = now;
                Set<Long> alive = ConcurrentHashMap.newKeySet();
                for (ProcessHandle ph : ProcessHandle.allProcesses().toList()) {
                    long pid = ph.pid();
                    alive.add(pid);
                    var info = ph.info();
                    Optional<Duration> cpuOpt = info.totalCpuDuration();
                    if (cpuOpt.isEmpty()) continue;
                    Duration cur = cpuOpt.get();
                    Duration prev = prevCpu.put(pid, cur);
                    // Cache the display name per PID (command() is the expensive call);
                    // PID-reuse can only mislabel the display, never the CPU math.
                    String name = names.get(pid);
                    if (name == null) {
                        name = info.command().orElse("pid:" + pid);
                        int slash = Math.max(name.lastIndexOf('\\'), name.lastIndexOf('/'));
                        if (slash >= 0) name = name.substring(slash + 1);
                        names.put(pid, name);
                    }
                    if (prev == null || intervalMs <= 0) continue;
                    long deltaMs = cur.toMillis() - prev.toMillis();
                    if (deltaMs < 0) deltaMs = 0;
                    double pct = (deltaMs * 100.0) / intervalMs / cpus;
                    if (pct > 100.0) pct = 100.0;
                    if (pct < 0) pct = 0;
                    Deque<Double> dq = ring.computeIfAbsent(pid, k -> new ArrayDeque<>(WINDOW));
                    synchronized (dq) {
                        dq.addLast(pct);
                        while (dq.size() > WINDOW) dq.removeFirst();
                    }
                }
                ring.keySet().retainAll(alive);
                prevCpu.keySet().retainAll(alive);
                names.keySet().retainAll(alive);
            } catch (Throwable e) {
                // Throwable: an Error must not permanently cancel the fixed-delay sampler.
                System.err.println("ProcessCpuSampler snapshot failed: " + e.getMessage());
            }
        }

        Map<String, Double> getTopAveraged(int max) {
            // Memoize the full ranking for 10s: the VM poll and the Status-tab
            // drainer both read it, and source samples only arrive every 15s.
            long now = System.currentTimeMillis();
            List<Map.Entry<String, Double>> ranked;
            synchronized (this) {
                if (cachedRanking != null && now - cachedRankingAtMs < 10_000) {
                    ranked = cachedRanking;
                } else {
                    ranked = computeRanking();
                    cachedRanking = ranked;
                    cachedRankingAtMs = now;
                }
            }
            return ranked.stream()
                    .limit(max)
                    .collect(LinkedHashMap::new, (m, e) -> m.put(e.getKey(), Math.round(e.getValue() * 10.0) / 10.0), LinkedHashMap::putAll);
        }

        private List<Map.Entry<String, Double>> computeRanking() {
            Map<Long, Double> averaged = new HashMap<>();
            for (Map.Entry<Long, Deque<Double>> e : ring.entrySet()) {
                Deque<Double> dq = e.getValue();
                if (dq.isEmpty()) continue;
                double avg;
                synchronized (dq) { avg = dq.stream().mapToDouble(Double::doubleValue).average().orElse(0); }
                averaged.put(e.getKey(), avg);
            }
            Map<String, Double> byName = new HashMap<>();
            for (Map.Entry<Long, Double> e : averaged.entrySet()) {
                long pid = e.getKey();
                String n = names.getOrDefault(pid, "pid:" + pid);
                if (isSelfOrKernel(pid, n)) continue; // never show ourselves / kernel idle
                byName.merge(n, e.getValue(), Double::sum);
            }
            return byName.entrySet().stream()
                    .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                    .toList();
        }
    }
}
