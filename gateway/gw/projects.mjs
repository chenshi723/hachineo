// ── 项目 ──────────────────────────────────────────────────────────────
// 一个项目 = 一个工作目录 + 自己的指令（目录里的 CLAUDE.md）+ 默认型号 / 思考强度 / 权限模式。
// 项目里开的对话 cwd 就是项目目录（claude 按 cwd 把会话记录放进 ~/.claude/projects/<目录名>/），
// 所以「哪些对话属于这个项目」直接看会话的 cwd，不另记一份映射。
// 清单存在 home/ccapp-projects.json；目录本身不归我们管，删项目默认只删清单里这一条。
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { spawn } from "node:child_process";
import { CFG, PATHS, log, tz } from "./config.mjs";
import { dec, fileKind, NEXT, readJsonObj, sendJson } from "./http.mjs";
import { PEEK_CACHE, findSessionFile, listSessions, peekSession } from "./sessions.mjs";
import { SESSION_MUTATING, trashSession } from "./sessionops.mjs";
import { termEnv } from "./terminal.mjs";
import { killTree } from "./claude.mjs";
import { RUNS, runOfSession } from "./runs.mjs";
import { isHistoryTxLocked } from "./session-history-tx.mjs";
import { revokePeerConversationBySessionId } from "./peer-sessions.mjs";
import { checkSession, resealAfterEdit } from "./integrity.mjs";
import { rewriteLines } from "./bigfile.mjs";
import { pathBlocked } from "./files.mjs";
import { createInitialProjectInstruction, normalizeProjectInstructionText, readProjectInstruction, writeProjectInstruction } from "./project-instr.mjs";
import { holdsPrivate, isProtectedRoot } from "./pathguard.mjs";
import { loadState, saveState } from "./statefile.mjs";
import { syncGitSafe } from "./gitsafe.mjs";
import { PROVIDER_MIGRATED_FROM, isLegacyRetiredProvider, isSelectableProvider, providerById } from "./providers.mjs";
import { getEngineName, poolPort } from "./engine-port.mjs";
import { defaultProviderId, engineProfile, parseCodexMcpFromToml } from "./engine-catalog.mjs";
import { projectSlug } from "./project-dir.mjs";
export { projectSlug };

const FILE = path.join(CFG.home, "ccapp-projects.json");
// 项目颜色：和界面强调色同一套饱和度，按顺序分配（用户可改）
export const PROJ_COLORS = ["#c96442", "#2f6aa8", "#3d7a2a", "#8a5cb8", "#b08a2e", "#2f8a8a", "#b0506e", "#6b7280"];
const SAME = ["", "follow"];   // 「跟随全局」存成空串

// 读坏了（语法错、不是数组）原文件留底成 .bad-*，别让下一次保存把整张表覆盖掉（gw/statefile.mjs）
export let PROJECTS = loadState(FILE, { shape: (j) => (Array.isArray(j) ? j.filter((p) => p && typeof p.id === "string" && typeof p.path === "string") : undefined), fallback: () => [] }).data;
/** 落盘成功 true；失败 false —— 调用方要如实回报，别说「已保存」（0.6.9 审计 195-N.1） */
function save() {
  const ok = saveState(FILE, PROJECTS, { mode: 0o644 });
  if (ok) syncGitSafe(PROJECTS.map((p) => p.path));    // 落盘成功后再同步 git safe.directory（P2-18）
  return ok;
}
const SAVE_FAIL = () => ({ ok: false, error: "save_failed", message: tz("项目清单没保存上（存储满了或不可写），重启后这次改动会丢") });

const real = (d) => { try { return fs.realpathSync(d); } catch { return path.resolve(String(d || "")); } };
const isDir = (d) => { try { return fs.statSync(d).isDirectory(); } catch { return false; } };

