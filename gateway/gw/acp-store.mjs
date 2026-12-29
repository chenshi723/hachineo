// ─────────────────────────────────────────────────────────────────────
//  acp-store.mjs —— ACP 会话 JSONL 路径编码、去重读取与回合落盘
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG, PATHS, log } from "./config.mjs";
import { TOOL_OUT_MAX } from "./acp-proc.mjs";
import { projectSlug } from "./project-dir.mjs";

/** 将工作目录编码为会话项目目录名（先 realpathSync 统一 /sdcard、/data/data 软链别名，对齐 session-meta / project-dir，P1-16） */
export function encodeProjectDir(cwd) {
  let p = String(cwd || CFG.workspace || CFG.home);
  try {
    p = fs.realpathSync(p);
  } catch {
    /* 目录尚不存在或无法 realpath 时保留已选路径字符串编码 */
  }
  return projectSlug(p);
}

/** 查找已有会话 jsonl 文件（跨项目目录扫描，避免软链/旧别名分裂写双份 .jsonl，P1-16） */
export function findExistingAcpSessionFile(sessionId) {
  if (!sessionId) return null;
  const want = `${sessionId}.jsonl`;
  try {
    for (const d of fs.readdirSync(PATHS.projects)) {
      const f = path.join(PATHS.projects, d, want);
      try { if (fs.statSync(f).isFile()) return f; } catch { /* 该项目目录下无此会话文件，继续检查下一项目 */ }
    }
  } catch (e) { if (e?.code !== "ENOENT") log(`[acp-store] 扫描会话项目目录失败：${e?.message || e}`); }
  return null;
}

/** 构造本次会话的本地 jsonl 落盘路径（优先复用已有会话文件，平滑兼容软链别名与未截断长目录，P1-16） */
export function acpSessionFile(cwd, sessionId) {
  const existing = findExistingAcpSessionFile(sessionId);
  if (existing) return existing;
  const rawP = String(cwd || CFG.workspace || CFG.home);
  const rawEnc = rawP.replace(/[^A-Za-z0-9]/g, "-");
  const enc = encodeProjectDir(rawP);
  if (rawEnc !== enc && rawEnc.length <= 250) {
    const legacy = path.join(PATHS.projects, rawEnc, `${sessionId}.jsonl`);
    try { if (fs.existsSync(legacy)) return legacy; } catch { /* 旧版编码路径不可访问时按不存在回退 */ }
  }
  const dir = path.join(PATHS.projects, enc);
  fs.mkdirSync(dir, { recursive: true });
  return path.join(dir, `${sessionId}.jsonl`);
}

/** 追加一条与 transcript.mjs 兼容的会话记录行 */
function appendJsonl(file, obj) {
  try {
    fs.appendFileSync(file, JSON.stringify(obj) + "\n");
  } catch (e) {
    log(`[acp] 写入会话记录失败: ${e.message}`);
  }
}

/** 从已落盘的会话 jsonl 读取历史已见过的 tool_use id，防止 session/load 重放旧工具卡 */
export function readKnownToolIds(cwd, sessionId) {
  const ids = new Set();
  if (!sessionId) return ids;
  const file = findExistingAcpSessionFile(sessionId) || path.join(PATHS.projects, encodeProjectDir(cwd), `${sessionId}.jsonl`);
  let raw = "";
  try {
    const st = fs.statSync(file);
    // 最多读尾部 4MB，足够覆盖任何重放窗口且不拖慢启动
    const maxBytes = 4 * 1024 * 1024;
    if (st.size <= maxBytes) {
      raw = fs.readFileSync(file, "utf8");
    } else {
      const fd = fs.openSync(file, "r");
      try {
        const buf = Buffer.alloc(maxBytes);
        const n = fs.readSync(fd, buf, 0, maxBytes, st.size - maxBytes);
        raw = buf.subarray(0, n).toString("utf8");
      } finally { fs.closeSync(fd); }
    }
  } catch { return ids; }
  for (const line of raw.split("\n")) {
    if (!line || !line.includes('"tool_use"')) continue;
    try {
      const obj = JSON.parse(line);
      const blocks = obj?.message?.content;
      if (!Array.isArray(blocks)) continue;
      for (const b of blocks) {
        if (b && b.type === "tool_use" && b.id) ids.add(String(b.id));
      }
    } catch { /* 跳过损坏或未写完的 jsonl 行，继续扫描其余 tool_use */ }
  }
  return ids;
}


