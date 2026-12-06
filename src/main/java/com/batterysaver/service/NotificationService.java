package com.batterysaver.service;

import javafx.application.Platform;
import javax.swing.*;
import java.awt.*;
import java.awt.image.BufferedImage;

public class NotificationService {
    private TrayIcon icon;
    private SystemTray tray;
    // Whether WE added the private blank icon (vs reusing TrayManager's icon).
    // remove() must only remove what we added, otherwise heuristics can leave
    // the blank icon in the tray or remove the shared one.
    private volatile boolean addedPrivateIcon = false;
    private volatile boolean removed = false;

    public NotificationService() {
        try {
            if (SystemTray.isSupported()) {
                tray = SystemTray.getSystemTray();
                icon = new TrayIcon(new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB), "Pacekiln-notification");
                icon.setImageAutoSize(true);
            } else {
                tray = null;
                icon = null;
            }
        } catch (Throwable e) {
            // Throwable: AWT init throws Errors (AWTError, NoClassDefFoundError
            // for assistive technologies) when the runtime image lacks a module.
            // A missing tray must degrade, never kill app startup.
            tray = null;
            icon = null;
        }
    }

    private TrayIcon resolveIcon() {
        // Prefer the shared TrayManager icon (tooltip starts with "Pacekiln - ") over our
        // private blank one, avoiding duplicate/invisible tray icons.
        try {
            if (SystemTray.isSupported()) {
                SystemTray t = SystemTray.getSystemTray();
                for (TrayIcon ti : t.getTrayIcons()) {
                    if (ti != icon && ti.getToolTip() != null && ti.getToolTip().startsWith("Pacekiln - ")) {
                        return ti;
                    }
                }
            }
        } catch (Exception ignored) {}
        return icon;
    }

    public void showInfo(String title, String message) {
        showTrayOrFallback(title, message, TrayIcon.MessageType.INFO);
    }

    public void showWarning(String title, String message) {
        showTrayOrFallback(title, message, TrayIcon.MessageType.WARNING);
    }

    /**
     * All AWT tray access (scanning icons, adding the private icon, displaying the
     * balloon) happens on the EDT - callers are background poller threads and AWT
     * tray APIs are not guaranteed thread-safe off-EDT.
     */
    private void showTrayOrFallback(String title, String message, TrayIcon.MessageType type) {
        if (SystemTray.isSupported()) {
            try {
                // invokeAndWait throws Error (not Exception) when called on the
                // EDT itself - catch Throwable so that case can never escape.
                java.awt.EventQueue.invokeAndWait(() -> {
                    if (removed) return;
                    try {
                        TrayIcon target = resolveIcon();
                        if (target != null) {
                            SystemTray t = SystemTray.getSystemTray();
                            if (target == icon) {
                                try {
                                    if (!java.util.Arrays.asList(t.getTrayIcons()).contains(icon)) {
                                        t.add(icon);
                                        addedPrivateIcon = true;
                                    }
                                } catch (IllegalArgumentException ignored) {}
                            }
                            target.displayMessage(title, message, type);
                        } else {
                            fallbackDialog(title, message);
                        }
                    } catch (Exception e) {
                        System.err.println("Tray display failed: " + e.getMessage());
                        fallbackDialog(title, message);
                    }
                });
                return;
            } catch (Throwable e) {
                System.err.println("Notification dispatch failed: " + e.getMessage());
            }
        }
        fallbackDialog(title, message);
    }

    /**
     * Fallback to a JavaFX Alert only when a window is visible (a tray-only app
     * must never steal focus with a dialog); otherwise console. Swing on EDT as
     * the last resort.
     */
    private void fallbackDialog(String title, String message) {
        try {
            Runnable showIfVisible = () -> {
                boolean anyWindow = javafx.stage.Window.getWindows().stream()
                        .anyMatch(w -> w.isShowing());
                if (!anyWindow) { System.out.println(title + ": " + message); return; }
                javafx.scene.control.Alert a = new javafx.scene.control.Alert(
                        javafx.scene.control.Alert.AlertType.INFORMATION, message, javafx.scene.control.ButtonType.OK);
                a.setTitle(title);
                a.setHeaderText(title);
                a.show();
            };
            if (Platform.isFxApplicationThread()) showIfVisible.run();
            else Platform.runLater(showIfVisible);
        } catch (Throwable ignored) {
            // Last resort: Swing on EDT
            try {
                javax.swing.SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(null, message, title, JOptionPane.INFORMATION_MESSAGE));
            } catch (Throwable e2) { System.out.println(title + ": " + message); }
        }
    }

    public void remove() {
        // Decide on the EDT: a notification queued just before remove() may add
        // the private icon after an off-EDT check would have returned.
        if (removed) return;
        removed = true;
        TrayIcon target = icon;
        SystemTray trayRef = tray;
        if (target == null || trayRef == null) { addedPrivateIcon = false; return; }
        java.awt.EventQueue.invokeLater(() -> {
            try {
                if (java.util.Arrays.asList(trayRef.getTrayIcons()).contains(target)) trayRef.remove(target);
            } catch (Exception ignored) {}
            addedPrivateIcon = false;
        });
    }
}
