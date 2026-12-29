package ha.chi.neo.ui.net;

import android.content.Context;
import android.net.Uri;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.CapsModels;
import ha.chi.neo.ui.model.DrawerCodec;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.ProjectInstrModels;
import ha.chi.neo.ui.model.ProjectModels;
import ha.chi.neo.ui.model.SettingsEnvelope;
import ha.chi.neo.ui.model.SettingsEnvelope.ResponseContract;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.function.Supplier;

/**
 * 原生中栏整页网络客户端（Wave 2A：能力清单 / 权限设置 / MCP 状态 / 书签整页；Wave 3A：项目管理接口）。
 * 零 View / WebView 依赖。
 */
public final class NativePagesClient {
    private static final int TIMEOUT_CAPS_MS = 10_000;
    private static final int TIMEOUT_SETTINGS_MS = 8_000;
    private static final int TIMEOUT_PROJECTS_MS = 12_000;
    private static final int TIMEOUT_PROJECT_GIT_MS = 310_000;
    private static final int TIMEOUT_PROJECT_DEL_DIR_MS = 60_000;
    private static final int TIMEOUT_MODELS_MS = 15_000;

    public record CapsResult(boolean ok, CapsModels.CapsData data, String error) {}
    public record PermStateResult(boolean ok, CapsModels.PermState permState, String error) {}
    public record CapsPermBundle(CapsResult caps, PermStateResult perm) {}
    public record ProjectDetailBundle(ProjectDetailResult detail, ProjectInstrResult instr) {}
    public record McpStatusResult(boolean ok, List<CapsModels.McpServer> servers, String rawOut, String error) {}
    public record BookmarksPageResult(boolean ok, List<DrawerModels.BookmarkItem> items, boolean unreadable, String error) {}
    public record ProjectsListResult(boolean ok, ProjectModels.ProjectsListData data, String error) {}
    public record ProjectDetailResult(boolean ok, ProjectModels.ProjectDetail detail, String error) {}
    public record ProjectInstrResult(boolean ok, ProjectModels.ProjectInstr instr, String error) {}
    public record ProjectOpResult(boolean ok, String error) {}
    public record ProjectPatchResult(boolean ok, ProjectModels.ProjectSummary project, String error) {}
    public record ProjectCreateResult(boolean ok, ProjectModels.ProjectSummary project, boolean instrSkipped, String error) {}
    public record ProjectWhereResult(boolean ok, String path, String error) {}
    public record ProjectMemoryListResult(boolean ok, List<ProjectModels.MemoryEntry> files, String error) {}
    public record ProjectMemoryFileResult(boolean ok, ProjectModels.MemoryContent content, String error) {}
    public record BrowseModelsResult(boolean ok, ProjectModels.ProviderModelsOption option, String error) {}

    private NativePagesClient() {}

    public static CapsResult fetchCapabilities(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(
            ctx, "/api/capabilities", TIMEOUT_CAPS_MS);
        return res.ok() ? parseCapabilitiesBody(res.body()) : new CapsResult(false, null, res.error());
    }

    public static PermStateResult fetchSettingsPermState(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(
            ctx, "/api/settings", TIMEOUT_SETTINGS_MS);
        return res.ok() ? parseSettingsPermBody(res.body()) : new PermStateResult(false, null, res.error());
    }

    /** 并行拉取能力清单与权限设置，避免能力页首开串行等待两个独立 GET。 */
    public static CapsPermBundle fetchCapabilitiesAndPerm(Context ctx) {
        return fetchCapabilitiesAndPermWith(() -> fetchCapabilities(ctx), () -> fetchSettingsPermState(ctx), null);
    }

    static CapsPermBundle fetchCapabilitiesAndPermWith(
        Supplier<CapsResult> capsCall, Supplier<PermStateResult> permCall, ExecutorService exec
    ) {
        var pair = ParallelNet.pair(exec,
            capsCall, () -> new CapsResult(false, null, "?"),
            permCall, () -> new PermStateResult(false, null, "?"));
        return new CapsPermBundle(pair.first(), pair.second());
    }

