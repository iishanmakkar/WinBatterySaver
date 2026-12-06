package com.batterysaver.view;

import com.batterysaver.constants.AppConstants;
import com.batterysaver.service.*;
import com.batterysaver.util.ElevationUtil;
import com.batterysaver.util.PortableMode;
import com.batterysaver.view.shell.CustomTitleBar;
import com.batterysaver.viewmodel.MainViewModel;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import com.batterysaver.service.BatteryOptimizerService;
import javafx.scene.Scene;
import javafx.scene.chart.LineChart;
import javafx.scene.chart.XYChart;
import javafx.scene.control.*;
import javafx.util.Duration;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.scene.shape.Arc;
import javafx.scene.shape.ArcType;
import javafx.scene.shape.Circle;
import javafx.stage.Stage;
import javafx.stage.StageStyle;

import java.awt.Desktop;
import java.net.URI;
import java.util.List;

/**
 * Expanded view: 640x520, borderless with CustomTitleBar, TabPane for Status/Health/Processes/Settings/About.
 */
public class ExpandedView {

    private Stage stage;
    private final MainViewModel vm;
    private final BatteryHistoryService historyService;
    private final BatteryHealthService healthService;
    private final Runnable onCloseToTray;
    private final Runnable onRequestCompact;
    private final Runnable onSettingsSaved;
    private final Runnable onRestartAsAdmin;

    private LineChart<String, Number> chart;
    private ComboBox<String> rangeBox;
    private Label chartInfo;
    private TabPane tabs;
    // Strong reference: JavaFX bindings observe dependencies weakly, so a local
    // binding can be GC'd and its listener silently stop working.
    private javafx.beans.binding.BooleanBinding statusTabActive;
    private BatteryOptimizerService optimizer;

    public ExpandedView(MainViewModel vm,
                        BatteryHistoryService historyService,
                        BatteryHealthService healthService,
                        Runnable onCloseToTray,
                        Runnable onRequestCompact) {
        this(vm, historyService, healthService, onCloseToTray, onRequestCompact, null, null);
    }

    public ExpandedView(MainViewModel vm,
                        BatteryHistoryService historyService,
                        BatteryHealthService healthService,
                        Runnable onCloseToTray,
                        Runnable onRequestCompact,
                        Runnable onSettingsSaved) {
        this(vm, historyService, healthService, onCloseToTray, onRequestCompact, onSettingsSaved, null);
    }

    public ExpandedView(MainViewModel vm,
                        BatteryHistoryService historyService,
                        BatteryHealthService healthService,
                        Runnable onCloseToTray,
                        Runnable onRequestCompact,
                        Runnable onSettingsSaved,
                        Runnable onRestartAsAdmin) {
        this.vm = vm;
        this.historyService = historyService;
        this.healthService = healthService;
        this.onCloseToTray = onCloseToTray;
        this.onRequestCompact = onRequestCompact;
        this.onSettingsSaved = onSettingsSaved;
        this.onRestartAsAdmin = onRestartAsAdmin;
    }

    public Stage createStage() {
        stage = new Stage();
        stage.initStyle(StageStyle.TRANSPARENT);
        stage.setTitle(AppConstants.WINDOW_TITLE_EXPANDED);
        stage.setWidth(AppConstants.EXPANDED_WIDTH);
        stage.setHeight(AppConstants.EXPANDED_HEIGHT);
        stage.setMinWidth(600);
        stage.setMinHeight(480);
        stage.setAlwaysOnTop(false);

        BorderPane root = new BorderPane();
        root.getStyleClass().addAll("expanded-root", "root-container");
        root.setStyle("-fx-background-radius: 12; -fx-border-color: -wbs-border; -fx-border-radius: 12; -fx-effect: dropshadow(gaussian, rgba(0,0,0,0.35), 12, 0, 0, 2);");
        // Ensure TabPane content area is tinted, not pure white, for card contrast
        

        CustomTitleBar titleBar = new CustomTitleBar(stage, AppConstants.WINDOW_TITLE_EXPANDED,
                () -> { if (onCloseToTray != null) onCloseToTray.run(); else stage.hide(); },
                () -> { if (onCloseToTray != null) onCloseToTray.run(); else stage.hide(); },
                true);
        root.setTop(titleBar);

        TabPane tabs = new TabPane();
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        tabs.getStyleClass().add("wbs-tabs");
        tabs.setTabMinWidth(64);
        this.tabs = tabs;

        tabs.getTabs().addAll(
                createStatusTab(),
                createHealthTab(),
                createProcessesTab(),
                createInspectionTab(),
                createSettingsTab(),
                createAboutTab()
        );

        root.setCenter(tabs);

        // Bottom bar: version info
        HBox bottom = new HBox(10);
        bottom.setPadding(new Insets(6, 10, 8, 10));
        bottom.setAlignment(Pos.CENTER_RIGHT);
        Label ver = new Label(AppConstants.APP_FULL_NAME + " v" + AppConstants.VERSION);
        ver.getStyleClass().add("muted");
        ver.setStyle("-fx-font-size: 10px; -fx-text-fill: -wbs-text-muted;");
        bottom.getChildren().add(ver);
        root.setBottom(bottom);

        Scene scene = new Scene(root, AppConstants.EXPANDED_WIDTH, AppConstants.EXPANDED_HEIGHT);
        scene.setFill(Color.TRANSPARENT);
        String themeCss = "Light".equalsIgnoreCase(vm.getConfig().theme) ? "/styles/Light.css" : "/styles/Dark.css";
        scene.getStylesheets().addAll(
                res("/styles/theme.css"),
                res(themeCss)
        );
        scene.getStylesheets().removeIf(String::isEmpty);

        try {
            var icon16 = com.batterysaver.util.IconUtil.createFxBatteryIcon(16);
            var icon32 = com.batterysaver.util.IconUtil.createFxBatteryIcon(32);
            var icon64 = com.batterysaver.util.IconUtil.createFxBatteryIcon(64);
            if (icon16 != null) stage.getIcons().add(icon16);
            if (icon32 != null) stage.getIcons().add(icon32);
            if (icon64 != null) stage.getIcons().add(icon64);
        } catch (Exception ignored) {}

        stage.setScene(scene);

        // Initial chart data: read off the FX thread once the scene exists.
        Platform.runLater(this::refreshChart);

        // Surface VM action errors (e.g. Power Saver toggle blocked by policy) to the user
        vm.actionErrorProperty().addListener((o, old, err) -> {
            // isShowing() is also true when minimized: an Alert there steals focus.
            if (err != null && !err.isBlank() && stage.isShowing() && !stage.isIconified()) {
                Alert a = new Alert(Alert.AlertType.WARNING, err, ButtonType.OK);
                a.setHeaderText("Action failed");
                a.initOwner(stage);
                a.showAndWait();
            }
        });

        // Own-overhead: pause process sampling when hidden in tray OR minimized.
        // Preview mode must stay inert - it never starts the real CPU sampler.
        Runnable updateWindowActivity = () -> {
            if (vm.isPreview()) return;
            vm.setWindowVisible(stage.isShowing() && !stage.isIconified());
        };
        stage.showingProperty().addListener((o, was, is) -> updateWindowActivity.run());
        stage.iconifiedProperty().addListener((o, was, is) -> updateWindowActivity.run());
        updateWindowActivity.run();

        return stage;
    }

    /** Select a tab by its text ("Status", "Health", "Processes", "Settings", "About"). */
    public void selectTab(String name) {
        Platform.runLater(() -> {
            if (tabs == null || name == null) return;
            for (Tab t : tabs.getTabs()) {
                if (name.equals(t.getText())) {
                    tabs.getSelectionModel().select(t);
                    return;
                }
            }
        });
    }

    private String res(String path) {
        var url = getClass().getResource(path);
        return url != null ? url.toExternalForm() : "";
    }

    public boolean isTabSelected(String name) {
        if (tabs == null || name == null) return false; // can be called before createStage()
        Tab selected = tabs.getSelectionModel().getSelectedItem();
        return selected != null && name.equals(selected.getText());
    }

