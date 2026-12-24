package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.SettingsOpsModels;
import ha.chi.neo.ui.net.SettingsOpsClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** 「排障」分类页的修复账本、运行状态（8 行 KV）与 cli doctor 区块。 */
final class TroubleStatusHelper {
    private static final int MP = TroubleSettingsHelper.MP;
    private static final int WC = TroubleSettingsHelper.WC;
    private static final int B_STAT = TroubleSettingsHelper.B_STAT;
    private static final int B_DOC = TroubleSettingsHelper.B_DOC;

    private final TroubleSettingsHelper.SectionHost secHost;
    private final Consumer<Boolean> onAppModeObserved;
    private final PageShellKit.CardList ledgerCard, statusCard;
    private final FormControlsKit.SettingBlock ledgerBlock, statusBlock;
    private final TextView ledgerToggleBtn, statusRefreshBtn, doctorBtn, doctorToggleBtn, doctorCopyBtn;
    private final TextView statusErrTv, doctorOutTv;
    private final LinearLayout ledgerListBox, statusKvBox, doctorPanel;
    private final TroubleBackupCard.MaxHeightScrollView ledgerScrollWrap, doctorScrollWrap;
    private final GradientDrawable statusKvBg = new GradientDrawable(), doctorBg = new GradientDrawable();
    private final AtomicInteger statusSeq = new AtomicInteger(0), ledgerSeq = new AtomicInteger(0);
    private NativeTheme theme;
    private SettingsOpsModels.RuntimeStatusBox runtimeStatus;
    private List<SettingsOpsModels.LedgerEntry> ledgerItems = List.of();
    private String ledgerErr = "", statusErr = "", doctorOutput = "";
    private boolean ledgerSupported = true, ledgerLoaded, ledgerExpanded, doctorVisible, doctorExpanded = true;

    TroubleStatusHelper(
            Context ctx, NativeTheme theme, TroubleSettingsHelper.SectionHost secHost, Consumer<Boolean> onAppModeObserved) {
        this.theme = theme;
        this.secHost = secHost;
        this.onAppModeObserved = onAppModeObserved;

        ledgerCard = TroubleSettingsHelper.makeCard(ctx, theme);
        ledgerBlock = TroubleSettingsHelper.makeBlock(ctx, theme, false);
        ledgerToggleBtn = TroubleSettingsHelper.makeBtn(ctx, theme, "", "ghost", true, this::onToggleLedger);
        ledgerBlock.headerRow().setControl(ledgerToggleBtn);
        ledgerBlock.headerRow().setCompactControl(true);
        ledgerScrollWrap = new TroubleBackupCard.MaxHeightScrollView(ctx, theme.dp(300));
        ledgerScrollWrap.setVisibility(View.GONE);
        ledgerListBox = TroubleSettingsHelper.vBox(ctx);
        ledgerScrollWrap.addView(ledgerListBox, new ViewGroup.LayoutParams(MP, WC));
        TroubleSettingsHelper.addBody(theme, ledgerBlock, ledgerScrollWrap, MP, 6, 0);

        statusCard = TroubleSettingsHelper.makeCard(ctx, theme);
        statusBlock = TroubleSettingsHelper.makeBlock(ctx, theme, false);
        statusRefreshBtn = TroubleSettingsHelper.makeBtn(
            ctx, theme, "", "ghost", true, () -> loadRuntimeStatus(secHost.activeVisit(), true));
        doctorBtn = TroubleSettingsHelper.makeBtn(ctx, theme, "", "ghost", true, this::onRunCliDoctor);
        statusBlock.addBodyView(TroubleSettingsHelper.btnBar(ctx, theme.dp(2), theme.dp(8), statusRefreshBtn, doctorBtn));
        statusErrTv = TroubleSettingsHelper.makeHiddenTv(ctx, theme, 12.5f, false, theme.fgMuted);
        TroubleSettingsHelper.addBody(theme, statusBlock, statusErrTv, MP, 8, 0);
        statusKvBox = TroubleSettingsHelper.vBox(ctx);
        statusKvBox.setBackground(statusKvBg);
        TroubleSettingsHelper.addBody(theme, statusBlock, statusKvBox, MP, 8, 0);

        doctorPanel = TroubleSettingsHelper.vBox(ctx);
        doctorPanel.setBackground(doctorBg);
        doctorPanel.setVisibility(View.GONE);
        doctorToggleBtn = TroubleSettingsHelper.makeBtn(ctx, theme, "", "subtle", true, () -> {
            doctorExpanded = !doctorExpanded;
            renderDoctorPanel();
        });
        doctorCopyBtn = TroubleSettingsHelper.makeBtn(ctx, theme, "", "subtle", true, () -> {
            if (!secHost.isBusy(B_DOC) && !doctorOutput.isEmpty()) {
                secHost.settingsHost().copyText(NativeTheme.t("跑一次 doctor"), doctorOutput);
            }
        });
        doctorPanel.addView(TroubleSettingsHelper.btnBar(ctx, 0, theme.dp(8), doctorToggleBtn, doctorCopyBtn));
        doctorScrollWrap = new TroubleBackupCard.MaxHeightScrollView(ctx, theme.dp(260));
        doctorOutTv = TroubleSettingsHelper.makeTv(ctx, theme, 11.5f, false, theme.fgSub);
        doctorOutTv.setTypeface(theme.monoTypeface);
        doctorOutTv.setLineSpacing(theme.dpF(2f), 1f);
        doctorScrollWrap.addView(doctorOutTv, new ViewGroup.LayoutParams(MP, WC));
        doctorPanel.addView(doctorScrollWrap, TroubleSettingsHelper.lp(MP, WC, 0, theme.dp(8), 0, 0));
        TroubleSettingsHelper.addBody(theme, statusBlock, doctorPanel, MP, 10, 0);
    }

