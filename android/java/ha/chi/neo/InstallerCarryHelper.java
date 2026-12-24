package ha.chi.neo;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Installer 的模块化依赖闭包、用户自装包迁移（carryOver）与完整性 MANIFEST 校验/裁剪助手。
 * 从 Installer.java 拆出以控制根包单文件体积，所有路径归属判定与跨包镜像校验逻辑保持 100% 等价。
 */
final class InstallerCarryHelper {
    private InstallerCarryHelper() {}

    // ── 模块依赖闭包与显示名 ─────────────────────────────────────────────
    /** 依赖闭包，按依赖顺序（基础块在最前）。不认识的 id 抛错 */
    static List<JSONObject> moduleOrder(JSONObject mj, Collection<String> want) throws IOException {
        Map<String, JSONObject> by = new LinkedHashMap<>();
        JSONArray all = mj.optJSONArray("modules");
        if (all == null) throw new IOException(Tr.t("模块清单坏了"));
        for (int i = 0; i < all.length(); i++) { JSONObject m = all.optJSONObject(i); if (m != null) by.put(m.optString("id"), m); }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        List<String> todo = new ArrayList<>();
        for (JSONObject m : by.values()) if (m.optBoolean("required")) todo.add(m.optString("id"));
        todo.addAll(want);
        for (String id : todo) addWithDeps(by, id, out, new HashSet<>());
        List<JSONObject> r = new ArrayList<>();
        for (String id : out) r.add(by.get(id));
        return r;
    }

    private static void addWithDeps(Map<String, JSONObject> by, String id, Set<String> out, Set<String> path) throws IOException {
        if (out.contains(id)) return;
        JSONObject m = by.get(id);
        if (m == null) throw new IOException(Tr.f("模块清单里没有：{0}", id));
        if (!path.add(id)) throw new IOException(Tr.f("模块依赖成环：{0}", id));
        JSONArray d = m.optJSONArray("deps");
        if (d != null) for (int i = 0; i < d.length(); i++) addWithDeps(by, d.optString(i), out, path);
        out.add(id);
    }

    static String moduleName(JSONObject m) {
        String id = m.optString("id");
        JSONObject n = m.optJSONObject("name");
        boolean zh = Tr.lang().startsWith("zh");
        String s = null;
        if (n != null) {
            s = n.optString(zh ? "zh" : "en", "");
            if (s.isEmpty()) s = n.optString("zh", "");
        }
        return formatModuleName(id, m.optString("kind"), s, zh);
    }

    /** 多个共享运行库（lib-clang / lib-guile / lib-libllvm / lib-openjdk-21）默认同名，按 id 后缀区分 */
    static String formatModuleName(String id, String kind, String base, boolean zh) {
        String s = (base == null || base.isEmpty()) ? id : base;
        if ("shared".equals(kind) && id != null && id.startsWith("lib-") && id.length() > 4) {
            String tag = id.substring(4);
            if (s != null && !s.contains(tag)) s = zh ? s + "（" + tag + "）" : s + " (" + tag + ")";
        }
        return s;
    }

    /** 已装工具包的 modules.json；整包工具包没有，返回 null */
    static JSONObject readModules(File usrDir) {
        try { return new JSONObject(new String(Files.readAllBytes(new File(usrDir, Installer.MODULES_JSON).toPath()), StandardCharsets.UTF_8)); }
        catch (Exception e) { return null; }
    }

    static JSONObject moduleById(JSONObject mj, String id) {
        JSONArray a = mj.optJSONArray("modules");
        if (a != null) for (int i = 0; i < a.length(); i++) { JSONObject m = a.optJSONObject(i); if (m != null && id.equals(m.optString("id"))) return m; }
        return null;
    }

