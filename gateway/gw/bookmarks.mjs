// ── 书签 ──────────────────────────────────────────────────────────────
// 在对话里某一处留个钩子，回头一点就落回那里（侧栏「书签」页统一管理）。
// 一个书签 = 会话 + 消息 uuid + 那一行的字节偏移 + 消息里第几段 + 摘录。
// 偏移是给大会话省事的：跳转时网关先核对偏移处那一行确实是这条消息，对不上才整文件找 uuid。
// 刚答完的回复界面上还没有 uuid（是事件总线推来的）：按角色 + 正文开头去文件尾部认领。
// 清单存在 home/ccapp-bookmarks.json；会话进回收站时书签留着（恢复就回来），彻底删了才清掉。
import fs from "node:fs";
import path from "node:path";
import { CFG, LAST_LANG, PATHS, log, peekReqLang, tz } from "./config.mjs";
import { isObj, loadState, saveState, stateUnread } from "./statefile.mjs";
import { NEXT, readJsonObj, sendJson } from "./http.mjs";
import { NAMES, findSessionFile, peekSession, sessionPresence } from "./sessions.mjs";
import { SID_RE, getOrphanHeads, listTrash } from "./sessionops.mjs";
import { findLineOffset, transcriptItems } from "./transcript.mjs";
import { publish } from "./bus.mjs";
import { exportBookmarksMarkdownList } from "./bookmarks-export.mjs";

const FILE = path.join(CFG.home, "ccapp-bookmarks.json");
const PER_SESSION = 50, TOTAL = 2000;
const UUID_RE = /^[0-9a-f-]{8,64}$/i;

// 语法坏 / 读不了 / 超过 4 MB：留底成 .bad-* 再从空的起；以前下一次添加就把整份盖掉（195-Z.8）
const bmShape = (j) => {
  if (!Array.isArray(j)) return undefined;
  return j.filter((b) => isObj(b) && typeof b.id === "string" && typeof b.sid === "string" && typeof b.uuid === "string")
    .map((b) => ({
      id: b.id, sid: b.sid, uuid: b.uuid,
      off: Number.isFinite(+b.off) ? +b.off : -1,
      para: Math.max(0, Math.min(10000, Math.floor(Number(b.para) || 0))),
      role: b.role === "user" ? "user" : "assistant",
      excerpt: typeof b.excerpt === "string" ? b.excerpt : "",
      at: Number.isFinite(+b.at) ? +b.at : 0,
    }))
    .slice(-TOTAL);
};
let BM = loadState(FILE, { shape: bmShape, fallback: () => [], max: 4 << 20 }).data;
function save() {
  const ok = saveState(FILE, BM, { pretty: false });
  if (!ok) log("书签保存失败（存储满了或没有权限）");
  return ok;
}
/** 会话彻底删掉时清掉它的书签（195-A.7） */
export function forgetBookmarks(sid) {
  if (!sid) return true;
  if (stateUnread(FILE)) BM = loadState(FILE, { shape: bmShape, fallback: () => [], max: 4 << 20 }).data;
  if (stateUnread(FILE)) return false;
  const before = BM;
  BM = BM.filter((b) => b.sid !== sid);
  if (BM.length === before.length || save()) return true;
  BM = before;
  return false;
}

function safeSlice200(s) {
  if (s.length <= 200) return s;
  let cut = 200;
  const cc = s.charCodeAt(cut - 1);
  if (cc >= 0xd800 && cc <= 0xdbff) cut--;
  return s.slice(0, cut);
}
const normFullText = (s) => String(s || "").replace(/\r\n?/g, "\n").trim();
/** 规范化书签认领前缀：保留 200 字符截断边界上的尾部空格（不二次 trimEnd），并避开 UTF-16 代理对切分（R2-M02）。 */
function normClaimWant(head) {
  const raw = String(head || "").replace(/\r\n?/g, "\n");
  if (raw.length > 200) return safeSlice200(raw.trim());
  const lead = raw.replace(/^\s+/, "");
  if (!lead.trim()) return "";
  return raw.length >= 199 ? safeSlice200(lead) : lead.trimEnd();
}
const collapseHeadWs = (s) => String(s || "").replace(/\r\n?/g, "\n").replace(/^\s+/, "").replace(/\s+/g, " ");
const isCompactAssistantItem = (it) =>
  it && it.role === "assistant" && (it.compact || (!it.interrupted && /^上下文已压缩[：（]/.test(String(it.text || "").trim())));

