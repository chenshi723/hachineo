package ha.chi.neo.ui.chat.core;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import ha.chi.neo.ui.chat.contract.ImageFetcher;
import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeAnchorBounds;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.UiColorTokens;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.theme.UiMotion;
import ha.chi.neo.ui.theme.UiToast;

import java.io.File;
import java.util.concurrent.atomic.AtomicBoolean;

/** 原生全屏图片灯箱（8dp 圆角、0xF0000000 全屏遮罩、底部 .lb-bar 文本按钮、点击遮罩关闭）。 */
public final class ChatLightboxDialog {
    /** 全屏黑色遮罩颜色（动效关闭时直接画在全屏根容器，避免 WMS dim 差异或延迟）。 */
    public static final int LIGHTBOX_BACKDROP_COLOR = UiColorTokens.LIGHTBOX_BACKDROP;
    /** 全屏黑色遮罩暗度（0xF0 / 0xFF，动效开启时由 UiDialogScrimHost 接管全屏 GPU 淡入淡出）。 */
    public static final float LIGHTBOX_BACKDROP_DIM = 240f / 255f;

    /** 纯 JVM 可测：灯箱全屏窗口配置决策模型（show 与 configureWindow 直接消费该结果）。 */
    public record WindowConfigSpec(
        boolean useInWindowBackdrop,
        boolean dimBehind,
        float dimAmount,
        int windowFlags,
        int cutoutMode,
        boolean clearLightBars
    ) {}

    /** 纯 JVM 可测：灯箱分享并发锁与关闭失效门控（成功路径由主线程交付后释放，关闭灯箱后阻止迟到分享弹窗）。 */
    public static final class ShareLifecycleGate {
        private final AtomicBoolean alive = new AtomicBoolean(true);
        private final AtomicBoolean busy = new AtomicBoolean(false);

        public boolean tryAcquire() { return alive.get() && busy.compareAndSet(false, true); }
        public boolean isBusy() { return busy.get(); }
        public boolean isAlive() { return alive.get(); }
        public void onDismiss() { alive.set(false); }
        public boolean canDeliverToUi(boolean dialogShowing, boolean activityUnavailable) {
            return alive.get() && dialogShowing && !activityUnavailable;
        }
        public void release() { busy.set(false); }
    }

    /** 宿主注入的统一分享桥接（隔离 ui/chat/core 与根包桥接层）。 */
    public interface ShareDelegate {
        java.io.File prepareLocalShareFile(Context appCtx, java.io.File localFile) throws Exception;
        String sanitizeShareFileName(String rawName);
        void sendSharedFile(Context uiCtx, java.io.File staged, String mime) throws Exception;
    }

    private ChatLightboxDialog() {}

    /** 纯 JVM 可测：根据动效开关与系统版本生成灯箱窗口配置模型。 */
    public static WindowConfigSpec resolveWindowSpec(boolean animated, int sdkInt) {
        int flags = WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS
            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            | WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR
            | (animated ? WindowManager.LayoutParams.FLAG_DIM_BEHIND : 0);
        int cutout = sdkInt >= 30
            ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            : (sdkInt >= 28 ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES : 0);
        return new WindowConfigSpec(!animated, animated, animated ? LIGHTBOX_BACKDROP_DIM : 0f, flags, cutout, true);
    }

    /** 纯 JVM 可测灯箱栏安全内边距计算：[left, top, right, bottom]。 */
    public static int[] computeLightboxTopBarPadding(
        int baseH, int baseTop, int baseBot, int insetLeft, int insetTop, int insetRight
    ) {
        return new int[] {
            baseH + Math.max(0, insetLeft), baseTop + Math.max(0, insetTop),
            baseH + Math.max(0, insetRight), baseBot
        };
    }

    /** 纯 JVM 可测：判定手机横屏（非分屏、高 < 500dp）是否应隐藏状态栏（对齐 MainActivity.applyLandBars）。 */
    public static boolean shouldHideStatusBarForConfig(int orientation, int screenHeightDp, boolean inMultiWindow) {
        return orientation == Configuration.ORIENTATION_LANDSCAPE
            && screenHeightDp > 0
            && screenHeightDp < 500
            && !inMultiWindow;
    }

