package com.local.droidhand;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * 运行期安全策略（M1B）：
 * - 通知栏「急停 AI」Kill Switch（熔断所有写操作）
 * - L2 高危动作关键字识别（支付/转账/删除/卸载/确认购买/密码/安全/发送/发布/授权）
 * - --policy safe / --dry-run 红框预览图 + 30s 单次有效确认令牌（绑定 display/action/targetDigest）
 */
final class SafetyPolicy {

    static final long CONFIRM_TOKEN_TTL_MS = 30_000L;
    static final int MAX_TOKEN_CACHE_SIZE = 32;
    static final int MAX_ACTIVE_HANDSHAKES = 32;
    static final int MAX_SEEN_REQUEST_IDS = 1024;
    private static final int PREVIEW_MAX_DIM = 768;
    private static final int PREVIEW_JPEG_QUALITY = 65;

    private static final AtomicBoolean KILL_SWITCH = new AtomicBoolean(false);
    private static volatile Runnable killSwitchListener;
    private static final AtomicLong REVOCATION_EPOCH = new AtomicLong(1L);
    private static volatile String lastRevokeReason = "";

    private static final class ConnSession {
        final long epoch;
        final Map<String, Boolean> features;
        ConnSession(long epoch, Map<String, Boolean> features) {
            this.epoch = epoch;
            this.features = Collections.unmodifiableMap(features);
        }
    }

