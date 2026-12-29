// ─────────────────────────────────────────────────────────────────────
//  install-codex-dl.mjs —— Codex 清单验签、空间增量预检、多路并发续传与 zstd 双校验（L1 非引擎模块）
//
//  规则 #5 隔离墙：非引擎模块，仅依赖 node:*、./provider-util.mjs、./install-codex-gen.mjs、./install-codex-seal.mjs。
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import https from "node:https";
import path from "node:path";
import { Transform } from "node:stream";
import { pipeline } from "node:stream/promises";
import zlib from "node:zlib";
import { createSsrfBlockList, loadAndroidTrustedCas, resolveAndPinHost, sha256TimingSafeEqual } from "./provider-util.mjs";
import { SHA256_HEX_RE, codexInstallDir, fsyncDirSafe } from "./install-codex-gen.mjs";
import { inspectElf64Aarch64File } from "./install-codex-seal.mjs";

export const CODEX_REPO = "chenshi723/codex-android-16k";
export const DEFAULT_CODEX_RELEASE_BASE = "https://github.com/chenshi723/codex-android-16k/releases/latest/download";
export const DEFAULT_IDLE_TIMEOUT_MS = 15_000;
export const DEFAULT_CONCURRENCY = 4;
/** 固定签发公钥（与 notices.mjs / lockcheck.mjs 使用同一 HachiNeo/Codnexture 官方 Ed25519 公钥） */
export const CODEX_MANIFEST_PUBKEY_PEM =
  "-----BEGIN PUBLIC KEY-----\nMCowBQYDK2VwAyEA8yAydjQPvXfodj6yjyW4YxE8l73H1aPocPN93x+GWvg=\n-----END PUBLIC KEY-----\n";

const DEFAULT_RANGE_THRESHOLD = 1 * 1024 * 1024, MAX_MANIFEST_BYTES = 256 * 1024, MAX_REDIRECTS = 5;
const SPACE_METADATA_OVERHEAD = 2 * 1024 * 1024, SPACE_SAFETY_RESERVE = 32 * 1024 * 1024;
const VERSION_RE = /^[A-Za-z0-9._+-]{1,64}$/, ASSET_NAME_RE = /^[A-Za-z0-9._-]{1,128}\.zst$/;

export const makeInstallErr = (code, message, extra = {}) => Object.assign(new Error(message), { code, ...extra });

function parseHttpUrl(raw) {
  let u;
  try { u = new URL(String(raw || "").trim()); } catch { throw makeInstallErr("ERR_INVALID_URL", `Invalid URL: ${raw}`); }
  if (u.protocol !== "https:" && u.protocol !== "http:") throw makeInstallErr("ERR_INVALID_URL", `Unsupported protocol: ${u.protocol}`);
  if (u.username || u.password) throw makeInstallErr("ERR_INVALID_URL", "URL must not embed credentials");
  return u;
}

function sleepAbortable(ms, signal) {
  if (ms <= 0) return Promise.resolve();
  return new Promise((resolve, reject) => {
    if (signal?.aborted) { reject(makeInstallErr("ABORT_ERR", "Aborted")); return; }
    const onAbort = () => { clearTimeout(t); reject(makeInstallErr("ABORT_ERR", "Aborted")); };
    const t = setTimeout(() => { signal?.removeEventListener("abort", onAbort); resolve(); }, ms);
    t.unref?.();
    signal?.addEventListener("abort", onAbort, { once: true });
  });
}

async function ssrfRequest(rawUrl, opts = {}) {
  const method = opts.method || "GET";
  const headers = { "user-agent": "Codnexture-CodexInstaller/1.0", ...(opts.headers || {}) };
  const allowLoopback = opts.allowLoopback === true;
  const idleTimeoutMs = Number.isFinite(opts.idleTimeoutMs) && opts.idleTimeoutMs > 0 ? opts.idleTimeoutMs : DEFAULT_IDLE_TIMEOUT_MS;
  const blockList = opts.blockList || createSsrfBlockList({ allowLoopback });
  const cas = Array.isArray(opts.ca) ? opts.ca : loadAndroidTrustedCas(opts.caOpts || {});
  const maxRedirects = Number.isInteger(opts.maxRedirects) ? opts.maxRedirects : MAX_REDIRECTS;
  let currentUrl = parseHttpUrl(rawUrl);

  for (let hop = 0; hop <= maxRedirects; hop++) {
    const isHttps = currentUrl.protocol === "https:";
    const pinned = await resolveAndPinHost(currentUrl.hostname, { allowLoopback, allowTunFakeIp: isHttps, lookupFn: opts.lookupFn, blockList });
    const client = isHttps ? https : http;
    const multi = Array.isArray(pinned.addresses) && pinned.addresses.length > 1;
    const res = await new Promise((resolve, reject) => {
      let settled = false;
      const done = (fn, v) => { if (!settled) { settled = true; clearTimeout(timer); fn(v); } };
      const req = client.request({
        hostname: currentUrl.hostname.replace(/^\[|\]$/g, ""),
        port: currentUrl.port || (isHttps ? 443 : 80),
        path: currentUrl.pathname + currentUrl.search,
        method, headers, agent: false, lookup: pinned.lookup,
        ...(multi ? { autoSelectFamily: true, autoSelectFamilyAttemptTimeout: 250 } : { family: pinned.family, autoSelectFamily: false }),
        signal: opts.signal,
        ...(isHttps ? { servername: pinned.hostname, rejectUnauthorized: true, minVersion: "TLSv1.2", ...(cas.length ? { ca: cas } : {}) } : {}),
      }, (r) => done(resolve, r));
      const timer = setTimeout(() => {
        const e = makeInstallErr("ERR_IDLE_TIMEOUT", `Request header timed out after ${idleTimeoutMs}ms`);
        req.destroy(e); done(reject, e);
      }, idleTimeoutMs);
      timer.unref?.();
      req.on("error", (err) => done(reject, err));
      req.end();
    });
    const status = res.statusCode || 0;
    if ([301, 302, 303, 307, 308].includes(status) && res.headers.location) {
      res.destroy();
      if (hop === maxRedirects) throw makeInstallErr("ERR_TOO_MANY_REDIRECTS", "Too many HTTP redirects");
      currentUrl = parseHttpUrl(new URL(res.headers.location, currentUrl).toString());
      continue;
    }
    return { res, finalUrl: currentUrl.toString() };
  }
  throw makeInstallErr("ERR_TOO_MANY_REDIRECTS", "Too many HTTP redirects");
}

