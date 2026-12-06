package com.batterysaver;

import com.batterysaver.constants.AppConstants;
import com.batterysaver.service.*;
import com.batterysaver.util.ElevationUtil;
import com.batterysaver.util.PortableMode;
import com.batterysaver.util.SingleInstanceGuard;
import com.batterysaver.view.ExpandedView;
import com.batterysaver.view.TrayManager;
import com.batterysaver.view.WindowCoordinator;
import com.batterysaver.viewmodel.MainViewModel;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.stage.Stage;

import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.prefs.Preferences;

public class Main extends Application {

    public static final String VERSION = AppConstants.VERSION;

    private BatteryStatusService batteryService;
    private PowerSaverModeService powerSaver;
    private HotkeyService hotkeyService;
    private volatile IdleDimmingService idleService; // swapped by the apply-settings thread
    private final NotificationService notifier = new NotificationService();
    private final ChargeLimitReminder chargeReminder = new ChargeLimitReminder();
    private BatteryHistoryService historyService; // created in start() after portable detection
    private final BatteryHealthService healthService = new BatteryHealthService();
    private EcoQosThrottleService ecoQosThrottleService;
    private PowerEventsService powerEvents;

    private MainViewModel viewModel;
    private ExpandedView expandedView;
    private TrayManager trayManager;
    private WindowCoordinator windowCoordinator;

    private static volatile PowerSaverModeService instancePowerSaver;
    private static volatile EcoQosThrottleService instanceEcoQos;
    private static volatile MainViewModel instanceViewModel;
    private static volatile IdleDimmingService instanceIdle;

    private ScheduledExecutorService focusPoller;
    private ScheduledExecutorService historyPoller;

