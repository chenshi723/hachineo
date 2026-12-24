package ha.chi.neo.ui.chat.blocks;

import android.content.Context;
import android.graphics.Bitmap;
import android.view.View;

import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.chat.contract.BlockBinder;
import ha.chi.neo.ui.chat.contract.ImageFetcher;
import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.ImageBlockView;

import java.util.List;

/** 图片块独立绑定器（后台降采样 + 锁宽高比 + 缓存直出 + 点击灯箱）。 */
public final class ImageBinder implements BlockBinder<ImageBlock, ImageBlockView> {
    private static final String EXT_IMG_CONFIRM_PREFIX = "__EXT_IMG_CONFIRM__:";

    private static final class StyleState {
        ImageBlock block;
        BlockBindContext ctx;
        final View.OnClickListener clickListener = v -> {
            if (block == null || ctx == null || ctx.callbacks() == null) return;
            if (v instanceof ImageBlockView ibv && ibv.isBlockedExternalMode()) {
                ctx.callbacks().onAllowExternalImage(block.url());
            } else if (!block.missing()) {
                ctx.callbacks().onImageClick(block);
            }
        };
        final View.OnLongClickListener longClickListener = v -> {
            if (block != null && ctx != null && ctx.callbacks() != null) {
                ctx.callbacks().onLongPressMessage(block.msgId());
            }
            return true;
        };
    }

    private NativeTheme theme;

    public ImageBinder(NativeTheme theme) {
        this.theme = theme;
    }

    public void setTheme(NativeTheme theme) {
        this.theme = theme;
    }

    @Override
    public ImageBlockView createContentView(Context ctx) {
        ImageBlockView view = new ImageBlockView(ctx, theme);
        getOrInitState(view);
        return view;
    }

    @Override
    public void bind(ImageBlockView view, ImageBlock block, BlockBindContext ctx) {
        StyleState state = getOrInitState(view);
        state.block = block;
        state.ctx = ctx;

        view.setUserThumbOptions("user".equals(block.role()), ctx.compactUserImages());
        int reqW = view.targetWidthPx();
        int reqH = view.targetHeightPx();
        Bitmap cached = (!block.missing() && ctx.imageFetcher() != null)
            ? ctx.imageFetcher().peekCached(block.path(), block.url(), reqW, reqH)
            : null;
        long gen = view.beginBind(block, theme, cached);

        if (block.missing() || ctx.imageFetcher() == null || (cached != null && !cached.isRecycled())) {
            return;
        }
        ctx.imageFetcher().loadImage(
            block.path(),
            block.url(),
            reqW,
            reqH,
            new ImageFetcher.Callback() {
                @Override
                public void onLoaded(Bitmap bitmap) {
                    try {
                        view.deliverBitmap(gen, bitmap);
                    } catch (Throwable t) {
                        if (ctx.onRenderCrash() != null) ctx.onRenderCrash().run();
                    }
                }

                @Override
                public void onError(String reason) {
                    if (reason != null && reason.startsWith(EXT_IMG_CONFIRM_PREFIX)) {
                        view.deliverExternalBlocked(gen, reason.substring(EXT_IMG_CONFIRM_PREFIX.length()));
                    } else {
                        view.deliverError(gen, reason);
                    }
                }
            }
        );
    }

    private static StyleState getOrInitState(ImageBlockView view) {
        Object tag = view.getTag();
        if (tag instanceof StyleState s) return s;
        StyleState s = new StyleState();
        view.setOnClickListener(s.clickListener);
        view.setOnLongClickListener(s.longClickListener);
        view.setTag(s);
        return s;
    }

    @Override
    public void bindPayload(ImageBlockView view, ImageBlock block, List<Object> payloads, BlockBindContext ctx) {
        if (payloads != null && !payloads.isEmpty()) {
            boolean hasUpdate = false;
            for (Object p : payloads) {
                if ("update".equals(p)) { hasUpdate = true; break; }
            }
            if (!hasUpdate) {
                view.setUserThumbOptions("user".equals(block.role()), ctx.compactUserImages());
                view.applyTheme(theme);
                return;
            }
        }
        bind(view, block, ctx);
    }

    @Override
    public void unbind(ImageBlockView view) {
        Object tag = view.getTag();
        if (tag instanceof StyleState s) {
            s.block = null;
            s.ctx = null;
        }
        view.unbind();
    }
}
