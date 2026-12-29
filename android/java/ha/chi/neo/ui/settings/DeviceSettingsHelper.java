package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.SettingsDeviceModels;
import ha.chi.neo.ui.model.SettingsDeviceModels.A11yStatus;
import ha.chi.neo.ui.model.SettingsDeviceModels.DeviceToolToggle;
import ha.chi.neo.ui.model.SettingsDeviceModels.DeviceToolsStatus;
import ha.chi.neo.ui.model.SettingsDeviceModels.NotifyStatus;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FlowRow;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** {@link DeviceSettingsPane} 的通知卡/设备工具卡视图构建、文案与主题渲染辅助。 */
final class DeviceSettingsHelper {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    record ToolRow(
        String name,
        String labelKey,
        LinearLayout root,
        TextView labelTv,
        FormControlsKit.ToggleSwitch toggle
    ) {}

    static final class NotifyViews {
        final PageShellKit.CardList card;
        final FormControlsKit.SettingBlock block;
        final LinearLayout errBox, bodyBox;
        final PageShellKit.BannerView errBanner, warnBanner;
        final FormControlsKit.SettingRow doneRow, askRow;
        final FormControlsKit.ToggleSwitch doneSw, askSw;
        final TextView retryBtn, sysBtn;

        NotifyViews(
            Context ctx,
            NativeTheme theme,
            List<View> dividers,
            Runnable onRetry,
            BiConsumer<String, Boolean> onToggle,
            Runnable onOpenSys
        ) {
            card = new PageShellKit.CardList(ctx, theme);
            card.setContentPaddingDp(14, 2);
            card.setVisibility(View.GONE);
            block = new FormControlsKit.SettingBlock(ctx, theme, "", "");

            errBox = DeviceShizukuCard.vBox(ctx);
            errBox.setVisibility(View.GONE);
            errBanner = new PageShellKit.BannerView(ctx, theme, "warn", "");
            retryBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "ghost", true, onRetry);
            errBox.addView(errBanner, new LinearLayout.LayoutParams(MP, WC));
            errBox.addView(wrapBtnBar(ctx, theme, theme.dp(8), retryBtn));
            block.addBodyView(errBox);

            bodyBox = DeviceShizukuCard.vBox(ctx);
            bodyBox.setVisibility(View.GONE);
            warnBanner = new PageShellKit.BannerView(ctx, theme, "warn", "");
            warnBanner.setVisibility(View.GONE);
            bodyBox.addView(warnBanner, DeviceShizukuCard.lp(MP, WC, 0, 0, 0, theme.dp(8)));

            doneSw = new FormControlsKit.ToggleSwitch(ctx, theme);
            doneSw.setOnCheckedChange(c -> onToggle.accept("done", c));
            doneRow = new FormControlsKit.SettingRow(ctx, theme, "", "", doneSw);
            askSw = new FormControlsKit.ToggleSwitch(ctx, theme);
            askSw.setOnCheckedChange(c -> onToggle.accept("ask", c));
            askRow = new FormControlsKit.SettingRow(ctx, theme, "", "", askSw);

