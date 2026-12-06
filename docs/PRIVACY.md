# Privacy

Pacekiln (formerly Windows Battery Saver, WBS) is a **local** utility. It is
**not** SaaS, it has **no accounts**, no telemetry, no analytics, no cloud, no
servers.

## What stays on your machine

- **Settings** — `%APPDATA%\BatterySaver\config.json` (or next to the exe in
  portable mode) + `java.util.prefs`. Nothing leaves the machine.
- **Battery history** — `%APPDATA%\BatterySaver\history.csv`. Local CSV, 30-day
  cap. Never uploaded.
- **Logs** — console/stderr on your own machine.
- **Single-instance lock / focus flag** — `%APPDATA%\BatterySaver`. Local.
- **Inspection baseline** — `%APPDATA%\BatterySaver\inspection.properties`
  (volume serial, used bytes, Windows build). Local only.
- **`HKCU\Software\Microsoft\Windows\CurrentVersion\Run` autostart** — autostart
  is **ON by default** and self-heals the entry on each launch when enabled.
  Turning it off in Settings removes it. No admin; the app may also clear
  Task Manager's `StartupApproved` disabled flag. No HKLM writes.

## What it never does

- No telemetry, no usage analytics, no crash reporting to anyone.
- **Nothing phones home.** No automatic update checks. The only network call is
  **"Check for updates now"**, which you click, which queries the GitHub
  Releases API for your chosen repo, and which doesn't send anything about you.
- No process data, battery data, hardware IDs, or usage are shared.
- No kernel driver; no memory reading; no process content inspection. It reads
  process names/command lines (to extract exe names), the process tree, session
  IDs, window visibility, CPU times, and start times, only for safe exclusion
  and the process list.
- No OEM cloud APIs. Standard Windows WMI/powercfg are used for supported local diagnostics and controls.

## Battery-health data

Read-only from Windows (`powercfg /batteryreport`, generated into a temp file
and deleted, never modified; needs admin on some systems). Capacity/cycle data
is shown to you; not stored anywhere by WBS beyond local display.

## Your control

Settings are local; exclusions list; you can stop Pacekiln (it restores the
power, brightness, and EcoQoS state it changed). Portable mode keeps the config
next to the exe. After a normal exit your settings, history, inspection
baseline, and autostart entry remain until you remove them; nothing Pacekiln
changed for power management persists.
