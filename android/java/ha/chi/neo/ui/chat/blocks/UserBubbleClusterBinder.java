package ha.chi.neo.ui.chat.blocks;

import android.content.Context;
import android.graphics.Typeface;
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
import ha.chi.neo.ui.model.UserBubbleClusterBlock;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.ParagraphBindHelper;
import ha.chi.neo.ui.widgets.ParagraphTextView;
import ha.chi.neo.ui.widgets.RichTextFormatter;
import ha.chi.neo.ui.widgets.UserBubbleDrawable;
import ha.chi.neo.ui.widgets.UserBubbleHelper;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * 用户同条消息多段落单气泡绑定器（图 1：所有子段落共处一个右对齐 UserBubbleDrawable 内，消除阶梯锯齿）。
 */
public final class UserBubbleClusterBinder implements BlockBinder<UserBubbleClusterBlock, LinearLayout> {
    private static final class RowViews {
        final LinearLayout row;
        final TextView markerView;
        final ParagraphTextView tv;
        final ParagraphBindHelper.MarkerState markerState = new ParagraphBindHelper.MarkerState();
        final int[] lastMargins = new int[4];
        final int[] lastPad = new int[4];
        NativeTheme theme;
        float sizeSp;
        boolean bold;
        int textColor;
        int maxWidthPx = Integer.MAX_VALUE;
        Object cachedMetricsParams;
        Runnable onRenderCrash;

        RowViews(LinearLayout row, TextView markerView, ParagraphTextView tv) {
            this.row = row;
            this.markerView = markerView;
            this.tv = tv;
        }
    }

    private static final class ClusterState {
        final UserBubbleDrawable userBg = new UserBubbleDrawable();
        final int[] lastMargins = new int[4];
        final int[] lastBoxPad = new int[4];
        final int[] lastBubblePad = new int[4];
        final List<RowViews> rows = new ArrayList<>();
        NativeTheme theme;
        float fontScale;
        String skin = "";
        boolean rtl;
        BlockHostCallbacks callbacks;
        String msgId = "";
        String blockId = "";
        List<ParagraphBlock> items = List.of();
        final Consumer<String> linkHandler = url -> {
            if (callbacks != null) callbacks.onLinkClick(url);
        };
        final View.OnLongClickListener longPress = v -> {
            if (callbacks != null && !msgId.isEmpty()) {
                callbacks.onLongPressMessage(msgId, blockId, resolveTouchOffset(v));
            }
            return true;
        };

        int resolveTouchOffset(View v) {
            int n = Math.min(items.size(), rows.size());
            int base = 0;
            for (int i = 0; i < n; i++) {
                ParagraphBlock item = items.get(i);
                RowViews rv = rows.get(i);
                if (v == rv.tv) {
                    int off = rv.tv.lastTouchCharOffset();
                    if (off < 0) off = 0;
                    if (!item.marker().isEmpty()) off += item.marker().length() + 1;
                    return base + off;
                }
                if (v == rv.row) return base;
                base += item.fallbackPlainText().length() + 1;
            }
            return -1;
        }
    }

    private NativeTheme theme;

    public UserBubbleClusterBinder(NativeTheme theme) {
        this.theme = theme;
    }

    public void setTheme(NativeTheme theme) {
        this.theme = theme;
    }

