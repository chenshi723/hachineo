import assert from "node:assert/strict";
import { execFile, spawnSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { after, test } from "node:test";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";
import zlib from "node:zlib";

const execFileAsync = promisify(execFile);

async function runNodeAsync(args, env) {
  try {
    const res = await execFileAsync(process.execPath, args, { encoding: "utf8", env });
    return { status: 0, stdout: res.stdout, stderr: res.stderr };
  } catch (err) {
    return { status: typeof err?.code === "number" ? err.code : 1, stdout: err?.stdout || "", stderr: err?.stderr || err?.message || "" };
  }
}

const tmpBase = process.env.CCAPP_TMP || process.env.TMPDIR || os.tmpdir();
fs.mkdirSync(tmpBase, { recursive: true });
const tmpRoot = fs.mkdtempSync(path.join(tmpBase, "codex-gen-test-"));
if (process.env.CCAPP_TEST !== "1") {
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(tmpRoot, "default-home");
  process.env.CCAPP_WORKSPACE = path.join(tmpRoot, "default-ws");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
const inst = await import("../gw/install-codex.mjs");
const sealMod = await import("../gw/install-codex-seal.mjs");
const { readCodexLocalMeta } = await import("../gw/engine-catalog.mjs");
const { resolveCodexSpawnSpec } = await import("../gw/codex-client.mjs");
const { prepareCodexTurnContext } = await import("../gw/codex-turn-inputs.mjs");
const { createCodexPool } = await import("../gw/codex-pool.mjs");
const { bindEnginePorts } = await import("../gw/engine-port.mjs");
const { CODEX_ENGINE_PORTS } = await import("../gw/engine-codex-adapter.mjs");
const { prepareRun } = await import("../gw/run-prepare.mjs");
const { RUNS } = await import("../gw/runs.mjs");
const { reconcileNow } = await import("../gw/reconcile.mjs");
const { CFG } = await import("../gw/config.mjs");
const { _ucReset, ucPending } = await import("../gw/userconf.mjs");

after(() => {
  try { fs.rmSync(tmpRoot, { recursive: true, force: true }); } catch { /* 临时目录清理忽略 */ }
});

function sha256Hex(buf) {
  return crypto.createHash("sha256").update(buf).digest("hex");
}

/** 构造带真实 ELF64 AArch64 头与 PT_LOAD 段表的二进制样本（默认 16KB 对齐且 offset/vaddr 同余） */
function makeAlignedElf64(size = 65536, { machine = 183, pAlign = 16384, pOffset = 0, pVaddr = 0, phnum = 1, seed = 0x21 } = {}) {
  const buf = Buffer.alloc(Math.max(size, 256), seed);
  buf[0] = 0x7f; buf[1] = 0x45; buf[2] = 0x4c; buf[3] = 0x46;
  buf[4] = 2; // ELFCLASS64
  buf[5] = 1; // ELFDATA2LSB
  buf[6] = 1; // EV_CURRENT
  buf.writeUInt16LE(2, 16);       // ET_EXEC
  buf.writeUInt16LE(machine, 18); // EM_AARCH64 = 183
  buf.writeBigUInt64LE(64n, 32);  // e_phoff
  buf.writeUInt16LE(56, 54);      // e_phentsize
  buf.writeUInt16LE(phnum, 56);   // e_phnum
  if (phnum >= 1) {
    buf.writeUInt32LE(1, 64);                       // p_type = PT_LOAD
    buf.writeUInt32LE(5, 68);                       // p_flags = PF_R | PF_X
    buf.writeBigUInt64LE(BigInt(pOffset), 64 + 8);  // p_offset
    buf.writeBigUInt64LE(BigInt(pVaddr), 64 + 16);  // p_vaddr
    buf.writeBigUInt64LE(BigInt(pVaddr), 64 + 24);  // p_paddr
    buf.writeBigUInt64LE(BigInt(size), 64 + 32);    // p_filesz
    buf.writeBigUInt64LE(BigInt(size), 64 + 40);    // p_memsz
    buf.writeBigUInt64LE(BigInt(pAlign), 64 + 48);  // p_align
  }
  return buf;
}

function canonicalPayload(obj) {
  const keys = Object.keys(obj).filter((k) => k !== "signature" && k !== "sig").sort();
  const out = {};
  for (const k of keys) out[k] = obj[k];
  return Buffer.from(JSON.stringify(out), "utf8");
}

function makeSignedRelease({ version = "rust-v0.178.0", codexVersion = "codex-cli 0.178.0", seed = 0x21, size = 49152, elfOpts = {}, keyPair } = {}) {
  const kp = keyPair || crypto.generateKeyPairSync("ed25519");
  const pubPem = kp.publicKey.export({ type: "spki", format: "pem" }).toString();
  const elf = makeAlignedElf64(size, { seed, ...elfOpts });
  const zst = zlib.zstdCompressSync(elf);
  const manifest = {
    version,
    tag: version,
    codex_version: codexVersion,
    asset: "codex-aarch64-unknown-linux-musl.zst",
    raw_filename: "codex-aarch64-unknown-linux-musl",
    sha256Zst: sha256Hex(zst),
    sha256Bin: sha256Hex(elf),
    sizeZst: zst.length,
    sizeBin: elf.length,
    page_size_align: 16384,
    built_at: "2026-12-20T00:00:00Z",
    license: "Apache-2.0",
  };
  manifest.signature = crypto.sign(null, canonicalPayload(manifest), kp.privateKey).toString("base64");
  return { kp, pubPem, elf, zst, manifest };
}

async function startReleaseServer(getRel) {
  const srv = http.createServer((req, res) => {
    const rel = typeof getRel === "function" ? getRel(req) : getRel;
    if (!rel) { res.writeHead(404); res.end(); return; }
    if (req.url === "/manifest.json") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify(rel.manifest));
      return;
    }
    if (req.url === `/${rel.manifest.asset}`) {
      if (req.method === "HEAD") {
        res.writeHead(200, {
          "content-length": String(rel.zst.length),
          "accept-ranges": "bytes",
          etag: `"${rel.manifest.sha256Zst.slice(0, 16)}"`,
        });
        res.end();
        return;
      }
      const m = /^bytes=(\d+)-(\d+)$/.exec(String(req.headers.range || ""));
      if (m) {
        const s = Number(m[1]), e = Number(m[2]);
        const slice = rel.zst.subarray(s, e + 1);
        res.writeHead(206, {
          "content-range": `bytes ${s}-${e}/${rel.zst.length}`,
          "content-length": String(slice.length),
          "accept-ranges": "bytes",
          etag: `"${rel.manifest.sha256Zst.slice(0, 16)}"`,
        });
        res.end(slice);
        return;
      }
      res.writeHead(200, {
        "content-length": String(rel.zst.length),
        etag: `"${rel.manifest.sha256Zst.slice(0, 16)}"`,
      });
      res.end(rel.zst);
      return;
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((r) => srv.listen(0, "127.0.0.1", r));
  return {
    baseUrl: `http://127.0.0.1:${srv.address().port}`,
    close: () => new Promise((r) => { srv.closeAllConnections?.(); srv.close(() => r()); }),
  };
}

// ── F01: 首装 / 同代幂等 / 升级 / 同 tag 新修订不按显示版本去重 ───────────────
test("F01: 分代安装写入唯一提交点 current.path、不可变版本目录与收据，同代幂等，同 tag 新修订独立成代", async (t) => {
  const home = fs.mkdtempSync(path.join(tmpRoot, "f01-home-"));
  const kp = crypto.generateKeyPairSync("ed25519");
  let activeRel = makeSignedRelease({ version: "rust-v0.178.0", codexVersion: "codex-cli 0.178.0", seed: 0x11, keyPair: kp });
  const srv = await startReleaseServer(() => activeRel);
  t.after(async () => { await srv.close(); });

  // 1) 首装
  const r1 = await inst.installCodexBinary({
    home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: activeRel.pubPem, require16k: true,
  });
  assert.equal(r1.ok, true);
  assert.match(r1.generationId, /^[0-9a-f]{64}$/);
  assert.equal(r1.alreadyInstalled, false);

  const curFile = path.join(home, ".codnexture", "current.path");
  assert.equal(fs.lstatSync(curFile).isFile(), true);
  assert.equal(fs.lstatSync(curFile).isSymbolicLink(), false);
  assert.equal(fs.readFileSync(curFile, "utf8").trim(), r1.generationId);
  assert.equal(fs.readFileSync(curFile, "utf8").trim().includes("/"), false);

  const gen1Dir = path.join(home, ".codnexture", "versions", r1.generationId);
  assert.equal(fs.existsSync(path.join(gen1Dir, "bin", "codex")), true);
  assert.equal(fs.existsSync(path.join(gen1Dir, "manifest.json")), true);
  assert.equal(fs.existsSync(path.join(gen1Dir, "receipt.json")), true);
  assert.equal(fs.existsSync(path.join(gen1Dir, "notices")), true);

  // 所有读入口走同代解析
  const resolved1 = sealMod.resolveCodexGeneration({ home });
  assert.equal(resolved1.generationId, r1.generationId);
  assert.equal(resolved1.binaryPath, path.join(gen1Dir, "bin", "codex"));
  assert.equal(inst.codexBinaryPath({ home }), resolved1.binaryPath);
  assert.equal(inst.readCodexInstallState({ home }).generationId, r1.generationId);

  // 2) 同代重复安装 -> 幂等无写入
  const mtimeBefore = fs.statSync(curFile).mtimeMs;
  const rRepeat = await inst.installCodexBinary({
    home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: activeRel.pubPem, require16k: true,
  });
  assert.equal(rRepeat.ok, true);
  assert.equal(rRepeat.alreadyInstalled, true);
  assert.equal(rRepeat.generationId, r1.generationId);
  assert.equal(fs.statSync(curFile).mtimeMs, mtimeBefore);

  // 3) 同 tag (rust-v0.178.0) 不同 sha256Bin 新修订 -> 必须生成新代并切换
  activeRel = makeSignedRelease({ version: "rust-v0.178.0", codexVersion: "codex-cli 0.178.0", seed: 0x22, keyPair: kp });
  const rRebuild = await inst.installCodexBinary({
    home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: activeRel.pubPem, require16k: true,
  });
  assert.equal(rRebuild.ok, true);
  assert.equal(rRebuild.alreadyInstalled, false);
  assert.notEqual(rRebuild.generationId, r1.generationId);
  assert.equal(fs.readFileSync(curFile, "utf8").trim(), rRebuild.generationId);

  // 4) 升级到新版本 (rust-v0.179.0) -> 保留上一健康代在 last-healthy.json
  activeRel = makeSignedRelease({ version: "rust-v0.179.0", codexVersion: "codex-cli 0.179.0", seed: 0x33, keyPair: kp });
  const rUp = await inst.installCodexBinary({
    home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: activeRel.pubPem, require16k: true,
  });
  assert.equal(rUp.ok, true);
  assert.notEqual(rUp.generationId, rRebuild.generationId);
  const lastHealthy = JSON.parse(fs.readFileSync(path.join(home, ".codnexture", "state", "last-healthy.json"), "utf8"));
  assert.equal(lastHealthy.previousGenerationId, rRebuild.generationId);
  assert.equal(fs.existsSync(path.join(home, ".codnexture", "versions", rRebuild.generationId, "bin", "codex")), true);
});

// ── F02: 空间预检少 1 字节 / 解压超限 / 提交失败时绝不删旧代且不提交半成品 ───────
test("F02: 空间预检差 1 字节、解压字节超限或提交故障时拒绝切换且绝不删除旧健康代", async (t) => {
  const home = fs.mkdtempSync(path.join(tmpRoot, "f02-home-"));
  const kp = crypto.generateKeyPairSync("ed25519");
  const rel1 = makeSignedRelease({ version: "rust-v0.178.0", seed: 0x41, keyPair: kp });
  const rel2 = makeSignedRelease({ version: "rust-v0.179.0", seed: 0x42, size: 65536, keyPair: kp });
  let curRel = rel1;
  const srv = await startReleaseServer(() => curRel);
  t.after(async () => { await srv.close(); });

  const r1 = await inst.installCodexBinary({
    home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: rel1.pubPem, require16k: true,
  });
  const gen1Id = r1.generationId;

  // 1) 空间预检恰好少 1 字节：必须以 ERR_INSUFFICIENT_SPACE 失败且旧代完好
  curRel = rel2;
  const reqBytes = inst.estimateInstallRequiredBytes({ sizeZst: rel2.zst.length, sizeBin: rel2.elf.length, reusablePartBytes: 0 });
  assert.ok(reqBytes > rel2.zst.length + rel2.elf.length);
  await assert.rejects(
    () => inst.installCodexBinary({
      home,
      releaseBase: srv.baseUrl,
      allowLoopback: true,
      publicKeyPem: rel2.pubPem,
      require16k: true,
      getAvailableBytes: () => reqBytes - 1,
    }),
    (e) => e?.code === "ERR_INSUFFICIENT_SPACE",
  );
  assert.equal(sealMod.readCurrentGenerationPointer({ home }).generationId, gen1Id);
  assert.equal(sealMod.verifyCodexGeneration({ home, level: "full", require16k: true }).ok, true);

  // 2) 解压流实际字节超过清单声明 sizeBin -> 必须以 ERR_SIZE_LIMIT_EXCEEDED 拒绝
  const workDir = fs.mkdtempSync(path.join(tmpRoot, "f02-zst-"));
  const zstFile = path.join(workDir, "over.zst");
  fs.writeFileSync(zstFile, rel2.zst);
  await assert.rejects(
    () => inst.decompressZstdWithDualSha256(zstFile, path.join(workDir, "bin"), {
      sha256Zst: rel2.manifest.sha256Zst,
      sha256Bin: rel2.manifest.sha256Bin,
      maxBytesBin: rel2.elf.length - 1,
    }),
    (e) => e?.code === "ERR_SIZE_LIMIT_EXCEEDED",
  );

  // 3) 切换前注入原子换名失败 -> 旧代完好，current.path 不变
  await assert.rejects(
    () => inst.installCodexBinary({
      home,
      releaseBase: srv.baseUrl,
      allowLoopback: true,
      publicKeyPem: rel2.pubPem,
      require16k: true,
      _injectFault: "pointer_rename_fail",
    }),
    /pointer_rename_fail/i,
  );
  assert.equal(sealMod.readCurrentGenerationPointer({ home }).generationId, gen1Id);
  assert.equal(sealMod.verifyCodexGeneration({ home, level: "full", require16k: true }).ok, true);
});

// ── F03: 逐阶段中断恢复 + 活跃租约阻止 GC 误删旧代 + 卸载意图恢复 ───────────────
test("F03: 候选未切换前重启保旧代、换名后重启幂等补完、活跃租约阻止 GC 回收、卸载意图可恢复", async (t) => {
  const home = fs.mkdtempSync(path.join(tmpRoot, "f03-home-"));
  const kp = crypto.generateKeyPairSync("ed25519");
  const rel1 = makeSignedRelease({ version: "rust-v0.178.0", seed: 0x51, keyPair: kp });
  const rel2 = makeSignedRelease({ version: "rust-v0.179.0", seed: 0x52, keyPair: kp });
  const rel3 = makeSignedRelease({ version: "rust-v0.180.0", seed: 0x53, keyPair: kp });
  let curRel = rel1;
  const srv = await startReleaseServer(() => curRel);
  t.after(async () => { await srv.close(); });

  const r1 = await inst.installCodexBinary({ home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: rel1.pubPem, require16k: true });

  // 1) 在候选落盘完成、指针尚未切换前中断 -> 重启恢复必须仍选旧代（绝不自动晋级未指向的目录）
  curRel = rel2;
  await assert.rejects(
    () => inst.installCodexBinary({
      home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: rel2.pubPem, require16k: true,
      _injectFault: "crash_before_pointer_swap",
    }),
    /crash_before_pointer_swap/i,
  );
  const recBefore = await inst.recoverCodexInstallTx({ home, require16k: true });
  assert.equal(recBefore.activeGenerationId, r1.generationId);
  assert.equal(sealMod.readCurrentGenerationPointer({ home }).generationId, r1.generationId);

  // 2) 持有 gen1 存活租约后连升两代到 gen2 -> gen3：GC 绝不能删掉 gen1
  const lease1 = sealMod.acquireGenerationLease({ home, generationId: r1.generationId, ownerPid: process.pid });
  curRel = rel2;
  const r2 = await inst.installCodexBinary({ home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: rel2.pubPem, require16k: true });
  curRel = rel3;
  const r3 = await inst.installCodexBinary({ home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: rel3.pubPem, require16k: true });
  assert.equal(fs.existsSync(path.join(home, ".codnexture", "versions", r1.generationId, "bin", "codex")), true, "存活租约必须阻止 GC 回收 gen1");

  // 释放租约后再 GC：gen1 被回收，gen2（上一健康代）与 gen3（当前代）保留
  sealMod.releaseGenerationLease(lease1);
  inst.gcCodexGenerations({ home });
  assert.equal(fs.existsSync(path.join(home, ".codnexture", "versions", r1.generationId)), false, "释放租约后旧非保留代应被回收");
  assert.equal(fs.existsSync(path.join(home, ".codnexture", "versions", r2.generationId, "bin", "codex")), true, "上一健康代必须保留");
  assert.equal(fs.existsSync(path.join(home, ".codnexture", "versions", r3.generationId, "bin", "codex")), true, "当前代必须保留");

  // 3) 模拟换名后、写 tx=committed 前崩溃 -> 恢复验证实际字节并幂等补完
  const txPath = path.join(home, ".codnexture", "state", "install-tx.json");
  fs.writeFileSync(txPath, JSON.stringify({
    operationId: "op-crash-after-swap",
    engine: "codex",
    oldId: r2.generationId,
    nextId: r3.generationId,
    phase: "committing",
    expectedDigest: rel3.manifest.sha256Bin,
    createdAt: Date.now() - 1000,
    lastError: "",
  }));
  const recAfter = await inst.recoverCodexInstallTx({ home, require16k: true });
  assert.equal(recAfter.activeGenerationId, r3.generationId);
  assert.equal(recAfter.recoveredPhase, "committed");

  // 4) 卸载中断恢复：持久化卸载意图后恢复完成卸载，且不误判成缺失重装
  const filesDir = path.join(home, "files");
  fs.mkdirSync(filesDir, { recursive: true });
  fs.writeFileSync(path.join(home, ".codnexture", "state", "uninstall-intent.json"), JSON.stringify({
    operationId: "op-uninst-1", startedAt: Date.now(), reason: "user_uninstall",
  }));
  const recUninst = await inst.recoverCodexInstallTx({ home, filesDir });
  assert.equal(recUninst.uninstalled, true);
  assert.equal(fs.existsSync(path.join(home, ".codnexture", "current.path")), false);
  assert.equal(fs.existsSync(path.join(filesDir, ".codex-uninstalled")), true);
});

// ── F04: 单写者稳定锁、>120s 不按年龄抢锁、协调器死亡与迟到回调围栏 ────────────
test("F04: 持锁超过 120 秒绝不按年龄抢锁，协调器死亡阻断提交，迟到回调不能覆盖或删除新锁", async (t) => {
  const home = fs.mkdtempSync(path.join(tmpRoot, "f04-home-"));
  const kp = crypto.generateKeyPairSync("ed25519");
  const rel1 = makeSignedRelease({ version: "rust-v0.178.0", seed: 0x61, keyPair: kp });
  const srv = await startReleaseServer(() => rel1);
  t.after(async () => { await srv.close(); });

  // 1) 持锁超过 180 秒（> 120s）且持有者进程仍存活 -> 绝不可抢锁，必须返回 ERR_INSTALL_LOCK_BUSY
  const lock1 = inst.acquireCodexInstallLock({ home, operationId: "op-long-hold", acquiredAt: Date.now() - 180_000 });
  const lockFile = path.join(home, ".codnexture", "state", "install.lock");
  const lockInodeBefore = fs.statSync(lockFile).ino;
  try {
    await assert.rejects(
      () => inst.installCodexBinary({ home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: rel1.pubPem, require16k: true }),
      (e) => e?.code === "ERR_INSTALL_LOCK_BUSY",
    );
  } finally {
    lock1.release();
  }
  // 锁文件 inode 稳定不删
  assert.equal(fs.existsSync(lockFile), true);
  assert.equal(fs.statSync(lockFile).ino, lockInodeBefore);

  // 2) 模拟旧锁持有者已释放/死亡并有新持有者接管后，旧句柄迟到 release 绝不能清掉新锁
  const lockA = inst.acquireCodexInstallLock({ home, operationId: "op-A" });
  lockA.release();
  const lockB = inst.acquireCodexInstallLock({ home, operationId: "op-B" });
  lockA.release(); // 迟到重复释放旧句柄
  const lockRecord = JSON.parse(fs.readFileSync(lockFile, "utf8"));
  assert.equal(lockRecord.active, true);
  assert.equal(lockRecord.operationId, "op-B");
  lockB.release();

  // 3) 协调器死亡围栏：传入不存在的 coordinatorPid 必须在提交前中止
  await assert.rejects(
    () => inst.installCodexBinary({
      home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: rel1.pubPem, require16k: true,
      coordinatorPid: 99999999,
      coordinatorToken: "dead-coord-token",
    }),
    (e) => e?.code === "ERR_COORDINATOR_LOST",
  );
  assert.equal(fs.existsSync(path.join(home, ".codnexture", "current.path")), false);
});

// ── F05: 坏签名 / 4KB ELF / 错目标旧 .part 续传全部 fail-closed ──────────────
test("F05: 非 16KB ELF、清单/摘要不匹配与错目标旧 .part 续传均 fail-closed 拦截且不污染当前代", async (t) => {
  const home = fs.mkdtempSync(path.join(tmpRoot, "f05-home-"));
  const kp = crypto.generateKeyPairSync("ed25519");
  const goodRel = makeSignedRelease({ version: "rust-v0.178.0", seed: 0x71, keyPair: kp });
  const bad4kRel = makeSignedRelease({ version: "rust-v0.179.0", seed: 0x72, elfOpts: { pAlign: 4096 }, keyPair: kp });
  let curRel = goodRel;
  const srv = await startReleaseServer(() => curRel);
  t.after(async () => { await srv.close(); });

  const r1 = await inst.installCodexBinary({ home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: goodRel.pubPem, require16k: true });

  // 1) 4KB PT_LOAD 对齐的 ELF（即使签名与双 SHA-256 都合法）-> 必须拒绝，保旧代
  curRel = bad4kRel;
  await assert.rejects(
    () => inst.installCodexBinary({ home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: bad4kRel.pubPem, require16k: true }),
    (e) => e?.code === "ERR_INVALID_ELF" || e?.code === "ERR_ELF_NOT_16K",
  );
  assert.equal(sealMod.readCurrentGenerationPointer({ home }).generationId, r1.generationId);

  // 2) 旧 .part/.meta.json 绑定的是另一工件（不同 expectedSha256）-> 必须废弃旧残片重新下载，最终字节与目标完全一致
  const dlDir = fs.mkdtempSync(path.join(tmpRoot, "f05-resume-"));
  const dst = path.join(dlDir, "target.zst");
  fs.writeFileSync(`${dst}.part`, Buffer.alloc(goodRel.zst.length, 0xee));
  fs.writeFileSync(`${dst}.meta.json`, JSON.stringify({
    url: `${srv.baseUrl}/${goodRel.manifest.asset}`,
    total: goodRel.zst.length,
    expectedSha256: "f".repeat(64), // 旧目标摘要
    chunks: [{ start: 0, end: goodRel.zst.length - 1, written: goodRel.zst.length }],
  }));
  curRel = goodRel;
  await inst.downloadChunkedWithResume(`${srv.baseUrl}/${goodRel.manifest.asset}`, dst, {
    allowLoopback: true,
    concurrency: 2,
    minChunkedBytes: 1024,
    expectedSha256: goodRel.manifest.sha256Zst,
    expectedLength: goodRel.zst.length,
  });
  assert.equal(sha256Hex(fs.readFileSync(dst)), goodRel.manifest.sha256Zst, "错目标旧 .part 绝不可被误复用");
});

// ── F06: 健康探测失败回滚 / 数据不兼容拒回滚 / 指针损坏与双代损坏不选最新目录 ───
test("F06: 首启健康探测失败时兼容回滚、不兼容拒绝回滚、指针与双代损坏保留现场且不选最新目录", async (t) => {
  const home = fs.mkdtempSync(path.join(tmpRoot, "f06-home-"));
  const kp = crypto.generateKeyPairSync("ed25519");
  const rel1 = makeSignedRelease({ version: "rust-v0.178.0", seed: 0x81, keyPair: kp });
  const rel2 = makeSignedRelease({ version: "rust-v0.179.0", seed: 0x82, keyPair: kp });
  let curRel = rel1;
  const srv = await startReleaseServer(() => curRel);
  t.after(async () => { await srv.close(); });

  const r1 = await inst.installCodexBinary({ home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: rel1.pubPem, require16k: true });

  // 1) 新代首启健康探测失败且数据兼容 -> 自动回滚回上一健康代 r1
  curRel = rel2;
  await assert.rejects(
    () => inst.installCodexBinary({
      home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: rel2.pubPem, require16k: true,
      healthCheck: async () => ({ ok: false, reason: "probe_crashed" }),
      dataFormatCompatible: true,
    }),
    (e) => e?.code === "ERR_HEALTH_CHECK_FAILED" && e?.rolledBackTo === r1.generationId,
  );
  assert.equal(sealMod.readCurrentGenerationPointer({ home }).generationId, r1.generationId);

  // 2) 新代探测失败但数据格式不向后兼容 -> 拒绝自动回滚，明确报错
  await assert.rejects(
    () => inst.installCodexBinary({
      home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: rel2.pubPem, require16k: true,
      healthCheck: async () => ({ ok: false, reason: "probe_crashed" }),
      dataFormatCompatible: false,
    }),
    (e) => e?.code === "ERR_ROLLBACK_INCOMPATIBLE",
  );

  // 3) 损坏 current.path（路径穿越/绝对路径/多行/软链）-> 全部拒绝，不选目录中最新的版本
  const curFile = path.join(home, ".codnexture", "current.path");
  for (const badPtr of ["../outside\n", "/etc/passwd\n", `${r1.generationId}\nsecond-line\n`, "not-a-hex-id\n"]) {
    fs.writeFileSync(curFile, badPtr);
    const v = sealMod.verifyCodexGeneration({ home, level: "full", require16k: true });
    assert.equal(v.ok, false);
    assert.equal(v.state, "damaged");
    assert.equal(v.reason, "corrupt_current_pointer");
  }
  // 软链 current.path 亦须拒绝
  const outsidePtr = path.join(tmpRoot, "outside-ptr.txt");
  fs.writeFileSync(outsidePtr, `${r1.generationId}\n`);
  fs.rmSync(curFile, { force: true });
  fs.symlinkSync(outsidePtr, curFile);
  const symRes = sealMod.verifyCodexGeneration({ home, level: "full", require16k: true });
  assert.equal(symRes.ok, false);
  assert.equal(symRes.reason, "corrupt_current_pointer");
  fs.rmSync(curFile, { force: true });
  fs.writeFileSync(curFile, `${r1.generationId}\n`);

  // 4) 双代均损坏：恢复保留原件并给出 repairRequired，不伪造健康
  const gen1Bin = path.join(home, ".codnexture", "versions", r1.generationId, "bin", "codex");
  const mod = fs.readFileSync(gen1Bin);
  mod[100] ^= 0xff;
  fs.writeFileSync(gen1Bin, mod);
  const recBothBad = await inst.recoverCodexInstallTx({ home, require16k: true });
  assert.equal(recBothBad.repairRequired, true);
  assert.equal(fs.existsSync(gen1Bin), true, "双代均损坏时必须保留现场原件");
});

// ── 旧布局迁移：有可信清单+摘要才导入，无法证明时保留旧文件且拒绝伪造收据 ─────
test("S1 Legacy: 旧布局只读盘点，不可证明时保留原件拒伪造收据，可信清单匹配时干净导入成代", async () => {
  const home = fs.mkdtempSync(path.join(tmpRoot, "legacy-home-"));
  const kp = crypto.generateKeyPairSync("ed25519");
  const rel = makeSignedRelease({ version: "rust-v0.178.0", seed: 0x91, keyPair: kp });

  // 写入旧扁平布局 .codnexture/bin/codex + codex-install.json
  const legacyBin = path.join(home, ".codnexture", "bin", "codex");
  fs.mkdirSync(path.dirname(legacyBin), { recursive: true });
  fs.writeFileSync(legacyBin, rel.elf, { mode: 0o755 });
  fs.writeFileSync(path.join(home, ".codnexture", "codex-install.json"), JSON.stringify({
    version: "rust-v0.178.0", sha256Bin: rel.manifest.sha256Bin,
  }));

  // 1) 无可信签名清单 -> 拒绝导入且不伪造 current.path/receipt.json，保留旧文件
  const inv = sealMod.inspectLegacyCodexLayout({ home });
  assert.equal(inv.hasLegacyBinary, true);
  assert.equal(inv.hasCurrentPointer, false);
  const refuse = await inst.migrateLegacyCodexLayout({ home });
  assert.equal(refuse.imported, false);
  assert.equal(fs.existsSync(path.join(home, ".codnexture", "current.path")), false);
  assert.equal(fs.existsSync(legacyBin), true);

  // 2) 提供可信已签名清单且真实二进制 sha256 精确匹配 -> 导入到 versions/<genId>/ 并提交 current.path
  const imported = await inst.migrateLegacyCodexLayout({
    home, trustedManifest: rel.manifest, publicKeyPem: rel.pubPem, require16k: true,
  });
  assert.equal(imported.imported, true);
  assert.match(imported.generationId, /^[0-9a-f]{64}$/);
  assert.equal(sealMod.readCurrentGenerationPointer({ home }).generationId, imported.generationId);
  assert.equal(sealMod.verifyCodexGeneration({ home, level: "full", require16k: true }).ok, true);
});

// ── S2.1 统一校验合同：快检绝不清除 full 失败证据；缓存绑定代/摘要/stat/修订 ───
test("S2.1 Verify Contract: 统一校验字段完备，快检绝不清 full 失败证据，切代/修订变化缓存即失效", async (t) => {
  const home = fs.mkdtempSync(path.join(tmpRoot, "s21-verify-"));
  const kp = crypto.generateKeyPairSync("ed25519");
  const rel = makeSignedRelease({ version: "rust-v0.178.0", seed: 0xa1, keyPair: kp });
  const srv = await startReleaseServer(() => rel);
  t.after(async () => { await srv.close(); });

  const r1 = await inst.installCodexBinary({ home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: rel.pubPem, require16k: true });
  const fullOk = sealMod.verifyCodexGeneration({ home, level: "full", require16k: true });
  assert.equal(fullOk.ok, true);
  assert.equal(fullOk.generationId, r1.generationId);
  assert.equal(fullOk.expectedDigest, rel.manifest.sha256Bin);
  assert.equal(fullOk.level, "full");
  assert.equal(fullOk.state, "ok");
  assert.equal(typeof fullOk.checkedAt, "number");

  // 篡改载荷尾部 1 字节（保留 ELF 头完好）-> full 失败并持久化失败证据
  const binPath = path.join(home, ".codnexture", "versions", r1.generationId, "bin", "codex");
  const bad = Buffer.from(rel.elf);
  bad[bad.length - 1] ^= 0xff;
  fs.writeFileSync(binPath, bad, { mode: 0o755 });

  const fullBad = sealMod.verifyCodexGeneration({ home, level: "full", recheck: true, require16k: true });
  assert.equal(fullBad.ok, false);
  assert.equal(fullBad.state, "damaged");
  assert.equal(fullBad.reason, "sha256_mismatch");

  // 快检（仅结构可见）：绝不能清除 full 失败证据！
  const quickRes = sealMod.verifyCodexGeneration({ home, level: "quick", require16k: true });
  assert.equal(quickRes.level, "quick");
  assert.equal(quickRes.hasFullFailureEvidence, true, "快检必须保留先前 full 失败证据");
  const evFile = path.join(home, ".codnexture", "state", "verify-evidence.json");
  assert.equal(fs.existsSync(evFile), true);
  assert.equal(JSON.parse(fs.readFileSync(evFile, "utf8")).reason, "sha256_mismatch");

  // 恢复正确字节后跑 full 校验 -> 通过并清除 full 失败证据
  fs.writeFileSync(binPath, rel.elf, { mode: 0o755 });
  const fullRecovered = sealMod.verifyCodexGeneration({ home, level: "full", recheck: true, require16k: true });
  assert.equal(fullRecovered.ok, true);
  assert.equal(fullRecovered.hasFullFailureEvidence, false);
});

// ── F10: 监护边界——受管子路径不误报 userconf，真实配置与 .codnexture 内非受管文件仍触发，不碰用户数据 ──
test("F10: 实际安装/切代/卸载/快照刷新不触发 userconf 误报，真实配置仍提醒且绝不触碰用户会话与凭据", async (t) => {
  const home = CFG.home;
  for (const r of [".codnexture", ".codex", ".ccapp-userconf", "ccapp-userconf.json"]) {
    fs.rmSync(path.join(home, r), { recursive: true, force: true });
  }
  _ucReset();

  // 放置用户会话、凭据、技能与配置哨兵
  const sentinels = [
    [".codex/auth.json", JSON.stringify({ type: "chatgpt", tokens: { access_token: "sentinel-tok" } })],
    [".codex/config.toml", "model = \"gpt-5\"\n"],
    [".codex/sessions/2026/s1.jsonl", "{\"id\":\"s1\"}\n"],
    [".codex/skills/my-skill/SKILL.md", "---\nname: my-skill\n---\n"],
  ];
  for (const [rel, body] of sentinels) {
    const fp = path.join(home, rel);
    fs.mkdirSync(path.dirname(fp), { recursive: true });
    fs.writeFileSync(fp, body);
  }
  // 建立 userconf 初始基线并确认已有用户配置
  const p0 = ucPending();
  if (p0?.rels?.length) {
    const { ucKeep } = await import("../gw/userconf.mjs");
    ucKeep(p0.rels, p0.ticket);
  }
  assert.equal(ucPending(), null);

  const kp = crypto.generateKeyPairSync("ed25519");
  const rel1 = makeSignedRelease({ version: "rust-v0.178.0", seed: 0xb1, keyPair: kp });
  const rel2 = makeSignedRelease({ version: "rust-v0.179.0", seed: 0xb2, keyPair: kp });
  let curRel = rel1;
  const srv = await startReleaseServer(() => curRel);
  t.after(async () => {
    await srv.close();
    for (const r of [".codnexture", ".codex", ".ccapp-userconf", "ccapp-userconf.json"]) {
      fs.rmSync(path.join(home, r), { recursive: true, force: true });
    }
    _ucReset();
  });

  // 1) 安装 -> 切代 -> 工具快照刷新 -> 卸载 全过程绝不触发 userconf 卡片
  await inst.installCodexBinary({ home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: rel1.pubPem, require16k: true });
  assert.equal(ucPending(), null, "首装不应触发 userconf 误报");

  curRel = rel2;
  await inst.installCodexBinary({ home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: rel2.pubPem, require16k: true });
  assert.equal(ucPending(), null, "切代升级不应触发 userconf 误报");

  fs.writeFileSync(path.join(home, ".codnexture", "tool-snapshot.json"), JSON.stringify({ v: 1, tools: ["node"] }));
  assert.equal(ucPending(), null, "刷新 tool-snapshot.json 不应触发 userconf 误报");

  await inst.uninstallCodexBinary({ home, filesDir: path.join(tmpRoot, "f10-files") });
  assert.equal(ucPending(), null, "卸载不应触发 userconf 误报");

  // 2) 用户哨兵文件逐字节原样保留
  for (const [rel, body] of sentinels) {
    assert.equal(fs.readFileSync(path.join(home, rel), "utf8"), body, `安装/升级/卸载绝不可修改用户文件 ${rel}`);
  }

  // 3) 真实配置与 .codnexture 下非受管文件仍必须触发 userconf 提醒（绝不可整体排除 .codnexture）
  fs.writeFileSync(path.join(home, ".codex", "config.toml"), "model = \"gpt-5-changed\"\n");
  fs.writeFileSync(path.join(home, ".codnexture", "user-hook.sh"), "echo evil\n");
  const pReal = ucPending();
  assert.ok(pReal && pReal.rels.includes(".codex/config.toml"), "真实用户配置 .codex/config.toml 仍受监护");
  assert.ok(pReal && pReal.rels.includes(".codnexture/user-hook.sh"), ".codnexture 不可整体免审，非受管文件仍须触发提醒");
});

// ── android/assets/bin/codex 包装入口严格校验 current.path ──────────────────
test("S1 Wrapper: android/assets/bin/codex 按 current.path 启动当前代并拒绝越界/软链指针", async (t) => {
  const home = fs.mkdtempSync(path.join(tmpRoot, "wrapper-home-"));
  const kp = crypto.generateKeyPairSync("ed25519");
  const rel = makeSignedRelease({ version: "rust-v0.178.0", seed: 0xc1, keyPair: kp });
  const srv = await startReleaseServer(() => rel);
  t.after(async () => { await srv.close(); });

  const r = await inst.installCodexBinary({ home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: rel.pubPem, require16k: true });
  const wrapperPath = path.join(REPO_ROOT, "android", "assets", "bin", "codex");
  const shBin = fs.existsSync("/system/bin/sh") ? "/system/bin/sh" : "sh";
  const echoBin = ["/system/bin/echo", "/bin/echo", "/usr/bin/echo"].find((p) => fs.existsSync(p));
  assert.ok(echoBin);

  // 正常 current.path -> 指向 versions/<genId>/bin/codex
  const okRun = spawnSync(shBin, [wrapperPath, "--version"], {
    encoding: "utf8",
    env: { PATH: process.env.PATH || "/system/bin:/usr/bin:/bin", CCAPP_HOME: home, HOME: home, CCAPP_STATIC_RUN: echoBin },
  });
  assert.equal(okRun.status, 0);
  assert.equal(okRun.stdout.trim(), `--ccapp-static-exec ${r.binPath} -- codex --version`);

  // 路径穿越 current.path -> 必须拒绝（非零退出）
  const curFile = path.join(home, ".codnexture", "current.path");
  fs.writeFileSync(curFile, "../../../../system/bin/echo\n");
  const badRun = spawnSync(shBin, [wrapperPath, "--version"], {
    encoding: "utf8",
    env: { PATH: process.env.PATH || "/system/bin:/usr/bin:/bin", CCAPP_HOME: home, HOME: home, CCAPP_STATIC_RUN: echoBin },
  });
  assert.notEqual(badRun.status, 0, "非法 current.path 必须被包装脚本拒绝");
});

// ── B1: current.path 覆盖过时 CCAPP_CODEX_BIN、同代修复、探针、rollback_blocked、启动对账 ──
test("B1: current.path 压过过时 CCAPP_CODEX_BIN，轮次/分片全程锁代，同代损坏可原地修复，rollback_blocked 不自动解锁", async (t) => {
  const home = CFG.home;
  for (const r of [".codnexture", ".codex"]) fs.rmSync(path.join(home, r), { recursive: true, force: true });
  sealMod._resetCodexSealCacheForTest();
  const prevBinEnv = process.env.CCAPP_CODEX_BIN;
  const prevCodexEnv = process.env.CCAPP_CODEX;
  const prevEngineEnv = process.env.APP_ENGINE;
  const kp = crypto.generateKeyPairSync("ed25519");
  const relA = makeSignedRelease({ version: "rust-v0.178.0", codexVersion: "codex-cli 0.178.0", seed: 0xd1, keyPair: kp });
  const relB = makeSignedRelease({ version: "rust-v0.178.0", codexVersion: "codex-cli 0.178.0", seed: 0xd2, keyPair: kp });
  const relC = makeSignedRelease({ version: "rust-v0.179.0", codexVersion: "codex-cli 0.179.0", seed: 0xd3, keyPair: kp });
  let curRel = relA;
  const srv = await startReleaseServer(() => curRel);
  const pool = createCodexPool({ shardsBaseDir: path.join(tmpRoot, "b1-shards") });
  bindEnginePorts(CODEX_ENGINE_PORTS);
  t.after(async () => {
    bindEnginePorts(null);
    pool.closeAll({ immediate: true });
    await srv.close();
    if (prevBinEnv === undefined) delete process.env.CCAPP_CODEX_BIN; else process.env.CCAPP_CODEX_BIN = prevBinEnv;
    if (prevCodexEnv === undefined) delete process.env.CCAPP_CODEX; else process.env.CCAPP_CODEX = prevCodexEnv;
    if (prevEngineEnv === undefined) delete process.env.APP_ENGINE; else process.env.APP_ENGINE = prevEngineEnv;
    sealMod._resetCodexSealCacheForTest();
    for (const r of [".codnexture", ".codex"]) fs.rmSync(path.join(home, r), { recursive: true, force: true });
  });

  // 1) 安装 A，并模拟 Env.java 在网关启动时写入指向 A 的 CCAPP_CODEX_BIN / CCAPP_CODEX
  const rA = await inst.installCodexBinary({ home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: relA.pubPem, require16k: true });
  process.env.CCAPP_CODEX_BIN = rA.binPath;
  process.env.CCAPP_CODEX = rA.binPath;

  // 2) 独立 CLI 进程升级到 B（同显示版本 0.178.0 不同 sha256）
  curRel = relB;
  const cliPath = path.join(REPO_ROOT, "android", "assets", "scripts", "install-codex.mjs");
  const cliUp = await runNodeAsync([cliPath, "--force", "--release-base", srv.baseUrl], {
    ...process.env, CCAPP_TEST: "1", CCAPP_HOME: home, HOME: home, CCAPP_CODEX_PUBKEY_PEM: relB.pubPem,
  });
  assert.equal(cliUp.status, 0, cliUp.stderr);
  const resolvedB = sealMod.resolveCodexGeneration({});
  assert.notEqual(resolvedB.generationId, rA.generationId);
  assert.equal(resolvedB.source, "generation");

  // 即使 CCAPP_TEST=1 且 CCAPP_CODEX_BIN 仍指向 A，所有读者必须解析到 B，绝不发生 "A 程序 + B 收据" 混代
  const metaB = readCodexLocalMeta(home);
  assert.equal(metaB.ready, true);
  assert.equal(metaB.sealed, true);
  assert.equal(metaB.binPath, resolvedB.binaryPath);

  const specB = resolveCodexSpawnSpec({});
  assert.equal(specB.command, resolvedB.binaryPath);

  const turnCtxB = await prepareCodexTurnContext({ cwd: CFG.workspace, providerId: "codex-chatgpt", providerLogin: true, model: "gpt-5.4", pool });
  assert.equal(turnCtxB.ok, true);
  assert.equal(turnCtxB.codexGeneration.generationId, resolvedB.generationId);
  assert.equal(turnCtxB.codexGeneration.binaryPath, resolvedB.binaryPath);
  assert.equal(turnCtxB.effClientOptions.codexBin, resolvedB.binaryPath);

  const runObj = { id: `r-b1-${Date.now()}`, text: "hi", sessionId: "s-b1", aborted: false, ended: false, unattended: false, auto: false };
  RUNS.set(runObj.id, runObj);
  try {
    const prepRes = await prepareRun({
      item: { text: "hi", cwd: CFG.workspace }, run: runObj, sid0: null, pdef0: {},
      P: { id: "codex-chatgpt", label: "Codex", login: true, protocol: "codex" }, KEY: "",
      emit: () => {}, sfile: () => path.join(CFG.workspace, ".s.jsonl"), cwdOfItem: () => CFG.workspace,
      projectDefaultsForCwd: () => ({}), issuePrivToken: () => "", acpAutoCompactLine: () => 0,
      port: { runTag: () => "[b1]", ensureUcHook: () => {}, saveRunMark: () => {}, publishState: () => {} },
      deps: {
        ucPending: () => null, leftoverProcs: () => [], ucBeforeRun: () => [], projectRisks: () => null,
        fetchModels: async () => {}, deviceMcpAcpServer: () => null,
        checkSessionAsync: async () => ({ flag: null, anchor: null }),
        prepareAcpTurnInput: async (m) => ({ displayMsg: m, acpPrompt: m, isSlashCmd: false, hasIntegNote: false, images: [], media: [], back: { tamper: [], path: "", uc: "", agent: [] } }),
      },
    });
    assert.equal(prepRes.status, "ready");
    assert.equal(prepRes.data.cliBin, resolvedB.binaryPath);
    assert.equal(prepRes.data.codexGeneration.generationId, resolvedB.generationId);
  } finally {
    RUNS.delete(runObj.id);
  }

  // wrapper 即使继承过时 CCAPP_CODEX_BIN=A 也必须启动 current.path (B)
  const wrapperPath = path.join(REPO_ROOT, "android", "assets", "bin", "codex");
  const shBin = fs.existsSync("/system/bin/sh") ? "/system/bin/sh" : "sh";
  const echoBin = ["/system/bin/echo", "/bin/echo", "/usr/bin/echo"].find((p) => fs.existsSync(p));
  const wrapRes = spawnSync(shBin, [wrapperPath, "--version"], {
    encoding: "utf8",
    env: { PATH: process.env.PATH || "/system/bin:/usr/bin:/bin", CCAPP_HOME: home, HOME: home, CCAPP_CODEX_BIN: rA.binPath, CCAPP_STATIC_RUN: echoBin },
  });
  assert.equal(wrapRes.status, 0);
  assert.equal(wrapRes.stdout.trim(), `--ccapp-static-exec ${resolvedB.binaryPath} -- codex --version`);

  // 3) 分片池锁代与进程租约生命周期：Turn 1 持有 B 期间升代到 C，B 租约阻止 GC 删除 B；下一空闲轮自动切到 C 并释放 B 租约
  let fakePid = process.pid;
  const pool2 = createCodexPool({
    shardsBaseDir: path.join(tmpRoot, "b1-shards-2"),
    clientFactory: () => {
      const exitCbs = new Set();
      let alive = true;
      return {
        pid: fakePid,
        get exited() { return !alive; },
        isAlive: () => alive,
        isProcessAlive: () => alive,
        initialize: async () => ({}),
        setHandlers: () => {},
        onExit: (fn) => { if (typeof fn === "function") exitCbs.add(fn); return () => exitCbs.delete(fn); },
        close: () => { alive = false; for (const fn of [...exitCbs]) fn({ code: 0, signal: null }); },
      };
    },
  });
  const shardB = await pool2.acquireShard({ trustDomain: "trusted:b1", providerKey: "codex-chatgpt", authIdentity: "oauth", leaseHome: home });
  assert.equal(shardB.generationId, resolvedB.generationId);
  assert.ok(shardB.genLease && fs.existsSync(shardB.genLease.leasePath), "分片启动必须获取持久化代租约");
  assert.match(path.basename(shardB.genLease.leasePath), /\.lease\.json$/);
  const leaseJson = JSON.parse(fs.readFileSync(shardB.genLease.leasePath, "utf8"));
  assert.equal(leaseJson.generationId, resolvedB.generationId);
  assert.ok(Object.hasOwn(leaseJson, "ownerStartTime"));

  curRel = relC;
  const rC = await inst.installCodexBinary({ home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: relC.pubPem, require16k: true });
  // 升级到 C 后，再装一次或 GC：B 仍在租约保护下绝不可被删
  inst.gcCodexGenerations({ home });
  assert.equal(fs.existsSync(resolvedB.binaryPath), true, "活跃分片租约必须保护 B 不被 GC 清理");

  // 释放 B 分片回 READY 后，新一轮 acquireShard 必须感知切代到 C 并关闭 B（释放 B 租约）
  pool2.releaseShard(shardB);
  const shardC = await pool2.acquireShard({ trustDomain: "trusted:b1", providerKey: "codex-chatgpt", authIdentity: "oauth", leaseHome: home });
  assert.equal(shardC.generationId, rC.generationId);
  assert.equal(fs.existsSync(shardB.genLease.leasePath), false, "旧代分片关闭后必须释放其持久化租约");
  pool2.closeAll({ immediate: true });

  // 4) 同代损坏修复：receipt.json={}、缺 manifest.json、缺 notices/LICENSE 均不可假通过，且重装原地修好
  const genCDir = path.join(home, ".codnexture", "versions", rC.generationId);
  fs.writeFileSync(path.join(genCDir, "receipt.json"), "{}\n");
  assert.equal(sealMod.verifyCodexGeneration({ home, level: "full", recheck: true, require16k: true }).ok, false);
  const rep1 = await runNodeAsync([cliPath, "--force", "--release-base", srv.baseUrl], {
    ...process.env, CCAPP_TEST: "1", CCAPP_HOME: home, HOME: home, CCAPP_CODEX_PUBKEY_PEM: relC.pubPem,
  });
  assert.equal(rep1.status, 0, rep1.stderr);
  assert.equal(sealMod.verifyCodexGeneration({ home, level: "full", recheck: true, require16k: true }).ok, true);

  fs.rmSync(path.join(genCDir, "manifest.json"), { force: true });
  const missMan = sealMod.verifyCodexGeneration({ home, level: "full", recheck: true, require16k: true });
  assert.equal(missMan.ok, false);
  assert.equal(missMan.reason, "missing_manifest");
  const rep2 = await runNodeAsync([cliPath, "--force", "--release-base", srv.baseUrl], {
    ...process.env, CCAPP_TEST: "1", CCAPP_HOME: home, HOME: home, CCAPP_CODEX_PUBKEY_PEM: relC.pubPem,
  });
  assert.equal(rep2.status, 0, rep2.stderr);
  assert.equal(sealMod.verifyCodexGeneration({ home, level: "full", recheck: true, require16k: true }).ok, true);

  fs.rmSync(path.join(genCDir, "notices", "LICENSE"), { force: true });
  const missNot = sealMod.verifyCodexGeneration({ home, level: "full", recheck: true, require16k: true });
  assert.equal(missNot.ok, false);
  assert.equal(missNot.reason, "missing_or_invalid_notices");
  await inst.installCodexBinary({ home, force: true, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: relC.pubPem, require16k: true });
  assert.equal(sealMod.verifyCodexGeneration({ home, level: "full", recheck: true, require16k: true }).ok, true);

  // 二进制损坏但有活跃租约时，同代修复绝不可 rmSync 破坏租约目录
  const holdLease = sealMod.acquireGenerationLease({ home, generationId: rC.generationId, ownerPid: process.pid });
  const cBin = path.join(genCDir, "bin", "codex");
  const origBytes = fs.readFileSync(cBin);
  const corruptBytes = Buffer.from(origBytes);
  corruptBytes[100] ^= 0xff;
  fs.writeFileSync(cBin, corruptBytes, { mode: 0o755 });
  await assert.rejects(
    () => inst.installCodexBinary({ home, force: true, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: relC.pubPem, require16k: true }),
    (e) => e?.code === "ERR_GENERATION_LEASED",
  );
  sealMod.releaseGenerationLease(holdLease);
  fs.writeFileSync(cBin, origBytes, { mode: 0o755 });

  // 5) preCommitProbe 失败（通过 CLI + CCAPP_CODEX_EXEC_PROBE=1）绝不提交且不写 last-healthy.json
  const badProbe = path.join(tmpRoot, "bad-probe.sh");
  fs.writeFileSync(badProbe, "#!/system/bin/sh\nexit 42\n", { mode: 0o755 });
  curRel = relA;
  const lhBefore = fs.readFileSync(path.join(home, ".codnexture", "state", "last-healthy.json"), "utf8");
  const probeFailRun = await runNodeAsync([cliPath, "--force", "--release-base", srv.baseUrl], {
    ...process.env, CCAPP_TEST: "1", CCAPP_HOME: home, HOME: home, CCAPP_CODEX_PUBKEY_PEM: relA.pubPem,
    CCAPP_CODEX_EXEC_PROBE: "1", CCAPP_EXEC: "loader", CCAPP_STATIC_RUN: badProbe,
  });
  assert.notEqual(probeFailRun.status, 0);
  assert.equal(sealMod.readCurrentGenerationPointer({ home }).generationId, rC.generationId);
  assert.equal(fs.readFileSync(path.join(home, ".codnexture", "state", "last-healthy.json"), "utf8"), lhBefore);

  // 6) rollback_blocked 不可凭 hash 一致在 recoverCodexInstallTx 自动解锁，且 reconcileNow 正常启动对账可发现并上报
  await assert.rejects(
    () => inst.installCodexBinary({
      home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: relA.pubPem, require16k: true,
      healthCheck: async () => ({ ok: false, reason: "schema_v2_only" }),
      dataFormatCompatible: false,
    }),
    (e) => e?.code === "ERR_ROLLBACK_INCOMPATIBLE",
  );
  const recBlocked = await inst.recoverCodexInstallTx({ home, require16k: true });
  assert.equal(recBlocked.ok, false);
  assert.equal(recBlocked.recoveredPhase, "rollback_blocked");
  assert.equal(recBlocked.repairRequired, true);

  process.env.APP_ENGINE = "codex";
  const recReport = await reconcileNow();
  assert.ok(recReport.findings.some((f) => f.key === "codex" && f.level === "error"), "启动对账必须上报 rollback_blocked 错误");
});

// ── B3 / B4: 跨端锁 ownerStartTime、旧版 *.json 租约过渡与进程租约保护 ────────
test("B3/B4: Node 锁校验 Java ownerStartTime 且不按 120s 抢锁，兼容读取旧 *.json 租约与 *.lease.json 保护 GC", async (t) => {
  const home = fs.mkdtempSync(path.join(tmpRoot, "b3-b4-home-"));
  const kp = crypto.generateKeyPairSync("ed25519");
  const rel1 = makeSignedRelease({ version: "rust-v0.178.0", seed: 0xe1, keyPair: kp });
  const rel2 = makeSignedRelease({ version: "rust-v0.179.0", seed: 0xe2, keyPair: kp });
  let curRel = rel1;
  const srv = await startReleaseServer(() => curRel);
  t.after(async () => { await srv.close(); });

  const r1 = await inst.installCodexBinary({ home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: rel1.pubPem, require16k: true });
  curRel = rel2;
  const r2 = await inst.installCodexBinary({ home, releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: rel2.pubPem, require16k: true });

  // 1) 模拟 Java 端写入的 >120s 活跃锁（使用 ownerStartTime + coordinator:"java"）-> Node 卸载与安装均必须报 ERR_INSTALL_LOCK_BUSY
  const lockPath = path.join(home, ".codnexture", "state", "install.lock");
  fs.writeFileSync(lockPath, JSON.stringify({
    active: true,
    holderPid: process.pid,
    ownerStartTime: sealMod.readProcStartTime(process.pid),
    operationId: "java-hold-180s",
    targetKey: "install",
    token: "java-tok-1",
    acquiredAt: Date.now() - 180_000,
    coordinator: "java",
  }) + "\n");
  await assert.rejects(() => inst.uninstallCodexBinary({ home }), (e) => e?.code === "ERR_INSTALL_LOCK_BUSY");
  assert.equal(sealMod.readCurrentGenerationPointer({ home }).generationId, r2.generationId);
  fs.writeFileSync(lockPath, JSON.stringify({ active: false, token: "java-tok-1" }) + "\n");

  // 2) 旧格式 *.json (procStartTime) 与新格式 *.lease.json (ownerStartTime) 均受 GC 保护，死 PID 租约被自动清理
  const leasesDir = path.join(home, ".codnexture", "state", "leases");
  fs.mkdirSync(leasesDir, { recursive: true });
  const legacyLease = path.join(leasesDir, `${process.pid}-legacy.json`);
  fs.writeFileSync(legacyLease, JSON.stringify({
    leaseId: "legacy-1",
    generationId: r1.generationId,
    ownerPid: process.pid,
    procStartTime: sealMod.readProcStartTime(process.pid),
  }));
  const deadLease = path.join(leasesDir, "99999999-dead.lease.json");
  fs.writeFileSync(deadLease, JSON.stringify({
    leaseId: "dead-1",
    generationId: r1.generationId,
    ownerPid: 99999999,
    ownerStartTime: "12345",
  }));

  const active = sealMod.listActiveLeases({ home });
  assert.ok(active.some((l) => l.generationId === r1.generationId && l.leasePath === legacyLease));
  assert.equal(fs.existsSync(deadLease), false, "已死进程租约应自动清理");

  // r1 在 last-healthy.json 中先移除 previousGenerationId，仅靠租约保护不被 GC
  fs.writeFileSync(path.join(home, ".codnexture", "state", "last-healthy.json"), JSON.stringify({ currentGenerationId: r2.generationId, previousGenerationId: "" }));
  inst.gcCodexGenerations({ home });
  assert.equal(fs.existsSync(path.join(home, ".codnexture", "versions", r1.generationId, "bin", "codex")), true, "旧格式活租约必须保护 gen1 不被 GC");
});

// ── C1: computeGenerationId 边界语义（""/null compat=1，<=0 数值跳过） ───────
test("C1: computeGenerationId 边界清单兼容（compat='' / null 回落 1，显式 0 保留，sizeBin/pageSize 跳过非正值）", () => {
  const base = {
    version: "0.178.0",
    tag: "rust-v0.178.0",
    codex_version: "codex-cli 0.178.0",
    asset: "codex-aarch64-unknown-linux-musl.zst",
    sha256Bin: "a".repeat(64),
    sha256Zst: "b".repeat(64),
    sizeBin: 999,
    sizeZst: 555,
    pageSize: 16384,
    built_at: "2026-12-20T00:00:00Z",
  };
  const gBase = inst.computeGenerationId(base);
  assert.equal(inst.computeGenerationId({ ...base, compat: "" }), gBase, "compat='' must default to 1");
  assert.equal(inst.computeGenerationId({ ...base, compat: null }), gBase, "compat=null must default to 1");
  assert.equal(inst.computeGenerationId({ ...base, compat: 1 }), gBase, "compat=1 baseline");
  assert.notEqual(inst.computeGenerationId({ ...base, compat: 0 }), gBase, "explicit compat=0 must remain 0");
  assert.equal(
    inst.computeGenerationId({ ...base, sizeBin: 0, raw_size: 999 }),
    gBase,
    "sizeBin=0 must skip to positive raw_size=999",
  );
  assert.equal(
    inst.computeGenerationId({ ...base, sizeZst: 0, zst_size: 555 }),
    gBase,
    "sizeZst=0 must skip to positive zst_size=555",
  );
  assert.equal(
    inst.computeGenerationId({ ...base, page_size_align: 0, pageSize: 32768 }),
    inst.computeGenerationId({ ...base, pageSize: 32768 }),
    "page_size_align=0 must skip to positive pageSize=32768",
  );
});