            bodyBox.addView(doneRow, new LinearLayout.LayoutParams(MP, WC));
            addTrackedDivider(ctx, theme, dividers, bodyBox);
            bodyBox.addView(askRow, new LinearLayout.LayoutParams(MP, WC));
            sysBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "ghost", true, onOpenSys);
            bodyBox.addView(wrapBtnBar(ctx, theme, theme.dp(8), sysBtn));
            block.addBodyView(bodyBox);
            card.addRow(block);
        }

        void applyTheme(NativeTheme next) {
            card.applyTheme(next);
            block.applyTheme(next);
            errBanner.applyTheme(next);
            warnBanner.applyTheme(next);
            doneRow.applyTheme(next);
            doneSw.applyTheme(next);
            askRow.applyTheme(next);
            askSw.applyTheme(next);
            PageShellKit.StyledButton.styleButton(retryBtn, next, "ghost", true);
            PageShellKit.StyledButton.styleButton(sysBtn, next, "ghost", true);
        }

        void refreshTexts() {
            block.headerRow().setTitle(NativeTheme.t("通知"));
            doneRow.setTitle(NativeTheme.t("任务跑完时通知（应用在后台时才发）"));
            askRow.setTitle(NativeTheme.t("等你确认时通知（命令、计划、选择题；通知里只能拒绝，允许要回到应用里看完整内容再点）"));
            retryBtn.setText(UiCopy.retry());
            sysBtn.setText(NativeTheme.t("去系统通知设置"));
        }

        void render(NotifyStatus st, boolean doneBusy, boolean askBusy) {
            if (st.isUnsupported()) { card.setVisibility(View.GONE); return; }
            card.setVisibility(View.VISIBLE);
            errBox.setVisibility(View.GONE);
            bodyBox.setVisibility(View.VISIBLE);
            doneSw.setChecked(st.done(), false);
            doneSw.setEnabled(!doneBusy);
            askSw.setChecked(st.ask(), false);
            askSw.setEnabled(!askBusy);
            String warn = notifyWarningText(st);
            warnBanner.setVisibility(warn.isEmpty() ? View.GONE : View.VISIBLE);
            if (!warn.isEmpty()) warnBanner.setBanner("warn", warn);
        }
    }

    static final class DevToolsViews {
        final PageShellKit.CardList card;
        final FormControlsKit.SettingBlock masterBlock;
        final FormControlsKit.ToggleSwitch masterSw;
        final LinearLayout errBox, bodyBox, toolsBox;
        final PageShellKit.BannerView errBanner;
        final TextView retryBtn, a11yIdleSaveBtn, a11yStateTv, a11yHowTv, a11ySysBtn;
        final FormControlsKit.SettingRow a11yRow, a11yIdleRow;
        final FormControlsKit.SegmentedBar a11ySeg;
        final PageShellKit.StatusPill a11yPill;
        final EditText a11yIdleInput;
        final GradientDrawable a11yIdleBg = new GradientDrawable();
        final Map<String, ToolRow> toolRows = new LinkedHashMap<>();
        private NativeTheme theme;
        private boolean a11yIdleFocused;

        DevToolsViews(
            Context ctx,
            NativeTheme initialTheme,
            List<View> dividers,
            Consumer<Boolean> onMasterToggle,
            Runnable onRetry,
            BiConsumer<String, Boolean> onToolToggle,
            Consumer<String> onA11yMode,
            Runnable onSaveIdle,
            Runnable onOpenA11ySys
        ) {
            this.theme = initialTheme;
            card = new PageShellKit.CardList(ctx, theme);
            card.setContentPaddingDp(14, 2);
            card.setVisibility(View.GONE);
            masterBlock = new FormControlsKit.SettingBlock(ctx, theme, "", "");
            masterBlock.headerRow().setClampDescription(true);
            masterSw = new FormControlsKit.ToggleSwitch(ctx, theme);
            masterSw.setOnCheckedChange(onMasterToggle);
            masterBlock.headerRow().setControl(masterSw);

            errBox = DeviceShizukuCard.vBox(ctx);
            errBox.setVisibility(View.GONE);
            errBanner = new PageShellKit.BannerView(ctx, theme, "warn", "");
            retryBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "ghost", true, onRetry);
            errBox.addView(errBanner, new LinearLayout.LayoutParams(MP, WC));
            errBox.addView(wrapBtnBar(ctx, theme, theme.dp(8), retryBtn));
            masterBlock.addBodyView(errBox);

            bodyBox = DeviceShizukuCard.vBox(ctx);
            bodyBox.setVisibility(View.GONE);
            toolsBox = DeviceShizukuCard.vBox(ctx);
            buildToolRows(ctx, theme, toolsBox, dividers, toolRows, onToolToggle);
            bodyBox.addView(toolsBox, DeviceShizukuCard.lp(MP, WC, 0, theme.dp(2), 0, theme.dp(6)));

            a11ySeg = new FormControlsKit.SegmentedBar(ctx, theme);
            a11ySeg.setOnSelect(onA11yMode);
            a11yRow = new FormControlsKit.SettingRow(ctx, theme, "", "", a11ySeg);
            a11yRow.setClampDescription(true);
            addTrackedDivider(ctx, theme, dividers, bodyBox);
            bodyBox.addView(a11yRow, new LinearLayout.LayoutParams(MP, WC));

            LinearLayout idleCtrl = DeviceShizukuCard.hRow(ctx);
            a11yIdleInput = DeviceShizukuCard.makeNumInput(ctx, 3, a11yIdleBg, f -> {
                a11yIdleFocused = f;
                DeviceShizukuCard.styleInputBg(this.theme, a11yIdleBg, f);
            }, onSaveIdle);
            a11yIdleInput.setMinWidth(theme.dp(72));
            a11yIdleSaveBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "ghost", true, onSaveIdle);
            idleCtrl.addView(a11yIdleInput, DeviceShizukuCard.lp(theme.dp(76), WC, 0, 0, theme.dp(8), 0));
            idleCtrl.addView(a11yIdleSaveBtn, new LinearLayout.LayoutParams(WC, WC));
            a11yIdleRow = new FormControlsKit.SettingRow(ctx, theme, "", "", idleCtrl);
            a11yIdleRow.setVisibility(View.GONE);
            bodyBox.addView(a11yIdleRow, new LinearLayout.LayoutParams(MP, WC));

            LinearLayout statusRow = DeviceShizukuCard.hRow(ctx);
            a11yPill = new PageShellKit.StatusPill(ctx, theme, "neutral", NativeTheme.t("已关闭"), true);
            a11yStateTv = DeviceShizukuCard.makeTv(ctx, theme, 12.5f, false, theme.fgMuted);
            LinearLayout.LayoutParams stLp = DeviceShizukuCard.lp(0, WC, theme.dp(8), 0, 0, 0);
            stLp.weight = 1f;
            statusRow.addView(a11yPill, new LinearLayout.LayoutParams(WC, WC));
            statusRow.addView(a11yStateTv, stLp);
            bodyBox.addView(statusRow, DeviceShizukuCard.lp(MP, WC, 0, theme.dp(6), 0, 0));

            a11yHowTv = DeviceShizukuCard.makeTv(ctx, theme, 12f, false, theme.fgMuted);
            a11yHowTv.setLineSpacing(theme.dpF(2f), 1f);
            a11yHowTv.setVisibility(View.GONE);
            bodyBox.addView(a11yHowTv, DeviceShizukuCard.lp(MP, WC, 0, theme.dp(6), 0, 0));
            a11ySysBtn = PageShellKit.StyledButton.makeButton(ctx, theme, "", "ghost", true, onOpenA11ySys);
            bodyBox.addView(wrapBtnBar(ctx, theme, theme.dp(10), a11ySysBtn));
            masterBlock.addBodyView(bodyBox);
            card.addRow(masterBlock);
        }

        boolean isErrVisible() { return errBox.getVisibility() == View.VISIBLE; }

        void applyTheme(NativeTheme next, DeviceToolsStatus lastDev) {
            this.theme = next;
            card.applyTheme(next);
            masterBlock.applyTheme(next);
            masterSw.applyTheme(next);
            errBanner.applyTheme(next);
            PageShellKit.StyledButton.styleButton(retryBtn, next, "ghost", true);
            for (ToolRow tr : toolRows.values()) {
                DeviceShizukuCard.styleTv(tr.labelTv(), next, 13.5f, false, next.fg);
                tr.toggle().applyTheme(next);
            }
            a11yRow.applyTheme(next);
            a11ySeg.applyTheme(next);
            a11yIdleRow.applyTheme(next);
            DeviceShizukuCard.styleEditText(a11yIdleInput, next, a11yIdleBg, a11yIdleFocused);
            PageShellKit.StyledButton.styleButton(a11yIdleSaveBtn, next, "ghost", true);
            PageShellKit.StyledButton.styleButton(a11ySysBtn, next, "ghost", true);
            a11yPill.applyTheme(next);
            DeviceShizukuCard.styleTv(a11yHowTv, next, 12f, false, next.fgMuted);
            if (lastDev != null) render(lastDev, isErrVisible());
            else DeviceShizukuCard.styleTv(a11yStateTv, next, 12.5f, false, next.fgMuted);
        }

        void refreshTexts() {
            masterBlock.headerRow().setTitle(NativeTheme.t("设备工具"));
            masterBlock.headerRow().setDescription(deviceToolsDescription());
            retryBtn.setText(UiCopy.retry());
            for (ToolRow tr : toolRows.values()) tr.labelTv().setText(NativeTheme.t(tr.labelKey()));
            a11yRow.setTitle(NativeTheme.t("读屏与点按（无障碍）"));
            a11yRow.setDescription(
                NativeTheme.t("关（默认）") + " / "
                    + NativeTheme.t("用时自动开，空闲后自动关（要先激活 Shizuku）") + " / "
                    + NativeTheme.t("常开（较耗电）")
            );
            a11ySeg.setOptions(
                new String[] { "off", "auto", "on" },
                new String[] { NativeTheme.t("关"), NativeTheme.t("自动"), NativeTheme.t("常开") }
            );
            a11yIdleRow.setTitle(NativeTheme.t("空闲多久自动关（分钟）"));
            a11yIdleSaveBtn.setText(UiCopy.save());
            a11ySysBtn.setText(NativeTheme.t("去系统无障碍设置"));
        }

        void render(DeviceToolsStatus st, boolean keepErr) {
            if (st.isUnsupported()) { card.setVisibility(View.GONE); return; }
            card.setVisibility(View.VISIBLE);
            if (!keepErr) errBox.setVisibility(View.GONE);
            bodyBox.setVisibility(View.VISIBLE);
            masterSw.setChecked(st.on(), false);
            Map<String, Boolean> enabledByName = new LinkedHashMap<>();
            for (DeviceToolToggle tl : st.tools()) enabledByName.put(tl.name(), tl.enabled());
            for (ToolRow tr : toolRows.values()) {
                tr.toggle().setChecked(enabledByName.getOrDefault(tr.name(), true), false);
                tr.toggle().setEnabled(st.on());
                tr.root().setAlpha(st.on() ? 1f : 0.45f);
            }
            A11yStatus a = st.a11y();
            a11ySeg.setSelected(a.mode());
            a11ySeg.setEnabled(st.on());
            a11yIdleRow.setVisibility("auto".equals(a.mode()) ? View.VISIBLE : View.GONE);
            if (!a11yIdleInput.hasFocus()) a11yIdleInput.setText(String.valueOf(a.idleMinutes()));
            if (a.connected()) {
                a11yPill.setStatus("ok", NativeTheme.t("已连接"));
                a11yStateTv.setText(NativeTheme.t("无障碍服务：已连接"));
                a11yStateTv.setTextColor(theme.okColor);
            } else if ("off".equals(a.mode())) {
                a11yPill.setStatus("neutral", NativeTheme.t("已关闭"));
                a11yStateTv.setText(NativeTheme.t("无障碍服务：关"));
                a11yStateTv.setTextColor(theme.fgMuted);
            } else {
                a11yPill.setStatus("warn", NativeTheme.t("未运行"));
                a11yStateTv.setText(NativeTheme.t("无障碍服务：现在没开（用到时再开）"));
                a11yStateTv.setTextColor(theme.warnColor);
            }
            boolean showHow = !"off".equals(a.mode()) && !a.canToggle();
            a11yHowTv.setVisibility(showHow ? View.VISIBLE : View.GONE);
            if (showHow) a11yHowTv.setText(a11yManualGuideText());
        }
    }

    private DeviceSettingsHelper() {}

    static void buildToolRows(
        Context ctx,
        NativeTheme theme,
        LinearLayout devToolsBox,
        List<View> dividers,
        Map<String, ToolRow> toolRows,
        BiConsumer<String, Boolean> onToggle
    ) {
        int i = 0;
        for (Map.Entry<String, String> entry : SettingsDeviceModels.DEVICE_TOOL_LABELS.entrySet()) {
            String key = entry.getKey();
            String labelKey = entry.getValue();
            if (i++ > 0) addTrackedDivider(ctx, theme, dividers, devToolsBox);
            LinearLayout row = DeviceShizukuCard.hRow(ctx);
            row.setPadding(0, theme.dp(9), 0, theme.dp(9));
            TextView tv = DeviceShizukuCard.makeTv(ctx, theme, 13.5f, false, theme.fg);
            FormControlsKit.ToggleSwitch sw = new FormControlsKit.ToggleSwitch(ctx, theme);
            sw.setOnCheckedChange(checked -> onToggle.accept(key, checked));
            row.addView(tv, new LinearLayout.LayoutParams(0, WC, 1f));
            row.addView(sw, DeviceShizukuCard.lp(WC, WC, theme.dp(10), 0, 0, 0));
            devToolsBox.addView(row, new LinearLayout.LayoutParams(MP, WC));
            toolRows.put(key, new ToolRow(key, labelKey, row, tv, sw));
        }
    }

    static void addTrackedDivider(Context ctx, NativeTheme theme, List<View> dividers, ViewGroup parent) {
        View d = DeviceShizukuCard.makeDivider(ctx, theme);
        dividers.add(d);
        parent.addView(d, new LinearLayout.LayoutParams(MP, theme.borderPx(1f)));
    }

    static View wrapBtnBar(Context ctx, NativeTheme theme, int topPx, View... btns) {
        FlowRow bar = new FlowRow(ctx, theme.dp(8), theme.dp(8));
        bar.setPadding(0, topPx, 0, 0);
        bar.setLayoutParams(new LinearLayout.LayoutParams(MP, WC));
        for (View b : btns) bar.addView(b, new ViewGroup.LayoutParams(WC, WC));
        return bar;
    }

    static void applyDividersTheme(List<View> dividers, NativeTheme next) {
        for (View d : dividers) {
            d.setBackgroundColor(next.divider);
            ViewGroup.LayoutParams p = d.getLayoutParams();
            if (p != null) p.height = next.borderPx(1f);
        }
    }

    static String deviceToolsDescription() {
        String intro = NativeTheme.isCodex()
            ? NativeTheme.t("让 Codex 使用设备工具（通知、剪贴板、打开链接 / 日历 / 闹钟、分享文件…）") + "\n"
              + NativeTheme.t("默认关。让 Codex 测你自己做的 App、或把它生成的文件发到别的应用时再打开；开着时每轮对话会多带一两千 token 的工具说明。")
            : NativeTheme.t("让 Antigravity 使用设备工具（通知、剪贴板、打开链接 / 日历 / 闹钟、分享文件…）") + "\n"
              + NativeTheme.t("默认关。让 Antigravity 测你自己做的 App、或把它生成的文件发到别的应用时再打开；开着时每轮对话会多带一两千 token 的工具说明。");
        return intro + "\n"
            + NativeTheme.t("调用时和其他工具一样，按你选的权限模式确认。会打开别的应用的只是预填，保存、发送、拨出都由你在那个应用里点。");
    }

    static String notifyWarningText(NotifyStatus st) {
        if (st.hasSystemDisabledWarning()) return NativeTheme.t("系统设置里关掉了本应用的通知，上面的开关不起作用。");
        if (st.hasChannelWarning()) return NativeTheme.t("系统设置里关掉了其中一类通知（「等你确认」或「任务完成」）。");
        return "";
    }

    static String a11yManualGuideText() {
        if (NativeTheme.isCodex()) {
            return NativeTheme.t("还没激活 Shizuku，应用没法自己开关无障碍：去系统无障碍设置里手动打开 Codnexture。安卓 13 起，侧载的应用要先在 应用信息 → 右上角菜单 → 允许受限设置。");
        }
        return NativeTheme.t("还没激活 Shizuku，应用没法自己开关无障碍：去系统无障碍设置里手动打开 HachiNeo。安卓 13 起，侧载的应用要先在 应用信息 → 右上角菜单 → 允许受限设置。");
    }

    static int clampIdleMinutes(CharSequence rawText) {
        String raw = rawText == null ? "" : rawText.toString().trim();
        int val = SettingsDeviceModels.A11Y_IDLE_DEFAULT;
        try { if (!raw.isEmpty()) val = Integer.parseInt(raw); }
        catch (NumberFormatException ignored) { /* 非数字输入回退默认 10 分钟 */ }
        return Math.max(SettingsDeviceModels.A11Y_IDLE_MIN, Math.min(SettingsDeviceModels.A11Y_IDLE_MAX, val));
    }

    static ExecutorService daemonIo(String name) {
        return Executors.newSingleThreadExecutor(r -> {
            Thread th = new Thread(r, name);
            th.setDaemon(true);
            return th;
        });
    }
}
