# Cause Finder — 100% real, nothing fabricated

WBS's **Find what's draining my battery** (`CauseFinderService`, Health tab)
assembles a real report from real sources. **No fake data, no invented numbers,
no placeholders presented as measurements, no "closing it saves X%".** Unknown
is shown as unknown; "CPU% is not power" is stated.

## Every field is real

| Field | Real source |
|---|---|
| `batteryPercent` | `GetSystemPowerStatus`; **-1 = unknown** (`255`); never bogus 0% |
| `onAc` / `acKnown` | `ACLineStatus`; `255` keep-last + `acKnown=false` |
| `charging` | `BatteryFlag&8` / `pct<100+AC` |
| `noBattery` | `BatteryFlag&128`; no-battery desktops work |
| `batterySaverOn` | `SYSTEM_POWER_STATUS.SystemStatusFlag` bit0 (Windows Battery/Energy Saver) |
| `remainingSeconds` | `BatteryLifeTime`; `-1` unknown→omitted; discharge-only; no `time-to-full` |
| `drainedInLastHour` | WBS's **own recorded** `history.csv` real `GetSystemPowerStatus` samples; honest sparse/prorate; nothing invented; `pct<0` skipped; AC filtered |
| `trend` | real samples; `Not enough history yet` honest |
| `topCpu` | real `ProcessHandle.totalCpuDuration()` deltas; normalized; clamped; **own process + kernel idle/system excluded**; averaged; `CPU != power`, labeled |
| `powerRequests` | read-only `powercfg /requests`; `null`/empty honest; needs admin honest; **not fabricated**; WBS never forces release |
| `wakeTimers` | read-only `powercfg /waketimers` |
| `lastWake` | read-only `powercfg /lastwake` |
| `wakeArmedDevices` | read-only `powercfg /devicequery wake_armed` |
| `wakeSections` | parsed real sections; empty honest |
| `modernStandby` | `powercfg /a` real (S0); noted English matching; not damaging |
| `health` | read-only `powercfg /batteryreport` temp + delete; real design/full-charge capacity + cycle count; `null` if unavailable; admin honest; **multi-battery sum**; no fabricated health % |
| `notes` | honest limits |

## What it does NOT claim / NOT auto-run
- **No per-app battery watts.** Windows does not expose per-app battery draw; WBS says so. `CPU% != power`. Top drainer = top **CPU** (real), not proven top wattage. `topDrainerSuggestion` never suggests killing system/self; own process excluded.
- **No fake savings.** No "saves X%", no "drain dropping", no "RAM freed". `Power Saver ON` only if `isActiveReal`; `Brightness lowered` only if `brightnessChanged`. `PROCESS_POWER_THROTTLING_*` honest hints.
- **No fabricated screenshots.** `--screenshot` renders real UI, no power changes, **no sample/fake injected data** (empty/unknown shown honestly). `forPreview` = no polling + no OS + no fake. (Test harness only.)
- **No fabricated diagnostics.** `powercfg /requests` `/waketimers` `/lastwake` `/requestsoverride` `/devicequery` `/sleepstudy` `/energy` `/systemsleepdiagnostics` `/systempowerreport` `/srumutil` `/batteryreport` `/list` `/a`: read-only; `powercfg /energy`+`/sleepstudy`+`/systemsleepdiagnostics`+`/systempowerreport`+`/srumutil` **not auto-generated** (write HTML/XML + slow + admin); `runEnergyReportOnce()` is **user-triggered**, own temp deleted, output not faked; `powercfg /sleepstudy`/`/systemsleepdiagnostics` documented.
- **Deep per-app-power / DPC-ISR / timer-resolution / `PlatformAoAc`** not claimed; needs **Windows Performance Analyzer + ETW + SRUM + SleepStudy**, not this app. Honest.

## Real features overall (no fake)
EcoQoS safe background throttling + `IGNORE_TIMER_RESOLUTION` (restorable); Power Saver + restore; dim + restore; idle-dim; auto-saver + restore; `powercfg` GUID; **`SetThreadExecutionState(ES_CONTINUOUS)`, no keep-awake**; battery/energy-saver status; no-battery + unknown-AC; battery health + cycles + real drain + sudden-drop + top CPU; `powercfg /batteryreport` read-only; read-only wake diagnostics; Modern Standby; safe restoration; `noBattery`; **own process not shown as drain**; no self-keep-awake. 

`docs/BATTERY_SOLUTIONS.md`, `docs/GAMING_AND_KERNEL_SAFETY.md`, `docs/WINDOWS_COMPATIBILITY.md`, `docs/PRIVACY.md`.
