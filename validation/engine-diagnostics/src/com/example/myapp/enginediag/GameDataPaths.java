package com.example.myapp.enginediag;

import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Rebase the engine's copied directory hint before any game code runs. */
public final class GameDataPaths {
    private static final String GAME = "com.netease.mhxyhtb";
    private static final String CACHE = "messiah_app_file_directory";

    private GameDataPaths() { }

    public static void prepare() {
        try {
            Class<?> thread = Class.forName("top.niunaijun.blackbox.app.BActivityThread");
            if (!GAME.equals(thread.getMethod("getAppPackageName").invoke(null))) return;
            int user = (Integer) thread.getMethod("getUserId").invoke(null);
            if (user < 0 || user > 4) return;
            Class<?> environment = Class.forName("top.niunaijun.blackbox.core.env.BEnvironment");
            File data = (File) environment.getMethod("getDataDir", String.class, int.class)
                .invoke(null, GAME, user);
            File apk = (File) environment.getMethod("getBaseApkDir", String.class)
                .invoke(null, GAME);
            boolean changed = repair(new File(data, "files"), apk);
            Log.i("SpaceDataPaths", "engine directory user=" + user + " repaired=" + changed);
        } catch (Exception error) {
            // Do not run with a known stale directory after an I/O failure.
            throw new IllegalStateException("无法检查游戏数据目录，请返回首页重试", error);
        }
    }

    /** Only this known path cache is changed; account files and resource bytes stay intact. */
    static boolean repair(File files) throws IOException {
        return repair(files, null);
    }

    static boolean repair(File files, File baseApk) throws IOException {
        files = files.getCanonicalFile();
        File cache = new File(files, CACHE);
        if (!cache.isFile()) return false;
        if (!cache.equals(cache.getCanonicalFile())) throw new IOException("Engine directory cache is a link");
        if (cache.length() > 4096) throw new IOException("Unexpected engine directory cache size");
        byte[] bytes = new byte[(int) cache.length()];
        try (FileInputStream in = new FileInputStream(cache)) {
            int offset = 0;
            while (offset < bytes.length) {
                int count = in.read(bytes, offset, bytes.length - offset);
                if (count < 0) throw new IOException("Engine directory cache changed while reading");
                offset += count;
            }
        }
        String old = new String(bytes, StandardCharsets.UTF_8);
        File pkg = files.getParentFile();
        if (pkg == null || !GAME.equals(pkg.getName())) return false;
        File user = pkg.getParentFile();
        if (user == null || !user.getName().matches("[0-4]")) return false;
        File users = user.getParentFile();
        if (users == null) return false;
        if (old.equals(files.getPath())) {
            // A space whose directory hint already points to itself (e.g. rebased before
            // tmpres preservation existed, or after an in-place APK upgrade) can still
            // hold stale extracted scripts older than the currently installed APK.
            if (isStaleExtractedCache(files, baseApk)) {
                preserveExtractedCache(files);
                return true;
            }
            return false;
        }
        boolean copied = false;
        for (int n = 0; n < 5; n++) {
            File source = new File(users, n + "/" + GAME + "/files");
            if (old.equals(source.getPath())) { copied = true; break; }
        }
        // Unknown formats or unrelated paths are left to the official engine.
        if (!copied) return false;
        // A cloned space can have already marked an APK upgrade complete while
        // the stale directory hint sent its cache cleanup to the source space.
        // Preserve this space's old extracted scripts and let the engine rebuild
        // them from its installed resource packs. Account/SDK data is unrelated.
        preserveExtractedCache(files);
        File temporary = File.createTempFile("engine-directory-", ".tmp", files);
        try {
            try (FileOutputStream out = new FileOutputStream(temporary)) {
                out.write(files.getPath().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            if (!temporary.renameTo(cache)) throw new IOException("Cannot replace engine directory cache");
        } finally { if (temporary.exists()) temporary.delete(); }
        return true;
    }

    private static boolean isStaleExtractedCache(File files, File baseApk) throws IOException {
        if (baseApk == null || !baseApk.isFile()) return false;
        long apkModified = baseApk.lastModified();
        if (apkModified <= 0L) return false;
        File extracted = new File(files, "tmpres");
        if (!extracted.exists()) return false;
        if (!extracted.isDirectory() || !extracted.equals(extracted.getCanonicalFile()))
            throw new IOException("Unexpected extracted-resource cache path");
        long newest = newestModified(extracted, 0);
        return newest > 0L && newest < apkModified;
    }

    private static long newestModified(File root, int depth) throws IOException {
        if (depth > 8) throw new IOException("Unexpected extracted-resource cache depth");
        if (!root.equals(root.getCanonicalFile()))
            throw new IOException("Unexpected link inside extracted-resource cache");
        long newest = root.lastModified();
        if (root.isDirectory()) {
            File[] children = root.listFiles();
            if (children == null) throw new IOException("Cannot inspect extracted-resource cache");
            for (File child : children) {
                long childModified = newestModified(child, depth + 1);
                if (childModified > newest) newest = childModified;
            }
        }
        return newest;
    }

    private static void preserveExtractedCache(File files) throws IOException {
        File extracted = new File(files, "tmpres");
        if (!extracted.exists()) return;
        if (!extracted.isDirectory() || !extracted.equals(extracted.getCanonicalFile()))
            throw new IOException("Unexpected extracted-resource cache path");
        File retained = new File(files, ".space-isolation-tmpres-" + UUID.randomUUID());
        if (!extracted.renameTo(retained)) throw new IOException("Cannot preserve extracted-resource cache");
    }
}
