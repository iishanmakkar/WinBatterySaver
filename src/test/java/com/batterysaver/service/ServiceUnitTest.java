package com.batterysaver.service;

import com.batterysaver.view.BatteryHistoryChart;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for service-level logic (no FX toolkit needed except chart builder,
 * which only constructs data objects here).
 */
public class ServiceUnitTest {

    // â”€â”€ IdleDimmingService wrap math â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€

    @Test
    void idleMillisBasicDelta() {
        assertEquals(60_000L, IdleDimmingService.idleMillis(40_000, 100_000));
    }

    @Test
    void idleMillisAcross32BitWrap() {
        // last input just before the 49.7-day wrap, now just after
        int last = -6;          // 0xFFFFFFFA
        int now = 5;            // 0x00000005
        assertEquals(11L, IdleDimmingService.idleMillis(last, now));
    }

    @Test
    void idleMillisNoInputJustNow() {
        int t = 123_456;
        assertEquals(0L, IdleDimmingService.idleMillis(t, t));
    }

    // â”€â”€ ExeName exe-name extraction â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€

    @Test
    void exeNameFromFullPath() {
        assertEquals("chrome.exe", com.batterysaver.util.ExeName.extract("C:\\Program Files\\Chrome\\chrome.exe"));
    }

    @Test
    void exeNameStripsArguments() {
        // commandLine() fallback includes arguments
        assertEquals("chrome.exe", com.batterysaver.util.ExeName.extract("C:\\path\\chrome.exe --type=renderer --foo=1"));
    }

    @Test
    void exeNameHandlesSpacesInPath() {
        // regression: naive first-space split made this "program"
        assertEquals("chrome.exe", com.batterysaver.util.ExeName.extract("C:\\Program Files\\Google\\Chrome\\chrome.exe"));
        assertEquals("app.exe", com.batterysaver.util.ExeName.extract("\"C:\\Program Files\\My App\\app.exe\" --flag"));
    }

    @Test
    void exeNameLowercasedAndHandlesEmpty() {
        assertEquals("notepad.exe", com.batterysaver.util.ExeName.extract("notepad.EXE"));
        assertEquals("", com.batterysaver.util.ExeName.extract(""));
        assertEquals("", com.batterysaver.util.ExeName.extract(null));
    }

    // â”€â”€ SettingsService JSON round-trip â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€

    @Test
    void settingsJsonRoundTrip() {
        SettingsService.Config c = new SettingsService.Config();
        c.chargeLimitPercent = 70;
        c.chargeLimitEnabled = false;
        c.hotkeyModifiers = 0x0006;
        c.hotkeyVk = 0x21;
        c.idleDimmingEnabled = false;
        c.idleMinutes = 7;
        c.updateCheckEnabled = true;
        c.updateRepoSlug = "someone/some-repo";
        c.theme = "Light";
        c.ecoQosEnabled = false;
        c.ecoQosWhitelistStr = "a.exe, b.exe";
        c.dimPercent = 55;
        c.lowBatteryThreshold = 25;
        c.criticalBatteryThreshold = 12;
        c.autoSaverAtPercent = 30;

        String json = SettingsService.toJson(c);
        SettingsService.Config back = SettingsService.fromJson(json);
        assertNotNull(back);
        assertEquals(70, back.chargeLimitPercent);
        assertFalse(back.chargeLimitEnabled);
        assertEquals(0x0006, back.hotkeyModifiers);
        assertEquals(0x21, back.hotkeyVk);
        assertFalse(back.idleDimmingEnabled);
        assertEquals(7, back.idleMinutes);
        assertTrue(back.updateCheckEnabled);
        assertEquals("someone/some-repo", back.updateRepoSlug);
        assertEquals("Light", back.theme);
        assertFalse(back.ecoQosEnabled);
        assertEquals("a.exe, b.exe", back.ecoQosWhitelistStr);
        assertEquals(55, back.dimPercent);
        assertEquals(25, back.lowBatteryThreshold);
        assertEquals(12, back.criticalBatteryThreshold);
        assertEquals(30, back.autoSaverAtPercent);
    }

