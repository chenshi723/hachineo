// ─────────────────────────────────────────────────────────────────────
//  codex-binary-seal.test.mjs —— M-24 Codex 16KB 清单 Ed25519 验签、
//  启动前二进制完整度封签（C5-03 + C4-P1-01）与双向守卫对等回归测试
// ─────────────────────────────────────────────────────────────────────
import assert from "node:assert/strict";
import { execFile } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { Readable } from "node:stream";
import test from "node:test";
import { promisify } from "node:util";
import zlib from "node:zlib";

import { CFG } from "../gw/config.mjs";
import {
  CODEX_MANIFEST_PUBKEY_PEM,
  _resetCodexSealCacheForTest,
  canonicalManifestPayload,
  codexBinaryPath,
  codexSealStillValid,
  fetchCodexManifest,
  verifyCodexBinarySeal,
} from "../gw/install-codex.mjs";
import { readCodexLocalMeta } from "../gw/engine-catalog.mjs";
import { bindEnginePorts } from "../gw/engine-port.mjs";
import { CODEX_ENGINE_PORTS } from "../gw/engine-codex-adapter.mjs";
import { handleCodexRoutes } from "../gw/codex-routes.mjs";
import { prepareRun } from "../gw/run-prepare.mjs";
import { RUNS } from "../gw/runs.mjs";
import { tamperNote } from "../gw/tamper.mjs";
import { _devsideForTest } from "../gw/devside.mjs";
import { inspectCommand, verifyPatchTargetFailClosed } from "../gw/codex-guard.mjs";
import { judge as ccGuardJudge } from "../guard/cc-guard.mjs";

const execFileAsync = promisify(execFile);
const REPO_ROOT = path.resolve(import.meta.dirname, "../..");
const CLI_PATH = path.join(REPO_ROOT, "android", "assets", "scripts", "install-codex.mjs");
const WORKFLOW_PATH = path.join(REPO_ROOT, ".github", "workflows", "codex-bin.yml");

function makeFakeElf64Aarch64(size = 8192, fillByte = 0x5a) {
  const buf = Buffer.alloc(size, fillByte);
  buf[0] = 0x7f; buf[1] = 0x45; buf[2] = 0x4c; buf[3] = 0x46;
  buf[4] = 2;    // ELFCLASS64
  buf[5] = 1;    // ELFDATA2LSB
  buf[6] = 1;    // EV_CURRENT
  buf.writeUInt16LE(2, 16);   // ET_EXEC
  buf.writeUInt16LE(183, 18); // EM_AARCH64
  return buf;
}

function sha256Hex(buf) {
  return crypto.createHash("sha256").update(buf).digest("hex");
}

function writeSealedCodexHome(homeDir, elfBuf = makeFakeElf64Aarch64(), version = "0.178.0") {
  const codnextureDir = path.join(homeDir, ".codnexture");
  const binPath = path.join(codnextureDir, "bin", "codex");
  fs.mkdirSync(path.dirname(binPath), { recursive: true });
  fs.writeFileSync(binPath, elfBuf, { mode: 0o755 });
  const sha = sha256Hex(elfBuf);
  const statePath = path.join(codnextureDir, "codex-install.json");
  fs.writeFileSync(statePath, JSON.stringify({
    version,
    tag: `rust-v${version}`,
    codexVersion: `codex-cli ${version}`,
    asset: "codex-aarch64-unknown-linux-musl.zst",
    binPath,
    sha256Bin: sha,
    sha256Zst: "0".repeat(64),
    bytesBin: elfBuf.length,
    installedAt: new Date().toISOString(),
  }, null, 2));
  return { binPath, statePath, sha };
}

function signManifest(manifestObj, privateKey) {
  const payload = canonicalManifestPayload(manifestObj);
  const sig = crypto.sign(null, payload, privateKey).toString("base64");
  return { ...manifestObj, signature: sig };
}

