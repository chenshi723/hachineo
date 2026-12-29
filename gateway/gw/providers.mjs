import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { CFG, log, setUpstream, tz } from "./config.mjs";
import { SETTINGS, SETTINGS_HAD_LEGACY_KEYS, clearProviderReferencesInSettings, resetRetiredProviderSettings } from "./settings-store.mjs";
import { MODEL_ID_RE, extraModelsOf } from "./model-codec.mjs";
export { MODEL_ID_RE, extraModelsOf };
import { RUNS, hasProviderAcpIdleBurst } from "./runs.mjs";
import { NEXT, readJsonObj, sendJson } from "./http.mjs";
import { readSmallFile } from "./saferead.mjs";
import { isObj, loadState, saveState, stateUnread } from "./statefile.mjs";
import { onShutdown } from "./crashguard.mjs";
import { isEnginePortsBound, proxyPort } from "./engine-port.mjs";
import { CODEX_PRESETS, engineProfile, isDynamicCodexCustomId } from "./engine-catalog.mjs";
import {
  allocateDynamicCodexId, cleanupCodexProviderRuntime, fetchKeyed, isCodexApiPreset,
  modelsUrlOk, plainRemote, syncCodexApiProviderStore, validateCodexRelayUrlAsync,
} from "./providers-sync.mjs";
export { fetchKeyed, modelsUrlOk };
import {
  RETIRED_CUSTOM_IDS, acpAuthType, activePresets, bare, buildProviderView, composeProvider,
  hasAcpKeyChannel, isAgyOnlyMode, isBuiltinEnabled, isCodexEngine, isDynamicCodexEnabled,
  isLegacyRetiredProvider, isOpenAiConfiguredModel, isOpenAiDevEnabled, openAiConfiguredModels,
  presetOf, provShape, resolveOpenAiModel, usesAcp,
} from "./provider-presets.mjs";
export {
  acpAuthType, hasAcpKeyChannel, isAgyOnlyMode, isLegacyRetiredProvider,
  isOpenAiConfiguredModel, isOpenAiDevEnabled, openAiConfiguredModels, resolveOpenAiModel, usesAcp,
};
import { runFetchProviderModels, runTestProvider } from "./provider-probe.mjs";
import { runUpsertProvider } from "./provider-upsert.mjs";

// ── 厂商配置（正式发行版 4 个内置预设：Google OAuth 订阅与企业、Gemini API Key 官方与自定义；开发版 !sealed() 额外开放 openai 交叉测试桥）──
const PROVIDERS_FILE = path.join(CFG.home, "ccapp-providers.json");
export const SEED_FILE = process.env.CCAPP_SEED || "/sdcard/DeepSeekHarness/claude-apk/config.json";

// 配置文件缺失时的最小兜底（Codex 回落 ChatGPT 订阅登录，AGY 回落 Google Antigravity）
export const BUILTIN_PROVIDER = engineProfile().builtinProvider;

const isExistingProvider = (id) => Boolean(isBuiltinEnabled(id) || (isDynamicCodexEnabled(id) && PROVIDERS_RAW.providers[id]));
export const allocateCodexCustomProviderId = () => (isCodexEngine() ? allocateDynamicCodexId(PROVIDERS_RAW.providers) : null);

// 配置提交同步信号：厂商配置提交落盘后同步通知订阅者（由 models.mjs 订阅并独占缓存世代），切掉 providers -> models 反向边。
const PROVIDER_COMMIT_LISTENERS = new Set();
let PROVIDER_COMMIT_SEQ = 0, onFetchedWindows = null;
export function registerFetchedWindowsHandler(fn) { onFetchedWindows = typeof fn === "function" ? fn : null; }
export function onProviderConfigCommitted(fn) {
  if (typeof fn !== "function") throw new TypeError("provider config listener must be a function");
  PROVIDER_COMMIT_LISTENERS.add(fn);
  return () => { PROVIDER_COMMIT_LISTENERS.delete(fn); };
}
export function providerConfigCommitSeq() { return PROVIDER_COMMIT_SEQ; }

function notifyProviderConfigCommitted(info) {
  PROVIDER_COMMIT_SEQ++;
  for (const fn of [...PROVIDER_COMMIT_LISTENERS]) {
    try { fn(info); } catch (e) { log(`[厂商] 配置变更通知回调失败：${e?.message || e}`); }
  }
}

