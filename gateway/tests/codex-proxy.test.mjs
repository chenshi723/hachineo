import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import zlib from "node:zlib";
import { after, test } from "node:test";

// 支持直接 `node --test` 与 `node scripts/test.mjs` 两种入口运行，避免触碰真实用户目录
const tmpBase = process.env.CCAPP_TMP || process.env.TMPDIR || os.tmpdir();
fs.mkdirSync(tmpBase, { recursive: true });
const tmpRoot = fs.mkdtempSync(path.join(tmpBase, "codex-proxy-test-"));
if (process.env.CCAPP_TEST !== "1") {
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = tmpRoot;
  process.env.CCAPP_WORKSPACE = path.join(tmpRoot, "ws");
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}

const util = await import("../gw/provider-util.mjs");
const codec = await import("../gw/codex-proxy-codec.mjs");
const transport = await import("../gw/codex-proxy-transport.mjs");
const proxy = await import("../gw/codex-proxy.mjs");

after(async () => {
  await proxy.closeCodexIngress();
  try { fs.rmSync(tmpRoot, { recursive: true, force: true }); } catch { /* 清理临时目录失败可忽略 */ }
});

// ── 纯 Node 零外部工具 X.509 测试证书生成器 ──────────────────────────
function asnLen(n) {
  if (n < 128) return Buffer.from([n]);
  const b = [];
  let x = n;
  while (x > 0) { b.unshift(x & 255); x >>= 8; }
  return Buffer.from([0x80 | b.length, ...b]);
}
const tlv = (tag, buf) => Buffer.concat([Buffer.from([tag]), asnLen(buf.length), buf]);
const oid = (bytes) => tlv(0x06, Buffer.from(bytes));
function utcTime(d) {
  const p = (n) => String(n).padStart(2, "0");
  const s = `${String(d.getUTCFullYear() % 100).padStart(2, "0")}${p(d.getUTCMonth() + 1)}${p(d.getUTCDate())}${p(d.getUTCHours())}${p(d.getUTCMinutes())}${p(d.getUTCSeconds())}Z`;
  return tlv(0x17, Buffer.from(s, "ascii"));
}
function makeTestX509({ cn = "TestCA", isCa = true, notBefore = new Date(Date.now() - 86400e3), notAfter = new Date(Date.now() + 86400e3 * 365) } = {}) {
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ed25519");
  const spki = publicKey.export({ type: "spki", format: "der" });
  const alg = tlv(0x30, oid([0x2b, 0x65, 0x70]));
  const name = tlv(0x30, tlv(0x31, tlv(0x30, Buffer.concat([oid([0x55, 0x04, 0x03]), tlv(0x0c, Buffer.from(cn, "utf8"))]))));
  const serial = tlv(0x02, Buffer.concat([Buffer.from([0x01]), crypto.randomBytes(8)]));
  const validity = tlv(0x30, Buffer.concat([utcTime(notBefore), utcTime(notAfter)]));
  const bcVal = isCa ? tlv(0x30, tlv(0x01, Buffer.from([0xff]))) : tlv(0x30, Buffer.alloc(0));
  const bcExt = tlv(0x30, Buffer.concat([oid([0x55, 0x1d, 0x13]), tlv(0x01, Buffer.from([0xff])), tlv(0x04, bcVal)]));
  const tbs = tlv(0x30, Buffer.concat([tlv(0xa0, tlv(0x02, Buffer.from([2]))), serial, alg, name, validity, name, spki, tlv(0xa3, tlv(0x30, bcExt))]));
  const sig = crypto.sign(null, tbs, privateKey);
  const der = tlv(0x30, Buffer.concat([tbs, alg, tlv(0x03, Buffer.concat([Buffer.from([0]), sig]))]));
  return new crypto.X509Certificate(der);
}

async function startServer(handler) {
  const srv = http.createServer(handler);
  await new Promise((r) => srv.listen(0, "127.0.0.1", r));
  const { port } = srv.address();
  return {
    port,
    baseUrl: `http://127.0.0.1:${port}/v1`,
    close: () => new Promise((r) => {
      try { srv.closeAllConnections?.(); } catch { /* 清理测试服务端连接可忽略 */ }
      srv.close(() => r());
    }),
  };
}

function httpReq(urlStr, { method = "POST", headers = {}, body = null } = {}) {
  const u = new URL(urlStr);
  return new Promise((resolve, reject) => {
    const req = http.request({
      hostname: u.hostname, port: u.port, path: u.pathname + u.search, method, headers, agent: false,
    }, (res) => {
      const chunks = [];
      res.on("data", (c) => chunks.push(c));
      res.on("end", () => resolve({ status: res.statusCode, headers: res.headers, text: Buffer.concat(chunks).toString("utf8") }));
      res.on("error", reject);
    });
    req.on("error", reject);
    if (body != null) req.write(body);
    req.end();
  });
}

function parseSse(text) {
  const events = [];
  for (const rawFrame of text.split(/\r?\n\r?\n/)) {
    const frame = rawFrame.trim();
    if (!frame) continue;
    let event = "";
    const dataLines = [];
    for (const line of frame.split(/\r?\n/)) {
      if (line.startsWith("event:")) event = line.slice(6).trim();
      else if (line.startsWith("data:")) dataLines.push(line.slice(5).trim());
    }
    const data = dataLines.length ? JSON.parse(dataLines.join("\n")) : null;
    events.push({ event, data });
  }
  return events;
}

// ── 1. URL、并发与脱敏基础契约 ───────────────────────────────────────
test("provider-util: URL helpers, concurrency bounds, and non-ReDoS redaction", () => {
  assert.equal(util.normalizeBase("https://api.example.com"), "https://api.example.com/v1");
  assert.equal(util.normalizeBase("https://api.example.com/custom/?a=1#b"), "https://api.example.com/custom");
  assert.throws(() => util.normalizeBase("ftp://example.com"));
  assert.throws(() => util.normalizeBase("https://user:pass@example.com"));
  assert.equal(util.chatUrl("https://api.example.com"), "https://api.example.com/v1/chat/completions");
  assert.equal(util.chatUrl("https://api.example.com/v1/responses"), "https://api.example.com/v1/chat/completions");
  assert.equal(util.responsesUrl("https://api.example.com"), "https://api.example.com/v1/responses");
  assert.equal(util.responsesUrl("https://api.example.com/v1/chat/completions"), "https://api.example.com/v1/responses");
  assert.equal(util.modelsUrlOf("https://api.example.com/v1/responses"), "https://api.example.com/v1/models");

  assert.equal(util.parseMaxConcurrency(1), 1);
  assert.equal(util.parseMaxConcurrency("16"), 16);
  assert.equal(util.parseMaxConcurrency(0), null);
  assert.equal(util.parseMaxConcurrency(17), null);
  assert.equal(util.normalizeMaxConcurrency("bad"), util.DEFAULT_OPENAI_MAX_CONCURRENCY);
  assert.ok(util.OPENAI_MODEL_RE.test("gpt-5.5"));
  assert.equal(util.OPENAI_MODEL_RE.test("http://evil.com/m"), false);

  const sample = "Authorization: Bearer tok_secret_1234567890 key=sk-proj-AbCdEfGhIjKlMnOpQrStUvWxYz123456 url=https://alice:hunter2@proxy.local";
  const red = util.redactKey(sample, "tok_secret_1234567890");
  assert.equal(red.includes("tok_secret_1234567890"), false);
  assert.equal(red.includes("sk-proj-AbCdEf"), false);
  assert.equal(red.includes("alice:hunter2"), false);
});

