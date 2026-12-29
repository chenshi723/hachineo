package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.net.SessionRecoveryClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeCompactDialog;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/**
 * 超大上下文 / 413 恢复横幅与分级恢复动作协调器（通过 RecoveryTarget 端口解耦 NativeChatView，严格单向依赖）。
 */
public final class NativeChatRecoveryHelper {
    public record RecoveryBannerModel(
        String title,
        String body,
        String detailText,
        boolean showCompact,
        boolean showNewSession,
        boolean showDetail
    ) {}

    interface RecoveryTarget {
        String currentSessionId();
        String trackedRunId();
        String currentCwd();
        NativeTheme currentTheme();
        void addBannerView(View banner, FrameLayout.LayoutParams lp);
        void reloadCurrent();
    }

    private static final class RecoveryHost {
        final Activity act;
        final Handler ui;
        final ExecutorService io;
        final Object ownerToken;
        final RecoveryTarget target;
        final Consumer<SessionSummary> onOpenSession;
        View banner;
        String bannerSessionId = "";

        RecoveryHost(Activity act, Handler ui, ExecutorService io, Object ownerToken, RecoveryTarget target,
                     Consumer<SessionSummary> onOpenSession) {
            this.act = act; this.ui = ui; this.io = io;
            this.ownerToken = ownerToken; this.target = target; this.onOpenSession = onOpenSession;
        }

        void dismissBanner() {
            if (banner != null) {
                if (banner.getParent() instanceof ViewGroup p) p.removeView(banner);
                banner = null;
            }
            bannerSessionId = "";
        }
    }

    // 值改为强引用并在 detach 显式移除，避免单次 GC 提前回收 RecoveryHost 导致 413/预警横幅静默失踪
    private static final Map<Context, RecoveryHost> HOSTS_BY_CTX = new WeakHashMap<>();

    private NativeChatRecoveryHelper() {}

    private static Context hostKey(Context ctx) {
        if (ctx == null) return null;
        Context app = ctx.getApplicationContext();
        return app != null ? app : ctx;
    }

    static void attach(Activity act, Handler ui, ExecutorService io, Object ownerToken, RecoveryTarget target,
                       Consumer<SessionSummary> onOpenSession) {
        if (act == null || ui == null || io == null || target == null) return;
        Context key = hostKey(act);
        synchronized (HOSTS_BY_CTX) {
            RecoveryHost prev = HOSTS_BY_CTX.put(key, new RecoveryHost(act, ui, io, ownerToken, target, onOpenSession));
            if (prev != null) prev.dismissBanner();
        }
    }

    static void detach(Context ctx, Object ownerToken) {
        Context key = hostKey(ctx);
        if (key == null) return;
        synchronized (HOSTS_BY_CTX) {
            RecoveryHost host = HOSTS_BY_CTX.get(key);
            if (host != null && (ownerToken == null || host.ownerToken == ownerToken)) {
                HOSTS_BY_CTX.remove(key);
                host.dismissBanner();
            }
        }
    }

    static void dismissBanner(Context ctx) {
        Context key = hostKey(ctx);
        if (key == null) return;
        final RecoveryHost host;
        synchronized (HOSTS_BY_CTX) {
            host = HOSTS_BY_CTX.get(key);
        }
        if (host == null) return;
        boolean onUi = false;
        try { onUi = Looper.myLooper() == host.ui.getLooper(); }
        catch (RuntimeException ignored) { /* 无头 JVM 桩环境按异步派发 */ }
        if (onUi) host.dismissBanner(); else host.ui.post(host::dismissBanner);
    }

    static void dispatchStreamEvent(Context ctx, NativeStreamEvent ev) {
        Context key = hostKey(ctx);
        if (key == null || ev == null) return;
        final RecoveryHost host;
        synchronized (HOSTS_BY_CTX) {
            host = HOSTS_BY_CTX.get(key);
        }
        if (host == null) return;
        if (ev instanceof NativeStreamEvent.PayloadTooLarge ptl) {
            host.ui.post(() -> showPayloadTooLargeBanner(host, ptl));
        } else if (ev instanceof NativeStreamEvent.VolumeWarning vw) {
            host.ui.post(() -> showVolumeWarningBanner(host, vw));
        }
    }

