package ha.chi.neo;

import android.system.Os;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 首次安装与工具包事务协调器：把 devkit tar 解到 files/ 下、原子换名、跑 first-run、再装官方 CLI。
 * 全程只写本应用私有目录；下载细节由 InstallDownload 承担，归档与文件系统原语由 InstallerAssetStage 承担，
 * 模块依赖/自装包搬移/清单校验由 InstallerCarryHelper 承担。
 */
final class Installer {
    interface Progress extends InstallDownload.Progress { void step(String msg); void bytes(long done, long total); }

    /** 本地文件（系统文件选择器给的 content://）的来源：要读两遍（先认身份、再解包），所以给个能重开的入口 */
    interface Source { InputStream open() throws IOException; }

    interface TarFs {
        void chmod(File f, int mode) throws IOException;
        void symlink(String target, File link) throws IOException;
        void link(File existing, File link) throws IOException;
    }

    private final Env env;
    private final Progress ui;
    private final InstallDownload downloader;

    Installer(Env env, Progress ui) {
        this.env = env;
        this.ui = ui;
        this.downloader = new InstallDownload(env != null ? env.files : null, ui);
    }

    void step(String m) { ui.step(m); }

    // ── devkit 下载（测速/分段/续传/校验已隔离至 InstallDownload，本类独占目录切换与恢复事务） ──
    /** HachiNeo 暂无工具包镜像（cccodroid 的镜像只放 cccodroid 的文件，用不上），置空：下载只走 GitHub */
    static final String DEVKIT_MIRROR = null;
    static final int PROBE = InstallDownload.PROBE;
    static final long NO_RANGE = InstallDownload.NO_RANGE;
    static final long SMALL_MAX = InstallDownload.SMALL_MAX;
    static final int SEGS = InstallDownload.SEGS;
    static final long MIN_SEG = InstallDownload.MIN_SEG;

    static final String PENDING = ".devkit-pending";
    static final String MODULES_JSON = "libexec/devkit/modules.json";
    /** 搬用户自装包的「进行中」标记：放在 files/ 下（不在 usr 里），搬完删掉 */
    static final String CARRY_TRY = ".carry-try", CARRY_KEPT = "usr.old-kept";
    static final String MANIFEST = "libexec/devkit/MANIFEST", LOCAL_MANIFEST = ".devkit-manifest";
    static final TarFs OS_FS = InstallerAssetStage.OS_FS;

    /** 最近一次 downloadDevkit 用的 Release 目录、gz 与 tar 的 sha256（installDevkit 记进 .devkit-ok，更新检查据此比对） */
    String lastBase, lastSha, lastTarSha;
    /** 最近一次 download 最后是从哪台主机下完的（更新页写明来源） */
    String lastHost;
    /** 这次收尾跳过了搬家时为 true（给修复账本用） */
    boolean carrySkipped;
    /** recover() 这次做了什么（给修复账本用）；什么都没做时为 null */
    String recovered;

    File downloadDevkit(JSONObject pin, String primary, String alt) throws IOException {
        JSONObject gz = pin.optJSONObject("gz"), tarInfo = pin.optJSONObject("tar");
        if (gz == null) throw new IOException(Tr.t("APK 里的工具包清单坏了"));
        String name = gz.optString("file"), sha = gz.optString("sha256");
        long size = gz.optLong("bytes");
        File done = new File(env.files, name);
        lastBase = pin.optString("base"); lastSha = sha;
        lastTarSha = tarInfo != null ? tarInfo.optString("sha256", null) : null;
        long have = reusableBytes(done, size, sha);
        long tarBytes = tarInfo != null ? tarInfo.optLong("bytes", 0) : 0;
        long need = InstallDownload.devkitSpaceNeed(size, have, tarBytes);
        long free = InstallDownload.availableBytes(env.files);
        if (free < need) throw new NoSpace(need, free);
        ui.step(Tr.t("下载来源：") + host(primary));
        ui.step(String.format(Tr.t("下载开发工具包 %.0f MB%s…"), size / 1048576.0, have > 0 && have < size ? String.format(Tr.t("（续传，已有 %.0f MB）"), have / 1048576.0) : ""));
        File f = download(primary, alt, done, size, sha);
        ui.step(Tr.t("✓ sha256 与清单一致"));
        return f;
    }

