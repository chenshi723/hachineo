package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.SettingsDeviceModels;
import ha.chi.neo.ui.net.SettingsCoreClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.IntSupplier;

/** 「敏感操作再确认」连点 7 次解锁的隐藏「无守卫放行」开关控制器（含风险二次确认、安全模式联动与跨重启持久化回显）。 */
public final class NoGuardUnlockHelper {
    public static final int UNLOCK_TAPS = 7;
    public static final long UNLOCK_WINDOW_MS = 2500L;
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    /** 纯 JVM 可测的 7 次连点时间窗状态机。 */
    public static final class TapWindow {
        private int count;
        private long lastTapMs;

        public int tap(long nowMs) {
            if (lastTapMs == 0L || nowMs < lastTapMs || nowMs - lastTapMs > UNLOCK_WINDOW_MS) count = 1;
            else count++;
            lastTapMs = nowMs;
            return Math.max(0, UNLOCK_TAPS - count);
        }

        public void reset() { count = 0; lastTapMs = 0L; }
    }

    private final Context viewCtx, appCtx;
    private final SettingsHost host;
    private final Handler mainHandler;
    private final BooleanSupplier isSafeMode, isDestroyed;
    private final IntSupplier activeVisit;
    private final Function<Runnable, Boolean> submitIo;
    private final LinearLayout guardGroup, noGuardWrap;
    private final FormControlsKit.SettingRow guardRow, noGuardRow;
    private final FormControlsKit.ToggleSwitch noGuardSwitch;
    private final GradientDrawable noGuardBg = new GradientDrawable();
    private final TapWindow tapWindow = new TapWindow();
    private final AtomicInteger seq = new AtomicInteger(0), inFlight = new AtomicInteger(0);
    private NativeTheme theme;
    private boolean unlocked, noGuard;
    private FormControlsKit.GoldenDialog confirmDialog;

    NoGuardUnlockHelper(
        Context viewCtx, Context appCtx, NativeTheme theme, SettingsHost host,
        BooleanSupplier isSafeMode, BooleanSupplier isDestroyed,
        IntSupplier activeVisit, Function<Runnable, Boolean> submitIo, Handler mainHandler
    ) {
        this.viewCtx = viewCtx; this.appCtx = appCtx; this.theme = theme; this.host = host;
        this.isSafeMode = isSafeMode; this.isDestroyed = isDestroyed; this.activeVisit = activeVisit;
        this.submitIo = submitIo; this.mainHandler = mainHandler;

        guardGroup = new LinearLayout(viewCtx);
        guardGroup.setOrientation(LinearLayout.VERTICAL);
        guardGroup.setClipChildren(false);
        guardGroup.setClipToPadding(false);
        guardRow = new FormControlsKit.SettingRow(viewCtx, theme, "", "", null);
        guardRow.setClickable(true);
        guardRow.setOnClickListener(v -> onGuardRowTapped());
        guardGroup.addView(guardRow, new LinearLayout.LayoutParams(MP, WC));

        noGuardSwitch = new FormControlsKit.ToggleSwitch(viewCtx, theme);
        noGuardSwitch.setOnCheckedChange(this::onSwitchToggled);
        noGuardRow = new FormControlsKit.SettingRow(viewCtx, theme, "", "", noGuardSwitch);
        noGuardWrap = new LinearLayout(viewCtx);
        noGuardWrap.setOrientation(LinearLayout.VERTICAL);
        noGuardWrap.setBackground(noGuardBg);
        noGuardWrap.addView(noGuardRow, new LinearLayout.LayoutParams(MP, WC));
        noGuardWrap.setVisibility(View.GONE);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(MP, WC);
        wlp.bottomMargin = theme.dp(10);
        guardGroup.addView(noGuardWrap, wlp);
    }

    View blockView() { return guardGroup; }
    int currentSeq() { return seq.get(); }

    void refreshTexts() {
        guardRow.setTitle(NativeTheme.t("敏感操作再确认"));
        guardRow.setDescription(NativeTheme.t("读取凭据（.env / SSH / API Key）、读屏点按、读剪贴板或外部分享时强制弹窗确认（「全部放行」下亦生效），防范提示词注入。"));
        noGuardRow.setTitle(NativeTheme.t("无守卫放行"));
        noGuardRow.setDescription(NativeTheme.t("仅在「全部放行」模式下生效：开启后跳过全部二次确认（含危险命令、敏感文件、操控手机 / DroidHand 与剪贴板），重启应用后保持不变，开启安全模式会自动关闭。"));
    }

