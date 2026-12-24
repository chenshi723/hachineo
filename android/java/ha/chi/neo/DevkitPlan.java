package ha.chi.neo;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 不可变开发工具包安装/更新/修复计划快照（R-94，自 Updater 抽离）：
 * - 供 checkDevkit、repair 与启动期 staged 恢复共用同一份无副作用投影，消除双路径字段漂移；
 * - 仅承载已解析的归档元信息与可选模块快照：字节数组进出均做防御性复制、列表不可变；
 * - 实例零 Android / org.json / Item / Activity / Thread 持有：锁、占位、代次、验证策略与事务提交仍由 Updater 独占。
 */
final class DevkitPlan {
    private static final Pattern TAG_RE = Pattern.compile("/download/([^/]+)/?$");
    static final long SPACE_MARGIN_BYTES = 300L << 20;

    /** 整包（devkit.lock.json / devkit-pin.json）已解析字段的不可变值对象 */
    static final class ArchiveSpec {
        final String tag;
        final String base;
        final String gzFile;
        final String gzSha;
        final long gzBytes;
        final boolean hasTar;
        final String tarSha;
        final long tarBytes;
        final String mirrorAlt;

        ArchiveSpec(
            String tag,
            String base,
            String gzFile,
            String gzSha,
            long gzBytes,
            boolean hasTar,
            String tarSha,
            long tarBytes,
            String mirrorAlt
        ) {
            this.base = base == null ? "" : base;
            this.tag = (tag != null && !tag.isEmpty()) ? tag : tagOf(this.base);
            this.gzFile = Objects.requireNonNull(gzFile, "gzFile");
            this.gzSha = Objects.requireNonNull(gzSha, "gzSha");
            this.gzBytes = gzBytes;
            this.hasTar = hasTar;
            this.tarSha = hasTar ? tarSha : null;
            this.tarBytes = hasTar ? tarBytes : 0L;
            this.mirrorAlt = mirrorAlt;
        }
    }

    /** 已验签/已核对的模块化清单快照（字节数组进出复制，ID 列表不可变） */
    static final class ModulesSnapshot {
        private final byte[] modulesJson;
        final String modSha;
        final List<String> moduleIds;
        final long downloadBytes;
        final long unpackedBytes;
        final File manifestFile;

        ModulesSnapshot(
            byte[] modulesJson,
            String modSha,
            Collection<String> moduleIds,
            long downloadBytes,
            long unpackedBytes,
            File manifestFile
        ) {
            Objects.requireNonNull(modulesJson, "modulesJson");
            this.modulesJson = Arrays.copyOf(modulesJson, modulesJson.length);
            this.modSha = Objects.requireNonNull(modSha, "modSha");
            List<String> copy = new ArrayList<>();
            if (moduleIds != null) {
                for (String id : moduleIds) {
                    if (id != null) copy.add(id);
                }
            }
            this.moduleIds = Collections.unmodifiableList(copy);
            this.downloadBytes = downloadBytes;
            this.unpackedBytes = unpackedBytes;
            this.manifestFile = Objects.requireNonNull(manifestFile, "manifestFile");
        }

        byte[] modulesBytes() {
            return Arrays.copyOf(modulesJson, modulesJson.length);
        }

        int modulesByteLength() {
            return modulesJson.length;
        }
    }

    /** 模块目录条目投影，供纯 JVM 校验升级/修复时要选装哪些模块 */
    static final class ModuleCandidate {
        final String id;
        final String kind;
        final boolean inFull;

        ModuleCandidate(String id, String kind, boolean inFull) {
            this.id = id == null ? "" : id;
            this.kind = kind == null ? "" : kind;
            this.inFull = inFull;
        }
    }

    final String tag;
    final String base;
    final String sha;
    final String tarSha;
    final long size;
    final long need;
    final String url;
    final String alt;
    final File file;
    final ModulesSnapshot modules;

    private DevkitPlan(
        String tag,
        String base,
        String sha,
        String tarSha,
        long size,
        long need,
        String url,
        String alt,
        File file,
        ModulesSnapshot modules
    ) {
        this.tag = tag == null ? "" : tag;
        this.base = base == null ? "" : base;
        this.sha = sha;
        this.tarSha = tarSha;
        this.size = size;
        this.need = need;
        this.url = url;
        this.alt = alt;
        this.file = Objects.requireNonNull(file, "file");
        this.modules = modules;
    }

