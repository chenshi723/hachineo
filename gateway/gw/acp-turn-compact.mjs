// ─────────────────────────────────────────────────────────────────────
//  acp-turn-compact.mjs —— /compact 压缩上下文校准、回合终态收尾与一次性落盘门闩
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import { tz } from "./config.mjs";
import { findExistingAcpSessionFile, persistAcpAssistantOnly, persistAcpTurn } from "./acp-store.mjs";
import { emitToolResult, extractAcpUsage, isAcpCanceledToolOutput } from "./acp-events.mjs";

/** P1-17：54 分钟闲置压缩冷启时 poolEntry 为 null，回读传入的 preCompactCtx 或会话尾部 context_tokens */
export function resolvePreCompactContext({ isCompactCmd, activeSessionId, poolEntry, run }) {
  let preCompactCtx = Number(poolEntry?.lastContextTokens) || Number(run?.preCompactCtx) || 0;
  if (!isCompactCmd || preCompactCtx || !activeSessionId) return preCompactCtx;
  try {
    const sf = findExistingAcpSessionFile(activeSessionId);
    if (!sf) return 0;
    const st = fs.statSync(sf);
    const tailCap = Math.min(st.size, 256 << 10);
    if (tailCap <= 0) return 0;
    const fd = fs.openSync(sf, "r");
    try {
      const b = Buffer.allocUnsafe(tailCap);
      const n = fs.readSync(fd, b, 0, tailCap, st.size - tailCap);
      const ls = b.subarray(0, n).toString("utf8").split("\n").reverse();
      for (const l of ls) {
        if (!l.includes('"usage"')) continue;
        try {
          const j = JSON.parse(l);
          const u = j?.message?.usage || j?.usage;
          const ct = Number(u?.context_tokens) || ((Number(u?.input_tokens) || 0) + (Number(u?.cache_read_input_tokens) || 0) + (Number(u?.cache_creation_input_tokens) || 0));
          if (ct > 0) { preCompactCtx = ct; break; }
        } catch { /* 跳过损坏 JSONL 行 */ }
      }
    } finally { fs.closeSync(fd); }
  } catch { /* 回读历史上下文失败时退化为未知 */ }
  return preCompactCtx;
}

/** 补采 promptRes.usage 并执行 /compact 压缩确认与下界校准，返回 { stopReason, compactConfirmed, compactEstimated } */
export function reconcilePostTurnUsageAndCompact(ctx, { promptRes, isCompactCmd, preCompactCtx }) {
  const { state, emit, run } = ctx;
  if (promptRes?.usage) {
    const hadCtx = Number(state.usage?.context_tokens) > 0;
    const mergedUsage = extractAcpUsage(promptRes.usage, state.usage, { isTurnTotal: true, ignoreWindow: !!state.ignoreAgentWindow });
    if (mergedUsage) {
      state.usage = mergedUsage;
      if (!hadCtx && (!isCompactCmd || state.sawCompacted) && state.usage.context_tokens > 0) {
        emit({
          type: "usage",
          contextTokens: state.usage.context_tokens,
          ...(state.usage.context_window > 0 ? { contextWindow: state.usage.context_window } : {}),
          outputTokens: state.usage.output_tokens,
        });
      }
      if (state.usage.output_tokens > 0) emit({ type: "run_tokens", out: state.usage.output_tokens });
    }
  }

  const stopReason = promptRes?.stopReason || "end_turn";
  let compactConfirmed = state.sawCompacted;
  let compactEstimated = false;
  if (isCompactCmd && !state.sawCompacted) {
    const hasBody = !!(state.text || state.tools.size);
    const postCtx = Number(state.usage?.context_tokens) || null;
    const outTok = Number(state.usage?.output_tokens) || 0;
    const emitCtxUsage = (ctxVal) => {
      if (!(ctxVal > 0)) return;
      emit({
        type: "usage",
        contextTokens: ctxVal,
        ...(state.usage?.context_window > 0 ? { contextWindow: state.usage.context_window } : {}),
        outputTokens: outTok,
      });
    };
    if (preCompactCtx > 0 && postCtx != null && postCtx < preCompactCtx) {
      compactConfirmed = true;
      emitCtxUsage(postCtx);
      emit({ type: "compacted", trigger: run?.auto ? "auto" : "manual", pre: preCompactCtx, post: postCtx });
    } else if (!hasBody && stopReason === "end_turn" && outTok > 0 && !(preCompactCtx > 0 && outTok >= preCompactCtx)) {
      compactConfirmed = true;
      compactEstimated = true;
      state.usage = { ...(state.usage || {}), context_tokens: outTok };
      emitCtxUsage(outTok);
      emit({
        type: "compacted",
        trigger: run?.auto ? "auto" : "manual",
        pre: preCompactCtx > 0 ? preCompactCtx : null,
        post: outTok,
        estimated: true,
      });
    } else {
      if (postCtx != null && postCtx > 0) emitCtxUsage(postCtx);
      emit({
        type: "note",
        key: "acp-compact-unverified",
        text: tz("压缩未确认：上下文没有下降（压缩前 {pre}，压缩后 {post}），请重试 /compact 或换新会话。", {
          pre: preCompactCtx > 0 ? String(preCompactCtx) : "未知",
          post: postCtx != null ? String(postCtx) : "未知",
        }),
      });
    }
  }
  return { stopReason, compactConfirmed, compactEstimated };
}

