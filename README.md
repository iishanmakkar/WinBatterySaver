# Pacekiln for Windows

Pacekiln is a local battery and diagnostics utility for Windows 10 and 11 x64. It shares its name with [Pacekiln for macOS](https://github.com/iishanmakkar/mac-app).

Hardware-specific controls are capability-gated. Pacekiln reports when Windows or an OEM exposes a supported interface. It does not claim universal firmware charge limits, fan curves, GPU switching, undervolting, or per-app wattage where Windows cannot provide them.

![Pacekiln Status tab](docs/screenshots/wbs-status.png)

## Features

- Status shows charge, AC state, and the active power-saving options.
- Health reads the Windows battery report on request. Capacity, cycle count, and brightness control depend on the hardware and its drivers.
- Processes ranks recent CPU usage. Background EcoQoS can be disabled and individual apps excluded in Settings. The fullscreen guard suspends background throttling during detected games and presentations.
- Inspection reads local device and battery-history data and exports a text report.
- Settings controls startup, the global hotkey, idle dimming, charge reminders and automatic power saving. A charge reminder prompts you to unplug.
- The tray menu and global hotkey keep controls accessible while the window is hidden.

## Get the app

The [releases page](https://github.com/iishanmakkar/WinBatterySaver/releases) lists published builds. Older releases use the WindowsBatterySaver name. Check the version, signature and checksum for the file you download.

Current source builds produce a Pacekiln EXE installer, MSI installer, and portable ZIP. To use the ZIP, extract the whole Pacekiln directory into a writable location and launch Pacekiln.exe. Keep its runtime and app directories alongside the executable. The portable ZIP ships a `portable.flag`, so it stores its config next to the exe and disables autostart. Legacy identifiers (`BatterySaver` data folder, `WindowsBatterySaver` autostart value) are kept for upgrade continuity.

## Build and test

Use Windows x64 with a JDK 21 toolchain (or JDK 25; Gradle release target is 21). WiX is required for generating installers. The application image bundles its own runtime.

```powershell
.\gradlew.bat clean build jpackageAppImage
.\build\jpackage-image\Pacekiln\Pacekiln.exe --screenshot docs\screenshots
```

The signed release build stages its installers, ZIP, and SHA256SUMS.txt in `build/dist`. See [signing](docs/signing.md), [manual release checks](docs/QA_CHECKLIST.md), and [privacy](docs/PRIVACY.md).

## License

[MIT](LICENSE)
