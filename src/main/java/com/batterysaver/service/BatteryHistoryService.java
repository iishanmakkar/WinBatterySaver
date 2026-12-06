package com.batterysaver.service;

import com.batterysaver.util.PortableMode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * Session battery log: appends (timestamp, percent, ACLineStatus) to rolling CSV
 * %APPDATA%\BatterySaver\history.csv, capped at 30 days.
 * Provides "battery drained X% in last hour" without admin rights.
 */
public class BatteryHistoryService {
    public record Entry(Instant timestamp, int percent, boolean onAC) {}

    private final Path historyFile;
    // Parsed-entry cache: callers (poller) ask several times per tick; re-parsing a
    // 30-day CSV (tens of thousands of Instant.parse calls) every 5s is wasteful.
    private List<Entry> cachedEntries = null;
    private long cacheAtMs = 0;
    private java.nio.file.attribute.FileTime cachedModified;
    private long cachedSize = -1;
    private static final long CACHE_TTL_MS = 15_000;
    // Precompiled: String.matches recompiles per row (39ms vs 3.7ms per 60k parse)
    private static final java.util.regex.Pattern AC_FLAG =
            java.util.regex.Pattern.compile("(?i:0|1|true|false)");
    private long lastTrimMs;

    public BatteryHistoryService() {
        if (PortableMode.isPortable()) {
            this.historyFile = PortableMode.getExeDir().resolve("history.csv");
        } else {
            String appData = System.getenv("APPDATA");
            if (appData == null || appData.isBlank()) appData = System.getProperty("java.io.tmpdir");
            this.historyFile = Path.of(appData, "BatterySaver", "history.csv");
        }
    }

    // For testing / portable
    public BatteryHistoryService(Path file) { this.historyFile = file; }

    public Path getHistoryFile() { return historyFile; }

