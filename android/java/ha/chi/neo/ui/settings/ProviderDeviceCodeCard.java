package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.CodexLoginModels.DeviceCodePhase;
import ha.chi.neo.ui.model.CodexLoginModels.DeviceCodeState;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FlowRow;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.Locale;

/**
 * Codex Device Code 登录纯 Java 展示卡片：
 * 展示 userCode、验证链接、单调钟倒计时、弱网降级条、复制验证码、刷新与取消按钮；
 * 通过 Listener 回调宿主触发 SensitiveWindowGuard（FLAG_SECURE 与 Android 13+ 敏感剪贴板）。
 */
public final class ProviderDeviceCodeCard extends LinearLayout {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final long TICK_MS = 1_000L;

    /** 卡片交互与敏感态回调（由宿主壳对接 SettingsLoginClient / CodexAccountClient）。 */
    public interface Listener {
        void onRequestNewCode();
        default void onRequestBrowserOAuth() {}
        default void onLogout() {}
        void onCancelLogin();
        void onOpenVerificationUrl(String url);
        /** 复制验证码回调：宿主应经 SensitiveWindowGuard.copySensitiveText 写入剪贴板。 */
        void onCopySensitiveCode(String userCode);
        /** 敏感验证码展示态变更回调。 */
        default void onSensitiveDisplayChanged(boolean showingSensitiveCode) {}
        /** 本地倒计时归零过期通知。 */
        default void onCountdownExpired(DeviceCodeState expiredState) {}
    }

    private final GradientDrawable cardBg = new GradientDrawable();
    private final GradientDrawable codeBoxBg = new GradientDrawable();
    private final TextView titleTv;
    private final PageShellKit.StatusPill statusPill;
    private final TextView guideTv;
    private final TextView userCodeTv;
    private final TextView urlTv;
    private final TextView countdownTv;
    private final PageShellKit.BannerView degradedBanner;
    private final TextView detailTv;
    private final LinearLayout quotaBox;
    private final FlowRow actionsRow;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable tickRunnable = this::onTick;

    private NativeTheme theme;
    private Listener listener;
    private DeviceCodeState state = DeviceCodeState.idle();
    private CodexQuotaCardHelper.RateLimitsSnapshot rateLimits = CodexQuotaCardHelper.RateLimitsSnapshot.EMPTY;
    private boolean sensitiveActive;
    private boolean tickerRunning;
    private boolean destroyed;