    static String host(String url) { return InstallDownload.host(url); }

    /** 存储空间不够：消息直接给用户看，写清要多少、还剩多少 */
    static final class NoSpace extends InstallDownload.NoSpace {
        NoSpace(long need, long free) { super(need, free); }
    }

    static long reusableBytes(File done, long size, String sha) { return InstallDownload.reusableBytes(done, size, sha); }

    File download(String url, File done, long size, String sha) throws IOException { return download(url, (String) null, done, size, sha); }
    File download(String url, String alt, File done, long size, String sha) throws IOException { return download(url, new String[]{ alt }, done, size, sha); }
    File download(String url, String[] alts, File done, long size, String sha) throws IOException {
        File f = downloader.download(url, alts, done, size, sha);
        lastHost = downloader.lastHost();
        return f;
    }

    static long monoMs() { return InstallDownload.monoMs(); }
    static long probe(String url, long size) { return InstallDownload.probe(url, size); }
    static byte[] httpGetSmall(String url) throws IOException { return InstallDownload.httpGetSmall(url); }
    static byte[] httpGetSmall(String url, int timeoutMs) throws IOException { return InstallDownload.httpGetSmall(url, timeoutMs); }
    static boolean ghProxyEnabled(File files) { return InstallDownload.ghProxyEnabled(files); }
    boolean ghProxyEnabled() { return downloader.ghProxyEnabled(); }
    static String ghProxy(String url) { return InstallDownload.ghProxy(url); }
    static boolean rangeOk(String url) { return InstallDownload.rangeOk(url); }
    static String sha256(File f) throws IOException { return InstallDownload.sha256(f); }

    static final class SlowException extends InstallDownload.SlowException { SlowException(String m) { super(m); } }

    static final class Slow extends InstallDownload.Slow {
        Slow() { super(); }
        Slow(long startMs) { super(startMs); }
        @Override protected InstallDownload.SlowException newSlowException(String m) { return new SlowException(m); }
    }

    // ── devkit 安装、换名与恢复事务 ─────────────────────────────────────
    File usrNew() { return new File(env.files, "usr.new"); }
    File usrOld() { return new File(env.files, "usr.old"); }
    /** 卸载工具包时先换名到这里再删：不能借用 usr.old，那是 recover() 眼里「退回旧版」的信号 */
    File usrTrash() { return new File(env.files, "usr.trash"); }

    void installDevkit(String source) throws IOException { installDevkit(source, lastBase, lastSha, lastTarSha); }

    /** @param base/sha/tarSha 这份工具包来自哪个 Release、gz 与 tar 的 sha256（本地文件安装时可为 null）—— 写进 .devkit-ok，更新检查拿它比 */
    void installDevkit(String source, String base, String sha, String tarSha) throws IOException {
        File f = new File(source);
        // 本地文件没给 sha：自己算一个。已装记录里有了内容身份，更新检查才不会把它误认成别的版本
        if (sha == null) { ui.step(Tr.t("计算工具包校验和…")); sha = sha256(f); }
        installDevkit(new FileInputStream(f), f.length(), source.endsWith(".gz"), base, sha, tarSha);
    }

    String[] scanLocal(Source src, long total) throws IOException { return InstallerAssetStage.scanLocal(src, total, ui); }

    /** 从流解包安装。tarSha 非空时边解边核，对不上整个丢掉、旧工具包不动（读两遍之间文件被换掉也拦得住） */
    void installDevkit(InputStream raw, long total, boolean gzip, String base, String sha, String tarSha) throws IOException {
        ui.step(Tr.t("解包开发工具包…"));
        File tmp = usrNew();
        InstallerAssetStage.clearDirSlot(tmp);
        tmp.mkdirs();
        String got = extractInto(tmp, raw, total, gzip, tarSha);
        JSONObject p = new JSONObject();
        try { p.put("base", base == null ? "" : base).put("sha256", sha == null ? "" : sha).put("tarSha256", got); }
        catch (JSONException ignored) { /* 字段拼装异常忽略 */ }
        write(new File(tmp, PENDING), p + "\n");
        swapIn(tmp);
        finish();
    }

    String extractInto(File dir, InputStream raw, long total, boolean gzip, String tarSha) throws IOException {
        return InstallerAssetStage.extractInto(dir, raw, total, gzip, tarSha, ui);
    }

