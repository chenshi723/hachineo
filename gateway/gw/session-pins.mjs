// ── 会话模型钉选单写存储（L2 状态所有者）──────────────────────────────
// 独占 home/ccapp-session-models.json 的读写、3000 条裁剪、懒迁移、300ms 防抖与关机 flush。
// 约束：
//   - model 为 null 表示「跟随默认」，"" 表示「接口默认」，两者语义严格区分；
//   - 首次通过读写入口访问时按需执行懒迁移（不在模块顶层跑）；
//   - peekSessionPin(sid) 为纯只读查询（供 agy-usage.mjs 末级回退），绝不触发迁移、DB 改写或落盘。
import path from "node:path";
import { CFG, log } from "./config.mjs";
import { isObj, loadState, saveState, stateUnread } from "./statefile.mjs";
import { onShutdown } from "./crashguard.mjs";
import { getEngineName } from "./engine-port.mjs";
import { defaultProviderId } from "./engine-catalog.mjs";
import {
  PROVIDER,
  PROVIDER_MIGRATED_FROM,
  isLegacyRetiredProvider,
  isOpenAiConfiguredModel,
  providerById,
} from "./providers.mjs";

const FILE = path.join(CFG.home, "ccapp-session-models.json");

// 文件是 [] 或原语时：数组写进去的键会被 JSON.stringify 丢掉（钉选全没）、原语上写属性直接抛 TypeError（195-Z.6 / 197-9.4）
const sessShape = (j) => {
  if (!isObj(j)) return undefined;
  const out = {};
  for (const [sid, r] of Object.entries(j)) {
    if (!isObj(r)) continue;
    out[sid] = {
      model: typeof r.model === "string" || r.model === null ? r.model : null,
      effort: typeof r.effort === "string" || r.effort === null ? r.effort : null,
      provider: typeof r.provider === "string" ? r.provider : null,
      at: Number.isFinite(+r.at) ? +r.at : 0,
    };
  }
  return out;
};

let DB = loadState(FILE, { shape: sessShape, fallback: () => ({}) }).data;
let saveT = 0;

function saveNow() {
  const ids = Object.keys(DB);
  if (ids.length > 3000) {
    for (const id of ids.sort((a, b) => (DB[a].at || 0) - (DB[b].at || 0)).slice(0, ids.length - 3000)) {
      delete DB[id];
    }
  }
  const ok = saveState(FILE, DB, { pretty: false });
  if (!ok) log("会话模型记录没保存上（存储满了或没有权限）");
  return ok;
}

function save() {
  clearTimeout(saveT);
  saveT = 0;
  saveT = setTimeout(() => { saveT = 0; saveNow(); }, 300);
  return true;
}

/** SIGTERM 收尾：把 300ms 防抖里还没落盘的那一段写下去（195-W.2） */
export function flushSessModel() {
  clearTimeout(saveT);
  saveT = 0;
  return saveNow();
}
onShutdown("会话模型", flushSessModel);   // 退出流程 runShutdown() 会调；不再靠 server.mjs 记得（196-状态写.2）

function isOpenAiProv(p) {
  return !!(p && p.protocol === "openai");
}

/** F-G4-3（reg-models）：将钉在已下线旧接口或过期 OpenAI 模型上的会话迁回有效配置。
 *  不放在模块顶层求值，保持首次正常读/写入口时懒迁移。返回迁了的会话号列表。 */
export function migrateHiddenSessionPins() {
  const moved = [];
  for (const [sid, r] of Object.entries(DB)) {
    if (!r) continue;
    if (typeof r.provider === "string" && r.provider && isLegacyRetiredProvider(r.provider)) {
      const defProv = defaultProviderId(getEngineName());
      log(`[厂商] 旧接口 "${r.provider}" 已下线：会话 ${sid} 已自动切回 ${defProv}`);
      DB[sid] = { ...r, provider: defProv, model: r.model != null ? "" : null };
      moved.push(sid);
    } else if (PROVIDER_MIGRATED_FROM && !r.provider && r.model != null && r.model !== "") {
      log(`[厂商] 全局旧接口 "${PROVIDER_MIGRATED_FROM}" 已下线：清空无厂商会话 ${sid} 的旧模型名 "${r.model}"`);
      DB[sid] = { ...r, model: "" };
      moved.push(sid);
    } else if (typeof r.provider === "string" && r.provider && typeof r.model === "string" && r.model) {
      const op = providerById(r.provider);
      if (isOpenAiProv(op) && !isOpenAiConfiguredModel(op, r.model)) {
        log(`[厂商] OpenAI 兼容接口会话 ${sid} 的异家或过期模型名 "${r.model}" 已归一为接口默认`);
        DB[sid] = { ...r, model: "" };
        moved.push(sid);
      }
    }
  }
  if (moved.length) saveNow();
  return moved;
}

let MIGRATED_ONCE = false;
function ensureMigrated() {
  if (MIGRATED_ONCE) return;
  MIGRATED_ONCE = true;
  migrateHiddenSessionPins();
}

/** 纯只读末级回退查询（供 agy-usage.mjs 等只读消费方使用）：
 *  绝不触发懒迁移、不改 DB、不安排防抖写盘，也不落盘；同时按迁移后语义投影旧接口与过期模型。 */
