package ha.chi.neo.ui.chat.core;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Matrix;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.chat.contract.ImageFetcher;
import ha.chi.neo.ui.model.ComposerTextUtil;
import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.UiToast;

import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/** 原生全屏图片灯箱（8dp 圆角、0xF0000000 遮罩、底部 .lb-bar 文本按钮、点击遮罩关闭）。 */
public final class ChatLightboxDialog {
    /** 宿主注入的统一分享桥接（隔离 ui/chat/core 与根包桥接层）。 */
    public interface ShareDelegate {
        boolean isBridgeOnly();
        java.io.File prepareLocalShareFile(Context appCtx, java.io.File localFile) throws Exception;
        String sanitizeShareFileName(String rawName);
        void sendSharedFile(Context uiCtx, java.io.File staged, String mime) throws Exception;
    }

    private ChatLightboxDialog() {}

    /** 纯 JVM 可测灯箱栏安全内边距计算：[left, top, right, bottom]。 */
    public static int[] computeLightboxTopBarPadding(
        int baseH, int baseTop, int baseBot, int insetLeft, int insetTop, int insetRight
    ) {
        return new int[] {
            baseH + Math.max(0, insetLeft), baseTop + Math.max(0, insetTop),
            baseH + Math.max(0, insetRight), baseBot
        };
    }

    /** 仅拦截不可分享的内部/隐藏 brain 路径（对齐 Web 01-core.js isBlockedBrainPath 与 Share.isBrainArtifact）。 */
    public static boolean isBlockedBrainSharePath(String rawPath) {
        String norm = normalizePath(rawPath);
        String marker = "/.gemini/antigravity-cli/brain/";
        int idx = norm.indexOf(marker);
        if (idx < 0) return false;
        String rest = norm.substring(idx + marker.length());
        List<String> segs = new ArrayList<>();
        for (String seg : rest.split("/")) if (!seg.isEmpty()) segs.add(seg);
        if (segs.size() < 2 || segs.get(0).startsWith(".")) return true;
        for (int i = 1; i < segs.size(); i++) {
            String seg = segs.get(i);
            if (seg.startsWith(".") && !(".user_uploaded".equals(seg) && i < segs.size() - 1)) return true;
        }
        return false;
    }

