// ─────────────────────────────────────────────────────────────────────
//  codex-models.mjs —— Codex `model/list` 动态官方模型目录与按账号缓存（L2）
//
//  职责：
//    · 通过 codex app-server 的 `model/list` RPC 分页拉取账号最新可用官方模型
//      （兼容 GPT-6.x 及多档 supportedReasoningEfforts / defaultReasoningEffort）
//    · 按 (providerId, accountId) 做内存 + 轻量落盘缓存与单飞去重
//    · 维护已知官方模型集合，供 codex-turn.mjs 避免对官方新模型误写 model_catalog.json
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { CFG, log } from "./config.mjs";
import { writeAtomic } from "./statefile.mjs";
import { DEFAULT_CODEX_POOL } from "./codex-pool.mjs";
import { computeCanonicalCatalogHash } from "./codex-pool-helpers.mjs";
import { defaultCodexHome, handleLoginCompletedNotification, readCodexOAuthSummary } from "./codex-auth.mjs";
import { isCodexInstalled } from "./install-codex.mjs";
import { redactSecrets } from "./codex-guard.mjs";
import { CODEX_OFFICIAL_BASE_INSTRUCTIONS } from "./codex-base-instructions.mjs";
import { buildCustomModelCatalog } from "./engine-catalog.mjs";
import { normalizeCodexModelList, redactAccountTag, resolveReasoningEffort } from "./model-capabilities.mjs";

export { normalizeCodexModelList };

const CACHE_TTL_MS = 10 * 60 * 1000;
const DISK_STALE_MAX_MS = 24 * 60 * 60 * 1000;
const DISK_CACHE_FILE = () => path.join(CFG.home, ".cache", "hachineo-codex-models.json");

const CACHE = new Map();       // `${providerId}::${accountId}` -> { list, at, gen, seq }
const INFLIGHT = new Map();    // `${providerId}::${accountId}::${gen}` -> Promise
const KNOWN_OFFICIAL = new Set();
const KNOWN_OFFICIAL_SCOPED = new Map(); // `${providerId}::${accountId}` -> Map<slugLower, model>
let cacheGen = 0;
let requestSeq = 0;
let diskHydrated = false;

/** 分页调用 codex app-server `model/list` RPC 并归一化 */
export async function fetchCodexModelsViaRpc(client, { maxPages = 10, timeoutMs = 15000 } = {}) {
  if (!client || typeof client.modelList !== "function") return [];
  const allRaw = [];
  const seenCursors = new Set();
  let cursor = null;
  for (let page = 0; page < maxPages; page++) {
    const params = cursor ? { cursor, includeHidden: false } : { includeHidden: false };
    const res = await client.modelList(params, timeoutMs);
    const batch = Array.isArray(res?.data) ? res.data : (Array.isArray(res?.models) ? res.models : []);
    if (batch.length) allRaw.push(...batch);
    const next = typeof res?.nextCursor === "string" ? res.nextCursor.trim() : "";
    if (!next || seenCursors.has(next)) break;
    seenCursors.add(next);
    cursor = next;
  }
  return normalizeCodexModelList(allRaw);
}

function hydrateDiskCacheOnce() {
  if (diskHydrated) return;
  diskHydrated = true;
  try {
    const j = JSON.parse(fs.readFileSync(DISK_CACHE_FILE(), "utf8"));
    if (j && Array.isArray(j.list)) {
      for (const m of j.list) {
        if (m && typeof m.id === "string" && m.id.trim()) KNOWN_OFFICIAL.add(m.id.trim().toLowerCase());
      }
    }
  } catch { /* 尚无缓存或文件损坏跳过 */ }
}

function readDiskCache(cacheKey, { maxAgeMs = DISK_STALE_MAX_MS } = {}) {
  try {
    const j = JSON.parse(fs.readFileSync(DISK_CACHE_FILE(), "utf8"));
    const at = Number(j?.at) || 0;
    if (maxAgeMs > 0 && at > 0 && Date.now() - at > maxAgeMs) return null;
    if (j && j.key === cacheKey && Array.isArray(j.list) && j.list.length && j.list.every((m) => m && typeof m.id === "string")) {
      return { at, list: j.list };
    }
  } catch { /* 读盘失败回落在线拉取 */ }
  return null;
}

