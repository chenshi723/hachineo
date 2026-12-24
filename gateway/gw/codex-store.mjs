// ─────────────────────────────────────────────────────────────────────
//  codex-store.mjs —— Codex 会话 JSONL 路径编码与回合落盘（L1）
//
//  与 sessions.mjs / session-meta.mjs / transcript.mjs 统一 JSONL 契约：
//    · 落盘至 PATHS.projects（Codex 模式下为 ~/.codex/projects/<slug>/<sid>.jsonl）
//    · 严禁导入任何 acp*/agy* 模块（遵守 gw-lint 规则 #5 隔离墙）
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG, PATHS, log } from "./config.mjs";
import { projectSlug } from "./project-dir.mjs";

export const CODEX_TOOL_OUT_MAX = 128 * 1024;

/** 将工作目录编码为会话项目目录名（先 realpathSync 统一 /sdcard、/data/data 软链别名） */
export function encodeCodexProjectDir(cwd) {
  let p = String(cwd || CFG.workspace || CFG.home);
  try { p = fs.realpathSync(p); }
  catch { /* 目录尚不存在或无法 realpath 时保留原始路径编码 */ }
  return projectSlug(p);
}

/** 查找已有会话 jsonl 文件（跨项目目录扫描，避免软链别名分裂写双份 .jsonl） */
export function findExistingCodexSessionFile(sessionId) {
  if (!sessionId) return null;
  const want = `${sessionId}.jsonl`;
  try {
    for (const d of fs.readdirSync(PATHS.projects)) {
      const f = path.join(PATHS.projects, d, want);
      try { if (fs.statSync(f).isFile()) return f; } catch { /* 跳过无效项 */ }
    }
  } catch { /* 项目根目录尚不存在或不可读时返回 null */ }
  return null;
}

/** 构造本次 Codex 会话的本地 jsonl 落盘路径 */
export function codexSessionFile(cwd, sessionId) {
  const existing = findExistingCodexSessionFile(sessionId);
  if (existing) return existing;
  const rawP = String(cwd || CFG.workspace || CFG.home);
  const rawEnc = rawP.replace(/[^A-Za-z0-9]/g, "-");
  const enc = encodeCodexProjectDir(rawP);
  if (rawEnc !== enc && rawEnc.length <= 250) {
    const legacy = path.join(PATHS.projects, rawEnc, `${sessionId}.jsonl`);
    try { if (fs.existsSync(legacy)) return legacy; } catch { /* 忽略探测异常 */ }
  }
  const dir = path.join(PATHS.projects, enc);
  fs.mkdirSync(dir, { recursive: true });
  return path.join(dir, `${sessionId}.jsonl`);
}

const LAST_UUID_TAIL_BYTES = 512 * 1024;
const LAST_UUID_MAX_BYTES = 8 * 1024 * 1024;

/** 从已有会话 JSONL 尾部解析最后一条合法记录的 uuid，供跨回合 parentUuid 串联 */
export function readLastRecordUuid(file) {
  if (!file) return null;
  let fd = -1;
  try {
    const st = fs.statSync(file);
    if (!st.isFile() || st.size <= 0) return null;
    fd = fs.openSync(file, "r");
    let win = Math.min(st.size, LAST_UUID_TAIL_BYTES);
    while (win <= st.size) {
      const start = st.size - win;
      const buf = Buffer.alloc(win);
      const n = fs.readSync(fd, buf, 0, win, start);
      const text = buf.subarray(0, n).toString("utf8");
      const lines = text.split("\n");
      const firstIdx = start > 0 ? 1 : 0;
      for (let i = lines.length - 1; i >= firstIdx; i--) {
        const line = lines[i].trim();
        if (!line) continue;
        try {
          const rec = JSON.parse(line);
          if (rec && typeof rec.uuid === "string" && rec.uuid.trim()) return rec.uuid.trim();
        } catch { /* 跳过半写或损坏尾行继续前寻 */ }
      }
      if (win >= st.size || win >= LAST_UUID_MAX_BYTES) break;
      win = Math.min(st.size, Math.min(win * 2, LAST_UUID_MAX_BYTES));
    }
  } catch { /* 会话文件尚不存在或不可读时返回 null */ }
  finally {
    if (fd >= 0) {
      try { fs.closeSync(fd); } catch { /* 关闭只读句柄失败可忽略 */ }
    }
  }
  return null;
}

