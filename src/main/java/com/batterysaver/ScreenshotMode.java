package com.batterysaver;

import com.batterysaver.service.BatteryHealthService;
import com.batterysaver.service.BatteryHistoryService;
import com.batterysaver.service.SettingsService;
import com.batterysaver.view.ExpandedView;
import com.batterysaver.viewmodel.MainViewModel;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.image.PixelReader;
import javafx.scene.image.WritableImage;
import javafx.stage.Stage;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Preview + screenshot harness.
 *
 * {@code --screenshot <dir>}: build the REAL UI with SAMPLE data, exercise every
 * tab, render each to a PNG, then exit. It never constructs a polling
 * view-model, never touches power plans / brightness / process throttling, never
 * registers autostart, never phones home, and never kills anything. Used to
 * verify UI/UX and produce screenshots for docs without changing system power.
 */
public final class ScreenshotMode {

    private static final String[] TABS = {"Status", "Health", "Processes", "Settings", "About"};

    private ScreenshotMode() {}

    public static boolean requested(String[] args) {
        for (String a : args) if (a.equalsIgnoreCase("--screenshot") || a.equalsIgnoreCase("--preview")) return true;
        return false;
    }

    public static void launch(String[] args) {
        Application.launch(ScreenshotApp.class, args);
    }

    public static final class ScreenshotApp extends Application {
        @Override
        public void start(Stage primaryStage) {
            try {
                Path outDir = Path.of(outputDir(getParameters().getRaw()));
                Files.createDirectories(outDir);

                SettingsService.Config cfg = new SettingsService.Config();
                cfg.autoSaverAtPercent = 0;      // never auto-change power
                cfg.ecoQosEnabled = false;       // never throttle
                cfg.idleDimmingEnabled = false;  // never dim
                cfg.chargeLimitEnabled = false;  // no notifications
                cfg.autoStart = false;           // never touch autostart

                MainViewModel vm = MainViewModel.forPreview(cfg);
                // sample, representative data
                vm.batteryPercentProperty().set(67);
                vm.acOnlineProperty().set(false);
                vm.chargingProperty().set(false);
                vm.statusLineProperty().set("Draining 4%/hr - 9h 30m left");
                vm.drainLabelProperty().set("Draining 4%/hr - 9h 30m left");
                vm.timeRemainingProperty().set("9h 30m");
                vm.healthPercentProperty().set(88);
                vm.healthShortProperty().set("Health: 88% | Cycles 142");
                vm.healthTextProperty().set("Health: 88% | Design 52000 mWh / Full 45760 mWh | Cycles 142");
                vm.healthDetailProperty().set("Design capacity: 52000 mWh\nFull charge capacity: 45760 mWh\nHealth: 88%\nCycle count: 142");
                vm.standbyNoteProperty().set("Modern Standby (S0 Low Power Idle) detected.");
                vm.throttledCountProperty().set(0);
                vm.getProcessRows().addAll(
                        new MainViewModel.ProcessRow("chrome.exe", 12.4),
                        new MainViewModel.ProcessRow("msedge.exe", 5.1),
                        new MainViewModel.ProcessRow("spotify.exe", 2.0),
                        new MainViewModel.ProcessRow("onedrive.exe", 0.6),
                        new MainViewModel.ProcessRow("discord.exe", 0.3));

                BatteryHistoryService hist = new BatteryHistoryService(Files.createTempDirectory("wbs-shot").resolve("history.csv"));
                seedSampleHistory(hist);
                ExpandedView view = new ExpandedView(vm, hist, new BatteryHealthService(),
                        () -> {}, () -> {}, () -> {}, () -> {});
                Stage stage = view.createStage();
                stage.setTitle("WBS - Screenshot preview");
                stage.show();

                final Path dir = outDir;
                Platform.runLater(() -> captureTabs(view, stage.getScene(), dir, 0));
            } catch (Throwable t) {
                System.err.println("Screenshot mode failed: " + t);
                Platform.exit();
                System.exit(1);
            }
        }

        private static void captureTabs(ExpandedView view, Scene scene, Path dir, int idx) {
            if (idx >= TABS.length) { Platform.exit(); return; }
            String name = TABS[idx];
            view.selectTab(name);
            // two pulses so CSS + layout settle before snapshot
            Platform.runLater(() -> Platform.runLater(() -> {
                try {
                    WritableImage img = scene.snapshot(new WritableImage((int) scene.getWidth(), (int) scene.getHeight()));
                    File out = dir.resolve("wbs-" + name.toLowerCase() + ".png").toFile();
                    writePng(img, out);
                    System.out.println("Wrote " + out);
                } catch (Throwable t) {
                    System.err.println("snapshot " + name + " failed: " + t);
                }
                // give layout a moment, then next tab
                javafx.animation.PauseTransition pause = new javafx.animation.PauseTransition(javafx.util.Duration.millis(250));
                pause.setOnFinished(e -> captureTabs(view, scene, dir, idx + 1));
                pause.play();
            }));
        }

        private static void writePng(WritableImage img, File out) throws Exception {
            int w = (int) img.getWidth();
            int h = (int) img.getHeight();
            BufferedImage bi = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
            PixelReader pr = img.getPixelReader();
            for (int y = 0; y < h; y++)
                for (int x = 0; x < w; x++)
                    bi.setRGB(x, y, pr.getArgb(x, y));
            ImageIO.write(bi, "png", out);
        }

        private static String outputDir(java.util.List<String> raw) {
            for (int i = 0; i < raw.size(); i++) {
                if (raw.get(i).equalsIgnoreCase("--screenshot")) {
                    if (i + 1 < raw.size() && !raw.get(i + 1).startsWith("--")) return raw.get(i + 1);
                }
            }
            return "screenshots";
        }

        private static void seedSampleHistory(BatteryHistoryService hist) {
            long base = System.currentTimeMillis() - 2L * 60 * 60 * 1000;
            // can't append with custom timestamps via API; just append current samples
            for (int i = 0; i < 8; i++) hist.append(80 - i, false);
        }
    }
}