    /** 纯 JVM 可测：按容器可用宽与按钮保留宽计算文件名上限（防横转竖或窄分屏挤掉分享/关闭按钮）。 */
    public static int computeCaptionMaxWidth(int rootWidthPx, int insetLeft, int insetRight, int reservedPx, int minPx) {
        int avail = Math.max(0, rootWidthPx - Math.max(0, insetLeft) - Math.max(0, insetRight));
        int minW = Math.max(1, minPx);
        int free = avail - Math.max(0, reservedPx);
        if (free <= 0) return Math.min(minW, Math.max(1, avail / 2));
        int preferred = Math.round(avail * 0.52f);
        return Math.max(Math.min(minW, free), Math.min(preferred, free));
    }

    /** 纯 JVM 可测：仅当路径为非空绝对路径时才允许尝试本地直分享（并在后台线程执行文件探测，避免主线程 FUSE 阻塞，R3-M04）。 */
    public static boolean isDirectAbsoluteLocalPath(String path) {
        return path != null && path.startsWith("/") && path.length() > 1;
    }

    /** 仅拦截不可分享的内部/隐藏 brain 路径（对齐 Web 01-core.js isBlockedBrainPath 与 Share.isBrainArtifact）。 */
    public static boolean isBlockedBrainSharePath(String rawPath) {
        return LightboxShareStaging.isBlockedBrainSharePath(rawPath);
    }

    /** 纯 JVM 可测灯箱标题文件名提取（对齐 Web split("/").pop()）。 */
    public static String extractFilename(String raw) {
        return LightboxShareStaging.extractFilename(raw);
    }

    public static void show(Context ctx, ImageBlock block, ImageFetcher fetcher, NativeTheme theme, ShareDelegate share) {
        if (ctx == null || block == null || fetcher == null || theme == null) return;
        Activity hostAct = ThemeAnchorBounds.unwrapActivity(ctx);
        if (hostAct != null && (hostAct.isFinishing() || hostAct.isDestroyed())) return;
        Dialog dialog = ThemeDialogHelper.createDialog(ctx, ThemeDialogHelper.resolveNoAnimFullscreenDialogTheme(ctx));
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        final int mp = ViewGroup.LayoutParams.MATCH_PARENT;
        final int wc = ViewGroup.LayoutParams.WRAP_CONTENT;
        final WindowConfigSpec windowSpec = resolveWindowSpec(UiMotion.enabled(), Build.VERSION.SDK_INT);
        final int[] curHorizInsets = new int[2];
        final Runnable[] syncCaptionWidth = new Runnable[1];
        FrameLayout root = new FrameLayout(ctx) {
            @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
                super.onSizeChanged(w, h, oldw, oldh);
                if (w > 0 && w != oldw && syncCaptionWidth[0] != null) syncCaptionWidth[0].run();
            }

            @Override protected void onConfigurationChanged(Configuration newConfig) {
                super.onConfigurationChanged(newConfig);
                LightboxWindowHelper.applyDarkBackdropBars(dialog.getWindow(), newConfig);
                if (syncCaptionWidth[0] != null) syncCaptionWidth[0].run();
            }
        };
        if (windowSpec.useInWindowBackdrop()) root.setBackgroundColor(LIGHTBOX_BACKDROP_COLOR);
        root.setOnClickListener(v -> dialog.dismiss());

        LightboxZoomImageView img = new LightboxZoomImageView(ctx, theme.dpF(8f));
        img.setPadding(theme.dp(8), theme.dp(24), theme.dp(8), theme.dp(68));
        root.addView(img, new FrameLayout.LayoutParams(mp, mp));

        final int baseH = theme.dp(16);
        final int baseTop = theme.dp(10);
        final int baseBot = theme.dp(16);
        LinearLayout lbBar = new LinearLayout(ctx);
        lbBar.setOrientation(LinearLayout.HORIZONTAL);
        lbBar.setGravity(Gravity.CENTER_VERTICAL);
        lbBar.setPadding(baseH, baseTop, baseH, baseBot);
        lbBar.setClickable(true);
        root.addView(lbBar, new FrameLayout.LayoutParams(wc, wc, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));

