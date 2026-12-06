package com.batterysaver.service;

import com.batterysaver.util.ExeName;
import com.batterysaver.view.BatteryHistoryChart;
import javafx.scene.chart.XYChart;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Edge-case tests for the pure parsing/formatting logic: ExeName, the
 * powercfg battery-report parsers, the history CSV, semver comparison and
 * chart downsampling.
 *
 * <p>Skipped cases (not reachable without refactoring - none was done):
 * <ul>
 *   <li>{@code BatteryStatusService}: the SYSTEM_POWER_STATUS decoding
 *       (percent 255 -> unknown, ACLineStatus 255 -> keep last known, unsigned
 *       BatteryFlag bitmask) lives inline in the scheduled poller lambda and
 *       needs the live Windows JNA call. There is no accessible pure method,
 *       and {@code getLastStatus()} is shared mutable state updated by the
 *       poller.</li>
 *   <li>{@code BatteryHealthService} private helpers
 *       (extractInstalledCapacities, extractCycleCounts, parseMwh, parseCycles):
 *       private; exercised indirectly through the package-private
 *       {@code parseHtml}/{@code parseXml} entry points below.</li>
 *   <li>{@code BatteryHistoryChart.formatLabel}/{@code isMultiDay}: private;
 *       exercised indirectly through {@code buildSeries}, whose labels are
 *       timezone-dependent, so only timezone-robust properties (order,
 *       uniqueness, date-vs-time shape) are asserted.</li>
 *   <li>{@code BatteryHistoryChart.buildSeries(null, ...)}: currently throws
 *       UnsupportedOperationException because the null path sorts an immutable
 *       {@code List.of()} in place. That is a defect, so it is deliberately
 *       not asserted as expected behavior; the empty-list path is tested.</li>
 * </ul>
 */
class ParsingEdgeCaseTest {

    // ---- ExeName ---------------------------------------------------------

    @Test
    void exeNameEmptyAndNullInputsAreUnknown() {
        assertEquals("", ExeName.extract(null));
        assertEquals("", ExeName.extract(""));
        assertEquals("", ExeName.extract("  \t "));
        assertEquals("", ExeName.extract("\"\""));
        assertTrue(ExeName.isUnknown(null));
        assertTrue(ExeName.isUnknown("   "));
        assertTrue(ExeName.isUnknown(""));
        assertFalse(ExeName.isUnknown("app.exe"));
    }

    @Test
    void exeNameHandlesQuotedPathsWithSpaces() {
        assertEquals("app.exe", ExeName.extract("\"C:\\Program Files\\My App\\app.exe\" --flag value"));
        assertEquals("app.exe", ExeName.extract("\"C:\\Program Files\\My App\\app.exe\""));
        assertEquals("app.exe", ExeName.extract("\"C:/Program Files/My App/app.exe\" -x"));
    }

    @Test
    void exeNameHandlesUnquotedPathsWithSpaces() {
        // regression: a naive first-space split made this "program"
        assertEquals("chrome.exe", ExeName.extract("C:\\Program Files\\Google\\Chrome\\chrome.exe"));
        assertEquals("chrome.exe", ExeName.extract("C:\\Program Files\\Google\\Chrome\\chrome.exe --type=renderer"));
        assertEquals("y.exe", ExeName.extract("C:\\x\\y.exe\t--flag"));
    }

    @Test
    void exeNameUnquotedSpacedPathNeedsExtensionOrDashFlag() {
        // No extension but a '-flag' delimiter: the spaced path before it is kept.
        assertEquals("foo", ExeName.extract("C:\\Program Files\\foo --flag"));
        // No extension and no flag: ambiguous -> fail safe unknown, never "program".
        assertEquals("", ExeName.extract("C:\\Program Files\\foo"));
        assertEquals("", ExeName.extract("C:\\Program Files\\foo bar"));
    }

    @Test
    void exeNameIgnoresExtensionLookalikesInDirectories() {
        // ".exe" inside a directory name is not the executable extension...
        assertEquals("run", ExeName.extract("C:\\tools\\v1.0\\run"));
        // ...and the last extension-delimited token wins.
        assertEquals("app.exe", ExeName.extract("C:\\dir.exe\\app.exe"));
    }

