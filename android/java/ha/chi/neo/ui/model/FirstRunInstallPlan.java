package ha.chi.neo.ui.model;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 首装模块预设、双持姐妹应用推荐与 `.gh-proxy` 开关持久化模型（纯 JVM、零 Android 依赖）。
 * 依赖展开规则与 InstallerCarryHelper.moduleOrder 保持完全一致：必装模块优先，随后按依赖拓扑展开共享运行库。
 */
public final class FirstRunInstallPlan {
    public enum Preset {
        STANDARD,
        LITE,
        CUSTOM
    }

    public static final String PKG_HACHINEO = "ha.chi.neo";
    public static final String PKG_CODNEXTURE = "ha.chi.codnexture";
    public static final String LABEL_HACHINEO = "HachiNeo";
    public static final String LABEL_CODNEXTURE = "Codnexture";
    public static final String GH_PROXY_FLAG_FILE = ".gh-proxy";

    public static final List<String> STANDARD_OPTIONAL_IDS = List.of("cli", "build");
    public static final List<String> LITE_OPTIONAL_IDS = List.of("cli");

    public record ModuleSpec(
        String id,
        String kind,
        boolean required,
        long gzBytes,
        long installedBytes,
        List<String> deps
    ) {
        public ModuleSpec {
            id = id == null ? "" : id.trim();
            kind = kind == null ? "" : kind.trim();
            gzBytes = Math.max(0L, gzBytes);
            installedBytes = Math.max(0L, installedBytes);
            deps = deps == null ? List.of() : List.copyOf(deps);
        }

        public boolean isShared() {
            return "shared".equals(kind);
        }

        public boolean isSelectableOptional() {
            return !id.isEmpty() && !required && !isShared();
        }
    }

    public record PlanTotals(List<String> resolvedIds, long downloadBytes, long installedBytes) {
        public PlanTotals {
            resolvedIds = resolvedIds == null ? List.of() : List.copyOf(resolvedIds);
            downloadBytes = Math.max(0L, downloadBytes);
            installedBytes = Math.max(0L, installedBytes);
        }
    }

    public record Savings(long downloadSavedBytes, long installedSavedBytes) {
        public Savings {
            downloadSavedBytes = Math.max(0L, downloadSavedBytes);
            installedSavedBytes = Math.max(0L, installedSavedBytes);
        }

        public boolean hasSavings() {
            return downloadSavedBytes > 0L || installedSavedBytes > 0L;
        }
    }

    private FirstRunInstallPlan() {}

    /** 返回当前包名对应的双持姐妹应用包名；未知包名返回空串。 */
    public static String sisterPackageOf(String currentPkg) {
        String p = currentPkg == null ? "" : currentPkg.trim();
        if (PKG_HACHINEO.equals(p)) return PKG_CODNEXTURE;
        if (PKG_CODNEXTURE.equals(p)) return PKG_HACHINEO;
        return "";
    }

    /** 返回当前包名对应的双持姐妹应用显示名；未知包名返回空串。 */
    public static String sisterAppLabelOf(String currentPkg) {
        String p = currentPkg == null ? "" : currentPkg.trim();
        if (PKG_HACHINEO.equals(p)) return LABEL_CODNEXTURE;
        if (PKG_CODNEXTURE.equals(p)) return LABEL_HACHINEO;
        return "";
    }

    /** 未检测到姐妹应用时默认标准开发版；检测到已装姐妹应用时默认推荐轻量日常版（不锁定，可随时切换）。 */
    public static Preset defaultPreset(boolean sisterAppInstalled) {
        return sisterAppInstalled ? Preset.LITE : Preset.STANDARD;
    }

    /** 是否展示双持姐妹应用省空间推荐提示（需已安装姐妹应用且轻量版确实比标准版省空间）。 */
    public static boolean shouldShowSisterHint(boolean sisterAppInstalled, Savings savings) {
        return sisterAppInstalled && savings != null && savings.installedSavedBytes() > 0L;
    }

    /** 根据初始勾选与双持状态决定首装界面初始高亮预设。 */
    public static Preset initialPreset(
        Collection<String> initialSelected, Collection<ModuleSpec> catalog, boolean sisterAppInstalled
    ) {
        if (initialSelected == null || initialSelected.isEmpty()) {
            return defaultPreset(sisterAppInstalled);
        }
        Preset matched = matchPreset(initialSelected, catalog);
        if (sisterAppInstalled && matched == Preset.STANDARD) {
            return Preset.LITE;
        }
        return matched;
    }

    /** 返回指定预设对应的可选模块 id 集合（自动过滤目录里不存在或非可选的条目）。 */
    public static Set<String> optionalModulesForPreset(Preset preset, Collection<ModuleSpec> catalog) {
        if (preset == null || preset == Preset.CUSTOM) return Collections.emptySet();
        List<String> desired = preset == Preset.LITE ? LITE_OPTIONAL_IDS : STANDARD_OPTIONAL_IDS;
        if (catalog == null || catalog.isEmpty()) {
            return Collections.unmodifiableSet(new LinkedHashSet<>(desired));
        }
        Set<String> available = new HashSet<>();
        for (ModuleSpec spec : catalog) {
            if (spec != null && spec.isSelectableOptional()) {
                available.add(spec.id());
            }
        }
        Set<String> out = new LinkedHashSet<>();
        for (String id : desired) {
            if (available.contains(id)) out.add(id);
        }
        return Collections.unmodifiableSet(out);
    }

