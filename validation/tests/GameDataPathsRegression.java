package com.example.myapp.enginediag;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

public final class GameDataPathsRegression {
    private static final String GAME = "com.netease.mhxyhtb";
    private static File hint(File files) { return new File(files, "messiah_app_file_directory"); }
    private static void write(File file, String text) throws IOException {
        Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }
    private static String read(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        File root = new File(args[0]).getCanonicalFile();
        File[] spaces = new File[5];
        for (int n = 0; n < 5; n++) {
            spaces[n] = new File(root, n + "/" + GAME + "/files");
            if (!spaces[n].mkdirs()) throw new IOException("Cannot prepare test space");
            write(hint(spaces[n]), spaces[0].getPath());
            write(new File(spaces[n], "account-sentinel"), "independent-account-" + n);
            File extracted = new File(spaces[n], "tmpres");
            if (!extracted.mkdir()) throw new IOException("Cannot prepare cached scripts");
            write(new File(extracted, "old-script"), "old-extracted-script-" + n);
        }
        for (int n = 1; n < 5; n++) {
            check(GameDataPaths.repair(spaces[n]), "Copied directory must be rebased for space " + n);
            check(read(hint(spaces[n])).equals(spaces[n].getPath()), "Target must use its own directory");
            check(!GameDataPaths.repair(spaces[n]), "Repeated launch must leave a correct hint unchanged");
            check(read(new File(spaces[n], "account-sentinel")).equals("independent-account-" + n),
                "Account data must not be copied or rewritten");
            check(!new File(spaces[n], "tmpres").exists(), "Stale extracted scripts must not shadow current packs");
            File[] backups = spaces[n].listFiles((dir, name) -> name.startsWith(".space-isolation-tmpres-"));
            check(backups != null && backups.length == 1, "Old extracted scripts must be retained once");
            check(read(new File(backups[0], "old-script")).equals("old-extracted-script-" + n),
                "The retained scripts must remain recoverable");
            File regenerated = new File(spaces[n], "tmpres");
            if (!regenerated.mkdir()) throw new IOException("Cannot simulate regenerated scripts");
            write(new File(regenerated, "new-script"), "current-script");
            check(!GameDataPaths.repair(spaces[n]), "Corrected spaces must not be migrated again");
            check(read(new File(regenerated, "new-script")).equals("current-script"),
                "Later launches must preserve freshly rebuilt scripts");
        }
        check(read(hint(spaces[0])).equals(spaces[0].getPath()), "Source must remain unchanged");
        check(read(new File(spaces[0], "tmpres/old-script")).equals("old-extracted-script-0"),
            "Source cache must not be cleared when repairing a copied space");
        write(hint(spaces[1]), spaces[3].getPath());
        check(GameDataPaths.repair(spaces[1]), "Copies from a nonzero source must also be rebased");
        write(hint(spaces[1]), "/unrelated/host/data/user/0/" + GAME + "/files");
        check(!GameDataPaths.repair(spaces[1]), "Unrelated roots must not be rewritten");
        check(read(hint(spaces[1])).startsWith("/unrelated/"), "Unknown content must be preserved");
        Files.delete(hint(spaces[2]).toPath());
        check(!GameDataPaths.repair(spaces[2]) && !hint(spaces[2]).exists(), "Missing hint is engine-owned");
        byte[] oversized = new byte[4097];
        Files.write(hint(spaces[3]).toPath(), oversized);
        try { GameDataPaths.repair(spaces[3]); throw new AssertionError("Oversized hint must fail"); }
        catch (IOException expected) { }
        check(Arrays.equals(Files.readAllBytes(hint(spaces[3]).toPath()), oversized), "Failure must preserve data");
        Files.delete(hint(spaces[4]).toPath());
        Files.createSymbolicLink(hint(spaces[4]).toPath(), hint(spaces[0]).toPath());
        try { GameDataPaths.repair(spaces[4]); throw new AssertionError("Linked source must not be rewritten"); }
        catch (IOException expected) { }
        check(read(hint(spaces[0])).equals(spaces[0].getPath()), "Symlink rejection must preserve source");

        // Regression for a space whose directory hint was already rebased before tmpres
        // preservation existed (or after an in-place APK update), leaving tmpres older than base.apk.
        File apk = new File(root.getParentFile(), "base.apk");
        write(apk, "updated-apk");
        long apkTime = System.currentTimeMillis() - 60_000L;
        long staleTime = apkTime - 120_000L;
        long freshTime = apkTime + 30_000L;
        check(apk.setLastModified(apkTime), "Cannot set APK timestamp");

        File space2 = spaces[2];
        write(hint(space2), space2.getPath());
        File staleTmpres = new File(space2, "tmpres");
        File priorScript = new File(staleTmpres, "new-script");
        if (priorScript.exists()) Files.delete(priorScript.toPath());
        File staleNestedDir = new File(staleTmpres, "pkres/02");
        check(staleNestedDir.mkdirs(), "Cannot create stale nested tmpres");
        File staleNestedFile = new File(staleNestedDir, "4ABE71");
        write(staleNestedFile, "stale-2.6.3-script");
        check(staleNestedFile.setLastModified(staleTime), "Cannot set stale file mtime");
        check(staleNestedDir.setLastModified(staleTime), "Cannot set stale nested dir mtime");
        check(new File(staleTmpres, "pkres").setLastModified(staleTime), "Cannot set stale pkres mtime");
        check(staleTmpres.setLastModified(staleTime), "Cannot set stale tmpres mtime");

        check(GameDataPaths.repair(space2, apk), "Stale tmpres older than base.apk must be preserved");
        check(!staleTmpres.exists(), "Stale tmpres must be moved aside");
        check(read(hint(space2)).equals(space2.getPath()), "Correct hint must remain unchanged");
        check(read(new File(space2, "account-sentinel")).equals("independent-account-2"),
            "Account sentinel must stay intact when clearing stale tmpres");

        // Freshly rebuilt tmpres (even if top dir mtime is older, a newer nested script proves freshness)
        File freshTmpres = new File(space2, "tmpres");
        File freshNestedDir = new File(freshTmpres, "pkres/42");
        check(freshNestedDir.mkdirs(), "Cannot create fresh nested tmpres");
        File freshNestedFile = new File(freshNestedDir, "C4215D");
        write(freshNestedFile, "current-2.7.3-script");
        check(freshNestedFile.setLastModified(freshTime), "Cannot set fresh file mtime");
        check(freshTmpres.setLastModified(staleTime), "Cannot backdate top tmpres mtime");
        check(!GameDataPaths.repair(space2, apk), "Fresh nested script must prevent false stale detection");
        check(read(freshNestedFile).equals("current-2.7.3-script"), "Fresh tmpres must be preserved");

        // Unrelated hint must not touch tmpres even when older than base.apk
        File unrelatedSpace = spaces[1];
        write(hint(unrelatedSpace), "/unrelated/host/data/user/0/" + GAME + "/files");
        File unrelatedTmpres = new File(unrelatedSpace, "tmpres");
        if (!unrelatedTmpres.exists()) check(unrelatedTmpres.mkdir(), "Cannot create unrelated tmpres");
        File unrelatedFile = new File(unrelatedTmpres, "old");
        write(unrelatedFile, "keep-me");
        check(unrelatedFile.setLastModified(staleTime), "Cannot set unrelated file mtime");
        check(unrelatedTmpres.setLastModified(staleTime), "Cannot set unrelated dir mtime");
        check(!GameDataPaths.repair(unrelatedSpace, apk), "Unrelated hint must not clear tmpres");
        check(read(unrelatedFile).equals("keep-me"), "Unrelated tmpres must stay untouched");

        // Symlink inside tmpres must be rejected when checking staleness
        File linkSpace = spaces[0];
        File linkTmpres = new File(linkSpace, "tmpres");
        File linkTarget = new File(root.getParentFile(), "outside.txt");
        write(linkTarget, "outside");
        Files.createSymbolicLink(new File(linkTmpres, "bad-link").toPath(), linkTarget.toPath());
        try { GameDataPaths.repair(linkSpace, apk); throw new AssertionError("Symlink inside tmpres must fail"); }
        catch (IOException expected) { }
        check(read(linkTarget).equals("outside"), "Symlink failure must preserve outside target");

        // Verify per-space ANDROID_ID isolation is deterministic, distinct across spaces 0-4,
        // and recognizes Android 16 (5-arg) and legacy (4-arg) Settings provider calls.
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (int u = 0; u < 5; u++) {
            String derived = SpaceDeviceId.deriveAndroidId("d55872f62cd47035", u);
            check(derived.matches("[0-9a-f]{16}"), "Derived android_id must be 16 lowercase hex chars");
            check(!derived.equals("d55872f62cd47035"), "Derived android_id must differ from host ID");
            check(derived.equals(SpaceDeviceId.deriveAndroidId("d55872f62cd47035", u)), "Derived ID must be deterministic");
            check(ids.add(derived), "Spaces 0-4 must each receive a distinct android_id");
        }
        check(SpaceDeviceId.isAndroidIdQuery(new Object[]{new Object(), "settings", "GET_secure", "android_id", null}),
            "Must match API 31+ Settings.Secure.ANDROID_ID call");
        check(SpaceDeviceId.isAndroidIdQuery(new Object[]{"pkg", "GET_secure", "android_id", null}),
            "Must match legacy Settings.Secure.ANDROID_ID call");
        check(!SpaceDeviceId.isAndroidIdQuery(new Object[]{new Object(), "settings", "GET_secure", "default_input_method", null}),
            "Must ignore unrelated secure settings");

        // Verify SpaceCloneManager excludes account/role/device/stale caches while keeping game assets.
        check(SpaceCloneManager.shouldCopyGamePath("getDataDir", "files/tmpbase/res/pkscript1.wpk"), "Must keep game resource packs");
        check(SpaceCloneManager.shouldCopyGamePath("getDataDir", "files/tmpbase/font/hkyt.ttf"), "Must keep game fonts");
        check(!SpaceCloneManager.shouldCopyGamePath("getDataDir", "files/messiah_app_file_directory"), "Must exclude directory hint");
        check(!SpaceCloneManager.shouldCopyGamePath("getDataDir", "files/tmpres"), "Must exclude tmpres");
        check(!SpaceCloneManager.shouldCopyGamePath("getDataDir", "files/Index"), "Must exclude role Index");
        check(!SpaceCloneManager.shouldCopyGamePath("getDataDir", "files/47901326@567"), "Must exclude role files");
        check(!SpaceCloneManager.shouldCopyGamePath("getDataDir", "files/tmpbase/playerdb.db"), "Must exclude playerdb");
        check(!SpaceCloneManager.shouldCopyGamePath("getDataDir", "files/tmpbase/xy1.conf"), "Must exclude xy1.conf");
        check(!SpaceCloneManager.shouldCopyGamePath("getDataDir", "app_webview_0:com.netease.mhxyhtb:com.netease.mhxyhtb"),
            "Must exclude WebView storage");
        check(!SpaceCloneManager.shouldCopyGamePath("getDeDataDir", "shared_prefs/a.xml"), "Must exclude DE data");
        check(!SpaceCloneManager.shouldCopyGamePath("getExternalDataDir", "files/DeviceId.txt"), "Must exclude DeviceId.txt");
        check(!SpaceCloneManager.shouldCopyGamePath("getExternalDataDir", "files/mpay.pkg"), "Must exclude mpay.pkg");

        // Verify SpaceResourceSync incremental sync, obsolete cleanup, account/device preservation,
        // and selective Cocos2dxPrefsFile patch-version merge.
        File syncRoot = new File(root.getParentFile(), "sync-test");
        File srcData = new File(syncRoot, "0/" + GAME);
        File dstData = new File(syncRoot, "1/" + GAME);
        File srcRes = new File(srcData, "files/tmpbase/res");
        File dstRes = new File(dstData, "files/tmpbase/res");
        check(srcRes.mkdirs() && dstRes.mkdirs(), "Cannot create sync test dirs");
        check(new File(srcData, "files/Engine/Config").mkdirs(), "Cannot create Engine dir");
        check(new File(srcData, "shared_prefs").mkdirs() && new File(dstData, "shared_prefs").mkdirs(), "Cannot create prefs dirs");
        check(new File(srcData, "databases").mkdirs() && new File(dstData, "databases").mkdirs(), "Cannot create db dirs");

        // Source game assets + source account files (which must NOT leak)
        write(new File(srcRes, "pkscript1.wpk"), "new-pack-bytes-v2");
        write(new File(srcRes, "unchanged.wpk"), "same-big-pack");
        write(new File(srcData, "files/tmpbase/update.ini"), "Version = 3.0.642\n");
        write(new File(srcData, "files/Engine/Config/Graphics.bin"), "gfx-v2");
        write(new File(srcData, "files/Index"), "47901326|567\n");
        write(new File(srcData, "files/47901326@567"), "source-role");
        write(new File(srcData, "files/messiah_app_file_directory"), srcData.getPath() + "/files");
        write(new File(srcData, "files/tmpbase/xy1.conf"), "source-xy1");
        write(new File(srcData, "databases/mpay"), "source-account-db");
        write(new File(srcData, "shared_prefs/UNISDK DeviceUtils.xml"), "<map><string name=\"first_deviceId_cached\">src-uuid</string></map>");
        write(new File(srcData, "shared_prefs/Cocos2dxPrefsFile.xml"),
            "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n"
            + "  <string name=\"last_finish_patch_ver_key\">3.0.642</string>\n"
            + "  <string name=\"Branch\">test</string>\n"
            + "  <string name=\"login_uuid\">source-login-uuid</string>\n"
            + "  <string name=\"current_unisdk_urs\">source@163.com</string>\n"
            + "</map>\n");

        // Target existing big pack (same size + mtime -> must be skipped!), obsolete patch, old tmpres, and target account state
        File dstUnchanged = new File(dstRes, "unchanged.wpk");
        write(dstUnchanged, "same-big-pack");
        check(dstUnchanged.setLastModified(new File(srcRes, "unchanged.wpk").lastModified()), "Cannot align mtime");
        write(new File(dstRes, "obsolete.wpk"), "delete-me");
        File dstTmpres = new File(dstData, "files/tmpres");
        check(dstTmpres.mkdirs(), "Cannot create dst tmpres");
        write(new File(dstTmpres, "old.lua"), "old");
        write(new File(dstData, "files/Index"), "50018840|567\n");
        write(new File(dstData, "files/50018840@567"), "target-role");
        write(new File(dstData, "files/messiah_app_file_directory"), dstData.getPath() + "/files");
        write(new File(dstData, "files/tmpbase/xy1.conf"), "target-xy1");
        write(new File(dstData, "databases/mpay"), "target-account-db");
        write(new File(dstData, "shared_prefs/UNISDK DeviceUtils.xml"), "<map><string name=\"first_deviceId_cached\">dst-uuid</string></map>");
        write(new File(dstData, "shared_prefs/Cocos2dxPrefsFile.xml"),
            "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n"
            + "  <string name=\"last_finish_patch_ver_key\">1.0.88</string>\n"
            + "  <string name=\"Branch\">1</string>\n"
            + "  <string name=\"login_uuid\">target-login-uuid</string>\n"
            + "  <string name=\"current_unisdk_urs\">target@163.com</string>\n"
            + "</map>\n");

        SpaceResourceSync.Summary s1 = SpaceResourceSync.syncResources(srcData, dstData, null);
        check(s1.copiedFiles == 3, "Expected 3 changed/new asset files copied, got " + s1.copiedFiles);
        check(s1.skippedFiles == 1, "Expected 1 unchanged big pack skipped, got " + s1.skippedFiles);
        check(s1.deletedFiles == 1, "Expected 1 obsolete asset file deleted, got " + s1.deletedFiles);
        check(s1.tmpresCleared && !dstTmpres.exists(), "Old target tmpres must be moved aside after resource change");
        check(s1.patchPrefsMerged, "Whitelisted patch prefs must be merged");
        check(read(new File(dstRes, "pkscript1.wpk")).equals("new-pack-bytes-v2"), "Updated pack must match source");
        check(!new File(dstRes, "obsolete.wpk").exists(), "Obsolete asset must be deleted");
        check(!new File(dstData, "files/47901326@567").exists(), "Source role file must not leak");
        check(read(new File(dstData, "files/Index")).equals("50018840|567\n"), "Target role Index must stay intact");
        check(read(new File(dstData, "files/50018840@567")).equals("target-role"), "Target role file must stay intact");
        check(read(new File(dstData, "files/messiah_app_file_directory")).equals(dstData.getPath() + "/files"),
            "Target directory hint must stay intact");
        check(read(new File(dstData, "files/tmpbase/xy1.conf")).equals("target-xy1"), "Target xy1.conf must stay intact");
        check(read(new File(dstData, "databases/mpay")).equals("target-account-db"), "Target mpay DB must stay intact");
        check(read(new File(dstData, "shared_prefs/UNISDK DeviceUtils.xml")).contains("dst-uuid"),
            "Target UNISDK device UUID must stay intact");
        String mergedPrefs = read(new File(dstData, "shared_prefs/Cocos2dxPrefsFile.xml"));
        check(mergedPrefs.contains("3.0.642") && mergedPrefs.contains(">test<"), "Patch version & branch must sync");
        check(mergedPrefs.contains("target-login-uuid") && mergedPrefs.contains("target@163.com"),
            "Target login_uuid & account must stay intact");
        check(!mergedPrefs.contains("source-login-uuid") && !mergedPrefs.contains("source@163.com"),
            "Source login_uuid & account must never leak into target prefs");

        // Second sync with no changes must skip all files and preserve regenerated tmpres
        check(dstTmpres.mkdirs(), "Cannot recreate target tmpres");
        write(new File(dstTmpres, "fresh.lua"), "fresh");
        SpaceResourceSync.Summary s2 = SpaceResourceSync.syncResources(srcData, dstData, null);
        check(s2.copiedFiles == 0 && s2.deletedFiles == 0 && s2.skippedFiles == 4,
            "No-op resync must skip all 4 asset files");
        check(!s2.tmpresCleared && read(new File(dstTmpres, "fresh.lua")).equals("fresh"),
            "No-op resync must keep fresh tmpres");

        // Symlink inside source resources must be rejected
        File outsideSecret = new File(syncRoot, "secret.txt");
        write(outsideSecret, "do-not-copy");
        Files.createSymbolicLink(new File(srcRes, "bad.wpk").toPath(), outsideSecret.toPath());
        try { SpaceResourceSync.syncResources(srcData, dstData, null); throw new AssertionError("Symlink must fail sync"); }
        catch (IOException expected) { }
        check(!new File(dstRes, "bad.wpk").exists(), "Rejected symlink must not be copied");

        System.out.println("directory isolation regression passed");
    }
}
