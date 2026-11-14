package io.github.eta.fmnet;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.msdtyp.FileTime;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2Dialect;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.Directory;
import com.hierynomus.smbj.share.DiskShare;

import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** SMB2/3 backend built on smbj (supports current Synology/TrueNAS/Windows shares). */
public final class SmbFs implements RemoteFs {
    private final Account account;

    private SMBClient client;
    private Connection connection;
    private Session session;
    private DiskShare share;

    public SmbFs(Account a) {
        this.account = a;
    }

    private static String toSmbPath(String rel) {
        String p = rel == null ? "" : rel;
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        while (p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p.replace('/', '\\');
    }

    private SmbConfig buildConfig() {
        SmbConfig.Builder b = SmbConfig.builder()
                .withTimeout(20, TimeUnit.SECONDS)
                .withSoTimeout(60, TimeUnit.SECONDS)
                .withEncryptData(account.encrypt);
        String v = account.smbVersion == null ? "auto" : account.smbVersion;
        if ("3".equals(v)) {
            b.withDialects(SMB2Dialect.SMB_3_0, SMB2Dialect.SMB_3_0_2, SMB2Dialect.SMB_3_1_1);
        } else if ("2".equals(v)) {
            b.withDialects(SMB2Dialect.SMB_2_0_2, SMB2Dialect.SMB_2_1);
        } else {
            b.withDialects(SMB2Dialect.SMB_2_0_2, SMB2Dialect.SMB_2_1, SMB2Dialect.SMB_3_0,
                    SMB2Dialect.SMB_3_0_2, SMB2Dialect.SMB_3_1_1);
        }
        return b.build();
    }

    private synchronized DiskShare share() throws IOException {
        try {
            if (share != null && share.isConnected()) {
                return share;
            }
        } catch (Throwable ignored) {
        }
        closeQuietly();
        try {
            client = new SMBClient(buildConfig());
            connection = client.connect(account.host, account.port > 0 ? account.port : 445);
            AuthenticationContext ac = new AuthenticationContext(
                    account.user == null ? "" : account.user,
                    account.pass == null ? new char[0] : account.pass.toCharArray(),
                    account.domain == null ? "" : account.domain);
            session = connection.authenticate(ac);
            if (account.share == null || account.share.isEmpty()) {
                throw new IOException("未填写共享名（share）");
            }
            share = (DiskShare) session.connectShare(account.share);
            L.i("smb connected " + account.host + ":" + account.port + "/" + account.share
                    + " encrypt=" + account.encrypt);
            return share;
        } catch (Throwable t) {
            closeQuietly();
            if (t instanceof IOException) {
                throw (IOException) t;
            }
            throw new IOException("SMB 连接失败: " + t.getMessage(), t);
        }
    }

    @Override
    public List<RemoteFile> list(String dir) throws Exception {
        DiskShare s = share();
        List<RemoteFile> out = new ArrayList<>();
        for (FileIdBothDirectoryInformation info : s.list(toSmbPath(dir))) {
            String name = info.getFileName();
            if (name == null || ".".equals(name) || "..".equals(name)) {
                continue;
            }
            boolean isDir = (info.getFileAttributes()
                    & FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue()) != 0;
            String child = dir == null || dir.isEmpty() ? name : dir + "/" + name;
            out.add(new RemoteFile(name, child, isDir, isDir ? 0 : info.getEndOfFile(),
                    toMillis(info.getLastWriteTime())));
        }
        return out;
    }

    private static long toMillis(FileTime ft) {
        if (ft == null) {
            return 0;
        }
        try {
            return ft.toEpochMillis();
        } catch (Throwable ignored) {
        }
        return 0;
    }

    @Override
    public byte[] readRange(String path, long offset, int length) throws Exception {
        if (length <= 0) {
            return new byte[0];
        }
        InputStream in = open(path);
        try {
            long skip = offset;
            while (skip > 0) {
                long k = in.skip(skip);
                if (k <= 0) {
                    break;
                }
                skip -= k;
            }
            byte[] buf = new byte[length];
            int n = 0;
            while (n < length) {
                int k = in.read(buf, n, length - n);
                if (k <= 0) {
                    break;
                }
                n += k;
            }
            if (n == length) {
                return buf;
            }
            byte[] out = new byte[n];
            System.arraycopy(buf, 0, out, 0, n);
            return out;
        } finally {
            in.close();
        }
    }

    @Override
    public InputStream open(String path) throws Exception {
        final com.hierynomus.smbj.share.File file = share().openFile(
                toSmbPath(path),
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null);
        InputStream in = file.getInputStream();
        return new FilterInputStream(in) {
            @Override
            public void close() throws IOException {
                try {
                    super.close();
                } finally {
                    try {
                        file.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        };
    }

    @Override
    public OutputStream create(String path, boolean overwrite) throws Exception {
        final com.hierynomus.smbj.share.File file = share().openFile(
                toSmbPath(path),
                EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                overwrite ? SMB2CreateDisposition.FILE_OVERWRITE_IF : SMB2CreateDisposition.FILE_CREATE,
                null);
        OutputStream out = file.getOutputStream(overwrite);
        return new FilterOutputStream(out) {
            @Override
            public void close() throws IOException {
                try {
                    super.close();
                } finally {
                    try {
                        file.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        };
    }

    @Override
    public void mkdir(String path) throws Exception {
        share().mkdir(toSmbPath(path));
    }

    @Override
    public void delete(String path, boolean directory) throws Exception {
        DiskShare s = share();
        String p = toSmbPath(path);
        if (directory) {
            s.rmdir(p, true);
            return;
        }
        com.hierynomus.smbj.share.File f = s.openFile(p,
                EnumSet.of(AccessMask.DELETE),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null);
        try {
            f.deleteOnClose();
        } finally {
            try {
                f.close();
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void rename(String from, String to) throws Exception {
        DiskShare s = share();
        String src = toSmbPath(from);
        String dst = toSmbPath(to);
        if (s.folderExists(src)) {
            Directory dir = s.openDirectory(src,
                    EnumSet.of(AccessMask.DELETE),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null);
            try {
                dir.rename(dst, true);
            } finally {
                try {
                    dir.close();
                } catch (Throwable ignored) {
                }
            }
            return;
        }
        com.hierynomus.smbj.share.File f = s.openFile(
                src,
                EnumSet.of(AccessMask.DELETE),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null);
        try {
            f.rename(dst, true);
        } finally {
            try {
                f.close();
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void copy(String from, String to) throws Exception {
        // server-side copy is not exposed by smbj for arbitrary paths; stream it
        InputStream in = open(from);
        try {
            OutputStream out = create(to, true);
            try {
                byte[] buf = new byte[64 * 1024];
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
    }

    @Override
    public void close() {
        closeQuietly();
    }

    private void closeQuietly() {
        try {
            if (share != null) {
                share.close();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (session != null) {
                session.close();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (connection != null) {
                connection.close();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (client != null) {
                client.close();
            }
        } catch (Throwable ignored) {
        }
        share = null;
        session = null;
        connection = null;
        client = null;
    }
}
