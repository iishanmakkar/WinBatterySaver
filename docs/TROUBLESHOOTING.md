# Troubleshooting Pacekiln

Pacekiln is a battery and diagnostics utility for Windows 10/11 x64. It runs in the
system tray and changes only reversible Windows settings (power plan, brightness,
per-process Efficiency Mode). This guide covers the Windows build. Older releases and
some upgrade paths still use the `WindowsBatterySaver` name for files and registry
values, so both names appear below.

Run the commands as your normal user unless a step says **Administrator**. Most are
read-only checks; the few that change something (power plan, autostart registry,
config files) are labeled in their sections. Nothing here needs a system file edit.

---

## Where Pacekiln keeps its data

| Item | Installed build | Portable build |
|---|---|---|
| Settings | `%APPDATA%\BatterySaver\config.json` | `config.json` next to the exe |
| Battery history | `%APPDATA%\BatterySaver\history.csv` | `history.csv` next to the exe |
| Single-instance lock | `%APPDATA%\BatterySaver\.lock` | `.lock` next to the exe |
| Focus request flag | `%APPDATA%\BatterySaver\focus-me.flag` | `focus-me.flag` next to the exe |
| Settings mirror (registry) | `HKCU\Software\JavaSoft\Prefs\com\batterysaver` | not used |
| Autostart entry | `HKCU\Software\Microsoft\Windows\CurrentVersion\Run`, value `WindowsBatterySaver` | disabled |
| Program files | the folder chosen at install (default `C:\Program Files\Pacekiln`) | the extracted `Pacekiln` folder |

The `BatterySaver` data-folder name and the `WindowsBatterySaver` autostart value are
kept on purpose so upgrades from older versions keep working.

Two copies of the app (for example an installed build and a portable build) use
separate data folders and can run at the same time. If a setting seems to change by
itself, first check that you are launching the same copy.

---

## 1. The app doesn't start, or starts with no window and no tray icon

**Symptom:** double-clicking the exe does nothing, or the process runs but there is no
window and no tray icon.

**Likely causes, in order of frequency:**

1. Another copy is already running (see section 2). A second launch exits silently on
   purpose.
2. The app started with `--minimized` (which is how autostart launches it) and the tray
   icon failed to install or is hidden in the tray overflow.
3. SmartScreen or Windows 11 Smart App Control (SAC) blocked the exe (section 12).
4. The portable ZIP was extracted incompletely or only the exe was copied out of it.
   The runtime and `app` folders must stay next to the exe. The error is usually
   `Failed to launch JVM`.
5. Antivirus/EDR quarantined the file.
6. `explorer.exe` is not running, so there is no system tray.

**What to check:**

```powershell
# Is it running at all?
Get-Process Pacekiln, WindowsBatterySaver -ErrorAction SilentlyContinue |
    Select-Object Id, ProcessName, Path, StartTime
```

Look at the tray overflow (the `^` arrow in the taskbar). On Windows 11, check
**Settings > Personalization > Taskbar > Other system tray icons**.

If it is running but invisible, start it without `--minimized` from a terminal:

```powershell
& "C:\Program Files\Pacekiln\Pacekiln.exe"
```

If there is no tray because Explorer crashed, restart Explorer: Task Manager >
**File > Run new task** > `explorer.exe`.

For crashes, open **Event Viewer > Windows Logs > Application** and look for
`Pacekiln` or `WindowsBatterySaver` faults around the launch time. For a portable
build, confirm the folder looks like this before launching:

```text
Pacekiln\
  Pacekiln.exe
  app\
  runtime\
```

The packaged app is a GUI launcher, so its stderr diagnostics are not shown in a
normal launch. When developing, `.\gradlew.bat run` prints them to the terminal.

**Fix:** close the other copy, launch the exe without `--minimized`, re-extract the
whole portable ZIP, allow the app in your security product, and see section 12 if
SmartScreen/SAC is involved.

---

