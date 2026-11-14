package io.github.eta.fmnet;

import android.util.Base64;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/** Minimal RFC-4918 WebDAV client: PROPFIND/GET/PUT/MKCOL/DELETE/MOVE/COPY. */
public final class WebDavFs implements RemoteFs {
    private static final String PROPFIND_QUOTA = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
            + "<d:propfind xmlns:d=\"DAV:\"><d:prop>"
            + "<d:quota-available-bytes/><d:quota-used-bytes/>"
            + "</d:prop></d:propfind>";

    private static final String PROPFIND_BODY = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
            + "<d:propfind xmlns:d=\"DAV:\"><d:prop>"
            + "<d:displayname/><d:getcontentlength/><d:getlastmodified/><d:resourcetype/><d:getetag/>"
            + "</d:prop></d:propfind>";

    private final String base;
    private final String auth;
    private final boolean trustAll;
    private final String user;
    private final String pass;
    private final Account account;

    // Digest state (filled from the first 401 challenge)
    private String dRealm;
    private String dNonce;
    private String dQop;
    private String dOpaque;
    private String dAlgorithm;
    private int dNc;

    public WebDavFs(Account a) {
        this.account = a;
        String u = a.url == null ? "" : a.url.trim();
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        this.base = u;
        this.trustAll = a.allowInsecureTls;
        this.user = a.user == null ? "" : a.user;
        this.pass = a.pass == null ? "" : a.pass;
        if (a.user != null && !a.user.isEmpty()) {
            String raw = a.user + ":" + (a.pass == null ? "" : a.pass);
            this.auth = "Basic " + Base64.encodeToString(raw.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        } else {
            this.auth = null;
        }
    }

    // ---------------------------------------------------------------- paths

    static String encodeSegment(String s) {
        StringBuilder sb = new StringBuilder();
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        for (byte b : bytes) {
            int c = b & 0xff;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~' || c == '!' || c == '$'
                    || c == '&' || c == '\'' || c == '(' || c == ')' || c == '*' || c == '+'
                    || c == ',' || c == ';' || c == '=' || c == ':' || c == '@') {
                sb.append((char) c);
            } else {
                sb.append('%').append(String.format(Locale.US, "%02X", c));
            }
        }
        return sb.toString();
    }

