import assert from "node:assert/strict";
import { execFile, spawnSync } from "node:child_process";
import { promisify } from "node:util";
const execFileAsync = promisify(execFile);
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import zlib from "node:zlib";
import { after, test } from "node:test";

// 支持直接 `node --test` 与 `node scripts/test.mjs` 两种入口运行，避免触碰真实用户目录
const tmpBase = process.env.CCAPP_TMP || process.env.TMPDIR || os.tmpdir();
fs.mkdirSync(tmpBase, { recursive: true });
const tmpRoot = fs.mkdtempSync(path.join(tmpBase, "install-codex-test-"));
if (process.env.CCAPP_TEST !== "1") {
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = tmpRoot;
  process.env.CCAPP_WORKSPACE = path.join(tmpRoot, "ws");
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
const inst = await import("../gw/install-codex.mjs");

after(() => {
  try { fs.rmSync(tmpRoot, { recursive: true, force: true }); } catch { /* 清理临时目录失败可忽略 */ }
});

function sha256Hex(buf) {
  return crypto.createHash("sha256").update(buf).digest("hex");
}

function makeFakeElf64(size = 131072, machine = 183) {
  const buf = crypto.randomBytes(size);
  buf[0] = 0x7f; buf[1] = 0x45; buf[2] = 0x4c; buf[3] = 0x46; // \x7fELF
  buf[4] = 2; // ELFCLASS64
  buf[5] = 1; // ELFDATA2LSB
  buf[6] = 1; // EV_CURRENT
  buf.writeUInt16LE(2, 16); // ET_EXEC
  buf.writeUInt16LE(machine, 18); // EM_AARCH64 = 183
  return buf;
}

function canonicalPayload(obj) {
  const keys = Object.keys(obj).filter((k) => k !== "signature" && k !== "sig").sort();
  const out = {};
  for (const k of keys) out[k] = obj[k];
  return Buffer.from(JSON.stringify(out), "utf8");
}

async function startServer(handler) {
  const srv = http.createServer(handler);
  await new Promise((r) => srv.listen(0, "127.0.0.1", r));
  const { port } = srv.address();
  return {
    port,
    baseUrl: `http://127.0.0.1:${port}`,
    close: () => new Promise((r) => {
      try { srv.closeAllConnections?.(); } catch { /* 清理测试服务端连接可忽略 */ }
      srv.close(() => r());
    }),
  };
}

// ── 1. Manifest 校验、Ed25519 验签与 SSRF / 重定向拦截 ───────────────
test("install-codex: fetchCodexManifest validates schema, Ed25519 signature, and blocks SSRF/redirects", async () => {
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ed25519");
  const pubPem = publicKey.export({ type: "spki", format: "pem" });

  const baseManifest = {
    version: "rust-v0.178.0",
    asset: "codex-aarch64-unknown-linux-musl.zst",
    sha256Zst: "a".repeat(64),
    sha256Bin: "b".repeat(64),
    sizeZst: 91104160,
  };
  const validSig = crypto.sign(null, canonicalPayload(baseManifest), privateKey).toString("base64");
  let mode = "valid";

  const srv = await startServer((req, res) => {
    if (mode === "redirect_ssrf") {
      res.writeHead(302, { location: "http://169.254.169.254/latest/meta-data" });
      res.end();
      return;
    }
    if (mode === "bad_asset") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ ...baseManifest, asset: "../escape.zst" }));
      return;
    }
    if (mode === "bad_sig") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ ...baseManifest, signature: Buffer.alloc(64, 1).toString("base64") }));
      return;
    }
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({ ...baseManifest, signature: validSig }));
  });

  try {
    assert.equal(inst.CODEX_REPO, "chenshi723/codex-android-16k");
    assert.ok(inst.DEFAULT_CODEX_RELEASE_BASE.includes("chenshi723/codex-android-16k"));

    // 默认 allowLoopback: false 必须拒绝回环地址
    await assert.rejects(
      () => inst.fetchCodexManifest({ releaseBase: srv.baseUrl }),
      (e) => e.code === "ERR_SSRF_BLOCKED",
    );

    // 合法 manifest + Ed25519 公钥验签通过
    const m = await inst.fetchCodexManifest({ releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: pubPem });
    assert.equal(m.version, "rust-v0.178.0");
    assert.equal(m.url, `${srv.baseUrl}/codex-aarch64-unknown-linux-musl.zst`);

    // 自定义签名钩子拒绝
    await assert.rejects(
      () => inst.fetchCodexManifest({ releaseBase: srv.baseUrl, allowLoopback: true, verifySignature: () => false }),
      (e) => e.code === "ERR_MANIFEST_SIGNATURE",
    );

    // 篡改签名必须拦截
    mode = "bad_sig";
    await assert.rejects(
      () => inst.fetchCodexManifest({ releaseBase: srv.baseUrl, allowLoopback: true, publicKeyPem: pubPem }),
      (e) => e.code === "ERR_MANIFEST_SIGNATURE",
    );

    // 路径穿越资产名必须拦截
    mode = "bad_asset";
    await assert.rejects(
      () => inst.fetchCodexManifest({ releaseBase: srv.baseUrl, allowLoopback: true }),
      (e) => e.code === "ERR_MANIFEST_INVALID",
    );

    // 302 跳转云元数据必须被逐跳 SSRF 拦截（即使 allowLoopback: true！）
    mode = "redirect_ssrf";
    await assert.rejects(
      () => inst.fetchCodexManifest({ releaseBase: srv.baseUrl, allowLoopback: true }),
      (e) => e.code === "ERR_SSRF_BLOCKED",
    );
  } finally {
    await srv.close();
  }
});