let PROVIDERS_RAW = { active: null, providers: bare({}) };   // 配置文件原样（只含用户字段）
let PROV_DISK_H = null;    // 盘上那份最后读写时的样子（见 providersDiskCheck）
const provHash = (s) => crypto.createHash("sha256").update(s).digest("hex");
// 升级时把已下线旧预设/自定义接口迁回 antigravity 的记录（给 /api/providers 提示界面用）。
export let PROVIDER_MIGRATED_FROM = null;
let PROVIDERS_RAW_HAD_ACTIVE = false, CLEANED_LOCAL = false, CLEANED_RETIRED_OPENAI = false;
function loadProviders() {
  // 读坏了（语法错、形状不对）：原文件留底成 .bad-*（厂商 Key 都在里面），按空表起。
  const r = loadState(PROVIDERS_FILE, { shape: provShape, fallback: () => null, max: 4 << 20 });
  if (r.data) {
    PROVIDERS_RAW = r.data;
    const raw = readSmallFile(PROVIDERS_FILE, 4 << 20);
    PROV_DISK_H = raw == null ? null : provHash(raw);
  } else if (r.bad) PROV_DISK_H = null;
  PROVIDERS_RAW_HAD_ACTIVE = Boolean(PROVIDERS_RAW.active);
  const providers = bare({});
  for (const id of Object.keys(activePresets())) if (isBuiltinEnabled(id)) providers[id] = composeProvider(id, PROVIDERS_RAW.providers[id]);
  if (isCodexEngine()) {
    for (const [id, raw] of Object.entries(PROVIDERS_RAW.providers)) if (isDynamicCodexCustomId(id) && isObj(raw)) providers[id] = composeProvider(id, raw);
  }
  if (!isOpenAiDevEnabled() && PROVIDERS_RAW.providers.openai) {
    delete PROVIDERS_RAW.providers.openai;
    CLEANED_RETIRED_OPENAI = true;
    log("[厂商] 正式发行版已下线 OpenAI 兼容接口：已自动清除旧版 openai 配置与密钥");
    const base = path.join(CFG.home, ".cache", "ccapp-key");
    for (const f of [base + "-openai", base + "-term-openai"]) { try { fs.unlinkSync(f); } catch (e) { if (e?.code !== "ENOENT") log(`[厂商] 清理旧密钥缓存失败 (${path.basename(f)})：${e?.message || e}`); } }
  }
  for (const [id, raw] of Object.entries(PROVIDERS_RAW.providers)) if (!isExistingProvider(id) && !isDynamicCodexCustomId(id) && raw && typeof raw === "object") RETIRED_CUSTOM_IDS.add(id);
  const defActive = isCodexEngine() ? "codex-chatgpt" : "antigravity";
  let active = providers[PROVIDERS_RAW.active] ? PROVIDERS_RAW.active : defActive;
  if (PROVIDERS_RAW.active && !providers[PROVIDERS_RAW.active]) {
    if (isLegacyRetiredProvider(PROVIDERS_RAW.active)) {
      PROVIDER_MIGRATED_FROM = PROVIDERS_RAW.active;
      PROVIDERS_RAW.active = active;
      log(`[厂商] 旧接口 "${PROVIDER_MIGRATED_FROM}" 已移除，旧配置 active 已自动切回 ${active}`);
    } else {
      PROVIDERS_RAW.active = active;
    }
  }
  if (PROVIDERS_RAW.providers.local && !PROVIDERS_RAW.providers.local.baseUrl) {
    delete PROVIDERS_RAW.providers.local;
    CLEANED_LOCAL = true;
  }
  return { active, providers };
}

/** 该厂商在选单里算不算能用：登录类或已配密钥即可用。
 *  OpenAI 兼容接口还必须填了地址和模型名，否则 agy 那头连不上。 */
export function isProviderUsable(p) {
  if (!p) return false;
  if (p.login) return true;
  if (!keyOf(p)) return false;
  if (p.protocol === "openai") return !!(String(p.baseUrl || "").trim() && String(p.defaultModel || "").trim());
  if (p.protocol === "codex-relay") return Boolean(String(p.baseUrl || "").trim());
  return true;
}

