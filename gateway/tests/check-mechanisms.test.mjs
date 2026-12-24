// 仓库检查机制全链路回归测试（HachiNeo）：
// ① upd_status 纯只读 + checkedOnce + lastAutoCheck
// ③ notices.mjs 直读 CCAPP_APP_VERSION + Env.java 注入
// ④ 仓库内 claude-code/verified.json(.sig) 公钥验签门禁
// ⑥ Updater.loop() 冷启动 +20s 静默首查与自适应定时
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import http from "node:http";
import crypto from "node:crypto";

delete process.env.CCAPP_PREFIX;
await import("../gw/config.mjs");
const { NEXT } = await import("../gw/http.mjs");
const { PUBKEY } = await import("../gw/notices.mjs");
const { bindAgyEnginePorts } = await import("../gw/engine-agy-adapter.mjs");
bindAgyEnginePorts();
const { routeDevside } = await import("../gw/devside.mjs");

const REPO_ROOT = path.resolve(new URL("../..", import.meta.url).pathname);
const readRepo = (rel) => fs.readFileSync(path.join(REPO_ROOT, rel), "utf8");

test("链路④：仓库内 claude-code/verified.json 与 .sig 必须通过 notices.mjs 正式公钥验签", () => {
  const body = fs.readFileSync(path.join(REPO_ROOT, "claude-code", "verified.json"));
  const sig = fs.readFileSync(path.join(REPO_ROOT, "claude-code", "verified.json.sig"), "utf8").trim();
  assert.equal(crypto.verify(null, body, PUBKEY, Buffer.from(sig, "base64")), true, "verified.json.sig 公钥验签必须通过");
  const doc = JSON.parse(body.toString("utf8"));
  assert.equal(typeof doc.versions, "object");
});

test("链路①：开发端 /api/app/upd_status 纯只读不隐式触发检查，且返回 checkedOnce=false 与 agy 项", async () => {
  const origFetch = globalThis.fetch;
  let remoteHits = 0;
  globalThis.fetch = async (u, opts) => {
    const s = String(u);
    if (!s.startsWith("http://127.0.0.1:")) remoteHits++;
    return origFetch(u, opts);
  };
  const srv = http.createServer(async (req, res) => {
    const u = new URL(req.url, "http://127.0.0.1");
    if ((await routeDevside(req, res, u, u.pathname)) !== NEXT) return;
    res.writeHead(404).end();
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  try {
    const port = srv.address().port;
    const r = await origFetch(`http://127.0.0.1:${port}/api/app/upd_status`);
    assert.equal(r.status, 200);
    const body = await r.json();
    assert.equal(body.ok, true);
    assert.equal(body.checkedOnce, false, "冷启动未检查过时 checkedOnce 应为 false");
    assert.equal(body.lastAutoCheck, 0, "upd_status 应透出 lastAutoCheck");
    assert.equal(body.checking, false, "upd_status 不得隐式触发 devUpdCheck");
    assert.equal(body.items?.[0]?.id, "agy");
    assert.equal(remoteHits, 0, "upd_status 不得发起远端网络检查");
  } finally {
    srv.close();
    globalThis.fetch = origFetch;
  }
});

test("链路①③⑥：关键接线与 Java/网关源码契约核验", () => {
  const updater = readRepo("android/java/ha/chi/neo/Updater.java");
  assert.match(updater, /private volatile boolean checkedOnce;/);
  assert.doesNotMatch(updater, /if \(!checking && "unknown"\.equals\(app\.state\) && "unknown"\.equals\(claude\.state\)\) checkAsync\(true\);/);
  assert.match(updater, /\.put\("lastAutoCheck",\s*prefs\(\)\.getLong\("lastAutoCheck",\s*0\)\)/);
  assert.match(updater, /\.put\("checkedOnce", checkedOnce\)/);
  assert.match(updater, /finally\s*\{\s*checkedOnce = true;\s*\}/);
  assert.match(updater, /if \(!manual\) ed\.putLong\("lastAutoCheck", now\);/);
  assert.match(updater, /long autoAge = System\.currentTimeMillis\(\) - prefs\(\)\.getLong\("lastAutoCheck", 0\);/);
  assert.match(updater, /else if \(loopOn && auto\(\) && env\.devkitReady\(\) && !checkedOnce\) checkAsync\(true\);/);
  assert.match(updater, /Math\.max\(60_000L,\s*Math\.min\(30 \* 60_000L,\s*AUTO_EVERY - autoAge\)\)/);

  const devside = readRepo("gateway/gw/devside.mjs");
  assert.match(devside, /lastAutoCheck:\s*0/);
  assert.match(devside, /if \(!manual\) devUpd\.lastAutoCheck = devUpd\.lastCheck;/);

  const envJava = readRepo("android/java/ha/chi/neo/Env.java");
  assert.match(envJava, /e\.put\("CCAPP_APP_VERSION",\s*appVersion\)/);

  const notices = readRepo("gateway/gw/notices.mjs");
  assert.match(notices, /process\.env\.CCAPP_APP_VERSION/);
});
