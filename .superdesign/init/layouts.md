# Layouts — Pacekiln (JavaFX)

## App shell
- `Main.java` — app entry; tray icon first; two windows: compact widget + expanded window (coordinated by `WindowCoordinator`, remembers/clamps window position).
- **ExpandedView** (`src/main/java/com/batterysaver/view/ExpandedView.java`, ~1170 lines): `Stage` (TRANSPARENT style, 640x520 default, min 600x480, resizable, icons 16/32/64).
  ```
  BorderPane .root-container
    TOP    CustomTitleBar (36px, drag, min/max/close-to-tray, drop shadow)
    CENTER TabPane .wbs-tabs  (Status | Health | Processes | Inspection | Settings | About)
    BOTTOM HBox right-aligned: "Pacekiln v<version>" (10px muted)
  ```
  Scene fill transparent; rounded 12 root with border + dropshadow; stylesheets: theme.css + (Dark|Light).css by `config.theme`.
- Every tab content is a `ScrollPane(fitToWidth=true)` wrapping a `VBox` of cards (spacing 10-16, padding 14) — the app is a single-scroll card stack, not a multi-pane desktop layout.
- Compact window exists (tray/widget style) but the expanded window is the primary surface to redesign.

## Status tab layout (top → bottom)
1. **Hero card** (`.premium-hero`): header row = "BATTERY OVERVIEW" title + state badge (AC-ONLY DEVICE / CHECKING POWER / CHARGING / PLUGGED IN / ON BATTERY); body row = 84px battery ring (left) + stacked stats (right): "Battery: 87%", "AC: offline", "Windows Energy Saver: On/Off", "Windows estimate: 3h 12m remaining" (hidden when unknown), drain label, big "Enable Power Saver" primary button.
2. **Windows Efficiency Mode card**: title + muted explainer + row [Efficiency Mode ON/OFF button + "N background processes throttled in real-time" status].
3. **Recommended battery settings card**: warn banner with top drainer suggestion + full-width "Apply battery settings" primary button + green result line.
4. **Battery History card**: header (title + Range: ComboBox) + LineChart (200px) + caption + Refresh button.

## Health tab layout
Title "Battery Health" + health summary card + monospace detail card + Live Health bar card + Modern-Standby note banner + "How to Improve Battery Health" tips card + [Refresh health + spinner] row + wake-lock card ("What's keeping your PC awake?" + note + Check wake requests + "Find what's draining my battery" primary button + output label + read-only hint).

## Processes tab
Disclaimer line + sortable TableView (Process | CPU %) + hint "Top 5 CPU over 60s window, 15s samples" + Refresh now.

## Inspection tab (newest)
Title "Device inspection" + subtitle "On-demand • read-only • local only" + scope card + FlowPane actions [Inspect this PC | Export report | Export SleepStudy] + sleepStudy status line + read-only TextArea report.

## Settings tab (single scroll, cards stacked)
1. Charge Limit Reminder (Slider 60-100 + CheckBox + "No OEM API, just a reminder" hint)
2. Hotkey ("Toggle Power Saver:" + monospace value chip + Change... dialog capture)
3. System & Auto-Start Settings (auto-start CheckBox with REAL registration state note, idle dimming CheckBox + Spinner 1-30, Auto Power Saver at Spinner 0-60 %, hint, elevation row: Restart as Administrator + status)
4. EnergyStar EcoQoS Throttling (enable CheckBox + Excluded Apps TextField + hint)
5. Updates & Appearance (version, Repo slug, Check for updates now + status, "nothing phones home" note, Theme Dark/Light combo)
6. Portable-mode banner when portable
7. Save row: [Save settings] primary + status line

## About tab
App identity, version, what it does/doesn't do, compatibility + safety notes.