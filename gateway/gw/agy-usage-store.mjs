// ─────────────────────────────────────────────────────────────────────
//  agy-usage-store.mjs —— AGY 用量状态单写存储、分片落盘与 Brain 目录 IO（L1）
//
//  持有 STATE 唯一实例、分片读写、去重键/兜底收据/claudeTurns 操作及安全目录遍历。
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { CFG, PATHS, SID_RE, log } from "./config.mjs";
import { sanitizeEnvelopeParent } from "./usage-jsonl.mjs";
import {
  INLINE_CLAUDE_TURN_CAP, INLINE_EXTRA_KEY_CAP, MAX_RECEIPTS_PER_CONV, MAX_SHARD_KEYS, MAX_STATE_BYTES,
  addIntStep, cleanIntSteps, cleanReceiptsList, cleanStrKeys, compressIntSteps,
  hasStep, mergeStrKeys, reconcileFallbackReceiptsWith,
} from "./agy-usage-match.mjs";
import { isObj, loadState, writeAtomic } from "./statefile.mjs";

export const AGY_STATE_FILE = path.join(CFG.home, ".cache", "ccapp-agy-usage-state.json");
export const AGY_JOURNAL_FILE = path.join(CFG.home, ".cache", "ccapp-agy-usage-journal.json");
export const AGY_SHARD_DIR = path.join(CFG.home, ".cache", "ccapp-agy-usage-shards");
export const BACKFILL_STATE_FILE = path.join(CFG.home, ".cache", "ccapp-backfill-applied.json");

export function defaultBrainDir() {
  return path.join(CFG.home, ".gemini", "antigravity-cli", "brain");
}

export function getBrainDir(brainDirOverride) {
  return brainDirOverride || defaultBrainDir();
}

export function shardFileFor(kind, id) {
  const h = crypto.createHash("sha256").update(String(id)).digest("hex").slice(0, 24);
  return path.join(AGY_SHARD_DIR, `${kind}-${h}.json`);
}

export function readShardJson(file) {
  try {
    const st = fs.lstatSync(file);
    if (st.isSymbolicLink() || !st.isFile() || st.size <= 0 || st.size > MAX_STATE_BYTES) return null;
    return JSON.parse(fs.readFileSync(file, "utf8"));
  } catch {
    return null;
  }
}

export function removeShardFile(file) {
  try {
    fs.rmSync(file, { force: true });
  } catch {
    /* 清理过期分片失败可忽略，不影响主状态落盘 */
  }
}

export function defaultConvState() {
  return {
    offset: 0,
    clearedOffset: 0,
    size: 0,
    mtimeMs: 0,
    firstTs: 0,
    firstType: null,
    hasUser: false,
    parentConv: null,
    envelopeParent: null,
    refs: [],
    lastModel: "",
    providerId: "",
    upstreamModel: "",
    maxStep: -1,
    extraSteps: [],
    extraStepKeys: [],
    maxBillStep: -1,
    extraBillSteps: [],
    extraBillKeys: [],
  };
}