/** 文件尾部倒着找：最后一条 role 相同、正文以 head 开头的消息 → { uuid, off }。只看最后 8 MB（刚答完的那几条） */
export async function claimTail(file, role, head, nth = 0, orphanHeads = null) {
  const skip = Math.max(0, Math.floor(Number(nth) || 0));   // 后面还有几条同样开头的（界面数的）：跳过它们
  const want = normClaimWant(head);
  const wantWs = collapseHeadWs(want);
  if (!want) return null;
  const fh = await fs.promises.open(file, "r");
  try {
    const size = (await fh.stat()).size, from = Math.max(0, size - (8 << 20));
    const readFrom = from > 0 ? from - 1 : 0;
    const raw = Buffer.alloc(size - readFrom); await fh.read(raw, 0, raw.length, readFrom);
    const startsAtLineBoundary = from === 0 || raw[0] === 10;
    const buf = from > 0 ? raw.subarray(1) : raw;
    if (role !== "assistant") {
      let end = buf.length, left = skip;
      while (end > 0) {
        const nl = buf.lastIndexOf(10, end - 1), start = nl + 1;
        if (nl < 0 && !startsAtLineBoundary) break;   // 窗口头落在半行中间
        const line = buf.toString("utf8", start, end).trim();
        end = nl < 0 ? 0 : nl;
        if (!line) continue;
        let ev = null; try { ev = JSON.parse(line); } catch { continue; }
        if (!ev.uuid) continue;
        if (transcriptItems(ev).some((it) => it.role === role && normFullText(it.text).startsWith(want))) {
          if (left-- > 0) continue;
          return { uuid: ev.uuid, off: from + start };
        }
      }
      return null;
    }

    // 助手回复可能被工具调用拆成多行 JSONL（界面 copyText 用 "\n\n" 拼合各段正文）：
    // 按与 ui-blocks.js 相同的轮次与孤立回复边界（含不可见事件孤立起点）聚合整轮正文；
    // 精确匹配优先；仅完整扫描全文件（from === 0）且无精确命中且宽松候选唯一时才允许回退宽松空白匹配（R2-M02）。
    let end = buf.length;
    let revParts = [], firstAsst = null;
    const exactHits = [], looseHits = [];
    const flushTurn = () => {
      if (!firstAsst || !revParts.length) { revParts = []; firstAsst = null; return null; }
      const joined = revParts.reverse().filter(Boolean).join("\n\n");
      const hit = firstAsst;
      revParts = []; firstAsst = null;
      const fullNorm = normFullText(joined);
      if (fullNorm.startsWith(want)) {
        exactHits.push(hit);
        if (exactHits.length > skip) return exactHits[skip];
      } else if (from === 0 && wantWs.length > 0 && collapseHeadWs(fullNorm).startsWith(wantWs)) {
        looseHits.push(hit);
      }
      return null;
    };
    while (end > 0) {
      const nl = buf.lastIndexOf(10, end - 1), start = nl + 1;
      if (nl < 0 && !startsAtLineBoundary) break;   // 窗口头落在半行中间，不凑残缺轮次
      const line = buf.toString("utf8", start, end).trim();
      end = nl < 0 ? 0 : nl;
      if (!line) continue;
      let ev = null; try { ev = JSON.parse(line); } catch { continue; }
      const isOrphanEvent = Boolean(ev.uuid && orphanHeads?.has(ev.uuid));
      const items = transcriptItems(ev);
      if (!items.length) {
        // 不可见事件（progress / system / isMeta 等）本身是孤立起点：先提交后面的独立回复再继续向前（R2-H02）
        if (isOrphanEvent) {
          const hit = flushTurn();
          if (hit) return hit;
        }
        continue;
      }
      let hitBoundary = isOrphanEvent;
      for (let i = items.length - 1; i >= 0; i--) {
        const it = items[i];
        if (it.role === "user" || it.role === "system" || it.role === "note" || isCompactAssistantItem(it)) {
          hitBoundary = true;
          continue;
        }
        if (it.role === "assistant" && it.text) {
          revParts.push(String(it.text));
          if (ev.uuid) firstAsst = { uuid: ev.uuid, off: from + start };
        }
      }
      if (hitBoundary) {
        const hit = flushTurn();
        if (hit) return hit;
      }
    }
    // 只有真正扫到文件开头（from === 0）时才允许提交未见前置边界的最后一段，防止 8 MiB 窗口切在换行处误认残缺轮次
    if (from === 0) {
      const hit = flushTurn();
      if (hit) return hit;
    }
    if (exactHits.length > 0) return exactHits[skip] || null;
    return (from === 0 && skip === 0 && looseHits.length === 1) ? looseHits[0] : null;
  } finally { await fh.close(); }
}