export const projectById = (id) => PROJECTS.find((p) => p.id === id) || null;
/** 目录属于哪个项目：等于项目目录或在它下面（取最深的那个） */
export function projectOfDir(dir) {
  if (!dir) return null;
  const d = real(dir);
  let best = null;
  for (const p of PROJECTS) {
    const r = real(p.path);
    if ((d === r || d.startsWith(r + "/")) && (!best || r.length > real(best.path).length)) best = p;
  }
  return best;
}
/** 项目的默认值（空串 = 跟随全局） */
/** 换了全局接口：没单独指定接口的项目，模型名是给原来那家的，跟全局的 SETTINGS.model 一样清掉（0.6.9 审计 195-E.1）。返回清了几个 */
export function clearFollowingModels() {
  let n = 0;
  for (const p of PROJECTS) if (p.model && !SAME.includes(p.model) && SAME.includes(p.provider || "")) { p.model = ""; n++; }
  if (n && !save()) log("⚠️ 项目清单没保存上（换接口时清旧模型名）");
  return n;
}
export function projectDefaults(p) {
  ensureMigrated();   // F-G4-3 B1：首次读项目默认时把钉在 Claude 预置的旧默认迁回 antigravity
  if (!p) return {};
  const v = (x) => (SAME.includes(x || "") ? undefined : x);
  return { model: v(p.model), effort: v(p.effort), perm: v(p.perm), provider: v(p.provider) };   // provider：项目里的会话默认用哪家（模型名是给这家的）
}
/** F-G4-3（reg-models B1）：补 MIG-10 未做的项目默认钉选迁移，与 sessmodel.mjs 的
 *  会话迁移同口径。项目默认钉在 Claude 预置（anthropic / anthropic-key）上时，
 *  会话无钉选会回落到它（effectiveModel、run.mjs 的 pickProvider / startRun 都经
 *  projectDefaults），看到的是 0 个 Gemini 的 Claude 静态清单 LOGIN_MODELS（INV-4 G4）。
 *  agy-only 下那家已被隐藏，把这类钉选迁回 antigravity，模型置空（接口默认，跟
 *  clearFollowingModels 换家时的做法一致；本来就跟随的保持跟随），逐条记日志并落盘。
 *  只在 agy-only 下迁：非 agy-only 设备上 Claude 预置仍可用，不动。返回迁了的项目号。
 *
 *  注意：迁移不得在模块顶层跑。providers.mjs → models.mjs → sessmodel.mjs →
 *  projects.mjs → providers.mjs 是循环 import；providers 先被 import 时，projects
 *  的顶层求值早于 providers.mjs 的 `let PROVIDER` 初始化，此时调 providerById 会撞上
 *  暂时性死区（ReferenceError，会话迁移已复现过）。所以改成首次读项目默认时懒迁移——
 *  读默认的调用一定发生在全部模块初始化完成之后。 */
export function migrateHiddenProjectPins() {
  const moved = [];
  for (const p of PROJECTS) {
    if (!p) continue;
    if (typeof p.provider === "string" && p.provider && isLegacyRetiredProvider(p.provider)) {
      const defProv = defaultProviderId(getEngineName());
      log(`[厂商] 旧接口 "${p.provider}" 已下线：项目「${p.name}」默认已自动切回 ${defProv}`);
      if (p.model && !SAME.includes(p.model)) p.model = "";
      p.provider = defProv;
      moved.push(p.id);
    } else if (PROVIDER_MIGRATED_FROM && SAME.includes(p.provider || "") && p.model && !SAME.includes(p.model)) {
      log(`[厂商] 全局旧接口 "${PROVIDER_MIGRATED_FROM}" 已下线：清空跟随项目「${p.name}」的模型名 "${p.model}"`);
      p.model = "";
      moved.push(p.id);
    }
  }
  if (moved.length && !save()) log("⚠️ 项目清单没保存上（迁移已下线厂商钉选）");
  return moved;
}
let MIGRATED_ONCE = false;
function ensureMigrated() {
  if (MIGRATED_ONCE) return;
  MIGRATED_ONCE = true;
  migrateHiddenProjectPins();
}

function slugName(name) {
  const s = String(name).trim().toLowerCase().replace(/[^a-z0-9一-龥._-]+/g, "-").replace(/^-+|-+$/g, "").slice(0, 40);
  return s || "project";
}
function newId() { return Date.now().toString(36) + Math.random().toString(36).slice(2, 6); }

/** 列表：带每个项目的对话数、最后活动时间、记忆条数 */
function listProjects() {
  const sess = listSessions(5000);
  return PROJECTS.map((p) => {
    const r = real(p.path);
    const mine = sess.filter((s) => s.cwd && (real(s.cwd) === r || real(s.cwd).startsWith(r + "/")));
    return {
      ...p,
      exists: isDir(p.path),
      sessions: mine.length,
      lastAt: Math.max(p.created || 0, ...mine.map((s) => s.mtime || 0)),
      memory: memoryEntries(p).length,
    };
  });
}
const MEM_MAX_FILES = 200;
const MEM_MAX_BYTES = 1 << 20;   // 单条记忆查看上限 1 MB
const MEM_NAME_RE = /^[^/\\\x00-\x1f\x7f]+\.md$/;

/** 严格定位当前项目的私有记忆目录（~/.claude/projects/<slug>/memory）：
 *  逐级 lstat 拒绝软链，且 realpath 必须精确落回 projects/<slug>/memory，防止软链跳出边界。 */
