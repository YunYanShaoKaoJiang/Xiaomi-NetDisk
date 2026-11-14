package io.github.eta.fmnet;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * OpenList 的 /api/* 接口助手。
 *
 * <p>OpenList 会对上游存储（阿里云盘等）的目录列表做缓存，WebDAV 的 PROPFIND 直接读这份缓存，
 * 所以上游已经变了、网盘页面点一下刷新就能看到，文件管理却还是旧数据。
 * OpenList 网页上的刷新按钮本质就是 {@code POST /api/fs/list {"refresh": true}}，
 * 这里在每次列目录（进目录 / 下拉刷新）之前先发同一个请求，让随后的 PROPFIND 命中新数据。
 *
 * <p>只用账号自身的账号密码登录拿 token；任何失败都静默降级，绝不阻塞或打断正常浏览。
 */
public final class OpenListApi {
    /** token 复用时长；过期或 401 时重新登录。 */
    private static final long TOKEN_TTL_MS = 30 * 60 * 1000L;
    /** 同一目录的刷新节流，避免上下翻页时反复打服务器。 */
    private static final long THROTTLE_MS = 2500L;
    /** 等待服务器完成刷新的上限；超时就先列出（旧数据），不卡界面。 */
    private static final long WAIT_MS = 4000L;

    private static final Map<String, String> TOKENS = new HashMap<String, String>();
    private static final Map<String, Long> TOKEN_AT = new HashMap<String, Long>();
    private static final Map<String, Long> LAST_REFRESH = new HashMap<String, Long>();
    /** base|user -> false 表示该服务器不是 OpenList，不再尝试。 */
    private static final Map<String, Boolean> SUPPORTED = new HashMap<String, Boolean>();

