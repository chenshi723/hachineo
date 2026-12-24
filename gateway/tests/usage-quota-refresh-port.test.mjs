// R-61 回归：agy-usage.mjs 与 login.mjs 取消双向动态兜底，改由组装端（server.mjs）单次同步绑定额度刷新端口，
// 覆盖冷启装配/缺装显错、重复注册拒绝与换号后额度刷新立即恢复
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { scanJsModule } from "../../scripts/gw-lint.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "..", "gw");
const GW_URL = new URL("../gw/", import.meta.url).href;
const SERVER_PATH = path.resolve(HERE, "..", "server.mjs");

function runIsolated(script, extraSetup = null) {
  const home = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "r61-quota-port-")));
  const runtimeEnv = Object.fromEntries(Object.entries(process.env).filter(([k]) => /^(?:LD_|ANDROID_|TERMUX_)/.test(k)));
  const binDir = path.join(home, "bin");
  fs.mkdirSync(binDir, { recursive: true });
  if (extraSetup) extraSetup({ home, binDir });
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

test("1. 双图边切口：agy-usage* 与 login* 全家族均无静态/动态互引，server.mjs 单次同步绑定并校验", () => {
  for (const agyFile of [
    "agy-usage.mjs",
    "agy-usage-match.mjs",
    "agy-usage-store.mjs",
    "agy-usage-resolve.mjs",
    "agy-usage-bootstrap.mjs",
    "agy-usage-import.mjs",
  ]) {
    const lex = scanJsModule(fs.readFileSync(path.join(GW_DIR, agyFile), "utf8"));
    const specs = [...lex.staticImportLines.keys(), ...lex.dynamicImports.map((d) => d.specifier || d.expr)];
    assert.equal(specs.some((s) => /login(?:-[a-z]+)?\.mjs/.test(String(s))), false, `${agyFile} 不得静态或动态引入 login*`);
  }

  for (const loginFile of ["login.mjs", "login-parse.mjs", "login-oauth.mjs", "login-quota.mjs"]) {
    const lex = scanJsModule(fs.readFileSync(path.join(GW_DIR, loginFile), "utf8"));
    const specs = [...lex.staticImportLines.keys(), ...lex.dynamicImports.map((d) => d.specifier || d.expr)];
    assert.equal(specs.some((s) => /agy-usage(?:-[a-z]+)?\.mjs/.test(String(s))), false, `${loginFile} 不得静态或动态引入 agy-usage*`);
  }

  const serverSrc = fs.readFileSync(SERVER_PATH, "utf8");
  assert.match(serverSrc, /bindQuotaRefreshPort\(\s*refreshAgyQuotaIfDue\s*\)/);
  assert.match(serverSrc, /isQuotaRefreshPortBound\(\)/);
});

