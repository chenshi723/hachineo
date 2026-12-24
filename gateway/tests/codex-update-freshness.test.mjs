import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { after, test } from "node:test";
import zlib from "node:zlib";

const tmpBase = process.env.CCAPP_TMP || process.env.TMPDIR || os.tmpdir();
fs.mkdirSync(tmpBase, { recursive: true });
const tmpRoot = fs.mkdtempSync(path.join(tmpBase, "codex-freshness-test-"));
if (process.env.CCAPP_TEST !== "1") {
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(tmpRoot, "home");
  process.env.CCAPP_WORKSPACE = path.join(tmpRoot, "ws");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}

const { CFG } = await import("../gw/config.mjs");
const { _devsideForTest } = await import("../gw/devside.mjs");
const inst = await import("../gw/install-codex.mjs");
const { bindEnginePorts, isEnginePortsBound } = await import("../gw/engine-port.mjs");
const { bindCodexEnginePorts } = await import("../gw/engine-codex-adapter.mjs");

after(() => {
  try { _devsideForTest.clearVersionCache(); } catch { /* 清理缓存忽略 */ }
  try { bindEnginePorts(null); } catch { /* 清理端口绑定忽略 */ }
  try { fs.rmSync(tmpRoot, { recursive: true, force: true }); } catch { /* 临时目录清理忽略 */ }
});

function sha256Hex(buf) {
  return crypto.createHash("sha256").update(buf).digest("hex");
}

function makeAlignedElf64(size = 32768, seed = 0x31) {
  const buf = Buffer.alloc(size, seed);
  buf[0] = 0x7f; buf[1] = 0x45; buf[2] = 0x4c; buf[3] = 0x46;
  buf[4] = 2; buf[5] = 1; buf[6] = 1;
  buf.writeUInt16LE(2, 16);
  buf.writeUInt16LE(183, 18);
  buf.writeBigUInt64LE(64n, 32);
  buf.writeUInt16LE(56, 54);
  buf.writeUInt16LE(1, 56);
  buf.writeUInt32LE(1, 64);
  buf.writeBigUInt64LE(16384n, 64 + 48);
  return buf;
}

function canonicalPayload(obj) {
  const keys = Object.keys(obj).filter((k) => k !== "signature" && k !== "sig").sort();
  const out = {};
  for (const k of keys) out[k] = obj[k];
  return Buffer.from(JSON.stringify(out), "utf8");
}

function makeSignedManifest(kp, version, elf, zst) {
  const m = {
    version,
    tag: version,
    codex_version: `codex-cli ${version.replace(/^rust-v/, "")}`,
    asset: "codex-aarch64-unknown-linux-musl.zst",
    raw_filename: "codex-aarch64-unknown-linux-musl",
    sha256Zst: sha256Hex(zst),
    sha256Bin: sha256Hex(elf),
    sizeZst: zst.length,
    sizeBin: elf.length,
    built_at: "2026-12-20T00:00:00Z",
  };
  m.signature = crypto.sign(null, canonicalPayload(m), kp.privateKey).toString("base64");
  return m;
}

