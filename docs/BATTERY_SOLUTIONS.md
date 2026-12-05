# Real-world battery problems → what WBS does (and honest limits)

Compiled from Microsoft Learn/Support + real user reports (Microsoft Q&A,
Tech Community, forums, OSS projects) + Microsoft SDK docs. `websearch` was
unavailable in the build env; sources were verified via `webfetch`. Nothing here
is a promise of measured savings.

## 1. "Battery drains while asleep / in sleep"  (Modern Standby S0)

**What's happening [documented].** Modern Standby (S0 low-power idle) isn't
fully off; it periodically wakes for controlled work; **wakelocks**, network
wake, wake timers, Modern Standby activators / PDC tasks, Windows Update,
telemetry, background sync, interrupts/DPC, high timer resolution, drivers,
and audio can keep it from reaching DRIPS. On Windows 11 24H2 there's
**Restricted/Smart Restricted Standby** + **adaptive hibernate**. Historically
registry/group-policy disabling Modern Standby can stop working on 24H2.
Healthy Modern Standby sleep drain ~<0.33%/hr; DRIPS ~≥94%. A process can call
`SetThreadExecutionState(ES_SYSTEM_REQUIRED|ES_CONTINUOUS)`; **holding it
indefinitely can drain battery rapidly even with the lid closed** — clear it.

**WBS safeguards.** WBS **never keeps the system awake**: it never calls
`ES_SYSTEM_REQUIRED` / `ES_DISPLAY_REQUIRED`, calls
`SetThreadExecutionState(ES_CONTINUOUS)` to clear, adds **no wake timers**, and
its own overhead in sleep is ~nothing. **Read-only diagnostics** (never
modifies anything): `powercfg /requests`, `/waketimers`, `/lastwake`,
`/requestsoverride`, `/devicequery wake_armed`, `/availablesleepstates`, `/a`,
`/hibernate`, `/sleepstudy`, `/systemsleepdiagnostics`, `/systempowerreport`,
`/energy`, `/batteryreport`, `/list`, `/srumutil`. **Sleep-drain honest note:**
WBS detects Modern Standby + reports wake requests, and now offers a user-triggered export of Windows' own `powercfg /sleepstudy` report (real DRIPS/session drain, saved only to a path you choose; admin may be required); it does **not** silently
edit sleep states or `PlatformAoAcOverride`, `DisableUserPresenceQos`, network
wake, drivers, or hibernate policy. For those, WBS recommends documented
admin steps; disabling Modern Standby (`PlatformAoAcOverride=0` → S3, then
restart, **not** shutdown) is a powerful but system-wide choice and **may not
persist on Windows 11 24H2** — not applied automatically. `powercfg /requestsoverride`
also modifies system policy (admin) — shown, not applied. **Never enable legacy
S3 Wake-on-LAN on Modern Standby**; don't hold wakelocks; prefer hibernate for
long breaks. Microsoft's own `SleepStudy` `powercfg /sleepstudy` + `WPA` +
DPC/ISR + timer-resolution analysis are the deep diagnostics.

## 2. "Battery draining fast"

### Background apps
WBS applies **Windows EcoQoS / Efficiency Mode** to **background, safe
processes only** (documented `SetProcessInformation` + `SetThreadInformation`
exists at OS level; WBS uses process-level EcoQoS). Never foreground/visible/
audible/system/anti-cheat; **gaming fullscreen → nothing.** Windows built-in
Battery/Energy Saver blocks background apps + non-critical sync; WBS reads its
**`SystemStatusFlag`** + `GUID_POWER_SAVING_STATUS` semantics + complements it,
doesn't replace it. OneDrive/OneNote/Phone Link sync, mail/calendar, Edge
background, Chrome, telemetry, search indexing are common drains; WBS doesn't
force-disable OEM apps (recommend Windows settings / Battery Saver).

### Common causes + safe responses
- **Brightness** → Pacekiln dims + idle-dims + restores; Windows Energy Saver manages brightness according to Windows policy. No fixed savings percentage is claimed.
  (`SUB_ENERGYSAVER ESBRIGHTNESS`); dark mode; reduce transparency; recommend
  lowering refresh rate. (WBS doesn't change refresh rate/HDR/keyboard
  backlight/OEM.)
- **Power mode / plan** → WBS enables/restores **Power Saver**; `powercfg
  /list`, Balanced vs Power Saver vs High Performance; doesn't fight Game Mode
  / Constrained / OEM; doesn't edit `SUB_PROCESSOR`.
- **Wi-Fi/Bluetooth/4G** → not auto-changed; documented recommendations
  (Wi-Fi power-save, `powercfg /devicedisablewake`, disable unused 4G, don't
  enable legacy WoL). 