function writeDiskCache(cacheKey, list) {
  if (!Array.isArray(list) || !list.length) return;
  try {
    const file = DISK_CACHE_FILE();
    fs.mkdirSync(path.dirname(file), { recursive: true });
    writeAtomic(file, JSON.stringify({ key: cacheKey, at: Date.now(), list }));
  } catch { /* 写盘失败不影响内存缓存 */ }
}

/** 登记来自官方 `model/list` 的模型 ID 与元数据集合（按 providerId::accountId 分域，避免同名跨源污染） */
export function recordOfficialCodexModels(list, { providerId = "codex-chatgpt", accountId = "*" } = {}) {
  if (!Array.isArray(list)) return;
  const scopeKey = `${String(providerId || "codex-chatgpt").trim() || "codex-chatgpt"}::${String(accountId || "*").trim() || "*"}`;
  let scoped = KNOWN_OFFICIAL_SCOPED.get(scopeKey);
  if (!scoped) { scoped = new Map(); KNOWN_OFFICIAL_SCOPED.set(scopeKey, scoped); }
  for (const m of list) {
    const id = typeof m === "string" ? m.trim() : String(m?.id || m?.slug || "").trim();
    if (!id) continue;
    const key = id.toLowerCase();
    KNOWN_OFFICIAL.add(key);
    if (m && typeof m === "object") scoped.set(key, m);
  }
}

/** 查找已缓存官方模型的元数据（含 supported_levels / default_level；按 providerId/accountId 分域，拒绝非官方厂商借用或跨账号污染） */
export function getCachedCodexModelInfo(slug, { providerId = "", accountId = "" } = {}) {
  hydrateDiskCacheOnce();
  const target = String(slug || "").trim().toLowerCase();
  if (!target) return null;
  const pid = String(providerId || "").trim();
  const isDefaultAlias = pid === "openai";
  if (pid && !isDefaultAlias && !OFFICIAL_CODEX_PROVIDERS.has(pid)) return null;
  const acct = String(accountId || "").trim();
  const wantPrefix = pid && !isDefaultAlias ? `${pid}::` : "";

  if (acct && acct !== "*") {
    if (wantPrefix) {
      const exact = KNOWN_OFFICIAL_SCOPED.get(`${pid}::${acct}`)?.get(target);
      if (exact) return exact;
      const memExact = CACHE.get(`${pid}::${acct}`)?.list?.find((m) => String(m?.id || "").trim().toLowerCase() === target);
      if (memExact) return memExact;
      const diskExact = readDiskCache(`${pid}::${acct}`)?.list?.find((m) => String(m?.id || "").trim().toLowerCase() === target);
      if (diskExact) return diskExact;
      return KNOWN_OFFICIAL_SCOPED.get(`${pid}::*`)?.get(target) || null;
    }
    for (const [k, map] of KNOWN_OFFICIAL_SCOPED.entries()) {
      if ((k.endsWith(`::${acct}`) || k.endsWith("::*")) && map.has(target)) return map.get(target);
    }
    for (const [k, entry] of CACHE.entries()) {
      if (!k.endsWith(`::${acct}`)) continue;
      const hit = (Array.isArray(entry?.list) ? entry.list : []).find((m) => String(m?.id || "").trim().toLowerCase() === target);
      if (hit) return hit;
    }
    return null;
  }

  for (const [k, map] of KNOWN_OFFICIAL_SCOPED.entries()) {
    if (wantPrefix && !k.startsWith(wantPrefix)) continue;
    if (map.has(target)) return map.get(target);
  }
  for (const [k, entry] of CACHE.entries()) {
    if (wantPrefix && !k.startsWith(wantPrefix)) continue;
    for (const m of Array.isArray(entry?.list) ? entry.list : []) {
      if (String(m?.id || "").trim().toLowerCase() === target) return m;
    }
  }
  try {
    const j = JSON.parse(fs.readFileSync(DISK_CACHE_FILE(), "utf8"));
    const at = Number(j?.at) || 0;
    const key = String(j?.key || "");
    if ((!at || Date.now() - at <= DISK_STALE_MAX_MS) && (!wantPrefix || key.startsWith(wantPrefix))) {
      for (const m of Array.isArray(j?.list) ? j.list : []) {
        if (String(m?.id || "").trim().toLowerCase() === target) return m;
      }
    }
  } catch { /* 磁盘缓存不存在或不可读时返回 null */ }
  return null;
}