export function canonicalManifestPayload(manifest) {
  const keys = Object.keys(manifest).filter((k) => k !== "signature" && k !== "sig").sort();
  const ordered = {};
  for (const k of keys) ordered[k] = manifest[k];
  return Buffer.from(JSON.stringify(ordered), "utf8");
}

/** 校验并解析已拉取或本地传入的 Codex 清单对象（含可选 Ed25519 验签） */
export async function parseAndVerifyCodexManifest(raw, opts = {}, rawText = "") {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) throw makeInstallErr("ERR_MANIFEST_INVALID", "Manifest must be a JSON object");
  const releaseBase = String(opts.releaseBase || DEFAULT_CODEX_RELEASE_BASE).replace(/\/+$/, "");
  const versionRaw = raw.version ?? raw.tag ?? "";
  const version = typeof versionRaw === "string" && versionRaw.trim()
    ? versionRaw.trim()
    : (typeof raw.codex_version === "string" ? raw.codex_version.trim().split(/\s+/).pop() || "" : "");
  const tag = typeof raw.tag === "string" && raw.tag.trim() ? raw.tag.trim() : version;
  const codexVersion = typeof raw.codex_version === "string" ? raw.codex_version.trim() : "";
  const rawFilename = typeof raw.raw_filename === "string" ? raw.raw_filename.trim() : "";
  const assetRaw = raw.asset ?? raw.assetName ?? raw.file ?? raw.zst_filename;
  const asset = typeof assetRaw === "string" ? assetRaw.trim() : "";
  const sha256Zst = String(raw.sha256Zst ?? raw.sha256_zst ?? raw.zstSha256 ?? raw.zst_sha256 ?? "").trim().toLowerCase();
  const sha256Bin = String(raw.sha256Bin ?? raw.sha256_bin ?? raw.binSha256 ?? raw.raw_sha256 ?? "").trim().toLowerCase();

  if (!VERSION_RE.test(version)) throw makeInstallErr("ERR_MANIFEST_INVALID", "Manifest missing valid version");
  if (!ASSET_NAME_RE.test(asset)) throw makeInstallErr("ERR_MANIFEST_INVALID", "Manifest missing valid .zst asset name");
  if (!SHA256_HEX_RE.test(sha256Zst)) throw makeInstallErr("ERR_MANIFEST_INVALID", "Manifest missing valid sha256Zst");
  if (!SHA256_HEX_RE.test(sha256Bin)) throw makeInstallErr("ERR_MANIFEST_INVALID", "Manifest missing valid sha256Bin");

  const assetUrl = raw.url ? parseHttpUrl(raw.url).toString() : `${releaseBase}/${asset}`;
  const rawSizeZst = raw.sizeZst ?? raw.zst_size ?? raw.size;
  const rawSizeBin = raw.sizeBin ?? raw.raw_size;
  const sizeZst = Number.isSafeInteger(rawSizeZst) && rawSizeZst > 0 ? rawSizeZst : null;
  const sizeBin = Number.isSafeInteger(rawSizeBin) && rawSizeBin > 0 ? rawSizeBin : null;
  const signature = typeof (raw.signature ?? raw.sig) === "string" ? String(raw.signature ?? raw.sig).trim() : null;
  const patches = Array.isArray(raw.patches) ? raw.patches.map((x) => String(x || "").trim()).filter(Boolean) : [];
  const rawCaps = raw.capabilities && typeof raw.capabilities === "object" && !Array.isArray(raw.capabilities) ? { ...raw.capabilities } : null;
  const capabilities = rawCaps || (patches.length ? { codeModeDirectFallback: patches.some((p) => /0003|code[-_]?mode[-_]?direct[-_]?fallback|\bP3\b/i.test(p)) } : null);

  const effectivePubKey = typeof opts.verifySignature === "function" ? null
    : (opts.publicKeyPem !== undefined ? opts.publicKeyPem
      : (opts.publicKey !== undefined ? opts.publicKey
        : (!opts.allowLoopback || opts.requireSignature === true ? CODEX_MANIFEST_PUBKEY_PEM : null)));
  if (opts.requireSignature === true && typeof opts.verifySignature !== "function" && !effectivePubKey) {
    throw makeInstallErr("ERR_MANIFEST_SIGNATURE", "Manifest signature verification required");
  }
  if (typeof opts.verifySignature === "function") {
    const ok = await opts.verifySignature({ ...raw, version, tag, codexVersion, asset, rawFilename, url: assetUrl, sha256Zst, sha256Bin, signature }, rawText);
    if (!ok) throw makeInstallErr("ERR_MANIFEST_SIGNATURE", "Manifest signature verification hook rejected manifest");
  } else if (effectivePubKey) {
    if (!signature) throw makeInstallErr("ERR_MANIFEST_SIGNATURE", "Manifest missing required Ed25519 signature");
    let verified = false;
    try { verified = crypto.verify(null, canonicalManifestPayload(raw), effectivePubKey, Buffer.from(signature, "base64")); }
    catch { /* 公钥格式或签名异常按验签失败处理 */ verified = false; }
    if (!verified) throw makeInstallErr("ERR_MANIFEST_SIGNATURE", "Invalid manifest Ed25519 signature");
  }
  return { version, tag, codexVersion, asset, rawFilename, url: assetUrl, sha256Zst, sha256Bin, sizeZst, sizeBin, signature, patches, capabilities, raw };
}

