// native.mjs —— 原生客户端旁路路由 /api/native/*
// 静态委托 ./native-highlight.mjs、./native-images.mjs、./native-sandbox.mjs、./native-page-helpers.mjs 与 ./native-events.mjs；
// 50ms vm 无权限沙箱加载 classic script ui-blocks.js；绝不改动 /api/session/* 与 /api/events。
import { CFG } from "./config.mjs";
import { NEXT, sendJson } from "./http.mjs";
import { BOOT, currentSeq, flushAllPending } from "./bus.mjs";
import { NAMES, findSessionFile, peekSession } from "./sessions.mjs";
import { getOrphanHeads, inTrash } from "./sessionops.mjs";
import { findLineOffset, latestTailMeta, lineHas, readSessionForward, readSessionPage } from "./transcript.mjs";
import { incompleteItem } from "./incomplete.mjs";
import { runOfSession } from "./runs.mjs";
import { _getHlCacheKeysForTest, _resetHighlightForTest, _setHighlightCodeForTest, highlightCode, highlightCodeBlocksInPlace, hljsHtmlToTokens, withDeferredHighlight } from "./native-highlight.mjs";
import { enrichImageBlocks, parseImageDimsFromBuf, peekImageDims } from "./native-images.mjs";
import { _resetSandboxForTest, canHotReloadWorkspace, captureUiBlocks, getSchemaEpoch, loadUiBlocksSandbox, maybeHotReload, replayLiveBlocks, resolveAssistantName } from "./native-sandbox.mjs";
import {
  applyExtraToolResultsInPlace,
  backfillPendingTools,
  buildSessionTailFields,
  clearSessionSnaps,
  cloneLogEntriesBounded,
  extractLiveContextState,
  hasPendingTools,
  loadSessionLedgers,
  parseCompoundCursor,
  putSessionSnap,
  snapshotLiveLog,
} from "./native-page-helpers.mjs";
import { createNativeEventsHandler } from "./native-events.mjs";

// ── R-35 权威事件处置集合（shared-contract-manifest & native-blocks-contract 静态校验真源） ──
const PASSTHROUGH_TYPES = new Set([
  "state", "session_created", "session_gone", "session_meta", "sessions_changed",
  "session_msg_deleted", "session_msg_restored", "bookmarks_changed",
  "session_model", "perm_mode", "tasks", "run_start", "run_end",
  "usage", "compacted", "compacting",
  "ag", "sub_done", "sub_progress", "sub_text", "sub_resume", "bg_done",
  "quota", "billing", "run_tokens",
  "caps_updated",
]);
const GATED_LIVE_TYPES = new Set(["session_created", "ag", "sub_done", "bg_done", "sub_progress", "sub_text", "sub_resume"]);
const BLOCK_BASELINE_TYPES = new Set([
  "delta", "text_delta", "thinking_delta", "thinking", "assistant_text",
  "tool_use", "tool_update", "tool_result", "perm_request", "perm_resolved",
  "inject", "discard_partial", "run_end", "error", "note", "hook_ctx",
  "compacting", "compacted", "run_idle", "run_busy",
  "compact", "context_compacted", "plan_delta", "plan", "plan_steps",
  "diff_updated", "codex_diff", "command_delta", "review_mode", "tool_progress",
]);

const { handleNativeEventsRoute } = createNativeEventsHandler({
  passthroughTypes: PASSTHROUGH_TYPES,
  gatedLiveTypes: GATED_LIVE_TYPES,
  blockBaselineTypes: BLOCK_BASELINE_TYPES,
});

const markLeadingOrphanBoundary = (list) => {
  if (!Array.isArray(list) || !list.length) return;
  for (let i = 0; i < list.length; i++) {
    const it = list[i];
    if (!it || typeof it !== "object") continue;
    list[i] = { ...it, orphanHead: true };
    if (it.role !== "tool_result") break;
  }
};

const isTurnBoundaryItem = (it, orphanSet) => {
  if (!it || typeof it !== "object") return false;
  if (it.orphanHead) return true;
  if (it.role === "user" || it.role === "system" || it.role === "note") return true;
  if (it.role === "assistant" && (it.compact || (!it.interrupted && /^上下文已压缩[：（]/.test(String(it.text || "").trim())))) return true;
  const uid = it.eventUuid || it.uuid || "";
  return Boolean(uid && orphanSet && orphanSet.has(uid));
};

