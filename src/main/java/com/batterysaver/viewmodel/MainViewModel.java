package com.batterysaver.viewmodel;

import com.batterysaver.model.Battery;
import com.batterysaver.service.*;
import javafx.application.Platform;
import javafx.beans.property.*;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Shared ViewModel for Compact + Expanded views.
 * Holds observable state, delegates to existing services (no logic rewrite).
 */
public class MainViewModel {

    // Battery
    private final IntegerProperty batteryPercent = new SimpleIntegerProperty(-1);
    private final BooleanProperty acOnline = new SimpleBooleanProperty(false);
    // Real states: no battery (desktop/AC-only) + whether AC is known (not "unknown").
    private final BooleanProperty noBattery = new SimpleBooleanProperty(false);
    private final BooleanProperty acKnown = new SimpleBooleanProperty(false);
    /** Windows' own Battery/Energy Saver status, independent of WBS's Power Saver plan. */
    private final BooleanProperty windowsBatterySaverOn = new SimpleBooleanProperty(false);
    private final BooleanProperty charging = new SimpleBooleanProperty(false);
    private final StringProperty statusLine = new SimpleStringProperty("Checking...");
    private final StringProperty drainLabel = new SimpleStringProperty("");
    private final StringProperty timeRemaining = new SimpleStringProperty("");

    // Power saver
    private final BooleanProperty powerSaverOn = new SimpleBooleanProperty(false);
    /** User intent / master switch for EcoQoS (Settings checkbox + button state source). */
    private final BooleanProperty ecoQosEnabled = new SimpleBooleanProperty(true);
    /** ACTUAL service state (is the throttling engine running right now). The UI
     *  binds to this, not to the intent, so it can never claim "ON" while stopped. */
    private final BooleanProperty ecoQosRunning = new SimpleBooleanProperty(false);
    private final IntegerProperty throttledCount = new SimpleIntegerProperty(0);
    // Volatile mirror: the poller thread must never read a JavaFX property.
    private volatile boolean ecoQosEnabledFlag;
    /** Last action error (user-visible); blank when the last action succeeded. */
    private final StringProperty actionError = new SimpleStringProperty("");

    // Health
    private final StringProperty healthText = new SimpleStringProperty("Health: checking...");
    private final StringProperty healthDetail = new SimpleStringProperty("");
    private final BooleanProperty healthLoading = new SimpleBooleanProperty(false);
    private final StringProperty standbyNote = new SimpleStringProperty("");
    private final IntegerProperty healthPercent = new SimpleIntegerProperty(-1);
    private final StringProperty healthShort = new SimpleStringProperty("Checking...");

    // Processes
    private final ObservableList<ProcessRow> processRows = FXCollections.observableArrayList();
    public record ProcessRow(String name, double cpu) {}

    // Settings passthrough (backed by SettingsService.Config).
    // volatile: updateConfig() swaps the object from the FX thread while the
    // vm-poller thread reads it.
    private volatile SettingsService.Config config;

    // Services
    private final BatteryHistoryService historyService;
    private final BatteryHealthService healthService;
    private final PowerSaverModeService powerSaverService;
    private final ModernStandbyService modernStandbyService;
    private final PowerPlanService powerPlanService;
    private final EcoQosThrottleService ecoQosThrottleService;
    private final WakeLockService wakeLockService = new WakeLockService();
    private final CauseFinderService causeFinder;
    private final StringProperty wakeLockNote = new SimpleStringProperty("");

