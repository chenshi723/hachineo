import { CFG, PATHS } from "../gw/config.mjs";
import "./fixtures/uc-baseline.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { EventEmitter } from "node:events";
import { Readable } from "node:stream";

const tmpRoot = fs.mkdtempSync(path.join(CFG.workspace, "batch02-"));
const providerFile = path.join(CFG.home, "ccapp-providers.json");
const hadProviders = fs.existsSync(providerFile) ? fs.readFileSync(providerFile, "utf8") : null;
const PID = "gemini-custom";
fs.writeFileSync(providerFile, JSON.stringify({
  active: PID,
  providers: {
    [PID]: {
      label: "GeminiFixture",
      protocol: "gemini",
      authStyle: "gemini-api-key",
      baseUrl: "https://fixture.example.invalid",
      apiKey: "fixture-only",
      defaultModel: "gemini-2.5-flash",
      fallbackModels: [{ id: "gemini-2.5-flash" }, { id: "gemini-2.5-pro" }],
    },
  },
}));

const { closeAllAcpClients, runAcpTurn } = await import("../gw/acp.mjs");
const { ACP_POOL } = await import("../gw/acp-pool.mjs");
const { parkAcpEntryInPool } = await import("../gw/acp-idle.mjs");
const { RUNS } = await import("../gw/runs.mjs");
const { INTERRUPTED, QUEUE, _resetRunMarkForTest, recoverRunMark, saveRunMark, setInterrupted, snapshot } = await import("../gw/queue.mjs");
const { CARD, askCard, routeRun, startRun } = await import("../gw/run.mjs");
const { routeNative } = await import("../gw/native.mjs");
const { onPublish } = await import("../gw/bus.mjs");
const { SETTINGS } = await import("../gw/settings-store.mjs");
(await import("../gw/engine-agy-adapter.mjs")).bindAgyEnginePorts();

const origFetch = globalThis.fetch;
globalThis.fetch = async (url, opts) => {
  const u = String(url || "");
  if (u.startsWith("http://127.0.0.1:")) return origFetch(url, opts);
  throw new Error("fixture must not send external request: " + u);
};
const prevAgy = PATHS.agy;
const prevMode = SETTINGS.permissionMode;
const prevCardTimeout = CARD.timeout;

// askCard 的超时定时器是 unref 的；Node 22 的 node:test 看到事件环变空会把待决异步测试判成 cancelledByParent。
const keepAlive = setInterval(() => {}, 1000);
after(() => {
  clearInterval(keepAlive);
  globalThis.fetch = origFetch;
  CARD.timeout = prevCardTimeout;
  closeAllAcpClients();
  setInterrupted([]);
  PATHS.agy = prevAgy;
  SETTINGS.permissionMode = prevMode;
  if (hadProviders !== null) fs.writeFileSync(providerFile, hadProviders);
  else fs.rmSync(providerFile, { force: true });
  fs.rmSync(tmpRoot, { recursive: true, force: true });
});

function makeMockAgy(name, body) {
  const file = path.join(tmpRoot, name);
  fs.writeFileSync(file, `#!${process.execPath}\n${body}`, { mode: 0o755 });
  return file;
}

function makeMockRes() {
  const ee = new EventEmitter();
  const chunks = [];
  return Object.assign(ee, {
    statusCode: 200,
    headers: {},
    destroyed: false,
    writableEnded: false,
    writableLength: 0,
    socket: { setNoDelay() {} },
    writeHead(code, h = {}) { ee.statusCode = code; ee.headers = h; },
    setHeader(k, v) { ee.headers[k.toLowerCase()] = v; },
    write(chunk) { chunks.push(Buffer.isBuffer(chunk) ? chunk.toString("utf8") : String(chunk)); return true; },
    end(chunk) {
      if (chunk) this.write(chunk);
      this.writableEnded = true;
      ee.emit("close");
    },
    destroy() { this.destroyed = true; ee.emit("close"); },
    getText() { return chunks.join(""); },
    json() { return JSON.parse(chunks.join("")); },
    sseEvents() {
      const evs = [];
      for (const frame of chunks.join("").split("\n\n")) {
        let data = null;
        for (const l of frame.split("\n")) {
          if (l.startsWith("data: ")) data = l.slice(6);
        }
        if (data) {
          try { evs.push(JSON.parse(data)); } catch {}
        }
      }
      return evs;
    },
  });
}

