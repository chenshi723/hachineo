package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.SkinVisuals;
import ha.chi.neo.ui.theme.SurfaceToneAdjuster;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeTokens;

import java.util.ArrayList;
import java.util.List;

/**
 * 原生外观弹窗「底色微调」区块（明暗滑块 / 冷暖滑块 / 侧栏层级 / 恢复预设，严格单向被 NativeThemeDialog 调用）。
 */
final class NativeThemeToneHelper {
    private static final String[][] LAYER_OPTIONS = {
        { SurfaceToneAdjuster.LAYER_DARKER, "侧栏微深" },
        { SurfaceToneAdjuster.LAYER_FLAT, "一体同底" },
        { SurfaceToneAdjuster.LAYER_RECESSED, "对话微沉" }
    };

    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private NativeThemeToneHelper() {}

    static final class Section {
        private final Activity act;
        private final Runnable onChanged;
        private final TextView titleTv;
        private final TextView resetBtn;
        private final GradientDrawable boxBg;
        private final TextView lightLabelTv;
        private final TextView lightValTv;
        private final SeekBar lightSeek;
        private final TextView lightHintL;
        private final TextView lightHintR;
        private final TextView warmLabelTv;
        private final TextView warmValTv;
        private final SeekBar warmSeek;
        private final TextView warmHintL;
        private final TextView warmHintR;
        private final TextView layerLabelTv;
        private final LinearLayout layerTrack;
        private final GradientDrawable layerTrackBg;
        private final List<LayerBtn> layerBtns;

        private boolean currentDark;
        private boolean syncing;
        private boolean draggingLight;
        private boolean draggingWarm;
        private boolean framePending;
        private final Runnable frameApply;

