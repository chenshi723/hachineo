// P0-01 ACP 常驻池权限状态机与并发竞态回归测试
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG } from "../gw/config.mjs";
import { SETTINGS } from "../gw/settings-store.mjs";
import { isEnginePortsBound } from "../gw/engine-port.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
import { RUNS } from "../gw/runs.mjs";
import { setPermMode } from "../gw/queue.mjs";
import { routeClaude, safeMode } from "../gw/claude.mjs";
import { runAcpTurn, closeAllAcpClients } from "../gw/acp.mjs";
import { ACP_POOL, closeAcpSession, setAcpPoolPermMode } from "../gw/acp-pool.mjs";
import { createPermSync, dispatchPermSync, negotiateAcpSessionConfig, waitPermSync } from "../gw/acp-handshake.mjs";
import { parkAcpEntryInPool } from "../gw/acp-idle.mjs";
import { createAcpIdleBurstController } from "../gw/acp-idle-burst.mjs";
import { settleAcpTurn } from "../gw/run-settle.mjs";
import { createAcpPermissionHandler } from "../gw/run-permissions.mjs";

const SAFE_MODE_FILE = path.join(CFG.home, ".ccapp-safe-mode");
const toggleSafeMode = (on) => {
  if (on) fs.writeFileSync(SAFE_MODE_FILE, "1");
  else { try { fs.unlinkSync(SAFE_MODE_FILE); } catch { /* 清理安全模式标记失败可忽略 */ } }
};

if (!isEnginePortsBound()) bindAgyEnginePorts();

const tmpRoot = fs.mkdtempSync(path.join(CFG.workspace, "acp-perm-sync-race-"));
after(() => {
  toggleSafeMode(false);
  closeAllAcpClients();
  try { fs.rmSync(tmpRoot, { recursive: true, force: true }); } catch { /* 清理临时目录失败可忽略 */ }
});

function writeMockAcpScript(name, { sid, traceFile, setModeDelayByMode = {}, rejectSetMode = false, rejectSetModeOnceFor = null, rejectSetModeOnPromptGt = -1 }) {
  const file = path.join(tmpRoot, name);
  const src = `#!${process.execPath}
"use strict";
const fs = require("node:fs");
const readline = require("node:readline");
const SID = ${JSON.stringify(sid)};
const TRACE = ${JSON.stringify(traceFile)};
const DELAYS = ${JSON.stringify(setModeDelayByMode)};
const REJECT_ALL = ${JSON.stringify(Boolean(rejectSetMode))};
const REJECT_ONCE_FOR = ${JSON.stringify(rejectSetModeOnceFor)};
const REJECT_AFTER_PROMPTS = ${JSON.stringify(rejectSetModeOnPromptGt)};
const trace = (rec) => fs.appendFileSync(TRACE, JSON.stringify(rec) + "\\n");
const send = (obj) => process.stdout.write(JSON.stringify(obj) + "\\n");

let currentMode = "default";
let promptCount = 0;
let rejectedOnce = false;

const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  const raw = line.trim();
  if (!raw) return;
  const msg = JSON.parse(raw);
  if (msg.id === undefined) {
    trace({ type: "notify", method: msg.method, params: msg.params ?? null });
    return;
  }
  if (msg.method === "initialize") {
    trace({ type: "req", method: "initialize" });
    return send({
      jsonrpc: "2.0",
      id: msg.id,
      result: {
        protocolVersion: 1,
        agentCapabilities: { sessionCapabilities: { resume: {} } },
      },
    });
  }
  if (msg.method === "session/new" || msg.method === "session/resume") {
    trace({ type: "req", method: msg.method });
    return send({
      jsonrpc: "2.0",
      id: msg.id,
      result: {
        sessionId: SID,
        models: { currentModelId: "gemini-4-neon" },
        modes: {
          currentModeId: currentMode,
          availableModes: [{ id: "default" }, { id: "accept-edits" }, { id: "plan" }],
        },
      },
    });
  }
  if (msg.method === "session/set_mode") {
    const modeId = String(msg.params?.modeId || "");
    const delayMs = Number(DELAYS[modeId]) || 0;
    trace({ type: "set_mode_recv", modeId });
    const finish = () => {
      const shouldReject = REJECT_ALL
        || (REJECT_AFTER_PROMPTS >= 0 && promptCount > REJECT_AFTER_PROMPTS)
        || (REJECT_ONCE_FOR && !rejectedOnce && modeId === REJECT_ONCE_FOR);
      if (shouldReject) {
        if (REJECT_ONCE_FOR && modeId === REJECT_ONCE_FOR) rejectedOnce = true;
        trace({ type: "set_mode_err", modeId, currentMode });
        return send({ jsonrpc: "2.0", id: msg.id, error: { code: -32000, message: "mode rejected: " + modeId } });
      }
      currentMode = modeId;
      trace({ type: "set_mode_ok", modeId, currentMode });
      return send({ jsonrpc: "2.0", id: msg.id, result: { ok: true } });
    };
    if (delayMs > 0) setTimeout(finish, delayMs);
    else finish();
    return;
  }
  if (msg.method === "session/set_config_option") {
    return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  }
  if (msg.method === "session/prompt") {
    promptCount++;
    trace({ type: "prompt", n: promptCount, serverMode: currentMode });
    send({
      jsonrpc: "2.0",
      method: "session/update",
      params: { sessionId: SID, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "ok-" + promptCount + "@" + currentMode } } },
    });
    return send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
  }
});
`;
  fs.writeFileSync(file, src, { mode: 0o755 });
  return file;
}

const readTrace = (file) => (
  fs.existsSync(file)
    ? fs.readFileSync(file, "utf8").split("\n").filter(Boolean).map((l) => JSON.parse(l))
    : []
);