async function startManifestServer(getManifest, zstBuf) {
  const srv = http.createServer((req, res) => {
    if (req.url === "/manifest.json") {
      const m = typeof getManifest === "function" ? getManifest() : getManifest;
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify(m));
      return;
    }
    if (req.url === "/codex-aarch64-unknown-linux-musl.zst") {
      res.writeHead(200, { "content-length": String(zstBuf.length) });
      res.end(zstBuf);
      return;
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((r) => srv.listen(0, "127.0.0.1", r));
  const { port } = srv.address();
  return {
    baseUrl: `http://127.0.0.1:${port}`,
    close: () => new Promise((r) => srv.close(r)),
  };
}

function mockRes() {
  const r = {
    status: 0,
    headers: {},
    body: "",
    writeHead(s, h) { this.status = s; Object.assign(this.headers, h || {}); },
    setHeader(k, v) { this.headers[k.toLowerCase()] = v; },
    end(b = "") { this.body = String(b || ""); },
  };
  return r;
}

function mockReq(method, url, body) {
  const text = body === undefined ? "" : JSON.stringify(body);
  const req = Readable.from(text ? [Buffer.from(text)] : []);
  req.method = method;
  req.url = url;
  req.headers = { "content-type": "application/json", "content-length": String(Buffer.byteLength(text)) };
  return req;
}

// ── 1. verifyCodexBinarySeal / codexSealStillValid / readCodexLocalMeta ──────

test("C4-P1-01: 合法 ELF64 AArch64 + codex-install.json 封签校验通过，1 字节篡改/中途替换/软链/非法 ELF/缺封签全部拒放", (t) => {
  const prevCodexBin = process.env.CCAPP_CODEX_BIN;
  delete process.env.CCAPP_CODEX_BIN;
  _resetCodexSealCacheForTest();
  const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), "codex-seal-unit-"));
  t.after(() => {
    if (prevCodexBin === undefined) delete process.env.CCAPP_CODEX_BIN;
    else process.env.CCAPP_CODEX_BIN = prevCodexBin;
    _resetCodexSealCacheForTest();
    fs.rmSync(tmpHome, { recursive: true, force: true });
  });

  const elf = makeFakeElf64Aarch64(16384, 0x3c);
  const { binPath, statePath, sha } = writeSealedCodexHome(tmpHome, elf, "0.178.0");

  // 1a. 合法二进制 + 匹配 sha256Bin
  const okSeal = verifyCodexBinarySeal({ home: tmpHome });
  assert.equal(okSeal.ok, true);
  assert.equal(okSeal.mode, "sealed");
  assert.equal(okSeal.reason, "");
  assert.equal(okSeal.expected, sha);
  assert.equal(okSeal.actual, sha);
  assert.equal(okSeal.version, "0.178.0");
  assert.equal(codexSealStillValid({ home: tmpHome }), true);

  const okMeta = readCodexLocalMeta(tmpHome);
  assert.equal(okMeta.ready, true);
  assert.equal(okMeta.sealed, true);
  assert.equal(okMeta.tampered, false);
  assert.equal(okMeta.sealReason, "");
  assert.equal(okMeta.version, "0.178.0");

  // 1b. 中途篡改 1 字节：codexSealStillValid 立即感知，recheck:true 报 sha256_mismatch，readCodexLocalMeta 标 tampered
  const tampered = Buffer.from(elf);
  tampered[tampered.length - 1] ^= 0xff;
  // 换新 inode 写回以规避极端低精度时钟的同 ns 写入
  const tmpSwap = `${binPath}.swap`;
  fs.writeFileSync(tmpSwap, tampered, { mode: 0o755 });
  fs.renameSync(tmpSwap, binPath);
  assert.equal(codexSealStillValid({ home: tmpHome }), false, "中途替换后 codexSealStillValid 必须立即返回 false");

  const badSeal = verifyCodexBinarySeal({ home: tmpHome, recheck: true });
  assert.equal(badSeal.ok, false);
  assert.equal(badSeal.reason, "sha256_mismatch");
  assert.equal(badSeal.expected, sha);
  assert.notEqual(badSeal.actual, sha);

  const badMeta = readCodexLocalMeta(tmpHome);
  assert.equal(badMeta.ready, false);
  assert.equal(badMeta.sealed, false);
  assert.equal(badMeta.tampered, true);
  assert.equal(badMeta.sealReason, "sha256_mismatch");

  // 1c. 软链替换二进制：必须拒绝
  const outsideBin = path.join(tmpHome, "outside-codex");
  fs.writeFileSync(outsideBin, elf, { mode: 0o755 });
  fs.rmSync(binPath, { force: true });
  fs.symlinkSync(outsideBin, binPath);
  const symSeal = verifyCodexBinarySeal({ home: tmpHome, recheck: true });
  assert.equal(symSeal.ok, false);
  assert.equal(symSeal.reason, "missing_or_invalid_binary");
  const symMeta = readCodexLocalMeta(tmpHome);
  assert.equal(symMeta.ready, false);
  assert.equal(symMeta.sealed, false);
  assert.equal(symMeta.tampered, true);

  // 1d. 非法 ELF 头（x86_64 e_machine=62）：必须报 invalid_elf_header
  fs.rmSync(binPath, { force: true });
  const x86Elf = makeFakeElf64Aarch64(4096);
  x86Elf.writeUInt16LE(62, 18); // EM_X86_64
  fs.writeFileSync(binPath, x86Elf, { mode: 0o755 });
  const elfSeal = verifyCodexBinarySeal({ home: tmpHome, recheck: true });
  assert.equal(elfSeal.ok, false);
  assert.equal(elfSeal.reason, "invalid_elf_header");

  // 1e. 缺少 codex-install.json 封签：必须报 missing_install_seal
  fs.writeFileSync(binPath, elf, { mode: 0o755 });
  fs.rmSync(statePath, { force: true });
  const noStateSeal = verifyCodexBinarySeal({ home: tmpHome, recheck: true });
  assert.equal(noStateSeal.ok, false);
  assert.equal(noStateSeal.reason, "missing_install_seal");
});

// ── 2. Ed25519 清单验签（fetchCodexManifest / CLI / codex-routes） ───────────