function appendJsonl(file, obj) {
  try {
    fs.appendFileSync(file, JSON.stringify(obj) + "\n");
  } catch (e) {
    log(`[codex-store] 写入会话记录失败 (${file}): ${e?.message || e}`);
    throw e;
  }
}

/** 按真实时间线将 segments（thinking / tool_use / text / user_inject）切分为多行 JSONL */
function persistChronologicalSegments({ file, cwd, sessionId, segments, tools, model, usage, durationMs = 0, initialParentUuid = null, interrupted = false, engineThreadId = "", engineTurnId = "", clientUserMessageId = "" }) {
  const list = Array.isArray(tools) ? tools : [];
  const toolsById = new Map();
  for (const t of list) if (t && t.id) toolsById.set(t.id, t);

  const records = [];
  let curAsst = [];
  let pendingRes = [];
  const flushAsst = () => {
    if (curAsst.length) {
      records.push({ type: "assistant", content: curAsst });
      curAsst = [];
    }
    if (pendingRes.length) {
      records.push({ type: "user", content: pendingRes });
      pendingRes = [];
    }
  };
  const hasTextBlock = () => curAsst.some((b) => b.type === "text");

  for (const seg of segments) {
    if (!seg || typeof seg !== "object") continue;
    if (seg.type === "thinking" && seg.thinking) {
      if (pendingRes.length || hasTextBlock()) flushAsst();
      curAsst.push({ type: "thinking", thinking: String(seg.thinking) });
    } else if (seg.type === "tool_use" && seg.id && seg.name) {
      if (hasTextBlock()) flushAsst();
      curAsst.push({ type: "tool_use", id: seg.id, name: seg.name, input: seg.input && typeof seg.input === "object" ? seg.input : {} });
      const t = toolsById.get(seg.id);
      const res = t
        ? {
            type: "tool_result",
            tool_use_id: seg.id,
            content: String(t.output || "").slice(0, CODEX_TOOL_OUT_MAX),
            is_error: !t.cancelled && !!t.isError,
            ...(t.cancelled ? { cancelled: true } : {}),
          }
        : {
            type: "tool_result",
            tool_use_id: seg.id,
            content: String(seg.result?.text ?? "").slice(0, CODEX_TOOL_OUT_MAX),
            is_error: !seg.result?.cancelled && !!seg.result?.is_error,
            ...(seg.result?.cancelled ? { cancelled: true } : {}),
          };
      pendingRes.push(res);
    } else if ((seg.type === "text" || seg.type === "plan") && seg.text) {
      if (pendingRes.length) flushAsst();
      curAsst.push({ type: "text", text: String(seg.text) });
    } else if (seg.type === "user_inject") {
      flushAsst();
      records.push({
        type: "user",
        content: String(seg.text || ""),
        kind: "steer",
        isSteer: true,
        ...(seg.engineTurnId || engineTurnId ? { engineTurnId: seg.engineTurnId || engineTurnId } : {}),
        ...(seg.clientUserMessageId ? { clientUserMessageId: seg.clientUserMessageId } : {}),
        ...(seg.uuid ? { uuid: seg.uuid } : {}),
        ...(seg.timestamp ? { timestamp: seg.timestamp } : {}),
      });
    }
  }
  flushAsst();

  if (!records.length) return false;
  let lastAsstIdx = -1;
  for (let i = records.length - 1; i >= 0; i--) {
    if (records[i].type === "assistant") { lastAsstIdx = i; break; }
  }
  if (interrupted && records.length > 0 && (lastAsstIdx === -1 || typeof records[records.length - 1].content === "string")) {
    records.push({ type: "assistant", content: [{ type: "text", text: "" }] });
    lastAsstIdx = records.length - 1;
  }

  let prevUuid = initialParentUuid;
  const durVal = Number(durationMs);
  const hasDur = Number.isFinite(durVal) && durVal > 0;
  for (let i = 0; i < records.length; i++) {
    const rec = records[i];
    const uuid = rec.uuid || crypto.randomUUID();
    const timestamp = rec.timestamp || new Date().toISOString();
    if (rec.type === "assistant") {
      const isFinal = i === lastAsstIdx;
      appendJsonl(file, {
        type: "assistant",
        uuid,
        parentUuid: prevUuid,
        sessionId,
        cwd,
        timestamp,
        ...(engineThreadId ? { engineThreadId } : {}),
        ...(engineTurnId ? { engineTurnId } : {}),
        ...(initialParentUuid ? { parentUserUuid: initialParentUuid } : {}),
        ...(clientUserMessageId ? { clientUserMessageId } : {}),
        ...(isFinal && hasDur ? { durationMs: Math.round(durVal) } : {}),
        ...(isFinal && interrupted ? { interrupted: true } : {}),
        message: {
          id: "codex-" + crypto.randomUUID(),
          role: "assistant",
          model: model || "codex",
          content: rec.content,
          ...(isFinal && usage ? { usage } : {}),
        },
      });
    } else {
      appendJsonl(file, {
        type: "user",
        uuid,
        parentUuid: prevUuid,
        sessionId,
        cwd,
        timestamp,
        ...(rec.kind ? { kind: rec.kind } : {}),
        ...(rec.isSteer ? { isSteer: true } : {}),
        ...(engineThreadId ? { engineThreadId } : {}),
        ...(rec.engineTurnId || engineTurnId ? { engineTurnId: rec.engineTurnId || engineTurnId } : {}),
        ...(rec.clientUserMessageId ? { clientUserMessageId: rec.clientUserMessageId } : {}),
        message: { role: "user", content: rec.content },
      });
    }
    prevUuid = uuid;
  }
  return true;
}

