// R-56 回归：run-prepare.mjs 与 run-permissions.mjs 准备任意点停止、身份复查、本地命令短路与单次退回/结算
import "../gw/config.mjs";
import { test, afterEach } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { CFG, PATHS } from "../gw/config.mjs";
import { RUNS } from "../gw/runs.mjs";
import {
  INTERRUPTED,
  QUEUE,
  abortRun,
  endRun,
  holdLane,
  permView,
  publishState,
  registerRunSlot,
  runTag,
  saveRunMark,
  setInterrupted,
  setPermMode,
} from "../gw/queue.mjs";
import { onPublish } from "../gw/bus.mjs";
import { startRun } from "../gw/run.mjs";
import { buildRunRecord } from "../gw/run-intent.mjs";
import { askCard, createAcpPermissionHandler, guardKey } from "../gw/run-permissions.mjs";
import { createNotesRestorer, isRunStillActive, prepareRun } from "../gw/run-prepare.mjs";
import { putPathNote, takePathNote } from "../gw/pathnote.mjs";
import { ucPutNote, ucTakeNote } from "../gw/userconf.mjs";
import { agentsDir, putAgentNote, takeAgentNote } from "../gw/agents.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const makePort = (overrides = {}) => ({
  holdLane,
  getInterrupted: () => INTERRUPTED,
  setInterrupted,
  publishState,
  runTag,
  permView,
  setPermMode,
  abortRun,
  saveRunMark,
  ensureUcHook: () => {},
  ...overrides,
});

function deferred() {
  let resolve, reject;
  const promise = new Promise((res, rej) => { resolve = res; reject = rej; });
  return { promise, resolve, reject };
}

afterEach(() => {
  QUEUE.length = 0;
  for (const r of [...RUNS.values()]) endRun(r, { durationMs: 0 });
  RUNS.clear();
  setInterrupted([]);
});

test("R-56.1: 本地命令在 startRun 准备流水线之前短路，缺失 agy 也不阻塞", async () => {
  const prevAgy = PATHS.agy;
  const events = [];
  const off = onPublish((e) => events.push(e));
  PATHS.agy = path.join(CFG.home, "non-existent-agy-r56");
  try {
    await startRun({ id: "r56-local-cmd", message: "/model", cwd: CFG.workspace });
    const endEv = events.find((e) => e.type === "run_end" && e.runId === "r56-local-cmd");
    assert.ok(endEv, "本地命令应立即正常收口");
    assert.equal(endEv.localCommand, "model");
    assert.equal(endEv.failed, undefined);
    assert.equal(RUNS.has("r56-local-cmd"), false);
  } finally {
    off();
    PATHS.agy = prevAgy;
  }
});