    public ProviderDeviceCodeCard(Context ctx, NativeTheme t, Listener listener) {
        super(ctx);
        setOrientation(VERTICAL);
        setClipChildren(false);
        setClipToPadding(false);
        this.theme = t;
        this.listener = listener;

        LinearLayout header = new LinearLayout(ctx);
        header.setOrientation(HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        titleTv = ProviderLoginCard.makeTv(ctx, t, 14f, true, t.fg, false, NativeTheme.t("ChatGPT / Codex 账户登录"));
        header.addView(titleTv, new LayoutParams(0, WC, 1f));
        statusPill = new PageShellKit.StatusPill(ctx, t, "neutral", NativeTheme.t("未登录"), true);
        header.addView(statusPill, ProviderLoginCard.mlp(WC, WC, t.dp(8), 0, 0, 0));
        addView(header, new LayoutParams(MP, WC));

        guideTv = ProviderLoginCard.makeTv(ctx, t, 12.5f, false, t.fgSub, false, NativeTheme.t("请在浏览器打开以下链接并输入验证码："));
        guideTv.setVisibility(GONE);
        addView(guideTv, ProviderLoginCard.mlp(MP, WC, 0, t.dp(8), 0, 0));

        userCodeTv = ProviderLoginCard.makeTv(ctx, t, 22f, true, t.fg, true, "");
        userCodeTv.setGravity(Gravity.CENTER);
        userCodeTv.setLetterSpacing(0.14f);
        userCodeTv.setVisibility(GONE);
        addView(userCodeTv, ProviderLoginCard.mlp(MP, WC, 0, t.dp(8), 0, 0));

        urlTv = ProviderLoginCard.makeTv(ctx, t, 12f, false, t.accent, true, "");
        urlTv.setVisibility(GONE);
        addView(urlTv, ProviderLoginCard.mlp(MP, WC, 0, t.dp(6), 0, 0));

        countdownTv = ProviderLoginCard.makeTv(ctx, t, 12.5f, false, t.fgMuted, true, "");
        countdownTv.setVisibility(GONE);
        addView(countdownTv, ProviderLoginCard.mlp(MP, WC, 0, t.dp(4), 0, 0));

        degradedBanner = new PageShellKit.BannerView(
            ctx, t, "warn", NativeTheme.t("网络较弱，当前验证码仍有效，请继续完成验证。")
        );
        degradedBanner.setVisibility(GONE);
        addView(degradedBanner, ProviderLoginCard.mlp(MP, WC, 0, t.dp(8), 0, 0));

        detailTv = ProviderLoginCard.makeTv(ctx, t, 12.5f, false, t.fgSub, false, "");
        detailTv.setVisibility(GONE);
        addView(detailTv, ProviderLoginCard.mlp(MP, WC, 0, t.dp(6), 0, 0));

        quotaBox = new LinearLayout(ctx);
        quotaBox.setOrientation(VERTICAL);
        quotaBox.setVisibility(GONE);
        addView(quotaBox, ProviderLoginCard.mlp(MP, WC, 0, t.dp(8), 0, 0));

        actionsRow = new FlowRow(ctx, t.dp(6), t.dp(6));
        addView(actionsRow, ProviderLoginCard.mlp(MP, WC, 0, t.dp(10), 0, 0));

        applyTheme(t);
        render(SystemClock.elapsedRealtime());
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public DeviceCodeState currentState() {
        return state;
    }

    /** 更新已登录账户的限流配额快照并刷新额度条。 */
    public void setRateLimits(CodexQuotaCardHelper.RateLimitsSnapshot snap) {
        if (destroyed) return;
        this.rateLimits = snap == null ? CodexQuotaCardHelper.RateLimitsSnapshot.EMPTY : snap;
        if (state.phase() == DeviceCodePhase.SUCCEEDED) {
            CodexQuotaCardHelper.renderRateLimitsBox(getContext(), theme, quotaBox, rateLimits);
        } else {
            quotaBox.setVisibility(GONE);
        }
    }

    /** 绑定最新登录状态并依据当前单调钟重绘（防休眠倒计时漂移）。 */
    public void bindState(DeviceCodeState nextState, long nowElapsedMs) {
        if (destroyed) return;
        this.state = nextState == null ? DeviceCodeState.idle() : nextState;
        syncSensitiveFlag(isSensitivePhase(this.state.phase()) && !this.state.userCode().isEmpty());
        render(nowElapsedMs);
        syncTicker();
    }

    /** 仅刷新倒计时文案；若按截止时间戳已归零则切为 EXPIRED 并回调宿主。 */
    public void updateCountdown(long nowElapsedMs) {
        if (destroyed || !state.isAwaitingVerification()) return;
        if (state.isExpiredAt(nowElapsedMs)) {
            DeviceCodeState expired = state.markExpired();
            state = expired;
            syncSensitiveFlag(false);
            stopTicker();
            render(nowElapsedMs);
            if (listener != null) listener.onCountdownExpired(expired);
            return;
        }
        long rem = state.remainingSeconds(nowElapsedMs);
        countdownTv.setText(NativeTheme.f("剩余时间：{0}", formatCountdown(rem)));
        countdownTv.setVisibility(VISIBLE);
    }

    /** 切后台/锁屏时停止 UI 1s 定时刷新，保留 userCode 与 deadlineElapsedMs。 */
    public void onHostBackgrounded() {
        stopTicker();
        if (state.isAwaitingVerification()) {
            state = state.onBackgroundPause();
            render(SystemClock.elapsedRealtime());
        }
    }

    /** 回到前台时依据绝对截止时间戳重算剩余时间，自动处理过期或恢复显示。 */
    public void onHostForegrounded(long nowElapsedMs) {
        if (destroyed) return;
        if (state.phase() == DeviceCodePhase.PAUSED_BACKGROUND || state.isAwaitingVerification()) {
            DeviceCodeState resumed = state.onForegroundResume(nowElapsedMs);
            boolean becameExpired = resumed.phase() == DeviceCodePhase.EXPIRED
                && state.phase() != DeviceCodePhase.EXPIRED;
            state = resumed;
            syncSensitiveFlag(isSensitivePhase(state.phase()) && !state.userCode().isEmpty());
            render(nowElapsedMs);
            syncTicker();
            if (becameExpired && listener != null) listener.onCountdownExpired(resumed);
        }
    }

    public void applyTheme(NativeTheme t) {
        if (t == null) return;
        this.theme = t;
        PageShellKit.applyCardChrome(this, t, cardBg, 14, 12);
        codeBoxBg.setColor(SkinPageMetrics.inputBgColor(t.tokens, t.dark));
        codeBoxBg.setCornerRadius(t.dpF(10f));
        codeBoxBg.setStroke(t.borderPx(1f), t.border);
        userCodeTv.setBackground(codeBoxBg);
        userCodeTv.setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10));
        ProviderLoginCard.styleTv(titleTv, t, 14f, true, t.fg, false);
        ProviderLoginCard.styleTv(guideTv, t, 12.5f, false, t.fgSub, false);
        ProviderLoginCard.styleTv(userCodeTv, t, 22f, true, t.fg, true);
        ProviderLoginCard.styleTv(urlTv, t, 12f, false, t.accent, true);
        ProviderLoginCard.styleTv(countdownTv, t, 12.5f, false, t.fgMuted, true);
        ProviderLoginCard.styleTv(detailTv, t, 12.5f, false, t.fgSub, false);
        statusPill.applyTheme(t);
        degradedBanner.applyTheme(t);
        render(SystemClock.elapsedRealtime());
    }