export async function fetchCodexManifest(opts = {}) {
  const releaseBase = String(opts.releaseBase || DEFAULT_CODEX_RELEASE_BASE).replace(/\/+$/, "");
  const manifestUrl = opts.manifestUrl || `${releaseBase}/manifest.json`;
  const { res } = await ssrfRequest(manifestUrl, { ...opts, method: "GET", headers: { accept: "application/json" } });
  const status = res.statusCode || 0;
  if (status !== 200) { res.destroy(); throw makeInstallErr("ERR_MANIFEST_HTTP", `Failed to fetch codex manifest: HTTP ${status}`); }
  const chunks = []; let bytes = 0;
  try {
    for await (const chunk of res) {
      const b = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
      bytes += b.length;
      if (bytes > MAX_MANIFEST_BYTES) throw makeInstallErr("ERR_MANIFEST_TOO_LARGE", "Manifest exceeds size limit");
      chunks.push(b);
    }
  } finally { if (!res.destroyed) res.destroy(); }
  const rawText = Buffer.concat(chunks, bytes).toString("utf8");
  let raw;
  try { raw = JSON.parse(rawText); } catch { throw makeInstallErr("ERR_MANIFEST_INVALID", "Manifest is not valid JSON"); }
  return parseAndVerifyCodexManifest(raw, opts, rawText);
}

/** 读取并验签本地离线包目录中的 manifest.json，校验同目录非软链 .zst 文件存在且大小匹配 */
export async function loadLocalCodexManifest(localDir, opts = {}) {
  const dir = path.resolve(String(localDir || "").trim());
  let dirSt;
  try { dirSt = fs.lstatSync(dir); } catch { throw makeInstallErr("ERR_LOCAL_BUNDLE", "Local Codex directory does not exist"); }
  if (dirSt.isSymbolicLink() || !dirSt.isDirectory()) throw makeInstallErr("ERR_LOCAL_BUNDLE", "Local Codex path must be a regular directory");
  const manifestPath = path.join(dir, "manifest.json");
  let mst;
  try { mst = fs.lstatSync(manifestPath); } catch { throw makeInstallErr("ERR_MANIFEST_INVALID", "Local bundle missing manifest.json"); }
  if (mst.isSymbolicLink() || !mst.isFile() || mst.size <= 0 || mst.size > MAX_MANIFEST_BYTES) {
    throw makeInstallErr("ERR_MANIFEST_INVALID", "Local manifest.json is missing, symlinked, or exceeds size limit");
  }
  const rawText = fs.readFileSync(manifestPath, "utf8");
  let raw;
  try { raw = JSON.parse(rawText); } catch { throw makeInstallErr("ERR_MANIFEST_INVALID", "Local manifest.json is not valid JSON"); }
  const enforceSig = opts.requireSignature !== false && (!opts.allowLoopback || Boolean(opts.publicKeyPem || opts.publicKey || opts.verifySignature));
  const manifest = await parseAndVerifyCodexManifest(raw, { ...opts, requireSignature: enforceSig }, rawText);
  const zstPath = path.resolve(dir, manifest.asset);
  if (path.dirname(zstPath) !== dir) throw makeInstallErr("ERR_MANIFEST_INVALID", "Local asset path escapes bundle directory");
  let zst;
  try { zst = fs.lstatSync(zstPath); } catch { throw makeInstallErr("ERR_LOCAL_BUNDLE", `Local bundle missing asset ${manifest.asset}`); }
  if (zst.isSymbolicLink() || !zst.isFile() || zst.size <= 0) {
    throw makeInstallErr("ERR_LOCAL_BUNDLE", `Local asset ${manifest.asset} is invalid or symlinked`);
  }
  if (manifest.sizeZst && zst.size !== manifest.sizeZst) {
    throw makeInstallErr("ERR_SIZE_MISMATCH", `Local asset size ${zst.size} != manifest ${manifest.sizeZst}`);
  }
  return { manifest, zstPath, bytesZst: zst.size };
}

