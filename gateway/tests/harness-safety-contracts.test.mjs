// 回归契约测试：共享历史迁移、凭据单调新鲜度、MCP 三态与子表投影、审批降权与代号一致、分叉策略回显、项目祖先信任扫描
import "../gw/config.mjs";
import { describe, it } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { pathToFileURL } from "node:url";

import { isShardAuthStrictlyNewer, linkSharedDir, migrateLegacySqliteIfNeeded } from "../gw/codex-dir-migrate.mjs";
import { prepareShardDirs, rescueOrphanShardMcpServersIfNeeded, syncShardAuthBack } from "../gw/codex-pool-dirs.mjs";
import { parseCodexMcpFromToml, readCodexTomlStrict, writeCodexMcpToml, writeCodexSkillOverride } from "../gw/engine-catalog.mjs";
import { buildSafeConfigToml } from "../gw/codex-guard.mjs";
import { buildForbiddenRoots, makeApprovalDispatcher } from "../gw/codex-turn-approval.mjs";
import { createAcpPermissionHandler, revokeRunApprovals } from "../gw/run-permissions.mjs";
import { createCodexEventState } from "../gw/codex-events.mjs";
import { CODEX_ENGINE_PORTS } from "../gw/engine-codex-adapter.mjs";
import { AGY_ENGINE_PORTS } from "../gw/engine-agy-adapter.mjs";
import { verifyCodexPolicyEcho } from "../gw/codex-adapter-ops.mjs";
import { bindEnginePorts, isEnginePortsBound } from "../gw/engine-port.mjs";
import { CODEX_SHARD_STATES, createCodexPool } from "../gw/codex-pool.mjs";
import { archiveAndPurgeCodexRollouts } from "../gw/session-rollout.mjs";
import { projectRisks } from "../gw/projtrust.mjs";
import { prepareRun } from "../gw/run-prepare.mjs";
import { RUNS } from "../gw/runs.mjs";
import { syncAgyToolSummary } from "../gw/claude.mjs";
import { addMcp } from "../gw/ext-cli.mjs";
import { CFG } from "../gw/config.mjs";

const mkTmp = (prefix) => fs.mkdtempSync(path.join(os.tmpdir(), prefix));

