package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** ProjectModels 同包纯 JVM JSON 解码辅助（零 android.* / org.json.* 依赖）。 */
final class ProjectModelParsers {
    private ProjectModelParsers() {}

    static ProjectModels.ProjectsListData parseProjectsList(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        List<ProjectModels.ProjectSummary> projects = new ArrayList<>();
        for (Object o : MiniJson.asArr(root.get("projects"))) {
            ProjectModels.ProjectSummary p = parseProjectSummary(MiniJson.asObj(o));
            if (!p.id().isEmpty()) projects.add(p);
        }
        List<String> colors = new ArrayList<>();
        for (Object o : MiniJson.asArr(root.get("colors"))) {
            if (o instanceof String s) {
                String c = ProjectModels.sanitizeColor(s);
                if (!c.isEmpty()) colors.add(c);
            }
        }
        return new ProjectModels.ProjectsListData(projects, MiniJson.str(root, "workspace", ""), colors);
    }

    static ProjectModels.ProjectSummary parseProjectSummary(Map<String, Object> m) {
        if (m == null || m.isEmpty()) {
            return new ProjectModels.ProjectSummary("", "", "", "", "", "", "", "", 0L, true, 0, 0L, 0);
        }
        return new ProjectModels.ProjectSummary(
            MiniJson.str(m, "id", ""),
            MiniJson.str(m, "name", ""),
            MiniJson.str(m, "path", ""),
            MiniJson.str(m, "color", ""),
            MiniJson.str(m, "provider", ""),
            MiniJson.str(m, "model", ""),
            MiniJson.str(m, "effort", ""),
            MiniJson.str(m, "perm", ""),
            MiniJson.numTimestampMs(m, "created", 0L),
            MiniJson.bool(m, "exists", true),
            MiniJson.numInt(m, "sessions", 0),
            MiniJson.numTimestampMs(m, "lastAt", 0L),
            MiniJson.numInt(m, "memory", 0));
    }

