// ─────────────────────────────────────────────────────────────────────
//  acp-agent-steps.mjs —— Antigravity / ACP 子代理执行步骤按需读取器（L2）
//
//  为 GET /api/session/:id/agent?tool=<toolId> 补齐 ACP 子代理转录本解析：
//  1) 活池/在途内存绑定（ACP_POOL / ACP_LIVE_CLIENTS）
//  2) 子代理联络簿（index.jsonl 里的 convId / logPath 及 brief.md 提示词）
//  3) 父会话脑目录历史元数据（.system_generated/subagents/*.json + 父转录本兜底）
//  4) Antigravity transcript.jsonl / workflow task-*.log 转标准 { items, more }
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { CFG } from "./config.mjs";
import { agentsDir, readAgentIndex } from "./agents.mjs";
import { UUID_EXACT_RE, fileUriToLocalPath } from "./acp-proc.mjs";
import { readChildTranscriptHeader } from "./acp-store.mjs";
import { ACP_LIVE_CLIENTS, ACP_POOL } from "./acp-pool.mjs";

const MAX_READ_BYTES = 2 * 1024 * 1024;
const MAX_TASK_LOG_BYTES = 64 * 1024;
const MAX_BRIEF_BYTES = 64 * 1024;
const MAX_STEP_TEXT = 4000;
const MAX_ASSISTANT_TEXT = 20000;
const SAFE_SID_RE = /^[A-Za-z0-9_-]{1,80}$/;

function defaultBrainDir() {
  return path.join(CFG.home, ".gemini", "antigravity-cli", "brain");
}

/** 严守目录边界（realpath 防 ../ 与软链逃逸），确认文件存在且为常规文件。 */
function resolveSafeFileInRoot(candidate, rootDir) {
  if (!candidate || !rootDir) return null;
  try {
    const realRoot = fs.realpathSync(rootDir);
    const realFile = fs.realpathSync(candidate);
    if (!realFile.startsWith(realRoot + path.sep)) return null;
    return fs.statSync(realFile).isFile() ? realFile : null;
  } catch {
    return null;
  }
}

function resolveTranscriptForConv(convId, brainDir) {
  if (!convId || !UUID_EXACT_RE.test(String(convId))) return null;
  const cand = path.join(brainDir, String(convId), ".system_generated", "logs", "transcript.jsonl");
  return resolveSafeFileInRoot(cand, brainDir);
}

/** 与 transcript.mjs 同口径截短大参数，避免超长 prompt / 文件正文拖垮客户端。 */
function clipInput(v, depth = 0) {
  if (typeof v === "string") return v.length > 2000 ? v.slice(0, 2000) + `…（共 ${v.length} 字）` : v;
  if (!v || typeof v !== "object" || depth > 4) return v;
  if (Array.isArray(v)) return v.slice(0, 50).map((x) => clipInput(x, depth + 1));
  const o = {};
  for (const k of Object.keys(v)) o[k] = clipInput(v[k], depth + 1);
  return o;
}

/** 解包 Antigravity transcript.jsonl 中 tool_calls.args 常见的二次 JSON 引号字符串。 */
function unwrapAgyArg(v, depth = 0) {
  if (typeof v === "string") {
    const t = v.trim();
    if ((t.startsWith('"') && t.endsWith('"'))
        || (t.startsWith("{") && t.endsWith("}"))
        || (t.startsWith("[") && t.endsWith("]"))
        || t === "true" || t === "false") {
      try { return clipInput(JSON.parse(t), depth); } catch { /* 非合法 JSON 字面量保持原串 */ }
    }
    return clipInput(v, depth);
  }
  return clipInput(v, depth);
}

function unwrapArgsObj(raw) {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return {};
  const out = {};
  for (const [k, v] of Object.entries(raw)) out[k] = unwrapAgyArg(v, 0);
  return out;
}

function readTailUtf8(filePath, maxBytes) {
  const st = fs.statSync(filePath);
  if (!st.isFile() || st.size <= 0) return { text: "", truncated: false, size: 0 };
  if (st.size <= maxBytes) {
    return { text: fs.readFileSync(filePath, "utf8"), truncated: false, size: st.size };
  }
  const start = st.size - maxBytes;
  const buf = Buffer.allocUnsafe(maxBytes);
  const fd = fs.openSync(filePath, "r");
  try {
    const n = fs.readSync(fd, buf, 0, maxBytes, start);
    const slice = buf.subarray(0, n).toString("utf8");
    const nl = slice.indexOf("\n");
    return { text: nl >= 0 ? slice.slice(nl + 1) : slice, truncated: true, size: st.size };
  } finally {
    fs.closeSync(fd);
  }
}

