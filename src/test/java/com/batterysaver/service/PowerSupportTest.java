package com.batterysaver.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pure logic of the new power-support pieces: ownership journal, power events, OEM parsing. */
class PowerSupportTest {

    // ------------------------------------------------ PowerOwnershipJournal

    @Test
    void journalRoundTripsPlanAndClears(@TempDir Path dir) {
        PowerOwnershipJournal.setFileForTest(dir.resolve("journal.properties"));
        try {
            PowerOwnershipJournal.recordPlan("prev-guid", "applied-guid");
            PowerOwnershipJournal.Snapshot s = PowerOwnershipJournal.read();
            assertEquals("prev-guid", s.planPrevious());
            assertEquals("applied-guid", s.planApplied());
            assertFalse(s.hasBrightness());

            PowerOwnershipJournal.clearPlan();
            PowerOwnershipJournal.Snapshot after = PowerOwnershipJournal.read();
            assertFalse(after.hasPlan(), "plan entry must be gone");
            assertTrue(after.isEmpty(), "empty journal is deleted, read back as empty");
        } finally {
            PowerOwnershipJournal.setFileForTest(null);
        }
    }

    @Test
    void journalKeepsBrightnessWhenPlanIsClearedAndViceVersa(@TempDir Path dir) {
        PowerOwnershipJournal.setFileForTest(dir.resolve("journal.properties"));
        try {
            PowerOwnershipJournal.recordPlan("p", "a");
            PowerOwnershipJournal.recordBrightness(90, 40);
            PowerOwnershipJournal.clearPlan();
            PowerOwnershipJournal.Snapshot s = PowerOwnershipJournal.read();
            assertFalse(s.hasPlan());
            assertEquals(90, s.brightnessPrevious());
            assertEquals(40, s.brightnessApplied());

            PowerOwnershipJournal.clearBrightness();
            assertTrue(PowerOwnershipJournal.read().isEmpty());
        } finally {
            PowerOwnershipJournal.setFileForTest(null);
        }
    }

    @Test
    void journalKeepsEarliestPreviousBrightness(@TempDir Path dir) {
        PowerOwnershipJournal.setFileForTest(dir.resolve("journal.properties"));
        try {
            PowerOwnershipJournal.recordBrightness(100, 40); // power saver
            PowerOwnershipJournal.recordBrightness(40, 20);  // idle dim on top
            PowerOwnershipJournal.Snapshot s = PowerOwnershipJournal.read();
            assertEquals(100, s.brightnessPrevious(), "baseline must stay the pre-app value");
            assertEquals(20, s.brightnessApplied(), "applied follows the latest write");
        } finally {
            PowerOwnershipJournal.setFileForTest(null);
        }
    }

    // ------------------------------------------------ PowerEventsService

    @Test
    void powerEventGuidsMapToEvents() {
        assertEquals(PowerEventsService.PowerEvent.AC_OR_BATTERY,
                PowerEventsService.eventForGuid("5D3E9A59-E9D5-4B00-A6BD-FF34FF516548"));
        assertEquals(PowerEventsService.PowerEvent.BATTERY_PERCENT,
                PowerEventsService.eventForGuid("a7ad8041-b45a-4cae-87a3-eecbb468a9e1"));
        assertEquals(PowerEventsService.PowerEvent.DISPLAY_STATE,
                PowerEventsService.eventForGuid("2b84c20e-ad23-4ddf-93db-05ffbd7efca5"));
        assertEquals(PowerEventsService.PowerEvent.BATTERY_SAVER,
                PowerEventsService.eventForGuid("E00958C0-C213-4ACE-AC77-FECCED2EEEA5"));
        assertNull(PowerEventsService.eventForGuid("00000000-0000-0000-0000-000000000000"));
        assertNull(PowerEventsService.eventForGuid(null));
    }

    // ------------------------------------------------ OemChargeControlService

    @Test
    void oemParserReadsFirstNonBlankVendorEntry() {
        List<String> lines = List.of(
                "HP|Battery Health Manager|Maximize my battery health Off",
                "HP|Adaptive Battery Extender|Enable");
        assertEquals("Battery Health Manager: Maximize my battery health Off",
                OemChargeControlService.firstValue(lines, "HP"));
        assertNull(OemChargeControlService.firstValue(lines, "DELL"));
        assertNull(OemChargeControlService.firstValue(List.of("HP|name|null"), "HP"));
        assertNull(OemChargeControlService.firstValue(null, "HP"));
    }
}
