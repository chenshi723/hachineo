// ─────────────────────────────────────────────────────────────────────
//  devside-versions.mjs —— AGY / Codex 版本清单查询、远端新鲜度状态与 Codex 封签补核（L2 引擎无关模块）
//
//  严格零静态导入 codex-* / install-codex*：Codex 运行期版本查询通过 housekeepPort() 委派，
//  确保 ENGINE=agy 剔除全部 Codex 模块后本模块可无依赖加载运行。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { execFile } from "node:child_process";
import { CFG, HERE, PREFIX, log, tz } from "./config.mjs";
import { sealed } from "./edition.mjs";
import { ledger } from "./claude.mjs";
import { fetchJsonCapped } from "./http.mjs";
import { ghProxyEnabled } from "./settings-store.mjs";
import { ghProxy } from "./pget.mjs";
import { termEnv } from "./terminal.mjs";
import { housekeepPort, isEnginePortsBound } from "./engine-port.mjs";

export const cmpVer = (a, b) => {
  const x = String(a).split(/[^0-9]+/).map(Number), y = String(b).split(/[^0-9]+/).map(Number);
  for (let i = 0; i < Math.max(x.length, y.length); i++) { const d = (x[i] || 0) - (y[i] || 0); if (d) return d < 0 ? -1 : 1; }
  return 0;
};

/** 统一分类远端更新检查错误类型（供 AGY 与 Codex 新鲜度状态使用） */
export function classifyUpdateErrorKind(err) {
  const code = String(err?.code || "");
  const msg = String(err?.message || err || "");
  if (code === "ERR_IDLE_TIMEOUT" || err?.name === "TimeoutError" || err?.name === "AbortError" || /timed?\s*out|timeout/i.test(msg)) return "timeout";
  if (code === "ERR_MANIFEST_SIGNATURE" || /signature/i.test(msg)) return "signature_invalid";
  if (code === "ERR_MANIFEST_INVALID" || code === "ERR_MANIFEST_TOO_LARGE" || (/not valid json|manifest/i.test(msg) && !/HTTP\s+404/i.test(msg))) return "invalid_manifest";
  if (/HTTP\s+(?:429|403)\b/i.test(msg) && /rate|limit/i.test(msg)) return "rate_limit";
  if (/HTTP\s+404\b/i.test(msg)) return "no_release";
  if (/HTTP\s+\d{3}\b/i.test(msg)) return "http_error";
  return "network";
}

const normSha256 = (s) => {
  const v = String(s || "").trim().toLowerCase();
  return /^[0-9a-f]{64}$/.test(v) ? v : "";
};

export function isCodexLocalUsable(verifyRes) {
  return Boolean(verifyRes && verifyRes.ok === true && verifyRes.level === "full");
}

export function compareUpdateVersionAndDigest({ installed = "", installedDigest = "", installedTag = "", remoteLatest = "", remoteDigest = "", remoteTag = "" } = {}) {
  if (!remoteLatest) return { hasUpdate: false, sameVersionRebuild: false };
  if (!installed) return { hasUpdate: true, sameVersionRebuild: false };
  const c = cmpVer(remoteLatest, installed);
  if (c > 0) return { hasUpdate: true, sameVersionRebuild: false };
  if (c < 0) return { hasUpdate: false, sameVersionRebuild: false };
  const rSha = normSha256(remoteDigest);
  const lSha = normSha256(installedDigest);
  if (rSha) {
    if (!lSha || rSha !== lSha) return { hasUpdate: true, sameVersionRebuild: true };
    return { hasUpdate: false, sameVersionRebuild: false };
  }
  const rTag = String(remoteTag || "").trim();
  const lTag = String(installedTag || "").trim();
  if (rTag && lTag && rTag !== lTag) return { hasUpdate: true, sameVersionRebuild: true };
  return { hasUpdate: false, sameVersionRebuild: false };
}

