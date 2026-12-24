// verify-dex-api26.test.mjs —— DEX API-26 兼容性门禁单测（node --test scripts/verify-dex-api26.test.mjs）
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import zlib from "node:zlib";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { parseDex, scanDexBuffer, verifyDexTarget } from "./verify-dex-api26.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "..");
const SCRIPT = path.join(HERE, "verify-dex-api26.mjs");

function encodeUleb128(n) {
  const out = [];
  let v = n >>> 0;
  do {
    let b = v & 0x7f;
    v >>>= 7;
    if (v !== 0) b |= 0x80;
    out.push(b);
  } while (v !== 0);
  return Buffer.from(out);
}

function encodeMutf8(str) {
  const bytes = [];
  for (let i = 0; i < str.length; i++) {
    const c = str.charCodeAt(i);
    if (c !== 0 && c <= 0x7f) {
      bytes.push(c);
    } else if (c <= 0x7ff) {
      bytes.push(0xc0 | (c >> 6), 0x80 | (c & 0x3f));
    } else {
      bytes.push(0xe0 | (c >> 12), 0x80 | ((c >> 6) & 0x3f), 0x80 | (c & 0x3f));
    }
  }
  return Buffer.concat([encodeUleb128(str.length), Buffer.from(bytes), Buffer.from([0])]);
}

/** 构造最小合法 DEX 二进制（支持自定义版本、types、protos、methods） */
function buildSyntheticDex({ version = "038", types = [], methods = [], extraStrings = [] }) {
  const strSet = new Set(extraStrings);
  const typeSet = new Set(types);
  for (const m of methods) {
    typeSet.add(m.classDesc);
    typeSet.add(m.ret || "V");
    for (const p of (m.params || [])) typeSet.add(p);
    strSet.add(m.name);
  }
  for (const t of typeSet) strSet.add(t);

  const protoKeys = new Map();
  const protoList = [];
  for (const m of methods) {
    const ret = m.ret || "V";
    const params = m.params || [];
    const key = `(${params.join("")})${ret}`;
    if (!protoKeys.has(key)) {
      const shorty = ret[0] + params.map((p) => (p.startsWith("L") || p.startsWith("[") ? "L" : p[0])).join("");
      strSet.add(shorty);
      protoKeys.set(key, protoList.length);
      protoList.push({ shorty, ret, params });
    }
  }

  const strings = [...strSet].sort();
  const strIdx = new Map(strings.map((s, i) => [s, i]));
  const typeArr = [...typeSet].sort();
  const typeIdx = new Map(typeArr.map((t, i) => [t, i]));

  const headerSize = 0x70;
  const stringIdsOff = headerSize;
  const typeIdsOff = stringIdsOff + strings.length * 4;
  const protoIdsOff = typeIdsOff + typeArr.length * 4;
  const methodIdsOff = protoIdsOff + protoList.length * 12;
  let dataCursor = methodIdsOff + methods.length * 8;
  // 4-byte align
  dataCursor = (dataCursor + 3) & ~3;

  const typeListOffsets = [];
  const typeListBufs = [];
  for (const pr of protoList) {
    if (pr.params.length === 0) {
      typeListOffsets.push(0);
    } else {
      typeListOffsets.push(dataCursor);
      const tl = Buffer.alloc(4 + pr.params.length * 2 + ((pr.params.length % 2) ? 2 : 0));
      tl.writeUInt32LE(pr.params.length, 0);
      for (let i = 0; i < pr.params.length; i++) tl.writeUInt16LE(typeIdx.get(pr.params[i]), 4 + i * 2);
      typeListBufs.push(tl);
      dataCursor += tl.length;
    }
  }

  const strDataOffsets = [];
  const strDataBufs = [];
  for (const s of strings) {
    strDataOffsets.push(dataCursor);
    const enc = encodeMutf8(s);
    strDataBufs.push(enc);
    dataCursor += enc.length;
  }

  const buf = Buffer.alloc(dataCursor);
  Buffer.from(`dex\n${version}\0`, "ascii").copy(buf, 0);
  buf.writeUInt32LE(dataCursor, 32); // file_size
  buf.writeUInt32LE(headerSize, 36); // header_size
  buf.writeUInt32LE(0x12345678, 40); // endian_tag
  buf.writeUInt32LE(strings.length, 56);
  buf.writeUInt32LE(strings.length ? stringIdsOff : 0, 60);
  buf.writeUInt32LE(typeArr.length, 64);
  buf.writeUInt32LE(typeArr.length ? typeIdsOff : 0, 68);
  buf.writeUInt32LE(protoList.length, 72);
  buf.writeUInt32LE(protoList.length ? protoIdsOff : 0, 76);
  buf.writeUInt32LE(methods.length, 88);
  buf.writeUInt32LE(methods.length ? methodIdsOff : 0, 92);

  for (let i = 0; i < strings.length; i++) buf.writeUInt32LE(strDataOffsets[i], stringIdsOff + i * 4);
  for (let i = 0; i < typeArr.length; i++) buf.writeUInt32LE(strIdx.get(typeArr[i]), typeIdsOff + i * 4);
  for (let i = 0; i < protoList.length; i++) {
    const o = protoIdsOff + i * 12;
    buf.writeUInt32LE(strIdx.get(protoList[i].shorty), o);
    buf.writeUInt32LE(typeIdx.get(protoList[i].ret), o + 4);
    buf.writeUInt32LE(typeListOffsets[i], o + 8);
  }
  for (let i = 0; i < methods.length; i++) {
    const m = methods[i];
    const key = `(${(m.params || []).join("")})${m.ret || "V"}`;
    const o = methodIdsOff + i * 8;
    buf.writeUInt16LE(typeIdx.get(m.classDesc), o);
    buf.writeUInt16LE(protoKeys.get(key), o + 2);
    buf.writeUInt32LE(strIdx.get(m.name), o + 4);
  }

  let p = ((methodIdsOff + methods.length * 8) + 3) & ~3;
  for (const tl of typeListBufs) { tl.copy(buf, p); p += tl.length; }
  for (const sb of strDataBufs) { sb.copy(buf, p); p += sb.length; }
  return buf;
}