// ── 2. 全量 RFC/IANA SSRF BlockList 与绕过向量拦截 ────────────────────
test("provider-util: full RFC/IANA IPv4/IPv6/mapped/NAT64/6to4/obfuscated SSRF blocking", () => {
  const bl = util.createSsrfBlockList();
  const mustBlock = [
    // IPv4 RFC/IANA 全段
    "0.0.0.0", "0.255.255.255", "10.0.0.1", "100.64.0.1", "100.127.255.254",
    "127.0.0.1", "127.12.34.56", "169.254.169.254", "172.16.0.1", "172.31.255.254",
    "192.0.0.1", "192.0.2.1", "192.88.99.1", "192.168.1.1", "198.18.0.1", "198.19.255.254",
    "198.51.100.1", "203.0.113.1", "224.0.0.1", "240.0.0.1", "255.255.255.255",
    // IPv4 八进制 / 十六进制 / 整型 / 简写绕过
    "0177.0.0.1", "0x7f.0.0.1", "0x7f000001", "2130706433", "2852039166", "127.1", "10.1", "169.254.43518", "0", "0178.0.0.1",
    // IPv6 全段 + IPv4-mapped + NAT64 + Teredo + 6to4 + Zone ID
    "::", "::1", "[::1]", "::1%lo0", "::ffff:127.0.0.1", "::ffff:7f00:1", "::ffff:169.254.169.254", "::ffff:a9fe:a9fe",
    "64:ff9b::127.0.0.1", "64:ff9b::169.254.169.254", "64:ff9b:1::10.0.0.1",
    "100::1", "2001::1", "2001:2::1", "2001:db8::1", "2002:7f00:0001::1", "2002:a9fe:a9fe::1",
    "fc00::1", "fd12:3456::1", "fe80::1", "fe80::1%eth0", "[fe80::1%wlan0]", "fec0::1", "ff02::1",
    // 空/畸形输入 fail-closed
    "", "not-an-ip", "999.999.999.999",
  ];
  for (const ip of mustBlock) {
    assert.equal(util.isBlockedIp(ip), true, `Expected blocked: ${ip}`);
  }
  assert.equal(bl.check("169.254.169.254", "ipv4"), true);
  assert.equal(bl.check("::ffff:127.0.0.1", "ipv6"), true);
  assert.equal(bl.check("64:ff9b::10.0.0.1", "ipv6"), true);
  assert.equal(bl.check("2002:7f00:1::1", "ipv6"), true);

  const mustAllow = ["1.1.1.1", "8.8.8.8", "104.18.7.192", "172.32.0.1", "100.128.0.1", "2606:4700:4700::1111", "2001:4860:4860::8888"];
  for (const ip of mustAllow) {
    assert.equal(util.isBlockedIp(ip), false, `Expected allowed: ${ip}`);
  }

  // allowLoopback 仅放行回环，仍封锁云元数据/私网
  assert.equal(util.isBlockedIp("127.0.0.1", { allowLoopback: true }), false);
  assert.equal(util.isBlockedIp("::1", { allowLoopback: true }), false);
  assert.equal(util.isBlockedIp("::ffff:127.0.0.1", { allowLoopback: true }), false);
  assert.equal(util.isBlockedIp("169.254.169.254", { allowLoopback: true }), true);
  assert.equal(util.isBlockedIp("::ffff:169.254.169.254", { allowLoopback: true }), true);
  assert.equal(util.isBlockedIp("10.0.0.1", { allowLoopback: true }), true);
});

// ── 3. DNS Pinning 与防 DNS Rebinding ─────────────────────────────────
test("provider-util: resolveAndPinHost rejects mixed private DNS and pins IP against rebinding", async () => {
  // 混合记录（公网 + 内网）必须整体拒绝
  await assert.rejects(
    () => util.resolveAndPinHost("dual.example.test", {
      lookupFn: async () => [{ address: "93.184.216.34", family: 4 }, { address: "169.254.169.254", family: 4 }],
    }),
    (err) => err.code === "ERR_SSRF_BLOCKED",
  );

  // 模拟 DNS Rebinding：第 1 次返回公网 IP，第 2 次返回 127.0.0.1；pinned.lookup 绝不二次查询
  let calls = 0;
  const rebindingLookup = async () => {
    calls++;
    return calls === 1
      ? [{ address: "93.184.216.34", family: 4 }]
      : [{ address: "127.0.0.1", family: 4 }];
  };
  const pinned = await util.resolveAndPinHost("rebind.example.test", { lookupFn: rebindingLookup });
  assert.equal(calls, 1);
  assert.equal(pinned.address, "93.184.216.34");

  const singleRes = await new Promise((resolve, reject) => {
    pinned.lookup("rebind.example.test", {}, (e, addr, fam) => (e ? reject(e) : resolve({ addr, fam })));
  });
  assert.deepEqual(singleRes, { addr: "93.184.216.34", fam: 4 });

  const allRes = await new Promise((resolve, reject) => {
    pinned.lookup("rebind.example.test", { all: true }, (e, list) => (e ? reject(e) : resolve(list)));
  });
  assert.deepEqual(allRes, [{ address: "93.184.216.34", family: 4 }]);
  assert.equal(calls, 1);

  // 跨主机名调用 pinned.lookup 必须拒绝
  await assert.rejects(
    () => new Promise((resolve, reject) => pinned.lookup("evil.example.test", {}, (e) => (e ? reject(e) : resolve()))),
    (err) => err.code === "ERR_SSRF_BLOCKED",
  );
});

// ── 4. SHA-256 恒定时间鉴权 & Conscrypt APEX CA 互斥加载 ──────────────
test("provider-util: sha256TimingSafeEqual & Conscrypt APEX CA mutual exclusion", () => {
  assert.equal(util.sha256TimingSafeEqual("secret-token-value", "secret-token-value"), true);
  assert.equal(util.sha256TimingSafeEqual("short", "much-longer-secret-value"), false);
  assert.equal(util.sha256TimingSafeEqual(Buffer.from("abc"), "abc"), true);
  assert.equal(util.sha256TimingSafeEqual("", "x"), false);

  const caRoot = fs.mkdtempSync(path.join(tmpRoot, "ca-test-"));
  const apexDir = path.join(caRoot, "apex");
  const sysDir = path.join(caRoot, "system");
  fs.mkdirSync(apexDir, { recursive: true });
  fs.mkdirSync(sysDir, { recursive: true });

  const apexCa = makeTestX509({ cn: "ApexRootCA", isCa: true });
  const sysCa = makeTestX509({ cn: "SystemOldRevokedCA", isCa: true });
  const leafCert = makeTestX509({ cn: "NotACaLeaf", isCa: false });
  const expiredCa = makeTestX509({
    cn: "ExpiredCA", isCa: true,
    notBefore: new Date(Date.now() - 86400e3 * 400),
    notAfter: new Date(Date.now() - 86400e3),
  });

  // apex 放有效 CA + 重复副本（应去重）+ 非 CA 叶子（应剔除）+ 过期 CA（应剔除）+ 软链（应剔除）+ 异常文件名（应忽略）
  fs.writeFileSync(path.join(apexDir, "11111111.0"), apexCa.toString());
  fs.writeFileSync(path.join(apexDir, "22222222.0"), apexCa.toString()); // 同指纹重复
  fs.writeFileSync(path.join(apexDir, "33333333.0"), leafCert.toString());
  fs.writeFileSync(path.join(apexDir, "44444444.0"), expiredCa.toString());
  fs.writeFileSync(path.join(apexDir, "ignored.pem"), sysCa.toString());
  fs.symlinkSync(path.join(apexDir, "11111111.0"), path.join(apexDir, "55555555.0"));
  fs.writeFileSync(path.join(sysDir, "aaaaaaaa.0"), sysCa.toString());

  // 1) APEX 存在且非空：严格仅返回 APEX，绝不合并 systemDir
  const casApex = util.loadAndroidTrustedCas({ apexDir, systemDir: sysDir });
  assert.equal(casApex.source, "apex");
  assert.equal(casApex.length, 1);
  assert.equal(new crypto.X509Certificate(casApex[0]).fingerprint256, apexCa.fingerprint256);

  // 2) APEX 不存在或为空目录：回退 systemDir
  const emptyApex = path.join(caRoot, "empty-apex");
  fs.mkdirSync(emptyApex, { recursive: true });
  const casFallback = util.loadAndroidTrustedCas({ apexDir: emptyApex, systemDir: sysDir });
  assert.equal(casFallback.source, "system");
  assert.equal(casFallback.length, 1);
  assert.equal(new crypto.X509Certificate(casFallback[0]).fingerprint256, sysCa.fingerprint256);

  const casMissing = util.loadAndroidTrustedCas({ apexDir: path.join(caRoot, "missing"), systemDir: sysDir });
  assert.equal(casMissing.source, "system");
  assert.equal(casMissing.length, 1);
});

