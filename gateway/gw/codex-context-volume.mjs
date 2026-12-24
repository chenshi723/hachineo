// ─────────────────────────────────────────────────────────────────────
//  codex-context-volume.mjs —— Codex 会话请求体积观测与双重自动压缩判定（L1）
//
//  区分 Token 用量、估算请求体积、实测代理请求体积与图片字节数，
//  仅基于当轮输入增量与代理观测记录估算，不重扫整份 JSONL，不误伤纯文本长会话。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import { DEFAULT_MAX_BODY_BYTES } from "./codex-proxy-budget.mjs";

const SESSION_VOLUME = new Map(); // sessionId -> volume state
const MAX_TRACKED_SESSIONS = 500;
const BASE64_OVERHEAD = 4 / 3;

function evictOverflow() {
  while (SESSION_VOLUME.size > MAX_TRACKED_SESSIONS) {
    SESSION_VOLUME.delete(SESSION_VOLUME.keys().next().value);
  }
}

function getOrCreateState(sessionId) {
  const sid = String(sessionId || "").trim();
  if (!sid) return null;
  let st = SESSION_VOLUME.get(sid);
  if (st) {
    SESSION_VOLUME.delete(sid);
    SESSION_VOLUME.set(sid, st);
    return st;
  }
  st = {
    imageBytes: 0,
    imageCount: 0,
    textToolBytes: 0,
    estimatedRequestBytes: 0,
    lastMeasuredRequestBytes: 0,
    lastUpdatedAt: 0,
    lastCompactedAt: 0,
    lastCompactBytes: 0,
    source: "estimated",
  };
  SESSION_VOLUME.set(sid, st);
  evictOverflow();
  return st;
}

/** 仅扫描单轮输入项中的文本与图片字节（不读历史 JSONL） */
export function estimateTurnInputVolume(inputItems) {
  let textBytes = 0;
  let imageBytes = 0;
  let imageCount = 0;
  for (const item of Array.isArray(inputItems) ? inputItems : []) {
    if (!item || typeof item !== "object") continue;
    if (item.type === "text" && typeof item.text === "string") {
      textBytes += Buffer.byteLength(item.text, "utf8");
    } else if (item.type === "image" && typeof item.url === "string") {
      imageCount++;
      imageBytes += item.url.startsWith("data:")
        ? Buffer.byteLength(item.url, "utf8")
        : Math.max(512, Buffer.byteLength(item.url, "utf8"));
    } else if (item.type === "localImage" && typeof item.path === "string" && item.path) {
      imageCount++;
      let rawSize = 0;
      try {
        const st = fs.statSync(item.path);
        if (st.isFile()) rawSize = st.size;
      } catch { /* 本地图片不可读时按保守下界估算 */ }
      imageBytes += rawSize > 0 ? Math.ceil(rawSize * BASE64_OVERHEAD) + 96 : 64 * 1024;
    } else if ((item.type === "audio" || item.type === "localAudio") && typeof (item.url || item.path) === "string") {
      const s = item.url || item.path;
      textBytes += s.startsWith("data:") ? Buffer.byteLength(s, "utf8") : 1024;
    }
  }
  return {
    totalBytes: textBytes + imageBytes,
    textBytes,
    imageBytes,
    imageCount,
  };
}

export function recordTurnInputVolume(sessionId, inputItems, { now = Date.now() } = {}) {
  const st = getOrCreateState(sessionId);
  if (!st) return null;
  const delta = estimateTurnInputVolume(inputItems);
  st.imageCount += delta.imageCount;
  st.imageBytes += delta.imageBytes;
  st.textToolBytes += delta.textBytes + 512;
  st.estimatedRequestBytes = st.imageBytes + st.textToolBytes;
  st.lastUpdatedAt = now;
  st.source = st.lastMeasuredRequestBytes > 0 ? "measured_and_estimated" : "estimated";
  return { ...st, delta };
}

export function recordMeasuredProxyVolume(sessionId, measuredBytes, { now = Date.now() } = {}) {
  const st = getOrCreateState(sessionId);
  const bytes = Math.max(0, Math.floor(Number(measuredBytes) || 0));
  if (!st || bytes <= 0) return null;
  st.lastMeasuredRequestBytes = bytes;
  st.lastUpdatedAt = now;
  st.source = "measured";
  return { ...st };
}

export function noteSessionCompactedVolume(sessionId, { postBytes = 0, now = Date.now() } = {}) {
  const st = getOrCreateState(sessionId);
  if (!st) return null;
  const prevTotal = Math.max(st.estimatedRequestBytes, st.lastMeasuredRequestBytes);
  st.imageCount = 0;
  st.imageBytes = 0;
  st.textToolBytes = Math.min(st.textToolBytes, 32 * 1024);
  st.estimatedRequestBytes = st.textToolBytes;
  st.lastMeasuredRequestBytes = Math.max(0, Math.floor(Number(postBytes) || 0));
  st.lastCompactedAt = now;
  st.lastCompactBytes = st.estimatedRequestBytes || Math.min(prevTotal, 32 * 1024);
  st.lastUpdatedAt = now;
  st.source = st.lastMeasuredRequestBytes > 0 ? "measured" : "estimated";
  return { ...st };
}

export function evaluateContextVolumeGovernance({
  sessionId = "",
  maxBodyBytes = DEFAULT_MAX_BODY_BYTES,
  warnRatio = 0.60,
  triggerRatio = 0.78,
  minImageBytesForTrigger = 4 * 1024 * 1024,
  cooldownMs = 60_000,
  now = Date.now(),
} = {}) {
  const limitBytes = Number.isInteger(Number(maxBodyBytes)) && Number(maxBodyBytes) > 0
    ? Math.floor(Number(maxBodyBytes))
    : DEFAULT_MAX_BODY_BYTES;
  const sid = String(sessionId || "").trim();
  const st = sid ? SESSION_VOLUME.get(sid) : null;
  if (!st) {
    return {
      volumeWarn: false,
      volumeTrigger: false,
      estimatedBytes: 0,
      measuredBytes: 0,
      effectiveBytes: 0,
      imageCount: 0,
      imageBytes: 0,
      limitBytes,
      ratio: 0,
      source: "none",
    };
  }

  const estimatedBytes = st.estimatedRequestBytes;
  const measuredBytes = st.lastMeasuredRequestBytes;
  const effectiveBytes = Math.max(estimatedBytes, measuredBytes);
  const ratio = limitBytes > 0 ? effectiveBytes / limitBytes : 0;
  const hasSignificantImages = st.imageCount > 0 && (st.imageBytes >= minImageBytesForTrigger || measuredBytes >= limitBytes * warnRatio);
  const cooled = !st.lastCompactedAt
    || (now - st.lastCompactedAt >= cooldownMs)
    || (effectiveBytes > st.lastCompactBytes + 4 * 1024 * 1024);

  const volumeTrigger = cooled && (
    (hasSignificantImages && ratio >= triggerRatio)
    || ratio >= 0.88
  );
  const volumeWarn = !volumeTrigger && (
    (hasSignificantImages && ratio >= warnRatio)
    || ratio >= 0.78
  );

  return {
    volumeWarn,
    volumeTrigger,
    estimatedBytes,
    measuredBytes,
    effectiveBytes,
    imageCount: st.imageCount,
    imageBytes: st.imageBytes,
    limitBytes,
    ratio,
    source: st.source,
  };
}

export function _resetSessionVolumeForTest() {
  SESSION_VOLUME.clear();
}
