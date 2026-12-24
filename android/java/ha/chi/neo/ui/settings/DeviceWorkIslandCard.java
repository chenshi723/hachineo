package ha.chi.neo.ui.settings;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.WorkIslandModels;
import ha.chi.neo.ui.model.WorkIslandModels.GatewayIslandStatus;
import ha.chi.neo.ui.model.WorkIslandModels.HostIslandStatus;
import ha.chi.neo.ui.model.WorkIslandModels.StatusSummary;
import ha.chi.neo.ui.net.SettingsCoreClient;
import ha.chi.neo.ui.net.WorkIslandClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.FlowRow;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** 原生设置「工作岛（实时状态）」卡片：总开关、Android 16+ 原生实况通知 / 灵动岛图标模式、权限引导与试播。 */
final class DeviceWorkIslandCard extends FrameLayout {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final long RETRY_POLL_MS = 2_000L;

    interface Callbacks {
        int activeVisit();
        boolean isVisible(int visit);
        boolean execStatusIo(Runnable task);
        boolean execActionIo(Runnable task);
        void toast(int visit, String msg);
    }

    private final Context appCtx;
    private final Callbacks cb;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final PageShellKit.CardList card;
    private final FormControlsKit.SettingBlock masterBlock;
    private final FormControlsKit.ToggleSwitch masterSw, sysSw, overlaySw;
    private final FormControlsKit.SettingRow sysRow, iconModeRow, overlayRow;
    private final FormControlsKit.SegmentedBar iconModeSeg;
    private final LinearLayout errBox, bodyBox, statusRow;
    private final PageShellKit.BannerView errBanner;
    private final PageShellKit.StatusPill statusPill;
    private final TextView statusTv, retryBtn, previewBtn, promoBtn, overlayBtn, notifBtn;
    private final List<View> dividers = new ArrayList<>();
    private final AtomicInteger loadSeq = new AtomicInteger(0), pollGen = new AtomicInteger(0);

    private NativeTheme theme;
    private GatewayIslandStatus lastGw;
    private HostIslandStatus lastHost;
    private String lastErrMsg = "";
    private boolean hasErr, masterBusy, hostBusy, previewBusy;
    private volatile boolean destroyed;
    private Runnable pendingRetry;

