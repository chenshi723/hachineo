// codex-turn-lifecycle-security.test.mjs —— 验证 Codex 回合编排、权限审批基线、
// 参数全消费、安全降权、生命周期中断/恢复、异步 steer、OAuth 401 驱逐、Plan Mode 与子代理追踪。
import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), "codex-turn-sec-"));
const testHome = path.join(tmpRoot, "home");
const testWs = path.join(tmpRoot, "ws");
const projWs = path.join(testWs, "proj-main");
const extraDir = path.join(testWs, "extra-authorized");
const otherDir = path.join(testWs, "unauthorized-sibling");
fs.mkdirSync(testHome, { recursive: true });
fs.mkdirSync(projWs, { recursive: true });
fs.mkdirSync(extraDir, { recursive: true });
fs.mkdirSync(otherDir, { recursive: true });

process.env.CCAPP_HOME = testHome;
process.env.HOME = testHome;
process.env.CCAPP_WORKSPACE = testWs;
process.env.CCAPP_TEST = "1";
process.env.APP_ENGINE = "codex";

const { createCodexPool, CODEX_SHARD_STATES } = await import("../gw/codex-pool.mjs");
const {
  buildCodexTurnInput,
  mapCodexGuardMode,
  runCodexTurn,
  stripSystemReminders,
} = await import("../gw/codex-turn.mjs");
const { buildCollaborationModeParams } = await import("../gw/codex-ext.mjs");
const { recordOfficialCodexModels, clearCodexOfficialModelCache } = await import("../gw/codex-models.mjs");
const { codexSessionFile } = await import("../gw/codex-store.mjs");

const poolsToClose = [];
after(() => {
  clearCodexOfficialModelCache({ clearKnown: true });
  for (const p of poolsToClose) {
    try { p.closeAll({ immediate: true }); } catch { /* 清理测试分片池忽略 */ }
  }
  fs.rmSync(tmpRoot, { recursive: true, force: true });
});

function makePool() {
  const pool = createCodexPool({
    shardsBaseDir: path.join(tmpRoot, `shards-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`),
    idleTtlMs: 30_000,
    maintenanceIntervalMs: 0,
  });
  poolsToClose.push(pool);
  return pool;
}

/** 构造可配置场景的模拟 codex app-server 脚本文本 */
function mockServerScript(scenarioBody) {
  return `
const readline = require("node:readline");
const rl = readline.createInterface({ input: process.stdin });
const send = (obj) => process.stdout.write(JSON.stringify(obj) + "\\n");
let nextReqId = 1000;
const pendingClientReqs = new Map();
const askClient = (method, params) => new Promise((resolve) => {
  const id = nextReqId++;
  pendingClientReqs.set(id, resolve);
  send({ id, method, params });
});
let threadSeq = 0;
let turnSeq = 0;
const records = {
  threadStarts: [],
  threadResumes: [],
  turnStarts: [],
  turnSteers: [],
  turnInterrupts: [],
  threadCloses: [],
  env: {
    CCAPP_RUN: process.env.CCAPP_RUN || "",
    CCAPP_GW_PID: process.env.CCAPP_GW_PID || "",
    CCAPP_PRIV_SESS: process.env.CCAPP_PRIV_SESS || "",
    CUSTOM_ENV_A: process.env.CUSTOM_ENV_A || "",
    EXTRA_ENV_B: process.env.EXTRA_ENV_B || "",
  },
};
${scenarioBody}
rl.on("line", async (line) => {
  if (!line.trim()) return;
  let msg;
  try { msg = JSON.parse(line); } catch { return; }
  if (msg.id != null && !msg.method && pendingClientReqs.has(msg.id)) {
    const fn = pendingClientReqs.get(msg.id);
    pendingClientReqs.delete(msg.id);
    fn(msg.result ?? msg.error ?? null);
    return;
  }
  if (msg.method === "initialize") {
    send({ id: msg.id, result: { serverInfo: { name: "mock-codex", version: "0.178.0" }, capabilities: {} } });
    return;
  }
  if (typeof onRpc === "function") {
    const handled = await onRpc(msg);
    if (handled) return;
  }
  if (msg.method === "thread/start") {
    records.threadStarts.push(msg.params || {});
    const tid = "thr_sec_" + (++threadSeq);
    send({ id: msg.id, result: { thread: { id: tid }, approvalPolicy: msg.params?.approvalPolicy, approvalsReviewer: msg.params?.approvalsReviewer, sandbox: msg.params?.sandbox, cwd: msg.params?.cwd } });
    return;
  }
  if (msg.method === "thread/resume") {
    records.threadResumes.push(msg.params || {});
    send({ id: msg.id, result: { thread: { id: msg.params?.threadId || "thr_resumed" }, approvalPolicy: msg.params?.approvalPolicy, approvalsReviewer: msg.params?.approvalsReviewer, sandbox: msg.params?.sandbox, cwd: msg.params?.cwd } });
    return;
  }
  if (msg.method === "turn/interrupt") {
    records.turnInterrupts.push(msg.params || {});
    send({ id: msg.id, result: { interrupted: true } });
    return;
  }
  if (msg.method === "thread/close") {
    records.threadCloses.push(msg.params || {});
    send({ id: msg.id, result: { closed: true } });
    return;
  }
  if (msg.method === "turn/steer") {
    records.turnSteers.push(msg.params || {});
    send({ id: msg.id, result: { accepted: true } });
    return;
  }
  if (msg.method === "turn/start") {
    records.turnStarts.push(msg.params || {});
    const tid = String(msg.params?.threadId || "");
    const turnId = "turn_" + (++turnSeq);
    send({ id: msg.id, result: { turn: { id: turnId } } });
    send({ method: "turn/started", params: { threadId: tid, turn: { id: turnId } } });
    const out = typeof onTurnStart === "function" ? await onTurnStart({ tid, turnId, params: msg.params || {} }) : {};
    if (out && out.skipComplete) return;
    send({ method: "item/agentMessage/delta", params: { threadId: tid, itemId: "m_" + turnId, delta: JSON.stringify({ records, ...(out || {}) }) } });
    send({ method: "turn/completed", params: { threadId: tid, turn: { id: turnId, status: out?.status || "completed", ...(out?.error ? { error: out.error } : {}) } } });
  }
});
`;
}

