import fs from "node:fs";
import path from "node:path";
import { execFile } from "node:child_process";
import { CFG, PATHS, log } from "./config.mjs";
import { isObj, loadState, saveState, writeAtomic } from "./statefile.mjs";
import { SETTINGS } from "./settings-store.mjs";
import {
  PROVIDER, fetchKeyed, keyOf, modelsUrlOk, onProviderConfigCommitted, providerBrief, providerById,
  providerConfigCommitSeq, registerFetchedWindowsHandler, usesAcp,
} from "./providers.mjs";
import { MODEL_ID_RE, extraModelsOf, normalizeModels, okWindow } from "./model-codec.mjs";
import { EFFORT_RANK, fixedEffortOf, normalizeEffortToken, parseAgyModelsOutput, resolveReasoningEffort } from "./model-capabilities.mjs";
export { MODEL_ID_RE, extraModelsOf, normalizeModels, parseAgyModelsOutput };
import { fetchJsonCapped } from "./http.mjs";
import { authPort, clearEngineModelCache, getEngineName, listEngineModels } from "./engine-port.mjs";
import { CODEX_EFFORT_LEVELS, CODEX_FALLBACK_MODELS, engineProfile, isCodexCustomId } from "./engine-catalog.mjs";

// ── 模型清单（按厂商拉，10 分钟缓存，失败用该厂商的 fallback）─────────
// MODELS 是全局生效那家的清单（模块内 cachedModels/modelsCached 兜底读它）；每家各自的缓存在 CACHE（0.3.16 起各会话可以用不同的家）
let MODELS = null, MODELS_FOR = null;
const CACHE = new Map();   // 厂商 id → { list, at, sig }
// 清单按「这家此刻的配置」存取：保存前拿到的旧接口对象晚些才去拉，拉回来也只记在旧指纹名下，新配置读不到（#77 复核 M1）。
// MODELS_FOR 存的也是指纹：切了全局接口，上一家的 MODELS 不会被当成新家的
// 前提：接口对象的字段不原地改（改配置都走 upsertProvider / applyProvider 整体换新对象），否则 WeakMap 里的指纹会过时
const SIGS = new WeakMap();
function sigOf(p) {
  let s = SIGS.get(p);
  if (s === undefined) { s = JSON.stringify([p.id, p.baseUrl, p.modelsUrl, p.modelsAuth, p.defaultModel, p.fastModel, p.contextWindow, p.fallbackModels, p.extraModels]); SIGS.set(p, s); }
  return s;
}

/** 模型清单按什么协议猜地址、带什么认证头（MIG-12）：protocol:"gemini" 是“端点讲 Gemini 协议”
 *  的唯一声明（rem-C2），优先于 authStyle/modelsAuth 的旧猜测；旧条件保留作回退。 */
function isGeminiProvider(p) {
  return !!p && (p.protocol === "gemini" || p.authStyle === "gemini-api-key" || p.modelsAuth === "x-goog-api-key");
}

// ── 输入栏模型选单列哪几家（现役预设 / 路径：OAuth、API Key、兼容转发）──
let LOGGED_IN = null;
export function noteLoggedIn(v) { LOGGED_IN = v == null ? null : !!v; }   // null = 当没问过（测试复位用）
export function loggedInKnown() { return LOGGED_IN; }
const agySessionFilesReady = () => authPort().hasSessionFiles();
const loginReady = () => (LOGGED_IN != null ? LOGGED_IN : agySessionFilesReady());
export function providerList() {
  const hide = new Set(Array.isArray(SETTINGS.hiddenProviders) ? SETTINGS.hiddenProviders : []);
  return providerBrief().map((p) => ({
    ...p,
    usable: p.keyMode === "key" ? p.usable : p.login ? loginReady() : p.usable,
    hidden: hide.has(p.id),
  }));
}

export function isLoginMode(p = PROVIDER) {
  // 登录类厂商（订阅登录）上有杂 key 也不得出登录态：key 字段对这类厂商本无意义，
  // 存下它只是误操作；登录态只看 login 标志（C13）。杂 key 的拦截与清理见 providers.mjs 的 upsertProvider。
  return !!(p && p.login);
}

// 登录态拉不了清单（那要用令牌，我们不碰），给一份静态的；厂商配置里写了 fallbackModels 就用那份。
// 别名排前面：claude 自己把它解析成该系列的最新版，最不容易过时。
// 窗口一开始不知道（官方清单要令牌才能拉），跑过一轮后从 result.modelUsage 学到，见 learnWindow。
const LOGIN_MODELS = [
  ["gemini-4-neon", "Gemini 4 Neon"], ["gemini-4-carbon", "Gemini 4 Carbon"],
  ["gemini-4-argon", "Gemini 4 Argon"], ["gemini-4-hydrogen", "Gemini 4 Hydrogen"],
  ["gemini-3.8-flash", "Gemini 3.8 Flash"], ["gemini-3.1-pro", "Gemini 3.1 Pro"],
].map(([id, name]) => ({ id, name, context_window: 0, max_output_tokens: 0, input_modalities: ["text", "image"] }));

