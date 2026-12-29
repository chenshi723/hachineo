package ha.chi.neo;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Log;
import android.widget.Toast;

import ha.chi.neo.ui.model.MiniJson;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Codex CLI 离线本地包（.zip）安全导入协作者：
 *   1. 流式解包 .zip（带路径穿越、条目上限、单文件上限与防错选校验），完整核验官方 Ed25519 签名；
 *   2. 交由 scripts/install-codex.mjs --local-dir 执行双 SHA-256、AArch64 ELF64 16KB 对齐与不可变分代原子提交；
 *   3. 同时服务首装引导（FirstRunView）与设置页「更新 → 本地文件…」热安装（不中断当前会话）；
 *   4. 提供 .codnexture/dl-cache/ 断点续传缓存估算与清理，彻底修复在线重试丢进度的问题。
 */
final class CodexLocalImportHelper {
    static final int MAX_ZIP_ENTRIES = 64;
    static final int MAX_MANIFEST_BYTES = 256 * 1024;
    static final long MAX_ZST_BYTES = 512L * 1024 * 1024;
    private static final Pattern ASSET_NAME_RE = Pattern.compile("^[A-Za-z0-9._-]{1,128}\\.zst$");
    private static final AtomicBoolean LOCAL_APPLYING = new AtomicBoolean();

    record ExtractedBundle(File dir, CodexFirstRunHelper.RemoteManifest manifest, File zstFile, long zstBytes) {}

    private CodexLocalImportHelper() {}

    static File dlCacheDir(File home) {
        return new File(CodexGenerationStore.codexRootDir(home), "dl-cache");
    }

    static void cleanDlCache(File home) {
        if (home == null) return;
        CodexGenerationIo.deleteTree(dlCacheDir(home));
    }