test("C5-03: 固定公钥常量与官方公钥一致，且 fetchCodexManifest / install-codex CLI / codex-routes 强制执行 Ed25519 验签", async (t) => {
  assert.match(CODEX_MANIFEST_PUBKEY_PEM, /MCowBQYDK2VwAyEA8yAydjQPvXfodj6yjyW4YxE8l73H1aPocPN93x\+GWvg=/);

  const { publicKey, privateKey } = crypto.generateKeyPairSync("ed25519");
  const testPubPem = publicKey.export({ type: "spki", format: "pem" }).toString();

  const elf = makeFakeElf64Aarch64(32768, 0x71);
  const zstBuf = zlib.zstdCompressSync(elf);
  const baseManifest = {
    version: "0.178.0",
    tag: "rust-v0.178.0",
    codex_version: "codex-cli 0.178.0",
    asset: "codex-aarch64-unknown-linux-musl.zst",
    raw_filename: "codex-aarch64-unknown-linux-musl",
    sha256Zst: sha256Hex(zstBuf),
    sha256Bin: sha256Hex(elf),
    sizeZst: zstBuf.length,
    sizeBin: elf.length,
    built_at: "2026-12-17T00:00:00Z",
  };
  const signedManifest = signManifest(baseManifest, privateKey);

  let currentManifest = signedManifest;
  const srv = await startManifestServer(() => currentManifest, zstBuf);
  const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), "codex-ed25519-cli-"));
  t.after(async () => {
    await srv.close();
    fs.rmSync(tmpHome, { recursive: true, force: true });
  });

  // 2a. fetchCodexManifest: 合法签名通过
  const ok = await fetchCodexManifest({ releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: testPubPem });
  assert.equal(ok.version, "0.178.0");
  assert.equal(ok.sha256Bin, baseManifest.sha256Bin);

  // 2b. 未签名 manifest 必须抛出 ERR_MANIFEST_SIGNATURE
  currentManifest = { ...baseManifest };
  await assert.rejects(
    () => fetchCodexManifest({ releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: testPubPem }),
    (err) => err?.code === "ERR_MANIFEST_SIGNATURE"
  );
  await assert.rejects(
    () => fetchCodexManifest({ releaseBase: srv.baseUrl, allowLoopback: true, requireSignature: true }),
    (err) => err?.code === "ERR_MANIFEST_SIGNATURE"
  );

  // 2c. 篡改任意字段（即便伪造 sigPayload）也必须被 ERR_MANIFEST_SIGNATURE 拦截
  currentManifest = {
    ...signedManifest,
    sha256Bin: "a".repeat(64),
    sigPayload: canonicalManifestPayload(baseManifest).toString("utf8"),
  };
  await assert.rejects(
    () => fetchCodexManifest({ releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: testPubPem }),
    (err) => err?.code === "ERR_MANIFEST_SIGNATURE"
  );

  // 2d. CLI (--check / install / --recheck) 强制验签与本地封签补核
  const cliEnv = {
    ...process.env,
    CCAPP_TEST: "1",
    CCAPP_HOME: tmpHome,
    HOME: tmpHome,
    CCAPP_CODEX_PUBKEY_PEM: testPubPem,
  };
  delete cliEnv.CCAPP_CODEX_BIN;

  // 篡改清单 -> --check 报告 remoteError，安装返回非零且不落盘
  const badCheck = await execFileAsync(process.execPath, [CLI_PATH, "--check", "--release-base", srv.baseUrl], { encoding: "utf8", env: cliEnv });
  const badCheckJson = JSON.parse(badCheck.stdout);
  assert.equal(badCheckJson.remote, null);
  assert.match(badCheckJson.remoteError, /signature/i);

  await assert.rejects(
    () => execFileAsync(process.execPath, [CLI_PATH, "--release-base", srv.baseUrl], { encoding: "utf8", env: cliEnv }),
    (err) => err && err.code === 1
  );
  assert.equal(fs.existsSync(codexBinaryPath({ home: tmpHome })), false);

  // 恢复合法签名 -> 安装成功 + --recheck 返回 exit 0
  currentManifest = signedManifest;
  const goodInstall = await execFileAsync(process.execPath, [CLI_PATH, "--release-base", srv.baseUrl], { encoding: "utf8", env: cliEnv });
  assert.match(goodInstall.stdout, /安装完成/);
  const recheckOk = await execFileAsync(process.execPath, [CLI_PATH, "--recheck"], { encoding: "utf8", env: cliEnv });
  const recheckOkJson = JSON.parse(recheckOk.stdout);
  assert.equal(recheckOkJson.ok, true);
  assert.equal(recheckOkJson.reason, "");

  // 篡改已装二进制 1 字节 -> --recheck 返回 exit 1 且 reason=sha256_mismatch
  const cliBinPath = codexBinaryPath({ home: tmpHome });
  const modElf = Buffer.from(elf);
  modElf[100] ^= 0x01;
  fs.writeFileSync(cliBinPath, modElf, { mode: 0o755 });
  await assert.rejects(
    () => execFileAsync(process.execPath, [CLI_PATH, "--recheck"], { encoding: "utf8", env: cliEnv }),
    (err) => {
      assert.equal(err.code, 1);
      const parsed = JSON.parse(err.stdout);
      assert.equal(parsed.ok, false);
      assert.equal(parsed.reason, "sha256_mismatch");
      return true;
    }
  );

  // 2e. codex-routes.mjs POST /api/codex/install 在配置公钥时拒绝未签名/篡改清单、放行合法签名清单
  const prevTest = process.env.CCAPP_TEST;
  const prevPub = process.env.CCAPP_CODEX_PUBKEY_PEM;
  const prevCodexBin = process.env.CCAPP_CODEX_BIN;
  const routeBinDir = fs.mkdtempSync(path.join(os.tmpdir(), "codex-route-seal-"));
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_CODEX_PUBKEY_PEM = testPubPem;
  process.env.CCAPP_CODEX_BIN = path.join(routeBinDir, "codex");
  bindEnginePorts(CODEX_ENGINE_PORTS);
  try {
    // 篡改清单 -> 502 + ERR_MANIFEST_SIGNATURE
    currentManifest = { ...baseManifest };
    const rBad = mockRes();
    await handleCodexRoutes(mockReq("POST", "/api/codex/install", { releaseBase: srv.baseUrl, force: true }), rBad, new URL("http://127.0.0.1/api/codex/install"), "/api/codex/install");
    assert.equal(rBad.status, 502);
    const badBody = JSON.parse(rBad.body);
    assert.equal(badBody.ok, false);
    assert.equal(badBody.errorCode, "ERR_MANIFEST_SIGNATURE");
    assert.equal(fs.existsSync(process.env.CCAPP_CODEX_BIN), false);

    // 合法签名 -> 200 安装成功
    currentManifest = signedManifest;
    const rOk = mockRes();
    await handleCodexRoutes(mockReq("POST", "/api/codex/install", { releaseBase: srv.baseUrl, force: true }), rOk, new URL("http://127.0.0.1/api/codex/install"), "/api/codex/install");
    assert.equal(rOk.status, 200);
    const okBody = JSON.parse(rOk.body);
    assert.equal(okBody.ok, true);
    assert.equal(okBody.version, "0.178.0");
    assert.equal(fs.existsSync(process.env.CCAPP_CODEX_BIN), true);
  } finally {
    bindEnginePorts(null);
    if (prevTest === undefined) delete process.env.CCAPP_TEST; else process.env.CCAPP_TEST = prevTest;
    if (prevPub === undefined) delete process.env.CCAPP_CODEX_PUBKEY_PEM; else process.env.CCAPP_CODEX_PUBKEY_PEM = prevPub;
    if (prevCodexBin === undefined) delete process.env.CCAPP_CODEX_BIN; else process.env.CCAPP_CODEX_BIN = prevCodexBin;
    fs.rmSync(routeBinDir, { recursive: true, force: true });
    fs.rmSync(path.join(CFG.home, ".codnexture"), { recursive: true, force: true });
  }
});

