package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;

import ha.chi.neo.ui.model.SettingsDeviceModels;
import ha.chi.neo.ui.net.SettingsCoreClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.Map;

/** 「后台与并行」页的 cc-mem 内存管家区块（开关、白名单编辑、查看内存与立即清理）。 */
final class RunSettingsMemHelper {
    interface Host {
        int activeVisit();
        boolean isDestroyed();
        void showConfirm(String title, String bodyText, String okLabel, Runnable onOk, Runnable onCancel);
        void saveMemGuard(Map<String, Object> memPatch, Runnable onOk, Runnable onRevert);
        void toastIfVisible(int visit, String msg);
        boolean submitMem(Runnable task);
    }

    private final Context appCtx;
    private final Host memHost;
    private final Handler mainHandler;
    private final FormControlsKit.SettingBlock memBlock;
    private final FormControlsKit.ToggleSwitch memSwitch;
    private final EditText memWlInput;
    private final GradientDrawable memWlBg = new GradientDrawable();
    private final TextView memSaveBtn, memStatusBtn, memClearBtn, memResultView;
    private NativeTheme theme;
    private boolean memWlFocused, memStatusBusy, memClearing;
    private String memResultKind = "";

    RunSettingsMemHelper(Context ctx, Context appCtx, NativeTheme theme, Handler mainHandler, Host memHost) {
        this.appCtx = appCtx;
        this.theme = theme;
        this.mainHandler = mainHandler;
        this.memHost = memHost;

        memBlock = new FormControlsKit.SettingBlock(ctx, theme, "", "");
        memBlock.headerRow().setClampDescription(true);
        memSwitch = new FormControlsKit.ToggleSwitch(ctx, theme);
        memSwitch.setOnCheckedChange(this::onMemToggleChanged);
        memBlock.headerRow().setControl(memSwitch);

        memWlInput = new EditText(ctx);
        memWlInput.setIncludeFontPadding(false);
        memWlInput.setGravity(Gravity.TOP | Gravity.START);
        memWlInput.setMinLines(3);
        memWlInput.setMaxLines(6);
        memWlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        memWlInput.setBackground(memWlBg);
        memWlInput.setOnFocusChangeListener((v, f) -> {
            memWlFocused = f;
            RunSettingsHelper.styleInputBg(this.theme, memWlBg, f);
        });
        memBlock.addBodyView(RunSettingsHelper.withMargins(memWlInput, 0, theme.dp(4), 0, 0));

        memSaveBtn = RunSettingsHelper.smBtn(ctx, theme, "ghost", this::onSaveWhitelist);
        memStatusBtn = RunSettingsHelper.smBtn(ctx, theme, "ghost", this::onQueryMemStatus);
        memClearBtn = RunSettingsHelper.smBtn(ctx, theme, "primary", this::onClearMem);
        memBlock.addBodyView(RunSettingsHelper.btnBar(ctx, theme.dp(10), theme.dp(8), memSaveBtn, memStatusBtn, memClearBtn));

        memResultView = RunSettingsHelper.makeTv(ctx, theme, 12.5f, false, theme.fgSub);
        memResultView.setVisibility(View.GONE);
        memResultView.setLineSpacing(theme.dpF(2f), 1f);
        memBlock.addBodyView(RunSettingsHelper.withMargins(memResultView, 0, theme.dp(8), 0, 0));
    }

    FormControlsKit.SettingBlock view() { return memBlock; }

    void onEnter() {
        if ((!memStatusBusy && "stat_busy".equals(memResultKind)) || (!memClearing && "clear_busy".equals(memResultKind))) {
            setMemResult("", "");
        }
    }

    void applyTheme(NativeTheme next) {
        theme = next;
        memBlock.applyTheme(next);
        memSwitch.applyTheme(next);
        RunSettingsHelper.styleEditText(memWlInput, next, memWlBg, memWlFocused);
        PageShellKit.StyledButton.styleButton(memSaveBtn, next, "ghost", true);
        PageShellKit.StyledButton.styleButton(memStatusBtn, next, "ghost", true);
        PageShellKit.StyledButton.styleButton(memClearBtn, next, "primary", true);
        RunSettingsHelper.styleTv(memResultView, next, 12.5f, false, RunSettingsHelper.resultColor(next, memResultKind));
        memBlock.headerRow().setDescription(RunSettingsHelper.memDescriptionSpanned(next));
    }

    void refreshTexts() {
        memBlock.headerRow().setTitle(NativeTheme.t("内存管家"));
        memBlock.headerRow().setDescription(RunSettingsHelper.memDescriptionSpanned(theme));
        memWlInput.setHint(NativeTheme.t("白名单：每行一个包名，例如 com.tencent.mm"));
        memSaveBtn.setText(NativeTheme.t("保存白名单"));
        memStatusBtn.setText(NativeTheme.t("查看内存"));
        memClearBtn.setText(NativeTheme.t("立即清理"));
    }