    @Test
    void exeNameHandlesOtherExtensionsAndSeparators() {
        assertEquals("run.bat", ExeName.extract("C:\\tools\\run.bat"));
        assertEquals("setup.cmd", ExeName.extract("setup.CMD /quiet"));
        assertEquals("legacy.com", ExeName.extract("legacy.com"));
        assertEquals("script.scr", ExeName.extract("C:/scripts/script.scr"));
        assertEquals("bash", ExeName.extract("/usr/bin/bash"));
        assertEquals("notepad", ExeName.extract("  C:\\Windows\\System32\\notepad  "));
    }

    // ---- UpdateCheckService semver ---------------------------------------

    @Test
    void semverComparesNumerically() {
        assertTrue(UpdateCheckService.isNewer("1.0.0", "1.0.1"));
        assertTrue(UpdateCheckService.isNewer("v1.0.0", "v1.0.1"));
        assertFalse(UpdateCheckService.isNewer("v1.2.0", "1.2.0"));
        assertTrue(UpdateCheckService.isNewer("1.9.0", "1.10.0"), "numeric, not lexicographic");
        assertFalse(UpdateCheckService.isNewer("1.0.0", "1.0.0"));
    }

    @Test
    void semverPreReleaseSuffixIsIgnored() {
        // parseVer drops non-digit runs, so a suffix compares as its release.
        assertFalse(UpdateCheckService.isNewer("2.0.0", "2.0.0-beta"));
        assertTrue(UpdateCheckService.isNewer("1.0.0", "1.0.1-beta"));
    }

    @Test
    void semverMissingAndEmptySegmentsCountAsZero() {
        assertFalse(UpdateCheckService.isNewer("1.0.0", "1.0"));
        assertTrue(UpdateCheckService.isNewer("1.0", "1.0.0.1"));
        assertFalse(UpdateCheckService.isNewer("1.0.0.0", "1.0"));
        assertFalse(UpdateCheckService.isNewer("1.0.0", ""));
        assertFalse(UpdateCheckService.isNewer(null, null));
    }

    @Test
    void updateUrlValidatorRejectsLookalikePathsAndHosts() {
        assertEquals("https://github.com/o/r/releases/tag/v1",
                UpdateCheckService.validatedHtmlUrl("https://github.com/o/r/releases/tag/v1", "o/r"));
        // Host and path are compared case-insensitively; the original URL is returned.
        assertEquals("https://GitHub.com/O/R/releases/tag/v1",
                UpdateCheckService.validatedHtmlUrl("https://GitHub.com/O/R/releases/tag/v1", "o/r"));
        // A repo name that merely starts with the slug is not the same repo.
        assertEquals("https://github.com/o/r/releases/latest",
                UpdateCheckService.validatedHtmlUrl("https://github.com/o/r-evil/releases/tag/v1", "o/r"));
        assertEquals("https://github.com/o/r/releases/latest",
                UpdateCheckService.validatedHtmlUrl("not a url", "o/r"));
        assertEquals("https://github.com/o/r/releases/latest",
                UpdateCheckService.validatedHtmlUrl("  ", "o/r"));
    }

    // ---- BatteryHealthService: HTML report --------------------------------

    @Test
    void htmlEmptyReportIsUnknownNotAnError() {
        BatteryHealthService.Health h = BatteryHealthService.parseHtml("");
        assertEquals(-1, h.designCapacityMwh());
        assertEquals(-1, h.fullChargeCapacityMwh());
        assertEquals(-1, h.cycleCount());
        assertEquals(-1.0, h.healthPercent(), 0.001);
        assertTrue(h.batteries().isEmpty());
        assertEquals("html", h.source());
    }

    @Test
    void htmlMalformedCapacityCellBecomesUnknown() {
        String html = """
                <table>
                <tr><td><span class="label">DESIGN CAPACITY</span></td><td>garbage</td></tr>
                <tr><td><span class="label">FULL CHARGE CAPACITY</span></td><td>50,000 mWh</td></tr>
                </table>
                """;
        BatteryHealthService.Health h = BatteryHealthService.parseHtml(html);
        assertEquals(1, h.batteries().size());
        assertEquals(-1, h.batteries().get(0).designCapacityMwh());
        assertEquals(50000, h.batteries().get(0).fullChargeCapacityMwh());
        assertEquals(-1, h.designCapacityMwh());
        assertEquals(-1.0, h.healthPercent(), 0.001);
    }

