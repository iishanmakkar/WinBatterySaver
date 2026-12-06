# Components — Pacekiln (JavaFX desktop app, Windows)

Framework: **JavaFX 21** (FXML-free, programmatic UI in Java), CSS via `styles/theme.css` + `styles/Dark.css` + `styles/Light.css`.
There is no React component library; every "component" below is a Java class or a CSS style class. This file is the equivalent of `components/ui/` for superdesign.

## 1. CustomTitleBar (borderless window chrome)
File: `src/main/java/com/batterysaver/view/shell/CustomTitleBar.java` (97 lines, full source below)

```java
public class CustomTitleBar extends HBox {
    // [icon] title -- spacer -- [ _ ] [ ] [ X ]
    // getStyleClass().add("titlebar"); setPrefHeight(36); setPadding(4,10,4,10)
    // Buttons: createBtn("_","titlebar-min"), createBtn("□","titlebar-max"), createBtn("✕","titlebar-close")
    //   -> setMinSize(45,32) (Win11-sized hit targets), font-size 13px, weight 600
    // Icon: IconUtil.createFxBatteryIcon(16) drawn glyph, fallback "▣" label
    // Close button -> minimize to tray (NOT exit). Drag-to-move via enableDrag(...)
}
```
CSS: `.titlebar` (bg `-wbs-titlebar-bg`, radius 12 12 0 0, bottom border), `.titlebar-btn:hover`, `.titlebar-close:hover` (red #ef4444).

## 2. Battery ring (hero gauge)
Built inline in `createStatusTab()` of `ExpandedView.java`:
```java
StackPane ringPane (84x84) {
  Circle track r=35 strokeWidth 7  -> .battery-ring-track
  Arc arc(0,0,35,35,90,length=-pct*3.6) StrokeLineCap ROUND strokeWidth 7
       -> .battery-ring-high | .battery-ring-medium | .battery-ring-low | .battery-ring-unknown
  Label pctLabel "--" / "87%"       -> .status-pct, 16px bold
}
```
Thresholds: <20 low (red), <50 medium (amber), else high (green). Unknown shows `--`, arc length 0, muted stroke.

## 3. Card primitives (CSS classes, no separate classes)
- `.card` — bg `-wbs-card-bg`, radius 12, 1px border `-wbs-border`.
- `.premium-card` — radius 14, padding 16 18 (newer polish pass).
- `.premium-hero` — radius 16, border `derive(accent,35%)`, padding 18 22. Used for the "BATTERY OVERVIEW" hero.
- `.card-title` — 13px bold.
- `.badge` — 999px pill, 9px/800 weight, muted. Variants `.badge-good` `.badge-warn` `.badge-info`.
- `.stat-chip` — radius 10, padding 6 12, with `.stat-chip-label` (9px muted) + `.stat-chip-value` (14px/800).
- `.banner-info` `.banner-warn` `.banner-success` — radius 8 bordered banners, per-theme colors.
- `.muted`, `.hero-title` (19px/800), `.hero-sub` (11px muted), `.section-title` (12px/800 uppercase-ish muted).

## 4. Buttons
`.button`/`.toggle-button` (card bg, 1px border, radius 6, padding 6 12, weight 600, cursor hand),
`.primary-btn` (accent bg, white text), `.secondary-btn` (transparent, bordered),
`.button.state-on` (accent-good bg, used for "Power Saver ON" / "Efficiency Mode ON" active state).

## 5. Inputs
`.text-field`, `.combo-box`, `.spinner` (input-bg, radius 6), `.check-box .box` (radius 4, accent when selected).
Slider (`chargeSlider`) with tick labels, Spinner(1..30) idle minutes, Spinner(0..60) auto-saver.

## 6. Tabs
`TabPane.wbs-tabs` — custom tab header: transparent, radius 6, padding 6 16, selected = card bg + top/side borders + bold label. 6 tabs: Status, Health, Processes, Inspection, Settings, About.

## 7. Battery history chart
`src/main/java/com/batterysaver/view/BatteryHistoryChart.java` (107 lines) — JavaFX `LineChart<String,Number>`, `.history-chart` classes: transparent plot, 2.5px accent series line, dashed horizontal gridlines, 10px muted axis. Downsampled to 60 points; range ComboBox 1h/2h/6h/24h/7d; auto-refresh every 60s only while tab visible; Refresh button.

## 8. Live health bar
Inline in Health tab: StackPane 12px track + fill Region bound to `healthPercentProperty()`, fill color switches crit/warn/good at 60/80%, width recomputed on card resize.

## 9. Process table
`TableView<ProcessRow>` — 2 columns: Process (420px, left) and CPU % (110px, right-aligned), sorted DESC by CPU, CONSTRAINED_RESIZE_POLICY, `.table-view`/`.table-row-cell` styled with theme tokens. Placeholder "Collecting CPU data (60s window)...". Refresh button pulls `ProcessUsageService.getTopCpuProcesses(5)`.

## 10. Status text patterns
Labels bound via `Bindings.createStringBinding(...)` to MainViewModel properties — unknown values render as "unknown"/"--", never invented numbers.

## Tray / icons
`src/main/java/com/batterysaver/util/IconUtil.java` — draws a real battery glyph (AWT BufferedImage -> JavaFX Image) for tray + titlebar + stage icons at 16/32/64px.
`src/main/java/com/batterysaver/view/TrayManager.java` — system tray menu (open, compact, toggle saver, charge limit submenu, exit).