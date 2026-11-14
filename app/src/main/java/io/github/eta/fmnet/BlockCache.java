package io.github.eta.fmnet;

import java.io.Closeable;
import java.io.File;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 「边读边缓存」：把 SAF 代理 fd 顺序读过的字节落盘，同一个文件第二次打开直接命中本地。
 *
 * <p>一个远程文件对应一个 {@code .bin}（内容是从 0 开始的前缀），文件名由
 * vpath + 远端大小决定。总量受 {@link Config#blockCacheLimitBytes()} 约束（默认 5 GB），
 * 超限按最近使用时间淘汰；单个文件本身就超过上限时，只缓存到上限为止。
 *
 * <p>写路径用 {@link Appender} 保持一个打开的句柄，避免每 128 KB 重新开文件、重新扫目录。
 */
public final class BlockCache {

    private static final Object LOCK = new Object();

    /** 已用字节数缓存：首次使用时扫一次目录，之后靠 append / evict / clear 维护。 */
    private static long total = -1;
    private static long limitCache = -1;
    private static long limitAt;

    private BlockCache() {
    }

    public static File dir() {
        File d = new File(Config.dir(), "blockcache");
        if (!d.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        }
        return d;
    }

    /** 一个远程文件对应的缓存文件（远端大小变了就是另一个文件）。 */
    public static File fileFor(String vpath, long size) {
        String name = Integer.toHexString(vpath.hashCode())
                + "-" + Long.toHexString((vpath + ":" + size).hashCode())
                + "-" + size + ".bin";
        return new File(dir(), name);
    }

    public static long cachedBytes(File f) {
        return f != null && f.isFile() ? f.length() : 0;
    }

    /** 当前缓存总占用（字节）。设置页用，直接扫一遍，避免外部删除后数字失真。 */
    public static long used() {
        synchronized (LOCK) {
            total = scan();
            return total;
        }
    }

    public static int count() {
        File[] fs = dir().listFiles();
        return fs == null ? 0 : fs.length;
    }

    public static void touch(File f) {
        if (f != null && f.isFile()) {
            //noinspection ResultOfMethodCallIgnored
            f.setLastModified(System.currentTimeMillis());
        }
    }

    /** 上限读得比较频繁，缓存 5 秒，避免每次追加都去解析 config.json。 */
    static long limit() {
        long now = System.currentTimeMillis();
        if (limitCache < 0 || now - limitAt > 5000) {
            limitCache = Config.blockCacheLimitBytes();
            limitAt = now;
        }
        return limitCache;
    }

    /** 从缓存文件里读一段；返回实际读到的字节数。 */
    public static int read(File f, long offset, byte[] buf, int off, int len) {
        if (f == null || len <= 0) {
            return 0;
        }
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(offset);
            return raf.read(buf, off, len);
        } catch (Throwable t) {
            L.e("block cache read failed", t);
            return 0;
        }
    }

    /** 清空整块缓存，返回 {字节数, 文件数, 失败数}。 */
    public static long[] clear() {
        long[] out = new long[3];
        synchronized (LOCK) {
            File[] fs = dir().listFiles();
            if (fs == null) {
                total = 0;
                return out;
            }
            for (File f : fs) {
                if (!f.isFile()) {
                    continue;
                }
                long len = f.length();
                if (f.delete()) {
                    out[0] += len;
                    out[1]++;
                } else {
                    out[2]++;
                }
            }
            total = scan();
        }
        return out;
    }

    private static long scan() {
        long sum = 0;
        File[] fs = dir().listFiles();
        if (fs != null) {
            for (File f : fs) {
                if (f.isFile()) {
                    sum += f.length();
                }
            }
        }
        return sum;
    }

    /**
     * 顺序追加句柄：保持一个 RandomAccessFile 打开，只在超限时做一次 LRU 淘汰。
     * 调用方负责 close()。
     */
    public static final class Appender implements Closeable {
        private final File file;
        private RandomAccessFile raf;
        private boolean usable;
        private long pending;

        public Appender(File file) {
            this.file = file;
            try {
                File parent = file.getParentFile();
                if (parent != null && !parent.isDirectory()) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                raf = new RandomAccessFile(file, "rw");
                raf.seek(raf.length());
                usable = true;
            } catch (Throwable t) {
                L.e("block cache open failed", t);
                usable = false;
            }
        }

        public boolean isUsable() {
            return usable;
        }

        /** @return false 表示这块没写进缓存，调用方应停止缓存（超限或出错） */
        public boolean append(byte[] buf, int off, int len) {
            if (!usable || len <= 0) {
                return false;
            }
            synchronized (LOCK) {
                if (total < 0) {
                    total = scan();
                }
                long limit = limit();
                if (total + len > limit) {
                    long need = total + len - limit;
                    if (!evictLocked(file, need) || total + len > limit) {
                        usable = false;
                        return false;
                    }
                }
                try {
                    raf.write(buf, off, len);
                    pending += len;
                    total += len;
                    return true;
                } catch (Throwable t) {
                    L.e("block cache append failed", t);
                    usable = false;
                    return false;
                }
            }
        }

        @Override
        public void close() {
            synchronized (LOCK) {
                try {
                    if (raf != null) {
                        raf.close();
                    }
                } catch (Throwable ignored) {
                }
                raf = null;
                if (pending > 0) {
                    //noinspection ResultOfMethodCallIgnored
                    file.setLastModified(System.currentTimeMillis());
                    pending = 0;
                }
            }
        }
    }

    /** 按最近修改时间从旧到新淘汰，腾出 {@code need} 字节。 */
    private static boolean evictLocked(File keep, long need) {
        List<File> all = new ArrayList<>();
        File[] fs = dir().listFiles();
        if (fs != null) {
            for (File f : fs) {
                if (f.isFile() && !f.equals(keep)) {
                    all.add(f);
                }
            }
        }
        Collections.sort(all, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(a.lastModified(), b.lastModified());
            }
        });
        long freed = 0;
        for (File f : all) {
            long len = f.length();
            if (!f.delete()) {
                continue;
            }
            freed += len;
            total = Math.max(0, (total < 0 ? scan() : total) - len);
            L.i("block cache evict " + f.getName() + " (" + (len >> 20) + " MB)");
            if (freed >= need) {
                return true;
            }
        }
        return freed >= need;
    }
}