export function isProviderVisible(id, v) {
  return !!(v && isExistingProvider(id) && v.group === (isCodexEngine() ? "codex" : "antigravity"));
}
function saveProvidersRaw() {
  // 若启动加载时因 EIO/权限故障读不到原文件，绝不用内存空表覆写磁盘（防止把用户 API Key 全抹掉，P1-29）
  if (stateUnread(PROVIDERS_FILE)) {
    throw new Error("providers file unreadable on load; refusing to overwrite");
  }
  // 随机、独占且不跟随链接的临时文件；旧固定 .tmp 或碰撞文件都不能接收凭据。
  const temp = PROVIDERS_FILE + "." + crypto.randomBytes(12).toString("hex") + ".tmp";
  let fd, created = false;
  try {
    fd = fs.openSync(temp, fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_EXCL | fs.constants.O_NOFOLLOW, 0o600);
    created = true;
    const out = JSON.stringify(PROVIDERS_RAW, null, 2);
    fs.writeFileSync(fd, out);
    fs.fsyncSync(fd);     // 先落盘再换名：掉电时不会换上一个还没写进去的空文件（密钥都在这里）
    fs.closeSync(fd); fd = undefined;
    fs.renameSync(temp, PROVIDERS_FILE);
    PROV_DISK_H = provHash(out);
  } finally {
    if (fd !== undefined) fs.closeSync(fd);
    if (created) { try { fs.unlinkSync(temp); } catch (e) { if (e?.code !== "ENOENT") log(`[厂商配置] 清理临时文件失败：${e?.message || e}`); } }
  }
  PROVIDERS_CFG = loadProviders();
}
/** 网关跑着时厂商配置以内存为准：盘上被别人改了（换接口地址就能把密钥送出去），按内存写回，返回 true（调用方记留痕）。
 *  网关没跑时改的，启动时照常读进来 */
export function providersDiskCheck() {
  if (PROV_DISK_H == null) return false;
  const raw = readSmallFile(PROVIDERS_FILE, 4 << 20);
  if (raw != null && provHash(raw) === PROV_DISK_H) return false;
  try { saveProvidersRaw(); return true; } catch (e) { log(`[厂商配置] 写回失败：${e.message}`); return false; }
}
export let PROVIDERS_CFG = loadProviders();
// MIG-10：落盘放这里做（saveProvidersRaw 内部会再调一次 loadProviders，重入时 active 已是
// antigravity，不会重复迁移）。
if (PROVIDER_MIGRATED_FROM || CLEANED_LOCAL || CLEANED_RETIRED_OPENAI) { try { saveProvidersRaw(); } catch (e) { log(`[厂商] 迁移落盘失败：${e.message}`); } }

/** 给界面看的一家：密钥只露末四位 */
function providerView(id, v) {
  return buildProviderView(id, v, { activeId: PROVIDER.id, plainRemoteFn: plainRemote });
}

let pendingCodexCleanup = null;

export function upsertProvider(id, b, opts = {}) {
  return runUpsertProvider(id, b, opts, {
    allocateCodexCustomProviderId,
    getRawProviders: () => PROVIDERS_RAW.providers,
    getProvidersCfg: () => PROVIDERS_CFG,
    getActiveProviderId: () => PROVIDER.id,
    saveProvidersRaw,
    setPendingCodexCleanup: (p) => { pendingCodexCleanup = p; },
    applyProvider,
    notifyProviderConfigCommitted,
    clearProviderKeyCache,
    providerView,
  });
}

function clearProviderKeyCache(id) {
  const safe = String(id).replace(/[^\w.-]/g, "_");
  const base = path.join(CFG.home, ".cache", "ccapp-key");
  for (const f of [base + "-" + safe, base + "-term-" + safe, ...(id === PROVIDER.id ? [base] : [])]) {
    try { fs.unlinkSync(f); } catch (e) { if (e?.code !== "ENOENT") log(`[厂商] 清理旧密钥缓存失败 (${path.basename(f)})：${e?.message || e}`); }
  }
}

