// ─────────────────────────────────────────────────────────────────────
//  queue-recover.mjs —— 运行标记与中断队列恢复、封签补签与存储告警（L3 层）
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import { log } from "./config.mjs";
import { keepBad } from "./statefile.mjs";
import { markIncomplete } from "./incomplete.mjs";
import { planRecoverInterrupted } from "./queue-plan.mjs";
import { findSessionFile, sessionPresence } from "./sessions.mjs";
import { sealSession } from "./integrity.mjs";

export const RECOVER_WARNS = [];
export const warnRecover = (key, vars) => {
  if (!RECOVER_WARNS.some((w) => w.key === key)) RECOVER_WARNS.push({ key, vars: vars || {} });
};

export function holdForStorage(q) {
  q.held = q.storageHold = true;
  warnRecover("读取历史失败：{msg}", { msg: "I/O" });
}

export function restoreRecoveredQueue({ queued, queue, runSessions, sidOfLane }) {
  for (const q of queued) {
    const sid = q.sessionId || runSessions.get(q.follow) || (typeof q.lane === "string" && sidOfLane(q.lane));
    const at = sid && sessionPresence(sid);
    if (at === "missing") { log(`  会话 ${sid} 已不在，丢掉它排着的一条消息`); continue; }
    if (queue.some((x) => x.id === q.id)) continue;
    const restored = { ...q, ...(sid ? { sessionId: sid, lane: "s:" + sid } : {}), held: true, intr: true };
    if (at === "unreadable") holdForStorage(restored);
    queue.push(restored);
  }
  if (queue.length) log(`  排队的 ${queue.length} 条消息已放回队列（挂起，等用户点 ⚡）`);
}

export function recoverRunMarkWith({
  runMarkFile, appId, queue, runSessions, sidOfLane, recoverHooks,
  getInterrupted, commitInterrupted, clearMarkedInterrupted, saveRunMark,
}) {
  let m;
  try { m = JSON.parse(fs.readFileSync(runMarkFile, "utf8")); } catch (e) {
    if (e.code !== "ENOENT") {
      keepBad(runMarkFile, `读不了（${e.code || "JSON 坏了"}），中断记录没恢复`);
      warnRecover("上次的运行状态没恢复（记录读不了或格式不对），中断的轮次和排队的消息不会出现；原文件已留底。");
    }
    return;
  }
  if (!m || typeof m !== "object") {
    keepBad(runMarkFile, "形状不对，中断记录没恢复");
    warnRecover("上次的运行状态没恢复（记录读不了或格式不对），中断的轮次和排队的消息不会出现；原文件已留底。");
    return;
  }
  for (const r of Array.isArray(m.runs) ? m.runs : []) {
    if (!r || !r.sessionId || !r.sealBase || !Number.isFinite(r.sealBase.size) || typeof r.sealBase.hash !== "string") continue;
    try {
      const f = findSessionFile(String(r.sessionId), typeof r.cwd === "string" ? r.cwd : undefined)?.file;
      if (f) sealSession(String(r.sessionId), f, { base: r.sealBase });
    } catch (e) { log(`[封签] ${e.message}`); }
  }
  const recoverPlan = planRecoverInterrupted({ rawMark: m, appId, now: Date.now(), currentInterrupted: getInterrupted() });
  const { runs, queued, fresh } = recoverPlan;
  for (const r of runs) if (r.sessionId) runSessions.set(r.id, r.sessionId);
  for (const e of fresh) log(`⚠️ 上一轮没跑完就被结束了（会话 ${e.sessionId || "未建立"}），已标为中断`);
  let committed = true;
  clearMarkedInterrupted();
  if (recoverPlan.shouldCommit) {
    committed = commitInterrupted(recoverPlan.merged);
    for (const e of fresh) if (e.sessionId) markIncomplete(e.sessionId, e.id);
  }
  restoreRecoveredQueue({ queued, queue, runSessions, sidOfLane });
  for (const h of recoverHooks) {
    try { h(fresh, { runs, queue: queued }); }
    catch (e) { log("中断恢复钩子出错: " + e.message); }
  }
  if (committed && !saveRunMark()) log("⚠️ 运行标记没更新上，下次启动会再恢复一次（按 id 去重）");
}