/**
 * 按真实时间线顺序将 segments（thinking / tool_use / text / ag_mark）切分为有效 Anthropic 配对的多行 JSONL，
 * 并在行间串联 parentUuid，将 usage 与 durationMs 写入最终一条 assistant 行。
 */
function persistChronologicalSegments({ file, cwd, sessionId, segments, tools, model, usage, durationMs = 0, initialParentUuid = null, interrupted = false }) {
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
            content: String(t.output || "").slice(0, TOOL_OUT_MAX),
            is_error: !t.cancelled && !!t.isError,
            ...(t.cancelled ? { cancelled: true } : {}),
          }
        : {
            type: "tool_result",
            tool_use_id: seg.id,
            content: String(seg.result?.text ?? "").slice(0, TOOL_OUT_MAX),
            is_error: !seg.result?.cancelled && !!seg.result?.is_error,
            ...(seg.result?.cancelled ? { cancelled: true } : {}),
          };
      pendingRes.push(res);
    } else if (seg.type === "text" && seg.text) {
      if (pendingRes.length) flushAsst();
      curAsst.push({ type: "text", text: String(seg.text) });
    } else if (seg.type === "ag_mark" && (seg.name || seg.text)) {
      if (pendingRes.length) flushAsst();
      const nm = String(seg.name || "agent");
      const st = seg.status === "error" || seg.status === "failed" ? "error" : (seg.status === "stopped" ? "stopped" : "done");
      const txt = String(seg.text || `← ${nm} ${st === "error" ? "失败" : st === "stopped" ? "已停止" : "完成"}`);
      curAsst.push({ type: "ag_mark", name: nm, status: st, text: txt });
    } else if (seg.type === "user_inject") {
      flushAsst();
      records.push({
        type: "user",
        content: String(seg.text || ""),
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
        ...(isFinal && hasDur ? { durationMs: Math.round(durVal) } : {}),
        ...(isFinal && interrupted ? { interrupted: true } : {}),
        message: {
          id: "acp-" + crypto.randomUUID(),
          role: "assistant",
          model: model || "antigravity",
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
        message: {
          role: "user",
          content: rec.content,
        },
      });
    }
    prevUuid = uuid;
  }
  return true;
}

/**
 * 仅追加助手回复与工具记录（无 user 行）：用于 ACP 空闲期间后台任务 / 子代理主动唤醒回报落盘。
 */