    void mountInto(LinearLayout root) {
        TroubleSettingsHelper.mountCard(theme, root, ledgerCard, ledgerBlock, 12);
        TroubleSettingsHelper.mountCard(theme, root, statusCard, statusBlock, 0);
    }

    boolean isLedgerExpanded() { return ledgerExpanded; }

    void applyTheme(NativeTheme next) {
        theme = next;
        ledgerCard.applyTheme(next);
        statusCard.applyTheme(next);
        ledgerBlock.applyTheme(next);
        statusBlock.applyTheme(next);
        TroubleSettingsHelper.styleBtns(next, "ghost", ledgerToggleBtn, statusRefreshBtn, doctorBtn);
        TroubleSettingsHelper.styleBtns(next, "subtle", doctorToggleBtn, doctorCopyBtn);
        TroubleSettingsHelper.styleCodeBox(statusKvBox, statusKvBg, next, false);
        TroubleSettingsHelper.styleCodeBox(doctorPanel, doctorBg, next, true);
        TroubleSettingsHelper.styleTv(doctorOutTv, next, 11.5f, false, next.fgSub);
        doctorOutTv.setTypeface(next.monoTypeface);
        ledgerScrollWrap.setMaxHeightPx(next.dp(300));
        doctorScrollWrap.setMaxHeightPx(next.dp(260));
    }

    void refreshTexts() {
        TroubleSettingsHelper.setCopy(ledgerBlock.headerRow(), "修复账本", "安装、校验、修复做过什么");
        ledgerToggleBtn.setText(NativeTheme.t(ledgerExpanded ? "收起" : "展开"));
        statusBlock.headerRow().setTitle(NativeTheme.t("运行状态"));
        statusRefreshBtn.setText(NativeTheme.t("刷新"));
        doctorBtn.setText(NativeTheme.t("跑一次 doctor"));
        doctorCopyBtn.setText(NativeTheme.t("复制"));
    }

    void renderAll() {
        renderLedger();
        renderRuntimeStatus();
        renderDoctorPanel();
    }

    private void onToggleLedger() {
        ledgerExpanded = !ledgerExpanded;
        renderLedger();
        if (ledgerExpanded) loadLedger(secHost.activeVisit());
    }

    void loadLedger(int visit) {
        int mySeq = ledgerSeq.incrementAndGet();
        secHost.submit(secHost.io(), () -> {
            SettingsOpsClient.LedgerResult res = SettingsOpsClient.fetchLedger(secHost.appCtx(), 60);
            if (secHost.isDestroyed()) return;
            secHost.mainHandler().post(() -> {
                if (secHost.isDestroyed() || mySeq != ledgerSeq.get() || !secHost.isCatVisible(visit)) return;
                ledgerLoaded = true;
                if (!res.ok()) {
                    ledgerErr = res.error();
                    ledgerSupported = true;
                } else {
                    ledgerErr = "";
                    ledgerSupported = res.supported();
                    ledgerItems = res.items();
                }
                renderLedger();
            });
        });
    }

