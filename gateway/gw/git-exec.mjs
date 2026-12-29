// ─────────────────────────────────────────────────────────────────────
//  git-exec.mjs —— Git 子进程安全执行、配置中和、仓库风险门禁与路径辅助（L2 层）
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import crypto from "node:crypto";
import path from "node:path";
import { execFile, spawn } from "node:child_process";
import { CFG, log, tz } from "./config.mjs";
import { holdsPrivate, isPrivate } from "./pathguard.mjs";
import { termEnv } from "./terminal.mjs";

export const GIT_MAX = 768 * 1024;
export const GIT_TRUST_MAX = 200;
export const GIT_STATUS_MAX_BYTES = 16 << 20;

export const EMPTY_TREE = "4b825dc642cb6eb9a060e54bf8d69288fbee4904";
export const EMPTY_TREE_256 = "6ef19b41225c5369f1c104d45d8d85efa9b057b53b14b4b9b939dd74decc5321";
const GIT_RO = new Set(["status", "diff", "show", "log", "for-each-ref", "rev-parse", "remote", "branch", "check-ref-format"]);
const GIT_PRE = ["-c", "safe.directory=*", "-c", "core.quotePath=false", "-c", "color.ui=false", "-c", "core.fsmonitor=false", "-c", "protocol.ext.allow=never"];
const RISKY_KEY = /^(filter\..+\.(clean|smudge|process)|core\.(sshcommand|gitproxy|askpass|hookspath|alternaterefscommand)|credential\.(.+\.)?helper|gpg\.(.+\.)?program|gpg\.ssh\.defaultkeycommand|(?:commit|tag)\.gpgsign|merge\..+\.driver|diff\.external|diff\..+\.(command|textconv)|extensions\.partialclone|remote\..+\.(uploadpack|receivepack|promisor)|uploadpack\.packobjectshook|protocol\.(.+\.)?allow|include\.path|includeif\..+\.path)$/;
const LFS_OK = new Set(["git-lfs clean -- %f", "git-lfs smudge -- %f", "git-lfs filter-process"]);
const PEER_GIT_STRIP_ENV_RE = /^(?:(?:HTTP|HTTPS|ALL|NO)_PROXY|.*_PROXY|(?:CCAPP|HACHINEO)_PEER_.*|CCAPP_(?:GW_TOKEN|TOKEN_FILE|KEY_FILE|PRIV_SESS)|OPENAI_API_KEY|ANTHROPIC_API_KEY|GEMINI_API_KEY|CODEX_RELAY_KEY|.*(?:SECRET|TOKEN|API_KEY|PASSWORD|PASSWD|CREDENTIAL).*)$/i;

function gitArgs(args, tree = EMPTY_TREE) {
  if (!GIT_RO.has(args[0])) return [...GIT_PRE, ...args];
  const extra = args[0] === "diff" || args[0] === "show" || args[0] === "log" ? ["--no-ext-diff", "--no-textconv"] : [];
  if ((args[0] === "status" || args[0] === "diff") && !args.includes("--no-index")) extra.push("--ignore-submodules=all");
  return [...GIT_PRE, "-c", "log.showSignature=false", "-c", "protocol.allow=never", "-c", "credential.helper=", "-c", "core.sshCommand=false", `--attr-source=${tree}`, args[0], ...extra, ...args.slice(1)];
}

export function buildSafeGitSubprocessEnv(extra = {}) {
  const env = { ...termEnv(), ...extra };
  for (const k of Object.keys(env)) if (PEER_GIT_STRIP_ENV_RE.test(k)) delete env[k];
  return { ...env, GIT_TERMINAL_PROMPT: "0", GIT_ASKPASS: "", GIT_CONFIG_NOSYSTEM: "1", GIT_NO_LAZY_FETCH: "1", GIT_ALLOW_PROTOCOL: "https:ssh", LC_ALL: "C.UTF-8" };
}

