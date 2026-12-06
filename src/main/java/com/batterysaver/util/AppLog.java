package com.batterysaver.util;

import com.batterysaver.constants.AppConstants;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * Minimal support logging for a windowless desktop app.
 * <p>
 * The packaged launcher has no console, so every {@code System.err} diagnostic is
 * discarded in production. {@link #install(List)} tees stderr to a rotating log
 * file next to the config (or the temp dir when that is not writable), installs an
 * uncaught-exception handler, and enables gated {@link #debug(String)} output via
 * {@code --debug} or {@code PACEKILN_DEBUG=1}.
 * <p>
 * Deliberately no logging framework: one stream and one boolean cover this app.
 */
public final class AppLog {

    private static final long MAX_BYTES = 1_048_576; // rotate at ~1 MB
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static volatile boolean debugEnabled;
    private static volatile Path logFile;
    private static PrintStream tee; // strong ref: System.err holds it too, but keep it explicit

    private AppLog() {}

    /** Call once, as early as possible (before anything else can fail). Idempotent. */
    public static synchronized void install(List<String> args) {
        if (tee != null) return;
        debugEnabled = (args != null && args.stream().anyMatch(a -> a.equalsIgnoreCase("--debug")))
                || "1".equals(System.getenv("PACEKILN_DEBUG"));

        PrintStream originalErr = System.err;
        Path file = resolveLogFile();
        PrintStream fileStream = openLogStream(file);
        if (fileStream == null) {
            logFile = null; // read-only everywhere: keep console behavior unchanged
            return;
        }
        logFile = file;
        tee = new PrintStream(new TeeOutputStream(originalErr, fileStream), true);
        System.setErr(tee);
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            tee.println("[" + stamp() + "] UNCAUGHT on thread " + t.getName());
            e.printStackTrace(tee);
        });
        tee.println("[" + stamp() + "] ---- " + AppConstants.APP_NAME + " " + AppConstants.VERSION
                + " (WinBatterySaver) starting, debug=" + debugEnabled + " ----");
    }

    /** Gated verbose output; goes to the log file when installed. */
    public static void debug(String msg) {
        if (!debugEnabled) return;
        String line = "[" + stamp() + "] DEBUG " + msg;
        PrintStream out = tee;
        if (out != null) out.println(line);
        else System.err.println(line);
    }

    public static boolean isDebug() {
        return debugEnabled;
    }

    /** The active log file, or {@code null} when logging could not be installed. */
    public static Path logFile() {
        return logFile;
    }

    /** Timestamped line at normal (non-debug) level. */
    public static void info(String msg) {
        String line = "[" + stamp() + "] " + msg;
        PrintStream out = tee;
        if (out != null) out.println(line);
        else System.err.println(line);
    }

    private static String stamp() {
        return LocalDateTime.now().format(STAMP);
    }

    private static Path resolveLogFile() {
        Path dir = PortableMode.getConfigPath().getParent();
        if (dir != null && ensureWritable(dir)) {
            return dir.resolve("pacekiln.log");
        }
        return Path.of(System.getProperty("java.io.tmpdir"), "pacekiln.log");
    }

    private static boolean ensureWritable(Path dir) {
        try {
            Files.createDirectories(dir);
            return Files.isWritable(dir);
        } catch (Exception e) {
            return false;
        }
    }

    private static PrintStream openLogStream(Path file) {
        try {
            if (file != null && Files.exists(file) && Files.size(file) > MAX_BYTES) {
                Path old = file.resolveSibling(file.getFileName() + ".1");
                Files.deleteIfExists(old);
                Files.move(file, old);
            }
            return new PrintStream(new FileOutputStream(file.toFile(), true), true);
        } catch (Exception e) {
            return null;
        }
    }

    /** Writes to both the original console stream (dev) and the log file. */
    private static final class TeeOutputStream extends OutputStream {
        private final OutputStream first;
        private final OutputStream second;

        TeeOutputStream(OutputStream first, OutputStream second) {
            this.first = first;
            this.second = second;
        }

        @Override
        public void write(int b) throws IOException {
            first.write(b);
            second.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            first.write(b, off, len);
            second.write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            first.flush();
            second.flush();
        }

        @Override
        public void close() throws IOException {
            try {
                first.close();
            } finally {
                second.close();
            }
        }
    }
}