    @Test
    void htmlMismatchedBatteryColumnsStayAlignedButTotalsUnknown() {
        // Two design cells, one full-charge cell: the aggregate must not mix
        // columns from different batteries.
        String html = """
                <table>
                <tr><td><span class="label">DESIGN CAPACITY</span></td><td>60,000 mWh</td><td>30,000 mWh</td></tr>
                <tr><td><span class="label">FULL CHARGE CAPACITY</span></td><td>51,000 mWh</td></tr>
                </table>
                """;
        BatteryHealthService.Health h = BatteryHealthService.parseHtml(html);
        assertEquals(-1, h.designCapacityMwh());
        assertEquals(-1, h.fullChargeCapacityMwh());
        assertEquals(-1.0, h.healthPercent(), 0.001);
        assertEquals(2, h.batteries().size());
        assertEquals(60000, h.batteries().get(0).designCapacityMwh());
        assertEquals(51000, h.batteries().get(0).fullChargeCapacityMwh());
        assertEquals(30000, h.batteries().get(1).designCapacityMwh());
        assertEquals(-1, h.batteries().get(1).fullChargeCapacityMwh());
        assertEquals(-1.0, h.batteries().get(1).healthPercent(), 0.001);
    }

    @Test
    void htmlDashCellsStayColumnAligned() {
        String html = """
                <table>
                <tr><td><span class="label">DESIGN CAPACITY</span></td><td>-</td><td>20,000 mWh</td></tr>
                <tr><td><span class="label">FULL CHARGE CAPACITY</span></td><td>18,000 mWh</td><td>19,000 mWh</td></tr>
                </table>
                """;
        BatteryHealthService.Health h = BatteryHealthService.parseHtml(html);
        assertEquals(-1.0, h.healthPercent(), 0.001);
        assertEquals(2, h.batteries().size());
        assertEquals(-1, h.batteries().get(0).designCapacityMwh());
        assertEquals(18000, h.batteries().get(0).fullChargeCapacityMwh());
        assertEquals(20000, h.batteries().get(1).designCapacityMwh());
        assertEquals(95.0, h.batteries().get(1).healthPercent(), 0.01);
    }

    @Test
    void htmlCapacityHistoryRowsBeforeInstalledTableAreIgnored() {
        // The history header repeats the labels but has no </span> anchor, and
        // its data rows contain mWh values that must not be summed.
        String html = """
                <table>
                <tr><td><b>START DATE</b></td><td><b>FULL CHARGE CAPACITY </b></td><td><b>DESIGN CAPACITY </b></td></tr>
                <tr><td>2026-01-01</td><td>49,000 mWh</td><td>60,000 mWh</td></tr>
                </table>
                <table>
                <tr><td><span class="label">DESIGN CAPACITY</span></td><td>60,000 mWh</td></tr>
                <tr><td><span class="label">FULL CHARGE CAPACITY</span></td><td>51,000 mWh</td></tr>
                </table>
                """;
        BatteryHealthService.Health h = BatteryHealthService.parseHtml(html);
        assertEquals(60000, h.designCapacityMwh());
        assertEquals(51000, h.fullChargeCapacityMwh());
        assertEquals(85.0, h.healthPercent(), 0.01);
    }

    @Test
    void htmlLabelsAreCaseInsensitiveAndMwhNeedsNoComma() {
        String html = "<table>"
                + "<tr><td><span class=\"label\">design capacity</span></td><td>50000 mWh</td></tr>"
                + "<tr><td><span class=\"label\">Full Charge Capacity</span></td><td>45000 mWh</td></tr>"
                + "</table>";
        BatteryHealthService.Health h = BatteryHealthService.parseHtml(html);
        assertEquals(50000, h.designCapacityMwh());
        assertEquals(45000, h.fullChargeCapacityMwh());
        assertEquals(90.0, h.healthPercent(), 0.01);
    }

    // ---- BatteryHealthService: XML report ---------------------------------

    @Test
    void xmlEmptyReportThrows() {
        assertThrows(java.io.IOException.class,
                () -> BatteryHealthService.parseXml("<?xml version=\"1.0\"?><BatteryReport></BatteryReport>"));
    }

