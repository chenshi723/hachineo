package ha.chi.neo.ui.chat.core;

import android.content.Context;
import android.util.Log;
import android.view.View;

import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.chat.contract.BlockActionSink;
import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.chat.contract.BlockBinder;
import ha.chi.neo.ui.chat.contract.BlockHostCallbacks;
import ha.chi.neo.ui.chat.contract.ImageFetcher;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.model.UnknownBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.BlockShellFrame;

import java.util.List;

/**
 * 护栏 2：全生命周期单块熔断器（SafeBlockBinder）。
 * 覆盖范围：
 *   1. onCreateViewHolder（创建异常返回纯降级 BlockShellFrame）；
 *   2. 2 参及 3 参 onBindViewHolder（开头强制 frame.resetForBind() 清除复用污染）；
 *   3. onLayout / onDraw / 异步回填回调（经 onRenderCrash 二次熔断）；
 *   4. fallbackPlainText() 自身空指针与异常兜底（永不返回 null）。
 */
public final class SafeBlockBinder {
    private static final String TAG = "hachineo-block-safe";

    public static final class BlockViewHolder extends RecyclerView.ViewHolder {
        public final BlockShellFrame frame;
        public final View contentView;
        public String boundBlockId = "";
        public String boundMsgId = "";

        public BlockViewHolder(BlockShellFrame frame) {
            super(frame);
            this.frame = frame;
            this.contentView = frame.contentView();
        }
    }

    private SafeBlockBinder() {}

    public static <B extends UiBlock, V extends View> BlockViewHolder createHolder(
        Context ctx,
        BlockBinder<B, V> binder,
        NativeTheme theme,
        String typeName
    ) {
        View content = null;
        if (binder != null) {
            try {
                content = binder.createContentView(ctx);
            } catch (Throwable t) {
                Log.e(TAG, "createContentView 失败 type=" + typeName, t);
                content = null;
            }
        }
        return new BlockViewHolder(new BlockShellFrame(ctx, content, theme));
    }

    /** 仅当存在非空 payload、此前未熔断降级且绑定的是同一 blockId 时才走 bindPayload 快路径。 */
    public static boolean shouldUsePayload(boolean hasPayloads, boolean wasTripped, boolean sameBlock) {
        return hasPayloads && !wasTripped && sameBlock;
    }

    @SuppressWarnings("unchecked")
    public static <B extends UiBlock, V extends View> void bindHolder(
        BlockViewHolder holder,
        BlockBinder<B, V> binder,
        UiBlock block,
        List<Object> payloads,
        NativeTheme theme,
        BlockHostCallbacks callbacks,
        ImageFetcher imageFetcher,
        BlockActionSink actionSink,
        boolean devMode,
        int schemaEpoch,
        int selStart,
        int selEnd
    ) {
        bindHolder(
            holder, binder, block, payloads, theme, callbacks, imageFetcher, actionSink,
            devMode, schemaEpoch, selStart, selEnd, BlockBindContext.GROUP_NONE
        );
    }

    @SuppressWarnings("unchecked")
    public static <B extends UiBlock, V extends View> void bindHolder(
        BlockViewHolder holder,
        BlockBinder<B, V> binder,
        UiBlock block,
        List<Object> payloads,
        NativeTheme theme,
        BlockHostCallbacks callbacks,
        ImageFetcher imageFetcher,
        BlockActionSink actionSink,
        boolean devMode,
        int schemaEpoch,
        int selStart,
        int selEnd,
        int groupFlags
    ) {
        bindHolder(
            holder, binder, block, payloads, theme, callbacks, imageFetcher, actionSink,
            devMode, schemaEpoch, selStart, selEnd, groupFlags, ""
        );
    }

    @SuppressWarnings("unchecked")
    public static <B extends UiBlock, V extends View> void bindHolder(
        BlockViewHolder holder,
        BlockBinder<B, V> binder,
        UiBlock block,
        List<Object> payloads,
        NativeTheme theme,
        BlockHostCallbacks callbacks,
        ImageFetcher imageFetcher,
        BlockActionSink actionSink,
        boolean devMode,
        int schemaEpoch,
        int selStart,
        int selEnd,
        int groupFlags,
        String cwd
    ) {
        boolean wasTripped = holder.frame.isTripped();
        String nextId = block == null ? "" : safeId(block.blockId());
        boolean sameBlock = !nextId.isEmpty() && nextId.equals(holder.boundBlockId);

        holder.frame.applyTheme(theme);
        holder.frame.resetForBind();

        if (block == null) {
            holder.boundBlockId = "";
            holder.boundMsgId = "";
            holder.frame.showFallback("null", NativeTheme.t("[空内容块]"), devMode);
            return;
        }

        holder.boundBlockId = nextId;
        holder.boundMsgId = safeId(block.msgId());
        final String bType = safeType(block);
        final String bId = holder.boundBlockId;

        if (block instanceof UnknownBlock || binder == null || holder.contentView == null) {
            holder.frame.showFallback(bType, safeFallbackText(block), devMode);
            return;
        }

        Runnable onRenderCrash = () -> holder.frame.post(() -> {
            if (!bId.equals(holder.boundBlockId)) return;
            Log.e(TAG, "渲染阶段熔断 blockId=" + bId + " type=" + bType + " epoch=" + schemaEpoch);
            holder.frame.showFallback(bType, safeFallbackText(block), devMode);
        });

        BlockBindContext bindCtx = new BlockBindContext(
            callbacks, imageFetcher, actionSink, devMode, schemaEpoch, selStart, selEnd, onRenderCrash, groupFlags, cwd
        );

        try {
            if (shouldUsePayload(payloads != null && !payloads.isEmpty(), wasTripped, sameBlock)) {
                binder.bindPayload((V) holder.contentView, (B) block, payloads, bindCtx);
            } else {
                binder.bind((V) holder.contentView, (B) block, bindCtx);
            }
        } catch (Throwable t) {
            Log.e(TAG, "bind 熔断 blockId=" + bId + " type=" + bType + " epoch=" + schemaEpoch, t);
            holder.frame.showFallback(bType, safeFallbackText(block), devMode);
        }
    }

    /** 回收 ViewHolder 入池时调用对应 BlockBinder.unbind() 释放大对象、位图与外部回调引用。 */
    @SuppressWarnings("unchecked")
    public static <B extends UiBlock, V extends View> void unbindHolder(
        BlockViewHolder holder,
        BlockBinder<B, V> binder
    ) {
        if (holder == null) return;
        holder.boundBlockId = "";
        holder.boundMsgId = "";
        if (binder == null || holder.contentView == null) return;
        try {
            binder.unbind((V) holder.contentView);
        } catch (Throwable t) {
            Log.w(TAG, "unbind 异常: " + t.getMessage());
        }
    }

    /** 兜底纯文本提取：即使具体 UiBlock.fallbackPlainText() 抛异常或返回 null 也绝不崩溃。 */
    public static String safeFallbackText(UiBlock block) {
        if (block == null) return NativeTheme.t("[空块]");
        try {
            String text = block.fallbackPlainText();
            if (text != null && !text.isEmpty()) return text;
        } catch (Throwable t) {
            Log.w(TAG, "fallbackPlainText 异常: " + t.getMessage());
        }
        return "[" + safeType(block) + "]";
    }

    private static String safeType(UiBlock block) {
        try {
            String t = block.blockType();
            return t == null || t.isEmpty() ? "unknown" : t;
        } catch (Throwable ignored) {
            /* 防止坏块实现在 blockType() 抛出异常 */
            return "unknown";
        }
    }

    private static String safeId(String s) {
        return s == null ? "" : s;
    }
}