    /** 从 devkit.lock.json / devkit-pin.json 投影为不可变 ArchiveSpec（不持有原 JSONObject） */
    static ArchiveSpec archiveFromLock(JSONObject lock, String base, String tag, String mirrorBase) throws JSONException {
        JSONObject gz = lock.getJSONObject("gz");
        JSONObject tar = lock.optJSONObject("tar");
        String gzFile = gz.getString("file");
        return new ArchiveSpec(
            tag,
            base,
            gzFile,
            gz.getString("sha256"),
            gz.getLong("bytes"),
            tar != null,
            tar != null ? tar.optString("sha256", null) : null,
            tar != null ? tar.optLong("bytes") : 0L,
            devkitMirror(base, gzFile, mirrorBase)
        );
    }

    /** 构造整包计划（无 tar 元信息时按 gz 体积 4 倍估算解压需求，与历史语义一致） */
    static DevkitPlan forArchive(ArchiveSpec archive, File filesDir) {
        Objects.requireNonNull(archive, "archive");
        Objects.requireNonNull(filesDir, "filesDir");
        long needBytes = archive.hasTar ? archive.tarBytes : archive.gzBytes * 4L;
        return new DevkitPlan(
            archive.tag,
            archive.base,
            archive.gzSha,
            archive.tarSha,
            archive.gzBytes,
            needBytes,
            archive.base + archive.gzFile,
            archive.mirrorAlt,
            new File(filesDir, archive.gzFile),
            null
        );
    }

    /**
     * 统一计划投影入口（checkDevkit 与 repair 共用）：
     * - modules == null 时返回整包计划；
     * - modules != null 时保留整包身份字段（tag/base/sha/tarSha/url/alt），并将下载体积、解压需求与目标清单文件切换为模块快照。
     */
    static DevkitPlan project(ArchiveSpec archive, File filesDir, ModulesSnapshot modules) {
        DevkitPlan basePlan = forArchive(archive, filesDir);
        if (modules == null) return basePlan;
        return new DevkitPlan(
            basePlan.tag,
            basePlan.base,
            basePlan.sha,
            basePlan.tarSha,
            modules.downloadBytes,
            modules.unpackedBytes,
            basePlan.url,
            basePlan.alt,
            modules.manifestFile,
            modules
        );
    }

    /** 构造模块快照并统一命名落盘文件为 filesDir/modules-<tag>.json */
    static ModulesSnapshot modulesSnapshot(
        byte[] modulesJson,
        String modSha,
        Collection<String> moduleIds,
        long downloadBytes,
        long unpackedBytes,
        File filesDir,
        String tag
    ) {
        Objects.requireNonNull(filesDir, "filesDir");
        String safeTag = tag == null ? "" : tag;
        return new ModulesSnapshot(
            modulesJson,
            modSha,
            moduleIds,
            downloadBytes,
            unpackedBytes,
            new File(filesDir, "modules-" + safeTag + ".json")
        );
    }

    /** 启动期从纯值参数恢复 devkitStaged 计划（供纯 JVM 单测直接调用） */
    static DevkitPlan fromStaged(
        String base,
        String sha,
        String tarSha,
        long size,
        String mirrorAlt,
        File stagedFile,
        byte[] modulesJson,
        String modSha,
        Collection<String> moduleIds
    ) {
        Objects.requireNonNull(stagedFile, "stagedFile");
        String safeBase = base == null ? "" : base;
        String tag = tagOf(safeBase);
        ModulesSnapshot mod = modSha != null
            ? new ModulesSnapshot(modulesJson, modSha, moduleIds, size, 0L, stagedFile)
            : null;
        return new DevkitPlan(
            tag,
            safeBase,
            sha,
            tarSha,
            size,
            0L,
            safeBase + stagedFile.getName(),
            mirrorAlt,
            stagedFile,
            mod
        );
    }

    /** 启动期从 devkitStaged JSON 与落盘文件恢复计划；文件缺失或长度不符返回 null */
    static DevkitPlan fromStagedJson(JSONObject st, String mirrorBase) throws JSONException, IOException {
        if (st == null) return null;
        File f = new File(st.optString("file", "/nonexistent"));
        long size = st.optLong("size");
        if (!f.isFile() || f.length() != size) return null;
        String base = st.getString("base");
        String sha = st.getString("sha256");
        String tarSha = st.optString("tarSha256", null);
        byte[] modBytes = null;
        String modSha = null;
        List<String> modIds = null;
        if (st.has("modSha")) {
            modBytes = Files.readAllBytes(f.toPath());
            modSha = st.getString("modSha");
            modIds = new ArrayList<>();
            JSONArray ids = st.optJSONArray("moduleIds");
            for (int i = 0; ids != null && i < ids.length(); i++) modIds.add(ids.getString(i));
        }
        return fromStaged(base, sha, tarSha, size, devkitMirror(base, f.getName(), mirrorBase), f, modBytes, modSha, modIds);
    }

