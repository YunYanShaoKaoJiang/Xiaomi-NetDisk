package io.github.eta.fmnet;

import android.app.Activity;
import android.content.DialogInterface;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * All hooks live here. Strategy: reuse the file manager's own "network volume -> remote
 * file list" UI pipeline (the one originally built for SMB/router volumes) and feed it with
 * our own transport. That keeps native list rendering, sorting, multi-select and theming.
 */
public final class Hooks {
    private static final String TARGET = "com.android.fileexplorer";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static ClassLoader cl;
    private static Class<?> entryEntityClass;
    private static Class<?> storageInfoClass;

    private Hooks() {
    }

    public static void install(ClassLoader loader) {
        cl = loader;
        Bridge.appLoader = loader;
        Bridge.setAppContext(appContext());
        entryEntityClass = XposedHelpers.findClass("com.android.fileexplorer.model.FileEntryEntity", loader);
        storageInfoClass = XposedHelpers.findClass("com.android.fileexplorer.model.StorageInfo", loader);
        Cleanup.runPendingIfRequested();
        L.i("installing hooks, accounts=" + Config.accounts().size() + ", dir=" + Config.dir());

        hookStorageEntries();
        hookEntryClick();
        hookInitStorage();
        hookSmbList();
        hookClickFile();
        hookWriteOps();
        hookBuildSizeInfo();
        hookPickVolumes();
        hookVolumeRows();
        hookVolumeSpace();
        hookSpaceDialog();
        hookSingleFileTransfer();
        hookLocalCopyFile();
        hookCopyOrMoveFile();
        hookForceVolumePicker();
        hookDocumentsProvider();
        hookPickResult();
        hookAutoRefresh();
        hookSettingsEntry();
    }

    // ------------------------------------------------------------ home entries

