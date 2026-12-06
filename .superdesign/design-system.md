# Pacekiln — Design System

## Product context
Pacekiln is a Windows desktop battery saver + real battery-drain cause finder (JavaFX). It shows real Windows battery state, applies documented Windows power controls (Power Saver plan, EcoQoS Efficiency Mode for background apps, brightness lowering on WMI displays), finds drain causes (wake locks, CPU, SRUM/wake diagnostics), and restores everything it changed when it stops. Desktop users: laptop owners, gamers (gaming laptops must be protected), power users who want honest diagnostics. Nothing is faked: unknown values show "unknown", no savings % is ever promised.

## Key screens
1. **Status / dashboard** — hero battery gauge + state, AC/charging, Windows Energy Saver, runtime estimate, live drain, Efficiency Mode, one-tap recommended settings, battery history chart.
2. **Health** — battery health summary + detail, live health bar, Modern Standby note, care tips, "what's keeping your PC awake" wake-lock diagnostics + Cause Finder.
3. **Processes** — top CPU processes table (honest estimated impact).
4. **Inspection** — on-demand read-only system report + SleepStudy export.
5. **Settings** — charge-limit reminder, hotkey, autostart, idle dimming, auto Power Saver threshold, EcoQoS exclusions, update check, theme.
6. **About** — identity, scope, safety claims.
Plus: tray menu + compact glanceable widget.

## Brand & styling (Windows Fluent, Mac-grade polish)
- **Reference quality bar**: Mac battery apps (Hot, AlDente, CoconutBattery) — confident large numerals, one hero glyph, generous whitespace, calm neutral surfaces, restrained color. Translated to Windows: Segoe UI Variable, Fluent card language.
- **Surfaces**: large soft cards, radius 16–20, 1px hairline border, layered soft shadows (window shadow 0 24px 48px rgba(0,0,0,.35)), subtle translucency feel. Background one step behind cards (dark `#18181b` / light `#f4f4f5`).
- **Color (semantic only)**: green `#22c55e/#15803d` = good, amber `#f59e0b/#b45309` = warn, red `#ef4444/#dc2626` = critical, single action accent blue `#1d4ed8/#2563eb`. Neutral text `#f4f4f5/#18181b`, muted `#cbd5e1/#556274`. Color never used decoratively.
- **Type**: hero battery % 44–56px/800; section titles 12–13px/700 uppercase-ish muted; body 12–13px; captions 10–11px muted. Segoe UI Variable/Fallback Segoe UI; Consolas for technical readouts.
- **Hero glyph**: battery ring (round-cap arc) or refined segmented battery bar; green/amber/red by level; soft glow when charging.
- **Controls**: pill switch toggles (macOS-style), segmented controls for ranges, primary = accent fill, secondary = hairline outline. Visible focus ring on everything (WCAG 2.4.7).
- **Layout**: sidebar navigation (macOS System Settings style) OR top segmented tab bar — explore both; content = calm card stack; never cramped; 600px min width respected.
- **Motion**: 150–250ms ease-out; state changes fade/slide subtly; no bounce, no looping animation.
- **Themes**: full Dark + Light parity, same structure, tokens swapped.

## Hard rules
- Use ONLY fonts, colors, spacing, component styles defined above. Do not introduce any fonts, colors, or visual styles not in this system.
- Never render invented data: unknown battery %, missing estimates → "unknown"/"--".
- No savings-percentage promises anywhere.
- Gaming-safe framing: Efficiency Mode and power changes visibly pause/protect during fullscreen games.