async function isOffsetAtTurnBoundary(file, offset, excludeFrom, orphanSet) {
  let probeOff = offset;
  for (let i = 0; i < 4; i++) {
    const probe = await readSessionForward(file, { after: probeOff, limit: 1, excludeFrom, orphanHeads: orphanSet });
    if (probe.items && probe.items.length) return isTurnBoundaryItem(probe.items[0], orphanSet);
    if (probe.next >= probe.size || probe.next <= probeOff) return true;
    probeOff = probe.next;
  }
  return true;
}

/** 从 startByte 向前读取完整轮次，确保至少覆盖 targetBlocks 且终点绝不落在助手工具轮次中间。 */
async function readCompleteTurnsForward(file, startByte, targetBlocks, {
  itemLimit, excludeFrom, orphanSet, renderBlocks, maxChunks = 64,
}) {
  const fwd0 = await readSessionForward(file, { after: startByte, limit: itemLimit, excludeFrom, orphanHeads: orphanSet });
  const pageFrom = fwd0.from;
  const fileSize = fwd0.size;
  const items = (fwd0.items || []).slice();
  let nextOff = fwd0.next;
  let chunks = 1;
  const finishCurrentTurn = async () => {
    while (nextOff < fileSize && chunks < maxChunks) {
      if (await isOffsetAtTurnBoundary(file, nextOff, excludeFrom, orphanSet)) break;
      const more = await readSessionForward(file, { after: nextOff, limit: itemLimit, excludeFrom, orphanHeads: orphanSet });
      chunks++;
      if (more.next <= nextOff) break;
      nextOff = more.next;
      if (more.items.length) items.push(...more.items);
    }
  };
  await finishCurrentTurn();
  let conv = renderBlocks(items, pageFrom);
  while (conv.blocks.length < targetBlocks && nextOff < fileSize && chunks < maxChunks) {
    const more = await readSessionForward(file, { after: nextOff, limit: itemLimit, excludeFrom, orphanHeads: orphanSet });
    chunks++;
    if (more.next <= nextOff) break;
    nextOff = more.next;
    if (more.items.length) items.push(...more.items);
    await finishCurrentTurn();
    conv = renderBlocks(items, pageFrom);
  }
  return { pageFrom, nextOff, fileSize, items, conv };
}