test("Scenario 1: post-finalizeTurn / pre-endRun 全局 setPermMode(acceptEdits) 不触发过期 applyMode，受限 Turn 2 必在 prompt 前压回 default", async () => {
  const prevSettingPerm = SETTINGS.permissionMode;
  const sid1 = `perm-s1-${crypto.randomUUID()}`;
  const trace1 = path.join(tmpRoot, "s1.jsonl");
  fs.writeFileSync(trace1, "");
  const script1 = writeMockAcpScript("mock-s1.cjs", { sid: sid1, traceFile: trace1 });

  const run1 = {
    id: "r-perm-s1-1",
    sessionId: sid1,
    cwd: tmpRoot,
    permMode: "default",
    bgList: [],
    bgTasks: 0,
    log: [],
    perms: new Map([["stale-perm", { id: "stale-perm" }]]),
    cancelPermsCalled: 0,
    cancelPerms() { this.cancelPermsCalled++; this.perms.clear(); },
  };
  RUNS.set(run1.id, run1);
  try {
    // 1a. Turn 1 在 default 跑完并入池，finalizeTurn 必须清掉 run1.setMode 且清理残留权限卡
    const r1 = await runAcpTurn({
      bin: process.execPath,
      args: [script1],
      cwd: tmpRoot,
      env: { ...process.env },
      sessionId: sid1,
      prompt: "turn-1",
      permMode: "default",
      run: run1,
      keepAlive: true,
      emit: () => {},
    });
    assert.equal(r1.ok, true, r1.error || "");
    assert.equal(run1.setMode, null, "finalizeTurn 后必须置空 run.setMode");
    assert.equal(run1.cancelPermsCalled, 1, "finalizeTurn 发现未清权限卡必须调用 cancelPerms");
    assert.equal(run1.perms.size, 0);

    // 挂起在 settleAcpTurn / sealSessionFn 阶段（此时 finalizeTurn 已完、endRun 尚未跑，run1 仍在 RUNS）
    let sealEntered;
    const sealEnteredP = new Promise((r) => { sealEntered = r; });
    let releaseSeal;
    const sealHold = new Promise((r) => { releaseSeal = r; });

    const settleP = settleAcpTurn({
      run: run1,
      item: { message: "turn-1" },
      acpRes: r1,
      P: { id: "antigravity", group: "agy", protocol: "native" },
      model: "gemini-4-neon",
      effort: "",
      cwd: tmpRoot,
      permMode: "default",
      message: "turn-1",
      isSlashCmd: false,
      hasIntegNote: false,
      tBoot: Date.now() - 10,
      hadAcpSid: true,
      sfile: () => null,
      settleTurnUsage: async () => true,
      noteAcpInit: () => {},
      emit: () => {},
      autoTitle: () => {},
      port: {
        runTag: () => "[r-perm-s1-1]",
        clearInterrupted: () => {},
        endRun: (r) => { r.ended = true; RUNS.delete(r.id); return true; },
        idleArm: () => {},
        enqueue: () => {},
      },
      deps: {
        sealSessionAsync: async () => { sealEntered(); await sealHold; },
        feedAcpWindow: () => false,
        releaseAcpIdleGate: () => {},
      },
    });

    await sealEnteredP;
    assert.equal(RUNS.has(run1.id), true, "sealSessionFn 阻塞期间 run1 仍在 RUNS 中");
    const beforeSetPermCount = readTrace(trace1).filter((e) => e.type === "set_mode_recv").length;

    // 在 post-finalizeTurn / pre-endRun 窗口全局提权 acceptEdits
    const resMode = setPermMode("acceptEdits", { persist: false });
    assert.equal(resMode.mode, "acceptEdits");
    await new Promise((r) => setTimeout(r, 40));

    const afterSetPermRecs = readTrace(trace1).filter((e) => e.type === "set_mode_recv");
    assert.equal(afterSetPermRecs.length, beforeSetPermCount, "run1.setMode 已清零，不得在 settle 窗口对已入池客户端补发过期 accept-edits");

    releaseSeal();
    await settleP;
    assert.equal(RUNS.has(run1.id), false);

    // 1b. 模拟池中 entry 尚未确认应用模式（appliedPermMode=null 而 permMode="default"，或服务端处于 accept-edits）：
    //     acp.mjs:298 绝不可回落读 entry.permMode 掩盖未同步服务端，受限 Turn 2 必先发 session/set_mode("default") 再发 prompt
    const pooled = ACP_POOL.get(sid1);
    assert.ok(pooled);
    pooled.appliedPermMode = null;
    pooled.permSync = null;
    pooled.permMode = "default";

    const run2 = { id: "r-perm-s1-2", sessionId: sid1, unattended: true, bgList: [], bgTasks: 0 };
    const r2 = await runAcpTurn({
      bin: process.execPath,
      args: [script1],
      cwd: tmpRoot,
      env: { ...process.env },
      sessionId: sid1,
      prompt: "turn-2-restricted",
      permMode: "default",
      disallowedTools: ["Edit"],
      run: run2,
      keepAlive: true,
      emit: () => {},
    });
    assert.equal(r2.ok, true, r2.error || "");
    assert.equal(r2.reused, true);
    assert.equal(r2.resultText, "ok-2@default");

    const evs = readTrace(trace1);
    const prompt1Idx = evs.findIndex((e) => e.type === "prompt" && e.n === 1);
    const prompt2Idx = evs.findIndex((e) => e.type === "prompt" && e.n === 2);
    assert.ok(prompt2Idx > prompt1Idx);
    const betweenPrompts = evs.slice(prompt1Idx + 1, prompt2Idx);
    assert.ok(
      betweenPrompts.some((e) => e.type === "set_mode_ok" && e.modeId === "default"),
      `受限 Turn 2 必须在 session/prompt 前发送 session/set_mode("default")，实际=${JSON.stringify(betweenPrompts)}`,
    );
    assert.equal(evs[prompt2Idx].serverMode, "default", "受限 Turn 2 绝不得在 accept-edits 下执行 prompt");
  } finally {
    RUNS.delete(run1.id);
    SETTINGS.permissionMode = prevSettingPerm;
    closeAcpSession(sid1, { immediate: true });
  }
});

test("Scenario 2: idleBurst 在途提权 RPC (default -> accept-edits) 立即被受限 Turn 2 借回 -> 排空后必下发 default 再 prompt", async () => {
  const sid = `perm-s2-${crypto.randomUUID()}`;
  const traceFile = path.join(tmpRoot, "s2.jsonl");
  fs.writeFileSync(traceFile, "");
  // 让 accept-edits 故意慢 120ms，确保 Turn 2 借回时该 RPC 仍在途
  const script = writeMockAcpScript("mock-s2.cjs", {
    sid,
    traceFile,
    setModeDelayByMode: { "accept-edits": 120 },
  });

  try {
    const r1 = await runAcpTurn({
      bin: process.execPath,
      args: [script],
      cwd: tmpRoot,
      env: { ...process.env },
      sessionId: sid,
      prompt: "turn-1",
      permMode: "default",
      run: { id: "r-perm-s2-1", bgList: [], bgTasks: 0 },
      keepAlive: true,
      emit: () => {},
    });
    assert.equal(r1.ok, true, r1.error || "");

    const entry = ACP_POOL.get(sid);
    assert.ok(entry);
    entry.idleBurstActive = true;

    // 触发在途提权 RPC（default -> accept-edits），不等待其完成
    setAcpPoolPermMode("acceptEdits");
    assert.ok(entry.permSync?.inFlight, "setAcpPoolPermMode 必须立刻建立在途 permSync.inFlight");
    assert.equal(entry.permSync.dirty, true, "发送前必须同步置 dirty=true");
    assert.equal(entry.permSyncDirty, true);

    // 立刻以受限 Turn 2（wantServerMode="default"）借回该常驻条目
    const r2 = await runAcpTurn({
      bin: process.execPath,
      args: [script],
      cwd: tmpRoot,
      env: { ...process.env },
      sessionId: sid,
      prompt: "turn-2-restricted",
      permMode: "default",
      disallowedTools: ["Edit"],
      run: { id: "r-perm-s2-2", unattended: true, bgList: [], bgTasks: 0 },
      keepAlive: true,
      emit: () => {},
    });
    assert.equal(r2.ok, true, r2.error || "");
    assert.equal(r2.reused, true);
    assert.equal(r2.resultText, "ok-2@default");

    const evs = readTrace(traceFile);
    const prompt1Idx = evs.findIndex((e) => e.type === "prompt" && e.n === 1);
    const prompt2Idx = evs.findIndex((e) => e.type === "prompt" && e.n === 2);
    const between = evs.slice(prompt1Idx + 1, prompt2Idx);
    const upOkIdx = between.findIndex((e) => e.type === "set_mode_ok" && e.modeId === "accept-edits");
    const downOkIdx = between.findIndex((e) => e.type === "set_mode_ok" && e.modeId === "default");
    assert.ok(upOkIdx >= 0, `应观测到在途 accept-edits 完成，实际=${JSON.stringify(between)}`);
    assert.ok(downOkIdx > upOkIdx, `Turn 2 必须在排空 accept-edits 后再下发 default，实际=${JSON.stringify(between)}`);
    assert.equal(evs[prompt2Idx].serverMode, "default");

    const parked = ACP_POOL.get(sid);
    assert.equal(parked?.appliedPermMode, "default");
    assert.equal(parked?.permSyncDirty, false);
  } finally {
    closeAcpSession(sid, { immediate: true });
  }
});