/** 判定给定模型 slug 是否已知存在于官方 `model/list` 返回中 */
export function isKnownOfficialCodexModel(slug) {
  hydrateDiskCacheOnce();
  const s = String(slug || "").trim().toLowerCase();
  return Boolean(s && KNOWN_OFFICIAL.has(s));
}

/** 清空 Codex 官方模型缓存（登录完成 / 登出 / 切换账号后调用） */
export function clearCodexOfficialModelCache({ clearKnown = false } = {}) {
  cacheGen++;
  CACHE.clear();
  INFLIGHT.clear();
  KNOWN_OFFICIAL_SCOPED.clear();
  if (clearKnown) KNOWN_OFFICIAL.clear();
  try { fs.unlinkSync(DISK_CACHE_FILE()); } catch { /* 文件不存在忽略 */ }
}

async function resolveAccountId({ accountId = "", client = null, codexHome = defaultCodexHome() } = {}) {
  if (typeof accountId === "string" && accountId.trim()) return accountId.trim();
  const oauth = readCodexOAuthSummary(codexHome);
  if (oauth.accountId) return oauth.accountId;
  if (client && typeof client.accountRead === "function") {
    try {
      const r = await client.accountRead({});
      const a = r?.account;
      const id = String(a?.id || a?.accountId || a?.email || a?.planType || "").trim();
      if (id) return id;
    } catch { /* 离线或未登录回落 anonymous */ }
  }
  return "anonymous";
}

function findReusableOAuthShard(pool) {
  for (const s of pool?.shards?.values?.() || []) {
    if (!s?.client || typeof s.client.modelList !== "function") continue;
    if (s.evictOnRelease || s.forceCloseOnRelease || s.logoutEvicted) continue;
    if (typeof s.state === "string" && s.state && s.state !== "READY" && s.state !== "BUSY") continue;
    if (typeof s.client.isAlive === "function" && !s.client.isAlive()) continue;
    if (s.modelCatalogJson || s.catalogHash) continue;
    if (s.trustDomain && s.trustDomain !== "auth") continue;
    if (s.isOAuthShard || s.providerKey === "chatgpt" || s.providerKey === "codex-chatgpt") {
      return s;
    }
  }
  return null;
}

/**
 * 动态拉取 Codex 官方模型列表并按 (providerId, accountId) 缓存。
 * 离线或二进制未就绪时返回 null，由调用方优雅回退静态兜底清单。
 */