    // ── 完整性：MANIFEST 裁剪与核对 ─────────────────────────────────────
    /**
     * 本机校验基线：包里的清单 + first-run 的改动。postinst 会删掉个别文件（剔除），也会现场重写一些
     * （例如 git-delta 重新生成补全脚本 —— 按改动时间认出来，按实际内容重记）。tar 里的文件保留了打包时的
     * 修改时间，first-run 写过的才是现在的时间，所以拿 since 一比就分得开。
     */
    static void pruneManifest(Env env, Installer.Progress ui, File man, File out, long since) {
        if (!man.isFile()) return;
        try {
            StringBuilder sb = new StringBuilder();
            int dropped = 0, rebased = 0;
            DevkitNestedMirrorRelocator.MirrorSpec mirrorSpec = DevkitNestedMirrorRelocator.buildMirrorSpec(env.usr, env.pkg);
            for (String l : Files.readAllLines(man.toPath(), StandardCharsets.UTF_8)) {
                String[] f = l.split(" ", 3);
                if (f.length != 3) continue;
                String rel = DevkitNestedMirrorRelocator.resolveExistingFileRel(env.usr, mirrorSpec, f[2]);
                if (!rel.equals(f[2])) l = f[0] + " " + f[1] + " " + rel;
                File file = new File(env.usr, rel);
                if (!file.isFile()) { dropped++; continue; }
                if (file.lastModified() >= since) {
                    String h = InstallDownload.sha256(file);
                    if (!h.equals(f[0])) { l = h + " " + file.length() + " " + rel; rebased++; }
                }
                sb.append(l).append('\n');
            }
            InstallerAssetStage.write(out, sb.toString());
            if (dropped + rebased > 0 && ui != null) ui.step(Tr.f("（首次配置删掉 {0} 个、改写 {1} 个文件，校验基线已按实际情况记下）", dropped, rebased));
        } catch (IOException e) {
            if (ui != null) ui.step(Tr.f("（校验基线没写成：{0}）", e.getMessage()));
        }
    }

    /** 用户可能自己动的地方：配置、pip / npm 装的包。改了不算坏，只有"缺了"才算 */
    private static boolean userTouchable(String rel) {
        return rel.startsWith("etc/") || rel.startsWith("glibc/etc/") || rel.startsWith("var/")
            || rel.matches("lib/python3\\.\\d+/site-packages/.*") || rel.startsWith("lib/node_modules/");
    }

    /**
     * 核对已装工具包。full=false 只看文件在不在（几秒）；full=true 逐个算 sha256（一两分钟）。
     * 核对前先执行轻量幂等嵌套镜像自愈，若首遍仍发现嵌套镜像路径缺失则深度自愈后复核一遍，避免误判 damaged。
     */
    static JSONObject verifyDevkit(Env env, Installer.Progress ui, boolean full) throws Exception {
        return DevkitNestedMirrorRelocator.verifyWithMirrorHeal(env.usr, env.pkg, saw -> verifyDevkitPass(env, ui, full, saw));
    }

    private static JSONObject verifyDevkitPass(Env env, Installer.Progress ui, boolean full, boolean[] sawMirrorMissing) throws Exception {
        JSONObject r = new JSONObject();
        List<String> lines = DevkitNestedMirrorRelocator.readVerifyManifestLines(env.usr, readModules(env.usr));
        if (lines == null) return r.put("manifest", false);
        int missing = 0, changed = 0, i = 0;
        long bytes = 0, doneBytes = 0;
        for (String l : lines) { String[] f = l.split(" ", 3); if (f.length == 3) bytes += Long.parseLong(f[1]); }
        JSONArray samples = new JSONArray();
        for (String l : lines) {
            String[] f = l.split(" ", 3);
            if (f.length != 3) continue;
            i++;
            String rel = f[2];
            long size = Long.parseLong(f[1]);
            File file = new File(env.usr, rel);
            boolean bad = false, gone = false;
            if (!userTouchable(rel)) {
                gone = !file.isFile();
                if (gone) {
                    missing++; bad = true;
                    if (sawMirrorMissing != null && DevkitNestedMirrorRelocator.looksLikeMirrorPath(rel)) sawMirrorMissing[0] = true;
                } else if (full && (file.length() != size || !f[0].equals(InstallDownload.sha256(file)))) { changed++; bad = true; }
            }
            if (bad && samples.length() < 12) samples.put((gone ? Tr.t("缺失 ") : Tr.t("改动 ")) + rel);
            doneBytes += full ? size : 0;
            if ((i & 255) == 0 && ui != null) ui.bytes(full ? doneBytes : i, full ? bytes : lines.size());
        }
        return r.put("manifest", true).put("total", i).put("missing", missing).put("changed", changed).put("samples", samples);
    }