// claude --effort 认的全部档位（claude --help 原文：low, medium, high, xhigh, max）；
// agy acp thought_level 与 OpenAI 兼容推理档位均认 low / medium / high / xhigh。
const CLAUDE_EFFORT = ["low", "medium", "high", "xhigh", "max"];
const AGY_EFFORT = ["low", "medium", "high", "xhigh"];
const OPENAI_EFFORT = ["low", "medium", "high", "xhigh"];
export function effortLevelsOf(model, p = PROVIDER) {
  // 清单可能来自用户可改的 ccapp-providers.json：supported_levels 不是数组时不能原样返回，
  // 否则调用方的 .includes/.join 会抛 TypeError（审查 11-05）
  const lv = model && model.effort && model.effort.supported_levels;
  if (Array.isArray(lv)) return lv;
  if (p && p.protocol === "openai") return OPENAI_EFFORT;
  // 固定档位模型（effort 信息缺失时也按名字认，见 fixedEffortOf）：档位是写死的，
  // 不得回落到厂商全量档位，否则用户会调一个根本不存在的档位（C17）
  const fixed = model ? fixedEffortOf(model.id, model.name) : null;
  if (fixed) return fixed.supported_levels;
  if (p && p.group === "codex") return CODEX_EFFORT_LEVELS;
  if (p && (p.group === "antigravity" || p.authStyle === "gemini-api-key")) return AGY_EFFORT;
  return p.nativeModels ? CLAUDE_EFFORT : ["low", "high", "max"];
}

const AGY_MODELS_FILE = path.join(CFG.home, ".cache", "hachineo-agy-models.json");
const AGY_DISK_FRESH_MS = 10 * 60 * 1000;
const AGY_DISK_MAX_STALE_MS = 24 * 60 * 60 * 1000;
let AGY_RAW_INFLIGHT = null;
const FETCH_INFLIGHT = new Map();
const GUESSED = new Map();

function readAgyModelsDisk() {
  try {
    const j = JSON.parse(fs.readFileSync(AGY_MODELS_FILE, "utf8"));
    if (j && Array.isArray(j.list) && j.list.length && j.list.every((m) => m && typeof m.id === "string")) {
      if (j.bin && PATHS.agy && String(j.bin) !== String(PATHS.agy)) return null;
      return { at: Number(j.at) || 0, bin: String(j.bin || ""), list: j.list };
    }
  } catch { /* 无磁盘缓存或文件损坏回落在线拉取 */ }
  return null;
}

function writeAgyModelsDisk(list) {
  if (!Array.isArray(list) || !list.length) return;
  try {
    fs.mkdirSync(path.dirname(AGY_MODELS_FILE), { recursive: true });
    if (!writeAtomic(AGY_MODELS_FILE, JSON.stringify({ at: Date.now(), bin: PATHS.agy || "", list }))) {
      log(`[models] ⚠️ 写入模型缓存失败: ${AGY_MODELS_FILE}`);
    }
  } catch (e) {
    log(`[models] ⚠️ 创建/写入模型缓存失败 (${AGY_MODELS_FILE}): ${e?.message || e}`);
  }
}

function clearAgyModelsDisk() {
  try { fs.unlinkSync(AGY_MODELS_FILE); } catch (e) { if (e?.code !== "ENOENT") log(`[models] 清理 agy 模型缓存失败：${e?.message || e}`); }
}

export function defaultAgyModelsEnv() {
  const env = {
    ...process.env,
    HOME: CFG.home,
    NO_COLOR: "1",
    // 防止后台 `agy models` 探测触发 auto_updater.go 原地覆写二进制或拉起孤儿 dbus-daemon
    AGY_CLI_DISABLE_AUTO_UPDATE: "true",
    DBUS_SESSION_BUS_ADDRESS: process.env.DBUS_SESSION_BUS_ADDRESS || "unix:path=/nonexistent",
  };
  delete env.GEMINI_API_KEY;
  delete env.GOOGLE_GEMINI_BASE_URL;
  return env;
}

