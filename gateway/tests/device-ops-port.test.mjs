// R-64 回归：device-ops.mjs 承载 ccMem / deviceMcpAcpServer / privCall / devPrivStatus，
// 原模块（usage.mjs / devside.mjs）仅向下兼容再导出，彻底切断 usage.mjs -> devside.mjs 回边并核查打包与清单覆盖
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";
import { scanJsModule } from "../../scripts/gw-lint.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(HERE, "..", "..");
const GW_DIR = path.resolve(HERE, "..", "gw");
const GW_URL = new URL("../gw/", import.meta.url).href;

function runIsolated(script, { prefix = "", extraSetup = null } = {}) {
  const home = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "r64-device-ops-")));
  const runtimeEnv = Object.fromEntries(Object.entries(process.env).filter(([k]) => /^(?:LD_|ANDROID_|TERMUX_)/.test(k)));
  const binDir = path.join(home, "bin");
  fs.mkdirSync(binDir, { recursive: true });
  const extraEnv = extraSetup ? (extraSetup({ home, binDir }) || {}) : {};
  const env = {
    ...runtimeEnv,
    PATH: `${binDir}:${process.env.PATH || "/usr/bin:/bin"}`,
    HOME: home,
    CCAPP_HOME: home,
    CCAPP_TEST: "1",
    CCAPP_TMP: home,
    TMPDIR: home,
    TZ: "UTC",
    CCAPP_WORKSPACE: path.join(home, "workspace"),
    CCAPP_RUNTIME: path.join(home, "runtime"),
    CCAPP_PREFIX: prefix,
    ...extraEnv,
  };
  fs.mkdirSync(env.CCAPP_WORKSPACE, { recursive: true });
  try {
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
      cwd: home,
      env,
      encoding: "utf8",
      timeout: 20_000,
    });
    assert.ifError(r.error);
    assert.equal(r.status, 0, r.stderr || r.stdout || String(r.signal));
    return r.stdout.trim();
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
}

test("1. 分层边界与打包清单：device-ops.mjs 严格下层无反引，usage/devside/notices 无回边且自动进打包与 FILES 清单", () => {
  const devOpsLex = scanJsModule(fs.readFileSync(path.join(GW_DIR, "device-ops.mjs"), "utf8"));
  const devOpsSpecs = [...devOpsLex.staticImportLines.keys(), ...devOpsLex.dynamicImports.map((d) => d.specifier || d.expr)];
  assert.equal(devOpsLex.dynamicImports.length, 0, "device-ops.mjs 不得包含动态 import()");
  for (const forbidden of ["usage.mjs", "devside.mjs", "agy-usage.mjs", "login.mjs", "notices.mjs", "ccverified.mjs"]) {
    assert.equal(devOpsSpecs.some((s) => String(s).includes(forbidden)), false, `device-ops.mjs 不得反向依赖 ${forbidden}`);
  }

  const usageLex = scanJsModule(fs.readFileSync(path.join(GW_DIR, "usage.mjs"), "utf8"));
  const usageSpecs = [...usageLex.staticImportLines.keys(), ...usageLex.dynamicImports.map((d) => d.specifier || d.expr)];
  assert.equal(usageSpecs.some((s) => String(s).includes("devside.mjs")), false, "usage.mjs 不得再静态或动态引入 devside.mjs");

  for (const modName of ["devside.mjs", "notices.mjs"]) {
    const lex = scanJsModule(fs.readFileSync(path.join(GW_DIR, modName), "utf8"));
    const specs = [...lex.staticImportLines.keys(), ...lex.dynamicImports.map((d) => d.specifier || d.expr)];
    assert.equal(specs.some((s) => String(s).endsWith("/usage.mjs") || s === "./usage.mjs"), false, `${modName} 不应再依赖 usage.mjs`);
    assert.equal(specs.some((s) => String(s).includes("device-ops.mjs")), true, `${modName} 应直接依赖下层 device-ops.mjs`);
  }

  // 核查新增顶层模块自动进入 APK 打包、TAG 与 FILES 完整性清单（RULES #9 严禁在 gateway/gw 下放 .md）
  for (const modName of ["usage-ledger.mjs", "device-ops.mjs"]) {
    const full = path.join(GW_DIR, modName);
    assert.equal(fs.statSync(full).isFile(), true, `顶层模块应存在: gateway/gw/${modName}`);
  }
  const gwMd = fs.readdirSync(GW_DIR).filter((n) => n.endsWith(".md"));
  assert.deepEqual(gwMd, [], "gateway/gw/ 下不得存在 .md 文件");
  const buildSh = fs.readFileSync(path.join(ROOT, "scripts", "build.sh"), "utf8");
  assert.match(buildSh, /cp "\$SRC\/gw\/"\*\.mjs "\$SRC\/gw\/"\*\.js "\$A\/assets\/app\/gw\/"/);
  assert.match(buildSh, /"\$A\/assets\/app\/gw\/"\*/);
  const appfilesSrc = fs.readFileSync(path.join(GW_DIR, "appfiles.mjs"), "utf8");
  assert.match(appfilesSrc, /SNAP_DIRS\s*=\s*\[[^\]]*"gw\/"/);
});

