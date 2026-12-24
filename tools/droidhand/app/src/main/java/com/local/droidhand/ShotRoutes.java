package com.local.droidhand;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.util.Base64;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * 截图路由（R-133）：集中管理主屏与虚拟屏截图、长寿命并发锁、
 * SoM/裁剪/网格标注、ETag/304 协商以及 JSON 与零拷贝流式响应生命周期。
 */
final class ShotRoutes {

    private static final long SCREENSHOT_LOCK_TIMEOUT_MS = 3000L;
    private static final String[][] FORWARD_HEADERS = {
            {"x-droidhand-width", "X-DroidHand-Width"},
            {"x-droidhand-height", "X-DroidHand-Height"},
            {"x-droidhand-screen-width", "X-DroidHand-Screen-Width"},
            {"x-droidhand-screen-height", "X-DroidHand-Screen-Height"},
            {"x-droidhand-dhash", "X-DroidHand-DHash"},
            {"x-frame-seq", "X-Frame-Seq"},
            {"etag", "ETag"},
    };

    /** 副屏核心交互与屏幕校验抽象，便于在纯 JVM 中验证流式与失败生命周期。 */
    interface CoreGateway {
        default JSONObject checkDisplayMismatch(Context ctx, int display) throws JSONException {
            return ActionChecks.checkDisplayMismatch(ctx, display);
        }
        default int[] screenSize(Context ctx, int display) {
            return WindowCollector.screenSize(ctx, display);
        }
        default VscreenManager.CoreResponse request(
                Context ctx, int display, String method, String path, JSONObject body, int timeoutMs) {
            return VscreenManager.request(ctx, display, method, path, body, timeoutMs);
        }
        default VscreenManager.CoreResponse streamRequest(
                Context ctx, int display, String method, String path, Map<String, String> headers,
                VscreenManager.StreamConsumer consumer, int timeoutMs) throws IOException {
            return VscreenManager.streamRequest(
                    ctx, display, method, path, headers, consumer, timeoutMs);
        }
    }

    private static final CoreGateway DEFAULT_GATEWAY = new CoreGateway() { };

    /** 单次截图请求的归一化参数快照。 */
    static final class ShotParams {
        int display, max, quality;
        String format, cropParam, ifNoneMatch;
        boolean grid, som, b64, normCrop;
        long sinceSeq;

        static ShotParams parse(BridgeRoutes.Request req)
                throws BridgeParams.InvalidParameterException {
            BridgeParams.Query uri = req.query;
            JSONObject empty = new JSONObject();
            ShotParams p = new ShotParams();
            p.display = BridgeParams.intParam(empty, uri, "display", 0, 0, Integer.MAX_VALUE);
            p.max = BridgeParams.intParam(empty, uri, "max", 0, 0, Integer.MAX_VALUE);
            p.quality = Math.max(30, Math.min(
                    BridgeParams.intParam(empty, uri, "quality", 85, 1, 100), 100));
            p.format = BridgeParams.param(empty, uri, "format");
            p.grid = BridgeParams.boolParam(empty, uri, "grid", false);
            p.som = BridgeParams.boolParam(empty, uri, "som", false);
            p.b64 = BridgeParams.boolParam(empty, uri, "b64", false);
            p.cropParam = BridgeParams.param(empty, uri, "crop").trim();
            p.normCrop = BridgeParams.boolParam(empty, uri, "norm_crop", false);
            p.sinceSeq = BridgeParams.longParam(empty, uri, "since_seq", 0L);
            p.ifNoneMatch = req.headers == null ? "" : req.headers.get("if-none-match");
            return p;
        }
    }

    private final Context context;
    private final long lockTimeoutMs;
    private final CoreGateway gateway;
    final Semaphore mainScreenshotLock = new Semaphore(1);
    final Semaphore vscreenScreenshotLock = new Semaphore(1);

    ShotRoutes(Context context) {
        this(context, SCREENSHOT_LOCK_TIMEOUT_MS, DEFAULT_GATEWAY);
    }

    ShotRoutes(Context context, long lockTimeoutMs, CoreGateway gateway) {
        this.context = context;
        this.lockTimeoutMs = lockTimeoutMs > 0L ? lockTimeoutMs : SCREENSHOT_LOCK_TIMEOUT_MS;
        this.gateway = gateway != null ? gateway : DEFAULT_GATEWAY;
    }