/** 估算持久化下载缓存中已下载且可按 expectedSha256 复用的字节数（用于跨重试空间增量预检） */
export function inspectReusablePartBytes(destPath, expectedSha256 = "") {
  const exp = String(expectedSha256 || "").trim().toLowerCase();
  try {
    const st = fs.lstatSync(destPath);
    if (!st.isSymbolicLink() && st.isFile() && st.size > 0) return st.size;
  } catch { /* 尚未落盘完整压缩包，继续检查 .part */ }
  try {
    const pst = fs.lstatSync(`${destPath}.part`);
    if (pst.isSymbolicLink() || !pst.isFile() || pst.size <= 0) return 0;
    const meta = JSON.parse(fs.readFileSync(`${destPath}.meta.json`, "utf8"));
    if (exp && String(meta?.expectedSha256 || "").trim().toLowerCase() !== exp) return 0;
    if (Array.isArray(meta?.chunks) && pst.size === meta.total) {
      return meta.chunks.reduce((s, c) => s + (Number.isInteger(c?.received) && c.received > 0 ? c.received : 0), 0);
    }
    return pst.size;
  } catch { /* 无有效续传缓存 */ return 0; }
}

/** 增量磁盘空间需求估算：尚需下载 + 尚需解压 + 元数据与留余，绝不通过删旧代换空间 */
export function estimateInstallRequiredBytes({ sizeZst = 0, sizeBin = 0, reusablePartBytes = 0, reserveBytes = SPACE_SAFETY_RESERVE } = {}) {
  const needZst = Math.max(0, Number(sizeZst || 0) - Math.max(0, Number(reusablePartBytes || 0)));
  const needBin = Math.max(0, Number(sizeBin || 0) || Math.ceil(Number(sizeZst || 0) * 3));
  return needZst + needBin + SPACE_METADATA_OVERHEAD + Math.max(0, Number(reserveBytes || 0));
}

export function getAvailableDiskBytes(targetDir) {
  let probe = path.resolve(targetDir);
  while (!fs.existsSync(probe)) {
    const parent = path.dirname(probe);
    if (parent === probe) break;
    probe = parent;
  }
  const st = fs.statfsSync(probe);
  return Number(st.bavail) * Number(st.bsize);
}

export function preflightInstallSpace(opts = {}, { sizeZst = 0, sizeBin = 0, reusablePartBytes = 0 } = {}) {
  const required = estimateInstallRequiredBytes({ sizeZst, sizeBin, reusablePartBytes, reserveBytes: opts.reserveBytes });
  const available = typeof opts.getAvailableBytes === "function"
    ? Number(opts.getAvailableBytes(codexInstallDir(opts)))
    : getAvailableDiskBytes(codexInstallDir(opts));
  if (!Number.isFinite(available) || available < required) {
    throw makeInstallErr("ERR_INSUFFICIENT_SPACE", `Insufficient storage: need ${required} bytes, available ${available} bytes`, {
      requiredBytes: required, availableBytes: available, deficitBytes: Math.max(1, required - (Number.isFinite(available) ? available : 0)),
    });
  }
  return { ok: true, requiredBytes: required, availableBytes: available };
}

async function probeRangeCapability(url, opts) {
  let acceptsRange = false, total = 0, finalUrl = url, etag = "", lastModified = "";
  try {
    const head = await ssrfRequest(url, { ...opts, method: "HEAD" });
    finalUrl = head.finalUrl;
    const st = head.res.statusCode || 0;
    const len = Number(head.res.headers["content-length"]);
    const ar = String(head.res.headers["accept-ranges"] || "").toLowerCase();
    etag = String(head.res.headers["etag"] || "").trim();
    lastModified = String(head.res.headers["last-modified"] || "").trim();
    head.res.destroy();
    if (st >= 200 && st < 300) {
      if (Number.isSafeInteger(len) && len > 0) total = len;
      if (ar.includes("bytes")) acceptsRange = true;
    }
  } catch { /* HEAD 不支持时降级 bytes=0-0 探测 */ }

  if (!acceptsRange || total <= 0) {
    const probe = await ssrfRequest(url, { ...opts, method: "GET", headers: { range: "bytes=0-0" } });
    finalUrl = probe.finalUrl;
    const st = probe.res.statusCode || 0;
    const cr = String(probe.res.headers["content-range"] || "");
    const cl = Number(probe.res.headers["content-length"]);
    if (!etag) etag = String(probe.res.headers["etag"] || "").trim();
    if (!lastModified) lastModified = String(probe.res.headers["last-modified"] || "").trim();
    probe.res.destroy();
    if (st === 206) {
      const m = /^bytes\s+0-0\/(\d+)$/i.exec(cr);
      if (m) { acceptsRange = true; total = Number(m[1]); }
    } else if (st === 200) {
      acceptsRange = false;
      if (Number.isSafeInteger(cl) && cl > 0) total = cl;
    } else if (st >= 400) {
      throw makeInstallErr("ERR_DOWNLOAD_HTTP", `Download probe failed: HTTP ${st}`);
    }
  }
  return { acceptsRange, total, finalUrl, etag, lastModified };
}