    public static RecoveryBannerModel buildPayloadTooLargeModel(NativeStreamEvent.PayloadTooLarge ptl) {
        String prompt = NativeTheme.t("当前会话包含较多图片或历史内容，已超过单次请求的容量限制。原始会话仍已保留，请压缩上下文或新建继承摘要的会话后继续。");
        String detail = formatPayloadDetailText(ptl);
        boolean avail = ptl == null || ptl.recoveryAvailable();
        return new RecoveryBannerModel(
            NativeTheme.t("请求体积超限"),
            prompt,
            detail,
            avail,
            avail,
            !detail.isEmpty()
        );
    }

    public static RecoveryBannerModel buildVolumeWarningModel(NativeStreamEvent.VolumeWarning vw) {
        String prompt = NativeTheme.t("当前会话附件图片或历史体积接近上限，建议先压缩上下文后再继续。");
        String detail = vw == null ? "" : formatVolumeDetailText(vw);
        return new RecoveryBannerModel(
            NativeTheme.t("上下文体积预警"),
            prompt,
            detail,
            true,
            false,
            !detail.isEmpty()
        );
    }

    public static String formatPayloadDetailText(NativeStreamEvent.PayloadTooLarge ptl) {
        if (ptl == null) return "";
        String srcLabel = "upstream_413".equals(ptl.source())
            ? NativeTheme.t("中转站/上游返回 HTTP 413")
            : NativeTheme.t("本地代理请求体超过容量限制");
        StringBuilder sb = new StringBuilder();
        sb.append(NativeTheme.t("拦截来源")).append("：").append(srcLabel);
        if (ptl.actualBytes() > 0L) {
            sb.append("\n").append(NativeTheme.t("当前请求体积")).append("：").append(formatMiB(ptl.actualBytes()));
        }
        if (ptl.limitBytes() > 0L) {
            sb.append("\n").append(NativeTheme.t("单次容量上限")).append("：").append(formatMiB(ptl.limitBytes()));
        }
        if (!ptl.code().isEmpty()) {
            sb.append("\n").append(NativeTheme.t("错误码")).append("：").append(ptl.code());
        }
        if (!ptl.message().isEmpty()) {
            sb.append("\n\n").append(ptl.message());
        }
        return sb.toString();
    }

    private static String formatVolumeDetailText(NativeStreamEvent.VolumeWarning vw) {
        StringBuilder sb = new StringBuilder();
        if (vw.estimatedBytes() > 0L) {
            sb.append(NativeTheme.t("估算请求体积")).append("：").append(formatMiB(vw.estimatedBytes()));
        }
        if (vw.limitBytes() > 0L) {
            if (sb.length() > 0) sb.append("\n");
            sb.append(NativeTheme.t("单次容量上限")).append("：").append(formatMiB(vw.limitBytes()));
        }
        if (vw.imageCount() > 0) {
            if (sb.length() > 0) sb.append("\n");
            sb.append(NativeTheme.t("累计图片数量")).append("：").append(vw.imageCount());
        }
        return sb.toString();
    }

    private static String formatMiB(long bytes) {
        return String.format(Locale.US, "%.1f MiB", bytes / (1024.0 * 1024.0));
    }

    public static boolean matchesActiveSession(String activeSid, String eventSid) {
        if (eventSid == null || eventSid.isEmpty()) return true;
        return activeSid != null && activeSid.equals(eventSid);
    }

    public static boolean matchesActiveSession(String activeSid, String eventSid, String trackedRunId, String eventRunId) {
        if (eventSid == null || eventSid.isEmpty()) return true;
        if (activeSid != null && !activeSid.isEmpty()) return activeSid.equals(eventSid);
        return trackedRunId != null && !trackedRunId.isEmpty() && trackedRunId.equals(eventRunId);
    }

