// v4pro 复核（0.6.10）三条行为不变量测试（原 a0610-main-v4pro.test.mjs 迁移，去除源码文本断言）：
// 会话表 5000 条 FIFO 上限、项目 git clone 真实路由参数安全护栏、发行版 cc-seal 校验失败 fail-closed 退出 4 与合法清单通过。
import { test } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

import { CFG } from "../gw/config.mjs";
import { AGY_ENGINE_PORTS } from "../gw/engine-agy-adapter.mjs";
import { bindEnginePorts, isEnginePortsBound } from "../gw/engine-port.mjs";
import { SESSIONS, upsertSessionRecord } from "../gw/runs.mjs";
import { noteAcpInit } from "../gw/run.mjs";
import { buildGitCloneArgs, routeProjects } from "../gw/projects.mjs";
import { serveRoutes } from "./fixtures/http-mock.mjs";
import { createTempDir, snapshotFile } from "./fixtures/tmp-env.mjs";

const SEAL_SCRIPT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "guard", "cc-seal.mjs");
const SYS_SH = fs.existsSync("/system/bin/sh") ? "/system/bin/sh" : "/bin/sh";

test("200-6-05：SESSIONS 超 5000 删最旧的", () => {
  const backup = [...SESSIONS.entries()];
  const wasBound = isEnginePortsBound();
  if (!wasBound) bindEnginePorts(AGY_ENGINE_PORTS);
  try {
    SESSIONS.clear();
    for (let i = 0; i < 5000; i++) upsertSessionRecord(`old-${i}`, { id: `old-${i}`, title: "" });
    assert.equal(SESSIONS.size, 5000);
    noteAcpInit({ id: "r-cap", text: "new turn", log: [] }, "new-5001");
    assert.equal(SESSIONS.size, 5000);
    assert.equal(SESSIONS.has("old-0"), false);
    assert.equal(SESSIONS.has("new-5001"), true);
  } finally {
    SESSIONS.clear();
    for (const [k, v] of backup) SESSIONS.set(k, v);
    if (!wasBound) bindEnginePorts(null);
  }
});

test("建项目克隆：真实 POST /api/projects (mode=git) 拉起的 git 参数禁 ext::/fsmonitor 且地址在 -- 之后", async () => {
  const { dir: fakeRoot, cleanup } = createTempDir("v4pro-git-wrap-", { registerAfter: false });
  const fakePre = path.join(fakeRoot, "pre");
  const fakeBin = path.join(fakeRoot, "bin");
  fs.mkdirSync(fakePre, { recursive: true });
  fs.mkdirSync(fakeBin, { recursive: true });
  const argvLog = path.join(fakeRoot, "git-argv.json");
  const helperPath = path.join(fakeRoot, "fake-git.mjs");
  fs.writeFileSync(helperPath, [
    'import fs from "node:fs";',
    `const logFile = ${JSON.stringify(argvLog)};`,
    "const args = process.argv.slice(2);",
    "fs.writeFileSync(logFile, JSON.stringify(args));",
    "const dest = args[args.length - 1];",
    'if (args.includes("clone") && dest) fs.mkdirSync(dest, { recursive: true });',
    "process.exit(0);",
  ].join("\n"));
  const gitWrapper = path.join(fakePre, "git");
  fs.writeFileSync(gitWrapper, `#!${SYS_SH}\nexec ${JSON.stringify(process.execPath)} ${JSON.stringify(helperPath)} "$@"\n`, { mode: 0o755 });

  const projSnap = snapshotFile(path.join(CFG.home, "ccapp-projects.json"), { registerAfter: false });
  const gcSnap = snapshotFile(path.join(CFG.home, ".gitconfig"), { registerAfter: false });
  const prevPath = process.env.PATH;
  const prevCcappBin = process.env.CCAPP_BIN;
  const wasBound = isEnginePortsBound();
  if (!wasBound) bindEnginePorts(AGY_ENGINE_PORTS);
  fs.mkdirSync(CFG.workspace, { recursive: true });

  const srv = await serveRoutes(routeProjects);
  let createdId = "";
  let clonedDir = "";
  try {
    process.env.PATH = `${fakePre}:${prevPath || ""}`;
    process.env.CCAPP_BIN = fakeBin;

    const projName = "v4pro-clone-real";
    const url = "https://example.invalid/repo.git";
    const whereRes = await srv.getJson(`/api/projects/where?name=${encodeURIComponent(projName)}`);
    assert.equal(whereRes.status, 200);
    const expectedDest = whereRes.json.path;
    clonedDir = expectedDest;

    const r = await srv.postJson("/api/projects", { name: projName, mode: "git", url });
    assert.equal(r.status, 200, JSON.stringify(r.json));
    assert.equal(r.json.ok, true);
    createdId = r.json.project.id;

    assert.equal(fs.existsSync(argvLog), true, "POST /api/projects 必须真实拉起 git 子进程");
    const spawnedArgv = JSON.parse(fs.readFileSync(argvLog, "utf8"));
    assert.deepEqual(spawnedArgv, buildGitCloneArgs(url, expectedDest));
    assert.deepEqual(spawnedArgv.slice(0, 4), ["-c", "protocol.ext.allow=never", "-c", "core.fsmonitor=false"]);
    assert.equal(spawnedArgv[spawnedArgv.indexOf("--") + 1], url, "仓库地址必须严格位于 -- 之后");
    assert.equal(spawnedArgv[spawnedArgv.indexOf("--") + 2], expectedDest);

    // 危险协议/选项注入地址在路由入口即被拦截，绝不拉起 git
    fs.rmSync(argvLog, { force: true });
    for (const badUrl of ["ext::sh -c evil", "--upload-pack=sh -c evil"]) {
      const badRes = await srv.postJson("/api/projects", { name: "v4pro-bad-url", mode: "git", url: badUrl });
      assert.equal(badRes.status, 400, `非法仓库地址 ${badUrl} 应返回 400`);
      assert.equal(fs.existsSync(argvLog), false, `非法仓库地址 ${badUrl} 不得拉起 git`);
    }

    // 直接构造器护栏回归校验
    const tricky = "--upload-pack=sh -c evil";
    const args = buildGitCloneArgs(tricky, expectedDest);
    assert.equal(args[args.indexOf("--") + 1], tricky, "仓库地址必须严格位于 -- 之后");
  } finally {
    if (createdId) {
      try { await srv.request(`/api/projects/${encodeURIComponent(createdId)}?withDir=1`, { method: "DELETE" }); } catch { /* 清理测试项目失败忽略 */ }
    }
    if (clonedDir) fs.rmSync(clonedDir, { recursive: true, force: true });
    if (prevPath === undefined) delete process.env.PATH; else process.env.PATH = prevPath;
    if (prevCcappBin === undefined) delete process.env.CCAPP_BIN; else process.env.CCAPP_BIN = prevCcappBin;
    projSnap.restore();
    gcSnap.restore();
    if (!wasBound) bindEnginePorts(null);
    await srv.close();
    cleanup();
  }
});

