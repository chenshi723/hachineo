package ha.chi.neo;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.webkit.WebResourceResponse;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

/**
 * 根包薄门面（护栏 1）：向 ha.chi.neo.ui.* 子包暴露最小、稳定的宿主能力，
 * 避免将遗留 package-private 底层类（Env / Fold / Tr / Share / Notify / Camera）大面积改成 public。
 */
public final class NativeHostBridge {
    private NativeHostBridge() {}

    public interface FoldHandle {
        void start();
        void stop();
    }

    public interface FoldListener {
        void onFoldChanged(List<Rect> bounds);
    }

    // ── 编译期配置（AppConfig） ──

    public static boolean bridgeOnly() { return AppConfig.BRIDGE_ONLY; }
    public static boolean withDevBridge() { return AppConfig.WITH_DEV_BRIDGE; }
    public static String appLabel() { return AppConfig.APP_LABEL; }
    public static String appEngine() { return AppConfig.APP_ENGINE; }
    public static boolean isCodex() { return "codex".equals(AppConfig.APP_ENGINE); }
    public static int acquireSensitiveWindow(Context ctx) { return SensitiveWindowGuard.acquire(unwrapActivity(ctx)); }
    public static int releaseSensitiveWindow(Context ctx) { return SensitiveWindowGuard.release(unwrapActivity(ctx)); }
    public static void clearSensitiveWindow(Context ctx) { SensitiveWindowGuard.forceReleaseAll(unwrapActivity(ctx)); }
    public static boolean copySensitiveText(Context ctx, CharSequence label, CharSequence text) { return SensitiveWindowGuard.copySensitiveText(ctx, label, text); }

    // ── 网关与桥接（Env） ──

    private static final Object BRIDGE_PROOF_LOCK = new Object();
    private static volatile long bridgeCredGen = 0L;
    private static volatile long bridgeProvedGen = -1L;
    private static final long RESTART_IGNORE_NS = 10_000_000_000L;
    private static String ignoredRestartCookie = "", ignoredRestartSpawnKey = "";
    private static long restartIgnoreUntilNs = 0L;
    private static final List<Runnable> BRIDGE_READY_LISTENERS = new CopyOnWriteArrayList<>();
    private static volatile BridgeShellReceiver bridgeShellReceiver;
    public static final long MAX_STREAM_UPLOAD_BYTES = HostUpload.MAX_STREAM_UPLOAD_BYTES;
    public static final int MAX_UPLOAD_RESPONSE_BYTES = HostUpload.MAX_UPLOAD_RESPONSE_BYTES;

    public record UploadedGatewayFile(String path, String name, String kind, long size) {}

    public static final class GatewayHttpException extends IOException {
        public final int statusCode;
        public GatewayHttpException(int statusCode, String message) {
            super(message);
            this.statusCode = statusCode;
        }
    }

    public interface BridgeShellReceiver {
        void openSessionFromNotification(String sessionId);
        void insertDraftText(String text);
        void attachSharedPaths(List<String> paths);
        default void attachSharedItems(List<UploadedGatewayFile> items) {
            List<String> paths = new ArrayList<>(items == null ? 0 : items.size());
            if (items != null) {
                for (UploadedGatewayFile it : items) {
                    if (it != null && it.path() != null && !it.path().isEmpty()) paths.add(it.path());
                }
            }
            attachSharedPaths(paths);
        }
        default String captureShareOwner() { return ""; }
        default void insertShareDraft(String ownerToken, String text) { insertDraftText(text); }
        default void adjustShareUploadingCount(String ownerToken, int delta) {}
        default void attachSharedItems(String ownerToken, List<UploadedGatewayFile> items) { attachSharedItems(items); }
    }

    public static void addBridgeReadyListener(Runnable listener) {
        if (listener != null && !BRIDGE_READY_LISTENERS.contains(listener)) BRIDGE_READY_LISTENERS.add(listener);
    }
    public static void removeBridgeReadyListener(Runnable listener) {
        if (listener != null) BRIDGE_READY_LISTENERS.remove(listener);
    }
    public static void registerBridgeShellReceiver(BridgeShellReceiver receiver) { bridgeShellReceiver = receiver; }
    public static void unregisterBridgeShellReceiver(BridgeShellReceiver receiver) {
        if (bridgeShellReceiver == receiver) bridgeShellReceiver = null;
    }
    public static BridgeShellReceiver bridgeShellReceiver() { return bridgeShellReceiver; }