    public static BookmarksPageResult fetchBookmarksPage(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(
            ctx, "/api/bookmarks", TIMEOUT_CAPS_MS);
        return res.ok() ? parseBookmarksPageBody(res.body()) : new BookmarksPageResult(false, List.of(), false, res.error());
    }

    public static NativeDrawerClient.ExportResult exportBookmarks(Context ctx, List<String> ids) {
        List<String> clean = new ArrayList<>();
        if (ids != null) for (String id : ids) if (id != null && !id.isEmpty()) clean.add(id);
        if (clean.isEmpty()) return new NativeDrawerClient.ExportResult(false, 0, "", false, NativeHostBridge.t("没有可导出的书签"));
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/bookmarks/export", Map.of("ids", clean), 60_000);
        return parseBookmarksExportBody(res.ok(), res.body(), res.error(), clean.size());
    }

    public static NativeDrawerClient.ExportResult parseBookmarksExportBody(boolean httpOk, String body, String transportErr, int fallbackCount) {
        try {
            Object parsed = MiniJson.parse(body);
            if (!(parsed instanceof Map<?, ?>)) return new NativeDrawerClient.ExportResult(false, 0, "", false, safeErr(httpOk ? "invalid response" : transportErr));
            Map<String, Object> m = MiniJson.asObj(parsed);
            Object rawErr = m.get("error");
            boolean hasErr = rawErr != null && (!(rawErr instanceof String s) || !s.trim().isEmpty());
            String errStr = rawErr instanceof String s ? s.trim() : (hasErr ? "invalid error field" : "");
            if (!httpOk || !MiniJson.bool(m, "ok", false) || hasErr) {
                String msg = MiniJson.str(m, "message", errStr.isEmpty() ? transportErr : errStr);
                return new NativeDrawerClient.ExportResult(false, 0, "", false, safeErr(msg));
            }
            Object rawFile = m.get("file");
            if (!(rawFile instanceof String fileStr)) return new NativeDrawerClient.ExportResult(false, 0, "", false, safeErr("missing export file"));
            String file = fileStr.trim();
            if (file.isEmpty() || !file.equals(fileStr) || !file.startsWith("/") || !file.endsWith(".md")
                    || file.contains("..") || file.indexOf('\0') >= 0 || file.indexOf('\n') >= 0 || file.indexOf('\r') >= 0) {
                return new NativeDrawerClient.ExportResult(false, 0, "", false, safeErr("invalid export file"));
            }
            int count = parseStrictNonNegInt(m, "count", Math.max(0, fallbackCount));
            int excerptOnly = parseStrictNonNegInt(m, "excerptOnlyCount", 0);
            int truncatedItems = parseStrictNonNegInt(m, "truncatedItems", 0);
            if (count < 0 || excerptOnly < 0 || truncatedItems < 0) {
                return new NativeDrawerClient.ExportResult(false, 0, "", false, safeErr("invalid export count"));
            }
            return new NativeDrawerClient.ExportResult(true, count, file, MiniJson.bool(m, "shared", false), "", excerptOnly, truncatedItems);
        } catch (Exception e) { return new NativeDrawerClient.ExportResult(false, 0, "", false, httpOk ? parseErr(e) : safeErr(transportErr)); }
    }

    private static int parseStrictNonNegInt(Map<String, Object> m, String key, int defaultVal) {
        if (!m.containsKey(key)) return defaultVal;
        Object raw = m.get(key);
        if (!(raw instanceof Number n)) return -1;
        double d = n.doubleValue();
        return (Double.isFinite(d) && d >= 0 && Math.rint(d) == d && d <= Integer.MAX_VALUE) ? (int) Math.round(d) : -1;
    }