test("2. 向下兼容再导出：usage.mjs 与 devside.mjs 透出与 device-ops.mjs 完全一致的函数引用", () => {
  const out = runIsolated(`
    import assert from "node:assert/strict";
    const devOps = await import(${JSON.stringify(GW_URL + "device-ops.mjs")});
    const usage = await import(${JSON.stringify(GW_URL + "usage.mjs")});
    const devside = await import(${JSON.stringify(GW_URL + "devside.mjs")});

    assert.strictEqual(usage.ccMem, devOps.ccMem);
    assert.strictEqual(usage.deviceMcpAcpServer, devOps.deviceMcpAcpServer);
    assert.strictEqual(usage.privCall, devOps.privCall);
    assert.strictEqual(devside.devPrivStatus, devOps.devPrivStatus);
    console.log(JSON.stringify({ ok: true }));
  `);
  assert.equal(JSON.parse(out).ok, true);
});

test("3. devPrivStatus 与 privCall（无 PREFIX 开发端分支 + 有 PREFIX 套接字分支）行为回归", async () => {
  // 3a) 无 PREFIX：status 委托 devPrivStatus（2000 -> ok；binder not running -> not_running）；非 status -> unsupported
  const outDev = runIsolated(
    `
    import assert from "node:assert/strict";
    import fs from "node:fs";
    import path from "node:path";
    const { CFG } = await import(${JSON.stringify(GW_URL + "config.mjs")});
    const devOps = await import(${JSON.stringify(GW_URL + "device-ops.mjs")});

    const modeFile = path.join(CFG.home, "priv-mode.txt");
    process.env.MOCK_PRIV_MODE = modeFile;

    fs.writeFileSync(modeFile, "ok");
    const stOk = await devOps.privCall({ op: "status" });
    assert.equal(stOk.state, "ok");
    assert.equal(stOk.uid, 2000);
    assert.equal(stOk.dev, true);
    assert.equal(stOk.granted, true);

    fs.writeFileSync(modeFile, "down");
    const stDown = await devOps.devPrivStatus();
    assert.equal(stDown.state, "not_running");
    assert.equal(stDown.running, false);
    assert.equal(stDown.dev, true);

    const unsup = await devOps.privCall({ op: "battery" });
    assert.equal(unsup.ok, false);
    assert.equal(unsup.state, "unsupported");
    console.log(JSON.stringify({ ok: true }));
  `,
    {
      prefix: "",
      extraSetup: ({ binDir }) => {
        fs.writeFileSync(
          path.join(binDir, "priv"),
          `#!${process.execPath}
import fs from "node:fs";
const mode = fs.existsSync(process.env.MOCK_PRIV_MODE) ? fs.readFileSync(process.env.MOCK_PRIV_MODE, "utf8").trim() : "ok";
if (mode === "ok") { console.log("2000"); process.exit(0); }
console.error("Shizuku binder not running");
process.exit(1);
`,
          { mode: 0o755 }
        );
      },
    }
  );
  assert.equal(JSON.parse(outDev).ok, true);

  // 3b) 有 PREFIX：privCall 经 CCAPP_PRIV_SOCK Unix 域套接字收发 JSON
  const outSock = runIsolated(
    `
    import assert from "node:assert/strict";
    import net from "node:net";
    import path from "node:path";
    const { CFG } = await import(${JSON.stringify(GW_URL + "config.mjs")});
    const devOps = await import(${JSON.stringify(GW_URL + "device-ops.mjs")});
    const sockPath = path.join(CFG.home, "priv.sock");
    process.env.CCAPP_PRIV_SOCK = sockPath;
    const received = [];
    const srv = net.createServer((conn) => {
      let buf = "";
      conn.on("data", (d) => {
        buf += d.toString("utf8");
        const nl = buf.indexOf("\\n");
        if (nl >= 0) {
          const req = JSON.parse(buf.slice(0, nl));
          received.push(req);
          conn.end(JSON.stringify({ ok: true, echoOp: req.op, level: 88 }));
        }
      });
    });
    await new Promise((ok) => srv.listen(sockPath, ok));
    try {
      const r = await devOps.privCall({ op: "battery" }, 5000);
      assert.deepEqual(r, { ok: true, echoOp: "battery", level: 88 });
      assert.deepEqual(received, [{ op: "battery" }]);
    } finally {
      await new Promise((ok) => srv.close(ok));
    }
    console.log(JSON.stringify({ ok: true }));
  `,
    { prefix: path.join(os.tmpdir(), "r64-fake-prefix") }
  );
  assert.equal(JSON.parse(outSock).ok, true);
});