export async function fetchCodexOfficialModels({
  providerId = "codex-chatgpt",
  accountId = "",
  force = false,
  client = null,
  pool = DEFAULT_CODEX_POOL,
  codexHome = defaultCodexHome(),
  allowColdStart = true,
  timeoutMs = 15000,
} = {}) {
  const pid = String(providerId || "codex-chatgpt").trim() || "codex-chatgpt";
  const acct = await resolveAccountId({ accountId, client, codexHome });
  const cacheKey = `${pid}::${acct}`;
  const gen = cacheGen;
  const reqSeq = ++requestSeq;

  if (!force) {
    const mem = CACHE.get(cacheKey);
    if (mem && mem.gen === gen && Date.now() - mem.at < CACHE_TTL_MS && mem.list.length) {
      return mem.list;
    }
  }

  const flightKey = `${cacheKey}::${gen}`;
  if (!force && INFLIGHT.has(flightKey)) return INFLIGHT.get(flightKey);

  const commitIfLatest = (list, at, persistDisk) => {
    if (gen !== cacheGen) return;
    const prev = CACHE.get(cacheKey);
    if (prev && prev.gen === gen && (prev.seq || 0) > reqSeq) return;
    recordOfficialCodexModels(list, { providerId: pid, accountId: acct });
    CACHE.set(cacheKey, { list, at, gen, seq: reqSeq });
    if (persistDisk) writeDiskCache(cacheKey, list);
  };

  const work = (async () => {
    let activeClient = client || null;
    let reusedShard = null;
    let acquiredShard = null;
    if (!activeClient) {
      reusedShard = findReusableOAuthShard(pool);
      activeClient = reusedShard?.client || null;
    }
    if (!activeClient && allowColdStart && isCodexInstalled()) {
      try {
        acquiredShard = await pool.acquireShard({
          trustDomain: "auth",
          providerKey: "codex-chatgpt",
          authIdentity: "device-login",
          isOAuthShard: true,
          codexHomeOverride: codexHome,
          onNotification: (method, params) => {
            if (method === "account/login/completed") {
              handleLoginCompletedNotification(params);
              if (params?.success) clearCodexOfficialModelCache();
            }
          },
        });
        activeClient = acquiredShard?.client || null;
      } catch (err) {
        log(`[codex-models] 拉取官方模型冷启认证分片失败: ${redactSecrets(String(err?.message || err))}`);
      }
    }
    let pinnedReused = false;
    try {
      if (reusedShard && typeof pool?.pinRpc === "function") {
        pool.pinRpc(reusedShard);
        pinnedReused = true;
      }
      if (activeClient && typeof activeClient.modelList === "function") {
        const list = await fetchCodexModelsViaRpc(activeClient, { timeoutMs });
        if (list.length) {
          commitIfLatest(list, Date.now(), true);
          log(`[codex-models] model/list 返回 ${list.length} 个官方模型（${redactAccountTag(acct)}）: ${list.slice(0, 6).map((m) => m.id).join(", ")}`);
          return list;
        }
      }
    } catch (err) {
      log(`[codex-models] model/list RPC 失败: ${redactSecrets(String(err?.message || err))}`);
    } finally {
      if (pinnedReused) {
        try { pool?.unpinRpc?.(reusedShard); } catch { /* 解除复片 RPC 固定失败忽略 */ }
      }
      if (acquiredShard) pool.releaseShard(acquiredShard);
    }

    const disk = readDiskCache(cacheKey);
    if (disk && disk.list.length) {
      commitIfLatest(disk.list, disk.at, false);
      return disk.list;
    }
    return null;
  })().finally(() => {
    if (INFLIGHT.get(flightKey) === work) INFLIGHT.delete(flightKey);
  });

  if (!force) INFLIGHT.set(flightKey, work);
  return work;
}

// ── 自定义第三方模型 slug 目录与推理力度降级 ──────────────────────────

const BUILTIN_MODEL_RE = /^(?:gpt-[56](?:\.[0-9]+)?(?:-[a-z0-9-]+)?|codex-[a-z0-9-]+|o[34](?:-[a-z0-9-]+)?)$/i;
export const OFFICIAL_CODEX_PROVIDERS = new Set(["codex-chatgpt", "codex-openai"]);
export const COMMON_RELAY_FALLBACK_SLUGS = Object.freeze([
  "gpt-6.3-astra", "gpt-6.2-sol", "gpt-6.2-astra", "gpt-6.1-sol", "gpt-6.1-terra",
  "gpt-6-astra", "gpt-6-sol", "gpt-6-luna",
  "gpt-5.6-sol", "gpt-5.6-terra", "gpt-5.6-luna",
  "gpt-5.5", "gpt-5.4", "gpt-5.3-codex", "gpt-5.2-codex", "gpt-5.1-codex-max", "gpt-5.1-codex-mini",
  "o3", "o4-mini",
]);

export const isBuiltinCodexModelSlug = (slug) => BUILTIN_MODEL_RE.test(String(slug || "").trim());