    @Test
    void xmlMalformedOrDoctypeDocumentThrows() {
        assertThrows(Exception.class,
                () -> BatteryHealthService.parseXml("<BatteryReport><Batteries>"));
        // External entities are refused (DOCTYPE declarations are disallowed).
        assertThrows(Exception.class,
                () -> BatteryHealthService.parseXml(
                        "<?xml version=\"1.0\"?><!DOCTYPE r [<!ENTITY x SYSTEM \"file:///c:/windows/win.ini\">]>"
                                + "<BatteryReport>&x;</BatteryReport>"));
    }

    @Test
    void xmlRelativeCapacityIsUnknownButCyclesStillReported() throws Exception {
        String xml = """
                <?xml version="1.0" encoding="utf-8"?>
                <BatteryReport>
                  <Batteries>
                    <Battery>
                      <Id>B1</Id><LongTerm>1</LongTerm><RelativeCapacity>1</RelativeCapacity>
                      <DesignCapacity>60000</DesignCapacity>
                      <FullChargeCapacity>50000</FullChargeCapacity>
                      <CycleCount>12</CycleCount>
                    </Battery>
                  </Batteries>
                </BatteryReport>
                """;
        BatteryHealthService.Health h = BatteryHealthService.parseXml(xml);
        assertEquals(1, h.batteries().size());
        assertEquals(-1, h.batteries().get(0).designCapacityMwh(), "relative capacity has no mWh");
        assertEquals(-1, h.batteries().get(0).fullChargeCapacityMwh());
        assertEquals(-1, h.designCapacityMwh());
        assertEquals(-1.0, h.healthPercent(), 0.001);
        assertEquals(12, h.cycleCount(), "cycle count is still reported");
    }

    @Test
    void xmlNotInstalledBatteryIsExcludedFromPackButKeptAsDetail() throws Exception {
        String xml = """
                <?xml version="1.0" encoding="utf-8"?>
                <BatteryReport>
                  <Batteries>
                    <Battery>
                      <Id>B1</Id><Installed>0</Installed><LongTerm>1</LongTerm><RelativeCapacity>0</RelativeCapacity>
                      <DesignCapacity>60000</DesignCapacity>
                      <FullChargeCapacity>51000</FullChargeCapacity>
                      <CycleCount>5</CycleCount>
                    </Battery>
                  </Batteries>
                </BatteryReport>
                """;
        BatteryHealthService.Health h = BatteryHealthService.parseXml(xml);
        assertEquals(1, h.batteries().size());
        assertFalse(h.batteries().get(0).isInstalled());
        assertEquals(-1, h.designCapacityMwh(), "empty pack must be unknown");
        assertEquals(-1.0, h.healthPercent(), 0.001);
    }

    @Test
    void xmlParsingAcceptsThousandsSeparatorsAndDashCycles() throws Exception {
        String xml = """
                <?xml version="1.0" encoding="utf-8"?>
                <BatteryReport>
                  <Batteries>
                    <Battery>
                      <Id>B1</Id><LongTerm>1</LongTerm><RelativeCapacity>0</RelativeCapacity>
                      <DesignCapacity>60,000</DesignCapacity>
                      <FullChargeCapacity>51,000</FullChargeCapacity>
                      <CycleCount>1,234</CycleCount>
                    </Battery>
                    <Battery>
                      <Id>B2</Id><LongTerm>1</LongTerm><RelativeCapacity>0</RelativeCapacity>
                      <DesignCapacity>30,000</DesignCapacity>
                      <FullChargeCapacity>28,000</FullChargeCapacity>
                      <CycleCount>-</CycleCount>
                    </Battery>
                  </Batteries>
                </BatteryReport>
                """;
        BatteryHealthService.Health h = BatteryHealthService.parseXml(xml);
        assertEquals(90000, h.designCapacityMwh());
        assertEquals(79000, h.fullChargeCapacityMwh());
        assertEquals(1234, h.cycleCount(), "comma-formatted cycle count; '-' is not reported");
    }

    // ---- BatteryHealthService health label --------------------------------