/** 构建一页原生聊天块（支持 ~120 块/页、单条 200 KB 消息复合游标切片与跨页 tool_result 关联）。 */
export async function buildNativeSessionPage(file, {
  id = "", title = "", cwd = "", before = null, blockBudget = 120,
  excludeFrom = 0, liveRun = null, mergeProse = false, liveLogSnapshot = null,
} = {}) {
  maybeHotReload();
  const captured = captureUiBlocks();
  const { mod, epoch } = captured;
  const budget = Math.max(20, Math.min(400, Math.floor(Number(blockBudget) || 120)));
  const itemLimit = Math.max(12, Math.min(40, Math.ceil(budget / 3)));
  const cur = parseCompoundCursor(before);
  const isLatest = !cur;
  const ledgers = loadSessionLedgers(id, cwd);
  const assistantName = resolveAssistantName();
  const orphanSet = getOrphanHeads(id);
  const orphanArr = orphanSet ? [...orphanSet] : null;
  const renderItems = (list, keyOffset) => withDeferredHighlight(() => mod.itemsToBlocks(list, {
    pageKey: "o" + keyOffset, mergeProse, cwd, assistantName, live: !!liveRun,
    agents: ledgers.agents, bgList: ledgers.bgList, orphanHeads: orphanArr,
  }));

  let blocks = [], cursorOut = "0:0", hasMore = false, fileSize = 0, toolResults = {}, pageTailMeta = null;

  const snapLog = Array.isArray(liveLogSnapshot)
    ? liveLogSnapshot
    : (isLatest && liveRun && Array.isArray(liveRun.log) ? snapshotLiveLog(liveRun.log) : null);
  const liveCtx = (isLatest && liveRun && snapLog && snapLog.length) ? extractLiveContextState(snapLog) : undefined;

  if (cur && cur.blockIndex > 0) {
    const maxChunks = Math.max(64, Math.min(256, Math.ceil((cur.blockIndex + budget) / Math.max(1, itemLimit)) + 16));
    const built = await readCompleteTurnsForward(file, cur.byteOffset, cur.blockIndex, {
      itemLimit, excludeFrom, orphanSet, renderBlocks: renderItems, maxChunks,
    });
    fileSize = built.fileSize;
    const conv = built.conv;
    if (built.nextOff < fileSize && hasPendingTools(conv.blocks)) {
      await backfillPendingTools(file, built.nextOff, excludeFrom, conv.blocks, mod, liveRun, ledgers);
    }
    const sliceStart = Math.max(0, cur.blockIndex - budget);
    blocks = conv.blocks.slice(sliceStart, cur.blockIndex);
    cursorOut = `${cur.byteOffset}:${sliceStart}`;
    hasMore = sliceStart > 0 || cur.byteOffset > 0;
    toolResults = conv.orphanToolResults || {};
  } else {
    const beforeOff = cur ? cur.byteOffset : null;
    const page = await readSessionPage(file, { before: beforeOff, limit: itemLimit, excludeFrom, includeTailMeta: isLatest, orphanHeads: orphanSet });
    fileSize = page.size;
    if (isLatest) pageTailMeta = { contextTokens: page.contextTokens, contextEstimated: !!page.contextEstimated, contextUnknown: !!page.contextUnknown, contextDone: !!page.contextDone, turnStats: page.turnStats || { durationMs: 0, outputTokens: 0 }, turnStatsDone: !!page.turnStatsDone, tailExhausted: !!page.tailExhausted };
    const items = page.items.slice();
    if (isLatest) { const inc = incompleteItem(id, { atEnd: true, live: !!liveRun }); if (inc) items.push(inc); }
    const toBlocks = (keyOffset) => renderItems(items, keyOffset);
    let pageCursor = page.cursor, extraReads = 0;
    while (pageCursor > 0 && extraReads++ < 8 && items.length < 1600 && !isTurnBoundaryItem(items[0], orphanSet)) {
      const prev = await readSessionPage(file, { before: pageCursor, limit: itemLimit, excludeFrom, orphanHeads: orphanSet });
      if (prev.trailingOrphanBoundary && items.length) {
        markLeadingOrphanBoundary(items);
        break;
      }
      if (prev.cursor >= pageCursor && !prev.items.length) break;
      if (prev.items.length) items.unshift(...prev.items);
      pageCursor = prev.cursor;
    }
    const conv = toBlocks(pageCursor);
    if (beforeOff != null && beforeOff < page.size && hasPendingTools(conv.blocks)) {
      await backfillPendingTools(file, beforeOff, excludeFrom, conv.blocks, mod, liveRun, ledgers);
    }
    const allBlocks = conv.blocks;
    toolResults = conv.orphanToolResults || {};
    if (allBlocks.length > budget) {
      const sliceStart = allBlocks.length - budget;
      blocks = allBlocks.slice(sliceStart);
      cursorOut = `${pageCursor}:${sliceStart}`;
      hasMore = true;
    } else {
      blocks = allBlocks;
      cursorOut = `${pageCursor}:0`;
      hasMore = pageCursor > 0;
    }
  }

  highlightCodeBlocksInPlace(blocks);

  if (isLatest && liveRun && snapLog && snapLog.length) {
    const liveBlocks = replayLiveBlocks(captured, liveRun.id, id, snapLog, { mergeProse, cwd, assistantName });
    if (liveBlocks.length) blocks = blocks.concat(liveBlocks);
  }

  await enrichImageBlocks(blocks);

  let latestMeta = {};
  if (isLatest) {
    const needCtxFromTail = liveCtx === undefined && !(pageTailMeta?.contextDone || pageTailMeta?.tailExhausted);
    const needStatsFromTail = !(pageTailMeta?.turnStatsDone || pageTailMeta?.tailExhausted);
    const fallbackTail = (needCtxFromTail || needStatsFromTail)
      ? await latestTailMeta(file, { needContext: needCtxFromTail, needTurnStats: needStatsFromTail }) : null;
    const ctxSrc = needCtxFromTail ? fallbackTail : pageTailMeta;
    const resolvedCtx = liveCtx !== undefined
      ? liveCtx
      : (ctxSrc ? { tokens: ctxSrc.contextTokens, estimated: !!ctxSrc.contextEstimated, unknown: !!ctxSrc.contextUnknown } : undefined);
    const turnStats = needStatsFromTail ? fallbackTail.turnStats : (pageTailMeta?.turnStats || { durationMs: 0, outputTokens: 0 });
    latestMeta = buildSessionTailFields(id, snapLog, resolvedCtx, turnStats.durationMs, turnStats.outputTokens);
  }

  return {
    id, title, cwd, schemaEpoch: epoch, blocks, cursor: cursorOut, hasMore, size: fileSize,
    liveRunId: liveRun ? liveRun.id : null, toolResults, ...latestMeta,
  };
}