// ── 5. Proxy 鉴权（Bearer/Basic/401/403）与出站 SSRF 硬拦截 ────────────
test("codex-proxy: auth (Bearer/Basic/401/403) and default SSRF blocking", async () => {
  let upstreamHits = 0;
  const upstream = await startServer((req, res) => {
    upstreamHits++;
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({ id: "cmpl", choices: [{ index: 0, message: { role: "assistant", content: "hi" }, finish_reason: "stop" }] }));
  });
  const strictProxy = await proxy.createCodexProxyServer({ baseUrl: upstream.baseUrl, apiKey: "sk-upstream-secret-12345678", model: "gpt-5.5" });
  const localProxy = await proxy.createCodexProxyServer({ baseUrl: upstream.baseUrl, apiKey: "sk-upstream-secret-12345678", model: "gpt-5.5", allowLoopback: true });
  try {
    // 缺 Authorization / 错 token / 长度不等 token -> 401
    const rNoAuth = await httpReq(`${localProxy.baseUrl}/responses`, { body: "{}" });
    assert.equal(rNoAuth.status, 401);
    assert.ok(String(rNoAuth.headers["www-authenticate"] || "").includes("Basic"));

    const rBadBearer = await httpReq(`${localProxy.baseUrl}/responses`, { headers: { authorization: "Bearer wrong" }, body: "{}" });
    assert.equal(rBadBearer.status, 401);

    const rBadBasic = await httpReq(`${localProxy.baseUrl}/responses`, {
      headers: { authorization: `Basic ${Buffer.from("codex:wrong-pass").toString("base64")}` },
      body: "{}",
    });
    assert.equal(rBadBasic.status, 401);

    // 带浏览器 Origin -> 403
    const rOrigin = await httpReq(`${localProxy.baseUrl}/responses`, {
      headers: { authorization: localProxy.authHeader, origin: "https://evil.example" },
      body: "{}",
    });
    assert.equal(rOrigin.status, 403);

    // 生产默认 allowLoopback: false 拦截 127.0.0.1 上游 -> 403 且绝不触达上游
    const rSsrf = await httpReq(`${strictProxy.baseUrl}/responses`, {
      headers: { authorization: strictProxy.authHeader, "content-type": "application/json" },
      body: JSON.stringify({ model: "gpt-5.5", stream: false, input: "ping" }),
    });
    assert.equal(rSsrf.status, 403);
    assert.equal(JSON.parse(rSsrf.text).error.code, "ssrf_blocked");
    assert.equal(upstreamHits, 0);

    // Basic Auth 与 Bearer Auth 均通过
    const rBasic = await httpReq(`${localProxy.baseUrl}/responses`, {
      headers: { authorization: `Basic ${localProxy.basicAuth}`, "content-type": "application/json" },
      body: JSON.stringify({ model: "gpt-5.5", stream: false, input: "hello" }),
    });
    assert.equal(rBasic.status, 200);
    assert.equal(JSON.parse(rBasic.text).output[0].content[0].text, "hi");

    const rBearer = await httpReq(`${localProxy.baseUrl}/models`, {
      method: "GET",
      headers: { authorization: localProxy.authHeader },
    });
    assert.equal(rBearer.status, 200);
    assert.equal(JSON.parse(rBearer.text).data[0].id, "gpt-5.5");
  } finally {
    await strictProxy.close();
    await localProxy.close();
    await upstream.close();
  }
});

// ── 6. Responses↔Chat 5 大边界契约（含 apply_patch、交错多工具、图片、429、断流、zstd）──
test("codex-proxy: Responses<->Chat streaming, interleaved tools, apply_patch custom tool, image & zstd", async () => {
  let lastReq = null;
  let scenario = "case3";

  const upstream = await startServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    lastReq = { url: req.url, headers: req.headers, body: JSON.parse(Buffer.concat(chunks).toString("utf8")) };

    if (scenario === "case1_pure_tool") {
      res.writeHead(200, { "content-type": "text/event-stream" });
      res.write(`data: ${JSON.stringify({ choices: [{ index: 0, delta: { content: "" } }] })}\n\n`);
      res.write(`data: ${JSON.stringify({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, id: "call_ls_1", type: "function", function: { name: "exec_command", arguments: '{"cmd":' } }] } }] })}\n\n`);
      res.write(`data: ${JSON.stringify({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, function: { arguments: '"ls"}' } }] }, finish_reason: "tool_calls" }] })}\n\n`);
      res.write("data: [DONE]\n\n");
      res.end();
      return;
    }

    if (scenario === "case2_interleaved") {
      res.writeHead(200, { "content-type": "text/event-stream" });
      res.write(`data: ${JSON.stringify({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, id: "c0", function: { name: "exec_command", arguments: '{"a":' } }] } }] })}\n\n`);
      res.write(`data: ${JSON.stringify({ choices: [{ index: 0, delta: { tool_calls: [{ index: 1, id: "c1", function: { name: "read_file", arguments: '{"p":' } }] } }] })}\n\n`);
      res.write(`data: ${JSON.stringify({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, function: { arguments: "1}" } }] } }] })}\n\n`);
      res.write(`data: ${JSON.stringify({ choices: [{ index: 0, delta: { tool_calls: [{ index: 1, function: { arguments: '"/x"}' } }] }, finish_reason: "tool_calls" }] })}\n\n`);
      res.write("data: [DONE]\n\n");
      res.end();
      return;
    }

    if (scenario === "case3") {
      res.writeHead(200, { "content-type": "text/event-stream" });
      res.write(`data: ${JSON.stringify({ choices: [{ index: 0, delta: { reasoning_content: "Need to patch " } }] })}\n\n`);
      res.write(`data: ${JSON.stringify({ choices: [{ index: 0, delta: { reasoning_content: "main.rs" } }] })}\n\n`);
      const patchJson = JSON.stringify({ input: "*** Begin Patch\n*** Update File: main.rs\n*** End Patch\n" });
      res.write(`data: ${JSON.stringify({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, id: "call_patch_1", type: "function", function: { name: "apply_patch", arguments: patchJson.slice(0, 20) } }] } }] })}\n\n`);
      res.write(`data: ${JSON.stringify({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, function: { arguments: patchJson.slice(20) } }] }, finish_reason: "tool_calls" }] })}\n\n`);
      res.write(`data: ${JSON.stringify({ choices: [], usage: { prompt_tokens: 1200, prompt_tokens_details: { cached_tokens: 800 }, completion_tokens: 95, completion_tokens_details: { reasoning_tokens: 40 }, total_tokens: 1295 } })}\n\n`);
      res.write("data: [DONE]\n\n");
      res.end();
      return;
    }

    if (scenario === "case4_429") {
      res.writeHead(429, { "content-type": "application/json", "retry-after": "3" });
      res.end(JSON.stringify({ error: { message: "Rate limit hit with Bearer sk-upstream-secret-99999999" } }));
      return;
    }

    if (scenario === "case4_disconnect") {
      res.writeHead(200, { "content-type": "text/event-stream" });
      res.flushHeaders?.();
      res.write(`data: ${JSON.stringify({ choices: [{ index: 0, delta: { content: "partial..." } }] })}\n\n`, () => {
        setTimeout(() => { if (!res.destroyed) res.destroy(); }, 15);
      });
      return;
    }
  });

  const p = await proxy.createCodexProxyServer({
    baseUrl: upstream.baseUrl,
    apiKey: "sk-upstream-secret-99999999",
    model: "gpt-5.5",
    allowLoopback: true,
  });

  try {
    // Case 3 + Case 5 (image detail: original -> auto) + Codex 头剥离 + zstd 请求解压
    scenario = "case3";
    const reqPayload = {
      model: "gpt-5.5",
      instructions: "Be concise.",
      stream: true,
      store: false,
      service_tier: "priority",
      include: ["reasoning.encrypted_content"],
      input: [
        { type: "message", role: "developer", content: [{ type: "input_text", text: "Dev rule" }], phase: "commentary" },
        { type: "message", role: "user", content: [
          { type: "input_text", text: "描述这张报错截图" },
          { type: "input_image", image_url: "data:image/png;base64,iVBORw0KGgo=", detail: "original" },
        ] },
        { type: "local_shell_call", call_id: "sh_old", command: ["pwd"] },
        { type: "context_compaction" },
      ],
      tools: [
        { type: "custom", name: "apply_patch", description: "Apply patch", format: { type: "grammar", syntax: "lark", definition: "start: ..." } },
        { type: "web_search" },
      ],
      tool_choice: "auto",
      reasoning: { effort: "high", summary: "auto" },
    };
    const zstdBody = zlib.zstdCompressSync(Buffer.from(JSON.stringify(reqPayload), "utf8"));
    const res3 = await httpReq(`${p.baseUrl}/responses`, {
      headers: {
        authorization: p.authHeader,
        "content-type": "application/json",
        "content-encoding": "zstd",
        "x-codex-turn-state": "secret-state",
        "x-oai-attestation-token": "att-123",
        "openai-beta": "responses=v1",
      },
      body: zstdBody,
    });
    assert.equal(res3.status, 200);
    // 验证上游请求清洗与映射
    assert.equal(lastReq.url, "/v1/chat/completions");
    assert.equal(lastReq.headers["x-codex-turn-state"], undefined);
    assert.equal(lastReq.headers["x-oai-attestation-token"], undefined);
    assert.equal(lastReq.headers["openai-beta"], undefined);
    assert.equal(lastReq.body.store, undefined);
    assert.equal(lastReq.body.service_tier, undefined);
    assert.equal(lastReq.body.include, undefined);
    assert.equal(lastReq.body.reasoning_effort, "high");
    assert.deepEqual(lastReq.body.stream_options, { include_usage: true });
    assert.equal(lastReq.body.messages[0].role, "system");
    assert.ok(lastReq.body.messages[0].content.includes("Be concise."));
    assert.ok(lastReq.body.messages[0].content.includes("Dev rule")); // leading system + developer merged
    assert.deepEqual(lastReq.body.messages[1].content[1], {
      type: "image_url",
      image_url: { url: "data:image/png;base64,iVBORw0KGgo=", detail: "auto" },
    });
    assert.equal(lastReq.body.tools.length, 1);
    assert.equal(lastReq.body.tools[0].type, "function");
    assert.equal(lastReq.body.tools[0].function.name, "apply_patch");

    // 验证下游 Responses SSE 事件序列与 apply_patch custom_tool_call 精准还原
    const evs3 = parseSse(res3.text);
    const types3 = evs3.map((e) => e.event);
    assert.ok(types3.includes("response.created"));
    assert.ok(types3.includes("response.in_progress"));
    assert.ok(types3.includes("response.reasoning_summary_text.delta"));
    assert.ok(types3.includes("response.reasoning_summary_text.done"));
    assert.ok(types3.includes("response.custom_tool_call_input.delta"));
    assert.ok(types3.includes("response.custom_tool_call_input.done"));
    const completed3 = evs3.find((e) => e.event === "response.completed").data.response;
    assert.equal(completed3.output.length, 2);
    assert.equal(completed3.output[0].type, "reasoning");
    assert.equal(completed3.output[0].summary[0].text, "Need to patch main.rs");
    assert.equal(completed3.output[1].type, "custom_tool_call");
    assert.equal(completed3.output[1].name, "apply_patch");
    assert.equal(completed3.output[1].input, "*** Begin Patch\n*** Update File: main.rs\n*** End Patch\n");
    assert.deepEqual(completed3.usage, {
      input_tokens: 1200,
      input_tokens_details: { cached_tokens: 800 },
      output_tokens: 95,
      output_tokens_details: { reasoning_tokens: 40 },
      total_tokens: 1295,
    });

    // Case 1: 空文本纯工具调用不发射 message item
    scenario = "case1_pure_tool";
    const res1 = await httpReq(`${p.baseUrl}/responses`, {
      headers: { authorization: p.authHeader, "content-type": "application/json" },
      body: JSON.stringify({ model: "gpt-5.5", stream: true, input: "list files", tools: [{ type: "function", name: "exec_command", parameters: { type: "object" } }] }),
    });
    const evs1 = parseSse(res1.text);
    assert.equal(evs1.some((e) => e.data?.item?.type === "message"), false);
    const done1 = evs1.find((e) => e.event === "response.completed").data.response;
    assert.equal(done1.output.length, 1);
    assert.equal(done1.output[0].type, "function_call");
    assert.equal(done1.output[0].name, "exec_command");
    assert.equal(done1.output[0].arguments, '{"cmd":"ls"}');

    // Case 2: 多工具交错分片稳定 output_index 顺序闭合
    scenario = "case2_interleaved";
    const res2 = await httpReq(`${p.baseUrl}/responses`, {
      headers: { authorization: p.authHeader, "content-type": "application/json" },
      body: JSON.stringify({ model: "gpt-5.5", stream: true, input: "run both" }),
    });
    const evs2 = parseSse(res2.text);
    const doneItems2 = evs2.filter((e) => e.event === "response.output_item.done");
    assert.equal(doneItems2.length, 2);
    assert.equal(doneItems2[0].data.output_index, 0);
    assert.equal(doneItems2[0].data.item.name, "exec_command");
    assert.equal(doneItems2[0].data.item.arguments, '{"a":1}');
    assert.equal(doneItems2[1].data.output_index, 1);
    assert.equal(doneItems2[1].data.item.name, "read_file");
    assert.equal(doneItems2[1].data.item.arguments, '{"p":"/x"}');

    // Case 4a: 上游 429 透传状态码、Retry-After 与脱敏错误体
    scenario = "case4_429";
    const res429 = await httpReq(`${p.baseUrl}/responses`, {
      headers: { authorization: p.authHeader, "content-type": "application/json" },
      body: JSON.stringify({ model: "gpt-5.5", stream: true, input: "hi" }),
    });
    assert.equal(res429.status, 429);
    assert.equal(res429.headers["retry-after"], "3");
    assert.equal(res429.text.includes("sk-upstream-secret-99999999"), false);

    // Case 4b: 流中途断连立刻发射 response.failed（使用非容量过载码，避免 codex 0.178.0 吞掉真实报错）
    scenario = "case4_disconnect";
    const resDisc = await httpReq(`${p.baseUrl}/responses`, {
      headers: { authorization: p.authHeader, "content-type": "application/json" },
      body: JSON.stringify({ model: "gpt-5.5", stream: true, input: "hi" }),
    });
    const evsDisc = parseSse(resDisc.text);
    const failedEv = evsDisc.find((e) => e.event === "response.failed");
    assert.ok(failedEv);
    assert.equal(failedEv.data.response.error.code, "upstream_stream_error");
    assert.match(failedEv.data.response.error.message, /try again in \d+s/i);
  } finally {
    await p.close();
    await upstream.close();
  }
});

