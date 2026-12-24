// codex-multiturn-sessions.test.mjs —— 验证 Codex 新装首次对话落盘、侧栏可见、
// 第二句直发不卡队列、热分片跳过冗余 thread/resume、权限切换与冷分片恢复、
// 无 rollout 优雅自愈，以及真机 codex-app-server 0.178.0 经 Chat 转译代理三轮端到端联调。
import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), "codex-multiturn-"));
const testHome = path.join(tmpRoot, "home");
const testWs = path.join(tmpRoot, "ws");
fs.mkdirSync(testHome, { recursive: true });
fs.mkdirSync(testWs, { recursive: true });

process.env.CCAPP_HOME = testHome;
process.env.HOME = testHome;
process.env.CCAPP_WORKSPACE = testWs;
process.env.CCAPP_TEST = "1";
process.env.APP_ENGINE = "codex";

const { CFG, PATHS } = await import("../gw/config.mjs");
const { bindEnginePorts } = await import("../gw/engine-port.mjs");
const { CODEX_ENGINE_PORTS } = await import("../gw/engine-codex-adapter.mjs");
const { createCodexPool } = await import("../gw/codex-pool.mjs");
const { codexBinaryPath } = await import("../gw/install-codex.mjs");
const { runCodexTurn } = await import("../gw/codex-turn.mjs");
const { closeCodexIngress } = await import("../gw/codex-proxy.mjs");
const { listSessions, findSessionFile, sessionPresence } = await import("../gw/sessions.mjs");
const { readSessionPage } = await import("../gw/transcript.mjs");
const { QUEUE, bindQueueRunPort, enqueue, pump } = await import("../gw/queue.mjs");
const { RUNS } = await import("../gw/runs.mjs");
const { startRun } = await import("../gw/run.mjs");
const { routeCodex } = await import("../gw/engine-codex-adapter.mjs");
const { Readable } = await import("node:stream");

const poolsToClose = [];
const serversToClose = [];

after(async () => {
  bindEnginePorts(null);
  for (const p of poolsToClose) {
    try { p.closeAll({ immediate: true }); } catch {}
  }
  try { await closeCodexIngress(); } catch {}
  for (const s of serversToClose) {
    try { await new Promise((r) => s.close(() => r())); } catch {}
  }
  fs.rmSync(tmpRoot, { recursive: true, force: true });
});

async function callRoute(fn, method, urlPath, body = null) {
  const chunks = body == null ? [] : [Buffer.from(JSON.stringify(body))];
  const req = Object.assign(Readable.from(chunks), { method, headers: { "content-type": "application/json" } });
  const u = new URL(urlPath, "http://127.0.0.1:9894");
  let status = 200;
  let raw = "";
  const res = {
    writeHead(c) { status = c; },
    end(d) { raw += d ? d.toString() : ""; },
  };
  await fn(req, res, u, u.pathname);
  return { status, body: raw ? JSON.parse(raw) : null };
}