    /** 判断当前可选勾选集合命中哪一档预设。 */
    public static Preset matchPreset(Collection<String> selectedIds, Collection<ModuleSpec> catalog) {
        Set<String> normalized = normalizeSelectable(selectedIds, catalog);
        if (normalized.equals(optionalModulesForPreset(Preset.STANDARD, catalog))) {
            return Preset.STANDARD;
        }
        if (normalized.equals(optionalModulesForPreset(Preset.LITE, catalog))) {
            return Preset.LITE;
        }
        return Preset.CUSTOM;
    }

    /** 按与 InstallerCarryHelper.moduleOrder 等价的规则展开必装与传递依赖。 */
    public static List<ModuleSpec> resolveOrder(Collection<ModuleSpec> catalog, Collection<String> selectedIds) {
        if (catalog == null || catalog.isEmpty()) return List.of();
        Map<String, ModuleSpec> byId = new LinkedHashMap<>();
        for (ModuleSpec spec : catalog) {
            if (spec != null && !spec.id().isEmpty()) byId.put(spec.id(), spec);
        }
        LinkedHashSet<String> resolved = new LinkedHashSet<>();
        List<String> todo = new ArrayList<>();
        for (ModuleSpec spec : byId.values()) {
            if (spec.required()) todo.add(spec.id());
        }
        if (selectedIds != null) {
            for (String raw : selectedIds) {
                if (raw != null && !raw.trim().isEmpty()) todo.add(raw.trim());
            }
        }
        for (String id : todo) {
            addWithDeps(byId, id, resolved, new HashSet<>());
        }
        List<ModuleSpec> out = new ArrayList<>(resolved.size());
        for (String id : resolved) {
            out.add(byId.get(id));
        }
        return Collections.unmodifiableList(out);
    }

    /** 计算给定可选模块集合展开依赖后的总下载字节数与安装占用字节数。 */
    public static PlanTotals computeTotals(Collection<ModuleSpec> catalog, Collection<String> selectedIds) {
        List<ModuleSpec> order = resolveOrder(catalog, selectedIds);
        List<String> ids = new ArrayList<>(order.size());
        long dl = 0L;
        long inst = 0L;
        for (ModuleSpec spec : order) {
            ids.add(spec.id());
            dl += spec.gzBytes();
            inst += spec.installedBytes();
        }
        return new PlanTotals(ids, dl, inst);
    }

    /** 计算标准版或轻量版预设展开依赖后的合计体积。 */
    public static PlanTotals computePresetTotals(Collection<ModuleSpec> catalog, Preset preset) {
        return computeTotals(catalog, optionalModulesForPreset(preset, catalog));
    }

    /** 计算轻量日常版相对标准开发版节省的下载量与安装占用。 */
    public static Savings computeLiteSavings(Collection<ModuleSpec> catalog) {
        PlanTotals std = computePresetTotals(catalog, Preset.STANDARD);
        PlanTotals lite = computePresetTotals(catalog, Preset.LITE);
        return new Savings(
            Math.max(0L, std.downloadBytes() - lite.downloadBytes()),
            Math.max(0L, std.installedBytes() - lite.installedBytes())
        );
    }

    /** 读取 files/.gh-proxy 开关状态（缺失、空目录或同名目录一律按关闭处理）。 */
    public static boolean isGhProxyEnabled(File filesDir) {
        return filesDir != null && new File(filesDir, GH_PROXY_FLAG_FILE).isFile();
    }

    /** 写入或删除 files/.gh-proxy 开关文件，并返回落盘后的真实状态。 */
    public static boolean setGhProxyEnabled(File filesDir, boolean enabled) {
        if (filesDir == null) return false;
        File flag = new File(filesDir, GH_PROXY_FLAG_FILE);
        if (enabled) {
            try {
                File parent = flag.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                if (flag.isDirectory()) return false;
                Files.write(flag.toPath(), "1\n".getBytes(StandardCharsets.UTF_8));
            } catch (IOException ignored) { /* 落盘失败时以下方真实文件状态为准 */ }
        } else if (flag.isFile()) {
            flag.delete();
        }
        return isGhProxyEnabled(filesDir);
    }

    private static Set<String> normalizeSelectable(Collection<String> selectedIds, Collection<ModuleSpec> catalog) {
        Set<String> out = new LinkedHashSet<>();
        if (selectedIds == null || selectedIds.isEmpty()) return out;
        if (catalog == null || catalog.isEmpty()) {
            for (String id : selectedIds) {
                if (id != null && !id.trim().isEmpty()) out.add(id.trim());
            }
            return out;
        }
        Set<String> selectable = new HashSet<>();
        for (ModuleSpec spec : catalog) {
            if (spec != null && spec.isSelectableOptional()) selectable.add(spec.id());
        }
        for (String id : selectedIds) {
            if (id != null) {
                String trimmed = id.trim();
                if (selectable.contains(trimmed)) out.add(trimmed);
            }
        }
        return out;
    }

    private static void addWithDeps(
        Map<String, ModuleSpec> byId, String id, Set<String> resolved, Set<String> stack
    ) {
        if (resolved.contains(id)) return;
        ModuleSpec spec = byId.get(id);
        if (spec == null) throw new IllegalArgumentException("Unknown module: " + id);
        if (!stack.add(id)) throw new IllegalArgumentException("Cyclic module dependency: " + id);
        for (String dep : spec.deps()) {
            addWithDeps(byId, dep, resolved, stack);
        }
        stack.remove(id);
        resolved.add(id);
    }
}