function makeMockReq(method, urlPath, body = null) {
  const raw = body == null ? "" : (typeof body === "string" ? body : JSON.stringify(body));
  const req = Readable.from(raw ? [Buffer.from(raw, "utf8")] : []);
  req.method = method;
  req.url = urlPath;
  req.headers = { "content-type": "application/json" };
  return req;
}

const waitFor = async (fn, ms = 4000) => {
  const t0 = Date.now();
  while (!fn()) {
    if (Date.now() - t0 > ms) throw new Error("timeout waiting for condition");
    await new Promise((r) => setTimeout(r, 20));
  }
};

test("#1+#2: askCard 超时与新会话中断记录在 native hello 中保留 why/textCut/req", async () => {
  CARD.timeout = 40;
  setInterrupted([]);
  const longText = "A".repeat(70000);
  const runCardSid = { id: "r-card-sid", sessionId: "sess-card-1", text: "确认卡消息", startedAt: Date.now() - 500, perms: null };
  await askCard(runCardSid, () => {}, { key: "proj", tool: "ProjectConfig trust", input: {}, guard: { cat: "project", what: "/ws" }, what: "proj", yes: "y", no: "n" });

  const runNewCut = {
    id: "r-new-cut",
    sessionId: null,
    text: longText,
    startedAt: Date.now() - 400,
    perms: null,
    req: { projectId: "proj-custom-1", pin: { provider: PID, model: "gemini-2.5-pro", effort: "high" } },
  };
  await askCard(runNewCut, () => {}, { key: "uc", tool: "UserConfig", input: {}, guard: { cat: "userconf", what: "~/.claude" }, what: "uc", yes: "y", no: "n" });

  const req = makeMockReq("GET", "/api/native/events?focus=sess-card-1");
  const res = makeMockRes();
  await routeNative(req, res, new URL("http://127.0.0.1/api/native/events?focus=sess-card-1"), "/api/native/events");
  const evs = res.sseEvents();
  req.emit("close");
  res.destroy();

  const hello = evs.find((e) => e.type === "hello");
  assert.ok(hello, "native SSE 应输出 hello 快照");
  const recCard = hello.interrupted.find((e) => e.id === "r-card-sid");
  assert.equal(recCard?.why, "card");
  assert.equal(recCard?.sessionId, "sess-card-1");

  const recCut = hello.interrupted.find((e) => e.id === "r-new-cut");
  assert.equal(recCut?.why, "card");
  assert.equal(recCut?.sessionId, null);
  assert.equal(recCut?.textCut, true);
  assert.equal(recCut?.text?.length, 65536);
  assert.equal(recCut?.req?.projectId, "proj-custom-1");
  assert.deepEqual(recCut?.req?.pin, { provider: PID, model: "gemini-2.5-pro", effort: "high" });
});

