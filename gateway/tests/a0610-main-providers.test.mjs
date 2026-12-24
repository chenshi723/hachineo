// 厂商配置（gw/providers.mjs）：0.6.9 审计 P1-1 / P1-2 / P1-15 + 升级迁移 + Gemini 接口校验
// 配置是模块加载时读的：每个场景在子进程里用自己的临时 home 跑，别和别的测试文件共用一份配置
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const GW = path.join(path.dirname(fileURLToPath(import.meta.url)), "..", "gw");
const ROOT = fs.mkdtempSync(path.join(process.env.CCAPP_WORKSPACE, "a0610-prov-"));
let seq = 0;

/** 在子进程里：先写好 files（相对 home），再 import providers.mjs 跑 code；code 里 console.log(JSON) 作为结果 */
function scenario(files, code) {
  const home = path.join(ROOT, "h" + ++seq);
  fs.mkdirSync(home, { recursive: true });
  for (const [f, v] of Object.entries(files)) fs.writeFileSync(path.join(home, f), typeof v === "string" ? v : JSON.stringify(v));
  const src = `const P = await import(${JSON.stringify(path.join(GW, "providers.mjs"))}); (await import(${JSON.stringify(path.join(GW, "engine-agy-adapter.mjs"))})).bindAgyEnginePorts(); ${code}; process.exit(0);`;
  const r = spawnSync(process.execPath, ["--input-type=module", "-e", src], {
    env: { ...process.env, CCAPP_HOME: home, HOME: home, CCAPP_WORKSPACE: path.join(home, "ws"), CCAPP_PREFIX: "" }, encoding: "utf8", timeout: 30000 });
  return { rc: r.status, out: r.stdout.trim().split("\n").pop(), err: r.stderr, home };
}

test("已下线的旧预设与 custom-1 在配置加载时平滑迁回 antigravity；新建未知接口拒收", () => {
  for (const retired of ["deepseek", "anthropic", "antigravity-adc", "custom-1"]) {
    const r = scenario({ "ccapp-providers.json": { active: retired, providers: { [retired]: { apiKey: "fixture-k" } } } }, `
      console.log(JSON.stringify({ active: P.PROVIDER.id, migrated: P.PROVIDER_MIGRATED_FROM, cfgActive: P.PROVIDERS_CFG.active, gone: P.providerById(${JSON.stringify(retired)}) }));`);
    assert.equal(r.rc, 0, r.err);
    assert.deepEqual(JSON.parse(r.out), { active: "antigravity", migrated: retired, cfgActive: "antigravity", gone: null });
  }
  const bad = scenario({}, `const s = P.upsertProvider("", { baseUrl: "https://a.example", apiKey: "k" }); console.log(JSON.stringify({ ok: !!s.ok, error: s.error }));`);
  assert.equal(bad.rc, 0, bad.err);
  assert.deepEqual(JSON.parse(bad.out), { ok: false, error: "unknown_provider" });
});

test("P1-1：配置文件坏了 → 原文件留底，保存不会把 Key 覆盖没", () => {
  const bad = '{"providers":{"gemini-custom":{"baseUrl":"https://a.example","apiKey":"SECRET-1"}}';   // 少个 }
  const r = scenario({ "ccapp-providers.json": bad },
    `const r = P.upsertProvider("gemini-custom", { baseUrl: "https://b.example", apiKey: "k2", defaultModel: "m2" }); console.log(JSON.stringify({ ok: r.ok }));`);
  assert.equal(r.rc, 0, r.err);
  const bads = fs.readdirSync(r.home).filter((f) => f.startsWith("ccapp-providers.json.bad-"));
  assert.equal(bads.length, 1);
  assert.equal(fs.readFileSync(path.join(r.home, bads[0]), "utf8"), bad, "坏文件原样留着（Key 在里面）");
});