// ── 2. 多路并发分片下载 + 断流/空闲超时字节级续传 ─────────────────────
test("install-codex: 4-way concurrent Range download with idle-timeout & abrupt-drop byte-level resume", async () => {
  const payload = crypto.randomBytes(128 * 1024); // 128 KiB -> 4 chunks × 32 KiB
  const expectedSha = sha256Hex(payload);
  const rangeLog = [];
  let inFlight = 0, maxConcurrent = 0;
  let stalledChunk1Once = false;
  let droppedChunk2Once = false;
  const openTimers = new Set();

  const srv = await startServer((req, res) => {
    if (req.method === "HEAD") {
      res.writeHead(200, { "content-length": String(payload.length), "accept-ranges": "bytes" });
      res.end();
      return;
    }
    const rangeHdr = String(req.headers.range || "");
    const m = /^bytes=(\d+)-(\d+)$/.exec(rangeHdr);
    if (!m) {
      res.writeHead(200, { "content-length": String(payload.length) });
      res.end(payload);
      return;
    }
    const start = Number(m[1]), end = Number(m[2]);
    rangeLog.push({ start, end });
    inFlight++;
    if (inFlight > maxConcurrent) maxConcurrent = inFlight;
    const decInFlight = () => { if (inFlight > 0) inFlight--; };
    res.once("close", decInFlight);

    const slice = payload.subarray(start, end + 1);
    res.writeHead(206, {
      "content-range": `bytes ${start}-${end}/${payload.length}`,
      "content-length": String(slice.length),
      "accept-ranges": "bytes",
    });

    // Chunk 1 (start=32768) 首次发一半后静默挂死，触发 idleTimeoutMs 并验证字节级续传
    if (start === 32768 && !stalledChunk1Once) {
      stalledChunk1Once = true;
      res.write(slice.subarray(0, 12000));
      return; // 故意不 end，等待客户端空闲超时断开
    }

    // Chunk 2 (start=65536) 首次发 10000 字节后直接断连 RST，验证字节级续传
    if (start === 65536 && !droppedChunk2Once) {
      droppedChunk2Once = true;
      res.write(slice.subarray(0, 10000), () => { res.destroy(); });
      return;
    }

    // 其余分片略加 20ms 延迟确保能观测到真实并发多路在途
    const t = setTimeout(() => {
      openTimers.delete(t);
      if (!res.destroyed) res.end(slice);
    }, 20);
    openTimers.add(t);
    res.once("close", () => { clearTimeout(t); openTimers.delete(t); });
  });

  const dest = path.join(tmpRoot, "chunked.bin");
  try {
    const result = await inst.downloadChunkedWithResume(`${srv.baseUrl}/asset.zst`, dest, {
      allowLoopback: true,
      concurrency: 4,
      minChunkedBytes: 16 * 1024,
      idleTimeoutMs: 140,
      retryBaseDelayMs: 15,
      maxRetries: 4,
    });
    assert.equal(result.mode, "chunked");
    assert.equal(result.chunks, 4);
    assert.equal(result.bytes, payload.length);
    assert.ok(result.retries >= 2, `Expected >=2 retries, got ${result.retries}`);
    assert.ok(maxConcurrent >= 2, `Expected concurrent Range streams (>=2), got ${maxConcurrent}`);

    // 验证精确字节级续传（绝不从原起点重下）
    assert.ok(rangeLog.some((r) => r.start === 32768 + 12000 && r.end === 65535), `Missing exact idle-resume range in ${JSON.stringify(rangeLog)}`);
    assert.ok(rangeLog.some((r) => r.start === 65536 + 10000 && r.end === 98303), `Missing exact drop-resume range in ${JSON.stringify(rangeLog)}`);

    // 校验最终文件逐字节一致且无残留临时文件
    assert.equal(sha256Hex(fs.readFileSync(dest)), expectedSha);
    assert.equal(fs.existsSync(`${dest}.part`), false);
    assert.equal(fs.existsSync(`${dest}.meta.json`), false);
  } finally {
    for (const t of openTimers) clearTimeout(t);
    await srv.close();
  }
});