function isValidMeta(meta, total, identity = {}) {
  if (!meta || typeof meta !== "object" || meta.total !== total || !Array.isArray(meta.chunks) || !meta.chunks.length) return false;
  const hasPinnedSha = SHA256_HEX_RE.test(String(identity.expectedSha256 || ""));
  if (identity.expectedSha256 && String(meta.expectedSha256 || "").toLowerCase() !== String(identity.expectedSha256).toLowerCase()) return false;
  if (!hasPinnedSha) {
    if (identity.url && meta.url && meta.url !== identity.url) return false;
    if (identity.etag && meta.etag && meta.etag !== identity.etag) return false;
    if (identity.lastModified && meta.lastModified && meta.lastModified !== identity.lastModified) return false;
  }
  let expectedStart = 0;
  for (const c of meta.chunks) {
    if (!c || !Number.isInteger(c.start) || !Number.isInteger(c.end) || !Number.isInteger(c.received)) return false;
    if (c.start !== expectedStart || c.end < c.start || c.end >= total) return false;
    if (c.received < 0 || c.received > c.end - c.start + 1) return false;
    expectedStart = c.end + 1;
  }
  return expectedStart === total;
}

function buildChunks(total, concurrency, fixedChunkSize) {
  const chunks = [];
  if (Number.isInteger(fixedChunkSize) && fixedChunkSize > 0) {
    for (let s = 0; s < total; s += fixedChunkSize) chunks.push({ start: s, end: Math.min(total - 1, s + fixedChunkSize - 1), received: 0 });
    return chunks;
  }
  const n = Math.max(1, Math.min(concurrency, total));
  for (let i = 0; i < n; i++) {
    const start = Math.floor((total * i) / n), end = Math.floor((total * (i + 1)) / n) - 1;
    if (end >= start) chunks.push({ start, end, received: 0 });
  }
  return chunks;
}

async function writeJsonAtomicAsync(filePath, obj) {
  const tmp = `${filePath}.${process.pid}.${crypto.randomBytes(4).toString("hex")}.tmp`;
  await fs.promises.writeFile(tmp, JSON.stringify(obj), { mode: 0o600 });
  await fs.promises.rename(tmp, filePath);
}

function streamResponseToOffset(res, fh, startPos, maxBytes, idleTimeoutMs, onWritten) {
  return new Promise((resolve, reject) => {
    let written = 0, settled = false, writeChain = Promise.resolve(), idleTimer = null;
    const finish = (err) => {
      if (settled) return;
      settled = true;
      clearTimeout(idleTimer);
      res.off("data", onData); res.off("end", onEnd); res.off("error", onErr); res.off("close", onClose);
      if (err) reject(err); else resolve(written);
    };
    const armIdle = () => {
      clearTimeout(idleTimer);
      idleTimer = setTimeout(() => { const e = makeInstallErr("ERR_IDLE_TIMEOUT", `Stream stalled for ${idleTimeoutMs}ms`); res.destroy(e); finish(e); }, idleTimeoutMs);
      idleTimer.unref?.();
    };
    armIdle();
    const onData = (raw) => {
      if (settled) return;
      armIdle();
      const buf = Buffer.isBuffer(raw) ? raw : Buffer.from(raw);
      if (maxBytes != null && written + buf.length > maxBytes) {
        const e = makeInstallErr("ERR_SIZE_LIMIT_EXCEEDED", `Download stream exceeded expected cap (${maxBytes} bytes)`);
        res.destroy(e); finish(e); return;
      }
      const pos = startPos + written;
      res.pause();
      writeChain = writeChain.then(async () => {
        if (settled) return;
        let off = 0;
        while (off < buf.length) {
          const { bytesWritten } = await fh.write(buf, off, buf.length - off, pos + off);
          if (!bytesWritten) throw makeInstallErr("ERR_SHORT_WRITE", "Short write to partial file");
          off += bytesWritten;
        }
        written += buf.length;
        onWritten(buf.length);
        if (!settled && !res.destroyed) res.resume();
      }).catch((err) => { res.destroy(); finish(err); });
    };
    const onEnd = () => { writeChain.then(() => finish(null), (e) => finish(e)); };
    const onErr = (err) => { writeChain.then(() => finish(err), (e) => finish(e)); };
    const onClose = () => {
      writeChain.then(() => {
        if (settled) return;
        if (maxBytes != null && written >= maxBytes) finish(null);
        else if (!res.complete) finish(makeInstallErr("ERR_PREMATURE_CLOSE", "Stream closed prematurely"));
        else finish(null);
      }, (e) => finish(e));
    };
    res.on("data", onData); res.once("end", onEnd); res.once("error", onErr); res.once("close", onClose);
  });
}

