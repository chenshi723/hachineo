// ─────────────────────────────────────────────────────────────────────
//  native-sandbox.mjs —— ui-blocks.js 无权限 vm 沙箱加载、热重载门控与活轮次重放（L1 层）
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { CFG, HERE, log } from "./config.mjs";
import { sealed } from "./edition.mjs";
import { APP } from "./appfiles.mjs";
import { getEngineName } from "./engine-port.mjs";
import { gatedHighlightCode, highlightCode } from "./native-highlight.mjs";

const WITH_DEV_BRIDGE = process.env.CCAPP_WITH_DEV_BRIDGE === "1";
const HOT_CHECK_INTERVAL_MS = 500;
const SANDBOX_TIMEOUT_MS = 50;
const MAX_UIBLOCKS_BYTES = 2 * 1024 * 1024;
const REQUIRED_RUNTIME_EXPORTS = ["parseMarkdownBlocks", "itemsToBlocks", "createLiveTurnState", "reduceLiveEvent", "applyNativePatch"];

let schemaEpoch = 1;
let uiBlocksMod = null;
let loadedHotMtime = -1;
let lastHotCheckAt = 0;
const reloadListeners = new Set();

/** 注册 ui-blocks.js 热重载回调（用于广播 reset_live，避免与 native-events.mjs 循环依赖） */
export function onSandboxReload(fn) {
  if (typeof fn !== "function") return () => {};
  reloadListeners.add(fn);
  return () => reloadListeners.delete(fn);
}

/** 仅允许在非封包版或编译期开启 AppConfig.WITH_DEV_BRIDGE 时热读工作区单个 ui-blocks.js */
export function canHotReloadWorkspace(opts = {}) {
  if (opts && opts.withDevBridge !== undefined) {
    return !sealed() || !!opts.withDevBridge;
  }
  return !sealed() || WITH_DEV_BRIDGE;
}

/** 解析当前引擎/应用的助手显示名：Codex 模式默认 Codnexture（可由 CFG.appName/assistantName 覆盖），AGY 保持空串回退 Antigravity */
export function resolveAssistantName(explicit = "") {
  const v = String(explicit || CFG.assistantName || CFG.appName || "").trim();
  if (v) return v;
  const eng = String(CFG.engine || getEngineName() || process.env.APP_ENGINE || process.env.CCAPP_ENGINE || "").trim().toLowerCase();
  return eng === "codex" ? (String(process.env.CCAPP_APP_NAME || "").trim() || "Codnexture") : "";
}

/** 纯沙箱执行经典脚本源码：50ms 超时、无 Node 全局、禁 eval/new Function */
export function loadUiBlocksSandbox(source, { hl = highlightCode, timeout = SANDBOX_TIMEOUT_MS, assistantName = "", appName = "" } = {}) {
  const exportsObj = Object.create(null);
  const sandbox = Object.create(null);
  sandbox.exports = exportsObj;
  sandbox.highlightCode = typeof hl === "function" ? hl : null;
  const defName = String(assistantName || appName || "").trim();
  if (defName) sandbox.defaultAssistantName = defName;
  vm.runInNewContext(String(source || ""), sandbox, {
    timeout, filename: "ui-blocks.js", contextCodeGeneration: { strings: false, wasm: false },
  });
  if (typeof exportsObj.parseMarkdownBlocks !== "function" || typeof exportsObj.itemsToBlocks !== "function") {
    throw new Error("ui-blocks.js 缺少必需导出函数");
  }
  return exportsObj;
}

function assertRuntimeUiBlocksExports(mod) {
  for (const name of REQUIRED_RUNTIME_EXPORTS) {
    if (typeof mod?.[name] !== "function") throw new Error(`ui-blocks.js 缺少必需运行时导出函数: ${name}`);
  }
  return mod;
}

function readBundledUiBlocksSource() {
  if (APP) {
    const txt = APP.text("gw/ui-blocks.js");
    if (txt) return txt;
    const buf = APP.code("gw/ui-blocks.js");
    if (buf) return buf.toString("utf8");
  }
  return fs.readFileSync(path.join(HERE, "gw", "ui-blocks.js"), "utf8");
}

export function ensureUiBlocksLoaded() {
  if (!uiBlocksMod) {
    uiBlocksMod = assertRuntimeUiBlocksExports(loadUiBlocksSandbox(readBundledUiBlocksSource(), { hl: gatedHighlightCode }));
  }
  return uiBlocksMod;
}