export function persistAcpAssistantOnly({ cwd, sessionId, assistantText, thinking, tools, segments = null, model, usage, durationMs = 0, interrupted = false, compactNotice = false }) {
  if (!sessionId) return;
  const list = Array.isArray(tools) ? tools : [];
  const segs = Array.isArray(segments) ? segments : [];
  if (!segs.length && !assistantText && !thinking && !list.length && !interrupted) return;
  const file = acpSessionFile(cwd, sessionId);
  if (segs.length && persistChronologicalSegments({ file, cwd, sessionId, segments: segs, tools: list, model, usage, durationMs, initialParentUuid: null, interrupted })) {
    return;
  }
  const durVal = Number(durationMs);
  const hasDur = Number.isFinite(durVal) && durVal > 0;
  if (!list.length) {
    const blocks = [];
    if (thinking) blocks.push({ type: "thinking", thinking });
    if (assistantText) blocks.push({ type: "text", text: assistantText });
    appendJsonl(file, {
      type: "assistant",
      uuid: crypto.randomUUID(),
      parentUuid: null,
      sessionId,
      cwd,
      timestamp: new Date().toISOString(),
      ...(hasDur ? { durationMs: Math.round(durVal) } : {}),
      ...(interrupted ? { interrupted: true } : {}),
      ...(compactNotice ? { isCompactNotice: true } : {}),
      message: {
        id: "acp-" + crypto.randomUUID(),
        role: "assistant",
        model: model || "antigravity",
        content: blocks.length ? blocks : [{ type: "text", text: "" }],
        ...(usage ? { usage } : {}),
      },
    });
    return;
  }
  const toolAsstUuid = crypto.randomUUID();
  const toolBlocks = [];
  if (thinking) toolBlocks.push({ type: "thinking", thinking });
  for (const t of list) toolBlocks.push({ type: "tool_use", id: t.id, name: t.name, input: t.input || {} });
  appendJsonl(file, {
    type: "assistant",
    uuid: toolAsstUuid,
    parentUuid: null,
    sessionId,
    cwd,
    timestamp: new Date().toISOString(),
    ...(!assistantText && hasDur ? { durationMs: Math.round(durVal) } : {}),
    ...(!assistantText && interrupted ? { interrupted: true } : {}),
    message: {
      id: "acp-" + crypto.randomUUID(),
      role: "assistant",
      model: model || "antigravity",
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
        content: String(t.output || "").slice(0, TOOL_OUT_MAX),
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
      ...(hasDur ? { durationMs: Math.round(durVal) } : {}),
      ...(interrupted ? { interrupted: true } : {}),
      message: {
        id: "acp-" + crypto.randomUUID(),
        role: "assistant",
        model: model || "antigravity",
        content: [{ type: "text", text: assistantText }],
        ...(usage ? { usage } : {}),
      },
    });
  }
}

/**
 * 在 ACP 回合发出 session/prompt 之前先把用户提问写入本地 jsonl：
 * 让新会话首轮进行中就能出现在侧栏/会话页，切走也能随时点回来（不依赖整轮结束才落盘）。
 * 返回写入的 userUuid，回合结束时交回 persistAcpTurn 续写助手/工具行、避免重复写用户行。
 */
export function persistAcpUserTurn({ cwd, sessionId, userText, timestamp = null }) {
  if (!sessionId) return null;
  const file = acpSessionFile(cwd, sessionId);
  const userUuid = crypto.randomUUID();
  appendJsonl(file, {
    type: "user",
    uuid: userUuid,
    parentUuid: null,
    sessionId,
    cwd,
    timestamp: timestamp || new Date().toISOString(),
    message: { role: "user", content: userText },
  });
  return userUuid;
}

/**
 * 将一次 ACP 对话回合持久化到本地 jsonl，兼容 sessions.mjs / transcript.mjs。
 * 有工具调用时按标准 transcript 结构把 tool_use 与 tool_result 分行落盘，
 * 使历史重载能完整还原每个工具的完成/失败状态与输出正文。
 */