function readSafeBriefPrompt(briefFile, cwd, sessionId) {
  if (!briefFile || !cwd || !sessionId) return "";
  const allowedRoots = [
    agentsDir(cwd, sessionId),
    path.join(cwd, ".cccodroid", "agents", String(sessionId).slice(0, 8)),
  ];
  let safe = null;
  for (const r of allowedRoots) {
    safe = resolveSafeFileInRoot(briefFile, r);
    if (safe) break;
  }
  if (!safe) return "";
  try {
    const st = fs.statSync(safe);
    if (st.size <= 0) return "";
    const len = Math.min(st.size, MAX_BRIEF_BYTES);
    const buf = Buffer.allocUnsafe(len);
    const fd = fs.openSync(safe, "r");
    try {
      const n = fs.readSync(fd, buf, 0, len, 0);
      const raw = buf.subarray(0, n).toString("utf8");
      return raw.replace(/^#[^\r\n]*\r?\n+/, "").trim();
    } finally {
      fs.closeSync(fd);
    }
  } catch {
    return "";
  }
}

function findToolHintInMirror(sessionFile, toolId) {
  if (!sessionFile || !toolId) return null;
  try {
    const { text } = readTailUtf8(sessionFile, MAX_READ_BYTES);
    if (!text || !text.includes(toolId)) return null;
    for (const line of text.split(/\r?\n/)) {
      if (!line || !line.includes(toolId)) continue;
      let ev = null;
      try { ev = JSON.parse(line); } catch { continue; }
      if (ev?.type !== "assistant" || !Array.isArray(ev?.message?.content)) continue;
      for (const blk of ev.message.content) {
        if (blk?.type !== "tool_use" || String(blk.id || "") !== toolId) continue;
        const inp = blk.input && typeof blk.input === "object" ? blk.input : {};
        return {
          name: String(inp.Role || inp.role || inp.description || inp.TypeName || inp.name || "").trim(),
          prompt: String(inp.Prompt || inp.prompt || "").trim(),
          at: Date.parse(ev.timestamp || "") || 0,
        };
      }
    }
  } catch { /* 读取镜像会话兜底失败时返回空 */ }
  return null;
}

function collectParentSubagentCandidates(sessionId, brainDir) {
  const wantParent = String(sessionId).toLowerCase();
  const byConv = new Map();

  const addCandidate = (convId, role, typeName, explicitLogPath, stepTs = 0) => {
    const cid = String(convId || "").trim();
    if (!UUID_EXACT_RE.test(cid)) return;
    const key = cid.toLowerCase();
    const lp = (explicitLogPath && resolveSafeFileInRoot(explicitLogPath, brainDir))
      || resolveTranscriptForConv(cid, brainDir);
    if (!lp) return;
    const hdr = readChildTranscriptHeader(lp);
    if (!hdr) return;
    if (hdr.sender && hdr.sender !== wantParent) return;
    const prev = byConv.get(key);
    if (!prev) {
      byConv.set(key, {
        convId: cid,
        role: String(role || "").trim(),
        typeName: String(typeName || "").trim(),
        logPath: lp,
        prompt: hdr.prompt || "",
        createdAt: stepTs || hdr.createdAt || 0,
      });
    } else {
      if (role && !prev.role) prev.role = String(role).trim();
      if (typeName && !prev.typeName) prev.typeName = String(typeName).trim();
      if (stepTs && !prev.createdAt) prev.createdAt = stepTs;
    }
  };

  // 1) 父会话 .system_generated/subagents/*.json（含精确 role / typeName / conversationId）
  const subDir = path.join(brainDir, String(sessionId), ".system_generated", "subagents");
  let names = [];
  try { names = fs.readdirSync(subDir).filter((n) => n.endsWith(".json")).sort(); } catch { names = []; }
  for (const n of names) {
    const metaPath = resolveSafeFileInRoot(path.join(subDir, n), brainDir);
    if (!metaPath) continue;
    try {
      const j = JSON.parse(fs.readFileSync(metaPath, "utf8"));
      addCandidate(
        j?.conversationId,
        j?.subagentDescriptor?.role,
        j?.subagentDescriptor?.typeName,
        null,
        0,
      );
    } catch { /* 单条损坏元数据不影响其它子代理发现 */ }
  }

  // 2) 若 subagents 目录缺席或未覆盖，补扫父会话 transcript.jsonl 尾部声明的 subagent conversationId
  const parentLog = resolveTranscriptForConv(sessionId, brainDir);
  if (parentLog && byConv.size === 0) {
    try {
      const { text } = readTailUtf8(parentLog, MAX_READ_BYTES);
      const reConv = /"conversationId"\s*:\s*"([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})"/gi;
      for (const line of text.split(/\r?\n/)) {
        if (!line || !line.includes("conversationId")) continue;
        let obj = null;
        try { obj = JSON.parse(line); } catch { continue; }
        const raw = typeof obj?.content === "string" ? obj.content : (typeof obj?.output === "string" ? obj.output : "");
        if (!raw || !/Created the following subagent|conversationId/i.test(raw)) continue;
        const stepTs = Date.parse(obj?.created_at || obj?.timestamp || "") || 0;
        reConv.lastIndex = 0;
        let m;
        while ((m = reConv.exec(raw)) !== null) {
          const cid = m[1];
          const ws = Math.max(0, raw.lastIndexOf("{", m.index));
          const weBrace = raw.indexOf("}", m.index);
          const we = weBrace > m.index ? Math.min(raw.length, weBrace + 1) : Math.min(raw.length, m.index + 600);
          const slice = raw.slice(ws, we);
          const mLog = /"(?:logAbsoluteUri|transcript)"\s*:\s*"([^"]+)"/i.exec(slice);
          const mRole = /"role"\s*:\s*"([^"]+)"/i.exec(slice);
          const mType = /"typeName"\s*:\s*"([^"]+)"/i.exec(slice);
          addCandidate(cid, mRole ? mRole[1] : "", mType ? mType[1] : "", mLog ? fileUriToLocalPath(mLog[1]) : null, stepTs);
        }
      }
    } catch { /* 补扫父转录本失败时保留已有候选 */ }
  }
  return [...byConv.values()];
}

