package io.github.eta.fmnet;

/** A single remote directory entry. */
public final class RemoteFile {
    public final String name;
    /** path relative to the account root, never starting with '/' */
    public final String path;
    public final boolean dir;
    public final long size;
    public final long mtime;

    public RemoteFile(String name, String path, boolean dir, long size, long mtime) {
        this.name = name;
        this.path = path;
        this.dir = dir;
        this.size = size;
        this.mtime = mtime;
    }
}
