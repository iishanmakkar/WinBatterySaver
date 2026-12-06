# Windows compatibility and graceful degradation

Pacekiln targets **Windows 10 + Windows 11**, **x64** (Server user sessions may
work but are not tested), **no OEM drivers, no vendor SDK, no cloud**. It uses only
**documented Win32 user-mode APIs + `powercfg` + standard WMI**, with **graceful
degradation** everywhere. A feature that a given machine/Windows build doesn't
support simply **no-ops safely**; nothing breaks, nothing is damaged, nothing
is forced. Verified against Microsoft Learn/SDK docs.

## Minimum OS (per API, WBS still runs if a feature is absent)

| Feature | Min Windows | On older / unsupported |
|---|---|---|
| App (Java 21 + JavaFX + JNA) | Windows 10 | runs; per-feature no-op |
| `SetThreadExecutionState` (WBS never keeps awake) | **XP** | safe no-op |
| `GetSystemPowerStatus` battery | always | `pct=-1`, `acKnown=false`, `noBattery`, no damage |
| `SetProcessInformation` (EcoQoS) | **Win10 1709+** (the API exists on Win8, but execution-speed throttling needs 1709+) | returns false → **not applied**; no effect |
| `GetProcessInformation(ProcessPowerThrottling)` | **Win10 1709+** (`PROCESS_QUERY_LIMITED_INFORMATION`) | snapshot skipped; restore `ControlMask=0` reset |
| `PROCESS_POWER_THROTTLING_EXECUTION_SPEED` (EcoQoS; pre-Win11 LowQoS) | **Win10 1709+**; full **Win11** | no-op; Power Saver + brightness still work |
| `PROCESS_POWER_THROTTLING_IGNORE_TIMER_RESOLUTION` | **Win11** | **falls back to execution-speed-only**; no-op on older; safe restoration |
| `PROCESS_POWER_THROTTLING` system-managed reset `ControlMask=0` | Win8+ | best-effort restore; nothing left changed |
| `SHQueryUserNotificationState` gaming guard | **Vista+** | `UNKNOWN` → not gaming; combined with own fullscreen check; never assume |
| `PowerGetActiveScheme` + `powercfg` | `powercfg` always; JNA powrprof | `powercfg /getactivescheme` fallback; both `catch` |
| `PowerSetActiveScheme` via `powercfg /setactive` (Power Saver) | always (not admin) | `powercfg` blocked → **no change**; `Power Saver` built-in GUID `a1841308-…`; `BALANCED` `381b4222-…`; **no-op safe** |
| Power Saver scheme fallback | always | Pacekiln activates an existing saver-named scheme or the built-in saver GUID; it never duplicates or deletes schemes |
| `powercfg /batteryreport` battery health | always; **may need admin** | graceful `unavailable` / `elevation required`; own temp deleted; **read-only** |
| `powercfg /requests` `/waketimers` `/lastwake` `/requestsoverride` `/devicequery` `/sleepstudy` `/energy` `/systemsleepdiagnostics` `/systempowerreport` `/srumutil` `/list` `/a` `/hibernate` | always; **may need admin** | **read-only**; SleepStudy can be exported on explicit user click; no automatic report generation |
| WMI `WmiMonitorBrightness` + `WmiMonitorBrightnessMethods.WmiSetBrightness` | always on supported displays | `UnsupportedOperationException`; brightness **unchanged**; **nothing restored that wasn't set**; not OEM/gamma; restore saved |
| `SetThreadExecutionState` `ES_CONTINUOUS` clear | XP+ | safe |
| `RegisterHotKey` global hotkey | always | `register` failure logged; app still runs; `Ctrl+Alt+B`; re-register |
| `HKCU\...\Run` + `StartupApproved` autostart | always (no admin) | best-effort; stale/self-heal; disabled in portable; never `java.exe`; quote-injection rejected; removes own |
| `OpenProcess` + `PROCESS_SET_INFORMATION|PROCESS_QUERY_LIMITED_INFORMATION` + `CloseHandle` | Win8+ | `null`/`INVALID_HANDLE_VALUE` → **skip**; protected/session-0/denied → skip; no damage |
| `ProcessHandle` read + `ProcessIdToSessionId` | always | `catch`; unknown → **not throttled**; `(int)pid` guarded; PID-reuse safe |
| `EnumWindows` visible-window check | always | enumeration failure → scan aborts and nothing is throttled |
| `GetLastInputInfo` idle | always | `GetTickCount64` + `GetTickCount` + 32-bit wrap; safe |
| `GetTickCount` / `GetTickCount64` | XP+ / Vista+ | fallback; wrap-safe |
| `PlatformAoAcOverride` / `DisableUserPresenceQos` / `SUB_*` / `PowerRequest*` / `requestsoverride` / Modern Standby policy | system registry (admin) | **NOT applied by WBS**; documented only; restorable/system-wide; 24H2 caveat |
| `SystemStatusFlag` Battery/Energy Saver | Win10+ | `batterySaverFlag=false` safe |
| `PROCESS_POWER_THROTTLING_*` + QoS `Medium` inactivity | Win11 24H2+ partial | Windows-managed; WBS doesn't edit `PowerThrottling` registry; never throttles foreground |