function normPrompt(s) {
  return String(s || "").replace(/\s+/g, " ").trim().slice(0, 512);
}

function pickBestCandidate(candidates, { toolId, name, prompt, at }) {
  if (!candidates.length) return null;
  const wantId = String(toolId || "").trim().toLowerCase();
  const direct = candidates.find((c) => c.convId.toLowerCase() === wantId);
  if (direct) return direct;

  const wantName = String(name || "").trim();
  const wantPrompt = normPrompt(prompt);
  const wantAt = Number(at) || 0;
  const timeDist = (c) => (wantAt > 0 && c.createdAt > 0 ? Math.abs(c.createdAt - wantAt) : Number.MAX_SAFE_INTEGER);
  const byClosest = (arr) => [...arr].sort((a, b) => timeDist(a) - timeDist(b))[0];

  if (wantPrompt) {
    const promptHits = candidates.filter((c) => {
      const cp = normPrompt(c.prompt);
      return cp && (cp === wantPrompt || cp.startsWith(wantPrompt) || wantPrompt.startsWith(cp));
    });
    if (promptHits.length === 1) return promptHits[0];
    if (promptHits.length > 1) {
      if (wantName) {
        const both = promptHits.filter((c) => c.role === wantName || (!c.role && c.typeName === wantName));
        if (both.length) return byClosest(both);
      }
      return byClosest(promptHits);
    }
  }

  if (wantName) {
    const roleHits = candidates.filter((c) => c.role === wantName || (!c.role && c.typeName === wantName));
    if (roleHits.length === 1) return roleHits[0];
    if (roleHits.length > 1) return byClosest(roleHits);
  }
  return null;
}

