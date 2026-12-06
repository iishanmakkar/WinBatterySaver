package com.batterysaver.view;

import com.batterysaver.constants.AppConstants;
import com.batterysaver.service.SettingsService;
import com.batterysaver.viewmodel.MainViewModel;
import javafx.application.Platform;

import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;

/**
 * System tray manager - AWT SystemTray with Pacekiln menu.
 * Handles: battery icon states, tooltip, power saver toggle, charge limit quick-pick, open/settings/about/exit.
 * <p>
 * Threading contract: AWT objects (SystemTray, TrayIcon, PopupMenu) are created and
 * mutated on the AWT EDT only; JavaFX properties are read on the FX thread only.
 * install() is called on the FX thread but does its AWT work on the EDT.
 */
public class TrayManager {

    private final MainViewModel vm;
    private final Runnable onOpenExpanded;
    private final Runnable onOpenSettings;
    private final Runnable onAbout;
    private final Runnable onExit;
    private final Runnable onTogglePowerSaver;

    private volatile SystemTray tray;
    private volatile TrayIcon icon;
    private CheckboxMenuItem powerItem;
    private Menu chargeMenu;
    // Coalesce bursts of property changes into one EDT update and skip
    // re-rendering the icon image when pct/charging haven't changed.
    private final java.util.concurrent.atomic.AtomicBoolean updateQueued = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicReference<Snapshot> pendingSnapshot =
            new java.util.concurrent.atomic.AtomicReference<>();
    private volatile int lastIconPct = Integer.MIN_VALUE;
    private volatile boolean lastIconCharging;
    private volatile String lastTooltip = "";
    private volatile boolean installed;

    public TrayManager(MainViewModel vm,
                       Runnable onOpenExpanded,
                       Runnable onOpenSettings,
                       Runnable onAbout,
                       Runnable onExit,
                       Runnable onTogglePowerSaver) {
        this.vm = vm;
        this.onOpenExpanded = onOpenExpanded;
        this.onOpenSettings = onOpenSettings;
        this.onAbout = onAbout;
        this.onExit = onExit;
        this.onTogglePowerSaver = onTogglePowerSaver;
    }

    /** True once the tray icon was actually added; false means the app must stay reachable another way. */
    public boolean isInstalled() {
        return installed;
    }

