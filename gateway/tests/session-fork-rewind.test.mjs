import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { CFG, PATHS } from "../gw/config.mjs";
import { bindEnginePorts, isEnginePortsBound } from "../gw/engine-port.mjs";
import { AGY_ENGINE_PORTS, bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
import { CODEX_ENGINE_PORTS } from "../gw/engine-codex-adapter.mjs";
import { checkSession, sealSession } from "../gw/integrity.mjs";
import { takeHistorySyncNote } from "../gw/pathnote.mjs";
import { deleteMessage, undoDelete } from "../gw/sessionops.mjs";
import * as sessionForkMod from "../gw/session-fork.mjs";
import { reconcileSessionHistoryTx, rewindLastNTurns, rewindTurn } from "../gw/session-fork.mjs";
import { routeSessions } from "../gw/sessions.mjs";
import { NEXT } from "../gw/http.mjs";
import { isHistoryTxLocked } from "../gw/session-history-tx.mjs";

if (!isEnginePortsBound()) bindAgyEnginePorts();

function seedSession(sid, turns, { seal = true } = {}) {
  const dir = path.join(PATHS.projects, "test-fork-rewind");
  fs.mkdirSync(dir, { recursive: true });
  const file = path.join(dir, `${sid}.jsonl`);
  const lines = [];
  let prev = null;
  for (let i = 0; i < turns.length; i++) {
    const uId = `11111111-1111-4111-8111-00000000000${i}`;
    const aId = `22222222-2222-4222-8222-00000000000${i}`;
    lines.push(JSON.stringify({
      type: "user", uuid: uId, parentUuid: prev, sessionId: sid, cwd: CFG.workspace,
      timestamp: new Date(1700000000000 + i * 2000).toISOString(),
      message: { role: "user", content: turns[i].u },
    }));
    lines.push(JSON.stringify({
      type: "assistant", uuid: aId, parentUuid: uId, sessionId: sid, cwd: CFG.workspace,
      timestamp: new Date(1700000000000 + i * 2000 + 1000).toISOString(),
      message: { role: "assistant", content: [{ type: "text", text: turns[i].a }] },
    }));
    prev = aId;
  }
  fs.writeFileSync(file, lines.join("\n") + "\n");
  if (seal) sealSession(sid, file);
  return file;
}

test("会话分叉功能已彻底移除：无导出、无引擎端口且 /api/session/:id/fork 不再接管", async () => {
  assert.equal(sessionForkMod.forkSession, undefined, "session-fork.mjs 不再导出 forkSession");
  assert.equal(AGY_ENGINE_PORTS.pool.forkSession, undefined, "AGY 引擎端口不再暴露 forkSession");
  assert.equal(CODEX_ENGINE_PORTS.pool.forkSession, undefined, "Codex 引擎端口不再暴露 forkSession");
  const u = new URL("http://127.0.0.1/api/session/removed-fork-sid/fork");
  const ret = await routeSessions({ method: "POST", headers: {}, url: u.pathname }, {}, u, u.pathname);
  assert.equal(ret, NEXT, "POST /api/session/:id/fork 应透传 NEXT（最终 404）");
});

test("rewindTurn 撤回这一轮返回原话，不碰磁盘文件，且可经 undoDelete 完整撤销并清掉对齐提醒", async () => {
  const sid = "rewind-src-001";
  const srcFile = seedSession(sid, [
    { u: "保留这一轮", a: "第一轮答复" },
    { u: "写错了想撤回", a: "第二轮跑偏了" },
  ]);
  const origContent = fs.readFileSync(srcFile, "utf8");

  const r = await rewindTurn(sid, { uuid: "11111111-1111-4111-8111-000000000001" });
  assert.equal(r.ok, true);
  assert.equal(r.restoredText, "写错了想撤回");
  assert.equal(r.removed, 2);
  assert.ok(r.undo);

  const afterLines = fs.readFileSync(srcFile, "utf8").trim().split("\n");
  assert.equal(afterLines.length, 2, "撤回第二轮后应只剩第一轮 2 行");

  const u = undoDelete(sid, r.undo);
  assert.equal(u.ok, true);
  assert.equal(fs.readFileSync(srcFile, "utf8"), origContent, "撤销后必须完全恢复原记录");
  assert.equal(takeHistorySyncNote(sid), "", "撤销撤回后必须清掉未消费的历史对齐提醒");

  // 再次撤回检查 [38] 对齐提醒文案：不含用户原文且指向 this user message
  const r2 = await rewindTurn(sid, { uuid: "11111111-1111-4111-8111-000000000001" });
  assert.equal(r2.ok, true);
  const rwNote = takeHistorySyncNote(sid);
  assert.match(rwNote, /treat this user message as the replacement/i);
  assert.doesNotMatch(rwNote, /写错了想撤回/);
});

test("rewindTurn 拒绝非法会话号与路径穿越，且不洗白被篡改会话完整性", async () => {
  const badRewind = await rewindTurn("../../etc/passwd", {});
  assert.equal(badRewind.ok, false);
  assert.equal(badRewind.status, 400);

  const dirtySid = "rewind-dirty-001";
  const dirtyFile = seedSession(dirtySid, [{ u: "篡改前", a: "答复" }], { seal: true });
  fs.appendFileSync(dirtyFile, JSON.stringify({
    type: "user", uuid: "11111111-1111-4111-8111-000000000099", parentUuid: null, sessionId: dirtySid, cwd: CFG.workspace,
    timestamp: new Date(1700000099000).toISOString(), message: { role: "user", content: "外部篡改行" },
  }) + "\n");
  assert.equal(checkSession(dirtySid, dirtyFile), "edited", "源会话应已被标为 edited");
  const rw = await rewindTurn(dirtySid, { uuid: "11111111-1111-4111-8111-000000000099" });
  assert.equal(rw.ok, true);
  assert.equal(checkSession(dirtySid, dirtyFile), "edited", "被篡改会话撤回后必须保留 edited 标记，不得洗白");
});

test("Codex Stage 2B：按 engineTurnId 事务撤回、拒撤 steer 与旧记录、异步撤回期间互斥拦截 deleteMessage、超时转 reconciling 锁并可对账收敛", async () => {
  const prevEngine = CFG.engine;

  // 1) 缺 engineTurnId 的旧记录：Fail-Closed 409，零后端调用、本地不变
  const legacySid = "codex-legacy-001";
  const legacyFile = seedSession(legacySid, [
    { u: "旧第一轮", a: "旧答复一" },
    { u: "旧第二轮", a: "旧答复二" },
  ]);
  const origLegacy = fs.readFileSync(legacyFile, "utf8");

  // 2) 带真实 engineTurnId 与中途 steer 的新会话记录
  const provSid = "codex-prov-001";
  const dir = path.join(PATHS.projects, "test-fork-rewind");
  fs.mkdirSync(dir, { recursive: true });
  const provFile = path.join(dir, `${provSid}.jsonl`);
  const provLines = [
    { type: "user", uuid: "u-turn-1", parentUuid: null, sessionId: provSid, cwd: CFG.workspace, kind: "user", engineThreadId: provSid, message: { role: "user", content: "第一轮" } },
    { type: "assistant", uuid: "a-turn-1", parentUuid: "u-turn-1", parentUserUuid: "u-turn-1", sessionId: provSid, cwd: CFG.workspace, engineTurnId: "turn-1", message: { role: "assistant", content: [{ type: "text", text: "答复一" }] } },
    { type: "user", uuid: "u-turn-2", parentUuid: "a-turn-1", sessionId: provSid, cwd: CFG.workspace, kind: "user", engineThreadId: provSid, message: { role: "user", content: "第二轮" } },
    { type: "user", uuid: "u-steer-2", parentUuid: "u-turn-2", sessionId: provSid, cwd: CFG.workspace, kind: "steer", isSteer: true, engineTurnId: "turn-2", message: { role: "user", content: "中途补充" } },
    { type: "assistant", uuid: "a-turn-2", parentUuid: "u-steer-2", parentUserUuid: "u-turn-2", sessionId: provSid, cwd: CFG.workspace, engineTurnId: "turn-2", message: { role: "assistant", content: [{ type: "text", text: "答复二" }] } },
  ];
  fs.writeFileSync(provFile, provLines.map((x) => JSON.stringify(x)).join("\n") + "\n");
  sealSession(provSid, provFile);

  const revertLog = [];
  let revertBehavior = async (p) => { revertLog.push(p); return { ok: true, reverted: true, ambiguous: false, beforeTurnId: p.beforeTurnId }; };
  let backendTurnsDesc = ["turn-2", "turn-1"];
  const mockCodexPorts = {
    ...CODEX_ENGINE_PORTS,
    pool: {
      ...CODEX_ENGINE_PORTS.pool,
      closeSession: () => {},
      hasIdleBurst: () => false,
      revertThread: async (p) => revertBehavior(p),
      listThreadTurnsDesc: async () => ({ ok: true, turns: [...backendTurnsDesc] }),
    },
  };

  CFG.engine = "codex";
  bindEnginePorts(null);
  bindEnginePorts(mockCodexPorts);
  try {
    // 旧记录无 engineTurnId -> 409 Fail-Closed
    const legRw = await rewindTurn(legacySid, { uuid: "11111111-1111-4111-8111-000000000001" });
    assert.equal(legRw.ok, false);
    assert.equal(legRw.status, 409);
    assert.equal(legRw.code, "CODEX_TURN_ID_UNPROVABLE");
    assert.equal(revertLog.length, 0);
    assert.equal(fs.readFileSync(legacyFile, "utf8"), origLegacy);

    // steer 不得单独撤回
    const steerRw = await rewindTurn(provSid, { uuid: "u-steer-2" });
    assert.equal(steerRw.ok, false);
    assert.equal(steerRw.status, 409);
    assert.equal(steerRw.code, "CODEX_STEER_NOT_REWINDABLE");

    // 异步撤回等待期间：并发撤回与 deleteMessage 必须被互斥锁拦截返回 409
    let releaseRevert;
    let revertEntered;
    const enteredPromise = new Promise((resolve) => { revertEntered = resolve; });
    const gatePromise = new Promise((resolve) => { releaseRevert = resolve; });
    revertBehavior = async (p) => {
      revertLog.push(p);
      revertEntered();
      await gatePromise;
      return { ok: false, reverted: false, ambiguous: true, error: "revertThread timeout" };
    };
    const ambPromise = rewindLastNTurns(provSid, 1);
    await enteredPromise;
    const delDuring = deleteMessage(provSid, "第一轮", 0, "user");
    assert.equal(delDuring.ok, false);
    assert.equal(delDuring.status, 409, "异步撤回等待期间 deleteMessage 必须被互斥锁拦截");
    const rwDuring = await rewindTurn(provSid, { uuid: "u-turn-1" });
    assert.equal(rwDuring.ok, false);
    assert.equal(rwDuring.status, 409, "异步撤回等待期间并发 rewindTurn 必须被互斥锁拦截");
    releaseRevert();
    const amb = await ambPromise;

    // 后端结果不明（ambiguous: true）-> 持久化 reconciling 锁、不动本地记录、阻止二次撤回，对账后自动补完截断并解锁
    assert.equal(amb.ok, false);
    assert.equal(amb.code, "HISTORY_TX_RECONCILING");
    assert.equal(isHistoryTxLocked(provSid), true);
    assert.equal(revertLog.at(-1)?.beforeTurnId, "turn-2", "/undo 1 含 steer 时仍必须选中 turn-2 而非 turn-1");
    assert.equal(revertLog.at(-1)?.numTurns, 1, "steer 不得计为独立轮次");
    assert.equal(fs.readFileSync(provFile, "utf8").trim().split("\n").length, 5, "结果不明时本地记录暂不动");

    // 锁定期间二次撤回必须被拒
    const blocked = await rewindTurn(provSid, { uuid: "u-turn-2" });
    assert.equal(blocked.ok, false);
    assert.equal(blocked.status, 409);
    assert.equal(blocked.code, "HISTORY_TX_RECONCILING");

    // 对账：后端已实际提交（只剩 turn-1）-> 补完本地截断并解锁
    backendTurnsDesc = ["turn-1"];
    const rec = await reconcileSessionHistoryTx(provSid);
    assert.equal(rec.ok, true, JSON.stringify(rec));
    assert.equal(rec.status, "committed");
    assert.equal(isHistoryTxLocked(provSid), false);
    const afterRec = fs.readFileSync(provFile, "utf8").trim().split("\n");
    assert.equal(afterRec.length, 2, "对账确认已提交后本地应截断为仅剩第 1 轮（2 行）");
  } finally {
    CFG.engine = prevEngine;
    bindEnginePorts(null);
    bindEnginePorts(AGY_ENGINE_PORTS);
  }
});