/** 共享单飞执行 `agy models`：models.mjs 与 login.mjs 共用，冷启动时避免并发拉起多个 agy 子进程 */
export function execAgyModelsShared(bin = PATHS.agy, env = null, { timeoutMs = 12000, shared = true } = {}) {
  if (!bin || !fs.existsSync(bin)) {
    return Promise.resolve({ status: 1, stdout: "", stderr: "agy not found" });
  }
  const canShare = shared && bin === PATHS.agy;
  if (canShare && AGY_RAW_INFLIGHT) return AGY_RAW_INFLIGHT;
  const baseEnv = env || defaultAgyModelsEnv();
  const runEnv = {
    ...baseEnv,
    AGY_CLI_DISABLE_AUTO_UPDATE: "true",
    DBUS_SESSION_BUS_ADDRESS: baseEnv.DBUS_SESSION_BUS_ADDRESS || "unix:path=/nonexistent",
  };
  const run = new Promise((resolve) => {
    execFile(bin, ["models"], { cwd: CFG.home, env: runEnv, encoding: "utf8", timeout: timeoutMs, maxBuffer: 2 << 20 }, (err, stdout, stderr) => {
      const status = err ? (typeof err.code === "number" ? err.code : 1) : 0;
      const errMsg = err && !stdout && !stderr ? (err.killed ? "timeout" : err.message || String(err.code || "")) : "";
      resolve({ status, stdout: String(stdout || ""), stderr: String(stderr || errMsg) });
    });
  }).finally(() => {
    if (canShare && AGY_RAW_INFLIGHT === run) AGY_RAW_INFLIGHT = null;
  });
  if (canShare) AGY_RAW_INFLIGHT = run;
  return run;
}

function fetchAgyCliModels(gen = CACHE_GEN) {
  const bin = PATHS.agy;
  if (!bin || !fs.existsSync(bin)) return Promise.resolve([]);
  return execAgyModelsShared(bin, null, { timeoutMs: 12000, shared: true }).then((r) => {
    // 优先独立解析 stdout，仅当 stdout 未解析出模型行时才回落 stderr（避免混合噪音污染）
    const fromOut = parseAgyModelsOutput(r.stdout || "");
    const list = fromOut.length ? fromOut : parseAgyModelsOutput(r.stderr || "");
    // 仅在缓存世代未变更时落盘，防止配置提交/清缓存后晚到的旧探测复活旧磁盘缓存
    if (list.length && gen === CACHE_GEN) writeAgyModelsDisk(list);
    return list;
  });
}

// 从 result.modelUsage 学到的真实窗口（按模型 id 记，落盘）—— 官方账户拿不到 /models，只能这样补
// 文件是合法原语（null / 数字）时以前 learnWindow 往它身上写属性直接 TypeError，在 child close 回调里把网关带走（P1-16 / 195-Z.9）
const windowsShape = (j) => {
  if (!isObj(j)) return undefined;
  const out = {};
  for (const [k, v] of Object.entries(j)) {
    if (!isObj(v)) continue;
    const cw = Number(v.context_window);
    if (!Number.isFinite(cw) || cw <= 0) continue;
    out[k] = { context_window: cw, max_output_tokens: Number(v.max_output_tokens) || 0 };
  }
  return out;
};
let WINDOWS = loadState(PATHS.windows, { shape: windowsShape, fallback: () => ({}) }).data;
const winKeyOf = (id, p) => (p && p.id ? `${p.id}::${id}` : id);
/** 从 result.modelUsage 学窗口并落盘（按 providerId::modelId 隔离，禁止 codex-relay/custom 合成 200k 污染全局表，#4748） */
const isCodexCustomProvider = (p) => Boolean(p && (p.protocol === "codex-relay" || isCodexCustomId(p.id) || (p.custom && p.group === "codex")));
export function learnWindow(result, p = PROVIDER) {
  if (!p || p.protocol === "openai" || isCodexCustomProvider(p)) return false;
  const acpLearnable = p.nativeModels || p.group === "antigravity" || p.group === "codex" || p.authStyle === "gemini-api-key"
    || p.authType === "gemini-api-key" || p.protocol === "gemini";
  if (!acpLearnable) return false;
  let learned = false;
  let changed = false;
  const keepBare = !p.id;
  for (const [id, u] of Object.entries((result && result.modelUsage) || {})) {
    const w = { context_window: Number(u && u.contextWindow) || 0, max_output_tokens: Number(u && u.maxOutputTokens) || 0 };
    if (!w.context_window) continue;
    learned = true;
    const k = winKeyOf(id, p);
    if (JSON.stringify(WINDOWS[k]) !== JSON.stringify(w)) { WINDOWS[k] = w; changed = true; }
    if (keepBare && k !== id && JSON.stringify(WINDOWS[id]) !== JSON.stringify(w)) { WINDOWS[id] = w; changed = true; }
  }
  if (changed) saveState(PATHS.windows, WINDOWS);
  return learned;
}
/** 持久化上游 /models 探测返回的真实上下文窗口（按 providerId::modelId 隔离，供冷启动直读而不灌入未勾选模型） */
export function rememberFetchedWindows(p, models) {
  if (!p || !p.id || p.protocol === "openai" || !Array.isArray(models) || !models.length) return false;
  let changed = false;
  for (const m of models) {
    if (!m || typeof m !== "object" || m._fallbackWin) continue;
    const id = String(m.id || "").trim();
    const cw = Number(m.context_window ?? m.contextWindow ?? 0);
    if (!id || !okWindow(cw)) continue;
    const maxOut = Number(m.max_output_tokens ?? m.maxOutputTokens ?? 0);
    const k = winKeyOf(id, p);
    const next = { context_window: cw, max_output_tokens: Number.isFinite(maxOut) && maxOut > 0 ? Math.floor(maxOut) : (Number(WINDOWS[k]?.max_output_tokens) || 0) };
    if (JSON.stringify(WINDOWS[k]) !== JSON.stringify(next)) { WINDOWS[k] = next; changed = true; }
  }
  if (changed) saveState(PATHS.windows, WINDOWS);
  return changed;
}
/** 清除某厂商名下的持久化上下文窗口缓存（删除厂商或变更上游 origin 时调用） */
export function clearProviderWindows(id) {
  const pid = String(id || "").trim();
  if (!pid) return false;
  const prefix = `${pid}::`;
  let changed = false;
  for (const k of Object.keys(WINDOWS)) {
    if (k.startsWith(prefix)) { delete WINDOWS[k]; changed = true; }
  }
  if (changed) saveState(PATHS.windows, WINDOWS);
  return changed;
}
export function withWindows(list, p = null) {
  if (p?.protocol === "openai") return list;
  // 严格按 providerId::modelId 隔离：绝不允许不同 id 的 AGY / Codex 登录预设通过裸模型名跨配置共享窗口
  const allowBare = !p || !p.id;
  return list.map((m) => {
    let w = (p?.id ? WINDOWS[winKeyOf(m.id, p)] : null) || (allowBare ? WINDOWS[m.id] : null);
    if (!w && (!p || !p.id)) {
      const suffix = `::${m.id}`;
      for (const [k, v] of Object.entries(WINDOWS)) {
        if (k.endsWith(suffix)) { w = v; break; }
      }
    }
    return w && !m.context_window ? { ...m, ...w } : m;
  });
}