    // ── 用户自装包迁移（carryOver）───────────────────────────────────────
    /**
     * 新旧是不是同一版工具包（修复、核对页「修补」都是同版本重装）：看旧目录 .devkit-ok 与这次 .devkit-pending 的 sha256。
     * 同一版时组件照样能用，要跟着搬过去；旧标识读不出（损坏/缺失）按同版本处理，宁可多搬。
     */
    static boolean sameDevkit(File old, JSONObject pending) {
        String neu = pending.optString("sha256", "");
        if (neu.isEmpty()) return false;
        try {
            JSONObject ok = new JSONObject(new String(Files.readAllBytes(new File(old, ".devkit-ok").toPath()), StandardCharsets.UTF_8));
            return neu.equals(ok.optString("sha256", ""));
        } catch (Exception e) { return true; }
    }

    /** 跨升级保护目录：位于 files/ 下（不在 usr/ 内），保留旧 usr/.devkit-reloc-backups 中用户唯一冲突恢复依据。 */
    static final String PRESERVED_RELOC_BACKUP_DIR = "devkit-reloc-backups";

    static boolean isInternalRelocArtifact(String rel, String name) {
        if (rel == null || name == null) return false;
        if (rel.equals(DevkitCrossPkgRelocator.TX_STATE_FILE)
            || rel.equals(DevkitCrossPkgRelocator.CONFLICT_BACKUP_DIR)
            || rel.startsWith(DevkitCrossPkgRelocator.CONFLICT_BACKUP_DIR + "/")
            || rel.equals(Installer.PENDING)
            || rel.equals(".devkit-relocated")
            || rel.equals(".devkit-reloc.lock")
            || rel.startsWith(DevkitCrossPkgRelocator.MARKER_V2)) {
            return true;
        }
        return name.startsWith(".reloc-tmp-") || name.startsWith(".reloc-lnk-");
    }

    /**
     * carryOver 的实体。静态、只收目录：回归测试直接调，不用造 Android Context。
     * identity 是本版工具包的身份（.devkit-pending 的 sha256）；keepComponents 时只认领这个身份上的组件记录。
     */
    static void carryOver(File old, File neu, File filesDir, boolean keepComponents, String identity, Installer.Progress ui) {
        // 先将旧工具包中的跨包重定位冲突备份安全保留至 files/devkit-reloc-backups，防止收尾删除 usr.old 时误删用户唯一恢复依据
        preserveRelocBackups(old, neu, filesDir);
        // 组件记录 / 包内 MANIFEST 认领的路径：同一版重装时要跟着搬；换版本时要当旧工具包的东西删掉。
        Set<String> compFiles = new HashSet<>();
        addComponents(compFiles, old, filesDir, keepComponents ? identity : null);
        Set<String> owned = new HashSet<>();
        // dpkg 清单：写的是 /data/data/<包名>/files/usr/…，而 env.usr 是 /data/user/0/…：只比 usr/ 之后的相对路径。
        File[] lists = new File(old, "var/lib/dpkg/info").listFiles((d, n) -> n.endsWith(".list"));
        if (lists != null) for (File l : lists) {
            // 同一版重装：组件自己带的包清单不算底座的，否则它列的文件全被留在旧目录里删掉
            if (keepComponents && compFiles.contains("var/lib/dpkg/info/" + l.getName())) continue;
            try {
                for (String line : Files.readAllLines(l.toPath())) addOwned(owned, line);
            } catch (IOException ignored) { /* 单个清单读取失败跳过 */ }
        }
        // 底座与各模块自己的清单（MANIFEST 行是「sha 大小 相对路径」，FILES 是纯路径）
        addManifest(owned, new File(old, Installer.MANIFEST));
        addManifest(owned, new File(old, Installer.LOCAL_MANIFEST));
        addPaths(owned, new File(old, "libexec/devkit/FILES"));
        File[] ms = new File(old, "libexec/devkit/modules").listFiles();
        if (ms != null) for (File m : ms) {
            addPaths(owned, new File(m, "FILES"));
            for (String f : new String[]{"MANIFEST", "MANIFEST.local"}) addManifest(owned, new File(m, f));
        }
        // 换版本：组件文件是旧工具包上的，不能搬（新工具包里的同名文件也照旧不覆盖）；同一版重装：不认领，留给 moveUser 搬
        if (!keepComponents) owned.addAll(compFiles);
        // 整棵都没人认领的目录一次 rename 搬走，不用逐个文件走（lib / share 下动辄几万个文件）
        Set<String> ownedDirs = new HashSet<>();
        for (String rel : owned) for (int i = rel.lastIndexOf('/'); i > 0; i = rel.lastIndexOf('/', i - 1)) ownedDirs.add(rel.substring(0, i));
        int n = moveUser(old, neu, "", owned, ownedDirs);
        if (n > 0 && ui != null) ui.step(Tr.f("保留了你自己装进工具包的 {0} 项", n));
    }

