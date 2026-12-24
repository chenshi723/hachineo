package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.CodexEffortResolver;
import ha.chi.neo.ui.model.CodexLoginModels.DeviceCodePhase;
import ha.chi.neo.ui.model.CodexLoginModels.DeviceCodeState;
import ha.chi.neo.ui.model.SettingsProviderModels.ProviderEntry;
import ha.chi.neo.ui.net.CodexAccountClient;
import ha.chi.neo.ui.net.DevBridgeClient;
import ha.chi.neo.ui.net.SettingsLoginClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.widgets.FormControlsKit;

import java.util.List;
import java.util.function.Consumer;

/**
 * ProviderSettingsPane 的 Codnexture (Codex) 引擎插电协作者：
 * 1) 在 APP_ENGINE="codex" 时挂载 ProviderDeviceCodeCard 与 CodexRelayCard；
 * 2) 接通 SettingsLoginClient 轮询与 SensitiveWindowGuard（FLAG_SECURE + Android 13+ 敏感剪贴板）；
 * 3) 借助 CodexEffortResolver 解析推理力度降级；同时承载下拉胶囊按钮以保持 ProviderSettingsPane <= 450 行。
 */
final class ProviderEngineSwitchHelper {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private final Context ctx;
    private final SettingsHost host;
    private final Handler mainHandler;
    private final Consumer<Runnable> execIo;
    private final Consumer<String> onProviderMutated;
    private final LinearLayout root;
    private final ProviderDeviceCodeCard deviceCard;
    private final CodexRelayCard relayCard;

    private NativeTheme theme;
    private DeviceCodeState deviceState = DeviceCodeState.idle();
    private FormControlsKit.GoldenDialog logoutDlg;
    private boolean visible, paused, destroyed;
    private int flowSeq, statusSeq;
    private final Runnable pollTask = this::pollOnce;

    ProviderEngineSwitchHelper(
        Context ctx, NativeTheme t, SettingsHost host, ProviderKeyCard.Callbacks bridge,
        Handler mainHandler, Consumer<Runnable> execIo, Consumer<String> onProviderMutated
    ) {
        this.ctx = ctx; this.theme = t; this.host = host;
        this.mainHandler = mainHandler; this.execIo = execIo; this.onProviderMutated = onProviderMutated;
        root = new LinearLayout(ctx); root.setOrientation(LinearLayout.VERTICAL);
        root.setClipChildren(false); root.setClipToPadding(false);
        deviceCard = new ProviderDeviceCodeCard(ctx, t, new DeviceCardListener());
        root.addView(deviceCard, ProviderLoginCard.mlp(MP, WC, 0, 0, 0, t.dp(10)));
        relayCard = new CodexRelayCard(ctx, t, host, bridge, mainHandler, execIo, onProviderMutated);
        relayCard.setVisibility(View.GONE);
        root.addView(relayCard, new LinearLayout.LayoutParams(MP, WC));
        root.setVisibility(NativeHostBridge.isCodex() ? View.VISIBLE : View.GONE);
        applyTheme(t);
    }

    LinearLayout view() { return root; }
    boolean isCodexActive() { return NativeHostBridge.isCodex(); }
    boolean isCreatingCustom() { return isCodexActive() && relayCard.isCreatingNew(); }

    void enterNewCustomDraft(Runnable onCancel) {
        if (!isCodexActive() || destroyed) return;
        mainHandler.removeCallbacks(pollTask); deviceCard.onHostBackgrounded();
        deviceCard.setVisibility(View.GONE); relayCard.setVisibility(View.VISIBLE);
        relayCard.enterNewDraft(onCancel);
    }

    void bindProvider(ProviderEntry p, boolean resetForm) {
        if (!isCodexActive() || destroyed) return;
        boolean showLogin = p == null || p.supportsLogin();
        deviceCard.setVisibility(showLogin ? View.VISIBLE : View.GONE);
        relayCard.setVisibility(showLogin ? View.GONE : View.VISIBLE);
        if (showLogin) {
            if (visible && !paused) { deviceCard.onHostForegrounded(SystemClock.elapsedRealtime()); schedulePollIfNeeded(); }
        } else {
            mainHandler.removeCallbacks(pollTask);
            deviceCard.onHostBackgrounded();
            relayCard.bind(p, resetForm);
        }
    }

    void onEnter() {
        if (!isCodexActive() || destroyed) return;
        visible = true;
        paused = false;
        deviceCard.onHostForegrounded(SystemClock.elapsedRealtime());
        deviceState = deviceCard.currentState();
        schedulePollIfNeeded();
        if (!isLoginFlowInProgress()) refreshAccountStatus(false);
    }

    void onLeave() {
        visible = false;
        paused = false;
        mainHandler.removeCallbacks(pollTask);
        dismissLogoutDialog();
        deviceCard.onHostBackgrounded();
    }

