package com.batterysaver.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * State-machine edge cases for the pure pieces behind WBS's power/brightness
 * state machine: charge-limit reminder hysteresis, the brightness-owner stack,
 * PowerSaverModeService ownership/restore and the BatteryHistoryService parsed-
 * entry cache.
 *
 * <p>Not covered here: MainViewModel's sudden-drop detector and low-battery
 * auto-saver one-shot. Both are inline state in a private poller lambda (private
 * fields with no static/package-private seam), and driving them would need the
 * JavaFX toolkit plus real BatteryStatusService hardware reads. They cannot be
 * exercised deterministically without hardware, so they are skipped rather
 * than tested through reflection.</p>
 *
 * <p>Also not covered: expiry of the 15s BatteryHistoryService cache TTL - it
 * needs a real 15s wall-clock wait. Cache coherence across appends and trims is
 * covered instead.</p>
 */
class StateMachineEdgeTest {

    // ---- ChargeLimitReminder: fire once, re-arm only below the limit ------

    /** Counts notifications; never touches the real tray. */
    static final class CountingNotifier extends NotificationService {
        int infos;
        @Override public void showInfo(String title, String message) { infos++; }
        @Override public void showWarning(String title, String message) {}
    }

    @Test
    void reminderFiresOncePerChargeSession() {
        ChargeLimitReminder r = new ChargeLimitReminder();
        CountingNotifier n = new CountingNotifier();
        r.check(80, true, 80, n);
        assertEquals(1, n.infos);
        r.check(85, true, 80, n); // still charging, still above the limit
        r.check(100, true, 80, n);
        assertEquals(1, n.infos, "one reminder per charge session");
        assertTrue(r.isAlreadyNotified());
    }

    @Test
    void reminderRearmsOnlyAfterDroppingBelowLimit() {
        ChargeLimitReminder r = new ChargeLimitReminder();
        CountingNotifier n = new CountingNotifier();
        r.check(80, true, 80, n);
        assertEquals(1, n.infos);
        r.check(80, true, 80, n); // exactly at the limit: no re-arm
        assertEquals(1, n.infos);
        assertTrue(r.isAlreadyNotified());
        r.check(79, false, 80, n); // within hysteresis: no re-arm
        assertTrue(r.isAlreadyNotified());
        r.check(74, false, 80, n); // 5+ below the limit, even unplugged: re-arm
        assertFalse(r.isAlreadyNotified());
        r.check(80, true, 80, n); // next charge session fires again
        assertEquals(2, n.infos);
    }

    @Test
    void reminderClampsConfiguredLimit() {
        CountingNotifier n = new CountingNotifier();
        ChargeLimitReminder low = new ChargeLimitReminder();
        low.check(59, true, 10, n); // limit clamps up to 60
        assertEquals(0, n.infos);
        low.check(60, true, 10, n);
        assertEquals(1, n.infos);

        ChargeLimitReminder high = new ChargeLimitReminder();
        high.check(99, true, 150, n); // limit clamps down to 100
        assertEquals(1, n.infos);
        high.check(100, true, 150, n);
        assertEquals(2, n.infos);
    }

    @Test
    void reminderIgnoresInvalidPercentAndNonChargingChecks() {
        ChargeLimitReminder r = new ChargeLimitReminder();
        CountingNotifier n = new CountingNotifier();
        r.check(-1, true, 80, n);
        r.check(101, true, 80, n);
        assertEquals(0, n.infos, "impossible readings are ignored");
        r.check(90, false, 80, n); // not charging: no notification, no state change
        assertEquals(0, n.infos);
        assertFalse(r.isAlreadyNotified());
        r.check(90, true, 80, n);
        assertEquals(1, n.infos);
        // An invalid reading must not re-arm an already-fired reminder either.
        r.check(-1, true, 80, n);
        r.check(101, true, 80, n);
        assertTrue(r.isAlreadyNotified());
    }

    @Test
    void reminderResetAllowsAnotherNotification() {
        ChargeLimitReminder r = new ChargeLimitReminder();
        CountingNotifier n = new CountingNotifier();
        r.check(80, true, 80, n);
        r.reset();
        r.check(80, true, 80, n);
        assertEquals(2, n.infos);
    }

    // ---- BrightnessOwnership: ordered layers, exactly one restore --------

    @BeforeEach
    void clearOwnershipStack() {
        BrightnessOwnership.reset();
    }

    @AfterEach
    void leaveOwnershipStackClean() {
        BrightnessOwnership.reset();
    }