        final int maxW = ctx.getResources().getDisplayMetrics().widthPixels;
        final int maxH = ctx.getResources().getDisplayMetrics().heightPixels;

        TextView caption = new TextView(ctx);
        String rawSrc = !block.path().isEmpty() ? block.path() : (!block.alt().isEmpty() ? block.alt() : block.url());
        String fileName = extractFilename(rawSrc);
        caption.setText(fileName.isEmpty() ? rawSrc : fileName);
        caption.setTextColor(UiColorTokens.LIGHTBOX_CAPTION);
        caption.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
        caption.setTypeface(theme.uiTypeface);
        caption.setIncludeFontPadding(false);
        caption.setMaxLines(1);
        caption.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        boolean hideShare = share == null || isBlockedBrainSharePath(block.path());
        final int reservedCapPx = hideShare ? theme.dp(112) : theme.dp(180);
        final int minCapPx = theme.dp(100);
        syncCaptionWidth[0] = () -> {
            int rw = root.getWidth() > 0 ? root.getWidth() : ctx.getResources().getDisplayMetrics().widthPixels;
            int nextMax = computeCaptionMaxWidth(rw, curHorizInsets[0], curHorizInsets[1], reservedCapPx, minCapPx);
            if (caption.getMaxWidth() != nextMax) caption.setMaxWidth(nextMax);
        };
        syncCaptionWidth[0].run();
        LinearLayout.LayoutParams capLp = new LinearLayout.LayoutParams(wc, wc);
        capLp.setMarginEnd(theme.dp(10));
        lbBar.addView(caption, capLp);

        TextView shareBtn = makeBarBtn(ctx, theme, UiCopy.share());
        shareBtn.setVisibility(hideShare ? View.GONE : View.VISIBLE);
        lbBar.addView(shareBtn);

        TextView closeBtn = makeBarBtn(ctx, theme, UiCopy.close());
        LinearLayout.LayoutParams closeLp = (LinearLayout.LayoutParams) closeBtn.getLayoutParams();
        closeLp.setMarginStart(hideShare ? 0 : theme.dp(10));
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        lbBar.addView(closeBtn, closeLp);

