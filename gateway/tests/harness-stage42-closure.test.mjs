import { after, describe, it } from "node:test";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import { createRequire } from "node:module";
import os from "node:os";
import path from "node:path";
import { Readable } from "node:stream";
import { DatabaseSync } from "node:sqlite";

import { CFG } from "../gw/config.mjs";
import {
  createCodexEventState,
  enrichFileChangeApproval,
  translateCodexNotification,
} from "../gw/codex-events.mjs";
import { buildForbiddenRoots, makeApprovalDispatcher } from "../gw/codex-turn-approval.mjs";
import {
  beginHistoryTx,
  completeHistoryTx,
  isHistoryTxLocked,
  markHistoryTxReconciling,
  readHistoryTxForSession,
  reconcilePendingHistoryTx,
} from "../gw/session-history-tx.mjs";
import { routeSessions } from "../gw/sessions.mjs";
import { migrateLegacySqliteIfNeeded } from "../gw/codex-dir-migrate.mjs";
import { validateTomlSyntax } from "../gw/toml-validate.mjs";
import { mutateCodexMcpToml } from "../gw/extension-store.mjs";
import {
  rescueOrphanShardMcpServersIfNeeded,
  syncGlobalMcpCredsToShard,
} from "../gw/codex-pool-dirs.mjs";
import { createCodexPool } from "../gw/codex-pool.mjs";
import { buildPolicyContract } from "../gw/settings-store.mjs";
import { routeSettings } from "../gw/settings.mjs";
import { routeProjects } from "../gw/projects.mjs";
import {
  DEVICE_LOGIN_STATES,
  clearDeviceCodeLoginFlows,
  handleLoginCompletedNotification,
  pollDeviceCodeLogin,
  startDeviceCodeLogin,
} from "../gw/codex-auth.mjs";
import { normEffort } from "../gw/models.mjs";
import { resolveCodexReasoningEffort } from "../gw/codex-models.mjs";
import {
  createResponsesSseTermTracker,
  isCompletedResponsesJson,
} from "../gw/codex-proxy-codec.mjs";
import {
  clearResponsesFallbackCache,
  closeCodexIngress,
  ensureCodexIngress,
} from "../gw/codex-proxy.mjs";
import { closeCodexNetTunnel } from "../gw/codex-tunnel.mjs";
import { prepareCodexTurnContext } from "../gw/codex-turn-inputs.mjs";

const require = createRequire(import.meta.url);
const uiBlocks = require("../gw/ui-blocks.js");
const REPO_ROOT = path.resolve(path.dirname(new URL(import.meta.url).pathname), "../..");

function mkTmp(prefix = "stage42-") {
  const base = process.env.CCAPP_TMP || os.tmpdir();
  fs.mkdirSync(base, { recursive: true });
  return fs.realpathSync(fs.mkdtempSync(path.join(base, prefix)));
}

function sha256File(fp) {
  return crypto.createHash("sha256").update(fs.readFileSync(fp)).digest("hex");
}

function makeFakeReq(method, urlPath, bodyObj = null) {
  const raw = bodyObj == null ? "" : (typeof bodyObj === "string" ? bodyObj : JSON.stringify(bodyObj));
  const req = Readable.from(raw ? [Buffer.from(raw, "utf8")] : []);
  req.method = method;
  req.url = urlPath;
  req.headers = { "content-type": "application/json" };
  return req;
}

function makeFakeRes() {
  let status = 200;
  let body = "";
  const headers = {};
  return {
    setHeader(k, v) { headers[k.toLowerCase()] = v; },
    writeHead(code, h = {}) { status = code; Object.assign(headers, h); },
    end(chunk = "") { body += String(chunk || ""); },
    get statusCode() { return status; },
    set statusCode(v) { status = v; },
    json() { return body ? JSON.parse(body) : null; },
    raw() { return body; },
  };
}

function isolatedSubprocessEnv(extra = {}) {
  const env = { ...process.env, ...extra };
  for (const k of ["CODEX_HOME", "CODEX_SQLITE_HOME", "CCAPP_TOOL_SNAPSHOT", "CCAPP_CODEX_SHARDS_DIR", "CCAPP_PREFIX", "CCAPP_RUNTIME"]) {
    if (!(k in extra)) delete env[k];
  }
  return env;
}