    private static void showPayloadTooLargeBanner(RecoveryHost host, NativeStreamEvent.PayloadTooLarge ptl) {
        String activeSid = host.target.currentSessionId();
        if (!matchesActiveSession(activeSid, ptl.sessionId(), host.target.trackedRunId(), ptl.runId())) return;
        String sid = (ptl.sessionId() != null && !ptl.sessionId().isEmpty()) ? ptl.sessionId() : activeSid;
        showRecoveryBanner(host, sid, buildPayloadTooLargeModel(ptl));
    }

    private static void showVolumeWarningBanner(RecoveryHost host, NativeStreamEvent.VolumeWarning vw) {
        String activeSid = host.target.currentSessionId();
        if (!matchesActiveSession(activeSid, vw.sessionId(), host.target.trackedRunId(), vw.runId())) return;
        String sid = (vw.sessionId() != null && !vw.sessionId().isEmpty()) ? vw.sessionId() : activeSid;
        showRecoveryBanner(host, sid, buildVolumeWarningModel(vw));
    }

    private static void showRecoveryBanner(RecoveryHost host, String sessionId, RecoveryBannerModel model) {
        Activity act = host.act;
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        synchronized (HOSTS_BY_CTX) { if (HOSTS_BY_CTX.get(hostKey(act)) != host) return; }
        host.dismissBanner();
        host.bannerSessionId = sessionId == null ? "" : sessionId;

        NativeTheme theme = host.target.currentTheme();
        SkinRules rules = theme.tokens.rules;
        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(theme.dp(14), theme.dp(12), theme.dp(14), theme.dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(theme.tokens.bg2);
        bg.setCornerRadius(theme.dpF(SkinPageMetrics.cardCornerDp(rules)));
        int sw = theme.borderPx(SkinPageMetrics.cardStrokeDp(rules));
        bg.setStroke(sw, sw > 0 ? SkinPageMetrics.cardStrokeColor(theme.tokens) : 0);
        card.setBackground(bg);
        card.setElevation(0f);

        LinearLayout headRow = new LinearLayout(act);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        headRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView titleTv = new TextView(act);
        titleTv.setIncludeFontPadding(false);
        titleTv.setText(model.title());
        titleTv.setTextColor(theme.fg);
        titleTv.setTypeface(theme.uiBoldTypeface);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(13.5f));
        headRow.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView closeBtn = makeActionChip(act, theme, UiCopy.close(), false, host::dismissBanner);
        headRow.addView(closeBtn);
        card.addView(headRow);

        TextView bodyTv = new TextView(act);
        bodyTv.setIncludeFontPadding(false);
        bodyTv.setText(model.body());
        bodyTv.setTextColor(theme.fgSub);
        bodyTv.setTypeface(theme.uiTypeface);
        bodyTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
        bodyTv.setLineSpacing(theme.dpF(2f), 1.18f);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = theme.dp(6);
        card.addView(bodyTv, blp);

        LinearLayout actionsRow = new LinearLayout(act);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        actionsRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.topMargin = theme.dp(8);

        if (model.showCompact()) {
            TextView cmpBtn = makeActionChip(act, theme, NativeTheme.t("压缩上下文"), true,
                () -> triggerRecovery(host, sessionId, "compact"));
            actionsRow.addView(cmpBtn);
        }
        if (model.showNewSession()) {
            TextView newBtn = makeActionChip(act, theme, NativeTheme.t("新建会话并继承摘要"), true,
                () -> triggerRecovery(host, sessionId, "new_session"));
            LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            nlp.setMarginStart(theme.dp(10));
            actionsRow.addView(newBtn, nlp);
        }
        if (model.showDetail()) {
            TextView detBtn = makeActionChip(act, theme, NativeTheme.t("查看详细原因"), false,
                () -> showDetailDialog(host, model));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dlp.setMarginStart(theme.dp(10));
            actionsRow.addView(detBtn, dlp);
        }
        if (actionsRow.getChildCount() > 0) card.addView(actionsRow, alp);

        FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        int margin = theme.dp(12);
        flp.setMargins(margin, 0, margin, margin);
        host.target.addBannerView(card, flp);
        host.banner = card;
    }