    public boolean install() {
        System.out.println("TrayManager.install: SystemTray.isSupported=" + SystemTray.isSupported());
        if (!SystemTray.isSupported()) {
            System.err.println("SystemTray not supported - tray will not appear");
            return false;
        }

        // Read FX state HERE (install() runs on the FX thread); the AWT part
        // below must never touch JavaFX properties.
        final int startPct = vm.batteryPercentProperty().get();
        final boolean startCharging = vm.chargingProperty().get();
        final boolean startSaver = vm.powerSaverOnProperty().get();
        final int startChargeLimit = vm.getConfig().chargeLimitPercent;
        final String startHeader = headerText();
        final String startTooltip = tooltipText();

        final boolean[] added = {false};
        final Throwable[] failure = {null};
        Runnable awtWork = () -> {
            try {
                tray = SystemTray.getSystemTray();
                System.out.println("Tray icons before: " + tray.getTrayIcons().length);
                // Remove old Pacekiln icons (ghost after crash)
                for (TrayIcon ti : tray.getTrayIcons()) {
                    try {
                        if (ti.getToolTip() != null && ti.getToolTip().contains("Pacekiln")) {
                            System.out.println("Removing stale Pacekiln tray icon");
                            tray.remove(ti);
                        }
                    } catch (Exception ignored) {}
                }

                Image img = createBatteryIcon(startPct, startCharging);
                if (img == null) {
                    System.err.println("Tray icon image creation failed - using fallback");
                    img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
                }
                System.out.println("Tray icon image created: " + img.getWidth(null) + "x" + img.getHeight(null));
                icon = new TrayIcon(img, startTooltip);
                icon.setImageAutoSize(true);
                icon.setToolTip(startTooltip);

                PopupMenu menu = new PopupMenu();

                // Header: 28% - AC: offline (disabled)
                MenuItem header = new MenuItem(startHeader);
                header.setEnabled(false);
                menu.add(header);

                menu.addSeparator();

                powerItem = new CheckboxMenuItem("Power Saver: " + (startSaver ? "ON" : "OFF"));
                powerItem.setState(startSaver);
                powerItem.addItemListener(e -> {
                    if (onTogglePowerSaver != null) onTogglePowerSaver.run();
                    // Update state after toggle
                    Platform.runLater(() -> update());
                });
                menu.add(powerItem);

                MenuItem open = new MenuItem("Open Pacekiln");
                open.addActionListener(e -> Platform.runLater(onOpenExpanded));
                menu.add(open);

                menu.addSeparator();

                chargeMenu = new Menu("Charge limit: " + startChargeLimit + "%");
                for (int v : new int[]{60,70,80,90,100}) {
                    MenuItem mi = new MenuItem(v + "%");
                    final int val = v;
                    mi.addActionListener(e -> {
                        // Disk + Preferences I/O must never block the EDT.
                        Thread t = new Thread(() -> {
                            SettingsService.Config cfg = vm.copyConfigForUpdate();
                            cfg.chargeLimitPercent = val;
                            cfg.ecoQosEnabled = vm.isEcoQosEnabled(); // volatile read: safe off FX
                            if (!vm.commitConfig(cfg)) {
                                showMessage(AppConstants.APP_SHORT_NAME, "Could not save charge limit.");
                            }
                            Platform.runLater(() -> update());
                        }, "tray-charge-save");
                        t.setDaemon(true);
                        t.start();
                    });
                    chargeMenu.add(mi);
                }
                menu.add(chargeMenu);

                menu.addSeparator();

                MenuItem settings = new MenuItem("Settings...");
                settings.addActionListener(e -> Platform.runLater(onOpenSettings));
                menu.add(settings);

                MenuItem about = new MenuItem("About");
                about.addActionListener(e -> Platform.runLater(onAbout));
                menu.add(about);

                menu.addSeparator();

                MenuItem exit = new MenuItem("Exit Pacekiln");
                exit.addActionListener(e -> {
                    if (onExit != null) {
                        // Run cleanup on FX thread; doExit handles the shutdown
                        Platform.runLater(onExit);
                    }
                });
                menu.add(exit);

                icon.setPopupMenu(menu);

                // Single click also opens (WMC behavior: single-click restores), double still works
                icon.addMouseListener(new MouseAdapter() {
                    @Override
                    public void mouseClicked(MouseEvent e) {
                        if (e.getButton() == MouseEvent.BUTTON1) {
                            // Single left click -> open
                            Platform.runLater(() -> {
                                if (onOpenExpanded != null) onOpenExpanded.run();
                            });
                        }
                    }
                });
                // Also handle action (some L&Fs)
                icon.addActionListener(e -> Platform.runLater(() -> {
                    if (onOpenExpanded != null) onOpenExpanded.run();
                }));

                tray.add(icon);
                added[0] = true;
                System.out.println("Tray icon added OK - count now: " + tray.getTrayIcons().length + " tooltip=" + icon.getToolTip());
            } catch (Throwable t) {
                failure[0] = t;
            }
        };

        try {
            if (java.awt.EventQueue.isDispatchThread()) awtWork.run();
            else java.awt.EventQueue.invokeAndWait(awtWork);
        } catch (Exception e) {
            System.err.println("Tray install failed on the EDT: " + e);
            return false;
        }
        if (!added[0]) {
            // No icon: the tray menu can never be reached, so report failure
            // instead of pretending the app can live in the tray.
            System.err.println("Tray add failed: " + failure[0]);
            if (failure[0] != null) failure[0].printStackTrace();
            return false;
        }

        // Bind VM listeners for live update (coalesced - a poll batch fires up to 6 of these).
        // Must happen on the FX thread: install() is called from there.
        vm.batteryPercentProperty().addListener((o, old, p) -> requestUpdate());
        vm.acOnlineProperty().addListener((o, old, v) -> requestUpdate());
        vm.chargingProperty().addListener((o, old, v) -> requestUpdate());
        vm.powerSaverOnProperty().addListener((o, old, v) -> requestUpdate());
        vm.drainLabelProperty().addListener((o, old, v) -> requestUpdate());
        vm.statusLineProperty().addListener((o, old, v) -> requestUpdate());

        // Show initial
        update();
        installed = true;
        return true;
    }

    /** JavaFX values are read on the FX thread and handed to the EDT as a snapshot. */
    private record Snapshot(int pct, boolean charging, boolean acKnown, boolean acOnline,
                            boolean saverOn, int chargeLimit, String tooltip, String header) {}