/** 删除/清空一家非登录厂商的用户配置，并同步清理 Codex 凭据与运行态资源 */
export async function deleteProvider(id) {
  if (!isExistingProvider(id)) return { error: "unknown_provider", status: 400, message: tz("不支持该接口预设") };
  const pre = presetOf(id);
  if (pre.login) return { error: "cannot_delete_login_provider", status: 400, message: tz("登录类厂商无需删除密钥配置") };
  if ([...RUNS.values()].some((r) => !r.ended && r.provider === id) || hasProviderAcpIdleBurst(id)) {
    return { error: "busy", status: 409, message: tz("这一家正在用，等这一轮跑完再改地址或密钥。") };
  }
  const previous = PROVIDERS_RAW.providers[id], prevActive = PROVIDERS_RAW.active;
  delete PROVIDERS_RAW.providers[id];
  if (PROVIDERS_RAW.active === id) PROVIDERS_RAW.active = isCodexEngine() ? "codex-chatgpt" : "antigravity";
  try { saveProvidersRaw(); }
  catch (error) {
    if (previous !== undefined) PROVIDERS_RAW.providers[id] = previous;
    PROVIDERS_RAW.active = prevActive;
    throw error;
  }
  const isCodexApiDel = isCodexApiPreset(id, pre);
  if (isCodexApiDel) {
    let delSynced = false;
    try { delSynced = Boolean(syncCodexApiProviderStore({ id, deleted: true })); }
    catch (e) { log(`[provider] 清理 ${id} 凭据异常，执行回滚: ${e?.code || e?.message || e}`); }
    if (!delSynced) {
      if (previous !== undefined) PROVIDERS_RAW.providers[id] = previous;
      PROVIDERS_RAW.active = prevActive;
      try { saveProvidersRaw(); } catch (e) { log(`[provider] 删除回滚 ${id} 失败: ${e?.message || e}`); }
      return { ok: false, error: "codex_creds_delete_failed", status: 500, message: tz("清理接口凭据失败，未完成删除。") };
    }
  }
  clearProviderReferencesInSettings(id);
  if (pre.protocol === "openai" && isEnginePortsBound()) proxyPort().closeIngress();
  if (isCodexApiDel) await cleanupCodexProviderRuntime({ id, reason: "provider_delete", providersMap: PROVIDERS_CFG.providers });
  if (id === PROVIDER.id || !PROVIDERS_CFG.providers[PROVIDER.id]) applyProvider();
  notifyProviderConfigCommitted({ id, reason: "delete" });
  clearProviderKeyCache(id);
  log(`[provider] 已清除 ${id}`);
  return { ok: true, id, deleted: true, provider: PROVIDERS_CFG.providers[id] ? providerView(id, PROVIDERS_CFG.providers[id]) : null };
}

/** 验密钥：有模型清单接口就拉清单（不花钱）；没有就发一条 max_tokens=1 的消息 */
export function testProvider(id) {
  return runTestProvider(id, {
    isExistingProvider,
    getProvidersMap: () => PROVIDERS_CFG.providers,
  });
}