    @Test
    void healthLabelBoundaries() {
        assertEquals("Health: --", BatteryHealthService.healthLabel(-1));
        assertEquals("Health: 0% (normal)", BatteryHealthService.healthLabel(0));
        assertEquals("Health: 100% (normal)", BatteryHealthService.healthLabel(100));
        assertEquals("Health: 105% (normal)", BatteryHealthService.healthLabel(105));
        assertEquals("Health: 110% (above nominal)", BatteryHealthService.healthLabel(110));
        assertEquals("Health: 115% (above nominal)", BatteryHealthService.healthLabel(115));
        assertEquals("Health: 120% (suspect estimate)", BatteryHealthService.healthLabel(120));
    }

    // ---- BatteryHistoryService: CSV ---------------------------------------

    @Test
    void historyCsvSkipsCorruptRowsAndAcceptsFlagForms(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("history.csv");
        Files.writeString(file, String.join("\n",
                "timestamp,percent,ac",
                "2026-01-01T00:00:00Z,80,0",
                "not-a-timestamp,50,0",
                "2026-01-01T00:01:00Z,not-a-number,0",
                "2026-01-01T00:02:00Z,101,0",
                "2026-01-01T00:03:00Z,-1,0",
                "2026-01-01T00:04:00Z,50,2",
                "2026-01-01T00:05:00Z,50",
                "",
                "2026-01-01T00:06:00Z,50,1",
                "2026-01-01T00:07:00Z,50,true",
                "2026-01-01T00:08:00Z,50,false",
                "2026-01-01T00:09:00Z,50.5,0",
                "2026-01-01T00:10:00Z,50,5,0",
                "2026-01-01T00:11:00Z,100,0,ignored-extra"));
        List<BatteryHistoryService.Entry> rows = new BatteryHistoryService(file).readAll();
        assertEquals(5, rows.size());
        assertEquals(80, rows.get(0).percent());
        assertFalse(rows.get(0).onAC());
        assertTrue(rows.get(1).onAC(), "\"1\" means on AC");
        assertTrue(rows.get(2).onAC(), "\"true\" means on AC");
        assertFalse(rows.get(3).onAC(), "\"false\" means on battery");
        assertEquals(100, rows.get(4).percent(), "extra columns are ignored");
        assertFalse(rows.get(4).onAC());
    }

    @Test
    void historyCsvWithoutHeaderParsesFirstLine(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("history.csv");
        Files.writeString(file, "2026-01-01T00:00:00Z,42,0\n2026-01-01T00:05:00Z,41,0\n");
        List<BatteryHistoryService.Entry> rows = new BatteryHistoryService(file).readAll();
        assertEquals(2, rows.size());
        assertEquals(42, rows.get(0).percent());
        assertEquals(41, rows.get(1).percent());
    }

    @Test
    void historyReadMissingFileIsEmpty(@TempDir Path dir) {
        assertTrue(new BatteryHistoryService(dir.resolve("nope.csv")).readAll().isEmpty());
    }

    @Test
    void historyAppendRejectsOutOfRangePercent(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("history.csv");
        BatteryHistoryService history = new BatteryHistoryService(file);
        history.append(-1, false);
        history.append(101, true);
        assertFalse(Files.exists(file), "invalid samples must not create the log");
        history.append(0, false);
        history.append(100, true);
        assertEquals("timestamp,percent,ac", Files.readAllLines(file).get(0));
        List<BatteryHistoryService.Entry> rows = history.readAll();
        assertEquals(2, rows.size());
        assertEquals(0, rows.get(0).percent());
        assertEquals(100, rows.get(1).percent());
    }

    @Test
    void drainedInLastHourIgnoresChargingSamples(@TempDir Path dir) throws Exception {
        Instant now = Instant.now();
        Path file = dir.resolve("history.csv");
        Files.writeString(file, String.join("\n",
                "timestamp,percent,ac",
                now.minusSeconds(50 * 60) + ",80,0",
                now.minusSeconds(40 * 60) + ",75,0",   // drop 5
                now.minusSeconds(30 * 60) + ",60,1",   // charging: excluded
                now.minusSeconds(20 * 60) + ",70,0",   // after a charging row: excluded
                now.minusSeconds(10 * 60) + ",68,0")); // drop 2
        assertEquals(7, new BatteryHistoryService(file).drainedInLastHour());
    }