test("2. 冷启缺装显错与重复注册拒绝：独立加载不自动注册，重复绑定抛错并保留首次绑定", () => {
  const out = runIsolated(`
    import assert from "node:assert/strict";
    const agy = await import(${JSON.stringify(GW_URL + "agy-usage.mjs")});
    await import(${JSON.stringify(GW_URL + "login.mjs")});
    // 等待微任务排空：login.mjs 取消 queueMicrotask 自动注册后，独立加载必须仍为未绑定
    await Promise.resolve();
    await new Promise((r) => setTimeout(r, 20));

    assert.equal(agy.isQuotaRefreshPortBound(), false, "冷启未由组装端绑定时必须保持未装配");
    assert.throws(
      () => agy.notifyQuotaRefreshIfDue(Date.now()),
      (e) => e && e.code === "QUOTA_REFRESH_PORT_UNBOUND" && e.status === 503,
      "缺装调用必须显式抛 QUOTA_REFRESH_PORT_UNBOUND"
    );
    assert.throws(() => agy.bindQuotaRefreshPort("bad"), TypeError);
    assert.throws(() => agy.bindQuotaRefreshPort({}), TypeError);

    const calls = [];
    const fn1 = (now) => { calls.push(["fn1", now]); return true; };
    const fn2 = (now) => { calls.push(["fn2", now]); return false; };

    agy.bindQuotaRefreshPort(fn1);
    assert.equal(agy.isQuotaRefreshPortBound(), true);
    assert.equal(agy.notifyQuotaRefreshIfDue(1001), true);
    assert.deepEqual(calls, [["fn1", 1001]]);

    // 重复注册（无论同函数还是新函数）必须显式拒收，且不得覆盖既有绑定
    assert.throws(
      () => agy.bindQuotaRefreshPort(fn1),
      (e) => e && e.code === "QUOTA_REFRESH_PORT_ALREADY_BOUND" && e.status === 500
    );
    assert.throws(
      () => agy.bindQuotaRefreshPort(fn2),
      (e) => e && e.code === "QUOTA_REFRESH_PORT_ALREADY_BOUND" && e.status === 500
    );
    assert.equal(agy.notifyQuotaRefreshIfDue(1002), true);
    assert.deepEqual(calls, [["fn1", 1001], ["fn1", 1002]]);

    // 仅显式解绑 null 后才允许重绑（供隔离测试清理）
    agy.bindQuotaRefreshPort(null);
    assert.equal(agy.isQuotaRefreshPortBound(), false);
    assert.throws(
      () => agy.notifyQuotaRefreshIfDue(1003),
      (e) => e && e.code === "QUOTA_REFRESH_PORT_UNBOUND"
    );
    agy.bindQuotaRefreshPort(fn2);
    assert.equal(agy.notifyQuotaRefreshIfDue(1004), false);
    assert.deepEqual(calls, [["fn1", 1001], ["fn1", 1002], ["fn2", 1004]]);
    console.log(JSON.stringify({ ok: true }));
  `);
  assert.equal(JSON.parse(out).ok, true);
});

