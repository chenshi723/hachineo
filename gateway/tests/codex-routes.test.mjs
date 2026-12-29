import { test } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import zlib from "node:zlib";
import { EventEmitter } from "node:events";
import { Readable } from "node:stream";

import { bindEnginePorts } from "../gw/engine-port.mjs";
import { AGY_ENGINE_PORTS } from "../gw/engine-agy-adapter.mjs";
import { CODEX_ENGINE_PORTS, routeCodex } from "../gw/engine-codex-adapter.mjs";
import { NEXT } from "../gw/http.mjs";
import { clearDeviceCodeLoginFlows, loadCodexApiCredentials } from "../gw/codex-auth.mjs";
import { DEFAULT_CODEX_POOL } from "../gw/codex-pool.mjs";

function makeReq(method, urlPath, body = null) {
  const raw = body == null ? "" : JSON.stringify(body);
  const req = Readable.from(raw ? [Buffer.from(raw, "utf8")] : []);
  req.method = method;
  req.url = urlPath;
  req.headers = {};
  return req;
}

function makeRes() {
  const ee = new EventEmitter();
  let status = 200;
  const chunks = [];
  ee.writeHead = (code) => { status = code; };
  ee.setHeader = () => {};
  ee.write = (c) => { chunks.push(Buffer.isBuffer(c) ? c.toString("utf8") : String(c)); return true; };
  ee.end = (c) => { if (c) ee.write(c); ee.emit("close"); };
  ee.getStatus = () => status;
  ee.json = () => JSON.parse(chunks.join(""));
  return ee;
}

async function callRoute(method, urlPath, body = null) {
  const req = makeReq(method, urlPath, body);
  const res = makeRes();
  const u = new URL(urlPath, "http://127.0.0.1:9894");
  const out = await routeCodex(req, res, u, u.pathname);
  if (out === NEXT) return { next: true };
  return { next: false, status: res.getStatus(), body: res.json() };
}

test("routeCodex: 非 /api/codex/ 透传 NEXT；agy 引擎下 /api/codex/* 返回 404", async () => {
  bindEnginePorts(null);
  bindEnginePorts(AGY_ENGINE_PORTS);
  try {
    assert.deepEqual(await callRoute("GET", "/api/settings"), { next: true });
    const r = await callRoute("GET", "/api/codex/login/device/poll?id=abc");
    assert.equal(r.next, false);
    assert.equal(r.status, 404);
  } finally {
    bindEnginePorts(null);
  }
});

