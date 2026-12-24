// ─────────────────────────────────────────────────────────────────────
//  teamwork-guard.mjs —— 升级自动清理旧版托管团队/防套娃插件与 hooks.json 条目
//
//  旧版本曾写入：
//    1. ~/.gemini/config/plugins/hachineo-teamwork-compat/
//    2. ~/.gemini/config/plugins/hachineo-recursion-guard/
//    3. ~/.cache/hachineo-recursion-guard/
//    4. ~/.gemini/config/hooks.json 中 _managedId === "hachineo-recursion-guard" 的条目
//  现已全量下线，网关启动时按 managedBy === "HachiNeo" 且不跟随软链的原则自动安全卸载，
//  绝不误删用户自建插件或其他 hooks.json 配置。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { CFG, log } from "./config.mjs";
import { writeAtomic } from "./statefile.mjs";

export const RECURSION_GUARD_PLUGIN = "hachineo-recursion-guard";
export const TEAMWORK_COMPAT_PLUGIN = "hachineo-teamwork-compat";

function isSymlink(p) {
  try { return fs.lstatSync(p).isSymbolicLink(); } catch { return false; }
}

function isPlainObj(v) {
  return !!v && typeof v === "object" && !Array.isArray(v);
}

function isManagedPluginDir(pluginDir, pjPath) {
  if (isSymlink(pluginDir) || isSymlink(pjPath)) return false;
  try {
    const st = fs.lstatSync(pluginDir);
    if (!st.isDirectory()) return false;
    const pst = fs.lstatSync(pjPath);
    if (!pst.isFile()) return false;
    const j = JSON.parse(fs.readFileSync(pjPath, "utf8"));
    return !!(j && typeof j === "object" && j.managedBy === "HachiNeo");
  } catch {
    return false;
  }
}

function isManagedGuardHookEntry(entry) {
  if (!isPlainObj(entry)) return false;
  if (entry._managedBy === "HachiNeo" && entry._managedId === RECURSION_GUARD_PLUGIN) return true;
  if (Array.isArray(entry.hooks)) {
    return entry.hooks.some((h) => typeof h?.command === "string" && h.command.includes(`${RECURSION_GUARD_PLUGIN}/guard.mjs`));
  }
  return false;
}

function cleanupManagedPlugin(pluginsDir, name) {
  const pluginDir = path.join(pluginsDir, name);
  const pjPath = path.join(pluginDir, "plugin.json");
  if (!fs.existsSync(pluginDir)) return { removed: false };
  if (isSymlink(pluginDir) || isSymlink(pjPath)) return { removed: false, skipped: "symlink" };
  if (!isManagedPluginDir(pluginDir, pjPath)) return { removed: false, skipped: "unmanaged" };
  fs.rmSync(pluginDir, { recursive: true, force: true });
  return { removed: true };
}

function cleanupHooksEntry(hooksPath) {
  if (!fs.existsSync(hooksPath)) return { changed: false, removedCount: 0 };
  let st;
  try {
    st = fs.lstatSync(hooksPath);
  } catch {
    return { changed: false, removedCount: 0 };
  }
  if (!st.isFile() || st.isSymbolicLink()) {
    return { changed: false, removedCount: 0, skipped: st.isSymbolicLink() ? "symlink" : "non-file" };
  }
  let raw;
  try {
    raw = fs.readFileSync(hooksPath, "utf8");
  } catch (e) {
    return { changed: false, removedCount: 0, error: `read hooks.json failed: ${e.message}` };
  }
  let doc;
  try {
    doc = JSON.parse(raw);
  } catch {
    return { changed: false, removedCount: 0, skipped: "bad-json" };
  }
  if (!isPlainObj(doc) || !isPlainObj(doc.hooks) || !Array.isArray(doc.hooks.PreToolUse)) {
    return { changed: false, removedCount: 0 };
  }
  const prevPre = doc.hooks.PreToolUse;
  const nextPre = prevPre.filter((entry) => !isManagedGuardHookEntry(entry));
  const removedCount = prevPre.length - nextPre.length;
  if (removedCount === 0) return { changed: false, removedCount: 0 };

  const nextHooks = { ...doc.hooks };
  if (nextPre.length > 0) nextHooks.PreToolUse = nextPre;
  else delete nextHooks.PreToolUse;

  const nextDoc = { ...doc };
  if (Object.keys(nextHooks).length > 0) nextDoc.hooks = nextHooks;
  else delete nextDoc.hooks;

  if (Object.keys(nextDoc).length === 0) {
    fs.rmSync(hooksPath, { force: true });
    return { changed: true, removedCount, deletedFile: true };
  }
  if (!writeAtomic(hooksPath, JSON.stringify(nextDoc, null, 2) + "\n", { mode: 0o600 })) {
    return { changed: false, removedCount: 0, error: "write hooks.json failed" };
  }
  return { changed: true, removedCount, deletedFile: false };
}

function cleanupGuardCache(home) {
  const cacheRoot = path.join(home, ".cache");
  const cacheDir = path.join(cacheRoot, RECURSION_GUARD_PLUGIN);
  if (isSymlink(cacheRoot) || isSymlink(cacheDir)) return { removed: false, skipped: "symlink" };
  try {
    const st = fs.lstatSync(cacheDir);
    if (!st.isDirectory()) return { removed: false };
    fs.rmSync(cacheDir, { recursive: true, force: true });
    return { removed: true };
  } catch {
    return { removed: false };
  }
}

/** 幂等卸载旧版本写进设备的托管团队/防套娃插件、缓存与 hooks.json 自管条目 */
export function cleanupLegacyTeamworkGuards(home = CFG.home) {
  const gDir = path.join(home, ".gemini");
  const cfgDir = path.join(gDir, "config");
  const pluginsDir = path.join(cfgDir, "plugins");
  const hooksPath = path.join(cfgDir, "hooks.json");

  try {
    const removedPlugins = [];
    const skipped = {};
    if (isSymlink(gDir) || isSymlink(cfgDir)) {
      return { changed: false, removedPlugins, hooksRemoved: 0, cacheRemoved: false, skipped: { root: "symlink" } };
    }
    if (!isSymlink(pluginsDir)) {
      for (const name of [TEAMWORK_COMPAT_PLUGIN, RECURSION_GUARD_PLUGIN]) {
        const res = cleanupManagedPlugin(pluginsDir, name);
        if (res.removed) removedPlugins.push(name);
        else if (res.skipped) skipped[name] = res.skipped;
      }
    } else {
      skipped.pluginsDir = "symlink";
    }

    const hooks = cleanupHooksEntry(hooksPath);
    if (hooks.skipped) skipped.hooks = hooks.skipped;

    const cache = cleanupGuardCache(home);
    if (cache.skipped) skipped.cache = cache.skipped;

    const changed = removedPlugins.length > 0 || hooks.changed || cache.removed;
    if (changed) {
      log(`[agy] 已自动清理旧版托管插件/钩子：plugins=${removedPlugins.join(",") || "none"} hooks=${hooks.removedCount} cache=${cache.removed ? "removed" : "none"}`);
    }
    return {
      changed,
      removedPlugins,
      hooksRemoved: hooks.removedCount,
      hooksDeleted: Boolean(hooks.deletedFile),
      cacheRemoved: cache.removed,
      ...(Object.keys(skipped).length ? { skipped } : {}),
      ...(hooks.error ? { error: hooks.error } : {}),
    };
  } catch (e) {
    log(`[agy] 清理旧版托管插件/钩子失败: ${e.message}`);
    return { changed: false, removedPlugins: [], hooksRemoved: 0, cacheRemoved: false, error: e.message };
  }
}