    private static final java.util.Set<android.view.View> INJECTED =
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<android.view.View, Boolean>());

    private static void hookStorageEntries() {
        try {
            XposedHelpers.findAndHookMethod("com.android.fileexplorer.fragment.file.home.HomeFileFragment",
                    cl, "updateStorageVolumes", List.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object frag = param.thisObject;
                            Object box = Reflect.get(frag, "mStorageEntryContainer");
                            if (!(box instanceof android.view.ViewGroup)) {
                                return;
                            }
                            android.view.ViewGroup container = (android.view.ViewGroup) box;
                            try {
                                // drop rows from a previous pass
                                for (android.view.View v : new ArrayList<android.view.View>(INJECTED)) {
                                    if (v.getParent() == container) {
                                        container.removeView(v);
                                    }
                                    INJECTED.remove(v);
                                }
                                android.content.Context ctx = container.getContext();
                                int layoutId = ctx.getResources()
                                        .getIdentifier("layout_storage_entry_item", "layout", TARGET);
                                if (layoutId == 0) {
                                    L.e("layout_storage_entry_item not found");
                                    return;
                                }
                                android.view.LayoutInflater inflater = android.view.LayoutInflater.from(ctx);
                                java.lang.reflect.Method bind = frag.getClass().getDeclaredMethod(
                                        "bindStorageEntryItem", android.view.View.class, entryEntityClass);
                                bind.setAccessible(true);
                                for (Account a : Config.accounts()) {
                                    Object entry = newEntry(a);
                                    android.view.View row = inflater.inflate(layoutId, container, false);
                                    bind.invoke(frag, row, entry);
                                    styleIcon(ctx, row, a);
                                    container.addView(row);
                                    INJECTED.add(row);
                                }
                                java.lang.reflect.Method corners = frag.getClass()
                                        .getDeclaredMethod("updateContainerItemCorners", android.view.ViewGroup.class);
                                corners.setAccessible(true);
                                corners.invoke(frag, container);
                                L.i("injected " + Config.accounts().size() + " entries");
                            } catch (Throwable t) {
                                L.e("inject storage entries failed", t);
                            }
                        }
                    });
        } catch (Throwable t) {
            L.e("hook updateStorageVolumes failed", t);
        }
    }

    /** Replaces the default filled storage icon with a line glyph matching this list. */
    private static void styleIcon(android.content.Context ctx, android.view.View row, Account a) {
        try {
            android.view.View iconView = row.findViewById(
                    ctx.getResources().getIdentifier("entry_icon", "id", TARGET));
            android.view.View nameView = row.findViewById(
                    ctx.getResources().getIdentifier("entry_name", "id", TARGET));
            if (!(iconView instanceof android.widget.ImageView)) {
                return;
            }
            android.widget.ImageView iv = (android.widget.ImageView) iconView;
            int color = 0xFF191919;
            if (nameView instanceof android.widget.TextView) {
                int c = ((android.widget.TextView) nameView).getCurrentTextColor();
                if (android.graphics.Color.alpha(c) > 0) {
                    color = c;
                }
            }
            int custom = 0;
            if (a.icon != null && !a.icon.isEmpty()) {
                custom = ctx.getResources().getIdentifier(a.icon, "drawable", TARGET);
            }
            if (custom != 0) {
                iv.setImageResource(custom);
            } else {
                iv.setImageDrawable(lineIcon(ctx, a.isWebDav(), color));
            }
            // stock rows draw 40dp artwork scaled to 0.7; keep the same optical size
            iv.setScaleX(0.7f);
            iv.setScaleY(0.7f);
        } catch (Throwable t) {
            L.e("style icon failed", t);
        }
    }

    /**
     * Line glyphs drawn on the same 40dp canvas as the file manager's own artwork.
     * Calibration (measured at density 480 on device):
     *   "Architect Kernel" row -> content 21.3x18.0dp, visible stroke 1.75dp (art 2.5dp x 0.7)
     * so content is 26 art-dp and stroke 2.5 art-dp, then the stock 0.7 view scale applies.
     */
    private static android.graphics.drawable.Drawable lineIcon(android.content.Context ctx,
                                                              boolean globe, int color) {
        float density = ctx.getResources().getDisplayMetrics().density;
        int px = Math.max(40, Math.round(40 * density));
        android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(px, px,
                android.graphics.Bitmap.Config.ARGB_8888);
        bmp.setDensity(ctx.getResources().getDisplayMetrics().densityDpi);
        android.graphics.Canvas c = new android.graphics.Canvas(bmp);
        c.scale(px / 40f, px / 40f);

        android.graphics.Paint stroke = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        stroke.setStyle(android.graphics.Paint.Style.STROKE);
        stroke.setStrokeWidth(2.5f);
        stroke.setStrokeCap(android.graphics.Paint.Cap.ROUND);
        stroke.setStrokeJoin(android.graphics.Paint.Join.ROUND);
        stroke.setColor(color);

        if (globe) {
            c.drawCircle(20f, 20f, 13f, stroke);
            c.drawLine(7f, 20f, 33f, 20f, stroke);
            c.drawOval(new android.graphics.RectF(14.6f, 7f, 25.4f, 33f), stroke);
        } else {
            android.graphics.RectF top = new android.graphics.RectF(7f, 7.2f, 33f, 18.2f);
            android.graphics.RectF bottom = new android.graphics.RectF(7f, 21.8f, 33f, 32.8f);
            c.drawRoundRect(top, 2.6f, 2.6f, stroke);
            c.drawRoundRect(bottom, 2.6f, 2.6f, stroke);
            android.graphics.Paint dot = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            dot.setStyle(android.graphics.Paint.Style.FILL);
            dot.setColor(color);
            c.drawCircle(11.6f, 12.7f, 1.15f, dot);
            c.drawCircle(11.6f, 27.3f, 1.15f, dot);
            c.drawLine(15.4f, 12.7f, 28.4f, 12.7f, stroke);
            c.drawLine(15.4f, 27.3f, 28.4f, 27.3f, stroke);
        }
        return new android.graphics.drawable.BitmapDrawable(ctx.getResources(), bmp);
    }

    private static Object newEntry(Account a) throws Exception {
        Object e = entryEntityClass.getDeclaredConstructor(int.class, String.class, String.class)
                .newInstance(iconResOf(a), a.name, Bridge.mountUuid(a));
        return e;
    }

    /** Line-style icons that already ship with the file manager. */
    private static int iconResOf(Account a) {
        String wanted = a.icon != null && !a.icon.isEmpty()
                ? a.icon
                : (a.isWebDav() ? "ic_mirror_cloud_disk" : "category_icon_pc_device");
        try {
            android.content.Context ctx = appContext();
            if (ctx == null) {
                return 0;
            }
            int id = ctx.getResources().getIdentifier(wanted, "drawable", TARGET);
            if (id == 0) {
                id = ctx.getResources().getIdentifier(
                        a.isWebDav() ? "ic_mirror_cloud_disk" : "category_icon_pc_device",
                        "drawable", TARGET);
            }
            return id;
        } catch (Throwable t) {
            L.e("resolve icon " + wanted + " failed", t);
            return 0;
        }
    }

    private static void hookEntryClick() {
        try {
            XposedHelpers.findAndHookMethod("com.android.fileexplorer.fragment.file.home.HomeFileFragment",
                    cl, "handleStorageEntryClick", entryEntityClass, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            Object entry = param.args[0];
                            String uuid = Reflect.getString(entry, "uuid");
                            if (uuid == null || !uuid.startsWith(Bridge.UUID_PREFIX)) {
                                return;
                            }
                            Account a = Config.byId(uuid.substring(Bridge.UUID_PREFIX.length()));
                            if (a == null) {
                                return;
                            }
                            try {
                                openVolume(param.thisObject, a);
                            } catch (Throwable t) {
                                L.e("navigate to volume failed", t);
                                toast("打开失败：" + shortMsg(t));
                            }
                            param.setResult(null);
                        }
                    });
        } catch (Throwable t) {
            L.e("hook handleStorageEntryClick failed", t);
        }
    }

    /** Replicates what "我的手机" does: push PadFileDetailFragment with our virtual path. */
    private static void openVolume(Object fragment, Account a) throws Exception {
        Class<?> af = Class.forName("androidx.fragment.app.Fragment", true, cl);
        Class<?> padCls = Class.forName("com.android.fileexplorer.pad.fragment.PadFileDetailFragment", true, cl);
        Class<?> navInfoCls = Class.forName(
                "com.android.fileexplorer.fragment.NavInfo.HomeCategoryFragmentNavInfo", true, cl);

        android.os.Bundle bundle = new android.os.Bundle();
        bundle.putString("current_directory", Bridge.mountPath(a));
        bundle.putInt("bundle_key_page_navigator_id", navIdOf(a));
        bundle.putBoolean("bundle_key_page_is_navigator", true);
        bundle.putString("bundle_key_page_title", a.name);

        Object info = navInfoCls.getConstructor(int.class, af, Class.class, android.os.Bundle.class)
                .newInstance(navIdOf(a), fragment, padCls, bundle);

        Class<?> navigatorCls = Class.forName("miuix.navigator.Navigator", true, cl);
        Object navigator = navigatorCls.getMethod("get", af).invoke(null, fragment);
        Class<?> infoBase = Class.forName("miuix.navigator.navigatorinfo.NavigatorInfo", true, cl);
        navigatorCls.getMethod("navigate", infoBase).invoke(navigator, info);
        L.i("navigate volume " + a.id + " -> " + Bridge.mountPath(a));
    }

    private static int navIdOf(Account a) {
        int h = a.id.hashCode() & 0x1ff;
        return 7200 + h;
    }

    // ------------------------------------------------------------ list pipeline

    private static void hookInitStorage() {
        try {
            XposedHelpers.findAndHookMethod("com.android.fileexplorer.fragment.AbsFileFragment",
                    cl, "doInitStorage", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object frag = param.thisObject;
                            Object viaGetter = Reflect.call(frag, "getExtraPath");
                            String extra = viaGetter instanceof String ? (String) viaGetter
                                    : Reflect.getString(frag, "mExtraPath");
                            if (!Bridge.isVirtual(extra)) {
                                return;
                            }
                            Account a = Bridge.accountFor(extra);
                            if (a == null) {
                                return;
                            }
                            try {
                                Object info = storageInfoClass
                                        .getDeclaredConstructor(String.class, String.class, String.class)
                                        .newInstance(Bridge.mountPath(a), a.name, "mounted");
                                Reflect.set(frag, "mStorageInfo", info);
                                Reflect.set(frag, "mCurrentDeviceIndex", 6);
                                Reflect.set(frag, "mExtraPath", extra);
                                L.i("init virtual volume " + a.id + " extra=" + extra);
                            } catch (Throwable t) {
                                L.e("set virtual storage info failed", t);
                            }
                        }
                    });
        } catch (Throwable t) {
            L.e("hook doInitStorage failed", t);
        }
    }

    private static void hookSmbList() {
        try {
            XposedHelpers.findAndHookMethod("com.android.fileexplorer.fragment.FileFragment",
                    cl, "getSmbFileList", String.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            String path = (String) param.args[0];
                            if (!Bridge.isVirtual(path)) {
                                return;
                            }
                            try {
                                ArrayList<Object> items = Bridge.list(path);
                                if (items == null) {
                                    items = new ArrayList<Object>();
                                }
                                Bridge.fillChildCounts(items);
                                param.setResult(items);
                            } catch (Throwable t) {
                                L.e("list " + path + " failed", t);
                                param.setResult(new ArrayList<Object>());
                                toast("无法读取目录：" + shortMsg(t));
                            }
                        }
                    });
        } catch (Throwable t) {
            L.e("hook getSmbFileList failed", t);
        }
    }

    // ------------------------------------------------------------ open file

    private static void hookClickFile() {
        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.fileexplorer.filemanager.FileClickOperationUtils",
                    cl, "onOperationClickFile",
                    android.view.View.class,
                    XposedHelpers.findClass("com.android.fileexplorer.listener.base.IBaseActivityOpInterface", cl),
                    XposedHelpers.findClass("com.android.fileexplorer.model.FileInfo", cl),
                    List.class, int.class, String.class, String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            Object info = param.args[2];
                            if (info == null) {
                                return;
                            }
                            String path = Reflect.getString(info, "filePath");
                            if (!Bridge.isVirtual(path) || Reflect.getBool(info, "isDirectory", false)) {
                                return;
                            }
                            Object iface = param.args[1];
                            Activity act = (Activity) Reflect.call(iface, "getRealActivity");
                            if (act == null) {
                                return;
                            }
                            long size = Reflect.getInt(info, "fileSize", 0);
                            try {
                                Object raw = Reflect.get(info, "fileSize");
                                if (raw instanceof Number) {
                                    size = ((Number) raw).longValue();
                                }
                            } catch (Throwable ignored) {
                            }
                            openFile(act, path, size);
                            param.setResult(null);
                        }
                    });
        } catch (Throwable t) {
            L.e("hook onOperationClickFile failed", t);
        }
    }

    private static void openFile(final Activity act, final String vpath, final long size) {
        final Account a = Bridge.accountFor(vpath);
        if (a == null) {
            return;
        }
        final String rel = Bridge.remotePath(vpath, a);
        final String name = vpath.substring(vpath.lastIndexOf('/') + 1);
        final String mime = Bridge.mimeOf(name);
        L.i("open " + vpath + " mime=" + mime + " size=" + size);

        if (Bridge.isMedia(mime)) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        final String url = HttpStreamServer.get().urlFor(a, rel, name, mime, size);
                        MAIN.post(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    Intent i = new Intent(Intent.ACTION_VIEW);
                                    i.setDataAndType(Uri.parse(url), mime);
                                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                                    i.putExtra("title", name);
                                    act.startActivity(i);
                                } catch (Throwable t) {
                                    L.e("start media intent failed", t);
                                    toast("没有可用的播放器：" + shortMsg(t));
                                }
                            }
                        });
                    } catch (Throwable t) {
                        L.e("prepare stream failed", t);
                        toast("无法打开：" + shortMsg(t));
                    }
                }
            }, "eta-prepare-stream").start();
            return;
        }

        toast("正在获取 " + name + " …");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final File f = Bridge.downloadToCache(a, rel, name);
                    Class<?> provider = Class.forName(
                            "com.android.fileexplorer.provider.FileExplorerFileProvider", true, Bridge.appLoader);
                    final Uri uri = (Uri) Reflect.callStatic(provider, "getUriByFileProvider",
                            new Class[]{File.class}, new Object[]{f});
                    MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                Intent i = new Intent(Intent.ACTION_VIEW);
                                i.setDataAndType(uri, mime);
                                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                        | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                                i.putExtra("title", name);
                                act.startActivity(i);
                            } catch (Throwable t) {
                                L.e("start view intent failed", t);
                                toast("打开失败：" + shortMsg(t));
                            }
                        }
                    });
                } catch (Throwable t) {
                    L.e("download failed", t);
                    toast("获取失败：" + shortMsg(t));
                }
            }
        }, "eta-download").start();
    }

    // ------------------------------------------------------------ write operations

    private static final String SMB_UTIL = "com.android.fileexplorer.smb.SmbFileOperationUtil";

    private static void hookWriteOps() {
        try {
            Class<?> iface = Class.forName("com.android.fileexplorer.listener.base.IBaseActivityOpInterface", true, cl);
            Class<?> fileInfo = Class.forName("com.android.fileexplorer.model.FileInfo", true, cl);

            hookMkdir();
            hookDelete();
            hookDeleteFiles(iface, fileInfo);
            hookRename(fileInfo);
            hookMove(iface, fileInfo);
            hookCopyTo(iface);
            hookDownload(iface);
            hookUpload(iface);
        } catch (Throwable t) {
            L.e("hook write ops failed", t);
        }
    }

    private static void hookMkdir() {
        XposedHelpers.findAndHookMethod(SMB_UTIL, cl, "mkDir", String.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                String path = (String) param.args[0];
                if (!Bridge.isVirtual(path)) {
                    return;
                }
                String clean = Bridge.trimSlash(path);
                try {
                    Bridge.mkdir(clean);
                    param.setResult(0);
                } catch (Throwable t) {
                    String msg = shortMsg(t);
                    L.e("mkdir " + path + " failed", t);
                    param.setResult(msg.contains("已存在") ? 14 : 4);
                    toast("新建文件夹失败：" + msg);
                }
            }
        });
    }

    private static void hookDelete() {
        XposedHelpers.findAndHookMethod(SMB_UTIL, cl, "delete", String.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                String path = (String) param.args[0];
                if (!Bridge.isVirtual(path)) {
                    return;
                }
                try {
                    Bridge.delete(Bridge.trimSlash(path), Bridge.knownDir(Bridge.trimSlash(path)));
                    param.setResult(Boolean.TRUE);
                } catch (Throwable t) {
                    L.e("delete " + path + " failed", t);
                    param.setResult(Boolean.FALSE);
                    toast("删除失败：" + shortMsg(t));
                }
            }
        });
    }

    private static void hookDeleteFiles(Class<?> iface, Class<?> fileInfo) {
        XposedHelpers.findAndHookMethod(SMB_UTIL, cl, "deleteFiles", iface, ArrayList.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                ArrayList<?> list = (ArrayList<?>) param.args[1];
                if (list == null || list.isEmpty()) {
                    return;
                }
                boolean any = false;
                for (Object o : list) {
                    if (o != null && Bridge.isVirtual(Reflect.getString(o, "filePath"))) {
                        any = true;
                        break;
                    }
                }
                if (!any) {
                    return;
                }
                boolean ok = true;
                for (Object o : list) {
                    String path = Reflect.getString(o, "filePath");
                    if (!Bridge.isVirtual(path)) {
                        continue;
                    }
                    try {
                        Bridge.delete(Bridge.trimSlash(path), Reflect.getBool(o, "isDirectory", false));
                    } catch (Throwable t) {
                        ok = false;
                        L.e("delete " + path + " failed", t);
                    }
                }
                param.setResult(ok ? 0 : 4);
                if (!ok) {
                    toast("部分文件删除失败");
                }
            }
        });
    }

    private static void hookRename(Class<?> fileInfo) {
        XposedHelpers.findAndHookMethod(SMB_UTIL, cl, "rename", fileInfo, String.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                String path = Reflect.getString(param.args[0], "filePath");
                if (!Bridge.isVirtual(path)) {
                    return;
                }
                String newName = (String) param.args[1];
                try {
                    Bridge.rename(Bridge.trimSlash(path), newName);
                    param.setResult(Boolean.TRUE);
                } catch (Throwable t) {
                    L.e("rename " + path + " failed", t);
                    param.setResult(Boolean.FALSE);
                    toast("重命名失败：" + shortMsg(t));
                }
            }
        });
    }

    private static void hookMove(Class<?> iface, Class<?> fileInfo) {
        XposedHelpers.findAndHookMethod(SMB_UTIL, cl, "move", iface, fileInfo, String.class, boolean.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Object info = param.args[1];
                        String from = Reflect.getString(info, "filePath");
                        String targetDir = (String) param.args[2];
                        if (!Bridge.isVirtual(from) || !Bridge.isVirtual(targetDir)) {
                            return;
                        }
                        try {
                            if (sameAccount(from, targetDir)) {
                                String name = from.substring(from.lastIndexOf('/') + 1);
                                moveToDir(from, targetDir, name);
                            } else {
                                Bridge.copy(Bridge.trimSlash(from), Bridge.trimSlash(targetDir));
                                Bridge.delete(Bridge.trimSlash(from), Reflect.getBool(info, "isDirectory", false));
                            }
                            param.setResult(0);
                        } catch (Throwable t) {
                            L.e("move " + from + " failed", t);
                            param.setResult(4);
                            toast("移动失败：" + shortMsg(t));
                        }
                    }
                });
    }

    private static void moveToDir(String from, String targetDir, String name) throws Exception {
        Account a = Bridge.accountFor(from);
        if (a == null) {
            throw new java.io.IOException("未知的挂载点");
        }
        RemoteFs fs = Bridge.fs(a);
        String relFrom = Bridge.remotePath(Bridge.trimSlash(from), a);
        String relTarget = Bridge.remotePath(Bridge.trimSlash(targetDir) + "/" + name, a);
        fs.rename(relFrom, relTarget);
    }

    private static boolean sameAccount(String a, String b) {
        Account x = Bridge.accountFor(a);
        Account y = Bridge.accountFor(b);
        return x != null && y != null && x.id.equals(y.id);
    }

    private static void hookCopyTo(Class<?> iface) {
        XposedHelpers.findAndHookMethod(SMB_UTIL, cl, "copyTo", iface, String.class, String.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        String from = (String) param.args[1];
                        String toDir = (String) param.args[2];
                        if (!Bridge.isVirtual(from) || !Bridge.isVirtual(toDir)) {
                            return;
                        }
                        try {
                            Bridge.copy(Bridge.trimSlash(from), Bridge.trimSlash(toDir), progressOf(param.args[0]));
                            param.setResult(0);
                        } catch (Throwable t) {
                            L.e("copyTo " + from + " failed", t);
                            param.setResult(4);
                            toast("复制失败：" + shortMsg(t));
                        }
                    }
                });
    }

    private static void hookDownload(Class<?> iface) {
        XposedHelpers.findAndHookMethod(SMB_UTIL, cl, "download", iface, String.class, java.io.File.class,
                boolean.class, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        String from = (String) param.args[1];
                        if (!Bridge.isVirtual(from)) {
                            return;
                        }
                        java.io.File local = (java.io.File) param.args[2];
                        try {
                            java.io.File dir = local.getParentFile();
                            Bridge.download(Bridge.trimSlash(from), dir, progressOf(param.args[0]));
                            java.io.File produced = new java.io.File(dir, from.substring(from.lastIndexOf('/') + 1));
                            if (local.exists() && !local.equals(produced)) {
                                //noinspection ResultOfMethodCallIgnored
                                produced.renameTo(local);
                            }
                            param.setResult(0);
                        } catch (Throwable t) {
                            L.e("download " + from + " failed", t);
                            param.setResult(4);
                            toast("下载失败：" + shortMsg(t));
                        }
                    }
                });
    }

    private static void hookUpload(Class<?> iface) {
        XposedHelpers.findAndHookMethod(SMB_UTIL, cl, "upload", iface, String.class, String.class,
                boolean.class, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        String localPath = (String) param.args[1];
                        String targetDir = (String) param.args[2];
                        if (!Bridge.isVirtual(targetDir)) {
                            return;
                        }
                        try {
                            Bridge.upload(new java.io.File(localPath), Bridge.trimSlash(targetDir),
                                    progressOf(param.args[0]));
                            param.setResult(0);
                        } catch (Throwable t) {
                            L.e("upload " + localPath + " failed", t);
                            param.setResult(4);
                            toast("上传失败：" + shortMsg(t));
                        }
                    }
                });
    }

    /**
     * The stock background task computes directory counts from new File(path).listFiles(),
     * which returns null for our virtual paths and overwrites the count with 0. Take over the
     * whole pass when the list belongs to a mounted account.
     */
    private static void hookBuildSizeInfo() {
        try {
            Class<?> helper = Class.forName("com.android.fileexplorer.view.fileitem.ItemVOHelper", true, cl);
            Class<?> vo = Class.forName("com.android.fileexplorer.view.fileitem.FileListItemVO", true, cl);
            Class<?> filter = Class.forName("com.android.fileexplorer.util.FileNameExtFilter", true, cl);
            XposedHelpers.findAndHookMethod(helper, "buildSizeAndTimeInfo", List.class, filter,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            List<?> list = (List<?>) param.args[0];
                            if (list == null || list.isEmpty()) {
                                return;
                            }
                            boolean any = false;
                            for (Object item : list) {
                                if (Bridge.isVirtual(Reflect.getString(item, "filePath"))) {
                                    any = true;
                                    break;
                                }
                            }
                            if (!any) {
                                return;
                            }
                            try {
                                applyCounts(list);
                            } catch (Throwable t) {
                                L.e("apply counts failed", t);
                            }
                            param.setResult(Boolean.FALSE);
                        }
                    });
        } catch (Throwable t) {
            L.e("hook buildSizeAndTimeInfo failed", t);
        }
    }

    private static void applyCounts(List<?> list) throws Exception {
        int pluralId = Class.forName("com.android.fileexplorer.R$plurals", true, cl)
                .getField("file_count").getInt(null);
        Class<?> resUtil = Class.forName("com.android.fileexplorer.util.ResUtil", true, cl);
        java.lang.reflect.Method quantity = resUtil.getMethod("getQuantityString", int.class, int.class);
        quantity.setAccessible(true);

        for (Object item : list) {
            String path = Reflect.getString(item, "filePath");
            if (!Bridge.isVirtual(path)) {
                continue;
            }
            if (!Reflect.getBool(item, "isDirectory", false)) {
                continue;
            }
            int count = Bridge.knownCount(Bridge.trimSlash(path));
            if (count < 0) {
                continue;
            }
            Reflect.set(item, "count", count);
            Object info = Reflect.get(item, "info");
            if (info != null) {
                Reflect.set(info, "count", count);
            }
            String text = (String) quantity.invoke(null, pluralId, count);
            Reflect.set(item, "size", text);
        }
    }

    /** Bridges the app's progress dialog: it already counts bytes and exposes a cancel flag. */
    private static Bridge.Progress progressOf(final Object iface) {
        if (iface == null) {
            return null;
        }
        return new Bridge.Progress() {
            @Override
            public void add(long bytes) {
                Reflect.call(iface, "increaseProgressBy", new Class[]{long.class}, new Object[]{bytes});
            }

            @Override
            public boolean cancelled() {
                Object v = Reflect.call(iface, "isProgressCancelled");
                return v instanceof Boolean && (Boolean) v;
            }
        };
    }

    /**
     * 应用判断“目标空间够不够”用的是 new File(目标目录).getUsableSpace()，
     * 虚拟挂载点并不是真实存在的本地目录，取到的可用空间恒为 0，
     * 于是任何往网盘复制/解压的动作都会弹“存储空间不足”。这里对虚拟路径直接放行。
     */
    private static void hookVolumeSpace() {
        try {
            Class<?> helper = Class.forName("com.android.fileexplorer.model.StorageHelper", true, cl);

            XposedHelpers.findAndHookMethod(helper, "destHasEnoughSpace", String.class, String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            Object dest = param.args[1];
                            L.i("space check dest=" + dest + " virtual=" + Bridge.isVirtual((String) dest));
                            if (dest instanceof String && Bridge.isVirtual((String) dest)) {
                                param.setResult(Boolean.TRUE);
                            }
                        }
                    });

            XposedHelpers.findAndHookMethod(helper, "destVolumeFreeSpace", String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            Object p = param.args[0];
                            if (p instanceof String && Bridge.isVirtual((String) p)) {
                                L.i("space: free space of virtual dir treated as 1TB");
                                param.setResult(1024L * 1024 * 1024 * 1024);
                            }
                        }
                    });

            XposedHelpers.findAndHookMethod(helper, "destVolumeBlockSize", String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            Object p = param.args[0];
                            if (p instanceof String && Bridge.isVirtual((String) p)) {
                                param.setResult(4096L);
                            }
                        }
                    });
            L.i("volume space hooks installed");
        } catch (Throwable t) {
            L.e("hook volume space failed", t);
        }
    }

    /**
     * 复制/移动的总调度：应用按 FileInfo.fileType 判断两端存储类型，
     * 我们挂载的目录常常被当成“本地卷”(0)，于是走“下载到目标路径”的分支，
     * 而那个目标路径其实在网盘上，本地当然打不开（open failed: ENOENT）。
     * 这里只要有一端是虚拟路径就整体接管。
     */
    private static void hookCopyOrMoveFile() {
        try {
            Class<?> fileInfoCls = XposedHelpers.findClass(
                    "com.android.fileexplorer.model.FileInfo", cl);
            Class<?> params = XposedHelpers.findClass(
                    "com.android.fileexplorer.filemanager.FileTransferParams", cl);
            XposedHelpers.findAndHookMethod("com.android.fileexplorer.filemanager.FileOperationManager", cl,
                    "doCopyOrMoveFile", fileInfoCls, fileInfoCls,
                    boolean.class, boolean.class, params, boolean.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            Object s = param.args[0];
                            Object d = param.args[1];
                            if (s == null || d == null) {
                                return;
                            }
                            String sPath = Reflect.getString(s, "filePath");
                            String dDir = Reflect.getString(d, "filePath");
                            if (sPath == null || dDir == null) {
                                return;
                            }
                            String vs = Bridge.canonical(sPath);
                            String vd = Bridge.canonical(dDir);
                            if (!Bridge.isVirtual(vs) && !Bridge.isVirtual(vd)) {
                                return;
                            }
                            boolean move = Boolean.TRUE.equals(param.args[3]);
                            String name = Reflect.getString(s, "fileName");
                            if (name == null || name.isEmpty()) {
                                name = vs.substring(vs.lastIndexOf('/') + 1);
                            }
                            try {
                                transferEntry(vs, vd, name, move);
                                L.i("op " + (move ? "move " : "copy ") + vs + " -> " + vd + "/" + name);
                                param.setResult(Integer.valueOf(0));
                            } catch (Throwable t) {
                                L.e("op " + vs + " -> " + vd + " failed", t);
                                toast((move ? "移动失败：" : "复制失败：") + shortMsg(t));
                                param.setResult(Integer.valueOf(4));
                            }
                        }
                    });
            L.i("copy/move dispatcher hook installed");
        } catch (Throwable t) {
            L.e("hook copy/move dispatcher failed", t);
        }
    }

    /** 统一的搬运实现：虚拟↔虚拟、虚拟→本地、本地→虚拟。 */
    private static void transferEntry(String vs, String vd, String name, boolean move) throws Exception {
        boolean sV = Bridge.isVirtual(vs);
        boolean dV = Bridge.isVirtual(vd);
        if (sV && dV) {
            Account a = Bridge.accountFor(vs);
            String srcName = vs.substring(vs.lastIndexOf('/') + 1);
            if (a != null && sameAccount(vs, vd)) {
                String relFrom = Bridge.remotePath(vs, a);
                String relTo = Bridge.remotePath(Bridge.trimSlash(vd) + "/" + name, a);
                if (move) {
                    Bridge.fs(a).rename(relFrom, relTo);
                } else if (!Bridge.fs(a).copyServerSide(relFrom, relTo)) {
                    Bridge.copy(vs, vd);
                    if (!name.equals(srcName)) {
                        Bridge.rename(vd + "/" + srcName, name);
                    }
                }
                return;
            }
            Bridge.copy(vs, vd);
            if (!name.equals(srcName)) {
                Bridge.rename(vd + "/" + srcName, name);
            }
            if (move) {
                Bridge.delete(vs, false);
            }
            return;
        }
        if (sV) {
            Bridge.download(vs, new java.io.File(vd));
            return;
        }
        Bridge.upload(new java.io.File(vs), vd);
        if (!name.equals(new java.io.File(vs).getName())) {
            Bridge.rename(vd + "/" + new java.io.File(vs).getName(), name);
        }
        if (move) {
            //noinspection ResultOfMethodCallIgnored
            new java.io.File(vs).delete();
        }
    }

    /**
     * 复制/粘贴的整体入口：应用会先在目标位置 mkdirs / 开 FileOutputStream，
     * 目标在虚拟挂载点上时这些都注定失败（提示“目录创建失败”）。
     * 在入口处直接接管，交给 Bridge.upload 处理（支持目录递归）。
     */
    private static void hookLocalCopyFile() {
        try {
            Class<?> opIface = XposedHelpers.findClass(
                    "com.android.fileexplorer.listener.base.IBaseActivityOpInterface", cl);
            Class<?> params = XposedHelpers.findClass(
                    "com.android.fileexplorer.filemanager.FileTransferParams", cl);
            XposedHelpers.findAndHookMethod(
                    "com.android.fileexplorer.filemanager.LocalFileOperationUtils", cl, "copyFile",
                    opIface, String.class, java.io.File.class, boolean.class, boolean.class,
                    params, boolean.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            String srcPath = (String) param.args[1];
                            Object dstObj = param.args[2];
                            if (!(dstObj instanceof java.io.File) || srcPath == null) {
                                return;
                            }
                            java.io.File dst = (java.io.File) dstObj;
                            String vdst = Bridge.canonical(dst.getPath());
                            int cut = vdst.lastIndexOf('/');
                            String vparent = cut <= 0 ? vdst : vdst.substring(0, cut);
                            if (!Bridge.isVirtual(vparent) || !Bridge.isVirtual(vdst)) {
                                return;
                            }
                            boolean move = Boolean.TRUE.equals(param.args[4]);
                            java.io.File src = new java.io.File(srcPath);
                            String vsrc = Bridge.canonical(srcPath);
                            try {
                                if (Bridge.isVirtual(vsrc)) {
                                    // 云盘内部复制：交给 Bridge.copy，同账号时走服务器端 COPY
                                    Bridge.copy(Bridge.trimSlash(vsrc), vparent);
                                    if (move) {
                                        Bridge.delete(Bridge.trimSlash(vsrc), false);
                                    }
                                    L.i("file op " + (move ? "move" : "copy") + " " + vsrc + " -> " + vdst);
                                    param.setResult(Integer.valueOf(0));
                                    return;
                                }
                                Bridge.upload(src, vparent);
                                String uploaded = vparent + "/" + src.getName();
                                if (!src.getName().equals(dst.getName())) {
                                    Bridge.rename(uploaded, dst.getName());
                                }
                                if (move) {
                                    src.delete();
                                }
                                L.i("file op " + (move ? "move" : "copy") + " " + srcPath + " -> " + vdst);
                                param.setResult(Integer.valueOf(0));
                            } catch (Throwable t) {
                                L.e("file op " + srcPath + " -> " + vdst + " failed", t);
                                toast("复制失败：" + shortMsg(t));
                                param.setResult(Integer.valueOf(4));
                            }
                        }
                    });
            L.i("local copy hook installed");
        } catch (Throwable t) {
            L.e("hook local copy failed", t);
        }
    }

    /**
     * “安全访问”选择器的返回结果：应用对网盘项（fileType==3）直接 Uri.parse(filePath)，
     * 得到一个没有 scheme 的 URI，第三方拿到后根本打不开。这里改成真正的 document URI，
     * 并把读权限授予调用方；真正的读取走 hook 过的 openDocument。
     */
    private static void hookPickResult() {
        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.fileexplorer.filemanager.FileOperationManager", cl,
                    "onPickFiles", List.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            List<?> picked = (List<?>) param.args[0];
                            if (picked == null || picked.isEmpty()) {
                                return;
                            }
                            boolean anyVirtual = false;
                            for (Object o : picked) {
                                String raw = Reflect.getString(o, "filePath");
                                if (raw != null && Bridge.isVirtual(Bridge.canonical(raw))) {
                                    anyVirtual = true;
                                    break;
                                }
                            }
                            if (!anyVirtual) {
                                return;
                            }
                            try {
                                Object ref = Reflect.get(param.thisObject, "mRef");
                                Object op = ref == null ? null : Reflect.call(ref, "get");
                                if (op == null) {
                                    return;
                                }
                                Object actObj = Reflect.call(op, "getRealActivity");
                                if (!(actObj instanceof Activity)) {
                                    return;
                                }
                                Activity activity = (Activity) actObj;
                                ArrayList<Uri> uris = new ArrayList<Uri>();
                                android.content.ClipData clip = null;
                                android.content.ContentResolver cr = activity.getContentResolver();
                                for (Object o : picked) {
                                    String raw = Reflect.getString(o, "filePath");
                                    if (raw == null) {
                                        continue;
                                    }
                                    String p = Bridge.canonical(raw);
                                    if (!Bridge.isVirtual(p)) {
                                        continue;
                                    }
                                    try {
                                        Object sz = Reflect.get(o, "fileSize");
                                        if (sz instanceof Long) {
                                            Bridge.rememberSize(p, ((Long) sz).longValue());
                                        } else if (sz instanceof Number) {
                                            Bridge.rememberSize(p, ((Number) sz).longValue());
                                        }
                                    } catch (Throwable ignore) {
                                    }
                                    Uri u = android.provider.DocumentsContract.buildDocumentUri(
                                            "com.android.fileexplorer.documents", "primary:" + p);
                                    uris.add(u);
                                    if (clip == null) {
                                        clip = android.content.ClipData.newUri(cr, "eta", u);
                                    } else {
                                        clip.addItem(new android.content.ClipData.Item(u));
                                    }
                                }
                                if (uris.isEmpty()) {
                                    return;
                                }
                                Intent result = new Intent();
                                result.setClipData(clip);
                                result.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
                                result.setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                                result.addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                                String caller = null;
                                try {
                                    Object c = Reflect.call(activity, "getCallingPackage");
                                    caller = c instanceof String ? (String) c : null;
                                } catch (Throwable ignore) {
                                }
                                if (caller != null && !caller.isEmpty()) {
                                    for (Uri u : uris) {
                                        try {
                                            activity.grantUriPermission(caller, u,
                                                    Intent.FLAG_GRANT_READ_URI_PERMISSION);
                                        } catch (Throwable t) {
                                            L.e("grant uri to " + caller + " failed", t);
                                        }
                                    }
                                }
                                activity.setResult(Activity.RESULT_OK, result);
                                activity.finish();
                                L.i("pick result uri " + uris);
                                param.setResult(null);
                            } catch (Throwable t) {
                                L.e("build pick result failed", t);
                            }
                        }
                    });
            L.i("pick result hook installed");
        } catch (Throwable t) {
            L.e("hook pick result failed", t);
        }
    }

    /**
     * 第三方应用通过“安全访问”(SAF) 拿到文件时，最终是文件管理的 DocumentsProvider 负责
     * 打开文件。provider 只认本地 File，网盘路径在本地不存在，所以选择成功后对方拿到的是
     * 一个打不开的 URI。这里把 provider 的两处接上模块的远程读。
     */
    private static void hookDocumentsProvider() {
        try {
            Class<?> prov = XposedHelpers.findClass(
                    "com.android.fileexplorer.provider.FileExplorerDocumentsProvider", cl);

            XposedHelpers.findAndHookMethod(prov, "openDocument", String.class, String.class,
                    android.os.CancellationSignal.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            String docId = (String) param.args[0];
                            String mode = (String) param.args[1];
                            String path = docPath(docId);
                            if (path == null || !Bridge.isVirtual(path)) {
                                return;
                            }
                            if (mode != null && mode.startsWith("w")) {
                                param.setThrowable(new java.io.FileNotFoundException("只读挂载"));
                                return;
                            }
                            final String vpath = Bridge.canonical(path);
                            try {
                                long known = Bridge.knownSize(vpath);
                                if (known <= 0) {
                                    java.io.File cachedNow = Bridge.cacheTarget(vpath);
                                    if (cachedNow.exists() && cachedNow.length() > 0) {
                                        known = cachedNow.length();
                                    }
                                }
                                if (known <= 0) {
                                    known = Bridge.statSizeSafe(vpath);
                                }
                                if (known > 0 && known <= Config.safCacheLimitBytes()) {
                                    // 小文件：落成一份缓存，交出去的是普通文件 fd，
                                    // 对方能拿到正确的大小、也能随机读。
                                    java.io.File cache = Bridge.cacheTarget(vpath);
                                    if (!cache.exists() || cache.length() != known) {
                                        java.io.InputStream in = Bridge.openStream(vpath);
                                        try {
                                            java.io.FileOutputStream out = new java.io.FileOutputStream(cache);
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
                                    param.setResult(android.os.ParcelFileDescriptor.open(cache,
                                            android.os.ParcelFileDescriptor.MODE_READ_ONLY));
                                    L.i("saf open file " + vpath + " " + cache.length() + "B");
                                    return;
                                }
                                if (known > 0 && Config.safProxy()) {
                                    android.os.ParcelFileDescriptor proxy =
                                            openProxyFile(param.thisObject, vpath, known);
                                    if (proxy != null) {
                                        param.setResult(proxy);
                                        L.i("saf open proxy " + vpath + " " + known + "B");
                                        return;
                                    }
                                }
                                final android.os.ParcelFileDescriptor[] pipe =
                                        android.os.ParcelFileDescriptor.createPipe();
                                Thread t = new Thread(new Runnable() {
                                    @Override
                                    public void run() {
                                        java.io.InputStream in = null;
                                        java.io.OutputStream out = null;
                                        try {
                                            in = Bridge.openStream(vpath);
                                            out = new android.os.ParcelFileDescriptor
                                                    .AutoCloseOutputStream(pipe[1]);
                                            byte[] buf = new byte[64 * 1024];
                                            int n;
                                            long total = 0;
                                            while ((n = in.read(buf)) > 0) {
                                                out.write(buf, 0, n);
                                                total += n;
                                            }
                                            out.flush();
                                            L.i("saf stream done " + vpath + " " + total + "B");
                                        } catch (Throwable e) {
                                            L.e("saf stream failed " + vpath + " ["
                                                    + e.getClass().getName() + ": " + e.getMessage() + "]", e);
                                        } finally {
                                            try {
                                                if (in != null) in.close();
                                            } catch (Throwable ignore) {
                                            }
                                            try {
                                                if (out != null) out.close();
                                            } catch (Throwable ignore) {
                                            }
                                            try {
                                                pipe[1].close();
                                            } catch (Throwable ignore) {
                                            }
                                        }
                                    }
                                }, "fmnet-saf");
                                t.setDaemon(true);
                                t.start();
                                param.setResult(pipe[0]);
                                L.i("saf open " + vpath);
                            } catch (Throwable e) {
                                L.e("saf open failed " + vpath, e);
                                param.setThrowable(new java.io.FileNotFoundException(String.valueOf(e)));
                            }
                        }
                    });

            XposedHelpers.findAndHookMethod(prov, "queryDocument", String.class, String[].class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            String docId = (String) param.args[0];
                            String[] proj = (String[]) param.args[1];
                            String path = docPath(docId);
                            if (path == null || !Bridge.isVirtual(path)) {
                                return;
                            }
                            String vpath = Bridge.canonical(path);
                            if (proj == null) {
                                proj = new String[]{"document_id", "_display_name", "mime_type",
                                        "_size", "last_modified", "flags"};
                            }
                            String name = vpath.substring(vpath.lastIndexOf('/') + 1);
                            long size = Bridge.knownSize(vpath);
                            if (size <= 0) {
                                java.io.File cached = Bridge.cacheTarget(vpath);
                                if (cached.exists() && cached.length() > 0) {
                                    size = cached.length();
                                }
                            }
                            if (size <= 0) {
                                size = Bridge.statSizeSafe(vpath);
                            }
                            if (size < 0) {
                                size = 0;
                            }
                            android.database.MatrixCursor cursor =
                                    new android.database.MatrixCursor(proj, 1);
                            android.database.MatrixCursor.RowBuilder row = cursor.newRow();
                            for (String col : proj) {
                                if ("document_id".equals(col)) {
                                    row.add(docId);
                                } else if (col != null && col.toLowerCase(java.util.Locale.ROOT).endsWith("display_name")) {
                                    row.add(name);
                                } else if ("mime_type".equals(col)) {
                                    row.add(Bridge.mimeOf(name));
                                } else if ("_data".equals(col)) {
                                    row.add(vpath);
                                } else if (col != null && col.toLowerCase(java.util.Locale.ROOT).endsWith("size")) {
                                    row.add(Long.valueOf(size));
                                } else if ("last_modified".equals(col)) {
                                    row.add(Long.valueOf(0));
                                } else if ("flags".equals(col)) {
                                    row.add(Integer.valueOf(0));
                                } else {
                                    row.add(null);
                                }
                            }
                            param.setResult(cursor);
                            L.i("saf query " + vpath + " size=" + size);
                        }
                    });
            L.i("documents provider hooks installed");
        } catch (Throwable t) {
            L.e("hook documents provider failed", t);
        }
    }

    /**
     * 大文件用 StorageManager.openProxyFileDescriptor：系统给我们一个可以用任意 offset 读的 fd，
     * 每次读回调过来按 Range 拉远程数据。这样第三方既能拿正确大小，也能拖动进度条。
     */
    private static android.os.Handler PROXY_HANDLER;

    /** 代理 fd 的读回调不能跑在主线程（会触发 NetworkOnMainThreadException）。 */
    private static synchronized android.os.Handler proxyHandler() {
        if (PROXY_HANDLER == null) {
            android.os.HandlerThread t = new android.os.HandlerThread("fmnet-proxy");
            t.start();
            PROXY_HANDLER = new android.os.Handler(t.getLooper());
        }
        return PROXY_HANDLER;
    }

    private static android.os.ParcelFileDescriptor openProxyFile(Object provider, final String vpath,
                                                                 final long size) {
        try {
            if (!(provider instanceof android.content.ContentProvider)) {
                return null;
            }
            android.content.Context ctx =
                    ((android.content.ContentProvider) provider).getContext();
            if (ctx == null) {
                return null;
            }
            android.os.storage.StorageManager sm = (android.os.storage.StorageManager)
                    ctx.getSystemService(android.content.Context.STORAGE_SERVICE);
            if (sm == null) {
                return null;
            }
            final Bridge.SeqStream stream = Bridge.openSeq(vpath, size);
            final long t0 = System.currentTimeMillis();
            final long[] served = new long[1];
            android.os.ProxyFileDescriptorCallback cb = new android.os.ProxyFileDescriptorCallback() {
                @Override
                public long onGetSize() {
                    return size;
                }

                @Override
                public int onRead(long offset, int length, byte[] data) throws android.system.ErrnoException {
                    try {
                        int n = stream.read(offset, data, Math.min(length, data.length));
                        if (n > 0) {
                            served[0] += n;
                            if (served[0] / (16L * 1024 * 1024) != (served[0] - n) / (16L * 1024 * 1024)) {
                                long dt = Math.max(1, System.currentTimeMillis() - t0);
                                L.i("saf proxy " + (served[0] >> 20) + " MB / " + (size >> 20) + " MB, "
                                        + (served[0] * 1000 / dt / 1024) + " KB/s");
                            }
                        }
                        return n;
                    } catch (Throwable t) {
                        L.e("proxy read " + vpath + "@" + offset + " failed", t);
                        throw new android.system.ErrnoException("read", android.system.OsConstants.EIO);
                    }
                }

                @Override
                public int onWrite(long offset, int length, byte[] data)
                        throws android.system.ErrnoException {
                    throw new android.system.ErrnoException("write",
                            android.system.OsConstants.EBADF);
                }

                @Override
                public void onRelease() {
                    L.i("proxy release, served=" + served[0] + "B");
                    try {
                        stream.close();
                    } catch (Throwable ignored) {
                    }
                }
            };
            android.os.Handler handler = proxyHandler();
            try {
                java.lang.reflect.Method m = android.os.storage.StorageManager.class.getMethod(
                        "openProxyFileDescriptor", int.class,
                        android.os.ProxyFileDescriptorCallback.class, android.os.Handler.class);
                return (android.os.ParcelFileDescriptor) m.invoke(sm,
                        Integer.valueOf(android.os.ParcelFileDescriptor.MODE_READ_ONLY), cb, handler);
            } catch (NoSuchMethodException nsm) {
                java.lang.reflect.Method m = android.os.storage.StorageManager.class.getMethod(
                        "openProxyFileDescriptor",
                        android.os.ProxyFileDescriptorCallback.class, android.os.Handler.class);
                return (android.os.ParcelFileDescriptor) m.invoke(sm, cb, handler);
            }
        } catch (Throwable t) {
            L.e("open proxy fd failed", t);
            return null;
        }
    }

    private static String docPath(String docId) {
        if (docId == null) {
            return null;
        }
        int i = docId.indexOf(':');
        return i < 0 ? docId : docId.substring(i + 1);
    }

    /**
     * 应用把文件复制到目标时，最后是用 SingleFileTransferTask 直接开 FileOutputStream 写的。
     * 目标在我们虚拟挂载点上时这个本地流注定失败（路径在本地根本不存在），
     * 所以在这里截下来，走 Bridge.upload。
     */
    private static void hookSingleFileTransfer() {
        try {
            Class<?> cls = Class.forName(
                    "com.android.fileexplorer.filemanager.SingleFileTransferTask", true, cl);
            XposedHelpers.findAndHookMethod(cls, "call", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object sel = param.thisObject;
                    Object srcObj = Reflect.get(sel, "mSrcFile");
                    Object dstObj = Reflect.get(sel, "mDesFile");
                    if (!(srcObj instanceof java.io.File) || !(dstObj instanceof java.io.File)) {
                        return;
                    }
                    java.io.File src = (java.io.File) srcObj;
                    java.io.File dst = (java.io.File) dstObj;
                    String vdst = Bridge.canonical(dst.getPath());
                    if (!Bridge.isVirtual(vdst)) {
                        return;
                    }
                    boolean move = Reflect.getBool(sel, "mIsMove", false);
                    int cut = vdst.lastIndexOf('/');
                    String parent = cut <= 0 ? vdst : vdst.substring(0, cut);
                    try {
                        Bridge.upload(src, parent);
                        if (move) {
                            src.delete();
                        }
                        L.i("transfer " + (move ? "move" : "copy") + " " + src.getName() + " -> " + vdst);
                        param.setResult(Integer.valueOf(0));
                    } catch (Throwable t) {
                        L.e("transfer " + src.getName() + " failed", t);
                        param.setResult(Integer.valueOf(4));
                    }
                }
            });
            L.i("single file transfer hook installed");
        } catch (Throwable t) {
            L.e("hook single file transfer failed", t);
        }
    }

    /**
     * “复制到…”只有在应用认为“可选卷多于一个”时才显示设备选择器，
     * 而它算的是应用自己的卷列表（里面没有网盘）。
     * 这里直接把 handleSelectionResult 的“显示卷选择”标志改成 true，
     * 卷列表本身由 hookPickVolumes 注入。
     */
    private static void hookForceVolumePicker() {
        try {
            XposedHelpers.findAndHookMethod("com.android.fileexplorer.activity.FileActivity", cl,
                    "handleSelectionResult", android.content.Intent.class,
                    boolean.class, boolean.class, boolean.class, boolean.class, boolean.class,
                    boolean.class, boolean.class, boolean.class,
                    List.class, List.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (Boolean.FALSE.equals(param.args[1]) && !Config.accounts().isEmpty()) {
                                param.args[1] = Boolean.TRUE;
                                L.i("force volume picker for copy/move target");
                            }
                        }
                    });
        } catch (Throwable t) {
            L.e("hook force volume picker failed", t);
        }
    }

    /** 诊断：记录“存储空间不足”是从哪条调用链弹出来的。 */
    private static void hookSpaceDialog() {
        try {
            XposedHelpers.findAndHookMethod("com.android.fileexplorer.model.Util", cl,
                    "showSpaceNotEnoughDialog", android.app.Activity.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            L.i("space dialog from:\n"
                                    + android.util.Log.getStackTraceString(new Throwable()));
                        }
                    });
            L.i("space dialog probe installed");
        } catch (Throwable t) {
            L.e("hook space dialog failed", t);
        }
    }

    /**
     * “复制到…”面板只有在可选卷多于一个时才显示存储设备选择器。
     * 应用的卷列表由 StorageHelper.getMountVolumeList 生成，里面没有网盘，
     * 所以从某一卷里复制时面板只能停留在本地。这里把挂载点补进去。
     */
    private static void hookMountVolumeList() {
        try {
            Class<?> helper = Class.forName("com.android.fileexplorer.model.StorageHelper", true, cl);
            XposedHelpers.findAndHookMethod(helper, "getMountVolumeList", boolean.class,
                    new XC_MethodHook() {
                        @Override
                        @SuppressWarnings("unchecked")
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object result = param.getResult();
                            if (result instanceof List) {
                                injectVolumes((List<Object>) result);
                            }
                        }
                    });
        } catch (Throwable t) {
            L.e("hook mount volume list failed", t);
        }
    }

    private static void injectVolumes(List<Object> volumes) {
        try {
            for (Account a : Config.accounts()) {
                String mount = Bridge.mountPath(a);
                boolean present = false;
                for (Object v : volumes) {
                    if (mount.equals(Reflect.getString(v, "path"))) {
                        present = true;
                        break;
                    }
                }
                if (!present) {
                    volumes.add(storageInfoClass
                            .getDeclaredConstructor(String.class, String.class, String.class)
                            .newInstance(mount, a.name, "mounted"));
                    L.i("mount volume list += " + mount);
                }
            }
        } catch (Throwable t) {
            L.e("inject mount volumes failed", t);
        }
    }

    /** Makes the app's volume picker (copy/move destination) list our mounts too. */
    private static void hookPickVolumes() {
        try {
            XposedHelpers.findAndHookMethod("com.android.fileexplorer.activity.FileActivity",
                    cl, "switchStorageVolumeFragment",
                    boolean.class, boolean.class, boolean.class, boolean.class, boolean.class,
                    List.class, List.class, new XC_MethodHook() {
                        @Override
                        @SuppressWarnings("unchecked")
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                List<Object> volumes = (List<Object>) param.args[5];
                                if (volumes != null) {
                                    injectVolumes(volumes);
                                }
                            } catch (Throwable t) {
                                L.e("inject picker volumes failed", t);
                            }
                        }
                    });

            XposedHelpers.findAndHookMethod("com.android.fileexplorer.activity.FileActivity",
                    cl, "onVolumeClick", storageInfoClass, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            String path = Reflect.getString(param.args[0], "path");
                            if (!Bridge.isVirtual(path)) {
                                return;
                            }
                            Object intent = Reflect.call(param.thisObject, "getIntent");
                            if (intent != null) {
                                Reflect.call(intent, "putExtra",
                                        new Class[]{String.class, String.class},
                                        new Object[]{"current_directory", path});
                            }
                            L.i("picker volume click -> " + path);
                        }
                    });
        } catch (Throwable t) {
            L.e("hook pick volumes failed", t);
        }
    }

    /**
     * The volume picker paints every "//..." mount with the generic router icon and only writes
     * the capacity line when it has SD-card stats. Give our rows a proper icon and either the
     * official "Free: x | Total: y" text (RFC 4331 quota) or the mount type name.
     */
    private static void hookVolumeRows() {
        try {
            Class<?> holder = Class.forName(
                    "com.android.fileexplorer.adapter.recycle.viewholder.VHStorageVolumeView", true, cl);
            Class<?> volumeInfo = Class.forName(
                    "com.android.fileexplorer.model.StorageVolumeInfo", true, cl);
            XposedHelpers.findAndHookMethod(holder, "onBind", volumeInfo, int.class, boolean.class,
                    boolean.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Object sv = param.args[0];
                                Object si = Reflect.get(sv, "storageInfo");
                                String path = Reflect.getString(si, "path");
                                if (!Bridge.isVirtual(path)) {
                                    return;
                                }
                                Account a = Bridge.accountFor(path);
                                if (a == null) {
                                    return;
                                }
                                android.content.Context ctx = appContext();
                                if (ctx == null) {
                                    return;
                                }
                                Object icon = Reflect.get(param.thisObject, "mImage");
                                if (icon instanceof android.widget.ImageView) {
                                    ((android.widget.ImageView) icon)
                                            .setImageDrawable(volumeIcon(ctx, a.isWebDav()));
                                }
                                Object space = Reflect.get(param.thisObject, "mSpaceText");
                                if (space instanceof android.widget.TextView) {
                                    android.widget.TextView tv = (android.widget.TextView) space;
                                    long[] quota = Bridge.cachedQuota(a);
                                    if (quota != null && quota[1] > 0) {
                                        tv.setText(freeTotal(ctx, quota[0], quota[1]));
                                    } else {
                                        tv.setText(a.isWebDav() ? "WebDAV" : "SMB");
                                    }
                                    tv.setVisibility(android.view.View.VISIBLE);
                                }
                            } catch (Throwable t) {
                                L.e("style volume row failed", t);
                            }
                        }
                    });
        } catch (Throwable t) {
            L.e("hook volume rows failed", t);
        }
    }

    private static String freeTotal(android.content.Context ctx, long free, long total) {
        try {
            String freeText = formatSize(free);
            String totalText = formatSize(total);
            int id = ctx.getResources().getIdentifier("new_storage_info_detail", "string", TARGET);
            if (id != 0) {
                return ctx.getString(id, freeText, totalText);
            }
            return "Free: " + freeText + " | Total: " + totalText;
        } catch (Throwable t) {
            return "";
        }
    }

    private static String formatSize(long bytes) {
        try {
            Class<?> f = Class.forName("com.android.fileexplorer.util.MiuiFormatter", true, cl);
            Object s = Reflect.callStatic(f, "formatFileSize", new Class[]{long.class}, new Object[]{bytes});
            Object updated = Reflect.callStatic(f, "updateTextFormat",
                    new Class[]{String.class}, new Object[]{s});
            return updated instanceof String ? (String) updated : String.valueOf(s);
        } catch (Throwable t) {
            return String.valueOf(bytes);
        }
    }

    /** 40dp rounded square + white glyph, matching the file manager's storage icon style. */
    private static android.graphics.drawable.Drawable volumeIcon(android.content.Context ctx,
                                                                boolean globe) {
        float density = ctx.getResources().getDisplayMetrics().density;
        int px = Math.max(40, Math.round(40 * density));
        android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(px, px,
                android.graphics.Bitmap.Config.ARGB_8888);
        bmp.setDensity(ctx.getResources().getDisplayMetrics().densityDpi);
        android.graphics.Canvas c = new android.graphics.Canvas(bmp);
        c.scale(px / 40f, px / 40f);

        android.graphics.Paint bg = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        bg.setColor(0xFF3482FF);
        c.drawRoundRect(new android.graphics.RectF(0f, 0f, 40f, 40f), 10.67f, 10.67f, bg);

        android.graphics.Paint stroke = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        stroke.setStyle(android.graphics.Paint.Style.STROKE);
        stroke.setStrokeWidth(2.2f);
        stroke.setStrokeCap(android.graphics.Paint.Cap.ROUND);
        stroke.setStrokeJoin(android.graphics.Paint.Join.ROUND);
        stroke.setColor(0xFFFFFFFF);

        if (globe) {
            c.drawCircle(20f, 20f, 10.2f, stroke);
            c.drawLine(9.8f, 20f, 30.2f, 20f, stroke);
            c.drawOval(new android.graphics.RectF(14.8f, 9.8f, 25.2f, 30.2f), stroke);
        } else {
            android.graphics.RectF top = new android.graphics.RectF(10.2f, 9.6f, 29.8f, 18.4f);
            android.graphics.RectF bottom = new android.graphics.RectF(10.2f, 21.6f, 29.8f, 30.4f);
            c.drawRoundRect(top, 2.2f, 2.2f, stroke);
            c.drawRoundRect(bottom, 2.2f, 2.2f, stroke);
            android.graphics.Paint dot = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            dot.setColor(0xFFFFFFFF);
            c.drawCircle(14f, 14f, 1.05f, dot);
            c.drawCircle(14f, 26f, 1.05f, dot);
            c.drawLine(17.2f, 14f, 25.8f, 14f, stroke);
            c.drawLine(17.2f, 26f, 25.8f, 26f, stroke);
        }
        return new android.graphics.drawable.BitmapDrawable(ctx.getResources(), bmp);
    }

    private static final java.util.Map<Object, Long> LAST_REFRESH =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<Object, Long>());

    /**
     * The stock fragment only re-lists on pull-to-refresh or navigation. When the user comes back
     * from another app (e.g. after deleting something in the cloud web UI) the list is stale and
     * tapping a removed folder fails. Re-list the virtual directory whenever the page resumes.
     */
    private static void hookAutoRefresh() {
        try {
            Class<?> fragment = Class.forName("com.android.fileexplorer.fragment.FileFragment", true, cl);
            XposedHelpers.findAndHookMethod(fragment, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object frag = param.thisObject;
                    final String path = Reflect.getString(frag, "mExtraPath");
                    if (!Bridge.isVirtual(path)) {
                        return;
                    }
                    if (!Config.autoRefresh()) {
                        return; // default: keep the stock behaviour (enter dir / pull to refresh only)
                    }
                    Long last = LAST_REFRESH.get(frag);
                    long now = System.currentTimeMillis();
                    if (last != null && now - last < 1200) {
                        return;
                    }
                    LAST_REFRESH.put(frag, now);
                    MAIN.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                java.lang.reflect.Method load = null;
                                Class<?> c = frag.getClass();
                                while (c != null && load == null) {
                                    try {
                                        load = c.getDeclaredMethod("runLoadTask", String.class, int.class);
                                    } catch (NoSuchMethodException ignored) {
                                        c = c.getSuperclass();
                                    }
                                }
                                if (load == null) {
                                    throw new NoSuchMethodException("runLoadTask");
                                }
                                load.setAccessible(true);
                                load.invoke(frag, path, 0);
                                L.i("auto refresh on resume: " + path);
                            } catch (Throwable t) {
                                L.e("auto refresh failed", t);
                            }
                        }
                    }, 250);
                }
            });
        } catch (Throwable t) {
            L.e("hook auto refresh failed", t);
        }
    }

    // ------------------------------------------------------------ settings entry

    private static final String CAT_KEY = "fmnet_category";

    /**
     * 模块不再单独提供界面：所有设置都以原生 preference 的形式注入「文件管理 → 设置」，
     * 跟应用自己的设置项长在一起。顺手把 ICP 备案号藏掉——它本来就被我们挤到了
     * 「文件设置」下面，看着莫名其妙。
     */
    private static void hookSettingsEntry() {
        try {
            Class<?> frag = XposedHelpers.findClass(
                    "com.android.fileexplorer.activity.SettingActivity$MenuSettingsFragment", cl);
            XposedHelpers.findAndHookMethod(frag, "onCreate", android.os.Bundle.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                rebuildSettings(param.thisObject);
                            } catch (Throwable t) {
                                L.e("settings inject failed", t);
                            }
                        }
                    });
        } catch (Throwable t) {
            L.e("hook settings failed", t);
        }
    }

    /** 整块重建，账号增删改之后直接再调一次即可。 */
    private static void rebuildSettings(Object fragment) {
        Object screen = Reflect.call(fragment, "getPreferenceScreen");
        if (screen == null) {
            L.e("settings: preference screen is null");
            return;
        }
        final Activity act = (Activity) XposedHelpers.callMethod(fragment, "getActivity");
        if (act == null) {
            return;
        }

        try {
            Object icp = XposedHelpers.callMethod(screen, "findPreference", "use_customer_filing");
            if (icp != null) {
                XposedHelpers.callMethod(icp, "setVisible", false);
            }
        } catch (Throwable t) {
            L.e("hide icp failed", t);
        }

        Object old = XposedHelpers.callMethod(screen, "findPreference", CAT_KEY);
        if (old != null) {
            XposedHelpers.callMethod(screen, "removePreference", old);
        }

        Object cat = newInstance("androidx.preference.PreferenceCategory", act);
        setKey(cat, CAT_KEY);
        setText(cat, "setTitle", "网络存储设置");
        callMethod(cat, "setPersistent", false);
        // 先挂到屏幕上再往里塞子项：未 attach 的 PreferenceGroup 没有 PreferenceManager，
        // addPreference 会在内部同步块上抛 NPE。
        XposedHelpers.callMethod(screen, "addPreference", cat);

        List<Account> accounts = Config.accounts();
        for (final Account a : accounts) {
            Object p = newInstance("androidx.preference.Preference", act);
            setKey(p, "fmnet_acct_" + a.id);
            setText(p, "setTitle", a.name);
            String advText = advancedSummary(a);
            setText(p, "setSummary", (a.isWebDav() ? a.url : a.describe())
                    + (advText.isEmpty() ? "" : " · " + advText));
            XposedHelpers.callMethod(p, "setPersistent", false);
            setClick(p, new ClickAction() {
                @Override
                public void run() {
                    editAccount(act, fragment, a);
                }
            });
            XposedHelpers.callMethod(cat, "addPreference", p);
        }

        Object add = newInstance("androidx.preference.Preference", act);
        setKey(add, "fmnet_add");
        setText(add, "setTitle", "添加网盘");
        setText(add, "setSummary", accounts.isEmpty()
                ? "WebDAV 或 Samba（SMB2/3），添加后出现在首页存储列表"
                : "WebDAV 或 Samba（SMB2/3）");
        XposedHelpers.callMethod(add, "setPersistent", false);
        setClick(add, new ClickAction() {
            @Override
            public void run() {
                pickType(act, fragment);
            }
        });
        XposedHelpers.callMethod(cat, "addPreference", add);

        final Object refresh = newInstance("androidx.preference.CheckBoxPreference", act);
        setKey(refresh, "fmnet_auto_refresh");
        setText(refresh, "setTitle", "回到网盘目录时自动刷新");
        setText(refresh, "setSummary", "从其他应用切回来时重新列一次目录");
        XposedHelpers.callMethod(refresh, "setPersistent", false);
        XposedHelpers.callMethod(refresh, "setChecked", Config.autoRefresh());
        setChange(refresh, new ChangeAction() {
            @Override
            public boolean run(Object value) {
                Config.setAutoRefresh(Boolean.TRUE.equals(value));
                return true;
            }
        });
        XposedHelpers.callMethod(cat, "addPreference", refresh);

        final Object safProxy = newInstance("androidx.preference.CheckBoxPreference", act);
        setKey(safProxy, "fmnet_saf_proxy");
        setText(safProxy, "setTitle", "大文件按需读取");
        setText(safProxy, "setSummary", "「安全访问」打开 "
                + Cleanup.human(Config.safCacheLimitBytes())
                + " 以上的文件时边读边给，不占本地空间；关掉则先整份下载");
        XposedHelpers.callMethod(safProxy, "setPersistent", false);
        XposedHelpers.callMethod(safProxy, "setChecked", Config.safProxy());
        setChange(safProxy, new ChangeAction() {
            @Override
            public boolean run(Object value) {
                Config.setSafProxy(Boolean.TRUE.equals(value));
                return true;
            }
        });
        XposedHelpers.callMethod(cat, "addPreference", safProxy);

        final Object cacheLimit = newInstance("androidx.preference.Preference", act);
        setKey(cacheLimit, "fmnet_cache_limit");
        setText(cacheLimit, "setTitle", "缓存占用上限");
        setText(cacheLimit, "setSummary", cacheLimitSummary());
        XposedHelpers.callMethod(cacheLimit, "setPersistent", false);
        setClick(cacheLimit, new ClickAction() {
            @Override
            public void run() {
                pickCacheLimit(act, cacheLimit);
            }
        });
        XposedHelpers.callMethod(cat, "addPreference", cacheLimit);

        final Object clean = newInstance("androidx.preference.Preference", act);
        setKey(clean, "fmnet_cleanup");
        setText(clean, "setTitle", "清理缓存");
        setText(clean, "setSummary", Cleanup.describe());
        XposedHelpers.callMethod(clean, "setPersistent", false);
        setClick(clean, new ClickAction() {
            @Override
            public void run() {
                setText(clean, "setSummary", "正在清理…");
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        final String msg = Cleanup.run();
                        MAIN.post(new Runnable() {
                            @Override
                            public void run() {
                                toast(msg);
                                setText(clean, "setSummary", Cleanup.describe());
                                setText(cacheLimit, "setSummary", cacheLimitSummary());
                            }
                        });
                    }
                }).start();
            }
        });
        XposedHelpers.callMethod(cat, "addPreference", clean);

        Object logs = newInstance("androidx.preference.Preference", act);
        setKey(logs, "fmnet_logs");
        setText(logs, "setTitle", "运行日志");
        setText(logs, "setSummary", logSizeText() + "，点按查看最近记录");
        XposedHelpers.callMethod(logs, "setPersistent", false);
        setClick(logs, new ClickAction() {
            @Override
            public void run() {
                showLog(act);
            }
        });
        XposedHelpers.callMethod(cat, "addPreference", logs);

        Object dirRow = newInstance("androidx.preference.Preference", act);
        setKey(dirRow, "fmnet_dir");
        setText(dirRow, "setTitle", "配置与缓存目录");
        setText(dirRow, "setSummary", Config.dir().getAbsolutePath() + "，点按复制");
        XposedHelpers.callMethod(dirRow, "setPersistent", false);
        setClick(dirRow, new ClickAction() {
            @Override
            public void run() {
                copyText(act, Config.dir().getAbsolutePath());
            }
        });
        XposedHelpers.callMethod(cat, "addPreference", dirRow);

        // 放到「显示设置」和「云盘设置」之间：androidx 的顶层顺序由 order 决定，
        // 显式给这几项编号最稳（add/remove 会被按 order + title 重排）。
        arrangeOrders(screen);

        L.i("settings section injected, accounts=" + accounts.size());
    }

    // ------------------------------------------------------------ account dialogs

    private static void pickType(final Activity act, final Object fragment) {
        CharSequence[] items = new CharSequence[]{"WebDAV", "Samba（SMB2/3）"};
        Object builder = dialogBuilder(act);
        callMethod(builder, "setTitle", "添加网盘");
        callMethod(builder, "setItems", items, new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                editAccount(act, fragment, null, which == 0 ? Account.TYPE_WEBDAV : Account.TYPE_SMB);
            }
        });
        callMethod(builder, "show");
    }

    private static void editAccount(Activity act, Object fragment, Account existing) {
        editAccount(act, fragment, existing,
                existing == null ? Account.TYPE_WEBDAV : existing.type);
    }

    private static void editAccount(final Activity act, final Object fragment,
                                    final Account existing, String type) {
        final Account a = new Account();
        if (existing != null) {
            a.id = existing.id;
            a.domain = existing.domain;
            a.icon = existing.icon;
            a.readOnly = existing.readOnly;
            a.encrypt = existing.encrypt;
            a.smbVersion = existing.smbVersion;
            a.allowInsecureTls = existing.allowInsecureTls;
            a.syncRefresh = existing.syncRefresh;
        }
        a.type = type;
        final boolean webdav = a.isWebDav();

        int pad = dp(act, 24);
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, dp(act, 8), pad, 0);
        final EditText name = field(act, box, "名称", existing == null ? "" : existing.name);
        final EditText addr = field(act, box,
                webdav ? "地址，如 https://host/dav" : "主机[:端口]/共享名，如 192.168.1.5:445/share",
                existing == null ? "" : (webdav ? existing.url : smbHost(existing)));
        final EditText user = field(act, box, "用户名（可留空）", existing == null ? "" : existing.user);
        final EditText pass = field(act, box, "密码（可留空）", existing == null ? "" : existing.pass);
        pass.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        final EditText domain = webdav ? null
                : field(act, box, "域（可留空）", existing == null ? "" : existing.domain);

        final TextView adv = new TextView(act);
        adv.setTextSize(15);
        adv.setPadding(0, dp(act, 16), 0, 0);
        {
            String advText = advancedSummary(a);
            adv.setText("高级设置" + (advText.isEmpty() ? "" : "：" + advText) + "  ﹥");
        }
        adv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                advancedDialog(act, a, adv, name, addr, user, pass, domain);
            }
        });
        box.addView(adv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        Object builder = dialogBuilder(act);
        callMethod(builder, "setTitle", existing == null
                ? (webdav ? "添加 WebDAV" : "添加 Samba")
                : "编辑「" + existing.name + "」");
        callMethod(builder, "setView", box);
        callMethod(builder, "setPositiveButton", "保存", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                String address = addr.getText().toString().trim();
                if (address.isEmpty()) {
                    toast("地址不能为空");
                    return;
                }
                applyAccount(fragment, a, name.getText().toString().trim(),
                        address, user.getText().toString(), pass.getText().toString(),
                        domain == null ? "" : domain.getText().toString().trim(),
                        existing == null);
            }
        });
        callMethod(builder, "setNegativeButton", "取消", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
            }
        });
        if (existing != null) {
            callMethod(builder, "setNeutralButton", "删除", new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface dialog, int which) {
                    confirmDelete(fragment, existing);
                }
            });
        }
        callMethod(builder, "show");
    }

    private static void applyAccount(Object fragment, Account a, String name, String address,
                                     String user, String pass, String domain, boolean create) {
        a.name = name;
        a.domain = domain;
        parseAddress(a, address);
        a.user = user;
        a.pass = pass;
        if (a.name.isEmpty()) {
            a.name = a.isWebDav() ? a.url : a.describe();
        }
        if (a.id == null || a.id.isEmpty()) {
            a.id = "a" + Integer.toHexString((a.name + a.describe()).hashCode());
        }

        List<Account> list = new ArrayList<>(Config.accounts());
        boolean replaced = false;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id.equals(a.id)) {
                list.set(i, a);
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            list.add(a);
        }
        try {
            Config.save(list);
            toast(create ? "已添加「" + a.name + "」" : "已保存");
        } catch (Throwable t) {
            L.e("save account failed", t);
            toast("保存失败：" + shortMsg(t));
        }
        rebuildSettings(fragment);
    }

    private static void confirmDelete(final Object fragment, final Account a) {
        Activity act = (Activity) XposedHelpers.callMethod(fragment, "getActivity");
        if (act == null) {
            return;
        }
        Object builder = dialogBuilder(act);
        callMethod(builder, "setTitle", "删除账号");
        callMethod(builder, "setMessage", "确定删除「" + a.name + "」吗？");
        callMethod(builder, "setPositiveButton", "删除", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                deleteAccount(fragment, a.id);
            }
        });
        callMethod(builder, "setNegativeButton", "取消", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
            }
        });
        callMethod(builder, "show");
    }

    private static void deleteAccount(Object fragment, String id) {
        List<Account> list = new ArrayList<>(Config.accounts());
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id.equals(id)) {
                list.remove(i);
                break;
            }
        }
        try {
            Config.save(list);
            toast("已删除");
        } catch (Throwable t) {
            L.e("delete account failed", t);
            toast("删除失败：" + shortMsg(t));
        }
        rebuildSettings(fragment);
    }

    /** 二级「高级设置」：只读、SMB3 加密 / 仅 SMB2、自签证书、OpenList 同步刷新，外加测试连接。 */
    private static void advancedDialog(final Activity act, final Account a, final TextView row,
                                       final EditText nameField, final EditText addrField,
                                       final EditText userField, final EditText passField,
                                       final EditText domainField) {
        int pad = dp(act, 24);
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, dp(act, 8), pad, dp(act, 4));

        final CheckBox readOnly = checkbox(act, box,
                "只读挂载", "拒绝删除、重命名、粘贴等写入操作", a.readOnly);
        final CheckBox encrypt;
        final CheckBox smb3;
        final CheckBox insecure;
        final CheckBox sync;
        if (a.isWebDav()) {
            encrypt = null;
            smb3 = null;
            insecure = checkbox(act, box, "允许自签名证书",
                    "仅在你信任该服务器时打开", a.allowInsecureTls);
            sync = checkbox(act, box, "OpenList 同步刷新",
                    "进目录前让 OpenList 重拉一次目录缓存；非 OpenList 自动忽略", a.syncRefresh);
        } else {
            insecure = null;
            sync = null;
            encrypt = checkbox(act, box, "强制 SMB3 加密",
                    "服务器要求 smb encrypt = required 时打开", a.encrypt);
            smb3 = checkbox(act, box, "允许 SMB3",
                    "关掉则只协商 SMB2", !"2".equals(a.smbVersion));
        }

        final TextView result = new TextView(act);
        result.setTextSize(13);
        result.setPadding(0, dp(act, 14), 0, 0);
        box.addView(result, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView test = new TextView(act);
        test.setText("测试连接");
        test.setTextSize(15);
        test.setTextColor(0xFF3482FF);
        test.setPadding(0, dp(act, 14), 0, 0);
        box.addView(test, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        test.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyAdvanced(a, readOnly, encrypt, smb3, insecure, sync);
                result.setText("正在连接…");
                final Account probe = probeAccount(a, nameField, addrField,
                        userField, passField, domainField);
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        String msg;
                        try {
                            RemoteFs fs = probe.isWebDav() ? new WebDavFs(probe) : new SmbFs(probe);
                            long t0 = System.currentTimeMillis();
                            int n = fs.list("").size();
                            fs.close();
                            msg = "连接成功：" + n + " 项，" + (System.currentTimeMillis() - t0) + " ms";
                        } catch (Throwable t) {
                            msg = "连接失败：" + shortMsg(t);
                        }
                        final String out = msg;
                        MAIN.post(new Runnable() {
                            @Override
                            public void run() {
                                result.setText(out);
                            }
                        });
                    }
                }).start();
            }
        });

        TextView selfTest = new TextView(act);
        selfTest.setText("端到端写入自检");
        selfTest.setTextSize(15);
        selfTest.setTextColor(0xFF3482FF);
        selfTest.setPadding(0, dp(act, 12), 0, 0);
        box.addView(selfTest, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        selfTest.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyAdvanced(a, readOnly, encrypt, smb3, insecure, sync);
                if (a.readOnly) {
                    result.setText("只读挂载：写入已被拒绝，无需自检");
                    return;
                }
                result.setText("正在自检（建目录 / 上传 / 改名 / 复制 / 下载 / 删除）…");
                final Account probe = probeAccount(a, nameField, addrField,
                        userField, passField, domainField);
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        String msg;
                        try {
                            msg = SelfTest.INSTANCE.run(probe);
                        } catch (Throwable t) {
                            msg = "自检失败：" + shortMsg(t);
                        }
                        final String out = msg;
                        MAIN.post(new Runnable() {
                            @Override
                            public void run() {
                                result.setText(out);
                            }
                        });
                    }
                }).start();
            }
        });

        Object builder = dialogBuilder(act);
        callMethod(builder, "setTitle", "高级设置");
        callMethod(builder, "setView", box);
        callMethod(builder, "setPositiveButton", "完成", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                applyAdvanced(a, readOnly, encrypt, smb3, insecure, sync);
                String advText = advancedSummary(a);
                row.setText("高级设置" + (advText.isEmpty() ? "" : "：" + advText) + "  ﹥");
            }
        });
        callMethod(builder, "setNegativeButton", "取消", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
            }
        });
        callMethod(builder, "show");
    }

    private static void applyAdvanced(Account a, CheckBox readOnly, CheckBox encrypt,
                                      CheckBox smb3, CheckBox insecure, CheckBox sync) {
        a.readOnly = readOnly != null && readOnly.isChecked();
        if (a.isWebDav()) {
            if (insecure != null) {
                a.allowInsecureTls = insecure.isChecked();
            }
            if (sync != null) {
                a.syncRefresh = sync.isChecked();
            }
        } else {
            if (encrypt != null) {
                a.encrypt = encrypt.isChecked();
            }
            if (smb3 != null) {
                a.smbVersion = smb3.isChecked() ? "auto" : "2";
            }
        }
    }

    /** 账号行 / 高级入口上显示的一行摘要。 */
    private static String advancedSummary(Account a) {
        List<String> parts = new ArrayList<>();
        if (a.readOnly) {
            parts.add("只读");
        }
        if (a.isWebDav()) {
            if (a.allowInsecureTls) {
                parts.add("自签证书");
            }
            if (!a.syncRefresh) {
                parts.add("关同步刷新");
            }
        } else {
            parts.add("2".equals(a.smbVersion) ? "仅 SMB2" : "SMB2/3");
            if (a.encrypt) {
                parts.add("SMB3 加密");
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) {
                sb.append(" · ");
            }
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    private static CheckBox checkbox(Context ctx, LinearLayout box, String title,
                                     String summary, boolean checked) {
        CheckBox c = new CheckBox(ctx);
        c.setText(title);
        c.setTextSize(16);
        c.setChecked(checked);
        c.setPadding(0, dp(ctx, 6), 0, 0);
        box.addView(c, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        if (summary != null && !summary.isEmpty()) {
            TextView t = new TextView(ctx);
            t.setText(summary);
            t.setTextSize(13);
            t.setPadding(dp(ctx, 30), 0, 0, dp(ctx, 2));
            box.addView(t, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        }
        return c;
    }

    /** 用表单里当下的值拼一个一次性账号，供「测试连接 / 写入自检」使用。 */
    private static Account probeAccount(Account a, EditText nameField, EditText addrField,
                                        EditText userField, EditText passField,
                                        EditText domainField) {
        Account probe = new Account();
        probe.id = a.id;
        probe.type = a.type;
        probe.icon = a.icon;
        probe.name = nameField.getText().toString().trim();
        probe.user = userField.getText().toString();
        probe.pass = passField.getText().toString();
        probe.domain = domainField == null ? "" : domainField.getText().toString().trim();
        probe.readOnly = a.readOnly;
        probe.encrypt = a.encrypt;
        probe.smbVersion = a.smbVersion;
        probe.allowInsecureTls = a.allowInsecureTls;
        probe.syncRefresh = a.syncRefresh;
        try {
            parseAddress(probe, addrField.getText().toString().trim());
        } catch (Throwable ignored) {
            // leave the address empty; the attempt itself will report the problem
        }
        return probe;
    }

    private static String smbHost(Account a) {
        return a.host + (a.port == 445 ? "" : ":" + a.port) + (a.share.isEmpty() ? "" : "/" + a.share);
    }

    /** 把「url」或「主机[:端口]/共享名」拆进账号字段。 */
    private static void parseAddress(Account a, String address) {
        a.url = "";
        a.host = "";
        a.share = "";
        if (a.isWebDav()) {
            a.url = address;
            return;
        }
        String hostPart = address;
        String share = "";
        int slash = address.indexOf('/');
        if (slash > 0) {
            hostPart = address.substring(0, slash);
            share = address.substring(slash + 1);
        }
        int colon = hostPart.lastIndexOf(':');
        if (colon > 0) {
            a.port = parseInt(hostPart.substring(colon + 1), 445);
            a.host = hostPart.substring(0, colon);
        } else {
            a.port = 445;
            a.host = hostPart;
        }
        a.share = share;
        if (a.smbVersion == null || a.smbVersion.isEmpty()) {
            a.smbVersion = "auto";
        }
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    // ------------------------------------------------------------ log / misc

    private static String prettySize(long bytes) {
        if (bytes <= 0) {
            return "0 MB";
        }
        if (bytes >= 1024L * 1024L * 1024L) {
            return String.format(java.util.Locale.ROOT, "%.1f GB", bytes / 1073741824.0);
        }
        return String.format(java.util.Locale.ROOT, "%.0f MB", bytes / 1048576.0);
    }

    private static String logSizeText() {
        File f = Config.logFile();
        long len = f == null || !f.isFile() ? 0 : f.length();
        if (len <= 0) {
            return "暂无日志";
        }
        if (len < 1024) {
            return "当前 " + len + " B";
        }
        if (len < 1024 * 1024) {
            return String.format(java.util.Locale.ROOT, "当前 %.1f KB", len / 1024.0);
        }
        return String.format(java.util.Locale.ROOT, "当前 %.1f MB", len / 1048576.0);
    }

    private static void showLog(final Activity act) {
        final TextView tv = new TextView(act);
        tv.setTextSize(11);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        tv.setText(tail(Config.logFile(), 200));
        android.widget.ScrollView sv = new android.widget.ScrollView(act);
        int pad = dp(act, 16);
        sv.setPadding(pad, dp(act, 8), pad, 0);
        sv.addView(tv);
        Object builder = dialogBuilder(act);
        callMethod(builder, "setTitle", "运行日志");
        callMethod(builder, "setView", sv);
        callMethod(builder, "setPositiveButton", "关闭", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
            }
        });
        callMethod(builder, "show");
    }

    private static String tail(File f, int maxLines) {
        if (f == null || !f.isFile()) {
            return "（还没有日志；打开一次文件管理里的网盘就会开始记录）";
        }
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            long len = raf.length();
            long start = Math.max(0, len - 96 * 1024);
            raf.seek(start);
            byte[] buf = new byte[(int) (len - start)];
            raf.readFully(buf);
            String[] lines = new String(buf, java.nio.charset.StandardCharsets.UTF_8).split("\n");
            int from = Math.max(0, lines.length - maxLines);
            StringBuilder sb = new StringBuilder();
            for (int i = from; i < lines.length; i++) {
                sb.append(lines[i]).append('\n');
            }
            return sb.toString();
        } catch (Throwable t) {
            return "读取日志失败：" + t;
        }
    }

    /** 顶层顺序：文件设置 → 加密设置 → 显示设置 → 网络存储设置 → 云盘设置 → 隐私 → 备案号。 */
    private static void arrangeOrders(Object screen) {
        String[] seq = {"file_parse_setting", "encrypt_setting", "display_setting", CAT_KEY,
                "cloud_drive_settings", null, "use_customer_filing"};
        try {
            int count = (Integer) XposedHelpers.callMethod(screen, "getPreferenceCount");
            for (int i = 0; i < count; i++) {
                Object p = XposedHelpers.callMethod(screen, "getPreference", i);
                Object keyObj = Reflect.call(p, "getKey");
                String key = keyObj == null ? null : keyObj.toString();
                int slot = -1;
                for (int k = 0; k < seq.length; k++) {
                    if (seq[k] == null ? key == null : seq[k].equals(key)) {
                        slot = k;
                        break;
                    }
                }
                if (slot >= 0) {
                    XposedHelpers.callMethod(p, "setOrder", slot);
                }
            }
            XposedHelpers.callMethod(screen, "notifyChanged");
            L.i("settings order arranged | order=" + orderOf(screen));
        } catch (Throwable t) {
            L.e("arrange settings orders failed", t);
        }
    }

    /** 调试用：把屏幕上顶层 preference 的 key 串起来。 */
    private static String orderOf(Object screen) {
        try {
            int count = (Integer) XposedHelpers.callMethod(screen, "getPreferenceCount");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < count; i++) {
                Object p = XposedHelpers.callMethod(screen, "getPreference", i);
                Object key = Reflect.call(p, "getKey");
                if (i > 0) {
                    sb.append(" | ");
                }
                sb.append(key);
            }
            return sb.toString();
        } catch (Throwable t) {
            return "?";
        }
    }

    /**
     * 把某个 preference 插到 anchorKey 前面（androidx 只暴露 add/remove，
     * 而所有 XML 项的 order 都是 0，addPreference 只会追加到末尾）。
     * 做法：把 anchor 及其后的项暂时摘下来，插入新项，再按原顺序放回。
     */
    private static void insertBeforePreference(Object screen, String anchorKey, Object item) {
        try {
            Object anchor = XposedHelpers.callMethod(screen, "findPreference", anchorKey);
            int count = (Integer) XposedHelpers.callMethod(screen, "getPreferenceCount");
            int idx = -1;
            if (anchor != null) {
                for (int i = 0; i < count; i++) {
                    if (XposedHelpers.callMethod(screen, "getPreference", i) == anchor) {
                        idx = i;
                        break;
                    }
                }
            }
            if (idx < 0) {
                XposedHelpers.callMethod(screen, "addPreference", item);
                return;
            }
            List<Object> tail = new ArrayList<>();
            for (int i = idx; i < count; i++) {
                tail.add(XposedHelpers.callMethod(screen, "getPreference", i));
            }
            int before = (Integer) XposedHelpers.callMethod(screen, "getPreferenceCount");
            int removed = 0;
            for (int i = tail.size() - 1; i >= 0; i--) {
                Object r = XposedHelpers.callMethod(screen, "removePreference", tail.get(i));
                if (Boolean.TRUE.equals(r)) {
                    removed++;
                }
            }
            int afterRemove = (Integer) XposedHelpers.callMethod(screen, "getPreferenceCount");
            L.i("insertBefore: count " + before + " -> " + afterRemove + ", removed=" + removed
                    + ", tail=" + tail.size());
            XposedHelpers.callMethod(screen, "addPreference", item);
            for (Object p : tail) {
                if (p != item) {
                    XposedHelpers.callMethod(screen, "addPreference", p);
                }
            }
            L.i("settings category inserted before " + anchorKey + " | order=" + orderOf(screen));
        } catch (Throwable t) {
            L.e("insert preference before " + anchorKey + " failed", t);
            try {
                XposedHelpers.callMethod(screen, "addPreference", item);
            } catch (Throwable ignored) {
            }
        }
    }

    private static String cacheLimitSummary() {
        long limit = Config.blockCacheLimitBytes();
        long used = BlockCache.used();
        return Cleanup.human(limit) + "（已用 " + Cleanup.human(used) + "，"
                + BlockCache.count() + " 个文件），点按调整";
    }

    private static void pickCacheLimit(final Activity act, final Object row) {
        CharSequence[] items = new CharSequence[]{
                "512 MB", "1 GB", "2 GB", "5 GB（默认）", "10 GB", "20 GB"};
        final long[] values = new long[]{512, 1024, 2048, 5120, 10240, 20480};
        Object builder = dialogBuilder(act);
        callMethod(builder, "setTitle", "缓存占用上限");
        callMethod(builder, "setItems", items, new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                if (which < 0 || which >= values.length) {
                    return;
                }
                Config.setBlockCacheMb(values[which]);
                setText(row, "setSummary", cacheLimitSummary());
                toast("缓存上限已设为 " + Cleanup.human(Config.blockCacheLimitBytes()));
            }
        });
        callMethod(builder, "show");
    }

    private static void copyText(Context ctx, String text) {
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("fmnet", text));
            toast("已复制：" + text);
        } catch (Throwable t) {
            L.e("copy path failed", t);
        }
    }

    // ------------------------------------------------------------ preference plumbing

    private interface ClickAction {
        void run();
    }

    private interface ChangeAction {
        boolean run(Object value);
    }

    private static Object newInstance(String className, Context ctx) {
        Class<?> c = XposedHelpers.findClass(className, cl);
        for (java.lang.reflect.Constructor<?> ctor : c.getConstructors()) {
            Class<?>[] types = ctor.getParameterTypes();
            if (types.length == 0 || !types[0].isInstance(ctx)) {
                continue;
            }
            Object[] args = new Object[types.length];
            args[0] = ctx;
            for (int i = 1; i < types.length; i++) {
                args[i] = types[i] == int.class ? (Object) Integer.valueOf(0) : null;
            }
            try {
                ctor.setAccessible(true);
                return ctor.newInstance(args);
            } catch (Throwable ignored) {
                // try the next overload
            }
        }
        throw new IllegalStateException("no (Context...) constructor on " + className);
    }

    private static void setKey(Object pref, String key) {
        XposedHelpers.callMethod(pref, "setKey", key);
    }

    private static void setText(Object pref, String setter, String text) {
        try {
            XposedHelpers.callMethod(pref, setter, text);
        } catch (Throwable t) {
            L.e("preference " + setter + " failed", t);
        }
    }

    /**
     * androidx.preference 在宿主里被 R8 改过名，监听接口按名字找不到，
     * 统一从 setter 的参数类型反推并做动态代理。
     */
    private static Class<?> proxyFor(Class<?> owner, String setter) {
        for (java.lang.reflect.Method m : owner.getMethods()) {
            if (setter.equals(m.getName()) && m.getParameterTypes().length == 1) {
                Class<?> p = m.getParameterTypes()[0];
                if (p.isInterface()) {
                    return p;
                }
            }
        }
        throw new IllegalStateException("no listener type for " + setter);
    }

    private static void setClick(Object pref, final ClickAction action) {
        try {
            Class<?> iface = proxyFor(pref.getClass(), "setOnPreferenceClickListener");
            Object proxy = java.lang.reflect.Proxy.newProxyInstance(cl, new Class<?>[]{iface},
                    new java.lang.reflect.InvocationHandler() {
                        @Override
                        public Object invoke(Object p, java.lang.reflect.Method m, Object[] args) {
                            if ("onPreferenceClick".equals(m.getName())) {
                                action.run();
                                return Boolean.TRUE;
                            }
                            return objectMethod(p, m, args, "fmnet-click");
                        }
                    });
            XposedHelpers.callMethod(pref, "setOnPreferenceClickListener", proxy);
        } catch (Throwable t) {
            L.e("set click listener failed", t);
        }
    }

    private static void setChange(Object pref, final ChangeAction action) {
        try {
            Class<?> iface = proxyFor(pref.getClass(), "setOnPreferenceChangeListener");
            Object proxy = java.lang.reflect.Proxy.newProxyInstance(cl, new Class<?>[]{iface},
                    new java.lang.reflect.InvocationHandler() {
                        @Override
                        public Object invoke(Object p, java.lang.reflect.Method m, Object[] args) {
                            if ("onPreferenceChange".equals(m.getName())) {
                                return action.run(args == null || args.length < 2 ? null : args[1]);
                            }
                            return objectMethod(p, m, args, "fmnet-change");
                        }
                    });
            XposedHelpers.callMethod(pref, "setOnPreferenceChangeListener", proxy);
        } catch (Throwable t) {
            L.e("set change listener failed", t);
        }
    }

    private static Object objectMethod(Object proxy, java.lang.reflect.Method m, Object[] args, String tag) {
        if ("hashCode".equals(m.getName())) {
            return System.identityHashCode(proxy);
        }
        if ("equals".equals(m.getName())) {
            return proxy == (args == null ? null : args[0]);
        }
        if ("toString".equals(m.getName())) {
            return tag;
        }
        return null;
    }

    // ------------------------------------------------------------ dialog helpers

    private static Object dialogBuilder(Activity act) {
        try {
            Class<?> b = XposedHelpers.findClass("miuix.appcompat.app.AlertDialog$Builder", cl);
            return XposedHelpers.newInstance(b, act);
        } catch (Throwable t) {
            L.e("miuix dialog builder unavailable, fallback", t);
            return new android.app.AlertDialog.Builder(act);
        }
    }

    private static Object callMethod(Object target, String name, Object... args) {
        try {
            return XposedHelpers.callMethod(target, name, args);
        } catch (Throwable t) {
            L.e("dialog call " + name + " failed", t);
            return null;
        }
    }

    private static int dp(Context ctx, int value) {
        return Math.round(value * ctx.getResources().getDisplayMetrics().density);
    }

    private static EditText field(Context ctx, LinearLayout box, String hint, String value) {
        EditText e = new EditText(ctx);
        e.setHint(hint);
        e.setSingleLine(true);
        e.setText(value == null ? "" : value);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(ctx, 10);
        box.addView(e, lp);
        return e;
    }

    // ------------------------------------------------------------ helpers

    private static void toast(final String msg) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(appContext(), msg, Toast.LENGTH_LONG).show();
                } catch (Throwable t) {
                    L.e("toast failed", t);
                }
            }
        });
    }

    private static Context appContext() {
        try {
            Class<?> app = Class.forName("com.android.fileexplorer.FileExplorerApplication", true, cl);
            return (Context) Reflect.callStatic(app, "getAppContext", new Class[0], new Object[0]);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String shortMsg(Throwable t) {
        String m = t.getMessage();
        return m == null || m.isEmpty() ? t.getClass().getSimpleName() : m;
    }
}