export function peekSessionPin(sid) {
  const r = sid && DB[sid];
  if (!r) return null;
  if (typeof r.provider === "string" && r.provider && isLegacyRetiredProvider(r.provider)) {
    return { ...r, provider: defaultProviderId(getEngineName()), model: r.model != null ? "" : null };
  }
  if (PROVIDER_MIGRATED_FROM && !r.provider && r.model != null && r.model !== "") {
    return { ...r, model: "" };
  }
  if (r.model != null && !providerById(r.provider)) return null;
  if (typeof r.provider === "string" && r.provider && typeof r.model === "string" && r.model) {
    const op = providerById(r.provider);
    if (isOpenAiProv(op) && !isOpenAiConfiguredModel(op, r.model)) {
      return { ...r, model: "" };
    }
  }
  return { ...r };
}

/** 会话彻底删掉时清掉它钉的模型/接口（196-真机.1）；写盘失败时恢复原值并返回 false */
export function forgetSessModel(sid) {
  if (stateUnread(FILE)) DB = loadState(FILE, { shape: sessShape, fallback: () => ({}) }).data;
  if (stateUnread(FILE)) return false;
  if (!sid || !Object.hasOwn(DB, sid)) return true;
  const before = DB[sid];
  delete DB[sid];
  if (saveNow()) return true;
  DB[sid] = before;
  return false;
}

/** 这个会话记下的选择；没记过、或记的那家已经不在了，返回 null（已下线旧接口按需自动迁回 antigravity） */
export function sessModel(sid) {
  ensureMigrated();   // F-G4-3：首次读记录时把钉在旧接口的会话迁回 antigravity
  const r = sid && DB[sid];
  if (!r) return null;
  if (typeof r.provider === "string" && isLegacyRetiredProvider(r.provider)) {
    DB[sid] = { ...r, provider: defaultProviderId(getEngineName()), model: r.model != null ? "" : null };
    save();
    return DB[sid];
  }
  if (r.model != null && !providerById(r.provider)) return null;
  if (typeof r.provider === "string" && r.provider && typeof r.model === "string" && r.model) {
    const op = providerById(r.provider);
    if (isOpenAiProv(op) && !isOpenAiConfiguredModel(op, r.model)) {
      DB[sid] = { ...r, model: "" };
      save();
      return DB[sid];
    }
  }
  return r;
}

/** 这个会话钉过一家、那家后来删掉了：返回那家的 id（旧记录没记 provider 的不算），否则 "" */
export function sessLostProvider(sid) {
  ensureMigrated();
  const r = sid && DB[sid];
  return r && r.model != null && typeof r.provider === "string" && r.provider && !isLegacyRetiredProvider(r.provider) && !providerById(r.provider) ? r.provider : "";
}

/** 这个会话用哪家：钉了模型就是记下的那家，否则全局生效的那家 */
export function sessProvider(sid) {
  const r = sessModel(sid);
  return (r && r.model != null && providerById(r.provider)) || PROVIDER;
}

/** 清掉会话钉选并走 300ms 防抖落盘 */
export function clearSessModel(sid) {
  if (sid && DB[sid]) {
    delete DB[sid];
    save();
  }
}

/** 应用解析后的会话钉选补丁（保留 model 为 null 与 "" 的区别）并走 300ms 防抖落盘 */
export function patchSessionPin(sid, patch, defaultProvider) {
  if (!sid) return;
  const old = sessModel(sid) || {};
  const r = {
    model: old.model ?? null,
    effort: old.effort ?? null,
    provider: defaultProvider || PROVIDER.id,
    at: Date.now(),
  };
  // 指明了接口就钉住它（哪怕和全局是同一家：全局以后再切，这个会话也不跟）
  if (patch.provider && (patch.provider !== r.provider || r.model == null)) {
    r.provider = String(patch.provider);
    r.model = "";                  // 换了家：旧模型名对新家没意义，先用新家的默认，除非同时给了模型
  }
  if (patch.model !== undefined) r.model = patch.model == null ? null : String(patch.model);
  if (patch.effort !== undefined) r.effort = patch.effort == null ? null : String(patch.effort);
  // OpenAI 兼容接口仅允许钉选已配置的模型（defaultModel / fastModel / extraModels）：不得把异家模型名（如 claude-opus-5-5）钉到 openai 上
  const pp = providerById(r.provider);
  if (isOpenAiProv(pp) && typeof r.model === "string" && r.model && !isOpenAiConfiguredModel(pp, r.model)) {
    r.model = "";
  }
  DB[sid] = r;
  save();
}

/** 事务性提交会话钉选变更并立刻刷盘；写盘失败时恢复原 DB 快照并返回 false */
export function commitSessionPinTx(mutateFn) {
  const before = { ...DB };
  const hadPendingSave = saveT !== 0;
  try {
    mutateFn();
  } catch (err) {
    DB = before;
    if (!hadPendingSave) {
      clearTimeout(saveT);
      saveT = 0;
    }
    throw err;
  }
  if (flushSessModel()) return true;
  DB = before;
  return false;
}