    public static String gatewayHost() { return Env.host(); }
    public static int gatewayPort() { return Env.port(); }
    public static boolean hasGatewayCredentials() { return !Env.token().isEmpty() && !Env.spawnKey().isEmpty(); }
    public static boolean hasProvedGatewayCredentials() {
        synchronized (BRIDGE_PROOF_LOCK) {
            return !isStalePreRestartLocked() && hasGatewayCredentials() && !Env.currentCookie().isEmpty() && bridgeProvedGen == bridgeCredGen;
        }
    }

    static void invalidateGatewayProof() { synchronized (BRIDGE_PROOF_LOCK) { bridgeProvedGen = -1L; } }

    static void markGatewayRestarting() {
        synchronized (BRIDGE_PROOF_LOCK) {
            ignoredRestartCookie = Env.currentCookie();
            ignoredRestartSpawnKey = Env.spawnKey();
            restartIgnoreUntilNs = (!ignoredRestartCookie.isEmpty() || !ignoredRestartSpawnKey.isEmpty()) ? System.nanoTime() + RESTART_IGNORE_NS : 0L;
            bridgeProvedGen = -1L;
        }
    }

    private static boolean isStalePreRestartLocked() {
        if (restartIgnoreUntilNs == 0L) return false;
        if (System.nanoTime() - restartIgnoreUntilNs >= 0L) {
            ignoredRestartCookie = ""; ignoredRestartSpawnKey = ""; restartIgnoreUntilNs = 0L;
            return false;
        }
        String ck = Env.currentCookie(), sk = Env.spawnKey();
        if ((!ignoredRestartCookie.isEmpty() && ignoredRestartCookie.equals(ck))
                || (!ignoredRestartSpawnKey.isEmpty() && ignoredRestartSpawnKey.equals(sk))) return true;
        if (!ck.isEmpty() && !sk.isEmpty()) { ignoredRestartCookie = ""; ignoredRestartSpawnKey = ""; restartIgnoreUntilNs = 0L; }
        return false;
    }

    public static void notifyGatewayReady() {
        synchronized (BRIDGE_PROOF_LOCK) {
            if (isStalePreRestartLocked()) { bridgeProvedGen = -1L; return; }
            if (hasGatewayCredentials() && !Env.currentCookie().isEmpty()) bridgeProvedGen = bridgeCredGen;
        }
        for (Runnable r : BRIDGE_READY_LISTENERS) {
            try { r.run(); }
            catch (Throwable t) { android.util.Log.w("HachiNeo", "bridgeReady listener error", t); }
        }
    }

    public static boolean proveGateway(boolean force) {
        final long gen;
        synchronized (BRIDGE_PROOF_LOCK) { gen = bridgeCredGen; }
        boolean ok = Env.proveGateway(force);
        synchronized (BRIDGE_PROOF_LOCK) {
            if (isStalePreRestartLocked()) { bridgeProvedGen = -1L; return false; }
            if (gen == bridgeCredGen) bridgeProvedGen = (ok && !Env.currentCookie().isEmpty()) ? gen : -1L;
        }
        if (ok) notifyGatewayReady();
        return ok;
    }

    public static HttpURLConnection openGateway(String method, String path, byte[] body) throws IOException { return Env.gateway(method, path, body); }
    public static HttpURLConnection openGatewayWithBodySha(String method, String path, String bodySha256Hex) throws IOException { return Env.gatewayWithBodySha(method, path, bodySha256Hex); }
    public static WebResourceResponse fetchStatic(String pathAndQuery) { return Env.fetchStatic(pathAndQuery); }
    public static void requestPickDevkit(Activity act) { if (act instanceof MainActivity ma) ma.requestPickDevkitFromUi(); }
    public static void requestUninstall(Activity act, String item) { if (act instanceof MainActivity ma) ma.requestUninstallFromUi(item); }
    public static void syncThemePrefs(Activity act) { if (act instanceof MainActivity ma) ma.syncThemePrefs(); }

    // ── 多语言（Tr） ──

    public static void setLang(String code) { Tr.set(code); }
    public static String t(String zh) { return Tr.t(zh); }
    public static String f(String zh, Object... args) { return Tr.f(zh, args); }
    public static String lang() { return Tr.lang(); }

    // ── 折叠屏折痕（Fold） ──

