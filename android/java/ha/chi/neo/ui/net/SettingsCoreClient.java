package ha.chi.neo.ui.net;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.SettingsDeviceModels;
import ha.chi.neo.ui.model.SettingsEnvelope;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.function.Supplier;

/**
 * 原生设置核心网关客户端：/api/settings、/api/ui、/api/safe-mode、/api/fonts、/api/exec-mode、
 * /api/mem/*、/api/priv/*、/api/app/{open_app_settings,freeze_ack,shz_*,notify_*,dev_*,a11y_settings}。
 * 零 View / WebView / ui/theme 依赖；字体本地缓存同步经 {@link FontCacheSink} 注入（由 ui/settings 接入 UserFontCacheHelper / UserFontStore）。
 */
public final class SettingsCoreClient {
    public static final String NO_GUARD_CONFIRM = "I_ACCEPT_NO_GUARD_RISK";
    public static final long MAX_FONT_UPLOAD_BYTES = 40L << 20;
    private static final long SPOOL_HEADROOM_BYTES = 56L << 20;
    static final UploadStaging.Budget FONT_STAGE_BUDGET = UploadStaging.Budget.of(
        "font_", MAX_FONT_UPLOAD_BYTES, SPOOL_HEADROOM_BYTES, 0L);
    private static final byte[] EMPTY_BYTES = new byte[0];

    private static final int TIMEOUT_FAST_MS = 10_000, TIMEOUT_STD_MS = 15_000, TIMEOUT_PRIV_MS = 25_000;
    private static final int TIMEOUT_KEEPALIVE_MS = 65_000, TIMEOUT_SHZ_CONFIRM_MS = 70_000;
    private static final int TIMEOUT_MEM_MS = 95_000, TIMEOUT_NOASK_MS = 95_000, TIMEOUT_FONT_UPLOAD_MS = 120_000;

    private static final Set<String> ALLOWED_PRIV_ENDPOINTS = Set.of(
        "/api/priv/open", "/api/priv/request", "/api/priv/keepalive", "/api/priv/noask",
        "/api/app/shz_install", "/api/app/shz_repair", "/api/app/shz_activate", "/api/app/shz_pair",
        "/api/app/shz_autostart", "/api/app/shz_adb_keepalive", "/api/app/shz_split_settings");

    public interface FontCacheSink {
        boolean onFontUploaded(Context ctx, String id, byte[] rawBytes);
        void onFontDeleted(Context ctx, String id);
    }

    public record OpResult(boolean ok, String message) {}
    public record SettingsResult(boolean ok, SettingsDeviceModels.CoreSettings settings, String error) {}
    public record UiPrefsResult(boolean ok, Map<String, Object> prefs, String error) {}
    public record SafeModeResult(boolean ok, boolean safeMode, String error) {}
    public record NoGuardResult(boolean ok, boolean noGuard, boolean safeMode, String error) {}
    public record FontsResult(boolean ok, SettingsDeviceModels.UserFontList data, String error) {}
    public record FontUploadResult(boolean ok, SettingsDeviceModels.UserFontItem font, boolean duplicate, boolean cachedLocally, byte[] uploadedBytes, String error) {}
    public record ExecModeResult(boolean ok, SettingsDeviceModels.ExecModeStatus status, String error) {}
    public record MemStatusResult(boolean ok, SettingsDeviceModels.MemStatus status, String error) {}
    public record MemClearOutcome(boolean ok, SettingsDeviceModels.MemClearResult result, String error) {}
    public record PrivStatusResult(boolean ok, SettingsDeviceModels.PrivStatus status, String error) {}
    public record PrivAuditResult(boolean ok, SettingsDeviceModels.PrivAuditResponse data, String error) {}
    public record PrivActionResult(boolean ok, String message, String phantom, boolean hasStatus, SettingsDeviceModels.PrivStatus status) {}
    public record NotifyResult(boolean ok, SettingsDeviceModels.NotifyStatus status, String error) {}
    public record DeviceToolsResult(boolean ok, SettingsDeviceModels.DeviceToolsStatus status, String error) {}
    public record RunPaneBundle(SettingsResult settings, ExecModeResult execMode, PrivStatusResult privStatus) {}
    public record GeneralPaneBundle(FontsResult fonts, UiPrefsResult uiPrefs) {}