test("routeCodex: codex 引擎下 DeviceCode start/poll/cancel 与 provider save/test 全链路", async () => {
  bindEnginePorts(null);
  bindEnginePorts(CODEX_ENGINE_PORTS);
  clearDeviceCodeLoginFlows();

  let loggedIn = false;
  const fakeClient = {
    accountLoginStart: async () => ({
      loginId: "dev-123",
      userCode: "ABCD-EFGH",
      verificationUrl: "https://auth.openai.com/codex/device",
      expiresInSec: 600,
    }),
    accountRead: async () => (loggedIn ? { account: { type: "chatgpt", email: "user@example.com" } } : { account: null }),
    accountLoginCancel: async () => ({}),
  };
  const fakeKey = "test-route-shard";
  DEFAULT_CODEX_POOL.shards.set(fakeKey, { client: fakeClient, isOAuthShard: true });

  const mockUpstream = http.createServer((req, res) => {
    if (req.url === "/v1/models" && req.headers.authorization === "Bearer sk-test-relay-key-123456") {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({
        data: [
          { id: "gpt-5.5", context_length: 131072 },
          { id: "vllm-model", max_model_len: 65536 },
          { id: "gemini-proxied", input_token_limit: 262144 },
          { id: "no-win-model" },
        ],
      }));
      return;
    }
    res.writeHead(401, { "Content-Type": "application/json" });
    res.end(JSON.stringify({ error: "unauthorized" }));
  });
  await new Promise((r) => mockUpstream.listen(0, "127.0.0.1", r));
  const { port } = mockUpstream.address();

  try {
    const started = await callRoute("POST", "/api/codex/login/device/start", {});
    assert.equal(started.status, 200);
    assert.equal(started.body.ok, true);
    assert.equal(started.body.deviceAuthId, "dev-123");
    assert.equal(started.body.userCode, "ABCD-EFGH");

    const poll1 = await callRoute("GET", "/api/codex/login/device/poll?id=dev-123");
    assert.equal(poll1.status, 200);
    assert.equal(poll1.body.status, "pending");

    loggedIn = true;
    const poll2 = await callRoute("GET", "/api/codex/login/device/poll?id=dev-123");
    assert.equal(poll2.status, 200);
    assert.equal(poll2.body.status, "succeeded");

    const cancelled = await callRoute("POST", "/api/codex/login/device/cancel", { deviceAuthId: "dev-123" });
    assert.equal(cancelled.status, 200);
    assert.equal(cancelled.body.ok, true);

    // 拒绝未注册 ID、远程明文 HTTP 兼容接口与内网 SSRF 地址
    const badUnreg = await callRoute("POST", "/api/codex/provider/save", {
      id: "unregistered-relay",
      apiKey: "sk-test-relay-key-123456",
      baseUrl: `http://127.0.0.1:${port}/v1`,
    });
    assert.equal(badUnreg.status, 400);

    const badPlain = await callRoute("POST", "/api/codex/provider/save", {
      id: "codex-custom",
      apiKey: "sk-test-relay-key-123456",
      baseUrl: "http://example.com/v1",
    });
    assert.equal(badPlain.status, 400);

    const badSsrf = await callRoute("POST", "/api/codex/provider/save", {
      id: "codex-custom",
      apiKey: "sk-test-relay-key-123456",
      baseUrl: "https://169.254.169.254/v1",
    });
    assert.equal(badSsrf.status, 403);

    // 合法本地回环兼容接口保存 + 连通性测试
    const saved = await callRoute("POST", "/api/codex/provider/save", {
      id: "codex-custom",
      apiKey: "sk-test-relay-key-123456",
      baseUrl: `http://127.0.0.1:${port}/v1`,
      wireApi: "chat_completions",
    });
    assert.equal(saved.status, 200);
    assert.equal(saved.body.ok, true);
    assert.equal(saved.body.wireApi, "chat_completions");
    const creds = loadCodexApiCredentials({ providerId: "codex-custom" });
    assert.equal(creds?.providerId, "codex-custom");
    assert.equal(creds?.wireApi, "chat_completions");

    const tested = await callRoute("POST", "/api/codex/provider/test", {
      id: "codex-custom",
      apiKey: "sk-test-relay-key-123456",
      baseUrl: `http://127.0.0.1:${port}/v1`,
      wireApi: "chat_completions",
    });
    assert.equal(tested.status, 200);
    assert.equal(tested.body.ok, true);
    assert.equal(tested.body.upstreamStatus, 200);
    assert.equal(tested.body.detectedWireApi, "chat_completions");

    // 非字面量域名（localhost）触发 Node v26 autoSelectFamily + pinned.lookup({ all: true }) 实测
    const testedHost = await callRoute("POST", "/api/codex/provider/test", {
      id: "codex-custom",
      apiKey: "sk-test-relay-key-123456",
      baseUrl: `http://localhost:${port}/v1`,
      wireApi: "responses",
    });
    assert.equal(testedHost.status, 200);
    assert.equal(testedHost.body.ok, true);
    assert.equal(testedHost.body.upstreamStatus, 200);

    // /api/codex/provider/models 复用 parseProviderModelsPayload，保留上游 contextWindow
    const provModels = await callRoute("POST", "/api/codex/provider/models", {
      id: "codex-custom",
      baseUrl: `http://127.0.0.1:${port}/v1`,
    });
    assert.equal(provModels.status, 200);
    assert.equal(provModels.body.ok, true);
    assert.deepEqual(
      (provModels.body.models || []).map((m) => [m.id, m.contextWindow]),
      [
        ["gpt-5.5", 131072],
        ["vllm-model", 65536],
        ["gemini-proxied", 262144],
        ["no-win-model", 0],
      ],
    );

    // /api/codex/install：拒绝非受信 releaseBase，放行真实字段结构安装与重复安装短路
    const untrusted = await callRoute("POST", "/api/codex/install", { releaseBase: "https://evil.example.com/releases" });
    assert.equal(untrusted.status, 403);

    const fakeElf = crypto.randomBytes(32 * 1024);
    fakeElf[0] = 0x7f; fakeElf[1] = 0x45; fakeElf[2] = 0x4c; fakeElf[3] = 0x46;
    fakeElf[4] = 2; fakeElf[5] = 1; fakeElf.writeUInt16LE(183, 18);
    const zstBuf = zlib.zstdCompressSync(fakeElf);
    const shaHex = (b) => crypto.createHash("sha256").update(b).digest("hex");
    const relSrv = http.createServer((req, res) => {
      if (req.url === "/manifest.json") {
        res.writeHead(200, { "content-type": "application/json" });
        res.end(JSON.stringify({
          tag: "rust-v0.178.0",
          codex_version: "codex-cli 0.178.0",
          raw_filename: "codex-aarch64-unknown-linux-musl",
          raw_size: fakeElf.length,
          raw_sha256: shaHex(fakeElf),
          zst_filename: "codex-aarch64-unknown-linux-musl.zst",
          zst_size: zstBuf.length,
          zst_sha256: shaHex(zstBuf),
        }));
        return;
      }
      if (req.url === "/codex-aarch64-unknown-linux-musl.zst") {
        res.writeHead(200, { "content-length": String(zstBuf.length) });
        res.end(zstBuf);
        return;
      }
      res.writeHead(404);
      res.end();
    });
    await new Promise((r) => relSrv.listen(0, "127.0.0.1", r));
    const relPort = relSrv.address().port;
    const prevCodexBin = process.env.CCAPP_CODEX_BIN;
    const prevTest = process.env.CCAPP_TEST;
    const tmpInstDir = fs.mkdtempSync(path.join(process.env.CCAPP_TMP || os.tmpdir(), "codex-route-inst-"));
    process.env.CCAPP_CODEX_BIN = path.join(tmpInstDir, "codex");
    process.env.CCAPP_TEST = "1";
    try {
      const inst1 = await callRoute("POST", "/api/codex/install", { releaseBase: `http://127.0.0.1:${relPort}` });
      assert.equal(inst1.status, 200);
      assert.equal(inst1.body.ok, true);
      assert.equal(inst1.body.alreadyInstalled, false);
      assert.equal(inst1.body.version, "rust-v0.178.0");
      assert.equal(fs.existsSync(process.env.CCAPP_CODEX_BIN), true);

      const inst2 = await callRoute("POST", "/api/codex/install", { releaseBase: `http://127.0.0.1:${relPort}` });
      assert.equal(inst2.status, 200);
      assert.equal(inst2.body.alreadyInstalled, true);

      // P1-1: POST /api/codex/install 接入 preCommitProbe/healthCheck，探针失败时拒提交且不写 last-healthy
      const prevExecProbe = process.env.CCAPP_CODEX_EXEC_PROBE;
      const prevExec = process.env.CCAPP_EXEC;
      const prevStaticRun = process.env.CCAPP_STATIC_RUN;
      const failProbe = path.join(tmpInstDir, "fail-probe.sh");
      fs.writeFileSync(failProbe, "#!/system/bin/sh\nexit 17\n", { mode: 0o755 });
      process.env.CCAPP_CODEX_EXEC_PROBE = "1";
      process.env.CCAPP_EXEC = "loader";
      process.env.CCAPP_STATIC_RUN = failProbe;
      try {
        const failRes = await callRoute("POST", "/api/codex/install", { releaseBase: `http://127.0.0.1:${relPort}`, force: true });
        assert.equal(failRes.status, 502);
        assert.equal(failRes.body.ok, false);
        assert.equal(failRes.body.errorCode, "ERR_PRECOMMIT_PROBE_FAILED");
      } finally {
        if (prevExecProbe === undefined) delete process.env.CCAPP_CODEX_EXEC_PROBE; else process.env.CCAPP_CODEX_EXEC_PROBE = prevExecProbe;
        if (prevExec === undefined) delete process.env.CCAPP_EXEC; else process.env.CCAPP_EXEC = prevExec;
        if (prevStaticRun === undefined) delete process.env.CCAPP_STATIC_RUN; else process.env.CCAPP_STATIC_RUN = prevStaticRun;
      }
    } finally {
      if (prevCodexBin === undefined) delete process.env.CCAPP_CODEX_BIN; else process.env.CCAPP_CODEX_BIN = prevCodexBin;
      if (prevTest === undefined) delete process.env.CCAPP_TEST; else process.env.CCAPP_TEST = prevTest;
      fs.rmSync(tmpInstDir, { recursive: true, force: true });
      await new Promise((r) => relSrv.close(r));
    }
  } finally {
    DEFAULT_CODEX_POOL.shards.delete(fakeKey);
    clearDeviceCodeLoginFlows();
    await new Promise((r) => mockUpstream.close(r));
    bindEnginePorts(null);
  }
});

