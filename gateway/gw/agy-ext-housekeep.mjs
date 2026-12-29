// ─────────────────────────────────────────────────────────────────────
//  agy-ext-housekeep.mjs —— Antigravity (agy) CLI 完整性、存储扫描与终端凭据辅助（L2）
//
//  由 agy-ext-ops.mjs 复用与再导出，严禁被非 agy 引擎业务模块直接导入。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { execFile } from "node:child_process";
import { CFG, PATHS, PREFIX, log, tz } from "./config.mjs";
import { PROVIDER, keyOf } from "./providers.mjs";
import { isGeminiApiKey, ledger } from "./claude.mjs";
import { termEnv } from "./terminal.mjs";

export function agyRecheckCliIntegrity({ home = CFG.home, prefix = PREFIX } = {}) {
  const agyDest = path.join(home, ".local", "share", "hachineo", "agy");
  const agyScript = process.env.CCAPP_BIN ? path.join(process.env.CCAPP_BIN, "..", "scripts", "install-agy.mjs") : "";
  let pending = false;
  try { pending = fs.readdirSync(agyDest).some((d) => /^\d/.test(d) && fs.existsSync(path.join(agyDest, d, "agy")) && (fs.existsSync(path.join(agyDest, d, ".mismatch")) || !fs.existsSync(path.join(agyDest, d, "manifest.json")))); } catch { /* 目录未就绪或不可读时跳过本轮补核 */ }
  if (!pending || !agyScript || !prefix || !fs.existsSync(agyScript)) return Promise.resolve(null);
  return new Promise((resolve) => {
    execFile(path.join(prefix, "bin", "node"), [agyScript, "--recheck"], { env: termEnv(), timeout: 600000 }, (e, out) => {
      const msg = String(out || "").trim();
      if (msg) log("[agy 补核] " + msg.replace(/\n/g, "；"));
      if (e && e.code === 3) ledger("verify", false, "Antigravity CLI 与本地清单 sha256 不符", msg);
      else if (/^✓/m.test(msg)) ledger("verify", true, "Antigravity CLI 已完成 sha256 校验", msg);
      resolve({ ok: !e, msg });
    });
  });
}

export function agyReconcileCli({ prefix = PREFIX } = {}) {
  const exists = (f) => { try { fs.lstatSync(f); return true; } catch { /* 路径不存在时返回 false */ return false; } };
  const agyUninstalled = prefix && (exists(path.join(path.dirname(prefix), ".agy-uninstalled")) || exists(path.join(path.dirname(prefix), ".claude-uninstalled")));
  if (PATHS.agy && !fs.existsSync(PATHS.agy) && !agyUninstalled) {
    return [{ key: "agy", level: "error", k: tz("找不到 Antigravity CLI (agy) 程序"), v: null, fix: tz("设置 → 更新：重装 Antigravity CLI (agy)"), samples: [PATHS.agy], act: { t: "agy" } }];
  }
  return [];
}

export const agyEngineJunkRoots = ({ home = CFG.home } = {}) => [".claude/debug", ".claude/shell-snapshots", ".claude/backups", ".cache/claude-cli-nodejs"].map((r) => path.join(home, ...r.split("/")));

export function agyEngineJunkUnits({ home = CFG.home, open, live, now, junkDays = 30, keepBackups = 5, inUse }) {
  const h = (...r) => path.join(home, ...r), units = [], DAY = 86400e3;
  const old = (st) => now - st.mtimeMs > junkDays * DAY;
  const busy = (p) => (typeof inUse === "function" ? inUse(open, p) : false);
  const fileUnit = (p, kind, st, auto) => units.push({ path: p, kind, bytes: st.size, newest: st.mtimeMs, inUse: busy(p), auto: auto && !busy(p) });
  const each = (dir, fn) => { let ns = []; try { ns = fs.readdirSync(dir); } catch { /* 目录不可读时跳过 */ } for (const n of ns) { const p = path.join(dir, n); let st; try { st = fs.lstatSync(p); } catch { /* 条目并发消失跳过 */ continue; } fn(p, n, st); } };
  each(h(".claude", "debug"), (p, n, st) => { if (!st.isFile()) return; fileUnit(p, "debug", st, old(st) && !live.has(n.replace(/\.txt$/, ""))); });
  each(h(".claude", "shell-snapshots"), (p, _n, st) => { if (st.isFile()) fileUnit(p, "snapshot", st, old(st)); });
  const backs = [];
  each(h(".claude", "backups"), (p, n, st) => { if (st.isFile() && n.startsWith(".claude.json.backup")) backs.push({ p, st }); });
  backs.sort((a, b) => b.st.mtimeMs - a.st.mtimeMs).forEach((b, i) => fileUnit(b.p, "backup", b.st, i >= keepBackups));
  each(h(".cache", "claude-cli-nodejs"), (pp, _n, st) => {
    if (!st.isDirectory()) return;
    each(pp, (lp, ln, lst) => { if (lst.isDirectory() && ln.startsWith("mcp-logs-")) each(lp, (f, _fn2, fst) => { if (fst.isFile()) fileUnit(f, "mcp-log", fst, old(fst)); }); });
  });
  return units;
}

export async function agyEngineExtraSessionSizes({ home = CFG.home, out, treeInfo }) {
  for (const entry of out) entry.bytes += (await treeInfo(path.join(home, ".claude", "file-history", entry.id))).bytes;
}

export async function agyEngineProgramEntries({ home = CFG.home, agyPath = PATHS.agy, du }) {
  const h = (...r) => path.join(home, ...r);
  const agyDir = agyPath && path.basename(path.dirname(agyPath)) === "current" ? path.dirname(path.dirname(agyPath)) : h(".local", "share", "hachineo", "agy");
  const claudeDir = h(".local", "share", "cccodroid", "claude");
  const scanCliDir = async (dir, engine) => {
    const list = [];
    let cur = ""; try { cur = path.basename(fs.realpathSync(path.join(dir, "current"))); } catch { /* 无 current 软链 */ }
    try {
      for (const v of fs.readdirSync(dir)) if (v !== "current" && fs.lstatSync(path.join(dir, v)).isDirectory()) list.push({ version: v, current: v === cur, bytes: await du(path.join(dir, v)), engine });
    } catch { /* CLI 目录尚未初始化 */ }
    return list;
  };
  const agy = await scanCliDir(agyDir, "agy");
  const claude = path.resolve(claudeDir) === path.resolve(agyDir) ? [] : await scanCliDir(claudeDir, "claude");
  return { agy, claude: [...agy, ...claude] };
}

export function formatAgyLoginCommand(login, hasAgy) {
  const enterprise = login === "enterprise" || login === "console" || login === "business";
  if (!hasAgy) return { cmd: null, hint: tz("Antigravity CLI (agy) 未安装。请先到 设置 → 更新 安装，再回来登录。") };
  return {
    cmd: "SSH_CONNECTION=1 agy\r",
    hint: enterprise
      ? tz("企业账号登录：在 agy 登录界面选择「Use a Google Cloud project」→「Continue with Google Cloud」，用企业账号完成授权。")
      : tz("个人账号登录：在 agy 登录界面选择「Google OAuth」，用个人 Google 账号完成授权。"),
  };
}

export function agyTermKeyMaterial(p = PROVIDER) {
  const rawKey = keyOf(p) || (typeof p?.apiKey === "string" ? p.apiKey.trim() : "");
  return isGeminiApiKey(p, rawKey) ? rawKey : "";
}
