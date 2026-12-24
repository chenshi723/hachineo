package ha.chi.neo.ui.chat.blocks;

import android.content.Context;

import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.chat.contract.BlockBinder;
import ha.chi.neo.ui.model.CodeBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.CodeBlockView;

import java.util.List;

/** 围栏代码块独立绑定器（按 blockId 持久化横向 scrollX）。 */
public final class CodeBinder implements BlockBinder<CodeBlock, CodeBlockView> {
    private NativeTheme theme;

    public CodeBinder(NativeTheme theme) {
        this.theme = theme;
    }

    public void setTheme(NativeTheme theme) {
        this.theme = theme;
    }

    @Override
    public CodeBlockView createContentView(Context ctx) {
        return new CodeBlockView(ctx, theme);
    }

    @Override
    public void bind(CodeBlockView view, CodeBlock block, BlockBindContext ctx) {
        int savedX = ctx.callbacks() != null ? ctx.callbacks().getCodeScrollX(block.blockId()) : 0;
        boolean expanded = ctx.callbacks() != null && ctx.callbacks().isCodeExpanded(block.blockId());
        view.bind(
            block,
            theme,
            savedX,
            expanded,
            x -> {
                if (ctx.callbacks() != null) ctx.callbacks().saveCodeScrollX(block.blockId(), x);
            },
            next -> {
                if (ctx.callbacks() != null) ctx.callbacks().setCodeExpanded(block.blockId(), next);
            },
            () -> {
                if (ctx.callbacks() != null) {
                    CodeBlock cur = view.currentBlock();
                    if (cur == null) cur = block;
                    String lang = cur.lang() == null ? "" : cur.lang().trim();
                    String tag = lang.isEmpty() ? NativeTheme.t("代码") : lang;
                    ctx.callbacks().onCopyText(cur.code(), tag);
                }
            },
            () -> {
                if (ctx.callbacks() != null) ctx.callbacks().onLongPressMessage(block.msgId(), block.blockId(), -1);
            }
        );
    }

    @Override
    public void bindPayload(CodeBlockView view, CodeBlock block, List<Object> payloads, BlockBindContext ctx) {
        if (BlockBindContext.isSelectionOnlyPayload(payloads)) return;
        if (BlockBindContext.isStreamRevealOnlyPayload(payloads) && view.bindStreaming(block, theme)) return;
        bind(view, block, ctx);
    }

    @Override
    public void unbind(CodeBlockView view) {
        view.releaseForRecycle();
    }
}