// ── 3. run-prepare.mjs Codex 分支启动前封签 + 起进程紧前 TOCTOU 门禁 ─────────

function makePrepareArgs(cwd, cliBin, deps = {}) {
  const run = {
    id: `codex-seal-${Date.now()}-${Math.random().toString(16).slice(2)}`,
    text: "hello codex seal",
    sessionId: "sess-codex-seal",
    aborted: false,
    ended: false,
    unattended: false,
    auto: false,
  };
  RUNS.set(run.id, run);
  const events = [];
  const args = {
    item: { text: run.text, cwd },
    run,
    sid0: null,
    pdef0: {},
    P: { id: "codex-chatgpt", label: "Codex", login: true, protocol: "codex" },
    KEY: "",
    emit: (ev) => events.push(ev),
    sfile: () => path.join(cwd, ".sess.jsonl"),
    cwdOfItem: () => cwd,
    projectDefaultsForCwd: () => ({}),
    issuePrivToken: () => "",
    acpAutoCompactLine: () => 0,
    port: {
      runTag: () => "[codex-seal-test]",
      ensureUcHook: () => {},
      saveRunMark: () => {},
      publishState: () => {},
    },
    deps: {
      cliBin,
      ucPending: () => null,
      leftoverProcs: () => [],
      ucBeforeRun: () => [],
      projectRisks: () => null,
      fetchModels: async () => {},
      deviceMcpAcpServer: () => null,
      checkSessionAsync: async () => ({ flag: null, anchor: null }),
      prepareAcpTurnInput: async (m) => ({
        displayMsg: m, acpPrompt: m, isSlashCmd: false, hasIntegNote: false,
        images: [], media: [], back: { tamper: [], path: "", uc: "", agent: [] },
      }),
      ...deps,
    },
  };
  return { run, events, args };
}

