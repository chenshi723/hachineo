// ─────────────────────────────────────────────────────────────────────
//  sessionops-edits.mjs —— 会话单条消息定位、删除、撤销与 cwd 改写（L2 层）
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { log, tz } from "./config.mjs";
import { findSessionFile, invalidatePeekCache } from "./session-meta.mjs";
import { checkSession, isInjected, neutralizeMarkers, resealAfterEdit } from "./integrity.mjs";
import { forEachLine, lineWriter } from "./bigfile.mjs";
import { poolPort } from "./engine-port.mjs";
import { publish } from "./bus.mjs";
import { hasImageAtRef } from "./transcript.mjs";
import { clearHistorySyncNote } from "./pathnote.mjs";
import { removeCodexRolloutBackup } from "./session-rollout.mjs";

const EDITS_PER_SID = 20, EDITS_MAX_FILES = 300;
const CHAIN_TYPES = new Set(["user", "assistant", "system", "progress", "attachment"]);
const turnNorm = (t) => String(t || "").replace(/\[图片\]/g, "").replace(/\s+/g, " ").trim();

export function turnUserText(ev) {
  if (!ev || ev.type !== "user" || ev.isSidechain || ev.isMeta || ev.isCompactSummary) return null;
  const c = ev.message?.content;
  if (typeof c === "string") return c && !isInjected(c) ? c : null;
  if (!Array.isArray(c)) return null;
  const texts = c.filter((x) => x.type === "text" && x.text && !isInjected(x.text)).map((x) => x.text);
  if (c.some((x) => x.type === "image") && !texts.some(hasImageAtRef)) texts.push("[图片]");
  return texts.length ? texts.join("\n") : null;
}

export function locateUserTurn(id, userText, after, uuid = "") {
  const found = findSessionFile(id);
  if (!found) return { ok: false, status: 404, message: tz("找不到这个会话。") };
  const users = [], userByUuid = new Map();
  const count = forEachLine(found.file, (line, i) => {
    const hasTurnMeta = line.includes('"engineTurnId"') || line.includes('"engineThreadId"');
    if ((!line.includes('"user"') && !hasTurnMeta) || line.includes(',"toolUseResult":')) return;
    let ev; try { ev = JSON.parse(line); } catch { return; }
    if (ev?.type === "assistant" && (typeof ev.engineTurnId === "string" || typeof ev.engineThreadId === "string")) {
      const owner = userByUuid.get(ev.parentUserUuid) || userByUuid.get(ev.parentUuid);
      if (owner && !owner.engineTurnId && typeof ev.engineTurnId === "string" && ev.engineTurnId.trim()) owner.engineTurnId = ev.engineTurnId.trim();
      if (owner && !owner.engineThreadId && typeof ev.engineThreadId === "string" && ev.engineThreadId.trim()) owner.engineThreadId = ev.engineThreadId.trim();
      return;
    }
    const t = turnUserText(ev);
    if (t == null) return;
    const n = turnNorm(t);
    const entry = {
      i, h: crypto.createHash("sha1").update(n).digest("hex"), t80: Buffer.from(n.slice(0, 80)).toString(), uuid: ev.uuid || null,
      isSteer: Boolean(ev.isSteer || ev.kind === "steer"),
      engineTurnId: typeof ev.engineTurnId === "string" ? ev.engineTurnId.trim() : "",
      engineThreadId: typeof ev.engineThreadId === "string" ? ev.engineThreadId.trim() : "",
      clientUserMessageId: typeof ev.clientUserMessageId === "string" ? ev.clientUserMessageId.trim() : "",
    };
    users.push(entry);
    if (entry.uuid) userByUuid.set(entry.uuid, entry);
  });
  if (uuid) {
    const j = users.findIndex((u) => u.uuid === uuid);
    if (j >= 0) return { ok: true, found, count, users, best: j };
    return { ok: false, status: 409, message: tz("在会话记录里找不到这一轮，刷新后再试。") };
  }
  const want = turnNorm(neutralizeMarkers(userText)), head = want.slice(0, 80), wh = crypto.createHash("sha1").update(want).digest("hex");
  const same = (u) => u.h === wh || (head.length >= 8 && (u.t80.startsWith(head) || want.startsWith(u.t80)));
  const cand = users.map((u, j) => (same(u) ? j : -1)).filter((j) => j >= 0);
  const exact = cand.filter((j) => users.length - 1 - j === (Number(after) || 0));
  const best = cand.length === 1 ? cand[0] : exact.length === 1 ? exact[0] : -1;
  if (!cand.length) return { ok: false, status: 409, message: tz("在会话记录里找不到这一轮，刷新后再试。") };
  if (best < 0) return { ok: false, status: 409, message: tz("这句话在会话里出现了好几次，认不准是哪一轮。重新打开这个会话再试。") };
  return { ok: true, found, count, users, best };
}

