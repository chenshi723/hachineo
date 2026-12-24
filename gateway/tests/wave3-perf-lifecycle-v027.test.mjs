// v0.2.7 波次 3 回归测试：主源静态 CSP 与 DOCX Worker（ZIP 炸弹拦截 + 最小 docx 转换）
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { fileURLToPath } from "node:url";

const gw = fileURLToPath(new URL("../", import.meta.url));
const web = process.env.CCAPP_TEST_WEB || path.join(gw, "web");
const readWeb = (rel) => fs.readFileSync(path.join(web, rel), "utf8");
const readGw = (rel) => fs.readFileSync(path.join(gw, rel), "utf8");
const cut = (src, a, b) => {
  const i = src.indexOf(a);
  assert.ok(i >= 0, "missing start marker: " + a);
  const j = src.indexOf(b, i);
  assert.ok(j > i, "missing end marker: " + b);
  return src.slice(i, j);
};

test("主源静态 CSP 移除 unsafe-eval，docx-worker 校验 ZIP 炸弹并可独立转换最小 docx", async () => {
  const httpSrc = readGw("gw/http.mjs");
  const safeBlock = cut(httpSrc, "const STATIC_SAFE = {", "};");
  assert.doesNotMatch(safeBlock, /'unsafe-eval'/, "主源静态 CSP 不应再含 'unsafe-eval'");
  assert.match(safeBlock, /wasm-unsafe-eval/);

  const workerSrc = readWeb("office/docx-worker.js");
  const mammothSrc = readWeb("office/mammoth.browser.min.js");
  const replies = [];
  const ctx = {
    console, setTimeout, clearTimeout, ArrayBuffer, Uint8Array, DataView, Int32Array, Uint16Array, Uint32Array, Float64Array,
    TextDecoder, TextEncoder, Blob, URL, atob, btoa,
    importScripts: (u) => { if (u === "/office/mammoth.browser.min.js") vm.runInContext(mammothSrc, sandbox); },
    postMessage: (m) => replies.push(m),
  };
  ctx.self = ctx; ctx.globalThis = ctx;
  const sandbox = vm.createContext(ctx);
  vm.runInContext(workerSrc, sandbox);

  // 1) 伪造 EOCD 声明展开总大小超 256MB 的 ZIP 炸弹应被 code=tooBig 拦截
  const bomb = new ArrayBuffer(120);
  const dv = new DataView(bomb);
  dv.setUint16(0, 0x4b50, true);          // PK
  dv.setUint32(4, 0x02014b50, true);      // Central Directory Header at offset 4
  dv.setUint32(4 + 24, 200 * 1024 * 1024, true); // > 128MB single entry
  const eocd = 120 - 22;
  dv.setUint32(eocd, 0x06054b50, true);
  dv.setUint16(eocd + 10, 1, true);
  dv.setUint32(eocd + 12, 46, true);
  dv.setUint32(eocd + 16, 4, true);
  await ctx.onmessage({ data: { id: 1, op: "convert", buffer: bomb } });
  assert.equal(replies.length, 1);
  assert.equal(replies[0].error?.code, "tooBig");

  // 2) 真实最小 stored .docx 转换成功
  const te = new TextEncoder();
  const crcTable = new Uint32Array(256);
  for (let i = 0; i < 256; i++) { let c = i; for (let k = 0; k < 8; k++) c = (c & 1) ? (0xedb88320 ^ (c >>> 1)) : (c >>> 1); crcTable[i] = c >>> 0; }
  const crc32 = (b) => { let c = 0xffffffff; for (let i = 0; i < b.length; i++) c = crcTable[(c ^ b[i]) & 0xff] ^ (c >>> 8); return (c ^ 0xffffffff) >>> 0; };
  const entries = [
    ["[Content_Types].xml", '<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>'],
    ["_rels/.rels", '<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>'],
    ["word/document.xml", '<?xml version="1.0" encoding="UTF-8"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>Wave3 OK</w:t></w:r></w:p></w:body></w:document>'],
  ];
  const parts = [], cds = []; let off = 0;
  for (const [name, content] of entries) {
    const nb = te.encode(name), db = te.encode(content), crc = crc32(db);
    const lh = new ArrayBuffer(30 + nb.length), lv = new DataView(lh);
    lv.setUint32(0, 0x04034b50, true); lv.setUint16(4, 20, true); lv.setUint32(14, crc, true);
    lv.setUint32(18, db.length, true); lv.setUint32(22, db.length, true); lv.setUint16(26, nb.length, true);
    new Uint8Array(lh, 30).set(nb);
    const cd = new ArrayBuffer(46 + nb.length), cv = new DataView(cd);
    cv.setUint32(0, 0x02014b50, true); cv.setUint16(4, 20, true); cv.setUint16(6, 20, true);
    cv.setUint32(16, crc, true); cv.setUint32(20, db.length, true); cv.setUint32(24, db.length, true);
    cv.setUint16(28, nb.length, true); cv.setUint32(42, off, true);
    new Uint8Array(cd, 46).set(nb);
    parts.push(new Uint8Array(lh), db); cds.push(new Uint8Array(cd));
    off += 30 + nb.length + db.length;
  }
  const cdSize = cds.reduce((a, b) => a + b.length, 0);
  const eocd2 = new ArrayBuffer(22), ev2 = new DataView(eocd2);
  ev2.setUint32(0, 0x06054b50, true); ev2.setUint16(8, entries.length, true); ev2.setUint16(10, entries.length, true);
  ev2.setUint32(12, cdSize, true); ev2.setUint32(16, off, true);
  const all = [...parts, ...cds, new Uint8Array(eocd2)];
  const docx = new Uint8Array(all.reduce((a, b) => a + b.length, 0));
  let pos = 0; for (const u of all) { docx.set(u, pos); pos += u.length; }

  await ctx.onmessage({ data: { id: 2, op: "convert", buffer: docx.buffer } });
  assert.equal(replies.length, 2);
  assert.equal(replies[1].value?.html, "<p>Wave3 OK</p>");
});
