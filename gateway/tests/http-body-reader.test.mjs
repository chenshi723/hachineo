// R-87 回归：http.mjs 统一请求体字节读取器（readBodyBuf / readBody / readJsonObj）
// 覆盖：多字节 UTF-8 跨分片边界、字节上限与超限 413（文本 16 MiB / 二进制 64 MiB）、签名校验、流中断与清理
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import http from "node:http";
import { PassThrough } from "node:stream";
import { readBody, readBodyBuf, readJsonObj } from "../gw/http.mjs";

test("多字节 UTF-8 跨分片边界：逐字节切分中文与 4 字节 emoji 经 readBody 完整无损解码", async () => {
  const text = "你好，世界！🚀✨汉字边界测试🎉";
  const raw = Buffer.from(text, "utf8");
  const stream = new PassThrough();
  const readP = readBody(stream);
  // 逐 1 字节写入，强制切开所有 3 字节汉字和 4 字节 emoji
  for (let i = 0; i < raw.length; i++) {
    stream.write(raw.subarray(i, i + 1));
  }
  stream.end();
  const decoded = await readP;
  assert.equal(decoded, text);
  assert.equal(decoded.includes("\uFFFD"), false, "不得因跨分片切开多字节字符产生替换符 U+FFFD");
});

test("字节上限边界与签名核验：按 UTF-8 原始字节数（非字符数）计数，支持 16 MiB / 64 MiB 默认上限", async () => {
  // 4 个中文字符 = 12 字节：max=12 放行，max=11 触发 413
  const zh = "一二三四";
  const zhBuf = Buffer.from(zh, "utf8");
  assert.equal(zhBuf.length, 12);

  const sOk = new PassThrough();
  const pOk = readBody(sOk, 12);
  sOk.write(zhBuf.subarray(0, 5));
  sOk.end(zhBuf.subarray(5));
  assert.equal(await pOk, zh);

  const sOver = new PassThrough();
  const pOver = readBody(sOver, 11);
  sOver.write(zhBuf.subarray(0, 5));
  sOver.end(zhBuf.subarray(5));
  await assert.rejects(pOver, (err) => err.status === 413 && err.message === "body too large");

  // 字符串分片（非 Buffer）同样按 UTF-8 字节计数
  const sStr = new PassThrough();
  const pStr = readBody(sStr, 11);
  sStr.emit("data", zh); // 4 chars, 12 UTF-8 bytes > 11
  await assert.rejects(pStr, (err) => err.status === 413 && err.message === "body too large");

  // App 签名 ccBodySha：匹配放行，篡改拒绝
  const payload = Buffer.from('{"k":"测试"}', "utf8");
  const sha = crypto.createHash("sha256").update(payload).digest("hex");
  const sSigOk = new PassThrough();
  sSigOk.ccBodySha = sha;
  const pSigOk = readBody(sSigOk);
  sSigOk.end(payload);
  assert.equal(await pSigOk, '{"k":"测试"}');

  const sSigBad = new PassThrough();
  sSigBad.ccBodySha = "0".repeat(64);
  const pSigBad = readBody(sSigBad);
  sSigBad.end(payload);
  await assert.rejects(pSigBad, /body does not match signature/);

  // 文本默认 16 MiB 上限与二进制默认 64 MiB 上限均保持不变
  const chunk1M = Buffer.alloc(1024 * 1024, 0x61);
  const sTextOver = new PassThrough();
  const pTextOver = readBody(sTextOver);
  for (let i = 0; i < 16; i++) sTextOver.write(chunk1M);
  sTextOver.write(Buffer.from("x")); // 16 MiB + 1 byte
  sTextOver.end();
  await assert.rejects(pTextOver, (err) => err.status === 413 && err.message === "body too large");

  // 17 MiB 二进制体在默认 64 MiB readBodyBuf 下放行
  const sBinOk = new PassThrough();
  const pBinOk = readBodyBuf(sBinOk);
  for (let i = 0; i < 17; i++) sBinOk.write(chunk1M);
  sBinOk.end();
  const gotBin = await pBinOk;
  assert.equal(gotBin.length, 17 * 1024 * 1024);
});

test("HTTP 端到端超限 413：readBody / readJsonObj 超限时正常回 413 且不断开连接", async () => {
  const srv = http.createServer(async (req, res) => {
    if (req.url === "/json") {
      const obj = await readJsonObj(req, res, 16);
      if (obj) res.writeHead(200, { "content-type": "application/json" }).end(JSON.stringify(obj));
      return;
    }
    try {
      const text = await readBody(req, 16);
      res.writeHead(200, { "content-type": "text/plain; charset=utf-8" }).end(text);
    } catch (e) {
      res.writeHead(e.status || 500, { "content-type": "text/plain" }).end(String(e.message));
    }
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  after(() => srv.close());
  const base = `http://127.0.0.1:${srv.address().port}`;

  // readBody 超限 → 413
  const rText = await fetch(base + "/text", { method: "POST", body: "a".repeat(2048) });
  assert.equal(rText.status, 413);
  assert.equal(await rText.text(), "body too large");

  // readJsonObj 超限 → 413 JSON
  const rJson = await fetch(base + "/json", { method: "POST", body: JSON.stringify({ msg: "中".repeat(500) }) });
  assert.equal(rJson.status, 413);
  assert.deepEqual(await rJson.json(), { error: "body too large" });

  // 合法多字节 JSON 在上限内成功
  const rOk = await fetch(base + "/json", { method: "POST", body: '{"a":"中"}' });
  assert.equal(rOk.status, 200);
  assert.deepEqual(await rOk.json(), { a: "中" });
});

test("流中断与收尾清理：error / aborted / 提前 close 均立即拒绝并清理全部监听器", async () => {
  // 1. 流中途 emit error
  const s1 = new PassThrough();
  const p1 = readBody(s1);
  s1.write(Buffer.from("partial"));
  s1.emit("error", new Error("socket reset"));
  await assert.rejects(p1, /socket reset/);
  assert.equal(s1.listenerCount("data"), 0);
  assert.equal(s1.listenerCount("end"), 0);
  assert.equal(s1.listenerCount("error"), 0);
  assert.equal(s1.listenerCount("aborted"), 0);
  assert.equal(s1.listenerCount("close"), 0);

  // 2. 流 emit aborted
  const s2 = new PassThrough();
  const p2 = readBodyBuf(s2);
  s2.write(Buffer.from("part"));
  s2.emit("aborted");
  await assert.rejects(p2, /request aborted/);
  assert.equal(s2.listenerCount("data"), 0);
  assert.equal(s2.listenerCount("aborted"), 0);

  // 3. 流未 end 就被 destroy（提前 close，无 error）→ 立即拒绝且不悬空
  const s3 = new PassThrough();
  const p3 = readBody(s3);
  s3.write(Buffer.from("half"));
  s3.destroy();
  await assert.rejects(p3, /request aborted/);
  assert.equal(s3.listenerCount("data"), 0);
  assert.equal(s3.listenerCount("close"), 0);

  // 4. 预先已 aborted 的请求 → 立即拒绝且不挂监听器
  const s4 = new PassThrough();
  s4.aborted = true;
  await assert.rejects(() => readBody(s4), /request aborted/);
  assert.equal(s4.listenerCount("data"), 0);
});