// ── 7. 原生 /v1/responses 直通、Ingress 生命周期与 Wi-Fi↔5G 2s 重置 ───
test("codex-proxy: native responses pass-through, ingress lifecycle & Wi-Fi<->5G 2s pool reset", async () => {
  const upstream = await startServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));

    if (req.url === "/v1/responses") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ id: "resp_native", status: "completed", echo: body.input }));
      return;
    }

    const mode = body.messages?.[0]?.content;
    if (mode === "stalled") {
      res.writeHead(200, { "content-type": "text/event-stream" });
      res.write(`data: ${JSON.stringify({ choices: [{ index: 0, delta: { content: "before-stall" } }] })}\n\n`);
      // 模拟死网卡半开连接：不再发送任何数据
      return;
    }
    if (mode === "healthy") {
      res.writeHead(200, { "content-type": "text/event-stream" });
      res.write(`data: ${JSON.stringify({ choices: [{ index: 0, delta: { content: "part1-" } }] })}\n\n`);
      const t1 = setTimeout(() => {
        if (!res.destroyed) res.write(`data: ${JSON.stringify({ choices: [{ index: 0, delta: { content: "part2" } }] })}\n\n`);
      }, 40);
      const t2 = setTimeout(() => {
        if (!res.destroyed) {
          res.write(`data: ${JSON.stringify({ choices: [{ index: 0, delta: {}, finish_reason: "stop" }] })}\n\n`);
          res.write("data: [DONE]\n\n");
          res.end();
        }
      }, 180);
      res.on("close", () => { clearTimeout(t1); clearTimeout(t2); });
      return;
    }
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({ choices: [{ index: 0, message: { role: "assistant", content: "ok" }, finish_reason: "stop" }] }));
  });

  try {
    // 1) 原生 responses 直通
    const nativeIng = await proxy.ensureCodexIngress({
      id: "native-p", baseUrl: upstream.baseUrl, apiKey: "k1", wireApi: "responses", defaultModel: "gpt-5.5", allowLoopback: true,
    });
    const rNative = await httpReq(`${nativeIng.baseUrl}/responses`, {
      headers: { authorization: nativeIng.authHeader, "content-type": "application/json" },
      body: JSON.stringify({ model: "gpt-5.5", stream: false, input: "direct-pass" }),
    });
    assert.equal(rNative.status, 200);
    assert.equal(JSON.parse(rNative.text).echo, "direct-pass");

    // 2) Chat 模式 Ingress 热更新并发与模型清单
    const chatIng = await proxy.ensureCodexIngress({
      id: "chat-p", baseUrl: upstream.baseUrl, apiKey: "k2", wireApi: "chat", defaultModel: "gpt-5.5", maxConcurrency: 4, allowLoopback: true,
    });
    assert.equal(proxy.codexIngressFor("chat-p"), chatIng);
    assert.deepEqual(proxy.updateCodexConcurrency("chat-p", 8), { updated: true, maxActive: 8 });
    assert.deepEqual(proxy.updateCodexModels("chat-p", ["gpt-5.5", "o3-mini"]), { updated: true, models: ["gpt-5.5", "o3-mini"] });

    // 先跑一笔普通请求建立空闲 keep-alive socket
    const rWarm = await httpReq(`${chatIng.baseUrl}/responses`, {
      headers: { authorization: chatIng.authHeader, "content-type": "application/json" },
      body: JSON.stringify({ model: "gpt-5.5", stream: false, input: "warm" }),
    });
    assert.equal(rWarm.status, 200);

    // 同时发起 1 条健康活跃流 + 1 条静默半开僵死流，再触发 Wi-Fi↔5G 重置（测试用 120ms 窗口）
    const pHealthy = httpReq(`${chatIng.baseUrl}/responses`, {
      headers: { authorization: chatIng.authHeader, "content-type": "application/json" },
      body: JSON.stringify({ model: "gpt-5.5", stream: true, input: "healthy" }),
    });
    const pStalled = httpReq(`${chatIng.baseUrl}/responses`, {
      headers: { authorization: chatIng.authHeader, "content-type": "application/json" },
      body: JSON.stringify({ model: "gpt-5.5", stream: true, input: "stalled" }),
    });

    await new Promise((r) => setTimeout(r, 25));
    const resetRes = proxy.resetCodexProxyPools("wifi_to_5g", { windowMs: 110 });
    assert.ok(resetRes.resetCount >= 2);
    assert.equal(chatIng.stats().poolGen, 2);

    const [resHealthy, resStalled] = await Promise.all([pHealthy, pStalled]);
    const evsHealthy = parseSse(resHealthy.text);
    const doneHealthy = evsHealthy.find((e) => e.event === "response.completed");
    assert.ok(doneHealthy, "Healthy active stream must complete intact across pool reset");
    assert.equal(doneHealthy.data.response.output[0].content[0].text, "part1-part2");

    const evsStalled = parseSse(resStalled.text);
    const failStalled = evsStalled.find((e) => e.event === "response.failed");
    assert.ok(failStalled, "Stalled half-open stream must be aborted within reset window");
    assert.equal(failStalled.data.response.error.code, "upstream_stream_error");

    // 切网后新请求立即走新连接池成功
    const rAfter = await httpReq(`${chatIng.baseUrl}/responses`, {
      headers: { authorization: chatIng.authHeader, "content-type": "application/json" },
      body: JSON.stringify({ model: "gpt-5.5", stream: false, input: "after-reset" }),
    });
    assert.equal(rAfter.status, 200);

    assert.equal(await proxy.closeCodexIngress("chat-p"), 1);
    assert.equal(proxy.codexIngressFor("chat-p"), null);
    assert.equal(await proxy.closeCodexIngress(), 1);
  } finally {
    await proxy.closeCodexIngress();
    await upstream.close();
  }
});

