import fs from "node:fs";
import path from "node:path";
import readline from "node:readline";
import { CFG, LAST_LANG, PATHS, SID_RE, log, reqLang, tr, tz } from "./config.mjs";
import {
  MISC, NAMES, PEEK_CACHE, PINS,
  findSessionFile, forgetMisc, listSessions, peekSession,
  saveMisc, saveNames, savePins, sessionMisc, sessionTitle,
  setSessionMisc, setSessionName, setSessionPin,
} from "./session-meta.mjs";
export {
  MISC, NAMES, PEEK_CACHE, PINS,
  findSessionFile, forgetMisc, listSessions, peekSession,
  saveMisc, saveNames, savePins, sessionMisc,
};
import { TRASH_KEEP_DAYS, exportSessions, deleteMessage, importSessions, listTrash, purgeTrash, restoreSession, trashPresence, trashSession, undoDelete } from "./sessionops.mjs";
import { forkSession, reconcileSessionHistoryTx, rewindTurn } from "./session-fork.mjs";
import { readHistoryTxForSession } from "./session-history-tx.mjs";
import { backfillAgents, readAgentIndex, settleAgentRecs } from "./agents.mjs";
import { bodyToFile } from "./bigfile.mjs";
import { agentFilesOf, readSessionPage, transcriptItems } from "./transcript.mjs";
import { bindRetireIdlePort, isRetireIdlePortBound, retireIdleSession, runOfSession } from "./runs.mjs";
export { bindRetireIdlePort, isRetireIdlePortBound };
import { NEXT, readJsonObj, sendJson } from "./http.mjs";
import { isInjected } from "./integrity.mjs";
import { poolPort } from "./engine-port.mjs";
import { reconcileCodexThreads } from "./session-rollout.mjs";
import { publish } from "./bus.mjs";