    private Tab createStatusTab() {
        Tab tab = new Tab("Status");
        tab.setClosable(false);

        VBox box = new VBox(12);
        box.setPadding(new Insets(14));

        // Top dashboard: battery ring + stats
        HBox top = new HBox(16);
        top.setAlignment(Pos.CENTER_LEFT);

        // Battery ring, fixed 84x84 with explicit shape centers. NOT a StackPane:
        // it re-centers non-resizable shapes by their current bounding box, so a
        // short arc (low battery) slid onto the center and its red stroke covered
        // the percentage label.
        Pane ringPane = new Pane();
        ringPane.setPrefSize(84, 84); ringPane.setMinSize(84, 84); ringPane.setMaxSize(84, 84);
        Circle track = new Circle(42, 42, 35); track.getStyleClass().add("battery-ring-track"); track.setFill(Color.TRANSPARENT); track.setStrokeWidth(7);
        Arc arc = new Arc(42, 42, 35, 35, 90, 0); arc.setType(ArcType.OPEN); arc.setFill(Color.TRANSPARENT); arc.setStrokeWidth(7); arc.getStyleClass().add("battery-ring-high"); arc.setStrokeLineCap(javafx.scene.shape.StrokeLineCap.ROUND);
        Label pctLabel = new Label("--");
        pctLabel.setAccessibleText("Battery percentage");
        pctLabel.setAccessibleHelp("Shows the real Windows battery reading; unknown is shown as dashes.");
        pctLabel.getStyleClass().add("status-pct"); pctLabel.setStyle("-fx-font-size: 16px; -fx-font-weight: bold;");
        StackPane labelBox = new StackPane(pctLabel);
        labelBox.setPrefSize(84, 84); labelBox.setMinSize(84, 84); labelBox.setMaxSize(84, 84);
        ringPane.getChildren().addAll(track, arc, labelBox);

        VBox stats = new VBox(4);
        stats.setAlignment(Pos.CENTER_LEFT);
        Label batLabel = new Label(); batLabel.getStyleClass().add("card-title");
        Label acLabel = new Label(); acLabel.setStyle("-fx-font-size: 12px;");
        Label energySaverLabel = new Label(); energySaverLabel.getStyleClass().add("muted");
        energySaverLabel.textProperty().bind(Bindings.createStringBinding(() -> {
            if (vm.noBatteryProperty().get()) return "Windows Energy Saver: unavailable (no battery)";
            if (!vm.acKnownProperty().get() || vm.batteryPercentProperty().get() < 0) return "Windows Energy Saver: unknown";
            return "Windows Energy Saver: " + (vm.windowsBatterySaverOnProperty().get() ? "On" : "Off");
        }, vm.windowsBatterySaverOnProperty(), vm.noBatteryProperty(), vm.acKnownProperty(), vm.batteryPercentProperty()));
        Label runtimeLabel = new Label(); runtimeLabel.getStyleClass().add("muted");
        runtimeLabel.textProperty().bind(Bindings.createStringBinding(() -> {
            String remaining = vm.timeRemainingProperty().get();
            if (vm.noBatteryProperty().get() || !vm.acKnownProperty().get() || vm.acOnlineProperty().get() || remaining == null || remaining.isBlank()) return "";
            return "Windows estimate: " + remaining + " remaining";
        }, vm.timeRemainingProperty(), vm.noBatteryProperty(), vm.acKnownProperty(), vm.acOnlineProperty()));
        runtimeLabel.managedProperty().bind(runtimeLabel.textProperty().isNotEmpty());
        runtimeLabel.visibleProperty().bind(runtimeLabel.managedProperty());
        Label drainLabel = new Label(); drainLabel.setStyle("-fx-font-size: 11px; -fx-text-fill: -wbs-text-muted;");
        batLabel.textProperty().bind(Bindings.createStringBinding(() -> {
            if (vm.noBatteryProperty().get()) return "No battery";
            int p = vm.batteryPercentProperty().get();
            return "Battery: " + (p < 0 ? "unknown" : p + "%");
        }, vm.batteryPercentProperty(), vm.noBatteryProperty()));
        acLabel.textProperty().bind(Bindings.createStringBinding(() -> {
            if (!vm.acKnownProperty().get()) return "AC: unknown";
            return vm.acOnlineProperty().get() ? "AC: online" : "AC: offline";
        }, vm.acOnlineProperty(), vm.acKnownProperty()));
        drainLabel.textProperty().bind(vm.drainLabelProperty());
        // Ring binding
        vm.batteryPercentProperty().addListener((o, old, p) -> updateRing(arc, pctLabel, p.intValue()));
        vm.chargingProperty().addListener((o, old, ch) -> updateRing(arc, pctLabel, vm.batteryPercentProperty().get()));
        updateRing(arc, pctLabel, vm.batteryPercentProperty().get());

        // Power Saver toggle - real-time poll drives state
        Button saverBtn = new Button("Power Saver");
        saverBtn.setMinWidth(130);
        saverBtn.getStyleClass().add("primary-btn");
        saverBtn.setDisable(vm.isPreview()); // preview must stay inert
        saverBtn.setAccessibleHelp("Toggle the Windows Power Saver plan. WBS restores the previous plan when disabled.");
        // Update visually based on state
        Runnable updateSaverBtn = () -> {
            if (vm.powerSaverOnProperty().get()) {
                saverBtn.setText("Power Saver ON");
                if (!saverBtn.getStyleClass().contains("state-on")) saverBtn.getStyleClass().add("state-on");
            } else {
                saverBtn.setText("Enable Power Saver");
                saverBtn.getStyleClass().remove("state-on");
            }
        };
        vm.powerSaverOnProperty().addListener((o, old, v) -> updateSaverBtn.run());
        updateSaverBtn.run();
        
        saverBtn.setOnAction(e -> {
            // VM runs the toggle on a background thread; failures surface via
            // actionErrorProperty (alert attached in createStage)
            vm.togglePowerSaver();
        });

        stats.getChildren().addAll(batLabel, acLabel, energySaverLabel, runtimeLabel, drainLabel, saverBtn);
        top.getChildren().addAll(ringPane, stats);

        // Battery hero: clear state first, details + action second.
        Label heroTitle = new Label("BATTERY OVERVIEW");
        heroTitle.getStyleClass().add("hero-title");
        Label heroBadge = new Label();
        heroBadge.getStyleClass().add("badge");
        heroBadge.textProperty().bind(Bindings.createStringBinding(() -> {
            if (vm.noBatteryProperty().get()) return "AC-ONLY DEVICE";
            if (!vm.acKnownProperty().get()) return "CHECKING POWER";
            if (vm.chargingProperty().get()) return "CHARGING";
            return vm.acOnlineProperty().get() ? "PLUGGED IN" : "ON BATTERY";
        }, vm.noBatteryProperty(), vm.acKnownProperty(), vm.chargingProperty(), vm.acOnlineProperty()));
        HBox heroHeader = new HBox(10, heroTitle, new Region(), heroBadge);
        heroHeader.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(heroHeader.getChildren().get(1), Priority.ALWAYS);

        VBox topCard = new VBox(14, heroHeader, top);
        topCard.getStyleClass().addAll("card", "premium-hero");
        topCard.setPadding(new Insets(18, 20, 18, 20));

        // EnergyStar EcoQoS Card
        VBox ecoCard = new VBox(8);
        ecoCard.getStyleClass().add("card");
        ecoCard.setPadding(new Insets(12));
        Label ecoTitle = new Label("Windows Efficiency Mode");
        ecoTitle.getStyleClass().add("card-title");
        Label ecoDesc = new Label("On battery or Power Saver, requests EcoQoS for eligible background apps. Foreground, visible, game, audio and known anti-cheat processes are protected; Windows may deny individual requests.");
        ecoDesc.setWrapText(true);
        ecoDesc.setStyle("-fx-font-size: 10px; -fx-text-fill: -wbs-text-muted;");

        HBox ecoRow = new HBox(12);
        ecoRow.setAlignment(Pos.CENTER_LEFT);
        Button ecoToggle = new Button();
        ecoToggle.getStyleClass().add("primary-btn");
        ecoToggle.setDisable(vm.isPreview()); // preview must stay inert
        // Button shows the ACTUAL engine state (not the intent), so it can never
        // claim ON while the service is stopped
        Runnable updateEcoBtn = () -> {
            if (vm.ecoQosRunningProperty().get()) {
                ecoToggle.setText("Efficiency Mode ON");
                if (!ecoToggle.getStyleClass().contains("state-on")) ecoToggle.getStyleClass().add("state-on");
            } else {
                ecoToggle.setText("Efficiency Mode OFF");
                ecoToggle.getStyleClass().remove("state-on");
            }
        };
        vm.ecoQosRunningProperty().addListener((o, old, v) -> updateEcoBtn.run());
        updateEcoBtn.run();

        // Clicking toggles the RUNNING state: OFF->ON force-starts immediately
        // (even on AC); ON->OFF stops and disables (no auto-restart)
        ecoToggle.setOnAction(e -> vm.toggleEcoQos(!vm.ecoQosRunningProperty().get()));

        Label ecoCountLabel = new Label();
        ecoCountLabel.setStyle("-fx-font-size: 11px; -fx-font-weight: bold; -fx-text-fill: -wbs-accent-good;");
        ecoCountLabel.setWrapText(true);
        ecoCountLabel.textProperty().bind(Bindings.createStringBinding(() -> {
            if (vm.ecoQosRunningProperty().get()) {
                return vm.throttledCountProperty().get() + " background processes throttled in real-time";
            }
            if (vm.ecoQosEnabledProperty().get()) {
                if (vm.batteryPercentProperty().get() < 0) {
                    // Desktop / no battery: the battery-based auto-rules never fire
                    return "No battery detected - toggle ON to throttle background apps anyway";
                }
                // Only claim an AC pause when AC is actually connected
                if (vm.acKnownProperty().get() && vm.acOnlineProperty().get()) {
                    return "Auto-paused (plugged in) - resumes on battery or with Power Saver";
                }
                return "Engine paused - waiting for the next scan or a manual toggle";
            }
            return "EcoQoS off";
        }, vm.ecoQosRunningProperty(), vm.ecoQosEnabledProperty(), vm.batteryPercentProperty(), vm.acOnlineProperty(), vm.acKnownProperty(), vm.throttledCountProperty()));

        ecoRow.getChildren().addAll(ecoToggle, ecoCountLabel);
        ecoCard.getChildren().addAll(ecoTitle, ecoDesc, ecoRow);

        // Optimize card
        VBox optimizeCard = new VBox(8);
        optimizeCard.getStyleClass().add("card");
        optimizeCard.setPadding(new Insets(12));
        Label optTitle = new Label("Recommended battery settings");
        optTitle.getStyleClass().add("card-title");
        Label optDesc = new Label("Requests Windows Power Saver and 40% brightness on supported displays. Fullscreen games are protected. Windows or your OEM may deny changes; savings vary by device and workload.");
        optDesc.setWrapText(true);
        optDesc.setStyle("-fx-font-size: 10px; -fx-text-fill: -wbs-text-muted;");
        optimizer = new BatteryOptimizerService(vm.getPowerSaverService(), vm.getConfig().dimPercent);
        Label optResult = new Label("");
        optResult.setStyle("-fx-font-size: 10px; -fx-text-fill: -wbs-accent-good;");
        optResult.setWrapText(true);
        Label drainerLabel = new Label(optimizer.topDrainerSuggestion());
        drainerLabel.getStyleClass().add("banner-warn");
        drainerLabel.setStyle("-fx-font-size: 10px;");
        drainerLabel.setWrapText(true);
        drainerLabel.setMaxWidth(Double.MAX_VALUE);
        // Refresh drainer every 10s (paused while window is hidden - see createStage)
        Timeline drainerTl = new Timeline(new KeyFrame(Duration.seconds(10), ev -> drainerLabel.setText(optimizer.topDrainerSuggestion())));
        drainerTl.setCycleCount(Timeline.INDEFINITE);
        Button optBtn = new Button("Apply battery settings");
        optBtn.getStyleClass().add("primary-btn");
        optBtn.setDisable(vm.isPreview()); // preview must stay inert
        optBtn.setMaxWidth(Double.MAX_VALUE);
        optBtn.setStyle("-fx-font-size: 13px; -fx-font-weight: bold; -fx-padding: 8;");
        optBtn.setOnAction(e -> {
            optBtn.setDisable(true);
            optBtn.setText("Optimizing...");
            optResult.setText("Applying Power Saver + dimming (non-fatal)...");
            new Thread(() -> {
                BatteryOptimizerService.Result r = optimizer.optimize(true, true);
                Platform.runLater(() -> {
                    optBtn.setDisable(false);
                    optBtn.setText("Apply battery settings");
                    optResult.setText(r.summary() + " | " + optimizer.topDrainerSuggestion());
                    // No toggle here: optimize() already enabled Power Saver; the VM poller
                    // picks up the real plan state within 5s. Toggling would immediately undo it.
                    refreshChart();
                });
            }, "optimize-expanded").start();
        });
        HBox optBtnRow = new HBox(optBtn);
        optBtnRow.setAlignment(Pos.CENTER);
        optimizeCard.getChildren().addAll(optTitle, optDesc, drainerLabel, optBtnRow, optResult);

        // Chart + range selector
        HBox chartHeader = new HBox(10);
        chartHeader.setAlignment(Pos.CENTER_LEFT);
        Label chartTitle = new Label("Battery History");
        chartTitle.getStyleClass().add("card-title");
        Region sp = new Region(); HBox.setHgrow(sp, Priority.ALWAYS);
        rangeBox = new ComboBox<>(FXCollections.observableArrayList("1h", "2h", "6h", "24h", "7d"));
        rangeBox.setValue("2h");
        rangeBox.setPrefWidth(80);
        chartHeader.getChildren().addAll(chartTitle, sp, new Label("Range:"), rangeBox);

        BatteryHistoryChart chartBuilder = new BatteryHistoryChart();
        // Build empty now; the history file read happens off the FX thread in
        // refreshChart() (a 30-day CSV parse must never block first paint).
        chart = chartBuilder.build(List.of(), 60);
        chart.setPrefHeight(200);
        VBox.setVgrow(chart, Priority.ALWAYS);

        chartInfo = new Label("Loading history...");
        chartInfo.setStyle("-fx-font-size: 10px; -fx-text-fill: -wbs-text-muted;");
        chartInfo.setWrapText(true);

        rangeBox.setOnAction(e -> refreshChart());

        Button refreshChartBtn = new Button("Refresh");
        refreshChartBtn.getStyleClass().add("secondary-btn");
        refreshChartBtn.setOnAction(e -> refreshChart());

        Timeline autoRefresh = new Timeline(new KeyFrame(Duration.seconds(60), ev -> {
            if (chart != null && chart.getScene() != null && chart.getScene().getWindow() != null && chart.getScene().getWindow().isShowing()) {
                refreshChart();
            }
        }));
        autoRefresh.setCycleCount(Timeline.INDEFINITE);
        statusTabActive = stage.showingProperty().and(stage.iconifiedProperty().not()).and(tab.selectedProperty());
        statusTabActive.addListener((o, old, visible) -> {
            if (visible) {
                drainerTl.play();
                autoRefresh.play();
            } else {
                drainerTl.stop();
                autoRefresh.stop();
            }
        });
        if (stage.isShowing() && tabs.getSelectionModel().getSelectedItem() == tab) {
            drainerTl.play();
            autoRefresh.play();
        }

        VBox chartCard = new VBox(8, chartHeader, chart, chartInfo, refreshChartBtn);
        chartCard.getStyleClass().add("card");
        chartCard.setPadding(new Insets(12));
        VBox.setVgrow(chartCard, Priority.ALWAYS);

        box.getChildren().addAll(topCard, ecoCard, optimizeCard, chartCard);
        // Scroll if needed
        ScrollPane spn = new ScrollPane(box);
        spn.setFitToWidth(true);
        spn.setStyle("-fx-background: transparent; -fx-background-color: transparent;");
        tab.setContent(spn);
        return tab;
    }