export function cleanConvState(raw, cid = null) {
  if (!isObj(raw)) return null;
  const c = defaultConvState();
  c.offset = Number.isFinite(+raw.offset) && +raw.offset >= 0 ? Math.floor(+raw.offset) : 0;
  c.clearedOffset = Number.isFinite(+raw.clearedOffset) && +raw.clearedOffset >= 0 ? Math.floor(+raw.clearedOffset) : 0;
  c.size = Number.isFinite(+raw.size) && +raw.size >= 0 ? Math.floor(+raw.size) : 0;
  c.mtimeMs = Number.isFinite(+raw.mtimeMs) && +raw.mtimeMs >= 0 ? +raw.mtimeMs : 0;
  c.firstTs = Number.isFinite(+raw.firstTs) && +raw.firstTs >= 0 ? Math.floor(+raw.firstTs) : 0;
  c.firstType = typeof raw.firstType === "string" && raw.firstType ? raw.firstType : null;
  c.hasUser = !!raw.hasUser;
  c.parentConv = typeof raw.parentConv === "string" && raw.parentConv ? raw.parentConv : null;
  c.envelopeParent = sanitizeEnvelopeParent(raw.envelopeParent, cid, c.firstType, c.hasUser);
  c.refs = cleanStrKeys(raw.refs, 300);
  c.lastModel = typeof raw.lastModel === "string" ? raw.lastModel : "";
  c.providerId = typeof raw.providerId === "string" ? raw.providerId : "";
  c.upstreamModel = typeof raw.upstreamModel === "string" ? raw.upstreamModel : "";
  c.maxStep = Number.isInteger(raw.maxStep) && raw.maxStep >= -1 ? raw.maxStep : -1;
  c.extraSteps = cleanIntSteps(raw.extraSteps);
  c.extraStepKeys = cleanStrKeys(raw.extraStepKeys, MAX_SHARD_KEYS);
  c.maxBillStep = Number.isInteger(raw.maxBillStep) && raw.maxBillStep >= -1 ? raw.maxBillStep : -1;
  c.extraBillSteps = cleanIntSteps(raw.extraBillSteps);
  c.extraBillKeys = cleanStrKeys(raw.extraBillKeys, MAX_SHARD_KEYS);
  if (cid && raw.keyShard) {
    const sh = readShardJson(shardFileFor("conv", cid));
    if (isObj(sh)) {
      mergeStrKeys(c.extraStepKeys, sh.u, MAX_SHARD_KEYS);
      mergeStrKeys(c.extraBillKeys, sh.b, MAX_SHARD_KEYS);
    }
  }
  return c;
}

export const agyStateDefault = () => ({
  v: 1,
  bootstrapped: false,
  clearedAt: 0,
  clearIsolated: false,
  convs: Object.create(null),
  claudeTurns: Object.create(null),
  fallbackReceipts: Object.create(null),
});

export function agyStateShape(j) {
  if (!isObj(j)) return undefined;
  const out = agyStateDefault();
  out.v = +j.v || 1;
  out.bootstrapped = !!j.bootstrapped;
  out.clearedAt = Number.isFinite(+j.clearedAt) && +j.clearedAt >= 0 ? Math.floor(+j.clearedAt) : 0;
  out.clearIsolated = !!j.clearIsolated;
  if (isObj(j.convs)) {
    for (const [cid, raw] of Object.entries(j.convs)) {
      if (!cid || cid === "__proto__" || cid === "constructor" || cid === "prototype") continue;
      const clean = cleanConvState(raw, cid);
      if (clean) out.convs[cid] = clean;
    }
  }
  const ctShards = isObj(j.claudeTurnShards) ? j.claudeTurnShards : null;
  if (isObj(j.claudeTurns)) {
    for (const [sid, arr] of Object.entries(j.claudeTurns)) {
      if (!sid || sid === "__proto__" || sid === "constructor" || sid === "prototype") continue;
      const keys = cleanStrKeys(arr, MAX_SHARD_KEYS);
      if (ctShards && ctShards[sid]) {
        const sh = readShardJson(shardFileFor("ct", sid));
        if (Array.isArray(sh)) mergeStrKeys(keys, sh, MAX_SHARD_KEYS);
      }
      if (keys.length) out.claudeTurns[sid] = keys;
    }
  }
  if (isObj(j.fallbackReceipts)) {
    for (const [cid, arr] of Object.entries(j.fallbackReceipts)) {
      if (!cid || cid === "__proto__" || cid === "constructor" || cid === "prototype") continue;
      const list = cleanReceiptsList(arr);
      if (list.length) out.fallbackReceipts[cid] = list;
    }
  }
  return out;
}

export const STATE = (() => {
  const loaded = loadState(AGY_STATE_FILE, { shape: agyStateShape, fallback: agyStateDefault, max: MAX_STATE_BYTES });
  return loaded.data;
})();