/** 主动向上游拉取模型清单（支持表单未保存的 baseUrl/apiKey；严禁把已保存 Key 发往不同地址） */
export function fetchProviderModels(b = {}) {
  return runFetchProviderModels(b, {
    isExistingProvider,
    getProvidersMap: () => PROVIDERS_CFG.providers,
    providerById,
    providerConfigCommitSeq,
    getOnFetchedWindows: () => onFetchedWindows,
  });
}
// ── 本机 token 账本（ccapp-billing.json）─────────────────────────────
const BILL_FILE = path.join(CFG.home, "ccapp-billing.json");
// 账本缺字段时 noteTokenDelta 会抛异常，而 server.mjs 不接 uncaughtException（整条 result 会带崩网关）。
// 读进来先补成完整形状；整体不是对象就按空账本处理。
function billShape(j, metaOut = null) {
  if (!j || typeof j !== "object" || Array.isArray(j)) return {};
  if (j.__meta && typeof j.__meta === "object" && !Array.isArray(j.__meta)) {
    if (metaOut && typeof j.__meta.lastBrainBatchId === "string" && j.__meta.lastBrainBatchId) {
      metaOut.lastBrainBatchId = j.__meta.lastBrainBatchId;
    }
    delete j.__meta;
  }
  for (const [id, b] of Object.entries(j)) {
    if (!b || typeof b !== "object" || Array.isArray(b)) { delete j[id]; continue; }
    // 数组元素也要校验：noteTokenDelta/noteBalance 直接按下标读，null/字符串会抛 TypeError 带崩网关
    if (!Array.isArray(b.spends)) b.spends = [];
    else b.spends = b.spends.filter((x) => Array.isArray(x) && x.length >= 2 && Number.isFinite(x[0]) && Number.isFinite(x[1]));
    if (!Array.isArray(b.tok)) b.tok = [];
    else b.tok = b.tok.filter((x) => Array.isArray(x) && x.length >= 4 && Number.isFinite(x[0]) && Number.isFinite(x[1]) && Number.isFinite(x[2]) && Number.isFinite(x[3]));
    if (!b.tokOld || typeof b.tokOld !== "object") b.tokOld = { in: 0, out: 0, cache: 0 };
    else for (const k of ["in", "out", "cache"]) if (typeof b.tokOld[k] !== "number") b.tokOld[k] = 0;
    if (typeof b.spentOld !== "number") b.spentOld = 0;
    if (typeof b.since !== "number") b.since = Date.now();
  }
  return j;
}
// 账本用无原型对象：provider id 为 __proto__ 时不能把 since/spends/tok 写到 Object.prototype
// 语法坏了 / 太大：原文件留底成 .bad-*，不再当空账本、500ms 后整份写回把消费历史清零（0.6.9 审计 195-Z.5）
let billLastBrainBatchId = "";
export const BILL = (() => {
  const out = Object.create(null);
  const meta = { lastBrainBatchId: "" };
  Object.assign(out, loadState(BILL_FILE, { shape: (j) => (isObj(j) ? billShape(j, meta) : undefined) }).data);
  if (meta.lastBrainBatchId) billLastBrainBatchId = meta.lastBrainBatchId;
  return out;
})();
let billSaveT = null;
let billDirty = false;
export function getBillLastBrainBatchId() { return billLastBrainBatchId; }
export function setBillLastBrainBatchId(id) {
  const next = typeof id === "string" ? id : "";
  if (billLastBrainBatchId !== next) {
    billLastBrainBatchId = next;
    billDirty = true;
  }
}
// 直接写目标文件会先截断：写一半被杀/满盘就把整个账本毁了，下次启动只能当空账本。临时文件 + fsync + 换名
export function flushBill(force = false) {
  if (!force && !billSaveT && !billDirty) return true;
  clearTimeout(billSaveT);
  billSaveT = null;
  if (!force && !billDirty) return true;
  const payload = billLastBrainBatchId ? { ...BILL, __meta: { lastBrainBatchId: billLastBrainBatchId } } : BILL;
  const ok = saveState(BILL_FILE, payload, { pretty: false });
  if (ok) billDirty = false;
  return ok;
}
const saveBill = () => { billDirty = true; clearTimeout(billSaveT); billSaveT = setTimeout(() => flushBill(false), 500); };
onShutdown("账本", () => flushBill(false));   // SIGTERM 时防抖还没到点的也写下去（195-W.2）
const billOf = (id) => {
  const b = (BILL[id] ||= {});
  b.since ||= Date.now(); b.spends ||= []; b.spentOld ||= 0; b.tok ||= []; b.tokOld ||= { in: 0, out: 0, cache: 0 };
  return b;
};
const KEEP_MS = 92 * 86400e3;   // 明细留三个月，更早的并进累计

/** 运行中的计量（usage.mjs usageMeter）每涨一次记一笔：d.i 是含缓存的输入、d.c 是其中读缓存的、d.o 输出。
 *  以前等 result 才按 result.usage 记：子代理的不在里面、中断的那轮没有 result、跨小时的全算到结束那个小时（0.6.9 审计 195-O.1/O.3/O.4）。
 *  写缓存的那部分并进输入（计量里分不出来） */