    private void renderLedger() {
        boolean supported = ledgerSupported && (runtimeStatus == null || runtimeStatus.hasLedger());
        ledgerCard.setVisibility(supported ? View.VISIBLE : View.GONE);
        ledgerToggleBtn.setText(NativeTheme.t(ledgerExpanded ? "收起" : "展开"));
        if (!supported || !ledgerExpanded) {
            ledgerScrollWrap.setVisibility(View.GONE);
            return;
        }
        ledgerScrollWrap.setVisibility(View.VISIBLE);
        ledgerListBox.removeAllViews();
        Context ctx = secHost.viewCtx();
        if (!ledgerLoaded || !ledgerErr.isEmpty() || ledgerItems.isEmpty()) {
            String msg = !ledgerLoaded
                ? NativeTheme.t("读取中…")
                : (!ledgerErr.isEmpty()
                    ? NativeTheme.f("修复账本读取失败：{0}", ledgerErr)
                    : NativeTheme.t("还没有记录。安装、校验、修复、启动时的恢复都会记在这里。"));
            TroubleSettingsHelper.addText(ctx, theme, ledgerListBox, msg, 12.5f, false, theme.fgMuted, false, 4, 4);
            return;
        }
        for (SettingsOpsModels.LedgerEntry e : ledgerItems) {
            LinearLayout card = TroubleSettingsHelper.makeItemBox(ctx, theme, !e.ok());
            TextView atTv = TroubleSettingsHelper.makeTv(ctx, theme, 11.5f, false, theme.fgMuted);
            atTv.setText(TroubleSettingsHelper.formatTime(e.atMs()));
            PageShellKit.StatusPill kindPill = new PageShellKit.StatusPill(
                ctx, theme, "neutral", TroubleSettingsHelper.tMap(TroubleBackupCard.LEDGER_KIND, e.action(), e.action()), false);
            PageShellKit.StatusPill okPill = new PageShellKit.StatusPill(
                ctx, theme, e.ok() ? "ok" : "err", NativeTheme.t(e.ok() ? "完成" : "失败"), true);
            card.addView(TroubleSettingsHelper.btnBar(ctx, 0, theme.dp(6), atTv, kindPill, okPill));
            if (!e.msg().isEmpty()) {
                TroubleSettingsHelper.addText(ctx, theme, card, e.msg(), 13f, false, theme.fg, false, 5, 0);
            }
            String extra = !e.samples().isEmpty()
                ? String.join("\n", e.samples().subList(0, Math.min(5, e.samples().size())))
                : e.detail();
            if (!extra.isEmpty()) {
                TextView dTv = TroubleSettingsHelper.addText(ctx, theme, card, extra, 11.5f, false, theme.fgMuted, true, 4, 0);
                dTv.setMaxLines(5);
                dTv.setEllipsize(TextUtils.TruncateAt.END);
            }
            ledgerListBox.addView(card, TroubleSettingsHelper.lp(MP, WC, 0, 0, 0, theme.dp(8)));
        }
    }

    void loadRuntimeStatus(int visit, boolean manual) {
        int mySeq = statusSeq.incrementAndGet();
        Consumer<SettingsOpsClient.RuntimeStatusResult> onRes = res -> {
            if (mySeq != statusSeq.get() || !secHost.isCatVisible(visit)) return;
            if (res.ok() && res.status() != null) {
                runtimeStatus = res.status();
                statusErr = "";
                onAppModeObserved.accept(runtimeStatus.isApp());
                renderRuntimeStatus();
                renderLedger();
                if (manual) secHost.toastIfVisible(visit, NativeTheme.t("已刷新"));
            } else {
                statusErr = res.error();
                renderRuntimeStatus();
                if (manual) secHost.toastIfVisible(visit, NativeTheme.f("刷新失败：{0}", statusErr));
            }
        };
        if (manual) {
            secHost.runGuarded(B_STAT, statusRefreshBtn, secHost.io(), () -> SettingsOpsClient.fetchRuntimeStatus(secHost.appCtx()), onRes);
        } else {
            secHost.submit(secHost.io(), () -> {
                SettingsOpsClient.RuntimeStatusResult r = SettingsOpsClient.fetchRuntimeStatus(secHost.appCtx());
                if (!secHost.isDestroyed()) {
                    secHost.mainHandler().post(() -> { if (!secHost.isDestroyed()) onRes.accept(r); });
                }
            });
        }
    }