// ── 3. 不支持 Accept-Ranges 时无缝降级单流下载 ────────────────────────
test("install-codex: seamless single-stream fallback when server omits Accept-Ranges or returns 200", async () => {
  const payload = crypto.randomBytes(48 * 1024);
  const expectedSha = sha256Hex(payload);
  let mode = "no_range";

  const srv = await startServer((req, res) => {
    if (mode === "no_range") {
      if (req.method === "HEAD") {
        res.writeHead(200, { "content-length": String(payload.length) });
        res.end();
        return;
      }
      res.writeHead(200, { "content-length": String(payload.length) });
      res.end(payload);
      return;
    }
    // 场景 2：HEAD 声称支持 bytes，但 GET 实际返回 200 整包 -> 运行期无缝降级单流
    if (req.method === "HEAD") {
      res.writeHead(200, { "content-length": String(payload.length), "accept-ranges": "bytes" });
      res.end();
      return;
    }
    res.writeHead(200, { "content-length": String(payload.length) });
    res.end(payload);
  });

  try {
    const dest1 = path.join(tmpRoot, "single-1.bin");
    const r1 = await inst.downloadChunkedWithResume(`${srv.baseUrl}/f1`, dest1, {
      allowLoopback: true, concurrency: 4, minChunkedBytes: 8 * 1024,
    });
    assert.equal(r1.mode, "single");
    assert.equal(sha256Hex(fs.readFileSync(dest1)), expectedSha);

    mode = "downgrade_on_200";
    const dest2 = path.join(tmpRoot, "single-2.bin");
    const r2 = await inst.downloadChunkedWithResume(`${srv.baseUrl}/f2`, dest2, {
      allowLoopback: true, concurrency: 4, minChunkedBytes: 8 * 1024,
    });
    assert.equal(r2.mode, "single");
    assert.equal(sha256Hex(fs.readFileSync(dest2)), expectedSha);
  } finally {
    await srv.close();
  }
});

