package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 扩展页核心纯 JVM 模型与解码器（模块、组件、存储条、GitHub 设备码登录、插件、技能；零 android/org.json 依赖）。 */
public final class ExtCoreModels {
    public static final List<String> SKILL_MODES = List.of("on", "name-only", "user-invocable-only", "off");
    public static final List<String> KNOWN_CATEGORIES = List.of(
        "dev", "office", "media", "science", "eda", "cad", "ai", "gpu", "net", "mcp", "other");
    public static final long MOD_POLL_MS = 1500L, GH_POLL_MS = 2000L, GH_THROTTLE_MS = 30_000L;

    public record LangText(String zh, String en) {
        public static final LangText EMPTY = new LangText("", "");
        public String pick(boolean isZh) { return isZh ? (!zh.isEmpty() ? zh : en) : (!en.isEmpty() ? en : zh); }
    }
    public record ModUsedBy(List<String> modules, List<String> components, List<String> pkgs) {
        public static final ModUsedBy EMPTY = new ModUsedBy(List.of(), List.of(), List.of());
        public boolean isEmpty() { return modules.isEmpty() && components.isEmpty() && pkgs.isEmpty(); }
    }
    public record ModProgress(String phase, long done, long total, String via, String current) {}
    public record ModuleItem(
        String id, String kind, boolean required, LangText name, LangText desc, List<String> uses, List<String> deps,
        List<String> users, List<String> commands, List<String> keyCmds, List<String> packages, long download,
        long installed, int files, String state, ModProgress progress, String error, ModUsedBy usedBy, String sha256
    ) {
        public String displayLabel(boolean isZh) {
            String base = name.pick(isZh);
            if (base.isEmpty()) base = id;
            if ("shared".equals(kind) && id.startsWith("lib-") && id.length() > 4) {
                String tag = id.substring(4);
                if (!base.contains(tag)) return isZh ? (base + "（" + tag + "）") : (base + " (" + tag + ")");
            }
            return base;
        }
        public boolean isBusy() { return progress != null || isActiveState(state); }
    }
    public record ModulesResponse(boolean supported, boolean modular, String snapshot, String release, long freeBytes, List<ModuleItem> items) {
        public static final ModulesResponse UNSUPPORTED = new ModulesResponse(false, false, "", "", -1L, List.of());
        public boolean active() { return supported && modular; }
        public int installedCount() { int n = 0; for (ModuleItem m : items) if ("ok".equals(m.state())) n++; return n; }
    }
    public record ExtOffState(Set<String> comp, Set<String> mod) { public static final ExtOffState EMPTY = new ExtOffState(Set.of(), Set.of()); }
    public record CompDep(String id, LangText name, boolean ok) {}
    public record CompProgress(String phase, long done, long total, boolean files, String via) {}
    public record ComponentItem(
        String id, LangText name, LangText desc, String version, long bytes, long installed, boolean available,
        String installedVersion, String state, CompProgress progress, String error, List<String> bin, String source,
        boolean signed, boolean verified, String license, String homepage, String gpuNeed, String category,
        List<CompDep> requires, List<CompDep> usedBy, String unsupported
    ) {
        public boolean isBusy() { return progress != null || isActiveState(state); }
        public String effectiveCategory() { return KNOWN_CATEGORIES.contains(category) ? category : "other"; }
        public String versionDisplay() {
            if (!installedVersion.isEmpty() && !version.isEmpty() && !installedVersion.equals(version)) return installedVersion + " → " + version;
            return !installedVersion.isEmpty() ? installedVersion : version;
        }
        public List<CompDep> missingRequires() {
            List<CompDep> out = new ArrayList<>();
            for (CompDep d : requires) if (!d.ok()) out.add(d);
            return out;
        }
    }
    public record ComponentsResponse(boolean supported, String devkit, String indexError, boolean refreshing, boolean allowUnsigned, List<ComponentItem> items) {
        public static final ComponentsResponse UNSUPPORTED = new ComponentsResponse(false, "", "", false, false, List.of());
    }
    public record PurgeInfo(String path, long bytes) {}
    public record StorageSummary(long modBytes, long compBytes, long freeBytes) {
        public boolean hasData() { return modBytes > 0L || compBytes > 0L; }
        public long totalBytes() { return modBytes + compBytes + Math.max(0L, freeBytes); }
        public static StorageSummary compute(ModulesResponse mods, ComponentsResponse comps) {
            long mb = 0L, cb = 0L, free = -1L;
            if (mods != null && mods.active()) {
                for (ModuleItem m : mods.items()) if ("ok".equals(m.state())) mb += Math.max(0L, m.installed());
                free = mods.freeBytes();
            }
            if (comps != null && comps.supported()) {
                for (ComponentItem c : comps.items()) if (!c.installedVersion().isEmpty() || "ok".equals(c.state())) cb += Math.max(0L, c.installed());
            }
            return new StorageSummary(mb, cb, free);
        }
    }
    public record GhAccount(String login, boolean active, boolean ok) {}
    public record GhJob(String state, String userCode, String verificationUri, String error, Boolean gitOk) {
        public boolean isPolling() { return "starting".equals(state) || "waiting".equals(state); }
        public String effectiveUrl() {
            String u = verificationUri == null ? "" : verificationUri.trim();
            if (u.isEmpty()) return "https://github.com/login/device";
            String lo = u.toLowerCase(Locale.ROOT);
            return (lo.startsWith("https://") || lo.startsWith("http://")) ? u : "";
        }
    }
    public record GhAuthState(boolean installed, List<GhAccount> accounts, GhJob job, String error) {
        public static final GhAuthState NOT_INSTALLED = new GhAuthState(false, List.of(), null, "");
    }
    public record PluginItem(String id, String name, String marketplace, String version, String scope, boolean enabled, String installedAt) {}
    public record PluginsResponse(boolean ok, String message, List<PluginItem> installed) {}
    public record SkillItem(
        String dir, String name, String description, String descEn, String component,
        boolean official, boolean orphan, String source, boolean readonly, String mode,
        boolean deletable, boolean toggleable
    ) {
        public SkillItem(
            String dir, String name, String description, String descEn, String component,
            boolean official, boolean orphan, String source, boolean readonly, String mode
        ) {
            this(dir, name, description, descEn, component, official, orphan, source, readonly, mode, !readonly, !readonly);
        }
        public String effectiveDesc(boolean isZh) { return (!isZh && !descEn.isEmpty()) ? descEn : description; }
        public String categoryTag() {
            if (!component.isEmpty()) return "comp";
            if (official) return "official";
            if (source != null && source.startsWith("plugin")) return "plugin";
            return "user";
        }
        public String normalizedMode() { return SKILL_MODES.contains(mode) ? mode : "on"; }
    }
    public record SkillsResponse(boolean ok, String message, List<SkillItem> items, String dir, String revision) {
        public SkillsResponse(boolean ok, String message, List<SkillItem> items, String dir) { this(ok, message, items, dir, ""); }
    }
    public record SkillImportSkip(String name, String why) {}
    public record SkillImportResult(boolean ok, String message, List<String> dirs, List<SkillImportSkip> skipped) {}

