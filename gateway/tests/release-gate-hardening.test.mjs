// v0.3.9 Batch 4：本地发版与正式 CI 验签门禁对齐（apksigner 完整验签、完整 64 位证书指纹、缺 engine 必失败、锁版矩阵与未跑冒烟显式 SKIPPED）
import { test } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { execFileSync, spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

import forge from "../../third_party/node-forge/lib/index.js";
import { signApk, writeZip } from "../../scripts/apklib.mjs";
import {
  DEFAULT_CERT_SHA256_BY_ENGINE,
  parseReleaseGateArgs,
  validateEndpointEngine,
  verifyApkArtifact,
} from "../../scripts/release-gate.mjs";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
const GATE_BIN = path.join(ROOT, "scripts/release-gate.mjs");
const HAS_REAL_APKSIGNER = spawnSync("apksigner", ["--version"], { encoding: "utf8" }).status === 0;

function u16(n) { const b = Buffer.alloc(2); b.writeUInt16LE(n, 0); return b; }
function u32(n) { const b = Buffer.alloc(4); b.writeUInt32LE(n >>> 0, 0); return b; }

/** 构造最小合法二进制 AXML AndroidManifest.xml（含 minSdkVersion=26，供真实 apksigner 解析） */
function buildMinimalBinaryManifest(pkg = "ha.chi.neo", minSdk = 26) {
  // 字符串索引：0="minSdkVersion"(对应 resId 0x0101020c), 1=ns, 2="android", 3="manifest", 4="uses-sdk", 5="package", 6=pkg
  const strings = [
    "minSdkVersion",
    "http://schemas.android.com/apk/res/android",
    "android",
    "manifest",
    "uses-sdk",
    "package",
    pkg,
  ];
  const encodedStrings = [];
  const offsets = [];
  let cur = 0;
  for (const s of strings) {
    offsets.push(cur);
    const u16Buf = Buffer.from(s, "utf16le");
    const item = Buffer.concat([u16(s.length), u16Buf, u16(0)]);
    encodedStrings.push(item);
    cur += item.length;
  }
  let strData = Buffer.concat(encodedStrings);
  if (strData.length % 4 !== 0) strData = Buffer.concat([strData, Buffer.alloc(4 - (strData.length % 4))]);
  const poolHeaderSize = 28;
  const stringsStart = poolHeaderSize + strings.length * 4;
  const poolSize = stringsStart + strData.length;
  const strPool = Buffer.concat([
    u16(0x0001), u16(poolHeaderSize), u32(poolSize),
    u32(strings.length), u32(0), u32(0), u32(stringsStart), u32(0),
    ...offsets.map(u32),
    strData,
  ]);
  // RES_XML_RESOURCE_MAP_TYPE: index 0 -> android:minSdkVersion (0x0101020c)
  const resMap = Buffer.concat([u16(0x0180), u16(8), u32(12), u32(0x0101020c)]);
  const startNs = Buffer.concat([u16(0x0100), u16(16), u32(24), u32(1), u32(0xffffffff), u32(2), u32(1)]);
  const endNs = Buffer.concat([u16(0x0101), u16(16), u32(24), u32(4), u32(0xffffffff), u32(2), u32(1)]);
  // <manifest package=pkg>
  const manifestAttr = Buffer.concat([u32(0xffffffff), u32(5), u32(6), u16(8), Buffer.from([0, 0x03]), u32(6)]);
  const startManifest = Buffer.concat([
    u16(0x0102), u16(16), u32(36 + manifestAttr.length), u32(1), u32(0xffffffff),
    u32(0xffffffff), u32(3), u16(20), u16(20), u16(1), u16(0), u16(0), u16(0),
    manifestAttr,
  ]);
  const endManifest = Buffer.concat([u16(0x0103), u16(16), u32(24), u32(4), u32(0xffffffff), u32(0xffffffff), u32(3)]);
  // <uses-sdk android:minSdkVersion="26"/>
  const minSdkAttr = Buffer.concat([u32(1), u32(0), u32(0xffffffff), u16(8), Buffer.from([0, 0x10]), u32(minSdk)]);
  const startUsesSdk = Buffer.concat([
    u16(0x0102), u16(16), u32(36 + minSdkAttr.length), u32(2), u32(0xffffffff),
    u32(0xffffffff), u32(4), u16(20), u16(20), u16(1), u16(0), u16(0), u16(0),
    minSdkAttr,
  ]);
  const endUsesSdk = Buffer.concat([u16(0x0103), u16(16), u32(24), u32(2), u32(0xffffffff), u32(0xffffffff), u32(4)]);

  const body = Buffer.concat([strPool, resMap, startNs, startManifest, startUsesSdk, endUsesSdk, endManifest, endNs]);
  return Buffer.concat([u16(0x0003), u16(8), u32(8 + body.length), body]);
}

/** 仅在无 Android SDK apksigner 的纯 Node 环境（如 CI test job）构造真 RSA-SHA256 v2 密码学验签器；本机有真实 apksigner 时走真 apksigner */
function ensureApksignerBin(dir) {
  if (HAS_REAL_APKSIGNER) return "";
  const binPath = path.join(dir, "node-apksigner-v2.sh");
  const jsPath = path.join(dir, "node-apksigner-v2.mjs");
  const apklibUrl = new URL("../../scripts/apklib.mjs", import.meta.url).href;
  fs.writeFileSync(jsPath, [
    'import crypto from "node:crypto";',
    'import fs from "node:fs";',
    `import { contentDigest } from ${JSON.stringify(apklibUrl)};`,
    "const apkPath = process.argv[process.argv.length - 1];",
    "const buf = fs.readFileSync(apkPath);",
    "let eocd = -1;",
    "for (let i = buf.length - 22; i >= 0 && i > buf.length - 65558; i--) { if (buf.readUInt32LE(i) === 0x06054b50) { eocd = i; break; } }",
    "if (eocd < 0) { console.error('DOES NOT VERIFY: no EOCD'); process.exit(1); }",
    "const cdOff = buf.readUInt32LE(eocd + 16);",
    "if (buf.subarray(cdOff - 16, cdOff).toString('ascii') !== 'APK Sig Block 42') { console.error('DOES NOT VERIFY: no sig block'); process.exit(1); }",
    "const blkSize = Number(buf.readBigUInt64LE(cdOff - 24));",
    "const blkStart = cdOff - (blkSize + 8);",
    "let pos = blkStart + 8, end = cdOff - 24, v2 = null;",
    "while (pos < end) { const plen = Number(buf.readBigUInt64LE(pos)); pos += 8; const id = buf.readUInt32LE(pos); const val = buf.subarray(pos + 4, pos + plen); pos += plen; if (id === 0x7109871a) v2 = val; }",
    "if (!v2) { console.error('DOES NOT VERIFY: no v2'); process.exit(1); }",
    "const signerLen = v2.readUInt32LE(4), signer = v2.subarray(8, 8 + signerLen);",
    "const sdLen = signer.readUInt32LE(0), sd = signer.subarray(4, 4 + sdLen);",
    "const sigsOff = 4 + sdLen, sigsLen = signer.readUInt32LE(sigsOff), sigs = signer.subarray(sigsOff + 4, sigsOff + 4 + sigsLen);",
    "const pubOff = sigsOff + 4 + sigsLen, pubLen = signer.readUInt32LE(pubOff), pubDer = signer.subarray(pubOff + 4, pubOff + 4 + pubLen);",
    "const digSeqLen = sd.readUInt32LE(0), digSeq = sd.subarray(4, 4 + digSeqLen);",
    "const digItemLen = digSeq.readUInt32LE(0), digLen = digSeq.readUInt32LE(8), expectedDigest = digSeq.subarray(12, 12 + digLen);",
    "const certsOff = 4 + digSeqLen, certLen = sd.readUInt32LE(certsOff + 4), certDer = sd.subarray(certsOff + 8, certsOff + 8 + certLen);",
    "const sigItemLen = sigs.readUInt32LE(0), sigLen = sigs.readUInt32LE(8), sigBytes = sigs.subarray(12, 12 + sigLen);",
    "const eocdOrig = Buffer.from(buf.subarray(eocd)); eocdOrig.writeUInt32LE(blkStart, 16);",
    "const actualDigest = contentDigest([buf.subarray(0, blkStart), buf.subarray(cdOff, eocd), eocdOrig]);",
    "if (!actualDigest.equals(expectedDigest)) { console.error('DOES NOT VERIFY: digest mismatch'); process.exit(1); }",
    "const pubKey = crypto.createPublicKey({ key: pubDer, format: 'der', type: 'spki' });",
    "if (!crypto.verify('sha256', sd, pubKey, sigBytes)) { console.error('DOES NOT VERIFY: bad signature'); process.exit(1); }",
    "const fp = crypto.createHash('sha256').update(certDer).digest('hex');",
    "console.log('Signer #1 certificate SHA-256 digest: ' + fp);",
  ].join("\n"));
  fs.writeFileSync(binPath, `#!/bin/sh\nexec ${JSON.stringify(process.execPath)} ${JSON.stringify(jsPath)} "$@"\n`, { mode: 0o755 });
  return binPath;
}

function withTempDir(prefix, fn) {
  const base = process.env.CCAPP_TMP || os.tmpdir();
  const dir = fs.mkdtempSync(path.join(base, prefix));
  try {
    return fn(dir);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
}

function sha256Hex(buf) {
  return crypto.createHash("sha256").update(buf).digest("hex");
}

function encodeUleb128(n) {
  const bytes = [];
  let v = n >>> 0;
  do {
    let b = v & 0x7f;
    v >>>= 7;
    if (v !== 0) b |= 0x80;
    bytes.push(b);
  } while (v !== 0);
  return Buffer.from(bytes);
}

function buildMinimalDex(strings) {
  const headerSize = 0x70;
  const stringIdsOff = headerSize;
  const stringDataStart = stringIdsOff + strings.length * 4;
  const dataChunks = [];
  const offsets = [];
  let curOff = stringDataStart;
  for (const s of strings) {
    offsets.push(curOff);
    const utf8 = Buffer.from(s, "utf8");
    const item = Buffer.concat([encodeUleb128(s.length), utf8, Buffer.from([0x00])]);
    dataChunks.push(item);
    curOff += item.length;
  }
  const header = Buffer.alloc(headerSize);
  Buffer.from("dex\n035\0", "ascii").copy(header, 0);
  header.writeUInt32LE(curOff, 0x20);
  header.writeUInt32LE(headerSize, 0x24);
  header.writeUInt32LE(0x12345678, 0x28);
  header.writeUInt32LE(strings.length, 0x38);
  header.writeUInt32LE(strings.length ? stringIdsOff : 0, 0x3c);
  const idTable = Buffer.alloc(strings.length * 4);
  for (let i = 0; i < offsets.length; i++) idTable.writeUInt32LE(offsets[i], i * 4);
  return Buffer.concat([header, idTable, ...dataChunks]);
}

/** 生成临时 RSA-2048 自签名测试钥匙文件（apklib JSON 格式），并返回其证书 DER SHA-256 完整指纹 */
function generateKeyJson(dir, name, cn) {
  const keys = forge.pki.rsa.generateKeyPair({ bits: 2048, e: 0x10001 });
  const cert = forge.pki.createCertificate();
  cert.publicKey = keys.publicKey;
  cert.serialNumber = String(Math.floor(Math.random() * 1e9) + 1);
  cert.validity.notBefore = new Date(Date.now() - 86_400_000);
  cert.validity.notAfter = new Date(Date.now() + 365 * 86_400_000);
  const attrs = [{ name: "commonName", value: cn }];
  cert.setSubject(attrs);
  cert.setIssuer(attrs);
  cert.sign(keys.privateKey, forge.md.sha256.create());
  const keyPem = forge.pki.privateKeyToPem(keys.privateKey);
  const certPem = forge.pki.certificateToPem(cert);
  const certDer = Buffer.from(forge.asn1.toDer(forge.pki.certificateToAsn1(cert)).getBytes(), "binary");
  const sha256 = sha256Hex(certDer).toLowerCase();
  const keyPath = path.join(dir, `${name}.json`);
  fs.writeFileSync(keyPath, JSON.stringify({ key: keyPem, cert: certPem }));
  return { keyPath, sha256 };
}

/** 构造并真实签名最小合法 APK（含二进制 AXML Manifest、16KB 对齐原生 .so、合法 DEX 与指定资产条目） */
function buildSignedApk(dir, fileName, keyPath, { pkg = "ha.chi.codnexture", dexStrings, extraEntries = [], includeBetaSo = false }) {
  const unsignedPath = path.join(dir, `${fileName}.unsigned.apk`);
  const signedPath = path.join(dir, fileName);
  const entries = [
    { name: "AndroidManifest.xml", data: buildMinimalBinaryManifest(pkg, 26), method: 0 },
    { name: "classes.dex", data: buildMinimalDex(dexStrings), method: 0 },
    { name: "lib/arm64-v8a/libcc1.so", data: Buffer.from("ELF-SO-1", "utf8"), method: 0 },
    { name: "lib/arm64-v8a/libcc2.so", data: Buffer.from("ELF-SO-2", "utf8"), method: 0 },
    { name: "lib/arm64-v8a/libcc3.so", data: Buffer.from("ELF-SO-3", "utf8"), method: 0 },
  ];
  if (includeBetaSo) {
    entries.push({ name: "lib/arm64-v8a/libccbetagate.so", data: Buffer.from("ELF-BETA", "utf8"), method: 0 });
  }
  for (const e of extraEntries) {
    entries.push({
      name: e.name,
      data: Buffer.isBuffer(e.data) ? e.data : Buffer.from(e.data, "utf8"),
      method: 0,
    });
  }
  fs.writeFileSync(unsignedPath, writeZip(entries));
  signApk(unsignedPath, signedPath, [], keyPath);
  return signedPath;
}

/** 生成用于真实冒烟测试的极简 server.mjs 源码 */
function makeSmokeServerSource({ statusPayload, capsPayload }) {
  return [
    'import http from "node:http";',
    "const port = Number(process.env.CCAPP_PORT);",
    `const statusBody = ${JSON.stringify(statusPayload)};`,
    `const capsBody = ${JSON.stringify(capsPayload)};`,
    "const srv = http.createServer((req, res) => {",
    '  res.setHeader("content-type", "application/json");',
    '  if (req.url.startsWith("/api/status")) { res.end(JSON.stringify(statusBody)); return; }',
    '  if (req.url.startsWith("/api/commands")) { res.end(JSON.stringify({ commands: ["smoke-cmd", "user-cmd"] })); return; }',
    '  if (req.url.startsWith("/api/capabilities")) { res.end(JSON.stringify(capsBody)); return; }',
    "  res.statusCode = 404; res.end('{}');",
    "});",
    'srv.listen(port, "127.0.0.1");',
  ].join("\n");
}

function makeUnlockedSmokeEntries(serverSrc) {
  const srvBuf = Buffer.from(serverSrc, "utf8");
  const filesManifest = `${sha256Hex(srvBuf)} server.mjs\n`;
  return [
    { name: "assets/app/server.mjs", data: srvBuf },
    { name: "assets/app/FILES", data: Buffer.from(filesManifest, "utf8") },
  ];
}

// ── 1. 参数解析与完整 64 位证书指纹强约束 ──
test("release-gate: 默认强制完整 64 位正式证书指纹，拒绝畸形/置空指纹绕过", () => {
  const agy = parseReleaseGateArgs(["--engine=agy", "--verify-apks"]);
  assert.equal(agy.certSha256, DEFAULT_CERT_SHA256_BY_ENGINE.agy);
  assert.equal(agy.certSha256.length, 64);

  const codex = parseReleaseGateArgs(["--engine=codex", "--verify-apks"]);
  assert.equal(codex.certSha256, DEFAULT_CERT_SHA256_BY_ENGINE.codex);
  assert.equal(codex.certSha256.length, 64);

  assert.throws(() => parseReleaseGateArgs(["--engine=agy", "--cert-sha256="]), /非法 --cert-sha256/);
  assert.throws(() => parseReleaseGateArgs(["--engine=agy", "--cert-sha256=5417d75989db"]), /非法 --cert-sha256/);
  assert.throws(() => parseReleaseGateArgs(["--engine=agy", "--cert-prefix="]), /非法 --cert-prefix/);
  assert.throws(() => parseReleaseGateArgs(["--engine=agy", "--cert-prefix=dead"]), /非法 --cert-prefix/);
});

// ── 2. 接口 engine 字段缺失直接失败（严禁默认值掩盖）──
test("release-gate: validateEndpointEngine 对缺失、空串或错误 engine 一律直接失败", () => {
  assert.equal(validateEndpointEngine({ ok: true, engine: "antigravity" }, "agy", "GET /api/status"), "antigravity");
  assert.equal(validateEndpointEngine({ ok: true, engine: "codex" }, "codex", "GET /api/capabilities"), "codex");

  for (const bad of [{}, { ok: true }, { engine: "" }, { engine: "   " }, { engine: null }, { engine: 123 }]) {
    assert.throws(
      () => validateEndpointEngine(bad, "agy", "GET /api/status"),
      /缺少必需字段 engine/,
      `缺失 engine 必须报错: ${JSON.stringify(bad)}`,
    );
  }
  assert.throws(
    () => validateEndpointEngine({ ok: true, engine: "codex" }, "agy", "GET /api/status"),
    /返回 engine=codex，期望 antigravity/,
  );
  assert.throws(
    () => validateEndpointEngine({ ok: true, engine: "antigravity" }, "codex", "GET /api/capabilities"),
    /返回 engine=antigravity，期望 codex/,
  );
});

// ── 3. 真实 apksigner 验签：损坏包、错误证书、同前缀假指纹、缺 apksigner、开源无 BetaGate 强约束 ──
test("release-gate: 实跑 apksigner 拒绝篡改包与错证书，强制开源零 BetaGate 并禁用 --locked36/--locked28", () => {
  withTempDir("rg-real-apk-", (dir) => {
    const apksignerBin = ensureApksignerBin(dir);
    const apksignerArgs = apksignerBin ? [`--apksigner=${apksignerBin}`] : [];
    const keyA = generateKeyJson(dir, "keyA", "Test Signer A");
    const keyB = generateKeyJson(dir, "keyB", "Test Signer B");
    assert.notEqual(keyA.sha256, keyB.sha256);

    const lockedDex = ["Lha/chi/neo/MainActivity;", "Lha/chi/neo/betagate/BetaGateImpl;"];
    const unlockedDex = ["Lha/chi/neo/MainActivity;"];

    // 3a. 合法开源 Codnexture APK（keyA 签名）
    const openCodex = buildSignedApk(dir, "codnexture-open-36.apk", keyA.keyPath, {
      dexStrings: unlockedDex,
      extraEntries: [{ name: "assets/app/server.mjs", data: "export const marker = 'OPEN-PAYLOAD-V1';" }],
    });
    const okMeta = verifyApkArtifact({
      apkPath: openCodex,
      key: "unlocked36",
      engine: "codex",
      locked: false,
      certSha256: keyA.sha256,
      apksignerBin,
      aapt2Bin: "/nonexistent-aapt2",
      rootDir: ROOT,
    });
    assert.equal(okMeta.sha256, keyA.sha256);
    assert.equal(okMeta.locked, false);

    // 3b. 篡改/损坏包（签完名后改写载荷 1 字节）：apksigner 必须拒绝
    const tamperedPath = path.join(dir, "codnexture-tampered.apk");
    const tamperedBuf = Buffer.from(fs.readFileSync(openCodex));
    const needle = Buffer.from("OPEN-PAYLOAD-V1", "utf8");
    const pos = tamperedBuf.indexOf(needle);
    assert.ok(pos > 0, "测试 APK 应含明文定位串以便精准篡改载荷");
    tamperedBuf[pos] ^= 0x01;
    fs.writeFileSync(tamperedPath, tamperedBuf);
    assert.throws(
      () => verifyApkArtifact({
        apkPath: tamperedPath,
        key: "unlocked36",
        engine: "codex",
        locked: false,
        certSha256: keyA.sha256,
        apksignerBin,
        aapt2Bin: "/nonexistent-aapt2",
        rootDir: ROOT,
      }),
      /apksigner 验签失败/,
    );

    // 3c. 错误证书与“同 12 位前缀但后 52 位不同”的完整指纹失配均必拒绝
    const openKeyB = buildSignedApk(dir, "codnexture-open-keyB.apk", keyB.keyPath, {
      dexStrings: unlockedDex,
      extraEntries: [{ name: "assets/app/server.mjs", data: "export const marker = 'OPEN-PAYLOAD-B';" }],
    });
    assert.throws(
      () => verifyApkArtifact({
        apkPath: openKeyB,
        key: "unlocked36",
        engine: "codex",
        locked: false,
        certSha256: keyA.sha256,
        apksignerBin,
        aapt2Bin: "/nonexistent-aapt2",
        rootDir: ROOT,
      }),
      /完整 SHA-256.*不匹配预期指纹/,
    );
    const fakeSamePrefix = keyA.sha256.slice(0, 12) + (keyA.sha256.endsWith("0") ? "1" : "0").repeat(52);
    assert.throws(
      () => verifyApkArtifact({
        apkPath: openCodex,
        key: "unlocked36",
        engine: "codex",
        locked: false,
        certSha256: fakeSamePrefix,
        apksignerBin,
        aapt2Bin: "/nonexistent-aapt2",
        rootDir: ROOT,
      }),
      /完整 SHA-256.*不匹配预期指纹/,
    );

    // 3d. apksigner 缺失时必须 fail-closed
    assert.throws(
      () => verifyApkArtifact({
        apkPath: openCodex,
        key: "unlocked36",
        engine: "codex",
        locked: false,
        certSha256: keyA.sha256,
        apksignerBin: "/nonexistent/apksigner-bin",
        aapt2Bin: "/nonexistent-aapt2",
        rootDir: ROOT,
      }),
      /apksigner 不可用或执行失败/,
    );

    // 3e. 开源版强制零 BetaGate：含 BetaGateImpl / libccbetagate.so / .cnx 一律拒绝，且 CLI 禁止 --locked36
    const pollutedBetaApk = buildSignedApk(dir, "codnexture-beta-polluted.apk", keyA.keyPath, {
      dexStrings: lockedDex,
      includeBetaSo: true,
      extraEntries: [{ name: "assets/app/server.mjs.cnx", data: "ENCRYPTED-PAYLOAD-V1" }],
    });
    assert.throws(
      () => verifyApkArtifact({
        apkPath: pollutedBetaApk,
        key: "unlocked36",
        engine: "codex",
        locked: false,
        certSha256: keyA.sha256,
        apksignerBin,
        aapt2Bin: "/nonexistent-aapt2",
        rootDir: ROOT,
      }),
      /开源隔离校验失败/,
    );
    for (const eng of ["agy", "codex"]) {
      const lockedCli = spawnSync(
        process.execPath,
        [GATE_BIN, `--engine=${eng}`, "--verify-apks", ...apksignerArgs, `--cert-sha256=${keyA.sha256}`, "--aapt2=/nonexistent-aapt2", `--locked36=${pollutedBetaApk}`],
        { cwd: ROOT, encoding: "utf8" },
      );
      assert.equal(lockedCli.status, 1);
      assert.match(lockedCli.stderr, /禁止使用 --locked36 \/ --locked28/);
    }

    // 同批次两包使用不同签名证书：拒绝
    const mixedCertCli = spawnSync(
      process.execPath,
      [GATE_BIN, "--engine=codex", "--verify-apks", ...apksignerArgs, `--cert-prefix=${keyA.sha256.slice(0, 12)}`, "--aapt2=/nonexistent-aapt2", `--unlocked36=${openCodex}`, `--unlocked28=${openKeyB}`],
      { cwd: ROOT, encoding: "utf8" },
    );
    assert.equal(mixedCertCli.status, 1);
  });
});

// ── 4. 真实无锁包网关真启冒烟：/api/status 与 /api/capabilities 缺 engine 必须失败，完整返回才通过 ──
test("release-gate: 实跑真启冒烟测试拦截缺 engine 的 /api/status 与 /api/capabilities，完整返回则 smoke=PASSED", () => {
  withTempDir("rg-live-smoke-", (dir) => {
    const apksignerBin = ensureApksignerBin(dir);
    const apksignerArgs = apksignerBin ? [`--apksigner=${apksignerBin}`] : [];
    const key = generateKeyJson(dir, "smokeKey", "Smoke Signer");
    const dex = ["Lha/chi/neo/MainActivity;"];

    // 4a. /api/status 缺失 engine -> 必失败
    const apkMissingStatusEngine = buildSignedApk(dir, "hachineo-no-status-engine.apk", key.keyPath, {
      pkg: "ha.chi.neo",
      dexStrings: dex,
      extraEntries: makeUnlockedSmokeEntries(makeSmokeServerSource({
        statusPayload: { ok: true },
        capsPayload: { engine: "antigravity", slashCommands: ["smoke-cmd", "user-cmd"] },
      })),
    });
    const rMissingStatus = spawnSync(
      process.execPath,
      [GATE_BIN, "--engine=agy", "--verify-apks", ...apksignerArgs, `--cert-sha256=${key.sha256}`, "--aapt2=/nonexistent-aapt2", `--apk36=${apkMissingStatusEngine}`],
      { cwd: ROOT, encoding: "utf8" },
    );
    assert.equal(rMissingStatus.status, 1);
    assert.match(rMissingStatus.stderr, /GET \/api\/status 缺少必需字段 engine/);

    // 4b. /api/capabilities 缺失 engine -> 必失败
    const apkMissingCapsEngine = buildSignedApk(dir, "hachineo-no-caps-engine.apk", key.keyPath, {
      pkg: "ha.chi.neo",
      dexStrings: dex,
      extraEntries: makeUnlockedSmokeEntries(makeSmokeServerSource({
        statusPayload: { ok: true, engine: "antigravity" },
        capsPayload: { slashCommands: ["smoke-cmd", "user-cmd"] },
      })),
    });
    const rMissingCaps = spawnSync(
      process.execPath,
      [GATE_BIN, "--engine=agy", "--verify-apks", ...apksignerArgs, `--cert-sha256=${key.sha256}`, "--aapt2=/nonexistent-aapt2", `--apk36=${apkMissingCapsEngine}`],
      { cwd: ROOT, encoding: "utf8" },
    );
    assert.equal(rMissingCaps.status, 1);
    assert.match(rMissingCaps.stderr, /GET \/api\/capabilities 缺少必需字段 engine/);

    // 4c. /api/status 与 /api/capabilities 均返回匹配 engine -> 完整通过并标 smoke=PASSED
    const apkGood = buildSignedApk(dir, "hachineo-good-smoke.apk", key.keyPath, {
      pkg: "ha.chi.neo",
      dexStrings: dex,
      extraEntries: makeUnlockedSmokeEntries(makeSmokeServerSource({
        statusPayload: { ok: true, engine: "antigravity" },
        capsPayload: { engine: "antigravity", slashCommands: ["smoke-cmd", "user-cmd"] },
      })),
    });
    const rGood = spawnSync(
      process.execPath,
      [GATE_BIN, "--engine=agy", "--verify-apks", ...apksignerArgs, `--cert-sha256=${key.sha256}`, "--aapt2=/nonexistent-aapt2", `--apk36=${apkGood}`],
      { cwd: ROOT, encoding: "utf8" },
    );
    assert.equal(rGood.status, 0, `${rGood.stdout}\n${rGood.stderr}`);
    assert.match(rGood.stdout, /smoke=PASSED/);
    assert.doesNotMatch(rGood.stdout, /SKIPPED/);
  });
});

// ── 5. ship.mjs 引擎防漂移与强制接线 release-gate.mjs --verify-apks ──
test("ship.mjs: 已验旧引擎状态改以另一引擎续跑 --publish 必须拦停作废 verify，且 verify 阶段强制接入开源 release-gate", () => {
  withTempDir("ship-enginemode-", (tmp) => {
    const root = path.join(tmp, "repo");
    const home = path.join(tmp, "home");
    fs.mkdirSync(path.join(root, "scripts"), { recursive: true });
    fs.mkdirSync(path.join(root, "dist"), { recursive: true });
    fs.copyFileSync(path.join(ROOT, "scripts/ship.mjs"), path.join(root, "scripts/ship.mjs"));
    fs.copyFileSync(path.join(ROOT, "scripts/version-order.mjs"), path.join(root, "scripts/version-order.mjs"));
    fs.copyFileSync(path.join(ROOT, "scripts/release-manifest.mjs"), path.join(root, "scripts/release-manifest.mjs"));
    fs.writeFileSync(path.join(root, ".gitignore"), "dist/\n");
    const git = (...a) => execFileSync("git", ["-c", "user.name=t", "-c", "user.email=t@t", ...a], {
      cwd: root,
      encoding: "utf8",
    }).trim();
    git("init", "-q", "-b", "main");
    git("add", "-A");
    git("commit", "-qm", "base");

    const ver = "9.9.7";
    const apk = path.join(root, "dist/codnexture.apk");
    const apk36 = path.join(root, "dist/codnexture-36.apk");
    fs.writeFileSync(apk, "C28");
    fs.writeFileSync(apk36, "C36");

    const stateDir = path.join(home, ".work/ship", `${ver}-codex`);
    fs.mkdirSync(stateDir, { recursive: true });
    const at = new Date().toISOString();
    const stateFile = path.join(stateDir, "state.json");
    fs.writeFileSync(stateFile, JSON.stringify({
      ver,
      engine: "codex",
      verifyEngine: "agy",
      verifyLockMode: "unlocked",
      done: { preflight: at, bump: at, changelog: at, commit: at, build: at, verify: at },
      head: git("rev-parse", "HEAD"),
      sha: sha256Hex(fs.readFileSync(apk)),
      size: fs.statSync(apk).size,
      sha36: sha256Hex(fs.readFileSync(apk36)),
      size36: fs.statSync(apk36).size,
    }));

    const res = spawnSync(
      process.execPath,
      [path.join(root, "scripts/ship.mjs"), ver, "--engine=codex", "--publish"],
      {
        cwd: root,
        encoding: "utf8",
        env: { ...process.env, HOME: home },
      },
    );
    assert.equal(res.status, 1);
    assert.match(res.stderr, /引擎变了/);
    assert.equal(JSON.parse(fs.readFileSync(stateFile, "utf8")).done.verify, undefined);
  });

  const shipSrc = fs.readFileSync(path.join(ROOT, "scripts/ship.mjs"), "utf8");
  assert.match(shipSrc, /scripts\/release-gate\.mjs/);
  assert.match(shipSrc, /--verify-apks/);
  assert.match(shipSrc, /--unlocked36=\$\{APK36\}/);
  assert.doesNotMatch(shipSrc, /--locked36/);
});
