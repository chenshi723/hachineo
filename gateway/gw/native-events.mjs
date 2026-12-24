// ─────────────────────────────────────────────────────────────────────
//  native-events.mjs —— /api/native/events SSE 增量事件流、LRU 活轮次翻译与背压重放
// ─────────────────────────────────────────────────────────────────────
import { log } from "./config.mjs";
import { writePaced } from "./http.mjs";
import { BOOT, beginNativeReplay, finishNativeReplay, getBusReplay, onPublish, registerNativeClient, unregisterNativeClient, writeNativeClient } from "./bus.mjs";
import { runOfSession } from "./runs.mjs";
import { captureUiBlocks, getSchemaEpoch, maybeHotReload, onSandboxReload, resolveAssistantName } from "./native-sandbox.mjs";
import { approxEventBytes, approxPayloadBytes, parseNonNegInt, projectPlanTasksEvent, snapshotLiveLog, takeSessionSnap } from "./native-page-helpers.mjs";

const MAX_LIVE_RUNS = 32;
const MAX_LIVE_BYTES = 16 << 20;
const MAX_SINGLE_RUN_BYTES = 8 << 20;
const MAX_REPLAY_LIVE_EVENTS = 8192;
const STREAM_FLUSH_MS = 16;
const STREAM_LEADING_GRACE_MS = 2;

function trimLiveMap(ctx) {
  while ((ctx.liveRuns.size > MAX_LIVE_RUNS || ctx.liveBytes > MAX_LIVE_BYTES) && ctx.liveRuns.size > 1) {
    const oldestKey = ctx.liveRuns.keys().next().value;
    const old = ctx.liveRuns.get(oldestKey);
    ctx.liveRuns.delete(oldestKey);
    ctx.liveBytes = Math.max(0, ctx.liveBytes - (old?.bytes || 0));
  }
}

function getOrCreateRunState(ctx, mod, epoch, runId, sessionId, cwd = "") {
  let entry = ctx.liveRuns.get(runId);
  if (entry) {
    ctx.liveRuns.delete(runId);
    ctx.liveRuns.set(runId, entry);
    return entry;
  }
  entry = { state: mod.createLiveTurnState(runId, sessionId, epoch, { mergeProse: true, compactToolPatches: true, cwd, assistantName: resolveAssistantName() }), bytes: 256 };
  ctx.liveRuns.set(runId, entry);
  ctx.liveBytes += entry.bytes;
  trimLiveMap(ctx);
  return entry;
}

function writeSseEv(res, ev, seq) {
  const idPart = seq != null ? `id: ${BOOT}.${seq}\n` : "";
  writeNativeClient(res, `${idPart}data: ${JSON.stringify(ev)}\n\n`);
}

/** 同一 bus 事件的多帧只在尾帧提交 id: BOOT.seq，防止中段断线越过同组余帧（B5-05） */
function writeSseBatch(res, list, seq) {
  for (let i = 0; i < list.length; i++) {
    writeSseEv(res, list[i], i === list.length - 1 ? seq : null);
  }
}