test("3. 冷启单次绑定 + 换号（退出重登）：无需重复注册，登出清空旧节流并立即刷新新账号额度", () => {
  const out = runIsolated(
    `
    import assert from "node:assert/strict";
    import fs from "node:fs";
    import path from "node:path";
    import { Readable } from "node:stream";
    const { CFG, PATHS } = await import(${JSON.stringify(GW_URL + "config.mjs")});
    const agy = await import(${JSON.stringify(GW_URL + "agy-usage.mjs")});
    const login = await import(${JSON.stringify(GW_URL + "login.mjs")});
    (await import(${JSON.stringify(GW_URL + "engine-agy-adapter.mjs")})).bindAgyEnginePorts();

    const acctFile = path.join(CFG.home, "mock-account.txt");
    const callLog = path.join(CFG.home, "mock-calls.log");
    const credDir = path.join(CFG.home, ".gemini", "antigravity-cli");
    const credFile = path.join(credDir, "oauth_creds.json");
    fs.mkdirSync(credDir, { recursive: true });
    fs.writeFileSync(callLog, "");
    process.env.MOCK_ACCT_FILE = acctFile;
    process.env.MOCK_CALL_LOG = callLog;
    PATHS.agy = path.join(CFG.home, "bin", "mock-agy.mjs");

    // 模拟 server.mjs 冷启单次同步绑定
    agy.bindQuotaRefreshPort(login.refreshAgyQuotaIfDue);
    assert.equal(agy.isQuotaRefreshPortBound(), true);

    const waitCalls = async (want) => {
      const deadline = Date.now() + 5000;
      while (Date.now() < deadline) {
        const n = fs.readFileSync(callLog, "utf8").trim().split("\\n").filter(Boolean).length;
        if (n >= want) break;
        await new Promise((r) => setTimeout(r, 25));
      }
      await login.fetchAgyQuota(false);
    };

    const callLogin = async (method, p) => {
      const req = Object.assign(Readable.from([]), { method });
      const u = new URL(p, "http://127.0.0.1");
      let code = 0, body = null;
      await login.routeLogin(req, { writeHead(c) { code = c; }, end(s) { body = JSON.parse(String(s)); } }, u, u.pathname);
      return { code, body };
    };

    // 账号 A 登录态
    fs.writeFileSync(acctFile, "A");
    fs.writeFileSync(credFile, JSON.stringify({ refresh_token: "tok-A" }));
    const t0 = Date.now() + 500_000;
    const dueA1 = agy.notifyQuotaRefreshIfDue(t0);
    assert.equal(dueA1, true, "冷启后首次通知应触发账号 A 额度刷新");
    await waitCalls(1);
    const dueAThrottled = agy.notifyQuotaRefreshIfDue(t0 + 30_000);
    assert.equal(dueAThrottled, false, "150s 节流窗口内同账号不应重复触发");
    const stA = await callLogin("GET", "/api/login/status");
    assert.equal(stA.body.limits?.fiveHour?.used, 20);

    // 退出账号 A（模拟换号）
    fs.writeFileSync(acctFile, "OUT");
    const lo = await callLogin("POST", "/api/login/logout");
    assert.equal(lo.code, 200);
    assert.equal(lo.body.ok, true, JSON.stringify(lo.body));
    assert.equal(fs.existsSync(credFile), false, "登出应清理旧凭据");

    // 切换到账号 B：仍复用启动时唯一一次绑定，重复绑定继续被拒绝，且新账号不被旧节流拦截
    assert.throws(
      () => agy.bindQuotaRefreshPort(login.refreshAgyQuotaIfDue),
      (e) => e && e.code === "QUOTA_REFRESH_PORT_ALREADY_BOUND"
    );
    fs.writeFileSync(acctFile, "B");
    fs.writeFileSync(credFile, JSON.stringify({ refresh_token: "tok-B" }));
    const authB = await login.authStatus(true);
    assert.equal(authB.loggedIn, true, "换号后应识别到账号 B 已登录");
    const dueB = agy.notifyQuotaRefreshIfDue(t0 + 40_000);
    assert.equal(dueB, true, "换号后应清空旧账号节流并立即通过同一单次绑定端口刷新账号 B 额度");
    await waitCalls(2);
    const stB = await callLogin("GET", "/api/login/status");
    assert.equal(stB.body.limits?.fiveHour?.used, 60);
    const logged = fs.readFileSync(callLog, "utf8").trim().split("\\n").filter(Boolean);
    console.log(JSON.stringify({ ok: true, logged, usedA: stA.body.limits?.fiveHour?.used, usedB: stB.body.limits?.fiveHour?.used }));
  `,
    ({ binDir }) => {
      const p = path.join(binDir, "mock-agy.mjs");
      fs.writeFileSync(
        p,
        `#!${process.execPath}
import fs from "node:fs";
const acct = fs.existsSync(process.env.MOCK_ACCT_FILE) ? fs.readFileSync(process.env.MOCK_ACCT_FILE, "utf8").trim() : "OUT";
if (process.argv[2] === "usage" || process.argv.includes("/usage")) {
  fs.appendFileSync(process.env.MOCK_CALL_LOG, acct + "\\n");
  const rem = acct === "A" ? 0.8 : acct === "B" ? 0.4 : null;
  if (rem == null) { console.error("Please sign in"); process.exit(1); }
  console.log(JSON.stringify({ command: { data: { groups: [{ name: "Gemini", buckets: [{ window: "5h", remaining_fraction: rem }] }] } } }));
  process.exit(0);
}
if (process.argv.includes("/credits")) {
  console.log(JSON.stringify({ command: { data: { remaining_credits: acct === "B" ? 99 : 50 } } }));
  process.exit(0);
}
if (process.argv[2] === "models") {
  if (acct === "OUT") { console.error("Please sign in"); process.exit(1); }
  console.log("Account: " + acct.toLowerCase() + "@example.com\\ngemini-3.8-flash\\tGemini 3.8 Flash");
  process.exit(0);
}
process.exit(1);
`,
        { mode: 0o755 }
      );
    }
  );
  const res = JSON.parse(out);
  assert.equal(res.ok, true);
  assert.deepEqual(res.logged, ["A", "B"]);
  assert.equal(res.usedA, 20);
  assert.equal(res.usedB, 60);
});