    /** 装模块化工具包（首装，或整包 / 旧快照换成这一份）。 */
    void installModules(byte[] mjBytes, Collection<String> want, String base, String identity, boolean mirrorFirst) throws IOException {
        JSONObject mj;
        try { mj = new JSONObject(new String(mjBytes, StandardCharsets.UTF_8)); } catch (JSONException e) { throw new IOException(Tr.t("模块清单坏了"), e); }
        List<JSONObject> order = moduleOrder(mj, want);
        long dl = 0, unpacked = 0;
        for (JSONObject m : order) {
            JSONObject gz = m.optJSONObject("gz"), tar = m.optJSONObject("tar");
            if (gz == null || tar == null) throw new IOException(Tr.t("模块清单坏了"));
            File have = new File(env.files, gz.optString("file"));
            // 已落盘但内容不对的模块包也要重下（E-08）：以前只要文件在就按 0 算，低估最多单个模块（最大 164 MB）
            dl += gz.optLong("bytes") - reusableBytes(have, gz.optLong("bytes"), gz.optString("sha256"));
            unpacked += tar.optLong("bytes");
        }
        // 峰值：还要下的 + 已下的压缩包（解完一块删一块，按全部算）+ 解开后的全部 + 余量
        long need = Math.max(0, dl) + unpacked + (400L << 20);
        long free = new android.os.StatFs(env.files.getPath()).getAvailableBytes();
        if (free < need) throw new NoSpace(need, free);
        String tag = base.replaceAll("/+$", ""); tag = tag.substring(tag.lastIndexOf('/') + 1);
        List<File> gzs = new ArrayList<>();
        for (JSONObject m : order) {
            JSONObject gz = m.optJSONObject("gz");
            String file = gz.optString("file"), gh = base + file, mirror = DEVKIT_MIRROR == null ? null : DEVKIT_MIRROR + tag + "/" + file;
            ui.step(Tr.f("下载模块「{0}」{1} MB…", moduleName(m), String.valueOf(gz.optLong("bytes") >> 20)));
            gzs.add(download(mirrorFirst ? mirror : gh, mirrorFirst ? gh : mirror, new File(env.files, file), gz.optLong("bytes"), gz.optString("sha256")));
        }
        File tmp = usrNew();
        InstallerAssetStage.clearDirSlot(tmp);
        tmp.mkdirs();
        JSONArray ids = new JSONArray();
        for (int i = 0; i < order.size(); i++) {
            JSONObject m = order.get(i);
            ui.step(Tr.f("解包「{0}」…", moduleName(m)));
            File gz = gzs.get(i);
            extractInto(tmp, new FileInputStream(gz), gz.length(), true, m.optJSONObject("tar").optString("sha256"));
            ids.put(m.optString("id"));
        }
        write(new File(tmp, MODULES_JSON), new String(mjBytes, StandardCharsets.UTF_8));
        JSONObject p = new JSONObject();
        try { p.put("base", base).put("sha256", identity == null ? "" : identity).put("modules", ids).put("snapshot", mj.optString("snapshot")); }
        catch (JSONException ignored) { /* 字段拼装异常忽略 */ }
        write(new File(tmp, PENDING), p + "\n");
        swapIn(tmp);
        finish();
        for (File gz : gzs) gz.delete();          // 解完就删
    }

    /** 两次换名把新版换上；第二次失败就把旧版换回来 */
    private void swapIn(File tmp) throws IOException {
        File old = usrOld();
        InstallerAssetStage.clearDirSlot(old);
        if (InstallerAssetStage.existsEntry(env.usr)) {
            try { InstallerAssetStage.renameOrThrow(env.usr, old, env.usr.getPath()); }
            catch (IOException e) { deleteTree(tmp); throw e; }
        }
        try {
            InstallerAssetStage.renameOrThrow(tmp, env.usr, tmp.getPath());
        } catch (IOException e) {
            if (InstallerAssetStage.existsEntry(old)) {
                try { Os.rename(old.getPath(), env.usr.getPath()); } catch (Exception ignored) { /* 回滚失败交由 recover 处理 */ }
            }
            throw e;
        }
    }

