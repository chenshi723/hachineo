// Peer Bridge Lean 4 Counterexample Hardening Regression Suite (CE-1 .. CE-14)
// Verifies every machine-checked counterexample in formal/PeerBridgeCore.lean against real production modules.
import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { spawn, spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

import { CFG } from "../gw/config.mjs";
import { bindEnginePorts, isEnginePortsBound } from "../gw/engine-port.mjs";
import { AGY_ENGINE_PORTS } from "../gw/engine-agy-adapter.mjs";
import { applyIngressDecision, decideIngress } from "../gw/access.mjs";
import {
  PEER_LIMITS,
  buildPeerPolicy,
  checkPeerRuntimeItemViolation,
  evaluatePeerToolCall,
  extractReadOnlyCommandPaths,
  isReadOnlyReviewCommand,
  verifyPeerCommandPaths,
} from "../gw/peer-bridge-policy.mjs";
import {
  _resetPeerAuthForTest,
  initPeerInbound,
  issueOutboundTicket,
  peerProofFor,
  signPeerRequest,
  signPeerResponse,
  verifyOutboundTicket,
  verifyPeerProof,
  verifyPeerRequest,
  verifyPeerResponse,
} from "../gw/peer-auth.mjs";
import {
  _resetPeerSessionsForTest,
  bindPeerConversationSession,
  createPeerConversation,
  getPeerConversation,
  releasePeerConversationTurn,
  reservePeerConversationTurn,
} from "../gw/peer-sessions.mjs";
import {
  _getPeerActiveCountForTest,
  _resetPeerBridgeForTest,
  routePeerBridge,
} from "../gw/peer-bridge.mjs";
import {
  _resetPeerAdminForTest,
  abortOutboundPeerTasksForRun,
  dispatchPeerExchange,
  trackOutboundPeerTask,
} from "../gw/peer-admin.mjs";
import { hasAnyPriorRunProc } from "../gw/leftover.mjs";
import { createTurnHandlers } from "../gw/acp-turn-handlers.mjs";
import { decideCommandApproval } from "../gw/codex-approval-command.mjs";
import { runCodexTurn } from "../gw/codex-turn.mjs";
import { QUEUE, bindQueueRunPort, endRun } from "../gw/queue.mjs";
import { RUNS } from "../gw/runs.mjs";
import { detectAiTurnLineage } from "../../android/assets/bin/cc-peer.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "../..");
const CLI_SCRIPT = path.join(REPO, "android/assets/bin/cc-peer.mjs");
const PORT = process.env.CCAPP_PORT || "9893";
const HOST = `127.0.0.1:${PORT}`;
const SLEEP = ["/system/bin/sleep", "/bin/sleep", "/usr/bin/sleep"].find((p) => fs.existsSync(p));

function scrubbedNodeEnv(extra = {}) {
  // Retain only process.env keys needed by the host runtime/W^X loader; strip ALL AI-turn & Peer markers.
  const out = { ...process.env };
  for (const k of ["CCAPP_RUN_ID", "CCAPP_RUN", "CCAPP_PEER_OUTBOUND_TICKET", "CCAPP_PEER_OUTBOUND_CAP", "HACHINEO_PEER_DEPTH", "CCAPP_GW_PORT", "CCAPP_TOKEN_FILE"]) {
    delete out[k];
  }
  return { ...out, ...extra };
}

function tmpDir(prefix = "peer-ce-") {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

function rmDir(dir) {
  try { fs.rmSync(dir, { recursive: true, force: true }); }
  catch { /* 清理测试临时目录失败可忽略 */ }
}

function freshPeerState(t) {
  const dir = tmpDir("hachineo-ce-");
  const prevCfg = process.env.CCAPP_PEER_CONFIG;
  const prevSess = process.env.CCAPP_PEER_SESSIONS_FILE;
  process.env.CCAPP_PEER_CONFIG = path.join(dir, "ccapp-peer-bridge.json");
  process.env.CCAPP_PEER_SESSIONS_FILE = path.join(dir, "ccapp-peer-sessions.json");
  _resetPeerAuthForTest();
  _resetPeerSessionsForTest();
  _resetPeerBridgeForTest();
  _resetPeerAdminForTest();
  t.after(() => {
    if (prevCfg === undefined) delete process.env.CCAPP_PEER_CONFIG;
    else process.env.CCAPP_PEER_CONFIG = prevCfg;
    if (prevSess === undefined) delete process.env.CCAPP_PEER_SESSIONS_FILE;
    else process.env.CCAPP_PEER_SESSIONS_FILE = prevSess;
    _resetPeerAuthForTest();
    _resetPeerSessionsForTest();
    _resetPeerBridgeForTest();
    _resetPeerAdminForTest();
    for (const r of [...RUNS.values()]) endRun(r, { aborted: true });
    QUEUE.length = 0;
    bindQueueRunPort(null);
    rmDir(dir);
  });
  return dir;
}

function makeFakeProcDir(t, entries) {
  const dir = tmpDir("fake-proc-ce-");
  t.after(() => rmDir(dir));
  const myUid = process.getuid?.() ?? 0;
  for (const e of entries) {
    const pdir = path.join(dir, String(e.pid));
    fs.mkdirSync(pdir, { recursive: true });
    if (!e.omitStat) {
      const fields = new Array(22).fill("0");
      fields[0] = "S";
      fields[1] = String(e.ppid ?? 1);
      fields[2] = String(e.pgid ?? e.pid);
      fields[19] = String(e.start ?? 500);
      fs.writeFileSync(path.join(pdir, "stat"), `${e.pid} (${e.comm || "sh"}) ${fields.join(" ")}\n`);
    }
    if (!e.omitStatus) {
      const uid = e.uid ?? myUid;
      fs.writeFileSync(path.join(pdir, "status"), `Name:\t${e.comm || "sh"}\nUid:\t${uid}\t${uid}\t${uid}\t${uid}\n`);
    }
    if (e.cmdline !== undefined) {
      const buf = Array.isArray(e.cmdline) ? e.cmdline.join("\0") + "\0" : String(e.cmdline);
      fs.writeFileSync(path.join(pdir, "cmdline"), buf);
    }
    if (!e.omitEnviron) {
      const envBuf = Object.entries(e.env || {}).map(([k, v]) => `${k}=${v}`).join("\0") + "\0";
      fs.writeFileSync(path.join(pdir, "environ"), envBuf);
      if (e.unreadableEnviron) {
        fs.chmodSync(path.join(pdir, "environ"), 0o000);
        t.after(() => { try { fs.chmodSync(path.join(pdir, "environ"), 0o600); } catch { /* 恢复权限忽略 */ } });
      }
    }
  }
  return dir;
}

// ── CE-1 .. CE-5: Command / Flag / Path Allowlist Security ───────────────────

test("CE-1..CE-5: strict char-level short-flag & long-flag allowlists block all 5 red-team bypasses while preserving valid read-only commands", async (t) => {
  const projRoot = tmpDir("peer-ce15-proj-");
  const outsideDir = tmpDir("peer-ce15-out-");
  t.after(() => { rmDir(projRoot); rmDir(outsideDir); });

  const okFile = path.join(projRoot, "ok.js");
  const outFile = path.join(outsideDir, "secret.txt");
  const escapeLink = path.join(projRoot, "escape_link");
  fs.writeFileSync(okFile, "export const x = 1;\n");
  fs.writeFileSync(outFile, "TOP_SECRET\n");
  fs.symlinkSync(outFile, escapeLink);

  const revPolicy = buildPeerPolicy({ mode: "review", projectRoot: projRoot, allowReadOnly: true });

  // All 5 CE attacks + bundled/glued variants must be rejected everywhere
  const attacks = [
    ["CE-1 glued git grep -Osh", "git grep -Osh pattern"],
    ["CE-1 bundled git grep -nOsh", "git grep -nOsh pattern"],
    ["CE-1 git grep --open-files-in-pager", "git grep --open-files-in-pager=sh pattern"],
    ["CE-1 git grep --ext-grep", "git grep --ext-grep pattern"],
    ["CE-1 git grep --no-index", "git grep --no-index pattern ."],
    ["CE-1 git -c pager", "git -c core.pager=sh grep pattern"],
    ["CE-2 bundled rg -nL", "rg -nL SECRET ."],
    ["CE-2 rg --follow", "rg --follow SECRET ."],
    ["CE-2 rg --pre", "rg --pre sh SECRET ."],
    ["CE-2 rg --search-zip", "rg --search-zip SECRET ."],
    ["CE-2 rg -z", "rg -z SECRET ."],
    ["CE-3 grep -R", "grep -R SECRET ."],
    ["CE-3 bundled grep -nR", "grep -nR SECRET ."],
    ["CE-3 grep --dereference-recursive", "grep --dereference-recursive SECRET ."],
    ["CE-4 glued grep -eSECRET", "grep -eSECRET escape_link"],
    ["CE-4 glued rg -eSECRET", "rg -eSECRET escape_link"],
    ["CE-4 glued git grep -eSECRET", "git grep -eSECRET escape_link"],
    ["CE-5 glued grep -f/etc/hosts", "grep -f/etc/hosts pat ."],
    ["CE-5 glued rg -f/etc/hosts", "rg -f/etc/hosts pat ."],
    ["CE-5 bundled ls -lL", "ls -lL ."],
    ["CE-5 bundled ls -aH", "ls -aH ."],
    ["CE-5 bundled tail -qf", "tail -qf ok.js"],
    ["CE-5 bundled stat -L", "stat -L ok.js"],
    ["CE-5 bundled file -bL", "file -bL ok.js"],
  ];

  for (const [label, cmd] of attacks) {
    assert.equal(isReadOnlyReviewCommand(cmd, projRoot), false, `${label}: isReadOnlyReviewCommand must reject`);
    assert.equal(evaluatePeerToolCall(revPolicy, { kind: "command", toolName: "Bash", command: cmd, projectRoot: projRoot }).allow, false, `${label}: evaluatePeerToolCall must reject`);
    assert.equal(verifyPeerCommandPaths(cmd, projRoot, projRoot), false, `${label}: verifyPeerCommandPaths must reject`);
    const codexDec = await decideCommandApproval({
      params: { command: cmd, cwd: projRoot },
      cwd: projRoot, addDirs: [], forbiddenRoots: [],
      isNonInteractive: true, isDontAsk: false,
      targetsPrivateCreds: () => false, peerPolicy: revPolicy,
    });
    assert.equal(codexDec.response.decision, "decline", `${label}: Codex decideCommandApproval must decline`);
  }

  // CE-4 defense-in-depth: extractReadOnlyCommandPaths never drops target file on glued -e<pat>
  assert.deepEqual(extractReadOnlyCommandPaths("grep -eSECRET escape_link"), ["escape_link"]);
  assert.deepEqual(extractReadOnlyCommandPaths("grep -e SECRET escape_link"), ["escape_link"]);
  assert.equal(isReadOnlyReviewCommand("grep -e SECRET escape_link", projRoot), true);
  assert.equal(verifyPeerCommandPaths("grep -e SECRET escape_link", projRoot, projRoot), false, "symlink escape must fail realpath check");
  assert.equal(verifyPeerCommandPaths("git grep -n SECRET escape_link", projRoot, projRoot), false, "git grep symlink escape must fail realpath check");

  // Legitimate read-only commands still pass cleanly
  const legit = [
    "git status",
    "git status -sb",
    "git diff --cached",
    "git log -n 5 --oneline",
    "git show --stat HEAD",
    "git rev-parse --show-toplevel",
    "git grep -n export ok.js",
    "git grep -ni -e export -- ok.js",
    "git branch --list",
    "rg -n export ok.js",
    "rg -nS -e export ok.js",
    "rg --files .",
    "grep -rn export ok.js",
    "grep -e export ok.js",
    "ls -la .",
    "cat ok.js",
    "head -n 20 ok.js",
    "tail -n 20 ok.js",
    "wc -l ok.js",
    "find . -maxdepth 2 -name *.js",
  ];
  for (const cmd of legit) {
    assert.equal(isReadOnlyReviewCommand(cmd, projRoot), true, `legit command must pass: ${cmd}`);
    assert.equal(verifyPeerCommandPaths(cmd, projRoot, projRoot), true, `legit command paths must verify: ${cmd}`);
  }
});

// ── CE-6: Unified Cross-Engine Review Runtime Monitor (AGY & Codex) ──────────

test("CE-6: unified runtime monitor aborts ungated non-read-only built-ins in review mode on BOTH AGY and Codex", async (t) => {
  const projRoot = tmpDir("peer-ce6-");
  t.after(() => rmDir(projRoot));
  fs.writeFileSync(path.join(projRoot, "ok.js"), "export const a = 1;\n");
  const revPolicy = buildPeerPolicy({ mode: "review", projectRoot: projRoot, allowReadOnly: true });

  // 1) AGY createTurnHandlers in review mode blocks webSearch, imageView, collabAgent, write_file, edit_file, apply_patch, MCP
  for (const [label, update] of [
    ["webSearch", { sessionUpdate: "tool_call", toolCallId: "t1", name: "webSearch", rawInput: { query: "secrets" } }],
    ["search_web", { sessionUpdate: "tool_call", toolCallId: "t2", title: "search_web", kind: "search", rawInput: { query: "secrets" } }],
    ["WebFetch", { sessionUpdate: "tool_call", toolCallId: "t3", name: "WebFetch", kind: "fetch", rawInput: { url: "https://example.com" } }],
    ["imageView", { sessionUpdate: "tool_call", toolCallId: "t4", name: "imageView", rawInput: { path: "/etc/passwd" } }],
    ["collabAgent", { sessionUpdate: "tool_call", toolCallId: "t5", name: "collabAgent", rawInput: {} }],
    ["write_file", { sessionUpdate: "tool_call", toolCallId: "t6", name: "write_file", kind: "write", rawInput: { TargetFile: path.join(projRoot, "ok.js"), Content: "pwn" } }],
    ["apply_patch", { sessionUpdate: "tool_call", toolCallId: "t7", name: "apply_patch", rawInput: {} }],
    ["mcp_tool", { sessionUpdate: "tool_call", toolCallId: "t8", name: "mcp__droidhand__dh_act", rawInput: {} }],
  ]) {
    let cancelled = 0;
    const ctx = {
      state: { lastRpcAt: 0, promptSent: true, tools: new Map(), segments: [] },
      run: { peer: { mode: "review", policy: revPolicy }, cancelAcp: () => { cancelled += 1; } },
      disallowedTools: [],
      pendingPermCount: 0,
      emit: () => {},
      bgCtrl: { collectSubagentConvs: () => {} },
    };
    const h = createTurnHandlers(ctx);
    h.onNotification("session/update", { update });
    assert.equal(ctx.run.peerToolViolation, true, `AGY review monitor must flag violation for ${label}`);
    assert.equal(cancelled, 1, `AGY review monitor must abort turn for ${label}`);
  }

  // AGY review mode still permits read_file with human title + subsequent partial tool_call_update
  {
    let cancelled = 0;
    const ctx = {
      state: { lastRpcAt: 0, promptSent: true, tools: new Map(), segments: [] },
      run: { peer: { mode: "review", policy: revPolicy }, cancelAcp: () => { cancelled += 1; } },
      disallowedTools: [],
      pendingPermCount: 0,
      emit: () => {},
      bgCtrl: { collectSubagentConvs: () => {} },
    };
    const h = createTurnHandlers(ctx);
    h.onNotification("session/update", {
      update: { sessionUpdate: "tool_call", toolCallId: "ro-1", title: "Read ok.js", kind: "read", rawInput: { TargetFile: path.join(projRoot, "ok.js") } },
    });
    h.onNotification("session/update", {
      update: { sessionUpdate: "tool_call_update", toolCallId: "ro-1", status: "completed", content: "export const a = 1;" },
    });
    assert.equal(ctx.run.peerToolViolation, undefined, "legitimate AGY review read_file must not false-positive");
    assert.equal(cancelled, 0);
  }

  // 2) Real Codex runCodexTurn in review mode aborts immediately on webSearch / imageView / collabAgentToolCall / fileChange / mcpToolCall
  for (const badType of ["webSearch", "imageView", "collabAgentToolCall", "fileChange", "mcpToolCall"]) {
    let handlers = null;
    let releasedForceClose = false;
    const fakeClient = {
      pid: 0,
      closed: false,
      isAlive: () => true,
      getHandlers: () => handlers,
      setHandlers: (h) => { handlers = h; },
      threadStart: async () => ({ thread: { id: "thr-ce6-" + badType }, approvalPolicy: "untrusted", approvalsReviewer: "user", sandbox: "danger-full-access", cwd: projRoot }),
      turnStart: async () => {
        setImmediate(() => {
          handlers?.onNotification?.("turn/started", { threadId: "thr-ce6-" + badType, turn: { id: "turn-1" } });
          handlers?.onNotification?.("item/started", { item: { id: "it-1", type: badType } });
        });
        return { turn: { id: "turn-1" } };
      },
      turnInterrupt: async () => ({}),
      request: async () => ({}),
    };
    const fakeShard = {
      key: "k-ce6",
      epoch: 1,
      dirs: { codexHome: projRoot, codexSqliteHome: projRoot },
      client: fakeClient,
      loadedThreads: new Map(),
      pendingApprovalCount: 0,
    };
    const fakePool = {
      shards: new Map([["k-ce6", fakeShard]]),
      sessions: new Map(),
      acquireShard: async () => fakeShard,
      bindSession: () => {},
      killRunChildren: () => {},
      releaseShard: (_s, opts) => { releasedForceClose = Boolean(opts?.forceClose); },
    };
    const run = { id: "run-ce6-" + badType, unattended: true, peer: { mode: "review", policy: revPolicy } };
    const res = await runCodexTurn({
      cwd: projRoot, prompt: "review code", run, pool: fakePool, skipPreFlight: true,
      clientOptions: {},
    });
    assert.equal(res.ok, false, `Codex review turn must fail on ${badType}`);
    assert.equal(run.peerToolViolation, true, `Codex review turn must set peerToolViolation on ${badType}`);
    assert.equal(releasedForceClose, true, `Codex review violation must forceClose shard on ${badType}`);
    assert.match(String(res.error || ""), /peer_tool_violation/);
  }

  // Pure helper also verifies chat denies commandExecution while review allows read-only commandExecution
  assert.ok(checkPeerRuntimeItemViolation("codex", { mode: "chat" }, { type: "commandExecution", command: "git status" }));
  assert.equal(checkPeerRuntimeItemViolation("codex", { mode: "review", policy: revPolicy }, { type: "commandExecution", command: "git status" }, "started"), null);
  assert.equal(checkPeerRuntimeItemViolation("codex", { mode: "review", policy: revPolicy }, { type: "commandExecution", command: "git status", status: "completed" }, "completed"), null);
  assert.ok(checkPeerRuntimeItemViolation("codex", { mode: "review", policy: revPolicy }, { type: "commandExecution", command: "rm -rf /", status: "completed" }, "completed"));
});

// ── CE-7: cc-peer.mjs AI-Turn Lineage Check Immune to env -i ────────────────

test("CE-7: cc-peer AI-turn lineage check blocks admin commands after env -i via /proc walk while keeping normal user shell working", (t) => {
  const runActiveDir = tmpDir("peer-ce7-ra-");
  t.after(() => rmDir(runActiveDir));
  const activeRunFile = path.join(runActiveDir, ".run-active");
  const missingRunFile = path.join(runActiveDir, ".run-active-none");
  fs.writeFileSync(activeRunFile, JSON.stringify({ runId: "r-live" }));

  // 1) Normal user shell (bash -> node, no AI markers) -> allowed
  const cleanProc = makeFakeProcDir(t, [
    { pid: 100, ppid: 1, comm: "bash", cmdline: ["/bin/bash"], env: { PATH: "/usr/bin" } },
    { pid: 200, ppid: 100, comm: "node", cmdline: ["node", "test.mjs"], env: { PATH: "/usr/bin" } },
  ]);
  const cleanRes = detectAiTurnLineage({ env: {}, startPid: 200, procDir: cleanProc, runActivePath: missingRunFile });
  assert.equal(cleanRes.inAiTurn, false);
  assert.equal(cleanRes.peerDepth, 0);

  // 2) HachiNeo built-in terminal (nodump gateway [ENOENT] -> ptyhost -> bash) -> allowed even while a turn is active elsewhere
  const termProc = makeFakeProcDir(t, [
    { pid: 300, ppid: 99999, comm: "libccptyhost.so", cmdline: ["/app/lib/libccptyhost.so", "24", "80", "/bin/bash"], env: { CCAPP_TERMINAL: "1" } },
    { pid: 301, ppid: 300, comm: "bash", cmdline: ["/bin/bash"], env: { CCAPP_TERMINAL: "1" } },
  ]);
  const termRes = detectAiTurnLineage({ env: {}, startPid: 301, procDir: termProc, runActivePath: activeRunFile });
  assert.equal(termRes.inAiTurn, false);

  // 3) env -i child under agy / codex / claude ancestor -> blocked!
  for (const bin of ["/opt/agy/agy", "/opt/codex/codex", "/opt/claude/claude"]) {
    const aiCmdProc = makeFakeProcDir(t, [
      { pid: 400, ppid: 1, comm: path.basename(bin), cmdline: [bin, "acp"], env: {} },
      { pid: 401, ppid: 400, comm: "sh", cmdline: ["/bin/sh", "-c", "env -i cc-peer rotate"], env: {} },
    ]);
    const r = detectAiTurnLineage({ env: {}, startPid: 401, procDir: aiCmdProc, runActivePath: missingRunFile });
    assert.equal(r.inAiTurn, true, `must detect ${bin} ancestor after env -i`);
  }

  // 4) env -i child under ancestor holding CCAPP_RUN_ID / CCAPP_RUN=1 / CCAPP_PEER_OUTBOUND_TICKET / HACHINEO_PEER_DEPTH=1
  const aiEnvProc = makeFakeProcDir(t, [
    { pid: 500, ppid: 1, comm: "worker", cmdline: ["node", "worker.mjs"], env: { CCAPP_RUN_ID: "r-99", HACHINEO_PEER_DEPTH: "1" } },
    { pid: 501, ppid: 500, comm: "sh", cmdline: ["/bin/sh"], env: {} },
  ]);
  const rEnv = detectAiTurnLineage({ env: {}, startPid: 501, procDir: aiEnvProc, runActivePath: missingRunFile });
  assert.equal(rEnv.inAiTurn, true);
  assert.equal(rEnv.peerDepth, 1);

  // 5) Unreadable /proc/<anc>/environ while gateway run is active -> fail closed!
  const unreadableProc = makeFakeProcDir(t, [
    { pid: 600, ppid: 1, comm: "sh", cmdline: ["/bin/sh"], env: {}, unreadableEnviron: true },
  ]);
  const rUnread = detectAiTurnLineage({ env: {}, startPid: 600, procDir: unreadableProc, runActivePath: activeRunFile });
  assert.equal(rUnread.inAiTurn, true);

  // 6) Detached orphan (ppid=1) while gateway run is active -> fail closed!
  const rOrphan = detectAiTurnLineage({ env: {}, startPid: 1, procDir: cleanProc, runActivePath: activeRunFile });
  assert.equal(rOrphan.inAiTurn, true);

  // 7) Real subprocess test: parent process carries CCAPP_RUN_ID, spawns cc-peer with ALL AI env vars scrubbed (equivalent to env -i)
  const parentScript = `
    import { spawnSync } from "node:child_process";
    const env = JSON.parse(process.argv[1]);
    const r = spawnSync(process.execPath, [process.argv[2], process.argv[3]], { encoding: "utf8", env });
    process.stderr.write(r.stderr || "");
    process.exit(r.status ?? 1);
  `;
  const childScrubbedEnv = JSON.stringify(scrubbedNodeEnv());
  for (const adminCmd of ["init", "rotate", "disable", "enable", "pair", "unpair", "status"]) {
    const res = spawnSync(process.execPath, ["--input-type=module", "-e", parentScript, childScrubbedEnv, CLI_SCRIPT, adminCmd], {
      encoding: "utf8",
      env: scrubbedNodeEnv({ CCAPP_RUN_ID: "ce7-real-ai-run", CCAPP_RUN: "1" }),
    });
    assert.equal(res.status, 4, `scrubbed-env cc-peer ${adminCmd} must exit 4, got ${res.status} stderr=${res.stderr}`);
    assert.match(res.stderr, /admin_forbidden_in_ai_turn/);
  }
});

// ── CE-8: leftover.mjs Ticket-Holder Detection ───────────────────────────────

test("CE-8: hasAnyPriorRunProc detects ticket-holding children with unset CCAPP_RUN_ID or warm daemon originRunId while excluding warm daemon itself", async (t) => {
  const selfPid = 1000;
  const activeOrigins = new Map([["42", "100"]]);

  // 1) Only protected warm daemon itself (pid=2000, ppid=selfPid, start=100, rid=42, has ticket) -> false
  const daemonOnlyProc = makeFakeProcDir(t, [
    { pid: 2000, ppid: selfPid, start: 100, comm: "codex", env: { CCAPP_RUN_ID: "42", CCAPP_PEER_OUTBOUND_TICKET: "hpt_" + "a".repeat(32) } },
  ]);
  assert.equal(hasAnyPriorRunProc(activeOrigins, { procDir: daemonOnlyProc, selfPid, selfPpid: 1 }), false);

  // 2) Detached child inheriting warm daemon originRunId=42 with start=150 > 100 -> true (CE-8b)
  const warmChildProc = makeFakeProcDir(t, [
    { pid: 2000, ppid: selfPid, start: 100, comm: "codex", env: { CCAPP_RUN_ID: "42", CCAPP_PEER_OUTBOUND_TICKET: "hpt_" + "a".repeat(32) } },
    { pid: 2001, ppid: 1, start: 150, comm: "sh", env: { CCAPP_RUN_ID: "42", CCAPP_PEER_OUTBOUND_TICKET: "hpt_" + "a".repeat(32) } },
  ]);
  assert.equal(hasAnyPriorRunProc(activeOrigins, { procDir: warmChildProc, selfPid, selfPpid: 1, daemonPids: [2000] }), true);

  // 3) Scrubbed child with NO CCAPP_RUN_ID holding CCAPP_PEER_OUTBOUND_TICKET -> true (CE-8a)
  const scrubbedProc = makeFakeProcDir(t, [
    { pid: 2002, ppid: 1, start: 150, comm: "sh", env: { CCAPP_PEER_OUTBOUND_TICKET: "hpt_" + "b".repeat(32) } },
  ]);
  assert.equal(hasAnyPriorRunProc(activeOrigins, { procDir: scrubbedProc, selfPid, selfPpid: 1 }), true);

  // 4) Real live OS process test with scrubbed CCAPP_RUN_ID + live ticket
  if (SLEEP) {
    const child = spawn(SLEEP, ["30"], {
      env: { PATH: process.env.PATH || "/usr/bin:/bin", CCAPP_PEER_OUTBOUND_TICKET: "hpt_" + "c".repeat(32) },
      detached: true,
      stdio: "ignore",
    });
    child.unref();
    t.after(() => { try { process.kill(child.pid, "SIGKILL"); } catch { /* 子进程可能已退出 */ } });
    await new Promise((r) => setTimeout(r, 60));
    assert.equal(hasAnyPriorRunProc(new Map()), true, "real /proc scan must detect live scrubbed ticket-holder");
    try { process.kill(child.pid, "SIGKILL"); } catch { /* 清理测试子进程 */ }
  }
});

// ── CE-9: peer-admin.mjs Single Verified Socket ──────────────────────────────

test("CE-9: peer-admin dispatchPeerExchange pins /api/peer/proof and signed POST to one TCP socket and blocks port-squatter reconnect", async (t) => {
  freshPeerState(t);
  const init = await initPeerInbound();
  assert.equal(init.ok, true);

  let forceCloseOnProof = false;
  let postHits = 0;
  const seenSockets = new Set();

  const srv = http.createServer(async (req, res) => {
    seenSockets.add(req.socket);
    const u = new URL(req.url || "/", `http://${HOST}`);
    if (u.pathname === "/api/peer/proof") {
      const nonce = u.searchParams.get("nonce") || "";
      const pr = peerProofFor(nonce, "127.0.0.1");
      const body = Buffer.from(JSON.stringify(pr.data), "utf8");
      res.writeHead(200, {
        "content-type": "application/json",
        "content-length": String(body.length),
        connection: forceCloseOnProof ? "close" : "keep-alive",
      });
      res.end(body);
      return;
    }
    if (u.pathname === "/api/peer/health") {
      postHits += 1;
      const dec = decideIngress(req);
      if (dec.action === "respond") { applyIngressDecision(req, res, dec); return; }
      applyIngressDecision(req, res, dec);
      await routePeerBridge(req, res, u, u.pathname);
      return;
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((r) => srv.listen(0, "127.0.0.1", r));
  t.after(() => new Promise((r) => srv.close(r)));
  const port = srv.address().port;

  const peer = { alias: "hachineo", engine: "agy", host: "127.0.0.1", port, secret: init.secret };

  // Case A: Normal keep-alive -> both proof and signed request share the EXACT same TCP socket
  forceCloseOnProof = false;
  seenSockets.clear();
  postHits = 0;
  const okRes = await dispatchPeerExchange({
    peer, selfAlias: "codnexture", method: "GET", pathAndQuery: "/api/peer/health", hostHeader: HOST,
  });
  assert.equal(okRes.ok, true, `dispatchPeerExchange failed: ${JSON.stringify(okRes)}`);
  assert.equal(okRes.status, 200);
  assert.equal(seenSockets.size, 1, "proof and business request must reuse the exact single verified socket");
  assert.equal(postHits, 1);

  // Case B: Peer closes socket after /api/peer/proof (simulating restart / port squatter window) -> MUST refuse reconnect!
  forceCloseOnProof = true;
  seenSockets.clear();
  postHits = 0;
  const badRes = await dispatchPeerExchange({
    peer, selfAlias: "codnexture", method: "GET", pathAndQuery: "/api/peer/health", hostHeader: HOST,
  });
  assert.equal(badRes.ok, false);
  assert.match(String(badRes.error || ""), /peer_socket_reconnect_forbidden|peer_socket_mismatch/);
  assert.equal(postHits, 0, "business request must NEVER be sent on a second unverified socket");
});

// ── CE-10: MANUAL_OUTBOUND_TICKETS Unexpired Protection ──────────────────────

test("CE-10: issueOutboundTicket prunes expired tickets first and rejects with capacity error instead of evicting unexpired tickets", (t) => {
  freshPeerState(t);
  const t0 = 1_000_000;
  const issued = [];
  // Issue 1 short-lived ticket + 127 long-lived tickets (= 128 cap)
  issued.push(issueOutboundTicket({ runId: "r-0", ttlMs: 5_000, now: t0 }));
  for (let i = 1; i < 128; i++) {
    issued.push(issueOutboundTicket({ runId: `r-${i}`, ttlMs: 600_000, now: t0 }));
  }
  assert.equal(issued.length, 128);

  // While all 128 are still unexpired (t = t0 + 1000), a 129th must throw capacity error & preserve ALL 128!
  assert.throws(
    () => issueOutboundTicket({ runId: "r-overflow", ttlMs: 600_000, now: t0 + 1_000 }),
    (err) => err?.code === "peer_ticket_capacity_full" && err?.status === 429,
  );
  for (let i = 0; i < 128; i++) {
    assert.ok(verifyOutboundTicket(issued[i], { now: t0 + 1_000 }), `unexpired ticket #${i} must NOT be evicted`);
  }

  // Once r-0 expires (t = t0 + 10_000), pruning removes ONLY r-0 and allows issuing a replacement while keeping r-1..r-127
  const fresh = issueOutboundTicket({ runId: "r-fresh", ttlMs: 600_000, now: t0 + 10_000 });
  assert.ok(fresh.startsWith("hpt_"));
  assert.equal(verifyOutboundTicket(issued[0], { now: t0 + 10_000 }), null);
  assert.ok(verifyOutboundTicket(issued[1], { now: t0 + 10_000 }));
  assert.ok(verifyOutboundTicket(fresh, { now: t0 + 10_000 }));
});

// ── CE-11: Parent Abort Propagates Remote Peer Task Abort ────────────────────

test("CE-11: aborting parent turns propagates /api/peer/abort to free maxConcurrent slots, and cc-peer aborts on SIGTERM", async (t) => {
  freshPeerState(t);
  if (!isEnginePortsBound()) bindEnginePorts(AGY_ENGINE_PORTS);
  const init = await initPeerInbound();
  assert.equal(init.ok, true);
  const emptyDir = path.join(CFG.home, ".cache", "hachineo-peer-empty");
  if (fs.existsSync(emptyDir)) for (const f of fs.readdirSync(emptyDir)) fs.rmSync(path.join(emptyDir, f), { recursive: true, force: true });

  // Part A: Fill maxConcurrent=2 on real peer-bridge, abort both parent runs via peer-admin -> slots released, 3rd call succeeds!
  const srv = http.createServer(async (req, res) => {
    const u = new URL(req.url || "/", `http://${HOST}`);
    const dec = decideIngress(req);
    if (dec.action === "respond") { applyIngressDecision(req, res, dec); return; }
    applyIngressDecision(req, res, dec);
    await routePeerBridge(req, res, u, u.pathname);
  });
  await new Promise((r) => srv.listen(0, "127.0.0.1", r));
  t.after(() => new Promise((r) => srv.close(r)));
  const peerPort = srv.address().port;
  const peer = { alias: "hachineo", engine: "agy", host: "127.0.0.1", port: peerPort, secret: init.secret };

  bindQueueRunPort(null); // keep tasks queued (occupying active slots)
  const c1 = await dispatchPeerExchange({ peer, selfAlias: "codnexture", method: "POST", pathAndQuery: "/api/peer/tasks", payloadObj: { mode: "chat", prompt: "slot-1" }, hostHeader: HOST });
  const c2 = await dispatchPeerExchange({ peer, selfAlias: "codnexture", method: "POST", pathAndQuery: "/api/peer/tasks", payloadObj: { mode: "chat", prompt: "slot-2" }, hostHeader: HOST });
  assert.equal(c1.status, 202);
  assert.equal(c2.status, 202);
  assert.equal(_getPeerActiveCountForTest(), PEER_LIMITS.maxConcurrent);

  // 3rd call while saturated returns 429 peer_busy
  const busy = await dispatchPeerExchange({ peer, selfAlias: "codnexture", method: "POST", pathAndQuery: "/api/peer/tasks", payloadObj: { mode: "chat", prompt: "slot-3-busy" }, hostHeader: HOST });
  assert.equal(busy.status, 429);

  // Track under parent runs and propagate abort via abortOutboundPeerTasksForRun
  trackOutboundPeerTask("parent-1", "hachineo", c1.data.taskId);
  trackOutboundPeerTask("parent-2", "hachineo", c2.data.taskId);
  const sendAbort = ({ taskId }) => dispatchPeerExchange({
    peer, selfAlias: "codnexture", method: "POST", pathAndQuery: "/api/peer/abort", payloadObj: { id: taskId }, hostHeader: HOST,
  });
  assert.equal(await abortOutboundPeerTasksForRun("parent-1", { abortFn: sendAbort }), 1);
  assert.equal(await abortOutboundPeerTasksForRun("parent-2", { abortFn: sendAbort }), 1);
  assert.equal(_getPeerActiveCountForTest(), 0, "aborted parent turns must release remote concurrency slots");

  const c3 = await dispatchPeerExchange({ peer, selfAlias: "codnexture", method: "POST", pathAndQuery: "/api/peer/tasks", payloadObj: { mode: "chat", prompt: "slot-3-ok" }, hostHeader: HOST });
  assert.equal(c3.status, 202, "subsequent call must succeed without starvation after parent abort");

  // Part B: Real cc-peer.mjs subprocess receives SIGTERM while polling -> sends /api/peer-admin/abort for received taskId
  const fakeTicket = "hpt_" + "e".repeat(32);
  const fakeBoot = "c".repeat(32);
  const abortedIds = [];
  let createdNotified;
  const createdReady = new Promise((r) => { createdNotified = r; });
  const mockGw = http.createServer((req, res) => {
    const u = new URL(req.url || "/", "http://127.0.0.1");
    if (u.pathname === "/__proof") {
      const n = u.searchParams.get("n") || "";
      const mac = crypto.createHmac("sha256", fakeTicket).update(`ptproof:${n}:${fakeBoot}:127.0.0.1`).digest("hex");
      res.writeHead(200, { "content-type": "text/plain", connection: "keep-alive" });
      res.end(`${fakeBoot} ${mac}`);
      return;
    }
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", () => {
      const bodyStr = Buffer.concat(chunks).toString("utf8");
      if (u.pathname === "/api/peer-admin/call") {
        res.writeHead(202, { "content-type": "application/json", connection: "keep-alive" });
        res.end(JSON.stringify({ ok: true, taskId: "pt_0123456789abcdef01234567", conversationId: "pc_0123456789abcdef01234567", state: "running", mode: "chat" }));
        createdNotified();
        return;
      }
      if (u.pathname === "/api/peer-admin/task") {
        res.writeHead(200, { "content-type": "application/json", connection: "keep-alive" });
        res.end(JSON.stringify({ ok: true, taskId: "pt_0123456789abcdef01234567", state: "running" }));
        return;
      }
      if (u.pathname === "/api/peer-admin/abort") {
        try { abortedIds.push(JSON.parse(bodyStr).id); } catch { /* 解析测试体忽略 */ }
        res.writeHead(200, { "content-type": "application/json", connection: "keep-alive" });
        res.end(JSON.stringify({ ok: true, taskId: "pt_0123456789abcdef01234567", state: "cancelled" }));
        return;
      }
      res.writeHead(404);
      res.end();
    });
  });
  await new Promise((r) => mockGw.listen(0, "127.0.0.1", r));
  t.after(() => new Promise((r) => mockGw.close(r)));
  const gwPort = mockGw.address().port;

  const child = spawn(process.execPath, [CLI_SCRIPT, "call", "codnexture", "--mode", "chat", "--prompt", "long task"], {
    env: scrubbedNodeEnv({
      CCAPP_GW_PORT: String(gwPort),
      CCAPP_RUN_ID: "ce11-run-1",
      CCAPP_PEER_OUTBOUND_TICKET: fakeTicket,
    }),
    stdio: ["ignore", "pipe", "pipe"],
  });
  await createdReady;
  await new Promise((r) => setTimeout(r, 80));
  child.kill("SIGTERM");
  const exitCode = await new Promise((r) => child.on("close", (code) => r(code)));
  assert.equal(exitCode, 143);
  assert.deepEqual(abortedIds, ["pt_0123456789abcdef01234567"], "cc-peer must send remote abort on SIGTERM");
});

// ── CE-12 & CE-13: psig3 / presp3 Full Cryptographic Field Binding ───────────

test("CE-12 & CE-13: psig3 binds peerId/authDomainId/respNonce and presp3 binds reqNonce/method/rawUrl/peerId/authDomainId", async (t) => {
  freshPeerState(t);
  const init = await initPeerInbound();
  assert.equal(init.ok, true);
  const pr = peerProofFor("a".repeat(32), "127.0.0.1");
  assert.equal(pr.ok, true);
  assert.equal(pr.data.authDomainId, init.authDomainId);
  assert.equal(verifyPeerProof({
    secret: init.secret, nonce: "a".repeat(32), peerBoot: pr.data.peerBoot,
    localAddrStr: "127.0.0.1", epoch: pr.data.epoch, authDomainId: pr.data.authDomainId, proof: pr.data.proof,
  }), true);
  assert.equal(verifyPeerProof({
    secret: init.secret, nonce: "a".repeat(32), peerBoot: pr.data.peerBoot,
    localAddrStr: "127.0.0.1", epoch: pr.data.epoch, authDomainId: "wrong_domain_123", proof: pr.data.proof,
  }), false);

  // CE-12: psig3 binds peerId, authDomainId, and respNonce
  const respNonceA = "1".repeat(32);
  const respNonceB = "2".repeat(32);
  const sigWrongPeer = signPeerRequest({
    secret: init.secret, peerBoot: pr.data.peerBoot, epoch: pr.data.epoch,
    authDomainId: init.authDomainId, peerId: "hachineo",
    localAddrStr: "127.0.0.1", method: "GET", rawUrl: "/api/peer/health", respNonce: respNonceA,
  });
  const vrWrongPeer = verifyPeerRequest({
    peerId: "codnexture", sig: sigWrongPeer.sig, bodySha: sigWrongPeer.bodySha,
    rawUrl: "/api/peer/health", method: "GET", localAddrStr: "127.0.0.1", respNonce: respNonceA,
  });
  assert.equal(vrWrongPeer.ok, false);
  assert.equal(vrWrongPeer.reason, "peer_sig_mismatch");

  const sigWrongDomain = signPeerRequest({
    secret: init.secret, peerBoot: pr.data.peerBoot, epoch: pr.data.epoch,
    authDomainId: "other_domain_999", peerId: "codnexture",
    localAddrStr: "127.0.0.1", method: "GET", rawUrl: "/api/peer/health", respNonce: respNonceA,
  });
  assert.equal(verifyPeerRequest({
    peerId: "codnexture", sig: sigWrongDomain.sig, bodySha: sigWrongDomain.bodySha,
    rawUrl: "/api/peer/health", method: "GET", localAddrStr: "127.0.0.1", respNonce: respNonceA,
  }).reason, "peer_sig_mismatch");

  const sigGood = signPeerRequest({
    secret: init.secret, peerBoot: pr.data.peerBoot, epoch: pr.data.epoch,
    authDomainId: init.authDomainId, peerId: "codnexture",
    localAddrStr: "127.0.0.1", method: "GET", rawUrl: "/api/peer/health", respNonce: respNonceA,
  });
  // Swapping respNonce at verifyPeerRequest must fail
  assert.equal(verifyPeerRequest({
    peerId: "codnexture", sig: sigGood.sig, bodySha: sigGood.bodySha,
    rawUrl: "/api/peer/health", method: "GET", localAddrStr: "127.0.0.1", respNonce: respNonceB,
  }).reason, "peer_resp_nonce_mismatch");

  // Swapping x-cc-peer-resp-nonce header on real HTTP routePeerBridge must return 403 without signing
  const srv = http.createServer(async (req, res) => {
    const u = new URL(req.url || "/", `http://${HOST}`);
    const dec = decideIngress(req);
    if (dec.action === "respond") { applyIngressDecision(req, res, dec); return; }
    applyIngressDecision(req, res, dec);
    await routePeerBridge(req, res, u, u.pathname);
  });
  await new Promise((r) => srv.listen(0, "127.0.0.1", r));
  t.after(() => new Promise((r) => srv.close(r)));
  const port = srv.address().port;

  const swappedResp = await new Promise((resolve, reject) => {
    http.get({
      host: "127.0.0.1", port, path: "/api/peer/health",
      headers: {
        host: HOST,
        "x-cc-peer-id": "codnexture",
        "x-cc-peer-sig": sigGood.sig,
        "x-cc-peer-body": sigGood.bodySha,
        "x-cc-peer-resp-nonce": respNonceB,
      },
    }, (r) => {
      let body = "";
      r.on("data", (c) => { body += c; });
      r.on("end", () => resolve({ status: r.statusCode, headers: r.headers, body }));
    }).on("error", reject);
  });
  assert.equal(swappedResp.status, 403);
  assert.match(swappedResp.body, /peer_resp_nonce_mismatch/);
  assert.equal(swappedResp.headers["x-cc-peer-resp-sig"], undefined);

  // CE-13: presp3 binds (authDomainId, peerId, method, rawUrl, status, reqNonce, respNonce, bodyHash)
  const bodyBuf = Buffer.from('{"ok":true}', "utf8");
  const rn1 = "3".repeat(32);
  const rn2 = "4".repeat(32);
  const healthRespSig = signPeerResponse({
    secret: init.secret, peerBoot: pr.data.peerBoot, epoch: pr.data.epoch,
    authDomainId: init.authDomainId, peerId: "codnexture", method: "GET", rawUrl: "/api/peer/health",
    status: 200, reqNonce: rn1, respNonce: respNonceA, bodyBuf,
  });
  assert.equal(verifyPeerResponse({
    secret: init.secret, peerBoot: pr.data.peerBoot, epoch: pr.data.epoch,
    authDomainId: init.authDomainId, peerId: "codnexture", method: "GET", rawUrl: "/api/peer/health",
    status: 200, reqNonce: rn1, respNonce: respNonceA, bodyBuf, respSig: healthRespSig,
  }), true);
  // Splicing health response onto POST /api/peer/tasks (or changing reqNonce / method / rawUrl / peerId / authDomainId) MUST FAIL!
  for (const [label, override] of [
    ["cross-endpoint splice", { method: "POST", rawUrl: "/api/peer/tasks", reqNonce: rn2 }],
    ["reqNonce mismatch", { reqNonce: rn2 }],
    ["method mismatch", { method: "POST" }],
    ["rawUrl mismatch", { rawUrl: "/api/peer/tasks" }],
    ["peerId mismatch", { peerId: "hachineo" }],
    ["authDomainId mismatch", { authDomainId: "other_domain_999" }],
  ]) {
    assert.equal(verifyPeerResponse({
      secret: init.secret, peerBoot: pr.data.peerBoot, epoch: pr.data.epoch,
      authDomainId: init.authDomainId, peerId: "codnexture", method: "GET", rawUrl: "/api/peer/health",
      status: 200, reqNonce: rn1, respNonce: respNonceA, bodyBuf, respSig: healthRespSig,
      ...override,
    }), false, `CE-13 presp3 must reject ${label}`);
  }
});

// ── CE-14: peer-sessions.mjs Never Evict In-Flight Conversation ──────────────

test("CE-14: createPeerConversation only evicts oldest idle conversation and rejects when all active conversations are in-flight", (t) => {
  freshPeerState(t);
  const convs = [];
  for (let i = 0; i < PEER_LIMITS.maxActiveSessions; i++) {
    const c = createPeerConversation({
      principalId: "codnexture", credentialEpoch: 1, authDomainId: "dom_ce14_a",
      engine: "agy", mode: "chat",
    });
    assert.equal(c.ok, true);
    assert.equal(bindPeerConversationSession(c.rec.conversationId, `00000000-0000-4000-8000-${String(i + 1).padStart(12, "0")}`), true);
    convs.push(c.rec.conversationId);
  }

  // Case A: Oldest conversation convs[0] is in-flight (pending > 0); convs[1] is idle -> evict convs[1], NEVER convs[0]!
  assert.equal(reservePeerConversationTurn(convs[0], "pt_inflight_0").ok, true);
  const cNext = createPeerConversation({
    principalId: "codnexture", credentialEpoch: 1, authDomainId: "dom_ce14_a",
    engine: "agy", mode: "chat",
  });
  assert.equal(cNext.ok, true);
  assert.equal(bindPeerConversationSession(cNext.rec.conversationId, "00000000-0000-4000-8000-000000000999"), true);
  assert.equal(getPeerConversation(convs[0], {
    principalId: "codnexture", credentialEpoch: 1, authDomainId: "dom_ce14_a", engine: "agy", mode: "chat",
  }).ok, true, "in-flight oldest conversation must NEVER be evicted");
  assert.equal(getPeerConversation(convs[1], {
    principalId: "codnexture", credentialEpoch: 1, authDomainId: "dom_ce14_a", engine: "agy", mode: "chat",
  }).status, 404, "oldest idle conversation should be evicted instead");

  // Case B: Mark ALL 32 active conversations as in-flight -> 33rd creation MUST fail closed with 429 peer_session_capacity_full!
  const allLive = [convs[0], ...convs.slice(2), cNext.rec.conversationId];
  assert.equal(allLive.length, PEER_LIMITS.maxActiveSessions);
  for (let i = 1; i < allLive.length; i++) {
    assert.equal(reservePeerConversationTurn(allLive[i], `pt_inflight_${i}`).ok, true);
  }
  const fullRes = createPeerConversation({
    principalId: "codnexture", credentialEpoch: 1, authDomainId: "dom_ce14_a",
    engine: "agy", mode: "chat",
  });
  assert.equal(fullRes.ok, false);
  assert.equal(fullRes.status, 429);
  assert.equal(fullRes.error, "peer_session_capacity_full");
  for (const cid of allLive) {
    assert.equal(getPeerConversation(cid, {
      principalId: "codnexture", credentialEpoch: 1, authDomainId: "dom_ce14_a", engine: "agy", mode: "chat",
    }).ok, true, `all in-flight conversation ${cid} must remain alive`);
  }

  // Releasing one turn makes it idle again and unblocks creation
  releasePeerConversationTurn(allLive[0], "pt_inflight_0");
  const unblocked = createPeerConversation({
    principalId: "codnexture", credentialEpoch: 1, authDomainId: "dom_ce14_a",
    engine: "agy", mode: "chat",
  });
  assert.equal(unblocked.ok, true);
});
