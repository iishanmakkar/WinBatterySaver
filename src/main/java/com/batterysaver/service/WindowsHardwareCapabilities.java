package com.batterysaver.service;

import com.sun.jna.platform.win32.Advapi32Util;
import com.sun.jna.platform.win32.WinReg;

/** Read-only hardware identity and feature-capability summary. */
public final class WindowsHardwareCapabilities {
    public record Snapshot(String manufacturer, String model, String energyMeter, String chargeControl) {}

    private WindowsHardwareCapabilities() {}

    public static Snapshot read() {
        return new Snapshot(
                registryString("HARDWARE\\DESCRIPTION\\System\\BIOS", "SystemManufacturer"),
                registryString("HARDWARE\\DESCRIPTION\\System\\BIOS", "SystemProductName"),
                energyMeterDescription(),
                // Detection only: reads documented vendor BIOS classes / registry
                // mirrors; it never writes a charge threshold.
                OemChargeControlService.detect(false).summary());
    }

    static String format(Snapshot s) {
        return "Manufacturer: " + s.manufacturer() + "\nModel: " + s.model()
                + "\nEnergy Meter: " + s.energyMeter()
                + "\nCharge control: " + s.chargeControl();
    }

    private static String registryString(String key, String value) {
        try {
            String result = Advapi32Util.registryGetStringValue(WinReg.HKEY_LOCAL_MACHINE, key, value);
            return result == null || result.isBlank() ? "Unavailable" : result.trim();
        } catch (RuntimeException | LinkageError unavailable) {
            return "Unavailable";
        }
    }

    private static String energyMeterDescription() {
        // Counter availability varies by firmware and CPU. Do not infer watts
        // from the Windows build. The UI labels this as a capability probe.
        return "Hardware-dependent; no watt estimate available until Windows exposes counters";
    }
}
