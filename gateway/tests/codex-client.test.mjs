import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1") {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-client-test-")));
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(ownTmp, "home");
  process.env.CCAPP_WORKSPACE = path.join(ownTmp, "work");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}

const {
  createCodexClient,
  isPidAlive,
  resolveCodexSpawnSpec,
} = await import("../gw/codex-client.mjs");

after(() => {
  if (ownTmp) {
    try { fs.rmSync(ownTmp, { recursive: true, force: true }); } catch { /* 清理测试临时目录失败可忽略 */ }
  }
});

// 内置极简 JSONL Mock App-Server（校验省略 jsonrpc、保持 stdin 打开、双向 RPC）
const MOCK_SERVER_SCRIPT = `
const readline = require('node:readline');
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
const received = [];
let sawJsonrpcKey = false;
let initializedNotif = false;
const write = (o) => process.stdout.write(JSON.stringify(o) + '\\n');
let srvReqId = 9000;
const srvReplies = new Map();

rl.on('line', (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if ('jsonrpc' in msg) sawJsonrpcKey = true;
  if (msg.id !== undefined && msg.method === undefined) {
    srvReplies.set(msg.id, msg);
    return;
  }
  received.push(msg);
  if (msg.method === 'initialized') {
    initializedNotif = true;
    return;
  }
  if (msg.method === 'initialize') {
    write({ id: msg.id, result: { userAgent: 'mock-codex/0.178.0', capabilitiesReceived: msg.params?.capabilities } });
    return;
  }
  if (msg.method === 'thread/start') {
    write({ id: msg.id, result: { thread: { id: 'thr_mock_1' }, approvalPolicy: 'untrusted' } });
    write({ method: 'thread/started', params: { thread: { id: 'thr_mock_1' } } });
    return;
  }
  if (msg.method === 'thread/revert') {
    if (!msg.params?.beforeTurnId) {
      write({ id: msg.id, error: { code: -32600, message: 'missing field beforeTurnId' } });
    } else {
      write({ id: msg.id, result: { ok: true, beforeTurnId: msg.params.beforeTurnId } });
    }
    return;
  }
  if (msg.method === 'turn/start') {
    const reqId = srvReqId++;
    write({
      id: reqId,
      method: 'item/fileChange/requestApproval',
      params: { threadId: msg.params.threadId, turnId: 'turn_1', itemId: 'item_fc_1', reason: 'patch' },
    });
    const check = setInterval(() => {
      if (srvReplies.has(reqId)) {
        clearInterval(check);
        const rep = srvReplies.get(reqId);
        write({ id: msg.id, result: { turn: { id: 'turn_1' }, approvalReply: rep.result, sawJsonrpcKey, initializedNotif } });
      }
    }, 10);
    return;
  }
  if (msg.method === 'mock/askClient') {
    const reqId = srvReqId++;
    write({ id: reqId, method: msg.params.serverMethod, params: msg.params.serverParams || {} });
    const check = setInterval(() => {
      if (srvReplies.has(reqId)) {
        clearInterval(check);
        const rep = srvReplies.get(reqId);
        write({ id: msg.id, result: { reply: rep, sawJsonrpcKey } });
      }
    }, 10);
    return;
  }
  if (msg.method === 'mock/inspect') {
    write({ id: msg.id, result: { sawJsonrpcKey, initializedNotif, methods: received.map((r) => r.method) } });
    return;
  }
  write({ id: msg.id, result: { ok: true, method: msg.method, params: msg.params } });
});
rl.on('close', () => process.exit(0));
`;