async function downloadSingleStream(url, destPath, total, acceptsRange, opts) {
  const partPath = `${destPath}.part`, metaPath = `${destPath}.meta.json`;
  const idleTimeoutMs = opts.idleTimeoutMs ?? DEFAULT_IDLE_TIMEOUT_MS;
  const maxRetries = opts.maxRetries ?? 5, retryBaseDelayMs = opts.retryBaseDelayMs ?? 200;
  await fs.promises.mkdir(path.dirname(destPath), { recursive: true });

  let written = 0, retries = 0, lastErr = null, oldMeta = null;
  try { oldMeta = JSON.parse(await fs.promises.readFile(metaPath, "utf8")); } catch { /* 无续传元数据 */ oldMeta = null; }
  const identityMatches = !opts.expectedSha256 || (oldMeta && String(oldMeta.expectedSha256 || "").toLowerCase() === String(opts.expectedSha256).toLowerCase());
  if (!identityMatches) {
    await fs.promises.rm(partPath, { force: true }).catch(() => { /* 清理错目标旧分片忽略 */ });
    await fs.promises.rm(metaPath, { force: true }).catch(() => { /* 清理错目标元数据忽略 */ });
  } else {
    try { written = (await fs.promises.stat(partPath)).size; } catch { /* 尚无分片文件 */ written = 0; }
  }
  if (!acceptsRange || (total > 0 && written > total)) written = 0;
  await writeJsonAtomicAsync(metaPath, { url, total, expectedSha256: opts.expectedSha256 || "" }).catch(() => { /* 记录单流续传身份尽力 */ });

  for (let attempt = 0; attempt <= maxRetries; attempt++) {
    const reqHeaders = acceptsRange && written > 0 ? { range: `bytes=${written}-` } : {};
    let fh = null;
    try {
      const { res } = await ssrfRequest(url, { ...opts, method: "GET", headers: reqHeaders, idleTimeoutMs });
      const status = res.statusCode || 0;
      if (status !== 200 && status !== 206) { res.destroy(); throw makeInstallErr("ERR_DOWNLOAD_HTTP", `Download failed: HTTP ${status}`); }
      const isResume = status === 206 && written > 0;
      if (!isResume) written = 0;
      fh = await fs.promises.open(partPath, isResume ? "r+" : "w+");
      if (!isResume) await fh.truncate(0);
      const cap = opts.expectedLength > 0 ? opts.expectedLength : (total > 0 ? total : (Number(res.headers["content-length"]) > 0 ? written + Number(res.headers["content-length"]) : null));
      await streamResponseToOffset(res, fh, written, cap ? cap - written : null, idleTimeoutMs, (n) => {
        written += n;
        opts.onProgress?.({ received: written, total: cap || 0, mode: "single" });
      });
      if (cap && written !== cap) throw makeInstallErr("ERR_TRUNCATED", `Incomplete download: ${written}/${cap}`);
      await fh.sync();
      await fh.close(); fh = null;
      await fs.promises.rename(partPath, destPath);
      await fs.promises.rm(metaPath, { force: true }).catch(() => { /* 清理元数据忽略 */ });
      return { path: destPath, bytes: written, mode: "single", chunks: 1, retries };
    } catch (err) {
      if (fh) { try { await fh.close(); } catch { /* 关闭句柄忽略 */ } }
      lastErr = err;
      if (err?.code === "ERR_SSRF_BLOCKED" || err?.code === "ABORT_ERR" || err?.code === "ERR_SIZE_LIMIT_EXCEEDED" || attempt >= maxRetries) throw err;
      retries++;
      await sleepAbortable(retryBaseDelayMs * (2 ** Math.min(attempt, 4)), opts.signal);
    }
  }
  throw lastErr || makeInstallErr("ERR_DOWNLOAD_FAILED", "Single-stream download failed");
}