/** 检测 codex 二进制同目录是否存在有效伴生宿主 codex-code-mode-host（Android 默认仅发布单二进制） */
export function hasCodeModeHostBinary(codexBin) {
  const raw = String(codexBin || "").trim();
  if (!raw) return false;
  const dirs = new Set([path.dirname(path.resolve(raw))]);
  try { dirs.add(path.dirname(fs.realpathSync(raw))); } catch { /* 路径不存在或无法 realpath 时忽略 */ }
  const isTest = process.env.CCAPP_TEST === "1";
  for (const dir of dirs) {
    try {
      const candidate = path.join(dir, "codex-code-mode-host");
      const lst = fs.lstatSync(candidate);
      if (lst.isSymbolicLink() || !lst.isFile() || lst.size <= 0) continue;
      if (!isTest) {
        if ((lst.mode & 0o111) === 0 || lst.size < 64) continue;
        const fd = fs.openSync(candidate, "r");
        try {
          const hdr = Buffer.alloc(4);
          if (fs.readSync(fd, hdr, 0, 4, 0) < 4) continue;
          if (hdr[0] !== 0x7f || hdr[1] !== 0x45 || hdr[2] !== 0x4c || hdr[3] !== 0x46) continue;
        } finally {
          fs.closeSync(fd);
        }
      }
      return true;
    } catch { /* 探测宿主二进制失败按不存在处理 */ }
  }
  return false;
}

/** 推理力度自动降级（精确匹配优先于排名降级，支持自定义档位） */
export function resolveCodexReasoningEffort(preferred, supportedEfforts = [], defaultEffort = "medium") {
  return resolveReasoningEffort(preferred, supportedEfforts, defaultEffort);
}

/** 计算模型目录内容的稳定 SHA-256 哈希（按 slug 归一化排序，确保顺序无关且用于分片重载判定） */
export function computeModelCatalogHash(catalogOrText) {
  return computeCanonicalCatalogHash(catalogOrText);
}

/** 读取磁盘上已有 model_catalog.json 的内容哈希 */
export function readModelCatalogHash(catalogPath) {
  if (!catalogPath) return "";
  try {
    return computeModelCatalogHash(fs.readFileSync(catalogPath, "utf8"));
  } catch { /* 目录文件尚不存在或不可读时返回空哈希 */ return ""; }
}

/** 结合内容哈希判定是否需要重载分片模型目录（混用官方 slug 时内容哈希不变，绝不触发分片抖动） */
export function shouldReloadModelCatalog({ existingHash = "", nextHash = "", existingSlugs = null, model = "", modelCatalogJson = "", isOfficial = null } = {}) {
  const prev = String(existingHash || "").trim();
  const next = String(nextHash || "").trim();
  if (!modelCatalogJson && !next) return Boolean(prev);
  if (!modelCatalogJson) return false;
  if (next) return prev !== next;
  const slug = String(model || "").trim();
  if (slug && (isBuiltinCodexModelSlug(slug) || isKnownOfficialCodexModel(slug) || (typeof isOfficial === "function" && Boolean(isOfficial(slug))))) {
    return false;
  }
  return Boolean(slug && (!existingSlugs || !existingSlugs.has(slug)));
}

function atomicWriteCatalogJson(catalogPath, jsonText) {
  let tmpPath = "";
  try {
    fs.mkdirSync(path.dirname(catalogPath), { recursive: true });
    tmpPath = `${catalogPath}.tmp-${process.pid}-${crypto.randomBytes(6).toString("hex")}`;
    fs.writeFileSync(tmpPath, jsonText, { mode: 0o600 });
    fs.renameSync(tmpPath, catalogPath);
    return true;
  } catch {
    if (tmpPath) { try { fs.unlinkSync(tmpPath); } catch { /* 临时文件不存在忽略 */ } }
    return false;
  }
}

