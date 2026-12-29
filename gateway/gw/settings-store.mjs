// 设置的存取单独成模块，只依赖 config.mjs：各模块都从这里拿 SETTINGS，
// 不再经 settings.mjs ↔ providers.mjs 的环（审查 10-30 v0.5.12 低5：单独导入 providers 会撞暂时性死区，重排 server.mjs 的 import 就可能启动即崩）
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG, PATHS, PERM_MODES, log } from "./config.mjs";
import { readSmallFile } from "./saferead.mjs";
import { isObj, loadState, writeAtomic } from "./statefile.mjs";

// ── 设置（模型 / 权限模式 / 目录 …）──────────────────────────────────
export const SETTINGS = {
  // 不预填：CFG.model 是内置第三方厂商的兜底，预填进来会被带给官方账户（新装无设置文件时实测 400）
  model: null,
  // 和官方一致：逐项确认。前端的确认卡片接的是 stream-json 控制协议（见 startRun 里的 can_use_tool）
  permissionMode: "default",
  // 敏感操作再确认：碰密钥 / 凭据、读屏点按、读剪贴板、往外分享文件时，哪怕全部放行也停下来问（guard/cc-guard.mjs）
  guard: true,
  addDirs: [],
  effort: null,
  allowedTools: null,
  disallowedTools: null,
  // 自动压缩窗口（token）。留空 = 交给 Antigravity 自己按模型窗口决定；填了就用你的值。
  autoCompactWindow: null,
  // 生效厂商（ccapp-providers.json 里的 id）。留空 = 用配置文件里的 active。
  provider: null,
  // 内存管家（cc-mem）：默认关。开了才允许停别的应用；白名单是用户额外保护的包名
  memGuard: { enabled: false, whitelist: [] },
  // 存储的自动清理（D10，见 storage.mjs）：默认开、每周；只清缓存、7 天前的临时文件、30 天前的 claude 杂物，会话永不自动删
  autoClean: { enabled: true, every: "week" },
  // 最多同时跑几个会话（1 = 和以前一样一次只跑一轮）
  maxParallel: 3,
  // 空闲压缩：长会话闲置快一小时、1 小时提示缓存快过期时先压缩，下一条消息不用把整段历史重算一遍（见 idleArm）
  idleCompaction: true,
  // 自动起名用的型号（#60）：null = 跟对话同一型号；"off" = 不自动起；其他 = 全局那家清单里的某个型号（见 autotitle.mjs）
  titleModel: null,
  // 不在输入栏模型选单里显示的接口（只是不显示，配置照留；正在用的、全局默认的那家照样显示）
  hiddenProviders: [],
  // 接收维护者经签名源发布的远程公告（gw/notices.mjs，每 3 小时纯静态 GET）；关闭后不再发起任何公告请求
  remoteNotices: true,
  // GitHub 下载是否允许最后兜底走第三方公共代理 gh-proxy.com（默认关；开启后对方可见公网 IP 与下载链接，内容仍按 sha256/签名校验）
  ghProxy: false,
  // 内置工作岛：经 /api/events?notify=1 向宿主推实时状态帧，适配 Android 16+ 实况通知与可选触摸穿透悬浮胶囊（默认关）
  builtinWorkIsland: false,
};

