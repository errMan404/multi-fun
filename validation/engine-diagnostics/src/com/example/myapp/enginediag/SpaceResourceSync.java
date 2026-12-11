package com.example.myapp.enginediag;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.StatFs;
import android.os.SystemClock;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

/**
 * Incrementally synchronizes downloaded game resource packs and patch metadata from one
 * space to other spaces while preserving every target space's account databases, login
 * prefs, role files, WebView storage, and isolated device identifiers.
 */
final class SpaceResourceSync {
    private static SpaceResourceSync singleton;

    /** Top-level directories under files/ whose entire trees are game assets. */
    private static final Set<String> ASSET_DIRS = new HashSet<>(Arrays.asList(
        "Engine", "ffmpeg", "filter", "warres"));
    /** Individual files under files/ that belong to game UI/assets, not accounts. */
    private static final Set<String> ASSET_FILES = new HashSet<>(Arrays.asList(
        "GameTheme.skin", "GameThemeCWF.skin", "cloud.json", "dump_config_override.txt"));
    /** Subentries under files/tmpbase/ that store per-user runtime/account/role state. */
    private static final Set<String> TMPBASE_EXCLUDED = new HashSet<>(Arrays.asList(
        "playerdb.db", "xy1.conf", "xy1.ini", "data", "Log", "log", "CrashDump",
        "mh.ini", "hdata.llh", ".\\ccvideo\\hist.dat"));
    /** Strictly non-account patch/version keys in Cocos2dxPrefsFile.xml. */
    private static final Set<String> PATCH_PREF_KEYS = new HashSet<>(Arrays.asList(
        "last_finish_patch_ver_key", "last_run_patch_ver_key_2", "last_g1_max_ver",
        "latest_patch1_g1", "need_finish_patch_key", "Branch", "ForceBranch",
        "server_flag_key", "g1_serverlist_key", "g1_patchlist_key",
        "g1_shijianfu_serverlist_key", "g1_cwf_serverlist_key",
        "pc_serverlist_key", "pc_private_serverlist_key", "cwf_server_state_key",
        "cloud_res_url_key", "cloud_fix_url", "cloud_patch_list_url",
        "engine230_init_confit", "engine230_init_confit2"));

    interface ProgressListener {
        void onProgress(long copiedBytes, long totalBytes);
        void checkCancelled();
    }

    static final class Plan {
        final List<String> toCopy = new ArrayList<>();
        final List<String> toDelete = new ArrayList<>();
        long copyBytes;
        long skippedBytes;
        int skippedCount;
    }

    static final class Summary {
        int copiedFiles;
        int skippedFiles;
        int deletedFiles;
        long copiedBytes;
        long skippedBytes;
        boolean tmpresCleared;
        boolean patchPrefsMerged;
    }

    private final Context context;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    volatile boolean running, cancel;
    volatile String message = "", result = "";
    volatile long copied, total;
    private long lastProgress;

    static synchronized SpaceResourceSync get(Context context) {
        if (singleton == null) singleton = new SpaceResourceSync(context.getApplicationContext());
        return singleton;
    }

    private SpaceResourceSync(Context context) {
        this.context = context;
    }

    void requestCancel() { cancel = true; }