/**
 * 落盘用户提问（跨回合自动串联上一条记录的 parentUuid）：
 * 让新会话首轮进行中就能出现在侧栏/会话列表，切走也能随时点回，且 sessionPresence 立即判为 present。
 */
export function persistCodexUserTurn({ cwd, sessionId, userText, timestamp = null, parentUuid = undefined, engineThreadId = "", engineTurnId = "", clientUserMessageId = "", commitState = "pending" }) {
  if (!sessionId) return null;
  const file = codexSessionFile(cwd, sessionId);
  const resolvedParent = parentUuid !== undefined ? parentUuid : readLastRecordUuid(file);
  const userUuid = crypto.randomUUID();
  appendJsonl(file, {
    type: "user",
    uuid: userUuid,
    parentUuid: resolvedParent,
    sessionId,
    cwd,
    timestamp: timestamp || new Date().toISOString(),
    kind: "user",
    engineThreadId: engineThreadId || sessionId,
    ...(engineTurnId ? { engineTurnId } : {}),
    ...(clientUserMessageId ? { clientUserMessageId } : {}),
    ...(commitState ? { commitState } : {}),
    message: { role: "user", content: String(userText ?? "") },
  });
  return userUuid;
}

/**
 * 若 turn/start 失败或预启动中止，回滚尾部尚未匹配回复的孤儿用户记录，避免 JSONL 树出现悬空 user 节点。
 */
export function rollbackCodexUserTurn({ cwd, sessionId, userUuid }) {
  if (!sessionId || !userUuid) return false;
  const file = findExistingCodexSessionFile(sessionId) || (() => {
    const p = codexSessionFile(cwd, sessionId);
    return fs.existsSync(p) ? p : null;
  })();
  if (!file) return false;
  try {
    const raw = fs.readFileSync(file, "utf8");
    const trimmed = raw.replace(/\n+$/, "");
    if (!trimmed) return false;
    const lastNl = trimmed.lastIndexOf("\n");
    const lastLine = lastNl >= 0 ? trimmed.slice(lastNl + 1) : trimmed;
    const parsed = JSON.parse(lastLine);
    if (!parsed || parsed.type !== "user" || parsed.uuid !== userUuid) return false;
    if (lastNl < 0) {
      fs.unlinkSync(file);
    } else {
      const keep = trimmed.slice(0, lastNl + 1);
      fs.truncateSync(file, Buffer.byteLength(keep, "utf8"));
    }
    return true;
  } catch (e) {
    log(`[codex-store] 回滚孤儿用户记录失败 (${file}): ${e?.message || e}`);
    return false;
  }
}