/** 字符串数组：只留字符串，条数、每条长度、总长（字）都有上限 */
export function capList(a, n, len, total = Infinity) {
  const out = [];
  let sum = 0;
  for (const x of Array.isArray(a) ? a : []) {
    if (typeof x !== "string" || x.length > len) continue;
    if (out.length >= n || sum + x.length > total) break;
    out.push(x); sum += x.length;
  }
  return out;
}
// 盘上那份最后是什么样（网关自己读进来 / 写出去时记下）：跑着的时候被别人改了，起下一轮前写回内存里的（见 settingsDiskCheck）
let DISK_H = null;
// 升级识别标记：旧版设置含已下线字段（localMode/workIsland/outputStyle）时置 true，供 providers.mjs 在旧默认内置厂商缺失 active 时同步清理残留模型钉选
export let SETTINGS_HAD_LEGACY_KEYS = false;
let POLICY_EPOCH = 0;
export const bumpPolicyEpoch = () => ++POLICY_EPOCH;
export const getPolicyEpoch = () => POLICY_EPOCH;
/** 统一策略契约快照（前后端共用单一事实源，零 codex-* 跨层导入） */
export function buildPolicyContract(requestedMode = "default", { safe = false, noGuard = false } = {}) {
  const req = String(requestedMode || "default");
  const eff = safe && ["bypassPermissions", "auto", "acceptEdits"].includes(req) ? "default" : req;
  const ng = !safe && eff === "bypassPermissions" && Boolean(noGuard);
  const nonDisableableLimits = ng
    ? ["safe_mode_override", "disallowed_tools"]
    : ["device_control_per_action", "safe_mode_override", "disallowed_tools"];
  return {
    buildPolicy: "standard",
    requestedMode: req,
    effectiveMode: eff,
    safeMode: Boolean(safe),
    noGuardActive: ng,
    bypassesDeviceControl: Boolean(ng),
    overridesYoloCtrlHardDeny: false,
    nonDisableableLimits,
    policyEpoch: POLICY_EPOCH,
  };
}
const hashOf = (s) => crypto.createHash("sha256").update(s).digest("hex");
function loadSettings() {
  // 读坏了（语法错、不是对象、太大）原文件留底成 .bad-*：以前静默回落默认，下一次保存就把模型、附加目录、权限模式这些全盖掉（0.6.9 审计 195-Z.1 / Y.7）
  const st = loadState(PATHS.settings, { shape: (j) => (isObj(j) ? j : undefined), max: 4 << 20 });
  const had = !st.missing && !st.bad;
  if (had) {
    Object.assign(SETTINGS, st.data);
    try { DISK_H = hashOf(readSmallFile(PATHS.settings, 4 << 20)); } catch (e) { log(`[settings] 计算初始配置文件哈希失败：${e?.message || e}`); }
  }
  // 旧版没限过：已经存进去的超长列表在这里截住，别让它每一轮把 claude 的命令行撑爆（审查 v0513b 低-3）
  // 条数、每条长度之外还要管总长：64×4096 加上工具名单能超过 ARG_MAX（128 KB），每轮 spawn 都 E2BIG（10-31 复核）
  const cap = (a, n, len, total) => (Array.isArray(a) ? capList(a, n, len, total) : a);
  SETTINGS.addDirs = cap(SETTINGS.addDirs, 64, 4096, 16384) || [];
  SETTINGS.hiddenProviders = Array.isArray(SETTINGS.hiddenProviders) ? capList(SETTINGS.hiddenProviders, 64, 64) : [];
  if (SETTINGS.allowedTools) SETTINGS.allowedTools = cap(SETTINGS.allowedTools, 200, 512, 8192);
  if (SETTINGS.disallowedTools) SETTINGS.disallowedTools = cap(SETTINGS.disallowedTools, 200, 512, 8192);
  // model 也原样进命令行：旧版存进去的超长值在这里丢掉（v0514 审查低-3）
  for (const k of ["model", "effort", "titleModel"]) if (SETTINGS[k] != null && (typeof SETTINGS[k] !== "string" || SETTINGS[k].length > 200)) SETTINGS[k] = null;
  // 权限模式一次性迁移：以前界面没法点「允许」，默认只能全部放行。设置里的 bypassPermissions
  // 分不清是用户选的还是当年的默认值 —— 一律改回逐项确认，界面给一条可关的提示；之后再选回去就尊重用户。
  // manual 是旧下拉里的无效值（claude 不认），同样改掉。
  if (!SETTINGS.permMigrated) {
    if (had && (!SETTINGS.permissionMode || SETTINGS.permissionMode === "bypassPermissions" || SETTINGS.permissionMode === "manual")) {
      if (SETTINGS.permissionMode === "bypassPermissions") SETTINGS.permNotice = true;
      SETTINGS.permissionMode = "default";
    }
    SETTINGS.permMigrated = 1;
    if (had) setImmediate(saveSettings);
  }
  if (!PERM_MODES.includes(SETTINGS.permissionMode)) SETTINGS.permissionMode = "default";
  // 以前有个界面上没有入口、只能经接口写的 appendSystemPrompt，每轮接在系统提示后面：
  // 应用自己不留「改系统提示词」的口子（要给项目定规矩用 CLAUDE.md，那是 Claude Code 自己的机制），旧值清掉
  if ("appendSystemPrompt" in SETTINGS) { delete SETTINGS.appendSystemPrompt; setImmediate(saveSettings); }
  // 已下线的端侧小模型模式、工作岛与输出风格字段：老配置升级时顺手清掉
  if ("localMode" in SETTINGS || "workIsland" in SETTINGS || "outputStyle" in SETTINGS) { SETTINGS_HAD_LEGACY_KEYS = true; delete SETTINGS.localMode; delete SETTINGS.workIsland; delete SETTINGS.outputStyle; setImmediate(saveSettings); }
  if ("staticCompat" in SETTINGS) { delete SETTINGS.staticCompat; setImmediate(saveSettings); }
  // 敏感操作再确认没有关闭口子：旧设置里存过 false 的改回 true，别让一次误写跨重启生效
  if (SETTINGS.guard !== true) { SETTINGS.guard = true; setImmediate(saveSettings); }
  SETTINGS.remoteNotices = SETTINGS.remoteNotices !== false;
  SETTINGS.ghProxy = SETTINGS.ghProxy === true;
  SETTINGS.builtinWorkIsland = SETTINGS.builtinWorkIsland === true;
}