export function persistAcpTurn({ cwd, sessionId, userText, assistantText, thinking, tools, segments = null, model, usage, durationMs = 0, existingUserUuid = null, interrupted = false }) {
  if (!sessionId) return;
  const file = acpSessionFile(cwd, sessionId);
  const now = new Date().toISOString();
  const userUuid = existingUserUuid || crypto.randomUUID();
  const list = Array.isArray(tools) ? tools : [];
  const segs = Array.isArray(segments) ? segments : [];

  if (!existingUserUuid) {
    appendJsonl(file, {
      type: "user",
      uuid: userUuid,
      parentUuid: null,
      sessionId,
      cwd,
      timestamp: now,
      message: { role: "user", content: userText },
    });
  }

  if (segs.length && persistChronologicalSegments({ file, cwd, sessionId, segments: segs, tools: list, model, usage, durationMs, initialParentUuid: userUuid, interrupted })) {
    return;
  }

  const durVal = Number(durationMs);
  const hasDur = Number.isFinite(durVal) && durVal > 0;

  if (!list.length) {
    const blocks = [];
    if (thinking) blocks.push({ type: "thinking", thinking });
    if (assistantText) blocks.push({ type: "text", text: assistantText });
    appendJsonl(file, {
      type: "assistant",
      uuid: crypto.randomUUID(),
      parentUuid: userUuid,
      sessionId,
      cwd,
      timestamp: new Date().toISOString(),
      ...(hasDur ? { durationMs: Math.round(durVal) } : {}),
      ...(interrupted ? { interrupted: true } : {}),
      message: {
        id: "acp-" + crypto.randomUUID(),
        role: "assistant",
        model: model || "antigravity",
        content: blocks.length ? blocks : [{ type: "text", text: "" }],
        ...(usage ? { usage } : {}),
      },
    });
    return;
  }

  const toolAsstUuid = crypto.randomUUID();
  const toolBlocks = [];
  if (thinking) toolBlocks.push({ type: "thinking", thinking });
  for (const t of list) {
    toolBlocks.push({ type: "tool_use", id: t.id, name: t.name, input: t.input || {} });
  }
  appendJsonl(file, {
    type: "assistant",
    uuid: toolAsstUuid,
    parentUuid: userUuid,
    sessionId,
    cwd,
    timestamp: new Date().toISOString(),
    ...(!assistantText && hasDur ? { durationMs: Math.round(durVal) } : {}),
    ...(!assistantText && interrupted ? { interrupted: true } : {}),
    message: {
      id: "acp-" + crypto.randomUUID(),
      role: "assistant",
      model: model || "antigravity",
      content: toolBlocks,
      ...(!assistantText && usage ? { usage } : {}),
    },
  });

  const resUuid = crypto.randomUUID();
  const resBlocks = list.map((t) => ({
    type: "tool_result",
    tool_use_id: t.id,
    content: String(t.output || "").slice(0, TOOL_OUT_MAX),
    is_error: !t.cancelled && !!t.isError,
    ...(t.cancelled ? { cancelled: true } : {}),
  }));
  appendJsonl(file, {
    type: "user",
    uuid: resUuid,
    parentUuid: toolAsstUuid,
    sessionId,
    cwd,
    timestamp: new Date().toISOString(),
    message: { role: "user", content: resBlocks },
  });

  if (assistantText) {
    appendJsonl(file, {
      type: "assistant",
      uuid: crypto.randomUUID(),
      parentUuid: resUuid,
      sessionId,
      cwd,
      timestamp: new Date().toISOString(),
      ...(hasDur ? { durationMs: Math.round(durVal) } : {}),
      ...(interrupted ? { interrupted: true } : {}),
      message: {
        id: "acp-" + crypto.randomUUID(),
        role: "assistant",
        model: model || "antigravity",
        content: [{ type: "text", text: assistantText }],
        ...(usage ? { usage } : {}),
      },
    });
  }
}

const CHILD_HEADER_CAPS = [65536, 262144];
const CHILD_HEADER_MAX_LINES = 16;
const CHILD_HEADER_STOP_RAW_RE = /"(?:type"\s*:\s*"(?:USER_INPUT|PLANNER_RESPONSE)|source"\s*:\s*"(?:USER_EXPLICIT|MODEL)")/;

/**
 * 读取子代理 transcript.jsonl 头部，扫描首个入站 [Message] / sender=<parentId> 帧：
 * - 兼容新版 agy CLI 首行写入 step_index=0 (source="SYSTEM_SDK", 无 sender=) 与次行写入 [Message] 的多行头部；
 * - 遇到 USER_INPUT / USER_EXPLICIT / PLANNER_RESPONSE / MODEL 立即停止，防止主会话误匹配后续子代理回报；
 * - 兼容单行 JSON、非 JSON 夹具与超长单行（64KB → 256KB 自适应扩张）。
 */