    @Test
    void drainedInLastHourExcludesSamplesOlderThanOneHour(@TempDir Path dir) throws Exception {
        Instant now = Instant.now();
        Path file = dir.resolve("history.csv");
        Files.writeString(file, String.join("\n",
                "timestamp,percent,ac",
                now.minusSeconds(2 * 3600) + ",90,0",
                now.minusSeconds(30 * 60) + ",85,0",
                now.minusSeconds(20 * 60) + ",80,0"));
        assertEquals(5, new BatteryHistoryService(file).drainedInLastHour(),
                "the 90% sample is outside the window and must not add 5 more");
    }

    @Test
    void drainedInLastHourIsUnknownWhenOnlyAcSamples(@TempDir Path dir) throws Exception {
        Instant now = Instant.now();
        Path file = dir.resolve("history.csv");
        Files.writeString(file, String.join("\n",
                "timestamp,percent,ac",
                now.minusSeconds(30 * 60) + ",80,1",
                now.minusSeconds(20 * 60) + ",75,1"));
        BatteryHistoryService history = new BatteryHistoryService(file);
        assertEquals(-1, history.drainedInLastHour());
        assertEquals("Not enough recent on-battery history", history.getTrendLabel());
    }

    @Test
    void trendLabelForFlatOnBatteryHistory(@TempDir Path dir) throws Exception {
        Instant now = Instant.now();
        Path file = dir.resolve("history.csv");
        Files.writeString(file, String.join("\n",
                "timestamp,percent,ac",
                now.minusSeconds(30 * 60) + ",70,0",
                now.minusSeconds(20 * 60) + ",70,0"));
        BatteryHistoryService history = new BatteryHistoryService(file);
        assertEquals(0, history.drainedInLastHour());
        assertEquals("No observed drop in the last hour", history.getTrendLabel());
    }

    @Test
    void trimDropsOldAndMalformedRows(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("history.csv");
        Instant now = Instant.now();
        Files.writeString(file, String.join("\n",
                "timestamp,percent,ac",
                now.minusSeconds(40L * 24 * 3600) + ",50,0",
                "garbage,50,0",
                now.minusSeconds(3600) + ",70,0",
                now.minusSeconds(60) + ",69,0"));
        new BatteryHistoryService(file).trimTo30Days();
        List<String> lines = Files.readAllLines(file);
        assertEquals(3, lines.size(), "header + two retained rows");
        assertEquals("timestamp,percent,ac", lines.get(0));
        assertTrue(lines.get(1).contains(",70,0"));
        assertTrue(lines.get(2).contains(",69,0"));
    }

    @Test
    void trimAddsHeaderWhenFileHasNone(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("history.csv");
        Files.writeString(file, Instant.now().minusSeconds(60) + ",55,0\n");
        new BatteryHistoryService(file).trimTo30Days();
        List<String> lines = Files.readAllLines(file);
        assertEquals("timestamp,percent,ac", lines.get(0));
        assertTrue(lines.get(1).contains(",55,0"));
    }

    @Test
    void trimEmptyOrMissingFileIsNoOp(@TempDir Path dir) throws Exception {
        Path empty = dir.resolve("empty.csv");
        Files.writeString(empty, "");
        new BatteryHistoryService(empty).trimTo30Days();
        assertEquals("", Files.readString(empty));

        Path missing = dir.resolve("missing.csv");
        new BatteryHistoryService(missing).trimTo30Days();
        assertFalse(Files.exists(missing));
    }

    // ---- BatteryHistoryChart downsample -----------------------------------

    @Test
    void downsampleEmptyAndNullInputs() {
        assertEquals(List.of(), BatteryHistoryChart.downsample(null, 60));
        assertEquals(List.of(), BatteryHistoryChart.downsample(List.of(), 60));
        List<BatteryHistoryService.Entry> one =
                List.of(new BatteryHistoryService.Entry(Instant.EPOCH, 50, false));
        assertEquals(List.of(), BatteryHistoryChart.downsample(one, 0));
        assertEquals(List.of(), BatteryHistoryChart.downsample(one, -5));
        assertEquals(1, BatteryHistoryChart.downsample(one, 1).size());
    }

