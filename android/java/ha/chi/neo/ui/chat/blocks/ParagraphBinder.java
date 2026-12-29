package ha.chi.neo.ui.chat.blocks;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.chat.contract.BlockBinder;
import ha.chi.neo.ui.chat.contract.BlockHostCallbacks;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.ParagraphBindHelper;
import ha.chi.neo.ui.widgets.ParagraphTextView;
import ha.chi.neo.ui.widgets.RichTextFormatter;
import ha.chi.neo.ui.widgets.UserBubbleDrawable;
import ha.chi.neo.ui.widgets.UserBubbleHelper;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/** 富文本段落 / 标题 / 引用 / 列表 / 任务清单绑定器（独立积木）。 */
public final class ParagraphBinder implements BlockBinder<ParagraphBlock, LinearLayout> {
    private static final class StyleState {
        final GradientDrawable quoteBg = new GradientDrawable();
        final GradientDrawable quoteBarBg = new GradientDrawable();
        final UserBubbleDrawable userBg = new UserBubbleDrawable();
        final ParagraphBindHelper.MarkerState markerState = new ParagraphBindHelper.MarkerState();
        final int[] lastMargins = new int[4];
        final int[] lastBoxPad = new int[4];
        final int[] lastBubblePad = new int[4];
        NativeTheme theme;
        float fontScale;
        boolean useSerif;
        String skin = "";
        boolean rtl;
        String variant;
        boolean isUser;
        boolean joinPrev;
        boolean joinNext;
        int indent;
        int level;
        boolean dotMarker;
        String lastMarker = "";
        boolean lastChecked;
        int lineHeightPx;
        int bgMode; // 0=none, 1=quote, 2=user
        boolean quoteBarVisible;
        int quoteBarColor;
        float quoteBarRadius = -1f;
        int lastBoxGravity = Gravity.START;
        boolean userBubbleMode;
        int lastMaxWidthPx = Integer.MAX_VALUE;
        int tvTextColor;
        float tvTextSizeSp = 14.5f;
        int tvStyle; // 0=body, 1=bold
        Object cachedMetricsParams;
        Runnable onRenderCrash;
        BlockHostCallbacks callbacks;
        String msgId = "";
        String blockId = "";
        String marker = "";
        final Consumer<String> linkHandler = url -> {
            if (callbacks != null) callbacks.onLinkClick(url);
        };
    }

    private NativeTheme theme;

    public ParagraphBinder(NativeTheme theme) {
        this.theme = theme;
    }

    public void setTheme(NativeTheme theme) {
        this.theme = theme;
    }

    /** 纯 JVM 可测用户气泡最大宽（Web 同步：容器宽 85%，封顶 maxCapPx / 680dp）。 */
    public static int computeUserBubbleMaxWidthPx(int containerWidthPx, int maxCapPx) {
        return UserBubbleHelper.computeUserBubbleMaxWidthPx(containerWidthPx, maxCapPx);
    }

    /** 纯 JVM 可测字体族判定：助手段落与引用块走 readTypeface，其余用户气泡走 uiTypeface。 */
    public static boolean usesReadFont(boolean isUser, String variant) {
        return !isUser || "quote".equals(variant);
    }

    /** 纯 JVM 可测复用期字体刷新守卫：主题变更或用户/引用字体族切换时刷新 Typeface。 */
    public static boolean shouldRefreshTypeface(
        boolean themeChanged, boolean prevIsUser, String prevVariant, boolean isUser, String variant
    ) {
        return themeChanged || usesReadFont(prevIsUser, prevVariant) != usesReadFont(isUser, variant);
    }