describe("codex-client.mjs (L1)", () => {
  it("resolveCodexSpawnSpec supports staticRun direct and viaLinker modes with hardened git env", () => {
    const direct = resolveCodexSpawnSpec({
      codexBin: "/app/codex",
      staticRun: "/app/libccstaticrun.so",
      codexHome: "/tmp/h",
      codexSqliteHome: "/tmp/s",
      runId: "run_42",
    });
    assert.equal(direct.command, "/app/libccstaticrun.so");
    assert.deepEqual(direct.args.slice(0, 6), ["--ccapp-static-exec", "/app/codex", "--", "codex", "app-server", "--stdio"]);
    assert.equal(direct.env.CODEX_HOME, "/tmp/h");
    assert.equal(direct.env.CODEX_SQLITE_HOME, "/tmp/s");
    assert.equal(direct.env.CCAPP_RUN_ID, "run_42");
    assert.equal(direct.env.GIT_CONFIG_NOSYSTEM, "1");
    assert.equal(direct.env.CCAPP_EXPECTED_PPID, String(process.pid));

    const linked = resolveCodexSpawnSpec({
      codexBin: "/app/codex",
      staticRun: "/tmp/libccstaticrun.so",
      viaLinker: true,
    });
    assert.equal(linked.command, "/system/bin/linker64");
    assert.equal(linked.args[0], "/tmp/libccstaticrun.so");
  });

  it("performs bidirectional JSONL RPC without jsonrpc:2.0, keeps stdin open, validates thread/revert beforeTurnId", async () => {
    const notifications = [];
    const serverReqs = [];
    const client = createCodexClient({
      spawnSpec: { command: process.execPath, args: ["-e", MOCK_SERVER_SCRIPT] },
      onNotification: (method, params) => notifications.push({ method, params }),
      onRequest: async (method, params) => {
        serverReqs.push({ method, params });
        if (method === "item/fileChange/requestApproval") return { decision: "decline" };
        return {};
      },
    });

    try {
      assert.equal(isPidAlive(client.pid), true);
      assert.equal(client.isAlive(), true);

      const initRes = await client.initialize();
      assert.equal(initRes.capabilitiesReceived.experimentalApi, true);
      assert.equal(initRes.capabilitiesReceived.requiredHumanApproval, true);
      assert.ok(Array.isArray(initRes.capabilitiesReceived.optOutNotificationMethods) && initRes.capabilitiesReceived.optOutNotificationMethods.length > 0);
      assert.equal(initRes.capabilitiesReceived.optOutNotificationMethods.some((m) => m.includes("*")), false, "optOutNotificationMethods must use exact upstream method names, not glob wildcards");
      assert.ok(initRes.capabilitiesReceived.optOutNotificationMethods.includes("rawResponseItem/completed"));

      const th = await client.threadStart({ cwd: process.env.CCAPP_WORKSPACE });
      assert.equal(th.thread.id, "thr_mock_1");

      // Must reject wrong turnId field on thread/revert
      assert.throws(() => client.threadRevert({ threadId: "thr_mock_1", turnId: "t1" }), /beforeTurnId/);
      const rev = await client.threadRevert({ threadId: "thr_mock_1", beforeTurnId: "turn_0" });
      assert.equal(rev.beforeTurnId, "turn_0");

      // Exercise typed RPC methods
      await client.threadResume({ threadId: "thr_mock_1" });
      await client.threadList({});
      await client.threadTurnsList({ threadId: "thr_mock_1" });
      await client.threadItemsList({ threadId: "thr_mock_1" });
      const cmp = await client.threadCompact({ threadId: "thr_mock_1" });
      assert.equal(cmp.method, "thread/compact/start");
      await client.readRateLimits();
      await client.readUsage();
      await client.accountLoginStart({ type: "chatgptDeviceCode" });
      await client.accountLoginCancel({ loginId: "l1" });
      await client.modelList();

      // Bidirectional approval callback during turn/start
      const turnRes = await client.turnStart({ threadId: "thr_mock_1", input: [{ type: "text", text: "hi" }] });
      assert.equal(turnRes.turn.id, "turn_1");
      assert.deepEqual(turnRes.approvalReply, { decision: "decline" });
      assert.equal(turnRes.sawJsonrpcKey, false);
      assert.equal(turnRes.initializedNotif, true);
      assert.equal(serverReqs.length, 1);
      assert.equal(notifications.some((n) => n.method === "thread/started"), true);

      await client.turnInterrupt({ threadId: "thr_mock_1", turnId: "turn_1" });
      const inspect = await client.request("mock/inspect", {});
      assert.equal(inspect.sawJsonrpcKey, false);
    } finally {
      const exitP = new Promise((r) => client.child.once("exit", r));
      client.close({ graceMs: 500 });
      await exitP;
      assert.equal(client.isAlive(), false);
    }
  });

  it("emits fail-closed JSON-RPC -32601 error when onRequest returns undefined (never empty result {})", async () => {
    const client = createCodexClient({
      spawnSpec: { command: process.execPath, args: ["-e", MOCK_SERVER_SCRIPT] },
      onRequest: async (method) => {
        if (method === "server/explicitEmpty") return {};
        return undefined;
      },
    });

    try {
      await client.initialize();
      const undefRes = await client.request("mock/askClient", { serverMethod: "server/unhandledMethod", serverParams: { x: 1 } });
      assert.equal(undefRes.sawJsonrpcKey, false);
      assert.equal(undefRes.reply.result, undefined, "undefined handler return must NOT emit result: {}");
      assert.deepEqual(undefRes.reply.error, {
        code: -32601,
        message: "Unhandled server request: server/unhandledMethod",
      });

      const explicitRes = await client.request("mock/askClient", { serverMethod: "server/explicitEmpty" });
      assert.equal(explicitRes.reply.error, undefined);
      assert.deepEqual(explicitRes.reply.result, {});
    } finally {
      const exitP = new Promise((r) => client.child.once("exit", r));
      client.close({ graceMs: 500 });
      await exitP;
    }
  });
});