    @Test
    void topOwnerRestoresExactlyOnce() {
        long token = BrightnessOwnership.claim("power-saver", 40, 100);
        assertTrue(BrightnessOwnership.isOwned(40));

        BrightnessOwnership.Release first = BrightnessOwnership.release(token);
        assertTrue(first.write());
        assertEquals(100, first.value());
        assertFalse(BrightnessOwnership.isOwned(40));

        BrightnessOwnership.Release second = BrightnessOwnership.release(token);
        assertFalse(second.write(), "a released token must never write again");
        assertEquals(-1, second.value());
    }

    @Test
    void releasingLowerLayerDefersWriteToUpperLayer() {
        long lower = BrightnessOwnership.claim("power-saver", 40, 100);
        long upper = BrightnessOwnership.claim("idle-dim", 20, 40);

        BrightnessOwnership.Release rel = BrightnessOwnership.release(lower);
        assertFalse(rel.write(), "upper layer still owns the display");
        assertEquals(-1, rel.value());

        BrightnessOwnership.Release top = BrightnessOwnership.release(upper);
        assertTrue(top.write());
        assertEquals(100, top.value(), "restore target inherited from the released lower layer");
    }

    @Test
    void threeLayersPropagateTheOriginalRestoreTarget() {
        long a = BrightnessOwnership.claim("a", 50, 100);
        long b = BrightnessOwnership.claim("b", 30, 50);
        long c = BrightnessOwnership.claim("c", 10, 30);

        assertFalse(BrightnessOwnership.release(b).write()); // middle layer: no write
        BrightnessOwnership.Release top = BrightnessOwnership.release(c);
        assertTrue(top.write());
        assertEquals(50, top.value(), "c now restores what b would have restored");

        BrightnessOwnership.Release bottom = BrightnessOwnership.release(a);
        assertTrue(bottom.write());
        assertEquals(100, bottom.value());
    }

    @Test
    void releaseOnlyNeverWrites() {
        long lower = BrightnessOwnership.claim("power-saver", 40, 100);
        long upper = BrightnessOwnership.claim("idle-dim", 20, 40);

        BrightnessOwnership.releaseOnly(upper); // manual-change path
        assertFalse(BrightnessOwnership.isOwned(20));
        BrightnessOwnership.releaseOnly(upper); // double release is a no-op

        BrightnessOwnership.Release rel = BrightnessOwnership.release(lower);
        assertTrue(rel.write());
        assertEquals(100, rel.value());
    }

    @Test
    void invalidAppliedValueClaimsNothing() {
        long tooHigh = BrightnessOwnership.claim("broken", 101, 100);
        assertFalse(BrightnessOwnership.isOwned(101));
        BrightnessOwnership.Release rel = BrightnessOwnership.release(tooHigh);
        assertFalse(rel.write());
        assertEquals(-1, rel.value());

        long negative = BrightnessOwnership.claim(null, -1, 50);
        assertFalse(BrightnessOwnership.isOwned(-1));
        assertFalse(BrightnessOwnership.release(negative).write());
    }

    // ---- PowerSaverModeService: double enable/disable is safe ------------

    static class StubPlans extends PowerPlanService {
        String current = "original";
        int activations;
        @Override public String getActivePlanGuid() { return current; }
        @Override public boolean isPowerSaverGuid(String guid) { return "saver".equals(guid); }
        @Override public String ensureAndActivatePowerSaver() { current = "saver"; return current; }
        @Override public boolean activatePlanVerified(String guid) {
            activations++;
            current = guid;
            return true;
        }
    }

    static class CountingDisplay extends BrightnessService {
        int level = 100;
        int writes;
        @Override public int getBrightness() { return level; }
        @Override public void setBrightness(int percent) { writes++; level = percent; }
    }

    @Test
    void doubleEnableDimsOnceAndDoubleDisableRestoresOnce() {
        StubPlans plans = new StubPlans();
        CountingDisplay display = new CountingDisplay();
        PowerSaverModeService saver = new PowerSaverModeService(plans, display, () -> false);

        assertTrue(saver.enable(40));
        assertEquals(40, display.level);
        assertEquals(1, display.writes);
        assertEquals("saver", plans.current);

        assertTrue(saver.enable(40), "second enable is already satisfied");
        assertEquals(1, display.writes, "no second dim write");
        assertEquals("saver", plans.current);

        saver.disable();
        assertEquals(100, display.level);
        assertEquals(2, display.writes);
        assertEquals("original", plans.current);
        assertEquals(1, plans.activations);

        saver.disable(); // nothing owned any more
        assertEquals(2, display.writes, "restore happens exactly once");
        assertEquals(1, plans.activations);
        assertFalse(saver.hasAppliedChanges());
    }