    private boolean minimizedArg = false;
    private final java.util.concurrent.atomic.AtomicBoolean shutdownOnce = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicLong settingsApplyGeneration =
            new java.util.concurrent.atomic.AtomicLong();
    private volatile boolean shuttingDown = false;
    private final java.util.concurrent.ExecutorService settingsApplyExecutor =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "apply-settings");
                t.setDaemon(true);
                return t;
            });
    private boolean firstCloseToTray = true;
    private Stage expandedStage;

    @Override
    public void start(Stage primaryStage) {
        Platform.setImplicitExit(false);
        // Pacekiln must NEVER keep the system awake. Clear execution-state; never set ES_SYSTEM_REQUIRED/ES_DISPLAY_REQUIRED.
        try { com.batterysaver.interop.Kernel32Ext.INSTANCE.SetThreadExecutionState(com.batterysaver.interop.Kernel32Ext.ES_CONTINUOUS); } catch (Throwable ignored) {}
        // primaryStage is unused (hidden) - we use our own borderless stages
        primaryStage.hide();

        List<String> raw = getParameters().getRaw();
        minimizedArg = raw.stream().anyMatch(a -> a.equalsIgnoreCase("--minimized") || a.equalsIgnoreCase("-minimized"));

        boolean isPortable = PortableMode.isPortable(raw);
        historyService = new BatteryHistoryService(); // portable-aware path (arg already cached)
        SettingsService.Config cfg = SettingsService.load();

        // Undo power-plan/brightness changes left by a crash or forced kill
        // (taskkill /F runs no shutdown hooks). Before any poller starts.
        try {
            PowerOwnershipJournal.reconcile(new PowerPlanService(), new BrightnessService());
        } catch (Throwable t) {
            System.err.println("Power ownership recovery failed: " + t.getMessage());
        }

        // Services
        batteryService = new BatteryStatusService();

        // Event-driven power notifications (documented Win32 API): AC/percent/
        // display/away-mode/saver/plan changes and suspend/resume. The 5 s
        // pollers stay as a safety net, but transitions are now seen instantly.
        powerEvents = new PowerEventsService();
        powerEvents.start(ev -> {
            switch (ev) {
                case AC_OR_BATTERY, BATTERY_PERCENT, POWER_STATUS_CHANGED, BATTERY_SAVER ->
                        BatteryStatusService.refreshNow();
                case RESUME -> {
                    IdleDimmingService idle = idleService;
                    if (idle != null) idle.onResume();
                }
                default -> { }
            }
        });
        powerSaver = new PowerSaverModeService();
        instancePowerSaver = powerSaver;

        if (cfg.idleDimmingEnabled) {
            try {
                idleService = new IdleDimmingService(new BrightnessService(), cfg.idleMinutes, cfg.dimPercent, 100);
                instanceIdle = idleService;
                idleService.start();
            } catch (Exception e) {
                System.err.println("IdleDimming failed: " + e.getMessage());
            }
        }
        ModernStandbyService msService = new ModernStandbyService();

        // Single consolidated EcoQoS engine (Efficiency Mode). NOT started here: the
        // vm-poller auto-starts it on its first tick (immediate) when the SAVED setting
        // allows it and we're on battery / Power Saver - a user who disabled EcoQoS in
        // Settings never gets throttling after a restart. Gaming-safe + kernel-safe by
        // construction (see EcoQosThrottleService + SafetyPolicy).
        ecoQosThrottleService = new EcoQosThrottleService();
        ecoQosThrottleService.setUserWhitelist(cfg.ecoQosWhitelistStr);
        instanceEcoQos = ecoQosThrottleService;

        viewModel = new MainViewModel(cfg, historyService, healthService, powerSaver, msService, ecoQosThrottleService);
        instanceViewModel = viewModel;

        // Window coordinator - single owner for visibility + positioning
        windowCoordinator = new WindowCoordinator();

        // Expanded view (main window)
        expandedView = new ExpandedView(viewModel, historyService, healthService,
                this::hideToTray,
                this::showExpanded,
                this::applySettingsLive,
                this::restartAsAdministrator);

        expandedStage = expandedView.createStage();
        windowCoordinator.setStage(expandedStage);

        // Tray - install immediately on FX thread
        trayManager = new TrayManager(viewModel,
                this::showExpanded,          // Open Pacekiln
                this::showSettingsTab,       // Settings...
                this::showAboutTab,          // About
                this::doExit,                // Exit Pacekiln
                this::togglePowerSaver);
        boolean trayOk = false;
        try {
            trayOk = trayManager.install();
        } catch (Exception e) {
            System.err.println("Tray install failed: " + e.getMessage());
        }
        final boolean trayAvailable = trayOk;

        // Sudden-drop detection -> user-visible toast (was console-only)
        viewModel.setSuddenDropListener(msg -> notifier.showWarning("Sudden battery drop", msg));
        // Low-battery auto Power Saver -> user-visible toast
        viewModel.setAutoSaverListener(msg -> notifier.showInfo("Power Saver enabled automatically", msg));

        // When the main window is hidden, action errors (e.g. Power Saver blocked by
        // policy) surface as a tray toast; ExpandedView shows the alert when visible.
        viewModel.actionErrorProperty().addListener((o, old, err) -> {
            if (err != null && !err.isBlank() && expandedStage != null
                    && (!expandedStage.isShowing() || expandedStage.isIconified())) {
                trayManager.showMessage("Pacekiln action failed", err);
            }
        });

        // Hotkey
        hotkeyService = new HotkeyService(this::togglePowerSaver);
        try {
            hotkeyService.register(cfg.hotkeyModifiers, cfg.hotkeyVk, this::togglePowerSaver);
        } catch (Exception e) {
            System.err.println("Hotkey register failed: " + e.getMessage());
        }

        // History append poller - live, all timings, adaptive
        historyPoller = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "history-poller");
            t.setDaemon(true);
            return t;
        });
        historyPoller.scheduleAtFixedRate(() -> {
            try {
                var b = BatteryStatusService.getLastStatus();
                if (!b.isAcKnown() || b.isNoBatteryFlag() || b.getPercent() < 0) return;
                var liveConfig = viewModel.getConfig();
                int pct = b.getPercent();
                boolean onAc = b.isOnAC();
                boolean isCharging = b.isChargingFlag() || (onAc && pct >= 0 && pct < 100);
                appendHistoryThrottled(pct, onAc);
                if (liveConfig.chargeLimitEnabled) {
                    chargeReminder.check(pct, isCharging, liveConfig.chargeLimitPercent, notifier);
                }
                checkLowBattery(pct, onAc, liveConfig);
            } catch (Throwable e) {
                // Throwable, like the other pollers: an Error escaping a
                // scheduleAtFixedRate task cancels it forever.
                System.err.println("history poll error: " + e.getMessage());
            }
        }, 5, 30, TimeUnit.SECONDS);
        // Seed the history on a background thread through the SAME throttle path so
        // the poller's first tick doesn't append a duplicate sample and no file I/O
        // happens on the FX thread
        Thread historySeed = new Thread(() -> {
            // 30-day trim reads/rewrites the whole CSV: never on the FX thread.
            try { historyService.trimTo30Days(); } catch (Exception ignored) {}
            try {
                var b = BatteryStatusService.getLastStatus();
                if (b.isAcKnown() && !b.isNoBatteryFlag() && b.getPercent() >= 0)
                    appendHistoryThrottled(b.getPercent(), b.isOnAC());
            } catch (Exception ignored) {}
        }, "history-seed");
        historySeed.setDaemon(true);
        historySeed.start();

        // Focus poll for single instance
        focusPoller = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "focus-poller"); t.setDaemon(true); return t;
        });
        focusPoller.scheduleAtFixedRate(() -> {
            try {
                var flag = SingleInstanceGuard.getFocusFlagPath();
                if (Files.exists(flag)) {
                    // The flag is a bare timestamp: if its writer already exited,
                    // acting on it would falsely claim another instance exists.
                    long ageMs = Long.MAX_VALUE;
                    try { ageMs = System.currentTimeMillis() - Long.parseLong(Files.readString(flag).trim()); } catch (Exception ignored) {}
                    Files.deleteIfExists(flag);
                    if (ageMs >= 0 && ageMs < 30_000) {
                        Platform.runLater(() -> {
                            showExpanded();
                            trayManager.showMessage(AppConstants.APP_SHORT_NAME, "Already running - focused existing window.");
                        });
                    }
                }
            } catch (Exception ignored) {}
        }, 5, 5, TimeUnit.SECONDS); // focus flag is rare; 2s meant 43k file stats/day

        expandedStage.setOnCloseRequest(ev -> {
            ev.consume();
            if (!trayManager.isInstalled()) {
                // No tray icon: hiding would make the app unreachable.
                doExit();
                return;
            }
            hideToTray();
            if (firstCloseToTray) {
                firstCloseToTray = false;
                try {
                    Preferences prefs = Preferences.userNodeForPackage(Main.class);
                    boolean shown = prefs.getBoolean("trayToastShown", false);
                    if (!shown) {
                        prefs.putBoolean("trayToastShown", true);
                        Platform.runLater(() -> trayManager.showMessage(AppConstants.APP_SHORT_NAME, "Pacekiln is running in system tray. Click tray icon to open."));
                    }
                } catch (Exception ignored) {}
            }
        });

        // Show logic: if --minimized AND the tray icon really exists, start silently;
        // otherwise show the window - a hidden app with no tray cannot be reopened.
        if (minimizedArg && trayAvailable) {
            System.out.println("Starting minimized to system tray (--minimized)");
        } else {
            if (minimizedArg) System.err.println("Tray unavailable - showing window despite --minimized");
            Platform.runLater(() -> windowCoordinator.showExpanded());
        }

        // Self-heal autostart on every launch: if the user wants auto-start, the
        // HKCU Run entry must exist and point at THIS exe (survives app moves and
        // updates that change the install path). Previously a stale entry pointing
        // at an old location silently stopped working while Settings still showed ON.
        Thread autostartHeal = new Thread(() -> {
            try {
                String exe = com.batterysaver.util.AppExe.currentExePath();
                boolean wants = viewModel != null ? viewModel.getConfig().autoStart : cfg.autoStart;
                if (!isPortable && exe != null) new StartupService().ensureRegistered(exe, wants);
            } catch (Exception e) {
                System.err.println("Autostart self-heal failed: " + e.getMessage());
            }
        }, "autostart-heal");
        autostartHeal.setDaemon(true);
        autostartHeal.start();

        // Update check ONLY when the user asks for it (Settings -> "Check for
        // updates now"). No automatic/network checks at startup: silent tray app
        // must never phone home on its own.
    }

    private void showExpanded() {
        Platform.runLater(() -> windowCoordinator.showExpanded());
    }

    /** Applies newly saved settings without a restart: hotkey re-registration
     *  and idle-dimming enable/disable/threshold updates. */
    /**
     * Restart the app with an Administrator token so EcoQoS can also throttle
     * elevated and background-service processes (Windows blocks OpenProcess on
     * those for normal-user apps). Frees the single-instance lock for the
     * elevated copy; if the user declines the UAC prompt, re-acquires it.
     */
    private void restartAsAdministrator() {
        if (ElevationUtil.isRunningElevated()) return; // nothing to do
        Thread t = new Thread(() -> {
            SingleInstanceGuard.release(); // let the elevated copy acquire the lock
            boolean launched;
            try {
                launched = ElevationUtil.launchElevated();
            } catch (Exception e) {
                launched = false;
            }
            if (launched) {
                System.out.println("Restart as Administrator: elevated instance launched - exiting this one");
                // doExit touches the JavaFX Stage: it must run on the FX thread.
                Platform.runLater(this::doExit);
            } else {
                // UAC declined or unavailable - keep running as the only instance.
                boolean reacquired;
                try { reacquired = SingleInstanceGuard.acquire(); } catch (Exception ignored) { reacquired = false; }
                if (!reacquired) {
                    // Another instance took the lock during the prompt: don't run
                    // as an unlocked duplicate - focus the owner and exit.
                    SingleInstanceGuard.signalFocus();
                    Platform.runLater(this::doExit);
                    return;
                }
                Platform.runLater(() -> {
                    if (trayManager != null) {
                        trayManager.showMessage(AppConstants.APP_SHORT_NAME,
                                "Restart as Administrator cancelled or unavailable - continuing as normal user.");
                    }
                });
            }
        }, "elevate-restart");
        t.setDaemon(true);
        t.start();
    }

    private void applySettingsLive() {
        SettingsService.Config cfg = viewModel != null ? viewModel.getConfig() : null;
        if (cfg == null || shuttingDown) return;
        long generation = settingsApplyGeneration.incrementAndGet();
        // Single-thread executor + generation: rapid saves apply in order, only
        // the latest generation takes effect, and shutdown can cancel pending work.
        settingsApplyExecutor.submit(() -> {
            if (shuttingDown || generation != settingsApplyGeneration.get()) return;
            try {
                if (hotkeyService != null) hotkeyService.register(cfg.hotkeyModifiers, cfg.hotkeyVk, this::togglePowerSaver);
            } catch (Exception e) {
                System.err.println("Hotkey re-register failed: " + e.getMessage());
            }
            if (shuttingDown || generation != settingsApplyGeneration.get()) return;
            try {
                if (cfg.idleDimmingEnabled) {
                    if (idleService == null) {
                        IdleDimmingService svc = new IdleDimmingService(new BrightnessService(), cfg.idleMinutes, cfg.dimPercent, 100);
                        idleService = svc;
                        instanceIdle = svc;
                        svc.start();
                        // Re-check: shutdown may have read idleService before this assignment.
                        if (shuttingDown) {
                            svc.stop();
                            if (idleService == svc) { idleService = null; instanceIdle = null; }
                        }
                    } else {
                        idleService.updateSettings(cfg.idleMinutes, cfg.dimPercent);
                    }
                } else if (idleService != null) {
                    IdleDimmingService svc = idleService;
                    idleService = null;
                    instanceIdle = null;
                    svc.stop();
                }
            } catch (Exception e) {
                System.err.println("Idle settings apply failed: " + e.getMessage());
            }
        });
    }

    private void showSettingsTab() {
        showExpanded();
        expandedView.selectTab("Settings");
    }

    private void showAboutTab() {
        showExpanded();
        expandedView.selectTab("About");
    }

    private void hideToTray() {
        Platform.runLater(() -> {
            windowCoordinator.hideAll();
            if (firstCloseToTray) {
                firstCloseToTray = false;
                try {
                    Preferences prefs = Preferences.userNodeForPackage(Main.class);
                    boolean shown = prefs.getBoolean("trayToastShown", false);
                    if (!shown) {
                        prefs.putBoolean("trayToastShown", true);
                        if (trayManager != null) {
                            trayManager.showMessage(AppConstants.APP_SHORT_NAME, "Pacekiln is running in system tray. Click tray icon to open.");
                        }
                    }
                } catch (Exception ignored) {}
            }
        });
    }

    private void togglePowerSaver() {
        // VM runs the heavy work on its own background thread; failures are
        // surfaced via actionErrorProperty (alert when visible, tray toast when not)
        if (viewModel != null) viewModel.togglePowerSaver();
    }

    private void doExit() {
        // Save window position if the window is showing (hideAll persists it)
        try { if (windowCoordinator != null) windowCoordinator.hideAll(); } catch (Exception ignored) {}
        // Restoration spawns powercfg/PowerShell and waits on locks held by
        // workers: never do that on the FX thread (the window would freeze).
        Thread t = new Thread(() -> {
            shutdownServices();
            System.exit(0);
        }, "wbs-exit");
        t.setDaemon(false);
        t.start();
    }

    private long lastHistoryMs = 0;
    private int lastHistoryPct = -999;
    private boolean lowNotified = false;
    private boolean criticalNotified = false;

    /** Low/critical battery toasts with separate re-arm flags so a critical alert
     *  can still fire after the low alert while the battery keeps sinking.
     *  Each re-arms once the level recovers 5% above its threshold or AC connects. */
    private void checkLowBattery(int pct, boolean onAc, SettingsService.Config cfg) {
        if (pct < 0) return;
        if (onAc) {
            lowNotified = false;
            criticalNotified = false;
            return;
        }
        if (pct <= cfg.criticalBatteryThreshold) {
            if (!criticalNotified) {
                notifier.showWarning("Battery critical", pct + "% remaining - plug in your charger now.");
                criticalNotified = true;
            }
            lowNotified = true; // low was already implied on the way down
        } else if (pct <= cfg.lowBatteryThreshold) {
            if (!lowNotified) {
                notifier.showInfo("Battery low", pct + "% remaining - consider plugging in.");
                lowNotified = true;
            }
            if (pct > cfg.criticalBatteryThreshold + 5) criticalNotified = false;
        } else {
            if (pct > cfg.lowBatteryThreshold + 5) lowNotified = false;
            if (pct > cfg.criticalBatteryThreshold + 5) criticalNotified = false;
        }
    }

    private synchronized void appendHistoryThrottled(int pct, boolean onAC) {
        if (pct < 0) return;
        long now = System.currentTimeMillis();
        boolean changed = pct != lastHistoryPct;
        // Adaptive: record more frequently when on battery (30s) to catch sudden drops, 60s when on AC (low overhead)
        long interval = onAC ? 60_000 : 30_000;
        boolean timeDue = (now - lastHistoryMs) >= interval;
        if (changed || timeDue) {
            historyService.append(pct, onAC);
            lastHistoryMs = now;
            lastHistoryPct = pct;
        }
    }

    @Override
    public void stop() {
        shutdownServices();
    }

    /** Single central shutdown path - must un-throttle everything we touched
     *  (EcoQoS persists after our exit, so stop() is mandatory, not optional). */
    private void shutdownServices() {
        if (!shutdownOnce.compareAndSet(false, true)) return; // idempotent: doExit + stop + shutdown hook
        shuttingDown = true;
        settingsApplyGeneration.incrementAndGet();
        try { settingsApplyExecutor.shutdownNow(); } catch (Exception ignored) {}
        try { if (viewModel != null) viewModel.stop(); } catch (Exception ignored) {}
        try { if (ecoQosThrottleService != null) ecoQosThrottleService.stop(); } catch (Exception ignored) {}
        try { if (hotkeyService != null) hotkeyService.unregister(); } catch (Exception ignored) {}
        try { if (idleService != null) idleService.stop(); } catch (Exception ignored) {}
        // Restore OS state WE changed: Power Saver scheme + brightness + idle dim.
        // Nothing we did to the system outlives us; user's originals are restored.
        try { if (powerSaver != null) powerSaver.disable(); } catch (Exception ignored) {}
        try { if (powerEvents != null) powerEvents.stop(); } catch (Exception ignored) {}
        try { if (batteryService != null) batteryService.stop(); } catch (Exception ignored) {}
        try { ProcessUsageService.stopSampling(); } catch (Exception ignored) {}
        if (historyPoller != null) historyPoller.shutdownNow();
        if (focusPoller != null) focusPoller.shutdownNow();
        // Every call guarded: an AWT hiccup here must never skip
        // SingleInstanceGuard.release() below
        try { if (trayManager != null) trayManager.remove(); } catch (Exception ignored) {}
        try { notifier.remove(); } catch (Exception ignored) {}
        SingleInstanceGuard.release();
    }

    public static void main(String[] args) {
        // File logging + uncaught-exception handler first: the packaged launcher
        // has no console, so every diagnostic would otherwise be discarded.
        try { com.batterysaver.util.AppLog.install(java.util.List.of(args)); } catch (Throwable ignored) {}
        // Preview / screenshot harness: render real UI, change nothing, no fabricated data.
        if (ScreenshotMode.requested(args)) { ScreenshotMode.launch(args); return; }
        // Last-ditch: on JVM shutdown, restore anything we changed on the OS.
        // Same order as shutdownServices: stop producers first, then restore.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { if (Main.instanceViewModel != null) Main.instanceViewModel.stop(); } catch (Throwable ignored) {}
            try { if (Main.instanceIdle != null) Main.instanceIdle.stop(); } catch (Throwable ignored) {}
            try { if (Main.instancePowerSaver != null) Main.instancePowerSaver.disable(); } catch (Throwable ignored) {}
            // EcoQoS is a per-target-process setting: it outlives us on a hard exit,
            // so restore it here too (guarded; stop() is idempotent).
            try { if (Main.instanceEcoQos != null) Main.instanceEcoQos.stop(); } catch (Throwable ignored) {}
        }, "wbs-restore-shutdown"));
        // Cache portable detection from argv first so the lock/history paths agree.
        try { PortableMode.isPortable(java.util.List.of(args)); } catch (Throwable ignored) {}
        boolean ok = SingleInstanceGuard.acquire();
        if (!ok) {
            SingleInstanceGuard.signalFocus();
            System.out.println("Another Pacekiln instance is already running - signaling focus and exiting.");
            System.exit(0);
        }
        launch(args);
    }
}