/** 写盘成功返回 true；失败记日志并返回 false（调用方要如实告诉用户，别报「已保存」——#122-3） */
export function saveSettings() {
  try {
    fs.mkdirSync(path.dirname(PATHS.settings), { recursive: true });
    // 先写临时文件再换名：写到一半被杀，下次读到半个 JSON 会回落默认，下一次保存就把密钥覆盖没了（审查 中1）
    const out = JSON.stringify(SETTINGS, null, 2);
    if (!writeAtomic(PATHS.settings, out)) return false;    // fsync 后再换名，失败已记日志
    DISK_H = hashOf(out);
    return true;
  } catch (e) {
    log(`保存设置失败: ${e.message}`);
    return false;
  }
}
loadSettings();

/** 网关跑着时设置以内存为准、只有网关写盘：盘上那份和最后读写的对不上，就是别人改的 —— 写回去，返回 true（调用方记留痕） */
export function settingsDiskCheck() {
  if (DISK_H == null) return false;
  const raw = readSmallFile(PATHS.settings, 4 << 20);
  if (raw != null && hashOf(raw) === DISK_H) return false;
  return saveSettings();
}

/** GitHub 备用加速代理（gh-proxy.com）是否开启：CFG.runtime 存在时以 files/.gh-proxy 文件为唯一真源（与 Updater.java / InstallDownload.java 契约一致） */
export function ghProxyEnabled() {
  if (CFG.runtime) {
    try { return fs.statSync(path.join(CFG.runtime, ".gh-proxy")).isFile(); } catch { /* 未启用代理标记按关闭处理 */ return false; }
  }
  return SETTINGS.ghProxy === true;
}

export function writeGhProxyMarker(want) {
  const prev = ghProxyEnabled();
  if (!CFG.runtime) return { ok: true, touched: false, prev };
  const file = path.join(CFG.runtime, ".gh-proxy");
  try {
    fs.mkdirSync(CFG.runtime, { recursive: true });
    if (want) {
      if (!writeAtomic(file, "1\n", { mode: 0o600 })) {
        return { ok: false, touched: false, prev, error: "write .gh-proxy failed" };
      }
    } else {
      fs.rmSync(file, { force: true });
    }
    return { ok: true, touched: true, prev };
  } catch (e) {
    return { ok: false, touched: false, prev, error: e.message };
  }
}

export function rollbackGhProxyMarker(prev) {
  try { writeGhProxyMarker(!!prev); } catch { /* 失败回滚尽力恢复，不掩盖原始写盘错误 */ }
}

export function setGhProxyPreference(want, { syncMarker = true } = {}) {
  const next = !!want;
  const prevSetting = SETTINGS.ghProxy;
  let mr = { ok: true, touched: false, prev: prevSetting === true };
  if (syncMarker) {
    mr = writeGhProxyMarker(next);
    if (!mr.ok) return { ok: false, error: mr.error };
  }
  SETTINGS.ghProxy = next;
  if (!saveSettings()) {
    SETTINGS.ghProxy = prevSetting;
    if (syncMarker && mr.touched) rollbackGhProxyMarker(mr.prev);
    return { ok: false, error: "save settings failed" };
  }
  return { ok: true, ghProxy: next };
}

