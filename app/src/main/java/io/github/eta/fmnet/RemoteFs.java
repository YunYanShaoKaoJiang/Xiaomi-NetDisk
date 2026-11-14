package io.github.eta.fmnet;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

/** Transport abstraction: WebDAV and SMB2/3 implement the same small file-system surface. */
public interface RemoteFs {
    List<RemoteFile> list(String dir) throws Exception;

    /**
     * Lists {@code dir}; when {@code refresh} is true the backend may ask the server to drop its
     * own listing cache first (OpenList). Only real user navigation should pass true — internal
     * child-count / recursion passes must stay false so they don't hammer the server.
     */
    default List<RemoteFile> list(boolean refresh, String dir) throws Exception {
        return list(dir);
    }

    /**
     * Opens a stream positioned at {@code offset}. Implementations that can ask the server for a
     * byte range should override this — the SAF proxy fd reads sequentially, and re-requesting a
     * few dozen KB every time makes a 200 MB file take hours.
     */
    default InputStream openAt(String path, long offset) throws Exception {
        InputStream in = open(path);
        long skip = offset;
        while (skip > 0) {
            long k = in.skip(skip);
            if (k <= 0) {
                break;
            }
            skip -= k;
        }
        return in;
    }

    InputStream open(String path) throws Exception;

    /** Opens a write stream; the stream must be closed to finish the upload. */
    OutputStream create(String path, boolean overwrite) throws Exception;

    void mkdir(String path) throws Exception;

    void delete(String path, boolean directory) throws Exception;

    /** Renames within the same account; {@code to} is the full target path. */
    void rename(String from, String to) throws Exception;

    /** Server-side copy when the protocol supports it; callers may fall back to download+upload. */
    default void copy(String from, String to) throws Exception {
        throw new UnsupportedOperationException("copy not supported");
    }

    /**
     * Tries a server-side copy (files and whole directory trees) and reports whether the server
     * did it. Returns false when the backend has no such operation; callers then stream instead.
     */
    default boolean copyServerSide(String from, String to) throws Exception {
        return false;
    }

    /**
     * Returns {availableBytes, totalBytes} for the account root, or null when the protocol or
     * server cannot report quota (SMB 2.x has no portable volume-size query in smbj 0.13).
     */
    default long[] statfs() {
        return null;
    }

    /**
     * 读取文件任意区间（供 SAF 代理 fd 随机读用）。默认不支持；WebDAV/SMB 都实现了。
     */
    default byte[] readRange(String path, long offset, int length) throws Exception {
        throw new UnsupportedOperationException("range read not supported");
    }

    void close();
}