## 2. A second launch exits immediately

**Symptom:** starting the app a second time flashes and closes, or a terminal reports
`Another Pacekiln instance is already running - signaling focus and exiting.`

**Likely cause:** this is by design. Pacekiln is single-instance. The first copy holds
a file lock on `%APPDATA%\BatterySaver\.lock` (or next to the exe in portable mode).
The second copy writes `focus-me.flag` and exits with code 0. The running copy checks
for that flag every 5 seconds and opens its window.

**What to check:**

```powershell
Get-Process Pacekiln, WindowsBatterySaver -ErrorAction SilentlyContinue |
    Select-Object Id, ProcessName, Path
```

- If a process exists, this behavior is correct. Use the tray icon to open it.
- If the window still does not appear after ~10 seconds, the first copy may be hung.
  Quit it from the tray, or end it in Task Manager, then start it again.
- If two copies are running from different folders (installed + portable), each has
  its own lock and both are allowed. Each has its own tray icon and settings.

**Fix:** nothing, unless the first copy is hung. Note that a leftover `.lock` file is
harmless: Windows releases the lock when the process ends, so you do not need to
delete it.

---

## 3. Autostart doesn't work at Windows sign-in

**Symptom:** "Auto-start" is checked, but Pacekiln is not running after a reboot.

**Likely causes:**

- The Run entry is missing, stale (the exe moved or was updated), or points at an old
  install.
- Task Manager's **Startup apps** tab has the entry disabled. Windows records this in
  `Explorer\StartupApproved\Run` without touching the Run key itself, so the app can
  look "registered" while Windows skips it.
- You are running a portable build. Autostart is intentionally disabled in portable
  mode.
- You are running a dev/JAR build. Autostart needs the packaged `Pacekiln.exe`.
- A stray shortcut in the Startup folder is launching an old copy.

**What to check:**

```powershell
# The Run entry (expected: "C:\...\Pacekiln.exe" --minimized)
reg query "HKCU\Software\Microsoft\Windows\CurrentVersion\Run" /v WindowsBatterySaver

# Task Manager's enable/disable flag. A first byte with bit 0 set = disabled.
reg query "HKCU\Software\Microsoft\Windows\CurrentVersion\Explorer\StartupApproved\Run" /v WindowsBatterySaver
```

Also check **Task Manager > Startup apps** and **Settings > Apps > Startup**, and look
in the Startup folder (`Win+R` > `shell:startup`).

Pacekiln self-heals the Run key on every normal launch: it re-registers the current
exe path if the entry is missing or stale. It deliberately preserves a Task Manager
disable until you re-enable it.

**Fix:**

1. Open Settings in Pacekiln, uncheck and re-check **Auto-start**, then click **Save**.
   An explicit save clears the Task Manager disabled flag.
2. Or clear the flag yourself, then sign out and back in:

   ```powershell
   reg delete "HKCU\Software\Microsoft\Windows\CurrentVersion\Explorer\StartupApproved\Run" /v WindowsBatterySaver /f
   ```

3. Remove old Startup-folder shortcuts for Pacekiln/WindowsBatterySaver if present.
4. If the Run entry points at an old path, delete it and let the next launch re-register:

   ```powershell
   reg delete "HKCU\Software\Microsoft\Windows\CurrentVersion\Run" /v WindowsBatterySaver /f
   ```

Portable builds cannot autostart by design. If you want that behavior, use the
installed build or create your own shortcut in `shell:startup`.

---

## 4. Power plan changes don't apply

**Symptom:** toggling Power Saver does nothing, the plan flips back, or an error toast
says the action failed.

**Likely causes:**

- `powercfg /setactive` was denied (group policy, OEM lock utility, EDR, or a
  restricted account).
- The built-in Power Saver scheme is hidden on Modern Standby machines and no
  saver-named scheme exists to activate.
- Another optimizer or the OEM power app immediately switches the plan back.
- You are looking at the Windows 11 **Power mode** slider instead of the power plan.
  They are different controls.