/** 构造 /api/native/events 处理器（接收 native.mjs 持有的权威事件处置集合，避免反向导入） */
export function createNativeEventsHandler({ passthroughTypes, gatedLiveTypes, blockBaselineTypes }) {
  const nativeStreams = new Set(); // 已连接的 /api/native/events 订阅上下文

  const broadcastResetLive = (epoch) => {
    const line = `data: ${JSON.stringify({ type: "reset_live", schemaEpoch: epoch })}\n\n`;
    for (const ctx of [...nativeStreams]) {
      try {
        if (ctx.closed) continue;
        if (ctx.pendTimer) { clearTimeout(ctx.pendTimer); ctx.pendTimer = null; }
        ctx.pendDelta = null;
        ctx.liveRuns.clear();
        ctx.liveBytes = 0;
        if (ctx.replaying) {
          ctx.resetDuringReplayEpoch = epoch;
          // 丢弃热重载前的活块事件，仅保留全局透传与 ACP 换号 init，避免旧代残片越过 reset_live
          ctx.replayLiveBuffer = ctx.replayLiveBuffer.filter(
            (it) => it && it.ev && (passthroughTypes.has(it.ev.type) || (it.ev.type === "init" && it.ev.switchedFrom))
          );
          let bytes = 0;
          for (const it of ctx.replayLiveBuffer) bytes += approxEventBytes(it.ev);
          ctx.replayLiveBytes = bytes;
          continue;
        }
        writeNativeClient(ctx.res, line);
      } catch (e) {
        log(`[native] 广播 reset_live 到单条流失败（已隔离）：${e?.message || e}`);
      }
    }
  };

  let disposed = false;
  const offReload = onSandboxReload(broadcastResetLive);

  function translateBusEvent(ctx, mod, ev, epoch = getSchemaEpoch()) {
    if (!ev || typeof ev !== "object") return [];
    const out = [];

    if (ev.type === "session_gone" && ev.id) {
      for (const [rid, entry] of ctx.liveRuns) {
        if (entry.state.sessionId === ev.id) { ctx.liveBytes = Math.max(0, ctx.liveBytes - entry.bytes); ctx.liveRuns.delete(rid); }
      }
      out.push(ev);
      return out;
    }

    // #17: ACP / Codex 换号或 rollout 重置导致同轮 runId 从旧会话 A 换号到新会话 B，先于 focus 过滤更新 ctx.focus 与 liveRuns
    if (ev.type === "init" && ev.runId && ev.sessionId && ev.switchedFrom) {
      const entry = ctx.liveRuns.get(ev.runId);
      if (entry) entry.state.sessionId = ev.sessionId;
      if (!ctx.focus || ctx.focus === ev.switchedFrom || ctx.focus === ev.sessionId) {
        if (ctx.focus === ev.switchedFrom) ctx.focus = ev.sessionId;
        if (ctx.pendingFocus === ev.switchedFrom) ctx.pendingFocus = ev.sessionId;
        out.push({ type: "session_switched", runId: ev.runId, fromSessionId: ev.switchedFrom, sessionId: ev.sessionId });
        const swCwd = ev.cwd || runOfSession(ev.sessionId)?.cwd || runOfSession(ev.switchedFrom)?.cwd || "";
        const swEntry = getOrCreateRunState(ctx, mod, epoch, ev.runId, ev.sessionId, swCwd);
        swEntry.state.sessionId = ev.sessionId;
        for (const p of mod.reduceLiveEvent(swEntry.state, ev)) out.push(p);
      }
      return out;
    }

    const evSid = ev.sessionId || ev.threadId || "";
    // 分离焦点外透传与块翻译：非焦点会话只透传全局状态通知，绝不进入 reduceLiveEvent 或污染 liveRuns（B5-07）
    if (ctx.focus && evSid && evSid !== ctx.focus) {
      if (passthroughTypes.has(ev.type)) out.push(ev);
      return out;
    }

    if (ev.runId && (!gatedLiveTypes.has(ev.type) || ctx.liveRuns.has(ev.runId))) {
      const runCwd = ev.cwd || (evSid ? runOfSession(evSid)?.cwd : "") || "";
      const entry = getOrCreateRunState(ctx, mod, epoch, ev.runId, evSid, runCwd);
      const beforeLen = entry.state.segText ? entry.state.segText.length : 0;
      const patches = mod.reduceLiveEvent(entry.state, ev);
      const afterLen = entry.state.segText ? entry.state.segText.length : 0;
      let deltaBytes = Math.max(0, afterLen - beforeLen) * 2;
      if (ev.type === "thinking_delta" || ev.type === "thinking" || ev.type === "plan_delta" || ev.type === "plan") {
        deltaBytes += (typeof ev.text === "string" ? ev.text.length * 2 : 0) + 128;
      } else if (ev.type === "tool_use" || ev.type === "tool_update" || ev.type === "tool_result" || ev.type === "command_delta" || ev.type === "tool_progress") {
        deltaBytes += 512 + (ev.input && typeof ev.input === "object" ? approxPayloadBytes(ev.input) : 0)
          + (typeof ev.output === "string" ? Math.min(ev.output.length * 2, 4096) : 0)
          + (typeof ev.delta === "string" ? Math.min(ev.delta.length * 2, 4096) : 0);
      } else if (ev.type === "note" || ev.type === "error" || ev.type === "perm_request" || ev.type === "ag" || ev.type === "diff_updated" || ev.type === "codex_diff" || ev.type === "plan_steps" || ev.type === "compact" || ev.type === "context_compacted" || ev.type === "review_mode") {
        deltaBytes += Math.min(approxEventBytes(ev), MAX_SINGLE_RUN_BYTES + 1);
      }
      entry.bytes += deltaBytes;
      ctx.liveBytes += deltaBytes;
      trimLiveMap(ctx);
      if (entry.bytes > MAX_SINGLE_RUN_BYTES || ctx.liveBytes > MAX_LIVE_BYTES) {
        ctx.liveRuns.clear(); ctx.liveBytes = 0; ctx.budgetExceeded = true;
        return out;
      }
      for (const p of patches) out.push(p);
      if (ev.type === "run_end") { ctx.liveBytes = Math.max(0, ctx.liveBytes - entry.bytes); ctx.liveRuns.delete(ev.runId); }
    }

    if (ev.type === "compact" || ev.type === "context_compacted") {
      const cst = String(ev.status || "").toLowerCase();
      if (ev.type === "compact" && (cst === "running" || cst === "in_progress" || cst === "started")) {
        out.push({ type: "compacting", sessionId: evSid, runId: ev.runId || "" });
      } else {
        const post = parseNonNegInt(ev.post ?? ev.postTokens);
        const est = post !== null && Boolean(ev.estimated || ev.approx);
        out.push({ type: "compacted", sessionId: evSid, runId: ev.runId || "", ...(post !== null ? { post, ...(est ? { estimated: true } : {}) } : {}) });
      }
    } else if (ev.type === "plan_steps") {
      const tasksEv = projectPlanTasksEvent(ev, evSid);
      if (tasksEv) out.push(tasksEv);
    } else if (ev.type === "error" && (ev.kind === "payload_too_large" || ev.code === "CODEX_PAYLOAD_TOO_LARGE")) {
      out.push({ ...ev, type: "payload_too_large", sessionId: evSid, runId: ev.runId || "" });
    } else if (ev.type === "volume_warning") {
      out.push({ ...ev, sessionId: evSid, runId: ev.runId || "" });
    } else if (passthroughTypes.has(ev.type)) {
      out.push(ev);
    }
    return out;
  }

  async function handleNativeEventsRoute(req, res, u) {
    if (disposed) {
      res.writeHead(503, { "content-type": "application/json; charset=utf-8" });
      res.end('{"error":"events handler disposed"}');
      return;
    }
    maybeHotReload();
    const { mod, epoch } = captureUiBlocks();
    res.writeHead(200, {
      "content-type": "text/event-stream; charset=utf-8",
      "cache-control": "no-cache, no-transform",
      connection: "keep-alive",
      "x-accel-buffering": "no",
    });
    res.socket?.setNoDelay?.(true);

    const lastId = String(req.headers["last-event-id"] || u.searchParams.get("since") || "");
    const focus = String(u.searchParams.get("focus") || "");
    const skipRunId = String(u.searchParams.get("skipRunId") || "");
    let replay = getBusReplay(lastId);
    const cid = registerNativeClient(res);

    const ctx = {
      res,
      cid,
      focus,
      pendingFocus: focus,
      liveRuns: new Map(),
      liveBytes: 0,
      pendDelta: null,
      pendTimer: null,
      lastDeltaFlushAt: 0,
      budgetExceeded: false,
      closed: false,
      replaying: true,
      resetDuringReplayEpoch: 0,
      replayLiveBuffer: [],
      replayLiveBytes: 0,
    };

    let offPub = () => {};
    const cleanup = () => {
      if (ctx.closed) return;
      ctx.closed = true;
      ctx.replaying = false;
      ctx.replayLiveBuffer = [];
      ctx.replayLiveBytes = 0;
      if (ctx.pendTimer) { clearTimeout(ctx.pendTimer); ctx.pendTimer = null; }
      ctx.pendDelta = null;
      offPub();
      nativeStreams.delete(ctx);
      ctx.liveRuns.clear();
      ctx.liveBytes = 0;
      unregisterNativeClient(res);
    };
    ctx.cleanup = cleanup;
    const abortForBudget = () => {
      cleanup();
      try { res.end(); } catch { /* 忽略关闭异常 */ }
    };

    const flushPending = () => {
      if (ctx.pendTimer) { clearTimeout(ctx.pendTimer); ctx.pendTimer = null; }
      const pEv = ctx.pendDelta;
      ctx.pendDelta = null;
      if (!pEv || ctx.closed) return;
      const snap = captureUiBlocks();
      const translated = translateBusEvent(ctx, snap.mod, pEv.ev, snap.epoch);
      if (ctx.budgetExceeded) { abortForBudget(); return; }
      if (translated.length > 0) {
        ctx.lastDeltaFlushAt = Date.now();
        writeSseBatch(res, translated, pEv.seq);
      }
    };

    const enqueueLive = (ev, seq) => {
      if (ctx.closed || res.destroyed || res.writableEnded) return;
      if (ctx.replaying) {
        if (ev?.type === "init" && ev.runId && ev.sessionId && ev.switchedFrom) {
          if (ctx.pendingFocus && ctx.pendingFocus === ev.switchedFrom) {
            ctx.pendingFocus = ev.sessionId;
          }
        } else if (ctx.pendingFocus && ev?.sessionId && ev.sessionId !== ctx.pendingFocus && !passthroughTypes.has(ev.type)) {
          return;
        }
        const est = approxEventBytes(ev);
        ctx.replayLiveBytes += est;
        if (ctx.replayLiveBuffer.length >= MAX_REPLAY_LIVE_EVENTS || ctx.replayLiveBytes > MAX_LIVE_BYTES) {
          ctx.budgetExceeded = true;
          abortForBudget();
          return;
        }
        ctx.replayLiveBuffer.push({ ev, seq });
        return;
      }
      const cKey = ev && ev.runId ? (
        (ev.type === "delta" || ev.type === "text_delta" || ev.type === "thinking_delta") ? `${ev.type}:${ev.runId}`
        : ev.type === "plan_delta" ? `plan_delta:${ev.runId}:${ev.itemId || ev.id || ""}`
        : (ev.type === "command_delta" && (ev.id || ev.itemId || ev.toolId)) ? `cmd:${ev.runId}:${ev.id || ev.itemId || ev.toolId}`
        : (ev.type === "tool_update" && ev.replace === false && ev.id && !ev.name && !ev.input && !ev.status) ? `tu:${ev.runId}:${ev.id}`
        : ""
      ) : "";
      if (cKey) {
        const evSid = ev.sessionId || ev.threadId || "";
        if (ctx.focus && evSid && evSid !== ctx.focus) return;
        const now = Date.now();
        const sinceFlush = now - ctx.lastDeltaFlushAt;
        if (!ctx.pendDelta && (sinceFlush >= STREAM_FLUSH_MS - STREAM_LEADING_GRACE_MS || sinceFlush < 0)) {
          const snap = captureUiBlocks();
          const translated = translateBusEvent(ctx, snap.mod, ev, snap.epoch);
          if (ctx.budgetExceeded) { abortForBudget(); return; }
          if (translated.length > 0) { ctx.lastDeltaFlushAt = now; writeSseBatch(res, translated, seq); }
          return;
        }
        const chunkLenOf = (e) => String(e.text ?? e.delta ?? e.output ?? "").length;
        if (ctx.pendDelta && ctx.pendDelta.key === cKey) {
          const prev = ctx.pendDelta.ev;
          let merged;
          if (ev.type === "command_delta") {
            const d = String(prev.delta ?? prev.output ?? prev.text ?? "") + String(ev.delta ?? ev.output ?? ev.text ?? "");
            merged = { ...prev, ...(evSid && !prev.sessionId ? { sessionId: evSid } : {}), delta: d };
            delete merged.output; delete merged.text;
          } else if (ev.type === "tool_update") {
            merged = { ...prev, ...(evSid && !prev.sessionId ? { sessionId: evSid } : {}), output: String(prev.output || "") + String(ev.output || ""), replace: false };
          } else {
            merged = { ...prev, ...(evSid && !prev.sessionId ? { sessionId: evSid } : {}), text: String(prev.text || "") + String(ev.text ?? ev.delta ?? "") };
          }
          ctx.pendDelta.ev = merged;
          ctx.pendDelta.seq = seq;
          if (chunkLenOf(merged) * 2 > MAX_SINGLE_RUN_BYTES) { flushPending(); return; }
        } else {
          flushPending();
          if (ctx.closed) return;
          ctx.pendDelta = { key: cKey, ev: { ...ev }, seq };
          if (chunkLenOf(ev) * 2 > MAX_SINGLE_RUN_BYTES) { flushPending(); return; }
        }
        if (!ctx.pendTimer) {
          const elapsed = Date.now() - ctx.lastDeltaFlushAt;
          const delay = elapsed < 0 ? 1 : Math.max(1, Math.min(STREAM_FLUSH_MS, STREAM_FLUSH_MS - elapsed));
          ctx.pendTimer = setTimeout(flushPending, delay);
          ctx.pendTimer.unref?.();
        }
        return;
      }
      flushPending();
      if (ctx.closed) return;
      const snap = captureUiBlocks();
      const translated = translateBusEvent(ctx, snap.mod, ev, snap.epoch);
      if (ctx.budgetExceeded) { abortForBudget(); return; }
      writeSseBatch(res, translated, seq);
    };

    offPub = onPublish(enqueueLive);
    nativeStreams.add(ctx);
    const onOnce = (t, evName, fn) => (typeof t?.once === "function" ? t.once(evName, fn) : typeof t?.on === "function" ? t.on(evName, fn) : null);
    onOnce(req, "close", cleanup);
    onOnce(res, "close", cleanup);
    onOnce(res, "error", cleanup);

    // 2a) 续传前先核验译码基线：若缺少必需的 run 状态（快照淘汰或中途直连续传），退回完整重放防止覆盖前半段正文（B5-06）
    let effectiveResume = !!replay.resume;
    if (effectiveResume) {
      const focusLive = focus ? runOfSession(focus) : null;
      const snapRunId = skipRunId || (focusLive && !focusLive.ended ? focusLive.id : "");
      const snap = snapRunId ? takeSessionSnap(snapRunId, lastId) : null;
      if (snap && Array.isArray(snap.logSnap) && snap.logSnap.length) {
        const warmSid = snap.sessionId || focus || "";
        for (const rawEv of snap.logSnap) {
          if (!rawEv || typeof rawEv !== "object") continue;
          const ev = (!rawEv.runId || (!rawEv.sessionId && warmSid))
            ? { ...rawEv, runId: rawEv.runId || snapRunId, sessionId: rawEv.sessionId || warmSid }
            : rawEv;
          translateBusEvent(ctx, mod, ev, epoch);
          if (ctx.budgetExceeded) break;
        }
      }
      if (ctx.budgetExceeded) effectiveResume = false;
      const hasBaseline = new Set(ctx.liveRuns.keys());
      for (const item of replay.catchupEvents || []) {
        if (!effectiveResume) break;
        const ev = item && item.ev;
        if (!ev || typeof ev !== "object") continue;
        if (focus && ev.sessionId && ev.sessionId !== focus) continue;
        if (!ev.runId) continue;
        if (ev.type === "run_start") { hasBaseline.add(ev.runId); continue; }
        if (blockBaselineTypes.has(ev.type) && !hasBaseline.has(ev.runId)) {
          effectiveResume = false;
          break;
        }
      }
      if (effectiveResume) {
        for (const r of replay.runs || []) {
          if (!r || r.ended || !Array.isArray(r.log) || r.log.length === 0) continue;
          if (focus && r.sessionId !== focus) continue;
          if (!hasBaseline.has(r.id)) {
            effectiveResume = false;
            break;
          }
        }
      }
      if (!effectiveResume) {
        ctx.liveRuns.clear();
        ctx.liveBytes = 0;
        ctx.budgetExceeded = false;
        replay = getBusReplay("");
      }
    }

    // 非续传时必须在首个 await writePaced 前同步定格各轮 run.log 快照，
    // 否则背压挂起期间 record() 就地拼接 tail.text 且同时入队 replayLiveBuffer，会导致重放与实时接力双写重字！
    const replayRunLogs = !effectiveResume
      ? replay.runs.slice().sort((a, b) => {
          const am = focus && a.sessionId === focus ? 0 : 1;
          const bm = focus && b.sessionId === focus ? 0 : 1;
          return am - bm || (a.startedAt || 0) - (b.startedAt || 0);
        }).map((run) => snapshotLiveLog(run.log))
      : null;

    // 预扫重放集合中的 ACP 换号 init，避免慢重放背压期间紧随其后的新会话实时 delta 被 pendingFocus 误过滤
    if (ctx.pendingFocus) {
      const scanSwitch = (ev) => {
        if (ev?.type === "init" && ev.runId && ev.sessionId && ev.switchedFrom && ctx.pendingFocus === ev.switchedFrom) {
          ctx.pendingFocus = ev.sessionId;
        }
      };
      if (effectiveResume) {
        for (const item of replay.catchupEvents || []) scanSwitch(item?.ev);
      } else {
        for (const items of replayRunLogs || []) for (const ev of items) scanSwitch(ev);
      }
    }

    // 原生重放进入背压节流模式：享有 REPLAY_MAX(64 MiB) 额度并逐帧 writePaced，避免 >8 MiB 大轮次撞 LIVE_MAX 陷入重连死循环（Bus-CE5）
    beginNativeReplay(res);
    const writeReplayLine = async (line) => {
      if (ctx.closed || res.destroyed || res.writableEnded) return false;
      const w = writePaced(res, line);
      if (w) await w;
      return !ctx.closed && !res.destroyed && !res.writableEnded;
    };
    const writeReplayEv = async (ev, seq) => {
      const idPart = seq != null ? `id: ${BOOT}.${seq}\n` : "";
      return writeReplayLine(`${idPart}data: ${JSON.stringify(ev)}\n\n`);
    };
    const writeReplayBatch = async (list, seq) => {
      for (let i = 0; i < list.length; i++) {
        if (!(await writeReplayEv(list[i], i === list.length - 1 ? seq : null))) return false;
      }
      return true;
    };

    try {
      // 1) hello
      if (!(await writeReplayLine("retry: 1500\n\n"))) return;
      if (!(await writeReplayEv({
        type: "hello",
        boot: replay.boot,
        cid,
        busSeq: replay.seq,
        schemaEpoch: epoch,
        resume: effectiveResume,
        ...replay.snapshot,
      }, null))) return;

      // 2b) 重放（续传走 BUS.ring，断久或缺少译码基线走 replayableRuns()，全部经同一套 ui-blocks.js 产出确定性 blockId）
      const emitReplayEvent = async (ev, seq) => {
        const translated = translateBusEvent(ctx, mod, ev, epoch);
        if (ctx.budgetExceeded) { abortForBudget(); return false; }
        return writeReplayBatch(translated, seq);
      };
      if (effectiveResume) {
        for (const item of replay.catchupEvents) {
          if (ctx.resetDuringReplayEpoch) break;
          if (!(await emitReplayEvent(item.ev, item.seq))) return;
        }
      } else {
        outerReplay:
        for (const items of replayRunLogs) {
          for (const ev of items) {
            if (ctx.resetDuringReplayEpoch) break outerReplay;
            if (!(await emitReplayEvent(ev, null))) return;
          }
        }
      }

      // 3) sync 尾帧；若重放期间发生热重载，在切入实时态前补发最新 reset_live，确保后续全部用新 schemaEpoch 建态
      if (!(await writeReplayEv({ type: "sync", schemaEpoch: epoch }, replay.seq))) return;
      while (ctx.resetDuringReplayEpoch) {
        const resetEp = ctx.resetDuringReplayEpoch;
        ctx.resetDuringReplayEpoch = 0;
        if (!(await writeReplayEv({ type: "reset_live", schemaEpoch: resetEp }, null))) return;
      }

      // 4) 按序译码重放期间缓存的实时事件并排空队列，切回实时直写
      ctx.replaying = false;
      const buffered = ctx.replayLiveBuffer;
      ctx.replayLiveBuffer = [];
      ctx.replayLiveBytes = 0;
      for (const item of buffered) {
        if (ctx.closed || res.destroyed || res.writableEnded) return;
        if (item.seq != null && item.seq <= replay.seq) continue;
        enqueueLive(item.ev, item.seq);
      }
      if (ctx.closed || res.destroyed || res.writableEnded) return;
      await finishNativeReplay(res);
    } catch {
      cleanup();
      try { res.destroy(); } catch { /* 忽略连接销毁异常 */ }
    }
  }

  const dispose = () => {
    if (disposed) return;
    disposed = true;
    offReload();
    for (const ctx of [...nativeStreams]) {
      try {
        ctx.cleanup?.();
      } catch { /* 清理过期事件流失败不影响其他流释放 */ }
    }
    nativeStreams.clear();
  };

  return { handleNativeEventsRoute, dispose };
}
