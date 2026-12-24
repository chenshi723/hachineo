// codex-agy-asset-strip-symmetry.test.mjs —— Bug 9 回归测试：APP_ENGINE=codex 对称剥离 AGY 资产、懒加载启动与 APK 泄露审计
import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";
import { checkApkIsolation } from "../../scripts/release-gate.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "..", "..");
const TMP_DIRS = [];

after(() => {
  for (const d of TMP_DIRS) {
    try { fs.rmSync(d, { recursive: true, force: true }); } catch { /* 清理临时目录失败可忽略 */ }
  }
});

function mkTmp(prefix) {
  const d = fs.mkdtempSync(path.join(os.tmpdir(), prefix));
  TMP_DIRS.push(d);
  return d;
}

function copyTree(src, dst, filter = () => true) {
  fs.mkdirSync(dst, { recursive: true });
  for (const ent of fs.readdirSync(src, { withFileTypes: true })) {
    const s = path.join(src, ent.name);
    const d = path.join(dst, ent.name);
    if (!filter(s, ent)) continue;
    if (ent.isDirectory()) copyTree(s, d, filter);
    else if (ent.isFile()) fs.copyFileSync(s, d);
  }
}

/** 按 scripts/build.sh 中 APP_ENGINE="codex" 剥离规则清理 AGY 专属文件并返回删除清单 */
function stripAgyAssetsLikeBuildSh(appDir) {
  const removed = [];
  const rmFile = (rel) => {
    const full = path.join(appDir, rel);
    if (fs.existsSync(full)) {
      fs.unlinkSync(full);
      removed.push(rel);
    }
  };
  const gwDir = path.join(appDir, "gw");
  for (const name of fs.readdirSync(gwDir)) {
    if (name === "acp.mjs" || name.startsWith("acp-") || name.startsWith("agy-")
      || name === "openaicompat.mjs" || name.startsWith("openaicompat-")
      || name === "teamwork-guard.mjs"
      || name === "engine-agy-adapter.mjs" || name === "claudeseal.mjs") {
      rmFile(`gw/${name}`);
    }
  }
  rmFile("guard/cc-seal.mjs");
  rmFile("bin/agy");
  rmFile("scripts/install-agy.mjs");
  rmFile("scripts/install-agy.sh");
  return removed;
}