test("Scenario 3: 乱序/迟到 RPC — 慢降权 #1 失败晚于新提权 #2：绝不误杀暖池条目且不把 permSyncDirty 翻回 true", async () => {
  const sid = `perm-s3-${crypto.randomUUID()}`;
  const reqCalls = [];
  let rejectDowngrade1;
  const entry = {
    sessionId: sid,
    key: "k-s3",
    busy: false,
    idleBurstActive: true,
    permMode: "acceptEdits",
    appliedPermMode: "acceptEdits",
    permSyncDirty: false,
    modes: { availableModes: [{ id: "default" }, { id: "accept-edits" }] },
    client: {
      closed: false,
      close() { this.closed = true; },
      notify() {},
      request(method, params) {
        reqCalls.push(params.modeId);
        if (params.modeId === "default") {
          return new Promise((_, reject) => { rejectDowngrade1 = reject; });
        }
        return Promise.resolve({ ok: true });
      },
    },
  };
  ACP_POOL.set(sid, entry);
  try {
    // 3a. 串行链：慢降权 #1 尚在途时，紧接着触发提权 #2；随后慢降权 #1 失败
    setAcpPoolPermMode("default");
    assert.deepEqual(reqCalls, ["default"]);
    assert.equal(entry.permSync.seq, 1);

    setAcpPoolPermMode("acceptEdits");
    assert.equal(entry.permSync.seq, 2);
    // 串行化保证 #2 尚未抢发到服务端
    assert.deepEqual(reqCalls, ["default"]);

    // 慢降权 #1 拒绝 -> seq(1) !== ps.seq(2)，绝不可 fail-closed 杀池，且链不中断继续发 #2
    rejectDowngrade1(new Error("slow downgrade failed"));
    await waitPermSync(entry.permSync);

    assert.deepEqual(reqCalls, ["default", "accept-edits"]);
    assert.equal(ACP_POOL.get(sid), entry, "过期降权 RPC 失败绝不可销毁暖池条目");
    assert.equal(entry.client.closed, false);
    assert.equal(entry.appliedPermMode, "acceptEdits");
    assert.equal(entry.permSyncDirty, false);
    assert.equal(entry.permSync.dirty, false);

    // 3b. 显式模拟真乱序结算：RPC #1 在 RPC #2 已成功后才迟到 reject -> 仍被 seq 拦阻，不杀条目、不翻回 dirty=true
    let rejectLate1;
    let errorCbCalls = 0;
    const ps = entry.permSync;
    const pLate1 = dispatchPermSync({
      ps,
      entry,
      targetMode: "default",
      sendRpc: () => new Promise((_, reject) => { rejectLate1 = reject; }),
      onError: () => { errorCbCalls++; },
    });
    // 模拟重叠派发：清空 inFlight 指针让 RPC #2 并发抢先完成
    ps.inFlight = null;
    const ok2 = await dispatchPermSync({
      ps,
      entry,
      targetMode: "acceptEdits",
      sendRpc: async () => ({ ok: true }),
    });
    assert.equal(ok2, true);
    assert.equal(entry.appliedPermMode, "acceptEdits");
    assert.equal(entry.permSyncDirty, false);

    // 此时迟到 RPC #1 才 reject
    rejectLate1(new Error("late out-of-order rejection"));
    assert.equal(await pLate1, false);
    assert.equal(errorCbCalls, 0, "过期 RPC #1 迟到失败不得触发降权 onError/杀池回调");
    assert.equal(ACP_POOL.get(sid), entry);
    assert.equal(entry.appliedPermMode, "acceptEdits");
    assert.equal(entry.permSyncDirty, false, "过期 RPC #1 迟到失败绝不可把 permSyncDirty 翻回 true");
    assert.equal(ps.dirty, false);
  } finally {
    ACP_POOL.delete(sid);
  }
});

test("Scenario 4: 受限回合 session/set_mode(default) 拒绝 -> fail-closed：永不发送 session/prompt 且销毁客户端", async () => {
  // 4a. 冷启受限回合：set_mode("default") 拒绝 -> 不发 prompt，不入池
  const sidCold = `perm-s4-cold-${crypto.randomUUID()}`;
  const traceCold = path.join(tmpRoot, "s4-cold.jsonl");
  fs.writeFileSync(traceCold, "");
  const scriptCold = writeMockAcpScript("mock-s4-cold.cjs", {
    sid: sidCold,
    traceFile: traceCold,
    rejectSetMode: true,
  });

  const resCold = await runAcpTurn({
    bin: process.execPath,
    args: [scriptCold],
    cwd: tmpRoot,
    env: { ...process.env },
    sessionId: sidCold,
    prompt: "must-not-run",
    permMode: "bypassPermissions",
    disallowedTools: ["Bash"],
    run: { id: "r-perm-s4-cold", bgList: [], bgTasks: 0 },
    keepAlive: true,
    emit: () => {},
  });
  assert.equal(resCold.ok, false);
  assert.match(String(resCold.error || ""), /failed to restrict server permission mode/);
  assert.equal(readTrace(traceCold).some((e) => e.type === "prompt"), false, "冷启受限降权失败绝不可发送 session/prompt");
  assert.equal(ACP_POOL.has(sidCold), false, "冷启受限降权失败必须销毁客户端而非入池");

  // 4b. 复用高权暖池条目进受限 Turn 2：set_mode("default") 拒绝 -> 不发 prompt，销毁原暖池客户端
  const sidWarm = `perm-s4-warm-${crypto.randomUUID()}`;
  const traceWarm = path.join(tmpRoot, "s4-warm.jsonl");
  fs.writeFileSync(traceWarm, "");
  const scriptWarm = writeMockAcpScript("mock-s4-warm.cjs", {
    sid: sidWarm,
    traceFile: traceWarm,
    rejectSetModeOnPromptGt: 0,
  });

  try {
    const r1 = await runAcpTurn({
      bin: process.execPath,
      args: [scriptWarm],
      cwd: tmpRoot,
      env: { ...process.env },
      sessionId: sidWarm,
      prompt: "warm-turn-1",
      permMode: "acceptEdits",
      run: { id: "r-perm-s4-w1", bgList: [], bgTasks: 0 },
      keepAlive: true,
      emit: () => {},
    });
    assert.equal(r1.ok, true, r1.error || "");
    assert.equal(ACP_POOL.get(sidWarm)?.appliedPermMode, "acceptEdits");

    const r2 = await runAcpTurn({
      bin: process.execPath,
      args: [scriptWarm],
      cwd: tmpRoot,
      env: { ...process.env },
      sessionId: sidWarm,
      prompt: "warm-turn-2-must-not-run",
      permMode: "default",
      disallowedTools: ["Edit"],
      run: { id: "r-perm-s4-w2", unattended: true, bgList: [], bgTasks: 0 },
      keepAlive: true,
      emit: () => {},
    });
    assert.equal(r2.ok, false);
    assert.match(String(r2.error || ""), /failed to restrict server permission mode/);
    const prompts = readTrace(traceWarm).filter((e) => e.type === "prompt");
    assert.equal(prompts.length, 1, "受限 Turn 2 收紧权限失败后绝不可向服务端发送第 2 次 session/prompt");
    assert.equal(ACP_POOL.has(sidWarm), false, "受限 Turn 2 失败后必须 fail-closed 销毁暖池客户端");
  } finally {
    closeAcpSession(sidWarm, { immediate: true });
  }
});