- **Timer resolution** → WBS (Win11) applies
  `PROCESS_POWER_THROTTLING_IGNORE_TIMER_RESOLUTION` to safe background apps
  with **snapshot+restore**, **falls back** to execution-speed-only; default
  15.625ms; `timeBeginPeriod` discipline; `powercfg /energy` + `clockres`.
- **DPC/ISR & drivers** → WBS does **no driver work**; diagnostics recommended
  (`powercfg /energy`, WPA, `xperf`, LatencyMon; update drivers; missing
  driver → no DRIPS).
- **Battery health vs app drain** → WBS reads `powercfg /batteryreport`
  (read-only temp, no modify), `SYSTEM_POWER_STATUS`, design vs full-charge,
  cycle count; honest not "saves X%". 

### Battery wear / health [documented]
Keep **20–80%**; avoid heat; avoid frequent deep discharge; store 40–60% cool
+ check; **charge-limit reminder to ~80%**; **Smart charging**; note **Windows
11 doesn't natively hard-cap charge** (Windows 10 had it; OEM tools exist);
WBS notify-only reminder, **no OEM charge-cap, no charging disable.**

## 3. Windows built-in Battery Saver vs plans vs WBS
- **Power plans** (`powercfg`): Balanced / Power Saver / High Performance;
  separate AC/DC. **Battery/Energy Saver** **overlays**, doesn't replace plan;
  auto ≤20% (`ESBATTTHRESHOLD`); `ESBRIGHTNESS`; blocks background apps + 
  non-critical WU + restricts scheduled tasks + minimizes telemetry + blocks
  power-mode changes; `GUID_POWER_SAVING_STATUS` / `GUID_ENERGY_SAVER_STATUS`.
- **WBS uses documented APIs to enable/restore Power Saver + EcoQoS + dim,
  complements Windows, reads status, doesn't reimplement Windows Battery
  Saver, doesn't fight Game Mode / `Constrained` / `ScreenOff` / `Standby`.**
  `DisableUserPresenceQos`, inactivity→Medium QoS are Windows-managed; WBS
  doesn't edit `PowerThrottling` registry; never throttles foreground/visible.
- `powercfg /systemtimer`, `PROCESS_POWER_THROTTLING_*`, `SetThreadExecutionState`,
  `PowerRequest*`, `SetThreadInformation(ThreadPowerThrottling)` are distinct.

## 4. `DisableUserPresenceQos` & inactivity QoS [documented]
Windows can lower a **foreground app to Medium QoS after inactivity (on
battery)**; disable via `HKLM\...\Power\PowerThrottling\DisableUserPresenceQos=1`.
**Not applied by WBS** (no HKLM registry changes); noted for your own policy.
WBS never throttles foreground.

## What WBS deliberately will NOT do (safety)
No kernel driver; no undocumented API; no `TerminateProcess`; no `NtSuspendProcess`;
no thread suspension; no `SetPriorityClass` damage; no **RAM trimming**; no
memory patching; no killing apps; no forcing a game off; no fighting
anti-cheat; no auto Modern-Standby/WoL/registry policy changes; no claims of
fixed savings. Everything WBS changes is **documented, reversible,
snapshot+restored, best-effort, fail-safe.**

## Real-world features users want (status)
✅ EcoQoS/efficiency background throttling; never-foreground/visible; **auto
Power Saver at low battery + unplug + restore**; dim idle + restore; **read-only
wake diagnostics**; `/requests`,`/waketimers`,`/lastwake`,`/requestsoverride`,
`wake_armed`; **Modern Standby detection**; **no self-keep-awake**; **Battery/
Energy Saver status**; **no-battery / unknown-AC**; **battery health + cycle +
drain analytics + sudden-drop + top drainer (CPU, honest not =power)**; **charge-
limit reminder**; **low/critical toasts**; **restore-on-exit**. 
📝 Documented-not-auto: **S3 vs Modern Standby (`PlatformAoAcOverride`)**, **hibernate/adaptive**, 
`DisableUserPresenceQos`, `powercfg /requestsoverride`, network wake, scheduled 
tasks, telemetry, OneDrive/WU sync, `SUB_*`, **OEM charge cap**, `GameMode`, 
per-thread QoS, `PlatformAoAc` (24H2 caveat). 
🔧 Community/dev tweaks (not in WBS): `PlatformAoAcOverride`, `DisableUserPresenceQos`, 
`GlobalTimerResolutionRequests`, `--disable-highres-timer`, `ESBATTTHRESHOLD`, etc.