    private void updateRing(Arc arc, Label pctLabel, int pct) {
        if (pct < 0 || pct > 100) {
            pctLabel.setText("--");
            arc.setLength(0);
            arc.getStyleClass().setAll("battery-ring-unknown");
            return;
        }
        pctLabel.setText(pct + "%");
        double len = pct * 3.6;
        arc.setLength(-len);
        String cls = pct < 20 ? "battery-ring-low" : pct < 50 ? "battery-ring-medium" : "battery-ring-high";
        arc.getStyleClass().setAll(cls);
    }

    private final java.util.concurrent.atomic.AtomicLong chartGeneration =
            new java.util.concurrent.atomic.AtomicLong();
    private String lastChartKey;

    private void refreshChart() {
        if (chart == null || rangeBox == null) return;
        String r = rangeBox.getValue() != null ? rangeBox.getValue() : "2h";
        // Generation guard: concurrent refreshes (range change, Refresh click, 60s
        // tick) could finish out of order and paint a stale range's data.
        long gen = chartGeneration.incrementAndGet();
        // Off FX thread: history file I/O is blocking, do in background
        Thread t = new Thread(() -> {
            List<BatteryHistoryService.Entry> entries = vm.getHistoryEntriesForRange(r);
            Platform.runLater(() -> {
                if (gen != chartGeneration.get()) return; // a newer refresh won
                String key = r + "|" + entries.size() + "|"
                        + (entries.isEmpty() ? "-" : entries.get(0).timestamp())
                        + "|" + (entries.isEmpty() ? "-" : entries.get(entries.size() - 1).timestamp());
                if (key.equals(lastChartKey)) return; // unchanged since last paint
                lastChartKey = key;
                updateChartInfo(entries, r);
                // Build the series directly (no throwaway LineChart)
                XYChart.Series<String, Number> fresh = new BatteryHistoryChart().buildSeries(entries, 60);
                chart.getData().setAll(fresh);
                if (entries.isEmpty()) {
                    chart.setTitle("No history yet - collecting...");
                } else {
                    chart.setTitle(null);
                }
            });
        }, "chart-refresh");
        t.setDaemon(true);
        t.start();
    }

    private void updateChartInfo(List<BatteryHistoryService.Entry> entries, String range) {
        if (chartInfo == null) return;
        if (entries == null || entries.isEmpty()) {
            chartInfo.setText("No data for " + range + " - history will appear after a few minutes. CSV: " + historyService.getHistoryFile());
            return;
        }
        java.time.Instant first = entries.stream().map(BatteryHistoryService.Entry::timestamp).min(java.time.Instant::compareTo).orElse(entries.get(0).timestamp());
        java.time.Instant last = entries.stream().map(BatteryHistoryService.Entry::timestamp).max(java.time.Instant::compareTo).orElse(entries.get(entries.size() - 1).timestamp());
        java.time.Duration span = java.time.Duration.between(first, last);
        long mins = span.toMinutes();
        String spanStr = mins < 60 ? mins + " min" : (mins/60) + "h " + (mins%60) + "m";
        chartInfo.setText(entries.size() + " points, span " + spanStr + " for range " + range + " - " + (entries.size() <= 60 ? "all points shown" : "downsampled to 60") + ". File: " + historyService.getHistoryFile().getFileName());
    }

