# Architecture

WinBatterySaver (branded **Pacekiln**) is a Java 21 + JavaFX desktop tray app that
reads battery/power state and applies **reversible** Windows power-saving changes.
Entry chain: `Launcher.main` → `Main.main` → `Main extends Application`.

## Layer diagram

```
Launcher.main
  └─ Main.main ── JVM restore hook, SingleInstanceGuard.acquire()
       └─ Main extends javafx.application.Application   (bootstrap + wiring + shutdown)
            ├─ view.ExpandedView ─────┐
            ├─ view.TrayManager ──────┤  (both observe the same VM)
            └─ view.WindowCoordinator │
                                      ▼
                         viewmodel.MainViewModel   (JavaFX properties, poll loop,
                                      │             config transactions, auto-policy)
                                      ▼
        service.*  (power plan, brightness, EcoQoS, battery, history, hotkey,
                    settings, startup, notifications, diagnostics)
                                      │
                                      ▼
        interop.* (JNA bindings to Win32/PowrProf/Shell32)   util.* (pure helpers)
```

## Packages (`com.batterysaver`)

| Package | Responsibility |
|---|---|
| root (`Main`, `Launcher`, `ScreenshotMode`) | App lifecycle, service construction, tray/window/hotkey wiring, central shutdown. `ScreenshotMode` (`--preview`) renders the real UI with polling and OS changes disabled. |
| `view` | JavaFX UI: `ExpandedView` (tabs Status/Health/Processes/Inspection/Settings/About), `TrayManager` (AWT tray menu/icon), `WindowCoordinator` (show/hide + remembered position), `BatteryHistoryChart`, `view.shell` custom widgets. |
| `viewmodel` | `MainViewModel`: observable state, 5 s poll orchestration, auto Power Saver / EcoQoS decisions, process-row list, copy-on-write config. No UI nodes. |
| `service` | All behaviour and OS effects: `PowerPlanService`, `PowerSaverModeService`, `BrightnessService`, `BrightnessOwnership`, `IdleDimmingService`, `EcoQosThrottleService`, `SafetyPolicy`, `BatteryStatusService`, `BatteryHistoryService`, `BatteryHealthService`, `ProcessUsageService`, `HotkeyService`, `SettingsService`, `StartupService`, `NotificationService`, `CauseFinderService`, `WakeLockService`, `ModernStandbyService`, `BatteryOptimizerService`, `ChargeLimitReminder`, `UpdateCheckService`, `WindowsInspection`, `WindowsHardwareCapabilities`, `SleepStudyService`. |
| `interop` | JNA interfaces/structures only: `Kernel32Ext`, `User32Ext`, `PowrProfExt`, `Shell32Ext`, `SystemPowerStatus`, `PowerThrottlingState`, `LastInputInfo`. |
| `util` | Pure/near-pure helpers: policy/throttle inputs (`ExeName`, `ProcessTree`, `VisibleWindows`, `GamingGuard`), `PortableMode`, `SingleInstanceGuard`, `AppExe`, `ElevationUtil`, `IconUtil`, `SystemCommands`. |
| `model`, `constants` | `Battery` snapshot model; `AppConstants` (version is `1.0.3`, the single source). |

## Threading model

| Thread | Owner | Work |
|---|---|---|
| **FX Application Thread** | JavaFX | All UI/property access. Background work publishes through `Platform.runLater`. |
| `vm-poller` (5 s) | `MainViewModel` | Battery snapshot read, power-plan query, auto-saver, EcoQoS auto start/stop, sudden-drop detection; dirty-checked publish to FX. |
| `battery-poller` (5 s) | `BatteryStatusService` | `GetSystemPowerStatus` → static volatile `Battery`; readers never call the OS. |
| `history-poller` (30 s) | `Main` | Throttled `history.csv` append, charge-limit reminder, low/critical battery toasts. |
| `focus-poller` (5 s) | `Main` | Watches `focus-me.flag` written by a second instance → `showExpanded` on FX. |
| `ecoqos-scan` (5 s fixed delay) | `EcoQosThrottleService` | Process scan, throttle/un-throttle, restore. |
| `idle-dim-poller` (5 s) | `IdleDimmingService` | Idle detection via `GetLastInputInfo`, dim/restore. |
| `cpu-sampler` (15 s) | `ProcessUsageService` | Per-process CPU deltas, 60 s ring buffer. |
| `hotkey-pump` | `HotkeyService` | Hidden native window + `GetMessage` loop. `WM_HOTKEY` hands off via `Platform.runLater`; the window is created, destroyed and cleaned on this thread only. |
| **AWT EDT** | `TrayManager`, `NotificationService` | All `SystemTray`/`TrayIcon` mutation. `TrayManager` snapshots FX properties on the FX thread and applies them on the EDT. |
| One-shot pools | `Main`, `MainViewModel` | `apply-settings` (single-thread, generation-guarded), `ecoqos-toggle` (single-thread), `toggle-power-saver` thread, `standby-init`, `history-seed`, `autostart-heal`, child-process output drain threads. |