describe("Stage 4.2 acceptance closure — all P0/P1/P2 counterexamples", () => {
  after(async () => {
    clearDeviceCodeLoginFlows();
    await closeCodexNetTunnel().catch(() => {});
    await closeCodexIngress(null, { immediate: true }).catch(() => {});
  });

  // ── P0-1: Approval final commit gate on engine terminal state & tombstoned item ──
  it("P0-1: turn/completed during missing-diff wait declines late diff, and tombstoned fileChange with explicit changes declines", async () => {
    const tmp = mkTmp("s42-p01-");
    try {
      const ws = path.join(tmp, "ws");
      fs.mkdirSync(ws, { recursive: true });
      const evState = createCodexEventState({ threadId: "thr-1", workspace: ws });
      evState.turnId = "turn-1";
      const completedTurns = new Set();
      let turnTerminated = false;
      const run = { ended: false, aborted: false, _policyEpoch: 1, _codexResolvedReqIds: new Set() };
      const shard = { epoch: 1, pendingApprovalCount: 0 };

      const dispatch = makeApprovalDispatcher({
        shard,
        boundEpoch: 1,
        evState,
        cwd: ws,
        forbiddenRoots: buildForbiddenRoots(ws),
        getPermMode: () => "acceptEdits",
        run,
        askPermission: async () => ({ behavior: "allow" }),
        missingDiffWaitMs: 300,
        isTurnTerminated: () => turnTerminated,
        isTurnCompleted: (tid, turnId) => completedTurns.has(`${tid}\0${turnId}`),
      });

      // 1) Request approval without diff; engine emits turn/completed then late diff arrives
      const pApproval = dispatch("item/fileChange/requestApproval", {
        threadId: "thr-1",
        turnId: "turn-1",
        itemId: "fc-late",
      }, "req-late-1");
      setTimeout(() => {
        completedTurns.add("thr-1\0turn-1");
        turnTerminated = true;
        translateCodexNotification("turn/completed", {
          threadId: "thr-1",
          turn: { id: "turn-1", status: "completed" },
        }, evState, () => {});
        translateCodexNotification("turn/diff/updated", {
          threadId: "thr-1",
          turnId: "turn-1",
          itemId: "fc-late",
          changes: [{ path: path.join(ws, "a.txt"), kind: "update", diff: "+ok" }],
        }, evState, () => {});
      }, 20);
      const lateRes = await pApproval;
      assert.equal(lateRes.decision, "decline", "engine turn/completed during diff wait must decline late approval");

      // 2) Active turn-2: item/completed tombstones fc-done, then late approval arrives WITH explicit changes
      turnTerminated = false;
      evState.turnId = "turn-2";
      translateCodexNotification("item/completed", {
        threadId: "thr-1",
        turnId: "turn-2",
        item: { id: "fc-done", type: "fileChange", status: "completed", changes: [] },
      }, evState, () => {});

      const explicitParams = {
        threadId: "thr-1",
        turnId: "turn-2",
        itemId: "fc-done",
        changes: [{ path: path.join(ws, "b.txt"), kind: "update", diff: "+sneaky" }],
      };
      const enriched = enrichFileChangeApproval(explicitParams, evState);
      assert.equal(enriched.tombstoned, true, "tombstone must override explicit changes in enrichFileChangeApproval");
      assert.deepEqual(enriched.changes, []);

      const tombRes = await dispatch("item/fileChange/requestApproval", explicitParams, "req-tomb-2");
      assert.equal(tombRes.decision, "decline", "completed fileChange tombstone must decline even with explicit changes");
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  // ── P0-2: History Tx drain gate, single-flight reconcile, 4 MiB preview cap & GET /api/session/:id/tx ──
  it("P0-2: reconcile blocks until writer drained, deduplicates concurrent calls, caps 4 MiB preview, and GET /api/session/:id/tx returns whitelisted state", async () => {
    const sid = `s42-tx-${crypto.randomBytes(6).toString("hex")}`;
    try {
      const hugeText = "X".repeat(4 * 1024 * 1024);
      const began = beginHistoryTx(sid, {
        engineThreadId: sid,
        op: "rewind",
        beforeTurnId: "t2",
        expectedTailTurnId: "t2",
        expectedKeptTailTurnId: "t1",
        backendPrefixIds: ["t1"],
        backendSuffixIds: ["t2", "t1"],
        localFile: "/secret/local/rollout.jsonl",
        backupFile: "/secret/local/rollout.bak",
        restoredText: hugeText,
        turnsRemoved: 1,
      });
      assert.equal(began.ok, true, "4 MiB rewind text must not overflow tx log");
      assert.equal(began.tx.restoredText.length, 4096, "tx restoredText preview must be capped at 4096 chars");
      const txLogBytes = fs.statSync(path.join(CFG.home, "ccapp-history-tx.json")).size;
      assert.ok(txLogBytes < 64 * 1024, `tx log size ${txLogBytes} must stay well below 64 KiB`);

      markHistoryTxReconciling(sid, began.tx.operationId, "rpc_timeout");

      // GET /api/session/:id/tx returns whitelisted fields only (no localFile / backupFile / restoredText)
      const txReq = makeFakeReq("GET", `/api/session/${encodeURIComponent(sid)}/tx`);
      const txRes = makeFakeRes();
      await routeSessions(txReq, txRes, new URL(`http://127.0.0.1/api/session/${encodeURIComponent(sid)}/tx`), `/api/session/${encodeURIComponent(sid)}/tx`);
      assert.equal(txRes.statusCode, 200);
      const txJson = txRes.json();
      assert.equal(txJson.ok, true);
      assert.equal(txJson.locked, true);
      assert.equal(txJson.corrupt, false);
      assert.equal(txJson.txStatus, "reconciling");
      assert.equal(txJson.tx.operationId, began.tx.operationId);
      assert.equal("localFile" in txJson.tx, false);
      assert.equal("backupFile" in txJson.tx, false);
      assert.equal("restoredText" in txJson.tx, false);

      // 1) Active writer NOT drained -> stays locked and does NOT trust stale backend snapshot
      let listCalls = 0;
      const blocked = await reconcilePendingHistoryTx(sid, {
        isWriterDrainedFn: () => false,
        listTurnsDescFn: async () => { listCalls++; return { ok: true, turns: ["t2", "t1"] }; },
      });
      assert.equal(blocked.ok, false);
      assert.equal(blocked.status, "reconciling");
      assert.equal(blocked.error, "revert_writer_still_active");
      assert.equal(listCalls, 0, "must not query backend turns while writer is still active");
      assert.equal(isHistoryTxLocked(sid), true);

      // 2) Concurrent reconciliations share single-flight execution once writer is drained
      let localApplied = 0;
      const [r1, r2] = await Promise.all([
        reconcilePendingHistoryTx(sid, {
          isWriterDrainedFn: () => true,
          listTurnsDescFn: async () => {
            listCalls++;
            await new Promise((r) => setTimeout(r, 30));
            return { ok: true, turns: ["t1"] };
          },
          applyLocalTruncateFn: async () => { localApplied++; return { ok: true }; },
        }),
        reconcilePendingHistoryTx(sid, {
          isWriterDrainedFn: () => true,
          listTurnsDescFn: async () => {
            listCalls++;
            return { ok: true, turns: ["t1"] };
          },
          applyLocalTruncateFn: async () => { localApplied++; return { ok: true }; },
        }),
      ]);
      assert.equal(listCalls, 1, "concurrent reconcile calls must be single-flight");
      assert.equal(localApplied, 1, "local truncate must execute exactly once");
      assert.equal(r1.ok, true);
      assert.equal(r2.ok, true);
      assert.equal(r1.status, "committed");
      assert.equal(isHistoryTxLocked(sid), false);
      assert.equal(readHistoryTxForSession(sid).locked, false);
    } finally {
      completeHistoryTx(sid);
    }
  });

  // ── P0-3: Strict TOML validator, tombstone fail-closed, rescue batch pause & MCP creds fail-closed ──
  it("P0-3: strict TOML rejects malformed syntax, tombstone clear failure aborts before write, bad newer shard pauses rescue batch, and unreadable/unpurgeable creds fail closed", async () => {
    const tmp = mkTmp("s42-p03-");
    const chmodRestore = [];
    try {
      // 1) Strict TOML syntax rejections
      assert.equal(validateTomlSyntax("x = ???\n").ok, false);
      assert.equal(validateTomlSyntax("x = [1 2]\n").ok, false);
      assert.equal(validateTomlSyntax("[a]\nk = 1\n[a]\nk = 2\n").ok, false);
      assert.equal(validateTomlSyntax("x = [1, 2\n").ok, false);
      assert.equal(validateTomlSyntax('[mcp_servers."foo.bar"]\ncommand = "node"\nenabled = true\n').ok, true);

      // 2) mutateCodexMcpToml refuses to write over malformed TOML
      const badHome = path.join(tmp, "bad-toml-home");
      fs.mkdirSync(badHome, { recursive: true });
      const badCfg = path.join(badHome, "config.toml");
      fs.writeFileSync(badCfg, "x = ???\n", "utf8");
      const beforeBadHash = sha256File(badCfg);
      const mutBad = mutateCodexMcpToml(badHome, "add", { name: "demo", command: "echo", args: ["hi"] });
      assert.equal(mutBad.ok, false);
      assert.equal(sha256File(badCfg), beforeBadHash, "malformed config.toml must remain byte-for-byte untouched");

      // 3) Tombstone clear failure on add must fail BEFORE mutating config.toml
      const tombHome = path.join(tmp, "tomb-fail-home");
      fs.mkdirSync(tombHome, { recursive: true });
      const tombCfg = path.join(tombHome, "config.toml");
      fs.writeFileSync(tombCfg, 'model = "gpt-5.4"\n', "utf8");
      const beforeTombHash = sha256File(tombCfg);
      // Corrupt tombstones path as a directory so reading/clearing fails closed
      fs.mkdirSync(path.join(tombHome, ".ext-tombstones.json"), { recursive: true });
      const mutTomb = mutateCodexMcpToml(tombHome, "add", { name: "demo", command: "echo", args: ["ok"] });
      assert.equal(mutTomb.ok, false);
      assert.equal(sha256File(tombCfg), beforeTombHash, "tombstone failure must not mutate config.toml");

      // 4) Legacy shard rescue pauses entire batch when newer shard has broken TOML (never rescues older looser shard)
      const rescueBase = path.join(tmp, "rescue-shards");
      const userHome = path.join(tmp, "rescue-user");
      fs.mkdirSync(userHome, { recursive: true });
      const oldShardHome = path.join(rescueBase, "shard-old", "home");
      const newShardHome = path.join(rescueBase, "shard-new", "home");
      fs.mkdirSync(oldShardHome, { recursive: true });
      fs.mkdirSync(newShardHome, { recursive: true });
      const oldCfg = path.join(oldShardHome, "config.toml");
      const newCfg = path.join(newShardHome, "config.toml");
      fs.writeFileSync(oldCfg, '[mcp_servers.shared]\ncommand = "echo"\nargs = ["loose"]\n', "utf8");
      fs.writeFileSync(newCfg, '[mcp_servers.shared]\ncommand = "echo"\nx = ???\n', "utf8");
      const past = new Date(Date.now() - 60_000);
      fs.utimesSync(oldCfg, past, past);

      const rescueRes = rescueOrphanShardMcpServersIfNeeded(rescueBase, userHome);
      assert.equal(rescueRes.paused, true, "broken newer shard must pause entire rescue batch");
      assert.deepEqual(rescueRes.rescued, []);
      assert.equal(fs.existsSync(path.join(userHome, "config.toml")), false, "older looser shard must NOT be rescued");
      assert.equal(fs.existsSync(path.join(rescueBase, ".mcp-rescued-v1")), false, "rescue marker must NOT be written when paused");

      // 5) MCP credentials revocation failure & pool fail-closed (no clientFactory spawn)
      const credUser = path.join(tmp, "cred-user");
      const credShard = path.join(tmp, "cred-shard");
      fs.mkdirSync(credUser, { recursive: true });
      fs.mkdirSync(credShard, { recursive: true });
      // Put stale .credentials.json in shard, lock shard dir read-only so purge fails
      fs.writeFileSync(path.join(credShard, ".credentials.json"), '{"token":"stale"}', { mode: 0o600 });
      fs.chmodSync(credShard, 0o500);
      chmodRestore.push(() => fs.chmodSync(credShard, 0o700));
      const syncFail = syncGlobalMcpCredsToShard(credUser, credShard);
      assert.equal(syncFail.ok, false, "unpurgeable stale shard credentials must fail closed");
      assert.equal(syncFail.status, "failed");

      // Also test pool.acquireShard rejects with CODEX_MCP_CREDS_SYNC_FAILED & 0 clientFactory calls
      // when global ~/.codex/.credentials.json is unreadable (if uid is non-root)
      if (typeof process.getuid === "function" && process.getuid() !== 0) {
        const fakeGlobal = path.join(tmp, "fake-global-codex");
        const poolBase = path.join(tmp, "pool-cred-fail");
        const ws = path.join(tmp, "pool-cred-ws");
        fs.mkdirSync(fakeGlobal, { recursive: true });
        fs.mkdirSync(ws, { recursive: true });
        const unreadableCred = path.join(fakeGlobal, ".credentials.json");
        fs.writeFileSync(unreadableCred, '{"token":"secret"}', { mode: 0o600 });
        fs.chmodSync(unreadableCred, 0o000);
        chmodRestore.push(() => fs.chmodSync(unreadableCred, 0o600));

        const prevCodexHome = process.env.CODEX_HOME;
        process.env.CODEX_HOME = fakeGlobal;
        let factoryCalls = 0;
        const pool = createCodexPool({
          shardsBaseDir: poolBase,
          clientFactory: () => { factoryCalls++; throw new Error("should not spawn"); },
        });
        try {
          await assert.rejects(
            () => pool.acquireShard({ trustDomain: ws, providerKey: "openai", authIdentity: "u1", cwd: ws }),
            (err) => err?.code === "CODEX_MCP_CREDS_SYNC_FAILED",
          );
          assert.equal(factoryCalls, 0, "must not spawn codex client when MCP credential sync fails");
        } finally {
          if (prevCodexHome === undefined) delete process.env.CODEX_HOME;
          else process.env.CODEX_HOME = prevCodexHome;
          await pool.closeAll({ immediate: true });
        }
      }
    } finally {
      for (const fn of chmodRestore.reverse()) { try { fn(); } catch {} }
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  // ── P0-4: Startup-time eviction directory lease & catalog staging outside shard dir ──
  it("P0-4: evictByAuthIdentity during STARTING never allows dual live clients on same codexHome, and custom catalog stages outside shard dir", async () => {
    const tmp = mkTmp("s42-p04-");
    try {
      const shardsBase = path.join(tmp, "shards");
      const ws = path.join(tmp, "ws");
      fs.mkdirSync(ws, { recursive: true });

      const liveByDir = new Map();
      let dualViolation = false;
      let firstFactoryEntered;
      const firstFactoryGate = new Promise((r) => { firstFactoryEntered = r; });
      let releaseFirstInit;
      const firstInitGate = new Promise((r) => { releaseFirstInit = r; });
      let seq = 0;

      const pool = createCodexPool({
        shardsBaseDir: shardsBase,
        clientFactory: ({ codexHome }) => {
          const id = ++seq;
          const dir = path.resolve(codexHome);
          if ((liveByDir.get(dir) || 0) > 0) dualViolation = true;
          liveByDir.set(dir, (liveByDir.get(dir) || 0) + 1);
          if (id === 1) firstFactoryEntered(dir);
          let alive = true;
          const exitFns = [];
          return {
            id,
            pid: process.pid,
            isAlive: () => alive,
            onExit: (fn) => exitFns.push(fn),
            initialize: async () => {
              if (id === 1) await firstInitGate;
              return {};
            },
            close: () => {
              if (alive) {
                alive = false;
                liveByDir.set(dir, Math.max(0, (liveByDir.get(dir) || 1) - 1));
                for (const fn of exitFns) fn();
              }
            },
            setHandlers() {},
            getHandlers() { return {}; },
          };
        },
      });

      // Case A: same-tick eviction before clientFactory must abort without spawning
      const p0 = pool.acquireShard({
        trustDomain: ws,
        providerKey: "chatgpt",
        authIdentity: "acct-sync",
        cwd: ws,
        skipNetTunnel: true,
      });
      const p0Outcome = p0.then(() => ({ ok: true }), (err) => ({ ok: false, err }));
      pool.evictByAuthIdentity("acct-sync", { immediate: false, reason: "auth_switch" });
      const r0 = await p0Outcome;
      assert.equal(r0.ok, false);
      assert.equal(r0.err?.code, "CODEX_SHARD_EVICTED");
      assert.equal(seq, 0, "same-tick eviction during STARTING must abort before spawning client");

      // Case B: mid-startup eviction while client.initialize() is in-flight
      const p1 = pool.acquireShard({
        trustDomain: ws,
        providerKey: "chatgpt",
        authIdentity: "acct-a",
        cwd: ws,
        skipNetTunnel: true,
      });
      const p1Outcome = p1.then(
        () => ({ ok: true }),
        (err) => ({ ok: false, err }),
      );
      const firstDir = await firstFactoryGate;
      pool.evictByAuthIdentity("acct-a", { immediate: false, reason: "auth_switch" });
      // Immediately start second acquisition for same group while first is still STARTING
      const p2 = pool.acquireShard({
        trustDomain: ws,
        providerKey: "chatgpt",
        authIdentity: "acct-a",
        cwd: ws,
        skipNetTunnel: true,
      });

      const shard2 = await p2;
      assert.notEqual(path.resolve(shard2.dirs.codexHome), firstDir, "second shard must NOT reuse dir leased by evicted STARTING shard");
      releaseFirstInit();
      const r1 = await p1Outcome;
      assert.equal(r1.ok, false);
      assert.equal(r1.err?.code, "CODEX_SHARD_EVICTED");
      assert.equal(dualViolation, false, "no two live clients may ever share the same codexHome dir");

      pool.releaseShard(shard2, { forceClose: true });
      await pool.closeAll({ immediate: true });

      // Catalog staging path must live under _catalog-stage/<hash>/model_catalog.json (outside shard home)
      const stageBase = path.join(tmp, "stage-shards");
      const staged = await prepareCodexTurnContext({
        cwd: ws,
        model: "deepseek-reasoner",
        providerId: "codex-custom",
        providerConfig: { id: "codex-relay", baseUrl: "http://127.0.0.1:19999/v1", wireApi: "chat", envKey: "CODEX_RELAY_KEY" },
        pool: { shardsBaseDir: stageBase, shards: new Map() },
      });
      assert.equal(staged.ok, true);
      assert.ok(staged.acquireCatalogPath.includes(`${path.sep}_catalog-stage${path.sep}`), `catalog must stage under _catalog-stage, got: ${staged.acquireCatalogPath}`);
      assert.equal(fs.existsSync(staged.acquireCatalogPath), true);
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  // ── P0-5: Retired component cleanup preserves unowned skills & user files ──
  it("P0-5: compRecover on retired openai-bridge never deletes unowned skill dirs and preserves user files in owned dirs", () => {
    const tmp = mkTmp("s42-p05-");
    try {
      const home = path.join(tmp, "home");
      const prefix = path.join(tmp, "files", "usr");
      const compDir = path.join(tmp, "files", "components");
      fs.mkdirSync(prefix, { recursive: true });
      fs.mkdirSync(compDir, { recursive: true });

      // Retired component record
      fs.writeFileSync(path.join(compDir, "openai-bridge.json"), JSON.stringify({
        id: "openai-bridge",
        state: "ok",
        files: [],
        skill: "openai-bridge",
      }));

      // 1) Unowned ~/.claude/skills/openai-bridge & ~/.gemini/config/skills/openai-bridge
      const unownedClaude = path.join(home, ".claude", "skills", "openai-bridge");
      const unownedGemini = path.join(home, ".gemini", "config", "skills", "openai-bridge");
      fs.mkdirSync(unownedClaude, { recursive: true });
      fs.mkdirSync(unownedGemini, { recursive: true });
      fs.writeFileSync(path.join(unownedClaude, "SKILL.md"), "# User Claude Skill\n");
      fs.writeFileSync(path.join(unownedGemini, "SKILL.md"), "# User Gemini Skill\n");

      // 2) Owned ~/.codex/skills/openai-bridge WITH extra user-notes.txt
      const ownedCodex = path.join(home, ".codex", "skills", "openai-bridge");
      fs.mkdirSync(ownedCodex, { recursive: true });
      fs.writeFileSync(path.join(ownedCodex, ".cccodroid-component"), "openai-bridge\n");
      fs.writeFileSync(path.join(ownedCodex, ".cccodroid-component-files.json"), JSON.stringify({
        owner: "openai-bridge",
        files: ["SKILL.md"],
      }));
      fs.writeFileSync(path.join(ownedCodex, "SKILL.md"), "# Managed Skill\n");
      fs.writeFileSync(path.join(ownedCodex, "user-notes.txt"), "keep-me\n");

      const script = `
        import { bindEnginePorts } from ${JSON.stringify(path.join(REPO_ROOT, "gateway", "gw", "engine-port.mjs"))};
        import { CODEX_ENGINE_PORTS } from ${JSON.stringify(path.join(REPO_ROOT, "gateway", "gw", "engine-codex-adapter.mjs"))};
        import { compRecover } from ${JSON.stringify(path.join(REPO_ROOT, "gateway", "gw", "components.mjs"))};
        bindEnginePorts(CODEX_ENGINE_PORTS);
        await compRecover();
      `;
      execFileSync(process.execPath, ["--input-type=module", "-e", script], {
        env: isolatedSubprocessEnv({
          HOME: home,
          PREFIX: prefix,
          CCAPP_PREFIX: prefix,
          CCAPP_RUNTIME: path.join(tmp, "files"),
          CCAPP_HOME: home,
          CCAPP_WORKSPACE: path.join(tmp, "ws"),
          CCAPP_ENGINE: "codex",
        }),
        stdio: "pipe",
      });

      assert.equal(fs.existsSync(path.join(unownedClaude, "SKILL.md")), true, "unowned ~/.claude skill must NOT be deleted");
      assert.equal(fs.existsSync(path.join(unownedGemini, "SKILL.md")), true, "unowned ~/.gemini skill must NOT be deleted");
      assert.equal(fs.existsSync(path.join(ownedCodex, "SKILL.md")), false, "managed SKILL.md in owned dir should be cleaned");
      assert.equal(fs.existsSync(path.join(ownedCodex, "user-notes.txt")), true, "user-added file in owned skill dir must be preserved");
      assert.equal(fs.existsSync(path.join(compDir, "openai-bridge.json")), false, "retired component record should be cleaned");

      // Also verify AGY mode preserves unowned ~/.claude & ~/.gemini/config/skills dirs
      fs.writeFileSync(path.join(compDir, "openai-bridge.json"), JSON.stringify({
        id: "openai-bridge",
        state: "ok",
        files: [],
        skill: "openai-bridge",
      }));
      const agyScript = `
        import { bindEnginePorts } from ${JSON.stringify(path.join(REPO_ROOT, "gateway", "gw", "engine-port.mjs"))};
        import { AGY_ENGINE_PORTS } from ${JSON.stringify(path.join(REPO_ROOT, "gateway", "gw", "engine-agy-adapter.mjs"))};
        import { compRecover } from ${JSON.stringify(path.join(REPO_ROOT, "gateway", "gw", "components.mjs"))};
        bindEnginePorts(AGY_ENGINE_PORTS);
        await compRecover();
      `;
      execFileSync(process.execPath, ["--input-type=module", "-e", agyScript], {
        env: isolatedSubprocessEnv({
          HOME: home,
          PREFIX: prefix,
          CCAPP_PREFIX: prefix,
          CCAPP_RUNTIME: path.join(tmp, "files"),
          CCAPP_HOME: home,
          CCAPP_WORKSPACE: path.join(tmp, "ws"),
          CCAPP_ENGINE: "antigravity",
        }),
        stdio: "pipe",
      });
      assert.equal(fs.existsSync(path.join(unownedClaude, "SKILL.md")), true, "AGY mode must NOT delete unowned ~/.claude skill");
      assert.equal(fs.existsSync(path.join(unownedGemini, "SKILL.md")), true, "AGY mode must NOT delete unowned ~/.gemini skill");
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  // ── P0-6: Unified standard policyContract ──
  it("P0-6: buildPolicyContract and GET /api/settings expose consistent single-source-of-truth standard contract", async () => {
    const std = buildPolicyContract("bypassPermissions", { safe: false, noGuard: true });
    assert.equal(std.buildPolicy, "standard");
    assert.equal(std.noGuardActive, true);
    assert.equal(std.bypassesDeviceControl, true);
    assert.equal(std.overridesYoloCtrlHardDeny, false);
    assert.ok(!std.nonDisableableLimits.includes("device_control_per_action"));
    assert.ok(!std.nonDisableableLimits.includes("yolo_ctrl_hard_deny"));
    assert.ok(std.nonDisableableLimits.includes("safe_mode_override"));
    assert.ok(std.nonDisableableLimits.includes("disallowed_tools"));

    const stdLocked = buildPolicyContract("bypassPermissions", { safe: false, noGuard: false });
    assert.equal(stdLocked.noGuardActive, false);
    assert.equal(stdLocked.bypassesDeviceControl, false);
    assert.ok(stdLocked.nonDisableableLimits.includes("device_control_per_action"));

    const stdSafe = buildPolicyContract("bypassPermissions", { safe: true, noGuard: true });
    assert.equal(stdSafe.effectiveMode, "default");
    assert.equal(stdSafe.noGuardActive, false);
    assert.equal(stdSafe.bypassesDeviceControl, false);
    assert.equal(stdSafe.overridesYoloCtrlHardDeny, false);
    assert.ok(stdSafe.nonDisableableLimits.includes("device_control_per_action"));

    // GET /api/settings returns policyContract
    const req = makeFakeReq("GET", "/api/settings");
    const res = makeFakeRes();
    await routeSettings(req, res, new URL("http://127.0.0.1/api/settings"), "/api/settings");
    assert.equal(res.statusCode, 200);
    const body = res.json();
    assert.ok(body.policyContract && typeof body.policyContract === "object");
    assert.equal(body.policyContract.buildPolicy, "standard");
  });

  // ── P1-1A: SQLite migration refuses 0-byte and corrupt target DBs ──
  it("P1-1A: migrateLegacySqliteIfNeeded blocks 0-byte and corrupt target SQLite files instead of already_migrated", () => {
    const tmp = mkTmp("s42-p11a-");
    try {
      const makeValidSource = (base) => {
        const legacyDir = path.join(base, "legacy", "sqlite");
        fs.mkdirSync(legacyDir, { recursive: true });
        const db = new DatabaseSync(path.join(legacyDir, "state_1.sqlite"));
        db.exec("CREATE TABLE t (id INTEGER PRIMARY KEY); INSERT INTO t VALUES (1);");
        db.close();
      };

      // 1) 0-byte target DB
      const baseZero = path.join(tmp, "zero");
      makeValidSource(baseZero);
      const dstZero = path.join(baseZero, "_sqlite");
      fs.mkdirSync(dstZero, { recursive: true });
      fs.writeFileSync(path.join(dstZero, "state_1.sqlite"), "");
      const resZero = migrateLegacySqliteIfNeeded(baseZero, dstZero);
      assert.equal(resZero.migrated, false);
      assert.equal(resZero.blocked, true);
      assert.equal(resZero.reason, "target_empty_sqlite");

      // 2) Corrupt target DB
      const baseCorrupt = path.join(tmp, "corrupt");
      makeValidSource(baseCorrupt);
      const dstCorrupt = path.join(baseCorrupt, "_sqlite");
      fs.mkdirSync(dstCorrupt, { recursive: true });
      fs.writeFileSync(path.join(dstCorrupt, "state_1.sqlite"), "not-a-valid-sqlite-database-header");
      const resCorrupt = migrateLegacySqliteIfNeeded(baseCorrupt, dstCorrupt);
      assert.equal(resCorrupt.migrated, false);
      assert.equal(resCorrupt.blocked, true);
      assert.equal(resCorrupt.reason, "target_corrupt_sqlite");
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  // ── P1-2: Codex extensions require expectedRevision (409) & POST /api/projects >4 MiB returns 413 without creating dir ──
  it("P1-2: Codex MCP disable without expectedRevision returns 409 REVISION_CONFLICT, and >4 MiB project instructions returns 413 without creating dir", async () => {
    const tmp = mkTmp("s42-p12-");
    try {
      // 1) Codex extension expectedRevision enforcement via isolated subprocess (engine=codex)
      const home = path.join(tmp, "ext-home");
      const codexHome = path.join(home, ".codex");
      fs.mkdirSync(codexHome, { recursive: true });
      fs.writeFileSync(path.join(codexHome, "config.toml"), '[mcp_servers.alpha]\ncommand = "echo"\nargs = ["ok"]\n', "utf8");
      const extScript = `
        import assert from "node:assert/strict";
        import { Readable } from "node:stream";
        import { bindEnginePorts } from ${JSON.stringify(path.join(REPO_ROOT, "gateway", "gw", "engine-port.mjs"))};
        import { CODEX_ENGINE_PORTS } from ${JSON.stringify(path.join(REPO_ROOT, "gateway", "gw", "engine-codex-adapter.mjs"))};
        import { routeExtensions } from ${JSON.stringify(path.join(REPO_ROOT, "gateway", "gw", "extensions.mjs"))};
        bindEnginePorts(CODEX_ENGINE_PORTS);
        function runRoute(method, p, body) {
          return new Promise(async (resolve) => {
            const raw = body == null ? "" : JSON.stringify(body);
            const req = Readable.from(raw ? [Buffer.from(raw, "utf8")] : []);
            req.method = method; req.url = p; req.headers = { "content-type": "application/json" };
            let status = 200, out = "";
            const res = {
              setHeader() {},
              writeHead(c) { status = c; },
              end(ch = "") { out += String(ch || ""); resolve({ status, json: out ? JSON.parse(out) : null }); },
            };
            await routeExtensions(req, res, new URL("http://127.0.0.1" + p), p);
          });
        }
        const bad = await runRoute("POST", "/api/ext/mcp/disable", { name: "alpha" });
        assert.equal(bad.status, 409, "missing expectedRevision must return 409");
        assert.equal(bad.json.code, "REVISION_CONFLICT");
        assert.ok(typeof bad.json.currentRevision === "string" && bad.json.currentRevision.length > 0);
        const ok = await runRoute("POST", "/api/ext/mcp/disable", { name: "alpha", expectedRevision: bad.json.currentRevision });
        assert.equal(ok.status, 200);
        assert.equal(ok.json.ok, true);
      `;
      execFileSync(process.execPath, ["--input-type=module", "-e", extScript], {
        env: isolatedSubprocessEnv({
          HOME: home,
          CCAPP_HOME: home,
          CCAPP_WORKSPACE: path.join(tmp, "ext-ws"),
          CCAPP_ENGINE: "codex",
        }),
        stdio: "pipe",
      });

      // 2) POST /api/projects with >4 MiB instructions returns 413 and does NOT create directory
      const projName = `oversize-proj-${crypto.randomBytes(4).toString("hex")}`;
      const expectedDir = path.join(CFG.workspace, projName);
      const bigBody = JSON.stringify({
        name: projName,
        instr: "A".repeat((4 << 20) + 1024),
      });
      const req = makeFakeReq("POST", "/api/projects", bigBody);
      const res = makeFakeRes();
      await routeProjects(req, res, new URL("http://127.0.0.1/api/projects"), "/api/projects");
      assert.equal(res.statusCode, 413, ">4 MiB instructions must return 413");
      assert.equal(fs.existsSync(expectedDir), false, "rejected >4 MiB project creation must NOT create directory on disk");
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  // ── P1-3E: Device Code single-flight & expiry guards ──
  it("P1-3E: concurrent startDeviceCodeLogin is single-flight and expired flow rejects late completed notification and poll", async () => {
    clearDeviceCodeLoginFlows();
    try {
      let nowMs = 1_000_000;
      const clock = () => nowMs;
      let startCalls = 0;
      const client = {
        async accountLoginStart() {
          startCalls++;
          await new Promise((r) => setTimeout(r, 25));
          return {
            loginId: "login-s42-1",
            userCode: "ABCD-1234",
            verificationUrl: "https://auth.openai.com/codex/device",
            expiresInSec: 30,
          };
        },
        async accountRead() {
          nowMs += 40_000; // expires during in-flight poll
          return { account: { type: "chatgpt", email: "late@example.com" } };
        },
      };

      const [f1, f2] = await Promise.all([
        startDeviceCodeLogin({ client, nowFn: clock }),
        startDeviceCodeLogin({ client, nowFn: clock }),
      ]);
      assert.equal(startCalls, 1, "concurrent Device Code starts must share a single RPC");
      assert.equal(f1.loginId, "login-s42-1");
      assert.equal(f2.loginId, "login-s42-1");

      // Poll expires mid-flight -> must transition to EXPIRED, never SUCCESS
      const pollRes = await pollDeviceCodeLogin("login-s42-1", { client, nowFn: clock });
      assert.equal(pollRes.state, DEVICE_LOGIN_STATES.EXPIRED);

      // Late completed notification after expiry must be rejected
      const notifRes = handleLoginCompletedNotification({ loginId: "login-s42-1", success: true, email: "late@example.com" });
      assert.equal(notifRes.accepted, false);
      assert.equal(notifRes.state, DEVICE_LOGIN_STATES.EXPIRED);
    } finally {
      clearDeviceCodeLoginFlows();
    }
  });

  // ── P1-3G: Unified effort downgrade + Responses/Chat negative-cache terminal gates ──
  it("P1-3G: effort downgrade is unified, terminal checkers are strict, and incomplete/empty/length retries never poison negative cache", async () => {
    // 1) Unified nearest-lower-rank effort downgrade
    assert.equal(normEffort({ id: "m", effort: { supported_levels: ["medium", "high", "xhigh"] } }, "max"), "xhigh");
    assert.equal(resolveCodexReasoningEffort("max", ["medium", "high", "xhigh"]).effective, "xhigh");
    assert.equal(normEffort({ id: "m", effort: { supported_levels: ["low"] } }, "max"), "low");
    assert.equal(normEffort({ id: "m", effort: { supported_levels: ["high", "xhigh"] } }, "low"), null);

    // 2) Strict Responses JSON & SSE terminal checkers
    assert.equal(isCompletedResponsesJson({}), false);
    assert.equal(isCompletedResponsesJson({ id: "r1", status: "incomplete" }), false);
    assert.equal(isCompletedResponsesJson({ id: "r1", status: "completed" }), true);

    const tEof = createResponsesSseTermTracker();
    tEof.push('event: response.created\ndata: {"type":"response.created","response":{"id":"r1"}}\n\n');
    tEof.finish();
    assert.equal(tEof.canCommit(), false, "response.created + EOF must NOT count as completed");

    const tFail = createResponsesSseTermTracker();
    tFail.push('data: {"type":"respo');
    tFail.push('nse.failed","response":{"id":"r2","status":"failed"}}\n\n');
    tFail.finish();
    assert.equal(tFail.canCommit(), false, "split-chunk response.failed must NOT count as completed");

    const tOk = createResponsesSseTermTracker();
    tOk.push('data: {"type":"respo');
    tOk.push('nse.completed","response":{"id":"r3","status":"completed"}}\n\n');
    tOk.finish();
    assert.equal(tOk.canCommit(), true, "split-chunk response.completed must count as completed");

    // 3) Real loopback proxy negative-cache tests (Responses SSE EOF, Responses 200 {}, Chat length)
    const runProxyCase = async ({ name, wireApi, stream, respondRetry }) => {
      const seenEfforts = [];
      let n = 0;
      const upstream = http.createServer(async (req, res) => {
        const bufs = [];
        for await (const c of req) bufs.push(c);
        const body = JSON.parse(Buffer.concat(bufs).toString("utf8"));
        const eff = wireApi === "responses" ? body?.reasoning?.effort : body?.reasoning_effort;
        seenEfforts.push(eff);
        n++;
        if (n === 1) {
          res.writeHead(400, { "content-type": "application/json" });
          res.end(JSON.stringify({ error: { message: "invalid reasoning.effort value max" } }));
          return;
        }
        if (n === 2) {
          respondRetry(res);
          return;
        }
        res.writeHead(200, { "content-type": "application/json" });
        if (wireApi === "responses") {
          res.end(JSON.stringify({ id: "resp-ok", status: "completed", output: [{ type: "message", role: "assistant", content: [{ type: "output_text", text: "ok" }] }] }));
        } else {
          res.end(JSON.stringify({ id: "chat-ok", choices: [{ index: 0, finish_reason: "stop", message: { role: "assistant", content: "ok" } }] }));
        }
      });
      await new Promise((r) => upstream.listen(0, "127.0.0.1", r));
      const port = upstream.address().port;
      const baseUrl = `http://127.0.0.1:${port}/v1`;
      clearResponsesFallbackCache(baseUrl);
      const pid = `s42-neg-${name}`;
      try {
        const ingress = await ensureCodexIngress({
          providerId: pid,
          baseUrl,
          apiKey: "sk-test",
          wireApi,
          model: "demo-m",
          allowLoopback: true,
        });
        const payload = JSON.stringify({
          model: "demo-m",
          stream,
          input: "hello",
          reasoning: { effort: "max" },
        });
        const r1 = await fetch(`${ingress.baseUrl}/responses`, {
          method: "POST",
          headers: { "content-type": "application/json", authorization: `Bearer ${ingress.token}` },
          body: payload,
        });
        await r1.text();
        // Second client request must STILL start with "max" (not poisoned by incomplete retry!)
        const r2 = await fetch(`${ingress.baseUrl}/responses`, {
          method: "POST",
          headers: { "content-type": "application/json", authorization: `Bearer ${ingress.token}` },
          body: JSON.stringify({ model: "demo-m", stream: false, input: "second", reasoning: { effort: "max" } }),
        });
        await r2.text();
        assert.deepEqual(seenEfforts, ["max", "xhigh", "max"], `${name}: incomplete retry must NOT poison effort negative cache`);
      } finally {
        await closeCodexIngress(pid, { immediate: true }).catch(() => {});
        clearResponsesFallbackCache(baseUrl);
        await new Promise((r) => upstream.close(r));
      }
    };

    await runProxyCase({
      name: "resp-sse-eof",
      wireApi: "responses",
      stream: true,
      respondRetry: (res) => {
        res.writeHead(200, { "content-type": "text/event-stream" });
        res.end('event: response.created\ndata: {"type":"response.created","response":{"id":"r1"}}\n\n');
      },
    });
    await runProxyCase({
      name: "resp-json-empty",
      wireApi: "responses",
      stream: false,
      respondRetry: (res) => {
        res.writeHead(200, { "content-type": "application/json" });
        res.end("{}");
      },
    });
    await runProxyCase({
      name: "chat-length",
      wireApi: "chat",
      stream: false,
      respondRetry: (res) => {
        res.writeHead(200, { "content-type": "application/json" });
        res.end(JSON.stringify({
          id: "chat-len",
          choices: [{ index: 0, finish_reason: "length", message: { role: "assistant", content: "cut off" } }],
        }));
      },
    });
  });

  // ── P1-4I: Multi-custom provider strict ID validation, rename metadata preservation & atomic mirror rollback ──
  it("P1-4I: rejects unregistered/unknown IDs, preserves model metadata on rename, and rolls back on credential mirror write failure", () => {
    const tmp = mkTmp("s42-p14i-");
    try {
      const home = path.join(tmp, "home");
      const ws = path.join(tmp, "ws");
      fs.mkdirSync(home, { recursive: true });
      fs.mkdirSync(ws, { recursive: true });
      const script = `
        import assert from "node:assert/strict";
        import fs from "node:fs";
        import path from "node:path";
        import { Readable } from "node:stream";
        import { CFG } from ${JSON.stringify(path.join(REPO_ROOT, "gateway", "gw", "config.mjs"))};
        import { bindEnginePorts } from ${JSON.stringify(path.join(REPO_ROOT, "gateway", "gw", "engine-port.mjs"))};
        import { CODEX_ENGINE_PORTS } from ${JSON.stringify(path.join(REPO_ROOT, "gateway", "gw", "engine-codex-adapter.mjs"))};
        import { loadCodexApiCredentials } from ${JSON.stringify(path.join(REPO_ROOT, "gateway", "gw", "codex-auth.mjs"))};
        import { PROVIDERS_CFG, deleteProvider, providerById, upsertProvider } from ${JSON.stringify(path.join(REPO_ROOT, "gateway", "gw", "providers.mjs"))};
        import { handleCodexProviderSave } from ${JSON.stringify(path.join(REPO_ROOT, "gateway", "gw", "codex-routes-provider.mjs"))};
        bindEnginePorts(CODEX_ENGINE_PORTS);
        async function callSave(body) {
          const raw = JSON.stringify(body);
          const req = Readable.from([Buffer.from(raw, "utf8")]);
          req.method = "POST"; req.url = "/api/codex/provider/save"; req.headers = { "content-type": "application/json" };
          let status = 200, out = "";
          const res = {
            setHeader() {},
            writeHead(c) { status = c; },
            end(ch = "") { out += String(ch || ""); },
          };
          await handleCodexProviderSave(req, res);
          return { status, json: out ? JSON.parse(out) : null };
        }
        // 1) Unregistered ID -> 400; nonexistent dynamic ID -> 404
        const r400 = await callSave({ id: "codex-unregistered-fake", baseUrl: "http://127.0.0.1:18080/v1", apiKey: "sk-1" });
        assert.equal(r400.status, 400);
        const r404 = await callSave({ id: "codex-custom-999", baseUrl: "http://127.0.0.1:18080/v1", apiKey: "sk-1" });
        assert.equal(r404.status, 404);

        // 2) Create dynamic provider with defaultModel + extraModels, then rename only { id, label }
        const created = await callSave({
          create: true,
          label: "Alpha API",
          baseUrl: "http://127.0.0.1:18081/v1",
          apiKey: "sk-alpha-1234",
          wireApi: "chat_completions",
          defaultModel: "deepseek-chat",
          extraModels: [{ id: "deepseek-reasoner" }],
        });
        assert.equal(created.status, 200);
        const createdId = created.json.id;
        assert.ok(createdId && createdId.startsWith("codex-custom-"));

        const renamed = await callSave({ id: createdId, label: "Alpha Renamed" });
        assert.equal(renamed.status, 200);
        const provAfter = providerById(createdId);
        assert.equal(provAfter.label, "Alpha Renamed");
        assert.equal(provAfter.defaultModel, "deepseek-chat");
        assert.ok(Array.isArray(provAfter.extraModels) && provAfter.extraModels.some((m) => (typeof m === "string" ? m : m?.id) === "deepseek-reasoner"));
        const credAfter = loadCodexApiCredentials({ providerId: createdId });
        assert.equal(credAfter?.defaultModel, "deepseek-chat", "rename must preserve defaultModel in api-providers.json");
        assert.ok(Array.isArray(credAfter?.extraModels) && credAfter.extraModels.some((m) => (typeof m === "string" ? m : m?.id) === "deepseek-reasoner"), "rename must preserve extraModels in api-providers.json");

        // 3) Read-only ~/.codex causes create rollback (no ghost) and delete failure (kept)
        if (typeof process.getuid === "function" && process.getuid() !== 0) {
          const codexDir = path.join(CFG.home, ".codex");
          fs.mkdirSync(codexDir, { recursive: true });
          fs.chmodSync(codexDir, 0o500);
          try {
            const beforeIds = Object.keys(PROVIDERS_CFG.providers || {}).sort();
            const failCreate = upsertProvider("", {
              create: true,
              label: "Ghost API",
              baseUrl: "http://127.0.0.1:18082/v1",
              apiKey: "sk-ghost-9999",
            });
            assert.ok(failCreate?.error, "create must fail when api-providers.json mirror cannot be written");
            const afterCreateIds = Object.keys(PROVIDERS_CFG.providers || {}).sort();
            assert.deepEqual(afterCreateIds, beforeIds, "failed create must roll back ccapp-providers.json without ghost entry");

            const failDel = await deleteProvider(createdId);
            assert.ok(failDel?.error, "delete must fail when api-providers.json mirror cannot be updated");
            assert.ok(providerById(createdId), "failed delete must preserve provider in ccapp-providers.json");
          } finally {
            fs.chmodSync(codexDir, 0o700);
          }
        }
        await deleteProvider(createdId);
      `;
      execFileSync(process.execPath, ["--input-type=module", "-e", script], {
        env: isolatedSubprocessEnv({
          HOME: home,
          CCAPP_HOME: home,
          CCAPP_WORKSPACE: ws,
          CCAPP_ENGINE: "codex",
          CCAPP_TEST: "1",
        }),
        stdio: "pipe",
      });
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  // ── P1-5 Plan interleaved revision & P2-1 Long Plan copy truncation ──
  it("P1-5 & P2-1: interleaved plan revision removes stale OLD-A in events and live ui-blocks, and >60,000-char plan sets copyTextTruncated in live and history", () => {
    // 1) codex-events.mjs interleaved plan revision
    const evState = createCodexEventState({ threadId: "thr-plan" });
    const emitted = [];
    const emit = (ev) => emitted.push(ev);

    translateCodexNotification("item/plan/delta", { itemId: "p1", delta: "OLD-A" }, evState, emit);
    translateCodexNotification("item/agentMessage/delta", { itemId: "a1", delta: "MID" }, evState, emit);
    translateCodexNotification("item/plan/delta", { itemId: "p1", delta: "OLD-B" }, evState, emit);
    translateCodexNotification("item/completed", {
      item: { id: "p1", type: "plan", text: "NEW" },
    }, evState, emit);

    const joinedSegs = evState.segments.map((s) => s.text || "").join("\n");
    assert.ok(joinedSegs.includes("MID"), "MID text must remain");
    assert.ok(joinedSegs.includes("NEW"), "revised NEW plan must be present");
    assert.equal(joinedSegs.includes("OLD-A"), false, "stale OLD-A segment must be dropped from evState.segments");
    assert.equal(joinedSegs.includes("OLD-B"), false, "stale OLD-B segment must be dropped from evState.segments");

    // 2) Live ui-blocks.js reducer + applyNativePatch on the exact emitted events
    const liveSt = uiBlocks.createLiveTurnState("sess-plan-live");
    let doc = { schemaEpoch: 1, blocks: [] };
    const feed = (ev) => {
      for (const patch of uiBlocks.reduceLiveEvent(liveSt, ev)) {
        doc = uiBlocks.applyNativePatch(doc, patch);
      }
    };
    feed({ type: "run_start", sessionId: "sess-plan-live", msgId: "m1" });
    for (const ev of emitted) feed(ev);
    feed({ type: "run_end", sessionId: "sess-plan-live" });

    const renderedText = doc.blocks
      .filter((b) => b.type === "paragraph" || b.type === "heading" || b.type === "markdown" || b.type === "text")
      .map((b) => String(b.markdown || b.text || ""))
      .join("\n");
    assert.ok(renderedText.includes("MID"), "live UI blocks must keep MID");
    assert.ok(renderedText.includes("NEW"), "live UI blocks must show revised NEW plan");
    assert.equal(renderedText.includes("OLD-A"), false, "live UI blocks must NOT leave stale OLD-A");
    assert.equal(renderedText.includes("OLD-B"), false, "live UI blocks must NOT leave stale OLD-B");

    const footer = doc.blocks.find((b) => b.type === "msg_footer");
    assert.ok(footer, "live footer must be emitted");
    assert.ok(footer.copyText.includes("MID") && footer.copyText.includes("NEW"));
    assert.equal(footer.copyText.includes("OLD-A"), false, "live footer copyText must NOT contain stale OLD-A");
    assert.equal(footer.copyText.includes("OLD-B"), false, "live footer copyText must NOT contain stale OLD-B");
    assert.equal(Boolean(footer.copyTextTruncated), false);

    // 3) >60,000-char Plan truncation flag in BOTH live reducer and history itemsToBlocks
    const longPlan = "P".repeat(65_000);
    const longSt = uiBlocks.createLiveTurnState("sess-plan-long");
    let longDoc = { schemaEpoch: 1, blocks: [] };
    const feedLong = (ev) => {
      for (const patch of uiBlocks.reduceLiveEvent(longSt, ev)) {
        longDoc = uiBlocks.applyNativePatch(longDoc, patch);
      }
    };
    feedLong({ type: "run_start", sessionId: "sess-plan-long", msgId: "m-long" });
    feedLong({ type: "plan", itemId: "p-long", text: longPlan, final: true });
    feedLong({ type: "run_end", sessionId: "sess-plan-long" });

    const liveLongFooter = longDoc.blocks.find((b) => b.type === "msg_footer");
    assert.ok(liveLongFooter);
    assert.equal(liveLongFooter.copyText.length, 60_000);
    assert.equal(liveLongFooter.copyTextTruncated, true, "live footer must mark copyTextTruncated: true");

    const histRes = uiBlocks.itemsToBlocks([
      { role: "assistant", id: "h-long", text: longPlan },
    ]);
    const histBlocks = Array.isArray(histRes) ? histRes : (histRes?.blocks || []);
    const histLongFooter = histBlocks.find((b) => b.type === "msg_footer");
    assert.ok(histLongFooter);
    assert.equal(histLongFooter.copyText.length, 60_000);
    assert.equal(histLongFooter.copyTextTruncated, true, "history footer must mark copyTextTruncated: true");
  });
});