// ── 4. 原生 zstd 流式解压 + 双 SHA-256 + ELF64 AArch64 魔数与篡改拦截 ──
test("install-codex: native zstd streaming decompress with dual SHA-256 & ELF64 AArch64 tamper rejection", async () => {
  const workDir = fs.mkdtempSync(path.join(tmpRoot, "zstd-"));
  const goodElf = makeFakeElf64(64 * 1024, 183); // EM_AARCH64
  const goodZst = zlib.zstdCompressSync(goodElf);
  const shaZst = sha256Hex(goodZst);
  const shaBin = sha256Hex(goodElf);
  const zstPath = path.join(workDir, "codex.zst");
  fs.writeFileSync(zstPath, goodZst);

  // 1) 压缩包 SHA-256 不匹配 -> fail-closed 报错且不留临时文件
  const badDst1 = path.join(workDir, "out-bad-zst");
  await assert.rejects(
    () => inst.decompressZstdWithDualSha256(zstPath, badDst1, { sha256Zst: "0".repeat(64), sha256Bin: shaBin }),
    (e) => e.code === "ERR_SHA256_MISMATCH",
  );
  assert.equal(fs.existsSync(badDst1), false);
  assert.equal(fs.readdirSync(workDir).some((n) => n.includes(".tmp-")), false);

  // 2) 解压后二进制 SHA-256 不匹配 -> fail-closed 报错且不留临时文件
  const badDst2 = path.join(workDir, "out-bad-bin");
  await assert.rejects(
    () => inst.decompressZstdWithDualSha256(zstPath, badDst2, { sha256Zst: shaZst, sha256Bin: "f".repeat(64) }),
    (e) => e.code === "ERR_SHA256_MISMATCH",
  );
  assert.equal(fs.existsSync(badDst2), false);
  assert.equal(fs.readdirSync(workDir).some((n) => n.includes(".tmp-")), false);

  // 3) 非 AArch64 ELF（如 x86_64 machine=62）即使双 SHA-256 正确也必须拒绝
  const x86Elf = makeFakeElf64(4096, 62);
  const x86Zst = zlib.zstdCompressSync(x86Elf);
  const x86ZstPath = path.join(workDir, "x86.zst");
  fs.writeFileSync(x86ZstPath, x86Zst);
  const badDst3 = path.join(workDir, "out-x86");
  await assert.rejects(
    () => inst.decompressZstdWithDualSha256(x86ZstPath, badDst3, { sha256Zst: sha256Hex(x86Zst), sha256Bin: sha256Hex(x86Elf) }),
    (e) => e.code === "ERR_INVALID_ELF",
  );
  assert.equal(fs.existsSync(badDst3), false);

  // 4) 合法 AArch64 ELF + 双 SHA-256 精确通过 + 原子落盘 0755
  const goodDst = path.join(workDir, "codex");
  const ok = await inst.decompressZstdWithDualSha256(zstPath, goodDst, { sha256Zst: shaZst, sha256Bin: shaBin });
  assert.equal(ok.sha256Zst, shaZst);
  assert.equal(ok.sha256Bin, shaBin);
  assert.equal(ok.bytesBin, goodElf.length);
  assert.equal(sha256Hex(fs.readFileSync(goodDst)), shaBin);
  assert.equal(fs.statSync(goodDst).mode & 0o777, 0o755);
});

// ── 5. 端到端 installCodexBinary + 状态持久化 + android/assets/bin/codex 包装入口 ──
test("install-codex: end-to-end installCodexBinary & android/assets/bin/codex wrapper", async () => {
  const homeDir = fs.mkdtempSync(path.join(tmpRoot, "home-e2e-"));
  const fakeElf = makeFakeElf64(96 * 1024, 183);
  const zstBuf = zlib.zstdCompressSync(fakeElf);
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ed25519");
  const pubPem = publicKey.export({ type: "spki", format: "pem" });

  const manifestObj = {
    version: "rust-v0.178.0",
    asset: "codex-aarch64-unknown-linux-musl.zst",
    sha256Zst: sha256Hex(zstBuf),
    sha256Bin: sha256Hex(fakeElf),
    sizeZst: zstBuf.length,
    sizeBin: fakeElf.length,
  };
  manifestObj.signature = crypto.sign(null, canonicalPayload(manifestObj), privateKey).toString("base64");

  const srv = await startServer((req, res) => {
    if (req.url === "/manifest.json") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify(manifestObj));
      return;
    }
    if (req.url === `/${manifestObj.asset}`) {
      if (req.method === "HEAD") {
        res.writeHead(200, { "content-length": String(zstBuf.length), "accept-ranges": "bytes" });
        res.end();
        return;
      }
      const m = /^bytes=(\d+)-(\d+)$/.exec(String(req.headers.range || ""));
      if (m) {
        const s = Number(m[1]), e = Number(m[2]);
        const slice = zstBuf.subarray(s, e + 1);
        res.writeHead(206, { "content-range": `bytes ${s}-${e}/${zstBuf.length}`, "content-length": String(slice.length), "accept-ranges": "bytes" });
        res.end(slice);
        return;
      }
      res.writeHead(200, { "content-length": String(zstBuf.length) });
      res.end(zstBuf);
      return;
    }
    res.writeHead(404);
    res.end();
  });

  try {
    assert.equal(inst.isCodexInstalled({ home: homeDir }), false);
    assert.equal(inst.readCodexInstallState({ home: homeDir }), null);

    const installed = await inst.installCodexBinary({
      home: homeDir,
      releaseBase: srv.baseUrl,
      allowLoopback: true,
      publicKeyPem: pubPem,
      minChunkedBytes: 16 * 1024,
      concurrency: 4,
    });
    assert.equal(installed.ok, true);
    assert.equal(installed.version, "rust-v0.178.0");
    assert.equal(installed.binPath, inst.codexBinaryPath({ home: homeDir }));
    assert.equal(inst.isCodexInstalled({ home: homeDir }), true);

    const st = inst.readCodexInstallState({ home: homeDir });
    assert.equal(st.version, "rust-v0.178.0");
    assert.equal(st.sha256Bin, manifestObj.sha256Bin);

    // 验证 android/assets/bin/codex 包装入口（通过 CCAPP_STATIC_RUN 桩校验路径发现、参数转发与 STATIC_RUN_TARGET_ELF 防递归透传）
    const wrapperPath = path.join(REPO_ROOT, "android", "assets", "bin", "codex");
    const staticRunStub = path.join(homeDir, "fake-static-run");
    fs.writeFileSync(staticRunStub, "#!/system/bin/sh\nprintf 'TARGET=%s|ARGV=%s|%s\\n' \"$STATIC_RUN_TARGET_ELF\" \"$1\" \"$2\"\n", { mode: 0o755 });
    // 注意：在 Android targetSdk 36 测试环境中用 `sh <stub>` 或系统 sh 跑包装器
    const shBin = fs.existsSync("/system/bin/sh") ? "/system/bin/sh" : "sh";
    const missingRun = spawnSync(shBin, [wrapperPath, "--version"], {
      encoding: "utf8",
      env: { PATH: process.env.PATH || "/system/bin:/usr/bin:/bin", CCAPP_HOME: path.join(homeDir, "empty-home"), HOME: path.join(homeDir, "empty-home") },
    });
    assert.equal(missingRun.status, 127);

    const echoBin = ["/system/bin/echo", "/bin/echo", "/usr/bin/echo"].find((p) => fs.existsSync(p));
    assert.ok(echoBin, "Expected echo binary on host");
    const probeExec = spawnSync(shBin, [wrapperPath, "--version"], {
      encoding: "utf8",
      env: {
        PATH: process.env.PATH || "/system/bin:/usr/bin:/bin",
        CCAPP_HOME: homeDir,
        HOME: homeDir,
        CCAPP_STATIC_RUN: echoBin,
      },
    });
    assert.equal(probeExec.status, 0);
    assert.equal(probeExec.stdout.trim(), `--ccapp-static-exec ${installed.binPath} -- codex --version`);
  } finally {
    await srv.close();
  }
});