    private SettingsCoreClient() {}

    // ── Settings / UI Prefs / Safe Mode ──────────────────────────────────────

    public static SettingsResult fetchSettings(Context ctx) {
        DevBridgeClient.FetchResult r = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/settings", TIMEOUT_FAST_MS);
        return r.ok() ? parseSettingsBody(r.body()) : new SettingsResult(false, null, errOf(r.error()));
    }
    public static SettingsResult saveSettings(Context ctx, Map<String, Object> patchMap) {
        DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/settings", nonNullMap(patchMap), TIMEOUT_STD_MS);
        return r.ok() ? parseSettingsBody(r.body()) : new SettingsResult(false, null, errOf(r.error()));
    }
    public static UiPrefsResult fetchUiPrefs(Context ctx) {
        DevBridgeClient.FetchResult r = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/ui", TIMEOUT_FAST_MS);
        return r.ok() ? parseUiPrefsBody(r.body()) : new UiPrefsResult(false, Map.of(), errOf(r.error()));
    }
    public static UiPrefsResult saveUiPrefs(Context ctx, Map<String, Object> patchMap) {
        DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/ui", nonNullMap(patchMap), TIMEOUT_FAST_MS);
        return r.ok() ? parseUiPrefsBody(r.body()) : new UiPrefsResult(false, Map.of(), errOf(r.error()));
    }
    public static SafeModeResult setSafeMode(Context ctx, boolean on) {
        DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/safe-mode", Map.of("on", on), TIMEOUT_FAST_MS);
        return r.ok() ? parseSafeModeBody(r.body()) : new SafeModeResult(false, false, errOf(r.error()));
    }
    public static NoGuardResult setNoGuard(Context ctx, boolean on) {
        Map<String, Object> body = on ? Map.of("on", true, "confirm", NO_GUARD_CONFIRM) : Map.of("on", false);
        DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/guard/bypass-all", body, TIMEOUT_FAST_MS);
        return r.ok() ? parseNoGuardBody(r.body()) : new NoGuardResult(false, false, false, errOf(r.error()));
    }

    // ── Fonts ────────────────────────────────────────────────────────────────

    public static FontsResult fetchFonts(Context ctx) {
        DevBridgeClient.FetchResult r = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/fonts", TIMEOUT_FAST_MS);
        return r.ok() ? parseFontsBody(r.body()) : new FontsResult(false, SettingsDeviceModels.UserFontList.EMPTY, errOf(r.error()));
    }
    interface FontStreamSender {
        DevBridgeClient.FetchResult send(File stagedPart, long totalBytes) throws IOException;
    }

    /** 单遍暂存流式上传字体（≤ 40 MB，拦截私有 URI，自动带 X-CC-Lang；成功经 cacheSink 同步缓存或回传字节）。 */
    public static FontUploadResult uploadFont(Context ctx, Uri uri, String displayName, FontCacheSink cacheSink) {
        if (ctx == null || uri == null) return failFont("empty uri");
        try {
            NativeHostBridge.checkNotOwnPrivateUri(ctx, uri);
            String safeName = (displayName == null || displayName.trim().isEmpty())
                ? NativeHostBridge.readContentDisplayName(ctx, uri) : displayName.trim();
            if (safeName == null || safeName.isEmpty()) safeName = "font.ttf";
            final String uploadName = safeName;
            return uploadFontFromSource(
                ctx, UploadStaging.spoolDirOf(ctx), querySize(ctx, uri),
                () -> ctx.getContentResolver().openInputStream(uri),
                (prepared, total) -> DevBridgeClient.postStreamWithSha256(
                    ctx, "/api/fonts?name=" + Uri.encode(uploadName),
                    () -> new FileInputStream(prepared), total, "application/octet-stream", null, TIMEOUT_FONT_UPLOAD_MS),
                cacheSink, FONT_STAGE_BUDGET, UploadStaging.Env.DEFAULT);
        } catch (Exception e) {
            return failFont(errOf(e.getMessage()));
        }
    }