    private ScheduledExecutorService poller;
    // AC transition tracking - baseline is unknown until the first poll, so launching
    // on battery does NOT fire the "just unplugged" auto-saver
    private boolean wasAcOnlineKnown = false;
    private boolean wasAcOnline = true;
    private int pollTick = 0;
    private int lastPctForDrop = -1;
    // True when the window is showing; gates UI-only work (process list) and process sampling.
    private volatile boolean windowVisible = true;
    // True only while the Processes tab is selected; gates process-row recomputation.
    private volatile boolean processesTabVisible = false;
    private long lastDropCheckMs = 0;
    // True when the poller auto-started EcoQoS (vs the user starting it manually).
    // The poller only auto-STOPS what it auto-started - a manual "ON" is authoritative.
    private volatile boolean ecoQosAutoStarted = false;
    // Serializes copy->save->swap config commits (Settings FX handler + tray EDT).
    private final Object configLock = new Object();
    // Auto Power Saver at low battery: one-shot per discharge below the threshold;
    // re-arms when the battery recovers 5% above it (or AC connects).
    private volatile boolean autoSaverFired = false;
    /** True when the auto-saver itself applied Power Saver, so plug-in may undo it. */
    private volatile boolean autoSaverPlanApplied = false;
    private long lastAutoSaverAttemptMs = 0;
    // Set by Main; receives sudden-drop messages for user-visible notification.
    private volatile Consumer<String> suddenDropListener;
    // Set by Main; receives auto-saver notifications ("Power Saver enabled at 18%").
    private volatile Consumer<String> autoSaverListener;
    // Serializes togglePowerSaver executions (button double-clicks, hotkey + poller).
    private final AtomicBoolean toggleInFlight = new AtomicBoolean(false);
    // Serializes manual EcoQoS toggles (rapid ON/OFF clicks must not reorder) and
    // lets the poller tell manual ownership apart from auto-start ownership.
    private final java.util.concurrent.ExecutorService ecoQosToggleExecutor =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "ecoqos-toggle");
                t.setDaemon(true);
                return t;
            });
    private final java.util.concurrent.atomic.AtomicLong ecoQosManualGeneration =
            new java.util.concurrent.atomic.AtomicLong();
    private String lastPublishedKey;
    // Preview/screenshot mode: no polling, no power reads, no OS changes, NO fabricated data.
    private volatile boolean preview = false;

    public MainViewModel(SettingsService.Config cfg,
                         BatteryHistoryService historyService,
                         BatteryHealthService healthService,
                         PowerSaverModeService powerSaverService,
                         ModernStandbyService standbyService,
                         EcoQosThrottleService ecoQosThrottleService) {
        this(cfg, historyService, healthService, powerSaverService, standbyService, ecoQosThrottleService, false);
    }

    private MainViewModel(SettingsService.Config cfg,
                         BatteryHistoryService historyService,
                         BatteryHealthService healthService,
                         PowerSaverModeService powerSaverService,
                         ModernStandbyService standbyService,
                         EcoQosThrottleService ecoQosThrottleService,
                         boolean preview) {
        this.preview = preview;
        this.config = cfg;
        this.historyService = historyService;
        this.healthService = healthService;
        this.powerSaverService = powerSaverService;
        this.modernStandbyService = standbyService;
        this.powerPlanService = powerSaverService.getPowerPlanService();
        this.ecoQosThrottleService = ecoQosThrottleService != null ? ecoQosThrottleService : new EcoQosThrottleService();
        this.causeFinder = new CauseFinderService(historyService);
        // Runtime EcoQoS master switch starts from the SAVED setting - a user who
        // disabled EcoQoS must not get throttling back after a restart
        this.ecoQosEnabled.set(cfg.ecoQosEnabled);
        this.ecoQosEnabledFlag = cfg.ecoQosEnabled;
        // Keep the thread-safe mirror in sync however the property changes
        // (Status button, Settings checkbox binding, poller).
        this.ecoQosEnabled.addListener((o, old, v) -> this.ecoQosEnabledFlag = v);
        // Low-battery auto-saver is one-shot per discharge (autoSaverFired starts
        // false on purpose: launching already below the threshold SHOULD engage it -
        // it is a max-runtime safety net, and the 5s poll cadence is grace enough).
        // One-shot background init: sync to real OS power-plan state (not a cached
        // flag) and read the standby note. Both can spawn powercfg for seconds, so
        // they must never run on the FX thread before the first paint.
        Thread standbyInit = new Thread(() -> {
            if (!preview) {
                try {
                    String cur = powerPlanService.getActivePlanGuid();
                    boolean isSaver = powerPlanService.isPowerSaverGuid(cur);
                    Platform.runLater(() -> powerSaverOn.set(isSaver));
                } catch (Exception e) {
                    boolean active = powerSaverService.isActive();
                    Platform.runLater(() -> powerSaverOn.set(active));
                }
            }
            try {
                String note = modernStandbyService.getNote();
                if (note != null) Platform.runLater(() -> standbyNote.set(note));
            } catch (Exception ignored) {}
        }, "standby-init");
        standbyInit.setDaemon(true);
        if (!preview) standbyInit.start();

        if (!preview) startPolling();
    }

    private void startPolling() {
        poller = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "vm-poller");
            t.setDaemon(true);
            return t;
        });
        poller.scheduleAtFixedRate(() -> {
            try {
                pollTick++;
                Battery b = BatteryStatusService.getLastStatus();
                int pct = b.getPercent();
                boolean ac = b.isOnAC();
                boolean ch = b.isChargingFlag();
                boolean fullscreenGaming = com.batterysaver.util.GamingGuard.isGamingFullscreen();
                if (fullscreenGaming) powerSaverService.suspendForGaming();
                else if (b.isAcKnown()) powerSaverService.resumeAfterGaming(ac);
                // AC unknown (255): defer resume until AC state is known again.

                // BatteryLifeTime is the DISCHARGE estimate; it is invalid while charging,
                // so never present it as "time to full"
                int remaining = b.getRemainingSeconds();
                String timeStr = "";
                if (b.isAcKnown() && !ac && !b.isNoBatteryFlag() && remaining > 0 && remaining < Integer.MAX_VALUE) {
                    int h = remaining / 3600;
                    int m = (remaining % 3600) / 60;
                    if (h > 0) timeStr = h + "h " + m + "m";
                    else timeStr = m + "m";
                }

                // History trend - ONE read per tick (BatteryHistoryService caches parsed entries)
                int drained = historyService.drainedInLastHour();
                String drain;
                String fStatus;
                if (b.isNoBatteryFlag()) { fStatus = drain = "No battery detected"; }
                else if (!b.isAcKnown()) { fStatus = drain = "Power source unknown"; }
                else if (ac && pct >= 100) { fStatus = "Fully charged"; drain = "Fully charged"; }
                else if (ac && ch && pct >= 0) {
                    fStatus = "Charging"; drain = "Charging";
                } else if (ac) { fStatus = drain = "Plugged in"; } else {
                    if (drained > 0) {
                        fStatus = "Observed drop: " + drained + " percentage points in the last hour";
                        drain = fStatus;
                    } else if (drained == 0) {
                        fStatus = "Battery stable";
                        drain = "Stable";
                    } else {
                        fStatus = ac ? "AC online" : "On battery";
                        drain = fStatus;
                    }
                    if (!timeStr.isEmpty() && !ac) {
                        drain += " - " + timeStr + " left";
                    }
                }

                // Auto-saver AC transitions.
                // Note: justUnplugged = (was AC, now battery); justPluggedIn = (was battery, now AC).
                boolean justUnplugged = b.isAcKnown() && wasAcOnlineKnown && wasAcOnline && !ac;
                boolean justPluggedIn = b.isAcKnown() && wasAcOnlineKnown && !wasAcOnline && ac;
                // Keep the last KNOWN state across AC-unknown ticks: overwriting it
                // with "unknown" permanently loses that plug/unplug transition.
                if (b.isAcKnown()) {
                    wasAcOnlineKnown = true;
                    wasAcOnline = ac;
                }
                if (ac && b.isAcKnown()) { autoSaverFired = false; lastAutoSaverAttemptMs = 0; }
                // A threshold of 0 is the explicit "disabled" setting. Do not
                // force a plan change merely because AC state changed.
                boolean autoSaverEnabled = config.autoSaverAtPercent > 0;
                if (justUnplugged && autoSaverEnabled && !b.isNoBatteryFlag() && b.isAcKnown()
                        && b.getPercent() >= 0 && b.getPercent() <= config.autoSaverAtPercent) {
                    try {
                        String cur2 = powerPlanService.getActivePlanGuid();
                        boolean isAlreadySaver = powerPlanService.isPowerSaverGuid(cur2);
                        if (!isAlreadySaver) {
                            powerSaverService.enable(config.dimPercent);
                            autoSaverPlanApplied = powerSaverService.isActive();
                            System.out.println("Auto-saver: enabled Power Saver on unplug");
                        }
                    } catch (Exception e) {
                        System.err.println("Auto-saver failed: " + e.getMessage());
                    }
                } else if (justPluggedIn && autoSaverEnabled) {
                    try {
                        // Only undo what the auto-saver applied: a Power Saver the
                        // USER turned on must survive plugging in.
                        if (autoSaverPlanApplied && powerSaverService.isActive()) {
                            powerSaverService.disable();
                            System.out.println("Auto-saver: disabled Power Saver on AC reconnect");
                        }
                        autoSaverPlanApplied = false;
                    } catch (Exception ignored) {}
                }

                // Sudden drop detection: maintain a rolling baseline while on battery;
                // alert when the battery fell >= 3% within a 5-minute window. Baseline is
                // armed even at app start on battery (first poll seeds it).
                String suddenMsg = null;
                long nowMs = System.currentTimeMillis();
                if (ac || pct < 0) {
                    // While charging/unknown, keep the baseline fresh
                    lastPctForDrop = pct;
                    lastDropCheckMs = nowMs;
                } else if (lastPctForDrop < 0) {
                    lastPctForDrop = pct;
                    lastDropCheckMs = nowMs;
                } else {
                    int drop = lastPctForDrop - pct;
                    long windowMs = nowMs - lastDropCheckMs;
                    if (drop >= 3 && windowMs <= 5 * 60 * 1000L) {
                        Map<String, Double> top = ProcessUsageService.getTopCpuProcesses(1);
                        String topName = top.isEmpty() ? "unknown" : top.keySet().iterator().next();
                        suddenMsg = String.format("Sudden drop %d%% detected! Top drainer: %s (%.1f%% CPU)", drop, topName, top.isEmpty() ? 0 : top.values().iterator().next());
                        lastPctForDrop = pct;
                        lastDropCheckMs = nowMs;
                    } else if (drop < 0 || windowMs > 5 * 60 * 1000L) {
                        // Level rose again or window expired without a qualifying drop - re-arm
                        lastPctForDrop = pct;
                        lastDropCheckMs = nowMs;
                    }
                }
                final String fSudden = suddenMsg;

                // NOTE: no periodic battery-health report here. `powercfg /batteryreport`
                // is expensive (spawns a process + writes/parses a temp HTML file); it
                // only runs on the Health tab / manual refresh, never while hidden in
                // tray. Keeps our own power + disk overhead minimal.

                final String fDrain = drain;
                final String fTime = timeStr;
                final String fStatusFinal = fStatus;
                final int fPct = pct;
                final boolean fAc = ac;
                final boolean fCh = ch;
                final boolean fNoBattery = b.isNoBatteryFlag();
                final boolean fAcKnown = b.isAcKnown();
                final boolean fWindowsBatterySaver = b.isBatterySaverFlag();
                // Real-time power plan sync (non-blocking, timeout handled in service)
                boolean isSaver = false;
                try {
                    String cur = powerPlanService.getActivePlanGuid();
                    // null = genuinely unknown (JNA and powercfg both failed):
                    // fall back to the service's own ownership view instead of
                    // publishing a false "not saver".
                    isSaver = cur != null ? powerPlanService.isPowerSaverGuid(cur)
                                          : powerSaverService.isActiveReal();
                } catch (Exception ignored) {
                    isSaver = powerSaverService.isActiveReal();
                }

                // Auto Power Saver at low battery (max-runtime safety net): when
                // discharging at/below the configured %, enable Power Saver once.
                // This also drags EcoQoS in: wantAuto below includes saver state, so
                // ALL eligible background apps drop into Efficiency Mode too. Re-arms
                // after a 5% recovery so a bounce-back can trigger it again.
                String autoSaverMsg = null;
                SettingsService.Config pollCfg = config;
                // Only trust "on battery" once the battery state is CONFIRMED (pct >= 0).
                // The pre-first-poll default (ac=false, pct=-1) must not count as
                // "on battery" - that briefly auto-throttled desktops/AC machines at startup.
                boolean onBatteryConfirmed = !fNoBattery && fAcKnown && !fAc && fPct >= 0;
                if (pollCfg.autoSaverAtPercent > 0 && onBatteryConfirmed) {
                    int threshold = pollCfg.autoSaverAtPercent;
                    long nowAttempt = System.currentTimeMillis();
                    // A fullscreen game must not consume the one-shot: retry once the
                    // game ends (still below threshold) instead of skipping the rest
                    // of the discharge. Failed attempts also back off 60s.
                    if (!autoSaverFired && fPct <= threshold && !fullscreenGaming
                            && nowAttempt - lastAutoSaverAttemptMs >= 60_000) {
                        lastAutoSaverAttemptMs = nowAttempt;
                        try {
                            // Always call enable(): even when a saver plan is already
                            // active, it can still own/apply the brightness dim.
                            powerSaverService.enable(pollCfg.dimPercent);
                            isSaver = powerSaverService.isActiveReal();
                            if (isSaver) {
                                autoSaverMsg = "Battery at " + fPct + "% - Power Saver " + (powerSaverService.isBrightnessChanged() ? "enabled automatically. Background apps throttled for max runtime." : "already active; low-battery saver engaged.");
                            }
                            // Only consume the one-shot when the saver is really on.
                            autoSaverFired = isSaver;
                            autoSaverPlanApplied = powerSaverService.isActive();
                        } catch (Exception e) {
                            System.err.println("Auto-saver low-battery failed: " + e.getMessage());
                        }
                    } else if (fPct > threshold + 5) {
                        autoSaverFired = false;
                    }
                }
                final String fAutoSaverMsg = autoSaverMsg;
                final boolean fSaver = isSaver;
                // EcoQoS Background Throttling (Efficiency Mode) - auto-managed (single engine):
                // throttle on battery or when Power Saver is on, but only auto-stop
                // what we auto-started (a manual "ON" from the user is authoritative
                // and survives AC transitions until they turn it off).
                try {
                    boolean wantAuto = this.ecoQosEnabledFlag && (onBatteryConfirmed || fSaver);
                    long manualGen = ecoQosManualGeneration.get();
                    if (wantAuto) {
                        if (!ecoQosThrottleService.isEnabled()) {
                            ecoQosThrottleService.start();
                            // A manual OFF can land while start() runs: if the
                            // master switch is now off, undo the start instead
                            // of leaving the engine running with no owner.
                            if (!ecoQosEnabledFlag) {
                                ecoQosThrottleService.stop();
                            } else if (ecoQosManualGeneration.get() == manualGen) {
                                // Only own the auto-stop if no manual toggle intervened
                                // (a manual ON leaves the engine running under manual ownership).
                                ecoQosAutoStarted = true;
                            }
                        }
                    } else {
                        if (ecoQosAutoStarted && ecoQosThrottleService.isEnabled()
                                && ecoQosManualGeneration.get() == manualGen) {
                            ecoQosThrottleService.stop();
                        }
                        ecoQosAutoStarted = false;
                    }
                } catch (Exception e) {
                    System.err.println("EcoQoS auto-manage failed: " + e.getMessage());
                }
                // Notify the user about a sudden drop (not just the console)
                if (suddenMsg != null && suddenDropListener != null) {
                    try { suddenDropListener.accept(suddenMsg); } catch (Exception ignored) {}
                }
                // Notify the user that auto Power Saver kicked in at low battery
                if (fAutoSaverMsg != null && autoSaverListener != null) {
                    try { autoSaverListener.accept(fAutoSaverMsg); } catch (Exception ignored) {}
                }
                int tc = ecoQosThrottleService != null ? ecoQosThrottleService.getThrottledCount() : 0;
                final boolean fEcoQosRunning = ecoQosThrottleService.isEnabled();
                // Dirty-check: identical ticks (common while hidden on AC) must not
                // wake the FX thread with a no-op runLater every 5 seconds.
                String publishKey = fPct + "|" + fAc + "|" + fNoBattery + "|" + fAcKnown + "|"
                        + fWindowsBatterySaver + "|" + fCh + "|" + fStatusFinal + "|" + fDrain + "|"
                        + fTime + "|" + fSaver + "|" + tc + "|" + fEcoQosRunning + "|" + fSudden;
                if (!publishKey.equals(lastPublishedKey)) {
                    lastPublishedKey = publishKey;
                    Platform.runLater(() -> {
                        batteryPercent.set(fPct);
                        acOnline.set(fAc);
                        noBattery.set(fNoBattery);
                        acKnown.set(fAcKnown);
                        windowsBatterySaverOn.set(fWindowsBatterySaver);
                        charging.set(fCh);
                        statusLine.set(fStatusFinal);
                        drainLabel.set(fDrain);
                        timeRemaining.set(fTime);
                        powerSaverOn.set(fSaver);
                        throttledCount.set(tc);
                        ecoQosRunning.set(fEcoQosRunning);
                        if (fSudden != null) {
                            // Also surface as drainLabel until the next poll overwrites it
                            drainLabel.set(fSudden);
                        }
                    });
                }

                // Processes every other poll (~10s), only when a window is actually
                // showing - never do work for a hidden tray app.
                if (pollTick % 2 == 0 && windowVisible && processesTabVisible) {
                    Map<String, Double> top = ProcessUsageService.getTopCpuProcesses(5);
                    Platform.runLater(() -> {
                        processRows.clear();
                        if (top.isEmpty()) {
                            // keep empty, view shows placeholder
                        } else {
                            top.forEach((k, v) -> processRows.add(new ProcessRow(k, v)));
                        }
                    });
                }

            } catch (Throwable e) {
                // Throwable: an Error (JNA linkage, OOM) otherwise cancels the
                // scheduled task permanently and freezes all UI state silently.
                System.err.println("VM poll error: " + e.getMessage());
            }
        }, 0, 5, TimeUnit.SECONDS);
    }

    /**
     * Toggle Power Saver. Runs on a background thread - enable() spawns multiple
     * PowerShell/powercfg processes (seconds) and must never block the FX thread.
     * Double-clicks while a toggle is in flight are ignored.
     */
    public void togglePowerSaver() {
        if (preview) return; // preview/screenshot mode must never change OS power state
        if (!toggleInFlight.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            try {
                doTogglePowerSaver();
            } finally {
                toggleInFlight.set(false);
            }
        }, "toggle-power-saver");
        t.setDaemon(true);
        t.start();
    }

    private void doTogglePowerSaver() {
        // Clear first: the error property only fires on CHANGE, so the same
        // failure twice in a row used to be silent.
        Platform.runLater(() -> actionError.set(""));
        try {
            String cur = powerPlanService.getActivePlanGuid();
            boolean isSaver = powerPlanService.isPowerSaverGuid(cur);
            if (!isSaver) {
                if (com.batterysaver.util.GamingGuard.isGamingFullscreen()) {
                    Platform.runLater(() -> actionError.set("Power plan change skipped while a fullscreen game or presentation is active."));
                    return;
                }
                powerSaverService.enable(config.dimPercent);
            } else {
                if (!powerSaverService.disableExplicitly()) {
                    Platform.runLater(() -> actionError.set("Windows did not confirm the Power Saver restore. Try again or check power settings."));
                    return;
                }
            }
            // Re-query after toggle to confirm; never report success from a request alone.
            String after = powerPlanService.getActivePlanGuid();
            boolean isNowSaver = powerPlanService.isPowerSaverGuid(after);
            // null plan = cannot verify: report unknown, not a false failure.
            Boolean succeeded = after == null ? null : isNowSaver != isSaver;
            Platform.runLater(() -> {
                if (after != null) powerSaverOn.set(isNowSaver);
                actionError.set(succeeded == null
                        ? "Power plan changed, but Windows would not report the active plan - could not verify."
                        : succeeded ? "" : "Windows did not change the active power plan. Check permissions or OEM power policy.");
            });
        } catch (SecurityException se) {
            System.err.println("PowerSaver toggle blocked by security: " + se.getMessage());
            Platform.runLater(() -> {
                powerSaverOn.set(false);
                actionError.set("Power plan change blocked (security policy): " + se.getMessage());
            });
        } catch (Exception e) {
            System.err.println("PowerSaver toggle failed: " + e.getMessage());
            try {
                String cur2 = powerPlanService.getActivePlanGuid();
                boolean isSaver2 = powerPlanService.isPowerSaverGuid(cur2);
                Platform.runLater(() -> {
                    powerSaverOn.set(isSaver2);
                    actionError.set("Power Saver toggle failed: " + e.getMessage());
                });
            } catch (Exception ignored) {}
        }
    }

    public void refreshHealth() {
        refreshHealth(false);
    }

    public void refreshHealth(boolean forceRefresh) {
        // Preview/screenshot mode: never run `powercfg /batteryreport`.
        if (preview) { healthLoading.set(false); return; }
        Platform.runLater(() -> {
            if (healthLoading.get()) return;
            healthLoading.set(true);
            healthText.set("Health: checking...");
            new Thread(() -> {
                try {
                    BatteryHealthService.Health h = healthService.getHealth(forceRefresh);
                    // (finally below always clears healthLoading)
                    String cycles = h.cycleCount() < 0 ? "not reported" : String.valueOf(h.cycleCount());
                    String hpLabel = BatteryHealthService.healthLabel(h.healthPercent());
                    String designStr = h.designCapacityMwh() > 0 ? h.designCapacityMwh() + " mWh" : "-- mWh";
                    String fullStr = h.fullChargeCapacityMwh() > 0 ? h.fullChargeCapacityMwh() + " mWh" : "-- mWh";
                    String txt = hpLabel + " | Design " + designStr + " / Full " + fullStr + " | Cycles " + cycles;
                    StringBuilder detail = new StringBuilder();
                    detail.append(hpLabel);
                    detail.append("\nDesign capacity: ").append(designStr);
                    detail.append("\nFull charge capacity: ").append(fullStr);
                    detail.append("\nCycle count: ").append(cycles);
                    if (h.source() != null && !h.source().isBlank()) detail.append("\nSource: ").append(h.source());
                    if (h.reportTime() != null) detail.append("\nReport: ").append(h.reportTime());
                    if (h.batteries() != null && !h.batteries().isEmpty()) {
                        detail.append("\nBatteries:");
                        for (BatteryHealthService.Battery b : h.batteries()) {
                            detail.append("\n- ").append(b.name() == null || b.name().isBlank() ? "Battery" : b.name())
                                    .append(": ").append(b.designCapacityMwh() > 0 ? b.designCapacityMwh() + " mWh" : "-- mWh")
                                    .append(" / ").append(b.fullChargeCapacityMwh() > 0 ? b.fullChargeCapacityMwh() + " mWh" : "-- mWh")
                                    .append(", cycles ").append(b.cycleCount() < 0 ? "not reported" : b.cycleCount())
                                    .append(", ").append(BatteryHealthService.healthLabel(b.healthPercent()));
                        }
                    }
                    if (h.estimateUnstable()) detail.append("\nEstimate: suspect above nominal; treat with caution.");
                    if (h.chargeCapHint()) detail.append("\nPossible OEM charge limit based on observed charging plateau; check your vendor tool.");
                    String detailText = detail.toString();
                final int hpVal = h.healthPercent() < 0 ? -1 : (int)Math.round(h.healthPercent());
                final String shortTxt = h.healthPercent() < 0 ? "Health: --" : hpLabel + " | Cycles " + cycles;
                Platform.runLater(() -> {
                    healthText.set(txt);
                    healthDetail.set(detailText);
                    // healthShort FIRST: the Health tab reads it from a healthPercent
                    // listener, so it must be fresh before the listener fires
                    healthShort.set(shortTxt);
                    healthPercent.set(hpVal);
                    healthLoading.set(false);
                });
            } catch (Throwable ex) {
                // Throwable: an Error would otherwise leave healthLoading=true forever
                // and the refresh button disabled for the rest of the session.
                Platform.runLater(() -> {
                    String msg = ex.getMessage() != null ? ex.getMessage() : ex.toString();
                    if (msg.toLowerCase().contains("elevated") || msg.toLowerCase().contains("access")) {
                        healthText.set("Health: requires elevated permissions on this device");
                        healthDetail.set("Run as administrator to read battery report, or check powercfg /batteryreport manually.");
                        healthPercent.set(-1);
                        healthShort.set("Health: --");
                    } else {
                        healthText.set("Health: unavailable (" + msg + ")");
                        healthDetail.set(msg);
                        healthPercent.set(-1);
                        healthShort.set("Health: --");
                    }
                    healthLoading.set(false);
                });
            }
        }, "health-refresh-vm").start();
        });
    }

    /** Called by the view when the window is shown/hidden; gates UI-only work.
     *  When hidden in tray, process sampling pauses (our own overhead drops). */
    public void setWindowVisible(boolean visible) {
        if (preview) return; // preview must never start the real CPU sampler
        this.windowVisible = visible;
        try {
            if (visible) {
                ProcessUsageService.startSampling();
                ProcessUsageService.setSamplingPaused(false);
            } else {
                ProcessUsageService.setSamplingPaused(true);
            }
        } catch (Throwable ignored) {}
    }

    public void setProcessesTabVisible(boolean visible) {
        this.processesTabVisible = visible;
    }

    public void updateConfig(SettingsService.Config newCfg) {
        this.config = newCfg;
    }

    /** Snapshot of the live config for copy-modify-save transactions. */
    public SettingsService.Config copyConfigForUpdate() {
        synchronized (configLock) {
            return config.copy();
        }
    }

    /**
     * Atomically persists then swaps the live config. Returns false (and keeps
     * the old live config) when the JSON write fails.
     */
    public boolean commitConfig(SettingsService.Config newCfg) {
        synchronized (configLock) {
            if (!SettingsService.save(newCfg)) return false;
            this.config = newCfg;
            return true;
        }
    }

    /** Preview/screenshot factory: no polling, no power reads, no OS changes. */
    public static MainViewModel forPreview(SettingsService.Config cfg, BatteryHistoryService history) {
        if (history == null) history = new BatteryHistoryService(java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "pacekiln-preview-history.csv"));
        MainViewModel vm = new MainViewModel(
                cfg != null ? cfg : new SettingsService.Config(),
                history, new BatteryHealthService(), new PowerSaverModeService(),
                new ModernStandbyService(), new EcoQosThrottleService(), true);
        vm.ecoQosEnabled.set(false);
        vm.healthText.set("Health: unavailable in screenshot preview");
        vm.healthShort.set("Health: --");
        return vm;
    }

    /** Compatibility factory for callers that only need a visual preview. */
    public static MainViewModel forPreview(SettingsService.Config cfg) {
        return forPreview(cfg, new BatteryHistoryService(java.nio.file.Path.of(
                System.getProperty("java.io.tmpdir"), "pacekiln-preview-history.csv")));
    }

    public void stop() {
        if (poller != null) poller.shutdownNow();
    }

    // Properties
    public IntegerProperty batteryPercentProperty() { return batteryPercent; }
    public BooleanProperty acOnlineProperty() { return acOnline; }
    public BooleanProperty noBatteryProperty() { return noBattery; }
    public BooleanProperty acKnownProperty() { return acKnown; }
    public BooleanProperty windowsBatterySaverOnProperty() { return windowsBatterySaverOn; }
    public StringProperty wakeLockNoteProperty() { return wakeLockNote; }

    /** Deep, real cause finder. Nothing fabricated. */
    public CauseFinderService.CauseReport findCauses() {
        if (preview) {
            return new CauseFinderService.CauseReport(
                    -1, false, false, false, false, false, -1, -1,
                    "Diagnostics unavailable in screenshot preview",
                    java.util.List.of(), null, null, null, null,
                    java.util.List.of(), false, null,
                    java.util.List.of("Diagnostics unavailable in screenshot preview"));
        }
        return causeFinder.findCauses();
    }

    /** Run `powercfg /energy` once (read-only, temp deleted, NOT auto). Returns raw HTML or null. */
    public String runEnergyReportOnce() {
        if (preview) return null;
        return causeFinder.runEnergyReportOnce();
    }
    /** Read-only: what is keeping the system awake (powercfg /requests). Never changes anything. */
    public void refreshWakeLocks() {
        if (preview) {
            wakeLockNote.set("Wake diagnostics unavailable in screenshot preview");
            return;
        }
        Thread t = new Thread(() -> {
            try {
                WakeLockService.WakeReport r = wakeLockService.report();
                String secs = String.join(", ", WakeLockService.sectionsWithRequests(r.requests()));
                String msg = r.available()
                        ? (secs.isEmpty() ? "No active wake requests." : "Active wake requests in: " + secs + ". " + r.note())
                        : r.note();
                Platform.runLater(() -> wakeLockNote.set(msg));
            } catch (Exception ignored) {}
        }, "wakelock-refresh");
        t.setDaemon(true);
        t.start();
    }
    public BooleanProperty chargingProperty() { return charging; }
    public StringProperty statusLineProperty() { return statusLine; }
    public StringProperty drainLabelProperty() { return drainLabel; }
    public BooleanProperty powerSaverOnProperty() { return powerSaverOn; }
    public StringProperty healthTextProperty() { return healthText; }
    public StringProperty healthDetailProperty() { return healthDetail; }
    public BooleanProperty healthLoadingProperty() { return healthLoading; }
    public StringProperty standbyNoteProperty() { return standbyNote; }
    public IntegerProperty healthPercentProperty() { return healthPercent; }
    public StringProperty healthShortProperty() { return healthShort; }
    public StringProperty timeRemainingProperty() { return timeRemaining; }
    public StringProperty actionErrorProperty() { return actionError; }
    public BooleanProperty ecoQosEnabledProperty() { return ecoQosEnabled; }
    public BooleanProperty ecoQosRunningProperty() { return ecoQosRunning; }
    public IntegerProperty throttledCountProperty() { return throttledCount; }

    public PowerSaverModeService getPowerSaverService() { return powerSaverService; }

    /** Push a new user exclusion list (comma-separated exes) into the EcoQoS service. */
    public void updateEcoQosWhitelist(String csv) {
        if (ecoQosThrottleService != null) ecoQosThrottleService.setUserWhitelist(csv);
    }

    /** Set by Main: receives sudden-drop messages for user-visible notification. */
    public void setSuddenDropListener(Consumer<String> listener) {
        this.suddenDropListener = listener;
    }

    /** Set by Main: receives auto Power Saver notifications ("enabled at 18%"). */
    public void setAutoSaverListener(Consumer<String> listener) {
        this.autoSaverListener = listener;
    }

    /**
     * Manual EcoQoS toggle (Status button / Settings save). Authoritative: the
     * poller never auto-stops a manually-started service. ON starts the engine
     * immediately (even on AC - the user asked for it); OFF stops it and turns
     * the master switch off (no auto-restart until re-enabled).
     */
    public void toggleEcoQos(boolean enable) {
        if (preview) return; // preview must never throttle real processes
        ecoQosEnabled.set(enable);
        ecoQosEnabledFlag = enable;
        ecoQosAutoStarted = false; // manual action - no longer "auto" state
        // Persist the intent: a Status-tab OFF that only lived in memory came
        // back ON after every restart.
        synchronized (configLock) {
            SettingsService.Config latest = config;
            if (latest != null && latest.ecoQosEnabled != enable) {
                SettingsService.Config copy = latest.copy();
                copy.ecoQosEnabled = enable;
                if (SettingsService.save(copy)) config = copy;
            }
        }
        long generation = ecoQosManualGeneration.incrementAndGet();
        if (ecoQosThrottleService != null) {
            // Single-thread executor: rapid ON/OFF clicks cannot reorder.
            ecoQosToggleExecutor.submit(() -> {
                try {
                    if (generation != ecoQosManualGeneration.get()) return; // superseded
                    if (enable) ecoQosThrottleService.start();
                    else ecoQosThrottleService.stop();
                } catch (Throwable t) {
                    Platform.runLater(() -> actionError.set("Efficiency Mode toggle failed: " + t.getMessage()));
                } finally {
                    // Always refresh: a thrown start/stop used to leave the UI stale.
                    Platform.runLater(() -> {
                        ecoQosRunning.set(ecoQosThrottleService.isEnabled());
                        throttledCount.set(ecoQosThrottleService.getThrottledCount());
                    });
                }
            });
        }
    }
    public ObservableList<ProcessRow> getProcessRows() { return processRows; }
    public SettingsService.Config getConfig() { return config; }
    /** True in --preview/--screenshot mode: the UI must stay inert. */
    public boolean isPreview() { return preview; }
    /** Thread-safe EcoQoS intent (never read the JavaFX property off the FX thread). */
    public boolean isEcoQosEnabled() { return ecoQosEnabledFlag; }

    public String batteryColorClass(int pct) {
        if (pct < 0) return "battery-ring-unknown";
        if (pct < 20) return "battery-ring-low";
        if (pct < 50) return "battery-ring-medium";
        return "battery-ring-high";
    }

    public List<BatteryHistoryService.Entry> getHistoryEntriesForRange(String range) {
        List<BatteryHistoryService.Entry> all = historyService.readAll();
        java.time.Instant cutoff;
        java.time.Instant now = java.time.Instant.now();
        switch (range) {
            case "1h": cutoff = now.minus(1, java.time.temporal.ChronoUnit.HOURS); break;
            case "6h": cutoff = now.minus(6, java.time.temporal.ChronoUnit.HOURS); break;
            case "24h": cutoff = now.minus(24, java.time.temporal.ChronoUnit.HOURS); break;
            case "7d": cutoff = now.minus(7, java.time.temporal.ChronoUnit.DAYS); break;
            default: cutoff = now.minus(2, java.time.temporal.ChronoUnit.HOURS); break;
        }
        return all.stream().filter(e -> e.timestamp().isAfter(cutoff)).toList();
    }
}