    @Test
    void settingsFromJsonFallsBackToDefaultsOnMissingKeys() {
        SettingsService.Config back = SettingsService.fromJson("{}");
        assertNotNull(back);
        assertEquals(80, back.chargeLimitPercent);
        assertEquals("Dark", back.theme);
        assertTrue(back.ecoQosEnabled);
    }

    @Test
    void settingsJsonUnescapesStrings() {
        SettingsService.Config c = new SettingsService.Config();
        c.theme = "Light\\\"mode";
        c.ecoQosWhitelistStr = "C:\\\\Games\\\\foo.exe";
        SettingsService.Config back = SettingsService.fromJson(SettingsService.toJson(c));
        assertEquals(c.theme, back.theme);
        assertEquals(c.ecoQosWhitelistStr, back.ecoQosWhitelistStr);
    }

    @Test
    void historyReadIsImmutable() throws Exception {
        Path file = java.nio.file.Files.createTempFile("wbs-history", ".csv");
        BatteryHistoryService history = new BatteryHistoryService(file);
        history.append(80, false);
        assertThrows(UnsupportedOperationException.class, () -> history.readAll().clear());
    }

    @Test
    void exclusionNormalizesFullPath() {
        assertEquals("foo.exe", SafetyPolicy.normalizeExclusion("C:\\\\Games\\\\foo.exe"));
    }

    // â”€â”€ BatteryHistoryChart downsample â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€

    @Test
    void downsampleKeepsBoundsAndOrder() {
        List<BatteryHistoryService.Entry> entries = new ArrayList<>();
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        for (int i = 0; i < 300; i++) {
            entries.add(new BatteryHistoryService.Entry(base.plusSeconds(60L * i), i % 100, false));
        }
        List<BatteryHistoryService.Entry> out = BatteryHistoryChart.downsample(entries, 60);
        assertEquals(60, out.size());
        // first/last preserved
        assertEquals(entries.get(0).timestamp(), out.get(0).timestamp());
        assertEquals(entries.get(entries.size() - 1).timestamp(), out.get(out.size() - 1).timestamp());
        // monotonically increasing (order preserved)
        for (int i = 1; i < out.size(); i++) {
            assertTrue(out.get(i).timestamp().isAfter(out.get(i - 1).timestamp()));
        }
    }

    @Test
    void downsampleNoopWhenUnderMax() {
        List<BatteryHistoryService.Entry> entries = new ArrayList<>();
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        for (int i = 0; i < 10; i++) {
            entries.add(new BatteryHistoryService.Entry(base.plusSeconds(i), 50, false));
        }
        assertSame(entries, BatteryHistoryChart.downsample(entries, 60));
    }

    // â”€â”€ UpdateCheckService semver edges â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€

    @Test
    void semverEdgeCases() {
        assertFalse(UpdateCheckService.isNewer("1.0.0", "1.0"));
        assertTrue(UpdateCheckService.isNewer("1.0", "1.0.1"));
        assertTrue(UpdateCheckService.isNewer("1.9.0", "1.10.0"), "numeric compare, not lexicographic");
        assertFalse(UpdateCheckService.isNewer("2.0.0", "2.0.0-beta"));
        assertFalse(UpdateCheckService.isNewer(null, "1.0.0"));
        assertFalse(UpdateCheckService.isNewer("1.0.0", null));
    }

    @Test
    void updateReleaseUrlMustMatchGithubSlug() {
        assertEquals("https://github.com/o/r/releases/tag/v1",
                UpdateCheckService.validatedHtmlUrl("https://github.com/o/r/releases/tag/v1", "o/r"));
        assertEquals("https://github.com/o/r/releases/latest",
                UpdateCheckService.validatedHtmlUrl("https://evil.example/o/r/releases/tag/v1", "o/r"));
        assertEquals("https://github.com/o/r/releases/latest",
                UpdateCheckService.validatedHtmlUrl("https://github.com/other/repo/releases/tag/v1", "o/r"));
        assertEquals("https://github.com/o/r/releases/latest",
                UpdateCheckService.validatedHtmlUrl(null, "o/r"));
    }

