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
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Preview + screenshot harness.
 *
 * {@code --screenshot <dir>}: build the REAL UI with NO power changes and NO fabricated data, exercise every
 * tab, render each to a PNG, then exit. {@code --preview} shows the same real UI and writes nothing. It never constructs a polling
 * view-model, never touches power plans / brightness / process throttling, never
 * registers autostart, never phones home, and never kills anything. Used to
 * verify UI/UX and produce screenshots for docs without changing system power.
 */
public final class ScreenshotMode {

    private static final String[] TABS = {"Status", "Health", "Processes", "Inspection", "Settings", "About"};
    private static final AtomicInteger failures = new AtomicInteger();

    private ScreenshotMode() {}

    public static boolean requested(String[] args) {
        for (String a : args) if (a.equalsIgnoreCase("--screenshot") || a.equalsIgnoreCase("--preview")) return true;
        return false;
    }

    public static void launch(String[] args) {
        Application.launch(ScreenshotApp.class, args);
    }

    public static final class ScreenshotApp extends Application {
        /** "screenshot" writes PNGs; "preview" only shows the real UI. */
        private static String mode = "screenshot";

        @Override
        public void start(Stage primaryStage) {
            try {
                java.util.List<String> raw = getParameters().getRaw();
                mode = raw.stream().anyMatch(a -> a.equalsIgnoreCase("--screenshot")) ? "screenshot" : "preview";
                Path outDir = Path.of(outputDir(raw));
                if (mode.equals("screenshot")) Files.createDirectories(outDir);

                SettingsService.Config cfg = new SettingsService.Config();
                cfg.autoSaverAtPercent = 0;      // never auto-change power
                cfg.ecoQosEnabled = false;       // never throttle
                cfg.idleDimmingEnabled = false;  // never dim
                cfg.chargeLimitEnabled = false;  // no notifications
                cfg.autoStart = false;           // never touch autostart

                Path histDir = mode.equals("screenshot") ? outDir : Path.of(System.getProperty("java.io.tmpdir"));
                BatteryHistoryService hist = new BatteryHistoryService(histDir.resolve(java.util.UUID.randomUUID() + ".csv"));
                MainViewModel vm = MainViewModel.forPreview(cfg, hist);
                // no fabricated data; temp history starts empty
                ExpandedView view = new ExpandedView(vm, hist, new BatteryHealthService(),
                        null, null, null, null);
                Stage stage = view.createStage();
                stage.setTitle("Pacekiln - Screenshot preview");
                stage.show();

                if (mode.equals("preview")) {
                    // Show-only: exercise the tab switcher, write nothing, and stay
                    // open until the user closes the window.
                    view.selectTab("Status");
                    return;
                }
                final Path dir = outDir;
                Platform.runLater(() -> captureTabs(view, stage.getScene(), dir, 0));
            } catch (Throwable t) {
                System.err.println("Screenshot mode failed: " + t);
                Platform.exit();
                System.exit(1);
            }
        }

        private static void captureTabs(ExpandedView view, Scene scene, Path dir, int idx) {
            if (idx >= TABS.length) {
                // Per-run result, not file existence: a stale PNG must not pass a failed run.
                if (failures.get() > 0) {
                    System.err.println("Screenshot mode failed: " + failures.get() + " tab(s) failed");
                    Platform.exit();
                    System.exit(1);
                }
                Platform.exit();
                return;
            }
            String name = TABS[idx];
            view.selectTab(name);
            // two pulses so CSS + layout settle before snapshot
            Platform.runLater(() -> Platform.runLater(() -> {
                try {
                    if (!view.isTabSelected(name)) throw new IllegalStateException("Tab selection failed: " + name);
                    WritableImage img = scene.snapshot(new WritableImage((int) scene.getWidth(), (int) scene.getHeight()));
                    File out = dir.resolve("wbs-" + name.toLowerCase(java.util.Locale.ROOT) + ".png").toFile();
                    writePng(img, out);
                    System.out.println("Wrote " + out);
                } catch (Throwable t) {
                    failures.incrementAndGet();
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
            if (!ImageIO.write(bi, "png", out)) throw new java.io.IOException("PNG encoder unavailable");
        }

        private static String outputDir(java.util.List<String> raw) {
            for (int i = 0; i < raw.size(); i++) {
                if (raw.get(i).equalsIgnoreCase("--screenshot")) {
                    if (i + 1 < raw.size() && !raw.get(i + 1).startsWith("--")) return raw.get(i + 1);
                }
            }
            return "screenshots";
        }

        // removed: no sample data is injected (100% real, nothing fabricated)
    }
}