// ── 自定义模型 / 声明窗口（无外部目录拉取）───────────────────────────
const stripFb = (list) => (Array.isArray(list) && list.some((m) => m && "_fallbackWin" in m) ? list.map(({ _fallbackWin, ...m }) => m) : (list || []));
const markFallback = (list) => (list || []).map((m) => (m && m.context_window > 0 ? { ...m, _fallbackWin: true } : m));
export function withConfigured(list, p) {
  if (!p || (!p.custom && p.group !== "codex") || p.login) return stripFb(list);
  const rawCw = p.contextWindow, cw = (rawCw != null && rawCw !== "" && typeof rawCw !== "boolean" && typeof rawCw !== "object" && okWindow(Number(rawCw))) ? Number(rawCw) : 0;
  const extras = extraModelsOf(p);
  const extraWin = new Map(extras.filter((e) => e.contextWindow > 0).map((e) => [e.id, e.contextWindow]));
  const winOf = (id) => extraWin.get(id) || cw;
  const ids = [...new Set([p.defaultModel, p.fastModel].filter((x) => typeof x === "string" && x))];
  const explicitIds = new Set([...ids, ...extras.map((e) => e.id)]);
  const one = (id, w) => ({ id, context_window: w, max_output_tokens: 0, input_modalities: p.inlineImages ? ["text", "image"] : ["text"], effort: null, configured: true });
  let out = !(list && list.length) ? ids.map((id) => one(id, winOf(id)))
    : list.map((raw) => {
      const { _fallbackWin, ...m } = raw, ew = extraWin.get(m.id) || 0, curWin = Number(m.context_window) || 0;
      const nextWin = ew > 0 ? ew : (!_fallbackWin && curWin > 0 ? curWin : (cw > 0 ? cw : curWin));
      const cfg = explicitIds.has(m.id);
      return (nextWin === curWin && !cfg && !("_fallbackWin" in raw)) ? m : { ...m, context_window: nextWin, ...(cfg ? { configured: true } : {}) };
    });
  const more = extras.filter((e) => !out.some((m) => m.id === e.id));
  if (more.length) out = [...out, ...more.map((e) => one(e.id, e.contextWindow || cw))];
  const miss = ids.filter((id) => !out.some((m) => m.id === id));
  if (miss.length) out = [...out, ...miss.map((id) => one(id, winOf(id)))];
  return out;
}