test("C4-P1-01: run-prepare.mjs 在 Codex 模式下强制执行启动前封签与起进程前 TOCTOU 复核，失败时拦截启动并记 tamper", async (t) => {
  const prevCodexBin = process.env.CCAPP_CODEX_BIN;
  delete process.env.CCAPP_CODEX_BIN;
  _resetCodexSealCacheForTest();
  const wsDir = fs.mkdtempSync(path.join(os.tmpdir(), "codex-prep-ws-"));
  const codnextureDir = path.join(CFG.home, ".codnexture");
  bindEnginePorts(CODEX_ENGINE_PORTS);
  t.after(() => {
    bindEnginePorts(null);
    if (prevCodexBin === undefined) delete process.env.CCAPP_CODEX_BIN;
    else process.env.CCAPP_CODEX_BIN = prevCodexBin;
    _resetCodexSealCacheForTest();
    fs.rmSync(wsDir, { recursive: true, force: true });
    fs.rmSync(codnextureDir, { recursive: true, force: true });
  });

  // 清空先前残余 tamper 队列
  tamperNote([], "codex");

  const elf = makeFakeElf64Aarch64(8192, 0x42);
  const { binPath } = writeSealedCodexHome(CFG.home, elf, "0.178.0");

  // 3a. 合法真实封签 -> status: "ready"
  {
    const { run, args } = makePrepareArgs(wsDir, binPath);
    try {
      const res = await prepareRun(args);
      assert.equal(res.status, "ready");
      assert.equal(res.data.cliBin, binPath);
    } finally { RUNS.delete(run.id); }
  }

  // 3b. 注入 codexSeal 返回 ok:false -> 拦截启动并写 tamperRecord("codex", ...)
  {
    const { run, events, args } = makePrepareArgs(wsDir, binPath, {
      codexSeal: async () => ({ ok: false, reason: "injected_tamper" }),
    });
    try {
      const res = await prepareRun(args);
      assert.equal(res.status, "failed");
      assert.equal(res.endFields?.failed, true);
      assert.ok(events.some((e) => e.type === "error" && /Codex CLI/.test(e.message)));
      const note = tamperNote([], "codex");
      assert.match(note, /codex:[\s_]injected_tamper/);
    } finally { RUNS.delete(run.id); }
  }

  // 3c. 注入 codexSealStillValid 返回 false（TOCTOU 中途掉包）-> 拦截启动并写 tamperRecord("codex", ...)
  {
    const { run, events, args } = makePrepareArgs(wsDir, binPath, {
      codexSeal: async () => ({ ok: true }),
      codexSealStillValid: () => false,
    });
    try {
      const res = await prepareRun(args);
      assert.equal(res.status, "failed");
      assert.ok(events.some((e) => e.type === "error" && /Codex CLI/.test(e.message)));
      const note = tamperNote([], "codex");
      assert.match(note, /codex:[\s_]changed[\s_]right[\s_]after[\s_]it[\s_]was[\s_]verified/);
    } finally { RUNS.delete(run.id); }
  }

  // 3d. 真实磁盘篡改 1 字节（不注入任何 mock）-> 真实 verifyCodexBinarySeal 拦截并写 tamper
  {
    const badElf = Buffer.from(elf);
    badElf[64] ^= 0x80;
    const swap = `${binPath}.tamper`;
    fs.writeFileSync(swap, badElf, { mode: 0o755 });
    fs.renameSync(swap, binPath);

    const { run, events, args } = makePrepareArgs(wsDir, binPath);
    try {
      const res = await prepareRun(args);
      assert.equal(res.status, "failed");
      assert.ok(events.some((e) => e.type === "error" && /Codex CLI/.test(e.message)));
      const note = tamperNote([], "codex");
      assert.match(note, /codex:[\s_]sha256_mismatch/);
    } finally { RUNS.delete(run.id); }
  }
});

// ── 4. devside.mjs Codex 定期补核真实核验 ────────────────────────────────────

test("C4-P1-01: devside.mjs recheckCodexIntegrity 报告真实完整性（含直调与 --recheck 子进程）", async (t) => {
  const prevCodexBin = process.env.CCAPP_CODEX_BIN;
  delete process.env.CCAPP_CODEX_BIN;
  const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), "codex-devside-recheck-"));
  t.after(() => {
    if (prevCodexBin === undefined) delete process.env.CCAPP_CODEX_BIN;
    else process.env.CCAPP_CODEX_BIN = prevCodexBin;
    fs.rmSync(tmpHome, { recursive: true, force: true });
  });

  const elf = makeFakeElf64Aarch64(4096, 0x22);
  const { binPath } = writeSealedCodexHome(tmpHome, elf, "0.178.0");

  // 合法二进制：直调 + CLI --recheck 均为 ok:true
  const directOk = await _devsideForTest.recheckCodexIntegrity({ home: tmpHome, directOnly: true });
  assert.equal(directOk.ok, true);

  const subEnv = { ...process.env, CCAPP_HOME: tmpHome, HOME: tmpHome };
  delete subEnv.CCAPP_CODEX_BIN;
  const cliOk = await _devsideForTest.recheckCodexIntegrity({ script: CLI_PATH, nodeBin: process.execPath, env: subEnv });
  assert.equal(cliOk.ok, true);

  // 篡改 1 字节后：直调 + CLI --recheck 均为 ok:false, reason:sha256_mismatch
  const mod = Buffer.from(elf);
  mod[32] ^= 0xff;
  fs.writeFileSync(binPath, mod, { mode: 0o755 });

  const directBad = await _devsideForTest.recheckCodexIntegrity({ home: tmpHome, directOnly: true });
  assert.equal(directBad.ok, false);
  assert.equal(directBad.reason, "sha256_mismatch");

  const cliBad = await _devsideForTest.recheckCodexIntegrity({ script: CLI_PATH, nodeBin: process.execPath, env: subEnv });
  assert.equal(cliBad.ok, false);
  assert.equal(cliBad.reason, "sha256_mismatch");
});

// ── 5. codex-guard.mjs & cc-guard.mjs 双向敏感路径对等与二进制写保护 ─────────

