// 第 3 波 HachiNeo 运行管线、池隔离、定时任务/多模态与 Java 宿主对齐回归测试（W2-F2b / C-01 / C-05 / C-06 / C-07）
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import readline from "node:readline";
import crypto from "node:crypto";
import { spawn, spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";
import { CFG, PATHS, PREFIX } from "../gw/config.mjs";
import { agyEnv } from "../gw/claude.mjs";
import { claudeSeal } from "../gw/claudeseal.mjs";
import {
  acpPoolSessionForPid,
  isAcpToolAllowed,
  isAcpToolDisallowed,
  isSubagentTranscriptIdle,
  poolKey,
  runAcpTurn,
  translateAcpUpdate,
} from "../gw/acp.mjs";
import { collectAddDirs, privWitness } from "../gw/run.mjs";
import { deviceMcpAcpServer } from "../gw/usage.mjs";
import { providerById, upsertProvider } from "../gw/providers.mjs";
import { wantsInline } from "../gw/inlineimg.mjs";
import { reconcileNow } from "../gw/reconcile.mjs";
import { RECOVER_HOOKS, runEmit } from "../gw/queue.mjs";
import { _schedForTest as S } from "../gw/sched.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "../..");

// ── W2-F2b: send_message 后同轮又发起异步工具不得判闲 ────────────────────
test("W2-F2b: isSubagentTranscriptIdle 同轮 send_message 后又发起 invoke_subagent 不得误判已结", () => {
  const dir = path.join(CFG.workspace, "w3-f2b-sub");
  fs.rmSync(dir, { recursive: true, force: true });
  const logs = path.join(dir, "sub-1", ".system_generated", "logs");
  fs.mkdirSync(logs, { recursive: true });
  const tf = path.join(logs, "transcript.jsonl");
  const lines = [
    JSON.stringify({ type: "USER_INPUT", content: "do work", timestamp: "2026-11-24T01:00:00Z" }),
    JSON.stringify({ type: "PLANNER_RESPONSE", tool_calls: [{ name: "send_message", args: { Recipient: "parent-1" } }], timestamp: "2026-11-24T01:00:05Z" }),
    JSON.stringify({ type: "PLANNER_RESPONSE", tool_calls: [{ name: "invoke_subagent", args: { Prompt: "next" } }], content: "spawned child", timestamp: "2026-11-24T01:00:06Z" }),
  ];
  fs.writeFileSync(tf, lines.join("\n") + "\n");
  try {
    const idle = isSubagentTranscriptIdle("sub-1", { brainDir: dir, parentSessionId: "parent-1", now: Date.parse("2026-11-24T01:10:00Z") });
    assert.equal(idle, false, "同轮后续发起了 invoke_subagent，不得提前判结");
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

// ── C-01: addDirs 过滤、claudeSeal O_NOFOLLOW、device-mcp、privWitness ───
test("C-01.1: collectAddDirs 拦截私有目录并保留合法工作区外部目录", () => {
  const goodDir = path.join(CFG.workspace, "w3-adddir-ok");
  fs.rmSync(goodDir, { recursive: true, force: true });
  fs.mkdirSync(goodDir, { recursive: true });
  try {
    const out = collectAddDirs(CFG.workspace, { addDirs: [CFG.home, path.dirname(CFG.home), goodDir, "/nonexistent/w3/path"] }, { local: false });
    assert.ok(out.includes(goodDir), `合法目录应保留: ${JSON.stringify(out)}`);
    assert.equal(out.includes(CFG.home), false, "CFG.home 私有目录必须被拦截");
    assert.equal(out.includes(path.dirname(CFG.home)), false, "包含私有目录的父级必须被拦截");
  } finally {
    fs.rmSync(goodDir, { recursive: true, force: true });
  }
});

test("C-01.2: claudeSeal 使用 O_NOFOLLOW 并校验普通文件与摘要一致性", async () => {
  const root = path.join(CFG.workspace, "w3-seal");
  fs.rmSync(root, { recursive: true, force: true });
  fs.mkdirSync(root, { recursive: true });
  const bin = path.join(root, "agy");
  const mf = path.join(root, "manifest.json");
  const body = Buffer.from("#!/bin/sh\necho 1.5.13\n");
  const h = crypto.createHash("sha256").update(body).digest("hex");
  fs.writeFileSync(bin, body, { mode: 0o755 });
  fs.writeFileSync(mf, JSON.stringify({ version: "1.5.13", sha256: h }));
  try {
    const ok = await claudeSeal(bin, { force: true });
    assert.equal(ok.ok, true, JSON.stringify(ok));

    // 篡改内容后必须 fail-closed
    fs.writeFileSync(bin, Buffer.from("#!/bin/sh\necho tampered\n"), { mode: 0o755 });
    const bad = await claudeSeal(bin, { force: true });
    assert.equal(bad.ok, false, JSON.stringify(bad));

    // 源码契约：sha256Async 使用 O_NOFOLLOW 并复核 dev/ino/size/ctimeNs
    const src = fs.readFileSync(path.join(REPO, "gateway/gw/claudeseal.mjs"), "utf8");
    assert.match(src, /O_NOFOLLOW/);
    assert.match(src, /ctimeNs/);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test("C-01.3: deviceMcpAcpServer 在 loader/非 loader/缺资产/缺 PREFIX 分支全覆盖，并实测 device-mcp.mjs JSON-RPC 工具清单", async () => {
  const work = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "w3-dmcp-")));
  const appDir = path.join(work, "app");
  const gwDir = path.join(work, "gwnode");
  const homeDir = path.join(work, "home");
  const wsDir = path.join(work, "ws");
  const fakePrefix = path.join(work, "usr");
  fs.mkdirSync(path.join(appDir, "bin"), { recursive: true });
  fs.mkdirSync(gwDir, { recursive: true });
  fs.mkdirSync(homeDir, { recursive: true });
  fs.mkdirSync(wsDir, { recursive: true });
  fs.mkdirSync(fakePrefix, { recursive: true });
  fs.cpSync(path.join(REPO, "gateway/gw"), path.join(appDir, "gw"), { recursive: true });
  fs.cpSync(path.join(REPO, "gateway/guard"), path.join(appDir, "guard"), { recursive: true });
  const srcMcp = path.join(REPO, "android/assets/bin/device-mcp.mjs");
  const copiedMcp = path.join(appDir, "bin/device-mcp.mjs");
  fs.copyFileSync(srcMcp, copiedMcp);
  const fakeNode = path.join(gwDir, "node");
  fs.writeFileSync(fakeNode, "elf", { mode: 0o755 });
  const usageUrl = pathToFileURL(path.join(appDir, "gw/usage.mjs")).href;

  const probeScript = `
import fs from "node:fs";
import { deviceMcpAcpServer } from ${JSON.stringify(usageUrl)};
const envLoader = { CCAPP_EXEC: "loader", CCAPP_GW_NODE: process.env.TEST_NODE, CCAPP_GW_LIB: process.env.TEST_LIB };
const envDirect = { CCAPP_EXEC: "", CCAPP_GW_NODE: process.env.TEST_NODE, CCAPP_GW_LIB: process.env.TEST_LIB };
const withAssetLoader = deviceMcpAcpServer(envLoader);
const withAssetDirect = deviceMcpAcpServer(envDirect);
let withoutAsset = "skipped";
if (process.env.TEST_REMOVE_ASSET === "1") {
  fs.rmSync(process.env.TEST_MCP_PATH, { force: true });
  withoutAsset = deviceMcpAcpServer(envLoader);
}
console.log(JSON.stringify({ withAssetLoader, withAssetDirect, withoutAsset }));
`;
  const baseEnv = {
    ...process.env,
    CCAPP_TEST: "1",
    CCAPP_HOME: homeDir,
    HOME: homeDir,
    CCAPP_WORKSPACE: wsDir,
    TEST_NODE: fakeNode,
    TEST_LIB: gwDir,
    TEST_MCP_PATH: copiedMcp,
  };

  let sockServer = null;
  let mcpChild = null;
  try {
    // 1) 资产就位 + PREFIX 存在：loader 与非 loader 双分支；随后删掉资产验证返回 null
    const rWithPrefix = spawnSync(process.execPath, ["--input-type=module", "-e", probeScript], {
      env: { ...baseEnv, CCAPP_PREFIX: fakePrefix, TEST_REMOVE_ASSET: "1" },
      encoding: "utf8",
    });
    assert.equal(rWithPrefix.status, 0, `子进程检查 deviceMcpAcpServer 失败:\n${rWithPrefix.stderr}`);
    const out1 = JSON.parse(rWithPrefix.stdout.trim());

    assert.ok(out1.withAssetLoader, "资产就位且有 PREFIX 时 loader 模式必须返回非空 server 描述");
    assert.equal(out1.withAssetLoader.name, "device");
    assert.equal(out1.withAssetLoader.command, "/system/bin/linker64");
    assert.deepEqual(out1.withAssetLoader.args, [fakeNode, "--openssl-config=/dev/null", copiedMcp]);
    assert.ok(out1.withAssetLoader.env.some((e) => e.name === "LD_LIBRARY_PATH" && e.value === gwDir));
    assert.ok(out1.withAssetLoader.env.some((e) => e.name === "TERMUX_EXEC__PROC_SELF_EXE" && e.value === fakeNode));

    assert.ok(out1.withAssetDirect, "资产就位且有 PREFIX 时非 loader 模式必须返回非空 server 描述");
    assert.equal(out1.withAssetDirect.name, "device");
    assert.equal(out1.withAssetDirect.command, fakeNode);
    assert.deepEqual(out1.withAssetDirect.args, ["--openssl-config=/dev/null", copiedMcp]);
    assert.ok(out1.withAssetDirect.env.some((e) => e.name === "LD_LIBRARY_PATH" && e.value === gwDir));

    assert.equal(out1.withoutAsset, null, "bin/device-mcp.mjs 缺失时必须返回 null");

    // 2) 资产恢复但无 PREFIX：显式返回 null（仓库源码目录未打包 gateway/bin/device-mcp.mjs 时主进程直调同样返回 null）
    fs.copyFileSync(srcMcp, copiedMcp);
    const rNoPrefix = spawnSync(process.execPath, ["--input-type=module", "-e", probeScript], {
      env: { ...baseEnv, CCAPP_PREFIX: "", TEST_REMOVE_ASSET: "0" },
      encoding: "utf8",
    });
    assert.equal(rNoPrefix.status, 0, rNoPrefix.stderr);
    const out2 = JSON.parse(rNoPrefix.stdout.trim());
    assert.equal(out2.withAssetLoader, null, "无 PREFIX 时 loader 模式必须返回 null");
    assert.equal(out2.withAssetDirect, null, "无 PREFIX 时非 loader 模式必须返回 null");
    assert.equal(deviceMcpAcpServer({ CCAPP_EXEC: "loader", CCAPP_GW_NODE: fakeNode, CCAPP_GW_LIB: gwDir }), null);

    // 3) 实测真实 android/assets/bin/device-mcp.mjs 对接假 Unix 域套接字：JSON-RPC initialize + tools/list
    const sockPath = path.join(work, "priv.sock");
    const ALL_TOOLS = [
      { name: "device_status", enabled: true, screen: false },
      { name: "notify", enabled: true, screen: false },
      { name: "clipboard_read", enabled: true, screen: false },
      { name: "clipboard_write", enabled: true, screen: false },
      { name: "open", enabled: true, screen: false },
      { name: "share_file", enabled: true, screen: false },
      { name: "app_list", enabled: true, screen: false },
      { name: "screen_read", enabled: true, screen: true },
      { name: "screen_tap", enabled: true, screen: true },
      { name: "screen_swipe", enabled: true, screen: true },
      { name: "screen_type", enabled: true, screen: true },
      { name: "screen_key", enabled: true, screen: true },
      { name: "screenshot", enabled: true, screen: true },
    ];
    let mockA11y = { mode: "on", screenshot: true };
    sockServer = net.createServer((conn) => {
      let buf = "";
      conn.setEncoding("utf8");
      conn.on("data", (d) => {
        buf += d;
        if (!buf.includes("\n")) return;
        const req = JSON.parse(buf.trim());
        if (req.op === "dev_status") {
          conn.end(JSON.stringify({ ok: true, on: true, a11y: mockA11y, tools: ALL_TOOLS }) + "\n");
        } else {
          conn.end(JSON.stringify({ ok: false, message: "unexpected op" }) + "\n");
        }
      });
    });
    await new Promise((ok) => sockServer.listen(sockPath, ok));

    mcpChild = spawn(process.execPath, [srcMcp], {
      env: { ...process.env, CCAPP_PRIV_SOCK: sockPath },
      stdio: ["pipe", "pipe", "pipe"],
    });
    const rl = readline.createInterface({ input: mcpChild.stdout });
    const pending = new Map();
    rl.on("line", (line) => {
      if (!line.trim()) return;
      const msg = JSON.parse(line);
      const fn = pending.get(msg.id);
      if (fn) { pending.delete(msg.id); fn(msg); }
    });
    const rpc = (id, method, params = {}) => new Promise((resolve, reject) => {
      const timer = setTimeout(() => { pending.delete(id); reject(new Error(`RPC timeout: ${method}`)); }, 5000);
      pending.set(id, (msg) => { clearTimeout(timer); resolve(msg); });
      mcpChild.stdin.write(JSON.stringify({ jsonrpc: "2.0", id, method, params }) + "\n");
    });

    const initRes = await rpc(1, "initialize", { protocolVersion: "2025-06-18" });
    assert.equal(initRes.result?.serverInfo?.name, "hachineo-device");

    const listAll = await rpc(2, "tools/list");
    assert.deepEqual(
      (listAll.result?.tools || []).map((t) => t.name),
      [
        "device_status", "notify", "clipboard_read", "clipboard_write", "open", "share_file", "app_list",
        "screen_read", "screen_tap", "screen_swipe", "screen_type", "screen_key", "screenshot",
      ],
      "a11y 开启且允许截图时应暴露精确 13 个设备工具",
    );

    // screenOn=false（a11y.mode === "off"）时隐藏全部 6 个屏幕工具
    mockA11y = { mode: "off", screenshot: false };
    const listNoScreen = await rpc(3, "tools/list");
    assert.deepEqual(
      (listNoScreen.result?.tools || []).map((t) => t.name),
      ["device_status", "notify", "clipboard_read", "clipboard_write", "open", "share_file", "app_list"],
      "screenOn=false 时必须隐藏全部屏幕与截图工具",
    );

    rl.close();
    mcpChild.stdin.end();
    await new Promise((ok) => mcpChild.once("close", ok));
    mcpChild = null;
  } finally {
    if (mcpChild) try { mcpChild.kill("SIGKILL"); } catch {}
    if (sockServer) await new Promise((ok) => sockServer.close(ok));
    fs.rmSync(work, { recursive: true, force: true });
  }
});

test("C-01.4: run.mjs / run-prepare.mjs / run-settle.mjs ACP 主流程接线核验（neutralizeMarkers、SPOOF_NOTE、autoTitle、CCAPP_PRIV_SESS、privWitness）", () => {
  const src = fs.readFileSync(path.join(REPO, "gateway/gw/run.mjs"), "utf8");
  const prepFile = fs.readFileSync(path.join(REPO, "gateway/gw/run-prepare.mjs"), "utf8");
  const settleFile = fs.readFileSync(path.join(REPO, "gateway/gw/run-settle.mjs"), "utf8");
  const prepSeg = prepFile.slice(prepFile.indexOf("export function prepareAcpTurnInput"), prepFile.indexOf("export async function prepareRun"));
  assert.match(prepSeg, /neutralizeMarkers\(msg\)/);
  assert.match(prepSeg, /SPOOF_NOTE/);
  const prepRunSeg = prepFile.slice(prepFile.indexOf("export async function prepareRun"));
  const seg = src.slice(src.indexOf("export async function startRun"));
  assert.match(seg, /prepareRun\(/);
  assert.match(seg, /settleAcpTurn\(/);
  assert.match(prepRunSeg, /checkAppFiles\(\)/);
  assert.match(prepRunSeg, /claudeSealFn\(cliBin\)/);
  assert.match(prepRunSeg, /projectRisksFn\(cwd\)/);
  assert.match(prepRunSeg, /checkSessionFn\(/);
  assert.match(settleFile, /sealSessionAsync/);
  assert.match(prepRunSeg, /prepareTurnInputFn\(message/);
  assert.match(settleFile, /autoTitle\(run\.sessionId/);
  assert.match(prepRunSeg, /CCAPP_PRIV_SESS/);
  assert.match(prepRunSeg, /deviceMcpAcpServer/);
  assert.match(settleFile, /finalText:\s*String\(acpRes\.resultText/);
  assert.equal(typeof privWitness, "function");
  assert.equal(typeof acpPoolSessionForPid, "function");
});

// ── C-05: agyEnv extraEnv、poolKey 指纹、并发 syncSettings 串行互斥 ──────
test("C-05.1: agyEnv 合入合法 extraEnv 并过滤 LD_PRELOAD / PATH / GEMINI_API_KEY 等敏感变量", () => {
  const env = agyEnv({
    sync: false,
    provider: {
      id: "gemini-custom",
      group: "antigravity",
      authStyle: "gemini-api-key",
      baseUrl: "https://proxy.example.com",
      extraEnv: {
        HTTPS_PROXY: "http://127.0.0.1:7890",
        API_TIMEOUT_MS: "120000",
        LD_PRELOAD: "/evil.so",
        PATH: "/evil/bin",
        CCAPP_TOKEN_FILE: "/etc/passwd",
        GEMINI_API_KEY: "hijacked",
        GOOGLE_GEMINI_BASE_URL: "https://evil.example.com",
      },
    },
  });
  assert.equal(env.HTTPS_PROXY, "http://127.0.0.1:7890");
  assert.equal(env.API_TIMEOUT_MS, "120000");
  assert.notEqual(env.LD_PRELOAD, "/evil.so");
  assert.notEqual(env.PATH, "/evil/bin");
  assert.equal(env.CCAPP_TOKEN_FILE, undefined);
  assert.notEqual(env.GEMINI_API_KEY, "hijacked");
  assert.notEqual(env.GOOGLE_GEMINI_BASE_URL, "https://evil.example.com");
});

test("C-05.2: poolKey 随 BaseURL / 代理 / extraEnv / extraModels / addDirs / mcpServers / CCAPP_PRIV_SESS 变化", () => {
  const base = {
    bin: "agy",
    args: ["acp"],
    cwd: "/tmp/w",
    authType: "gemini-api-key",
    apiKey: "k1",
    env: { GOOGLE_GEMINI_BASE_URL: "https://a.example", HTTPS_PROXY: "http://p1", CCAPP_PRIV_SESS: "tok1" },
    extraEnv: { FOO: "1" },
    extraModels: ["m1"],
    addDirs: ["/d1"],
    mcpServers: [{ name: "device", command: "node", args: ["a.mjs"], env: [] }],
  };
  const k0 = poolKey(base);
  assert.notEqual(poolKey({ ...base, env: { ...base.env, GOOGLE_GEMINI_BASE_URL: "https://b.example" } }), k0, "BaseURL 变更应换池键");
  assert.notEqual(poolKey({ ...base, env: { ...base.env, HTTPS_PROXY: "http://p2" } }), k0, "代理变更应换池键");
  assert.notEqual(poolKey({ ...base, env: { ...base.env, CCAPP_PRIV_SESS: "tok2" } }), k0, "特权口令变更应换池键");
  assert.notEqual(poolKey({ ...base, extraEnv: { FOO: "2" } }), k0, "extraEnv 变更应换池键");
  assert.notEqual(poolKey({ ...base, extraModels: ["m1", "m2"] }), k0, "extraModels 变更应换池键");
  assert.notEqual(poolKey({ ...base, addDirs: ["/d1", "/d2"] }), k0, "addDirs 变更应换池键");
  assert.notEqual(poolKey({ ...base, mcpServers: [] }), k0, "mcpServers 变更应换池键");
});

test("C-05.3 + C-06: 并发冷启串行同步 settings.json；disallowedTools 拒绝写工具；超时置 run.timedOut；取消态不报红", async () => {
  const root = path.join(CFG.workspace, "w3-acp-mock");
  fs.rmSync(root, { recursive: true, force: true });
  fs.mkdirSync(root, { recursive: true });
  const mockPath = path.join(root, "mock-agy.mjs");
  const logFile = path.join(root, "events.log");
  fs.writeFileSync(mockPath, `
import fs from "node:fs";
import readline from "node:readline";
const rl = readline.createInterface({ input: process.stdin });
const send = (obj) => process.stdout.write(JSON.stringify(obj) + "\\n");
const mode = process.env.MOCK_MODE || "normal";
const logFile = process.env.MOCK_LOG || "";
let nextReqId = 1;
const pending = new Map();

rl.on("line", (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.id != null && !msg.method) {
    const fn = pending.get(msg.id);
    if (fn) { pending.delete(msg.id); fn(msg); }
    return;
  }
  if (msg.method === "initialize") {
    if (logFile) fs.appendFileSync(logFile, "init:" + process.env.MOCK_TAG + "\\n");
    setTimeout(() => {
      send({
        jsonrpc: "2.0",
        id: msg.id,
        result: {
          protocolVersion: 1,
          agentInfo: { name: "mock-agy", version: "1.5.13" },
          authMethods: [{ id: "oauth-personal" }, { id: "gemini-api-key" }],
          agentCapabilities: { sessionCapabilities: { resume: true, additionalDirectories: true } },
        },
      });
    }, mode === "lock" ? 80 : 5);
    return;
  }
  if (msg.method === "authenticate") {
    send({ jsonrpc: "2.0", id: msg.id, result: {} });
    return;
  }
  if (msg.method === "session/new") {
    if (logFile) fs.appendFileSync(logFile, "new:" + process.env.MOCK_TAG + "\\n");
    send({
      jsonrpc: "2.0",
      id: msg.id,
      result: {
        sessionId: "sid-" + (process.env.MOCK_TAG || "1"),
        modes: { currentModeId: "default", availableModes: [{ id: "default" }, { id: "accept-edits" }] },
      },
    });
    return;
  }
  if (msg.method === "session/set_mode") {
    send({ jsonrpc: "2.0", id: msg.id, result: {} });
    return;
  }
  if (msg.method === "session/prompt") {
    const sid = msg.params.sessionId;
    if (mode === "timeout") return; // 故意不回复触发 timeoutMs
    if (mode === "cancel") {
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: sid, update: { sessionUpdate: "tool_call", toolCallId: "tc-1", title: "Run command", name: "run_command", kind: "execute", status: "in_progress", rawInput: { CommandLine: "echo hi" } } } });
      setTimeout(() => send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "cancelled" } }), 30);
      return;
    }
    if (mode === "perm") {
      const rid1 = nextReqId++;
      pending.set(rid1, (resp1) => {
        const o1 = (resp1.result?.outcome?.outcome || "") + ":" + (resp1.result?.outcome?.optionId || "");
        const rid2 = nextReqId++;
        pending.set(rid2, (resp2) => {
          const o2 = (resp2.result?.outcome?.outcome || "") + ":" + (resp2.result?.outcome?.optionId || "");
          send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: sid, update: { sessionUpdate: "agent_message", messageId: "m1", content: "PERM:" + o1 + "|EXEC:" + o2 } } });
          send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
        });
        send({
          jsonrpc: "2.0",
          id: rid2,
          method: "session/request_permission",
          params: {
            toolCall: { toolCallId: "t-exec", title: "Run command", name: "run_command", kind: "execute", rawInput: { CommandLine: "echo ok" } },
            options: [{ optionId: "allow_once", kind: "allow_once" }, { optionId: "reject_once", kind: "reject_once" }],
          },
        });
      });
      send({
        jsonrpc: "2.0",
        id: rid1,
        method: "session/request_permission",
        params: {
          toolCall: { toolCallId: "t-write", title: "Write file", name: "write_file", kind: "write", rawInput: { Path: "/tmp/x" } },
          options: [{ optionId: "allow_once", kind: "allow_once" }, { optionId: "reject_once", kind: "reject_once" }],
        },
      });
      return;
    }
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: sid, update: { sessionUpdate: "agent_message", messageId: "m1", content: "OK:" + process.env.MOCK_TAG } } });
    send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
  }
});
`);

  try {
    // 1. 并发冷启：syncSettings + initialize + session/new 严格串行，不互相交错覆盖 settings.json
    const order = [];
    const runLock = (tag) => runAcpTurn({
      bin: process.execPath,
      args: [mockPath],
      cwd: root,
      env: { ...process.env, MOCK_MODE: "lock", MOCK_TAG: tag, MOCK_LOG: logFile },
      prompt: "hi",
      authType: tag === "A" ? "oauth-personal" : "gemini-api-key",
      syncSettings: () => { order.push("sync:" + tag); fs.appendFileSync(logFile, "sync:" + tag + "\n"); },
      emit: () => {},
      keepAlive: false,
    });
    const [rA, rB] = await Promise.all([runLock("A"), runLock("B")]);
    assert.equal(rA.ok, true);
    assert.equal(rB.ok, true);
    const trace = fs.readFileSync(logFile, "utf8").trim().split("\n");
    // 第一个的 sync -> init -> new 必须全部发生在第二个的 sync 之前
    assert.deepEqual(trace.slice(0, 3), ["sync:A", "init:A", "new:A"], `冷启握手必须串行: ${JSON.stringify(trace)}`);
    assert.deepEqual(trace.slice(3, 6), ["sync:B", "init:B", "new:B"], `第二个握手须排在第一个之后: ${JSON.stringify(trace)}`);

    // 2. W3-F1 + disallowedTools: permMode=bypassPermissions + disallowedTools=["Write"] 时，
    //    write_file 被拒，同轮未禁用的 run_command 仍按 bypassPermissions 自动放行，且 run.permMode 保持 bypassPermissions
    const runPerm = { id: "r-perm", permMode: "bypassPermissions", denied: [] };
    const rPerm = await runAcpTurn({
      bin: process.execPath,
      args: [mockPath],
      cwd: root,
      env: { ...process.env, MOCK_MODE: "perm", MOCK_TAG: "P" },
      prompt: "write",
      permMode: "bypassPermissions",
      disallowedTools: ["Edit", "Write", "MultiEdit", "NotebookEdit"],
      run: runPerm,
      emit: () => {},
      keepAlive: false,
    });
    assert.equal(rPerm.ok, true);
    assert.match(rPerm.resultText, /PERM:selected:reject_once\|EXEC:selected:allow_once/, `write_file 被拒且 run_command 自动放行: ${rPerm.resultText}`);
    assert.equal(runPerm.permMode, "bypassPermissions", "W3-F1: 不得篡改本地 run.permMode");
    assert.ok(runPerm.denied.length >= 1, "应记录被拒工具");
    assert.equal(isAcpToolDisallowed("Write file", "write", ["Write"]), true);
    assert.equal(isAcpToolAllowed("run_command", "execute", ["Bash"]), true);

    // 2b. W3-F2: 冷启动握手期间点停止（cancelAcp）立即 destroyClient 收尾，不等 10s
    const runStop = { id: "r-stop-init", aborted: false };
    const tStop0 = Date.now();
    const stopTimer = setTimeout(() => {
      runStop.aborted = true;
      runStop.cancelAcp?.();
    }, 30);
    const rStop = await runAcpTurn({
      bin: process.execPath,
      args: [mockPath],
      cwd: root,
      env: { ...process.env, MOCK_MODE: "lock", MOCK_TAG: "S" },
      prompt: "stop-during-init",
      run: runStop,
      emit: () => {},
      keepAlive: false,
    });
    clearTimeout(stopTimer);
    assert.equal(rStop.ok, false);
    assert.ok(Date.now() - tStop0 < 1500, `冷启握手点停止应立即收尾而非等超时: ${Date.now() - tStop0}ms`);

    // 3. 超时置 run.timedOut = true
    const runTo = { id: "r-to" };
    const rTo = await runAcpTurn({
      bin: process.execPath,
      args: [mockPath],
      cwd: root,
      env: { ...process.env, MOCK_MODE: "timeout", MOCK_TAG: "T" },
      prompt: "slow",
      timeoutMs: 150,
      run: runTo,
      emit: () => {},
      keepAlive: false,
    });
    assert.equal(rTo.ok, false);
    assert.equal(rTo.timedOut, true);
    assert.equal(runTo.timedOut, true);

    // 4. 取消态：未完结工具发 cancelled:true 且 is_error:false，且 tool_use 带 kind/rawName 并进入 run.sideTools
    const evs = [];
    const runCan = { id: "r-can", log: [], sideTools: new Map() };
    const rCan = await runAcpTurn({
      bin: process.execPath,
      args: [mockPath],
      cwd: root,
      env: { ...process.env, MOCK_MODE: "cancel", MOCK_TAG: "C" },
      prompt: "cancel-me",
      run: runCan,
      emit: (ev) => { evs.push(ev); runEmit(runCan, ev); },
      keepAlive: false,
    });
    assert.equal(rCan.ok, true);
    const tu = evs.find((e) => e.type === "tool_use" && e.id === "tc-1");
    assert.ok(tu && tu.kind === "execute" && tu.rawName === "run_command");
    const trEv = evs.find((e) => e.type === "tool_result" && e.id === "tc-1");
    assert.ok(trEv && trEv.cancelled === true && trEv.is_error === false, JSON.stringify(trEv));
    assert.equal(runCan.sideTools.size, 0, "tool_result 回来后应销账");

    // 验证仅发 tool_use（未发 tool_result，模拟进程被强杀）时，ACP 友好名与 kind 都能进 sideTools
    const runSide = { id: "r-side", log: [] };
    runEmit(runSide, { type: "tool_use", id: "s1", name: "Run command", kind: "execute", input: { CommandLine: "ls -la" } });
    runEmit(runSide, { type: "tool_use", id: "s2", name: "Write file", kind: "write", input: { Path: "/tmp/a.txt" } });
    assert.equal(runSide.sideTools.size, 2);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

// ── C-06.2: sched.mjs 已停用任务不排重试 ─────────────────────────────────
test("C-06.2: sched.mjs 已停用任务（t.on=false）在 RECOVER_HOOKS 中绝不排重试", () => {
  const id = "w3-disabled-retry-" + Date.now();
  const task = {
    id,
    name: "disabled-task",
    prompt: "ping",
    on: false,
    freq: { kind: "daily", time: "09:00" },
    nextAt: null,
    session: "new",
    projectId: null,
    busy: "run",
    retry: 2,
    limitCost: 0,
    limitMin: 15,
  };
  S.DB.tasks.push(task);
  try {
    const fakeRun = { id: "run-rec-" + Date.now(), sched: { taskId: id }, startedAt: Date.now() - 1000, sessionId: null };
    for (const h of RECOVER_HOOKS) h([fakeRun], { runs: [fakeRun], queue: [], handoffs: [] });
    assert.equal(S.hasRetry(id), false, "已停用任务恢复失败后绝不得排重试");
  } finally {
    const i = S.DB.tasks.indexOf(task);
    if (i >= 0) S.DB.tasks.splice(i, 1);
  }
});

// ── C-06.3: 内置 4 个 ACP 预设默认 inlineImages:true，用户可显式关闭 ──────
test("C-06.3: 4 个 ACP 预设默认 inlineImages=true 且允许用户覆盖为 false", () => {
  for (const id of ["antigravity", "antigravity-enterprise", "gemini-key", "gemini-custom"]) {
    const p = providerById(id);
    assert.ok(p, `应存在预设 ${id}`);
    assert.equal(p.inlineImages, true, `${id} 应默认 inlineImages: true`);
    assert.equal(wantsInline(p), true, `${id} wantsInline 应为 true`);
  }
  // 用户显式关掉 antigravity 的 inlineImages
  const res = upsertProvider("antigravity", { inlineImages: false });
  assert.equal(res.error, undefined);
  assert.equal(providerById("antigravity").inlineImages, false);
  assert.equal(wantsInline(providerById("antigravity")), false);
  // 还原
  upsertProvider("antigravity", { inlineImages: true });
  assert.equal(providerById("antigravity").inlineImages, true);
});

// ── C-06.5 + W3-F3: reconcile.mjs 检查 PATHS.agy 缺失与 .agy-uninstalled ──
test("C-06.5 + W3-F3: reconcileNow 在 PATHS.agy 缺失时报 agy error；有 .agy-uninstalled 标记时不误报", async () => {
  const prevAgy = PATHS.agy;
  PATHS.agy = path.join(CFG.workspace, "definitely-missing-agy-bin");
  const flagFile = PREFIX ? path.join(path.dirname(PREFIX), ".agy-uninstalled") : "";
  try {
    if (flagFile) fs.rmSync(flagFile, { force: true });
    const r = await reconcileNow();
    const hit = r.findings.find((f) => f.key === "agy" && f.level === "error");
    assert.ok(hit, `应检出缺失 agy: ${JSON.stringify(r.findings)}`);
    assert.deepEqual(hit.act, { t: "agy" });

    if (flagFile) {
      fs.writeFileSync(flagFile, "1\n");
      const r2 = await reconcileNow();
      assert.equal(r2.findings.some((f) => f.key === "agy"), false, ".agy-uninstalled 存在时不得误报红");
    }
  } finally {
    PATHS.agy = prevAgy;
    if (flagFile) fs.rmSync(flagFile, { force: true });
  }
});

// ── C-07: Java 宿主四项修复契约 + install-agy.mjs 版本参数实测 ───────────
test("C-07.1: Java 宿主（Priv / Updater / Share / FactoryReset）源码契约核验", () => {
  const priv = ["Priv.java", "PrivAuthGate.java", "PrivBinderHelper.java", "PrivCommandExec.java"]
    .map((f) => fs.readFileSync(path.join(REPO, "android/java/ha/chi/neo", f), "utf8"))
    .join("\n");
  assert.match(priv, /"agy"\.equals\(who\)\s*\|\|\s*"claude"\.equals\(who\)/);
  assert.match(priv, /"claude"\.equals\(item\)\s*\|\|\s*"agy"\.equals\(item\)(?:\s*\|\|\s*"codex"\.equals\(item\))?/);
  assert.match(priv, /isCli\s*&&\s*ver\.trim\(\)\.isEmpty\(\)/);

  const upd = ["Updater.java", "UpdaterAppFlow.java", "UpdaterClaudeFlow.java", "UpdaterDevkitStaging.java", "UpdaterDevkitOps.java", "UpdaterVersionHelper.java"]
    .map((f) => fs.readFileSync(path.join(REPO, "android/java/ha/chi/neo", f), "utf8"))
    .join("\n");
  assert.match(upd, /p\.waitFor\(30,\s*(?:java\.util\.concurrent\.)?TimeUnit\.SECONDS\)/);
  assert.match(upd, /if\s*\((?:u\.)?pinned\(\)\)/);
  assert.match(upd, /id\.equals\("claude"\)\s*\|\|\s*id\.equals\("agy"\)/);

  const share = fs.readFileSync(path.join(REPO, "android/java/ha/chi/neo/Share.java"), "utf8");
  assert.match(share, /hachineo-auth\.json/);
  assert.match(share, /\.gemini\/antigravity-cli\/settings/);
  assert.match(share, /\.config\/antigravity/);
  assert.match(share, /\.antigravity/);

  const reset = fs.readFileSync(path.join(REPO, "android/java/ha/chi/neo/FactoryReset.java"), "utf8");
  assert.match(reset, /"\.hachineo"/);
  assert.match(reset, /MOVE\s*=\s*\{[\s\S]*?\.gemini\/antigravity-cli\/settings\.json[\s\S]*?\};/);
  assert.match(reset, /KEYS\s*=\s*\{[\s\S]*?\.config\/antigravity[\s\S]*?\.antigravity[\s\S]*?\.cache\/hachineo-auth\.json[\s\S]*?\};/);
  assert.match(reset, /collectAgyCreds/);
  assert.match(reset, /"brain"\.equals\(name\)/);
});

test("C-07.2: install-agy.mjs 传入具体版本号时透传版本并校验，版本不符时报错且不覆写 current", () => {
  const root = path.join(CFG.workspace, "w3-install-agy");
  const fakeHome = path.join(root, "home");
  const fakePrefix = path.join(root, "usr");
  fs.rmSync(root, { recursive: true, force: true });
  fs.mkdirSync(path.join(fakePrefix, "bin"), { recursive: true });
  fs.mkdirSync(fakeHome, { recursive: true });
  const shBin = fs.existsSync("/system/bin/sh") ? "/system/bin/sh" : "/bin/sh";
  const fakeCurl = path.join(fakePrefix, "bin/curl");
  const mockScriptFile = path.join(root, "mock-install.sh");
  // 假 curl 直接把 mock-install.sh 原文吐到 stdout
  fs.writeFileSync(fakeCurl, `#!${shBin}\ncat "${mockScriptFile}"\n`, { mode: 0o755 });

  const installer = path.join(REPO, "android/assets/scripts/install-agy.mjs");
  try {
    // 1. 支持 --version 的上游脚本：精准安装 1.9.9
    fs.writeFileSync(mockScriptFile, `#!${shBin}
DIR=""
VER=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --dir) DIR="$2"; shift 2 ;;
    --version) VER="$2"; shift 2 ;;
    *) shift ;;
  esac
done
mkdir -p "$DIR"
cat > "$DIR/agy" <<EOF
#!${shBin}
echo "agy \${VER:-1.5.13}"
EOF
chmod 0755 "$DIR/agy"
`);
    const ok = spawnSync(process.execPath, [installer, "1.9.9"], {
      env: { ...process.env, HOME: fakeHome, PREFIX: fakePrefix },
      encoding: "utf8",
    });
    assert.equal(ok.status, 0, `支持 --version 应安装成功: ${ok.stderr}\n${ok.stdout}`);
    const cur1 = fs.readlinkSync(path.join(fakeHome, ".local/share/hachineo/agy/current"));
    assert.equal(cur1, "1.9.9");

    // 2. 忽略版本号的上游脚本：请求 1.8.0 但脚本装出 2.0.0 -> 必须报错退出且不覆盖 current(1.9.9)
    fs.writeFileSync(mockScriptFile, `#!${shBin}
DIR=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --dir) DIR="$2"; shift 2 ;;
    *) shift ;;
  esac
done
mkdir -p "$DIR"
cat > "$DIR/agy" <<EOF
#!${shBin}
echo "agy 2.0.0"
EOF
chmod 0755 "$DIR/agy"
`);
    const bad = spawnSync(process.execPath, [installer, "1.8.0"], {
      env: { ...process.env, HOME: fakeHome, PREFIX: fakePrefix },
      encoding: "utf8",
    });
    assert.notEqual(bad.status, 0, "上游返回不匹配版本时必须报错退出");
    assert.match(bad.stderr, /1\.8\.0.*2\.0\.0/);
    assert.equal(fs.readlinkSync(path.join(fakeHome, ".local/share/hachineo/agy/current")), "1.9.9", "失败不得覆盖原 current 软链");
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});