    private Snapshot snapshot() {
        return new Snapshot(
                vm.batteryPercentProperty().get(),
                vm.chargingProperty().get(),
                vm.acKnownProperty().get(),
                vm.acOnlineProperty().get(),
                vm.powerSaverOnProperty().get(),
                vm.getConfig().chargeLimitPercent,
                tooltipText(),
                headerText());
    }

    /** Coalesce a burst of property changes into EDT updates. Called on the FX thread.
     *  Always stores the newest snapshot; the drain loop picks up snapshots that
     *  arrive while an earlier one is being applied (no stale trailing state). */
    private void requestUpdate() {
        if (icon == null) return;
        pendingSnapshot.set(snapshot());
        if (updateQueued.compareAndSet(false, true)) {
            java.awt.EventQueue.invokeLater(this::drainPendingSnapshot);
        }
    }

    private void drainPendingSnapshot() {
        while (true) {
            updateQueued.set(false);
            Snapshot s = pendingSnapshot.getAndSet(null);
            if (s == null) return;
            applySnapshot(s);
            if (pendingSnapshot.get() == null) return;
        }
    }

    /** Any-thread entry point: snapshot on FX, then apply on the EDT. */
    private void update() {
        if (icon == null) return;
        if (Platform.isFxApplicationThread()) requestUpdate();
        else Platform.runLater(this::requestUpdate);
    }

    /** AWT-only work: never reads JavaFX properties. Runs on the EDT. */
    private void applySnapshot(Snapshot s) {
        TrayIcon i = icon;
        if (i == null) return;
        if (s.pct() != lastIconPct || s.charging() != lastIconCharging) {
            lastIconPct = s.pct();
            lastIconCharging = s.charging();
            Image img = createBatteryIcon(s.pct(), s.charging());
            if (img != null) i.setImage(img);
        }
        // setToolTip is a cross-process Shell_NotifyIcon call: skip unchanged text
        if (!s.tooltip().equals(lastTooltip)) {
            lastTooltip = s.tooltip();
            i.setToolTip(s.tooltip());
        }
        if (i.getPopupMenu() != null && i.getPopupMenu().getItemCount() > 0) {
            MenuItem header = (MenuItem) i.getPopupMenu().getItem(0);
            header.setLabel(s.header());
            if (powerItem != null) {
                powerItem.setLabel("Power Saver: " + (s.saverOn() ? "ON" : "OFF"));
                powerItem.setState(s.saverOn());
            }
            if (chargeMenu != null) {
                chargeMenu.setLabel("Charge limit: " + s.chargeLimit() + "%");
            }
        }
    }

    private String headerText() {
        int pct = vm.batteryPercentProperty().get();
        String pctStr = pct < 0 ? "--" : pct + "%";
        String ac = !vm.acKnownProperty().get() ? "unknown"
                : (vm.acOnlineProperty().get() ? "online" : "offline");
        return pctStr + " - AC: " + ac;
    }

    private String tooltipText() {
        int pct = vm.batteryPercentProperty().get();
        String pctStr = pct < 0 ? "--" : pct + "%";
        String drain = vm.drainLabelProperty().get();
        if (drain == null || drain.isBlank()) drain = vm.statusLineProperty().get();
        if (drain == null) drain = "";
        // Truncate
        if (drain.length() > 40) drain = drain.substring(0, 37) + "...";
        return AppConstants.TRAY_TOOLTIP_PREFIX + " - " + pctStr + (drain.isBlank() ? "" : " (" + drain + ")");
    }

    private Image createBatteryIcon(int pct, boolean charging) {
        return com.batterysaver.util.IconUtil.createAwtBatteryIcon(32, pct, charging);
    }

    public void remove() {
        // SystemTray/TrayIcon are AWT objects: mutate them on the EDT only.
        TrayIcon i = icon;
        SystemTray t = tray;
        icon = null;
        installed = false;
        if (t != null && i != null) {
            // Bounded wait: exit follows immediately, so a queued removal would
            // often never run and leave a ghost icon. Never hang exit on the EDT.
            java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            java.awt.EventQueue.invokeLater(() -> {
                try { t.remove(i); } catch (Exception ignored) {} finally { done.countDown(); }
            });
            try { done.await(500, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
        }
    }

    public void showMessage(String title, String msg) {
        TrayIcon i = icon;
        if (i == null) return;
        java.awt.EventQueue.invokeLater(() -> {
            try { i.displayMessage(title, msg, TrayIcon.MessageType.INFO); } catch (Exception ignored) {}
        });
    }
}