    private Tab createHealthTab() {
        Tab tab = new Tab("Health");
        tab.setClosable(false);
        VBox box = new VBox(12);
        box.setPadding(new Insets(14));

        Label title = new Label("Battery Health");
        title.getStyleClass().add("card-title");
        title.setStyle("-fx-font-weight: bold; -fx-font-size: 13px;");

        Label healthLabel = new Label(); healthLabel.textProperty().bind(vm.healthTextProperty());
        healthLabel.setWrapText(true);
        healthLabel.getStyleClass().add("card");

        Label detail = new Label(); detail.textProperty().bind(vm.healthDetailProperty());
        detail.setWrapText(true);
        detail.setStyle("-fx-font-size: 11px; -fx-font-family: 'Consolas', monospace;");
        VBox detailCard = new VBox(detail);
        detailCard.getStyleClass().add("card");
        detailCard.setPadding(new Insets(10));
        // Show detail only when not empty
        detailCard.managedProperty().bind(detail.textProperty().isNotEmpty());
        detailCard.visibleProperty().bind(detail.textProperty().isNotEmpty());

        Label standby = new Label(); standby.textProperty().bind(vm.standbyNoteProperty());
        standby.setWrapText(true);
        standby.getStyleClass().add("banner-warn");
        standby.setStyle("-fx-font-size: 11px;");
        standby.managedProperty().bind(standby.textProperty().isNotEmpty());
        standby.visibleProperty().bind(standby.textProperty().isNotEmpty());

        ProgressIndicator pi = new ProgressIndicator();
        pi.setPrefSize(24, 24);
        pi.visibleProperty().bind(vm.healthLoadingProperty());
        pi.managedProperty().bind(vm.healthLoadingProperty());

        Button refresh = new Button("Refresh health");
        refresh.getStyleClass().add("secondary-btn");
        refresh.setOnAction(e -> vm.refreshHealth(true));
        refresh.disableProperty().bind(vm.healthLoadingProperty());

        HBox btnRow = new HBox(10, refresh, pi);
        btnRow.setAlignment(Pos.CENTER_LEFT);

        // Battery health improvements - how to improve, cross-OEM tips
        VBox tipsCard = new VBox(6);
        tipsCard.getStyleClass().add("card");
        tipsCard.setPadding(new Insets(10));
        Label tipsTitle = new Label("How to Improve Battery Health");
        tipsTitle.getStyleClass().add("card-title");
        Label t1 = new Label("• The charge-limit reminder is advisory; only supported OEM firmware can stop charging at 80%.");
        Label t2 = new Label("• Heat accelerates battery aging. Keep vents clear and avoid sustained high temperatures.");
        Label t3 = new Label("• Avoid routine deep discharges; calibration is only useful when the percentage estimate is inaccurate.");
        Label t4 = new Label("• Lower screen brightness and use Windows Energy Saver when you need longer runtime.");
        Label t5 = new Label("• EcoQoS is a Windows scheduling hint for eligible background apps, not a guaranteed savings percentage.");
        for (Label l : new Label[]{t1,t2,t3,t4,t5}) { l.setWrapText(true); l.setStyle("-fx-font-size: 11px; -fx-text-fill: -wbs-text;"); }
        tipsCard.getChildren().addAll(tipsTitle, t1, t2, t3, t4, t5);

        // Live health bar in Health tab as well (second bar)
        VBox liveHealthCard = new VBox(6);
        liveHealthCard.getStyleClass().add("card");
        liveHealthCard.setPadding(new Insets(10));
        Label liveTitle = new Label("Live Health");
        liveTitle.setStyle("-fx-font-weight: bold;");
        StackPane hBar = new StackPane();
        hBar.setPrefHeight(12); hBar.setStyle("-fx-background-color: -wbs-card-bg; -fx-background-radius: 6;");
        Region hTrack = new Region(); hTrack.setStyle("-fx-background-color: -wbs-card-bg; -fx-background-radius: 6;"); hTrack.setPrefHeight(12);
        Region hFill = new Region(); hFill.setStyle("-fx-background-color: -wbs-accent-good; -fx-background-radius: 6;"); hFill.setPrefHeight(12);
        StackPane.setAlignment(hFill, Pos.CENTER_LEFT);
        hFill.setMaxWidth(Region.USE_PREF_SIZE);
        hFill.visibleProperty().bind(vm.healthPercentProperty().greaterThanOrEqualTo(0));
        hBar.getChildren().addAll(hTrack, hFill);
        Label hLeft = new Label("Health: --"); Label hRight = new Label("Cycles --");
        HBox hLabels = new HBox(8, hLeft, new Region(), hRight);
        HBox.setHgrow(hLabels.getChildren().get(1), Priority.ALWAYS);
        liveHealthCard.getChildren().addAll(liveTitle, hBar, hLabels);
        // Fill width must track BOTH health changes and card resizes (window
        // resize / maximize) - recomputing only on health changes left a stale bar
        Runnable updateHBar = () -> {
            int v = vm.healthPercentProperty().get();
            if (v < 0) { hLeft.setText("Health: --"); hRight.setText("Cycles --"); hFill.setPrefWidth(0); return; }
            hLeft.setText("Health: " + v + "%");
            String cycles = vm.healthShortProperty().get();
            hRight.setText(cycles != null && cycles.contains("Cycles") ? cycles.substring(cycles.indexOf("Cycles")) : "Cycles --");
            double total = liveHealthCard.getWidth() > 0 ? liveHealthCard.getWidth() - 24 : 100;
            hFill.setPrefWidth(Math.max(0, Math.min(total, total * v / 100.0)));
            String col = v > 115 ? "-wbs-accent-warn" : v < 60 ? "-wbs-accent-crit" : v < 80 ? "-wbs-accent-warn" : "-wbs-accent-good";
            hFill.setStyle("-fx-background-color: " + col + "; -fx-background-radius: 6;");
        };
        vm.healthPercentProperty().addListener((o, old, hp) -> updateHBar.run());
        vm.healthShortProperty().addListener((o, old, label) -> updateHBar.run());
        liveHealthCard.widthProperty().addListener((o, old, w) -> updateHBar.run());

        // Wake-lock diagnostics (read-only): why battery drains / won't sleep well.
        VBox wakeCard = new VBox(6);
        wakeCard.getStyleClass().add("card");
        wakeCard.setPadding(new Insets(10));
        Label wakeTitle = new Label("What's keeping your PC awake?");
        wakeTitle.getStyleClass().add("card-title");
        Label wakeNote = new Label();
        wakeNote.textProperty().bind(vm.wakeLockNoteProperty());
        wakeNote.setWrapText(true);
        wakeNote.setStyle("-fx-font-size: 11px;");
        Button wakeRefresh = new Button("Check wake requests");
        wakeRefresh.getStyleClass().add("secondary-btn");
        wakeRefresh.setOnAction(e -> vm.refreshWakeLocks());
        // Deep, real Cause Finder - nothing fabricated.
        Button causeBtn = new Button("Find what's draining my battery");
        causeBtn.getStyleClass().add("primary-btn");
        causeBtn.setMaxWidth(Double.MAX_VALUE);
        Label causeOut = new Label();
        causeOut.setWrapText(true);
        causeOut.setStyle("-fx-font-size: 10px;");
        causeBtn.setOnAction(e -> {
            causeBtn.setDisable(true);
            causeOut.setText("Analyzing real battery + CPU + wake diagnostics…");
            Thread t = new Thread(() -> {
                String summary;
                try { summary = summarizeCauses(vm.findCauses()); }
                catch (Throwable th) { summary = "Cause finder unavailable: " + th.getMessage(); }
                final String s = summary;
                Platform.runLater(() -> { causeOut.setText(s); causeBtn.setDisable(false); });
            }, "cause-finder");
            t.setDaemon(true); t.start();
        });
        Label wakeHint = new Label("Read-only `powercfg /requests`. Pacekiln never forces apps to release wake locks. (May need Administrator.)");
        wakeHint.setStyle("-fx-font-size: 10px; -fx-text-fill: -wbs-text-muted;"); wakeHint.setWrapText(true);
        wakeCard.getChildren().addAll(wakeTitle, wakeNote, wakeRefresh, causeBtn, causeOut, wakeHint);

        box.getChildren().addAll(title, healthLabel, detailCard, liveHealthCard, standby, tipsCard, btnRow, wakeCard);

        ScrollPane sp = new ScrollPane(box);
        sp.setFitToWidth(true);
        tab.setContent(sp);

        // Initial load
        tab.setOnSelectionChanged(e -> {
            if (tab.isSelected()) {
                tab.setOnSelectionChanged(null);
                vm.refreshHealth();
            }
        });

        return tab;
    }