export function noteTokenDelta(id, d, tsMs = Date.now()) {
  if (!id || !d) return;
  const add = [Math.max(0, (d.i || 0) - (d.c || 0)), d.o || 0, d.c || 0];
  if (add[0] || add[1] || add[2]) noteAdd(id, add, tsMs);
}
function noteAdd(id, add, tsMs = Date.now()) {
  const b = billOf(id);
  const t = Number.isFinite(Number(tsMs)) && Number(tsMs) > 0 ? Number(tsMs) : Date.now();
  const hour = Math.floor(t / 3600e3) * 3600e3;
  const cut = Date.now() - KEEP_MS;
  if (hour < cut) {
    b.tokOld.in += add[0];
    b.tokOld.out += add[1];
    b.tokOld.cache += add[2];
  } else {
    const last = b.tok[b.tok.length - 1];
    if (last && last[0] === hour) {
      for (let i = 0; i < 3; i++) last[i + 1] += add[i];
    } else if (!last || hour > last[0]) {
      b.tok.push([hour, add[0], add[1], add[2]]);
    } else {
      let idx = -1;
      let insertAt = 0;
      for (let i = b.tok.length - 1; i >= 0; i--) {
        const h = b.tok[i][0];
        if (h === hour) { idx = i; break; }
        if (h < hour) { insertAt = i + 1; break; }
      }
      if (idx >= 0) {
        for (let i = 0; i < 3; i++) b.tok[idx][i + 1] += add[i];
      } else {
        b.tok.splice(insertAt, 0, [hour, add[0], add[1], add[2]]);
      }
    }
    while (b.tok.length && b.tok[0][0] < cut) {
      const x = b.tok.shift();
      b.tokOld.in += x[1];
      b.tokOld.out += x[2];
      b.tokOld.cache += x[3];
    }
  }
  saveBill();
}

async function billingInfo(id) {
  const v = isExistingProvider(id) ? PROVIDERS_CFG.providers[id] : null;
  if (!v) return { error: tz("没有这家厂商") };
  const out = { id, kind: "none", hasKey: !!String(v.apiKey || "").trim() };
  const b = BILL[id];
  if (b) Object.assign(out, { since: b.since, tok: b.tok, tokOld: b.tokOld });
  return out;
}

export let PROVIDER = BUILTIN_PROVIDER;

/** 取密钥：登录类厂商恒为 null，其余仅认当前条目自带 apiKey 或内置厂商的 apiKeyEnv（绝不向历史配置文件回落） */
function loadApiKey(p) {
  if (!p || p.login) return null;
  if (p.apiKey) return String(p.apiKey).trim();
  // apiKeyEnv 只认内置厂商的（地址是我们定的）；自定义接口的配置能分享导入，填个别的变量名就把网关环境里的值送去它的地址（v0513b 低-1）
  if (p.apiKeyEnv && !p.custom && /^[A-Z][A-Z0-9_]{0,63}$/.test(p.apiKeyEnv) && process.env[p.apiKeyEnv]) {
    return String(process.env[p.apiKeyEnv]).trim();
  }
  return null;
}

export let API_KEY = null;   // 在 SETTINGS 载入后按「生效厂商」解析
/** 按 id 取一家（0.3.16 起各会话可以用不同的接口）：生效的那家直接给 PROVIDER；配置里没有的给 null */
export function providerById(id) {
  if (id === "openai" && !isOpenAiDevEnabled()) return null;
  if (!id || id === PROVIDER.id) return PROVIDER;
  if (PROVIDERS_CFG && PROVIDERS_CFG.providers[id]) return pickProvider(id);
  return id === BUILTIN_PROVIDER.id ? BUILTIN_PROVIDER : null;
}
/** 只允许选择当前版本启用的官方 / Gemini 接口（开发版含 openai 调试桥） */
export function isSelectableProvider(id) {
  return !!(isExistingProvider(id) && providerById(id));
}
/** 各家能不能用（有钥匙 / 走登录），给输入栏的模型面板按接口分组用。钥匙本身不出网关 */
export function providerBrief() {
  const ids = PROVIDERS_CFG
    ? Object.entries(PROVIDERS_CFG.providers).filter(([id, v]) => isProviderVisible(id, v)).map(([id]) => id)
    : [BUILTIN_PROVIDER.id];
  // 正在用的那家总会列出来——但 agy-only 下被隐藏的 Claude 预置除外（MIG-10：已迁走，不再列出）
  if (!ids.includes(PROVIDER.id) && isProviderVisible(PROVIDER.id, PROVIDER)) ids.unshift(PROVIDER.id);
  return ids.map((id) => {
    const p = providerById(id);
    return p && { id, label: p.label || id, labelEn: p.labelEn || "", login: !!p.login,
      nativeModels: !!p.nativeModels, usable: isProviderUsable(p), noAcpKeyChannel: !hasAcpKeyChannel(p), active: id === PROVIDER.id,
      keyMode: p.login ? "login" : (keyOf(p) ? "key" : "none"), defaultModel: p.defaultModel || null };
  }).filter(Boolean);
}
/** 这一家的密钥：生效的那家用已解析好的 API_KEY，别家现取（同样的回落规则，见 loadApiKey） */
export function keyOf(p) {
  if (!p || p === PROVIDER) return API_KEY;
  if (p.id === PROVIDER.id && !p.apiKey && !p.apiKeyEnv) return API_KEY;
  return loadApiKey(p);
}