function safeMemoryDir(p) {
  let projRoot;
  try {
    if (!fs.lstatSync(PATHS.projects).isDirectory()) return null;
    projRoot = fs.realpathSync(PATHS.projects);
  } catch { return null; }
  const slug = projectSlug(real(p.path));
  if (!slug || slug === "." || slug === ".." || slug.includes("/") || slug.includes("\\")) return null;
  const slugDir = path.join(projRoot, slug);
  try { if (!fs.lstatSync(slugDir).isDirectory()) return null; } catch { return null; }
  const memDir = path.join(slugDir, "memory");
  try { if (!fs.lstatSync(memDir).isDirectory()) return null; } catch { return null; }
  try {
    const realMem = fs.realpathSync(memDir);
    return realMem === memDir ? realMem : null;
  } catch { return null; }
}

const CODEX_DOC_FILES = ["AGENTS.override.md", "AGENTS.md"];
function safeCodexProjectDoc(projPath, rel) {
  if (typeof rel !== "string" || !rel || rel.length > 255 || rel.startsWith("/") || rel.includes("\\") || /[\x00-\x1f\x7f]/.test(rel)) return null;
  const segs = rel.split("/");
  if (segs.some((s) => !s || s === "." || s === "..")) return null;
  if (!CODEX_DOC_FILES.includes(rel) && !(segs[0] === ".codex" && segs.length >= 2 && segs.length <= 3)) return null;
  let root;
  try { root = fs.realpathSync(projPath); } catch { /* 项目根目录不可访问 */ return null; }
  let cur = root;
  for (let i = 0; i < segs.length - 1; i++) {
    cur = path.join(cur, segs[i]);
    try { const st = fs.lstatSync(cur); if (st.isSymbolicLink() || !st.isDirectory()) return null; } catch { /* 子目录不存在 */ return null; }
  }
  const full = path.join(cur, segs[segs.length - 1]);
  return path.dirname(full) === cur ? full : null;
}
function codexDocEntries(p) {
  const out = [];
  const pushFile = (rel, full, isIndex = false) => {
    try {
      const st = fs.lstatSync(full);
      if (st.isSymbolicLink() || !st.isFile() || st.size > MEM_MAX_BYTES) return;
      out.push({ file: rel, name: rel, isIndex, size: st.size, mtime: Math.floor(st.mtimeMs) });
    } catch { /* 缺失或不可读文件跳过 */ }
  };
  for (const name of CODEX_DOC_FILES) {
    const full = safeCodexProjectDoc(p.path, name);
    if (full) pushFile(name, full, true);
  }
  const dotCodex = safeCodexProjectDoc(p.path, ".codex/x") ? path.dirname(safeCodexProjectDoc(p.path, ".codex/x")) : null;
  if (dotCodex) {
    const walk = (dir, prefix, depth) => {
      let ents;
      try { ents = fs.readdirSync(dir, { withFileTypes: true }); } catch { /* 目录不可读跳过 */ return; }
      for (const e of ents.sort((a, b) => a.name.localeCompare(b.name))) {
        if (e.name.startsWith(".") || e.isSymbolicLink()) continue;
        const rel = `${prefix}/${e.name}`, full = path.join(dir, e.name);
        if (e.isFile()) pushFile(rel, full, false);
        else if (e.isDirectory() && depth < 1) walk(full, rel, depth + 1);
      }
    };
    walk(dotCodex, ".codex", 0);
  }
  return out;
}
/** 项目记忆：AGY 读 ~/.claude/projects/<slug>/memory/*.md；Codex 另纳入 AGENTS.md / AGENTS.override.md / .codex/* */
function memoryEntries(p) {
  const out = engineProfile(getEngineName()).projectDocFiles.length ? codexDocEntries(p) : [];
  const seen = new Set(out.map((x) => x.file));
  const dir = safeMemoryDir(p);
  if (dir) {
    let names = [];
    try { names = fs.readdirSync(dir); } catch { /* 记忆目录不可读时忽略 */ }
    const mem = [];
    for (const file of names) {
      if (!MEM_NAME_RE.test(file) || file.length > 255 || file === ".md" || seen.has(file)) continue;
      let st;
      try { st = fs.lstatSync(path.join(dir, file)); } catch { /* 跳过不可读条目 */ continue; }
      if (!st.isFile()) continue;
      mem.push({ file, name: file.slice(0, -3), isIndex: file === "MEMORY.md", size: st.size, mtime: st.mtimeMs });
    }
    mem.sort((a, b) => (b.isIndex - a.isIndex) || (b.mtime - a.mtime) || a.file.localeCompare(b.file));
    for (const x of mem) out.push({ ...x, mtime: Math.floor(x.mtime) });
  }
  return out.slice(0, MEM_MAX_FILES);
}