let stateDirty = false;
let stateCapacityBlocked = false;
let agyGen = 0;
const strKeySetCache = new WeakMap();

function getStrKeySet(arr) {
  let set = strKeySetCache.get(arr);
  if (!set) {
    set = new Set(arr);
    strKeySetCache.set(arr, set);
  }
  return set;
}

export const isStateDirty = () => stateDirty;
export function markStateDirty() { stateDirty = true; }
export const isCapacityBlocked = () => stateCapacityBlocked;
export function setCapacityBlocked(v) { stateCapacityBlocked = !!v; }
export const getAgyGen = () => agyGen;
export function bumpAgyGen() { agyGen++; return agyGen; }

export function ensureConv(convId) {
  if (!Object.hasOwn(STATE.convs, convId)) {
    STATE.convs[convId] = defaultConvState();
  }
  return STATE.convs[convId];
}

function hasStepKey(conv, maxField, extraField, keyField, key) {
  if (typeof key === "number") return hasStep(conv[maxField], conv[extraField], key);
  const arr = conv[keyField];
  if (!Array.isArray(arr) || !arr.length) return false;
  return getStrKeySet(arr).has(String(key));
}

function addStepKey(conv, maxField, extraField, keyField, key) {
  if (typeof key === "number") return addIntStep(conv, maxField, extraField, key);
  const s = String(key);
  const arr = Array.isArray(conv[keyField]) ? conv[keyField] : (conv[keyField] = []);
  const set = getStrKeySet(arr);
  if (set.has(s)) return false;
  if (arr.length >= MAX_SHARD_KEYS) {
    stateCapacityBlocked = true;
    log(`[agy-usage] 去重键容量触达硬上限（${MAX_SHARD_KEYS}），停止提交以防静默截断`);
    return false;
  }
  set.add(s);
  arr.push(s);
  return true;
}

export const hasUsageStep = (conv, key) => hasStepKey(conv, "maxStep", "extraSteps", "extraStepKeys", key);
export const addUsageStep = (conv, key) => addStepKey(conv, "maxStep", "extraSteps", "extraStepKeys", key);
export const hasBillStep = (conv, key) => hasStepKey(conv, "maxBillStep", "extraBillSteps", "extraBillKeys", key);
export const addBillStep = (conv, key) => addStepKey(conv, "maxBillStep", "extraBillSteps", "extraBillKeys", key);

export function addFallbackReceipt(convId, receipt) {
  if (!convId || !receipt || !receipt.id) return false;
  if (!Object.hasOwn(STATE.fallbackReceipts, convId)) STATE.fallbackReceipts[convId] = [];
  const list = STATE.fallbackReceipts[convId];
  if (list.some((r) => r.id === receipt.id)) return false;
  list.push(receipt);
  if (list.length > MAX_RECEIPTS_PER_CONV) list.splice(0, list.length - MAX_RECEIPTS_PER_CONV);
  markStateDirty();
  return true;
}

export function consumeFallbackReceipt(convId, receiptId) {
  if (!convId || !receiptId || !Object.hasOwn(STATE.fallbackReceipts, convId)) return false;
  const list = STATE.fallbackReceipts[convId];
  const idx = list.findIndex((r) => r.id === receiptId);
  if (idx < 0) return false;
  list.splice(idx, 1);
  if (!list.length) delete STATE.fallbackReceipts[convId];
  markStateDirty();
  return true;
}

export function reconcileFallbackReceipts(cid, steps, conv) {
  const receipts = cid && Object.hasOwn(STATE.fallbackReceipts, cid) ? STATE.fallbackReceipts[cid] : null;
  return reconcileFallbackReceiptsWith(receipts, steps, (k) => hasUsageStep(conv, k) && hasBillStep(conv, k));
}

export function clearAllClaudeTurnShards() {
  for (const sid of Object.keys(STATE.claudeTurns || {})) removeShardFile(shardFileFor("ct", sid));
  STATE.claudeTurns = Object.create(null);
}

