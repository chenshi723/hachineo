// codex-beta04-compact.test.mjs —— Codex /compact 全链路修复回归测试
// 覆盖：
//   1. codex-client.mjs addNotificationListener 多监听共存、异常隔离与幂等解绑
//   2. 异步 thread/compact/start 返回 {} 后完整等待 turn/started -> contextCompaction -> thread/compacted -> tokenUsage -> turn/completed，并清理 shard.threadUsageTotals
//   3. 仅在 thread/compacted 之前触发的 thread/tokenUsage/updated 不得误当 postTokens，也不得伪造 0
//   4. 异步压缩失败（turn/completed failed/interrupted、non-retryable error）明确返回 ok:false
//   5. 无 turn 包装的 thread/compacted 经 quietSettleMs 收敛、进程退出快失败、AbortSignal 取消、超时收敛，且监听零泄漏
//   6. 第三方厂商冷启 compactCodexThread 透传 modelProvider="codex-relay" 与 modelAutoCompactTokenLimit
//   7. run.mjs 手动 /compact 从会话 JSONL 回查 preCtx、正确发出 compacted 事件（绝不发 0 → 0）、persistCodexCompactRecord 落盘并被 latestContextTokens / readSessionPage 准确回读
//   8. ui-blocks.js liveHandleCompaction 绝不渲染 "0 → 0 tokens"，codex-proxy-compact.mjs 400 compact 不支持降级 Chat 同时透传 401/429/model_not_found
import { describe, it, after, beforeEach } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1") {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-b04-compact-test-")));
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(ownTmp, "home");
  process.env.CCAPP_WORKSPACE = path.join(ownTmp, "work");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}

const HERE = path.dirname(fileURLToPath(import.meta.url));
const UI_BLOCKS_SRC = fs.readFileSync(path.join(HERE, "..", "gw", "ui-blocks.js"), "utf8");

const { CFG } = await import("../gw/config.mjs");
const { createCodexClient } = await import("../gw/codex-client.mjs");
const { extractPositiveTokens, extractUsageTokens, runCodexCompactOnClient } = await import("../gw/codex-compact.mjs");
const {
  codexSessionFile,
  findExistingCodexSessionFile,
  persistCodexCompactRecord,
  persistCodexTurn,
} = await import("../gw/codex-store.mjs");
const { CODEX_ENGINE_PORTS } = await import("../gw/engine-codex-adapter.mjs");
const { bindEnginePorts } = await import("../gw/engine-port.mjs");
const { clearResponsesFallbackCache, closeCodexIngress, createCodexProxyServer } = await import("../gw/codex-proxy.mjs");
const { onPublish } = await import("../gw/bus.mjs");
const { QUEUE, abortRun } = await import("../gw/queue.mjs");
const { RUNS } = await import("../gw/runs.mjs");
const { startRun } = await import("../gw/run.mjs");
const { latestContextTokens, latestTurnStats, readSessionPage } = await import("../gw/transcript.mjs");
const { checkSession, sealSession } = await import("../gw/integrity.mjs");
const { deleteMessage } = await import("../gw/sessionops.mjs");
const { loadUiBlocksSandbox, highlightCode } = await import("../gw/native.mjs");

function rebindPorts(ports) {
  bindEnginePorts(null);
  if (ports) bindEnginePorts(ports);
}

function makeFakeAsyncClient({ onCompact = null, onInterrupt = null } = {}) {
  const notifListeners = new Set();
  const exitListeners = new Set();
  const interrupts = [];
  const client = {
    closed: false,
    isAlive: () => !client.closed,
    get notifCount() { return notifListeners.size; },
    get exitCount() { return exitListeners.size; },
    interrupts,
    addNotificationListener(fn) {
      notifListeners.add(fn);
      return () => { notifListeners.delete(fn); };
    },
    onExit(fn) {
      exitListeners.add(fn);
      return () => { exitListeners.delete(fn); };
    },
    emitNotif(method, params = {}) {
      for (const fn of [...notifListeners]) fn(method, params, { method, params });
    },
    emitExit(payload = { code: 1, signal: null, error: null }) {
      client.closed = true;
      for (const fn of [...exitListeners]) fn(payload);
    },
    async threadCompact(params) {
      if (typeof onCompact === "function") return await onCompact(params, client);
      return {};
    },
    async turnInterrupt(params) {
      interrupts.push(params);
      if (typeof onInterrupt === "function") return await onInterrupt(params, client);
      return { ok: true };
    },
  };
  return client;
}

function listenServer(handler) {
  return new Promise((resolve, reject) => {
    const srv = http.createServer(handler);
    srv.once("error", reject);
    srv.listen(0, "127.0.0.1", () => {
      const { port } = srv.address();
      resolve({
        server: srv,
        port,
        baseUrl: `http://127.0.0.1:${port}/v1`,
        close: () => new Promise((r) => {
          try { srv.closeAllConnections?.(); } catch { /* 清理测试连接忽略异常 */ }
          srv.close(() => r());
        }),
      });
    });
  });
}

function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", () => {
      try { resolve(JSON.parse(Buffer.concat(chunks).toString("utf8"))); }
      catch (e) { reject(e); }
    });
    req.on("error", reject);
  });
}

function httpPostJson(port, reqPath, token, payload) {
  return new Promise((resolve, reject) => {
    const body = Buffer.from(JSON.stringify(payload), "utf8");
    const req = http.request({
      host: "127.0.0.1",
      port,
      path: reqPath,
      method: "POST",
      headers: {
        host: `127.0.0.1:${port}`,
        authorization: `Bearer ${token}`,
        "content-type": "application/json",
        "content-length": body.length,
      },
    }, (res) => {
      const chunks = [];
      res.on("data", (c) => chunks.push(c));
      res.on("end", () => resolve({ status: res.statusCode, text: Buffer.concat(chunks).toString("utf8") }));
      res.on("error", reject);
    });
    req.on("error", reject);
    req.end(body);
  });
}

const MOCK_CODEX_SERVER = `
const readline = require('node:readline');
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
const write = (o) => process.stdout.write(JSON.stringify(o) + '\\n');
rl.on('line', (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === 'initialized') return;
  if (msg.method === 'initialize') {
    write({ id: msg.id, result: { userAgent: 'mock-codex/beta04' } });
    return;
  }
  if (msg.method === 'mock/emit') {
    write({ id: msg.id, result: { ok: true } });
    write({ method: msg.params.method, params: msg.params.params || {} });
    return;
  }
  if (msg.method === 'thread/compact/start') {
    const tid = msg.params.threadId;
    write({ id: msg.id, result: {} });
    setTimeout(() => {
      write({ method: 'turn/started', params: { threadId: tid, turn: { id: 'turn_cmp_1' } } });
      write({ method: 'item/started', params: { threadId: tid, item: { id: 'it_cmp_1', type: 'contextCompaction' } } });
      write({ method: 'thread/tokenUsage/updated', params: { threadId: tid, tokenUsage: { last: { totalTokens: 150000 } } } });
      setTimeout(() => {
        write({ method: 'item/completed', params: { threadId: tid, item: { id: 'it_cmp_1', type: 'contextCompaction' } } });
        write({ method: 'thread/compacted', params: { threadId: tid } });
        write({ method: 'thread/tokenUsage/updated', params: { threadId: tid, tokenUsage: { last: { totalTokens: 3200 } } } });
        write({ method: 'turn/completed', params: { threadId: tid, turn: { id: 'turn_cmp_1', status: 'completed' } } });
      }, 25);
    }, 25);
    return;
  }
  write({ id: msg.id, result: {} });
});
rl.on('close', () => process.exit(0));
`;