const pub = (b) => ({ id: b.id, sid: b.sid, uuid: b.uuid, off: b.off, para: b.para, role: b.role, excerpt: b.excerpt, at: b.at });

// ── 路由：/api/bookmarks（GET 列表 / POST 新增）/api/bookmarks/del ──
export async function routeBookmarks(req, res, u, p) {
  if (req.method === "GET" && p === "/api/bookmarks") {
    const sid = u.searchParams.get("session");
    // 会话内：只给按钮上色用，不碰文件
    if (sid) return sendJson(res, 200, { items: BM.filter((b) => b.sid === sid).map(pub) });
    // 书签页：按会话带上标题；会话进了回收站的先藏着，彻底没了的顺手清掉。
    // .claude/projects 读不出来时不能当成「会话都没了」——以前一次 EIO 就把全部书签清空（195-Y.8）
    let canList = true;
    try { fs.accessSync(PATHS.projects, fs.constants.R_OK); } catch { canList = false; }
    if (!canList) return sendJson(res, 200, { items: BM.map(pub), unreadable: true });
    // 回收站暂时读不全时也不能把没列出的条目当成已彻底删除。
    let trash;
    try { trash = new Set(listTrash({ strict: true }).map((t) => t.id)); }
    catch { return sendJson(res, 200, { items: BM.map(pub), unreadable: true }); }
    const out = [], meta = new Map();
    let gone = 0, anyUnreadable = false;
    for (const b of BM) {
      if (!meta.has(b.sid)) {
        const pres = sessionPresence(b.sid);
        if (pres === "unreadable") {
          anyUnreadable = true;
          meta.set(b.sid, { unreadable: true, title: NAMES[b.sid] || "" });
        } else if (pres === "present") {
          const f = findSessionFile(b.sid);
          // 标题跟会话列表同一个口径：用户改名 / 自动起名 > 第一句提问（195-200-15-10 / #50）
          if (f) meta.set(b.sid, { title: NAMES[b.sid] || peekSession(f.file).title || "" });
          else { anyUnreadable = true; meta.set(b.sid, { unreadable: true, title: NAMES[b.sid] || "" }); }
        } else {
          meta.set(b.sid, trash.has(b.sid) ? { trashed: true } : null);
        }
      }
      const m = meta.get(b.sid);
      if (!m) { gone++; continue; }
      if (!m.trashed) out.push({ ...pub(b), title: m.title });
    }
    if (gone) { BM = BM.filter((b) => meta.get(b.sid)); save(); }
    return sendJson(res, 200, { items: out, ...(anyUnreadable ? { unreadable: true } : {}) });
  }
  if (req.method === "POST" && p === "/api/bookmarks") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const sid = String(b.session || ""), role = b.role === "user" ? "user" : "assistant";
    if (!SID_RE.test(sid)) return sendJson(res, 400, { error: "bad session" });
    const found = findSessionFile(sid);
    if (!found) return sendJson(res, 404, { error: "session not found" });
    let uuid = UUID_RE.test(String(b.uuid || "")) ? String(b.uuid) : "", off = -1;
    if (uuid) {
      const hint = Math.max(0, Number(b.hint) || 0);
      off = await findLineOffset(found.file, uuid, hint);
      if (off < 0 && hint) off = await findLineOffset(found.file, uuid);
    } else {
      const c = await claimTail(found.file, role, b.head, b.nth, getOrphanHeads(sid));
      if (c) ({ uuid, off } = c);
    }
    if (!uuid || off < 0) return sendJson(res, 404, { error: "message not found" });
    const para = Math.max(0, Math.min(10000, Math.floor(Number(b.para) || 0)));
    // 同一处（同一条消息同一段）不重复加
    const dup = BM.find((x) => x.sid === sid && x.uuid === uuid && x.para === para);
    if (dup) return sendJson(res, 200, { ok: true, item: pub(dup) });
    if (BM.filter((x) => x.sid === sid).length >= PER_SESSION) return sendJson(res, 409, { error: "full", limit: PER_SESSION });
    const item = { id: Date.now().toString(36) + Math.random().toString(36).slice(2, 6), sid, uuid, off, para, role,
      excerpt: String(b.excerpt || "").replace(/\s+/g, " ").trim().slice(0, 120), at: Date.now() };
    const before = BM.slice();
    BM.push(item);
    if (BM.length > TOTAL) BM.splice(0, BM.length - TOTAL);
    if (!save()) { BM = before; return sendJson(res, 500, { ok: false, error: "write_failed", message: tz("书签没保存上：存储满了或没有权限") }); }
    publish({ type: "bookmarks_changed", sessionId: sid, op: "add", id: item.id });
    return sendJson(res, 200, { ok: true, item: pub(item) });
  }
  if (req.method === "POST" && p === "/api/bookmarks/del") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const ids = new Set((Array.isArray(b.ids) ? b.ids : [b.id]).map(String));
    const before = BM, n = BM.length;
    BM = BM.filter((x) => !ids.has(x.id));
    if (BM.length !== n && !save()) { BM = before; return sendJson(res, 500, { ok: false, error: "write_failed", message: tz("书签没保存上：存储满了或没有权限") }); }
    if (BM.length !== n) publish({ type: "bookmarks_changed", sessionId: null, op: "del", removed: n - BM.length });
    return sendJson(res, 200, { ok: true, removed: n - BM.length });
  }
  if (req.method === "POST" && p === "/api/bookmarks/export") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const ids = Array.isArray(b.ids) ? b.ids.map(String).filter(Boolean) : [];
    try {
      const r = await exportBookmarksMarkdown(ids, { lang: peekReqLang(req) });
      return sendJson(res, 200, { ok: true, ...r });
    } catch (e) {
      if (e && Number.isInteger(e.status) && e.status >= 400 && e.status < 600 && e.safeMsg) {
        return sendJson(res, e.status, { ok: false, error: e.safeMsg, message: e.safeMsg });
      }
      log(`bookmarks export 失败: ${e?.code || ""} ${e?.message || e}`);
      const code = e?.code || "";
      if (code === "ENOSPC") {
        const msg = tz("存储空间不够了");
        return sendJson(res, 507, { ok: false, error: msg, message: msg });
      }
      if (code === "EACCES" || code === "EPERM" || code === "ELOOP") {
        const msg = tz("没有访问这个目录的权限（共享存储需要在系统设置里允许「所有文件访问」）");
        return sendJson(res, 403, { ok: false, error: msg, message: msg });
      }
      const msg = tz("没保存上：存储满了或没有权限");
      return sendJson(res, 500, { ok: false, error: msg, message: msg });
    }
  }
  return NEXT;
}

/** 将选中书签按会话分组流式导出为完整正文 Markdown 文件（实际实现在 bookmarks-export.mjs）。 */
export async function exportBookmarksMarkdown(ids, { lang = LAST_LANG } = {}) {
  const idSet = new Set((Array.isArray(ids) ? ids : []).map(String).filter(Boolean));
  const picked = (idSet.size ? BM.filter((b) => idSet.has(b.id)) : []).slice().sort((a, b) => (b.at || 0) - (a.at || 0));
  return exportBookmarksMarkdownList(picked, { lang });
}