    void onPause() {
        paused = true;
        mainHandler.removeCallbacks(pollTask);
        deviceCard.onHostBackgrounded();
    }

    void onResume() {
        if (!isCodexActive() || destroyed) return;
        paused = false;
        if (visible) {
            deviceCard.onHostForegrounded(SystemClock.elapsedRealtime());
            deviceState = deviceCard.currentState();
            schedulePollIfNeeded();
            if (isLoginFlowInProgress()) pollOnce();
            else refreshAccountStatus(false);
        }
    }

    void onWindowVisibilityChanged(int visibility) {
        if (!isCodexActive() || destroyed) return;
        if (visibility != View.VISIBLE) {
            mainHandler.removeCallbacks(pollTask);
            deviceCard.onHostBackgrounded();
        } else if (visible && !paused) {
            deviceCard.onHostForegrounded(SystemClock.elapsedRealtime());
            deviceState = deviceCard.currentState();
            schedulePollIfNeeded();
        }
    }

    void applyTheme(NativeTheme t) {
        if (t == null) return;
        theme = t;
        deviceCard.applyTheme(t);
        relayCard.applyTheme(t);
    }

    void syncCopy() {
        relayCard.syncCopy();
        deviceCard.applyTheme(theme);
    }

    void onQuotaSignal() {
        if (!isCodexActive() || destroyed || !visible || paused || isLoginFlowInProgress()) return;
        refreshAccountStatus(false);
    }

    void destroy() {
        destroyed = true;
        visible = false;
        mainHandler.removeCallbacks(pollTask);
        dismissLogoutDialog();
        deviceCard.destroy();
        relayCard.destroy();
    }

    private void dismissLogoutDialog() {
        FormControlsKit.GoldenDialog d = logoutDlg;
        logoutDlg = null;
        if (d != null && d.isShowing()) {
            try { d.dismiss(); } catch (IllegalArgumentException ignored) { /* 窗口已销毁 */ }
        }
    }

    /** Codnexture 模式下校验并自动降级模型不支持的推理力度。 */
    static String resolveCodexEffort(String preferredWire, String modelSlug, List<String> availableLevels, Consumer<String> onDowngradedToast) {
        if (!NativeHostBridge.isCodex() || preferredWire == null || preferredWire.isEmpty()) return preferredWire == null ? "" : preferredWire;
        CodexEffortResolver.WireResolution res = CodexEffortResolver.resolveWire(preferredWire, modelSlug, availableLevels);
        if (res.downgraded() && onDowngradedToast != null) {
            onDowngradedToast.accept(NativeTheme.f("当前模型不支持 {0}，已自动调整为 {1}", res.preferredWire(), res.effectiveWire()));
        }
        return res.effectiveWire();
    }

    private boolean isLoginFlowInProgress() {
        DeviceCodePhase p = deviceState.phase();
        return p == DeviceCodePhase.REQUESTING
            || p == DeviceCodePhase.SHOWING_CODE
            || p == DeviceCodePhase.POLLING
            || p == DeviceCodePhase.PAUSED_BACKGROUND;
    }

    private void refreshAccountStatus(boolean force) {
        if (destroyed || !isCodexActive()) return;
        final int seq = ++statusSeq;
        final Context appCtx = ctx.getApplicationContext();
        execIo.accept(() -> {
            DevBridgeClient.FetchResult raw = SettingsLoginClient.fetchCodexLoginStatusRaw(appCtx, force);
            CodexAccountClient.AccountStatusResult res =
                CodexAccountClient.parseAccountStatusBody(raw.body(), raw.statusCode(), raw.error());
            CodexQuotaCardHelper.RateLimitsSnapshot limits = CodexQuotaCardHelper.parseRateLimits(raw.body());
            mainHandler.post(() -> {
                if (destroyed || seq != statusSeq || !res.ok() || isLoginFlowInProgress()) return;
                long now = SystemClock.elapsedRealtime();
                if (res.loggedIn()) {
                    String lbl = res.accountLabel().isEmpty() ? "ChatGPT" : res.accountLabel();
                    deviceState = DeviceCodeState.idle().onSucceeded(lbl);
                    deviceCard.setRateLimits(limits);
                    deviceCard.bindState(deviceState, now);
                } else if (deviceState.phase() == DeviceCodePhase.SUCCEEDED) {
                    deviceState = DeviceCodeState.idle();
                    deviceCard.setRateLimits(CodexQuotaCardHelper.RateLimitsSnapshot.EMPTY);
                    deviceCard.bindState(deviceState, now);
                }
            });
        });
    }