// 模拟 codex app-server（记录 thread/start、thread/resume、turn/start 计数与参数，按参数支持模拟无 rollout）
const MOCK_MULTI_TURN_SERVER = `
const readline = require("node:readline");
const rl = readline.createInterface({ input: process.stdin });
const send = (obj) => process.stdout.write(JSON.stringify(obj) + "\\n");
let threadSeq = 0;
let turnSeq = 0;
let startCount = 0;
let resumeCount = 0;
let lastResumeParams = null;
const failResumeNoRollout = process.env.MOCK_FAIL_NO_ROLLOUT === "1";

rl.on("line", (line) => {
  if (!line.trim()) return;
  let msg;
  try { msg = JSON.parse(line); } catch { return; }
  if (msg.method === "initialize") {
    send({ id: msg.id, result: { serverInfo: { name: "mock-codex", version: "0.178.0" }, capabilities: {} } });
    return;
  }
  if (msg.method === "thread/start") {
    startCount++;
    const tid = "thr_multi_" + (++threadSeq) + "_" + process.pid;
    send({ id: msg.id, result: { thread: { id: tid }, approvalPolicy: msg.params?.approvalPolicy, approvalsReviewer: msg.params?.approvalsReviewer, sandbox: msg.params?.sandbox, cwd: msg.params?.cwd } });
    return;
  }
  if (msg.method === "thread/resume") {
    resumeCount++;
    lastResumeParams = msg.params || {};
    if (failResumeNoRollout) {
      send({ id: msg.id, error: { code: -32600, message: "no rollout found for thread id " + String(msg.params?.threadId || "") } });
      return;
    }
    send({ id: msg.id, result: { thread: { id: msg.params?.threadId || "thr_resumed" }, approvalPolicy: msg.params?.approvalPolicy, approvalsReviewer: msg.params?.approvalsReviewer, sandbox: msg.params?.sandbox, cwd: msg.params?.cwd } });
    return;
  }
  if (msg.method === "turn/start") {
    const turnId = "turn_" + (++turnSeq);
    const tid = String(msg.params?.threadId || "");
    const firstInput = Array.isArray(msg.params?.input) ? String(msg.params.input[0]?.text || "") : "";
    send({ id: msg.id, result: { turn: { id: turnId } } });
    send({ method: "turn/started", params: { threadId: tid, turn: { id: turnId } } });
    send({ method: "item/reasoning/textDelta", params: { threadId: tid, itemId: "r_" + turnId, delta: "思考:" + firstInput } });
    send({
      method: "item/started",
      params: { threadId: tid, item: { id: "cmd_" + turnId, type: "commandExecution", command: "echo ok", cwd: process.cwd() } },
    });
    send({
      method: "item/completed",
      params: { threadId: tid, item: { id: "cmd_" + turnId, type: "commandExecution", command: "echo ok", cwd: process.cwd(), aggregatedOutput: "ok\\n", status: "completed" } },
    });
    const reply = JSON.stringify({
      turnSeq,
      startCount,
      resumeCount,
      lastResumeApproval: lastResumeParams?.approvalPolicy || null,
      echo: firstInput,
    });
    send({ method: "item/agentMessage/delta", params: { threadId: tid, itemId: "m_" + turnId, delta: reply } });
    send({
      method: "thread/tokenUsage/updated",
      params: {
        threadId: tid,
        tokenUsage: {
          modelContextWindow: 200000,
          last: { totalTokens: 1200 * turnSeq },
          total: { inputTokens: 1000 * turnSeq, cachedInputTokens: 200, outputTokens: 50 * turnSeq },
        },
      },
    });
    send({ method: "turn/completed", params: { threadId: tid, turn: { id: turnId, status: "completed" } } });
  }
});
`;

async function waitUntil(pred, timeoutMs = 10_000, label = "condition") {
  const start = Date.now();
  while (Date.now() - start < timeoutMs) {
    if (pred()) return;
    await new Promise((r) => setTimeout(r, 20));
  }
  throw new Error(`Timed out waiting for ${label}`);
}