// ── 8. codec 容错测试（custom_tool_call 支持 {"patch":...} 与裸文本）────
test("codex-proxy-codec: apply_patch custom tool unwraps .input, .patch, and raw text", () => {
  for (const args of [
    JSON.stringify({ input: "*** Begin Patch\nA\n*** End Patch" }),
    JSON.stringify({ patch: "*** Begin Patch\nA\n*** End Patch" }),
    "*** Begin Patch\nA\n*** End Patch",
  ]) {
    const out = codec.chatJsonToResponsesJson({
      choices: [{
        index: 0,
        message: { role: "assistant", content: null, tool_calls: [{ id: "c1", type: "function", function: { name: "apply_patch", arguments: args } }] },
        finish_reason: "tool_calls",
      }],
    }, { customToolNames: new Set(["apply_patch"]), model: "gpt-5.5" });
    assert.equal(out.output.length, 1);
    assert.equal(out.output[0].type, "custom_tool_call");
    assert.equal(out.output[0].input, "*** Begin Patch\nA\n*** End Patch");
  }
});

// ── 9. Responses 404/405/501 路由不支持时透明降级 Chat Completions（但绝不吞 model_not_found）──
test("codex-proxy: fallbackToChatOn404 falls back to chat on route 404 and preserves model_not_found 404", async () => {
  const hits = [];
  let mode = "route_404";
  const upstream = await startServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const body = JSON.parse(Buffer.concat(chunks).toString("utf8") || "{}");
    hits.push(req.url);
    if (req.url === "/v1/responses") {
      res.writeHead(404, { "content-type": "application/json" });
      if (mode === "model_404") {
        res.end(JSON.stringify({ error: { code: "model_not_found", message: "The model `bad` does not exist" } }));
      } else {
        res.end(JSON.stringify({ error: { message: "404 page not found" } }));
      }
      return;
    }
    if (req.url === "/v1/chat/completions") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({
        choices: [{ index: 0, message: { role: "assistant", content: `chat-fallback:${body.model}` }, finish_reason: "stop" }],
      }));
      return;
    }
    res.writeHead(404); res.end("nope");
  });

  const p = await proxy.createCodexProxyServer({
    baseUrl: upstream.baseUrl.replace(/\/v1$/, ""),
    apiKey: "sk-fallback-test",
    wireApi: "responses",
    model: "deepseek-flash",
    allowLoopback: true,
    fallbackToChatOn404: true,
  });
  try {
    // 1) model_not_found 必须原样透传 404，不误判为路由不支持
    mode = "model_404";
    const rModel404 = await httpReq(`${p.baseUrl}/responses`, {
      headers: { authorization: p.authHeader, "content-type": "application/json" },
      body: JSON.stringify({ model: "bad", stream: false, input: "hi" }),
    });
    assert.equal(rModel404.status, 404);
    assert.deepEqual(hits, ["/v1/responses"]);

    // 2) 路由 404 自动降级到 /v1/chat/completions，并缓存该 baseUrl 后续直走 Chat
    hits.length = 0;
    mode = "route_404";
    const r1 = await httpReq(`${p.baseUrl}/responses`, {
      headers: { authorization: p.authHeader, "content-type": "application/json" },
      body: JSON.stringify({ model: "deepseek-flash", stream: false, input: "在" }),
    });
    assert.equal(r1.status, 200);
    assert.equal(JSON.parse(r1.text).output[0].content[0].text, "chat-fallback:deepseek-flash");
    assert.deepEqual(hits, ["/v1/responses", "/v1/chat/completions"]);

    hits.length = 0;
    const r2 = await httpReq(`${p.baseUrl}/responses`, {
      headers: { authorization: p.authHeader, "content-type": "application/json" },
      body: JSON.stringify({ model: "deepseek-flash", stream: false, input: "第二句" }),
    });
    assert.equal(r2.status, 200);
    assert.deepEqual(hits, ["/v1/chat/completions"]);
  } finally {
    await p.close();
    await upstream.close();
  }
});