/** 构造最小合法 ZIP/APK（支持 method=0 存储与 method=8 Deflate） */
function buildZip(entries) {
  const localParts = [];
  const cdParts = [];
  let offset = 0;
  for (const { name, data, method = 0 } of entries) {
    const nameBuf = Buffer.from(name, "utf8");
    const payload = method === 8 ? zlib.deflateRawSync(data) : data;
    const lh = Buffer.alloc(30);
    lh.writeUInt32LE(0x04034b50, 0);
    lh.writeUInt16LE(20, 4);
    lh.writeUInt16LE(method, 8);
    lh.writeUInt32LE(payload.length, 18);
    lh.writeUInt32LE(data.length, 22);
    lh.writeUInt16LE(nameBuf.length, 26);
    localParts.push(lh, nameBuf, payload);

    const cd = Buffer.alloc(46);
    cd.writeUInt32LE(0x02014b50, 0);
    cd.writeUInt16LE(20, 4);
    cd.writeUInt16LE(20, 6);
    cd.writeUInt16LE(method, 10);
    cd.writeUInt32LE(payload.length, 20);
    cd.writeUInt32LE(data.length, 24);
    cd.writeUInt16LE(nameBuf.length, 28);
    cd.writeUInt32LE(offset, 42);
    cdParts.push(cd, nameBuf);
    offset += lh.length + nameBuf.length + payload.length;
  }
  const cdBuf = Buffer.concat(cdParts);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(entries.length, 8);
  eocd.writeUInt16LE(entries.length, 10);
  eocd.writeUInt32LE(cdBuf.length, 12);
  eocd.writeUInt32LE(offset, 16);
  return Buffer.concat([...localParts, cdBuf, eocd]);
}

function makeTempDir() {
  const base = process.env.TMPDIR || os.tmpdir();
  return fs.mkdtempSync(path.join(base, "verify-dex-api26-"));
}