export function buildUpdateFreshness({
  installed = "", localUsable = false, localVerify = undefined,
  remoteLatest = "", hasUpdate = false, sameVersionRebuild = false,
  installedDigest = "", latestDigest = "", installedTag = "", latestTag = "",
  errorKind = "", prevLastVerifiedAt = 0, prevLatestVerified = "", checkedAt = Date.now(), errMsg = "",
} = {}) {
  const usable = localVerify !== undefined ? isCodexLocalUsable(localVerify) : Boolean(localUsable);
  if (!errorKind && remoteLatest) {
    return {
      installed, localUsable: usable, remoteStatus: hasUpdate ? "update_available" : "verified",
      sameVersionRebuild: Boolean(hasUpdate && sameVersionRebuild),
      installedDigest, latestDigest, installedTag, latestTag,
      latestVerified: remoteLatest, checkedAt, lastVerifiedAt: checkedAt, errorKind: "", statusText: "",
      checkFailed: false,
    };
  }
  const ek = errorKind || "no_release";
  const remoteStatus = ek === "timeout" ? "timeout"
    : (ek === "signature_invalid" || ek === "invalid_manifest") ? "invalid_manifest"
    : ek === "rate_limit" ? "rate_limit"
    : ek === "no_release" ? "no_release" : "network_error";
  const statusText = usable ? `本地可用，更新检查失败${errMsg ? `（${errMsg}）` : ""}` : (errMsg || "更新检查失败");
  return {
    installed, localUsable: usable, remoteStatus,
    sameVersionRebuild: false,
    installedDigest, latestDigest, installedTag, latestTag,
    latestVerified: prevLatestVerified || "", checkedAt, lastVerifiedAt: prevLastVerifiedAt || 0,
    errorKind: ek, statusText, checkFailed: true,
  };
}

// ── Antigravity CLI (agy) / Codex 版本清单：远端新鲜度与本地可用态分离，AGY 与 Codex 分开缓存 ──
const VERSION_CACHES = {
  codex: { at: 0, data: null, inFlight: null, lastVerifiedAt: 0, latestVerified: "" },
  agy: { at: 0, data: null, inFlight: null, lastVerifiedAt: 0, latestVerified: "" },
};
const LOCAL_AGY_VER_CACHE = new Map();

function sha256FileSync(f) {
  const h = crypto.createHash("sha256");
  const fd = fs.openSync(f, "r");
  const buf = Buffer.alloc(1 << 20);
  try {
    let n;
    while ((n = fs.readSync(fd, buf, 0, buf.length)) > 0) h.update(buf.subarray(0, n));
  } finally { fs.closeSync(fd); }
  return h.digest("hex");
}

function isLocalAgyDirValid(dest, d) {
  const dir = path.join(dest, d);
  const bin = path.join(dir, "agy");
  const mf = path.join(dir, "manifest.json");
  if (fs.existsSync(path.join(dir, ".mismatch"))) return false;
  let bst, mst;
  try {
    bst = fs.statSync(bin);
    mst = fs.statSync(mf);
    if (!bst.isFile() || !mst.isFile()) return false;
  } catch { /* 本地目录缺少二进制或清单 */ return false; }
  const fp = `${bst.ino}:${bst.size}:${Math.trunc(bst.mtimeMs)}:${Math.trunc(mst.mtimeMs)}`;
  const hit = LOCAL_AGY_VER_CACHE.get(dir);
  if (hit && hit.fp === fp) return hit.ok;
  let ok = false;
  try {
    const j = JSON.parse(fs.readFileSync(mf, "utf8"));
    if ((!j.version || j.version === d) && typeof j.sha256 === "string" && /^[0-9a-f]{64}$/.test(j.sha256)) {
      ok = sha256FileSync(bin) === j.sha256;
    }
  } catch { /* 清单解析或摘要校验失败 */ ok = false; }
  if (LOCAL_AGY_VER_CACHE.size > 64) LOCAL_AGY_VER_CACHE.clear();
  LOCAL_AGY_VER_CACHE.set(dir, { fp, ok });
  return ok;
}

const DEFAULT_AGY_MANIFEST_BASE = "https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests";
const TRUSTED_AGY_MANIFEST_ORIGINS = new Set([
  "https://antigravity.google",
  "https://antigravity-cli-auto-updater-974169037036.us-central1.run.app",
]);
const LOOPBACK_HOSTS = new Set(["127.0.0.1", "localhost", "::1", "[::1]"]);

