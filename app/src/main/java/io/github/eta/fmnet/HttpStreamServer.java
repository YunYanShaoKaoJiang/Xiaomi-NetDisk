package io.github.eta.fmnet;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Loopback HTTP server with Range support, used to hand remote media to external players
 * without downloading the whole file first. Bound to 127.0.0.1 only; every URL carries a
 * random per-session token so other apps cannot guess it.
 */
public final class HttpStreamServer {
    private static HttpStreamServer instance;

    private final Map<String, StreamEntry> entries = new LinkedHashMap<String, StreamEntry>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, StreamEntry> eldest) {
            return size() > 32;
        }
    };
    private final SecureRandom random = new SecureRandom();
    private ServerSocket server;
    private int port;

    public static synchronized HttpStreamServer get() {
        if (instance == null) {
            instance = new HttpStreamServer();
        }
        return instance;
    }

    private static final class StreamEntry {
        final Account account;
        final String rel;
        final String name;
        final String mime;
        final long size;

        StreamEntry(Account account, String rel, String name, String mime, long size) {
            this.account = account;
            this.rel = rel;
            this.name = name;
            this.mime = mime;
            this.size = size;
        }
    }

    public synchronized String urlFor(Account a, String rel, String name, String mime, long size) throws IOException {
        ensureStarted();
        byte[] raw = new byte[12];
        random.nextBytes(raw);
        StringBuilder token = new StringBuilder();
        for (byte b : raw) {
            token.append(String.format(Locale.US, "%02x", b & 0xff));
        }
        entries.put(token.toString(), new StreamEntry(a, rel, name, mime, size));
        String enc = WebDavFs.encodeSegment(name);
        return "http://127.0.0.1:" + port + "/s/" + token + "/" + enc;
    }

    private void ensureStarted() throws IOException {
        if (server != null) {
            return;
        }
        server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        port = server.getLocalPort();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "eta-http-stream");
        t.setDaemon(true);
        t.start();
        L.i("http stream server on 127.0.0.1:" + port);
    }

    private void acceptLoop() {
        while (true) {
            try {
                final Socket s = server.accept();
                Thread h = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            handle(s);
                        } catch (Throwable t) {
                            L.e("http client error", t);
                        } finally {
                            try {
                                s.close();
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                }, "eta-http-conn");
                h.setDaemon(true);
                h.start();
            } catch (Throwable t) {
                L.e("accept loop died", t);
                return;
            }
        }
    }

    private void handle(Socket s) throws Exception {
        s.setSoTimeout(15000);
        InputStream in = s.getInputStream();
        OutputStream out = new BufferedOutputStream(s.getOutputStream(), 64 * 1024);

        String requestLine = readLine(in);
        if (requestLine == null) {
            return;
        }
        String[] parts = requestLine.split(" ");
        if (parts.length < 2) {
            return;
        }
        String method = parts[0];
        String path = parts[1];

        long rangeStart = -1;
        long rangeEnd = -1;
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            int idx = line.indexOf(':');
            if (idx > 0 && "range".equalsIgnoreCase(line.substring(0, idx).trim())) {
                String v = line.substring(idx + 1).trim();
                if (v.startsWith("bytes=")) {
                    String spec = v.substring(6).split(",")[0].trim();
                    int dash = spec.indexOf('-');
                    try {
                        if (dash > 0) {
                            rangeStart = Long.parseLong(spec.substring(0, dash).trim());
                            if (dash < spec.length() - 1) {
                                rangeEnd = Long.parseLong(spec.substring(dash + 1).trim());
                            }
                        } else if (dash == 0 && spec.length() > 1) {
                            long tail = Long.parseLong(spec.substring(1).trim());
                            rangeStart = -tail;
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }

        if (!"GET".equals(method) && !"HEAD".equals(method)) {
            sendError(out, 405, "Method Not Allowed");
            return;
        }

        String[] seg = path.split("/");
        if (seg.length < 3 || !"s".equals(seg[1])) {
            sendError(out, 404, "Not Found");
            return;
        }
        StreamEntry e;
        synchronized (this) {
            e = entries.get(seg[2]);
        }
        if (e == null) {
            sendError(out, 404, "Not Found");
            return;
        }

        long total = e.size;
        if (total <= 0) {
            total = -1;
        }
        long start = 0;
        long end = total > 0 ? total - 1 : -1;
        boolean partial = false;
        if (rangeStart >= 0) {
            if (total > 0) {
                start = rangeStart;
                end = rangeEnd > 0 ? Math.min(rangeEnd, total - 1) : total - 1;
            } else {
                start = rangeStart;
                end = rangeEnd > 0 ? rangeEnd : -1;
            }
            partial = true;
        } else if (rangeStart < 0) {
            // suffix range: last N bytes
            if (total > 0) {
                long tail = -rangeStart;
                start = Math.max(0, total - tail);
                end = total - 1;
            } else {
                start = 0;
                end = -1;
            }
            partial = true;
        }

        StringBuilder head = new StringBuilder();
        if (partial) {
            head.append("HTTP/1.1 206 Partial Content\r\n");
            if (total > 0) {
                head.append("Content-Range: bytes ").append(start).append('-').append(end)
                        .append('/').append(total).append("\r\n");
            }
        } else {
            head.append("HTTP/1.1 200 OK\r\n");
        }
        head.append("Content-Type: ").append(e.mime).append("\r\n");
        head.append("Accept-Ranges: bytes\r\n");
        if (partial && total > 0) {
            head.append("Content-Length: ").append(end - start + 1).append("\r\n");
        } else if (total > 0) {
            head.append("Content-Length: ").append(total).append("\r\n");
        } else {
            head.append("Connection: close\r\n");
        }
        head.append("\r\n");
        out.write(head.toString().getBytes(StandardCharsets.US_ASCII));
        if ("HEAD".equals(method)) {
            out.flush();
            return;
        }

        InputStream data = Bridge.fs(e.account).open(e.rel);
        try {
            long skipped = 0;
            while (skipped < start) {
                long n = data.skip(start - skipped);
                if (n <= 0) {
                    if (data.read() < 0) {
                        break;
                    }
                    n = 1;
                }
                skipped += n;
            }
            long remaining = (end >= 0 && total > 0) ? (end - start + 1) : Long.MAX_VALUE;
            byte[] buf = new byte[64 * 1024];
            while (remaining > 0) {
                int want = (int) Math.min(buf.length, remaining);
                int n = data.read(buf, 0, want);
                if (n <= 0) {
                    break;
                }
                out.write(buf, 0, n);
                remaining -= n;
            }
            out.flush();
        } finally {
            try {
                data.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void sendError(OutputStream out, int code, String msg) throws IOException {
        byte[] body = msg.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + " " + msg + "\r\nContent-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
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
            if (sb.length() > 8192) {
                break;
            }
        }
        return c < 0 && sb.length() == 0 ? null : sb.toString();
    }
}