    boolean screenShot(BridgeRoutes.Request req, BridgeRoutes.ResponseWriter res)
            throws Exception {
        JSONObject gate = SafetyPolicy.checkRequestGate(req.query, null, "screenshot", false);
        if (gate != null) return res.sendJson(BridgeRoutes.statusForResponse(gate), gate);
        ShotParams p = ShotParams.parse(req);
        return p.display > 0 ? screenShotVirtualLocked(res, p) : screenShotMain(res, p);
    }

    private boolean acquireLock(Semaphore lock) {
        try {
            return lock.tryAcquire(lockTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private boolean screenShotVirtualLocked(BridgeRoutes.ResponseWriter res, ShotParams p)
            throws Exception {
        JSONObject mismatch = gateway.checkDisplayMismatch(context, p.display);
        if (mismatch != null) {
            return res.sendJson(BridgeRoutes.statusForResponse(mismatch), mismatch);
        }
        if (!acquireLock(vscreenScreenshotLock)) {
            return res.sendJson(503, Json.error("screenshot_busy"));
        }
        try {
            DroidAccessibilityService service = DroidAccessibilityService.getInstance();
            if (service != null) {
                JSONObject safety = service.checkScreenshotSafety(p.display);
                if (safety != null) {
                    return res.sendJson(BridgeRoutes.statusForResponse(safety), safety);
                }
            }
            return screenShotVirtual(res, service, p);
        } finally {
            vscreenScreenshotLock.release();
        }
    }

    private boolean screenShotMain(BridgeRoutes.ResponseWriter res, ShotParams p)
            throws Exception {
        if (!acquireLock(mainScreenshotLock)) {
            return res.sendJson(503, Json.error("screenshot_busy"));
        }
        try {
            DroidAccessibilityService service = DroidAccessibilityService.getInstance();
            if (service == null) {
                return res.sendJson(503, ActionChecks.noService());
            }
            JSONObject safety = service.checkScreenshotSafety(0);
            if (safety != null) {
                return res.sendJson(BridgeRoutes.statusForResponse(safety), safety);
            }
            SnapshotCache.SnapshotResult somSnap = null;
            if (p.som) {
                DroidAccessibilityService.CompactSnapshotOutcome outcome =
                        service.collectCompactSnapshot(0, "", false, false);
                if (isProtectedBlock(outcome)) {
                    return res.sendJson(403, outcome.error);
                }
                somSnap = outcome.snapshot;
            }
            Bitmap bitmap = null;
            try {
                try {
                    bitmap = service.takeScreenshotBitmap();
                } catch (Throwable t) {
                    String msg = String.valueOf(t.getMessage());
                    if ("protected_package_blocked".equals(msg)) {
                        return res.sendJson(403, Json.error("protected_package_blocked"));
                    }
                    JSONObject error = Json.error("screenshot_failed");
                    error.put("detail", msg);
                    return res.sendJson(BridgeRoutes.statusForResponse(error), error);
                }
                int screenW = bitmap.getWidth();
                int screenH = bitmap.getHeight();
                Rect cropRect = null;
                if (!p.cropParam.isEmpty()) {
                    cropRect = parseCropRect(p.cropParam, p.normCrop, screenW, screenH);
                    Bitmap cropped = ScreenAnnotator.cropBitmap(bitmap, cropRect);
                    if (cropped == null) {
                        throw new BridgeParams.InvalidParameterException("crop");
                    }
                    bitmap = swapBitmap(bitmap, cropped);
                }
                bitmap = scaleBitmapIfNeeded(bitmap, p.max);
                int width = bitmap.getWidth();
                int height = bitmap.getHeight();
                bitmap = annotateBitmap(bitmap, p.som, p.grid, somSnap, cropRect,
                        screenW, screenH, width, height);
                return encodeAndDeliverShot(res, bitmap, 0, false, width, height,
                        screenW, screenH, null, p);
            } finally {
                if (bitmap != null && !bitmap.isRecycled()) {
                    bitmap.recycle();
                }
            }
        } finally {
            mainScreenshotLock.release();
        }
    }

    /** 副屏截图：非 SoM/b64 时直接零拷贝流式转发 VsCore 帧；SoM 时叠加 @eN 标号框后编码输出。 */
    boolean screenShotVirtual(BridgeRoutes.ResponseWriter res,
                              DroidAccessibilityService service, ShotParams p) throws Exception {
        final boolean keepAlive = res.isKeepAlive();
        final boolean[] responseStarted = res.committedFlag();
        int[] screenDims = gateway.screenSize(context, p.display);
        int screenW = screenDims[0];
        int screenH = screenDims[1];
        Rect cropRect = (p.cropParam != null && !p.cropParam.isEmpty())
                ? parseCropRect(p.cropParam, p.normCrop, screenW, screenH) : null;
        if (p.som) {
            return screenShotVirtualSom(res, service, p, cropRect, screenW, screenH);
        }
        String query = buildVirtualSnapshotQuery(
                p.format, p.quality, p.max, p.grid, p.b64, cropRect, p.sinceSeq);
        Map<String, String> forwardReqHeaders = null;
        if (p.ifNoneMatch != null && !p.ifNoneMatch.isEmpty()) {
            forwardReqHeaders = new LinkedHashMap<>();
            forwardReqHeaders.put("If-None-Match",
                    BridgeParams.sanitizeHeaderValue(p.ifNoneMatch, ""));
        }
        if (p.b64) {
            VscreenManager.CoreResponse response = gateway.request(
                    context, p.display, "GET", "/snapshot?" + query, null, 15000);
            return response == null ? res.sendJson(200, coreUnreachable(p.display))
                    : forwardCoreJsonResponse(res, p.display, response);
        }
        final boolean[] streamHandled = new boolean[]{false};
        final boolean[] streamKeepAlive = new boolean[]{false};
        VscreenManager.CoreResponse response;
        try {
            response = gateway.streamRequest(
                    context, p.display, "GET", "/snapshot?" + query, forwardReqHeaders,
                    (code, contentType, contentLength, respHeaders) -> {
                        Map<String, String> forwarded = extractForwardedShotHeaders(respHeaders);
                        if (code == 304) {
                            streamHandled[0] = true;
                            streamKeepAlive[0] = res.sendNotModified(forwarded);
                            return null;
                        }
                        String safeType = BridgeParams.sanitizeHeaderValue(contentType, "");
                        if (code == 200
                                && safeType.toLowerCase(Locale.ROOT).startsWith("image/")) {
                            boolean effectiveKeep = keepAlive && contentLength >= 0L;
                            OutputStream rawOut = res.beginRawStream(
                                    200, safeType, contentLength, forwarded, effectiveKeep);
                            if (rawOut == null) {
                                return null;
                            }
                            if (responseStarted != null) {
                                responseStarted[0] = true;
                            }
                            streamHandled[0] = true;
                            streamKeepAlive[0] = effectiveKeep;
                            return rawOut;
                        }
                        return null;
                    }, 15000);
        } catch (IOException ioe) {
            if (streamHandled[0] || (responseStarted != null && responseStarted[0])) {
                return false;
            }
            response = null;
        }
        if (streamHandled[0]) {
            return response != null && streamKeepAlive[0];
        }
        if (response == null) {
            return res.sendJson(200, coreUnreachable(p.display));
        }
        String sanitizedType = BridgeParams.sanitizeHeaderValue(response.contentType, "");
        if (response.code == 200
                && sanitizedType.toLowerCase(Locale.ROOT).startsWith("image/")) {
            return res.sendBytes(200, sanitizedType, response.body,
                    extractForwardedShotHeaders(response.headers));
        }
        return forwardCoreJsonResponse(res, p.display, response);
    }

    private boolean screenShotVirtualSom(BridgeRoutes.ResponseWriter res,
                                         DroidAccessibilityService service, ShotParams p,
                                         Rect cropRect, int screenW, int screenH)
            throws Exception {
        SnapshotCache.SnapshotResult somSnap = null;
        if (service != null) {
            DroidAccessibilityService.CompactSnapshotOutcome outcome =
                    service.collectCompactSnapshot(p.display, "", false, false);
            if (isProtectedBlock(outcome)) {
                return res.sendJson(403, outcome.error);
            }
            somSnap = outcome.snapshot;
        }
        StringBuilder snapPath = new StringBuilder("/snapshot?format=png");
        if (p.max > 0) {
            snapPath.append("&max=").append(p.max);
        }
        appendCropParam(snapPath, cropRect);
        VscreenManager.CoreResponse rawResp = gateway.request(
                context, p.display, "GET", snapPath.toString(), null, 15000);
        if (rawResp == null) {
            return res.sendJson(200, coreUnreachable(p.display));
        }
        String rawType = BridgeParams.sanitizeHeaderValue(rawResp.contentType, "");
        if (rawResp.code != 200 || !rawType.toLowerCase(Locale.ROOT).startsWith("image/")) {
            return forwardCoreJsonResponse(res, p.display, rawResp);
        }
        Bitmap bitmap = BitmapFactory.decodeByteArray(rawResp.body, 0, rawResp.body.length);
        if (bitmap == null) {
            return res.sendJson(500, Json.error("screenshot_decode_failed"));
        }
        try {
            int outW = bitmap.getWidth();
            int outH = bitmap.getHeight();
            int realScrW = BridgeParams.parsePositiveInt(
                    rawResp.header("x-droidhand-screen-width"), screenW);
            int realScrH = BridgeParams.parsePositiveInt(
                    rawResp.header("x-droidhand-screen-height"), screenH);
            bitmap = annotateBitmap(bitmap, true, p.grid, somSnap, cropRect,
                    realScrW, realScrH, outW, outH);
            return encodeAndDeliverShot(res, bitmap, p.display, true, outW, outH,
                    realScrW, realScrH, rawResp.header("x-frame-seq"), p);
        } finally {
            if (!bitmap.isRecycled()) {
                bitmap.recycle();
            }
        }
    }

    private static boolean isProtectedBlock(
            DroidAccessibilityService.CompactSnapshotOutcome outcome) {
        return outcome != null && !outcome.ok() && outcome.error != null
                && "protected_package_blocked".equals(outcome.error.optString("error"));
    }

    private static Bitmap swapBitmap(Bitmap current, Bitmap replacement) {
        if (replacement != null && replacement != current) {
            current.recycle();
            return replacement;
        }
        return current;
    }

    private static Bitmap scaleBitmapIfNeeded(Bitmap bitmap, int max) {
        int longest = Math.max(bitmap.getWidth(), bitmap.getHeight());
        if (max <= 0 || longest <= max) {
            return bitmap;
        }
        float scale = max / (float) longest;
        int w = Math.max(1, Math.round(bitmap.getWidth() * scale));
        int h = Math.max(1, Math.round(bitmap.getHeight() * scale));
        try {
            return swapBitmap(bitmap, Bitmap.createScaledBitmap(bitmap, w, h, true));
        } catch (Throwable ignored) {
            // 缩放失败时退回原尺寸位图
            return bitmap;
        }
    }

    private static Bitmap annotateBitmap(Bitmap bitmap, boolean som, boolean grid,
                                         SnapshotCache.SnapshotResult somSnap, Rect cropRect,
                                         int screenW, int screenH, int outW, int outH) {
        if (som) {
            List<ScreenAnnotator.SomBox> boxes =
                    buildSomBoxes(somSnap, cropRect, screenW, screenH, outW, outH);
            bitmap = swapBitmap(bitmap, ScreenAnnotator.drawSom(bitmap, boxes));
            if (grid && !boxes.isEmpty()) {
                bitmap = swapBitmap(bitmap, ScreenGrid.draw(bitmap));
            }
        } else if (grid) {
            bitmap = swapBitmap(bitmap, ScreenGrid.draw(bitmap));
        }
        return bitmap;
    }

    private static boolean encodeAndDeliverShot(BridgeRoutes.ResponseWriter res, Bitmap bitmap,
                                                int display, boolean somTag, int outW, int outH,
                                                int screenW, int screenH, String frameSeq,
                                                ShotParams p) throws IOException, JSONException {
        String dhash = ScreenAnnotator.computeDHash(bitmap);
        boolean jpeg = "jpg".equalsIgnoreCase(p.format) || "jpeg".equalsIgnoreCase(p.format);
        String mime = jpeg ? "image/jpeg" : "image/png";
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        boolean ok = jpeg ? bitmap.compress(Bitmap.CompressFormat.JPEG, p.quality, buffer)
                : bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer);
        if (!ok) {
            return res.sendJson(500, Json.error("screenshot_encode_failed"));
        }
        byte[] bytes = buffer.toByteArray();
        String dhashPart = dhash.isEmpty() ? "0" : dhash;
        String hashHex = Integer.toHexString(Arrays.hashCode(bytes));
        String etag = somTag
                ? "\"" + display + "-som-" + (frameSeq != null ? frameSeq : "0")
                        + "-" + dhashPart + "-" + hashHex + "\""
                : "\"0-" + outW + "x" + outH + "-" + dhashPart
                        + "-" + bytes.length + "-" + hashHex + "\"";
        return deliverEncodedShot(res, display, somTag, mime, bytes, outW, outH,
                screenW, screenH, dhash, frameSeq, etag, p.b64, p.ifNoneMatch);
    }

    static boolean deliverEncodedShot(BridgeRoutes.ResponseWriter res, int display, boolean somTag,
                                      String mime, byte[] bytes, int outW, int outH,
                                      int screenW, int screenH, String dhash, String frameSeq,
                                      String etag, boolean b64, String ifNoneMatch)
            throws IOException, JSONException {
        Map<String, String> extra = new LinkedHashMap<>();
        extra.put("X-DroidHand-Width", String.valueOf(outW));
        extra.put("X-DroidHand-Height", String.valueOf(outH));
        extra.put("X-DroidHand-Screen-Width", String.valueOf(screenW));
        extra.put("X-DroidHand-Screen-Height", String.valueOf(screenH));
        if (dhash != null && !dhash.isEmpty()) {
            extra.put("X-DroidHand-DHash", dhash);
        }
        if (somTag && frameSeq != null && !frameSeq.isEmpty()) {
            extra.put("X-Frame-Seq", frameSeq);
        }
        extra.put("ETag", etag);
        if (!b64 && BridgeParams.etagMatches(ifNoneMatch, etag)) {
            return res.sendNotModified(extra);
        }
        if (!b64) {
            return res.sendBytes(200, mime, bytes, extra);
        }
        JSONObject result = Json.ok();
        result.put("mime", mime);
        result.put("width", outW);
        result.put("height", outH);
        result.put("screen_width", screenW);
        result.put("screen_height", screenH);
        if (somTag) {
            result.put("display", display);
            result.put("som", true);
        }
        if (dhash != null && !dhash.isEmpty()) {
            result.put("dhash", dhash);
        }
        if (somTag && frameSeq != null && !frameSeq.isEmpty()) {
            result.put("frame_seq", Long.parseLong(frameSeq));
        }
        result.put("etag", BridgeParams.stripTag(etag));
        result.put("bytes", bytes.length);
        result.put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP));
        return res.sendJson(200, result);
    }