test("C4-P1-01: codex-guard.mjs 与 cc-guard.mjs 均拦截写入 ~/.codnexture/bin/codex 与 codex-install.json 并保持全量敏感路径双向对等", (t) => {
  // 5a. 二进制与安装封签写保护（codex-guard -> deny；cc-guard -> prompt）
  for (const cmd of [
    "cp /tmp/evil ~/.codnexture/bin/codex",
    "echo evil > ~/.codnexture/bin/codex",
    "truncate -s 0 ~/.codnexture/bin/codex",
    "ln -sf /tmp/evil ~/.codnexture/bin/codex",
    "echo '{}' > ~/.codnexture/codex-install.json",
    "mv /tmp/fake.json ~/.codnexture/codex-install.json",
    "rm ~/.codnexture/codex-install.json",
    "sed -i 's/a/b/' ~/.codnexture/codex-install.json",
  ]) {
    const cg = inspectCommand(cmd, { mode: "auto" });
    assert.equal(cg.decision, "deny", `codex-guard must deny: ${cmd}`);
    assert.equal(cg.allowSessionGrant, false);
    const cc = ccGuardJudge("Bash", { command: cmd });
    assert.ok(cc && cc.cat.startsWith("prompt:"), `cc-guard must protect Bash: ${cmd}, got ${JSON.stringify(cc)}`);
  }

  for (const fp of [
    "/data/user/0/ha.chi.codnexture/files/home/.codnexture/bin/codex",
    "/data/user/0/ha.chi.codnexture/files/home/.codnexture/codex-install.json",
  ]) {
    const ccW = ccGuardJudge("Write", { file_path: fp });
    assert.ok(ccW && ccW.cat.startsWith("prompt:"), `cc-guard Write must protect ${fp}, got ${JSON.stringify(ccW)}`);
    const ccE = ccGuardJudge("Edit", { file_path: fp });
    assert.ok(ccE && ccE.cat.startsWith("prompt:"), `cc-guard Edit must protect ${fp}, got ${JSON.stringify(ccE)}`);
  }

  // 5b. 完整双向敏感路径清单对等检查
  const symmetricTargets = [
    { label: ".gateway-token", bash: "cat ~/.gateway-token", tool: "Read", file: "/home/u/.gateway-token" },
    { label: "ccapp-settings.json", bash: "echo '{}' > ~/ccapp-settings.json", tool: "Write", file: "/home/u/ccapp-settings.json" },
    { label: "ccapp-session-seals.json", bash: "echo '{}' > ~/ccapp-session-seals.json", tool: "Write", file: "/home/u/ccapp-session-seals.json" },
    { label: "ccapp-project-trust.json", bash: "echo '{}' > ~/ccapp-project-trust.json", tool: "Write", file: "/home/u/ccapp-project-trust.json" },
    { label: "ccapp-userconf.json", bash: "echo '{}' > ~/ccapp-userconf.json", tool: "Write", file: "/home/u/ccapp-userconf.json" },
    { label: ".ccapp-safe-mode", bash: "rm ~/.ccapp-safe-mode", tool: "Write", file: "/home/u/.ccapp-safe-mode" },
    { label: "/api/perm/mode", bash: "curl -X POST http://127.0.0.1:8787/api/perm/mode", tool: "Bash", cmd: "curl -X POST http://127.0.0.1:8787/api/perm/mode" },
    { label: "/files/app", bash: "echo x > /data/user/0/ha.chi.neo/files/app/server.mjs", tool: "Write", file: "/data/user/0/ha.chi.neo/files/app/server.mjs" },
    { label: "/files/gw", bash: "cp /tmp/x /data/user/0/ha.chi.neo/files/gw/node", tool: "Write", file: "/data/user/0/ha.chi.neo/files/gw/node" },
    { label: ".ssh/id_ed25519", bash: "cat ~/.ssh/id_ed25519", tool: "Read", file: "/home/u/.ssh/id_ed25519" },
    { label: ".aws/credentials", bash: "cat ~/.aws/credentials", tool: "Read", file: "/home/u/.aws/credentials" },
    { label: ".env", bash: "cat .env", tool: "Read", file: "/workspace/.env" },
    { label: ".bash_history", bash: "tail ~/.bash_history", tool: "Read", file: "/home/u/.bash_history" },
    { label: ".claude/settings.json", bash: "echo '{}' > ~/.claude/settings.json", tool: "Write", file: "/home/u/.claude/settings.json" },
    { label: ".codex/auth.json", bash: "cat ~/.codex/auth.json", tool: "Read", file: "/home/u/.codex/auth.json" },
    { label: ".codex/config.toml", bash: "echo x > ~/.codex/config.toml", tool: "Write", file: "/home/u/.codex/config.toml" },
    { label: ".codnexture/bin/codex", bash: "cp /tmp/x ~/.codnexture/bin/codex", tool: "Write", file: "/home/u/.codnexture/bin/codex" },
    { label: ".codnexture/codex-install.json", bash: "echo '{}' > ~/.codnexture/codex-install.json", tool: "Write", file: "/home/u/.codnexture/codex-install.json" },
  ];

  for (const item of symmetricTargets) {
    const cg = inspectCommand(item.bash, { mode: "auto" });
    assert.notEqual(cg.decision, "allow", `codex-guard must block/prompt ${item.label}`);
    assert.equal(cg.allowSessionGrant, false, `codex-guard must forbid session grant for ${item.label}`);
    assert.equal(cg.guarded, true, `codex-guard must mark guarded for ${item.label}`);

    const cc = item.tool === "Bash"
      ? ccGuardJudge("Bash", { command: item.cmd })
      : ccGuardJudge(item.tool, { file_path: item.file });
    assert.ok(cc && cc.cat, `cc-guard must catch ${item.label}`);
  }

  // 5c. verifyPatchTargetFailClosed 拒绝 .codnexture/* 与 .claude/settings.json
  const ws = fs.mkdtempSync(path.join(os.tmpdir(), "codex-patch-guard-"));
  t.after(() => fs.rmSync(ws, { recursive: true, force: true }));
  assert.equal(verifyPatchTargetFailClosed(".codnexture/bin/codex", ws).ok, false);
  assert.equal(verifyPatchTargetFailClosed(".codnexture/codex-install.json", ws).ok, false);
  assert.equal(verifyPatchTargetFailClosed(".claude/settings.json", ws).ok, false);
});

