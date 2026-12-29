package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.SettingsProviderModels.LoginStartInfo;
import ha.chi.neo.ui.model.SettingsProviderModels.LoginStatus;
import ha.chi.neo.ui.model.SettingsProviderModels.ProviderEntry;
import ha.chi.neo.ui.model.UsageModels;
import ha.chi.neo.ui.net.SettingsProviderClient;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;
import ha.chi.neo.ui.widgets.QuotaMeter;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/** 账户登录配置卡（Google Antigravity 个人/企业 OAuth、2s 轮询、VerificationRequired 横幅、授权码、终端透传、多组 5h/7d 额度条）。 */
public final class ProviderLoginCard extends LinearLayout {
    static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final long POLL_MS = 2_000L;

    public interface Callbacks {
        void onUseProvider(ProviderEntry provider);
        void onLoginChanged(boolean loggedIn, boolean refreshModels);
        void onLoginStatusChanged(LoginStatus status);
        boolean isPaneVisible(int visitToken);
        int currentVisitToken();
        void execIo(Runnable task);
        void trackDialog(FormControlsKit.GoldenDialog dialog);
    }

    private final SettingsHost host;
    private final Callbacks cb;
    private final GradientDrawable cardBg = new GradientDrawable();
    private final TextView titleTv, stateTv, staleTv, hintTv;
    private final PageShellKit.BannerView verifyBanner;
    private final LinearLayout quotaBox, flowBox;
    private final FlowRow actionsRow;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable pollStep = this::runPollStep;
    private NativeTheme theme; private ProviderEntry provider; private LoginStatus lastStatus;
    private TextView useBtn; private String loginMethod = "personal", openedAuthUrl = "", flowAuthUrl = "";
    private int statusSeq, startSeq, watchGen, watchVisit;
    private boolean polling, logoutBusy, flowVisible, useBusy, termOpening, destroyed;

    public ProviderLoginCard(Context ctx, NativeTheme t, SettingsHost host, Callbacks cb) {
        super(ctx);
        setOrientation(VERTICAL); setClipChildren(false); setClipToPadding(false);
        this.theme = t; this.host = host; this.cb = cb;
        titleTv = makeTv(ctx, t, 13f, true, t.fgSub, false, ""); addView(titleTv, new LayoutParams(MP, WC));
        stateTv = makeTv(ctx, t, 13.5f, false, t.fg, false, ""); addView(stateTv, mlp(MP, WC, 0, t.dp(6), 0, 0));
        staleTv = makeTv(ctx, t, 12f, false, t.fgMuted, false, ""); staleTv.setVisibility(GONE); addView(staleTv, mlp(MP, WC, 0, t.dp(2), 0, 0));
        verifyBanner = new PageShellKit.BannerView(ctx, t, "warn", ""); verifyBanner.setVisibility(GONE); addView(verifyBanner, mlp(MP, WC, 0, t.dp(8), 0, 0));
        quotaBox = new LinearLayout(ctx); quotaBox.setOrientation(VERTICAL); quotaBox.setVisibility(GONE); addView(quotaBox, mlp(MP, WC, 0, t.dp(6), 0, 0));
        actionsRow = new FlowRow(ctx, t.dp(6), t.dp(6)); addView(actionsRow, mlp(MP, WC, 0, t.dp(8), 0, 0));
        flowBox = new LinearLayout(ctx); flowBox.setOrientation(VERTICAL); flowBox.setVisibility(GONE); addView(flowBox, mlp(MP, WC, 0, t.dp(8), 0, 0));
        hintTv = makeTv(ctx, t, 12f, false, t.fgMuted, false, ""); addView(hintTv, mlp(MP, WC, 0, t.dp(8), 0, 0));
        applyTheme(t);
    }

