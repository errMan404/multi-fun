package com.example.myapp.enginediag;

import android.os.Bundle;
import android.util.Log;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Isolate Settings.Secure/System android_id per virtual game space (0-4) using a
 * deterministic derivation from the host value so spaces never share one UDID
 * while remaining stable across restarts. Space 5 (Mkey) is left untouched.
 */
public final class SpaceDeviceId {
    private static final String GAME = "com.netease.mhxyhtb";
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static volatile String lastIsolated;

    private SpaceDeviceId() { }

    public static Object filterProviderCall(Method method, Object[] args, Object result) {
        if (method == null || !"call".equals(method.getName()) || args == null || !(result instanceof Bundle)) {
            return result;
        }
        if (!isAndroidIdQuery(args)) return result;
        int user = currentGameUser();
        if (user < 0) return result;
        Bundle bundle = (Bundle) result;
        String original = bundle.getString("value");
        if (original == null || original.isEmpty()) return result;
        // Guard against nested ContentProviderStub + SystemProviderStub double-wrapping.
        if (original.equals(lastIsolated)) return result;
        String isolated = deriveAndroidId(original, user);
        Bundle copy = new Bundle(bundle);
        copy.putString("value", isolated);
        if (lastIsolated == null) {
            lastIsolated = isolated;
            Log.i("SpaceDeviceId", "android_id user=" + user + " isolated=" + isolated);
        }
        return copy;
    }

    static boolean isAndroidIdQuery(Object[] args) {
        if (args == null) return false;
        for (int i = 0; i + 1 < args.length; i++) {
            Object method = args[i];
            Object key = args[i + 1];
            if (("GET_secure".equals(method) || "GET_system".equals(method)) && "android_id".equals(key)) {
                return true;
            }
        }
        return false;
    }

    static String deriveAndroidId(String hostId, int user) {
        if (hostId == null || hostId.isEmpty() || user < 0 || user > 4) {
            throw new IllegalArgumentException("Invalid android_id derivation inputs");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest((hostId + ":space-isolation:" + user).getBytes(StandardCharsets.UTF_8));
            char[] out = new char[16];
            for (int i = 0; i < 8; i++) {
                int v = hash[i] & 0xFF;
                out[i * 2] = HEX[v >>> 4];
                out[i * 2 + 1] = HEX[v & 0x0F];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private static int currentGameUser() {
        try {
            Class<?> thread = Class.forName("top.niunaijun.blackbox.app.BActivityThread");
            if (!GAME.equals(thread.getMethod("getAppPackageName").invoke(null))) return -1;
            int user = (Integer) thread.getMethod("getUserId").invoke(null);
            return (user >= 0 && user <= 4) ? user : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }
}