test("parseDex 支持 035..041 版本、MUTF-8 字符串与多字节 ULEB128", () => {
  const longAscii = "a".repeat(200); // ULEB128 占 2 字节
  for (const ver of ["035", "038", "041"]) {
    const dex = buildSyntheticDex({
      version: ver,
      extraStrings: ["中文测试\u0000字", longAscii],
      methods: [
        { classDesc: "Ljava/nio/file/Files;", name: "readAllBytes", params: ["Ljava/nio/file/Path;"], ret: "[B" },
        { classDesc: "Ljava/net/URLEncoder;", name: "encode", params: ["Ljava/lang/String;", "Ljava/lang/String;"], ret: "Ljava/lang/String;" },
      ],
    });
    const parsed = parseDex(dex, "classes.dex");
    assert.equal(parsed.version, ver);
    assert.ok(parsed.strings.includes("中文测试\u0000字"));
    assert.ok(parsed.strings.includes(longAscii));
    const scan = scanDexBuffer(dex, "classes.dex");
    assert.deepEqual(scan.hits, []);
  }
});

test("scanDexBuffer 检出禁用的类、前缀、数组类型、方法与 API-33 Charset 重载", () => {
  const dex = buildSyntheticDex({
    types: [
      "[Ljava/lang/ProcessHandle;",
      "Ljava/util/HexFormat;",
      "Ljava/net/http/HttpClient;",
      "Ljava/util/SequencedCollection;",
    ],
    methods: [
      { classDesc: "Ljava/lang/ProcessHandle;", name: "current", params: [], ret: "Ljava/lang/ProcessHandle;" },
      { classDesc: "Ljava/nio/file/Files;", name: "readString", params: ["Ljava/nio/file/Path;", "Ljava/nio/charset/Charset;"], ret: "Ljava/lang/String;" },
      { classDesc: "Ljava/io/InputStream;", name: "readAllBytes", params: [], ret: "[B" },
      { classDesc: "Ljava/lang/String;", name: "strip", params: [], ret: "Ljava/lang/String;" },
      { classDesc: "Ljava/util/stream/Stream;", name: "toList", params: [], ret: "Ljava/util/List;" },
      { classDesc: "Ljava/util/Optional;", name: "isEmpty", params: [], ret: "Z" },
      { classDesc: "Ljava/lang/Process;", name: "pid", params: [], ret: "J" },
      { classDesc: "Ljava/util/List;", name: "getFirst", params: [], ret: "Ljava/lang/Object;" },
      { classDesc: "Ljava/net/URLEncoder;", name: "encode", params: ["Ljava/lang/String;", "Ljava/nio/charset/Charset;"], ret: "Ljava/lang/String;" },
      // 合法的 API 26 重载不应误报
      { classDesc: "Ljava/net/URLEncoder;", name: "encode", params: ["Ljava/lang/String;", "Ljava/lang/String;"], ret: "Ljava/lang/String;" },
    ],
  });
  const res = scanDexBuffer(dex, "classes.dex");
  for (const expectHit of [
    "classes.dex: [Ljava/lang/ProcessHandle;",
    "classes.dex: Ljava/lang/ProcessHandle;",
    "classes.dex: Ljava/util/HexFormat;",
    "classes.dex: Ljava/net/http/HttpClient;",
    "classes.dex: Ljava/util/SequencedCollection;",
    "classes.dex: Ljava/lang/ProcessHandle;->current",
    "classes.dex: Ljava/nio/file/Files;->readString",
    "classes.dex: Ljava/io/InputStream;->readAllBytes",
    "classes.dex: Ljava/lang/String;->strip",
    "classes.dex: Ljava/util/stream/Stream;->toList",
    "classes.dex: Ljava/util/Optional;->isEmpty",
    "classes.dex: Ljava/lang/Process;->pid",
    "classes.dex: Ljava/util/List;->getFirst",
    "classes.dex: Ljava/net/URLEncoder;->encode(Ljava/lang/String;Ljava/nio/charset/Charset;)Ljava/lang/String;",
  ]) {
    assert.ok(res.hits.includes(expectHit), `缺少命中: ${expectHit}\n实际: ${res.hits.join("\n")}`);
  }
  assert.ok(!res.hits.some((h) => h.includes("(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;")));
});

