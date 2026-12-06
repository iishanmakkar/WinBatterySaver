# Pacekiln for Windows

Pacekiln is a local battery and diagnostics utility for Windows 10 and 11 x64. It shares its name with [Pacekiln for macOS](https://github.com/iishanmakkar/mac-app).

Hardware-specific controls are capability-gated. Pacekiln reports when Windows or an OEM exposes a supported interface. It does not claim universal firmware charge limits, fan curves, GPU switching, undervolting, or per-app wattage where Windows cannot provide them.

![Pacekiln Status tab](docs/screenshots/wbs-status.png)

## Features

- Status shows charge, AC state, and the active power-saving options. The battery ring, AC state and Windows Energy Saver state update from Windows power events, with polling kept as a safety net.
- Health reads the Windows battery report on request. Capacity, cycle count, and brightness control depend on the hardware and its drivers.
- Processes ranks recent CPU usage. Background EcoQoS can be disabled and individual apps excluded in Settings. The fullscreen guard suspends background throttling during detected games and presentations.
- Inspection reads local device and battery-history data and exports a text report, including detected OEM charge-control support (detection only - it never writes hardware settings).
- Settings controls startup, the global hotkey, idle dimming, charge reminders and automatic power saving. A charge reminder prompts you to unplug.
- The tray menu and global hotkey keep controls accessible while the window is hidden.

Changes to the power plan and brightness are journaled before they are applied and reconciled at the next launch, so a crash or forced kill does not strand the machine on Power Saver or a dimmed screen.

## Install

Get the latest build from the [releases page](https://github.com/iishanmakkar/WinBatterySaver/releases).

| Package | Use it when |
|---|---|
| **MSI** (recommended) | Normal install. Installs to `C:\Program Files\Pacekiln`, adds a Start Menu shortcut and an uninstall entry. Requires administrator approval. |
| **EXE installer** | Same install with a setup wizard. |
| **Portable ZIP** | No install. Extract the whole folder to a writable location and run `Pacekiln.exe`; keep `app\` and `runtime\` next to it. It ships `portable.flag`, so config stays next to the exe and autostart is disabled. |

On Windows 11 with **Smart App Control** turned on, unsigned `.exe` launchers can be blocked outright. Use the **MSI** in that case - Windows Installer is a Microsoft-signed component and processes it normally.

The publisher certificate is currently self-signed, so SmartScreen may warn with an "Unknown publisher" prompt. If you trust the source, choose "More info" then "Run anyway". A CA-backed certificate is planned; see [signing](docs/signing.md).

Verify a download before running it:

```powershell
Get-FileHash .\Pacekiln-1.0.4.msi -Algorithm SHA256
Get-AuthenticodeSignature .\Pacekiln-1.0.4.msi | Format-List Status, SignerCertificate
```

Compare the hash with `SHA256SUMS.txt` on the release. Legacy identifiers (`BatterySaver` data folder, `WindowsBatterySaver` autostart value) are kept for upgrade continuity.

## Build and test

Use Windows x64 with a JDK 21 toolchain. Installers additionally need [WiX Toolset 3.14](https://github.com/wixtoolset/wix3/releases) on `PATH` (or in the `WIX` environment variable).

```powershell
.\gradlew.bat test
.\gradlew.bat releaseBundle
```

`releaseBundle` stages the signed EXE installer, MSI, portable ZIP and `SHA256SUMS.txt` in `build\dist`. For a quick run without installers:

```powershell
.\gradlew.bat clean build jpackageAppImage
.\build\jpackage-image\Pacekiln\Pacekiln.exe --screenshot docs\screenshots
```

See [architecture](docs/ARCHITECTURE.md), [troubleshooting](docs/TROUBLESHOOTING.md), [manual QA matrix](docs/MANUAL_QA_MATRIX.md), [signing](docs/signing.md) and [privacy](docs/PRIVACY.md).

## License

[MIT](LICENSE)