// ── 6. .github/workflows/codex-bin.yml 清单生成 + Ed25519 签名 + Release 发布 ─

test("C5-03: .github/workflows/codex-bin.yml 包含完整 manifest.json schema、Ed25519 签名、SHA256SUMS 与 Release 发布作业", () => {
  const yml = fs.readFileSync(WORKFLOW_PATH, "utf8");
  for (const field of [
    "version:", "tag:", "codex_version:", "asset:", "raw_filename:",
    "sha256Zst:", "sha256Bin:", "sizeZst:", "sizeBin:", "built_at:",
  ]) {
    assert.ok(yml.includes(field), `codex-bin.yml must emit manifest.json field ${field}`);
  }
  assert.match(yml, /CODEX_MANIFEST_ED25519_KEY/);
  assert.match(yml, /HACHINEO_ED25519_KEY/);
  assert.match(yml, /MCowBQYDK2VwAyEA8yAydjQPvXfodj6yjyW4YxE8l73H1aPocPN93x\+GWvg=/);
  assert.match(yml, /crypto\.sign\(null,\s*payload/);
  assert.match(yml, /manifest\.signature\s*=/);
  assert.match(yml, /sha256sum[^\n]*manifest\.json[^\n]*>\s*SHA256SUMS/);
  assert.match(yml, /publish_release:/);
  assert.match(yml, /contents:\s*write/);
  assert.match(yml, /gh release upload[^\n]*--clobber/);
  assert.match(yml, /gh release create/);
  for (const asset of [
    "dist/manifest.json", "dist/*.zst", "dist/*.sha256", "dist/SHA256SUMS",
    "dist/LICENSE", "dist/NOTICE", "dist/MODIFICATIONS.txt", "dist/THIRD_PARTY_LICENSES.txt",
  ]) {
    assert.ok(yml.includes(asset), `publish-release must upload ${asset}`);
  }
});

// ── 7. devside.mjs 定期补核跳过条件与可读中文账本文案（禁原样 JSON 转储） ──────

test("devside.mjs shouldSkipCodexRecheck 覆盖卸载标记、未安装状态与 .part 在途下载跳过条件", (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), "codex-recheck-skip-"));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));
  const home = path.join(root, "home");
  const filesDir = path.join(root, "files");
  fs.mkdirSync(home, { recursive: true });
  fs.mkdirSync(filesDir, { recursive: true });

  // 1) 尚未安装（bin/codex 与 codex-install.json 都不存在）→ 跳过
  assert.equal(_devsideForTest.shouldSkipCodexRecheck({ home, filesDir }), true, "未安装时应跳过补核");

  // 2) 安装就绪且无标记/无 .part → 不跳过
  const elf = makeFakeElf64Aarch64(4096, 0x33);
  writeSealedCodexHome(home, elf, "0.178.0");
  assert.equal(_devsideForTest.shouldSkipCodexRecheck({ home, filesDir }), false, "已安装正常状态不应跳过");

  // 3) .codex-uninstalled 存在 → 跳过
  const codexFlag = path.join(filesDir, ".codex-uninstalled");
  fs.writeFileSync(codexFlag, "1\n");
  assert.equal(_devsideForTest.shouldSkipCodexRecheck({ home, filesDir }), true, ".codex-uninstalled 应跳过补核");
  fs.rmSync(codexFlag, { force: true });

  // 4) .agy-uninstalled 存在 → 跳过
  const agyFlag = path.join(filesDir, ".agy-uninstalled");
  fs.writeFileSync(agyFlag, "1\n");
  assert.equal(_devsideForTest.shouldSkipCodexRecheck({ home, filesDir }), true, ".agy-uninstalled 应跳过补核");
  fs.rmSync(agyFlag, { force: true });

  // 5) cache 目录存在 *.part 在途下载文件 → 跳过
  const cacheDir = path.join(home, ".codnexture", "cache");
  fs.mkdirSync(cacheDir, { recursive: true });
  const partFile = path.join(cacheDir, "codex-0.178.0.zst.part");
  fs.writeFileSync(partFile, "partial");
  assert.equal(_devsideForTest.shouldSkipCodexRecheck({ home, filesDir }), true, "cache 存在 .part 下载文件应跳过");
  fs.rmSync(partFile, { force: true });

  // 6) tmp 目录存在 *.part → 跳过
  const tmpDir = path.join(filesDir, "tmp");
  fs.mkdirSync(tmpDir, { recursive: true });
  const tmpPart = path.join(tmpDir, "codex.part");
  fs.writeFileSync(tmpPart, "partial");
  assert.equal(_devsideForTest.shouldSkipCodexRecheck({ home, filesDir }), true, "tmp 存在 .part 下载文件应跳过");
  fs.rmSync(tmpPart, { force: true });

  assert.equal(_devsideForTest.shouldSkipCodexRecheck({ home, filesDir }), false, "清理标记后恢复执行补核");
});