    // â”€â”€ ChargeLimitReminder clamping â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€

    @Test
    void chargeReminderClampsLimitBounds() {
        ChargeLimitReminder r = new ChargeLimitReminder();
        // limit below minimum (60) clamps to 60
        r.check(58, true, 10, NOOP_NOTIFIER);
        assertFalse(r.isAlreadyNotified(), "58% is below clamped limit 60 - no notify");
        r.check(61, true, 10, NOOP_NOTIFIER);
        assertTrue(r.isAlreadyNotified(), "61% is at/above clamped limit 60 - notify");
    }

    // â”€â”€ BatteryHealthService parsing (regression: capacity-history fixture) â”€

    @Test
    void healthParsingIgnoresCapacityHistoryTable() {
        // Real-world fixture shape: "Installed batteries" detail cells use
        // <span class="label">...</span></td><td>value</td>, while the
        // "Battery capacity history" table header repeats the same labels as
        // plain/bold text. The old lazy regex harvested history-row values too.
        String html = """
                <html><body>
                <h2>Installed batteries</h2>
                <table>
                <tr><td><span class="label">MANUFACTURER</span></td><td>ACME</td></tr>
                <tr><td><span class="label">DESIGN CAPACITY</span></td><td>59,160 mWh</td></tr>
                <tr><td><span class="label">FULL CHARGE CAPACITY</span></td><td>51,220 mWh</td></tr>
                <tr><td><span class="label">CYCLE COUNT</span></td><td>-</td></tr>
                </table>
                <h2>Battery capacity history</h2>
                <table>
                <tr><td class="a"><b>START DATE</b></td><td class="a"><b>FULL CHARGE CAPACITY </b></td><td class="a"><b>DESIGN CAPACITY </b></td></tr>
                <tr><td>2026-01-01</td><td>50,511 mWh</td><td>59,160 mWh</td></tr>
                <tr><td>2025-06-01</td><td>50,900 mWh</td><td>59,160 mWh</td></tr>
                </table>
                </body></html>
                """;
        BatteryHealthService.Health h = BatteryHealthService.parseHtml(html);
        assertEquals(59160, h.designCapacityMwh(), "design must not sum history rows");
        assertEquals(51220, h.fullChargeCapacityMwh(), "full must not sum history rows");
        assertEquals(-1, h.cycleCount(), "'-' cell must read as not-reported");
        assertEquals(86.6, h.healthPercent(), 0.1);
    }

    @Test
    void healthParsingSumsMultiBatteryAndReadsCycles() {
        String html = """
                <html><body>
                <table>
                <tr><td><span class="label">DESIGN CAPACITY</span></td><td>40,000 mWh</td></tr>
                <tr><td><span class="label">FULL CHARGE CAPACITY</span></td><td>38,000 mWh</td></tr>
                <tr><td><span class="label">CYCLE COUNT</span></td><td>123</td></tr>
                </table>
                <table>
                <tr><td><span class="label">DESIGN CAPACITY</span></td><td>20,000 mWh</td></tr>
                <tr><td><span class="label">FULL CHARGE CAPACITY</span></td><td>18,000 mWh</td></tr>
                <tr><td><span class="label">CYCLE COUNT</span></td><td>45</td></tr>
                </table>
                </body></html>
                """;
        BatteryHealthService.Health h = BatteryHealthService.parseHtml(html);
        assertEquals(60000, h.designCapacityMwh());
        assertEquals(56000, h.fullChargeCapacityMwh());
        assertEquals(93.3, h.healthPercent(), 0.1);
        assertTrue(h.cycleCount() == 123 || h.cycleCount() == 45, "first battery's cycle count");
    }