    public static FoldHandle attachFold(Activity act, FoldListener listener) {
        final Fold fold = new Fold(act, f -> {
            if (listener == null) return;
            List<Rect> rects = new ArrayList<>();
            if (f != null && f.feats != null) {
                for (Fold.Feat feat : f.feats) {
                    if (feat != null && feat.r != null) rects.add(new Rect(feat.r));
                }
            }
            listener.onFoldChanged(Collections.unmodifiableList(rects));
        });
        return new FoldHandle() {
            @Override public void start() { fold.start(); }
            @Override public void stop() { fold.stop(); }
        };
    }

    // ── 分享、拍照、通知、主题与安全守卫（Share / Camera / Notify / UiPaletteCompat / MainActivity） ──

    public static Uri shareUriFor(Context ctx, File file) throws IOException {
        return Share.uriFor(ctx, file);
    }

    public static String sanitizeShareFileName(String rawName) {
        return Share.sanitizeShareName(rawName);
    }

    public static String shareMimeFor(String fileName, String mimeHint) {
        String raw = (mimeHint == null || mimeHint.isEmpty()) ? Share.mimeOfName(fileName) : mimeHint;
        return Share.sendMime(raw);
    }

    public static File prepareLocalShareFile(Context ctx, File file) throws Exception {
        return Share.shareable(ctx, file);
    }

    public static void sendSharedFile(Context ctx, File stagedFile, String mimeHint) throws Exception {
        org.json.JSONObject res = Share.send(ctx, stagedFile, mimeHint);
        if (res != null && !res.optBoolean("ok", false)) {
            throw new IOException(res.optString("message", Tr.t("分享失败")));
        }
    }

    public static File newCameraFile(Context ctx) throws Exception {
        return Camera.newFile(ctx);
    }

    public static Intent cameraIntent(Context ctx, File file) throws Exception {
        return Camera.intent(ctx, file);
    }

    public static boolean shrinkCameraFile(File file) {
        return Camera.shrink(file);
    }