    void bind(SettingsDeviceModels.MemGuardConfig mg) {
        memSwitch.setChecked(mg.enabled(), false);
        if (!memWlInput.hasFocus()) memWlInput.setText(String.join("\n", mg.whitelist()));
    }

    void setMemResult(String kind, String text) {
        memResultKind = kind == null ? "" : kind;
        memResultView.setText(text == null ? "" : text);
        memResultView.setVisibility(text == null || text.isEmpty() ? View.GONE : View.VISIBLE);
        RunSettingsHelper.styleTv(memResultView, theme, 12.5f, false, RunSettingsHelper.resultColor(theme, memResultKind));
    }

    private void onMemToggleChanged(boolean on) {
        if (on) {
            memSwitch.setChecked(false, false);
            memHost.showConfirm(
                NativeTheme.t("内存管家"),
                NativeTheme.t("开启内存管家？\n\n开启后，清理时会停掉白名单以外的后台应用：它们要等你再打开、或被系统重新唤起才会恢复，这段时间可能收不到它们的消息。要一直收消息的应用（比如聊天软件）请加进白名单。"),
                UiCopy.confirm(),
                () -> {
                    memSwitch.setChecked(true, false);
                    memHost.saveMemGuard(Map.of("enabled", true), () -> setMemResult("ok", NativeTheme.t("✓ 已开启")), () -> memSwitch.setChecked(false, false));
                },
                () -> memSwitch.setChecked(false, false));
            return;
        }
        memHost.saveMemGuard(Map.of("enabled", false), () -> setMemResult("ok", NativeTheme.t("✓ 已关闭")), () -> memSwitch.setChecked(true, false));
    }

    private void onSaveWhitelist() {
        SettingsDeviceModels.WhitelistValidation v = SettingsDeviceModels.parseAndValidateWhitelist(
            memWlInput.getText() == null ? "" : memWlInput.getText().toString());
        if (!v.ok()) {
            setMemResult("err", NativeTheme.f("不是合法的包名：{0}", String.join(NativeTheme.t("、"), v.invalid())));
            return;
        }
        memWlInput.clearFocus();
        memHost.saveMemGuard(Map.of("whitelist", v.valid()), () -> setMemResult("ok", NativeTheme.f("✓ 白名单已保存（{0} 个）", v.valid().size())), null);
    }

    private void onQueryMemStatus() {
        if (memStatusBusy) return;
        memStatusBusy = true;
        memStatusBtn.setEnabled(false);
        setMemResult("stat_busy", NativeTheme.t("正在统计…"));
        if (!memHost.submitMem(() -> {
            SettingsCoreClient.MemStatusResult res = SettingsCoreClient.fetchMemStatus(appCtx);
            mainHandler.post(() -> {
                if (memHost.isDestroyed()) return;
                memStatusBusy = false;
                memStatusBtn.setEnabled(true);
                if (!res.ok() || res.status() == null) {
                    setMemResult("err", "✗ " + (res.error().isEmpty() ? UiCopy.failed() : res.error()));
                    return;
                }
                setMemResult("ok", RunSettingsHelper.formatMemStatus(res.status()));
            });
        })) {
            memStatusBusy = false;
            memStatusBtn.setEnabled(true);
        }
    }

    private void onClearMem() {
        if (!memSwitch.isChecked()) {
            setMemResult("err", NativeTheme.t("先打开上面的开关"));
            return;
        }
        if (memClearing) return;
        memClearing = true;
        memClearBtn.setEnabled(false);
        int visit = memHost.activeVisit();
        setMemResult("clear_busy", NativeTheme.t("正在清理…"));
        if (!memHost.submitMem(() -> {
            SettingsCoreClient.MemClearOutcome out = SettingsCoreClient.clearMem(appCtx);
            mainHandler.post(() -> {
                if (memHost.isDestroyed()) return;
                memClearing = false;
                memClearBtn.setEnabled(true);
                if (!out.ok() || out.result() == null) {
                    String err = out.error().isEmpty() ? UiCopy.failed() : out.error();
                    setMemResult("err", "✗ " + err);
                    memHost.toastIfVisible(visit, err);
                    return;
                }
                SettingsDeviceModels.MemClearResult r = out.result();
                String text = RunSettingsHelper.formatMemClear(r);
                setMemResult(r.failed().isEmpty() ? "ok" : "err", text);
                memHost.toastIfVisible(visit, text);
            });
        })) {
            memClearing = false;
            memClearBtn.setEnabled(true);
        }
    }
}