        TextView loading = new TextView(ctx);
        loading.setText(NativeTheme.t("加载原图中…"));
        loading.setTextColor(UiColorTokens.LIGHTBOX_LOADING);
        loading.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(14f));
        loading.setTypeface(theme.uiTypeface);
        loading.setIncludeFontPadding(false);
        loading.setGravity(Gravity.CENTER);
        root.addView(loading, new FrameLayout.LayoutParams(wc, wc, Gravity.CENTER));

        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets ins = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            curHorizInsets[0] = Math.max(0, ins.left);
            curHorizInsets[1] = Math.max(0, ins.right);
            syncCaptionWidth[0].run();
            int[] pad = computeLightboxTopBarPadding(
                baseH, baseTop, baseBot + Math.max(0, ins.bottom), ins.left, 0, ins.right);
            lbBar.setPadding(pad[0], pad[1], pad[2], pad[3]);
            int pl = theme.dp(8) + Math.max(0, ins.left);
            int pt = theme.dp(24) + Math.max(0, ins.top);
            int pr = theme.dp(8) + Math.max(0, ins.right);
            int pb = theme.dp(68) + Math.max(0, ins.bottom);
            if (pl != img.getPaddingLeft() || pt != img.getPaddingTop()
                    || pr != img.getPaddingRight() || pb != img.getPaddingBottom()) {
                img.setPadding(pl, pt, pr, pb);
                if (img.isZoomed()) img.resetZoom();
            }
            return insets;
        });

        dialog.setContentView(root);
        LightboxWindowHelper.configureWindow(dialog.getWindow(), windowSpec);
        ThemeDialogHelper.showZeroAnim(dialog, d -> LightboxWindowHelper.applyDarkBackdropBars(dialog.getWindow()));
        LightboxWindowHelper.applyDarkBackdropBars(dialog.getWindow());
        UiToast.bindDialog(dialog);
        ViewCompat.requestApplyInsets(root);

        final Bitmap[] loadedBmp = new Bitmap[1];
        final ShareLifecycleGate shareGate = new ShareLifecycleGate();
        dialog.setOnDismissListener(d -> shareGate.onDismiss());
        final Context appCtx = ctx.getApplicationContext();

        shareBtn.setOnClickListener(v -> {
            if (hideShare || !shareGate.tryAcquire()) return;
            Bitmap cur = loadedBmp[0];
            if (isDirectAbsoluteLocalPath(block.path())) {
                shareLocalOrFallbackAsync(ctx, appCtx, dialog, block, cur, fileName, maxW, maxH, fetcher, theme, share, shareGate);
                return;
            }
            if (cur != null && !cur.isRecycled()) {
                shareBitmapAsync(ctx, appCtx, dialog, cur, block, fileName, theme, share, shareGate);
                return;
            }
            loadAndShareBitmap(ctx, appCtx, dialog, block, fileName, maxW, maxH, fetcher, loadedBmp, theme, share, shareGate);
        });

        Bitmap cachedBmp = fetcher.peekCached(block.path(), block.url(), maxW, maxH);
        if (cachedBmp != null && !cachedBmp.isRecycled()) {
            loadedBmp[0] = cachedBmp;
            loading.setVisibility(TextView.GONE);
            img.setImageBitmap(cachedBmp);
            return;
        }

        fetcher.loadImage(block.path(), block.url(), maxW, maxH, new ImageFetcher.Callback() {
            @Override public void onLoaded(Bitmap bitmap) {
                if (!dialog.isShowing()) return;
                loadedBmp[0] = bitmap;
                loading.setVisibility(TextView.GONE);
                img.setImageBitmap(bitmap);
            }
            @Override public void onError(String reason) {
                if (!dialog.isShowing()) return;
                String err = reason == null || reason.isEmpty() ? UiCopy.unknownError() : reason;
                loading.setText(UiCopy.loadFailed(err));
            }
        });
    }

    private static void loadAndShareBitmap(
        Context ctx, Context appCtx, Dialog dialog, ImageBlock block, String fileName, int maxW, int maxH,
        ImageFetcher fetcher, Bitmap[] loadedBmp, NativeTheme theme, ShareDelegate share, ShareLifecycleGate shareGate
    ) {
        fetcher.loadImage(block.path(), block.url(), maxW, maxH, new ImageFetcher.Callback() {
            @Override public void onLoaded(Bitmap bitmap) {
                if (!shareGate.isAlive() || !dialog.isShowing()) { shareGate.release(); return; }
                if (bitmap != null && !bitmap.isRecycled()) {
                    if (loadedBmp != null) loadedBmp[0] = bitmap;
                    shareBitmapAsync(ctx, appCtx, dialog, bitmap, block, fileName, theme, share, shareGate);
                } else {
                    shareGate.release();
                    UiToast.show(ctx, theme, NativeTheme.t("分享失败"));
                }
            }
            @Override public void onError(String reason) {
                boolean alive = shareGate.isAlive() && dialog.isShowing();
                shareGate.release();
                if (alive) UiToast.show(ctx, theme, NativeTheme.t("分享失败"));
            }
        });
    }

    private static void shareLocalOrFallbackAsync(
        Context uiCtx, Context appCtx, Dialog dialog, ImageBlock block, Bitmap fallbackBmp, String fileName,
        int maxW, int maxH, ImageFetcher fetcher, NativeTheme theme, ShareDelegate share, ShareLifecycleGate shareGate
    ) {
        new Thread(() -> {
            boolean handedOff = false;
            try {
                File localFile = new File(block.path());
                if (localFile.isFile() && localFile.canRead()) {
                    File staged = share.prepareLocalShareFile(appCtx, localFile);
                    postSendSharedFile(uiCtx, dialog, staged, "", theme, share, shareGate);
                    handedOff = true;
                    return;
                }
                if (fallbackBmp != null && !fallbackBmp.isRecycled()) {
                    stageAndPostBitmap(uiCtx, appCtx, dialog, fallbackBmp, block, fileName, theme, share, shareGate);
                    handedOff = true;
                    return;
                }
                boolean posted = new Handler(Looper.getMainLooper()).post(() -> {
                    if (!shareGate.isAlive() || !dialog.isShowing()) { shareGate.release(); return; }
                    loadAndShareBitmap(uiCtx, appCtx, dialog, block, fileName, maxW, maxH, fetcher, null, theme, share, shareGate);
                });
                handedOff = posted;
            } catch (Exception e) {
                if (shareGate.isAlive()) {
                    String msg = e.getMessage();
                    UiToast.show(uiCtx, theme, (msg != null && !msg.trim().isEmpty()) ? msg.trim() : NativeTheme.t("分享失败"));
                }
            } finally {
                if (!handedOff) shareGate.release();
            }
        }, "hachineo-share-img-file").start();
    }

    private static void stageAndPostBitmap(
        Context uiCtx, Context appCtx, Dialog dialog, Bitmap bmp, ImageBlock block, String fileName,
        NativeTheme theme, ShareDelegate share, ShareLifecycleGate shareGate
    ) throws Exception {
        String rawSrc = !block.path().isEmpty() ? block.path() : block.url();
        boolean isJpeg = LightboxShareStaging.isJpegSource(bmp, rawSrc);
        String mime = isJpeg ? "image/jpeg" : "image/png";
        String targetExt = isJpeg ? ".jpg" : ".png";
        String rawName = (fileName != null && !fileName.isEmpty())
            ? fileName
            : ((NativeTheme.isCodex() ? "codnexture_" : "hachineo_") + System.currentTimeMillis() + targetExt);
        String safeName = LightboxShareStaging.ensureTargetExtension(share.sanitizeShareFileName(rawName), targetExt);
        File staged = LightboxShareStaging.stageBitmap(appCtx.getFilesDir(), bmp, safeName, isJpeg);
        postSendSharedFile(uiCtx, dialog, staged, mime, theme, share, shareGate);
    }

    private static void shareBitmapAsync(
        Context uiCtx, Context appCtx, Dialog dialog, Bitmap bmp, ImageBlock block, String fileName,
        NativeTheme theme, ShareDelegate share, ShareLifecycleGate shareGate
    ) {
        new Thread(() -> {
            boolean handedToMain = false;
            try {
                stageAndPostBitmap(uiCtx, appCtx, dialog, bmp, block, fileName, theme, share, shareGate);
                handedToMain = true;
            } catch (Exception e) {
                if (shareGate.isAlive()) UiToast.show(uiCtx, theme, NativeTheme.t("分享失败"));
            } finally {
                if (!handedToMain) shareGate.release();
            }
        }, "hachineo-share-img").start();
    }

    private static void postSendSharedFile(
        Context uiCtx, Dialog dialog, File staged, String mime,
        NativeTheme theme, ShareDelegate share, ShareLifecycleGate shareGate
    ) {
        boolean posted = new Handler(Looper.getMainLooper()).post(() -> {
            try {
                Activity act = ThemeAnchorBounds.unwrapActivity(uiCtx);
                boolean actGone = act != null && (act.isFinishing() || act.isDestroyed());
                if (!shareGate.canDeliverToUi(dialog != null && dialog.isShowing(), actGone)) return;
                share.sendSharedFile(uiCtx, staged, mime);
            } catch (Exception e) {
                if (shareGate.isAlive()) UiToast.show(uiCtx, theme, NativeTheme.t("分享失败"));
            } finally {
                shareGate.release();
            }
        });
        if (!posted) shareGate.release();
    }

    private static TextView makeBarBtn(Context ctx, NativeTheme theme, String text) {
        TextView btn = new TextView(ctx);
        btn.setText(text);
        btn.setTextColor(UiColorTokens.LIGHTBOX_BTN_TEXT);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
        btn.setTypeface(theme.uiTypeface);
        btn.setIncludeFontPadding(false);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(theme.dp(12), theme.dp(6), theme.dp(12), theme.dp(6));
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setStateListAnimator(null);
        btn.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(UiColorTokens.LIGHTBOX_BTN_BG);
        bg.setCornerRadius(theme.dpF(9f));
        bg.setStroke(Math.max(1, theme.dp(1f)), UiColorTokens.LIGHTBOX_BTN_STROKE);
        btn.setBackground(bg);
        return btn;
    }
}
