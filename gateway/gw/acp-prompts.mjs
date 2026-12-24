// ─────────────────────────────────────────────────────────────────────
//  acp-prompts.mjs —— ACP 回合提示发送组（串行发出、并发响应、按 cid 结算与限时排空）
//
//  独占 prompt 发送链、在途集合、首错、关闭门闩与排空期限；回合主干不再管理发送队列。
// ─────────────────────────────────────────────────────────────────────
import { log } from "./config.mjs";
import { resolveMediaEntries } from "./inlinemedia.mjs";

const SUM_USAGE_KEYS = new Set([
  "inputTokens", "input_tokens",
  "cachedReadTokens", "cacheReadTokens", "cache_read_input_tokens",
  "cacheCreationInputTokens", "cache_creation_input_tokens",
  "outputTokens", "completionTokens", "output_tokens",
  "totalTokens", "total_tokens",
]);

export function mergePromptUsage(prevU, nextU) {
  if (!nextU || typeof nextU !== "object") return prevU || null;
  if (!prevU || typeof prevU !== "object") return { ...nextU };
  const merged = { ...prevU };
  for (const [k, v] of Object.entries(nextU)) {
    if (typeof v === "number" && Number.isFinite(v)) {
      const pv = typeof merged[k] === "number" && Number.isFinite(merged[k]) ? merged[k] : 0;
      if (SUM_USAGE_KEYS.has(k)) merged[k] = pv + v;
      else merged[k] = v > 0 ? v : pv;
    } else if (v !== undefined) {
      merged[k] = v;
    }
  }
  return merged;
}

export function buildPromptBlocks(text, images, media, promptCaps) {
  const blocks = [{ type: "text", text }];
  let hasMediaBlocks = false;
  if (promptCaps?.image !== false && Array.isArray(images)) {
    for (const img of images) {
      if (img?.source?.data && img?.source?.media_type) {
        blocks.push({ type: "image", data: img.source.data, mimeType: img.source.media_type });
      }
    }
  }
  if (Array.isArray(media)) {
    for (const m of media) {
      if (m?.kind === "audio" && m.data && m.mimeType && promptCaps?.audio === true) {
        blocks.push({ type: "audio", data: m.data, mimeType: m.mimeType });
        hasMediaBlocks = true;
      } else if (m?.kind === "resource" && m.data && m.mimeType && m.uri && promptCaps?.embeddedContext === true) {
        blocks.push({ type: "resource", resource: { uri: m.uri, mimeType: m.mimeType, blob: m.data } });
        hasMediaBlocks = true;
      }
    }
  }
  return { blocks, hasMediaBlocks };
}

export async function sendPromptWithMediaFallback({
  client, sessionId, text, images, resolveImages = null, media, promptCaps, promptTimeoutCfg,
  beforeSend = null, onDispatched = null, isClosed = null, abortSignal = null,
}) {
  const ensureOpen = () => {
    if (isClosed?.() || !client || client.closed) {
      onDispatched?.();
      throw new Error("turn closed before prompt dispatch");
    }
  };
  try {
    if (beforeSend) await beforeSend();
    ensureOpen();
    const resolvedImages = typeof resolveImages === "function"
      ? (promptCaps?.image === false ? [] : await resolveImages({ signal: abortSignal }).catch(() => []))
      : images;
    ensureOpen();
    const resolvedMedia = Array.isArray(media) && media.some((m) => m?.lazy)
      ? await resolveMediaEntries(media, promptCaps)
      : media;
    ensureOpen();
    const { blocks, hasMediaBlocks } = buildPromptBlocks(text, resolvedImages, resolvedMedia, promptCaps);
    const reqP = client.request("session/prompt", { sessionId, prompt: blocks }, promptTimeoutCfg);
    onDispatched?.();
    try {
      return await reqP;
    } catch (err) {
      if (err?.code === -32602 && hasMediaBlocks) {
        log(`[agy-acp] session/prompt 媒体块被拒绝 (-32602)，剥离媒体后重试: ${err?.message || err}`);
        const fallback = buildPromptBlocks(text, resolvedImages, [], promptCaps);
        return await client.request("session/prompt", { sessionId, prompt: fallback.blocks }, promptTimeoutCfg);
      }
      throw err;
    }
  } catch (err) {
    onDispatched?.();
    throw err;
  }
}

/**
 * 创建单回合提示发送组：
 * - 仅串行化发出次序（前一条发出 RPC 即释放发送链，响应允许并发乱序返回）；
 * - 按请求独立结算每个注入 cid（delivered / rejected / unknown）并累计 usage；
 * - 任一请求首错即关入口、通知 cancel 并在 [50, 5000]ms 内限时排空，仍有残留则回调 onStragglers 强制销毁不归池。
 */
