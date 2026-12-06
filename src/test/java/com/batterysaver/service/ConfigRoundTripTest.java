package com.batterysaver.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Focused tests for SettingsService's JSON mapping.
 *
 * <p>Safety: nothing here touches the user's real config.json or the
 * registry-backed Preferences store. Only the pure in-memory methods
 * ({@code toJson}/{@code fromJson}) and the path-injected overloads
 * ({@code loadFrom}/{@code saveTo}) with a JUnit {@code @TempDir} path and a
 * {@code null} Preferences argument are exercised.</p>
 *
 * <p>Deliberately skipped because they would mutate real user state:
 * {@code SettingsService.load()}/{@code save()} (they use the real config path
 * and user Preferences) and any {@code loadFrom}/{@code saveTo} call with a
 * non-null Preferences (on Windows, Preferences writes to the registry).</p>
 */
public class ConfigRoundTripTest {

    /** Compare every public Config field - a field added later is covered automatically. */
    private static void assertAllFieldsEqual(SettingsService.Config expected, SettingsService.Config actual,
                                             String message) throws Exception {
        for (Field f : SettingsService.Config.class.getFields()) {
            assertEquals(f.get(expected), f.get(actual), message + " (field: " + f.getName() + ")");
        }
    }

    /** Every field set to a non-default value that is inside its supported range, so clamping is a no-op. */
    private static SettingsService.Config nonDefaultConfig() {
        SettingsService.Config c = new SettingsService.Config();
        c.lowBatteryThreshold = 25;
        c.criticalBatteryThreshold = 12;
        c.dimPercent = 55;
        c.autoStart = false;
        c.autoSaverAtPercent = 30;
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
        return c;
    }

    @Test
    void jsonRoundTripPreservesEveryField() throws Exception {
        SettingsService.Config c = nonDefaultConfig();

        SettingsService.Config back = SettingsService.fromJson(SettingsService.toJson(c));

        assertNotNull(back);
        assertAllFieldsEqual(c, back, "field not preserved by JSON round-trip");
    }

    @Test
    void missingFieldsUseConfigDefaults() throws Exception {
        SettingsService.Config back = SettingsService.fromJson("{}");

        assertNotNull(back);
        assertAllFieldsEqual(new SettingsService.Config(), back, "missing key did not fall back to default");
        // Named spot checks so a default change is obvious in the failure message.
        assertEquals(80, back.chargeLimitPercent);
        assertEquals("Dark", back.theme);
        assertTrue(back.ecoQosEnabled);
    }

    @Test
    void unknownExtraFieldsAreIgnored() {
        SettingsService.Config c = SettingsService.fromJson(
                "{\"lowBatteryThreshold\": 30, \"futureOption\": true, \"nested\": {\"a\": [1, 2]}, \"theme\": \"Light\"}");

        assertNotNull(c);
        assertEquals(30, c.lowBatteryThreshold);
        assertEquals("Light", c.theme);
        // Everything else stays at its default.
        assertEquals(80, c.chargeLimitPercent);
        assertTrue(c.ecoQosEnabled);
    }

    @Test
    void intFieldsAreClampedToSupportedRanges() {
        // chargeLimitPercent: 60-100
        assertEquals(60, SettingsService.fromJson("{\"chargeLimitPercent\": 5}").chargeLimitPercent);
        assertEquals(100, SettingsService.fromJson("{\"chargeLimitPercent\": 500}").chargeLimitPercent);
        assertEquals(60, SettingsService.fromJson("{\"chargeLimitPercent\": 60}").chargeLimitPercent);
        assertEquals(100, SettingsService.fromJson("{\"chargeLimitPercent\": 100}").chargeLimitPercent);

        // autoSaverAtPercent: 0-60
        assertEquals(0, SettingsService.fromJson("{\"autoSaverAtPercent\": -3}").autoSaverAtPercent);
        assertEquals(60, SettingsService.fromJson("{\"autoSaverAtPercent\": 99}").autoSaverAtPercent);

        // idleMinutes: 1-60
        assertEquals(1, SettingsService.fromJson("{\"idleMinutes\": 0}").idleMinutes);
        assertEquals(60, SettingsService.fromJson("{\"idleMinutes\": 999}").idleMinutes);

        // dimPercent: 0-100
        assertEquals(0, SettingsService.fromJson("{\"dimPercent\": -10}").dimPercent);
        assertEquals(100, SettingsService.fromJson("{\"dimPercent\": 101}").dimPercent);

        // lowBatteryThreshold: 0-100
        assertEquals(0, SettingsService.fromJson("{\"lowBatteryThreshold\": -5}").lowBatteryThreshold);
        assertEquals(100, SettingsService.fromJson("{\"lowBatteryThreshold\": 200}").lowBatteryThreshold);
    }

