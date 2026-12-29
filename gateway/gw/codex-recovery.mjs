// ─────────────────────────────────────────────────────────────────────
//  codex-recovery.mjs —— 超大/超限会话非破坏性分级恢复（L2）
//
//  Tier 1: 在更大压缩上限（128 MiB）+ 图片脱敏路径下尝试原地压缩；
//  Tier 2: 原地压缩不可提交时，只读提取目标/修改文件/工具结果/近期对话，
//          初始化新会话 rollout + 摘要落盘 + 模型钉选 + HistorySyncNote，
//          100% 完整保留原会话 JSONL、消息与图片。
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { CFG, log } from "./config.mjs";
import { publish } from "./bus.mjs";
import { sealSession } from "./integrity.mjs";
import { setSessionName } from "./session-meta.mjs";
import { noteManaged } from "./sessmanaged.mjs";
import { putHistorySyncNote } from "./pathnote.mjs";
import { stringifyToolOutput } from "./codex-proxy-normalize.mjs";
import { forEachLine } from "./bigfile.mjs";
import { findExistingCodexSessionFile, persistCodexTurn } from "./codex-store.mjs";
import { noteSessionCompactedVolume } from "./codex-context-volume.mjs";
import { buildDeterministicCompactionSummary } from "./codex-proxy-compact.mjs";
import { compactCodexThread, verifyCodexPolicyEcho, withCodexThreadClient } from "./codex-adapter-ops.mjs";
import { flushSessModel, patchSessionPin, peekSessionPin } from "./session-pins.mjs";
import { providerById } from "./providers.mjs";

