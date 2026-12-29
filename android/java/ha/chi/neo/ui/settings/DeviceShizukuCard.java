package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.SettingsDeviceModels;
import ha.chi.neo.ui.model.SettingsDeviceModels.PrivSetupState;
import ha.chi.neo.ui.model.SettingsDeviceModels.PrivStatus;
import ha.chi.neo.ui.model.SettingsDeviceModels.SplitPairingStatus;
import ha.chi.neo.ui.net.SettingsCoreClient;
import ha.chi.neo.ui.net.SettingsCoreClient.PrivActionResult;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** 设备与权限分类的 Shizuku（调试提权）卡片：状态胶囊、安装/激活/配对/授权轮询、保活与免确认开关、特权审计日志。 */
public final class DeviceShizukuCard extends LinearLayout {
    static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final String SHIZUKU_DOWNLOAD_URL = "https://shizuku.rikka.app/download/";
    private static final int REQ_POLL_MAX = 10;
    private static final long REQ_POLL_MS = 1_500L;

    public interface Callbacks {
        int activeVisit();
        boolean isVisible(int visit);
        boolean execStatusIo(Runnable task);
        boolean execActionIo(Runnable task);
        void showConfirm(String title, String body, String okLabel, Runnable onOk, Runnable onCancel);
        void toast(int visit, String msg);
    }

    private final Context appCtx;
    private final SettingsHost host;
    private final Callbacks cb;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final DeviceShizukuViews v;
    private final AtomicInteger statusSeq = new AtomicInteger(0), statusPollGen = new AtomicInteger(0), reqPollGen = new AtomicInteger(0);
    private NativeTheme theme;
    private PrivStatus status;
    private String stateKind = "", setupKind = "", kaResKind = "", naResKind = "";
    private int noaskHours = 24, leaveGen;
    private boolean descExpanded, pairManualOpen, pairSubmitting, splitBusy, privOpBusy;
    private boolean autoBusy, adbKaBusy, kaBusy, naBusy, naShowingUntil;
    private volatile boolean destroyed;
    private Runnable pendingStatusPoll, pendingReqPoll;

    public DeviceShizukuCard(Context ctx, NativeTheme theme, SettingsHost host, Callbacks cb) {
        super(ctx);
        Context app = ctx.getApplicationContext();
        this.appCtx = app != null ? app : ctx;
        this.theme = theme;
        this.host = host;
        this.cb = cb;
        setOrientation(VERTICAL);
        setClipChildren(false);
        setClipToPadding(false);

        v = new DeviceShizukuViews(this, ctx, theme, cb, new DeviceShizukuViews.EventCallbacks() {
            @Override public void onDescClick() { descExpanded = !descExpanded; v.syncDescClamp(descExpanded); }
            @Override public void onSplitSettingsClick() { DeviceShizukuCard.this.onSplitSettingsClick(); }
            @Override public void onPairSubmit() { DeviceShizukuCard.this.onPairSubmit(); }
            @Override public void onAutoToggle(boolean c) { DeviceShizukuCard.this.onAutoToggle(c); }
            @Override public void onAdbKeepaliveToggle(boolean c) { DeviceShizukuCard.this.onAdbKeepaliveToggle(c); }
            @Override public void onKeepaliveToggle(boolean on) { DeviceShizukuCard.this.onKeepaliveToggle(on); }
            @Override public void onNoaskHoursSelected(String id) { DeviceShizukuCard.this.onNoaskHoursSelected(id); }
            @Override public void onNoaskToggle(boolean on) { DeviceShizukuCard.this.onNoaskToggle(on); }
        });
        v.refreshTexts(false, noaskHours, descExpanded);
        applyTheme(theme);
    }

    public void loadStatus(int visit) { loadStatus(visit, null); }

    public void loadStatus(int visit, Runnable afterApply) {
        if (destroyed) return;
        int mySeq = statusSeq.incrementAndGet();
        boolean submitted = cb.execStatusIo(() -> {
            SettingsCoreClient.PrivStatusResult res = SettingsCoreClient.fetchPrivStatus(appCtx);
            mainHandler.post(() -> {
                if (destroyed || mySeq != statusSeq.get() || !cb.isVisible(visit)) return;
                if (!res.ok() || res.status() == null) {
                    if (status != null && !status.isUnsupported()) {
                        if (afterApply != null) afterApply.run();
                        scheduleStatusPoll(2_000L, visit);
                        return;
                    }
                    applyStatus(DeviceShizukuCardHelper.unreachableStatus(res.error()), visit);
                    if (afterApply != null) afterApply.run();
                    return;
                }
                applyStatus(res.status(), visit);
                if (afterApply != null) afterApply.run();
            });
        });
        if (!submitted && afterApply != null) afterApply.run();
    }