    static String buildVirtualSnapshotQuery(String format, int quality, int max, boolean grid,
                                            boolean b64, Rect cropRect, long sinceSeq) {
        String effective = (format == null || format.isEmpty()) ? "png" : format;
        StringBuilder sb = new StringBuilder("format=").append(BridgeParams.uriEncode(effective))
                .append("&quality=").append(quality);
        if (max > 0) sb.append("&max=").append(max);
        if (grid) sb.append("&grid=1");
        if (b64) sb.append("&b64=1");
        appendCropParam(sb, cropRect);
        if (sinceSeq > 0L) sb.append("&since_seq=").append(sinceSeq);
        return sb.toString();
    }

    private static void appendCropParam(StringBuilder sb, Rect cropRect) {
        if (cropRect != null) {
            sb.append("&crop=").append(cropRect.left).append(',').append(cropRect.top)
                    .append(',').append(cropRect.right).append(',').append(cropRect.bottom);
        }
    }

    private static JSONObject coreUnreachable(int display) throws JSONException {
        JSONObject error = Json.error("core_unreachable");
        error.put("display", display);
        error.put("hint", "虚拟屏核心不在线；先运行 ./droidhand.py vscreen create");
        return error;
    }

    static boolean forwardCoreJsonResponse(BridgeRoutes.ResponseWriter res, int display,
                                           VscreenManager.CoreResponse response)
            throws IOException, JSONException {
        try {
            JSONObject parsed = new JSONObject(new String(response.body, StandardCharsets.UTF_8));
            parsed.put("display", display);
            return res.sendJson(BridgeRoutes.statusForResponse(parsed), parsed);
        } catch (Throwable t) {
            JSONObject error = Json.error("vscreen_snapshot_failed");
            Json.put(error, "display", display);
            Json.put(error, "http", response.code);
            return res.sendJson(200, error);
        }
    }