        private Section(
            Activity act, Runnable onChanged,
            TextView titleTv, TextView resetBtn, GradientDrawable boxBg,
            TextView lightLabelTv, TextView lightValTv, SeekBar lightSeek, TextView lightHintL, TextView lightHintR,
            TextView warmLabelTv, TextView warmValTv, SeekBar warmSeek, TextView warmHintL, TextView warmHintR,
            TextView layerLabelTv, LinearLayout layerTrack, GradientDrawable layerTrackBg, List<LayerBtn> layerBtns,
            LinearLayout container
        ) {
            this.act = act;
            this.onChanged = onChanged;
            this.frameApply = () -> {
                framePending = false;
                this.onChanged.run();
            };
            this.titleTv = titleTv;
            this.resetBtn = resetBtn;
            this.boxBg = boxBg;
            this.lightLabelTv = lightLabelTv;
            this.lightValTv = lightValTv;
            this.lightSeek = lightSeek;
            this.lightHintL = lightHintL;
            this.lightHintR = lightHintR;
            this.warmLabelTv = warmLabelTv;
            this.warmValTv = warmValTv;
            this.warmSeek = warmSeek;
            this.warmHintL = warmHintL;
            this.warmHintR = warmHintR;
            this.layerLabelTv = layerLabelTv;
            this.layerTrack = layerTrack;
            this.layerTrackBg = layerTrackBg;
            this.layerBtns = layerBtns;

            container.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) {}
                @Override public void onViewDetachedFromWindow(View v) {
                    container.removeCallbacks(frameApply);
                    framePending = false;
                }
            });

            lightSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                    if (!fromUser || syncing) return;
                    int steps = SurfaceToneAdjuster.progressToLightSteps(progress);
                    lightValTv.setText(SurfaceToneAdjuster.formatLightLabel(steps));
                    SurfaceToneAdjuster.saveLightSteps(act, currentDark, steps);
                    scheduleApply(container);
                }
                @Override public void onStartTrackingTouch(SeekBar sb) { draggingLight = true; }
                @Override public void onStopTrackingTouch(SeekBar sb) {
                    draggingLight = false;
                    flushApply(container);
                }
            });

            warmSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                    if (!fromUser || syncing) return;
                    int warm = SurfaceToneAdjuster.progressToWarm(progress);
                    warmValTv.setText(SurfaceToneAdjuster.formatWarmLabel(warm));
                    SurfaceToneAdjuster.saveWarm(act, currentDark, warm);
                    scheduleApply(container);
                }
                @Override public void onStartTrackingTouch(SeekBar sb) { draggingWarm = true; }
                @Override public void onStopTrackingTouch(SeekBar sb) {
                    draggingWarm = false;
                    flushApply(container);
                }
            });

            resetBtn.setOnClickListener(v -> {
                SurfaceToneAdjuster.resetMode(act, currentDark);
                flushApply(container);
            });

            for (LayerBtn b : layerBtns) {
                b.btn().setOnClickListener(v -> {
                    SurfaceToneAdjuster.saveLayer(act, b.key());
                    flushApply(container);
                });
            }
        }

        private void scheduleApply(View host) {
            if (framePending) return;
            framePending = true;
            host.postOnAnimation(frameApply);
        }

        private void flushApply(View host) {
            host.removeCallbacks(frameApply);
            framePending = false;
            onChanged.run();
        }

        void style(NativeTheme t, boolean effectiveDark) {
            currentDark = effectiveDark;
            SurfaceToneAdjuster.ToneConfig cfg = SurfaceToneAdjuster.read(act, effectiveDark);
            SkinRules rules = t.tokens.rules;
            int hairlinePx = t.tokens.borderCardDp > 0f ? t.borderPx(t.tokens.borderCardDp) : 0;

            titleTv.setTextColor(t.fgSub);
            titleTv.setTypeface(t.uiBoldTypeface);

            boolean modified = !cfg.isDefault();
            resetBtn.setEnabled(modified);
            resetBtn.setAlpha(modified ? 1f : 0.45f);
            resetBtn.setTextColor(modified ? t.accent : t.fgMuted);
            resetBtn.setTypeface(modified ? t.uiBoldTypeface : t.uiTypeface);

            boxBg.setCornerRadius(t.dpF(10f));
            boxBg.setColor(t.tokens.bg3);
            boxBg.setStroke(hairlinePx, t.tokens.borderSubtle);

            syncing = true;
            if (!draggingLight) lightSeek.setProgress(SurfaceToneAdjuster.lightStepsToProgress(cfg.lightSteps()));
            if (!draggingWarm) warmSeek.setProgress(SurfaceToneAdjuster.warmToProgress(cfg.warm()));
            syncing = false;

            lightValTv.setText(SurfaceToneAdjuster.formatLightLabel(cfg.lightSteps()));
            warmValTv.setText(SurfaceToneAdjuster.formatWarmLabel(cfg.warm()));

            styleLabel(lightLabelTv, t, false);
            styleLabel(warmLabelTv, t, false);
            styleLabel(layerLabelTv, t, false);
            lightValTv.setTextColor(cfg.lightSteps() != 0 ? t.accent : t.fgSub);
            lightValTv.setTypeface(t.uiBoldTypeface);
            warmValTv.setTextColor(cfg.warm() != 0 ? t.accent : t.fgSub);
            warmValTv.setTypeface(t.uiBoldTypeface);

            styleHint(lightHintL, t);
            styleHint(lightHintR, t);
            styleHint(warmHintL, t);
            styleHint(warmHintR, t);

            tintSeekBar(lightSeek, t);
            tintSeekBar(warmSeek, t);

            float trackRadius = t.dpF(rules.isSoftTonal() ? 16f : 9f);
            float pillRadius = t.dpF(rules.isSoftTonal() ? 14f : 7f);
            int pad = t.dp(rules.isSoftTonal() ? 0 : 2);
            layerTrack.setPadding(pad, pad, pad, pad);
            layerTrackBg.setCornerRadius(trackRadius);
            layerTrackBg.setColor(rules.isSoftTonal() ? Color.TRANSPARENT : t.tokens.bg2);
            layerTrackBg.setStroke(rules.isSoftTonal() ? Math.max(1, hairlinePx) : 0, t.tokens.borderSubtle);

            int panelBg = rules.panelBgColor(t.tokens, t.dark);
            int shadowCol = SkinVisuals.cardShadowColor(rules, t.dark);
            float elev = rules.isSoftTonal() ? 0f : t.dpF(1.2f);
            for (LayerBtn b : layerBtns) {
                boolean active = b.key().equals(cfg.layer());
                b.bg().setCornerRadius(pillRadius);
                if (active) {
                    b.bg().setColor(rules.isSoftTonal() ? t.tokens.sc : panelBg);
                    b.btn().setTextColor(rules.isSoftTonal() ? t.tokens.onSc : t.fg);
                    ThemeDialogHelper.applyLightShadow(b.btn(), elev, shadowCol);
                } else {
                    b.bg().setColor(Color.TRANSPARENT);
                    b.btn().setTextColor(t.fgSub);
                    ThemeDialogHelper.applyLightShadow(b.btn(), 0f, 0);
                }
                b.btn().setTypeface(active ? mediumOrBold(t.uiTypeface) : t.uiTypeface);
            }
        }
    }

    static Section build(Activity act, NativeTheme t, LinearLayout parent, Runnable onChanged) {
        LinearLayout headerRow = new LinearLayout(act);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(MP, WC);
        hLp.topMargin = t.dp(12);
        hLp.bottomMargin = t.dp(6);

        TextView titleTv = makeTv(act, NativeHostBridge.t("底色微调"), t.uiSp(12.5f));
        headerRow.addView(titleTv, new LinearLayout.LayoutParams(0, WC, 1f));

        TextView resetBtn = makeTv(act, NativeHostBridge.t("恢复预设"), t.uiSp(12f));
        resetBtn.setPadding(t.dp(8), t.dp(3), t.dp(4), t.dp(3));
        resetBtn.setClickable(true);
        resetBtn.setFocusable(true);
        resetBtn.setStateListAnimator(null);
        headerRow.addView(resetBtn, new LinearLayout.LayoutParams(WC, WC));
        parent.addView(headerRow, hLp);

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10));
        GradientDrawable boxBg = new GradientDrawable();
        box.setBackground(boxBg);
        parent.addView(box, new LinearLayout.LayoutParams(MP, WC));

        TextView lightLabelTv = makeTv(act, NativeHostBridge.t("底色明暗"), t.uiSp(12.5f));
        TextView lightValTv = makeTv(act, "0%", t.uiSp(12f));
        addLabelValRow(act, box, lightLabelTv, lightValTv, 0);
        SeekBar lightSeek = makeSeekBar(act, t, SurfaceToneAdjuster.LIGHT_SEEK_MAX);
        box.addView(lightSeek, seekLp(t));
        TextView lightHintL = makeTv(act, NativeHostBridge.t("压暗去刺眼"), t.uiSp(10.5f));
        TextView lightHintR = makeTv(act, NativeHostBridge.t("提亮更通透"), t.uiSp(10.5f));
        addHintRow(act, box, lightHintL, lightHintR);

        TextView warmLabelTv = makeTv(act, NativeHostBridge.t("底色冷暖"), t.uiSp(12.5f));
        TextView warmValTv = makeTv(act, NativeHostBridge.t("原色温"), t.uiSp(12f));
        addLabelValRow(act, box, warmLabelTv, warmValTv, t.dp(9));
        SeekBar warmSeek = makeSeekBar(act, t, SurfaceToneAdjuster.WARM_SEEK_MAX);
        box.addView(warmSeek, seekLp(t));
        TextView warmHintL = makeTv(act, NativeHostBridge.t("偏冷玉"), t.uiSp(10.5f));
        TextView warmHintR = makeTv(act, NativeHostBridge.t("偏暖纸"), t.uiSp(10.5f));
        addHintRow(act, box, warmHintL, warmHintR);

        TextView layerLabelTv = makeTv(act, NativeHostBridge.t("侧栏层级"), t.uiSp(12.5f));
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(MP, WC);
        llp.topMargin = t.dp(10);
        llp.bottomMargin = t.dp(6);
        box.addView(layerLabelTv, llp);

        LinearLayout layerTrack = new LinearLayout(act);
        layerTrack.setOrientation(LinearLayout.HORIZONTAL);
        layerTrack.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable layerTrackBg = new GradientDrawable();
        layerTrack.setBackground(layerTrackBg);
        List<LayerBtn> layerBtns = new ArrayList<>(LAYER_OPTIONS.length);
        for (int i = 0; i < LAYER_OPTIONS.length; i++) {
            String key = LAYER_OPTIONS[i][0];
            TextView btn = makeTv(act, NativeHostBridge.t(LAYER_OPTIONS[i][1]), t.uiSp(12f));
            btn.setGravity(Gravity.CENTER);
            btn.setSingleLine(true);
            btn.setPadding(t.dp(6), t.dp(6), t.dp(6), t.dp(6));
            btn.setClickable(true);
            btn.setFocusable(true);
            btn.setStateListAnimator(null);
            GradientDrawable bg = new GradientDrawable();
            btn.setBackground(bg);
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(0, WC, 1f);
            if (i > 0) bLp.setMarginStart(t.dp(2));
            layerTrack.addView(btn, bLp);
            layerBtns.add(new LayerBtn(key, btn, bg));
        }
        box.addView(layerTrack, new LinearLayout.LayoutParams(MP, WC));

        return new Section(act, onChanged, titleTv, resetBtn, boxBg,
            lightLabelTv, lightValTv, lightSeek, lightHintL, lightHintR,
            warmLabelTv, warmValTv, warmSeek, warmHintL, warmHintR,
            layerLabelTv, layerTrack, layerTrackBg, layerBtns, box);
    }

    private static void addLabelValRow(Activity act, LinearLayout parent, TextView left, TextView right, int topMargin) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(left, new LinearLayout.LayoutParams(0, WC, 1f));
        row.addView(right, new LinearLayout.LayoutParams(WC, WC));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MP, WC);
        lp.topMargin = topMargin;
        parent.addView(row, lp);
    }

    private static void addHintRow(Activity act, LinearLayout parent, TextView left, TextView right) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(left, new LinearLayout.LayoutParams(0, WC, 1f));
        row.addView(right, new LinearLayout.LayoutParams(WC, WC));
        parent.addView(row, new LinearLayout.LayoutParams(MP, WC));
    }

    private static SeekBar makeSeekBar(Activity act, NativeTheme t, int max) {
        SeekBar sb = new SeekBar(act);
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

    private static void styleLabel(TextView tv, NativeTheme t, boolean bold) {
        tv.setTextColor(t.fg);
        tv.setTypeface(bold ? t.uiBoldTypeface : t.uiTypeface);
    }

    private static void styleHint(TextView tv, NativeTheme t) {
        tv.setTextColor(t.fgMuted);
        tv.setTypeface(t.uiTypeface);
    }

    private static TextView makeTv(Activity act, String text, float sp) {
        TextView tv = new TextView(act);
        tv.setText(text);
        tv.setIncludeFontPadding(false);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        return tv;
    }

    private static Typeface mediumOrBold(Typeface base) {
        if (base == null) return Typeface.DEFAULT;
        if (Build.VERSION.SDK_INT >= 28) return Typeface.create(base, 500, false);
        return base;
    }

    private record LayerBtn(String key, TextView btn, GradientDrawable bg) {}
}