/** 应用当前厂商：更新上游与密钥（升级迁移旧配置里已移除的接口） */
const STALE_BUILTIN_MODEL_RE = /^(?:deepseek|glm-|qwen|kimi|moonshot|minimax|doubao|hunyuan|ernie|step-|yi-)/i;
let MIGRATED_MODEL_CLEARED = false;
export function applyProvider() {
  // 若全局已显式切到有效 Gemini/Antigravity 预设，旧 ccapp-providers.json 残留的 active 不得再误伤有效跟随钉选
  if (SETTINGS.provider && isExistingProvider(SETTINGS.provider)) {
    PROVIDER_MIGRATED_FROM = null;
  } else if (!SETTINGS.provider && !PROVIDER_MIGRATED_FROM && !PROVIDERS_RAW_HAD_ACTIVE && !MIGRATED_MODEL_CLEARED) {
    // 旧版 BUILTIN_PROVIDER 为 deepseek：无 active 的旧设置里若残留已下线字段、旧第三方模型名或 max 档位，同步走默认迁移清净
    if (SETTINGS_HAD_LEGACY_KEYS
      || STALE_BUILTIN_MODEL_RE.test(String(SETTINGS.model || ""))
      || STALE_BUILTIN_MODEL_RE.test(String(SETTINGS.titleModel || ""))
      || SETTINGS.effort === "max") {
      PROVIDER_MIGRATED_FROM = "deepseek";
    }
  }
  if ((SETTINGS.provider && !isExistingProvider(SETTINGS.provider))
    || (PROVIDER_MIGRATED_FROM && !MIGRATED_MODEL_CLEARED && !SETTINGS.provider && (SETTINGS.model || SETTINGS.effort || SETTINGS.titleModel))) {
    if (SETTINGS.provider && isLegacyRetiredProvider(SETTINGS.provider)) PROVIDER_MIGRATED_FROM = SETTINGS.provider;
    MIGRATED_MODEL_CLEARED = true;
    log(`[厂商] 旧接口设置已清理（${PROVIDER_MIGRATED_FROM || SETTINGS.provider || "legacy"}），已自动切回 antigravity`);
    resetRetiredProviderSettings();
  }
  PROVIDER = resolveProvider();
  setUpstream(PROVIDER.baseUrl || BUILTIN_PROVIDER.baseUrl);
  API_KEY = loadApiKey(PROVIDER);
}

// PERM_MODES 挪到 config.mjs：settings.mjs 加载时就要用，放这里会因循环依赖在单独导入时撞上暂时性死区（审查 10-30 v0.5.12 低5）
export { PERM_MODES } from "./config.mjs";

// id / explicit 放最后：条目里自带的同名字段不能盖过它们（见 composeProvider）
function pickProvider(id) { return { ...PROVIDERS_CFG.providers[id], id, explicit: !!PROVIDERS_RAW.providers[id] || !!presetOf(id) }; }
/** 生效厂商：设置里的 provider 优先，其次配置文件 active，最后内置兜底 */
function resolveProvider() {
  const want = SETTINGS.provider;
  if (PROVIDERS_CFG) {
    // explicit=true 标示条目来自现役 PRESETS 或 ccapp-providers.json 显式配置：
    // loadApiKey 仅认条目自身的 apiKey / 内置 apiKeyEnv，不再向旧版 ccapp-config.json 回落；
    // 已下线旧预设（deepseek / local / anthropic 等）的旧钉选迁移边界由 loadProviders / applyProvider 在此之前迁回 antigravity。
    const pick = pickProvider;
    if (want && PROVIDERS_CFG.providers[want]) return pick(want);
    const a = PROVIDERS_CFG.active;
    if (a && PROVIDERS_CFG.providers[a]) return pick(a);
  }
  return BUILTIN_PROVIDER;
}

