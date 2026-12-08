package com.example.myapp.enginediag;

import java.lang.reflect.Method;

/** Translate a virtual app's own INTERNET-permission UID to its actual host.
 * Covers the game in users 0-4 and official Mkey in user 5: Android 16 WebView
 * asks through checkPermissionForDevice, which the upstream checkPermission
 * hook does not translate. The original system service still decides the result.
 */
public final class MkeyWebNetwork {
    private MkeyWebNetwork() { }
    public static void normalize(Method method, Object[] args) {
        if (method == null || args == null || args.length < 2) return;
        String name = method.getName();
        int permissionIndex, uidIndex;
        if ("checkUidPermission".equals(name)) {
            // IPermissionManager uses (uid, permission, deviceId); older
            // IPackageManager versions used (permission, uid).
            uidIndex = args[0] instanceof Integer ? 0 : 1;
            permissionIndex = uidIndex == 0 ? 1 : 0;
        } else if (("checkPermission".equals(name) || "checkPermissionForDevice".equals(name))
                && args.length >= 3) {
            permissionIndex = 0;
            uidIndex = 2;
        } else return;
        if (!"android.permission.INTERNET".equals(args[permissionIndex])
                || !(args[uidIndex] instanceof Integer)) return;
        try {
            Class<?> thread = Class.forName("top.niunaijun.blackbox.app.BActivityThread");
            // getUid() is -1 until this process is bound to a virtual app.
            int appUid = (Integer) thread.getMethod("getUid").invoke(null);
            if (appUid < 0) return;
            int user = (Integer) thread.getMethod("getUserId").invoke(null);
            Object app = thread.getMethod("getAppPackageName").invoke(null);
            boolean game = GameSpaceLauncher.GAME.equals(app) && user >= 0 && user <= 4;
            boolean mkey = "com.netease.mkey".equals(app) && user == 5;
            if (!game && !mkey) return;
            int requested = (Integer) args[uidIndex];
            int virtualUid = (Integer) thread.getMethod("getBUid").invoke(null);
            Class<?> core = Class.forName("top.niunaijun.blackbox.BlackBoxCore");
            int hostUid = (Integer) core.getMethod("getHostUid").invoke(null);
            MkeyWebDiagnostics.record("INTERNET query method=" + name + " uid=" + requested
                + " virtualUid=" + virtualUid + " appUid=" + appUid + " hostUid=" + hostUid);
            if (requested != hostUid && (requested == virtualUid || requested == appUid)) {
                args[uidIndex] = hostUid;
                MkeyWebDiagnostics.record("INTERNET self UID normalized for " + method.getName() + "; system result preserved");
            }
        } catch (Throwable ignored) { }
    }
}
