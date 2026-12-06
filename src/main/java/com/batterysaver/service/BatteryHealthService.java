package com.batterysaver.service;

import com.batterysaver.util.SystemCommands;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.*;

/**
 * Battery health: per-battery detail from `powercfg /batteryreport` (XML first,
 * HTML fallback) plus pack-level aggregation and charge-cap heuristics.
 *
 * <p>Source hierarchy:
 * <ol>
 *   <li>{@code powercfg /batteryreport /output X.xml /xml} - machine-readable,
 *       preferred. Fallback: HTML (localized labels, more fragile).
 *   <li>Live {@code GetSystemPowerStatus} health estimate for the aggregate pack
 *       when the report is unavailable.
 * </ol>
 *
 * <p>Health = Full Charge Capacity / Design Capacity x 100. Values above 100%
 * are legitimate on new packs or after calibration; they are flagged "above
 * nominal" rather than clamped. Windows only reports cycle count when the
 * battery supports a counter; otherwise it is {@code -1} ("not reported").
 *
 * <p>{@code chargeCapHint} is intentionally always {@code false} for now.
 * An FCC/design ratio near 80% also describes an aged battery, so it cannot
 * prove an OEM charge limit. A future implementation must use observed AC
 * charge plateaus in history instead of this one-shot capacity ratio.
 */
public class BatteryHealthService {

    /** One battery as reported by Windows. */
    public record Battery(
            String name,          // e.g. "ACME Corp PABAS0241231"
            String manufacturer,
            String serialNumber,
            String chemistry,     // e.g. "Li-ion"
            long designCapacityMwh,
            long fullChargeCapacityMwh,
            int cycleCount,       // -1 = not reported / unsupported
            boolean isInstalled,  // present in "Installed batteries" table
            boolean isShortTerm,  // UPS / peripheral, excluded from pack totals
            double healthPercent  // per-battery full/design or -1 if unknown
    ) {}

    /** Aggregate health: pack totals + per-battery detail + provenance. */
    public record Health(
            long designCapacityMwh,
            long fullChargeCapacityMwh,
            int cycleCount,           // first valid cycle count, else -1
            double healthPercent,     // pack health or -1
            List<Battery> batteries,  // one entry per installed battery
            String source,            // "powercfg /batteryreport /xml" / "html" / "unknown"
            Instant reportTime,
            boolean estimateUnstable, // suspect above-nominal estimate (>115%)
            boolean chargeCapHint     // reserved false until history-based detection exists
    ) {}

    private static final int TIMEOUT_SECONDS = 10; // /batteryreport can take 2-5+ s on slow disks
    private static final long HEALTH_CACHE_MS = 30 * 60 * 1000L;
    private Health cachedHealth;
    private long cachedHealthAtMs;

    public Health getHealth() throws Exception {
        return getHealth(false);
    }

    /** Cached for 30 minutes unless {@code forceRefresh} (capacities change only via calibration/swap). */
    public synchronized Health getHealth(boolean forceRefresh) throws Exception {
        long now = System.currentTimeMillis();
        if (!forceRefresh && cachedHealth != null && now - cachedHealthAtMs < HEALTH_CACHE_MS) {
            return cachedHealth;
        }
        Health h = generateHealth();
        if (h != null && h.healthPercent() >= 0) {
            cachedHealth = h;
            cachedHealthAtMs = now;
        }
        return h;
    }

    private Health generateHealth() throws Exception {
        Path tmp = Files.createTempFile("battery-report", ".xml");
        try {
            ProcessBuilder pb = SystemCommands.builder("powercfg", "/batteryreport", "/output", tmp.toString(), "/xml");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            drainStream(p, "battery-report-io");
            boolean finished = p.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                p.waitFor(1, TimeUnit.SECONDS);
                Files.deleteIfExists(tmp);
                throw new IOException("Battery health report timed out (possible EDR block)");
            }
            if (p.exitValue() != 0) {
                Files.deleteIfExists(tmp);
                throw new IOException("powercfg /batteryreport failed (exit=" + p.exitValue() + ")");
            }
            if (!Files.exists(tmp) || Files.size(tmp) == 0) {
                throw new IOException("Battery health report not generated (empty output)");
            }
            String xml = Files.readString(tmp);
            return parseXml(xml);
        } catch (Exception xmlFailure) {
            // Any XML failure (unsupported /xml, nonzero exit, timeout, empty
            // output, read error, or unparseable schema) falls back to HTML.
            try {
                return getHealthHtmlFallback();
            } catch (Exception htmlFailure) {
                if (xmlFailure instanceof InterruptedException || htmlFailure instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                java.io.IOException combined = new java.io.IOException(
                        "Battery health report unavailable. XML: " + xmlFailure.getMessage()
                        + "; HTML: " + htmlFailure.getMessage());
                combined.addSuppressed(xmlFailure);
                combined.addSuppressed(htmlFailure);
                throw combined;
            }
        } finally {
            try { Files.deleteIfExists(tmp); } catch (Exception ignored) {}
        }
    }