- The app crashed while Power Saver was on. A graceful exit restores your previous
  plan; a hard kill can leave Power Saver active.

**What to check:**

```powershell
powercfg /getactivescheme
powercfg /list
```

The app activates an existing saver-named scheme or the built-in Power Saver GUID. It
does not create or delete schemes. It verifies activation by reading the active scheme
back, not just by trusting the exit code.

Try the change manually to see the real error:

```powershell
powercfg /setactive a1841308-3541-4fab-bc81-f71556f20b4a   # Power Saver
```

If that prints an access-denied or policy error, the block is outside Pacekiln (policy
or OEM software), and Pacekiln will also no-op safely.

### Restore your power plan manually

If Pacekiln was killed while Power Saver was active, or you want to undo changes:

```powershell
# See what is active
powercfg /getactivescheme

# Switch back to Balanced (the usual default)
powercfg /setactive 381b4222-f694-41f0-9685-ff5bb260df2e

# Or explicitly to Power Saver
powercfg /setactive a1841308-3541-4fab-bc81-f71556f20b4a
```

These GUIDs are the Windows built-ins and work on every language. If you have several
duplicate "Power Saver" schemes from very old builds, switch to Balanced first, then
delete the duplicates by GUID:

```powershell
powercfg /list
powercfg /delete <GUID-of-the-duplicate>
```

Never delete the active scheme, and do not delete the built-in Balanced, Power Saver,
or High performance GUIDs shown above. As a last resort, `powercfg /restoredefaultschemes`
resets all schemes to Windows defaults, but it also removes custom schemes, so only
use it if you accept that.

Brightness is separate: if the screen was dimmed, use Windows **Settings > System >
Display > Brightness** or the keyboard brightness keys.

---

## 5. Brightness control is not supported

**Symptom:** "Apply battery settings" reports that brightness was not changed, or
idle dimming does nothing.

**Likely cause:** Pacekiln uses the standard WMI brightness interface
(`WmiMonitorBrightness` / `WmiMonitorBrightnessMethods`) through PowerShell. That
interface usually exists only for the built-in laptop panel. It is commonly missing
on external monitors, desktops, some OEM panels, or when WMI is disabled or blocked by
policy/EDR. PowerShell may also be blocked entirely.

**What to check:**

```powershell
Get-CimInstance -Namespace root/wmi -ClassName WmiMonitorBrightness |
    Select-Object -ExpandProperty CurrentBrightness
```

- A number 0-100: brightness is supported.
- Empty output or an error: the display or driver does not expose it. This is a
  hardware/Windows limitation, not an app failure.

**Fix:** use the keyboard brightness keys or Windows display settings. Everything
else in the app still works. Idle dimming is skipped automatically on unsupported
machines rather than retrying forever.

---

## 6. Efficiency Mode (EcoQoS) shows 0 throttled, or is blocked

**Symptom:** the Status button says Efficiency Mode ON but the count is 0, or the
count never rises.

**Likely causes:**

- **Plugged in:** the engine auto-pauses on AC unless you started it manually. The
  label says `Auto-paused (plugged in) - resumes on battery or with Power Saver`.
- **Desktop / no battery:** the battery-based auto rules never fire. The label says
  `No battery detected - toggle ON to throttle background apps anyway`.
- **Just started:** the first scan runs immediately, but a toggle can take a few
  seconds and the count refreshes on the 5-second poll.
- **Nothing eligible:** the foreground app, its process tree, apps with visible
  windows, protected system/audio/anti-cheat processes, session-0 services, and your
  excluded apps are never throttled. With everything visible, 0 can be correct.
- **A fullscreen game or presentation is running:** the gaming guard suspends
  throttling and restores what it changed.
- **Windows is too old:** execution-speed throttling needs Windows 10 1709+ or
  Windows 11.