    @Test
    void criticalThresholdNeverExceedsLowThreshold() {
        SettingsService.Config c = SettingsService.fromJson(
                "{\"lowBatteryThreshold\": 15, \"criticalBatteryThreshold\": 40}");
        assertNotNull(c);
        assertEquals(15, c.lowBatteryThreshold);
        assertEquals(15, c.criticalBatteryThreshold, "critical must be pulled down to low");

        SettingsService.Config d = SettingsService.fromJson(
                "{\"lowBatteryThreshold\": 30, \"criticalBatteryThreshold\": 5}");
        assertNotNull(d);
        assertEquals(5, d.criticalBatteryThreshold, "a critical below low is left alone");
    }

    @Test
    void hotkeyValuesAreClampedAndBareKeysResetToDefault() {
        SettingsService.Config over = SettingsService.fromJson(
                "{\"hotkeyModifiers\": 99, \"hotkeyVk\": 400}");
        assertNotNull(over);
        assertEquals(15, over.hotkeyModifiers);
        assertEquals(255, over.hotkeyVk);

        // No modifiers or no key would fire while typing anywhere -> reset to Ctrl+Alt+B.
        SettingsService.Config noMods = SettingsService.fromJson(
                "{\"hotkeyModifiers\": 0, \"hotkeyVk\": 65}");
        assertNotNull(noMods);
        assertEquals(0x0003, noMods.hotkeyModifiers);
        assertEquals(0x42, noMods.hotkeyVk);

        SettingsService.Config noKey = SettingsService.fromJson(
                "{\"hotkeyModifiers\": 1, \"hotkeyVk\": 0}");
        assertNotNull(noKey);
        assertEquals(0x0003, noKey.hotkeyModifiers);
        assertEquals(0x42, noKey.hotkeyVk);

        SettingsService.Config valid = SettingsService.fromJson(
                "{\"hotkeyModifiers\": 1, \"hotkeyVk\": 65}");
        assertNotNull(valid);
        assertEquals(1, valid.hotkeyModifiers);
        assertEquals(65, valid.hotkeyVk);
    }

    @Test
    void corruptJsonReturnsNull() {
        assertNull(SettingsService.fromJson(null));
        assertNull(SettingsService.fromJson(""));
        assertNull(SettingsService.fromJson("   "));
        assertNull(SettingsService.fromJson("not json at all"));
        assertNull(SettingsService.fromJson("{\"lowBatteryThreshold\": 30")); // truncated
        assertNull(SettingsService.fromJson("[1, 2, 3]"));                     // not an object
        assertNull(SettingsService.fromJson("{} trailing"));
    }

    @Test
    void corruptJsonFileFallsBackToDefaults(@TempDir Path dir) throws Exception {
        Path json = dir.resolve("config.json");
        Files.writeString(json, "{\"lowBatteryThreshold\": 30");

        // prefs == null is the portable-mode shape: corrupt JSON -> fresh defaults.
        SettingsService.Config cfg = SettingsService.loadFrom(json, null);

        assertNotNull(cfg);
        assertAllFieldsEqual(new SettingsService.Config(), cfg, "corrupt file must fall back to defaults");
    }

    @Test
    void missingJsonFileFallsBackToDefaults(@TempDir Path dir) {
        SettingsService.Config cfg = SettingsService.loadFrom(dir.resolve("does-not-exist.json"), null);

        assertNotNull(cfg);
        assertEquals(20, cfg.lowBatteryThreshold);
        assertEquals(80, cfg.chargeLimitPercent);
    }

    @Test
    void saveToTempFileThenLoadFromRoundTripsEveryField(@TempDir Path dir) throws Exception {
        Path json = dir.resolve("config.json");
        SettingsService.Config c = nonDefaultConfig();

        assertTrue(SettingsService.saveTo(c, json, null), "JSON write should succeed");
        assertTrue(Files.isRegularFile(json), "config file should exist after saveTo");

        SettingsService.Config loaded = SettingsService.loadFrom(json, null);

        assertNotNull(loaded);
        assertAllFieldsEqual(c, loaded, "field not preserved through saveTo/loadFrom");
    }
}