## `PROCESS_POWER_THROTTLING_STATE` correctness (everywhere)
- 12 bytes (`Version=1`,`ControlMask`,`StateMask`); `ProcessPowerThrottling=4`; `PROCESS_SET_INFORMATION`; `PROCESS_QUERY_LIMITED_INFORMATION` for read.
- `EXECUTION_SPEED` EcoQoS on `Control=State=1`; `IGNORE_TIMER_RESOLUTION=0x4` on Win11; **reset `ControlMask=0,StateMask=0`**; **snapshot prior + restore**; `CloseHandle`; fail-safe. `EcoQosStateStressTest`.
- **Effect** on power depends on **silicon/Windows tuning**; no-op where unsupported; **not damaging**.

## No battery / desktop / hardware variation
- **No-battery (AC-only):** `BatteryFlag&128` `noBatteryFlag`; `pct=-1`; `AC: online`; no low-battery/charge-limit/auto-saver triggers; battery features hidden/degrade; no history for `pct<0`; health `unavailable`. Works.
- **Unknown battery % / AC:** `BatteryLifePercent=255→-1`; `ACLineStatus=255` keep-last + `acKnown=false`; no bogus 0%; `Fully charged` only at `pct=100+AC`; `onBatteryConfirmed` needs `pct>=0`; **no auto-saver on unknown.**
- **Multi-battery:** `BatteryHealthService` sums capacities from every installed battery; the cycle count is the first value Windows reports (not a sum); `GetSystemPowerStatus` is aggregate; `noBattery`.
- **Charging/not-charging:** `BatteryFlag&8`; `pct<100`+AC; `remaining` not shown while charging; `Fully charged` `pct=100`; low/critical on battery only; `SystemStatusFlag`.
- **Remaining time:** `BatteryLifeTime` `-1` unknown→omitted; only `!ac`; no `time-to-full`.
- **AGING / low battery health:** read-only `powercfg /batteryreport`; `noBattery`; no damage; **20-80% reminder**.
- **CPU/GPU:** hybrid-GPU/Optimus untouched; no GPU settings; no P-core/E-core forcing; EcoQoS uses documented scheduling hint; no `SetThreadSelectedCpuSets`; **safe**; no `GameMode` override; no `CONSTRAINED`. 
- **Modern Standby S0 vs S3:** detected (`powercfg /a`); note; no auto `PlatformAoAcOverride`; no legacy S3 WoL. 
- **`noBattery` + `acKnown`.** 

## Display / brightness
- `UnsupportedOperationException`; no WMI → **no brightness change, nothing restored that wasn't set**; HDR/refresh/keyboard/OEM not touched; **dimming skipped while fullscreen gaming**; **restores saved brightness once**. `dimPercent`, `restoreToPercent`, `ESBRIGHTNESS` noted not applied. `GamingGuard`. 