    private ExtCoreModels() {}

    private static boolean isActiveState(String s) {
        return "downloading".equals(s) || "verifying".equals(s) || "installing".equals(s) || "removing".equals(s);
    }

    public static boolean isZhLang(String lang) { return lang == null || lang.isEmpty() || lang.toLowerCase(Locale.ROOT).startsWith("zh"); }

    public static String formatMb(long b) {
        long n = Math.max(0L, b);
        if (n >= 1073741824L) {
            return String.format(Locale.ROOT, "%.1f GB", n / 1073741824.0);
        }
        return Math.max(1L, Math.round(n / 1048576.0)) + " MB";
    }
    public static String formatGb(long b) { long n = Math.max(0L, b); return n >= 107374182400L ? String.format(Locale.ROOT, "%.0f GB", n / 1073741824.0) : formatMb(n); }
    public static String formatSize(long b) {
        long n = Math.max(0L, b);
        if (n < 1024L) return n + " B";
        if (n < 1048576L) return String.format(Locale.ROOT, "%.1f KB", n / 1024.0);
        return n < 1073741824L ? String.format(Locale.ROOT, "%.1f MB", n / 1048576.0) : String.format(Locale.ROOT, "%.2f GB", n / 1073741824.0);
    }

    /** 解析安装模块时需一并拉取的缺失依赖链（按依赖顺序，跳过必装与已装块）。 */
    public static List<ModuleItem> resolveInstallChain(List<ModuleItem> items, String targetId) {
        if (items == null || targetId == null || targetId.isEmpty()) return List.of();
        Map<String, ModuleItem> byId = new LinkedHashMap<>(items.size());
        for (ModuleItem m : items) byId.put(m.id(), m);
        List<ModuleItem> out = new ArrayList<>();
        collectChain(byId, targetId, out, new LinkedHashSet<>());
        return Collections.unmodifiableList(out);
    }

    private static void collectChain(Map<String, ModuleItem> byId, String id, List<ModuleItem> out, Set<String> seen) {
        if (!seen.add(id)) return;
        ModuleItem m = byId.get(id); if (m == null) return;
        for (String depId : m.deps()) collectChain(byId, depId, out, seen);
        if (!m.required() && !"ok".equals(m.state())) out.add(m);
    }
    public static long chainDownloadBytes(List<ModuleItem> chain) {
        long sum = 0L; if (chain != null) for (ModuleItem m : chain) sum += Math.max(0L, m.download()); return sum;
    }
    public static List<String> resolveModUsedByLabels(ModuleItem item, List<ModuleItem> all, boolean isZh) {
        if (item == null || item.usedBy().isEmpty()) return List.of();
        Map<String, ModuleItem> byId = new LinkedHashMap<>(); if (all != null) for (ModuleItem m : all) byId.put(m.id(), m);
        List<String> out = new ArrayList<>();
        for (String mid : item.usedBy().modules()) { ModuleItem m = byId.get(mid); out.add(m != null ? m.displayLabel(isZh) : mid); }
        out.addAll(item.usedBy().components()); for (String pkg : item.usedBy().pkgs()) out.add("pkg " + pkg);
        return out;
    }
    public static long nextComponentPollDelayMs(boolean moving, boolean netErr, boolean refreshing) { return moving ? 1000L : (netErr ? 1500L : (refreshing ? 2000L : 0L)); }

    public static ModulesResponse parseModules(String json) { return ExtCoreModelParsers.parseModules(json); }
    public static ExtOffState parseExtOff(String json) { return ExtCoreModelParsers.parseExtOff(json); }
    public static ComponentsResponse parseComponents(String json) { return ExtCoreModelParsers.parseComponents(json); }
    public static PurgeInfo parsePurgeInfo(Map<String, Object> root) { return ExtCoreModelParsers.parsePurgeInfo(root); }
    public static GhAuthState parseGhAuth(String json) { return ExtCoreModelParsers.parseGhAuth(json); }
    public static PluginsResponse parsePlugins(String json) { return ExtCoreModelParsers.parsePlugins(json); }
    public static SkillsResponse parseSkills(String json) { return ExtCoreModelParsers.parseSkills(json); }
    public static SkillImportResult parseSkillImport(String json) { return ExtCoreModelParsers.parseSkillImport(json); }
}
