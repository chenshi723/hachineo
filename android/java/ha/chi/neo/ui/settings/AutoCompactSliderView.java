package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.SettingsProviderModels.AutoCompactMath;
import ha.chi.neo.ui.model.SettingsProviderModels.AutoCompactMath.DisplayState;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.function.Consumer;

/**
 * 上下文压缩线统一编辑控件（autoCompactWindow 单一提交人）：
 * 已知窗口同时提供自绘滑块 + 精确 token 输入/保存/清空，未知或小窗口自动退回精确输入 + 保存/清空。
 * 对齐 gateway/web/app/12-model-caps.js:599-651 与 SettingsProviderModels.AutoCompactMath。
 */
public final class AutoCompactSliderView extends LinearLayout {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    public interface CommitListener {
        void onCommit(Integer value, int clampedFlag);
    }

    private final TextView titleTv, valTv, resetBtn, minTv, maxTv, saveManualBtn, clearManualBtn, noteTv;
    private final LinearLayout sliderBox, manualBox;
    private final DashedTrackView trackView;
    private final EditText manualEt;
    private final GradientDrawable inputBg = new GradientDrawable();

    private CommitListener commitListener;
    private Consumer<Integer> legacyCommit;
    private Consumer<String> legacyToast;
    private int winTok, setTok, defTok;
    private boolean acpMode = true, canEditContextWindow = true;

    public AutoCompactSliderView(Context ctx, NativeTheme t) {
        super(ctx);
        setOrientation(VERTICAL);

        LinearLayout head = hBox(ctx);
        titleTv = makeTv(ctx, t, 14.5f, true, t.fg, false);
        head.addView(titleTv, new LayoutParams(0, WC, 1f));
        resetBtn = PageShellKit.StyledButton.makeButton(ctx, t, "", "ghost", true, this::resetToAuto);
        resetBtn.setVisibility(GONE);
        head.addView(resetBtn, mlp(WC, WC, t.dp(8), 0, 0, 0));
        addView(head, new LayoutParams(MP, WC));
        valTv = makeTv(ctx, t, 12.5f, false, t.fgSub, true);
        addView(valTv, mlp(MP, WC, 0, t.dp(4), 0, 0));

        sliderBox = new LinearLayout(ctx);
        sliderBox.setOrientation(VERTICAL);
        trackView = new DashedTrackView(ctx, t);
        trackView.setCallbacks(this::onDragPreview, this::onDragCommit, this::onDragCancel);
        sliderBox.addView(trackView, mlp(MP, t.dp(32), 0, t.dp(6), 0, 0));
        LinearLayout scaleRow = hBox(ctx);
        minTv = makeTv(ctx, t, 11f, false, t.fgMuted, true);
        maxTv = makeTv(ctx, t, 11f, false, t.fgMuted, true);
        maxTv.setGravity(Gravity.END);
        scaleRow.addView(minTv, new LayoutParams(WC, WC));
        scaleRow.addView(maxTv, new LayoutParams(0, WC, 1f));
        sliderBox.addView(scaleRow, mlp(MP, WC, 0, t.dp(2), 0, 0));
        addView(sliderBox, new LayoutParams(MP, WC));

        manualBox = hBox(ctx);
        manualEt = new EditText(ctx);
        manualEt.setIncludeFontPadding(false);
        manualEt.setSingleLine(true);
        manualEt.setInputType(InputType.TYPE_CLASS_NUMBER);
        manualEt.setImeOptions(EditorInfo.IME_ACTION_DONE);
        manualEt.setBackground(inputBg);
        manualEt.setOnEditorActionListener((v, act, ev) -> {
            if (act != EditorInfo.IME_ACTION_DONE && act != EditorInfo.IME_ACTION_GO) return false;
            commitManualInput();
            return true;
        });
        manualBox.addView(manualEt, new LayoutParams(0, WC, 1f));
        saveManualBtn = PageShellKit.StyledButton.makeButton(ctx, t, "", "primary", true, this::commitManualInput);
        manualBox.addView(saveManualBtn, mlp(WC, WC, t.dp(6), 0, 0, 0));
        clearManualBtn = PageShellKit.StyledButton.makeButton(ctx, t, "", "ghost", true, this::clearManualInput);
        manualBox.addView(clearManualBtn, mlp(WC, WC, t.dp(6), 0, 0, 0));
        addView(manualBox, mlp(MP, WC, 0, t.dp(8), 0, 0));

        noteTv = makeTv(ctx, t, 12f, false, t.fgMuted, false);
        addView(noteTv, mlp(MP, WC, 0, t.dp(8), 0, 0));

        syncCopy();
        applyTheme(t);
        paintState(true);
    }