export function resolveAgyManifestBase(raw = process.env.HACHINEO_AGY_MANIFEST_BASE, { isTest = process.env.CCAPP_TEST === "1" } = {}) {
  const s = String(raw || "").trim();
  if (!s) return DEFAULT_AGY_MANIFEST_BASE;
  let u;
  try { u = new URL(s); } catch { /* 非法 URL 回退默认官方源 */ return DEFAULT_AGY_MANIFEST_BASE; }
  if (u.username || u.password || u.search || u.hash) {
    log(`[devside] 拒绝含凭据/查询串/片段的 HACHINEO_AGY_MANIFEST_BASE：${s}`);
    return DEFAULT_AGY_MANIFEST_BASE;
  }
  const clean = `${u.origin}${u.pathname}`.replace(/\/+$/, "");
  if (u.protocol === "https:" && TRUSTED_AGY_MANIFEST_ORIGINS.has(u.origin)) return clean;
  const deployedSealed = sealed() && fs.existsSync(path.join(HERE, "FILES"));
  if (isTest && !deployedSealed && (u.protocol === "http:" || u.protocol === "https:") && LOOPBACK_HOSTS.has(u.hostname.toLowerCase())) {
    return clean;
  }
  log(`[devside] 拒绝不受信任的 HACHINEO_AGY_MANIFEST_BASE：${s}`);
  return DEFAULT_AGY_MANIFEST_BASE;
}

export const DEFAULT_CODEX_MANIFEST_URL = "https://github.com/chenshi723/codex-android-16k/releases/latest/download/manifest.json";
export function codexManifestUrls(baseUrl = DEFAULT_CODEX_MANIFEST_URL) {
  const proxied = ghProxy(baseUrl, ghProxyEnabled());
  return proxied ? [baseUrl, proxied] : [baseUrl];
}

export const normCodexVer = (s) => String(s || "").trim().replace(/^codex-cli\s+/i, "").replace(/^(?:rust-)?v/i, "");

let codexOptsOverride = null;
export function setCodexOptsOverride(o) {
  codexOptsOverride = o;
}

export function codexVersionCacheAccess() {
  return { slot: VERSION_CACHES.codex, getOverride: () => codexOptsOverride, defaultUrl: DEFAULT_CODEX_MANIFEST_URL };
}

export function clearVersionCache(resetVerified = false) {
  for (const k of ["codex", "agy"]) {
    VERSION_CACHES[k].at = 0;
    VERSION_CACHES[k].data = null;
    if (resetVerified) {
      VERSION_CACHES[k].lastVerifiedAt = 0;
      VERSION_CACHES[k].latestVerified = "";
    }
  }
}

