#!/usr/bin/env node
// ─────────────────────────────────────────────────────────────────────
//  release-gate.mjs —— HachiNeo / Codnexture 发版前硬门禁（零警告、核心零失败、云端验签、APK 隔离验尸、网关真启冒烟）
//
//  用法：
//    node scripts/release-gate.mjs [--engine codex|agy] --prebuild
//    node scripts/release-gate.mjs [--engine codex|agy] --cloud
//    node scripts/release-gate.mjs --engine codex --verify-apks \
//      --unlocked36=dist/codnexture-36.apk --unlocked28=dist/codnexture.apk
//    node scripts/release-gate.mjs --engine agy --verify-apks \
//      --apk36=dist/hachineo-36.apk --apk28=dist/hachineo.apk
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { spawn, spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { readZip } from "./apklib.mjs";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");

export const DEFAULT_CERT_PREFIX_BY_ENGINE = Object.freeze({
  codex: "851cb71c6597",
  agy: "5417d75989db",
});

export const DEFAULT_CERT_SHA256_BY_ENGINE = Object.freeze({
  codex: "851cb71c65975e230b315f64c3f536841009b781fc4556375a3af25f15530fe6",
  agy: "5417d75989dbd0b0563751ee69a88a3980c0ad531824bddea41bd7cadef40a90",
});

const SHA256_HEX_RE = /^[0-9a-f]{64}$/;
const CERT_PREFIX_HEX_RE = /^[0-9a-f]{12,64}$/;

export const SHARED_CONTRACT_SUITES = Object.freeze([
  "peer-bridge",
  "codex-agy-asset-strip-symmetry",
  "gateway-route-contract",
  "shared-contract-manifest",
]);

const CODEX_SPECIFIC_SUITES = Object.freeze([
  "codex-guard-redblue",
  "guard",
  "codex-fix5-regressions",
  "codex-crosspkg-toolchain-audit",
  "codex-models",
  "codex-pool",
  "codex-turn",
  "codex-mcp-shard-persist",
  "codex-static-invariants",
  "caps",
  "commands",
]);

const AGY_SPECIFIC_SUITES = Object.freeze([
  "guard",
  "caps",
  "commands",
  "native-blocks-contract",
  "codex-release-pipeline",
]);

const AGY_FORBIDDEN_ASSET_RE = new RegExp(
  "^assets/app/(?:gw/(?:codex-|engine-codex|install-codex)|bin/codex$|scripts/install-codex|.*beta-?gate)"
  + "|(?:^|/)libccbetagate\\.so$|beta-?gate",
  "i",
);
const CODEX_FORBIDDEN_ASSET_RE = new RegExp(
  "^assets/app/(?:gw/(?:acp\\.mjs|acp-|agy-|openaicompat\\.mjs|openaicompat-|teamwork-guard|engine-agy-adapter|claudeseal)"
  + "|guard/cc-seal|bin/agy$|scripts/install-agy|runtime/hachineo-runtime(?:/|$))",
  "i",
);

export function expectedStatusEngineFor(engine = "codex") {
  const key = String(engine || "codex").trim().toLowerCase();
  if (key === "codex") return "codex";
  if (key === "agy") return "antigravity";
  throw new Error(`非法 --engine：${engine}（仅支持 agy | codex）`);
}

export function prebuildSuitesFor(engine = "codex") {
  const key = String(engine || "codex").trim().toLowerCase();
  if (key === "codex") return [...CODEX_SPECIFIC_SUITES, ...SHARED_CONTRACT_SUITES];
  if (key === "agy") return [...AGY_SPECIFIC_SUITES, ...SHARED_CONTRACT_SUITES];
  throw new Error(`非法 --engine：${engine}（仅支持 agy | codex）`);
}

export function parseReleaseGateArgs(rawArgv = []) {
  const argv = [...rawArgv];
  const hasFlag = (name) => argv.includes(name);
  const hasOpt = (name) => argv.some((a) => a === name || a.startsWith(`${name}=`));
  const getOpt = (name, fallback = "") => {
    const eqPrefix = `${name}=`;
    for (let i = 0; i < argv.length; i++) {
      if (argv[i].startsWith(eqPrefix)) return argv[i].slice(eqPrefix.length).trim();
      if (argv[i] === name) {
        if (i + 1 >= argv.length) throw new Error(`参数 ${name} 缺少取值`);
        return String(argv[i + 1] || "").trim();
      }
    }
    return fallback;
  };
  const engineRaw = getOpt("--engine", "codex").toLowerCase();
  if (engineRaw !== "codex" && engineRaw !== "agy") {
    throw new Error(`非法 --engine：${engineRaw || "(空)"}（仅支持 agy | codex）`);
  }
  const runCloud = hasFlag("--cloud");
  const runVerifyApks = hasFlag("--verify-apks");
  const runPrebuild = hasFlag("--prebuild") || (!runCloud && !runVerifyApks);
  const explicitCertPrefix = hasOpt("--cert-prefix");
  const explicitCertSha256 = hasOpt("--cert-sha256");
  const certPrefix = explicitCertPrefix
    ? getOpt("--cert-prefix", "").toLowerCase()
    : DEFAULT_CERT_PREFIX_BY_ENGINE[engineRaw];
  if (explicitCertPrefix && !CERT_PREFIX_HEX_RE.test(certPrefix)) {
    throw new Error(`非法 --cert-prefix：${certPrefix || "(空)"}（须为 12~64 位十六进制指纹）`);
  }
  const certSha256 = explicitCertSha256
    ? getOpt("--cert-sha256", "").toLowerCase()
    : (explicitCertPrefix ? (SHA256_HEX_RE.test(certPrefix) ? certPrefix : "") : DEFAULT_CERT_SHA256_BY_ENGINE[engineRaw]);
  if (explicitCertSha256 && !SHA256_HEX_RE.test(certSha256)) {
    throw new Error(`非法 --cert-sha256：${certSha256 || "(空)"}（须为完整 64 位 SHA-256 十六进制指纹）`);
  }
  return {
    engine: engineRaw,
    runPrebuild,
    runCloud,
    runVerifyApks,
    requireSmoke: hasFlag("--require-smoke"),
    certPrefix,
    certSha256,
    apksignerBin: getOpt("--apksigner", process.env.APKSIGNER || ""),
    aapt2Bin: getOpt("--aapt2", process.env.AAPT2 || ""),
    apkArgs: {
      locked36: getOpt("--locked36"),
      locked28: getOpt("--locked28"),
      unlocked36: getOpt("--unlocked36"),
      unlocked28: getOpt("--unlocked28"),
      apk36: getOpt("--apk36"),
      apk28: getOpt("--apk28"),
    },
  };
}

export function validateEndpointEngine(payload, engine = "codex", endpointLabel = "GET /api/status") {
  const expected = expectedStatusEngineFor(engine);
  if (!payload || typeof payload !== "object") {
    throw new Error(`${endpointLabel} 返回无效 JSON（期望 engine=${expected}）`);
  }
  if (payload.ok === false) {
    throw new Error(`${endpointLabel} 返回 ok=false`);
  }
  const raw = typeof payload.engine === "string" ? payload.engine.trim() : "";
  if (!raw) {
    throw new Error(`${endpointLabel} 缺少必需字段 engine（期望 ${expected}）`);
  }
  if (raw !== expected) {
    throw new Error(`${endpointLabel} 返回 engine=${raw}，期望 ${expected}`);
  }
  return raw;
}

export function parseApksignerCertDigests(stdout = "") {
  const digests = [];
  const re = /certificate SHA-256 digest:\s*([0-9a-fA-F]{64})/gi;
  let m;
  while ((m = re.exec(String(stdout || ""))) !== null) {
    digests.push(m[1].toLowerCase());
  }
  return digests;
}

export function resolveApksignerBin(explicit = "") {
  const cand = String(explicit || process.env.APKSIGNER || "").trim();
  if (cand) return cand;
  return "apksigner";
}

export function verifyApkWithApksigner(apkPath, apksignerBin = "") {
  const bin = resolveApksignerBin(apksignerBin);
  const r = spawnSync(bin, ["verify", "--print-certs", apkPath], {
    cwd: ROOT,
    encoding: "utf8",
    timeout: 60_000,
  });
  if (r.error) {
    throw new Error(`apksigner 不可用或执行失败 (${bin}): ${r.error.message}`);
  }
  if (r.status !== 0) {
    const detail = String(r.stderr || r.stdout || "").trim().slice(0, 600);
    throw new Error(`apksigner 验签失败 (exit ${r.status}): ${detail || apkPath}`);
  }
  const digests = parseApksignerCertDigests(r.stdout);
  if (digests.length === 0) {
    throw new Error(`apksigner 未输出任何证书 SHA-256 指纹: ${apkPath}`);
  }
  if (digests.length !== 1) {
    throw new Error(`APK 存在 ${digests.length} 个签名证书（仅允许单证书签名）: ${apkPath}`);
  }
  return { sha256: digests[0], stdout: r.stdout, bin };
}

export function checkApkIsolation({ engine = "codex", locked = false, entryNames = [], dexBuf = Buffer.alloc(0) }) {
  const errors = [];
  const names = new Set(entryNames);
  const hasBetaDex = dexBuf.includes(Buffer.from("Lha/chi/neo/betagate/BetaGateImpl;", "ascii"));
  const hasBetaSo = names.has("lib/arm64-v8a/libccbetagate.so");
  const hasPlainServer = names.has("assets/app/server.mjs");
  const hasEncServer = names.has("assets/app/server.mjs.cnx");

  if (locked) {
    errors.push("开源版严禁使用锁版/BetaGate 构建");
  }
  if (hasBetaDex || hasBetaSo || hasEncServer || !hasPlainServer) {
    errors.push(`${engine === "agy" ? "HachiNeo (agy)" : "Codnexture (codex)"} 开源隔离校验失败: betaDex=${hasBetaDex} betaSo=${hasBetaSo} encSrv=${hasEncServer} plainSrv=${hasPlainServer}`);
  }
  if (engine === "agy") {
    const leaks = [...names].filter((n) => AGY_FORBIDDEN_ASSET_RE.test(n)).sort();
    if (leaks.length) {
      errors.push(`HachiNeo (agy) 存在 Codex/BetaGate 泄露资产: ${leaks.slice(0, 8).join(", ")}`);
    }
    return { ok: errors.length === 0, errors };
  }
  const agyLeaks = [...names].filter((n) => CODEX_FORBIDDEN_ASSET_RE.test(n)).sort();
  if (agyLeaks.length) {
    errors.push(`Codnexture (codex) 存在 AGY 泄露资产: ${agyLeaks.slice(0, 8).join(", ")}`);
  }
  return { ok: errors.length === 0, errors };
}

function fail(msg) {
  console.error(`\n✗ [release-gate] ${msg}`);
  process.exit(1);
}

function runCmd(cmd, cmdArgs, label, opts = {}) {
  console.log(`\n▸ [release-gate] ${label}`);
  const r = spawnSync(cmd, cmdArgs, {
    cwd: ROOT,
    stdio: opts.capture ? "pipe" : "inherit",
    encoding: "utf8",
    timeout: opts.timeout || 180_000,
    env: opts.env || process.env,
  });
  if (r.error) fail(`${label} 启动失败: ${r.error.message}`);
  if (r.status !== 0) {
    if (opts.capture) {
      if (r.stdout) console.error(r.stdout.slice(-2000));
      if (r.stderr) console.error(r.stderr.slice(-2000));
    }
    fail(`${label} 失败（exit ${r.status}）`);
  }
  return r;
}

export function extractApkCertSha256(buf) {
  let eocd = -1;
  for (let i = buf.length - 22; i >= 0 && i > buf.length - 65558; i--) {
    if (buf.readUInt32LE(i) === 0x06054b50) { eocd = i; break; }
  }
  if (eocd < 0) throw new Error("APK 缺少 ZIP EOCD");
  const cdOff = buf.readUInt32LE(eocd + 16);
  const magic = buf.subarray(cdOff - 16, cdOff).toString("ascii");
  if (magic !== "APK Sig Block 42") throw new Error("APK 缺少 APK Sig Block 42");
  const blkSize = Number(buf.readBigUInt64LE(cdOff - 24));
  const blkStart = cdOff - (blkSize + 8);
  if (blkStart < 0 || Number(buf.readBigUInt64LE(blkStart)) !== blkSize) {
    throw new Error("APK Signing Block 首尾大小不一致");
  }

  let picked = null;
  let scheme = 0;
  let pos = blkStart + 8;
  const end = cdOff - 24;
  while (pos < end) {
    const plen = Number(buf.readBigUInt64LE(pos));
    pos += 8;
    const id = buf.readUInt32LE(pos);
    const val = buf.subarray(pos + 4, pos + plen);
    pos += plen;
    if (id === 0x1b93ad61) { picked = val; scheme = 31; }
    else if (id === 0xf05368c0 && scheme < 3) { picked = val; scheme = 3; }
    else if (id === 0x7109871a && scheme < 2) { picked = val; scheme = 2; }
  }
  if (!picked) throw new Error("APK Signing Block 缺少 v2/v3/v3.1 签名块");
  const signerLen = picked.readUInt32LE(4);
  const signer = picked.subarray(8, 8 + signerLen);
  const sdLen = signer.readUInt32LE(0);
  const sd = signer.subarray(4, 4 + sdLen);
  const digLen = sd.readUInt32LE(0);
  const certsOff = 4 + digLen;
  const certLen = sd.readUInt32LE(certsOff + 4);
  const certDer = sd.subarray(certsOff + 8, certsOff + 8 + certLen);
  return {
    scheme,
    sha256: crypto.createHash("sha256").update(certDer).digest("hex").toLowerCase(),
    eocd,
    cdOff,
  };
}

export function verifyLib16kAlignment(buf, eocd, cdOff, apkLabel) {
  const cdCount = buf.readUInt16LE(eocd + 10);
  let checked = 0;
  for (let i = 0, p = cdOff; i < cdCount; i++) {
    const nlen = buf.readUInt16LE(p + 28);
    const elen = buf.readUInt16LE(p + 30);
    const clen = buf.readUInt16LE(p + 32);
    const lho = buf.readUInt32LE(p + 42);
    const name = buf.subarray(p + 46, p + 46 + nlen).toString("utf8");
    if (name.startsWith("lib/arm64-v8a/") && name.endsWith(".so")) {
      const dstart = lho + 30 + buf.readUInt16LE(lho + 26) + buf.readUInt16LE(lho + 28);
      if (dstart % 16384 !== 0) throw new Error(`${apkLabel}: ${name} 未 16KB 页对齐 (offset=${dstart})`);
      checked++;
    }
    p += 46 + nlen + elen + clen;
  }
  if (checked < 3) throw new Error(`${apkLabel}: 原生 libcc*.so 数量异常偏少 (${checked})`);
  return checked;
}

export function verifyApkNoDevBridge(apkPath, { aapt2Bin = "", rootDir = ROOT } = {}) {
  const script = path.join(rootDir, "scripts/verify-apk-no-devbridge.mjs");
  const args = [script, apkPath];
  if (aapt2Bin) args.push(aapt2Bin);
  const r = spawnSync(process.execPath, args, {
    cwd: rootDir,
    encoding: "utf8",
    timeout: 60_000,
  });
  if (r.error) throw new Error(`verify-apk-no-devbridge 启动失败: ${r.error.message}`);
  if (r.status !== 0) {
    const detail = String(r.stderr || r.stdout || "").trim().slice(0, 600);
    throw new Error(`verify-apk-no-devbridge 失败: ${detail || apkPath}`);
  }
}

export function verifyApkArtifact({
  apkPath,
  key = "apk",
  engine = "codex",
  locked = false,
  certSha256 = DEFAULT_CERT_SHA256_BY_ENGINE[engine],
  certPrefix = "",
  apksignerBin = "",
  aapt2Bin = "",
  rootDir = ROOT,
}) {
  const abs = path.resolve(rootDir, apkPath);
  if (!fs.existsSync(abs)) throw new Error(`找不到 APK: ${abs}`);
  const buf = fs.readFileSync(abs);

  // 1. 完整 apksigner 密码学验签（防损坏包/篡改包/伪造签名块）
  const sigRes = verifyApkWithApksigner(abs, apksignerBin);

  // 2. ZIP 解析 + APK Signing Block v2/v3 交叉核对
  const entries = readZip(buf);
  const byName = new Map(entries.map((e) => [e.name, e]));
  const { sha256: blockSha256, scheme, eocd, cdOff } = extractApkCertSha256(buf);
  if (sigRes.sha256 !== blockSha256) {
    throw new Error(`${key}: apksigner 证书指纹 (${sigRes.sha256}) 与 Signing Block (${blockSha256}) 不一致`);
  }

  // 3. 完整 64 位证书指纹强校验（或显式前缀校验；二者均空则 fail-closed）
  const sha256 = sigRes.sha256;
  const wantSha = String(certSha256 || "").trim().toLowerCase();
  const wantPrefix = String(certPrefix || "").trim().toLowerCase();
  if (wantSha) {
    if (!SHA256_HEX_RE.test(wantSha)) throw new Error(`${key}: 非法预期完整证书指纹 ${wantSha}`);
    if (sha256 !== wantSha) {
      throw new Error(`${key}: 签名证书完整 SHA-256 (${sha256}) 不匹配预期指纹 ${wantSha}`);
    }
  } else if (wantPrefix) {
    if (!CERT_PREFIX_HEX_RE.test(wantPrefix)) throw new Error(`${key}: 非法预期证书前缀 ${wantPrefix}`);
    if (!sha256.startsWith(wantPrefix)) {
      throw new Error(`${key}: 签名证书 SHA-256 (${sha256}) 不匹配预期前缀 ${wantPrefix}`);
    }
  } else {
    throw new Error(`${key}: 缺少预期证书指纹约束（fail-closed）`);
  }

  // 4. DevBridge / sharedUserId 验尸 + 16KB 页对齐 + 引擎隔离与锁版矩阵
  verifyApkNoDevBridge(abs, { aapt2Bin, rootDir });
  const libCount = verifyLib16kAlignment(buf, eocd, cdOff, key);
  const dexAll = Buffer.concat(entries.filter((e) => /^classes\d*\.dex$/.test(e.name)).map((e) => e.data));
  const iso = checkApkIsolation({
    engine,
    locked,
    entryNames: [...byName.keys()],
    dexBuf: dexAll,
  });
  if (!iso.ok) throw new Error(`${key}: ${iso.errors.join("; ")}`);

  return { key, abs, byName, sha256, scheme, libCount, locked };
}

function httpJson(port, reqPath, token) {
  return new Promise((resolve, reject) => {
    const req = http.request({
      host: "127.0.0.1",
      port,
      path: reqPath,
      method: "GET",
      headers: token ? { "x-cc-token": token } : {},
      timeout: 5000,
    }, (res) => {
      const chunks = [];
      res.on("data", (c) => chunks.push(c));
      res.on("end", () => {
        const text = Buffer.concat(chunks).toString("utf8");
        try {
          resolve({ status: res.statusCode || 0, json: JSON.parse(text), text });
        } catch {
          resolve({ status: res.statusCode || 0, json: null, text });
        }
      });
    });
    req.on("error", reject);
    req.on("timeout", () => req.destroy(new Error("HTTP timeout")));
    req.end();
  });
}

async function runLiveGatewaySmoke(unlockedApkPath, byName, engine = "codex") {
  const isCodex = engine === "codex";
  console.log(`\n▸ [release-gate] 无锁包网关真启冒烟测试 (engine=${engine}, ${path.basename(unlockedApkPath)})`);
  const baseTmp = fs.existsSync("/tmp") ? "/tmp" : os.tmpdir();
  let tmp;
  try {
    tmp = fs.mkdtempSync(path.join(baseTmp, `${engine}-smoke-`));
  } catch {
    const fallback = path.join(os.homedir(), ".cache");
    fs.mkdirSync(fallback, { recursive: true });
    tmp = fs.mkdtempSync(path.join(fallback, `${engine}-smoke-`));
  }
  const appDir = path.join(tmp, "app");
  const homeDir = path.join(tmp, "home");
  const wsDir = path.join(homeDir, "workspace");
  const projDir = path.join(wsDir, "smoke-proj");
  const tokenFile = path.join(homeDir, ".gateway-token");
  const port = 19000 + Math.floor(Math.random() * 8000);
  const token = crypto.randomBytes(32).toString("hex");
  let child = null;
  try {
    const projCmdDir = path.join(projDir, isCodex ? ".codex" : ".claude", "commands");
    const userCmdDir = path.join(homeDir, isCodex ? ".codex" : ".claude", isCodex ? "prompts" : "commands");
    fs.mkdirSync(projCmdDir, { recursive: true });
    fs.mkdirSync(userCmdDir, { recursive: true });
    fs.writeFileSync(tokenFile, token + "\n", { mode: 0o600 });
    fs.writeFileSync(path.join(projCmdDir, "smoke-cmd.md"), "---\ndescription: Smoke Project Cmd\n---\nHello\n", "utf8");
    fs.writeFileSync(path.join(userCmdDir, "user-cmd.md"), "---\ndescription: Smoke User Prompt\n---\nWorld\n", "utf8");

    for (const [name, entry] of byName.entries()) {
      if (!name.startsWith("assets/app/")) continue;
      const rel = name.slice("assets/app/".length);
      if (!rel || rel.endsWith("/")) continue;
      const outPath = path.join(appDir, rel);
      fs.mkdirSync(path.dirname(outPath), { recursive: true });
      fs.writeFileSync(outPath, entry.data);
    }

    const filesEntry = byName.get("assets/app/FILES");
    if (!filesEntry) fail("无锁包缺少 assets/app/FILES 清单");
    const lines = filesEntry.data.toString("utf8").trim().split("\n").filter(Boolean);
    for (const line of lines) {
      const hex = line.slice(0, 64);
      const rel = line.slice(65);
      const actual = crypto.createHash("sha256").update(fs.readFileSync(path.join(appDir, rel))).digest("hex");
      if (actual !== hex) fail(`assets/app/FILES 校验失败: ${rel}`);
    }
    console.log(`  ✓ assets/app/FILES 逐文件 SHA-256 全部一致 (${lines.length} 个文件)`);

    const env = { ...process.env };
    for (const k of Object.keys(env)) {
      if (/^(?:CCAPP_|CLAUDE_CODE_|ANTHROPIC_|CODEX_|OPENAI_|APP_ENGINE$)/.test(k)
        && !["CCAPP_LD", "CCAPP_BIONIC_PRELOAD", "CCAPP_GLIBC_LIB", "CCAPP_GLIBC_PRELOAD", "CCAPP_EXEC"].includes(k)) {
        delete env[k];
      }
    }
    env.HOME = homeDir;
    if (isCodex) env.CODEX_HOME = path.join(homeDir, ".codex");
    env.CCAPP_HOME = homeDir;
    env.CCAPP_WORKSPACE = wsDir;
    env.CCAPP_ENGINE = engine;
    env.APP_ENGINE = engine;
    env.CCAPP_PORT = String(port);
    env.CCAPP_HOST = "127.0.0.1";
    env.CCAPP_UI_HOST = "127.0.0.1";
    env.CCAPP_TOKEN_FILE = tokenFile;
    env.CCAPP_GW_TOKEN = token;
    env.CCAPP_LOG = path.join(tmp, "gw.log");
    env.CCAPP_APP_DIR = appDir;

    let stderrBuf = "";
    child = spawn(process.execPath, [path.join(appDir, "server.mjs")], {
      cwd: appDir,
      env,
      stdio: ["ignore", "pipe", "pipe"],
    });
    child.stderr.on("data", (d) => { stderrBuf += d.toString("utf8"); });

    let ready = null;
    const deadline = Date.now() + 12_000;
    while (Date.now() < deadline) {
      if (child.exitCode !== null) {
        fail(`冒烟网关异常退出 (exit ${child.exitCode}): ${stderrBuf.slice(-800)}`);
      }
      try {
        const r = await httpJson(port, "/api/status", token);
        if (r.status === 200 && r.json && r.json.ok !== false) {
          ready = r.json;
          break;
        }
      } catch { /* 等待网关监听就绪 */ }
      await new Promise((r) => setTimeout(r, 200));
    }
    if (!ready) fail(`冒烟网关 12s 内未就绪: ${stderrBuf.slice(-800)}`);
    const expectedStatusEngine = expectedStatusEngineFor(engine);
    const statusEngine = validateEndpointEngine(ready, engine, "GET /api/status");
    console.log(`  ✓ GET /api/status 200 OK (engine=${statusEngine})`);

    const q = encodeURIComponent(projDir);
    const cmds = await httpJson(port, `/api/commands?dir=${q}`, token);
    if (cmds.status !== 200 || !cmds.json) fail(`GET /api/commands 失败: HTTP ${cmds.status}`);
    const cmdNames = (Array.isArray(cmds.json.scopes)
      ? cmds.json.scopes.flatMap((s) => (Array.isArray(s?.items) ? s.items : []))
      : (cmds.json.commands || cmds.json.items || [])
    ).map((x) => (typeof x === "string" ? x : x?.name)).filter(Boolean);
    if (!cmdNames.includes("smoke-cmd") || !cmdNames.includes("user-cmd")) {
      fail(`GET /api/commands 未发现项目与用户指令，实际: ${JSON.stringify(cmdNames)}`);
    }
    console.log(`  ✓ GET /api/commands?dir=... 200 OK (发现 smoke-cmd + user-cmd)`);

    const caps = await httpJson(port, `/api/capabilities?dir=${q}`, token);
    if (caps.status !== 200 || !caps.json) fail(`GET /api/capabilities 失败: HTTP ${caps.status}`);
    const capsEngine = validateEndpointEngine(caps.json, engine, "GET /api/capabilities");
    const rawCapCmds = Array.isArray(caps.json.slashCommands) ? caps.json.slashCommands : (caps.json.commands || []);
    const capCmds = rawCapCmds.map((x) => (typeof x === "string" ? x : x?.name)).filter(Boolean);
    if (!capCmds.includes("smoke-cmd") || !capCmds.includes("user-cmd")) {
      fail(`GET /api/capabilities?dir=... 未透传项目与用户指令，实际: ${JSON.stringify(capCmds)}`);
    }
    console.log(`  ✓ GET /api/capabilities?dir=... 200 OK (engine=${capsEngine}, 含 smoke-cmd + user-cmd)`);
    if (statusEngine !== expectedStatusEngine || capsEngine !== expectedStatusEngine) {
      fail(`engine 不一致: status=${statusEngine} capabilities=${capsEngine} expected=${expectedStatusEngine}`);
    }
  } finally {
    if (child && child.exitCode === null) {
      try { child.kill("SIGTERM"); } catch { /* 进程已退出 */ }
    }
    try { fs.rmSync(tmp, { recursive: true, force: true }); } catch { /* 清理临时目录失败忽略 */ }
  }
}

async function main() {
  let opts;
  try {
    opts = parseReleaseGateArgs(process.argv.slice(2));
  } catch (e) {
    fail(e.message);
  }
  const { engine, runPrebuild, runCloud, runVerifyApks, requireSmoke, certPrefix, certSha256, apksignerBin, aapt2Bin, apkArgs } = opts;
  let smokeStatus = null;

  if (runPrebuild) {
    const lintRes = runCmd(process.execPath, ["--experimental-vm-modules", "scripts/gw-lint.mjs", "--json"], "网关分层与体积静态门禁 (gw-lint)", { capture: true });
    let lintJson;
    try {
      lintJson = JSON.parse(lintRes.stdout);
    } catch (e) {
      fail(`gw-lint --json 输出解析失败: ${e.message}`);
    }
    if (!lintJson.ok || (lintJson.errors || []).length > 0) {
      fail(`gw-lint 存在错误: ${JSON.stringify(lintJson.errors)}`);
    }
    if ((lintJson.warnings || []).length > 0) {
      fail(`gw-lint 存在软警告（必须清零）: ${JSON.stringify(lintJson.warnings)}`);
    }
    console.log(`  ✓ gw-lint 0 错误 0 警告 (${lintJson.stats?.esmModules} ESM, 0 SCC, 0 隔离违规)`);

    runCmd(process.execPath, ["--test", "gateway/tests/gw-lint.test.mjs"], "gw-lint 契约单测 (gw-lint.test.mjs)");

    const suites = prebuildSuitesFor(engine);
    for (const s of suites) {
      runCmd(process.execPath, ["scripts/test.mjs", s], `核心回归套件 (${engine}): ${s}`);
    }
    if (engine === "codex") {
      runCmd(process.execPath, ["--test", "--test-name-pattern=R2\\.3|R2\\.4", "gateway/tests/codex-r2-security-storage-eco.test.mjs"], "R2.3 / R2.4 终审红军守卫合约");
    }
  }

  if (runCloud) {
    if (engine === "codex") {
      console.log("\n▸ [release-gate] 云端最新 Codex Release 联机 Ed25519 验签");
      const { fetchCodexManifest } = await import(path.join(ROOT, "gateway", "gw", "install-codex.mjs"));
      const m = await fetchCodexManifest();
      if (!m?.signature || !m?.version || !m?.asset) fail("云端 manifest 缺少必要签名或字段");
      console.log(`  ✓ 云端验签通过: tag=${m.tag} version=${m.codexVersion || m.version} asset=${m.asset}`);
    } else {
      console.log("\n▸ [release-gate] 云端最新 AGY 官方 manifest 探活校验");
      const r = await fetch("https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/android_arm64.json", {
        signal: AbortSignal.timeout(30_000),
      });
      if (!r.ok) fail(`AGY manifest HTTP ${r.status}`);
      const m = await r.json();
      const v = String(m?.version || m?.latest || m?.tag || "").replace(/^v/, "");
      if (!/^\d+\.\d+\.\d+/.test(v)) fail(`AGY manifest 缺少有效版本号: ${JSON.stringify(m).slice(0, 120)}`);
      console.log(`  ✓ AGY 云端 manifest 正常: version=${v}`);
    }
  }

  if (runVerifyApks) {
    if (apkArgs.locked36 || apkArgs.locked28) {
      fail("开源版已永久移除 BetaGate，禁止使用 --locked36 / --locked28");
    }
    const specs = [
      { key: "unlocked36", path: apkArgs.unlocked36 || apkArgs.apk36, locked: false },
      { key: "unlocked28", path: apkArgs.unlocked28 || apkArgs.apk28, locked: false },
    ].filter((x) => Boolean(x.path));
    if (!specs.length) fail("--verify-apks 至少需要提供一个 APK 路径参数");

    let sharedCert = "";
    let smokeTarget = null;
    for (const spec of specs) {
      const verified = verifyApkArtifact({
        apkPath: spec.path,
        key: spec.key,
        engine,
        locked: spec.locked,
        certSha256,
        certPrefix: certSha256 ? "" : certPrefix,
        apksignerBin,
        aapt2Bin,
        rootDir: ROOT,
      });
      if (!sharedCert) sharedCert = verified.sha256;
      else if (sharedCert !== verified.sha256) fail(`${spec.key}: 与其它 APK 签名证书不一致`);

      console.log(`  ✓ ${spec.key} (${path.basename(verified.abs)}): engine=${engine} 隔离=${spec.locked ? "锁版✓" : "无锁✓"} apksigner=✓ cert=v${verified.scheme}:${verified.sha256} 16KB_SO=${verified.libCount}`);
      if (!spec.locked && (spec.key === "unlocked36" || !smokeTarget)) {
        smokeTarget = { abs: verified.abs, byName: verified.byName };
      }
    }

    if (smokeTarget) {
      await runLiveGatewaySmoke(smokeTarget.abs, smokeTarget.byName, engine);
      smokeStatus = "PASSED";
    } else if (requireSmoke) {
      fail("--require-smoke 已启用，但本次未提供可用于网关真启冒烟的无锁包");
    } else {
      smokeStatus = "SKIPPED";
      console.log("\n⊘ [release-gate] 无锁包网关真启冒烟测试: SKIPPED（本次仅校验锁版加密 APK，未提供无锁包）");
    }
  }

  if (smokeStatus === "SKIPPED") {
    console.log(`\n✓ [release-gate] 静态与验签门禁通过 (engine=${engine}, smoke=SKIPPED)`);
  } else {
    console.log(`\n✓ [release-gate] 全部门禁检查通过 (engine=${engine}${smokeStatus ? `, smoke=${smokeStatus}` : ""})！`);
  }
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
if (isMain) {
  main().catch((err) => fail(err?.stack || err?.message || String(err)));
}
