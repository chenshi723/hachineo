package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** ExtCoreModels 同包纯 JVM JSON 解码辅助（零 android.* / org.json.* 依赖）。 */
final class ExtCoreModelParsers {
    private ExtCoreModelParsers() {}

    static ExtCoreModels.ModulesResponse parseModules(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        boolean sup = MiniJson.bool(root, "supported", false);
        boolean mod = MiniJson.bool(root, "modular", false);
        if (!sup || !mod) {
            return new ExtCoreModels.ModulesResponse(sup, mod, "", "", -1L, List.of());
        }
        long free = root.get("free") instanceof Number ? MiniJson.numLong(root, "free", -1L) : -1L;
        List<Object> raw = MiniJson.asArr(root.get("items"));
        List<ExtCoreModels.ModuleItem> items = new ArrayList<>(raw.size());
        for (Object o : raw) {
            Map<String, Object> m = MiniJson.asObj(o);
            String id = MiniJson.str(m, "id", "");
            if (id.isEmpty()) continue;
            Map<String, Object> pm = MiniJson.asObj(m.get("progress"));
            Map<String, Object> ub = MiniJson.asObj(m.get("usedBy"));
            ExtCoreModels.ModProgress prog = pm.isEmpty() ? null : new ExtCoreModels.ModProgress(
                MiniJson.str(pm, "phase", ""),
                MiniJson.numLong(pm, "done", 0L),
                MiniJson.numLong(pm, "total", 0L),
                MiniJson.str(pm, "via", ""),
                MiniJson.str(pm, "current", ""));
            ExtCoreModels.ModUsedBy usedBy = ub.isEmpty() ? ExtCoreModels.ModUsedBy.EMPTY
                : new ExtCoreModels.ModUsedBy(
                    strList(ub.get("modules")),
                    strList(ub.get("components")),
                    strList(ub.get("pkgs")));
            items.add(new ExtCoreModels.ModuleItem(
                id,
                MiniJson.str(m, "kind", ""),
                MiniJson.bool(m, "required", false),
                parseLang(m.get("name")),
                parseLang(m.get("desc")),
                strList(m.get("uses")),
                strList(m.get("deps")),
                strList(m.get("users")),
                strList(m.get("commands")),
                strList(m.get("key")),
                strList(m.get("packages")),
                MiniJson.numLong(m, "download", 0L),
                MiniJson.numLong(m, "installed", 0L),
                MiniJson.numInt(m, "files", 0),
                MiniJson.str(m, "state", "absent"),
                prog,
                MiniJson.str(m, "error", ""),
                usedBy,
                MiniJson.str(m, "sha256", "")));
        }
        return new ExtCoreModels.ModulesResponse(
            true,
            true,
            MiniJson.str(root, "snapshot", ""),
            MiniJson.str(root, "release", ""),
            free,
            List.copyOf(items));
    }

    static ExtCoreModels.ExtOffState parseExtOff(String json) {
        Map<String, Object> r = MiniJson.asObj(MiniJson.parse(json));
        return new ExtCoreModels.ExtOffState(
            Set.copyOf(strList(r.get("comp"))),
            Set.copyOf(strList(r.get("mod"))));
    }