    private void startBrowserOAuth() {
        if (destroyed) return;
        mainHandler.removeCallbacks(pollTask);
        final int seq = ++flowSeq;
        deviceState = DeviceCodeState.requesting();
        deviceCard.bindState(deviceState, SystemClock.elapsedRealtime());
        final Context appCtx = ctx.getApplicationContext();
        execIo.accept(() -> {
            CodexAccountClient.OAuthStartResult res = CodexAccountClient.startBrowserOAuth(appCtx);
            mainHandler.post(() -> {
                if (destroyed || seq != flowSeq) return;
                long now = SystemClock.elapsedRealtime();
                if (!res.ok() || res.authUrl().isEmpty()) {
                    deviceState = deviceState.onFailed(res.error(), res.statusCode());
                    deviceCard.bindState(deviceState, now);
                    return;
                }
                deviceState = DeviceCodeState.issued(
                    res.loginId(), "", res.authUrl(), res.authUrl(), res.expiresInSec(), res.intervalSec(), now
                ).startPolling(now);
                deviceCard.bindState(deviceState, now);
                if (host != null) host.openExternalUrl(res.authUrl());
                schedulePollIfNeeded();
            });
        });
    }

    private void logout() {
        if (destroyed) return;
        dismissLogoutDialog();
        logoutDlg = CodexQuotaCardHelper.showLogoutConfirm(ctx, theme, this::performLogout);
    }

    private void performLogout() {
        if (destroyed) return;
        final Context appCtx = ctx.getApplicationContext();
        execIo.accept(() -> {
            SettingsLoginClient.OpResult res = CodexAccountClient.logoutCodex(appCtx);
            mainHandler.post(() -> {
                if (destroyed) return;
                if (!res.ok()) {
                    String err = res.error().isEmpty() ? "?" : res.error();
                    if (host != null) host.toast(NativeTheme.f("退出失败：{0}", err));
                    return;
                }
                mainHandler.removeCallbacks(pollTask);
                ++flowSeq;
                deviceState = DeviceCodeState.idle();
                deviceCard.setRateLimits(CodexQuotaCardHelper.RateLimitsSnapshot.EMPTY);
                deviceCard.bindState(deviceState, SystemClock.elapsedRealtime());
                if (host != null) host.toast(NativeTheme.t("已退出登录"));
                if (onProviderMutated != null) onProviderMutated.accept("");
            });
        });
    }

    private void startDeviceCode() {
        if (destroyed) return;
        mainHandler.removeCallbacks(pollTask);
        final int seq = ++flowSeq;
        deviceState = DeviceCodeState.requesting();
        deviceCard.bindState(deviceState, SystemClock.elapsedRealtime());
        final Context appCtx = ctx.getApplicationContext();
        execIo.accept(() -> {
            SettingsLoginClient.DeviceCodeStartResult res =
                SettingsLoginClient.startDeviceCode(appCtx, SystemClock.elapsedRealtime());
            mainHandler.post(() -> {
                if (destroyed || seq != flowSeq) return;
                if (!res.ok() || res.state() == null || !res.state().isAwaitingVerification() || res.state().userCode().isEmpty()) {
                    deviceState = deviceState.onFailed(res.error(), res.statusCode());
                    deviceCard.bindState(deviceState, SystemClock.elapsedRealtime());
                    return;
                }
                long now = SystemClock.elapsedRealtime();
                deviceState = res.state().startPolling(now);
                deviceCard.bindState(deviceState, now);
                schedulePollIfNeeded();
            });
        });
    }

    private void pollOnce() {
        if (destroyed || !visible || paused || !deviceState.isAwaitingVerification()) return;
        long now = SystemClock.elapsedRealtime();
        if (deviceState.isExpiredAt(now)) {
            deviceState = deviceState.markExpired();
            deviceCard.bindState(deviceState, now);
            return;
        }
        final int seq = flowSeq;
        final String authId = deviceState.deviceAuthId();
        final Context appCtx = ctx.getApplicationContext();
        execIo.accept(() -> {
            SettingsLoginClient.DeviceCodePollResult res = SettingsLoginClient.pollDeviceCode(appCtx, authId);
            mainHandler.post(() -> {
                if (destroyed || seq != flowSeq) return;
                long ts = SystemClock.elapsedRealtime();
                if (!res.ok()) {
                    deviceState = deviceState.onPollPending(ts, false, true);
                    deviceCard.bindState(deviceState, ts);
                    schedulePollIfNeeded();
                    return;
                }
                switch (res.status()) {
                    case PENDING -> {
                        deviceState = deviceState.onPollPending(ts, false, false);
                        deviceCard.bindState(deviceState, ts);
                        schedulePollIfNeeded();
                    }
                    case SLOW_DOWN -> {
                        deviceState = deviceState.onPollPending(ts, true, false);
                        deviceCard.bindState(deviceState, ts);
                        schedulePollIfNeeded();
                    }
                    case SUCCEEDED -> {
                        deviceState = deviceState.onSucceeded(res.accountLabel());
                        deviceCard.bindState(deviceState, ts);
                        if (host != null) host.toast(NativeTheme.t("已登录"));
                        if (onProviderMutated != null) onProviderMutated.accept("");
                        refreshAccountStatus(true);
                    }
                    case EXPIRED -> {
                        deviceState = deviceState.markExpired();
                        deviceCard.bindState(deviceState, ts);
                    }
                    case CANCELLED -> {
                        deviceState = deviceState.onCancelled();
                        deviceCard.bindState(deviceState, ts);
                    }
                    default -> {
                        deviceState = deviceState.onFailed(res.error(), res.statusCode());
                        deviceCard.bindState(deviceState, ts);
                    }
                }
            });
        });
    }

