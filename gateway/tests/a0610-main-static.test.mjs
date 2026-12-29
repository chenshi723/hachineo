// 199 H-1：一条连接流水线堆一大串静态请求、不读回应，不能把网关的内存撑起来
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import http from "node:http";
import net from "node:net";
import { serveStatic, _staticForTest } from "../gw/http.mjs";
import { staticMac } from "../gw/access.mjs";

let ok200 = 0, handled = 0;
const srv = http.createServer((req, res) => {
  handled++;
  const wh = res.writeHead; res.writeHead = function (c, ...a) { if (c === 200) ok200++; return wh.call(this, c, ...a); };
  serveStatic(req, res, new URL(req.url, "http://x").pathname);
});
await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
after(() => srv.close());
const wait = (ms) => new Promise((ok) => setTimeout(ok, ms));

test("流水线 300 个 1.3MB 静态请求、一个字节不读：只排得进单连接上限那么多，连接断开后记账归零；正常请求照常", async () => {
  const s = net.connect(srv.address().port, "127.0.0.1");
  s.pause();                                   // 不读回应
  await new Promise((ok) => s.on("connect", ok));
  s.write("GET /pdfjs/pdf.worker.min.mjs HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".repeat(300));
  for (let i = 0; i < 100 && handled < 300; i++) await wait(50);
  await wait(300);
  assert.ok(ok200 > 0 && ok200 <= 25, "单连接最多排 32MB：" + ok200);
  for (let i = 0; i < 50 && _staticForTest.pending() > 0; i++) await wait(100);
  assert.equal(_staticForTest.pending(), 0, "断开后排队字节全部归还");
  s.destroy();
  const r = await fetch(`http://127.0.0.1:${srv.address().port}/pdfjs/pdf.worker.min.mjs`);
  assert.equal(r.status, 200);
  assert.equal((await r.arrayBuffer()).byteLength, 1321307);
  assert.equal(_staticForTest.pending(), 0, "正常发完也归还");
});

test("静态资源 HMAC 验签头：带合法 X-CC-Nonce 返回匹配 x-cc-mac，非法或缺失不给", async () => {
  const nonce = "0123456789abcdef0123456789abcdef";
  const rOk = await fetch(`http://127.0.0.1:${srv.address().port}/xterm.css`, { headers: { "x-cc-nonce": nonce } });
  assert.equal(rOk.status, 200);
  const body = Buffer.from(await rOk.arrayBuffer());
  const want = staticMac(nonce, "/xterm.css", body, "127.0.0.1");
  assert.ok(want && want.length > 0, "测试环境应生成有效 staticMac");
  assert.equal(rOk.headers.get("x-cc-mac"), want);

  const rBad = await fetch(`http://127.0.0.1:${srv.address().port}/xterm.css`, { headers: { "x-cc-nonce": "not-hex" } });
  assert.equal(rBad.status, 200);
  assert.equal(rBad.headers.get("x-cc-mac"), null);
  assert.equal(_staticForTest.pending(), 0);
});
