package ha.chi.neo.ui.settings;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import ha.chi.neo.ui.model.SettingsOpsModels;
import ha.chi.neo.ui.net.SettingsCoreClient;
import ha.chi.neo.ui.net.SettingsOpsClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

/** 「更新」分类页的偏好设置卡片（CLI 通道、安装包方案、自动更新、维护公告与 GitHub 代理开关）。 */
final class UpdateSettingsPrefsHelper {
    private static final int MP = UpdateSettingsHelper.MP;
    private static final int WC = UpdateSettingsHelper.WC;

    interface Host {
        Context appCtx();
        SettingsHost settingsHost();
        SettingsOpsModels.UpdateStatus status();
        int activeVisit();
        int leaveGen();
        boolean isUpdateVisible(int visit);
        <T> boolean runAction(Supplier<T> work, Consumer<T> onUi);
        void armFollow();
        void loadAll(int visit, boolean allowAutoCheck);
        void toastIfVisible(int visit, String msg);
        void showModal(String title, String body, String okLabel, boolean danger, Runnable onOk, Runnable onCancel);
        void showNotice(String title, String body);
        void openCliVersions();
    }

    private final Host host;
    private final PageShellKit.CardList prefsCard;
    private final FormControlsKit.SettingRow channelRow, flavorRow, autoRow, noticesRow, ghProxyRow;
    private final FormControlsKit.SettingRow[] prefRows;
    private final View[] prefDividers;
    private final FormControlsKit.SegmentedBar channelSeg, flavorSeg;
    private final FormControlsKit.ToggleSwitch autoSwitch, noticesSwitch, ghProxySwitch;
    private final AtomicInteger prefGen = new AtomicInteger(0);
    private final AtomicInteger pendingPrefs = new AtomicInteger(0);
    private boolean noticesVal = true;

    UpdateSettingsPrefsHelper(Context ctx, NativeTheme theme, Host host) {
        this.host = host;
        prefsCard = new PageShellKit.CardList(ctx, theme);
        prefsCard.setContentPaddingDp(14, 2);
        LinearLayout prefsBox = new LinearLayout(ctx);
        prefsBox.setOrientation(LinearLayout.VERTICAL);

        channelSeg = UpdateSettingsHelper.makeSeg(ctx, theme, this::onChannelSelected);
        channelRow = UpdateSettingsHelper.makePrefRow(ctx, theme, channelSeg, false);
        flavorSeg = UpdateSettingsHelper.makeSeg(ctx, theme, this::onFlavorSelected);
        flavorRow = UpdateSettingsHelper.makePrefRow(ctx, theme, flavorSeg, true);
        flavorRow.setVisibility(View.GONE);
        autoSwitch = UpdateSettingsHelper.makeToggle(ctx, theme, this::onAutoToggle);
        autoRow = UpdateSettingsHelper.makePrefRow(ctx, theme, autoSwitch, true);
        noticesSwitch = UpdateSettingsHelper.makeToggle(ctx, theme, this::onNoticesToggle);
        noticesRow = UpdateSettingsHelper.makePrefRow(ctx, theme, noticesSwitch, true);
        ghProxySwitch = UpdateSettingsHelper.makeToggle(ctx, theme, this::onGhProxyToggle);
        ghProxyRow = UpdateSettingsHelper.makePrefRow(ctx, theme, ghProxySwitch, true);

        prefRows = new FormControlsKit.SettingRow[] { channelRow, flavorRow, autoRow, noticesRow, ghProxyRow };
        prefDividers = new View[prefRows.length - 1];
        for (int i = 0; i < prefRows.length; i++) {
            if (i > 0) {
                View d = new View(ctx);
                d.setBackgroundColor(theme.divider);
                prefsBox.addView(d, new LinearLayout.LayoutParams(MP, theme.borderPx(1f)));
                prefDividers[i - 1] = d;
            }
            prefsBox.addView(prefRows[i], new LinearLayout.LayoutParams(MP, WC));
        }
        prefsCard.addRow(prefsBox);
    }

    PageShellKit.CardList view() { return prefsCard; }
    int currentGen() { return prefGen.get(); }
    boolean canApply(int genSnapshot) { return pendingPrefs.get() == 0 && genSnapshot == prefGen.get(); }
    boolean noticesVal() { return noticesVal; }
    void setGhProxyChecked(boolean checked) { ghProxySwitch.setChecked(checked, false); }
    void syncDividers() { UpdateSettingsHelper.syncPrefsDividers(prefRows, prefDividers); }