test("#3: 空闲 ACP 会话与活跃轮次切换权限模式时保持 sessionId/runId 隔离且同步更新 idleRun/run", async () => {
  SETTINGS.permissionMode = "default";
  const sA = "sess-b02-a-" + crypto.randomUUID();
  const sB = "sess-b02-b-" + crypto.randomUUID();

  // 1) 空闲态 sB 在 ACP_POOL 中收到文本流（打开 idleRun）与 current_mode_update -> plan
  let idleHandlers = null;
  const fakeClient = {
    closed: false,
    child: { exitCode: null, signalCode: null, pid: process.pid },
    setHandlers(h) { idleHandlers = h; },
    notify() {},
    close() { this.closed = true; },
  };
  parkAcpEntryInPool({
    poolEntry: null,
    client: fakeClient,
    activeSessionId: sB,
    pKey: "k-b02",
    originRunId: "r-orig-b02",
    originStart: null,
    onBgChange: () => {},
    onBgWake: null,
    cwd: tmpRoot,
    sessModels: null,
    sessModes: null,
    sessConfig: null,
    model: "",
    modelApplied: null,
    reused: false,
    effort: "",
    effortApplied: null,
    permMode: "default",
    effectivePermMode: "default",
    useSkipPermsFlag: false,
    disallowedTools: [],
    allowedTools: [],
    restrictedRun: false,
    run: null,
    state: { knownToolIds: new Set(), usage: null },
    bgTasks: new Map(),
    subagentScanCursor: { offset: 0, discovered: new Map() },
    turnNudgedBgTasks: new Set(),
    retiredTaskIds: new Set(),
    brainDir: "",
    knownChildKeys: new Set(),
    daemonChildKeys: new Set(),
    bgPollMs: 60000,
    bgGraceMs: 60000,
    activeBgPollMs: 60000,
    probeBgShell: () => ({ active: false }),
    isPidAlive: () => false,
    attributeBgTaskChild: () => {},
    isBenignStderr: () => true,
    prevBeforePool: null,
  });
  const entry = ACP_POOL.get(sB);

  const req = makeMockReq("GET", `/api/native/events?focus=${sA}`);
  const res = makeMockRes();
  await routeNative(req, res, new URL(`http://127.0.0.1/api/native/events?focus=${sA}`), "/api/native/events");

  try {
    idleHandlers.onNotification("session/update", {
      sessionId: sB,
      update: { sessionUpdate: "agent_message_chunk", messageId: "m-b02-idle", content: { type: "text", text: "idle hello" } },
    });
    idleHandlers.onNotification("session/update", {
      sessionId: sB,
      update: { sessionUpdate: "current_mode_update", currentModeId: "plan" },
    });
    const evs = res.sseEvents();
    const pm = evs.find((e) => e.type === "perm_mode" && e.sessionId === sB);
    assert.ok(pm, "sA 订阅流收到 sB 的 perm_mode 时必须保留 sessionId=sB");
    assert.equal(pm.mode, "plan");
    assert.equal(SETTINGS.permissionMode, "default", "全局默认权限模式不得被 sB 覆盖");
    assert.equal(entry.permMode, "plan", "ACP_POOL entry.permMode 应更新为 plan");
    assert.equal(entry.idleRun?.permMode, "plan", "ACP_POOL entry.idleRun.permMode 应同步更新为 plan");
  } finally {
    req.emit("close");
    res.destroy();
    entry?.flushIdle?.(true);
    ACP_POOL.delete(sB);
  }

  // 2) 活跃 ACP 轮次收到 current_mode_update -> accept-edits，snapshot().runs[].permMode 应同步更新
  const mockBin = makeMockAgy("mock-b02-mode.mjs", `
import readline from "node:readline";
const rl = readline.createInterface({ input: process.stdin });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  if (!line.trim()) return;
  const m = JSON.parse(line);
  if (m.method === "initialize") return send({ jsonrpc: "2.0", id: m.id, result: { protocolVersion: 1, agentCapabilities: {} } });
  if (m.method === "authenticate") return send({ jsonrpc: "2.0", id: m.id, result: { ok: true } });
  if (m.method === "session/new") return send({ jsonrpc: "2.0", id: m.id, result: { sessionId: ${JSON.stringify(sB)} } });
  if (m.method === "session/set_mode" || m.method === "session/set_config_option") return send({ jsonrpc: "2.0", id: m.id, result: {} });
  if (m.method === "session/prompt") {
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sB)}, update: { sessionUpdate: "current_mode_update", currentModeId: "accept-edits" } } });
    setTimeout(() => {
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sB)}, update: { sessionUpdate: "agent_message", messageId: "m1", content: "ok" } } });
      send({ jsonrpc: "2.0", id: m.id, result: { stopReason: "end_turn" } });
    }, 120);
  }
});
`);
  PATHS.agy = mockBin;
  const runEvs = [];
  const off = onPublish((e) => runEvs.push(e));
  let snapModeSeen = "";
  try {
    const p = startRun({ id: "r-b02-mode", message: "hello", cwd: tmpRoot, provider: PID, permissionMode: "default" });
    await waitFor(() => runEvs.some((e) => e.type === "perm_mode" && e.runId === "r-b02-mode" && e.mode === "acceptEdits"));
    snapModeSeen = snapshot().runs.find((r) => r.id === "r-b02-mode")?.permMode || "";
    const snapGlobalMode = snapshot().permMode;
    await p;
    assert.equal(snapModeSeen, "acceptEdits", "活跃轮次 current_mode_update 后 snapshot().runs[].permMode 应同步为 acceptEdits");
    assert.equal(SETTINGS.permissionMode, "default", "活跃轮次模式变化不得覆盖全局 default");
    assert.equal(snapGlobalMode, "default", "#3 snapshot().permMode 必须下发全局生效权限模式");
  } finally {
    off();
    closeAllAcpClients();
  }
});