    public void onLeave() { leaveGen++; stopPolling(); }

    public void stopPolling() {
        statusPollGen.incrementAndGet();
        reqPollGen.incrementAndGet();
        if (pendingStatusPoll != null) { mainHandler.removeCallbacks(pendingStatusPoll); pendingStatusPoll = null; }
        if (pendingReqPoll != null) { mainHandler.removeCallbacks(pendingReqPoll); pendingReqPoll = null; }
    }

    public void destroy() { destroyed = true; leaveGen++; stopPolling(); v.auditPanel.destroy(); mainHandler.removeCallbacksAndMessages(null); }
    @Override protected void onWindowVisibilityChanged(int visibility) { super.onWindowVisibilityChanged(visibility); if (visibility != VISIBLE) stopPolling(); }
    @Override protected void onDetachedFromWindow() { stopPolling(); super.onDetachedFromWindow(); }

    public void onLanguageChanged() {
        v.refreshTexts(status != null, noaskHours, descExpanded);
        if (status != null) renderStatus(status, cb.activeVisit());
        v.auditPanel.refreshTexts();
    }

    public void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next;
        v.applyTheme(this, next, stateKind, setupKind, kaResKind, naResKind, descExpanded);
        if (status != null) renderActions(status);
    }

    private void applyStatus(PrivStatus st, int visit) {
        status = st;
        if (st.isOk()) {
            if (st.paired()) pairManualOpen = false;
            reqPollGen.incrementAndGet();
            if (pendingReqPoll != null) { mainHandler.removeCallbacks(pendingReqPoll); pendingReqPoll = null; }
        }
        renderStatus(st, visit);
        statusPollGen.incrementAndGet();
        if (pendingStatusPoll != null) { mainHandler.removeCallbacks(pendingStatusPoll); pendingStatusPoll = null; }
        if (!st.isUnsupported() && (st.isSetupBusy() || st.adbKeepalive() || "unreachable".equals(st.state()))) {
            long ms = st.isSetupBusy() ? 1_500L : ("unreachable".equals(st.state()) ? 2_000L : 5_000L);
            scheduleStatusPoll(ms, visit);
        }
    }

    private void renderStatus(PrivStatus st, int visit) {
        v.statusPill.setStatus(DeviceShizukuCardHelper.pillKind(st), DeviceShizukuCardHelper.pillLabel(st));
        DeviceShizukuCardHelper.TextWithKind stInfo = DeviceShizukuCardHelper.resolveStateText(st);
        stateKind = stInfo.kind();
        v.stateTv.setText(stInfo.text());
        v.stateTv.setTextColor(DeviceShizukuCardHelper.colorForKind(theme, stateKind, theme.fgSub));

        DeviceShizukuCardHelper.TextWithKind suInfo = DeviceShizukuCardHelper.resolveSetupText(st, isBootAcked(st.bootAtMin()));
        setupKind = suInfo.kind();
        v.setupTv.setText(suInfo.text());
        v.setupTv.setTextColor(DeviceShizukuCardHelper.colorForKind(theme, setupKind, theme.warnColor));
        v.setupTv.setVisibility(suInfo.text().isEmpty() ? GONE : VISIBLE);

        PrivSetupState su = st.setup();
        v.pairBox.setVisibility(!st.isUnsupported() && !st.dev() && ("pairing".equals(su.phase()) || pairManualOpen) ? VISIBLE : GONE);
        v.pairSubmitBtn.setEnabled(!pairSubmitting);
        SplitPairingStatus sp = st.splitPairing();
        boolean showSplit = sp.canSplit() && "pairing".equals(su.phase());
        v.splitBox.setVisibility(showSplit ? VISIBLE : GONE);
        if (showSplit) {
            v.splitBtn.setEnabled(!splitBusy && !"opening".equals(sp.phase()));
            v.splitStateTv.setText(!sp.message().isEmpty() ? sp.message() : NativeTheme.t("通知栏不便输入时，可先分屏并排打开系统设置，再点开配对码弹窗。"));
        }
        renderActions(st);
        boolean supported = !st.isUnsupported() && !st.dev();
        v.togglesBox.setVisibility(supported ? VISIBLE : GONE);
        if (supported) renderToggles(st);
        if (visit > 0 && st.isUnsupported()) v.auditPanel.hide();
    }

    private void renderToggles(PrivStatus st) {
        v.renderToggles(st, autoBusy, adbKaBusy, kaBusy, naBusy);
        syncNoaskHoursEnabled();
        if (st.noask() && st.noaskUntilMs() > 0L) {
            setResTv(v.naResultTv, "warn", DeviceShizukuCardHelper.formatNoaskUntil(st.noaskUntilMs()), false);
            naShowingUntil = true;
        } else if (naShowingUntil) {
            setResTv(v.naResultTv, "", "", false);
            naShowingUntil = false;
        }
    }

    private void renderActions(PrivStatus st) {
        v.actionsBar.removeAllViews();
        DeviceShizukuCardHelper.renderActions(st, new DeviceShizukuCardHelper.ActionHost() {
            @Override public TextView addActBtn(String lbl, String var, boolean en, Runnable fn) { return DeviceShizukuCard.this.addActBtn(lbl, var, en, fn); }
            @Override public void runPrivOp(String ep, Map<String, Object> body, long pollMs) { DeviceShizukuCard.this.runPrivOp(ep, body, pollMs); }
            @Override public void openDownloadUrl() { if (host != null) host.openExternalUrl(SHIZUKU_DOWNLOAD_URL); }
            @Override public void onRequestPermission() { DeviceShizukuCard.this.onRequestPermission(); }
            @Override public void openAppSettings() { DeviceShizukuCard.this.openAppSettings(); }
            @Override public void ackBootMissed(long bootAtMin, TextView ackBtn) { DeviceShizukuCard.this.ackBootMissed(bootAtMin, ackBtn); }
            @Override public boolean isPairBoxVisible() { return v.pairBox.getVisibility() == VISIBLE; }
            @Override public void togglePairManual(PrivStatus cur) {
                pairManualOpen = !pairManualOpen;
                v.pairBox.setVisibility(("pairing".equals(cur.setup().phase()) || pairManualOpen) ? VISIBLE : GONE);
                renderActions(cur);
            }
            @Override public void refreshStatus() { loadStatus(cb.activeVisit()); }
            @Override public void toggleAuditPanel() { v.auditPanel.toggle(); }
            @Override public boolean isBootAcked(long bootAtMin) { return DeviceShizukuCard.this.isBootAcked(bootAtMin); }
        });
    }

    private void ackBootMissed(long bootAtMin, TextView ack) {
        UiPrefsStore.putString(appCtx, "cc.bootAck", String.valueOf(bootAtMin));
        setupKind = "";
        v.setupTv.setText(NativeTheme.t("好的，下次开机后再检查。"));
        v.setupTv.setTextColor(theme.fgMuted);
        v.setupTv.setVisibility(VISIBLE);
        ack.setEnabled(false); ack.setAlpha(0.45f);
    }

    private TextView addActBtn(String label, String variant, boolean enabled, Runnable onClick) {
        TextView b = PageShellKit.StyledButton.makeButton(getContext(), theme, label, variant, true, onClick);
        b.setEnabled(enabled); b.setAlpha(enabled ? 1f : 0.45f);
        v.actionsBar.addView(b, new ViewGroup.LayoutParams(WC, WC));
        return b;
    }

    private boolean postPriv(String ep, Map<String, Object> body, Consumer<PrivActionResult> onDone) {
        return cb.execActionIo(() -> {
            PrivActionResult r = SettingsCoreClient.privAction(appCtx, ep, body);
            mainHandler.post(() -> { if (!destroyed) onDone.accept(r); });
        });
    }

    private void runPrivOp(String ep, Map<String, Object> body, long pollMs) {
        if (privOpBusy) return;
        int lGen = leaveGen; privOpBusy = true;
        boolean ok = postPriv(ep, body, r -> {
            privOpBusy = false;
            if (lGen != leaveGen) return;
            int vis = cb.activeVisit();
            if (!r.ok()) cb.toast(vis, UiCopy.opFailed(r.message().isEmpty() ? "?" : r.message()));
            if (pollMs > 0L) scheduleStatusPoll(pollMs, vis); else loadStatus(vis);
        });
        if (!ok) privOpBusy = false;
    }

    private void openAppSettings() {
        int visit = cb.activeVisit();
        cb.execActionIo(() -> {
            SettingsCoreClient.OpResult r = SettingsCoreClient.openAppSettings(appCtx);
            if (!r.ok()) mainHandler.post(() -> cb.toast(visit, UiCopy.opFailed(r.message().isEmpty() ? "?" : r.message())));
        });
    }

    private void onRequestPermission() {
        int visit = cb.activeVisit(), myGen = reqPollGen.incrementAndGet();
        if (pendingReqPoll != null) { mainHandler.removeCallbacks(pendingReqPoll); pendingReqPoll = null; }
        postPriv("/api/priv/request", Map.of(), r -> {
            if (reqPollGen.get() == myGen && cb.isVisible(visit)) {
                cb.toast(visit, r.message().isEmpty() ? NativeTheme.t("已请求") : r.message());
                scheduleReqPollStep(myGen, visit, 0);
            }
        });
    }

    private void scheduleReqPollStep(int myGen, int visit, int attempt) {
        if (destroyed || attempt >= REQ_POLL_MAX || reqPollGen.get() != myGen || !cb.isVisible(visit)) return;
        pendingReqPoll = () -> {
            pendingReqPoll = null;
            if (destroyed || reqPollGen.get() != myGen || !cb.isVisible(visit)) return;
            int mySeq = statusSeq.incrementAndGet();
            cb.execStatusIo(() -> {
                SettingsCoreClient.PrivStatusResult res = SettingsCoreClient.fetchPrivStatus(appCtx);
                mainHandler.post(() -> {
                    if (destroyed || reqPollGen.get() != myGen || !cb.isVisible(visit)) return;
                    if (res.ok() && res.status() != null) {
                        if (mySeq == statusSeq.get()) applyStatus(res.status(), visit);
                        if (res.status().isOk()) return;
                    }
                    scheduleReqPollStep(myGen, visit, attempt + 1);
                });
            });
        };
        mainHandler.postDelayed(pendingReqPoll, REQ_POLL_MS);
    }

    private void scheduleStatusPoll(long delayMs, int visit) {
        if (destroyed || !cb.isVisible(visit)) return;
        int myGen = statusPollGen.incrementAndGet();
        if (pendingStatusPoll != null) mainHandler.removeCallbacks(pendingStatusPoll);
        pendingStatusPoll = () -> {
            pendingStatusPoll = null;
            if (!destroyed && statusPollGen.get() == myGen && cb.isVisible(visit)) loadStatus(visit);
        };
        mainHandler.postDelayed(pendingStatusPoll, delayMs);
    }

    private void onPairSubmit() {
        if (pairSubmitting) return;
        int visit = cb.activeVisit();
        String code = DeviceShizukuCardHelper.digitsOnly(v.pairCodeEdit.getText());
        String port = DeviceShizukuCardHelper.digitsOnly(v.pairPortEdit.getText());
        if (code.length() != 6) { cb.toast(visit, NativeTheme.t("配对码是 6 位数字")); return; }
        if (port.length() < 4) { cb.toast(visit, NativeTheme.t("把配对框里的端口也填上（冒号后面那串数字）")); return; }
        pairSubmitting = true; v.pairSubmitBtn.setEnabled(false);
        v.pairCodeEdit.setText(""); v.pairCodeEdit.clearFocus(); v.pairPortEdit.clearFocus();
        boolean ok = postPriv("/api/app/shz_pair", Map.of("code", code + " " + port), r -> {
            pairSubmitting = false; v.pairSubmitBtn.setEnabled(true);
            if (!r.ok()) cb.toast(visit, r.message().isEmpty() ? UiCopy.failed() : r.message());
            scheduleStatusPoll(500L, visit);
        });
        if (!ok) { pairSubmitting = false; v.pairSubmitBtn.setEnabled(true); }
    }

    private void onSplitSettingsClick() {
        if (splitBusy) return;
        int lGen = leaveGen; splitBusy = true; v.splitBtn.setEnabled(false);
        v.splitStateTv.setText(NativeTheme.t("正在分屏打开设置…"));
        boolean ok = postPriv("/api/app/shz_split_settings", Map.of(), r -> {
            splitBusy = false;
            if (lGen != leaveGen) return;
            if (!r.message().isEmpty()) v.splitStateTv.setText(r.message());
            int vis = cb.activeVisit();
            if (cb.isVisible(vis)) loadStatus(vis);
        });
        if (!ok) { splitBusy = false; v.splitBtn.setEnabled(true); }
    }

    private void onAutoToggle(boolean checked) {
        if (autoBusy) return;
        int lGen = leaveGen; autoBusy = true; v.autoSwitch.setEnabled(false);
        Map<String, Object> body = checked ? DeviceShizukuAux.withPageTicket(getContext(), Map.of("enable", true), "shz_autostart", "1") : Map.of("enable", false);
        boolean ok = postPriv("/api/app/shz_autostart", body, r -> {
            autoBusy = false; v.autoSwitch.setEnabled(true);
            if (lGen != leaveGen) return;
            int vis = cb.activeVisit();
            if (!r.ok()) { v.autoSwitch.setChecked(!checked, false); if (!r.message().isEmpty()) cb.toast(vis, r.message()); }
            scheduleStatusPoll(300L, vis);
        });
        if (!ok) { autoBusy = false; v.autoSwitch.setEnabled(true); }
    }

    private void onAdbKeepaliveToggle(boolean checked) {
        if (adbKaBusy) return;
        int lGen = leaveGen; adbKaBusy = true; v.adbKaSwitch.setEnabled(false);
        Map<String, Object> body = checked ? DeviceShizukuAux.withPageTicket(getContext(), Map.of("enable", true), "shz_adb_keepalive", "1") : Map.of("enable", false);
        boolean ok = postPriv("/api/app/shz_adb_keepalive", body, r -> {
            adbKaBusy = false;
            if (lGen != leaveGen) return;
            int vis = cb.activeVisit();
            if (!r.ok()) { v.adbKaSwitch.setChecked(!checked, false); if (!r.message().isEmpty()) cb.toast(vis, r.message()); }
            if (cb.isVisible(vis)) loadStatus(vis);
        });
        if (!ok) { adbKaBusy = false; v.adbKaSwitch.setEnabled(true); }
    }

    private void onKeepaliveToggle(boolean on) {
        if (kaBusy) return;
        if (on) {
            v.kaSwitch.setChecked(false, false);
            cb.showConfirm(
                NativeTheme.t("后台保活增强"), DeviceShizukuCardHelper.keepaliveConfirmBody(), UiCopy.confirm(),
                () -> { v.kaSwitch.setChecked(true, false); runKeepalive(true); },
                () -> v.kaSwitch.setChecked(false, false)
            );
            return;
        }
        runKeepalive(false);
    }

    private void runKeepalive(boolean on) {
        int lGen = leaveGen; kaBusy = true; v.kaSwitch.setEnabled(false);
        setResTv(v.kaResultTv, "", NativeTheme.t(on ? "正在应用…" : "正在恢复…"), true);
        Map<String, Object> body = on ? DeviceShizukuAux.withPageTicket(getContext(), Map.of("enable", true), "keepalive", "1") : Map.of("enable", false);
        boolean ok = postPriv("/api/priv/keepalive", body, r -> {
            kaBusy = false;
            if (lGen != leaveGen) return;
            setResTv(v.kaResultTv, r.ok() ? "ok" : "err", DeviceShizukuCardHelper.keepaliveResultMessage(on, r), true);
            v.kaSwitch.setEnabled(status != null && status.isOk());
            if (on && !r.ok()) v.kaSwitch.setChecked(false, false);
            Runnable after = (!on && !r.ok()) ? () -> { if (lGen == leaveGen) v.kaSwitch.setChecked(true, false); } : null;
            int vis = cb.activeVisit();
            if (cb.isVisible(vis)) loadStatus(vis, after); else if (after != null) after.run();
        });
        if (!ok) { kaBusy = false; v.kaSwitch.setEnabled(status != null && status.isOk()); if (on) v.kaSwitch.setChecked(false, false); }
    }

    private void onNoaskHoursSelected(String id) {
        if (status == null || !status.isOk() || status.noask() || naBusy) { v.naHoursSeg.setSelected(String.valueOf(noaskHours)); return; }
        try { noaskHours = SettingsDeviceModels.normalizeNoaskHours(Integer.parseInt(id)); }
        catch (NumberFormatException ignored) { /* 忽略非数字时长选项 */ }
    }

    private void onNoaskToggle(boolean on) {
        if (naBusy) return;
        int lGen = leaveGen, hours = SettingsDeviceModels.normalizeNoaskHours(noaskHours), minutes = hours * 60;
        naBusy = true; v.naSwitch.setEnabled(false); syncNoaskHoursEnabled();
        setResTv(v.naResultTv, "", NativeTheme.t(on ? "请在弹出的说明里确认…" : "正在关闭…"), false);
        Map<String, Object> base = new LinkedHashMap<>();
        base.put("enable", on); base.put("hours", hours); base.put("minutes", minutes);
        Map<String, Object> body = on ? DeviceShizukuAux.withPageTicket(getContext(), base, "noask", String.valueOf(minutes)) : base;
        boolean ok = postPriv("/api/priv/noask", body, r -> {
            naBusy = false; naShowingUntil = false;
            if (lGen != leaveGen) return;
            setResTv(v.naResultTv, r.ok() ? (on ? "warn" : "ok") : "err", DeviceShizukuCardHelper.noaskResultMessage(on, r), false);
            v.naSwitch.setEnabled(status != null && status.isOk()); syncNoaskHoursEnabled();
            if (!r.ok()) v.naSwitch.setChecked(!on, false);
            int vis = cb.activeVisit();
            if (cb.isVisible(vis)) loadStatus(vis);
        });
        if (!ok) { naBusy = false; v.naSwitch.setEnabled(status != null && status.isOk()); syncNoaskHoursEnabled(); }
    }

    private void syncNoaskHoursEnabled() { v.naHoursSeg.setEnabled(status != null && status.isOk() && !status.noask() && !naBusy); }
    private boolean isBootAcked(long bootAt) { return DeviceShizukuCardHelper.isBootAcked(appCtx, bootAt); }

    private void setResTv(TextView tv, String kind, String text, boolean isKa) {
        if (isKa) kaResKind = kind; else naResKind = kind;
        tv.setText(text == null ? "" : text);
        tv.setVisibility(text == null || text.isEmpty() ? GONE : VISIBLE);
        tv.setTextColor(DeviceShizukuCardHelper.colorForKind(theme, kind, theme.fgMuted));
    }

    static void styleSubBox(GradientDrawable gd, NativeTheme t) { DeviceShizukuViews.styleSubBox(gd, t); }
    static EditText makeNumInput(Context ctx, int maxLen, GradientDrawable bg, Consumer<Boolean> onFocus, Runnable onDone) { return DeviceShizukuViews.makeNumInput(ctx, maxLen, bg, onFocus, onDone); }
    static void styleInputBg(NativeTheme t, GradientDrawable bg, boolean focused) { DeviceShizukuViews.styleInputBg(t, bg, focused); }
    static void styleEditText(EditText et, NativeTheme t, GradientDrawable bg, boolean focused) { DeviceShizukuViews.styleEditText(et, t, bg, focused); }
    static Locale appLocale() { return DeviceShizukuViews.appLocale(); }
    static View makeDivider(Context ctx, NativeTheme t) { return DeviceShizukuViews.makeDivider(ctx, t); }
    static LinearLayout vBox(Context ctx) { return DeviceShizukuViews.vBox(ctx); }
    static LinearLayout hRow(Context ctx) { return DeviceShizukuViews.hRow(ctx); }
    static TextView makeTv(Context ctx, NativeTheme t, float sp, boolean bold, int col) { return DeviceShizukuViews.makeTv(ctx, t, sp, bold, col); }
    static void styleTv(TextView tv, NativeTheme t, float sp, boolean bold, int col) { DeviceShizukuViews.styleTv(tv, t, sp, bold, col); }
    static LayoutParams lp(int w, int h, int ms, int mt, int me, int mb) { return DeviceShizukuViews.lp(w, h, ms, mt, me, mb); }
}
