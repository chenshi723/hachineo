package ha.chi.neo.ui.settings;

import android.content.Context;
import android.widget.TextView;

import ha.chi.neo.ui.model.DevkitActionPolicy;
import ha.chi.neo.ui.model.SettingsOpsModels;
import ha.chi.neo.ui.net.SettingsOpsClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 「更新」分类页的检查更新、开发工具包校验/修复、本地导入、卸载与 CLI 版本选单控制器。 */
final class UpdateSettingsActionsHelper implements UpdateSettingsHelper.ItemRowCallbacks {
    interface Host {
        Context viewCtx();
        Context appCtx();
        NativeTheme theme();
        SettingsHost settingsHost();
        SettingsOpsModels.UpdateStatus status();
        boolean isDestroyed();
        int activeVisit();
        int leaveGen();
        <T> boolean runAction(Supplier<T> work, Consumer<T> onUi);
        void armFollow();
        void schedulePoll(long delayMs, int visit);
        void toastIfVisible(int visit, String msg);
        void showModal(String title, String body, String okLabel, boolean danger, Runnable onOk, Runnable onCancel);
        void renderItems(SettingsOpsModels.UpdateStatus st);
        void loadAll(int visit, boolean allowAutoCheck);
        void setCheckBtnEnabled(boolean enabled);
    }

    private final Host host;
    private final DevkitActionPolicy.ActionController dkActions = new DevkitActionPolicy.ActionController();
    private TextView dkPrimaryBtn, dkSecondaryBtn;
    private CliVersionsDialog cliDialog;
    private boolean checkingAction;

    UpdateSettingsActionsHelper(Host host) {
        this.host = host;
    }

    DevkitActionPolicy.ActionController dkActions() { return dkActions; }
    boolean isCheckingAction() { return checkingAction; }

    void onStatusObserved(SettingsOpsModels.UpdateItem devkitItem) {
        dkActions.onStatusObserved(devkitItem);
    }

    void clearDevkitButtons() {
        dkPrimaryBtn = null;
        dkSecondaryBtn = null;
    }

    void bindDevkitButtons(UpdateSettingsHelper.DevkitButtons btns) {
        dkPrimaryBtn = btns.primary;
        dkSecondaryBtn = btns.secondary;
    }

    void syncDevkitButtons() {
        boolean en = !dkActions.isBusy() && !isDkBusy();
        if (dkPrimaryBtn != null && dkPrimaryBtn.isAttachedToWindow()) {
            UpdateSettingsHelper.setBtnEnabled(dkPrimaryBtn, en);
        }
        if (dkSecondaryBtn != null && dkSecondaryBtn.isAttachedToWindow()) {
            UpdateSettingsHelper.setBtnEnabled(dkSecondaryBtn, en);
        }
    }

    boolean onBackPressed() {
        return cliDialog != null && cliDialog.onBackPressed();
    }

    void dismissCliDialog() {
        CliVersionsDialog d = cliDialog;
        cliDialog = null;
        if (d != null) d.dismiss();
    }

    void onCheckUpdates() {
        if (checkingAction) return;
        checkingAction = true;
        host.setCheckBtnEnabled(false);
        int myLeave = host.leaveGen();
        if (!host.runAction(() -> SettingsOpsClient.checkUpdates(host.appCtx()), r -> {
            checkingAction = false;
            SettingsOpsModels.UpdateStatus st = host.status();
            host.setCheckBtnEnabled(st == null || !st.checking());
            if (r.ok()) host.settingsHost().onDataMutated("/api/app/upd_set");
            if (myLeave != host.leaveGen()) return;
            int visit = host.activeVisit();
            if (!r.ok()) host.toastIfVisible(visit, UpdateSettingsHelper.errOr(r.error(), "检查更新失败"));
            host.armFollow();
            host.loadAll(visit, false);
        })) {
            checkingAction = false;
            SettingsOpsModels.UpdateStatus st = host.status();
            host.setCheckBtnEnabled(st == null || !st.checking());
        }
    }