- **EDR/permissions:** Windows denied `OpenProcess`/`SetProcessInformation`. The app
  logs a one-time warning when every attempt in a scan fails, and suggests running as
  Administrator.

**What to check:**

1. Read the Status tab label and button state, not just the count.
2. Open Task Manager > Details, right-click a column, enable **Efficiency mode**, and
   see whether background apps show the leaf.
3. Check your Windows version with `winver`.
4. If you suspect a block, open Settings in Pacekiln and use **Restart as
   Administrator**. Windows denies access to elevated and service processes for a
   normal-user app.

**Fix:** toggle Efficiency Mode ON manually, wait one scan, and if the count stays 0
try the administrator restart or an EDR exclusion for Pacekiln. Note that EcoQoS is a
scheduling hint: Windows decides how much to honor it, so the effect varies by
hardware. It is not a guaranteed savings percentage, and it never kills or suspends a
process.

---

## 7. Battery percentage shows `--`

**Symptom:** the big percentage shows `--` instead of a number.

**Likely causes:**

- **No battery (desktop/AC-only):** this is correct. The UI says `No battery` or
  `AC-ONLY DEVICE`.
- **Just launched:** the first reading arrives within ~5 seconds; until then the
  value is unknown and shown as `--`.
- **Windows reports "unknown":** the battery driver returned 255 for the percentage.
  This is a driver/firmware problem, not a display bug.
- **Battery/ACPI driver missing or broken.**

**What to check:**

```powershell
Get-CimInstance -ClassName Win32_Battery |
    Select-Object Name, EstimatedChargeRemaining, BatteryStatus
powercfg /batteryreport /output "$env:TEMP\battery.html"
Start-Process "$env:TEMP\battery.html"
```

If Windows itself shows no percentage in **Settings > System > Power & battery**,
Pacekiln cannot invent one. Check Device Manager > **Batteries** for
"Microsoft ACPI-Compliant Control Method Battery" and "Microsoft AC Adapter"; use
**Scan for hardware changes** or reinstall the battery driver. On desktops, there is
nothing to fix.

AC state is kept separately: if Windows reports AC as unknown, the app keeps the last
known state rather than guessing.

---

## 8. Battery health report fails or shows `Health: --`

**Symptom:** the Health tab says `Health: unavailable (...)`, `requires elevated
permissions`, or shows `--` / `Cycles --`.

**Likely causes:**

- `powercfg /batteryreport` was denied, timed out (10 s limit), or was blocked by EDR.
- The machine has no battery, so there is nothing to report.
- Cycle count is `--` / `not reported`: many batteries do not expose a cycle counter.
  That is normal and not a failure.
- The result is cached for 30 minutes; an old failure can look current until you
  force a refresh.
- A very new battery can report health above 100%. That is shown as "above nominal"
  and is not an error.

**What to check:** run the same command the app runs, in a terminal:

```powershell
powercfg /batteryreport /output "$env:TEMP\battery.xml" /xml
powercfg /batteryreport /output "$env:TEMP\battery.html"
Start-Process "$env:TEMP\battery.html"
```

If the command fails or prints an error, that is the cause. If it needs
Administrator, start a terminal with **Run as administrator** and retry. Then click
**Refresh health** in the app, which bypasses the 30-minute cache.

**Fix:** run as Administrator, allow `powercfg.exe` in your security product, or
accept that health is unavailable on machines whose firmware does not report
capacity. `Cycles --` alone is normal.

---

## 9. The global hotkey doesn't work

**Symptom:** pressing the hotkey (default `Ctrl+Alt+B`) does nothing.

**Likely causes:**

- Another program already owns that key combination. Windows allows only one global
  registration per combination, so `RegisterHotKey` fails silently in the app.
- The hotkey was set to a bare key with no modifier. The app refuses those on purpose
  because they would fire while typing anywhere.
- The app is not running (the hotkey lives in the running process).
- A setting change was not saved, so the old combination is still registered.

**What to check / fix:**