    public static String wallColor(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < 31) return "";
        try {
            int id = ctx.getResources().getIdentifier("system_accent1_500", "color", "android");
            if (id == 0) return "";
            int color = ctx.getResources().getColor(id, ctx.getTheme()) & 0xffffff;
            return String.format(Locale.ROOT, "#%06x", color);
        } catch (Exception ignored) {
            /* 回退空串，由 OklchMonet 使用默认种子色 */
            return "";
        }
    }

    public static int drawableId(Context ctx, String name) {
        if (name == null || name.isEmpty()) return 0;
        return switch (name) {
            case "ic_menu" -> R.drawable.ic_menu;
            case "ic_sidebar_close" -> R.drawable.ic_sidebar_close;
            case "ic_plus" -> R.drawable.ic_plus;
            case "ic_more_horiz" -> R.drawable.ic_more_horiz;
            case "ic_search" -> R.drawable.ic_search;
            case "ic_chev_down" -> R.drawable.ic_chev_down;
            case "ic_chev_up" -> R.drawable.ic_chev_up;
            case "ic_chev_left" -> R.drawable.ic_chev_left;
            case "ic_chev_right" -> R.drawable.ic_chev_right;
            case "ic_crosshair" -> R.drawable.ic_crosshair;
            case "ic_pin" -> R.drawable.ic_pin;
            case "ic_bolt" -> R.drawable.ic_bolt;
            case "ic_bolt_solid" -> R.drawable.ic_bolt_solid;
            case "ic_work_island" -> R.drawable.ic_work_island;
            case "ic_work_done" -> R.drawable.ic_work_done;
            case "ic_work_thinking" -> R.drawable.ic_work_thinking;
            case "ic_work_searching" -> R.drawable.ic_work_searching;
            case "ic_work_reading" -> R.drawable.ic_work_reading;
            case "ic_work_writing" -> R.drawable.ic_work_writing;
            case "ic_work_running" -> R.drawable.ic_work_running;
            case "ic_work_planning" -> R.drawable.ic_work_planning;
            case "ic_work_subtask" -> R.drawable.ic_work_subtask;
            case "ic_work_waiting" -> R.drawable.ic_work_waiting;
            case "ic_work_error" -> R.drawable.ic_work_error;
            case "ic_puzzle" -> R.drawable.ic_puzzle;
            case "ic_term" -> R.drawable.ic_term;
            case "ic_palette" -> R.drawable.ic_palette;
            case "ic_settings" -> R.drawable.ic_settings;
            case "ic_swap" -> R.drawable.ic_swap;
            case "ic_logout" -> R.drawable.ic_logout;
            case "ic_usage" -> R.drawable.ic_usage;
            case "ic_help" -> R.drawable.ic_help;
            case "ic_changelog" -> R.drawable.ic_changelog;
            case "ic_clip" -> R.drawable.ic_clip;
            case "ic_open_in_new" -> R.drawable.ic_open_in_new;
            case "ic_send" -> R.drawable.ic_send;
            case "ic_stop_solid" -> R.drawable.ic_stop_solid;
            case "ic_file" -> R.drawable.ic_file;
            case "ic_paperclip" -> R.drawable.ic_paperclip;
            case "ic_camera" -> R.drawable.ic_camera;
            case "ic_shot" -> R.drawable.ic_shot;
            case "ic_folder" -> R.drawable.ic_folder;
            case "ic_sliders" -> R.drawable.ic_sliders;
            case "ic_copy" -> R.drawable.ic_copy;
            case "ic_share" -> R.drawable.ic_share;
            case "ic_resend" -> R.drawable.ic_resend;
            case "ic_arrow_down" -> R.drawable.ic_arrow_down;
            case "ic_arrow_up" -> R.drawable.ic_arrow_up;
            case "ic_file_plus" -> R.drawable.ic_file_plus;
            case "ic_folder_plus" -> R.drawable.ic_folder_plus;
            case "ic_git_branch" -> R.drawable.ic_git_branch;
            case "ic_term_text" -> R.drawable.ic_term_text;
            case "ic_archive" -> R.drawable.ic_archive;
            case "ic_media_video" -> R.drawable.ic_media_video;
            case "ic_media_audio" -> R.drawable.ic_media_audio;
            case "ic_bookmark" -> R.drawable.ic_bookmark;
            case "ic_bookmark_filled" -> R.drawable.ic_bookmark_filled;
            case "ic_select" -> R.drawable.ic_select;
            case "ic_trash" -> R.drawable.ic_trash;
            case "ic_refresh" -> R.drawable.ic_refresh;
            case "ic_close" -> R.drawable.ic_close;
            case "ic_download" -> R.drawable.ic_download;
            case "ic_check" -> R.drawable.ic_check;
            case "ic_warn" -> R.drawable.ic_warn;
            case "ic_tool_read" -> R.drawable.ic_tool_read;
            case "ic_tool_img" -> R.drawable.ic_tool_img;
            case "ic_tool_edit" -> R.drawable.ic_tool_edit;
            case "ic_tool_shell" -> R.drawable.ic_tool_shell;
            case "ic_tool_search" -> R.drawable.ic_tool_search;
            case "ic_tool_web" -> R.drawable.ic_tool_web;
            case "ic_tool_agent" -> R.drawable.ic_tool_agent;
            case "ic_tool_msg" -> R.drawable.ic_tool_msg;
            case "ic_tool_list" -> R.drawable.ic_tool_list;
            case "ic_tool_clock" -> R.drawable.ic_tool_clock;
            case "ic_tool_ask" -> R.drawable.ic_tool_ask;
            case "ic_hourglass" -> R.drawable.ic_hourglass;
            case "ic_stopwatch" -> R.drawable.ic_stopwatch;
            case "ic_plug" -> R.drawable.ic_plug;
            case "ic_sessions" -> R.drawable.ic_sessions;
            case "ic_half" -> R.drawable.ic_half;
            case "ic_ring" -> R.drawable.ic_ring;
            case "ic_compact" -> R.drawable.ic_compact;
            case "ic_goal" -> R.drawable.ic_goal;
            case "ic_learn" -> R.drawable.ic_learn;
            case "ic_pause" -> R.drawable.ic_pause;
            case "ic_set_general" -> R.drawable.ic_set_general;
            case "ic_star" -> R.drawable.ic_star;
            case "ic_set_run" -> R.drawable.ic_set_run;
            case "ic_storage" -> R.drawable.ic_storage;
            case "ic_device" -> R.drawable.ic_device;
            case "ic_wrench" -> R.drawable.ic_wrench;
            case "ic_battery" -> R.drawable.ic_battery;
            case "ic_slash" -> R.drawable.ic_slash;
            case "ic_hammer" -> R.drawable.ic_hammer;
            case "ic_spark" -> R.drawable.ic_spark;
            case "ic_nodes" -> R.drawable.ic_nodes;
            case "ic_layers" -> R.drawable.ic_layers;
            case "ic_cube" -> R.drawable.ic_cube;
            case "ic_github" -> R.drawable.ic_github;
            case "ic_lock" -> R.drawable.ic_lock;
            case "ic_shield_check" -> R.drawable.ic_shield_check;
            case "ic_gauge" -> R.drawable.ic_gauge;
            case "ic_play" -> R.drawable.ic_play;
            case "ic_skip" -> R.drawable.ic_skip;
            case "ic_color_palette" -> R.drawable.ic_color_palette;
            case "ic_drag_grip" -> R.drawable.ic_drag_grip;
            default -> 0;
        };
    }

    public static Map<String, String> readUiPrefs(Context ctx) {
        if (ctx == null) return Collections.emptyMap();
        Map<String, ?> raw = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE).getAll();
        if (raw == null || raw.isEmpty()) return Collections.emptyMap();
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, ?> e : raw.entrySet()) {
            if (e.getKey() != null && e.getValue() instanceof String s) {
                out.put(e.getKey(), s);
            }
        }
        return Collections.unmodifiableMap(out);
    }

    public static void writeUiPref(Context ctx, String key, String value) {
        if (ctx == null || key == null || key.isEmpty()) return;
        android.content.SharedPreferences.Editor ed =
            ctx.getSharedPreferences("ui", Context.MODE_PRIVATE).edit();
        if (value == null) ed.remove(key);
        else ed.putString(key, value);
        ed.apply();
    }

    public static void applySystemBars(Activity act, boolean dark) {
        if (act instanceof MainActivity ma) ma.applyBars(dark);
    }

    public static String armPrivShot(int delaySec) {
        try {
            return Priv.armShot(delaySec);
        } catch (Exception e) {
            return "";
        }
    }

    public static Intent pickFilesIntent(boolean multiple) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple);
        return i;
    }

    public static Uri[] extractPickedUris(Context ctx, int resultCode, Intent data) {
        return MainActivity.chooserResult(ctx, resultCode, data);
    }

    public static String readContentDisplayName(Context ctx, Uri uri) {
        if (ctx == null || uri == null) return "upload.bin";
        try (android.database.Cursor c = ctx.getContentResolver().query(
            uri, new String[] { android.provider.OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.trim().isEmpty()) return n.trim();
            }
        } catch (Exception ignored) { /* 退回路径段 */ }
        String seg = uri.getLastPathSegment();
        if (seg != null && !seg.trim().isEmpty()) {
            int slash = seg.lastIndexOf('/');
            return slash >= 0 && slash + 1 < seg.length() ? seg.substring(slash + 1) : seg;
        }
        return "upload.bin";
    }

    /** 截获当前应用窗口画面并缩放到长边 <= 1600 的 PNG 字节（供无 priv 桥接模式截屏兜底）。 */
    public static byte[] captureWindowPngBytes(Activity act) {
        if (act == null || act.getWindow() == null) return null;
        android.view.View decor = act.getWindow().getDecorView();
        int w = decor.getWidth(), h = decor.getHeight();
        if (w <= 0 || h <= 0) return null;
        float scale = Math.min(1f, 1600f / Math.max(w, h));
        int bw = Math.max(1, Math.round(w * scale));
        int bh = Math.max(1, Math.round(h * scale));
        android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(bw, bh, android.graphics.Bitmap.Config.ARGB_8888);
        try {
            android.graphics.Canvas cv = new android.graphics.Canvas(bmp);
            cv.scale(scale, scale);
            decor.draw(cv);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            if (!bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, out)) return null;
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        } finally {
            bmp.recycle();
        }
    }

    public static boolean isGatewayUrl(String url) { return HostUrlPolicy.isGatewayUrl(url, Env.port()); }
    public static boolean isUiHost(String host) { return HostUrlPolicy.isUiHost(host, Env.host()); }
    public static boolean isUiHostUrl(String url) { return HostUrlPolicy.isUiHostUrl(url, Env.host()); }
    /** 内置浏览器硬拦截：拒绝 file/content/javascript/vbscript/view-source/filesystem、控制字符、缺斜杠/反斜杠主机混淆、127.0.0.2（含变形/尾点）及本机网关地址。 */
    public static boolean isForbiddenBrowserUrl(String url) { return HostUrlPolicy.isForbiddenBrowserUrl(url, Env.port()); }
    public static Intent fileChooserIntent(android.webkit.WebChromeClient.FileChooserParams params) { return params == null ? pickFilesIntent(false) : MainActivity.chooserIntent(params); }
    public static void guardServiceWorkers() { MainActivity.guardServiceWorkers(); }

    /** 流式上传 Content Uri 到主力网关：Pass 1 边算 SHA-256 边落受限 cacheDir/upload_tmp/*.part，Pass 2 固定长度直传。 */
    public static UploadedGatewayFile uploadContentStreamViaGateway(Context ctx, Uri uri, String displayName) throws IOException {
        return uploadContentStreamViaGateway(ctx, uri, displayName, null);
    }

    public static UploadedGatewayFile uploadContentStreamViaGateway(
        Context ctx, Uri uri, String displayName, BooleanSupplier refreshAuthOn401
    ) throws IOException {
        if (ctx == null || uri == null) throw new IOException("empty uri");
        checkNotOwnPrivateUri(ctx, uri);
        String safeName = (displayName == null || displayName.trim().isEmpty()) ? readContentDisplayName(ctx, uri) : displayName.trim();
        try {
            HostUpload.Result res = HostUpload.uploadContentUri(ctx, uri, safeName, refreshAuthOn401);
            return new UploadedGatewayFile(res.path(), res.name(), res.kind(), res.size());
        } catch (HostUpload.HttpStatusException hse) {
            throw new GatewayHttpException(hse.statusCode, hse.getMessage());
        }
    }

    /** API 28+ ImageDecoder 统一位图解码桥接（支持 HEIC/HEIF/AVIF 并自动应用 EXIF/irot 旋转）。 */
    public static Bitmap decodeBitmapBytes(byte[] data, int reqW, int reqH, boolean lowRam) { return ImageTranscode.decodeBytes(data, reqW, reqH, lowRam); }
    public static Bitmap decodeBitmapFile(File file, int targetPx) { return ImageTranscode.decodeFile(file, targetPx); }
    public static Bitmap decodeBitmapUri(Context ctx, Uri uri, int maxDim) { return ImageTranscode.decodeUri(ctx, uri, maxDim); }

    /** 原生「设备与权限」设置页停留状态通知（用于 PageConsent 同一次停留复用系统认证）。 */
    public static void setDeviceSettingsVisible(Context ctx, boolean visible) {
        android.app.Activity act = unwrapActivity(ctx);
        if (act != null) PageConsent.visible(act, visible);
    }

    /** 为原生「设备与权限」设置页的一次明确用户点击签发短时单次票据。 */
    public static String deviceConsentTicket(Context ctx, String operation, String argument) {
        android.app.Activity act = unwrapActivity(ctx);
        if (act == null || operation == null || argument == null) return "";
        return PageConsent.ticket(act, operation, argument);
    }

    /** 当前系统是否支持应用私有数据加密整体备份（Android 11+）。 */
    public static boolean isPrivateBackupSupported() { return PrivateBackup.isSupported(); }
    /** 读取最近一次私有备份进度/结果事件 JSON（用于页面重新进入时回显）。 */
    public static String lastPrivateBackupEvent() { return PrivateBackup.lastEventJson(); }
    /** 订阅私有备份实时进度与结果（纯原生排障页展示，不经 WebView）。 */
    public static void setPrivateBackupListener(java.util.function.Consumer<String> listener) { PrivateBackup.setListener(listener); }
    /** 从纯原生设置 → 排障页直接请求加密备份导出或导入（密码与生物认证留在原生层）。 */
    public static boolean requestPrivateBackup(Context ctx, String mode) {
        android.app.Activity act = unwrapActivity(ctx);
        return PrivateBackup.requestFromUi(act != null ? act : ctx, mode);
    }

    private static android.app.Activity unwrapActivity(Context ctx) {
        Context cur = ctx;
        while (cur instanceof android.content.ContextWrapper) {
            if (cur instanceof android.app.Activity a) return a;
            cur = ((android.content.ContextWrapper) cur).getBaseContext();
        }
        return null;
    }

    public static void checkNotOwnPrivateUri(Context ctx, Uri uri) throws IOException {
        HostUpload.checkNotOwnPrivateUri(ctx, uri);
    }

    /** Codnexture 开源版匿名日活开关（HachiNeo 恒返回 false、写入为空操作）。 */
    public static boolean anonStatsEnabled(Context ctx) { return CodexAnonStats.isEnabled(ctx); }
    public static void setAnonStatsEnabled(Context ctx, boolean on) { CodexAnonStats.setEnabled(ctx, on); }
}