test("耦合隐患回归: idle-burst 屏蔽在途/受限提权更新 + run-settle 自动压缩权限按当前设置夹紧 + idle 无人值守禁回落 allow_always", async () => {
  // 1. acp-idle-burst.mjs：permSync.inFlight 在途或 restrictedRun 时不得被 current_mode_update 篡改/提权
  const sidBurst = `perm-burst-${crypto.randomUUID()}`;
  const published = [];
  const fakeEntry = {
    sessionId: sidBurst,
    cwd: tmpRoot,
    busy: false,
    evicted: false,
    forceCloseOnRelease: false,
    restrictedRun: false,
    permMode: "default",
    appliedPermMode: "default",
    permSyncDirty: false,
    permSync: { seq: 1, dirty: true, appliedMode: "default", inFlight: Promise.resolve() },
    knownToolIds: new Set(),
    bgTasks: new Map(),
    client: { closed: false },
    _poolEpoch: 1,
  };
  const ctrl = createAcpIdleBurstController({
    entry: fakeEntry,
    sessionId: sidBurst,
    mountEpoch: 1,
    isEntryActive: () => true,
    publishEvent: (ev) => published.push(ev),
  });
  ctrl.handleNotification("session/update", {
    sessionId: sidBurst,
    update: { sessionUpdate: "current_mode_update", currentModeId: "accept-edits" },
  });
  assert.equal(fakeEntry.permMode, "default", "permSync.inFlight 在途时必须忽略 current_mode_update");
  assert.equal(fakeEntry.appliedPermMode, "default");
  assert.equal(published.length, 0);

  // inFlight 结束但处于 restrictedRun：不得提权，且标记 dirty=true 迫使下轮重同步
  fakeEntry.permSync.inFlight = null;
  fakeEntry.permSync.dirty = false;
  fakeEntry.permSyncDirty = false;
  fakeEntry.restrictedRun = true;
  ctrl.handleNotification("session/update", {
    sessionId: sidBurst,
    update: { sessionUpdate: "current_mode_update", currentModeId: "accept-edits" },
  });
  assert.equal(fakeEntry.permMode, "default", "restrictedRun 下 current_mode_update 不得抬高 entry.permMode");
  assert.equal(fakeEntry.permSyncDirty, true);
  assert.equal(fakeEntry.permSync.dirty, true);
  assert.equal(published.length, 0);

  // 2. run-settle.mjs：自动压缩入队 permissionMode 按当前 safeModePerm(settings.permissionMode) 夹紧，禁止复活过期高权
  const enqueued = [];
  await settleAcpTurn({
    run: { id: "r-ac-clamp", sessionId: "s-ac-clamp", permMode: "bypassPermissions", cwd: tmpRoot },
    item: { message: "hi" },
    acpRes: { ok: true, sessionId: "s-ac-clamp", resultText: "done", usage: { context_tokens: 95000, context_window: 100000 } },
    P: { id: "antigravity", group: "agy", protocol: "native" },
    model: "gemini-4-neon",
    effort: "",
    cwd: tmpRoot,
    permMode: "bypassPermissions",
    message: "hi",
    isSlashCmd: false,
    hasIntegNote: false,
    tBoot: Date.now() - 10,
    hadAcpSid: true,
    sfile: () => null,
    settleTurnUsage: async () => true,
    noteAcpInit: () => {},
    emit: () => {},
    autoTitle: () => {},
    port: {
      runTag: () => "[r-ac-clamp]",
      clearInterrupted: () => {},
      endRun: (r) => { r.ended = true; return true; },
      idleArm: () => {},
      enqueue: (q) => enqueued.push(q),
    },
    deps: {
      sealSessionAsync: async () => {},
      feedAcpWindow: () => false,
      releaseAcpIdleGate: () => {},
      currentModelInfo: () => ({ context_window: 100000 }),
      acpAutoCompactLine: () => 80000,
      shouldPromptCompact: () => ({ shouldCompact: true, ratio: 0.95, threshold: 0.8 }),
      settings: { permissionMode: "default" },
    },
  });
  assert.equal(enqueued.length, 1);
  assert.equal(enqueued[0].permissionMode, "default", "过期的 run.permMode=bypassPermissions 不得盖过已降权的 settings.permissionMode=default");

  // 3. acp-idle.mjs：unattended 池条目仅存在 allow_always 选项时禁止回落放行（必须走 reject_once）
  const sidIdle = `perm-idle-unattended-${crypto.randomUUID()}`;
  let idleHandlers = null;
  const idleClient = {
    closed: false,
    child: null,
    setHandlers(h) { idleHandlers = h; },
    close() { this.closed = true; },
    notify() {},
  };
  try {
    parkAcpEntryInPool({
      poolEntry: null,
      client: idleClient,
      activeSessionId: sidIdle,
      pKey: "k-idle-unattended",
      originRunId: "orig-idle",
      originStart: 0,
      onBgChange: () => {},
      onBgWake: null,
      cwd: tmpRoot,
      sessModels: null,
      sessModes: null,
      sessConfig: null,
      model: "gemini-4-neon",
      modelApplied: "gemini-4-neon",
      reused: false,
      effort: "",
      effortApplied: null,
      permMode: "default",
      effectivePermMode: "default",
      useSkipPermsFlag: false,
      disallowedTools: [],
      allowedTools: ["Read"],
      restrictedRun: true,
      run: { id: "r-idle-u", unattended: true },
      state: { knownToolIds: new Set(), usage: null },
      bgTasks: new Map(),
      subagentScanCursor: { offset: 0, discovered: new Map() },
      turnNudgedBgTasks: new Set(),
      retiredTaskIds: new Set(),
      brainDir: tmpRoot,
      knownChildKeys: new Set(),
      daemonChildKeys: new Set(),
      bgPollMs: 60000,
      bgGraceMs: 60000,
      activeBgPollMs: 60000,
      probeBgShell: () => false,
      isPidAlive: () => false,
      attributeBgTaskChild: null,
      isBenignStderr: () => false,
      prevBeforePool: null,
    });
    assert.ok(idleHandlers?.onRequest);
    const onlyAlwaysRes = await idleHandlers.onRequest("session/request_permission", {
      toolCall: { toolCallId: "tc-read-1", title: "read_file", name: "read_file", kind: "read", rawInput: { path: path.join(tmpRoot, "a.txt") } },
      options: [
        { optionId: "allow_always", kind: "allow_always" },
        { optionId: "reject_once", kind: "reject_once" },
      ],
    });
    assert.deepEqual(
      onlyAlwaysRes,
      { outcome: { outcome: "selected", optionId: "reject_once" } },
      "unattended 空闲权限裁决不得回落选中 allow_always",
    );
    const onceRes = await idleHandlers.onRequest("session/request_permission", {
      toolCall: { toolCallId: "tc-read-2", title: "read_file", name: "read_file", kind: "read", rawInput: { path: path.join(tmpRoot, "a.txt") } },
      options: [
        { optionId: "allow_once", kind: "allow_once" },
        { optionId: "reject_once", kind: "reject_once" },
      ],
    });
    assert.deepEqual(
      onceRes,
      { outcome: { outcome: "selected", optionId: "allow_once" } },
      "存在 allow_once 时允许白名单工具放行",
    );
  } finally {
    closeAcpSession(sidIdle, { immediate: true });
  }
});

test("Adversarial #1: 正常完工回合残留未决权限/提问卡 -> finalizeTurn 清理 run.perms 且绝不污染 run.aborted", async () => {
  const sid = `perm-adv1-${crypto.randomUUID()}`;
  const scriptFile = path.join(tmpRoot, "mock-adv1-stale-perms.cjs");
  fs.writeFileSync(scriptFile, `#!${process.execPath}
"use strict";
const readline = require("node:readline");
const SID = ${JSON.stringify(sid)};
const send = (obj) => process.stdout.write(JSON.stringify(obj) + "\\n");
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  const raw = line.trim();
  if (!raw) return;
  const msg = JSON.parse(raw);
  if (msg.id === undefined) return;
  if (msg.method === "initialize") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { sessionCapabilities: { resume: {} } } } });
  }
  if (msg.method === "session/new" || msg.method === "session/resume") {
    return send({
      jsonrpc: "2.0",
      id: msg.id,
      result: {
        sessionId: SID,
        models: { currentModelId: "gemini-4-neon" },
        modes: { currentModeId: "default", availableModes: [{ id: "default" }, { id: "accept-edits" }] },
      },
    });
  }
  if (msg.method === "session/set_mode" || msg.method === "session/set_config_option") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { ok: true } });
  }
  if (msg.method === "session/prompt") {
    // 同时发出一张工具权限卡与一张 elicitation 提问卡，不等回答便正常完成本轮 prompt
    send({
      jsonrpc: "2.0",
      id: "srv-perm-1",
      method: "session/request_permission",
      params: {
        sessionId: SID,
        toolCall: { toolCallId: "tc-stale-1", title: "Bash", name: "run_shell", kind: "execute", rawInput: { command: "echo hi" } },
        options: [{ optionId: "allow_once", kind: "allow_once" }, { optionId: "reject_once", kind: "reject_once" }],
      },
    });
    send({
      jsonrpc: "2.0",
      id: "srv-elicit-1",
      method: "elicitation/create",
      params: {
        elicitationId: "el-stale-1",
        message: "confirm?",
        requestedSchema: { type: "object", properties: { ok: { type: "boolean" } }, required: ["ok"] },
      },
    });
    setTimeout(() => {
      send({
        jsonrpc: "2.0",
        method: "session/update",
        params: { sessionId: SID, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "finished-cleanly" } } },
      });
      send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
    }, 35);
  }
});
`, { mode: 0o755 });

  const emitted = [];
  const run = {
    id: "r-adv1-clean",
    sessionId: sid,
    cwd: tmpRoot,
    permMode: "default",
    aborted: false,
    ended: false,
    bgList: [],
    bgTasks: 0,
  };
  const port = {
    runTag: () => "[r-adv1]",
    publishState: () => {},
    permView: (p) => p,
    holdLane: () => {},
    setPermMode: () => {},
    abortRun: () => {},
  };
  const askPermission = createAcpPermissionHandler({ run, emit: (ev) => emitted.push(ev), allowed: [], disallowed: [], port });

  try {
    const res = await runAcpTurn({
      bin: process.execPath,
      args: [scriptFile],
      cwd: tmpRoot,
      env: { ...process.env },
      sessionId: sid,
      prompt: "stale-perm-turn",
      permMode: "default",
      run,
      keepAlive: true,
      askPermission,
      emit: (ev) => emitted.push(ev),
    });
    assert.equal(res.ok, true, res.error || "");
    assert.equal(run.perms?.size || 0, 0, "finalizeTurn 必须清空残留 run.perms");
    // 排空所有微任务与回调，确保挂起的 request_permission / elicitation 恢复后绝不把 run.aborted 置为 true
    await new Promise((r) => setTimeout(r, 50));
    assert.equal(run.aborted, false, "正常完工回合收口残留权限/提问卡绝不可污染 run.aborted = true");
    const resolved = emitted.filter((e) => e.type === "perm_resolved");
    assert.equal(resolved.length, 2, `应收口 2 张残留卡片，实际=${JSON.stringify(resolved)}`);
    assert.ok(resolved.every((e) => e.behavior === "cancel" && !e.interrupt), "回合完工清理不得标 interrupt:true");

    // 兼容核验：无参调用 cancelPerms()（用户中止/降权路径）仍保持 interrupt: true
    const runAbort = { id: "r-adv1-abort", aborted: false, ended: false };
    const abortEmitted = [];
    const askAbort = createAcpPermissionHandler({ run: runAbort, emit: (ev) => abortEmitted.push(ev), allowed: [], disallowed: [], port });
    const pendingP = askAbort({ tool: "Bash", rawName: "run_shell", kind: "execute", input: { command: "ls" }, hasAlways: false });
    assert.equal(runAbort.perms.size, 1);
    runAbort.cancelPerms();
    const dec = await pendingP;
    assert.deepEqual(dec, { behavior: "deny", interrupt: true });
    assert.ok(abortEmitted.some((e) => e.type === "perm_resolved" && e.behavior === "deny" && e.interrupt === true));
  } finally {
    closeAcpSession(sid, { immediate: true });
  }
});