after(() => {
  bindEnginePorts(null);
  QUEUE.length = 0;
  RUNS.clear();
  if (ownTmp) {
    try { fs.rmSync(ownTmp, { recursive: true, force: true }); } catch { /* 清理临时目录忽略 */ }
  }
});

describe("beta04 Codex /compact 全链路修复", () => {
  beforeEach(() => {
    QUEUE.length = 0;
    RUNS.clear();
  });

  it("Test 1: codex-client.mjs addNotificationListener 与 handlers.onNotification 共存、隔离异常并干净退订", async () => {
    const primarySeen = [];
    const tapASeen = [];
    const tapBSeen = [];
    const client = createCodexClient({
      spawnSpec: { command: process.execPath, args: ["-e", MOCK_CODEX_SERVER] },
      onNotification: (method, params) => primarySeen.push({ method, params }),
    });
    try {
      await client.initialize();
      const offThrow = client.addNotificationListener(() => { throw new Error("boom in tap"); });
      const offA = client.addNotificationListener((method, params) => tapASeen.push({ method, params }));
      const offB = client.addNotificationListener((method, params) => tapBSeen.push({ method, params }));

      await client.request("mock/emit", { method: "account/updated", params: { seq: 1 } });
      await new Promise((r) => setTimeout(r, 30));
      assert.equal(primarySeen.length, 1, "既有 handlers.onNotification 绝不可被覆盖");
      assert.equal(tapASeen.length, 1);
      assert.equal(tapBSeen.length, 1);
      assert.equal(tapASeen[0].method, "account/updated");

      // 幂等解绑 tapA 和抛错监听器
      offA();
      offA();
      offThrow();
      await client.request("mock/emit", { method: "account/updated", params: { seq: 2 } });
      await new Promise((r) => setTimeout(r, 30));
      assert.equal(primarySeen.length, 2);
      assert.equal(tapASeen.length, 1, "已解绑监听器不得再收到通知");
      assert.equal(tapBSeen.length, 2, "未解绑监听器应继续收到通知");
      offB();
    } finally {
      client.close({ immediate: true });
    }
  });

  it("Test 2: 异步 thread/compact/start 返回 {} 后完整等待 turn/completed，提取 post=3200 并清理 shard.threadUsageTotals", async () => {
    // 2a. 真实 stdio JSONL 子进程验证不提前返回
    const client = createCodexClient({
      spawnSpec: { command: process.execPath, args: ["-e", MOCK_CODEX_SERVER] },
    });
    try {
      await client.initialize();
      const t0 = Date.now();
      const res = await runCodexCompactOnClient({ client, threadId: "thr_real_async", timeoutMs: 5000 });
      const elapsed = Date.now() - t0;
      assert.equal(res.ok, true);
      assert.equal(res.compacted, true);
      assert.equal(res.post, 3200);
      assert.ok(elapsed >= 35, `应等待异步压缩通知而非立即返回 (elapsed=${elapsed}ms)`);
    } finally {
      client.close({ immediate: true });
    }

    // 2b. 通过 CODEX_ENGINE_PORTS.pool.compactThread 验证等待与 shard.threadUsageTotals 清理 + 跨线程过滤
    let resolved = false;
    const fakeClient = makeFakeAsyncClient({
      onCompact: () => {
        setTimeout(() => {
          fakeClient.emitNotif("turn/started", { threadId: "thr_other", turn: { id: "other_t" } });
          fakeClient.emitNotif("turn/completed", { threadId: "thr_other", turn: { id: "other_t", status: "failed" } });
          fakeClient.emitNotif("turn/started", { threadId: "thr_async_ok", turn: { id: "cmp_t1" } });
          fakeClient.emitNotif("item/started", { threadId: "thr_async_ok", item: { id: "ci1", type: "contextCompaction" } });
          fakeClient.emitNotif("item/completed", { threadId: "thr_async_ok", item: { id: "ci1", type: "contextCompaction" } });
          fakeClient.emitNotif("thread/compacted", { threadId: "thr_async_ok" });
          fakeClient.emitNotif("thread/tokenUsage/updated", { threadId: "thr_async_ok", tokenUsage: { last: { inputTokens: 2800, outputTokens: 400 } } });
          fakeClient.emitNotif("turn/completed", { threadId: "thr_async_ok", turn: { id: "cmp_t1", status: "completed" } });
        }, 30);
        return {};
      },
    });
    const shard = {
      key: "s-async",
      providerKey: "codex-chatgpt",
      authIdentity: "oauth",
      isOAuthShard: true,
      state: "READY",
      activeTurnCount: 0,
      pendingApprovalCount: 0,
      inFlightRpcCount: 0,
      loadedThreads: new Map([["thr_async_ok", "untrusted:default"]]),
      threadUsageTotals: new Map([["thr_async_ok", { inputTokens: 160000, outputTokens: 4000 }]]),
      client: fakeClient,
    };
    const pool = {
      shards: new Map([[shard.key, shard]]),
      sessions: new Map([["thr_async_ok", { shard }]]),
      isPinned: (s) => s.inFlightRpcCount > 0,
      pinRpc: (s) => { s.inFlightRpcCount++; },
      unpinRpc: (s) => { s.inFlightRpcCount = Math.max(0, s.inFlightRpcCount - 1); },
    };

    const p = CODEX_ENGINE_PORTS.pool.compactThread({
      pool,
      sessionId: "thr_async_ok",
      providerId: "codex-chatgpt",
      cwd: CFG.workspace,
      persist: false,
    }).then((r) => { resolved = true; return r; });

    await new Promise((r) => setTimeout(r, 10));
    assert.equal(resolved, false, "RPC 返回 {} 后、turn/completed 到达前绝不可提前 resolve");
    const res = await p;
    assert.equal(res.ok, true);
    assert.equal(res.compacted, true);
    assert.equal(res.post, 3200);
    assert.equal(shard.threadUsageTotals.has("thr_async_ok"), false, "压缩成功后必须清理陈旧 threadUsageTotals");
    assert.equal(fakeClient.notifCount, 0);
    assert.equal(fakeClient.exitCount, 0);
  });

  it("Test 3: 仅在 thread/compacted 之前触发 tokenUsage（压缩前输入规模）且无压缩后用量时，post 必须为 null", async () => {
    assert.equal(extractPositiveTokens(0), null);
    assert.equal(extractPositiveTokens(-5), null);
    assert.equal(extractUsageTokens({ last: { totalTokens: 0 }, total: { totalTokens: 0 } }), null);

    const client = makeFakeAsyncClient({
      onCompact: () => {
        setTimeout(() => {
          client.emitNotif("turn/started", { threadId: "thr_pre_only", turn: { id: "t_pre" } });
          client.emitNotif("item/started", { threadId: "thr_pre_only", item: { id: "c1", type: "contextCompaction" } });
          client.emitNotif("thread/tokenUsage/updated", { threadId: "thr_pre_only", tokenUsage: { last: { totalTokens: 168000 } } });
          client.emitNotif("item/completed", { threadId: "thr_pre_only", item: { id: "c1", type: "contextCompaction" } });
          client.emitNotif("thread/compacted", { threadId: "thr_pre_only" });
          client.emitNotif("turn/completed", { threadId: "thr_pre_only", turn: { id: "t_pre", status: "completed" } });
        }, 15);
        return {};
      },
    });
    const res = await runCodexCompactOnClient({ client, threadId: "thr_pre_only", timeoutMs: 2000 });
    assert.equal(res.ok, true);
    assert.equal(res.compacted, true);
    assert.equal(res.post, null, "绝不可把压缩前 168000 误当 post，也绝不可伪造 0");
    assert.equal(client.notifCount, 0);
  });

  it("Test 4: 异步压缩失败（turn/completed failed/interrupted、non-retryable error）明确返回 ok:false", async () => {
    // 4a. turn/completed status=failed
    const cFail = makeFakeAsyncClient({
      onCompact: () => {
        setTimeout(() => {
          cFail.emitNotif("turn/started", { threadId: "thr_f1", turn: { id: "tf1" } });
          cFail.emitNotif("turn/completed", { threadId: "thr_f1", turn: { id: "tf1", status: "failed", error: { message: "upstream compact failed" } } });
        }, 10);
        return {};
      },
    });
    const rFail = await runCodexCompactOnClient({ client: cFail, threadId: "thr_f1", timeoutMs: 2000 });
    assert.equal(rFail.ok, false);
    assert.equal(rFail.compacted, false);
    assert.match(rFail.error, /upstream compact failed/);

    // 4b. turn/completed status=interrupted
    const cInt = makeFakeAsyncClient({
      onCompact: () => {
        setTimeout(() => {
          cInt.emitNotif("turn/started", { threadId: "thr_f2", turn: { id: "tf2" } });
          cInt.emitNotif("turn/completed", { threadId: "thr_f2", turn: { id: "tf2", status: "interrupted" } });
        }, 10);
        return {};
      },
    });
    const rInt = await runCodexCompactOnClient({ client: cInt, threadId: "thr_f2", timeoutMs: 2000 });
    assert.equal(rInt.ok, false);
    assert.match(rInt.error, /interrupted/i);

    // 4c. non-retryable error without turn/started
    const cErr = makeFakeAsyncClient({
      onCompact: () => {
        setTimeout(() => {
          cErr.emitNotif("error", { threadId: "thr_f3", willRetry: false, error: { message: "compaction rejected by upstream" } });
        }, 10);
        return {};
      },
    });
    const rErr = await runCodexCompactOnClient({ client: cErr, threadId: "thr_f3", timeoutMs: 2000 });
    assert.equal(rErr.ok, false);
    assert.match(rErr.error, /compaction rejected by upstream/);

    // 4d. non-retryable error during turn + turn/completed(completed) without sawCompacted -> still fails
    const cSilent = makeFakeAsyncClient({
      onCompact: () => {
        setTimeout(() => {
          cSilent.emitNotif("turn/started", { threadId: "thr_f4", turn: { id: "tf4" } });
          cSilent.emitNotif("error", { threadId: "thr_f4", willRetry: false, message: "hard compact error" });
          cSilent.emitNotif("turn/completed", { threadId: "thr_f4", turn: { id: "tf4", status: "completed" } });
        }, 10);
        return {};
      },
    });
    const rSilent = await runCodexCompactOnClient({ client: cSilent, threadId: "thr_f4", timeoutMs: 2000 });
    assert.equal(rSilent.ok, false);
    assert.match(rSilent.error, /hard compact error/);
  });

  it("Test 5: quietSettleMs 收敛、进程退出快失败、AbortSignal 取消与超时，所有场景监听均清零", async () => {
    // 5a. thread/compacted without turn/started/completed -> quietSettleMs
    const cQuiet = makeFakeAsyncClient({
      onCompact: () => {
        setTimeout(() => {
          cQuiet.emitNotif("thread/compacted", { threadId: "thr_q1" });
          cQuiet.emitNotif("thread/tokenUsage/updated", { threadId: "thr_q1", tokenUsage: { last: { totalTokens: 4500 } } });
        }, 10);
        return {};
      },
    });
    const rQuiet = await runCodexCompactOnClient({ client: cQuiet, threadId: "thr_q1", quietSettleMs: 50, timeoutMs: 2000 });
    assert.equal(rQuiet.ok, true);
    assert.equal(rQuiet.post, 4500);
    assert.equal(cQuiet.notifCount, 0);
    assert.equal(cQuiet.exitCount, 0);

    // 5b. client.onExit fails fast with CODEX_EXITED
    const cExit = makeFakeAsyncClient({
      onCompact: () => {
        setTimeout(() => cExit.emitExit({ code: 137, signal: "SIGKILL" }), 15);
        return {};
      },
    });
    const rExit = await runCodexCompactOnClient({ client: cExit, threadId: "thr_e1", timeoutMs: 2000 });
    assert.equal(rExit.ok, false);
    assert.match(rExit.error, /CODEX_EXITED/);
    assert.equal(cExit.notifCount, 0);
    assert.equal(cExit.exitCount, 0);

    // 5c. AbortSignal cancels cleanly and sends best-effort turnInterrupt
    const ac = new AbortController();
    const cAbort = makeFakeAsyncClient({
      onCompact: () => {
        setTimeout(() => {
          cAbort.emitNotif("turn/started", { threadId: "thr_a1", turn: { id: "turn_ab_1" } });
          ac.abort();
        }, 15);
        return {};
      },
    });
    const rAbort = await runCodexCompactOnClient({ client: cAbort, threadId: "thr_a1", signal: ac.signal, timeoutMs: 2000 });
    assert.equal(rAbort.ok, false);
    assert.equal(rAbort.error, "aborted");
    assert.deepEqual(cAbort.interrupts, [{ threadId: "thr_a1", turnId: "turn_ab_1" }]);
    assert.equal(cAbort.notifCount, 0);
    assert.equal(cAbort.exitCount, 0);

    // 5d. Timeout fails with CODEX_COMPACT_TIMEOUT
    const cTo = makeFakeAsyncClient({ onCompact: () => ({}) });
    const rTo = await runCodexCompactOnClient({ client: cTo, threadId: "thr_to1", timeoutMs: 70 });
    assert.equal(rTo.ok, false);
    assert.match(rTo.error, /CODEX_COMPACT_TIMEOUT/);
    assert.equal(cTo.notifCount, 0);
    assert.equal(cTo.exitCount, 0);
  });

  it("Test 6: 第三方厂商冷启 compactCodexThread 向 acquireShard 传递 modelProvider='codex-relay' 与 modelAutoCompactTokenLimit", async () => {
    const up = await listenServer((_req, res) => { res.writeHead(200); res.end("{}"); });
    const providerId = "gpt-6.2-sol";
    let acquiredArgs = null;
    try {
      const coldPool = {
        shards: new Map(),
        sessions: new Map(),
        async acquireShard(opts) {
          acquiredArgs = opts;
          return {
            key: "cold-sol",
            loadedThreads: new Map(),
            client: {
              isAlive: () => true,
              threadResume: async (p) => ({ thread: { id: p?.threadId }, approvalPolicy: p?.approvalPolicy, approvalsReviewer: p?.approvalsReviewer, sandbox: p?.sandbox, cwd: p?.cwd }),
              threadCompact: async () => ({ postTokens: 2400 }),
            },
          };
        },
        releaseShard() {},
      };
      const res = await CODEX_ENGINE_PORTS.pool.compactThread({
        pool: coldPool,
        sessionId: "thr_sol_cold",
        provider: { id: providerId, baseUrl: up.baseUrl, wireApi: "responses", custom: true, login: false, defaultModel: "gpt-6.2-sol" },
        apiKey: "sk-sol-compact-test",
        model: "gpt-6.2-sol",
        cwd: CFG.workspace,
        persist: false,
      });
      assert.equal(res.ok, true);
      assert.equal(res.post, 2400);
      assert.equal(acquiredArgs?.modelProvider, "codex-relay", "冷启第三方厂商必须传递 modelProvider='codex-relay'");
      assert.equal(acquiredArgs?.providerConfig?.id, "codex-relay");
      assert.equal(acquiredArgs?.isOAuthShard, false);
      assert.equal(typeof acquiredArgs?.modelAutoCompactTokenLimit, "number");
    } finally {
      await closeCodexIngress(providerId, { immediate: true });
      await up.close();
    }
  });

  it("Test 7: run.mjs 手动 /compact 读取历史 preCtx、发出准确 compacted 事件（绝不发 0→0），并持久化 compact_boundary + isCompactNotice", async () => {
    const sidKnown = `thr_b04_known_${Date.now()}`;
    const sidUnknownPost = `thr_b04_nopost_${Date.now()}`;
    const sidNoFile = `thr_b04_nofile_${Date.now()}`;

    // 7a. 写入已有会话 JSONL（context_tokens=48200），手动 /compact 拿到 post=3200
    persistCodexTurn({
      cwd: CFG.workspace,
      sessionId: sidKnown,
      userText: "分析一下压缩逻辑",
      assistantText: "已完成分析。",
      model: "gpt-5.4",
      usage: { input_tokens: 48000, output_tokens: 200, context_tokens: 48200 },
    });
    const knownFile = codexSessionFile(CFG.workspace, sidKnown);
    assert.equal(await latestContextTokens(knownFile), 48200);

    // 7b. 写入另一条会话 JSONL（context_tokens=64000），手动 /compact 后 post=null
    persistCodexTurn({
      cwd: CFG.workspace,
      sessionId: sidUnknownPost,
      userText: "继续排查",
      assistantText: "好的。",
      model: "gpt-5.4",
      usage: { input_tokens: 63500, output_tokens: 500, context_tokens: 64000 },
    });
    const noPostFile = codexSessionFile(CFG.workspace, sidUnknownPost);
    assert.equal(await latestContextTokens(noPostFile), 64000);

    let nextPost = 3200;
    const events = [];
    const offBus = onPublish((ev) => events.push(ev));

    rebindPorts({
      ...CODEX_ENGINE_PORTS,
      pool: {
        ...CODEX_ENGINE_PORTS.pool,
        compactThread: async (opts) => {
          const fakeClient = makeFakeAsyncClient({
            onCompact: () => {
              setTimeout(() => {
                fakeClient.emitNotif("turn/started", { threadId: opts.sessionId, turn: { id: "tc_run" } });
                fakeClient.emitNotif("thread/compacted", { threadId: opts.sessionId });
                if (nextPost != null) {
                  fakeClient.emitNotif("thread/tokenUsage/updated", { threadId: opts.sessionId, tokenUsage: { last: { totalTokens: nextPost } } });
                }
                fakeClient.emitNotif("turn/completed", { threadId: opts.sessionId, turn: { id: "tc_run", status: "completed" } });
              }, 10);
              return {};
            },
          });
          return await CODEX_ENGINE_PORTS.pool.compactThread({ ...opts, client: fakeClient });
        },
      },
    });

    try {
      // 执行 7a：known pre (48200) -> known post (3200)
      nextPost = 3200;
      await startRun({ id: "r_b04_known", message: "/compact", sessionId: sidKnown, cwd: CFG.workspace, at: Date.now() });
      const evKnown = events.find((e) => e.type === "compacted" && e.runId === "r_b04_known");
      const endKnown = events.find((e) => e.type === "run_end" && e.runId === "r_b04_known");
      assert.ok(evKnown, "应发出 compacted 事件");
      assert.equal(evKnown.pre, 48200);
      assert.equal(evKnown.post, 3200);
      assert.equal(endKnown?.resultText, "", "无摘要时不应输出冗余英文 Context compacted. 气泡");

      // 回读 JSONL：latestContextTokens 与 readSessionPage 必须命中 3200 和中文压缩提示条
      assert.equal(await latestContextTokens(knownFile), 3200);
      const pageKnown = await readSessionPage(knownFile, { limit: 20, includeTailMeta: true });
      assert.equal(pageKnown.contextTokens, 3200);
      const noteKnown = pageKnown.items.find((x) => x.role === "note" && x.compact === true);
      assert.ok(noteKnown, "readSessionPage 应还原 compact 提示条");
      assert.match(noteKnown.text, /上下文已压缩：48,200 → 3,200 tokens/);

      // 执行 7b：known pre (64000) -> unknown post (null)
      nextPost = null;
      await startRun({ id: "r_b04_nopost", message: "/compact", sessionId: sidUnknownPost, cwd: CFG.workspace, at: Date.now() });
      const evNoPost = events.find((e) => e.type === "compacted" && e.runId === "r_b04_nopost");
      assert.ok(evNoPost);
      assert.equal(evNoPost.pre, 64000);
      assert.equal(Object.hasOwn(evNoPost, "post"), false, "未知 post 不得发出 post: 0");

      // 回读 JSONL：latestContextTokens 必须停在 compact_boundary 并返回 null（绝不跨边界读回陈旧 64000）
      assert.equal(await latestContextTokens(noPostFile), null);
      const pageNoPost = await readSessionPage(noPostFile, { limit: 20, includeTailMeta: true });
      assert.equal(pageNoPost.contextTokens, null);
      const noteNoPost = pageNoPost.items.find((x) => x.role === "note" && x.compact === true);
      assert.equal(noteNoPost?.text, "上下文已压缩");

      // 执行 7c：无历史文件 + post=null -> 不发 pre/post，且 onlyIfExists=true 不建孤儿文件
      nextPost = null;
      await startRun({ id: "r_b04_nofile", message: "/compact", sessionId: sidNoFile, cwd: CFG.workspace, at: Date.now() });
      const evNoFile = events.find((e) => e.type === "compacted" && e.runId === "r_b04_nofile");
      assert.ok(evNoFile);
      assert.equal(Object.hasOwn(evNoFile, "pre"), false);
      assert.equal(Object.hasOwn(evNoFile, "post"), false);
      assert.equal(findExistingCodexSessionFile(sidNoFile), null, "不存在会话文件时不应新建孤儿 JSONL");

      // 显式验证 persistCodexCompactRecord 返回 false（onlyIfExists=true）
      assert.equal(persistCodexCompactRecord({ cwd: CFG.workspace, sessionId: sidNoFile, preTokens: 0, postTokens: null, onlyIfExists: true }), false);
    } finally {
      offBus();
      try { fs.rmSync(knownFile, { force: true }); } catch { /* 清理测试会话文件忽略 */ }
      try { fs.rmSync(noPostFile, { force: true }); } catch { /* 清理测试会话文件忽略 */ }
    }
  });

  it("Test 8: ui-blocks.js 永不渲染 '0 → 0 tokens'，codex-proxy-compact.mjs 400 compact 不支持降级 Chat 并透传 401/429", async () => {
    // 8a. ui-blocks.js liveHandleCompaction 防御
    const uiMod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
    const renderCompactText = (ev) => {
      const st = uiMod.createLiveTurnState("thr_ui_cmp", "r_ui_1");
      uiMod.reduceLiveEvent(st, { type: "run_start", runId: "r_ui_1", sessionId: "thr_ui_cmp" });
      const patches = uiMod.reduceLiveEvent(st, ev);
      const texts = [];
      for (const p of patches) {
        if (p.type === "patch_blocks" && Array.isArray(p.blocks)) {
          for (const b of p.blocks) if (b.type === "note") texts.push(b.text);
        }
        if (p.type === "update_block" && p.patch?.text) texts.push(p.patch.text);
      }
      return texts.at(-1) || "";
    };

    assert.equal(renderCompactText({ type: "compacted", pre: 0, post: 0 }), "上下文已压缩");
    assert.equal(renderCompactText({ type: "compacted", post: 0 }), "上下文已压缩");
    assert.equal(renderCompactText({ type: "compacted" }), "上下文已压缩");
    assert.equal(renderCompactText({ type: "compacted", pre: 48200, post: 3200 }), "上下文已压缩：48,200 → 3,200 tokens");
    assert.equal(renderCompactText({ type: "compacted", post: 3200 }), "上下文已压缩：3,200 tokens");

    // 8b. codex-proxy-compact.mjs 400 compact endpoint not supported -> 降级 Chat，但 401/429/model_not_found 照常透传
    let compactBehavior = "400_unsupported";
    const up = await listenServer(async (req, res) => {
      const body = await readJsonBody(req);
      if (req.url === "/v1/responses/compact") {
        if (compactBehavior === "400_unsupported") {
          res.writeHead(400, { "content-type": "application/json" });
          res.end(JSON.stringify({ error: { message: "compact endpoint not supported on this relay" } }));
          return;
        }
        if (compactBehavior === "401_auth") {
          res.writeHead(401, { "content-type": "application/json" });
          res.end(JSON.stringify({ error: { code: "invalid_api_key", message: "Invalid API key" } }));
          return;
        }
        if (compactBehavior === "429_rate") {
          res.writeHead(429, { "content-type": "application/json" });
          res.end(JSON.stringify({ error: { code: "rate_limit_exceeded", message: "Too many requests" } }));
          return;
        }
        if (compactBehavior === "400_model_not_found") {
          res.writeHead(400, { "content-type": "application/json" });
          res.end(JSON.stringify({ error: { code: "model_not_found", message: "model_not_found for compact" } }));
          return;
        }
      }
      if (req.url === "/v1/chat/completions") {
        res.writeHead(200, { "content-type": "application/json" });
        res.end(JSON.stringify({
          choices: [{ index: 0, message: { role: "assistant", content: `chat-fallback:${body.model}` }, finish_reason: "stop" }],
          usage: { prompt_tokens: 120, completion_tokens: 30, total_tokens: 150 },
        }));
        return;
      }
      res.writeHead(404);
      res.end();
    });

    clearResponsesFallbackCache();
    const proxy = await createCodexProxyServer({
      baseUrl: up.baseUrl,
      apiKey: "sk-cmp-400",
      wireApi: "responses",
      model: "gpt-6.2-sol",
      allowLoopback: true,
      registerGlobal: false,
    });
    const sampleInput = [{ type: "message", role: "user", content: [{ type: "input_text", text: "summarize please" }] }];
    try {
      // 401 必须原样透传（绝不降级吞掉鉴权错误）
      compactBehavior = "401_auth";
      const r401 = await httpPostJson(proxy.port, "/v1/responses/compact", proxy.token, { model: "gpt-6.2-sol", input: sampleInput });
      assert.equal(r401.status, 401);

      // 429 必须原样透传
      compactBehavior = "429_rate";
      const r429 = await httpPostJson(proxy.port, "/v1/responses/compact", proxy.token, { model: "gpt-6.2-sol", input: sampleInput });
      assert.equal(r429.status, 429);

      // 400 model_not_found 必须原样透传
      compactBehavior = "400_model_not_found";
      const rMnf = await httpPostJson(proxy.port, "/v1/responses/compact", proxy.token, { model: "gpt-6.2-sol", input: sampleInput });
      assert.equal(rMnf.status, 400);

      // 400 compact endpoint not supported -> 降级 Chat 摘要压缩并 返回 200 response.compaction
      compactBehavior = "400_unsupported";
      const rFb = await httpPostJson(proxy.port, "/v1/responses/compact", proxy.token, { model: "gpt-6.2-sol", input: sampleInput });
      assert.equal(rFb.status, 200);
      const fbJson = JSON.parse(rFb.text);
      assert.equal(fbJson.object, "response.compaction");
      assert.equal(fbJson.output[0].content[0].text, "chat-fallback:gpt-6.2-sol");
    } finally {
      clearResponsesFallbackCache();
      await proxy.close();
      await up.close();
    }
  });

  it("Test 9 (P1-1 + P2-2): compactCodexThread 落盘后重封签（零误报篡改），且绝不洗白已篡改会话，数字使用 en-US 逗号", async () => {
    const sidClean = `thr_b04_seal_clean_${Date.now()}`;
    const sidDirty = `thr_b04_seal_dirty_${Date.now()}`;
    const cleanFile = codexSessionFile(CFG.workspace, sidClean);
    const dirtyFile = codexSessionFile(CFG.workspace, sidDirty);
    try {
      // 9a. 正常已封签会话压缩后必须 reseal -> checkSession === null
      persistCodexTurn({
        cwd: CFG.workspace,
        sessionId: sidClean,
        userText: "测试封签",
        assistantText: "封签正常。",
        model: "gpt-5.4",
        usage: { input_tokens: 48000, output_tokens: 200, context_tokens: 48200 },
      });
      sealSession(sidClean, cleanFile);
      assert.equal(checkSession(sidClean, cleanFile), null, "压缩前应为干净封签");

      const fakeClean = makeFakeAsyncClient({
        onCompact: () => {
          setTimeout(() => {
            fakeClean.emitNotif("turn/started", { threadId: sidClean, turn: { id: "t_clean" } });
            fakeClean.emitNotif("thread/compacted", { threadId: sidClean });
            fakeClean.emitNotif("thread/tokenUsage/updated", { threadId: sidClean, tokenUsage: { last: { totalTokens: 3200 } } });
            fakeClean.emitNotif("turn/completed", { threadId: sidClean, turn: { id: "t_clean", status: "completed" } });
          }, 5);
          return {};
        },
      });
      const rClean = await CODEX_ENGINE_PORTS.pool.compactThread({
        sessionId: sidClean,
        cwd: CFG.workspace,
        preCompactCtx: 48200,
        client: fakeClean,
      });
      assert.equal(rClean.ok, true);
      assert.equal(checkSession(sidClean, cleanFile), null, "压缩落盘重封签后 checkSession 必须仍为 null（零误报）");
      const rawLines = fs.readFileSync(cleanFile, "utf8").trim().split("\n").map((l) => JSON.parse(l));
      const notice = rawLines.find((e) => e.isCompactNotice === true);
      assert.equal(notice?.message?.content?.[0]?.text, "上下文已压缩：48,200 → 3,200 tokens");

      // 9b. 压缩前已被外部篡改的会话 -> resealAfterEdit 绝不洗白
      persistCodexTurn({
        cwd: CFG.workspace,
        sessionId: sidDirty,
        userText: "将被篡改的会话",
        assistantText: "原始回复。",
        model: "gpt-5.4",
        usage: { input_tokens: 10000, output_tokens: 100, context_tokens: 10100 },
      });
      sealSession(sidDirty, dirtyFile);
      fs.appendFileSync(dirtyFile, JSON.stringify({ type: "user", uuid: "tamper-1", sessionId: sidDirty, message: { role: "user", content: "tampered" } }) + "\n");
      assert.equal(checkSession(sidDirty, dirtyFile), "edited", "外部修改后应检出 edited");

      const fakeDirty = makeFakeAsyncClient({
        onCompact: () => {
          setTimeout(() => {
            fakeDirty.emitNotif("turn/started", { threadId: sidDirty, turn: { id: "t_dirty" } });
            fakeDirty.emitNotif("thread/compacted", { threadId: sidDirty });
            fakeDirty.emitNotif("thread/tokenUsage/updated", { threadId: sidDirty, tokenUsage: { last: { totalTokens: 1500 } } });
            fakeDirty.emitNotif("turn/completed", { threadId: sidDirty, turn: { id: "t_dirty", status: "completed" } });
          }, 5);
          return {};
        },
      });
      const rDirty = await CODEX_ENGINE_PORTS.pool.compactThread({
        sessionId: sidDirty,
        cwd: CFG.workspace,
        preCompactCtx: 10100,
        client: fakeDirty,
      });
      assert.equal(rDirty.ok, true);
      assert.equal(checkSession(sidDirty, dirtyFile), "edited", "压缩重封签绝不得洗白原本已篡改的会话");
    } finally {
      try { fs.rmSync(cleanFile, { force: true }); } catch { /* 清理测试会话文件忽略 */ }
      try { fs.rmSync(dirtyFile, { force: true }); } catch { /* 清理测试会话文件忽略 */ }
    }
  });

  it("Test 10 (P1-2): extractUsageTokens 当 last 存在但为 0 时绝不回退累计 total", () => {
    assert.equal(
      extractUsageTokens({ last: { totalTokens: 0, inputTokens: 0, outputTokens: 0 }, total: { totalTokens: 482000 } }),
      null,
      "last 为 0 时绝不能回退到 lifetime cumulative total",
    );
    assert.equal(
      extractUsageTokens({ last: { total_tokens: 0 }, total: { input_tokens: 300000, output_tokens: 50000 } }),
      null,
    );
    assert.equal(
      extractUsageTokens({ last: { inputTokens: 1200, outputTokens: 300 }, total: { totalTokens: 482000 } }),
      1500,
    );
    assert.equal(
      extractUsageTokens({ total: { totalTokens: 5200 } }),
      5200,
      "缺少 last 时仍可回退 total",
    );
  });

  it("Test 11 (P1-3): /compact 超时或中止时发送 turnInterrupt、标记驱逐毒化分片，且预中止零冷启动", async () => {
    // 11a. 超时触发 best-effort turnInterrupt、返回 turnActiveOnExit: true 并驱逐分片
    const cTimeout = makeFakeAsyncClient({
      onCompact: () => {
        setTimeout(() => {
          cTimeout.emitNotif("turn/started", { threadId: "thr_poison_to", turn: { id: "turn_hung_1" } });
        }, 5);
        return {};
      },
    });
    const toShard = {
      key: "s_to",
      state: "READY",
      client: cTimeout,
      loadedThreads: new Map([["thr_poison_to", Date.now()]]),
      inFlightRpcCount: 0,
      activeTurnCount: 0,
      pendingApprovalCount: 0,
    };
    let evictedTo = false;
    const toPool = {
      shards: new Map([["s_to", toShard]]),
      sessions: new Map([["thr_poison_to", { shard: toShard }]]),
      isPinned: (s) => s.inFlightRpcCount > 0,
      pinRpc: (s) => { s.inFlightRpcCount++; },
      unpinRpc: (s) => {
        s.inFlightRpcCount = Math.max(0, s.inFlightRpcCount - 1);
        if (s.inFlightRpcCount === 0 && (s.forceCloseOnRelease || s.evictOnRelease)) {
          evictedTo = true;
          toPool.shards.delete(s.key);
        }
      },
    };
    const rTo = await CODEX_ENGINE_PORTS.pool.compactThread({
      pool: toPool,
      sessionId: "thr_poison_to",
      timeoutMs: 60,
      persist: false,
    });
    assert.equal(rTo.ok, false);
    assert.match(rTo.error, /CODEX_COMPACT_TIMEOUT/);
    assert.equal(rTo.turnActiveOnExit, true);
    assert.deepEqual(cTimeout.interrupts, [{ threadId: "thr_poison_to", turnId: "turn_hung_1" }]);
    assert.equal(toShard.forceCloseOnRelease, true);
    assert.equal(toShard.evictReason, "compact_incomplete");
    assert.equal(evictedTo, true, "超时毒化分片必须在 unpinRpc 时立即驱逐");

    // 11b. 中途 Abort 同样标记驱逐分片
    const acMid = new AbortController();
    const cMid = makeFakeAsyncClient({
      onCompact: () => {
        setTimeout(() => {
          cMid.emitNotif("turn/started", { threadId: "thr_poison_ab", turn: { id: "turn_ab_1" } });
          acMid.abort();
        }, 10);
        return {};
      },
    });
    const abShard = {
      key: "s_ab",
      state: "READY",
      client: cMid,
      loadedThreads: new Map([["thr_poison_ab", Date.now()]]),
      inFlightRpcCount: 0,
      activeTurnCount: 0,
      pendingApprovalCount: 0,
    };
    let evictedAb = false;
    const abPool = {
      shards: new Map([["s_ab", abShard]]),
      sessions: new Map([["thr_poison_ab", { shard: abShard }]]),
      isPinned: (s) => s.inFlightRpcCount > 0,
      pinRpc: (s) => { s.inFlightRpcCount++; },
      unpinRpc: (s) => {
        s.inFlightRpcCount = Math.max(0, s.inFlightRpcCount - 1);
        if (s.inFlightRpcCount === 0 && (s.forceCloseOnRelease || s.evictOnRelease)) {
          evictedAb = true;
          abPool.shards.delete(s.key);
        }
      },
    };
    const rAb = await CODEX_ENGINE_PORTS.pool.compactThread({
      pool: abPool,
      sessionId: "thr_poison_ab",
      signal: acMid.signal,
      persist: false,
    });
    assert.equal(rAb.ok, false);
    assert.equal(rAb.error, "aborted");
    assert.equal(rAb.turnActiveOnExit, true);
    assert.equal(abShard.forceCloseOnRelease, true);
    assert.equal(abShard.evictReason, "compact_incomplete");
    assert.equal(evictedAb, true, "中止毒化分片必须在 unpinRpc 时立即驱逐");

    // 11c. 已中止请求不得触发冷启动 acquireShard
    let acquireCalled = 0;
    const coldPool = {
      shards: new Map(),
      sessions: new Map(),
      async acquireShard() { acquireCalled++; throw new Error("should not cold-start"); },
      releaseShard() {},
    };
    const acPre = new AbortController();
    acPre.abort();
    const rPre = await CODEX_ENGINE_PORTS.pool.compactThread({
      pool: coldPool,
      sessionId: "thr_pre_aborted",
      signal: acPre.signal,
      persist: false,
    });
    assert.equal(rPre.ok, false);
    assert.equal(rPre.error, "aborted");
    assert.equal(acquireCalled, 0, "预中止 compactCodexThread 绝不得触发冷启动");
  });

  it("Test 12 (P1-4 + B-P1-2): run.mjs /compact 失败不重复渲染、用户中止与预中止竞态安全，ui-blocks.js 结算压缩提示条", async () => {
    const events = [];
    const offBus = onPublish((ev) => events.push(ev));
    const uiMod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
    let compactMode = "fail";
    let compactCalls = 0;

    rebindPorts({
      ...CODEX_ENGINE_PORTS,
      pool: {
        ...CODEX_ENGINE_PORTS.pool,
        compactThread: async (opts) => {
          compactCalls++;
          if (compactMode === "fail") {
            return { ok: false, compacted: false, threadId: opts.sessionId, error: "CODEX_COMPACT_TIMEOUT: timed out" };
          }
          if (compactMode === "abort_mid") {
            return await new Promise((resolve) => {
              const finish = () => resolve({ ok: false, compacted: false, threadId: opts.sessionId, error: "aborted", turnActiveOnExit: true });
              if (opts.signal?.aborted) return finish();
              opts.signal?.addEventListener("abort", finish, { once: true });
            });
          }
          return { ok: true, compacted: true, threadId: opts.sessionId, post: 1000, summary: "" };
        },
      },
    });

    try {
      // 12a. /compact 失败：emit error 且 run_end.resultText === ""（绝不重复成正文）
      compactMode = "fail";
      await startRun({ id: "r_b04_fail", message: "/compact", sessionId: "thr_fail_1", cwd: CFG.workspace, at: Date.now() });
      const failErrs = events.filter((e) => e.runId === "r_b04_fail" && e.type === "error");
      const failEnd = events.find((e) => e.runId === "r_b04_fail" && e.type === "run_end");
      assert.equal(failErrs.length, 1);
      assert.match(failErrs[0].message, /CODEX_COMPACT_TIMEOUT/);
      assert.equal(failEnd?.failed, true);
      assert.equal(failEnd?.resultText, "", "failLocal 不得把错误文案塞进 resultText 导致重复渲染");

      // 12b. /compact 用户中途 abort：不发 error，run_end.aborted === true
      compactMode = "abort_mid";
      const midPromise = startRun({ id: "r_b04_abort_mid", message: "/compact", sessionId: "thr_abort_mid", cwd: CFG.workspace, at: Date.now() });
      await new Promise((r) => setTimeout(r, 15));
      const midRun = RUNS.get("r_b04_abort_mid");
      assert.ok(midRun, "中途应处于运行态");
      abortRun(midRun, { hold: false, userStopped: true });
      await midPromise;
      const midErrs = events.filter((e) => e.runId === "r_b04_abort_mid" && e.type === "error");
      const midEnds = events.filter((e) => e.runId === "r_b04_abort_mid" && e.type === "run_end");
      assert.equal(midErrs.length, 0, "用户主动中止 /compact 不应发出 error 事件");
      assert.equal(midEnds.length, 1, "只应发一次 run_end");
      assert.equal(midEnds[0].aborted, true);
      assert.equal(Boolean(midEnds[0].failed), false);

      // 12c. 预中止竞态（preSpawn 期间读取大 JSONL 文件前触发 abortRun）：不发 compacting、不调 compactThread、不重复 endRun
      const sidPreRace = `thr_pre_race_${Date.now()}`;
      const preRaceFile = codexSessionFile(CFG.workspace, sidPreRace);
      try {
        persistCodexTurn({
          cwd: CFG.workspace,
          sessionId: sidPreRace,
          userText: "pre-abort test",
          assistantText: "ok",
          usage: { input_tokens: 1000, output_tokens: 100, context_tokens: 1100 },
        });
        const callsBefore = compactCalls;
        const prePromise = startRun({ id: "r_b04_pre_abort", message: "/compact", sessionId: sidPreRace, cwd: CFG.workspace, at: Date.now() });
        const preRun = RUNS.get("r_b04_pre_abort");
        assert.ok(preRun && preRun.preSpawn === true, "等待 latestContextTokens 期间应仍处于 preSpawn=true");
        abortRun(preRun, { hold: false, userStopped: true });
        await prePromise;
        assert.equal(compactCalls, callsBefore, "preSpawn 中止后绝不得调用 compactThread");
        assert.equal(events.filter((e) => e.runId === "r_b04_pre_abort" && e.type === "compacting").length, 0);
        assert.equal(events.filter((e) => e.runId === "r_b04_pre_abort" && e.type === "run_end").length, 1, "绝不得重复 endRun");
      } finally {
        try { fs.rmSync(preRaceFile, { force: true }); } catch { /* 清理测试文件忽略 */ }
      }

      // 12d. ui-blocks.js：失败与中止均就地更新 "正在压缩上下文…" 且不重复错误正文；已完成压缩不被后续失败覆盖
      const runUiSeq = (seq) => {
        const st = uiMod.createLiveTurnState("thr_ui_settle", "r_ui_s");
        const all = [];
        for (const ev of seq) all.push(...uiMod.reduceLiveEvent(st, ev));
        return { st, patches: all };
      };
      const uiFail = runUiSeq([
        { type: "run_start", runId: "r_ui_s", sessionId: "thr_ui_settle", text: "/compact" },
        { type: "compacting", trigger: "manual" },
        { type: "error", message: "CODEX_COMPACT_TIMEOUT: timed out" },
        { type: "run_end", localCommand: "compact", resultText: "", failed: true },
      ]);
      const failCmpUpdates = uiFail.patches.filter((p) => p.type === "update_block" && p.patch?.kind === "compact");
      assert.equal(failCmpUpdates.at(-1)?.patch?.text, "上下文压缩失败");
      assert.equal(uiFail.st.cmpGen, 1);
      const dupTextBlocks = uiFail.patches.filter((p) =>
        p.type === "patch_blocks" && p.blocks?.some((b) => b.type === "text" && String(b.text || "").includes("CODEX_COMPACT_TIMEOUT")),
      );
      assert.equal(dupTextBlocks.length, 0, "错误文案不得重复渲染为助手正文");

      const uiAbort = runUiSeq([
        { type: "run_start", runId: "r_ui_s", sessionId: "thr_ui_settle", text: "/compact" },
        { type: "compacting", trigger: "manual" },
        { type: "run_end", localCommand: "compact", resultText: "", aborted: true },
      ]);
      const abCmpUpdates = uiAbort.patches.filter((p) => p.type === "update_block" && p.patch?.kind === "compact");
      assert.equal(abCmpUpdates.at(-1)?.patch?.text, "上下文压缩已中断");
      assert.equal(uiAbort.st.cmpGen, 1);

      const uiDoneThenFail = runUiSeq([
        { type: "run_start", runId: "r_ui_s", sessionId: "thr_ui_settle", text: "/compact" },
        { type: "compacting", trigger: "manual" },
        { type: "compacted", pre: 48200, post: 3200 },
        { type: "run_end", failed: true },
      ]);
      const doneUpdates = uiDoneThenFail.patches.filter((p) => p.type === "update_block" && p.patch?.kind === "compact");
      assert.equal(doneUpdates.at(-1)?.patch?.text, "上下文已压缩：48,200 → 3,200 tokens", "已完成压缩的提示条不得被后续 run_end 覆盖");
    } finally {
      offBus();
    }
  });

  it("Test 13 (P1-5): isCompactNotice 不清零 latestTurnStats，且 deleteMessage 删回复时不删压缩提示条", async () => {
    const sid = `thr_b04_p15_${Date.now()}`;
    const file = codexSessionFile(CFG.workspace, sid);
    try {
      persistCodexTurn({
        cwd: CFG.workspace,
        sessionId: sid,
        userText: "请保留轮次统计和压缩提示条",
        assistantText: "这是压缩前的真实回答。",
        model: "gpt-5.4",
        durationMs: 4321,
        usage: { input_tokens: 48000, output_tokens: 777, context_tokens: 48777 },
      });
      assert.equal(
        persistCodexCompactRecord({
          cwd: CFG.workspace,
          sessionId: sid,
          preTokens: 48777,
          postTokens: 3200,
          onlyIfExists: true,
        }),
        true,
      );

      // 13a. latestTurnStats 必须跳过 isCompactNotice，保留上一条真实回复的耗时与输出 token
      const stats = await latestTurnStats(file);
      assert.equal(stats.durationMs, 4321, "压缩提示条不得清零上一轮耗时");
      assert.equal(stats.outputTokens, 777, "压缩提示条不得清零上一轮输出 token");
      assert.equal(await latestContextTokens(file), 3200, "latestContextTokens 仍应返回压缩后上下文");

      // 13b. deleteMessage 删除该轮助手回复时，必须同时保留 compact_boundary 与 isCompactNotice
      const delRes = deleteMessage(sid, "请保留轮次统计和压缩提示条", 0, "assistant");
      assert.equal(delRes.ok, true, `deleteMessage 应成功：${JSON.stringify(delRes)}`);
      const remaining = fs.readFileSync(file, "utf8").trim().split("\n").map((l) => JSON.parse(l));
      assert.equal(
        remaining.some((e) => e.type === "assistant" && !e.isCompactNotice),
        false,
        "普通助手回复应已被删除",
      );
      assert.equal(
        remaining.some((e) => e.type === "system" && e.subtype === "compact_boundary"),
        true,
        "compact_boundary 必须被保留",
      );
      assert.equal(
        remaining.some((e) => e.isCompactNotice === true),
        true,
        "isCompactNotice 必须随 compact_boundary 一同保留，不得留孤儿边界",
      );
    } finally {
      try { fs.rmSync(file, { force: true }); } catch { /* 清理测试会话文件忽略 */ }
    }
  });
});
