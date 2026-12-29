package ha.chi.neo.ui.chat.blocks;

import android.content.Context;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.chat.contract.BlockBinder;
import ha.chi.neo.ui.chat.contract.BlockHostCallbacks;
import ha.chi.neo.ui.model.AgMarkBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.List;

/** 子代理状态内联标记绑定器（对齐 Web .ag-mark）。 */
public final class AgMarkBinder implements BlockBinder<AgMarkBlock, LinearLayout> {
    private static final class StyleState {
        NativeTheme theme;
        boolean isErr;
        String lastText = "";
        String msgId = "";
        BlockHostCallbacks callbacks;
    }

    private NativeTheme theme;

    public AgMarkBinder(NativeTheme theme) {
        this.theme = theme;
    }

    public void setTheme(NativeTheme theme) {
        this.theme = theme;
    }

    public static String formatLabel(AgMarkBlock block) {
        if (block == null) return "";
        if (!block.text().isEmpty()) return block.text();
        String st = block.status();
        String name = block.name();
        if ("done".equals(st)) {
            return name.isEmpty() ? UiCopy.done() : NativeTheme.f("← {0} 完成", name);
        }
        String suffix = "stopped".equals(st) ? NativeTheme.t("已停止") : UiCopy.failed();
        return name.isEmpty() ? suffix : ("← " + name + " " + suffix);
    }

    @Override
    public LinearLayout createContentView(Context ctx) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(theme.dp(13), theme.dp(6), theme.dp(13), theme.dp(2));
        row.setLayoutParams(new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView tv = new TextView(ctx);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
        tv.setTypeface(theme.uiTypeface);
        tv.setTextColor(theme.tokens.fg3Decor);
        row.addView(tv, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        StyleState st = new StyleState();
        View.OnLongClickListener lc = v -> {
            if (st.callbacks != null) st.callbacks.onLongPressMessage(st.msgId);
            return true;
        };
        row.setOnLongClickListener(lc);
        tv.setOnLongClickListener(lc);
        row.setTag(st);
        return row;
    }

    @Override
    public void bind(LinearLayout row, AgMarkBlock block, BlockBindContext ctx) {
        TextView tv = (TextView) row.getChildAt(0);
        StyleState st = row.getTag() instanceof StyleState s ? s : new StyleState();
        row.setTag(st);

        st.callbacks = ctx != null ? ctx.callbacks() : null;
        st.msgId = block.msgId();

        boolean isErr = !"done".equals(block.status()) && !"stopped".equals(block.status());
        boolean themeChanged = st.theme != theme;
        if (themeChanged) {
            row.setPadding(theme.dp(13), theme.dp(6), theme.dp(13), theme.dp(2));
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
            tv.setTypeface(theme.uiTypeface);
        }
        if (themeChanged || st.isErr != isErr) {
            st.isErr = isErr;
            tv.setTextColor(isErr ? theme.errColor : theme.tokens.fg3Decor);
        }

        String label = formatLabel(block);
        if (!label.equals(st.lastText)) {
            st.lastText = label;
            tv.setText(label);
        }
        st.theme = theme;
    }

    @Override
    public void bindPayload(LinearLayout row, AgMarkBlock block, List<Object> payloads, BlockBindContext ctx) {
        if (BlockBindContext.isSelectionOnlyPayload(payloads)) return;
        bind(row, block, ctx);
    }
}
