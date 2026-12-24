package ha.chi.neo.ui.chat.blocks;

import android.content.Context;
import android.graphics.Typeface;
import android.os.Build;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;

import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.chat.contract.BlockBinder;
import ha.chi.neo.ui.chat.contract.BlockHostCallbacks;
import ha.chi.neo.ui.model.MsgProseBlock;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.ParagraphBindHelper;
import ha.chi.neo.ui.widgets.ParagraphTextView;
import ha.chi.neo.ui.widgets.RichTextFormatter;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/** 合并纯文本段（MsgProseBlock）独立绑定器。 */
public final class MsgProseBinder implements BlockBinder<MsgProseBlock, ParagraphTextView> {
    private static final class StyleState {
        NativeTheme theme;
        float fontScale;
        boolean useSerif;
        String skin = "";
        float bodySp;
        int lineHeightPx;
        int textColor;
        Object cachedMetricsParams;
        Runnable onRenderCrash;
        BlockHostCallbacks callbacks;
        String msgId = "";
        String blockId = "";
        final Consumer<String> linkHandler = url -> {
            if (callbacks != null) callbacks.onLinkClick(url);
        };
        final View.OnLongClickListener longClickListener = v -> {
            if (callbacks != null) {
                int off = (v instanceof ParagraphTextView ptv) ? ptv.lastTouchCharOffset() : -1;
                callbacks.onLongPressMessage(msgId, blockId, off);
            }
            return true;
        };
    }

    private NativeTheme theme;

    public MsgProseBinder(NativeTheme theme) {
        this.theme = theme;
    }

    public void setTheme(NativeTheme theme) {
        this.theme = theme;
    }

    @Override
    public ParagraphTextView createContentView(Context ctx) {
        ParagraphTextView tv = new ParagraphTextView(ctx);
        tv.applyTheme(theme);
        tv.setTextColor(theme.fg);
        tv.setTypeface(theme.readTypeface, Typeface.NORMAL);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.readSp(theme.bodySp));
        ParagraphBindHelper.applyCssLineBase(tv);
        tv.setLetterSpacing(NativeFontLoader.readLetterSpacing(theme.useSerif));
        tv.setPadding(theme.dp(13), theme.dp(4), theme.dp(13), theme.dp(6));
        tv.setLayoutParams(new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        StyleState state = getOrInitState(tv);
        state.theme = theme;
        state.fontScale = theme.fontScale;
        state.useSerif = theme.useSerif;
        state.skin = theme.skin;
        state.bodySp = theme.bodySp;
        state.lineHeightPx = RichTextFormatter.computeLineHeightPx(
            theme, theme.bodySp, RichTextFormatter.cssLineHeightRatio(theme.useSerif));
        state.textColor = theme.fg;
        if (Build.VERSION.SDK_INT >= 28) {
            state.cachedMetricsParams = tv.getTextMetricsParams();
            RichTextFormatter.registerMetricsParams(RichTextFormatter.STYLE_BODY, state.cachedMetricsParams);
        }
        return tv;
    }

    @Override
    public void bind(ParagraphTextView tv, MsgProseBlock block, BlockBindContext ctx) {
        StyleState state = getOrInitState(tv);
        state.callbacks = ctx.callbacks();
        state.msgId = block.msgId();
        state.blockId = block.blockId();

        boolean themeChanged = state.theme != theme
            || Float.compare(state.fontScale, theme.fontScale) != 0
            || state.useSerif != theme.useSerif
            || !Objects.equals(state.skin, theme.skin)
            || Float.compare(state.bodySp, theme.bodySp) != 0;
        if (themeChanged) {
            tv.applyTheme(theme);
            tv.setTypeface(theme.readTypeface, Typeface.NORMAL);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.readSp(theme.bodySp));
            ParagraphBindHelper.applyCssLineBase(tv);
            tv.setLetterSpacing(NativeFontLoader.readLetterSpacing(theme.useSerif));
            state.theme = theme;
            state.fontScale = theme.fontScale;
            state.useSerif = theme.useSerif;
            state.skin = theme.skin;
            state.bodySp = theme.bodySp;
            state.lineHeightPx = RichTextFormatter.computeLineHeightPx(
                theme, theme.bodySp, RichTextFormatter.cssLineHeightRatio(theme.useSerif));
        }
        if (state.textColor != theme.fg) {
            state.textColor = theme.fg;
            tv.setTextColor(theme.fg);
        }
        if (Build.VERSION.SDK_INT >= 28 && (themeChanged || state.cachedMetricsParams == null)) {
            state.cachedMetricsParams = tv.getTextMetricsParams();
            RichTextFormatter.registerMetricsParams(RichTextFormatter.STYLE_BODY, state.cachedMetricsParams);
        }
        if (state.onRenderCrash != ctx.onRenderCrash()) {
            state.onRenderCrash = ctx.onRenderCrash();
            tv.setOnRenderCrash(state.onRenderCrash);
        }

        RichTextFormatter.Built built = RichTextFormatter.format(block.text(), block.spans(), theme);
        RichTextFormatter.bindToView(tv, built, state.cachedMetricsParams, ctx.onRenderCrash());
        tv.setSelectionRange(ctx.selectionStart(), ctx.selectionEnd());
        tv.setLinkHandler(built.linkSpans(), state.linkHandler);
    }

    @Override
    public void bindPayload(ParagraphTextView tv, MsgProseBlock block, List<Object> payloads, BlockBindContext ctx) {
        if (BlockBindContext.isSelectionOnlyPayload(payloads)) {
            tv.setSelectionRange(ctx.selectionStart(), ctx.selectionEnd());
            return;
        }
        if (BlockBindContext.isStreamRevealOnlyPayload(payloads)) {
            StyleState state = getOrInitState(tv);
            if (state.theme == theme
                    && Float.compare(state.fontScale, theme.fontScale) == 0
                    && state.useSerif == theme.useSerif
                    && Objects.equals(state.skin, theme.skin)
                    && Float.compare(state.bodySp, theme.bodySp) == 0) {
                state.callbacks = ctx.callbacks();
                state.msgId = block.msgId();
                state.blockId = block.blockId();
                if (state.onRenderCrash != ctx.onRenderCrash()) {
                    state.onRenderCrash = ctx.onRenderCrash();
                    tv.setOnRenderCrash(state.onRenderCrash);
                }
                ParagraphBindHelper.bindRichTextAndSelectionStreaming(
                    tv, block.text(), block.spans(), theme,
                    ctx.selectionStart(), ctx.selectionEnd(), state.linkHandler,
                    state.lineHeightPx, theme.useSerif
                );
                return;
            }
        }
        bind(tv, block, ctx);
    }

    private static StyleState getOrInitState(ParagraphTextView tv) {
        Object tag = tv.getTag();
        if (tag instanceof StyleState s) return s;
        StyleState s = new StyleState();
        tv.setOnLongClickListener(s.longClickListener);
        tv.setTag(s);
        return s;
    }
}