    String preview(int source, int[] targets) throws Exception {
        if (running || SpaceCloneManager.get(context).running || SpaceCloneManager.blocked(context)) {
            throw new IOException("请先等待当前复制或同步完成");
        }
        File sourceData = dataDir("getDataDir", source);
        File sourceFiles = new File(sourceData, "files");
        if (info(source) == null || !new File(sourceFiles, "tmpbase").isDirectory()) {
            throw new IOException("来源空间没有可同步的游戏资源");
        }
        long totalCopyBytes = 0, totalSkippedBytes = 0;
        int totalCopyFiles = 0, totalSkippedFiles = 0, totalDeleteFiles = 0;
        for (int target : targets) {
            File targetFiles = new File(dataDir("getDataDir", target), "files");
            Plan plan = planSync(sourceFiles, targetFiles);
            totalCopyBytes = Math.addExact(totalCopyBytes, plan.copyBytes);
            totalSkippedBytes = Math.addExact(totalSkippedBytes, plan.skippedBytes);
            totalCopyFiles += plan.toCopy.size();
            totalSkippedFiles += plan.skippedCount;
            totalDeleteFiles += plan.toDelete.size();
        }
        requireCapacity(sourceData, totalCopyBytes);
        if (totalCopyFiles == 0 && totalDeleteFiles == 0) {
            return "来源：空间 " + source + "\n目标：" + Arrays.toString(targets)
                + "\n所有目标空间资源已与来源一致（跳过 " + totalSkippedFiles + " 个相同文件，共 "
                + SpaceCloneManager.format(totalSkippedBytes) + "），仅刷新补丁版本记录。";
        }
        return "来源：空间 " + source + "\n目标：" + Arrays.toString(targets)
            + "\n预计增量复制 " + SpaceCloneManager.format(totalCopyBytes) + "（" + totalCopyFiles + " 个文件）"
            + (totalSkippedFiles > 0 ? "\n跳过 " + SpaceCloneManager.format(totalSkippedBytes) + "（" + totalSkippedFiles + " 个相同文件）" : "")
            + (totalDeleteFiles > 0 ? "\n清理 " + totalDeleteFiles + " 个旧补丁文件" : "");
    }

    synchronized void start(File apk, int source, int[] targets) {
        if (running || SpaceCloneManager.get(context).running || SpaceCloneManager.blocked(context)) return;
        if (source < 0 || source > 4 || targets.length == 0) throw new IllegalArgumentException("请选择来源和目标空间");
        Set<Integer> unique = new HashSet<>();
        for (int target : targets) {
            if (target < 0 || target > 4 || target == source || !unique.add(target)) {
                throw new IllegalArgumentException("目标空间不能包含来源或重复编号");
            }
        }
        running = true; cancel = false; copied = total = 0; result = "";
        message = "正在检查来源空间资源…";
        int[] destinations = targets.clone();
        worker.execute(() -> execute(apk, source, destinations));
    }

