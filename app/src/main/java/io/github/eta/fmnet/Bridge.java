package io.github.eta.fmnet;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Glue between the virtual "//eta/..." namespace and the app's own models. */
public final class Bridge {
    public static final String PREFIX = "//eta/";
    public static final String UUID_PREFIX = "etafs:";

    private static final Map<String, RemoteFs> FS = new HashMap<>();
    private static final Map<String, Integer> COUNT_CACHE = new HashMap<>();
    private static final Map<String, Long> COUNT_TIME = new HashMap<>();
    private static final Map<String, Boolean> DIR_CACHE = new HashMap<>();
    private static final Map<String, long[]> QUOTA = new HashMap<>();
    private static final Map<String, Long> QUOTA_TIME = new HashMap<>();
    private static final long QUOTA_TTL_MS = 5 * 60_000L;
    private static final long COUNT_TTL_MS = 20_000L;
    private static final ExecutorService POOL = Executors.newFixedThreadPool(4);

    static ClassLoader appLoader;
    private static Context context;

    private Bridge() {
    }

    public static void setAppContext(Context c) {
        context = c == null ? null : c.getApplicationContext();
    }

    /** 宿主（文件管理）进程的私有缓存目录，用于清理残留的上传临时文件。 */
    public static java.io.File appCacheDir() {
        return context == null ? null : context.getCacheDir();
    }

    public static File tempFile(String prefix) throws IOException {
        File dir = context == null ? null : context.getCacheDir();
        if (dir == null) {
            dir = new File(System.getProperty("java.io.tmpdir", "/data/local/tmp"));
        }
        return File.createTempFile(prefix, ".tmp", dir);
    }

    public static String mountPath(Account a) {
        return PREFIX + a.id;
    }

    public static String mountUuid(Account a) {
        return UUID_PREFIX + a.id;
    }

    /**
     * 应用内部用 java.io.File 处理路径时会把它规范化，双斜杠前缀 {@code //eta/x}
     * 到了 File.getParent() 之类的地方就变成单斜杠 {@code /eta/x}，
     * 所以两种形式都要认。
     */
    public static String canonical(String path) {
        if (path != null && path.startsWith("/eta/") && !path.startsWith(PREFIX)) {
            return "/" + path;
        }
        return path;
    }

    public static boolean isVirtual(String path) {
        if (path == null) {
            return false;
        }
        return path.startsWith(PREFIX) || path.startsWith("/eta/");
    }

    public static Account accountFor(String vpath) {
        vpath = canonical(vpath);
        if (!isVirtual(vpath)) {
            return null;
        }
        String rest = vpath.substring(PREFIX.length());
        int slash = rest.indexOf('/');
        String id = slash < 0 ? rest : rest.substring(0, slash);
        return Config.byId(id);
    }

    public static String remotePath(String vpath, Account a) {
        vpath = canonical(vpath);
        String root = mountPath(a);
        if (vpath == null || vpath.length() <= root.length()) {
            return "";
        }
        String rest = vpath.substring(root.length());
        while (rest.startsWith("/")) {
            rest = rest.substring(1);
        }
        while (rest.endsWith("/")) {
            rest = rest.substring(0, rest.length() - 1);
        }
        return rest;
    }

    public static synchronized RemoteFs fs(Account a) {
        RemoteFs f = FS.get(a.id);
        if (f == null) {
            f = a.isWebDav() ? new WebDavFs(a) : new SmbFs(a);
            FS.put(a.id, f);
        }
        return f;
    }

    public static synchronized void reset() {
        for (RemoteFs f : FS.values()) {
            try {
                f.close();
            } catch (Throwable ignored) {
            }
        }
        FS.clear();
        COUNT_CACHE.clear();
        COUNT_TIME.clear();
        DIR_CACHE.clear();
        synchronized (QUOTA) {
            QUOTA.clear();
            QUOTA_TIME.clear();
        }
    }

