package com.batterysaver.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;

class WindowsInspectionTest {
    @TempDir Path temp;

    @Test void comparesOnlyMatchingVolumesAndShowsObservedBuildChange() throws Exception {
        Path baseline = temp.resolve("inspection.properties");
        var now = java.time.Instant.now();
        WindowsInspection.compareInspection(baseline, "A", 0, "123.1", now);
        String measured = WindowsInspection.compareInspection(baseline, "A", 1048576, "123.2", now.plusSeconds(60));
        assertTrue(measured.contains("+1.0 MiB"));
        assertTrue(measured.contains("123.1 to 123.2"));
        assertFalse(WindowsInspection.compareInspection(baseline, "B", 0, "456", now).contains("MiB"));
    }

    @Test void exportsMeasuredValuesAndQualifiesUnobservedTime() throws Exception {
        Path csv = temp.resolve("history.csv");
        Files.writeString(csv, "2026-01-01T22:00:00Z,80,0\n2026-01-02T06:00:00Z,75,0\n");
        String text = WindowsInspection.report(new BatteryHistoryService(csv));
        assertTrue(text.contains("80% to 75% over 8 whole hours"));
        assertTrue(text.contains("Pacekiln Java heap used: "));
        assertTrue(text.contains("Application volume available / total: "));
    }

    @Test void pluggedInEndpointExcludesGap() throws Exception {
        Path csv = temp.resolve("history.csv");
        Files.writeString(csv, "2026-01-01T22:00:00Z,80,1\n2026-01-02T06:00:00Z,75,0\n");
        assertTrue(WindowsInspection.report(new BatteryHistoryService(csv)).contains("No qualifying"));
    }

    @Test void capabilityReportNeverInventsHardwareSupport() {
        var report = WindowsHardwareCapabilities.format(new WindowsHardwareCapabilities.Snapshot(
                "ASUS", "Test", "Unavailable", "OEM firmware-dependent"));
        assertTrue(report.contains("Energy Meter: Unavailable"));
        assertTrue(report.contains("Charge control: OEM firmware-dependent"));
    }

    @Test void energyMeterProbeIsHonestAndBounded() {
        String status = WindowsInspection.energyMeterStatus();
        assertTrue(status.startsWith("available") || status.startsWith("unavailable"));
    }
}