    /** 基础块和给出的各模块依次跑 first-run，再按改动时间剔除本机校验基线（见 pruneManifest）。返回各模块的目录 */
    private List<File> firstRuns(List<JSONObject> modList, long since) throws IOException {
        ui.step(Tr.t("首次运行配置…"));
        int rc = run(env.bin("bash").getPath(), new File(env.usr, "libexec/devkit/first-run.sh").getPath());
        if (rc != 0) ui.step(Tr.f("（first-run 返回 {0}，不影响使用）", rc));
        List<File> modDirs = new ArrayList<>();
        for (JSONObject m : modList) {
            File dir = new File(env.usr, m.optString("dir"));
            modDirs.add(dir);
            File fr = new File(dir, "first-run.sh");
            if (fr.isFile()) {
                ui.step(Tr.f("「{0}」首次配置…", moduleName(m)));
                int r2 = run(env.bin("bash").getPath(), fr.getPath());
                if (r2 != 0) ui.step(Tr.f("（first-run 返回 {0}，不影响使用）", r2));
            }
        }
        // Guile 的编译缓存必须比源码新（哪怕包里两者同一秒），否则 gdb 启动时陷入重编译死循环
        run(env.bin("bash").getPath(), "-c", "find \"$PREFIX/lib/guile\" -name '*.go' -exec touch {} + 2>/dev/null; true");
        InstallerCarryHelper.pruneManifest(env, ui, new File(env.usr, MANIFEST), new File(env.usr, LOCAL_MANIFEST), since);
        for (File dir : modDirs) InstallerCarryHelper.pruneManifest(env, ui, new File(dir, "MANIFEST"), new File(dir, "MANIFEST.local"), since);
        return modDirs;
    }

    /** 换名之后的几步。可重入：中途被打断，下次启动 recover() 会再跑一遍 */
    void finish() throws IOException {
        File old = usrOld(), pend = new File(env.usr, PENDING);
        JSONObject p = new JSONObject();
        try { p = new JSONObject(new String(Files.readAllBytes(pend.toPath()), StandardCharsets.UTF_8)); }
        catch (Exception ignored) { /* 缺失或损坏 pending 按空对象继续 */ }
        if (old.isDirectory()) carryOverOnce(old, sameDevkit(old, p), p.optString("sha256", ""));
        new File(env.usr, "tmp").mkdirs();
        env.home.mkdirs();
        // 模块化：其余各块按依赖顺序跑自己的 first-run，再写 .ok（网关据此认「已装」）
        List<JSONObject> modList = new ArrayList<>();
        JSONArray mods = p.optJSONArray("modules");
        JSONObject mj = readModules();
        if (mods != null && mj != null) for (int i = 0; i < mods.length(); i++) {
            JSONObject m = moduleById(mj, mods.optString(i));
            if (m != null && !"base".equals(m.optString("kind"))) modList.add(m);
        }
        long now = System.currentTimeMillis(), since = Math.min(now, pend.lastModified() > 0 ? pend.lastModified() : now) - 2000;
        try { Updater u = Updater.peek(); if (u != null && u.ctx != null) new GwRuntime(u.ctx, env).ensure(false, null); } catch (Throwable ignored) { /* 单元测试或无 Context 环境跳过预种，起网关时再补 */ }
        DevkitCrossPkgRelocator.RelocateStats stats = DevkitCrossPkgRelocator.relocateFreshInstall(env.usr, env.files, env.home, env.pkg);
        DevkitCrossPkgRelocator.verifyFreshRelocationCommitted(env.usr, env.pkg, stats); writeResolvConf();
        List<File> modDirs = firstRuns(modList, since);
        for (File dir : modDirs) write(new File(dir, ".ok"), "{\"at\":" + System.currentTimeMillis() + "}\n");
        try { p.put("at", System.currentTimeMillis()); } catch (JSONException ignored) { /* 时间戳字段异常忽略 */ }
        write(new File(env.usr, ".devkit-ok"), p + "\n");       // 从这一刻起才算装好
        pend.delete();
        new File(env.files, CARRY_TRY).delete();
        if (old.exists()) { ui.step(Tr.t("清理旧版本…")); deleteTree(old); }
    }

