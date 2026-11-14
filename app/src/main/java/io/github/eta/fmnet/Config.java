package io.github.eta.fmnet;

import android.os.Environment;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Account storage. The module's own Activity writes it; the hooked file manager process reads it.
 * Lives on shared storage because the two processes run under different uids.
 */
public final class Config {
    public static final String PKG = "io.github.eta.fmnet";

    private static final Object LOCK = new Object();
    private static List<Account> cache;
    private static long cacheStamp = -1;
    private static File dir;

    private Config() {
    }

    public static File mediaDir() {
        return new File(Environment.getExternalStorageDirectory(), "Android/media/" + PKG);
    }

    public static File legacyDir() {
        return new File(Environment.getExternalStorageDirectory(), ".eta-fmnet");
    }

    /** Directory actually used for read/write; probed once. */
    public static File dir() {
        synchronized (LOCK) {
            if (dir != null) {
                return dir;
            }
            File[] candidates = {mediaDir(), legacyDir()};
            for (File d : candidates) {
                try {
                    if (!d.exists() && !d.mkdirs()) {
                        continue;
                    }
                    File probe = new File(d, ".probe");
                    FileOutputStream out = new FileOutputStream(probe);
                    out.write(1);
                    out.close();
                    //noinspection ResultOfMethodCallIgnored
                    probe.delete();
                    dir = d;
                    return dir;
                } catch (Throwable t) {
                    L.e("dir probe failed for " + d, t);
                }
            }
            dir = mediaDir();
            return dir;
        }
    }

    public static File logFile() {
        return new File(dir(), "module.log");
    }

    private static File readFile() {
        File a = new File(mediaDir(), "config.json");
        File b = new File(legacyDir(), "config.json");
        if (a.exists() && b.exists()) {
            return a.lastModified() >= b.lastModified() ? a : b;
        }
        return a.exists() ? a : (b.exists() ? b : a);
    }

    /**
     * The legacy /sdcard/.eta-fmnet copy is only readable by processes that already hold
     * all-files access (i.e. the hooked file manager). Whenever such a process sees a newer
     * legacy file, copy it to our own Android/media dir so the module UI can read it too.
     */
    private static void healLegacyCopy() {
        try {
            File media = new File(mediaDir(), "config.json");
            File legacy = new File(legacyDir(), "config.json");
            if (!legacy.isFile() || !legacy.canRead() || legacy.length() == 0) {
                return;
            }
            if (media.isFile() && media.lastModified() >= legacy.lastModified()) {
                return;
            }
            if (!mediaDir().isDirectory() && !mediaDir().mkdirs()) {
                return;
            }
            java.io.FileInputStream in = new java.io.FileInputStream(legacy);
            FileOutputStream out;
            try {
                out = new FileOutputStream(media);
                try {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                } finally {
                    out.close();
                }
            } finally {
                in.close();
            }
            L.i("migrated legacy config to " + media);
        } catch (Throwable t) {
            L.e("heal legacy config failed", t);
        }
    }

    /** Cross-process flag: lives in config.json because the module app and the hooked app
     *  have separate SharedPreferences heaps. */
    public static boolean autoRefresh() {
        try {
            File f = readFile();
            if (!f.isFile()) {
                return false;
            }
            String text = readAll(f);
            return new JSONObject(text).optBoolean("autoRefresh", false);
        } catch (Throwable t) {
            return false;
        }
    }

    public static void setAutoRefresh(boolean value) {
        try {
            File f = readFile();
            JSONObject root = f.isFile() ? new JSONObject(readAll(f)) : new JSONObject();
            root.put("autoRefresh", value);
            writeRoot(root);
        } catch (Throwable t) {
            L.e("save autoRefresh failed", t);
        }
    }

    /** 小于这个体积（MB）的 SAF 文件直接落本地缓存，换取可 seek 的普通 fd。 */
    public static long safCacheLimitBytes() {
        double mb = 64;
        try {
            File f = readFile();
            if (f.isFile()) {
                mb = new JSONObject(readAll(f)).optDouble("safCacheMb", 64);
            }
        } catch (Throwable ignore) {
        }
        if (mb < 0.01) {
            mb = 0.01;
        }
        return (long) (mb * 1024 * 1024);
    }

    public static void setSafCacheMb(long mb) {
        try {
            File f = readFile();
            JSONObject root = f.isFile() ? new JSONObject(readAll(f)) : new JSONObject();
            root.put("safCacheMb", mb);
            writeRoot(root);
        } catch (Throwable t) {
            L.e("save safCacheMb failed", t);
        }
    }