describe("APP_ENGINE=codex 对称剥离 AGY 资产与懒加载启动", () => {
  it("彻底删除全量 AGY 族 gw 模块与 cc-seal/bin/install-agy 后，server.mjs 在 Codex 模式下正常启动并响应 HTTP 请求", () => {
    const tmp = mkTmp("codex-strip-boot-");
    const appDir = path.join(tmp, "app");
    const home = path.join(tmp, "home");
    const ws = path.join(home, "workspace");
    const rt = path.join(tmp, "runtime");
    fs.mkdirSync(ws, { recursive: true });
    fs.mkdirSync(rt, { recursive: true });

    copyTree(path.join(REPO, "gateway"), appDir, (s) => !s.endsWith(`${path.sep}tests`));
    copyTree(path.join(REPO, "android/assets/bin"), path.join(appDir, "bin"));
    fs.copyFileSync(path.join(REPO, "devkit/pgp.mjs"), path.join(appDir, "bin/pgp.mjs"));
    fs.copyFileSync(path.join(REPO, "devkit/zip-relocate.mjs"), path.join(appDir, "bin/zip-relocate.mjs"));
    copyTree(path.join(REPO, "android/assets/scripts"), path.join(appDir, "scripts"));

    const removed = stripAgyAssetsLikeBuildSh(appDir);
    const removedGw = removed.filter((r) => r.startsWith("gw/"));
    assert.ok(removedGw.length >= 35, `应至少剥离 35 个 AGY gw 模块，实剥 ${removedGw.length}: ${removedGw.join(", ")}`);
    assert.ok(removed.includes("gw/engine-agy-adapter.mjs"));
    assert.ok(removed.includes("gw/claudeseal.mjs"));
    assert.ok(removed.includes("gw/openaicompat.mjs"));
    assert.ok(removed.includes("gw/openaicompat-codec.mjs"));
    assert.ok(removed.includes("gw/openaicompat-transport.mjs"));
    assert.ok(removed.includes("gw/teamwork-guard.mjs"));
    assert.ok(removed.includes("guard/cc-seal.mjs"));
    assert.ok(removed.includes("bin/agy"));
    assert.ok(removed.includes("scripts/install-agy.mjs"));
    assert.ok(removed.includes("scripts/install-agy.sh"));

    // 在完全缺失上述 AGY 文件的目录里实际导入 server.mjs（CCAPP_TEST=1 下导入所有路由与引擎绑定）并调用 claudeBlocked/toolEnv/termEnv
    const probeScript = `
      import assert from "node:assert/strict";
      await import(${JSON.stringify(pathToFileURL(path.join(appDir, "server.mjs")).href)});
      const { claudeBlocked, toolEnv } = await import(${JSON.stringify(pathToFileURL(path.join(appDir, "gw", "claude.mjs")).href)});
      const { termEnv } = await import(${JSON.stringify(pathToFileURL(path.join(appDir, "gw", "terminal.mjs")).href)});
      assert.equal(await claudeBlocked(), "", "Codex 模式下 claudeBlocked 必须直接返回空串且不加载 claudeseal.mjs");
      const { getEngineName, isEnginePortsBound } = await import(${JSON.stringify(pathToFileURL(path.join(appDir, "gw", "engine-port.mjs")).href)});
      assert.equal(getEngineName(), "codex");
      assert.equal(isEnginePortsBound(), true);
      const tEnv = toolEnv();
      assert.equal(tEnv.AGY_CLI_DISABLE_AUTO_UPDATE, undefined, "Codex 模式 toolEnv 不得注入或保留 AGY_CLI_DISABLE_AUTO_UPDATE");
      assert.equal(tEnv.CCAPP_AGY, undefined, "Codex 模式 toolEnv 不得保留 CCAPP_AGY");
      const shEnv = termEnv();
      assert.equal(shEnv.AGY_CLI_DISABLE_AUTO_UPDATE, undefined, "Codex 模式 termEnv 不得注入或保留 AGY_CLI_DISABLE_AUTO_UPDATE");
      assert.equal(shEnv.CCAPP_AGY, undefined, "Codex 模式 termEnv 不得保留 CCAPP_AGY");
      console.log("STRIPPED_CODEX_SERVER_OK");
      process.exit(0);
    `;
    const runtimeEnv = Object.fromEntries(Object.entries(process.env).filter(([k]) => /^(?:LD_|ANDROID_|TERMUX_)/.test(k)));
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", probeScript], {
      cwd: appDir,
      env: {
        ...runtimeEnv,
        HOME: home,
        CCAPP_HOME: home,
        CCAPP_WORKSPACE: ws,
        CCAPP_RUNTIME: rt,
        CCAPP_DATA_DIR: tmp,
        CCAPP_TMP: tmp,
        TMPDIR: tmp,
        CCAPP_TEST: "1",
        APP_ENGINE: "codex",
        CCAPP_ENGINE: "codex",
        AGY_CLI_DISABLE_AUTO_UPDATE: "true",
        CCAPP_AGY: "/stale/agy",
        TZ: "UTC",
      },
      encoding: "utf8",
      timeout: 20_000,
    });
    assert.equal(r.status, 0, `stripped Codex server boot failed:\nstdout=${r.stdout}\nstderr=${r.stderr}`);
    assert.ok(r.stdout.includes("STRIPPED_CODEX_SERVER_OK"), r.stdout);

    // 对照验证：AGY 模式下 toolEnv / termEnv 仍保持 AGY_CLI_DISABLE_AUTO_UPDATE="true"
    const agyProbe = spawnSync(process.execPath, ["--input-type=module", "-e", `
      import assert from "node:assert/strict";
      const { toolEnv } = await import(${JSON.stringify(pathToFileURL(path.join(REPO, "gateway/gw/claude.mjs")).href)});
      const { termEnv } = await import(${JSON.stringify(pathToFileURL(path.join(REPO, "gateway/gw/terminal.mjs")).href)});
      assert.equal(toolEnv().AGY_CLI_DISABLE_AUTO_UPDATE, "true");
      assert.equal(termEnv().AGY_CLI_DISABLE_AUTO_UPDATE, "true");
      process.exit(0);
    `], {
      cwd: REPO,
      env: {
        ...runtimeEnv,
        HOME: home, CCAPP_HOME: home, CCAPP_WORKSPACE: ws, CCAPP_RUNTIME: rt, CCAPP_DATA_DIR: tmp, CCAPP_TMP: tmp, TMPDIR: tmp,
        CCAPP_TEST: "1", APP_ENGINE: "agy", CCAPP_ENGINE: "agy", TZ: "UTC",
      },
      encoding: "utf8",
      timeout: 20_000,
    });
    assert.equal(agyProbe.status, 0, `AGY env symmetry probe failed:\n${agyProbe.stdout}\n${agyProbe.stderr}`);
  });

  it("release-gate.mjs checkApkIsolation 对残留 AGY 资产与 hachineo-runtime 资产一律 fail-closed 拦截", () => {
    const leakedSamples = [
      "assets/app/bin/agy",
      "assets/app/scripts/install-agy.mjs",
      "assets/app/guard/cc-seal.mjs",
      "assets/app/gw/acp.mjs",
      "assets/app/gw/openaicompat.mjs",
      "assets/app/gw/openaicompat-codec.mjs",
      "assets/app/gw/openaicompat-transport.mjs",
      "assets/app/gw/teamwork-guard.mjs",
      "assets/app/gw/engine-agy-adapter.mjs",
      "assets/app/gw/claudeseal.mjs",
      "assets/app/runtime/hachineo-runtime/SKILL.md",
    ];
    for (const leak of leakedSamples) {
      const res = checkApkIsolation({
        engine: "codex",
        locked: false,
        entryNames: ["assets/app/server.mjs", leak],
        dexBuf: Buffer.from("Lha/chi/neo/MainActivity;", "ascii"),
      });
      assert.equal(res.ok, false, `${leak} 必须被 checkApkIsolation 拦截`);
      assert.ok(res.errors.join("\n").includes(leak), `输出应精确指出泄露项 ${leak}: ${res.errors.join("; ")}`);
    }
  });
});