// ── 会话内容搜索 ──
// 每个 jsonl 只抽人和助手的正文（跳过工具结果、<…> 包起来的系统注入），按读到的字节偏移增量追加。
// 索引放内存：首次搜索要扫一遍全部会话，之后只读新追加的部分。
const SEARCH_IDX = new Map();   // file → { off, text, lower, skip }
// 常驻上限（按字符，text + lower 两份 UTF-16 约 4 字节/字）：最近的会话常驻，超出的旧会话搜时现读、用完就扔，
// 搜得全但内存有顶（审查 中5）。单个会话另设上限：超了不建索引、查询时流式扫，避免一个 32 MB 的中文会话把 RSS 顶到几百 MB（195-Q.3）
const SEARCH_KEEP_CHARS = 16e6;
const SEARCH_FILE_KEEP = 4e6;
const SEARCH_STREAM_SIZE = Number(process.env.CCAPP_SEARCH_STREAM_SIZE) || (12 << 20);
const normText = (s) => String(s).normalize("NFKC").toLowerCase();
function searchText(line) {
  if (line.length > 4e6 || !(line.includes('"user"') || line.includes('"assistant"'))) return "";
  let ev; try { ev = JSON.parse(line); } catch { return ""; }
  // 侧链（子代理）和压缩摘要是另一条线的内容，界面不显示，不放进人看的搜索（200-15-04）
  if ((ev.type !== "user" && ev.type !== "assistant") || ev.isMeta || ev.isSidechain || ev.isCompactSummary) return "";
  const c = ev.message?.content, out = [];
  if (typeof c === "string") out.push(c);
  else if (Array.isArray(c)) for (const b of c) if (b && b.type === "text" && typeof b.text === "string") out.push(b.text);
  return out.filter((t) => t && !isInjected(t)).join(" ").replace(/\s+/g, " ").trim();
}
/** 大文件不建索引，按查询流式扫（内存有顶，搜得全；每查一次读一遍） */
async function streamSearch(file, needle) {
  let count = 0, snippet = "";
  const rl = readline.createInterface({ input: fs.createReadStream(file), crlfDelay: Infinity });
  try {
    for await (const line of rl) {
      const t = searchText(line);
      if (!t) continue;
      const low = normText(t), src = t.length === low.length ? t : low;
      let i = low.indexOf(needle);
      while (i >= 0 && count < 99) {
        count++;
        if (!snippet) { const a = Math.max(0, i - 30), b = Math.min(src.length, i + needle.length + 60); snippet = (a > 0 ? "…" : "") + src.slice(a, b).replace(/\n/g, " ") + (b < src.length ? "…" : ""); }
        i = low.indexOf(needle, i + needle.length);
      }
      if (count >= 99) break;
    }
  } finally { rl.close(); }
  return { count, snippet };
}
// 增量的前提是文件只往后追加。删消息（整份重写）、撤销（抄回备份）、导入覆盖都不是：长度可能还变长了，
// 照旧偏移接着读会留着已删的命中、漏掉恢复的正文（审查 B14）。所以记下 inode 和偏移前 64 字节，对不上就从头建
const SEARCH_TAIL = 64;
async function indexTail(fh, off) {
  if (!off) return "";
  const n = Math.min(SEARCH_TAIL, off), buf = Buffer.alloc(n);
  const { bytesRead } = await fh.read(buf, 0, n, off - n);
  return buf.subarray(0, bytesRead).toString("base64");
}
const SEARCH_MAX_LINE = 4 << 20;
async function indexSessionFile(file, size) {
  let e = SEARCH_IDX.get(file);
  if (!e || size < e.off) e = { off: 0, text: "", lower: "", skip: false, dropping: false };
  // 文件本身就很大：不建索引，查询时流式扫（Q.3）
  if (size > SEARCH_STREAM_SIZE) { e = { off: size, text: "", lower: "", skip: true, dropping: false }; SEARCH_IDX.set(file, e); return e; }
  if (e.skip) return e;
  if (e.off) {
    const fh = await fs.promises.open(file, "r");
    try {
      const st = await fh.stat();
      if (st.ino !== e.ino || (await indexTail(fh, e.off)) !== e.tail) e = { off: 0, text: "", lower: "", skip: false, dropping: false };
    } finally { await fh.close(); }
  }
  if (size > e.off) {
    const fh = await fs.promises.open(file, "r");
    try {
      e.ino = (await fh.stat()).ino;
      let pos = e.off, carry = [], carryLen = 0, dropping = !!e.dropping;
      const parts = [];
      while (pos < size) {
        const buf = Buffer.alloc(Math.min(4 << 20, size - pos));
        const { bytesRead } = await fh.read(buf, 0, buf.length, pos);
        if (!bytesRead) break;
        pos += bytesRead;
        const slice = buf.subarray(0, bytesRead);
        let start = 0;
        while (start < slice.length) {
          const nl = slice.indexOf(10, start);
          if (nl < 0) {
            const seg = slice.subarray(start);
            if (!dropping) {
              if (carryLen + seg.length > SEARCH_MAX_LINE) {
                carry = []; carryLen = 0; dropping = true;
              } else {
                carry.push(Buffer.from(seg)); carryLen += seg.length;
              }
            }
            break;
          }
          const seg = slice.subarray(start, nl);
          start = nl + 1;
          if (dropping) {
            dropping = false; carry = []; carryLen = 0;
            continue;
          }
          if (carryLen + seg.length <= SEARCH_MAX_LINE) {
            const line = (carry.length ? Buffer.concat([...carry, seg]) : seg).toString("utf8");
            const t = searchText(line);
            if (t) parts.push(t);
          }
          carry = []; carryLen = 0;
        }
        await new Promise((r) => setImmediate(r));   // 别一口气把事件循环占住
      }
      // 末行不带换行（导入的、被打断的记录）：能解析成完整 JSON 就收进来，不然最后一条正文永远搜不到（200-15-03）
      if (!dropping && carry.length) {
        const tail = Buffer.concat(carry).toString("utf8");
        try { JSON.parse(tail.trim()); const t = searchText(tail); if (t) parts.push(t); pos = size; carry = []; carryLen = 0; } catch {}
      }
      e.dropping = dropping;
      e.off = dropping ? pos : (pos - carryLen);   // 半行留到下次；超长半行已进入 dropping 丢弃态，推进偏移防重复扫
      e.tail = await indexTail(fh, e.off);
      if (parts.length) {
        const add = (e.text ? "\n" : "") + parts.join("\n");
        e.text += add;
        e.lower += normText(add);   // NFKC + 小写：前后端归一化口径一致（200-15-06）
        if (e.text.length > SEARCH_FILE_KEEP) { e = { off: size, text: "", lower: "", skip: true, dropping: false }; SEARCH_IDX.set(file, e); return e; }
      }
    } finally { await fh.close(); }
  }
  SEARCH_IDX.set(file, e);
  return e;
}
let searchChain = Promise.resolve();
let importBusy = false;
export function searchSessions(q) {
  const run = searchChain.then(() => searchSessionsNow(q));
  searchChain = run.catch(() => {});
  return run;
}
async function searchSessionsNow(q) {
  // 按码点截 200：以前按 UTF-16 码元切，可能切在代理对中间，长查询还会假命中（200-15-12）
  const needle = normText([...String(q || "").replace(/\s+/g, " ").trim()].slice(0, 200).join(""));
  if (!needle) return { q, results: [] };
  const t0 = Date.now();
  const files = [];
  let dirs = [];
  try { dirs = fs.readdirSync(PATHS.projects, { withFileTypes: true }).filter((d) => d.isDirectory()); } catch {}
  for (const d of dirs) {
    const dir = path.join(PATHS.projects, d.name);
    let names = [];
    try { names = fs.readdirSync(dir, { withFileTypes: true }).filter((d) => d.isFile() && d.name.endsWith(".jsonl")).map((d) => d.name); } catch { continue; }
    for (const f of names) {
      const full = path.join(dir, f);
      try { const st = fs.statSync(full); files.push({ id: f.slice(0, -6), file: full, mtime: st.mtimeMs, size: st.size, ino: st.ino }); } catch {}
    }
  }
  files.sort((a, b) => b.mtime - a.mtime);
  const seen = new Set(files.map((f) => f.file));
  for (const k of SEARCH_IDX.keys()) if (!seen.has(k)) SEARCH_IDX.delete(k);

  const results = [];
  let kept = 0;
  for (const f of files) {
    const meta = peekSession(f.file, { size: f.size, mtimeMs: f.mtime, ino: f.ino });
    const title = sessionTitle(f.id, meta);
    let e;
    try { e = await indexSessionFile(f.file, f.size); } catch { continue; }
    kept += e.text.length;
    if (kept > SEARCH_KEEP_CHARS) SEARCH_IDX.delete(f.file);
    let i = -1, count = 0, snippet = "";
    if (e.skip) {
      // 大文件没建索引：流式扫一遍（内存有顶，搜得全）
      const s = await streamSearch(f.file, needle);
      count = s.count; snippet = s.snippet;
      i = count ? 0 : -1;
    } else {
      i = e.lower.indexOf(needle);
      if (i >= 0) {
        // 归一化可能改变长度（NFKC / 个别字符小写后变长）：对不上时用归一化文本出摘录，别切错原文
        const src = e.text.length === e.lower.length ? e.text : e.lower;
        const a = Math.max(0, i - 30), b = Math.min(src.length, i + needle.length + 60);
        snippet = (a > 0 ? "…" : "") + src.slice(a, b).replace(/\n/g, " ") + (b < src.length ? "…" : "");
        for (let j = i; j >= 0 && count < 99; j = e.lower.indexOf(needle, j + needle.length)) count++;
      }
    }
    const inTitle = normText(title).includes(needle);
    if (!inTitle && i < 0) continue;
    results.push({
      id: f.id, title, renamed: !!NAMES[f.id], cwd: meta.cwd, mtime: Math.floor(f.mtime), created: meta.created || 0,
      pinned: PINS[f.id] || 0, sizeKb: Math.round(f.size / 1024), snippet, count, inTitle,
    });
  }
  const ms = Date.now() - t0;
  if (ms > 1500) log(`会话搜索 ${files.length} 个文件用了 ${ms}ms`);
  return { q, results: results.slice(0, 100), total: results.length, ms };
}