    /** 估算 .codnexture/dl-cache/ 下已缓存的可续传字节数（用于在首装选择卡片提示续传进度）。 */
    static long inspectResumableDlCacheBytes(File home) {
        if (home == null) return 0L;
        File root = dlCacheDir(home);
        if (!root.isDirectory() || Files.isSymbolicLink(root.toPath())) return 0L;
        File[] dirs = root.listFiles();
        if (dirs == null) return 0L;
        long best = 0L;
        for (File sub : dirs) {
            if (sub == null || !sub.isDirectory() || Files.isSymbolicLink(sub.toPath())) continue;
            File[] files = sub.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (f == null || !f.isFile() || Files.isSymbolicLink(f.toPath())) continue;
                String nm = f.getName();
                if (nm.endsWith(".zst")) {
                    best = Math.max(best, f.length());
                } else if (nm.endsWith(".zst.part")) {
                    long got = inspectPartReceivedBytes(f, new File(sub, nm.substring(0, nm.length() - 5) + ".meta.json"));
                    best = Math.max(best, got);
                }
            }
        }
        return best;
    }

    private static long inspectPartReceivedBytes(File partFile, File metaFile) {
        long pLen = partFile.length();
        if (pLen <= 0L) return 0L;
        Map<String, Object> meta = CodexGenerationIo.readJsonObject(metaFile);
        if (meta == null) return 0L;
        List<Object> chunks = MiniJson.asArr(meta.get("chunks"));
        long total = MiniJson.numLong(meta, "total", -1L);
        if (chunks != null && !chunks.isEmpty() && total == pLen) {
            long sum = 0L;
            for (Object item : chunks) {
                Map<String, Object> c = MiniJson.asObj(item);
                long rec = c != null ? MiniJson.numLong(c, "received", 0L) : 0L;
                if (rec > 0L) sum += rec;
            }
            return sum;
        }
        return pLen;
    }

    /** 校验并规范化离线 zip 条目名：仅允许根级文件或单层目录，严禁路径穿越/反斜杠/控制字符。 */
    static String normalizeBundleEntryName(String rawName) throws IOException {
        if (rawName == null || rawName.isEmpty()) return "";
        if (rawName.indexOf('\\') >= 0 || rawName.indexOf('\0') >= 0 || rawName.startsWith("/")) {
            throw new IOException(Tr.t("离线包包含非法路径"));
        }
        for (int i = 0; i < rawName.length(); i++) {
            if (rawName.charAt(i) < 0x20) throw new IOException(Tr.t("离线包包含非法路径"));
        }
        String trimmed = rawName.endsWith("/") ? rawName.substring(0, rawName.length() - 1) : rawName;
        String[] parts = trimmed.split("/", -1);
        for (String p : parts) {
            if (p.isEmpty() || ".".equals(p) || "..".equals(p)) {
                throw new IOException(Tr.t("离线包包含非法路径"));
            }
        }
        if (rawName.endsWith("/")) return "";
        if ("__MACOSX".equals(parts[0]) || parts[parts.length - 1].startsWith("._")) return "";
        if (parts.length > 2) throw new IOException(Tr.t("离线包目录层级过深"));
        return parts[parts.length - 1];
    }

    /** 流式解包并校验官方签名的 Codex 离线包（.zip），失败自动清理暂存目录。 */
    static ExtractedBundle extractLocalBundle(
        InputStream zipIn, long totalBytes, File stageDir, Installer.Progress ui
    ) throws IOException {
        return extractLocalBundle(zipIn, totalBytes, stageDir, ui, CodexFirstRunHelper.CODEX_MANIFEST_PUBKEY);
    }

    static ExtractedBundle extractLocalBundle(
        InputStream zipIn, long totalBytes, File stageDir, Installer.Progress ui, byte[] pubKey32
    ) throws IOException {
        if (zipIn == null) throw new IOException(Tr.t("读不了这个文件"));
        if (stageDir == null) throw new IOException("stageDir missing");
        boolean ok = false;
        try {
            CodexGenerationIo.deleteTree(stageDir);
            if (!stageDir.mkdirs()) throw new IOException("mkdir staging failed: " + stageDir);

            byte[] manifestBytes = null;
            File extractedZst = null;
            String extractedZstName = "";
            long extractedZstBytes = 0L;
            int entries = 0;
            CountingInputStream counter = new CountingInputStream(zipIn, totalBytes, ui);

            try (ZipInputStream zin = new ZipInputStream(counter)) {
                ZipEntry ent;
                while ((ent = zin.getNextEntry()) != null) {
                    entries++;
                    if (entries > MAX_ZIP_ENTRIES) throw new IOException(Tr.t("离线包条目过多，已拒绝"));
                    String baseName = normalizeBundleEntryName(ent.getName());
                    if (baseName.isEmpty() || ent.isDirectory()) {
                        zin.closeEntry();
                        continue;
                    }
                    if ("manifest.json".equals(baseName)) {
                        if (manifestBytes != null) throw new IOException(Tr.t("离线包中存在重复的清单文件"));
                        manifestBytes = readLimitedBytes(zin, MAX_MANIFEST_BYTES);
                    } else if (ASSET_NAME_RE.matcher(baseName).matches()) {
                        if (extractedZst != null) throw new IOException(Tr.t("离线包中存在多个 .zst 程序包"));
                        File dst = new File(stageDir, baseName);
                        extractedZstBytes = copyLimitedStream(zin, dst, MAX_ZST_BYTES);
                        extractedZst = dst;
                        extractedZstName = baseName;
                    }
                    zin.closeEntry();
                }
            }

            if (manifestBytes == null) {
                throw new IOException(Tr.t("这不是有效的 Codex 离线包（.zip），请确认没有选错成开发工具包"));
            }
            CodexFirstRunHelper.RemoteManifest rm = CodexFirstRunHelper.parseManifest(manifestBytes, pubKey32);
            Map<String, Object> rawObj = MiniJson.asObj(MiniJson.parse(new String(manifestBytes, StandardCharsets.UTF_8)));
            String expectedAsset = CodexGenerationIo.firstStr(rawObj, "asset", "assetName", "file", "zst_filename");
            if (expectedAsset.isEmpty() || !ASSET_NAME_RE.matcher(expectedAsset).matches()) {
                throw new IOException(Tr.t("离线包中的清单缺少 .zst 文件名"));
            }
            if (extractedZst == null || !expectedAsset.equals(extractedZstName)) {
                throw new IOException(Tr.f("离线包缺少清单指定的程序文件：{0}", expectedAsset));
            }
            long expectedSizeZst = MiniJson.numLong(rawObj, "sizeZst", -1L);
            if (expectedSizeZst <= 0L) expectedSizeZst = MiniJson.numLong(rawObj, "zst_size", -1L);
            if (expectedSizeZst <= 0L) expectedSizeZst = MiniJson.numLong(rawObj, "size", -1L);
            if (expectedSizeZst > 0L && extractedZstBytes != expectedSizeZst) {
                throw new IOException(Tr.t("离线包中的 .zst 文件大小与清单不符"));
            }

            CodexGenerationIo.writeAtomicFile(new File(stageDir, "manifest.json"), manifestBytes);
            if (ui != null && totalBytes > 0L) ui.bytes(totalBytes, totalBytes);
            ok = true;
            return new ExtractedBundle(stageDir, rm, extractedZst, extractedZstBytes);
        } finally {
            if (!ok) CodexGenerationIo.deleteTree(stageDir);
        }
    }

    private static byte[] readLimitedBytes(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(4096, limit));
        byte[] buf = new byte[8192];
        int total = 0;
        for (int n; (n = in.read(buf)) > 0; ) {
            total += n;
            if (total > limit) throw new IOException(Tr.t("离线包中的 manifest.json 过大"));
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static long copyLimitedStream(InputStream in, File dst, long limit) throws IOException {
        long total = 0L;
        byte[] buf = new byte[65536];
        try (FileOutputStream fos = new FileOutputStream(dst)) {
            for (int n; (n = in.read(buf)) > 0; ) {
                total += n;
                if (total > limit) throw new IOException(Tr.t("离线包中的 .zst 文件过大"));
                fos.write(buf, 0, n);
            }
            fos.getFD().sync();
        }
        return total;
    }

    private static InputStream openContentOrFile(Context ctx, Uri uri) throws IOException {
        if ("file".equals(uri.getScheme())) return new FileInputStream(uri.getPath());
        InputStream in = ctx.getContentResolver().openInputStream(uri);
        if (in == null) throw new IOException(Tr.t("读不了这个文件"));
        return in;
    }

    /** 从系统选中的 .zip URI 执行完整离线验签与分代原子安装，返回安装后的 Codex 版本号。 */
    static String installFromLocalUri(
        Context ctx, Env env, Installer ins, Uri uri, long totalBytes, Installer.Progress ui
    ) throws IOException {
        if (ctx == null || env == null || uri == null) throw new IOException(Tr.t("读不了这个文件"));
        HostUpload.checkNotOwnPrivateUri(ctx, uri);
        File script = CodexFirstRunHelper.installScript(env.app);
        if (!script.isFile()) throw new IOException("Missing scripts/install-codex.mjs");
        File stageDir = new File(
            CodexGenerationStore.stagingDir(env.home),
            "local-" + System.currentTimeMillis() + "-" + Integer.toHexString(System.identityHashCode(uri))
        );
        try {
            if (ui != null) ui.step(Tr.t("读取并核验本地 Codex 离线包…"));
            ExtractedBundle bundle;
            try (InputStream in = openContentOrFile(ctx, uri)) {
                bundle = extractLocalBundle(in, totalBytes, stageDir, ui);
            }
            if (ui != null) {
                ui.step(Tr.f("✓ 签名核验通过（{0}），正在校验并解压安装…", bundle.manifest().version()));
            }
            List<String> output = new ArrayList<>();
            Installer runner = new Installer(env, new Installer.Progress() {
                public void step(String m) {
                    if (m != null) {
                        String s = m.trim();
                        if (!s.isEmpty()) {
                            if (output.size() >= 64) output.remove(0);
                            output.add(s);
                        }
                    }
                    if (ui != null) ui.step(m);
                    else if (ins != null) ins.step(m);
                }
                public void bytes(long d, long t) {
                    if (ui != null) ui.bytes(d, t);
                }
            });
            try (CodexInstallCoordinator.LockLease lock = CodexInstallCoordinator.acquireFileLock(
                env.home, "codex-local-" + System.currentTimeMillis(), "local-install"
            )) {
                if (lock == null) throw new IOException("ERR_INSTALL_LOCK_BUSY: install lock held by another operation");
                List<String> argv = new ArrayList<>();
                argv.add(env.bin("node").getPath());
                argv.add(script.getPath());
                argv.add("--force");
                argv.add("--local-dir");
                argv.add(stageDir.getPath());
                argv.add("--coordinator-pid");
                argv.add(String.valueOf(lock.holderPid()));
                argv.add("--coordinator-token");
                argv.add(lock.token());
                int rc = runner.run(argv.toArray(new String[0]));
                String cur = CodexFirstRunHelper.installedCodexVersion(env.home);
                String err = CodexFirstRunHelper.validateInstalledCodex(env.home, env.loader);
                if (rc != 0 || cur.isEmpty() || err != null) {
                    String detail = rc != 0 ? CodexFirstRunHelper.extractInstallError(output) : "";
                    throw new IOException(err != null && rc == 0
                        ? err
                        : (!detail.isEmpty() ? detail : Tr.f("Codex CLI 安装失败（rc={0}）", rc)));
                }
                CodexFirstRunHelper.clearUninstallFlags(env);
                return cur;
            }
        } finally {
            CodexGenerationIo.deleteTree(stageDir);
        }
    }

    /** 首装 Codex 阶段：未就绪且未手动卸载时先摆出来源选择（GitHub 在线下载 / 本地离线包），再执行安装。 */
    static boolean installFirstCodex(
        MainActivity act, Env env, Installer ins, Installer.Progress ui
    ) throws Exception {
        if (env != null && env.home != null && (CodexGenerationStore.uninstallIntentFile(env.home).isFile()
                || CodexGenerationStore.installTxFile(env.home).isFile())) {
            CodexGenerationStore.recoverTransaction(env.home, env.files);
        }
        if (CodexFirstRunHelper.isCodexUninstalled(env)) return false;
        if (CodexFirstRunHelper.isCodexReady(env)) return false;
        while (true) {
            String src = chooseCodexSource(act, env);
            if ("github".equals(src)) {
                return CodexFirstRunHelper.ensureCodexInstalled(env, ins, ui);
            }
            Uri uri = act.pickDocumentBlocking(MainActivity.REQ_CODEX);
            if (uri == null) {
                if (ui != null) ui.step(Tr.t("没选文件"));
                continue;
            }
            installFromLocalUri(act, env, ins, uri, act.sizeOf(uri), ui);
            return true;
        }
    }

    private static String chooseCodexSource(MainActivity act, Env env) throws InterruptedException {
        final String[] pick = { null };
        CountDownLatch done = new CountDownLatch(1);
        SharedPreferences sp = act.getSharedPreferences("ui", Context.MODE_PRIVATE);
        String saved = sp.getString("codexSrc", "");
        String hint = !saved.isEmpty() ? saved
            : ("local".equals(sp.getString("devkitSrc", "")) ? "local-hint" : "");
        long resumable = inspectResumableDlCacheBytes(env.home);
        act.uiHandler().post(() -> {
            FirstRunView fv = act.firstRunView();
            if (act.isDestroyed() || fv == null) return;
            fv.showCodexSourceChooser(resumable, hint, act.isUiDark(), choice -> {
                if (pick[0] != null) return;
                pick[0] = choice;
                sp.edit().putString("codexSrc", choice).apply();
                done.countDown();
            });
        });
        act.awaitAlive(done);
        return pick[0];
    }

    /** 设置页「更新 → Codex CLI → 本地文件…」异步离线热安装：采用分代原子切换，不停网关也不中断当前对话。 */
    static void applyLocalCodexFromSettings(MainActivity act, Env env, Uri uri) {
        if (act == null || env == null || uri == null) return;
        Updater upd = Updater.get(act);
        if (!LOCAL_APPLYING.compareAndSet(false, true)) {
            act.uiHandler().post(() -> Toast.makeText(act, Tr.t("Codex CLI 正在安装中，请稍候"), Toast.LENGTH_SHORT).show());
            return;
        }
        new Thread(() -> {
            try {
                boolean claimed;
                synchronized (upd) {
                    if ("installing".equals(upd.claude.state) || "downloading".equals(upd.claude.state)) {
                        claimed = false;
                    } else {
                        upd.claude.set("installing", Tr.t("读取本地离线包…"));
                        upd.claude.done = 0L;
                        upd.claude.total = act.sizeOf(uri);
                        claimed = true;
                    }
                }
                if (!claimed) {
                    act.uiHandler().post(() -> Toast.makeText(act, Tr.t("Codex CLI 正在安装中，请稍候"), Toast.LENGTH_SHORT).show());
                    return;
                }
                long total = act.sizeOf(uri);
                Installer.Progress prog = new Installer.Progress() {
                    public void step(String m) {
                        if (m != null && !m.trim().isEmpty()) upd.claude.message = m.trim();
                    }
                    public void bytes(long d, long t) {
                        upd.claude.done = d;
                        upd.claude.total = t;
                    }
                };
                String ver = installFromLocalUri(act, env, new Installer(env, prog), uri, total, prog);
                synchronized (upd) {
                    upd.claude.current = ver;
                    if (upd.claude.latest == null || upd.claude.latest.isEmpty()
                            || CodexFirstRunHelper.compareSemver(ver, upd.claude.latest) >= 0) {
                        upd.claude.latest = ver;
                    }
                    upd.claude.done = 0L;
                    upd.claude.total = 0L;
                    upd.claude.set("uptodate", Tr.f("已从本地离线包安装 {0}（下一轮对话起生效）", ver));
                }
                Ledger.add(env, "install", true, Tr.f("本地离线安装 Codex CLI {0}", ver), null);
                act.uiHandler().post(() -> Toast.makeText(
                    act, Tr.f("✓ Codex CLI ({0}) 离线安装完成", ver), Toast.LENGTH_LONG
                ).show());
            } catch (Exception e) {
                Log.e("hachineo-upd", "Codex 本地离线安装失败", e);
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                synchronized (upd) {
                    upd.claude.done = 0L;
                    upd.claude.total = 0L;
                    upd.claude.set("error", msg);
                }
                Ledger.add(env, "install", false, msg, null);
                act.uiHandler().post(() -> Toast.makeText(act, "✗ " + msg, Toast.LENGTH_LONG).show());
            } finally {
                LOCAL_APPLYING.set(false);
            }
        }, "codex-local").start();
    }

    private static final class CountingInputStream extends FilterInputStream {
        private final long totalBytes;
        private final Installer.Progress ui;
        private long readBytes;
        private long lastReported;

        CountingInputStream(InputStream in, long totalBytes, Installer.Progress ui) {
            super(in);
            this.totalBytes = totalBytes;
            this.ui = ui;
        }

        private void onRead(int n) {
            if (n <= 0 || ui == null) return;
            readBytes += n;
            if (readBytes - lastReported >= 262144L || (totalBytes > 0L && readBytes >= totalBytes)) {
                lastReported = readBytes;
                ui.bytes(readBytes, totalBytes);
            }
        }

        @Override public int read() throws IOException {
            int b = super.read();
            if (b >= 0) onRead(1);
            return b;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            onRead(n);
            return n;
        }
    }
}
