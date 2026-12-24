package com.local.droidhand;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 动作后单轮闭环观察流程（R-139）：
 * - 统一动作后帧/事件等稳（尊重 {@code alreadySettled}，避免 IME/转场已等稳后二次等待）；
 * - 仅对 {@code no_active_window} 短暂竞态补采（最多 2 次），命中受保护包立即清缓存并返回 {@code blocked}；
 * - Chrome / WebView 网页点击或滑动后若首次树无变化，宽容补等 140ms 触发一次新的树采集；
 * - 按稀疏/无标签、失败恢复与疑似无效果自动升级至 Tier 1 SoM 视觉兜底，其余优先返回增量 Diff。
 *
 * <p>仅通过注入的 {@link Hooks} 与服务协作，不持有 {@link DroidAccessibilityService} 单例。
 */
final class ObserveFlow {

    interface Hooks {
        boolean waitForSettle(int display, long quietMs, long timeoutMs, long afterSeq);

        TreeCapture.CaptureResult collectCompact(int display);

        JSONArray screenSizeJson(int display);

        JSONObject captureSomImage(int display, SnapshotCache.SnapshotResult snap)
                throws JSONException;
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final Hooks hooks;
    private final Sleeper sleeper;

    ObserveFlow(Hooks hooks) {
        this(hooks, null);
    }

    ObserveFlow(Hooks hooks, Sleeper sleeper) {
        this.hooks = hooks;
        this.sleeper = sleeper;
    }

