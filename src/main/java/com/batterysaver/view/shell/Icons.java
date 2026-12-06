package com.batterysaver.view.shell;

import javafx.scene.Node;
import javafx.scene.shape.SVGPath;

/**
 * Stroke-based inline SVG icons (24x24 viewBox coordinates) rendered as JavaFX
 * SVGPath nodes. Inline SVG - not an icon webfont - so every glyph renders
 * identically on every Windows machine regardless of installed fonts.
 */
public final class Icons {
    private Icons() {}

    // --- Paths (24x24 coordinate space, stroked, no fill) ---
    public static final String OVERVIEW   = "M4 4h6.5v6.5H4zM13.5 4H20v6.5h-6.5zM4 13.5h6.5V20H4zM13.5 13.5H20V20h-6.5z";
    public static final String ZAP        = "M13.5 2L4 13.5h6L10 22l9.5-11.5h-6L13.5 2z";
    public static final String HEART      = "M12 20.5S3.5 15.2 3.5 9.3A4.8 4.8 0 0 1 12 6.4a4.8 4.8 0 0 1 8.5 2.9c0 5.9-8.5 11.2-8.5 11.2z";
    public static final String CPU        = "M7 7h10v10H7zM12 2.5v4M12 17.5v4M2.5 12h4M17.5 12h4M5.5 5.5l1 1M18.5 5.5l-1 1M5.5 18.5l1-1M18.5 18.5l-1-1";
    public static final String ACTIVITY   = "M2.5 12h4l2.5-7 4.5 14 2.5-7h5.5";
    public static final String SETTINGS   = "M4 7h16M4 12h16M4 17h16M9 5v4M15 10v4M7 15v4";
    public static final String INFO       = "M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18zM12 8v.4M12 11.5V16";
    public static final String TREND      = "M3.5 20h17M4 16.5l4-4.5 3.5 3.5L20 7M20 7h-4.5M20 7v4.5";
    public static final String GAUGE      = "M4 18a8 8 0 1 1 16 0M12 18l4-5.5";
    public static final String LEAF       = "M20 4C10 4 4.5 9 4.5 16.5c0 1.2.2 2.2.5 3M20 4c0 8-5 13-12.5 13.5";
    public static final String BELL       = "M6 16V11a6 6 0 0 1 12 0v5l2 3H4l2-3zM10 21h4";
    public static final String SHIELD     = "M12 3l7.5 3v6c0 5-3.2 8.2-7.5 9.5C7.7 20.2 4.5 17 4.5 12V6L12 3z";
    public static final String LIST       = "M8 6.5h12M8 12h12M8 17.5h12M4 6.5h.01M4 12h.01M4 17.5h.01";
    public static final String SEARCH     = "M11 18a7 7 0 1 0 0-14 7 7 0 0 0 0 14zM16.5 16.5L21 21";

    /** Create a stroked icon node of the given pixel size (stroke inherits CSS -fx-stroke). */
    public static SVGPath icon(String path, double size) {
        SVGPath p = new SVGPath();
        p.setContent(path);
        p.getStyleClass().add("icon");
        p.setScaleX(size / 24.0);
        p.setScaleY(size / 24.0);
        return p;
    }

    /** Icon inside a tinted rounded square (card headers). */
    public static Node iconBadge(String path, double iconSize, String styleClass) {
        javafx.scene.layout.StackPane box = new javafx.scene.layout.StackPane(icon(path, iconSize));
        box.getStyleClass().addAll("icon-badge", styleClass);
        box.setPrefSize(iconSize + 16, iconSize + 16);
        box.setMinSize(iconSize + 16, iconSize + 16);
        box.setMaxSize(iconSize + 16, iconSize + 16);
        return box;
    }
}