export function createAcpPromptGroup({
  client,
  sessionId,
  promptCaps = null,
  promptTimeoutCfg,
  injectDrainTimeoutMs = 1500,
  sendCancelOnce = null,
  canAcceptInject = () => true,
  onClose = null,
  onStragglers = null,
}) {
  const inFlightPrompts = new Set();
  const pendingInjectCids = new Set();
  const injectOutcomes = new Map();
  const abortCtrl = new AbortController();
  let closing = false;
  let cancelNotified = false;
  let sendChain = Promise.resolve();
  let latestPromptRes = null;
  let firstPromptErr = null;

  const notifyCancelOnce = () => {
    if (cancelNotified) return;
    cancelNotified = true;
    sendCancelOnce?.();
  };

  const abort = () => {
    if (!abortCtrl.signal.aborted) {
      try { abortCtrl.abort(); } catch { /* 中止提示发送信号失败可忽略 */ }
    }
  };

  const close = () => {
    closing = true;
    abort();
    onClose?.();
  };

  const recordPromptRes = (r) => {
    if (!r || typeof r !== "object") return r;
    const stopReason = r.stopReason || latestPromptRes?.stopReason;
    const usage = mergePromptUsage(latestPromptRes?.usage, r.usage);
    latestPromptRes = {
      ...(latestPromptRes || {}),
      ...r,
      ...(stopReason ? { stopReason } : {}),
      ...(usage ? { usage } : {}),
    };
    return r;
  };

  const enqueueOrdered = (params) => {
    const prev = sendChain;
    let released = false;
    let releaseFn = null;
    sendChain = new Promise((resolve) => { releaseFn = resolve; });
    const release = () => {
      if (released) return;
      released = true;
      releaseFn?.();
    };
    return sendPromptWithMediaFallback({
      ...params,
      beforeSend: () => prev,
      onDispatched: release,
      isClosed: () => closing,
      abortSignal: abortCtrl.signal,
    });
  };

  const trackPrompt = (promise, cid = null) => {
    if (cid) pendingInjectCids.add(cid);
    const p = promise.then((r) => {
      if (cid && !injectOutcomes.has(cid)) injectOutcomes.set(cid, "delivered");
      return recordPromptRes(r);
    }).finally(() => inFlightPrompts.delete(p));
    p.catch((err) => {
      if (!firstPromptErr) firstPromptErr = err;
      if (!closing) {
        close();
        notifyCancelOnce();
      }
      if (cid && !injectOutcomes.has(cid)) injectOutcomes.set(cid, "rejected");
    });
    inFlightPrompts.add(p);
    return p;
  };

  const enqueue = ({ text, images = [], resolveImages = null, media = [], cid = null }) => {
    return trackPrompt(enqueueOrdered({
      client,
      sessionId,
      text,
      images,
      resolveImages,
      media,
      promptCaps,
      promptTimeoutCfg,
    }), cid);
  };

  const tryInject = ({ item, prepareInject = null, onAccepted = null }) => {
    if (closing || !canAcceptInject()) return false;
    const prep = typeof prepareInject === "function"
      ? prepareInject(item)
      : { displayText: String(item?.message || ""), promptText: String(item?.message || ""), images: [], media: [] };
    if (!prep || !String(prep.promptText || "").trim() || prep.isSlashCmd || (!prepareInject && String(item?.message || "").trim().startsWith("/"))) {
      return false;
    }
    onAccepted?.(prep);
    enqueue({
      text: prep.promptText,
      images: prep.images,
      resolveImages: prep.resolveImages || null,
      media: prep.media,
      cid: item?.cid || null,
    });
    return true;
  };

  const waitAll = async () => {
    try {
      while (inFlightPrompts.size > 0 && !firstPromptErr) {
        await Promise.all([...inFlightPrompts]);
      }
      if (firstPromptErr) throw firstPromptErr;
      return latestPromptRes;
    } catch (err) {
      close();
      notifyCancelOnce();
      // 首个 prompt 拒绝后立即停收新插话、取消并有限时排空其余在途请求，确保每个 cid 有唯一终态且不泄漏至下轮（B6-12）
      if (inFlightPrompts.size > 0) {
        const drainMs = Math.max(50, Math.min(5000, Number(injectDrainTimeoutMs) || 1500));
        let drainTimer = null;
        try {
          await Promise.race([
            Promise.allSettled([...inFlightPrompts]),
            new Promise((resolve) => {
              drainTimer = setTimeout(resolve, drainMs);
              drainTimer.unref?.();
            }),
          ]);
        } finally {
          if (drainTimer) clearTimeout(drainTimer);
        }
      }
      for (const cid of pendingInjectCids) {
        if (!injectOutcomes.has(cid)) injectOutcomes.set(cid, "unknown");
      }
      if (inFlightPrompts.size > 0) {
        onStragglers?.();
      }
      throw firstPromptErr || err;
    } finally {
      close();
      for (const p of inFlightPrompts) p.catch(() => { /* 回合已收尾，忽略残留并发 prompt 拒绝 */ });
    }
  };

  return {
    get closed() { return closing; },
    get inFlightCount() { return inFlightPrompts.size; },
    get outcomesSize() { return injectOutcomes.size; },
    getOutcomesObject() {
      return injectOutcomes.size ? Object.fromEntries(injectOutcomes) : null;
    },
    abort,
    close,
    enqueue,
    tryInject,
    waitAll,
  };
}