test("P1-2：改了端点主机又没给新 Key → 旧 Key 清掉；同主机改路径、或给了新 Key → 照旧", () => {
  const cfg = { "ccapp-providers.json": { active: "antigravity", providers: { "gemini-custom": { baseUrl: "https://a.example/x", defaultModel: "m", apiKey: "OLD" } } } };
  const r = scenario(cfg, `
    const fs = (await import('node:fs')).default;
    const a = P.upsertProvider("gemini-custom", { baseUrl: "https://evil.example", defaultModel: "m" });
    const k1 = JSON.parse(fs.readFileSync(process.env.CCAPP_HOME + "/ccapp-providers.json", "utf8")).providers["gemini-custom"].apiKey ?? null;
    console.log(JSON.stringify({ cleared: !!a.keyCleared, k1 }));`);
  assert.equal(r.rc, 0, r.err);
  assert.deepEqual(JSON.parse(r.out), { cleared: true, k1: null });

  const r2 = scenario(cfg, `
    const fs = (await import('node:fs')).default;
    const a = P.upsertProvider("gemini-custom", { baseUrl: "https://a.example/y", defaultModel: "m" });
    const b = P.upsertProvider("gemini-custom", { baseUrl: "https://c.example", defaultModel: "m", apiKey: "NEW" });
    const k = JSON.parse(fs.readFileSync(process.env.CCAPP_HOME + "/ccapp-providers.json", "utf8")).providers["gemini-custom"].apiKey;
    console.log(JSON.stringify({ a: !!a.keyCleared, b: !!b.keyCleared, k }));`);
  assert.equal(r2.rc, 0, r2.err);
  assert.deepEqual(JSON.parse(r2.out), { a: false, b: false, k: "NEW" });
});

test("P1-2 补：旧密钥按对话/清单端点各自的来源绑定 —— 互换主机、清单挪源、换端口协议 → 清；同源改路径 → 不动", () => {
  const cfg = { "ccapp-providers.json": { active: "antigravity", providers: { "gemini-custom": { baseUrl: "https://a.example", modelsUrl: "https://b.example", defaultModel: "m", apiKey: "OLD" } } } };
  const s = (b) => scenario(cfg, `
    const fs = (await import('node:fs')).default;
    const a = P.upsertProvider("gemini-custom", ${JSON.stringify(b)});
    const k1 = JSON.parse(fs.readFileSync(process.env.CCAPP_HOME + "/ccapp-providers.json", "utf8")).providers["gemini-custom"].apiKey ?? null;
    console.log(JSON.stringify({ cleared: !!a.keyCleared, k1, k2: P.PROVIDERS_CFG.providers["gemini-custom"].apiKey ?? null }));`);
  for (const b of [
    { baseUrl: "https://b.example", modelsUrl: "https://a.example" },   // 两端点互换主机：主机集合没变，但两把 Key 的接收方都换了
    { modelsUrl: "https://a.example" },                                  // 清单源挪到对话源：集合变小，但清单那把的接收方变了
    { modelsUrl: "" },                                                   // 清单删掉（回落对话源），此前却绑定过 b 源
    { modelsUrl: "https://c.example" },                                  // 清单源挪到第三家主机
    { baseUrl: "https://a.example:8443" },                               // 同主机换端口 = 另一个来源
    { baseUrl: "http://a.example" },                                     // 明文 http 也算换了来源
  ]) {
    const r = s(b);
    assert.equal(r.rc, 0, r.err);
    assert.deepEqual(JSON.parse(r.out), { cleared: true, k1: null, k2: null });
  }
  const r = s({ baseUrl: "https://a.example/x/y", modelsUrl: "https://b.example/n" });
  assert.equal(r.rc, 0, r.err);
  assert.deepEqual(JSON.parse(r.out), { cleared: false, k1: "OLD", k2: "OLD" });
  const cfg2 = { "ccapp-providers.json": { active: "antigravity", providers: { "gemini-custom": { baseUrl: "https://a.example", defaultModel: "m", apiKey: "OLD" } } } };
  const s2 = (b) => scenario(cfg2, `
    const fs = (await import('node:fs')).default;
    const a = P.upsertProvider("gemini-custom", ${JSON.stringify(b)});
    const k1 = JSON.parse(fs.readFileSync(process.env.CCAPP_HOME + "/ccapp-providers.json", "utf8")).providers["gemini-custom"].apiKey ?? null;
    console.log(JSON.stringify({ cleared: !!a.keyCleared, k1, k2: P.PROVIDERS_CFG.providers["gemini-custom"].apiKey ?? null }));`);
  const r3 = s2({ modelsUrl: "https://b.example" });
  assert.equal(r3.rc, 0, r3.err);
  assert.deepEqual(JSON.parse(r3.out), { cleared: true, k1: null, k2: null });
  const r4 = s2({ modelsUrl: "https://a.example/models" });
  assert.equal(r4.rc, 0, r4.err);
  assert.deepEqual(JSON.parse(r4.out), { cleared: false, k1: "OLD", k2: "OLD" });
});

