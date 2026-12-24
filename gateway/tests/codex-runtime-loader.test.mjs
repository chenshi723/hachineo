import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1") {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-runtime-loader-")));
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(ownTmp, "home");
  process.env.CCAPP_WORKSPACE = path.join(ownTmp, "work");
  process.env.CCAPP_RUNTIME = path.join(ownTmp, "files");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_RUNTIME, { recursive: true });
}

const { MAX_LINE_BUFFER_BYTES, createCodexClient, isPidAlive, resolveCodexSpawnSpec } = await import("../gw/codex-client.mjs");
const { createCodexPool } = await import("../gw/codex-pool.mjs");
const { applyLoaderBinEnv, ensureLoaderBin, resetLoaderBinCache } = await import("../gw/loader-bin.mjs");
const { ensureLoaderBin: claudeEnsureLoaderBin } = await import("../gw/claude.mjs");

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
const CODEX_WRAPPER = path.join(REPO_ROOT, "android", "assets", "bin", "codex");
const SYS_SH = fs.existsSync("/system/bin/sh") ? "/system/bin/sh" : "/bin/sh";

const tmpDirs = [];
function mkTmp(prefix = "codex-rt-") {
  const d = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), prefix)));
  tmpDirs.push(d);
  return d;
}

after(() => {
  for (const d of tmpDirs) {
    try { fs.rmSync(d, { recursive: true, force: true }); } catch { /* 清理临时目录忽略 */ }
  }
  if (ownTmp) {
    try { fs.rmSync(ownTmp, { recursive: true, force: true }); } catch { /* 清理测试隔离根目录忽略 */ }
  }
});

async function waitUntilDead(pid, timeoutMs = 3000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (!isPidAlive(pid)) return true;
    await new Promise((r) => setTimeout(r, 40));
  }
  return !isPidAlive(pid);
}