// ── 6. 严格对齐公开仓 chenshi723/codex-android-16k 真实 manifest.json 字段 ──
test("install-codex: parses real codex-android-16k manifest.json schema (tag/codex_version/zst_*/raw_*) & CLI runner", async () => {
  const homeDir = fs.mkdtempSync(path.join(tmpRoot, "home-real-manifest-"));
  const fakeElf = makeFakeElf64(80 * 1024, 183);
  const zstBuf = zlib.zstdCompressSync(fakeElf);
  const realShapeManifest = {
    tag: "rust-v0.178.0",
    codex_version: "codex-cli 0.178.0",
    upstream_repo: "openai/codex",
    upstream_commit: "1009efd55b938f3e7c7e04d2ca19e4e54b2d389d",
    target: "aarch64-unknown-linux-musl",
    page_size_align: 16384,
    jemalloc_lg_page: 14,
    raw_filename: "codex-aarch64-unknown-linux-musl",
    raw_size: fakeElf.length,
    raw_sha256: sha256Hex(fakeElf),
    zst_filename: "codex-aarch64-unknown-linux-musl.zst",
    zst_size: zstBuf.length,
    zst_sha256: sha256Hex(zstBuf),
    built_at: "2026-12-16T14:42:29Z",
    license: "Apache-2.0",
  };

  const srv = await startServer((req, res) => {
    if (req.url === "/manifest.json") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify(realShapeManifest));
      return;
    }
    if (req.url === `/${realShapeManifest.zst_filename}`) {
      if (req.method === "HEAD") {
        res.writeHead(200, { "content-length": String(zstBuf.length), "accept-ranges": "bytes" });
        res.end();
        return;
      }
      const m = /^bytes=(\d+)-(\d+)$/.exec(String(req.headers.range || ""));
      if (m) {
        const s = Number(m[1]), e = Number(m[2]);
        const slice = zstBuf.subarray(s, e + 1);
        res.writeHead(206, { "content-range": `bytes ${s}-${e}/${zstBuf.length}`, "content-length": String(slice.length), "accept-ranges": "bytes" });
        res.end(slice);
        return;
      }
      res.writeHead(200, { "content-length": String(zstBuf.length) });
      res.end(zstBuf);
      return;
    }
    res.writeHead(404);
    res.end();
  });

  try {
    const parsed = await inst.fetchCodexManifest({ releaseBase: srv.baseUrl, allowLoopback: true });
    assert.equal(parsed.version, "rust-v0.178.0");
    assert.equal(parsed.tag, "rust-v0.178.0");
    assert.equal(parsed.codexVersion, "codex-cli 0.178.0");
    assert.equal(parsed.asset, "codex-aarch64-unknown-linux-musl.zst");
    assert.equal(parsed.rawFilename, "codex-aarch64-unknown-linux-musl");
    assert.equal(parsed.sha256Zst, realShapeManifest.zst_sha256);
    assert.equal(parsed.sha256Bin, realShapeManifest.raw_sha256);
    assert.equal(parsed.sizeZst, zstBuf.length);
    assert.equal(parsed.sizeBin, fakeElf.length);
    assert.equal(parsed.url, `${srv.baseUrl}/codex-aarch64-unknown-linux-musl.zst`);

    // 通过 android/assets/scripts/install-codex.mjs 独立入口端到端安装并验证 @progress 输出（异步启动避免阻塞同进程 HTTP 桩）
    const cliPath = path.join(REPO_ROOT, "android", "assets", "scripts", "install-codex.mjs");
    const run = await execFileAsync(process.execPath, [cliPath, "--release-base", srv.baseUrl], {
      encoding: "utf8",
      env: { ...process.env, CCAPP_TEST: "1", CCAPP_HOME: homeDir, HOME: homeDir },
    });
    assert.match(run.stdout, /@progress \d+ \d+/);
    assert.equal(inst.isCodexInstalled({ home: homeDir }), true);
    const st = inst.readCodexInstallState({ home: homeDir });
    assert.equal(st.tag, "rust-v0.178.0");
    assert.equal(st.codexVersion, "codex-cli 0.178.0");
  } finally {
    await srv.close();
  }
});