test("routeCodex: 活跃 Codex OAuth 轮次阻断登出(409)，非 OAuth/缺 provider 不误拦，活跃/变更中会话阻断原地恢复(409)", async () => {
  bindEnginePorts(null);
  bindEnginePorts(CODEX_ENGINE_PORTS);
  const { RUNS, tryLockSessionMutating, unlockSessionMutating } = await import("../gw/runs.mjs");
  const activeRun = {
    id: "r-codex-busy-route",
    sessionId: "sid-busy-recover",
    provider: "codex-chatgpt",
    idle: false,
    ended: false,
  };
  RUNS.set(activeRun.id, activeRun);
  try {
    const logoutBusy = await callRoute("POST", "/api/codex/login/logout", {});
    assert.equal(logoutBusy.status, 409, `活跃 OAuth 轮次必须阻断登出: ${JSON.stringify(logoutBusy)}`);
    assert.equal(logoutBusy.body.ok, false);

    const recoverBusy = await callRoute("POST", "/api/codex/session/recover", {
      sessionId: "sid-busy-recover",
      mode: "compact",
    });
    assert.equal(recoverBusy.status, 409, `活跃会话原地恢复必须返回 409: ${JSON.stringify(recoverBusy)}`);
    assert.equal(recoverBusy.body.ok, false);
  } finally {
    RUNS.delete(activeRun.id);
  }

  // 非 OAuth（codex-openai）或缺 provider 字段的活跃轮次绝不得误判为 OAuth 活跃
  const apiKeyRun = { id: "r-codex-apikey-only", sessionId: "sid-apikey", provider: "codex-openai", idle: false, ended: false };
  const bareRun = { id: "r-codex-no-provider", sessionId: "sid-bare", idle: false, ended: false };
  RUNS.set(apiKeyRun.id, apiKeyRun);
  RUNS.set(bareRun.id, bareRun);
  try {
    const logoutOk = await callRoute("POST", "/api/codex/login/logout", {});
    assert.equal(logoutOk.status, 200, `非 OAuth / 缺 provider 活跃轮次不得误拦登出: ${JSON.stringify(logoutOk)}`);
  } finally {
    RUNS.delete(apiKeyRun.id);
    RUNS.delete(bareRun.id);
  }

  // SESSION_MUTATING 持锁期间，同会话原地恢复必须返 409
  assert.equal(tryLockSessionMutating("sid-mutating-recover"), true);
  try {
    const recoverMut = await callRoute("POST", "/api/codex/session/recover", {
      sessionId: "sid-mutating-recover",
      mode: "auto",
    });
    assert.equal(recoverMut.status, 409, `变更中会话原地恢复必须返回 409: ${JSON.stringify(recoverMut)}`);
    assert.equal(recoverMut.body.ok, false);
  } finally {
    unlockSessionMutating("sid-mutating-recover");
    bindEnginePorts(null);
  }
});
