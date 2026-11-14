package io.github.eta.fmnet;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Bare-bones HTTP/1.1 client on top of sockets.
 * Needed because android's HttpURLConnection refuses WebDAV methods (PROPFIND/MKCOL/...).
 */
public final class Net {

    public static final class Response implements AutoCloseable {
        public final int code;
        public final String message;
        public final Map<String, String> headers;
        public final InputStream body;
        private final Socket socket;

        Response(int code, String message, Map<String, String> headers, InputStream body, Socket socket) {
            this.code = code;
            this.message = message;
            this.headers = headers;
            this.body = body;
            this.socket = socket;
        }

        public String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }

        public byte[] bytes() throws IOException {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = body.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }

        @Override
        public void close() {
            try {
                body.close();
            } catch (Throwable ignored) {
            }
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private interface Body {
        long length();

        void writeTo(OutputStream out) throws IOException;
    }

    private Net() {
    }

    public static Response request(String method, String url, Map<String, String> headers,
                                   byte[] body, boolean trustAll) throws IOException {
        return request(method, url, headers, body == null ? null : new Body() {
            @Override
            public long length() {
                return body.length;
            }

            @Override
            public void writeTo(OutputStream out) throws IOException {
                out.write(body);
            }
        }, trustAll);
    }

    public static Response requestFile(String method, String url, Map<String, String> headers,
                                       final File file, boolean trustAll) throws IOException {
        return request(method, url, headers, new Body() {
            @Override
            public long length() {
                return file.length();
            }

            @Override
            public void writeTo(OutputStream out) throws IOException {
                FileInputStream in = new FileInputStream(file);
                try {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                } finally {
                    in.close();
                }
            }
        }, trustAll);
    }

    /**
     * 读超时按请求性质给：查询类的请求保持 30 秒；
     * 写操作（PUT/MOVE/COPY/DELETE/MKCOL/LOCK）可能要让服务器等云端异步任务，
     * 比如 OpenList 上复制一个目录要 3~4 秒、云端任务慢时更久，给 120 秒。
     */
    private static int readTimeoutFor(String method) {
        if (method == null) {
            return 30000;
        }
        String m = method.toUpperCase(Locale.ROOT);
        if ("GET".equals(m) || "HEAD".equals(m) || "PROPFIND".equals(m) || "OPTIONS".equals(m)) {
            return 30000;
        }
        return 120000;
    }

    private static Response request(String method, String url, Map<String, String> extraHeaders,
                                    Body body, boolean trustAll) throws IOException {
        URL u = new URL(url);
        String host = u.getHost();
        String proto = u.getProtocol().toLowerCase(Locale.ROOT);
        boolean tls = "https".equals(proto);
        int port = u.getPort() > 0 ? u.getPort() : (tls ? 443 : 80);

        Socket raw = new Socket();
        raw.connect(new InetSocketAddress(host, port), 15000);
        raw.setSoTimeout(readTimeoutFor(method));
        Socket socket = raw;
        if (tls) {
            SSLSocketFactory factory = trustAll ? insecureFactory() : (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket ssl = (SSLSocket) factory.createSocket(raw, host, port, true);
            ssl.startHandshake();
            if (!trustAll && !HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.getSession())) {
                raw.close();
                throw new IOException("证书与主机名不匹配: " + host);
            }
            socket = ssl;
        }

        String path = u.getFile();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        StringBuilder head = new StringBuilder();
        head.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        boolean defaultPort = (tls && port == 443) || (!tls && port == 80);
        head.append("Host: ").append(host).append(defaultPort ? "" : ":" + port).append("\r\n");
        head.append("Connection: close\r\n");
        head.append("Accept: */*\r\n");
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                head.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        if (body != null) {
            head.append("Content-Length: ").append(body.length()).append("\r\n");
        }
        head.append("\r\n");

        OutputStream out = socket.getOutputStream();
        out.write(head.toString().getBytes(StandardCharsets.UTF_8));
        if (body != null) {
            body.writeTo(out);
        }
        out.flush();

        InputStream in = new java.io.BufferedInputStream(socket.getInputStream(), 16384);
        String status = readLine(in);
        if (status == null) {
            socket.close();
            throw new IOException("服务器没有响应");
        }
        int code = 0;
        String message = "";
        String[] parts = status.split(" ", 3);
        if (parts.length >= 2) {
            try {
                code = Integer.parseInt(parts[1].trim());
            } catch (NumberFormatException ignored) {
            }
            if (parts.length == 3) {
                message = parts[2];
            }
        }
        Map<String, String> headers = new LinkedHashMap<>();
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            int idx = line.indexOf(':');
            if (idx > 0) {
                headers.put(line.substring(0, idx).trim().toLowerCase(Locale.ROOT), line.substring(idx + 1).trim());
            }
        }

        InputStream stream;
        String te = headers.get("transfer-encoding");
        String cl = headers.get("content-length");
        if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
            stream = new Chunked(in, socket);
        } else if (cl != null) {
            long len;
            try {
                len = Long.parseLong(cl.trim());
            } catch (NumberFormatException e) {
                len = -1;
            }
            stream = new Limited(in, len, socket);
        } else {
            stream = in;
        }
        return new Response(code, message, headers, stream, socket);
    }

    private static SSLSocketFactory insecureFactory() throws IOException {
        try {
            TrustManager[] trustAll = new TrustManager[]{new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            }};
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, trustAll, new java.security.SecureRandom());
            return ctx.getSocketFactory();
        } catch (Exception e) {
            throw new IOException("无法初始化 TLS: " + e.getMessage(), e);
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') {
                break;
            }
            if (c != '\r') {
                sb.append((char) c);
            }
        }
        if (c < 0 && sb.length() == 0) {
            return null;
        }
        return sb.toString();
    }

    private static final class Limited extends InputStream {
        private final InputStream in;
        private long left;
        private final Socket socket;

        Limited(InputStream in, long len, Socket socket) {
            this.in = in;
            this.left = len;
            this.socket = socket;
        }

        @Override
        public int read() throws IOException {
            if (left == 0) {
                return -1;
            }
            int b = in.read();
            if (b >= 0) {
                left--;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (left == 0) {
                return -1;
            }
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n > 0) {
                left -= n;
            }
            return n;
        }

        @Override
        public void close() throws IOException {
            try {
                in.close();
            } finally {
                socket.close();
            }
        }
    }

    private static final class Chunked extends InputStream {
        private final InputStream in;
        private final Socket socket;
        private long remaining;
        private boolean eof;

        Chunked(InputStream in, Socket socket) {
            this.in = in;
            this.socket = socket;
        }

        private boolean ensure() throws IOException {
            if (eof) {
                return false;
            }
            if (remaining > 0) {
                return true;
            }
            String line = readLine(in);
            if (line == null) {
                eof = true;
                return false;
            }
            int semi = line.indexOf(';');
            if (semi >= 0) {
                line = line.substring(0, semi);
            }
            line = line.trim();
            if (line.isEmpty()) {
                return ensure();
            }
            try {
                remaining = Long.parseLong(line, 16);
            } catch (NumberFormatException e) {
                eof = true;
                return false;
            }
            if (remaining == 0) {
                String l;
                while ((l = readLine(in)) != null && !l.isEmpty()) {
                    // ignore trailers
                }
                eof = true;
                return false;
            }
            return true;
        }

        @Override
        public int read() throws IOException {
            if (!ensure()) {
                return -1;
            }
            int b = in.read();
            if (b >= 0) {
                remaining--;
                if (remaining == 0) {
                    readLine(in);
                }
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (!ensure()) {
                return -1;
            }
            int n = in.read(b, off, (int) Math.min(len, remaining));
            if (n > 0) {
                remaining -= n;
                if (remaining == 0) {
                    readLine(in);
                }
            }
            return n;
        }

        @Override
        public void close() throws IOException {
            try {
                in.close();
            } finally {
                socket.close();
            }
        }
    }
}