export function getAgyClaudeTurns(sid) {
  const arr = sid && Object.hasOwn(STATE.claudeTurns, sid) ? STATE.claudeTurns[sid] : null;
  return new Set(Array.isArray(arr) ? arr : []);
}

export function recordAgyClaudeTurns(newKeysMap) {
  if (!newKeysMap) return;
  const entries = newKeysMap instanceof Map ? newKeysMap.entries() : Object.entries(newKeysMap);
  for (const [sid, keys] of entries) {
    if (!sid || !keys || !keys.length) continue;
    if (!Object.hasOwn(STATE.claudeTurns, sid)) STATE.claudeTurns[sid] = [];
    const arr = STATE.claudeTurns[sid];
    const seen = getStrKeySet(arr);
    for (const k of keys) {
      if (typeof k === "string" && k && !seen.has(k)) {
        if (arr.length >= MAX_SHARD_KEYS) {
          stateCapacityBlocked = true;
          log(`[agy-usage] claudeTurns 容量触达硬上限（${MAX_SHARD_KEYS}），停止写入`);
          return;
        }
        seen.add(k);
        arr.push(k);
      }
    }
    markStateDirty();
  }
}

export function flushStateOnly(force = false) {
  if (!force && !stateDirty) return true;
  if (stateCapacityBlocked) return false;
  const convOut = Object.create(null);
  const shardWrites = [];
  const shardRemovals = [];
  for (const [cid, conv] of Object.entries(STATE.convs)) {
    const uKeys = Array.isArray(conv.extraStepKeys) ? conv.extraStepKeys : [];
    const bKeys = Array.isArray(conv.extraBillKeys) ? conv.extraBillKeys : [];
    if (uKeys.length > MAX_SHARD_KEYS || bKeys.length > MAX_SHARD_KEYS) {
      stateCapacityBlocked = true;
      log(`[agy-usage] 会话 ${cid} 去重键超硬上限，停止写盘`);
      return false;
    }
    const needShard = uKeys.length > INLINE_EXTRA_KEY_CAP || bKeys.length > INLINE_EXTRA_KEY_CAP;
    const diskConv = {
      ...conv,
      extraSteps: compressIntSteps(conv.extraSteps),
      extraBillSteps: compressIntSteps(conv.extraBillSteps),
      extraStepKeys: needShard ? uKeys.slice(0, INLINE_EXTRA_KEY_CAP) : uKeys,
      extraBillKeys: needShard ? bKeys.slice(0, INLINE_EXTRA_KEY_CAP) : bKeys,
      ...(needShard ? { keyShard: true } : {}),
    };
    const sf = shardFileFor("conv", cid);
    if (needShard) {
      const sp = JSON.stringify({
        u: uKeys.slice(INLINE_EXTRA_KEY_CAP),
        b: bKeys.slice(INLINE_EXTRA_KEY_CAP),
      });
      if (Buffer.byteLength(sp, "utf8") > MAX_STATE_BYTES) {
        stateCapacityBlocked = true;
        log(`[agy-usage] 会话 ${cid} 分片超 16MiB 上限，停止写盘`);
        return false;
      }
      shardWrites.push([sf, sp]);
    } else {
      shardRemovals.push(sf);
    }
    convOut[cid] = diskConv;
  }

  const ctOut = Object.create(null);
  const ctShards = Object.create(null);
  let hasCtShard = false;
  for (const [sid, arr] of Object.entries(STATE.claudeTurns)) {
    const keys = Array.isArray(arr) ? arr : [];
    if (keys.length > MAX_SHARD_KEYS) {
      stateCapacityBlocked = true;
      log(`[agy-usage] 会话 ${sid} claudeTurns 超硬上限，停止写盘`);
      return false;
    }
    const sf = shardFileFor("ct", sid);
    if (keys.length > INLINE_CLAUDE_TURN_CAP) {
      const sp = JSON.stringify(keys.slice(INLINE_CLAUDE_TURN_CAP));
      if (Buffer.byteLength(sp, "utf8") > MAX_STATE_BYTES) {
        stateCapacityBlocked = true;
        log(`[agy-usage] 会话 ${sid} claudeTurns 分片超 16MiB 上限，停止写盘`);
        return false;
      }
      shardWrites.push([sf, sp]);
      ctOut[sid] = keys.slice(0, INLINE_CLAUDE_TURN_CAP);
      ctShards[sid] = true;
      hasCtShard = true;
    } else {
      ctOut[sid] = keys;
      shardRemovals.push(sf);
    }
  }

  const diskState = {
    v: STATE.v || 1,
    bootstrapped: !!STATE.bootstrapped,
    clearedAt: STATE.clearedAt || 0,
    clearIsolated: !!STATE.clearIsolated,
    convs: convOut,
    claudeTurns: ctOut,
    ...(hasCtShard ? { claudeTurnShards: ctShards } : {}),
    ...(Object.keys(STATE.fallbackReceipts || {}).length ? { fallbackReceipts: STATE.fallbackReceipts } : {}),
  };
  const json = JSON.stringify(diskState);
  if (Buffer.byteLength(json, "utf8") > MAX_STATE_BYTES) {
    stateCapacityBlocked = true;
    log("[agy-usage] 状态文件超 16MiB 上限，停止写盘以防重启损坏");
    return false;
  }
  for (const [sf, sp] of shardWrites) {
    if (!writeAtomic(sf, sp, { mode: 0o600 })) return false;
  }
  const ok = writeAtomic(AGY_STATE_FILE, json, { mode: 0o600 });
  if (ok) {
    stateDirty = false;
    for (const sf of shardRemovals) removeShardFile(sf);
  }
  return ok;
}

