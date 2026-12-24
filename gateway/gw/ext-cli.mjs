// ─────────────────────────────────────────────────────────────────────
//  ext-cli.mjs —— 扩展 CLI 适配与插件 / MCP 端口门面（L2）
//
//  全部引擎运行时实现通过 poolPort() 委派给当前引擎适配器（agy-ext-ops / codex-ext-ops）；
//  串行写锁与 TOML/stdio 参数工具由 L1 extension-store.mjs 提供。
// ─────────────────────────────────────────────────────────────────────
import { isEnginePortsBound, poolPort } from "./engine-port.mjs";
import { mcpAddArgs, parseStdioTarget, quoteStdioArg, withExtLock } from "./extension-store.mjs";

export { mcpAddArgs, parseStdioTarget, quoteStdioArg, withExtLock };

export function resetPluginStateFlight() {
  if (isEnginePortsBound()) poolPort().resetPluginStateFlight?.();
}

export function listPlugins() {
  return poolPort().listPlugins();
}

export function pluginOp(op, id) {
  return poolPort().pluginOp(op, id);
}

export function currentCodexExtRevision() {
  return poolPort().currentExtRevision();
}

export function listMcp() {
  return poolPort().listMcp();
}

export function addMcp(b, opts = {}) {
  return poolPort().addMcp(b, opts);
}

export function removeMcp(name, opts = {}) {
  return poolPort().removeMcp(name, opts);
}

export function getMcp(b) {
  return poolPort().getMcp(b);
}

export function editMcp(b, opts = {}) {
  return poolPort().editMcp(b, opts);
}

export function disableMcp(name, opts = {}) {
  return poolPort().disableMcp(name, opts);
}

export function enableMcp(name, opts = {}) {
  return poolPort().enableMcp(name, opts);
}

export function forgetMcp(name, opts = {}) {
  return poolPort().forgetMcp(name, opts);
}
