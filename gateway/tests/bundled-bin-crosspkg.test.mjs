// 随包 bin 脚本跨包名卫生、内存管家保护、设备 MCP 品牌与自检引擎分支回归测试（M-06）
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import readline from "node:readline";
import { spawn, spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const REPO = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");
const BIN_DIR = path.join(REPO, "android/assets/bin");
const SH = fs.existsSync("/system/bin/sh") ? "/system/bin/sh" : "/bin/sh";
const TMP_BASE = fs.realpathSync(process.env.TMPDIR || os.tmpdir());
const WORK = fs.mkdtempSync(path.join(TMP_BASE, "b6-"));
after(() => fs.rmSync(WORK, { recursive: true, force: true }));

function runAsync(cmd, args, opts = {}) {
  return new Promise((resolve, reject) => {
    const child = spawn(cmd, args, { ...opts, stdio: ["ignore", "pipe", "pipe"] });
    let stdout = "", stderr = "";
    child.stdout.setEncoding("utf8");
    child.stderr.setEncoding("utf8");
    child.stdout.on("data", (d) => { stdout += d; });
    child.stderr.on("data", (d) => { stderr += d; });
    const timeout = opts.timeout || 15000;
    const timer = setTimeout(() => {
      child.kill("SIGKILL");
      reject(new Error(`runAsync timeout (${timeout}ms): ${cmd} ${args.join(" ")}`));
    }, timeout);
    child.on("error", (err) => { clearTimeout(timer); reject(err); });
    child.on("close", (status, signal) => { clearTimeout(timer); resolve({ status, signal, stdout, stderr }); });
  });
}

function cleanPrivEnv(extra = {}) {
  const env = { ...process.env };
  for (const k of ["CCAPP_PRIV_SOCK", "PREFIX", "CCAPP_PREFIX", "CCAPP_RUNTIME", "CCAPP_HOME", "HOME", "CCAPP_ENGINE", "APP_ENGINE", "CCAPP_APP_NAME"]) {
    delete env[k];
  }
  return { ...env, ...extra };
}

function startMockPrivServer(sockPath, handler) {
  return new Promise((resolve, reject) => {
    fs.mkdirSync(path.dirname(sockPath), { recursive: true });
    try { fs.rmSync(sockPath, { force: true }); } catch { /* ignore stale socket */ }
    const seen = [];
    const srv = net.createServer((conn) => {
      conn.on("error", () => { /* ignore client reset */ });
      let buf = "";
      conn.setEncoding("utf8");
      conn.on("data", (d) => {
        buf += d;
        const nl = buf.indexOf("\n");
        if (nl < 0) return;
        const req = JSON.parse(buf.slice(0, nl));
        seen.push(req);
        const resp = handler(req);
        conn.end(JSON.stringify(resp) + "\n");
      });
    });
    srv.on("error", reject);
    srv.listen(sockPath, () => resolve({ srv, seen }));
  });
}

function withDeviceMcp(env, fn) {
  const mcpPath = path.join(BIN_DIR, "device-mcp.mjs");
  const child = spawn(process.execPath, [mcpPath], { env, stdio: ["pipe", "pipe", "pipe"] });
  let stderr = "";
  child.stderr.setEncoding("utf8");
  child.stderr.on("data", (d) => { stderr += d; });
  const rl = readline.createInterface({ input: child.stdout });
  const waiting = new Map();
  rl.on("line", (line) => {
    const msg = JSON.parse(line);
    const cb = waiting.get(msg.id);
    if (cb) {
      waiting.delete(msg.id);
      cb(msg);
    }
  });
  let seq = 0;
  const rpc = (method, params) => new Promise((res, rej) => {
    const id = ++seq;
    const timer = setTimeout(() => rej(new Error(`device-mcp rpc timeout: ${method} (stderr=${stderr})`)), 8000);
    waiting.set(id, (msg) => { clearTimeout(timer); res(msg); });
    child.stdin.write(JSON.stringify({ jsonrpc: "2.0", id, method, params }) + "\n");
  });
  return Promise.resolve()
    .then(() => fn(rpc, () => stderr))
    .finally(() => {
      rl.close();
      child.kill();
    });
}

test("M-06.1: cc-mem.mjs CORE 保护 ha.chi.codnexture 与 ha.chi.neo，clear 与 tame 均不触碰自身包", () => {
  const dir = path.join(WORK, "ccmem");
  fs.mkdirSync(dir, { recursive: true });
  fs.copyFileSync(path.join(BIN_DIR, "cc-mem.mjs"), path.join(dir, "cc-mem.mjs"));
  const logFile = path.join(dir, "priv.log");
  const lru = [
    "  #0: cch+75 CEM  ---- 201:ha.chi.codnexture/u0a201",
    "  #1: cch+75 CEM  ---- 202:ha.chi.neo/u0a202",
    "  #2: cch+75 CEM  ---- 203:ha.chi.mia/u0a203",
    "  #3: cch+75 CEM  ---- 204:cc.codroid/u0a204",
    "  #4: cch+75 CEM  ---- 205:com.example.bgapp/u0a205",
  ].join("\n");
  const procs = [
    "  *APP* UID 10201 ProcessRecord{a 201:ha.chi.codnexture/u0a201}\n    packageList={ha.chi.codnexture}",
    "  *APP* UID 10202 ProcessRecord{b 202:ha.chi.neo/u0a202}\n    packageList={ha.chi.neo}",
    "  *APP* UID 10203 ProcessRecord{c 203:ha.chi.mia/u0a203}\n    packageList={ha.chi.mia}",
    "  *APP* UID 10204 ProcessRecord{d 204:cc.codroid/u0a204}\n    packageList={cc.codroid}",
    "  *APP* UID 10205 ProcessRecord{e 205:com.example.bgapp/u0a205}\n    packageList={com.example.bgapp}",
  ].join("\n");
  fs.writeFileSync(path.join(dir, "priv.mjs"), `
import fs from "node:fs";
const cmd = process.argv[process.argv.length - 1];
fs.appendFileSync(${JSON.stringify(logFile)}, cmd.replace(/\\n/g, " ") + "\\n");
if (cmd.includes("dumpsys activity lru")) {
  process.stdout.write("@LRU\\n" + ${JSON.stringify(lru)} + "\\n@PROC\\n" + ${JSON.stringify(procs)} + "\\n");
} else if (cmd.includes("dumpsys meminfo")) {
  process.stdout.write("");
} else {
  for (const m of cmd.matchAll(/am (?:force-stop|stop-app) '([^']+)'/g)) {
    process.stdout.write("@ok " + m[1] + "\\n");
  }
}
`);
  fs.writeFileSync(path.join(dir, "ccapp-settings.json"), JSON.stringify({ memGuard: { enabled: true, whitelist: [] } }));
  const env = { ...process.env, CCAPP_HOME: dir, HOME: dir };

  const statusRes = spawnSync(process.execPath, [path.join(dir, "cc-mem.mjs"), "status", "--json"], {
    env, encoding: "utf8", timeout: 30000,
  });
  assert.equal(statusRes.status, 0, statusRes.stderr);
  const apps = JSON.parse(statusRes.stdout).apps;
  const byPkg = Object.fromEntries(apps.map((a) => [a.pkg, a]));
  for (const keep of ["ha.chi.codnexture", "ha.chi.neo", "ha.chi.mia", "cc.codroid"]) {
    assert.equal(byPkg[keep]?.protect, true, `${keep} 必须受保护`);
    assert.equal(byPkg[keep]?.reason, "系统核心", `${keep} 应按系统核心受保护`);
  }
  assert.equal(byPkg["com.example.bgapp"]?.protect, false);

  const clearRes = spawnSync(process.execPath, [path.join(dir, "cc-mem.mjs"), "clear", "--hard", "--json"], {
    env, encoding: "utf8", timeout: 30000,
  });
  assert.equal(clearRes.status, 0, clearRes.stderr);
  assert.deepEqual(JSON.parse(clearRes.stdout).stopped, ["com.example.bgapp"]);

  fs.rmSync(logFile, { force: true });
  const tameRes = spawnSync(process.execPath, [path.join(dir, "cc-mem.mjs"), "tame", "ha.chi.codnexture", "ha.chi.neo"], {
    env, encoding: "utf8", timeout: 30000,
  });
  assert.equal(tameRes.status, 0, tameRes.stderr);
  assert.match(tameRes.stderr, /跳过系统核心：ha\.chi\.codnexture/);
  assert.match(tameRes.stderr, /跳过系统核心：ha\.chi\.neo/);
  assert.equal(fs.existsSync(logFile), false, "tame 不应对受保护包下发任何 priv 命令");
});

test("M-06.2: 随包脚本零硬编码 /data/data/ha.chi.neo/files/.priv.sock，未设 CCAPP_PRIV_SOCK 时按 PREFIX/HOME/相对路径动态推导", async () => {
  for (const name of ["cc-mem.mjs", "device-mcp.mjs", "priv.mjs", "cli-bridge.mjs", "cccodroid-selftest", "usb-adb", "rg"]) {
    const src = fs.readFileSync(path.join(BIN_DIR, name), "utf8");
    assert.ok(!src.includes("/data/data/ha.chi.neo/files/.priv.sock"), `${name} 不得硬编码 /data/data/ha.chi.neo/files/.priv.sock`);
  }

  // 1) 真 Unix 域套接字端到端验证：PREFIX=<files>/usr -> <files>/.priv.sock
  const filesDir = path.join(WORK, "cx");
  const prefixDir = path.join(filesDir, "usr");
  const homeDir = path.join(filesDir, "home");
  fs.mkdirSync(prefixDir, { recursive: true });
  fs.mkdirSync(homeDir, { recursive: true });
  const sockPath = path.join(filesDir, ".priv.sock");

  const { srv, seen } = await startMockPrivServer(sockPath, (req) => {
    if (req.op === "dev_status") return { ok: true, on: true, tools: [{ name: "device_status", enabled: true }] };
    if (req.op === "status") return { ok: true, shizuku: "ready", via: "prefix" };
    if (req.op === "clip_get") return { ok: true, text: "codnexture-clip" };
    if (req.op === "usb_list") return { ok: true, devices: [{ name: "/dev/bus/usb/001/002" }] };
    return { ok: false, message: "unexpected " + req.op };
  });

  try {
    const prefixEnv = cleanPrivEnv({ PREFIX: prefixDir });

    await withDeviceMcp(prefixEnv, async (rpc) => {
      const list = await rpc("tools/list");
      assert.equal(list.result.tools.length, 1);
      assert.equal(list.result.tools[0].name, "device_status");
    });

    const privRes = await runAsync(process.execPath, [path.join(BIN_DIR, "priv.mjs"), "--status"], {
      env: prefixEnv, timeout: 15000,
    });
    assert.equal(privRes.status, 0, privRes.stderr);
    assert.equal(JSON.parse(privRes.stdout).via, "prefix");

    const bridgeRes = await runAsync(process.execPath, [path.join(BIN_DIR, "cli-bridge.mjs"), "clip-get"], {
      env: cleanPrivEnv({ PREFIX: prefixDir + "/" }),
      timeout: 15000,
    });
    assert.equal(bridgeRes.status, 0, bridgeRes.stderr);
    assert.equal(bridgeRes.stdout, "codnexture-clip");

    const bridgeHomeRes = await runAsync(process.execPath, [path.join(BIN_DIR, "cli-bridge.mjs"), "clip-get"], {
      env: cleanPrivEnv({ HOME: homeDir }),
      timeout: 15000,
    });
    assert.equal(bridgeHomeRes.status, 0, bridgeHomeRes.stderr);
    assert.equal(bridgeHomeRes.stdout, "codnexture-clip");

    const usbRes = await runAsync("python3", ["-B", path.join(BIN_DIR, "usb-adb"), "list"], {
      env: prefixEnv, timeout: 15000,
    });
    assert.equal(usbRes.status, 0, usbRes.stderr);
    assert.equal(JSON.parse(usbRes.stdout).devices[0].name, "/dev/bus/usb/001/002");

    assert.deepEqual(
      seen.map((r) => r.op),
      ["dev_status", "status", "clip_get", "clip_get", "usb_list"],
    );

    // 2) 脚本相对路径兜底（所有环境变量均不设时 <files>/app/bin/<script> -> <files>/.priv.sock）
    const appBin = path.join(filesDir, "app/bin");
    fs.mkdirSync(appBin, { recursive: true });
    const copiedPriv = path.join(appBin, "priv.mjs");
    fs.copyFileSync(path.join(BIN_DIR, "priv.mjs"), copiedPriv);
    const relRes = await runAsync(process.execPath, [copiedPriv, "--status"], {
      env: cleanPrivEnv(), timeout: 15000,
    });
    assert.equal(relRes.status, 0, relRes.stderr);
    assert.equal(JSON.parse(relRes.stdout).via, "prefix");
  } finally {
    srv.close();
  }

  // 3) 精确核验跨包 PREFIX 推导为对应 .priv.sock（拨号测试使用必然不存在的合成包路径，避免在真机 Codnexture 内连到真实应用 socket）
  const syntheticPrefix = "/data/data/org.audit.codnexture/files/usr";
  const expectedSock = "/data/data/org.audit.codnexture/files/.priv.sock";

  const privTarget = spawnSync(process.execPath, [path.join(BIN_DIR, "priv.mjs"), "--status"], {
    env: cleanPrivEnv({ PREFIX: syntheticPrefix }),
    encoding: "utf8",
    timeout: 15000,
  });
  assert.equal(privTarget.status, 125);
  assert.ok(privTarget.stderr.includes(expectedSock), `priv.mjs 应尝试连接 ${expectedSock}，实际：${privTarget.stderr}`);
  assert.ok(!privTarget.stderr.includes("ha.chi.neo"), `priv.mjs 不得回退到 ha.chi.neo：${privTarget.stderr}`);

  await withDeviceMcp(cleanPrivEnv({ PREFIX: syntheticPrefix, CCAPP_ENGINE: "codex" }), async (rpc) => {
    const call = await rpc("tools/call", { name: "device_status", arguments: {} });
    assert.equal(call.result.isError, true);
    const text = call.result.content[0].text;
    assert.ok(text.includes("Codnexture app unreachable"), `错误文案应为 Codnexture：${text}`);
    assert.ok(text.includes(expectedSock), `device-mcp.mjs 应尝试连接 ${expectedSock}，实际：${text}`);
    assert.ok(!text.includes("ha.chi.neo"), `device-mcp.mjs 不得回退到 ha.chi.neo：${text}`);
  });

  const codnexturePrefix = "/data/data/ha.chi.codnexture/files/usr";
  const codnextureSock = "/data/data/ha.chi.codnexture/files/.priv.sock";
  const pyProbe = `
import importlib.machinery, importlib.util, json
loader = importlib.machinery.SourceFileLoader("usb_adb_mod", ${JSON.stringify(path.join(BIN_DIR, "usb-adb"))})
spec = importlib.util.spec_from_loader("usb_adb_mod", loader)
mod = importlib.util.module_from_spec(spec)
loader.exec_module(mod)
print(json.dumps({"sock": mod.SOCK}))
`;
  for (const [label, env] of [
    ["PREFIX", cleanPrivEnv({ PREFIX: codnexturePrefix })],
    ["PREFIX trailing slash", cleanPrivEnv({ PREFIX: codnexturePrefix + "/" })],
    ["HOME fallback", cleanPrivEnv({ HOME: "/data/data/ha.chi.codnexture/files/home" })],
  ]) {
    const pyRes = spawnSync("python3", ["-B", "-c", pyProbe], { env, encoding: "utf8", timeout: 15000 });
    assert.equal(pyRes.status, 0, `${label}: ${pyRes.stderr}`);
    assert.equal(JSON.parse(pyRes.stdout).sock, codnextureSock, `usb-adb (${label})`);
  }
});

test("M-06.3: device-mcp.mjs 与 cli-bridge.mjs 按 CCAPP_ENGINE 切换 Codnexture / HachiNeo 品牌文案", async () => {
  const sockPath = path.join(WORK, "brand.sock");
  const ALL_BRANDED = ["device_status", "notify", "clipboard_read", "clipboard_write", "open"].map((name) => ({
    name, enabled: true, screen: false,
  }));
  const { srv } = await startMockPrivServer(sockPath, (req) => {
    if (req.op === "dev_status") return { ok: true, on: true, tools: ALL_BRANDED };
    return { ok: true };
  });

  try {
    // Codex 模式：Codnexture 品牌，无 HachiNeo / Antigravity 残留
    await withDeviceMcp(cleanPrivEnv({ CCAPP_PRIV_SOCK: sockPath, CCAPP_ENGINE: "codex" }), async (rpc) => {
      const init = await rpc("initialize", { protocolVersion: "2025-06-18" });
      assert.equal(init.result.serverInfo.name, "codnexture-device");
      assert.match(init.result.instructions, /Codnexture/);
      assert.doesNotMatch(init.result.instructions, /HachiNeo|Antigravity/i);

      const list = await rpc("tools/list");
      assert.equal(list.result.tools.length, ALL_BRANDED.length);
      for (const tool of list.result.tools) {
        assert.match(tool.description, /Codnexture/, `${tool.name} 描述应带 Codnexture`);
        assert.doesNotMatch(tool.description, /HachiNeo|Antigravity/i, `${tool.name} 描述不应残留 HachiNeo/Antigravity`);
      }
    });

    // AGY 模式（及未设 CCAPP_ENGINE）：保持 HachiNeo 品牌
    for (const extra of [{ CCAPP_ENGINE: "agy" }, {}]) {
      await withDeviceMcp(cleanPrivEnv({ CCAPP_PRIV_SOCK: sockPath, ...extra }), async (rpc) => {
        const init = await rpc("initialize", { protocolVersion: "2025-06-18" });
        assert.equal(init.result.serverInfo.name, "hachineo-device");
        assert.match(init.result.instructions, /HachiNeo/);
        assert.doesNotMatch(init.result.instructions, /Codnexture/);

        const list = await rpc("tools/list");
        for (const tool of list.result.tools) {
          assert.match(tool.description, /HachiNeo/, `${tool.name} 描述应保持 HachiNeo`);
          assert.doesNotMatch(tool.description, /Codnexture/);
        }
      });
    }
  } finally {
    srv.close();
  }

  // cli-bridge.mjs 断连报错按引擎展示应用名
  const missing = path.join(WORK, "no-such.sock");
  const cbCodex = spawnSync(process.execPath, [path.join(BIN_DIR, "cli-bridge.mjs"), "clip-get"], {
    env: cleanPrivEnv({ CCAPP_PRIV_SOCK: missing, CCAPP_ENGINE: "codex" }),
    encoding: "utf8",
    timeout: 15000,
  });
  assert.notEqual(cbCodex.status, 0);
  assert.match(cbCodex.stderr, /Codnexture/);
  assert.doesNotMatch(cbCodex.stderr, /HachiNeo/);
});

test("M-06.4: cccodroid-selftest 按 CCAPP_ENGINE 分支检查 codex/agy CLI、pkg 与默认网关端口 9894/9893", () => {
  const stRoot = path.join(WORK, "st");
  const stBin = path.join(stRoot, "stub-bin");
  const stPrefix = path.join(stRoot, "usr");
  const stHome = path.join(stRoot, "home");
  const stWs = path.join(stRoot, "ws");
  const callLog = path.join(stRoot, "calls.log");
  const portLog = path.join(stRoot, "port.log");
  const tokenFile = path.join(stHome, ".gateway-token");

  fs.mkdirSync(stBin, { recursive: true });
  fs.mkdirSync(path.join(stPrefix, "bin"), { recursive: true });
  fs.mkdirSync(path.join(stPrefix, "tmp"), { recursive: true });
  fs.mkdirSync(path.join(stPrefix, "libexec/devkit"), { recursive: true });
  fs.mkdirSync(stHome, { recursive: true });
  fs.mkdirSync(stWs, { recursive: true });
  // 启用模块化模式且不建任何模块 .ok，快速跳过 C/C++ / Java / CLI增强 / extra / ffmpeg 等重型段
  fs.writeFileSync(path.join(stPrefix, "libexec/devkit/modules.json"), "{}");
  fs.writeFileSync(tokenFile, "test-selftest-token\n");

  const writeStub = (dir, name, body) => {
    const p = path.join(dir, name);
    fs.writeFileSync(p, `#!${SH}\n${body}\n`, { mode: 0o755 });
    return p;
  };

  writeStub(stBin, "codex", `printf 'codex %s\\n' "$*" >> "${callLog}"\necho "codex-cli 0.0.1-test"`);
  writeStub(stBin, "agy", `printf 'agy %s\\n' "$*" >> "${callLog}"\necho "agy 1.0.0-test"`);
  writeStub(stBin, "pkg", `
printf 'pkg %s\\n' "$*" >> "${callLog}"
case "$1" in
  help) echo "usage: pkg <cmd>" ;;
  verified) echo "rust             rustc -V" ;;
  list) echo "no pkgs" ;;
  *) exit 0 ;;
esac
`);
  // 拦截对账段 node（带 GP 环境变量），记录解析出的端口而不触碰本机 9893/9894 真实端口
  writeStub(stBin, "node", `
if [ -n "$GP" ]; then
  printf 'GP=%s\\n' "$GP" >> "${portLog}"
  echo "PASS 状态对账 :: mock-port=$GP"
  exit 0
fi
exec "${process.execPath}" "$@"
`);
  // 轻量化其余外部命令，使整份 cccodroid-selftest 在 1 秒内无网跑完
  writeStub(stBin, "curl", "exit 1");
  writeStub(stBin, "python3", 'echo "3.14.0 OpenSSL"');
  writeStub(stBin, "pip", 'echo "pip 25.0"');
  writeStub(stBin, "npm", 'echo "11.0.0"');
  writeStub(stBin, "npx", 'echo "2.0.0"');
  writeStub(stBin, "git", 'echo "1"');
  writeStub(stBin, "ssh", 'echo "OpenSSH_9.9"');
  writeStub(stBin, "ssh-keygen", 'while [ $# -gt 0 ]; do [ "$1" = "-f" ] && { touch "$2.pub"; break; }; shift; done');
  writeStub(stBin, "openssl", 'echo "OpenSSL 3.5"');
  for (const cmd of ["patch", "tree", "tar", "zstd", "zip", "unzip", "file", "ed", "dos2unix", "lsof", "nano", "hostname", "ifconfig", "netstat"]) {
    writeStub(stBin, cmd, "exit 0");
  }
  const realWhich = spawnSync(SH, ["-c", "command -v which"], { encoding: "utf8" }).stdout.trim();
  if (realWhich && path.isAbsolute(realWhich)) {
    fs.symlinkSync(realWhich, path.join(stPrefix, "bin", "which"));
  } else {
    writeStub(stPrefix + "/bin", "which", 'command -v "$1"');
  }

  const runSelftest = (extraEnv = {}) => {
    fs.rmSync(callLog, { force: true });
    fs.rmSync(portLog, { force: true });
    const env = { ...process.env };
    for (const k of ["CCAPP_ENGINE", "APP_ENGINE", "CCAPP_PORT", "CCAPP_ENVFACTS", "CCAPP_LOADER_BIN"]) {
      delete env[k];
    }
    const r = spawnSync("bash", [path.join(BIN_DIR, "cccodroid-selftest")], {
      env: {
        ...env,
        PREFIX: stPrefix,
        HOME: stHome,
        CCAPP_WORKSPACE: stWs,
        CCAPP_TOKEN_FILE: tokenFile,
        TMPDIR: path.join(stPrefix, "tmp"),
        PATH: `${stBin}:${path.join(stPrefix, "bin")}:${env.PATH || "/usr/bin:/bin"}`,
        ...extraEnv,
      },
      encoding: "utf8",
      timeout: 30000,
    });
    const calls = fs.existsSync(callLog) ? fs.readFileSync(callLog, "utf8") : "";
    const ports = fs.existsSync(portLog) ? fs.readFileSync(portLog, "utf8").trim() : "";
    return { ...r, calls, ports };
  };

  // 1) CCAPP_ENGINE=codex（未设 CCAPP_PORT）：查 codex --version、不查 agy、默认端口 9894、pkg 通过
  const codexDefault = runSelftest({ CCAPP_ENGINE: "codex" });
  assert.match(codexDefault.stdout, /== Codex CLI/);
  assert.match(codexDefault.stdout, /PASS codex 命令 :: codex-cli 0\.0\.1-test/);
  assert.match(codexDefault.stdout, /PASS pkg（应用自带）/);
  assert.doesNotMatch(codexDefault.stdout, /PASS agy 命令|FAIL agy 命令/);
  assert.match(codexDefault.calls, /^codex --version$/m);
  assert.doesNotMatch(codexDefault.calls, /^agy /m);
  assert.match(codexDefault.calls, /^pkg help$/m);
  assert.match(codexDefault.calls, /^pkg verified$/m);
  assert.match(codexDefault.calls, /^pkg list$/m);
  assert.equal(codexDefault.ports, "GP=9894");

  // 2) CCAPP_ENGINE=codex 且显式指定 CCAPP_PORT：尊重 CCAPP_PORT
  const codexCustomPort = runSelftest({ CCAPP_ENGINE: "codex", CCAPP_PORT: "19894" });
  assert.equal(codexCustomPort.ports, "GP=19894");

  // 3) CCAPP_ENGINE=codex 且 CCAPP_PORT 非纯数字：安全回退到 codex 默认端口 9894
  const codexBadPort = runSelftest({ CCAPP_ENGINE: "codex", CCAPP_PORT: "9894@evil.invalid" });
  assert.equal(codexBadPort.ports, "GP=9894");

  // 4) CCAPP_ENGINE=agy 与未设 CCAPP_ENGINE：保持 agy --version 与默认端口 9893
  for (const extra of [{ CCAPP_ENGINE: "agy" }, {}]) {
    const agyRes = runSelftest(extra);
    assert.match(agyRes.stdout, /== Antigravity CLI/);
    assert.match(agyRes.stdout, /PASS agy 命令 :: agy 1\.0\.0-test/);
    assert.match(agyRes.stdout, /PASS pkg（应用自带）/);
    assert.doesNotMatch(agyRes.stdout, /PASS codex 命令|FAIL codex 命令/);
    assert.match(agyRes.calls, /^agy --version$/m);
    assert.doesNotMatch(agyRes.calls, /^codex /m);
    assert.equal(agyRes.ports, "GP=9893");
  }
});

test("M-06.5: bin/rg 缺失报错文案引擎中立，不再提及 Claude Code", () => {
  const rgPath = path.join(BIN_DIR, "rg");
  const rgSrc = fs.readFileSync(rgPath, "utf8");
  assert.doesNotMatch(rgSrc, /Claude Code/i, "bin/rg 不应再包含 Claude Code 文案");

  const emptyPrefix = path.join(WORK, "rg-empty-pfx");
  const emptyHome = path.join(WORK, "rg-empty-home");
  fs.mkdirSync(emptyPrefix, { recursive: true });
  fs.mkdirSync(emptyHome, { recursive: true });

  const r = spawnSync(SH, [rgPath, "needle"], {
    env: cleanPrivEnv({ PREFIX: emptyPrefix, HOME: emptyHome, PATH: "/usr/bin:/bin" }),
    encoding: "utf8",
    timeout: 15000,
  });
  assert.equal(r.status, 127);
  assert.match(r.stderr, /ripgrep/);
  assert.match(r.stderr, /命令行增强/);
  assert.doesNotMatch(r.stderr, /claude/i);
});
