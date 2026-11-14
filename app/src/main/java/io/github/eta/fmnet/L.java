package io.github.eta.fmnet;

import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Lightweight logger that also mirrors into a file so we can debug on-device without logcat. */
public final class L {
    private static final String TAG = "EtaFmNet";
    private static final long MAX = 512 * 1024;
    private static final Object LOCK = new Object();

    private L() {
    }

    public static void i(String msg) {
        Log.i(TAG, msg);
        append("I", msg);
    }

    public static void e(String msg) {
        Log.e(TAG, msg);
        append("E", msg);
    }

    public static void e(String msg, Throwable t) {
        Log.e(TAG, msg, t);
        append("E", msg + " :: " + Log.getStackTraceString(t));
    }

    private static void append(String level, String msg) {
        try {
            File f = Config.logFile();
            if (f == null) {
                return;
            }
            synchronized (LOCK) {
                if (f.length() > MAX) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
                File parent = f.getParentFile();
                if (parent != null && !parent.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                String time = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
                FileWriter w = new FileWriter(f, true);
                try {
                    w.write(time);
                    w.write(' ');
                    w.write(level);
                    w.write(' ');
                    w.write(msg);
                    w.write('\n');
                } finally {
                    w.close();
                }
            }
        } catch (Throwable ignored) {
        }
    }
}