    /** 组件认领的路径：包内 MANIFEST + 界面那边的安装记录（files/components/<id>.json 的 files / shared）。 */
    private static void addComponents(Set<String> owned, File old, File filesDir, String onlyBase) {
        File[] cs = new File(old, "libexec/devkit/components").listFiles();
        if (cs != null) for (File cmp : cs) addManifest(owned, new File(cmp, "MANIFEST"));
        File[] recs = new File(filesDir, "components").listFiles((d, n) -> n.endsWith(".json"));
        if (recs != null) for (File r : recs) {
            try {
                JSONObject j = new JSONObject(new String(Files.readAllBytes(r.toPath()), StandardCharsets.UTF_8));
                if (onlyBase != null) {
                    String base = j.optString("base", "");
                    if (!base.isEmpty() && !base.equals(onlyBase)) continue;
                }
                for (String k : new String[]{"files", "shared"}) {
                    JSONArray a = j.optJSONArray(k);
                    if (a != null) for (int i = 0; i < a.length(); i++) addOwned(owned, a.optString(i, ""));
                }
            } catch (Exception ignored) { /* 畸形组件记录忽略 */ }
        }
    }

    /** 清单里的一行 → 相对 $PREFIX 的路径：绝对路径取出 /files/usr/ 之后的部分，去掉 ./ 与结尾的 / */
    private static void addOwned(Set<String> owned, String line) {
        if (line == null) return;
        line = line.trim();
        int i = line.indexOf("/files/usr/");
        if (i >= 0) line = line.substring(i + 11);
        else if (line.startsWith("./")) line = line.substring(2);
        while (line.endsWith("/")) line = line.substring(0, line.length() - 1);
        if (line.isEmpty() || line.startsWith("/") || line.contains("../")) return;
        owned.add(line);
    }

    /** MANIFEST 格式：每行「sha256 大小 相对路径」（路径里允许有空格，取剩下的全部） */
    private static void addManifest(Set<String> owned, File f) {
        try {
            for (String line : Files.readAllLines(f.toPath())) {
                String[] p = line.split(" ", 3);
                if (p.length == 3) addOwned(owned, p[2]);
            }
        } catch (Exception ignored) { /* 缺失或不可读清单忽略 */ }
    }

    /** FILES 格式：每行一个相对路径 */
    private static void addPaths(Set<String> owned, File f) {
        try { for (String line : Files.readAllLines(f.toPath())) addOwned(owned, line); }
        catch (Exception ignored) { /* 缺失或不可读清单忽略 */ }
    }

    /** 将 old/.devkit-reloc-backups 里的普通备份文件安全转移至 files/devkit-reloc-backups（不跟随软链、不覆盖已有备份、空目录不落盘）。 */
    static int preserveRelocBackups(File old, File neu, File filesDir) {
        if (old == null) return 0;
        File srcRoot = new File(old, DevkitCrossPkgRelocator.CONFLICT_BACKUP_DIR);
        if (!srcRoot.exists() || isSym(srcRoot) || !srcRoot.isDirectory()) return 0;
        File dstRoot = filesDir != null ? new File(filesDir, PRESERVED_RELOC_BACKUP_DIR)
            : (neu != null ? new File(neu, DevkitCrossPkgRelocator.CONFLICT_BACKUP_DIR) : null);
        if (dstRoot == null) return 0;
        if (dstRoot.exists() && (isSym(dstRoot) || !dstRoot.isDirectory())) return 0;
        return preserveRelocBackupDir(srcRoot, dstRoot, "");
    }

    private static boolean isSym(File f) {
        return f != null && (Files.isSymbolicLink(f.toPath()) || InstallerAssetStage.isSymlink(f));
    }

    private static boolean hasSymBetween(File root, File target) {
        if (root == null || target == null) return false;
        java.nio.file.Path r = root.toPath().toAbsolutePath().normalize();
        java.nio.file.Path cur = target.toPath().toAbsolutePath().normalize();
        while (cur != null && !cur.equals(r)) {
            if (Files.isSymbolicLink(cur)) return true;
            cur = cur.getParent();
        }
        return Files.isSymbolicLink(r);
    }