    public synchronized void append(int percent, boolean onAC) {
        if (percent < 0 || percent > 100) return;
        try {
            Files.createDirectories(historyFile.getParent());
            boolean isNew = !Files.exists(historyFile);
            // Capture the pre-write fingerprint BEFORE appending. Extending a stale
            // cache and then stamping the new file size/mtime would hide external
            // rows forever (size/mtime would falsely match the incomplete cache).
            boolean cacheWasCurrent = false;
            if (!isNew && cachedEntries != null) {
                try {
                    var before = Files.readAttributes(historyFile, java.nio.file.attribute.BasicFileAttributes.class);
                    cacheWasCurrent = before.size() == cachedSize
                            && before.lastModifiedTime().equals(cachedModified);
                } catch (IOException ignored) {
                    cacheWasCurrent = false;
                }
            }
            Instant ts = Instant.now();
            String line = ts + "," + percent + "," + (onAC ? 1 : 0) + "\n";
            if (isNew) {
                Files.writeString(historyFile, "timestamp,percent,ac\n" + line, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            } else {
                Files.writeString(historyFile, line, StandardOpenOption.APPEND);
            }
            long now = System.currentTimeMillis();
            // Keep the parsed cache coherent only when it was current before our
            // own append; otherwise invalidate so the next read re-parses.
            if (!isNew && cacheWasCurrent && cachedEntries != null) {
                try {
                    var attributes = Files.readAttributes(historyFile, java.nio.file.attribute.BasicFileAttributes.class);
                    List<Entry> updated = new ArrayList<>(cachedEntries);
                    updated.add(new Entry(ts, percent, onAC));
                    cachedEntries = List.copyOf(updated);
                    cacheAtMs = now;
                    cachedModified = attributes.lastModifiedTime();
                    cachedSize = attributes.size();
                } catch (IOException e) {
                    cachedEntries = null; // fall back to a full parse
                }
            } else {
                cachedEntries = null;
            }
            if (now - lastTrimMs >= java.util.concurrent.TimeUnit.DAYS.toMillis(1)) {
                lastTrimMs = now;
                if (!isNew) trimTo30Days();
            }
        } catch (IOException e) {
            System.err.println("BatteryHistory append failed: " + e.getMessage());
        }
    }

    public synchronized void trimTo30Days() {
        try {
            if (!Files.exists(historyFile)) return;
            List<String> lines = Files.readAllLines(historyFile);
            if (lines.isEmpty()) return;
            String header = lines.get(0);
            boolean headerOk = header.startsWith("timestamp");
            Instant cutoff = Instant.now().minus(30, ChronoUnit.DAYS);
            List<String> kept = new ArrayList<>();
            kept.add(headerOk ? header : "timestamp,percent,ac");
            int startIdx = headerOk ? 1 : 0;
            int dataLines = 0;
            int keptData = 0;
            for (int i = startIdx; i < lines.size(); i++) {
                dataLines++;
                String l = lines.get(i).trim();
                if (l.isEmpty()) continue;
                try {
                    String ts = l.split(",")[0];
                    Instant t = Instant.parse(ts);
                    if (t.isAfter(cutoff)) { kept.add(l); keptData++; }
                } catch (Exception ignored) {
                    // Malformed timestamps cannot contribute to the retention window.
                }
            }
            if (headerOk && keptData == dataLines) {
                lastTrimMs = System.currentTimeMillis(); // nothing to drop: skip the rewrite
                return;
            }
            Path tmp = historyFile.resolveSibling(historyFile.getFileName() + ".tmp");
            Files.write(tmp, kept, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try {
                Files.move(tmp, historyFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, historyFile, StandardCopyOption.REPLACE_EXISTING);
            }
            // Mark the trim done only after the rewrite succeeded: a failed move
            // must not suppress trims for 24 h.
            lastTrimMs = System.currentTimeMillis();
            cachedEntries = null; // file rewritten
        } catch (IOException e) {
            System.err.println("BatteryHistory trim failed: " + e.getMessage());
        }
    }

    public synchronized List<Entry> readAll() {
        if (cachedEntries != null && (System.currentTimeMillis() - cacheAtMs) < CACHE_TTL_MS) {
            return cachedEntries;
        }
        List<Entry> out = new ArrayList<>();
        boolean readFailed = false;
        try {
            if (Files.exists(historyFile)) {
                var attributes = Files.readAttributes(historyFile, java.nio.file.attribute.BasicFileAttributes.class);
                if (cachedEntries != null && attributes.size() == cachedSize
                        && attributes.lastModifiedTime().equals(cachedModified)) {
                    cacheAtMs = System.currentTimeMillis();
                    return cachedEntries;
                }
                List<String> lines = Files.readAllLines(historyFile);
                cachedModified = attributes.lastModifiedTime();
                cachedSize = attributes.size();
                int start = (!lines.isEmpty() && lines.get(0).startsWith("timestamp")) ? 1 : 0;
                for (int i = start; i < lines.size(); i++) {
                    String l = lines.get(i).trim();
                    if (l.isEmpty()) continue;
                    String[] parts = l.split(",");
                    if (parts.length < 3) continue;
                    try {
                        Instant ts = Instant.parse(parts[0].trim());
                        int pct = Integer.parseInt(parts[1].trim());
                        if (pct < 0 || pct > 100 || !AC_FLAG.matcher(parts[2].trim()).matches()) continue;
                        boolean ac = parts[2].trim().equals("1") || parts[2].trim().equalsIgnoreCase("true");
                        out.add(new Entry(ts, pct, ac));
                    } catch (Exception ignored) {}
                }
            } else {
                cachedModified = null;
                cachedSize = -1;
            }
        } catch (IOException ignored) {
            // Never cache a partial/empty result from a transient lock/read failure.
            readFailed = true;
            cachedEntries = null;
            cachedModified = null;
            cachedSize = -1;
            cacheAtMs = 0;
        }
        if (readFailed) return List.of();
        cachedEntries = List.copyOf(out);
        cacheAtMs = System.currentTimeMillis();
        return cachedEntries;
    }

    /** Sum observed drops between consecutive on-battery readings in the last hour. */
    public synchronized int drainedInLastHour() {
        Instant now = Instant.now();
        Instant cutoff = now.minus(1, ChronoUnit.HOURS);
        List<Entry> rows = readAll();
        // Fast path: binary-search the last-hour window in the (append-chronological)
        // list instead of scanning up to 30 days every 5s tick. Falls back to the
        // full scan when the window itself is out of order (manual edits).
        int start = upperBound(rows, cutoff);
        boolean sortedWindow = true;
        for (int i = Math.max(start, 1); i < rows.size(); i++) {
            if (rows.get(i).timestamp().isBefore(rows.get(i - 1).timestamp())) { sortedWindow = false; break; }
        }
        int drop = 0;
        boolean measured = false;
        if (sortedWindow) {
            for (int i = rows.size() - 1; i > 0 && i >= start; i--) {
                Entry after = rows.get(i);
                Entry before = rows.get(i - 1);
                if (before.timestamp().isBefore(cutoff) || after.timestamp().isAfter(now)
                        || after.timestamp().isBefore(before.timestamp()) || before.onAC() || after.onAC()) continue;
                measured = true;
                drop += Math.max(0, before.percent() - after.percent());
            }
            return measured ? drop : -1;
        }
        for (int i = rows.size() - 1; i > 0; i--) {
            Entry after = rows.get(i);
            Entry before = rows.get(i - 1);
            // continue, not break: a manually edited / out-of-order row must not
            // hide older-but-in-window samples after it.
            if (after.timestamp().isBefore(cutoff)) continue;
            if (before.timestamp().isBefore(cutoff) || after.timestamp().isAfter(now)
                    || after.timestamp().isBefore(before.timestamp()) || before.onAC() || after.onAC()) continue;
            measured = true;
            drop += Math.max(0, before.percent() - after.percent());
        }
        return measured ? drop : -1;
    }

    /** First index whose timestamp is > cutoff (list assumed chronological). */
    private static int upperBound(List<Entry> rows, Instant cutoff) {
        int lo = 0, hi = rows.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (!rows.get(mid).timestamp().isAfter(cutoff)) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    public synchronized String getTrendLabel() {
        int drained = drainedInLastHour();
        if (drained < 0) return "Not enough recent on-battery history";
        return drained == 0 ? "No observed drop in the last hour"
                : "Observed drop: " + drained + " percentage points in the last hour";
    }
}