    private Tab createInspectionTab() {
        TextArea report = new TextArea();
        report.getStyleClass().add("inspection-report");
        report.setEditable(false);
        report.setWrapText(true);
        report.setPrefRowCount(12);
        report.setPromptText("The report appears here after you inspect this PC.");
        report.setAccessibleHelp("Read-only local diagnostic report. No process is modified; no data is uploaded.");
        Button inspect = new Button("Inspect this PC");
        Button export = new Button("Export report");
        Button sleepStudy = new Button("Export SleepStudy");
        sleepStudy.getStyleClass().add("secondary-btn");
        Label sleepStudyStatus = new Label("Modern Standby drain/DRIPS report; generated only when you request it. Administrator may be required.");
        sleepStudyStatus.setWrapText(true);
        sleepStudyStatus.getStyleClass().add("muted");
        sleepStudy.setOnAction(event -> {
            var chooser = new javafx.stage.FileChooser();
            chooser.setTitle("Save Windows SleepStudy report");
            chooser.setInitialFileName("Pacekiln-SleepStudy.html");
            chooser.getExtensionFilters().add(new javafx.stage.FileChooser.ExtensionFilter("HTML report", "*.html"));
            var target = chooser.showSaveDialog(stage);
            if (target == null) return;
            sleepStudy.setDisable(true);
            sleepStudyStatus.setText("Windows is generating a real 7-day SleepStudy report…");
            Thread worker = new Thread(() -> {
                String status;
                try {
                    var saved = new SleepStudyService().generate(target.toPath(), 7);
                    status = "SleepStudy saved: " + saved.toAbsolutePath();
                } catch (Exception ex) {
                    status = "SleepStudy unavailable: " + (ex.getMessage() == null ? ex.toString() : ex.getMessage());
                }
                final String result = status;
                Platform.runLater(() -> { sleepStudyStatus.setText(result); sleepStudy.setDisable(false); });
            }, "sleepstudy-export");
            worker.setDaemon(true);
            worker.start();
        });
        export.disableProperty().bind(report.textProperty().isEmpty());
        inspect.setOnAction(event -> {
            inspect.setDisable(true);
            var task = new javafx.concurrent.Task<String>() {
                @Override protected String call() throws Exception {
                    return WindowsInspection.report(historyService);
                }
            };
            task.setOnSucceeded(e -> { report.setText(task.getValue()); inspect.setDisable(false); });
            task.setOnFailed(e -> { inspect.setDisable(false); new Alert(Alert.AlertType.ERROR,
                    "Inspection failed: " + task.getException().getMessage()).show(); });
            Thread worker = new Thread(task, "inspection");
            worker.setDaemon(true);
            worker.start();
        });
        export.setOnAction(event -> {
            var chooser = new javafx.stage.FileChooser();
            chooser.setInitialFileName("Pacekiln-inspection.txt");
            var target = chooser.showSaveDialog(stage);
            if (target != null) {
                // File I/O off the FX thread - the report can be large
                String text = report.getText();
                Thread w = new Thread(() -> {
                    try { java.nio.file.Files.writeString(target.toPath(), text); }
                    catch (java.io.IOException ex) {
                        javafx.application.Platform.runLater(() -> new Alert(Alert.AlertType.ERROR, ex.getMessage()).show());
                    }
                }, "inspection-export");
                w.setDaemon(true);
                w.start();
            }
        });
        Label inspectionTitle = new Label("Device inspection");
        inspectionTitle.getStyleClass().add("hero-title");
        Label inspectionSubtitle = new Label("On-demand • read-only • local only");
        inspectionSubtitle.getStyleClass().add("hero-sub");
        Label inspectionScope = new Label("Reports Windows build, device identity, memory, disk capacity, battery history, and hardware-dependent Energy Meter or charge-control availability. A small local baseline supports later comparisons; no report is uploaded.");
        inspectionScope.setWrapText(true);
        inspectionScope.setMaxWidth(Double.MAX_VALUE);
        inspectionScope.getStyleClass().add("muted");
        VBox scopeCard = new VBox(inspectionScope);
        scopeCard.getStyleClass().add("card");
        scopeCard.setPadding(new Insets(12));
        FlowPane inspectionActions = new FlowPane(8, 8, inspect, export, sleepStudy);
        inspectionActions.setPrefWrapLength(640);
        VBox content = new VBox(10, inspectionTitle, inspectionSubtitle, scopeCard, inspectionActions, sleepStudyStatus, report);
        content.setPadding(new Insets(14));
        content.setMaxWidth(Double.MAX_VALUE);
        VBox.setVgrow(report, Priority.ALWAYS);
        ScrollPane scroll = new ScrollPane(content);
        scroll.setFitToWidth(true);
        scroll.setStyle("-fx-background: transparent; -fx-background-color: transparent;");
        Tab tab = new Tab("Inspection", scroll);
        tab.setClosable(false);
        return tab;
    }

    private Tab createProcessesTab() {
        Tab tab = new Tab("Processes");
        tab.setClosable(false);
        VBox box = new VBox(10);
        box.setPadding(new Insets(14));

        Label disclaimer = new Label("Estimated impact - Windows does not expose per-app battery draw.");
        disclaimer.setStyle("-fx-font-size: 10px; -fx-text-fill: -wbs-text-muted;");
        disclaimer.setWrapText(true);

        TableView<MainViewModel.ProcessRow> table = new TableView<>();
        table.setItems(vm.getProcessRows());
        table.setPlaceholder(new Label("Collecting CPU data (60s window)..."));
        table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY);
        table.setPrefHeight(320);
        VBox.setVgrow(table, Priority.ALWAYS);

        TableColumn<MainViewModel.ProcessRow, String> nameCol = new TableColumn<>("Process");
        nameCol.setCellValueFactory(cd -> new javafx.beans.property.SimpleStringProperty(cd.getValue().name()));
        nameCol.setSortable(true);
        nameCol.setPrefWidth(420);

        TableColumn<MainViewModel.ProcessRow, Double> cpuCol = new TableColumn<>("CPU %");
        cpuCol.setCellValueFactory(cd -> new javafx.beans.property.SimpleObjectProperty<>(cd.getValue().cpu()));
        cpuCol.setSortable(true);
        cpuCol.setPrefWidth(110);
        cpuCol.setMaxWidth(120);
        cpuCol.setStyle("-fx-alignment: CENTER-RIGHT;");
        cpuCol.setSortType(TableColumn.SortType.DESCENDING);
        table.getSortOrder().add(cpuCol);

        table.getColumns().addAll(nameCol, cpuCol);

        // Re-apply the user's sort when the poller replaces the rows (every 10s);
        // the guard prevents table.sort() from re-triggering itself.
        boolean[] sorting = {false};
        vm.getProcessRows().addListener((javafx.collections.ListChangeListener<MainViewModel.ProcessRow>) c -> {
            if (sorting[0]) return;
            Platform.runLater(() -> {
                sorting[0] = true;
                try { table.sort(); } finally { sorting[0] = false; }
            });
        });

        Button refresh = new Button("Refresh now");
        refresh.getStyleClass().add("secondary-btn");
        refresh.setOnAction(e -> {
            var top = ProcessUsageService.getTopCpuProcesses(5);
            vm.getProcessRows().clear();
            top.forEach((k,v) -> vm.getProcessRows().add(new MainViewModel.ProcessRow(k,v)));
            table.sort();
            if (top.isEmpty()) {
                table.setPlaceholder(new Label("No significant CPU usage (or collecting...)"));
            }
        });

        Label hint = new Label("Top 5 CPU over 60s window, 15s samples. Refresh to re-sort.");
        hint.setStyle("-fx-font-size: 9px; -fx-text-fill: -wbs-text-muted;");

