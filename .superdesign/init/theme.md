# Theme tokens — Pacekiln (JavaFX CSS custom properties, defined per theme)

Tokens are JavaFX looked-up colors (`-wbs-*`) defined in `.root` of `styles/Dark.css` and `styles/Light.css`; `styles/theme.css` holds all component rules. Font stack: `"Segoe UI Variable", "Segoe UI", system-ui, -apple-system, sans-serif`, base size **12px**. Monospace: Consolas (health detail, hotkey chip).

## Dark tokens (styles/Dark.css)
| Token | Value |
|---|---|
| `-wbs-background` (root bg) | `#18181b` |
| `-wbs-titlebar-bg` | `#18181b` |
| `-wbs-card-bg` | `#27272a` |
| `-wbs-border` | `#3f3f46` |
| `-wbs-input-bg` | `#3f3f46` |
| `-wbs-text` | `#f4f4f5` |
| `-wbs-text-muted` | `#cbd5e1` |
| `-wbs-accent-good` | `#22c55e` (text-on-good `#052e16`) |
| `-wbs-accent-warn` | `#f59e0b` |
| `-wbs-accent-crit` | `#ef4444` |
| `-wbs-accent` | `#1d4ed8` |
| `-wbs-ring-track` | `#3f3f46` |
| banner-info | bg `#1e293b` border `#3b82f6` text `#93c5fd` |
| banner-warn | bg `#451a03` border `#92400e` text `#fde047` |
| banner-success | bg `#064e3b` border `#059669` text `#6ee7b7` |

## Light tokens (styles/Light.css)
| Token | Value |
|---|---|
| root bg / titlebar | `#f4f4f5` |
| `-wbs-card-bg` | `#ffffff` |
| `-wbs-border` | `#e4e4e7` |
| `-wbs-text` | `#18181b` |
| `-wbs-text-muted` | `#556274` |
| `-wbs-accent-good` | `#15803d` (text-on-good `#ffffff`) |
| `-wbs-accent-warn` | `#b45309` |
| `-wbs-accent-crit` | `#dc2626` |
| `-wbs-accent` | `#2563eb` |
| `-wbs-ring-track` | `#e4e4e7` |
| banner-info | bg `#eff6ff` border `#bfdbfe` text `#1d4ed8` |
| banner-warn | bg `#fffbeb` border `#fde68a` text `#b45309` |
| banner-success | bg `#ecfdf5` border `#a7f3d0` text `#047857` |

## Radii / spacing / type scale (from theme.css)
- Radii: cards 12 (premium 14/16), buttons/inputs 6, pills 999, ring stroke cap round, titlebar 12 12 0 0.
- Card padding 10-12 (premium 16-22); VBox spacing 10-16; page padding 14.
- Type: base 12; muted 10-11; card-title 13 bold; hero-title 19/800; section-title 12/800; badge 9/800; stat-chip-value 14/800; table header 11 bold; axis 10.
- Window: 640x520 default, min 600x480, rounded 12, border + 12px drop shadow (rgba(0,0,0,0.35)); borderless with 36px custom titlebar.
- Focus: visible 6px accent glow ring on all interactive controls (WCAG 2.4.7).

## Product character (what the theme should communicate)
Calm, technical, trustworthy utility software. Segoe UI Variable typography, Fluent-like acrylic-ish flat cards, green/amber/red reserved strictly for battery semantics (never decoration), blue/`#1d4ed8`-`#2563eb` as the single action accent. Everything must read correctly in BOTH themes.