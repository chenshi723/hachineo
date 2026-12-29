package ha.chi.neo.ui.settings;

import android.content.Context;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.Locale;
import java.util.Map;

/**
 * 原生设置「排障」页里的应用私有数据加密整体备份卡片。
 * 密码输入、一次性生物/锁屏认证、SAF 文件选择与独立进程恢复全由原生宿主完成，这里只展示状态并发起请求。
 */
final class TroubleBackupCard {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private final Context ctx;
    private final SettingsHost host;
    private final PageShellKit.CardList card;
    private final FormControlsKit.SettingBlock block;
    private final FormControlsKit.SettingRow exportRow;
    private final FormControlsKit.SettingRow importRow;
    private final TextView exportBtn;
    private final TextView importBtn;
    private final TextView stateTv;
    private NativeTheme theme;
    private Map<String, Object> lastEvent;
    private boolean appMode = true;
    private boolean destroyed;

    TroubleBackupCard(Context ctx, NativeTheme theme, SettingsHost host) {
        this.ctx = ctx;
        this.theme = theme;
        this.host = host;

        card = new PageShellKit.CardList(ctx, theme);
        card.setContentPaddingDp(14, 2);

        block = new FormControlsKit.SettingBlock(ctx, theme, "", "");
        block.headerRow().setClampDescription(false);

        exportBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "primary", true, () -> request("export"));
        exportRow = new FormControlsKit.SettingRow(ctx, theme, "", "", exportBtn);
        exportRow.setCompactControl(false);
        exportRow.setClampDescription(false);

        importBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "danger", true, () -> request("import"));
        importRow = new FormControlsKit.SettingRow(ctx, theme, "", "", importBtn);
        importRow.setCompactControl(false);
        importRow.setClampDescription(false);

        stateTv = new TextView(ctx);
        stateTv.setIncludeFontPadding(false);
        stateTv.setVisibility(View.GONE);
        stateTv.setLayoutParams(GeneralDialogsHelper.llp(MP, WC, 0, theme.dp(8), 0, theme.dp(2)));
        block.addBodyView(stateTv);

        card.addRow(block);
        card.addRow(exportRow);
        card.addRow(importRow);

        refreshTexts();
        applyTheme(theme);
    }

    View view() {
        return card;
    }

    void setAppMode(boolean isApp) {
        appMode = isApp;
        card.setVisibility(appMode ? View.VISIBLE : View.GONE);
    }

    void onEnter() {
        if (destroyed) return;
        NativeHostBridge.setPrivateBackupListener(this::onEventJson);
        onEventJson(NativeHostBridge.lastPrivateBackupEvent());
    }

    void onLeave() {
        NativeHostBridge.setPrivateBackupListener(null);
    }

    void destroy() {
        destroyed = true;
        NativeHostBridge.setPrivateBackupListener(null);
    }

    void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next;
        card.applyTheme(next);
        block.applyTheme(next);
        exportRow.applyTheme(next);
        importRow.applyTheme(next);
        PageShellKit.StyledButton.styleButton(exportBtn, next, "primary", true);
        PageShellKit.StyledButton.styleButton(importBtn, next, "danger", true);
        renderState();
    }

    void refreshTexts() {
        block.headerRow().setTitle(NativeTheme.t("应用私有数据整体备份"));
        block.headerRow().setDescription(NativeTheme.t(
            "包含工作区、会话、接口密钥、SSH、首选项、数据库与工具环境；缓存、PID 和 socket 除外。备份使用你另设的密码加密，导出和恢复都需要指纹或锁屏验证。"));
        exportRow.setTitle(NativeTheme.t("导出加密备份"));
        exportRow.setDescription(NativeTheme.t("流式写入系统文件面板选择的位置，不在共享目录留下明文副本。忘记备份密码将无法恢复。"));
        exportBtn.setText(NativeTheme.t("导出…"));
        importRow.setTitle(NativeTheme.t("导入并恢复"));
        importRow.setDescription(NativeTheme.t("先完整解密、认证并在私有暂存区校验，再替换当前数据并重启应用；旧数据保留在 files/home/.ccapp-pre-restore。"));
        importBtn.setText(NativeTheme.t("导入…"));
        renderState();
    }

    private void request(String mode) {
        if (destroyed) return;
        if (!NativeHostBridge.isPrivateBackupSupported()) {
            host.toast(NativeTheme.t("这项操作需要 Android 11 以上的指纹或锁屏验证"));
            return;
        }
        if (!NativeHostBridge.requestPrivateBackup(ctx, mode)) {
            host.toast(NativeTheme.t("打不开原生备份界面"));
        }
    }

    private void onEventJson(String json) {
        if (destroyed || json == null || json.isEmpty()) {
            renderState();
            return;
        }
        Map<String, Object> ev = parseEvent(json);
        if (ev == null) return;
        lastEvent = ev;
        renderState();
    }

    private void renderState() {
        boolean supported = NativeHostBridge.isPrivateBackupSupported();
        boolean running = lastEvent != null && MiniJson.bool(lastEvent, "running", false);
        boolean failed = lastEvent != null && !running && lastEvent.containsKey("ok") && !MiniJson.bool(lastEvent, "ok", true);
        exportBtn.setEnabled(supported && !running);
        importBtn.setEnabled(supported && !running);
        String text = formatStateText(lastEvent, supported);
        if (text.isEmpty()) {
            stateTv.setVisibility(View.GONE);
            return;
        }
        stateTv.setVisibility(View.VISIBLE);
        stateTv.setText(text);
        stateTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
        stateTv.setTypeface(theme.uiTypeface);
        stateTv.setLineSpacing(theme.dpF(2f), 1f);
        stateTv.setTextColor(failed || !supported ? theme.warnColor : theme.fgMuted);
    }

    static Map<String, Object> parseEvent(String json) {
        if (json == null || json.isEmpty()) return null;
        try {
            Map<String, Object> ev = MiniJson.asObj(MiniJson.parse(json));
            if (ev == null) return null;
            String mode = MiniJson.str(ev, "mode", "");
            return ("export".equals(mode) || "import".equals(mode)) ? ev : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    static String formatStateText(Map<String, Object> ev, boolean supported) {
        if (!supported) return NativeTheme.t("这项操作需要 Android 11 以上的指纹或锁屏验证");
        if (ev == null || ev.isEmpty()) return "";
        String mode = MiniJson.str(ev, "mode", "");
        if (!"export".equals(mode) && !"import".equals(mode)) return "";
        String what = NativeTheme.t("export".equals(mode) ? "导出" : "恢复");
        boolean running = MiniJson.bool(ev, "running", false);
        String stage = MiniJson.str(ev, "stage", "");
        if (running && "copy".equals(stage)) {
            long files = MiniJson.numLong(ev, "files", 0L);
            long totalFiles = MiniJson.numLong(ev, "totalFiles", 0L);
            String bytes = formatBytes(MiniJson.numLong(ev, "bytes", 0L))
                + " / " + formatBytes(MiniJson.numLong(ev, "totalBytes", 0L));
            return NativeTheme.f("正在{0}：{1}/{2} 个文件，{3}", what, files, totalFiles, bytes);
        }
        if (running) {
            return NativeTheme.f("正在准备{0}，请不要关闭应用", what);
        }
        boolean ok = MiniJson.bool(ev, "ok", false);
        String msg = MiniJson.str(ev, "message", "");
        return ok ? NativeTheme.f("完成：{0}", msg) : UiCopy.failed(msg);
    }

    static String formatBytes(long bytes) {
        long b = Math.max(0L, bytes);
        if (b < 1024L) return b + " B";
        if (b < 1024L * 1024L) return String.format(Locale.US, "%.1f KB", b / 1024.0);
        if (b < 1024L * 1024L * 1024L) return String.format(Locale.US, "%.1f MB", b / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0));
    }

    static final Map<String, String> FIX_WHAT = Map.of(
        "comp", "重新安装这个组件（会重新下载）",
        "mod", "重新安装这个工具包模块（会重新下载）",
        "devkit", "修复开发工具包：重新下载当前这一版并重装，装的时候暂停服务 1–2 分钟",
        "agy", "重新安装 Antigravity CLI (agy)",
        "claude", "重新安装 Antigravity CLI (agy)",
        "codex", "重新安装 Codex CLI"
    );
    static String fixWhatLabel(String act) {
        if (NativeTheme.isCodex() && ("agy".equals(act) || "claude".equals(act))) return NativeTheme.t("重新安装 Codex CLI");
        String k = act == null ? "" : FIX_WHAT.getOrDefault(act, "");
        return k.isEmpty() ? "" : NativeTheme.t(k);
    }
    static final Map<String, String> STEP_KIND = Map.of("ok", "ok", "fail", "err", "run", "warn", "handed", "acc");
    static final Map<String, String> STEP_LABEL = Map.of("wait", "等待", "run", "进行中…", "ok", "完成", "fail", "失败", "handed", "已交给应用");
    static final Map<String, String> LEDGER_KIND = Map.of("verify", "校验", "repair", "修复", "install", "安装", "uninstall", "卸载", "recover", "恢复", "safe-mode", "安全模式", "logs", "日志");
    static final Map<String, String> RT_KEY = Map.of("gateway", "网关", "runtime", "运行时", "provider", "厂商", "upstream", "上游", "credentials", "凭据", "model", "模型", "generation", "生成", "workspace", "工作区");
    static final Map<String, String> CRED_KEY = Map.of(
        "key_configured", "已配置密钥",
        "key_missing", "未配置",
        "login_verify_required", "官方登录态 · 待完成安全验证",
        "login_unknown", "官方登录态 · 问不出登录状态",
        "login_stale_in", "官方登录态 · 上次问到时已登录",
        "login_stale_out", "官方登录态 · 上次问到时未登录",
        "login_in", "官方登录态 · 已登录",
        "login_out", "官方登录态 · 未登录"
    );

    static String runtimeRowValue(String key, String raw) {
        String v = raw == null ? "" : raw;
        return switch (key == null ? "" : key) {
            case "runtime" -> NativeTheme.t("ready".equals(v) ? "就绪" : "缺失");
            case "credentials" -> NativeTheme.t(CRED_KEY.getOrDefault(v, "官方登录态"));
            case "model" -> v.isEmpty() ? (NativeTheme.isCodex() ? NativeTheme.t("(由 Codex 决定)") : NativeTheme.t("(由 Antigravity 决定)")) : v;
            case "generation" -> {
                int c = v.indexOf(':');
                String b = NativeTheme.t(v.startsWith("busy") ? "进行中" : "空闲");
                yield c > 0 ? (b + NativeTheme.f(" · 排队 {0} 条", v.substring(c + 1))) : b;
            }
            default -> v.isEmpty() ? "—" : v;
        };
    }

    /** 可限定最大高度并在可滚动时拦截父滚动容器触摸的 ScrollView，供排障页账本与 doctor 面板复用。 */
    static final class MaxHeightScrollView extends ScrollView {
        private int maxHeightPx;

        MaxHeightScrollView(Context ctx, int maxH) {
            super(ctx);
            maxHeightPx = Math.max(1, maxH);
            setOverScrollMode(OVER_SCROLL_NEVER);
        }

        void setMaxHeightPx(int maxH) {
            maxHeightPx = Math.max(1, maxH);
            requestLayout();
        }

        @Override protected void onMeasure(int ws, int hs) {
            super.onMeasure(ws, MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST));
        }

        @Override public boolean onTouchEvent(MotionEvent ev) {
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN
                    && (canScrollVertically(1) || canScrollVertically(-1))
                    && getParent() != null) {
                getParent().requestDisallowInterceptTouchEvent(true);
            }
            return super.onTouchEvent(ev);
        }
    }
}