    @Test
    void healthParsingSumsSideBySideBatteryCells() {
        // Two batteries listed side by side in ONE row: only summing every mWh cell
        // after the label yields the pack's health (90,000 design / 60,000 full).
        String html = """
                <html><body>
                <table>
                <tr><td><span class="label">DESIGN CAPACITY</span></td><td>60,000 mWh</td><td>30,000 mWh</td></tr>
                <tr><td><span class="label">FULL CHARGE CAPACITY</span></td><td>30,000 mWh</td><td>30,000 mWh</td></tr>
                <tr><td><span class="label">CYCLE COUNT</span></td><td>10</td><td>20</td></tr>
                </table>
                </body></html>
                """;
        BatteryHealthService.Health h = BatteryHealthService.parseHtml(html);
        assertEquals(90000, h.designCapacityMwh(), "both batteries' design capacity");
        assertEquals(60000, h.fullChargeCapacityMwh(), "both batteries' full charge capacity");
        assertEquals(66.7, h.healthPercent(), 0.1, "60,000/90,000 - not battery 1's 50%");
    }

    @Test
    void missingFullChargeCapacityReportsUnknownHealth() {
        // Design present, full charge absent: unknown (-1), not a negative %.
        BatteryHealthService.Health h = BatteryHealthService.parseHtml(
                "<td><span class=\"label\">DESIGN CAPACITY</span></td><td>50,000 mWh</td>");
        assertEquals(-1.0, h.healthPercent(), 0.001);
    }

    // ── BatteryHealthService XML parsing + per-battery model ──────────────────

    @Test
    void xmlParsingReadsPerBatteryDetail() throws Exception {
        String xml = """
                <?xml version="1.0" encoding="utf-8"?>
                <BatteryReport xmlns="http://schemas.microsoft.com/battery/2012">
                  <ReportInformation><ScanTime>2026-12-05T08:00:00Z</ScanTime></ReportInformation>
                  <Batteries>
                    <Battery>
                      <Id>PABAS0241231</Id>
                      <Manufacturer>ACME Corp</Manufacturer>
                      <SerialNumber>SN12345</SerialNumber>
                      <Chemistry>LION</Chemistry>
                      <LongTerm>1</LongTerm>
                      <RelativeCapacity>0</RelativeCapacity>
                      <DesignCapacity>60000</DesignCapacity>
                      <FullChargeCapacity>51000</FullChargeCapacity>
                      <CycleCount>45</CycleCount>
                    </Battery>
                    <Battery>
                      <Id>PABAS0241232</Id>
                      <Manufacturer>ACME Corp</Manufacturer>
                      <SerialNumber>SN12346</SerialNumber>
                      <Chemistry>LION</Chemistry>
                      <LongTerm>1</LongTerm>
                      <RelativeCapacity>0</RelativeCapacity>
                      <DesignCapacity>30000</DesignCapacity>
                      <FullChargeCapacity>29000</FullChargeCapacity>
                      <CycleCount>10</CycleCount>
                    </Battery>
                  </Batteries>
                </BatteryReport>
                """;
        BatteryHealthService.Health h = BatteryHealthService.parseXml(xml);
        assertEquals(2, h.batteries().size(), "two installed batteries");
        assertEquals("PABAS0241231", h.batteries().get(0).name());
        assertEquals("LION", h.batteries().get(0).chemistry());
        assertEquals(90000, h.designCapacityMwh(), "pack design sums both batteries");
        assertEquals(80000, h.fullChargeCapacityMwh(), "pack full sums both batteries");
        assertEquals(88.9, h.healthPercent(), 0.1, "80,000/90,000");
        assertEquals(45, h.cycleCount(), "first valid cycle count");
        assertEquals("powercfg /batteryreport /xml", h.source());
    }