/** 纯只读读取单条记忆文件：单层 .md 文件名（Codex 兼容 AGENTS*.md 与 .codex/*）+ lstat + O_NOFOLLOW|O_NONBLOCK */
function readMemoryFile(p, fileParam) {
  const file = String(fileParam || "");
  const codex = engineProfile(getEngineName()).isCodex;
  const codexFull = codex ? safeCodexProjectDoc(p.path, file) : null;
  let full = codexFull;
  if (!full) {
    if (!file || file.length > 255 || file === ".md" || file === "." || file === ".." || path.basename(file) !== file || !MEM_NAME_RE.test(file)) {
      return { status: 400, body: { error: "bad_name", message: tz("记忆文件名不合法") } };
    }
    const dir = safeMemoryDir(p);
    if (!dir) return { status: 404, body: { error: "not_found", message: tz("记忆不存在") } };
    full = path.join(dir, file);
    if (path.dirname(full) !== dir) return { status: 400, body: { error: "bad_name", message: tz("记忆文件名不合法") } };
  }
  let lst;
  try { lst = fs.lstatSync(full); }
  catch (e) {
    if (e.code === "ENOENT") return { status: 404, body: { error: "not_found", message: tz("记忆不存在") } };
    return { status: 500, body: { error: e.code || "io_error", message: e.code || e.message } };
  }
  if (lst.isSymbolicLink() || !lst.isFile()) return { status: 403, body: { error: "forbidden", message: tz("只允许查看普通记忆文件") } };
  if (lst.size > MEM_MAX_BYTES) return { status: 413, body: { error: "too_large", message: tz("记忆文件太大了（超过 1 MB）") } };
  const c = fs.constants;
  let fd = null;
  try {
    fd = fs.openSync(full, c.O_RDONLY | (c.O_NOFOLLOW || 0) | (c.O_NONBLOCK || 0));
    const fst = fs.fstatSync(fd);
    if (!fst.isFile() || fst.dev !== lst.dev || fst.ino !== lst.ino) return { status: 403, body: { error: "forbidden", message: tz("只允许查看普通记忆文件") } };
    if (fst.size > MEM_MAX_BYTES) return { status: 413, body: { error: "too_large", message: tz("记忆文件太大了（超过 1 MB）") } };
    let openedReal = null;
    try { openedReal = fs.readlinkSync("/proc/self/fd/" + fd); } catch { /* 无 procfs 时略过 */ }
    if (openedReal && openedReal !== full) return { status: 403, body: { error: "forbidden", message: tz("只允许查看普通记忆文件") } };
    const chunks = [];
    let total = 0;
    const buf = Buffer.allocUnsafe(Math.min(Math.max(fst.size, 4096), 65536));
    while (true) {
      const n = fs.readSync(fd, buf, 0, buf.length, null);
      if (n <= 0) break;
      total += n;
      if (total > MEM_MAX_BYTES) return { status: 413, body: { error: "too_large", message: tz("记忆文件太大了（超过 1 MB）") } };
      chunks.push(Buffer.from(buf.subarray(0, n)));
    }
    return { status: 200, body: { file, name: codexFull ? file : file.slice(0, -3), isIndex: file === "MEMORY.md" || CODEX_DOC_FILES.includes(file), size: total, mtime: Math.floor(fst.mtimeMs), text: Buffer.concat(chunks, total).toString("utf8") } };
  } catch (e) {
    if (e.code === "ENOENT") return { status: 404, body: { error: "not_found", message: tz("记忆不存在") } };
    if (e.code === "ELOOP") return { status: 403, body: { error: "forbidden", message: tz("只允许查看普通记忆文件") } };
    return { status: 500, body: { error: e.code || "io_error", message: e.code || e.message } };
  } finally {
    if (fd != null) try { fs.closeSync(fd); } catch { /* 关闭句柄失败忽略 */ }
  }
}
/** 项目自带的 MCP 服务器（Codex 读 .codex/config.toml + .mcp.json 回退；AGY 读 .mcp.json） */
function projectMcp(p) {
  const names = [], add = (n) => { if (n && !names.includes(n)) names.push(n); };
  if (engineProfile(getEngineName()).isCodex) {
    const cf = path.join(p.path, ".codex", "config.toml");
    try {
      const st = fs.lstatSync(cf);
      if (st.isFile() && st.size <= (1 << 20)) for (const m of parseCodexMcpFromToml(fs.readFileSync(cf, "utf8"))) add(m.name);
    } catch { /* .codex/config.toml 缺失或不可读时回退 .mcp.json */ }
  }
  const f = path.join(p.path, ".mcp.json");
  try {
    const st = fs.lstatSync(f);
    if (st.isFile() && st.size <= (1 << 20)) for (const k of Object.keys(JSON.parse(fs.readFileSync(f, "utf8")).mcpServers || {})) add(k);
  } catch { /* .mcp.json 缺失或损坏时忽略 */ }
  return names;
}
/** 顶层文件（目录在前），给项目页「文件」一栏 */
function topFiles(p, max = 40) {
  let ents = [];
  try { ents = fs.readdirSync(p.path, { withFileTypes: true }); } catch { return []; }
  return ents.filter((e) => e.name !== ".git")
    .sort((a, b) => (b.isDirectory() - a.isDirectory()) || a.name.localeCompare(b.name))
    // 带上大小和类型：查看器按它们决定怎么打开、过不过 16 MB 的上限（以前不带，上限在项目页失效，11-04 报告 三）
    .slice(0, max).map((e) => {
      const dir = e.isDirectory();
      let size = 0; if (!dir) try { size = fs.statSync(path.join(p.path, e.name)).size; } catch { /* 文件在枚举瞬间被移除或无权 stat，大小回退 0 */ }
      return { name: e.name, dir, size, kind: fileKind(e.name, dir) };
    });
}