    DeviceWorkIslandCard(Context ctx, NativeTheme theme, Callbacks cb) {
        super(ctx);
        Context app = ctx.getApplicationContext();
        this.appCtx = app != null ? app : ctx;
        this.theme = theme;
        this.cb = cb;

        setClipChildren(false); setClipToPadding(false); setVisibility(GONE);
        card = new PageShellKit.CardList(ctx, theme); card.setContentPaddingDp(14, 2);
        masterBlock = new FormControlsKit.SettingBlock(ctx, theme, "", "");
        masterBlock.headerRow().setClampDescription(true);
        masterSw = new FormControlsKit.ToggleSwitch(ctx, theme); masterSw.setOnCheckedChange(this::onMasterToggle);
        masterBlock.headerRow().setControl(masterSw);

        errBox = DeviceShizukuCard.vBox(ctx); errBox.setVisibility(GONE);
        errBanner = new PageShellKit.BannerView(ctx, theme, "warn", "");
        retryBtn = smBtn(ctx, "ghost", () -> loadStatus(cb.activeVisit()));
        errBox.addView(errBanner, new LinearLayout.LayoutParams(MP, WC));
        errBox.addView(wrapBtnBar(ctx, theme.dp(8), retryBtn));
        masterBlock.addBodyView(errBox);

        bodyBox = DeviceShizukuCard.vBox(ctx); bodyBox.setVisibility(GONE);

        sysSw = new FormControlsKit.ToggleSwitch(ctx, theme); sysSw.setOnCheckedChange(c -> onHostSet(Map.of("systemIsland", c)));
        sysRow = new FormControlsKit.SettingRow(ctx, theme, "", "", sysSw);
        bodyBox.addView(sysRow, new LinearLayout.LayoutParams(MP, WC));

        iconModeSeg = new FormControlsKit.SegmentedBar(ctx, theme);
        iconModeSeg.setOnSelect(k -> onHostSet(Map.of("iconMode", WorkIslandModels.normalizeIconMode(k))));
        iconModeRow = new FormControlsKit.SettingRow(ctx, theme, "", "", iconModeSeg); iconModeRow.setVisibility(GONE);
        bodyBox.addView(iconModeRow, new LinearLayout.LayoutParams(MP, WC));

        overlaySw = new FormControlsKit.ToggleSwitch(ctx, theme);
        overlaySw.setOnCheckedChange(c -> onHostSet(Map.of("overlay", c)));
        overlayRow = new FormControlsKit.SettingRow(ctx, theme, "", "", overlaySw);
        bodyBox.addView(overlayRow, new LinearLayout.LayoutParams(MP, WC));
        addTrackedDivider(ctx, bodyBox);

        statusRow = DeviceShizukuCard.hRow(ctx);
        statusPill = new PageShellKit.StatusPill(ctx, theme, "neutral", NativeTheme.t("已就绪"), true);
        statusTv = DeviceShizukuCard.makeTv(ctx, theme, 12.5f, false, theme.fgMuted);
        LinearLayout.LayoutParams stLp = DeviceShizukuCard.lp(0, WC, theme.dp(8), 0, 0, 0); stLp.weight = 1f;
        statusRow.addView(statusPill, new LinearLayout.LayoutParams(WC, WC)); statusRow.addView(statusTv, stLp);
        bodyBox.addView(statusRow, DeviceShizukuCard.lp(MP, WC, 0, theme.dp(8), 0, 0));

        previewBtn = smBtn(ctx, "ghost", this::onPreviewClick);
        promoBtn = smBtn(ctx, "ghost", () -> openSettings(() -> WorkIslandClient.openPromoSettings(appCtx)));
        overlayBtn = smBtn(ctx, "ghost", () -> openSettings(() -> WorkIslandClient.openOverlaySettings(appCtx)));
        notifBtn = smBtn(ctx, "ghost", () -> openSettings(() -> {
            SettingsCoreClient.OpResult r = SettingsCoreClient.openNotifySettings(appCtx);
            return new WorkIslandClient.OpResult(r.ok(), r.message());
        }));
        promoBtn.setVisibility(GONE);
        overlayBtn.setVisibility(GONE);
        notifBtn.setVisibility(GONE);
        bodyBox.addView(wrapBtnBar(ctx, theme.dp(8), previewBtn, promoBtn, overlayBtn, notifBtn));

        masterBlock.addBodyView(bodyBox); card.addRow(masterBlock);
        addView(card, new LayoutParams(MP, WC)); refreshTexts(); applyTheme(theme);
    }

    void loadStatus(int visit) {
        if (destroyed || !cb.isVisible(visit)) return;
        int mySeq = loadSeq.incrementAndGet();
        cb.execStatusIo(() -> {
            WorkIslandClient.Bundle bundle = WorkIslandClient.fetchBundle(appCtx);
            mainHandler.post(() -> {
                if (destroyed || mySeq != loadSeq.get() || !cb.isVisible(visit)) return;
                WorkIslandClient.GatewayResult gwRes = bundle.gateway();
                WorkIslandClient.HostResult hostRes = bundle.host();
                GatewayIslandStatus gw = gwRes.status();
                HostIslandStatus host = hostRes.status();
                if ((gw != null && !gw.supported()) || (host != null && host.isUnsupported())) {
                    lastGw = gw; lastHost = host; hasErr = false; lastErrMsg = ""; setVisibility(GONE); return;
                }
                if (!gwRes.ok() || gw == null || !hostRes.ok() || host == null) {
                    setVisibility(VISIBLE); hasErr = true;
                    lastErrMsg = !gwRes.ok() ? gwRes.error() : hostRes.error();
                    errBox.setVisibility(VISIBLE);
                    if (lastGw == null || lastHost == null) bodyBox.setVisibility(GONE);
                    else render(lastGw, lastHost, true);
                    refreshErrBanner();
                    if (isTransientErr(lastErrMsg)) scheduleRetry(visit);
                    return;
                }
                pollGen.incrementAndGet(); cancelRetry(); hasErr = false; lastErrMsg = "";
                lastGw = gw; lastHost = host; render(gw, host, false);
            });
        });
    }