/** 唯一 SETTINGS 权限模式写入口：更新全局 permissionMode 并按需原子落盘 */
export function setPermissionModeSetting(mode, { persist = true } = {}) {
  if (!PERM_MODES.includes(mode)) return { ok: false, changed: false, prev: SETTINGS.permissionMode, saved: undefined };
  const prev = SETTINGS.permissionMode;
  const changed = prev !== mode;
  SETTINGS.permissionMode = mode;
  const saved = persist ? saveSettings() !== false : undefined;
  return { ok: true, changed, prev, saved };
}

/** 唯一 SETTINGS 模型裁剪写入口：清理已不在厂商允许清单中的全局 model / titleModel 并落盘 */
export function pruneDisallowedModelSettings(allowedModels) {
  const allowed = Array.isArray(allowedModels) ? allowedModels : [];
  let dirty = false;
  if (SETTINGS.model && !allowed.includes(String(SETTINGS.model).trim())) {
    SETTINGS.model = null;
    dirty = true;
  }
  if (SETTINGS.titleModel && SETTINGS.titleModel !== "off" && !allowed.includes(String(SETTINGS.titleModel).trim())) {
    SETTINGS.titleModel = null;
    dirty = true;
  }
  if (!dirty) return { dirty: false, saved: true };
  try {
    return { dirty: true, saved: saveSettings() !== false };
  } catch (e) {
    log(`[settings] 清理失效模型设置失败：${e?.message || e}`);
    return { dirty: true, saved: false, error: e };
  }
}

/** 唯一 SETTINGS 全局模型/思考强度写入口（含落盘失败回滚选项） */
export function updateGlobalModelSettings(patch = {}, { rollbackOnFail = true } = {}) {
  const prevModel = SETTINGS.model, prevEffort = SETTINGS.effort;
  if (patch.model !== undefined) SETTINGS.model = patch.model || null;
  if (patch.effort !== undefined) SETTINGS.effort = patch.effort || null;
  const saved = saveSettings() !== false;
  if (!saved && rollbackOnFail) {
    SETTINGS.model = prevModel;
    SETTINGS.effort = prevEffort;
  }
  return { ok: saved, saved };
}

/** 唯一 SETTINGS 自动压缩线写入口 */
export function setAutoCompactWindowSetting(n) {
  const prev = SETTINGS.autoCompactWindow;
  SETTINGS.autoCompactWindow = n;
  const saved = saveSettings() !== false;
  return { prev, next: SETTINGS.autoCompactWindow, changed: SETTINGS.autoCompactWindow !== prev, saved };
}

/** 唯一 SETTINGS 删除厂商引用清理入口 */
export function clearProviderReferencesInSettings(id) {
  let dirty = false;
  if (SETTINGS.provider === id) { SETTINGS.provider = null; SETTINGS.model = null; dirty = true; }
  if (Array.isArray(SETTINGS.hiddenProviders) && SETTINGS.hiddenProviders.includes(id)) {
    SETTINGS.hiddenProviders = SETTINGS.hiddenProviders.filter((x) => x !== id);
    dirty = true;
  }
  if (!dirty) return { dirty: false, saved: true };
  try { return { dirty: true, saved: saveSettings() !== false }; }
  catch (e) { log(`[provider] 清理已删接口设置失败：${e.message}`); return { dirty: true, saved: false, error: e }; }
}

/** 唯一 SETTINGS 退役旧厂商迁移重置入口 */
export function resetRetiredProviderSettings() {
  SETTINGS.provider = null;
  SETTINGS.model = null;
  SETTINGS.effort = null;
  SETTINGS.titleModel = null;
  try { return saveSettings() !== false; }
  catch (e) { log(`[厂商] 清掉旧 provider 设置失败：${e.message}`); return false; }
}

/** 唯一 SETTINGS 批量事务写入口：在隔离副本上构造变更、统一落盘，写盘失败自动回滚 */
export function commitSettingsMutation(mutator) {
  const prev = structuredClone(SETTINGS);
  const draft = structuredClone(SETTINGS);
  mutator(draft);
  for (const k of Object.keys(SETTINGS)) delete SETTINGS[k];
  Object.assign(SETTINGS, draft);
  if (!saveSettings()) {
    for (const k of Object.keys(SETTINGS)) delete SETTINGS[k];
    Object.assign(SETTINGS, prev);
    return { ok: false, prev };
  }
  return { ok: true, prev };
}