    static String encodePath(String rel) {
        String[] parts = rel.split("/");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(encodeSegment(p));
        }
        return sb.toString();
    }

    private String urlFor(String rel, boolean dir) {
        String enc = encodePath(rel);
        String u = enc.isEmpty() ? base + "/" : base + "/" + enc;
        if (dir && !u.endsWith("/")) {
            u = u + "/";
        }
        return u;
    }

    static String percentDecode(String s) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(s.length());
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '%' && i + 2 < s.length()) {
                    out.write(Integer.parseInt(s.substring(i + 1, i + 3), 16));
                    i += 2;
                } else {
                    out.write(String.valueOf(c).getBytes(StandardCharsets.UTF_8));
                }
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return s;
        }
    }

    /** Turns a PROPFIND href into a path relative to the account base. */
    private String hrefToRel(String href) {
        String h = percentDecode(href.trim());
        int scheme = h.indexOf("://");
        if (scheme >= 0) {
            int slash = h.indexOf('/', scheme + 3);
            h = slash >= 0 ? h.substring(slash) : "/";
        }
        String basePath = "";
        try {
            basePath = percentDecode(new URL(base).getPath());
        } catch (Throwable ignored) {
        }
        while (basePath.endsWith("/")) {
            basePath = basePath.substring(0, basePath.length() - 1);
        }
        if (!basePath.isEmpty() && h.startsWith(basePath)) {
            h = h.substring(basePath.length());
        }
        while (h.startsWith("/")) {
            h = h.substring(1);
        }
        while (h.endsWith("/")) {
            h = h.substring(0, h.length() - 1);
        }
        return h;
    }

    // ---------------------------------------------------------------- http

    private Map<String, String> headers(boolean propfind) {
        return headers(propfind, null, null);
    }

    private Map<String, String> headers(boolean propfind, String method, String url) {
        Map<String, String> h = new LinkedHashMap<>();
        String authorization = authHeader(method, url);
        if (authorization != null) {
            h.put("Authorization", authorization);
        }
        if (propfind) {
            h.put("Depth", "1");
            h.put("Content-Type", "application/xml; charset=utf-8");
        }
        return h;
    }

    private Net.Response withRedirects(String method, String url, byte[] body) throws IOException {
        String cur = url;
        for (int i = 0; i < 4; i++) {
            Net.Response r = Net.request(method, cur, headers(body != null, method, cur), body, trustAll);
            if (r.code == 401) {
                String challenge = r.header("WWW-Authenticate");
                r.close();
                if (challenge != null && challenge.trim().toLowerCase(java.util.Locale.ROOT).startsWith("digest")
                        && dRealm == null && !user.isEmpty()) {
                    parseChallenge(challenge);
                    r = Net.request(method, cur, headers(body != null, method, cur), body, trustAll);
                    if (r.code == 401) {
                        r.close();
                        throw new IOException("认证失败 (HTTP 401)，请检查账号密码");
                    }
                } else {
                    throw new IOException("认证失败 (HTTP 401)，请检查账号密码");
                }
            }
            if (r.code == 301 || r.code == 302 || r.code == 307 || r.code == 308) {
                String loc = r.header("Location");
                r.close();
                if (loc == null) {
                    throw new IOException("HTTP " + r.code + " 但缺少 Location");
                }
                if (loc.startsWith("/")) {
                    URL prev = new URL(cur);
                    loc = prev.getProtocol() + "://" + prev.getAuthority() + loc;
                }
                cur = loc;
                continue;
            }
            return r;
        }
        throw new IOException("重定向次数过多");
    }

    @Override
    public long[] statfs() {
        try {
            String url = urlFor("", true);
            Map<String, String> h = headers(true, "PROPFIND", url);
            h.put("Depth", "0");
            Net.Response r = Net.request("PROPFIND", url, h,
                    PROPFIND_QUOTA.getBytes(StandardCharsets.UTF_8), trustAll);
            try {
                if (r.code != 207 && r.code != 200) {
                    return null;
                }
                long[] quota = parseQuota(r.body);
                if (quota == null || quota[1] <= 0) {
                    return null;
                }
                return quota;
            } finally {
                r.close();
            }
        } catch (Throwable t) {
            L.e("statfs failed", t);
            return null;
        }
    }

    /** RFC 4331: total = quota-used + quota-available. */
    private long[] parseQuota(InputStream in) throws Exception {
        XmlPullParser p = Xml.newPullParser();
        p.setInput(new InputStreamReader(in, StandardCharsets.UTF_8));
        long used = -1;
        long available = -1;
        int ev = p.getEventType();
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                String tag = local(p.getName());
                if ("quota-available-bytes".equals(tag)) {
                    available = parseLongOrNegative(p.nextText());
                } else if ("quota-used-bytes".equals(tag)) {
                    used = parseLongOrNegative(p.nextText());
                }
            }
            ev = p.next();
        }
        if (available < 0) {
            return null;
        }
        long total = used >= 0 ? used + available : available;
        if (total < 0) {
            return null;
        }
        return new long[]{available, total};
    }

    private static long parseLongOrNegative(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable t) {
            return -1;
        }
    }

    // ---------------------------------------------------------------- auth

    private String authHeader(String method, String url) {
        if (dRealm != null && method != null && url != null) {
            return digest(method, url);
        }
        return auth;
    }

    private void parseChallenge(String challenge) {
        Map<String, String> kv = new LinkedHashMap<>();
        String body = challenge.substring(challenge.indexOf(' ') + 1);
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        java.util.List<String> parts = new ArrayList<>();
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '"') {
                quoted = !quoted;
            }
            if (c == ',' && !quoted) {
                parts.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        parts.add(cur.toString());
        for (String part : parts) {
            int eq = part.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String k = part.substring(0, eq).trim();
            String v = part.substring(eq + 1).trim();
            if (v.startsWith("\"") && v.endsWith("\"") && v.length() > 1) {
                v = v.substring(1, v.length() - 1);
            }
            kv.put(k.toLowerCase(java.util.Locale.ROOT), v);
        }
        dRealm = kv.get("realm");
        dNonce = kv.get("nonce");
        dQop = kv.get("qop");
        dOpaque = kv.get("opaque");
        dAlgorithm = kv.get("algorithm");
        dNc = 0;
    }

    private static String md5(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] out = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(out.length * 2);
            for (byte b : out) {
                sb.append(String.format(java.util.Locale.US, "%02x", b & 0xff));
            }
            return sb.toString();
        } catch (Throwable t) {
            throw new IllegalStateException("MD5 unavailable", t);
        }
    }

    private String digest(String method, String url) {
        String uri;
        try {
            uri = new URL(url).getFile();
        } catch (Throwable t) {
            uri = url;
        }
        if (uri == null || uri.isEmpty()) {
            uri = "/";
        }
        String cnonce = md5(String.valueOf(System.nanoTime()));
        dNc++;
        String nc = String.format(java.util.Locale.ROOT, "%08x", dNc);
        String ha1 = md5(user + ":" + dRealm + ":" + pass);
        if (dAlgorithm != null && dAlgorithm.toLowerCase(java.util.Locale.ROOT).startsWith("md5-sess")) {
            ha1 = md5(ha1 + ":" + dNonce + ":" + cnonce);
        }
        String ha2 = md5(method + ":" + uri);
        String response;
        StringBuilder sb = new StringBuilder("Digest ");
        sb.append("username=\"").append(user).append("\", ");
        sb.append("realm=\"").append(dRealm).append("\", ");
        sb.append("nonce=\"").append(dNonce).append("\", ");
        sb.append("uri=\"").append(uri).append("\", ");
        if (dQop != null && dQop.contains("auth")) {
            response = md5(ha1 + ":" + dNonce + ":" + nc + ":" + cnonce + ":auth:" + ha2);
            sb.append("qop=auth, nc=").append(nc).append(", cnonce=\"").append(cnonce).append("\", ");
        } else {
            response = md5(ha1 + ":" + dNonce + ":" + ha2);
        }
        sb.append("response=\"").append(response).append("\", ");
        sb.append("algorithm=MD5");
        if (dOpaque != null) {
            sb.append(", opaque=\"").append(dOpaque).append("\"");
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- list

    @Override
    public List<RemoteFile> list(boolean refresh, String rel) throws Exception {
        if (refresh) {
            // OpenList 会缓存上游目录，先让它按网页面板刷新按钮的方式重拉一次
            OpenListApi.beforeList(account, rel);
        }
        return list(rel);
    }

    @Override
    public List<RemoteFile> list(String rel) throws Exception {
        String url = urlFor(rel, true);
        Net.Response resp = withRedirects("PROPFIND", url, PROPFIND_BODY.getBytes(StandardCharsets.UTF_8));
        int code = resp.code;
        if (code == 401 || code == 403) {
            resp.close();
            throw new IOException("认证失败 (HTTP " + code + ")，请检查账号密码");
        }
        if (code == 404) {
            resp.close();
            throw new IOException("目录不存在 (HTTP 404)");
        }
        if (code != 207 && code != 200) {
            String msg = readSnippet(resp.body);
            resp.close();
            if (code >= 500) {
                throw new IOException("目录可能已被删除或服务器异常 (HTTP " + code + ")");
            }
            throw new IOException("PROPFIND 失败 HTTP " + code + (msg.isEmpty() ? "" : "：" + msg));
        }
        List<RemoteFile> result;
        try {
            result = parseMultiStatus(resp.body, rel);
        } finally {
            resp.close();
        }
        Collections.sort(result, new Comparator<RemoteFile>() {
            @Override
            public int compare(RemoteFile x, RemoteFile y) {
                if (x.dir != y.dir) {
                    return x.dir ? -1 : 1;
                }
                return x.name.compareToIgnoreCase(y.name);
            }
        });
        return result;
    }

    private static String readSnippet(InputStream in) {
        if (in == null) {
            return "";
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0 && total < 4096) {
                out.write(buf, 0, n);
                total += n;
            }
            in.close();
            String s = out.toString("UTF-8").replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
            return s.length() > 120 ? s.substring(0, 120) : s;
        } catch (Throwable t) {
            return "";
        }
    }

    private List<RemoteFile> parseMultiStatus(InputStream in, String selfRel) throws Exception {
        XmlPullParser p = Xml.newPullParser();
        p.setInput(new InputStreamReader(in, StandardCharsets.UTF_8));
        List<RemoteFile> out = new ArrayList<>();
        String href = null;
        String length = null;
        String modified = null;
        String display = null;
        boolean dir = false;
        boolean inResponse = false;
        int ev = p.getEventType();
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                String tag = local(p.getName());
                if ("response".equals(tag)) {
                    inResponse = true;
                    href = null;
                    length = null;
                    modified = null;
                    display = null;
                    dir = false;
                } else if (inResponse) {
                    if ("href".equals(tag)) {
                        href = p.nextText();
                    } else if ("getcontentlength".equals(tag)) {
                        length = p.nextText();
                    } else if ("getlastmodified".equals(tag)) {
                        modified = p.nextText();
                    } else if ("displayname".equals(tag)) {
                        display = p.nextText();
                    } else if ("collection".equals(tag)) {
                        dir = true;
                    }
                }
            } else if (ev == XmlPullParser.END_TAG && "response".equals(local(p.getName()))) {
                inResponse = false;
                if (href != null) {
                    String rel = hrefToRel(href);
                    if (!rel.equals(selfRel)) {
                        String name = display;
                        if (name == null || name.trim().isEmpty()) {
                            name = rel;
                            int idx = name.lastIndexOf('/');
                            if (idx >= 0) {
                                name = name.substring(idx + 1);
                            }
                        }
                        long size = 0;
                        try {
                            if (length != null) {
                                size = Long.parseLong(length.trim());
                            }
                        } catch (Throwable ignored) {
                        }
                        out.add(new RemoteFile(name, rel, dir, size, parseDate(modified)));
                    }
                }
            }
            ev = p.next();
        }
        return out;
    }

    private static String local(String name) {
        if (name == null) {
            return "";
        }
        int i = name.indexOf(':');
        return i >= 0 ? name.substring(i + 1) : name;
    }

    private static long parseDate(String s) {
        if (s == null || s.trim().isEmpty()) {
            return 0;
        }
        String v = s.trim();
        SimpleDateFormat f = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("GMT"));
        try {
            return f.parse(v).getTime();
        } catch (Throwable ignored) {
        }
        try {
            return java.time.OffsetDateTime.parse(v).toInstant().toEpochMilli();
        } catch (Throwable ignored) {
        }
        return 0;
    }

    // ---------------------------------------------------------------- read

    @Override
    public byte[] readRange(String path, long offset, int length) throws Exception {
        if (length <= 0) {
            return new byte[0];
        }
        String url = urlFor(path, false);
        for (int i = 0; i < 5; i++) {
            boolean sameHost = sameHost(url, base);
            Map<String, String> h = sameHost ? headers(false, "GET", url)
                    : new LinkedHashMap<String, String>();
            h.put("Range", "bytes=" + offset + "-" + (offset + length - 1));
            Net.Response r = Net.request("GET", url, h, null, trustAll);
            int code = r.code;
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = r.header("Location");
                r.close();
                if (loc == null) {
                    throw new IOException("HTTP " + code + " 但缺少 Location");
                }
                if (loc.startsWith("/")) {
                    URL prev = new URL(url);
                    loc = prev.getProtocol() + "://" + prev.getAuthority() + loc;
                }
                url = loc;
                continue;
            }
            if (code != 200 && code != 206) {
                r.close();
                throw new IOException("Range 读取失败 HTTP " + code);
            }
            try {
                if (code == 200 && offset > 0) {
                    long skip = offset;
                    while (skip > 0) {
                        long k = r.body.skip(skip);
                        if (k <= 0) {
                            break;
                        }
                        skip -= k;
                    }
                }
                byte[] buf = new byte[length];
                int n = 0;
                while (n < length) {
                    int k = r.body.read(buf, n, length - n);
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
                r.close();
            }
        }
        throw new IOException("重定向次数过多");
    }

    @Override
    public InputStream open(String path) throws Exception {
        String url = urlFor(path, false);
        for (int i = 0; i < 5; i++) {
            // never forward WebDAV credentials to a foreign host (e.g. an S3/OSS presigned URL)
            boolean sameHost = sameHost(url, base);
            Map<String, String> h = sameHost ? headers(false, "GET", url) : new LinkedHashMap<String, String>();
            Net.Response r = Net.request("GET", url, h, null, trustAll);
            int code = r.code;
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = r.header("Location");
                r.close();
                if (loc == null) {
                    throw new IOException("HTTP " + code + " 但缺少 Location");
                }
                url = absolutize(url, loc);
                continue;
            }
            if (code == 200 || code == 206) {
                return r.body;
            }
            r.close();
            throw new IOException("GET 失败 HTTP " + code);
        }
        throw new IOException("重定向次数过多");
    }

    /** Streaming GET from an offset: one connection serves the whole sequential read. */
    @Override
    public InputStream openAt(String path, long offset) throws Exception {
        if (offset <= 0) {
            return open(path);
        }
        String url = urlFor(path, false);
        for (int i = 0; i < 5; i++) {
            boolean sameHost = sameHost(url, base);
            Map<String, String> h = sameHost ? headers(false, "GET", url)
                    : new LinkedHashMap<String, String>();
            h.put("Range", "bytes=" + offset + "-");
            Net.Response r = Net.request("GET", url, h, null, trustAll);
            int code = r.code;
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = r.header("Location");
                r.close();
                if (loc == null) {
                    throw new IOException("HTTP " + code + " 但缺少 Location");
                }
                url = absolutize(url, loc);
                continue;
            }
            if (code == 206) {
                return r.body;
            }
            if (code == 200) {
                long skip = offset;
                while (skip > 0) {
                    long k = r.body.skip(skip);
                    if (k <= 0) {
                        break;
                    }
                    skip -= k;
                }
                return r.body;
            }
            r.close();
            throw new IOException("Range 读取失败 HTTP " + code);
        }
        throw new IOException("重定向次数过多");
    }

    private static boolean sameHost(String a, String b) {
        try {
            return new URL(a).getHost().equalsIgnoreCase(new URL(b).getHost());
        } catch (Throwable t) {
            return false;
        }
    }

    private static String absolutize(String baseUrl, String location) {
        try {
            return new URL(new URL(baseUrl), location).toString();
        } catch (Throwable t) {
            return location;
        }
    }

    // ---------------------------------------------------------------- write

    @Override
    public OutputStream create(final String path, final boolean overwrite) throws Exception {
        final File tmp = Bridge.tempFile("put");
        return new FileOutputStream(tmp) {
            private boolean closed;

            @Override
            public void close() throws IOException {
                if (closed) {
                    return;
                }
                closed = true;
                try {
                    super.close();
                    if (!overwrite && exists(path)) {
                        throw new IOException("目标已存在");
                    }
                    String putUrl = urlFor(path, false);
                    Map<String, String> h = headers(false, "PUT", putUrl);
                    h.put("Content-Type", "application/octet-stream");
                    Net.Response r = Net.requestFile("PUT", putUrl, h, tmp, trustAll);
                    int code = r.code;
                    r.close();
                    if (code != 200 && code != 201 && code != 204) {
                        throw new IOException("PUT 失败 HTTP " + code);
                    }
                } finally {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }
        };
    }

    private boolean exists(String path) {
        try {
            String url = urlFor(path, false);
            Net.Response r = Net.request("PROPFIND", url, headers(true, "PROPFIND", url),
                    PROPFIND_BODY.getBytes(StandardCharsets.UTF_8), trustAll);
            try {
                return r.code == 207 || r.code == 200;
            } finally {
                r.close();
            }
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public void mkdir(String path) throws Exception {
        Net.Response r = withRedirects("MKCOL", urlFor(path, true), null);
        int code = r.code;
        r.close();
        if (code != 200 && code != 201 && code != 204) {
            if (code == 405) {
                throw new IOException("目录已存在");
            }
            throw new IOException("MKCOL 失败 HTTP " + code);
        }
    }

    @Override
    public void delete(String path, boolean directory) throws Exception {
        Net.Response r = withRedirects("DELETE", urlFor(path, directory), null);
        int code = r.code;
        r.close();
        if (code != 200 && code != 204 && code != 202) {
            throw new IOException("DELETE 失败 HTTP " + code);
        }
    }

    @Override
    public void rename(String from, String to) throws Exception {
        String src = urlFor(from, false);
        String dst = urlFor(to, false);
        int last = -1;
        // RFC 4918 wants an absolute URI; some servers/proxies only accept the path form,
        // and a few refuse MOVE entirely - so try both, then fall back to COPY + DELETE.
        String[] destinations = {dst, pathOf(dst)};
        for (String destination : destinations) {
            Map<String, String> h = headers(false, "MOVE", src);
            h.put("Destination", destination);
            h.put("Overwrite", "T");
            Net.Response r = Net.request("MOVE", src, h, null, trustAll);
            last = r.code;
            r.close();
            if (last == 200 || last == 201 || last == 204) {
                return;
            }
        }
        try {
            copy(from, to);
        } catch (Throwable t) {
            throw new IOException("MOVE 失败 HTTP " + last + "，COPY 回退也失败：" + t.getMessage(), t);
        }
        delete(from, false);
        L.i("rename via COPY+DELETE fallback: " + from + " -> " + to);
    }

    private static String pathOf(String url) {
        try {
            String file = new URL(url).getFile();
            return file == null || file.isEmpty() ? "/" : file;
        } catch (Throwable t) {
            return url;
        }
    }

    /** One COPY round-trip, no streaming fallback. Directory trees are handled by Depth: infinity. */
    @Override
    public boolean copyServerSide(String from, String to) throws Exception {
        String src = urlFor(from, false);
        String dst = urlFor(to, false);
        for (String destination : new String[]{dst, pathOf(dst)}) {
            Map<String, String> h = headers(false, "COPY", src);
            h.put("Destination", destination);
            h.put("Overwrite", "T");
            h.put("Depth", "infinity");
            Net.Response r = Net.request("COPY", src, h, null, trustAll);
            int code = r.code;
            r.close();
            if (code == 200 || code == 201 || code == 204) {
                return true;
            }
            if (code == 412) {
                return false;
            }
        }
        return false;
    }

    @Override
    public void copy(String from, String to) throws Exception {
        String src = urlFor(from, false);
        String dst = urlFor(to, false);
        int last = -1;
        for (String destination : new String[]{dst, pathOf(dst)}) {
            Map<String, String> h = headers(false, "MOVE", src);
            h.put("Destination", destination);
            h.put("Overwrite", "T");
            h.put("Depth", "infinity");
            Net.Response r = Net.request("COPY", src, h, null, trustAll);
            last = r.code;
            r.close();
            if (last == 200 || last == 201 || last == 204) {
                return;
            }
        }
        // server-side COPY unavailable: stream it
        L.i("COPY unsupported (HTTP " + last + "), streaming");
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
    }
}
