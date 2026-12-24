// ─────────────────────────────────────────────────────────────────────
//  acp-events.mjs —— ACP 事件流翻译主入口（工具协议与副作用委托 acp-tools.mjs / acp-side-effects.mjs）
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import { log } from "./config.mjs";
import { TOOL_OUT_MAX } from "./acp-proc.mjs";
import {
  acpTextOf,
  acpToGuardInput,
  acpToolGroups,
  appendAgMarkSegment,
  classifyAcpTool,
  ensureTurnSegments,
  extractAcpUsage,
  isAcpAllowAlwaysOpt,
  isAcpCanceledToolOutput,
  isAcpDeviceTool,
  isAcpHumanTool,
  isAcpMcpTool,
  isAcpRejectOpt,
  isAcpToolAllowed,
  isAcpToolDisallowed,
  mapAcpModeToUi,
  mapUiModeToAcp,
  mergeToolOutput,
  patchToolSegmentMeta,
  pickAcpAllowOption,
  pushTextSegment,
  pushThinkingSegment,
  pushToolSegment,
  resolveAcpToolName,
  shouldOpenIdleBurst,
} from "./acp-tools.mjs";
import {
  captureSubagentSenders,
  emitToolResult,
  ensureAcpToolStarted,
  trackAcpToolSideEffects,
} from "./acp-side-effects.mjs";

export {
  acpTextOf,
  acpToGuardInput,
  acpToolGroups,
  appendAgMarkSegment,
  captureSubagentSenders,
  classifyAcpTool,
  emitToolResult,
  ensureTurnSegments,
  extractAcpUsage,
  isAcpAllowAlwaysOpt,
  isAcpCanceledToolOutput,
  isAcpDeviceTool,
  isAcpHumanTool,
  isAcpMcpTool,
  isAcpRejectOpt,
  isAcpToolAllowed,
  isAcpToolDisallowed,
  mapAcpModeToUi,
  mapUiModeToAcp,
  mergeToolOutput,
  pickAcpAllowOption,
  resolveAcpToolName,
  shouldOpenIdleBurst,
};

/**
 * 将 ACP `session/update` 通知翻译为 HachiNeo 前端 SSE 事件并累积本轮状态。
 */