// ── 路由：/api/providers /api/providers/save /api/providers/test /api/billing ──
export async function routeProviders(req, res, u, p) {
  // ── 厂商列表（供界面切换用）──
  if (req.method === "GET" && p === "/api/providers") {
    const list = Object.entries(PROVIDERS_CFG.providers)
      .filter(([id, v]) => isProviderVisible(id, v))
      .map(([id, v]) => providerView(id, v));
    return sendJson(res, 200, {
      active: PROVIDER.id,
      ...(PROVIDER_MIGRATED_FROM ? { migratedFrom: PROVIDER_MIGRATED_FROM } : {}),
      configFile: PROVIDERS_FILE,
      configFound: fs.existsSync(PROVIDERS_FILE),
      providers: list,
    });
  }
  // 存一家：仅接受当前版本启用的预设（正式发行版 4 个 Google / Gemini 预设；开发版 !sealed() 含 openai 调试桥）
  if (req.method === "POST" && p === "/api/providers/save") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const id = b.id ? String(b.id) : null;
    const pre = id ? presetOf(id) : (b.create === true && isCodexEngine() ? CODEX_PRESETS["codex-custom"] : null);
    if (pre && isCodexApiPreset(id || "codex-custom", pre)) {
      if ("baseUrl" in b && String(b.baseUrl ?? "").trim()) {
        const chk = await validateCodexRelayUrlAsync(b.baseUrl);
        if (!chk.ok) return sendJson(res, chk.status || 400, { ok: false, error: chk.error, message: chk.message });
      }
      if ("modelsUrl" in b && String(b.modelsUrl ?? "").trim()) {
        const mchk = await validateCodexRelayUrlAsync(b.modelsUrl);
        if (!mchk.ok) return sendJson(res, mchk.status || 400, { ok: false, error: mchk.error, message: mchk.message });
      }
    }
    const r = upsertProvider(id, b);
    if (pendingCodexCleanup) { const pClean = pendingCodexCleanup; pendingCodexCleanup = null; await pClean; }
    return sendJson(res, r.error ? r.status || 400 : 200, r);
  }
  if ((req.method === "POST" && p === "/api/providers/delete") || (req.method === "DELETE" && p.startsWith("/api/providers/"))) {
    let id = "";
    if (req.method === "POST") {
      const b = await readJsonObj(req, res);
      if (!b) return;
      id = String(b.id || "").trim();
    } else {
      try { id = decodeURIComponent(p.slice("/api/providers/".length)).trim(); } catch { /* 非法路径参数 */ }
    }
    const r = await deleteProvider(id);
    return sendJson(res, r.error ? r.status || 400 : 200, r);
  }
  if (req.method === "POST" && p === "/api/providers/test") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    return sendJson(res, 200, await testProvider(String(b.id || PROVIDER.id)));
  }
  if (req.method === "POST" && p === "/api/providers/fetch-models") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    return sendJson(res, 200, await fetchProviderModels(b));
  }
  if (req.method === "GET" && p === "/api/billing") {
    return sendJson(res, 200, await billingInfo(String(u.searchParams.get("id") || PROVIDER.id)));
  }
  return NEXT;
}

applyProvider();
/** 仅测试用：切换 edition.mjs _setSealed() 后重新从磁盘加载并执行封口/迁移 */
export function _reloadProvidersForTest() {
  if (!isOpenAiDevEnabled()) proxyPort().closeIngress();
  PROVIDERS_RAW = { active: null, providers: bare({}) };
  PROV_DISK_H = PROVIDER_MIGRATED_FROM = null;
  PROVIDERS_RAW_HAD_ACTIVE = CLEANED_LOCAL = CLEANED_RETIRED_OPENAI = MIGRATED_MODEL_CLEARED = false;
  RETIRED_CUSTOM_IDS.clear();
  PROVIDERS_CFG = loadProviders();
  if (PROVIDER_MIGRATED_FROM || CLEANED_LOCAL || CLEANED_RETIRED_OPENAI) {
    try { saveProvidersRaw(); } catch (e) { log(`[厂商] 迁移落盘失败：${e.message}`); }
  }
  applyProvider();
  notifyProviderConfigCommitted({ id: PROVIDER.id, reason: "reload" });
}
export const _billForTest = { billOf, billShape, noteTokenDelta, flushBill, BILL };   // 只给测试用