    private static RemoteFs writableFs(String vpath) throws IOException {
        Account a = accountFor(vpath);
        if (a == null) {
            throw new IOException("未知的挂载点");
        }
        if (a.readOnly) {
            throw new IOException("「" + a.name + "」是只读挂载");
        }
        return fs(a);
    }

    // ------------------------------------------------------------- listing

    /** Builds the app's own FileInfo objects so sorting/icon/multi-choice all keep working. */
    public static ArrayList<Object> list(String vpath) throws Exception {
        Account a = accountFor(vpath);
        if (a == null) {
            return null;
        }
        long t0 = System.currentTimeMillis();
        // 真正的用户导航（进目录 / 下拉刷新）才要求服务器丢弃目录缓存
        List<RemoteFile> items = fs(a).list(true, remotePath(vpath, a));
        Class<?> cls = Class.forName("com.android.fileexplorer.model.FileInfo", true, appLoader);
        ArrayList<Object> out = new ArrayList<>(items.size());
        for (RemoteFile rf : items) {
            Object fi = cls.getDeclaredConstructor().newInstance();
            String vp = mountPath(a) + "/" + rf.path;
            Reflect.set(fi, "fileName", rf.name);
            Reflect.set(fi, "justFileName", rf.name);
            Reflect.set(fi, "filePath", vp);
            Reflect.set(fi, "isDirectory", rf.dir);
            Reflect.set(fi, "fileSize", rf.dir ? 0L : rf.size);
            Reflect.set(fi, "modifiedDate", rf.mtime);
            Reflect.set(fi, "fileType", 3);            // FILE_IN_SMB
            Reflect.set(fi, "canRead", true);
            Reflect.set(fi, "canWrite", !a.readOnly);
            Reflect.set(fi, "isHidden", rf.name.startsWith("."));
            Reflect.set(fi, "fileId", Long.valueOf(vp.hashCode() & 0x7fffffffL));
            Reflect.set(fi, "suffix", ext(rf.name));
            Reflect.set(fi, "count", -1);
            synchronized (DIR_CACHE) {
                DIR_CACHE.put(vp, rf.dir);
            }
            out.add(fi);
        }
        L.i("list " + vpath + " -> " + out.size() + " items in " + (System.currentTimeMillis() - t0) + "ms");
        return out;
    }

    private static String ext(String name) {
        int i = name.lastIndexOf('.');
        return i > 0 && i < name.length() - 1 ? name.substring(i + 1).toLowerCase(Locale.ROOT) : "";
    }

    public static String mimeOf(String name) {
        String e = ext(name);
        String m = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(e);
        return m == null ? "application/octet-stream" : m;
    }

    public static boolean isMedia(String mime) {
        return mime.startsWith("audio/") || mime.startsWith("video/");
    }

    // ------------------------------------------------------------- child counts