    private static TextView makeActionChip(Activity act, NativeTheme theme, String label, boolean primary, Runnable onClick) {
        SkinRules rules = theme.tokens.rules;
        TextView btn = new TextView(act);
        btn.setIncludeFontPadding(false);
        btn.setText(label);
        btn.setSingleLine(true);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setTextColor(primary ? (rules.isCrispMono() ? theme.tokens.zyBlue : theme.accent) : theme.fgSub);
        btn.setTypeface(primary ? theme.uiBoldTypeface : theme.uiTypeface);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
        btn.setPaddingRelative(theme.dp(6), theme.dp(4), theme.dp(6), theme.dp(4));
        btn.setOnClickListener(v -> {
            if (onClick != null) onClick.run();
        });
        return btn;
    }

    private static void showDetailDialog(RecoveryHost host, RecoveryBannerModel model) {
        Activity act = host.act;
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        ThemeCompactDialog.showInfo(act, host.target.currentTheme(), model.title(), model.detailText());
    }

    static void triggerRecovery(RecoveryHost host, String sessionId, String mode) {
        if (host == null || host.io == null || host.io.isShutdown()) return;
        Activity act = host.act;
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        if (sessionId == null || sessionId.isEmpty()) {
            UiToast.show(act, host.target.currentTheme(), NativeTheme.t("当前没有可恢复的会话"));
            return;
        }
        String cwd = host.target.currentCwd();
        UiToast.show(act, host.target.currentTheme(),
            "compact".equals(mode) ? NativeTheme.t("正在压缩上下文…") : NativeTheme.t("正在创建继承摘要的新会话…"));
        try {
            host.io.execute(() -> {
                SessionRecoveryClient.RecoveryResult r = SessionRecoveryClient.recoverSession(act, sessionId, mode, cwd);
                host.ui.post(() -> applyRecoveryResult(host, sessionId, r));
            });
        } catch (RejectedExecutionException ignored) { /* 销毁阶段忽略异步恢复提交 */ }
    }

    static void applyRecoveryResult(RecoveryHost host, String origSid, SessionRecoveryClient.RecoveryResult r) {
        Activity act = host.act;
        if (act == null || act.isFinishing() || act.isDestroyed() || r == null) return;
        synchronized (HOSTS_BY_CTX) { if (HOSTS_BY_CTX.get(hostKey(act)) != host) return; }
        NativeTheme theme = host.target.currentTheme();
        if (!r.ok()) {
            UiToast.show(act, theme, r.message().isEmpty() ? NativeTheme.t("会话恢复失败，原始会话已完整保留") : r.message());
            return;
        }
        String safeOrig = origSid == null ? "" : origSid;
        if (host.bannerSessionId.isEmpty() || host.bannerSessionId.equals(safeOrig) || safeOrig.equals(host.target.currentSessionId())) {
            host.dismissBanner();
        }
        if ("in_place_compacted".equals(r.recoveredKind())) {
            if (safeOrig.equals(host.target.currentSessionId())) {
                host.target.reloadCurrent();
            }
            UiToast.show(act, theme, NativeTheme.t("上下文已压缩，可继续当前会话"));
        } else if ("inherited_new_session".equals(r.recoveredKind()) && !r.newSessionId().isEmpty()) {
            String title = r.title().isEmpty() ? NativeTheme.t("继承摘要会话") : r.title();
            if (host.onOpenSession != null) {
                host.onOpenSession.accept(new SessionSummary(
                    r.newSessionId(), title, System.currentTimeMillis(), 0L, false, 0, r.cwd()));
            }
            UiToast.show(act, theme, NativeTheme.t("已打开继承摘要的新会话，原会话仍已保留"));
        }
    }

    public static List<String> getSupportedRecoveryModesForTest() {
        return Arrays.asList("auto", "compact", "new_session");
    }
}