    /** 顺序读缓存（边读边落盘）的总上限，默认 5 GB。 */
    public static long blockCacheLimitBytes() {
        long mb = 5120;
        try {
            File f = readFile();
            if (f.isFile()) {
                mb = new JSONObject(readAll(f)).optLong("blockCacheMb", 5120);
            }
        } catch (Throwable ignore) {
        }
        if (mb < 256) {
            mb = 256;
        }
        return mb * 1024 * 1024;
    }

    public static void setBlockCacheMb(long mb) {
        try {
            File f = readFile();
            JSONObject root = f.isFile() ? new JSONObject(readAll(f)) : new JSONObject();
            root.put("blockCacheMb", mb);
            writeRoot(root);
        } catch (Throwable t) {
            L.e("save blockCacheMb failed", t);
        }
    }

    /** 大文件是否走“代理 fd”（随机读、不落盘）；关掉就退回按需流式管道。 */
    public static boolean safProxy() {
        try {
            File f = readFile();
            if (!f.isFile()) {
                return true;
            }
            return new JSONObject(readAll(f)).optBoolean("safProxy", true);
        } catch (Throwable t) {
            return true;
        }
    }

    public static void setSafProxy(boolean value) {
        try {
            File f = readFile();
            JSONObject root = f.isFile() ? new JSONObject(readAll(f)) : new JSONObject();
            root.put("safProxy", value);
            writeRoot(root);
        } catch (Throwable t) {
            L.e("save safProxy failed", t);
        }
    }

    private static String readAll(File f) throws Exception {
        StringBuilder sb = new StringBuilder();
        InputStreamReader r = new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8);
        char[] buf = new char[4096];
        int n;
        while ((n = r.read(buf)) > 0) {
            sb.append(buf, 0, n);
        }
        r.close();
        return sb.toString();
    }

    private static void writeRoot(JSONObject root) throws Exception {
        String text = root.toString(2);
        for (File d : new File[]{mediaDir(), legacyDir()}) {
            try {
                if (!d.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    d.mkdirs();
                }
                File f = new File(d, "config.json");
                FileOutputStream out = new FileOutputStream(f);
                OutputStreamWriter w = new OutputStreamWriter(out, StandardCharsets.UTF_8);
                try {
                    w.write(text);
                } finally {
                    w.close();
                }
            } catch (Throwable t) {
                L.e("write config failed for " + d, t);
            }
        }
        synchronized (LOCK) {
            cache = null;
            cacheStamp = -1;
        }
    }

    public static List<Account> accounts() {
        healLegacyCopy();
        File f = readFile();
        synchronized (LOCK) {
            long ts = f.exists() ? f.lastModified() : -1;
            if (cache != null && ts == cacheStamp) {
                return cache;
            }
            List<Account> list = new ArrayList<>();
            if (f.exists()) {
                try {
                    StringBuilder sb = new StringBuilder();
                    InputStreamReader r = new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8);
                    char[] buf = new char[4096];
                    int n;
                    while ((n = r.read(buf)) > 0) {
                        sb.append(buf, 0, n);
                    }
                    r.close();
                    JSONObject root = new JSONObject(sb.toString());
                    JSONArray arr = root.optJSONArray("accounts");
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject o = arr.optJSONObject(i);
                            if (o != null) {
                                list.add(Account.fromJson(o));
                            }
                        }
                    }
                } catch (Throwable t) {
                    L.e("read config failed", t);
                }
            }
            cache = Collections.unmodifiableList(list);
            cacheStamp = ts;
            return cache;
        }
    }

    public static void save(List<Account> list) throws Exception {
        JSONObject root = new JSONObject();
        try {
            File f = readFile();
            if (f.isFile()) {
                root = new JSONObject(readAll(f));
            }
        } catch (Throwable ignored) {
        }
        JSONArray arr = new JSONArray();
        for (Account a : list) {
            arr.put(a.toJson());
        }
        root.put("accounts", arr);
        String text = root.toString(2);
        // mediaDir is writable without any storage permission (Android/media own dir);
        // legacyDir is best-effort only, for installs that still keep a copy at /sdcard/.eta-fmnet
        for (File d : new File[]{mediaDir(), legacyDir()}) {
            try {
                if (!d.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    d.mkdirs();
                }
                File f = new File(d, "config.json");
                FileOutputStream out = new FileOutputStream(f);
                OutputStreamWriter w = new OutputStreamWriter(out, StandardCharsets.UTF_8);
                try {
                    w.write(text);
                } finally {
                    w.close();
                }
            } catch (Throwable t) {
                L.e("write config failed for " + d, t);
            }
        }
        synchronized (LOCK) {
            cache = null;
            cacheStamp = -1;
        }
    }

    public static Account byId(String id) {
        for (Account a : accounts()) {
            if (a.id.equals(id)) {
                return a;
            }
        }
        return null;
    }
}