test("#14 补充：带括号或仅 rawName/rawTitle 为 ask_question/AskUserQuestion 时同样标记 answersUnsupported 并拦截", async () => {
  const mockBin = makeMockAgy("mock-b02-ask-alias.mjs", `
import readline from "node:readline";
const rl = readline.createInterface({ input: process.stdin });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
let curPromptId = null;
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  if (!line.trim()) return;
  const m = JSON.parse(line);
  if (m.id === 702 && m.result) {
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: "sess-ask-alias", update: { sessionUpdate: "agent_message", messageId: "m-a", content: JSON.stringify(m.result) } } });
    if (curPromptId) { const pid = curPromptId; curPromptId = null; send({ jsonrpc: "2.0", id: pid, result: { stopReason: "end_turn" } }); }
    return;
  }
  if (m.method === "initialize") return send({ jsonrpc: "2.0", id: m.id, result: { protocolVersion: 1, agentCapabilities: {} } });
  if (m.method === "authenticate") return send({ jsonrpc: "2.0", id: m.id, result: { ok: true } });
  if (m.method === "session/new") return send({ jsonrpc: "2.0", id: m.id, result: { sessionId: "sess-ask-alias" } });
  if (m.method === "session/set_mode" || m.method === "session/set_config_option") return send({ jsonrpc: "2.0", id: m.id, result: {} });
  if (m.method === "session/prompt") {
    curPromptId = m.id;
    send({
      jsonrpc: "2.0",
      id: 702,
      method: "session/request_permission",
      params: {
        sessionId: "sess-ask-alias",
        toolCall: { toolCallId: "tc-alias", title: "AskUserQuestion (step 1)", rawInput: { questions: [{ question: "继续吗？", options: ["好"] }] } },
        options: [{ optionId: "allow_once", kind: "allow_once" }, { optionId: "reject_once", kind: "reject_once" }],
      },
    });
  }
});
`);
  PATHS.agy = mockBin;
  const evs = [];
  const off = onPublish((e) => evs.push(e));
  try {
    const runP = startRun({ id: "r-b02-alias", message: "ask alias", cwd: tmpRoot, provider: PID, permissionMode: "default" });
    await waitFor(() => evs.some((e) => e.type === "perm_request" && e.runId === "r-b02-alias"));
    const permEv = evs.find((e) => e.type === "perm_request" && e.runId === "r-b02-alias");
    assert.equal(permEv.answersUnsupported, true, "带 run/括号修饰的 ask_question 同样必须标 answersUnsupported=true");

    const reqBad = makeMockReq("POST", "/api/perm/answer", { runId: "r-b02-alias", id: permEv.id, behavior: "allow", answers: { "继续吗？": "好" } });
    const resBad = makeMockRes();
    await routeRun(reqBad, resBad, new URL("http://127.0.0.1/api/perm/answer"), "/api/perm/answer");
    assert.equal(resBad.statusCode, 422);

    const reqAllow = makeMockReq("POST", "/api/perm/answer", { runId: "r-b02-alias", id: permEv.id, behavior: "allow" });
    const resAllow = makeMockRes();
    await routeRun(reqAllow, resAllow, new URL("http://127.0.0.1/api/perm/answer"), "/api/perm/answer");
    assert.equal(resAllow.statusCode, 200);
    await runP;
  } finally {
    off();
    closeAllAcpClients();
  }
});