export function buildGitCloneArgs(url, dest) {
  return ["-c", "protocol.ext.allow=never", "-c", "core.fsmonitor=false", "clone", "--depth", "50", "--", url, dest];
}

function gitClone(url, dest) {
  return new Promise((resolve, reject) => {
    // 和面板别处的 git 同口径：不许 ext:: 传输、不跑 fsmonitor；地址前加 --，别被当成选项（v4pro 复核 0.6.10，一致性）
    const c = spawn("git", buildGitCloneArgs(url, dest), { env: { ...termEnv(), GIT_TERMINAL_PROMPT: "0" }, detached: true, stdio: ["ignore", "pipe", "pipe"] });
    c.stdout.resume();
    let err = "";
    c.stderr.on("data", (d) => { err = (err + d).slice(-2000); });
    const t = setTimeout(() => { killTree(c); reject(new Error(tz("克隆超时（5 分钟）"))); }, 5 * 60000);
    c.on("error", (e) => { clearTimeout(t); reject(e); });
    c.on("close", (code) => { clearTimeout(t); code === 0 ? resolve() : reject(new Error(err.trim().split("\n").pop() || "git clone " + code)); });
  });
}

/** 把一个会话挪进 / 挪出项目：jsonl 和旁边的同名目录搬到新 cwd 对应的目录，记录里的 cwd 改写，--resume 才找得到 */
export function moveSession(sid, projectId) {
  const found = findSessionFile(sid);
  if (!found) throw new Error(tz("找不到这个会话"));
  // 正在生成或空闲推送（idleBurst）的会话不能搬：还开着原文件往里追加，搬完删掉原文件，这一轮的记录就没了
  if (runOfSession(sid) || poolPort().hasIdleBurst(sid) || SESSION_MUTATING.has(sid) || isHistoryTxLocked(sid)) {
    throw Object.assign(new Error(tz("这个会话正在生成中。")), { status: 409 });
  }
  const p = projectId ? projectById(projectId) : null;
  if (projectId && !p) throw new Error(tz("项目不存在"));
  const cwd = p ? real(p.path) : real(CFG.workspace);
  const dir = path.join(PATHS.projects, projectSlug(cwd));
  // 目录名只是 cwd 把非字母数字换成 -：slug-a 和 slug_a 落在同一个目录。目录相同不等于已经在目标项目，
  // 记录里的 cwd 不一样就照样改写（原地换），只是附件目录不用搬（#98 03-004）
  const inPlace = path.dirname(found.file) === dir;
  if (inPlace && peekSession(found.file).cwd === cwd) return { ok: true, same: true, cwd };
  // 搬移或改写 cwd 前关闭常驻 ACP 进程，并撤销 Peer 联动句柄（避免后台按旧路径续写或对端保留已移出会话控制权）
  poolPort().closeSession(sid);
  revokePeerConversationBySessionId(sid, "moved");
  fs.mkdirSync(dir, { recursive: true });
  const dirty = checkSession(sid, found.file);   // 改写 cwd 前先核对，搬完重新封签：网关自己改的不算外部改动，原本不干净的也不洗白
  const dst = path.join(dir, sid + ".jsonl");
  const tmp = (inPlace ? found.file : dst) + ".mv-" + process.pid + "-" + crypto.randomBytes(4).toString("hex");
  const st = fs.statSync(found.file);
  // 按行流式改写（gw/bigfile.mjs）：1 GB 以上的会话整份读成字符串会超过 V8 单串上限
  // 先写同目录独占临时名并 fsync，写不下时删半成品，绝不把截断文件暴露为最终 .jsonl（Law 4）
  try {
    rewriteLines(found.file, tmp, (l) => {
      if (!l.includes('"cwd"')) return l;
      try { const ev = JSON.parse(l); if (ev.cwd) ev.cwd = cwd; return JSON.stringify(ev); } catch { return l; }
    });
  } catch (e) { fs.rmSync(tmp, { force: true }); throw e; }
  try { fs.utimesSync(tmp, st.atime, st.mtime); } catch (e) { log(`[projects] 保留移动会话时间戳失败：${e?.message || e}`); }
  if (inPlace) {
    fs.renameSync(tmp, found.file);
    resealAfterEdit(sid, found.file, dirty);
    PEEK_CACHE.delete(found.file);
    log(`📁 会话 ${sid.slice(0, 8)} → ${p ? "项目 " + p.name : "工作区"}（同一目录，改写 cwd）`);
    return { ok: true, cwd };
  }
  try {
    fs.renameSync(tmp, dst);
  } catch (e) {
    fs.rmSync(tmp, { force: true });
    throw e;
  }
  // 同名目录（子代理记录、超长工具结果）搬不过去就整个不搬：删掉刚写的新记录、原会话原样留着，报错（#98 03-003）。
  // 以前吞掉这个错接着删原记录，附件留在旧目录，新位置的会话读不到子代理过程
  const side = path.join(path.dirname(found.file), sid), sideDst = path.join(dir, sid);
  const sideMoved = isDir(side);
  if (sideMoved) {
    try { fs.renameSync(side, sideDst); }
    catch (e) { fs.rmSync(dst, { force: true }); throw new Error(tz("会话附带的文件没搬过去，会话留在原处：{err}", { err: e.code || e.message })); }
  }
  // 原记录删不掉（只读、EBUSY…）：两边各一份，列表里同一个会话出现两次。整个退回去：附件搬回、新记录删掉，报错（0.6.9 审计 200-8-06）
  try { fs.rmSync(found.file, { force: true }); }
  catch (e) {
    if (sideMoved) try { fs.renameSync(sideDst, side); } catch (e2) { log(`⚠️ 会话 ${sid.slice(0, 8)} 的附件没能搬回：${e2.code || e2.message}`); }
    fs.rmSync(dst, { force: true });
    throw new Error(tz("原来的会话记录删不掉，会话留在原处：{err}", { err: e.code || e.message }));
  }
  resealAfterEdit(sid, dst, dirty);
  PEEK_CACHE.delete(found.file);
  log(`📁 会话 ${sid.slice(0, 8)} → ${p ? "项目 " + p.name : "工作区"}`);
  return { ok: true, cwd };
}

