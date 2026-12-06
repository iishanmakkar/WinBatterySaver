package com.batterysaver.util;

import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Single-instance enforcement via file lock.
 * Lock file: %APPDATA%\BatterySaver\.lock
 * If lock cannot be acquired, caller should signal existing instance and exit.
 * Fail-open: if any exception occurs, return true (allow launch) rather than blocking legitimate use.
 */
public class SingleInstanceGuard {
    private static FileLock lock;
    private static RandomAccessFile raf;
    private static Path lockFile;
    private static boolean hookRegistered;

    private static Path baseDir() {
        if (PortableMode.isPortable()) return PortableMode.getExeDir();
        String appData = System.getenv("APPDATA");
        if (appData == null || appData.isBlank()) appData = System.getProperty("java.io.tmpdir");
        return Path.of(appData, "BatterySaver");
    }

    public static synchronized boolean acquire() {
        // Guard against a second acquire on the same JVM (UAC re-acquire path):
        // overwriting raf would leak the first handle and lock.
        if (lock != null) return true;
        RandomAccessFile opened = null;
        try {
            lockFile = baseDir().resolve(".lock");
            Files.createDirectories(lockFile.getParent());
            opened = new RandomAccessFile(lockFile.toFile(), "rw");
            FileLock acquired = opened.getChannel().tryLock();
            if (acquired == null) {
                // Another instance holds the lock
                try { opened.close(); } catch (Exception ignored) {}
                return false;
            }
            raf = opened;
            lock = acquired;
            // Shutdown hook only needs one release; release() is idempotent.
            if (!hookRegistered) {
                hookRegistered = true;
                Runtime.getRuntime().addShutdownHook(new Thread(SingleInstanceGuard::release));
            }
            return true;
        } catch (Exception e) {
            if (opened != null) { try { opened.close(); } catch (Exception ignored) {} }
            System.err.println("SingleInstanceGuard.acquire failed (fail-open): " + e.getMessage());
            return true;
        }
    }

    public static synchronized void release() {
        try {
            if (lock != null) {
                lock.release();
                lock = null;
            }
            if (raf != null) {
                raf.close();
                raf = null;
            }
        } catch (Exception ignored) {}
    }

    /**
     * Signal existing instance to focus itself by writing a flag file it polls.
     */
    public static void signalFocus() {
        try {
            Path flag = baseDir().resolve("focus-me.flag");
            Files.createDirectories(flag.getParent());
            Files.writeString(flag, String.valueOf(System.currentTimeMillis()));
        } catch (Exception e) {
            System.err.println("SingleInstanceGuard.signalFocus failed: " + e.getMessage());
        }
    }

    public static Path getFocusFlagPath() {
        return baseDir().resolve("focus-me.flag");
    }

    public static Path getLockFile() { return lockFile; }
}