/**
 * 将一次 Codex 对话回合的助手回复、思考过程、工具调用与用量持久化到本地 jsonl，
 * 完全兼容 sessions.mjs / transcript.mjs / sealSessionAsync。
 */
export function persistCodexTurn({
  cwd, sessionId, userText, assistantText = "", thinking = "", tools = [],
  segments = null, model = "codex", usage = null, durationMs = 0,
  existingUserUuid = null, interrupted = false, parentUuid = undefined,
  engineThreadId = "", engineTurnId = "", clientUserMessageId = "",
}) {
  if (!sessionId) return;
  const file = codexSessionFile(cwd, sessionId);
  const userUuid = existingUserUuid || crypto.randomUUID();
  const list = Array.isArray(tools) ? tools : [];
  const segs = Array.isArray(segments) ? segments : [];
  const effThreadId = engineThreadId || sessionId;
  const metaFields = {
    ...(effThreadId ? { engineThreadId: effThreadId } : {}),
    ...(engineTurnId ? { engineTurnId } : {}),
    ...(userUuid ? { parentUserUuid: userUuid } : {}),
    ...(clientUserMessageId ? { clientUserMessageId } : {}),
  };

  if (!existingUserUuid) {
    const resolvedParent = parentUuid !== undefined ? parentUuid : readLastRecordUuid(file);
    appendJsonl(file, {
      type: "user",
      uuid: userUuid,
      parentUuid: resolvedParent,
      sessionId,
      cwd,
      timestamp: new Date().toISOString(),
      kind: "user",
      engineThreadId: effThreadId,
      ...(engineTurnId ? { engineTurnId } : {}),
      ...(clientUserMessageId ? { clientUserMessageId } : {}),
      commitState: "committed",
      message: { role: "user", content: String(userText ?? "") },
    });
  }

  if (segs.length && persistChronologicalSegments({ file, cwd, sessionId, segments: segs, tools: list, model, usage, durationMs, initialParentUuid: userUuid, interrupted, engineThreadId: effThreadId, engineTurnId, clientUserMessageId })) {
    return;
  }
  if (!assistantText && !thinking && !list.length && !interrupted && !engineTurnId) return;

  const durVal = Number(durationMs);
  const hasDur = Number.isFinite(durVal) && durVal > 0;
  if (!list.length) {
    const blocks = [];
    if (thinking) blocks.push({ type: "thinking", thinking: String(thinking) });
    if (assistantText) blocks.push({ type: "text", text: String(assistantText) });
    appendJsonl(file, {
      type: "assistant",
      uuid: crypto.randomUUID(),
      parentUuid: userUuid,
      sessionId,
      cwd,
      timestamp: new Date().toISOString(),
      ...metaFields,
      ...(hasDur ? { durationMs: Math.round(durVal) } : {}),
      ...(interrupted ? { interrupted: true } : {}),
      message: {
        id: "codex-" + crypto.randomUUID(),
        role: "assistant",
        model: model || "codex",
        content: blocks.length ? blocks : [{ type: "text", text: "" }],
        ...(usage ? { usage } : {}),
      },
    });
    return;
  }

  const toolAsstUuid = crypto.randomUUID();
  const toolBlocks = [];
  if (thinking) toolBlocks.push({ type: "thinking", thinking: String(thinking) });
  for (const t of list) toolBlocks.push({ type: "tool_use", id: t.id, name: t.name, input: t.input || {} });
  appendJsonl(file, {
    type: "assistant",
    uuid: toolAsstUuid,
    parentUuid: userUuid,
    sessionId,
    cwd,
    timestamp: new Date().toISOString(),
    ...metaFields,
    ...(!assistantText && hasDur ? { durationMs: Math.round(durVal) } : {}),
    ...(!assistantText && interrupted ? { interrupted: true } : {}),
    message: {
      id: "codex-" + crypto.randomUUID(),
      role: "assistant",
      model: model || "codex",
      content: toolBlocks,
      ...(!assistantText && usage ? { usage } : {}),
    },
  });

  const resUuid = crypto.randomUUID();
  appendJsonl(file, {
    type: "user",
    uuid: resUuid,
    parentUuid: toolAsstUuid,
    sessionId,
    cwd,
    timestamp: new Date().toISOString(),
    message: {
      role: "user",
      content: list.map((t) => ({
        type: "tool_result",
        tool_use_id: t.id,
        content: String(t.output || "").slice(0, CODEX_TOOL_OUT_MAX),
        is_error: !t.cancelled && !!t.isError,
        ...(t.cancelled ? { cancelled: true } : {}),
      })),
    },
  });

  if (assistantText) {
    appendJsonl(file, {
      type: "assistant",
      uuid: crypto.randomUUID(),
      parentUuid: resUuid,
      sessionId,
      cwd,
      timestamp: new Date().toISOString(),
      ...metaFields,
      ...(hasDur ? { durationMs: Math.round(durVal) } : {}),
      ...(interrupted ? { interrupted: true } : {}),
      message: {
        id: "codex-" + crypto.randomUUID(),
        role: "assistant",
        model: model || "codex",
        content: [{ type: "text", text: String(assistantText) }],
        ...(usage ? { usage } : {}),
      },
    });
  }
}