/** 恢复待发消息时用：existsSync 把读错也当作不存在。没能检查完项目目录时宁可保留消息。 */
export function sessionPresence(id) {
  if (typeof id !== "string" || !SID_RE.test(id)) return "missing";
  let dirs;
  try { dirs = fs.readdirSync(PATHS.projects, { withFileTypes: true }); }
  catch { return "unreadable"; }
  let result = "missing";
  for (const dir of dirs) {
    if (!dir.isDirectory()) continue;
    const file = path.join(PATHS.projects, dir.name, id + ".jsonl");
    try {
      const st = fs.statSync(file, { throwIfNoEntry: false });
      if (!st) continue;
      if (!st.isFile()) { result = "unreadable"; continue; }
      fs.accessSync(file, fs.constants.R_OK);
      return "present";
    } catch (e) {
      // 有一处读错仍继续找：同一会话可能被复制到另一个项目。
      if (e.code !== "ENOENT") result = "unreadable";
    }
  }
  // 不把回收搬移未收口时短暂不可见的历史当作已删除；队列可等存储恢复再判断。
  return result === "missing" && trashPresence(id) === "unreadable" ? "unreadable" : result;
}

// ── 路由：/api/sessions/search /api/sessions /api/sessions/trash /api/trash /api/trash/restore /api/trash/purge /api/sessions/export /api/sessions/import /api/session/ ──
/** 只剩后台任务的 idle 轮：经组装端同步注入的 retireIdle 端口结束它、等待收尾（最多 8 秒）并复核，再删会话 / 删消息（195-A.3）。
 *  真正在生成的或存在活跃 idleBurst 返回 false（调用方回 409）；缺接线显式报 503。 */