const SID_SAFE_RE = /^[A-Za-z0-9_-]{1,80}$/;
const INLINE_B64_RE = /data:(image\/[a-z0-9.+-]+)(?:;[^,\s"']*)?;base64,([A-Za-z0-9+/=]{64,})/gi;
const WRITE_TOOL_RE = /\b(?:ApplyPatch|apply_patch|FileChange|file_change|Write|Edit|write_file|edit_file)\b/;
const MAX_READ_LINE_CHARS = 8 * 1024 * 1024;
const MAX_EXTRACTED_ENTRIES = 60;
const MAX_SUMMARY_CHARS = 6_000;

function scrubInlineImageStrings(raw) {
  if (!raw || typeof raw !== "string" || !raw.includes("data:image/")) return { text: raw, count: 0 };
  let count = 0;
  const text = raw.replace(INLINE_B64_RE, (_m, mime, b64) => {
    count++;
    const approxBytes = Math.floor((String(b64).length * 3) / 4);
    return `[image omitted: ${String(mime).toLowerCase()}, ${approxBytes} bytes]`;
  });
  return { text, count };
}

function extractTextFromContent(content) {
  if (typeof content === "string") return stringifyToolOutput(content);
  if (!Array.isArray(content)) return "";
  const parts = [];
  for (const b of content) {
    if (!b || typeof b !== "object") continue;
    if (b.type === "text" && typeof b.text === "string") parts.push(b.text);
    else if (b.type === "input_text" && typeof b.text === "string") parts.push(b.text);
    else if (b.type === "tool_use") {
      const files = [];
      if (b.input && typeof b.input === "object") {
        for (const k of ["file_path", "path", "Path", "TargetFile", "AbsolutePath"]) {
          if (typeof b.input[k] === "string" && b.input[k]) files.push(b.input[k]);
        }
        if (Array.isArray(b.input.files)) for (const f of b.input.files) if (typeof f === "string") files.push(f);
        if (Array.isArray(b.input.changes)) for (const c of b.input.changes) if (c?.path || c?.filePath) files.push(c.path || c.filePath);
      }
      parts.push(`[tool ${b.name || "call"}${files.length ? `: ${files.slice(0, 4).join(", ")}` : ""}]`);
    } else if (b.type === "tool_result") {
      const out = stringifyToolOutput(b.content);
      if (out) parts.push(`[tool_result${b.is_error ? " error" : ""}] ${out.slice(0, 300)}`);
    } else if (b.type === "image" || b.type === "input_image" || b.type === "image_url") {
      parts.push("[historical image]");
    }
  }
  return parts.join("\n").trim();
}

/** 只读流式扫描原始会话 JSONL，绝不修改原文件或图片 */
export function inspectCodexSessionForRecovery(sessionId, { sessionFile = "" } = {}) {
  const sid = String(sessionId || "").trim();
  const file = sessionFile || (sid ? findExistingCodexSessionFile(sid) : null);
  if (!file || !fs.existsSync(file)) {
    return { found: false, file: "", cwd: CFG.workspace, model: "", imageCount: 0, entries: [], modifiedFiles: [] };
  }
  let cwd = "";
  let model = "";
  let imageCount = 0;
  let firstUserEntry = null;
  const recentEntries = [];
  const modifiedFiles = new Set();

  forEachLine(file, (line) => {
    const trimmed = line.trim();
    if (!trimmed) return;
    if (trimmed.length > MAX_READ_LINE_CHARS) {
      const scrubbed = scrubInlineImageStrings(trimmed.slice(0, 65_536));
      imageCount += scrubbed.count;
      return;
    }
    const scrubbed = scrubInlineImageStrings(trimmed);
    imageCount += scrubbed.count;
    let rec;
    try { rec = JSON.parse(scrubbed.text); } catch { return; }
    if (!rec || typeof rec !== "object") return;
    if (!cwd && typeof rec.cwd === "string" && rec.cwd.trim()) cwd = rec.cwd.trim();
    const msg = rec.message && typeof rec.message === "object" ? rec.message : null;
    if (typeof msg?.model === "string" && msg.model.trim() && msg.model !== "codex") model = msg.model.trim();

    const content = msg?.content;
    if (Array.isArray(content)) {
      for (const b of content) {
        if (b && (b.type === "image" || b.type === "input_image" || b.type === "image_url")) imageCount++;
        if (b?.type === "tool_use" && WRITE_TOOL_RE.test(String(b.name || "")) && b.input && typeof b.input === "object") {
          for (const k of ["file_path", "path", "Path", "TargetFile", "AbsolutePath"]) {
            if (typeof b.input[k] === "string" && b.input[k]) modifiedFiles.add(b.input[k]);
          }
          if (Array.isArray(b.input.files)) for (const f of b.input.files) if (typeof f === "string") modifiedFiles.add(f);
          if (Array.isArray(b.input.changes)) for (const c of b.input.changes) if (c?.path || c?.filePath) modifiedFiles.add(c.path || c.filePath);
        }
      }
    }
    if (rec.isCompactSummary || rec.isMeta || rec.isSidechain) return;
    const role = rec.type === "user" || msg?.role === "user" ? "user" : (rec.type === "assistant" || msg?.role === "assistant" ? "assistant" : "");
    if (!role) return;
    const text = extractTextFromContent(content);
    if (!text) return;
    const entry = { role, text: text.slice(0, 1200) };
    if (role === "user" && !firstUserEntry) firstUserEntry = entry;
    recentEntries.push(entry);
    if (recentEntries.length > MAX_EXTRACTED_ENTRIES) recentEntries.shift();
  });

  const entries = firstUserEntry && !recentEntries.includes(firstUserEntry)
    ? [firstUserEntry, ...recentEntries.slice(-(MAX_EXTRACTED_ENTRIES - 1))]
    : recentEntries;

  return {
    found: true,
    file,
    cwd: cwd || CFG.workspace,
    model,
    imageCount,
    entries,
    modifiedFiles: [...modifiedFiles].slice(0, 30),
  };
}

export function buildOversizedRecoverySummary(inspection, originalSessionId = "") {
  const base = buildDeterministicCompactionSummary(inspection.entries || []);
  const lines = [
    base || "[Inherited conversation summary]",
    `Source session: ${originalSessionId || "unknown"} (original history & images preserved intact).`,
    ...(inspection.cwd ? [`Working directory: ${inspection.cwd}`] : []),
    ...(inspection.imageCount > 0 ? [`Omitted inline images from prior turns: ${inspection.imageCount} (kept in original session).`] : []),
    ...(inspection.modifiedFiles?.length ? [`Modified files: ${inspection.modifiedFiles.join(", ")}`] : []),
  ];
  return lines.join("\n").slice(0, MAX_SUMMARY_CHARS);
}

/**
 * 分级恢复已超限的 Codex 会话（绝不删除用户原会话与图片）：
 *   - mode="auto" (默认): 先尝试 Tier-1 原地安全压缩；不可提交时退回 Tier-2 创建继承摘要的新会话；
 *   - mode="compact": 仅执行 Tier-1 原地安全压缩；
 *   - mode="new_session": 直接执行 Tier-2 创建继承摘要的新会话。
 */
export async function recoverOversizedCodexSession({
  sessionId,
  mode = "auto",
  cwd = "",
  providerId = "",
  model = "",
  apiKey = "",
  signal = null,
  isAborted = null,
  pool = null,
  client = null,
  compactFn = null,
  sessionFile = "",
  requireEngineInit = false,
} = {}) {
  const sid = String(sessionId || "").trim();
  if (!SID_SAFE_RE.test(sid)) {
    return { ok: false, recoveredKind: "none", originalSessionId: sid, error: "invalid_session_id", message: "会话 ID 不合法。" };
  }
  const cancelledNow = () => Boolean(signal?.aborted || isAborted?.());
  if (cancelledNow()) {
    return { ok: false, recoveredKind: "none", cancelled: true, originalSessionId: sid, preservedOriginal: true, error: "aborted", message: "已取消恢复。" };
  }

  const normMode = mode === "compact" || mode === "new_session" ? mode : "auto";
  const inspected = await inspectCodexSessionForRecovery(sid, { sessionFile });
  const pin = peekSessionPin(sid);
  const effCwd = String(cwd || inspected.cwd || CFG.workspace).trim() || CFG.workspace;
  const effProviderId = String(providerId || pin?.provider || "").trim();
  const effModel = String(model || (pin?.model && pin.model !== "" ? pin.model : "") || inspected.model || "").trim();
  const summaryFallback = buildOversizedRecoverySummary(inspected, sid);

  // Tier 1: 原地安全压缩（依赖 128 MiB compact 通道 + 图片剥离）
  let compactErr = "";
  if (normMode === "auto" || normMode === "compact") {
    const runCompact = typeof compactFn === "function" ? compactFn : compactCodexThread;
    const cr = await runCompact({
      sessionId: sid,
      cwd: effCwd,
      providerId: effProviderId,
      model: effModel,
      apiKey,
      signal,
      isAborted,
      ...(pool ? { pool } : {}),
      ...(client ? { client } : {}),
    });
    if (cancelledNow() || cr?.error === "aborted") {
      return {
        ok: false, recoveredKind: "none", cancelled: true,
        originalSessionId: sid, preservedOriginal: true, error: "aborted", message: "已取消压缩恢复，原始会话未受影响。",
      };
    }
    if (cr?.ok && cr?.compacted) {
      noteSessionCompactedVolume(sid);
      return {
        ok: true,
        recoveredKind: "in_place_compacted",
        originalSessionId: sid,
        newSessionId: sid,
        cwd: effCwd,
        model: effModel,
        postTokens: cr.post ?? null,
        estimated: Boolean(cr.estimated),
        usageSource: cr.usageSource || "unknown",
        summary: cr.summary || summaryFallback,
        preservedOriginal: true,
        message: "已原地压缩上下文，可继续当前会话。",
      };
    }
    compactErr = String(cr?.error || "compact_failed");
    if (normMode === "compact") {
      return {
        ok: false,
        recoveredKind: "none",
        originalSessionId: sid,
        preservedOriginal: true,
        error: compactErr,
        message: "原地压缩未成功，原会话与图片仍完整保留。请尝试「新建会话并继承摘要」。",
      };
    }
  }

  if (cancelledNow()) {
    return { ok: false, recoveredKind: "none", cancelled: true, originalSessionId: sid, preservedOriginal: true, error: "aborted", message: "已取消恢复。" };
  }
  if (!inspected.found && !client && !requireEngineInit) {
    return {
      ok: false, recoveredKind: "none", originalSessionId: sid, preservedOriginal: true,
      error: compactErr || "session_not_found", message: "未找到原会话记录，无法创建继承摘要会话。",
    };
  }

  // Tier 2: 初始化全新会话（优先经 threadStart 创建引擎 rollout，离线单测无活客户端时优雅回落本地 UUID）
  let newSessionId = "";
  let rolloutInitialized = false;
  try {
    const startRes = await withCodexThreadClient({
      cwd: effCwd, providerId: effProviderId, model: effModel, apiKey,
      ...(pool ? { pool } : {}), ...(client ? { client } : {}),
      skipResume: true, signal, isAborted,
    }, async (cl) => {
      const thRes = await cl.threadStart({ cwd: effCwd, sandbox: "danger-full-access", approvalPolicy: "untrusted", approvalsReviewer: "user" });
      const echo = verifyCodexPolicyEcho(thRes, effCwd);
      if (!echo.ok) throw new Error(`CODEX_POLICY_ECHO_MISMATCH: thread/start (${echo.reason})`);
      const tid = String(thRes?.thread?.id || thRes?.threadId || "").trim();
      if (!tid) throw new Error("codex thread/start returned no thread id");
      return tid;
    });
    if (startRes) {
      newSessionId = startRes;
      rolloutInitialized = true;
    }
  } catch (err) {
    if (cancelledNow()) {
      return { ok: false, recoveredKind: "none", cancelled: true, originalSessionId: sid, preservedOriginal: true, error: "aborted", message: "已取消恢复。" };
    }
    if (requireEngineInit || client) {
      return {
        ok: false, recoveredKind: "none", originalSessionId: sid, preservedOriginal: true,
        error: String(err?.message || err), message: `创建新会话失败（原会话已保留）：${String(err?.message || err)}`,
      };
    }
    log(`[codex-recovery] 无法连接引擎初始化 rollout，回落本地新会话摘要落盘: ${err?.message || err}`);
  }

  if (!newSessionId) newSessionId = crypto.randomUUID();
  if (newSessionId === sid) newSessionId = crypto.randomUUID();

  const summary = summaryFallback;
  const saved = persistCodexTurn({
    cwd: effCwd,
    sessionId: newSessionId,
    userText: `[继承自原会话 ${sid.slice(0, 8)} 的上下文摘要]\n${summary}`,
    assistantText: "已继承原会话的目标、修改文件与近期结论（原会话和历史图片已完整保留在原会话中）。请继续发送下一步指令。",
    model: effModel || "codex",
    engineThreadId: newSessionId,
  });
  const recoveredTitle = `继承摘要 · ${sid.slice(0, 8)}`;
  noteManaged(newSessionId);
  if (saved?.file) {
    try { sealSession(newSessionId, saved.file); } catch { /* 封签失败不阻断已落盘的新会话 */ }
  }
  setSessionName(newSessionId, recoveredTitle);
  putHistorySyncNote(newSessionId, `Inherited summary from oversized session ${sid} (original images preserved in ${sid}; do not ask for or expect omitted base64 images):\n${summary}`);

  const pinPatch = {
    ...(effProviderId && providerById(effProviderId) ? { provider: effProviderId } : {}),
    ...(effModel ? { model: effModel } : (pin?.model !== undefined ? { model: pin.model } : {})),
    ...(pin?.effort !== undefined ? { effort: pin.effort } : {}),
  };
  if (Object.keys(pinPatch).length > 0) {
    patchSessionPin(newSessionId, pinPatch, effProviderId || undefined);
    flushSessModel();
  }
  noteSessionCompactedVolume(newSessionId);
  publish({ type: "sessions_changed", op: "recover", ids: [newSessionId] });

  return {
    ok: true,
    recoveredKind: "inherited_new_session",
    originalSessionId: sid,
    newSessionId,
    cwd: effCwd,
    model: effModel,
    title: recoveredTitle,
    summary,
    imageCount: inspected.imageCount,
    rolloutInitialized,
    preservedOriginal: true,
    ...(compactErr ? { priorCompactError: compactErr } : {}),
    message: "已创建继承摘要的新会话，原会话及全部历史图片已完整保留。",
  };
}