/**
 * 落盘 Codex 上下文压缩边界与提示条（与 transcript.mjs 的 compact_boundary / isCompactNotice 契约对齐）。
 * 默认 onlyIfExists=true：仅当会话 JSONL 已存在时追加，避免单测 mock 产生孤儿文件。
 */
export function persistCodexCompactRecord({
  cwd, sessionId, preTokens = 0, postTokens = null, estimated = false, usageSource = "", summary = "", model = "codex", onlyIfExists = true,
} = {}) {
  const sid = String(sessionId || "").trim();
  if (!sid) return false;
  const existing = findExistingCodexSessionFile(sid);
  if (onlyIfExists && !existing) return false;
  const file = existing || codexSessionFile(cwd, sid);
  const parentUuid = readLastRecordUuid(file);
  const ts = new Date().toISOString();
  const preVal = Number(preTokens);
  const postVal = postTokens != null ? Number(postTokens) : NaN;
  const pre = Number.isFinite(preVal) && preVal > 0 ? Math.round(preVal) : 0;
  const post = Number.isFinite(postVal) && postVal > 0 ? Math.round(postVal) : 0;
  const isEstimated = post > 0 && Boolean(estimated === true || usageSource === "estimated");
  const effSource = post > 0 ? (isEstimated ? "estimated" : "actual") : "unknown";
  const sumTrim = typeof summary === "string" ? summary.trim() : "";

  const bUuid = crypto.randomUUID();
  appendJsonl(file, {
    type: "system",
    subtype: "compact_boundary",
    uuid: bUuid,
    parentUuid,
    sessionId: sid,
    cwd: cwd || CFG.workspace,
    timestamp: ts,
    compactMetadata: {
      ...(pre > 0 ? { preTokens: pre } : {}),
      ...(post > 0 ? { postTokens: post } : {}),
      ...(isEstimated ? { estimated: true } : {}),
      usageSource: effSource,
      ...(sumTrim ? { summary: sumTrim.slice(0, 4000) } : {}),
    },
  });

  const estMark = isEstimated ? "~" : "";
  const noticeText = pre > 0 && post > 0
    ? `上下文已压缩：${pre.toLocaleString("en-US")} → ${estMark}${post.toLocaleString("en-US")} tokens`
    : (post > 0 ? `上下文已压缩：${estMark}${post.toLocaleString("en-US")} tokens` : "上下文已压缩");
  appendJsonl(file, {
    type: "assistant",
    uuid: crypto.randomUUID(),
    parentUuid: bUuid,
    sessionId: sid,
    cwd: cwd || CFG.workspace,
    timestamp: ts,
    isCompactNotice: true,
    message: {
      id: "codex-" + crypto.randomUUID(),
      role: "assistant",
      model: model || "codex",
      content: [{ type: "text", text: noticeText }],
      ...(post > 0 ? { usage: { context_tokens: post, ...(isEstimated ? { context_estimated: true } : {}) } } : {}),
    },
  });
  return true;
}
