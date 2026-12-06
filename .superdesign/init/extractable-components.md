# Extractable components — Pacekiln (JavaFX)

Layout components worth extracting (these appear on every screen and benefit from a single design definition:

| Component | Source | Role |
|---|---|---|
| `CustomTitleBar` | `src/main/java/com/batterysaver/view/shell/CustomTitleBar.java` | Window chrome: icon + title + drag region + min/max/close-to-tray (45x32 hit targets). |
| App shell | `ExpandedView.createStage()` (BorderPane) | Rounded 12 translucent stage, titlebar top / TabPane center / version bottom. |
| Battery ring gauge | `createStatusTab()` ring block + `.battery-ring-*` CSS | Primary status glyph; 84px ring, round cap, semantic colors. |
| Hero stat block | `createStatusTab()` stats VBox + bindings | "Battery: 87%" / "AC: offline" / Energy Saver / Windows estimate / drain. |
| Card + section header | `.card`, `.premium-hero`, `.card-title`, `.hero-title`, `.badge` | The repeated structural unit of the whole app. |
| Primary/secondary buttons | `.primary-btn`, `.secondary-btn`, `.button.state-on` | Action hierarchy incl. active state. |

Skip (too primitive, keep inline in drafts): text fields, checkboxes, sliders, spinners, table cells, labels.

Notes for conversion: this is JavaFX (Java + CSS), not React — the design target is an HTML mock whose structure/spacing/color will later be re-expressed in JavaFX nodes and CSS. Extraction via `create-component` still applies for the layout pieces above.