## Privileges / security / corporate
- **No admin required** for core (Power Saver, EcoQoS on user processes, brightness-on-WMI, autostart HKCU, config). **Admin optional** `ElevationUtil`+UAC `ShellExecuteW("runas",<self>)` to widen EcoQoS to elevated apps + `powercfg /requests` + battery report; **session-0 protected services still excluded**; UAC declined → no change; **not a kernel driver**; no `SeDebugPrivilege` requirement; **no bypassing anti-cheat / protected processes**; EDR/`OpenProcess`-blocked → **skip silently** + one-time diagnostic. `SafetyPolicy`. 
- **`powercfg` blocked** → no-op; **PowerShell blocked** → brightness unsupported; **WMI disabled** → no brightness/health; **registry `HKCU` only own keys**; nothing written to `HKLM`; portable mode; `SetThreadExecutionState`. 
- **`powercfg /requests` etc need admin** → honest. **No `PlatformAoAcOverride`/`DisableUserPresenceQos`/`requestsoverride` writes.** 

## Locale / encoding / `powercfg` output
- GUID matching and `powercfg` parsing are locale-independent (`Locale.ROOT`); `.exe` name matching is normalized. Some UI formatting still uses the default locale, and localized `powercfg /a` text is best-effort. Source UTF-8.
- `powercfg /list` **localized names**: **built-in `POWER_SAVER_DEFAULT` GUID `a1841308-…` + `BALANCED` `381b4222-…` + `HIGH_PERFORMANCE` `8c5e7fda-…`** (universal); `PowerGetActiveScheme` binary GUID; **`isPowerSaverGuid` GUID-first**; localized-name `saver/eco` is a **secondary English heuristic** (custom OEM schemes on non-English → falls back to built-in saver GUID + `powercfg`; noted). `Modern Standby` English match + `(S0`; noted. `powercfg` `split("\n")`+`\R`; `redirectErrorStream`; timeouts + `destroyForcibly`; `catch`. `powercfg /setactive` GUID-validated; no shell injection. 

## Kernel / safety on every machine
- **No driver, no kernel, no undocumented `Nt*`, no memory patching, no `TerminateProcess`, no `NtSuspendProcess`, no `SetPriorityClass`, no RAM trimming, no `SetProcessWorkingSetSize`, no `WriteProcessMemory`, no hooks, no `SetThreadExecutionState(ES_SYSTEM_REQUIRED)`, no `ES_DISPLAY_REQUIRED`, no `PowerRequest*`, no `powercfg` policy writes (only `/setactive` for the plan change you requested), no `PlatformAoAcOverride`, no `DisableUserPresenceQos`.**
- Everything reversible, snapshot+restored, fail-safe, minimal own power, no self-listing, no self-keep-awake. 

## Not guaranteed (honest)

OEM firmware controls such as charge caps, fan curves, GPU/MUX switching, undervolting, and vendor performance modes require a model-specific interface. Pacekiln reports standard Windows capabilities and does not write unsupported firmware settings.
- **Measured battery savings / FPS** require real hardware; no fixed %. EcoQoS + `IGNORE_TIMER_RESOLUTION` are documented *hints*; effect varies. 
- `PROCESS_POWER_THROTTLING_IGNORE_TIMER_RESOLUTION` full effect **Win11**; fallback. 
- Built-in Power Saver scheme may be **hidden** on Modern Standby; Pacekiln then no-ops (it never duplicates schemes). **`powercfg /setactive` + `PlatformAoAc` + `Power Saver` may be restricted by enterprise policy / SAC / EDR; no-op safe.**
- Brightness **OEM/WMI** variation; `powercfg /requests` + `powercfg /sleepstudy` + battery report + `WmiSetBrightness` restore vary; admin; no OEM. 
- **Custom OEM power schemes** on non-English may not name-match "saver"; built-in GUID used; noted. **`GUID_*`** stable. 
- **ARM64**: no native ARM64 artifact is shipped (JavaFX has no Windows ARM64 build). The x64 build runs under Windows 11 ARM64 emulation; Windows 10 ARM64 is not targeted.
- **24H2 Modern Standby/Restricted Standby** changes; not auto-edited. 

## Per-laptop checklist
`gradlew test`; `jpackageAppImage`; `--screenshot`; verify `powercfg /list` + `/requests`; `powercfg /batteryreport`; WMI brightness; `noBattery`/`acKnown`; `powercfg /setactive` restore; **measure discharge + fullscreen + anti-cheat**. Nothing here can brick or corrupt Windows.