export async function downloadChunkedWithResume(url, destPath, opts = {}) {
  const concurrency = Math.max(1, Number.isInteger(opts.concurrency) ? opts.concurrency : DEFAULT_CONCURRENCY);
  const idleTimeoutMs = Number.isFinite(opts.idleTimeoutMs) && opts.idleTimeoutMs > 0 ? opts.idleTimeoutMs : DEFAULT_IDLE_TIMEOUT_MS;
  const maxRetries = Number.isInteger(opts.maxRetries) && opts.maxRetries >= 0 ? opts.maxRetries : 5;
  const retryBaseDelayMs = Number.isFinite(opts.retryBaseDelayMs) && opts.retryBaseDelayMs >= 0 ? opts.retryBaseDelayMs : 200;
  const minChunkedBytes = Number.isInteger(opts.minChunkedBytes) && opts.minChunkedBytes >= 0 ? opts.minChunkedBytes : DEFAULT_RANGE_THRESHOLD;

  const probe = await probeRangeCapability(url, { ...opts, idleTimeoutMs });
  if (opts.expectedLength > 0 && probe.total > 0 && probe.total !== opts.expectedLength) {
    throw makeInstallErr("ERR_SIZE_LIMIT_EXCEEDED", `Remote content length ${probe.total} != expected ${opts.expectedLength}`);
  }
  if (!probe.acceptsRange || probe.total < minChunkedBytes || concurrency <= 1) {
    return downloadSingleStream(url, destPath, probe.total, probe.acceptsRange, { ...opts, idleTimeoutMs, maxRetries, retryBaseDelayMs });
  }

  const total = probe.total;
  const partPath = `${destPath}.part`, metaPath = `${destPath}.meta.json`;
  await fs.promises.mkdir(path.dirname(destPath), { recursive: true });

  let meta = null;
  try { meta = JSON.parse(await fs.promises.readFile(metaPath, "utf8")); } catch { /* 无旧元数据 */ meta = null; }
  let partSize = -1;
  try { partSize = (await fs.promises.stat(partPath)).size; } catch { /* 无旧分片 */ partSize = -1; }
  const identity = { url, expectedSha256: opts.expectedSha256 || "", etag: probe.etag, lastModified: probe.lastModified };
  const canResume = isValidMeta(meta, total, identity) && partSize === total;
  if (!canResume) {
    await fs.promises.rm(partPath, { force: true }).catch(() => { /* 清理错目标分片忽略 */ });
    await fs.promises.rm(metaPath, { force: true }).catch(() => { /* 清理错目标元数据忽略 */ });
    meta = { url, total, expectedSha256: identity.expectedSha256, etag: probe.etag, lastModified: probe.lastModified, chunks: buildChunks(total, concurrency, opts.chunkSize) };
  }

  const fh = await fs.promises.open(partPath, canResume ? "r+" : "w+");
  let saveChain = Promise.resolve();
  const persistMeta = () => {
    const snap = { url: meta.url, total: meta.total, expectedSha256: meta.expectedSha256 || "", etag: meta.etag || "", lastModified: meta.lastModified || "", chunks: meta.chunks.map((c) => ({ ...c })) };
    saveChain = saveChain.then(() => writeJsonAtomicAsync(metaPath, snap)).catch(() => { /* 元数据落盘异常不中断 */ });
    return saveChain;
  };
  let retries = 0, downgradeSingle = false, fatalErr = null;

  try {
    if (!canResume) { await fh.truncate(total); await persistMeta(); }
    const totalDone = () => meta.chunks.reduce((sum, c) => sum + c.received, 0);
    let nextIdx = 0;
    const runWorker = async () => {
      while (!fatalErr && !downgradeSingle) {
        const idx = nextIdx++;
        if (idx >= meta.chunks.length) return;
        const chunk = meta.chunks[idx], chunkLen = chunk.end - chunk.start + 1;
        for (let attempt = 0; chunk.received < chunkLen; attempt++) {
          if (fatalErr || downgradeSingle) return;
          const from = chunk.start + chunk.received, remain = chunk.end - from + 1;
          try {
            const { res } = await ssrfRequest(url, { ...opts, method: "GET", headers: { range: `bytes=${from}-${chunk.end}` }, idleTimeoutMs });
            const st = res.statusCode || 0;
            if (st === 200) { res.destroy(); downgradeSingle = true; return; }
            if (st !== 206) { res.destroy(); throw makeInstallErr("ERR_DOWNLOAD_HTTP", `Chunk ${idx} failed: HTTP ${st}`); }
            const cr = String(res.headers["content-range"] || "");
            if (cr && !cr.toLowerCase().startsWith(`bytes ${from}-`)) { res.destroy(); throw makeInstallErr("ERR_RANGE_MISMATCH", `Unexpected Content-Range: ${cr}`); }
            await streamResponseToOffset(res, fh, from, remain, idleTimeoutMs, (n) => {
              chunk.received += n;
              opts.onProgress?.({ received: totalDone(), total, mode: "chunked", chunk: idx });
            });
            await persistMeta();
            if (chunk.received < chunkLen) throw makeInstallErr("ERR_TRUNCATED", `Chunk ${idx} incomplete (${chunk.received}/${chunkLen})`);
          } catch (err) {
            await persistMeta();
            if (err?.code === "ERR_SSRF_BLOCKED" || err?.code === "ABORT_ERR" || err?.code === "ERR_SIZE_LIMIT_EXCEEDED" || attempt >= maxRetries) { fatalErr = err; return; }
            retries++;
            await sleepAbortable(retryBaseDelayMs * (2 ** Math.min(attempt, 4)), opts.signal);
          }
        }
      }
    };
    await Promise.all(Array.from({ length: Math.min(concurrency, meta.chunks.length) }, () => runWorker()));
    await saveChain;
    if (downgradeSingle) {
      await fh.close();
      await fs.promises.rm(metaPath, { force: true }).catch(() => { /* gw-lint-allow-empty-catch: 降级单流前尽力清理分片元数据 */ });
      await fs.promises.rm(partPath, { force: true }).catch(() => { /* gw-lint-allow-empty-catch: 降级单流前尽力清理未完分片文件 */ });
      return downloadSingleStream(url, destPath, total, false, { ...opts, idleTimeoutMs, maxRetries, retryBaseDelayMs });
    }
    if (fatalErr) throw fatalErr;
    if (totalDone() !== total) throw makeInstallErr("ERR_TRUNCATED", `Chunked download incomplete: ${totalDone()}/${total}`);
    await fh.sync();
    await fh.close();
    await fs.promises.rename(partPath, destPath);
    await fs.promises.rm(metaPath, { force: true }).catch(() => { /* gw-lint-allow-empty-catch: 下载落盘后尽力清理分片元数据 */ });
    return { path: destPath, bytes: total, mode: "chunked", chunks: meta.chunks.length, retries };
  } catch (err) {
    try { await fh.close(); } catch { /* gw-lint-allow-empty-catch: 异常退出时尽力关闭文件句柄不掩盖主错 */ }
    throw err;
  }
}

