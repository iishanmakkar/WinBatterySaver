# Gaming-laptop safety & kernel safety

Windows Battery Saver (WBS) is built to save battery **without ever damaging
Windows, a game, an app, or anything else.** It uses **only documented
user-mode APIs** and a deliberately conservative, deterministic policy. It does
**not** ship a kernel driver, does **not** patch memory, does **not** terminate
processes, does **not** change thread priorities, and does **not** trim RAM.

## The one thing it changes on your system

Background processes' **Windows EcoQoS / "Efficiency Mode"** flag, using the
public `SetProcessInformation(..., ProcessPowerThrottling, ...)` API — the exact
same mechanism Task Manager's green leaf uses. It is a *hint* to the scheduler,
fully reversible, per-process, and **nothing persists after a process exits or
WBS restores it.** On unsupported hardware/OS it simply has no effect.

Optionally, WBS can also (all restorable, user-initiated/opt-in):

- switch to the **Windows Power Saver** scheme (and restore your exact prior
  scheme on turn-off / app exit / crash-best-effort);
- **dim brightness** (and restore your prior brightness);
- register itself in **`HKCU\...\Run`** for autostart (and clean that up).

## Gaming-laptop guarantees

Pacekiln is designed for gaming laptops (including hybrid-GPU / Optimus and anti-cheat environments).
fullscreen exclusive and borderless games):

1. **Fullscreen game / presentation / busy = "do not disturb".** Using
   `SHQueryUserNotificationState` + a fullscreen-window check, when a
   fullscreen D3D app, presentation mode, or busy session is active, WBS
   throttles **nothing**, restores everything it changed, **does not dim
   brightness**, and **does not force the Power Saver plan.** Battery saving
   is designed to avoid foreground interference. Hardware validation is still required for frame-time claims.
2. **Your game is never touched.** The foreground app, its exe-name siblings,
   its entire process tree, any app with a visible non-minimized window, and a
   built-in protected list are never throttled.
3. **Anti-cheat is never touched.** Processes matching known anti-cheat
   (EasyAntiCheat, BattlEye, Vanguard, FaceIt, GameGuard, PunkBuster, …) are
   excluded. WBS doesn't inject, hook, suspend, patch, or terminate anything,
   so it can't trigger anti-cheat. No kernel driver.
4. **Nothing it can't identify is touched.** If WBS can't read a process's
   executable name, it doesn't throttle it. Session-0/services, system
   processes (Idle/System/DWM/csrss/lsass/svchost/…), and protected processes
   are excluded; `OpenProcess` failure = skip.
5. **It never hurts your PC.** No memory trimming, no `SetPriorityClass`, no
   thread suspension, no killing, no drivers, no registry changes to Windows
   itself. Your visible apps and Windows shell are never touched.

## Kernel safety

- **No kernel-mode code.** Only documented `kernel32`/`user32`/`shell32`/
  `powrprof`/`advapi32` + WMI + `powercfg`. No `.sys`, no `Nt*`/undocumented
  APIs, no `SetThreadExecutionState` misuse, no `TerminateProcess`, no
  `NtSuspendProcess`, no `WriteProcessMemory`, no working-set trimming.
- **Snapshot & restore.** EcoQoS prior state is read with
  `GetProcessInformation` and restored verbatim; otherwise
  `ControlMask=0,StateMask=0` ("let Windows manage"). Power scheme + brightness
  are snapshotted once and restored once; WBS only restores what *it* changed
  and won't clobber a change you made. On app exit, WBS restores OS state;
  EcoQoS never persists past WBS.
- **Least privilege.** `OpenProcess(PROCESS_SET_INFORMATION |
  PROCESS_QUERY_LIMITED_INFORMATION)`, `bInheritHandle=false`, always
  `CloseHandle`. Admin elevation is **optional** (only to let Windows permit
  EcoQoS on elevated apps; session-0 protected services remain excluded) and
  uses UAC `ShellExecuteW("runas", <self>)` — never a driver.
- **Fail-safe.** Any uncertainty, error, timeout, or access-denied = **do
  nothing**. A scan can never leave anything throttled after `stop()`; `stop()`
  restores everything; restoration is best-effort on hard kill (nothing is
  persisted in Windows anyway).

## Deterministic, testable policy

`service.SafetyPolicy` is a **pure function**: same facts in → same answer out.
Never throttle: self, `pid <= 4`, session-0/unknown session, another session,
foreground pid + exe siblings + process tree, any visible-window owner,
protected/system/anti-cheat names, unknown-name processes, user-excluded apps,
and **everything while a fullscreen game / presentation / busy session is
active.** Unit-tested (`SafetyPolicyTest`).

## What "best battery saver" means here (honest)

WBS applies Windows-native, documented power features safely; it does **not**
promise a fixed "saves X%." Real savings depend on your hardware (Windows 11
22H2+ + EcoQoS-capable silicon), your apps, and brightness. WBS keeps **its own
overhead tiny** (no work while hidden; paused process sampling; no periodic
battery reports; no self-listing; no RAM trimming; no always-on telemetry; no
network unless you click "Check for updates"). **Battery-health gains come from
not over-charging (e.g. 80% limit reminder) + not frying the cell.** For real
measurement, compare discharge rate; WBS doesn't fabricate numbers.

## Windows version support

Windows 10 + 11. EcoQoS needs Windows 10 1709+ API + Windows 11 22H2+ for full
effect (older = no-op); Power Saver scheme needs no admin; brightness needs a
WMI-capable display; battery health needs `powercfg /batteryreport` (may need
admin); admin elevation optional. Nothing here can brick or corrupt Windows.