test("195-M.4 guard 半：核验失败直接 fail-closed 退出 4（不联网补核），匹配 sha256 退出 0", () => {
  const { dir: fakeHome } = createTempDir("v4pro-seal-");
  const env = { ...process.env, HOME: fakeHome, CCAPP_HOME: fakeHome, CCAPP_TEST: "1" };
  delete env.CCAPP_AGY;

  // 1) 缺失二进制与清单时必须立刻 fail-closed 退出 4
  const rMissing = spawnSync(process.execPath, [SEAL_SCRIPT, "--verify-only"], {
    encoding: "utf8",
    env,
    timeout: 15000,
  });
  assert.equal(rMissing.status, 4, `expected exit 4, got ${rMissing.status}; stderr=${rMissing.stderr}`);
  assert.match(rMissing.stderr || "", /HachiNeo:/);

  // 2) 越界二进制路径覆盖同样必须 fail-closed 退出 4
  const rogue = path.join(fakeHome, "rogue-agy");
  fs.writeFileSync(rogue, "#!/bin/sh\necho rogue\n", { mode: 0o755 });
  const rRogue = spawnSync(process.execPath, [SEAL_SCRIPT, "--verify-only", rogue], {
    encoding: "utf8",
    env,
    timeout: 15000,
  });
  assert.equal(rRogue.status, 4, `expected exit 4 for untrusted override, got ${rRogue.status}; stderr=${rRogue.stderr}`);
  assert.match(rRogue.stderr || "", /untrusted binary path override/);

  // 3) 受管目录 <fakeHome>/.local/share/hachineo/agy/1.0.0/agy + current -> 1.0.0 三条真实路径
  const agyRoot = path.join(fakeHome, ".local", "share", "hachineo", "agy");
  const verDir = path.join(agyRoot, "1.0.0");
  fs.mkdirSync(verDir, { recursive: true });
  const binContent = "#!/bin/sh\necho managed-agy-1.0.0\n";
  const agyBin = path.join(verDir, "agy");
  fs.writeFileSync(agyBin, binContent, { mode: 0o755 });
  fs.symlinkSync("1.0.0", path.join(agyRoot, "current"));
  const manifestPath = path.join(verDir, "manifest.json");

  // 3a) 无 manifest.json：快速离线 fail-closed 退出 4，stderr 含 no local manifest（不联网补核）
  const t0 = Date.now();
  const rNoManifest = spawnSync(process.execPath, [SEAL_SCRIPT, "--verify-only"], {
    encoding: "utf8",
    env,
    timeout: 15000,
  });
  const elapsedNoManifest = Date.now() - t0;
  assert.equal(rNoManifest.status, 4, `expected exit 4 without manifest, got ${rNoManifest.status}; stderr=${rNoManifest.stderr}`);
  assert.match(rNoManifest.stderr || "", /no local manifest/);
  assert.ok(elapsedNoManifest < 5000, `缺失清单应快速离线退出 4，实际耗时 ${elapsedNoManifest}ms`);

  // 3b) sha256 不匹配的 manifest.json：fail-closed 退出 4，stderr 含 sha256 mismatch
  fs.writeFileSync(manifestPath, JSON.stringify({ version: "1.0.0", sha256: "0".repeat(64) }));
  const rMismatch = spawnSync(process.execPath, [SEAL_SCRIPT, "--verify-only"], {
    encoding: "utf8",
    env,
    timeout: 15000,
  });
  assert.equal(rMismatch.status, 4, `expected exit 4 on sha256 mismatch, got ${rMismatch.status}; stderr=${rMismatch.stderr}`);
  assert.match(rMismatch.stderr || "", /sha256 mismatch/);

  // 3c) sha256 匹配的 manifest.json：校验通过退出 0
  const goodSha = crypto.createHash("sha256").update(binContent).digest("hex");
  fs.writeFileSync(manifestPath, JSON.stringify({ version: "1.0.0", sha256: goodSha }));
  const rMatch = spawnSync(process.execPath, [SEAL_SCRIPT, "--verify-only"], {
    encoding: "utf8",
    env,
    timeout: 15000,
  });
  assert.equal(rMatch.status, 0, `expected exit 0 on matching sha256, got ${rMatch.status}; stderr=${rMatch.stderr}`);
});