function sanitizeOfficialModelEntry(model) {
  if (!model || typeof model !== "object") return null;
  const slug = String(model.slug || "").trim();
  if (!slug) return null;
  const copy = { ...model, slug, tool_mode: "direct" };
  if (!(typeof copy.base_instructions === "string" && copy.base_instructions.trim()) && !(typeof copy.model_messages?.instructions_template === "string" && copy.model_messages.instructions_template.trim())) {
    copy.base_instructions = CODEX_OFFICIAL_BASE_INSTRUCTIONS;
  }
  if (Array.isArray(copy.experimental_supported_tools)) {
    copy.experimental_supported_tools = copy.experimental_supported_tools.filter((t) => String(t || "").trim() !== "literature_search_query");
  }
  return copy;
}

/**
 * 为旧版缺少 Rust P3 能力的官方账号分片生成净化版 model_catalog.json：
 * 仅净化 ~/.codex/models_cache.json 中的真实官方元数据（保留 model_messages / 模态 / 窗口 / 档位），
 * 强制 tool_mode="direct" 并移除 literature_search_query。
 * 缓存缺失或不包含当前请求的官方模型时拒绝用 0.178 合成兜底覆写整份目录（交回上游动态目录）。
 */
export function ensureOfficialAndroidCompatCatalog(codexHome, {
  sourceCodexHome = defaultCodexHome(),
  modelSlug = "",
  contextWindow = 272_000,
  defaultEffort = "medium",
  extraSlugs = [],
  allowSyntheticFallback = false,
} = {}) {
  if (!codexHome) return { catalogPath: "", catalogHash: "", changed: false, slugs: [], isOfficialModel: true };
  const models = [];
  const seen = new Set();

  const srcHome = String(sourceCodexHome || "").trim();
  if (srcHome) {
    const cachePath = path.join(path.resolve(srcHome), "models_cache.json");
    try {
      const st = fs.lstatSync(cachePath);
      if (!st.isSymbolicLink() && st.isFile()) {
        const parsed = JSON.parse(fs.readFileSync(cachePath, "utf8"));
        for (const entry of Array.isArray(parsed?.models) ? parsed.models : []) {
          const clean = sanitizeOfficialModelEntry(entry);
          if (clean && !seen.has(clean.slug)) {
            seen.add(clean.slug);
            models.push(clean);
          }
        }
      }
    } catch { /* 尚无 models_cache.json 或不可读时保持空集，不合成降级假目录 */ }
  }

  const wantedSlug = String(modelSlug || "").trim();
  if (!allowSyntheticFallback) {
    if (!models.length || (wantedSlug && !seen.has(wantedSlug))) {
      return { catalogPath: "", catalogHash: "", changed: false, slugs: [], isOfficialModel: true };
    }
  } else {
    const fallbackSlugs = [wantedSlug, ...(Array.isArray(extraSlugs) ? extraSlugs : []), ...COMMON_RELAY_FALLBACK_SLUGS]
      .map((s) => String(s || "").trim())
      .filter((s) => s && !seen.has(s));
    if (fallbackSlugs.length) {
      const fallback = buildCustomModelCatalog(fallbackSlugs, { contextWindow, defaultEffort, baseInstructions: CODEX_OFFICIAL_BASE_INSTRUCTIONS });
      for (const entry of fallback.models) {
        if (entry?.slug && !seen.has(entry.slug)) {
          seen.add(entry.slug);
          models.push(entry);
        }
      }
    }
  }
  if (!models.length) {
    return { catalogPath: "", catalogHash: "", changed: false, slugs: [], isOfficialModel: true };
  }

  const catalogPath = path.join(path.resolve(codexHome), "model_catalog.json");
  const catalog = { models };
  const catalogHash = computeModelCatalogHash(catalog);
  const slugs = models.map((m) => m.slug);
  let prevRaw = "";
  try { prevRaw = fs.readFileSync(catalogPath, "utf8"); } catch { /* 首次生成忽略 */ }
  if (prevRaw && computeModelCatalogHash(prevRaw) === catalogHash) {
    return { catalogPath, catalogHash, changed: false, slugs, isOfficialModel: true };
  }
  const ok = atomicWriteCatalogJson(catalogPath, JSON.stringify(catalog, null, 2));
  if (!ok) return { catalogPath: "", catalogHash: "", changed: false, slugs: [], isOfficialModel: true };
  return { catalogPath, catalogHash, changed: true, slugs, isOfficialModel: true };
}