    private void execute(File apk, int source, int[] targets) {
        try {
            PackageInfo origin = info(source);
            if (origin == null) throw new IOException("来源空间尚未安装游戏");
            if (apk == null || !apk.isFile()) throw new IOException("请先导入游戏安装包");
            PackageInfo archive = context.getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(), 0);
            if (archive == null || !GameSpaceLauncher.GAME.equals(archive.packageName)
                || archive.getLongVersionCode() != origin.getLongVersionCode()) {
                throw new IOException("安装包版本与来源空间不一致，请先选择相同版本");
            }
            message = "正在关闭游戏空间，准备同步资源…";
            SpaceCloneManager.get(context).stopAll();
            checkCancel();
            for (int target : targets) {
                if (info(target) == null) {
                    message = "正在为空间 " + target + " 注册游戏…";
                    registerExisting(apk, GameSpaceLauncher.GAME, target);
                }
                checkCancel();
            }
            File sourceData = dataDir("getDataDir", source);
            File sourceFiles = new File(sourceData, "files");
            if (!new File(sourceFiles, "tmpbase").isDirectory()) {
                throw new IOException("来源空间没有可同步的游戏资源");
            }
            message = "正在计算增量差异…";
            Plan[] plans = new Plan[targets.length];
            long grandTotal = 0;
            for (int i = 0; i < targets.length; i++) {
                File targetFiles = new File(dataDir("getDataDir", targets[i]), "files");
                plans[i] = planSync(sourceFiles, targetFiles);
                grandTotal = Math.addExact(grandTotal, plans[i].copyBytes);
                checkCancel();
            }
            total = grandTotal;
            final long expectedTotal = grandTotal;
            requireCapacity(sourceData, grandTotal);
            int totalCopiedFiles = 0, totalSkippedFiles = 0, totalDeletedFiles = 0;
            long[] runningBytes = new long[]{0L};
            for (int i = 0; i < targets.length; i++) {
                int target = targets[i];
                message = "正在增量同步到空间 " + target + "（" + (i + 1) + "/" + targets.length + "）…";
                File targetData = dataDir("getDataDir", target);
                final long baseBytes = runningBytes[0];
                Summary summary = syncResources(sourceData, targetData, new ProgressListener() {
                    @Override public void onProgress(long targetCopied, long targetTotal) {
                        checkCancel();
                        long current = baseBytes + targetCopied;
                        runningBytes[0] = current;
                        long now = SystemClock.elapsedRealtime();
                        if (now - lastProgress > 150 || current == expectedTotal) {
                            copied = current;
                            lastProgress = now;
                        }
                    }
                    @Override public void checkCancelled() { checkCancel(); }
                });
                runningBytes[0] = baseBytes + summary.copiedBytes;
                copied = runningBytes[0];
                totalCopiedFiles += summary.copiedFiles;
                totalSkippedFiles += summary.skippedFiles;
                totalDeletedFiles += summary.deletedFiles;
            }
            result = "已同步到 " + targets.length + " 个空间：增量复制 " + totalCopiedFiles + " 个文件（"
                + SpaceCloneManager.format(copied) + "），跳过 " + totalSkippedFiles + " 个相同文件"
                + (totalDeletedFiles > 0 ? "，清理 " + totalDeletedFiles + " 个旧文件" : "")
                + "。各空间账号、角色与独立设备标识均已保留。";
            message = result;
        } catch (CancellationException error) {
            result = "已取消同步，已完成的单文件均已校验，目标账号数据未受影响。";
            message = result;
        } catch (Throwable error) {
            String detail = error.getMessage();
            result = "资源同步未完成：" + (detail == null || detail.trim().isEmpty() ? error.getClass().getSimpleName() : detail);
            message = result;
        } finally {
            running = false;
        }
    }

    /** True if relativePath (under files/) is a shared game resource rather than user state. */
    static boolean isResourcePath(String relativePath) {
        if (relativePath == null || relativePath.isEmpty()) return false;
        int slash = relativePath.indexOf('/');
        String top = slash < 0 ? relativePath : relativePath.substring(0, slash);
        if ("tmpbase".equals(top)) {
            if (slash < 0) return true;
            String inner = relativePath.substring("tmpbase/".length());
            int innerSlash = inner.indexOf('/');
            String innerTop = innerSlash < 0 ? inner : inner.substring(0, innerSlash);
            if (TMPBASE_EXCLUDED.contains(innerTop)) return false;
            if (innerTop.startsWith("mhmain_watchdog_") && innerTop.endsWith(".log")) return false;
            return true;
        }
        if (ASSET_DIRS.contains(top)) return true;
        if (slash < 0 && (ASSET_FILES.contains(top)
            || (top.startsWith("editbox_font_") && top.endsWith(".ttf")))) {
            return true;
        }
        return false;
    }

    static boolean isSyncablePatchPrefKey(String name) {
        return name != null && PATCH_PREF_KEYS.contains(name);
    }

    static Plan planSync(File sourceFiles, File targetFiles) throws IOException {
        Map<String, File> sourceMap = collectResourceFiles(sourceFiles);
        Map<String, File> targetMap = targetFiles.isDirectory()
            ? collectResourceFiles(targetFiles) : Collections.emptyMap();
        Plan plan = new Plan();
        for (Map.Entry<String, File> entry : sourceMap.entrySet()) {
            String rel = entry.getKey();
            File src = entry.getValue();
            File dst = targetMap.get(rel);
            long size = src.length();
            if (dst != null && dst.isFile() && dst.length() == size && dst.lastModified() == src.lastModified()) {
                plan.skippedCount++;
                plan.skippedBytes = Math.addExact(plan.skippedBytes, size);
            } else {
                plan.toCopy.add(rel);
                plan.copyBytes = Math.addExact(plan.copyBytes, size);
            }
        }
        for (String rel : targetMap.keySet()) {
            if (!sourceMap.containsKey(rel)) plan.toDelete.add(rel);
        }
        return plan;
    }

    /**
     * Incrementally sync resource files from sourceData to targetData, move target's old
     * tmpres aside if resources changed, and selectively merge patch-version pref keys.
     */
    static Summary syncResources(File sourceData, File targetData, ProgressListener listener) throws IOException {
        File sourceFiles = new File(sourceData.getCanonicalFile(), "files");
        File targetFiles = new File(targetData.getCanonicalFile(), "files");
        if (!sourceFiles.isDirectory()) throw new IOException("来源空间缺少 files 目录");
        SpaceCopyFiles.mkdir(targetFiles);
        Plan plan = planSync(sourceFiles, targetFiles);
        Summary summary = new Summary();
        summary.skippedFiles = plan.skippedCount;
        summary.skippedBytes = plan.skippedBytes;
        long bytesDone = 0L;
        for (String rel : plan.toCopy) {
            if (listener != null) listener.checkCancelled();
            File src = new File(sourceFiles, rel);
            File dst = new File(targetFiles, rel);
            long size = copyFileAtomically(src, dst, listener, bytesDone, plan.copyBytes);
            bytesDone = Math.addExact(bytesDone, size);
            summary.copiedFiles++;
            summary.copiedBytes = bytesDone;
        }
        for (String rel : plan.toDelete) {
            if (listener != null) listener.checkCancelled();
            File obsolete = new File(targetFiles, rel);
            rejectLink(obsolete);
            if (obsolete.isFile() && !obsolete.delete()) {
                throw new IOException("无法清理旧资源文件：" + rel);
            }
            summary.deletedFiles++;
        }
        if (summary.copiedFiles > 0 || summary.deletedFiles > 0) {
            summary.tmpresCleared = preserveTargetTmpres(targetFiles);
        }
        File sourcePrefs = new File(sourceData.getCanonicalFile(), "shared_prefs/Cocos2dxPrefsFile.xml");
        File targetPrefs = new File(targetData.getCanonicalFile(), "shared_prefs/Cocos2dxPrefsFile.xml");
        summary.patchPrefsMerged = mergePatchPrefs(sourcePrefs, targetPrefs);
        return summary;
    }

    static boolean mergePatchPrefs(File sourcePrefs, File targetPrefs) throws IOException {
        if (sourcePrefs == null || !sourcePrefs.isFile()) return false;
        rejectLink(sourcePrefs);
        if (targetPrefs.exists()) rejectLink(targetPrefs);
        try {
            DocumentBuilder builder = secureXmlBuilder();
            Document srcDoc = builder.parse(sourcePrefs);
            Element srcMap = srcDoc.getDocumentElement();
            if (srcMap == null || !"map".equals(srcMap.getTagName())) return false;
            List<Element> toMerge = new ArrayList<>();
            NodeList srcNodes = srcMap.getChildNodes();
            for (int i = 0; i < srcNodes.getLength(); i++) {
                Node node = srcNodes.item(i);
                if (node instanceof Element) {
                    Element el = (Element) node;
                    if (isSyncablePatchPrefKey(el.getAttribute("name"))) toMerge.add(el);
                }
            }
            if (toMerge.isEmpty()) return false;
            Document dstDoc;
            Element dstMap;
            if (targetPrefs.isFile()) {
                dstDoc = builder.parse(targetPrefs);
                dstMap = dstDoc.getDocumentElement();
                if (dstMap == null || !"map".equals(dstMap.getTagName())) {
                    dstDoc = builder.newDocument();
                    dstMap = dstDoc.createElement("map");
                    dstDoc.appendChild(dstMap);
                }
            } else {
                SpaceCopyFiles.mkdir(targetPrefs.getParentFile());
                dstDoc = builder.newDocument();
                dstMap = dstDoc.createElement("map");
                dstDoc.appendChild(dstMap);
            }
            Map<String, Element> existing = new HashMap<>();
            NodeList dstNodes = dstMap.getChildNodes();
            for (int i = 0; i < dstNodes.getLength(); i++) {
                Node node = dstNodes.item(i);
                if (node instanceof Element) {
                    Element el = (Element) node;
                    String key = el.getAttribute("name");
                    if (key != null && !key.isEmpty()) existing.put(key, el);
                }
            }
            for (Element srcEl : toMerge) {
                String key = srcEl.getAttribute("name");
                Element old = existing.get(key);
                if (old != null) dstMap.removeChild(old);
                dstMap.appendChild(dstDoc.importNode(srcEl, true));
            }
            File parent = targetPrefs.getParentFile();
            SpaceCopyFiles.mkdir(parent);
            File tmp = File.createTempFile(".prefs-sync-", ".tmp", parent);
            try {
                Transformer transformer = TransformerFactory.newInstance().newTransformer();
                transformer.setOutputProperty(OutputKeys.ENCODING, "utf-8");
                transformer.setOutputProperty(OutputKeys.STANDALONE, "yes");
                transformer.setOutputProperty(OutputKeys.INDENT, "yes");
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    transformer.transform(new DOMSource(dstDoc), new StreamResult(out));
                    out.getFD().sync();
                }
                if (!tmp.renameTo(targetPrefs)) throw new IOException("无法更新补丁版本配置");
            } finally {
                if (tmp.exists()) tmp.delete();
            }
            return true;
        } catch (IOException error) {
            throw error;
        } catch (Exception error) {
            throw new IOException("合并补丁版本配置失败：" + error.getClass().getSimpleName()
                + (error.getMessage() == null ? "" : " " + error.getMessage()), error);
        }
    }

    private static DocumentBuilder secureXmlBuilder() throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        try { factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true); } catch (Throwable ignored) { }
        try { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true); } catch (Throwable ignored) { }
        try { factory.setXIncludeAware(false); } catch (Throwable ignored) { }
        try { factory.setExpandEntityReferences(false); } catch (Throwable ignored) { }
        return factory.newDocumentBuilder();
    }

    private static boolean preserveTargetTmpres(File targetFiles) throws IOException {
        File tmpres = new File(targetFiles, "tmpres");
        if (!tmpres.exists()) return false;
        rejectLink(tmpres);
        if (!tmpres.isDirectory()) throw new IOException("目标 tmpres 路径异常");
        File backup = new File(targetFiles, ".space-isolation-tmpres-" + UUID.randomUUID());
        if (!tmpres.renameTo(backup)) throw new IOException("无法备份目标旧 tmpres");
        return true;
    }

    private static Map<String, File> collectResourceFiles(File filesRoot) throws IOException {
        rejectLink(filesRoot);
        Map<String, File> map = new LinkedHashMap<>();
        if (!filesRoot.isDirectory()) return map;
        walk(filesRoot, "", map);
        return map;
    }

    private static void walk(File dir, String prefix, Map<String, File> out) throws IOException {
        File[] children = dir.listFiles();
        if (children == null) throw new IOException("无法读取目录：" + dir.getName());
        Arrays.sort(children, Comparator.comparing(File::getName));
        for (File child : children) {
            String rel = prefix + child.getName();
            if (!isResourcePath(rel)) continue;
            rejectLink(child);
            if (child.isDirectory()) {
                walk(child, rel + "/", out);
            } else if (child.isFile()) {
                out.put(rel, child);
            }
        }
    }

    private static long copyFileAtomically(File src, File dst, ProgressListener listener,
            long baseBytes, long grandTotal) throws IOException {
        rejectLink(src);
        if (dst.exists()) rejectLink(dst);
        File parent = dst.getParentFile();
        SpaceCopyFiles.mkdir(parent);
        long expectedSize = src.length();
        long expectedModified = src.lastModified();
        File tmp = File.createTempFile(".res-sync-", ".tmp", parent);
        try {
            MessageDigest writeDigest = MessageDigest.getInstance("SHA-256");
            long written = 0L;
            byte[] buffer = new byte[256 * 1024];
            try (InputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(tmp)) {
                for (int count; (count = in.read(buffer)) != -1;) {
                    if (listener != null) listener.checkCancelled();
                    out.write(buffer, 0, count);
                    writeDigest.update(buffer, 0, count);
                    written += count;
                    if (listener != null) listener.onProgress(baseBytes + written, grandTotal);
                }
                out.getFD().sync();
            }
            if (written != expectedSize || src.length() != expectedSize || src.lastModified() != expectedModified) {
                throw new IOException("来源文件在同步过程中发生变化，请关闭游戏后重试");
            }
            MessageDigest verifyDigest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new FileInputStream(tmp)) {
                for (int count; (count = in.read(buffer)) != -1;) {
                    if (listener != null) listener.checkCancelled();
                    verifyDigest.update(buffer, 0, count);
                }
            }
            if (!MessageDigest.isEqual(writeDigest.digest(), verifyDigest.digest())) {
                throw new IOException("资源文件校验失败：" + src.getName());
            }
            tmp.setLastModified(expectedModified);
            if (!tmp.renameTo(dst)) throw new IOException("无法替换目标资源文件：" + dst.getName());
            return written;
        } catch (IOException error) {
            throw error;
        } catch (RuntimeException error) {
            throw error;
        } catch (Exception error) {
            throw new IOException("资源同步失败", error);
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    private static void rejectLink(File file) throws IOException {
        File parent = file.getAbsoluteFile().getParentFile();
        File expected = parent == null ? file.getAbsoluteFile() : new File(parent.getCanonicalFile(), file.getName());
        if (!expected.equals(file.getCanonicalFile())) throw new IOException("拒绝处理符号链接：" + file.getName());
    }

    private void checkCancel() {
        if (cancel) throw new CancellationException();
    }

    private void requireCapacity(File root, long neededBytes) throws IOException {
        File probe = root;
        while (probe != null && !probe.exists()) probe = probe.getParentFile();
        if (probe == null) return;
        long available = new StatFs(probe.getPath()).getAvailableBytes();
        long margin = Math.max(256L * 1024 * 1024, neededBytes / 10);
        if (available < Math.addExact(neededBytes, margin)) {
            throw new IOException("存储空间不足：需要约 " + SpaceCloneManager.format(neededBytes + margin)
                + "，当前可用 " + SpaceCloneManager.format(available));
        }
    }

    private static Object core() throws Exception {
        return Class.forName("top.niunaijun.blackbox.BlackBoxCore").getMethod("get").invoke(null);
    }

    private static PackageInfo info(int space) throws Exception {
        Object manager = core().getClass().getMethod("getBPackageManager").invoke(null);
        return (PackageInfo) manager.getClass().getMethod("getPackageInfo", String.class, int.class, int.class)
            .invoke(manager, GameSpaceLauncher.GAME, 0, space);
    }

    private static File dataDir(String method, int space) throws Exception {
        return (File) Class.forName("top.niunaijun.blackbox.core.env.BEnvironment")
            .getMethod(method, String.class, int.class).invoke(null, GameSpaceLauncher.GAME, space);
    }

    private static void registerExisting(File apk, String pkg, int space) throws Exception {
        Class<?> optionClass = Class.forName("top.niunaijun.blackbox.entity.pm.InstallOption");
        Object option = optionClass.getMethod("installByFile").invoke(null);
        java.lang.reflect.Field flags = optionClass.getField("flags");
        flags.setInt(option, flags.getInt(option) | 0x4000);
        Object manager = core().getClass().getMethod("getBPackageManager").invoke(null);
        Object result = manager.getClass().getMethod("installPackageAsUser", String.class, optionClass, int.class)
            .invoke(manager, apk.getAbsolutePath(), option, space);
        if (!result.getClass().getField("success").getBoolean(result)) {
            throw new IOException("无法注册空间 " + space + "：" + result.getClass().getField("msg").get(result));
        }
        if (info(space) == null) throw new IOException("空间 " + space + " 注册状态未能确认");
    }
}