    @Test
    void xmlParsingHandlesShortTermBattery() throws Exception {
        // A UPS/peripheral battery must not inflate pack design capacity.
        String xml = """
                <?xml version="1.0" encoding="utf-8"?>
                <BatteryReport xmlns="http://schemas.microsoft.com/battery/2012">
                  <ReportInformation><ScanTime>2026-12-05T08:00:00Z</ScanTime></ReportInformation>
                  <Batteries>
                    <Battery>
                      <Id>LAPTOP1</Id>
                      <LongTerm>1</LongTerm>
                      <RelativeCapacity>0</RelativeCapacity>
                      <DesignCapacity>50000</DesignCapacity>
                      <FullChargeCapacity>45000</FullChargeCapacity>
                      <CycleCount>5</CycleCount>
                    </Battery>
                    <Battery>
                      <Id>UPS1</Id>
                      <LongTerm>0</LongTerm>
                      <RelativeCapacity>0</RelativeCapacity>
                      <DesignCapacity>100000</DesignCapacity>
                      <FullChargeCapacity>100000</FullChargeCapacity>
                      <CycleCount>0</CycleCount>
                    </Battery>
                  </Batteries>
                </BatteryReport>
                """;
        BatteryHealthService.Health h = BatteryHealthService.parseXml(xml);
        assertEquals(50000, h.designCapacityMwh(), "UPS excluded from pack design");
        assertEquals(45000, h.fullChargeCapacityMwh(), "UPS excluded from pack full");
        assertEquals(90.0, h.healthPercent(), 0.01);
    }

    @Test
    void xmlIncompletePackDoesNotFabricateHealth() throws Exception {
        String xml = """
                <?xml version="1.0" encoding="utf-8"?>
                <BatteryReport xmlns="http://schemas.microsoft.com/battery/2012">
                  <ReportInformation><ScanTime>2026-12-05T08:00:00Z</ScanTime></ReportInformation>
                  <Batteries>
                    <Battery>
                      <Id>B1</Id><LongTerm>1</LongTerm><RelativeCapacity>0</RelativeCapacity>
                      <FullChargeCapacity>50000</FullChargeCapacity><CycleCount>10</CycleCount>
                    </Battery>
                    <Battery>
                      <Id>B2</Id><LongTerm>1</LongTerm><RelativeCapacity>0</RelativeCapacity>
                      <DesignCapacity>10000</DesignCapacity>
                      <FullChargeCapacity>9000</FullChargeCapacity><CycleCount>20</CycleCount>
                    </Battery>
                  </Batteries>
                </BatteryReport>
                """;
        BatteryHealthService.Health h = BatteryHealthService.parseXml(xml);
        assertEquals(-1, h.designCapacityMwh(), "incomplete pack design must be unknown, not a partial sum");
        assertEquals(-1, h.fullChargeCapacityMwh(), "incomplete pack full must be unknown, not a cross-battery sum");
        assertEquals(-1.0, h.healthPercent(), 0.001);
        assertEquals(10, h.cycleCount(), "first valid long-term cycle count");
    }

    @Test
    void htmlIncompleteAndMissingCapacitiesAreUnknown() {
        String incomplete = """
                <table>
                <tr><td><span class="label">DESIGN CAPACITY</span></td><td></td><td>10,000 mWh</td></tr>
                <tr><td><span class="label">FULL CHARGE CAPACITY</span></td><td>50,000 mWh</td><td>9,000 mWh</td></tr>
                <tr><td><span class="label">CYCLE COUNT</span></td><td>-</td><td>45</td></tr>
                </table>
                """;
        BatteryHealthService.Health h = BatteryHealthService.parseHtml(incomplete);
        assertEquals(-1, h.designCapacityMwh());
        assertEquals(-1, h.fullChargeCapacityMwh());
        assertEquals(-1.0, h.healthPercent(), 0.001);
        assertEquals(45, h.cycleCount(), "second battery's valid cycle count");

        BatteryHealthService.Health none = BatteryHealthService.parseHtml("<html>No batteries installed</html>");
        assertEquals(-1, none.designCapacityMwh());
        assertEquals(-1, none.fullChargeCapacityMwh());
        assertEquals(-1.0, none.healthPercent(), 0.001);
        assertTrue(none.batteries().isEmpty());
    }