    /**
     * carryOver 只试一次（群友报修，0.4.17 魅族 18 / Flyme）：进去之前落个标记，上一次带着标记死了，
     * 这次就不搬了 —— 旧目录整个换名留给用户（一次顶层 rename），工具包照常装完。
     */
    private void carryOverOnce(File old, boolean keepComponents, String identity) throws IOException {
        File tryF = new File(env.files, CARRY_TRY);
        if (tryF.exists()) {
            carrySkipped = true;
            File kept = new File(env.files, CARRY_KEPT);
            if (kept.exists()) deleteTree(kept);      // 更早留下的那份：工具包已经又换过一版，没用了
            boolean ok = old.renameTo(kept);
            ui.step(ok ? Tr.f("上次搬你自己装的 pip / npm 包时卡住了，这次跳过；原来的目录留在 {0}", kept.getPath())
                       : Tr.t("上次搬你自己装的 pip / npm 包时卡住了，这次跳过"));
            tryF.delete();
            return;
        }
        try (FileOutputStream o = new FileOutputStream(tryF)) {
            o.write(("{\"at\":" + System.currentTimeMillis() + "}\n").getBytes(StandardCharsets.UTF_8));
            o.getFD().sync();                          // 要在卡住之前落到盘上，否则下次看不见
        }
        carryOver(old, env.usr, env.files, keepComponents, identity, ui);
        tryF.delete();
    }

    /** 卸载开发工具包（设置页「卸载」）：删 usr、组件记录与暂存目录，home 不动。 */
    void uninstallDevkit() throws IOException {
        File trash = usrTrash();
        InstallerAssetStage.clearDirSlot(trash);
        if (InstallerAssetStage.existsEntry(env.usr)) InstallerAssetStage.renameOrThrow(env.usr, trash, env.usr.getPath());
        ui.step(Tr.t("删除开发工具包文件…"));
        deleteTree(trash);
        deleteTree(new File(env.files, "components"));
        deleteTree(new File(env.files, "devkit-stage"));
    }

    /** 卸载删到一半被打断留下的 usr.trash，及此前换名让位留下的 *.stuck-*：启动时顺手清理 */
    void dropTrash() {
        deleteTree(usrTrash());
        File[] stuck = env.files.listFiles((d, n) -> n.startsWith("usr.old.stuck-") || n.startsWith("usr.trash.stuck-") || n.startsWith("usr.new.stuck-"));
        if (stuck != null) for (File f : stuck) deleteTree(f);
    }

    /** 卸载 CLI：删掉已装版本并记下「用户卸了」（不再自动装回）。登录、会话与设置不动 */
    void uninstallClaude() throws IOException {
        if (CodexFirstRunHelper.isCodexEngine()) CodexFirstRunHelper.uninstallCodex(env);
        else { write(env.claudeOffFlag(), "{\"at\":" + System.currentTimeMillis() + "}\n"); deleteTree(new File(env.home, ".local/share/hachineo/agy")); }
    }

    /** 有没有上次中断留下要收拾的东西。只看不动 —— 没有就别去停网关 */
    boolean needsRecovery() {
        File neu = usrNew(), old = usrOld();
        return neu.exists() || old.exists() || new File(env.usr, PENDING).isFile();
    }

    boolean recover() throws IOException {
        File neu = usrNew(), old = usrOld();
        boolean did = false;
        recovered = null;
        // 断在两次换名之间：旧版已换下、新版（校验过的）还没换上
        if (!InstallerAssetStage.existsEntry(env.usr) && neu.isDirectory() && new File(neu, PENDING).isFile()) {
            InstallerAssetStage.renameOrThrow(neu, env.usr, neu.getPath());
            did = true;
            recovered = Tr.t("两次换名之间被打断：把已校验的新版换上");
        }
        if (new File(env.usr, PENDING).isFile()) {
            ui.step(Tr.t("上次的开发工具包更新被打断了，接着完成…"));
            finish();
            recovered = (recovered == null ? "" : recovered + Tr.t("；")) + Tr.t("上次更新在收尾阶段被打断：重跑首次配置并写好校验基线");
            if (carrySkipped) recovered += Tr.t("；上次搬用户自装包时卡住，这次跳过，旧目录留在 usr.old-kept");
            return true;
        }
        if (!env.usr.exists() && old.isDirectory()) { old.renameTo(env.usr); did = true; recovered = Tr.t("新版没换上：退回旧版"); }   // 新版没成：退回旧版
        if (neu.exists()) { deleteTree(neu); did = true; recovered = (recovered == null ? "" : recovered + Tr.t("；")) + Tr.t("删掉解到一半的新版"); }   // 解到一半的残骸
        if (old.exists() && new File(env.usr, ".devkit-ok").isFile() && !DevkitCrossPkgRelocator.needsMigration(env.usr, env.pkg)) deleteTree(old);
        return did;
    }