export function pruneEdits(editsDir, sid) {
  let names = [];
  try { names = fs.readdirSync(editsDir).filter((n) => n !== ".rollouts" && n.endsWith(".jsonl")); } catch { return; }
  const del = (n) => {
    try { fs.rmSync(path.join(editsDir, n), { force: true }); }
    catch (e) { log(`[sessionops] 清理过期删除备份失败 ${n}：${e?.message || e}`); }
    removeCodexRolloutBackup(editsDir, n);
  };
  const mine = names.filter((n) => n.startsWith(sid + ".")).sort();
  for (const n of mine.slice(0, Math.max(0, mine.length - EDITS_PER_SID))) del(n);
  if (names.length <= EDITS_MAX_FILES) return;
  const old = names.map((n) => {
    let t = 0;
    try { t = fs.statSync(path.join(editsDir, n)).mtimeMs; } catch { /* 竞态已删文件按最早时间排前 */ }
    return { n, t };
  }).sort((a, b) => a.t - b.t);
  for (const { n } of old.slice(0, names.length - EDITS_MAX_FILES)) del(n);
}

/** 把会话记录里的 cwd 改写成当前工作区（恢复 / 导入用来让 --resume 找得到）。临时文件 + 换名；改完重新封签 */
export function rewriteCwd(file, cwd, sid) {
  const dirty = checkSession(sid, file);
  const tmp = file + ".cwd-" + process.pid + "-" + crypto.randomBytes(6).toString("hex");
  const w = lineWriter(tmp);
  try {
    forEachLine(file, (l) => {
      if (!l.includes('"cwd"')) return w.write(l);
      let out = l;
      try { const e = JSON.parse(l); if (e && typeof e.cwd === "string") { e.cwd = cwd; out = JSON.stringify(e); } } catch { /* 损坏 JSONL 行保持原样写回 */ }
      w.write(out);
    });
    w.close();
  } catch (e) {
    try { w.close(); } catch { /* 清理失败的临时写句柄，不覆盖主错误 */ }
    try { fs.rmSync(tmp, { force: true }); } catch { /* 清理失败的 cwd 改写临时文件，不覆盖主错误 */ }
    throw e;
  }
  fs.renameSync(tmp, file);
  resealAfterEdit(sid, file, dirty);
}