/** 将 Antigravity 子代理 transcript.jsonl 解析为客户端通用的 { items, more } 步骤列表。 */
export function parseAgySubagentTranscript(filePath, { limit = 100 } = {}) {
  const cap = Math.max(1, Math.min(400, Number(limit) || 100));
  const { text, truncated } = readTailUtf8(filePath, MAX_READ_BYTES);
  if (!text) return { items: [], more: false };

  const all = [];
  const lines = text.split(/\r?\n/);
  for (let i = 0; i < lines.length; i++) {
    const rawLine = lines[i].trim();
    if (!rawLine) continue;
    let step = null;
    try { step = JSON.parse(rawLine); } catch { continue; }
    if (!step || typeof step !== "object") continue;

    const type = String(step.type || "");
    if (type === "SYSTEM_MESSAGE" || type === "CHECKPOINT" || type === "USER_INPUT") continue;
    const baseId = `step_${step.step_index ?? i}`;

    if (type === "PLANNER_RESPONSE") {
      if (Array.isArray(step.tool_calls)) {
        for (let j = 0; j < step.tool_calls.length; j++) {
          const tc = step.tool_calls[j];
          const name = String(tc?.name || "").trim();
          if (!name) continue;
          const input = unwrapArgsObj(tc?.args || tc?.arguments || {});
          all.push({ role: "tool_use", id: String(tc?.id || `${baseId}_tc${j}`), name, input });
        }
      }
      if (typeof step.content === "string" && step.content.trim()) {
        all.push({ role: "assistant", id: `${baseId}_text`, text: step.content.trim().slice(0, MAX_ASSISTANT_TEXT) });
      }
      continue;
    }

    if (type === "GENERIC" || type === "ERROR_MESSAGE") {
      const st = String(step.status || "").toUpperCase();
      const cancelled = st === "CANCELLED" || st === "CANCELED";
      const errStr = typeof step.error === "string" ? step.error.trim() : "";
      const isErr = st === "ERROR" || type === "ERROR_MESSAGE" || errStr.length > 0;
      const ok = !isErr && !cancelled;
      const rawOut = typeof step.content === "string"
        ? step.content
        : (typeof step.output === "string" ? step.output : "");
      let body = rawOut.replace(/^(?:(?:Created At|Completed At):[^\r\n]*\r?\n)+/i, "").trim();
      if (errStr) {
        if (!body) body = errStr;
        else if (!body.includes(errStr.slice(0, 60))) body = `${errStr}\n${body}`;
      }
      if (!body && ok) continue;
      all.push({
        role: "tool_result",
        id: baseId,
        ok,
        text: (body || (cancelled ? "已取消" : "执行失败")).slice(0, MAX_STEP_TEXT),
        ...(cancelled ? { cancelled: true } : {}),
      });
    }
  }

  let more = truncated;
  let items = all;
  if (all.length > cap) {
    items = all.slice(-cap);
    more = true;
  }
  if (more) {
    while (items.length && items[0].role === "tool_result") items.shift();
  }
  return { items, more };
}

function parseWorkflowTaskLog(filePath) {
  try {
    const { text, truncated } = readTailUtf8(filePath, MAX_TASK_LOG_BYTES);
    const trimmed = text.trim();
    if (!trimmed) return { items: [], more: false };
    return {
      items: [{ role: "assistant", id: "workflow_log", text: trimmed.slice(-16000) }],
      more: truncated || trimmed.length > 16000,
    };
  } catch {
    return { items: [], more: false };
  }
}