    public void destroy() {
        destroyed = true;
        stopTicker();
        mainHandler.removeCallbacksAndMessages(null);
        syncSensitiveFlag(false);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        stopTicker();
        syncSensitiveFlag(false);
    }

    private void render(long nowElapsedMs) {
        if (theme == null) return;
        DeviceCodePhase phase = state.phase();
        statusPill.setStatus(statusKindFor(phase), statusLabelFor(phase));
        boolean awaiting = state.isAwaitingVerification();
        boolean showCode = awaiting && !state.userCode().isEmpty();
        String launchUrl = state.preferredLaunchUri();
        boolean showOAuth = awaiting && state.userCode().isEmpty() && !launchUrl.isEmpty();
        titleTv.setText(NativeTheme.t("ChatGPT / Codex 账户登录"));
        guideTv.setText(showOAuth
            ? NativeTheme.t("请在打开的浏览器中完成 ChatGPT 授权，完成后自动返回。")
            : NativeTheme.t("请在浏览器打开以下链接并输入验证码："));
        guideTv.setVisibility(showCode || showOAuth ? VISIBLE : GONE);
        userCodeTv.setVisibility(showCode ? VISIBLE : GONE);
        if (showCode) userCodeTv.setText(state.userCode());

        boolean showUrl = (showCode || showOAuth) && !launchUrl.isEmpty();
        urlTv.setVisibility(showUrl ? VISIBLE : GONE);
        if (showUrl) urlTv.setText(launchUrl);

        if ((showCode || showOAuth) && state.deadlineElapsedMs() > 0L) {
            long rem = state.remainingSeconds(nowElapsedMs);
            countdownTv.setText(NativeTheme.f("剩余时间：{0}", formatCountdown(rem)));
            countdownTv.setVisibility(VISIBLE);
        } else {
            countdownTv.setVisibility(GONE);
        }

        degradedBanner.setVisibility((showCode || showOAuth) && state.networkDegraded() ? VISIBLE : GONE);
        renderDetailText(phase);
        if (phase == DeviceCodePhase.SUCCEEDED) {
            CodexQuotaCardHelper.renderRateLimitsBox(getContext(), theme, quotaBox, rateLimits);
        } else {
            quotaBox.setVisibility(GONE);
        }
        rebuildActions(phase, showCode, showOAuth, launchUrl);
    }