// ── 10. DeepSeek 角色规范化、strict 剥离、effort 映射与内联 <think> 拆分 ──
test("codex-proxy-codec: DeepSeek role normalization, strict strip, effort map & inline <think> parser", () => {
  // 1) 角色规范化 + strict 剥离 + effort 映射
  const req = codec.responsesToChatRequest({
    model: "deepseek-v4",
    instructions: "Top sys",
    reasoning: { effort: "xhigh" },
    tools: [{ type: "function", name: "run", strict: true, parameters: { type: "object" } }],
    input: [
      { role: "developer", content: "Dev lead" },
      { role: "user", content: "hi 1" },
      { role: "user", content: "hi 2" },
      { role: "developer", content: "Mid rule" },
      { role: "assistant", content: "a1" },
      { role: "assistant", content: "a2" },
      { role: "user", content: "run tool" },
      { type: "function_call", call_id: "c_ds1", name: "run", arguments: '{"x":1}' },
      { type: "function_call_output", call_id: "c_ds1", output: "done" },
    ],
  }, {
    lookupReasoningByCallId: (cid) => (cid === "c_ds1" ? "cached thought" : ""),
  });

  // 推理力度默认原样透传（不再静默将 xhigh / max 截断为 high），仅在上游拒收或命中分值负缓存时逐级降级
  assert.equal(req.body.reasoning_effort, "xhigh");
  const cachedDownReq = codec.responsesToChatRequest({
    model: "deepseek-v4",
    reasoning: { effort: "max" },
    input: "hi",
  }, { hasRejectedEffort: (v) => v === "max" || v === "xhigh" });
  assert.equal(cachedDownReq.body.reasoning_effort, "high");
  // Stage 3B [15]: strict 默认在 Chat 投影中保留，仅在 stripToolStrict: true（或上游 400 降级后）才剥离
  assert.equal(req.body.tools[0].function.strict, true);
  const strippedReq = codec.responsesToChatRequest({
    model: "deepseek-v4",
    tools: [{ type: "function", name: "run", strict: true, parameters: { type: "object" } }],
    input: "hi",
  }, { stripToolStrict: true });
  assert.equal(strippedReq.body.tools[0].function.strict, undefined);
  assert.equal(req.body.messages[0].role, "system");
  assert.ok(req.body.messages[0].content.includes("Top sys") && req.body.messages[0].content.includes("Dev lead"));
  // 中途 developer 被折叠进 user，且连续 user 合并，不再出现中途 system 角色
  assert.equal(req.body.messages.slice(1).some((m) => m.role === "system" || m.role === "developer"), false);
  assert.equal(req.body.messages[1].role, "user");
  assert.ok(req.body.messages[1].content.includes("hi 1") && req.body.messages[1].content.includes("hi 2") && req.body.messages[1].content.includes("Mid rule"));
  assert.equal(req.body.messages[2].role, "assistant");
  assert.equal(req.body.messages[2].content, "a1\n\na2");
  // 工具调用 assistant 消息从 call_id 缓存恢复 reasoning_content 且 content 为 ""
  const tcMsg = req.body.messages.find((m) => m.role === "assistant" && Array.isArray(m.tool_calls));
  assert.equal(tcMsg.content, "");
  assert.equal(tcMsg.reasoning_content, "cached thought");

  // 2) deepseek-chat 默认不带 reasoning_effort
  const chatReq = codec.responsesToChatRequest({
    model: "deepseek-chat",
    reasoning: { effort: "medium" },
    input: "hello",
  });
  assert.equal(chatReq.body.reasoning_effort, undefined);

  // 3) 流式分片 <think>...</think> 拆分为 reasoning + message，且去除 </think> 后首换行
  const emitted = [];
  let sawReasoningCb = false;
  const tr = codec.createChatToResponsesTranslator({
    model: "deepseek-flash",
    emit: (ev, data) => emitted.push({ ev, data }),
    onReasoningSeen: () => { sawReasoningCb = true; },
  });
  for (const piece of ["<thi", "nk>step 1 ", "step 2</th", "ink>\n\nFinal answer!"]) {
    tr.onChatChunk({ choices: [{ index: 0, delta: { content: piece } }] });
  }
  tr.onChatChunk({ choices: [{ index: 0, delta: {}, finish_reason: "stop" }] });
  tr.finish();
  assert.equal(sawReasoningCb, true);
  assert.equal(tr.sawReasoning(), true);
  const doneEv = emitted.find((e) => e.ev === "response.completed").data.response;
  assert.equal(doneEv.output.length, 2);
  assert.equal(doneEv.output[0].type, "reasoning");
  assert.equal(doneEv.output[0].summary[0].text, "step 1 step 2");
  assert.equal(doneEv.output[1].type, "message");
  assert.equal(doneEv.output[1].content[0].text, "Final answer!");

  // 4) 非流式 <think>...</think> 同样拆分
  const nonStream = codec.chatJsonToResponsesJson({
    choices: [{ index: 0, message: { role: "assistant", content: "<think>plan</think>\nResult" }, finish_reason: "stop" }],
  }, { model: "ds-v3" });
  assert.equal(nonStream.output.length, 2);
  assert.equal(nonStream.output[0].summary[0].text, "plan");
  assert.equal(nonStream.output[1].content[0].text, "Result");
});

// ── 11. 混合中转按 model 隔离降级缓存、SSE ping 容错、400 多轮参数降级与跨轮 call_id reasoning_content LRU ──
test("codex-proxy: per-model fallback cache, SSE keepalive ping, 400 multi-round fallback & call_id reasoning LRU", async () => {
  const seenReqs = [];
  let chatAttempt = 0;
  const upstream = await startServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const body = JSON.parse(Buffer.concat(chunks).toString("utf8") || "{}");
    seenReqs.push({ url: req.url, body });

    if (req.url === "/v1/responses") {
      if (body.model === "gpt-5.5") {
        res.writeHead(200, { "content-type": "application/json" });
        res.end(JSON.stringify({ id: "resp_gpt", status: "completed", output: [{ type: "message", content: [{ type: "output_text", text: "gpt-ok" }] }] }));
        return;
      }
      // DeepSeek 在混装中转上返回 500 渠道不支持 Responses API
      res.writeHead(500, { "content-type": "application/json" });
      res.end(JSON.stringify({ error: { message: "This model does not support the Responses API" } }));
      return;
    }

    if (req.url === "/v1/chat/completions") {
      // 第一轮：触发多轮 400 降级（中文 reasoning_effort 报错 -> max_tokens 超 8192 -> 成功 + 返回工具调用 + SSE ping）
      if (body.model === "deepseek-v4" && body.reasoning_effort) {
        res.writeHead(400, { "content-type": "application/json" });
        res.end(JSON.stringify({ error: { message: "参数错误：当前模型不支持 reasoning_effort" } }));
        return;
      }
      if (body.model === "deepseek-v4" && body.max_tokens > 8192) {
        res.writeHead(400, { "content-type": "application/json" });
        res.end(JSON.stringify({ error: { message: "Invalid max_tokens: must be <= 8192" } }));
        return;
      }
      chatAttempt++;
      if (chatAttempt === 1) {
        res.writeHead(200, { "content-type": "text/event-stream" });
        res.write("event: ping\ndata: keep-alive\n\n");
        res.write(`data: ${JSON.stringify({ choices: [{ index: 0, delta: { content: "<think>ds reasoning</think>" } }] })}\n\n`);
        res.write("data: ping\n\n");
        res.write(`data: ${JSON.stringify({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, id: "call_lru_1", type: "function", function: { name: "exec_command", arguments: '{"cmd":"pwd"}' } }] } }] })}\n\n`);
        res.write(`data: ${JSON.stringify({ choices: [{ index: 0, delta: {}, finish_reason: "tool_calls" }] })}\n\n`);
        res.write("data: [DONE]\n\n");
        res.end();
        return;
      }
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ choices: [{ index: 0, message: { role: "assistant", content: "turn2-ok" }, finish_reason: "stop" }] }));
      return;
    }
    res.writeHead(404); res.end("not found");
  });

  const p = await proxy.createCodexProxyServer({
    baseUrl: upstream.baseUrl.replace(/\/v1$/, ""),
    apiKey: "sk-ds-mix",
    wireApi: "responses",
    model: "deepseek-v4",
    allowLoopback: true,
    fallbackToChatOn404: true,
  });
  try {
    // 1) DeepSeek 在 /v1/responses 报 500 不支持 -> 透明降级 Chat，并经过 2 轮 400 降级后流式返回（忽略 SSE ping）
    const rDs1 = await httpReq(`${p.baseUrl}/responses`, {
      headers: { authorization: p.authHeader, "content-type": "application/json" },
      body: JSON.stringify({
        model: "deepseek-v4",
        stream: true,
        reasoning: { effort: "high" },
        max_output_tokens: 16384,
        input: "check pwd",
        tools: [{ type: "function", name: "exec_command", strict: true, parameters: { type: "object" } }],
      }),
    });
    assert.equal(rDs1.status, 200);
    const evs1 = parseSse(rDs1.text);
    const comp1 = evs1.find((e) => e.event === "response.completed").data.response;
    assert.equal(comp1.output[0].type, "reasoning");
    assert.equal(comp1.output[0].summary[0].text, "ds reasoning");
    assert.equal(comp1.output[1].type, "function_call");
    assert.equal(comp1.output[1].call_id, "call_lru_1");

    // 2) 同一个中转上的 gpt-5.5 依然直走 /v1/responses，不受 deepseek-v4 降级缓存污染
    seenReqs.length = 0;
    const rGpt = await httpReq(`${p.baseUrl}/responses`, {
      headers: { authorization: p.authHeader, "content-type": "application/json" },
      body: JSON.stringify({ model: "gpt-5.5", stream: false, input: "hi gpt" }),
    });
    assert.equal(rGpt.status, 200);
    assert.equal(seenReqs[0].url, "/v1/responses");

    // 3) DeepSeek 第 2 轮带上 function_call + function_call_output（不含 reasoning item），代理自动从 LRU 还原 reasoning_content
    seenReqs.length = 0;
    const rDs2 = await httpReq(`${p.baseUrl}/responses`, {
      headers: { authorization: p.authHeader, "content-type": "application/json" },
      body: JSON.stringify({
        model: "deepseek-v4",
        stream: false,
        input: [
          { role: "user", content: "check pwd" },
          { type: "function_call", call_id: "call_lru_1", name: "exec_command", arguments: '{"cmd":"pwd"}' },
          { type: "function_call_output", call_id: "call_lru_1", output: "/workspace" },
        ],
      }),
    });
    assert.equal(rDs2.status, 200);
    assert.equal(seenReqs[0].url, "/v1/chat/completions");
    const tcMsg = seenReqs[0].body.messages.find((m) => m.role === "assistant" && Array.isArray(m.tool_calls));
    assert.equal(tcMsg.reasoning_content, "ds reasoning");
  } finally {
    await p.close();
    await upstream.close();
  }
});