    void stopPolling() {
        pollGen.incrementAndGet();
        cancelRetry();
    }

    void destroy() {
        destroyed = true;
        stopPolling();
        mainHandler.removeCallbacksAndMessages(null);
    }

    void onLanguageChanged() {
        refreshTexts();
        if (hasErr) refreshErrBanner();
        if (lastGw != null && lastHost != null) render(lastGw, lastHost, hasErr);
    }

    void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next;
        card.applyTheme(next); masterBlock.applyTheme(next); masterSw.applyTheme(next); errBanner.applyTheme(next);
        sysRow.applyTheme(next); sysSw.applyTheme(next); iconModeRow.applyTheme(next); iconModeSeg.applyTheme(next);
        overlayRow.applyTheme(next); overlaySw.applyTheme(next);
        statusPill.applyTheme(next);
        DeviceShizukuCard.styleTv(statusTv, next, 12.5f, false, next.fgMuted);
        PageShellKit.StyledButton.styleButton(retryBtn, next, "ghost", true);
        PageShellKit.StyledButton.styleButton(previewBtn, next, "ghost", true);
        PageShellKit.StyledButton.styleButton(promoBtn, next, "ghost", true);
        PageShellKit.StyledButton.styleButton(overlayBtn, next, "ghost", true);
        PageShellKit.StyledButton.styleButton(notifBtn, next, "ghost", true);
        for (View d : dividers) { d.setBackgroundColor(next.divider); ViewGroup.LayoutParams p = d.getLayoutParams(); if (p != null) p.height = next.borderPx(1f); }
        if (lastGw != null && lastHost != null) render(lastGw, lastHost, hasErr);
    }

    private void refreshTexts() {
        masterBlock.headerRow().setTitle(NativeTheme.t("工作岛（实时状态）"));
        masterBlock.headerRow().setDescription(
            NativeTheme.t("在系统实时通知 / 灵动岛（Android 16+）或触摸穿透悬浮胶囊上实时展示工作进度与待确认项，任务完成后 8 秒自动收起。"));
        retryBtn.setText(NativeTheme.t("重试"));
        sysRow.setTitle(NativeTheme.t("系统实时通知 / 灵动岛（Android 16+）"));
        iconModeRow.setTitle(NativeTheme.t("灵动岛图标"));
        iconModeSeg.setOptions(
            WorkIslandModels.ICON_MODE_KEYS.toArray(new String[0]),
            new String[] { NativeTheme.t("专属图标"), NativeTheme.t("进度圆环"), NativeTheme.t("经典星标") });
        overlayRow.setTitle(NativeTheme.t("悬浮胶囊兜底（触摸穿透，切后台时显示）"));
        previewBtn.setText(NativeTheme.t("试播 10 秒"));
        promoBtn.setText(NativeTheme.t("去允许实时通知"));
        overlayBtn.setText(NativeTheme.t("去允许悬浮窗"));
        notifBtn.setText(NativeTheme.t("去系统通知设置"));
    }

    private void refreshErrBanner() {
        errBanner.setBanner("warn", NativeTheme.t("读取失败") + (lastErrMsg.isEmpty() ? "" : "：" + lastErrMsg));
    }

    private void syncControlsEnabled() {
        boolean subEnabled = !masterBusy && !hostBusy;
        masterSw.setEnabled(!masterBusy && !hostBusy);
        sysSw.setEnabled(subEnabled);
        overlaySw.setEnabled(subEnabled);
        iconModeSeg.setEnabled(subEnabled);
        previewBtn.setEnabled(!masterBusy && !previewBusy);
    }

    private void render(GatewayIslandStatus gw, HostIslandStatus host, boolean keepErr) {
        if (!gw.supported() || host.isUnsupported()) {
            setVisibility(GONE);
            return;
        }
        setVisibility(VISIBLE);
        if (!keepErr) errBox.setVisibility(GONE);
        masterSw.setChecked(gw.wanted(), false);
        bodyBox.setVisibility(gw.wanted() ? VISIBLE : GONE);
        syncControlsEnabled();
        if (!gw.wanted()) return;

        boolean showIconMode = host.systemSupported() && host.systemIsland();
        sysRow.setVisibility(host.systemSupported() ? VISIBLE : GONE);
        iconModeRow.setVisibility(showIconMode ? VISIBLE : GONE);
        if (showIconMode) iconModeSeg.setSelected(WorkIslandModels.normalizeIconMode(host.iconMode()));
        overlayRow.setVisibility(VISIBLE);
        overlaySw.setChecked(host.overlay(), false);
        if (!dividers.isEmpty()) dividers.get(0).setVisibility(VISIBLE);
        sysSw.setChecked(host.systemIsland(), false);

        StatusSummary sum = WorkIslandModels.classify(host);
        statusPill.setStatus(sum.pillKind(), NativeTheme.t(sum.pillLabelKey()));
        statusTv.setText(NativeTheme.t(sum.detailKey()));
        int tvColor = "ok".equals(sum.pillKind()) ? theme.okColor
            : ("warn".equals(sum.pillKind()) ? theme.warnColor : theme.fgMuted);
        statusTv.setTextColor(tvColor);
        notifBtn.setVisibility(sum.showNotifBtn() ? VISIBLE : GONE);
        promoBtn.setVisibility(sum.showPromoBtn() ? VISIBLE : GONE);
        overlayBtn.setVisibility(sum.showOverlayBtn() ? VISIBLE : GONE);
        syncControlsEnabled();
    }

    private void onMasterToggle(boolean checked) {
        if (masterBusy || hostBusy) {
            if (lastGw != null) masterSw.setChecked(lastGw.wanted(), false);
            return;
        }
        int visit = cb.activeVisit();
        masterBusy = true;
        syncControlsEnabled();
        loadSeq.incrementAndGet();
        if (!cb.execActionIo(() -> {
            WorkIslandClient.OpResult r = WorkIslandClient.setEnabled(appCtx, checked);
            mainHandler.post(() -> {
                if (destroyed) return;
                masterBusy = false;
                if (!r.ok()) {
                    if (lastGw != null) masterSw.setChecked(lastGw.wanted(), false);
                    syncControlsEnabled();
                    cb.toast(visit, NativeTheme.f("保存失败：{0}", r.message().isEmpty() ? NativeTheme.t("保存失败") : r.message()));
                } else {
                    if (lastGw != null) {
                        lastGw = new GatewayIslandStatus(lastGw.supported(), lastGw.builtin(), checked, checked, lastGw.error());
                        if (lastHost != null) render(lastGw, lastHost, hasErr);
                    }
                    syncControlsEnabled();
                }
                if (cb.isVisible(visit)) loadStatus(visit);
            });
        })) {
            masterBusy = false;
            if (lastGw != null) masterSw.setChecked(lastGw.wanted(), false);
            syncControlsEnabled();
        }
    }

    private void onHostSet(Map<String, Object> patch) {
        if (hostBusy || masterBusy) {
            if (lastGw != null && lastHost != null) render(lastGw, lastHost, hasErr);
            return;
        }
        int visit = cb.activeVisit();
        hostBusy = true;
        syncControlsEnabled();
        loadSeq.incrementAndGet();
        if (!cb.execActionIo(() -> {
            WorkIslandClient.HostResult r = WorkIslandClient.setHostOption(appCtx, patch);
            mainHandler.post(() -> {
                if (destroyed) return;
                hostBusy = false;
                if (!r.ok() || r.status() == null) {
                    if (lastGw != null && lastHost != null) render(lastGw, lastHost, hasErr);
                    else syncControlsEnabled();
                    cb.toast(visit, NativeTheme.f("保存失败：{0}", r.error().isEmpty() ? NativeTheme.t("保存失败") : r.error()));
                    if (cb.isVisible(visit)) loadStatus(visit);
                    return;
                }
                lastHost = r.status();
                if (lastGw != null) render(lastGw, lastHost, hasErr);
                else syncControlsEnabled();
            });
        })) {
            hostBusy = false;
            if (lastGw != null && lastHost != null) render(lastGw, lastHost, hasErr);
            else syncControlsEnabled();
        }
    }

    private void onPreviewClick() {
        if (previewBusy || masterBusy) return;
        int visit = cb.activeVisit();
        previewBusy = true;
        syncControlsEnabled();
        if (!cb.execActionIo(() -> {
            WorkIslandClient.HostResult r = WorkIslandClient.preview(appCtx);
            mainHandler.post(() -> {
                if (destroyed) return;
                previewBusy = false;
                syncControlsEnabled();
                if (!r.ok()) {
                    cb.toast(visit, NativeTheme.f("操作失败：{0}", r.error().isEmpty() ? "?" : r.error()));
                    return;
                }
                if (r.status() != null) {
                    lastHost = r.status();
                    if (lastGw != null) render(lastGw, lastHost, hasErr);
                }
                cb.toast(visit, NativeTheme.t("已开始 10 秒试播，可切到桌面查看胶囊效果"));
            });
        })) {
            previewBusy = false;
            syncControlsEnabled();
        }
    }

    private void openSettings(Supplier<WorkIslandClient.OpResult> call) {
        int visit = cb.activeVisit();
        cb.execActionIo(() -> {
            WorkIslandClient.OpResult r = call.get();
            if (!r.ok()) {
                mainHandler.post(() -> cb.toast(visit, NativeTheme.f("操作失败：{0}", r.message().isEmpty() ? "?" : r.message())));
            }
        });
    }

    private void scheduleRetry(int visit) {
        int myGen = pollGen.incrementAndGet();
        cancelRetry();
        pendingRetry = () -> {
            pendingRetry = null;
            if (!destroyed && pollGen.get() == myGen && cb.isVisible(visit)) loadStatus(visit);
        };
        mainHandler.postDelayed(pendingRetry, RETRY_POLL_MS);
    }

    private void cancelRetry() {
        if (pendingRetry != null) {
            mainHandler.removeCallbacks(pendingRetry);
            pendingRetry = null;
        }
    }

    private void addTrackedDivider(Context ctx, ViewGroup parent) {
        View d = DeviceShizukuCard.makeDivider(ctx, theme);
        dividers.add(d);
        parent.addView(d, new LinearLayout.LayoutParams(MP, theme.borderPx(1f)));
    }

    private TextView smBtn(Context ctx, String var, Runnable onClick) {
        return PageShellKit.StyledButton.makeButton(ctx, theme, "", var, true, onClick);
    }

    private View wrapBtnBar(Context ctx, int topPx, View... btns) {
        FlowRow bar = new FlowRow(ctx, theme.dp(8), theme.dp(8));
        bar.setPadding(0, topPx, 0, 0);
        bar.setLayoutParams(new LinearLayout.LayoutParams(MP, WC));
        for (View b : btns) bar.addView(b, new ViewGroup.LayoutParams(WC, WC));
        return bar;
    }

    private static boolean isTransientErr(String msg) {
        if (msg == null || msg.isEmpty()) return false;
        String lo = msg.toLowerCase(Locale.ROOT);
        return lo.contains("http 502") || lo.contains("http 503") || lo.contains("http 504")
            || lo.contains("failed to fetch") || lo.contains("networkerror")
            || lo.contains("load failed") || lo.contains("connection refused") || lo.contains("timed out");
    }
}