    static Map<String, String> extractForwardedShotHeaders(Map<String, String> src) {
        Map<String, String> out = new LinkedHashMap<>();
        if (src == null) {
            return out;
        }
        for (String[] pair : FORWARD_HEADERS) {
            String val = src.get(pair[0]);
            if (val != null && !val.isEmpty()) {
                out.put(pair[1], BridgeParams.sanitizeHeaderValue(val, ""));
            }
        }
        return out;
    }

    static List<ScreenAnnotator.SomBox> buildSomBoxes(
            SnapshotCache.SnapshotResult snap, Rect cropRect,
            int screenW, int screenH, int outW, int outH) {
        List<ScreenAnnotator.SomBox> boxes = new ArrayList<>();
        if (snap == null || snap.nodes == null) {
            return boxes;
        }
        int baseW = cropRect != null ? Math.max(1, cropRect.width())
                : Math.max(1, snap.screenWidth > 0 ? snap.screenWidth : screenW);
        int baseH = cropRect != null ? Math.max(1, cropRect.height())
                : Math.max(1, snap.screenHeight > 0 ? snap.screenHeight : screenH);
        float sx = outW / (float) baseW;
        float sy = outH / (float) baseH;
        for (SnapshotCache.SnapshotEntry entry : snap.nodes) {
            if (entry == null || !entry.actionable
                    || entry.bounds.width() <= 0 || entry.bounds.height() <= 0) {
                continue;
            }
            Rect local = new Rect(entry.bounds);
            if (cropRect != null) {
                if (!local.intersect(cropRect)) {
                    continue;
                }
                local.offset(-cropRect.left, -cropRect.top);
            }
            Rect scaled = new Rect(Math.round(local.left * sx), Math.round(local.top * sy),
                    Math.round(local.right * sx), Math.round(local.bottom * sy));
            if (scaled.width() >= 2 && scaled.height() >= 2) {
                boxes.add(new ScreenAnnotator.SomBox(
                        entry.numId, scaled, entry.label, entry.role));
            }
        }
        return boxes;
    }