// 清空 / 让它过期：别的模块改不了这几个变量（ES 模块的导入是只读的），走这两个函数
// 代次：接口配置一改就加一。改之前发出去、改之后才回来的清单请求只交给当时的调用方，不再写回缓存（#77）
let CACHE_GEN = 0, REQ_SEQ = 0;
export function dropModelCache() {
  CACHE_GEN++; MODELS = null; MODELS_FOR = null; CACHE.clear(); GUESSED.clear();
  FETCH_INFLIGHT.clear(); AGY_RAW_INFLIGHT = null; clearAgyModelsDisk(); clearEngineModelCache();
}
export function expireModelCache() { CACHE_GEN++; for (const c of CACHE.values()) c.at = 0; FETCH_INFLIGHT.clear(); clearEngineModelCache(); }   // 在途的旧结果别把过期的又续上（复核 L1）
// 订阅 providers.mjs 配置提交与模型窗口持久化回调：配置落盘后立刻推进缓存世代，删除或切源时同步清窗口
registerFetchedWindowsHandler(rememberFetchedWindows);
onProviderConfigCommitted((info) => {
  if (info?.id && (info.reason === "delete" || info.baseOriginChanged)) clearProviderWindows(info.id);
  dropModelCache();
});
if (providerConfigCommitSeq() > 0) dropModelCache();

/** p：哪家（缺省 = 全局生效的）。按家各缓存 10 分钟；全局那家的结果同时放进 MODELS。
 *  guess：自定义 Gemini 端点没填清单地址时去猜 /v1beta/models。 */