test("支持构建目录多 DEX 与 APK（stored + deflated）以及 CLI 退出码", () => {
  const dir = makeTempDir();
  try {
    const cleanDex = buildSyntheticDex({
      methods: [{ classDesc: "Ljava/nio/file/Files;", name: "readAllBytes", params: ["Ljava/nio/file/Path;"], ret: "[B" }],
    });
    const badDex = buildSyntheticDex({
      methods: [{ classDesc: "Ljava/nio/file/Files;", name: "writeString", params: ["Ljava/nio/file/Path;", "Ljava/lang/CharSequence;"], ret: "Ljava/nio/file/Path;" }],
    });

    // 1. 干净目录 -> exit 0
    const cleanDir = path.join(dir, "clean-build");
    fs.mkdirSync(cleanDir);
    fs.writeFileSync(path.join(cleanDir, "classes.dex"), cleanDex);
    fs.writeFileSync(path.join(cleanDir, "classes2.dex"), cleanDex);
    const rClean = spawnSync(process.execPath, [SCRIPT, cleanDir], { encoding: "utf8" });
    assert.equal(rClean.status, 0, rClean.stderr);
    assert.match(rClean.stdout, /2 个 dex/);

    // 2. 多 DEX 目录（classes2.dex 违规）-> exit 1
    const badDir = path.join(dir, "bad-build");
    fs.mkdirSync(badDir);
    fs.writeFileSync(path.join(badDir, "classes.dex"), cleanDex);
    fs.writeFileSync(path.join(badDir, "classes2.dex"), badDex);
    const rBadDir = spawnSync(process.execPath, [SCRIPT, badDir], { encoding: "utf8" });
    assert.equal(rBadDir.status, 1);
    assert.ok(rBadDir.stderr.includes("classes2.dex: Ljava/nio/file/Files;->writeString"));

    // 3. APK 混合 stored (method=0) 与 deflated (method=8)
    const apkPath = path.join(dir, "mixed.apk");
    fs.writeFileSync(apkPath, buildZip([
      { name: "AndroidManifest.xml", data: Buffer.from("dummy"), method: 0 },
      { name: "classes.dex", data: cleanDex, method: 0 },
      { name: "classes2.dex", data: badDex, method: 8 },
    ]));
    const apkRes = verifyDexTarget(apkPath);
    assert.equal(apkRes.dexCount, 2);
    assert.deepEqual(apkRes.hits, ["classes2.dex: Ljava/nio/file/Files;->writeString"]);

    // 4. 干净 APK (deflated) -> exit 0
    const cleanApk = path.join(dir, "clean.apk");
    fs.writeFileSync(cleanApk, buildZip([{ name: "classes.dex", data: cleanDex, method: 8 }]));
    const rCleanApk = spawnSync(process.execPath, [SCRIPT, cleanApk], { encoding: "utf8" });
    assert.equal(rCleanApk.status, 0, rCleanApk.stderr);

    // 5. 空目录/缺 DEX -> exit 1
    const emptyDir = path.join(dir, "empty");
    fs.mkdirSync(emptyDir);
    const rEmpty = spawnSync(process.execPath, [SCRIPT, emptyDir], { encoding: "utf8" });
    assert.equal(rEmpty.status, 1);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("scripts/build.sh 在 d8 之后、签名之前调用 verify-dex-api26.mjs", () => {
  const buildSrc = fs.readFileSync(path.join(REPO, "scripts/build.sh"), "utf8");
  const idxD8 = buildSrc.indexOf('echo "  dex: $DEX_FILES"');
  const idxGate = buildSrc.indexOf('node "$ROOT/scripts/verify-dex-api26.mjs" "$A/build"');
  const idxSign = buildSrc.indexOf('echo "▸ 签名"');
  assert.ok(idxD8 > 0 && idxGate > idxD8 && idxSign > idxGate, "verify-dex-api26.mjs 必须位于 d8 校验之后、签名之前");
});