    static ProjectModels.ProjectDetail parseProjectDetail(String json, boolean isCodex) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        ProjectModels.ProjectSummary proj = parseProjectSummary(MiniJson.asObj(root.get("project")));
        List<ProjectModels.ProjectSession> sessions = new ArrayList<>();
        for (Object o : MiniJson.asArr(root.get("sessions"))) {
            Map<String, Object> sm = MiniJson.asObj(o);
            String sid = MiniJson.str(sm, "id", "");
            if (sid.isEmpty()) continue;
            Object rawPin = sm.get("pinned");
            long pinned = rawPin instanceof Boolean b
                ? (b ? 1L : 0L)
                : MiniJson.numTimestampMs(sm, "pinned", 0L);
            sessions.add(new ProjectModels.ProjectSession(
                sid,
                MiniJson.str(sm, "title", ""),
                MiniJson.numTimestampMs(sm, "mtime", 0L),
                pinned));
        }
        List<ProjectModels.ProjectFile> files = new ArrayList<>();
        for (Object o : MiniJson.asArr(root.get("files"))) {
            Map<String, Object> fm = MiniJson.asObj(o);
            String name = MiniJson.str(fm, "name", "");
            if (!name.isEmpty()) {
                files.add(new ProjectModels.ProjectFile(
                    name,
                    MiniJson.bool(fm, "dir", false),
                    MiniJson.numLong(fm, "size", 0L),
                    MiniJson.str(fm, "kind", "")));
            }
        }
        List<String> mcp = new ArrayList<>();
        for (Object o : MiniJson.asArr(root.get("mcp"))) {
            if (o instanceof String s && !s.isEmpty()) mcp.add(s);
        }
        String mcpFile = ProjectModels.joinPath(proj.path(), isCodex ? ".codex/config.toml" : ".mcp.json");
        return new ProjectModels.ProjectDetail(
            proj,
            sessions,
            files,
            mcp,
            mcpFile,
            parseMemoryEntries(root.get("memory")),
            List.of());
    }

    static ProjectModels.ProjectInstr parseProjectInstr(String json, String projectPath, boolean isCodex) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        String p = MiniJson.str(root, "path", "");
        if (p.isEmpty() && projectPath != null && !projectPath.isEmpty()) {
            p = ProjectModels.joinPath(projectPath, isCodex ? "AGENTS.md" : "GEMINI.md");
        }
        return new ProjectModels.ProjectInstr(
            MiniJson.str(root, "text", ""),
            p,
            MiniJson.bool(root, "exists", false),
            "",
            MiniJson.str(root, "targetId", ""),
            MiniJson.str(root, "revision", ""),
            MiniJson.bool(root, "editable", true),
            ProjectInstrModels.parseSources(root.get("sources")));
    }

    static List<ProjectModels.MemoryEntry> parseMemoryList(String json) {
        return parseMemoryEntries(MiniJson.asObj(MiniJson.parse(json)).get("files"));
    }

    static ProjectModels.MemoryContent parseMemoryContent(String json) {
        Map<String, Object> m = MiniJson.asObj(MiniJson.parse(json));
        return new ProjectModels.MemoryContent(
            MiniJson.str(m, "file", ""),
            MiniJson.str(m, "name", ""),
            MiniJson.bool(m, "isIndex", false),
            MiniJson.numLong(m, "size", 0L),
            MiniJson.numTimestampMs(m, "mtime", 0L),
            MiniJson.str(m, "text", ""));
    }

    static ProjectModels.ProviderModelsOption parseProviderModels(String json) {
        Map<String, Object> m = MiniJson.asObj(MiniJson.parse(json));
        List<ProjectModels.ProviderChoice> provs = new ArrayList<>();
        for (Object o : MiniJson.asArr(m.get("providers"))) {
            Map<String, Object> pm = MiniJson.asObj(o);
            String id = MiniJson.str(pm, "id", "");
            if (!id.isEmpty()) {
                provs.add(new ProjectModels.ProviderChoice(
                    id,
                    MiniJson.str(pm, "label", id),
                    MiniJson.str(pm, "labelEn", ""),
                    MiniJson.bool(pm, "usable", false),
                    MiniJson.bool(pm, "hidden", false),
                    MiniJson.str(pm, "defaultModel", "")));
            }
        }
        List<ProjectModels.ModelChoice> models = new ArrayList<>();
        for (Object o : MiniJson.asArr(m.get("models"))) {
            Map<String, Object> mm = MiniJson.asObj(o);
            String id = MiniJson.str(mm, "id", "");
            if (!id.isEmpty()) {
                models.add(new ProjectModels.ModelChoice(id, MiniJson.str(mm, "name", id)));
            }
        }
        List<String> effs = new ArrayList<>();
        for (Object o : MiniJson.asArr(m.get("effortLevels"))) {
            if (o instanceof String s && !s.isEmpty()) effs.add(s);
        }
        return new ProjectModels.ProviderModelsOption(
            MiniJson.str(m, "provider", ""),
            MiniJson.str(m, "listProvider", ""),
            MiniJson.str(m, "globalProvider", ""),
            provs,
            models,
            effs);
    }

    static ProjectModels.SchedBriefData parseSchedBrief(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        List<ProjectModels.SchedTaskBrief> tasks = new ArrayList<>();
        for (Object o : MiniJson.asArr(root.get("tasks"))) {
            Map<String, Object> tm = MiniJson.asObj(o);
            String id = MiniJson.str(tm, "id", "");
            if (id.isEmpty()) continue;
            Map<String, Object> fm = MiniJson.asObj(tm.get("freq"));
            List<Integer> days = new ArrayList<>();
            for (Object d : MiniJson.asArr(fm.get("days"))) {
                if (d instanceof Number n) days.add(n.intValue());
            }
            Object rawDay = fm.get("day");
            String day = rawDay instanceof String s
                ? s
                : (rawDay instanceof Number n ? String.valueOf(n.intValue()) : "");
            ProjectModels.SchedFreq freq = new ProjectModels.SchedFreq(
                MiniJson.str(fm, "kind", ""),
                MiniJson.str(fm, "time", "09:00"),
                days,
                day,
                MiniJson.numInt(fm, "hours", 2),
                MiniJson.str(fm, "from", "00:00"),
                MiniJson.str(fm, "to", "23:59"),
                MiniJson.str(fm, "date", ""),
                MiniJson.str(fm, "cron", ""));
            tasks.add(new ProjectModels.SchedTaskBrief(
                id,
                MiniJson.str(tm, "name", ""),
                MiniJson.str(tm, "projectId", ""),
                MiniJson.bool(tm, "on", false),
                freq,
                MiniJson.numTimestampMs(tm, "nextAt", 0L),
                MiniJson.numInt(tm, "runs", 0)));
        }
        Set<String> sids = new LinkedHashSet<>();
        for (Object o : MiniJson.asArr(root.get("sids"))) {
            if (o instanceof String s && !s.isEmpty()) sids.add(s);
        }
        return new ProjectModels.SchedBriefData(tasks, sids);
    }

    static ProjectModels.CreateProjectData parseCreateProject(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        return new ProjectModels.CreateProjectData(
            parseProjectSummary(MiniJson.asObj(root.get("project"))),
            MiniJson.bool(root, "instrSkipped", false));
    }

    static ProjectModels.ProjectSummary parsePatchedProject(String json) {
        return parseProjectSummary(MiniJson.asObj(MiniJson.asObj(MiniJson.parse(json)).get("project")));
    }

    static String parseWherePath(String json) {
        return MiniJson.str(MiniJson.asObj(MiniJson.parse(json)), "path", "");
    }

    private static List<ProjectModels.MemoryEntry> parseMemoryEntries(Object raw) {
        List<Object> arr = MiniJson.asArr(raw);
        if (arr.isEmpty()) return List.of();
        List<ProjectModels.MemoryEntry> out = new ArrayList<>(arr.size());
        for (Object o : arr) {
            Map<String, Object> m = MiniJson.asObj(o);
            String file = MiniJson.str(m, "file", "");
            if (!file.isEmpty()) {
                out.add(new ProjectModels.MemoryEntry(
                    file,
                    MiniJson.str(m, "name", ""),
                    MiniJson.bool(m, "isIndex", false),
                    MiniJson.numLong(m, "size", 0L),
                    MiniJson.numTimestampMs(m, "mtime", 0L)));
            }
        }
        return out;
    }
}