    @Override
    public LinearLayout createContentView(Context ctx) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setBaselineAligned(false);
        box.setGravity(Gravity.START);
        int padH = theme.dp(13);
        int padT = theme.dp(4);
        int padB = theme.dp(6);
        box.setPadding(padH, padT, padH, padB);
        box.setLayoutParams(new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View quoteBar = new View(ctx);
        quoteBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(theme.dp(3), LinearLayout.LayoutParams.MATCH_PARENT);
        qlp.setMarginEnd(theme.dp(10));
        box.addView(quoteBar, qlp);

        TextView markerView = new TextView(ctx);
        markerView.setVisibility(View.GONE);
        markerView.setIncludeFontPadding(false);
        float bodyReadSp = theme.readSp(theme.bodySp);
        float readLetterSp = NativeFontLoader.readLetterSpacing(theme.useSerif);
        markerView.setTextSize(TypedValue.COMPLEX_UNIT_SP, bodyReadSp);
        ParagraphBindHelper.applyCssLineBase(markerView);
        markerView.setLetterSpacing(readLetterSp);
        markerView.setTypeface(theme.readTypeface, Typeface.NORMAL);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.setMarginEnd(theme.dp(9));
        box.addView(markerView, mlp);

        LinearLayout bubble = new LinearLayout(ctx);
        bubble.setOrientation(LinearLayout.VERTICAL);
        box.addView(bubble, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        ParagraphTextView tv = new ParagraphTextView(ctx);
        tv.setIncludeFontPadding(false);
        tv.applyTheme(theme);
        tv.setTextColor(theme.fg);
        tv.setTypeface(theme.readTypeface, Typeface.NORMAL);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, bodyReadSp);
        ParagraphBindHelper.applyCssLineBase(tv);
        tv.setLetterSpacing(readLetterSp);
        tv.setMaxWidth(Integer.MAX_VALUE);
        bubble.addView(tv, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        StyleState s = getOrInitState(box, bubble, tv);
        quoteBar.setBackground(s.quoteBarBg);
        s.theme = theme;
        s.fontScale = theme.fontScale;
        s.useSerif = theme.useSerif;
        s.skin = theme.skin;
        s.variant = "body"; s.isUser = false; s.bgMode = 0;
        s.lastBoxPad[0] = padH; s.lastBoxPad[1] = padT; s.lastBoxPad[2] = padH; s.lastBoxPad[3] = padB;
        s.tvTextColor = theme.fg; s.tvTextSizeSp = bodyReadSp; s.tvStyle = 0;
        s.lineHeightPx = RichTextFormatter.computeLineHeightPx(
            theme, theme.bodySp, RichTextFormatter.cssLineHeightRatio(theme.useSerif));
        if (Build.VERSION.SDK_INT >= 28) {
            s.cachedMetricsParams = tv.getTextMetricsParams();
            RichTextFormatter.registerMetricsParams(RichTextFormatter.STYLE_BODY, s.cachedMetricsParams);
        }
        return box;
    }

    @Override
    public void bind(LinearLayout box, ParagraphBlock block, BlockBindContext ctx) {
        View quoteBar = box.getChildAt(0);
        TextView markerView = (TextView) box.getChildAt(1);
        LinearLayout bubble = (LinearLayout) box.getChildAt(2);
        ParagraphTextView tv = (ParagraphTextView) bubble.getChildAt(0);
        StyleState state = getOrInitState(box, bubble, tv);

        state.callbacks = ctx.callbacks();
        state.msgId = block.msgId();
        state.blockId = block.blockId();
        state.marker = block.marker();

        boolean rtl = UserBubbleHelper.isRtl(box);
        boolean themeChanged = state.theme != theme
            || Float.compare(state.fontScale, theme.fontScale) != 0
            || state.useSerif != theme.useSerif
            || !Objects.equals(state.skin, theme.skin);
        if (themeChanged) {
            tv.applyTheme(theme);
            if (state.theme == null
                || Float.compare(state.fontScale, theme.fontScale) != 0
                || state.useSerif != theme.useSerif
                || Float.compare(state.theme.bodySp, theme.bodySp) != 0) {
                state.markerState.styled = false;
            }
        }
        if (state.onRenderCrash != ctx.onRenderCrash()) {
            state.onRenderCrash = ctx.onRenderCrash();
            tv.setOnRenderCrash(state.onRenderCrash);
        }

        boolean isUser = "user".equals(block.role());
        String variant = block.variant();
        boolean joinPrev = isUser && !"quote".equals(variant) && ctx.joinPrev();
        boolean joinNext = isUser && !"quote".equals(variant) && ctx.joinNext();
        int indent = block.indent();
        int level = block.level();
        boolean dotMarker = "•".equals(block.marker());

        boolean styleChanged = themeChanged
            || state.rtl != rtl
            || state.isUser != isUser
            || state.joinPrev != joinPrev
            || state.joinNext != joinNext
            || state.indent != indent
            || state.level != level
            || state.dotMarker != dotMarker
            || !Objects.equals(state.variant, variant);

        if (styleChanged) {
            boolean nextUserBubble = isUser && !"quote".equals(variant);
            int nextBoxGravity = nextUserBubble ? Gravity.END : Gravity.START;
            int nextBgMode;
            int nPadL, nPadT, nPadR, nPadB;
            int nbPadL = 0, nbPadT = 0, nbPadR = 0, nbPadB = 0;
            int nTextColor;
            float nTextSizeSp;
            int nStyle;

            if ("quote".equals(variant)) {
                boolean quoteCard = theme.tokens.rules.blockquoteHasCard();
                setVisibilityIfChanged(quoteBar, true, state);
                float barRadius = UserBubbleHelper.quoteBarCornerPx(theme);
                if (state.quoteBarColor != theme.quoteBar || Float.compare(state.quoteBarRadius, barRadius) != 0) {
                    state.quoteBarColor = theme.quoteBar;
                    state.quoteBarRadius = barRadius;
                    UserBubbleHelper.applyQuoteBarBackground(state.quoteBarBg, theme, theme.quoteBar);
                    if (quoteBar.getBackground() != state.quoteBarBg) {
                        quoteBar.setBackground(state.quoteBarBg);
                    }
                }
                LinearLayout.LayoutParams qlp = (LinearLayout.LayoutParams) quoteBar.getLayoutParams();
                int barWidth = theme.dp(3);
                int barGap = theme.dp(quoteCard ? 10 : 12);
                if (qlp.width != barWidth || qlp.getMarginEnd() != barGap) {
                    qlp.width = barWidth;
                    qlp.setMarginEnd(barGap);
                    quoteBar.setLayoutParams(qlp);
                }
                if (quoteCard) {
                    nextBgMode = 1;
                    int qPadV = ParagraphBindHelper.blockquotePadV(theme);
                    nPadL = theme.dp(12); nPadT = qPadV; nPadR = theme.dp(14); nPadB = qPadV;
                    ParagraphBindHelper.applyMargins(box, state.lastMargins, theme.dp(13), theme.dp(4), theme.dp(13), theme.dp(6));
                } else {
                    nextBgMode = 0;
                    int qPadV = ParagraphBindHelper.blockquotePadV(theme);
                    nPadL = theme.dp(13); nPadT = 0; nPadR = theme.dp(13); nPadB = 0;
                    nbPadT = qPadV; nbPadB = qPadV;
                    ParagraphBindHelper.applyMargins(box, state.lastMargins, 0, theme.dp(4), 0, theme.dp(4));
                }
                nTextColor = theme.fgSub; nStyle = 0;
                nTextSizeSp = theme.readSp(UserBubbleHelper.textSizeSpForParagraph(theme, variant, level));
            } else if (isUser) {
                setVisibilityIfChanged(quoteBar, false, state);
                nextBgMode = 0;
                nPadL = UserBubbleHelper.boxPadH(theme); nPadT = 0; nPadR = UserBubbleHelper.boxPadH(theme); nPadB = 0;
                nbPadL = UserBubbleHelper.innerPadH(theme); nbPadT = UserBubbleHelper.innerPadTop(theme, joinPrev);
                nbPadR = UserBubbleHelper.innerPadRight(theme); nbPadB = UserBubbleHelper.innerPadBottom(theme, joinNext);
                ParagraphBindHelper.applyMargins(box, state.lastMargins, 0, UserBubbleHelper.marginTop(theme, joinPrev),
                    0, UserBubbleHelper.marginBottom(theme, joinNext));
                nTextColor = UserBubbleHelper.userTextColor(theme); nStyle = 0;
                nTextSizeSp = theme.uiSp(theme.bodySp);
                if (NativeFontLoader.uiFontSizeAdjust() != NativeTheme.UI_SIZE_ADJUST) {
                    nTextSizeSp = theme.bodySp * NativeFontLoader.uiFontSizeAdjust();
                }
            } else {
                setVisibilityIfChanged(quoteBar, false, state);
                nextBgMode = 0;
                ParagraphBindHelper.applyMargins(box, state.lastMargins, 0, 0, 0, 0);
                int padH = theme.dp(13);
                boolean isList = "list".equals(variant) || "task".equals(variant);
                int padTop = isList ? ParagraphBindHelper.listItemPadTop(theme) : theme.dp(4);
                int padBot = isList ? ParagraphBindHelper.listItemPadBottom(theme) : theme.dp(6);
                int extraLeft = isList ? theme.dp(ParagraphBindHelper.listExtraLeftDp(indent, block.marker())) : 0;

                nTextSizeSp = theme.readSp(UserBubbleHelper.textSizeSpForParagraph(theme, variant, level));
                boolean isHeading = "heading".equals(variant);
                nStyle = isHeading ? 1 : 0;
                nTextColor = isHeading ? theme.tokens.rules.strongTextInk(theme.dark) : theme.fg;
                nPadL = padH + extraLeft; nPadR = padH;
                nPadT = isHeading ? theme.dp(level <= 2 ? 16 : 15) : padTop;
                nPadB = isHeading ? theme.dp(6) : padBot;
            }

            if (state.lastBoxGravity != nextBoxGravity) {
                state.lastBoxGravity = nextBoxGravity;
                box.setGravity(nextBoxGravity);
            }
            state.bgMode = nextBgMode;
            ParagraphBindHelper.applyBubbleChrome(box, bubble, tv, state.quoteBg, state.userBg,
                nextUserBubble, nextBgMode, isUser, variant, joinPrev, joinNext, rtl, theme);
            if (state.userBubbleMode != nextUserBubble) {
                state.userBubbleMode = nextUserBubble;
                UserBubbleHelper.updateBubbleModeLayoutParams(bubble, tv, nextUserBubble);
            }
            ParagraphBindHelper.applyPadding(box, state.lastBoxPad, nPadL, nPadT, nPadR, nPadB);
            ParagraphBindHelper.applyPadding(bubble, state.lastBubblePad, nbPadL, nbPadT, nbPadR, nbPadB);
            if (state.tvTextColor != nTextColor) {
                state.tvTextColor = nTextColor;
                tv.setTextColor(nTextColor);
            }
            boolean useRead = usesReadFont(isUser, variant);
            boolean tfRoleChanged = shouldRefreshTypeface(false, state.isUser, state.variant, isUser, variant);
            boolean typoChanged = state.theme == null
                || state.theme.uiTypeface != theme.uiTypeface
                || state.theme.readTypeface != theme.readTypeface
                || Float.compare(state.fontScale, theme.fontScale) != 0
                || state.useSerif != theme.useSerif
                || Float.compare(state.theme.bodySp, theme.bodySp) != 0;
            boolean refreshTypeface = shouldRefreshTypeface(typoChanged, state.isUser, state.variant, isUser, variant);
            boolean tvFontChanged = refreshTypeface || state.tvTextSizeSp != nTextSizeSp || state.tvStyle != nStyle;
            if (state.tvTextSizeSp != nTextSizeSp) {
                state.tvTextSizeSp = nTextSizeSp;
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, nTextSizeSp);
            }
            if (state.tvStyle != nStyle || refreshTypeface) {
                state.tvStyle = nStyle;
                if (nStyle == 1) tv.setTypeface((!isUser || "quote".equals(variant)) ? theme.readBoldTypeface : theme.uiBoldTypeface);
                else tv.setTypeface((!isUser || "quote".equals(variant)) ? theme.readTypeface : theme.uiTypeface, Typeface.NORMAL);
            }
            if ((typoChanged || tfRoleChanged) && shouldRefreshTypeface(themeChanged, state.isUser, state.variant, isUser, variant)) {
                ParagraphBindHelper.applyCssLineBase(tv);
                tv.setLetterSpacing(NativeFontLoader.readLetterSpacing(useRead && theme.useSerif));
            }
            float cssSp = (isUser && !"quote".equals(variant))
                ? theme.bodySp
                : UserBubbleHelper.textSizeSpForParagraph(theme, variant, level);
            float lhRatio = "heading".equals(variant)
                ? 1.35f
                : RichTextFormatter.cssLineHeightRatio(useRead && theme.useSerif);
            state.lineHeightPx = RichTextFormatter.computeLineHeightPx(theme, cssSp, lhRatio);
            if (Build.VERSION.SDK_INT >= 28 && (tvFontChanged || state.cachedMetricsParams == null)) {
                state.cachedMetricsParams = tv.getTextMetricsParams();
                int sk = RichTextFormatter.metricsStyleKeyForParagraph(block.role(), variant, level);
                RichTextFormatter.registerMetricsParams(sk, state.cachedMetricsParams);
            }

            state.theme = theme; state.fontScale = theme.fontScale; state.useSerif = theme.useSerif;
            state.skin = theme.skin; state.rtl = rtl; state.variant = variant;
            state.isUser = isUser; state.joinPrev = joinPrev; state.joinNext = joinNext;
            state.indent = indent; state.level = level; state.dotMarker = dotMarker;
        }
        int nextMaxW = (isUser && !"quote".equals(variant)) ? UserBubbleHelper.computeMaxWidthPx(box, theme) : Integer.MAX_VALUE;
        if (state.lastMaxWidthPx != nextMaxW) {
            state.lastMaxWidthPx = nextMaxW;
            tv.setMaxWidth(nextMaxW);
        }

        ParagraphBindHelper.bindMarker(markerView, state.markerState, theme, variant, isUser, block.marker(), block.checked(), indent);
        state.lastMarker = block.marker();
        state.lastChecked = block.checked();
        boolean serifMode = usesReadFont(isUser, variant) && theme.useSerif;
        ParagraphBindHelper.bindRichTextAndSelection(tv, block.text(), block.spans(), theme, state.cachedMetricsParams,
            ctx.onRenderCrash(), ctx.selectionStart(), ctx.selectionEnd(), state.linkHandler,
            state.lineHeightPx, serifMode);
    }