    @Override
    public void onDevkitPlannedAction(SettingsOpsModels.UpdateItem it, DevkitActionPolicy.SlotKind kind, TextView btn) {
        if (kind == DevkitActionPolicy.SlotKind.VERIFY) onVerifyDevkit();
        else if (kind == DevkitActionPolicy.SlotKind.REPAIR) onRepairDevkit();
        else if (kind == DevkitActionPolicy.SlotKind.APPLY_UPDATE) onPrimaryItemAction(it, "", btn);
    }

    private void onVerifyDevkit() {
        if (dkActions.beginVerify(curDevkit())) {
            execDevkitAction(DevkitActionPolicy.ActionKind.VERIFY);
        }
    }

    private void onRepairDevkit() {
        if (!dkActions.openRepairConfirm(curDevkit())) return;
        host.showModal(
            NativeTheme.t("修复开发工具包"),
            UpdateSettingsHelper.repairDevkitBody(),
            NativeTheme.t("修复"),
            false,
            () -> {
                if (dkActions.confirmRepair(curDevkit())) {
                    execDevkitAction(DevkitActionPolicy.ActionKind.REPAIR);
                }
            },
            () -> {
                dkActions.cancelRepairConfirm();
                syncDevkitButtons();
            });
    }

    private void execDevkitAction(DevkitActionPolicy.ActionKind kind) {
        syncDevkitButtons();
        int myLeave = host.leaveGen();
        String inProg = NativeTheme.t("进行中");
        Supplier<DevkitActionPolicy.ActionReceipt> work = kind == DevkitActionPolicy.ActionKind.VERIFY
            ? () -> SettingsOpsClient.verifyDevkit(host.appCtx(), true, inProg)
            : () -> SettingsOpsClient.repairDevkit(host.appCtx(), inProg);
        boolean ok = host.runAction(work, r -> {
            DevkitActionPolicy.ReceiptTransition tr = dkActions.finishAction(kind, r, curDevkit());
            if (tr.mutated()) host.settingsHost().onDataMutated("/api/app/upd_apply");
            SettingsOpsModels.UpdateStatus st = host.status();
            if (tr.rebuildErrorRow() && st != null) host.renderItems(st);
            else syncDevkitButtons();
            if (myLeave != host.leaveGen()) return;
            host.toastIfVisible(host.activeVisit(), DevkitActionPolicy.formatReceiptToast(r, NativeTheme::t));
            if (tr.handed()) host.armFollow();
            if (tr.shouldPoll()) host.schedulePoll(500L, host.activeVisit());
        });
        if (!ok) {
            dkActions.abortRejected(kind);
            syncDevkitButtons();
        }
    }

    @Override
    public void onPrimaryItemAction(SettingsOpsModels.UpdateItem it, String insVer, TextView btn) {
        if ("damaged".equals(it.state())) {
            onRepairDevkit();
            return;
        }
        if ("devkit".equals(it.id())) {
            host.showModal(NativeTheme.t("开发工具包"), UpdateSettingsHelper.updateDevkitBody(),
                UiCopy.confirm(), false, () -> execApplyUpdate(it.id(), insVer, btn), null);
        } else {
            execApplyUpdate(it.id(), insVer, btn);
        }
    }

    private void execApplyUpdate(String itemId, String version, TextView btn) {
        if (btn != null) UpdateSettingsHelper.setBtnEnabled(btn, false);
        int myLeave = host.leaveGen();
        if (!host.runAction(() -> SettingsOpsClient.applyUpdate(host.appCtx(), itemId, version), r -> {
            if (btn != null && btn.isAttachedToWindow()) UpdateSettingsHelper.setBtnEnabled(btn, true);
            if (r.ok()) host.settingsHost().onDataMutated("/api/app/upd_apply");
            if (myLeave != host.leaveGen()) return;
            int visit = host.activeVisit();
            host.toastIfVisible(visit, UpdateSettingsHelper.opMsg(r));
            host.armFollow();
            host.schedulePoll(500L, visit);
        })) {
            if (btn != null && btn.isAttachedToWindow()) UpdateSettingsHelper.setBtnEnabled(btn, true);
        }
    }