test("F08: 本地已装 + 远端断网/超时/无效清单/无版本/恢复，绝不假报本地为最新或续鲜 lastVerifiedAt，且 AGY 与 Codex 分开缓存", async (t) => {
  const kp = crypto.generateKeyPairSync("ed25519");
  const pubPem = kp.publicKey.export({ type: "spki", format: "pem" }).toString();
  const elf1 = makeAlignedElf64(32768, 0x31);
  const zst1 = zlib.zstdCompressSync(elf1);
  const m178 = makeSignedManifest(kp, "rust-v0.178.0", elf1, zst1);
  const m179 = makeSignedManifest(kp, "rust-v0.179.0", elf1, zst1);

  let mode = "ok_178";
  const pendingSockets = new Set();
  const srv = http.createServer((req, res) => {
    if (req.url === "/codex-aarch64-unknown-linux-musl.zst") {
      res.writeHead(200, { "content-length": String(zst1.length) });
      res.end(zst1);
      return;
    }
    if (req.url === "/manifest.json") {
      if (mode === "ok_178") {
        res.writeHead(200, { "content-type": "application/json", connection: "close" });
        res.end(JSON.stringify(m178));
        return;
      }
      if (mode === "ok_179") {
        res.writeHead(200, { "content-type": "application/json", connection: "close" });
        res.end(JSON.stringify(m179));
        return;
      }
      if (mode === "bad_sig") {
        res.writeHead(200, { "content-type": "application/json", connection: "close" });
        res.end(JSON.stringify({ ...m179, signature: Buffer.alloc(64, 9).toString("base64") }));
        return;
      }
      if (mode === "invalid_json") {
        res.writeHead(200, { "content-type": "application/json", connection: "close" });
        res.end("{not-json");
        return;
      }
      if (mode === "no_release") {
        res.writeHead(404, { "content-type": "text/plain", connection: "close" });
        res.end("not found");
        return;
      }
      if (mode === "timeout") {
        pendingSockets.add(res);
        res.once("close", () => pendingSockets.delete(res));
        return; // 故意挂起触发超时
      }
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((r) => srv.listen(0, "127.0.0.1", r));
  const baseUrl = `http://127.0.0.1:${srv.address().port}`;
  t.after(async () => {
    for (const r of pendingSockets) try { r.destroy(); } catch { /* 清理挂起连接忽略 */ }
    _devsideForTest.clearVersionCache();
    bindEnginePorts(null);
    srv.closeAllConnections?.();
    await new Promise((r) => srv.close(r));
    fs.rmSync(path.join(CFG.home, ".codnexture"), { recursive: true, force: true });
  });

  // 先真实安装本地 Codex 0.178.0 到 CFG.home
  await inst.installCodexBinary({
    home: CFG.home,
    releaseBase: baseUrl,
    allowLoopback: true,
    publicKeyPem: pubPem,
    require16k: true,
  });

  if (isEnginePortsBound()) bindEnginePorts(null);
  bindCodexEnginePorts();
  _devsideForTest.clearVersionCache();

  const fetchOpts = { allowLoopback: true, publicKeyPem: pubPem, requireSignature: true, idleTimeoutMs: 250 };

  // 1) 正常远端校验通过（已是 0.178.0）
  const rOk = await _devsideForTest.claudeVersions(true, { urls: [`${baseUrl}/manifest.json`], fetchOpts });
  assert.equal(rOk.installed, "0.178.0");
  assert.equal(rOk.remoteStatus, "verified");
  assert.equal(rOk.latestVerified, "0.178.0");
  assert.equal(rOk.latest, "0.178.0");
  assert.equal(rOk.errorKind, "");
  assert.ok(rOk.checkedAt > 0 && rOk.lastVerifiedAt > 0);
  const firstVerifiedAt = rOk.lastVerifiedAt;

  // 2) 断网（拒绝连接）-> 本地可用，更新检查失败；绝不把本地假报为 latest；lastVerifiedAt 保持不变
  await new Promise((r) => setTimeout(r, 15));
  const rOffline = await _devsideForTest.claudeVersions(true, { urls: ["http://127.0.0.1:1/manifest.json"], fetchOpts });
  assert.equal(rOffline.installed, "0.178.0");
  assert.equal(rOffline.localUsable, true);
  assert.equal(rOffline.remoteStatus, "network_error");
  assert.equal(rOffline.errorKind, "network");
  assert.equal(rOffline.latest, "", "断网时绝不可把本地版本假报为 latest");
  assert.equal(rOffline.latestVerified, "0.178.0");
  assert.equal(rOffline.lastVerifiedAt, firstVerifiedAt, "断网绝不可续鲜 lastVerifiedAt");
  assert.ok(rOffline.checkedAt > firstVerifiedAt);
  assert.match(rOffline.statusText || rOffline.message || "", /本地可用，更新检查失败/);

  // 3) 超时 -> timeout，绝不缓存失败结果
  mode = "timeout";
  const rTimeout = await _devsideForTest.claudeVersions(true, { urls: [`${baseUrl}/manifest.json`], fetchOpts: { ...fetchOpts, idleTimeoutMs: 120 } });
  assert.equal(rTimeout.installed, "0.178.0");
  assert.equal(rTimeout.remoteStatus, "timeout");
  assert.equal(rTimeout.errorKind, "timeout");
  assert.equal(rTimeout.lastVerifiedAt, firstVerifiedAt);
  for (const r of pendingSockets) try { r.destroy(); } catch { /* 清理超时请求忽略 */ }

  // 4) 坏签名 / 非法清单 -> invalid_manifest，保留 lastVerifiedAt
  mode = "bad_sig";
  const rBadSig = await _devsideForTest.claudeVersions(true, { urls: [`${baseUrl}/manifest.json`], fetchOpts });
  assert.equal(rBadSig.remoteStatus, "invalid_manifest");
  assert.equal(rBadSig.errorKind, "signature_invalid");
  assert.equal(rBadSig.latest, "");
  assert.equal(rBadSig.lastVerifiedAt, firstVerifiedAt);

  mode = "invalid_json";
  const rBadJson = await _devsideForTest.claudeVersions(true, { urls: [`${baseUrl}/manifest.json`], fetchOpts });
  assert.equal(rBadJson.remoteStatus, "invalid_manifest");
  assert.equal(rBadJson.errorKind, "invalid_manifest");
  assert.equal(rBadJson.lastVerifiedAt, firstVerifiedAt);

  // 5) 无发布版本（404）-> no_release，绝不把本地假报为最新
  mode = "no_release";
  const rNoRel = await _devsideForTest.claudeVersions(true, { urls: [`${baseUrl}/manifest.json`], fetchOpts });
  assert.equal(rNoRel.remoteStatus, "no_release");
  assert.equal(rNoRel.errorKind, "no_release");
  assert.equal(rNoRel.latest, "");
  assert.equal(rNoRel.lastVerifiedAt, firstVerifiedAt);

  // 6) 远端恢复并发布 0.179.0 -> 非强制调用也能立即恢复（未复用错误缓存），状态变为 update_available 且刷新 lastVerifiedAt
  mode = "ok_179";
  await new Promise((r) => setTimeout(r, 15));
  const rRecovered = await _devsideForTest.claudeVersions(false, { urls: [`${baseUrl}/manifest.json`], fetchOpts });
  assert.equal(rRecovered.remoteStatus, "update_available");
  assert.equal(rRecovered.latestVerified, "0.179.0");
  assert.equal(rRecovered.latest, "0.179.0");
  assert.equal(rRecovered.errorKind, "");
  assert.ok(rRecovered.lastVerifiedAt > firstVerifiedAt);

  // 7) AGY 与 Codex 必须分开缓存：切回 AGY 绝不能命中 Codex 的 0.179.0 缓存
  bindEnginePorts(null);
  const agyRes = await _devsideForTest.claudeVersions(false, { agyManifestUrl: "http://127.0.0.1:1/android_arm64.json" });
  assert.notEqual(agyRes.latestVerified, "0.179.0", "AGY 与 Codex 必须分开缓存，不得互串");
  assert.notEqual(agyRes.remoteStatus, "update_available");
});

test("B2: 同版本不同 sha256 重建必须报 update_available (sameVersionRebuild=true)，且仅 full 校验通过才报 localUsable=true", async (t) => {
  const kp = crypto.generateKeyPairSync("ed25519");
  const pubPem = kp.publicKey.export({ type: "spki", format: "pem" }).toString();
  const elfA = makeAlignedElf64(32768, 0x31);
  const zstA = zlib.zstdCompressSync(elfA);
  const elfB = makeAlignedElf64(32768, 0x42);
  const zstB = zlib.zstdCompressSync(elfB);
  const m178A = makeSignedManifest(kp, "rust-v0.178.0", elfA, zstA);
  const m178B = makeSignedManifest(kp, "rust-v0.178.0", elfB, zstB);

  let mode = "serve_A";
  const srv = http.createServer((req, res) => {
    if (req.url === "/codex-aarch64-unknown-linux-musl.zst") {
      const z = mode === "serve_B" ? zstB : zstA;
      res.writeHead(200, { "content-length": String(z.length) });
      res.end(z);
      return;
    }
    if (req.url === "/manifest.json") {
      if (mode === "no_release") {
        res.writeHead(404, { "content-type": "text/plain", connection: "close" });
        res.end("not found");
        return;
      }
      const m = mode === "serve_B" ? m178B : m178A;
      res.writeHead(200, { "content-type": "application/json", connection: "close" });
      res.end(JSON.stringify(m));
      return;
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((r) => srv.listen(0, "127.0.0.1", r));
  const baseUrl = `http://127.0.0.1:${srv.address().port}`;
  t.after(async () => {
    _devsideForTest.clearVersionCache();
    bindEnginePorts(null);
    srv.closeAllConnections?.();
    await new Promise((r) => srv.close(r));
    fs.rmSync(path.join(CFG.home, ".codnexture"), { recursive: true, force: true });
  });

  // 1) 安装构建 A (0.178.0)
  await inst.installCodexBinary({
    home: CFG.home,
    releaseBase: baseUrl,
    allowLoopback: true,
    publicKeyPem: pubPem,
    require16k: true,
  });

  if (isEnginePortsBound()) bindEnginePorts(null);
  bindCodexEnginePorts();
  _devsideForTest.clearVersionCache();
  const fetchOpts = { allowLoopback: true, publicKeyPem: pubPem, requireSignature: true, idleTimeoutMs: 500 };

  const rSame = await _devsideForTest.claudeVersions(true, { urls: [`${baseUrl}/manifest.json`], fetchOpts });
  assert.equal(rSame.remoteStatus, "verified");
  assert.equal(rSame.sameVersionRebuild, false);
  assert.equal(rSame.localUsable, true);
  const verifiedAtA = rSame.lastVerifiedAt;

  // 2) 远端发布同显示版本 0.178.0 但不同 sha256Bin 的修复构建 B -> 必须报 update_available + sameVersionRebuild=true
  mode = "serve_B";
  const rRebuild = await _devsideForTest.claudeVersions(true, { urls: [`${baseUrl}/manifest.json`], fetchOpts });
  assert.equal(rRebuild.installed, "0.178.0");
  assert.equal(rRebuild.latest, "0.178.0");
  assert.equal(rRebuild.localUsable, true);
  assert.equal(rRebuild.remoteStatus, "update_available");
  assert.equal(rRebuild.sameVersionRebuild, true);
  assert.equal(rRebuild.installedDigest, sha256Hex(elfA));
  assert.equal(rRebuild.latestDigest, sha256Hex(elfB));

  // 3) 升级安装构建 B 后再查 -> verified, sameVersionRebuild=false
  await inst.installCodexBinary({
    home: CFG.home,
    releaseBase: baseUrl,
    allowLoopback: true,
    publicKeyPem: pubPem,
    require16k: true,
  });
  const rAfterRebuild = await _devsideForTest.claudeVersions(true, { urls: [`${baseUrl}/manifest.json`], fetchOpts });
  assert.equal(rAfterRebuild.remoteStatus, "verified");
  assert.equal(rAfterRebuild.sameVersionRebuild, false);
  assert.equal(rAfterRebuild.localUsable, true);
  assert.equal(rAfterRebuild.installedDigest, sha256Hex(elfB));

  // 4) 篡改二进制尾部字节：fs.existsSync=true 且 quick 校验仍通过，但 full 校验失败 -> 绝不能报 localUsable=true！
  const resolved = inst.resolveCodexGeneration({ home: CFG.home });
  const tampered = Buffer.from(elfB);
  tampered[tampered.length - 1] ^= 0xff;
  fs.writeFileSync(resolved.binaryPath, tampered);
  inst._resetCodexSealCacheForTest();

  const quickRes = inst.verifyCodexGeneration({ home: CFG.home, level: "quick", require16k: true });
  assert.equal(quickRes.ok, true, "仅破坏尾部字节时 quick 头检仍返回 ok");
  assert.equal(quickRes.level, "quick");
  assert.equal(_devsideForTest.isCodexLocalUsable(quickRes), false, "quick 结果绝不可判定 localUsable=true");
  assert.equal(
    _devsideForTest.buildUpdateFreshness({ installed: "0.178.0", localVerify: quickRes, remoteLatest: "0.178.0" }).localUsable,
    false,
    "buildUpdateFreshness 收到 quick 校验结果时必须保持 localUsable=false",
  );

  // 5) 损坏二进制 + 远端 404 (no_release) -> localUsable=false，绝不提示「本地可用」，且保留 lastVerifiedAt
  mode = "no_release";
  const rBrokenNoRel = await _devsideForTest.claudeVersions(true, { urls: [`${baseUrl}/manifest.json`], fetchOpts });
  assert.equal(rBrokenNoRel.localUsable, false, "full 校验失败时 localUsable 必须为 false");
  assert.equal(rBrokenNoRel.remoteStatus, "no_release");
  assert.equal(rBrokenNoRel.checkFailed, true);
  assert.equal(rBrokenNoRel.lastVerifiedAt, rAfterRebuild.lastVerifiedAt);
  assert.ok(rBrokenNoRel.lastVerifiedAt >= verifiedAtA);
  assert.equal((rBrokenNoRel.statusText || "").includes("本地可用"), false, "本地损坏时绝不可提示「本地可用」");
});