    @Override
    public void bindPayload(LinearLayout box, ParagraphBlock block, List<Object> payloads, BlockBindContext ctx) {
        if (BlockBindContext.isSelectionOnlyPayload(payloads)) {
            LinearLayout bubble = (LinearLayout) box.getChildAt(2);
            ParagraphTextView tv = (ParagraphTextView) bubble.getChildAt(0);
            tv.setSelectionRange(ctx.selectionStart(), ctx.selectionEnd());
            return;
        }
        if (BlockBindContext.isStreamRevealOnlyPayload(payloads)) {
            LinearLayout bubble = (LinearLayout) box.getChildAt(2);
            ParagraphTextView tv = (ParagraphTextView) bubble.getChildAt(0);
            StyleState state = getOrInitState(box, bubble, tv);
            boolean isUser = "user".equals(block.role());
            String variant = block.variant();
            if (state.theme == theme
                    && Float.compare(state.fontScale, theme.fontScale) == 0
                    && state.useSerif == theme.useSerif
                    && Objects.equals(state.skin, theme.skin)
                    && state.isUser == isUser && Objects.equals(state.variant, variant)
                    && state.level == block.level() && state.indent == block.indent()
                    && state.dotMarker == "•".equals(block.marker())
                    && Objects.equals(state.lastMarker, block.marker())
                    && state.lastChecked == block.checked()) {
                state.callbacks = ctx.callbacks();
                state.msgId = block.msgId();
                state.blockId = block.blockId();
                state.marker = block.marker();
                if (state.onRenderCrash != ctx.onRenderCrash()) {
                    state.onRenderCrash = ctx.onRenderCrash();
                    tv.setOnRenderCrash(state.onRenderCrash);
                }
                boolean serifMode = usesReadFont(isUser, variant) && theme.useSerif;
                ParagraphBindHelper.bindRichTextAndSelectionStreaming(
                    tv, block.text(), block.spans(), theme,
                    ctx.selectionStart(), ctx.selectionEnd(), state.linkHandler,
                    state.lineHeightPx, serifMode
                );
                return;
            }
        }
        bind(box, block, ctx);
    }