function gitConfigList(cwd, { safeEnv = false, signal = null } = {}) {
  if (signal?.aborted) return Promise.resolve({ ok: false, list: [], odd: 0, aborted: true });
  return new Promise((resolve) => {
    const env = safeEnv ? buildSafeGitSubprocessEnv() : { ...termEnv(), GIT_TERMINAL_PROMPT: "0", LC_ALL: "C.UTF-8" };
    execFile("git", ["-c", "safe.directory=*", "config", "--list", "--null", "--show-scope"], { cwd, env, timeout: 10000, maxBuffer: 4 << 20, encoding: "utf8", ...(signal ? { signal } : {}) },
      (err, out) => {
        const a = String(out || "").split("\0"), list = [];
        let odd = 0;
        for (let i = 0; i + 1 < a.length; i += 2) {
          const kv = a[i + 1], nl = kv.indexOf("\n");
          const raw = nl < 0 ? kv : kv.slice(0, nl), value = nl < 0 ? "" : kv.slice(nl + 1);
          if (/[\x00-\x1f\x7f"\\]/.test(raw) || value.includes("\n")) odd++;
          list.push({ scope: a[i], raw, key: raw.toLowerCase(), value });
        }
        const ok = !err || (err.code === 1 && !String(out || "").length);
        resolve({ ok, list, odd, aborted: Boolean(signal?.aborted) });
      });
  });
}

async function gitNeutral(cwd, opts = {}) {
  const names = new Set(), c = await gitConfigList(cwd, opts);
  if (!c.ok || c.odd || opts.signal?.aborted) return null;
  let fmt = "sha1";
  for (const e of c.list) {
    if (e.key === "extensions.objectformat" && (e.scope === "local" || e.scope === "worktree")) fmt = e.value.trim().toLowerCase();
    const m = e.raw.match(/^filter\.(.+)\.(clean|smudge|process|required)$/i); if (m) names.add(m[1]);
  }
  const tree = fmt === "sha256" ? EMPTY_TREE_256 : fmt === "sha1" ? EMPTY_TREE : null;
  if (!tree) return null;
  const env = {}; let n = 0;
  for (const nm of names) for (const [k, v] of [["clean", ""], ["smudge", ""], ["process", ""], ["required", "false"]]) {
    env["GIT_CONFIG_KEY_" + n] = `filter.${nm}.${k}`; env["GIT_CONFIG_VALUE_" + n] = v; n++;
  }
  if (n) env.GIT_CONFIG_COUNT = String(n);
  return { env, tree };
}

async function gitRisks(root, opts = {}) {
  const risks = [], fp = [], c = await gitConfigList(root, opts);
  if (opts.signal?.aborted) return { risks: ["aborted"], fp: "aborted", aborted: true };
  if (!c.ok) { risks.push("git config: ?"); fp.push("config:?"); }
  if (c.odd) { risks.push(`git config: ${c.odd} odd entries`); fp.push(`config-odd:${c.odd}`); }
  for (const e of c.list) {
    if (e.scope !== "local" && e.scope !== "worktree") continue;
    if (!RISKY_KEY.test(e.key) || LFS_OK.has(e.value.trim())) continue;
    if (/^protocol\./.test(e.key) && /^(never|user)$/i.test(e.value.trim())) continue;
    const shown = e.value.length > 200
      ? `${JSON.stringify(e.value.slice(0, 200)).slice(1, -1)}…（共 ${e.value.length} 字符，sha256 ${crypto.createHash("sha256").update(e.value).digest("hex").slice(0, 12)}）`
      : JSON.stringify(e.value).slice(1, -1);
    risks.push(`${JSON.stringify(e.raw).slice(1, -1)} = ${shown}`);
    fp.push(`cfg\0${e.key}\0${e.value}`);
  }
  const gd = await git(root, ["rev-parse", "--absolute-git-dir"], opts);
  if (opts.signal?.aborted) return { risks: ["aborted"], fp: "aborted", aborted: true };
  if (!gd.code) {
    let real = gd.out.trim();
    try { real = fs.realpathSync(real); } catch { /* gitdir 路径无法 realpath 时保留原始绝对路径入指纹 */ }
    if (real) fp.push(`gitdir\0${real}`);
  }
  const hp = await git(root, ["rev-parse", "--git-path", "hooks"], opts);
  if (opts.signal?.aborted) return { risks: ["aborted"], fp: "aborted", aborted: true };
  if (!hp.code) {
    const rel = hp.out.trim();
    if (!rel || rel === "." || rel === "./") {
      fp.push("hooks\0invalid");
      risks.push("hook: core.hooksPath 指向仓库根");
    } else {
      const dir = path.resolve(root, rel);
      let names = [];
      try {
        names = fs.readdirSync(dir).filter((n) => !n.endsWith(".sample") && (() => {
          try { return fs.statSync(path.join(dir, n)).isFile(); } catch { return false; }
        })());
      } catch (e) {
        if (e?.code !== "ENOENT") log(`[git] 读取 hooks 目录失败：${e?.message || e}`);
      }
      for (const n of names) {
        let h = "";
        try {
          const p = path.join(dir, n), st = fs.statSync(p);
          h = st.size > (1 << 20)
            ? `big:${st.size}:${st.mtimeMs}:${(st.mode & 0o777).toString(8)}`
            : crypto.createHash("sha256").update(fs.readFileSync(p)).digest("hex") + ":" + (st.mode & 0o777).toString(8);
        } catch (e) { h = "unreadable:" + (e.code || e.message); }
        fp.push(`hook\0${n}\0${h}`);
      }
      for (const n of names.slice(0, 20)) risks.push(`hook: ${n}`);
      if (names.length > 20) risks.push(`hook: …（共 ${names.length} 个钩子）`);
    }
  }
  return { risks, fp: fp.join("\n") };
}

const GIT_TRUST = new Map();
export function recordGitTrust(root, fp) {
  GIT_TRUST.set(root, fp);
  if (GIT_TRUST.size > GIT_TRUST_MAX) GIT_TRUST.delete(GIT_TRUST.keys().next().value);
  return GIT_TRUST.size;
}
export const _gitTrustForTest = GIT_TRUST;

export async function gitGate(root, body, opts = {}) {
  const { risks, fp: src, aborted } = await gitRisks(root, opts);
  if (aborted || opts.signal?.aborted) return { error: "aborted" };
  if (!risks.length) return null;
  const fp = crypto.createHash("sha256").update(root + "\0" + src).digest("hex").slice(0, 24);
  if (GIT_TRUST.get(root) === fp) return null;
  if (body && body.trust === fp) {
    recordGitTrust(root, fp);
    log(`[git] 用户确认信任仓库配置 @ ${root}`);
    return null;
  }
  return { error: "untrusted", fp, risks, message: tz("这个仓库自己的配置会在这一步执行命令。只有信得过这个仓库时才继续。") };
}

export async function git(cwd, args, opts = {}) {
  if (opts.signal?.aborted) return { code: 1, out: "", err: "aborted" };
  const ro = GIT_RO.has(args[0]) ? await gitNeutral(cwd, opts) : { env: {}, tree: EMPTY_TREE };
  if (opts.signal?.aborted) return { code: 1, out: "", err: "aborted" };
  if (!ro) return { code: 1, out: "", err: tz("这个仓库的配置读不懂（名字里有换行、引号之类），为安全起见没有执行。") };
  return gitRun(cwd, args, opts, ro.env, ro.tree);
}

function gitRun(cwd, args, { input, timeout = 30000, max = GIT_MAX, safeEnv = false, signal = null } = {}, extraEnv = {}, tree = EMPTY_TREE) {
  if (signal?.aborted) return Promise.resolve({ code: 1, out: "", err: "aborted" });
  return new Promise((resolve) => {
    const out = [], errs = [];
    let timedOut = false, aborted = false, spawnErr = null, over = false, outLen = 0, errLen = 0;
    const env = safeEnv ? buildSafeGitSubprocessEnv({ GIT_OPTIONAL_LOCKS: "0", GIT_LITERAL_PATHSPECS: "1", ...extraEnv })
      : { ...termEnv(), GIT_TERMINAL_PROMPT: "0", GIT_ASKPASS: "", GIT_NO_LAZY_FETCH: "1", GIT_OPTIONAL_LOCKS: "0", GIT_LITERAL_PATHSPECS: "1", LC_ALL: "C.UTF-8", ...extraEnv };
    const c = spawn("git", gitArgs(args, tree), { cwd, env, detached: true, stdio: ["pipe", "pipe", "pipe"] });
    const killGroup = () => { try { process.kill(-c.pid, "SIGKILL"); } catch { try { c.kill("SIGKILL"); } catch { /* 进程已退出 */ } } };
    const onAbort = () => { aborted = true; killGroup(); };
    if (signal) { if (signal.aborted) onAbort(); else signal.addEventListener("abort", onAbort, { once: true }); }
    const timer = setTimeout(() => { timedOut = true; killGroup(); }, timeout);
    c.stdout.on("data", (d) => { outLen += d.length; if (outLen > max * 2) { over = true; killGroup(); } else out.push(d); });
    c.stderr.on("data", (d) => { errLen += d.length; if (errLen <= max * 2) errs.push(d); });
    c.on("error", (e) => { spawnErr = e; });
    c.on("close", (code) => {
      clearTimeout(timer); if (signal) signal.removeEventListener("abort", onAbort);
      const err = aborted ? "aborted" : timedOut ? tz("git 超时（{s} 秒），已结束它和它启动的钩子", { s: Math.round(timeout / 1000) })
        : spawnErr ? (spawnErr.code === "ENOENT" ? "找不到 git" : spawnErr.message) : over ? "输出太长" : Buffer.concat(errs).toString("utf8");
      resolve({ code: aborted || timedOut || spawnErr || over ? (code || 1) : (code ?? 1), out: Buffer.concat(out).toString("utf8"), err: String(err || "").trim(), over });
    });
    c.stdin.on("error", () => {}); c.stdin.end(input != null ? input : undefined);
  });
}

export function gitPrivate(d) {
  return isPrivate(d) || holdsPrivate(d, { workspace: false });
}

export async function checkGitTrustReadOnly(root, { signal = null } = {}) {
  if (signal?.aborted) return { trusted: false, error: "git_fetch_aborted" };
  if (gitPrivate(root)) return { trusted: false, error: "project_blocked" };
  let realRoot = "", realTop = "";
  try { realRoot = fs.realpathSync(root); } catch { /* 无效项目根 fail-closed */ return { trusted: false, error: "project_not_found" }; }
  const top = await git(realRoot, ["rev-parse", "--show-toplevel"], { safeEnv: true, signal });
  if (signal?.aborted) return { trusted: false, error: "git_fetch_aborted" };
  if (top.code) return { trusted: false, error: "peer_git_not_repo" };
  try { realTop = fs.realpathSync(top.out.trim()); } catch { /* 仓库根不可解析 fail-closed */ return { trusted: false, error: "peer_git_root_mismatch" }; }
  if (realTop !== realRoot) return { trusted: false, error: "peer_git_root_mismatch" };
  const g = await gitGate(realRoot, null, { safeEnv: true, signal });
  return (signal?.aborted || g?.error === "aborted") ? { trusted: false, error: "git_fetch_aborted" } : (g ? { trusted: false, error: "peer_git_untrusted" } : { trusted: true, gitRoot: realTop });
}

export async function runHardenedGitFetch(root, { timeout = 20000, signal = null } = {}) {
  if (signal?.aborted || gitPrivate(root)) return { ok: false, error: signal?.aborted ? "git_fetch_aborted" : "project_blocked" };
  const r = await gitNet(root, ["fetch", "--no-tags", "origin"], { timeout, signal, safeEnv: true });
  return r.code ? { ok: false, error: signal?.aborted ? "git_fetch_aborted" : "git_fetch_failed" } : { ok: true };
}

export async function gitNet(root, args, { timeout = 180000, signal = null, safeEnv = false } = {}) {
  if (signal?.aborted) return { code: 1, out: "", err: "aborted" };
  const sc = await git(root, ["config", "core.sshCommand"], { safeEnv, signal });
  if (signal?.aborted) return { code: 1, out: "", err: "aborted" };
  const sshEnv = sc.out.trim() ? {} : { GIT_SSH_COMMAND: "ssh -o BatchMode=yes -o StrictHostKeyChecking=accept-new -o ConnectTimeout=20" };
  const baseEnv = safeEnv ? buildSafeGitSubprocessEnv(sshEnv) : { ...termEnv(), GIT_TERMINAL_PROMPT: "0", LC_ALL: "C.UTF-8", ...sshEnv };
  if (signal?.aborted) return { code: 1, out: "", err: "aborted" };
  return new Promise((resolve) => {
    const max = 4 << 20, out = [], errs = [];
    let timedOut = false, aborted = false, spawnErr = null, over = false, outLen = 0, errLen = 0;
    const child = spawn("git", [...GIT_PRE, ...args], { cwd: root, env: baseEnv, detached: true, stdio: ["ignore", "pipe", "pipe"] });
    const killGroup = () => { try { process.kill(-child.pid, "SIGKILL"); } catch { try { child.kill("SIGKILL"); } catch { /* 进程已退出 */ } } };
    const onAbort = () => { aborted = true; killGroup(); };
    if (signal) { if (signal.aborted) onAbort(); else signal.addEventListener("abort", onAbort, { once: true }); }
    const timer = setTimeout(() => { timedOut = true; killGroup(); }, timeout);
    child.stdout.on("data", (d) => { outLen += d.length; if (outLen > max) { over = true; killGroup(); } else out.push(d); });
    child.stderr.on("data", (d) => { errLen += d.length; if (errLen <= max) errs.push(d); });
    child.on("error", (e) => { spawnErr = e; });
    child.on("close", (code) => {
      clearTimeout(timer); if (signal) signal.removeEventListener("abort", onAbort);
      const err = Buffer.concat(errs).toString("utf8") || (aborted ? "aborted" : timedOut ? "timeout" : spawnErr ? spawnErr.message : over ? "output too large" : "");
      resolve({ code: aborted || timedOut || spawnErr || over ? (code || 1) : (code ?? 1), out: Buffer.concat(out).toString("utf8"), err: String(err).trim() });
    });
  });
}

export function gitNetHuman(err) {
  const e = String(err || "");
  if (/timeout/i.test(e) && e.length < 20) return tz("三分钟没连上，网络可能不通。");
  if (/could not read Username|Authentication failed|terminal prompts disabled|Invalid username or password|403/i.test(e))
    return tz("远端要登录。GitHub 的仓库：到「扩展 → GitHub」登录一次（会顺便配好 git 的 https 推送）；别的网站请在终端里配好凭据。");
  if (/Permission denied \(publickey\)|Host key verification failed/i.test(e))
    return tz("SSH 钥匙不被接受。把本机公钥加到远端账户，或者把远端地址换成 https 再用 GitHub 登录。");
  if (/Could not resolve host|Network is unreachable|Connection timed out|Connection refused|unable to access/i.test(e))
    return tz("连不上远端，检查一下网络或代理。");
  if (/\[rejected\]|non-fast-forward|fetch first/i.test(e)) return tz("远端有你本地没有的新提交，先「拉取」再推送。");
  if (/Not possible to fast-forward|diverging|have diverged/i.test(e))
    return tz("本地和远端各有新提交（分叉了），没法直接快进。可以让 Claude 帮你合并或变基。");
  if (/would be overwritten|Please commit your changes or stash them/i.test(e)) return tz("有没提交的改动会被覆盖。先提交或撤销那些文件再试。");
  if (/No configured push destination|does not appear to be a git repository|No such remote/i.test(e)) return tz("这个仓库还没有设置远端（remote）。");
  if (/no tracking information/i.test(e)) return tz("当前分支没有对应的远端分支，先推送一次建立关联。");
  return "";
}

export async function gitRepo(p) {
  let dir = String(p || CFG.workspace).trim();
  if (!path.isAbsolute(dir)) dir = path.join(CFG.workspace, dir);
  try { dir = fs.realpathSync(dir); } catch { return { error: tz("路径不存在") }; }
  try { if (!fs.statSync(dir).isDirectory()) dir = path.dirname(dir); } catch { /* 已通过 realpathSync 校验，stat 异常时交由 git 判定 */ }
  const r = await git(dir, ["rev-parse", "--show-toplevel"]);
  if (r.code) return { error: /not a git repository/i.test(r.err) ? "not_repo" : r.err, notRepo: /not a git repository/i.test(r.err), dir };
  const root = r.out.trim();
  if (gitPrivate(root)) return { error: "forbidden", status: 403 };
  return { root, dir };
}

export function gitRel(root, f) {
  let a = path.isAbsolute(f) ? f : path.join(root, f);
  try { a = path.join(fs.realpathSync(path.dirname(a)), path.basename(a)); } catch { /* 尚未落盘路径的父目录不存在时保留逻辑路径 */ }
  const r = path.relative(root, a);
  return r === ".." || r.startsWith(".." + path.sep) || path.isAbsolute(r) ? null : r;
}