test("#14: 走 ACP session/request_permission 的 ask_question 明确拦截 answers 不静默吞答案，并支持显式允许/拒绝", async () => {
  const outcomes = [];
  const mockBin = makeMockAgy("mock-b02-ask.mjs", `
import readline from "node:readline";
const rl = readline.createInterface({ input: process.stdin });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
let curPromptId = null;
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  if (!line.trim()) return;
  const m = JSON.parse(line);
  if (m.id === 701 && m.result) {
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: "sess-ask-14", update: { sessionUpdate: "agent_message", messageId: "m-ask", content: JSON.stringify(m.result) } } });
    if (curPromptId) {
      const pid = curPromptId; curPromptId = null;
      send({ jsonrpc: "2.0", id: pid, result: { stopReason: "end_turn" } });
    }
    return;
  }
  if (m.method === "initialize") return send({ jsonrpc: "2.0", id: m.id, result: { protocolVersion: 1, agentCapabilities: {} } });
  if (m.method === "authenticate") return send({ jsonrpc: "2.0", id: m.id, result: { ok: true } });
  if (m.method === "session/new") return send({ jsonrpc: "2.0", id: m.id, result: { sessionId: "sess-ask-14" } });
  if (m.method === "session/set_mode" || m.method === "session/set_config_option") return send({ jsonrpc: "2.0", id: m.id, result: {} });
  if (m.method === "session/prompt") {
    curPromptId = m.id;
    send({
      jsonrpc: "2.0",
      id: 701,
      method: "session/request_permission",
      params: {
        sessionId: "sess-ask-14",
        toolCall: { toolCallId: "tc-ask-14", title: "ask_question", rawInput: { questions: [{ question: "选哪个？", options: ["A", "B"] }] } },
        options: [{ optionId: "allow_once", kind: "allow_once" }, { optionId: "reject_once", kind: "reject_once" }],
      },
    });
  }
});
`);

  // 1) 直接调用 runAcpTurn：若 askPermission 携带非空 answers 返回 allow，acp.mjs 严禁静默当成 allow_once 放行
  const directRes = await runAcpTurn({
    bin: mockBin,
    args: [],
    cwd: tmpRoot,
    env: { ...process.env },
    prompt: "ask",
    permMode: "default",
    keepAlive: false,
    emit: () => {},
    askPermission: async () => ({ behavior: "allow", answers: { "选哪个？": "A" } }),
  });
  assert.equal(directRes.ok, true, directRes.error);
  const directOutcome = JSON.parse(directRes.resultText);
  assert.notEqual(directOutcome?.outcome?.optionId, "allow_once", "ACP session/request_permission 无法传递 answers 时严禁静默按 allow_once 放行");

  // 2) 完整 HTTP /api/perm/answer 链路：标记 answersUnsupported=true，携带 answers 提交时返回 422 且不释放卡片；不带 answers 允许才放行
  PATHS.agy = mockBin;
  const evs = [];
  const off = onPublish((e) => evs.push(e));
  try {
    const runP = startRun({ id: "r-b02-ask14", message: "ask", cwd: tmpRoot, provider: PID, permissionMode: "default" });
    await waitFor(() => evs.some((e) => e.type === "perm_request" && e.runId === "r-b02-ask14"));
    const permEv = evs.find((e) => e.type === "perm_request" && e.runId === "r-b02-ask14");
    assert.equal(permEv.tool, "ask_question");
    assert.equal(permEv.answersUnsupported, true, "ACP request_permission 上的 ask_question 必须显式标记 answersUnsupported=true");

    const reqBad = makeMockReq("POST", "/api/perm/answer", {
      runId: "r-b02-ask14",
      id: permEv.id,
      behavior: "allow",
      answers: { "选哪个？": "A" },
    });
    const resBad = makeMockRes();
    await routeRun(reqBad, resBad, new URL("http://127.0.0.1/api/perm/answer"), "/api/perm/answer");
    assert.equal(resBad.statusCode, 422, "带 answers 提交 ACP request_permission 提问卡应返回 422 拦截，而非静默吞答案返回 200");
    assert.equal(resBad.json().error, "answers_unsupported");
    assert.equal(RUNS.get("r-b02-ask14")?.perms?.has(permEv.id), true, "被拦截后待确认卡必须保持 pending，不得假装已回答");

    const reqAllow = makeMockReq("POST", "/api/perm/answer", {
      runId: "r-b02-ask14",
      id: permEv.id,
      behavior: "allow",
    });
    const resAllow = makeMockRes();
    await routeRun(reqAllow, resAllow, new URL("http://127.0.0.1/api/perm/answer"), "/api/perm/answer");
    assert.equal(resAllow.statusCode, 200, "显式仅允许（不带 answers）应正常放行");
    await runP;
    const msgEv = evs.find((e) => e.runId === "r-b02-ask14" && e.type === "text_delta");
    assert.ok(msgEv);
    outcomes.push(JSON.parse(msgEv.text));
    const outcomes0 = outcomes[0];
    assert.equal(outcomes0?.outcome?.optionId, "allow_once");
  } finally {
    off();
    closeAllAcpClients();
  }
});