export function translateAcpUpdate(params, state, emit) {
  if (params?.sessionId && state?.sessionId && String(params.sessionId) !== String(state.sessionId)) return;
  const upd = params?.update || params || {};
  const kind = upd.sessionUpdate || upd.type || "";

  // 可用斜杠命令列表在会话初始化阶段就会发来，不受 promptSent 限制
  if (kind === "available_commands_update") {
    const cmds = Array.isArray(upd.availableCommands) ? upd.availableCommands : [];
    if (cmds.length) state.onCommands?.(cmds);
    return;
  }

  // 恢复会话时 agy 会把历史消息重放成 update（整条 agent_message 和各类 chunk）：
  // prompt 还没发出去之前到的事件都是历史，不算这一轮，不累积也不转给界面，
  // 同时把重放期间见过的 toolCallId 记入 knownToolIds，防止异步拖尾更新串进下一轮；
  // 重放消息的 messageId 也记下来，prompt 发出后迟到的同 id 重放照样丢弃（B3）
  const isReplayTextKind = kind === "agent_message" || kind === "agent_message_chunk" || kind === "text_delta"
    || kind === "agent_thought" || kind === "agent_thought_chunk" || kind === "thinking_delta";
  if (state.promptSent === false) {
    // 复用常驻进程不存在 session/load 历史重放：前置 set_config_option/set_mode 期间到达的实时 user_message 唤醒信封必须照常捕获（P1-6）
    if (state.reusedNoReplay && (kind === "user_message" || kind === "user_message_chunk")) {
      captureSubagentSenders(acpTextOf(upd.content ?? upd.summary ?? upd.text), state, {
        resetAfter: kind === "user_message",
        msgId: upd.messageId ? String(upd.messageId) : "",
      });
      return;
    }
    state.replaySeenAt = Date.now();
    if (isReplayTextKind && upd.messageId) {
      (state.replayMessageIds ||= new Set()).add(String(upd.messageId));
    }
    if (kind === "tool_call" || kind === "tool_call_update") {
      const tid = String(upd.toolCallId || upd.id || "");
      if (tid) state.knownToolIds?.add(tid);
    }
    return;
  }

  // prompt 发出后才到的、prompt 前已见过的重放：按 messageId 丢弃（B3）
  const replayIds = state.replayMessageIds;
  const updMsgId = upd.messageId ? String(upd.messageId) : "";
  if (updMsgId && replayIds?.has(updMsgId) && isReplayTextKind) {
    return;
  }

  // 同一条消息整条与 chunk 双发时的去重账本（B1/B2）：按 messageId 记
  // 「整条已采用 → 后到的同文 chunk 跳过」「chunk 已累积 → 后到的同文整条跳过/只补差额」
  const fullTextIds = (state.fullTextIds ||= new Set());
  const chunkTextById = (state.chunkTextById ||= new Map());
  const fullThinkingIds = (state.fullThinkingIds ||= new Set());
  const chunkThinkingById = (state.chunkThinkingById ||= new Map());

  if (kind === "agent_message_chunk" || kind === "text_delta") {
    const text = acpTextOf(upd.content ?? upd.summary ?? upd.text);
    if (text) {
      if (updMsgId && fullTextIds.has(updMsgId)) return; // 整条已采用，这条 chunk 是重复投递
      if (updMsgId) chunkTextById.set(updMsgId, (chunkTextById.get(updMsgId) || "") + text);
      state.text += text;
      state.segText = (state.segText || "") + text;
      pushTextSegment(state, text);
      state.lastOutputAt = Date.now();
      emit({ type: "text_delta", text });
    }
    return;
  }
  // 整条消息（v2 风格 upsert，不走 chunk；旧草稿的字段名叫 summary）：
  // 有独立 messageId 且该 id 此前无流式分片（chunkAcc === ""）时，先核对本段 segText 防「无 id chunk + 有 id 整条」重复（S-3/P2-4），
  // 确认未发过则代表新一轮/工具调用后的新一段回复，直接追加（C-04）；仅当无 messageId 时才保留 if (!state.text) 防重复。
  if (kind === "agent_message") {
    const text = acpTextOf(upd.content ?? upd.summary ?? upd.text);
    log(`[agy-acp] agent_message messageId=${upd.messageId || "-"} text=${(text || "").slice(0, 60).replace(/\n/g, " ")}`);
    if (!text) return;
    if (updMsgId) {
      if (fullTextIds.has(updMsgId)) return;
      const chunkAcc = chunkTextById.get(updMsgId) || "";
      if (chunkAcc === text) { fullTextIds.add(updMsgId); return; } // chunk 已把整条送完了
      if (chunkAcc && text.startsWith(chunkAcc)) { // 整条比已收 chunk 多：只补没收到的差额
        const rest = text.slice(chunkAcc.length);
        if (rest) { state.text += rest; state.segText = (state.segText || "") + rest; pushTextSegment(state, rest); state.lastOutputAt = Date.now(); emit({ type: "text_delta", text: rest }); }
        fullTextIds.add(updMsgId);
        return;
      }
      if (chunkAcc && chunkAcc.startsWith(text)) { fullTextIds.add(updMsgId); return; } // 整条是已收 chunk 的前缀
      fullTextIds.add(updMsgId);
      if (!chunkAcc) {
        const seg = state.segText || "";
        if (seg && (seg === text || seg.endsWith(text))) return;
        state.text += text;
        state.segText = seg + text;
        pushTextSegment(state, text);
        state.lastOutputAt = Date.now();
        emit({ type: "text_delta", text });
        return;
      }
    }
    if (!state.segText) {
      state.text += text;
      state.segText = text;
      pushTextSegment(state, text);
      state.lastOutputAt = Date.now();
      emit({ type: "text_delta", text });
    }
    return;
  }

  if (kind === "agent_thought_chunk" || kind === "thinking_delta") {
    const text = acpTextOf(upd.content ?? upd.summary ?? upd.text);
    if (text) {
      if (updMsgId && fullThinkingIds.has(updMsgId)) return;
      if (updMsgId) chunkThinkingById.set(updMsgId, (chunkThinkingById.get(updMsgId) || "") + text);
      state.thinking += text;
      state.segThinking = (state.segThinking || "") + text;
      pushThinkingSegment(state, text);
      state.lastOutputAt = Date.now();
      emit({ type: "thinking_delta", text });
    }
    return;
  }
  if (kind === "agent_thought") {
    const text = acpTextOf(upd.content ?? upd.summary ?? upd.text);
    if (!text) return;
    if (updMsgId) {
      if (fullThinkingIds.has(updMsgId)) return;
      const chunkAcc = chunkThinkingById.get(updMsgId) || "";
      if (chunkAcc === text) { fullThinkingIds.add(updMsgId); return; }
      if (chunkAcc && text.startsWith(chunkAcc)) {
        const rest = text.slice(chunkAcc.length);
        if (rest) { state.thinking += rest; state.segThinking = (state.segThinking || "") + rest; pushThinkingSegment(state, rest); state.lastOutputAt = Date.now(); emit({ type: "thinking_delta", text: rest }); }
        fullThinkingIds.add(updMsgId);
        return;
      }
      if (chunkAcc && chunkAcc.startsWith(text)) { fullThinkingIds.add(updMsgId); return; }
      fullThinkingIds.add(updMsgId);
      if (!chunkAcc) {
        const seg = state.segThinking || "";
        if (seg && (seg === text || seg.endsWith(text))) return;
        state.thinking += text;
        state.segThinking = seg + text;
        pushThinkingSegment(state, text);
        state.lastOutputAt = Date.now();
        emit({ type: "thinking_delta", text });
        return;
      }
    }
    if (!state.segThinking) {
      state.thinking += text;
      state.segThinking = text;
      pushThinkingSegment(state, text);
      state.lastOutputAt = Date.now();
      emit({ type: "thinking_delta", text });
    }
    return;
  }

  if (kind === "tool_call") {
    const id = String(upd.toolCallId || upd.id || crypto.randomBytes(6).toString("hex"));
    // 已在历史 jsonl 或前置重放中见过的旧工具 ID：直接丢弃，杜绝历史工具卡重复弹出
    if (state.knownToolIds?.has(id) && !state.tools.has(id)) return;
    state.lastPhaseResetAt = Date.now();
    const input = upd.rawInput && typeof upd.rawInput === "object"
      ? upd.rawInput
      : (upd.input && typeof upd.input === "object" ? upd.input : {});
    const existing = state.tools.get(id);
    if (existing) {
      let changed = false;
      if (upd.title) existing.rawTitle = String(upd.title);
      if (upd.name) existing.rawName = String(upd.name);
      if (upd.kind) existing.kind = String(upd.kind);
      if (Object.keys(input).length) { existing.input = { ...existing.input, ...input }; changed = true; }
      const nextName = resolveAcpToolName({
        title: upd.title ?? existing.rawTitle,
        name: upd.name ?? existing.rawName,
        kind: upd.kind ?? existing.kind,
      }, existing.input);
      if (nextName && existing.name !== nextName) { existing.name = nextName; changed = true; }
      if (upd.status && existing.status !== upd.status && !existing.done) { existing.status = upd.status; changed = true; }
      if (changed && !existing.done) patchToolSegmentMeta(state, existing);
      if (!existing.done) ensureAcpToolStarted(existing, state, emit);
      if (changed && !existing.done) {
        if (!existing._resumeBaseline && existing.input?.Recipient) trackAcpToolSideEffects("update", existing, state, emit);
        emit({ type: "tool_update", id, name: existing.name, input: existing.input, status: existing.status });
      }
      return;
    }
    state.segText = "";
    state.segThinking = "";
    const name = resolveAcpToolName(upd, input);
    const rec = { id, name, rawTitle: upd.title ? String(upd.title) : "", rawName: upd.name ? String(upd.name) : "", kind: upd.kind ? String(upd.kind) : "", input, status: upd.status || "pending", output: "", isError: false, cancelled: false, done: false, sideEffectStarted: false, startedAt: Date.now() };
    state.tools.set(id, rec);
    pushToolSegment(state, rec);
    emit({ type: "tool_use", id, name, ...(rec.rawName ? { rawName: rec.rawName } : {}), ...(rec.kind ? { kind: rec.kind } : {}), input });
    ensureAcpToolStarted(rec, state, emit);
    // 部分实现会在 tool_call 上直接带终态
    const st0 = String(upd.status || "").toLowerCase();
    if (st0 === "completed" || st0 === "failed" || st0 === "error" || st0 === "cancelled" || st0 === "canceled") {
      const out0 = acpTextOf(upd.content ?? upd.rawOutput ?? upd.output);
      if (out0) rec.output = mergeToolOutput(rec.output, out0);
      const wasStoppedBg0 = !!(state.stoppedBgToolIds?.has(id) && isAcpCanceledToolOutput(rec.output));
      rec.cancelled = st0 === "cancelled" || st0 === "canceled" || wasStoppedBg0;
      rec.isError = !rec.cancelled && (st0 === "failed" || st0 === "error");
      emitToolResult(rec, emit, state);
    }
    return;
  }

  if (kind === "tool_call_update") {
    const id = String(upd.toolCallId || upd.id || "");
    if (!id) return;
    if (state.knownToolIds?.has(id) && !state.tools.has(id)) return;
    let prev = state.tools.get(id);
    let changed = false;
    if (!prev) {
      state.segText = "";
      state.segThinking = "";
      const input = upd.rawInput && typeof upd.rawInput === "object"
        ? upd.rawInput
        : (upd.input && typeof upd.input === "object" ? upd.input : {});
      const name = resolveAcpToolName(upd, input);
      prev = { id, name, rawTitle: upd.title ? String(upd.title) : "", rawName: upd.name ? String(upd.name) : "", kind: upd.kind ? String(upd.kind) : "", input, status: upd.status || "in_progress", output: "", isError: false, cancelled: false, done: false, sideEffectStarted: false, startedAt: Date.now() };
      state.tools.set(id, prev);
      pushToolSegment(state, prev);
      emit({ type: "tool_use", id, name, ...(prev.rawName ? { rawName: prev.rawName } : {}), ...(prev.kind ? { kind: prev.kind } : {}), input });
      ensureAcpToolStarted(prev, state, emit);
    } else {
      if (upd.title) prev.rawTitle = String(upd.title);
      if (upd.name) prev.rawName = String(upd.name);
      if (upd.kind) prev.kind = String(upd.kind);
      if (upd.rawInput && typeof upd.rawInput === "object" && Object.keys(upd.rawInput).length) {
        prev.input = { ...prev.input, ...upd.rawInput };
        changed = true;
      } else if (upd.input && typeof upd.input === "object" && Object.keys(upd.input).length) {
        prev.input = { ...prev.input, ...upd.input };
        changed = true;
      }
      if (upd.title || upd.name || changed) {
        const nextName = resolveAcpToolName({
          title: upd.title ?? prev.rawTitle,
          name: upd.name ?? prev.rawName,
          kind: upd.kind ?? prev.kind,
        }, prev.input);
        if (nextName && nextName !== prev.name) { prev.name = nextName; changed = true; }
      }
    }
    const st = String(upd.status || "").toLowerCase();
    const terminal = st === "completed" || st === "failed" || st === "error" || st === "cancelled" || st === "canceled";
    const wasDone = !!prev.done;
    if (upd.status && upd.status !== prev.status && (!wasDone || (terminal && (st === "cancelled" || st === "canceled") && prev.isError && !prev.cancelled))) {
      prev.status = upd.status;
      changed = true;
    }
    if (changed && !wasDone) patchToolSegmentMeta(state, prev);
    const out = acpTextOf(upd.content ?? upd.rawOutput ?? upd.output);
    if (out) {
      const merged = mergeToolOutput(prev.output, out);
      if (merged !== prev.output) { prev.output = merged; changed = true; }
    }
    if (!prev.done) ensureAcpToolStarted(prev, state, emit);
    if (terminal) {
      const wasStoppedBg = !!(state.stoppedBgToolIds?.has(id) && isAcpCanceledToolOutput(prev.output));
      const nextCancelled = st === "cancelled" || st === "canceled" || wasStoppedBg;
      const nextIsError = !nextCancelled && (st === "failed" || st === "error");
      // 已终态工具不再重复发射 tool_result；仅保留 failed → cancelled 二次纠回（P2-8）
      if (!wasDone || (nextCancelled && prev.isError && !prev.cancelled)) {
        prev.cancelled = nextCancelled;
        prev.isError = nextIsError;
        emitToolResult(prev, emit, state);
      }
    } else if (changed && !prev.done) {
      if ((!prev.bgTaskId && prev.output) || (!prev._resumeBaseline && prev.input?.Recipient)) trackAcpToolSideEffects("update", prev, state, emit);
      const fullOut = String(prev.output || "");
      const clippedOut = fullOut.length > TOOL_OUT_MAX ? fullOut.slice(-TOOL_OUT_MAX) : fullOut;
      emit({
        type: "tool_update",
        id: prev.id,
        name: prev.name,
        input: prev.input,
        status: prev.bgTaskId ? "background" : prev.status,
        ...(prev.bgTaskId ? { bgTaskId: prev.bgTaskId } : {}),
        ...(clippedOut ? { output: clippedOut } : {}),
      });
    }
    return;
  }

  if (kind === "plan" && Array.isArray(upd.entries)) {
    emit({
      type: "tasks",
      sessionId: state.sessionId || null,
      tasks: upd.entries
        .filter((e) => e && typeof e === "object")
        .map((e, idx) => ({
          id: String(idx + 1),
          subject: String(e.content || e.title || ""),
          status: e.status === "completed" ? "completed" : e.status === "in_progress" ? "in_progress" : "pending",
        })),
    });
    return;
  }

  if (kind === "usage" || kind === "usage_update" || upd.usage) {
    const nextUsage = extractAcpUsage(upd.usage || upd, state.usage, { isTurnTotal: false, ignoreWindow: !!state.ignoreAgentWindow });
    if (nextUsage && (nextUsage.context_tokens > 0 || nextUsage.output_tokens > 0 || nextUsage.context_window > 0)) {
      state.usage = nextUsage;
      // /compact 轮次里 agy 发的 usage_update 往往是「生成压缩摘要那次 LLM 调用」的输入+缓存+输出总量（反而略高于压缩前）；
      // 先暂存到 state.usage，等回合结束后校验/修正再发给前端，避免压缩进行中上下文条瞬间爆红。
      if (!state.isCompact || state.sawCompacted) {
        if (state.usage.context_tokens > 0 || state.usage.context_window > 0) {
          emit({
            type: "usage",
            ...(state.usage.context_tokens > 0 ? { contextTokens: state.usage.context_tokens } : {}),
            ...(state.usage.context_window > 0 ? { contextWindow: state.usage.context_window } : {}),
            outputTokens: state.usage.output_tokens,
          });
        }
      }
      if (state.usage.output_tokens > 0) emit({ type: "run_tokens", out: state.usage.output_tokens });
    }
    return;
  }

  if (kind === "current_mode_update" && upd.currentModeId) {
    const mapped = mapAcpModeToUi(upd.currentModeId);
    // 客户端处于「全部放行」时（由 onRequest 自动批准实现），不要被服务端回传的 default / accept-edits 覆盖掉界面状态
    if (mapped && !(state.permMode === "bypassPermissions" && mapped !== "bypassPermissions")) {
      emit({ type: "perm_mode", mode: mapped });
    }
    return;
  }

  if (kind === "compaction_update") {
    const st = String(upd.status || upd.phase || "").toLowerCase();
    const pre = Number(upd.preTokens ?? upd.pre_tokens ?? upd.beforeTokens ?? 0) || null;
    const post = Number(upd.postTokens ?? upd.post_tokens ?? upd.afterTokens ?? 0) || null;
    if (st === "completed" || st === "done" || st === "finished" || post != null) {
      if (post && post > 0) {
        state.usage = { ...(state.usage || {}), context_tokens: post };
      }
      state.sawCompacted = true;
      emit({ type: "compacted", trigger: upd.trigger || "", pre, post });
    } else {
      emit({ type: "compacting" });
    }
    return;
  }

  if (kind === "notice") {
    const text = acpTextOf(upd.message ?? upd.text ?? upd.content).trim();
    if (text) emit({ type: "note", key: "acp-notice-" + String(upd.id || "0"), text: text.slice(0, 1200) });
    return;
  }

  if (kind === "user_message" || kind === "user_message_chunk") {
    captureSubagentSenders(acpTextOf(upd.content ?? upd.summary ?? upd.text), state, {
      resetAfter: kind === "user_message",
      msgId: updMsgId,
    });
    return;
  }

  // 已知但有意忽略的种类（不回显、不影响本轮正文），之外的记进日志：
  // 真机上 agy 发来新种类时，日志里能直接看到名字，不用再猜
  const IGNORED = new Set(["config_option_update", "session_info_update", "compaction_summary_chunk", "permission_confirmation"]);
  if (!IGNORED.has(kind)) log(`[agy-acp] 未识别的 update 种类：${kind}`);
}