    @Override
    public LinearLayout createContentView(Context ctx) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.END);
        int padH = UserBubbleHelper.boxPadH(theme);
        box.setPadding(padH, 0, padH, 0);
        LinearLayout.LayoutParams boxLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        int mt = UserBubbleHelper.marginTop(theme, false);
        int mb = UserBubbleHelper.marginBottom(theme, false);
        boxLp.setMargins(0, mt, 0, mb);
        box.setLayoutParams(boxLp);

        LinearLayout bubble = new LinearLayout(ctx);
        bubble.setOrientation(LinearLayout.VERTICAL);
        bubble.setGravity(Gravity.START);
        int bPadL = UserBubbleHelper.innerPadH(theme);
        int bPadT = UserBubbleHelper.innerPadTop(theme, false);
        int bPadR = UserBubbleHelper.innerPadRight(theme);
        int bPadB = UserBubbleHelper.innerPadBottom(theme, false);
        bubble.setPadding(bPadL, bPadT, bPadR, bPadB);
        box.addView(bubble, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        ClusterState state = new ClusterState();
        state.theme = theme;
        state.fontScale = theme.fontScale;
        state.skin = theme.skin;
        state.lastBoxPad[0] = padH; state.lastBoxPad[2] = padH;
        state.lastMargins[1] = mt; state.lastMargins[3] = mb;
        state.lastBubblePad[0] = bPadL; state.lastBubblePad[1] = bPadT;
        state.lastBubblePad[2] = bPadR; state.lastBubblePad[3] = bPadB;
        UserBubbleHelper.applyBackground(state.userBg, theme, false, false, false);
        bubble.setBackground(state.userBg);
        box.setOnLongClickListener(state.longPress);
        bubble.setOnLongClickListener(state.longPress);
        box.setTag(state);
        return box;
    }

    @Override
    public void bind(LinearLayout box, UserBubbleClusterBlock block, BlockBindContext ctx) {
        ClusterState state = (ClusterState) box.getTag();
        LinearLayout bubble = (LinearLayout) box.getChildAt(0);
        state.callbacks = ctx.callbacks();
        state.msgId = block.msgId();
        state.blockId = block.blockId();
        List<ParagraphBlock> items = block.items();
        state.items = items;

        boolean rtl = UserBubbleHelper.isRtl(box);
        boolean themeChanged = state.theme != theme
            || Float.compare(state.fontScale, theme.fontScale) != 0
            || !Objects.equals(state.skin, theme.skin);

        if (themeChanged || state.rtl != rtl) {
            UserBubbleHelper.applyBackground(state.userBg, theme, false, false, rtl);
            bubble.setBackground(state.userBg);
            bubble.invalidate();
            int padH = UserBubbleHelper.boxPadH(theme);
            ParagraphBindHelper.applyPadding(box, state.lastBoxPad, padH, 0, padH, 0);
            ParagraphBindHelper.applyMargins(box, state.lastMargins, 0,
                UserBubbleHelper.marginTop(theme, false), 0, UserBubbleHelper.marginBottom(theme, false));
            ParagraphBindHelper.applyPadding(bubble, state.lastBubblePad,
                UserBubbleHelper.innerPadH(theme), UserBubbleHelper.innerPadTop(theme, false),
                UserBubbleHelper.innerPadRight(theme), UserBubbleHelper.innerPadBottom(theme, false));
            state.theme = theme;
            state.fontScale = theme.fontScale;
            state.skin = theme.skin;
            state.rtl = rtl;
        }

        int baseMaxW = UserBubbleHelper.computeBubbleTextMaxWidthPx(box, theme);
        int n = items.size();
        ensureRowPool(bubble, state, n);
        int userColor = UserBubbleHelper.userTextColor(theme);

        for (int i = 0; i < n; i++) {
            ParagraphBlock item = items.get(i);
            RowViews rv = state.rows.get(i);
            if (rv.row.getVisibility() != View.VISIBLE) rv.row.setVisibility(View.VISIBLE);

            String variant = item.variant();
            boolean isList = "list".equals(variant) || "task".equals(variant);
            boolean isHeading = "heading".equals(variant);
            int padL = isList ? theme.dp(item.indent() * 16 + 4) : 0;
            ParagraphBindHelper.applyPadding(rv.row, rv.lastPad, padL, 0, 0, 0);

            int topM = (i > 0 && isHeading) ? theme.dp(4) : 0;
            int botM = 0;
            if (i < n - 1) {
                String nextVar = items.get(i + 1).variant();
                boolean nextList = "list".equals(nextVar) || "task".equals(nextVar);
                if (isList && nextList) botM = theme.dp(3);
                else if (isHeading) botM = theme.dp(6);
                else botM = theme.dp(10);
            }
            ParagraphBindHelper.applyMargins(rv.row, rv.lastMargins, 0, topM, 0, botM);

            if (rv.theme != theme) {
                rv.tv.applyTheme(theme);
                rv.markerState.styled = false;
            }
            if (rv.onRenderCrash != ctx.onRenderCrash()) {
                rv.onRenderCrash = ctx.onRenderCrash();
                rv.tv.setOnRenderCrash(rv.onRenderCrash);
            }

            float sp = UserBubbleHelper.textSizeSpForParagraph(theme, variant, item.level()) * NativeFontLoader.uiFontSizeAdjust();
            boolean fontChanged = rv.theme != theme || Float.compare(rv.sizeSp, sp) != 0 || rv.bold != isHeading;
            if (rv.textColor != userColor) {
                rv.textColor = userColor;
                rv.tv.setTextColor(userColor);
            }
            if (Float.compare(rv.sizeSp, sp) != 0) {
                rv.sizeSp = sp;
                rv.tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
            }
            if (fontChanged) {
                rv.bold = isHeading;
                if (isHeading) rv.tv.setTypeface(theme.uiBoldTypeface);
                else rv.tv.setTypeface(theme.uiTypeface, Typeface.NORMAL);
                ParagraphBindHelper.applyCssLineBase(rv.tv);
                rv.tv.setLetterSpacing(0f);
                rv.theme = theme;
                if (Build.VERSION.SDK_INT >= 28) {
                    rv.cachedMetricsParams = rv.tv.getTextMetricsParams();
                }
            } else if (Build.VERSION.SDK_INT >= 28 && rv.cachedMetricsParams == null) {
                rv.cachedMetricsParams = rv.tv.getTextMetricsParams();
            }

            int rowMaxW = Math.max(1, baseMaxW - padL - (isList ? theme.dp(18) : 0));
            if (rv.maxWidthPx != rowMaxW) {
                rv.maxWidthPx = rowMaxW;
                rv.tv.setMaxWidth(rowMaxW);
            }

            ParagraphBindHelper.bindUserClusterMarker(rv.markerView, rv.markerState, theme, variant, item.marker());
            int[] sel = UserBubbleHelper.sliceClusterSelection(items, i, ctx.selectionStart(), ctx.selectionEnd());
            float cssSp = UserBubbleHelper.textSizeSpForParagraph(theme, variant, item.level());
            int lhPx = RichTextFormatter.computeLineHeightPx(
                theme, cssSp, isHeading ? 1.35f : RichTextFormatter.cssLineHeightRatio(false));
            ParagraphBindHelper.bindRichTextAndSelection(
                rv.tv, item.text(), item.spans(), theme, rv.cachedMetricsParams,
                ctx.onRenderCrash(), sel[0], sel[1], state.linkHandler, lhPx, false
            );
        }

        int keepMax = Math.max(n, 6);
        if (state.rows.size() > keepMax) trimRowPool(bubble, state, keepMax);
        for (int i = n; i < state.rows.size(); i++) {
            RowViews rv = state.rows.get(i);
            if (rv.row.getVisibility() != View.GONE) rv.row.setVisibility(View.GONE);
        }
    }

    @Override
    public void unbind(LinearLayout box) {
        if (!(box.getTag() instanceof ClusterState state)) return;
        LinearLayout bubble = (LinearLayout) box.getChildAt(0);
        trimRowPool(bubble, state, 6);
        state.callbacks = null;
        state.items = List.of();
        state.msgId = "";
        state.blockId = "";
    }

    private static void trimRowPool(LinearLayout bubble, ClusterState state, int keepMax) {
        while (state.rows.size() > keepMax) {
            RowViews removed = state.rows.remove(state.rows.size() - 1);
            removed.tv.setOnRenderCrash(null);
            removed.onRenderCrash = null;
            bubble.removeView(removed.row);
        }
    }

    @Override
    public void bindPayload(LinearLayout box, UserBubbleClusterBlock block, List<Object> payloads, BlockBindContext ctx) {
        if (BlockBindContext.isSelectionOnlyPayload(payloads)) {
            ClusterState state = (ClusterState) box.getTag();
            List<ParagraphBlock> items = block.items();
            int n = Math.min(items.size(), state.rows.size());
            for (int i = 0; i < n; i++) {
                int[] sel = UserBubbleHelper.sliceClusterSelection(items, i, ctx.selectionStart(), ctx.selectionEnd());
                state.rows.get(i).tv.setSelectionRange(sel[0], sel[1]);
            }
            return;
        }
        bind(box, block, ctx);
    }

    private void ensureRowPool(LinearLayout bubble, ClusterState state, int needed) {
        Context ctx = bubble.getContext();
        while (state.rows.size() < needed) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.START);
            row.setOnLongClickListener(state.longPress);

            TextView markerView = new TextView(ctx);
            markerView.setVisibility(View.GONE);
            markerView.setIncludeFontPadding(false);
            markerView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(theme.bodySp));
            ParagraphBindHelper.applyCssLineBase(markerView);
            markerView.setTypeface(theme.uiTypeface, Typeface.NORMAL);
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            mlp.setMarginEnd(theme.dp(7));
            row.addView(markerView, mlp);

            ParagraphTextView tv = new ParagraphTextView(ctx);
            tv.applyTheme(theme);
            tv.setTextColor(UserBubbleHelper.userTextColor(theme));
            tv.setTypeface(theme.uiTypeface, Typeface.NORMAL);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(theme.bodySp));
            ParagraphBindHelper.applyCssLineBase(tv);
            tv.setOnLongClickListener(state.longPress);
            row.addView(tv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

            bubble.addView(row, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            state.rows.add(new RowViews(row, markerView, tv));
        }
    }
}