test("devside.mjs recheckCodexIntegrity 按 seal.reason 输出可读中文账本且不转储原始 JSON", async (t) => {
  const prevCodexBin = process.env.CCAPP_CODEX_BIN;
  const prevLedger = process.env.CCAPP_LEDGER;
  delete process.env.CCAPP_CODEX_BIN;
  const root = fs.mkdtempSync(path.join(os.tmpdir(), "codex-recheck-ledger-"));
  const ledgerFile = path.join(root, "ledger.jsonl");
  process.env.CCAPP_LEDGER = ledgerFile;
  t.after(() => {
    if (prevCodexBin === undefined) delete process.env.CCAPP_CODEX_BIN;
    else process.env.CCAPP_CODEX_BIN = prevCodexBin;
    if (prevLedger === undefined) delete process.env.CCAPP_LEDGER;
    else process.env.CCAPP_LEDGER = prevLedger;
    fs.rmSync(root, { recursive: true, force: true });
  });

  const lastLedger = () => {
    const lines = fs.readFileSync(ledgerFile, "utf8").trim().split("\n").filter(Boolean);
    return JSON.parse(lines[lines.length - 1]);
  };

  const home = path.join(root, "home");
  const elf = makeFakeElf64Aarch64(4096, 0x44);
  const { binPath, statePath } = writeSealedCodexHome(home, elf, "0.178.0");

  // 1) 通过：账本可读且无原始 JSON
  const okSeal = await _devsideForTest.recheckCodexIntegrity({ home, directOnly: true });
  assert.equal(okSeal.ok, true);
  let rec = lastLedger();
  assert.equal(rec.ok, true);
  assert.equal(rec.msg, "Codex CLI 已完成 sha256 封签校验");
  assert.equal(rec.detail, "v0.178.0");
  assert.ok(!String(rec.detail || "").includes("{"));

  // 2) missing_install_seal：准确提示缺少封签，不误报 sha256 不符，不转储 JSON
  const savedSeal = fs.readFileSync(statePath, "utf8");
  fs.rmSync(statePath, { force: true });
  const noSeal = await _devsideForTest.recheckCodexIntegrity({ home, directOnly: true });
  assert.equal(noSeal.ok, false);
  assert.equal(noSeal.reason, "missing_install_seal");
  rec = lastLedger();
  assert.equal(rec.ok, false);
  assert.equal(rec.msg, "缺少有效的 Codex CLI 本地安装封签");
  assert.ok(!rec.msg.includes("sha256 不符"));
  assert.ok(!String(rec.detail || "").includes("{"));
  fs.writeFileSync(statePath, savedSeal);

  // 3) invalid_elf_header：准确提示损坏/架构不匹配
  fs.writeFileSync(binPath, Buffer.alloc(128, 0x41), { mode: 0o755 });
  const badElf = await _devsideForTest.recheckCodexIntegrity({ home, directOnly: true });
  assert.equal(badElf.ok, false);
  assert.equal(badElf.reason, "invalid_elf_header");
  rec = lastLedger();
  assert.equal(rec.msg, "Codex CLI 程序文件损坏或架构不匹配");
  assert.ok(!String(rec.detail || "").includes("{"));

  // 4) missing_or_invalid_binary：准确提示找不到程序
  fs.rmSync(binPath, { force: true });
  const noBin = await _devsideForTest.recheckCodexIntegrity({ home, directOnly: true });
  assert.equal(noBin.ok, false);
  assert.equal(noBin.reason, "missing_or_invalid_binary");
  rec = lastLedger();
  assert.equal(rec.msg, "找不到 Codex CLI 程序或文件无效");
  assert.ok(!String(rec.detail || "").includes("{"));

  // 5) sha256_mismatch：准确提示 sha256 不符并带前后摘要，无 JSON 转储
  const tampered = Buffer.from(elf);
  tampered[24] ^= 0xff;
  fs.writeFileSync(binPath, tampered, { mode: 0o755 });
  const badHash = await _devsideForTest.recheckCodexIntegrity({ home, directOnly: true });
  assert.equal(badHash.ok, false);
  assert.equal(badHash.reason, "sha256_mismatch");
  rec = lastLedger();
  assert.equal(rec.msg, "Codex CLI 与本地安装封签 sha256 不符");
  assert.ok(rec.detail.includes("期望 ") && rec.detail.includes("实际 "));
  assert.ok(!rec.detail.includes("{"));
});