    /** glibc 版程序（官方 Claude Code / Codex）解析域名靠它；安卓没有 /etc/resolv.conf */
    private void writeResolvConf() throws IOException {
        File etc = new File(env.usr, "glibc/etc");
        etc.mkdirs();
        write(new File(etc, "resolv.conf"), "nameserver 8.8.8.8\nnameserver 1.1.1.1\nnameserver 223.5.5.5\n");
        File hosts = new File(etc, "hosts"); if (!hosts.exists()) write(hosts, "127.0.0.1 localhost\n::1 localhost\n");
        DevkitCrossPkgRelocator.ensureGlibcShortSymlink(env.files, env.pkg);
    }

    // ── 官方 CLI 安装与子进程运行 ────────────────────────────────────────
    /** ver：stable / latest / 具体版本号 —— 按设置里选的装，别先装个 stable 再让自动更新换掉（白下一次约 275 MB） */
    void installClaude(File script, String ver) throws IOException {
        ui.step(Tr.t("从官方渠道下载 Antigravity CLI (agy)…"));
        int rc = run(env.bin("bash").getPath(), script.getPath(), ver);
        if (rc != 0 || !env.claudeReady()) throw new IOException(Tr.f("Antigravity CLI 安装失败（rc={0}）", rc));
    }

    int run(String... cmd) throws IOException {
        ProcessBuilder pb = env.proc(cmd);
        // MIG-30：网关令牌文件的位置不交给安装子进程（纵深防御，fix-G 跟进 #1）。
        pb.environment().remove("CCAPP_TOKEN_FILE");
        pb.directory(env.home);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            for (String l; (l = r.readLine()) != null; ) {
                // 脚本用 "@progress 已下 总量" 报进度：画进度条，不进日志
                if (l.startsWith("@progress ")) {
                    String[] p2 = l.split(" ");
                    try { ui.bytes(Long.parseLong(p2[1]), Long.parseLong(p2[2])); } catch (Exception ignored) { /* 畸形进度行忽略 */ }
                    continue;
                }
                ui.step(l);
            }
            return p.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } finally {
            try { p.getOutputStream().close(); } catch (IOException ignored) { /* 忽略收尾关闭错误 */ }
            if (p.isAlive()) p.destroyForcibly();
        }
    }

    // ── 委托 InstallerCarryHelper / InstallerAssetStage ─────────────────
    static List<JSONObject> moduleOrder(JSONObject mj, Collection<String> want) throws IOException { return InstallerCarryHelper.moduleOrder(mj, want); }
    static String moduleName(JSONObject m) { return InstallerCarryHelper.moduleName(m); }
    static String formatModuleName(String id, String kind, String base, boolean zh) { return InstallerCarryHelper.formatModuleName(id, kind, base, zh); }
    JSONObject readModules() { return InstallerCarryHelper.readModules(env.usr); }
    static JSONObject moduleById(JSONObject mj, String id) { return InstallerCarryHelper.moduleById(mj, id); }
    JSONObject verifyDevkit(boolean full) throws Exception { return InstallerCarryHelper.verifyDevkit(env, ui, full); }
    static boolean sameDevkit(File old, JSONObject pending) { return InstallerCarryHelper.sameDevkit(old, pending); }
    static void carryOver(File old, File neu, File filesDir, boolean keepComponents, String identity, Progress ui) { InstallerCarryHelper.carryOver(old, neu, filesDir, keepComponents, identity, ui); }
    static void untar(InputStream in, File root, String strip, TarFs fs) throws IOException { InstallerAssetStage.untar(in, root, strip, fs); }
    static boolean isSymlinkPath(File f) { return InstallerAssetStage.isSymlinkPath(f); }
    static boolean hasSymlinkBetween(File root, File f) { return InstallerAssetStage.hasSymlinkBetween(root, f); }
    static String hex(byte[] d) { return InstallerAssetStage.hex(d); }
    static void write(File f, String s) throws IOException { InstallerAssetStage.write(f, s); }
    static void deleteTree(File f) { InstallerAssetStage.deleteTree(f); }
}