export function readChildTranscriptHeader(logPath) {
  let fd = null;
  try {
    const st = fs.statSync(logPath);
    if (!st.isFile() || st.size <= 0) return null;
    fd = fs.openSync(logPath, "r");
    let fallback = null;
    for (let ci = 0; ci < CHILD_HEADER_CAPS.length; ci++) {
      const cap = CHILD_HEADER_CAPS[ci];
      const len = Math.min(st.size, cap);
      const buf = Buffer.allocUnsafe(len);
      const n = fs.readSync(fd, buf, 0, len, 0);
      if (n <= 0) return null;
      const head = buf.subarray(0, n).toString("utf8");
      const rawLines = head.split(/\r?\n/);
      const truncatedTail = n < st.size && !head.endsWith("\n");
      let firstTs = 0;
      let scanned = 0;
      let stopped = false;
      fallback = null;
      for (let i = 0; i < rawLines.length && scanned < CHILD_HEADER_MAX_LINES; i++) {
        const line = rawLines[i].trim();
        if (!line) continue;
        if (truncatedTail && i === rawLines.length - 1 && ci < CHILD_HEADER_CAPS.length - 1) break;
        scanned++;
        let content = line;
        let hdrTs = 0;
        let parsedJson = false;
        let allowSender = true;
        try {
          const j = JSON.parse(line);
          if (j && typeof j === "object") {
            parsedJson = true;
            hdrTs = Date.parse(j.created_at || j.timestamp || "") || 0;
            if (!firstTs && hdrTs) firstTs = hdrTs;
            if (j.type === "USER_INPUT" || j.source === "USER_EXPLICIT" || j.type === "PLANNER_RESPONSE" || j.source === "MODEL") {
              stopped = true;
              break;
            }
            if (typeof j.content === "string") content = j.content;
            if (j.source === "SYSTEM_SDK" && !content.includes("[Message]")) allowSender = false;
          }
        } catch {
          // 非 JSON 夹具或超长截断 JSON 行：保留原始文本正则提取 sender/prompt
          if (line.startsWith("{") && CHILD_HEADER_STOP_RAW_RE.test(line.slice(0, 512))) {
            stopped = true;
            break;
          }
          if (line.startsWith("{")) {
            const headRaw = line.slice(0, 1024);
            if (/"source"\s*:\s*"SYSTEM_SDK"/i.test(headRaw) && !line.includes("[Message]")) allowSender = false;
            const mTs = /"(?:created_at|timestamp)"\s*:\s*"([^"]+)"/.exec(headRaw);
            if (mTs) {
              hdrTs = Date.parse(mTs[1]) || 0;
              if (!firstTs && hdrTs) firstTs = hdrTs;
            }
          }
        }
        const mSender = allowSender ? /\bsender=([0-9a-f-]{8,})\b/i.exec(content) : null;
        const mContent = /\bcontent=([\s\S]+)$/.exec(content);
        let promptRaw = mContent ? mContent[1].replace(/\s*<\/SYSTEM_MESSAGE>\s*$/i, "").trim() : "";
        if (!parsedJson && line.startsWith("{") && promptRaw) {
          promptRaw = promptRaw.replace(/\\n/g, "\n").replace(/\\"/g, '"').replace(/"[,}][\s\S]*$/, "").trim();
        }
        const rec = {
          sender: mSender ? mSender[1].toLowerCase() : "",
          prompt: promptRaw,
          createdAt: hdrTs || firstTs || Math.floor(st.birthtimeMs || st.mtimeMs || 0),
        };
        if (rec.sender) return rec;
        if (!fallback) fallback = rec;
      }
      if (stopped || n >= st.size || scanned >= CHILD_HEADER_MAX_LINES) break;
    }
    return fallback;
  } catch {
    return null;
  } finally {
    if (fd !== null) try { fs.closeSync(fd); } catch { /* 子代理头部只读句柄关闭兜底 */ }
  }
}

