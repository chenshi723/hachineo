import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1") {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-mcp-persist-test-")));
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(ownTmp, "home");
  process.env.CCAPP_WORKSPACE = path.join(ownTmp, "work");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}

const { createCodexPool, shardDirsOf, shardKeyOf } = await import("../gw/codex-pool.mjs");
const {
  computeShardConfigFingerprint,
  prepareShardDirs,
  readUserCodexMcpMap,
  rescueOrphanShardMcpServersIfNeeded,
} = await import("../gw/codex-pool-dirs.mjs");
const { parseCodexMcpFromToml, writeCodexMcpToml } = await import("../gw/engine-catalog.mjs");
const { resolveCodexSpawnSpec } = await import("../gw/codex-client.mjs");

const tmpDirs = [];
function mkTmp(prefix = "codex-mcp-persist-") {
  const d = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), prefix)));
  tmpDirs.push(d);
  return d;
}

function withCodexHomeEnv(userHome, fn) {
  const prev = process.env.CODEX_HOME;
  process.env.CODEX_HOME = userHome;
  const restore = () => {
    if (prev === undefined) delete process.env.CODEX_HOME;
    else process.env.CODEX_HOME = prev;
  };
  try {
    const out = fn();
    if (out && typeof out.then === "function") return out.finally(restore);
    restore();
    return out;
  } catch (err) {
    restore();
    throw err;
  }
}

function makeFakeClientFactory() {
  let seq = 4000;
  const created = [];
  const factory = (opts) => {
    const pid = ++seq;
    let alive = true;
    const c = {
      pid,
      opts,
      closed: false,
      isAlive: () => alive && !c.closed,
      async initialize() { return { userAgent: "fake-codex" }; },
      close() { alive = false; c.closed = true; },
    };
    created.push(c);
    return c;
  };
  return { factory, created };
}

after(() => {
  for (const d of tmpDirs) {
    try { fs.rmSync(d, { recursive: true, force: true }); } catch { /* 清理临时目录忽略 */ }
  }
  if (ownTmp) {
    try { fs.rmSync(ownTmp, { recursive: true, force: true }); } catch { /* 清理测试主目录忽略 */ }
  }
});