test("R-56.2: prepareRun 在 8 个异步等待点的任意一点停止或身份替换后立即中止且零后续副作用", async () => {
  const cwd = fs.mkdtempSync(path.join(CFG.workspace, "r56-prep-"));
  const fakeBin = path.join(cwd, "fake-agy");
  fs.writeFileSync(fakeBin, "#!/bin/sh\n", { mode: 0o755 });

  const awaitStages = [
    "claudeSeal",
    "ucCard",
    "projectTrust",
    "fetchModels",
    "devStatus",
    "checkSession",
    "openAiIngress",
    "turnInput",
  ];

  try {
    for (const stopMode of ["abort", "replaceIdentity"]) {
      for (const targetStage of awaitStages) {
        const calls = [];
        const events = [];
        const saveMarkCalls = [];
        const trustCalls = [];
        const ucKeepCalls = [];
        const isOpenAiStage = targetStage === "openAiIngress";
        const P = isOpenAiStage
          ? { id: "openai-test", label: "OpenAI Test", login: false, protocol: "openai", authStyle: "gemini-api-key", defaultModel: "gpt-4o" }
          : { id: "antigravity", label: "Antigravity", login: true, nativeModels: true, defaultModel: "gemini-3.8-flash" };

        const runId = `r56-${stopMode}-${targetStage}`;
        const item = { id: runId, message: "hello prepare", cwd, sessionId: "r56-sid-1", permissionMode: "default" };
        const run = buildRunRecord(item, { sessionId: item.sessionId, providerId: P.id, startedAt: Date.now() });
        run.setMode = (m) => { run.permMode = m; return true; };
        registerRunSlot(run, item);

        const triggerStop = () => {
          if (stopMode === "abort") {
            abortRun(run, { userStopped: true });
          } else {
            // 模拟同 id 槽位被新对象替换，旧 await 恢复必须感知身份失配
            RUNS.set(run.id, { id: run.id, text: "replacement", startedAt: Date.now(), lane: run.lane, log: [] });
          }
        };

        const gate = deferred();
        const deps = {
          cliBin: fakeBin,
          existsSync: () => true,
          claudeSeal: async () => {
            calls.push("claudeSeal");
            if (targetStage === "claudeSeal") {
              triggerStop();
              await gate.promise;
            }
            return { ok: true };
          },
          ucPending: () => (targetStage === "ucCard" ? { first: false, rels: ["CLAUDE.md"], changes: [{ path: "CLAUDE.md" }], ticket: "t1" } : null),
          leftoverProcs: () => [],
          askCard: async () => {
            calls.push("ucCard");
            if (targetStage === "ucCard") {
              triggerStop();
              await gate.promise;
            }
            return true;
          },
          ucKeep: (...args) => { ucKeepCalls.push(args); return []; },
          ucBeforeRun: () => [],
          projectRisks: () => (targetStage === "projectTrust" ? { fp: "fp-1", risks: [{ kind: "hook" }] } : null),
          projectTrusted: () => false,
          askProjectTrust: async () => {
            calls.push("projectTrust");
            if (targetStage === "projectTrust") {
              triggerStop();
              await gate.promise;
            }
            return true;
          },
          trustProject: (...args) => { trustCalls.push(args); },
          fetchModels: async () => {
            calls.push("fetchModels");
            if (targetStage === "fetchModels") {
              triggerStop();
              await gate.promise;
            }
            return [];
          },
          deviceMcpAcpServer: () => ({ name: "device", command: "node", args: [] }),
          privCall: async () => {
            calls.push("devStatus");
            if (targetStage === "devStatus") {
              triggerStop();
              await gate.promise;
            }
            return { on: false };
          },
          checkSessionAsync: async () => {
            calls.push("checkSession");
            if (targetStage === "checkSession") {
              triggerStop();
              await gate.promise;
            }
            return { flag: null, anchor: { size: 10, hash: "abc" } };
          },
          ensureOpenAiIngress: async () => {
            calls.push("openAiIngress");
            if (targetStage === "openAiIngress") {
              triggerStop();
              await gate.promise;
            }
            return { key: "bridge-key" };
          },
          prepareAcpTurnInput: async () => {
            calls.push("turnInput");
            const back = { tamper: [], path: "path-reminder-r56", uc: "", agent: [] };
            if (targetStage === "turnInput") {
              triggerStop();
              await gate.promise;
            }
            return {
              displayMsg: "hello prepare",
              acpPrompt: "hello prepare",
              isSlashCmd: false,
              hasIntegNote: false,
              images: [],
              media: [],
              back,
            };
          },
          sealStillValid: () => {
            calls.push("sealStillValid");
            return true;
          },
        };

        const prepPromise = prepareRun({
          item,
          run,
          sid0: item.sessionId,
          pdef0: {},
          P,
          KEY: isOpenAiStage ? "sk-openai-r56" : "",
          emit: (e) => events.push(e),
          sfile: () => null,
          cwdOfItem: () => cwd,
          projectDefaultsForCwd: () => ({}),
          issuePrivToken: () => "",
          acpAutoCompactLine: () => 0,
          port: makePort({
            saveRunMark: () => { saveMarkCalls.push(1); return true; },
          }),
          deps,
        });

        gate.resolve();
        const res = await prepPromise;

        assert.equal(res.status, "stopped", `${stopMode}@${targetStage} 必须返回 stopped，实际 ${JSON.stringify(res)}`);
        assert.equal(calls.at(-1), targetStage, `${stopMode}@${targetStage} 停止后不得再进入后续阶段：${JSON.stringify(calls)}`);
        assert.equal(calls.includes("sealStillValid"), false, `${stopMode}@${targetStage} 不得走到最终启动核验`);
        assert.equal(trustCalls.length, 0, `${stopMode}@${targetStage} 停止后不得写入 trustProject`);
        assert.equal(ucKeepCalls.length, 0, `${stopMode}@${targetStage} 停止后不得执行 ucKeep`);
        if (targetStage === "checkSession") {
          assert.equal(saveMarkCalls.length, 0, `${stopMode}@checkSession 停止后不得写 sealBase/saveRunMark`);
          assert.equal(run.sealBase, undefined);
        }
        if (targetStage === "turnInput") {
          // 一次性提醒应被退回，且再调一次不会重复退回
          assert.equal(takePathNote(item.sessionId), "path-reminder-r56");
          assert.equal(takePathNote(item.sessionId), "");
        }
        assert.equal(isRunStillActive(run), false);
        RUNS.delete(run.id);
      }
    }
  } finally {
    fs.rmSync(cwd, { recursive: true, force: true });
  }
});

