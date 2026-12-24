// ─────────────────────────────────────────────────────────────────────
//  loader-bin.mjs —— targetSdk ≥ 29「经加载器」模式跳板目录管理（L1）
//
//  agy（Go）与 codex（静态 musl ELF）均直发裸 SYS_execve，绕过 LD_PRELOAD；
//  在 targetSdk 36（W^X）下直接 exec 数据目录里的 bash/node/git 等会报 EACCES。
//  本模块在 files/loader-bin/ 下建立指向 APK 原生库 libccrun.so（SELinux 允许 exec）
//  的软链，并统一提供 PATH 前置与 SHELL=$CCAPP_LOADER_BIN/bash 注入，供 claude.mjs (L2)
//  与 codex-client.mjs / codex-pool.mjs (L1) 共用，避免层序倒挂。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { CFG, PREFIX, log } from "./config.mjs";

export const LOADER_BIN_CORE = Object.freeze(["bash", "sh", "xdg-open", "termux-open-url"]);
const loaderBinCache = new Map(); // loaderBin -> { target, mtimes: Map<dir, mtimeMs> }

/** 清空跳板目录扫描缓存（供单测隔离使用） */
export function resetLoaderBinCache() {
  loaderBinCache.clear();
}

const aliasKey = (p) => String(p || "").replace(/\/+$/, "").replace(/^\/data\/user\/0(?=\/|$)/, "/data/data");

/** 将 entry 置顶插入冒号分隔的 PATH（已在首位则去重不变，兼容 /data/user/0 与 /data/data 别名去重） */
export function prependPathEntry(pathStr, entry) {
  const dir = String(entry || "").trim();
  const cur = String(pathStr || "");
  if (!dir) return cur;
  const dirKey = aliasKey(dir);
  const parts = cur ? cur.split(":").filter(Boolean) : [];
  if (parts[0] === dir && parts.slice(1).every((p) => aliasKey(p) !== dirKey)) return cur;
  return [dir, ...parts.filter((p) => aliasKey(p) !== dirKey)].join(":");
}

/** 准备 targetSdk ≥ 29 跳板软链目录，返回 loaderBin 绝对路径；无需或失败时返回 "" */
export function ensureLoaderBin(envLike = process.env, { extraDirs = [] } = {}) {
  const env = envLike && typeof envLike === "object" ? envLike : {};
  const execMode = String(env.CCAPP_EXEC || "").trim();
  const loaderRun = String(env.CCAPP_LOADER_RUN || "").trim();
  const explicitLoaderBin = String(env.CCAPP_LOADER_BIN || "").trim();
  const loaderBin = explicitLoaderBin || (CFG.runtime ? path.join(CFG.runtime, "loader-bin") : "");
  const wantLoader = execMode === "loader" || (!execMode && Boolean(explicitLoaderBin));
  if (!wantLoader || !loaderRun || !loaderBin || !fs.existsSync(loaderRun)) return "";

  const homeDirs = [...new Set([CFG.home, env.CCAPP_HOME, env.HOME].filter(Boolean))];
  const prefixDirs = [...new Set([PREFIX, env.PREFIX].filter(Boolean))];
  const rawScanDirs = [
    env.CCAPP_BIN && path.join(env.CCAPP_BIN, "..", "pre"),
    ...prefixDirs.map((p) => path.join(p, "bin")),
    ...homeDirs.flatMap((h) => [
      path.join(h, ".hachineo", "bin"),
      path.join(h, ".codnexture", "bin"),
      path.join(h, ".cccodroid", "bin"),
      path.join(h, ".gemini", "antigravity-cli", "bin"),
    ]),
    env.CCAPP_BIN,
    ...(Array.isArray(extraDirs) ? extraDirs : []),
  ].filter(Boolean);
  const scanDirs = [...new Set(rawScanDirs.map((d) => path.resolve(d)))];

  const curMtimes = new Map();
  for (const d of scanDirs) {
    try { curMtimes.set(d, fs.statSync(d).mtimeMs); }
    catch { /* 目录尚不存在时记录 -1 参与缓存对比 */ curMtimes.set(d, -1); }
  }
  const hit = loaderBinCache.get(loaderBin);
  if (hit && hit.target === loaderRun && fs.existsSync(path.join(loaderBin, "bash")) && hit.mtimes.size === curMtimes.size) {
    let same = true;
    for (const [d, mt] of curMtimes) {
      if (hit.mtimes.get(d) !== mt) { same = false; break; }
    }
    if (same) return loaderBin;
  }

  try {
    fs.mkdirSync(loaderBin, { recursive: true, mode: 0o700 });
    const want = new Set(LOADER_BIN_CORE);
    for (const d of scanDirs) {
      let ents;
      try { ents = fs.readdirSync(d); }
      catch { /* 跳过不存在或不可读的扫描目录 */ continue; }
      for (const name of ents) {
        if (!name || name === "." || name === ".." || name.includes("/") || name.startsWith(".")) continue;
        try {
          const st = fs.statSync(path.join(d, name));
          if (!st.isFile() || (st.mode & 0o111) === 0) continue;
        } catch { /* 失效软链或无权 stat 项跳过 */ continue; }
        want.add(name);
      }
    }
    const existing = new Set();
    try {
      for (const name of fs.readdirSync(loaderBin)) existing.add(name);
    } catch { /* 首次创建目录时忽略读取异常 */ }
    for (const name of want) {
      const link = path.join(loaderBin, name);
      let ok = false;
      if (existing.has(name)) {
        try { ok = fs.readlinkSync(link) === loaderRun; }
        catch { /* 非软链条目将重新覆盖 */ }
      }
      if (!ok) {
        try { fs.unlinkSync(link); } catch { /* 旧项不存在时忽略删除 */ }
        try { fs.symlinkSync(loaderRun, link); } catch { /* 并发建链冲突时忽略 */ }
      }
    }
    for (const name of existing) {
      if (want.has(name) || name.startsWith(".")) continue;
      try { fs.unlinkSync(path.join(loaderBin, name)); } catch { /* 清理过期软链失败可忽略 */ }
    }
    loaderBinCache.set(loaderBin, { target: loaderRun, mtimes: curMtimes });
    return loaderBin;
  } catch (e) {
    log(`[loader-bin] 准备跳板目录失败: ${e.message}`);
    return "";
  }
}

/** 在 loader 模式下就地补齐 env 的 CCAPP_LOADER_BIN、CCAPP_SHELL、SHELL 与前置 PATH */
export function applyLoaderBinEnv(env, { extraDirs = [], fallbackShell = "/system/bin/sh", preserveExplicitShell = false } = {}) {
  if (!env || typeof env !== "object") return "";
  const loaderBin = ensureLoaderBin(env, { extraDirs });
  if (!loaderBin) return "";
  env.CCAPP_LOADER_BIN = loaderBin;
  const lbKey = aliasKey(path.resolve(loaderBin));
  const curShell = String(env.SHELL || "");
  const curShellKey = curShell ? aliasKey(path.resolve(curShell)) : "";
  const shellInsideLb = curShell && (curShellKey === lbKey || curShellKey.startsWith(lbKey + "/") || curShell.includes("libccrun.so"));
  if (!env.CCAPP_SHELL) {
    const pfx = env.PREFIX || PREFIX;
    env.CCAPP_SHELL = (!shellInsideLb && curShell) || (pfx ? path.join(pfx, "bin", "bash") : fallbackShell);
  }
  if (!preserveExplicitShell) env.SHELL = path.join(loaderBin, "bash");
  env.PATH = prependPathEntry(env.PATH || "", loaderBin);
  return loaderBin;
}
