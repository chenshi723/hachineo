package ha.chi.neo.ui.net;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Log;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.ExtCoreModels;
import ha.chi.neo.ui.model.ExtManageModels;
import ha.chi.neo.ui.model.MiniJson;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.function.Supplier;

/**
 * 扩展页全量网关客户端（模块、组件、GitHub 设备码登录、插件、技能与 64 MB 流式导入、MCP、常用指令）。
 * 零 View / WebView 依赖。
 */
public final class NativeExtClient {
    private static final String TAG = "hachineo-native-ext";
    public static final long MAX_SKILL_IMPORT_BYTES = 64L << 20;
    private static final long SPOOL_HEADROOM_BYTES = 64L << 20;
    static final UploadStaging.Budget SKILL_STAGE_BUDGET = UploadStaging.Budget.of(
        "skill_", MAX_SKILL_IMPORT_BYTES, SPOOL_HEADROOM_BYTES, UploadStaging.DEFAULT_SPACE_CHECK_STEP_BYTES);
    private static final int TIMEOUT_STD_MS = 15_000;
    private static final int TIMEOUT_GH_MS = 25_000;
    private static final int TIMEOUT_MCP_OP_MS = 65_000;
    private static final int TIMEOUT_MCP_LIST_MS = 95_000;
    private static final int TIMEOUT_HEAVY_MS = 125_000;

    public record OpResult(boolean ok, String message, boolean conflict, String currentRevision) {
        public OpResult(boolean ok, String message) { this(ok, message, false, ""); }
    }
    public record ExtOffFetchResult(boolean ok, ExtCoreModels.ExtOffState state, String error) {}
    public record ModulesResult(boolean ok, ExtCoreModels.ModulesResponse data, ExtCoreModels.ExtOffState off, String error, boolean offOk, String offError) {
        public ModulesResult(boolean ok, ExtCoreModels.ModulesResponse data, ExtCoreModels.ExtOffState off, String error) { this(ok, data, off, error, true, ""); }
    }
    public record ComponentsResult(boolean ok, ExtCoreModels.ComponentsResponse data, ExtCoreModels.ExtOffState off, String error, boolean offOk, String offError) {
        public ComponentsResult(boolean ok, ExtCoreModels.ComponentsResponse data, ExtCoreModels.ExtOffState off, String error) { this(ok, data, off, error, true, ""); }
    }
    public record CompRemoveResult(boolean ok, ExtCoreModels.PurgeInfo purgeInfo, String error) {}
    public record GhAuthResult(boolean ok, ExtCoreModels.GhAuthState state, String error) {}
    public record PluginsResult(boolean ok, List<ExtCoreModels.PluginItem> items, String error) {}
    public record SkillsResult(boolean ok, List<ExtCoreModels.SkillItem> items, String error, String revision) {
        public SkillsResult(boolean ok, List<ExtCoreModels.SkillItem> items, String error) { this(ok, items, error, ""); }
    }
    public record SkillImportOutcome(boolean ok, String fileName, List<String> dirs, List<ExtCoreModels.SkillImportSkip> skipped, String error) {}
    public record McpListResult(boolean ok, List<ExtManageModels.McpItem> items, String error, String revision) {
        public McpListResult(boolean ok, List<ExtManageModels.McpItem> items, String error) { this(ok, items, error, ""); }
    }
    public record McpDetailResult(boolean ok, ExtManageModels.McpDetail detail, String error, boolean notFound) {
        public McpDetailResult(boolean ok, ExtManageModels.McpDetail detail, String error) { this(ok, detail, error, false); }
    }
    public record CommandsResult(boolean ok, ExtManageModels.CommandsResponse data, String error) {}
    public record CmdSaveResult(boolean ok, String name, String error) {}

    private NativeExtClient() {}

    // ── 工具包模块 & 停用名单 ─────────────────────────────────────────────

    public static ExtOffFetchResult fetchExtOffStrict(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/ext/off", 8000);
        if (!res.ok()) return new ExtOffFetchResult(false, ExtCoreModels.ExtOffState.EMPTY, safeErr(res.error()));
        try { return new ExtOffFetchResult(true, ExtCoreModels.parseExtOff(res.body()), ""); }
        catch (Exception e) { Log.w(TAG, "解析 /api/ext/off 失败", e); return new ExtOffFetchResult(false, ExtCoreModels.ExtOffState.EMPTY, safeErr(e.getMessage())); }
    }

