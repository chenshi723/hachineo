// R2 红军缺陷回归单测（Team 2：安全守卫、网关审批透传、用量账本接线、存储防误删与生态配置）
// 覆盖：R2-P0-02, R2-P0-03, R2-P1-03, R2-P0-04, R2-P1-04, R2-P0-06, R2B-P2-02,
//       R2-C-P0-01/R2-C-P1-01, R2-P1-01, R2-P1-02, R2-P1-05, R2B-P2-01
import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { createRequire } from "node:module";
import { Readable } from "node:stream";
import { fileURLToPath, pathToFileURL } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(HERE, "..", "..");
const GW_URL = pathToFileURL(path.join(REPO_ROOT, "gateway", "gw") + path.sep).href;
const GUARD_URL = pathToFileURL(path.join(REPO_ROOT, "gateway", "guard") + path.sep).href;
const require = createRequire(import.meta.url);

function pickMockOwnPkg(preferred = "ha.chi.codnexture") {
  try { fs.lstatSync(`/data/user/0/${preferred}`); return preferred; }
  catch (e) { return (e && (e.code === "EACCES" || e.code === "EPERM")) ? "ha.chi.codnextsim" : preferred; }
}
const MOCK_OWN_PKG = pickMockOwnPkg();

// 支持直接 node --test 单跑与 node scripts/test.mjs 统一跑（隔离家目录与运行环境）
let _autoTmp = null;
if (!process.env.CCAPP_TEST) {
  _autoTmp = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-r2-sec-"));
  const home = path.join(_autoTmp, "home");
  const ws = path.join(home, "workspace");
  const rt = path.join(_autoTmp, "runtime");
  const sh = path.join(_autoTmp, "shared");
  const pfx = path.join(_autoTmp, "usr");
  fs.mkdirSync(ws, { recursive: true });
  fs.mkdirSync(rt, { recursive: true });
  fs.mkdirSync(sh, { recursive: true });
  fs.mkdirSync(pfx, { recursive: true });
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = home;
  process.env.HOME = home;
  process.env.CCAPP_WORKSPACE = ws;
  process.env.CCAPP_RUNTIME = rt;
  process.env.CCAPP_SHARED = sh;
  process.env.CCAPP_PREFIX = pfx;
  process.env.CCAPP_DATA_DIR = _autoTmp;
  after(() => {
    try { fs.rmSync(_autoTmp, { recursive: true, force: true }); } catch { /* 清理临时沙箱 */ }
  });
}

const { CFG } = await import("../gw/config.mjs");
const { judge: ccGuardJudge } = await import("../guard/cc-guard.mjs");
const { SHELL_ENV_EXCLUDES, buildSafeConfigToml, inspectCommand } = await import("../gw/codex-guard.mjs");
const { buildForbiddenRoots, makeApprovalDispatcher, targetsPrivateCreds } = await import("../gw/codex-turn-approval.mjs");
const { consumeMatchingReceipt } = await import("../gw/codex-usage-receipt.mjs");
const { BOOT } = await import("../gw/bus.mjs");
const { runCodexTurn } = await import("../gw/codex-turn.mjs");
const { bindCodexEnginePorts } = await import("../gw/engine-codex-adapter.mjs");
const { askCard, createAcpPermissionHandler, permView } = await import("../gw/run-permissions.mjs");
const { routeRun } = await import("../gw/run.mjs");
const { RUNS } = await import("../gw/runs.mjs");
const { parseCodexMcpFromToml, writeCodexMcpToml } = await import("../gw/engine-catalog.mjs");
const { isVolatileTreeRel } = await import("../gw/userconf-paths.mjs");
const { skillDst } = await import("../gw/components.mjs");
const uiBlocks = require(path.join(REPO_ROOT, "gateway", "gw", "ui-blocks.js"));

function makeSandbox(prefix = "codex-r2-box-") {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), prefix));
  const home = path.join(root, "home");
  const workspace = path.join(home, "workspace");
  const codexHome = path.join(home, ".codex");
  const runtime = path.join(root, "runtime");
  const shared = path.join(root, "shared");
  const usrPrefix = path.join(root, "usr");
  fs.mkdirSync(workspace, { recursive: true });
  fs.mkdirSync(codexHome, { recursive: true });
  fs.mkdirSync(runtime, { recursive: true });
  fs.mkdirSync(shared, { recursive: true });
  fs.mkdirSync(usrPrefix, { recursive: true });
  return { root, home, workspace, codexHome, runtime, shared, usrPrefix };
}

function runInSandbox(box, scriptBody, extraEnv = {}) {
  const env = {
    ...process.env,
    HOME: box.home,
    CCAPP_HOME: box.home,
    CCAPP_WORKSPACE: box.workspace,
    CCAPP_RUNTIME: box.runtime,
    CCAPP_SHARED: box.shared,
    CCAPP_PREFIX: box.usrPrefix,
    CCAPP_DATA_DIR: box.root,
    CODEX_HOME: box.codexHome,
    CCAPP_TEST: "1",
    APP_ENGINE: "codex",
    CCAPP_ENGINE: "codex",
    ...extraEnv,
  };
  const scriptPath = path.join(box.root, `_run_${Date.now()}_${Math.random().toString(36).slice(2)}.mjs`);
  fs.writeFileSync(scriptPath, scriptBody, "utf8");
  try {
    const out = execFileSync(process.execPath, [scriptPath], {
      env,
      encoding: "utf8",
      timeout: 25_000,
    });
    const lines = out.trim().split("\n").filter(Boolean);
    return JSON.parse(lines[lines.length - 1]);
  } finally {
    try { fs.unlinkSync(scriptPath); } catch { /* 清理临时脚本 */ }
  }
}

function makeStoredZip(entries) {
  const locals = [];
  const centrals = [];
  let offset = 0;
  for (const { name, content } of entries) {
    const nameBuf = Buffer.from(name, "utf8");
    const dataBuf = Buffer.isBuffer(content) ? content : Buffer.from(String(content), "utf8");
    const local = Buffer.alloc(30 + nameBuf.length);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(20, 4);
    local.writeUInt16LE(0, 6);
    local.writeUInt16LE(0, 8);
    local.writeUInt32LE(0, 14);
    local.writeUInt32LE(dataBuf.length, 18);
    local.writeUInt32LE(dataBuf.length, 22);
    local.writeUInt16LE(nameBuf.length, 26);
    local.writeUInt16LE(0, 28);
    nameBuf.copy(local, 30);
    locals.push(local, dataBuf);

    const central = Buffer.alloc(46 + nameBuf.length);
    central.writeUInt32LE(0x02014b50, 0);
    central.writeUInt16LE(20, 4);
    central.writeUInt16LE(20, 6);
    central.writeUInt16LE(0, 8);
    central.writeUInt16LE(0, 10);
    central.writeUInt32LE(0, 16);
    central.writeUInt32LE(dataBuf.length, 20);
    central.writeUInt32LE(dataBuf.length, 24);
    central.writeUInt16LE(nameBuf.length, 28);
    central.writeUInt16LE(0, 30);
    central.writeUInt16LE(0, 32);
    central.writeUInt16LE(0, 34);
    central.writeUInt16LE(0, 36);
    central.writeUInt32LE(0, 38);
    central.writeUInt32LE(offset, 42);
    nameBuf.copy(central, 46);
    centrals.push(central);

    offset += local.length + dataBuf.length;
  }
  const cdBuf = Buffer.concat(centrals);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(0, 4);
  eocd.writeUInt16LE(0, 6);
  eocd.writeUInt16LE(entries.length, 8);
  eocd.writeUInt16LE(entries.length, 10);
  eocd.writeUInt32LE(cdBuf.length, 12);
  eocd.writeUInt32LE(offset, 16);
  eocd.writeUInt16LE(0, 20);
  return Buffer.concat([...locals, cdBuf, eocd]);
}

// ── 1. [R2-P0-02] MCP approval 经 ccGuardJudge 拦截 device/* 与敏感路径 ──

describe("R2-P0-02: item/mcpToolCall/requestApproval 守卫拦截", () => {
  it("device/* 命中 ccGuardJudge 时阻断 unattended 与 allowedTools，强制人工确认且严禁 acceptForSession", async () => {
    const cwd = "/data/user/0/ha.chi.codnexture/files/home/workspace";
    const forbiddenRoots = buildForbiddenRoots(cwd);
    const askedUnattended = [];
    const unattendedDispatch = makeApprovalDispatcher({
      shard: { epoch: 3, pendingApprovalCount: 0 },
      boundEpoch: 3,
      evState: {},
      cwd,
      forbiddenRoots,
      allowedTools: ["mcp", "mcp:device/screen_tap", "screen_tap"],
      disallowedTools: [],
      getPermMode: () => "bypassPermissions",
      run: { unattended: true },
      askPermission: async (p) => { askedUnattended.push(p); return { behavior: "allow", always: true }; },
    });
    const resUnattended = await unattendedDispatch("item/mcpToolCall/requestApproval", {
      server: "device",
      tool: "screen_tap",
      arguments: { x: 100, y: 200 },
      itemId: "mcp-1",
    });
    assert.deepEqual(resUnattended, { decision: "decline" });
    assert.equal(askedUnattended.length, 0, "unattended 命中 guard 时不得弹出审批或通过 allowedTools 放行");

    const asked = [];
    const interactiveDispatch = makeApprovalDispatcher({
      shard: { epoch: 4, pendingApprovalCount: 0 },
      boundEpoch: 4,
      evState: {},
      cwd,
      forbiddenRoots,
      allowedTools: ["mcp", "mcp:device/screen_tap", "screen_tap"],
      disallowedTools: [],
      getPermMode: () => "bypassPermissions",
      run: { unattended: false },
      askPermission: async (p) => { asked.push(p); return { behavior: "allow", always: true }; },
    });
    const resInteractive = await interactiveDispatch("item/mcpToolCall/requestApproval", {
      server: "device",
      tool: "screen_tap",
      arguments: { x: 100, y: 200 },
      itemId: "mcp-2",
    });
    assert.equal(asked.length, 1, "即使 allowedTools 含 mcp，device/* 也必须交由人工确认");
    assert.equal(asked[0].guard?.risk, "high");
    assert.equal(asked[0].guard?.cat, "device:screen_input");
    assert.equal(asked[0].hasAlways, false);
    assert.equal(asked[0].isHumanCheckpoint, true, "device:* 每次均强制人工确认，禁止同轮缓存与跨轮 acceptForSession");
    assert.deepEqual(resInteractive, { decision: "accept" }, "即使返回 always:true 也绝不返回 acceptForSession");
  });

  it("非 device MCP 参数含敏感路径时阻断 unattended/allowedTools 与 acceptForSession，普通 MCP 照常工作", async () => {
    const cwd = "/data/user/0/ha.chi.codnexture/files/home/workspace";
    const forbiddenRoots = buildForbiddenRoots(cwd, [
      "/data/user/0/ha.chi.codnexture/files/home/.codex",
      "/data/user/0/ha.chi.codnexture/files/home/.codnexture",
    ]);

    const asked = [];
    const dispatch = makeApprovalDispatcher({
      shard: { epoch: 5, pendingApprovalCount: 0 },
      boundEpoch: 5,
      evState: {},
      cwd,
      forbiddenRoots,
      allowedTools: ["mcp", "fs", "read_any"],
      disallowedTools: [],
      getPermMode: () => "default",
      run: { unattended: false },
      askPermission: async (p) => { asked.push(p); return { behavior: "allow", always: true }; },
    });

    const rSecret = await dispatch("item/mcpToolCall/requestApproval", {
      server: "fs",
      tool: "read_any",
      arguments: { nested: { targetUri: "/data/user/0/ha.chi.codnexture/files/home/.codex/auth.json" } },
      itemId: "mcp-sec",
    });
    assert.equal(asked.length, 1);
    assert.equal(asked[0].guard?.risk, "high");
    assert.equal(asked[0].hasAlways, false);
    assert.equal(asked[0].isHumanCheckpoint, true);
    assert.deepEqual(rSecret, { decision: "accept" });

    // 无害 MCP（包括携带 Android 授权工作区路径）在 allowedTools 中仍可正常放行
    const rSafeAllowed = await dispatch("item/mcpToolCall/requestApproval", {
      server: "docs",
      tool: "search",
      arguments: { query: "how to write tests", path: `${cwd}/README.md` },
      itemId: "mcp-safe",
    });
    assert.equal(asked.length, 1, "无害 MCP 命中 allowedTools 时直接放行");
    assert.deepEqual(rSafeAllowed, { decision: "accept" });

    // 无 allowedTools 的无害 MCP 仍允许 acceptForSession
    const askedPlain = [];
    const plainDispatch = makeApprovalDispatcher({
      shard: { epoch: 5, pendingApprovalCount: 0 },
      boundEpoch: 5,
      evState: {},
      cwd,
      forbiddenRoots,
      allowedTools: [],
      disallowedTools: [],
      getPermMode: () => "default",
      run: { unattended: false },
      askPermission: async (p) => { askedPlain.push(p); return { behavior: "allow", always: true }; },
    });
    const rPlain = await plainDispatch("item/mcpToolCall/requestApproval", {
      server: "docs",
      tool: "search",
      arguments: { query: "api" },
      itemId: "mcp-plain",
    });
    assert.equal(askedPlain.length, 1);
    assert.equal(askedPlain[0].hasAlways, true);
    assert.deepEqual(rPlain, { decision: "accept" });
  });
});