    public void setCommitListener(CommitListener listener) {
        this.commitListener = listener;
    }

    public void setCallbacks(Consumer<Integer> onCommit, Consumer<String> onToast) {
        this.legacyCommit = onCommit;
        this.legacyToast = onToast;
    }

    public void clearInputFocus() {
        manualEt.clearFocus();
    }

    public void bind(int contextWindow, int autoCompactWindow, int compactDefault, boolean acpMode, boolean forceResetInput) {
        bind(contextWindow, autoCompactWindow, compactDefault, acpMode, forceResetInput, true);
    }

    public void bind(
        int contextWindow, int autoCompactWindow, int compactDefault,
        boolean acpMode, boolean forceResetInput, boolean canEditContextWindow
    ) {
        this.winTok = Math.max(0, contextWindow);
        this.setTok = Math.max(0, autoCompactWindow);
        this.defTok = Math.max(0, compactDefault);
        this.acpMode = acpMode;
        this.canEditContextWindow = canEditContextWindow;
        paintState(forceResetInput);
    }

    public void syncCopy() {
        titleTv.setText(NativeTheme.t("上下文压缩线"));
        resetBtn.setText(NativeTheme.t("恢复默认"));
        saveManualBtn.setText(UiCopy.save());
        clearManualBtn.setText(UiCopy.clear());
        manualEt.setHint(NativeTheme.isCodex() ? NativeTheme.t("留空 = 交给 Codex 按窗口决定") : NativeTheme.t("留空 = 交给 Antigravity 按窗口决定"));
        noteTv.setText(NativeTheme.t("用量逼近这条线时自动摘要历史。线放低更省、记得更少；放高记得多，但每轮更贵、更慢。")
            + "\n"
            + NativeTheme.t("填 100000–1000000 个 token；留空或填 0 会清除网关的手动设定。实际压缩线仍取决于模型和运行设置。"));
        paintState(false);
    }