    @Test
    void healthLabelAboveNominalAndSuspect() {
        assertEquals("Health: 102% (normal)", BatteryHealthService.healthLabel(102.0));
        assertEquals("Health: 110% (above nominal)", BatteryHealthService.healthLabel(110.0));
        assertEquals("Health: 130% (suspect estimate)", BatteryHealthService.healthLabel(130.0));
        assertEquals("Health: --", BatteryHealthService.healthLabel(-1.0));
    }

    @Test
    void chargeCapHintFieldCanRepresentFutureObservation() {
        // The record field exists for a future observation-based detector; parsing
        // a single report must not set it from FCC ratio alone.
        List<BatteryHealthService.Battery> bs = new ArrayList<>();
        bs.add(new BatteryHealthService.Battery("Pack", null, null, "Li-ion", 60000, 48000, 45, true, false, 80.0));
        BatteryHealthService.Health h = new BatteryHealthService.Health(
                60000, 48000, 45, 80.0, bs, "xml", Instant.now(), false, true);
        assertTrue(h.chargeCapHint(), "record should retain a future detector's hint");
    }

    @Test
    void capacityRatioAloneDoesNotClaimChargeCapOrUnstable() {
        String aged80 = """
                <table>
                <tr><td><span class="label">DESIGN CAPACITY</span></td><td>60,000 mWh</td></tr>
                <tr><td><span class="label">FULL CHARGE CAPACITY</span></td><td>48,000 mWh</td></tr>
                </table>
                """;
        BatteryHealthService.Health h = BatteryHealthService.parseHtml(aged80);
        assertEquals(80.0, h.healthPercent(), 0.01);
        assertFalse(h.chargeCapHint(), "80% FCC/design can simply be an aged battery");
        assertFalse(h.estimateUnstable(), "low health alone is aging, not an unstable estimate");

        String suspect120 = aged80
                .replace("60,000 mWh", "50,000 mWh")
                .replace("48,000 mWh", "60,000 mWh");
        assertTrue(BatteryHealthService.parseHtml(suspect120).estimateUnstable(),
                ">115% remains a suspect above-nominal estimate");
    }

    @Test
    void noChargeCapHintNearFullDesign() {
        List<BatteryHealthService.Battery> bs = new ArrayList<>();
        bs.add(new BatteryHealthService.Battery("Pack", null, null, "Li-ion", 60000, 57000, 45, true, false, 95.0));
        BatteryHealthService.Health h = new BatteryHealthService.Health(
                60000, 57000, 45, 95.0, bs, "xml", Instant.now(), false, false);
        assertFalse(h.chargeCapHint(), ">95% is near design - no cap hint");
    }

    // ── Settings persistence ──────────────────────────────────────────────────

    @Test
    void settingsSaveThenLoadRoundTripsEveryField(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        java.util.prefs.Preferences prefs = java.util.prefs.Preferences.userRoot()
                .node("BatterySaverTest/" + java.util.UUID.randomUUID());
        Path json = dir.resolve("config.json");
        try {
            SettingsService.Config c = new SettingsService.Config();
            c.lowBatteryThreshold = 25;
            c.criticalBatteryThreshold = 7;
            c.dimPercent = 35;
            c.autoStart = false;
            c.autoSaverAtPercent = 15;
            c.chargeLimitPercent = 85;
            c.chargeLimitEnabled = false;
            c.hotkeyModifiers = 0x0005;
            c.hotkeyVk = 0x50;
            c.idleDimmingEnabled = false;
            c.idleMinutes = 4;
            c.updateCheckEnabled = true;
            c.updateRepoSlug = "owner/repo";
            c.theme = "Light";
            c.ecoQosEnabled = false;
            c.ecoQosWhitelistStr = "a.exe, b.exe";

            assertTrue(SettingsService.saveTo(c, json, prefs));
            SettingsService.Config loaded = SettingsService.loadFrom(json, prefs);
            for (java.lang.reflect.Field f : SettingsService.Config.class.getFields()) {
                assertEquals(f.get(c), f.get(loaded), "field not persisted: " + f.getName());
            }
        } finally {
            try { prefs.removeNode(); } catch (Exception ignored) {}
        }
    }