    public static ExtCoreModels.ExtOffState fetchExtOff(Context ctx) { return fetchExtOffStrict(ctx).state(); }

    public static OpResult toggleExtOff(Context ctx, String kind, String id, boolean on) {
        return parseOp(DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/ext/off", Map.of("kind", kind, "id", id, "on", on), TIMEOUT_STD_MS));
    }

    public static ModulesResult fetchModules(Context ctx) { return fetchModulesStrict(() -> DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/devkit/modules", TIMEOUT_STD_MS), () -> fetchExtOffStrict(ctx), null); }
    static ModulesResult fetchModulesWith(Supplier<DevBridgeClient.FetchResult> modsCall, Supplier<ExtCoreModels.ExtOffState> offCall, ExecutorService exec) {
        return fetchModulesStrict(modsCall, () -> wrapOffState(offCall.get()), exec);
    }
    static ModulesResult fetchModulesStrict(Supplier<DevBridgeClient.FetchResult> modsCall, Supplier<ExtOffFetchResult> offCall, ExecutorService exec) {
        var pair = ParallelNet.pair(exec, modsCall, () -> new DevBridgeClient.FetchResult(false, 0, "", "", "?"), offCall, () -> new ExtOffFetchResult(false, ExtCoreModels.ExtOffState.EMPTY, "?"));
        DevBridgeClient.FetchResult res = pair.first();
        ExtOffFetchResult offRes = pair.second() == null ? new ExtOffFetchResult(false, ExtCoreModels.ExtOffState.EMPTY, "?") : pair.second();
        if (!res.ok()) return new ModulesResult(false, null, ExtCoreModels.ExtOffState.EMPTY, safeErr(res.error()), false, offRes.error());
        try { return new ModulesResult(true, ExtCoreModels.parseModules(res.body()), offRes.state(), "", offRes.ok(), offRes.error()); }
        catch (Exception e) { return new ModulesResult(false, null, ExtCoreModels.ExtOffState.EMPTY, safeErr(e.getMessage()), false, offRes.error()); }
    }
    public static OpResult moduleAction(Context ctx, String action, String id) {
        if (!"install".equals(action) && !"cancel".equals(action) && !"remove".equals(action)) return new OpResult(false, "invalid action");
        return parseOp(DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/devkit/modules/" + action, Map.of("id", id == null ? "" : id), "remove".equals(action) ? TIMEOUT_HEAVY_MS : 30_000));
    }

    // ── 可选组件 ──────────────────────────────────────────────────────────
    /** refreshParam: 0=缓存/轮询, 1=强制检查更新(?refresh=1), >1=首开最大缓存秒数(?refresh=60)。 */
    public static ComponentsResult fetchComponents(Context ctx, int refreshParam) {
        String path = refreshParam > 0 ? ("/api/components?refresh=" + refreshParam) : "/api/components";
        return fetchComponentsStrict(() -> DevBridgeClient.getJsonWithAutoRefresh(ctx, path, refreshParam == 1 ? 35_000 : TIMEOUT_STD_MS), () -> fetchExtOffStrict(ctx), null);
    }
    static ComponentsResult fetchComponentsWith(Supplier<DevBridgeClient.FetchResult> compCall, Supplier<ExtCoreModels.ExtOffState> offCall, ExecutorService exec) {
        return fetchComponentsStrict(compCall, () -> wrapOffState(offCall.get()), exec);
    }
    static ComponentsResult fetchComponentsStrict(Supplier<DevBridgeClient.FetchResult> compCall, Supplier<ExtOffFetchResult> offCall, ExecutorService exec) {
        var pair = ParallelNet.pair(exec, compCall, () -> new DevBridgeClient.FetchResult(false, 0, "", "", "?"), offCall, () -> new ExtOffFetchResult(false, ExtCoreModels.ExtOffState.EMPTY, "?"));
        DevBridgeClient.FetchResult res = pair.first();
        ExtOffFetchResult offRes = pair.second() == null ? new ExtOffFetchResult(false, ExtCoreModels.ExtOffState.EMPTY, "?") : pair.second();
        if (!res.ok()) return new ComponentsResult(false, null, ExtCoreModels.ExtOffState.EMPTY, safeErr(res.error()), false, offRes.error());
        try { return new ComponentsResult(true, ExtCoreModels.parseComponents(res.body()), offRes.state(), "", offRes.ok(), offRes.error()); }
        catch (Exception e) { return new ComponentsResult(false, null, ExtCoreModels.ExtOffState.EMPTY, safeErr(e.getMessage()), false, offRes.error()); }
    }
    private static ExtOffFetchResult wrapOffState(ExtCoreModels.ExtOffState s) { return s == null ? new ExtOffFetchResult(false, ExtCoreModels.ExtOffState.EMPTY, "?") : new ExtOffFetchResult(true, s, ""); }

    public static OpResult componentAction(Context ctx, String action, String id) {
        if (!"install".equals(action) && !"cancel".equals(action)) return new OpResult(false, "invalid action");
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/components/" + action, Map.of("id", id == null ? "" : id), 30_000);
        return parseOp(res);
    }

    public static CompRemoveResult removeComponent(Context ctx, String id) {
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/components/remove", Map.of("id", id == null ? "" : id), TIMEOUT_HEAVY_MS);
        if (!res.ok()) return new CompRemoveResult(false, null, safeErr(res.error()));
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(res.body()));
            if (m.containsKey("ok") && !MiniJson.bool(m, "ok", false)) {
                return new CompRemoveResult(false, null, extractMsg(m, res.error()));
            }
            return new CompRemoveResult(true, ExtCoreModels.parsePurgeInfo(m), "");
        } catch (Exception e) {
            return new CompRemoveResult(false, null, safeErr(e.getMessage()));
        }
    }

    public static OpResult purgeComponent(Context ctx, String id) {
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/components/purge", Map.of("id", id == null ? "" : id), TIMEOUT_HEAVY_MS);
        return parseOp(res);
    }

    // ── GitHub CLI 设备码认证 ─────────────────────────────────────────────

    public static GhAuthResult fetchGhAuth(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/gh/auth", TIMEOUT_GH_MS);
        if (!res.ok()) return new GhAuthResult(false, null, safeErr(res.error()));
        try { return new GhAuthResult(true, ExtCoreModels.parseGhAuth(res.body()), ""); }
        catch (Exception e) { return new GhAuthResult(false, null, safeErr(e.getMessage())); }
    }

    public static OpResult ghAction(Context ctx, String action, String user) {
        if (!"login".equals(action) && !"cancel".equals(action) && !"logout".equals(action) && !"switch".equals(action)) {
            return new OpResult(false, "invalid action");
        }
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/gh/" + action, Map.of("user", user == null ? "" : user), TIMEOUT_GH_MS);
        return parseOp(res);
    }

    // ── 插件 ──────────────────────────────────────────────────────────────

    public static PluginsResult fetchPlugins(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/ext/plugins", TIMEOUT_HEAVY_MS);
        if (!res.ok()) return new PluginsResult(false, List.of(), safeErr(res.error()));
        try {
            ExtCoreModels.PluginsResponse p = ExtCoreModels.parsePlugins(res.body());
            return p.ok() ? new PluginsResult(true, p.installed(), "") : new PluginsResult(false, List.of(), safeErr(p.message()));
        } catch (Exception e) {
            return new PluginsResult(false, List.of(), safeErr(e.getMessage()));
        }
    }

    public static OpResult pluginAction(Context ctx, String action, String id) {
        if (!"enable".equals(action) && !"disable".equals(action) && !"uninstall".equals(action)) {
            return new OpResult(false, "invalid action");
        }
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/ext/plugins/" + action, Map.of("id", id == null ? "" : id), TIMEOUT_HEAVY_MS);
        return parseOp(res);
    }

    // ── 技能与单遍暂存流式导入（≤ 64 MB） ────────────────────────────────

    public static SkillsResult fetchSkills(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/ext/skills", TIMEOUT_STD_MS);
        if (!res.ok()) return new SkillsResult(false, List.of(), safeErr(res.error()));
        try {
            ExtCoreModels.SkillsResponse sr = ExtCoreModels.parseSkills(res.body());
            return sr.ok() ? new SkillsResult(true, sr.items(), "", sr.revision()) : new SkillsResult(false, List.of(), safeErr(sr.message()));
        } catch (Exception e) { return new SkillsResult(false, List.of(), safeErr(e.getMessage())); }
    }

    public static OpResult setSkillMode(Context ctx, String dir, String mode) { return setSkillMode(ctx, dir, mode, ""); }
    public static OpResult setSkillMode(Context ctx, String dir, String mode, String expectedRevision) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("dir", dir == null ? "" : dir); body.put("mode", mode == null ? "on" : mode);
        if (expectedRevision != null && !expectedRevision.isEmpty()) body.put("expectedRevision", expectedRevision);
        return parseOp(DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/ext/skills/mode", body, TIMEOUT_STD_MS));
    }

    public static OpResult deleteSkill(Context ctx, String dir) {
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(
            ctx, "/api/ext/skills/delete", Map.of("dir", dir == null ? "" : dir), TIMEOUT_STD_MS);
        return parseOp(res);
    }

    interface SkillStreamSender {
        SkillImportOutcome send(File stagedPart, String fileName, String shaHex, long totalBytes, byte[] buf) throws IOException;
    }

    /** 单遍暂存 + SHA-256 流式导入技能包（≤ 64 MB，拒绝本应用私有 URI，try-with-resources 必清 .part）。 */
    public static SkillImportOutcome importSkillFile(Context ctx, Uri uri) {
        String name = queryDisplayName(ctx, uri);
        if (ctx == null || uri == null) return new SkillImportOutcome(false, name, List.of(), List.of(), NativeHostBridge.t("没选文件"));
        try {
            NativeHostBridge.checkNotOwnPrivateUri(ctx, uri);
            return importSkillFromSource(
                UploadStaging.spoolDirOf(ctx), name, querySize(ctx, uri),
                () -> ctx.getContentResolver().openInputStream(uri),
                (part, fileName, shaHex, total, buf) -> {
                    String proveErr = DevBridgeClient.refreshAndProve(ctx);
                    return proveErr != null
                        ? new SkillImportOutcome(false, fileName, List.of(), List.of(), proveErr)
                        : sendSpoolSkill(part, fileName, shaHex, total, buf);
                },
                SKILL_STAGE_BUDGET, UploadStaging.Env.DEFAULT);
        } catch (Exception e) {
            return new SkillImportOutcome(false, name, List.of(), List.of(), safeErr(e.getMessage()));
        }
    }

    static SkillImportOutcome importSkillFromSource(
        File spoolDir, String fileName, long hintedSize, UploadStaging.SourceOpener sourceOpener,
        SkillStreamSender sender, UploadStaging.Budget budget, UploadStaging.Env env
    ) {
        UploadStaging.ErrorMapper errors = UploadStaging.defaultErrors(NativeHostBridge.t("技能包超过 64 MB，请解压后逐个导入"));
        if (hintedSize > budget.maxBytes()) {
            return new SkillImportOutcome(false, fileName, List.of(), List.of(),
                errors.message(UploadStaging.FailureKind.SIZE_EXCEEDED));
        }
        try (UploadStaging.Stage stage = UploadStaging.open(spoolDir, budget, errors, env)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[UploadStaging.DEFAULT_BUF_BYTES];
            long total = 0L;
            stage.checkActive();
            try (InputStream in = sourceOpener.open(); OutputStream out = new FileOutputStream(stage.file())) {
                if (in == null) throw new IOException(NativeHostBridge.t("读不了这个文件"));
                for (int n; (n = in.read(buf)) != -1; ) {
                    if (n == 0) { stage.checkActive(); continue; }
                    stage.checkBeforeWrite(total, n);
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                    total += n;
                    stage.checkAfterWrite(total);
                }
            }
            if (total <= 0L) {
                return new SkillImportOutcome(false, fileName, List.of(), List.of(),
                    NativeHostBridge.t("不是 zip，也不是带 name 的 SKILL.md"));
            }
            stage.checkActive();
            return sender.send(stage.file(), fileName, hexLower(md.digest()), total, buf);
        } catch (Exception e) {
            return new SkillImportOutcome(false, fileName, List.of(), List.of(), safeErr(e.getMessage()));
        }
    }

    private static SkillImportOutcome sendSpoolSkill(File part, String fileName, String shaHex, long total, byte[] buf) {
        HttpURLConnection conn = null; boolean dispatched = false; long sent = 0L;
        try {
            conn = NativeHostBridge.openGatewayWithBodySha("POST", "/api/ext/skills/import", shaHex);
            conn.setConnectTimeout(5000); conn.setReadTimeout(180_000); conn.setUseCaches(false);
            conn.setDoOutput(true); conn.setFixedLengthStreamingMode(total);
            conn.setRequestProperty("Content-Type", "application/octet-stream");
            conn.setRequestProperty("X-Filename", Uri.encode(fileName));
            String lang = NativeHostBridge.lang();
            if (lang != null && !lang.isEmpty()) conn.setRequestProperty("X-CC-Lang", lang);
            try (InputStream in = new FileInputStream(part); OutputStream out = conn.getOutputStream()) {
                dispatched = true;
                for (int n; (n = in.read(buf)) != -1; ) {
                    if (n == 0) continue;
                    if (n > total - sent) throw new IOException(NativeHostBridge.t("读不了这个文件"));
                    out.write(buf, 0, n); sent += n;
                }
            }
            if (sent != total) throw new IOException(NativeHostBridge.t("读不了这个文件"));
            int code = conn.getResponseCode(); boolean ok2xx = code >= 200 && code < 300;
            String body = DevBridgeClient.readUtf8Bounded(ok2xx ? conn.getInputStream() : conn.getErrorStream(),
                ok2xx ? DevBridgeClient.MAX_DEFAULT_RESPONSE_BYTES : DevBridgeClient.MAX_ERROR_RESPONSE_BYTES);
            if (!ok2xx) return new SkillImportOutcome(false, fileName, List.of(), List.of(), extractBodyError(body, code));
            ExtCoreModels.SkillImportResult parsed = ExtCoreModels.parseSkillImport(body);
            return new SkillImportOutcome(parsed.ok(), fileName, parsed.dirs(), parsed.skipped(), parsed.ok() ? "" : safeErr(parsed.message()));
        } catch (DevBridgeClient.ResponseTooLargeException e) {
            return new SkillImportOutcome(false, fileName, List.of(), List.of(), safeErr(e.getMessage()));
        } catch (SocketTimeoutException e) {
            return new SkillImportOutcome(false, fileName, List.of(), List.of(), e.getMessage() == null ? DevBridgeClient.errTimeout() : e.getMessage());
        } catch (IOException e) {
            String msg = (dispatched && sent == total) ? DevBridgeClient.errUncertainOutcome() : safeErr(e.getMessage());
            return new SkillImportOutcome(false, fileName, List.of(), List.of(), msg);
        } catch (Exception e) {
            return new SkillImportOutcome(false, fileName, List.of(), List.of(), safeErr(e.getMessage()));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // ── MCP 服务器 ────────────────────────────────────────────────────────

    public static McpListResult fetchMcpList(Context ctx) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/ext/mcp", TIMEOUT_MCP_LIST_MS);
        if (!res.ok()) return new McpListResult(false, List.of(), safeErr(res.error()));
        try {
            ExtManageModels.McpListResponse r = ExtManageModels.parseMcpList(res.body());
            return r.ok() ? new McpListResult(true, r.items(), "", r.revision()) : new McpListResult(false, List.of(), safeErr(r.message()));
        } catch (Exception e) { return new McpListResult(false, List.of(), safeErr(e.getMessage())); }
    }
    public static McpDetailResult fetchMcpDetail(Context ctx, String name) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(
            ctx, "/api/ext/mcp/get?name=" + Uri.encode(name == null ? "" : name), TIMEOUT_STD_MS);
        if (!res.ok()) return new McpDetailResult(false, null, safeErr(res.error()), res.statusCode() == 404);
        try {
            ExtManageModels.McpDetail d = ExtManageModels.parseMcpDetail(res.body());
            return d.ok() ? new McpDetailResult(true, d, "", false) : new McpDetailResult(false, null, safeErr(d.message()), d.notFound());
        } catch (Exception e) { return new McpDetailResult(false, null, safeErr(e.getMessage()), false); }
    }
    public static OpResult addMcp(Context ctx, Map<String, Object> payload) {
        return parseOp(DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/ext/mcp/add", payload, TIMEOUT_MCP_OP_MS));
    }
    public static OpResult editMcp(Context ctx, Map<String, Object> payload) {
        return parseOp(DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/ext/mcp/edit", payload, TIMEOUT_MCP_OP_MS));
    }
    public static OpResult mcpAction(Context ctx, String action, String name) { return mcpAction(ctx, action, name, ""); }
    public static OpResult mcpAction(Context ctx, String action, String name, String expectedRevision) {
        if (!"remove".equals(action) && !"disable".equals(action) && !"enable".equals(action) && !"forget".equals(action)) {
            return new OpResult(false, "invalid action");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name == null ? "" : name);
        if (expectedRevision != null && !expectedRevision.isEmpty()) body.put("expectedRevision", expectedRevision);
        return parseOp(DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/ext/mcp/" + action, body, TIMEOUT_MCP_OP_MS));
    }

    // ── 常用指令 ──────────────────────────────────────────────────────────

    public static CommandsResult fetchCommands(Context ctx, String cwd) {
        String path = (cwd != null && !cwd.isEmpty()) ? ("/api/commands?dir=" + Uri.encode(cwd)) : "/api/commands";
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, path, TIMEOUT_STD_MS);
        if (!res.ok()) return new CommandsResult(false, null, safeErr(res.error()));
        try { return new CommandsResult(true, ExtManageModels.parseCommands(res.body()), ""); }
        catch (Exception e) { return new CommandsResult(false, null, safeErr(e.getMessage())); }
    }

    public static CmdSaveResult saveCommand(Context ctx, Map<String, Object> payload) {
        DevBridgeClient.FetchResult res = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/commands/save", payload, TIMEOUT_STD_MS);
        if (!res.ok()) return new CmdSaveResult(false, "", safeErr(res.error()));
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(res.body()));
            if (!MiniJson.bool(m, "ok", false)) return new CmdSaveResult(false, "", extractMsg(m, res.error()));
            return new CmdSaveResult(true, MiniJson.str(m, "name", ""), "");
        } catch (Exception e) {
            return new CmdSaveResult(false, "", safeErr(e.getMessage()));
        }
    }

    public static OpResult deleteCommand(Context ctx, Map<String, Object> payload) {
        return parseOp(DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/commands/del", payload, TIMEOUT_STD_MS));
    }

    // ── 内部工具 ──────────────────────────────────────────────────────────

    private static OpResult parseOp(DevBridgeClient.FetchResult res) {
        Map<String, Object> m = null;
        if (res.body() != null && !res.body().isEmpty()) {
            try { m = MiniJson.asObj(MiniJson.parse(res.body())); }
            catch (Exception e) { if (res.ok()) return new OpResult(false, safeErr(e.getMessage())); }
        }
        String code = m != null ? MiniJson.str(m, "code", "") : "";
        String curRev = m != null ? MiniJson.str(m, "currentRevision", MiniJson.str(m, "revision", "")) : "";
        boolean conflict = res.statusCode() == 409 || "REVISION_CONFLICT".equals(code);
        if (!res.ok()) return new OpResult(false, m != null ? extractMsg(m, res.error()) : safeErr(res.error()), conflict, curRev);
        if (m != null && m.containsKey("ok") && !MiniJson.bool(m, "ok", false)) return new OpResult(false, extractMsg(m, res.error()), conflict, curRev);
        return new OpResult(true, "", false, curRev);
    }

    private static String extractMsg(Map<String, Object> m, String fallback) {
        String msg = MiniJson.str(m, "message", MiniJson.str(m, "error", ""));
        return !msg.isEmpty() ? msg : safeErr(fallback);
    }
    private static String extractBodyError(String body, int code) {
        if (body != null && !body.isEmpty()) {
            try {
                Map<String, Object> m = MiniJson.asObj(MiniJson.parse(body));
                String msg = MiniJson.str(m, "message", MiniJson.str(m, "error", ""));
                if (!msg.isEmpty()) return msg;
            } catch (Exception ignored) { /* 非 JSON 错误体退回状态码 */ }
        }
        return "HTTP " + code;
    }
    private static String safeErr(String err) { return (err == null || err.isEmpty()) ? NativeHostBridge.t("失败") : err; }
    private static String queryDisplayName(Context ctx, Uri uri) {
        if (ctx != null && uri != null && "content".equalsIgnoreCase(uri.getScheme())) {
            try (Cursor c = ctx.getContentResolver().query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
                if (c != null && c.moveToFirst() && !c.isNull(0)) { String s = c.getString(0); if (s != null && !s.isBlank()) return s; }
            } catch (Exception ignored) { /* Provider 不支持 DISPLAY_NAME 时回落路径末段 */ }
        }
        String seg = uri == null ? null : uri.getLastPathSegment();
        if (seg != null && !seg.isBlank()) { int slash = seg.lastIndexOf('/'); return slash >= 0 && slash + 1 < seg.length() ? seg.substring(slash + 1) : seg; }
        return "skill.zip";
    }
    private static long querySize(Context ctx, Uri uri) {
        if (ctx == null || uri == null) return -1L;
        if ("file".equalsIgnoreCase(uri.getScheme()) && uri.getPath() != null) return new File(uri.getPath()).length();
        try (Cursor c = ctx.getContentResolver().query(uri, new String[] { OpenableColumns.SIZE }, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (Exception ignored) { /* Provider 不支持 SIZE 列时由流式读取阶段限额 */ }
        return -1L;
    }
    private static String hexLower(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x & 0xff));
        return sb.toString();
    }
}