    /** 纯 JVM 可测：解析 /api/capabilities 响应体。 */
    public static CapsResult parseCapabilitiesBody(String body) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, ResponseContract.OBJECT_NO_ERROR);
        if (!v.ok()) return new CapsResult(false, null, safeErr(v.error()));
        return new CapsResult(true, CapsModels.parseCapabilitiesFromObject(v.root()), "");
    }

    /** 纯 JVM 可测：解析 /api/settings 权限字段（兼容扁平与嵌套 settings，拦截错误包与非对象根）。 */
    public static PermStateResult parseSettingsPermBody(String body) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, ResponseContract.OBJECT_NO_ERROR);
        if (!v.ok()) return new PermStateResult(false, null, safeErr(v.error()));
        return new PermStateResult(true, CapsModels.parseSettingsPermStateFromObject(v.root()), "");
    }

    /** 纯 JVM 可测：解析 /api/cli?cmd=mcp%20list 响应体。 */
    public static McpStatusResult parseMcpListBody(String body) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluateAnyKey(
            body, 200, "", ResponseContract.OBJECT_NO_ERROR, "out", "err", "cmd");
        if (!v.ok()) return new McpStatusResult(false, List.of(), "", safeErr(v.error()));
        CapsModels.CliOutput cli = CapsModels.parseCliOutputFromObject(v.root());
        List<CapsModels.McpServer> servers = CapsModels.parseMcpListOutput(cli.out());
        if ((cli.code() != 0 || cli.timeout()) && servers.isEmpty()) {
            String outTrim = cli.out().trim();
            if (outTrim.length() > 200) outTrim = outTrim.substring(0, 200) + "…";
            String err = !cli.err().isEmpty() ? cli.err()
                : (cli.timeout() ? "timeout" : (!outTrim.isEmpty() ? outTrim : ("exit " + cli.code())));
            return new McpStatusResult(false, List.of(), cli.out(), err);
        }
        return new McpStatusResult(true, servers, cli.out(), "");
    }

    /** 纯 JVM 可测：解析 /api/bookmarks 响应体（保留 unreadable 标记，必需 items 数组）。 */
    public static BookmarksPageResult parseBookmarksPageBody(String body) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, ResponseContract.OBJECT_NO_ERROR, "items");
        if (!v.ok()) return new BookmarksPageResult(false, List.of(), false, safeErr(v.error()));
        if (!(v.root().get("items") instanceof List<?>)) {
            return new BookmarksPageResult(false, List.of(), false, "invalid items field");
        }
        try {
            boolean unreadable = MiniJson.bool(v.root(), "unreadable", false);
            return new BookmarksPageResult(true, DrawerCodec.parseBookmarks(body), unreadable, "");
        } catch (Exception e) {
            return new BookmarksPageResult(false, List.of(), false, parseErr(e));
        }
    }

    // ── Wave 3A：项目管理接口（对齐 gateway/gw/projects.mjs、models.mjs） ──

    public static ProjectsListResult fetchProjectsList(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(
            ctx, "/api/projects", TIMEOUT_PROJECTS_MS);
        return res.ok() ? parseProjectsListBody(res.body()) : new ProjectsListResult(false, ProjectModels.ProjectsListData.EMPTY, safeErr(res.error()));
    }

    public static ProjectDetailResult fetchProjectDetail(Context ctx, String id) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(
            ctx, "/api/projects/" + enc(id), TIMEOUT_PROJECTS_MS);
        return res.ok() ? parseProjectDetailBody(res.body()) : new ProjectDetailResult(false, null, safeErr(res.error()));
    }

    public static ProjectInstrResult fetchProjectInstr(Context ctx, String id) {
        return fetchProjectInstr(ctx, id, "");
    }

    public static ProjectInstrResult fetchProjectInstr(Context ctx, String id, String targetId) {
        String path = "/api/projects/" + enc(id) + "/instr"
            + (targetId != null && !targetId.isEmpty() ? ("?target=" + enc(targetId)) : "");
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, path, TIMEOUT_PROJECTS_MS);
        if (!res.ok()) {
            String err = safeErr(res.error());
            return new ProjectInstrResult(false, new ProjectModels.ProjectInstr("", "", false, err), err);
        }
        return parseProjectInstrBody(res.body(), "");
    }

    /** 并行拉取项目详情与项目说明（详情失败时丢弃说明响应，保持原语义）。 */
    public static ProjectDetailBundle fetchProjectDetailBundle(Context ctx, String id) {
        return fetchProjectDetailBundle(ctx, id, "");
    }

    public static ProjectDetailBundle fetchProjectDetailBundle(Context ctx, String id, String targetId) {
        return fetchProjectDetailBundleWith(() -> fetchProjectDetail(ctx, id), () -> fetchProjectInstr(ctx, id, targetId), null);
    }

    static ProjectDetailBundle fetchProjectDetailBundleWith(
        Supplier<ProjectDetailResult> detailCall, Supplier<ProjectInstrResult> instrCall, ExecutorService exec
    ) {
        var pair = ParallelNet.pair(exec,
            detailCall, () -> new ProjectDetailResult(false, null, "?"),
            instrCall, () -> new ProjectInstrResult(false, new ProjectModels.ProjectInstr("", "", false, "?"), "?"));
        ProjectDetailResult dr = pair.first();
        ProjectInstrResult ir = (dr != null && dr.ok() && dr.detail() != null) ? pair.second() : null;
        return new ProjectDetailBundle(dr, ir);
    }

    public static ProjectOpResult saveProjectInstr(Context ctx, String id, String text) {
        return saveProjectInstr(ctx, id, text, "", "");
    }

    public static ProjectOpResult saveProjectInstr(Context ctx, String id, String text, String targetId, String expectedRevision) {
        ProjectInstrModels.InstrSaveResult r = saveProjectInstrDetailed(ctx, id, text, targetId, expectedRevision, false);
        return new ProjectOpResult(r.ok(), r.ok() ? "" : safeErr(r.error()));
    }

    public static ProjectInstrModels.InstrSaveResult saveProjectInstrDetailed(
        Context ctx, String id, String text, String targetId, String expectedRevision, boolean delete
    ) {
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        if (delete) body.put("delete", true);
        else body.put("text", text == null ? "" : text);
        if (targetId != null && !targetId.isEmpty()) body.put("targetId", targetId);
        if (expectedRevision != null && !expectedRevision.isEmpty()) body.put("expectedRevision", expectedRevision);
        DevBridgeClient.FetchResult res = DevBridgeClient.putJsonWithAutoRefresh(
            ctx, "/api/projects/" + enc(id) + "/instr", body, TIMEOUT_PROJECTS_MS);
        if (res.statusCode() > 0 && !res.body().isEmpty()) {
            return parseProjectInstrSaveBody(res.body(), res.statusCode(), res.error());
        }
        return new ProjectInstrModels.InstrSaveResult(false, false, "", "", false, List.of(), safeErr(res.error()));
    }

    public static ProjectPatchResult patchProject(Context ctx, String id, Map<String, Object> patchMap) {
        DevBridgeClient.FetchResult res = DevBridgeClient.patchJsonWithAutoRefresh(
            ctx, "/api/projects/" + enc(id), patchMap == null ? Map.of() : patchMap, TIMEOUT_PROJECTS_MS);
        if (res.statusCode() > 0 && !res.body().isEmpty()) return parsePatchProjectBody(res.body(), res.statusCode(), res.error());
        return new ProjectPatchResult(false, null, safeErr(res.error()));
    }

    public static ProjectCreateResult createProject(Context ctx, Map<String, Object> bodyMap) {
        Map<String, Object> payload = bodyMap == null ? Map.of() : bodyMap;
        int timeoutMs = "git".equals(payload.get("mode")) ? TIMEOUT_PROJECT_GIT_MS : TIMEOUT_PROJECTS_MS;
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/projects", payload, timeoutMs);
        if (res.statusCode() > 0 && !res.body().isEmpty()) return parseCreateProjectBody(res.body(), res.statusCode(), res.error());
        return new ProjectCreateResult(false, null, false, safeErr(res.error()));
    }

    public static ProjectWhereResult previewProjectWhere(Context ctx, String name) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(
            ctx, "/api/projects/where?name=" + enc(name), TIMEOUT_SETTINGS_MS);
        return res.ok() ? parseProjectWhereBody(res.body()) : new ProjectWhereResult(false, "", safeErr(res.error()));
    }

    public static ProjectOpResult deleteProject(Context ctx, String id, boolean withDir) {
        String path = "/api/projects/" + enc(id) + (withDir ? "?withDir=1" : "");
        int timeoutMs = withDir ? TIMEOUT_PROJECT_DEL_DIR_MS : TIMEOUT_PROJECTS_MS;
        DevBridgeClient.FetchResult res = DevBridgeClient.deleteJsonWithAutoRefresh(ctx, path, null, timeoutMs);
        return parseProjectOpResponse(res);
    }

    public static ProjectMemoryListResult fetchProjectMemoryList(Context ctx, String id) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(
            ctx, "/api/projects/" + enc(id) + "/memory", TIMEOUT_PROJECTS_MS);
        return res.ok() ? parseProjectMemoryListBody(res.body()) : new ProjectMemoryListResult(false, List.of(), safeErr(res.error()));
    }

    public static ProjectMemoryFileResult fetchProjectMemoryFile(Context ctx, String id, String file) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(
            ctx, "/api/projects/" + enc(id) + "/memory?file=" + enc(file), TIMEOUT_PROJECTS_MS);
        return res.ok() ? parseProjectMemoryFileBody(res.body()) : new ProjectMemoryFileResult(false, null, safeErr(res.error()));
    }

    public static BrowseModelsResult fetchBrowseModels(Context ctx, String providerOrEmpty) {
        String p = providerOrEmpty == null ? "" : providerOrEmpty.trim();
        String path = p.isEmpty() ? "/api/models" : ("/api/models?browse=" + enc(p));
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, path, TIMEOUT_MODELS_MS);
        return res.ok() ? parseBrowseModelsBody(res.body()) : new BrowseModelsResult(false, ProjectModels.ProviderModelsOption.EMPTY, safeErr(res.error()));
    }

    /** 纯 JVM 可测：解析 PUT /api/projects/:id/instr 详细结果（含新 revision、sources 与 409 乐观锁冲突 currentRevision）。 */
    public static ProjectInstrModels.InstrSaveResult parseProjectInstrSaveBody(String body, int statusCode, String fallbackErr) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, statusCode, fallbackErr, ResponseContract.EXPLICIT_OK);
        Map<String, Object> root = v.root();
        if (v.ok() && root != null) {
            return new ProjectInstrModels.InstrSaveResult(
                true,
                false,
                MiniJson.str(root, "revision", ""),
                "",
                MiniJson.bool(root, "exists", false),
                ProjectInstrModels.parseSources(root.get("sources")),
                ""
            );
        }
        String code = root != null ? MiniJson.str(root, "error", "") : "";
        boolean conflict = statusCode == 409 && ("revision_conflict".equals(code) || "revision_required".equals(code));
        String curRev = root != null ? MiniJson.str(root, "currentRevision", "") : "";
        return new ProjectInstrModels.InstrSaveResult(false, conflict, "", curRev, false, List.of(), safeErr(v.error()));
    }

    /** 纯 JVM 可测：解析 PUT /api/projects/:id/instr 与 DELETE /api/projects/:id 响应。 */
    public static ProjectOpResult parseProjectOpBody(String body) { return parseProjectOpBody(body, 200, ""); }

    public static ProjectOpResult parseProjectOpBody(String body, int statusCode, String fallbackErr) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, statusCode, fallbackErr, ResponseContract.EXPLICIT_OK);
        return v.ok() ? new ProjectOpResult(true, "") : new ProjectOpResult(false, safeErr(v.error()));
    }

    /** 纯 JVM 可测：解析 /api/projects 列表响应（必需 projects 数组）。 */
    public static ProjectsListResult parseProjectsListBody(String body) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, ResponseContract.OBJECT_NO_ERROR, "projects");
        if (!v.ok()) return new ProjectsListResult(false, ProjectModels.ProjectsListData.EMPTY, safeErr(v.error()));
        if (!(v.root().get("projects") instanceof List<?>)) {
            return new ProjectsListResult(false, ProjectModels.ProjectsListData.EMPTY, "invalid projects field");
        }
        try { return new ProjectsListResult(true, ProjectModels.parseProjectsList(body), ""); }
        catch (Exception e) { return new ProjectsListResult(false, ProjectModels.ProjectsListData.EMPTY, parseErr(e)); }
    }

    /** 纯 JVM 可测：解析 /api/projects/:id 详情响应（必需 project 对象且含非空 id）。 */
    public static ProjectDetailResult parseProjectDetailBody(String body) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, ResponseContract.OBJECT_NO_ERROR, "project");
        if (!v.ok()) return new ProjectDetailResult(false, null, safeErr(v.error()));
        try {
            ProjectModels.ProjectDetail detail = ProjectModels.parseProjectDetail(body);
            if (detail.project() == null || detail.project().id().isEmpty()) {
                return new ProjectDetailResult(false, null, "missing project id");
            }
            return new ProjectDetailResult(true, detail, "");
        } catch (Exception e) { return new ProjectDetailResult(false, null, parseErr(e)); }
    }

    /** 纯 JVM 可测：解析 /api/projects/:id/instr 响应（必需 text 或 exists 字段）。 */
    public static ProjectInstrResult parseProjectInstrBody(String body, String projectPath) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluateAnyKey(
            body, 200, "", ResponseContract.OBJECT_NO_ERROR, "text", "exists");
        if (!v.ok()) {
            String err = safeErr(v.error());
            return new ProjectInstrResult(false, new ProjectModels.ProjectInstr("", projectPath, false, err), err);
        }
        try { return new ProjectInstrResult(true, ProjectModels.parseProjectInstr(body, projectPath), ""); }
        catch (Exception e) {
            String err = parseErr(e);
            return new ProjectInstrResult(false, new ProjectModels.ProjectInstr("", projectPath, false, err), err);
        }
    }

    /** 纯 JVM 可测：解析 PATCH /api/projects/:id 响应（必需 project 对象且含非空 id）。 */
    public static ProjectPatchResult parsePatchProjectBody(String body) { return parsePatchProjectBody(body, 200, ""); }

    public static ProjectPatchResult parsePatchProjectBody(String body, int statusCode, String fallbackErr) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, statusCode, fallbackErr, ResponseContract.OBJECT_NO_ERROR, "project");
        if (!v.ok()) return new ProjectPatchResult(false, null, safeErr(v.error()));
        try {
            ProjectModels.ProjectSummary p = ProjectModels.parsePatchedProject(body);
            if (p == null || p.id().isEmpty()) return new ProjectPatchResult(false, null, "missing project id");
            return new ProjectPatchResult(true, p, "");
        } catch (Exception e) { return new ProjectPatchResult(false, null, parseErr(e)); }
    }

    /** 纯 JVM 可测：解析 POST /api/projects 响应（必需 project 对象且含非空 id，保留 409 冲突详情）。 */
    public static ProjectCreateResult parseCreateProjectBody(String body) { return parseCreateProjectBody(body, 200, ""); }

    public static ProjectCreateResult parseCreateProjectBody(String body, int statusCode, String fallbackErr) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, statusCode, fallbackErr, ResponseContract.OBJECT_NO_ERROR, "project");
        if (!v.ok()) return new ProjectCreateResult(false, null, false, safeErr(v.error()));
        try {
            ProjectModels.CreateProjectData data = ProjectModels.parseCreateProject(body);
            if (data.project() == null || data.project().id().isEmpty()) {
                return new ProjectCreateResult(false, null, false, "missing project id");
            }
            return new ProjectCreateResult(true, data.project(), data.instrSkipped(), "");
        } catch (Exception e) { return new ProjectCreateResult(false, null, false, parseErr(e)); }
    }

    /** 纯 JVM 可测：解析 /api/projects/where 响应（必需非空 path）。 */
    public static ProjectWhereResult parseProjectWhereBody(String body) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, ResponseContract.OBJECT_NO_ERROR, "path");
        if (!v.ok()) return new ProjectWhereResult(false, "", safeErr(v.error()));
        String p = MiniJson.str(v.root(), "path", "");
        return p.isEmpty() ? new ProjectWhereResult(false, "", "empty path") : new ProjectWhereResult(true, p, "");
    }

    /** 纯 JVM 可测：解析 /api/projects/:id/memory 列表响应（必需 files 数组）。 */
    public static ProjectMemoryListResult parseProjectMemoryListBody(String body) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, ResponseContract.OBJECT_NO_ERROR, "files");
        if (!v.ok()) return new ProjectMemoryListResult(false, List.of(), safeErr(v.error()));
        if (!(v.root().get("files") instanceof List<?>)) {
            return new ProjectMemoryListResult(false, List.of(), "invalid files field");
        }
        try { return new ProjectMemoryListResult(true, ProjectModels.parseMemoryList(body), ""); }
        catch (Exception e) { return new ProjectMemoryListResult(false, List.of(), parseErr(e)); }
    }

    /** 纯 JVM 可测：解析 /api/projects/:id/memory?file=... 文件响应（必需 file 或 text 字段）。 */
    public static ProjectMemoryFileResult parseProjectMemoryFileBody(String body) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluateAnyKey(
            body, 200, "", ResponseContract.OBJECT_NO_ERROR, "file", "text");
        if (!v.ok()) return new ProjectMemoryFileResult(false, null, safeErr(v.error()));
        try { return new ProjectMemoryFileResult(true, ProjectModels.parseMemoryContent(body), ""); }
        catch (Exception e) { return new ProjectMemoryFileResult(false, null, parseErr(e)); }
    }

    /** 纯 JVM 可测：解析 /api/models 与 /api/models?browse=... 响应。 */
    public static BrowseModelsResult parseBrowseModelsBody(String body) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, ResponseContract.OBJECT_NO_ERROR);
        if (!v.ok()) return new BrowseModelsResult(false, ProjectModels.ProviderModelsOption.EMPTY, safeErr(v.error()));
        try { return new BrowseModelsResult(true, ProjectModels.parseProviderModels(body), ""); }
        catch (Exception e) { return new BrowseModelsResult(false, ProjectModels.ProviderModelsOption.EMPTY, parseErr(e)); }
    }

    private static ProjectOpResult parseProjectOpResponse(DevBridgeClient.FetchResult res) {
        if (res.statusCode() > 0 && !res.body().isEmpty()) return parseProjectOpBody(res.body(), res.statusCode(), res.error());
        return new ProjectOpResult(false, safeErr(res.error()));
    }

    private static String enc(String s) { return Uri.encode(s == null ? "" : s); }
    private static String safeErr(String err) { return err == null || err.isEmpty() ? "?" : err; }
    private static String parseErr(Exception e) { return e.getMessage() == null ? "parse error" : e.getMessage(); }
}