test("R-56.3: 一次性提醒只退一次（重复调用与捕获旧引用均幂等）", () => {
  const sid = "r56-notes-once";
  const cwd = fs.mkdtempSync(path.join(CFG.workspace, "r56-notes-"));
  fs.mkdirSync(agentsDir(cwd, sid), { recursive: true });
  try {
    const run = { id: "r56-notes-run", sessionId: sid, cwd };
    const batch = { tamper: [], path: "once-path-note", uc: "once-uc-note", agent: ["once-agent-note"] };
    const list = [batch];
    const { giveNotesBack } = createNotesRestorer(run, list);

    // 首次退回生效
    assert.equal(giveNotesBack(), true);
    assert.equal(run.giveNotesBack, null);
    assert.equal(takePathNote(sid), "once-path-note");
    assert.equal(ucTakeNote(), "once-uc-note");
    assert.match(takeAgentNote(cwd, sid), /once-agent-note/);

    // 通过捕获的函数引用再次调用不得第二次写回
    assert.equal(giveNotesBack(), false);
    assert.equal(takePathNote(sid), "");
    assert.equal(ucTakeNote(), "");
    assert.equal(takeAgentNote(cwd, sid), "");

    // 清理可能残留
    putPathNote(sid, "");
    ucPutNote("");
    putAgentNote(cwd, sid, "");
  } finally {
    fs.rmSync(cwd, { recursive: true, force: true });
  }
});

test("R-56.4: prepareRun 期间权限模式收紧在启动前生效", async () => {
  const cwd = fs.mkdtempSync(path.join(CFG.workspace, "r56-perm-sync-"));
  const fakeBin = path.join(cwd, "fake-agy");
  fs.writeFileSync(fakeBin, "#!/bin/sh\n", { mode: 0o755 });
  try {
    const P = { id: "antigravity", label: "Antigravity", login: true, nativeModels: true, defaultModel: "gemini-3.8-flash" };
    const item = { id: "r56-perm-tighten", message: "hello", cwd, permissionMode: "acceptEdits" };
    const run = buildRunRecord(item, { sessionId: null, providerId: P.id, startedAt: Date.now() });
    run.setMode = (m) => { run.permMode = m; return true; };
    registerRunSlot(run, item);

    const res = await prepareRun({
      item,
      run,
      sid0: null,
      pdef0: {},
      P,
      KEY: "",
      emit: () => {},
      sfile: () => null,
      cwdOfItem: () => cwd,
      projectDefaultsForCwd: () => ({}),
      issuePrivToken: () => "",
      acpAutoCompactLine: () => 0,
      port: makePort(),
      deps: {
        cliBin: fakeBin,
        existsSync: () => true,
        claudeSeal: async () => {
          // 模拟用户在准备异步等待期间收紧权限模式
          run.setMode("plan");
          return { ok: true };
        },
        ucPending: () => null,
        leftoverProcs: () => [],
        ucBeforeRun: () => [],
        projectRisks: () => null,
        fetchModels: async () => [],
        deviceMcpAcpServer: () => null,
        checkSessionAsync: async () => ({ flag: null, anchor: null }),
        prepareAcpTurnInput: async () => ({
          displayMsg: "hello", acpPrompt: "hello", isSlashCmd: false, hasIntegNote: false, images: [], media: [], back: null,
        }),
        sealStillValid: () => true,
      },
    });
    assert.equal(res.status, "ready");
    assert.equal(res.data.permMode, "plan", "起进程前收紧的权限模式必须刷新生效");
    assert.equal(run.permMode, "plan");
  } finally {
    fs.rmSync(cwd, { recursive: true, force: true });
  }
});