    private static boolean containsInternalRelocArtifact(File dir) {
        File[] kids = dir.listFiles();
        if (kids == null) return false;
        for (File k : kids) {
            String name = k.getName();
            if (name.startsWith(".reloc-tmp-") || name.startsWith(".reloc-lnk-")) return true;
            if (!isSym(k) && k.isDirectory() && containsInternalRelocArtifact(k)) return true;
        }
        return false;
    }

    private static int preserveRelocBackupDir(File srcRoot, File dstRoot, String relDir) {
        File cur = relDir.isEmpty() ? srcRoot : new File(srcRoot, relDir);
        File[] kids = cur.listFiles();
        if (kids == null) return 0;
        int preserved = 0;
        for (File k : kids) {
            if (isSym(k)) continue;
            String rel = relDir.isEmpty() ? k.getName() : relDir + "/" + k.getName();
            if (k.isDirectory()) {
                preserved += preserveRelocBackupDir(srcRoot, dstRoot, rel);
                continue;
            }
            if (!k.isFile()) continue;
            File dst = uniqueBackupTarget(dstRoot, rel);
            File parent = dst.getParentFile();
            if (parent != null) parent.mkdirs();
            if (hasSymBetween(dstRoot, dst)) continue;
            if (DevkitCrossPkgRelocator.tryMoveEntryNoSymlinkRename(k, dst)) {
                preserved++;
                continue;
            }
            try {
                Files.copy(k.toPath(), dst.toPath());
                if (dst.isFile() && dst.length() == k.length()) {
                    k.delete();
                    preserved++;
                }
            } catch (IOException ignored) { /* 保留失败时保持原件留在旧目录，不静默丢弃 */ }
        }
        return preserved;
    }

    private static File uniqueBackupTarget(File dstRoot, String rel) {
        File candidate = new File(dstRoot, rel);
        if (!candidate.exists() && !isSym(candidate)) return candidate;
        for (int idx = 1; idx < 10_000; idx++) {
            File alt = new File(dstRoot, rel + ".prev-" + idx);
            if (!alt.exists() && !isSym(alt)) return alt;
        }
        return new File(dstRoot, rel + ".prev-" + System.nanoTime());
    }

    /** 搬 old 里没人认领的文件到 neu。整棵没人认领、新工具包也没有同名的目录一次 rename；同名的目录下钻，只搬里面多出来的 */
    private static int moveUser(File old, File neu, String relDir, Set<String> owned, Set<String> ownedDirs) {
        File[] kids = new File(old, relDir).listFiles();
        if (kids == null) return 0;
        int n = 0;
        for (File k : kids) {
            String rel = relDir.isEmpty() ? k.getName() : relDir + "/" + k.getName();
            // 安装器与重定位内部文件：tmp、完成标记、清单、事务账本与冲突备份目录，以及各模块的 .ok / MANIFEST.local
            // 绝不当作用户自装文件搬进新 usr（冲突备份已单独安全保留至 files/devkit-reloc-backups）。dpkg 数据库也不搬
            if (rel.equals("tmp") || rel.equals(".devkit-ok") || rel.equals(".devkit-manifest")
                || isInternalRelocArtifact(rel, k.getName())
                || rel.equals("var/lib/dpkg") || rel.equals("libexec/devkit/modules.json")
                || (rel.startsWith("libexec/devkit/modules/") && (rel.endsWith("/.ok") || rel.endsWith("/MANIFEST.local")))) continue;
            // 解释器小版本变了：编译过的扩展搬过去也加载不了，整棵 lib/python3.X 不动（和以前的 site-packages 口径一致）
            if (rel.matches("lib/python3\\.\\d+") && !new File(neu, rel).isDirectory()) continue;
            boolean dir = k.isDirectory() && !isSym(k);
            boolean mine = !owned.contains(rel) && !(dir && ownedDirs.contains(rel));
            File to = new File(neu, rel);
            if (mine && !to.exists() && !isSym(to) && (!dir || !containsInternalRelocArtifact(k))) {
                File p = to.getParentFile();
                if (p != null) p.mkdirs();
                if (DevkitCrossPkgRelocator.tryMoveEntryNoSymlinkRename(k, to)) { n++; continue; }
            }
            if (dir) n += moveUser(old, neu, rel, owned, ownedDirs);
        }
        return n;
    }
}
