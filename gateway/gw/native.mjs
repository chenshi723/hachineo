// native.mjs —— 原生客户端旁路路由 /api/native/*
// 静态委托 ./native-highlight.mjs、./native-images.mjs、./native-sandbox.mjs、./native-page-helpers.mjs 与 ./native-events.mjs；
// 50ms vm 无权限沙箱加载 classic script ui-blocks.js；绝不改动 /api/session/* 与 /api/events。
import { CFG } from "./config.mjs";
import { NEXT, sendJson } from "./http.mjs";
import { BOOT, currentSeq, flushAllPending } from "./bus.mjs";
import { NAMES, findSessionFile, peekSession } from "./sessions.mjs";
import { inTrash } from "./sessionops.mjs";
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
  "sched", "sched_note", "caps_updated",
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

  let blocks = [], cursorOut = "0:0", hasMore = false, fileSize = 0, toolResults = {}, pageTailMeta = null;

  const snapLog = Array.isArray(liveLogSnapshot)
    ? liveLogSnapshot
    : (isLatest && liveRun && Array.isArray(liveRun.log) ? snapshotLiveLog(liveRun.log) : null);
  const liveCtx = (isLatest && liveRun && snapLog && snapLog.length) ? extractLiveContextState(snapLog) : undefined;

  if (cur && cur.blockIndex > 0) {
    const fwd = await readSessionForward(file, { after: cur.byteOffset, limit: itemLimit, excludeFrom });
    fileSize = fwd.size;
    const items = fwd.items.slice();
    let nextOff = fwd.next;
    let conv = withDeferredHighlight(() => mod.itemsToBlocks(items, { pageKey: "o" + cur.byteOffset, mergeProse, cwd, assistantName, live: !!liveRun, agents: ledgers.agents, bgList: ledgers.bgList }));
    let guard = 0;
    while (conv.blocks.length < cur.blockIndex && nextOff < fileSize && guard++ < 16) {
      const moreFwd = await readSessionForward(file, { after: nextOff, limit: itemLimit, excludeFrom });
      if (moreFwd.next <= nextOff) break;
      nextOff = moreFwd.next;
      if (moreFwd.items.length) {
        items.push(...moreFwd.items);
        conv = withDeferredHighlight(() => mod.itemsToBlocks(items, { pageKey: "o" + cur.byteOffset, mergeProse, cwd, assistantName, live: !!liveRun, agents: ledgers.agents, bgList: ledgers.bgList }));
      }
    }
    if (nextOff < fileSize && hasPendingTools(conv.blocks)) await backfillPendingTools(file, nextOff, excludeFrom, conv.blocks, mod, liveRun, ledgers);
    const sliceStart = Math.max(0, cur.blockIndex - budget);
    blocks = conv.blocks.slice(sliceStart, cur.blockIndex);
    cursorOut = `${cur.byteOffset}:${sliceStart}`;
    hasMore = sliceStart > 0 || cur.byteOffset > 0;
    toolResults = conv.orphanToolResults || {};
  } else {
    const beforeOff = cur ? cur.byteOffset : null;
    const page = await readSessionPage(file, { before: beforeOff, limit: itemLimit, excludeFrom, includeTailMeta: isLatest });
    fileSize = page.size;
    if (isLatest) pageTailMeta = { contextTokens: page.contextTokens, contextEstimated: !!page.contextEstimated, contextUnknown: !!page.contextUnknown, contextDone: !!page.contextDone, turnStats: page.turnStats || { durationMs: 0, outputTokens: 0 }, turnStatsDone: !!page.turnStatsDone, tailExhausted: !!page.tailExhausted };
    const items = page.items.slice();
    if (isLatest) { const inc = incompleteItem(id, { atEnd: true, live: !!liveRun }); if (inc) items.push(inc); }
    let pageCursor = page.cursor, extraReads = 0;
    const toBlocks = (c) => withDeferredHighlight(() => mod.itemsToBlocks(items, { pageKey: "o" + c, mergeProse, cwd, assistantName, live: !!liveRun, agents: ledgers.agents, bgList: ledgers.bgList }));
    while (pageCursor > 0 && extraReads++ < 8 && items.length < 1600 && items[0]?.role !== "user") {
      const prev = await readSessionPage(file, { before: pageCursor, limit: itemLimit, excludeFrom });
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

  const buildForwardPayload = async (startByte, isAnchored) => {
    maybeHotReload();
    const captured = captureUiBlocks();
    const { mod, epoch } = captured;
    const budget = Math.max(20, Math.min(400, Math.floor(limit || 120)));
    const itemLimit = Math.max(12, Math.min(40, Math.ceil(budget / 3)));
    const sessCwd = meta.cwd || CFG.workspace;
    const fwdPage = await readSessionForward(found.file, { after: startByte, limit: itemLimit, excludeFrom });
    const anchorLedgers = loadSessionLedgers(sid, sessCwd);
    const conv = mod.itemsToBlocks(fwdPage.items || [], { pageKey: "o" + fwdPage.from, mergeProse: true, cwd: sessCwd, assistantName: resolveAssistantName(), live: !!live, agents: anchorLedgers.agents, bgList: anchorLedgers.bgList });
    let blocks = conv.blocks;
    const hasMoreNewer = fwdPage.next < fwdPage.size;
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
      cursor: `${fwdPage.from}:0`,
      hasMore: fwdPage.from > 0,
      nextCursor: hasMoreNewer ? `${fwdPage.next}:0` : "",
      hasMoreNewer,
      anchored: isAnchored,
      size: fwdPage.size,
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
      return sendJson(res, 200, await buildForwardPayload(fwd, true));
    }
  }

  if (after !== null && after !== undefined && String(after).trim() !== "") {
    const parsedAfter = Number(String(after).split(":")[0]);
    if (Number.isFinite(parsedAfter) && parsedAfter >= 0) {
      return sendJson(res, 200, await buildForwardPayload(Math.floor(parsedAfter), false));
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