    public void bind(ProviderEntry p, boolean forceRefresh) {
        if (destroyed || p == null) return;
        boolean changed = provider == null || !provider.id().equals(p.id());
        provider = p;
        if (changed) {
            pausePolling();
            loginMethod = "antigravity-enterprise".equals(p.id()) ? "enterprise" : "personal";
            setLastStatus(null); flowVisible = false; flowAuthUrl = "";
        }
        syncHeaderAndHint();
        if (changed || lastStatus == null || forceRefresh) fetchStatus(forceRefresh, false);
        else paintState();
    }
    private void setLastStatus(LoginStatus st) { lastStatus = st; cb.onLoginStatusChanged(st); }
    public void refreshQuota(boolean force) { if (!destroyed && provider != null && !polling) fetchStatus(force, true); }
    /** 离页、切后台、窗口不可见或销毁时立即停止全部 2s 登录轮询与进行中的启动回调。 */
    public void pausePolling() { startSeq++; watchGen++; polling = false; mainHandler.removeCallbacks(pollStep); }
    public void resumePollingIfPending() { if (!destroyed && getVisibility() == VISIBLE && provider != null && !polling && lastStatus != null && lastStatus.pending()) watchLogin(loginMethod); }
    public void setUseProviderBusy(boolean b) { useBusy = b; if (useBtn != null) { useBtn.setEnabled(!b); useBtn.setAlpha(b ? 0.5f : 1f); } }
    public void syncCopy() { if (provider != null) { syncHeaderAndHint(); paintState(); if (flowVisible) paintLoginFlow(flowAuthUrl, loginMethod); } }
    public void destroy() { destroyed = true; pausePolling(); mainHandler.removeCallbacksAndMessages(null); }

    public void applyTheme(NativeTheme t) {
        if (t == null) return;
        theme = t; PageShellKit.applyCardChrome(this, t, cardBg, 12, 12);
        styleTv(titleTv, t, 13f, true, t.fgSub, false);
        styleTv(stateTv, t, 13.5f, false, t.fg, false); stateTv.setLineSpacing(t.dpF(2f), 1f);
        styleTv(staleTv, t, 12f, false, t.fgMuted, false);
        styleTv(hintTv, t, 12f, false, t.fgMuted, false); hintTv.setLineSpacing(t.dpF(2f), 1f);
        verifyBanner.applyTheme(t); actionsRow.setGaps(t.dp(6), t.dp(6));
        if (provider != null) { paintState(); if (flowVisible) paintLoginFlow(flowAuthUrl, loginMethod); }
    }

    private void syncHeaderAndHint() {
        if (provider == null) return;
        boolean en = isEn(); titleTv.setText(provider.localizedLabel(en));
        String h = provider.localizedHint(en); hintTv.setText(h); hintTv.setVisibility(h.isEmpty() ? GONE : VISIBLE);
    }

    private void fetchStatus(boolean refresh, boolean quiet) {
        if (destroyed || provider == null) return;
        final String pid = provider.id(); final int seq = ++statusSeq, visit = cb.currentVisitToken();
        final Context appCtx = getContext().getApplicationContext();
        if (!quiet) {
            stateTv.setVisibility(VISIBLE);
            stateTv.setTextColor(theme.fgSub);
            stateTv.setText(NativeTheme.t("查询登录状态…"));
            staleTv.setVisibility(GONE);
            verifyBanner.setVisibility(GONE);
        }
        cb.execIo(() -> {
            SettingsProviderClient.LoginStatusResult res = SettingsProviderClient.fetchLoginStatus(appCtx, refresh);
            mainHandler.post(() -> {
                if (destroyed || seq != statusSeq || provider == null || !pid.equals(provider.id()) || !cb.isPaneVisible(visit)) return;
                if (!res.ok() || res.status() == null) {
                    if (!quiet) { stateTv.setTextColor(theme.errColor); stateTv.setText(NativeTheme.f("查询失败：{0}", res.error())); }
                    else if (refresh && host != null) host.toast(res.error());
                    return;
                }
                boolean wasIn = lastStatus != null && lastStatus.loggedIn();
                setLastStatus(res.status()); paintState();
                if (lastStatus.pending()) {
                    if (!lastStatus.authUrl().isEmpty()) openedAuthUrl = lastStatus.authUrl();
                    paintLoginFlow(lastStatus.authUrl(), loginMethod); watchLogin(loginMethod);
                } else if (refresh && lastStatus.loggedIn()) {
                    if (host != null) host.onDataMutated("/api/login/status");
                    cb.onLoginChanged(true, !wasIn || refresh);
                }
            });
        });
    }

