package ha.chi.neo.ui.settings;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.media.ExifInterface;
import android.net.Uri;
import android.util.Base64;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.SeekBar;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.SettingsGeneralModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.function.Consumer;

/** {@link GeneralDialogsHelper} 的 160×160 JPEG 方形头像安全解码、EXIF 校正与手势裁剪弹窗。 */
final class GeneralAvatarCropHelper {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int AVATAR_MAX_DIM = 8192;
    private static final int AVATAR_SAMPLE_TARGET = 1024;
    private static final int AVATAR_THUMB_TARGET = 256;
    private static final int AVATAR_OUT_PX = 160;
    private static final int AVATAR_MAX_JPEG_BYTES = 35_000;
    private static final long AVATAR_MAX_PIXELS = 16_000_000L;

    private GeneralAvatarCropHelper() {}

    private static int computeSafeSample(int w, int h, int target) {
        if (w <= 0 || h <= 0 || w > AVATAR_MAX_DIM || h > AVATAR_MAX_DIM || (long) w * (long) h > AVATAR_MAX_PIXELS) {
            return -1;
        }
        int sample = 1;
        while ((w / sample) > target || (h / sample) > target) {
            sample <<= 1;
        }
        return sample;
    }

    static Bitmap decodeAvatarDataUrl(String dataUrl) {
        if (dataUrl == null || dataUrl.length() > SettingsGeneralModels.MAX_AVATAR_DATA_URL_CHARS) return null;
        int comma = dataUrl.indexOf(";base64,");
        if (comma <= 0) return null;
        try {
            byte[] bytes = Base64.decode(dataUrl.substring(comma + 8), Base64.DEFAULT);
            if (bytes == null || bytes.length == 0) return null;
            BitmapFactory.Options b = new BitmapFactory.Options();
            b.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, b);
            int sample = computeSafeSample(b.outWidth, b.outHeight, AVATAR_THUMB_TARGET);
            if (sample < 1) return null;
            BitmapFactory.Options dec = new BitmapFactory.Options();
            dec.inSampleSize = sample;
            dec.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, dec);
        } catch (Throwable ignored) {
            /* 拦截超大维度炸弹、OOM 或损坏本地头像回退首字母 */
            return null;
        }
    }

    static Bitmap decodeAvatarBitmapSafely(Context ctx, Uri uri) {
        if (ctx == null || uri == null) return null;
        try {
            NativeHostBridge.checkNotOwnPrivateUri(ctx, uri);
            Bitmap dec28 = NativeHostBridge.decodeBitmapUri(ctx, uri, AVATAR_SAMPLE_TARGET);
            if (dec28 != null) return dec28;
            BitmapFactory.Options b = new BitmapFactory.Options();
            b.inJustDecodeBounds = true;
            try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
                if (in == null) return null;
                BitmapFactory.decodeStream(in, null, b);
            }
            int sample = computeSafeSample(b.outWidth, b.outHeight, AVATAR_SAMPLE_TARGET);
            if (sample < 1) return null;
            BitmapFactory.Options dec = new BitmapFactory.Options();
            dec.inSampleSize = sample;
            dec.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap bmp;
            try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
                if (in == null) return null;
                bmp = BitmapFactory.decodeStream(in, null, dec);
            }
            return bmp == null ? null : applyExifSafely(ctx, uri, bmp);
        } catch (IllegalArgumentException | OutOfMemoryError fatal) {
            /* 维度超限或 OOM 直接终止，不回退 BitmapFactory 重复硬解 */
            return null;
        } catch (Throwable ignored) {
            /* 拦截权限异常或损坏图像 */
            return null;
        }
    }

    private static Bitmap applyExifSafely(Context ctx, Uri uri, Bitmap src) {
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) return src;
            int ori = new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            int deg = ori == ExifInterface.ORIENTATION_ROTATE_90 ? 90
                : (ori == ExifInterface.ORIENTATION_ROTATE_180 ? 180
                : (ori == ExifInterface.ORIENTATION_ROTATE_270 ? 270 : 0));
            if (deg == 0) return src;
            Matrix m = new Matrix();
            m.postRotate(deg);
            Bitmap rot = Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
            if (rot != src) src.recycle();
            return rot;
        } catch (Throwable ignored) {
            /* EXIF 读取或旋转失败时保留原图 */
            return src;
        }
    }

    static FormControlsKit.GoldenDialog showAvatarCropper(
        Context ctx,
        NativeTheme t,
        Bitmap sourceBitmap,
        Consumer<String> onCroppedDataUrl,
        Consumer<FormControlsKit.GoldenDialog> onDismiss
    ) {
        AvatarCropView[] ref = new AvatarCropView[1];
        Runnable cleanup = () -> {
            if (ref[0] != null) ref[0].releaseBitmap();
            if (sourceBitmap != null && !sourceBitmap.isRecycled()) sourceBitmap.recycle();
        };
        try {
            FormControlsKit.GoldenDialog dlg = new FormControlsKit.GoldenDialog(ctx, t, NativeTheme.t("换头像"), 420);
            LinearLayout body = dlg.body();
            AvatarCropView cropView = new AvatarCropView(ctx, t, sourceBitmap);
            ref[0] = cropView;
            body.addView(cropView, new LinearLayout.LayoutParams(MP, t.dp(260)));

            SeekBar zoomBar = new SeekBar(ctx);
            zoomBar.setMax(300);
            zoomBar.setProgress(0);
            zoomBar.setProgressTintList(ColorStateList.valueOf(t.accent));
            zoomBar.setThumbTintList(ColorStateList.valueOf(t.accent));
            cropView.onZoomFactorChanged = f -> {
                int p = Math.max(0, Math.min(300, Math.round((f - 1f) * 100f)));
                if (zoomBar.getProgress() != p) zoomBar.setProgress(p);
            };
            zoomBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                    if (fromUser) cropView.setZoomFactor(1f + p / 100f);
                }
                @Override public void onStartTrackingTouch(SeekBar sb) {}
                @Override public void onStopTrackingTouch(SeekBar sb) {}
            });
            body.addView(zoomBar, GeneralDialogsHelper.llp(MP, WC, 0, t.dp(12), 0, 0));

            dlg.addFooterButton(UiCopy.cancel(), "ghost", () -> GeneralDialogsHelper.safeDismiss(dlg));
            dlg.addFooterButton(UiCopy.save(), "primary", () -> {
                String dataUrl = cropView.exportCroppedDataUrl();
                GeneralDialogsHelper.safeDismiss(dlg);
                if (dataUrl != null && !dataUrl.isEmpty() && onCroppedDataUrl != null) {
                    onCroppedDataUrl.accept(dataUrl);
                }
            });
            dlg.setOnDismiss(() -> {
                cleanup.run();
                if (onDismiss != null) onDismiss.accept(dlg);
            });
            dlg.show();
            return dlg;
        } catch (RuntimeException ignored) {
            /* 窗口无效或展示失败时释放源位图防泄漏 */
            cleanup.run();
            return null;
        }
    }

    private static final class AvatarCropView extends View {
        private final Paint bmpP = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint maskP = new Paint();
        private final Paint frameP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint gridP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Matrix drawM = new Matrix();
        private final RectF cropR = new RectF();
        private final ScaleGestureDetector scaleDet;
        private final float marginPx;
        private Bitmap bitmap;
        private float minScale = 1f, scale = 1f, panX, panY, lastX, lastY;
        private int activePointerId = MotionEvent.INVALID_POINTER_ID;
        private boolean wasScaling;
        Consumer<Float> onZoomFactorChanged;

        AvatarCropView(Context ctx, NativeTheme t, Bitmap bmp) {
            super(ctx);
            bitmap = bmp;
            marginPx = t.dpF(18f);
            maskP.setColor(ha.chi.neo.ui.theme.UiColorTokens.CROP_MASK);
            frameP.setStyle(Paint.Style.STROKE);
            frameP.setStrokeWidth(t.dpF(2f));
            frameP.setColor(ha.chi.neo.ui.theme.UiColorTokens.CROP_FRAME);
            gridP.setStyle(Paint.Style.STROKE);
            gridP.setStrokeWidth(t.borderPx(1f));
            gridP.setColor(ha.chi.neo.ui.theme.UiColorTokens.CROP_GRID);
            scaleDet = new ScaleGestureDetector(ctx, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScaleBegin(ScaleGestureDetector d) { wasScaling = true; return true; }
                @Override public boolean onScale(ScaleGestureDetector d) {
                    wasScaling = true;
                    applyScale(scale * d.getScaleFactor(), d.getFocusX(), d.getFocusY());
                    return true;
                }
                @Override public void onScaleEnd(ScaleGestureDetector d) { wasScaling = true; }
            });
        }

        void releaseBitmap() { bitmap = null; invalidate(); }

        void setZoomFactor(float f) {
            applyScale(minScale * Math.max(1f, Math.min(4f, f)), cropR.centerX(), cropR.centerY());
        }

        private void applyScale(float next, float fx, float fy) {
            float cl = Math.max(minScale, Math.min(minScale * 4f, next));
            float r = cl / Math.max(1e-4f, scale);
            panX = fx - (fx - panX) * r;
            panY = fy - (fy - panY) * r;
            scale = cl;
            clampPan();
            syncM();
            invalidate();
            if (onZoomFactorChanged != null) onZoomFactorChanged.accept(scale / Math.max(1e-4f, minScale));
        }

        private void clampPan() {
            if (bitmap == null) return;
            panX = Math.min(cropR.left, Math.max(cropR.right - bitmap.getWidth() * scale, panX));
            panY = Math.min(cropR.top, Math.max(cropR.bottom - bitmap.getHeight() * scale, panY));
        }

        private void syncM() { drawM.reset(); drawM.postScale(scale, scale); drawM.postTranslate(panX, panY); }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            float side = Math.max(32f, Math.min(w, h) - 2f * marginPx);
            cropR.set((w - side) * 0.5f, (h - side) * 0.5f, (w + side) * 0.5f, (h + side) * 0.5f);
            if (bitmap != null && !bitmap.isRecycled()) {
                minScale = Math.max(side / Math.max(1, bitmap.getWidth()), side / Math.max(1, bitmap.getHeight()));
                scale = minScale;
                panX = cropR.centerX() - bitmap.getWidth() * scale * 0.5f;
                panY = cropR.centerY() - bitmap.getHeight() * scale * 0.5f;
                clampPan();
                syncM();
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            if (w <= 0f || h <= 0f) return;
            if (bitmap != null && !bitmap.isRecycled()) c.drawBitmap(bitmap, drawM, bmpP);
            c.drawRect(0f, 0f, w, cropR.top, maskP);
            c.drawRect(0f, cropR.bottom, w, h, maskP);
            c.drawRect(0f, cropR.top, cropR.left, cropR.bottom, maskP);
            c.drawRect(cropR.right, cropR.top, w, cropR.bottom, maskP);
            float t3 = cropR.width() / 3f;
            c.drawLine(cropR.left + t3, cropR.top, cropR.left + t3, cropR.bottom, gridP);
            c.drawLine(cropR.left + 2f * t3, cropR.top, cropR.left + 2f * t3, cropR.bottom, gridP);
            c.drawLine(cropR.left, cropR.top + t3, cropR.right, cropR.top + t3, gridP);
            c.drawLine(cropR.left, cropR.top + 2f * t3, cropR.right, cropR.top + 2f * t3, gridP);
            c.drawRect(cropR, frameP);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            scaleDet.onTouchEvent(ev);
            int act = ev.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) {
                GeneralDialogsAux.disallowParent(this, true);
                activePointerId = ev.getPointerId(0);
                lastX = ev.getX(0);
                lastY = ev.getY(0);
                wasScaling = false;
            } else if (act == MotionEvent.ACTION_POINTER_DOWN) {
                wasScaling = true;
            } else if (act == MotionEvent.ACTION_MOVE) {
                if (scaleDet.isInProgress() || ev.getPointerCount() > 1) {
                    wasScaling = true;
                } else if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                    int idx = ev.findPointerIndex(activePointerId);
                    if (idx >= 0) {
                        float x = ev.getX(idx), y = ev.getY(idx);
                        if (wasScaling) { lastX = x; lastY = y; wasScaling = false; }
                        else { panX += x - lastX; panY += y - lastY; lastX = x; lastY = y; clampPan(); syncM(); invalidate(); }
                    }
                }
            } else if (act == MotionEvent.ACTION_POINTER_UP) {
                int pIdx = ev.getActionIndex();
                if (ev.getPointerId(pIdx) == activePointerId) {
                    int nIdx = pIdx == 0 ? 1 : 0;
                    if (nIdx < ev.getPointerCount()) {
                        activePointerId = ev.getPointerId(nIdx);
                        lastX = ev.getX(nIdx);
                        lastY = ev.getY(nIdx);
                    } else activePointerId = MotionEvent.INVALID_POINTER_ID;
                } else if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                    int idx = ev.findPointerIndex(activePointerId);
                    if (idx >= 0) { lastX = ev.getX(idx); lastY = ev.getY(idx); }
                }
                wasScaling = true;
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                activePointerId = MotionEvent.INVALID_POINTER_ID;
                wasScaling = false;
                GeneralDialogsAux.disallowParent(this, false);
            }
            return true;
        }

        String exportCroppedDataUrl() {
            if (bitmap == null || bitmap.isRecycled() || cropR.width() <= 0f) return "";
            Bitmap out = Bitmap.createBitmap(AVATAR_OUT_PX, AVATAR_OUT_PX, Bitmap.Config.ARGB_8888);
            try {
                Canvas cv = new Canvas(out);
                cv.drawColor(Color.WHITE);
                float k = AVATAR_OUT_PX / cropR.width();
                Matrix m = new Matrix(drawM);
                m.postTranslate(-cropR.left, -cropR.top);
                m.postScale(k, k);
                cv.drawBitmap(bitmap, m, bmpP);
                ByteArrayOutputStream baos = new ByteArrayOutputStream(16384);
                for (int q = 82; q >= 36; q -= 12) {
                    baos.reset();
                    out.compress(Bitmap.CompressFormat.JPEG, q, baos);
                    if (baos.size() <= AVATAR_MAX_JPEG_BYTES) break;
                }
                String url = "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
                return url.length() <= SettingsGeneralModels.MAX_AVATAR_DATA_URL_CHARS ? url : "";
            } catch (Throwable ignored) {
                /* JPEG 编码失败返回空串 */
                return "";
            } finally {
                out.recycle();
            }
        }
    }
}