## Where global system state is owned and restored

| State | Owner (snapshot fields) | Restore path |
|---|---|---|
| Active power plan | `PowerSaverModeService` (`previousPlan`/`appliedPlan`) via `PowerPlanService` | `disable()` → `activatePlanVerified(previousPlan)`; `Main.shutdownServices()` → `powerSaver.disable()`; JVM hook → `instancePowerSaver.disable()`. |
| Screen brightness | `PowerSaverModeService` and `IdleDimmingService`, layered through the static `BrightnessOwnership` stack (opaque token per layer) | Each owner releases its token. A layer writes only if it is on top **and** the current value still equals what it applied; a manual user change is never overwritten. |
| Per-process EcoQoS | `EcoQosThrottleService`: `currentlyThrottledPids`, `priorStates`, `appliedStates`, `throttledStartTimes` (keyed by PID **and** start instant) | `restoreAll()` on stop/scan; `mergeRestore()` reverts only bits still equal to what was applied. `Main.shutdownServices()` → `stop()`; JVM hook → `instanceEcoQos.stop()`. |
| Autostart | `StartupService` (HKCU `Run` + `StartupApproved\Run`) | Self-healed every launch (`ensureRegistered`), removed when disabled. |
| Single-instance lock | `SingleInstanceGuard` (`%APPDATA%\BatterySaver\.lock` or exe dir) | Released in `shutdownServices()` and before an elevated restart. |

## Data flow for one poll tick

1. `battery-poller` has already refreshed the static `Battery` snapshot (`percent`, AC, charging, flags).
2. `vm-poller` reads that snapshot (no OS call), computes status/time-left/drain (history is cached; one read per tick), checks `GamingGuard`.
3. AC transitions drive the unplug/plug-in auto-saver; sudden-drop detection compares against a rolling baseline.
4. It queries the active plan GUID (`PowerGetActiveScheme` via JNA, `powercfg` fallback), possibly enables Power Saver at low battery, and auto-starts/stops EcoQoS based on `ecoQosEnabledFlag` + **confirmed** battery state, tracking whether the poller or the user owns the running engine.
5. A `publishKey` string suppresses no-op publishes; only on change does `Platform.runLater` set the JavaFX properties.
6. FX listeners update `ExpandedView` bindings and `TrayManager`; the tray snapshot is drained on the EDT; toasts are posted to the EDT by `NotificationService`.
7. Process rows are recomputed only every other tick and only while the window and Processes tab are visible.

## Configuration and persistence

- `SettingsService.Config` is persisted as flat JSON at `PortableMode.getConfigPath()`:
  `%APPDATA%\BatterySaver\config.json`, or `config.json` next to the exe in portable
  mode (`--portable` / `portable.flag`). Loads are clamped to valid ranges; saves write a
  unique temp file then atomically move it into place, and mirror to `Preferences` only in
  installed mode.
- The live config is `volatile` in `MainViewModel`. Writers never mutate it in place:
  `copyConfigForUpdate()` → edit the copy → `commitConfig()` (persist under `configLock`,
  then swap). A failed write keeps the old live config.
- `history.csv` lives beside the config, capped at 30 days.
- Window position and one-time tray-toast flags use `java.util.prefs.Preferences`;
  autostart uses the registry.

## Invariants a contributor must not break

1. **Restore everything on every exit path.** Any OS change has an owning service and a
   restore call in `Main.shutdownServices()` (plus the JVM shutdown hook for hard exits).
   EcoQoS is per-target-process and **outlives the app**, so `stop()` is mandatory.
   `shutdownServices()` is idempotent (`shutdownOnce`) and every call is individually guarded.
2. **Never touch state you do not own.** EcoQoS restores only tracked PIDs and merges
   external bit changes; brightness releases only through `BrightnessOwnership` tokens;
   the power plan restores only the snapshot this instance applied. A user's manual
   change (Task Manager Efficiency Mode, brightness slider, plan switch) wins.
3. **No blocking OS/file work on the FX thread, and no JavaFX property reads off it.**
   `powercfg`, PowerShell/WMI, process scans and CSV I/O run on background threads; the
   poller reads `volatile` mirrors (`ecoQosEnabledFlag`, `config`), never properties, and
   publishes with `Platform.runLater`.
4. **Respect native thread affinity.** AWT tray objects are touched only on the EDT;
   the hotkey window is created, messaged and destroyed only on its pump thread.
5. **Fail safe, never fail open, in throttling.** `SafetyPolicy` throttles only when every
   fact is known and benign (same session, known exe, not foreground/tree, no visible
   window, not protected/excluded); any doubt means *do not throttle*. Pollers catch
   `Throwable` so one error cannot permanently cancel a scheduled task.