    Boolean applyFetchedSettings(SettingsCoreClient.SettingsResult sr, boolean canApply) {
        if (sr.ok() && sr.settings() != null && canApply) {
            noticesVal = sr.settings().remoteNotices();
            Boolean sProxy = sr.settings().ghProxy();
            noticesSwitch.setChecked(noticesVal, false);
            ghProxySwitch.setChecked(sProxy, false);
            return sProxy;
        }
        return null;
    }

    void applyTheme(NativeTheme next) {
        prefsCard.applyTheme(next);
        for (FormControlsKit.SettingRow r : prefRows) r.applyTheme(next);
        for (View d : prefDividers) {
            d.setBackgroundColor(next.divider);
            ViewGroup.LayoutParams p = d.getLayoutParams();
            if (p != null) p.height = next.borderPx(1f);
        }
        channelSeg.applyTheme(next);
        flavorSeg.applyTheme(next);
        autoSwitch.applyTheme(next);
        noticesSwitch.applyTheme(next);
        ghProxySwitch.applyTheme(next);
    }

    void refreshTexts(SettingsOpsModels.UpdateStatus st) {
        channelRow.setTitle(NativeTheme.isCodex() ? NativeTheme.t("Codex CLI 通道") : NativeTheme.t("Antigravity CLI 通道"));
        refreshChannelOptions(st);
        flavorRow.setTitle(NativeTheme.t("安装包方案"));
        flavorSeg.setOptions(
            new String[] { "auto", "28", "36" },
            new String[] { NativeTheme.t("自动"), "targetSdk 28", "targetSdk 36" });
        syncFlavor28State(st);
        autoRow.setTitle(NativeTheme.t("自动更新"));
        autoRow.setDescription(UpdateSettingsHelper.autoRowDescription());
        noticesRow.setTitle(NativeTheme.t("接收维护公告"));
        noticesRow.setDescription(NativeTheme.t("每 3 小时拉取签名维护提示（纯静态请求，不含本机信息）；关闭后不再请求。"));
        ghProxyRow.setTitle(NativeTheme.t("GitHub 第三方代理兜底（gh-proxy.com）"));
        ghProxyRow.setDescription(NativeTheme.t("默认关闭：仅当官方源与镜像均不可达时经第三方代理下载（代理可见公网 IP；安装包仍强制校验哈希与签名）。"));
    }

    void paintVisibility(UpdateSettingsPane.StatusVisibility vis) {
        channelRow.setVisibility(vis.channel() && !NativeTheme.isCodex() ? View.VISIBLE : View.GONE);
        flavorRow.setVisibility(vis.flavor() ? View.VISIBLE : View.GONE);
        autoRow.setVisibility(vis.auto() ? View.VISIBLE : View.GONE);
    }

    void paintSupported(SettingsOpsModels.UpdateStatus st) {
        refreshChannelOptions(st);
        channelSeg.setSelected("pinned".equals(st.channel()) ? "pinned" : st.channel());
        if (st.hasFlavor()) {
            flavorSeg.setSelected(st.flavorPref());
            flavorRow.setClampDescription(!st.isOnly36());
            flavorRow.setDescription(UpdateSettingsHelper.flavorDescription(st));
            syncFlavor28State(st);
        }
        if (pendingPrefs.get() == 0) autoSwitch.setChecked(st.auto(), false);
        syncDividers();
    }

    private void refreshChannelOptions(SettingsOpsModels.UpdateStatus st) {
        channelSeg.setOptions(
            new String[] { "stable", "latest", "pinned" },
            new String[] { "stable", "latest", UpdateSettingsHelper.channelPinLabel(st) });
    }

    private void syncFlavor28State(SettingsOpsModels.UpdateStatus st) {
        flavorSeg.setOptionEnabled("28", st == null || !st.isOnly36());
    }

