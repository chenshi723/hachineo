package com.local.droidhand;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.media.Image;
import android.media.ImageReader;
import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * 虚拟屏帧采集与编码模块（R-135）：
 * - 独占槽内图像到达（{@link #onImageAvailable}）、{@code paddedFrame} 拷贝、帧静默等待、
 *   裁剪/缩放/网格渲染、dHash 与编码缓存；
 * - 所有编码路径受 {@code slot.snapshotLock} 保护，与 {@link SlotRegistry#releaseSlotResources}
 *   协同保证不会在编码中回收在用位图。
 */
final class CoreFrames {

    static final long FIRST_FRAME_WAIT_MS = 1500L;
    static final long SNAPSHOT_LOCK_WAIT_MS = 3000L;

    /** 帧快照响应写出接口，将帧处理与底层 HTTP 套接字写口解耦。 */
    interface FrameResponseWriter {
        boolean sendJsonKeepAlive(int code, JSONObject payload, boolean keepAlive) throws IOException;
        void sendJson(int code, JSONObject payload) throws IOException;
        boolean sendNotModified(Map<String, String> headers, boolean keepAlive) throws IOException;
        boolean sendBytes(int code, String contentType, byte[] body,
                          Map<String, String> headers, boolean keepAlive) throws IOException;
    }

    /** 单次快照请求的归一化参数。 */
    static final class SnapshotRequest {
        final int max;
        final boolean grid;
        final boolean jpeg;
        final int quality;
        final boolean b64;
        final String cropParam;
        final long sinceSeq;
        final String ifNoneMatch;

        SnapshotRequest(int max, boolean grid, boolean jpeg, int quality,
                        boolean b64, String cropParam, long sinceSeq, String ifNoneMatch) {
            this.max = max;
            this.grid = grid;
            this.jpeg = jpeg;
            this.quality = quality;
            this.b64 = b64;
            this.cropParam = cropParam;
            this.sinceSeq = sinceSeq;
            this.ifNoneMatch = ifNoneMatch;
        }
    }

    private CoreFrames() {
    }

    static void putFrameSummary(SlotRegistry.DisplaySlot slot, JSONObject target)
            throws JSONException {
        boolean hasFrame;
        long frameAt;
        long seq;
        synchronized (slot.FRAME_LOCK) {
            hasFrame = slot.pendingImage != null || slot.paddedFrame != null;
            frameAt = slot.lastFrameAt;
            seq = slot.frameSeq;
        }
        target.put("frame_seq", seq);
        target.put("has_frame", hasFrame);
        target.put("frame_age_ms", hasFrame ? SystemClock.elapsedRealtime() - frameAt : -1);
    }

    static void onImageAvailable(SlotRegistry.DisplaySlot slot, ImageReader source,
                                 SlotRegistry.ErrorReporter errorReporter) {
        Image next = null;
        try {
            next = source.acquireLatestImage();
            if (next == null) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            Image previous = null;
            synchronized (slot.FRAME_LOCK) {
                if (!slot.destroyed) {
                    previous = slot.pendingImage;
                    slot.pendingImage = next;
                    next = null;
                    slot.frameSeq++;
                    slot.lastFrameAt = now;
                    slot.FRAME_LOCK.notifyAll();
                }
            }
            if (previous != null) {
                try {
                    previous.close();
                } catch (Throwable ignored) {
                    // 丢弃旧帧时忽略关闭异常
                }
            }
        } catch (Throwable t) {
            errorReporter.report(t);
        } finally {
            if (next != null) {
                try {
                    next.close();
                } catch (Throwable ignored) {
                    // 兜底释放未入队图像时忽略关闭异常
                }
            }
        }
    }

    /**
     * 复用单一 paddedFrame 把 Image 零/低拷贝更新到内存；
     * 返回 paddedFrame 中实际有效画面像素区（可能是 strideWidth 含右侧 padding）。
     */
    static void updatePaddedFrame(SlotRegistry.DisplaySlot slot, Image image) {
        Image.Plane[] planes = image.getPlanes();
        if (planes == null || planes.length == 0) {
            throw new IllegalStateException("NO_IMAGE_PLANES");
        }
        Image.Plane plane = planes[0];
        ByteBuffer buffer = plane.getBuffer();
        if (buffer == null) {
            throw new IllegalStateException("NO_IMAGE_BUFFER");
        }
        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();
        int rowBytes = slot.slotWidth * 4;
        if (pixelStride != 4 || rowStride < rowBytes) {
            throw new IllegalStateException("INVALID_STRIDE pixel=" + pixelStride
                    + " row=" + rowStride + " width=" + slot.slotWidth);
        }

        int stridePixels = (rowStride % 4 == 0) ? (rowStride / 4) : slot.slotWidth;
        int fullNeeded = rowStride * slot.slotHeight;
        int minNeeded = (slot.slotHeight - 1) * rowStride + rowBytes;
        buffer.rewind();
        if (buffer.capacity() < minNeeded) {
            throw new IllegalStateException("BUFFER_TOO_SMALL capacity="
                    + buffer.capacity() + " needed=" + minNeeded);
        }

        boolean directStrideCopy = (rowStride % 4 == 0) && (buffer.capacity() >= fullNeeded);
        int targetBmpWidth = directStrideCopy ? stridePixels : slot.slotWidth;
        if (slot.paddedFrame == null
                || slot.paddedFrame.isRecycled()
                || slot.paddedFrame.getWidth() != targetBmpWidth
                || slot.paddedFrame.getHeight() != slot.slotHeight) {
            if (slot.paddedFrame != null && !slot.paddedFrame.isRecycled()) {
                slot.paddedFrame.recycle();
            }
            slot.paddedFrame = Bitmap.createBitmap(
                    targetBmpWidth, slot.slotHeight, Bitmap.Config.ARGB_8888);
            slot.paddedFrameStrideWidth = targetBmpWidth;
        }

        if (directStrideCopy) {
            if (buffer.remaining() < fullNeeded) {
                buffer.limit(fullNeeded);
            }
            slot.paddedFrame.copyPixelsFromBuffer(buffer);
        } else {
            int packedSize = rowBytes * slot.slotHeight;
            if (slot.fallbackStaging == null || slot.fallbackStaging.length != packedSize) {
                slot.fallbackStaging = new byte[packedSize];
            }
            for (int y = 0; y < slot.slotHeight; y++) {
                buffer.position(y * rowStride);
                buffer.get(slot.fallbackStaging, y * rowBytes, rowBytes);
            }
            slot.paddedFrame.copyPixelsFromBuffer(ByteBuffer.wrap(slot.fallbackStaging));
        }
    }

    static JSONObject waitSettle(SlotRegistry.DisplaySlot slot,
                                 int quietMs, int timeoutMs, long afterSeq,
                                 BooleanSupplier isRunning) throws JSONException {
        if (slot == null) {
            return Json.error("display_not_found");
        }
        long start = SystemClock.elapsedRealtime();
        long deadline = start + timeoutMs;
        boolean settled = false;
        long seq;
        long frameAt;
        synchronized (slot.FRAME_LOCK) {
            while (isRunning.getAsBoolean() && !slot.destroyed) {
                long now = SystemClock.elapsedRealtime();
                seq = slot.frameSeq;
                frameAt = slot.lastFrameAt;
                long quietFor = frameAt > 0L ? (now - frameAt) : 0L;
                boolean seqOk = afterSeq <= 0L || seq > afterSeq;
                if (seqOk && frameAt > 0L && quietFor >= quietMs) {
                    settled = true;
                    break;
                }
                long remTotal = deadline - now;
                if (remTotal <= 0L) {
                    break;
                }
                long waitFor = remTotal;
                if (seqOk && frameAt > 0L) {
                    waitFor = Math.min(remTotal, Math.max(1L, quietMs - quietFor));
                }
                try {
                    slot.FRAME_LOCK.wait(waitFor);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            seq = slot.frameSeq;
            frameAt = slot.lastFrameAt;
        }
        long elapsed = SystemClock.elapsedRealtime() - start;
        JSONObject res = Json.ok();
        res.put("display_id", slot.displayId);
        res.put("settled", settled);
        res.put("timed_out", !settled);
        res.put("frame_seq", seq);
        res.put("quiet_ms", quietMs);
        res.put("elapsed_ms", elapsed);
        res.put("frame_age_ms", frameAt > 0L ? SystemClock.elapsedRealtime() - frameAt : -1L);
        return res;
    }

    static Rect parseCrop(String cropStr, int maxW, int maxH)
            throws VsCore.InvalidParameterException {
        if (cropStr == null || cropStr.isEmpty()) {
            return new Rect(0, 0, maxW, maxH);
        }
        String[] parts = cropStr.split(",");
        if (parts.length != 4) {
            throw new VsCore.InvalidParameterException("crop must be x1,y1,x2,y2");
        }
        try {
            int x1 = Math.max(0, Math.min(Integer.parseInt(parts[0].trim()), maxW));
            int y1 = Math.max(0, Math.min(Integer.parseInt(parts[1].trim()), maxH));
            int x2 = Math.max(0, Math.min(Integer.parseInt(parts[2].trim()), maxW));
            int y2 = Math.max(0, Math.min(Integer.parseInt(parts[3].trim()), maxH));
            if (x1 >= x2 || y1 >= y2) {
                throw new VsCore.InvalidParameterException("crop rectangle is empty");
            }
            return new Rect(x1, y1, x2, y2);
        } catch (NumberFormatException e) {
            throw new VsCore.InvalidParameterException("crop coordinates must be integers");
        }
    }

    static String computeDHash(SlotRegistry.DisplaySlot slot, Bitmap src) {
        if (src == null || src.isRecycled()) {
            return "";
        }
        if (slot.dhashBitmap == null || slot.dhashBitmap.isRecycled()) {
            slot.dhashBitmap = Bitmap.createBitmap(9, 8, Bitmap.Config.ARGB_8888);
            slot.dhashCanvas = new Canvas(slot.dhashBitmap);
            slot.dhashPixels = new int[72];
        }
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC));
        slot.dhashCanvas.drawBitmap(src,
                new Rect(0, 0, src.getWidth(), src.getHeight()),
                new Rect(0, 0, 9, 8), paint);
        slot.dhashBitmap.getPixels(slot.dhashPixels, 0, 9, 0, 0, 9, 8);
        long hash = 0L;
        int bit = 0;
        for (int y = 0; y < 8; y++) {
            int rowOffset = y * 9;
            for (int x = 0; x < 8; x++) {
                int p1 = slot.dhashPixels[rowOffset + x];
                int p2 = slot.dhashPixels[rowOffset + x + 1];
                int l1 = (((p1 >> 16) & 0xff) * 77 + ((p1 >> 8) & 0xff) * 150 + (p1 & 0xff) * 29) >> 8;
                int l2 = (((p2 >> 16) & 0xff) * 77 + ((p2 >> 8) & 0xff) * 150 + (p2 & 0xff) * 29) >> 8;
                if (l1 > l2) {
                    hash |= (1L << bit);
                }
                bit++;
            }
        }
        return String.format(Locale.ROOT, "%016x", hash);
    }

    static boolean etagMatches(String ifNoneMatch, String etag) {
        if (ifNoneMatch == null || ifNoneMatch.isEmpty() || etag == null || etag.isEmpty()) {
            return false;
        }
        String target = stripTag(etag);
        for (String part : ifNoneMatch.split(",")) {
            String candidate = stripTag(part);
            if ("*".equals(candidate) || target.equals(candidate)) {
                return true;
            }
        }
        return false;
    }

    static String stripTag(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.startsWith("W/") || s.startsWith("w/")) {
            s = s.substring(2).trim();
        }
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1);
        }
        return s;
    }

    static boolean snapshot(SlotRegistry.DisplaySlot slot,
                            SnapshotRequest req,
                            BooleanSupplier isRunning,
                            SlotRegistry.ErrorReporter errorReporter,
                            FrameResponseWriter writer,
                            boolean keepAlive) throws Exception {
        if (slot == null) {
            return writer.sendJsonKeepAlive(404, Json.error("display_not_found"), keepAlive);
        }
        Rect cropRect = parseCrop(req.cropParam, slot.slotWidth, slot.slotHeight);

        if (!slot.snapshotLock.tryAcquire(SNAPSHOT_LOCK_WAIT_MS, TimeUnit.MILLISECONDS)) {
            writer.sendJson(503, Json.error("screenshot_busy"));
            return false;
        }
        try {
            if (slot.destroyed) {
                return writer.sendJsonKeepAlive(404, Json.error("display_not_found"), keepAlive);
            }
            Image imageToConsume = null;
            long activeSeq;
            synchronized (slot.FRAME_LOCK) {
                long deadline = SystemClock.elapsedRealtime() + FIRST_FRAME_WAIT_MS;
                while (slot.frameSeq == 0 && isRunning.getAsBoolean() && !slot.destroyed) {
                    long remaining = deadline - SystemClock.elapsedRealtime();
                    if (remaining <= 0L) {
                        break;
                    }
                    try {
                        slot.FRAME_LOCK.wait(remaining);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                if (slot.destroyed) {
                    return writer.sendJsonKeepAlive(404, Json.error("display_not_found"), keepAlive);
                }
                activeSeq = slot.frameSeq;
                if (slot.pendingImage != null) {
                    imageToConsume = slot.pendingImage;
                    slot.pendingImage = null;
                } else if (slot.paddedFrame == null || slot.paddedFrame.isRecycled()) {
                    return writer.sendJsonKeepAlive(200, Json.error("frame_not_ready"), keepAlive);
                }
            }

            String paramsKey = slot.displayId + ":" + cropRect.left + "," + cropRect.top + ","
                    + cropRect.right + "," + cropRect.bottom + ":" + req.max + ":" + req.grid + ":"
                    + (req.jpeg ? "jpg" : "png") + ":" + req.quality;
            String fullCacheKey = activeSeq + ":" + paramsKey;
            String ifNoneMatch = req.ifNoneMatch;
            long sinceSeq = req.sinceSeq;

            // 若无待消费新帧，先检查编码缓存与 304
            if (imageToConsume == null && fullCacheKey.equals(slot.encodedCacheKey)
                    && slot.encodedBytes != null) {
                if (etagMatches(ifNoneMatch, slot.encodedETag)
                        || (sinceSeq > 0L && sinceSeq == activeSeq)) {
                    Map<String, String> h304 = snapshotHeaders(
                            slot, slot.encodedOutWidth, slot.encodedOutHeight,
                            activeSeq, slot.encodedETag, slot.encodedDHash);
                    return writer.sendNotModified(h304, keepAlive);
                }
                return deliverEncoded(slot, writer, slot.encodedMime, slot.encodedBytes,
                        slot.encodedOutWidth, slot.encodedOutHeight, activeSeq,
                        slot.encodedETag, slot.encodedDHash, req.b64, keepAlive);
            }

            return renderAndEncode(slot, imageToConsume, cropRect, req,
                    activeSeq, paramsKey, fullCacheKey, errorReporter, writer, keepAlive);
        } finally {
            slot.snapshotLock.release();
        }
    }

    private static boolean renderAndEncode(SlotRegistry.DisplaySlot slot,
                                           Image imageToConsume,
                                           Rect cropRect,
                                           SnapshotRequest req,
                                           long activeSeq,
                                           String paramsKey,
                                           String fullCacheKey,
                                           SlotRegistry.ErrorReporter errorReporter,
                                           FrameResponseWriter writer,
                                           boolean keepAlive) throws Exception {
        if (imageToConsume != null) {
            try {
                updatePaddedFrame(slot, imageToConsume);
            } catch (Throwable t) {
                errorReporter.report(t);
                return writer.sendJsonKeepAlive(200, Json.error("frame_copy_failed"), keepAlive);
            } finally {
                try {
                    imageToConsume.close();
                } catch (Throwable ignored) {
                    // 帧消费完毕关闭 Image 时忽略异常
                }
            }
        }

        if (slot.paddedFrame == null || slot.paddedFrame.isRecycled()) {
            return writer.sendJsonKeepAlive(200, Json.error("frame_copy_failed"), keepAlive);
        }

        int srcW = cropRect.width();
        int srcH = cropRect.height();
        int outWidth = srcW;
        int outHeight = srcH;
        if (req.max > 0 && Math.max(srcW, srcH) > req.max) {
            float scale = req.max / (float) Math.max(srcW, srcH);
            outWidth = Math.max(1, Math.round(srcW * scale));
            outHeight = Math.max(1, Math.round(srcH * scale));
        }

        if (slot.workBitmap == null
                || slot.workBitmap.isRecycled()
                || slot.workBitmap.getWidth() != outWidth
                || slot.workBitmap.getHeight() != outHeight) {
            if (slot.workBitmap != null && !slot.workBitmap.isRecycled()) {
                slot.workBitmap.recycle();
            }
            slot.workBitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888);
            slot.workCanvas = new Canvas(slot.workBitmap);
        }

        Paint drawPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        drawPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC));
        slot.workCanvas.drawBitmap(slot.paddedFrame, cropRect,
                new Rect(0, 0, outWidth, outHeight), drawPaint);

        Bitmap encodeSource = slot.workBitmap;
        if (req.grid) {
            try {
                Bitmap gridded = ScreenGrid.draw(slot.workBitmap);
                if (gridded != null) {
                    encodeSource = gridded;
                }
            } catch (Throwable t) {
                errorReporter.report(t);
                JSONObject err = Json.error("grid_failed");
                err.put("detail", t.getClass().getSimpleName() + ": " + t.getMessage());
                return writer.sendJsonKeepAlive(200, err, keepAlive);
            }
        }

        try {
            String dhash = computeDHash(slot, encodeSource);
            ByteArrayOutputStream buffer = new ByteArrayOutputStream(32 * 1024);
            boolean compressed = req.jpeg
                    ? encodeSource.compress(Bitmap.CompressFormat.JPEG, req.quality, buffer)
                    : encodeSource.compress(Bitmap.CompressFormat.PNG, 100, buffer);
            if (!compressed) {
                return writer.sendJsonKeepAlive(200, Json.error("encode_failed"), keepAlive);
            }
            byte[] bytes = buffer.toByteArray();
            String mime = req.jpeg ? "image/jpeg" : "image/png";
            String etag = "\"" + slot.displayId + "-" + activeSeq + "-"
                    + Integer.toHexString(paramsKey.hashCode()) + "\"";

            slot.encodedCacheKey = fullCacheKey;
            slot.encodedBytes = bytes;
            slot.encodedMime = mime;
            slot.encodedETag = etag;
            slot.encodedDHash = dhash;
            slot.encodedOutWidth = outWidth;
            slot.encodedOutHeight = outHeight;

            if (etagMatches(req.ifNoneMatch, etag)
                    || (req.sinceSeq > 0L && req.sinceSeq == activeSeq)) {
                Map<String, String> h304 = snapshotHeaders(
                        slot, outWidth, outHeight, activeSeq, etag, dhash);
                return writer.sendNotModified(h304, keepAlive);
            }
            return deliverEncoded(slot, writer, mime, bytes, outWidth, outHeight,
                    activeSeq, etag, dhash, req.b64, keepAlive);
        } finally {
            if (encodeSource != slot.workBitmap && !encodeSource.isRecycled()) {
                encodeSource.recycle();
            }
        }
    }

    private static boolean deliverEncoded(SlotRegistry.DisplaySlot slot,
                                          FrameResponseWriter writer,
                                          String mime, byte[] bytes,
                                          int outWidth, int outHeight,
                                          long activeSeq, String etag, String dhash,
                                          boolean b64, boolean keepAlive)
            throws IOException, JSONException {
        if (b64) {
            JSONObject result = Json.ok();
            result.put("mime", mime);
            result.put("width", outWidth);
            result.put("height", outHeight);
            result.put("screen_width", slot.slotWidth);
            result.put("screen_height", slot.slotHeight);
            result.put("display_id", slot.displayId);
            result.put("frame_seq", activeSeq);
            result.put("etag", stripTag(etag));
            result.put("dhash", dhash);
            result.put("bytes", bytes.length);
            result.put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP));
            return writer.sendJsonKeepAlive(200, result, keepAlive);
        }
        Map<String, String> h200 = snapshotHeaders(
                slot, outWidth, outHeight, activeSeq, etag, dhash);
        return writer.sendBytes(200, mime, bytes, h200, keepAlive);
    }

    static Map<String, String> snapshotHeaders(SlotRegistry.DisplaySlot slot, int outW, int outH,
                                               long seq, String etag, String dhash) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("X-DroidHand-Width", String.valueOf(outW));
        h.put("X-DroidHand-Height", String.valueOf(outH));
        h.put("X-DroidHand-Screen-Width", String.valueOf(slot.slotWidth));
        h.put("X-DroidHand-Screen-Height", String.valueOf(slot.slotHeight));
        h.put("X-Frame-Seq", String.valueOf(seq));
        if (dhash != null && !dhash.isEmpty()) {
            h.put("X-DroidHand-DHash", dhash);
        }
        if (etag != null && !etag.isEmpty()) {
            h.put("ETag", etag);
        }
        return h;
    }
}