    private void renderDetailText(DeviceCodePhase phase) {
        String text = "";
        int color = theme.fgSub;
        switch (phase) {
            case PAUSED_BACKGROUND -> text = NativeTheme.t("已切到后台，回到前台后自动继续");
            case EXPIRED -> {
                text = NativeTheme.t("验证码已过期，请重新获取。");
                color = theme.warnColor;
            }
            case SUCCEEDED -> {
                text = state.accountLabel().isEmpty() ? NativeTheme.t("已登录") : state.accountLabel();
                color = theme.okColor;
            }
            case FAILED -> {
                text = state.errorMessage().isEmpty() ? NativeTheme.t("登录失败") : state.errorMessage();
                color = theme.errColor;
            }
            default -> { /* 其余状态不显示额外说明行 */ }
        }
        detailTv.setText(text);
        detailTv.setTextColor(color);
        detailTv.setVisibility(text.isEmpty() ? GONE : VISIBLE);
    }

    private void rebuildActions(DeviceCodePhase phase, boolean showCode, boolean showOAuth, String launchUrl) {
        actionsRow.removeAllViews();
        Context ctx = getContext();
        if (showCode) {
            actionsRow.addView(PageShellKit.StyledButton.makeButton(
                ctx, theme, NativeTheme.t("复制验证码"), "primary", true,
                () -> { if (listener != null) listener.onCopySensitiveCode(state.userCode()); }
            ));
            if (!launchUrl.isEmpty()) {
                actionsRow.addView(PageShellKit.StyledButton.makeButton(
                    ctx, theme, NativeTheme.t("打开验证页"), "ghost", true,
                    () -> { if (listener != null) listener.onOpenVerificationUrl(launchUrl); }
                ));
            }
            actionsRow.addView(PageShellKit.StyledButton.makeButton(
                ctx, theme, NativeTheme.t("重新获取"), "ghost", true,
                () -> { if (listener != null) listener.onRequestNewCode(); }
            ));
            actionsRow.addView(PageShellKit.StyledButton.makeButton(
                ctx, theme, NativeTheme.t("取消登录"), "danger", true,
                () -> { if (listener != null) listener.onCancelLogin(); }
            ));
        } else if (showOAuth) {
            actionsRow.addView(PageShellKit.StyledButton.makeButton(
                ctx, theme, NativeTheme.t("打开验证页"), "primary", true,
                () -> { if (listener != null) listener.onOpenVerificationUrl(launchUrl); }
            ));
            actionsRow.addView(PageShellKit.StyledButton.makeButton(
                ctx, theme, NativeTheme.t("改用设备码"), "ghost", true,
                () -> { if (listener != null) listener.onRequestNewCode(); }
            ));
            actionsRow.addView(PageShellKit.StyledButton.makeButton(
                ctx, theme, NativeTheme.t("取消登录"), "danger", true,
                () -> { if (listener != null) listener.onCancelLogin(); }
            ));
        } else if (phase == DeviceCodePhase.REQUESTING) {
            actionsRow.addView(PageShellKit.StyledButton.makeButton(
                ctx, theme, NativeTheme.t("取消登录"), "ghost", true,
                () -> { if (listener != null) listener.onCancelLogin(); }
            ));
        } else if (phase == DeviceCodePhase.SUCCEEDED) {
            actionsRow.addView(PageShellKit.StyledButton.makeButton(
                ctx, theme, NativeTheme.t("切换账户"), "ghost", true,
                () -> { if (listener != null) listener.onRequestBrowserOAuth(); }
            ));
            actionsRow.addView(PageShellKit.StyledButton.makeButton(
                ctx, theme, NativeTheme.t("退出登录"), "danger", true,
                () -> { if (listener != null) listener.onLogout(); }
            ));
        } else {
            actionsRow.addView(PageShellKit.StyledButton.makeButton(
                ctx, theme, NativeTheme.t("浏览器登录 ChatGPT"), "primary", true,
                () -> { if (listener != null) listener.onRequestBrowserOAuth(); }
            ));
            String btnLabel = (phase == DeviceCodePhase.EXPIRED || phase == DeviceCodePhase.FAILED)
                ? NativeTheme.t("重新获取设备码")
                : NativeTheme.t("获取设备码");
            actionsRow.addView(PageShellKit.StyledButton.makeButton(
                ctx, theme, btnLabel, "ghost", true,
                () -> { if (listener != null) listener.onRequestNewCode(); }
            ));
        }
    }

