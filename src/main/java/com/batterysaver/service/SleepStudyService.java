package com.batterysaver.service;

import com.batterysaver.util.SystemCommands;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * On-demand wrapper around Windows' built-in Modern Standby SleepStudy.
 * It does not change power settings or edit the report. Windows writes the
 * report only to the destination the user chose. Admin access may be required.
 */
public final class SleepStudyService {
    private static final long TIMEOUT_SECONDS = 120;

    /** Build an argument vector, never a shell command. Useful for testing. */
    public static List<String> command(Path output, int days) {
        if (output == null) throw new IllegalArgumentException("output path is required");
        if (days < 1 || days > 28) throw new IllegalArgumentException("SleepStudy duration must be 1..28 days");
        return List.of("powercfg", "/sleepstudy", "/duration", Integer.toString(days), "/output", output.toAbsolutePath().toString());
    }

    /** Generate a real Windows report. Throws with the actual command output on failure. */
    public Path generate(Path output, int days) throws IOException, InterruptedException {
        Path target = output.toAbsolutePath();
        Path parent = target.getParent();
        if (parent == null || !Files.isDirectory(parent)) throw new IOException("Output folder does not exist");
        // Use a fresh sibling so a stale pre-existing report cannot look like success.
        Path generated = Files.createTempFile(parent, "sleepstudy-", ".html");
        Files.deleteIfExists(generated);
        try {
            List<String> args = command(generated, days);
            Process p = SystemCommands.builder(args).redirectErrorStream(true).start();
            StringBuilder text = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = in.readLine()) != null) {
                        synchronized (text) { if (text.length() < 32_000) text.append(line).append(System.lineSeparator()); }
                    }
                } catch (IOException ignored) {}
            }, "sleepstudy-output");
            reader.setDaemon(true);
            reader.start();
            boolean finished;
            try { finished = p.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) {
                p.destroyForcibly();
                Thread.currentThread().interrupt();
                throw interrupted;
            }
            if (!finished) {
                p.destroyForcibly();
                p.waitFor(2, TimeUnit.SECONDS);
                throw new IOException("SleepStudy timed out after " + TIMEOUT_SECONDS + " seconds");
            }
            reader.join(1000);
            if (p.exitValue() != 0 || !Files.isRegularFile(generated) || Files.size(generated) == 0) {
                String details;
                synchronized (text) { details = text.toString().trim(); }
                throw new IOException(details.isBlank()
                        ? "SleepStudy failed (powercfg exit " + p.exitValue() + "); try running Pacekiln as Administrator"
                        : "SleepStudy failed: " + details);
            }
            try {
                Files.move(generated, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(generated, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            return target;
        } finally { Files.deleteIfExists(generated); }
    }
}