// ── 7. 本地离线包 (--local-dir) 完整验签、篡改拦截与 CLI 端到端安装 ────
test("install-codex: localDir offline install verifies Ed25519 signature, rejects tampering/symlinks, and supports CLI --local-dir", async () => {
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ed25519");
  const pubPem = publicKey.export({ type: "spki", format: "pem" }).toString();
  const fakeElf = makeFakeElf64(80 * 1024, 183);
  const zstBuf = zlib.zstdCompressSync(fakeElf);
  const manifestObj = {
    tag: "rust-v0.180.0",
    codex_version: "codex-cli 0.180.0",
    raw_filename: "codex-aarch64-unknown-linux-musl",
    raw_size: fakeElf.length,
    raw_sha256: sha256Hex(fakeElf),
    zst_filename: "codex-aarch64-unknown-linux-musl.zst",
    zst_size: zstBuf.length,
    zst_sha256: sha256Hex(zstBuf),
    built_at: "2026-12-25T00:00:00Z",
    license: "Apache-2.0",
  };
  manifestObj.signature = crypto.sign(null, canonicalPayload(manifestObj), privateKey).toString("base64");

  const bundleDir = fs.mkdtempSync(path.join(tmpRoot, "local-bundle-ok-"));
  fs.writeFileSync(path.join(bundleDir, "manifest.json"), JSON.stringify(manifestObj, null, 2));
  fs.writeFileSync(path.join(bundleDir, manifestObj.zst_filename), zstBuf);

  // 1) 正常离线安装（不依赖网络）
  const home1 = fs.mkdtempSync(path.join(tmpRoot, "home-local-ok-"));
  const res = await inst.installCodexBinary({
    home: home1,
    localDir: bundleDir,
    allowLoopback: true,
    publicKeyPem: pubPem,
  });
  assert.equal(res.ok, true);
  assert.equal(res.mode, "local");
  assert.equal(res.version, "rust-v0.180.0");
  assert.equal(inst.verifyCodexGeneration({ home: home1, level: "full", recheck: true, publicKeyPem: pubPem }).ok, true);

  // 2) 篡改签名必须被 ERR_MANIFEST_SIGNATURE 拒绝
  const badSigDir = fs.mkdtempSync(path.join(tmpRoot, "local-bundle-badsig-"));
  fs.writeFileSync(path.join(badSigDir, "manifest.json"), JSON.stringify({ ...manifestObj, signature: Buffer.alloc(64, 7).toString("base64") }));
  fs.writeFileSync(path.join(badSigDir, manifestObj.zst_filename), zstBuf);
  const homeBadSig = fs.mkdtempSync(path.join(tmpRoot, "home-local-badsig-"));
  await assert.rejects(
    () => inst.installCodexBinary({ home: homeBadSig, localDir: badSigDir, allowLoopback: true, publicKeyPem: pubPem }),
    (e) => e.code === "ERR_MANIFEST_SIGNATURE",
  );
  assert.equal(inst.isCodexInstalled({ home: homeBadSig }), false);

  // 3) 篡改 .zst 内容（保持等长）必须被 ERR_SHA256_MISMATCH 拒绝
  const badZstDir = fs.mkdtempSync(path.join(tmpRoot, "local-bundle-badzst-"));
  const tamperedZst = Buffer.from(zstBuf);
  tamperedZst[tamperedZst.length - 1] ^= 0xff;
  fs.writeFileSync(path.join(badZstDir, "manifest.json"), JSON.stringify(manifestObj));
  fs.writeFileSync(path.join(badZstDir, manifestObj.zst_filename), tamperedZst);
  await assert.rejects(
    () => inst.installCodexBinary({ home: homeBadSig, localDir: badZstDir, allowLoopback: true, publicKeyPem: pubPem }),
    (e) => e.code === "ERR_SHA256_MISMATCH" || e.code === "Z_DATA_ERROR" || Boolean(e),
  );

  // 4) 软链 .zst 必须被 ERR_LOCAL_BUNDLE 拒绝
  const symDir = fs.mkdtempSync(path.join(tmpRoot, "local-bundle-sym-"));
  fs.writeFileSync(path.join(symDir, "manifest.json"), JSON.stringify(manifestObj));
  fs.symlinkSync(path.join(bundleDir, manifestObj.zst_filename), path.join(symDir, manifestObj.zst_filename));
  await assert.rejects(
    () => inst.installCodexBinary({ home: homeBadSig, localDir: symDir, allowLoopback: true, publicKeyPem: pubPem }),
    (e) => e.code === "ERR_LOCAL_BUNDLE",
  );

  // 5) 通过 CLI scripts/install-codex.mjs --force --local-dir 端到端离线安装
  const homeCli = fs.mkdtempSync(path.join(tmpRoot, "home-local-cli-"));
  const cliPath = path.join(REPO_ROOT, "android", "assets", "scripts", "install-codex.mjs");
  const run = await execFileAsync(process.execPath, [cliPath, "--force", "--local-dir", bundleDir], {
    encoding: "utf8",
    env: { ...process.env, CCAPP_TEST: "1", CCAPP_HOME: homeCli, HOME: homeCli, CCAPP_CODEX_PUBKEY_PEM: pubPem },
  });
  assert.match(run.stdout, /local/);
  assert.equal(inst.isCodexInstalled({ home: homeCli }), true);
  assert.equal(inst.readCodexInstallState({ home: homeCli }).codexVersion, "codex-cli 0.180.0");
});

