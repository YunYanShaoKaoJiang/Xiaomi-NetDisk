package io.github.eta.fmnet;

import java.io.File;

/**
 * 清理模块自己产生的缓存，以及文件管理进程里可能残留的上传临时文件。
 * 只删这两类东西，不动文件管理自己的缩略图等缓存。
 */
public final class Cleanup {
    private Cleanup() {
    }

    public static String run() {
        long bytes = 0;
        int files = 0;
        int failed = 0;

        long[] a = clearContents(new File(Config.dir(), "cache"));
        bytes += a[0];
        files += (int) a[1];
        failed += (int) a[2];

        long[] b = clearContents(new File(Config.dir(), "saf"));
        bytes += b[0];
        files += (int) b[1];
        failed += (int) b[2];

        // 边读边缓存（blockcache/）
        long[] c = BlockCache.clear();
        bytes += c[0];
        files += (int) c[1];
        failed += (int) c[2];

        // 文件管理的私有缓存不归我们直接管（跨进程、无权限），留个标记，
        // 由注入进程下次启动时清理残留的上传临时文件。
        boolean pending = false;
        try {
            pending = new File(Config.dir(), REQUEST).createNewFile();
        } catch (Throwable t) {
            L.e("write cleanup request failed", t);
        }

        String msg = "已清理 " + human(bytes) + "（" + files + " 个文件）"
                + (failed > 0 ? "，" + failed + " 个文件正被占用，稍后再试" : "")
                + (pending ? "；文件管理的残留将在下次打开时清掉" : "");
        L.i("cleanup: " + msg);
        return msg;
    }

    private static final String REQUEST = "cleanup.request";

    /** 缓存当前占用，给设置页的「清理缓存」做 summary。 */
    public static String describe() {
        long bytes = size(new File(Config.dir(), "cache"))
                + size(new File(Config.dir(), "saf"))
                + BlockCache.used();
        return bytes <= 0 ? "当前没有缓存占用" : "当前缓存 " + human(bytes) + "，点按清理";
    }

    public static String human(long bytes) {
        return humanSize(bytes);
    }

    private static long size(File f) {
        if (f == null || !f.exists()) {
            return 0;
        }
        if (f.isFile()) {
            return f.length();
        }
        File[] kids = f.listFiles();
        if (kids == null) {
            return 0;
        }
        long total = 0;
        for (File k : kids) {
            total += size(k);
        }
        return total;
    }

    /** 由注入进程调用：如果模块 App 请求过清理，就把宿主进程里的残留临时文件删掉。 */
    public static void runPendingIfRequested() {
        try {
            File req = new File(Config.dir(), REQUEST);
            if (!req.isFile()) {
                return;
            }
            long[] c = clearUploadTemp();
            if (c[0] > 0 || c[1] > 0) {
                L.i("cleanup host temp: " + human(c[0]) + " (" + c[1] + " files)");
            }
            //noinspection ResultOfMethodCallIgnored
            req.delete();
        } catch (Throwable t) {
            L.e("run pending cleanup failed", t);
        }
    }

    /** 删除目录下的内容但保留目录本身，返回 {字节数, 文件数}。 */
    private static long[] clearContents(File dir) {
        long[] out = new long[3];
        if (dir == null || !dir.isDirectory()) {
            return out;
        }
        File[] kids = dir.listFiles();
        if (kids == null) {
            return out;
        }
        for (File k : kids) {
            wipe(k, out);
        }
        return out;
    }

    private static void wipe(File f, long[] acc) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) {
                    wipe(k, acc);
                }
            }
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            return;
        }
        long len = f.length();
        if (f.delete()) {
            acc[0] += len;
            acc[1]++;
        } else {
            acc[2]++;
        }
    }

    /**
     * 文件管理私有缓存里，模块上传时用 Bridge.tempFile("put") 建的临时文件。
     * 正常情况下 PUT 成功后会自动删，异常中断时可能留下。
     */
    private static long[] clearUploadTemp() {
        long[] out = new long[3];
        File dir = Bridge.appCacheDir();
        if (dir == null || !dir.isDirectory()) {
            return out;
        }
        File[] kids = dir.listFiles();
        if (kids == null) {
            return out;
        }
        for (File k : kids) {
            String n = k.getName();
            if (k.isFile() && n.startsWith("put") && n.endsWith(".tmp")) {
                long len = k.length();
                if (k.delete()) {
                    out[0] += len;
                    out[1]++;
                }
            }
        }
        return out;
    }

    private static String humanSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024) {
            return String.format(java.util.Locale.ROOT, "%.1f KB", kb);
        }
        double mb = kb / 1024.0;
        if (mb < 1024) {
            return String.format(java.util.Locale.ROOT, "%.1f MB", mb);
        }
        return String.format(java.util.Locale.ROOT, "%.2f GB", mb / 1024.0);
    }
}