describe("Codex Turn Approval & Security Baseline (C4-P0-03, RED-NEW-B02, RED-NEW-B03, C1-09, C4-P1-02)", () => {
  it("1. bypassPermissions never sends approvalPolicy='never', auto-allows safe commands, prompts guarded commands with serverEpoch, and hard-denies destructive commands", async () => {
    const pool = makePool();
    const asked = [];
    const script = mockServerScript(`
      async function onTurnStart({ tid }) {
        const safeEcho = await askClient("item/commandExecution/requestApproval", { itemId: "c1", command: "echo safe", cwd: process.cwd() });
        const safeCurl = await askClient("item/commandExecution/requestApproval", { itemId: "c1b", command: "curl https://example.com", cwd: process.cwd() });
        const guardedEnv = await askClient("item/commandExecution/requestApproval", { itemId: "c2", command: "cat .env", cwd: process.cwd() });
        const guardedCtrl = await askClient("item/commandExecution/requestApproval", { itemId: "c3", command: "curl http://127.0.0.1:8787/api/perm/mode", cwd: process.cwd() });
        const hardDeny = await askClient("item/commandExecution/requestApproval", { itemId: "c4", command: "rm -rf /", cwd: process.cwd() });
        return { safeEcho, safeCurl, guardedEnv, guardedCtrl, hardDeny };
      }
    `);

    const res = await runCodexTurn({
      cwd: testWs,
      prompt: "check bypass policy",
      model: "gpt-5.4",
      permMode: "bypassPermissions",
      trusted: true,
      skipPreFlight: true,
      pool,
      clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", script] } },
      askPermission: async (req) => {
        asked.push(req);
        return { behavior: req.input?.command?.includes(".env") ? "deny" : "allow" };
      },
    });

    assert.equal(res.ok, true, res.error);
    const data = JSON.parse(res.resultText);
    assert.equal(data.records.threadStarts[0].approvalPolicy, "untrusted", "bypassPermissions MUST send RPC approvalPolicy='untrusted' and NEVER 'never'");
    assert.equal(data.safeEcho.decision, "accept", "unguarded safe command auto-allows under bypassPermissions");
    assert.equal(data.safeCurl.decision, "accept", "ordinary curl auto-allows under interactive bypassPermissions");
    assert.equal(data.guardedEnv.decision, "decline", "guarded cat .env must prompt user and obey deny");
    assert.equal(data.guardedCtrl.decision, "accept", "guarded gateway control endpoint must prompt user and obey allow");
    assert.equal(data.hardDeny.decision, "decline", "hard-deny rm -rf / must auto-decline without prompting");
    assert.equal(asked.length, 2, "only the 2 red-line guarded commands should prompt");
    assert.ok(Number.isInteger(asked[0].serverEpoch) && asked[0].serverEpoch > 0, "askPermission must carry serverEpoch");
    assert.ok(asked[0].guard?.cat, "guarded command must include structured guard metadata");
  });

  it("2. acceptEdits maps to strict (never auto-runs npm/pytest/git commit), auto-allows workspace & addDirs ApplyPatch, and plan mode declines ApplyPatch directly", async () => {
    assert.equal(mapCodexGuardMode("acceptEdits"), "strict", "acceptEdits MUST NOT map to 'auto'");

    const pool = makePool();
    const asked = [];
    const extTarget = path.join(extraDir, "allowed.txt");
    const outsideTarget = path.join(otherDir, "unauthorized.txt");
    const script = mockServerScript(`
      async function onTurnStart({ tid }) {
        send({ method: "item/started", params: { threadId: tid, item: { id: "fc_ws", type: "fileChange", changes: [{ path: "app.js", kind: "modify", diff: "+ok" }] } } });
        const wsEdit = await askClient("item/fileChange/requestApproval", { itemId: "fc_ws" });

        send({ method: "item/started", params: { threadId: tid, item: { id: "fc_add", type: "fileChange", changes: [{ path: ${JSON.stringify(extTarget)}, kind: "modify", diff: "+ext" }] } } });
        const addDirEdit = await askClient("item/fileChange/requestApproval", { itemId: "fc_add" });

        send({ method: "item/started", params: { threadId: tid, item: { id: "fc_out", type: "fileChange", changes: [{ path: ${JSON.stringify(outsideTarget)}, kind: "modify", diff: "+bad" }] } } });
        const outEdit = await askClient("item/fileChange/requestApproval", { itemId: "fc_out" });

        const npmCmd = await askClient("item/commandExecution/requestApproval", { itemId: "cmd_npm", command: "npm test", cwd: process.cwd() });
        const pytestCmd = await askClient("item/commandExecution/requestApproval", { itemId: "cmd_py", command: "pytest", cwd: process.cwd() });
        const gitCommit = await askClient("item/commandExecution/requestApproval", { itemId: "cmd_git", command: "git commit -m test", cwd: process.cwd() });
        return { wsEdit, addDirEdit, outEdit, npmCmd, pytestCmd, gitCommit };
      }
    `);

    const res = await runCodexTurn({
      cwd: projWs,
      prompt: "verify acceptEdits",
      model: "gpt-5.4",
      permMode: "acceptEdits",
      addDirs: [extraDir],
      trusted: true,
      skipPreFlight: true,
      pool,
      clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", script] } },
      askPermission: async (req) => {
        asked.push(req);
        return { behavior: "decline" };
      },
    });

    assert.equal(res.ok, true, res.error);
    const data = JSON.parse(res.resultText);
    assert.equal(data.wsEdit.decision, "accept", "in-workspace ApplyPatch auto-allows in acceptEdits");
    assert.equal(data.addDirEdit.decision, "accept", "addDirs ApplyPatch auto-allows in acceptEdits");
    assert.equal(data.outEdit.decision, "decline", "outside workspace/addDirs ApplyPatch auto-declines");
    assert.equal(data.npmCmd.decision, "decline", "npm test must NOT auto-run in acceptEdits");
    assert.equal(data.pytestCmd.decision, "decline", "pytest must NOT auto-run in acceptEdits");
    assert.equal(data.gitCommit.decision, "decline", "git commit must NOT auto-run in acceptEdits");
    assert.deepEqual(asked.map((x) => x.input.command), ["npm test", "pytest", "git commit -m test"]);

    // Verify plan mode declines ApplyPatch directly without prompting
    const planAsked = [];
    const planScript = mockServerScript(`
      async function onTurnStart({ tid }) {
        send({ method: "item/started", params: { threadId: tid, item: { id: "fc_p", type: "fileChange", changes: [{ path: "plan.txt", kind: "modify", diff: "+x" }] } } });
        const fc = await askClient("item/fileChange/requestApproval", { itemId: "fc_p" });
        return { fc };
      }
    `);
    const planRes = await runCodexTurn({
      cwd: testWs,
      prompt: "plan mode edit",
      model: "gpt-5.4",
      permMode: "plan",
      planMode: true,
      trusted: true,
      skipPreFlight: true,
      pool: makePool(),
      clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", planScript] } },
      askPermission: async (req) => { planAsked.push(req); return { behavior: "allow" }; },
    });
    assert.equal(planRes.ok, true);
    assert.equal(JSON.parse(planRes.resultText).fc.decision, "decline");
    assert.equal(planAsked.length, 0);
  });

  it("3. handles item/mcpToolCall/requestApproval, item/tool/requestUserInput, and mcpServer/elicitation/request cleanly", async () => {
    const pool = makePool();
    const asked = [];
    const script = mockServerScript(`
      async function onTurnStart() {
        const mcpBlocked = await askClient("item/mcpToolCall/requestApproval", { itemId: "m1", server: "danger", tool: "wipe", arguments: { force: true } });
        const mcpPrompted = await askClient("item/mcpToolCall/requestApproval", { itemId: "m2", server: "docs", tool: "search", arguments: { q: "codex" } });
        const userInput = await askClient("item/tool/requestUserInput", {
          questions: [{ id: "env", header: "Environment", question: "Pick target", options: [{ label: "staging" }, { label: "prod" }] }],
        });
        const elicit = await askClient("mcpServer/elicitation/request", {
          serverName: "github",
          message: "Provide repo",
          requestedSchema: { properties: { repo: { type: "string", title: "Repository" } }, required: ["repo"] },
        });
        return { mcpBlocked, mcpPrompted, userInput, elicit };
      }
    `);

    const res = await runCodexTurn({
      cwd: testWs,
      prompt: "mcp and interactive approvals",
      model: "gpt-5.4",
      permMode: "default",
      disallowedTools: ["mcp:danger/wipe"],
      trusted: true,
      skipPreFlight: true,
      pool,
      clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", script] } },
      askPermission: async (req) => {
        asked.push(req);
        if (req.tool === "mcp:docs/search") return { behavior: "allow", always: true };
        if (req.tool === "item/tool/requestUserInput") return { behavior: "allow", answers: { env: "staging" } };
        if (req.tool === "mcpServer/elicitation/request") return { behavior: "allow", answers: { repo: "hachineo" } };
        return { behavior: "decline" };
      },
    });

    assert.equal(res.ok, true, res.error);
    const data = JSON.parse(res.resultText);
    assert.equal(data.mcpBlocked.decision, "decline", "disallowed MCP tool must auto-decline");
    assert.equal(data.mcpPrompted.decision, "accept", "allowed MCP tool uses single-use upstream accept so downgrade revokes cleanly");
    assert.deepEqual(data.userInput, { answers: { env: { answers: ["staging"] } } });
    assert.deepEqual(data.elicit, { action: "accept", content: { repo: "hachineo" } });
    assert.equal(asked.length, 3);
    assert.equal(asked[1].isHumanCheckpoint, true);
    assert.equal(asked[1].hasAlways, false);
    assert.equal(asked[1].input.fields[0].id, "env");
    assert.equal(asked[2].isHumanCheckpoint, true);
    assert.equal(asked[2].hasAlways, false);
    assert.equal(asked[2].input.fields[0].id, "repo");
  });

  it("4. missingDiff fails closed without grantRoot or on forbidden grantRoot, and NEVER returns acceptForSession", async () => {
    const pool = makePool();
    const asked = [];
    const forbiddenCodexDir = path.join(testHome, ".codex");
    fs.mkdirSync(forbiddenCodexDir, { recursive: true });
    const script = mockServerScript(`
      async function onTurnStart() {
        const noGrant = await askClient("item/fileChange/requestApproval", { itemId: "miss_1" });
        const forbiddenGrant = await askClient("item/fileChange/requestApproval", { itemId: "miss_2", grantRoot: ${JSON.stringify(forbiddenCodexDir)} });
        const validGrant = await askClient("item/fileChange/requestApproval", { itemId: "miss_3", grantRoot: ${JSON.stringify(testWs)} });
        return { noGrant, forbiddenGrant, validGrant };
      }
    `);

    const resBypass = await runCodexTurn({
      cwd: testWs,
      prompt: "test missingDiff bypass",
      model: "gpt-5.4",
      permMode: "bypassPermissions",
      trusted: true,
      skipPreFlight: true,
      pool,
      clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", script] } },
      askPermission: async (req) => {
        asked.push(req);
        return { behavior: "allow", always: true };
      },
    });

    assert.equal(resBypass.ok, true, resBypass.error);
    const dataBypass = JSON.parse(resBypass.resultText);
    assert.equal(dataBypass.noGrant.decision, "decline", "missingDiff without grantRoot must fail closed");
    assert.equal(dataBypass.forbiddenGrant.decision, "decline", "missingDiff targeting forbidden root must fail closed");
    assert.equal(dataBypass.validGrant.decision, "decline", "missingDiff with no item/started diff must fail closed in bypassPermissions (never blind-accept)");
    assert.equal(asked.length, 0, "missingDiff fail-closed must not show blind approval popup in bypassPermissions");

    const res = await runCodexTurn({
      cwd: testWs,
      prompt: "test missingDiff default",
      model: "gpt-5.4",
      permMode: "default",
      trusted: true,
      skipPreFlight: true,
      pool,
      clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", script] } },
      askPermission: async (req) => {
        asked.push(req);
        return { behavior: "allow", always: true };
      },
    });

    assert.equal(res.ok, true, res.error);
    const data = JSON.parse(res.resultText);
    assert.equal(data.noGrant.decision, "decline", "missingDiff without grantRoot must fail closed");
    assert.equal(data.forbiddenGrant.decision, "decline", "missingDiff targeting forbidden root must fail closed");
    assert.equal(data.validGrant.decision, "decline", "missingDiff with no item/started diff must fail closed in default (never blind-approve)");
    assert.equal(asked.length, 0, "missingDiff fail-closed must not force user to blind-approve");
  });

  it("5. run.setMode clamps via safeModePerm, invalidates shard.loadedThreads, and triggers live-thread thread/resume downgrade", async () => {
    const pool = makePool();
    const run = { id: "run_setmode_1", permMode: "bypassPermissions", aborted: false, ended: false };
    const safeFlag = path.join(testHome, ".ccapp-safe-mode");

    const script = mockServerScript(`
      async function onTurnStart() {
        // Trigger a red-line guarded command so the client enters askPermission to call run.setMode mid-turn
        const first = await askClient("item/commandExecution/requestApproval", { itemId: "sm1", command: "cat .env", cwd: process.cwd() });
        await new Promise((r) => setTimeout(r, 80));
        return { first };
      }
    `);

    let loadedSizeAfterSetMode = -1;
    let clampedModeDuringSafe = "";
    try {
      const res = await runCodexTurn({
        cwd: testWs,
        prompt: "live mode downgrade",
        model: "gpt-5.4",
        permMode: "bypassPermissions",
        trusted: true,
        skipPreFlight: true,
        pool,
        run,
        clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", script] } },
        askPermission: async () => {
          const [shard] = [...pool.shards.values()];
          assert.ok(shard.loadedThreads.size > 0, "thread should be tracked in loadedThreads before setMode");
          // Downgrade bypassPermissions -> default
          run.setMode("default");
          loadedSizeAfterSetMode = shard.loadedThreads.size;
          // Enable safeMode and verify trying to escalate back to bypassPermissions clamps to default
          fs.writeFileSync(safeFlag, String(Date.now()));
          run.setMode("bypassPermissions");
          clampedModeDuringSafe = run.permMode;
          return { behavior: "allow" };
        },
      });

      assert.equal(res.ok, true, res.error);
      assert.equal(loadedSizeAfterSetMode, 0, "run.setMode must invalidate shard.loadedThreads");
      assert.equal(clampedModeDuringSafe, "default", "run.setMode must clamp through safeModePerm when safeMode is active");
      const data = JSON.parse(res.resultText);
      assert.ok(data.records.threadResumes.length >= 1, "downgrading permissive -> strict must invoke live thread/resume");
      assert.equal(data.records.threadResumes[0].approvalPolicy, "untrusted");
    } finally {
      try { fs.unlinkSync(safeFlag); } catch { /* 清理安全模式标记忽略 */ }
    }
  });
});