// ── 12. Audit 3 P0-2：上游错误码绝不静默改写为 server_is_overloaded ──────
test("codex-proxy-codec: preserves real upstream error code/type instead of rewriting to server_is_overloaded", async () => {
  const { Readable } = await import("node:stream");

  // 1) 流式 parsed.error.code 为 null 且无 type -> upstream_error（保留原 message）
  const evs1 = [];
  const r1 = await codec.translateChatStreamToResponses(
    Readable.from([`data: ${JSON.stringify({ error: { code: null, message: "Insufficient balance" } })}\n\n`]),
    { model: "deepseek-chat", emit: (t, p) => evs1.push({ t, p }) },
  );
  assert.equal(r1.status, "failed");
  assert.equal(r1.error.code, "upstream_error");
  assert.equal(r1.error.message, "Insufficient balance");

  // 2) 流式 parsed.error.code 为 null 但有 type -> 保留 type
  const r2 = await codec.translateChatStreamToResponses(
    Readable.from([`data: ${JSON.stringify({ error: { code: null, type: "invalid_request_error", message: "bad param" } })}\n\n`]),
    { model: "deepseek-chat", emit: () => {} },
  );
  assert.equal(r2.error.code, "invalid_request_error");
  assert.equal(r2.error.type, "invalid_request_error");

  // 3) 上游真返回 overloaded_error / server_is_overloaded 才保留 server_is_overloaded
  const r3 = await codec.translateChatStreamToResponses(
    Readable.from([`data: ${JSON.stringify({ error: { type: "overloaded_error", message: "busy" } })}\n\n`]),
    { model: "deepseek-chat", emit: () => {} },
  );
  assert.equal(r3.error.code, "server_is_overloaded");

  // 4) 非流式单包 JSON parsed.error 与 chatJsonToResponsesJson 同样绝不改写为 server_is_overloaded
  const r4 = await codec.translateChatStreamToResponses(
    Readable.from([JSON.stringify({ error: { code: null, message: "Key expired" } })]),
    { model: "deepseek-chat", emit: () => {} },
  );
  assert.equal(r4.error.code, "upstream_error");
  assert.equal(r4.error.message, "Key expired");

  const r5 = codec.chatJsonToResponsesJson({ error: { code: null, type: "billing_error", message: "Quota exhausted" } }, { model: "ds" });
  assert.equal(r5.status, "failed");
  assert.equal(r5.error.code, "billing_error");
  assert.equal(r5.error.message, "Quota exhausted");

  // 5) 非法 JSON 分片用 upstream_stream_error，不用 server_is_overloaded
  const r6 = await codec.translateChatStreamToResponses(
    Readable.from(["data: {not-valid-json\n\n"]),
    { model: "ds", emit: () => {} },
  );
  assert.equal(r6.error.code, "upstream_stream_error");
});

// ── 13. Audit 3 P1-3：tool 邻接修复、无 index 多 tool_calls、硬化思考解析与多形态 delta ──
test("codex-proxy-codec: repairs tool_calls adjacency, handles missing/repeated tool index, hardened think tags & multimodal reasoning deltas", () => {
  // 1) tool_calls / tool_output 邻接修复：后置中途 developer、补桩缺失输出、孤立 tool 转 user
  const { body } = codec.responsesToChatRequest({
    model: "gpt-5.4",
    input: [
      { role: "user", content: "start" },
      { type: "function_call_output", call_id: "orphan_0", output: "stale result" },
      { type: "function_call", call_id: "c1", name: "read_file", arguments: '{"p":"a"}' },
      { type: "function_call", call_id: "c2", name: "exec_command", arguments: '{"cmd":"ls"}' },
      { role: "developer", content: "Mid permission policy" },
      { type: "function_call_output", call_id: "c1", output: "file-a" },
      { role: "user", content: "cancel rest" },
    ],
  });
  const roles = body.messages.map((m) => m.role);
  assert.deepEqual(roles, ["user", "assistant", "tool", "tool", "user"]);
  assert.ok(body.messages[0].content.includes("stale result"), "孤立 tool 应安全降级为 user 文本");
  assert.equal(body.messages[1].tool_calls.length, 2);
  assert.equal(body.messages[2].tool_call_id, "c1");
  assert.equal(body.messages[2].content, "file-a");
  assert.equal(body.messages[3].tool_call_id, "c2");
  assert.equal(body.messages[3].content, "(interrupted)");
  assert.ok(body.messages[4].content.includes("Mid permission policy") && body.messages[4].content.includes("cancel rest"));

  // 2) 多 tool_calls 无 index 与重复 index:0 不同 id，均独立拆开且续片参数不串位
  const trMulti = codec.createChatToResponsesTranslator({ emit: () => {}, model: "relay-x" });
  trMulti.onChatChunk({ choices: [{ index: 0, delta: { tool_calls: [{ id: "call_a", function: { name: "read_file", arguments: '{"p":' } }] } }] });
  trMulti.onChatChunk({ choices: [{ index: 0, delta: { tool_calls: [{ function: { arguments: '"a.txt"}' } }] } }] });
  trMulti.onChatChunk({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, id: "call_b", function: { name: "exec_command", arguments: '{"cmd":' } }] } }] });
  trMulti.onChatChunk({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, function: { arguments: '"pwd"}' } }] }, finish_reason: "tool_calls" }] });
  const doneMulti = trMulti.finish();
  assert.equal(doneMulti.output.length, 2);
  assert.equal(doneMulti.output[0].call_id, "call_a");
  assert.equal(doneMulti.output[0].arguments, '{"p":"a.txt"}');
  assert.equal(doneMulti.output[1].call_id, "call_b");
  assert.equal(doneMulti.output[1].arguments, '{"cmd":"pwd"}');

  // 3) 硬化 <think>/<thinking>/<thought>：支持前导空白/成对标签、tool_calls 重置未闭合思考、绝不误拆正文与代码块
  const trThink = codec.createChatToResponsesTranslator({ emit: () => {}, model: "relay-x" });
  for (const piece of ["  \n<think", "ing>p1</thin", "king>\n<thought>p2</thought>\n\n```js\nconst t = \"<think>literal</think>\";\n```"]) {
    trThink.onChatChunk({ choices: [{ index: 0, delta: { content: piece } }] });
  }
  const doneThink = trThink.finish();
  assert.deepEqual(doneThink.output.map((x) => x.type), ["reasoning", "reasoning", "message"]);
  assert.equal(doneThink.output[0].summary[0].text, "p1");
  assert.equal(doneThink.output[1].summary[0].text, "p2");
  assert.equal(doneThink.output[2].content[0].text, '```js\nconst t = "<think>literal</think>";\n```');

  const trUnclosed = codec.createChatToResponsesTranslator({ emit: () => {}, model: "relay-x" });
  trUnclosed.onChatChunk({ choices: [{ index: 0, delta: { content: "<think>checking tool" } }] });
  trUnclosed.onChatChunk({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, id: "tc_1", function: { name: "ls", arguments: "{}" } }] } }] });
  trUnclosed.onChatChunk({ choices: [{ index: 0, delta: { content: "Visible after tool" }, finish_reason: "stop" }] });
  const doneUnclosed = trUnclosed.finish();
  assert.deepEqual(doneUnclosed.output.map((x) => x.type), ["reasoning", "function_call", "message"]);
  assert.equal(doneUnclosed.output[0].summary[0].text, "checking tool");
  assert.equal(doneUnclosed.output[2].content[0].text, "Visible after tool");

  // 4) 数组 delta.content 分拣 thinking/reasoning + delta.thinking + OpenRouter reasoning_details（跳过 encrypted 且去重）
  const trDelta = codec.createChatToResponsesTranslator({ emit: () => {}, model: "relay-x" });
  trDelta.onChatChunk({
    choices: [{
      index: 0,
      delta: {
        content: [
          { type: "thinking", thinking: "arr-t1 " },
          { type: "reasoning", text: "arr-t2" },
          { type: "text", text: "Hello " },
        ],
      },
    }],
  });
  trDelta.onChatChunk({ choices: [{ index: 0, delta: { thinking: "str-t3" } }] });
  trDelta.onChatChunk({ choices: [{ index: 0, delta: { thinking: { text: " obj-t4" } } }] });
  trDelta.onChatChunk({
    choices: [{
      index: 0,
      delta: {
        reasoning: "dedup-t5",
        reasoning_details: [{ type: "reasoning.text", text: "dedup-t5" }, { type: "reasoning.encrypted", data: "SECRET" }],
      },
    }],
  });
  trDelta.onChatChunk({
    choices: [{
      index: 0,
      delta: {
        reasoning_details: [{ type: "reasoning.summary", summary: " or-t6" }, { type: "reasoning.encrypted", data: "OPAQUE" }],
        content: "world",
      },
      finish_reason: "stop",
    }],
  });
  const doneDelta = trDelta.finish();
  const rsTexts = doneDelta.output.filter((x) => x.type === "reasoning").map((x) => x.summary[0].text).join("");
  const msgTexts = doneDelta.output.filter((x) => x.type === "message").map((x) => x.content[0].text).join("");
  assert.equal(rsTexts, "arr-t1 arr-t2str-t3 obj-t4dedup-t5 or-t6");
  assert.ok(!rsTexts.includes("SECRET") && !rsTexts.includes("OPAQUE"));
  assert.equal(msgTexts, "Hello world");
});