1. Open Pacekiln > Settings > Hotkey, choose a different combination (for example
   `Ctrl+Alt+Shift+B`), and click **Save settings**. The hotkey is re-registered live.
2. Close other utilities that may hold the combination (OEM keyboard software,
   screenshot tools, chat overlays), or just pick another combination.
3. Remember what the hotkey does: it toggles **Power Saver**, it does not open the
   window. Check the tray menu's Power Saver state after pressing it.
4. If it still fails, restart the app; the hidden hotkey window is recreated on
   startup.

No administrator rights are required for the hotkey.

---

## 10. Settings are not saved, or seem to revert

**Symptom:** changes disappear after a restart, or Save reports failure.

**Likely causes:**

- **The save failed.** The status line shows
  `Save FAILED - could not write <path>. Previous settings kept.` The folder is not
  writable (for example a portable build under `Program Files`, or a read-only USB
  stick), or Controlled Folder Access/antivirus blocked the write.
- **You are editing a different copy.** Installed and portable builds have separate
  `config.json` files (see the table at the top).
- **The JSON was corrupted or truncated.** The app falls back to its registry mirror
  (installed builds) or to defaults (portable).
- **Autostart registration failed.** If the Run entry cannot be written, the app warns
  and saves autostart as OFF rather than lying about it. Dev/JAR runs cannot register
  autostart at all.
- **Values are clamped.** Charge limit is 60-100, idle minutes 1-60, auto-saver 0-60,
  thresholds 0-100, and a bare-key hotkey is reset to `Ctrl+Alt+B`.
- Settings are only written when you click **Save settings**; defaults apply until
  the first save.

**What to check:**

```powershell
Get-Content "$env:APPDATA\BatterySaver\config.json"
reg query "HKCU\Software\JavaSoft\Prefs\com\batterysaver" /s
```

**Fix:** move a portable build to a writable folder, allow the app in Controlled
Folder Access, or rename the broken file and let the app recreate it:

```powershell
Rename-Item "$env:APPDATA\BatterySaver\config.json" "config.json.broken"
```

Note that the registry mirror is used as a fallback, so deleting only `config.json`
may bring the previous settings back. Section 13 explains a full reset.

---

## 11. Portable mode issues

**Symptom:** a portable build writes to `%APPDATA%`, forgets its settings, or cannot
autostart.

**How portable mode is detected:** the `--portable` argument, or a file named
`portable.flag` **next to the exe**. A `portable.flag` in the current working directory
is deliberately ignored. The release ZIP already contains `portable.flag`.

**Likely causes / checks:**

- **Settings in `%APPDATA%`:** the flag is missing or not next to the exe. Launch with
  `--portable` to force it for that run, or place `portable.flag` beside the exe. An
  explicit `--portable` always wins, but it only affects that launch; keep the flag
  file for permanent portable behavior.
- **Saves fail:** the exe folder is not writable (Program Files, a read-only share).
  Move the whole folder somewhere writable such as `D:\Tools\Pacekiln`.
- **Autostart does nothing:** this is by design. Portable mode disables autostart
  because there is no stable install path. Use the installed build for that.
- **`Failed to launch JVM`:** the ZIP was not fully extracted; keep `app\` and
  `runtime\` next to the exe.
- **Two tray icons / two settings sets:** two copies are running from different
  folders. Each has its own config, history, and lock.
- **Elevation loses portable mode:** it should not. The UAC restart forwards
  `--portable` and adds it if the app was portable through the flag file.

**Fix:** extract the full ZIP, keep `portable.flag` next to the exe, use a writable
folder, and do not expect autostart.

---

## 12. "Unknown publisher", SmartScreen, or Smart App Control

**Symptom:** Windows shows "Windows protected your PC", "Unknown publisher", or the
exe simply refuses to run on Windows 11.

**Likely cause:** release binaries are signed, but local/release builds may use a
self-signed certificate rather than a public CA. Windows will show an untrusted
publisher until that certificate is trusted. Windows 11 Smart App Control (SAC) can
block unsigned or untrusted executables outright, often without a visible prompt.

**What to check:**

```powershell
# Signature status
Get-AuthenticodeSignature .\Pacekiln.exe |
    Format-List Status, StatusMessage, SignerCertificate