    @Test
    void disableWithoutEnableIsSafe() {
        StubPlans plans = new StubPlans();
        CountingDisplay display = new CountingDisplay();
        PowerSaverModeService saver = new PowerSaverModeService(plans, display, () -> false);

        saver.disable();
        saver.disable();

        assertEquals(100, display.level);
        assertEquals(0, display.writes);
        assertEquals(0, plans.activations);
        assertEquals("original", plans.current);
        assertFalse(saver.isActive());
    }

    @Test
    void enableNeverBrightensAnAlreadyDimmerDisplay() {
        StubPlans plans = new StubPlans();
        CountingDisplay display = new CountingDisplay();
        PowerSaverModeService saver = new PowerSaverModeService(plans, display, () -> false);

        saver.enable(40);
        saver.enable(60); // 40 is already dimmer than the requested 60
        assertEquals(40, display.level);
        assertEquals(1, display.writes);
    }

    @Test
    void loweringTheTargetReclaimsFromTheOriginalBrightness() {
        StubPlans plans = new StubPlans();
        CountingDisplay display = new CountingDisplay();
        PowerSaverModeService saver = new PowerSaverModeService(plans, display, () -> false);

        saver.enable(40); // 100 -> 40
        saver.enable(20); // release 40 (write 100), then 100 -> 20
        assertEquals(20, display.level);
        assertEquals(3, display.writes);

        saver.disable();
        assertEquals(100, display.level,
                "restore target is the pre-WBS brightness, not the intermediate 40");
        assertEquals(4, display.writes);
    }

    @Test
    void invalidTargetStillOwnsThePlan() {
        StubPlans plans = new StubPlans();
        CountingDisplay display = new CountingDisplay();
        PowerSaverModeService saver = new PowerSaverModeService(plans, display, () -> false);

        assertTrue(saver.enable(-1));
        assertEquals("saver", plans.current);
        assertEquals(100, display.level);
        assertEquals(0, display.writes);
        assertFalse(saver.isBrightnessChanged());
        assertTrue(saver.hasAppliedChanges());

        saver.disable();
        assertEquals("original", plans.current);
    }

    @Test
    void displayAlreadyAtOrBelowTargetIsNotTouched() {
        StubPlans plans = new StubPlans();
        CountingDisplay display = new CountingDisplay();
        display.level = 20;
        PowerSaverModeService saver = new PowerSaverModeService(plans, display, () -> false);

        assertTrue(saver.enable(40));
        assertEquals(0, display.writes);
        assertFalse(saver.isBrightnessChanged());
        assertEquals("saver", plans.current, "plan is still owned");

        saver.disable();
        assertEquals(20, display.level);
        assertEquals("original", plans.current);
    }

    // ---- BatteryHistoryService: parsed-entry cache + drain math ----------

    private static String row(Instant ts, int percent, int ac) {
        return ts + "," + percent + "," + ac;
    }

    private static Path historyFile(Path dir, String... rows) throws IOException {
        Path file = dir.resolve("history.csv");
        List<String> lines = new ArrayList<>();
        lines.add("timestamp,percent,ac");
        lines.addAll(List.of(rows));
        Files.write(file, lines);
        return file;
    }

    @Test
    void appendRejectsOutOfRangePercent(@TempDir Path dir) {
        Path file = dir.resolve("history.csv");
        BatteryHistoryService svc = new BatteryHistoryService(file);
        svc.append(-1, false);
        svc.append(101, true);
        assertFalse(Files.exists(file));
        assertTrue(svc.readAll().isEmpty());
    }

    @Test
    void appendWritesHeaderOnlyForANewFile(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("history.csv");
        BatteryHistoryService svc = new BatteryHistoryService(file);
        svc.append(80, false);
        svc.append(79, true);

        List<String> lines = Files.readAllLines(file);
        assertEquals(3, lines.size());
        assertEquals("timestamp,percent,ac", lines.get(0));
        assertTrue(lines.get(1).endsWith(",80,0"));
        assertTrue(lines.get(2).endsWith(",79,1"));
    }

    @Test
    void parsedCacheIsReusedWithinItsTtl(@TempDir Path dir) {
        Path file = dir.resolve("history.csv");
        BatteryHistoryService svc = new BatteryHistoryService(file);
        svc.append(80, false);
        List<BatteryHistoryService.Entry> first = svc.readAll();
        assertSame(first, svc.readAll(),
                "second read inside the 15s TTL must reuse the parsed list");
    }