export function applyStateMarks(marks) {
  if (!isObj(marks)) return;
  if (marks.bootstrapped) STATE.bootstrapped = true;
  if (Array.isArray(marks.convMeta)) {
    for (const m of marks.convMeta) {
      if (!m || !m.cid) continue;
      const conv = ensureConv(m.cid);
      if (!conv.firstTs && m.firstTs) conv.firstTs = m.firstTs;
      if (!conv.firstType && m.firstType) conv.firstType = m.firstType;
      if (m.hasUser) { conv.hasUser = true; conv.envelopeParent = null; }
      if (m.parentConv && !conv.parentConv) conv.parentConv = m.parentConv;
      if (m.envelopeParent && !conv.envelopeParent) {
        conv.envelopeParent = sanitizeEnvelopeParent(m.envelopeParent, m.cid, conv.firstType, conv.hasUser);
      }
      if (m.lastModel) conv.lastModel = m.lastModel;
      if (m.providerId) conv.providerId = m.providerId;
      if (m.upstreamModel) conv.upstreamModel = m.upstreamModel;
      if (Array.isArray(m.refs)) {
        for (const r of m.refs) if (conv.refs.length < 300 && !conv.refs.includes(r)) conv.refs.push(r);
      }
      if (Number.isInteger(m.offset) && m.offset >= 0) conv.offset = m.offset;
      if (Number.isInteger(m.size) && m.size >= 0) conv.size = m.size;
      if (Number.isFinite(m.mtimeMs) && m.mtimeMs >= 0) conv.mtimeMs = m.mtimeMs;
    }
  }
  if (marks.clearCleared) {
    STATE.clearedAt = 0;
    STATE.clearIsolated = false;
    for (const conv of Object.values(STATE.convs)) conv.clearedOffset = 0;
  }
  if (Array.isArray(marks.usageKeys)) {
    for (const [cid, k] of marks.usageKeys) addUsageStep(ensureConv(cid), k);
  }
  if (Array.isArray(marks.billKeys)) {
    for (const [cid, k] of marks.billKeys) addBillStep(ensureConv(cid), k);
  }
  if (Array.isArray(marks.addReceipts)) {
    for (const [cid, receipt] of marks.addReceipts) addFallbackReceipt(cid, receipt);
  }
  if (Array.isArray(marks.consumeReceipts)) {
    for (const [cid, rid] of marks.consumeReceipts) consumeFallbackReceipt(cid, rid);
  }
  markStateDirty();
}