function resolveAgentSource({ sessionId, toolId, cwd, sessionFile, brainDir }) {
  const sid = String(sessionId || "").trim();
  const tid = String(toolId || "").trim();
  if (!SAFE_SID_RE.test(sid) || !tid) return null;
  const tidLower = tid.toLowerCase();

  // 1) 活池 / 在途内存客户端（支持尚未落盘的新会话与进行中的子代理）
  let effCwd = String(cwd || "").trim();
  const liveHint = { name: "", prompt: "", at: 0 };
  const liveMetas = [];
  const pooled = ACP_POOL.get(sid);
  if (pooled && !pooled.client?.closed) liveMetas.push(pooled);
  for (const meta of ACP_LIVE_CLIENTS.values()) {
    if (meta && !meta.client?.closed && String(meta.sessionId || "") === sid) liveMetas.push(meta);
  }
  for (const m of liveMetas) {
    if (!effCwd && m.cwd) effCwd = String(m.cwd);
    const direct = m.acpAgents?.get(tid);
    const rec = direct || [...(m.acpAgents?.values() || [])].find(
      (r) => r && (String(r.id || "") === tid || String(r.convId || "").toLowerCase() === tidLower)
    );
    if (!rec) continue;
    if (rec.logPath) {
      const safe = resolveSafeFileInRoot(rec.logPath, brainDir);
      if (safe) return { kind: rec.kind === "workflow" || safe.endsWith(".log") ? "taskLog" : "transcript", path: safe };
    }
    if (rec.convId) {
      const safe = resolveTranscriptForConv(rec.convId, brainDir);
      if (safe) return { kind: "transcript", path: safe };
    }
    if (!liveHint.name && rec.name) liveHint.name = String(rec.name);
    if (!liveHint.prompt && rec.prompt) liveHint.prompt = String(rec.prompt);
    if (!liveHint.at && rec.startedAt) liveHint.at = Number(rec.startedAt) || 0;
  }

  // 2) 子代理联络簿（index.jsonl）：优先使用持久化 convId / logPath，旧会话则收集 name + brief.md + 时间线索
  const hint = { ...liveHint };
  if (effCwd) {
    const recs = readAgentIndex(effCwd, sid);
    const matched = recs.filter((r) => r && (String(r.id || "") === tid || String(r.tool || "") === tid));
    for (let i = matched.length - 1; i >= 0; i--) {
      const r = matched[i];
      if (r.logPath) {
        const safe = resolveSafeFileInRoot(r.logPath, brainDir);
        if (safe) return { kind: safe.endsWith(".log") ? "taskLog" : "transcript", path: safe };
      }
      if (r.convId) {
        const safe = resolveTranscriptForConv(r.convId, brainDir);
        if (safe) return { kind: "transcript", path: safe };
      }
    }
    const spawnRec = matched.find((r) => r.k === "spawn");
    if (spawnRec) {
      if (!hint.name && spawnRec.name) hint.name = String(spawnRec.name);
      if (!hint.at && spawnRec.at) hint.at = Number(spawnRec.at) || 0;
      if (!hint.prompt && spawnRec.file) hint.prompt = readSafeBriefPrompt(spawnRec.file, effCwd, sid);
    }
  }

  // 2.5) 若无联络簿（如导入会话或联络簿已清空），从会话镜像 JSONL 反查 tool_use 参数线索
  if (!hint.name && !hint.prompt && sessionFile) {
    const mirrorHint = findToolHintInMirror(sessionFile, tid);
    if (mirrorHint) {
      hint.name = mirrorHint.name || hint.name;
      hint.prompt = mirrorHint.prompt || hint.prompt;
      hint.at = mirrorHint.at || hint.at;
    }
  }

  // 3) 若 toolId 本身就是子代理 UUID，强校验父属关系后直接定位
  if (UUID_EXACT_RE.test(tid)) {
    const directLog = resolveTranscriptForConv(tid, brainDir);
    if (directLog) {
      const metaExists = !!resolveSafeFileInRoot(
        path.join(brainDir, sid, ".system_generated", "subagents", `${tid}.json`),
        brainDir,
      );
      const hdr = readChildTranscriptHeader(directLog);
      if (metaExists || hdr?.sender === sid.toLowerCase()) {
        return { kind: "transcript", path: directLog };
      }
    }
  }

  // 4) 父会话脑目录历史子代理发现与消歧（使已完工的老会话无需重跑即可直接展示过程）
  const cands = collectParentSubagentCandidates(sid, brainDir);
  const picked = pickBestCandidate(cands, { toolId: tid, ...hint });
  if (picked) return { kind: "transcript", path: picked.logPath };
  return null;
}

/** 供 engine-agy-adapter 暴露为 poolPort().readAgentSteps 的统一入口。 */
export async function readAcpAgentSteps({
  sessionId,
  toolId,
  cwd = "",
  sessionFile = "",
  brainDir = defaultBrainDir(),
  limit = 100,
} = {}) {
  const src = resolveAgentSource({ sessionId, toolId, cwd, sessionFile, brainDir });
  if (!src) return { items: [], more: false };
  if (src.kind === "taskLog") return parseWorkflowTaskLog(src.path);
  return parseAgySubagentTranscript(src.path, { limit });
}