test("Adversarial #2: 交互式 disallowedTools:['Edit'] 入池后处于 idleBurst -> 全局 setPermMode(acceptEdits) 与 current_mode_update 均不得提权", async () => {
  const prevSettingPerm = SETTINGS.permissionMode;
  const sid = `perm-adv2-${crypto.randomUUID()}`;
  const traceFile = path.join(tmpRoot, "adv2.jsonl");
  fs.writeFileSync(traceFile, "");
  const script = writeMockAcpScript("mock-adv2-disallowed.cjs", { sid, traceFile });

  try {
    // 交互式回合（非 unattended/sched、无 allowedTools），仅带 disallowedTools: ["Edit"]
    const r1 = await runAcpTurn({
      bin: process.execPath,
      args: [script],
      cwd: tmpRoot,
      env: { ...process.env },
      sessionId: sid,
      prompt: "interactive-disallowed-edit",
      permMode: "default",
      disallowedTools: ["Edit"],
      run: { id: "r-adv2", unattended: false, sched: null, bgList: [], bgTasks: 0 },
      keepAlive: true,
      emit: () => {},
    });
    assert.equal(r1.ok, true, r1.error || "");
    const entry = ACP_POOL.get(sid);
    assert.ok(entry, "回合应入池");
    assert.equal(entry.restrictedRun, false, "本用例为交互式回合（restrictedRun=false）");
    assert.equal(entry.restrictMode, true, "parkAcpEntryInPool 必须持久化 entry.restrictMode=true");
    assert.deepEqual(entry.disallowedTools, ["Edit"]);
    assert.equal(entry.appliedPermMode, "default");

    // 模拟进入 idleBurst 并触发全局提权 setPermMode("acceptEdits")
    entry.idleBurstActive = true;
    const beforeSetModes = readTrace(traceFile).filter((e) => e.type === "set_mode_recv");
    setPermMode("acceptEdits", { persist: false });
    await new Promise((r) => setTimeout(r, 40));

    const afterSetModes = readTrace(traceFile).filter((e) => e.type === "set_mode_recv");
    assert.equal(afterSetModes.length, beforeSetModes.length, "disallowedTools 条目在 idleBurst 中绝不可向服务端发 accept-edits");
    assert.equal(afterSetModes.some((e) => e.modeId === "accept-edits"), false, "服务端全程不得收到 accept-edits");
    assert.equal(entry.appliedPermMode, "default");
    assert.equal(entry.permMode, "default");

    // 同条目在 idleBurst 收到服务端推送的 current_mode_update("accept-edits")：必须拦阻并标 dirty
    const published = [];
    const ctrl = createAcpIdleBurstController({
      entry,
      sessionId: sid,
      mountEpoch: entry._poolEpoch,
      isEntryActive: () => true,
      publishEvent: (ev) => published.push(ev),
    });
    entry.permSyncDirty = false;
    if (entry.permSync) entry.permSync.dirty = false;
    ctrl.handleNotification("session/update", {
      sessionId: sid,
      update: { sessionUpdate: "current_mode_update", currentModeId: "accept-edits" },
    });
    assert.equal(entry.appliedPermMode, "default", "current_mode_update('accept-edits') 不得抬高交互式 disallowedTools 条目");
    assert.equal(entry.permMode, "default");
    assert.equal(entry.permSyncDirty, true);
    assert.equal(entry.permSync?.dirty, true);
    assert.equal(published.some((e) => e.type === "perm_mode"), false);
  } finally {
    SETTINGS.permissionMode = prevSettingPerm;
    closeAcpSession(sid, { immediate: true });
  }
});