export async function decompressZstdWithDualSha256(srcZstPath, dstBinPath, expected, opts = {}) {
  const expZst = String(expected?.sha256Zst ?? expected?.sha256_zst ?? expected?.zst_sha256 ?? "").trim().toLowerCase();
  const expBin = String(expected?.sha256Bin ?? expected?.sha256_bin ?? expected?.raw_sha256 ?? "").trim().toLowerCase();
  if (!SHA256_HEX_RE.test(expZst) || !SHA256_HEX_RE.test(expBin)) {
    throw makeInstallErr("ERR_INVALID_EXPECTED_HASH", "Both sha256Zst and sha256Bin (64 hex chars) are required");
  }
  const maxBytesZst = Number.isSafeInteger(expected?.maxBytesZst) && expected.maxBytesZst > 0 ? expected.maxBytesZst : 0;
  const maxBytesBin = Number.isSafeInteger(expected?.maxBytesBin) && expected.maxBytesBin > 0 ? expected.maxBytesBin : 0;
  await fs.promises.mkdir(path.dirname(dstBinPath), { recursive: true });
  const tmpPath = path.join(path.dirname(dstBinPath), `.${path.basename(dstBinPath)}.tmp-${process.pid}-${crypto.randomBytes(6).toString("hex")}`);
  const hashZst = crypto.createHash("sha256"), hashBin = crypto.createHash("sha256");
  let bytesZst = 0, bytesBin = 0;

  const tapZst = new Transform({
    transform(chunk, _, cb) {
      bytesZst += chunk.length;
      if (maxBytesZst && bytesZst > maxBytesZst) return cb(makeInstallErr("ERR_SIZE_LIMIT_EXCEEDED", `Compressed size exceeded ${maxBytesZst}`));
      hashZst.update(chunk); cb(null, chunk);
    },
  });
  const tapBin = new Transform({
    transform(chunk, _, cb) {
      bytesBin += chunk.length;
      if (maxBytesBin && bytesBin > maxBytesBin) return cb(makeInstallErr("ERR_SIZE_LIMIT_EXCEEDED", `Decompressed size exceeded ${maxBytesBin}`));
      hashBin.update(chunk); cb(null, chunk);
    },
  });

  try {
    await pipeline(fs.createReadStream(srcZstPath), tapZst, zlib.createZstdDecompress(), tapBin, fs.createWriteStream(tmpPath, { flags: "wx", mode: 0o600 }));
    const actualZst = hashZst.digest("hex"), actualBin = hashBin.digest("hex");
    if (!sha256TimingSafeEqual(actualZst, expZst)) throw makeInstallErr("ERR_SHA256_MISMATCH", `Compressed .zst SHA-256 mismatch: expected ${expZst}, got ${actualZst}`);
    if (!sha256TimingSafeEqual(actualBin, expBin)) throw makeInstallErr("ERR_SHA256_MISMATCH", `Decompressed binary SHA-256 mismatch: expected ${expBin}, got ${actualBin}`);
    const elfRes = inspectElf64Aarch64File(tmpPath, { require16k: opts.require16k === true });
    if (!elfRes.ok) throw makeInstallErr(elfRes.reason === "elf_not_16k_aligned" ? "ERR_ELF_NOT_16K" : "ERR_INVALID_ELF", `ELF check failed: ${elfRes.reason}`);
    const syncFh = await fs.promises.open(tmpPath, "r+");
    try { await syncFh.sync(); } finally { await syncFh.close(); }
    await fs.promises.chmod(tmpPath, 0o755);
    await fs.promises.rename(tmpPath, dstBinPath);
    fsyncDirSafe(path.dirname(dstBinPath));
    return { binPath: dstBinPath, bytesZst, bytesBin, sha256Zst: actualZst, sha256Bin: actualBin };
  } catch (err) {
    await fs.promises.rm(tmpPath, { force: true }).catch(() => { /* 失败清理临时文件忽略 */ });
    throw err;
  }
}