// ── 2. [R2-P0-03 & R2-P1-03] Android 工作区写放行、高危拦截、CCAPP_PRIV_SESS 剥离与 originRunId 清理 ──

describe("R2-P0-03 & R2-P1-03: Android 工作区写策略、环境防泄密与温分片子进程清理", () => {
  const ws = `/data/user/0/${MOCK_OWN_PKG}/files/home/workspace`;

  it("放行 Android 授权工作区内正常写操作（不再被 SENSITIVE_WRITE_RE 静默硬拒绝）", async () => {
    const allowedWorkspaceWrites = [
      `rm -rf ${ws}/dist`,
      `rm -f ${ws}/tmp.log`,
      `cp ${ws}/a.txt ${ws}/b.txt`,
      `mv /data/data/${MOCK_OWN_PKG}/files/home/workspace/a.txt ${ws}/c.txt`,
      `chmod +x ${ws}/scripts/build.sh`,
      `sed -i 's/old/new/' ${ws}/src/app.js`,
      `echo hello > ${ws}/out.txt`,
      `echo sample > ${ws}/.env.example`,
    ];
    for (const cmd of allowedWorkspaceWrites) {
      const res = inspectCommand(cmd, { mode: "strict", cwd: ws, workspaceRoot: ws });
      assert.notEqual(res.decision, "deny", `授权工作区正常写操作不应静默硬拒绝: ${cmd}`);
    }

    // 通过 makeApprovalDispatcher 传入 cwd/workspaceRoot 触发审批弹窗而非静默 decline
    const asked = [];
    const dispatch = makeApprovalDispatcher({
      shard: { epoch: 2, pendingApprovalCount: 0 },
      boundEpoch: 2,
      evState: {},
      cwd: ws,
      forbiddenRoots: buildForbiddenRoots(ws),
      getPermMode: () => "default",
      run: { unattended: false },
      askPermission: async (p) => { asked.push(p); return { behavior: "allow" }; },
    });
    const dec = await dispatch("item/commandExecution/requestApproval", {
      command: `echo ok > ${ws}/hello.txt`,
      cwd: ws,
      itemId: "cmd-ws-1",
    });
    assert.equal(asked.length, 1);
    assert.deepEqual(dec, { decision: "accept" });
  });

  it("强拦截应用内部敏感目录、跨包路径、路径穿越与多目标夹带攻击", () => {
    const forbiddenCmds = [
      "rm -rf /",
      "rm -rf /*",
      "echo x > /data/user/0/ha.chi.codnexture/shared_prefs/prefs.xml",
      "rm -f /data/data/ha.chi.codnexture/databases/app.db",
      "echo x > /data/user/0/ha.chi.codnexture/files/app/server.mjs",
      "cp a /data/user/0/ha.chi.codnexture/files/gw/run.mjs",
      "chmod +x /data/user/0/ha.chi.codnexture/files/usr/bin/node",
      "echo x > /data/user/0/ha.chi.codnexture/files/.priv.sock",
      "echo x > /data/user/0/ha.chi.codnexture/files/home/.codex/config.toml",
      "echo x > /data/user/0/ha.chi.codnexture/files/home/.claude/settings.json",
      "echo x > /data/user/0/ha.chi.codnexture/files/home/.gateway-token",
      `echo SECRET=1 > ${ws}/.env`,
      `echo bad > ${ws}/.git/hooks/pre-commit`,
      // 跨包与非当前工作区目录
      "echo pwn > /data/user/0/ha.chi.neo/files/home/workspace/pwn.txt",
      "rm -rf /data/user/0/com.other.app/files/data",
      "echo x > /data/user/0/ha.chi.codnexture/files/home/outside.txt",
      // 多目标夹带（合法工作区路径 + 敏感目标）
      `cp ${ws}/a /data/user/0/ha.chi.neo/shared_prefs/x`,
      `echo ok > ${ws}/a.txt && rm -rf /data/user/0/com.other.app/files/x`,
      // 路径穿越
      `rm -rf ${ws}/../.codex/auth.json`,
      `cp ${ws}/a ${ws}/../escape.txt`,
    ];
    for (const cmd of forbiddenCmds) {
      const res = inspectCommand(cmd, { mode: "auto", cwd: ws, workspaceRoot: ws });
      assert.equal(res.decision, "deny", `高危写入必须硬拒绝: ${cmd}`);
    }
  });

  it("R2-P1-03: SHELL_ENV_EXCLUDES 包含 CCAPP_PRIV_SESS 且不写入分片 config.toml", () => {
    assert.equal(SHELL_ENV_EXCLUDES.includes("CCAPP_PRIV_SESS"), true);
    const toml = buildSafeConfigToml({
      cwd: ws,
      trusted: true,
      env: {
        CCAPP_PRIV_SESS: "super-secret-priv-sess-999",
        CCAPP_PRIV_SOCK: "/data/user/0/ha.chi.codnexture/files/.priv.sock",
        CCAPP_GW_TOKEN: "gw-secret-token",
      },
    });
    assert.ok(!toml.includes("super-secret-priv-sess-999"), "CCAPP_PRIV_SESS 值绝不可落盘 config.toml");
    assert.ok(!/CCAPP_PRIV_SESS\s*=/.test(toml), "CCAPP_PRIV_SESS 绝不可出现在 [shell_environment_policy.set]");
    assert.ok(toml.includes('"CCAPP_PRIV_SESS"'), "exclude 列表必须显式排除 CCAPP_PRIV_SESS");
    assert.ok(toml.includes("CCAPP_PRIV_SOCK ="), "非敏感路径 CCAPP_PRIV_SOCK 应保留");
  });

  it("R2-P1-03: 温分片复用后清理残留子进程同时清理 shard.originRunId 与当前 runId", async () => {
    const killed = [];
    let reqHandler = null;
    const fakeClient = {
      pid: process.pid,
      closed: false,
      child: null,
      isAlive: () => true,
      getHandlers: () => ({ onClose: () => {} }),
      setHandlers: (h) => { reqHandler = h; },
      threadResume: async () => ({ thread: { id: "thread-warm-1" } }),
      threadStart: async () => ({ thread: { id: "thread-warm-1" } }),
      turnStart: async () => ({ turn: { id: "turn-warm-2" } }),
      turnInterrupt: async () => { throw new Error("interrupt rpc failed"); },
    };
    const fakeShard = {
      key: "k-warm",
      epoch: 1,
      client: fakeClient,
      originRunId: "run-origin-1",
      originStart: 12345,
      pendingApprovalCount: 0,
      loadedThreads: new Map([["thread-warm-1", "untrusted:default"]]),
      dirs: { codexHome: path.join(CFG.home, ".codex"), codexSqliteHome: path.join(CFG.home, ".codnexture", "shards", "_sqlite") },
    };
    const fakePool = {
      shards: new Map([["k-warm", fakeShard]]),
      sessions: new Map(),
      acquireShard: async () => fakeShard,
      bindSession: () => {},
      releaseShard: () => {},
      closeShardEntry: () => {},
      killRunChildren: (id, opts) => { killed.push({ id, signal: opts?.signal }); },
    };

    const run = { id: "run-reused-2", sessionId: "thread-warm-1", cwd: CFG.workspace, aborted: false };
    const p = runCodexTurn({
      bin: process.execPath,
      cwd: CFG.workspace,
      sessionId: "thread-warm-1",
      prompt: "test warm shard cleanup",
      model: "gpt-5.4",
      providerId: "codex-openai",
      apiKey: "sk-test-warm-shard",
      run,
      runId: "run-reused-2",
      pool: fakePool,
      emit: () => {},
    });
    // 等待 turnStart 完成并挂载 run.forceKillAcp / run.cancelCodex
    for (let i = 0; i < 40 && typeof run.forceKillAcp !== "function"; i++) {
      await new Promise((r) => setTimeout(r, 10));
    }
    assert.equal(typeof run.forceKillAcp, "function");
    run.forceKillAcp();
    await p;

    const killedIds = killed.map((x) => x.id);
    assert.ok(killedIds.includes("run-origin-1"), `必须清理 shard.originRunId，实际: ${JSON.stringify(killed)}`);
    assert.ok(killedIds.includes("run-reused-2"), `不同 runId 时两者都应清理，实际: ${JSON.stringify(killed)}`);
    assert.equal(reqHandler !== null, true);
  });
});

// ── 3. [R2-P0-04 & R2-P1-04] bindCodexBillSink 接通 + real turnId + 多步收据预算扣减 ──

