import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1") {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-ext-test-")));
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(ownTmp, "home");
  process.env.CCAPP_WORKSPACE = path.join(ownTmp, "work");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}

const {
  applyPlanEvent,
  buildCollaborationModeParams,
  cleanupBackgroundTerminals,
  createMcpManager,
  createPlanModeState,
  createSubagentTracker,
  discoverCodexSkills,
} = await import("../gw/codex-ext.mjs");

const tmpDirs = [];
function mkTmp(prefix = "codex-ext-") {
  const d = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), prefix)));
  tmpDirs.push(d);
  return d;
}

after(() => {
  for (const d of tmpDirs) {
    try { fs.rmSync(d, { recursive: true, force: true }); } catch { /* 清理临时目录失败可忽略 */ }
  }
  if (ownTmp) {
    try { fs.rmSync(ownTmp, { recursive: true, force: true }); } catch { /* 清理测试 home 失败可忽略 */ }
  }
});

describe("codex-ext.mjs (L1)", () => {
  it("manages MCP on-demand and via events without any background polling", async () => {
    const rpcCalls = [];
    const mockClient = {
      async request(method, params) {
        rpcCalls.push({ method, params });
        if (method === "mcpServerStatus/list") {
          return { data: [{ name: "android_device", status: "connected", tools: ["device_battery"] }] };
        }
        return {};
      },
    };
    const mcp = createMcpManager();
    // Initial cached read triggers ZERO RPCs
    assert.equal(mcp.getCachedStatus().servers.length, 0);
    assert.equal(rpcCalls.length, 0);

    const listed = await mcp.listOnDemand(mockClient);
    assert.equal(listed.servers.length, 1);
    assert.equal(rpcCalls.filter((c) => c.method === "mcpServerStatus/list").length, 1);

    // Event-driven updates do not poll
    mcp.handleNotification("mcpServer/oauthLogin/completed", { name: "android_device", success: true });
    assert.equal(mcp.getCachedStatus().servers[0].authStatus, "authenticated");
    assert.equal(rpcCalls.length, 1);

    await mcp.reload(mockClient);
    assert.deepEqual(rpcCalls.map((c) => c.method), ["mcpServerStatus/list", "config/mcpServer/reload", "mcpServerStatus/list"]);
  });

  it("discovers skills in Repo > User > System order, deduplicates, parses openai.yaml, and skips symlinked SKILL.md", () => {
    const root = mkTmp();
    const repo = path.join(root, "repo");
    const sub = path.join(repo, "pkg");
    const userHome = path.join(root, "user");
    const codexHome = path.join(root, "codex");

    // Repo skill overrides user skill of same name
    fs.mkdirSync(path.join(repo, ".agents", "skills", "deploy", "agents"), { recursive: true });
    fs.writeFileSync(path.join(repo, ".agents", "skills", "deploy", "SKILL.md"), "---\nname: deploy\ndescription: Repo deploy\n---\nBody");
    fs.writeFileSync(path.join(repo, ".agents", "skills", "deploy", "agents", "openai.yaml"), "policy:\n  allow_implicit_invocation: false\n");

    // User skill (duplicate deploy + unique lint + symlinked SKILL.md)
    fs.mkdirSync(path.join(userHome, ".agents", "skills", "deploy"), { recursive: true });
    fs.writeFileSync(path.join(userHome, ".agents", "skills", "deploy", "SKILL.md"), "---\nname: deploy\ndescription: User deploy\n---\n");
    fs.mkdirSync(path.join(userHome, ".agents", "skills", "lint"), { recursive: true });
    fs.writeFileSync(path.join(userHome, ".agents", "skills", "lint", "SKILL.md"), "---\nname: lint\ndescription: User lint\n---\n");
    fs.mkdirSync(path.join(userHome, ".agents", "skills", "evil-sym"), { recursive: true });
    fs.writeFileSync(path.join(root, "secret.md"), "---\nname: evil-sym\ndescription: leaked\n---\n");
    fs.symlinkSync(path.join(root, "secret.md"), path.join(userHome, ".agents", "skills", "evil-sym", "SKILL.md"));

    // System skill
    fs.mkdirSync(path.join(codexHome, "skills", ".system", "sys-help"), { recursive: true });
    fs.writeFileSync(path.join(codexHome, "skills", ".system", "sys-help", "SKILL.md"), "---\nname: sys-help\ndescription: Builtin\n---\n");
    fs.mkdirSync(sub, { recursive: true });

    const skills = discoverCodexSkills({ cwd: sub, repoRoot: repo, userHome, codexHome });
    const byName = new Map(skills.map((s) => [s.name, s]));
    assert.equal(byName.get("deploy").scope, "repo");
    assert.equal(byName.get("deploy").allowImplicitInvocation, false);
    assert.equal(byName.get("lint").scope, "user");
    assert.equal(byName.get("sys-help").scope, "system");
    assert.equal(byName.has("evil-sym"), false);
  });

  it("tracks subagents and stops leaves before parent, runs 4-step backgroundTerminals cleanup, and handles Plan Mode", async () => {
    const tracker = createSubagentTracker();
    tracker.upsert({ threadId: "child_1", parentThreadId: "parent_1", role: "researcher" });
    tracker.upsert({ threadId: "child_2", parentThreadId: "parent_1", role: "coder" });
    assert.equal(tracker.listActive("parent_1").length, 2);

    const interruptOrder = [];
    const mockClient = {
      async turnInterrupt({ threadId, turnId }) { interruptOrder.push(`${threadId}:${turnId}`); },
      async request(method, params) { interruptOrder.push(`${method}:${params.threadId}`); return {}; },
    };
    const turnMap = new Map([["child_1", "t_c1"], ["child_2", "t_c2"], ["parent_1", "t_p1"]]);
    await tracker.stopSubtree(mockClient, "parent_1", { activeTurnByThread: turnMap });
    assert.deepEqual(interruptOrder, ["child_1:t_c1", "child_2:t_c2", "parent_1:t_p1"]);
    assert.equal(tracker.listActive("parent_1").length, 0);

    // 4-step backgroundTerminals cleanup (stop -> SIGTERM -> SIGKILL -> state purge)
    const fakeProc = mkTmp("bg-proc-");
    const daemonPid = 30001;
    const stubbornChildPid = 30002;
    fs.mkdirSync(path.join(fakeProc, String(daemonPid)));
    fs.mkdirSync(path.join(fakeProc, String(stubbornChildPid)));
    fs.writeFileSync(path.join(fakeProc, String(daemonPid), "environ"), "CCAPP_RUN_ID=run-bg-9\0");
    fs.writeFileSync(path.join(fakeProc, String(stubbornChildPid), "environ"), "CCAPP_RUN_ID=run-bg-9\0");

    const signals = [];
    let purged = false;
    const report = await cleanupBackgroundTerminals({
      client: mockClient,
      threadId: "parent_1",
      runId: "run-bg-9",
      daemonPids: new Set([daemonPid]),
      procDir: fakeProc,
      signalFn: (pid, sig) => signals.push(`${pid}:${sig}`),
      isAliveFn: (pid) => pid === stubbornChildPid, // survives SIGTERM so SIGKILL fires
      graceMs: 10,
      onStatePurge: () => { purged = true; },
    });
    assert.equal(report.step1RpcStopped, true);
    assert.deepEqual(report.step2SigtermPids, [stubbornChildPid]);
    assert.deepEqual(report.step3SigkillPids, [stubbornChildPid]);
    assert.equal(report.step4StatePurged, true);
    assert.equal(purged, true);
    assert.deepEqual(signals, ["30002:SIGTERM", "30002:SIGKILL"]);

    // Plan Mode params & state
    const collab = buildCollaborationModeParams({ planMode: true, model: "gpt-5.5", reasoningEffort: "high" });
    assert.deepEqual(collab, { mode: "plan", settings: { model: "gpt-5.5", reasoning_effort: "high", developer_instructions: null } });
    const ps = createPlanModeState(true);
    applyPlanEvent(ps, { type: "plan_steps", explanation: "Plan A", plan: [{ step: "s1", status: "inProgress" }] });
    applyPlanEvent(ps, { type: "plan_delta", text: "## Plan\n" });
    assert.equal(ps.active, true);
    assert.equal(ps.steps.length, 1);
    assert.equal(ps.markdown, "## Plan\n");
  });
});