    static FontUploadResult uploadFontFromSource(
        Context ctx, File spoolDir, long hintedSize, UploadStaging.SourceOpener sourceOpener,
        FontStreamSender sender, FontCacheSink cacheSink, UploadStaging.Budget budget, UploadStaging.Env env
    ) {
        UploadStaging.ErrorMapper errors = UploadStaging.defaultErrors(NativeHostBridge.t("字体文件不能超过 40 MB"));
        if (hintedSize > budget.maxBytes()) return failFont(errors.message(UploadStaging.FailureKind.SIZE_EXCEEDED));
        try (UploadStaging.Stage stage = UploadStaging.open(spoolDir, budget, errors, env)) {
            long total = spoolFontBounded(sourceOpener, stage);
            if (total <= 0L) return failFont(NativeHostBridge.t("文件是空的"));
            stage.checkActive();
            DevBridgeClient.FetchResult res = sender.send(stage.file(), total);
            if (!res.ok()) return failFont(errOf(res.error()));
            FontUploadResult parsed = parseFontUploadBody(res.body());
            return (!parsed.ok() || parsed.font() == null) ? parsed : finalizeUploadedFont(ctx, stage.file(), parsed, cacheSink);
        } catch (Exception e) {
            return failFont(errOf(e.getMessage()));
        }
    }

    static FontUploadResult finalizeUploadedFont(Context ctx, File part, FontUploadResult parsed, FontCacheSink cacheSink) {
        if (parsed == null || !parsed.ok() || parsed.font() == null) return parsed;
        try {
            byte[] rawBytes = Files.readAllBytes(part.toPath());
            if (cacheSink != null) {
                boolean cached = cacheSink.onFontUploaded(ctx, parsed.font().id(), rawBytes);
                return new FontUploadResult(true, parsed.font(), parsed.duplicate(), cached, EMPTY_BYTES, "");
            }
            return new FontUploadResult(true, parsed.font(), parsed.duplicate(), false, rawBytes, "");
        } catch (Exception | OutOfMemoryError ignored) {
            return new FontUploadResult(true, parsed.font(), parsed.duplicate(), false, EMPTY_BYTES, "");
        }
    }

    public static OpResult deleteFont(Context ctx, String id, FontCacheSink cacheSink) {
        if (!SettingsDeviceModels.isValidFontId(id)) return new OpResult(false, "invalid font id");
        DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/fonts/del", Map.of("id", id), TIMEOUT_FAST_MS);
        OpResult op = r.ok() ? parseOpBody(r.body()) : new OpResult(false, errOf(r.error()));
        if (op.ok() && ctx != null) {
            if (cacheSink != null) cacheSink.onFontDeleted(ctx, id);
            else removeCachedFontFilesFallback(ctx, id);
        }
        return op;
    }

    // ── Run / Exec / Mem / Freeze ────────────────────────────────────────────