    private static String normalizePath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) return "";
        List<String> out = new ArrayList<>();
        for (String seg : rawPath.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) continue;
            if ("..".equals(seg)) { if (!out.isEmpty()) out.remove(out.size() - 1); }
            else out.add(seg);
        }
        return (rawPath.startsWith("/") ? "/" : "") + String.join("/", out);
    }

    /** 纯 JVM 可测灯箱标题文件名提取（对齐 Web split("/").pop()）。 */
    public static String extractFilename(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String s = raw;
        int q = s.indexOf('?'); if (q >= 0) s = s.substring(0, q);
        int h = s.indexOf('#'); if (h >= 0) s = s.substring(0, h);
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        String base = slash >= 0 && slash + 1 < s.length() ? s.substring(slash + 1) : s;
        return ComposerTextUtil.displayAttachmentName(s, base);
    }

    public static void show(Context ctx, ImageBlock block, ImageFetcher fetcher, NativeTheme theme, ShareDelegate share) {
        if (ctx == null || block == null || fetcher == null) return;
        Dialog dialog = new Dialog(ctx, ThemeDialogHelper.resolveNoAnimDialogTheme(ctx, theme.dark));
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        FrameLayout root = new FrameLayout(ctx);
        root.setBackgroundColor(0xF0000000);
        root.setOnClickListener(v -> dialog.dismiss());

        ZoomImageView img = new ZoomImageView(ctx, theme.dpF(8f));
        img.setPadding(theme.dp(8), theme.dp(24), theme.dp(8), theme.dp(68));
        root.addView(img, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final int baseH = theme.dp(16), baseTop = theme.dp(10), baseBot = theme.dp(16);
        LinearLayout lbBar = new LinearLayout(ctx);
        lbBar.setOrientation(LinearLayout.HORIZONTAL);
        lbBar.setGravity(Gravity.CENTER_VERTICAL);
        lbBar.setPadding(baseH, baseTop, baseH, baseBot);
        lbBar.setClickable(true);
        root.addView(lbBar, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));

        final int maxW = ctx.getResources().getDisplayMetrics().widthPixels;
        final int maxH = ctx.getResources().getDisplayMetrics().heightPixels;

        TextView caption = new TextView(ctx);
        String rawSrc = !block.path().isEmpty() ? block.path() : (!block.alt().isEmpty() ? block.alt() : block.url());
        String fileName = extractFilename(rawSrc);
        caption.setText(fileName.isEmpty() ? rawSrc : fileName);
        caption.setTextColor(0xFFD0D5DC);
        caption.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
        caption.setTypeface(theme.uiTypeface);
        caption.setIncludeFontPadding(false);
        caption.setMaxLines(1);
        caption.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        caption.setMaxWidth(Math.max(theme.dp(100), Math.round(maxW * 0.52f)));
        LinearLayout.LayoutParams capLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        capLp.setMarginEnd(theme.dp(10));
        lbBar.addView(caption, capLp);

        boolean hideShare = share == null || isBlockedBrainSharePath(block.path());
        TextView shareBtn = makeBarBtn(ctx, theme, NativeTheme.t("分享"));
        shareBtn.setVisibility(hideShare ? View.GONE : View.VISIBLE);
        lbBar.addView(shareBtn);

        TextView closeBtn = makeBarBtn(ctx, theme, NativeTheme.t("关闭"));
        LinearLayout.LayoutParams closeLp = (LinearLayout.LayoutParams) closeBtn.getLayoutParams();
        closeLp.setMarginStart(hideShare ? 0 : theme.dp(10));
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        lbBar.addView(closeBtn, closeLp);

        TextView loading = new TextView(ctx);
        loading.setText(NativeTheme.t("加载原图中…"));
        loading.setTextColor(Color.LTGRAY);
        loading.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(14f));
        loading.setTypeface(theme.uiTypeface);
        loading.setIncludeFontPadding(false);
        loading.setGravity(Gravity.CENTER);
        root.addView(loading, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int l, t, r, b;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets ins = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                l = ins.left; t = ins.top; r = ins.right; b = ins.bottom;
            } else {
                l = insets.getSystemWindowInsetLeft(); t = insets.getSystemWindowInsetTop();
                r = insets.getSystemWindowInsetRight(); b = insets.getSystemWindowInsetBottom();
                if (Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null) {
                    DisplayCutout dc = insets.getDisplayCutout();
                    l = Math.max(l, dc.getSafeInsetLeft()); t = Math.max(t, dc.getSafeInsetTop()); r = Math.max(r, dc.getSafeInsetRight());
                }
            }
            int[] pad = computeLightboxTopBarPadding(baseH, baseTop, baseBot + Math.max(0, b), l, 0, r);
            lbBar.setPadding(pad[0], pad[1], pad[2], pad[3]);
            img.setPadding(theme.dp(8) + Math.max(0, l), theme.dp(24) + Math.max(0, t),
                theme.dp(8) + Math.max(0, r), theme.dp(68) + Math.max(0, b));
            return insets;
        });

        configureWindow(dialog.getWindow());
        dialog.setContentView(root);
        ThemeDialogHelper.showZeroAnim(dialog); UiToast.bindDialog(dialog);
        root.requestApplyInsets();

        final Bitmap[] loadedBmp = new Bitmap[1];
        final AtomicBoolean sharing = new AtomicBoolean(false);
        final Context appCtx = ctx.getApplicationContext();

        shareBtn.setOnClickListener(v -> {
            if (sharing.get() || hideShare) return;
            if (!share.isBridgeOnly() && !block.path().isEmpty()) {
                java.io.File local = new java.io.File(block.path());
                if (local.isFile() && local.canRead()) {
                    shareLocalFileAsync(ctx, appCtx, local, theme, share, sharing);
                    return;
                }
            }
            Bitmap cur = loadedBmp[0];
            if (cur != null && !cur.isRecycled()) { shareBitmapAsync(ctx, appCtx, cur, block, fileName, theme, share, sharing); return; }
            sharing.set(true);
            fetcher.loadImage(block.path(), block.url(), maxW, maxH, new ImageFetcher.Callback() {
                @Override public void onLoaded(Bitmap bitmap) {
                    if (bitmap != null && !bitmap.isRecycled()) {
                        loadedBmp[0] = bitmap;
                        shareBitmapAsync(ctx, appCtx, bitmap, block, fileName, theme, share, sharing);
                    } else { sharing.set(false); toastMain(ctx, theme, NativeTheme.t("分享失败")); }
                }
                @Override public void onError(String reason) { sharing.set(false); toastMain(ctx, theme, NativeTheme.t("分享失败")); }
            });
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
                String err = reason == null || reason.isEmpty() ? NativeTheme.t("未知错误") : reason;
                loading.setText(NativeTheme.f("加载失败：{0}", err));
            }
        });
    }

    private static void configureWindow(Window win) {
        if (win == null) return;
        win.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        win.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        win.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        win.getDecorView().setPadding(0, 0, 0, 0);
        win.setStatusBarColor(Color.TRANSPARENT);
        win.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 30) win.setDecorFitsSystemWindows(false);
        else win.getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        WindowManager.LayoutParams wlp = win.getAttributes();
        if (Build.VERSION.SDK_INT >= 28) {
            wlp.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            win.setAttributes(wlp);
        }
    }

    private static TextView makeBarBtn(Context ctx, NativeTheme theme, String text) {
        TextView btn = new TextView(ctx);
        btn.setText(text);
        btn.setTextColor(Color.WHITE);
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
        bg.setColor(0x26FFFFFF);
        bg.setCornerRadius(theme.dpF(9f));
        bg.setStroke(Math.max(1, theme.dp(1f)), 0x4DFFFFFF);
        btn.setBackground(bg);
        return btn;
    }

    private static void shareLocalFileAsync(Context uiCtx, Context appCtx, java.io.File localFile, NativeTheme theme, ShareDelegate share, AtomicBoolean sharing) {
        sharing.set(true);
        new Thread(() -> {
            try {
                java.io.File staged = share.prepareLocalShareFile(appCtx, localFile);
                new Handler(Looper.getMainLooper()).post(() -> {
                    if (uiCtx instanceof android.app.Activity a && (a.isFinishing() || a.isDestroyed())) return;
                    try { share.sendSharedFile(uiCtx, staged, ""); }
                    catch (Exception e) { toastMain(uiCtx, theme, NativeTheme.t("分享失败")); }
                });
            } catch (Exception e) {
                String msg = e.getMessage();
                toastMain(uiCtx, theme, (msg != null && !msg.trim().isEmpty()) ? msg.trim() : NativeTheme.t("分享失败"));
            } finally { sharing.set(false); }
        }, "hachineo-share-img-file").start();
    }

    private static void shareBitmapAsync(Context uiCtx, Context appCtx, Bitmap bmp, ImageBlock block, String fileName, NativeTheme theme, ShareDelegate share, AtomicBoolean sharing) {
        sharing.set(true);
        new Thread(() -> {
            java.io.File sub = null;
            try {
                String rawSrc = !block.path().isEmpty() ? block.path() : block.url();
                int qIdx = rawSrc.indexOf('?'), hIdx = rawSrc.indexOf('#');
                int cut = (qIdx >= 0 && hIdx >= 0) ? Math.min(qIdx, hIdx) : Math.max(qIdx, hIdx);
                String src = (cut >= 0 ? rawSrc.substring(0, cut) : rawSrc).toLowerCase(Locale.ROOT);
                boolean isJpeg = !bmp.hasAlpha() && (src.endsWith(".jpg") || src.endsWith(".jpeg")
                    || src.endsWith(".heic") || src.endsWith(".heif") || src.endsWith(".hif") || src.endsWith(".avif"));
                Bitmap.CompressFormat fmt = isJpeg ? Bitmap.CompressFormat.JPEG : Bitmap.CompressFormat.PNG;
                String mime = isJpeg ? "image/jpeg" : "image/png";
                String targetExt = isJpeg ? ".jpg" : ".png";
                String rawName = (fileName != null && !fileName.isEmpty())
                    ? fileName : ((NativeTheme.isCodex() ? "codnexture_" : "hachineo_") + System.currentTimeMillis() + targetExt);
                String safeName = share.sanitizeShareFileName(rawName);
                int dot = safeName.lastIndexOf('.');
                if (dot > 0) {
                    String ext = safeName.substring(dot + 1).toLowerCase(Locale.ROOT);
                    if (ext.isEmpty() || (ext.length() <= 8 && ext.matches(".*[a-z].*") && ext.matches("[a-z0-9]+"))) {
                        safeName = safeName.substring(0, dot) + targetExt;
                    } else safeName = safeName + targetExt;
                } else safeName = safeName + targetExt;
                java.io.File dir = new java.io.File(appCtx.getFilesDir(), "cache/share/img");
                if (!dir.exists() && !dir.mkdirs()) throw new IllegalStateException("Cannot create share img dir");
                long cutoff = System.currentTimeMillis() - 24L * 3600L * 1000L;
                java.io.File[] old = dir.listFiles();
                if (old != null) for (java.io.File o : old) if (o.lastModified() < cutoff) deleteQuiet(o);
                java.security.SecureRandom rng = new java.security.SecureRandom();
                do { sub = new java.io.File(dir, Long.toString(System.currentTimeMillis(), 36) + "-" + Integer.toHexString(rng.nextInt())); } while (sub.exists());
                if (!sub.mkdirs()) throw new IllegalStateException("Cannot create share img subdir");
                java.io.File outFile = new java.io.File(sub, safeName);
                Bitmap flat = null;
                try (OutputStream out = new java.io.FileOutputStream(outFile)) {
                    Bitmap outBmp = bmp;
                    if (isJpeg && bmp.getConfig() != Bitmap.Config.ARGB_8888) {
                        flat = Bitmap.createBitmap(bmp.getWidth(), bmp.getHeight(), Bitmap.Config.ARGB_8888);
                        Canvas cv = new Canvas(flat); cv.drawColor(Color.WHITE); cv.drawBitmap(bmp, 0f, 0f, null);
                        outBmp = flat;
                    }
                    if (!outBmp.compress(fmt, isJpeg ? 95 : 100, out)) throw new IllegalStateException("Bitmap compress failed");
                } finally {
                    if (flat != null && !flat.isRecycled()) flat.recycle();
                }
                final java.io.File staged = outFile;
                new Handler(Looper.getMainLooper()).post(() -> {
                    if (uiCtx instanceof android.app.Activity a && (a.isFinishing() || a.isDestroyed())) return;
                    try { share.sendSharedFile(uiCtx, staged, mime); }
                    catch (Exception e) { toastMain(uiCtx, theme, NativeTheme.t("分享失败")); }
                });
            } catch (Exception e) {
                deleteQuiet(sub);
                toastMain(uiCtx, theme, NativeTheme.t("分享失败"));
            } finally { sharing.set(false); }
        }, "hachineo-share-img").start();
    }

    private static void deleteQuiet(java.io.File target) {
        if (target == null || !target.exists()) return;
        java.io.File[] kids = target.isDirectory() ? target.listFiles() : null;
        if (kids != null) for (java.io.File k : kids) deleteQuiet(k);
        if (!target.delete()) { /* 忽略清理临时分享图片失败 */ }
    }

    private static void toastMain(Context ctx, NativeTheme theme, String msg) { UiToast.show(ctx, theme, msg); }

    private static final class ZoomImageView extends ImageView {
        private final Matrix matrix = new Matrix();
        private final ScaleGestureDetector scaleDetector;
        private final RectF imgBounds = new RectF();
        private final Path clipPath = new Path();
        private final float cornerPx;
        private float scale = 1f, lastX, lastY;
        private boolean dragging;
        private long lastTapAt;

        ZoomImageView(Context ctx, float cornerPx) {
            super(ctx);
            this.cornerPx = Math.max(0f, cornerPx);
            setScaleType(ScaleType.FIT_CENTER);
            scaleDetector = new ScaleGestureDetector(ctx, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector d) {
                    float next = Math.max(1f, Math.min(4f, scale * d.getScaleFactor()));
                    float factor = next / scale;
                    scale = next;
                    if (scale <= 1.01f) resetZoom();
                    else { setScaleType(ScaleType.MATRIX); matrix.postScale(factor, factor, d.getFocusX(), d.getFocusY()); setImageMatrix(matrix); }
                    return true;
                }
            });
        }

        private boolean computeDisplayedImageRect(RectF out) {
            Drawable d = getDrawable();
            if (d == null || d.getIntrinsicWidth() <= 0 || d.getIntrinsicHeight() <= 0) return false;
            out.set(0f, 0f, d.getIntrinsicWidth(), d.getIntrinsicHeight());
            getImageMatrix().mapRect(out);
            out.offset(getPaddingLeft(), getPaddingTop());
            return !out.isEmpty();
        }

        private void resetZoom() { scale = 1f; matrix.reset(); setScaleType(ScaleType.FIT_CENTER); }

        @Override protected void onDraw(Canvas canvas) {
            if (cornerPx > 0f && scale <= 1.01f && computeDisplayedImageRect(imgBounds)) {
                clipPath.reset();
                clipPath.addRoundRect(imgBounds, cornerPx, cornerPx, Path.Direction.CW);
                int saved = canvas.save();
                canvas.clipPath(clipPath);
                super.onDraw(canvas);
                canvas.restoreToCount(saved);
                return;
            }
            super.onDraw(canvas);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int act = e.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN && scale <= 1.01f && e.getPointerCount() == 1) {
                if (!computeDisplayedImageRect(imgBounds) || !imgBounds.contains(e.getX(), e.getY())) return false;
            }
            scaleDetector.onTouchEvent(e);
            if (act == MotionEvent.ACTION_DOWN) {
                long now = e.getEventTime();
                if (now - lastTapAt < 280L) { resetZoom(); lastTapAt = 0; return true; }
                lastTapAt = now; lastX = e.getX(); lastY = e.getY(); dragging = scale > 1.01f;
            } else if (act == MotionEvent.ACTION_MOVE && dragging && !scaleDetector.isInProgress()) {
                matrix.postTranslate(e.getX() - lastX, e.getY() - lastY); setImageMatrix(matrix);
                lastX = e.getX(); lastY = e.getY();
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                dragging = false;
            }
            return true;
        }
    }
}