export function lstatNonSymlinkDir(dirPath) {
  try {
    const st = fs.lstatSync(dirPath);
    return !st.isSymbolicLink() && st.isDirectory();
  } catch {
    return false;
  }
}

export function lstatTranscriptPath(convId, brainDir) {
  if (!convId || typeof convId !== "string" || !SID_RE.test(convId)) return null;
  if (!lstatNonSymlinkDir(brainDir)) return null;
  const convDir = path.join(brainDir, convId);
  if (!lstatNonSymlinkDir(convDir)) return null;
  const sysDir = path.join(convDir, ".system_generated");
  if (!lstatNonSymlinkDir(sysDir)) return null;
  const logsDir = path.join(sysDir, "logs");
  if (!lstatNonSymlinkDir(logsDir)) return null;
  const tpath = path.join(logsDir, "transcript.jsonl");
  try {
    const st = fs.lstatSync(tpath);
    if (st.isSymbolicLink() || !st.isFile()) return null;
    return { tpath, st };
  } catch {
    return null;
  }
}

export function hasBrainTranscript(convId, brainDirOverride = null) {
  return !!lstatTranscriptPath(convId, getBrainDir(brainDirOverride));
}

export function registerBrainParent(childConvId, parentConvId) {
  if (!childConvId || !parentConvId) return false;
  const cid = String(childConvId).trim();
  const pid = String(parentConvId).trim();
  if (!cid || !pid || cid.toLowerCase() === pid.toLowerCase() || !SID_RE.test(cid)) return false;
  const conv = ensureConv(cid);
  if (conv.parentConv === pid) return false;
  conv.parentConv = pid;
  markStateDirty();
  return true;
}

export function listClaudeProjectFiles() {
  const files = new Map(); // lowerSid -> { sid, filePath }
  let dirs = [];
  try { dirs = fs.readdirSync(PATHS.projects); } catch { return files; }
  for (const d of dirs) {
    let entries = [];
    const projDir = path.join(PATHS.projects, d);
    try { entries = fs.readdirSync(projDir); } catch { continue; }
    for (const f of entries) {
      if (!f.endsWith(".jsonl")) continue;
      const sid = f.slice(0, -6);
      if (sid) files.set(sid.toLowerCase(), { sid, filePath: path.join(projDir, f) });
    }
  }
  return files;
}

export function listBrainConvIds(brainDir) {
  if (!lstatNonSymlinkDir(brainDir)) return [];
  let entries = [];
  try { entries = fs.readdirSync(brainDir); } catch { return []; }
  return entries.filter((cid) => SID_RE.test(cid) && lstatTranscriptPath(cid, brainDir)).sort();
}

export function importBackfillAppliedSync() {
  let j;
  try {
    const st = fs.lstatSync(BACKFILL_STATE_FILE);
    if (st.isSymbolicLink() || !st.isFile() || st.size > MAX_STATE_BYTES) return;
    j = JSON.parse(fs.readFileSync(BACKFILL_STATE_FILE, "utf8"));
  } catch {
    return;
  }
  if (!isObj(j)) return;
  const applySection = (section, addFn) => {
    if (!isObj(section)) return;
    for (const [cid, arr] of Object.entries(section)) {
      if (!Array.isArray(arr) || !SID_RE.test(cid)) continue;
      const conv = ensureConv(cid);
      for (const item of arr) {
        if (typeof item === "number" && Number.isInteger(item) && item >= 0) addFn(conv, item);
        else if (typeof item === "string" && /^\d+$/.test(item)) addFn(conv, Number(item));
        else if (item != null) addFn(conv, String(item));
      }
    }
  };
  applySection(j.usage, addUsageStep);
  applySection(j.billing, addBillStep);
}
