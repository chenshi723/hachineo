import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG, log } from "./config.mjs";
import { forEachLine } from "./bigfile.mjs";

// ── 子代理联络簿：状态外置 ───────────────────────────────────────────
// 由 ACP 引擎写入派出 / 联络 / 结束记录，落盘到 <项目目录>/.cccodroid/agents/<会话前 8 位>/（共享存储项目落私有目录）。
//   index.jsonl                  一行一件事（只有网关写）
//   <序号>-<名字>-<id 前 6 位>/brief.md   交代：派出时的 prompt
//                              report.md  汇报：结束时的最后一段正文
//                              msgs/…md   长消息的全文（超过 LONG 字就替它存一份）
// 界面永远不解析子代理的完整记录：卡片只靠 ag 事件和 index.jsonl。

const LONG = 300;           // 消息正文超过这么多字，替它存成文件
const WHY_MAX = 80;
const slug = (s) => String(s || "agent").replace(/[\/\\:*?"<>|\s]+/g, "_").replace(/^_+|_+$/g, "").slice(0, 24) || "agent";
const firstLine = (s) => String(s || "").split("\n").map((x) => x.trim()).find(Boolean) || "";
const clip = (s, n) => { s = String(s || ""); return s.length > n ? s.slice(0, n - 1) + "…" : s; };
const stamp = () => new Date().toISOString().replace(/[-:]/g, "").replace(/\..*/, "").replace("T", "-");

/** 某会话的落盘目录（按会话 cwd）。项目在共享存储（/sdcard）上时改放 home 私有目录：
 *  交代和汇报都是对话派生的内容，放在共享存储上任何有存储权限的应用都读得到（审查 10-29 第六份 低2） */
const SHARED = /^\/(sdcard|storage|mnt)\//;
const realCwd = (cwd) => { try { return fs.realpathSync(cwd); } catch { return path.resolve(cwd); } };
export const onShared = (cwd) => SHARED.test(realCwd(cwd) + "/");
const legacyDir = (cwd, sessionId) => path.join(cwd, ".cccodroid", "agents", String(sessionId).slice(0, 8));
/** 共享存储上的项目，联络簿的私有根目录（run 把它 --add-dir 给 claude，读汇报不用再要授权） */
export const privateAgentsBase = (cwd) => path.join(CFG.home, ".cccodroid", "agents", crypto.createHash("sha256").update(realCwd(cwd)).digest("hex").slice(0, 12));
export const agentsDir = (cwd, sessionId) => !onShared(cwd) ? legacyDir(cwd, sessionId) : path.join(privateAgentsBase(cwd), String(sessionId).slice(0, 8));

/** 读某会话的联络簿（界面翻历史用）。最多 n 行，取最后的 */
export function readAgentIndex(cwd, sessionId, n = 2000) {
  try {
    let f = path.join(agentsDir(cwd, sessionId), "index.jsonl");
    if (!fs.existsSync(f)) f = path.join(legacyDir(cwd, sessionId), "index.jsonl");      // 0.5.5 及以前落在项目目录里的
    const lines = fs.readFileSync(f, "utf8").trim().split("\n");
    return lines.slice(-n).map((l) => { try { return JSON.parse(l); } catch { return null; } }).filter(Boolean);
  } catch { return []; }
}

/** 汇总留给主会话的话：不单独叫醒它（最后一个后台子代理的结束通知已经叫醒过一次，再塞一条就要多回一轮），
 *  存在会话目录里，等用户下一条消息作为第二段带进去。取走即删；几批没取就攒在一起 */
const NOTE = "note.txt";
export function takeAgentNote(cwd, sessionId) {
  if (!cwd || !sessionId) return "";
  const f = path.join(agentsDir(cwd, sessionId), NOTE);
  try { const t = fs.readFileSync(f, "utf8").trim(); fs.unlinkSync(f); return t; } catch { return ""; }
}

const AGENT_BOOK_ERR_WINDOW_MS = 30_000;
const agentBookIoErrs = new Map();
function logAgentBookIoErr(op, err) {
  const now = Date.now();
  const prev = agentBookIoErrs.get(op);
  if (!prev || now - prev.at >= AGENT_BOOK_ERR_WINDOW_MS) {
    const suppressed = prev?.suppressed || 0;
    agentBookIoErrs.set(op, { at: now, suppressed: 0 });
    const extra = suppressed > 0 ? `（此前同类失败已折叠 ${suppressed} 次）` : "";
    log(`[agents] 子代理联络簿 ${op} 写盘失败：${err?.code || err?.message || err}${extra}`);
  } else {
    prev.suppressed++;
  }
}

/** ACP 子代理落盘（F-1）：acp.mjs 的 trackAcpToolSideEffects 直接写联络簿，与 CLI 的 agentBook 同格式
 *  （index.jsonl + brief.md/report.md），刷新/重进后 readAgentIndex 仍能读到卡片。无 cwd/会话号时静默跳过。 */
export function acpAgentSpawn(cwd, sessionId, { id, name, prompt }) {
  if (!cwd || !sessionId || !id) return null;
  try {
    const dir = agentsDir(cwd, sessionId);
    fs.mkdirSync(dir, { recursive: true });
    const gi = path.join(cwd, ".cccodroid", ".gitignore");
    if (!onShared(cwd) && !fs.existsSync(gi)) fs.writeFileSync(gi, "*\n");
    const seq = fs.readdirSync(dir).filter((x) => /^\d+-/.test(x)).length + 1;
    const rawId = String(id).replace(/[^\w-]/g, "_");
    const idTag = rawId.length > 8 ? rawId.slice(-6) : rawId.slice(0, 6);
    const d = path.join(dir, `${String(seq).padStart(2, "0")}-${slug(String(name || "agent"))}-${idTag}`);
    fs.mkdirSync(d, { recursive: true });
    fs.writeFileSync(path.join(d, "brief.md"), `# ${name}\n\n${prompt || ""}\n`);
    fs.appendFileSync(path.join(dir, "index.jsonl"), JSON.stringify({ at: Date.now(), k: "spawn", id: String(id), tool: String(id),
      name: String(name || "agent").slice(0, 60), parent: null, depth: 1, bg: true, file: path.join(d, "brief.md"), by: "main" }) + "\n");
    return d;
  } catch (e) { logAgentBookIoErr("spawn", e); return null; }
}
/** ACP 子代理被 send_message 重新派活落盘（k:"resume"，与 CLI agentBook 同格式） */
export function acpAgentResume(cwd, sessionId, { id, at = Date.now() }) {
  if (!cwd || !sessionId || !id) return;
  try {
    const dir = agentsDir(cwd, sessionId);
    fs.mkdirSync(dir, { recursive: true });
    fs.appendFileSync(path.join(dir, "index.jsonl"), JSON.stringify({ at, k: "resume", id: String(id) }) + "\n");
  } catch (e) { logAgentBookIoErr("resume", e); }
}
/** ACP 子代理联络落盘（MIG-25 / F-1）：send_message 的 msg 写 index.jsonl，
 *  长正文（>300 字）另存 msgs/*.md（与 CLI 的 agentBook 同格式），断线重连后 readAgentIndex 仍能读到。
 *  无 cwd/会话号时静默跳过。 */
export function acpAgentMsg(cwd, sessionId, { mid, from = "main", to = "subagent", why, body }) {
  if (!cwd || !sessionId || !mid) return null;
  try {
    const dir = agentsDir(cwd, sessionId);
    fs.mkdirSync(dir, { recursive: true });
    let file = null;
    const text = String(body || "");
    if (text.length > LONG) {
      file = path.join(dir, "msgs", `${stamp()}-${slug(from)}-to-${slug(to)}-${slug(String(mid).slice(-8))}.md`);
      fs.mkdirSync(path.dirname(file), { recursive: true });
      fs.writeFileSync(file, text + "\n");
    }
    fs.appendFileSync(path.join(dir, "index.jsonl"), JSON.stringify({ at: Date.now(), k: "msg", mid: String(mid),
      from: String(from), to: String(to), why: clip(String(why || "").trim() || firstLine(text), WHY_MAX), file }) + "\n");
    return file;
  } catch (e) { logAgentBookIoErr("msg", e); return null; }
}
/** ACP send_message 的送达回执落盘（与 msg 配对，k:"msg_ok"）。 */
export function acpAgentMsgOk(cwd, sessionId, { mid, ok, err }) {
  if (!cwd || !sessionId || !mid) return;
  try {
    const dir = agentsDir(cwd, sessionId);
    fs.mkdirSync(dir, { recursive: true });
    fs.appendFileSync(path.join(dir, "index.jsonl"), JSON.stringify({ at: Date.now(), k: "msg_ok", mid: String(mid),
      ok: !!ok, ...(ok ? {} : { err: clip(String(err || ""), 120) }) }) + "\n");
  } catch (e) { logAgentBookIoErr("msg_ok", e); }
}
export function acpAgentDone(cwd, sessionId, { id, dir, name, status, why, report, convId = null, logPath = null }) {
  if (!cwd || !sessionId || !id) return null;
  try {
    const d = agentsDir(cwd, sessionId);
    fs.mkdirSync(d, { recursive: true });
    let file = null;
    if (dir && report) {
      fs.mkdirSync(dir, { recursive: true });
      file = path.join(dir, "report.md");
      try { if (fs.existsSync(file)) fs.renameSync(file, path.join(dir, "report.prev.md")); } catch (e) { log(`[agents] 备份旧报告失败：${e?.message || e}`); }
      fs.writeFileSync(file, `# ${name || "agent"}\n\n${String(report).slice(0, 20000)}\n`);
    }
    fs.appendFileSync(path.join(d, "index.jsonl"), JSON.stringify({
      at: Date.now(), k: "done", id: String(id),
      status, why: clip(String(why || ""), WHY_MAX), file,
      ...(convId ? { convId: String(convId) } : {}),
      ...(logPath ? { logPath: String(logPath) } : {}),
    }) + "\n");
    return file;
  } catch (e) { logAgentBookIoErr("done", e); return null; }
}

/** 这一轮没送到模型：取走的汇总放回去，排在这期间新攒的前面 */
export function putAgentNote(cwd, sessionId, text) {
  if (!cwd || !sessionId || !text) return;
  const f = path.join(agentsDir(cwd, sessionId), NOTE);
  try { let cur = ""; try { cur = fs.readFileSync(f, "utf8"); } catch (e) { if (e?.code !== "ENOENT") log(`[agents] 读取既有便签失败：${e?.message || e}`); } fs.writeFileSync(f, text.trim() + "\n" + cur); } catch (e) { log(`[agents] 写入代理便签失败：${e?.message || e}`); }
}

/** 翻历史时补齐：派出了、没有结束记录、眼下也不在跑的，按已停止算（旧版网关被停时没补记录；网关被杀时也来不及记） */
export function settleAgentRecs(recs, liveIds = new Set()) {
  const ended = new Set(), last = new Map();
  for (const r of recs) {
    if (r.k === "spawn" || r.k === "resume") { ended.delete(r.id); last.set(r.id, r.at || 0); }
    else if (r.k === "done") ended.add(r.id);
    else if (r.from && last.has(r.from)) last.set(r.from, Math.max(last.get(r.from), r.at || 0));
  }
  const add = [];
  for (const [id, at] of last) if (!ended.has(id) && !liveIds.has(id)) add.push({ at, k: "done", id, status: "stopped", why: "", file: null });
  return add.length ? [...recs, ...add] : recs;
}

/** 旧会话（没有联络簿的）：从 claude 自己的记录里推出同样格式的记录，只在内存里给界面看，不往项目里写文件。
 *  派出 = subagents/agent-*.meta.json；联络 = 主会话和各子代理记录里的 SendMessage；结束 = meta.finished + 最后一段正文 */
// 导入的 / 旧代理会话每次打开代理卡都要现推：按文件大小和改动时间记住结果，别回回全量扫（#72）
const BACKFILL_CACHE = new Map(), BACKFILL_KEEP = 16;
export function backfillAgents(sessionFile) {
  const sub = path.join(sessionFile.replace(/\.jsonl$/, ""), "subagents");
  let names; try { names = fs.readdirSync(sub).filter((n) => n.endsWith(".meta.json")); } catch { return []; }
  // 签名要含 meta 的完整路径：以前只列裸文件名，stat 不到实际 meta；只改 finished / toolUseId 不会让缓存失效（#189）
  const sig = [sessionFile, ...[...names].sort().map((n) => path.join(sub, n)), ...names.map((n) => path.join(sub, n.replace(/\.meta\.json$/, ".jsonl")))]
    .map((p) => { try { const st = fs.statSync(p); return p + ":" + st.size + ":" + st.mtimeMs; } catch { return p; } }).join("|");
  const hit = BACKFILL_CACHE.get(sessionFile);
  if (hit && hit.sig === sig) return hit.recs.map((r) => ({ ...r }));
  const recs = backfillScan(sessionFile, sub, names);
  BACKFILL_CACHE.delete(sessionFile); BACKFILL_CACHE.set(sessionFile, { sig, recs });
  while (BACKFILL_CACHE.size > BACKFILL_KEEP) BACKFILL_CACHE.delete(BACKFILL_CACHE.keys().next().value);
  return recs.map((r) => ({ ...r }));
}
function backfillScan(sessionFile, sub, names) {
  // 只解析用得上的行：发 SendMessage 的、它们的结果、首尾两行（时间）、最后一条带正文的回复；
  // 动辄几十 MB 的工具结果行只做一次字符串查找就跳过，也不留在内存里（#72）
  const lines = (f) => {
    const out = [], ids = [];
    let first = null, lastLine = "", textLine = "";
    const parse = (l) => { try { return JSON.parse(l); } catch { return null; } };
    try {
      forEachLine(f, (l) => {
        if (!l) return;
        if (first === null) first = parse(l);
        lastLine = l;
        if (l.includes('"SendMessage"')) {
          const ev = parse(l);
          if (ev) { out.push(ev); if (ev.type === "assistant") for (const c of ev.message?.content || []) if (c.type === "tool_use" && c.name === "SendMessage" && c.id) ids.push(c.id); }
        } else if (ids.length && l.includes('"tool_result"') && ids.some((id) => l.includes(id))) {
          // 子串只是初筛（别的结果正文里也可能原样带着这个 id），解析后按 tool_use_id 精确认，认不上就不留
          const ev = parse(l);
          if (ev && (ev.message?.content || []).some?.((c) => c.type === "tool_result" && ids.includes(c.tool_use_id))) out.push(ev);
        }
        // 结果正文里出现的同样字样是转义过的（\"type\"），不会误中
        if (l.includes('"type":"assistant"') && l.includes('"type":"text"')) textLine = l;
      });
    } catch (e) { if (e?.code !== "ENOENT") log(`[agents] 扫描子代理日志尾行失败：${e?.message || e}`); }
    const lastEv = lastLine ? parse(lastLine) : null, textEv = textLine ? parse(textLine) : null;
    let lastText = "";
    if (textEv?.type === "assistant") for (const c of textEv.message?.content || []) if (c.type === "text" && c.text) lastText = c.text;
    return { evs: out, first, last: lastEv, lastText };
  };
  const agents = [];
  for (const n of names) {
    let m; try { m = JSON.parse(fs.readFileSync(path.join(sub, n), "utf8")); } catch { continue; }
    const id = n.replace(/^agent-/, "").replace(/\.meta\.json$/, "");
    const f = path.join(sub, n.replace(/\.meta\.json$/, ".jsonl"));
    let at = 0; try { const st = fs.statSync(f); at = Math.floor(st.birthtimeMs || st.mtimeMs || 0); } catch { /* 对应 jsonl 尚未落盘时时间记 0 */ }
    agents.push({ id, m, f, at });
  }
  agents.sort((a, b) => a.at - b.at);
  const ids = new Set(agents.map((a) => a.id)), recs = [];
  const sends = (evs, from, at0) => {
    const res = new Map();
    for (const ev of evs) for (const c of ev.message?.content || []) if (c.type === "tool_result") res.set(c.tool_use_id, c);
    for (const ev of evs) {
      if (ev.type !== "assistant") continue;
      for (const c of ev.message?.content || []) {
        if (c.type !== "tool_use" || c.name !== "SendMessage" || !c.input) continue;
        const body = typeof c.input.message === "string" ? c.input.message : JSON.stringify(c.input.message ?? "");
        let to = String(c.input.to || "main").replace(/\s*\[.*\]$/, "");
        if (to !== "main") { const hit = [...ids].find((x) => x.startsWith(to)) || agents.find((a) => a.m.description === to)?.id; if (hit) to = hit; }
        const at = Date.parse(ev.timestamp) || at0;
        recs.push({ at, k: "msg", mid: c.id, from, to, why: clip(String(c.input.summary || "").trim() || firstLine(body), WHY_MAX), file: null });
        const r = res.get(c.id);
        if (r) {
          const txt = typeof r.content === "string" ? r.content : (r.content || []).map((x) => x.text || "").join("");
          recs.push({ at, k: "msg_ok", mid: c.id, ok: !r.is_error && !/"success"\s*:\s*false/.test(txt) });
        }
      }
    }
  };
  sends(lines(sessionFile).evs, "main", 0);
  for (const a of agents) {
    const { evs, first, last: lastEv, lastText } = lines(a.f);
    const t0 = Date.parse(first?.timestamp) || a.at;
    recs.push({ at: t0, k: "spawn", id: a.id, tool: a.m.toolUseId || "", name: String(a.m.description || a.m.agentType || "agent").slice(0, 60),
                parent: a.m.parentAgentId || null, depth: a.m.spawnDepth || (a.m.parentAgentId ? 2 : 1), bg: a.m.requestShape === "background", file: null, by: a.m.parentAgentId || "main" });
    sends(evs, a.id, t0);
    if (a.m.finished) recs.push({ at: Date.parse(lastEv?.timestamp) || t0, k: "done", id: a.id, status: "done", why: clip(firstLine(lastText), WHY_MAX), file: null });
  }
  return recs.sort((x, y) => x.at - y.at);
}
