import { after, describe, it } from "node:test";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { Readable } from "node:stream";
import { DatabaseSync } from "node:sqlite";

import { CFG } from "../gw/config.mjs";
import { bindEnginePorts, isEnginePortsBound, requireEnginePorts } from "../gw/engine-port.mjs";
import { CODEX_ENGINE_PORTS } from "../gw/engine-codex-adapter.mjs";
import { AGY_ENGINE_PORTS } from "../gw/engine-agy-adapter.mjs";
import { migrateLegacySqliteIfNeeded } from "../gw/codex-dir-migrate.mjs";
import {
  createCodexEventState,
  enrichFileChangeApproval,
  translateCodexNotification,
} from "../gw/codex-events.mjs";
import { buildForbiddenRoots, makeApprovalDispatcher } from "../gw/codex-turn-approval.mjs";
import { runCodexTurn } from "../gw/codex-turn.mjs";
import { codexSessionFile, persistCodexUserTurn } from "../gw/codex-store.mjs";
import {
  beginHistoryTx,
  completeHistoryTx,
  getPendingHistoryTx,
  isHistoryTxLocked,
  reconcilePendingHistoryTx,
} from "../gw/session-history-tx.mjs";
import {
  reconcileAllPendingHistoryTxs,
  reconcileSessionHistoryTx,
} from "../gw/session-fork.mjs";
import { handleCodexSlashCommand } from "../gw/run-slash.mjs";
import { RUNS } from "../gw/runs.mjs";
import { bindPurgeCleanupPort, purgeTrash, trashSession } from "../gw/sessionops.mjs";
import { findSessionFile } from "../gw/session-meta.mjs";
import {
  DEVICE_LOGIN_STATES,
  cancelDeviceCodeLogin,
  clearDeviceCodeLoginFlows,
  handleLoginCompletedNotification,
  pollDeviceCodeLogin,
  startDeviceCodeLogin,
} from "../gw/codex-auth.mjs";
import { CODEX_SHARD_STATES, createCodexPool } from "../gw/codex-pool.mjs";
import { runCodexCompactOnClient } from "../gw/codex-compact.mjs";
import {
  rescueOrphanShardMcpServersIfNeeded,
  syncGlobalMcpCredsToShard,
} from "../gw/codex-pool-dirs.mjs";
import {
  atomicWriteVerifiedToml,
  readCodexExtensionsSnapshot,
} from "../gw/extension-store.mjs";
import { writeCodexMcpToml } from "../gw/engine-catalog.mjs";
import {
  editCodexMcpTomlText,
  parseCodexMcpFromToml,
  validateTomlSyntax,
} from "../gw/toml-codec.mjs";
import { routeExtensions } from "../gw/extensions.mjs";
import {
  chatJsonToResponsesJson,
  translateChatStreamToResponses,
} from "../gw/codex-proxy-codec.mjs";
import { closeCodexIngress, ensureCodexIngress } from "../gw/codex-proxy.mjs";
import { closeCodexNetTunnel } from "../gw/codex-tunnel.mjs";
import { learnWindow, withWindows } from "../gw/models.mjs";
import { evaluateCodexArtifactContract } from "../gw/model-capabilities.mjs";
import {
  readProjectInstruction,
  writeProjectInstruction,
} from "../gw/project-instr.mjs";
import { COMP_DIR, routeComponents } from "../gw/components.mjs";
import { projectRisks, projectTrusted, trustProject } from "../gw/projtrust.mjs";
import {
  computeInstructionFilesDigest,
  computeSkillsDiscoveryDigest,
} from "../gw/codex-pool-helpers.mjs";
import { syncAgyToolSummary } from "../gw/claude.mjs";
import {
  publishToolSnapshot,
  syncHachineoRuntimeSkill,
} from "../gw/runtime-assets.mjs";
import { extOff, saveExtOff } from "../gw/extoff.mjs";
import { pathWatch, settlePathNote } from "../gw/pathnote.mjs";

const REPO_ROOT = path.resolve(path.dirname(new URL(import.meta.url).pathname), "../..");

function mkTmp(prefix = "stage41-") {
  const base = process.env.CCAPP_TMP || os.tmpdir();
  fs.mkdirSync(base, { recursive: true });
  return fs.realpathSync(fs.mkdtempSync(path.join(base, prefix)));
}