    @Override
    public void onPickLocalDevkit() {
        host.showModal(NativeTheme.t("本地文件…"), UpdateSettingsHelper.localDevkitBody(),
            UiCopy.confirm(), false, host.settingsHost()::requestPickDevkit, null);
    }

    @Override
    public void onPickLocalCodex() {
        host.showModal(NativeTheme.t("本地文件…"), UpdateSettingsHelper.localCodexBody(),
            UiCopy.confirm(), false, () -> {
                host.settingsHost().requestPickCodex();
                host.armFollow();
                host.schedulePoll(600L, host.activeVisit());
            }, null);
    }

    @Override
    public void onUninstallItem(String itemId) {
        host.showModal(UiCopy.uninstall(), UpdateSettingsHelper.uninstallBody(itemId),
            UiCopy.uninstall(), true, () -> {
                host.settingsHost().requestUninstall(itemId);
                host.armFollow();
                host.schedulePoll(600L, host.activeVisit());
            }, null);
    }

    @Override
    public void onOpenCliVersions() {
        openCliVersions();
    }

    void openCliVersions() {
        if (host.isDestroyed() || !CliVersionsDialog.canShowInContext(host.viewCtx())) return;
        dismissCliDialog();
        SettingsOpsModels.UpdateStatus st = host.status();
        SettingsOpsModels.UpdateItem cli = st != null ? st.cliItem() : null;
        String cur = cli != null ? cli.current() : "";
        String pin = st != null && "pinned".equals(st.channel()) ? st.pin() : "";
        CliVersionsDialog dlg = new CliVersionsDialog(host.viewCtx(), host.theme(), cur, pin, this::onCliVersionPinned);
        cliDialog = dlg;
        dlg.setOnDismiss(() -> { if (cliDialog == dlg) cliDialog = null; });
        dlg.show();
    }

    private void onCliVersionPinned(String version) {
        if (host.isDestroyed() || version == null || version.isEmpty()) return;
        SettingsOpsModels.UpdateStatus st = host.status();
        SettingsOpsModels.UpdateItem cli = st != null ? st.cliItem() : null;
        boolean missing = cli != null && "missing".equals(cli.state());
        if (st != null && "pinned".equals(st.channel()) && version.equals(st.pin()) && !missing) {
            host.settingsHost().toast(NativeTheme.t("已经是这个设置"));
            return;
        }
        String cliId = cli != null ? cli.id() : (NativeTheme.isCodex() ? "codex" : "agy");
        int myLeave = host.leaveGen();
        host.runAction(() -> {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("channel", "pinned");
            p.put("version", version);
            SettingsOpsClient.UpdateStatusResult r = SettingsOpsClient.setUpdatePref(host.appCtx(), p);
            SettingsOpsClient.OpResult r2 = (missing && r.ok()) ? SettingsOpsClient.applyUpdate(host.appCtx(), cliId, version) : null;
            return new Object[] { r, r2 };
        }, pair -> {
            SettingsOpsClient.UpdateStatusResult r = (SettingsOpsClient.UpdateStatusResult) pair[0];
            SettingsOpsClient.OpResult r2 = (SettingsOpsClient.OpResult) pair[1];
            if (r2 != null) {
                if (r2.ok()) host.settingsHost().onDataMutated("/api/app/upd_apply");
            } else if (r.ok()) {
                host.settingsHost().onDataMutated("/api/app/upd_set");
            }
            if (myLeave != host.leaveGen()) return;
            int visit = host.activeVisit();
            String msg = r2 != null
                ? UpdateSettingsHelper.opMsg(r2)
                : (r.ok() ? NativeTheme.f("已固定到 {0}，正在切换", version) : UpdateSettingsHelper.errOr(r.error(), "失败"));
            host.toastIfVisible(visit, msg);
            host.armFollow();
            host.schedulePoll(500L, visit);
        });
    }

    private SettingsOpsModels.UpdateItem curDevkit() {
        SettingsOpsModels.UpdateStatus st = host.status();
        return st != null ? st.devkitItem() : null;
    }

    private boolean isDkBusy() {
        SettingsOpsModels.UpdateItem dk = curDevkit();
        return dk != null && dk.isBusy();
    }
}