    private void onChannelSelected(String ch) {
        SettingsOpsModels.UpdateStatus st = host.status();
        String prev = st != null ? st.channel() : "stable";
        if ("pinned".equals(ch)) {
            channelSeg.setSelected(prev);
            host.openCliVersions();
            return;
        }
        if (ch.equals(prev)) return;
        int myLeave = host.leaveGen();
        host.runAction(() -> SettingsOpsClient.setUpdatePref(host.appCtx(), Map.of("channel", ch)), r -> {
            if (r.ok()) host.settingsHost().onDataMutated("/api/app/upd_set");
            if (myLeave != host.leaveGen()) return;
            int visit = host.activeVisit();
            if (!r.ok()) {
                channelSeg.setSelected(prev);
                host.toastIfVisible(visit, UpdateSettingsHelper.errOr(r.error(), "保存失败"));
            } else {
                host.toastIfVisible(visit, NativeTheme.f("已改为跟随 {0}", ch));
            }
            host.armFollow();
            host.loadAll(visit, false);
        });
    }

    private void onFlavorSelected(String val) {
        SettingsOpsModels.UpdateStatus st = host.status();
        String prev = st != null ? st.flavorPref() : "auto";
        if ("28".equals(val) && st != null && st.isOnly36()) {
            flavorSeg.setSelected(prev);
            host.settingsHost().toast(NativeTheme.t("系统已不让装 targetSdk 28，只能用 36"));
            return;
        }
        if (val.equals(prev)) return;
        if (!"auto".equals(val) && st != null && !val.equals(st.flavor())) {
            host.showModal(NativeTheme.t("安装包方案"), UpdateSettingsHelper.switchFlavorBody(val),
                UiCopy.confirm(), false, () -> commitFlavor(val, prev), () -> flavorSeg.setSelected(prev));
            return;
        }
        commitFlavor(val, prev);
    }

    private void commitFlavor(String val, String prev) {
        int myLeave = host.leaveGen();
        host.runAction(() -> SettingsOpsClient.setUpdatePref(host.appCtx(), Map.of("flavor", val)), r -> {
            if (r.ok()) host.settingsHost().onDataMutated("/api/app/upd_set");
            if (myLeave != host.leaveGen()) return;
            int visit = host.activeVisit();
            if (!r.ok()) {
                flavorSeg.setSelected(prev);
                String err = UpdateSettingsHelper.errOr(r.error(), "保存失败");
                if (r.refused() && host.isUpdateVisible(visit)) {
                    host.showNotice(NativeTheme.t("安装包方案"), err);
                } else {
                    host.toastIfVisible(visit, err);
                }
            }
            host.armFollow();
            host.loadAll(visit, false);
        });
    }

    private void onAutoToggle(boolean want) {
        runPrefToggle(autoSwitch, want, () -> {
            SettingsOpsClient.UpdateStatusResult r = SettingsOpsClient.setUpdatePref(host.appCtx(), Map.of("auto", want));
            return new SettingsOpsClient.OpResult(r.ok(), "", r.error());
        }, v -> {
            host.settingsHost().onDataMutated("/api/app/upd_set");
            host.loadAll(v, false);
        }, true);
    }

    private void onNoticesToggle(boolean want) {
        runPrefToggle(noticesSwitch, want, () -> SettingsOpsClient.setUpdateSettingsPref(host.appCtx(), want, null), v -> {
            noticesVal = want;
            host.settingsHost().onDataMutated("/api/settings");
        }, false);
    }

    private void onGhProxyToggle(boolean want) {
        runPrefToggle(ghProxySwitch, want, () -> SettingsOpsClient.setUpdateSettingsPref(host.appCtx(), null, want), v -> {
            host.settingsHost().onDataMutated("/api/settings");
            host.settingsHost().onDataMutated("/api/app/upd_set");
            SettingsOpsModels.UpdateStatus st = host.status();
            if (st != null && st.supported()) host.loadAll(v, false);
        }, false);
    }

    private void runPrefToggle(
            FormControlsKit.ToggleSwitch sw, boolean want,
            Supplier<SettingsOpsClient.OpResult> work, IntConsumer onOk, boolean reloadOnFail) {
        int visit = host.activeVisit();
        prefGen.incrementAndGet();
        pendingPrefs.incrementAndGet();
        if (!host.runAction(work, r -> {
            pendingPrefs.decrementAndGet();
            if (!r.ok()) {
                sw.setChecked(!want, false);
                host.toastIfVisible(visit, UpdateSettingsHelper.errOr(r.error(), "保存失败"));
                if (reloadOnFail) host.loadAll(visit, false);
            } else {
                onOk.accept(visit);
            }
        })) {
            pendingPrefs.decrementAndGet();
        }
    }
}