    static final Set<String> OWNED_FEATURES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "screen_read", "screenshot", "screen_tap", "screen_swipe",
                    "screen_input", "clipboard", "joint_action", "vscreen",
                    "ime", "notifications", "intent_open", "intent_share"
            )));
    private static final Set<String> LEGACY_PROVEN_FEATURES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "screen_read", "screenshot", "screen_tap", "screen_swipe",
                    "screen_input", "clipboard", "intent_open", "intent_share"
            )));

    private static final Object TOKEN_LOCK = new Object();
    private static final LinkedHashMap<String, ConfirmEntry> TOKEN_CACHE =
            new LinkedHashMap<>(MAX_TOKEN_CACHE_SIZE, 0.75f, false);
    private static final LinkedHashMap<String, ConnSession> ACTIVE_HANDSHAKES =
            new LinkedHashMap<>(MAX_ACTIVE_HANDSHAKES, 0.75f, false);
    private static final LinkedHashSet<String> SEEN_REQUEST_IDS =
            new LinkedHashSet<>(MAX_SEEN_REQUEST_IDS);
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final String[] ZH_L2_KEYWORDS = new String[]{
            "支付", "付款", "转账", "汇款", "充值", "提现",
            "购买", "下单", "提交订单", "确认订单", "确认支付", "确认付款",
            "确认购买", "确认转账", "立即购买", "去支付", "发红包", "结算",
            "删除", "确认删除", "清空", "卸载", "注销", "解绑",
            "授权", "同意并授权", "发送", "确认发送", "发布", "确认发布",
            "拨打", "密码", "安全", "交易"
    };

    private static final Pattern EN_L2_PATTERN = Pattern.compile(
            "\\b(?:pay|payment|pay\\s+now|purchase|confirm\\s+purchase|buy|buy\\s+now|"
                    + "checkout|place\\s+order|submit\\s+order|transfer|remit|withdraw|"
                    + "deposit|delete|erase|uninstall|remove\\s+account|deactivate|"
                    + "password|passcode|pin\\s+code|security|send|publish|authorize|"
                    + "grant\\s+permission|dial)\\b",
            Pattern.CASE_INSENSITIVE);

    private static final class ConfirmEntry {
        final int display;
        final String action;
        final String targetDigest;
        final long expiresAtMs;
        final long epoch;

        ConfirmEntry(int display, String action, String targetDigest, long expiresAtMs, long epoch) {
            this.display = display;
            this.action = action;
            this.targetDigest = targetDigest;
            this.expiresAtMs = expiresAtMs;
            this.epoch = epoch;
        }
    }

    private SafetyPolicy() {
    }

    static boolean isKillSwitchActive() {
        return KILL_SWITCH.get();
    }

    static void setKillSwitchActive(boolean active) {
        KILL_SWITCH.set(active);
        if (active) revokeAllConfirmTokens("kill_switch");
        notifyKillSwitchListener();
    }

    static boolean toggleKillSwitch() {
        boolean next;
        while (true) {
            boolean current = KILL_SWITCH.get();
            next = !current;
            if (KILL_SWITCH.compareAndSet(current, next)) break;
        }
        if (next) revokeAllConfirmTokens("kill_switch");
        notifyKillSwitchListener();
        return next;
    }

    /** 立即撤销全部待确认令牌与活跃会话租约并推进撤销代次；重连或解除急停绝不恢复旧许可。 */
    static void revokeAllConfirmTokens(String reason) {
        long nextEpoch = REVOCATION_EPOCH.incrementAndGet();
        lastRevokeReason = reason == null ? "" : reason.trim();
        synchronized (TOKEN_LOCK) { TOKEN_CACHE.clear(); ACTIVE_HANDSHAKES.clear(); }
        if (nextEpoch <= 0L) REVOCATION_EPOCH.set(1L);
    }

    static int activeHandshakeCount() { synchronized (TOKEN_LOCK) { return ACTIVE_HANDSHAKES.size(); } }
    static long getRevocationEpoch() { return REVOCATION_EPOCH.get(); }
    static String getLastRevokeReason() { return lastRevokeReason; }
    static int pendingConfirmTokenCount() { synchronized (TOKEN_LOCK) { return TOKEN_CACHE.size(); } }

    private static JSONObject failGate(String error, String status) {
        JSONObject err = Json.error(error);
        Json.put(err, "status", status);
        Json.put(err, "executed", false);
        return err;
    }

    static JSONObject handshake(JSONObject body, Map<String, Boolean> serverFeatures) {
        if (body != null && "revoke".equalsIgnoreCase(body.optString("action", ""))) {
            revokeAllConfirmTokens(body.optString("reason", "handshake_revoke"));
            JSONObject rev = Json.ok();
            Json.put(rev, "revoked", true); Json.put(rev, "status", "cancelled");
            Json.put(rev, "executed", false); Json.put(rev, "revocation_epoch", REVOCATION_EPOCH.get());
            return rev;
        }
        int ver = body == null ? 0 : body.optInt("protocolVersion", 0);
        String buildId = body == null ? "" : body.optString("buildId", "").trim();
        if (ver == 3 && body != null && body.has("protocolVersion") && buildId.isEmpty()) {
            return failGate("missing_build_id", "unsupported");
        }
        if (body != null && body.has("features") && !body.isNull("features") && body.optJSONObject("features") == null) {
            return failGate("invalid_features", "unsupported");
        }
        Set<String> cliFeats = null;
        JSONObject rawFeats = body == null ? null : body.optJSONObject("features");
        if (rawFeats != null) {
            cliFeats = new HashSet<>();
            JSONArray keys = rawFeats.names();
            if (keys != null) {
                for (int i = 0; i < keys.length(); i++) {
                    String k = keys.optString(i, "");
                    if (!k.isEmpty() && rawFeats.optBoolean(k, false)) cliFeats.add(k);
                }
            }
        }
        JSONObject res = negotiateHandshake(ver, cliFeats, serverFeatures);
        if (!res.optBoolean("ok", false)) return res;
        Map<String, Boolean> negMap = new HashMap<>();
        JSONObject negObj = res.optJSONObject("features");
        for (String feat : OWNED_FEATURES) negMap.put(feat, negObj != null && negObj.optBoolean(feat, false));
        String connId = body == null ? "" : body.optString("connection_id", "").trim();
        if (connId.isEmpty()) {
            byte[] raw = new byte[8];
            RANDOM.nextBytes(raw);
            connId = "dh-" + toHex(raw);
        }
        long epoch = REVOCATION_EPOCH.get();
        synchronized (TOKEN_LOCK) {
            while (ACTIVE_HANDSHAKES.size() >= MAX_ACTIVE_HANDSHAKES) {
                Iterator<String> it = ACTIVE_HANDSHAKES.keySet().iterator();
                if (!it.hasNext()) break;
                it.next(); it.remove();
            }
            ACTIVE_HANDSHAKES.put(connId, new ConnSession(epoch, negMap));
        }
        Json.put(res, "status", "succeeded");
        Json.put(res, "connection_id", connId);
        Json.put(res, "revocation_epoch", epoch);
        return res;
    }

    static JSONObject checkRequestGate(BridgeParams.Query uri, JSONObject body,
                                       String capability, boolean requireWritable) {
        if (requireWritable && isKillSwitchActive()) return failGate("kill_switch_active", "cancelled");
        String connId = BridgeParams.param(body, uri, "connection_id").trim();
        String reqId = BridgeParams.param(body, uri, "request_id").trim();
        long reqEpoch = 0L;
        try { reqEpoch = BridgeParams.longParam(body, uri, "revocation_epoch", 0L); }
        catch (BridgeParams.InvalidParameterException e) { return failGate("invalid_parameter", "cancelled"); }
        long curEpoch = REVOCATION_EPOCH.get();
        if (!connId.isEmpty()) {
            ConnSession sess;
            synchronized (TOKEN_LOCK) { sess = ACTIVE_HANDSHAKES.get(connId); }
            if (sess == null || sess.epoch != curEpoch || (reqEpoch > 0L && reqEpoch != curEpoch)) {
                return failGate("session_revoked", "cancelled");
            }
            if (capability != null && !capability.isEmpty()) {
                if (!OWNED_FEATURES.contains(capability)) return failGate("unsupported_scope", "unsupported");
                if (!Boolean.TRUE.equals(sess.features.get(capability))) return failGate("capability_disabled", "unsupported");
            }
        } else if (reqEpoch > 0L && reqEpoch != curEpoch) {
            return failGate("revoked_or_mismatched_epoch", "cancelled");
        }
        if (!reqId.isEmpty()) {
            synchronized (TOKEN_LOCK) {
                if (SEEN_REQUEST_IDS.contains(reqId)) return failGate("duplicate_request_id", "cancelled");
                while (SEEN_REQUEST_IDS.size() >= MAX_SEEN_REQUEST_IDS) {
                    Iterator<String> it = SEEN_REQUEST_IDS.iterator();
                    if (!it.hasNext()) break;
                    it.next(); it.remove();
                }
                SEEN_REQUEST_IDS.add(reqId);
            }
        }
        return null;
    }

    static JSONObject tagExecuted(JSONObject result) {
        if (result == null) return null;
        if (result.optBoolean("ok", false)) {
            if (!result.has("status")) Json.put(result, "status", "succeeded");
            if (!result.has("executed")) Json.put(result, "executed", true);
        } else if (!result.has("executed")) {
            Json.put(result, "executed", false);
        }
        return result;
    }

    /** 协议 v3 握手能力协商：未知/无归属能力默认关闭；旧客户端仅开启双方已证明能力子集。 */
    static JSONObject negotiateHandshake(int clientProtocolVersion, Set<String> clientFeatures,
                                         Map<String, Boolean> serverFeatures) {
        if (clientProtocolVersion <= 0 || clientProtocolVersion > 3) {
            JSONObject err = Json.error("unsupported_protocol");
            Json.put(err, "status", "unsupported"); Json.put(err, "executed", false);
            return err;
        }
        boolean legacyClient = clientProtocolVersion < 3 || clientFeatures == null;
        JSONObject negotiated = new JSONObject();
        for (String feat : OWNED_FEATURES) {
            boolean srv = serverFeatures != null && Boolean.TRUE.equals(serverFeatures.get(feat));
            boolean cli = legacyClient ? LEGACY_PROVEN_FEATURES.contains(feat) : clientFeatures.contains(feat);
            Json.put(negotiated, feat, srv && cli);
        }
        JSONObject res = Json.ok();
        Json.put(res, "protocolVersion", Math.min(3, clientProtocolVersion));
        Json.put(res, "buildId", HttpServer.BUILD_ID);
        Json.put(res, "legacyClient", legacyClient);
        Json.put(res, "features", negotiated);
        return res;
    }

    static void setKillSwitchListener(Runnable listener) { killSwitchListener = listener; }
    private static void notifyKillSwitchListener() {
        Runnable listener = killSwitchListener;
        if (listener != null) { try { listener.run(); } catch (Throwable ignored) {} }
    }

    static boolean isL2HighRiskText(String text) {
        if (text == null) return false;
        String trimmed = text.trim();
        if (trimmed.isEmpty()) return false;
        for (String kw : ZH_L2_KEYWORDS) if (trimmed.contains(kw)) return true;
        return EN_L2_PATTERN.matcher(trimmed).find();
    }

    /**
     * 检查是否允许立即执行：
     * - 返回 null 表示允许放行；
     * - 返回非 null JSONObject 表示拦截（dry_run_preview 或 confirmation_required）。
     */
    static JSONObject checkOrCreateConfirmation(Bitmap previewSource, Rect targetBounds,
                                              int display, String action, String targetDesc,
                                              String policy, boolean dryRun,
                                              String confirmToken) {
        return checkOrCreateConfirmation(
                previewSource, targetBounds, 0, 0, display, action, targetDesc,
                policy, dryRun, confirmToken);
    }

    /**
     * 检查是否允许立即执行，支持显式传入屏幕原始分辨率（screenW, screenH），
     * 确保 previewSource 已被预缩放（如 max=768）时仍按 screen -> preview 比例准确绘制红框。
     */
    static JSONObject checkOrCreateConfirmation(Bitmap previewSource, Rect targetBounds,
                                              int screenW, int screenH,
                                              int display, String action, String targetDesc,
                                              String policy, boolean dryRun,
                                              String confirmToken) {
        String normalizedPolicy = policy == null
                ? "normal" : policy.trim().toLowerCase(Locale.ROOT);
        String normalizedAction = action == null
                ? "" : action.trim().toLowerCase(Locale.ROOT);
        String desc = targetDesc == null ? "" : targetDesc.trim();
        boolean highRisk = isL2HighRiskText(desc) || isL2HighRiskText(normalizedAction);

        if (dryRun) {
            JSONObject res = Json.error("dry_run_preview");
            Json.put(res, "dry_run", true);
            Json.put(res, "status", "waiting_user");
            Json.put(res, "executed", false);
            Json.put(res, "policy", normalizedPolicy);
            Json.put(res, "display", display);
            Json.put(res, "action", normalizedAction);
            Json.put(res, "target", desc);
            Json.put(res, "high_risk", highRisk);
            if (targetBounds != null) {
                Json.put(res, "bounds", boundsArray(targetBounds));
            }
            String preview = previewWithRedBoxBase64(previewSource, targetBounds, screenW, screenH);
            if (preview != null && !preview.isEmpty()) {
                Json.put(res, "preview_base64", preview);
                Json.put(res, "preview_mime", "image/jpeg");
            }
            Json.put(res, "hint", "dry-run 预览模式：未执行任何真实操作");
            return res;
        }

        if (!"safe".equals(normalizedPolicy) || !highRisk) {
            return null;
        }

        String targetDigest = computeTargetDigest(desc, targetBounds);
        long now = SystemClock.elapsedRealtime();

        if (confirmToken != null && !confirmToken.trim().isEmpty()) {
            if (consumeMatchingToken(confirmToken.trim(), display, normalizedAction,
                    targetDigest, now)) {
                return null;
            }
        }

        String issuedToken = issueToken(display, normalizedAction, targetDigest, now);
        JSONObject res = Json.error("confirmation_required");
        Json.put(res, "status", "waiting_user");
        Json.put(res, "executed", false);
        Json.put(res, "policy", normalizedPolicy);
        Json.put(res, "display", display);
        Json.put(res, "action", normalizedAction);
        Json.put(res, "target", desc);
        Json.put(res, "target_digest", targetDigest);
        Json.put(res, "confirm_token", issuedToken);
        Json.put(res, "expires_in_ms", CONFIRM_TOKEN_TTL_MS);
        if (targetBounds != null) {
            Json.put(res, "bounds", boundsArray(targetBounds));
        }
        String preview = previewWithRedBoxBase64(previewSource, targetBounds, screenW, screenH);
        if (preview != null && !preview.isEmpty()) {
            Json.put(res, "preview_base64", preview);
            Json.put(res, "preview_mime", "image/jpeg");
        }
        Json.put(res, "hint", "命中高危操作策略，请在 30s 内携带 confirm_token 重新提交确认");
        return res;
    }

    /**
     * 在截图副本上绘制红框与准星并返回 JPEG Base64。
     * source == null 或无效时安全返回 null，不抛 NPE。
     */
    static String previewWithRedBoxBase64(Bitmap source, Rect targetBounds) {
        return previewWithRedBoxBase64(source, targetBounds, 0, 0);
    }

    /**
     * 在截图副本上按屏幕坐标（screenW x screenH）到预览图（outW x outH）的准确缩放比例绘制红框与准星。
     * 当 screenW/screenH <= 0 时回退使用 source 自身宽高。
     */
    static String previewWithRedBoxBase64(Bitmap source, Rect targetBounds,
                                          int screenW, int screenH) {
        if (source == null || source.isRecycled()) {
            return null;
        }
        int srcW = source.getWidth();
        int srcH = source.getHeight();
        if (srcW <= 0 || srcH <= 0) {
            return null;
        }

        float scale = 1.0f;
        int outW = srcW;
        int outH = srcH;
        int maxDim = Math.max(srcW, srcH);
        if (maxDim > PREVIEW_MAX_DIM) {
            scale = PREVIEW_MAX_DIM / (float) maxDim;
            outW = Math.max(1, Math.round(srcW * scale));
            outH = Math.max(1, Math.round(srcH * scale));
        }

        int baseW = screenW > 0 ? screenW : srcW;
        int baseH = screenH > 0 ? screenH : srcH;
        float scaleX = outW / (float) Math.max(1, baseW);
        float scaleY = outH / (float) Math.max(1, baseH);

        Bitmap work = null;
        boolean shouldRecycle = false;
        try {
            if (scale < 1.0f) {
                Bitmap scaled = Bitmap.createScaledBitmap(source, outW, outH, true);
                if (scaled != null) {
                    if (scaled.isMutable() && scaled.getConfig() == Bitmap.Config.ARGB_8888) {
                        work = scaled;
                        shouldRecycle = (scaled != source);
                    } else {
                        work = scaled.copy(Bitmap.Config.ARGB_8888, true);
                        shouldRecycle = (work != null && work != source);
                        if (scaled != source && scaled != work && !scaled.isRecycled()) {
                            scaled.recycle();
                        }
                    }
                }
            } else {
                work = source.copy(Bitmap.Config.ARGB_8888, true);
                shouldRecycle = (work != null && work != source);
            }
            if (work == null) {
                return null;
            }

            if (targetBounds != null) {
                Canvas canvas = new Canvas(work);
                float left = Math.max(0f, Math.min(targetBounds.left * scaleX, outW - 1f));
                float top = Math.max(0f, Math.min(targetBounds.top * scaleY, outH - 1f));
                float right = Math.max(left + 1f, Math.min(targetBounds.right * scaleX, outW));
                float bottom = Math.max(top + 1f, Math.min(targetBounds.bottom * scaleY, outH));

                Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(0x28FF1744);
                canvas.drawRect(left, top, right, bottom, fill);

                float strokeW = Math.max(3f, outW / 180f);
                Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
                halo.setStyle(Paint.Style.STROKE);
                halo.setColor(0xAA000000);
                halo.setStrokeWidth(strokeW + 2f);
                canvas.drawRect(left, top, right, bottom, halo);

                Paint red = new Paint(Paint.ANTI_ALIAS_FLAG);
                red.setStyle(Paint.Style.STROKE);
                red.setColor(0xFFFF1744);
                red.setStrokeWidth(strokeW);
                canvas.drawRect(left, top, right, bottom, red);

                float cx = (left + right) * 0.5f;
                float cy = (top + bottom) * 0.5f;
                float arm = Math.max(8f, Math.min(20f, Math.min(right - left, bottom - top) * 0.35f));
                canvas.drawLine(cx - arm, cy, cx + arm, cy, red);
                canvas.drawLine(cx, cy - arm, cx, cy + arm, red);
            }

            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            if (!work.compress(Bitmap.CompressFormat.JPEG, PREVIEW_JPEG_QUALITY, buffer)) {
                return null;
            }
            return Base64.encodeToString(buffer.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (shouldRecycle && work != null && !work.isRecycled()) {
                work.recycle();
            }
        }
    }

    private static boolean consumeMatchingToken(String token, int display, String action,
                                                String targetDigest, long now) {
        long currentEpoch = REVOCATION_EPOCH.get();
        synchronized (TOKEN_LOCK) {
            purgeExpiredLocked(now);
            ConfirmEntry entry = TOKEN_CACHE.get(token);
            if (entry == null) return false;
            if (entry.epoch != currentEpoch) { TOKEN_CACHE.remove(token); return false; }
            if (entry.display == display && entry.action.equals(action) && entry.targetDigest.equals(targetDigest)) {
                TOKEN_CACHE.remove(token);
                return true;
            }
            return false;
        }
    }

    private static String issueToken(int display, String action, String targetDigest, long now) {
        byte[] raw = new byte[16];
        RANDOM.nextBytes(raw);
        String token = toHex(raw);
        ConfirmEntry entry = new ConfirmEntry(display, action, targetDigest, now + CONFIRM_TOKEN_TTL_MS, REVOCATION_EPOCH.get());
        synchronized (TOKEN_LOCK) {
            purgeExpiredLocked(now);
            while (TOKEN_CACHE.size() >= MAX_TOKEN_CACHE_SIZE) {
                Iterator<String> it = TOKEN_CACHE.keySet().iterator();
                if (!it.hasNext()) break;
                it.next(); it.remove();
            }
            TOKEN_CACHE.put(token, entry);
        }
        return token;
    }

    private static void purgeExpiredLocked(long now) {
        Iterator<Map.Entry<String, ConfirmEntry>> it = TOKEN_CACHE.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, ConfirmEntry> entry = it.next();
            if (entry.getValue() == null || now > entry.getValue().expiresAtMs) it.remove();
        }
    }

    private static String computeTargetDigest(String desc, Rect bounds) {
        String rectStr = bounds == null ? "none" : bounds.left + "," + bounds.top + "," + bounds.right + "," + bounds.bottom;
        String payload = desc + "|" + rectStr;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8));
            byte[] prefix = new byte[8];
            System.arraycopy(digest, 0, prefix, 0, 8);
            return toHex(prefix);
        } catch (Throwable t) { return Integer.toHexString(payload.hashCode()); }
    }

    private static JSONArray boundsArray(Rect bounds) {
        return new JSONArray().put(bounds.left).put(bounds.top).put(bounds.right).put(bounds.bottom);
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        return sb.toString();
    }
}
