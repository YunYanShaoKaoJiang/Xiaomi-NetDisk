package io.github.eta.fmnet;

import org.json.JSONException;
import org.json.JSONObject;

/** One WebDAV or SMB account. */
public final class Account {
    public static final String TYPE_WEBDAV = "webdav";
    public static final String TYPE_SMB = "smb";

    public String id = "";
    public String type = TYPE_WEBDAV;
    /** display name shown in the file manager volume list */
    public String name = "";

    // WebDAV
    public String url = "";
    // SMB
    public String host = "";
    public int port = 445;
    public String share = "";

    public String user = "";
    public String pass = "";
    public String domain = "";
    /** optional drawable name inside the file manager, e.g. "ic_mirror_cloud_disk" */
    public String icon = "";

    // ---- advanced options (v2 config) ----
    /** mount as read-only: write operations are rejected */
    public boolean readOnly = false;
    /** SMB: request SMB3 encryption (needed by "smb encrypt = required" servers) */
    public boolean encrypt = false;
    /** SMB: "auto" | "2" | "3" (minimum dialect) */
    public String smbVersion = "auto";
    /** WebDAV: accept self-signed / mismatched certificates */
    public boolean allowInsecureTls = false;
    /** WebDAV on OpenList: also ask OpenList to drop its listing cache before each list */
    public boolean syncRefresh = true;

    public boolean isWebDav() {
        return TYPE_WEBDAV.equals(type);
    }

    public String describe() {
        if (isWebDav()) {
            return url;
        }
        return "smb://" + host + (port == 445 ? "" : ":" + port) + "/" + share;
    }

    public JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("type", type);
        o.put("name", name);
        o.put("url", url);
        o.put("host", host);
        o.put("port", port);
        o.put("share", share);
        o.put("user", user);
        o.put("pass", pass);
        o.put("domain", domain);
        o.put("icon", icon);
        o.put("readOnly", readOnly);
        o.put("encrypt", encrypt);
        o.put("smbVersion", smbVersion);
        o.put("allowInsecureTls", allowInsecureTls);
        o.put("syncRefresh", syncRefresh);
        return o;
    }

    public static Account fromJson(JSONObject o) {
        Account a = new Account();
        a.id = o.optString("id", "");
        a.type = o.optString("type", TYPE_WEBDAV);
        a.name = o.optString("name", "");
        a.url = o.optString("url", "");
        a.host = o.optString("host", "");
        a.port = o.optInt("port", 445);
        a.share = o.optString("share", "");
        a.user = o.optString("user", "");
        a.pass = o.optString("pass", "");
        a.domain = o.optString("domain", "");
        a.icon = o.optString("icon", "");
        a.readOnly = o.optBoolean("readOnly", false);
        a.encrypt = o.optBoolean("encrypt", false);
        a.smbVersion = o.optString("smbVersion", "auto");
        a.allowInsecureTls = o.optBoolean("allowInsecureTls", false);
        a.syncRefresh = o.optBoolean("syncRefresh", true);
        if (a.id.isEmpty()) {
            a.id = "a" + Integer.toHexString((a.name + a.describe()).hashCode());
        }
        if (a.name.isEmpty()) {
            a.name = a.describe();
        }
        return a;
    }
}