    static Rect parseCropRect(String cropParam, boolean normCrop, int screenW, int screenH)
            throws BridgeParams.InvalidParameterException {
        String[] parts = cropParam.split(",");
        if (parts.length != 4) {
            throw new BridgeParams.InvalidParameterException("crop");
        }
        int[] vals = new int[4];
        for (int i = 0; i < 4; i++) {
            try {
                vals[i] = Integer.parseInt(parts[i].trim());
            } catch (NumberFormatException e) {
                throw new BridgeParams.InvalidParameterException("crop");
            }
        }
        int x1, y1, x2, y2;
        if (normCrop) {
            for (int v : vals) {
                if (v < 0 || v > 1000) {
                    throw new BridgeParams.InvalidParameterException("crop");
                }
            }
            if (vals[0] >= vals[2] || vals[1] >= vals[3]) {
                throw new BridgeParams.InvalidParameterException("crop");
            }
            x1 = clamp(Math.round(vals[0] * screenW / 1000.0f), screenW);
            y1 = clamp(Math.round(vals[1] * screenH / 1000.0f), screenH);
            x2 = Math.max(x1 < screenW ? x1 + 1 : x1,
                    clamp(Math.round(vals[2] * screenW / 1000.0f), screenW));
            y2 = Math.max(y1 < screenH ? y1 + 1 : y1,
                    clamp(Math.round(vals[3] * screenH / 1000.0f), screenH));
        } else {
            x1 = clamp(vals[0], screenW);
            y1 = clamp(vals[1], screenH);
            x2 = clamp(vals[2], screenW);
            y2 = clamp(vals[3], screenH);
            if (vals[0] < 0 || vals[1] < 0) {
                throw new BridgeParams.InvalidParameterException("crop");
            }
        }
        if (x1 >= x2 || y1 >= y2) {
            throw new BridgeParams.InvalidParameterException("crop");
        }
        return new Rect(x1, y1, x2, y2);
    }

    private static int clamp(int value, int max) {
        return Math.max(0, Math.min(value, max));
    }
}