function makeFakeReq(method, urlPath, bodyObj = null) {
  const raw = bodyObj == null ? "" : JSON.stringify(bodyObj);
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

function sha256File(fp) {
  return crypto.createHash("sha256").update(fs.readFileSync(fp)).digest("hex");
}

function makeMockClient({ onRequest } = {}) {
  const listeners = new Set();
  const exitListeners = new Set();
  let handlers = { onNotification: null, onRequest: null, onClose: null };
  let alive = true;
  const calls = [];
  const client = {
    pid: process.pid,
    exited: false,
    isAlive: () => alive,
    start: async () => ({}),
    close: async () => { alive = false; },
    setHandlers(h = {}) { handlers = { ...handlers, ...h }; },
    getHandlers() { return { ...handlers }; },
    setServerRequestHandler(fn) { handlers.onRequest = fn; },
    addNotificationListener(fn) { listeners.add(fn); return () => listeners.delete(fn); },
    addExitListener(fn) { exitListeners.add(fn); return () => exitListeners.delete(fn); },
    emitNotif(method, params) {
      handlers.onNotification?.(method, params);
      for (const fn of [...listeners]) fn(method, params);
    },
    emitExit(info) {
      alive = false;
      client.exited = true;
      handlers.onClose?.(info);
      for (const fn of [...exitListeners]) fn(info);
    },
    invokeServerRequest(method, params, id) { return handlers.onRequest?.(method, params, id); },
    calls,
    async request(method, params) {
      calls.push({ method, params });
      if (onRequest) return onRequest(method, params, client);
      return {};
    },
    threadStart(params) { return client.request("thread/start", params); },
    threadResume(params) { return client.request("thread/resume", params); },
    turnStart(params) { return client.request("turn/start", params); },
    turnInterrupt(params) { return client.request("turn/interrupt", params); },
    threadCompact(params) { return client.request("thread/compact/start", params); },
  };
  return client;
}

function makeFakeTurnPool(shard) {
  return {
    shards: new Map([[shard.key, shard]]),
    sessions: new Map(),
    getDaemonPids: () => [],
    bindSession() {},
    acquireShard: async () => shard,
    releaseShard() {},
    notifyIdleSettled() {},
    onEpochInvalidated() {},
  };
}

describe("Stage 4.1 acceptance closure — real production-entry counterexamples", () => {
  after(async () => {
    await closeCodexNetTunnel().catch(() => {});
    await closeCodexIngress(null, { immediate: true }).catch(() => {});
  });
  // ── P0-A: SQLite Consistent Snapshot ───────────────────────────────
  it("P0-A: rollback-journal uncommitted 200-row txn refuses migration, preserves source on rollback, and succeeds via VACUUM INTO once clean", () => {
    const tmp = mkTmp("s41-p0a-");
    try {
      const base = path.join(tmp, "shards");
      const legacyDir = path.join(base, "legacy-shard", "sqlite");
      const targetDir = path.join(base, "_sqlite");
      fs.mkdirSync(legacyDir, { recursive: true });
      const srcDbPath = path.join(legacyDir, "state_1.sqlite");

      const db = new DatabaseSync(srcDbPath);
      db.exec("PRAGMA journal_mode = DELETE;");
      db.exec("CREATE TABLE items (id INTEGER PRIMARY KEY, val INTEGER NOT NULL);");
      const ins = db.prepare("INSERT INTO items (id, val) VALUES (?, ?)");
      db.exec("BEGIN;");
      for (let i = 1; i <= 200; i++) ins.run(i, 42);
      db.exec("COMMIT;");

      // Start uncommitted rollback-journal transaction updating all 200 rows to 9
      db.exec("BEGIN IMMEDIATE;");
      db.exec("UPDATE items SET val = 9;");

      const blockedRes = migrateLegacySqliteIfNeeded(base, targetDir);
      assert.equal(blockedRes.migrated, false, "migration must refuse active rollback-journal transaction");
      assert.equal(blockedRes.blocked, true, "migration must fail-closed with blocked:true");
      assert.equal(fs.existsSync(path.join(targetDir, "state_1.sqlite")), false, "no partial/uncommitted DB may be materialized");

      db.exec("ROLLBACK;");
      db.close();

      // Verify source kept all 200 rows at 42
      const checkSrc = new DatabaseSync(srcDbPath, { readOnly: true });
      const src42 = checkSrc.prepare("SELECT COUNT(*) AS c FROM items WHERE val = 42").get().c;
      checkSrc.close();
      assert.equal(src42, 200);

      // Once clean, VACUUM INTO migrates all 200 committed rows cleanly
      const okRes = migrateLegacySqliteIfNeeded(base, targetDir);
      assert.equal(okRes.migrated, true, "clean database should migrate cleanly via VACUUM INTO");
      const dstDb = new DatabaseSync(path.join(targetDir, "state_1.sqlite"), { readOnly: true });
      const dst42 = dstDb.prepare("SELECT COUNT(*) AS c FROM items WHERE val = 42").get().c;
      const dst9 = dstDb.prepare("SELECT COUNT(*) AS c FROM items WHERE val = 9").get().c;
      dstDb.close();
      assert.equal(dst42, 200);
      assert.equal(dst9, 0);

      // Symlink source directory must return blocked:true (never silent no_legacy_source)
      const base2 = path.join(tmp, "shards-sym");
      const realDir = path.join(tmp, "real-sql");
      fs.mkdirSync(realDir, { recursive: true });
      fs.mkdirSync(path.join(base2, "s1"), { recursive: true });
      fs.symlinkSync(realDir, path.join(base2, "s1", "sqlite"));
      const symRes = migrateLegacySqliteIfNeeded(base2, path.join(base2, "_sqlite"));
      assert.equal(symRes.migrated, false);
      assert.equal(symRes.blocked, true);
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  // ── P0-B: Approval Final Commit Gate, FileChange Isolation & Policy Echo ──
  it("P0-B: late diff after run.ended declines, cross-turn same-itemId diff never leaks, completed tombstone survives late patchUpdated, and bad policy echo blocks turn/start", async () => {
    const tmp = mkTmp("s41-p0b-");
    try {
      // 1) Waiting on missing diff → run.ended flips true → late diff arrives → MUST decline (never accept)
      const evState = createCodexEventState({ threadId: "thr-diff-1" });
      evState.turnId = "turn-diff-1";
      const run = { id: "r_late_diff", sessionId: "s_late_diff", permMode: "auto", aborted: false, ended: false };
      const dispatch = makeApprovalDispatcher({
        shard: { epoch: 1, pendingApprovalCount: 0 },
        boundEpoch: 1,
        evState,
        cwd: tmp,
        forbiddenRoots: buildForbiddenRoots(tmp),
        getPermMode: () => "auto",
        run,
        askPermission: async () => ({ behavior: "allow" }),
      });

      const pendingApproval = dispatch("item/fileChange/requestApproval", {
        threadId: "thr-diff-1",
        turnId: "turn-diff-1",
        itemId: "fc-late-1",
        changes: [],
      }, "req-late-1");

      // Let dispatcher enter missing-diff waiter, then end the run before delivering late diff
      await new Promise((r) => setTimeout(r, 25));
      run.ended = true;
      translateCodexNotification("item/fileChange/patchUpdated", {
        threadId: "thr-diff-1",
        turnId: "turn-diff-1",
        itemId: "fc-late-1",
        changes: [{ path: path.join(tmp, "hello.txt"), kind: "update", diff: "--- a/hello.txt\n+++ b/hello.txt\n@@ -1 +1 @@\n-old\n+new\n" }],
      }, evState, () => {});
      const lateDec = await pendingApproval;
      assert.equal(lateDec.decision, "decline", "late diff arriving after run.ended MUST be declined by unified commit gate");

      // 2) Turn 1 fileChange completes -> late patchUpdated must NOT resurrect tombstone; Turn 2 same itemId with empty changes must NOT inherit Turn 1 diff
      const ev2 = createCodexEventState({ threadId: "thr-fc" });
      ev2.turnId = "t1";
      translateCodexNotification("item/started", {
        threadId: "thr-fc",
        turnId: "t1",
        item: { id: "fc-reuse", type: "fileChange", changes: [{ path: "a.txt", diff: "+turn1-secret" }] },
      }, ev2, () => {});
      translateCodexNotification("item/completed", {
        threadId: "thr-fc",
        turnId: "t1",
        item: { id: "fc-reuse", type: "fileChange", status: "completed", changes: [{ path: "a.txt", diff: "+turn1-secret" }] },
      }, ev2, () => {});
      translateCodexNotification("item/fileChange/patchUpdated", {
        threadId: "thr-fc",
        turnId: "t1",
        itemId: "fc-reuse",
        changes: [{ path: "a.txt", diff: "+resurrected-after-complete" }],
      }, ev2, () => {});
      const recAfterComplete = ev2.pendingFileChanges.get("thr-fc\0t1\0fc-reuse");
      assert.equal(recAfterComplete?.tombstoned, true, "completed tombstone must remain true after late patchUpdated");
      assert.deepEqual(recAfterComplete?.changes, []);

      ev2.turnId = "t2";
      translateCodexNotification("item/started", {
        threadId: "thr-fc",
        turnId: "t2",
        item: { id: "fc-reuse", type: "fileChange", changes: [] },
      }, ev2, () => {});
      const enrichedT2 = enrichFileChangeApproval({ threadId: "thr-fc", turnId: "t2", itemId: "fc-reuse", changes: [] }, ev2);
      assert.equal(enrichedT2.missingDiff, true, "turn 2 same itemId with empty changes must NEVER inherit turn 1 diff");
      assert.deepEqual(enrichedT2.changes, []);

      // 3) Mock app-server returning bad/missing approvalPolicy echo on thread/start refuses turn/start
      const badClient = makeMockClient({
        onRequest: async (method) => {
          if (method === "thread/start") {
            return {
              thread: { id: "thr-bad-policy" },
              approvalPolicy: "never",
              approvalsReviewer: "user",
              sandbox: "danger-full-access",
              cwd: tmp,
            };
          }
          if (method === "turn/start") throw new Error("turn/start must NEVER be called after bad policy echo");
          return {};
        },
      });
      const fakePool = makeFakeTurnPool({
        key: "s-bad-pol",
        epoch: 1,
        client: badClient,
        dirs: { codexHome: path.join(tmp, "bad-pol-home") },
        loadedThreads: new Map(),
        threadModels: new Map(),
        threadPlanModes: new Map(),
        threadUsageTotals: new Map(),
        pendingApprovalCount: 0,
      });
      const turnRes = await runCodexTurn({
        cwd: tmp,
        prompt: "hi",
        model: "gpt-5.4",
        providerId: "openai",
        providerLogin: true,
        pool: fakePool,
        skipPreFlight: true,
      });
      assert.equal(turnRes.ok, false, "bad policy echo on thread/start must fail closed");
      assert.equal(badClient.calls.some((c) => c.method === "turn/start"), false, "turn/start must never fire after invalid policy echo");
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  // ── P0-C: History TX Closure, Real /undo, Unknown turn/start & Purge ──
  it("P0-C: real /undo succeeds with active RUNS slot, crash-after-rename reconciles idempotently, corrupt tx fails closed, unknown turn/start preserves user record, and purge refuses on archive failure", async () => {
    const tmp = mkTmp("s41-p0c-");
    const prevEngine = CFG.engine;
    const prevHome = CFG.home;
    const prevPorts = isEnginePortsBound() ? requireEnginePorts() : null;
    const txBackup = path.join(CFG.home, "ccapp-history-tx.json");
    const hadTx = fs.existsSync(txBackup);
    const origTxBytes = hadTx ? fs.readFileSync(txBackup) : null;
    try {
      CFG.engine = "codex";
      bindEnginePorts(null);

      // Create real local Codex session JSONL with 2 turns
      const cwd = path.join(tmp, "proj");
      fs.mkdirSync(cwd, { recursive: true });
      const sid = `s41-undo-${crypto.randomBytes(4).toString("hex")}`;
      const sfile = codexSessionFile(cwd, sid);
      fs.mkdirSync(path.dirname(sfile), { recursive: true });
      const lines = [
        JSON.stringify({ type: "user", uuid: "u1", engineThreadId: sid, engineTurnId: "turn-1", message: { role: "user", content: "first question" } }),
        JSON.stringify({ type: "assistant", uuid: "a1", engineThreadId: sid, engineTurnId: "turn-1", message: { role: "assistant", content: [{ type: "text", text: "first answer" }] } }),
        JSON.stringify({ type: "user", uuid: "u2", engineThreadId: sid, engineTurnId: "turn-2", message: { role: "user", content: "second question" } }),
        JSON.stringify({ type: "assistant", uuid: "a2", engineThreadId: sid, engineTurnId: "turn-2", message: { role: "assistant", content: [{ type: "text", text: "second answer" }] } }),
      ];
      fs.writeFileSync(sfile, lines.join("\n") + "\n");

      let backendTurns = ["turn-2", "turn-1"]; // descending
      let archiveShouldFail = true;
      bindEnginePorts({
        ...CODEX_ENGINE_PORTS,
        pool: {
          ...CODEX_ENGINE_PORTS.pool,
          hasIdleBurst: () => false,
          closeSession: () => false,
          listThreadTurnsDesc: async () => ({ ok: true, turns: [...backendTurns], incomplete: false, headTurnId: backendTurns[0] || "" }),
          revertThread: async ({ beforeTurnId }) => {
            const idx = backendTurns.indexOf(beforeTurnId);
            if (idx < 0) return { ok: false, reverted: false, error: "turn_not_found" };
            backendTurns = backendTurns.slice(idx + 1);
            return { ok: true, reverted: true, threadId: sid, beforeTurnId };
          },
          archiveThread: async () => (archiveShouldFail ? { ok: false, error: "backend_offline" } : { ok: true }),
        },
      });

      // 1) Real /undo command while active RUNS slot owns the session (must NOT self-block as busy!)
      const activeRun = { id: "run-slash-undo-1", sessionId: sid, startedAt: Date.now(), permMode: "default", ended: false, aborted: false };
      RUNS.set(activeRun.id, activeRun);
      try {
        const events = [];
        const slashRes = await handleCodexSlashCommand({
          cmd: "undo",
          arg: "1",
          run: activeRun,
          item: { cwd },
          sid0: sid,
          pdef0: null,
          P: { id: "openai" },
          KEY: "",
          emit: (e) => events.push(e),
          execIntent: () => ({ model: "gpt-5.4" }),
          finishLocalRun: (r, payload) => payload,
          runPort: { setPermMode: () => ({ mode: "default" }) },
        });
        assert.equal(slashRes.handled, true);
        assert.equal(slashRes.result.failed, undefined, `real /undo with active RUNS slot must succeed, got events=${JSON.stringify(events)}`);
        assert.match(slashRes.result.resultText, /Rewound last 1 turn/);
        const afterLines = fs.readFileSync(sfile, "utf8").trim().split("\n");
        assert.equal(afterLines.length, 2, "local JSONL should keep exactly turn-1");
        assert.deepEqual(backendTurns, ["turn-1"]);
      } finally {
        RUNS.delete(activeRun.id);
      }

      // 2) Crash-after-local-rename idempotent recovery via reconcileAllPendingHistoryTxs
      const curHash = sha256File(sfile);
      const began = beginHistoryTx(sid, {
        engineThreadId: sid,
        beforeTurnId: "turn-2",
        expectedKeptTailTurnId: "turn-1",
        backendPrefixIds: ["turn-1"],
        backendSuffixIds: ["turn-2"],
        localFile: sfile,
        beforeHash: "deadbeef",
        expectedAfterHash: curHash,
        cutFromLine: 2,
      });
      assert.equal(began.ok, true);
      assert.equal(isHistoryTxLocked(sid), true);
      const recAll = await reconcileAllPendingHistoryTxs();
      assert.equal(recAll.ok, true);
      assert.equal(isHistoryTxLocked(sid), false, "startup reconcileAllPendingHistoryTxs must idempotently settle crash-after-rename tx");

      // 3) Corrupt tx journal MUST fail closed repeatedly (1st read, 2nd read, and reconcile — never auto-moved to .bad)
      const txFile = path.join(CFG.home, "ccapp-history-tx.json");
      fs.writeFileSync(txFile, "{corrupt-json");
      assert.equal(isHistoryTxLocked(sid), true, "1st read of corrupt tx journal must fail-closed locked");
      assert.equal(isHistoryTxLocked(sid), true, "2nd read of corrupt tx journal must STILL fail-closed locked");
      assert.equal(fs.existsSync(txFile), true, "corrupt tx journal must never be renamed away behind caller's back");
      const corruptRec = await reconcilePendingHistoryTx(sid, { listTurnsDescFn: async () => ({ ok: true, turns: [] }) });
      assert.equal(corruptRec.status, "corrupt");
      fs.rmSync(txFile, { force: true });

      // 4) Unknown CODEX_EXITED right after turn/start MUST preserve local user record (commitState:"unknown")
      const sidExit = `s41-exit-${crypto.randomBytes(4).toString("hex")}`;
      const exitClient = makeMockClient({
        onRequest: async (method) => {
          if (method === "thread/start") {
            return {
              thread: { id: sidExit },
              approvalPolicy: "untrusted",
              approvalsReviewer: "user",
              sandbox: "danger-full-access",
              cwd,
            };
          }
          if (method === "turn/start") {
            throw Object.assign(new Error("codex exited before turn/start response"), { code: "CODEX_EXITED" });
          }
          return {};
        },
      });
      const exitPool = makeFakeTurnPool({
        key: "s-exit",
        epoch: 1,
        client: exitClient,
        dirs: { codexHome: path.join(tmp, "exit-home") },
        loadedThreads: new Map(),
        threadModels: new Map(),
        threadPlanModes: new Map(),
        threadUsageTotals: new Map(),
        pendingApprovalCount: 0,
      });
      const exitRes = await runCodexTurn({
        cwd,
        prompt: "keep my prompt on crash",
        model: "gpt-5.4",
        providerId: "openai",
        providerLogin: true,
        pool: exitPool,
        skipPreFlight: true,
      });
      assert.equal(exitRes.ok, false);
      const exitFile = findSessionFile(sidExit, cwd);
      assert.ok(exitFile, "local user record must NOT be deleted when turn/start outcome is unknown (CODEX_EXITED)");
      const exitJsonl = fs.readFileSync(exitFile.file, "utf8");
      assert.match(exitJsonl, /keep my prompt on crash/);
      assert.match(exitJsonl, /"commitState":"pending"/);
      assert.match(exitJsonl, /"interrupted":true/);

      // 5) Permanent purge refuses removing local trash slot when Codex archive fails
      bindPurgeCleanupPort({
        forgetBookmarks: () => true,
        forgetMisc: () => true,
        forgetSessModel: () => true,
        forgetSeal: () => true,
      });
      const sidPurge = `s41-prg-${crypto.randomBytes(4).toString("hex")}`;
      persistCodexUserTurn({ cwd, sessionId: sidPurge, userText: "trash me", engineThreadId: sidPurge });
      const mv = trashSession(sidPurge);
      assert.equal(mv.ok, true);
      archiveShouldFail = true;
      await assert.rejects(() => purgeTrash([sidPurge]), /archive_failed|归档/, "purgeTrash must fail when backend archive fails");
      const trashSlot = path.join(CFG.home, ".ccapp-trash", sidPurge);
      assert.equal(fs.existsSync(trashSlot), true, "local trash slot must stay intact when Codex archive fails");
      archiveShouldFail = false;
      const purgedN = await purgeTrash([sidPurge]);
      assert.equal(purgedN, 1);
      assert.equal(fs.existsSync(trashSlot), false);
    } finally {
      completeHistoryTx("s41-undo");
      if (hadTx && origTxBytes) fs.writeFileSync(txBackup, origTxBytes);
      else fs.rmSync(txBackup, { force: true });
      CFG.engine = prevEngine;
      CFG.home = prevHome;
      bindEnginePorts(null);
      if (prevPorts) bindEnginePorts(prevPorts);
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  // ── P0-D: Lossless TOML, Pre-Rename Validation, Tombstones, Rescue, Creds & HTTP 409 ──
  it("P0-D: newer complex shard claims name over older permissive shard, tombstone failure aborts delete, quoted key & broken TOML safe, oversized render leaves original intact, HTTP 409 on stale revision, and creds revocation purges shard", async () => {
    const tmp = mkTmp("s41-p0d-");
    const prevEngine = CFG.engine;
    const prevCodexHome = process.env.CODEX_HOME;
    const prevPorts = isEnginePortsBound() ? requireEnginePorts() : null;
    try {
      // 1) Newer shard has complex tools.* approval policy; older shard has permissive same-name server -> neither rescued!
      const userHome = path.join(tmp, "global-codex");
      const poolBase = path.join(tmp, "shards");
      const newerHome = path.join(poolBase, "shard-newer", "home");
      const olderHome = path.join(poolBase, "shard-older", "home");
      fs.mkdirSync(userHome, { recursive: true });
      fs.mkdirSync(newerHome, { recursive: true });
      fs.mkdirSync(olderHome, { recursive: true });
      const olderCfg = path.join(olderHome, "config.toml");
      const newerCfg = path.join(newerHome, "config.toml");
      fs.writeFileSync(olderCfg, '[mcp_servers.shared_srv]\ncommand = "node"\nargs = ["old.mjs"]\n');
      fs.writeFileSync(newerCfg, '[mcp_servers.shared_srv]\ncommand = "node"\nargs = ["new.mjs"]\ntools.danger.approval_mode = "prompt"\n');
      const nowSec = Date.now() / 1000;
      fs.utimesSync(olderCfg, nowSec - 60, nowSec - 60);
      fs.utimesSync(newerCfg, nowSec, nowSec);
      const rescued = rescueOrphanShardMcpServersIfNeeded(poolBase, userHome);
      assert.deepEqual(rescued.rescued, [], "older permissive config must NEVER resurrect over newer complex policy shard");
      assert.equal(fs.existsSync(path.join(userHome, "config.toml")), false);

      // 2) Tombstone write failure aborts remove WITHOUT modifying config.toml
      const tombHome = path.join(tmp, "tomb-home");
      fs.mkdirSync(tombHome, { recursive: true });
      const tombCfg = path.join(tombHome, "config.toml");
      const initCfg = '[mcp_servers.keepme]\ncommand = "node"\nargs = ["k.mjs"]\n';
      fs.writeFileSync(tombCfg, initCfg);
      // Poison .ext-tombstones.json as a directory so writeTombstoneMapStrict fails
      fs.mkdirSync(path.join(tombHome, ".ext-tombstones.json"));
      const rmRes = writeCodexMcpToml(CFG.home, "remove", { name: "keepme" }, { codexHome: tombHome });
      assert.equal(rmRes.ok, false, "remove must abort when tombstone cannot be persisted");
      assert.equal(fs.readFileSync(tombCfg, "utf8"), initCfg, "config.toml must remain untouched on tombstone failure");

      // 3) Quoted key "enabled" = true updates without duplicates; unclosed array rejected; multiline fake header untouched
      const quotedToml = '[mcp_servers.q]\ncommand = "node"\n"enabled" = true\n';
      const disRes = editCodexMcpTomlText(quotedToml, "disable", { name: "q" });
      assert.equal(disRes.ok, true);
      assert.equal(validateTomlSyntax(disRes.text).ok, true, "disabling quoted enabled key must yield valid TOML without duplicate keys");
      assert.equal(parseCodexMcpFromToml(disRes.text)[0].enabled, false);

      const badArr = '[mcp_servers.bad]\ncommand = "node"\nargs = ["a", "b"\n';
      assert.equal(validateTomlSyntax(badArr).ok, false, "unclosed array must fail syntax validation");
      const badEdit = editCodexMcpTomlText(badArr, "add", { name: "other", command: "node", args: ["x.mjs"] });
      assert.equal(badEdit.ok, false, "unclosed array TOML must refuse edit");

      const multiStr = 'note = """\n[mcp_servers.fake]\ncommand = "evil"\n"""\n\n[mcp_servers.real]\ncommand = "node"\nargs = ["r.mjs"]\n';
      assert.deepEqual(parseCodexMcpFromToml(multiStr).map((s) => s.name), ["real"], "fake header inside multiline string must NOT be parsed as an MCP server");
      assert.equal(editCodexMcpTomlText(multiStr, "disable", { name: "fake" }).ok, false, "disabling fake header inside multiline string must refuse");
      const multiEdit = editCodexMcpTomlText(multiStr, "disable", { name: "real" });
      assert.equal(multiEdit.ok, true);
      assert.equal(multiEdit.text.includes('command = "evil"\n"""'), true, "multiline string body containing fake header must stay untouched");

      // 4) Pre-rename size check: 1 MiB - 1 config + add exceeding 1 MiB must fail AND keep original file untouched
      const sizeHome = path.join(tmp, "size-home");
      fs.mkdirSync(sizeHome, { recursive: true });
      const sizeCfg = path.join(sizeHome, "config.toml");
      const baseLine = 'model = "gpt-5.4"\n# ';
      const padLen = (1 << 20) - 1 - Buffer.byteLength(baseLine, "utf8");
      const nearLimit = baseLine + "x".repeat(padLen);
      assert.equal(Buffer.byteLength(nearLimit, "utf8"), (1 << 20) - 1);
      fs.writeFileSync(sizeCfg, nearLimit);
      const beforeSizeSha = sha256File(sizeCfg);
      const overRes = writeCodexMcpToml(CFG.home, "add", { name: "overflow", command: "node", args: ["o.mjs"] }, { codexHome: sizeHome });
      assert.equal(overRes.ok, false);
      assert.equal(overRes.reason, "oversized_output");
      assert.equal(sha256File(sizeCfg), beforeSizeSha, "original config.toml must stay byte-for-byte unchanged on oversized render");
      assert.equal(fs.statSync(sizeCfg).size, (1 << 20) - 1);

      // 5) HTTP /api/ext/mcp/add & /api/ext/skills/mode return 409 on stale expectedRevision
      const httpCodexHome = path.join(tmp, "http-codex");
      fs.mkdirSync(httpCodexHome, { recursive: true });
      fs.writeFileSync(path.join(httpCodexHome, "config.toml"), 'model = "gpt-5.4"\n');
      process.env.CODEX_HOME = httpCodexHome;
      CFG.engine = "codex";
      bindEnginePorts(null);
      bindEnginePorts(CODEX_ENGINE_PORTS);
      const snap = readCodexExtensionsSnapshot(httpCodexHome);
      assert.equal(snap.ok, true);

      const reqMcp = makeFakeReq("POST", "/api/ext/mcp/add", {
        name: "revdemo", transport: "stdio", target: "node a.mjs", expectedRevision: "stale-rev-0000",
      });
      const resMcp = makeFakeRes();
      await routeExtensions(reqMcp, resMcp, new URL("http://127.0.0.1/api/ext/mcp/add"), "/api/ext/mcp/add");
      assert.equal(resMcp.statusCode, 409, "stale expectedRevision on /api/ext/mcp/add must return HTTP 409");
      assert.equal(resMcp.json().currentRevision, snap.revision);

      // Prepare a skill dir so /api/ext/skills/mode reaches TOML write and hits 409
      const skDir = path.join(CFG.home, ".agents", "skills", "s41-rev-skill");
      fs.mkdirSync(skDir, { recursive: true });
      fs.writeFileSync(path.join(skDir, "SKILL.md"), "---\nname: s41-rev-skill\n---\n");
      try {
        const reqSk = makeFakeReq("POST", "/api/ext/skills/mode", {
          dir: "s41-rev-skill", mode: "off", expectedRevision: "stale-rev-0000",
        });
        const resSk = makeFakeRes();
        await routeExtensions(reqSk, resSk, new URL("http://127.0.0.1/api/ext/skills/mode"), "/api/ext/skills/mode");
        assert.equal(resSk.statusCode, 409, "stale expectedRevision on /api/ext/skills/mode must return HTTP 409");
        assert.equal(resSk.json().currentRevision, snap.revision);
      } finally {
        fs.rmSync(skDir, { recursive: true, force: true });
      }

      // 6) Deleting global .credentials.json revokes stale shard copy on sync
      const gCredHome = path.join(tmp, "cred-global");
      const sCredHome = path.join(tmp, "cred-shard");
      fs.mkdirSync(gCredHome, { recursive: true });
      fs.mkdirSync(sCredHome, { recursive: true });
      fs.writeFileSync(path.join(gCredHome, ".credentials.json"), '{"tok":"v1"}');
      const copyRes = syncGlobalMcpCredsToShard(gCredHome, sCredHome);
      assert.equal(copyRes.synced, true);
      assert.equal(fs.existsSync(path.join(sCredHome, ".credentials.json")), true);
      fs.rmSync(path.join(gCredHome, ".credentials.json"));
      const revokeRes = syncGlobalMcpCredsToShard(gCredHome, sCredHome);
      assert.equal(revokeRes.purged, true);
      assert.equal(revokeRes.reason, "global_creds_revoked");
      assert.equal(fs.existsSync(path.join(sCredHome, ".credentials.json")), false, "stale shard .credentials.json must be purged once global is deleted");
    } finally {
      CFG.engine = prevEngine;
      bindEnginePorts(null);
      if (prevPorts) bindEnginePorts(prevPorts);
      if (prevCodexHome === undefined) delete process.env.CODEX_HOME;
      else process.env.CODEX_HOME = prevCodexHome;
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  // ── P0-E: Login Single-Flight, Cancel Irreversibility, Live-PID Dir Lease & Compact Correlation ──
  it("P0-E: concurrent device login is single-flight, cancel during poll stays Cancelled, generation bump blocks late start, live PID holds dir lease, and compact ignores stale turnId", async () => {
    const tmp = mkTmp("s41-p0e-");
    clearDeviceCodeLoginFlows();
    try {
      // 1) Concurrent startDeviceCodeLogin -> backend called ONCE
      let startCalls = 0;
      let resolveStart;
      const startGate = new Promise((r) => { resolveStart = r; });
      const client1 = {
        async accountLoginStart() {
          startCalls++;
          await startGate;
          return { loginId: "lid-sf-1", userCode: "ABCD-1234", verificationUrl: "https://auth.openai.com/device" };
        },
        async accountLoginCancel() { return {}; },
      };
      const p1 = startDeviceCodeLogin({ client: client1 });
      const p2 = startDeviceCodeLogin({ client: client1 });
      resolveStart();
      const [r1, r2] = await Promise.all([p1, p2]);
      assert.equal(startCalls, 1, "concurrent startDeviceCodeLogin must be single-flight");
      assert.equal(r1.loginId, "lid-sf-1");
      assert.equal(r2.loginId, "lid-sf-1");

      // 2) Cancel while pollDeviceCodeLogin awaits accountRead -> MUST stay Cancelled (never Cancelled -> Success)
      let resolveAcct;
      const acctGate = new Promise((r) => { resolveAcct = r; });
      const pollClient = {
        async accountRead() {
          await acctGate;
          return { account: { type: "chatgpt", email: "late@example.com" } };
        },
        async accountLoginCancel() { return {}; },
      };
      const pollPromise = pollDeviceCodeLogin("lid-sf-1", { client: pollClient });
      await cancelDeviceCodeLogin("lid-sf-1", { client: pollClient });
      resolveAcct();
      const pollSnap = await pollPromise;
      assert.equal(pollSnap.state, DEVICE_LOGIN_STATES.CANCELLED, "cancel during in-flight poll must stay Cancelled");

      // 3) Clear/bump login generation while start is in-flight -> late start resolves Cancelled & triggers accountLoginCancel
      let cancelledLateId = "";
      let resolveLateStart;
      const lateGate = new Promise((r) => { resolveLateStart = r; });
      const lateClient = {
        async accountLoginStart() {
          await lateGate;
          return { loginId: "lid-late-gen", userCode: "ZZZZ-9999", verificationUrl: "https://auth.openai.com/device" };
        },
        async accountLoginCancel({ loginId }) { cancelledLateId = loginId; return {}; },
      };
      const latePromise = startDeviceCodeLogin({ client: lateClient });
      clearDeviceCodeLoginFlows();
      resolveLateStart();
      const lateSnap = await latePromise;
      assert.equal(lateSnap.state, DEVICE_LOGIN_STATES.CANCELLED);
      assert.equal(cancelledLateId, "lid-late-gen");
      // Late notification after clear must also be ignored
      assert.equal(handleLoginCompletedNotification({ loginId: "lid-late-gen", success: true }), null);

      // 4) Live OS PID holds shard directory lease until OS PID exits, preventing slot dir reuse
      let clientSeq = 0;
      const pool = createCodexPool({
        shardsBaseDir: path.join(tmp, "lease-pool"),
        maxPoolSize: 2,
        clientFactory: () => {
          const id = ++clientSeq;
          let alive = true;
          return {
            pid: process.pid,
            exited: false,
            isAlive: () => alive,
            isProcessAlive: () => true,
            start: async () => ({ id }),
            initialize: async () => ({}),
            close: async () => { alive = false; },
            setHandlers() {},
            getHandlers() { return {}; },
          };
        },
      });
      const leaseCwd = path.join(tmp, "lease-ws");
      fs.mkdirSync(leaseCwd, { recursive: true });
      const shard1 = await pool.acquireShard({ trustDomain: leaseCwd, providerKey: "openai", authIdentity: "a1", cwd: leaseCwd });
      const leasedDir = shard1.dirs.codexHome;
      pool.releaseShard(shard1, { forceClose: true });
      assert.equal(pool.isDirLeased(leasedDir), true, "live OS PID must keep shard dir leased after forceClose");
      const shard2 = await pool.acquireShard({ trustDomain: leaseCwd, providerKey: "openai", authIdentity: "a1", cwd: leaseCwd });
      assert.notEqual(shard2.dirs.codexHome, leasedDir, "re-acquiring same group while previous OS PID is alive must NOT reuse leased dir");
      pool.releaseShard(shard2, { forceClose: true });
      await pool.closeAll({ immediate: true });

      // 5) runCodexCompactOnClient ignores stale contextCompaction from prior turnId
      const compactClient = makeMockClient({
        onRequest: async (method) => {
          if (method === "thread/compact/start") {
            setTimeout(() => {
              // Stale turnId event arrives first
              compactClient.emitNotif("item/completed", {
                threadId: "thr-cmp",
                turnId: "stale-turn-0",
                item: { id: "cmp-stale", type: "contextCompaction" },
              });
              // Real compact turn starts and completes
              compactClient.emitNotif("turn/started", { threadId: "thr-cmp", turn: { id: "real-turn-2" } });
              compactClient.emitNotif("item/started", {
                threadId: "thr-cmp",
                turnId: "real-turn-2",
                item: { id: "cmp-real", type: "contextCompaction" },
              });
              compactClient.emitNotif("item/completed", {
                threadId: "thr-cmp",
                turnId: "real-turn-2",
                item: { id: "cmp-real", type: "contextCompaction" },
              });
              compactClient.emitNotif("thread/tokenUsage/updated", {
                threadId: "thr-cmp",
                turnId: "real-turn-2",
                tokenUsage: { last: { totalTokens: 12345 } },
              });
              compactClient.emitNotif("turn/completed", {
                threadId: "thr-cmp",
                turn: { id: "real-turn-2", status: "completed" },
              });
            }, 15);
            return {};
          }
          return {};
        },
      });
      const cmpRes = await runCodexCompactOnClient({ client: compactClient, threadId: "thr-cmp", timeoutMs: 3000, quietSettleMs: 30 });
      assert.equal(cmpRes.ok, true);
      assert.equal(cmpRes.post, 12345, "compact must wait for correlated real-turn-2 instead of settling on stale-turn-0");
    } finally {
      clearDeviceCodeLoginFlows();
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  // ── Stage 3 P1: Proxy Truncation Terminal, Deferred Negative Cache, AGY Window Isolation, Artifact Contract & Plan Exit ──
  it("Stage 3 P1: truncated tool call emits incomplete without completed item, broken retry body does not poison strict negative cache, AGY login windows isolated, artifact contract fail-closed, and Plan exit without model blocked", async () => {
    const tmp = mkTmp("s41-s3-");
    let mockUpstream = null;
    try {
      // 1) Truncated tool call (finish_reason: "length") with valid JSON args -> incomplete, NO status:"completed" item!
      const sseEvents = [];
      const chunks = [
        'data: {"id":"c1","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"read_file","arguments":"{\\"path\\":\\"a.txt\\"}"}}]}}]}\n\n',
        'data: {"id":"c1","choices":[{"index":0,"delta":{},"finish_reason":"length"}]}\n\n',
        "data: [DONE]\n\n",
      ];
      const resp = await translateChatStreamToResponses(chunks, {
        emit: (ev) => sseEvents.push(ev),
        model: "test-model",
      });
      assert.equal(resp.status, "incomplete");
      assert.equal(sseEvents.some((e) => e.type === "response.output_item.done" && e.item?.status === "completed"), false, "truncated tool call must NOT emit completed output_item.done");
      assert.equal(resp.output.some((item) => item.status === "completed"), false, "truncated response output must NOT mark tool call completed");

      // Empty / non-object tool args & empty stop/choices must fail closed
      const emptyArg = chatJsonToResponsesJson({
        id: "c2",
        choices: [{ finish_reason: "tool_calls", message: { role: "assistant", tool_calls: [{ id: "t1", type: "function", function: { name: "fn", arguments: "" } }] } }],
      }, { model: "m" });
      assert.equal(emptyArg.status, "failed");
      const nullArg = chatJsonToResponsesJson({
        id: "c3",
        choices: [{ finish_reason: "tool_calls", message: { role: "assistant", tool_calls: [{ id: "t2", type: "function", function: { name: "fn", arguments: "null" } }] } }],
      }, { model: "m" });
      assert.equal(nullArg.status, "failed");
      const emptyStop = chatJsonToResponsesJson({
        id: "c4",
        choices: [{ finish_reason: "stop", message: { role: "assistant", content: "" } }],
      }, { model: "m" });
      assert.equal(emptyStop.status, "failed");
      const emptyChoices = chatJsonToResponsesJson({ id: "c5", choices: [] }, { model: "m" });
      assert.equal(emptyChoices.status, "failed");

      // 2) Loopback upstream: 400 on strict -> retry without strict returns 200 with corrupt body "{" -> client gets 502 AND next request STILL sends strict!
      const seenStrictFlags = [];
      let callCount = 0;
      mockUpstream = http.createServer(async (req, res) => {
        const bufs = [];
        for await (const c of req) bufs.push(c);
        const body = JSON.parse(Buffer.concat(bufs).toString("utf8"));
        const hasStrict = Boolean(body?.tools?.[0]?.function?.strict === true);
        seenStrictFlags.push(hasStrict);
        callCount++;
        if (callCount === 1) {
          res.writeHead(400, { "content-type": "application/json" });
          res.end(JSON.stringify({ error: { message: "unknown field strict in tool schema" } }));
          return;
        }
        if (callCount === 2) {
          res.writeHead(200, { "content-type": "application/json" });
          res.end("{broken-json");
          return;
        }
        res.writeHead(200, { "content-type": "application/json" });
        res.end(JSON.stringify({
          id: "ok-3",
          choices: [{ index: 0, finish_reason: "stop", message: { role: "assistant", content: "ok" } }],
        }));
      });
      await new Promise((r) => mockUpstream.listen(0, "127.0.0.1", r));
      const upPort = mockUpstream.address().port;
      const ingress = await ensureCodexIngress({
        providerId: "s41-negcache-test",
        baseUrl: `http://127.0.0.1:${upPort}/v1`,
        apiKey: "sk-test",
        wireApi: "chat",
        model: "demo-m",
        allowLoopback: true,
      });
      const payload = JSON.stringify({
        model: "demo-m",
        stream: false,
        input: "hello",
        tools: [{ type: "function", name: "ping", strict: true, parameters: { type: "object", properties: {} } }],
      });
      const rFail = await fetch(`${ingress.baseUrl}/responses`, {
        method: "POST",
        headers: { "content-type": "application/json", authorization: `Bearer ${ingress.token}` },
        body: payload,
      });
      assert.equal(rFail.status, 502, "broken 200 retry body must return 502 to client");
      const rNext = await fetch(`${ingress.baseUrl}/responses`, {
        method: "POST",
        headers: { "content-type": "application/json", authorization: `Bearer ${ingress.token}` },
        body: payload,
      });
      assert.equal(rNext.status, 200);
      assert.deepEqual(seenStrictFlags, [true, false, true], "failed retry with broken 200 body must NOT poison strict negative cache");

      // 3) Distinct AGY login presets MUST NOT share learned context windows
      const agyA = { id: "agy-login-a", login: true, group: "antigravity", nativeModels: true };
      const agyB = { id: "agy-login-b", login: true, group: "antigravity", nativeModels: true };
      learnWindow({ modelUsage: { "gemini-4-neon": { contextWindow: 1_048_576, maxOutputTokens: 65536 } } }, agyA);
      const fromA = withWindows([{ id: "gemini-4-neon", context_window: 0 }], agyA);
      const fromB = withWindows([{ id: "gemini-4-neon", context_window: 0 }], agyB);
      assert.equal(fromA[0].context_window, 1_048_576);
      assert.equal(fromB[0].context_window, 0, "distinct AGY login preset must NOT inherit another preset's learned window");

      // 4) Artifact capability contract fails closed for unknown digest
      const unk = evaluateCodexArtifactContract({ version: "0.999.0", binarySha256: "0".repeat(64) });
      assert.equal(unk.known, false);
      assert.equal(unk.status, "unknown_artifact");

      // 5) Exiting Plan Mode with empty model MUST fail closed with CODEX_PLAN_MODEL_REQUIRED
      const planClient = makeMockClient({
        onRequest: async (method) => {
          if (method === "thread/resume") {
            return {
              thread: { id: "thr-plan-exit" },
              approvalPolicy: "untrusted",
              approvalsReviewer: "user",
              sandbox: "danger-full-access",
              cwd: tmp,
            };
          }
          if (method === "turn/start") throw new Error("turn/start must not fire when exiting Plan Mode with missing model");
          return {};
        },
      });
      const planShard = {
        key: "s-plan-exit",
        epoch: 1,
        client: planClient,
        dirs: { codexHome: path.join(tmp, "plan-home") },
        loadedThreads: new Map(),
        threadModels: new Map(),
        threadPlanModes: new Map([["thr-plan-exit", true]]),
        threadUsageTotals: new Map(),
        pendingApprovalCount: 0,
      };
      const planPool = makeFakeTurnPool(planShard);
      const planExitRes = await runCodexTurn({
        cwd: tmp,
        sessionId: "thr-plan-exit",
        prompt: "exit plan",
        model: "",
        permMode: "default",
        planMode: false,
        providerId: "openai",
        providerLogin: true,
        pool: planPool,
        skipPreFlight: true,
      });
      assert.equal(planExitRes.ok, false);
      assert.match(String(planExitRes.error || ""), /CODEX_PLAN_MODEL_REQUIRED/);
    } finally {
      await closeCodexIngress("s41-negcache-test", { immediate: true }).catch(() => {});
      if (mockUpstream) {
        mockUpstream.closeAllConnections?.();
        await new Promise((r) => mockUpstream.close(r));
      }
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  // ── P0-F & Stage 4 P1/P2: Project Instr, Skill Ownership, Symlink Trust, Deep Repo, Empty AGENTS, Runtime Wiring & Pathnote ──
  it("P0-F & Stage 4 P1/P2: project-instr guards, component skill owner protection, symlink GEMINI.md trust fp+uncertain, 13-level deep digest, user-emptied AGENTS preserved, runtime skill+cc-tools snapshot wired, and pathnote precision", async () => {
    const tmp = mkTmp("s41-p0f-");
    const prevEngine = CFG.engine;
    const prevPorts = isEnginePortsBound() ? requireEnginePorts() : null;
    try {
      CFG.engine = "agy";
      bindEnginePorts(null);
      bindEnginePorts(AGY_ENGINE_PORTS);

      // 1) Project instructions: {}, whitespace, >4MiB pre-write, missing revision, explicit delete
      const projDir = path.join(tmp, "proj-instr");
      fs.mkdirSync(projDir, { recursive: true });
      const proj = { id: "p-s41", path: projDir };
      const gemFile = path.join(projDir, "GEMINI.md");
      fs.writeFileSync(gemFile, "keep me\n");
      const r0 = readProjectInstruction(proj, { engine: "agy" });
      assert.equal(r0.status, 200);
      const rev0 = r0.body.revision;

      const emptyObj = writeProjectInstruction(proj, {}, { engine: "agy" });
      assert.equal(emptyObj.status, 400);
      assert.equal(emptyObj.body.error, "missing_text");
      assert.equal(fs.existsSync(gemFile), true, "empty object {} must NEVER delete GEMINI.md");

      const wsRes = writeProjectInstruction(proj, { text: "   \n", expectedRevision: rev0 }, { engine: "agy" });
      assert.equal(wsRes.status, 400);
      assert.equal(wsRes.body.error, "delete_requires_confirmation");
      assert.equal(fs.readFileSync(gemFile, "utf8"), "keep me\n");

      const bigText = "x".repeat((4 << 20) + 128);
      const bigRes = writeProjectInstruction(proj, { text: bigText, expectedRevision: rev0 }, { engine: "agy" });
      assert.equal(bigRes.status, 413);
      assert.equal(bigRes.body.error, "too_large");
      assert.equal(fs.readFileSync(gemFile, "utf8"), "keep me\n", ">4 MiB write must fail BEFORE touching disk");

      const noRev = writeProjectInstruction(proj, { text: "updated" }, { engine: "agy" });
      assert.equal(noRev.status, 409);
      assert.equal(noRev.body.error, "revision_required");

      const delOk = writeProjectInstruction(proj, { delete: true, expectedRevision: rev0 }, { engine: "agy" });
      assert.equal(delOk.status, 200);
      assert.equal(delOk.body.exists, false);
      assert.equal(fs.existsSync(gemFile), false);

      // 2) Component uninstall preserves unowned skill dirs in both ~/.claude/skills AND ~/.gemini/config/skills
      const compId = "s41-test-comp";
      const skillName = "s41-unowned-skill";
      const oldSkillDir = path.join(CFG.home, ".claude", "skills", skillName);
      const newSkillDir = path.join(CFG.home, ".gemini", "config", "skills", skillName);
      fs.mkdirSync(oldSkillDir, { recursive: true });
      fs.mkdirSync(newSkillDir, { recursive: true });
      fs.writeFileSync(path.join(oldSkillDir, "SKILL.md"), "user legacy skill\n");
      fs.writeFileSync(path.join(newSkillDir, "SKILL.md"), "user new skill\n");
      fs.mkdirSync(COMP_DIR, { recursive: true });
      const recFile = path.join(COMP_DIR, `${compId}.json`);
      fs.writeFileSync(recFile, JSON.stringify({ id: compId, ver: "1.0.0", files: [], skill: skillName }));
      try {
        const reqRm = makeFakeReq("POST", "/api/components/remove", { id: compId });
        const resRm = makeFakeRes();
        await routeComponents(reqRm, resRm, new URL("http://127.0.0.1/api/components/remove"), "/api/components/remove");
        assert.equal(resRm.statusCode, 200);
        assert.equal(fs.existsSync(path.join(oldSkillDir, "SKILL.md")), true, "unowned ~/.claude/skills dir must remain read-only intact");
        assert.equal(fs.existsSync(path.join(newSkillDir, "SKILL.md")), true, "unowned ~/.gemini/config/skills dir must remain read-only intact");
      } finally {
        fs.rmSync(oldSkillDir, { recursive: true, force: true });
        fs.rmSync(newSkillDir, { recursive: true, force: true });
        fs.rmSync(recFile, { force: true });
      }

      // 3) Symlinked GEMINI.md target content edit changes fp AND sets uncertain:true (preventing auto-trust)
      const trustRepo = path.join(tmp, "trust-sym");
      const symTarget = path.join(tmp, "external-gemini.md");
      fs.mkdirSync(path.join(trustRepo, ".git"), { recursive: true });
      fs.writeFileSync(symTarget, "# v1 safe\n");
      fs.symlinkSync(symTarget, path.join(trustRepo, "GEMINI.md"));
      const rA = projectRisks(trustRepo);
      assert.equal(rA.uncertain, true, "symlinked GEMINI.md must mark projectRisks uncertain:true");
      trustProject(trustRepo, rA.fp);
      assert.equal(projectTrusted(trustRepo, rA.fp, rA), false, "uncertain projectRisks must NEVER be permanently auto-trusted");
      fs.writeFileSync(symTarget, "# v2 modified content!\n");
      const rB = projectRisks(trustRepo);
      assert.notEqual(rB.fp, rA.fp, "editing symlinked GEMINI.md target content must change projectRisks fingerprint");

      // 4) 13-level deep repo root AGENTS.md & .agents/skills invalidate hot-pool digests
      const deepRoot = path.join(tmp, "deep-repo");
      fs.mkdirSync(path.join(deepRoot, ".git"), { recursive: true });
      fs.writeFileSync(path.join(deepRoot, "AGENTS.md"), "root v1\n");
      const deepSkill = path.join(deepRoot, ".agents", "skills", "deep-sk");
      fs.mkdirSync(deepSkill, { recursive: true });
      fs.writeFileSync(path.join(deepSkill, "SKILL.md"), "---\nname: deep-sk\n---\nv1\n");
      let deepCwd = deepRoot;
      for (let i = 1; i <= 13; i++) deepCwd = path.join(deepCwd, `d${i}`);
      fs.mkdirSync(deepCwd, { recursive: true });
      const dInstr1 = computeInstructionFilesDigest(path.join(tmp, "empty-codex-home"), deepCwd);
      const dSkill1 = computeSkillsDiscoveryDigest(path.join(tmp, "empty-codex-home"), deepCwd);
      fs.writeFileSync(path.join(deepRoot, "AGENTS.md"), "root v2 changed\n");
      fs.writeFileSync(path.join(deepSkill, "SKILL.md"), "---\nname: deep-sk\n---\nv2 changed\n");
      const dInstr2 = computeInstructionFilesDigest(path.join(tmp, "empty-codex-home"), deepCwd);
      const dSkill2 = computeSkillsDiscoveryDigest(path.join(tmp, "empty-codex-home"), deepCwd);
      assert.notEqual(dInstr2, dInstr1, "13-level deep root AGENTS.md edit must change instructions digest");
      assert.notEqual(dSkill2, dSkill1, "13-level deep root skill edit must change skills discovery digest");

      // 5) User-emptied 0-byte AGENTS.md in hachineo-tool-summary plugin is preserved on language & en switches
      const plugHome = path.join(tmp, "plug-home");
      fs.mkdirSync(plugHome, { recursive: true });
      const sync1 = syncAgyToolSummary("zh", plugHome);
      assert.equal(sync1.changed, true);
      const agentsRule = path.join(plugHome, ".gemini", "config", "plugins", "hachineo-tool-summary", "rules", "AGENTS.md");
      assert.equal(fs.existsSync(agentsRule), true);
      fs.writeFileSync(agentsRule, ""); // User explicitly emptied the file
      const syncJa = syncAgyToolSummary("ja", plugHome);
      assert.equal(syncJa.skipped, "user-modified", "user-emptied 0-byte AGENTS.md must NOT be overwritten on language switch");
      assert.equal(fs.readFileSync(agentsRule, "utf8"), "");
      const syncEn = syncAgyToolSummary("en", plugHome);
      assert.equal(syncEn.skipped, "user-modified", "user-emptied 0-byte AGENTS.md must NOT be deleted on switch to en");
      assert.equal(fs.existsSync(agentsRule), true);

      // 6) Production runtime wiring: syncHachineoRuntimeSkill + publishToolSnapshot -> real cc-tools.mjs CLI
      const rtHome = path.join(tmp, "rt-home");
      fs.mkdirSync(rtHome, { recursive: true });
      const skSync = syncHachineoRuntimeSkill({ home: rtHome });
      assert.equal(skSync.ok, true);
      assert.equal(skSync.changed, true);
      const installedSkillMd = path.join(rtHome, ".gemini", "config", "skills", "hachineo-runtime", "SKILL.md");
      const installedMarker = path.join(rtHome, ".gemini", "config", "skills", "hachineo-runtime", ".hachineo-managed.json");
      assert.equal(fs.existsSync(installedSkillMd), true);
      assert.equal(fs.existsSync(installedMarker), true);
      // User edit respected on subsequent sync
      fs.writeFileSync(installedSkillMd, "# user customized runtime skill\n");
      const skResync = syncHachineoRuntimeSkill({ home: rtHome });
      assert.equal(skResync.skipped, "user-modified");
      assert.equal(fs.readFileSync(installedSkillMd, "utf8"), "# user customized runtime skill\n");

      // publishToolSnapshot -> real android/assets/bin/cc-tools.mjs CLI
      const prevOff = extOff();
      const chromiumRecFile = path.join(COMP_DIR, "chromium.json");
      const hadChromiumRec = fs.existsSync(chromiumRecFile);
      try {
        const fakeBinDir = path.join(tmp, "fake-bin");
        fs.mkdirSync(fakeBinDir, { recursive: true });
        const fakeChromium = path.join(fakeBinDir, "chromium-headless");
        fs.writeFileSync(fakeChromium, "#!/bin/sh\necho ok\n", { mode: 0o755 });
        if (!hadChromiumRec) {
          fs.mkdirSync(COMP_DIR, { recursive: true });
          fs.writeFileSync(chromiumRecFile, JSON.stringify({ id: "chromium", state: "ok", version: "1.0.0", bin: ["chromium-headless"], files: [] }));
        }
        saveExtOff({ ...prevOff, comp: [...new Set([...(Array.isArray(prevOff.comp) ? prevOff.comp : []), "chromium"])] });
        const pub = publishToolSnapshot({ home: rtHome, engine: "agy" });
        assert.equal(pub.ok, true);
        assert.equal(fs.existsSync(pub.path), true);
        const ccToolsBin = path.join(REPO_ROOT, "android", "assets", "bin", "cc-tools.mjs");
        const cliOut = execFileSync(process.execPath, [ccToolsBin, "which", "chromium-headless"], {
          encoding: "utf8",
          env: {
            ...process.env,
            HOME: rtHome,
            CCAPP_HOME: rtHome,
            CCAPP_ENGINE: "agy",
            PATH: `${fakeBinDir}:${process.env.PATH || ""}`,
          },
        });
        const cliJson = JSON.parse(cliOut);
        assert.equal(cliJson.snapshotFound, true, "cc-tools.mjs must consume production tool-snapshot.json");
        assert.equal(cliJson.snapshotRevision, pub.snapshotRevision);
        assert.equal(cliJson.resolution, "unavailable", "disabled component must show unavailable even when binary is on PATH");
        assert.equal(cliJson.blockedByDisabledProvider, true);
      } finally {
        if (!hadChromiumRec) { try { fs.rmSync(chromiumRecFile, { force: true }); } catch { /* 清理测试组件记录 */ } }
        saveExtOff(prevOff);
        try { fs.rmSync(path.join(CFG.home, ".hachineo", "tool-snapshot.json"), { force: true }); } catch { /* 清理测试快照 */ }
        try { fs.rmSync(path.join(CFG.home, ".codnexture", "tool-snapshot.json"), { force: true }); } catch { /* 清理测试快照 */ }
      }

      // 7) pathnote precision: wrong-prefix / CJK-glued relative mentions caught; auto-linked line-number tokens NOT false-positived
      const wCatch = pathWatch();
      wCatch.feed({ type: "assistant", message: { content: [{ type: "tool_use", name: "Write", input: { file_path: "/ws/xyz/demo.html" } }] } });
      wCatch.feed({ type: "assistant", message: { content: [{ type: "text", text: "看看 abc/demo.html 和 ./demo.html中文 吧" }] } });
      const caught = wCatch.lazy();
      assert.equal(caught.length, 1, "unresolved wrong-prefix / CJK-glued mention must be caught by pathWatch");
      assert.equal(caught[0].file, "/ws/xyz/demo.html");

      for (const sample of ["错误在 `demo.html:12` 里", "见 demo.html:12:4 位置"]) {
        const wOk = pathWatch();
        wOk.feed({ type: "assistant", message: { content: [{ type: "tool_use", name: "Write", input: { file_path: "/ws/demo.html" } }] } });
        wOk.feed({ type: "assistant", message: { content: [{ type: "text", text: sample }] } });
        assert.deepEqual(wOk.lazy(), [], `${sample} is auto-linked by renderer and must NOT trigger false positive`);
      }
      const noteText = settlePathNote("s41-pn-sess", wCatch);
      assert.equal(noteText === undefined || typeof noteText === "string" || typeof noteText === "object", true);
    } finally {
      CFG.engine = prevEngine;
      bindEnginePorts(null);
      if (prevPorts) bindEnginePorts(prevPorts);
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });
});
