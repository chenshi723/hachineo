package ha.chi.neo.ui.settings;

import android.content.Context;
import android.content.res.ColorStateList;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SurfaceToneAdjuster;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.List;

/**
 * 「设置 → 通用 → 外观」底色微调区块（明暗滑块 / 冷暖滑块 / 侧栏层级 / 恢复预设）。
 */
final class GeneralSurfaceTuneHelper {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private final Context appCtx;
    private final SettingsHost host;
    private final FormControlsKit.SettingBlock block;
    private final TextView resetBtn;
    private final LinearLayout bodyBox;
    private final TextView lightLabelTv, lightValTv, lightHintL, lightHintR;
    private final TextView warmLabelTv, warmValTv, warmHintL, warmHintR;
    private final TextView layerLabelTv;
    private final SeekBar lightSeek, warmSeek;
    private final FormControlsKit.SegmentedBar layerSeg;

    private NativeTheme theme;
    private boolean syncing;
    private boolean draggingLight;
    private boolean draggingWarm;
    private boolean framePending;
    private final Runnable frameApply;

    GeneralSurfaceTuneHelper(Context ctx, Context appCtx, NativeTheme initTheme, SettingsHost host, PageShellKit.CardList card) {
        this.appCtx = appCtx;
        this.host = host;
        this.theme = initTheme;
        this.frameApply = () -> {
            framePending = false;
            this.host.onThemePreferenceChanged();
        };

        resetBtn = PageShellKit.StyledButton.makeButton(ctx, initTheme, "", "ghost", true, () -> {
            SurfaceToneAdjuster.resetMode(appCtx, theme.dark);
            flushApply();
            syncFromPrefs();
        });
        block = new FormControlsKit.SettingBlock(ctx, initTheme, "", null);
        block.headerRow().setControl(resetBtn);
        block.headerRow().setCompactControl(true);

        bodyBox = new LinearLayout(ctx);
        bodyBox.setOrientation(LinearLayout.VERTICAL);
        bodyBox.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {}
            @Override public void onViewDetachedFromWindow(View v) {
                bodyBox.removeCallbacks(frameApply);
                framePending = false;
            }
        });

        lightLabelTv = makeTv(ctx, initTheme, 13.5f);
        lightValTv = makeTv(ctx, initTheme, 12.5f);
        addRow(ctx, bodyBox, lightLabelTv, lightValTv, 0);
        lightSeek = makeSeekBar(ctx, initTheme, SurfaceToneAdjuster.LIGHT_SEEK_MAX);
        bodyBox.addView(lightSeek, seekLp(initTheme));
        lightHintL = makeTv(ctx, initTheme, 11.5f);
        lightHintR = makeTv(ctx, initTheme, 11.5f);
        addRow(ctx, bodyBox, lightHintL, lightHintR, 0);

        warmLabelTv = makeTv(ctx, initTheme, 13.5f);
        warmValTv = makeTv(ctx, initTheme, 12.5f);
        addRow(ctx, bodyBox, warmLabelTv, warmValTv, initTheme.dp(10));
        warmSeek = makeSeekBar(ctx, initTheme, SurfaceToneAdjuster.WARM_SEEK_MAX);
        bodyBox.addView(warmSeek, seekLp(initTheme));
        warmHintL = makeTv(ctx, initTheme, 11.5f);
        warmHintR = makeTv(ctx, initTheme, 11.5f);
        addRow(ctx, bodyBox, warmHintL, warmHintR, 0);

        layerLabelTv = makeTv(ctx, initTheme, 13.5f);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(MP, WC);
        llp.topMargin = initTheme.dp(12);
        llp.bottomMargin = initTheme.dp(6);
        bodyBox.addView(layerLabelTv, llp);

        layerSeg = new FormControlsKit.SegmentedBar(ctx, initTheme);
        layerSeg.setOnSelect(layer -> {
            SurfaceToneAdjuster.saveLayer(appCtx, layer);
            flushApply();
            syncFromPrefs();
        });
        bodyBox.addView(layerSeg, new LinearLayout.LayoutParams(MP, WC));

        block.addBodyView(bodyBox);
        card.addRow(block);

        bindSeekBars();
    }

    void syncLabels() {
        GeneralSettingsHelper.setRowCopy(block.headerRow(), "底色微调",
            "微调当前深浅模式的底色明暗、冷暖与侧栏分层，适配不同屏幕观感");
        resetBtn.setText(NativeTheme.t("恢复预设"));
        lightLabelTv.setText(NativeTheme.t("底色明暗"));
        lightHintL.setText(NativeTheme.t("压暗去刺眼"));
        lightHintR.setText(NativeTheme.t("提亮更通透"));
        warmLabelTv.setText(NativeTheme.t("底色冷暖"));
        warmHintL.setText(NativeTheme.t("偏冷玉"));
        warmHintR.setText(NativeTheme.t("偏暖纸"));
        layerLabelTv.setText(NativeTheme.t("侧栏层级"));
        layerSeg.setOptions(List.of(
            new FormControlsKit.SegmentedBar.Option(SurfaceToneAdjuster.LAYER_DARKER, NativeTheme.t("侧栏微深")),
            new FormControlsKit.SegmentedBar.Option(SurfaceToneAdjuster.LAYER_FLAT, NativeTheme.t("一体同底")),
            new FormControlsKit.SegmentedBar.Option(SurfaceToneAdjuster.LAYER_RECESSED, NativeTheme.t("对话微沉"))
        ));
        syncFromPrefs();
    }

    void syncFromPrefs() {
        SurfaceToneAdjuster.ToneConfig cfg = SurfaceToneAdjuster.read(appCtx, theme.dark);
        syncing = true;
        if (!draggingLight) lightSeek.setProgress(SurfaceToneAdjuster.lightStepsToProgress(cfg.lightSteps()));
        if (!draggingWarm) warmSeek.setProgress(SurfaceToneAdjuster.warmToProgress(cfg.warm()));
        syncing = false;
        lightValTv.setText(SurfaceToneAdjuster.formatLightLabel(cfg.lightSteps()));
        warmValTv.setText(SurfaceToneAdjuster.formatWarmLabel(cfg.warm()));
        layerSeg.setSelected(cfg.layer());
        styleReadoutsAndReset(cfg);
    }

    void applyTheme(NativeTheme nextTheme) {
        if (nextTheme == null) return;
        theme = nextTheme;
        block.applyTheme(theme);
        PageShellKit.StyledButton.styleButton(resetBtn, theme, "ghost", true);
        layerSeg.applyTheme(theme);

        styleText(lightLabelTv, theme.fg, false);
        styleText(warmLabelTv, theme.fg, false);
        styleText(layerLabelTv, theme.fg, false);
        styleText(lightHintL, theme.fgMuted, false);
        styleText(lightHintR, theme.fgMuted, false);
        styleText(warmHintL, theme.fgMuted, false);
        styleText(warmHintR, theme.fgMuted, false);
        tintSeekBar(lightSeek, theme);
        tintSeekBar(warmSeek, theme);
        syncFromPrefs();
    }

    private void bindSeekBars() {
        lightSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (!fromUser || syncing) return;
                int steps = SurfaceToneAdjuster.progressToLightSteps(progress);
                lightValTv.setText(SurfaceToneAdjuster.formatLightLabel(steps));
                SurfaceToneAdjuster.saveLightSteps(appCtx, theme.dark, steps);
                scheduleApply();
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { draggingLight = true; }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                draggingLight = false;
                flushApply();
            }
        });

        warmSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (!fromUser || syncing) return;
                int warm = SurfaceToneAdjuster.progressToWarm(progress);
                warmValTv.setText(SurfaceToneAdjuster.formatWarmLabel(warm));
                SurfaceToneAdjuster.saveWarm(appCtx, theme.dark, warm);
                scheduleApply();
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { draggingWarm = true; }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                draggingWarm = false;
                flushApply();
            }
        });
    }

    private void styleReadoutsAndReset(SurfaceToneAdjuster.ToneConfig cfg) {
        styleText(lightValTv, cfg.lightSteps() != 0 ? theme.accent : theme.fgSub, true);
        styleText(warmValTv, cfg.warm() != 0 ? theme.accent : theme.fgSub, true);
        boolean modified = !cfg.isDefault();
        resetBtn.setEnabled(modified);
        resetBtn.setAlpha(modified ? 1f : 0.45f);
    }

    private void scheduleApply() {
        if (framePending) return;
        framePending = true;
        bodyBox.postOnAnimation(frameApply);
    }

    private void flushApply() {
        bodyBox.removeCallbacks(frameApply);
        framePending = false;
        host.onThemePreferenceChanged();
    }

    private static void addRow(Context ctx, LinearLayout parent, TextView left, TextView right, int topMargin) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(left, new LinearLayout.LayoutParams(0, WC, 1f));
        row.addView(right, new LinearLayout.LayoutParams(WC, WC));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MP, WC);
        lp.topMargin = topMargin;
        parent.addView(row, lp);
    }

    private static SeekBar makeSeekBar(Context ctx, NativeTheme t, int max) {
        SeekBar sb = new SeekBar(ctx);
        sb.setMax(max);
        sb.setSplitTrack(false);
        sb.setPadding(t.dp(8), t.dp(4), t.dp(8), t.dp(4));
        return sb;
    }

    private static LinearLayout.LayoutParams seekLp(NativeTheme t) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MP, WC);
        lp.topMargin = t.dp(2);
        return lp;
    }

    private static void tintSeekBar(SeekBar sb, NativeTheme t) {
        sb.setProgressTintList(ColorStateList.valueOf(t.accent));
        sb.setThumbTintList(ColorStateList.valueOf(t.accent));
        sb.setProgressBackgroundTintList(ColorStateList.valueOf(ThemeTokens.withAlpha(t.fg, 0x38)));
    }

    private static TextView makeTv(Context ctx, NativeTheme t, float sp) {
        TextView tv = new TextView(ctx);
        tv.setIncludeFontPadding(false);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        return tv;
    }

    private void styleText(TextView tv, int color, boolean bold) {
        tv.setTextColor(color);
        tv.setTypeface(bold ? theme.uiBoldTypeface : theme.uiTypeface);
    }
}