/** 原子捕获 { mod, epoch } 对，确保跨 await 后返回与构造块使用同一代版本号（B5-08） */
export function captureUiBlocks() {
  return { mod: ensureUiBlocksLoaded(), epoch: schemaEpoch };
}

function readRegularFileBounded(filePath, maxBytes) {
  const flags = fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW || 0);
  const fd = fs.openSync(filePath, flags);
  try {
    const st = fs.fstatSync(fd);
    if (!st.isFile()) return null;
    if (st.size > maxBytes) throw new Error(`ui-blocks.js exceeds ${maxBytes} bytes`);
    const buf = Buffer.allocUnsafe(st.size);
    let off = 0;
    while (off < st.size) {
      const n = fs.readSync(fd, buf, off, st.size - off, off);
      if (n <= 0) break;
      off += n;
    }
    return { st, src: buf.subarray(0, off).toString("utf8") };
  } finally {
    try { fs.closeSync(fd); } catch { /* 忽略关闭异常 */ }
  }
}

/** 按 mtimeMs ≥ 500ms 节流检查工作区唯一文件 <workspace>/ui-blocks.js */
export function maybeHotReload(opts = {}) {
  const force = !!opts.force;
  if (!canHotReloadWorkspace(opts)) return { reloaded: false, allowed: false, schemaEpoch };
  const now = Date.now();
  if (!force && now - lastHotCheckAt < HOT_CHECK_INTERVAL_MS) {
    return { reloaded: false, allowed: true, throttled: true, schemaEpoch };
  }
  lastHotCheckAt = now;
  const wsFile = path.join(opts.workspace || CFG.workspace, "ui-blocks.js");
  let reloadedEpoch = 0;
  try {
    const st0 = fs.lstatSync(wsFile);
    if (!st0.isFile() || st0.isSymbolicLink()) return { reloaded: false, allowed: true, schemaEpoch };
    if (st0.mtimeMs === loadedHotMtime && uiBlocksMod) return { reloaded: false, allowed: true, schemaEpoch };
    const opened = readRegularFileBounded(wsFile, MAX_UIBLOCKS_BYTES);
    if (!opened) return { reloaded: false, allowed: true, schemaEpoch };
    const nextMod = assertRuntimeUiBlocksExports(loadUiBlocksSandbox(opened.src, { hl: gatedHighlightCode }));
    uiBlocksMod = nextMod;
    loadedHotMtime = opened.st.mtimeMs;
    schemaEpoch++;
    reloadedEpoch = schemaEpoch;
    log(`[native] 已热重载工作区 ui-blocks.js（schemaEpoch=${schemaEpoch}）`);
  } catch (e) {
    if (e && e.code === "ENOENT") return { reloaded: false, allowed: true, schemaEpoch };
    log(`[native] 工作区 ui-blocks.js 热重载失败，保留旧版：${e?.message || e}`);
    return { reloaded: false, allowed: true, error: String(e?.message || e), schemaEpoch };
  }
  const listenerErrors = [];
  for (const fn of [...reloadListeners]) {
    try {
      fn(reloadedEpoch);
    } catch (e) {
      const msg = String(e?.message || e);
      listenerErrors.push(msg);
      log(`[native] ui-blocks.js 热重载监听回调失败（已隔离）：${msg}`);
    }
  }
  return {
    reloaded: true,
    allowed: true,
    schemaEpoch: reloadedEpoch,
    ...(listenerErrors.length ? { listenerErrors } : {}),
  };
}

export function getSchemaEpoch() { return schemaEpoch; }

/** 统一活轮次重放：仅消费调用方捕获的 { mod, epoch } 与等待前定格的 logSnap，绝不重读 live.log 或跨 await 重新取代号 */
export function replayLiveBlocks({ mod, epoch }, runId, sid, logSnap, { mergeProse = true, cwd = "", compactToolPatches = true, assistantName = "" } = {}) {
  if (!runId || !Array.isArray(logSnap) || !logSnap.length) return [];
  const st = mod.createLiveTurnState(runId, sid, epoch, { mergeProse, compactToolPatches, cwd, assistantName: resolveAssistantName(assistantName) });
  let doc = { schemaEpoch: epoch, blocks: [] };
  for (let i = 0; i < logSnap.length; i++) {
    const patches = mod.reduceLiveEvent(st, logSnap[i]);
    for (let j = 0; j < patches.length; j++) doc = mod.applyNativePatch(doc, patches[j]);
  }
  return doc.blocks;
}

export function _resetSandboxForTest() {
  uiBlocksMod = null;
  loadedHotMtime = -1;
  lastHotCheckAt = 0;
  schemaEpoch = 1;
}