    /**
     * The file manager renders "N 项" only from its own static ItemVOHelper.mFilePathMap,
     * so directory child counts must be pushed there before the list is bound.
     */
    public static void fillChildCounts(List<?> fileInfos) {
        try {
            List<String> todo = new ArrayList<>();
            for (Object info : fileInfos) {
                if (!Reflect.getBool(info, "isDirectory", false)) {
                    continue;
                }
                String path = Reflect.getString(info, "filePath");
                if (path == null || path.isEmpty()) {
                    continue;
                }
                Integer cached = cachedCount(path);
                if (cached != null) {
                    continue;
                }
                if (!todo.contains(path)) {
                    todo.add(path);
                }
            }
            if (todo.isEmpty()) {
                pushCounts();
                return;
            }
            long deadline = System.currentTimeMillis() + 900;
            List<Future<?>> futures = new ArrayList<>();
            for (final String path : todo) {
                futures.add(POOL.submit(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Account a = accountFor(path);
                            if (a == null) {
                                return;
                            }
                            List<RemoteFile> children = fs(a).list(remotePath(path, a));
                            synchronized (COUNT_CACHE) {
                                COUNT_CACHE.put(path, children.size());
                                COUNT_TIME.put(path, System.currentTimeMillis());
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }));
            }
            for (Future<?> f : futures) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    break;
                }
                try {
                    f.get(left, TimeUnit.MILLISECONDS);
                } catch (Throwable ignored) {
                }
            }
            pushCounts();
        } catch (Throwable t) {
            L.e("fill child counts failed", t);
        }
    }

    private static Integer cachedCount(String path) {
        synchronized (COUNT_CACHE) {
            Long ts = COUNT_TIME.get(path);
            if (ts == null || System.currentTimeMillis() - ts > COUNT_TTL_MS) {
                return null;
            }
            return COUNT_CACHE.get(path);
        }
    }

    /** Mirrors our counts into the app's static map used by ItemVOHelper.buildVOList. */
    private static void pushCounts() {
        try {
            Class<?> helper = Class.forName(
                    "com.android.fileexplorer.view.fileitem.ItemVOHelper", true, appLoader);
            java.lang.reflect.Field f = helper.getDeclaredField("mFilePathMap");
            f.setAccessible(true);
            Object raw = f.get(null);
            if (!(raw instanceof Map)) {
                return;
            }
            @SuppressWarnings("unchecked")
            Map<String, Integer> target = (Map<String, Integer>) raw;
            synchronized (COUNT_CACHE) {
                target.putAll(COUNT_CACHE);
            }
        } catch (Throwable t) {
            L.e("push counts failed", t);
        }
    }

    /**
     * Cached quota {available, total}. Returns instantly (possibly null) and refreshes in the
     * background so the volume picker never blocks on the network.
     */
    public static long[] cachedQuota(final Account a) {
        synchronized (QUOTA) {
            Long ts = QUOTA_TIME.get(a.id);
            if (ts != null && System.currentTimeMillis() - ts < QUOTA_TTL_MS) {
                return QUOTA.get(a.id);
            }
        }
        POOL.submit(new Runnable() {
            @Override
            public void run() {
                long[] v = null;
                try {
                    v = fs(a).statfs();
                } catch (Throwable ignored) {
                }
                synchronized (QUOTA) {
                    if (v != null && v[1] > 0) {
                        QUOTA.put(a.id, v);
                    } else {
                        QUOTA.remove(a.id);
                    }
                    QUOTA_TIME.put(a.id, System.currentTimeMillis());
                }
            }
        });
        synchronized (QUOTA) {
            return QUOTA.get(a.id);
        }
    }

    /** True when the path was seen as a directory in a recent listing. */
    public static boolean knownDir(String vpath) {
        synchronized (DIR_CACHE) {
            Boolean b = DIR_CACHE.get(vpath);
            return b != null && b;
        }
    }

    public static int knownCount(String vpath) {
        Integer c = cachedCount(vpath);
        return c == null ? -1 : c;
    }

    // ------------------------------------------------------------- operations

    public static void mkdir(String vpath) throws Exception {
        Account a = accountFor(vpath);
        if (a == null) throw new IOException("未知的挂载点");
        writableFs(vpath).mkdir(remotePath(vpath, a));
        invalidate(vpath);
    }

    public static void delete(String vpath, boolean directory) throws Exception {
        Account a = accountFor(vpath);
        if (a == null) throw new IOException("未知的挂载点");
        writableFs(vpath).delete(remotePath(vpath, a), directory);
        invalidate(vpath);
    }

    /** Renames an entry to {@code newName} inside the same parent directory. */
    public static void rename(String vpath, String newName) throws Exception {
        Account a = accountFor(vpath);
        if (a == null) throw new IOException("未知的挂载点");
        String rel = remotePath(vpath, a);
        int slash = rel.lastIndexOf('/');
        String parent = slash < 0 ? "" : rel.substring(0, slash);
        String target = parent.isEmpty() ? newName : parent + "/" + newName;
        writableFs(vpath).rename(rel, target);
        invalidate(vpath);
    }

    /** Progress sink so the app's dialog can show transfer progress and cancel. */
    public interface Progress {
        void add(long bytes);

        boolean cancelled();
    }

    /** Copies a file or directory tree into {@code targetDirVpath} (works across accounts). */
    public static void copy(String sourceVpath, String targetDirVpath) throws Exception {
        copy(sourceVpath, targetDirVpath, null);
    }

    public static void copy(String sourceVpath, String targetDirVpath, Progress p) throws Exception {
        Account src = accountFor(sourceVpath);
        Account dst = accountFor(targetDirVpath);
        if (src == null || dst == null) throw new IOException("未知的挂载点");
        if (dst.readOnly) throw new IOException("「" + dst.name + "」是只读挂载");
        String name = sourceVpath.substring(sourceVpath.lastIndexOf('/') + 1);
        String targetVpath = trimSlash(targetDirVpath) + "/" + name;
        String relSrc = remotePath(sourceVpath, src);
        String relDst = remotePath(trimSlash(targetDirVpath) + "/" + name, dst);
        boolean dir = isDirectory(src, relSrc);
        // 同一个挂载点内部复制时，让服务器一次搬完（含整目录），比逐文件流式快一个数量级；
        // 目标已存在时仍走下面的合并式递归，避免整体覆盖。
        if (src.id.equals(dst.id) && !existsIn(dst, parentOf(relDst), name)) {
            try {
                if (fs(src).copyServerSide(relSrc, relDst)) {
                    L.i("server-side copy " + relSrc + " -> " + relDst);
                    invalidate(targetDirVpath);
                    return;
                }
            } catch (Throwable t) {
                L.i("server-side copy failed (" + t.getMessage() + "), streaming instead");
            }
        }
        if (dir) {
            ensureDir(dst, relDst);
            for (RemoteFile child : fs(src).list(relSrc)) {
                copyEntry(src, relSrc + "/" + child.name, dst, relDst + "/" + child.name, child.dir, p);
            }
        } else {
            copyEntry(src, relSrc, dst, relDst, false, p);
        }
        invalidate(targetDirVpath);
    }

    private static void copyEntry(Account src, String relSrc, Account dst, String relDst, boolean dir,
                                  Progress p) throws Exception {
        if (dir) {
            ensureDir(dst, relDst);
            for (RemoteFile child : fs(src).list(relSrc)) {
                copyEntry(src, relSrc + "/" + child.name, dst, relDst + "/" + child.name, child.dir, p);
            }
            return;
        }
        InputStream in = fs(src).open(relSrc);
        try {
            OutputStream out = fs(dst).create(relDst, true);
            try {
                pipe(in, out, p);
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
    }

    private static void ensureDir(Account dst, String rel) throws Exception {
        try {
            fs(dst).mkdir(rel);
        } catch (Throwable t) {
            if (!fs(dst).list(rel).isEmpty()) {
                // already exists, ignore
            }
        }
    }

    private static String parentOf(String rel) {
        int i = rel.lastIndexOf('/');
        return i < 0 ? "" : rel.substring(0, i);
    }

    /** True when the parent directory already holds an entry with this name. */
    private static boolean existsIn(Account a, String parentRel, String name) {
        try {
            for (RemoteFile f : fs(a).list(parentRel)) {
                if (f.name.equals(name)) {
                    return true;
                }
            }
        } catch (Throwable ignore) {
            // 父目录读不到就当作不存在，交给服务器判断
        }
        return false;
    }

    private static boolean isDirectory(Account a, String rel) throws Exception {
        String name = rel.substring(rel.lastIndexOf('/') + 1);
        String parent = rel.contains("/") ? rel.substring(0, rel.lastIndexOf('/')) : "";
        for (RemoteFile f : fs(a).list(parent)) {
            if (f.name.equals(name)) {
                return f.dir;
            }
        }
        return false;
    }

    /** Uploads a local file or directory tree into a remote directory. */
    public static void upload(File local, String targetDirVpath) throws Exception {
        upload(local, targetDirVpath, null);
    }

    public static void upload(File local, String targetDirVpath, Progress p) throws Exception {
        Account dst = accountFor(targetDirVpath);
        if (dst == null) throw new IOException("未知的挂载点");
        if (dst.readOnly) throw new IOException("「" + dst.name + "」是只读挂载");
        String baseRel = remotePath(trimSlash(targetDirVpath) + "/" + local.getName(), dst);
        uploadEntry(dst, local, baseRel, p);
        invalidate(targetDirVpath);
    }

    private static void uploadEntry(Account dst, File local, String rel, Progress p) throws Exception {
        if (local.isDirectory()) {
            ensureDir(dst, rel);
            File[] children = local.listFiles();
            if (children != null) {
                for (File c : children) {
                    uploadEntry(dst, c, rel + "/" + c.getName(), p);
                }
            }
            return;
        }
        InputStream in = new java.io.FileInputStream(local);
        try {
            OutputStream out = fs(dst).create(rel, true);
            try {
                pipe(in, out, p);
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
    }

    /** 记录选择器里已经显示过的大小，供 SAF 查询时直接使用（避免主线程联网）。 */
    public static final Map<String, Long> SAF_SIZE = new java.util.HashMap<String, Long>();

    public static void rememberSize(String vpath, long size) {
        if (vpath == null) {
            return;
        }
        synchronized (SAF_SIZE) {
            SAF_SIZE.put(canonical(vpath), Long.valueOf(size));
        }
    }

    public static long knownSize(String vpath) {
        synchronized (SAF_SIZE) {
            Long n = SAF_SIZE.get(canonical(vpath));
            return n == null ? -1 : n.longValue();
        }
    }

    /** Size of one remote file, or -1 when unknown. */
    public static long statSize(String vpath) {
        for (int attempt = 0; attempt < 6; attempt++) {
            long n = statSizeOnce(vpath);
            if (n >= 0) {
                return n;
            }
            try {
                Thread.sleep(400);
            } catch (InterruptedException ignore) {
                break;
            }
        }
        return -1;
    }

    /** 在可能的主线程调用点使用：临时放开 StrictMode 的网络限制，只查一次。 */
    public static long statSizeSafe(String vpath) {
        android.os.StrictMode.ThreadPolicy old = android.os.StrictMode.getThreadPolicy();
        try {
            android.os.StrictMode.setThreadPolicy(
                    new android.os.StrictMode.ThreadPolicy.Builder(old).permitNetwork().build());
        } catch (Throwable ignore) {
        }
        try {
            return statSizeOnce(vpath);
        } finally {
            try {
                android.os.StrictMode.setThreadPolicy(old);
            } catch (Throwable ignore) {
            }
        }
    }

    private static long statSizeOnce(String vpath) {
        try {
            Account a = accountFor(vpath);
            if (a == null) {
                return -1;
            }
            String rel = remotePath(canonical(vpath), a);
            String name = rel.substring(rel.lastIndexOf('/') + 1);
            String parent = rel.contains("/") ? rel.substring(0, rel.lastIndexOf('/')) : "";
            for (RemoteFile f : fs(a).list(parent)) {
                if (f.name.equals(name)) {
                    return f.size;
                }
            }
            L.i("statSize: " + name + " not in " + parent + " (items="
                    + fs(a).list(parent).size() + ")");
        } catch (Throwable t) {
            L.e("statSize " + vpath + " failed [" + t.getClass().getName() + ": "
                    + t.getMessage() + "]", t);
        }
        return -1;
    }

    /** Local cache path that mirrors one remote file (used to hand a seekable fd to other apps). */
    public static java.io.File cacheTarget(String vpath) {
        java.io.File base = context == null ? null : context.getCacheDir();
        if (base == null) {
            base = Config.dir();
        }
        if (base == null) {
            base = new java.io.File("/data/local/tmp");
        }
        java.io.File dir = new java.io.File(base, "saf");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        String name = vpath.substring(vpath.lastIndexOf('/') + 1);
        String safe = Integer.toHexString(vpath.hashCode()) + "-"
                + name.replaceAll("[^A-Za-z0-9._-]", "_");
        return new java.io.File(dir, safe);
    }

    /** Raw listing used internally (no FileInfo wrapping, no cache side effects). */
    public static java.util.List<RemoteFile> listRaw(Account a, String rel) throws Exception {
        return fs(a).list(rel);
    }

    /** 读远程文件的一段字节（SAF 代理 fd 用）。 */
    public static byte[] readRange(String vpath, long offset, int length) throws Exception {
        Account a = accountFor(vpath);
        if (a == null) {
            throw new IOException("未知的挂载点");
        }
        return fs(a).readRange(remotePath(canonical(vpath), a), offset, length);
    }

    /**
     * 顺序读流：SAF 代理 fd 每次 onRead 都是几十 KB，如果每块都发一次 Range 请求，
     * 200 MB 的文件要发几千次请求（用户看到的就是「请稍后」一直转）。
     * 这里把连续读接到同一条连接上，只有真正的 seek 才重新开一条。
     */
    public static final class SeqStream implements java.io.Closeable {
        private final RemoteFs fs;
        private final String vpath;
        private final String path;
        private final long size;

        /** 边读边缓存：同一文件第二次打开时命中。 */
        private final java.io.File cacheFile;
        private long cacheLen;
        private boolean cacheEnabled;
        private boolean cacheFull;
        private BlockCache.Appender appender;
        private long fromCache;
        private long fromNet;

        private java.io.InputStream in;
        private long pos;
        private int calls;

        SeqStream(RemoteFs fs, String vpath, String path, long size) {
            this.fs = fs;
            this.vpath = vpath;
            this.path = path;
            this.size = size;
            this.cacheFile = size > 0 ? BlockCache.fileFor(vpath, size) : null;
            this.cacheLen = BlockCache.cachedBytes(cacheFile);
            this.cacheEnabled = cacheFile != null;
        }

        public synchronized int read(long offset, byte[] buf, int len) throws Exception {
            if (len <= 0) {
                return 0;
            }
            if (size > 0 && offset >= size) {
                return 0;
            }
            // FUSE 代理读要求「读满或到 EOF」：短读会被上层当成流结束，
            // 所以这里循环把请求的 len 填满，只有真的没有数据才返回已读字节。
            int got = 0;

            // 1) 先吃本地缓存（0..cacheLen 的前缀）
            if (cacheFile != null && offset < cacheLen) {
                int want = (int) Math.min(len, cacheLen - offset);
                int n = BlockCache.read(cacheFile, offset, buf, 0, want);
                if (n > 0) {
                    got = n;
                    fromCache += n;
                }
            }

            // 2) 剩下的回源，并且能顺延就边读边写缓存
            while (got < len) {
                long at = offset + got;
                if (size > 0 && at >= size) {
                    break;
                }
                if (in == null || at != pos) {
                    closeIn();
                    in = fs.openAt(path, at);
                    pos = at;
                }
                boolean cacheable = cacheEnabled && !cacheFull && cacheFile != null && at == cacheLen;
                int n = in.read(buf, got, len - got);
                if (n < 0) {
                    break;
                }
                if (n == 0) {
                    break;
                }
                pos += n;
                got += n;
                fromNet += n;
                if (cacheable) {
                    if (appender == null) {
                        appender = new BlockCache.Appender(cacheFile);
                    }
                    if (appender.append(buf, got - n, n)) {
                        cacheLen += n;
                    } else {
                        cacheFull = true;
                        appender.close();
                        appender = null;
                        L.i("block cache stopped for " + vpath + " (cap "
                                + (Config.blockCacheLimitBytes() >> 20) + " MB)");
                    }
                }
            }

            if (calls < 3) {
                L.i("seq read off=" + offset + " len=" + len + " -> " + got
                        + " (cache " + (cacheLen >> 20) + " MB)");
            }
            calls++;
            return got;
        }

        private void closeIn() {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
                in = null;
            }
        }

        @Override
        public synchronized void close() {
            closeIn();
            if (appender != null) {
                appender.close();
                appender = null;
            }
            if (cacheFile != null && cacheFile.isFile()) {
                BlockCache.touch(cacheFile);
            }
            if (fromCache > 0 || fromNet > 0) {
                L.i("seq done " + vpath + " cache=" + (fromCache >> 20) + " MB net="
                        + (fromNet >> 20) + " MB, stored " + (cacheLen >> 20) + " MB");
            }
        }
    }

    /** 打开一个顺序读流（SAF 代理 fd 用）。 */
    public static SeqStream openSeq(String vpath, long size) throws Exception {
        Account a = accountFor(vpath);
        if (a == null) {
            throw new IOException("未知的挂载点");
        }
        return new SeqStream(fs(a), vpath, remotePath(canonical(vpath), a), size);
    }

    /** Opens a read stream for one remote file (used by the SAF DocumentsProvider). */
    public static java.io.InputStream openStream(String vpath) throws Exception {
        Account a = accountFor(vpath);
        if (a == null) {
            throw new IOException("未知的挂载点");
        }
        return fs(a).open(remotePath(Bridge.canonical(vpath), a));
    }

    /** Downloads a remote file or directory tree into a local directory. */
    public static void download(String vpath, File targetDir) throws Exception {
        download(vpath, targetDir, null);
    }

    public static void download(String vpath, File targetDir, Progress p) throws Exception {
        Account a = accountFor(vpath);
        if (a == null) throw new IOException("未知的挂载点");
        String name = vpath.substring(vpath.lastIndexOf('/') + 1);
        downloadEntry(a, remotePath(vpath, a), new File(targetDir, name), p);
    }

    private static void downloadEntry(Account a, String rel, File local, Progress p) throws Exception {
        if (isDirectory(a, rel)) {
            if (!local.isDirectory() && !local.mkdirs()) {
                throw new IOException("无法创建目录 " + local);
            }
            for (RemoteFile f : fs(a).list(rel)) {
                downloadEntry(a, rel + "/" + f.name, new File(local, f.name), p);
            }
            return;
        }
        if (local.isFile() && local.length() > 0) {
            return;
        }
        InputStream in = fs(a).open(rel);
        try {
            FileOutputStream out = new FileOutputStream(local);
            try {
                pipe(in, out, p);
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
    }

    private static void pipe(InputStream in, OutputStream out) throws IOException {
        pipe(in, out, null);
    }

    private static void pipe(InputStream in, OutputStream out, Progress p) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (p != null && p.cancelled()) {
                throw new IOException("已取消");
            }
            out.write(buf, 0, n);
            if (p != null) {
                p.add(n);
            }
        }
    }

    public static String trimSlash(String s) {
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static void invalidate(String vpath) {
        synchronized (DIR_CACHE) {
            DIR_CACHE.remove(vpath);
        }
        synchronized (COUNT_CACHE) {
            COUNT_CACHE.remove(vpath);
            COUNT_TIME.remove(vpath);
            String parent = vpath.contains("/") ? vpath.substring(0, vpath.lastIndexOf('/')) : vpath;
            COUNT_CACHE.remove(parent);
            COUNT_TIME.remove(parent);
        }
    }

    /** Downloads a remote file into the module cache and returns it. */
    public static File downloadToCache(Account a, String rel, String name) throws Exception {
        File dir = new File(android.os.Environment.getExternalStorageDirectory(),
                "Android/media/" + Config.PKG + "/cache/" + a.id);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("无法创建缓存目录: " + dir);
        }
        String safe = name.replaceAll("[\\\\/:*?\"<>|]", "_");
        File out = new File(dir, (Math.abs(rel.hashCode()) % 100000) + "-" + safe);
        if (out.isFile() && out.length() > 0) {
            return out;
        }
        File tmp = new File(out.getAbsolutePath() + ".part");
        InputStream in = fs(a).open(rel);
        try {
            FileOutputStream fos = new FileOutputStream(tmp);
            try {
                pipe(in, fos);
            } finally {
                fos.close();
            }
        } finally {
            in.close();
        }
        if (!tmp.renameTo(out)) {
            throw new IOException("缓存文件重命名失败");
        }
        return out;
    }
}