    /** 将已下好的工具包计划序列化为 devkitStaged 持久化 JSON（与 fromStagedJson 保持单一口径） */
    static JSONObject toStagedJson(
        File file,
        String base,
        String sha,
        String tarSha,
        String modSha,
        List<String> moduleIds
    ) throws JSONException {
        JSONObject st = new JSONObject()
            .put("file", file.getPath())
            .put("base", base)
            .put("sha256", sha)
            .put("size", file.length())
            .put("tarSha256", tarSha == null ? "" : tarSha);
        if (modSha != null && moduleIds != null) {
            st.put("modSha", modSha).put("moduleIds", new JSONArray(moduleIds));
        }
        return st;
    }

    boolean isModular() {
        return modules != null;
    }

    byte[] modulesBytes() {
        return modules == null ? null : modules.modulesBytes();
    }

    String modSha() {
        return modules == null ? null : modules.modSha;
    }

    List<String> moduleIds() {
        return modules == null ? null : modules.moduleIds;
    }

    String formattedSizeMb() {
        return formatSizeMb(size);
    }

    long requiredSpaceBytes() {
        return requiredSpaceBytes(size, need);
    }

    static long requiredSpaceBytes(long downloadSize, long unpackedNeed) {
        return downloadSize + (unpackedNeed > 0 ? unpackedNeed : downloadSize * 4L) + SPACE_MARGIN_BYTES;
    }

    static String formatSizeMb(long bytes) {
        return String.format(Locale.ROOT, "%.0f MB", bytes / 1048576.0);
    }

    static String tagOf(String base) {
        Matcher m = TAG_RE.matcher(base == null ? "" : base);
        return m.find() ? m.group(1) : "";
    }

    static String releaseBaseUrl(String repo, String tag) {
        return "https://github.com/" + repo + "/releases/download/" + tag + "/";
    }

    static String devkitMirror(String base, String file, String mirrorBase) {
        return mirrorBase == null ? null : mirrorBase + tagOf(base) + "/" + file;
    }

    static boolean isCompatible(String appPkg, int expectedCompat, String targetPkg, int actualCompat) {
        if (appPkg == null || targetPkg == null || actualCompat != expectedCompat) return false;
        if (appPkg.equals(targetPkg)) return true;
        return (AppConfig.APP_PKG.equals(appPkg) || "ha.chi.codnexture".equals(appPkg))
            && AppConfig.MAIN_PKG.equals(targetPkg);
    }

    /** 校验 modules.json 的 release 归属：带 release 字段时须匹配当前 tag，否则须匹配 APK 内置钉子的 modules.sha256 */
    static boolean isModulesReleaseAllowed(
        boolean hasReleaseField,
        String manifestRelease,
        String expectedTag,
        String manifestSha,
        String pinnedModulesSha
    ) {
        if (hasReleaseField) {
            return expectedTag != null && !expectedTag.isEmpty() && expectedTag.equals(manifestRelease);
        }
        return pinnedModulesSha != null && !pinnedModulesSha.isEmpty() && pinnedModulesSha.equals(manifestSha);
    }

    /** 本地 gz / tar 的 sha256 对照 lock 清单认出归属版本，不匹配返回 null */
    static JSONObject matchLock(JSONObject lock, String sha, String base) {
        if (lock == null || sha == null) return null;
        JSONObject gz = lock.optJSONObject("gz");
        JSONObject tar = lock.optJSONObject("tar");
        String gzSha = gz != null ? gz.optString("sha256") : "";
        String tarSha = tar != null ? tar.optString("sha256") : "";
        if (!sha.equals(gzSha) && !sha.equals(tarSha)) return null;
        try {
            return new JSONObject()
                .put("tag", tagOf(base))
                .put("base", base)
                .put("target", lock.optString("target"))
                .put("compat", lock.optInt("compat", 1))
                .put("sha256", gzSha)
                .put("tarSha256", tarSha);
        } catch (JSONException e) {
            return null;
        }
    }