    public static ExecModeResult fetchExecMode(Context ctx) {
        DevBridgeClient.FetchResult r = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/exec-mode", TIMEOUT_FAST_MS);
        return r.ok() ? parseExecModeBody(r.body()) : new ExecModeResult(false, null, errOf(r.error()));
    }
    public static ExecModeResult setExecMode(Context ctx, String mode) {
        if (!SettingsDeviceModels.EXEC_MODES.contains(mode)) return new ExecModeResult(false, null, "bad mode");
        DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/exec-mode", Map.of("mode", mode), TIMEOUT_FAST_MS);
        return r.ok() ? parseExecModeBody(r.body()) : new ExecModeResult(false, null, errOf(r.error()));
    }
    public static OpResult restartExecMode(Context ctx) {
        DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/exec-mode", Map.of("restart", true), TIMEOUT_FAST_MS);
        return r.ok() ? parseOpBody(r.body()) : new OpResult(false, errOf(r.error()));
    }

    /** 重启后轮询 /api/exec-mode 直到 PID 变化（对齐 12-model-caps.js:577-581）。 */
    public static ExecModeResult pollExecModeRestart(Context ctx, long oldPid, int maxAttempts, long intervalMs) {
        int tries = Math.max(1, Math.min(60, maxAttempts));
        long sleepMs = Math.max(200L, Math.min(5000L, intervalMs));
        ExecModeResult last = new ExecModeResult(false, null, "timeout");
        for (int i = 0; i < tries; i++) {
            try { Thread.sleep(sleepMs); }
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); return last; }
            last = fetchExecMode(ctx);
            if (last.ok() && last.status() != null && last.status().pid() > 0L && last.status().pid() != oldPid) return last;
        }
        return last;
    }

    public static MemStatusResult fetchMemStatus(Context ctx) {
        DevBridgeClient.FetchResult r = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/mem/status", TIMEOUT_MEM_MS);
        return r.ok() ? parseMemStatusBody(r.body()) : new MemStatusResult(false, null, errOf(r.error()));
    }
    public static MemClearOutcome clearMem(Context ctx) { return clearMem(ctx, false, false); }
    public static MemClearOutcome clearMem(Context ctx, boolean hard, boolean dryRun) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (hard) body.put("hard", true);
        if (dryRun) body.put("dryRun", true);
        DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/mem/clear", body, TIMEOUT_MEM_MS);
        return r.ok() ? parseMemClearBody(r.body()) : new MemClearOutcome(false, null, errOf(r.error()));
    }
    public static OpResult openAppSettings(Context ctx) {
        DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/app/open_app_settings", Map.of(), TIMEOUT_FAST_MS);
        return r.ok() ? parseOpBody(r.body()) : new OpResult(false, errOf(r.error()));
    }
    public static PrivStatusResult ackFreeze(Context ctx) {
        DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/app/freeze_ack", Map.of(), TIMEOUT_FAST_MS);
        return r.ok() ? parsePrivStatusBody(r.body()) : new PrivStatusResult(false, null, errOf(r.error()));
    }

    // ── Shizuku / Priv ───────────────────────────────────────────────────────

    public static PrivStatusResult fetchPrivStatus(Context ctx) {
        DevBridgeClient.FetchResult r = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/priv/status", TIMEOUT_PRIV_MS);
        return r.ok() ? parsePrivStatusBody(r.body()) : new PrivStatusResult(false, null, errOf(r.error()));
    }
    public static PrivAuditResult fetchPrivAudit(Context ctx) {
        DevBridgeClient.FetchResult r = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/priv/audit", TIMEOUT_FAST_MS);
        return r.ok() ? parsePrivAuditBody(r.body()) : new PrivAuditResult(false, SettingsDeviceModels.PrivAuditResponse.EMPTY, errOf(r.error()));
    }
    public static PrivActionResult privAction(Context ctx, String endpoint, Map<String, Object> bodyMap) {
        if (!isAllowedPrivEndpoint(endpoint)) return new PrivActionResult(false, "unsupported priv endpoint", "", false, null);
        DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(ctx, endpoint, nonNullMap(bodyMap), timeoutForPrivEndpoint(endpoint));
        return r.ok() ? parsePrivActionBody(r.body()) : new PrivActionResult(false, errOf(r.error()), "", false, null);
    }

    // ── Notify & Device Tools ────────────────────────────────────────────────

    public static NotifyResult fetchNotifyStatus(Context ctx) {
        DevBridgeClient.FetchResult r = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/app/notify_status", TIMEOUT_STD_MS);
        return r.ok() ? parseNotifyBody(r.body()) : new NotifyResult(false, null, errOf(r.error()));
    }
    public static NotifyResult setNotify(Context ctx, Map<String, Object> patchMap) {
        DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/app/notify_set", nonNullMap(patchMap), TIMEOUT_STD_MS);
        return r.ok() ? parseNotifyBody(r.body()) : new NotifyResult(false, null, errOf(r.error()));
    }
    public static OpResult openNotifySettings(Context ctx) {
        DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/app/notify_settings", Map.of(), TIMEOUT_FAST_MS);
        return r.ok() ? parseOpBody(r.body()) : new OpResult(false, errOf(r.error()));
    }
    public static DeviceToolsResult fetchDeviceStatus(Context ctx) {
        DevBridgeClient.FetchResult r = DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/app/dev_status", TIMEOUT_STD_MS);
        return r.ok() ? parseDeviceToolsBody(r.body(), false) : new DeviceToolsResult(false, null, errOf(r.error()));
    }
    public static DeviceToolsResult setDeviceTools(Context ctx, Map<String, Object> patchMap) {
        DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/app/dev_set", nonNullMap(patchMap), TIMEOUT_PRIV_MS);
        return r.ok() ? parseDeviceToolsBody(r.body(), true) : new DeviceToolsResult(false, null, errOf(r.error()));
    }
    public static OpResult openA11ySettings(Context ctx) {
        DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/app/a11y_settings", Map.of(), TIMEOUT_FAST_MS);
        return r.ok() ? parseOpBody(r.body()) : new OpResult(false, errOf(r.error()));
    }

    /** 并行拉取「后台与并行」三项独立状态：/api/settings + /api/exec-mode + /api/priv/status。 */
    public static RunPaneBundle fetchRunPaneBundle(Context ctx) { return fetchRunPaneBundleWith(() -> fetchSettings(ctx), () -> fetchExecMode(ctx), () -> fetchPrivStatus(ctx), null); }
    static RunPaneBundle fetchRunPaneBundleWith(Supplier<SettingsResult> sCall, Supplier<ExecModeResult> eCall, Supplier<PrivStatusResult> pCall, ExecutorService exec) {
        var t = ParallelNet.triple(exec, sCall, () -> new SettingsResult(false, null, "?"), eCall, () -> new ExecModeResult(false, null, "?"), pCall, () -> new PrivStatusResult(false, null, "?"));
        return new RunPaneBundle(t.first(), t.second(), t.third());
    }
    /** 并行拉取「通用设置」两项独立远端状态：/api/fonts + /api/ui。 */
    public static GeneralPaneBundle fetchGeneralPaneBundle(Context ctx) { return fetchGeneralPaneBundleWith(() -> fetchFonts(ctx), () -> fetchUiPrefs(ctx), null); }
    static GeneralPaneBundle fetchGeneralPaneBundleWith(Supplier<FontsResult> fCall, Supplier<UiPrefsResult> uCall, ExecutorService exec) {
        var p = ParallelNet.pair(exec, fCall, () -> new FontsResult(false, SettingsDeviceModels.UserFontList.EMPTY, "?"), uCall, () -> new UiPrefsResult(false, Map.of(), "?"));
        return new GeneralPaneBundle(p.first(), p.second());
    }

    // ── Pure-JVM Testable Parsers & Allowlist Helpers ────────────────────────

    public static boolean isAllowedPrivEndpoint(String endpoint) { return endpoint != null && ALLOWED_PRIV_ENDPOINTS.contains(endpoint); }

    public static int timeoutForPrivEndpoint(String endpoint) {
        if ("/api/priv/noask".equals(endpoint)) return TIMEOUT_NOASK_MS;
        if ("/api/priv/keepalive".equals(endpoint)) return TIMEOUT_KEEPALIVE_MS;
        if ("/api/app/shz_activate".equals(endpoint) || "/api/app/shz_autostart".equals(endpoint)
            || "/api/app/shz_adb_keepalive".equals(endpoint)) return TIMEOUT_SHZ_CONFIRM_MS;
        return TIMEOUT_PRIV_MS;
    }

    public static SettingsResult parseSettingsBody(String body) {
        try {
            Map<String, Object> m = SettingsEnvelope.requireObjectRoot(body, "invalid settings object");
            if (SettingsEnvelope.isErrorObject(m)) return new SettingsResult(false, null, extractMsg(m));
            return new SettingsResult(true, SettingsDeviceModels.parseCoreSettingsFromObject(m), "");
        } catch (Exception e) { return new SettingsResult(false, null, parseErr(e)); }
    }
    public static UiPrefsResult parseUiPrefsBody(String body) {
        try {
            Map<String, Object> m = SettingsEnvelope.requireObjectRoot(body, "invalid ui prefs object");
            if (SettingsEnvelope.isErrorObject(m)) return new UiPrefsResult(false, Map.of(), extractMsg(m));
            return new UiPrefsResult(true, Collections.unmodifiableMap(new LinkedHashMap<>(m)), "");
        } catch (Exception e) { return new UiPrefsResult(false, Map.of(), parseErr(e)); }
    }
    public static SafeModeResult parseSafeModeBody(String body) {
        try {
            Map<String, Object> m = SettingsEnvelope.requireObjectRoot(body, "invalid safe-mode object");
            return MiniJson.bool(m, "ok", false) ? new SafeModeResult(true, MiniJson.bool(m, "safeMode", false), "")
                : new SafeModeResult(false, false, extractMsg(m));
        } catch (Exception e) { return new SafeModeResult(false, false, parseErr(e)); }
    }
    public static NoGuardResult parseNoGuardBody(String body) {
        try {
            Map<String, Object> m = SettingsEnvelope.requireObjectRoot(body, "invalid no-guard object");
            return MiniJson.bool(m, "ok", false)
                ? new NoGuardResult(true, MiniJson.bool(m, "noGuard", false), MiniJson.bool(m, "safeMode", false), "")
                : new NoGuardResult(false, MiniJson.bool(m, "noGuard", false), MiniJson.bool(m, "safeMode", false), extractMsg(m));
        } catch (Exception e) { return new NoGuardResult(false, false, false, parseErr(e)); }
    }
    public static FontsResult parseFontsBody(String body) {
        try {
            Map<String, Object> m = SettingsEnvelope.requireObjectRoot(body, "invalid fonts object");
            if (SettingsEnvelope.isErrorObject(m)) return new FontsResult(false, SettingsDeviceModels.UserFontList.EMPTY, extractMsg(m));
            return new FontsResult(true, SettingsDeviceModels.parseUserFontListFromObject(m), "");
        } catch (Exception e) { return new FontsResult(false, SettingsDeviceModels.UserFontList.EMPTY, parseErr(e)); }
    }
    public static FontUploadResult parseFontUploadBody(String body) {
        try {
            Map<String, Object> m = SettingsEnvelope.requireObjectRoot(body, "invalid font upload object");
            if (!MiniJson.bool(m, "ok", false)) return failFont(extractMsg(m));
            SettingsDeviceModels.UserFontItem f = SettingsDeviceModels.parseUserFontMap(MiniJson.asObj(m.get("font")));
            return f == null ? failFont("invalid font response")
                : new FontUploadResult(true, f, MiniJson.bool(m, "dup", false), false, EMPTY_BYTES, "");
        } catch (Exception e) { return failFont(parseErr(e)); }
    }
    public static ExecModeResult parseExecModeBody(String body) {
        try {
            Map<String, Object> m = SettingsEnvelope.requireObjectRoot(body, "invalid exec-mode object");
            if (SettingsEnvelope.isErrorObject(m)) return new ExecModeResult(false, null, extractMsg(m));
            return new ExecModeResult(true, SettingsDeviceModels.parseExecModeFromObject(m), "");
        } catch (Exception e) { return new ExecModeResult(false, null, parseErr(e)); }
    }
    public static MemStatusResult parseMemStatusBody(String body) {
        try {
            Map<String, Object> m = SettingsEnvelope.requireObjectRoot(body, "invalid mem status object");
            SettingsDeviceModels.MemStatus st = SettingsDeviceModels.parseMemStatusFromObject(m);
            return st.ok() ? new MemStatusResult(true, st, "") : new MemStatusResult(false, st, errOf(st.message()));
        } catch (Exception e) { return new MemStatusResult(false, null, parseErr(e)); }
    }
    public static MemClearOutcome parseMemClearBody(String body) {
        try {
            Map<String, Object> m = SettingsEnvelope.requireObjectRoot(body, "invalid mem clear object");
            SettingsDeviceModels.MemClearResult r = SettingsDeviceModels.parseMemClearFromObject(m);
            return r.ok() ? new MemClearOutcome(true, r, "") : new MemClearOutcome(false, r, errOf(r.message()));
        } catch (Exception e) { return new MemClearOutcome(false, null, parseErr(e)); }
    }
    public static PrivStatusResult parsePrivStatusBody(String body) {
        try {
            Map<String, Object> m = SettingsEnvelope.requireObjectRoot(body, "invalid priv status object");
            SettingsDeviceModels.PrivStatus st = SettingsDeviceModels.parsePrivStatusMap(m);
            if (m.containsKey("ok") && !MiniJson.bool(m, "ok", false)) return new PrivStatusResult(false, st, extractMsg(m));
            return ("unreachable".equals(st.state()) && !st.message().isEmpty())
                ? new PrivStatusResult(false, st, st.message()) : new PrivStatusResult(true, st, "");
        } catch (Exception e) { return new PrivStatusResult(false, null, parseErr(e)); }
    }
    public static PrivAuditResult parsePrivAuditBody(String body) {
        try {
            Map<String, Object> m = SettingsEnvelope.requireObjectRoot(body, "invalid priv audit object");
            SettingsDeviceModels.PrivAuditResponse r = SettingsDeviceModels.parsePrivAuditFromObject(m);
            if (r.ok()) return new PrivAuditResult(true, r, "");
            String msg = SettingsEnvelope.rawMessageOrError(m);
            return new PrivAuditResult(false, r, msg.isEmpty() ? "audit failed" : msg);
        } catch (Exception e) { return new PrivAuditResult(false, SettingsDeviceModels.PrivAuditResponse.EMPTY, parseErr(e)); }
    }
    public static PrivActionResult parsePrivActionBody(String body) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, SettingsEnvelope.ResponseContract.OBJECT_NO_ERROR);
        if (v.root() == null) return new PrivActionResult(false, v.error(), "", false, null);
        boolean hasStatus = v.root().containsKey("state");
        return new PrivActionResult(v.ok(), v.ok() ? v.message() : v.error(),
            MiniJson.str(v.root(), "phantom", ""), hasStatus, hasStatus ? SettingsDeviceModels.parsePrivStatusMap(v.root()) : null);
    }
    public static NotifyResult parseNotifyBody(String body) {
        try {
            Map<String, Object> m = SettingsEnvelope.requireObjectRoot(body, "invalid notify status object");
            SettingsDeviceModels.NotifyStatus st = SettingsDeviceModels.parseNotifyStatusFromObject(m);
            return st.ok() ? new NotifyResult(true, st, "") : new NotifyResult(false, st, st.message());
        } catch (Exception e) { return new NotifyResult(false, null, parseErr(e)); }
    }
    public static DeviceToolsResult parseDeviceToolsBody(String body) { return parseDeviceToolsBody(body, false); }
    public static DeviceToolsResult parseDeviceToolsBody(String body, boolean requireToolsArray) {
        try {
            Map<String, Object> m = SettingsEnvelope.requireObjectRoot(body, "invalid device tools object");
            SettingsDeviceModels.DeviceToolsStatus st = SettingsDeviceModels.parseDeviceToolsStatusFromObject(m);
            boolean ok = st.ok() && (!requireToolsArray || st.hasTools());
            String err = ok ? "" : (st.message().isEmpty() && requireToolsArray ? NativeHostBridge.t("保存失败") : st.message());
            return new DeviceToolsResult(ok, st, err);
        } catch (Exception e) { return new DeviceToolsResult(false, null, parseErr(e)); }
    }
    public static OpResult parseOpBody(String body) { return parseOpBody(body, 200, ""); }
    public static OpResult parseOpBody(String body, int statusCode, String fallbackErr) {
        SettingsEnvelope.EnvelopeVerdict v = SettingsEnvelope.evaluate(body, statusCode, fallbackErr, SettingsEnvelope.ResponseContract.OP_ALLOW_EMPTY);
        return new OpResult(v.ok(), v.ok() ? v.message() : errOf(v.error()));
    }

    // ── Internal Helpers ─────────────────────────────────────────────────────

    private static long spoolFontBounded(UploadStaging.SourceOpener sourceOpener, UploadStaging.Stage stage) throws IOException {
        byte[] buf = new byte[UploadStaging.DEFAULT_BUF_BYTES];
        long total = 0L;
        stage.checkActive();
        try (InputStream in = sourceOpener.open(); OutputStream out = new FileOutputStream(stage.file())) {
            if (in == null) throw new IOException(NativeHostBridge.t("读不了这个文件"));
            for (int n; (n = in.read(buf)) != -1; ) {
                if (n == 0) { stage.checkActive(); continue; }
                stage.checkBeforeWrite(total, n);
                out.write(buf, 0, n);
                total += n;
            }
        }
        return total;
    }

    private static long querySize(Context ctx, Uri uri) {
        if ("file".equalsIgnoreCase(uri.getScheme()) && uri.getPath() != null) return new File(uri.getPath()).length();
        try (Cursor c = ctx.getContentResolver().query(uri, new String[] { OpenableColumns.SIZE }, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (Exception ignored) { /* Provider 不支持 SIZE 列时由流式上限拦截 */ }
        return -1L;
    }
    private static void removeCachedFontFilesFallback(Context ctx, String id) {
        try {
            File f1 = ctx.getFilesDir() == null ? null : new File(new File(ctx.getFilesDir(), "user-fonts"), id + ".font");
            if (f1 != null && f1.exists() && !f1.delete()) { /* 忽略删主缓存字体失败 */ }
            File f2 = ctx.getCacheDir() == null ? null : new File(new File(ctx.getCacheDir(), "user-fonts"), id + ".font");
            if (f2 != null && f2.exists() && !f2.delete()) { /* 忽略删旧缓存字体失败 */ }
        } catch (RuntimeException ignored) { /* 无文件系统环境忽略 */ }
    }

    private static Map<String, Object> nonNullMap(Map<String, Object> m) { return m == null ? Map.of() : m; }
    private static FontUploadResult failFont(String err) { return new FontUploadResult(false, null, false, false, EMPTY_BYTES, errOf(err)); }
    private static String extractMsg(Map<String, Object> m) { return errOf(SettingsEnvelope.rawMessageOrError(m)); }
    private static String errOf(String s) { return (s == null || s.isEmpty()) ? NativeHostBridge.t("失败") : s; }
    private static String parseErr(Exception e) { return e.getMessage() == null ? "parse error" : e.getMessage(); }
}
