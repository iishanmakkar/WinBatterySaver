package com.batterysaver.service;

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
    private long lastTrimMs;

    public BatteryHistoryService() {
        String appData = System.getenv("APPDATA");
        if (appData == null || appData.isBlank()) appData = System.getProperty("java.io.tmpdir");
        this.historyFile = Path.of(appData, "BatterySaver", "history.csv");
    }

    // For testing / portable
    public BatteryHistoryService(Path file) { this.historyFile = file; }

    public Path getHistoryFile() { return historyFile; }

    public synchronized void append(int percent, boolean onAC) {
        if (percent < 0 || percent > 100) return;
        try {
            Files.createDirectories(historyFile.getParent());
            boolean isNew = !Files.exists(historyFile);
            String line = Instant.now().toString() + "," + percent + "," + (onAC ? 1 : 0) + "\n";
            if (isNew) {
                Files.writeString(historyFile, "timestamp,percent,ac\n" + line, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            } else {
                Files.writeString(historyFile, line, StandardOpenOption.APPEND);
            }
            cachedEntries = null; // invalidate - we just added data
            long now = System.currentTimeMillis();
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
            Instant cutoff = Instant.now().minus(30, ChronoUnit.DAYS);
            List<String> kept = new ArrayList<>();
            kept.add(header.startsWith("timestamp") ? header : "timestamp,percent,ac");
            int startIdx = header.startsWith("timestamp") ? 1 : 0;
            for (int i = startIdx; i < lines.size(); i++) {
                String l = lines.get(i).trim();
                if (l.isEmpty()) continue;
                try {
                    String ts = l.split(",")[0];
                    Instant t = Instant.parse(ts);
                    if (t.isAfter(cutoff)) kept.add(l);
                } catch (Exception ignored) {
                    // Malformed timestamps cannot contribute to the retention window.
                }
            }
            Path tmp = historyFile.resolveSibling(historyFile.getFileName() + ".tmp");
            Files.write(tmp, kept, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try {
                Files.move(tmp, historyFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, historyFile, StandardCopyOption.REPLACE_EXISTING);
            }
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
                        if (pct < 0 || pct > 100 || !parts[2].trim().matches("(?i:0|1|true|false)")) continue;
                        boolean ac = parts[2].trim().equals("1") || parts[2].trim().equalsIgnoreCase("true");
                        out.add(new Entry(ts, pct, ac));
                    } catch (Exception ignored) {}
                }
            } else {
                cachedModified = null;
                cachedSize = -1;
            }
        } catch (IOException ignored) {
            cachedModified = null;
            cachedSize = -1;
        }
        cachedEntries = List.copyOf(out);
        cacheAtMs = System.currentTimeMillis();
        return cachedEntries;
    }

    /** Sum observed drops between consecutive on-battery readings in the last hour. */
    public synchronized int drainedInLastHour() {
        Instant now = Instant.now();
        Instant cutoff = now.minus(1, ChronoUnit.HOURS);
        List<Entry> rows = readAll();
        int drop = 0;
        boolean measured = false;
        for (int i = rows.size() - 1; i > 0; i--) {
            Entry after = rows.get(i);
            Entry before = rows.get(i - 1);
            if (after.timestamp().isBefore(cutoff)) break;
            if (before.timestamp().isBefore(cutoff) || after.timestamp().isAfter(now)
                    || after.timestamp().isBefore(before.timestamp()) || before.onAC() || after.onAC()) continue;
            measured = true;
            drop += Math.max(0, before.percent() - after.percent());
        }
        return measured ? drop : -1;
    }

    public synchronized String getTrendLabel() {
        int drained = drainedInLastHour();
        if (drained < 0) return "Not enough recent on-battery history";
        return drained == 0 ? "No observed drop in the last hour"
                : "Observed drop: " + drained + " percentage points in the last hour";
    }
}
