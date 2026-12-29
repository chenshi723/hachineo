// HTML 预览（gw/preview.mjs）：凭证能读到页面目录里的资源，但以点开头的路径、私钥证书一类不交（审查 10-29 高1）
import "../gw/config.mjs";   // 放最前：没走 scripts/test.mjs（没有临时 home）就在这里拦下，下面一行都不跑
import test, { after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import http from "node:http";
import crypto from "node:crypto";
import zlib from "node:zlib";
import { spawn } from "node:child_process";
import { once } from "node:events";
import { CFG } from "../gw/config.mjs";
import { routePreview } from "../gw/preview.mjs";
import { previewEntry } from "../gw/archiver.mjs";

// 每次建一个新的独有目录：绕过 scripts/test.mjs 直接跑时，收尾也只删自己建的，不会碰工作区里已有的 pvtest（#49 P2-18）
fs.mkdirSync(CFG.workspace, { recursive: true });
const site = fs.mkdtempSync(path.join(CFG.workspace, "pvtest-"));
for (const [f, s] of Object.entries({ "index.html": "<p>hi</p>", "assets/app.js": "1", ".env": "KEY=1", ".git/config": "x", "certs/server.key": "k", "id_ed25519": "k", ".well-known/a.json": "{}" })) {
  fs.mkdirSync(path.dirname(path.join(site, f)), { recursive: true });
  fs.writeFileSync(path.join(site, f), s);
}
const gw = http.createServer((req, res) => routePreview(req, res, new URL(req.url, "http://x"), new URL(req.url, "http://x").pathname));
await new Promise((ok) => gw.listen(0, "127.0.0.1", ok));
after(() => { gw.close(); fs.rmSync(site, { recursive: true, force: true }); });

test("预览凭证：页面资源照常，点路径和私钥不交", async () => {
  const r = await (await fetch(`http://127.0.0.1:${gw.address().port}/api/preview`, { method: "POST", body: JSON.stringify({ path: path.join(site, "index.html") }) })).json();
  assert.match(r.url, /^http:\/\/localhost:\d+\/[0-9a-f]{24}\/index\.html$/);
  const base = r.url.replace(/index\.html$/, "");
  const code = async (rel) => (await fetch(base + rel)).status;
  assert.equal(await code("index.html"), 200);
  assert.equal((await fetch(base + "index.html")).headers.get("referrer-policy"), "same-origin", "带令牌的网址只给同源当 Referer（外站拿不到；预览服务自己靠它给站点绝对路径找凭证）");
  assert.equal((await fetch(base + "nope.html")).headers.get("referrer-policy"), "same-origin");
  assert.equal(await code("assets/app.js"), 200);
  assert.equal(await code(".well-known/a.json"), 200);
  for (const rel of [".env", ".git/config", "certs/server.key", "id_ed25519", "assets/../.env"]) assert.equal(await code(rel), 403, rel);
});

test("默认断网：带 CSP 和回报地址，拦下的外站记下来；点「联网」后不再带 CSP（审查 v0513b 中-5）", async () => {
  const api = (b) => fetch(`http://127.0.0.1:${gw.address().port}/api/preview`, { method: "POST", body: JSON.stringify(b) }).then((r) => r.json());
  const r = await api({ path: path.join(site, "index.html") });
  assert.equal(r.net, false);
  const cap = r.url.match(/\/([0-9a-f]{24})\//)[1];
  const csp = (await fetch(r.url)).headers.get("content-security-policy") || "";
  assert.match(csp, /connect-src 'self'/);
  assert.match(csp, /form-action 'self'/);
  assert.match(csp, new RegExp(`report-uri /__cc/csp/${cap}$`));
  assert.ok(!/default-src[^;]*\*/.test(csp), "default-src 不能放开");
  const origin = new URL(r.url).origin;
  const rep = await fetch(`${origin}/__cc/csp/${cap}`, { method: "POST", headers: { "content-type": "application/csp-report" }, body: JSON.stringify({ "csp-report": { "blocked-uri": "https://evil.example/x?d=1" } }) });
  assert.equal(rep.status, 204);
  // 别人的凭证、乱写的报告不出错也不记
  assert.equal((await fetch(`${origin}/__cc/csp/${"0".repeat(24)}`, { method: "POST", body: "{}" })).status, 204);
  assert.equal((await fetch(`${origin}/__cc/csp/${cap}`, { method: "POST", body: "not json" })).status, 204);
  const st = await (await fetch(`http://127.0.0.1:${gw.address().port}/api/preview/state?cap=${cap}`)).json();
  assert.deepEqual(st, { net: false, blocked: ["evil.example"] });
  // 打开联网：同一凭证、不带 CSP、拦截记录清空
  const r2 = await api({ path: path.join(site, "index.html"), net: true });
  assert.equal(r2.url, r.url);
  assert.equal(r2.net, true);
  assert.equal((await fetch(r.url)).headers.get("content-security-policy"), null);
  assert.deepEqual(await (await fetch(`http://127.0.0.1:${gw.address().port}/api/preview/state?cap=${cap}`)).json(), { net: true, blocked: [] });
  // 不传 net 的刷新沿用上次的选择
  assert.equal((await api({ path: path.join(site, "index.html") })).net, true);
  await api({ path: path.join(site, "index.html"), net: false });
  assert.match((await fetch(r.url)).headers.get("content-security-policy") || "", /connect-src 'self'/);
});

test("联网只给点头的那个网页：同目录换一页不继承（11-03 审查 M-2）", async () => {
  const api = (b) => fetch(`http://127.0.0.1:${gw.address().port}/api/preview`, { method: "POST", body: JSON.stringify(b) }).then((r) => r.json());
  fs.writeFileSync(path.join(site, "other.html"), "<p>b</p>");
  assert.equal((await api({ path: path.join(site, "index.html"), net: true })).net, true);
  assert.equal((await api({ path: path.join(site, "other.html") })).net, false, "换了网页要重新允许");
  assert.equal((await api({ path: path.join(site, "index.html") })).net, false, "回到原来那页也不复活（凭证已被换页改成断网）");
  await api({ path: path.join(site, "index.html"), net: false });
});

test("联网的网页里点链接跳到同目录别的网页：那一页照离线处理（复核 11-03 M-2 余项）", async () => {
  const api = (b) => fetch(`http://127.0.0.1:${gw.address().port}/api/preview`, { method: "POST", body: JSON.stringify(b) }).then((r) => r.json());
  fs.writeFileSync(path.join(site, "other.html"), "<p>b</p>");
  const r = await api({ path: path.join(site, "index.html"), net: true });
  // fetch 会自己把 sec-fetch-mode 设成 cors，模拟整页导航得用 http.get
  const base = r.url.replace(/index\.html$/, "");
  const csp = (rel, mode) => new Promise((ok, no) => http.get(base + rel, { headers: { "sec-fetch-mode": mode } }, (res) => { res.resume(); ok(res.headers["content-security-policy"] || null); }).on("error", no));
  assert.equal(await csp("index.html", "navigate"), null, "点了头的那页联网");
  assert.ok(await csp("other.html", "navigate"), "跳过去的那页要带离线 CSP");
  assert.equal(await csp("assets/app.js", "no-cors"), null, "那页自己的资源照常");
  await api({ path: path.join(site, "index.html"), net: false });
});

test("预览页不许注册 Service Worker：取 worker 脚本的请求一律拒（#131）", async () => {
  for (const net of [false, true]) {
    const r = await (await fetch(`http://127.0.0.1:${gw.address().port}/api/preview`, { method: "POST", body: JSON.stringify({ path: path.join(site, "index.html"), net }) })).json();
    const base = r.url.replace(/index\.html$/, "");
    assert.equal((await fetch(base + "assets/app.js", { headers: { "Service-Worker": "script" } })).status, 403, "net=" + net);
    assert.equal((await fetch(base + "assets/app.js")).status, 200, "普通脚本照常");
  }
});

test("X-CC-Preview-Up: 1 支持虚拟 Origin 反代向上查找二次资源，且 .env 命中 403 立即止步不上爬", async () => {
  const api = (b) => fetch(`http://127.0.0.1:${gw.address().port}/api/preview`, { method: "POST", body: JSON.stringify(b) }).then((r) => r.json());
  const subDir = path.join(site, "sub");
  fs.mkdirSync(subDir, { recursive: true });
  fs.writeFileSync(path.join(subDir, "page.html"), "<script src=\"/assets/app.js\"></script>");
  fs.writeFileSync(path.join(CFG.workspace, "ws-outer-secret.txt"), "outer");
  try {
    const r = await api({ path: path.join(subDir, "page.html") });
    const base = r.url.replace(/page\.html$/, "");
    const origin = new URL(r.url).origin;

    // 1) 无 X-CC-Preview-Up 且无 Referer 时，子目录找不到 assets/app.js -> 404
    assert.equal((await fetch(base + "assets/app.js")).status, 404);
    // 2) 带 X-CC-Preview-Up: 1 时，在预授 bases 范围内向上命中 site/assets/app.js -> 200
    const upRes = await fetch(base + "assets/app.js", { headers: { "X-CC-Preview-Up": "1" } });
    assert.equal(upRes.status, 200);
    assert.equal(await upRes.text(), "1");
    // 3) 绝不能越过 broad dir 爬进 workspace 根
    assert.equal((await fetch(base + "ws-outer-secret.txt", { headers: { "X-CC-Preview-Up": "1" } })).status, 404);

    // 4) .env 命中 PREVIEW_DENY -> 403 且绝不上爬（无论 X-CC-Preview-Up 还是 Referer）
    assert.equal((await fetch(base + ".env", { headers: { "X-CC-Preview-Up": "1" } })).status, 403, "X-CC-Preview-Up 不得放行 .env");
    assert.equal((await fetch(`${origin}/.env`, { headers: { Referer: r.url } })).status, 403, "viaRef 不得放行上级 .env");

    // 5) 子目录本身有 .env（403）时立刻止步返回 403，且非点名外链软链命中 403 也不继续向上爬
    fs.writeFileSync(path.join(subDir, ".env"), "SUB=1");
    assert.equal((await fetch(base + ".env", { headers: { "X-CC-Preview-Up": "1" } })).status, 403);
    const escLink = path.join(subDir, "assets-esc.js");
    fs.writeFileSync(path.join(site, "assets-esc.js"), "parent-ok");
    fs.symlinkSync(path.join(CFG.workspace, "ws-outer-secret.txt"), escLink);
    try {
      assert.equal((await fetch(base + "assets-esc.js", { headers: { "X-CC-Preview-Up": "1" } })).status, 403, "命中 403 后绝不可继续向上查找同名父文件");
    } finally {
      fs.rmSync(escLink, { force: true });
      fs.rmSync(path.join(site, "assets-esc.js"), { force: true });
    }
  } finally {
    fs.rmSync(path.join(CFG.workspace, "ws-outer-secret.txt"), { force: true });
  }
});

test("M-2 兄弟页策略加固：联网页同目录的 SVG/XHTML/XHT/XML 文档与 Worker/SharedWorker 均强制下发离线 CSP", async () => {
  const api = (b) => fetch(`http://127.0.0.1:${gw.address().port}/api/preview`, { method: "POST", body: JSON.stringify(b) }).then((r) => r.json());
  for (const [f, body] of Object.entries({
    "sib.svg": "<svg xmlns='http://www.w3.org/2000/svg'></svg>",
    "sib.xhtml": "<html xmlns='http://www.w3.org/1999/xhtml'/>",
    "sib.xht": "<html xmlns='http://www.w3.org/1999/xhtml'/>",
    "sib.xml": "<?xml version='1.0'?><root/>",
    "assets/worker.js": "self.onmessage = () => {};",
  })) {
    fs.writeFileSync(path.join(site, f), body);
  }
  const r = await api({ path: path.join(site, "index.html"), net: true });
  assert.equal(r.net, true);
  const base = r.url.replace(/index\.html$/, "");
  const getCsp = (rel, headers = {}) => new Promise((ok, no) => http.get(base + rel, { headers }, (res) => {
    res.resume();
    ok({ status: res.statusCode, csp: res.headers["content-security-policy"] || null });
  }).on("error", no));

  try {
    // 1) 主页与普通脚本照常无 CSP
    assert.equal((await getCsp("index.html", { "sec-fetch-mode": "navigate" })).csp, null);
    assert.equal((await getCsp("assets/app.js", { "sec-fetch-mode": "no-cors", "sec-fetch-dest": "script" })).csp, null);

    // 2) 非 g.page 的 SVG/XHTML/XHT/XML 无论 navigate 还是 cors/no-cors 都强制带 PV_CSP
    for (const doc of ["sib.svg", "sib.xhtml", "sib.xht", "sib.xml"]) {
      for (const mode of ["navigate", "no-cors", "cors"]) {
        const res = await getCsp(doc, { "sec-fetch-mode": mode });
        assert.equal(res.status, 200, `${doc} (${mode})`);
        assert.match(res.csp || "", /connect-src 'self'/, `${doc} (${mode}) 必须强制下发离线 CSP`);
      }
    }

    // 3) Worker / SharedWorker 强制带 PV_CSP
    for (const dest of ["worker", "sharedworker"]) {
      const res = await getCsp("assets/worker.js", { "sec-fetch-mode": "same-origin", "sec-fetch-dest": dest });
      assert.equal(res.status, 200, dest);
      assert.match(res.csp || "", /connect-src 'self'/, `sec-fetch-dest=${dest} 必须强制下发离线 CSP`);
    }

    // 4) 同目录子帧（Sec-Fetch-Dest: iframe/frame/document）无论 Sec-Fetch-Mode 均强制带 PV_CSP
    fs.writeFileSync(path.join(site, "child.html"), "<p>child</p>");
    for (const dest of ["iframe", "frame", "document"]) {
      for (const mode of ["no-cors", "navigate"]) {
        const res = await getCsp("child.html", { "sec-fetch-mode": mode, "sec-fetch-dest": dest });
        assert.equal(res.status, 200, `child.html (${mode}/${dest})`);
        assert.match(res.csp || "", /connect-src 'self'/, `sec-fetch-dest=${dest} (${mode}) 必须强制下发离线 CSP`);
      }
    }
  } finally {
    await api({ path: path.join(site, "index.html"), net: false });
  }
});

test("用系统浏览器打开（external: true）：独立短时 127.0.0.1 能力、不继承联网、禁 Eruda、防越界且严守闲置与硬上限 TTL", async () => {
  const api = (b) => fetch(`http://127.0.0.1:${gw.address().port}/api/preview`, {
    method: "POST",
    body: JSON.stringify(b),
  }).then((r) => r.json());
  const zhFile = path.join(site, "江南微缩街角.html");
  fs.writeFileSync(zhFile, "<!-- <head> --><!doctype html><html><head><title>江南</title></head><body><script src=\"/assets/app.js\"></script></body></html>");

  // 1) 先把内置预览开了联网，验证 external: true 默认仍为离线（绝不继承内置凭证的 net 状态，且不复用 cap）
  const inApp = await api({ path: zhFile, net: true });
  assert.match(inApp.url, /^http:\/\/localhost:\d+\/[0-9a-f]{24}\//);
  assert.equal(inApp.net, true);
  const inAppCap = inApp.url.match(/\/([0-9a-f]{24})\//)[1];

  const ext1 = await api({ path: zhFile, external: true });
  assert.equal(ext1.external, true);
  assert.equal(ext1.net, false, "external: true 未显式传 net:true 时必须默认离线");
  assert.equal(ext1.expiresInMs, 15 * 60e3);
  assert.match(ext1.url, /^http:\/\/127\.0\.0\.1:\d+\/[0-9a-f]{24}\/%E6%B1%9F%E5%8D%97%E5%BE%AE%E7%BC%A9%E8%A1%97%E8%A7%92\.html$/);
  const extUrl = new URL(ext1.url);
  assert.equal(extUrl.search, "", "外部预览 URL 不得携带任何查询参数或网关凭据");
  const extCap = extUrl.pathname.split("/")[1];
  assert.notEqual(extCap, inAppCap, "外部预览必须签发独立能力，绝不复用内置预览能力");

  // 再次申请内置预览不应误复用 external 能力
  const inApp2 = await api({ path: zhFile });
  assert.equal(inApp2.url.match(/\/([0-9a-f]{24})\//)[1], inAppCap, "内置预览只复用非 external 能力");

  // 2) 中文页面与相对/站点绝对资源正常 200，离线整页导航与 iframe 均注入 WebRTC 冻结桩（跳过注释假 <head> 且准确更新 Content-Length），同时禁 SW 与敏感文件
  const getRaw = (targetUrl, headers = {}) => new Promise((ok, no) => http.get(targetUrl, { headers }, (res) => {
    let body = "";
    res.setEncoding("utf8");
    res.on("data", (c) => { body += c; });
    res.on("end", () => ok({ status: res.statusCode, headers: res.headers, body }));
  }).on("error", no));
  const pageRes = await getRaw(ext1.url, { "sec-fetch-mode": "navigate" });
  assert.equal(pageRes.status, 200);
  assert.match(pageRes.headers["content-security-policy"] || "", /connect-src 'self'/);
  assert.equal(pageRes.headers["referrer-policy"], "same-origin");
  assert.equal(Number(pageRes.headers["content-length"]), Buffer.byteLength(pageRes.body, "utf8"), "注入 WebRTC 冻结桩后 Content-Length 必须准确");
  const realHeadPos = pageRes.body.indexOf("<head>", pageRes.body.indexOf("-->"));
  const stubPos = pageRes.body.indexOf("RTCPeerConnection");
  const titlePos = pageRes.body.indexOf("<title>江南</title>");
  assert.ok(realHeadPos > 0 && stubPos > realHeadPos && stubPos < titlePos, "external 离线 HTML 须在真实 <head> 最前注入 WebRTC 冻结桩");
  assert.ok(pageRes.body.includes("webkitRTCPeerConnection") && pageRes.body.includes("mozRTCPeerConnection") && pageRes.body.includes("SecurityError"));
  assert.ok(pageRes.body.includes("<!doctype html>") && pageRes.body.includes("<script src=\"/assets/app.js\"></script>"));
  const iframeRes = await getRaw(ext1.url, { "sec-fetch-mode": "no-cors", "sec-fetch-dest": "iframe" });
  assert.equal(iframeRes.status, 200);
  assert.ok(iframeRes.body.includes("RTCPeerConnection"), "external 离线 HTML 作为 iframe 加载时同样须注入 WebRTC 冻结桩");

  const relRes = await fetch(`${extUrl.origin}/${extCap}/assets/app.js`);
  assert.equal(relRes.status, 200);
  const refRes = await fetch(`${extUrl.origin}/assets/app.js`, { headers: { Referer: ext1.url } });
  assert.equal(refRes.status, 200);
  assert.equal((await fetch(`${extUrl.origin}/${extCap}/assets/app.js`, { headers: { "Service-Worker": "script" } })).status, 403);
  for (const denied of [".env", ".git/config", "certs/server.key", "id_ed25519"]) {
    assert.equal((await fetch(`${extUrl.origin}/${extCap}/${denied}`)).status, 403, `external cap 必须拒绝 ${denied}`);
  }

  // 3) 外部能力禁止读取内置调试脚本，且忽略 ?cc_devtools=1（绝不注入 Eruda）
  assert.equal((await fetch(`${extUrl.origin}/__cc/${extCap}/eruda.js`)).status, 404);
  assert.equal((await fetch(`${extUrl.origin}/__cc/${extCap}/pick.js`)).status, 404);
  const noInjectHtml = await (await fetch(`${ext1.url}?cc_devtools=1`)).text();
  assert.equal(noInjectHtml.includes("eruda.js"), false, "external 能力绝不得注入 Eruda");

  // 4) 显式 net: true 仅放行目标主页（不注入 WebRTC 桩），同目录兄弟页照旧强制离线 CSP 并注入 WebRTC 桩
  const extNet = await api({ path: zhFile, net: true, external: true });
  assert.equal(extNet.net, true);
  const extNetCap = new URL(extNet.url).pathname.split("/")[1];
  assert.notEqual(extNetCap, extCap, "每次外部打开都签发独立能力");
  const getDoc = (urlPath, headers = {}) => new Promise((ok, no) => http.get(`${extUrl.origin}${urlPath}`, { headers }, (res) => {
    let body = "";
    res.setEncoding("utf8");
    res.on("data", (c) => { body += c; });
    res.on("end", () => ok({ status: res.statusCode, csp: res.headers["content-security-policy"] || null, body }));
  }).on("error", no));
  const netMain = await getDoc(`/${extNetCap}/%E6%B1%9F%E5%8D%97%E5%BE%AE%E7%BC%A9%E8%A1%97%E8%A7%92.html`, { "sec-fetch-mode": "navigate" });
  assert.equal(netMain.csp, null);
  assert.equal(netMain.body, fs.readFileSync(zhFile, "utf8"), "net: true 主页不应注入 WebRTC 冻结桩");
  const netSib = await getDoc(`/${extNetCap}/index.html`, { "sec-fetch-mode": "navigate" });
  assert.match(netSib.csp || "", /connect-src 'self'/, "同目录兄弟页必须保持离线 CSP");
  assert.ok(netSib.body.includes("RTCPeerConnection"), "net: true 下同目录离线兄弟页仍须注入 WebRTC 冻结桩");

  // 4b) 子目录 sub/page.html 经 external: true + Referer 可向上加载 site/assets/app.js，且绝不越过 broadDirs 边界
  const extSubDir = path.join(site, "ext-sub");
  fs.mkdirSync(extSubDir, { recursive: true });
  const extSubPage = path.join(extSubDir, "page.html");
  fs.writeFileSync(extSubPage, "<!doctype html><html><head></head><body><script src=\"/assets/app.js\"></script></body></html>");
  const outerSecret = path.join(CFG.workspace, "ws-ext-outer-secret.txt");
  fs.writeFileSync(outerSecret, "secret");
  try {
    const extSub = await api({ path: extSubPage, external: true });
    const subOrigin = new URL(extSub.url).origin;
    const upOk = await fetch(`${subOrigin}/assets/app.js`, { headers: { Referer: extSub.url } });
    assert.equal(upOk.status, 200, "external 子目录页应能经 Referer 向上加载父目录资源");
    assert.equal(await upOk.text(), "1");
    assert.equal((await fetch(`${subOrigin}/ws-ext-outer-secret.txt`, { headers: { Referer: extSub.url } })).status, 404, "external 向上查找绝不得越过 workspace 根（broadDirs）");
    assert.equal((await fetch(`${subOrigin}/.env`, { headers: { Referer: extSub.url } })).status, 403, "external 向上查找绝不得放行 .env");
  } finally {
    fs.rmSync(outerSecret, { force: true });
  }

  // 4c) 200 上限能力驱逐：超限签发会淘汰最早能力，最新能力保持可用
  const firstCapGrant = await api({ path: zhFile, external: true });
  let latestCapGrant = firstCapGrant;
  for (let i = 0; i < 205; i++) {
    latestCapGrant = await api({ path: zhFile, external: true });
  }
  assert.equal((await fetch(firstCapGrant.url)).status, 404, "超过 200 上限后最早签发的外部能力必须被驱逐");
  assert.equal((await fetch(latestCapGrant.url)).status, 200, "最新签发的外部能力仍应可用");

  // 5) 闲置 TTL（15 分钟）与绝对上限 TTL（60 分钟）严格生效
  const origNow = Date.now;
  const t0 = origNow();
  try {
    let fakeNow = t0;
    Date.now = () => fakeNow;
    const extIdle = await api({ path: zhFile, external: true });
    const extHard = await api({ path: zhFile, external: true });
    const hardCap = new URL(extHard.url).pathname.split("/")[1];

    // 每 10 分钟续期一次 extHard，同时让 extIdle 超过 15 分钟闲置
    fakeNow = t0 + 10 * 60e3;
    assert.equal((await fetch(extHard.url)).status, 200);
    fakeNow = t0 + 16 * 60e3;
    assert.equal((await fetch(extIdle.url)).status, 404, "闲置超过 15 分钟后外部能力必须作废");
    assert.equal((await fetch(extHard.url)).status, 200, "持续访问的外部能力在硬上限内仍有效");

    // 持续续期直到超过 60 分钟硬上限，仍必须彻底作废
    for (const min of [26, 36, 46, 56]) {
      fakeNow = t0 + min * 60e3;
      assert.equal((await fetch(extHard.url)).status, 200, `${min} 分钟时未超硬上限`);
    }
    fakeNow = t0 + 61 * 60e3;
    assert.equal((await fetch(extHard.url)).status, 404, "超过 60 分钟硬上限即使持续访问也必须作废");
    const stGone = await (await fetch(`http://127.0.0.1:${gw.address().port}/api/preview/state?cap=${hardCap}`)).json();
    assert.deepEqual(stGone, { gone: true });
  } finally {
    Date.now = origNow;
    await api({ path: zhFile, net: false });
  }
});

// ── Cat 6a (H11): HTML5 属性引号感知注入、非 ASCII 兼容编码 415 拒注 + 真实无头 Chromium DOM 首段脚本执行验收 ──
function findChromiumBin() {
  if (process.env.CHROMIUM_BIN) return process.env.CHROMIUM_BIN;
  const names = ["chromium-headless", "google-chrome", "google-chrome-stable", "chromium", "chromium-browser"];
  for (const name of names) {
    for (const dir of (process.env.PATH || "").split(path.delimiter).filter(Boolean)) {
      const full = path.join(dir, name);
      try { fs.accessSync(full, fs.constants.X_OK); if (fs.statSync(full).isFile()) return full; } catch { /* 探测下一个候选 */ }
    }
  }
  return "";
}

test("H11: HTML5 属性内含 '>' / BOM / 无显式 <head> / 嵌套 srcdoc 精确注入且非 ASCII 兼容编码统一 415；无头 Chromium 首段脚本验证冻结", async () => {
  const api = (b) => fetch(`http://127.0.0.1:${gw.address().port}/api/preview`, {
    method: "POST", body: JSON.stringify(b),
  }).then((r) => r.json());
  const reqRaw = (method, targetUrl, headers = {}) => new Promise((ok, no) => {
    const req = http.request(targetUrl, { method, headers }, (res) => {
      const chunks = [];
      res.on("data", (c) => chunks.push(c));
      res.on("end", () => ok({ status: res.statusCode, headers: res.headers, buf: Buffer.concat(chunks) }));
    });
    req.on("error", no);
    req.end();
  });

  const probeScript = "<script>window.__rtcErr=(function(){try{new RTCPeerConnection();return 'OPEN';}catch(e){return e.name;}})();window.__rtcDesc=Object.getOwnPropertyDescriptor(window,'RTCPeerConnection');</script>";
  const h11Dir = path.join(site, "h11");
  fs.mkdirSync(h11Dir, { recursive: true });
  const files = {
    "attr-gt.html": Buffer.from(`<!doctype html><html><head data-label='n > 0' title="a > b">${probeScript}</head><body>ok-attr</body></html>`, "utf8"),
    "bom-no-head.html": Buffer.concat([Buffer.from([0xEF, 0xBB, 0xBF]), Buffer.from(`<html>${probeScript}<body>ok-bom</body></html>`, "utf8")]),
    "bare-script.html": Buffer.from(`${probeScript}<p>ok-bare</p>`, "utf8"),
    "srcdoc-nested.html": Buffer.from(`<!doctype html><html><head>${probeScript}</head><body><iframe srcdoc="<head><script>1</script></head>"></iframe></body></html>`, "utf8"),
    "utf16le.html": Buffer.concat([Buffer.from([0xFF, 0xFE]), Buffer.from("<html><head></head></html>", "utf16le")]),
    "utf16be.html": Buffer.from([0xFE, 0xFF, 0x00, 0x3C, 0x00, 0x68, 0x00, 0x74, 0x00, 0x6D, 0x00, 0x6C, 0x00, 0x3E]),
    "nul-byte.html": Buffer.from("<html>\0<head></head></html>", "latin1"),
    "iso2022.html": Buffer.from("<html>\x1B$B<head></head></html>", "latin1"),
    "meta-utf16.html": Buffer.from('<html><head><meta charset="utf-16"></head><body>x</body></html>', "utf8"),
    "unclosed-head.html": Buffer.from('<html><head data-x="unclosed', "utf8"),
  };
  for (const [nm, buf] of Object.entries(files)) fs.writeFileSync(path.join(h11Dir, nm), buf);

  // 1) 所有非 ASCII 兼容编码与未闭合头在 GET 与 HEAD 下均必须返回 415，绝不降级放行裸文件
  for (const bad of ["utf16le.html", "utf16be.html", "nul-byte.html", "iso2022.html", "meta-utf16.html", "unclosed-head.html"]) {
    const g = await api({ path: path.join(h11Dir, bad), external: true });
    const rGet = await reqRaw("GET", g.url, { "sec-fetch-mode": "navigate" });
    const rHead = await reqRaw("HEAD", g.url, { "sec-fetch-mode": "navigate" });
    assert.equal(rGet.status, 415, `${bad} GET 应返回 415`);
    assert.equal(rHead.status, 415, `${bad} HEAD 应返回 415`);
  }

  // 2) 合法边界页：注入偏移精确在完整 <head ...> 之后（不劈裂 data-label='n > 0'），且在首段 <script> 之前
  const attrGrant = await api({ path: path.join(h11Dir, "attr-gt.html"), external: true });
  const attrRes = await reqRaw("GET", attrGrant.url, { "sec-fetch-mode": "navigate" });
  assert.equal(attrRes.status, 200);
  const attrText = attrRes.buf.toString("utf8");
  const fullHeadOpen = `<head data-label='n > 0' title="a > b">`;
  const headIdx = attrText.indexOf(fullHeadOpen);
  const stubIdx = attrText.indexOf("RTCPeerConnection");
  const scriptIdx = attrText.indexOf("window.__rtcErr=");
  assert.ok(headIdx > 0 && stubIdx > headIdx + fullHeadOpen.length - 1 && stubIdx < scriptIdx,
    "H11: 注入点必须在完整 <head data-label='n > 0' title=\"a > b\"> 之后且早于页面首段脚本");

  // 3) 真实无头 Chromium 执行验收：验证页面第一段脚本在真实 Blink HTML5 解析器下观测到冻结的 RTCPeerConnection 且属性完好
  const chrome = findChromiumBin();
  if (chrome) {
    const work = fs.mkdtempSync(path.join(process.env.TMPDIR || os.tmpdir(), "pv-h11-"));
    const profile = path.join(work, "p");
    let child = null, ws = null;
    try {
      child = spawn(chrome, [
        "--headless=new", "--no-sandbox", "--disable-gpu", "--no-zygote", "--disable-dev-shm-usage",
        "--remote-debugging-port=0", "--remote-debugging-address=127.0.0.1", `--user-data-dir=${profile}`,
        "--no-first-run", "--disable-background-networking", "--no-proxy-server", "about:blank",
      ], { env: { ...process.env, HOME: work }, detached: true, stdio: ["ignore", "pipe", "pipe"] });
      let dbgPort = 0;
      for (let i = 0; i < 120 && !dbgPort; i++) {
        try { dbgPort = Number(fs.readFileSync(path.join(profile, "DevToolsActivePort"), "utf8").split("\n")[0]); } catch { /* 等待就绪 */ }
        if (!dbgPort) await new Promise((r) => setTimeout(r, 80));
      }
      assert.ok(dbgPort > 0, "Chromium DevToolsActivePort 应就绪");
      const tabs = await (await fetch(`http://127.0.0.1:${dbgPort}/json/list`)).json();
      ws = new WebSocket(tabs.find((x) => x.type === "page").webSocketDebuggerUrl);
      await once(ws, "open");
      let cid = 0;
      const pend = new Map();
      ws.addEventListener("message", ({ data }) => {
        const m = JSON.parse(data);
        if (m.id && pend.has(m.id)) { const fn = pend.get(m.id); pend.delete(m.id); fn(m); }
      });
      const cdp = (method, params = {}) => new Promise((ok, no) => {
        const id = ++cid;
        const t = setTimeout(() => { pend.delete(id); no(new Error(`CDP timeout ${method}`)); }, 12000);
        pend.set(id, (m) => { clearTimeout(t); m.error ? no(new Error(m.error.message)) : ok(m.result); });
        ws.send(JSON.stringify({ id, method, params }));
      });
      await cdp("Page.enable");
      for (const name of ["attr-gt.html", "bom-no-head.html", "bare-script.html", "srcdoc-nested.html"]) {
        const gr = await api({ path: path.join(h11Dir, name), external: true });
        await cdp("Page.navigate", { url: gr.url });
        let res = null;
        for (let i = 0; i < 80; i++) {
          const ev = await cdp("Runtime.evaluate", {
            expression: "document.readyState==='complete' && typeof window.__rtcErr==='string' ? { err: window.__rtcErr, w: window.__rtcDesc?.writable, c: window.__rtcDesc?.configurable, lbl: document.head?.getAttribute?.('data-label')||'', body: document.body?.textContent||'' } : null",
            returnByValue: true,
          });
          if (ev.result?.value) { res = ev.result.value; break; }
          await new Promise((r) => setTimeout(r, 50));
        }
        assert.ok(res, `Chromium 应完成加载 ${name}`);
        assert.equal(res.err, "SecurityError", `Chromium ${name} 首段脚本调用 RTCPeerConnection 必须抛出 SecurityError`);
        assert.equal(res.w, false, `Chromium ${name} RTCPeerConnection 必须不可写`);
        assert.equal(res.c, false, `Chromium ${name} RTCPeerConnection 必须不可配置`);
        if (name === "attr-gt.html") {
          assert.equal(res.lbl, "n > 0", "Chromium 中 <head data-label='n > 0'> 属性必须完整保留");
          assert.equal(res.body.trim(), "ok-attr", "Chromium 渲染正文不得混入属性碎片");
        }
      }
    } finally {
      ws?.close();
      if (child?.pid) { try { process.kill(-child.pid, "SIGKILL"); } catch { /* 进程已退出 */ } }
      fs.rmSync(work, { recursive: true, force: true });
    }
  }
});

// ── Cat 6b (L01): HEAD 与 GET 响应头/字节长度/散列及 16 MiB 精确边界（200 vs 413）完全一致 ──
test("L01: 外部离线 HTML 的 HEAD 与 GET 保持精确字节长度一致，且 16 MiB (200) vs 16 MiB+1 (413) 门禁一致", async () => {
  const api = (b) => fetch(`http://127.0.0.1:${gw.address().port}/api/preview`, {
    method: "POST", body: JSON.stringify(b),
  }).then((r) => r.json());
  const reqRaw = (method, targetUrl, headers = {}) => new Promise((ok, no) => {
    const req = http.request(targetUrl, { method, headers }, (res) => {
      const chunks = [];
      res.on("data", (c) => chunks.push(c));
      res.on("end", () => ok({ status: res.statusCode, headers: res.headers, buf: Buffer.concat(chunks) }));
    });
    req.on("error", no);
    req.end();
  });

  // 1) 中文 UTF-8 HTML：HEAD 与 GET Content-Length 精确等于注入后实发字节数，HEAD 零正文，重复 GET 散列一致
  const zhHtml = path.join(site, "l01-中文.html");
  fs.writeFileSync(zhHtml, "<!doctype html><html><head><title>杭州西湖</title></head><body>你好世界</body></html>", "utf8");
  const gZh = await api({ path: zhHtml, external: true });
  const hZh = await reqRaw("HEAD", gZh.url, { "sec-fetch-mode": "navigate" });
  const rZh1 = await reqRaw("GET", gZh.url, { "sec-fetch-mode": "navigate" });
  const rZh2 = await reqRaw("GET", gZh.url, { "sec-fetch-mode": "navigate" });
  assert.equal(hZh.status, 200);
  assert.equal(rZh1.status, 200);
  assert.equal(hZh.buf.length, 0, "HEAD 不得返回正文");
  assert.equal(Number(hZh.headers["content-length"]), rZh1.buf.length, "HEAD Content-Length 必须等于 GET 注入后实际字节数");
  assert.equal(Number(rZh1.headers["content-length"]), rZh1.buf.length);
  assert.equal(hZh.headers["content-security-policy"], rZh1.headers["content-security-policy"]);
  const sha = (b) => crypto.createHash("sha256").update(b).digest("hex");
  assert.equal(sha(rZh1.buf), sha(rZh2.buf), "重复 GET 响应正文散列应确定一致");

  // 2) 精确 16 MiB（200）与 16 MiB + 1 字节（413）：HEAD 与 GET 结果严格一致
  const MAX_HTML = 16 * 1024 * 1024;
  const prefix = Buffer.from("<!doctype html><html><head></head><body>", "utf8");
  const suffix = Buffer.from("</body></html>", "utf8");
  const exactFile = path.join(site, "l01-exact-16m.html");
  const overFile = path.join(site, "l01-over-16m.html");
  try {
    const padExact = Buffer.alloc(MAX_HTML - prefix.length - suffix.length, 0x61);
    fs.writeFileSync(exactFile, Buffer.concat([prefix, padExact, suffix]));
    fs.writeFileSync(overFile, Buffer.concat([prefix, padExact, Buffer.from("x"), suffix]));
    assert.equal(fs.statSync(exactFile).size, MAX_HTML);
    assert.equal(fs.statSync(overFile).size, MAX_HTML + 1);

    const gExact = await api({ path: exactFile, external: true });
    const hExact = await reqRaw("HEAD", gExact.url, { "sec-fetch-mode": "navigate" });
    const rExact = await reqRaw("GET", gExact.url, { "sec-fetch-mode": "navigate" });
    assert.equal(hExact.status, 200, "恰好 16 MiB HEAD 应返回 200");
    assert.equal(rExact.status, 200, "恰好 16 MiB GET 应返回 200");
    assert.equal(Number(hExact.headers["content-length"]), rExact.buf.length, "16 MiB HEAD 与 GET 注入后长度一致");

    const gOver = await api({ path: overFile, external: true });
    const hOver = await reqRaw("HEAD", gOver.url, { "sec-fetch-mode": "navigate" });
    const rOver = await reqRaw("GET", gOver.url, { "sec-fetch-mode": "navigate" });
    assert.equal(hOver.status, 413, "16 MiB+1 HEAD 应返回 413");
    assert.equal(rOver.status, 413, "16 MiB+1 GET 应返回 413");
  } finally {
    fs.rmSync(exactFile, { force: true });
    fs.rmSync(overFile, { force: true });
  }
});

// ── Cat 6c (M02): 三段式上级子页外开交接（sub/a.html -> /parent.html -> 外部打开 200 且不放宽上级边界） ──
test("M02: 子目录页跳上级页后用系统浏览器打开：currentPath 精确绑定上级页且不放宽一般外开向上边界", async () => {
  const api = (b) => fetch(`http://127.0.0.1:${gw.address().port}/api/preview`, {
    method: "POST", body: JSON.stringify(b),
  }).then((r) => r.json());
  const subDir = path.join(site, "m02-sub");
  fs.mkdirSync(subDir, { recursive: true });
  const subPage = path.join(subDir, "a.html");
  const parentPage = path.join(site, "parent.html");
  const outerPage = path.join(CFG.workspace, "m02-outer-forbidden.html");
  fs.writeFileSync(subPage, '<!doctype html><html><head></head><body><a href="/parent.html">go parent</a></body></html>');
  fs.writeFileSync(parentPage, '<!doctype html><html><head><title>Parent</title></head><body><script src="/assets/app.js"></script><p>PARENT_OK</p></body></html>');
  fs.writeFileSync(outerPage, "<!doctype html><html><body>FORBIDDEN_OUTER</body></html>");

  try {
    // 1) 内置预览授权 sub/a.html（带联网），通过反代整页导航向上读取 /parent.html 成功且强制离线 CSP
    const inApp = await api({ path: subPage, net: true });
    const inBase = inApp.url.replace(/a\.html$/, "");
    const upParent = await new Promise((ok, no) => http.get(inBase + "parent.html", {
      headers: { "X-CC-Preview-Up": "1", "sec-fetch-mode": "navigate" },
    }, (res) => { res.resume(); ok({ status: res.statusCode, csp: res.headers["content-security-policy"] || "" }); }).on("error", no));
    assert.equal(upParent.status, 200);
    assert.match(upParent.csp, /connect-src 'self'/);

    // 2) 外开交接携带 currentPath: "/parent.html"：精确绑定到 site/parent.html，不继承 a.html 的 net:true，且可正常加载同站资源
    const extParent = await api({ path: subPage, net: true, external: true, currentPath: "/parent.html" });
    assert.equal(extParent.external, true);
    assert.equal(extParent.resolvedCurrentPath, true, "M02: 应精确解析并绑定到当前上级页");
    assert.equal(extParent.net, false, "M02: 切到非原点页的外开必须强制离线，绝不继承原页 net:true");
    assert.match(extParent.url, /^http:\/\/127\.0\.0\.1:\d+\/[0-9a-f]{24}\/parent\.html$/);

    const extRes = await new Promise((ok, no) => http.get(extParent.url, { headers: { "sec-fetch-mode": "navigate" } }, (res) => {
      let body = "";
      res.setEncoding("utf8");
      res.on("data", (c) => { body += c; });
      res.on("end", () => ok({ status: res.statusCode, csp: res.headers["content-security-policy"] || "", body }));
    }).on("error", no));
    assert.equal(extRes.status, 200);
    assert.ok(extRes.body.includes("PARENT_OK") && extRes.body.includes("RTCPeerConnection"), "外开上级页应返回正文并注入离线 WebRTC 桩");
    assert.match(extRes.csp, /connect-src 'self'/);
    const extOrigin = new URL(extParent.url).origin;
    const extCap = new URL(extParent.url).pathname.split("/")[1];
    assert.equal((await fetch(`${extOrigin}/${extCap}/assets/app.js`)).status, 200);

    // 3) 安全边界不放宽：currentPath 指向 workspace 外页或敏感 .env 均 fail-closed 拒绝签发，且新凭证同样禁止越界
    const apiStatus = (b) => fetch(`http://127.0.0.1:${gw.address().port}/api/preview`, {
      method: "POST", body: JSON.stringify(b),
    }).then(async (r) => ({ status: r.status, body: await r.json() }));
    const tryOuter = await apiStatus({ path: subPage, external: true, currentPath: "/m02-outer-forbidden.html" });
    assert.equal(tryOuter.status, 404, "越过原授权 bases 的 currentPath 必须 fail-closed 返回 404");
    assert.equal(tryOuter.body.url, undefined);
    assert.equal((await fetch(`${extOrigin}/m02-outer-forbidden.html`, { headers: { Referer: extParent.url } })).status, 404);
    const tryEnv = await apiStatus({ path: subPage, external: true, currentPath: "/.env" });
    assert.equal(tryEnv.status, 403, "敏感文件 .env 经 currentPath 必须 fail-closed 返回 403");
    assert.equal(tryEnv.body.url, undefined);
    assert.equal((await fetch(`${extOrigin}/${extCap}/.env`)).status, 403);
  } finally {
    fs.rmSync(outerPage, { force: true });
    await api({ path: subPage, net: false });
  }
});

// ── Cat 6d (M02-archive): 压缩包解包预览三段式外开交接，且禁止借上级目录越界读取其他压缩包预览缓存 ──
test("M02-archive: ZIP 压缩包预览可正常外开并注入冻结桩，且绝不可爬出当前缓存键目录读取兄弟压缩包缓存", async () => {
  const makeZip = (entries) => {
    const locals = [], central = [];
    let off = 0;
    for (const { name, data } of entries) {
      const nm = Buffer.from(name, "utf8"), body = Buffer.from(data), crc = zlib.crc32(body) >>> 0;
      const lh = Buffer.alloc(30);
      lh.writeUInt32LE(0x04034b50, 0); lh.writeUInt16LE(20, 4); lh.writeUInt16LE(0x0800, 6);
      lh.writeUInt32LE(crc, 14); lh.writeUInt32LE(body.length, 18); lh.writeUInt32LE(body.length, 22); lh.writeUInt16LE(nm.length, 26);
      const l = Buffer.concat([lh, nm, body]);
      const ch = Buffer.alloc(46);
      ch.writeUInt32LE(0x02014b50, 0); ch.writeUInt16LE(20, 4); ch.writeUInt16LE(20, 6); ch.writeUInt16LE(0x0800, 8);
      ch.writeUInt32LE(crc, 16); ch.writeUInt32LE(body.length, 20); ch.writeUInt32LE(body.length, 24);
      ch.writeUInt16LE(nm.length, 28); ch.writeUInt32LE(off, 42);
      central.push(Buffer.concat([ch, nm]));
      locals.push(l);
      off += l.length;
    }
    const cd = Buffer.concat(central), end = Buffer.alloc(22);
    end.writeUInt32LE(0x06054b50, 0); end.writeUInt16LE(entries.length, 8); end.writeUInt16LE(entries.length, 10);
    end.writeUInt32LE(cd.length, 12); end.writeUInt32LE(off, 16);
    return Buffer.concat([...locals, cd, end]);
  };
  const zipPath = path.join(site, "bundle.zip");
  const siblingArcDir = path.join(CFG.workspace, ".cache", "archive-preview", "other-archive-key");
  fs.writeFileSync(zipPath, makeZip([
    { name: "docs/report.html", data: "<!doctype html><html><head><title>Zip</title></head><body>ARC_PREVIEW_OK</body></html>" },
  ]));
  fs.mkdirSync(siblingArcDir, { recursive: true });
  fs.writeFileSync(path.join(siblingArcDir, "secret.html"), "<html><body>OTHER_ARCHIVE_SECRET</body></html>");
  const apiStatus = (b) => fetch(`http://127.0.0.1:${gw.address().port}/api/preview`, {
    method: "POST", body: JSON.stringify(b),
  }).then(async (r) => ({ status: r.status, body: await r.json() }));
  try {
    const extracted = await previewEntry(zipPath, "docs/report.html");
    assert.ok(extracted.path && fs.existsSync(extracted.path), "压缩包条目应解出至 archive-preview 缓存");

    // 1) 内置预览与外开预览均可 200 打开且外开强制注入冻结桩
    const inApp = await apiStatus({ path: extracted.path });
    assert.equal(inApp.status, 200, JSON.stringify(inApp.body));
    const ext = await apiStatus({ path: extracted.path, external: true, currentPath: "/report.html" });
    assert.equal(ext.status, 200, JSON.stringify(ext.body));
    assert.equal(ext.body.resolvedCurrentPath, true);
    const extRes = await new Promise((ok, no) => http.get(ext.body.url, { headers: { "sec-fetch-mode": "navigate" } }, (res) => {
      let body = ""; res.setEncoding("utf8");
      res.on("data", (c) => { body += c; });
      res.on("end", () => ok({ status: res.statusCode, body }));
    }).on("error", no));
    assert.equal(extRes.status, 200);
    assert.ok(extRes.body.includes("ARC_PREVIEW_OK") && extRes.body.includes("RTCPeerConnection"));

    // 2) 安全隔离：不得通过 currentPath / X-CC-Preview-Up / Referer 爬入 .cache/archive-preview 读取兄弟压缩包缓存
    const tryEscape = await apiStatus({ path: extracted.path, external: true, currentPath: "/other-archive-key/secret.html" });
    assert.equal(tryEscape.status, 404, "压缩包预览不得经 currentPath 爬出当前缓存键读取其他压缩包缓存");
    const inOrigin = new URL(inApp.body.url).origin;
    const inCap = new URL(inApp.body.url).pathname.split("/")[1];
    const tryUp = await fetch(`${inOrigin}/${inCap}/other-archive-key/secret.html`, { headers: { "X-CC-Preview-Up": "1" } });
    assert.equal(tryUp.status, 404, "内置预览代理上查亦不得越过 archive-preview 边界");
    const tryRef = await fetch(`${inOrigin}/other-archive-key/secret.html`, { headers: { Referer: inApp.body.url } });
    assert.equal(tryRef.status, 404, "Referer 站点绝对路径亦不得读取其他压缩包缓存");
  } finally {
    fs.rmSync(zipPath, { force: true });
    fs.rmSync(siblingArcDir, { recursive: true, force: true });
  }
});