/** 回合结束时补发未终态工具卡结果，并纠正 agy 取消时误标 failed 的工具为 cancelled */
export function settleUnfinishedTurnTools(state, emit, turnCancelled) {
  for (const tool of state.tools.values()) {
    if (!tool.done) {
      const st = String(tool.status || "").toLowerCase();
      tool.cancelled = turnCancelled || st === "cancelled" || st === "canceled";
      tool.isError = !tool.cancelled && (st === "failed" || st === "error");
      if (tool.cancelled && !tool.output) tool.output = "（已中断）";
      emitToolResult(tool, emit, state);
    } else if (turnCancelled && !tool.cancelled && tool.isError && isAcpCanceledToolOutput(tool.output)) {
      tool.cancelled = true;
      tool.isError = false;
      emitToolResult(tool, emit, state);
    }
  }
  for (const tid of state.tools.keys()) state.knownToolIds.add(tid);
}

/** 回合持久化一次性门闩：正常完成、异常中断与强停共用同一尝试闩，确保整轮落盘尝试至多一次 */
export function createTurnPersistLatch({ cwd, prompt, displayPrompt, t0, run, state, emit, getSessionId, getFallbackModel }) {
  let persisted = false;
  const userText = displayPrompt != null ? displayPrompt : prompt;
  const writeBase = (sessionId, activeModel, durationMs, interrupted) => ({
    cwd, sessionId, assistantText: state.text, thinking: state.thinking,
    tools: [...state.tools.values()], segments: state.segments,
    model: activeModel, usage: state.usage, durationMs, interrupted,
  });

  return {
    get persisted() { return persisted; },
    persistInterrupted(reasonMsg) {
      const sid = getSessionId();
      if (persisted || !sid || !state.promptSent) return false;
      persisted = true;
      for (const tool of state.tools.values()) {
        if (!tool.done) {
          tool.cancelled = !!run?.aborted;
          tool.isError = !run?.aborted;
          if (!tool.output) tool.output = run?.aborted ? "（已中断）" : `（回合异常中断：${reasonMsg}）`;
          emitToolResult(tool, emit, state);
        } else if (run?.aborted && !tool.cancelled && tool.isError && isAcpCanceledToolOutput(tool.output)) {
          tool.cancelled = true;
          tool.isError = false;
          emitToolResult(tool, emit, state);
        }
        state.knownToolIds.add(tool.id);
      }
      const isCompactCmd = !run?.peer && /^\/compact(?:\s|$)/i.test(String(prompt || "").trim());
      const base = writeBase(sid, getFallbackModel(), Date.now() - t0, !run?.retired);
      if (run?.auto === "bg") persistAcpAssistantOnly(base);
      else if (!isCompactCmd || state.text || state.tools.size) {
        persistAcpTurn({ ...base, userText, existingUserUuid: state.persistedUserUuid || null });
      }
      return true;
    },
    persistCompleted({ activeModel, turnCancelled, durationMs, isCompactCmd, isBgWake, compactConfirmed, compactEstimated, preCompactCtx }) {
      const sid = getSessionId();
      if (persisted || !sid) return false;
      persisted = true;
      const base = writeBase(sid, activeModel, durationMs, turnCancelled && !run?.retired);
      if (isBgWake) persistAcpAssistantOnly(base);
      else if (!isCompactCmd || state.text || state.tools.size) {
        persistAcpTurn({ ...base, userText, existingUserUuid: state.persistedUserUuid || null });
      } else if (compactConfirmed && state.usage?.context_tokens > 0) {
        // C7：只有确认压缩已生效时才记“已压缩”摘要；未确认时不写这条，免得会话历史里留假记录。
        const postStr = (compactEstimated ? "~" : "") + state.usage.context_tokens.toLocaleString();
        persistAcpAssistantOnly({
          cwd, sessionId: sid, thinking: "", tools: [], segments: [],
          assistantText: preCompactCtx > 0
            ? `上下文已压缩：${preCompactCtx.toLocaleString()} → ${postStr} tokens`
            : `上下文已压缩（摘要约 ${state.usage.context_tokens.toLocaleString()} tokens）`,
          model: activeModel, usage: state.usage, durationMs, compactNotice: true,
        });
      }
      return true;
    },
  };
}
