package ha.chi.neo.ui.widgets;

import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.Editable;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.SkinVisuals;
import ha.chi.neo.ui.theme.ThemeDialogControls;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.theme.UiMotion;
import ha.chi.neo.ui.theme.UiToast;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/** 4 皮肤共享表单与弹层组件库（SearchBox / ToggleSwitch / SegmentedBar / SettingRow / SettingBlock / GoldenDialog / RichInlineText）。 */
public final class FormControlsKit {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private FormControlsKit() {}
    /** 统一为 EditText 绑定强调色光标与选区底色。 */
    public static void applyAccentCursor(EditText edit, NativeTheme t) {
        if (edit == null || t == null) return;
        edit.setHighlightColor(ThemeTokens.withAlpha(t.accent, 0x38));
        if (Build.VERSION.SDK_INT >= 29) {
            GradientDrawable cur = new GradientDrawable();
            cur.setShape(GradientDrawable.RECTANGLE); cur.setColor(t.accent);
            cur.setSize(Math.max(2, Math.round(2f * t.density)), -1); edit.setTextCursorDrawable(cur);
        }
    }
    private static View makeDivider(Context ctx, NativeTheme t) {
        View d = new View(ctx); d.setBackgroundColor(t.divider); d.setLayoutParams(new LinearLayout.LayoutParams(MP, t.borderPx(1f))); return d;
    }
    private static ImageView makeIconButton(Context ctx, String desc, int pad, Runnable cb) {
        ImageView iv = PageShellKit.iconView(ctx); iv.setContentDescription(desc); iv.setClickable(true); iv.setFocusable(true);
        iv.setStateListAnimator(null); iv.setPadding(pad, pad, pad, pad); iv.setOnClickListener(v -> cb.run()); return iv;
    }
    /** 搜索框（高 40/38/36dp，聚焦描 t.accent，17dp 放大镜 + 24dp 圆形清空键，初始 clearFocus）。 */
    public static final class SearchBox extends LinearLayout {
        private final ImageView iconIv, clearBtn;
        private final EditText input;
        private final GradientDrawable boxBg = new GradientDrawable(), clearBg = new GradientDrawable();
        private NativeTheme theme; private int heightDp = 40; private boolean focused;
        private Consumer<String> onTextChanged, onSubmit;
        public SearchBox(Context ctx, NativeTheme t, String hint) {
            super(ctx);
            setOrientation(HORIZONTAL); setGravity(Gravity.CENTER_VERTICAL);
            setFocusable(true); setFocusableInTouchMode(true); setBackground(boxBg);
            iconIv = PageShellKit.iconView(ctx); addView(iconIv, PageShellKit.llp(t.dp(17), t.dp(17), 0, 0, t.dp(8), 0));
            input = new EditText(ctx); input.setBackground(null); input.setSingleLine(true);
            input.setIncludeFontPadding(false); input.setGravity(Gravity.CENTER_VERTICAL);
            input.setImeOptions(EditorInfo.IME_ACTION_SEARCH); input.setPadding(0, 0, t.dp(4), 0);
            if (hint != null) input.setHint(hint); addView(input, new LayoutParams(0, MP, 1f));
            clearBtn = makeIconButton(ctx, UiCopy.clear(), t.dp(6), () -> { input.setText(""); input.requestFocus(); });
            clearBtn.setBackground(clearBg); clearBtn.setVisibility(GONE); addView(clearBtn, new LayoutParams(t.dp(24), t.dp(24)));
            input.setOnFocusChangeListener((v, has) -> { focused = has; syncChrome(); });
            input.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
                @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
                @Override public void afterTextChanged(Editable s) {
                    String q = s == null ? "" : s.toString(); clearBtn.setVisibility(q.isEmpty() ? GONE : VISIBLE);
                    if (onTextChanged != null) onTextChanged.accept(q);
                }
            });
            input.setOnEditorActionListener((v, act, ev) -> {
                if (act != EditorInfo.IME_ACTION_SEARCH && act != EditorInfo.IME_ACTION_DONE) return false;
                if (onSubmit != null) onSubmit.accept(getText()); return true;
            });
            input.clearFocus(); setLayoutParams(new MarginLayoutParams(MP, t.dp(heightDp))); applyTheme(t);
        }
        public EditText editText() { return input; }
        public String getText() { return input.getText() == null ? "" : input.getText().toString(); }
        public void setText(String s) { input.setText(s == null ? "" : s); } public void setHint(String s) { input.setHint(s == null ? "" : s); }
        public void setOnTextChanged(Consumer<String> cb) { onTextChanged = cb; } public void setOnSubmit(Consumer<String> cb) { onSubmit = cb; }
        public void setHeightDp(int dp) { heightDp = Math.max(32, dp); if (theme != null) syncHeight(); }
        public void applyTheme(NativeTheme t) {
            if (t == null) return;
            theme = t; setPadding(t.dp(SkinPageMetrics.G3_DP), 0, t.dp(9), 0); syncHeight(); syncChrome();
            input.setTextColor(t.fg); input.setHintTextColor(t.tokens.fg3Decor);
            input.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(heightDp <= 36 ? 13.5f : 14.5f));
            input.setTypeface(t.uiTypeface); applyAccentCursor(input, t);
            clearBg.setColor(t.tokens.bg3); clearBg.setCornerRadius(t.dpF(999f));
            ThemeIcons.applyTo(clearBtn, "ic_close", t.fgSub);
        }
        private void syncHeight() {
            int h = theme.dp(heightDp); setMinimumHeight(h);
            ViewGroup.LayoutParams lp = getLayoutParams(); if (lp != null && lp.height > 0 && lp.height != h) { lp.height = h; setLayoutParams(lp); }
        }
        private void syncChrome() {
            if (theme == null) return;
            SkinRules r = theme.tokens.rules; boxBg.setColor(SkinPageMetrics.inputBgColor(theme.tokens, theme.dark));
            boxBg.setCornerRadius(theme.dpF(SkinPageMetrics.searchCornerDp(r)));
            int sw = theme.borderPx(focused ? Math.max(1.5f, SkinPageMetrics.searchStrokeDp(r)) : SkinPageMetrics.searchStrokeDp(r));
            boxBg.setStroke(sw, sw > 0 ? (focused ? theme.accent : theme.border) : 0);
            ThemeIcons.applyTo(iconIv, "ic_search", focused ? theme.accent : theme.tokens.fg3Decor);
        }
    }

    /** 4 皮肤拨动开关（默认 42×24 胶囊 / 拾色 46×28 M3 双径滑块；零 onDraw 分配）。 */
    public static final class ToggleSwitch extends View {
        private final Paint fillP = new Paint(Paint.ANTI_ALIAS_FLAG), strokeP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF trackR = new RectF();
        private NativeTheme theme; private boolean checked; private float progress; private ValueAnimator anim;
        private int cachedShiseC5, cachedShiseOutline;
        private Consumer<Boolean> onCheckedChange;
        public ToggleSwitch(Context ctx, NativeTheme t) {
            super(ctx); fillP.setStyle(Paint.Style.FILL); strokeP.setStyle(Paint.Style.STROKE);
            setClickable(true); setFocusable(true); setOnClickListener(v -> toggle()); applyTheme(t);
        }
        public boolean isChecked() { return checked; } public void setOnCheckedChange(Consumer<Boolean> cb) { onCheckedChange = cb; }
        public void setChecked(boolean next) { setChecked(next, false); }
        public void setChecked(boolean next, boolean animate) {
            if (checked == next && Float.compare(progress, next ? 1f : 0f) == 0) return;
            checked = next; float target = next ? 1f : 0f; cancelAnim();
            if (animate && UiMotion.enabled() && isAttachedToWindow()) {
                anim = ValueAnimator.ofFloat(progress, target); anim.setDuration(180L); anim.setInterpolator(UiMotion.fastOutSlowIn());
                anim.addUpdateListener(a -> { progress = (float) a.getAnimatedValue(); invalidate(); }); anim.start();
            } else { progress = target; invalidate(); }
        }
        public void toggle() { if (!isEnabled()) return; setChecked(!checked, true); if (onCheckedChange != null) onCheckedChange.accept(checked); }
        @Override public void setEnabled(boolean en) { super.setEnabled(en); setAlpha(en ? 1f : 0.45f); }
        public void applyTheme(NativeTheme t) {
            if (t == null) return; theme = t;
            cachedShiseC5 = SkinPageMetrics.shiseC5Color(t.tokens, t.dark);
            cachedShiseOutline = SkinPageMetrics.shiseOutlineColor(t.tokens, t.dark);
            requestLayout(); invalidate();
        }
        @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(info); info.setClassName("android.widget.Switch"); info.setCheckable(true); info.setChecked(checked);
        }
        @Override protected void onDetachedFromWindow() { cancelAnim(); super.onDetachedFromWindow(); }
        private void cancelAnim() { if (anim != null) { anim.cancel(); anim = null; } }
        @Override protected void onMeasure(int ws, int hs) {
            SkinRules r = theme != null ? theme.tokens.rules : SkinRules.forSkin(null);
            float d = theme != null ? theme.density : getResources().getDisplayMetrics().density;
            setMeasuredDimension(resolveSize(Math.round(SkinPageMetrics.switchWidthDp(r) * d) + getPaddingLeft() + getPaddingRight(), ws),
                resolveSize(Math.round(SkinPageMetrics.switchHeightDp(r) * d) + getPaddingTop() + getPaddingBottom(), hs));
        }
        @Override protected void onDraw(Canvas c) {
            if (theme == null) return;
            SkinRules r = theme.tokens.rules;
            float l = getPaddingLeft(), t = getPaddingTop(), ri = getWidth() - getPaddingRight(), b = getHeight() - getPaddingBottom();
            float w = ri - l, h = b - t, cr = theme.dpF(SkinPageMetrics.switchTrackCornerDp(r)), p = progress;
            if (w <= 0f || h <= 0f) return;
            if (r.isSoftTonal()) {
                int c5 = cachedShiseC5, ol = cachedShiseOutline;
                trackR.set(l, t, ri, b); fillP.setColor(SkinRules.mixColors(theme.accent, c5, p)); c.drawRoundRect(trackR, cr, cr, fillP);
                if (p < 0.99f) {
                    float sw = theme.dpF(2f), hf = sw * 0.5f; strokeP.setStrokeWidth(sw); strokeP.setColor(ThemeTokens.withAlpha(ol, Math.round(255f * (1f - p))));
                    trackR.set(l + hf, t + hf, ri - hf, b - hf); c.drawRoundRect(trackR, Math.max(0f, cr - hf), Math.max(0f, cr - hf), strokeP);
                }
                fillP.setColor(SkinRules.mixColors(theme.tokens.onAccent, ol, p)); c.drawCircle(l + theme.dpF(14f + 18f * p), t + h * 0.5f, theme.dpF(6f + 4f * p), fillP);
            } else {
                trackR.set(l, t, ri, b); fillP.setColor(SkinRules.mixColors(theme.accent, theme.tokens.bg4, p)); c.drawRoundRect(trackR, cr, cr, fillP);
                float rad = theme.dpF(9f), pad = theme.dpF(3f), cx = l + pad + rad + (w - 2f * (pad + rad)) * p;
                fillP.setColor(SkinRules.mixColors(theme.tokens.onAccent, ha.chi.neo.ui.theme.UiColorTokens.INK_WHITE, p)); c.drawCircle(cx, t + h * 0.5f, rad, fillP);
            }
        }
    }

    /** 4 皮肤横滚分段条（默认浅底槽 + 浮起胶囊 / 拾色 18dp 描边胶囊 + 分隔线；支持按 ID 与整组禁用并在重建/换肤后重放）。 */
    public static final class SegmentedBar extends HorizontalScrollView {
        public record Option(String id, String label) {}
        private final SegmentTrackView track;
        private final List<String> ids = new ArrayList<>(), labels = new ArrayList<>();
        private final List<TextView> buttons = new ArrayList<>();
        private final SegmentTrackView.OptionEnabledState enabledState = new SegmentTrackView.OptionEnabledState();
        private NativeTheme theme; private String selectedId = ""; private boolean compact, builtCompact; private Consumer<String> onSelect;

        public SegmentedBar(Context ctx, NativeTheme t) {
            super(ctx); setHorizontalScrollBarEnabled(false); setOverScrollMode(OVER_SCROLL_NEVER);
            track = new SegmentTrackView(ctx); addView(track, new LayoutParams(WC, WC)); applyTheme(t);
        }
        public void setCompact(boolean compact) { if (this.compact == compact) return; this.compact = compact; syncStyles(); }
        public void setOnSelect(Consumer<String> cb) { onSelect = cb; }
        public String getSelectedId() { return selectedId; }
        @Override public void setEnabled(boolean enabled) { super.setEnabled(enabled); enabledState.setGroupEnabled(enabled); syncEnabledStates(); }
        public void setOptionEnabled(String id, boolean enabled) { enabledState.setOptionEnabled(id, enabled); syncEnabledStates(); }
        public boolean isOptionEnabled(String id) { return enabledState.isEffectivelyEnabled(id); }
        public void setOptions(String[] optIds, String[] labels) {
            List<Option> list = new ArrayList<>();
            int n = optIds == null || labels == null ? 0 : Math.min(optIds.length, labels.length);
            for (int i = 0; i < n; i++) list.add(new Option(optIds[i], labels[i])); setOptions(list);
        }
        public void setOptions(List<Option> options) {
            List<String> nextIds = new ArrayList<>(), nextLabels = new ArrayList<>();
            if (options != null) for (Option o : options) if (o != null) { nextIds.add(o.id() == null ? "" : o.id()); nextLabels.add(o.label() == null ? "" : o.label()); }
            if (nextIds.equals(ids) && nextLabels.equals(labels) && builtCompact == compact && buttons.size() == nextIds.size()) { syncStyles(); return; }
            track.removeAllViews(); ids.clear(); labels.clear(); buttons.clear(); builtCompact = compact;
            for (int i = 0; i < nextIds.size(); i++) {
                String id = nextIds.get(i), label = nextLabels.get(i);
                TextView tv = new TextView(getContext()); tv.setText(label);
                tv.setSingleLine(true); tv.setIncludeFontPadding(false); tv.setGravity(Gravity.CENTER);
                tv.setClickable(true); tv.setFocusable(true); tv.setStateListAnimator(null);
                tv.setOnClickListener(v -> enabledState.handleOptionClick(id, picked -> {
                    setSelected(picked); if (onSelect != null) onSelect.accept(picked);
                }));
                ids.add(id); labels.add(label); buttons.add(tv); track.addView(tv, new LinearLayout.LayoutParams(WC, WC));
            }
            syncStyles();
        }
        public static <T> Runnable buildScrollTask(List<String> ids, List<T> btns, String targetId,
                Function<T, Object> parentOf, Object track, Supplier<String> curId, Consumer<T> scroll) {
            int idx = ids == null || targetId == null ? -1 : ids.indexOf(targetId);
            final T target = idx >= 0 && btns != null && idx < btns.size() ? btns.get(idx) : null;
            return target == null ? null : () -> { if (track != null && parentOf.apply(target) == track && targetId.equals(curId.get())) scroll.accept(target); };
        }
        public void setSelected(String id) {
            selectedId = id == null ? "" : id; syncStyles();
            Runnable r = buildScrollTask(ids, buttons, selectedId, View::getParent, track, () -> selectedId, v -> PageShellKit.scrollCenter(this, v));
            if (r != null) post(r);
        }
        public void applyTheme(NativeTheme t) { if (t == null) return; theme = t; syncStyles(); }
        private void syncEnabledStates() {
            setAlpha(enabledState.barAlpha());
            for (int i = 0, n = Math.min(ids.size(), buttons.size()); i < n; i++) {
                String optId = ids.get(i); TextView tv = buttons.get(i);
                tv.setEnabled(enabledState.isEffectivelyEnabled(optId)); tv.setAlpha(enabledState.optionAlpha(optId));
            }
        }
        private void syncStyles() {
            syncEnabledStates();
            if (theme == null) return;
            SkinRules r = theme.tokens.rules; int activeIdx = ids.indexOf(selectedId);
            int padH = theme.dp(compact ? 7 : 11), padV = theme.dp(SegmentTrackView.itemPadVDp(r, compact));
            float textSp = compact ? 11.5f : 13f;
            track.cfg(theme, compact);
            for (int i = 0; i < buttons.size(); i++) {
                TextView tv = buttons.get(i); boolean on = i == activeIdx;
                tv.setPadding(padH, padV, padH, padV);
                if (r.isSoftTonal()) { tv.setBackgroundColor(on ? theme.tokens.sc : 0); PageShellKit.styleTv(tv, theme, textSp, on, on ? theme.tokens.onSc : theme.fgSub); }
                else if (on) {
                    GradientDrawable pill = tv.getBackground() instanceof GradientDrawable g ? g : new GradientDrawable();
                    pill.setColor(SkinPageMetrics.panelBgColor(theme.tokens, theme.dark)); pill.setCornerRadius(theme.dpF(8f));
                    tv.setBackground(pill); PageShellKit.styleTv(tv, theme, textSp, true, theme.fg);
                } else { tv.setBackground(null); PageShellKit.styleTv(tv, theme, textSp, false, theme.fgSub); }
            }
            track.invalidate();
        }
    }

    /** 响应式设置行（宽屏 ≥480dp 或紧凑控件左右排且右 ≤60%；窄屏宽控件竖排；支持 .clamp 两行点击展开）。 */
    public static final class SettingRow extends LinearLayout {
        private final LinearLayout labelCol; private final TextView titleView, descView; private final MaxWidthBox controlBox;
        private NativeTheme theme; private boolean compactControl, clampDesc, descExpanded, stacked;
        public static boolean shouldStack(float widthDp, boolean compact) { return widthDp < 480f && !compact; }
        public SettingRow(Context ctx, NativeTheme t, String title, String desc, View control) {
            super(ctx); setOrientation(HORIZONTAL); setGravity(Gravity.CENTER_VERTICAL); setBaselineAligned(false);
            setClipChildren(false); setClipToPadding(false);
            labelCol = new LinearLayout(ctx); labelCol.setOrientation(VERTICAL);
            titleView = PageShellKit.uiTv(ctx, t, 14.5f, true, t.fg); labelCol.addView(titleView, new LayoutParams(MP, WC));
            descView = PageShellKit.uiTv(ctx, t, 12.5f, false, t.fgMuted); labelCol.addView(descView, PageShellKit.llp(MP, WC, 0, t.dp(2), 0, 0));
            addView(labelCol, new LayoutParams(0, WC, 1f));
            controlBox = new MaxWidthBox(ctx); addView(controlBox, PageShellKit.llp(WC, WC, t.dp(14), 0, 0, 0));
            setTitle(title); setDescription(desc); setControl(control); applyTheme(t);
        }
        public void setTitle(CharSequence title) { titleView.setText(title == null ? "" : title); }
        public void setDescription(CharSequence desc) { CharSequence s = desc == null ? "" : desc; descView.setText(s); descView.setVisibility(s.length() == 0 ? GONE : VISIBLE); }
        public void setClampDescription(boolean clamp) {
            clampDesc = clamp; descExpanded = false; syncClamp();
            descView.setOnClickListener(clamp ? v -> { descExpanded = !descExpanded; syncClamp(); } : null); descView.setClickable(clamp);
        }
        public void setCompactControl(boolean compact) { compactControl = compact; requestLayout(); }
        public void setControl(View control) {
            controlBox.removeAllViews();
            if (control != null) { compactControl = control instanceof ToggleSwitch; controlBox.addView(control); controlBox.setVisibility(VISIBLE); }
            else controlBox.setVisibility(GONE);
            requestLayout();
        }
        public void applyTheme(NativeTheme t) {
            if (t == null) return;
            theme = t; setPadding(0, t.dp(SkinPageMetrics.G3_DP), 0, t.dp(SkinPageMetrics.G3_DP));
            PageShellKit.styleTv(titleView, t, 14.5f, true, t.fg); PageShellKit.styleTv(descView, t, 12.5f, false, t.fgMuted);
            descView.setLineSpacing(t.dpF(2f), 1f);
        }
        private void syncClamp() {
            boolean c = clampDesc && !descExpanded; descView.setMaxLines(c ? 2 : Integer.MAX_VALUE); descView.setEllipsize(c ? TextUtils.TruncateAt.END : null);
        }
        @Override protected void onMeasure(int ws, int hs) {
            float d = theme != null ? theme.density : getResources().getDisplayMetrics().density;
            int wPx = MeasureSpec.getMode(ws) == MeasureSpec.UNSPECIFIED ? getResources().getDisplayMetrics().widthPixels : MeasureSpec.getSize(ws);
            boolean nextStack = shouldStack(wPx / Math.max(1f, d), compactControl);
            if (nextStack != stacked) {
                stacked = nextStack; setOrientation(stacked ? VERTICAL : HORIZONTAL); setGravity(stacked ? Gravity.START : Gravity.CENTER_VERTICAL);
                LayoutParams llp = (LayoutParams) labelCol.getLayoutParams(), clp = (LayoutParams) controlBox.getLayoutParams();
                if (stacked) { llp.width = MP; llp.weight = 0f; clp.width = MP; clp.topMargin = Math.round(8f * d); clp.setMarginStart(0); }
                else { llp.width = 0; llp.weight = 1f; clp.width = WC; clp.topMargin = 0; clp.setMarginStart(Math.round(14f * d)); }
            }
            controlBox.maxW = stacked ? 0 : Math.round(wPx * 0.60f); super.onMeasure(ws, hs);
        }
        private static final class MaxWidthBox extends FrameLayout {
            int maxW; MaxWidthBox(Context ctx) { super(ctx); setClipChildren(false); setClipToPadding(false); }
            @Override protected void onMeasure(int ws, int hs) {
                if (maxW > 0) {
                    int m = MeasureSpec.getMode(ws), s = MeasureSpec.getSize(ws);
                    ws = MeasureSpec.makeMeasureSpec(m == MeasureSpec.UNSPECIFIED ? maxW : Math.min(s, maxW), MeasureSpec.AT_MOST);
                }
                super.onMeasure(ws, hs);
            }
        }
    }

    /** 设置区块（标题头行 + 正文/子行区）。 */
    public static final class SettingBlock extends LinearLayout {
        private final SettingRow header; private final LinearLayout body; private NativeTheme theme;
        public SettingBlock(Context ctx, NativeTheme t, String title, String desc) {
            super(ctx); setOrientation(VERTICAL); setPadding(0, t.dp(4), 0, t.dp(12)); theme = t;
            header = new SettingRow(ctx, t, title, desc, null); addView(header, new LayoutParams(MP, WC));
            body = new LinearLayout(ctx); body.setOrientation(VERTICAL); addView(body, new LayoutParams(MP, WC));
        }
        public SettingRow headerRow() { return header; }
        public void addBodyView(View v) { if (v != null) body.addView(v); }
        public void applyTheme(NativeTheme t) { if (t == null) return; theme = t; header.applyTheme(t); }
    }

    /** 黄金比例弹层（宽屏 ≥680dp 或 compact 短确认弹窗均为居中卡片；其余窄屏全屏 0 圆角 + safeTT 顶安全区）。 */
    public static final class GoldenDialog {
        private final Dialog dialog; private final NativeTheme theme; private final TextView titleView; private final boolean compactMode;
        private final BoundedCard card; private final FrameLayout bodyHost; private final LinearLayout header, body, footer; private final View footerDivider;
        public static boolean isWideScreen(int widthPx, float density) { return widthPx / Math.max(1f, density) >= SkinPageMetrics.SETTINGS_BREAKPOINT_DP; }
        public static boolean shouldUseCardMode(int widthPx, float density, boolean compact) { return compact || isWideScreen(widthPx, density); }
        public static int computeCardWidthPx(int screenWidthPx, float density, int maxWidthDp, boolean compact) {
            float d = Math.max(1f, density);
            int minDp = compact && !isWideScreen(screenWidthPx, d) ? 280 : 320;
            return Math.max(1, Math.min(screenWidthPx - Math.round(32f * d), Math.round(Math.max(minDp, maxWidthDp) * d)));
        }
        public static int computeWideMaxHeightPx(int maxW, int screenH, int vMargin) { return Math.min(Math.max(1, screenH - vMargin), Math.round(maxW * SkinPageMetrics.GOLDEN_RATIO)); }
        public static int resolveBoundedChildHeightCap(int capPx, int verticalMarginsPx, int layoutParamHeight) {
            int avail = Math.max(0, capPx - Math.max(0, verticalMarginsPx));
            return layoutParamHeight >= 0 ? Math.min(avail, layoutParamHeight) : avail;
        }
        public static int computeWideBodyHeightPx(int capPx, int chromePx, int measuredBodyPx, boolean fillBody) {
            int rem = Math.max(1, capPx - Math.max(0, chromePx));
            return fillBody ? rem : Math.min(rem, Math.max(0, measuredBodyPx));
        }
        public static GoldenDialog compact(Context ctx, NativeTheme t, String title) { return compact(ctx, t, title, 420); }
        public static GoldenDialog compact(Context ctx, NativeTheme t, String title, int maxWidthDp) { return new GoldenDialog(ctx, t, title, maxWidthDp, true); }
        public GoldenDialog(Context ctx, NativeTheme t, String title) { this(ctx, t, title, SkinPageMetrics.SHEET_MAX_W_DP, false); }
        public GoldenDialog(Context ctx, NativeTheme t, String title, int maxWidthDp) { this(ctx, t, title, maxWidthDp, false); }
        private GoldenDialog(Context ctx, NativeTheme t, String title, int maxWidthDp, boolean compact) {
            theme = t; compactMode = compact; DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            boolean wide = isWideScreen(dm.widthPixels, t.density), cardMode = shouldUseCardMode(dm.widthPixels, t.density, compact);
            SkinRules r = t.tokens.rules;
            dialog = ThemeDialogHelper.createDialog(ctx, ThemeDialogHelper.resolveNoAnimDialogTheme(ctx, t.dark));
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE); dialog.setCancelable(true); dialog.setCanceledOnTouchOutside(cardMode);
            FrameLayout outer = new FrameLayout(ctx); outer.setClipChildren(false); outer.setClipToPadding(false);
            int cardW = cardMode ? computeCardWidthPx(dm.widthPixels, t.density, maxWidthDp, compact) : MP;
            int maxH = cardMode ? computeWideMaxHeightPx(cardW, dm.heightPixels, t.dp(wide ? 48 : 64)) : 0;
            card = new BoundedCard(ctx, maxH);
            if (cardMode) {
                GradientDrawable gd = new GradientDrawable(); gd.setColor(t.bg); gd.setCornerRadius(t.dpF(SkinPageMetrics.dialogCornerDp(r)));
                int sw = t.borderPx(SkinPageMetrics.dialogStrokeDp(r)); gd.setStroke(sw, sw > 0 ? t.border : 0);
                card.setBackground(gd); card.setClipToOutline(true); ThemeDialogHelper.applyLowElevation(card, t.dpF(10f), SkinVisuals.cardShadowColor(r, t.dark));
                outer.addView(card, new FrameLayout.LayoutParams(cardW, WC, Gravity.CENTER));
            } else { card.setBackgroundColor(t.bg); outer.addView(card, new FrameLayout.LayoutParams(MP, MP)); }
            int padH = t.dp(wide ? 21 : (cardMode ? 16 : 14));
            header = new LinearLayout(ctx); header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL); header.setPadding(padH, t.dp(compact ? 16 : 10), t.dp(compact ? 12 : 10), t.dp(compact ? 8 : 10));
            titleView = PageShellKit.uiTv(ctx, t, 17f, true, t.fg); titleView.setText(title == null ? "" : title);
            titleView.setSingleLine(true); titleView.setEllipsize(TextUtils.TruncateAt.END);
            header.addView(titleView, new LinearLayout.LayoutParams(0, WC, 1f));
            ImageView closeBtn = makeIconButton(ctx, UiCopy.close(), t.dp(8), dialog::dismiss);
            closeBtn.setBackground(ThemeDialogControls.makePressableBg(Color.TRANSPARENT, ThemeTokens.withAlpha(t.fg, t.dark ? 0x1A : 0x10), 0, 0, t.dpF(999f)));
            ThemeIcons.applyTo(closeBtn, "ic_close", t.fgMuted); header.addView(closeBtn, new LinearLayout.LayoutParams(t.dp(34), t.dp(34)));
            card.addView(header, new LinearLayout.LayoutParams(MP, WC)); if (!compact) card.addView(makeDivider(ctx, t));
            bodyHost = new FrameLayout(ctx); ScrollView sv = new ScrollView(ctx); sv.setOverScrollMode(View.OVER_SCROLL_NEVER); sv.setVerticalScrollBarEnabled(false);
            body = new LinearLayout(ctx); body.setOrientation(LinearLayout.VERTICAL);
            body.setPadding(t.dp(wide ? 21 : 16), t.dp(compact ? 4 : 12), t.dp(wide ? 21 : 16), t.dp(compact ? 16 : (cardMode && !wide ? 16 : 21)));
            sv.addView(body, new ViewGroup.LayoutParams(MP, WC)); bodyHost.addView(sv, new FrameLayout.LayoutParams(MP, MP));
            card.bodyHost = bodyHost;
            card.addView(bodyHost, new LinearLayout.LayoutParams(MP, cardMode ? WC : 0, cardMode ? 0f : 1f));
            footerDivider = makeDivider(ctx, t); footerDivider.setVisibility(View.GONE); card.addView(footerDivider);
            footer = new LinearLayout(ctx); footer.setOrientation(LinearLayout.HORIZONTAL); footer.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            footer.setPadding(padH, t.dp(compact ? 2 : 10), padH, t.dp(compact ? 16 : 10)); footer.setVisibility(View.GONE);
            card.addView(footer, new LinearLayout.LayoutParams(MP, WC));
            dialog.setContentView(outer); UiToast.bindDialog(dialog);
            Window w = dialog.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                if (cardMode) { w.setLayout(WC, WC); w.setGravity(Gravity.CENTER); w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE); }
                else {
                    w.setLayout(MP, MP); WindowCompat.setDecorFitsSystemWindows(w, false);
                    w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
                    w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
                    w.setStatusBarColor(Color.TRANSPARENT); w.setNavigationBarColor(Color.TRANSPARENT);
                    WindowInsetsControllerCompat ic = WindowCompat.getInsetsController(w, w.getDecorView() != null ? w.getDecorView() : card);
                    ic.setAppearanceLightStatusBars(!t.dark); ic.setAppearanceLightNavigationBars(!t.dark);
                    ViewCompat.setOnApplyWindowInsetsListener(card, (v, insets) -> {
                        Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
                        Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
                        v.setPadding(bars.left, Math.max(0, bars.top - t.dp(6)), bars.right, Math.max(bars.bottom, ime.bottom)); return insets;
                    });
                    ViewCompat.requestApplyInsets(card);
                }
            }
        }
        public Dialog dialog() { return dialog; } public LinearLayout header() { return header; }
        public LinearLayout body() { return body; } public LinearLayout footer() { return footer; }
        public void setTitle(String title) { titleView.setText(title == null ? "" : title); }
        public void setBodyView(View v) { card.fillBody = v != null; bodyHost.removeAllViews(); if (v != null) bodyHost.addView(v, new FrameLayout.LayoutParams(MP, MP)); }
        public TextView addFooterButton(String label, String variant, Runnable onClick) {
            if (!compactMode) footerDivider.setVisibility(View.VISIBLE); footer.setVisibility(View.VISIBLE);
            TextView btn = PageShellKit.StyledButton.makeButton(dialog.getContext(), theme, label, variant, false, onClick);
            footer.addView(btn, PageShellKit.llp(WC, WC, footer.getChildCount() > 0 ? theme.dp(8) : 0, 0, 0, 0)); return btn;
        }
        public void setOnDismiss(Runnable cb) { dialog.setOnDismissListener(cb == null ? null : d -> cb.run()); }
        public void show() { ThemeDialogHelper.softenDetailDialog(dialog, theme); ThemeDialogHelper.showZeroAnim(dialog); UiToast.bindDialog(dialog); }
        public void dismiss() { dialog.dismiss(); } public boolean isShowing() { return dialog.isShowing(); }

        private static final class BoundedCard extends LinearLayout {
            final int maxH; View bodyHost; boolean fillBody;
            BoundedCard(Context ctx, int maxH) { super(ctx); this.maxH = maxH; setOrientation(VERTICAL); setClipChildren(false); setClipToPadding(false); }
            @Override protected void onMeasure(int ws, int hs) {
                if (maxH <= 0 || bodyHost == null) { super.onMeasure(ws, hs); return; }
                int hm = MeasureSpec.getMode(hs), cap = hm == MeasureSpec.UNSPECIFIED ? maxH : Math.min(MeasureSpec.getSize(hs), maxH);
                int chromeH = getPaddingTop() + getPaddingBottom(), cw = Math.max(0, MeasureSpec.getSize(ws) - getPaddingLeft() - getPaddingRight());
                int cws = MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY);
                for (int i = 0; i < getChildCount(); i++) {
                    View ch = getChildAt(i); if (ch == bodyHost || ch.getVisibility() == GONE) continue;
                    ViewGroup.LayoutParams lp = ch.getLayoutParams();
                    int vm = lp instanceof MarginLayoutParams m ? (m.topMargin + m.bottomMargin) : 0;
                    int hm2 = lp instanceof MarginLayoutParams m ? (m.leftMargin + m.rightMargin) : 0;
                    int lpH = lp != null ? lp.height : WC, lpW = lp != null ? lp.width : MP;
                    int chs = MeasureSpec.makeMeasureSpec(resolveBoundedChildHeightCap(cap, vm, lpH), lpH >= 0 ? MeasureSpec.EXACTLY : MeasureSpec.AT_MOST);
                    ch.measure(getChildMeasureSpec(cws, hm2, lpW), chs); chromeH += ch.getMeasuredHeight() + vm;
                }
                int rem = Math.max(1, cap - chromeH), bh;
                if (fillBody) bh = computeWideBodyHeightPx(cap, chromeH, rem, true);
                else { bodyHost.measure(cws, MeasureSpec.makeMeasureSpec(rem, MeasureSpec.AT_MOST)); bh = computeWideBodyHeightPx(cap, chromeH, bodyHost.getMeasuredHeight(), false); }
                ViewGroup.LayoutParams blp = bodyHost.getLayoutParams(); if (blp != null) blp.height = bh;
                super.onMeasure(ws, MeasureSpec.makeMeasureSpec(Math.min(cap, chromeH + bh), MeasureSpec.EXACTLY));
            }
        }
    }

    /** 零 HTML 解析器安全内联富文本（仅支持 <b>、<code>、<br>/<br/> 与 &lt;/&gt;/&amp;；动态参数先转义防注入）。 */
    public static final class RichInlineText {
        public record Segment(String text, boolean bold, boolean code) {}
        private RichInlineText() {}
        public static String escape(String s) {
            if (s == null || s.isEmpty()) return "";
            StringBuilder sb = new StringBuilder(s.length() + 8);
            for (int i = 0; i < s.length(); i++) { char c = s.charAt(i); sb.append(c == '&' ? "&amp;" : (c == '<' ? "&lt;" : (c == '>' ? "&gt;" : c))); }
            return sb.toString();
        }
        public static String substituteSafe(String tpl, String... args) {
            if (tpl == null || tpl.isEmpty()) return ""; if (args == null || args.length == 0) return tpl;
            StringBuilder sb = new StringBuilder(tpl.length() + 16);
            for (int i = 0, n = tpl.length(); i < n; ) {
                if (tpl.charAt(i) == '{') {
                    int cl = tpl.indexOf('}', i + 1);
                    if (cl > i + 1 && cl - i <= 4) { int idx = parseInt(tpl, i + 1, cl); if (idx >= 0 && idx < args.length) { sb.append(escape(args[idx])); i = cl + 1; continue; } }
                }
                sb.append(tpl.charAt(i++));
            }
            return sb.toString();
        }
        public static List<Segment> parseSegments(String markup) {
            if (markup == null || markup.isEmpty()) return List.of();
            List<Segment> out = new ArrayList<>(); StringBuilder cur = new StringBuilder(); boolean bold = false, code = false;
            for (int i = 0, n = markup.length(); i < n; ) {
                char c = markup.charAt(i);
                if (c == '<') {
                    int te = markup.indexOf('>', i + 1);
                    if (te > i + 1 && te - i <= 10) {
                        String tag = markup.substring(i + 1, te).trim().replace(" ", "");
                        if ("b".equalsIgnoreCase(tag)) { flush(out, cur, bold, code); bold = true; i = te + 1; continue; }
                        if ("/b".equalsIgnoreCase(tag)) { flush(out, cur, bold, code); bold = false; i = te + 1; continue; }
                        if ("code".equalsIgnoreCase(tag)) { flush(out, cur, bold, code); code = true; i = te + 1; continue; }
                        if ("/code".equalsIgnoreCase(tag)) { flush(out, cur, bold, code); code = false; i = te + 1; continue; }
                        if ("br".equalsIgnoreCase(tag) || "br/".equalsIgnoreCase(tag)) { cur.append('\n'); i = te + 1; continue; }
                    }
                } else if (c == '&') {
                    if (markup.startsWith("&lt;", i)) { cur.append('<'); i += 4; continue; }
                    if (markup.startsWith("&gt;", i)) { cur.append('>'); i += 4; continue; }
                    if (markup.startsWith("&amp;", i)) { cur.append('&'); i += 5; continue; }
                }
                cur.append(c); i++;
            }
            flush(out, cur, bold, code); return out;
        }
        public static CharSequence parse(NativeTheme t, String markup) {
            SpannableStringBuilder sb = new SpannableStringBuilder();
            for (Segment seg : parseSegments(markup)) {
                int st = sb.length(); sb.append(seg.text()); int en = sb.length();
                if (en <= st) continue;
                if (seg.bold()) sb.setSpan(t != null && t.uiBoldTypeface != null ? RichTextFormatter.typefaceSpan(t.uiBoldTypeface) : new StyleSpan(Typeface.BOLD), st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (seg.code()) {
                    if (t != null && t.monoTypeface != null) sb.setSpan(RichTextFormatter.typefaceSpan(t.monoTypeface), st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    sb.setSpan(new RelativeSizeSpan(0.88f), st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    if (t != null) {
                        sb.setSpan(new ForegroundColorSpan(t.inlineCodeFg), st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                        sb.setSpan(new BackgroundColorSpan(t.inlineCodeBg), st, en, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                    }
                }
            }
            return sb;
        }
        private static void flush(List<Segment> out, StringBuilder cur, boolean b, boolean c) { if (cur.length() > 0) { out.add(new Segment(cur.toString(), b, c)); cur.setLength(0); } }
        private static int parseInt(String s, int st, int en) {
            int v = 0; for (int i = st; i < en; i++) { char c = s.charAt(i); if (c < '0' || c > '9') return -1; v = v * 10 + (c - '0'); } return v;
        }
    }
}