export async function fetchModels(force, p = PROVIDER, { guess = false } = {}) {
  const gen = CACHE_GEN, list = await fetchModelsOf(p, force, guess);
  if (gen === CACHE_GEN && p.id === PROVIDER.id) { const c = CACHE.get(p.id); MODELS = c && c.sig === sigOf(p) ? c.list : list; MODELS_FOR = sigOf(p); }
  return list;
}
async function fetchModelsOf(p, force, guess) {
  const sig = sigOf(p), c0 = CACHE.get(p.id), c = c0 && c0.sig === sig ? c0 : null, gen = CACHE_GEN, seq = ++REQ_SEQ;
  const keep = (list, ttl = true) => {
    const cur = CACHE.get(p.id);
    if (gen === CACHE_GEN && !(cur && cur.sig === sig && cur.seq > seq)) CACHE.set(p.id, { list, at: ttl ? Date.now() : 0, sig, seq });
    return list;
  };
  if (!force && c && c.at && Date.now() - c.at < 600000) return c.list;
  const flightKey = !force ? `${p.id}|${sig}|${guess ? 1 : 0}|${gen}` : null;
  if (flightKey && FETCH_INFLIGHT.has(flightKey)) return FETCH_INFLIGHT.get(flightKey);

  const work = (async () => {
    if (isLoginMode(p)) {
      if (p.group === "codex") {
        const live = await listEngineModels({ providerId: p.id, force }).catch(() => null);
        if (Array.isArray(live) && live.length) return keep(live);
        return keep((p.fallbackModels && p.fallbackModels.length) ? p.fallbackModels : CODEX_FALLBACK_MODELS);
      }
      if (p.group === "antigravity" && PATHS.agy && fs.existsSync(PATHS.agy)) {
        let staleFallback = null;
        if (!force && authPort().hasSessionFiles()) {
          const disk = readAgyModelsDisk();
          const age = disk && disk.at > 0 ? Math.max(0, Date.now() - disk.at) : Infinity;
          if (disk && disk.list.length && age <= AGY_DISK_MAX_STALE_MS) {
            if (age <= AGY_DISK_FRESH_MS) {
              const cur = CACHE.get(p.id);
              if (gen === CACHE_GEN && !(cur && cur.sig === sig && cur.seq > seq)) {
                CACHE.set(p.id, { list: disk.list, at: disk.at, sig, seq });
              }
              return disk.list;
            }
            // 超出新鲜期但在最大陈旧窗口内：立即返回但不续新 TTL，同时后台异步刷新
            keep(disk.list, false);
            const t = setTimeout(() => {
              if (gen !== CACHE_GEN) return;
              fetchAgyCliModels(gen).then((live) => {
                if (live.length && gen === CACHE_GEN) {
                  CACHE.set(p.id, { list: live, at: Date.now(), sig, seq: ++REQ_SEQ });
                  if (p.id === PROVIDER.id && sigOf(PROVIDER) === sig) { MODELS = live; MODELS_FOR = sig; }
                }
              }).catch((err) => { log(`[agy-models] 后台刷新失败: ${err?.message || err}`); });
            }, 1500);
            t.unref?.();
            return disk.list;
          }
          if (disk && disk.list.length) staleFallback = disk.list;
        }
        const liveList = await fetchAgyCliModels(gen);
        if (liveList.length) return keep(liveList);
        if (staleFallback) return keep(staleFallback, false);
      }
      return keep((p.fallbackModels && p.fallbackModels.length) ? p.fallbackModels : LOGIN_MODELS);
    }

    // OpenAI 兼容接口 & Codex 中转站（未显式设 modelsUrl）：清单即用户配置的模型，
    // 不在打开选单时自动猜上游 /v1/models 灌回全部未勾选模型（设置页「拉取模型」仍主动探测供勾选）。
    if (p.protocol === "openai" || (p.protocol === "codex-relay" && !p.modelsUrl)) {
      return keep(withConfigured(markFallback(p.fallbackModels), p));
    }

    const inline = inlineModels(p.modelsUrl);
    if (inline) {
      const list = withConfigured(mergeKnown(inline, p.fallbackModels, true), p);
      if (list.length) return keep(list);
    }

    const key = keyOf(p);
    const pull = async (url) => {
      try {
        const headers = {};
        if (key) {
          if (isGeminiProvider(p)) {
            headers["x-goog-api-key"] = key;
          } else if (p.modelsAuth !== "none") {
            headers.Authorization = `Bearer ${key}`;
          }
        }
        const r = await fetchKeyed(url, { headers, signal: AbortSignal.timeout(15000) });
        if (r.ok) {
          const normalized = normalizeModels(await morePages(url, headers, await fetchJsonCapped(r)));
          const cur = CACHE.get(p.id);
          if (gen === CACHE_GEN && !(cur && cur.sig === sig && cur.seq > seq)) rememberFetchedWindows(p, normalized);
          const list = withConfigured(mergeKnown(normalized, p.fallbackModels), p);
          if (list.length) {
            log(`[${p.id}] 模型清单：${list.map((m) => m.id).join(", ")}`);
            return list;
          }
        }
        log(`[${p.id}] 拉模型清单失败 HTTP ${r.status}${url !== p.modelsUrl ? `（试 ${url}）` : ""}`);
      } catch (e) {
        log(`[${p.id}] 拉模型清单出错: ${e.message}${url !== p.modelsUrl ? `（试 ${url}）` : ""}`);
      }
      return null;
    };
    if (p.modelsUrl && (key || p.modelsAuth === "none") && modelsUrlOk(p)) {
      const list = await pull(p.modelsUrl);
      if (list) return keep(list);
    } else if (!p.modelsUrl && p.custom && key && (guess || GUESSED.has(sig))) {
      const hit = GUESSED.get(sig);
      for (const url of hit ? [hit] : guessModelsUrls(p.baseUrl, p)) {
        if (!modelsUrlOk({ baseUrl: p.baseUrl, modelsUrl: url })) continue;
        const list = await pull(url);
        if (list) { if (gen === CACHE_GEN) GUESSED.set(sig, url); return keep(list); }
      }
      if (hit && gen === CACHE_GEN) GUESSED.delete(sig);
    }
    const skipped = !p.modelsUrl && p.custom && key && !guess && !GUESSED.has(sig);
    return keep(c && c.list ? c.list
      : withConfigured(markFallback((p.fallbackModels || []).map((m) => ({ context_window: 0, max_output_tokens: 0, input_modalities: ["text"], effort: null, ...m }))), p), !skipped);
  })().finally(() => {
    if (flightKey && FETCH_INFLIGHT.get(flightKey) === work) FETCH_INFLIGHT.delete(flightKey);
  });
  if (flightKey) FETCH_INFLIGHT.set(flightKey, work);
  return work;
}
/** 猜模型清单地址：Codex/Bearer 优先 <baseUrl>/models 与 <baseUrl>/v1/models；Gemini 试 /v1beta/models */
export function guessModelsUrls(baseUrl, p = null) {
  let u; try { u = new URL(String(baseUrl || "")); } catch { return []; }
  const root = u.origin, rawPath = u.pathname.replace(/\/+$/, ""), out = [];
  const add = (x) => { if (x && !out.includes(x)) out.push(x); };
  if (p && (p.protocol === "codex-relay" || isCodexCustomId(p.id) || p.id === "codex-openai" || p.authStyle === "bearer")) {
    const clean = rawPath.replace(/\/(?:chat\/completions|responses|models)$/i, "");
    add(root + clean + "/models");
    if (!/\/v1$/i.test(clean)) add(root + clean + "/v1/models");
    add(root + "/v1/models");
    return out;
  }
  let seg = rawPath;
  for (let i = 0; i < 3; i++) {
    const m = /\/(v1beta|v1|models)$/i.exec(seg);
    if (!m) break;
    seg = seg.slice(0, -m[0].length);
  }
  add(root + seg + "/v1beta/models");
  add(root + "/v1beta/models");
  return out;
}
/** 分页拉取清单（最多 10 页；支持 Gemini nextPageToken 与 Anthropic/OpenAI has_more+last_id） */
async function morePages(url, headers, j) {
  if (j && Array.isArray(j.models) && typeof j.nextPageToken === "string" && j.nextPageToken) {
    const models = [...j.models];
    let token = j.nextPageToken;
    for (let i = 0; i < 9 && token; i++) {
      try {
        const u = new URL(url);
        u.searchParams.set("pageToken", token);
        const r = await fetchKeyed(u.href, { headers, signal: AbortSignal.timeout(15000) });
        if (!r.ok) { try { await r.body?.cancel(); } catch { /* 非 2xx 分页响应体释放兜底 */ } break; }
        const cur = await fetchJsonCapped(r);
        if (!cur || !Array.isArray(cur.models)) break;
        models.push(...cur.models);
        token = typeof cur.nextPageToken === "string" ? cur.nextPageToken : "";
      } catch (e) { log(`拉模型清单第 ${i + 2} 页出错: ${e.message}`); break; }
    }
    const out = { ...j, models };
    if (!token) delete out.nextPageToken;
    return out;
  }
  if (!j || !Array.isArray(j.data)) return j;
  const data = [...j.data];
  let cur = j;
  for (let i = 0; i < 9 && cur && cur.has_more === true && typeof cur.last_id === "string" && cur.last_id; i++) {
    try {
      const u = new URL(url);
      u.searchParams.set("after_id", cur.last_id);
      if (!u.searchParams.has("limit")) u.searchParams.set("limit", "1000");
      const r = await fetchKeyed(u.href, { headers, signal: AbortSignal.timeout(15000) });
      if (!r.ok) { try { await r.body?.cancel(); } catch { /* 非 2xx 模型列表响应体释放兜底 */ } break; }
      cur = await fetchJsonCapped(r);
      if (!cur || !Array.isArray(cur.data) || !cur.data.length) break;
      data.push(...cur.data);
    } catch (e) { log(`拉模型清单第 ${i + 2} 页出错: ${e.message}`); break; }
  }
  return { ...j, data };
}
/** data: 形式的内嵌清单 → 归一后的列表；不是 data: 或解不开就 null。只认 JSON，限 256 KB */
export function inlineModels(url) {
  if (typeof url !== "string" || !/^data:/i.test(url) || url.length > 512 << 10) return null;
  const m = /^data:application\/json(;charset=[\w-]+)?(;base64)?,(.*)$/is.exec(url);
  if (!m) return null;
  try {
    const text = m[2] ? Buffer.from(m[3], "base64").toString("utf8") : decodeURIComponent(m[3]);
    if (text.length > 256 << 10) return null;
    const list = normalizeModels(JSON.parse(text));
    return list.length ? list : null;
  } catch { return null; }
}