    private void renderRuntimeStatus() {
        statusKvBox.removeAllViews();
        if (runtimeStatus == null) {
            statusKvBox.setVisibility(View.GONE);
            statusErrTv.setVisibility(View.VISIBLE);
            statusErrTv.setText(statusErr.isEmpty() ? NativeTheme.t("读取中…") : NativeTheme.f("无法连接网关：{0}", statusErr));
            TroubleSettingsHelper.styleTv(statusErrTv, theme, 12.5f, false, statusErr.isEmpty() ? theme.fgMuted : theme.errColor);
            return;
        }
        statusErrTv.setVisibility(statusErr.isEmpty() ? View.GONE : View.VISIBLE);
        if (!statusErr.isEmpty()) {
            statusErrTv.setText(NativeTheme.f("无法连接网关：{0}", statusErr));
            TroubleSettingsHelper.styleTv(statusErrTv, theme, 12.5f, false, theme.errColor);
        }
        statusKvBox.setVisibility(View.VISIBLE);
        List<SettingsOpsModels.RuntimeRow> rows = runtimeStatus.rows(TroubleSettingsHelper.isEnglishLocale());
        Context ctx = secHost.viewCtx();
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) statusKvBox.addView(GeneralDialogsHelper.div(ctx, theme));
            SettingsOpsModels.RuntimeRow r = rows.get(i);
            LinearLayout row = TroubleSettingsHelper.hRow(ctx);
            row.setGravity(Gravity.TOP);
            row.setPadding(0, theme.dp(6), 0, theme.dp(6));
            TextView kTv = TroubleSettingsHelper.makeTv(ctx, theme, 12.5f, false, theme.fgMuted);
            kTv.setText(TroubleSettingsHelper.tMap(TroubleBackupCard.RT_KEY, r.key(), r.key()));
            kTv.setMinWidth(theme.dp(74));
            TextView vTv = TroubleSettingsHelper.makeTv(ctx, theme, 12.5f, false, theme.fg);
            if ("gateway".equals(r.key()) || "upstream".equals(r.key()) || "workspace".equals(r.key())) {
                vTv.setTypeface(theme.monoTypeface);
            }
            vTv.setText(TroubleBackupCard.runtimeRowValue(r.key(), r.value()));
            row.addView(kTv, TroubleSettingsHelper.lp(WC, WC, 0, 0, theme.dp(10), 0));
            row.addView(vTv, new LinearLayout.LayoutParams(0, WC, 1f));
            statusKvBox.addView(row, new LinearLayout.LayoutParams(MP, WC));
        }
    }

    private void onRunCliDoctor() {
        if (!secHost.runGuarded(B_DOC, doctorBtn, secHost.actionIo(), () -> SettingsOpsClient.runCliDoctor(secHost.appCtx()), res -> {
            doctorOutput = !res.ok()
                ? NativeTheme.f("失败：{0}", res.error().isEmpty() ? "?" : res.error())
                : (res.combinedOutput().isEmpty() ? NativeTheme.t("(无输出)") : res.combinedOutput());
            renderDoctorPanel();
        })) {
            return;
        }
        doctorVisible = true;
        doctorExpanded = true;
        doctorOutput = NativeTheme.isCodex() ? NativeTheme.t("正在运行 Codex 诊断…") : NativeTheme.t("正在运行 Antigravity 诊断…");
        renderDoctorPanel();
    }

    private void renderDoctorPanel() {
        doctorPanel.setVisibility(doctorVisible ? View.VISIBLE : View.GONE);
        if (!doctorVisible) return;
        doctorToggleBtn.setText(NativeTheme.t(doctorExpanded ? "收起" : "展开"));
        doctorCopyBtn.setText(NativeTheme.t("复制"));
        doctorCopyBtn.setEnabled(!secHost.isBusy(B_DOC) && !doctorOutput.isEmpty());
        doctorScrollWrap.setVisibility(doctorExpanded ? View.VISIBLE : View.GONE);
        doctorOutTv.setText(doctorOutput);
    }
}