    static boolean isWebViewLikePackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return false;
        }
        String lower = pkg.trim().toLowerCase(Locale.ROOT);
        return lower.contains("chrome")
                || lower.contains("browser")
                || lower.contains("webview")
                || lower.contains("firefox")
                || lower.contains("fenix")
                || lower.contains("emmx")
                || lower.contains("edge")
                || lower.contains("opera")
                || lower.contains("brave")
                || lower.contains("quark")
                || lower.contains("ucmobile")
                || lower.contains("duckduckgo")
                || lower.contains("kiwibrowser")
                || lower.contains("vivaldi")
                || "mark.via".equals(lower)
                || lower.startsWith("mark.via.");
    }

    JSONObject buildObservePayload(int display, String observeMode, boolean norm,
                                   boolean actionOk, String actionError,
                                   boolean isTapOrSwipe, long preActionRev,
                                   String preActionPkg, boolean alreadySettled,
                                   long preFrameSeq) throws JSONException {
        String mode = observeMode == null ? "none" : observeMode.trim().toLowerCase(Locale.ROOT);
        if (mode.isEmpty() || "none".equals(mode)) {
            return null;
        }
        int targetDisplay = Math.max(0, display);
        if ("protected_package_blocked".equals(actionError)) {
            return buildBlockedObservation(targetDisplay);
        }

        boolean preWebLike = isWebViewLikePackage(preActionPkg);
        if (actionOk && !alreadySettled) {
            long quietMs = preWebLike ? 240L : 180L;
            long budgetMs = preWebLike ? 1100L : 800L;
            waitForSettle(targetDisplay, quietMs, budgetMs, preFrameSeq > 0L ? preFrameSeq : 0L);
        }
        WindowCollector.invalidateRequestScope();

        TreeCapture.CaptureResult outcome = hooks.collectCompact(targetDisplay);
        if (actionOk && !outcome.ok()) {
            String transientErr = outcome.error != null ? outcome.error.optString("error", "") : "";
            for (int retry = 0; retry < 2 && "no_active_window".equals(transientErr); retry++) {
                try {
                    if (sleeper != null) {
                        sleeper.sleep(150L);
                    } else {
                        Thread.sleep(150L);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                WindowCollector.invalidateRequestScope();
                outcome = hooks.collectCompact(targetDisplay);
                if (outcome.ok()) {
                    break;
                }
                transientErr = outcome.error != null ? outcome.error.optString("error", "") : "";
            }
        }
        // Chrome / WebView 的无障碍树同步常略晚于首帧绘制；若点击/滑动后树仍无变化，宽容补等 140ms 重采一次。
        if (actionOk && !alreadySettled && isTapOrSwipe && outcome.ok() && outcome.snapshot != null
                && outcome.snapshot.diff.isEmpty()
                && (preWebLike || isWebViewLikePackage(outcome.snapshot.packageName))) {
            try {
                if (sleeper != null) {
                    sleeper.sleep(140L);
                } else {
                    Thread.sleep(140L);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            WindowCollector.invalidateRequestScope();
            outcome = hooks.collectCompact(targetDisplay);
        }
        if (!outcome.ok()) {
            String errCode = outcome.error != null ? outcome.error.optString("error", "") : "";
            if ("protected_package_blocked".equals(errCode)) {
                return buildBlockedObservation(targetDisplay);
            }
            // 无障碍窗口为空且非受保护应用时，在 visual / auto 模式下尝试视觉兜底。
            if (!"visual".equals(mode) && !"auto".equals(mode)) {
                return outcome.error != null ? outcome.error : Json.error("no_active_window");
            }
        }

        SnapshotCache.SnapshotResult snap = outcome.snapshot;
        boolean sparseOrUnlabelled = snap == null
                || snap.actionableCount < 3
                || (snap.actionableCount > 0
                        && snap.unlabelledActionableCount * 2 > snap.actionableCount);
        boolean suspectedNoOp = snap != null
                && isTapOrSwipe
                && actionOk
                && snap.diff.isEmpty()
                && preActionPkg != null
                && !preActionPkg.isEmpty()
                && preActionPkg.equals(snap.packageName);
        boolean failureRecovery = !actionOk && !"kill_switch_active".equals(actionError);
        boolean escalateVisual = "visual".equals(mode)
                || ("auto".equals(mode)
                        && (sparseOrUnlabelled || failureRecovery || suspectedNoOp));

        return formatObservationResponse(targetDisplay, mode, norm, preActionRev, snap, escalateVisual);
    }

    private JSONObject formatObservationResponse(int targetDisplay, String mode, boolean norm,
                                                 long preActionRev,
                                                 SnapshotCache.SnapshotResult snap,
                                                 boolean escalateVisual) throws JSONException {
        JSONObject obs = new JSONObject();
        if (snap != null) {
            obs.put("rev", snap.rev);
            obs.put("package", snap.packageName);
            obs.put("activity", snap.activity);
            obs.put("screen", new JSONArray().put(snap.screenWidth).put(snap.screenHeight));
            obs.put("actionable_count", snap.actionableCount);
        } else {
            obs.put("rev", SnapshotCache.currentRev(targetDisplay));
            obs.put("package", "");
            obs.put("activity", "");
            obs.put("screen", hooks.screenSizeJson(targetDisplay));
            obs.put("actionable_count", 0);
        }

        if (escalateVisual) {
            obs.put("mode", "visual");
            obs.put("tier", 1);
            obs.put("visual_recommended", true);
            if (snap != null) {
                obs.put("compact_text", snap.formatCompactText(norm));
                if (!snap.packageChanged && preActionRev > 0L && !snap.diff.isEmpty()) {
                    obs.put("diff", snap.diffJson(norm));
                }
            } else {
                obs.put("compact_text", "");
            }
            JSONObject imageObj = hooks.captureSomImage(targetDisplay, snap);
            if (imageObj != null && "protected_package_blocked".equals(imageObj.optString("error"))) {
                return buildBlockedObservation(targetDisplay);
            }
            if (imageObj != null && !imageObj.has("error")) {
                obs.put("image", imageObj);
            }
            return obs;
        }

        obs.put("tier", 0);
        obs.put("visual_recommended", false);
        boolean canDiff = ("diff".equals(mode) || "auto".equals(mode))
                && snap != null
                && !snap.packageChanged
                && (preActionRev > 0L || snap.prevRev > 0L);
        if (canDiff) {
            obs.put("mode", "diff");
            obs.put("diff", snap.diffJson(norm));
            obs.put("compact_text", snap.formatDiffText(norm));
        } else {
            obs.put("mode", "full");
            obs.put("compact_text", snap != null ? snap.formatCompactText(norm) : "");
        }
        return obs;
    }

    private boolean waitForSettle(int display, long quietMs, long budgetMs, long afterSeq) {
        return hooks.waitForSettle(display, quietMs, budgetMs, afterSeq);
    }

    private static JSONObject buildBlockedObservation(int display) throws JSONException {
        SnapshotCache.clear(display);
        JSONObject blocked = Json.error("protected_package_blocked");
        blocked.put("mode", "blocked");
        return blocked;
    }

    /** 将原始位图缩放、叠加与 @eN 对齐的 SoM 标框并编码为 JPEG/Base64；负责回收中间位图。 */
    static JSONObject renderSomImage(Bitmap raw, SnapshotCache.SnapshotResult snap)
            throws JSONException {
        if (raw == null) {
            return null;
        }
        Bitmap scaled = null;
        Bitmap annotated = null;
        try {
            int srcW = raw.getWidth();
            int srcH = raw.getHeight();
            int maxDim = 768;
            int outW = srcW;
            int outH = srcH;
            if (Math.max(srcW, srcH) > maxDim) {
                float ratio = maxDim / (float) Math.max(srcW, srcH);
                outW = Math.max(1, Math.round(srcW * ratio));
                outH = Math.max(1, Math.round(srcH * ratio));
                scaled = Bitmap.createScaledBitmap(raw, outW, outH, true);
            } else {
                scaled = raw;
            }

            List<ScreenAnnotator.SomBox> boxes = new ArrayList<>();
            if (snap != null && snap.screenWidth > 0 && snap.screenHeight > 0) {
                float sx = outW / (float) snap.screenWidth;
                float sy = outH / (float) snap.screenHeight;
                for (SnapshotCache.SnapshotEntry entry : snap.nodes) {
                    if (entry != null && entry.actionable && entry.bounds.width() > 0
                            && entry.bounds.height() > 0) {
                        Rect scaledRect = new Rect(
                                Math.round(entry.bounds.left * sx),
                                Math.round(entry.bounds.top * sy),
                                Math.round(entry.bounds.right * sx),
                                Math.round(entry.bounds.bottom * sy));
                        boxes.add(new ScreenAnnotator.SomBox(
                                entry.numId, scaledRect, entry.label, entry.role));
                    }
                }
            }
            annotated = ScreenAnnotator.drawSom(scaled, boxes);
            if (annotated == null) {
                annotated = scaled;
            }
            String dhash = ScreenAnnotator.computeDHash(annotated);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            if (!annotated.compress(Bitmap.CompressFormat.JPEG, 65, baos)) {
                return null;
            }
            byte[] bytes = baos.toByteArray();
            JSONObject img = new JSONObject();
            img.put("mime", "image/jpeg");
            img.put("width", annotated.getWidth());
            img.put("height", annotated.getHeight());
            img.put("som", true);
            if (!dhash.isEmpty()) {
                img.put("dhash", dhash);
            }
            img.put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP));
            return img;
        } finally {
            if (annotated != null && annotated != scaled && annotated != raw
                    && !annotated.isRecycled()) {
                annotated.recycle();
            }
            if (scaled != null && scaled != raw && !scaled.isRecycled()) {
                scaled.recycle();
            }
            if (!raw.isRecycled()) {
                raw.recycle();
            }
        }
    }
}
