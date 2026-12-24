package ha.chi.neo.ui.chat.blocks;

import android.content.Context;
import android.graphics.Bitmap;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.chat.contract.BlockBinder;
import ha.chi.neo.ui.chat.contract.ImageFetcher;
import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.model.UserImageGridBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.ImageBlockView;
import ha.chi.neo.ui.widgets.ParagraphBindHelper;
import ha.chi.neo.ui.widgets.UserBubbleHelper;
import ha.chi.neo.ui.widgets.UserImageGridHelper;

import java.util.ArrayList;
import java.util.List;

/**
 * 用户连续多图紧凑网格绑定器（图 15：右对齐最多 5 列 68dp 方图，13dp 圆角，点击打开对应图片灯箱）。
 */
public final class UserImageGridBinder implements BlockBinder<UserImageGridBlock, LinearLayout> {
    private static final class TileTag {
        ImageBlock block;
        BlockBindContext ctx;
        final View.OnClickListener clickListener = v -> {
            if (block != null && !block.missing() && ctx != null && ctx.callbacks() != null) {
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

    private static final class GridState {
        final List<LinearLayout> rowPool = new ArrayList<>();
        final List<ImageBlockView> tilePool = new ArrayList<>();
        final int[] lastPad = new int[4];
        final int[] lastMargins = new int[4];
        NativeTheme theme;
        int lastCount = -1;
        int lastCols = -1;
        BlockBindContext ctx;
        String msgId = "";
        final View.OnLongClickListener longClickListener = v -> {
            if (ctx != null && ctx.callbacks() != null && !msgId.isEmpty()) {
                ctx.callbacks().onLongPressMessage(msgId);
            }
            return true;
        };
    }

    private NativeTheme theme;

    public UserImageGridBinder(NativeTheme theme) {
        this.theme = theme;
    }

    public void setTheme(NativeTheme theme) {
        this.theme = theme;
    }

    @Override
    public LinearLayout createContentView(Context ctx) {
        LinearLayout gridBox = new LinearLayout(ctx);
        gridBox.setOrientation(LinearLayout.VERTICAL);
        gridBox.setGravity(Gravity.END);
        int padH = UserBubbleHelper.boxPadH(theme);
        gridBox.setPadding(padH, 0, padH, 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        int mt = theme.dp(3);
        int mb = theme.dp(UserImageGridHelper.GAP_DP);
        lp.setMargins(0, mt, 0, mb);
        gridBox.setLayoutParams(lp);

        GridState state = new GridState();
        state.theme = theme;
        state.lastPad[0] = padH; state.lastPad[2] = padH;
        state.lastMargins[1] = mt; state.lastMargins[3] = mb;
        gridBox.setOnLongClickListener(state.longClickListener);
        gridBox.setTag(state);
        return gridBox;
    }

    @Override
    public void bind(LinearLayout gridBox, UserImageGridBlock block, BlockBindContext ctx) {
        GridState state = (GridState) gridBox.getTag();
        state.ctx = ctx;
        state.msgId = block.msgId();

        boolean themeChanged = state.theme != theme;
        if (themeChanged) {
            int padH = UserBubbleHelper.boxPadH(theme);
            ParagraphBindHelper.applyPadding(gridBox, state.lastPad, padH, 0, padH, 0);
            ParagraphBindHelper.applyMargins(gridBox, state.lastMargins, 0,
                theme.dp(3), 0, theme.dp(UserImageGridHelper.GAP_DP));
        }

        List<ImageBlock> images = block.images();
        int count = images.size();
        boolean compact = count >= 4;
        Context viewCtx = gridBox.getContext();
        while (state.tilePool.size() < count) {
            ImageBlockView tile = new ImageBlockView(viewCtx, theme);
            tile.setUserThumbOptions(true, compact);
            TileTag tt = new TileTag();
            tile.setOnClickListener(tt.clickListener);
            tile.setOnLongClickListener(tt.longClickListener);
            tile.setTag(tt);
            state.tilePool.add(tile);
        }

        int availW = UserImageGridHelper.resolveAvailWidthPx(gridBox, theme);
        int thumbPx = Math.max(1, theme.dp(ImageBlockView.userThumbSizeDp(compact)));
        int gapPx = Math.max(0, theme.dp(UserImageGridHelper.GAP_DP));
        int cols = UserImageGridHelper.computeGridMetrics(count, availW, thumbPx, gapPx).cols();

        if (themeChanged || count != state.lastCount || cols != state.lastCols) {
            UserImageGridHelper.layoutTilesInRows(
                viewCtx, gridBox, state.rowPool, state.tilePool, count, cols, theme, compact);
            state.lastCount = count;
            state.lastCols = cols;
            state.theme = theme;
        }

        for (int i = 0; i < count; i++) {
            bindTile(state.tilePool.get(i), images.get(i), ctx);
        }
        for (int i = count; i < state.tilePool.size(); i++) {
            ImageBlockView extra = state.tilePool.get(i);
            extra.unbind();
            if (extra.getTag() instanceof TileTag tt) { tt.block = null; tt.ctx = null; }
        }
    }

    private void bindTile(ImageBlockView view, ImageBlock img, BlockBindContext ctx) {
        TileTag tt = (TileTag) view.getTag();
        tt.block = img;
        tt.ctx = ctx;
        int reqW = view.targetWidthPx();
        int reqH = view.targetHeightPx();
        Bitmap cached = (!img.missing() && ctx.imageFetcher() != null)
            ? ctx.imageFetcher().peekCached(img.path(), img.url(), reqW, reqH)
            : null;
        long gen = view.beginBind(img, theme, cached);
        if (img.missing() || ctx.imageFetcher() == null || (cached != null && !cached.isRecycled())) {
            return;
        }
        ctx.imageFetcher().loadImage(img.path(), img.url(), reqW, reqH, new ImageFetcher.Callback() {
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
                view.deliverError(gen, reason);
            }
        });
    }

    @Override
    public void bindPayload(LinearLayout gridBox, UserImageGridBlock block, List<Object> payloads, BlockBindContext ctx) {
        if (BlockBindContext.isSelectionOnlyPayload(payloads)) {
            return;
        }
        bind(gridBox, block, ctx);
    }

    @Override
    public void unbind(LinearLayout gridBox) {
        if (!(gridBox.getTag() instanceof GridState state)) return;
        state.ctx = null;
        state.msgId = "";
        for (int i = 0; i < state.tilePool.size(); i++) {
            ImageBlockView tile = state.tilePool.get(i);
            tile.unbind();
            if (tile.getTag() instanceof TileTag tt) { tt.block = null; tt.ctx = null; }
        }
    }
}
