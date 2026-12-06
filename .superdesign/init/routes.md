# Routes / screens — Pacekiln (desktop app, no URL router)

A desktop app: "routes" = windows and their selection states.

| Screen | Owner | Notes |
|---|---|---|
| Tray resident | `Main.java` + `TrayManager.java` | App starts minimized to tray; tray menu: Open, Compact view, Toggle Power Saver, charge-limit %, Exit. |
| Compact widget window | `Main.java` / compact view | Small always-available battery widget (glanceable % + charging state). |
| Expanded window → Status | `ExpandedView.createStatusTab()` | Default tab. Hero ring + stats, Efficiency Mode card, recommended settings, battery history chart. |
| Expanded window → Health | `ExpandedView.createHealthTab()` | Health summary/detail, live health bar, standby note, tips, wake-lock + Cause Finder. |
| Expanded window → Processes | `ExpandedView.createProcessesTab()` | Top-5 CPU table (estimated impact; Windows exposes no per-app battery draw). |
| Expanded window → Inspection | `ExpandedView.createInspectionTab()` | On-demand read-only diagnostics; Inspect this PC / Export report / Export SleepStudy (user-triggered `powercfg /sleepstudy`, admin may be required). |
| Expanded window → Settings | `ExpandedView.createSettingsTab()` | Charge-limit reminder, hotkey, auto-start, idle dimming, auto Power Saver threshold, EcoQoS + exclusions, updates check, theme. |
| Expanded window → About | `ExpandedView.createAboutTab()` | Identity, scope, safety claims. |
| Hotkey capture dialog | Settings → Hotkey → Change... | Modal Dialog with key-capture TextField; requires at least one of Ctrl/Alt/Shift/Win; Tab and Escape keep working for a11y. |
| File choosers | Inspection tab | Save SleepStudy HTML report; export inspection .txt. |
| Action-failure alert | `ExpandedView.createStage()` | `vm.actionErrorProperty()` surfaces as WARNING Alert (e.g. Power Saver toggle denied by policy). |

Navigation: TabPane selection + tray menu + global hotkey (Ctrl+Alt+B toggles Power Saver). No URL bar, no browser history.