    static ExtCoreModels.ComponentsResponse parseComponents(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        if (!MiniJson.bool(root, "supported", false)) {
            return ExtCoreModels.ComponentsResponse.UNSUPPORTED;
        }
        List<Object> raw = MiniJson.asArr(root.get("items"));
        List<ExtCoreModels.ComponentItem> items = new ArrayList<>(raw.size());
        for (Object o : raw) {
            Map<String, Object> c = MiniJson.asObj(o);
            String id = MiniJson.str(c, "id", "");
            if (id.isEmpty()) continue;
            Map<String, Object> pm = MiniJson.asObj(c.get("progress"));
            Map<String, Object> needs = MiniJson.asObj(c.get("needs"));
            ExtCoreModels.CompProgress prog = pm.isEmpty() ? null : new ExtCoreModels.CompProgress(
                MiniJson.str(pm, "phase", ""),
                MiniJson.numLong(pm, "done", 0L),
                MiniJson.numLong(pm, "total", 0L),
                MiniJson.bool(pm, "files", false),
                MiniJson.str(pm, "via", ""));
            items.add(new ExtCoreModels.ComponentItem(
                id,
                parseLang(c.get("name")),
                parseLang(c.get("desc")),
                MiniJson.str(c, "version", ""),
                MiniJson.numLong(c, "bytes", 0L),
                MiniJson.numLong(c, "installed", 0L),
                MiniJson.bool(c, "available", false),
                MiniJson.str(c, "installedVersion", ""),
                MiniJson.str(c, "state", "absent"),
                prog,
                MiniJson.str(c, "error", ""),
                strList(c.get("bin")),
                MiniJson.str(c, "source", ""),
                MiniJson.bool(c, "signed", true),
                MiniJson.bool(c, "verified", false),
                MiniJson.str(c, "license", ""),
                MiniJson.str(c, "homepage", ""),
                MiniJson.str(needs, "gpu", ""),
                MiniJson.str(c, "category", ""),
                parseDeps(c.get("requires")),
                parseDeps(c.get("usedBy")),
                MiniJson.str(c, "unsupported", "")));
        }
        return new ExtCoreModels.ComponentsResponse(
            true,
            MiniJson.str(root, "devkit", ""),
            MiniJson.str(root, "indexError", ""),
            MiniJson.bool(root, "refreshing", false),
            MiniJson.bool(root, "allowUnsigned", false),
            List.copyOf(items));
    }

    static ExtCoreModels.PurgeInfo parsePurgeInfo(Map<String, Object> root) {
        Map<String, Object> d = MiniJson.asObj(root == null ? null : root.get("data"));
        long bytes = MiniJson.numLong(d, "bytes", 0L);
        return bytes > 0L ? new ExtCoreModels.PurgeInfo(MiniJson.str(d, "path", ""), bytes) : null;
    }

    static ExtCoreModels.GhAuthState parseGhAuth(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        List<ExtCoreModels.GhAccount> accs = new ArrayList<>();
        for (Object o : MiniJson.asArr(root.get("accounts"))) {
            Map<String, Object> a = MiniJson.asObj(o);
            String login = MiniJson.str(a, "login", "");
            if (!login.isEmpty()) {
                accs.add(new ExtCoreModels.GhAccount(
                    login,
                    MiniJson.bool(a, "active", false),
                    MiniJson.bool(a, "ok", false)));
            }
        }
        Map<String, Object> jm = MiniJson.asObj(root.get("job"));
        ExtCoreModels.GhJob job = jm.isEmpty() ? null : new ExtCoreModels.GhJob(
            MiniJson.str(jm, "state", ""),
            MiniJson.str(jm, "code", ""),
            MiniJson.str(jm, "url", ""),
            MiniJson.str(jm, "error", ""),
            jm.get("git") instanceof Boolean b ? b : null);
        return new ExtCoreModels.GhAuthState(
            MiniJson.bool(root, "installed", false),
            List.copyOf(accs),
            job,
            MiniJson.str(root, "error", ""));
    }

    static ExtCoreModels.PluginsResponse parsePlugins(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        if (root.containsKey("ok") && !MiniJson.bool(root, "ok", true)) {
            return new ExtCoreModels.PluginsResponse(false, MiniJson.str(root, "message", ""), List.of());
        }
        List<ExtCoreModels.PluginItem> out = new ArrayList<>();
        for (Object o : MiniJson.asArr(root.get("installed"))) {
            Map<String, Object> p = MiniJson.asObj(o);
            String id = MiniJson.str(p, "id", "");
            if (id.isEmpty()) continue;
            int at = id.indexOf('@');
            String ver = MiniJson.str(p, "version", "");
            out.add(new ExtCoreModels.PluginItem(
                id,
                at > 0 ? id.substring(0, at) : id,
                at > 0 && at + 1 < id.length() ? id.substring(at + 1) : "",
                ver.length() > 16 ? ver.substring(0, 16) : ver,
                MiniJson.str(p, "scope", ""),
                MiniJson.bool(p, "enabled", true),
                MiniJson.str(p, "installedAt", "")));
        }
        return new ExtCoreModels.PluginsResponse(true, "", List.copyOf(out));
    }

