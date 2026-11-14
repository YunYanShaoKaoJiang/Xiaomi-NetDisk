package io.github.eta.fmnet;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import de.robv.android.xposed.XposedBridge;

public final class XposedInit implements IXposedHookLoadPackage {
    private static final String TARGET = "com.android.fileexplorer";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || !TARGET.equals(lpparam.packageName)) {
            return;
        }
        try {
            Hooks.install(lpparam.classLoader);
        } catch (Throwable t) {
            XposedBridge.log(t);
            L.e("install failed", t);
        }
    }
}
