// Lean 4 形式验证 P2 回归测试
// 覆盖剩余全部 P2 项：Access-CE3、Runs-CE9
// （另 3 项 P2：Bus-CE6、Queue-CE7b、Reconcile-CE6b 已在 lean4-p0p1-*.test.mjs 覆盖）
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import net from "node:net";
import path from "node:path";
import { spawn, spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";

const GW_DIR = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../gw");
const SERVER = new URL("../server.mjs", import.meta.url).pathname;

async function freePort() {
  const srv = net.createServer();
  await new Promise((r) => srv.listen(0, "127.0.0.1", r));
  const port = srv.address().port;
  await new Promise((r) => srv.close(r));
  return port;
}

// ── Access-CE3 (P2): 未鉴权非 /api/ 请求携带 X-CC-Lang 不得篡改全局 LAST_LANG ──
test("Access-CE3：未鉴权请求带 X-CC-Lang 不得改写全局 LAST_LANG，已鉴权请求正常更新", async () => {
  const home = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "lean-access-ce3-"));
  const port = await freePort();
  const env = {
    ...process.env,
    CCAPP_HOME: home,
    HOME: home,
    CCAPP_LOG: path.join(home, "gateway.log"),
    CCAPP_UI_HOST: "127.0.0.1",
  };
  delete env.NODE_TEST_CONTEXT;
  delete env.CCAPP_TEST;

  const child = spawn(process.execPath, [SERVER, String(port)], { env, stdio: ["ignore", "pipe", "pipe"] });
  let out = "";
  const ready = new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error("server startup timeout:\n" + out)), 15000);
    const onData = (d) => {
      out += d;
      if (out.includes("已启动")) { clearTimeout(timer); resolve(); }
    };
    child.stdout.on("data", onData);
    child.stderr.on("data", onData);
    child.once("exit", (c) => { clearTimeout(timer); reject(new Error(`server exited early (${c}):\n` + out)); });
  });

  try {
    await ready;
    const tok = fs.readFileSync(path.join(home, ".gateway-token"), "utf8").trim();
    const base = `http://127.0.0.1:${port}`;
    const firstLine = (j) => String(j?.body || "").split("\n")[0];

    // 1. 已鉴权请求设置 LAST_LANG = "en"
    const r1 = await fetch(`${base}/api/issue-draft`, {
      method: "GET",
      headers: { "x-cc-token": tok, "x-cc-lang": "en" },
    });
    assert.equal(r1.status, 200);
    const enHead = firstLine(await r1.json());
    assert.ok(enHead.startsWith("### ") && !/[\u4e00-\u9fff]/.test(enHead), `应为英文标题: ${enHead}`);

    // 2. 未鉴权非 /api/ 请求带 X-CC-Lang: zh —— 必须被忽略，不得污染 LAST_LANG
    const u1 = await fetch(`${base}/unauth-lang-probe`, {
      method: "POST",
      headers: { "x-cc-lang": "zh" },
    });
    assert.equal(u1.status, 404);
    const u2 = await fetch(`${base}/index.html`, {
      method: "GET",
      headers: { "x-cc-lang": "zh" },
    });
    assert.ok(u2.status === 200 || u2.status === 404);

    // 3. 后续已鉴权请求不带 X-CC-Lang：仍应保持英文（LAST_LANG 未被未鉴权请求篡改为 zh）
    const r2 = await fetch(`${base}/api/issue-draft`, {
      method: "GET",
      headers: { "x-cc-token": tok },
    });
    assert.equal(r2.status, 200);
    const afterUnauthHead = firstLine(await r2.json());
    assert.equal(afterUnauthHead, enHead, `LAST_LANG 被未鉴权请求篡改：en=${enHead}, after=${afterUnauthHead}`);

    // 4. 已鉴权请求主动切到 zh：应正常生效并持久到下一条不带头的已鉴权请求
    const r3 = await fetch(`${base}/api/issue-draft`, {
      method: "GET",
      headers: { "x-cc-token": tok, "x-cc-lang": "zh" },
    });
    assert.equal(r3.status, 200);
    const zhHead = firstLine(await r3.json());
    assert.notEqual(zhHead, enHead, `已鉴权请求切换 X-CC-Lang: zh 应返回中文标题，got=${zhHead}`);

    const r4 = await fetch(`${base}/api/issue-draft`, {
      method: "GET",
      headers: { "x-cc-token": tok },
    });
    assert.equal(r4.status, 200);
    const afterZhHead = firstLine(await r4.json());
    assert.equal(afterZhHead, zhHead, "已鉴权请求更新的 LAST_LANG 应在后续无头请求延续");
  } finally {
    child.kill("SIGTERM");
    await new Promise((r) => { const t = setTimeout(() => { child.kill("SIGKILL"); r(); }, 3000); child.once("exit", () => { clearTimeout(t); r(); }); });
    fs.rmSync(home, { recursive: true, force: true });
  }
});

// ── Runs-CE9 (P2): runFlag 写盘失败期间状态反复翻转不得泄漏多个重试定时器 ──
test("Runs-CE9：syncFlag 取消既有 flagTimer，反复翻转状态后活跃重试定时器恒 <= 1", () => {
  const home = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "lean-runs-ce9-"));
  try {
    // 放一个同名目录挡住 .run-active，令 runFlag(true) 写盘失败并排重试定时器
    fs.mkdirSync(path.join(home, ".run-active"));
    const script = `
      const active = new Set();
      let maxActive = 0;
      const origSet = globalThis.setTimeout;
      const origClear = globalThis.clearTimeout;
      globalThis.setTimeout = function(fn, ms, ...args) {
        const h = origSet.call(this, (...a) => { active.delete(h); return fn(...a); }, ms, ...args);
        active.add(h);
        if (active.size > maxActive) maxActive = active.size;
        return h;
      };
      globalThis.clearTimeout = function(h) {
        active.delete(h);
        return origClear.call(this, h);
      };
      const runs = await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "runs.mjs")).href)});
      const traces = [];
      for (let i = 0; i < 10; i++) {
        runs.runFlag(true);
        traces.push(active.size);
        runs.runFlag(false);
        traces.push(active.size);
      }
      runs.runFlag(true);
      const afterTrue = active.size;
      runs.runFlag(false);
      const afterFalse = active.size;
      console.log(JSON.stringify({ maxActive, afterTrue, afterFalse, traces }));
      process.exit(0);
    `;
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
      env: { ...process.env, CCAPP_HOME: home, HOME: home, CCAPP_TEST: "1" },
      encoding: "utf8",
      timeout: 15000,
    });
    assert.equal(r.status, 0, r.stderr || r.stdout);
    const out = JSON.parse(r.stdout.trim().split("\n").pop());
    assert.ok(out.maxActive <= 1, `活跃重试定时器超过 1 个（发生泄漏）: ${JSON.stringify(out)}`);
    assert.equal(out.afterTrue, 1, "写失败后应恰好挂 1 个重试定时器");
    assert.equal(out.afterFalse, 0, "切回 false 成功后必须清掉旧重试定时器");
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
});