test("Adversarial #3: 轮中降权/安全模式 set_mode('default') 跨 finalizeTurn 才拒绝 -> 立即销毁入池暖条目；安全模式轮内拒绝 -> 销毁客户端且不回退高权", async () => {
  // 3A: 轮中降权 set_mode('default') 在途跨越 finalizeTurn 入池后拒绝 -> fail-closed 立即销毁暖池条目
  const sidA = `perm-adv3a-${crypto.randomUUID()}`;
  const scriptA = path.join(tmpRoot, "mock-adv3a-cross-finalize.cjs");
  fs.writeFileSync(scriptA, `#!${process.execPath}
"use strict";
const readline = require("node:readline");
const SID = ${JSON.stringify(sidA)};
const send = (obj) => process.stdout.write(JSON.stringify(obj) + "\\n");
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  const raw = line.trim();
  if (!raw) return;
  const msg = JSON.parse(raw);
  if (msg.id === undefined) return;
  if (msg.method === "initialize") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { sessionCapabilities: { resume: {} } } } });
  }
  if (msg.method === "session/new" || msg.method === "session/resume") {
    return send({
      jsonrpc: "2.0",
      id: msg.id,
      result: {
        sessionId: SID,
        models: { currentModelId: "gemini-4-neon" },
        modes: { currentModeId: "accept-edits", availableModes: [{ id: "default" }, { id: "accept-edits" }] },
      },
    });
  }
  if (msg.method === "session/set_mode") {
    if (msg.params?.modeId === "default") {
      // 延迟 220ms 后拒绝，确保拒绝发生在 prompt 结束并入池之后
      setTimeout(() => send({ jsonrpc: "2.0", id: msg.id, error: { code: -32000, message: "downgrade rejected late" } }), 220);
      return;
    }
    return send({ jsonrpc: "2.0", id: msg.id, result: { ok: true } });
  }
  if (msg.method === "session/set_config_option") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { ok: true } });
  }
  if (msg.method === "session/prompt") {
    setTimeout(() => {
      send({
        jsonrpc: "2.0",
        method: "session/update",
        params: { sessionId: SID, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "done-before-reject" } } },
      });
      send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
    }, 80);
  }
});
`, { mode: 0o755 });

  try {
    let promptEnteredA;
    const promptEnteredAP = new Promise((r) => { promptEnteredA = r; });
    const runA = { id: "r-adv3a", permMode: "acceptEdits", bgList: [], bgTasks: 0 };
    const turnP = runAcpTurn({
      bin: process.execPath,
      args: [scriptA],
      cwd: tmpRoot,
      env: { ...process.env },
      sessionId: sidA,
      prompt: "midturn-downgrade-cross-park",
      permMode: "acceptEdits",
      run: runA,
      keepAlive: true,
      emit: (ev) => { if (ev?.type === "phase" && ev.phase === "wait") promptEnteredA(); },
    });
    // 确定性等待握手与 acceptEdits 同步完成并进入 prompt，随后发起轮中降权（不 await，让 RPC 跨 finalizeTurn 仍在途）
    await promptEnteredAP;
    await new Promise((r) => setTimeout(r, 15));
    const downP = runA.setMode?.("default");
    assert.ok(downP, "轮中应可发起 run.setMode('default')");

    const resA = await turnP;
    assert.equal(resA.ok, true, resA.error || "");
    const parkedBeforeReject = ACP_POOL.get(sidA);
    assert.ok(parkedBeforeReject, "prompt 先于慢降权结束时，条目先入池");
    const parkedClient = parkedBeforeReject.client;
    assert.ok(parkedBeforeReject.permSync?.inFlight, "入池当下慢降权 RPC 仍在途");

    // 等待在途降权 RPC 拒绝 -> 必须 fail-closed 立即驱逐并关闭暖池条目
    assert.equal(await downP, false);
    await waitPermSync(parkedBeforeReject.permSync);
    assert.equal(ACP_POOL.has(sidA), false, "跨 finalizeTurn 降权拒绝后必须立即从 ACP_POOL 驱逐暖条目");
    assert.equal(parkedClient.closed, true, "降权失败后暖池客户端必须已关闭，绝不可停留在 accept-edits");
  } finally {
    closeAcpSession(sidA, { immediate: true });
  }

  // 3B: 安全模式开启且未 finalizeTurn 时降权 set_mode('default') 拒绝 -> 销毁客户端且绝不回退回 acceptEdits
  const sidB = `perm-adv3b-${crypto.randomUUID()}`;
  const scriptB = path.join(tmpRoot, "mock-adv3b-safemode-midturn.cjs");
  fs.writeFileSync(scriptB, `#!${process.execPath}
"use strict";
const readline = require("node:readline");
const SID = ${JSON.stringify(sidB)};
const send = (obj) => process.stdout.write(JSON.stringify(obj) + "\\n");
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  const raw = line.trim();
  if (!raw) return;
  const msg = JSON.parse(raw);
  if (msg.id === undefined) return;
  if (msg.method === "initialize") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { sessionCapabilities: { resume: {} } } } });
  }
  if (msg.method === "session/new" || msg.method === "session/resume") {
    return send({
      jsonrpc: "2.0",
      id: msg.id,
      result: {
        sessionId: SID,
        models: { currentModelId: "gemini-4-neon" },
        modes: { currentModeId: "accept-edits", availableModes: [{ id: "default" }, { id: "accept-edits" }] },
      },
    });
  }
  if (msg.method === "session/set_mode") {
    if (msg.params?.modeId === "default") {
      return send({ jsonrpc: "2.0", id: msg.id, error: { code: -32000, message: "refused safe downgrade" } });
    }
    return send({ jsonrpc: "2.0", id: msg.id, result: { ok: true } });
  }
  if (msg.method === "session/set_config_option") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { ok: true } });
  }
  if (msg.method === "session/prompt") {
    // 保持 prompt 挂起，等待安全模式降权拒绝摧毁客户端
  }
});
`, { mode: 0o755 });

  const emittedB = [];
  const runB = { id: "r-adv3b", permMode: "acceptEdits", bgList: [], bgTasks: 0 };
  try {
    let promptEnteredB;
    const promptEnteredBP = new Promise((r) => { promptEnteredB = r; });
    toggleSafeMode(false);
    const turnB = runAcpTurn({
      bin: process.execPath,
      args: [scriptB],
      cwd: tmpRoot,
      env: { ...process.env },
      sessionId: sidB,
      prompt: "safemode-midturn-reject",
      permMode: "acceptEdits",
      run: runB,
      keepAlive: true,
      emit: (ev) => {
        emittedB.push(ev);
        if (ev?.type === "phase" && ev.phase === "wait") promptEnteredB();
      },
    });
    await promptEnteredBP;
    await new Promise((r) => setTimeout(r, 15));
    toggleSafeMode(true);
    const downB = await runB.setMode?.("default");
    assert.equal(downB, false);
    const resB = await turnB;
    assert.equal(resB.ok, false, "安全模式轮中降权被拒必须立刻销毁客户端终止本轮");
    assert.equal(ACP_POOL.has(sidB), false, "安全模式降权失败绝不可入池");
    assert.equal(runB.permMode, "default", "安全模式降权失败绝不可把 run.permMode 回退成 acceptEdits");
    assert.equal(
      emittedB.some((e) => e.type === "perm_mode" && e.mode === "acceptEdits"),
      false,
      "安全模式降权失败绝不可广播 perm_mode: acceptEdits",
    );
  } finally {
    toggleSafeMode(false);
    closeAcpSession(sidB, { immediate: true });
  }
});

test("Minor #1 & #2 回归: handshake 中止与并发覆盖复核 + 非 idleBurst 切回提权不误杀 + 项目级 bypassPermissions 自动压缩保留", async () => {
  // 1. negotiateAcpSessionConfig: waitPendingPermSync 后被中止直接抛 aborted，绝不再发 applyMode
  let applyCalls = 0;
  let aborted = false;
  await assert.rejects(
    () => negotiateAcpSessionConfig({
      client: { request: async () => ({}) },
      sessionId: "s-abort-wait",
      reused: true,
      wantServerMode: "default",
      waitPendingPermSync: async () => { aborted = true; },
      getEffectivePermMode: () => "acceptEdits",
      isPermSyncDirty: () => true,
      restrictMode: true,
      isAborted: () => aborted,
      applyMode: async () => { applyCalls++; return true; },
    }),
    /aborted/,
  );
  assert.equal(applyCalls, 0, "waitPendingPermSync 期间已中止不得继续调用 applyMode");

  // 2. negotiateAcpSessionConfig: applyMode 因并发同目标调用递增 seq 返回 false，等待排空并复核实态一致后不得误报 fail-closed
  const ps = createPermSync("acceptEdits", true);
  let resolveConcurrent;
  const concurrentRpcP = new Promise((r) => { resolveConcurrent = r; });
  let restrictFailCalls = 0;
  const negP = negotiateAcpSessionConfig({
    client: { request: async () => ({}) },
    sessionId: "s-superseded",
    reused: true,
    wantServerMode: "default",
    waitPendingPermSync: () => waitPermSync(ps),
    getEffectivePermMode: () => ps.appliedMode,
    isPermSyncDirty: () => ps.dirty,
    restrictMode: true,
    onRestrictModeFail: () => { restrictFailCalls++; },
    applyMode: (mode) => {
      // 先发出本次 RPC，紧接着同一事件循环内再叠发一次同目标并发调用覆盖 seq
      const p1 = dispatchPermSync({ ps, targetMode: mode, sendRpc: async () => ({ ok: true }) });
      dispatchPermSync({ ps, targetMode: mode, sendRpc: () => concurrentRpcP });
      return p1;
    },
  });
  await new Promise((r) => setTimeout(r, 15));
  resolveConcurrent({ ok: true });
  await negP;
  assert.equal(restrictFailCalls, 0, "并发同目标覆盖完成后实态已为 default 且非 dirty，不得误触发 fail-closed");
  assert.equal(ps.appliedMode, "default");
  assert.equal(ps.dirty, false);

  // 3. acp-pool.mjs: 非 idleBurst 停泊条目慢降权在途时切回 acceptEdits -> 递增 seq + dirty=true，旧降权拒绝绝不销毁暖池条目
  const sidParked = `perm-minor-parked-${crypto.randomUUID()}`;
  let rejectSlowDown;
  const parkedEntry = {
    sessionId: sidParked,
    key: "k-minor-parked",
    busy: false,
    idleBurstActive: false,
    idleRun: null,
    permMode: "acceptEdits",
    appliedPermMode: "acceptEdits",
    permSyncDirty: false,
    modes: { availableModes: [{ id: "default" }, { id: "accept-edits" }] },
    client: {
      closed: false,
      close() { this.closed = true; },
      notify() {},
      request(_method, params) {
        if (params.modeId === "default") return new Promise((_, reject) => { rejectSlowDown = reject; });
        return Promise.resolve({ ok: true });
      },
    },
  };
  ACP_POOL.set(sidParked, parkedEntry);
  try {
    setAcpPoolPermMode("default");
    assert.ok(parkedEntry.permSync?.inFlight);
    const seqAfterDown = parkedEntry.permSync.seq;
    // 非 idleBurst 状态下切回 acceptEdits：应递增 seq 并置 dirty=true
    setAcpPoolPermMode("acceptEdits");
    assert.equal(parkedEntry.permSync.seq, seqAfterDown + 1);
    assert.equal(parkedEntry.permSync.dirty, true);
    assert.equal(parkedEntry.permSyncDirty, true);
    rejectSlowDown(new Error("stale downgrade reject"));
    await waitPermSync(parkedEntry.permSync);
    assert.equal(ACP_POOL.get(sidParked), parkedEntry, "过期降权拒绝绝不可误杀已切回高权的非 idleBurst 暖条目");
    assert.equal(parkedEntry.client.closed, false);
  } finally {
    ACP_POOL.delete(sidParked);
  }

  // 4. run-settle.mjs: 安全模式关闭时保留项目级 bypassPermissions 覆盖，安全模式开启时一律夹紧回 default
  const runSettleCase = async (safeOn) => {
    const enqueued = [];
    toggleSafeMode(safeOn);
    try {
      await settleAcpTurn({
        run: { id: `r-proj-bypass-${safeOn}`, sessionId: `s-proj-bypass-${safeOn}`, permMode: "bypassPermissions", cwd: tmpRoot },
        item: { message: "hi", permissionMode: "bypassPermissions", projectId: "proj-1" },
        acpRes: { ok: true, sessionId: `s-proj-bypass-${safeOn}`, resultText: "done", usage: { context_tokens: 95000, context_window: 100000 } },
        P: { id: "antigravity", group: "agy", protocol: "native" },
        model: "gemini-4-neon",
        effort: "",
        cwd: tmpRoot,
        permMode: "bypassPermissions",
        message: "hi",
        isSlashCmd: false,
        hasIntegNote: false,
        tBoot: Date.now() - 10,
        hadAcpSid: true,
        sfile: () => null,
        settleTurnUsage: async () => true,
        noteAcpInit: () => {},
        emit: () => {},
        autoTitle: () => {},
        port: {
          runTag: () => "[r-proj]",
          clearInterrupted: () => {},
          endRun: (r) => { r.ended = true; return true; },
          idleArm: () => {},
          enqueue: (q) => enqueued.push(q),
        },
        deps: {
          sealSessionAsync: async () => {},
          feedAcpWindow: () => false,
          releaseAcpIdleGate: () => {},
          currentModelInfo: () => ({ context_window: 100000 }),
          acpAutoCompactLine: () => 80000,
          shouldPromptCompact: () => ({ shouldCompact: true, ratio: 0.95, threshold: 0.8 }),
          settings: { permissionMode: "default" },
        },
      });
    } finally {
      toggleSafeMode(false);
    }
    return enqueued[0]?.permissionMode;
  };
  assert.equal(await runSettleCase(false), "bypassPermissions", "安全模式关闭时自动压缩必须保留项目级 bypassPermissions");
  assert.equal(await runSettleCase(true), "default", "安全模式开启时自动压缩必须夹紧至 default");
});