/** 原子写入 model_catalog.json 并返回路径与稳定内容哈希；官方提供商绝不经此覆写，中转站可按需包含官方命名模型 */
export function ensureCustomModelCatalogWithMeta(codexHome, modelSlug, {
  providerId = "",
  contextWindow = 200_000,
  defaultEffort = "medium",
  extraSlugs = [],
  windowsBySlug = null,
  isOfficial = null,
  includeBuiltinSlugs = false,
  defaultDeepSeekWindow = undefined,
} = {}) {
  const officialSlug = (s) => isBuiltinCodexModelSlug(s) || isKnownOfficialCodexModel(s) || (typeof isOfficial === "function" && Boolean(isOfficial(s)));
  const isOfficialModel = Boolean(modelSlug && officialSlug(modelSlug));
  if (OFFICIAL_CODEX_PROVIDERS.has(String(providerId || "").trim())) {
    return { catalogPath: "", catalogHash: "", changed: false, slugs: [], isOfficialModel: true };
  }
  const allowSlug = (s) => Boolean(s && (includeBuiltinSlugs || !officialSlug(s)));
  const candidates = [modelSlug, ...(Array.isArray(extraSlugs) ? extraSlugs : [])]
    .map((s) => String(s || "").trim())
    .filter(allowSlug);
  if (!candidates.length || !codexHome) {
    return { catalogPath: "", catalogHash: "", changed: false, slugs: [], isOfficialModel };
  }
  const catalogPath = path.join(path.resolve(codexHome), "model_catalog.json");
  const merged = [...candidates];
  let prevRaw = "";
  try {
    prevRaw = fs.readFileSync(catalogPath, "utf8");
    const prev = JSON.parse(prevRaw);
    for (const m of Array.isArray(prev?.models) ? prev.models : []) {
      const s = String(m?.slug || "").trim();
      if (allowSlug(s) && !merged.includes(s)) merged.push(s);
    }
  } catch { /* 首次生成或旧目录不可读忽略 */ }
  const dedupedSlugs = [...new Set(merged)];
  const effectiveWindows = windowsBySlug && typeof windowsBySlug === "object" ? { ...windowsBySlug } : {};
  const hasExplicitDsWin = defaultDeepSeekWindow !== undefined && defaultDeepSeekWindow !== null;
  if (hasExplicitDsWin && Number.isFinite(Number(defaultDeepSeekWindow)) && Number(defaultDeepSeekWindow) > 0) {
    for (const s of dedupedSlugs) {
      if (!effectiveWindows[s] && /(?:^|\/)(?:deepseek|ds-)/i.test(s)) effectiveWindows[s] = Number(defaultDeepSeekWindow);
    }
  }
  const catalog = buildCustomModelCatalog(dedupedSlugs, {
    contextWindow,
    defaultEffort,
    windowsBySlug: effectiveWindows,
    baseInstructions: CODEX_OFFICIAL_BASE_INSTRUCTIONS,
    ...(hasExplicitDsWin ? { defaultDeepSeekWindow } : {}),
  });
  const jsonText = JSON.stringify(catalog, null, 2);
  const catalogHash = computeModelCatalogHash(catalog);
  if (prevRaw && computeModelCatalogHash(prevRaw) === catalogHash) {
    return { catalogPath, catalogHash, changed: false, slugs: dedupedSlugs, isOfficialModel };
  }
  const ok = atomicWriteCatalogJson(catalogPath, jsonText);
  if (!ok) return { catalogPath: "", catalogHash: "", changed: false, slugs: [], isOfficialModel };
  return { catalogPath, catalogHash, changed: true, slugs: dedupedSlugs, isOfficialModel };
}

/** 仅为第三方中转站未知模型 slug 生成 model_catalog_json；官方提供商或 model/list 已知模型绝不覆写 */
export function ensureCustomModelCatalog(codexHome, modelSlug, opts = {}) {
  return ensureCustomModelCatalogWithMeta(codexHome, modelSlug, opts).catalogPath;
}