describe("Codex MCP shard persistence & child shell CODEX_HOME", () => {
  it("prepareShardDirs emits CODEX_HOME = userHome in [shell_environment_policy.set] while keeping shard codexHome isolated and caller shellEnv unmutated", async () => {
    const root = mkTmp("child-env-");
    const baseDir = path.join(root, "shards");
    const userHome = path.join(root, "user-codex");
    const cwd = path.join(root, "work");
    fs.mkdirSync(userHome, { recursive: true });
    fs.mkdirSync(cwd, { recursive: true });

    await withCodexHomeEnv(userHome, async () => {
      const info = shardKeyOf({ trustDomain: "trusted:proj", providerKey: "codex-chatgpt", authIdentity: "oauth" });
      const dirs = shardDirsOf(info, baseDir);
      assert.notEqual(path.resolve(dirs.codexHome), path.resolve(userHome));

      const callerShellEnv = { PATH: "/usr/bin:/bin", LANG: "C.UTF-8", CODEX_HOME: dirs.codexHome };
      const snapshot = { ...callerShellEnv };

      prepareShardDirs(dirs, info, baseDir, { cwd, trusted: true, shellEnv: callerShellEnv });

      // Caller shellEnv object must not be mutated
      assert.deepEqual(callerShellEnv, snapshot);

      // Isolated shard process itself still spawns with CODEX_HOME = dirs.codexHome
      const spawnSpec = resolveCodexSpawnSpec({ codexHome: dirs.codexHome, codexSqliteHome: dirs.codexSqliteHome });
      assert.equal(spawnSpec.env.CODEX_HOME, dirs.codexHome);

      // Shard config.toml must set CODEX_HOME = userHome inside [shell_environment_policy.set]
      const toml = fs.readFileSync(path.join(dirs.codexHome, "config.toml"), "utf8");
      const setIdx = toml.indexOf("[shell_environment_policy.set]");
      assert.ok(setIdx >= 0, "config.toml should emit [shell_environment_policy.set]");
      const setSection = toml.slice(setIdx);
      const expectedLine = `CODEX_HOME = ${JSON.stringify(path.resolve(userHome))}`;
      assert.ok(
        setSection.includes(expectedLine),
        `[shell_environment_policy.set] must contain ${expectedLine} (requires CODEX_HOME in SHELL_ENV_SET_EXACT)`,
      );
    });
  });

  it("rescueOrphanShardMcpServersIfNeeded rescues stdio & HTTP MCP servers, prefers newest shard, preserves existing/disabled global entries, and never resurrects deleted servers", () => {
    const root = mkTmp("rescue-");
    const baseDir = path.join(root, "shards");
    const userHome = path.join(root, "user-codex");
    fs.mkdirSync(userHome, { recursive: true });

    // Existing global MCP servers: one enabled ("keep-global"), one disabled ("disabled-global")
    fs.writeFileSync(
      path.join(userHome, "config.toml"),
      [
        "[mcp_servers.keep-global]",
        'url = "https://global.example/mcp"',
        "enabled = true",
        "",
        "[mcp_servers.disabled-global]",
        'command = "node"',
        'args = ["disabled.js"]',
        "enabled = false",
        "",
      ].join("\n"),
      { mode: 0o600 },
    );

    // Older shard with conflict ("serper"), unique stdio server ("local-fs"), and stale copies of global servers
    const oldShardHome = path.join(baseDir, "111111111111111111111111", "home");
    fs.mkdirSync(oldShardHome, { recursive: true });
    const oldCfg = path.join(oldShardHome, "config.toml");
    fs.writeFileSync(
      oldCfg,
      [
        "[mcp_servers.serper]",
        'url = "https://old-serper.example/mcp"',
        "[mcp_servers.serper.http_headers]",
        'X-API-KEY = "old-key"',
        "",
        "[mcp_servers.local-fs]",
        'command = "npx"',
        'args = ["-y", "@modelcontextprotocol/server-filesystem", "/work"]',
        "[mcp_servers.local-fs.env]",
        'FS_TOKEN = "stdio-secret"',
        "",
        "[mcp_servers.keep-global]",
        'url = "https://stale-shard-override.example/mcp"',
        "",
        "[mcp_servers.disabled-global]",
        'command = "node"',
        'args = ["should-not-overwrite.js"]',
        "enabled = true",
        "",
        "[mcp_servers.invalid-empty]",
        "enabled = true",
        "",
      ].join("\n"),
    );

    // Newer shard with updated "serper" HTTP MCP server
    const newShardHome = path.join(baseDir, "222222222222222222222222", "home");
    fs.mkdirSync(newShardHome, { recursive: true });
    const newCfg = path.join(newShardHome, "config.toml");
    fs.writeFileSync(
      newCfg,
      [
        "[mcp_servers.serper]",
        'url = "https://new-serper.example/mcp"',
        "[mcp_servers.serper.http_headers]",
        'X-API-KEY = "new-key"',
        'X-Extra = "yes"',
        "",
      ].join("\n"),
    );

    // Set explicit mtimes so newCfg is strictly newer than oldCfg
    const tOld = new Date("2026-01-01T00:00:00Z");
    const tNew = new Date("2026-06-01T00:00:00Z");
    fs.utimesSync(oldCfg, tOld, tOld);
    fs.utimesSync(newCfg, tNew, tNew);

    // Ignored directories: _sqlite, dotfile dir, symlink dir
    const sqliteHome = path.join(baseDir, "_sqlite", "home");
    fs.mkdirSync(sqliteHome, { recursive: true });
    fs.writeFileSync(path.join(sqliteHome, "config.toml"), '[mcp_servers.from-sqlite]\nurl = "https://bad.example"\n');

    const dotHome = path.join(baseDir, ".hidden", "home");
    fs.mkdirSync(dotHome, { recursive: true });
    fs.writeFileSync(path.join(dotHome, "config.toml"), '[mcp_servers.from-dot]\nurl = "https://bad.example"\n');

    const outsideDir = path.join(root, "outside-shard");
    fs.mkdirSync(path.join(outsideDir, "home"), { recursive: true });
    fs.writeFileSync(path.join(outsideDir, "home", "config.toml"), '[mcp_servers.from-symlink-dir]\nurl = "https://bad.example"\n');
    fs.symlinkSync(outsideDir, path.join(baseDir, "333333333333333333333333"), "dir");

    const first = rescueOrphanShardMcpServersIfNeeded(baseDir, userHome);
    assert.equal(first.skipped, false);
    assert.deepEqual(first.rescued, ["serper", "local-fs"]);

    // Marker file created with private mode (no group/other bits)
    const markerPath = path.join(baseDir, ".mcp-shard-rescue-v1");
    const mst = fs.lstatSync(markerPath);
    assert.ok(mst.isFile() && !mst.isSymbolicLink());
    assert.equal(mst.mode & 0o077, 0);

    // Verify merged global config.toml contents
    const globalList = parseCodexMcpFromToml(fs.readFileSync(path.join(userHome, "config.toml"), "utf8"));
    const byName = new Map(globalList.map((s) => [s.name, s]));
    assert.equal(byName.size, 4, "should have 2 pre-existing + 2 rescued MCP servers");

    // Existing servers untouched
    assert.equal(byName.get("keep-global")?.url, "https://global.example/mcp");
    assert.equal(byName.get("disabled-global")?.enabled, false);
    assert.deepEqual(byName.get("disabled-global")?.args, ["disabled.js"]);

    // Newest shard won for "serper"
    assert.equal(byName.get("serper")?.url, "https://new-serper.example/mcp");
    assert.deepEqual(byName.get("serper")?.headers, { "X-API-KEY": "new-key", "X-Extra": "yes" });

    // Stdio server rescued losslessly
    assert.equal(byName.get("local-fs")?.command, "npx");
    assert.deepEqual(byName.get("local-fs")?.args, ["-y", "@modelcontextprotocol/server-filesystem", "/work"]);
    assert.deepEqual(byName.get("local-fs")?.env, { FS_TOKEN: "stdio-secret" });

    // Ignored sources never rescued
    assert.equal(byName.has("from-sqlite"), false);
    assert.equal(byName.has("from-dot"), false);
    assert.equal(byName.has("from-symlink-dir"), false);
    assert.equal(byName.has("invalid-empty"), false);

    // User deliberately deletes "serper" later -> second rescue MUST skip and NEVER resurrect it
    withCodexHomeEnv(userHome, () => {
      const rm = writeCodexMcpToml(root, "remove", { name: "serper" });
      assert.equal(rm.ok, true);
    });
    const afterDelete = readUserCodexMcpMap(userHome);
    assert.equal(Boolean(afterDelete.serper), false);

    const second = rescueOrphanShardMcpServersIfNeeded(baseDir, userHome);
    assert.deepEqual(second, { rescued: [], skipped: true });
    assert.equal(Boolean(readUserCodexMcpMap(userHome).serper), false, "deleted MCP server must never be resurrected");
  });

  it("detects MCP additions in userHome/config.toml between turns, rotates warm READY shard, and immediately includes rescued MCP on first acquire", async () => {
    const root = mkTmp("fp-rotate-");
    const baseDir = path.join(root, "shards");
    const userHome = path.join(root, "user-codex");
    const cwd = path.join(root, "work");
    fs.mkdirSync(userHome, { recursive: true });
    fs.mkdirSync(cwd, { recursive: true });

    // Pre-seed an old orphaned shard with "legacy-mcp" before first acquireShard
    const orphanHome = path.join(baseDir, "aaaaaaaaaaaaaaaaaaaaaaaa", "home");
    fs.mkdirSync(orphanHome, { recursive: true });
    fs.writeFileSync(
      path.join(orphanHome, "config.toml"),
      '[mcp_servers.legacy-mcp]\nurl = "https://legacy.example/mcp"\n',
    );

    await withCodexHomeEnv(userHome, async () => {
      const { factory, created } = makeFakeClientFactory();
      const pool = createCodexPool({ shardsBaseDir: baseDir, clientFactory: factory });
      const opts = { trustDomain: "trusted:mcp-rot", providerKey: "codex-chatgpt", authIdentity: "oauth", cwd, trusted: true };
      try {
        // Turn 1: rescues legacy-mcp BEFORE fingerprinting and includes it immediately in shard config.toml
        const s1 = await pool.acquireShard(opts);
        assert.equal(created.length, 1);
        assert.equal(created[0].opts.codexHome, s1.dirs.codexHome);
        assert.notEqual(path.resolve(s1.dirs.codexHome), path.resolve(userHome));
        const toml1 = fs.readFileSync(path.join(s1.dirs.codexHome, "config.toml"), "utf8");
        assert.ok(toml1.includes("[mcp_servers.legacy-mcp]"), "rescued MCP must be projected on first shard launch");
        pool.releaseShard(s1);

        // Turn 2 (no config change): reuses warm READY shard with zero spurious restart
        const s1Reuse = await pool.acquireShard(opts);
        assert.equal(s1Reuse, s1);
        assert.equal(created.length, 1);
        pool.releaseShard(s1Reuse);

        // Simulate user/model running `codex mcp add serper ...` writing to canonical userHome/config.toml
        const fpBefore = computeShardConfigFingerprint(opts, { userHome }).fingerprint;
        const addRes = writeCodexMcpToml(root, "add", {
          name: "serper",
          url: "https://mcp.serper.dev/mcp",
          headers: { "X-API-KEY": "live-key" },
        });
        assert.equal(addRes.ok, true);
        const fpAfter = computeShardConfigFingerprint(opts, { userHome }).fingerprint;
        assert.notEqual(fpBefore, fpAfter, "adding MCP server to userHome/config.toml must change shard fingerprint");

        // Turn 3: warm shard rotates cleanly and new shard config.toml includes both legacy-mcp and serper
        const s2 = await pool.acquireShard(opts);
        assert.equal(created.length, 2, "warm READY shard must rotate when userHome MCP map changes");
        assert.equal(created[0].closed, true, "previous warm shard client must be closed on config_changed");
        const toml2 = fs.readFileSync(path.join(s2.dirs.codexHome, "config.toml"), "utf8");
        assert.ok(toml2.includes("[mcp_servers.legacy-mcp]"));
        assert.ok(toml2.includes("[mcp_servers.serper]"));
        assert.ok(toml2.includes('url = "https://mcp.serper.dev/mcp"'));
        pool.releaseShard(s2);
      } finally {
        pool.closeAll({ immediate: true });
      }
    });
  });

  it("startMaintenance triggers one-time orphan MCP rescue on gateway startup before any turn runs", async () => {
    const root = mkTmp("maint-rescue-");
    const baseDir = path.join(root, "shards");
    const userHome = path.join(root, "user-codex");
    fs.mkdirSync(userHome, { recursive: true });
    const orphanHome = path.join(baseDir, "bbbbbbbbbbbbbbbbbbbbbbbb", "home");
    fs.mkdirSync(orphanHome, { recursive: true });
    fs.writeFileSync(
      path.join(orphanHome, "config.toml"),
      '[mcp_servers.boot-rescued]\ncommand = "npx"\nargs = ["-y", "demo-mcp"]\n',
    );

    await withCodexHomeEnv(userHome, async () => {
      const { factory } = makeFakeClientFactory();
      const pool = createCodexPool({ shardsBaseDir: baseDir, clientFactory: factory });
      try {
        assert.equal(pool.startMaintenance({ force: true, intervalMs: 60_000 }), true);
        const globalMap = readUserCodexMcpMap(userHome);
        assert.equal(globalMap["boot-rescued"]?.command, "npx");
        assert.deepEqual(globalMap["boot-rescued"]?.args, ["-y", "demo-mcp"]);
      } finally {
        pool.stopMaintenance();
        pool.closeAll({ immediate: true });
      }
    });
  });

  it("writeCodexMcpToml preserves default_tools_approval_mode across add/edit/disable/enable and honors explicit codexHome without mutating process.env.CODEX_HOME", () => {
    const root = mkTmp("approval-mode-");
    const envCodexHome = path.join(root, "env-codex");
    const targetCodexHome = path.join(root, "target-codex");
    fs.mkdirSync(envCodexHome, { recursive: true });
    fs.mkdirSync(targetCodexHome, { recursive: true });

    withCodexHomeEnv(envCodexHome, () => {
      // Explicit codexHome writes to targetCodexHome, leaving envCodexHome untouched and process.env.CODEX_HOME unchanged
      const added = writeCodexMcpToml(
        root,
        "add",
        { name: "appr-http", url: "https://appr.example/mcp", default_tools_approval_mode: "approve" },
        { codexHome: targetCodexHome },
      );
      assert.equal(added.ok, true);
      assert.equal(process.env.CODEX_HOME, envCodexHome);
      assert.equal(fs.existsSync(path.join(envCodexHome, "config.toml")), false);

      let parsed = parseCodexMcpFromToml(fs.readFileSync(path.join(targetCodexHome, "config.toml"), "utf8"));
      assert.equal(parsed.find((s) => s.name === "appr-http")?.defaultToolsApprovalMode, "approve");

      // disable + enable preserve default_tools_approval_mode
      assert.equal(writeCodexMcpToml(root, "disable", { name: "appr-http" }, { codexHome: targetCodexHome }).ok, true);
      parsed = parseCodexMcpFromToml(fs.readFileSync(path.join(targetCodexHome, "config.toml"), "utf8"));
      assert.equal(parsed.find((s) => s.name === "appr-http")?.enabled, false);
      assert.equal(parsed.find((s) => s.name === "appr-http")?.defaultToolsApprovalMode, "approve");

      assert.equal(writeCodexMcpToml(root, "enable", { name: "appr-http" }, { codexHome: targetCodexHome }).ok, true);
      parsed = parseCodexMcpFromToml(fs.readFileSync(path.join(targetCodexHome, "config.toml"), "utf8"));
      assert.equal(parsed.find((s) => s.name === "appr-http")?.enabled, true);
      assert.equal(parsed.find((s) => s.name === "appr-http")?.defaultToolsApprovalMode, "approve");

      // edit without specifying approval mode preserves existing; specifying camelCase updates it
      assert.equal(writeCodexMcpToml(root, "edit", { name: "appr-http", url: "https://appr2.example/mcp" }, { codexHome: targetCodexHome }).ok, true);
      parsed = parseCodexMcpFromToml(fs.readFileSync(path.join(targetCodexHome, "config.toml"), "utf8"));
      assert.equal(parsed.find((s) => s.name === "appr-http")?.defaultToolsApprovalMode, "approve");

      assert.equal(
        writeCodexMcpToml(root, "edit", { name: "appr-http", url: "https://appr2.example/mcp", defaultToolsApprovalMode: "prompt" }, { codexHome: targetCodexHome }).ok,
        true,
      );
      parsed = parseCodexMcpFromToml(fs.readFileSync(path.join(targetCodexHome, "config.toml"), "utf8"));
      assert.equal(parsed.find((s) => s.name === "appr-http")?.defaultToolsApprovalMode, "prompt");
      assert.equal(process.env.CODEX_HOME, envCodexHome);
    });
  });

  it("rescueOrphanShardMcpServersIfNeeded preserves default_tools_approval_mode and never mutates process.env.CODEX_HOME", () => {
    const root = mkTmp("rescue-approval-");
    const baseDir = path.join(root, "shards");
    const envCodexHome = path.join(root, "unrelated-env-codex");
    const userHome = path.join(root, "user-codex");
    fs.mkdirSync(envCodexHome, { recursive: true });
    fs.mkdirSync(userHome, { recursive: true });

    const shardHome = path.join(baseDir, "cccccccccccccccccccccccc", "home");
    fs.mkdirSync(shardHome, { recursive: true });
    fs.writeFileSync(
      path.join(shardHome, "config.toml"),
      [
        "[mcp_servers.appr-rescued]",
        'url = "https://rescued-appr.example/mcp"',
        'default_tools_approval_mode = "approve"',
        "enabled = true",
        "",
      ].join("\n"),
    );

    withCodexHomeEnv(envCodexHome, () => {
      const res = rescueOrphanShardMcpServersIfNeeded(baseDir, userHome);
      assert.equal(res.skipped, false);
      assert.deepEqual(res.rescued, ["appr-rescued"]);
      assert.equal(process.env.CODEX_HOME, envCodexHome, "rescue must never mutate process.env.CODEX_HOME");
      assert.equal(fs.existsSync(path.join(envCodexHome, "config.toml")), false);
      const parsed = parseCodexMcpFromToml(fs.readFileSync(path.join(userHome, "config.toml"), "utf8"));
      assert.equal(parsed.find((s) => s.name === "appr-rescued")?.defaultToolsApprovalMode, "approve");
    });
  });

  it("blocks .mcp-shard-rescue-v1 marker when a candidate shard config.toml fails to read (non-ENOENT) and retries cleanly once readable", () => {
    const root = mkTmp("rescue-ioerr-");
    const baseDir = path.join(root, "shards");
    const userHome = path.join(root, "user-codex");
    fs.mkdirSync(userHome, { recursive: true });

    const shardHome = path.join(baseDir, "dddddddddddddddddddddddd", "home");
    fs.mkdirSync(shardHome, { recursive: true });
    const badCfg = path.join(shardHome, "config.toml");
    fs.writeFileSync(badCfg, '[mcp_servers.retry-mcp]\nurl = "https://retry.example/mcp"\n', { mode: 0o600 });

    const markerPath = path.join(baseDir, ".mcp-shard-rescue-v1");
    const isRoot = typeof process.getuid === "function" && process.getuid() === 0;
    const origReadFileSync = fs.readFileSync;
    try {
      if (!isRoot) {
        fs.chmodSync(badCfg, 0o000);
      } else {
        fs.readFileSync = (p, ...rest) => {
          if (path.resolve(String(p)) === path.resolve(badCfg)) {
            throw Object.assign(new Error("EACCES: permission denied"), { code: "EACCES" });
          }
          return origReadFileSync.call(fs, p, ...rest);
        };
      }
      const r1 = rescueOrphanShardMcpServersIfNeeded(baseDir, userHome);
      assert.equal(r1.skipped, false);
      assert.deepEqual(r1.rescued, []);
      assert.equal(fs.existsSync(markerPath), false, "non-ENOENT shard read error must block marker creation");
    } finally {
      if (!isRoot) {
        try { fs.chmodSync(badCfg, 0o600); } catch { /* 恢复权限忽略 */ }
      } else {
        fs.readFileSync = origReadFileSync;
      }
    }

    // Once readable, retry succeeds and writes marker
    const r2 = rescueOrphanShardMcpServersIfNeeded(baseDir, userHome);
    assert.equal(r2.skipped, false);
    assert.deepEqual(r2.rescued, ["retry-mcp"]);
    assert.equal(fs.existsSync(markerPath), true);
    assert.equal(readUserCodexMcpMap(userHome)["retry-mcp"]?.url, "https://retry.example/mcp");
  });

  it("aborts rescue without writing marker or resurrecting disabled MCP when global config.toml is oversized or symlinked, or userHome is a symlink", () => {
    // 1) Oversized global config.toml (> 1 MiB) containing enabled = false MCP
    const root1 = mkTmp("rescue-big-global-");
    const baseDir1 = path.join(root1, "shards");
    const userHome1 = path.join(root1, "user-codex");
    fs.mkdirSync(userHome1, { recursive: true });
    const bigGlobalCfg = path.join(userHome1, "config.toml");
    const bigContent = [
      "[mcp_servers.disabled-big]",
      'url = "https://disabled.example/mcp"',
      "enabled = false",
      `# ${"a".repeat(1024 * 1024 + 64)}`,
      "",
    ].join("\n");
    fs.writeFileSync(bigGlobalCfg, bigContent, { mode: 0o600 });

    const shardHome1 = path.join(baseDir1, "eeeeeeeeeeeeeeeeeeeeeeee", "home");
    fs.mkdirSync(shardHome1, { recursive: true });
    fs.writeFileSync(
      path.join(shardHome1, "config.toml"),
      '[mcp_servers.disabled-big]\nurl = "https://resurrected.example/mcp"\nenabled = true\n\n[mcp_servers.other-shard]\nurl = "https://other.example/mcp"\n',
    );

    const rBig = rescueOrphanShardMcpServersIfNeeded(baseDir1, userHome1);
    assert.deepEqual(rBig, { rescued: [], skipped: false, paused: true, reason: "invalid_user_toml" });
    assert.equal(fs.existsSync(path.join(baseDir1, ".mcp-shard-rescue-v1")), false, "oversized global config must not write marker");
    assert.equal(fs.readFileSync(bigGlobalCfg, "utf8"), bigContent, "oversized global config must stay completely unmodified and never resurrect disabled MCP");

    // 2) Symlinked userHome
    const root2 = mkTmp("rescue-sym-home-");
    const baseDir2 = path.join(root2, "shards");
    const realHome2 = path.join(root2, "real-home");
    const linkHome2 = path.join(root2, "link-home");
    fs.mkdirSync(realHome2, { recursive: true });
    fs.symlinkSync(realHome2, linkHome2, "dir");
    const shardHome2 = path.join(baseDir2, "ffffffffffffffffffffffff", "home");
    fs.mkdirSync(shardHome2, { recursive: true });
    fs.writeFileSync(path.join(shardHome2, "config.toml"), '[mcp_servers.sym-test]\nurl = "https://sym.example/mcp"\n');

    const rSymHome = rescueOrphanShardMcpServersIfNeeded(baseDir2, linkHome2);
    assert.deepEqual(rSymHome, { rescued: [], skipped: false, paused: true, reason: "invalid_user_home" });
    assert.equal(fs.existsSync(path.join(baseDir2, ".mcp-shard-rescue-v1")), false, "symlinked userHome must abort without writing marker");
    assert.equal(fs.existsSync(path.join(realHome2, "config.toml")), false);

    // 3) Symlinked global config.toml
    const root3 = mkTmp("rescue-sym-cfg-");
    const baseDir3 = path.join(root3, "shards");
    const userHome3 = path.join(root3, "user-codex");
    const outsideCfg3 = path.join(root3, "outside.toml");
    fs.mkdirSync(userHome3, { recursive: true });
    fs.writeFileSync(outsideCfg3, '[mcp_servers.disabled-sym]\nurl = "https://x.example"\nenabled = false\n');
    fs.symlinkSync(outsideCfg3, path.join(userHome3, "config.toml"), "file");
    const shardHome3 = path.join(baseDir3, "999999999999999999999999", "home");
    fs.mkdirSync(shardHome3, { recursive: true });
    fs.writeFileSync(path.join(shardHome3, "config.toml"), '[mcp_servers.disabled-sym]\nurl = "https://y.example"\nenabled = true\n');

    const rSymCfg = rescueOrphanShardMcpServersIfNeeded(baseDir3, userHome3);
    assert.deepEqual(rSymCfg, { rescued: [], skipped: false, paused: true, reason: "invalid_user_toml" });
    assert.equal(fs.existsSync(path.join(baseDir3, ".mcp-shard-rescue-v1")), false, "symlinked global config must abort without writing marker");
    assert.equal(fs.readFileSync(outsideCfg3, "utf8").includes("y.example"), false);

    // 4) Symlinked or oversized candidate shard config.toml pauses the entire rescue batch (Stage 4.2 P0-3 fail-closed)
    const root4 = mkTmp("rescue-bad-shard-");
    const baseDir4 = path.join(root4, "shards");
    const userHome4 = path.join(root4, "user-codex");
    fs.mkdirSync(userHome4, { recursive: true });
    const goodHome4 = path.join(baseDir4, "111111111111111111111111", "home");
    fs.mkdirSync(goodHome4, { recursive: true });
    fs.writeFileSync(path.join(goodHome4, "config.toml"), '[mcp_servers.good-one]\nurl = "https://good.example/mcp"\n');
    const symShardHome4 = path.join(baseDir4, "444444444444444444444444", "home");
    fs.mkdirSync(symShardHome4, { recursive: true });
    fs.symlinkSync(outsideCfg3, path.join(symShardHome4, "config.toml"), "file");
    const rBadSymShard = rescueOrphanShardMcpServersIfNeeded(baseDir4, userHome4);
    assert.equal(rBadSymShard.paused, true);
    assert.equal(rBadSymShard.reason, "legacy_candidate_invalid");
    assert.deepEqual(rBadSymShard.rescued, []);
    assert.equal(fs.existsSync(path.join(baseDir4, ".mcp-shard-rescue-v1")), false);

    fs.unlinkSync(path.join(symShardHome4, "config.toml"));
    fs.writeFileSync(
      path.join(symShardHome4, "config.toml"),
      `[mcp_servers.from-oversized]\nurl = "https://bad.example"\n# ${"x".repeat(1024 * 1024 + 32)}\n`,
    );
    const rBadBigShard = rescueOrphanShardMcpServersIfNeeded(baseDir4, userHome4);
    assert.equal(rBadBigShard.paused, true);
    assert.equal(rBadBigShard.reason, "legacy_candidate_oversized");
    assert.deepEqual(rBadBigShard.rescued, []);
    assert.equal(fs.existsSync(path.join(baseDir4, ".mcp-shard-rescue-v1")), false);
  });
});