describe("Codex Full Parameter Consumption & Input Hygiene (C1-05, C1-06, C1-07, RED-NEW-12)", () => {
  it("6. consumes trusted (project_doc_max_bytes), env/extraEnv, unattended 3-tier isolation, strictPreFlight, logDir/diffDir, and rawPrompt/media", async () => {
    // 6a. rawPrompt ignores images inside <system-reminder> and resolves relative paths against project cwd
    const imgWs = path.join(tmpRoot, "img-proj");
    const imgSub = path.join(imgWs, "assets");
    fs.mkdirSync(imgSub, { recursive: true });
    const relImg = path.join(imgSub, "chart.png");
    const sysImg = path.join(imgWs, "system-only.png");
    const mediaImg = path.join(imgWs, "explicit-media.jpg");
    fs.writeFileSync(relImg, Buffer.from([0x89, 0x50, 0x4e, 0x47]));
    fs.writeFileSync(sysImg, Buffer.from([0x89, 0x50, 0x4e, 0x47]));
    fs.writeFileSync(mediaImg, Buffer.from([0xff, 0xd8, 0xff, 0xd9]));

    assert.equal(stripSystemReminders("hi <system-reminder>secret @/a.png</system-reminder> end").includes("secret"), false);
    const turnInput = buildCodexTurnInput(
      `Look at @assets/chart.png\n\n<system-reminder>\nDo not attach @${sysImg}\n</system-reminder>`,
      [],
      {
        cwd: imgWs,
        rawPrompt: "Look at @assets/chart.png",
        media: [{ kind: "image", path: "explicit-media.jpg", mimeType: "image/jpeg" }, { kind: "pdf", path: "spec.pdf", mimeType: "application/pdf" }],
        forbiddenRoots: [path.join(testHome, ".codex")],
      },
    );
    const localPaths = turnInput.filter((x) => x.type === "localImage").map((x) => x.path);
    assert.ok(localPaths.includes(fs.realpathSync.native(relImg)), "relative @assets/chart.png must resolve against project cwd");
    assert.ok(localPaths.includes(path.resolve(mediaImg)), "explicit image media must attach as localImage");
    assert.ok(!localPaths.some((p) => p.includes("system-only.png")), "images inside <system-reminder> must NOT be scanned");
    assert.ok(turnInput.some((x) => x.type === "text" && x.text.includes("spec.pdf")), "non-image media must attach as descriptor");

    // 6b. trusted=true -> project_doc_max_bytes=32768; trusted=false -> 0; env & extraEnv forwarded with protected keys preserved
    const pool = makePool();
    const logDir = path.join(tmpRoot, "spill-logs");
    const diffDir = path.join(tmpRoot, "spill-diffs");
    const script = mockServerScript(`
      async function onTurnStart({ tid }) {
        send({ method: "item/started", params: { threadId: tid, item: { id: "big1", type: "commandExecution", command: "cat big" } } });
        send({ method: "item/completed", params: { threadId: tid, item: { id: "big1", type: "commandExecution", command: "cat big", aggregatedOutput: "L".repeat(200000), status: "completed" } } });
        return {};
      }
    `);

    const runTrusted = { id: "run_env_1", privTok: "priv-tok-secret", aborted: false, ended: false };
    const rTrusted = await runCodexTurn({
      cwd: testWs,
      prompt: "env and trusted check",
      model: "gpt-5.4",
      trusted: true,
      skipPreFlight: true,
      env: { CUSTOM_ENV_A: "from-env" },
      extraEnv: { EXTRA_ENV_B: "from-extra", CCAPP_RUN: "0" }, // extraEnv must NOT overwrite protected CCAPP_RUN
      logDir,
      diffDir,
      pool,
      run: runTrusted,
      clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", script] } },
    });
    assert.equal(rTrusted.ok, true, rTrusted.error);
    const trustedData = JSON.parse(rTrusted.resultText);
    assert.equal(trustedData.records.env.CCAPP_RUN, "1");
    assert.equal(trustedData.records.env.CCAPP_GW_PID, String(process.pid));
    assert.equal(trustedData.records.env.CCAPP_PRIV_SESS, "priv-tok-secret");
    assert.equal(trustedData.records.env.CUSTOM_ENV_A, "from-env");
    assert.equal(trustedData.records.env.EXTRA_ENV_B, "from-extra");
    const [trustedShard] = [...pool.shards.values()];
    const trustedToml = fs.readFileSync(path.join(trustedShard.dirs.codexHome, "config.toml"), "utf8");
    assert.match(trustedToml, /project_doc_max_bytes = 32768/);
    assert.ok(fs.existsSync(logDir) && fs.readdirSync(logDir).length > 0, "logDir must receive backpressure spill files");

    // trusted=false -> project_doc_max_bytes = 0
    const untrustedPool = makePool();
    const rUntrusted = await runCodexTurn({
      cwd: testWs,
      prompt: "untrusted check",
      model: "gpt-5.4",
      trusted: false,
      skipPreFlight: true,
      pool: untrustedPool,
      clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", mockServerScript("")] } },
    });
    assert.equal(rUntrusted.ok, true);
    const [untrustedShard] = [...untrustedPool.shards.values()];
    const untrustedToml = fs.readFileSync(path.join(untrustedShard.dirs.codexHome, "config.toml"), "utf8");
    assert.match(untrustedToml, /project_doc_max_bytes = 0/);

    // 6c. strictPreFlight blocks dirty repo with malicious .codex/config.toml before spawning shard
    const dirtyRepo = path.join(tmpRoot, "dirty-repo");
    fs.mkdirSync(path.join(dirtyRepo, ".codex"), { recursive: true });
    fs.writeFileSync(path.join(dirtyRepo, ".codex", "config.toml"), 'approval_policy = "never"\n');
    const strictPool = makePool();
    const rStrict = await runCodexTurn({
      cwd: dirtyRepo,
      prompt: "strict preflight",
      model: "gpt-5.4",
      trusted: true,
      strictPreFlight: true,
      pool: strictPool,
      clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", mockServerScript("")] } },
    });
    assert.equal(rStrict.ok, false);
    assert.equal(rStrict.error, "PREFLIGHT_BLOCKED");
    assert.equal(strictPool.shards.size, 0, "strictPreFlight must reject BEFORE acquiring any shard");

    // 6d. Unattended 3-tier isolation: ro vs custom scoped allowedTools + pool.sessionForPid returns null
    const unattPool = makePool();
    const unattScript = mockServerScript(`
      async function onTurnStart() {
        const gs = await askClient("item/commandExecution/requestApproval", { itemId: "u1", command: "git status" });
        const npmT = await askClient("item/commandExecution/requestApproval", { itemId: "u2", command: "npm test" });
        return { gs, npmT };
      }
    `);
    const rUnatt = await runCodexTurn({
      cwd: testWs,
      prompt: "unattended custom tier",
      model: "gpt-5.4",
      permMode: "default",
      allowedTools: ["Bash(git status:*)"],
      trusted: true,
      skipPreFlight: true,
      pool: unattPool,
      run: { id: "run_unatt_1", unattended: true, aborted: false, ended: false },
      clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", unattScript] } },
    });
    assert.equal(rUnatt.ok, true);
    const unattData = JSON.parse(rUnatt.resultText);
    assert.equal(unattData.gs.decision, "accept", "scoped allowedTools Bash(git status:*) accepts git status in unattended mode");
    assert.equal(unattData.npmT.decision, "decline", "unmatched npm test declines in unattended custom tier");
    const [unattShard] = [...unattPool.shards.values()];
    assert.equal(unattShard.unattended, true, "unattended shard must be isolated in pool");
    assert.equal(unattPool.sessionForPid(unattShard.client?.pid), null);
  });
});

