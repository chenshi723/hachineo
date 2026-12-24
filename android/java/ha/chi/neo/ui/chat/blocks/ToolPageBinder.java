package ha.chi.neo.ui.chat.blocks;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.chat.contract.BlockBinder;
import ha.chi.neo.ui.chat.contract.BlockHostCallbacks;
import ha.chi.neo.ui.model.ToolPageBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.ToolGroupHeadHelper;

import java.util.List;

/**
 * 展开态工具组翻页行绑定器（1:1 对齐 Web .tgroup:not(.single) .tg-body > .ts-older.tg-page）：
 * - 复用外层 14dp 边距 + 12dp 缩进 + 1px 左侧导引线 + 8dp 内距，与上下步骤行导引线无缝相连；
 * - 靠左 11.5sp 次级灰字 + 1px 底部分隔线（--tool-sep），无多余白块。
 */
public final class ToolPageBinder implements BlockBinder<ToolPageBlock, LinearLayout> {
    private static final class RowState {
        final ToolGroupHeadHelper.LeftLineDrawable guideLineBg = new ToolGroupHeadHelper.LeftLineDrawable();
        final LinearLayout guidedRow;
        final TextView label;
        final View bottomSep;
        NativeTheme theme;
        BlockHostCallbacks callbacks;
        ToolPageBlock boundButton;
        boolean hasOlderMode;
        boolean lastOlder;
        boolean lastEnabled;
        String lastText = "";

        RowState(LinearLayout guidedRow, TextView label, View bottomSep) {
            this.guidedRow = guidedRow;
            this.label = label;
            this.bottomSep = bottomSep;
        }
    }

    private NativeTheme theme;

    public ToolPageBinder(NativeTheme theme) { this.theme = theme; }
    public void setTheme(NativeTheme theme) { this.theme = theme; }

    public static String formatLabel(ToolPageBlock button) {
        if (button == null) return "";
        if (button.older()) {
            return NativeTheme.f("更早的 {0} 步", button.remaining());
        }
        return NativeTheme.t("下一步") + " · " + NativeTheme.f("{0} 个步骤", button.remaining());
    }

    @Override
    public LinearLayout createContentView(Context ctx) {
        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        wrap.setPaddingRelative(theme.dp(14), 0, theme.dp(14), 0);

        LinearLayout guidedRow = new LinearLayout(ctx);
        guidedRow.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        glp.setMarginStart(theme.dp(12));
        wrap.addView(guidedRow, glp);

        TextView label = new TextView(ctx);
        label.setIncludeFontPadding(false);
        label.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        label.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        label.setSingleLine(false);
        label.setMinimumHeight(0);
        guidedRow.addView(label, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View bottomSep = new View(ctx);
        guidedRow.addView(bottomSep, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, theme.borderPx(1f)));

        RowState state = new RowState(guidedRow, label, bottomSep);
        guidedRow.setBackground(state.guideLineBg);
        label.setOnClickListener(v -> {
            if (state.callbacks != null && state.boundButton != null && state.boundButton.remaining() > 0) {
                state.callbacks.onToolPage(state.boundButton);
            }
        });
        wrap.setTag(state);
        return wrap;
    }

    @Override
    public void bind(LinearLayout wrap, ToolPageBlock button, BlockBindContext ctx) {
        RowState state = (RowState) wrap.getTag();
        state.callbacks = ctx != null ? ctx.callbacks() : null;
        state.boundButton = button;

        boolean older = button.older();
        boolean themeChanged = state.theme != theme;
        if (themeChanged) {
            state.theme = theme;
            state.guideLineBg.configure(
                theme.tokens.rules.toolCardBorderColor(theme.tokens, theme.dark),
                theme.borderPx(1f)
            );
            state.label.setTypeface(theme.uiTypeface);
            state.label.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
            state.label.setTextColor(theme.tokens.fg3Decor);
            state.label.setPaddingRelative(theme.dp(18), theme.dp(6), theme.dp(18), theme.dp(6));
            state.label.setBackground(new RippleDrawable(
                ColorStateList.valueOf((theme.fg & 0x00FFFFFF) | (theme.dark ? 0x22000000 : 0x16000000)),
                null,
                new ColorDrawable(Color.WHITE)
            ));
            int sepColor = theme.tokens.rules.isSoftTonal() ? theme.tokens.bg4 : theme.tokens.bg3;
            state.bottomSep.setBackgroundColor(sepColor);
            ViewGroup.LayoutParams sepLp = state.bottomSep.getLayoutParams();
            int sepH = theme.borderPx(1f);
            if (sepLp != null && sepLp.height != sepH) {
                sepLp.height = sepH;
                state.bottomSep.setLayoutParams(sepLp);
            }
        }

        if (themeChanged || !state.hasOlderMode || state.lastOlder != older) {
            state.hasOlderMode = true;
            state.lastOlder = older;
            wrap.setPaddingRelative(
                theme.dp(14), older ? theme.dp(4) : 0,
                theme.dp(14), older ? 0 : theme.dp(5)
            );
            state.guidedRow.setPaddingRelative(theme.dp(8), older ? 0 : theme.dp(6), 0, 0);
        }

        String text = formatLabel(button);
        if (!text.equals(state.lastText)) {
            state.lastText = text;
            state.label.setText(text);
        }

        boolean enabled = state.callbacks != null && button.remaining() > 0;
        if (themeChanged || state.lastEnabled != enabled) {
            state.lastEnabled = enabled;
            state.label.setEnabled(enabled);
            state.label.setClickable(enabled);
            state.label.setFocusable(enabled);
        }
    }

    @Override
    public void bindPayload(LinearLayout wrap, ToolPageBlock button, List<Object> payloads, BlockBindContext ctx) {
        if (BlockBindContext.isSelectionOnlyPayload(payloads)) return;
        bind(wrap, button, ctx);
    }

    @Override
    public void unbind(LinearLayout wrap) {
        RowState state = (RowState) wrap.getTag();
        state.callbacks = null;
        state.boundButton = null;
    }
}