    private static final ExecutorService POOL = Executors.newFixedThreadPool(2, new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "fmnet-openlist");
            t.setDaemon(true);
            return t;
        }
    });

    private OpenListApi() {
    }

    // ------------------------------------------------------------------ public

    /**
     * 在 PROPFIND 之前触发一次 OpenList 刷新。阻塞最多 {@link #WAIT_MS} 毫秒。
     *
     * @param a   账号
     * @param rel 相对账号根目录的路径（"" 表示根）
     */
    static void beforeList(final Account a, String rel) {
        if (a == null || !a.isWebDav() || !a.syncRefresh) {
            return;
        }
        String base = apiBase(a.url);
        if (base == null) {
            return;
        }
        String support = base + "|" + a.user;
        synchronized (SUPPORTED) {
            if (SUPPORTED.containsKey(support)) {
                return;
            }
        }
        final String path = rel == null || rel.isEmpty() ? "/" : "/" + rel;
        String key = support + "|" + path;
        long now = System.currentTimeMillis();
        synchronized (LAST_REFRESH) {
            Long last = LAST_REFRESH.get(key);
            if (last != null && now - last < THROTTLE_MS) {
                return;
            }
            LAST_REFRESH.put(key, now);
        }
        final String fBase = base;
        final Account fAccount = a;
        Future<?> f = POOL.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    long t0 = System.currentTimeMillis();
                    int n = refresh(fAccount, fBase, path);
                    L.i("openlist refresh " + path + " ok(" + n + ") " + (System.currentTimeMillis() - t0) + "ms");
                } catch (Throwable t) {
                    L.i("openlist refresh " + path + " skipped: " + t);
                }
            }
        });
        try {
            f.get(WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            L.i("openlist refresh " + path + " timeout >" + WAIT_MS + "ms，先按旧缓存列出");
        } catch (Throwable ignore) {
            // 静默：刷新失败不影响正常浏览
        }
    }

    /** 供设置页「检测 OpenList」使用。返回 null 表示失败。 */
    static String probe(Account a) {
        String base = apiBase(a.url);
        if (base == null) {
            L.i("openlist probe: 无法从 " + a.url + " 推导 API 地址");
            return null;
        }
        try {
            long t0 = System.currentTimeMillis();
            String token = login(a, base, true);
            if (token == null) {
                return null;
            }
            int n = fsList(a, base, token, "/", true);
            long ms = System.currentTimeMillis() - t0;
            return "OpenList 可用：" + base + "，根目录 " + n + " 项，刷新耗时 " + ms + " ms";
        } catch (Throwable t) {
            L.i("openlist probe failed: " + t);
            return null;
        }
    }

    // ----------------------------------------------------------------- interals

    private static int refresh(Account a, String base, String path) throws Exception {
        String token = token(a, base);
        int n;
        try {
            n = fsList(a, base, token, path, true);
        } catch (HttpException he) {
            if (!he.unauthorized) {
                throw he;
            }
            forget(base, a.user);
            n = fsList(a, base, token(a, base), path, true);
        }
        return n;
    }

    private static int fsList(Account a, String base, String token, String path, boolean refresh)
            throws Exception {
        JSONObject body = new JSONObject();
        body.put("path", path);
        body.put("password", "");
        body.put("page", 1);
        body.put("per_page", 0);
        body.put("refresh", refresh);
        JSONObject r = postJson(base + "/api/fs/list", token, body.toString(), a.allowInsecureTls);
        int code = r.optInt("code", 0);
        if (code == 401 || code == 403) {
            throw new HttpException(true, "HTTP " + code + " " + r.optString("message", ""));
        }
        if (code != 200) {
            throw new HttpException(false, "code " + code + " " + r.optString("message", ""));
        }
        JSONObject data = r.optJSONObject("data");
        if (data == null) {
            return 0;
        }
        org.json.JSONArray arr = data.optJSONArray("content");
        return arr == null ? 0 : arr.length();
    }

    private static String token(Account a, String base) throws Exception {
        String key = base + "|" + a.user;
        synchronized (TOKENS) {
            String t = TOKENS.get(key);
            Long at = TOKEN_AT.get(key);
            if (t != null && at != null && System.currentTimeMillis() - at < TOKEN_TTL_MS) {
                return t;
            }
        }
        String t = login(a, base, false);
        if (t == null) {
            throw new HttpException(true, "登录失败");
        }
        return t;
    }

    private static String login(Account a, String base, boolean markOnFail) throws Exception {
        JSONObject body = new JSONObject();
        body.put("username", a.user == null ? "" : a.user);
        body.put("password", a.pass == null ? "" : a.pass);
        JSONObject r;
        try {
            r = postJson(base + "/api/auth/login", null, body.toString(), a.allowInsecureTls);
        } catch (Throwable t) {
            if (markOnFail) {
                markUnsupported(base, a.user);
            }
            throw t;
        }
        int code = r.optInt("code", 0);
        JSONObject data = r.optJSONObject("data");
        if (code != 200 || data == null) {
            if (markOnFail) {
                markUnsupported(base, a.user);
            }
            L.i("openlist login rejected: code " + code + " " + r.optString("message", ""));
            return null;
        }
        String t = data.optString("token", "");
        if (t.isEmpty()) {
            markUnsupported(base, a.user);
            return null;
        }
        String key = base + "|" + a.user;
        synchronized (TOKENS) {
            TOKENS.put(key, t);
            TOKEN_AT.put(key, System.currentTimeMillis());
        }
        synchronized (SUPPORTED) {
            SUPPORTED.remove(key);
        }
        return t;
    }

    private static void forget(String base, String user) {
        String key = base + "|" + user;
        synchronized (TOKENS) {
            TOKENS.remove(key);
            TOKEN_AT.remove(key);
        }
    }

    private static void markUnsupported(String base, String user) {
        synchronized (SUPPORTED) {
            SUPPORTED.put(base + "|" + user, Boolean.FALSE);
        }
        L.i("openlist: " + base + " 不是 OpenList 或拒绝登录，后续不再尝试");
    }

    private static JSONObject postJson(String url, String token, String json, boolean trustAll)
            throws Exception {
        Map<String, String> h = new LinkedHashMap<String, String>();
        h.put("Content-Type", "application/json;charset=utf-8");
        h.put("Accept", "application/json");
        if (token != null && !token.isEmpty()) {
            h.put("Authorization", token);
        }
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        Net.Response resp = Net.request("POST", url, h, payload, trustAll);
        String text;
        try {
            text = readAll(resp.body);
        } finally {
            resp.close();
        }
        if (resp.code >= 400) {
            throw new HttpException(resp.code == 401 || resp.code == 403,
                    "HTTP " + resp.code + " " + (text.length() > 200 ? text.substring(0, 200) : text));
        }
        return new JSONObject(text);
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            if (out.size() > 4 * 1024 * 1024) {
                break;
            }
        }
        in.close();
        return out.toString("UTF-8");
    }

    /**
     * 从 WebDAV 地址推导 OpenList 站点根：去掉末尾的 /dav。
     * {@code https://host/dav -> https://host}，{@code https://host/openlist/dav -> https://host/openlist}。
     */
    static String apiBase(String url) {
        String u = url == null ? "" : url.trim();
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        String lower = u.toLowerCase();
        if (lower.endsWith("/dav")) {
            u = u.substring(0, u.length() - 4);
        } else if (lower.endsWith("/davfs") || lower.endsWith("/webdav")) {
            int i = u.lastIndexOf('/');
            u = u.substring(0, i);
        }
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            return null;
        }
        return u;
    }

    private static final class HttpException extends Exception {
        final boolean unauthorized;

        HttpException(boolean unauthorized, String msg) {
            super(msg);
            this.unauthorized = unauthorized;
        }
    }
}