export async function fetchAgyCliVersions(force, opts = null) {
  const slot = VERSION_CACHES.agy;
  if (!force && slot.data?.ok && Date.now() - slot.at < 600e3) return slot.data;
  if (slot.inFlight) return slot.inFlight;
  const run = (async () => {
    const checkedAt = Date.now();
    let latest = "", remoteDigest = "", lastErr = null, localVers = [], localVer = "", localDigest = "", localUsable = false;
    const arch = process.arch === "arm64" ? "arm64" : "amd64";
    const url = (process.env.CCAPP_TEST === "1" && opts?.agyManifestUrl) ? opts.agyManifestUrl : `${resolveAgyManifestBase()}/android_${arch}.json`;
    try {
      const r = await fetch(url, { signal: AbortSignal.timeout(12000) });
      if (!r.ok) throw new Error("HTTP " + r.status);
      const j = await fetchJsonCapped(r, 2 << 20);
      if (typeof j?.version === "string" && /^\d+\.\d+\.\d+/.test(j.version)) {
        latest = j.version.trim();
        remoteDigest = normSha256(j?.sha256 || "");
      } else throw Object.assign(new Error("invalid agy manifest"), { code: "ERR_MANIFEST_INVALID" });
    } catch (e) { lastErr = e; }
    const localSet = new Set(), dest = path.join(CFG.home, ".local", "share", "hachineo", "agy");
    try { for (const d of fs.readdirSync(dest)) if (/^\d+\.\d+\.\d+/.test(d) && isLocalAgyDirValid(dest, d)) localSet.add(d); } catch { /* 本地 AGY 目录尚未初始化 */ }
    localVers = [...localSet].sort((a, b) => cmpVer(b, a));
    localVer = localVers[0] || ""; localUsable = localVers.length > 0;
    if (localVer) {
      try { localDigest = normSha256(JSON.parse(fs.readFileSync(path.join(dest, localVer, "manifest.json"), "utf8"))?.sha256 || ""); }
      catch { /* 无本地摘要时仅比较版本号 */ }
    }
    if (latest) {
      const { hasUpdate, sameVersionRebuild } = compareUpdateVersionAndDigest({
        installed: localVer, installedDigest: localDigest, installedTag: "",
        remoteLatest: latest, remoteDigest, remoteTag: "",
      });
      slot.lastVerifiedAt = checkedAt; slot.latestVerified = latest;
      const fresh = buildUpdateFreshness({
        installed: localVer, localUsable,
        installedDigest: localDigest, latestDigest: remoteDigest,
        installedTag: "", latestTag: "",
        remoteLatest: latest, hasUpdate, sameVersionRebuild, checkedAt,
      });
      const versions = [...new Set([latest, ...localVers])].sort((a, b) => cmpVer(b, a));
      const data = { ok: true, versions, stable: latest, latest, ...fresh, message: "" };
      slot.at = checkedAt; slot.data = data;
      return data;
    }
    const errorKind = classifyUpdateErrorKind(lastErr);
    const fresh = buildUpdateFreshness({
      installed: localVer, localUsable,
      installedDigest: localDigest, installedTag: "",
      errorKind, prevLastVerifiedAt: slot.lastVerifiedAt, prevLatestVerified: slot.latestVerified,
      checkedAt, errMsg: lastErr?.message || "",
    });
    slot.at = 0; slot.data = null;
    const fallbackMsg = tz("取不到 Antigravity CLI 版本列表：{err}", { err: lastErr?.message || "" });
    return { ok: false, versions: localVers, stable: "", latest: "", ...fresh, message: fresh.statusText || fallbackMsg };
  })().finally(() => { if (slot.inFlight === run) slot.inFlight = null; });
  slot.inFlight = run;
  return run;
}

export async function claudeVersions(force, opts = null) {
  if (isEnginePortsBound()) return housekeepPort().fetchCliVersions(force, opts);
  return fetchAgyCliVersions(force, opts);
}

/** 已卸载、尚未安装或存在在途 .part 下载时跳过定期 Codex 封签复核，避免误报 */
export function shouldSkipCodexRecheck(opts = {}) {
  const home = opts.home || CFG.home, filesDir = opts.filesDir !== undefined ? opts.filesDir : (PREFIX ? path.dirname(PREFIX) : CFG.runtime);
  if (filesDir && (fs.existsSync(path.join(filesDir, ".codex-uninstalled")) || fs.existsSync(path.join(filesDir, ".agy-uninstalled")))) return true;
  const dir = path.join(home, ".codnexture");
  if (!fs.existsSync(path.join(dir, "current.path")) && !fs.existsSync(path.join(dir, "bin", "codex")) && !fs.existsSync(path.join(dir, "codex-install.json"))) return true;
  try {
    const tx = JSON.parse(fs.readFileSync(path.join(dir, "state", "install-tx.json"), "utf8"));
    if (tx && (tx.phase === "staging" || tx.phase === "committing")) return true;
  } catch { /* 无事务文件时忽略 */ }
  for (const d of [dir, path.join(dir, "cache"), path.join(dir, "tmp"), filesDir ? path.join(filesDir, "tmp") : ""]) {
    if (d) try { if (fs.readdirSync(d).some((f) => f.endsWith(".part"))) return true; } catch { /* 目录未就绪时跳过 */ }
  }
  try {
    for (const op of fs.readdirSync(path.join(dir, "staging"))) {
      if (fs.readdirSync(path.join(dir, "staging", op)).some((f) => f.endsWith(".part"))) return true;
    }
  } catch { /* staging 目录未就绪时跳过 */ }
  return false;
}