// ── 路由：/api/projects ──
const CLONING_DIRS = new Set();
const DELETING_PROJS = new Set();
function freeDir(name) {
  let base = path.join(CFG.workspace, slugName(name)), n = 2;
  while (fs.existsSync(base) || CLONING_DIRS.has(base)) base = path.join(CFG.workspace, slugName(name) + "-" + n++);
  return base;
}

export async function routeProjects(req, res, u, p) {
  if (!p.startsWith("/api/projects") && !/^\/api\/sessions\/[^/]+\/move$/.test(p)) return NEXT;
  ensureMigrated();   // F-G4-3 B1：列表直接返回存下的 provider，先迁再读

  const mv = p.match(/^\/api\/sessions\/([^/]+)\/move$/);
  if (mv && req.method === "POST") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    try {
      const sid = dec(mv[1]);
      const r = moveSession(sid, b.projectId || null);
      if (r.ok && !r.same) {
        try {
          const { publish } = await import("./bus.mjs");
          publish({ type: "sessions_changed", op: "move", ids: [sid], cwd: r.cwd });
        } catch (e) { log(`[projects] 广播会话移动事件失败：${e?.message || e}`); }
      }
      return sendJson(res, 200, r);
    } catch (e) {
      const st = Number.isInteger(e?.status) && e.status >= 400 && e.status < 600 ? e.status : 400;
      return sendJson(res, st, { error: e.message });
    }
  }

  if (p === "/api/projects" && req.method === "GET") {
    return sendJson(res, 200, { projects: listProjects(), colors: PROJ_COLORS, workspace: CFG.workspace });
  }

  // 新建弹窗预览实际会落到哪：重名时和下面建目录一样加 -2、-3（审查 E13）
  if (p === "/api/projects/where" && req.method === "GET") {
    return sendJson(res, 200, { path: freeDir(String(u.searchParams.get("name") || "").trim().slice(0, 60)) });
  }

  if (p === "/api/projects" && req.method === "POST") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const name = String(b.name || "").trim().slice(0, 60);
    if (!name) return sendJson(res, 400, { error: tz("项目名不能为空") });
    const instrPre = normalizeProjectInstructionText(b.instr);
    if (!instrPre.ok) return sendJson(res, instrPre.status || 413, { ok: false, error: instrPre.error, message: instrPre.message });
    let dir;
    if (b.mode === "dir") {
      dir = real(String(b.path || ""));
      if (!isDir(dir)) return sendJson(res, 400, { error: tz("目录不存在：{d}", { d: dir }) });
      // 应用私有目录（home、运行时；工作区除外）不能登记成项目：项目页会读写里面的 CLAUDE.md，会话也会在里面跑（11-03 审查 L-4，同文件面板的政策）
      // 装着私有目录的上级（应用数据目录、/data/data/<包名> 这类别名、home 的上级）也不行：按目录身份判（0.6.9 审计 P0-2）
      if (pathBlocked(dir) || holdsPrivate(dir, { workspace: false })) return sendJson(res, 403, { error: tz("这个目录在应用私有目录里，不能当项目") });
    } else {
      dir = freeDir(name);
      if (b.mode === "git") {
        const url = String(b.url || "").trim();
        if (!/^(https?:\/\/|git@|ssh:\/\/)/.test(url)) return sendJson(res, 400, { error: tz("仓库地址要以 https:// 或 git@ 开头") });
        CLONING_DIRS.add(dir);
        try { await gitClone(url, dir); } catch (e) { return sendJson(res, 400, { error: tz("克隆失败：{msg}", { msg: e.message }) }); }
        finally { CLONING_DIRS.delete(dir); }
      } else fs.mkdirSync(dir, { recursive: true });
    }
    if (PROJECTS.some((x) => real(x.path) === real(dir))) return sendJson(res, 409, { error: tz("这个目录已经是一个项目了") });
    const initInstr = createInitialProjectInstruction(dir, b.instr);
    if (initInstr && initInstr.ok === false) return sendJson(res, initInstr.status || 413, { ok: false, error: initInstr.error, message: initInstr.message });
    const proj = { id: newId(), name, path: real(dir), color: PROJ_COLORS[PROJECTS.length % PROJ_COLORS.length], model: "", effort: "", perm: "", created: Date.now() };
    PROJECTS.push(proj);
    if (!save()) { PROJECTS = PROJECTS.filter((x) => x !== proj); return sendJson(res, 500, SAVE_FAIL()); }
    log(`📁 新项目「${name}」 ${proj.path}`);
    // 选了已有目录、里面本来就有说明文件：填的指令没写进去，要说一声（0.6.9 审计 195-K.4）
    return sendJson(res, 200, { ok: true, project: proj, ...(initInstr.instrSkipped ? { instrSkipped: true } : {}) });
  }

  const m = p.match(/^\/api\/projects\/([^/]+)(\/[a-z]+)?$/);
  if (!m) return NEXT;
  const proj = projectById(dec(m[1]));
  if (!proj) return sendJson(res, 404, { error: tz("项目不存在") });
  const sub = m[2] || "";

  if (!sub && req.method === "GET") {
    const one = listProjects().find((x) => x.id === proj.id);
    const r = real(proj.path);
    const sessions = listSessions(5000).filter((s) => s.cwd && (real(s.cwd) === r || real(s.cwd).startsWith(r + "/")))
      .map((s) => ({ id: s.id, title: s.title, mtime: s.mtime, pinned: s.pinned }));
    return sendJson(res, 200, { project: one, sessions, files: topFiles(proj), mcp: projectMcp(proj),
      memory: memoryEntries(proj) });
  }
  if (!sub && req.method === "PATCH") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const before = { name: proj.name, color: proj.color, provider: proj.provider, model: proj.model, effort: proj.effort, perm: proj.perm };
    if (typeof b.name === "string" && b.name.trim()) proj.name = b.name.trim().slice(0, 60);
    if (typeof b.color === "string" && /^#[0-9a-f]{6}$/i.test(b.color)) proj.color = b.color;
    if (typeof b.provider === "string") {
      const pv = b.provider.trim().slice(0, 80);
      if (pv && pv !== "follow" && !isSelectableProvider(pv)) {
        Object.assign(proj, before);
        return sendJson(res, 400, {
          error: engineProfile(getEngineName()).isCodex
            ? tz("该接口在当前模式下不可用，请重新选择接口")
            : tz("该接口在纯 Antigravity 模式下不可用，请重新选择接口"),
        });
      }
      proj.provider = pv;
    }
    if (typeof b.model === "string") proj.model = b.model.trim().slice(0, 200);
    for (const k of ["effort", "perm"]) if (typeof b[k] === "string") proj[k] = b[k].trim().slice(0, 80);
    if (!save()) { Object.assign(proj, before); return sendJson(res, 500, SAVE_FAIL()); }
    return sendJson(res, 200, { ok: true, project: proj });
  }
  if (!sub && req.method === "DELETE") {
    if (DELETING_PROJS.has(proj.id)) return sendJson(res, 409, { error: "busy" });
    DELETING_PROJS.add(proj.id);
    try {
      const withDir = u.searchParams.get("withDir") === "1";
      if (withDir) {
        const r = real(proj.path);
        // 先判断能不能删，再动会话（原来先把会话收进回收站、后面才拦）。拦这些（审查 10-29 低6）：
        // 工作区 / home 本身及其上级、App 私有目录里工作区以外的地方（令牌、工具包、网关本体）、存储根和它下面一级（Download、DCIM…）、太浅的路径
        // 私有目录按目录身份判（gw/pathguard.mjs）：以前按字符串拼保护表，还拼错了（拼成 /data/data/files），
        // 应用数据根和它的别名都没进表，能递归删掉 shared_prefs 甚至整个 home（0.6.9 审计 P0-2）
        if (isProtectedRoot(r))
          return sendJson(res, 400, { error: tz("这个目录不能删") });
        const inDir = (s) => s.cwd && (real(s.cwd) === r || real(s.cwd).startsWith(r + "/"));
        // 有会话正在这个目录里跑：先别删（检查全部运行中轮次 + 全部项目会话，避免 >5000 条会话漏检）
        const activeInDir = [...RUNS.values()].some((run) => run && !run.ended && (run.req?.projectId === proj.id || (run.cwd && (real(run.cwd) === r || real(run.cwd).startsWith(r + "/")))));
        if (activeInDir || listSessions(1e6).some((s) => inDir(s) && (runOfSession(s.id) || poolPort().hasIdleBurst(s.id) || SESSION_MUTATING.has(s.id) || isHistoryTxLocked(s.id)))) {
          return sendJson(res, 409, { error: "busy", message: tz("这个项目里有会话正在生成，等它结束再删。") });
        }
        // 删目录前先把对话收进回收站（可恢复）。有一条没收进去就不删目录：以前吞掉错误照删（0.6.9 审计 195 第二批 R2/R5）。
        // 会话不只看最近 5000 条（更早的也在这个目录里）
        const failed = [];
        for (const s of listSessions(1e6)) if (inDir(s)) {
          try {
            const tr = trashSession(s.id);
            if (!tr.ok) failed.push(`${s.id.slice(0, 8)}: ${tr.message || tr.error}`);
          } catch (e) { failed.push(`${s.id.slice(0, 8)}: ${e.message}`); }
        }
        if (failed.length) return sendJson(res, 500, { error: "trash_failed", message: tz("有 {n} 个对话没能移进回收站，目录没删：{why}", { n: failed.length, why: failed.slice(0, 3).join("；") }) });
        try { await fs.promises.rm(r, { recursive: true, force: true }); } catch (e) { return sendJson(res, 500, { error: e.message }); }
      }
      const beforeList = PROJECTS;
      PROJECTS = PROJECTS.filter((x) => x.id !== proj.id);
      if (!save()) { PROJECTS = beforeList; return sendJson(res, 500, SAVE_FAIL()); }
      log(`📁 删除项目「${proj.name}」${withDir ? "（连目录）" : ""}`);
      return sendJson(res, 200, { ok: true });
    } finally { DELETING_PROJS.delete(proj.id); }
  }
  // [37] 多目标项目说明：AGY 主目标 GEMINI.md + 共享 AGENTS.md + 只读旧 CLAUDE.md；Codex 主目标 AGENTS.md + 只读 override；支持 targetId 白名单与 expectedRevision 409
  if (sub === "/instr") {
    if (req.method === "GET") {
      const r = readProjectInstruction(proj, { targetId: u.searchParams.get("target") || "", readMemoryFile });
      return sendJson(res, r.status, r.body);
    }
    if (req.method === "PUT") {
      const b = await readJsonObj(req, res);
      if (!b) return;
      const r = writeProjectInstruction(proj, b);
      return sendJson(res, r.status, r.body);
    }
  }
  // 项目记忆：严格纯只读查看，不走通用文件浏览器、不放宽 pathBlocked 私有目录防线
  if (sub === "/memory") {
    if (req.method !== "GET") {
      res.setHeader("Allow", "GET");
      return sendJson(res, 405, { error: "method_not_allowed", message: tz("记忆只读，不能在这里修改") });
    }
    const fileParam = u.searchParams.get("file");
    if (fileParam === null) return sendJson(res, 200, { files: memoryEntries(proj) });
    const r = readMemoryFile(proj, fileParam);
    return sendJson(res, r.status, r.body);
  }
  return NEXT;
}