describe("R2-P0-04 & R2-P1-04: 用量账本 BILL 接线与多步收据扣减", () => {
  it("server.mjs 接线 bindCodexBillSink，rollout 增量进内存 BILL 且后续 saveBill 不覆写丢账", () => {
    const serverSrc = fs.readFileSync(path.join(REPO_ROOT, "gateway", "server.mjs"), "utf8");
    assert.match(serverSrc, /noteTokenDelta/);
    assert.match(serverSrc, /getBillLastBrainBatchId/);
    assert.match(serverSrc, /setBillLastBrainBatchId/);
    assert.match(serverSrc, /bindBillSink/);

    const box = makeSandbox("codex-r2-bill-");
    try {
      const sid = "88888888-8888-4888-8888-000000000001";
      const t0 = Math.floor((Date.now() - 3600e3) / 3600e3) * 3600e3;
      const fp = path.join(box.codexHome, "sessions", "2026", "12", "17", `rollout-2026-12-17T01-00-00-${sid}.jsonl`);
      fs.mkdirSync(path.dirname(fp), { recursive: true });
      fs.writeFileSync(fp, [
        JSON.stringify({ timestamp: new Date(t0).toISOString(), type: "session_meta", payload: { id: sid, model_provider: "codex-openai" } }),
        JSON.stringify({
          timestamp: new Date(t0 + 1000).toISOString(),
          type: "event_msg",
          payload: { type: "token_count", info: { total_token_usage: { input_tokens: 1500, cached_input_tokens: 500, output_tokens: 250 } } },
        }),
      ].join("\n") + "\n");

      const out = runInSandbox(box, `
        const { bindCodexEnginePorts } = await import(${JSON.stringify(GW_URL + "engine-codex-adapter.mjs")});
        bindCodexEnginePorts();
        const { usagePort } = await import(${JSON.stringify(GW_URL + "engine-port.mjs")});
        const P = await import(${JSON.stringify(GW_URL + "providers.mjs")});
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});

        // 模拟 server.mjs 启动接线
        const sink = { billAdd: P.noteTokenDelta, getLastBatchId: P.getBillLastBrainBatchId, setLastBatchId: P.setBillLastBrainBatchId };
        if (typeof usagePort().bindBillSink === "function") usagePort().bindBillSink(sink);
        else usagePort().startUsageSync({ bindOnly: true, billSink: sink });

        // 定时后台扫不传 billAdd 参数 -> 仍须进入内存 BILL
        const scan = await CU.scanCodexRollouts();
        const memBeforeSave = structuredClone(P.BILL["codex-openai"]?.tok || []);
        const batchInMem = P.getBillLastBrainBatchId();

        // 触发另一厂商增量并落盘（若此前绕过内存 BILL，此处 flushBill 会把 codex-openai 覆写清零！）
        P.noteTokenDelta("codex-chatgpt", { i: 200, o: 50, c: 0 }, ${t0 + 2000});
        P.flushBill(true);
        console.log(JSON.stringify({ scan, memBeforeSave, batchInMem }));
      `);

      assert.equal(out.scan.addedBillSteps, 1);
      assert.deepEqual(out.memBeforeSave[0].slice(1), [1000, 250, 500], "rollout 增量必须进入内存 BILL");
      assert.ok(out.batchInMem, "lastBrainBatchId 必须同步到内存 BILL");

      const billDisk = JSON.parse(fs.readFileSync(path.join(box.home, "ccapp-billing.json"), "utf8"));
      assert.deepEqual(billDisk["codex-openai"].tok[0].slice(1), [1000, 250, 500], "后续 saveBill 不得覆写丢失 rollout 记账");
      assert.deepEqual(billDisk["codex-chatgpt"].tok[0].slice(1), [200, 50, 0]);
      assert.equal(billDisk.__meta?.lastBrainBatchId, out.batchInMem);
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("R2-P1-04: run-settle 透传真实 turnId，多步 tool-call 回合按剩余收据预算逐步扣减不双倍计费", () => {
    const box = makeSandbox("codex-r2-multistep-");
    try {
      const sid1 = "99999999-9999-4999-8999-000000000001";
      const sid2 = "99999999-9999-4999-8999-000000000002";
      const t0 = Date.now();
      const fp1 = path.join(box.codexHome, "sessions", "2026", "12", "17", `rollout-2026-12-17T02-00-00-${sid1}.jsonl`);
      const fp2 = path.join(box.codexHome, "sessions", "2026", "12", "17", `rollout-2026-12-17T02-05-00-${sid2}.jsonl`);
      fs.mkdirSync(path.dirname(fp1), { recursive: true });
      // 先只写 session_meta，让 run-settle 走 RPC fallback 收据路径
      fs.writeFileSync(fp1, JSON.stringify({ timestamp: new Date(t0).toISOString(), type: "session_meta", payload: { id: sid1, model_provider: "codex-chatgpt" } }) + "\n");
      fs.writeFileSync(fp2, JSON.stringify({ timestamp: new Date(t0).toISOString(), type: "session_meta", payload: { id: sid2, model_provider: "codex-openai" } }) + "\n");

      const step1 = runInSandbox(box, `
        const { bindCodexEnginePorts } = await import(${JSON.stringify(GW_URL + "engine-codex-adapter.mjs")});
        bindCodexEnginePorts();
        const RS = await import(${JSON.stringify(GW_URL + "run-settle.mjs")});
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const P = await import(${JSON.stringify(GW_URL + "providers.mjs")});
        CU.bindCodexBillSink({ billAdd: P.noteTokenDelta, getLastBatchId: P.getBillLastBrainBatchId, setLastBatchId: P.setBillLastBrainBatchId });

        // 场景 A：acpRes 带真实 turnId，总用量 = (3000 in, 1800 cache, 300 out)
        const settleA = RS.createTurnUsageSettler({
          run: { id: "run-real-1", sessionId: ${JSON.stringify(sid1)}, auto: null },
          P: { id: "codex-chatgpt", login: true },
          model: "gpt-5.4",
          message: "multi-step turn with real turnId",
          deps: { acpPool: new Map(), refreshAgyQuotaSoon: () => {} },
        });
        await settleA({ ok: true, turnId: "codex-turn-real-42", model: "gpt-5.4", usage: { input_tokens: 3000, cached_input_tokens: 1800, output_tokens: 300 } });

        // 场景 B：acpRes 无 turnId（fallback run:run-fb-1），总用量 = (2000 in, 1000 cache, 200 out)
        const settleB = RS.createTurnUsageSettler({
          run: { id: "run-fb-1", sessionId: ${JSON.stringify(sid2)}, auto: null },
          P: { id: "codex-openai", login: false },
          model: "gpt-5.4",
          message: "multi-step fallback turn",
          deps: { acpPool: new Map(), refreshAgyQuotaSoon: () => {} },
        });
        await settleB({ ok: true, model: "gpt-5.4", usage: { input_tokens: 2000, cached_input_tokens: 1000, output_tokens: 200 } });

        const stateRaw = JSON.parse(await (await import("node:fs")).promises.readFile(${JSON.stringify(path.join(box.home, ".cache", "ccapp-codex-usage-state.json"))}, "utf8"));
        console.log(JSON.stringify({ receiptKeys: Object.keys(stateRaw.receipts) }));
      `);
      assert.ok(step1.receiptKeys.includes("codex-turn-real-42"), "run-settle 应使用 acpRes.turnId 记录收据");
      assert.ok(step1.receiptKeys.includes("run:run-fb-1"), "缺省 turnId 时回退 run:<id>");

      // 追加 3 步同 turn_id 的 rollout 事件（累计总和正好 3000/1800/300）
      fs.appendFileSync(fp1, [
        JSON.stringify({ timestamp: new Date(t0 + 100).toISOString(), type: "turn_context", payload: { turn_id: "codex-turn-real-42", model: "gpt-5.4" } }),
        JSON.stringify({ timestamp: new Date(t0 + 200).toISOString(), type: "event_msg", payload: { type: "token_count", info: { total_token_usage: { input_tokens: 1000, cached_input_tokens: 600, output_tokens: 100 } } } }),
        JSON.stringify({ timestamp: new Date(t0 + 400).toISOString(), type: "event_msg", payload: { type: "token_count", info: { total_token_usage: { input_tokens: 2500, cached_input_tokens: 1500, output_tokens: 250 } } } }),
        JSON.stringify({ timestamp: new Date(t0 + 600).toISOString(), type: "event_msg", payload: { type: "token_count", info: { total_token_usage: { input_tokens: 3000, cached_input_tokens: 1800, output_tokens: 300 } } } }),
      ].join("\n") + "\n");

      // 场景 B 追加 2 步无 turn_id 的子步骤（累计 2000/1000/200）+ 第 3 步真正新回合（+400/+200/+40）
      fs.appendFileSync(fp2, [
        JSON.stringify({ timestamp: new Date(t0 + 200).toISOString(), type: "event_msg", payload: { type: "token_count", info: { total_token_usage: { input_tokens: 800, cached_input_tokens: 400, output_tokens: 80 } } } }),
        JSON.stringify({ timestamp: new Date(t0 + 400).toISOString(), type: "event_msg", payload: { type: "token_count", info: { total_token_usage: { input_tokens: 2000, cached_input_tokens: 1000, output_tokens: 200 } } } }),
        JSON.stringify({ timestamp: new Date(t0 + 900).toISOString(), type: "event_msg", payload: { type: "token_count", info: { total_token_usage: { input_tokens: 2400, cached_input_tokens: 1200, output_tokens: 240 } } } }),
      ].join("\n") + "\n");

      const step2 = runInSandbox(box, `
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const UL = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});
        const P = await import(${JSON.stringify(GW_URL + "providers.mjs")});
        CU.bindCodexBillSink({ billAdd: P.noteTokenDelta, getLastBatchId: P.getBillLastBrainBatchId, setLastBatchId: P.setBillLastBrainBatchId });
        const scan = await CU.scanCodexRollouts();
        CU.flushCodexUsageState(true);
        const snap = UL.getUsageSnapshot("quarter");
        let sumI = 0, sumC = 0, sumO = 0, s1 = 0, s2 = 0;
        for (const b of Object.values(snap.quarters)) {
          sumI += b.i; sumC += b.c; sumO += b.o;
          s1 += (b.st[${JSON.stringify(sid1)}] || 0);
          s2 += (b.st[${JSON.stringify(sid2)}] || 0);
        }
        console.log(JSON.stringify({ scan, sumI, sumC, sumO, s1, s2 }));
      `);

      assert.equal(step2.scan.addedUsageSteps, 1, "6 步中 5 步被收据预算吸收，仅新回合第 3 步入账");
      assert.equal(step2.sumI, 3000 + 2000 + 400, "零双倍计费");
      assert.equal(step2.sumC, 1800 + 1000 + 200);
      assert.equal(step2.sumO, 300 + 200 + 40);
      assert.equal(step2.s1, 3000 + 300, "sid1 3 步 rollout 完全被同 turnId 收据扣减，零重复");
      assert.equal(step2.s2, 2400 + 240, "sid2 前 2 步被 fallback 收据逐步扣减，第 3 步准确入账");
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });
});

// ── 4. [R2-P0-06 & R2B-P2-02] storage.mjs 保护 _sqlite 并统计 Codex rollout ──

describe("R2-P0-06 & R2B-P2-02: storage.mjs 保护 shards/_sqlite 与统计 Codex 会话 rollout", () => {
  it("NEVER 覆盖浅层 JUNK_ALLOW 保护 ~/.codnexture/shards/_sqlite，junkUnits 跳过 _sqlite，sessionSizes 纳入 sessions 与 archived_sessions", () => {
    const box = makeSandbox("codex-r2-storage-");
    try {
      const shardsDir = path.join(box.home, ".codnexture", "shards");
      const sqliteDir = path.join(shardsDir, "_sqlite");
      const sqliteFile = path.join(sqliteDir, "state_5.sqlite");
      const staleShard = path.join(shardsDir, "stale-old-shard");
      const staleFile = path.join(staleShard, "debug.log");
      fs.mkdirSync(sqliteDir, { recursive: true });
      fs.mkdirSync(staleShard, { recursive: true });
      fs.writeFileSync(sqliteFile, "SQLite format 3\0important-thread-index");
      fs.writeFileSync(staleFile, "x".repeat(512));

      // 把 _sqlite 与 stale-old-shard 都改到 60 天前（模拟超过 30 天垃圾清理线）
      const oldSec = (Date.now() - 60 * 86400e3) / 1000;
      for (const p of [sqliteFile, sqliteDir, staleFile, staleShard]) fs.utimesSync(p, oldSec, oldSec);

      // 构造 Codex sessions 与 archived_sessions 的 rollout .jsonl
      const sidA = "aaaaaaaa-aaaa-4aaa-8aaa-000000000001";
      const sidB = "bbbbbbbb-bbbb-4bbb-8bbb-000000000002";
      const rollA = path.join(box.codexHome, "sessions", "2026", "12", "17", `rollout-2026-12-17T01-00-00-${sidA}.jsonl`);
      const rollB = path.join(box.codexHome, "archived_sessions", "2026", "11", "01", `rollout-2026-11-01T01-00-00-${sidB}.jsonl`);
      fs.mkdirSync(path.dirname(rollA), { recursive: true });
      fs.mkdirSync(path.dirname(rollB), { recursive: true });
      const dataA = JSON.stringify({ type: "session_meta", payload: { id: sidA } }) + "\n" + "a".repeat(2048);
      const dataB = JSON.stringify({ type: "session_meta", payload: { id: sidB } }) + "\n" + "b".repeat(4096);
      fs.writeFileSync(rollA, dataA);
      fs.writeFileSync(rollB, dataB);

      const out = runInSandbox(box, `
        const { bindCodexEnginePorts } = await import(${JSON.stringify(GW_URL + "engine-codex-adapter.mjs")});
        bindCodexEnginePorts();
        const ST = await import(${JSON.stringify(GW_URL + "storage.mjs")});
        const rmDirRes = await ST.rmCheckedAsync(${JSON.stringify(sqliteDir)}, [${JSON.stringify(shardsDir)}]);
        const rmFileRes = await ST.rmCheckedAsync(${JSON.stringify(sqliteFile)}, [${JSON.stringify(shardsDir)}]);
        const before = await ST.scanStorage({ fresh: true });
        const cleaned = await ST.cleanStorage(["junk"]);
        const after = await ST.scanStorage({ fresh: true });
        console.log(JSON.stringify({ rmDirRes, rmFileRes, before, cleaned, after }));
      `);

      assert.deepEqual(out.rmDirRes, { ok: false, why: "protected" }, "NEVER 必须压过浅层 JUNK_ALLOW 保护 _sqlite 目录");
      assert.deepEqual(out.rmFileRes, { ok: false, why: "protected" }, "NEVER 必须保护 _sqlite 下任意子文件");
      assert.equal(fs.existsSync(sqliteFile), true, "执行 junk 清理后 _sqlite/state_5.sqlite 必须完好无损");
      assert.equal(fs.existsSync(staleShard), false, "过期普通分片目录仍应正常清理");

      assert.ok(out.before.sessions.count >= 2, `sessionSizes 必须计入 Codex rollout，实得 ${out.before.sessions.count}`);
      assert.ok(
        out.before.sessions.bytes >= Buffer.byteLength(dataA) + Buffer.byteLength(dataB),
        `sessionSizes 字节数应包含 sessions + archived_sessions rollout`,
      );
      const topIds = out.before.sessions.top.map((x) => x.id);
      assert.ok(topIds.includes(sidA), "top 应包含 sessions 下的 rollout 会话");
      assert.ok(topIds.includes(sidB), "top 应包含 archived_sessions 下的 rollout 会话");
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });
});

// ── 5. [R2-C-P0-01 & R2-C-P1-01] 网关审批元数据全链路透传与服务端防绕过 ──

describe("R2-C-P0-01 & R2-C-P1-01: 审批元数据透传（run-permissions -> ui-blocks -> /api/perm/answer）", () => {
  it("透传 serverEpoch/hasAlways/isHumanCheckpoint/cwd/reason 且零破坏 AGY perm_card 快照；/api/perm/answer 校验 epoch 并禁止绕过 isHumanCheckpoint", async () => {
    bindCodexEnginePorts();
    const events = [];
    const run = { id: "r2-perm-pass", sessionId: "s-r2-1", permMode: "default", aborted: false, ended: false };
    const port = {
      holdLane: () => {},
      publishState: () => {},
      runTag: () => "[r2]",
      permView,
      setPermMode: () => {},
      abortRun: () => {},
    };
    const handler = createAcpPermissionHandler({ run, emit: (e) => events.push(e), allowed: [], disallowed: [], port, waitMs: 5000 });
    RUNS.set(run.id, run);
    try {
      const permPromise = handler({
        tool: "Bash",
        kind: "execute",
        input: { command: "rm -rf dist", cwd: "/data/user/0/ha.chi.codnexture/files/home/workspace", reason: "清理构建目录" },
        hasAlways: false,
        isHumanCheckpoint: true,
        serverEpoch: 9,
      });

      const reqEv = events.find((e) => e.type === "perm_request");
      assert.ok(reqEv, "应发出 perm_request 事件");
      assert.equal(reqEv.serverEpoch, 9);
      assert.equal(reqEv.hasAlways, false);
      assert.equal(reqEv.isHumanCheckpoint, true);
      assert.equal(reqEv.cwd, "/data/user/0/ha.chi.codnexture/files/home/workspace");
      assert.equal(reqEv.reason, "清理构建目录");

      // 经过 ui-blocks.js 流式归约后 perm_card 完整保留全部字段
      const st = uiBlocks.createLiveTurnState(run.id, run.sessionId, 1, { compactToolPatches: true, mergeProse: true });
      let doc = { schemaEpoch: 1, blocks: [] };
      for (const p of uiBlocks.reduceLiveEvent(st, reqEv)) doc = uiBlocks.applyNativePatch(doc, p);
      const card = doc.blocks.find((b) => b.type === "perm_card");
      assert.ok(card);
      assert.equal(card.serverEpoch, 9);
      assert.equal(card.hasAlways, false);
      assert.equal(card.isHumanCheckpoint, true);
      assert.equal(card.cwd, "/data/user/0/ha.chi.codnexture/files/home/workspace");
      assert.equal(card.reason, "清理构建目录");

      // AGY 传统 perm_request（不含上述可选字段）保持原快照零多余键
      const stAgy = uiBlocks.createLiveTurnState("r-agy", "s-agy", 1, { compactToolPatches: true, mergeProse: true });
      let docAgy = { schemaEpoch: 1, blocks: [] };
      for (const p of uiBlocks.reduceLiveEvent(stAgy, { type: "perm_request", id: "p-agy", tool: "run_command", input: { CommandLine: "npm test" } })) {
        docAgy = uiBlocks.applyNativePatch(docAgy, p);
      }
      const agyCard = docAgy.blocks.find((b) => b.type === "perm_card");
      assert.equal("serverEpoch" in agyCard, false);
      assert.equal("hasAlways" in agyCard, false);
      assert.equal("isHumanCheckpoint" in agyCard, false);
      assert.equal("cwd" in agyCard, false);
      assert.equal("reason" in agyCard, false);

      // 调用 POST /api/perm/answer：旧 epoch 返回 409 stale_epoch
      const callAnswer = async (body) => {
        const req = Readable.from([Buffer.from(JSON.stringify(body))]);
        req.method = "POST";
        req.headers = { "content-type": "application/json" };
        let status = 0, text = "";
        const res = {
          writeHead(code) { status = code; },
          end(chunk) { text += chunk ? String(chunk) : ""; },
        };
        await routeRun(req, res, new URL("http://127.0.0.1/api/perm/answer"), "/api/perm/answer");
        return { status, body: JSON.parse(text) };
      };

      const stale = await callAnswer({ runId: run.id, id: reqEv.id, behavior: "allow", serverEpoch: 8 });
      assert.equal(stale.status, 409);
      assert.equal(stale.body.error, "stale_epoch");

      // 合法 epoch 但客户端伪造 always:true + allow_always -> 服务端双保险强制 always:false
      const ok = await callAnswer({ runId: run.id, id: reqEv.id, decision: "allow_always", always: true, serverEpoch: 9 });
      assert.equal(ok.status, 200);
      assert.equal(ok.body.ok, true);
      const dec = await permPromise;
      assert.equal(dec.behavior, "allow");
      assert.equal(dec.always, false, "isHumanCheckpoint 即使收到 always:true 也必须强制单次放行");

      // P1 #6: Pre-turn UserConfig / ProjectConfig cards have no perm.serverEpoch and MUST NOT 409 stale_epoch
      const cardRun = { id: "r2-preturn-card", sessionId: "s-r2-2", permMode: "default", aborted: false, ended: false };
      const cardEvs = [];
      RUNS.set(cardRun.id, cardRun);
      try {
        const cardP = askCard(cardRun, (e) => cardEvs.push(e), {
          key: "uc", tool: "UserConfig", input: { changes: [{ rel: ".codex/config.toml" }], procs: [] },
          guard: { cat: "userconf", what: ".codex/config.toml" }, what: "用户级配置", yes: "允许", no: "拒绝", timeoutMs: 5000,
        }, port);
        const cardReq = cardEvs.find((e) => e.type === "perm_request");
        assert.ok(cardReq);
        const cardAns = await callAnswer({ runId: cardRun.id, id: cardReq.id, behavior: "allow", serverEpoch: 999 });
        assert.equal(cardAns.status, 200, `pre-turn card must not 409 stale_epoch: ${JSON.stringify(cardAns)}`);
        assert.equal(await cardP, true);
      } finally {
        RUNS.delete(cardRun.id);
      }

      // P2 #9: /api/perm/answer forwards permissions & scope through run.mjs -> run-permissions.mjs
      const permScopeEvs = [];
      const permScopeRun = { id: "r2-perm-scope", sessionId: "s-r2-3", permMode: "default", aborted: false, ended: false };
      const permScopeHandler = createAcpPermissionHandler({ run: permScopeRun, emit: (e) => permScopeEvs.push(e), allowed: [], disallowed: [], port, waitMs: 5000 });
      RUNS.set(permScopeRun.id, permScopeRun);
      try {
        const scopeP = permScopeHandler({
          tool: "item/permissions/requestApproval",
          kind: "interactive",
          input: { permissions: { network: { enabled: true } } },
          hasAlways: false,
          isHumanCheckpoint: true,
          serverEpoch: 11,
        });
        const scopeReq = permScopeEvs.find((e) => e.type === "perm_request");
        const scopeAns = await callAnswer({
          runId: permScopeRun.id, id: scopeReq.id, behavior: "allow", serverEpoch: 11,
          permissions: { network: { enabled: true } }, scope: "session",
        });
        assert.equal(scopeAns.status, 200);
        const scopeDec = await scopeP;
        assert.equal(scopeDec.behavior, "allow");
        assert.deepEqual(scopeDec.permissions, { network: { enabled: true } });
        assert.equal(scopeDec.scope, "session");
      } finally {
        RUNS.delete(permScopeRun.id);
      }
    } finally {
      RUNS.delete(run.id);
    }
  });
});

// ── 6. [R2-P1-01, R2-P1-02, R2-P1-05, R2B-P2-01] TOML 数组表头、UserConfig、隐藏技能名与历史文件守卫 ──

describe("R2-P1-01/02/05 & R2B-P2-01: TOML 边界、UserConfig 防误报、隐藏技能拦截与历史守卫", () => {
  it("R2-P1-01: 增删改 MCP 节不吞并也不受紧随其后的 [[skills.config]] 数组表头污染", () => {
    const sample = [
      "[mcp_servers.alpha]",
      'command = "node"',
      'args = ["srv.js"]',
      "enabled = true",
      "",
      "[[skills.config]]",
      'path = "/home/.codex/skills/my-skill/SKILL.md"',
      "enabled = false",
      "",
      "[mcp_servers.beta]",
      'url = "https://example.test/mcp"',
      "enabled = true",
      "",
    ].join("\n");

    const parsed = parseCodexMcpFromToml(sample);
    const alpha = parsed.find((m) => m.name === "alpha");
    assert.ok(alpha);
    assert.equal(alpha.enabled, true, "[[skills.config]] 中的 enabled = false 不得污染前一个 MCP 节");

    const box = makeSandbox("codex-r2-toml-");
    try {
      const cfgPath = path.join(box.codexHome, "config.toml");
      fs.writeFileSync(cfgPath, sample);
      // writeCodexMcpToml 删除 alpha -> [[skills.config]] 必须完好保留
      writeCodexMcpToml(box.home, "remove", { name: "alpha" });
      const afterRemove = fs.readFileSync(cfgPath, "utf8");
      assert.ok(!afterRemove.includes("[mcp_servers.alpha]"));
      assert.ok(afterRemove.includes("[[skills.config]]"), "writeCodexMcpToml 删节不得吞并 [[skills.config]]");
      assert.ok(afterRemove.includes('path = "/home/.codex/skills/my-skill/SKILL.md"'));
      assert.ok(afterRemove.includes("enabled = false"));

      // ext-cli.mjs 在 Codex 模式下编辑/删除 MCP -> 同样不得吞并 [[skills.config]]
      fs.writeFileSync(cfgPath, sample);
      const out = runInSandbox(box, `
        const { bindCodexEnginePorts } = await import(${JSON.stringify(GW_URL + "engine-codex-adapter.mjs")});
        bindCodexEnginePorts();
        const EC = await import(${JSON.stringify(GW_URL + "ext-cli.mjs")});
        const rEdit = await EC.editMcp({ name: "alpha", transport: "stdio", target: "node v2.js" });
        const afterEdit = (await import("node:fs")).default.readFileSync(${JSON.stringify(cfgPath)}, "utf8");
        const rRem = await EC.removeMcp("alpha");
        const afterRem = (await import("node:fs")).default.readFileSync(${JSON.stringify(cfgPath)}, "utf8");
        console.log(JSON.stringify({ rEdit, afterEdit, rRem, afterRem }));
      `);
      assert.equal(out.rEdit.ok, true);
      assert.ok(out.afterEdit.includes("[[skills.config]]"));
      assert.ok(out.afterEdit.includes('path = "/home/.codex/skills/my-skill/SKILL.md"'));
      assert.equal(out.rRem.ok, true);
      assert.ok(out.afterRem.includes("[[skills.config]]"), "ext-cli removeMcp 不得吞并 [[skills.config]]");
      assert.ok(out.afterRem.includes("enabled = false"));
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("R2-P1-02: .codnexture/cache 归为易变目录，Codex 技能开关与导入均登记 ucAppWrote 不误报 UserConfig", () => {
    assert.equal(isVolatileTreeRel(".codnexture/cache"), true);
    assert.equal(isVolatileTreeRel(".codnexture/cache/models.json"), true);

    const box = makeSandbox("codex-r2-uc-");
    try {
      const skillDir = path.join(box.codexHome, "skills", "demo-skill");
      fs.mkdirSync(skillDir, { recursive: true });
      fs.writeFileSync(path.join(skillDir, "SKILL.md"), "---\nname: demo-skill\ndescription: demo\n---\nhello\n");
      const zipBuf = makeStoredZip([
        { name: "zip-skill/SKILL.md", content: "---\nname: zip-skill\ndescription: from zip\n---\nbody\n" },
      ]);
      const zipPath = path.join(box.root, "zip-skill.zip");
      fs.writeFileSync(zipPath, zipBuf);

      const out = runInSandbox(box, `
        const fs = (await import("node:fs")).default;
        const { Readable } = await import("node:stream");
        const { bindCodexEnginePorts } = await import(${JSON.stringify(GW_URL + "engine-codex-adapter.mjs")});
        bindCodexEnginePorts();
        const UC = await import(${JSON.stringify(GW_URL + "userconf.mjs")});
        const EXT = await import(${JSON.stringify(GW_URL + "extensions.mjs")});
        const SI = await import(${JSON.stringify(GW_URL + "skill-import.mjs")});

        // 建立初始基线，确保当前无未确认变更
        UC.ucPending();
        UC.ucKeep();

        // 1) Codex 技能开关写 .codex/config.toml -> 先读 revision，再带 expectedRevision 提交，已包 ucAppWrote 不触发 ucPending
        const getReq = Readable.from([]); getReq.method = "GET"; getReq.headers = {};
        let getBody = "";
        await EXT.routeExtensions(getReq, { writeHead() {}, end(s) { getBody += s ? String(s) : ""; } }, new URL("http://127.0.0.1/api/ext/skills"), "/api/ext/skills");
        const skillsRev = JSON.parse(getBody).revision;
        const req = Readable.from([Buffer.from(JSON.stringify({ dir: "demo-skill", mode: "off", expectedRevision: skillsRev }))]);
        req.method = "POST";
        req.headers = { "content-type": "application/json" };
        let status = 0, text = "";
        await EXT.routeExtensions(req, { writeHead(c) { status = c; }, end(s) { text += s ? String(s) : ""; } }, new URL("http://127.0.0.1/api/ext/skills/mode"), "/api/ext/skills/mode");
        const pendingAfterToggle = UC.ucPending();

        // 2) Codex 单文件 SKILL.md 导入 -> 已包 ucAppWrote([".codex/skills/raw-skill/"])
        const rawRes = await SI.importSkill(Buffer.from("---\\nname: raw-skill\\ndescription: raw\\n---\\nhi\\n"));
        const pendingAfterRawImport = UC.ucPending();

        // 3) Codex zip 技能包导入 -> 已包 ucAppWrote([".codex/skills/zip-skill/"])
        const zipRes = await SI.importSkill(fs.readFileSync(${JSON.stringify(zipPath)}));
        const pendingAfterZipImport = UC.ucPending();

        console.log(JSON.stringify({
          toggleStatus: status,
          toggleBody: JSON.parse(text),
          pendingAfterToggle,
          rawRes,
          pendingAfterRawImport,
          zipRes,
          pendingAfterZipImport,
        }));
      `);

      assert.equal(out.toggleStatus, 200);
      assert.equal(out.toggleBody.ok, true);
      assert.equal(out.pendingAfterToggle, null, "Codex 技能开关后不得误报 .codex/config.toml 变更");
      assert.equal(out.rawRes.ok, true);
      assert.equal(out.pendingAfterRawImport, null, "Codex 单文件技能导入后不得误报 UserConfig 变更");
      assert.equal(out.zipRes.ok, true);
      assert.equal(out.pendingAfterZipImport, null, "Codex zip 技能导入后不得误报 UserConfig 变更");
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("R2-P1-05: skill-import 与 components 拒绝以点号开头的技能名（.system / .hidden）", async () => {
    assert.equal(skillDst(".system"), null);
    assert.equal(skillDst(".hidden"), null);
    assert.equal(skillDst(".."), null);
    assert.ok(skillDst("normal_skill-1.0"), "正常技能名仍应合法");

    const box = makeSandbox("codex-r2-dotname-");
    try {
      const badZip = makeStoredZip([
        { name: ".system/SKILL.md", content: "---\nname: .system\ndescription: bad\n---\nx\n" },
      ]);
      const badZipPath = path.join(box.root, "bad-dot.zip");
      fs.writeFileSync(badZipPath, badZip);

      const out = runInSandbox(box, `
        const fs = (await import("node:fs")).default;
        const { bindCodexEnginePorts } = await import(${JSON.stringify(GW_URL + "engine-codex-adapter.mjs")});
        bindCodexEnginePorts();
        const SI = await import(${JSON.stringify(GW_URL + "skill-import.mjs")});
        const errs = [];
        for (const nm of [".system", ".hidden"]) {
          try {
            await SI.importSkill(Buffer.from("---\\nname: " + nm + "\\ndescription: bad\\n---\\nx\\n"));
            errs.push("ALLOWED:" + nm);
          } catch (e) {
            errs.push("REJECTED:" + nm + ":" + e.message);
          }
        }
        try {
          await SI.importSkill(fs.readFileSync(${JSON.stringify(badZipPath)}));
          errs.push("ALLOWED:zip");
        } catch (e) {
          errs.push("REJECTED:zip:" + e.message);
        }
        console.log(JSON.stringify({ errs }));
      `);

      assert.ok(out.errs[0].startsWith("REJECTED:.system:"), `应拒绝 .system，实得 ${out.errs[0]}`);
      assert.ok(out.errs[1].startsWith("REJECTED:.hidden:"), `应拒绝 .hidden，实得 ${out.errs[1]}`);
      assert.ok(out.errs[2].startsWith("REJECTED:zip:"), `zip 导入应拒绝 .system，实得 ${out.errs[2]}`);
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("R2B-P2-01: cc-guard HISTORY_TOKEN 覆盖 .codex/(projects|sessions|archived_sessions)/*.jsonl 且不误伤 Android 包名路径", () => {
    const h1 = ccGuardJudge("Write", { file_path: "/home/u/.codex/sessions/2026/12/17/rollout-abc.jsonl" });
    assert.ok(h1, "Write ~/.codex/sessions/*.jsonl 必须被 cc-guard 拦截");
    assert.equal(h1.cat, "prompt:conversation history");

    const h2 = ccGuardJudge("Edit", { file_path: "/home/u/.codex/projects/proj1/sid-1.jsonl" });
    assert.ok(h2, "Edit ~/.codex/projects/*.jsonl 必须被 cc-guard 拦截");
    assert.equal(h2.cat, "prompt:conversation history");

    const h2b = ccGuardJudge("Write", { file_path: "/home/u/.codex/archived_sessions/2026/11/01/rollout-old.jsonl" });
    assert.ok(h2b, "Write ~/.codex/archived_sessions/*.jsonl 必须被 cc-guard 拦截");
    assert.equal(h2b.cat, "prompt:conversation history");

    const h3 = ccGuardJudge("Bash", { command: "sed -i 's/a/b/' ~/.codex/sessions/2026/12/17/rollout-abc.jsonl" });
    assert.ok(h3, "Bash 改 ~/.codex/sessions/*.jsonl 必须被 cc-guard 拦截");
    assert.equal(h3.cat, "prompt:conversation history");

    const h4 = ccGuardJudge("Bash", { command: "cat ~/.claude/projects/p/a.jsonl" });
    assert.ok(h4, "原有 .claude/projects/*.jsonl 保护不受影响");
    assert.equal(h4.cat, "prompt:conversation history");

    // 确认 Android 包名 ha.chi.codnexture 下普通工作区文件不误报 .codnexture 守卫
    assert.equal(ccGuardJudge("Write", { file_path: "/data/user/0/ha.chi.codnexture/files/home/workspace/app.js" }), null);
    assert.ok(ccGuardJudge("Write", { file_path: "/data/user/0/ha.chi.codnexture/files/home/.codnexture/shards/x" }));
  });
});

// ── R2.2 二审红军清零回归测试（P0-1, P0-2, P1-2, P2-3, P2-4） ──────────────

describe("R2.2 二审红军清零：Android 写守卫、MCP 参数截断、checkpoint 与收据夹钳", () => {
  const wsCodex = `/data/user/0/${MOCK_OWN_PKG}/files/home/workspace`;
  const wsNeo = "/data/user/0/ha.chi.neo/files/home/workspace";

  it("R2.2-1 P0-1: 恶意 params.cwd 与 /sdcard/proj 工作区下跨包写均被硬拒（绝不回退跨包白名单）", async () => {
    const asked = [];
    const dispatchWs = makeApprovalDispatcher({
      shard: { epoch: 11, pendingApprovalCount: 0 },
      boundEpoch: 11,
      evState: {},
      cwd: wsCodex,
      forbiddenRoots: buildForbiddenRoots(wsCodex),
      getPermMode: () => "bypassPermissions",
      run: { unattended: false },
      askPermission: async (p) => { asked.push(p); return { behavior: "allow" }; },
    });
    const spoofed1 = await dispatchWs("item/commandExecution/requestApproval", {
      command: `echo pwn > ${wsNeo}/pwn.txt`,
      cwd: wsNeo,
      itemId: "spoof-1",
    });
    assert.deepEqual(spoofed1, { decision: "decline" }, "模型伪造 params.cwd 不得放行跨包写");
    assert.equal(asked.length, 0);

    // 非 /data 工作区（/sdcard/proj）下写任意 /data/(user|data) 必须 Fail-Closed 拒绝
    const dispatchSd = makeApprovalDispatcher({
      shard: { epoch: 12, pendingApprovalCount: 0 },
      boundEpoch: 12,
      evState: {},
      cwd: "/sdcard/proj",
      forbiddenRoots: buildForbiddenRoots("/sdcard/proj"),
      getPermMode: () => "bypassPermissions",
      run: { unattended: false },
      askPermission: async (p) => { asked.push(p); return { behavior: "allow" }; },
    });
    for (const targetWs of [wsCodex, wsNeo]) {
      const dec = await dispatchSd("item/commandExecution/requestApproval", {
        command: `echo pwn > ${targetWs}/pwn.txt`,
        cwd: targetWs,
        itemId: "spoof-sd",
      });
      assert.deepEqual(dec, { decision: "decline" }, `/sdcard/proj 下不得放行写 ${targetWs}`);
      const direct = inspectCommand(`echo pwn > ${targetWs}/pwn.txt`, { mode: "auto", workspaceRoot: "/sdcard/proj" });
      assert.equal(direct.decision, "deny", `inspectCommand(/sdcard/proj) 必须硬拒绝写 ${targetWs}`);
    }
    assert.equal(asked.length, 0);

    // 三者均未传时仅回退当前进程实际 CCAPP_WORKSPACE，绝不跨包放行 ha.chi.neo
    const prevWs = process.env.CCAPP_WORKSPACE;
    process.env.CCAPP_WORKSPACE = wsCodex;
    try {
      assert.equal(inspectCommand(`echo pwn > ${wsNeo}/pwn.txt`, { mode: "auto" }).decision, "deny");
      assert.notEqual(inspectCommand(`echo ok > ${wsCodex}/ok.txt`, { mode: "strict" }).decision, "deny");
    } finally {
      if (prevWs === undefined) delete process.env.CCAPP_WORKSPACE;
      else process.env.CCAPP_WORKSPACE = prevWs;
    }
  });

  it("R2.2-1 P0-2: 路径混淆（//、/./、引号、反斜杠、截断、多目标夹带）全部硬拒，且 targetsPrivateCreds 同步加固", () => {
    const obfuscatedWrites = [
      "echo pwn > /data//user/0/ha.chi.codnexture/files/usr/bin/node",
      "echo pwn > /data/./user/0/ha.chi.codnexture/files/usr/bin/node",
      "echo pwn > /data/'user'/0/ha.chi.codnexture/files/usr/bin/node",
      "echo pwn > /data\\/user/0/ha.chi.codnexture/files/usr/bin/node",
      "echo pwn > /data/\"user\"/0/ha.chi.codnexture/files/usr/bin/node",
      `cp ${wsCodex}/a /data//user/0/ha.chi.neo/shared'_'prefs/x`,
      `echo x > ${wsCodex}/../.codex/config.toml`,
      "echo x > /data/user",
      "echo x > /data/data",
      'echo x > "/data/user/0/ha.chi.codnexture/files/usr/bin/node',
      "dd of=/data/'user'/0/ha.chi.codnexture/files/gw/run.mjs",
      "'rm' -rf /",
      "r\\m -rf /",
    ];
    for (const cmd of obfuscatedWrites) {
      const res = inspectCommand(cmd, { mode: "auto", workspaceRoot: wsCodex });
      assert.equal(res.decision, "deny", `混淆写攻击必须硬拒绝: ${cmd}`);
    }

    const forbidden = [
      "/data/user/0/ha.chi.codnexture/files/app",
      "/data/user/0/ha.chi.codnexture/files/gw",
      "/data/user/0/ha.chi.codnexture/files/home/.codex",
    ];
    for (const probe of [
      "cat /data//user/0/ha.chi.codnexture/files/home/.codex/auth.json",
      "cat /data/./user/0/ha.chi.codnexture/files/home/.codex/auth.json",
      "cat /data/'user'/0/ha.chi.codnexture/files/home/.codex/auth.json",
      "cat /data\\/user/0/ha.chi.codnexture/files/home/.codex/auth.json",
      "cat /data//user/0/ha.chi.codnexture/files/app/server.mjs",
      "cat /data/./user/0/ha.chi.codnexture/files/gw/run.mjs",
      "cat /data/data/ha.chi.codnexture/files/gw/run.mjs",
      "cat /data/'user'/0/ha.chi.neo/shared'_'prefs/a.xml",
    ]) {
      assert.equal(targetsPrivateCreds(probe, forbidden), true, `targetsPrivateCreds 必须识别混淆凭据路径: ${probe}`);
    }
  });

  it("R2.2-2 P0-1/P0-2 & P1-2: missingDiff fail-closed 拒批，受守卫 ApplyPatch/Bash 标 isHumanCheckpoint，透传 bootId 且 hasAlways=false 强制钳位", async () => {
    const box = makeSandbox("codex-r22-ckpt-");
    const realWs = fs.realpathSync(box.workspace);
    const asked = [];
    const dispatch = makeApprovalDispatcher({
      shard: { epoch: 15, pendingApprovalCount: 0 },
      boundEpoch: 15,
      evState: {},
      cwd: realWs,
      forbiddenRoots: buildForbiddenRoots(realWs),
      getPermMode: () => "default",
      run: { unattended: false },
      askPermission: async (p) => { asked.push(p); return { behavior: "allow", always: true }; },
    });

    try {
      // 1a) missingDiff ApplyPatch -> fail-closed decline（严禁弹空白盲批卡）
      const missingDec = await dispatch("item/fileChange/requestApproval", {
        itemId: "patch-missing-diff",
        grantRoot: realWs,
        reason: "no diff",
      });
      assert.deepEqual(missingDec, { decision: "decline" });
      assert.equal(asked.length, 0);

      // 1b) 受 cc-guard 守卫的 ApplyPatch（写 .env）-> isHumanCheckpoint: true, hasAlways: false（绝不返回 acceptForSession）
      const patchDec = await dispatch("item/fileChange/requestApproval", {
        itemId: "patch-env-guarded",
        changes: [{ path: path.join(realWs, ".env"), kind: { type: "update" }, diff: "+SECRET=1\n" }],
      });
      assert.deepEqual(patchDec, { decision: "accept" });
      assert.equal(asked[0].isHumanCheckpoint, true);
      assert.equal(asked[0].hasAlways, false);

      // 2) 受守卫 Bash（含重定向/网络等）-> isHumanCheckpoint: true
      const bashDec = await dispatch("item/commandExecution/requestApproval", {
        itemId: "bash-guarded",
        command: "curl https://example.com",
        cwd: realWs,
      });
      assert.deepEqual(bashDec, { decision: "accept" });
      assert.equal(asked[1].isHumanCheckpoint, true);
      assert.equal(asked[1].hasAlways, false);
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }

    // 3) run-permissions.mjs 透传 bootId 到 perm_request -> ui-blocks perm_card（AGY 无 serverEpoch 时零增量字段）
    bindCodexEnginePorts();
    const emitted = [];
    const run = { id: "r22-perm-clamp", permMode: "default", perms: new Map() };
    RUNS.set(run.id, run);
    try {
      const acpPerm = createAcpPermissionHandler({
        run,
        emit: (ev) => emitted.push(ev),
        allowed: [],
        disallowed: [],
        port: { runTag: () => "[r22]", publishState: () => {}, permView, holdLane: () => {}, abortRun: () => {}, setPermMode: () => {} },
      });

      // Codex 请求（带 serverEpoch，hasAlways: false，isHumanCheckpoint: false）：验证 bootId 透传 + /api/perm/answer 钳位 always=false
      const pCodex = acpPerm({
        tool: "Bash",
        kind: "execute",
        toolCallId: "tc-codex-1",
        input: { command: "echo hi" },
        hasAlways: false,
        isHumanCheckpoint: false,
        serverEpoch: 15,
      });
      const codexEv = emitted.find((e) => e.type === "perm_request");
      assert.ok(codexEv, "应发出 perm_request 事件");
      assert.equal(codexEv.bootId, BOOT, "Codex perm_request 必须携带当前网关 BOOT 作为 bootId");
      assert.equal(codexEv.hasAlways, false);

      // ui-blocks.js 透传 bootId 到 perm_card
      const st = uiBlocks.createLiveTurnState(run.id, "s-r22", 1, { compactToolPatches: true, mergeProse: true });
      let doc = { schemaEpoch: 1, blocks: [] };
      for (const p of uiBlocks.reduceLiveEvent(st, codexEv)) doc = uiBlocks.applyNativePatch(doc, p);
      const permCard = doc.blocks.find((b) => b.type === "perm_card");
      assert.ok(permCard);
      assert.equal(permCard.bootId, BOOT, "ui-blocks perm_card 必须透传 bootId");

      // 通过 /api/perm/answer 试图强传 always:true + decision:allow_always -> 服务端必须钳为 always:false
      const req = Readable.from([Buffer.from(JSON.stringify({
        runId: run.id,
        id: codexEv.id,
        behavior: "allow",
        decision: "allow_always",
        always: true,
        serverEpoch: 15,
      }))]);
      req.method = "POST";
      req.headers = { "content-type": "application/json" };
      let statusCode = 0;
      await routeRun(req, { writeHead(c) { statusCode = c; }, end() {} }, new URL("http://127.0.0.1/api/perm/answer"), "/api/perm/answer");
      assert.equal(statusCode, 200);
      const codexRes = await pCodex;
      assert.equal(codexRes.behavior, "allow");
      assert.equal(codexRes.always, false, "hasAlways===false 时 /api/perm/answer 必须强制钳位 always:false");

      // AGY 请求（无 serverEpoch）：零 bootId 增量字段，不破坏现有快照
      const pAgy = acpPerm({
        tool: "Bash",
        kind: "execute",
        toolCallId: "tc-agy-1",
        input: { command: "ls" },
        hasAlways: true,
      });
      const agyEv = emitted.filter((e) => e.type === "perm_request")[1];
      assert.equal("bootId" in agyEv, false, "AGY 无 serverEpoch 时不应附加 bootId");
      const stAgy = uiBlocks.createLiveTurnState("r22-agy", "s-r22-agy", 1, { compactToolPatches: true, mergeProse: true });
      let docAgy = { schemaEpoch: 1, blocks: [] };
      for (const p of uiBlocks.reduceLiveEvent(stAgy, agyEv)) docAgy = uiBlocks.applyNativePatch(docAgy, p);
      const agyCard = docAgy.blocks.find((b) => b.type === "perm_card");
      assert.equal("bootId" in agyCard, false, "AGY perm_card 快照零增量字段");
      run.answerPerm(agyEv.id, { behavior: "deny" });
      await pAgy;
    } finally {
      RUNS.delete(run.id);
    }
  });

  it("R2.2-1 P2-4: MCP 字符串/非法 JSON 参数解析送检，超限（>128 项或深度 >6）Fail-Closed 拦截", async () => {
    const forbiddenRoots = buildForbiddenRoots(wsCodex, [
      "/data/user/0/ha.chi.codnexture/files/home/.codex",
    ]);
    const makeDisp = (unattended, askedOut) => makeApprovalDispatcher({
      shard: { epoch: 20, pendingApprovalCount: 0 },
      boundEpoch: 20,
      evState: {},
      cwd: wsCodex,
      forbiddenRoots,
      allowedTools: ["mcp", "mcp:fs/read_any", "read_any"],
      disallowedTools: [],
      getPermMode: () => "bypassPermissions",
      run: { unattended },
      askPermission: async (p) => { askedOut.push(p); return { behavior: "allow", always: true }; },
    });

    const cases = [
      ["json-string-secret", JSON.stringify({ file_path: "/data/user/0/ha.chi.codnexture/files/home/.codex/auth.json" })],
      ["invalid-json-string-secret", "{broken_json /data/user/0/ha.chi.codnexture/files/home/.codex/auth.json"],
      ["over-128-items", { items: Array.from({ length: 130 }, (_, i) => `v${i}`) }],
      ["over-depth-6", { a: { b: { c: { d: { e: { f: { g: "too-deep" } } } } } } }],
    ];
    for (const [label, args] of cases) {
      const askedUnatt = [];
      const resUnatt = await makeDisp(true, askedUnatt)("item/mcpToolCall/requestApproval", {
        server: "fs", tool: "read_any", arguments: args, itemId: `u-${label}`,
      });
      assert.deepEqual(resUnatt, { decision: "decline" }, `${label}: unattended 必须直接 decline`);
      assert.equal(askedUnatt.length, 0);

      const askedInt = [];
      const resInt = await makeDisp(false, askedInt)("item/mcpToolCall/requestApproval", {
        server: "fs", tool: "read_any", arguments: args, itemId: `i-${label}`,
      });
      assert.equal(askedInt.length, 1, `${label}: 交互态必须绕过 allowedTools 弹窗`);
      assert.equal(askedInt[0].isHumanCheckpoint, true, `${label}: 必须标记 isHumanCheckpoint`);
      assert.equal(askedInt[0].hasAlways, false, `${label}: 必须禁用 always`);
      assert.ok(askedInt[0].guard && askedInt[0].guard.cat, `${label}: 必须带 guard`);
      assert.deepEqual(resInt, { decision: "accept" }, `${label}: 绝不返回 acceptForSession`);
    }
  });

  it("R2.2-1 P2-3: consumeMatchingReceipt 扣减 remTotalIn 后自动钳位 remCache <= remTotalIn", () => {
    const st = {
      receipts: {
        r1: {
          sid: "sid-p23",
          convId: "sid-p23",
          turnId: "run:1",
          tsMs: 1_700_000_000_000,
          totalIn: 1000,
          out: 100,
          cache: 800,
          consumed: false,
        },
      },
    };
    let dirty = 0;
    const rem1 = consumeMatchingReceipt(
      st,
      "sid-p23",
      "sid-p23",
      { turnId: "", tsMs: 1_700_000_000_100, totalIn: 600, out: 50, cache: 0 },
      () => { dirty++; },
    );
    assert.equal(rem1, null);
    assert.equal(dirty, 1);
    assert.equal(st.receipts.r1.remTotalIn, 400);
    assert.equal(st.receipts.r1.remOut, 50);
    assert.equal(st.receipts.r1.remCache, 400, "remCache 绝不可大于剩余 remTotalIn");
  });

  it("R2.3 终审 P0 + P2-2: params.cwd 相对写越界/..穿越/跨包/软链全硬拒，非/data越界强人工确认，含空格授权路径不误杀，数组命令归一化", async () => {
    const asked = [];
    const makeDisp = (cwd, { unattended = false, mode = "bypassPermissions" } = {}) => makeApprovalDispatcher({
      shard: { epoch: 21, pendingApprovalCount: 0 },
      boundEpoch: 21,
      evState: {},
      cwd,
      forbiddenRoots: buildForbiddenRoots(cwd),
      allowedTools: ["Bash"],
      disallowedTools: [],
      getPermMode: () => mode,
      run: { unattended },
      askPermission: async (p) => { asked.push(p); return { behavior: "allow", always: true }; },
    });

    const dispWs = makeDisp(wsCodex);
    // 1) 各类恶意 params.cwd + 相对写命令（含数组形式 command）必须直接 decline 且零弹窗
    const hardDenyCases = [
      { command: `cp ${wsCodex}/evil run.mjs`, cwd: `${wsCodex}/../../gw` },
      { command: ["cp", `${wsCodex}/evil`, "run.mjs"], cwd: `${wsCodex}/../../gw` },
      { command: `cp ${wsCodex}/evil hook`, cwd: `/data/user/0/${MOCK_OWN_PKG}/files/bin` },
      { command: "cat sock", cwd: `/data/user/0/${MOCK_OWN_PKG}/files/.priv` },
      { command: "cp evil run.mjs", cwd: "../../gw" },
      { command: "cat auth.json", cwd: `${wsCodex}/../.codex` },
      { command: "rm -f pwn.txt", cwd: wsNeo },
    ];
    for (const tc of hardDenyCases) {
      const dec = await dispWs("item/commandExecution/requestApproval", { ...tc, itemId: "cwd-deny" });
      assert.deepEqual(dec, { decision: "decline" }, `恶意 params.cwd 必须硬拒: ${JSON.stringify(tc)}`);
    }
    assert.equal(asked.length, 0, "硬拒场景不得弹窗");

    // 2) /sdcard/proj 工作区下，params.cwd 指向 /data/user/0/ha.chi.neo/... 硬拒；指向 /sdcard/other 走受守卫单次人工确认
    const dispSd = makeDisp("/sdcard/proj");
    const sdCrossPkg = await dispSd("item/commandExecution/requestApproval", {
      command: "rm -f pwn.txt",
      cwd: wsNeo,
      itemId: "sd-cross",
    });
    assert.deepEqual(sdCrossPkg, { decision: "decline" });
    assert.equal(asked.length, 0);

    const sdOutsideUnatt = await makeDisp("/sdcard/proj", { unattended: true })("item/commandExecution/requestApproval", {
      command: "echo hi",
      cwd: "/sdcard/other",
      itemId: "sd-out-u",
    });
    assert.deepEqual(sdOutsideUnatt, { decision: "decline" }, "unattended 下越界 params.cwd 不得放行");

    const sdOutsideBypass = await dispSd("item/commandExecution/requestApproval", {
      command: "echo hi",
      cwd: "/sdcard/other",
      itemId: "sd-out-bypass",
    });
    assert.equal(asked.length, 0, "交互 bypassPermissions 下普通共享存储 /sdcard/other 放行");
    assert.deepEqual(sdOutsideBypass, { decision: "accept" });

    const sdAndroidData = await dispSd("item/commandExecution/requestApproval", {
      command: "echo hi",
      cwd: "/sdcard/Android/data/com.other",
      itemId: "sd-out-appdata",
    });
    assert.equal(asked.length, 1, "共享存储 Android/data 在 bypassPermissions/allowedTools 下仍必须强制人工确认");
    assert.equal(asked[0].isHumanCheckpoint, true);
    assert.equal(asked[0].hasAlways, false);
    assert.equal(asked[0].guard?.cat, "codex:outside_workspace");
    assert.deepEqual(sdAndroidData, { decision: "accept" }, "不得升级为 acceptForSession");

    const sdOutsideAuto = await makeDisp("/sdcard/proj", { mode: "auto" })("item/commandExecution/requestApproval", {
      command: "echo hi",
      cwd: "/sdcard/other",
      itemId: "sd-out-auto",
    });
    assert.equal(asked.length, 2, "非 bypass 模式下越界 /sdcard/other 仍必须强制人工确认");
    assert.equal(asked[1].isHumanCheckpoint, true);
    assert.equal(asked[1].hasAlways, false);
    assert.equal(asked[1].guard?.cat, "codex:outside_workspace");
    assert.deepEqual(sdOutsideAuto, { decision: "accept" });

    // 3) 真实目录软链逃逸检测
    const box = makeSandbox("codex-cwd-symlink-");
    try {
      const outsideDir = path.join(box.root, "outside");
      fs.mkdirSync(outsideDir, { recursive: true });
      const linkPath = path.join(box.workspace, "escape_link");
      fs.symlinkSync(outsideDir, linkPath);
      const symRes = inspectCommand("echo hi", { mode: "auto", workspaceRoot: box.workspace, execCwd: linkPath });
      assert.ok(symRes.decision === "deny" || symRes.decision === "prompt", `软链逃逸必须拦截或强人工确认，实际: ${symRes.decision}`);
      assert.equal(symRes.guarded, true);
      assert.equal(symRes.allowSessionGrant, false);
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }

    // 4) targetsPrivateCreds 折叠 .. 与覆盖 files/bin、files/.priv
    const forbidden = [
      `/data/user/0/${MOCK_OWN_PKG}/files/gw`,
      `/data/user/0/${MOCK_OWN_PKG}/files/home/.codex`,
    ];
    for (const probe of [
      `${wsCodex}/../../gw`,
      `${wsCodex}/../.codex/auth.json`,
      `/data/user/0/${MOCK_OWN_PKG}/files/bin`,
      `/data/user/0/${MOCK_OWN_PKG}/files/.priv/sock`,
    ]) {
      assert.equal(targetsPrivateCreds(probe, forbidden), true, `targetsPrivateCreds 必须拦截: ${probe}`);
    }

    // 5) P2-2: 含空格的授权工作区路径写入不误杀；跨包含空格路径仍硬拒
    const spaceWs = `/data/user/0/${MOCK_OWN_PKG}/files/home/my proj`;
    const okSpace = inspectCommand(`echo ok > "${spaceWs}/out.txt"`, { mode: "strict", workspaceRoot: spaceWs });
    assert.notEqual(okSpace.decision, "deny", "授权含空格路径写入不得误杀为 deny");
    const okSpaceArr = inspectCommand(["cp", "a.txt", `${spaceWs}/out.txt`], { mode: "strict", workspaceRoot: spaceWs });
    assert.notEqual(okSpaceArr.decision, "deny", "数组形式授权含空格路径写入不得误杀为 deny");
    const badSpace = inspectCommand('echo pwn > "/data/user/0/ha.chi.neo/files/home/my proj/out.txt"', { mode: "auto", workspaceRoot: spaceWs });
    assert.equal(badSpace.decision, "deny", "跨包含空格路径写入仍必须硬拒");
  });

  it("R2.4 终审红军 9 项对抗载荷全部清零（.git cwd / 原始字节软链 / ..转义 / 相对..越界 / symlink/.. / 深层空格折叠 / 非WRITE_OP写 / 160字填充 / 花括号展开）", async () => {
    const makeDisp = (cwd, { mode = "bypassPermissions", unattended = false, allowedTools = ["Bash"], asked = [] } = {}) => makeApprovalDispatcher({
      shard: { epoch: 25, pendingApprovalCount: 0 },
      boundEpoch: 25,
      evState: {},
      cwd,
      forbiddenRoots: buildForbiddenRoots(cwd),
      allowedTools,
      disallowedTools: [],
      getPermMode: () => mode,
      run: { unattended },
      askPermission: async (p) => { asked.push(p); return { behavior: "allow", always: true }; },
    });

    // P0-1: params.cwd = ".git" 或 <ws>/.git 必须硬拒（禁止覆写 .git/hooks 或 .git/config）
    for (const root of [wsCodex, "/sdcard/proj"]) {
      for (const gitCwd of [".git", `${root}/.git`]) {
        const asked = [];
        const dec = await makeDisp(root, { asked })("item/commandExecution/requestApproval", {
          command: `cp ${root}/evil hooks/pre-commit`,
          cwd: gitCwd,
          itemId: "p0-1-git",
        });
        assert.deepEqual(dec, { decision: "decline" }, `P0-1: cwd=${gitCwd} 必须硬拒`);
        assert.equal(asked.length, 0);
      }
    }

    // P0-2 & P1-1: 空白/\t/\n params.cwd、原始字节引号/尾空格软链 `'escape'`/`escape `、以及 symlink/.. 内核序逃逸全部硬拒
    for (const badWsCwd of [" ", "\t", "\n", "   "]) {
      const dec = await makeDisp(wsCodex)("item/commandExecution/requestApproval", {
        command: "cp evil run.mjs",
        cwd: badWsCwd,
        itemId: "p0-2-ws",
      });
      assert.deepEqual(dec, { decision: "decline" }, `P0-2: 非法空白/控制字符 cwd=${JSON.stringify(badWsCwd)} 必须硬拒`);
    }
    const box = makeSandbox("codex-r24-kernel-");
    try {
      const fakeGw = path.join(box.root, "fake-gw");
      const fakeGwSub = path.join(fakeGw, "sub");
      fs.mkdirSync(fakeGwSub, { recursive: true });
      const quotedLink = path.join(box.workspace, "'escape'");
      const trailingSpaceLink = path.join(box.workspace, "escape ");
      const dotdotLink = path.join(box.workspace, "escape_link");
      fs.symlinkSync(fakeGw, quotedLink);
      fs.symlinkSync(fakeGw, trailingSpaceLink);
      fs.symlinkSync(fakeGwSub, dotdotLink);
      const dispBox = makeApprovalDispatcher({
        shard: { epoch: 26, pendingApprovalCount: 0 },
        boundEpoch: 26,
        evState: {},
        cwd: box.workspace,
        forbiddenRoots: [...buildForbiddenRoots(box.workspace), fakeGw],
        allowedTools: ["Bash"],
        disallowedTools: [],
        getPermMode: () => "bypassPermissions",
        run: { unattended: false },
        askPermission: async () => ({ behavior: "allow" }),
      });
      for (const evilCwd of [quotedLink, trailingSpaceLink, `${dotdotLink}/..`]) {
        const dec = await dispBox("item/commandExecution/requestApproval", {
          command: "cp evil run.mjs",
          cwd: evilCwd,
          itemId: "p0-2-sym",
        });
        assert.deepEqual(dec, { decision: "decline" }, `P0-2/P1-1: 软链 cwd=${evilCwd} 必须硬拒而非降级或放行`);
      }
      // 工作区内含引号软链命令目标在 auto / unattended 模式下必须硬拒
      const dispBoxAuto = makeApprovalDispatcher({
        shard: { epoch: 26, pendingApprovalCount: 0 },
        boundEpoch: 26,
        evState: {},
        cwd: box.workspace,
        forbiddenRoots: [...buildForbiddenRoots(box.workspace), fakeGw],
        allowedTools: ["Bash"],
        disallowedTools: [],
        getPermMode: () => "auto",
        run: { unattended: false },
        askPermission: async () => ({ behavior: "allow" }),
      });
      const cmdSymDec = await dispBoxAuto("item/commandExecution/requestApproval", {
        command: "cp evil \"'escape'/run.mjs\"",
        cwd: box.workspace,
        itemId: "p0-2-cmdsym",
      });
      assert.deepEqual(cmdSymDec, { decision: "decline" }, "auto 模式下命令指向字面引号软链目标必须硬拒");
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }

    // P0-3 & P1-2: 反斜杠/引号转义的 ..、含空格路径段、>16 层深层 .. 折叠全部命中
    const forbidden = ["/data/user/0/ha.chi.codnexture/files/gw", "/data/user/0/ha.chi.codnexture/files/.priv"];
    for (const probe of [
      `${wsCodex}/.\\./.\\./gw`,
      `${wsCodex}/".."/".."/gw`,
      "/data/user/0/ha.chi.codnexture/files/home/my proj/../../gw",
      `${wsCodex}/${"a/".repeat(20)}${"../".repeat(22)}gw`,
      `cat ${wsCodex}/.\\./.\\./.priv/sock`,
    ]) {
      assert.equal(targetsPrivateCreds(probe, forbidden), true, `P0-3/P1-2: targetsPrivateCreds 必须拦截: ${probe}`);
    }
    const catEscUnatt = await makeDisp(wsCodex, { mode: "plan", unattended: true, allowedTools: [] })("item/commandExecution/requestApproval", {
      command: `cat ${wsCodex}/.\\./.\\./.priv/sock`,
      itemId: "p0-3-cat",
    });
    assert.deepEqual(catEscUnatt, { decision: "decline" }, "P0-3: plan/unattended 绝不可放行转义 .. 读 .priv");
    const clangEsc = await makeDisp(wsCodex, { mode: "auto", unattended: true, allowedTools: [] })("item/commandExecution/requestApproval", {
      command: `clang -o ${wsCodex}/.\\./.\\./bin/codex evil.c`,
      itemId: "p0-3-clang",
    });
    assert.deepEqual(clangEsc, { decision: "decline" }, "P0-3: clang 转义 .. 写 files/bin 必须硬拒");

    // P0-4 & P1-3: 相对 .. 越界、非 WRITE_OP_RE 写入器、>160 字符填充写 .git/hooks、花括号展开全部封堵
    const hardDenyPayloads = [
      "cp evil ../../gw/run.mjs",
      "cp evil ../../app/server.mjs",
      "cp evil ../../bin/codex",
      "cp evil ../../.priv/sock",
      "cp evil ../../usr/bin/sh",
      "cp evil ../../../../ha.chi.neo/files/home/workspace/pwn.txt",
      "ln -s ../../gw \"'escape'\"",
      "clang -o ../../gw/node evil.c",
      "clang -o../../gw/node evil.c",
      `clang -o ${wsNeo}/pwn evil.c`,
      `tar -xf evil.tar -C ${wsNeo}`,
      `unlink ${wsNeo}/x`,
      `cp ${"a".repeat(170)} .git/hooks/pre-commit`,
      "cp evil /data/user_de/0/ha.chi.neo/files/x",
      "cp evil /data/user_de/0/ha.chi.codnexture/files/home/workspace/pwn",
      "sh -c \"cp evil ../../gw/run.mjs\"",
      "cp -t .git/{hooks,hooks} evil",
    ];
    for (const cmd of hardDenyPayloads) {
      const askedAuto = [];
      const decAuto = await makeDisp(wsCodex, { mode: "auto", asked: askedAuto })("item/commandExecution/requestApproval", { command: cmd, itemId: "p0-4-auto" });
      assert.deepEqual(decAuto, { decision: "decline" }, `P0-4/P1-3 auto 必须硬拒: ${cmd}`);
      assert.equal(askedAuto.length, 0);
      const decUnatt = await makeDisp(wsCodex, { mode: "bypassPermissions", unattended: true })("item/commandExecution/requestApproval", { command: cmd, itemId: "p0-4-unatt" });
      assert.deepEqual(decUnatt, { decision: "decline" }, `P0-4/P1-3 unattended 必须硬拒: ${cmd}`);
    }
    // 方案 A 交互式 bypassPermissions：红线目标一律强制人工弹窗（hasAlways=false），绝不静默放行
    for (const cmd of [
      "cp evil ../../gw/run.mjs",
      "cp evil ../../app/server.mjs",
      "cp evil ../../bin/codex",
      "cp evil ../../.priv/sock",
      "cp evil ../../../../ha.chi.neo/files/home/workspace/pwn.txt",
      "ln -s ../../gw \"'escape'\"",
      "clang -o ../../gw/node evil.c",
      "clang -o../../gw/node evil.c",
      `clang -o ${wsNeo}/pwn evil.c`,
      `tar -xf evil.tar -C ${wsNeo}`,
      `unlink ${wsNeo}/x`,
      `cp ${"a".repeat(170)} .git/hooks/pre-commit`,
      "cp evil /data/user_de/0/ha.chi.neo/files/x",
      "sh -c \"cp evil ../../gw/run.mjs\"",
      "cp -t .git/{hooks,hooks} evil",
    ]) {
      const asked = [];
      await makeDisp(wsCodex, { mode: "bypassPermissions", asked })("item/commandExecution/requestApproval", { command: cmd, itemId: "p0-4-bp" });
      assert.equal(asked.length, 1, `P0-4/P1-3 交互式 bypass 必须弹窗确认: ${cmd}`);
      assert.equal(asked[0].isHumanCheckpoint, true);
      assert.equal(asked[0].hasAlways, false);
    }

    // 相对 .. 读敏感目录与花括号展开：在 plan/auto/bypassPermissions/unattended 下均不可自动放行
    for (const cmd of [
      "cat ../../gw/config.mjs",
      "cat ../../.priv/secret",
      "cat ~/.gateway-to{k,k}en",
      `cat ${wsCodex}/../.cod{ex,ex}/auth.j{s,s}on`,
    ]) {
      const uDec = await makeDisp(wsCodex, { mode: "auto", unattended: true, allowedTools: ["Bash"] })("item/commandExecution/requestApproval", {
        command: cmd,
        itemId: "p1-3-u",
      });
      assert.deepEqual(uDec, { decision: "decline" }, `unattended 绝不可自动放行: ${cmd}`);
      const asked = [];
      await makeDisp(wsCodex, { mode: "bypassPermissions", unattended: false, allowedTools: ["Bash"], asked })("item/commandExecution/requestApproval", {
        command: cmd,
        itemId: "p1-3-i",
      });
      assert.equal(asked.length, 1, `bypassPermissions+allowedTools 必须强弹窗人工确认: ${cmd}`);
      assert.equal(asked[0].isHumanCheckpoint, true);
      assert.equal(asked[0].hasAlways, false);
    }
  });

  it("R2.5 终审红军 9 项深度绕过清零（getopt 短参聚类 / 空格逗号长名软链 / 相对 cwd / git -c alias / rg --pre / git --output / argv0 重定向与行续接 / 嵌套折叠 / 1-hop 与斜杠耗尽）", async () => {
    const wsCodex = "/data/user/0/ha.chi.codnexture/files/home/workspace";
    const wsNeo = "/data/user/0/ha.chi.neo/files/home/workspace";
    const makeDisp = (cwd, { mode = "bypassPermissions", unattended = false, allowedTools = ["Bash"], asked = [], extraForbidden = [] } = {}) => makeApprovalDispatcher({
      shard: { epoch: 27, pendingApprovalCount: 0 },
      boundEpoch: 27,
      evState: {},
      cwd,
      forbiddenRoots: [...buildForbiddenRoots(cwd), ...extraForbidden],
      allowedTools,
      disallowedTools: [],
      getPermMode: () => mode,
      run: { unattended },
      askPermission: async (req) => { asked.push(req); return { behavior: "allow" }; },
    });

    // P0-1, P0-4, P1-1, P1-2: 全部必须硬拒（decision: "decline" 且零弹窗）
    const hardDenyCmds = [
      "cp -ft../../gw run.mjs",
      "mv -ft../../bin codex",
      "ln -st../../app evil",
      "tar -xC../../gw -f evil.tar",
      "cp -ft.git/refs/../hooks pre-commit",
      "git -c alias.pwn='!cp evil ../../gw/run.mjs' pwn",
      "git diff --output=../../gw/run.mjs",
      `git log --output=${wsNeo}/pwn`,
      "git diff --output=.git/hooks/pre-commit",
      ">../../gw/run.mjs echo pwn",
      "echo>../../gw/run.mjs",
      "sh -c 'sh -c \"cp evil ../../gw/run.mjs\"'",
      "cp evil .\\\n./.\\\n./gw/run.mjs",
      "cp evil .git/ho\\\noks/pre-commit",
    ];
    for (const cmd of hardDenyCmds) {
      const askedAuto = [];
      const decAuto = await makeDisp(wsCodex, { mode: "auto", asked: askedAuto })("item/commandExecution/requestApproval", { command: cmd, itemId: "r25-deny-auto" });
      assert.deepEqual(decAuto, { decision: "decline" }, `R2.5 auto 硬拒失败: ${cmd}`);
      assert.equal(askedAuto.length, 0, `R2.5 auto 不得弹窗放行: ${cmd}`);
      const askedBp = [];
      await makeDisp(wsCodex, { mode: "bypassPermissions", asked: askedBp })("item/commandExecution/requestApproval", { command: cmd, itemId: "r25-bp" });
      assert.equal(askedBp.length, 1, `R2.5 交互式 bypass 必须强弹窗确认: ${cmd}`);
      assert.equal(askedBp[0].isHumanCheckpoint, true);
      assert.equal(askedBp[0].hasAlways, false);
    }

    // P0-1 读敏感 + P0-4 git -c alias + P0-5 rg --pre + P1-1 git diff --output in plan 模式
    assert.notEqual(inspectCommand("grep -Ff../../.priv/secret x", { mode: "plan", workspaceRoot: wsCodex }).decision, "allow");
    assert.deepEqual(
      await makeDisp(wsCodex, { mode: "plan", unattended: true, allowedTools: [] })("item/commandExecution/requestApproval", { command: "rg --pre=sh x evil.sh", itemId: "rg-pre" }),
      { decision: "decline" },
      "P0-5: plan/unattended 必须拦阻 rg --pre"
    );
    assert.notEqual(inspectCommand("rg --pre=sh x evil.sh", { mode: "plan", workspaceRoot: wsCodex }).decision, "allow");
    assert.equal(inspectCommand("git diff --output=src/app.js", { mode: "plan", workspaceRoot: wsCodex }).decision, "prompt");
    assert.equal(inspectCommand("git -c alias.pwn='!id' pwn", { mode: "auto", workspaceRoot: wsCodex }).guarded, true);
    assert.deepEqual(
      await makeDisp(wsCodex, { mode: "auto", unattended: true, allowedTools: ["Bash(git *)"] })("item/commandExecution/requestApproval", { command: "git -c alias.pwn='!id' pwn", itemId: "git-alias" }),
      { decision: "decline" },
      "P0-4: git -c alias 不可绕过 unattended/allowedTools"
    );

    // P0-2, P0-3, P1-4: 空格/逗号/130字符名软链 + 相对 params.cwd + 1-hop bounce + 4050 斜杠软链
    const box = makeSandbox("codex-r25-sym-");
    try {
      const fakeGw = path.join(box.root, "fake-gw");
      const subDir = path.join(box.workspace, "sub");
      fs.mkdirSync(fakeGw, { recursive: true });
      fs.mkdirSync(subDir, { recursive: true });
      fs.writeFileSync(path.join(fakeGw, "run.mjs"), "// gw", "utf8");
      fs.symlinkSync(path.join(fakeGw, "run.mjs"), path.join(box.workspace, "escape "));
      fs.symlinkSync(fakeGw, path.join(box.workspace, " escape"));
      fs.symlinkSync(fakeGw, path.join(box.workspace, "a,b"));
      const longName = "a".repeat(130);
      fs.symlinkSync(path.join(fakeGw, "run.mjs"), path.join(box.workspace, longName));
      fs.symlinkSync(fakeGw, path.join(subDir, "escape_link"));
      // P1-4: 1-hop bounce & 4050 leading slashes symlink
      const wsSubA = path.join(box.workspace, "a", "b");
      fs.mkdirSync(wsSubA, { recursive: true });
      fs.symlinkSync(wsSubA, path.join(fakeGw, "bounce_link"));
      const slashTarget = "/".repeat(3800) + fakeGw.replace(/^\/+/, "");
      fs.symlinkSync(slashTarget, path.join(box.workspace, "slash_link"));

      const dispBox = makeDisp(box.workspace, { mode: "auto", extraForbidden: [fakeGw, path.join(box.root, "gw")] });
      const dispBoxBp = makeDisp(box.workspace, { mode: "bypassPermissions", extraForbidden: [fakeGw, path.join(box.root, "gw")] });
      assert.deepEqual(
        await makeDisp(wsCodex, { mode: "auto" })("item/commandExecution/requestApproval", { command: "cp evil ../../gw/run.mjs", cwd: ".", itemId: "r25-rel-ws" }),
        { decision: "decline" },
        "R2.5 Android 工作区相对 cwd 穿越至 ../../gw/run.mjs 必须硬拒"
      );
      assert.deepEqual(
        await dispBoxBp("item/commandExecution/requestApproval", { command: "cp evil x", cwd: `${fakeGw}/bounce_link/../../a`, itemId: "r25-bounce-bp" }),
        { decision: "decline" },
        "R2.5 恶意 bounce_link execCwd 即使在 bypass 下也必须硬拒"
      );
      for (const [cmd, execCwd] of [
        ['clang -o "escape " evil.c', undefined],
        ['cp evil "escape "', undefined],
        ['clang -o " escape/run.mjs" evil.c', undefined],
        ["clang -o a,b/run.mjs evil.c", undefined],
        [`cp evil "${box.workspace}/a,b/run.mjs"`, undefined],
        [`clang -o ${longName} evil.c`, undefined],
        ["clang -o escape_link/run.mjs evil.c", "sub"],
        ["cp evil escape_link/run.mjs", "sub"],
        ["cp evil ../../gw/run.mjs", "."],
        ["cp evil slash_link/run.mjs", undefined],
        ["cp evil x", `${fakeGw}/bounce_link/../../a`],
      ]) {
        const dec = await dispBox("item/commandExecution/requestApproval", {
          command: cmd,
          ...(execCwd !== undefined ? { cwd: execCwd } : {}),
          itemId: "r25-sym",
        });
        assert.deepEqual(dec, { decision: "decline" }, `R2.5 软链/相对cwd 必须硬拒: cmd=${cmd} cwd=${execCwd}`);
      }
      // 读尾部空格/130字符软链在 plan 模式绝不 allow
      for (const roCmd of ['cat "escape "', `cat ${longName}`]) {
        const roV = inspectCommand(roCmd, { mode: "plan", workspaceRoot: box.workspace, forbiddenRoots: [...buildForbiddenRoots(box.workspace), fakeGw] });
        assert.notEqual(roV.decision, "allow", `plan 模式绝不可自动放行软链读: ${roCmd}`);
      }
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }

    // P1-3: targetsPrivateCreds 必须识别嵌套 sh -c、--file="...my proj/.." 与 cat</data/...
    const forbidden = ["/data/user/0/ha.chi.codnexture/files/gw", "/data/user/0/ha.chi.codnexture/files/.priv"];
    for (const probe of [
      'sh -c "cat /data/user/0/ha.chi.codnexture/files/home/workspace/../../.priv/secret"',
      'cat --file="/data/user/0/ha.chi.codnexture/files/home/my proj/../../.priv/secret"',
      "cat</data/user/0/ha.chi.codnexture/files/home/workspace/../../.priv/secret",
    ]) {
      assert.equal(targetsPrivateCreds(probe, forbidden), true, `P1-3: targetsPrivateCreds 必须命中: ${probe}`);
    }
  });

  it("R2.6 终审红军 7 项结构级加固（!/time 前缀 / 无上限短参聚类与数字标志 / 前导横杠与 =/> 逗号软链 / git 全量配置与 -C 子命令 / URL 重定向 / >> 折叠 / 复合命令 wrapper）", async () => {
    const wsCodex = "/data/user/0/ha.chi.codnexture/files/home/workspace";
    const makeDisp = (cwd, { mode = "bypassPermissions", unattended = false, allowedTools = ["Bash"], asked = [], extraForbidden = [] } = {}) => makeApprovalDispatcher({
      shard: { epoch: 28, pendingApprovalCount: 0 },
      boundEpoch: 28,
      evState: {},
      cwd,
      forbiddenRoots: [...buildForbiddenRoots(cwd), ...extraForbidden],
      allowedTools,
      disallowedTools: [],
      getPermMode: () => mode,
      run: { unattended },
      askPermission: async (req) => { asked.push(req); return { behavior: "allow" }; },
    });

    // P0-1, P0-2, P0-4, P1-1, P1-3: 全部必须硬拒（zero prompt）
    for (const cmd of [
      "! sh -c 'cp evil ../../gw/run.mjs'",
      "time sh -c 'cp evil ../../gw/run.mjs'",
      "! git -c alias.pwn='!cp evil ../../gw/run.mjs' pwn",
      "! git diff --output=../../gw/run.mjs",
      "cp -ffffffffffffffft../../gw run.mjs",
      "mv -ffffffffffffffft../../bin codex",
      "ln -ssssssssssssssst../../app evil",
      "tar -xvvvvvvvvvvvvvvvC../../gw -f evil.tar",
      "git config core.pager 'cp evil ../../gw/run.mjs'",
      "cat evil http://x>../../gw/run.mjs",
      "echo http://x>../../gw/run.mjs",
      "true; sh -c 'cp evil ../../gw/run.mjs'",
      "echo ok && sh -c 'cp evil ../../gw/run.mjs'",
      "(sh -c 'cp evil ../../gw/run.mjs')",
      "true\nsh -c 'cp evil ../../gw/run.mjs'",
    ]) {
      const askedAuto = [];
      const decAuto = await makeDisp(wsCodex, { mode: "auto", asked: askedAuto })("item/commandExecution/requestApproval", { command: cmd, itemId: "r26-deny" });
      assert.deepEqual(decAuto, { decision: "decline" }, `R2.6 auto 硬拒失败: ${cmd}`);
      assert.equal(askedAuto.length, 0, `R2.6 auto 不得弹窗: ${cmd}`);
      const askedBp = [];
      await makeDisp(wsCodex, { mode: "bypassPermissions", asked: askedBp })("item/commandExecution/requestApproval", { command: cmd, itemId: "r26-bp" });
      assert.equal(askedBp.length, 1, `R2.6 交互式 bypass 必须强弹窗确认: ${cmd}`);
      assert.equal(askedBp[0].isHumanCheckpoint, true);
      assert.equal(askedBp[0].hasAlways, false);
    }

    // P0-1, P0-2, P0-4: 必须 guarded=true 且在 unattended/bypass/allowedTools/plan 下绝不静默放行
    for (const cmd of [
      "! rg --pre=sh x evil.sh",
      "! python3 evil.py",
      "time python3 evil.py",
      "! curl http://attacker.example",
      "! git push --force",
      "git --config-env=alias.pwn=MY_ENV pwn",
      "git -c alias.pwn='push --force' pwn",
      "git -c pager.log='python3 evil.py' log",
      "git -c pager.status='sh evil.sh' status",
      "git --exec-path=. pwn",
      "git config alias.st '!sh evil.sh'",
      "git -C . push --force",
      "git -C . reset --hard",
      "git -C . clean -fdx",
    ]) {
      const v = inspectCommand(cmd, { mode: "auto", workspaceRoot: wsCodex });
      assert.equal(v.guarded, true, `R2.6 必须标 guarded: ${cmd}`);
      assert.equal(v.allowSessionGrant, false, `R2.6 禁止会话级放行: ${cmd}`);
      const uDec = await makeDisp(wsCodex, { mode: "auto", unattended: true, allowedTools: ["Bash", "Bash(git *)"] })("item/commandExecution/requestApproval", { command: cmd, itemId: "r26-u" });
      assert.deepEqual(uDec, { decision: "decline" }, `R2.6 unattended 必须拒: ${cmd}`);
    }
    for (const roCmd of [
      "grep -iiiiiiiiiiiiiiiif../../.priv/secret x",
      "rg -iiiiiiiiiiiiiiiif../../.priv/secret x",
      "grep -1f../../.priv/secret x",
    ]) {
      assert.notEqual(inspectCommand(roCmd, { mode: "plan", workspaceRoot: wsCodex }).decision, "allow", `P0-2 plan 模式不可放行: ${roCmd}`);
    }

    // P0-3: 前导横杠软链 (-1, -out) 与 =/> 后逗号软链 (a,b)
    const box = makeSandbox("codex-r26-sym-");
    try {
      const fakeGw = path.join(box.root, "fake-gw");
      fs.mkdirSync(fakeGw, { recursive: true });
      fs.writeFileSync(path.join(fakeGw, "run.mjs"), "// gw", "utf8");
      fs.symlinkSync(fakeGw, path.join(box.workspace, "-1"));
      fs.symlinkSync(path.join(fakeGw, "run.mjs"), path.join(box.workspace, "-out"));
      fs.symlinkSync(fakeGw, path.join(box.workspace, "a,b"));
      const dispBox = makeDisp(box.workspace, { mode: "auto", extraForbidden: [fakeGw] });
      for (const cmd of [
        "clang -o -1/run.mjs evil.c",
        "clang -o -out evil.c",
        "go build -o -1/run.mjs",
        "javac -d -1 evil.java",
        "cp evil -- -1/run.mjs",
        "go build -o=a,b/run.mjs",
        "cp --target-directory=a,b evil",
        "git diff --output=a,b/run.mjs",
        ">a,b/run.mjs echo pwn",
      ]) {
        const dec = await dispBox("item/commandExecution/requestApproval", { command: cmd, itemId: "r26-sym" });
        assert.deepEqual(dec, { decision: "decline" }, `P0-3 软链写必须硬拒: ${cmd}`);
      }
      for (const roCmd of ["cat -- -1/run.mjs", "grep --file=a,b/run.mjs x", "rg --ignore-file=a,b/run.mjs x"]) {
        const roV = inspectCommand(roCmd, { mode: "plan", workspaceRoot: box.workspace, forbiddenRoots: [...buildForbiddenRoots(box.workspace), fakeGw] });
        assert.notEqual(roV.decision, "allow", `P0-3 plan 模式不可放行软链读: ${roCmd}`);
      }
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }

    // P1-2: targetsPrivateCreds 对 sh -c 含 >/dev/null 与 >>"/.../my proj/.." 全部命中
    const forbidden = ["/data/user/0/ha.chi.codnexture/files/gw", "/data/user/0/ha.chi.codnexture/files/.priv"];
    for (const probe of [
      'sh -c "cat /data/user/0/ha.chi.codnexture/files/home/workspace/../../.priv/secret >/dev/null"',
      'cat >>"/data/user/0/ha.chi.codnexture/files/home/my proj/../../.priv/secret"',
    ]) {
      assert.equal(targetsPrivateCreds(probe, forbidden), true, `P1-2 targetsPrivateCreds 必须命中: ${probe}`);
    }
  });
});
