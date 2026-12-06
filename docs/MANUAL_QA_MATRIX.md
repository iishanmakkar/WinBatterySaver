# Pacekiln manual QA matrix

Practical, checkable manual tests for a real Windows machine. Each row is one scenario: run it, capture evidence, mark `P`, `F`, `N/A` or `B` (blocked). Use the row ID in bug titles (e.g. `QA-EQ-04: exit leaves PID 1234 throttled`).

## Build under test

| Field | Value |
|---|---|
| Version (About tab) | |
| Artifact (EXE / MSI / portable ZIP) + SHA256 | |
| Tester / date | |
| Windows build (`winver`) | |
| Machine model / display | |
| Battery present? (yes/no) | |

## Environment legs

| Leg | Machine |
|---|---|
| E1 | Windows 10 22H2 x64 laptop, battery, WMI brightness, S3 |
| E2 | Windows 11 23H2/24H2 x64 laptop, battery, WMI brightness, S3 |
| E3 | Windows 11 Modern Standby (S0) laptop |
| E4 | AC-only desktop, no battery |
| E5 | Standard (non-admin) user account on E2 |
| E6 | Portable ZIP extracted to a writable folder |
| E7 | Managed/corporate device that blocks `powercfg` (optional) |

## Before you start

Record a baseline so every row can be reset:

```powershell
$qa = "D:\qa\$(Get-Date -Format yyyyMMdd-HHmm)"
New-Item -ItemType Directory -Force $qa
powercfg /getactivescheme > "$qa\plan-baseline.txt"
powercfg /list           > "$qa\plans.txt"
reg query "HKCU\Software\Microsoft\Windows\CurrentVersion\Run" > "$qa\run-baseline.txt"
Get-CimInstance -Namespace root/wmi -ClassName WmiMonitorBrightness > "$qa\brightness-baseline.txt"
```

