package io.nozygisk.shizuku.server;

import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Thread-safe logger writing timestamped entries to both logcat and runtime/daemon.log.
 */
public final class DaemonLogger {

    public static final String LOGCAT_TAG = "NoZygiskShizuku";
    private static final long MAX_LOG_BYTES = 512L * 1024L;

    private final File logFile;
    private final String component;
    private final Object lock = new Object();
    private final SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);

    public DaemonLogger(File logFile, String component) {
        this.logFile = logFile;
        this.component = component;
        File parent = logFile.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
    }

    public void i(String msg) {
        write("I", Log.INFO, msg, null);
    }

    public void i(String fmt, Object... args) {
        i(safeFormat(fmt, args));
    }

    public void w(String msg) {
        write("W", Log.WARN, msg, null);
    }

    public void w(String fmt, Object... args) {
        w(safeFormat(fmt, args));
    }

    public void w(String msg, Throwable tr) {
        write("W", Log.WARN, msg, tr);
    }

    public void e(String msg) {
        write("E", Log.ERROR, msg, null);
    }

    public void e(String fmt, Object... args) {
        e(safeFormat(fmt, args));
    }

    public void e(String msg, Throwable tr) {
        write("E", Log.ERROR, msg, tr);
    }

    private String safeFormat(String fmt, Object... args) {
        try {
            return String.format(Locale.US, fmt, args);
        } catch (Throwable t) {
            return fmt;
        }
    }

    private void write(String level, int logcatPriority, String msg, Throwable tr) {
        String fullMsg = tr == null ? msg : (msg + "\n" + Log.getStackTraceString(tr));
        try {
            Log.println(logcatPriority, LOGCAT_TAG, "[" + component + "] " + fullMsg);
        } catch (Throwable ignored) {
        }

        synchronized (lock) {
            try {
                rotateIfNeeded();
                String line = dateFormat.format(new Date()) + " [" + level + "/" + component + "] " + fullMsg + "\n";
                try (OutputStreamWriter writer = new OutputStreamWriter(
                        new FileOutputStream(logFile, true), StandardCharsets.UTF_8)) {
                    writer.write(line);
                    writer.flush();
                }
            } catch (IOException ignored) {
            }
        }
    }

    private void rotateIfNeeded() {
        if (logFile.exists() && logFile.length() > MAX_LOG_BYTES) {
            File backup = new File(logFile.getAbsolutePath() + ".old");
            if (backup.exists()) {
                //noinspection ResultOfMethodCallIgnored
                backup.delete();
            }
            //noinspection ResultOfMethodCallIgnored
            logFile.renameTo(backup);
        }
    }
}