test("4. ccMem 与 deviceMcpAcpServer：环境变量清理、缺失兜底与部署布局描述", () => {
  const work = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "r64-dmcp-")));
  const appDir = path.join(work, "app");
  const gwNodeDir = path.join(work, "gwnode");
  fs.mkdirSync(path.join(appDir, "bin"), { recursive: true });
  fs.mkdirSync(gwNodeDir, { recursive: true });
  fs.cpSync(path.join(ROOT, "gateway", "gw"), path.join(appDir, "gw"), { recursive: true });
  fs.cpSync(path.join(ROOT, "gateway", "guard"), path.join(appDir, "guard"), { recursive: true });
  const mcpPath = path.join(appDir, "bin", "device-mcp.mjs");
  fs.writeFileSync(mcpPath, "// stub\n");
  const fakeNode = path.join(gwNodeDir, "node");
  fs.writeFileSync(fakeNode, "elf", { mode: 0o755 });
  const devOpsUrl = pathToFileURL(path.join(appDir, "gw", "device-ops.mjs")).href;

  try {
    const out = runIsolated(
      `
      import assert from "node:assert/strict";
      import fs from "node:fs";
      import path from "node:path";
      const { CFG } = await import(${JSON.stringify(pathToFileURL(path.join(appDir, "gw", "config.mjs")).href)});
      const devOps = await import(${JSON.stringify(devOpsUrl)});

      // ccMem：剥离 ANTHROPIC_* / CLAUDE_* 并传 CCAPP_HOME
      const stubDir = path.join(CFG.home, "..", "opt", "ccmem");
      fs.mkdirSync(stubDir, { recursive: true });
      fs.writeFileSync(path.join(stubDir, "cc-mem.mjs"), 'console.log(JSON.stringify({ home: process.env.CCAPP_HOME, leaked: !!process.env.ANTHROPIC_API_KEY || !!process.env.CLAUDE_CODE_TEST, argv: process.argv.slice(2) }));\\n');
      process.env.ANTHROPIC_API_KEY = "secret";
      process.env.CLAUDE_CODE_TEST = "secret2";
      const memOk = await devOps.ccMem(["status", "--json"]);
      assert.equal(memOk.ok, true);
      assert.equal(memOk.home, CFG.home);
      assert.equal(memOk.leaked, false);
      assert.deepEqual(memOk.argv, ["status", "--json"]);
      fs.rmSync(stubDir, { recursive: true, force: true });
      const memMissing = await devOps.ccMem(["status"]);
      assert.equal(memMissing.ok, false);

      // deviceMcpAcpServer：loader 与直接模式
      const loaderSpec = devOps.deviceMcpAcpServer({ CCAPP_EXEC: "loader", CCAPP_GW_NODE: ${JSON.stringify(fakeNode)}, CCAPP_GW_LIB: ${JSON.stringify(gwNodeDir)} });
      assert.equal(loaderSpec?.command, "/system/bin/linker64");
      assert.deepEqual(loaderSpec?.args, [${JSON.stringify(fakeNode)}, "--openssl-config=/dev/null", ${JSON.stringify(mcpPath)}]);
      const directSpec = devOps.deviceMcpAcpServer({ CCAPP_EXEC: "", CCAPP_GW_NODE: ${JSON.stringify(fakeNode)}, CCAPP_GW_LIB: ${JSON.stringify(gwNodeDir)} });
      assert.equal(directSpec?.command, ${JSON.stringify(fakeNode)});
      assert.deepEqual(directSpec?.args, ["--openssl-config=/dev/null", ${JSON.stringify(mcpPath)}]);
      console.log(JSON.stringify({ ok: true }));
    `,
      { prefix: path.join(work, "usr") }
    );
    assert.equal(JSON.parse(out).ok, true);
  } finally {
    fs.rmSync(work, { recursive: true, force: true });
  }
});