describe("codex runtime, process group kill, >16MB stdout & loader-bin (M-01/M-02)", () => {
  it("spawns detached process group, injects CCAPP_RUN=1 & CCAPP_PRIV_SESS, and tree-kills grandchildren on close", async () => {
    const GRANDCHILD_SERVER = `
      const { spawn } = require('node:child_process');
      const rl = require('node:readline').createInterface({ input: process.stdin, crlfDelay: Infinity });
      const write = (o) => process.stdout.write(JSON.stringify(o) + '\\n');
      const gc = spawn(process.execPath, ['-e', 'setInterval(() => {}, 10000)'], { stdio: 'inherit' });
      rl.on('line', (line) => {
        if (!line.trim()) return;
        const msg = JSON.parse(line);
        if (msg.method === 'inspect') {
          write({ id: msg.id, result: { pid: process.pid, gcPid: gc.pid, run: process.env.CCAPP_RUN, privSess: process.env.CCAPP_PRIV_SESS } });
        }
      });
    `;

    // 1. Immediate close (SIGKILL to -pgid) kills both child and grandchild
    const c1 = createCodexClient({
      spawnSpec: { command: process.execPath, args: ["-e", GRANDCHILD_SERVER] },
      env: { CCAPP_PRIV_SESS: "priv-sess-token-1" },
    });
    let gcPid1 = 0;
    try {
      const info = await c1.request("inspect", {});
      assert.equal(info.run, "1");
      assert.equal(info.privSess, "priv-sess-token-1");
      gcPid1 = info.gcPid;
      assert.equal(isPidAlive(gcPid1), true);
      c1.close({ immediate: true });
      assert.equal(await waitUntilDead(c1.pid), true, "child must exit");
      assert.equal(await waitUntilDead(gcPid1), true, "grandchild must be killed by process-group tree kill");
    } finally {
      if (gcPid1 && isPidAlive(gcPid1)) { try { process.kill(gcPid1, "SIGKILL"); } catch { /* 兜底清理忽略 */ } }
    }

    // 2. Graceful close where leader exits on stdin EOF leaving grandchild holding stdio open -> orphan sweep kills grandchild
    const GRACEFUL_ORPHAN_SERVER = `
      const { spawn } = require('node:child_process');
      const rl = require('node:readline').createInterface({ input: process.stdin, crlfDelay: Infinity });
      const write = (o) => process.stdout.write(JSON.stringify(o) + '\\n');
      const gc = spawn(process.execPath, ['-e', 'setInterval(() => {}, 10000)'], { stdio: 'inherit' });
      rl.on('line', (line) => {
        if (!line.trim()) return;
        const msg = JSON.parse(line);
        if (msg.method === 'inspect') write({ id: msg.id, result: { gcPid: gc.pid } });
      });
      rl.on('close', () => process.exit(0));
    `;
    const c2 = createCodexClient({
      spawnSpec: { command: process.execPath, args: ["-e", GRACEFUL_ORPHAN_SERVER] },
    });
    let gcPid2 = 0;
    try {
      const info = await c2.request("inspect", {});
      gcPid2 = info.gcPid;
      assert.equal(isPidAlive(gcPid2), true);
      c2.close({ graceMs: 150 });
      assert.equal(await waitUntilDead(c2.pid), true, "graceful child must exit");
      assert.equal(await waitUntilDead(gcPid2), true, "orphaned grandchild must be killed after leader exit");
    } finally {
      if (gcPid2 && isPidAlive(gcPid2)) { try { process.kill(gcPid2, "SIGKILL"); } catch { /* 兜底清理忽略 */ } }
    }
  });

  it("discards real >16MB stdout frame to newline boundary, rejects pending RPC without hanging, and recovers for next frame", async () => {
    const OVERSIZED_SERVER = `
      const rl = require('node:readline').createInterface({ input: process.stdin, crlfDelay: Infinity });
      const write = (o) => process.stdout.write(JSON.stringify(o) + '\\n');
      rl.on('line', (line) => {
        if (!line.trim()) return;
        const msg = JSON.parse(line);
        if (msg.method === 'huge') {
          // Stream >16MB single JSONL line in chunks without newline until the end
          process.stdout.write('{"id":' + msg.id + ',"result":{"blob":"');
          const chunk = 'A'.repeat(256 * 1024);
          for (let i = 0; i < 68; i++) process.stdout.write(chunk); // 17 MB > 16 MB limit
          process.stdout.write('"}}\\n');
          return;
        }
        if (msg.method === 'ping') {
          write({ id: msg.id, result: { pong: true, seq: msg.params?.seq || 0 } });
        }
      });
      rl.on('close', () => process.exit(0));
    `;

    assert.equal(MAX_LINE_BUFFER_BYTES, 64 * 1024 * 1024, "default frame buffer limit raised to 64 MiB for image generation");
    const client = createCodexClient({
      spawnSpec: { command: process.execPath, args: ["-e", OVERSIZED_SERVER] },
      maxLineBufferBytes: 16 * 1024 * 1024,
    });
    try {
      const ok1 = await client.request("ping", { seq: 1 }, 5000);
      assert.deepEqual(ok1, { pong: true, seq: 1 });

      // Oversized >16MB frame MUST reject cleanly with CODEX_FRAME_TOO_LARGE instead of hanging
      await assert.rejects(
        () => client.request("huge", {}, 10_000),
        (err) => err?.code === "CODEX_FRAME_TOO_LARGE",
      );

      // Subsequent frame after the newline boundary MUST parse cleanly without corruption
      const ok2 = await client.request("ping", { seq: 2 }, 5000);
      assert.deepEqual(ok2, { pong: true, seq: 2 });
    } finally {
      const exitP = new Promise((r) => client.child.once("exit", r));
      client.close({ graceMs: 300 });
      await exitP;
    }
  });

  it("ensureLoaderBin (shared with claude.mjs) scans ~/.codnexture/bin, prepends PATH, overrides SHELL, and flows into shard config.toml", async () => {
    assert.equal(claudeEnsureLoaderBin, ensureLoaderBin, "claude.mjs must re-export shared ensureLoaderBin from loader-bin.mjs");
    resetLoaderBinCache();

    const root = mkTmp("loader-bin-");
    const fakeHome = path.join(root, "home");
    const fakePrefix = path.join(root, "usr");
    const loaderBin = path.join(root, "loader-bin");
    const loaderRun = path.join(root, "libccrun.so");
    const staticRun = path.join(root, "libccstaticrun.so");

    fs.mkdirSync(path.join(fakeHome, ".codnexture", "bin"), { recursive: true });
    fs.mkdirSync(path.join(fakeHome, ".hachineo", "bin"), { recursive: true });
    fs.mkdirSync(path.join(fakePrefix, "bin"), { recursive: true });
    fs.writeFileSync(loaderRun, "#!/bin/sh\n", { mode: 0o755 });
    fs.writeFileSync(staticRun, "#!/bin/sh\n", { mode: 0o755 });
    fs.writeFileSync(path.join(fakeHome, ".codnexture", "bin", "codex-helper"), "#!/bin/sh\n", { mode: 0o755 });
    fs.writeFileSync(path.join(fakeHome, ".hachineo", "bin", "hachi-tool"), "#!/bin/sh\n", { mode: 0o755 });
    fs.writeFileSync(path.join(fakePrefix, "bin", "bash"), "#!/bin/sh\n", { mode: 0o755 });

    // Direct mode must NOT activate loader-bin
    assert.equal(ensureLoaderBin({ CCAPP_EXEC: "direct", CCAPP_LOADER_RUN: loaderRun, CCAPP_LOADER_BIN: loaderBin }), "");

    // Loader mode prepares shims including ~/.codnexture/bin and ~/.hachineo/bin
    const env = {
      HOME: fakeHome,
      PREFIX: fakePrefix,
      PATH: `${fakePrefix}/bin:/system/bin`,
      SHELL: `${fakePrefix}/bin/bash`,
      CCAPP_EXEC: "loader",
      CCAPP_LOADER_RUN: loaderRun,
      CCAPP_LOADER_BIN: loaderBin,
      CCAPP_STATIC_RUN: staticRun,
    };
    const lb = applyLoaderBinEnv(env);
    assert.equal(lb, loaderBin);
    assert.equal(fs.readlinkSync(path.join(loaderBin, "bash")), loaderRun);
    assert.equal(fs.readlinkSync(path.join(loaderBin, "codex-helper")), loaderRun);
    assert.equal(fs.readlinkSync(path.join(loaderBin, "hachi-tool")), loaderRun);
    assert.equal(env.SHELL, path.join(loaderBin, "bash"));
    assert.equal(env.CCAPP_SHELL, `${fakePrefix}/bin/bash`);
    assert.equal(env.PATH.split(":")[0], loaderBin);

    // resolveCodexSpawnSpec wires loader-bin, SHELL, PATH, CCAPP_RUN=1, and static-run in loader mode
    const specLoader = resolveCodexSpawnSpec({
      codexBin: path.join(fakeHome, ".codnexture", "bin", "codex"),
      env: {
        HOME: fakeHome,
        PREFIX: fakePrefix,
        PATH: `${fakePrefix}/bin:/system/bin`,
        SHELL: `${fakePrefix}/bin/bash`,
        CCAPP_EXEC: "loader",
        CCAPP_LOADER_RUN: loaderRun,
        CCAPP_LOADER_BIN: loaderBin,
        CCAPP_STATIC_RUN: staticRun,
      },
    });
    assert.equal(specLoader.command, staticRun);
    assert.equal(specLoader.env.SHELL, path.join(loaderBin, "bash"));
    assert.equal(specLoader.env.PATH.split(":")[0], loaderBin);
    assert.equal(specLoader.env.CCAPP_RUN, "1");

    // resolveCodexSpawnSpec does NOT force staticRun from env when CCAPP_EXEC=direct
    const specDirect = resolveCodexSpawnSpec({
      codexBin: path.join(fakeHome, ".codnexture", "bin", "codex"),
      env: {
        CCAPP_EXEC: "direct",
        CCAPP_STATIC_RUN: staticRun,
        SHELL: `${fakePrefix}/bin/bash`,
      },
    });
    assert.equal(specDirect.command, path.join(fakeHome, ".codnexture", "bin", "codex"));
    assert.equal(specDirect.env.SHELL, `${fakePrefix}/bin/bash`);

    // codex-pool writes loader-bin SHELL/PATH/LD_PRELOAD/hardened-git into shard config.toml [shell_environment_policy.set]
    const capturedOpts = [];
    const pool = createCodexPool({
      shardsBaseDir: mkTmp("shards-loader-"),
      clientFactory: (opts) => {
        capturedOpts.push(opts);
        return { pid: 99999, closed: false, isAlive: () => true, initialize: async () => ({}), close: () => {} };
      },
    });
    try {
      const shard = await pool.acquireShard({
        cwd: root,
        runId: "run_loader_1",
        clientOptions: {
          env: {
            HOME: fakeHome,
            PREFIX: fakePrefix,
            PATH: `${fakePrefix}/bin:/system/bin`,
            SHELL: `${fakePrefix}/bin/bash`,
            CCAPP_EXEC: "loader",
            CCAPP_LOADER_RUN: loaderRun,
            CCAPP_LOADER_BIN: loaderBin,
            LD_PRELOAD: "/apk/libccexecshimb.so",
            TERMUX_EXEC__SYSTEM_LINKER_EXEC__MODE: "force",
            CCAPP_PRIV_SOCK: "/data/user/0/ha.chi.codnexture/files/.priv.sock",
            HTTPS_PROXY: "http://codex:secret@127.0.0.1:41234",
            OPENAI_API_KEY: "sk-proj-abcdefghijklmnopqrstuvwxyz123456",
          },
        },
      });
      const toml = fs.readFileSync(path.join(shard.dirs.codexHome, "config.toml"), "utf8");
      assert.match(toml, /inherit = "all"/);
      assert.match(toml, new RegExp(`SHELL = ${JSON.stringify(path.join(loaderBin, "bash")).replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}`));
      assert.match(toml, /CCAPP_LOADER_BIN = /);
      assert.match(toml, /LD_PRELOAD = "\/apk\/libccexecshimb\.so"/);
      assert.match(toml, /TERMUX_EXEC__SYSTEM_LINKER_EXEC__MODE = "force"/);
      assert.match(toml, /CCAPP_PRIV_SOCK = /);
      assert.match(toml, /GIT_CONFIG_KEY_0 = "core\.fsmonitor"/);
      const setPart = toml.split("[shell_environment_policy.set]\n")[1] || "";
      assert.doesNotMatch(setPart, /^HTTPS_PROXY\s*=/m);
      assert.doesNotMatch(setPart, /^OPENAI_API_KEY\s*=/m);
      assert.equal(capturedOpts[0].env.SHELL, path.join(loaderBin, "bash"));
      assert.equal(capturedOpts[0].env.CCAPP_RUN, "1");
    } finally {
      pool.closeAll({ immediate: true });
    }
  });

  it("android/assets/bin/codex prepares loader-bin + SHELL/PATH in loader mode and execs directly in direct mode", () => {
    const SYS_ECHO = fs.existsSync("/system/bin/echo") ? "/system/bin/echo" : "/bin/echo";
    const SYS_ENV = fs.existsSync("/system/bin/env") ? "/system/bin/env" : "/usr/bin/env";
    const root = mkTmp("bin-codex-");
    const fakePrefix = path.join(root, "usr");
    const loaderBin = path.join(root, "loader-bin");
    const loaderRun = path.join(root, "libccrun.so");
    const fakeCodex = path.join(root, "codex.real");

    fs.mkdirSync(path.join(fakePrefix, "bin"), { recursive: true });
    fs.writeFileSync(path.join(fakePrefix, "bin", "bash"), "#!/bin/sh\n", { mode: 0o644 });
    fs.writeFileSync(path.join(fakePrefix, "bin", "node"), "#!/bin/sh\n", { mode: 0o644 });
    fs.writeFileSync(loaderRun, "loader-stub", { mode: 0o644 });
    // Non-executable ELF placeholder (mirrors targetSdk 36 app_data_file where -x is false)
    fs.writeFileSync(fakeCodex, "fake-static-codex-elf", { mode: 0o644 });

    // 1. CCAPP_EXEC=loader with static-run -> prepares loader-bin/{bash,sh,node} and execs static-run Mode A
    const outStatic = execFileSync(SYS_SH, [CODEX_WRAPPER, "--version"], {
      encoding: "utf8",
      env: {
        PATH: `${fakePrefix}/bin:/system/bin:/usr/bin:/bin`,
        PREFIX: fakePrefix,
        SHELL: `${fakePrefix}/bin/bash`,
        CCAPP_CODEX_BIN: fakeCodex,
        CCAPP_EXEC: "loader",
        CCAPP_LOADER_BIN: loaderBin,
        CCAPP_LOADER_RUN: loaderRun,
        CCAPP_STATIC_RUN: SYS_ECHO,
      },
    });
    assert.equal(outStatic.trim(), `--ccapp-static-exec ${fakeCodex} -- codex --version`);
    assert.equal(fs.readlinkSync(path.join(loaderBin, "bash")), loaderRun);
    assert.equal(fs.readlinkSync(path.join(loaderBin, "sh")), loaderRun);
    assert.equal(fs.readlinkSync(path.join(loaderBin, "node")), loaderRun);

    // 2. CCAPP_EXEC=loader env propagation -> exports SHELL=$CCAPP_LOADER_BIN/bash, CCAPP_SHELL, prepends PATH
    const outLoaderEnv = execFileSync(SYS_SH, [CODEX_WRAPPER], {
      encoding: "utf8",
      env: {
        PATH: `${fakePrefix}/bin:/system/bin:/usr/bin:/bin`,
        PREFIX: fakePrefix,
        SHELL: `${fakePrefix}/bin/bash`,
        CCAPP_CODEX_BIN: SYS_ENV,
        CCAPP_EXEC: "loader",
        CCAPP_LOADER_BIN: loaderBin,
        CCAPP_LOADER_RUN: loaderRun,
        CCAPP_STATIC_RUN: "",
        CCAPP_NATIVE_LIB: "",
      },
    });
    assert.match(outLoaderEnv, new RegExp(`^SHELL=${loaderBin.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}/bash$`, "m"));
    assert.match(outLoaderEnv, new RegExp(`^CCAPP_SHELL=${fakePrefix.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}/bin/bash$`, "m"));
    assert.match(outLoaderEnv, new RegExp(`^PATH=${loaderBin.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}:`, "m"));

    // 3. CCAPP_EXEC=direct with executable codex binary -> bypasses static-run and does not touch loader-bin
    const outDirect = execFileSync(SYS_SH, [CODEX_WRAPPER], {
      encoding: "utf8",
      env: {
        PATH: `${fakePrefix}/bin:/system/bin:/usr/bin:/bin`,
        PREFIX: fakePrefix,
        SHELL: `${fakePrefix}/bin/bash`,
        CCAPP_CODEX_BIN: SYS_ENV,
        CCAPP_EXEC: "direct",
        CCAPP_LOADER_BIN: path.join(root, "unused-loader-bin"),
        CCAPP_LOADER_RUN: loaderRun,
        CCAPP_STATIC_RUN: SYS_ECHO,
      },
    });
    assert.doesNotMatch(outDirect, /--ccapp-static-exec/);
    assert.match(outDirect, new RegExp(`^SHELL=${fakePrefix.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}/bin/bash$`, "m"));
    assert.equal(fs.existsSync(path.join(root, "unused-loader-bin")), false);

    // 4. CCAPP_EXEC=direct with non-executable binary (! -x) -> falls back to static-run
    const outFallback = execFileSync(SYS_SH, [CODEX_WRAPPER, "exec"], {
      encoding: "utf8",
      env: {
        PATH: `${fakePrefix}/bin:/system/bin:/usr/bin:/bin`,
        PREFIX: fakePrefix,
        SHELL: `${fakePrefix}/bin/bash`,
        CCAPP_CODEX_BIN: fakeCodex,
        CCAPP_EXEC: "direct",
        CCAPP_STATIC_RUN: SYS_ECHO,
      },
    });
    assert.equal(outFallback.trim(), `--ccapp-static-exec ${fakeCodex} -- codex exec`);
  });
});
