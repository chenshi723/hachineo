import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { CFG, PATHS } from "../gw/config.mjs";
import { bindEnginePorts, isEnginePortsBound } from "../gw/engine-port.mjs";
import { AGY_ENGINE_PORTS, bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
import { CODEX_ENGINE_PORTS } from "../gw/engine-codex-adapter.mjs";
import { CODEX_SHARD_STATES } from "../gw/codex-pool.mjs";
import { ACP_POOL } from "../gw/acp-pool.mjs";
import { findSessionFile } from "../gw/session-meta.mjs";
import { checkSession, sealSession } from "../gw/integrity.mjs";
import { looksBackground } from "../gw/sessmanaged.mjs";
import { commitSessionPinTx, patchSessionPin, sessModel } from "../gw/session-pins.mjs";
import { takeHistorySyncNote } from "../gw/pathnote.mjs";
import { deleteMessage, undoDelete } from "../gw/sessionops.mjs";
import { forkSession, reconcileSessionHistoryTx, rewindLastNTurns, rewindTurn } from "../gw/session-fork.mjs";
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

test("forkSession 克隆新分支（支持截至历史轮截断），原会话纹丝不动并记托管/历史提醒", async () => {
  const sid = "fork-src-001";
  const srcFile = seedSession(sid, [
    { u: "第一轮问题", a: "第一轮回答" },
    { u: "第二轮问题", a: "第二轮回答" },
  ]);
  const origContent = fs.readFileSync(srcFile, "utf8");

  const r = await forkSession(
    sid,
    { uuid: "11111111-1111-4111-8111-000000000000" },
    { acpForkFn: async () => ({ sessionId: "fork-dst-001", acpForked: true }) },
  );
  assert.equal(r.ok, true);
  assert.equal(r.sessionId, "fork-dst-001");
  assert.equal(r.truncatedEarlier, true);
  assert.equal(r.acpForked, true);
  assert.equal(fs.readFileSync(srcFile, "utf8"), origContent, "原会话不得被改动");

  const dst = findSessionFile("fork-dst-001");
  assert.ok(dst, "应生成新分支 jsonl 文件");
  const dstLines = fs.readFileSync(dst.file, "utf8").trim().split("\n").map((l) => JSON.parse(l));
  assert.equal(dstLines.length, 2, "截断至第一轮应只保留 2 行");
  assert.ok(dstLines.every((ev) => ev.sessionId === "fork-dst-001"), "每行 sessionId 应更新为新分支");
  assert.equal(looksBackground("fork-dst-001", Date.now(), ""), false, "新分支必须标记为托管会话，不被归类为杂项");
  const syncNote = takeHistorySyncNote("fork-dst-001");
  assert.match(syncNote, /forked this conversation right after turn #1/i, "AGY 历史截断分叉应写入一次性上下文对齐提醒");
  assert.doesNotMatch(syncNote, /第一轮问题/, "历史对齐提醒不得嵌入原始用户输入片段");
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

test("forkSession 不洗白被篡改会话完整性，并完整继承源会话模型/厂商/思考档位钉选", async () => {
  const dirtySid = "fork-dirty-001";
  const dirtyFile = seedSession(dirtySid, [{ u: "篡改前", a: "答复" }], { seal: true });
  // 模拟外部篡改 jsonl
  fs.appendFileSync(dirtyFile, JSON.stringify({
    type: "user", uuid: "11111111-1111-4111-8111-000000000099", parentUuid: null, sessionId: dirtySid, cwd: CFG.workspace,
    timestamp: new Date(1700000099000).toISOString(), message: { role: "user", content: "外部篡改行" },
  }) + "\n");
  assert.equal(checkSession(dirtySid, dirtyFile), "edited", "源会话应已被标为 edited");

  commitSessionPinTx(() => patchSessionPin(dirtySid, { provider: "antigravity", model: "gemini-2.5-pro", effort: "low" }, "antigravity"));
  const r = await forkSession(dirtySid, {}, { acpForkFn: async () => ({ sessionId: "fork-dirty-dst", acpForked: true }) });
  assert.equal(r.ok, true);
  const dst = findSessionFile("fork-dirty-dst");
  assert.ok(dst);
  assert.equal(checkSession("fork-dirty-dst", dst.file), "edited", "被篡改源会话分叉后必须保留 edited 标记，不得洗白");
  const copiedPin = sessModel("fork-dirty-dst");
  assert.equal(copiedPin?.provider, "antigravity");
  assert.equal(copiedPin?.model, "gemini-2.5-pro");
  assert.equal(copiedPin?.effort, "low");
});

test("forkSession 与 rewindTurn 拒绝非法会话号、路径穿越及并发重入", async () => {
  const badIn = await forkSession("../escape", {}, { localOnly: true });
  assert.equal(badIn.ok, false);
  assert.equal(badIn.status, 400);
  const badRewind = await rewindTurn("../../etc/passwd", {});
  assert.equal(badRewind.ok, false);
  assert.equal(badRewind.status, 400);

  const sid = "fork-guard-001";
  seedSession(sid, [{ u: "你好", a: "在" }]);
  const badAgentId = await forkSession(sid, {}, { acpForkFn: async () => ({ sessionId: "../../pwn", acpForked: true }) });
  assert.equal(badAgentId.ok, false);
  assert.equal(badAgentId.status, 502);

  // 同号冲突拒绝覆盖
  const sameId = await forkSession(sid, {}, { acpForkFn: async () => ({ sessionId: sid, acpForked: true }) });
  assert.equal(sameId.ok, false);
  assert.equal(sameId.status, 409);

  // 并发分叉同一会话：第二个请求必须被互斥锁拒成 409
  let releaseFirst;
  const firstP = forkSession(sid, {}, {
    acpForkFn: () => new Promise((resolve) => { releaseFirst = () => resolve({ sessionId: "fork-guard-dst", acpForked: true }); }),
  });
  const second = await forkSession(sid, {}, { localOnly: true });
  assert.equal(second.ok, false);
  assert.equal(second.status, 409);
  releaseFirst();
  const first = await firstP;
  assert.equal(first.ok, true);
});

test("AGY 热池分叉排他占槽 busy=true 并在收尾释放，防止并发对话撞车", async () => {
  const sid = "fork-pool-001";
  seedSession(sid, [{ u: "池测试", a: "回复" }]);
  let sawBusyDuringRpc = false;
  const fakeEntry = {
    busy: false,
    idleBurstActive: false,
    idleRun: null,
    evicted: false,
    forceCloseOnRelease: false,
    lastUsed: 0,
    client: {
      closed: false,
      child: null,
      async request(method, params) {
        assert.equal(method, "session/fork");
        assert.equal(params.sessionId, sid);
        sawBusyDuringRpc = fakeEntry.busy === true;
        return { sessionId: "fork-pool-dst" };
      },
    },
  };
  ACP_POOL.set(sid, fakeEntry);
  try {
    const r = await forkSession(sid, {});
    assert.equal(r.ok, true, JSON.stringify(r));
    assert.equal(r.sessionId, "fork-pool-dst");
    assert.equal(r.acpForked, true);
    assert.equal(sawBusyDuringRpc, true, "调用 session/fork 期间必须把热池条目标为 busy=true");
    assert.equal(fakeEntry.busy, false, "RPC 结束后必须释放 busy");
  } finally {
    ACP_POOL.delete(sid);
  }
});

test("Codex Stage 2B：按 engineTurnId 事务撤回/分叉、拒撤 steer 与旧记录、超时转 reconciling 锁并可对账收敛", async () => {
  const prevEngine = CFG.engine;
  const calls = [];
  const fakeCodexClient = {
    isAlive: () => true,
    async threadResume(p) { calls.push(["resume", p]); return {}; },
    async threadFork(p) { calls.push(["fork", p]); return { thread: { id: "codex-fork-dst" }, approvalPolicy: p.approvalPolicy, sandbox: p.sandbox, approvalsReviewer: p.approvalsReviewer, cwd: p.cwd }; },
    async threadTurnsList(p) { calls.push(["turns", p]); return { turns: p.threadId === "codex-fork-dst" ? [{ id: "t1" }] : [{ id: "t2" }, { id: "t1" }] }; },
    async threadRevert(p) { calls.push(["revert", p]); return { ok: true }; },
  };
  const fakeCodexPool = {
    shards: new Map([["s1", { key: "s1", state: CODEX_SHARD_STATES.READY, client: fakeCodexClient, loadedThreads: new Map(), threadPlanModes: new Map() }]]),
    sessions: new Map(),
    isPinned: () => false,
    pinRpc: () => {},
    unpinRpc: () => {},
  };

  // 1) 底层 forkCodexThread 直接传 lastTurnId 并核验全策略回显
  const fk = await CODEX_ENGINE_PORTS.pool.forkSession({
    sessionId: "codex-src-001",
    cwd: CFG.workspace,
    lastTurnId: "t1",
    turnsToDrop: 1,
    pool: fakeCodexPool,
  });
  assert.equal(fk.sessionId, "codex-fork-dst");
  assert.equal(fk.engineForked, true);
  assert.equal(fk.truncatedOnEngine, true);
  assert.ok(calls.some(([m, p]) => m === "fork" && p.threadId === "codex-src-001" && p.lastTurnId === "t1" && p.approvalPolicy === "untrusted" && p.approvalsReviewer === "user"));

  // 2) 缺 engineTurnId 的旧记录：Fail-Closed 409，零后端调用、本地不变
  const legacySid = "codex-legacy-001";
  const legacyFile = seedSession(legacySid, [
    { u: "旧第一轮", a: "旧答复一" },
    { u: "旧第二轮", a: "旧答复二" },
  ]);
  const origLegacy = fs.readFileSync(legacyFile, "utf8");

  // 3) 带真实 engineTurnId 与中途 steer 的新会话记录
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
  const forkLog = [];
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
      forkSession: async (p) => { forkLog.push(p); return { sessionId: "codex-prov-fork-dst", engineForked: true, truncatedOnEngine: Boolean(p.lastTurnId) }; },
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

    const legFk = await forkSession(legacySid, { uuid: "11111111-1111-4111-8111-000000000000" });
    assert.equal(legFk.ok, false);
    assert.equal(legFk.status, 409);
    assert.equal(legFk.code, "CODEX_TURN_ID_UNPROVABLE");
    assert.equal(forkLog.length, 0);

    // steer 不得单独撤回或作为分叉起点
    const steerRw = await rewindTurn(provSid, { uuid: "u-steer-2" });
    assert.equal(steerRw.ok, false);
    assert.equal(steerRw.status, 409);
    assert.equal(steerRw.code, "CODEX_STEER_NOT_REWINDABLE");
    const steerFk = await forkSession(provSid, { uuid: "u-steer-2" });
    assert.equal(steerFk.ok, false);
    assert.equal(steerFk.status, 409);
    assert.equal(steerFk.code, "CODEX_STEER_NOT_FORKABLE");

    // 历史截断分叉：传精确 lastTurnId="turn-1"
    const okFk = await forkSession(provSid, { uuid: "u-turn-1" });
    assert.equal(okFk.ok, true, JSON.stringify(okFk));
    assert.equal(okFk.engineTruncated, true);
    assert.equal(forkLog.at(-1)?.lastTurnId, "turn-1");

    // 后端结果不明（ambiguous: true）-> 持久化 reconciling 锁、不动本地记录、阻止二次撤回，对账后自动补完截断并解锁
    revertBehavior = async (p) => { revertLog.push(p); return { ok: false, reverted: false, ambiguous: true, error: "revertThread timeout" }; };
    const amb = await rewindLastNTurns(provSid, 1);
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

test("forkSession 按语言本地化分支标题前缀，且异步变更期间互斥拦截 deleteMessage / undoDelete", async () => {
  const sid = "fork-en-title-001";
  seedSession(sid, [{ u: "Fix login", a: "Done" }]);
  const fkEn = await forkSession(sid, {}, { localOnly: true, lang: "en" });
  assert.equal(fkEn.ok, true, JSON.stringify(fkEn));
  assert.ok(fkEn.title.startsWith("Fork · "), `英文分叉标题应使用 Fork · 前缀，实际: ${fkEn.title}`);
  const fkEn2 = await forkSession(fkEn.sessionId, {}, { localOnly: true, lang: "en" });
  assert.equal(fkEn2.ok, true);
  assert.equal(fkEn2.title.startsWith("Fork · Fork · "), false, "再次分叉不应重复叠加 Fork · 前缀");

  // 并发互斥：异步 forkSession 等待期间，deleteMessage 必须返回 409
  const raceSid = "agy-fk-race-001";
  seedSession(raceSid, [{ u: "第一轮", a: "答复一" }, { u: "第二轮", a: "答复二" }]);
  let releaseFork;
  let forkEntered;
  const enteredPromise = new Promise((resolve) => { forkEntered = resolve; });
  const gatePromise = new Promise((resolve) => { releaseFork = resolve; });
  const fkPromise = forkSession(raceSid, {}, {
    acpForkFn: async () => {
      forkEntered();
      await gatePromise;
      return { sessionId: "agy-fk-race-dst", acpForked: true };
    },
  });
  await enteredPromise;
  const delDuring = deleteMessage(raceSid, "第一轮", 0, "user");
  assert.equal(delDuring.ok, false);
  assert.equal(delDuring.status, 409, "异步分叉等待期间 deleteMessage 必须被互斥锁拦截");
  releaseFork();
  const fkRes = await fkPromise;
  assert.equal(fkRes.ok, true);
});