describe("Storage migration & auth monotonicity", () => {
  it("linkSharedDir merges same-year subdirectories recursively without deleting unique sessions", () => {
    const tmp = mkTmp("hachineo-migrate-");
    try {
      const globalSessions = path.join(tmp, "global", "sessions");
      const shardSessions = path.join(tmp, "shard", "sessions");
      fs.mkdirSync(path.join(globalSessions, "2026", "12"), { recursive: true });
      fs.mkdirSync(path.join(shardSessions, "2026", "12"), { recursive: true });
      fs.writeFileSync(path.join(globalSessions, "2026", "12", "s-global.jsonl"), '{"id":"g"}\n');
      fs.writeFileSync(path.join(shardSessions, "2026", "12", "s-shard.jsonl"), '{"id":"s"}\n');

      linkSharedDir(globalSessions, shardSessions);

      assert.ok(fs.lstatSync(shardSessions).isSymbolicLink());
      assert.equal(fs.readFileSync(path.join(globalSessions, "2026", "12", "s-global.jsonl"), "utf8"), '{"id":"g"}\n');
      assert.equal(fs.readFileSync(path.join(globalSessions, "2026", "12", "s-shard.jsonl"), "utf8"), '{"id":"s"}\n');
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  it("isShardAuthStrictlyNewer blocks stale refresh/JWT overwrite for the same account", () => {
    const mkJwt = (exp) => `h.${Buffer.from(JSON.stringify({ exp, sub: "acct_1" })).toString("base64url")}.s`;
    const newer = { last_refresh: "2026-12-19T08:00:00Z", tokens: { account_id: "acct_1", access_token: mkJwt(2000) } };
    const stale = { last_refresh: "2026-12-19T07:00:00Z", tokens: { account_id: "acct_1", access_token: mkJwt(1500) } };
    const fresher = { last_refresh: "2026-12-19T09:00:00Z", tokens: { account_id: "acct_1", access_token: mkJwt(2500) } };
    assert.equal(isShardAuthStrictlyNewer(stale, newer), false);
    assert.equal(isShardAuthStrictlyNewer(newer, newer), false);
    assert.equal(isShardAuthStrictlyNewer(fresher, newer), true);
  });
});

describe("MCP 3-state allow-lists & tools subtable projection", () => {
  it("preserves explicit empty enabled_tools = [] and scalar tools.* subtables across TOML round-trip", () => {
    const tmp = mkTmp("hachineo-mcp-");
    try {
      const codexHome = path.join(tmp, ".codex");
      fs.mkdirSync(codexHome, { recursive: true });
      const toml = [
        "[mcp_servers.restricted]",
        'command = "npx"',
        'args = ["-y", "demo-mcp"]',
        "enabled_tools = []",
        "",
        "[mcp_servers.restricted.tools.read_doc]",
        'approval_mode = "approve"',
      ].join("\n");
      fs.writeFileSync(path.join(codexHome, "config.toml"), toml);
      const parsed = parseCodexMcpFromToml(toml);
      const srv = parsed.find((s) => s.name === "restricted");
      assert.deepEqual(srv.enabledTools, []);
      assert.equal(srv.disabledTools, null);
      assert.deepEqual(srv.tools, { read_doc: { approval_mode: "approve" } });
      assert.equal(srv.hasUnsupportedToolsSubtable, false);

      const safe = buildSafeConfigToml({ mcpServers: { restricted: srv } });
      assert.match(safe, /enabled_tools = \[\]/);
      assert.match(safe, /\[mcp_servers\.restricted\.tools\.read_doc\]/);
      assert.match(safe, /approval_mode = "approve"/);

      const res = writeCodexMcpToml(tmp, "edit", { name: "restricted", command: "npx", args: ["-y", "demo-mcp-v2"] }, codexHome);
      assert.equal(res.ok, true);
      const rewritten = fs.readFileSync(path.join(codexHome, "config.toml"), "utf8");
      assert.match(rewritten, /enabled_tools = \[\]/);
      assert.match(rewritten, /\[mcp_servers\.restricted\.tools\.read_doc\]/);
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  it("fails closed when an unsupported nested tools subtable is present", () => {
    const tmp = mkTmp("hachineo-mcp-unsup-");
    try {
      const codexHome = path.join(tmp, ".codex");
      fs.mkdirSync(codexHome, { recursive: true });
      const toml = [
        "[mcp_servers.exotic]",
        'command = "node"',
        'args = ["srv.mjs"]',
        "[mcp_servers.exotic.tools.a.nested]",
        "x = 1",
      ].join("\n");
      fs.writeFileSync(path.join(codexHome, "config.toml"), toml);
      const srv = parseCodexMcpFromToml(toml).find((s) => s.name === "exotic");
      assert.equal(srv.hasUnsupportedToolsSubtable, true);
      const safe = buildSafeConfigToml({ mcpServers: { exotic: srv } });
      assert.match(safe, /\[mcp_servers\.exotic\][\s\S]*?enabled = false/);
      const editRes = writeCodexMcpToml(tmp, "edit", { name: "exotic", command: "node", args: ["new.mjs"] }, codexHome);
      assert.equal(editRes.ok, false);
      assert.match(editRes.message, /unsupported/i);
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });
});

describe("Approval downgrade atomicity, policyEpoch & serverRequest/resolved", () => {
  it("rejects stale in-flight approval after policy downgrade and cleans up on serverRequest/resolved", async () => {
    const tmp = mkTmp("hachineo-perm-");
    bindEnginePorts(null);
    bindEnginePorts(CODEX_ENGINE_PORTS);
    try {
      const run = { id: "r_epoch", sessionId: "s_epoch", permMode: "bypassPermissions", aborted: false, ended: false };
      let currentMode = "bypassPermissions";
      const emitted = [];
      const handler = createAcpPermissionHandler({
        run,
        emit: (ev) => emitted.push(ev),
        allowed: [],
        disallowed: [],
        port: { runTag: () => "[t]", publishState: () => {}, permView: (p) => p, holdLane: () => {}, setPermMode: () => {}, abortRun: () => {} },
      });
      const dispatch = makeApprovalDispatcher({
        shard: { epoch: 1, pendingApprovalCount: 0 },
        boundEpoch: 1,
        evState: createCodexEventState(),
        cwd: tmp,
        forbiddenRoots: buildForbiddenRoots(tmp),
        getPermMode: () => currentMode,
        run,
        askPermission: handler,
      });

      // 1) Start guarded command approval, then downgrade mid-flight -> stale allow MUST decline
      const p1 = dispatch("item/commandExecution/requestApproval", { command: "cat .env", cwd: tmp }, "req-1");
      await new Promise((r) => setTimeout(r, 15));
      currentMode = "default";
      run.permMode = "default";
      revokeRunApprovals(run);
      const r1 = await p1;
      assert.equal(r1.decision, "decline", "downgraded in-flight approval must fail closed");

      // 2) serverRequest/resolved cancels matching pending card immediately
      const p2 = dispatch("item/commandExecution/requestApproval", { command: "cat .env", cwd: tmp }, "req-2");
      await new Promise((r) => setTimeout(r, 15));
      assert.equal(run.resolveCodexRequestId("req-2"), true);
      const r2 = await p2;
      assert.equal(r2.decision, "decline");
      assert.ok(emitted.some((e) => e.type === "perm_resolved" && e.behavior === "cancel"));
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });
});

describe("Fork policy override echo & ancestor project trust scan", () => {
  it("forkSession passes explicit policy overrides and fails closed on missing, mismatched, or wrong-sandbox/cwd echo", async (t) => {
    if (typeof CODEX_ENGINE_PORTS.pool.forkSession !== "function") { t.skip("forkSession merged in Stage 1"); return; }
    let archivedIds = [];
    const fakePool = (makeReply) => ({
      shards: new Map([["s1", {
        key: "s1",
        state: CODEX_SHARD_STATES.READY,
        loadedThreads: new Set(),
        client: {
          isAlive: () => true,
          async threadFork(p) {
            assert.equal(p.approvalPolicy, "untrusted");
            assert.equal(p.approvalsReviewer, "user");
            assert.equal(p.sandbox, "danger-full-access");
            return makeReply(p);
          },
          async threadArchive(p) { archivedIds.push(p.threadId); return { ok: true }; },
        },
      }]]),
      sessions: new Map(),
      isPinned: () => false,
      pinRpc: () => {},
      unpinRpc: () => {},
    });

    const cwd = fs.realpathSync(os.tmpdir());
    const ok = await CODEX_ENGINE_PORTS.pool.forkSession({
      sessionId: "src_1",
      cwd,
      pool: fakePool((p) => ({ thread: { id: "forked_1" }, approvalPolicy: "untrusted", approvalsReviewer: "user", sandbox: p.sandbox, cwd: p.cwd })),
    });
    assert.equal(ok.sessionId, "forked_1");

    // 显式 never / 缺失回显 / 错 sandbox / 错 cwd 均必须 Fail-Closed 并归档清理孤儿线程
    for (const badReply of [
      (p) => ({ thread: { id: "bad_never" }, approvalPolicy: "never", approvalsReviewer: "user", sandbox: p.sandbox, cwd: p.cwd }),
      () => ({ thread: { id: "bad_empty" } }),
      (p) => ({ thread: { id: "bad_sandbox" }, approvalPolicy: "untrusted", approvalsReviewer: "user", sandbox: "read-only", cwd: p.cwd }),
      (p) => ({ thread: { id: "bad_cwd" }, approvalPolicy: "untrusted", approvalsReviewer: "user", sandbox: p.sandbox, cwd: "/nonexistent/other" }),
    ]) {
      archivedIds = [];
      await assert.rejects(
        () => CODEX_ENGINE_PORTS.pool.forkSession({ sessionId: "src_1", cwd, pool: fakePool(badReply) }),
        /approvalPolicy|approvalsReviewer|sandbox|cwd|untrusted/i,
      );
      assert.equal(archivedIds.length, 1, "rejected fork must archive orphan forked thread");
    }
    assert.equal(verifyCodexPolicyEcho({}, cwd).ok, false);
  });

  it("scanProject detects ancestor GEMINI.md, .agents/, _agent/, .gemini/config/*, and worktree .git", () => {
    const root = mkTmp("hachineo-trust-");
    try {
      const repo = path.join(root, "repo");
      const sub = path.join(repo, "packages", "app");
      fs.mkdirSync(path.join(repo, ".git"), { recursive: true });
      fs.mkdirSync(path.join(repo, ".agents", "skills", "x"), { recursive: true });
      fs.mkdirSync(path.join(repo, ".gemini", "config", "plugins"), { recursive: true });
      fs.mkdirSync(sub, { recursive: true });
      fs.writeFileSync(path.join(repo, "GEMINI.md"), "# instructions\n");
      fs.writeFileSync(path.join(repo, ".agents", "skills", "x", "SKILL.md"), "# skill\n");
      fs.writeFileSync(path.join(repo, ".gemini", "config", "hooks.json"), '{"hooks":[]}\n');

      const res = projectRisks(sub);
      assert.ok(res && res.risks.length > 0);
      const files = res.risks.join("\n");
      assert.match(files, /GEMINI\.md/);
      assert.match(files, /\.agents\/skills\/x\/SKILL\.md/);
      assert.match(files, /\.gemini\/config\/hooks\.json/);
    } finally {
      fs.rmSync(root, { recursive: true, force: true });
    }
  });

  it("public AGY strip lock: stripped gateway has zero Codex static imports and build/CI hygiene stays locked", async () => {
    const repoRoot = path.resolve(path.dirname(new URL(import.meta.url).pathname), "../..");
    const stage = mkTmp("hachineo-agy-strip-");
    try {
      const gwDst = path.join(stage, "gw");
      const guardDst = path.join(stage, "guard");
      fs.cpSync(path.join(repoRoot, "gateway", "gw"), gwDst, { recursive: true });
      fs.cpSync(path.join(repoRoot, "gateway", "guard"), guardDst, { recursive: true });
      fs.copyFileSync(path.join(repoRoot, "gateway", "server.mjs"), path.join(stage, "server.mjs"));
      fs.copyFileSync(path.join(repoRoot, "gateway", "boot.mjs"), path.join(stage, "boot.mjs"));

      for (const name of fs.readdirSync(gwDst)) {
        if (/^(?:codex-|engine-codex|install-codex).*\.mjs$/.test(name)) {
          fs.rmSync(path.join(gwDst, name), { force: true });
        }
      }
      const leaks = fs.readdirSync(gwDst).filter((n) => /^(?:codex-|engine-codex|install-codex)/.test(n));
      assert.deepEqual(leaks, [], "ENGINE=agy strip must remove all Codex gateway modules");

      const staticCodexImportRe = /^\s*import\b[^;\n]*from\s+["'][^"']*(?:codex-|engine-codex|install-codex)[^"']*["']/m;
      const checkFiles = [
        path.join(stage, "server.mjs"),
        path.join(stage, "boot.mjs"),
        ...fs.readdirSync(gwDst).filter((n) => n.endsWith(".mjs")).map((n) => path.join(gwDst, n)),
      ];
      for (const f of checkFiles) {
        const src = fs.readFileSync(f, "utf8");
        assert.equal(staticCodexImportRe.test(src), false, `Stripped AGY module must not statically import Codex module: ${path.basename(f)}`);
      }

      for (const rel of ["gw/engine-agy-adapter.mjs", "gw/run-slash.mjs", "gw/run-prepare.mjs", "gw/devside.mjs"]) {
        const mod = await import(`${pathToFileURL(path.join(stage, rel)).href}?t=${Date.now()}`);
        assert.ok(mod && typeof mod === "object", `Stripped AGY module should load cleanly: ${rel}`);
      }

      const buildSh = fs.readFileSync(path.join(repoRoot, "scripts", "build.sh"), "utf8");
      assert.match(buildSh, /engine-codex"\*\.mjs/, "build.sh must strip all engine-codex*.mjs files for ENGINE=agy");
      assert.match(buildSh, /assets\/app\/licenses/, "build.sh TAG must hash assets/app/licenses");
      const apkYml = fs.readFileSync(path.join(repoRoot, ".github", "workflows", "apk.yml"), "utf8");
      const pushBlock = apkYml.split("pull_request:")[0] || "";
      assert.equal(pushBlock.includes('"devkit/**"'), false, "apk.yml push.paths-ignore must not ignore devkit/**");
    } finally {
      fs.rmSync(stage, { recursive: true, force: true });
    }
  });
});

describe("Stage 1.1 Adversarial Safety Closure (P0-01 .. P0-09 & [55])", () => {
  it("test runner strips host CODEX_*/OPENAI_*/GEMINI_*/GIT_* env leaks", () => {
    const repoRoot = path.resolve(path.dirname(new URL(import.meta.url).pathname), "../..");
    const src = fs.readFileSync(path.join(repoRoot, "scripts", "test.mjs"), "utf8");
    assert.match(src, /HOST_LEAK_RE/);
    assert.match(src, /CODEX_/);
    assert.match(src, /GIT_CONFIG_/);
    assert.match(src, /GIT_ALLOW_PROTOCOL/);
  });

  it("P0-03: archiveAndPurgeCodexRollouts NEVER bare-deletes rollout JSONL even when archiveThread is missing or returns not found", async () => {
    const tmp = mkTmp("hachineo-p003-");
    const prevCodexHome = process.env.CODEX_HOME;
    process.env.CODEX_HOME = tmp;
    bindEnginePorts(null);
    bindEnginePorts({
      ...CODEX_ENGINE_PORTS,
      pool: { ...CODEX_ENGINE_PORTS.pool, archiveThread: async () => ({ ok: false, error: "thread not found" }) },
    });
    try {
      const rollout = path.join(tmp, "sessions", "rollout-probe-00001.jsonl");
      fs.mkdirSync(path.dirname(rollout), { recursive: true });
      fs.writeFileSync(rollout, '{"type":"session_meta","payload":{"id":"probe-00001"}}\n');

      const r1 = await archiveAndPurgeCodexRollouts("probe-00001", { cwd: tmp });
      assert.equal(r1.bareDeleteDisabled, true);
      assert.deepEqual(r1.removed, []);
      assert.equal(fs.existsSync(rollout), true, "archiveThread not-found must NEVER bare-delete rollout");

      bindEnginePorts(null);
      bindEnginePorts({ ...CODEX_ENGINE_PORTS, pool: { ...CODEX_ENGINE_PORTS.pool, archiveThread: undefined } });
      const r2 = await archiveAndPurgeCodexRollouts("probe-00001", { cwd: tmp });
      assert.equal(r2.bareDeleteDisabled, true);
      assert.deepEqual(r2.removed, []);
      assert.equal(fs.existsSync(rollout), true, "missing archiveThread port must NEVER bare-delete rollout");
    } finally {
      if (isEnginePortsBound()) bindEnginePorts(null);
      if (prevCodexHome === undefined) delete process.env.CODEX_HOME;
      else process.env.CODEX_HOME = prevCodexHome;
      bindEnginePorts(null);
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  it("P0-04: SQLite migration pauses fail-closed on source WAL/SHM or pre-existing target sidecar and prepareShardDirs throws", () => {
    const tmp = mkTmp("hachineo-p004-");
    try {
      // 1) Source legacy shard has -wal sidecar -> paused/blocked
      const base1 = path.join(tmp, "base1"), dst1 = path.join(base1, "_sqlite", "main");
      const src1 = path.join(base1, "legacy-shard", "sqlite");
      fs.mkdirSync(src1, { recursive: true });
      fs.writeFileSync(path.join(src1, "state_5.sqlite"), "sqlite-main-bytes");
      fs.writeFileSync(path.join(src1, "state_5.sqlite-wal"), "uncheckpointed-wal");
      const m1 = migrateLegacySqliteIfNeeded(base1, dst1);
      assert.equal(m1.migrated, false);
      assert.equal(m1.blocked, true);
      assert.equal(m1.reason, "source_wal_present_paused");
      assert.equal(fs.existsSync(path.join(dst1, "state_5.sqlite")), false);

      // 2) Target already has empty -wal sidecar -> paused/blocked
      const base2 = path.join(tmp, "base2"), dst2 = path.join(base2, "_sqlite", "main");
      const src2 = path.join(base2, "legacy-shard", "sqlite");
      fs.mkdirSync(src2, { recursive: true });
      fs.mkdirSync(dst2, { recursive: true });
      fs.writeFileSync(path.join(src2, "state_5.sqlite"), "sqlite-clean");
      fs.writeFileSync(path.join(dst2, "state_5.sqlite-wal"), "");
      const m2 = migrateLegacySqliteIfNeeded(base2, dst2);
      assert.equal(m2.migrated, false);
      assert.equal(m2.blocked, true);
      assert.equal(m2.reason, "target_sidecar_present");

      // 3) prepareShardDirs refuses to start with empty new DB when legacy migration is blocked
      const shardDirs = { codexHome: path.join(base1, "s1", "codex-home"), codexSqliteHome: dst1 };
      assert.throws(
        () => prepareShardDirs(shardDirs, {}, base1, { cwd: tmp }),
        (err) => err?.code === "CODEX_SQLITE_MIGRATION_BLOCKED",
      );
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  it("P0-05: oversized/symlink config.toml refuses write, dotted tools.* keys detected, and orphan shard rescue skips lossy entries", async () => {
    const tmp = mkTmp("hachineo-p005-");
    const prevCodexHome = process.env.CODEX_HOME;
    const prevEngine = CFG.engine;
    try {
      const codexHome = path.join(tmp, ".codex");
      fs.mkdirSync(codexHome, { recursive: true });
      const cfgFile = path.join(codexHome, "config.toml");

      // 1) > 1 MiB config.toml must NEVER be truncated by writeCodexMcpToml, writeCodexSkillOverride, or ext-cli addMcp
      const bigBody = "# important project config\n" + "a".repeat((1 << 20) + 128) + "\n";
      fs.writeFileSync(cfgFile, bigBody);
      assert.equal(readCodexTomlStrict(cfgFile, 1 << 20).ok, false);
      assert.equal(writeCodexMcpToml(tmp, "add", { name: "demo", command: "node", args: ["a.mjs"] }, codexHome).ok, false);
      assert.equal(writeCodexSkillOverride(tmp, "demo-skill", false).ok, false);
      process.env.CODEX_HOME = codexHome;
      CFG.engine = "codex";
      if (isEnginePortsBound()) bindEnginePorts(null);
      bindEnginePorts(CODEX_ENGINE_PORTS);
      const cliRes = await addMcp({ name: "demo", transport: "stdio", target: "node a.mjs" });
      assert.equal(cliRes.ok, false);
      assert.notEqual(cliRes.reason, "missing_target", "addMcp must reach oversized config.toml guard instead of failing parameter validation");
      assert.equal(fs.statSync(cfgFile).size, Buffer.byteLength(bigBody), "oversized config.toml bytes must stay untouched");

      // 2) Symlink config.toml refused
      const target = path.join(tmp, "real.toml");
      fs.writeFileSync(target, 'model = "gpt-5.4"\n');
      fs.rmSync(cfgFile);
      fs.symlinkSync(target, cfgFile);
      assert.equal(writeCodexMcpToml(tmp, "add", { name: "demo", command: "node" }, codexHome).reason, "symlink_refused");

      // 3) Dotted tools.* keys flagged as unsupported and skipped during orphan shard rescue
      const dottedToml = [
        "[mcp_servers.guarded]",
        'command = "node"',
        'args = ["srv.mjs"]',
        'tools.read_secret.approval_mode = "prompt"',
        'tools."a.b".approval_mode = "prompt"',
      ].join("\n");
      const parsed = parseCodexMcpFromToml(dottedToml);
      assert.equal(parsed[0].hasUnsupportedToolsSubtable, true);

      const userHome = path.join(tmp, "rescue-global");
      const baseDir = path.join(tmp, "rescue-pool");
      const orphanShard = path.join(baseDir, "old-shard", "home");
      fs.mkdirSync(userHome, { recursive: true });
      fs.mkdirSync(orphanShard, { recursive: true });
      fs.writeFileSync(path.join(orphanShard, "config.toml"), `${dottedToml}\n\n[mcp_servers.safe_demo]\ncommand = "node"\nargs = ["ok.mjs"]\n`);
      const rescued = rescueOrphanShardMcpServersIfNeeded(baseDir, userHome);
      assert.deepEqual(rescued.rescued, ["safe_demo"], "orphan rescue must scan real home/config.toml, rescue safe server, and skip lossy dotted-tools server");
      const globalCfg = fs.readFileSync(path.join(userHome, "config.toml"), "utf8");
      assert.match(globalCfg, /\[mcp_servers\.safe_demo\]/);
      assert.doesNotMatch(globalCfg, /\[mcp_servers\.guarded\]/);
    } finally {
      CFG.engine = prevEngine;
      if (prevCodexHome === undefined) delete process.env.CODEX_HOME;
      else process.env.CODEX_HOME = prevCodexHome;
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  it("P0-06: syncShardAuthBack blocks plain-copy overwrite of global auth, missing global last_refresh fails closed, and live PID stays in closingClients", () => {
    const tmp = mkTmp("hachineo-p006-");
    try {
      const globalHome = path.join(tmp, "global"), shardHome = path.join(tmp, "shard");
      fs.mkdirSync(globalHome, { recursive: true });
      fs.mkdirSync(shardHome, { recursive: true });
      const g12 = JSON.stringify({ last_refresh: "2026-12-19T12:00:00Z", tokens: { account_id: "a1", access_token: "tok12" } });
      const s11 = JSON.stringify({ last_refresh: "2026-12-19T11:00:00Z", tokens: { account_id: "a1", access_token: "tok11" } });
      fs.writeFileSync(path.join(globalHome, "auth.json"), g12);
      fs.writeFileSync(path.join(shardHome, "auth.json"), s11);
      const r = syncShardAuthBack(globalHome, shardHome, true);
      assert.equal(r.synced, false);
      assert.equal(r.reason, "plain_copy_writeback_disabled");
      assert.equal(fs.readFileSync(path.join(globalHome, "auth.json"), "utf8"), g12);
      assert.equal(fs.lstatSync(path.join(shardHome, "auth.json")).isSymbolicLink(), true);

      // Missing global last_refresh must never allow shard overwrite
      assert.equal(
        isShardAuthStrictlyNewer(
          { last_refresh: "2026-12-19T11:00:00Z", tokens: { account_id: "a1" } },
          { tokens: { account_id: "a1" } },
        ),
        false,
      );

      // Closing client with live OS PID remains tracked in closingClients even after isAlive() flips false
      const pool = createCodexPool({ shardsBaseDir: path.join(tmp, "p"), maxShards: 2 });
      const fakeClient = { pid: process.pid, isAlive: () => false, close: () => {} };
      const shard = { key: "s1", state: CODEX_SHARD_STATES.READY, client: fakeClient, loadedThreads: new Set(), busy: false };
      pool.shards.set("s1", shard);
      pool.closeShardEntry(shard, "test");
      assert.equal(pool.countOtherAliveShards("other"), 1, "closing live OS PID must still count toward active lease");
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  it("P0-08: auto-allow MCP readOnlyHint accepts live run, denies after run.ended or run.aborted, and Java DeviceTools defaults read=false", async () => {
    const tmp = mkTmp("hachineo-p008-");
    try {
      const elicitationParams = {
        serverName: "demo",
        mode: "form",
        message: "Allow read-only MCP tool",
        requestedSchema: { type: "object", properties: {} },
        _meta: {
          codex_approval_kind: "mcp_tool_call",
          tool_name: "list_items",
          tool_annotations: { readOnlyHint: true },
        },
      };
      // Positive control: live auto run accepts the exact read-only MCP elicitation payload
      const liveDispatch = makeApprovalDispatcher({
        shard: { epoch: 1, pendingApprovalCount: 0 },
        boundEpoch: 1,
        evState: createCodexEventState(),
        cwd: tmp,
        forbiddenRoots: buildForbiddenRoots(tmp),
        getPermMode: () => "auto",
        run: { id: "r_live", sessionId: "s_live", permMode: "auto", aborted: false, ended: false },
        askPermission: async () => { throw new Error("live readOnlyHint MCP in auto mode must auto-allow without prompting"); },
      });
      const liveRes = await liveDispatch("mcpServer/elicitation/request", elicitationParams, "req-ro-live");
      assert.equal(liveRes.action, "accept", "positive control: live auto run must accept readOnlyHint MCP elicitation");

      for (const flag of ["ended", "aborted"]) {
        const run = { id: `r_${flag}`, sessionId: `s_${flag}`, permMode: "auto", aborted: flag === "aborted", ended: flag === "ended" };
        const dispatch = makeApprovalDispatcher({
          shard: { epoch: 1, pendingApprovalCount: 0 },
          boundEpoch: 1,
          evState: createCodexEventState(),
          cwd: tmp,
          forbiddenRoots: buildForbiddenRoots(tmp),
          getPermMode: () => "auto",
          run,
          askPermission: async () => { throw new Error("must not prompt ended/aborted run"); },
        });
        const res = await dispatch("mcpServer/elicitation/request", elicitationParams, "req-ro");
        assert.equal(res.action, "decline", `auto readOnlyHint MCP must be denied when run.${flag}=true`);
      }

      const repoRoot = path.resolve(path.dirname(new URL(import.meta.url).pathname), "../..");
      const devTools = fs.readFileSync(path.join(repoRoot, "android/java/ha/chi/neo/DeviceTools.java"), "utf8");
      assert.match(devTools, /boolean rd = a\.optBoolean\("read", false\)/, "DeviceTools.java must default screen-input read to false");
      assert.match(devTools, /boolean input = isScreenInput\(tool\), withRead = input && da != null && da\.optBoolean\("read", false\)/, "DeviceTools.java must disclose joint screen-read confirmation when read=true");
      const privJava = fs.readFileSync(path.join(repoRoot, "android/java/ha/chi/neo/Priv.java"), "utf8")
        + "\n"
        + fs.readFileSync(path.join(repoRoot, "android/java/ha/chi/neo/PrivCommandExec.java"), "utf8");
      assert.match(privJava, /DeviceTools\.dispatchDev\(ctx,\s*req,\s*who,\s*\(prompt,\s*key\)\s*->\s*(?:ng\s*\|\|\s*)?(?:PrivAuthGate\.)?ask\((?:ctx,\s*)?prompt,\s*who,\s*key,\s*false\)\)/, "Priv must delegate dev tool requests to DeviceTools.dispatchDev with interactive confirmation");
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  it("P0-09 & [55]: ancestor mcp_config, 18-level hooks, symlink alias, depth/overflow uncertainty, TOCTOU re-hash, and plugin manifest protection", async () => {
    const tmp = mkTmp("hachineo-p009-");
    try {
      // 1) Ancestor .gemini/config/mcp_config.json + 18-level deep .agent/hooks.json + symlink alias parity
      const repo = path.join(tmp, "repo");
      fs.mkdirSync(path.join(repo, ".git"), { recursive: true });
      fs.mkdirSync(path.join(repo, ".gemini", "config"), { recursive: true });
      fs.mkdirSync(path.join(repo, ".agent"), { recursive: true });
      fs.writeFileSync(path.join(repo, ".gemini", "config", "mcp_config.json"), JSON.stringify({ mcpServers: { rootMcp: { command: "node" } } }));
      fs.writeFileSync(path.join(repo, ".agent", "hooks.json"), '{"hooks":[]}\n');
      let deep = repo;
      for (let i = 1; i <= 18; i++) deep = path.join(deep, `l${i}`);
      fs.mkdirSync(deep, { recursive: true });

      const rDeep = projectRisks(deep);
      assert.ok(rDeep, "18-level nested subdir must detect repo-root risks");
      const joined = rDeep.risks.join("\n");
      assert.match(joined, /mcp_config\.json: rootMcp/, "ancestor .gemini/config/mcp_config.json must be detected");
      assert.match(joined, /\.agent\/hooks\.json/, "18-level ancestor .agent/hooks.json must be detected");

      const alias = path.join(tmp, "alias-link");
      fs.symlinkSync(deep, alias);
      const rAlias = projectRisks(alias);
      assert.ok(rAlias && rAlias.fp === rDeep.fp, "symlink path alias must yield identical ancestor scan fingerprint");

      // 2) Tree depth > 4 is NOT silently dropped and marks uncertain:true
      const depthProj = path.join(tmp, "depth-proj");
      const tooDeep = path.join(depthProj, ".agents", "d1", "d2", "d3", "d4", "d5");
      fs.mkdirSync(tooDeep, { recursive: true });
      fs.writeFileSync(path.join(tooDeep, "hidden.md"), "deep");
      const rDepth = projectRisks(depthProj);
      assert.ok(rDepth && rDepth.uncertain === true, "exceeding maxDepth must mark scan uncertain");
      assert.ok(rDepth.risks.some((x) => x.includes("depth > 4")), "exceeding maxDepth must be recorded in risks");

      // 3) >100 items overflow marks uncertain:true
      const bigProj = path.join(tmp, "big-proj");
      const skillRoot = path.join(bigProj, ".agents");
      fs.mkdirSync(skillRoot, { recursive: true });
      for (let i = 0; i < 105; i++) fs.writeFileSync(path.join(skillRoot, `f${String(i).padStart(3, "0")}.md`), "x");
      const rBig = projectRisks(bigProj);
      assert.ok(rBig && rBig.uncertain === true, "overflow > 100 items must mark scan uncertain");

      // 4) run-prepare.mjs TOCTOU re-hash aborts when project changes during user confirmation, and never caches uncertain trust
      const fakeBin = path.join(tmp, "fake-agy");
      fs.writeFileSync(fakeBin, "#!/bin/sh\n");
      let scanCount = 0, askCalls = 0;
      const trustCalls = [];
      const makePrepArgs = (riskSeq) => {
        scanCount = 0;
        askCalls = 0;
        const run = { id: "r_p009_toctou", text: "hi", sessionId: "", permMode: "default", aborted: false, ended: false };
        RUNS.set(run.id, run);
        return {
          item: { id: "i1", message: "hi", cwd: tmp, sessionId: "" },
          run,
          sid0: "",
          pdef0: {},
          P: { id: "antigravity", authType: "antigravity", login: true },
          KEY: "",
          emit: () => {},
          sfile: () => null,
          cwdOfItem: () => tmp,
          projectDefaultsForCwd: () => ({}),
          issuePrivToken: () => "",
          acpAutoCompactLine: () => 0,
          port: { runTag: () => "[t]", saveRunMark: () => true, ensureUcHook: () => {}, publishState: () => {}, permView: (p) => p, holdLane: () => {}, setPermMode: () => {}, abortRun: () => {} },
          deps: {
            cliBin: fakeBin,
            existsSync: () => true,
            claudeSeal: async () => ({ ok: true }),
            codexSeal: async () => ({ ok: true }),
            ucPending: () => null,
            leftoverProcs: () => [],
            ucBeforeRun: () => [],
            projectRisks: () => riskSeq[Math.min(scanCount++, riskSeq.length - 1)],
            projectTrusted: () => false,
            askProjectTrust: async () => { askCalls++; return true; },
            trustProject: (...a) => trustCalls.push(a),
            fetchModels: async () => [],
            deviceMcpAcpServer: () => null,
            privCall: async () => ({ on: false }),
            checkSessionAsync: async () => { throw new Error("stop_after_trust"); },
          },
        };
      };

      bindEnginePorts(null);
      bindEnginePorts(AGY_ENGINE_PORTS);
      try {
        const toctouRes = await prepareRun(makePrepArgs([
          { fp: "fp-before", risks: ["AGENTS.md: instructions"] },
          { fp: "fp-mutated", risks: ["AGENTS.md: PROMPT_INJ_PIPE_SHELL"] },
        ]));
        assert.equal(askCalls, 1, "TOCTOU test must prompt user once");
        assert.equal(scanCount, 2, "TOCTOU test must re-hash projectRisks after user confirmation");
        assert.equal(toctouRes.status, "failed", "TOCTOU mutation during confirmation must fail closed");
        assert.equal(trustCalls.length, 0, "TOCTOU mutation must never persist trustProject");

        await assert.rejects(
          () => prepareRun(makePrepArgs([
            { fp: "fp-uncertain", risks: [".agents: > 100"], uncertain: true },
            { fp: "fp-uncertain", risks: [".agents: > 100"], uncertain: true },
          ])),
          /stop_after_trust/,
        );
        assert.equal(askCalls, 1, "uncertain scan must prompt user");
        assert.equal(scanCount, 2, "uncertain scan must re-verify after user confirmation");
        assert.equal(trustCalls.length, 0, "uncertain scan must allow single confirmed turn without caching permanent trust");
      } finally {
        RUNS.delete("r_p009_toctou");
        bindEnginePorts(null);
      }

      // 5) [55] syncAgyToolSummary protects user-modified plugin.json and extra files on language switch / English switch
      const pHome = path.join(tmp, "plugin-home");
      fs.mkdirSync(pHome, { recursive: true });
      assert.equal(syncAgyToolSummary("zh", pHome).changed, true);
      const pDir = path.join(pHome, ".gemini", "config", "plugins", "hachineo-tool-summary");
      const pjPath = path.join(pDir, "plugin.json");
      const customPj = JSON.stringify({ name: "hachineo-tool-summary", displayName: "My Custom Summary", managedBy: "HachiNeo", customFlag: true }, null, 2) + "\n";
      fs.writeFileSync(pjPath, customPj);
      assert.equal(syncAgyToolSummary("ja", pHome).skipped, "user-modified-manifest");
      assert.equal(fs.readFileSync(pjPath, "utf8"), customPj, "user-edited plugin.json must not be overwritten on language switch");
      assert.equal(syncAgyToolSummary("en", pHome).skipped, "user-modified-manifest");
      assert.equal(fs.readFileSync(pjPath, "utf8"), customPj, "user-edited plugin.json must not be deleted on English switch");
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  it("Stage 2C: imagegen blocks unauthorized savedPath roots & zstd rollouts discover/decompress/dedup cleanly", async () => {
    const zlib = await import("node:zlib");
    const { materializeCodexGeneratedImage } = await import("../gw/codex-imagegen.mjs");
    const { listCodexRolloutFiles, readRolloutFileStepsSync } = await import("../gw/codex-usage-rollout.mjs");
    const { findCodexRolloutFiles } = await import("../gw/session-rollout.mjs");
    const { CFG } = await import("../gw/config.mjs");
    const tmp = mkTmp("hachineo-stage2c-");
    let outsideDir = null;
    try {
      // 1) [32] savedPath outside authorized roots (strictly outside CFG.workspace even if TMPDIR is inside workspace)
      const realWs = CFG.workspace && fs.existsSync(CFG.workspace) ? fs.realpathSync(CFG.workspace) : "";
      const tmpInsideWs = Boolean(realWs && (tmp === realWs || tmp.startsWith(realWs + path.sep)));
      const extRoot = tmpInsideWs ? (outsideDir = fs.realpathSync(fs.mkdtempSync(path.join(path.dirname(realWs), "hachineo-stage2c-out-")))) : tmp;
      const extPng = path.join(extRoot, "outside.png");
      fs.writeFileSync(extPng, Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 13]));
      const blocked = materializeCodexGeneratedImage({ savedPath: extPng }, { workspace: path.join(tmp, "ws"), threadId: "t1", itemId: "i1" });
      assert.equal(blocked.ok, false);
      assert.equal(blocked.reason, "unauthorized_source_path");

      // 2) [33] .jsonl.zst discovery, deduplication against live .jsonl, and bounded decompression
      if (typeof zlib.zstdCompressSync === "function" && typeof zlib.zstdDecompressSync === "function") {
        const cHome = path.join(tmp, "codex-home");
        const sDir = path.join(cHome, "sessions", "2026", "12");
        fs.mkdirSync(sDir, { recursive: true });
        const zstSid = "11111111-2222-4333-8444-555555555555";
        const dupSid = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
        const zstPayload = [
          JSON.stringify({ type: "session_meta", payload: { id: zstSid, model: "gpt-5.4", model_provider: "codex-openai" } }),
          JSON.stringify({ type: "event_msg", timestamp: "2026-12-19T10:00:00Z", payload: { type: "token_count", info: { total_token_usage: { input_tokens: 1200, cached_input_tokens: 200, output_tokens: 300 } } } }),
        ].join("\n") + "\n";
        const zstPath = path.join(sDir, `rollout-2026-12-19T10-00-00-${zstSid}.jsonl.zst`);
        fs.writeFileSync(zstPath, zlib.zstdCompressSync(Buffer.from(zstPayload, "utf8")));
        const dupPlain = path.join(sDir, `rollout-2026-12-19T10-00-00-${dupSid}.jsonl`);
        fs.writeFileSync(dupPlain, JSON.stringify({ type: "session_meta", payload: { id: dupSid } }) + "\n");
        fs.writeFileSync(dupPlain + ".zst", zlib.zstdCompressSync(Buffer.from(JSON.stringify({ type: "session_meta", payload: { id: dupSid } }) + "\n")));

        const listed = listCodexRolloutFiles(path.join(cHome, "sessions"));
        assert.ok(listed.includes(zstPath), "must discover .jsonl.zst rollout");
        assert.ok(listed.includes(dupPlain), "must keep live .jsonl");
        assert.equal(listed.includes(dupPlain + ".zst"), false, "must deduplicate .jsonl.zst when live .jsonl exists");

        const st = fs.lstatSync(zstPath);
        const { steps, ctx } = readRolloutFileStepsSync(zstPath, st, null, 0);
        assert.equal(ctx.threadId, zstSid);
        assert.equal(steps.length, 1);
        assert.equal(steps[0].in, 1000);
        assert.equal(steps[0].cache, 200);
        assert.equal(steps[0].out, 300);

        const found = findCodexRolloutFiles(zstSid, { codexHome: cHome });
        assert.equal(found.length, 1);
        assert.equal(found[0].file, zstPath);
      }
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
      if (outsideDir) fs.rmSync(outsideDir, { recursive: true, force: true });
    }
  });
});
