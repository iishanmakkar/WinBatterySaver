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

    /** PIDs/names never surfaced (our own + kernel idle/system). */
    private static final long SELF_PID = ProcessHandle.current().pid();
    private static final String SELF_EXE = selfExe();

    public static Map<String, Double> getTopCpuProcesses(int max) {
        return sampler.getTopAveraged(max);
    }

    public static void startSampling() { sampler.start(); }
    public static void stopSampling() { sampler.stop(); }

    /** Pause scanning without discarding state (used when the window is hidden). */
    public static void setSamplingPaused(boolean paused) { sampler.setPaused(paused); }
    public static boolean isSampling() { return sampler.isRunning(); }

    public static String getDisclaimer() {
        return "Estimated impact - Windows does not expose per-app battery draw.";
    }

    private static String selfExe() {
        try { return ExeName.extract(ProcessHandle.current().info().command().orElse("")); }
        catch (Throwable t) { return ""; }
    }

    /** True for our own process or kernel idle/system entries - never shown. */
    private static boolean isSelfOrKernel(long pid, String name) {
        if (pid == SELF_PID) return true;
        if (pid == 0 || pid == 4) return true;
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        // strip path if present
        n = ExeName.extract(n);
        if (n.isEmpty()) n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (!SELF_EXE.isEmpty() && n.equals(SELF_EXE)) return true;
        return n.equals("system idle process") || n.equals("system") || n.equals("idle");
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
                    String name = info.command().orElse("pid:" + pid);
                    int slash = Math.max(name.lastIndexOf('\\'), name.lastIndexOf('/'));
                    if (slash >= 0) name = name.substring(slash + 1);
                    names.put(pid, name);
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
            } catch (Exception e) {
                System.err.println("ProcessCpuSampler snapshot failed: " + e.getMessage());
            }
        }

        Map<String, Double> getTopAveraged(int max) {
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
                    .limit(max)
                    .collect(LinkedHashMap::new, (m, e) -> m.put(e.getKey(), Math.round(e.getValue() * 10.0) / 10.0), LinkedHashMap::putAll);
        }
    }
}