export function createSessionEditOps({ editsDir, isSessionBusy, orphanHeads, saveOrphans, undoMap, onSessionMutated }) {
  function recordUndoEdit(id, entry) {
    if (entry) undoMap.set(id, entry); else undoMap.delete(id);
    onSessionMutated?.(id);
    pruneEdits(editsDir, id);
  }

  function deleteMessage(id, userText, after, which, uuid = "", replyUuid = "", offs = []) {
    if (isSessionBusy(id)) return { ok: false, status: 409, message: tz("这个会话正在生成中，等它答完再删。") };
    const loc = locateUserTurn(id, userText, after, uuid);
    if (!loc.ok) return loc;
    const { found, count, users, best } = loc;
    const from = users[best].i, to = best + 1 < users.length ? users[best + 1].i : count;
    const heads = orphanHeads.get(id);
    const drop = new Set(), parentOf = new Map();
    let stoppedAtOrphan = false, replyInOrphanSegment = false;
    forEachLine(found.file, (l, i) => {
      if (i >= to) return false;
      if (i < from || (which === "user" ? i !== from : i === from) || !l.trim()) return;
      let ev; try { ev = JSON.parse(l); } catch { return; }
      // 孤立回复起点是硬边界：删除上一轮回复时绝不越界吞掉后面已经独立显示的孤立回复（R2-H01）
      if (which !== "user" && heads && ev.uuid && heads.has(ev.uuid)) {
        stoppedAtOrphan = true;
        if (replyUuid && ev.uuid === replyUuid) replyInOrphanSegment = true;
        return false;
      }
      if (which !== "user" && !(CHAIN_TYPES.has(ev.type) && !ev.isSidechain)) return;
      if (which !== "user" && (ev.isCompactSummary || ev.isCompactNotice === true || (ev.type === "system" && ev.subtype === "compact_boundary"))) return;
      drop.add(i);
      if (ev.uuid) parentOf.set(ev.uuid, ev.parentUuid ?? null);
    });
    if (which !== "user" && replyUuid && !parentOf.has(replyUuid)) {
      if (stoppedAtOrphan && !replyInOrphanSegment) {
        let inOrphan = false;
        forEachLine(found.file, (l, i) => {
          if (i >= to) return false;
          if (i <= from || !l.trim()) return;
          let ev; try { ev = JSON.parse(l); } catch { return; }
          if (heads && ev.uuid && heads.has(ev.uuid)) inOrphan = true;
          if (inOrphan && ev.uuid === replyUuid) { replyInOrphanSegment = true; return false; }
        });
      }
      if (replyInOrphanSegment) {
        return { ok: false, status: 409, message: tz("这条回复的提问已经删掉了，没法再单独删它。撤销刚才的删除，或者先删回复再删提问。") };
      }
      return { ok: false, status: 409, message: tz("这条回复和会话记录对不上，重新打开会话再删。") };
    }
    if (!drop.size) {
      if (which !== "user" && stoppedAtOrphan) {
        return { ok: false, status: 409, message: tz("这条回复的提问已经删掉了，没法再单独删它。撤销刚才的删除，或者先删回复再删提问。") };
      }
      return { ok: false, status: 409, message: tz("这条消息在会话记录里没有可删的内容。") };
    }
    const up = (u) => { let n = 0; while (u && parentOf.has(u) && n++ < 100000) u = parentOf.get(u); return u; };
    poolPort().closeSession(id);
    fs.mkdirSync(editsDir, { recursive: true });
    const backup = id + "." + Date.now() + ".jsonl";
    fs.copyFileSync(found.file, path.join(editsDir, backup));
    const dirty = checkSession(id, found.file);
    const tmp = found.file + ".tmp-del-" + process.pid + "-" + crypto.randomBytes(6).toString("hex");
    const w = lineWriter(tmp);
    const want = [...new Set(offs)].filter((x) => Number.isFinite(x) && x >= 0).sort((a, b) => a - b);
    const moved = {};
    let oldAt = 0, newAt = 0, k = 0;
    const put = (s) => { w.write(s); newAt += Buffer.byteLength(s) + 1; };
    try {
      forEachLine(found.file, (l, i) => {
        for (; k < want.length && want[k] <= oldAt; k++) moved[want[k]] = newAt;
        oldAt += Buffer.byteLength(l) + 1;
        if (drop.has(i) || !l.trim()) return;
        if (!parentOf.size || !l.includes("arentUuid")) return put(l);
        let ev; try { ev = JSON.parse(l); } catch { return put(l); }
        let ch = false;
        for (const fk of ["parentUuid", "logicalParentUuid"]) if (ev[fk] && parentOf.has(ev[fk])) { ev[fk] = up(ev[fk]); ch = true; }
        put(ch ? JSON.stringify(ev) : l);
      });
      for (; k < want.length; k++) moved[want[k]] = newAt;
      w.close();
    } catch (e) {
      try { w.close(); } catch { /* 清理失败的写句柄，不覆盖主错误 */ }
      try { fs.rmSync(tmp, { force: true }); } catch { /* 清理失败的删除临时文件，不覆盖主错误 */ }
      throw e;
    }
    let orphanHead = null;
    if (which === "user") {
      let head = null;
      forEachLine(path.join(editsDir, backup), (l, i) => {
        if (head || i <= from || i >= to || !l.trim()) return head ? false : undefined;
        try { const ev = JSON.parse(l); if (ev.uuid && CHAIN_TYPES.has(ev.type) && !ev.isSidechain) head = ev.uuid; } catch { /* 跳过备份中损坏 JSONL 行 */ }
      });
      if (head && !(orphanHeads.get(id)?.has(head))) {
        // 先于覆盖主记录持久化孤立边界：若磁盘已满 saveOrphans 失败，原记录一字节未动、无需再耗磁盘回滚拷贝（R3-M01）
        if (!orphanHeads.has(id)) orphanHeads.set(id, new Set());
        orphanHeads.get(id).add(head);
        if (!saveOrphans()) {
          orphanHeads.get(id).delete(head);
          if (!orphanHeads.get(id).size) orphanHeads.delete(id);
          try { fs.rmSync(tmp, { force: true }); } catch { /* 清理未提交临时文件忽略 */ }
          return { ok: false, status: 500, message: tz("没保存上：存储满了或没有权限") };
        }
        orphanHead = head;
      }
    }
    try {
      fs.renameSync(tmp, found.file);
    } catch (e) {
      if (orphanHead) {
        const set = orphanHeads.get(id);
        if (set) { set.delete(orphanHead); if (!set.size) orphanHeads.delete(id); saveOrphans(); }
      }
      try { fs.rmSync(tmp, { force: true }); } catch { /* 清理失败临时文件忽略 */ }
      throw e;
    }
    resealAfterEdit(id, found.file, dirty);
    invalidatePeekCache(found.file);
    onSessionMutated?.(id);
    pruneEdits(editsDir, id);
    const st = fs.statSync(found.file);
    undoMap.set(id, { backup, size: st.size, mtime: st.mtimeMs, orphanHead, clearHistNote: false });
    log(`删消息 ${id.slice(0, 8)}：第 ${best + 1} 轮的${which === "user" ? "提问" : "回复"}，${drop.size} 行`);
    publish({ type: "session_msg_deleted", sessionId: id, which, removed: drop.size, size: st.size });
    return { ok: true, removed: drop.size, undo: backup, moved, size: st.size };
  }

  function undoDelete(id, backup) {
    const u = undoMap.get(id);
    if (!u || u.backup !== backup) return { ok: false, status: 409, message: tz("只能撤销最近一次删除。") };
    if (isSessionBusy(id)) return { ok: false, status: 409, message: tz("这个会话正在生成中。") };
    const found = findSessionFile(id), src = path.join(editsDir, backup);
    if (!found || !fs.existsSync(src)) return { ok: false, status: 404, message: tz("备份已经不在了。") };
    const st = fs.statSync(found.file);
    if (st.size !== u.size || st.mtimeMs !== u.mtime) return { ok: false, status: 409, message: tz("删除之后会话又有了新内容，没法撤销。") };
    poolPort().closeSession(id);
    const dirty = checkSession(id, found.file);
    const tmp = found.file + ".undo-" + process.pid + "-" + crypto.randomBytes(6).toString("hex");
    try {
      fs.copyFileSync(src, tmp, fs.constants.COPYFILE_EXCL);
      const fd = fs.openSync(tmp, "r+");
      try { fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
      fs.renameSync(tmp, found.file);
    } catch (e) {
      try { fs.rmSync(tmp, { force: true }); } catch { /* 清理撤销临时文件失败，不覆盖主错误 */ }
      throw e;
    }
    resealAfterEdit(id, found.file, dirty);
    if (u.clearHistNote) clearHistorySyncNote(id);
    invalidatePeekCache(found.file);
    undoMap.delete(id);
    if (u.orphanHead) {
      const set = orphanHeads.get(id);
      if (set) {
        set.delete(u.orphanHead);
        if (!set.size) orphanHeads.delete(id);
        saveOrphans();
      }
    }
    onSessionMutated?.(id);
    log(`撤销删消息 ${id.slice(0, 8)}`);
    publish({ type: "session_msg_restored", sessionId: id });
    return { ok: true };
  }

  return { recordUndoEdit, deleteMessage, undoDelete };
}