    /** Fallback to the legacy HTML report when /xml is unavailable or unparseable. */
    private Health getHealthHtmlFallback() throws Exception {
        Path tmp = Files.createTempFile("battery-report", ".html");
        try {
            ProcessBuilder pb = SystemCommands.builder("powercfg", "/batteryreport", "/output", tmp.toString());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            drainStream(p, "battery-report-html-io");
            boolean finished = p.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                p.waitFor(1, TimeUnit.SECONDS);
                Files.deleteIfExists(tmp);
                throw new IOException("Battery health report timed out (possible EDR block)");
            }
            if (p.exitValue() != 0) {
                Files.deleteIfExists(tmp);
                throw new IOException("powercfg /batteryreport failed (exit=" + p.exitValue() + ")");
            }
            if (!Files.exists(tmp) || Files.size(tmp) == 0) {
                throw new IOException("Battery health report not generated (empty output)");
            }
            String html = Files.readString(tmp);
            Health h = parseHtml(html);
            // Rebuild with the HTML source label.
            return new Health(h.designCapacityMwh(), h.fullChargeCapacityMwh(),
                    h.cycleCount(), h.healthPercent(), h.batteries(), "html",
                    h.reportTime(), h.estimateUnstable(), h.chargeCapHint());
        } finally {
            try { Files.deleteIfExists(tmp); } catch (Exception ignored) {}
        }
    }

    private void drainStream(Process p, String name) {
        Thread drain = new Thread(() -> {
            try (InputStream is = p.getInputStream()) {
                is.transferTo(OutputStream.nullOutputStream());
            } catch (Exception ignored) {}
        }, name);
        drain.setDaemon(true);
        drain.start();
    }

    /** Parse the XML battery report (preferred - stable, machine-readable). */
    static Health parseXml(String xml) throws Exception {
        javax.xml.parsers.DocumentBuilderFactory dbf =
                javax.xml.parsers.DocumentBuilderFactory.newInstance();
        dbf.setNamespaceAware(false);
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
        dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        javax.xml.parsers.DocumentBuilder db = dbf.newDocumentBuilder();
        org.w3c.dom.Document doc = db.parse(new java.io.ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        doc.getDocumentElement().normalize();

        Instant reportTime = extractReportTime(doc);
        List<Battery> batteries = extractBatteriesXml(doc);
        if (batteries.isEmpty()) {
            throw new IOException("XML battery report contained no battery entries");
        }

        List<Battery> pack = batteries.stream()
                .filter(b -> b.isInstalled() && !b.isShortTerm()).toList();
        boolean incomplete = pack.isEmpty() || pack.stream()
                .anyMatch(b -> b.designCapacityMwh() <= 0 || b.fullChargeCapacityMwh() <= 0);
        long design = incomplete ? -1 : pack.stream().mapToLong(Battery::designCapacityMwh).sum();
        long full = incomplete ? -1 : pack.stream().mapToLong(Battery::fullChargeCapacityMwh).sum();
        int cycles = pack.stream()
                .filter(b -> b.cycleCount() >= 0)
                .mapToInt(Battery::cycleCount)
                .findFirst().orElse(-1);

        double health = incomplete ? -1.0 : (full * 100.0 / design);
        boolean capHint = false; // reserved: needs observed AC plateaus, not FCC ratio
        boolean unstable = estimateUnstable(design, full);

        return new Health(design, full, cycles, health, batteries, "powercfg /batteryreport /xml",
                reportTime, unstable, capHint);
    }

    /** Parse the legacy HTML report (fallback - fragile, localized labels). */
    static Health parseHtml(String html) {
        Instant reportTime = extractReportTimeHtml(html);
        List<Long> designs = extractInstalledCapacities(html, "DESIGN CAPACITY");
        List<Long> fulls = extractInstalledCapacities(html, "FULL CHARGE CAPACITY");
        List<Integer> cyclesByBattery = extractCycleCounts(html);

        int count = Math.max(designs.size(), fulls.size());
        List<Battery> batteries = new ArrayList<>();
        boolean incomplete = designs.isEmpty() || fulls.isEmpty() || designs.size() != fulls.size();
        for (int i = 0; i < count; i++) {
            long design = i < designs.size() ? designs.get(i) : -1;
            long full = i < fulls.size() ? fulls.get(i) : -1;
            int cycles = i < cyclesByBattery.size() ? cyclesByBattery.get(i) : -1;
            if (design <= 0 || full <= 0) incomplete = true;
            batteries.add(new Battery("Battery " + (i + 1), null, null, null, design, full, cycles, true, false,
                    design > 0 && full > 0 ? full * 100.0 / design : -1.0));
        }

        long designTotal = incomplete ? -1 : designs.stream().mapToLong(Long::longValue).sum();
        long fullTotal = incomplete ? -1 : fulls.stream().mapToLong(Long::longValue).sum();
        int cycles = cyclesByBattery.stream().filter(c -> c >= 0).mapToInt(Integer::intValue).findFirst().orElse(-1);
        double health = incomplete ? -1.0 : (fullTotal * 100.0 / designTotal);
        boolean capHint = false; // reserved: needs observed AC plateaus, not FCC ratio
        boolean unstable = estimateUnstable(designTotal, fullTotal);

        return new Health(designTotal, fullTotal, cycles, health, batteries, "html", reportTime, unstable, capHint);
    }

    // ────────────────────────────────────────────────────────────────────
    // XML extraction
    // ────────────────────────────────────────────────────────────────────

    private static Instant extractReportTime(org.w3c.dom.Document doc) {
        // Real schema: <ReportInformation><ScanTime>... (older fixtures used ReportTime).
        for (String tag : new String[]{"ScanTime", "ReportTime", "LocalScanTime"}) {
            try {
                var nl = doc.getElementsByTagName(tag);
                if (nl.getLength() > 0) {
                    String v = nl.item(0).getTextContent().trim();
                    if (!v.isBlank()) {
                        try { return Instant.parse(v); } catch (Exception ignored) {}
                        try { return LocalDateTime.parse(v).toInstant(java.time.ZoneOffset.UTC); } catch (Exception ignored) {}
                    }
                }
            } catch (Exception ignored) {}
        }
        return Instant.now();
    }

    private static List<Battery> extractBatteriesXml(org.w3c.dom.Document doc) {
        List<Battery> out = new ArrayList<>();
        try {
            var batteries = doc.getElementsByTagName("Battery");
            for (int i = 0; i < batteries.getLength(); i++) {
                org.w3c.dom.Element el = (org.w3c.dom.Element) batteries.item(i);
                // Real /xml schema: <Id>, no <Name>/<Installed>; <LongTerm>1</LongTerm>.
                // Legacy fixtures used <Name>/<Installed>/<IsShortTerm>. Support both.
                String name = childText(el, "Name");
                if (name.isBlank()) name = childText(el, "Id");
                String manufacturer = childText(el, "Manufacturer");
                String serial = childText(el, "SerialNumber");
                String chemistry = childText(el, "Chemistry");
                boolean relative = parseBoolean(childText(el, "RelativeCapacity"));
                long design = relative ? -1 : parseMwh(childText(el, "DesignCapacity"));
                long full = relative ? -1 : parseMwh(childText(el, "FullChargeCapacity"));
                int cycles = parseCycles(childText(el, "CycleCount"));
                String installedText = childText(el, "Installed");
                boolean isInstalled = installedText.isBlank() || parseBoolean(installedText);
                String longTermText = childText(el, "LongTerm");
                boolean isShortTerm = !childText(el, "IsShortTerm").isBlank()
                        ? parseBoolean(childText(el, "IsShortTerm"))
                        : !longTermText.isBlank() && !parseBoolean(longTermText);
                double health = design > 0 && full > 0 ? (full * 100.0 / design) : -1.0;
                out.add(new Battery(name, manufacturer, serial, chemistry, design, full,
                        cycles, isInstalled, isShortTerm, health));
            }
        } catch (Exception ignored) {}
        return out;
    }

    private static String childText(org.w3c.dom.Element parent, String tag) {
        try {
            var nl = parent.getElementsByTagName(tag);
            if (nl.getLength() > 0) return nl.item(0).getTextContent().trim();
        } catch (Exception ignored) {}
        return "";
    }

    private static long parseMwh(String v) {
        if (v == null || v.isBlank()) return -1;
        try { return Long.parseLong(v.replace(",", "").trim()); } catch (NumberFormatException e) { return -1; }
    }

    private static int parseCycles(String v) {
        if (v == null || v.isBlank() || v.equals("-")) return -1;
        try { return Integer.parseInt(v.replace(",", "").trim()); } catch (NumberFormatException e) { return -1; }
    }

    private static boolean parseBoolean(String v) {
        return "1".equals(v) || "true".equalsIgnoreCase(v);
    }

    // ────────────────────────────────────────────────────────────────────
    // HTML extraction (legacy)
    // ────────────────────────────────────────────────────────────────────

    private static Instant extractReportTimeHtml(String html) {
        try {
            Matcher m = Pattern.compile("Report\\s*Time[^<]*<[^>]+>([^<]+)", Pattern.CASE_INSENSITIVE).matcher(html);
            if (m.find()) return Instant.parse(m.group(1).trim());
        } catch (Exception ignored) {}
        return Instant.now();
    }

    /**
     * Extracts capacities from the "Installed batteries" detail cells ONLY, in
     * battery order. Side-by-side batteries put several mWh cells in ONE row:
     *   <span class="label">DESIGN CAPACITY</span></td><td>60,000 mWh</td><td>30,000 mWh</td>
     * Blank/dash cells become -1 so design/full pairs stay aligned by column.
     *
     * IMPORTANT: anchor on {@code </span>} to avoid the "Battery capacity
     * history" table header, which repeats these labels as plain text.
     */
    private static List<Long> extractInstalledCapacities(String html, String label) {
        List<Long> values = new ArrayList<>();
        Matcher m = Pattern.compile(
                        label + "\\s*</span>\\s*</td>((?:\\s*<td[^>]*>.*?</td>)+)",
                        Pattern.CASE_INSENSITIVE | Pattern.DOTALL)
                .matcher(html);
        boolean foundRow = false;
        Matcher cellM = Pattern.compile("<td[^>]*>(.*?)</td>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher("");
        Matcher valueM = Pattern.compile("([\\d,]+)\\s*mWh", Pattern.CASE_INSENSITIVE).matcher("");
        while (m.find()) {
            foundRow = true;
            cellM.reset(m.group(1));
            while (cellM.find()) {
                String text = stripHtml(cellM.group(1));
                valueM.reset(text);
                if (valueM.find()) {
                    try { values.add(Long.parseLong(valueM.group(1).replace(",", ""))); }
                    catch (NumberFormatException e) { values.add(-1L); }
                } else {
                    values.add(-1L);
                }
            }
        }
        if (foundRow) return values;
        // Fallback for older report formats without the span markup (single value only).
        m = Pattern.compile(label + "[^<]*</td>\\s*<td[^>]*>\\s*([\\d,]+)\\s*mWh",
                Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(html);
        if (m.find()) {
            try { values.add(Long.parseLong(m.group(1).replace(",", ""))); }
            catch (NumberFormatException ignored) { values.add(-1L); }
        }
        return values;
    }

    private static String stripHtml(String html) {
        if (html == null) return "";
        return html.replace("&nbsp;", " ")
                .replaceAll("(?i)<[^>]+>", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    /**
     * Cycle counts in battery order. Anchored to the label row so a "-" cell
     * cannot harvest digits from later report sections; separate label rows
     * and side-by-side cells are both iterated, preserving column alignment.
     */
    private static List<Integer> extractCycleCounts(String html) {
        List<Integer> values = new ArrayList<>();
        Matcher m = Pattern.compile(
                        "CYCLE\\s+COUNT[^<]*</span>\\s*</td>((?:\\s*<td[^>]*>.*?</td>)+)",
                        Pattern.CASE_INSENSITIVE | Pattern.DOTALL)
                .matcher(html);
        Matcher cellM = Pattern.compile("<td[^>]*>(.*?)</td>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher("");
        boolean foundRow = false;
        while (m.find()) {
            foundRow = true;
            cellM.reset(m.group(1));
            while (cellM.find()) {
                String text = stripHtml(cellM.group(1));
                values.add(parseCycles(text));
            }
        }
        if (foundRow) return values;
        Matcher single = Pattern.compile("CYCLE\\s+COUNT[^<]*</span>\\s*</td>\\s*<td[^>]*>\\s*([\\d,]+)?\\s*</td>",
                Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(html);
        if (single.find() && single.group(1) != null) {
            try { values.add(Integer.parseInt(single.group(1).replace(",", ""))); }
            catch (NumberFormatException ignored) { values.add(-1); }
        }
        return values;
    }

    // ────────────────────────────────────────────────────────────────────
    // Heuristics
    // ────────────────────────────────────────────────────────────────────

    /**
     * True only for a suspect above-nominal estimate (>115%). Low health alone
     * is ordinary aging and must not be labelled unstable.
     */
    private static boolean estimateUnstable(long design, long full) {
        return design > 0 && full > 0 && full * 100.0 / design > 115.0;
    }

    /** Pack health label following the >100% policy (never clamped silently). */
    public static String healthLabel(double pct) {
        if (pct < 0) return "Health: --";
        if (pct <= 105) return String.format(Locale.ROOT, "Health: %.0f%% (normal)", pct);
        if (pct <= 115) return String.format(Locale.ROOT, "Health: %.0f%% (above nominal)", pct);
        return String.format(Locale.ROOT, "Health: %.0f%% (suspect estimate)", pct);
    }
}