test("195-Z.5：账本语法坏了 → 留底，实调 noteTokenDelta 增量入账且不重复入账", () => {
  const bad = '{"gemini-key":{"since":1,"tok":[[1,2,3,4]]';
  const ts = Date.now();
  const hour = Math.floor(ts / 3600e3) * 3600e3;
  const r = scenario({ "ccapp-billing.json": bad }, `
    const hasLegacy = ("noteTokens" in P) || ("noteTokens" in P._billForTest);
    P.noteTokenDelta("gemini-key", { i: 15, o: 4, c: 5 }, ${ts});
    P.noteTokenDelta("gemini-key", { i: 0, o: 0, c: 0 }, ${ts});
    await new Promise((ok) => setTimeout(ok, 800));
    console.log(JSON.stringify({ hasLegacy, tok: P.BILL["gemini-key"]?.tok || null }));`);
  assert.equal(r.rc, 0, r.err);
  const res = JSON.parse(r.out);
  assert.equal(res.hasLegacy, false, "旧兼容口 noteTokens 应已移除");
  assert.deepEqual(res.tok, [[hour, 10, 4, 5]], "noteTokenDelta 应扣除 cache 后的净输入入账，且零增量不重复入账");
  const bads = fs.readdirSync(r.home).filter((f) => f.startsWith("ccapp-billing.json.bad-"));
  assert.equal(bads.length, 1);
  assert.equal(fs.readFileSync(path.join(r.home, bads[0]), "utf8"), bad);
  const saved = JSON.parse(fs.readFileSync(path.join(r.home, "ccapp-billing.json"), "utf8"));
  assert.deepEqual(saved["gemini-key"]?.tok, [[hour, 10, 4, 5]], "防抖落盘后的新账本应准确保留真实增量");
});

test("195-Z.1：设置文件坏了 → 留底；之后保存写的是新文件，坏的那份还在", () => {
  const bad = '{"model":"keep-me","addDirs":["/x"]';
  const r = scenario({ "ccapp-settings.json": bad }, `const S = await import(${JSON.stringify(path.join(GW, "settings-store.mjs"))}); console.log(JSON.stringify({ saved: S.saveSettings(), model: S.SETTINGS.model ?? null }));`);
  assert.equal(r.rc, 0, r.err);
  assert.deepEqual(JSON.parse(r.out), { saved: true, model: null });
  const bads = fs.readdirSync(r.home).filter((f) => f.startsWith("ccapp-settings.json.bad-"));
  assert.equal(bads.length, 1);
  assert.equal(fs.readFileSync(path.join(r.home, bads[0]), "utf8"), bad);
});

// 本机回环上起一个假厂商：路径 → [状态码, 正文]；记下收到的请求头
const fakeVendor = (routes) => `
  const http = await import("node:http");
  const ROUTES = ${JSON.stringify(routes)}; const seen = [];
  const srv = http.createServer((q, s) => { seen.push({ url: q.url, xgoog: q.headers["x-goog-api-key"] || null, auth: q.headers.authorization || null });
    const k = Object.keys(ROUTES).find((p) => q.url.startsWith(p)); const [st, body] = k ? ROUTES[k] : [404, "nope"];
    q.resume(); s.writeHead(st, { "content-type": "application/json" }); s.end(body); });
  await new Promise((r) => srv.listen(0, "127.0.0.1", r));
  const base = "http://127.0.0.1:" + srv.address().port;`;