// 原生会话块分页：GET /api/native/session/:id
async function handleNativeSessionRoute(req, res, u, p) {
  let sid;
  try { sid = decodeURIComponent(p.slice("/api/native/session/".length)); }
  catch { return sendJson(res, 400, { error: "bad path" }); }
  if (!/^[A-Za-z0-9_-]{1,80}$/.test(sid || "")) return sendJson(res, 400, { error: "bad session id" });

  const beforeTrimmed = (u.searchParams.get("before") || "").trim();
  const needLiveSnap = !beforeTrimmed;
  flushAllPending();
  const busBoot = BOOT;
  const busSeq = currentSeq();
  const found = findSessionFile(sid);
  const live = runOfSession(sid);
  const liveRunId = live ? live.id : null;
  const liveSessionId = live ? (live.sessionId || sid) : sid;
  const clonedLive = (live && needLiveSnap) ? cloneLogEntriesBounded(live.log) : null;
  const liveLogSnap = clonedLive ? clonedLive.logSnap : null;
  const preAwaitForwardSnap = Array.isArray(liveLogSnap)
    ? liveLogSnap
    : (live && needLiveSnap && Array.isArray(live.log) ? snapshotLiveLog(live.log) : null);
  if (liveRunId && needLiveSnap && clonedLive) putSessionSnap(liveRunId, busBoot, busSeq, liveLogSnap, liveSessionId, clonedLive.bytes);

  if (!found) {
    if (live && !live.ended) {
      maybeHotReload();
      const captured = captureUiBlocks();
      const liveCwd = live.cwd || CFG.workspace;
      const liveBlocks = replayLiveBlocks(captured, live.id, sid, liveLogSnap, { mergeProse: true, cwd: liveCwd });
      await enrichImageBlocks(liveBlocks);
      const liveCtx = extractLiveContextState(liveLogSnap);
      let liveOutTok = 0;
      for (let i = (liveLogSnap?.length || 0) - 1; i >= 0; i--) {
        const le = liveLogSnap[i];
        if (le && le.type === "run_tokens" && Number(le.out) > 0) { liveOutTok = Number(le.out); break; }
        if (le && le.type === "usage" && Number(le.outputTokens) > 0) { liveOutTok = Number(le.outputTokens); break; }
      }
      const fallbackTitle = String(live.text || "").replace(/\s+/g, " ").trim().slice(0, 90) || "(无标题)";
      return sendJson(res, 200, {
        id: sid,
        title: NAMES[sid] || fallbackTitle,
        cwd: liveCwd,
        schemaEpoch: captured.epoch,
        blocks: liveBlocks,
        cursor: "0:0",
        hasMore: false,
        size: 0,
        liveRunId: live.id,
        toolResults: {},
        busBoot,
        busSeq,
        ...buildSessionTailFields(sid, liveLogSnap, liveCtx, 0, liveOutTok),
      });
    }
    return sendJson(res, 404, { error: "not found", trashed: inTrash(sid) });
  }

  const meta = peekSession(found.file);
  const title = NAMES[sid] || meta.title || "(无标题)";
  const before = u.searchParams.has("before") ? u.searchParams.get("before") : null;
  const after = u.searchParams.has("after") ? u.searchParams.get("after") : null;
  const anchor = u.searchParams.has("anchor") ? String(u.searchParams.get("anchor") || "").trim() : "";
  const anchorOff = u.searchParams.has("off") ? Number(u.searchParams.get("off")) : NaN;
  const limit = Number(u.searchParams.get("limit")) || 120;
  const excludeFrom = Number(u.searchParams.get("exclude")) || (live ? live.startedAt : 0);

  const buildForwardPayload = async (startByte, isAnchored, anchorUuid = "", startBlockIndex = 0) => {
    maybeHotReload();
    const captured = captureUiBlocks();
    const { mod, epoch } = captured;
    const budget = Math.max(20, Math.min(400, Math.floor(limit || 120)));
    const itemLimit = Math.max(12, Math.min(40, Math.ceil(budget / 3)));
    const sessCwd = meta.cwd || CFG.workspace;
    const anchorLedgers = loadSessionLedgers(sid, sessCwd);
    const orphanSet = getOrphanHeads(sid);
    const orphanArr = orphanSet ? [...orphanSet] : null;
    const renderForward = (list, c) => withDeferredHighlight(() => mod.itemsToBlocks(list, {
      pageKey: "o" + c, mergeProse: true, cwd: sessCwd, assistantName: resolveAssistantName(),
      live: !!live, agents: anchorLedgers.agents, bgList: anchorLedgers.bgList, orphanHeads: orphanArr,
    }));

    const isAfterCompound = !isAnchored && startBlockIndex > 0;
    const targetBlocks = isAfterCompound ? (startBlockIndex + budget) : 1;
    const maxChunks = isAfterCompound
      ? Math.max(64, Math.min(256, Math.ceil((startBlockIndex + budget) / Math.max(1, itemLimit)) + 16))
      : 64;
    const built = await readCompleteTurnsForward(found.file, startByte, targetBlocks, {
      itemLimit, excludeFrom, orphanSet, renderBlocks: renderForward, maxChunks,
    });
    let pageFrom = built.pageFrom;
    const nextOff = built.nextOff;
    const fileSize = built.fileSize;
    const pageItems = built.items;
    let conv = built.conv;

    const alignToTurnStart = async (maxReads = 4) => {
      let extraReads = 0;
      while (pageFrom > 0 && extraReads++ < maxReads && pageItems.length < 1600 && !isTurnBoundaryItem(pageItems[0], orphanSet)) {
        const morePrev = await readSessionPage(found.file, { before: pageFrom, limit: itemLimit, excludeFrom, orphanHeads: orphanSet });
        if (morePrev.trailingOrphanBoundary && pageItems.length) {
          markLeadingOrphanBoundary(pageItems);
          break;
        }
        if (morePrev.cursor >= pageFrom) break;
        if (morePrev.items.length) pageItems.unshift(...morePrev.items);
        pageFrom = morePrev.cursor;
      }
    };
    const isUuidAnchor = isAnchored && Boolean(anchorUuid) && anchorUuid !== "start";
    if (isUuidAnchor && pageFrom > 0 && !isTurnBoundaryItem(pageItems[0], orphanSet)) {
      await alignToTurnStart(4);
      conv = renderForward(pageItems, pageFrom);
    }
    const minTailBlocks = Math.min(budget, 24);
    if (isUuidAnchor && nextOff >= fileSize && pageFrom > 0 && conv.blocks.length < minTailBlocks) {
      let backfillReads = 0;
      while (pageFrom > 0 && backfillReads++ < 4 && pageItems.length < 1600 && conv.blocks.length < minTailBlocks) {
        const prev = await readSessionPage(found.file, { before: pageFrom, limit: itemLimit, excludeFrom, orphanHeads: orphanSet });
        if (prev.trailingOrphanBoundary && pageItems.length) {
          markLeadingOrphanBoundary(pageItems);
        }
        if (prev.cursor >= pageFrom) break;
        if (prev.items.length) pageItems.unshift(...prev.items);
        pageFrom = prev.cursor;
        await alignToTurnStart(2);
        conv = renderForward(pageItems, pageFrom);
      }
    }
    if (nextOff < fileSize && hasPendingTools(conv.blocks)) {
      await backfillPendingTools(found.file, nextOff, excludeFrom, conv.blocks, mod, live, anchorLedgers);
    }
    const allBlocks = conv.blocks;
    // 正向复合游标位于文件范围内但重建未能覆盖请求切点时，绝不能静默回退到第 0 块导致旧消息被误追加到窗口末尾（R2-H04）；
    // 若 startByte 已越过 fileSize（如 EOF 之后续查），保留 200 空页契约（R-148 reconn-02）且绝不编造断层块
    if (isAfterCompound && startByte < fileSize && startBlockIndex >= allBlocks.length) {
      return { _httpStatus: 409, error: "cursor_out_of_range" };
    }
    let sliceStart = 0;
    if (isUuidAnchor && allBlocks.length > budget) {
      const targetA = `a:${anchorUuid}`, targetU = `u:${anchorUuid}`;
      const anchorIdx = allBlocks.findIndex((b) => b && (b.msgId === targetA || b.msgId === targetU));
      const tailSlice = allBlocks.length - budget;
      sliceStart = anchorIdx >= 0 ? Math.max(0, Math.min(anchorIdx, tailSlice)) : Math.max(0, tailSlice);
    } else if (isAfterCompound) {
      sliceStart = Math.min(startBlockIndex, allBlocks.length);
    }
    const sliceEnd = Math.min(allBlocks.length, sliceStart + budget);
    let blocks = (sliceStart > 0 || sliceEnd < allBlocks.length)
      ? allBlocks.slice(sliceStart, sliceEnd)
      : allBlocks;
    const hasTailBlocks = sliceEnd < allBlocks.length;
    const hasMoreAfterEnd = nextOff < fileSize;
    const hasMoreNewer = hasTailBlocks || hasMoreAfterEnd;
    const nextCursor = hasTailBlocks ? `${pageFrom}:${sliceEnd}` : (hasMoreAfterEnd ? `${nextOff}:0` : "");

    highlightCodeBlocksInPlace(blocks);
    const snapLog = preAwaitForwardSnap;
    if (!hasMoreNewer && live && snapLog && snapLog.length) {
      const liveBlocks = replayLiveBlocks(captured, live.id, sid, snapLog, { mergeProse: true, cwd: sessCwd });
      if (liveBlocks.length) blocks = blocks.concat(liveBlocks);
    }
    await enrichImageBlocks(blocks);
    const liveCtx = (live && snapLog && snapLog.length) ? extractLiveContextState(snapLog) : undefined;
    const tailMeta = await latestTailMeta(found.file, {
      needContext: liveCtx === undefined,
      needTurnStats: true,
    });
    const anchorCtx = liveCtx !== undefined ? liveCtx : { tokens: tailMeta.contextTokens, estimated: !!tailMeta.contextEstimated, unknown: !!tailMeta.contextUnknown };
    const turnStats = tailMeta.turnStats;
    return {
      id: sid,
      title,
      cwd: sessCwd,
      schemaEpoch: epoch,
      blocks,
      cursor: `${pageFrom}:${sliceStart}`,
      hasMore: sliceStart > 0 || pageFrom > 0,
      nextCursor,
      hasMoreNewer,
      anchored: isAnchored,
      size: fileSize,
      liveRunId: live ? live.id : null,
      toolResults: conv.orphanToolResults || {},
      busBoot,
      busSeq,
      ...buildSessionTailFields(sid, snapLog, anchorCtx, turnStats.durationMs, turnStats.outputTokens),
    };
  };

  if (anchor) {
    let fwd = -1;
    if (anchor === "start") {
      fwd = 0;
    } else {
      const ok = Number.isFinite(anchorOff) && anchorOff >= 0;
      fwd = ok && await lineHas(found.file, anchorOff, anchor)
        ? anchorOff
        : (ok && anchorOff > 0 ? await findLineOffset(found.file, anchor, anchorOff) : -1);
      if (fwd < 0) fwd = await findLineOffset(found.file, anchor);
    }
    if (fwd >= 0) {
      return sendJson(res, 200, await buildForwardPayload(fwd, true, anchor));
    }
  }

  if (after !== null && after !== undefined && String(after).trim() !== "") {
    const afterCur = parseCompoundCursor(after);
    if (afterCur) {
      const fwdPayload = await buildForwardPayload(afterCur.byteOffset, false, "", afterCur.blockIndex);
      if (fwdPayload && fwdPayload._httpStatus) return sendJson(res, fwdPayload._httpStatus, { error: fwdPayload.error });
      return sendJson(res, 200, fwdPayload);
    }
  }

  const payload = await buildNativeSessionPage(found.file, {
    id: sid,
    title,
    cwd: meta.cwd || CFG.workspace,
    before,
    blockBudget: limit,
    excludeFrom,
    liveRun: live,
    mergeProse: true,
    liveLogSnapshot: preAwaitForwardSnap,
  });
  return sendJson(res, 200, { ...payload, busBoot, busSeq });
}

export async function routeNative(req, res, u, p) {
  if (!p.startsWith("/api/native/")) return NEXT;
  if (req.method === "GET" && p.startsWith("/api/native/session/")) {
    return handleNativeSessionRoute(req, res, u, p);
  }
  if (req.method === "GET" && p === "/api/native/events") {
    return handleNativeEventsRoute(req, res, u);
  }
  return NEXT;
}

/** 兼容转发高亮、图片、沙箱与分页辅助入口 */
export {
  _getHlCacheKeysForTest,
  _setHighlightCodeForTest,
  applyExtraToolResultsInPlace,
  canHotReloadWorkspace,
  getSchemaEpoch,
  highlightCode,
  hljsHtmlToTokens,
  loadUiBlocksSandbox,
  maybeHotReload,
  parseImageDimsFromBuf,
  peekImageDims,
  replayLiveBlocks,
};

export function _resetNativeForTest() {
  _resetHighlightForTest();
  clearSessionSnaps();
  _resetSandboxForTest();
}