export function codexSealReport(seal) {
  const ver = normCodexVer(seal?.version);
  if (seal?.ok) return { msg: "Codex CLI 已完成 sha256 封签校验", detail: ver ? `v${ver}` : "" };
  const r = String(seal?.reason || "");
  if (r === "sha256_mismatch") return { msg: "Codex CLI 与本地安装封签 sha256 不符", detail: seal.expected && seal.actual ? `期望 ${String(seal.expected).slice(0, 12)}…，实际 ${String(seal.actual).slice(0, 12)}…（请到 设置 → 更新 重新安装）` : "请到 设置 → 更新 重新安装" };
  if (r === "corrupt_current_pointer") return { msg: "Codex CLI 当前代指针损坏", detail: "请到 设置 → 更新 修复或重新安装 Codex CLI" };
  if (r === "missing_or_invalid_binary" || r === "missing_binary") return { msg: "找不到 Codex CLI 程序或文件无效", detail: "请到 设置 → 更新 重新安装 Codex CLI" };
  if (r === "missing_install_seal" || r === "missing_seal" || r === "invalid_seal") return { msg: "缺少有效的 Codex CLI 本地安装封签", detail: "安装记录缺失或损坏，请到 设置 → 更新 重新安装" };
  if (r === "invalid_elf_header") return { msg: "Codex CLI 程序文件损坏或架构不匹配", detail: "二进制不是有效的 AArch64 ELF 文件，请到 设置 → 更新 重新安装" };
  if (r === "elf_not_16k_aligned") return { msg: "Codex CLI 程序文件不满足 16KB 页对齐", detail: "二进制不兼容 16KB 页大小，请到 设置 → 更新 重新安装" };
  if (r === "concurrent_modification") return { msg: "校验期间检测到 Codex CLI 文件正在变更", detail: "可能正在更新或被外部修改，稍后会自动复核" };
  return { msg: "Codex CLI 安装完整性校验未通过", detail: r ? `原因：${r}，请到 设置 → 更新 重新安装` : "请到 设置 → 更新 重新安装" };
}

/** 复核本机 Codex CLI 二进制安装封签并记入审计台账（优先走 install-codex.mjs --recheck，缺脚本时直调 verifyCodexBinarySeal） */
export function recheckCodexIntegrity(opts = {}) {
  const recordResult = (seal) => {
    const ok = !!seal?.ok, rep = codexSealReport(seal);
    log(`[codex 补核] ${ok ? "✓ 封签一致" : `✗ 封签异常 (${seal?.reason || "unknown"})`} ${seal?.binPath || ""}`.trim());
    ledger("verify", ok, rep.msg, rep.detail);
    return seal;
  };
  const script = opts.script || (process.env.CCAPP_BIN ? path.join(process.env.CCAPP_BIN, "..", "scripts", "install-codex.mjs") : "");
  const nodeBin = opts.nodeBin || (PREFIX ? path.join(PREFIX, "bin", "node") : "");
  if (!opts.directOnly && script && nodeBin && fs.existsSync(script) && fs.existsSync(nodeBin)) {
    return new Promise((resolve) => {
      execFile(nodeBin, [script, "--recheck"], { env: opts.env || termEnv(), timeout: 600000 }, (e, out) => {
        const msg = String(out || "").trim();
        let parsed = null;
        try { parsed = msg ? JSON.parse(msg) : null; } catch { /* --recheck 输出非 JSON 时按失败记录 */ }
        const seal = parsed && typeof parsed === "object" ? parsed : { ok: !e, reason: e ? `exit_${e.code ?? "err"}` : "", binPath: "" };
        resolve(recordResult(seal));
      });
    });
  }
  return import("./install-codex.mjs").then(({ verifyCodexBinarySeal }) => recordResult(verifyCodexBinarySeal({ home: opts.home || CFG.home, ...(opts.binPath ? { binPath: opts.binPath } : {}), recheck: true })));
}