const custom = (extra) => ({ "ccapp-providers.json": { active: "gemini-custom", providers: { "gemini-custom": { baseUrl: "http://127.0.0.1:1", defaultModel: "m1", apiKey: "K1", ...extra } } } });
function keyTest(routes, extra) {
  return scenario(custom(extra), `${fakeVendor(routes)}
    const v = P.PROVIDERS_CFG.providers["gemini-custom"]; v.baseUrl = base; if (v.modelsUrl) v.modelsUrl = base + v.modelsUrl;
    const r = await P.testProvider("gemini-custom"); console.log(JSON.stringify({ ok: r.ok, message: r.message, seen }));`);
}

test("U.5：清单接口回 200 但不是清单（HTML / 空体 / 包着错误）→ 不报密钥有效", () => {
  for (const body of ["<html>login</html>", "", '{"success":false,"msg":"invalid key"}', '{"error":{"message":"bad key"}}']) {
    const r = keyTest({ "/v1beta/models": [200, body] }, { modelsUrl: "/v1beta/models" });
    assert.equal(r.rc, 0, r.err);
    const j = JSON.parse(r.out);
    assert.equal(j.ok, false, `正文 ${JSON.stringify(body)} 被当成有效：${j.message}`);
  }
  const ok = JSON.parse(keyTest({ "/v1beta/models": [200, '{"models":[{"name":"models/m1"}]}'] }, { modelsUrl: "/v1beta/models" }).out);
  assert.equal(ok.ok, true, ok.message);
});

test("U.5：Gemini 清单自动退回 generateContent 试发也认回复形状，且清单带 x-goog-api-key", () => {
  const bad = JSON.parse(keyTest({ "/v1beta/models/m1:generateContent": [200, "<html></html>"], "/v1beta/models": [404, "{}"] }, {}).out);
  assert.equal(bad.ok, false, bad.message);
  const good = JSON.parse(keyTest({ "/v1beta/models/m1:generateContent": [200, '{"candidates":[{"content":{"parts":[{"text":"hi"}]}}]}'], "/v1beta/models": [404, "{}"] }, {}).out);
  assert.equal(good.ok, true, good.message);
  assert.deepEqual([good.seen[0].xgoog, good.seen[0].auth], ["K1", null]);
});

test("U.7：Gemini 清单分页（nextPageToken）顺着 pageToken 拉完", () => {
  const page = (ids, nextPageToken) => JSON.stringify({ models: ids.map((id) => ({ name: "models/" + id })), ...(nextPageToken ? { nextPageToken } : {}) });
  const r = scenario(custom({ modelsUrl: "/v1beta/models" }), `${fakeVendor({ "/v1beta/models?pageToken=p2": [200, page(["m3", "m4"], "p3")], "/v1beta/models?pageToken=p3": [200, page(["m5"])], "/v1beta/models": [200, page(["m1", "m2"], "p2")] })}
    const v = P.PROVIDERS_CFG.providers["gemini-custom"]; v.baseUrl = base; v.modelsUrl = base + v.modelsUrl;
    const M = await import(${JSON.stringify(path.join(GW, "models.mjs"))});
    const list = await M.fetchModels(true, v); console.log(JSON.stringify({ ids: list.map((m) => m.id), seen }));`);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  for (const id of ["m1", "m2", "m3", "m4", "m5"]) assert.ok(j.ids.includes(id), `少了 ${id}：${j.ids}`);
  assert.equal(j.seen.length, 3);
});

test("199-9-02：远程明文 http 只警告不拦；本机回环、https 不警告", () => {
  const cfg = { "ccapp-providers.json": { active: "antigravity", providers: {} } };
  const r = scenario(cfg, `
    const a = P.upsertProvider("gemini-custom", { baseUrl: "http://192.168.1.5:8080", defaultModel: "m", apiKey: "K" });
    const b = P.upsertProvider("gemini-custom", { baseUrl: "http://127.0.0.1:4000", defaultModel: "m", apiKey: "K" });
    const c = P.upsertProvider("gemini-custom", { baseUrl: "https://x.example", defaultModel: "m", apiKey: "K" });
    console.log(JSON.stringify([a, b, c].map((x) => [!!x.ok, !!x.plainHttp, !!x.warning, !!x.provider?.plainHttp])));`);
  assert.equal(r.rc, 0, r.err);
  assert.deepEqual(JSON.parse(r.out), [[true, true, true, true], [true, false, false, false], [true, false, false, false]]);
});