    public void applyTheme(NativeTheme t) {
        if (t == null) return;
        setPadding(0, t.dp(SkinPageMetrics.G3_DP), 0, t.dp(SkinPageMetrics.G3_DP));
        styleTv(titleTv, t, 14.5f, true, t.fg, false);
        styleTv(valTv, t, 12.5f, false, t.fgSub, true);
        styleTv(minTv, t, 11f, false, t.fgMuted, true);
        styleTv(maxTv, t, 11f, false, t.fgMuted, true);
        styleTv(noteTv, t, 12f, false, t.fgMuted, false);
        noteTv.setLineSpacing(t.dpF(2f), 1f);
        PageShellKit.StyledButton.styleButton(resetBtn, t, "ghost", true);
        PageShellKit.StyledButton.styleButton(saveManualBtn, t, "primary", true);
        PageShellKit.StyledButton.styleButton(clearManualBtn, t, "ghost", true);
        inputBg.setColor(SkinPageMetrics.inputBgColor(t.tokens, t.dark));
        inputBg.setCornerRadius(t.dpF(9f));
        inputBg.setStroke(t.borderPx(1f), t.border);
        manualEt.setPadding(t.dp(10), t.dp(7), t.dp(10), t.dp(7));
        manualEt.setTextColor(t.fg);
        manualEt.setHintTextColor(t.fgMuted);
        manualEt.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(13.5f));
        manualEt.setTypeface(t.monoTypeface);
        FormControlsKit.applyAccentCursor(manualEt, t);
        trackView.applyTheme(t);
    }

    private void paintState(boolean forceInput) {
        DisplayState st = AutoCompactMath.resolveDisplay(winTok, setTok, defTok, acpMode);
        sliderBox.setVisibility(st.showSlider() ? VISIBLE : GONE);
        manualBox.setVisibility(VISIBLE);
        if (st.showSlider()) {
            minTv.setText(AutoCompactMath.formatTokens(AutoCompactMath.MIN_TOKENS));
            maxTv.setText(AutoCompactMath.formatTokens(AutoCompactMath.cap(winTok)));
        }
        if (forceInput || !trackView.isDragging()) {
            renderValueState(setTok, forceInput || !manualEt.hasFocus());
        }
    }

    private void renderValueState(int v, boolean syncInput) {
        DisplayState st = AutoCompactMath.resolveDisplay(winTok, v, defTok, acpMode);
        if (st.showSlider()) {
            boolean auto = v <= 0;
            double pct = AutoCompactMath.sliderPercent(winTok, v, defTok);
            double defPct = defTok > 0 ? AutoCompactMath.tokensToPercent(winTok, defTok) : -1.0;
            trackView.setState((float) pct, (float) defPct, auto);
        }
        valTv.setText(formatStatusText(st, canEditContextWindow, winTok));
        resetBtn.setVisibility(st.showClear() ? VISIBLE : GONE);
        clearManualBtn.setVisibility(st.showClear() ? VISIBLE : GONE);
        if (syncInput) manualEt.setText(st.exactInput());
    }

    static String formatStatusText(DisplayState st) {
        return formatStatusText(st, true, 0);
    }

    static String formatStatusText(DisplayState st, boolean canEditContextWindow) {
        return formatStatusText(st, canEditContextWindow, 0);
    }

    static String formatStatusText(DisplayState st, boolean canEditContextWindow, int contextWindow) {
        return switch (st.mode()) {
            case KNOWN_SET -> ((contextWindow > 0 && st.displayTokens() > contextWindow) || st.windowPercent() > 100)
                ? NativeTheme.f("{0} · 窗口的 100%（按窗口上限截断）",
                    AutoCompactMath.formatCompactWithExact(st.displayTokens()))
                : NativeTheme.f("{0} · 窗口的 {1}%",
                    AutoCompactMath.formatCompactWithExact(st.displayTokens()), st.windowPercent());
            case KNOWN_DEFAULT -> NativeTheme.f("没设：默认 {0} · 窗口的 {1}%",
                AutoCompactMath.formatCompactWithExact(st.displayTokens()), Math.min(100, st.windowPercent()));
            case UNKNOWN_SET -> canEditContextWindow
                ? NativeTheme.f("已设 {0}（已作为上下文上限基准，可在接口卡片填真实上限）",
                    AutoCompactMath.formatCompactWithExact(st.displayTokens()))
                : NativeTheme.f("已设 {0}（已作为上下文上限基准）",
                    AutoCompactMath.formatCompactWithExact(st.displayTokens()));
            case UNKNOWN_ACP_EMPTY -> NativeTheme.isCodex()
                ? NativeTheme.t("未填（窗口未知时无默认压缩线）")
                : NativeTheme.t("未填（ACP 下无默认压缩线）");
            case KNOWN_AUTO, UNKNOWN_AUTO -> NativeTheme.isCodex()
                ? NativeTheme.t("没设，由 Codex 按模型窗口决定")
                : NativeTheme.t("没设，由 Antigravity 按模型窗口决定");
        };
    }

    private void onDragPreview(float pct) {
        if (manualEt.hasFocus()) manualEt.clearFocus();
        int tok = AutoCompactMath.percentToTokens(winTok, pct);
        renderValueState(tok, true);
    }

    private void onDragCancel() {
        renderValueState(setTok, true);
    }

    private void onDragCommit(float pct) {
        int tok = AutoCompactMath.percentToTokens(winTok, pct);
        setTok = tok;
        manualEt.clearFocus();
        renderValueState(tok, true);
        dispatchCommit(Integer.valueOf(tok), 0);
    }

    private void resetToAuto() {
        setTok = 0;
        manualEt.clearFocus();
        paintState(true);
        dispatchCommit(null, 0);
    }

    private void clearManualInput() {
        manualEt.setText("");
        if (setTok > 0) resetToAuto();
        else manualEt.clearFocus();
    }

    private void commitManualInput() {
        String raw = manualEt.getText() == null ? "" : manualEt.getText().toString();
        AutoCompactMath.ManualParseResult res = AutoCompactMath.parseManualInput(raw);
        setTok = res.value() == null ? 0 : res.value();
        manualEt.setText(AutoCompactMath.formatExactInput(setTok));
        manualEt.clearFocus();
        paintState(true);
        dispatchCommit(res.value(), res.clampedFlag());
    }

    private void dispatchCommit(Integer value, int clampedFlag) {
        if (commitListener != null) {
            commitListener.onCommit(value, clampedFlag);
            return;
        }
        if (clampedFlag != 0 && legacyToast != null) {
            legacyToast.accept(NativeTheme.t(AutoCompactMath.clampedToastKey(clampedFlag)));
        }
        if (legacyCommit != null) legacyCommit.accept(value);
    }

    private static LinearLayout hBox(Context ctx) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        l.setBaselineAligned(false);
        return l;
    }

    private static TextView makeTv(Context ctx, NativeTheme t, float sp, boolean bold, int col, boolean mono) {
        TextView tv = new TextView(ctx);
        tv.setIncludeFontPadding(false);
        styleTv(tv, t, sp, bold, col, mono);
        return tv;
    }

    private static void styleTv(TextView tv, NativeTheme t, float sp, boolean bold, int col, boolean mono) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        tv.setTypeface(bold ? t.uiBoldTypeface : t.uiTypeface);
        tv.setFontFeatureSettings(mono ? NativeFontLoader.MONO_FONT_FEATURE_SETTINGS : null);
        tv.setTextColor(col);
    }

    private static LayoutParams mlp(int w, int h, int ms, int mt, int me, int mb) {
        LayoutParams lp = new LayoutParams(w, h);
        lp.setMarginStart(ms);
        lp.topMargin = mt;
        lp.setMarginEnd(me);
        lp.bottomMargin = mb;
        return lp;
    }

    /** 零 onDraw 分配自绘双态滑块轨道（Paint / Path / RectF / DashPathEffect 全部预分配为字段）。 */
    private static final class DashedTrackView extends View {
        interface FloatCb { void call(float pct); }

        private final Paint bgP = new Paint(Paint.ANTI_ALIAS_FLAG), fillP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dashP = new Paint(Paint.ANTI_ALIAS_FLAG), thumbFillP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumbStrokeP = new Paint(Paint.ANTI_ALIAS_FLAG), markerP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path dashPath = new Path();
        private final RectF trackRect = new RectF(), fillRect = new RectF();
        private DashPathEffect dashEffect;
        private FloatCb onPreview, onCommit;
        private Runnable onCancel;
        private float percent = 100f, defaultPercent = -1f, trackH, trackCorner, thumbR, thumbDragR, padH, markerR;
        private int accentCol, autoStrokeCol;
        private boolean autoMode = true, dragging;

        DashedTrackView(Context ctx, NativeTheme t) {
            super(ctx);
            bgP.setStyle(Paint.Style.FILL);
            fillP.setStyle(Paint.Style.FILL);
            markerP.setStyle(Paint.Style.FILL);
            dashP.setStyle(Paint.Style.STROKE);
            dashP.setStrokeCap(Paint.Cap.BUTT);
            thumbFillP.setStyle(Paint.Style.FILL);
            thumbStrokeP.setStyle(Paint.Style.STROKE);
            applyTheme(t);
        }

        void setCallbacks(FloatCb preview, FloatCb commit, Runnable cancel) {
            onPreview = preview;
            onCommit = commit;
            onCancel = cancel;
        }

        boolean isDragging() { return dragging; }

        void setState(float pct, float defPct, boolean auto) {
            percent = Float.isFinite(pct) ? Math.max(0f, Math.min(100f, pct)) : 100f;
            defaultPercent = Float.isFinite(defPct) ? defPct : -1f;
            autoMode = auto;
            thumbStrokeP.setColor(autoMode ? autoStrokeCol : accentCol);
            invalidate();
        }

        private void abortDrag() {
            if (!dragging) return;
            dragging = false;
            ViewParent p = getParent();
            if (p != null) p.requestDisallowInterceptTouchEvent(false);
            if (onCancel != null) onCancel.run();
        }

        @Override protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            abortDrag();
        }

        void applyTheme(NativeTheme t) {
            if (t == null) return;
            trackH = t.dpF(6f); trackCorner = t.dpF(3f); thumbR = t.dpF(10f); thumbDragR = t.dpF(11.5f);
            padH = thumbDragR + t.dpF(2f); markerR = t.dpF(2.5f); accentCol = t.accent; autoStrokeCol = t.tokens.fg3Decor;
            bgP.setColor(t.tokens.bg4); fillP.setColor(t.accent); dashP.setColor(t.tokens.bg4); dashP.setStrokeWidth(trackH);
            dashEffect = new DashPathEffect(new float[] { t.dpF(6f), t.dpF(4f) }, 0f); dashP.setPathEffect(dashEffect);
            thumbFillP.setColor(t.bg); thumbStrokeP.setStrokeWidth(t.dpF(2f));
            thumbStrokeP.setColor(autoMode ? autoStrokeCol : accentCol); markerP.setColor(t.tokens.fg3Decor);
            invalidate();
        }

        @Override public boolean performClick() { return super.performClick(); }

        @Override public boolean onTouchEvent(MotionEvent ev) {
            float span = getWidth() - padH * 2f;
            if (!isEnabled() || span <= 1f) { abortDrag(); return false; }
            int act = ev.getActionMasked();
            float pct = Math.max(0f, Math.min(100f, (ev.getX() - padH) * 100f / span));
            ViewParent p = getParent();
            if (act == MotionEvent.ACTION_DOWN) {
                dragging = true;
                if (p != null) p.requestDisallowInterceptTouchEvent(true);
                if (onPreview != null) onPreview.call(pct);
                return true;
            }
            if (act == MotionEvent.ACTION_MOVE && dragging) {
                if (onPreview != null) onPreview.call(pct);
                return true;
            }
            if (act == MotionEvent.ACTION_UP && dragging) {
                dragging = false;
                if (p != null) p.requestDisallowInterceptTouchEvent(false);
                if (onCommit != null) onCommit.call(pct);
                performClick();
                return true;
            }
            if (act == MotionEvent.ACTION_CANCEL && dragging) {
                dragging = false;
                if (p != null) p.requestDisallowInterceptTouchEvent(false);
                if (onCancel != null) onCancel.run();
                return true;
            }
            return false;
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), x0 = padH, x1 = w - padH, span = x1 - x0;
            if (span <= 1f || h <= 0f) return;
            float cy = h * 0.5f, halfT = trackH * 0.5f, tx = x0 + span * (percent * 0.01f);
            if (autoMode) {
                dashPath.rewind(); dashPath.moveTo(x0, cy); dashPath.lineTo(x1, cy); c.drawPath(dashPath, dashP);
            } else {
                trackRect.set(x0, cy - halfT, x1, cy + halfT); c.drawRoundRect(trackRect, trackCorner, trackCorner, bgP);
                fillRect.set(x0, cy - halfT, tx, cy + halfT); c.drawRoundRect(fillRect, trackCorner, trackCorner, fillP);
            }
            if (defaultPercent >= 0f && defaultPercent <= 100f) {
                c.drawCircle(x0 + span * (defaultPercent * 0.01f), cy, markerR, markerP);
            }
            float r = dragging ? thumbDragR : thumbR;
            c.drawCircle(tx, cy, r, thumbFillP);
            c.drawCircle(tx, cy, r, thumbStrokeP);
        }
    }
}
