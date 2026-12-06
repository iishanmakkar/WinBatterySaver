# Pages — Pacekiln expanded window (dependency trees)

App = JavaFX `ExpandedView` (single class `src/main/java/com/batterysaver/view/ExpandedView.java`, ~1170 lines) with six tabs. Data comes from `MainViewModel` (JavaFX properties, polled every 5s) and services under `src/main/java/com/batterysaver/service/`.

## Status tab (`createStatusTab`, lines ~193-452)
Deps: `MainViewModel` props (batteryPercent, acOnline, charging, powerSaverOn, ecoQosRunning, throttledCount, drainLabel, timeRemaining, noBattery, acKnown, windowsBatterySaverOn), `BatteryOptimizerService` (apply settings + top-drainer suggestion), `BatteryHistoryService` + `BatteryHistoryChart` (LineChart), 10s drainer Timeline + 60s chart auto-refresh (only while tab visible).
Render order: premium-hero card (header + ring/stats row) → Efficiency Mode card → Recommended battery settings card → Battery History card.

## Health tab (`createHealthTab`, lines ~500-644)
Deps: `MainViewModel` (healthText, healthDetail, standbyNote, healthPercent, healthShort, healthLoading, wakeLockNote), `vm.refreshHealth()`, `vm.refreshWakeLocks()`, `vm.findCauses()` → `summarizeCauses(...)` → `CauseFinderService` (real battery + CPU + wake diagnostics; nothing fabricated), first-selection lazy load of health.

## Processes tab (`createProcessesTab`, lines ~733-789)
Deps: `MainViewModel.ProcessRow` + `ProcessUsageService.getTopCpuProcesses(5)` (60s window, 15s samples). Honest disclaimer: "Estimated impact - Windows does not expose per-app battery draw."

## Inspection tab (`createInspectionTab`, lines ~646-731)
Deps: `WindowsInspection.report(historyService)`, FileChooser export, `SleepStudyService.generate(path, 7)` on explicit click (user-triggered `powercfg /sleepstudy`, real Modern Standby drain/DRIPS, admin may be required). Read-only TextArea.

## Settings tab (`createSettingsTab`, lines ~791-1169)
Deps: `SettingsService.Config` (copied then swapped atomically on Save), `StartupService` (HKCU autostart, real registration state), `PortableMode` (disables autostart), `ElevationUtil` (UAC restart), `UpdateCheckService` (only on explicit click), `SettingsService.hotkeyToString`, `vm.updateEcoQosWhitelist/toggleEcoQos/updateConfig`, `AppExe.currentExePath()`, theme switch swaps Dark/Light stylesheet live.

## About tab (`createAboutTab`)
Static content: identity, version, scope, safety claims, compatibility notes.

## Data-freshness rules the UI must preserve
- Unknown/unavailable values render as "unknown"/"--" (never invented).
- Buttons show ACTUAL engine state, not intent.
- No savings percentage is ever promised; effects "vary by device and workload".
- Process sampling pauses when window hidden/minimized (own-overhead rule).