# Verify the download against the published checksum
Get-FileHash .\Pacekiln-1.0.3-portable-win64.zip -Algorithm SHA256
```

Compare the SHA-256 with the release's `SHA256SUMS.txt` before trusting a download.
Check SAC at **Windows Security > App & browser control > Smart App Control**. For
blocked launches, Event Viewer's `Microsoft-Windows-CodeIntegrity/Operational` log
usually records events 3033 or 3077.

**Fix:**

1. For SmartScreen, use **More info > Run anyway** only after verifying the hash.
2. If SAC is blocking the EXE installer, prefer the **MSI**: Microsoft-signed
   `msiexec` can install it even when the exe stub is blocked:

   ```powershell
   msiexec /i .\Pacekiln-1.0.3.msi
   ```

   Adjust the filename to the version you downloaded.

3. Do not turn SAC off just for this. Turning it off is one-way on many systems and
   has broad security consequences. Using the MSI, or a trusted CA-signed build, is
   the safer route.

If the file is blocked because it came from the internet, verify the hash first; only
then consider `Unblock-File` on that verified copy.

---

## 13. Reset settings and history safely

Do this only while the app is closed. Quit it from the tray menu, and avoid killing
it in Task Manager: a hard kill skips the cleanup that restores Power Saver and
Efficiency Mode.

```powershell
# 1. Confirm it is not running
Get-Process Pacekiln, WindowsBatterySaver -ErrorAction SilentlyContinue

# 2. Back up the data folder
Copy-Item "$env:APPDATA\BatterySaver" "$env:APPDATA\BatterySaver.backup-$(Get-Date -Format yyyyMMdd-HHmm)" -Recurse

# 3. Delete settings and/or history (installed build)
Remove-Item "$env:APPDATA\BatterySaver\config.json" -ErrorAction SilentlyContinue
Remove-Item "$env:APPDATA\BatterySaver\history.csv" -ErrorAction SilentlyContinue

# 4. Delete the registry mirror, otherwise old settings can come back
reg delete "HKCU\Software\JavaSoft\Prefs\com\batterysaver" /f
```

For a portable build, run step 3 in the exe folder instead (`config.json`,
`history.csv`); there is no registry mirror.

Notes:

- Deleting `history.csv` only clears the battery graph and the "observed drop"
  estimate; the file is recreated with a header.
- You do not need to delete `.lock` or `focus-me.flag`. A leftover lock file is
  harmless because Windows releases the lock when the process exits.
- After a reset, installed builds start with autostart ON by default. Uncheck it in
  Settings if you do not want it.
- A reset does not change Windows itself. Power plan and brightness are restored on a
  graceful exit; if the app was killed, restore them as shown in section 4.
- The registry node also stores the window position and the one-time tray hint, so
  deleting it resets those too.

---

## Quick reference: commands used in this guide

```powershell
powercfg /getactivescheme
powercfg /list
powercfg /setactive 381b4222-f694-41f0-9685-ff5bb260df2e   # Balanced
powercfg /setactive a1841308-3541-4fab-bc81-f71556f20b4a   # Power Saver
powercfg /batteryreport /output "$env:TEMP\battery.html"
reg query "HKCU\Software\Microsoft\Windows\CurrentVersion\Run" /v WindowsBatterySaver
reg query "HKCU\Software\Microsoft\Windows\CurrentVersion\Explorer\StartupApproved\Run" /v WindowsBatterySaver
Get-Process Pacekiln, WindowsBatterySaver -ErrorAction SilentlyContinue
Get-FileHash .\Pacekiln-1.0.3-portable-win64.zip -Algorithm SHA256
```