function cacheOf(p) { const c = CACHE.get(p.id); return c && c.sig === sigOf(p) ? c : null; }
/** 已缓存的那家清单（不发请求）；没拉过就是目录里写的（配了内嵌清单就用它，冷启动也拿得到窗口） */
export function cachedModels(p = PROVIDER) {
  const c = cacheOf(p);
  const list = (c && c.list) || (MODELS_FOR === sigOf(p) && MODELS);
  if (list) return withWindows(list, p);
  const inline = inlineModels(p.modelsUrl);
  return withWindows(withConfigured(inline ? mergeKnown(inline, p.fallbackModels, true) : markFallback(p.fallbackModels), p), p);
}
/** 这家的清单拉过没有（过期的也算）：拉过就不必让这一轮干等网络 */
export function modelsCached(p = PROVIDER) {
  const c = cacheOf(p);
  return !!((c && c.list) || (MODELS_FOR === sigOf(p) && MODELS));
}

/** 厂商的 /models 多是 OpenAI 形状：不报窗口，还混着向量、语音、画图模型。
 *  自动发现去掉明显不能对话的；用户显式内嵌的清单不凭名字过滤。窗口按同名补，不知道就留 0。 */
function mergeKnown(list, known, configured = false) {
  const byId = new Map((known || []).filter((m) => m && typeof m.id === "string").map((m) => [m.id, m]));
  return list
    .filter((m) => m && typeof m.id === "string" && (configured || !/embed|rerank|tts|asr|whisper|speech|audio|wanx|cogview|cogvideo|image-|moderation/i.test(m.id)))
    .map((m) => {
      const k = byId.get(m.id);
      if (!k) return m;
      const liveWin = Number(m.context_window) || 0, fbWin = Number(k.context_window) || 0;
      return { ...m, name: m.name && m.name !== m.id ? m.name : (k.name || m.id),
        context_window: liveWin || fbWin, ...(liveWin <= 0 && fbWin > 0 ? { _fallbackWin: true } : {}),
        max_output_tokens: m.max_output_tokens || k.max_output_tokens || 0, effort: m.effort || k.effort || null };
    });
}