describe("Codex 多轮会话落盘、队列直发与冷热线程恢复", () => {
  it("1. 新装零对话时 PATHS.projects 指向 ~/.codex/projects，未建目录前 sessionPresence 严格 fail-closed 为 unreadable（防存储异常误删挂起消息）", () => {
    assert.equal(PATHS.projects, path.join(testHome, ".codex", "projects"));
    assert.equal(fs.existsSync(PATHS.projects), false, "新装初始状态尚未创建 ~/.codex/projects");
    assert.equal(fs.existsSync(path.join(testHome, ".claude", "projects")), false, "Codex 模式严禁创建 ~/.claude/projects");
    assert.equal(sessionPresence("01a28191-7555-71f0-a6d0-6f1fae33048e"), "unreadable");
  });

  it("2. 经真实 queue.mjs + run.mjs + sessions.mjs：第 1 句立即可见于侧栏、第 2 句直发不卡挂起且热分片跳过冗余 thread/resume", async () => {
    const pool = createCodexPool({ idleTtlMs: 30_000, maintenanceIntervalMs: 0 });
    poolsToClose.push(pool);
    const stubBin = codexBinaryPath();
    fs.mkdirSync(path.dirname(stubBin), { recursive: true });
    fs.writeFileSync(stubBin, "stub-codex-bin");
    const spawnSpec = { command: process.execPath, args: ["-e", MOCK_MULTI_TURN_SERVER] };
    const turnResults = [];
    const createdSessions = [];

    const origRunTurn = CODEX_ENGINE_PORTS.turn.runTurn;
    bindEnginePorts(null);
    bindEnginePorts({
      ...CODEX_ENGINE_PORTS,
      turn: Object.freeze({
        ...CODEX_ENGINE_PORTS.turn,
        runTurn: async (opts) => {
          const r = await origRunTurn({
            ...opts,
            onSessionFileReady: (sid) => {
              createdSessions.push(sid);
              opts.onSessionFileReady?.(sid);
            },
            pool,
            trusted: true,
            skipPreFlight: true,
            clientOptions: { ...(opts.clientOptions || {}), spawnSpec, initTimeoutMs: 5000, rpcTimeoutMs: 5000 },
          });
          turnResults.push(r);
          return r;
        },
      }),
    });

    // 保存自定义中转站供 run.mjs 校验 key/provider
    const saveRes = await callRoute(routeCodex, "POST", "/api/codex/provider/save", {
      id: "codex-custom",
      baseUrl: "http://127.0.0.1:19999/v1",
      apiKey: "sk-test-multiturn-key",
      wireApi: "chat_completions",
      defaultModel: "deepseek-flash",
    });
    assert.equal(saveRes.status, 200);

    // 启动第 1 轮（全新会话，sessionId: null）
    const q1 = enqueue({
      message: "第一句问好",
      sessionId: null,
      cwd: testWs,
      provider: "codex-custom",
      model: "deepseek-flash",
      effort: "max",
      permissionMode: "bypassPermissions",
    });
    assert.ok(q1?.id, "enqueue Turn 1 must return queued item with id");
    await waitUntil(() => turnResults.length >= 1 && RUNS.size === 0, 10_000, "Turn 1 completion");

    const r1 = turnResults[0];
    assert.equal(r1.ok, true);
    assert.ok(r1.sessionId, "Turn 1 must return a thread sessionId");
    const sid = r1.sessionId;
    assert.ok(createdSessions.includes(sid), "Turn 1 must invoke onSessionFileReady(sid) so sidebar refreshes immediately");
    const payload1 = JSON.parse(r1.resultText);
    assert.equal(payload1.startCount, 1);
    assert.equal(payload1.resumeCount, 0);

    // 校验第 1 轮已落盘到 ~/.codex/projects，侧栏 listSessions 立即可见，且不污染 ~/.claude/projects
    assert.equal(fs.existsSync(path.join(testHome, ".claude", "projects")), false);
    const found1 = findSessionFile(sid, testWs);
    assert.ok(found1?.file, "Turn 1 must persist JSONL under ~/.codex/projects");
    assert.equal(sessionPresence(sid), "present");
    const sessionsAfter1 = listSessions(50);
    assert.ok(sessionsAfter1.some((s) => s.id === sid && s.title.includes("第一句问好")), "Sidebar listSessions must contain Turn 1");

    // 校验 transcript 重载能完整还原提问、思考过程、工具调用与回复
    const page1 = await readSessionPage(found1.file, 50);
    assert.ok(page1.items.some((x) => x.role === "user" && x.text.includes("第一句问好")));
    assert.ok(page1.items.some((x) => x.role === "thinking" && x.text.includes("思考:")));
    assert.ok(page1.items.some((x) => x.role === "tool_use" && x.name === "Bash"));
    assert.ok(page1.items.some((x) => x.role === "tool_result" && x.text.includes("ok")));
    assert.ok(page1.items.some((x) => x.role === "assistant" && x.text.includes("第一句问好")));

    // 立刻发送第 2 句（同会话 sid）：绝不卡在 QUEUE / held / storageHold！
    const q2 = enqueue({
      message: "第二句追问",
      sessionId: sid,
      cwd: testWs,
      provider: "codex-custom",
      model: "deepseek-flash",
      effort: "max",
      permissionMode: "bypassPermissions",
    });
    assert.ok(q2?.id, "enqueue Turn 2 must return queued item with id");
    assert.equal(Boolean(q2.held), false, "Turn 2 must NOT be held");
    assert.equal(Boolean(q2.storageHold), false, "Turn 2 must NOT be storageHeld");
    assert.equal(QUEUE.length, 0, "Turn 2 must start immediately and NOT be held in QUEUE");
    await waitUntil(() => turnResults.length >= 2 && RUNS.size === 0, 10_000, "Turn 2 completion");

    const r2 = turnResults[1];
    assert.equal(r2.ok, true);
    assert.equal(r2.sessionId, sid);
    const payload2 = JSON.parse(r2.resultText);
    assert.equal(payload2.turnSeq, 2, "Turn 2 must reuse the same warm codex-app-server process");
    assert.equal(payload2.resumeCount, 0, "Warm shard with unchanged approvalPolicy must skip redundant thread/resume");

    // 校验第 2 轮已追加进同一 .jsonl
    const page2 = await readSessionPage(found1.file, 50);
    const userMsgs = page2.items.filter((x) => x.role === "user").map((x) => x.text);
    assert.ok(userMsgs.some((t) => t.includes("第一句问好")));
    assert.ok(userMsgs.some((t) => t.includes("第二句追问")));

    // 3. 同一热分片切换权限档位（bypassPermissions -> default）：触发一次 thread/resume 刷新 approvalPolicy
    const q3 = enqueue({
      message: "第三句切默认权限",
      sessionId: sid,
      cwd: testWs,
      provider: "codex-custom",
      model: "deepseek-flash",
      effort: "max",
      permissionMode: "default",
    });
    assert.ok(q3?.id, "enqueue Turn 3 must return queued item with id");
    assert.equal(Boolean(q3.held), false, "Turn 3 must NOT be held");
    await waitUntil(() => turnResults.length >= 3 && RUNS.size === 0, 10_000, "Turn 3 completion");
    const payload3 = JSON.parse(turnResults[2].resultText);
    assert.equal(payload3.resumeCount, 1);
    assert.equal(payload3.lastResumeApproval, "untrusted");
  });

  it("3. 冷分片遇 no rollout found 自动重开新线程自愈，不永久锁死会话", async () => {
    const pool = createCodexPool({ idleTtlMs: 30_000, maintenanceIntervalMs: 0 });
    poolsToClose.push(pool);
    const spawnSpec = {
      command: process.execPath,
      args: ["-e", MOCK_MULTI_TURN_SERVER],
      env: { MOCK_FAIL_NO_ROLLOUT: "1" },
    };

    const r = await runCodexTurn({
      cwd: testWs,
      prompt: "恢复无 rollout 会话",
      sessionId: "thr_missing_rollout_001",
      model: "deepseek-flash",
      providerId: "codex-custom",
      providerLogin: false,
      trusted: true,
      skipPreFlight: true,
      pool,
      clientOptions: { spawnSpec, initTimeoutMs: 5000, rpcTimeoutMs: 5000 },
    });
    assert.equal(r.ok, true);
    assert.notEqual(r.sessionId, "thr_missing_rollout_001", "Missing rollout must fall back to fresh thread/start");
    assert.ok(r.sessionId.startsWith("thr_multi_"));
    const payload = JSON.parse(r.resultText);
    assert.equal(payload.resumeCount, 1);
    assert.equal(payload.startCount, 1);
  });

  const REAL_CODEX_BIN = "/data/user/0/ha.chi.neo/files/usr/tmp/codex-poc/ci-artifact/codex-aarch64-unknown-linux-musl";
  const REAL_STATIC_RUN = fileURLToPath(new URL("../../android/nativelib/libccstaticrun.so", import.meta.url));
  const CAN_RUN_REAL_CODEX = (process.platform === "linux" || process.platform === "android")
    && process.arch === "arm64"
    && fs.existsSync(REAL_CODEX_BIN)
    && fs.existsSync(REAL_STATIC_RUN)
    && fs.existsSync("/system/bin/linker64");

  it("4. 真机 codex-app-server 0.178.0 + Chat 转译代理（模拟 DeepSeek 404 回落）完整三轮（热复 + 冷恢复 + 历史落盘）", { skip: !CAN_RUN_REAL_CODEX }, async () => {
    // 模拟 DeepSeek 上游：/v1/responses 返回 404，/v1/chat/completions 返回带 reasoning_content 的流式 SSE
    let responses404Hits = 0;
    const chatReqs = [];
    const upstream = http.createServer((req, res) => {
      let raw = "";
      req.on("data", (c) => { raw += c; });
      req.on("end", () => {
        if (req.url.includes("/responses")) {
          responses404Hits++;
          res.writeHead(404, { "content-type": "application/json" });
          res.end(JSON.stringify({ error: { message: "Not Found" } }));
          return;
        }
        let body = {};
        try { body = JSON.parse(raw); } catch {}
        const n = chatReqs.length + 1;
        chatReqs.push({
          n,
          model: body.model,
          msgCount: Array.isArray(body.messages) ? body.messages.length : 0,
          userTexts: (body.messages || []).filter((m) => m.role === "user").map((m) => typeof m.content === "string" ? m.content : JSON.stringify(m.content)),
        });
        res.writeHead(200, { "content-type": "text/event-stream; charset=utf-8" });
        const chunk = (delta, finish = null, usage = null) =>
          `data: ${JSON.stringify({ id: "chatcmpl_" + n, object: "chat.completion.chunk", model: body.model || "deepseek-flash", choices: [{ index: 0, delta, finish_reason: finish }], ...(usage ? { usage } : {}) })}\n\n`;
        res.write(chunk({ role: "assistant", reasoning_content: `深度思考第${n}轮` }));
        res.write(chunk({ content: `真机回复第${n}轮` }));
        res.write(chunk({}, "stop", { prompt_tokens: 100 * n, completion_tokens: 20 * n, total_tokens: 120 * n }));
        res.write("data: [DONE]\n\n");
        res.end();
      });
    });
    await new Promise((r) => upstream.listen(0, "127.0.0.1", r));
    serversToClose.push(upstream);
    const upPort = upstream.address().port;

    const saveRes = await callRoute(routeCodex, "POST", "/api/codex/provider/save", {
      id: "codex-custom",
      baseUrl: `http://127.0.0.1:${upPort}/v1`,
      apiKey: "sk-deepseek-real-probe",
      wireApi: "responses", // 故意沿用截图中的旧配置，验证首次 404 自动回落 Chat 且后续免重复 404
      defaultModel: "deepseek-flash",
    });
    assert.equal(saveRes.status, 200);

    const prevVia = process.env.CCAPP_STATIC_RUN_VIA_LINKER;
    process.env.CCAPP_STATIC_RUN_VIA_LINKER = "1";
    const pool = createCodexPool({ idleTtlMs: 30_000, maintenanceIntervalMs: 0 });
    poolsToClose.push(pool);
    const commonClientOpts = { codexBin: REAL_CODEX_BIN, staticRun: REAL_STATIC_RUN, viaLinker: true };

    try {
      // Turn 1: 冷启动真实 codex-app-server 0.178.0
      const t1 = await runCodexTurn({
        cwd: testWs, prompt: "真机第一句在吗", displayPrompt: "真机第一句在吗",
        model: "deepseek-flash", effort: "max", permMode: "bypassPermissions",
        providerId: "codex-custom", providerLogin: false, trusted: true, skipPreFlight: true,
        pool, clientOptions: commonClientOpts,
      });
      assert.equal(t1.ok, true, `Turn 1 failed: ${t1.error}`);
      assert.ok(t1.sessionId);
      assert.match(t1.resultText, /真机回复第1轮/);
      assert.match(t1.thinking, /深度思考第1轮/);
      assert.equal(responses404Hits, 1, "Turn 1 probes /v1/responses once then learns Chat fallback");
      assert.equal(sessionPresence(t1.sessionId), "present");

      const shard1 = [...pool.shards.values()][0];
      const epoch1 = shard1.epoch;

      // Turn 2: 同一热分片继续第二句（不重发 404、不重启进程、带首轮上下文）
      const t2 = await runCodexTurn({
        cwd: testWs, prompt: "真机第二句继续", displayPrompt: "真机第二句继续",
        sessionId: t1.sessionId,
        model: "deepseek-flash", effort: "max", permMode: "bypassPermissions",
        providerId: "codex-custom", providerLogin: false, trusted: true, skipPreFlight: true,
        pool, clientOptions: commonClientOpts,
      });
      assert.equal(t2.ok, true, `Turn 2 failed: ${t2.error}`);
      assert.equal(t2.sessionId, t1.sessionId);
      assert.match(t2.resultText, /真机回复第2轮/);
      assert.equal(responses404Hits, 1, "Turn 2 must skip /v1/responses using learned fallback cache");
      assert.equal([...pool.shards.values()][0].epoch, epoch1, "Turn 2 must stay on warm shard");
      assert.ok(chatReqs[1].msgCount > chatReqs[0].msgCount, "Turn 2 must carry Turn 1 history");

      // 关闭全部热分片（模拟 App 重启 / 内存回收）
      pool.closeAll({ immediate: true });
      assert.equal(pool.shards.size, 0);

      // Turn 3: 全新冷分片经 thread/resume 从 ~/.codex/sessions 恢复历史并继续第三句
      const t3 = await runCodexTurn({
        cwd: testWs, prompt: "重启后第三句", displayPrompt: "重启后第三句",
        sessionId: t1.sessionId,
        model: "deepseek-flash", effort: "max", permMode: "bypassPermissions",
        providerId: "codex-custom", providerLogin: false, trusted: true, skipPreFlight: true,
        pool, clientOptions: commonClientOpts,
      });
      assert.equal(t3.ok, true, `Turn 3 cold resume failed: ${t3.error}`);
      assert.equal(t3.sessionId, t1.sessionId);
      assert.match(t3.resultText, /真机回复第3轮/);
      assert.ok(chatReqs[2].msgCount > chatReqs[1].msgCount, "Turn 3 cold resume must carry Turn 1 + Turn 2 history");

      // 校验 ~/.codex/projects JSONL 完整记录了全部 3 轮对话
      const sf = findSessionFile(t1.sessionId, testWs);
      assert.ok(sf?.file);
      const page = await readSessionPage(sf.file, 100);
      const users = page.items.filter((x) => x.role === "user").map((x) => x.text);
      const bots = page.items.filter((x) => x.role === "assistant").map((x) => x.text);
      assert.ok(users.includes("真机第一句在吗"));
      assert.ok(users.includes("真机第二句继续"));
      assert.ok(users.includes("重启后第三句"));
      assert.ok(bots.some((t) => t.includes("真机回复第1轮")));
      assert.ok(bots.some((t) => t.includes("真机回复第2轮")));
      assert.ok(bots.some((t) => t.includes("真机回复第3轮")));
    } finally {
      if (prevVia === undefined) delete process.env.CCAPP_STATIC_RUN_VIA_LINKER;
      else process.env.CCAPP_STATIC_RUN_VIA_LINKER = prevVia;
    }
  });
});