    @Test
    void downsampleSingleAndTwoPoints() {
        List<BatteryHistoryService.Entry> one =
                List.of(new BatteryHistoryService.Entry(Instant.EPOCH, 50, false));
        assertSame(one, BatteryHistoryChart.downsample(one, 60), "under the cap the input is returned");
        List<BatteryHistoryService.Entry> two = List.of(
                new BatteryHistoryService.Entry(Instant.EPOCH, 50, false),
                new BatteryHistoryService.Entry(Instant.EPOCH.plusSeconds(60), 49, false));
        assertSame(two, BatteryHistoryChart.downsample(two, 2));
        List<BatteryHistoryService.Entry> lastOnly = BatteryHistoryChart.downsample(two, 1);
        assertEquals(1, lastOnly.size());
        assertSame(two.get(1), lastOnly.get(0), "maxPoints=1 keeps the most recent sample");
    }

    @Test
    void downsampleKeepsBothEndpointsForOddAndEvenSpans() {
        for (int n : new int[]{3, 4, 5, 300}) {
            List<BatteryHistoryService.Entry> entries = entries(n);
            List<BatteryHistoryService.Entry> out = BatteryHistoryChart.downsample(entries, 3);
            assertEquals(3, out.size());
            assertSame(entries.get(0), out.get(0), "first endpoint, n=" + n);
            assertSame(entries.get(n - 1), out.get(2), "last endpoint, n=" + n);
        }
    }

    @Test
    void downsampleProducesExactlyMaxPointsWithoutDuplicates() {
        for (int max : new int[]{2, 3, 7, 60}) {
            List<BatteryHistoryService.Entry> out = BatteryHistoryChart.downsample(entries(100), max);
            assertEquals(max, out.size());
            assertEquals(max, new HashSet<>(out).size(), "no duplicate samples for max=" + max);
        }
    }

    // ---- BatteryHistoryChart buildSeries ----------------------------------

    @Test
    void buildSeriesEmptyListIsEmpty() {
        assertTrue(new BatteryHistoryChart().buildSeries(List.of(), 60).getData().isEmpty());
    }

    @Test
    void buildSeriesSortsAndDisambiguatesDuplicateTimeLabels() {
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        List<BatteryHistoryService.Entry> entries = List.of(
                new BatteryHistoryService.Entry(base.plusSeconds(20), 70, false),
                new BatteryHistoryService.Entry(base.plusSeconds(10), 80, false),
                new BatteryHistoryService.Entry(base.plusSeconds(30), 60, false));
        XYChart.Series<String, Number> series = new BatteryHistoryChart().buildSeries(entries, 60);
        assertEquals(3, series.getData().size());
        // Sorted by timestamp, not input order.
        assertEquals(80, series.getData().get(0).getYValue().intValue());
        assertEquals(70, series.getData().get(1).getYValue().intValue());
        assertEquals(60, series.getData().get(2).getYValue().intValue());
        // All three labels are the same HH:mm; CategoryAxis needs unique values.
        Set<String> labels = new HashSet<>();
        for (XYChart.Data<String, Number> d : series.getData()) labels.add(d.getXValue());
        assertEquals(3, labels.size(), "duplicate minute labels must be disambiguated");
        assertEquals(series.getData().get(0).getXValue().trim(),
                series.getData().get(2).getXValue().trim());
    }

    @Test
    void buildSeriesUsesDateLabelsForMultiDayHistory() {
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        List<BatteryHistoryService.Entry> entries = List.of(
                new BatteryHistoryService.Entry(base, 50, false),
                new BatteryHistoryService.Entry(base.plusSeconds(25 * 3600), 40, false));
        XYChart.Series<String, Number> series = new BatteryHistoryChart().buildSeries(entries, 60);
        assertEquals(2, series.getData().size());
        assertTrue(series.getData().get(0).getXValue().contains("/"),
                "labels spanning a day include the date");
    }

    // ---- helpers ----------------------------------------------------------

    /** Deterministic, strictly increasing samples. */
    private static List<BatteryHistoryService.Entry> entries(int count) {
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        List<BatteryHistoryService.Entry> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            list.add(new BatteryHistoryService.Entry(base.plusSeconds(i), i % 100, false));
        }
        return list;
    }
}