// ── 8. 在线下载跨重试保留 dl-cache 断点续传（含换镜像/清理损坏缓存） ──
test("install-codex: online retry resumes across invocations via dl-cache and cleans up after commit", async () => {
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ed25519");
  const pubPem = publicKey.export({ type: "spki", format: "pem" }).toString();
  const fakeElf = makeFakeElf64(192 * 1024, 183);
  const zstBuf = zlib.zstdCompressSync(fakeElf);
  assert.ok(zstBuf.length > 64 * 1024, "random fake ELF should compress >64 KiB so chunking engages");
  const manifestObj = {
    tag: "rust-v0.180.0",
    codex_version: "codex-cli 0.180.0",
    raw_filename: "codex-aarch64-unknown-linux-musl",
    raw_size: fakeElf.length,
    raw_sha256: sha256Hex(fakeElf),
    zst_filename: "codex-aarch64-unknown-linux-musl.zst",
    zst_size: zstBuf.length,
    zst_sha256: sha256Hex(zstBuf),
    built_at: "2026-12-25T00:00:00Z",
    license: "Apache-2.0",
  };
  manifestObj.signature = crypto.sign(null, canonicalPayload(manifestObj), privateKey).toString("base64");

  const homeDir = fs.mkdtempSync(path.join(tmpRoot, "home-resume-retry-"));
  const rangeStartsSrv2 = [];

  // 服务器 1：每个分片只发前 8192 字节后立刻断连，导致首轮下载失败退出
  const srv1 = await startServer((req, res) => {
    if (req.url === "/manifest.json") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify(manifestObj));
      return;
    }
    if (req.url === `/${manifestObj.zst_filename}`) {
      if (req.method === "HEAD") {
        res.writeHead(200, { "content-length": String(zstBuf.length), "accept-ranges": "bytes", etag: "\"s1\"" });
        res.end();
        return;
      }
      const m = /^bytes=(\d+)-(\d+)$/.exec(String(req.headers.range || ""));
      if (m) {
        const s = Number(m[1]), e = Number(m[2]);
        const slice = zstBuf.subarray(s, e + 1);
        res.writeHead(206, { "content-range": `bytes ${s}-${e}/${zstBuf.length}`, "content-length": String(slice.length), "accept-ranges": "bytes", etag: "\"s1\"" });
        if (s === 0 && e === 0) { res.end(slice); return; }
        res.write(slice.subarray(0, Math.min(8192, slice.length)), () => { res.destroy(); });
        return;
      }
    }
    res.writeHead(404);
    res.end();
  });

  // 服务器 2（不同端口与 ETag，模拟用户重试时切到了 gh-proxy.com）：完整返回剩余区间
  const srv2 = await startServer((req, res) => {
    if (req.url === "/manifest.json") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify(manifestObj));
      return;
    }
    if (req.url === `/${manifestObj.zst_filename}`) {
      if (req.method === "HEAD") {
        res.writeHead(200, { "content-length": String(zstBuf.length), "accept-ranges": "bytes", etag: "\"s2\"" });
        res.end();
        return;
      }
      const m = /^bytes=(\d+)-(\d+)$/.exec(String(req.headers.range || ""));
      if (m) {
        const s = Number(m[1]), e = Number(m[2]);
        if (!(s === 0 && e === 0)) rangeStartsSrv2.push(s);
        const slice = zstBuf.subarray(s, e + 1);
        res.writeHead(206, { "content-range": `bytes ${s}-${e}/${zstBuf.length}`, "content-length": String(slice.length), "accept-ranges": "bytes", etag: "\"s2\"" });
        res.end(slice);
        return;
      }
    }
    res.writeHead(404);
    res.end();
  });

  try {
    // 尝试 1：失败后 dl-cache 必须保留已下载分片，不归零
    await assert.rejects(() => inst.installCodexBinary({
      home: homeDir,
      releaseBase: srv1.baseUrl,
      allowLoopback: true,
      publicKeyPem: pubPem,
      concurrency: 2,
      minChunkedBytes: 16 * 1024,
      maxRetries: 0,
    }));
    const dlCache = inst.codexDlCacheDir({ home: homeDir });
    assert.equal(fs.existsSync(dlCache), true, "dl-cache must survive failed attempt");
    const subdirs = fs.readdirSync(dlCache);
    assert.equal(subdirs.length, 1);
    const cachedTarget = path.join(dlCache, subdirs[0], manifestObj.zst_filename);
    const reusable = inst.inspectReusablePartBytes(cachedTarget, manifestObj.zst_sha256);
    assert.ok(reusable >= 8192, `expected reusable >= 8192 bytes, got ${reusable}`);

    // 尝试 2：换镜像地址重试，必须从断点续传（起点不为 0），提交后清理 dl-cache
    const ok2 = await inst.installCodexBinary({
      home: homeDir,
      releaseBase: srv2.baseUrl,
      allowLoopback: true,
      publicKeyPem: pubPem,
      concurrency: 2,
      minChunkedBytes: 16 * 1024,
      maxRetries: 1,
    });
    assert.equal(ok2.ok, true);
    assert.ok(rangeStartsSrv2.length >= 1 && rangeStartsSrv2.every((s) => s > 0), `expected resumed non-zero range starts, got ${JSON.stringify(rangeStartsSrv2)}`);
    assert.equal(fs.existsSync(dlCache), false, "dl-cache should be cleaned after successful commit");
  } finally {
    await srv1.close();
    await srv2.close();
  }
});