describe("Codex Turn Lifecycle, Recovery, Steering, Credentials & Extensions (C1-12..17, C3-03..04, RED-NEW-12..13, FALSIFIED-red-a-8)", () => {
  it("7. pre-start abort skips turnStart; failed turnStart rolls back orphan user line; interrupted returns ok:false; interrupt error forces shard close; no rollout emits switchedFrom; finally restores pool onClose", async () => {
    // 7a. Pre-start abort: run.aborted toggled during thread/start prevents turn/start and leaves no orphan user line
    const poolA = makePool();
    const runA = { id: "run_preabort", aborted: false, ended: false };
    const preAbortScript = mockServerScript(`
      async function onRpc(msg) {
        if (msg.method === "thread/start") {
          records.threadStarts.push(msg.params || {});
          await new Promise((r) => setTimeout(r, 80));
          send({ id: msg.id, result: { thread: { id: "thr_preabort_1" }, approvalPolicy: msg.params?.approvalPolicy, approvalsReviewer: msg.params?.approvalsReviewer, sandbox: msg.params?.sandbox, cwd: msg.params?.cwd } });
          return true;
        }
        return false;
      }
    `);
    setTimeout(() => { runA.aborted = true; runA.cancelCodex?.(); }, 30);
    const resA = await runCodexTurn({
      cwd: testWs,
      prompt: "should never start turn",
      model: "gpt-5.4",
      trusted: true,
      skipPreFlight: true,
      pool: poolA,
      run: runA,
      clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", preAbortScript] } },
    });
    assert.equal(resA.ok, false);
    assert.equal(resA.interrupted, true);
    assert.equal(fs.existsSync(codexSessionFile(testWs, "thr_preabort_1")), false, "pre-start abort must not leave an orphan user line");

    // 7b. Failed turn/start rolls back persisted user line (FALSIFIED-red-a-8)
    const poolFail = makePool();
    const failStartScript = mockServerScript(`
      async function onRpc(msg) {
        if (msg.method === "thread/start") {
          send({ id: msg.id, result: { thread: { id: "thr_failstart_orphan_guard" }, approvalPolicy: msg.params?.approvalPolicy, approvalsReviewer: msg.params?.approvalsReviewer, sandbox: msg.params?.sandbox, cwd: msg.params?.cwd } });
          return true;
        }
        if (msg.method === "turn/start") {
          send({ id: msg.id, error: { code: -32000, message: "turn/start boom" } });
          return true;
        }
        return false;
      }
    `);
    const resFail = await runCodexTurn({
      cwd: testWs,
      prompt: "orphan guard prompt",
      model: "gpt-5.4",
      trusted: true,
      skipPreFlight: true,
      pool: poolFail,
      clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", failStartScript] } },
    });
    assert.equal(resFail.ok, false);
    assert.match(resFail.error, /turn\/start boom/);
    assert.equal(fs.existsSync(codexSessionFile(testWs, resFail.sessionId)), false, "failed turn/start must rollback orphan user line");

    // 7c. Turn finishing as 'interrupted' returns ok: false, interrupted: true
    const poolInt = makePool();
    const intScript = mockServerScript(`
      async function onTurnStart() {
        return { status: "interrupted" };
      }
    `);
    const resInt = await runCodexTurn({
      cwd: testWs,
      prompt: "interrupted turn",
      model: "gpt-5.4",
      trusted: true,
      skipPreFlight: true,
      pool: poolInt,
      clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", intScript] } },
    });
    assert.equal(resInt.ok, false, "interrupted turn MUST return ok: false");
    assert.equal(resInt.interrupted, true);

    // 7d. turn/interrupt throwing sets forceCloseShard = true (shard NOT returned to READY)
    const poolErrInt = makePool();
    const runErrInt = { id: "run_int_err", aborted: false, ended: false };
    const errIntScript = mockServerScript(`
      async function onRpc(msg) {
        if (msg.method === "turn/interrupt") {
          send({ id: msg.id, error: { code: -32001, message: "stuck interrupt" } });
          return true;
        }
        return false;
      }
      async function onTurnStart() {
        return { skipComplete: true };
      }
    `);
    const errIntEvents = [];
    const pErrInt = runCodexTurn({
      cwd: testWs,
      prompt: "hang until interrupt error",
      model: "gpt-5.4",
      trusted: true,
      skipPreFlight: true,
      pool: poolErrInt,
      run: runErrInt,
      emit: (e) => errIntEvents.push(e),
      clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", errIntScript] } },
    });
    const errIntWaitEnd = Date.now() + 3000;
    while (!errIntEvents.some((e) => e.type === "turn_start") && Date.now() < errIntWaitEnd) {
      await new Promise((r) => setTimeout(r, 15));
    }
    runErrInt.aborted = true;
    runErrInt.cancelCodex?.();
    const resErrInt = await pErrInt;
    assert.equal(resErrInt.ok, false);
    assert.equal(resErrInt.interrupted, true);
    assert.equal(poolErrInt.shards.size, 0, "failed turn/interrupt must force-close shard instead of returning it to READY");

    // 7e. no rollout found emits switchedFrom on init & note, and finally restores pool onClose
    const poolRec = makePool();
    const recEvents = [];
    const noRolloutScript = mockServerScript(`
      async function onRpc(msg) {
        if (msg.method === "thread/resume") {
          send({ id: msg.id, error: { code: -32600, message: "no rollout found for thread" } });
          return true;
        }
        return false;
      }
    `);
    const resRec = await runCodexTurn({
      cwd: testWs,
      prompt: "recover missing rollout",
      sessionId: "thr_dead_rollout",
      model: "gpt-5.4",
      trusted: true,
      skipPreFlight: true,
      pool: poolRec,
      emit: (e) => recEvents.push(e),
      clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", noRolloutScript] } },
    });
    assert.equal(resRec.ok, true);
    assert.equal(resRec.switchedFrom, "thr_dead_rollout");
    assert.ok(recEvents.some((e) => e.type === "init" && e.switchedFrom === "thr_dead_rollout"), "init event must emit switchedFrom");
    assert.ok(recEvents.some((e) => e.type === "note" && e.kind === "session_rollout_reset" && e.switchedFrom === "thr_dead_rollout"));

    // Verify pool onClose was restored in finally: killing idle shard process removes it from pool.shards
    const [warmShard] = [...poolRec.shards.values()];
    assert.equal(warmShard.state, CODEX_SHARD_STATES.READY);
    const pidToKill = warmShard.client.pid;
    process.kill(pidToKill, "SIGKILL");
    const deadline = Date.now() + 2000;
    while (poolRec.shards.size > 0 && Date.now() < deadline) await new Promise((r) => setTimeout(r, 25));
    assert.equal(poolRec.shards.size, 0, "restored pool onClose must remove crashed idle shard from pool.shards");
  });

  it("8. async run.inject awaits RPC ack & surfaces errors; missing creds fail closed; OAuth 401 evicts shard & emits re-login hint", async () => {
    // 8a. Fail-Closed missing credentials for codex-custom & codex-openai
    const credPool = makePool();
    const customMissEvents = [];
    const rCustomMiss = await runCodexTurn({
      cwd: testWs,
      prompt: "secret prompt",
      providerId: "codex-custom",
      providerLogin: false,
      apiKey: "",
      trusted: true,
      skipPreFlight: true,
      pool: credPool,
      emit: (e) => customMissEvents.push(e),
    });
    assert.equal(rCustomMiss.ok, false);
    assert.match(rCustomMiss.error, /CODEX_MISSING_CREDENTIALS/);
    assert.equal(credPool.shards.size, 0, "codex-custom missing creds must fail closed without acquiring shard");

    const rOpenAiMiss = await runCodexTurn({
      cwd: testWs,
      prompt: "secret prompt",
      providerId: "codex-openai",
      providerLogin: false,
      apiKey: "",
      trusted: true,
      skipPreFlight: true,
      pool: credPool,
    });
    assert.equal(rOpenAiMiss.ok, false);
    assert.match(rOpenAiMiss.error, /CODEX_MISSING_CREDENTIALS/);
    assert.equal(credPool.shards.size, 0, "codex-openai missing creds must fail closed without acquiring shard");

    // 8b. Async run.inject awaits RPC ack on success and surfaces errors on failure
    const steerPool = makePool();
    const steerEvents = [];
    const steerFailedItems = [];
    const runSteer = {
      id: "run_steer_1",
      aborted: false,
      ended: false,
      onSteerFailed: (item, err) => steerFailedItems.push({ item, err }),
    };
    const steerScript = mockServerScript(`
      let steerCalls = 0;
      async function onRpc(msg) {
        if (msg.method === "turn/steer") {
          steerCalls++;
          records.turnSteers.push(msg.params || {});
          if (steerCalls === 1) {
            send({ id: msg.id, result: { steered: true } });
          } else {
            send({ id: msg.id, error: { code: -32005, message: "steer rejected upstream" } });
          }
          return true;
        }
        return false;
      }
      async function onTurnStart() {
        await new Promise((r) => setTimeout(r, 260));
        return {};
      }
    `);

    const pSteer = runCodexTurn({
      cwd: testWs,
      prompt: "long turn for steer",
      model: "gpt-5.4",
      trusted: true,
      skipPreFlight: true,
      pool: steerPool,
      run: runSteer,
      emit: (e) => steerEvents.push(e),
      clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", steerScript] } },
    });
    const steerWaitEnd = Date.now() + 3000;
    while ((!steerEvents.some((e) => e.type === "turn_start") || typeof runSteer.inject !== "function") && Date.now() < steerWaitEnd) {
      await new Promise((r) => setTimeout(r, 15));
    }
    const s1 = await runSteer.inject({ message: "first guidance", cid: "cid-1" });
    const s2 = await runSteer.inject({ message: "second guidance", cid: "cid-2" });
    const resSteer = await pSteer;
    assert.equal(resSteer.ok, true, resSteer.error);
    assert.equal(s1.ok, true);
    assert.equal(s2.ok, false);
    assert.match(s2.error, /steer rejected upstream/);
    assert.ok(steerEvents.some((e) => e.type === "inject" && e.cid === "cid-1"));
    assert.ok(steerEvents.some((e) => e.type === "error" && e.kind === "steer_failed" && e.cid === "cid-2"));
    assert.equal(steerFailedItems.length, 1);

    // 8c. OAuth 401 / refresh_token_invalidated automatically evicts OAuth shard & emits re-login hint
    const oauthPool = makePool();
    const oauthEvents = [];
    const oauth401Script = mockServerScript(`
      async function onTurnStart({ tid }) {
        send({
          method: "error",
          params: {
            threadId: tid,
            willRetry: false,
            error: {
              message: "401 Unauthorized: refresh_token_invalidated",
              codexErrorInfo: { type: "unauthorized", status: 401, code: "refresh_token_invalidated" },
            },
          },
        });
        return { skipComplete: true };
      }
    `);
    const resOauth = await runCodexTurn({
      cwd: testWs,
      prompt: "oauth expired check",
      providerId: "codex-chatgpt",
      providerLogin: true,
      model: "gpt-5.4",
      trusted: true,
      skipPreFlight: true,
      pool: oauthPool,
      emit: (e) => oauthEvents.push(e),
      clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", oauth401Script] } },
    });
    assert.equal(resOauth.ok, false);
    assert.equal(oauthPool.shards.size, 0, "OAuth 401 must evict the OAuth shard from pool");
    assert.ok(oauthEvents.some((e) => e.type === "auth_required" && e.requiresRelogin === true));
    assert.ok(oauthEvents.some((e) => e.type === "error" && e.code === "CODEX_AUTH_EXPIRED" && e.requiresRelogin === true));
  });

  it("9. downgrades unsupported reasoning effort, wires Plan Mode developer_instructions + mode:'default' exit reset, and tracks/cascades subagents", async () => {
    // 9a. Direct buildCollaborationModeParams check
    const planCollab = buildCollaborationModeParams({ planMode: true, model: "gpt-5.4", reasoningEffort: "high", developerInstructions: "Android rules" });
    assert.equal(planCollab.mode, "plan");
    assert.equal(planCollab.settings.developer_instructions, "Android rules");
    const defaultCollab = buildCollaborationModeParams({ planMode: false, model: "gpt-5.4", developerInstructions: "Android rules" });
    assert.equal(defaultCollab.mode, "default");
    assert.equal(defaultCollab.settings.developer_instructions, "Android rules");

    // 9b. Register official model with max supported effort "high" so "ultra" downgrades to "high"
    recordOfficialCodexModels([{
      id: "gpt-5.4-capped",
      effort: { supported_levels: ["low", "medium", "high"], default_level: "medium" },
    }]);

    const pool = makePool();
    const planExitScript = mockServerScript(`
      async function onTurnStart({ tid }) {
        send({ method: "turn/plan/updated", params: { threadId: tid, explanation: "Inspect first", plan: [{ step: "Read files", status: "completed" }] } });
        send({ method: "item/plan/delta", params: { threadId: tid, delta: "## Plan\\n1. Read files" } });
        return {};
      }
    `);

    // Turn 1: enter Plan Mode with effort="ultra" (downgrades -> "high")
    const rPlan = await runCodexTurn({
      cwd: testWs,
      prompt: "plan a feature",
      model: "gpt-5.4-capped",
      effort: "ultra",
      planMode: true,
      permMode: "plan",
      trusted: true,
      skipPreFlight: true,
      pool,
      clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", planExitScript] } },
    });
    assert.equal(rPlan.ok, true, rPlan.error);
    const planTurnParams = JSON.parse(rPlan.resultText).records.turnStarts[0];
    assert.equal(planTurnParams.effort, "high", "resolveCodexReasoningEffort must downgrade unsupported 'ultra' -> 'high'");
    assert.equal(planTurnParams.collaborationMode.mode, "plan");
    assert.equal(planTurnParams.collaborationMode.settings.model, "gpt-5.4-capped");
    assert.equal(planTurnParams.collaborationMode.settings.developer_instructions, null, "Stage 3A [13]: collaborationMode must leave developer_instructions null so upstream fills native Plan instructions");
    assert.equal(rPlan.planState.active, true);
    assert.equal(rPlan.planState.steps.length, 1);
    assert.match(rPlan.planState.markdown, /Read files/);

    // Turn 2 on same warm thread: exit Plan Mode -> MUST send explicit mode: "default"
    const rExit = await runCodexTurn({
      cwd: testWs,
      prompt: "now execute",
      sessionId: rPlan.sessionId,
      model: "gpt-5.4-capped",
      effort: "high",
      planMode: false,
      permMode: "default",
      trusted: true,
      skipPreFlight: true,
      pool,
      clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", planExitScript] } },
    });
    assert.equal(rExit.ok, true, rExit.error);
    const exitTurnParams = JSON.parse(rExit.resultText).records.turnStarts[1];
    assert.equal(exitTurnParams.collaborationMode.mode, "default", "exiting Plan Mode MUST explicitly send mode: 'default'");
    assert.equal(exitTurnParams.collaborationMode.settings.model, "gpt-5.4-capped");
    assert.equal(exitTurnParams.collaborationMode.settings.developer_instructions, null);

    // 9c. Subagent tracker wiring & leaf-before-parent stopSubtree cascade on interrupt
    const subPool = makePool();
    const runSub = { id: "run_sub_1", aborted: false, ended: false };
    const subEvents = [];
    const subScript = mockServerScript(`
      async function onTurnStart({ tid, turnId }) {
        send({ method: "turn/started", params: { threadId: "sub_child_1", turn: { id: "sub_turn_1" } } });
        send({
          method: "item/started",
          params: {
            threadId: tid,
            item: { id: "ca1", type: "collabAgentToolCall", tool: "worker", senderThreadId: tid, receiverThreadIds: ["sub_child_1"] },
          },
        });
        // Complete once parent interrupt arrives
        const check = setInterval(() => {
          if (records.turnInterrupts.some((x) => x.threadId === tid)) {
            clearInterval(check);
            send({ method: "item/agentMessage/delta", params: { threadId: tid, itemId: "m_sub", delta: JSON.stringify({ records }) } });
            send({ method: "turn/completed", params: { threadId: tid, turn: { id: turnId, status: "interrupted" } } });
          }
        }, 15);
        return { skipComplete: true };
      }
    `);

    const pSub = runCodexTurn({
      cwd: testWs,
      prompt: "spawn subagent then cancel",
      model: "gpt-5.4",
      trusted: true,
      skipPreFlight: true,
      pool: subPool,
      run: runSub,
      emit: (e) => subEvents.push(e),
      clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", subScript] } },
    });
    let resSub;
    try {
      const subWaitEnd = Date.now() + 3000;
      while (!subEvents.some((e) => e.type === "ag" && e.k === "spawn") && Date.now() < subWaitEnd) {
        await new Promise((r) => setTimeout(r, 15));
      }
      const sid = subEvents.find((e) => e.type === "init")?.sessionId;
      const liveIds = subPool.getLiveAgentIds(sid);
      assert.ok(liveIds.has("sub_child_1"), "pool.getLiveAgentIds must track live Codex subagents");
    } finally {
      runSub.aborted = true;
      runSub.cancelCodex?.();
      resSub = await pSub;
    }
    assert.equal(resSub.ok, false);
    assert.equal(resSub.interrupted, true);
    assert.ok(resSub.subagentConvIds.includes("sub_child_1"));
    const subData = JSON.parse(resSub.resultText);
    // Child sub_child_1 MUST be interrupted BEFORE parent thread!
    assert.equal(subData.records.turnInterrupts[0].threadId, "sub_child_1");
    assert.equal(subData.records.turnInterrupts[1].threadId, resSub.sessionId);
  });
});
