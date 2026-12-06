package com.batterysaver.service;

import com.batterysaver.util.SystemCommands;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.concurrent.TimeUnit;

/**
 * Brightness control via WMI (WmiMonitorBrightnessMethods) through PowerShell.
 * Cross-OEM: uses standard WMI, not OEM drivers. Fails gracefully with
 * UnsupportedOperationException and 3s timeout to avoid EDR hangs.
 */
public class BrightnessService {
    private static final int TIMEOUT_SECONDS = 3;

    public int getBrightness() throws UnsupportedOperationException {
        // Query current brightness via WMI
        String script = "Get-CimInstance -Namespace root/wmi -ClassName WmiMonitorBrightness | Select-Object -ExpandProperty CurrentBrightness";
        String out = runPowerShell(script);
        if (out == null || out.isBlank()) {
            throw new UnsupportedOperationException("Brightness control unsupported on this display (no WMI data)");
        }
        try {
            // Output may be multiline; take first numeric line
            for (String line : out.split("\\R")) {
                line = line.trim();
                if (line.matches("\\d+")) {
                    int v = Integer.parseInt(line);
                    if (v >= 0 && v <= 100) return v;
                }
            }
            throw new NumberFormatException("no numeric line");
        } catch (NumberFormatException e) {
            throw new UnsupportedOperationException("Brightness parse failed: " + out);
        }
    }

    public void setBrightness(int percent) throws UnsupportedOperationException {
        if (percent < 0 || percent > 100) throw new IllegalArgumentException("percent 0-100");
        // Use WmiMonitorBrightnessMethods.WmiSetBrightness(1, percent) with 1s timeout.
        // The CIM ReturnValue MUST be checked: a rejected change is not an exception,
        // so the old script printed OK even when the display refused the brightness.
        // Locale.ROOT: %d under e.g. ar-EG would emit Arabic-Indic digits and the
        // PowerShell script would silently fail the WMI call.
        String script = String.format(java.util.Locale.ROOT,
                "$m = Get-CimInstance -Namespace root/wmi -ClassName WmiMonitorBrightnessMethods; " +
                "if ($m) { try { $r = Invoke-CimMethod -InputObject $m -MethodName WmiSetBrightness " +
                "-Arguments @{ Timeout=1; Brightness=%d } -ErrorAction Stop; " +
                "if ($r.ReturnValue -eq 0) { Write-Output OK } else { Write-Output ('FAIL:' + $r.ReturnValue) } } " +
                "catch { Write-Output FAIL } } else { Write-Output NO_WMI }",
                percent);
        String out = runPowerShell(script);
        if (out == null) {
            throw new UnsupportedOperationException("Brightness control unsupported (PowerShell timed out or blocked by EDR)");
        }
        if (!"OK".equalsIgnoreCase(out)) {
            throw new UnsupportedOperationException("Brightness change was not accepted by the display: " + out);
        }
    }

    private String runPowerShell(String script) {
        try {
            ProcessBuilder pb = SystemCommands.builder(
                    "powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            StringBuilder sb = new StringBuilder();
            // Drain on a daemon thread so the timeout can actually fire
            Thread reader = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line).append("\n");
                } catch (Exception ignored) {}
            }, "brightness-io");
            reader.setDaemon(true);
            reader.start();
            boolean finished = p.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                p.waitFor(1, TimeUnit.SECONDS);
                return null; // treat as unsupported, not hang
            }
            reader.join(300);
            // Non-zero exit -> unsupported (e.g. WMI disabled, corporate policy)
            if (p.exitValue() != 0 && sb.length() == 0) return null;
            return sb.toString().trim();
        } catch (Exception e) {
            // EDR may block spawn; fail to unsupported
            System.err.println("BrightnessService PowerShell failed: " + e.getMessage());
            return null;
        }
    }
}
