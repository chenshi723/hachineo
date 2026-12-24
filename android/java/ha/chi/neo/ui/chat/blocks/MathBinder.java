package ha.chi.neo.ui.chat.blocks;

import android.content.Context;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.chat.contract.BlockBinder;
import ha.chi.neo.ui.chat.contract.BlockHostCallbacks;
import ha.chi.neo.ui.model.MathBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.ParagraphTextView;
import ha.chi.neo.ui.widgets.RichTextFormatter;

import java.util.List;

/** 数学公式块独立绑定器（无框居中展示 + 横向滚动；复杂公式保留单机回退等宽排版并支持点击离线 KaTeX 预览）。 */
public final class MathBinder implements BlockBinder<MathBlock, LinearLayout> {
    private static final int[] EMPTY_RANGES = new int[0];

    private static final class StyleState {
        NativeTheme theme;
        boolean complex;
        boolean modeStyled;
        BlockHostCallbacks callbacks;
        MathBlock boundBlock;
        final View.OnClickListener complexClick = v -> {
            if (callbacks != null && boundBlock != null && boundBlock.complex()) {
                callbacks.onMathCardClick(boundBlock);
            }
        };
    }

    private NativeTheme theme;

    public MathBinder(NativeTheme theme) {
        this.theme = theme;
    }

    public void setTheme(NativeTheme theme) {
        this.theme = theme;
    }

    @Override
    public LinearLayout createContentView(Context ctx) {
        LinearLayout outer = new LinearLayout(ctx);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setPadding(0, theme.dp(2), 0, theme.dp(2));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(theme.dp(13), theme.dp(10), theme.dp(13), theme.dp(10));
        outer.setLayoutParams(lp);

        HorizontalScrollView scroll = new HorizontalScrollView(ctx);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setFillViewport(true);
        outer.addView(scroll, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout centerBox = new LinearLayout(ctx);
        centerBox.setOrientation(LinearLayout.VERTICAL);
        centerBox.setGravity(Gravity.CENTER_HORIZONTAL);
        scroll.addView(centerBox, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));

        ParagraphTextView formula = new ParagraphTextView(ctx);
        formula.setGravity(Gravity.CENTER_HORIZONTAL);
        formula.setIncludeFontPadding(false);
        formula.setTypeface(Typeface.SERIF);
        formula.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.readSp(theme.bodySp * 1.08f));
        formula.setLineSpacing(theme.dpF(2f), 1.15f);
        centerBox.addView(formula, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView action = new TextView(ctx);
        action.setIncludeFontPadding(false);
        action.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f * theme.fontScale));
        action.setTypeface(theme.uiTypeface);
        action.setGravity(Gravity.CENTER);
        action.setVisibility(View.GONE);
        centerBox.addView(action, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        getOrInitState(outer, scroll, centerBox, formula, action);
        return outer;
    }

    @Override
    public void bind(LinearLayout outer, MathBlock block, BlockBindContext ctx) {
        HorizontalScrollView scroll = (HorizontalScrollView) outer.getChildAt(0);
        LinearLayout centerBox = (LinearLayout) scroll.getChildAt(0);
        ParagraphTextView formula = (ParagraphTextView) centerBox.getChildAt(0);
        TextView action = (TextView) centerBox.getChildAt(1);
        StyleState state = getOrInitState(outer, scroll, centerBox, formula, action);

        state.callbacks = ctx.callbacks();
        state.boundBlock = block;

        boolean themeChanged = state.theme != theme;
        if (themeChanged) {
            outer.setPadding(0, theme.dp(2), 0, theme.dp(2));
            if (outer.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp) {
                mlp.setMargins(theme.dp(13), theme.dp(10), theme.dp(13), theme.dp(10));
            }
            formula.applyTheme(theme);
            action.setTypeface(theme.uiTypeface);
            action.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f * theme.fontScale));
            action.setTextColor(theme.tokens.fg3Decor);
        }
        formula.setOnRenderCrash(ctx.onRenderCrash());

        boolean complex = block.complex();
        boolean modeChanged = !state.modeStyled || state.complex != complex || themeChanged;

        if (complex) {
            if (modeChanged) {
                formula.setTypeface(theme.monoTypeface);
                formula.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(theme.bodySp * 0.9f));
                formula.setTextColor(theme.fgSub);
                action.setVisibility(View.GONE);
                outer.setClickable(true);
                formula.setClickable(true);
            }
            formula.setRichContent(block.tex(), EMPTY_RANGES, null);
        } else {
            if (modeChanged) {
                formula.setTypeface(Typeface.SERIF);
                formula.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.readSp(theme.bodySp * 1.08f));
                formula.setTextColor(theme.fg);
                action.setVisibility(View.GONE);
                outer.setClickable(false);
                formula.setClickable(false);
            }
            RichTextFormatter.Built built = RichTextFormatter.format(block.unicode(), block.spans(), theme);
            RichTextFormatter.bindToView(formula, built, ctx.onRenderCrash());
        }

        state.theme = theme;
        state.complex = complex;
        state.modeStyled = true;
    }

    @Override
    public void bindPayload(LinearLayout outer, MathBlock block, List<Object> payloads, BlockBindContext ctx) {
        if (BlockBindContext.isSelectionOnlyPayload(payloads)) return;
        bind(outer, block, ctx);
    }

    private static StyleState getOrInitState(
        LinearLayout outer,
        HorizontalScrollView scroll,
        LinearLayout centerBox,
        ParagraphTextView formula,
        TextView action
    ) {
        Object tag = outer.getTag();
        if (tag instanceof StyleState s) return s;
        StyleState s = new StyleState();
        outer.setBackground(null);
        outer.setOnClickListener(s.complexClick);
        centerBox.setOnClickListener(s.complexClick);
        formula.setOnClickListener(s.complexClick);
        action.setOnClickListener(s.complexClick);
        View.OnLongClickListener lc = v -> {
            if (s.callbacks != null && s.boundBlock != null) {
                s.callbacks.onLongPressMessage(s.boundBlock.msgId(), s.boundBlock.blockId(), -1);
            }
            return true;
        };
        outer.setOnLongClickListener(lc);
        scroll.setOnLongClickListener(lc);
        formula.setOnLongClickListener(lc);
        outer.setTag(s);
        return s;
    }
}