// ── 14. Audit 3 P1-3 #5/#6 + P2-3/P2-4：短 slug 400 自愈、summary 优先剥离、收窄路由误判与缓存全清 ──
test("codex-proxy: short-slug reasoning_content 400 heal, summary-first strip, narrowed route check & effort cache clear", async () => {
  // 1) 收窄 isResponsesRouteUnsupported：绝不把“不支持图片”误判为 Responses 路由不支持
  assert.equal(transport.isResponsesRouteUnsupported(400, "This model does not support images"), false);
  assert.equal(transport.isResponsesRouteUnsupported(400, "Images are not supported for this model"), false);
  assert.equal(transport.isResponsesRouteUnsupported(400, "当前模型不支持图片"), false);
  assert.equal(transport.isResponsesRouteUnsupported(500, "This model does not support the Responses API"), true);
  assert.equal(transport.isResponsesRouteUnsupported(400, "当前模型不支持 responses 接口"), true);

  // 2) 短 slug ("glm-5") 首次缺少 reasoning_content 吃 400 -> 自动补 "" 重试并记住模型，后续免 400
  codec.clearRememberedModelReasoning();
  const chatBodies = [];
  const respBodies = [];
  let respRejectMode = "summary_only";
  const upstream = await startServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const body = JSON.parse(Buffer.concat(chunks).toString("utf8") || "{}");
    if (req.url === "/v1/chat/completions") {
      chatBodies.push(body);
      const asstTool = body.messages.find((m) => m.role === "assistant" && m.tool_calls?.length);
      if (asstTool && asstTool.reasoning_content === undefined) {
        res.writeHead(400, { "content-type": "application/json" });
        res.end(JSON.stringify({ error: { message: "Missing reasoning_content field in assistant message with tool_calls" } }));
        return;
      }
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ choices: [{ index: 0, message: { role: "assistant", content: "healed-ok" }, finish_reason: "stop" }] }));
      return;
    }
    if (req.url === "/v1/responses") {
      respBodies.push(body);
      if (body.reasoning?.summary !== undefined) {
        res.writeHead(400, { "content-type": "application/json" });
        res.end(JSON.stringify({ error: { message: "Your organization must be verified to generate reasoning summaries." } }));
        return;
      }
      if (respRejectMode === "effort_too" && body.reasoning?.effort !== undefined) {
        res.writeHead(400, { "content-type": "application/json" });
        res.end(JSON.stringify({ error: { message: "Unsupported parameter: reasoning.effort is not supported" } }));
        return;
      }
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ id: "resp_ok", status: "completed", echoReasoning: body.reasoning ?? null }));
      return;
    }
    res.writeHead(404); res.end();
  });

  const pChat = await proxy.createCodexProxyServer({
    providerId: "glm-relay", baseUrl: upstream.baseUrl, apiKey: "sk-glm", wireApi: "chat", model: "glm-5", allowLoopback: true, registerGlobal: false,
  });
  const pResp = await proxy.createCodexProxyServer({
    providerId: "oai-relay", baseUrl: upstream.baseUrl, apiKey: "sk-oai", wireApi: "responses", model: "o3-mini", allowLoopback: true, registerGlobal: false,
  });
  try {
    const toolTurn = {
      model: "glm-5",
      stream: false,
      input: [
        { role: "user", content: "ls" },
        { type: "function_call", call_id: "c_glm", name: "exec_command", arguments: "{}" },
        { type: "function_call_output", call_id: "c_glm", output: "ok" },
      ],
    };
    const rHeal1 = await httpReq(`${pChat.baseUrl}/responses`, {
      headers: { authorization: pChat.authHeader, "content-type": "application/json" },
      body: JSON.stringify(toolTurn),
    });
    assert.equal(rHeal1.status, 200);
    assert.equal(chatBodies.length, 2, "首轮吃 400 后自动补齐 reasoning_content 重试成功");
    assert.equal(chatBodies[0].messages[1].reasoning_content, undefined);
    assert.equal(chatBodies[1].messages[1].reasoning_content, "");

    const rHeal2 = await httpReq(`${pChat.baseUrl}/responses`, {
      headers: { authorization: pChat.authHeader, "content-type": "application/json" },
      body: JSON.stringify(toolTurn),
    });
    assert.equal(rHeal2.status, 200);
    assert.equal(chatBodies.length, 3, "记住 glm-5 后次轮直接带 reasoning_content 一次过");
    assert.equal(chatBodies[2].messages[1].reasoning_content, "");

    // 3) Responses 直通：summary 报 verified 时优先仅删 reasoning.summary，完整保留 reasoning.effort
    proxy.clearResponsesFallbackCache();
    const rSum = await httpReq(`${pResp.baseUrl}/responses`, {
      headers: { authorization: pResp.authHeader, "content-type": "application/json" },
      body: JSON.stringify({ model: "o3-mini", stream: false, input: "hi", reasoning: { effort: "high", summary: "auto" } }),
    });
    assert.equal(rSum.status, 200);
    assert.deepEqual(JSON.parse(rSum.text).echoReasoning, { effort: "high" });
    assert.equal(respBodies.length, 2);

    // 后续请求命中 summary 缓存，直接只发 effort，不重撞 400
    const rSumCached = await httpReq(`${pResp.baseUrl}/responses`, {
      headers: { authorization: pResp.authHeader, "content-type": "application/json" },
      body: JSON.stringify({ model: "o3-mini", stream: false, input: "hi2", reasoning: { effort: "high", summary: "auto" } }),
    });
    assert.equal(rSumCached.status, 200);
    assert.equal(respBodies.length, 3);
    assert.deepEqual(respBodies[2].reasoning, { effort: "high" });

    // 若随后 effort 也被拒，二次降级彻底删除 reasoning
    respRejectMode = "effort_too";
    const rEffStrip = await httpReq(`${pResp.baseUrl}/responses`, {
      headers: { authorization: pResp.authHeader, "content-type": "application/json" },
      body: JSON.stringify({ model: "o3-mini", stream: false, input: "hi3", reasoning: { effort: "high", summary: "auto" } }),
    });
    assert.equal(rEffStrip.status, 200);
    assert.equal(JSON.parse(rEffStrip.text).echoReasoning, null);

    // 4) clearResponsesFallbackCache(baseUrl) 必须同步清空 UNSUPPORTED_EFFORT_CACHE（含 ::summary）
    proxy.clearResponsesFallbackCache(upstream.baseUrl);
    respRejectMode = "summary_only";
    respBodies.length = 0;
    const rAfterClear = await httpReq(`${pResp.baseUrl}/responses`, {
      headers: { authorization: pResp.authHeader, "content-type": "application/json" },
      body: JSON.stringify({ model: "o3-mini", stream: false, input: "hi4", reasoning: { effort: "medium", summary: "concise" } }),
    });
    assert.equal(rAfterClear.status, 200);
    assert.deepEqual(respBodies[0].reasoning, { effort: "medium", summary: "concise" }, "清缓存后应重新尝试完整 reasoning");
    assert.deepEqual(respBodies[1].reasoning, { effort: "medium" });

    // 5) P2 #12: non-SSE JSON response exceeding maxFrameBytes fails cleanly with bad_gateway
    const oversizedJsonChunks = (async function* () {
      yield '{"choices":[{"message":{"content":"' + "x".repeat(256) + '"}}]}';
    })();
    const failedEvs = [];
    const oversizedResp = await codec.translateChatStreamToResponses(oversizedJsonChunks, {
      emit: (type, payload) => failedEvs.push({ type, ...payload }),
      model: "relay-x",
      maxFrameBytes: 64,
    });
    assert.equal(oversizedResp.status, "failed");
    assert.equal(oversizedResp.error.code, "bad_gateway");
    assert.ok(failedEvs.some((e) => e.type === "response.failed" && e.response?.error?.code === "bad_gateway"));
  } finally {
    codec.clearRememberedModelReasoning();
    proxy.clearResponsesFallbackCache();
    await pChat.close();
    await pResp.close();
    await upstream.close();
  }
});