Between rows: exit Pacekiln, restore the recorded plan (`powercfg /setactive <baseline GUID>`), set brightness back to 100, and wait for the tray icon to disappear. Store evidence per row in `qa\<ID>\` (screenshot, `powercfg` output, registry export).

Conventions used below:

- **Active plan:** `powercfg /getactivescheme`. Built-in GUIDs: Power Saver `a1841308-3541-4fab-bc81-f71556f20b4a`, Balanced `381b4222-f694-41f0-9685-ff5bb260df2e`.
- **Run entry:** `reg query "HKCU\Software\Microsoft\Windows\CurrentVersion\Run" /v WindowsBatterySaver` (legacy value: `BatterySaver`).
- **Task Manager disable flag:** `reg query "HKCU\Software\Microsoft\Windows\CurrentVersion\Explorer\StartupApproved\Run" /v WindowsBatterySaver`. First byte `0x02` = enabled, `0x03` = disabled (bit 0).
- **Brightness:** `Get-CimInstance -Namespace root/wmi -ClassName WmiMonitorBrightness` → `CurrentBrightness`.
- **Efficiency Mode:** Task Manager → Details → add the `Efficiency mode` column (Win11) or `Power throttling` (Win10); Process Explorer → `Power Throttling` column shows `EcoQoS`.
- **Elevation:** Task Manager → Details → `Elevated` column = Yes/No.
- **Battery report:** `powercfg /batteryreport /output "$env:TEMP\br.html"` (may need admin), then open the HTML.

---

## 1. Install and first run

| ID | Area | Preconditions | Steps | Expected result | Objective verification | P/F |
|---|---|---|---|---|---|---|
| QA-FR-01 | First run | E1/E2; clean profile; no `%APPDATA%\BatterySaver`; app installed | 1) Install 2) Launch from Start Menu 3) Wait 30 s | Window opens with live battery/AC/status within 5 s; tray icon appears; no error dialog; default autostart ON registers the Run entry; data folder created | `(Get-Process Pacekiln).Count`; Run reg query; `Get-ChildItem "$env:APPDATA\BatterySaver" -Force` (expect `.lock`, `history.csv`; `config.json` may not exist until first Save) | ☐ |
| QA-FR-02 | Tray | QA-FR-01 | 1) Click window X 2) Reopen from tray 3) Close again | App keeps running; one-time tray toast only on the first close; window reopens with state and position preserved | Process still alive; second close shows no toast; move window → close → reopen keeps position (Preferences under `HKCU\Software\JavaSoft\Prefs\com\batterysaver`) | ☐ |
| QA-FR-03 | Single instance | QA-FR-01 | Launch the exe again while it is running | Second process exits in ≤2 s; first window is focused in ≤5 s; "Already running - focused existing window" toast | `(Get-Process Pacekiln).Count` = 1; `focus-me.flag` appears briefly in the data folder | ☐ |

## 2. Autostart

| ID | Area | Preconditions | Steps | Expected result | Objective verification | P/F |
|---|---|---|---|---|---|---|
| QA-AS-01 | Run entry | E2; non-portable; app running | Settings → Run at startup ON → Save → query; OFF → Save → query | ON writes `"<exe>" --minimized` as value `WindowsBatterySaver` and clears StartupApproved; OFF removes both | Run reg query; StartupApproved reg query (0x02 enabled / 0x03 disabled) | ☐ |
| QA-AS-02 | Boot launch | QA-AS-01 ON | Reboot (or sign out/in) → log in → wait 30 s | Starts in tray without a window flash; command line contains `--minimized`; tray icon present; history continues | `(Get-CimInstance Win32_Process -Filter "Name='Pacekiln.exe'").CommandLine`; Task Manager → Startup apps shows enabled; no visible window | ☐ |
| QA-AS-03 | Self-heal stale path | Autostart ON; app exited | 1) Set Run value to `"C:\Nowhere\Pacekiln.exe" --minimized` 2) Launch the real exe 3) Wait 10 s | Run value is repaired to the real exe path; exactly one value remains | Run reg query | ☐ |
| QA-AS-04 | Task Manager disable respected | Autostart ON | 1) Disable Pacekiln in Task Manager → Startup apps 2) Launch app manually 3) Query flag 4) Settings toggle OFF then ON 5) Query flag | Self-heal preserves the disable flag; only an explicit Settings ON clears it | StartupApproved first byte (0x03 vs 0x02); Task Manager Startup tab state | ☐ |

## 3. AC plug / unplug

| ID | Area | Preconditions | Steps | Expected result | Objective verification | P/F |
|---|---|---|---|---|---|---|
| QA-AC-01 | AC round trip | E1/E2 on AC; app running; auto-saver 0; Power Saver off | Unplug → wait 10 s → plug in → wait 10 s | UI switches to on-battery then AC within 5 s each; percent/remaining update; no restart; history rows appended; power plan unchanged | UI; `powercfg /getactivescheme`; `Get-Content "$env:APPDATA\BatterySaver\history.csv" -Tail 3` | ☐ |
| QA-AC-02 | Low-battery auto saver | On battery; `autoSaverAtPercent` = 60; battery <60%; dimPercent 40; plan Balanced | Wait one poll (≤30 s); then wait 2 more min | Power Saver plan and dim applied; exactly one toast "Battery at N% - Power Saver enabled automatically…"; no repeat while below threshold; re-arms only after +5% recovery | `powercfg /getactivescheme` = saver GUID; WMI brightness; toast screenshots | ☐ |
| QA-AC-03 | Reconnect after auto saver | QA-AC-02 | Plug in → wait 10 s | App restores the plan/brightness it changed; auto-saver re-armed; an independently selected saver plan is left alone | Active plan GUID; brightness | ☐ |

## 4. Power Saver on/off and restore-on-exit

| ID | Area | Preconditions | Steps | Expected result | Objective verification | P/F |
|---|---|---|---|---|---|---|
| QA-PS-01 | Enable | Balanced plan; brightness 100; WMI-capable display | Click Power Saver ON on Status tab | Plan becomes Power Saver; brightness becomes `dimPercent`; button ON; UI stays responsive (toggle is off the FX thread); no error | `powercfg /getactivescheme` before/after; WMI brightness; UI responds <200 ms | ☐ |
| QA-PS-02 | Disable restores snapshot | QA-PS-01 | Click OFF | Exact original plan GUID restored; brightness restored to 100 only if still at the value the app set; button OFF; no error | `powercfg /getactivescheme` equals baseline; WMI brightness | ☐ |
| QA-PS-03 | Restore on exit | QA-PS-01 | Tray → Exit Pacekiln | Process exits; plan and brightness restored; tray icon gone | After exit: `powercfg /getactivescheme`; brightness; `(Get-Process Pacekiln)` empty | ☐ |
| QA-PS-04 | Forced kill (documented limit) | QA-PS-01 | Task Manager → End task (force) → relaunch app | Plan may remain on Power Saver (no graceful restore on hard kill); after relaunch the UI shows the real ON state within 5 s and OFF switches it back; no crash or corrupt config | `powercfg /getactivescheme`; UI state after relaunch | ☐ |
| QA-PS-05 | Fullscreen game guard | Fullscreen game/video; app running | Press hotkey / click toggle while fullscreen → exit fullscreen | Change is refused with a visible message ("skipped while a fullscreen game or presentation is active"); plan unchanged. A saver already ON when the game starts is temporarily restored and resumed after, only if untouched | Active plan unchanged; message screenshot; log line | ☐ |

## 5. EcoQoS (Efficiency Mode) throttle / unthrottle

| ID | Area | Preconditions | Steps | Expected result | Objective verification | P/F |
|---|---|---|---|---|---|---|
| QA-EQ-01 | Auto engage on battery | E1/E2; EcoQoS setting ON; on battery; Power Saver off | Unplug (or launch on battery) → wait 15 s → open Task Manager Details | App shows engine running and count >0; background apps show Efficiency Mode; foreground and visible-window apps do not | Efficiency mode column On for a background process; Process Explorer Power Throttling = EcoQoS; app count roughly matches | ☐ |
| QA-EQ-02 | Foreground / visible exemption | QA-EQ-01 | Open Notepad → focus → minimize → restore → focus | Focused/visible app is never throttled; minimized is throttled within ~10 s; restored within ~5 s after refocus | Task Manager Efficiency mode for Notepad PID; app count changes | ☐ |
| QA-EQ-03 | Manual OFF restores all | QA-EQ-01 | Note 5 throttled PIDs → click Efficiency Mode OFF → restart app | All PIDs the app throttled are restored; count 0; OFF intent survives restart (if ON returns, record a finding - the toggle is meant to be authoritative) | Task Manager after OFF; config/UI after restart | ☐ |
| QA-EQ-04 | Exit restores all | QA-EQ-01 | Note throttled PIDs → tray Exit | None of those PIDs remain throttled by us after exit; other apps' own throttling untouched | Task Manager after exit | ☐ |
| QA-EQ-05 | Exclusion list | QA-EQ-01 | Settings → excluded apps add `notepad.exe` → Save → open Notepad minimized → wait 10 s | Notepad is never throttled; other background apps still are | Task Manager Notepad Efficiency mode Off | ☐ |
| QA-EQ-06 | Gaming guard | QA-EQ-01 | Start fullscreen game → check background apps → exit game → wait 10 s | On game start all app-applied throttles are released; nothing new is throttled while gaming; re-throttles after exit | Task Manager samples before/during/after | ☐ |
| QA-EQ-07 | Manual ON is authoritative | On AC; saver off; engine auto-paused | 1) Click Efficiency Mode ON 2) Unplug 30 s 3) Replug 30 s | Manual ON runs even on AC; AC transitions do not auto-stop it; UI shows actual running state | Task Manager; app state label | ☐ |
| QA-EQ-08 | Auto-pause on AC | EcoQoS ON; on AC; saver off; no manual toggle since launch | Observe → unplug → replug | Stopped on AC ("Auto-paused (plugged in)…"), starts on battery, stops again on AC; no bogus "ON / 0 throttled" | App card text; Task Manager; active plan unchanged | ☐ |

## 6. Global hotkey

| ID | Area | Preconditions | Steps | Expected result | Objective verification | P/F |
|---|---|---|---|---|---|---|
| QA-HK-01 | Default works while hidden | App in tray; default Ctrl+Alt+B | Press Ctrl+Alt+B twice | Power Saver toggles ON then OFF within ~2 s each; no window opens | `powercfg /getactivescheme` after each press | ☐ |
| QA-HK-02 | Rebind applies live | QA-HK-01 | Settings → capture Ctrl+Shift+F9 → Save → press old combo, then new combo | New combo toggles immediately; old combo does nothing; `config.json` stores the new modifiers/VK | Active plan; `Get-Content "$env:APPDATA\BatterySaver\config.json"` | ☐ |
| QA-HK-03 | Conflict degrades | A combo owned by another app (e.g. Win+Shift+S) | Bind it → Save → press it → check app | App keeps running; no crash; hotkey may simply not fire (RegisterHotKey failure is logged); no duplicate window/tray | Process alive; no crash in Event Viewer; plan unchanged | ☐ |
| QA-HK-04 | Bare key clamped | App exited | Edit `config.json` to `"hotkeyModifiers": 0, "hotkeyVk": 0` → launch | Clamped to Ctrl+Alt+B; no global bare-key registration; UI shows Ctrl+Alt+B | Press `B` in Notepad (types normally); Ctrl+Alt+B toggles; UI label | ☐ |

## 7. Idle dimming

| ID | Area | Preconditions | Steps | Expected result | Objective verification | P/F |
|---|---|---|---|---|---|---|
| QA-ID-01 | Dim and restore | E1/E2; WMI brightness; idle 1 min; dim 30; brightness 100 | No input for >1 min → move mouse | Brightness drops to 30 after threshold; returns to 100 on input | WMI `CurrentBrightness` at each step | ☐ |
| QA-ID-02 | Manual change wins | QA-ID-01 dimmed | Raise brightness with the Windows slider → move mouse | App does not overwrite the manual value; no flicker/oscillation | WMI `CurrentBrightness` stays at the manual value | ☐ |
| QA-ID-03 | Unsupported brightness degrades | External monitor only / no WMI brightness | Leave idle > threshold; observe 2 min | No dim, no hang; unsupported latched once; no repeated `powershell.exe` spawns every cycle | Task Manager shows no recurring powershell; UI responsive | ☐ |
| QA-ID-04 | Settings apply live | App running; idle dim enabled | Disable → Save → enable with a new threshold → Save | Disable restores brightness immediately and stops the service; enable starts without restart; new threshold honored | Brightness; behavior after waiting | ☐ |

## 8. Charge reminder

| ID | Area | Preconditions | Steps | Expected result | Objective verification | P/F |
|---|---|---|---|---|---|---|
| QA-CR-01 | One reminder at limit | Charge limit 80; reminder ON; on AC charging at 78% | Charge past 80% → wait 2 min | Exactly one toast at ≥80% ("consider unplugging…"); no repeats | Toast screenshot; wait 2 more min and confirm silence | ☐ |
| QA-CR-02 | Re-arm below limit | QA-CR-01 fired | Discharge to 79% → plug in → charge to 80% | Second toast fires | Toast screenshot | ☐ |
| QA-CR-03 | Disabled | Reminder OFF | Charge past limit | No toast | Observe crossing | ☐ |

## 9. Sudden battery drop

| ID | Area | Preconditions | Steps | Expected result | Objective verification | P/F |
|---|---|---|---|---|---|---|
| QA-SD-01 | Alert on ≥3% in 5 min | Laptop on battery; window visible; a CPU-heavy task available | Load the machine until the battery drops ≥3% within 5 min | One toast "Sudden battery drop"; message names the top CPU process; drain label shows it until the next poll | `history.csv` or battery report shows the drop in that window; toast screenshot | ☐ |
| QA-SD-02 | Hidden window notifies | Same; app in tray | Repeat QA-SD-01 | Tray balloon appears | Screenshot | ☐ |
| QA-SD-03 | Re-arm | QA-SD-01 fired | Continue another ≥3% drop in a new 5-min window | Second toast fires | Toast screenshot | ☐ |

Mark `N/A` if the machine cannot physically drop 3% in 5 min even under load.

## 10. Sleep / resume

| ID | Area | Preconditions | Steps | Expected result | Objective verification | P/F |
|---|---|---|---|---|---|---|
| QA-SL-01 | S3 sleep/resume | E1/E2; `powercfg /a` lists Standby (S3); Power Saver ON; EcoQoS running | Start → Sleep → resume after 1 min → wait 10 s | App alive; plan still Power Saver; EcoQoS state consistent; counts refresh; no duplicate tray icon/window; dead PIDs pruned | `powercfg /getactivescheme`; Task Manager; `(Get-Process Pacekiln).Count` = 1; one tray icon | ☐ |
| QA-SL-02 | Modern Standby (S0) | E3; `powercfg /a` shows S0 Low Power Idle available | Same as QA-SL-01; open Settings | Same as QA-SL-01; a Modern Standby note is shown; the app does not edit standby settings | `powercfg /a` before/after; note text | ☐ |
| QA-SL-03 | AC change during sleep | On AC; app running | Unplug while asleep (if firmware allows) → resume | UI reflects new AC/battery state within 5 s; auto-saver may engage if below threshold (by design); no crash | UI; active plan | ☐ |

## 11. No-battery desktop

| ID | Area | Preconditions | Steps | Expected result | Objective verification | P/F |
|---|---|---|---|---|---|---|
| QA-NB-01 | UI degradation | E4 desktop | Launch; open Health tab | "No battery detected"; AC online; percent not shown as 0%; no crash; health shows unavailable/elevation required | UI screenshot; no `-1%`; Health message | ☐ |
| QA-NB-02 | No battery-driven side effects | E4 | Use for 10 min | No low/critical/charge-limit/auto-saver toasts; no history rows with negative percent | `history.csv` absent or only valid rows; no toasts | ☐ |
| QA-NB-03 | EcoQoS gating | E4; EcoQoS ON; no manual toggle | Launch → observe count → click ON manually | Engine stays off on AC with no battery (no bogus auto-start); manual ON throttles background apps; OFF restores | App card state; Task Manager | ☐ |

## 12. Privileges and elevation

| ID | Area | Preconditions | Steps | Expected result | Objective verification | P/F |
|---|---|---|---|---|---|---|
| QA-NA-01 | Standard user core | E5; app already installed | Launch; toggle Power Saver; change a setting; toggle autostart | No UAC at launch; plan toggle works; config saves; HKCU autostart works | `whoami /groups` (no high integrity); active plan; config file; Run reg query | ☐ |
| QA-NA-02 | Standard user EcoQoS limits | E5 | On battery; EcoQoS ON; compare with an elevated run | Count may be lower; elevated/system processes are skipped silently; no crash or error spam; one-time diagnostic if every attempt fails | Elevated app (e.g. admin Notepad) stays unthrottled while a normal background app is throttled | ☐ |
| QA-NA-03 | Blocked plan change is visible | E7 (policy blocks `powercfg /setactive`) | Toggle Power Saver | Error shown in UI (or tray toast when hidden); plan unchanged; no crash or retry loop | Active plan unchanged; error screenshot; CPU normal | ☐ |
| QA-NA-04 | Battery health without admin | E5 | Health tab → refresh | Either data or "requires elevated permissions"; never hangs >5 s | Stopwatch; UI message | ☐ |
| QA-AR-01 | Restart as Administrator | E2; running as standard user; admin account available | Settings → Restart as Administrator → accept UAC | Elevated instance starts; old exits; exactly one process; tray/window available; EcoQoS count can rise | Task Manager Elevated = Yes; `(Get-Process Pacekiln).Count` = 1 | ☐ |
| QA-AR-02 | UAC cancel | Same; not elevated | Click restart → cancel UAC | Old instance keeps running; toast "cancelled or unavailable"; no duplicate and no lost lock | Process count 1; window still opens | ☐ |
| QA-AR-03 | Already elevated | App launched elevated | Open the elevation row in Settings | Shows elevated status; button no-ops; no second instance | UI; process count | ☐ |

## 13. Portable mode

| ID | Area | Preconditions | Steps | Expected result | Objective verification | P/F |
|---|---|---|---|---|---|---|
| QA-PM-01 | Portable paths | E6; `portable.flag` present | Run Pacekiln.exe → change a setting → Save | `config.json`, `history.csv`, `.lock` next to the exe; nothing written to `%APPDATA%\BatterySaver`; autostart checkbox disabled with note; no HKCU Run entry; no Java Preferences writes | Directory listing; Run reg query; `Test-Path "$env:APPDATA\BatterySaver"`; prefs reg query before/after | ☐ |
| QA-PM-02 | `--portable` override | E6 without `portable.flag` | Run `Pacekiln.exe --portable` → save a setting | Portable paths used | `config.json` next to the exe | ☐ |
| QA-PM-03 | CWD flag ignored | Installed copy | Put `portable.flag` in a random working folder → launch the installed exe from that CWD | Still uses `%APPDATA%` (flag is honored only next to the exe); no split-brain config | Path shown in the Settings save message | ☐ |
| QA-PM-04 | Read-only folder | Portable folder made read-only for the user | Change a setting → Save | Save fails with a visible error ("Save FAILED - could not write …"); previous settings kept; no crash; app keeps running | UI message; file unchanged; process alive | ☐ |

## 14. Config corruption and bounds

| ID | Area | Preconditions | Steps | Expected result | Objective verification | P/F |
|---|---|---|---|---|---|---|
| QA-CC-01 | Invalid JSON | Installed; app exited; config backed up | Write `{"dimPercent":` (truncated) → launch | App starts; falls back to Preferences (last saved) or defaults if none; no crash or error dialog; next Save rewrites valid JSON | UI values; `Get-Content config.json` after Save | ☐ |
| QA-CC-02 | Empty / garbage file | Same | Empty file → launch; then `not json` → launch | Same fallback; no crash | App launches; UI sane | ☐ |
| QA-CC-03 | Out-of-range values | App exited | Write `dimPercent 999`, `idleMinutes 0`, `chargeLimitPercent 5`, `low 20`/`critical 90`, `hotkey 0/0` → launch → Settings → Save | Clamped: dim ≤100, idle ≥1, charge limit 60, critical ≤ low, hotkey Ctrl+Alt+B; no crash | UI; saved JSON | ☐ |
| QA-CC-04 | Read-only config | Installed | Make `config.json` read-only → change a setting → Save | "Save FAILED - could not write …"; live config unchanged; no false success; app usable | UI status; file unchanged; remove the read-only attribute afterward | ☐ |
| QA-CC-05 | Corrupt portable config | Portable | Corrupt `config.json` → launch | Defaults (no Preferences fallback in portable); no crash; no AppData writes | UI; `%APPDATA%\BatterySaver` untouched | ☐ |

## 15. Upgrade from a previous version

| ID | Area | Preconditions | Steps | Expected result | Objective verification | P/F |
|---|---|---|---|---|---|---|
| QA-UP-01 | Upgrade preserves settings | Previous release installed and configured (dim 55, custom hotkey, charge limit 70, autostart ON); app exited | Install the new build over it (same upgrade UUID) → launch | Settings preserved; one Apps & Features entry; one Run entry pointing at the new exe; About shows the new version; app launches | `config.json`; Run reg query; Apps & Features; About tab | ☐ |
| QA-UP-02 | Legacy Run entry cleaned | QA-UP-01; manually create a `BatterySaver` Run value pointing at an existing old `WindowsBatterySaver.exe` | Launch the new app → wait → query | Legacy value and its StartupApproved flag removed; `WindowsBatterySaver` remains | Reg query both keys | ☐ |
| QA-UP-03 | Upgrade while running | Old version running | Run the new installer | Installer closes/asks to close the app; after upgrade no orphan old process; single instance of the new app | `(Get-Process Pacekiln).Count`; version in About | ☐ |

## 16. Uninstall and leftovers

| ID | Area | Preconditions | Steps | Expected result | Objective verification | P/F |
|---|---|---|---|---|---|---|
| QA-UN-01 | Installer uninstall | Installed; app exited | Apps & Features → Uninstall | Install dir removed; Start Menu shortcut removed; uninstall entry gone; no crash dialog | Path check (`%ProgramFiles%\Pacekiln` or chosen dir); Start Menu; Apps & Features | ☐ |
| QA-UN-02 | Startup leftovers | Autostart ON before uninstall | After QA-UN-01 query Run and StartupApproved | No `WindowsBatterySaver` Run value or approval flag. Known jpackage gap: if present, record the leftover and mark F unless release notes document it as accepted | Run and StartupApproved reg queries | ☐ |
| QA-UN-03 | User data retained | QA-UN-01 | Check `%APPDATA%\BatterySaver`; reinstall | Config/history retained (by design); reinstall picks them up; no crash reading old data | Directory listing; Settings after reinstall | ☐ |

---

## Known limitations (not regressions)

- Brightness features no-op on displays without WMI brightness (typically external monitors); the app must not hang or spam PowerShell.
- As a standard user, EcoQoS cannot open elevated/protected/system processes; admin restart widens coverage. Session-0 services stay excluded either way.
- A forced kill (Task Manager End task) can leave the Power Saver plan active because ownership is lost; the next launch shows the real state and OFF restores it.
- The charge reminder is notification-only; no OEM charging cap is claimed.
- Sudden-drop detection needs a real ≥3% drop in 5 minutes; otherwise mark `N/A`.
- `powercfg`/PowerShell/WMI blocked by policy → the feature no-ops with an honest message.

## Sign-off

| Build | Rows P | Rows F | Rows N/A | Open bugs | Release decision |
|---|---|---|---|---|---|
| | | | | | |