    @Test
    void appendAfterExternalWriteInvalidatesCacheInsteadOfExtendingIt(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("history.csv");
        BatteryHistoryService svc = new BatteryHistoryService(file);
        svc.append(80, false);
        assertEquals(1, svc.readAll().size()); // warm the cache

        Files.writeString(file, row(Instant.now(), 70, 0) + System.lineSeparator(),
                StandardOpenOption.APPEND); // changed behind the service's back
        svc.append(79, false); // must notice and drop the stale cache, not extend it

        List<BatteryHistoryService.Entry> rows = svc.readAll();
        assertEquals(3, rows.size(), "external row must not stay hidden behind a stale cache");
        assertEquals(70, rows.get(1).percent());
        assertEquals(79, rows.get(2).percent());
    }

    @Test
    void drainedInLastHourSumsBatteryDropsAndSkipsAcSamples(@TempDir Path dir) throws IOException {
        Instant now = Instant.now();
        Path file = historyFile(dir,
                row(now.minus(50, ChronoUnit.MINUTES), 80, 0),
                row(now.minus(40, ChronoUnit.MINUTES), 78, 0),
                row(now.minus(30, ChronoUnit.MINUTES), 70, 1), // charging: excluded
                row(now.minus(10, ChronoUnit.MINUTES), 77, 0),
                row(now.minus(5, ChronoUnit.MINUTES), 75, 0));
        // 80->78 = 2 and 77->75 = 2; the AC pairs are skipped.
        assertEquals(4, new BatteryHistoryService(file).drainedInLastHour());
    }

    @Test
    void drainedInLastHourReturnsMinusOneWhenNoPairIsInWindow(@TempDir Path dir) throws IOException {
        Instant now = Instant.now();
        Path file = historyFile(dir,
                row(now.minus(2, ChronoUnit.HOURS), 90, 0),
                row(now.minus(90, ChronoUnit.MINUTES), 85, 0),
                row(now.minus(10, ChronoUnit.MINUTES), 70, 0));
        assertEquals(-1, new BatteryHistoryService(file).drainedInLastHour(),
                "no consecutive pair lies fully inside the last hour");
    }

    @Test
    void drainedInLastHourStillFindsPairsInManuallyReorderedFile(@TempDir Path dir) throws IOException {
        Instant now = Instant.now();
        Path file = historyFile(dir, // out of order: falls back to the full scan
                row(now.minus(5, ChronoUnit.MINUTES), 75, 0),
                row(now.minus(30, ChronoUnit.MINUTES), 80, 0),
                row(now.minus(20, ChronoUnit.MINUTES), 70, 0));
        assertEquals(10, new BatteryHistoryService(file).drainedInLastHour());
    }

    @Test
    void trimDropsOldRowsAndInvalidatesCache(@TempDir Path dir) throws IOException {
        Instant now = Instant.now();
        Path file = historyFile(dir,
                row(now.minus(40, ChronoUnit.DAYS), 50, 0),
                row(now.minus(1, ChronoUnit.HOURS), 70, 0),
                "garbage-row");
        BatteryHistoryService svc = new BatteryHistoryService(file);
        assertEquals(2, svc.readAll().size()); // old + recent; garbage skipped

        svc.trimTo30Days();

        List<String> lines = Files.readAllLines(file);
        assertEquals(2, lines.size(), "header + recent row");
        assertEquals("timestamp,percent,ac", lines.get(0));
        assertTrue(lines.get(1).contains(",70,"));
        assertEquals(1, svc.readAll().size(), "cache must not resurrect trimmed rows");
    }

    @Test
    void trimWithNothingToDropKeepsTheParsedCache(@TempDir Path dir) throws IOException {
        Instant now = Instant.now();
        Path file = historyFile(dir, row(now.minus(1, ChronoUnit.HOURS), 70, 0));
        BatteryHistoryService svc = new BatteryHistoryService(file);
        List<BatteryHistoryService.Entry> warm = svc.readAll();
        svc.trimTo30Days();
        assertSame(warm, svc.readAll(), "a no-op trim must not force a re-parse");
    }

    @Test
    void readAllAcceptsNumericAndBooleanAcFlags(@TempDir Path dir) throws IOException {
        Instant t = Instant.now();
        Path file = historyFile(dir,
                t + ",80,0",
                t + ",81,1",
                t + ",82,true",
                t + ",83,false",
                t + ",84,maybe", // invalid flag
                t + ",101,0",    // invalid percent
                "junk");
        List<BatteryHistoryService.Entry> rows = new BatteryHistoryService(file).readAll();
        assertEquals(4, rows.size());
        assertFalse(rows.get(0).onAC());
        assertTrue(rows.get(1).onAC());
        assertTrue(rows.get(2).onAC());
        assertFalse(rows.get(3).onAC());
    }
}