test("P0-01-R: 握手阻塞于 set_config_option 期间 POST /api/safe-mode 开启安全模式 -> 暖复用/冷启与后续插话均严守 default 不得回升 accept-edits", async () => {
  const postSafeMode = async (on) => {
    const raw = Buffer.from(JSON.stringify({ on }), "utf8");
    const listeners = {};
    let delivered = false;
    const deliver = () => {
      if (delivered) return;
      delivered = true;
      queueMicrotask(() => {
        for (const fn of listeners.data || []) fn(raw);
        for (const fn of listeners.end || []) fn();
      });
    };
    const req = {
      method: "POST",
      url: "/api/safe-mode",
      headers: { "content-type": "application/json", "content-length": String(raw.length) },
      on(ev, fn) { (listeners[ev] ||= []).push(fn); if (ev === "end") deliver(); return req; },
      async *[Symbol.asyncIterator]() { yield raw; },
      destroy() {},
    };
    let statusCode = 0;
    let bodyText = "";
    const res = {
      writeHead(code) { statusCode = code; return res; },
      end(chunk = "") { bodyText += String(chunk); },
    };
    await routeClaude(req, res, new URL("http://127.0.0.1/api/safe-mode"), "/api/safe-mode");
    return { statusCode, body: bodyText ? JSON.parse(bodyText) : null };
  };

  const waitUntil = async (pred, label, timeoutMs = 4000) => {
    const end = Date.now() + timeoutMs;
    while (Date.now() < end) {
      if (pred()) return;
      await new Promise((r) => setTimeout(r, 15));
    }
    throw new Error(`timeout waiting for ${label}`);
  };

  const writeHandshakeBlockMock = (name, { sid, traceFile, releaseConfigFile, releasePromptFile = "" }) => {
    const file = path.join(tmpRoot, name);
    const src = `#!${process.execPath}
"use strict";
const fs = require("node:fs");
const readline = require("node:readline");
const SID = ${JSON.stringify(sid)};
const TRACE = ${JSON.stringify(traceFile)};
const RELEASE_CFG = ${JSON.stringify(releaseConfigFile)};
const RELEASE_PROMPT = ${JSON.stringify(releasePromptFile)};
const trace = (rec) => fs.appendFileSync(TRACE, JSON.stringify(rec) + "\\n");
const send = (obj) => process.stdout.write(JSON.stringify(obj) + "\\n");
let currentMode = "default";
let promptCount = 0;
const waitFile = (p, cb) => {
  if (!p || fs.existsSync(p)) return cb();
  const iv = setInterval(() => {
    if (fs.existsSync(p)) { clearInterval(iv); cb(); }
  }, 15);
};
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  const raw = line.trim();
  if (!raw) return;
  const msg = JSON.parse(raw);
  if (msg.id === undefined) return;
  if (msg.method === "initialize") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { sessionCapabilities: { resume: {} } } } });
  }
  if (msg.method === "session/new" || msg.method === "session/resume") {
    return send({
      jsonrpc: "2.0",
      id: msg.id,
      result: {
        sessionId: SID,
        models: { currentModelId: "gemini-4-neon" },
        modes: { currentModeId: currentMode, availableModes: [{ id: "default" }, { id: "accept-edits" }, { id: "plan" }] },
        configOptions: [{ id: "thought_level", options: [{ value: "low" }, { value: "high" }] }],
      },
    });
  }
  if (msg.method === "session/set_mode") {
    const modeId = String(msg.params?.modeId || "");
    trace({ type: "set_mode_recv", modeId });
    currentMode = modeId;
    trace({ type: "set_mode_ok", modeId, currentMode });
    return send({ jsonrpc: "2.0", id: msg.id, result: { ok: true } });
  }
  if (msg.method === "session/set_config_option") {
    trace({ type: "config_option_recv", configId: msg.params?.configId, value: msg.params?.value });
    return waitFile(RELEASE_CFG, () => {
      trace({ type: "config_option_ok", configId: msg.params?.configId, value: msg.params?.value, currentMode });
      send({ jsonrpc: "2.0", id: msg.id, result: { configOptions: [{ id: "thought_level", options: [{ value: "low" }, { value: "high" }] }] } });
    });
  }
  if (msg.method === "session/prompt") {
    promptCount++;
    const n = promptCount;
    const text = (msg.params?.prompt || []).map((b) => b.text || "").join("");
    trace({ type: "prompt", n, text, serverMode: currentMode });
    const finishPrompt = () => {
      send({
        jsonrpc: "2.0",
        method: "session/update",
        params: { sessionId: SID, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "ok-" + n + "@" + currentMode } } },
      });
      send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
    };
    if (RELEASE_PROMPT && n === 2) return waitFile(RELEASE_PROMPT, finishPrompt);
    return finishPrompt();
  }
});
`;
    fs.writeFileSync(file, src, { mode: 0o755 });
    return file;
  };

  // A. 暖复用：Turn 1 以 acceptEdits 入池 -> Turn 2 切思考强度阻塞于 set_config_option -> POST /api/safe-mode 开启安全模式 -> 主 prompt 与插话均为 default
  const sidWarm = `perm-p001r-warm-${crypto.randomUUID()}`;
  const traceWarm = path.join(tmpRoot, "p001r-warm.jsonl");
  const releaseCfgWarm = path.join(tmpRoot, "p001r-warm-cfg.rel");
  const releasePromptWarm = path.join(tmpRoot, "p001r-warm-prompt.rel");
  fs.writeFileSync(traceWarm, "");
  const scriptWarm = writeHandshakeBlockMock("mock-p001r-warm.cjs", {
    sid: sidWarm,
    traceFile: traceWarm,
    releaseConfigFile: releaseCfgWarm,
    releasePromptFile: releasePromptWarm,
  });

  const runW2 = { id: "r-p001r-w2", sessionId: sidWarm, cwd: tmpRoot, permMode: "acceptEdits", bgList: [], bgTasks: 0, log: [] };
  try {
    toggleSafeMode(false);
    const r1 = await runAcpTurn({
      bin: process.execPath,
      args: [scriptWarm],
      cwd: tmpRoot,
      env: { ...process.env },
      sessionId: sidWarm,
      prompt: "turn-1-accept-edits",
      permMode: "acceptEdits",
      run: { id: "r-p001r-w1", sessionId: sidWarm, permMode: "acceptEdits", bgList: [], bgTasks: 0 },
      keepAlive: true,
      emit: () => {},
    });
    assert.equal(r1.ok, true, r1.error || "");
    assert.equal(ACP_POOL.get(sidWarm)?.appliedPermMode, "acceptEdits");

    RUNS.set(runW2.id, runW2);
    const turn2P = runAcpTurn({
      bin: process.execPath,
      args: [scriptWarm],
      cwd: tmpRoot,
      env: { ...process.env },
      sessionId: sidWarm,
      prompt: "turn-2-after-safemode",
      effort: "high",
      permMode: "acceptEdits",
      run: runW2,
      keepAlive: true,
      emit: () => {},
    });

    await waitUntil(() => readTrace(traceWarm).some((e) => e.type === "config_option_recv"), "warm set_config_option recv");
    const smRes = await postSafeMode(true);
    assert.equal(smRes.statusCode, 200);
    assert.equal(safeMode(), true);
    assert.equal(runW2.permMode, "default");

    await waitUntil(() => {
      const evs = readTrace(traceWarm);
      const cfgIdx = evs.findIndex((e) => e.type === "config_option_recv");
      return cfgIdx >= 0 && evs.slice(cfgIdx + 1).some((e) => e.type === "set_mode_ok" && e.modeId === "default");
    }, "warm server set_mode(default) ack");

    fs.writeFileSync(releaseCfgWarm, "1");
    await waitUntil(() => readTrace(traceWarm).some((e) => e.type === "prompt" && e.n === 2), "warm turn-2 prompt");

    assert.equal(typeof runW2.inject, "function", "Turn 2 应暴露 run.inject");
    const injected = runW2.inject({ message: "follow-up-inject-under-safemode", cid: "inj-p001r" });
    assert.equal(injected, true, "安全模式确认降权后后续插话应正常进入队列并执行");
    fs.writeFileSync(releasePromptWarm, "1");

    const r2 = await turn2P;
    assert.equal(r2.ok, true, r2.error || "");
    assert.equal(r2.reused, true);

    const evsWarm = readTrace(traceWarm);
    const cfgIdx = evsWarm.findIndex((e) => e.type === "config_option_recv");
    const postCfgSetModes = evsWarm.slice(cfgIdx + 1).filter((e) => e.type === "set_mode_recv");
    assert.equal(
      postCfgSetModes.some((e) => e.modeId === "accept-edits"),
      false,
      `安全模式开启后绝不可重新下发 accept-edits，实际=${JSON.stringify(postCfgSetModes)}`,
    );
    const p2 = evsWarm.find((e) => e.type === "prompt" && e.n === 2);
    const p3 = evsWarm.find((e) => e.type === "prompt" && e.n === 3);
    assert.equal(p2?.serverMode, "default", "Turn 2 主 prompt 必须在 default 模式下执行");
    assert.equal(p3?.serverMode, "default", "Turn 2 后续插话必须在 default 模式下执行");
    assert.equal(p3?.text, "follow-up-inject-under-safemode");
    assert.equal(ACP_POOL.get(sidWarm)?.appliedPermMode, "default");
  } finally {
    RUNS.delete(runW2.id);
    await postSafeMode(false);
    closeAcpSession(sidWarm, { immediate: true });
  }

  // B. 冷启动：首次会话切思考强度阻塞于 set_config_option -> POST /api/safe-mode 开启安全模式 -> 全程不发 accept-edits，prompt 以 default 执行
  const sidCold = `perm-p001r-cold-${crypto.randomUUID()}`;
  const traceCold = path.join(tmpRoot, "p001r-cold.jsonl");
  const releaseCfgCold = path.join(tmpRoot, "p001r-cold-cfg.rel");
  fs.writeFileSync(traceCold, "");
  const scriptCold = writeHandshakeBlockMock("mock-p001r-cold.cjs", {
    sid: sidCold,
    traceFile: traceCold,
    releaseConfigFile: releaseCfgCold,
  });

  const runCold = { id: "r-p001r-cold", sessionId: sidCold, cwd: tmpRoot, permMode: "acceptEdits", bgList: [], bgTasks: 0, log: [] };
  try {
    toggleSafeMode(false);
    RUNS.set(runCold.id, runCold);
    const coldP = runAcpTurn({
      bin: process.execPath,
      args: [scriptCold],
      cwd: tmpRoot,
      env: { ...process.env },
      sessionId: sidCold,
      prompt: "cold-turn-after-safemode",
      effort: "high",
      permMode: "acceptEdits",
      run: runCold,
      keepAlive: true,
      emit: () => {},
    });

    await waitUntil(() => readTrace(traceCold).some((e) => e.type === "config_option_recv"), "cold set_config_option recv");
    const smCold = await postSafeMode(true);
    assert.equal(smCold.statusCode, 200);
    await waitUntil(() => readTrace(traceCold).some((e) => e.type === "set_mode_ok" && e.modeId === "default"), "cold server set_mode(default) ack");
    fs.writeFileSync(releaseCfgCold, "1");

    const rCold = await coldP;
    assert.equal(rCold.ok, true, rCold.error || "");
    assert.equal(rCold.reused, false);
    const evsCold = readTrace(traceCold);
    assert.equal(
      evsCold.some((e) => e.type === "set_mode_recv" && e.modeId === "accept-edits"),
      false,
      `冷启握手期间开启安全模式绝不可下发 accept-edits，实际=${JSON.stringify(evsCold)}`,
    );
    assert.equal(evsCold.find((e) => e.type === "prompt")?.serverMode, "default");
  } finally {
    RUNS.delete(runCold.id);
    await postSafeMode(false);
    closeAcpSession(sidCold, { immediate: true });
  }

  // C. negotiateAcpSessionConfig 边界：applyMode 途中切安全模式二次收敛 + usedLoad 排空期间切安全模式兜底收紧与拒权 fail-closed
  let liveTarget = "acceptEdits";
  let liveApplied = "default";
  let safeOn = false;
  const appliedSeq = [];
  await negotiateAcpSessionConfig({
    client: { request: async () => ({}) },
    sessionId: "s-p001r-mid-apply",
    reused: true,
    wantServerMode: "acceptEdits",
    getWantServerMode: () => liveTarget,
    getEffectivePermMode: () => liveApplied,
    isPermSyncDirty: () => false,
    isSafeMode: () => safeOn,
    applyMode: async (mode) => {
      appliedSeq.push(mode);
      liveApplied = mode;
      if (mode === "acceptEdits") {
        // 模拟 applyMode("acceptEdits") 刚落定瞬间开启安全模式
        safeOn = true;
        liveTarget = "default";
      }
      return true;
    },
  });
  assert.deepEqual(appliedSeq, ["acceptEdits", "default"], "applyMode 期间目标收紧时必须二次收敛到 default");
  assert.equal(liveApplied, "default");

  // usedLoad 排空期间开启安全模式 -> 排空结束后立刻补发 default，拒绝时 fail-closed
  let loadSafeOn = false;
  let loadApplied = "acceptEdits";
  let loadFailClosed = 0;
  await assert.rejects(
    () => negotiateAcpSessionConfig({
      client: { request: async () => ({}) },
      sessionId: "s-p001r-load-drain",
      reused: true,
      usedLoad: true,
      wantServerMode: "acceptEdits",
      getWantServerMode: () => (loadSafeOn ? "default" : "acceptEdits"),
      getEffectivePermMode: () => loadApplied,
      isPermSyncDirty: () => false,
      isSafeMode: () => loadSafeOn,
      onRestrictModeFail: () => { loadFailClosed++; },
      applyMode: async (mode) => {
        if (mode === "default") return false;
        loadApplied = mode;
        return true;
      },
      sleep: async () => { loadSafeOn = true; },
      now: (() => { let t = 0; return () => (t += 100); })(),
    }),
    /failed to enforce safe-mode server permission mode/,
  );
  assert.equal(loadFailClosed, 1, "usedLoad 排空期间开启安全模式且降权失败必须 fail-closed");
});