        box.getChildren().addAll(disclaimer, table, hint, refresh);
        // Wrap in scroll to prevent overflow on small height
        ScrollPane sp = new ScrollPane(box);
        sp.setFitToWidth(true);
        sp.setFitToHeight(true);
        sp.setStyle("-fx-background: transparent;");
        tab.setContent(sp);
        // Poller only recomputes rows while this tab is actually viewed.
        tab.selectedProperty().addListener((o, was, is) -> vm.setProcessesTabVisible(Boolean.TRUE.equals(is)));
        vm.setProcessesTabVisible(tab.isSelected());
        return tab;
    }

    private Tab createSettingsTab() {
        Tab tab = new Tab("Settings");
        tab.setClosable(false);
        VBox outer = new VBox(16);
        outer.setPadding(new Insets(14));
        outer.setStyle("-fx-background-color: transparent;");

        SettingsService.Config cfg = vm.getConfig();
        boolean isPortable = PortableMode.isPortable();

        Label pageTitle = new Label("Settings");
        pageTitle.setStyle("-fx-font-size: 14px; -fx-font-weight: bold;");
        outer.getChildren().add(pageTitle);

        // --- Charge limit card ---
        VBox chargeCard = new VBox(8);
        chargeCard.getStyleClass().add("card");
        chargeCard.setPadding(new Insets(12));
        Label chargeTitle = new Label("Charge Limit Reminder");
        chargeTitle.setStyle("-fx-font-weight: bold;");
        HBox chargeRow = new HBox(10);
        chargeRow.setAlignment(Pos.CENTER_LEFT);
        Label chargeLbl = new Label("Limit:");
        chargeLbl.setMinWidth(55);
        Slider chargeSlider = new Slider(60, 100, cfg.chargeLimitPercent);
        chargeSlider.setShowTickLabels(true); chargeSlider.setShowTickMarks(true);
        chargeSlider.setMajorTickUnit(10); chargeSlider.setMinorTickCount(1); chargeSlider.setSnapToTicks(true);
        chargeSlider.setPrefWidth(280); HBox.setHgrow(chargeSlider, Priority.ALWAYS);
        Label chargeVal = new Label(String.valueOf((int)chargeSlider.getValue()) + "%");
        chargeVal.setStyle("-fx-font-weight: bold; -fx-min-width: 40;");
        chargeVal.setMinWidth(40);
        chargeSlider.valueProperty().addListener((o,old,v)-> chargeVal.setText(v.intValue() + "%"));
        chargeRow.getChildren().addAll(chargeLbl, chargeSlider, chargeVal);
        CheckBox chargeEnabled = new CheckBox("Notify when battery reaches limit (toast)");
        chargeEnabled.setSelected(cfg.chargeLimitEnabled);
        chargeSlider.disableProperty().bind(chargeEnabled.selectedProperty().not());
        Label chargeHint = new Label("Default 80% - helps preserve long-term health. No OEM API, just a reminder.");
        chargeHint.setStyle("-fx-font-size: 10px; -fx-text-fill: -wbs-text-muted;"); chargeHint.setWrapText(true);
        // Detection-only OEM hint (read-only probe, never a hardware write).
        Label oemHint = new Label("");
        oemHint.setStyle("-fx-font-size: 10px; -fx-text-fill: -wbs-text-muted;"); oemHint.setWrapText(true);
        if (vm.isPreview()) {
            oemHint.setText("OEM charge control: detection disabled in preview mode.");
        } else {
            Thread oemProbe = new Thread(() -> {
                String text;
                try {
                    text = OemChargeControlService.detect(false).summary();
                } catch (Throwable t) {
                    text = "OEM charge-control detection unavailable.";
                }
                final String out = text;
                Platform.runLater(() -> oemHint.setText(out));
            }, "oem-charge-probe");
            oemProbe.setDaemon(true);
            oemProbe.start();
        }
        chargeCard.getChildren().addAll(chargeTitle, chargeRow, chargeEnabled, chargeHint, oemHint);
        // The tray charge-limit menu can change the config while the app runs -
        // refresh the controls whenever the Settings tab becomes visible
        tab.selectedProperty().addListener((o, was, is) -> {
            if (Boolean.TRUE.equals(is)) {
                SettingsService.Config live = vm.getConfig();
                if ((int) chargeSlider.getValue() != live.chargeLimitPercent) {
                    chargeSlider.setValue(live.chargeLimitPercent);
                }
                chargeEnabled.setSelected(live.chargeLimitEnabled);
            }
        });
        outer.getChildren().add(chargeCard);

        // --- Hotkey card ---
        VBox hotkeyCard = new VBox(8);
        hotkeyCard.getStyleClass().add("card");
        hotkeyCard.setPadding(new Insets(12));
        Label hkTitle = new Label("Hotkey");
        hkTitle.setStyle("-fx-font-weight: bold;");
        HBox hkRow = new HBox(10);
        hkRow.setAlignment(Pos.CENTER_LEFT);
        Label hkLbl = new Label("Toggle Power Saver:");
        hkLbl.setMinWidth(130);
        Label hkVal = new Label(SettingsService.hotkeyToString(cfg.hotkeyModifiers, cfg.hotkeyVk));
        hkVal.setStyle("-fx-font-family: 'Consolas', monospace; -fx-background-color: -wbs-input-bg; -fx-border-color: -wbs-border; -fx-padding: 5 10; -fx-background-radius: 6; -fx-border-radius: 6;");
        hkVal.setMinWidth(110);
        Button hkChange = new Button("Change...");
        hkChange.setMinWidth(90);
        hkRow.getChildren().addAll(hkLbl, hkVal, hkChange);
        Label hkHint = new Label("Default Ctrl+Alt+B. Hotkey is re-registered live when you save.");
        hkHint.setStyle("-fx-font-size: 10px; -fx-text-fill: -wbs-text-muted;"); hkHint.setWrapText(true);
        final int[] mods = {cfg.hotkeyModifiers}; final int[] vk = {cfg.hotkeyVk};
        hkChange.setOnAction(e-> {
            Dialog<ButtonType> dlg = new Dialog<>();
            dlg.setTitle("Change hotkey"); dlg.setHeaderText("Press new hotkey (e.g. Ctrl+Alt+B)");
            int[] draftMods = {mods[0]}; int[] draftVk = {vk[0]};
            Label instr = new Label("Press a key combination. Current: " + SettingsService.hotkeyToString(mods[0], vk[0]));
            instr.setWrapText(true);
            TextField cap = new TextField(); cap.setPromptText("Press a key combination"); cap.setEditable(false);
            cap.setOnKeyPressed(ke -> {
                // Keep Tab/Shift+Tab traversal and Escape cancellation working.
                if (ke.getCode() == javafx.scene.input.KeyCode.TAB || ke.getCode() == javafx.scene.input.KeyCode.ESCAPE) return;
                if (ke.getCode().isModifierKey()) { ke.consume(); return; }
                int m = 0;
                if (ke.isControlDown()) m |= 0x0002;
                if (ke.isAltDown()) m |= 0x0001;
                if (ke.isShiftDown()) m |= 0x0004;
                if (ke.isMetaDown()) m |= 0x0008;
                if (m == 0) instr.setText("Include at least Ctrl, Alt, Shift, or Windows.");
                else {
                    draftMods[0] = m; draftVk[0] = toWindowsVk(ke.getCode());
                    cap.setText(SettingsService.hotkeyToString(m, draftVk[0]));
                    instr.setText("Will save: " + cap.getText());
                }
                ke.consume();
            });
            VBox dbox = new VBox(8, instr, cap); dbox.setPadding(new Insets(12));
            dlg.getDialogPane().setContent(dbox);
            dlg.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
            dlg.setResultConverter(bt -> bt);
            dlg.setOnShown(shownEvent -> cap.requestFocus());
            dlg.showAndWait().ifPresent(bt -> {
                if (bt == ButtonType.OK && cap.getText() != null && !cap.getText().isBlank()) {
                    mods[0] = draftMods[0]; vk[0] = draftVk[0];
                    hkVal.setText(SettingsService.hotkeyToString(mods[0], vk[0]));
                }
            });
        });
        hotkeyCard.getChildren().addAll(hkTitle, hkRow, hkHint);
        outer.getChildren().add(hotkeyCard);

        // --- Startup + Idle card ---
        VBox sysCard = new VBox(10);
        sysCard.getStyleClass().add("card");
        sysCard.setPadding(new Insets(12));
        Label sysTitle = new Label("System & Auto-Start Settings");
        sysTitle.getStyleClass().add("card-title");
        HBox startupRow = new HBox(10);
        startupRow.setAlignment(Pos.CENTER_LEFT);
        CheckBox startupBox = new CheckBox("Auto-start when laptop boots (run at startup)");
        startupBox.setStyle("-fx-font-weight: bold;");
        StartupService ss = new StartupService();
        try{ startupBox.setSelected(cfg.autoStart || ss.isEnabled()); }catch(Exception ignored){}
        Label startupNote = new Label();
        startupNote.setStyle("-fx-font-size: 10px; -fx-text-fill: -wbs-text-muted;");
        if(isPortable){
            startupBox.setDisable(true); startupBox.setSelected(false);
        }
        // Show the REAL registration state, not a generic promise; refreshed after Save.
        Runnable refreshStartupNote = () -> {
            if(isPortable){
                startupNote.setText("Disabled in portable mode (config next to exe)");
            } else if (!com.batterysaver.util.AppExe.isPackagedExe()) {
                startupNote.setText("Starts minimized to system tray on Windows boot. (Dev run - test with the installed exe.)");
            } else if (ss.isRegisteredStale()) {
                startupNote.setText("Registered path is STALE (exe moved or updated) - Save will repair it.");
            } else if (ss.isEnabled() && ss.isDisabledByTaskManager()) {
                startupNote.setText("Registered but DISABLED in Task Manager - Save (with the box checked) will re-enable it.");
            } else if (ss.isEnabled()) {
                startupNote.setText("Registered - starts minimized to system tray on Windows boot.");
            } else {
                startupNote.setText("Not registered - Save (with the box checked) registers it.");
            }
        };
        refreshStartupNote.run();
        startupNote.setWrapText(true);
        startupRow.getChildren().addAll(startupBox, startupNote);
        HBox.setHgrow(startupNote, Priority.ALWAYS);

        HBox idleRow = new HBox(10);
        idleRow.setAlignment(Pos.CENTER_LEFT);
        CheckBox idleBox = new CheckBox("Idle dimming");
        idleBox.setSelected(cfg.idleDimmingEnabled);
        idleBox.setMinWidth(110);
        Label idleLbl = new Label("after");
        Spinner<Integer> idleSp = new Spinner<>(1, 60, cfg.idleMinutes);
        idleSp.setPrefWidth(75); idleSp.setEditable(true); restrictToDigits(idleSp);
        idleSp.disableProperty().bind(idleBox.selectedProperty().not());
        Label idleMinLbl = new Label("minutes");
        idleRow.getChildren().addAll(idleBox, idleLbl, idleSp, idleMinLbl);

        // Auto Power Saver at low battery - the max-runtime safety net. When the
        // battery sinks to this % while discharging, Power Saver + EcoQoS engage
        // automatically (and a toast says so) instead of the laptop just dying.
        HBox autoSaverRow = new HBox(10);
        autoSaverRow.setAlignment(Pos.CENTER_LEFT);
        Label asLbl = new Label("Auto Power Saver at");
        asLbl.setMinWidth(130);
        Spinner<Integer> autoSaverSp = new Spinner<>(0, 60, cfg.autoSaverAtPercent);
        autoSaverSp.setPrefWidth(75); autoSaverSp.setEditable(true); restrictToDigits(autoSaverSp);
        Label asPctLbl = new Label("% battery (0 = off)");
        asPctLbl.setStyle("-fx-font-size: 11px; -fx-text-fill: -wbs-text-muted;");
        autoSaverRow.getChildren().addAll(asLbl, autoSaverSp, asPctLbl);
        Label asHint = new Label("Fires once per discharge and re-arms 5% above the threshold. Windows Efficiency Mode also requires EcoQoS to be enabled; games and protected apps remain excluded.");
        asHint.setStyle("-fx-font-size: 10px; -fx-text-fill: -wbs-text-muted;"); asHint.setWrapText(true);

        // --- Elevation (Run as Administrator) row ---
        // Without elevation Windows denies OpenProcess on elevated/system/service
        // processes, which is why EcoQoS "doesn't throttle all processes" as normal user.
        HBox elevRow = new HBox(10);
        elevRow.setAlignment(Pos.CENTER_LEFT);
        boolean elevated = ElevationUtil.isRunningElevated();
        Label elevStatus = new Label(elevated
                ? "Running elevated - Windows may permit more eligible processes; protected and session-0 processes remain excluded"
                : "Running as standard user - elevated and protected processes may be unavailable to EcoQoS");
        elevStatus.setWrapText(true);
        elevStatus.setStyle("-fx-font-size: 10px; -fx-text-fill: -wbs-text-muted;");
        HBox.setHgrow(elevStatus, Priority.ALWAYS);
        Button elevBtn = new Button("Restart as Administrator");
        elevBtn.getStyleClass().add("secondary-btn");
        elevBtn.setDisable(elevated || onRestartAsAdmin == null);
        elevBtn.setOnAction(e -> {
            Alert confirm = new Alert(Alert.AlertType.CONFIRMATION,
                    "Restart Pacekiln with Administrator rights?\n\nA UAC prompt will appear. The elevated instance can throttle elevated and background-service processes too (full EcoQoS coverage).",
                    ButtonType.YES, ButtonType.NO);
            confirm.setHeaderText("Restart as Administrator");
            confirm.initOwner(stage);
            confirm.showAndWait().ifPresent(bt -> {
                if (bt == ButtonType.YES && onRestartAsAdmin != null) onRestartAsAdmin.run();
            });
        });
        elevRow.getChildren().addAll(elevBtn, elevStatus);

        sysCard.getChildren().addAll(sysTitle, startupRow, idleRow, autoSaverRow, asHint, elevRow);
        outer.getChildren().add(sysCard);

        // --- Efficiency Mode (EcoQoS) Card ---
        VBox ecoSettingsCard = new VBox(10);
        ecoSettingsCard.getStyleClass().add("card");
        ecoSettingsCard.setPadding(new Insets(12));
        Label ecoStTitle = new Label("Efficiency Mode (EcoQoS) throttling");
        ecoStTitle.getStyleClass().add("card-title");
        CheckBox ecoStBox = new CheckBox("Enable real-time background EcoQoS throttling (Efficiency Mode)");
        // Draft only: unsaved toggles must not affect the live poller. Refreshed
        // from live state whenever the Settings tab is shown; committed on Save.
        ecoStBox.setSelected(vm.isEcoQosEnabled());
        tab.selectedProperty().addListener((o, was, is) -> {
            if (Boolean.TRUE.equals(is)) ecoStBox.setSelected(vm.isEcoQosEnabled());
        });

        HBox ecoWlRow = new HBox(10);
        ecoWlRow.setAlignment(Pos.CENTER_LEFT);
        Label ecoWlLbl = new Label("Excluded Apps:");
        ecoWlLbl.setMinWidth(110);
        TextField ecoWlField = new TextField(cfg.ecoQosWhitelistStr != null ? cfg.ecoQosWhitelistStr : "");
        ecoWlField.setPromptText("exe names separated by comma (e.g. game.exe, obs64.exe)");
        HBox.setHgrow(ecoWlField, Priority.ALWAYS);
        ecoWlRow.getChildren().addAll(ecoWlLbl, ecoWlField);

        Label ecoStHint = new Label("EcoQoS is a Windows scheduling hint for eligible background apps. Auto-runs on confirmed battery or with Power Saver; manual enable runs immediately. Foreground, visible, game, anti-cheat, session-0 and protected processes remain excluded. Admin may allow more elevated user apps; Windows can still deny access.");
        ecoStHint.setStyle("-fx-font-size: 10px; -fx-text-fill: -wbs-text-muted;"); ecoStHint.setWrapText(true);
        ecoSettingsCard.getChildren().addAll(ecoStTitle, ecoStBox, ecoWlRow, ecoStHint);
        outer.getChildren().add(ecoSettingsCard);

        // --- Updates + Theme card ---
        VBox updCard = new VBox(10);
        updCard.getStyleClass().add("card");
        updCard.setPadding(new Insets(12));
        Label updTitle = new Label("Updates & Appearance");
        updTitle.getStyleClass().add("card-title");

        Label curVer = new Label("Current version: v" + AppConstants.VERSION);
        curVer.setStyle("-fx-font-size: 11px; -fx-font-weight: bold;");

        HBox updRow = new HBox(10);
        updRow.setAlignment(Pos.CENTER_LEFT);
        TextField repoField = new TextField(cfg.updateRepoSlug != null ? cfg.updateRepoSlug : "");
        repoField.setPromptText("user/repo"); repoField.setPrefWidth(220); HBox.setHgrow(repoField, Priority.ALWAYS);
        Label repoLbl = new Label("Repo:");
        updRow.getChildren().addAll(repoLbl, repoField);

        // Manual check + inline result
        HBox checkRow = new HBox(10);
        checkRow.setAlignment(Pos.CENTER_LEFT);
        Button checkNowBtn = new Button("Check for updates now");
        checkNowBtn.getStyleClass().add("secondary-btn");
        Label checkStatus = new Label();
        checkStatus.setStyle("-fx-font-size: 11px;");
        checkStatus.setWrapText(true);
        HBox.setHgrow(checkStatus, Priority.ALWAYS);
        Hyperlink releasesLink = new Hyperlink("Open releases page");
        releasesLink.setStyle("-fx-font-size: 11px;");
        releasesLink.setManaged(false);
        releasesLink.setVisible(false);
        releasesLink.setOnAction(e -> {
            String slug = repoField.getText().trim();
            // Re-validate at click time: the field may have been edited after the check.
            if (slug.matches("[A-Za-z0-9._-]+/[A-Za-z0-9._-]+")) {
                try { Desktop.getDesktop().browse(URI.create("https://github.com/" + slug + "/releases/latest")); } catch (Exception ignored) {}
            }
        });
        checkRow.getChildren().addAll(checkNowBtn, checkStatus, releasesLink);

        checkNowBtn.setOnAction(e -> {
            String slug = repoField.getText().trim();
            if (slug.isBlank() || slug.contains("REPLACE_ME")) {
                checkStatus.setText("Enter a repo slug (user/repo) first.");
                releasesLink.setManaged(false);
                releasesLink.setVisible(false);
                return;
            }
            if (!slug.matches("[A-Za-z0-9._-]+/[A-Za-z0-9._-]+")) {
                checkStatus.setText("Invalid slug - expected user/repo format.");
                releasesLink.setManaged(false);
                releasesLink.setVisible(false);
                return;
            }
            checkNowBtn.setDisable(true);
            checkStatus.setText("Checking " + slug + " ...");
            releasesLink.setManaged(false);
            releasesLink.setVisible(false);
            Thread t = new Thread(() -> {
                UpdateCheckService.UpdateInfo info = new UpdateCheckService().check(slug);
                Platform.runLater(() -> {
                    checkNowBtn.setDisable(false);
                    if (info == null) {
                        checkStatus.setText("No update info - repo not found, offline, or no releases published.");
                    } else if (info.newer()) {
                        checkStatus.setText("Update available: " + info.latestTag() + " (you have v" + AppConstants.VERSION + ")");
                        releasesLink.setManaged(true);
                        releasesLink.setVisible(true);
                    } else {
                        checkStatus.setText("You are up to date (latest is " + info.latestTag() + ").");
                    }
                });
            }, "update-check-now");
            t.setDaemon(true);
            t.start();
        });

        Label updHint = new Label("No automatic update checks - nothing phones home. \"Check for updates now\" queries the GitHub API only when you click it.");
        updHint.setStyle("-fx-font-size: 10px; -fx-text-fill: -wbs-text-muted;"); updHint.setWrapText(true);
        HBox themeRow = new HBox(10);
        themeRow.setAlignment(Pos.CENTER_LEFT);
        Label themeLbl = new Label("Theme:");
        themeLbl.setMinWidth(55);
        ComboBox<String> themeBox = new ComboBox<>(FXCollections.observableArrayList("Dark", "Light"));
        themeBox.setValue(cfg.theme != null ? cfg.theme : "Dark");
        themeBox.setPrefWidth(120);
        themeBox.setOnAction(e-> {
            Scene sc = outer.getScene();
            if(sc==null) return;
            sc.getStylesheets().removeIf(s->s.contains("Light.css")||s.contains("Dark.css"));
            String css = "Light".equalsIgnoreCase(themeBox.getValue()) ? "/styles/Light.css" : "/styles/Dark.css";
            var url=getClass().getResource(css);
            if(url!=null) sc.getStylesheets().add(url.toExternalForm());
        });
        themeRow.getChildren().addAll(themeLbl, themeBox);
        updCard.getChildren().addAll(updTitle, curVer, updRow, checkRow, updHint, themeRow);
        outer.getChildren().add(updCard);

        if(isPortable){
            Label port = new Label("Portable mode - config next to exe, startup disabled");
            port.getStyleClass().add("banner-success");
            port.setWrapText(true); port.setMaxWidth(Double.MAX_VALUE);
            outer.getChildren().add(port);
        }

        // Save row
        HBox saveRow = new HBox(12);
        saveRow.setAlignment(Pos.CENTER_LEFT);
        saveRow.setPadding(new Insets(4,0,0,0));
        Button save = new Button("Save settings");
        save.setDisable(vm.isPreview()); // preview must never persist config/autostart
        save.getStyleClass().add("primary-btn");
        save.setStyle("-fx-font-weight: bold;");
        save.setMinWidth(120);
        Label status = new Label(); status.setStyle("-fx-text-fill: -wbs-accent-good; -fx-font-size: 11px;"); status.setWrapText(true); HBox.setHgrow(status, Priority.ALWAYS);
        saveRow.getChildren().addAll(save, status);

        save.setOnAction(ev->{
            if (vm.isPreview()) return; // defense in depth (button is disabled too)
            // Edit a COPY, then swap it in atomically - the live config must never
            // be mutated in place (background pollers read it)
            boolean ecoWasEnabled = vm.isEcoQosEnabled();
            SettingsService.Config saved = vm.copyConfigForUpdate();
            saved.chargeLimitPercent=(int)chargeSlider.getValue();
            saved.chargeLimitEnabled=chargeEnabled.isSelected();
            saved.hotkeyModifiers=mods[0]; saved.hotkeyVk=vk[0];
            saved.idleDimmingEnabled=idleBox.isSelected(); saved.idleMinutes=spinnerValue(idleSp, cfg.idleMinutes, 1, 60);
            saved.autoSaverAtPercent=spinnerValue(autoSaverSp, cfg.autoSaverAtPercent, 0, 60);
            saved.updateRepoSlug=repoField.getText().trim();
            saved.theme = themeBox.getValue();
            saved.ecoQosEnabled = ecoStBox.isSelected();
            saved.ecoQosWhitelistStr = ecoWlField.getText().trim();
            boolean autoStartOk = true;
            if(!isPortable){
                try{
                    if(startupBox.isSelected()){
                        // Must be the packaged exe, NOT the JVM: ProcessHandle.command()
                        // can be blank or return java.exe (dev runs) - both previously
                        // made the checkbox silently do nothing
                        String exe=com.batterysaver.util.AppExe.currentExePath();
                        if(exe==null){
                            autoStartOk = false;
                            new Alert(Alert.AlertType.WARNING,
                                "Auto-start needs the installed Pacekiln.exe - this is a dev/JAR run.",
                                ButtonType.OK).showAndWait();
                        } else ss.enable(exe);
                    } else ss.disable();
                }catch(Exception ex){ autoStartOk = false; new Alert(Alert.AlertType.WARNING, ex.getMessage()).showAndWait(); }
            }
            // Never persist "autostart ON" when registration failed - the next
            // launch would believe it is enabled while nothing is registered.
            saved.autoStart=startupBox.isSelected() && autoStartOk;
            if (startupBox.isSelected() && !autoStartOk) {
                // Dev/JAR run: keep the previous intent instead of silently
                // persisting false, which would tear down a packaged install's autostart.
                saved.autoStart = vm.getConfig().autoStart;
            }
            // Persist first; only swap live config / apply side effects on success.
            if (!vm.commitConfig(saved)) {
                status.setStyle("-fx-text-fill: -wbs-accent-crit;");
                status.setText("Save FAILED - could not write " + PortableMode.getConfigPath() + ". Previous settings kept.");
                return;
            }
            status.setStyle("-fx-text-fill: -wbs-accent-good;");
            if (optimizer != null) optimizer.setDimPercent(saved.dimPercent);
            vm.updateEcoQosWhitelist(saved.ecoQosWhitelistStr);
            // Only act when the switch actually changed: toggling on every save
            // started EcoQoS on AC when an unrelated setting was saved.
            if (saved.ecoQosEnabled != ecoWasEnabled) {
                vm.toggleEcoQos(saved.ecoQosEnabled);
            }
            refreshStartupNote.run();
            if (onSettingsSaved != null) {
                try { onSettingsSaved.run(); } catch (Exception ex) { System.err.println("Live apply failed: " + ex.getMessage()); }
            }
            status.setText("Saved to "+PortableMode.getConfigPath()+" (live settings applied in the background)");
        });

        outer.getChildren().add(saveRow);

        ScrollPane sp = new ScrollPane(outer);
        sp.setFitToWidth(true);
        sp.setStyle("-fx-background: transparent; -fx-background-color: transparent;");
        sp.setPadding(new Insets(0));

        tab.setContent(sp);
        return tab;
    }

    private Tab createAboutTab() {
        Tab tab = new Tab("About");
        tab.setClosable(false);
        VBox box = new VBox(12);
        box.setPadding(new Insets(20));
        box.setAlignment(Pos.TOP_LEFT);

        Label title = new Label(AppConstants.APP_FULL_NAME);
        title.setStyle("-fx-font-size: 18px; -fx-font-weight: bold;");

        Label ver = new Label("Version " + AppConstants.VERSION);
        ver.setStyle("-fx-font-size: 12px; -fx-text-fill: -wbs-text-muted;");

        Label desc = new Label("Pacekiln is a cross-OEM Windows battery saver.\nNo vendor drivers required - uses standard Windows APIs\n(GetSystemPowerStatus, powercfg, WMI) and works on Dell, HP, Lenovo, Asus, etc.");
        desc.setWrapText(true);
        desc.setStyle("-fx-font-size: 11px;");

        Hyperlink gh = new Hyperlink("GitHub: " + AppConstants.GITHUB_REPO);
        gh.setOnAction(e->{
            try{ Desktop.getDesktop().browse(URI.create("https://github.com/"+AppConstants.GITHUB_REPO)); }catch(Exception ex){}
        });
        if(AppConstants.GITHUB_REPO.contains("REPLACE_ME")) gh.setText("GitHub: (configure repo slug in Settings)");

        // Developer profile + issue tracker links
        Hyperlink dev = new Hyperlink("Developed by @" + AppConstants.GITHUB_PROFILE);
        dev.setStyle("-fx-font-size: 12px;");
        dev.setOnAction(e->{
            try{ Desktop.getDesktop().browse(URI.create("https://github.com/"+AppConstants.GITHUB_PROFILE)); }catch(Exception ex){}
        });
        Hyperlink issues = new Hyperlink("Report an issue / feature request");
        issues.setStyle("-fx-font-size: 11px;");
        issues.setOnAction(e->{
            try{ Desktop.getDesktop().browse(URI.create("https://github.com/"+AppConstants.GITHUB_REPO+"/issues")); }catch(Exception ex){}
        });
        HBox linkRow = new HBox(14, gh, dev);
        linkRow.setAlignment(Pos.CENTER_LEFT);

        Label lic = new Label("License: MIT - Free for personal and corporate use (0 cost).\nCredits: Built with JDK 21+ & JavaFX 21 & JNA 5.14");
        lic.setWrapText(true);
        lic.setStyle("-fx-font-size: 10px; -fx-text-fill: -wbs-text-muted;");

        Button closeBtn = new Button("Close to tray");
        closeBtn.setOnAction(e-> { if(onCloseToTray!=null) onCloseToTray.run(); });

        box.getChildren().addAll(title, ver, new Separator(), desc, linkRow, issues, lic, closeBtn);
        ScrollPane aboutScroll = new ScrollPane(box);
        aboutScroll.setFitToWidth(true);
        aboutScroll.setStyle("-fx-background: transparent; -fx-background-color: transparent;");
        tab.setContent(aboutScroll);
        return tab;
    }

    public Stage getStage() { return stage; }

    /** Real, honest summary of a CauseReport. No fabricated data. */
    private static String summarizeCauses(com.batterysaver.service.CauseFinderService.CauseReport r) {
        if (r == null) return "No data.";
        StringBuilder sb = new StringBuilder();
        sb.append(r.noBattery() ? "No battery (AC-only)." : "Battery: " + (r.batteryPercent() < 0 ? "unknown" : r.batteryPercent() + "%"));
        sb.append(r.acKnown() ? (r.onAc() ? " | AC online" : " | on battery") : " | AC unknown");
        if (r.charging()) sb.append(" | charging");
        if (r.batterySaverOn()) sb.append(" | Windows Battery Saver ON");
        sb.append("\nBattery history: ").append(r.trend());
        if (!r.topCpu().isEmpty()) {
            sb.append("\nTop CPU (real; CPU != power):");
            int i = 0;
            for (java.util.Map.Entry<String, Double> e : r.topCpu()) {
                sb.append("\n  - ").append(e.getKey()).append(" ").append(String.format("%.1f", e.getValue())).append("%");
                if (++i >= 5) break;
            }
        }
        if (!r.wakeSections().isEmpty()) sb.append("\nWake requests in: ").append(String.join(", ", r.wakeSections()));
        if (r.health() != null) {
            sb.append("\nBattery health: ").append(r.health().healthPercent() < 0
                    ? "unavailable" : BatteryHealthService.healthLabel(r.health().healthPercent()));
            sb.append(" | cycles ").append(r.health().cycleCount() < 0 ? "not reported" : r.health().cycleCount());
            if (r.health().source() != null && !r.health().source().isBlank()) {
                sb.append(" | source ").append(r.health().source());
            }
            if (r.health().estimateUnstable()) sb.append(" | suspect estimate");
            if (r.health().chargeCapHint()) sb.append(" | possible OEM charge limit");
        }
        sb.append("\nModern Standby: ").append(r.modernStandby() ? "S0" : "S3/unknown");
        for (String n : r.notes()) sb.append("\n· ").append(n);
        return sb.toString();
    }

    /**
     * JavaFX KeyCode values are NOT Windows virtual-key codes for punctuation
     * (COMMA=44 would register VK_SNAPSHOT). Letters, digits and F-keys match.
     */
    private static int toWindowsVk(javafx.scene.input.KeyCode code) {
        switch (code) {
            case ENTER: return 0x0D;
            case SPACE: return 0x20;
            case TAB: return 0x09;
            case ESCAPE: return 0x1B;
            case BACK_SPACE: return 0x08;
            case LEFT: return 0x25;
            case UP: return 0x26;
            case RIGHT: return 0x27;
            case DOWN: return 0x28;
            case HOME: return 0x24;
            case END: return 0x23;
            case PAGE_UP: return 0x21;
            case PAGE_DOWN: return 0x22;
            case INSERT: return 0x2D;
            case DELETE: return 0x2E;
            case SEMICOLON: return 0xBA;
            case EQUALS: return 0xBB;
            case COMMA: return 0xBC;
            case MINUS: return 0xBD;
            case PERIOD: return 0xBE;
            case SLASH: return 0xBF;
            case BACK_QUOTE: return 0xC0;
            case OPEN_BRACKET: return 0xDB;
            case BACK_SLASH: return 0xDC;
            case CLOSE_BRACKET: return 0xDD;
            case QUOTE: return 0xDE;
            default: return code.getCode();
        }
    }

    /** Prevents malformed spinner text: Spinner commits on focus loss and throws on non-numeric input. */
    private static void restrictToDigits(Spinner<Integer> sp) {
        sp.getEditor().setTextFormatter(new javafx.scene.control.TextFormatter<>(change ->
                change.getControlNewText().matches("\\d{0,3}") ? change : null));
    }

    /**
     * Reads an editable integer Spinner safely: typed text is only parsed on
     * commit, and getValue() can throw on malformed input - fall back to the
     * previous config value clamped to the spinner range instead of failing Save.
     */
    private static int spinnerValue(Spinner<Integer> sp, int fallback, int min, int max) {
        int v;
        try {
            v = sp.getValue();
        } catch (Exception e) {
            v = fallback;
        }
        return Math.max(min, Math.min(max, v));
    }
}