test("R-56.5: askCard 与 createAcpPermissionHandler 单次结算、防重放与拒绝不支持的提问答案", async () => {
  assert.equal(guardKey({ tool: "Bash", guard: { cat: "device:tap", what: "x" } }), "Bash\0device:tap\0x");
  assert.equal(guardKey({ tool: "Write", guard: { cat: "secret", what: ".env" } }), "Write\0secret\0.env");

  // 1) 已停止的轮次不会挂起 askCard 或 askPermission
  const abortedRun = { id: "r56-dead", aborted: true, ended: false };
  assert.equal(await askCard(abortedRun, () => {}, { key: "uc", tool: "UserConfig", input: {}, guard: { cat: "userconf", what: "~/.claude" }, what: "x", yes: "y", no: "n" }, makePort()), null);
  const deadHandler = createAcpPermissionHandler({ run: abortedRun, emit: () => {}, allowed: [], disallowed: [], port: makePort() });
  assert.deepEqual(await deadHandler({ tool: "Bash", kind: "execute", input: {} }), { behavior: "deny", interrupt: true });

  // 2) ACP 权限卡：answersUnsupported 拒收带 answers 的 allow；正常应答后重复应答与 cancelPerms 均不再发事件
  const events = [];
  const run = { id: "r56-perm-once", sessionId: "sid-p1", permMode: "default", aborted: false, ended: false };
  const handler = createAcpPermissionHandler({
    run,
    emit: (e) => events.push(e),
    allowed: [],
    disallowed: [],
    port: makePort(),
    waitMs: 5000,
  });

  const p = handler({ tool: "AskUserQuestion", kind: "other", input: { q: "pick" }, hasAlways: false });
  const reqEv = events.find((e) => e.type === "perm_request");
  assert.ok(reqEv);
  assert.equal(reqEv.answersUnsupported, true);

  // 带 answers 的 allow 必须被拒（返回 false），卡片仍在等待
  assert.equal(run.answerPerm(reqEv.id, { behavior: "allow", answers: { q: "a" } }), false);
  assert.equal(events.filter((e) => e.type === "perm_resolved").length, 0);

  // 正常 allow 一次结算
  const capturedAnswer = run.answerPerm;
  assert.equal(capturedAnswer(reqEv.id, { behavior: "allow" }), true);
  assert.deepEqual(await p, { behavior: "allow", always: false, interrupt: false, answers: undefined });

  // 迟到重复应答与 cancelPerms 均不得发出第二条 perm_resolved
  assert.equal(capturedAnswer(reqEv.id, { behavior: "deny" }), false);
  run.cancelPerms?.();
  assert.equal(events.filter((e) => e.type === "perm_resolved").length, 1);
});

test("createAcpPermissionHandler: 已提前被服务端收口的 reqKey 立即返回 cancelled 且不泄露 run.perms 槽位", async () => {
  const events = [];
  const run = {
    id: "r-preresolved",
    sessionId: "sid-preresolved",
    permMode: "default",
    aborted: false,
    ended: false,
    _codexResolvedReqIds: new Set(["req_done_42"]),
  };
  const handler = createAcpPermissionHandler({
    run,
    emit: (e) => events.push(e),
    allowed: [],
    disallowed: [],
    port: makePort(),
    waitMs: 60_000,
  });
  const res = await handler({
    tool: "Bash",
    kind: "execute",
    input: { command: "echo hi" },
    requestId: "req_done_42",
  });
  assert.deepEqual(res, { behavior: "deny", cancelled: true });
  assert.equal(run.perms?.size || 0, 0, "已收口 reqKey 不得在 run.perms 中挂起");
  assert.equal(events.filter((e) => e.type === "perm_request").length, 0);
  assert.equal(events.filter((e) => e.type === "perm_resolved" && e.remote === true).length, 1);
});