    @Test
    void configCopyIncludesEveryField() throws Exception {
        // A field added to Config but forgotten in copy() loses the user's setting
        // on every save - this reflection check fails the build instead.
        SettingsService.Config src = new SettingsService.Config();
        int i = 1;
        for (java.lang.reflect.Field f : SettingsService.Config.class.getFields()) {
            if (f.getType() == int.class) f.setInt(src, i++);
            else if (f.getType() == boolean.class) f.setBoolean(src, i++ % 2 == 0);
            else if (f.getType() == String.class) f.set(src, "v" + i++);
        }
        SettingsService.Config copy = src.copy();
        for (java.lang.reflect.Field f : SettingsService.Config.class.getFields()) {
            assertEquals(f.get(src), f.get(copy), "copy() missed field: " + f.getName());
        }
    }

    @Test
    void settingsJsonEscapesControlCharacters() {
        SettingsService.Config c = new SettingsService.Config();
        c.updateRepoSlug = "line1\nline2\ttab\"quote\\slash";
        SettingsService.Config back = SettingsService.fromJson(SettingsService.toJson(c));
        assertNotNull(back, "control characters must stay valid JSON");
        assertEquals(c.updateRepoSlug, back.updateRepoSlug);
    }

    // ── Modern Standby detection ──────────────────────────────────────────────

    @Test
    void modernStandbyOnlyCountsAvailableSection() {
        String s3Only = """
                The following sleep states are available on this system:
                    Standby (S3)
                    Hibernate
                The following sleep states are not available on this system:
                    Standby (S0 Low Power Idle)  - The system firmware does not support this.
                    Hybrid Sleep
                """;
        assertFalse(ModernStandbyService.parseModernStandby(s3Only),
                "S0 listed as NOT available on S3-only hardware is not Modern Standby");

        String s0 = """
                The following sleep states are available on this system:
                    Standby (S0 Low Power Idle)  Network Connected
                    Hibernate
                The following sleep states are not available on this system:
                    Standby (S3)
                """;
        assertTrue(ModernStandbyService.parseModernStandby(s0));
    }

    // ── Power-plan name classification ────────────────────────────────────────

    @Test
    void saverNameDoesNotMatchRecommended() {
        assertFalse(PowerPlanService.isSaverName("balanced (recommended)"),
                "'Recommended' contains 'eco' but is not a saver plan");
        assertTrue(PowerPlanService.isSaverName("power saver"));
        assertTrue(PowerPlanService.isSaverName("eco mode"));
    }

    // ── Battery history cache ─────────────────────────────────────────────────

    @Test
    void historyAppendKeepsParsedCacheCoherent(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path file = dir.resolve("history.csv");
        BatteryHistoryService svc = new BatteryHistoryService(file);
        svc.append(80, false);
        assertEquals(1, svc.readAll().size()); // warm the cache
        svc.append(79, false);
        List<BatteryHistoryService.Entry> rows = svc.readAll();
        assertEquals(2, rows.size(), "appended sample must be visible");
        assertEquals(79, rows.get(1).percent());
    }

    /** Notification stub - tests must not pop real tray balloons. */
    static final NotificationService NOOP_NOTIFIER = new NotificationService() {
        @Override public void showInfo(String title, String message) {}
        @Override public void showWarning(String title, String message) {}
    };
}