/** 统一推理力度归一化：与 resolveReasoningEffort 共用「精确匹配优先，否则降至最近低档」口径。
 *  没设过（want 为空）或模型不支持调档（ok 为空）时保持 null，由模型自己决定。 */
export function normEffort(model, want, p = PROVIDER) {
  const pref = normalizeEffortToken(want);
  if (!pref) return null;
  const ok = effortLevelsOf(model, p);
  if (!ok.length) return null;
  if (ok.includes(pref)) return pref;
  const rawDef = model && model.effort && typeof model.effort.default_level === "string" ? normalizeEffortToken(model.effort.default_level) : "";
  const validDef = rawDef && ok.includes(rawDef) ? rawDef : "";
  const r = resolveReasoningEffort(pref, ok, validDef);
  const hasLower = Object.hasOwn(EFFORT_RANK, pref) && ok.some((x) => Object.hasOwn(EFFORT_RANK, x) && EFFORT_RANK[x] < EFFORT_RANK[pref]);
  if (r.downgraded && !validDef && !hasLower) return null;
  return r.effective || null;
}

/** 压缩线 = min(设置的自动压缩窗口, 模型窗口)；第三方型号不知道窗口时 claude 按 200k 算 */
/** 第三方型号没设压缩线时网关给的默认线（11-07 群友：deepseek-flash 涨到 1M 也不压缩）。
 *  网关原先对第三方带着 CLAUDE_CODE_DISABLE_UNKNOWN_MODEL_WINDOW_ENFORCEMENT（已去掉，见 claudeEnv），claude 这时不按阈值压，
 *  只等接口报「prompt is too long」；DeepSeek 报的是「maximum context length」，claude 认不出，于是一路涨到撞窗口，
 *  撞上之后连手动 /compact 都发不出去（全文 + 32k 输出超窗口）。所以窗口已知时总给一条线：
 *  窗口的八成，且至少给总结请求留 40k；claude 只认 100k–1M（大了按 1M、2.1.311 实测），够不着 100k 的窗口不给。
 *  原生厂商（claude 认得模型）和端侧小模型不给，见 claudeEnv */
export function defaultCompactLine(win, p) {
  if (!p || p.nativeModels || !(win > 0)) return null;
  const n = Math.floor(Math.min(win * 0.8, win - 40000, 1000000) / 1000) * 1000;
  return n >= 100000 ? n : null;
}
/** 自动压缩线边界（100k～1M）与生效值 */
const AC_BOUNDS = [1e5, 1e6];
export const clampAutoCompact = (n) => Math.min(AC_BOUNDS[1], Math.max(AC_BOUNDS[0], Math.round(n)));
export function effectiveAutoCompact() {
  if (SETTINGS.autoCompactWindow) return clampAutoCompact(SETTINGS.autoCompactWindow);
  if (!engineProfile(getEngineName()).hasLegacyClaudeSettingsAutoCompact) return null;
  try {
    const j = JSON.parse(fs.readFileSync(path.join(CFG.home, ".claude", "settings.json"), "utf8"));
    const n = Number(j.autoCompactWindow);
    if (Number.isFinite(n) && n > 0) return clampAutoCompact(n);
  } catch { /* 读取旧 Claude 配置失败时忽略 */ }
  return null;
}

/** ACP（agy）路径没设压缩线时的默认线：与 defaultCompactLine 同规则，原生厂商也适用（留 40k 给总结）。 */
export function defaultAcpCompactLine(win, p) {
  if (!p || !(win > 0)) return null;
  const n = Math.floor(Math.min(win * 0.8, win - 40000, 1000000) / 1000) * 1000;
  return n >= 40000 ? n : null;
}
export function compactLineOf(set, win, p, acp = false) {
  if (!set) return null;
  if (acp && !(win > 0)) return set;
  const w = win > 0 ? win : (p && !p.nativeModels ? 200000 : 0);
  return w ? Math.min(set, w) : set;
}

/** MIG-3：显示侧真正生效的压缩线（/api/models 与 /autocompact 共用）。 */
export function effectiveCompactLines(win, p) {
  const isCodex = Boolean(p && (p.group === "codex" || p.protocol === "codex-relay"));
  const acp = usesAcp(p);
  const set = effectiveAutoCompact();
  const dflt = isCodex ? null : (acp ? defaultAcpCompactLine(win, p) : defaultCompactLine(win, p));
  return {
    compactLine: compactLineOf(set, win, p, acp || isCodex) ?? dflt,
    compactDefault: set ? null : dflt,
    acpMode: acp,
  };
}
