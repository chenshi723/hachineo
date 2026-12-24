package ha.chi.neo.ui.chat.contract;

import android.graphics.Bitmap;

/** 后台降采样图片加载契约（由 ui/shell 注入实现，ui/chat 不直接依赖 ui/net）。 */
public interface ImageFetcher {
    interface Callback {
        void onLoaded(Bitmap bitmap);
        void onError(String reason);
    }

    void loadImage(String path, String url, int reqWidthPx, int reqHeightPx, Callback callback);

    /** 同步窥探内存缓存中的可用位图（命中则避免异步加载与灰底占位闪烁）。 */
    default Bitmap peekCached(String path, String url, int reqWidthPx, int reqHeightPx) {
        return null;
    }
}
