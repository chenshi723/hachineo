package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.LocaleList;
import android.os.Looper;
import android.text.Layout;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.CodeBlock;
import ha.chi.neo.ui.model.CodeToken;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * 144Hz 高亮代码块控件（同时供 P1 聊天流与 P3 右栏只读代码/Diff 查看器复用）：
 * - 按 blockId 回调保存与恢复 HorizontalScrollView.scrollX，流式追加与复用零归零；
 * - 粘滞左行号槽 CodeGutterView 置于横向滚动外侧并带 1dp 右边框；
 * - 空语言隐藏顶栏与分隔线，复制键悬浮右上角并保持 fgSub 配色；
 * - 严禁 setTextIsSelectable。
 */
public final class CodeBlockView extends FrameLayout {
    private static final int HL_CACHE_MAX = 128;
    private static final Map<String, CharSequence> HL_CACHE = new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, CharSequence> e) { return size() > HL_CACHE_MAX; }
    };

    public static void clearCache() {
        synchronized (HL_CACHE) { HL_CACHE.clear(); }
        CodeWidthCache.clear();
    }

    private final LinearLayout cardCol;
    private final LinearLayout headerBar;
    private final CodeBlockChromeHelper.DashedDividerView headerDivider;
    private final TextView langText;
    private final TextView metaText;
    private final TextView copyBtn;
    private final LinearLayout bodyRow;
    private final TrackScrollView hScroll;
    private final CodeGutterView gutterView;
    private final CodeTextView codeView;
    private final TextView expandBtn;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final GradientDrawable cardBg = new GradientDrawable();
    private final GradientDrawable headBg = new GradientDrawable();
    private final GradientDrawable copyBtnBg = new GradientDrawable();
    private final GradientDrawable expandBtnBg = new GradientDrawable();
    private final float[] headRadii = new float[8];

    private String boundBlockId = "", boundKey = "", lastLang = "\u0000";
    private NativeTheme boundTheme;
    private CodeBlock boundBlock;
    private Runnable onCopyAction, onLongPressAction;
    private IntConsumer onScrollXChanged;
    private Consumer<Boolean> onExpandedChanged;
    private boolean restoringScroll, hasLangHeader, copyShowingCheck, copyFailed, codeExpanded;
    private int lastSavedScrollX, pendingRestoreX = -1;
    private long bindGen, pendingRestoreGen;
    private final OnClickListener copyClickListener = v -> handleCopyClick(boundBlock, onCopyAction);
    private final OnClickListener expandClickListener = v -> toggleCodeExpanded();
    private final OnLongClickListener longPressListener = v -> { if (onLongPressAction != null) onLongPressAction.run(); return true; };

    private final Runnable resetCopyIcon = () -> {
        copyShowingCheck = false;
        copyFailed = false;
        applyCopyIcon();
    };

    /** 纯 JVM 可测逻辑行起始 UTF-16 偏移表（每遇到 '\n' 新增一行起点）。 */
    public static int[] computeLogicalLineStarts(String code) {
        if (code == null || code.isEmpty()) return new int[] { 0 };
        int len = code.length(), count = 1;
        for (int i = 0; i < len; i++) if (code.charAt(i) == '\n') count++;
        int[] starts = new int[count];
        for (int i = 0, idx = 1; i < len; i++) if (code.charAt(i) == '\n') starts[idx++] = i + 1;
        return starts;
    }

    public CodeBlockView(Context ctx, NativeTheme theme) {
        super(ctx);
        MarginLayoutParams outerLp = new MarginLayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        outerLp.setMargins(theme.dp(13), theme.dp(8), theme.dp(13), theme.dp(8));
        setLayoutParams(outerLp);
        setBackground(cardBg);
        setClipToOutline(true);

        cardCol = new LinearLayout(ctx);
        cardCol.setOrientation(LinearLayout.VERTICAL);
        addView(cardCol, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        headerBar = new LinearLayout(ctx);
        headerBar.setOrientation(LinearLayout.HORIZONTAL);
        headerBar.setBaselineAligned(false);
        headerBar.setGravity(Gravity.CENTER_VERTICAL);
        headerBar.setMinimumHeight(theme.dp(25));
        headerBar.setPadding(theme.dp(12), theme.dp(4), theme.dp(56), theme.dp(4));
        headerBar.setBackground(headBg);
        cardCol.addView(headerBar, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        headerDivider = new CodeBlockChromeHelper.DashedDividerView(ctx);
        cardCol.addView(headerDivider, new LinearLayout.LayoutParams(
            LayoutParams.MATCH_PARENT, Math.max(2, theme.dp(1.5f))));

        langText = new TextView(ctx);
        langText.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11f));
        langText.setTypeface(theme.monoTypeface, Typeface.NORMAL);
        langText.setIncludeFontPadding(false);
        headerBar.addView(langText);

        metaText = new TextView(ctx);
        headerBar.addView(metaText, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));

        bodyRow = new LinearLayout(ctx);
        bodyRow.setOrientation(LinearLayout.HORIZONTAL);
        bodyRow.setBaselineAligned(false);
        cardCol.addView(bodyRow, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        hScroll = new TrackScrollView(ctx);
        hScroll.configureCodeViewport();

        codeView = new CodeTextView(ctx);
        expandBtn = new TextView(ctx);
        CodeBlockChromeHelper.styleInitialTextViews(theme, metaText, codeView, expandBtn, expandBtnBg);
        if (Build.VERSION.SDK_INT >= 23) {
            codeView.setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE);
            codeView.setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE);
        }
        hScroll.addView(codeView, new HorizontalScrollView.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));

        gutterView = new CodeGutterView(ctx, codeView, hScroll, theme);
        bodyRow.addView(gutterView, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT));
        bodyRow.addView(hScroll, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));

        expandBtn.setIncludeFontPadding(false);
        expandBtn.setOnClickListener(expandClickListener);
        LinearLayout.LayoutParams expLp = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        expLp.gravity = Gravity.CENTER_HORIZONTAL; expLp.topMargin = theme.dp(2); expLp.bottomMargin = theme.dp(10);
        cardCol.addView(expandBtn, expLp);

        copyBtn = new TextView(ctx);
        copyBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(10.5f));
        copyBtn.setTypeface(theme.uiTypeface); copyBtn.setIncludeFontPadding(false);
        copyBtn.setGravity(Gravity.CENTER);
        copyBtn.setPadding(theme.dp(8), theme.dp(3), theme.dp(8), theme.dp(3));
        copyBtn.setBackground(copyBtnBg); copyBtn.setAlpha(0.85f);
        copyBtn.setText(UiCopy.copy()); copyBtn.setContentDescription(UiCopy.copy());
        copyBtn.setClickable(true); copyBtn.setFocusable(true); copyBtn.setStateListAnimator(null);
        copyBtn.setOnClickListener(copyClickListener);
        setOnLongClickListener(longPressListener); codeView.setOnLongClickListener(longPressListener);
        LayoutParams copyLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        copyLp.gravity = Gravity.TOP | Gravity.END; copyLp.topMargin = theme.dp(6); copyLp.setMarginEnd(theme.dp(6));
        addView(copyBtn, copyLp);

        applyTheme(theme);
    }

    public void applyTheme(NativeTheme theme) {
        if (theme == null || boundTheme == theme) return;
        NativeTheme prev = boundTheme;
        boundTheme = theme;
        boolean typoChanged = CodeBlockChromeHelper.isTypographyChanged(prev, theme);
        boolean hlChanged = CodeBlockChromeHelper.isHighlightPaletteChanged(prev, theme);
        CodeBlockChromeHelper.applyCardChrome(
            this, theme, typoChanged, cardBg, headBg, headRadii,
            headerDivider, langText, metaText, expandBtn, expandBtnBg, codeView);
        applyCopyIcon();
        hScroll.applyEdgeFade(theme.codeBg, theme.dp(18));
        codeView.setTextColor(theme.fg);
        gutterView.applyTheme(theme, codeView.getTextSize());
        updateLayoutChrome();
        if (typoChanged || hlChanged) boundKey = "";
    }

    private void applyCopyIcon() {
        if (boundTheme == null) return;
        String txt = copyFailed
            ? NativeTheme.t("复制失败")
            : (copyShowingCheck ? UiCopy.copied() : UiCopy.copy());
        copyBtn.setText(txt);
        copyBtn.setTypeface(boundTheme.uiTypeface);
        copyBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, boundTheme.uiSp(10.5f));
        CodeBlockChromeHelper.styleBtn(copyBtn, copyBtnBg, boundTheme, 7f, false);
        copyBtn.setTypeface(boundTheme.uiTypeface);
        if (copyFailed) copyBtn.setTextColor(boundTheme.errColor);
    }

    private void showCopiedIcon() { copyShowingCheck = true; copyFailed = false; handler.removeCallbacks(resetCopyIcon); applyCopyIcon(); handler.postDelayed(resetCopyIcon, 1400L); }
    private void showCopyFailed() { copyShowingCheck = false; copyFailed = true; handler.removeCallbacks(resetCopyIcon); applyCopyIcon(); handler.postDelayed(resetCopyIcon, 1400L); }
    private void clearCopiedIcon() {
        handler.removeCallbacks(resetCopyIcon);
        if (copyShowingCheck || copyFailed) { copyShowingCheck = false; copyFailed = false; applyCopyIcon(); }
    }

    @Override protected void onDetachedFromWindow() { clearCopiedIcon(); super.onDetachedFromWindow(); }

    public void releaseForRecycle() {
        clearCopiedIcon();
        boundBlockId = ""; boundBlock = null; onScrollXChanged = null; onExpandedChanged = null;
        onCopyAction = null; onLongPressAction = null; pendingRestoreX = -1;
        hScroll.resetScrollbarInteraction();
    }

    public void bind(CodeBlock block, NativeTheme theme, int savedScrollX, IntConsumer onScrollX, Runnable onCopy, Runnable onLongPress) {
        bindInternal(block, theme, savedScrollX, false, onScrollX, null, onCopy, onLongPress);
    }
    public void bind(CodeBlock block, NativeTheme theme, int savedScrollX, boolean expanded,
            IntConsumer onScrollX, Consumer<Boolean> onExpandedChanged, Runnable onCopy, Runnable onLongPress) {
        bindInternal(block, theme, savedScrollX, expanded, onScrollX, onExpandedChanged, onCopy, onLongPress);
    }
    private void bindInternal(CodeBlock block, NativeTheme theme, int savedScrollX, boolean expanded,
            IntConsumer onScrollX, Consumer<Boolean> onExpandedChanged, Runnable onCopy, Runnable onLongPress) {
        applyTheme(theme);
        this.boundBlock = block; this.codeExpanded = expanded;
        this.onScrollXChanged = onScrollX; this.onExpandedChanged = onExpandedChanged;
        this.onCopyAction = onCopy; this.onLongPressAction = onLongPress;

        String nextBlockId = block.blockId();
        if (!nextBlockId.equals(boundBlockId)) {
            boundBlockId = nextBlockId;
            hScroll.resetScrollbarInteraction();
            clearCopiedIcon();
        }

        String rawLang = block.lang() == null ? "" : block.lang().trim();
        this.hasLangHeader = !rawLang.isEmpty();
        if (hasLangHeader) {
            if (headerBar.getVisibility() != View.VISIBLE) headerBar.setVisibility(View.VISIBLE);
            if (headerDivider.getVisibility() != View.VISIBLE) headerDivider.setVisibility(View.VISIBLE);
        } else {
            if (headerBar.getVisibility() != View.GONE) headerBar.setVisibility(View.GONE);
            if (headerDivider.getVisibility() != View.GONE) headerDivider.setVisibility(View.GONE);
        }
        String nextLang = hasLangHeader ? rawLang.toLowerCase(Locale.ROOT) : "";
        if (!nextLang.equals(lastLang)) { lastLang = nextLang; langText.setText(nextLang); }
        if (metaText.getVisibility() != View.GONE) metaText.setVisibility(View.GONE);

        long gen = ++bindGen;
        boolean sameContent = renderCodeContent(block, theme);
        updateLayoutChrome();

        lastSavedScrollX = Math.max(0, savedScrollX);
        if (lastSavedScrollX == 0) {
            pendingRestoreX = -1;
            if (hScroll.getScrollX() != 0) scrollImmediate(0);
        } else if (sameContent && !hScroll.isLayoutRequested() && hScroll.getWidth() > 0) {
            pendingRestoreX = -1;
            scrollImmediate(lastSavedScrollX);
        } else {
            pendingRestoreX = lastSavedScrollX;
            pendingRestoreGen = gen;
        }
    }

    public CodeBlock currentBlock() { return boundBlock; }

    /** 流式逐帧揭示快路径：块标识、主题与语言未变时跳过顶栏/主题/横滚重置，仅增量更新代码内容并保护宽度/高亮缓存。 */
    public boolean bindStreaming(CodeBlock block, NativeTheme theme) {
        if (block == null || theme == null || boundBlock == null || boundTheme != theme || !block.blockId().equals(boundBlockId)) {
            return false;
        }
        String rawLang = block.lang() == null ? "" : block.lang().trim();
        String nextLang = !rawLang.isEmpty() ? rawLang.toLowerCase(Locale.ROOT) : "";
        if (!nextLang.equals(lastLang)) return false;
        this.boundBlock = block;
        boolean hadGutter = gutterView.getVisibility() == View.VISIBLE;
        renderCodeContent(block, theme);
        if ((gutterView.getVisibility() == View.VISIBLE) != hadGutter) {
            updateLayoutChrome();
        }
        return true;
    }

    private void handleCopyClick(CodeBlock block, Runnable onCopy) {
        if (CodeBlockChromeHelper.copyCodeToClipboard(getContext(), block, onCopy)) showCopiedIcon();
        else showCopyFailed();
    }

    private void updateLayoutChrome() {
        CodeBlockChromeHelper.updateLayoutChrome(boundTheme, hasLangHeader, copyBtn, gutterView, codeView);
    }

    private void scrollImmediate(int x) {
        restoringScroll = true;
        hScroll.scrollTo(x, 0);
        restoringScroll = false;
    }

    private void toggleCodeExpanded() {
        if (boundBlock == null || boundTheme == null) return;
        codeExpanded = !codeExpanded;
        if (onExpandedChanged != null) onExpandedChanged.accept(codeExpanded);
        renderCodeContent(boundBlock, boundTheme);
        updateLayoutChrome();
    }

    private boolean renderCodeContent(CodeBlock block, NativeTheme theme) {
        String rawCode = block.code();
        String nextKey = block.blockId() + ":" + rawCode.length() + ":" + rawCode.hashCode()
            + ":" + block.tokens().size() + ":" + block.closed() + ":" + codeExpanded;
        if (nextKey.equals(boundKey)) return true;
        boundKey = nextKey;

        CodeBlockSlicer.DisplaySlice slice = CodeBlockSlicer.sliceForDisplay(
            rawCode, block.tokens(), block.lineCount(), codeExpanded);
        CodeBlockChromeHelper.updateExpandButton(expandBtn, slice, codeExpanded);

        String displayCode = slice.displayCode();
        int[] starts = computeLogicalLineStarts(displayCode);
        if (starts.length > 1) {
            if (gutterView.getVisibility() != View.VISIBLE) gutterView.setVisibility(View.VISIBLE);
            gutterView.setLines(starts);
        } else if (gutterView.getVisibility() != View.GONE) {
            gutterView.setVisibility(View.GONE);
        }

        CharSequence hlText = buildHighlighted(
            block.blockId() + (codeExpanded ? ":e" : ":c"), displayCode, slice.displayTokens(),
            theme, block.closed());
        codeView.setTrustedDisplaySource(hlText, displayCode, block.closed());
        codeView.setText(hlText);
        return false;
    }

    /** 极端单行超长压缩代码（如 30 万字毒丸）防 ANR 展示截断，复制按钮仍保留完整原文。 */
    public static String clampForDisplay(String code) {
        return CodeBlockSlicer.clampForDisplay(code);
    }

    /** 后台预热代码块高亮 Span 缓存（线程安全，按默认折叠态精确切片预热）。 */
    public static void prewarmBlock(CodeBlock block, NativeTheme theme) {
        if (block == null || theme == null || !block.closed()) return;
        CodeBlockSlicer.DisplaySlice slice = CodeBlockSlicer.sliceForDisplay(
            block.code(), block.tokens(), block.lineCount(), false);
        buildHighlighted(block.blockId() + ":c", slice.displayCode(), slice.displayTokens(), theme, block.closed());
    }

    private static CharSequence buildHighlighted(
        String blockId, String code, List<CodeToken> tokens, NativeTheme theme, boolean cacheable
    ) {
        if (tokens == null || tokens.isEmpty() || code.isEmpty()) return code;
        String key = (cacheable && code.length() <= 32768)
            ? CodeBlockChromeHelper.highlightCacheKey(blockId, code, tokens, theme) : null;
        if (key != null) {
            synchronized (HL_CACHE) {
                CharSequence hit = HL_CACHE.get(key);
                if (hit != null && hit.length() == code.length()) return hit;
            }
        }
        CharSequence res = CodeBlockChromeHelper.buildHighlightSpans(code, tokens, theme);
        if (key != null) synchronized (HL_CACHE) { HL_CACHE.put(key, res); }
        return res;
    }

    private final class CodeTextView extends TextView {
        private boolean horizScrolling;
        private boolean hasCompoundDrawables;
        private CharSequence trustedHlRef;
        private String trustedDisplayText;
        private boolean widthCacheEnabled = true;
        private final LocaleList[] localeRefCache = new LocaleList[1];
        private final String[] localeTagCache = new String[1];

        CodeTextView(Context ctx) { super(ctx); }

        void setTrustedDisplaySource(CharSequence hlRef, String displayText, boolean cacheable) {
            this.trustedHlRef = hlRef;
            this.trustedDisplayText = displayText;
            this.widthCacheEnabled = cacheable;
        }

        @Override public void setHorizontallyScrolling(boolean whether) {
            this.horizScrolling = whether;
            super.setHorizontallyScrolling(whether);
        }

        @Override public void setCompoundDrawables(Drawable l, Drawable t, Drawable r, Drawable b) {
            this.hasCompoundDrawables = l != null || t != null || r != null || b != null;
            super.setCompoundDrawables(l, t, r, b);
        }

        @Override public void setCompoundDrawablesRelative(Drawable s, Drawable t, Drawable e, Drawable b) {
            this.hasCompoundDrawables = s != null || t != null || e != null || b != null;
            super.setCompoundDrawablesRelative(s, t, e, b);
        }

        @Override protected void onMeasure(int w, int h) {
            measureWithWidthCache(w, h);
        }

        private void measureWithWidthCache(int w, int h) {
            int mode = CodeWidthCache.mode();
            if (!widthCacheEnabled || mode == CodeWidthCache.MODE_OFF) { super.onMeasure(w, h); return; }
            CodeWidthCache.Key key = CodeBlockChromeHelper.buildWidthCacheKey(
                this, trustedHlRef, trustedDisplayText, w, getSuggestedMinimumWidth(),
                horizScrolling, hasCompoundDrawables, localeRefCache, localeTagCache);
            if (key == null) {
                CodeWidthCache.recordBypass();
                super.onMeasure(w, h);
                return;
            }
            int cachedW = CodeWidthCache.lookup(key);
            if (mode == CodeWidthCache.MODE_ON) {
                if (cachedW > 0) {
                    super.onMeasure(MeasureSpec.makeMeasureSpec(cachedW, MeasureSpec.EXACTLY), h);
                } else {
                    super.onMeasure(w, h);
                    int mw = getMeasuredWidth();
                    if (mw > 0) CodeWidthCache.put(key, mw);
                }
                return;
            }
            // MODE_VERIFY：命中时仍先走原生路径，比对预测宽度，绝不在同一 holder 连续测两遍
            super.onMeasure(w, h);
            int actualW = getMeasuredWidth();
            if (cachedW > 0) {
                if (!CodeWidthCache.recordVerify(boundBlockId, cachedW, actualW, key.text.length()) && actualW > 0) {
                    CodeWidthCache.put(key, actualW);
                }
            } else if (actualW > 0) {
                CodeWidthCache.put(key, actualW);
            }
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            super.onLayout(changed, l, t, r, b);
            if (gutterView.getVisibility() == View.VISIBLE) gutterView.invalidate();
        }
    }

    private final class TrackScrollView extends HorizontalScrollView {
        private final int touchSlop;
        private final GradientDrawable leftFade = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[] { 0, 0 });
        private final GradientDrawable rightFade = new GradientDrawable(GradientDrawable.Orientation.RIGHT_LEFT, new int[] { 0, 0 });
        private int fadeW, fadeBgColor; private float downX, downY; private boolean suppressInitialAwaken, userTouchScroll, fadeInit;
        TrackScrollView(Context ctx) { super(ctx); this.touchSlop = ViewConfiguration.get(ctx).getScaledTouchSlop(); }
        void configureCodeViewport() {
            setHorizontalScrollBarEnabled(true);
            setScrollBarStyle(View.SCROLLBARS_OUTSIDE_OVERLAY);
            setScrollbarFadingEnabled(true);
            setHorizontalFadingEdgeEnabled(false);
            setOverScrollMode(View.OVER_SCROLL_NEVER);
            setClipToPadding(false);
        }
        void resetScrollbarInteraction() { userTouchScroll = false; }
        @Override protected void onAttachedToWindow() {
            userTouchScroll = false;
            suppressInitialAwaken = true;
            try {
                super.onAttachedToWindow();
            } finally {
                suppressInitialAwaken = false;
            }
        }
        @Override protected boolean awakenScrollBars() { return userTouchScroll && !(suppressInitialAwaken || restoringScroll) && super.awakenScrollBars(); }
        @Override protected boolean awakenScrollBars(int d, boolean inv) { return userTouchScroll && !(suppressInitialAwaken || restoringScroll) && super.awakenScrollBars(d, inv); }
        void applyEdgeFade(int bgColor, int widthPx) {
            int nw = Math.max(0, widthPx);
            if (fadeInit && fadeBgColor == bgColor && fadeW == nw) return;
            fadeInit = true; fadeBgColor = bgColor; fadeW = nw; int tr = bgColor & 0x00FFFFFF;
            leftFade.setColors(new int[] { bgColor, tr }); rightFade.setColors(new int[] { bgColor, tr }); invalidate();
        }
        @Override protected void dispatchDraw(Canvas canvas) {
            super.dispatchDraw(canvas);
            if (fadeW <= 0 || getChildCount() == 0) return;
            int w = getWidth(), h = getHeight(), contentW = getChildAt(0).getWidth();
            if (w <= 0 || h <= 0 || contentW <= w) return;
            int sx = getScrollX(), fw = Math.min(fadeW, w / 2);
            if (sx > 0) { leftFade.setBounds(sx, 0, sx + fw, h); leftFade.draw(canvas); }
            if (sx + w < contentW) { rightFade.setBounds(sx + w - fw, 0, sx + w, h); rightFade.draw(canvas); }
        }
        @Override public boolean onInterceptTouchEvent(MotionEvent ev) {
            int act = ev.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) { downX = ev.getX(); downY = ev.getY(); return super.onInterceptTouchEvent(ev); }
            if (act == MotionEvent.ACTION_MOVE) {
                float dx = ev.getX() - downX, dy = ev.getY() - downY;
                if (Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy) && canScrollHorizontally(dx < 0 ? 1 : -1)) {
                    userTouchScroll = true; return super.onInterceptTouchEvent(ev);
                }
                return false;
            }
            return super.onInterceptTouchEvent(ev);
        }
        @Override public boolean onTouchEvent(MotionEvent ev) { if (ev.getActionMasked() == MotionEvent.ACTION_MOVE) userTouchScroll = true; return super.onTouchEvent(ev); }
        @Override public boolean onGenericMotionEvent(MotionEvent ev) { userTouchScroll = true; return super.onGenericMotionEvent(ev); }
        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            super.onLayout(changed, l, t, r, b);
            if (pendingRestoreX >= 0 && pendingRestoreGen == bindGen) {
                int tx = pendingRestoreX; pendingRestoreX = -1;
                restoringScroll = true; scrollTo(tx, 0); restoringScroll = false;
            }
        }
        @Override protected void onScrollChanged(int l, int t, int oldl, int oldt) {
            super.onScrollChanged(l, t, oldl, oldt);
            if (!restoringScroll && onScrollXChanged != null) { lastSavedScrollX = l; onScrollXChanged.accept(l); }
        }
    }
}