    private void cancelDeviceCode() {
        if (destroyed) return;
        mainHandler.removeCallbacks(pollTask);
        final String authId = deviceState.deviceAuthId();
        ++flowSeq;
        deviceState = deviceState.onCancelled();
        deviceCard.bindState(deviceState, SystemClock.elapsedRealtime());
        if (!authId.isEmpty()) {
            final Context appCtx = ctx.getApplicationContext();
            execIo.accept(() -> SettingsLoginClient.cancelDeviceCode(appCtx, authId));
        }
    }

    private void schedulePollIfNeeded() {
        mainHandler.removeCallbacks(pollTask);
        if (!destroyed && visible && !paused && deviceState.phase() == DeviceCodePhase.POLLING) {
            mainHandler.postDelayed(pollTask, deviceState.intervalSec() * 1000L);
        }
    }

    private final class DeviceCardListener implements ProviderDeviceCodeCard.Listener {
        @Override public void onRequestNewCode() { startDeviceCode(); }
        @Override public void onRequestBrowserOAuth() { startBrowserOAuth(); }
        @Override public void onLogout() { logout(); }
        @Override public void onCancelLogin() { cancelDeviceCode(); }
        @Override public void onOpenVerificationUrl(String url) {
            if (host != null && url != null && !url.isEmpty()) host.openExternalUrl(url);
        }
        @Override public void onCopySensitiveCode(String userCode) {
            if (userCode == null || userCode.isEmpty()) return;
            boolean ok = NativeHostBridge.copySensitiveText(ctx, "Codex Device Code", userCode);
            if (host != null) host.toast(ok ? NativeTheme.t("已复制验证码") : NativeTheme.t("复制失败"));
        }
        @Override public void onSensitiveDisplayChanged(boolean showing) { /* 保留截屏能力，敏感复制仍走 EXTRA_IS_SENSITIVE */ }
        @Override public void onCountdownExpired(DeviceCodeState expiredState) {
            deviceState = expiredState;
            mainHandler.removeCallbacks(pollTask);
        }
    }

    /** 统一选择下拉胶囊按钮（从 ProviderSettingsPane 外拆以严守 <= 450 行上限）。 */
    static final class PickerButton extends LinearLayout {
        private final TextView labelTv;
        private final ImageView chevIv;
        private final GradientDrawable bg = new GradientDrawable();

        PickerButton(Context ctx, NativeTheme t, OnClickListener onClick) {
            super(ctx);
            setOrientation(HORIZONTAL); setGravity(Gravity.CENTER_VERTICAL); setBaselineAligned(false);
            setClickable(true); setFocusable(true); setStateListAnimator(null); setBackground(bg); setOnClickListener(onClick);
            labelTv = ProviderLoginCard.makeTv(ctx, t, 13f, false, t.fg, false, "—");
            labelTv.setSingleLine(true); labelTv.setEllipsize(TextUtils.TruncateAt.END);
            addView(labelTv, new LayoutParams(WC, WC, 1f));
            chevIv = new ImageView(ctx); chevIv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            addView(chevIv, ProviderLoginCard.mlp(t.dp(14), t.dp(14), t.dp(6), 0, 0, 0));
            applyTheme(t);
        }

        void setLabel(String s) { labelTv.setText(s == null || s.isEmpty() ? "—" : s); }

        @Override public void setEnabled(boolean en) {
            super.setEnabled(en);
            setAlpha(en ? 1f : 0.45f);
        }

        void applyTheme(NativeTheme t) {
            setPadding(t.dp(10), t.dp(7), t.dp(8), t.dp(7));
            bg.setColor(SkinPageMetrics.inputBgColor(t.tokens, t.dark));
            bg.setCornerRadius(t.dpF(8f));
            bg.setStroke(t.borderPx(1f), t.border);
            ProviderLoginCard.styleTv(labelTv, t, 13f, false, t.fg, false);
            ThemeIcons.applyTo(chevIv, "ic_chev_down", t.tokens.fg3Decor);
        }
    }
}