    private static void setVisibilityIfChanged(View quoteBar, boolean visible, StyleState state) {
        if (state.quoteBarVisible != visible) {
            state.quoteBarVisible = visible;
            quoteBar.setVisibility(visible ? View.VISIBLE : View.GONE);
        }
    }

    private static StyleState getOrInitState(LinearLayout box, LinearLayout bubble, ParagraphTextView tv) {
        Object tag = box.getTag();
        if (tag instanceof StyleState s) return s;
        StyleState s = new StyleState();
        ParagraphBindHelper.attachLongPress(box, bubble, tv, v -> {
            if (s.callbacks == null) return;
            int off = (v == tv) ? tv.lastTouchCharOffset() : -1;
            if (off >= 0 && !s.marker.isEmpty()) off += s.marker.length() + 1;
            s.callbacks.onLongPressMessage(s.msgId, s.blockId, off);
        });
        box.setTag(s);
        return s;
    }

    /** 纯 JVM 可测边距变更重排守卫：仅当已布局且已挂载的视图真正发生边距变化时才触发 requestLayout。 */
    public static boolean shouldRequestLayoutOnMarginChange(boolean changed, boolean isLaidOut, boolean isAttached) {
        return UserBubbleHelper.shouldRequestLayoutOnMarginChange(changed, isLaidOut, isAttached);
    }
}