export function idleRetired(id, opts) {
  return retireIdleSession(id, (sid) => poolPort().hasIdleBurst(sid), opts);
}

export async function routeSessions(req, res, u, p) {
  // ── 会话 ──
  if (req.method === "GET" && p === "/api/sessions/search") {
    return sendJson(res, 200, await searchSessions(String(u.searchParams.get("q") || "")));
  }
  if (req.method === "GET" && p === "/api/sessions") {
    // limit：界面点「再显示」逐次加 150；首次列表每个文件要读开头取标题，所以默认只给最近 150 个
    const limit = Math.min(5000, Math.max(150, parseInt(u.searchParams.get("limit"), 10) || 150));
    const list = listSessions(limit);
    // 会话目录读不了：以前回 200 空表，和「真的没有会话」分不出来（FIND-015）。界面会显示这条错误并给重试
    if (list.error) return sendJson(res, 500, { ok: false, error: "read_failed", message: tz("会话列表读不出来（{msg}），不是没有会话；检查存储权限后再刷新。", { msg: list.error }) });
    const cwdParam = String(u.searchParams.get("cwd") || "").trim();
    const rec = await reconcileCodexThreads(list, {
      cwd: cwdParam,
      limit,
      names: NAMES,
      pins: PINS,
      misc: MISC,
      isTrashed: (id) => trashPresence(id) !== "missing",
    });
    // total：用户能看到的会话一共多少个（不含后台守护会话）。列表只给最近 limit 个（加置顶），界面据此说「最近 N 个，共 M 个」（#178-3）
    return sendJson(res, 200, { sessions: rec.sessions, workspace: CFG.workspace, count: rec.sessions.length, total: rec.total });
  }
  // ── 会话管理：批量进回收站 / 回收站 / 导出 / 导入 ──
  if (req.method === "POST" && p === "/api/sessions/trash") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    // busy：正在生成没删；failed：已经不在了（别处删了、已在回收站）或删的时候出错——界面分开说（#176-2）
    const done = [], failed = [], busy = [], seen = new Set();
    for (const rawId of [].concat(b.ids || [])) {
      const id = String(rawId);
      if (seen.has(id)) continue;
      seen.add(id);
      if (runOfSession(id) || poolPort().hasIdleBurst(id)) { busy.push(id); failed.push(id); continue; }
      try { (trashSession(id).ok ? done : failed).push(id); } catch { failed.push(id); }
    }
    if (done.length) {
      log(`${done.length} 个会话进回收站`);
      publish({ type: "sessions_changed", op: "trash", ids: done });
    }
    return sendJson(res, 200, { ok: true, done, failed, busy });
  }
  if (req.method === "GET" && p === "/api/trash") {
    return sendJson(res, 200, { items: listTrash(), keepDays: TRASH_KEEP_DAYS });
  }
  if (req.method === "POST" && p === "/api/trash/restore") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const done = [], failed = [];
    for (const id of [].concat(b.ids || [])) {
      let r; try { r = restoreSession(String(id)); } catch (e) { r = { ok: false, error: e.message }; }
      (r.ok ? done : failed).push(r.ok ? id : { id, error: r.error });
    }
    if (done.length) publish({ type: "sessions_changed", op: "restore", ids: done });
    return sendJson(res, 200, { ok: true, done, failed });
  }
  if (req.method === "POST" && p === "/api/trash/purge") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    try {
      const ids = b.all ? listTrash({ strict: true }).map((m) => m.id) : [].concat(b.ids || []).map(String);
      const n = await purgeTrash(ids);
      log(`回收站：彻底删除 ${n} 个会话`);
      if (n > 0) publish({ type: "sessions_changed", op: "purge", ids, purged: n });
      return sendJson(res, 200, { ok: true, purged: n });
    } catch (e) {
      const status = Number.isInteger(e?.status) && e.status >= 400 && e.status < 600 ? e.status : 500;
      return sendJson(res, status, { ok: false, error: e.message, message: tz("删除失败：{msg}", { msg: e.message }), purged: e.purged ?? 0 });
    }
  }
  if (req.method === "POST" && p === "/api/sessions/export") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const ids = b.all ? listSessions(100000).map((x) => x.id) : [].concat(b.ids || []).map(String);
    try {
      const r = await exportSessions(ids);
      log(`导出 ${r.count} 个会话 → ${r.file}`);
      return sendJson(res, 200, { ok: true, ...r, shared: !!process.env.CCAPP_SHARED && r.file.startsWith(process.env.CCAPP_SHARED) });
    } catch (e) { return sendJson(res, 400, { ok: false, message: e.message }); }
  }
  if (req.method === "POST" && p === "/api/sessions/import") {
    // 请求体直接落盘、逐条解压写盘（gw/bigfile.mjs），内存不跟包大小走：1 GB 以上的会话也导得进。
    // 一次只导一个（审查 10-30 第九份 中3）；包上限是 zip32 的 4 GB，解出来的总量受剩余空间限制
    if (importBusy) { req.resume(); return sendJson(res, 409, { ok: false, message: tz("上一个导入还没完，等它结束再导") }); }
    // 先按请求声明的大小看空间：包和解出来的都要落盘，不够就别开始写（审查 v0513b 低-5）
    const want = Number(req.headers["content-length"]) || 0;
    let free = Infinity; try { const st = fs.statfsSync(CFG.home); free = st.bavail * st.bsize; } catch {}
    if (want && free < want * 2 + (512 << 20)) { req.resume(); return sendJson(res, 507, { ok: false, message: tz("存储空间不够了") }); }
    importBusy = true;
    const tmp = path.join(CFG.home, `.import-${Date.now()}.zip`);
    try {
      // 没写 Content-Length（分块上传）的上面查不了：按剩余空间给个顶，别把存储写满（11-03 审查 I-8）
      await bodyToFile(req, tmp, Math.min(0xffffffff, Number.isFinite(free) ? Math.max(0, Math.floor((free - (512 << 20)) / 2)) : 0xffffffff));
      const r = await importSessions(tmp);
      log(`导入会话：${r.imported.length} 个，跳过 ${r.skipped.length} 个`);
      if (r.imported.length) publish({ type: "sessions_changed", op: "import", ids: r.imported });
      return sendJson(res, 200, { ok: true, ...r });
    } catch (e) { if (e.imported?.length) log(`导入会话：放好 ${e.imported.length} 个后出错`); return sendJson(res, 400, { ok: false, message: e.message, imported: e.imported || [] }); }
    finally { importBusy = false; fs.rmSync(tmp, { force: true }); }
  }
  if (p.startsWith("/api/session/")) {
    let rest;
    try { rest = decodeURIComponent(p.slice("/api/session/".length)); } catch { return sendJson(res, 400, { error: "bad path" }); }
    const [id, action] = rest.split("/");
    if (!/^[A-Za-z0-9_-]{1,80}$/.test(id || "")) return sendJson(res, 400, { error: "bad session id" });
    const found = findSessionFile(id);

    // 子代理联络簿：有落盘的读落盘（网关跑的时候记的），没有就从 claude 的记录里现推（旧会话，不写文件）
    if (req.method === "GET" && action === "agents") {
      const acpLiveIds = poolPort().getLiveAgentIds(id);
      if (!found) {
        const liveRun = runOfSession(id);
        const acpRecs = poolPort().getLiveAgentRecords(id);
        if (acpRecs.length || (liveRun && !liveRun.ended)) {
          const cliLive = liveRun?.agents?.agents;
          const cliRecs = cliLive ? [...cliLive.values()].map((a) => ({
            at: a.at || Date.now(), k: "spawn", id: a.id, tool: a.tool || a.id, name: a.name || "agent",
            parent: a.parent || null, depth: a.depth || 1, bg: !!a.bg, file: null, by: "main",
          })) : [];
          return sendJson(res, 200, { records: [...acpRecs, ...cliRecs], src: "live" });
        }
        return sendJson(res, 404, { error: "not found" });
      }
      const meta = peekSession(found.file);
      let recs = meta.cwd ? readAgentIndex(meta.cwd, id) : [], src = "book";
      if (!recs.length) { recs = backfillAgents(found.file); src = "transcript"; }
      const live = runOfSession(id)?.agents?.agents;
      const liveIds = new Set(acpLiveIds);
      if (live) for (const a of live.values()) if (a.status === "running") liveIds.add(a.id);
      recs = settleAgentRecs(recs, liveIds);
      return sendJson(res, 200, { records: recs, src });
    }

    // 子代理的过程（按需取：点开 Agent 卡的「过程」才读）
    if (req.method === "GET" && action === "agent") {
      if (!found) return sendJson(res, 404, { error: "not found" });
      const f = agentFilesOf(found.file).get(String(u.searchParams.get("tool") || ""));
      if (!f) return sendJson(res, 200, { items: [] });
      // 从尾部异步倒读最近约 400 项：以前给的是开头 400 项，长代理最后几步和汇报反而看不到；
      // 也别为拿尾巴同步从头扫到尾卡住网关（#71）。和翻历史共用 readSessionPage
      const pick = (ev) => ev.type === "user" && typeof ev.message?.content === "string" ? []   // 第一条是主代理给它的提示，Agent 卡参数里已有
        : transcriptItems({ ...ev, isSidechain: false }).filter((it) => it.role !== "thinking" && it.role !== "user" && it.role !== "hookctx");
      let items = [], more = false;
      try { const p = await readSessionPage(f, { limit: 100, pick }); items = p.items; more = p.cursor > 0; } catch {}
      // 截掉的头上别留着「调用被截掉、只剩结果」的孤儿
      if (more) while (items.length && items[0].role === "tool_result") items.shift();
      return sendJson(res, 200, { items, more });
    }

    if (req.method === "DELETE" && !action) {
      if (!found) return sendJson(res, 404, { error: "not found" });
      if (!(await idleRetired(id))) return sendJson(res, 409, { error: "busy", message: tz("这个会话正在生成中。") });
      // 等待空闲轮收尾期间可能已被并发请求删除或新启生成：复核防重复删除与竞态
      if (runOfSession(id) || poolPort().hasIdleBurst(id)) return sendJson(res, 409, { error: "busy", message: tz("这个会话正在生成中。") });
      if (!findSessionFile(id)) return sendJson(res, 404, { error: "not found" });
      // 删除先进回收站（30 天内可恢复），彻底删除走 /api/trash/purge
      let r;
      try { r = trashSession(id); } catch (e) { return sendJson(res, 500, { error: e.message }); }
      if (r.ok) {
        log(`会话进回收站 ${id.slice(0, 8)}`);
        publish({ type: "sessions_changed", op: "trash", ids: [id] });
      }
      // 写不进 meta 是服务端/存储问题，别报成 404（195-N.1）
      return sendJson(res, r.ok ? 200 : r.error === "write_failed" ? 500 : ["busy", "exists"].includes(r.error) ? 409 : 404, r);
    }

    if (req.method === "POST" && action === "rename") {
      const b = await readJsonObj(req, res);
      if (!b) return;
      const name = String(b.title || "").trim().slice(0, 120);
      if (!name) return sendJson(res, 400, { error: "empty" });
      if (!found) return sendJson(res, 404, { error: "not found" });      // 不存在的会话不往名字表里记（审查 v0513b 低-6）
      if (!setSessionName(id, name, { skipUnchanged: false })) return sendJson(res, 500, { ok: false, error: "write_failed", message: tz("没保存上：存储满了或没有权限") });
      publish({ type: "session_meta", sessionId: id, op: "rename", title: name });
      return sendJson(res, 200, { ok: true, title: name });
    }

    // 删一条消息（which: user = 这一轮的提问；bot = 这一轮 Claude 的整条回复），可撤销最近一次
    if (req.method === "POST" && (action === "delmsg" || action === "undodel")) {
      const b = await readJsonObj(req, res);
      if (!b) return;
      // 只剩后台任务的 idle 轮：先结束它（否则永远 409），真正在生成的仍拒绝（195-A.3）
      if (action === "delmsg" && !(await idleRetired(id))) return sendJson(res, 409, { ok: false, error: action, message: tz("这个会话正在生成中，等它答完再删。") });
      if (action === "delmsg" && (runOfSession(id) || poolPort().hasIdleBurst(id))) return sendJson(res, 409, { ok: false, error: action, message: tz("这个会话正在生成中，等它答完再删。") });
      let r;
      try { r = action === "delmsg" ? deleteMessage(id, String(b.userText || ""), Number(b.after) || 0, b.which === "user" ? "user" : "bot", String(b.uuid || "").slice(0, 64), String(b.replyUuid || "").slice(0, 64), Array.isArray(b.offs) ? b.offs.slice(0, 64).map(Number) : []) : undoDelete(id, String(b.undo || "")); }
      catch (e) { r = { ok: false, status: 500, message: e.message }; }
      return sendJson(res, r.ok ? 200 : r.status, r.ok ? r : { ok: false, error: action, message: tr(LAST_LANG, r.message) });
    }

    if (req.method === "GET" && action === "tx") {
      const st = readHistoryTxForSession(id);
      return sendJson(res, 200, {
        ok: st.ok,
        sessionId: id,
        locked: st.locked,
        corrupt: st.corrupt,
        txStatus: st.txStatus,
        tx: st.tx,
        error: st.error,
      });
    }

    if (req.method === "POST" && action === "reconcile") {
      let r;
      try { r = await reconcileSessionHistoryTx(id); }
      catch (e) { r = { ok: false, status: 500, error: e.message, message: e.message }; }
      const code = r.ok ? 200 : (Number.isInteger(r.status) ? r.status : 409);
      return sendJson(res, code, r.message ? { ...r, message: tr(LAST_LANG, r.message) } : r);
    }

    if (req.method === "POST" && action === "fork") {
      const b = await readJsonObj(req, res);
      if (!b) return;
      if (!(await idleRetired(id))) return sendJson(res, 409, { ok: false, error: "fork", message: tz("这个会话正在生成中，等它答完再分叉。") });
      if (runOfSession(id) || poolPort().hasIdleBurst(id)) return sendJson(res, 409, { ok: false, error: "fork", message: tz("这个会话正在生成中，等它答完再分叉。") });
      let r;
      try {
        r = await forkSession(id, {
          userText: String(b.userText || ""),
          after: Number(b.after) || 0,
          uuid: String(b.uuid || "").slice(0, 64),
        }, { lang: reqLang(req) });
      } catch (e) { r = { ok: false, status: 500, message: e.message }; }
      return sendJson(res, r.ok ? 200 : (r.status || 500), r.ok ? r : {
        ok: false, error: r.error || "fork",
        ...(r.code ? { code: r.code } : {}),
        ...(r.txStatus ? { txStatus: r.txStatus } : {}),
        ...(r.operationId ? { operationId: r.operationId } : {}),
        ...(r.engineTruncated !== undefined ? { engineTruncated: Boolean(r.engineTruncated) } : {}),
        message: tr(LAST_LANG, r.message),
      });
    }

    if (req.method === "POST" && action === "rewind") {
      const b = await readJsonObj(req, res);
      if (!b) return;
      if (!(await idleRetired(id))) return sendJson(res, 409, { ok: false, error: "rewind", message: tz("这个会话正在生成中，等它答完再撤回。") });
      if (runOfSession(id) || poolPort().hasIdleBurst(id)) return sendJson(res, 409, { ok: false, error: "rewind", message: tz("这个会话正在生成中，等它答完再撤回。") });
      let r;
      try {
        r = await rewindTurn(id, {
          userText: String(b.userText || ""),
          after: Number(b.after) || 0,
          uuid: String(b.uuid || "").slice(0, 64),
        });
      } catch (e) { r = { ok: false, status: 500, message: e.message }; }
      return sendJson(res, r.ok ? 200 : (r.status || 500), r.ok ? r : {
        ok: false, error: r.error || "rewind",
        ...(r.code ? { code: r.code } : {}),
        ...(r.txStatus ? { txStatus: r.txStatus } : {}),
        ...(r.operationId ? { operationId: r.operationId } : {}),
        ...(r.backendReverted !== undefined ? { backendReverted: Boolean(r.backendReverted) } : {}),
        message: tr(LAST_LANG, r.message),
      });
    }

    if (req.method === "POST" && action === "misc") {
      const b = await readJsonObj(req, res);
      if (!b) return;
      if (!found) return sendJson(res, 404, { error: "not found" });
      if (!setSessionMisc(id, b.misc !== false, { skipUnchanged: false })) {
        return sendJson(res, 500, { ok: false, error: "write_failed", message: tz("没保存上：存储满了或没有权限") });
      }
      publish({ type: "session_meta", sessionId: id, op: "misc", misc: MISC[id] });
      return sendJson(res, 200, { ok: true, misc: MISC[id] });
    }

    if (req.method === "POST" && action === "pin") {
      const b = await readJsonObj(req, res);
      if (!b) return;
      if (b.pin !== false && !findSessionFile(id)) return sendJson(res, 404, { error: "not found" });
      if (!setSessionPin(id, b.pin === false ? undefined : Date.now(), { skipUnchanged: false })) {
        return sendJson(res, 500, { ok: false, error: "write_failed", message: tz("没保存上：存储满了或没有权限") });
      }
      publish({ type: "session_meta", sessionId: id, op: "pin", pinned: PINS[id] || 0 });
      return sendJson(res, 200, { ok: true, pinned: PINS[id] || 0 });
    }
  }
  return NEXT;
}