    /** 新模块清单里可供续用的分块键集合（file:sha256） */
    static Set<String> reusableModuleFiles(JSONObject mj) {
        Set<String> s = new HashSet<>();
        if (mj == null) return s;
        JSONArray all = mj.optJSONArray("modules");
        if (all == null) return s;
        for (int i = 0; i < all.length(); i++) {
            JSONObject item = all.optJSONObject(i);
            JSONObject gz = item == null ? null : item.optJSONObject("gz");
            if (gz != null && !gz.optString("file").isEmpty() && !gz.optString("sha256").isEmpty()) {
                s.add(gz.optString("file") + ":" + gz.optString("sha256"));
            }
        }
        return s;
    }

    /** 对比旧模块清单与要保留的新清单，筛出可安全删除的旧分块文件名 */
    static List<String> obsoleteModuleFileNames(JSONObject oldMj, JSONObject keepMj) {
        List<String> out = new ArrayList<>();
        if (oldMj == null) return out;
        Set<String> keep = reusableModuleFiles(keepMj);
        JSONArray all = oldMj.optJSONArray("modules");
        for (int i = 0; all != null && i < all.length(); i++) {
            JSONObject item = all.optJSONObject(i);
            JSONObject gz = item == null ? null : item.optJSONObject("gz");
            if (gz == null) continue;
            String fn = gz.optString("file");
            if (!fn.isEmpty() && !keep.contains(fn + ":" + gz.optString("sha256"))) out.add(fn);
        }
        return out;
    }

    /**
     * 计算应选装的模块 ID 列表：
     * - 未安装模块化清单（整包老用户升级）：取新清单里所有 kind="module" 且 full=true 的条目（排除后增 full=false 扩展模块）；
     * - 已有模块化清单：仅保留新清单里 kind="module" 且在当前已装集合（目录存在 .ok）内的条目（缺组件时不补装未装模块）。
     */
    static List<String> selectModuleIds(
        List<ModuleCandidate> catalog,
        Set<String> installedIds,
        boolean hasInstalledManifest
    ) {
        List<String> ids = new ArrayList<>();
        if (catalog == null) return Collections.unmodifiableList(ids);
        for (ModuleCandidate c : catalog) {
            if (c == null || !"module".equals(c.kind) || c.id.isEmpty()) continue;
            if (!hasInstalledManifest) {
                if (c.inFull) ids.add(c.id);
                continue;
            }
            if (installedIds != null && installedIds.contains(c.id)) ids.add(c.id);
        }
        return Collections.unmodifiableList(ids);
    }

    /** 从新旧 modules.json 与 usr 目录投影当前应安装的模块 ID 列表 */
    static List<String> selectInstalledModuleIds(JSONObject newMj, JSONObject curMj, File usrDir) {
        List<ModuleCandidate> catalog = new ArrayList<>();
        Set<String> installed = new HashSet<>();
        Map<String, String> curDirById = new HashMap<>();
        if (curMj != null) {
            JSONArray curAll = curMj.optJSONArray("modules");
            for (int i = 0; curAll != null && i < curAll.length(); i++) {
                JSONObject m = curAll.optJSONObject(i);
                if (m != null && !m.optString("id").isEmpty()) {
                    curDirById.put(m.optString("id"), m.optString("dir"));
                }
            }
        }
        JSONArray all = newMj == null ? null : newMj.optJSONArray("modules");
        for (int i = 0; all != null && i < all.length(); i++) {
            JSONObject m = all.optJSONObject(i);
            if (m == null) continue;
            String id = m.optString("id");
            String kind = m.optString("kind");
            catalog.add(new ModuleCandidate(id, kind, m.optBoolean("full", true)));
            if (curMj != null && "module".equals(kind)) {
                String dir = curDirById.get(id);
                if (dir != null && new File(usrDir, dir + "/.ok").isFile()) installed.add(id);
            }
        }
        return selectModuleIds(catalog, installed, curMj != null);
    }

    /** 汇总已排序模块列表的下载字节与解压字节 */
    static long[] sumModuleSizes(List<JSONObject> ordered) throws JSONException {
        long dl = 0L;
        long need = 0L;
        if (ordered != null) {
            for (JSONObject m : ordered) {
                dl += m.getJSONObject("gz").optLong("bytes");
                need += m.getJSONObject("tar").optLong("bytes");
            }
        }
        return new long[] { dl, need };
    }

    /** 解析 modules.json 原文字节为 JSONObject（供 clearStagedDevkit 保留判断使用） */
    static JSONObject parseJsonBytesOrNull(byte[] raw) {
        if (raw == null) return null;
        try {
            return new JSONObject(new String(raw, StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            /* 解析失败时退回 null，按不保留旧分块处理 */
            return null;
        }
    }
}