    private void onTick() {
        if (!tickerRunning || destroyed) return;
        updateCountdown(SystemClock.elapsedRealtime());
        if (tickerRunning && !destroyed) {
            mainHandler.postDelayed(tickRunnable, TICK_MS);
        }
    }

    private void syncTicker() {
        boolean shouldTick = !destroyed && state.isAwaitingVerification()
            && state.phase() != DeviceCodePhase.PAUSED_BACKGROUND && state.deadlineElapsedMs() > 0L;
        if (shouldTick && !tickerRunning) {
            tickerRunning = true;
            mainHandler.postDelayed(tickRunnable, TICK_MS);
        } else if (!shouldTick && tickerRunning) {
            stopTicker();
        }
    }

    private void stopTicker() {
        tickerRunning = false;
        mainHandler.removeCallbacks(tickRunnable);
    }

    private void syncSensitiveFlag(boolean next) {
        if (sensitiveActive == next) return;
        sensitiveActive = next;
        if (listener != null) {
            listener.onSensitiveDisplayChanged(next);
        }
    }

    private static String statusLabelFor(DeviceCodePhase phase) {
        if (phase == null) return NativeTheme.t("未登录");
        return switch (phase) {
            case IDLE -> NativeTheme.t("未登录");
            case REQUESTING -> NativeTheme.t("正在请求设备码…");
            case SHOWING_CODE -> NativeTheme.t("等待验证");
            case POLLING -> NativeTheme.t("等待完成授权…");
            case PAUSED_BACKGROUND -> NativeTheme.t("等待验证");
            case EXPIRED -> NativeTheme.t("设备码已过期");
            case SUCCEEDED -> NativeTheme.t("已登录");
            case FAILED -> NativeTheme.t("登录失败");
            case CANCELLED -> UiCopy.cancelled();
        };
    }

    // ── 纯 JVM 可测静态辅助方法 ──

    /** 格式化剩余倒计时秒数为 MM:SS（超 1 小时输出 H:MM:SS）。 */
    public static String formatCountdown(long remainingSeconds) {
        long sec = Math.max(0L, remainingSeconds);
        long hours = sec / 3600L;
        long mins = (sec % 3600L) / 60L;
        long rem = sec % 60L;
        if (hours > 0L) {
            return String.format(Locale.ROOT, "%d:%02d:%02d", hours, mins, rem);
        }
        return String.format(Locale.ROOT, "%02d:%02d", mins, rem);
    }

    /** 将 DeviceCodePhase 映射到 StatusPill 语义色调。 */
    public static String statusKindFor(DeviceCodePhase phase) {
        if (phase == null) return "neutral";
        return switch (phase) {
            case REQUESTING, SHOWING_CODE, POLLING -> "acc";
            case PAUSED_BACKGROUND, EXPIRED -> "warn";
            case SUCCEEDED -> "ok";
            case FAILED -> "err";
            case IDLE, CANCELLED -> "neutral";
        };
    }

    /** 判断该登录阶段是否正在界面明文展示验证码（用于触发 FLAG_SECURE）。 */
    public static boolean isSensitivePhase(DeviceCodePhase phase) {
        return phase == DeviceCodePhase.SHOWING_CODE
            || phase == DeviceCodePhase.POLLING
            || phase == DeviceCodePhase.PAUSED_BACKGROUND;
    }
}