    private void paintState() {
        if (provider == null) return;
        LoginStatus st = lastStatus;
        useBtn = null; actionsRow.removeAllViews(); quotaBox.removeAllViews(); quotaBox.setVisibility(GONE);
        verifyBanner.setVisibility(GONE); staleTv.setVisibility(GONE);
        if (st == null) { stateTv.setVisibility(VISIBLE); stateTv.setTextColor(theme.fgSub); stateTv.setText(NativeTheme.t("查询登录状态…")); return; }
        if (st.stale() && !st.pending()) { staleTv.setText(NativeTheme.f("（缓存状态，本次刷新失败：{0}）", st.error())); staleTv.setVisibility(VISIBLE); }
        String verifyUrl = (!st.loggedIn() && !st.pending() && st.verificationRequired()) ? st.verifyUrl() : "";
        if (st.loggedIn()) {
            flowVisible = false; flowBox.setVisibility(GONE); flowBox.removeAllViews();
            stateTv.setVisibility(VISIBLE); stateTv.setTextColor(theme.okColor);
            StringBuilder mk = new StringBuilder(st.email().isEmpty() ? NativeTheme.t("✓ 已登录")
                : FormControlsKit.RichInlineText.substituteSafe(NativeTheme.t("✓ 已登录：<b>{0}</b>"), st.email()));
            if (!st.plan().isEmpty()) mk.append(" · ").append(FormControlsKit.RichInlineText.escape(st.plan()));
            if (!st.org().isEmpty()) mk.append("<br>").append(FormControlsKit.RichInlineText.escape(st.org()));
            stateTv.setText(FormControlsKit.RichInlineText.parse(theme, mk.toString()));
            renderQuota(st.limits());
        } else if (st.verificationRequired() && !st.pending()) {
            flowVisible = false; flowBox.setVisibility(GONE); flowBox.removeAllViews(); stateTv.setVisibility(GONE);
            String msg = NativeTheme.t("需要完成 Google 账号额外安全验证（Verification Required），验证完成前无法调用模型") + (st.error().isEmpty() ? "" : ("\n" + st.error()));
            verifyBanner.setBanner("warn", msg);
            verifyBanner.setAction(verifyUrl.isEmpty() ? null : NativeTheme.t("去浏览器完成验证"), verifyUrl.isEmpty() ? null : () -> openExt(verifyUrl));
            verifyBanner.setVisibility(VISIBLE);
        } else {
            stateTv.setVisibility(VISIBLE); stateTv.setTextColor(theme.warnColor);
            stateTv.setText(st.pending() ? NativeTheme.t("等待浏览器里完成授权…") : (st.unknown() ? NativeTheme.f("查询失败：{0}", st.error()) : NativeTheme.t("未登录")));
        }
        Context ctx = getContext();
        if (st.pending()) {
            addActBtn(ctx, NativeTheme.t("取消登录"), "ghost", this::cancelLogin);
        } else if (st.verificationRequired() && !st.loggedIn()) {
            addActBtn(ctx, NativeTheme.t("重新检查登录态"), "primary", () -> fetchStatus(true, false));
            addActBtn(ctx, NativeTheme.t("换个账户登录"), "ghost", () -> startLogin("personal"));
            addActBtn(ctx, NativeTheme.t("Google Cloud / 企业账号"), "ghost", () -> startLogin("enterprise"));
            addActBtn(ctx, NativeTheme.t("退出登录"), "danger", this::confirmLogout);
        } else {
            addActBtn(ctx, NativeTheme.t(st.loggedIn() ? "换个账户登录" : "登录 Google Antigravity 账户"), "primary", () -> startLogin("personal"));
            addActBtn(ctx, NativeTheme.t("Google Cloud / 企业账号"), "ghost", () -> startLogin("enterprise"));
            if (st.loggedIn()) { addActBtn(ctx, UiCopy.refresh(), "ghost", () -> fetchStatus(true, false)); addActBtn(ctx, NativeTheme.t("退出登录"), "danger", this::confirmLogout); }
        }
        if (st.loggedIn()) {
            if (provider.active()) actionsRow.addView(new PageShellKit.StatusPill(ctx, theme, "ok", NativeTheme.t("● 正在使用"), false));
            else {
                useBtn = PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.t("使用这个接口"), "ghost", true, () -> { if (!useBusy) cb.onUseProvider(provider); });
                useBtn.setEnabled(!useBusy); useBtn.setAlpha(useBusy ? 0.5f : 1f); actionsRow.addView(useBtn);
            }
        }
    }

    private void renderQuota(UsageModels.QuotaLimits l) {
        Context ctx = getContext(); quotaBox.setVisibility(VISIBLE);
        if (l == null) { quotaBox.addView(makeTv(ctx, theme, 12f, false, theme.fgMuted, false, NativeTheme.t("按 Google Antigravity 账户订阅档位使用，本机 Token 统计见「用量」页"))); return; }
        float cr = theme.dpF(3f);
        for (UsageModels.LabeledWindow lw : l.windows(System.currentTimeMillis() / 1000L)) {
            UsageModels.QuotaWindow w = lw.window();
            String lbl = (lw.groupPrefix().isEmpty() ? "" : lw.groupPrefix() + " · ")
                + ("5h".equals(lw.windowKind()) ? NativeTheme.t("5 小时") : ("wk-model".equals(lw.windowKind()) ? NativeTheme.f("每周 · {0}", lw.modelSuffix()) : NativeTheme.t("每周")));
            int pct = QuotaMeter.displayPercent(w);
            LinearLayout row = hBox(ctx); TextView lTv = makeTv(ctx, theme, 12f, false, theme.fgSub, false, lbl); lTv.setMinWidth(theme.dp(56));
            row.addView(lTv, mlp(WC, WC, 0, 0, theme.dp(8), 0));
            QuotaMeter bar = new QuotaMeter(ctx, QuotaMeter.WidthMode.MIN_VISIBLE);
            bar.bindQuota(theme, w, cr, QuotaMeter.WidthMode.MIN_VISIBLE);
            row.addView(bar, new LayoutParams(0, theme.dp(6), 1f));
            TextView vTv = makeTv(ctx, theme, 12f, false, QuotaMeter.valueTextColor(theme, pct), true, NativeTheme.f("已用 {0}%", pct)); vTv.setGravity(Gravity.END);
            row.addView(vTv, mlp(WC, WC, theme.dp(8), 0, 0, 0)); quotaBox.addView(row, mlp(MP, WC, 0, theme.dp(3), 0, 0));
            if (w.resetsAtSec() > 0L) quotaBox.addView(makeTv(ctx, theme, 11.5f, false, theme.fgMuted, false, NativeTheme.f("{0} 重置", formatResetTime(w.resetsAtSec()))), mlp(MP, WC, 0, theme.dp(1), 0, theme.dp(2)));
        }
        if (l.credits() >= 0) quotaBox.addView(makeTv(ctx, theme, 12f, false, theme.fgMuted, false, NativeTheme.f("AI Credits 剩余：{0}", l.credits())), mlp(MP, WC, 0, theme.dp(4), 0, 0));
        if (l.stale()) quotaBox.addView(makeTv(ctx, theme, 12f, false, theme.warnColor, false, NativeTheme.t("订阅额度同步失败，当前显示旧缓存（可能受地区或资格限制）")), mlp(MP, WC, 0, theme.dp(4), 0, 0));
        long ago = l.atMs() > 0L ? Math.max(0L, Math.round((System.currentTimeMillis() - l.atMs()) / 60_000.0)) : 0L;
        quotaBox.addView(makeTv(ctx, theme, 11.5f, false, theme.fgMuted, false, ago < 1L ? NativeTheme.t("额度刚刚更新") : NativeTheme.f("额度更新于 {0} 分钟前（每轮对话后刷新）", ago)), mlp(MP, WC, 0, theme.dp(4), 0, 0));
    }

    private void paintLoginFlow(String url, String method) {
        flowVisible = true; flowAuthUrl = url == null ? "" : url; loginMethod = method;
        Context ctx = getContext(); flowBox.removeAllViews(); flowBox.setVisibility(VISIBLE);
        if (!flowAuthUrl.isEmpty()) {
            flowBox.addView(makeTv(ctx, theme, 12f, false, theme.fgMuted, false, NativeTheme.t("请在浏览器完成授权，并将授权码粘贴到下方。")));
            FlowRow urlActs = new FlowRow(ctx, theme.dp(6), theme.dp(6));
            urlActs.addView(PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.t("点这里打开"), "ghost", true, () -> openExt(flowAuthUrl)));
            urlActs.addView(PageShellKit.StyledButton.makeButton(ctx, theme, UiCopy.copy(), "ghost", true, () -> { if (host != null) host.copyText(NativeTheme.t("链接"), flowAuthUrl); }));
            flowBox.addView(urlActs, mlp(MP, WC, 0, theme.dp(6), 0, 0));
            LinearLayout codeRow = hBox(ctx); EditText codeEt = styledInput(ctx, theme, NativeTheme.t("粘贴授权码（或回调页完整网址）"), true, false);
            codeEt.setImeOptions(EditorInfo.IME_ACTION_DONE);
            TextView noteTv = makeTv(ctx, theme, 12f, false, theme.fgMuted, false, "");
            TextView[] submitHolder = new TextView[1];
            Runnable submitFn = () -> submitCode(codeEt, submitHolder[0], noteTv);
            codeEt.setOnEditorActionListener((v, act, ev) -> { if (act == EditorInfo.IME_ACTION_DONE) { submitFn.run(); return true; } return false; });
            codeRow.addView(codeEt, new LayoutParams(0, WC, 1f));
            submitHolder[0] = PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.t("提交授权码"), "primary", true, submitFn);
            codeRow.addView(submitHolder[0], mlp(WC, WC, theme.dp(6), 0, 0, 0));
            flowBox.addView(codeRow, mlp(MP, WC, 0, theme.dp(8), 0, 0)); flowBox.addView(noteTv, mlp(MP, WC, 0, theme.dp(4), 0, 0));
        } else flowBox.addView(makeTv(ctx, theme, 12f, false, theme.fgMuted, false, NativeTheme.t("登录还在进行，拿到授权地址后会自动打开。")));
        View div = new View(ctx); div.setBackgroundColor(theme.divider); flowBox.addView(div, mlp(MP, theme.borderPx(1f), 0, theme.dp(10), 0, theme.dp(8)));
        flowBox.addView(makeTv(ctx, theme, 12f, false, theme.fgMuted, false, NativeTheme.t("也可在内置终端直接运行登录命令：")));
        FlowRow termRow = new FlowRow(ctx, theme.dp(6), theme.dp(6));
        termRow.addView(PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.t("在终端里登录"), "ghost", true, this::openLoginTerminal));
        flowBox.addView(termRow, mlp(MP, WC, 0, theme.dp(6), 0, 0));
    }

    private void startLogin(String method) {
        if (destroyed || provider == null) return;
        final String pid = provider.id(), m = "enterprise".equals(method) ? "enterprise" : "personal";
        final int myStart = ++startSeq, visit = cb.currentVisitToken(); final Context appCtx = getContext().getApplicationContext();
        loginMethod = m; stateTv.setVisibility(VISIBLE); stateTv.setTextColor(theme.fgSub); stateTv.setText(NativeTheme.t("正在启动登录…")); verifyBanner.setVisibility(GONE);
        cb.execIo(() -> {
            SettingsProviderClient.LoginStartResult res = SettingsProviderClient.startLogin(appCtx, m);
            mainHandler.post(() -> {
                if (destroyed || myStart != startSeq || provider == null || !pid.equals(provider.id()) || !cb.isPaneVisible(visit)) return;
                LoginStartInfo info = res.info();
                if (!res.ok() || info == null) {
                    if (info != null && info.verificationRequired()) {
                        if (!info.verifyUrl().isEmpty()) { openedAuthUrl = info.verifyUrl(); openExt(info.verifyUrl()); }
                        setLastStatus(new LoginStatus(false, false, false, m, "", "", "", false, false, false, "", true, info.verifyUrl(), info.message(), false, null));
                        paintState(); return;
                    }
                    String err = !res.error().isEmpty() ? res.error() : NativeTheme.t("启动失败");
                    if (host != null) host.toast(err);
                    stateTv.setTextColor(theme.errColor); stateTv.setText("✗ " + err); paintLoginFlow("", m); return;
                }
                if (host != null) host.onDataMutated("/api/login/start");
                if (info.alreadyLoggedIn()) { fetchStatus(true, false); return; }
                if (!info.authUrl().isEmpty()) { openedAuthUrl = info.authUrl(); openExt(info.authUrl()); }
                setLastStatus(new LoginStatus(false, false, false, m, "", "", "", true, info.waitingCode(), false, info.authUrl(), false, "", "", false, null));
                paintState(); paintLoginFlow(info.authUrl(), m); watchLogin(m);
            });
        });
    }
    private void watchLogin(String method) { pausePolling(); loginMethod = method; watchVisit = cb.currentVisitToken(); polling = true; mainHandler.postDelayed(pollStep, POLL_MS); }
    private void runPollStep() {
        if (!polling || destroyed || getVisibility() != VISIBLE || provider == null || !cb.isPaneVisible(watchVisit)) { pausePolling(); return; }
        final int gen = watchGen, visit = watchVisit; final String pid = provider.id(); final Context appCtx = getContext().getApplicationContext();
        cb.execIo(() -> {
            SettingsProviderClient.LoginStatusResult res = SettingsProviderClient.fetchLoginStatus(appCtx, false);
            mainHandler.post(() -> {
                if (destroyed || !polling || gen != watchGen || getVisibility() != VISIBLE || provider == null || !pid.equals(provider.id()) || !cb.isPaneVisible(visit)) return;
                if (!res.ok() || res.status() == null) { mainHandler.postDelayed(pollStep, POLL_MS); return; }
                LoginStatus st = res.status(); setLastStatus(st);
                if (st.pending()) {
                    if (!st.authUrl().isEmpty() && !st.authUrl().equals(openedAuthUrl)) { openedAuthUrl = st.authUrl(); openExt(st.authUrl()); paintLoginFlow(st.authUrl(), loginMethod); }
                    paintState(); mainHandler.postDelayed(pollStep, POLL_MS); return;
                }
                pausePolling(); paintState();
                if (st.loggedIn()) {
                    String msg = (st.email().isEmpty() ? NativeTheme.t("✓ 已登录") : NativeTheme.f("✓ 已登录：{0}", st.email())) + (provider.active() ? "" : NativeTheme.t("，点「使用这个接口」切过去"));
                    if (host != null) { host.toast(msg); host.onDataMutated("/api/login/status"); }
                    cb.onLoginChanged(true, true);
                } else if (st.verificationRequired()) {
                    if (host != null) host.toast(NativeTheme.t("需要完成 Google 账号额外验证后才能调用模型"));
                    if (!st.verifyUrl().isEmpty() && !st.verifyUrl().equals(openedAuthUrl)) { openedAuthUrl = st.verifyUrl(); openExt(st.verifyUrl()); }
                } else if (st.lastFailed() && host != null) host.toast(NativeTheme.t("登录没有完成"));
            });
        });
    }

    private void submitCode(EditText codeEt, TextView btn, TextView noteTv) {
        String code = codeEt.getText() == null ? "" : codeEt.getText().toString().trim();
        if (code.isEmpty()) { noteTv.setTextColor(theme.errColor); noteTv.setText(NativeTheme.t("先把授权码贴进来。")); return; }
        final int visit = cb.currentVisitToken(); final Context appCtx = getContext().getApplicationContext();
        btn.setEnabled(false); codeEt.setEnabled(false); noteTv.setTextColor(theme.fgMuted); noteTv.setText(NativeTheme.t("已提交，等 agy 完成登录…"));
        cb.execIo(() -> {
            SettingsProviderClient.OpResult res = SettingsProviderClient.submitLoginCode(appCtx, code);
            mainHandler.post(() -> {
                if (destroyed) return;
                if (res.ok()) { if (host != null) host.onDataMutated("/api/login/code"); if (!cb.isPaneVisible(visit)) { btn.setEnabled(true); codeEt.setEnabled(true); } return; }
                btn.setEnabled(true); codeEt.setEnabled(true); noteTv.setTextColor(theme.errColor);
                noteTv.setText(res.error().isEmpty() ? NativeTheme.t("提交失败") : res.error());
            });
        });
    }

    private void cancelLogin() {
        pausePolling(); final int visit = cb.currentVisitToken(); final String pid = provider == null ? "" : provider.id();
        final Context appCtx = getContext().getApplicationContext();
        cb.execIo(() -> {
            SettingsProviderClient.OpResult res = SettingsProviderClient.cancelLogin(appCtx);
            mainHandler.post(() -> {
                if (destroyed || !cb.isPaneVisible(visit) || provider == null || !pid.equals(provider.id())) return;
                if (res.ok()) { if (host != null) host.onDataMutated("/api/login/cancel"); flowVisible = false; flowBox.setVisibility(GONE); fetchStatus(false, false); }
                else if (host != null) host.toast(res.error());
            });
        });
    }
    private void openLoginTerminal() {
        if (destroyed || termOpening) return;
        termOpening = true; pausePolling(); final String m = "enterprise".equals(loginMethod) ? "enterprise" : "personal";
        final int visit = cb.currentVisitToken(); final Context appCtx = getContext().getApplicationContext();
        cb.execIo(() -> {
            SettingsProviderClient.cancelLogin(appCtx);
            mainHandler.post(() -> {
                termOpening = false;
                if (!destroyed && cb.isPaneVisible(visit) && host != null) host.openTerminal("", m);
            });
        });
    }
    private void confirmLogout() {
        if (logoutBusy || destroyed) return;
        FormControlsKit.GoldenDialog dlg = FormControlsKit.GoldenDialog.compact(getContext(), theme, NativeTheme.t("退出登录"), 420);
        TextView msg = makeTv(getContext(), theme, 14f, false, theme.fgSub, false, NativeTheme.t("退出这台设备上的 Google Antigravity 账户登录？"));
        msg.setLineSpacing(theme.dpF(3f), 1f); dlg.body().addView(msg, new LayoutParams(MP, WC));
        dlg.addFooterButton(UiCopy.cancel(), "ghost", dlg::dismiss);
        dlg.addFooterButton(NativeTheme.t("退出登录"), "danger", () -> { dlg.dismiss(); performLogout(); });
        cb.trackDialog(dlg); dlg.show();
    }
    private void performLogout() {
        if (logoutBusy || destroyed) return;
        logoutBusy = true; pausePolling(); final int visit = cb.currentVisitToken(); final Context appCtx = getContext().getApplicationContext();
        cb.execIo(() -> {
            SettingsProviderClient.OpResult res = SettingsProviderClient.logout(appCtx);
            mainHandler.post(() -> {
                logoutBusy = false; if (destroyed) return;
                if (host != null) host.toast(res.ok() ? NativeTheme.t("已退出登录") : NativeTheme.f("退出失败：{0}", res.error()));
                if (res.ok()) { if (host != null) host.onDataMutated("/api/login/logout"); cb.onLoginChanged(false, true); }
                if (cb.isPaneVisible(visit)) fetchStatus(false, false);
            });
        });
    }

    private void addActBtn(Context ctx, String lbl, String var, Runnable fn) { actionsRow.addView(PageShellKit.StyledButton.makeButton(ctx, theme, lbl, var, true, fn)); }
    private void openExt(String url) { if (host != null && url != null && !url.isEmpty()) host.openExternalUrl(url); }

    // ── 包内共用轻量 UI 辅助（供 ProviderKeyCard / ProviderSettingsPane 复用）──

    static boolean isEn() { String l = NativeHostBridge.lang(); return l != null && !l.isEmpty() && !l.startsWith("zh"); }
    static Locale appLocale() { String l = NativeHostBridge.lang(); return (l == null || l.isEmpty()) ? Locale.getDefault() : Locale.forLanguageTag(l); }
    static LinearLayout hBox(Context ctx) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        l.setBaselineAligned(false);
        return l;
    }
    static TextView makeTv(Context ctx, NativeTheme t, float sp, boolean bold, int col, boolean mono, String txt) {
        TextView tv = new TextView(ctx);
        tv.setIncludeFontPadding(false);
        styleTv(tv, t, sp, bold, col, mono);
        tv.setText(txt);
        return tv;
    }
    static void styleTv(TextView tv, NativeTheme t, float sp, boolean bold, int col, boolean mono) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp)); tv.setTypeface(bold ? t.uiBoldTypeface : t.uiTypeface);
        tv.setFontFeatureSettings(mono ? NativeFontLoader.MONO_FONT_FEATURE_SETTINGS : null); tv.setTextColor(col);
    }
    static LayoutParams mlp(int w, int h, int ms, int mt, int me, int mb) {
        LayoutParams lp = new LayoutParams(w, h);
        lp.setMarginStart(ms);
        lp.topMargin = mt;
        lp.setMarginEnd(me);
        lp.bottomMargin = mb;
        return lp;
    }
    static EditText styledInput(Context ctx, NativeTheme t, String hint, boolean mono, boolean multiLine) {
        EditText et = new EditText(ctx); et.setIncludeFontPadding(false); et.setSingleLine(!multiLine);
        if (multiLine) { et.setGravity(Gravity.TOP | Gravity.START); et.setMinLines(3); }
        et.setHint(hint == null ? "" : hint); styleInput(et, t, mono); return et;
    }
    static void styleInput(EditText et, NativeTheme t, boolean mono) {
        GradientDrawable bg = et.getBackground() instanceof GradientDrawable g ? g : new GradientDrawable();
        bg.setColor(SkinPageMetrics.inputBgColor(t.tokens, t.dark)); bg.setCornerRadius(t.dpF(9f));
        bg.setStroke(t.borderPx(1f), t.border); et.setBackground(bg);
        et.setPadding(t.dp(10), t.dp(8), t.dp(10), t.dp(8)); et.setTextColor(t.fg); et.setHintTextColor(t.fgMuted);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(mono ? 13f : 14f)); et.setTypeface(mono ? t.monoTypeface : t.uiTypeface);
        FormControlsKit.applyAccentCursor(et, t);
    }
    private static String formatResetTime(long sec) {
        Date d = new Date(sec * 1000L); Calendar a = Calendar.getInstance(), n = Calendar.getInstance(); a.setTime(d);
        boolean same = a.get(Calendar.YEAR) == n.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == n.get(Calendar.DAY_OF_YEAR);
        return new SimpleDateFormat(same ? "HH:mm" : "M/d HH:mm", appLocale()).format(d);
    }

    /** 紧凑自动折行操作按钮容器（包内共用）。 */
    static final class FlowRow extends ViewGroup {
        private int hGap, vGap;
        FlowRow(Context ctx, int hGap, int vGap) { super(ctx); this.hGap = hGap; this.vGap = vGap; setClipChildren(false); setClipToPadding(false); }
        void setGaps(int h, int v) { hGap = h; vGap = v; requestLayout(); }
        @Override protected void onMeasure(int ws, int hs) {
            int maxW = MeasureSpec.getMode(ws) == MeasureSpec.UNSPECIFIED ? Integer.MAX_VALUE : MeasureSpec.getSize(ws), x = 0, y = 0, rowH = 0, usedW = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View c = getChildAt(i); if (c.getVisibility() == GONE) continue;
                c.measure(MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                int cw = c.getMeasuredWidth(), ch = c.getMeasuredHeight();
                if (x > 0 && x + hGap + cw > maxW) { y += rowH + vGap; x = 0; rowH = 0; }
                x = (x > 0 ? x + hGap : 0) + cw; rowH = Math.max(rowH, ch); usedW = Math.max(usedW, x);
            }
            setMeasuredDimension(resolveSize(usedW, ws), resolveSize(y + rowH, hs));
        }
        @Override protected void onLayout(boolean chg, int l, int t, int r, int b) {
            int maxW = Math.max(0, r - l), x = 0, y = 0, rowH = 0; boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            for (int i = 0; i < getChildCount(); i++) {
                View c = getChildAt(i); if (c.getVisibility() == GONE) continue;
                int cw = c.getMeasuredWidth(), ch = c.getMeasuredHeight();
                if (x > 0 && x + hGap + cw > maxW) { y += rowH + vGap; x = 0; rowH = 0; }
                int cx = x > 0 ? x + hGap : 0, left = rtl ? Math.max(0, maxW - cx - cw) : cx;
                c.layout(left, y, left + cw, y + ch); x = cx + cw; rowH = Math.max(rowH, ch);
            }
        }
    }
}