    static ExtCoreModels.SkillsResponse parseSkills(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        if (root.containsKey("ok") && !MiniJson.bool(root, "ok", true)) {
            return new ExtCoreModels.SkillsResponse(false, MiniJson.str(root, "message", ""), List.of(), "");
        }
        List<ExtCoreModels.SkillItem> out = new ArrayList<>();
        for (Object o : MiniJson.asArr(root.get("items"))) {
            Map<String, Object> s = MiniJson.asObj(o);
            String dir = MiniJson.str(s, "dir", "");
            if (dir.isEmpty()) continue;
            String name = MiniJson.str(s, "name", dir);
            boolean ro = MiniJson.bool(s, "readonly", false);
            out.add(new ExtCoreModels.SkillItem(
                dir,
                name.isEmpty() ? dir : name,
                MiniJson.str(s, "description", ""),
                MiniJson.str(s, "descEn", ""),
                MiniJson.str(s, "component", ""),
                MiniJson.bool(s, "official", false),
                MiniJson.bool(s, "orphan", false),
                MiniJson.str(s, "source", "claude"),
                ro,
                MiniJson.str(s, "mode", "on"),
                MiniJson.bool(s, "deletable", !ro),
                MiniJson.bool(s, "toggleable", !ro)));
        }
        return new ExtCoreModels.SkillsResponse(
            true,
            "",
            List.copyOf(out),
            MiniJson.str(root, "dir", ""),
            MiniJson.str(root, "revision", ""));
    }

    static ExtCoreModels.SkillImportResult parseSkillImport(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        List<String> dirs = strList(root.get("dirs"));
        if (dirs.isEmpty()) {
            String s = MiniJson.str(root, "dir", "");
            if (!s.isEmpty()) dirs = List.of(s);
        }
        List<ExtCoreModels.SkillImportSkip> skips = new ArrayList<>();
        for (Object o : MiniJson.asArr(root.get("skipped"))) {
            Map<String, Object> sk = MiniJson.asObj(o);
            String nm = MiniJson.str(sk, "name", "");
            if (!nm.isEmpty()) {
                skips.add(new ExtCoreModels.SkillImportSkip(nm, MiniJson.str(sk, "why", "")));
            }
        }
        return new ExtCoreModels.SkillImportResult(
            MiniJson.bool(root, "ok", false),
            MiniJson.str(root, "message", ""),
            dirs,
            List.copyOf(skips));
    }

    private static ExtCoreModels.LangText parseLang(Object raw) {
        if (raw instanceof String s) return new ExtCoreModels.LangText(s, s);
        if (raw instanceof Map<?, ?>) {
            Map<String, Object> m = MiniJson.asObj(raw);
            return new ExtCoreModels.LangText(MiniJson.str(m, "zh", ""), MiniJson.str(m, "en", ""));
        }
        return ExtCoreModels.LangText.EMPTY;
    }

    private static List<ExtCoreModels.CompDep> parseDeps(Object raw) {
        List<Object> arr = MiniJson.asArr(raw);
        if (arr.isEmpty()) return List.of();
        List<ExtCoreModels.CompDep> out = new ArrayList<>(arr.size());
        for (Object o : arr) {
            Map<String, Object> d = MiniJson.asObj(o);
            String id = MiniJson.str(d, "id", "");
            if (!id.isEmpty()) {
                out.add(new ExtCoreModels.CompDep(
                    id,
                    parseLang(d.get("name")),
                    MiniJson.bool(d, "ok", false)));
            }
        }
        return List.copyOf(out);
    }

    private static List<String> strList(Object raw) {
        List<Object> arr = MiniJson.asArr(raw);
        if (arr.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(arr.size());
        for (Object o : arr) {
            if (o instanceof String s && !s.isEmpty()) out.add(s);
        }
        return List.copyOf(out);
    }
}