    void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next;
        guardRow.applyTheme(next);
        noGuardRow.applyTheme(next);
        noGuardSwitch.applyTheme(next);
        styleNoGuardBox();
    }

    void applyRemote(boolean remoteNoGuard, boolean safeOn, int capturedSeq) {
        if (inFlight.get() > 0 || capturedSeq != seq.get()) return;
        noGuard = !safeOn && remoteNoGuard;
        if (noGuard) unlocked = true;
        if (noGuardSwitch.isChecked() != noGuard) noGuardSwitch.setChecked(noGuard, false);
        syncVisibilityAndStyle();
    }

    void onSafeModeChanged(boolean safeOn) {
        if (!safeOn) return;
        noGuard = false;
        if (noGuardSwitch.isChecked()) noGuardSwitch.setChecked(false, false);
        syncVisibilityAndStyle();
    }

    void onLeave() {
        dismissDialog();
        tapWindow.reset();
        if (!noGuard) { unlocked = false; syncVisibilityAndStyle(); }
    }

    boolean onBackPressed() {
        if (confirmDialog != null && confirmDialog.isShowing()) { confirmDialog.dismiss(); return true; }
        return false;
    }

    void destroy() { dismissDialog(); }

    private void onGuardRowTapped() {
        if (isDestroyed.getAsBoolean() || unlocked || noGuard) return;
        int rem = tapWindow.tap(SystemClock.uptimeMillis());
        if (rem == 0) {
            unlocked = true;
            syncVisibilityAndStyle();
            toastIfVisible(activeVisit.getAsInt(), NativeTheme.t("已显示「无守卫放行」开关"));
        } else if (rem <= 2) {
            toastIfVisible(activeVisit.getAsInt(), NativeTheme.f("再点 {0} 次显示隐藏开关", rem));
        }
    }

    private void onSwitchToggled(boolean wantOn) {
        if (isDestroyed.getAsBoolean()) return;
        if (wantOn) {
            noGuardSwitch.setChecked(false, false);
            if (isSafeMode.getAsBoolean()) {
                toastIfVisible(activeVisit.getAsInt(), NativeTheme.t("安全模式已开启，请先关闭安全模式"));
                return;
            }
            showConfirmDialog();
        } else {
            sendToggle(false);
        }
    }

    private void showConfirmDialog() {
        dismissDialog();
        FormControlsKit.GoldenDialog dlg = FormControlsKit.GoldenDialog.compact(viewCtx, theme, NativeTheme.t("开启「无守卫放行」？"));
        confirmDialog = dlg;
        TextView msg = new TextView(viewCtx);
        msg.setIncludeFontPadding(false);
        msg.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(14f));
        msg.setTypeface(theme.uiTypeface);
        msg.setTextColor(theme.fgSub);
        msg.setLineSpacing(theme.dpF(3f), 1f);
        msg.setText(NativeTheme.t("开启后，在「全部放行」模式下将跳过全部二次确认（包括危险命令、敏感文件、操控手机 / DroidHand 与剪贴板），仅保留 AI 主动向你提问。该开关在重启应用后依然保持开启，直到你手动关闭或开启安全模式。仅建议在你完全信任当前任务时使用。"));
        dlg.body().addView(msg, new LinearLayout.LayoutParams(MP, WC));
        dlg.addFooterButton(UiCopy.cancel(), "ghost", dlg::dismiss);
        dlg.addFooterButton(NativeTheme.t("确认开启"), "danger", () -> { dlg.dismiss(); sendToggle(true); });
        dlg.setOnDismiss(() -> { if (confirmDialog == dlg) confirmDialog = null; });
        dlg.show();
    }

    private void sendToggle(boolean on) {
        int my = seq.incrementAndGet(), visit = activeVisit.getAsInt();
        inFlight.incrementAndGet();
        noGuardSwitch.setEnabled(false);
        if (!submitIo.apply(() -> {
            SettingsCoreClient.NoGuardResult res = SettingsCoreClient.setNoGuard(appCtx, on);
            mainHandler.post(() -> {
                if (isDestroyed.getAsBoolean()) return;
                inFlight.decrementAndGet();
                if (my == seq.get()) noGuardSwitch.setEnabled(true);
                if (my != seq.get()) return;
                if (!res.ok()) {
                    noGuardSwitch.setChecked(noGuard, false);
                    syncVisibilityAndStyle();
                    toastIfVisible(visit, res.error().isEmpty() ? UiCopy.saveFailed() : res.error());
                    return;
                }
                noGuard = res.noGuard();
                if (noGuard) unlocked = true;
                noGuardSwitch.setChecked(noGuard, false);
                syncVisibilityAndStyle();
                host.onDataMutated("/api/guard/bypass-all");
                toastIfVisible(visit, noGuard
                    ? NativeTheme.t("已开启「无守卫放行」（仅在「全部放行」模式下生效）")
                    : NativeTheme.t("已关闭「无守卫放行」"));
            });
        })) {
            inFlight.decrementAndGet();
            noGuardSwitch.setEnabled(true);
        }
    }

    private void syncVisibilityAndStyle() {
        noGuardWrap.setVisibility((unlocked || noGuard) ? View.VISIBLE : View.GONE);
        styleNoGuardBox();
    }

    private void styleNoGuardBox() {
        if (theme == null) return;
        noGuardWrap.setPadding(theme.dp(10), 0, theme.dp(10), 0);
        noGuardBg.setCornerRadius(theme.dpF(10f));
        if (noGuard) {
            noGuardBg.setColor(ThemeTokens.withAlpha(theme.errColor, theme.dark ? 0x26 : 0x16));
            noGuardBg.setStroke(theme.borderPx(1f), theme.errColor);
        } else {
            noGuardBg.setColor(ThemeTokens.withAlpha(theme.fgMuted, theme.dark ? 0x14 : 0x0C));
            noGuardBg.setStroke(theme.borderPx(1f), theme.border);
        }
    }

    static SettingsDeviceModels.CoreSettings withPermissionMode(SettingsDeviceModels.CoreSettings s, String perm) {
        return new SettingsDeviceModels.CoreSettings(s.model(), perm, s.guard(), s.addDirs(), s.effort(), s.autoCompactWindow(),
            s.provider(), s.memGuard(), s.autoCleanEnabled(), s.autoCleanEvery(), s.maxParallel(), s.maxParallelCap(),
            s.idleCompaction(), s.titleModel(), s.hiddenProviders(), s.remoteNotices(), s.ghProxy(), s.safeMode(), s.workspace());
    }

    static String clampSafePerm(String mode, boolean safe) {
        String m = (mode == null || mode.isEmpty()) ? "default" : mode;
        return (safe && ("bypassPermissions".equals(m) || "auto".equals(m) || "acceptEdits".equals(m))) ? "default" : m;
    }

    static FormControlsKit.GoldenDialog showBypassDangerConfirm(Context ctx, NativeTheme t, Runnable onConfirm, Runnable onDismiss) {
        FormControlsKit.GoldenDialog dlg = FormControlsKit.GoldenDialog.compact(ctx, t, NativeTheme.t("切到「全部放行」？"));
        TextView msg = new TextView(ctx);
        msg.setIncludeFontPadding(false);
        msg.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(14f));
        msg.setTypeface(t.uiTypeface);
        msg.setTextColor(t.fgSub);
        msg.setLineSpacing(t.dpF(3f), 1f);
        msg.setText(NativeTheme.isCodex()
            ? NativeTheme.t("切到「全部放行」？\n\nCodex 常规操作将不再询问，可直接改写、删除文件，运行命令与访问网络（敏感红线操作仍会弹窗确认）。只在你信任当前任务、且出了事能承受的时候用。")
            : NativeTheme.t("切到「全部放行」？\n\nAntigravity 常规操作将不再询问，可直接改写、删除文件，运行命令与访问网络（敏感红线操作仍会弹窗确认）。只在你信任当前任务、且出了事能承受的时候用。"));
        dlg.body().addView(msg, new LinearLayout.LayoutParams(MP, WC));
        dlg.addFooterButton(UiCopy.cancel(), "ghost", dlg::dismiss);
        dlg.addFooterButton(NativeTheme.t("全部放行"), "danger", () -> { dlg.dismiss(); onConfirm.run(); });
        dlg.setOnDismiss(onDismiss);
        dlg.show();
        return dlg;
    }

    private void dismissDialog() {
        if (confirmDialog != null && confirmDialog.isShowing()) confirmDialog.dismiss();
        confirmDialog = null;
    }

    private void toastIfVisible(int visit, String msg) {
        if (!isDestroyed.getAsBoolean() && host.isCatVisible("claude", visit) && msg != null && !msg.isEmpty()) host.toast(msg);
    }
}
