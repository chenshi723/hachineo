import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawn } from "node:child_process";
import { StringDecoder } from "node:string_decoder";
import { CFG, HERE, PATHS, PREFIX, log, tz } from "./config.mjs";
import { ensureShell, killTree, termKeyFile, toolEnv } from "./claude.mjs";
import { NEXT, readBody, readJsonObj, sendJson } from "./http.mjs";
import { authPort, getEngineName, housekeepPort, isEnginePortsBound, proxyPort } from "./engine-port.mjs";

// ── 应用内终端 ────────────────────────────────────────────────────────
// node 没有 pty：cccodroid 自带原生小程序 ptyhost（APK 原生库目录里的 libccptyhost.so，经 CCAPP_PTYHOST 交来；源码 android/native/ptyhost.c）；
// 开发端没有 lib/，退回到同一协议的 python3 pty 版。协议：
//   ptyhost <rows> <cols> <程序> [参数…]；stdin→pty，pty→stdout，fd 3 一行 "rows cols" 改窗口大小。
// 输出留一段环形缓冲：界面重开 / 断线重连时先回放，再接着推实时输出（SSE）。
const TERM_MAX = 8;
const TERM_RING = 256 * 1024;
export const TERMS = new Map();
let termSeq = 0;
const nextTermSeq = () => ++termSeq;
const PY_PTY = `import os,sys,pty,select,signal,struct,fcntl,termios,errno,time
r,c=int(sys.argv[1]),int(sys.argv[2])
try: os.fstat(3); ctl=3
except OSError: ctl=-1
pid,m=pty.fork()
if pid==0:
  if ctl>=0: os.close(ctl)
  try: os.execvp(sys.argv[3],sys.argv[3:])
  except Exception as e: sys.stderr.write("exec: %s\\r\\n"%e); os._exit(127)
def size(a,b):
  fcntl.ioctl(m,termios.TIOCSWINSZ,struct.pack("HHHH",a or 24,b or 80,0,0))
  try: os.killpg(pid,signal.SIGWINCH)
  except OSError: pass
size(r,c)
fds=[m,0]+([ctl] if ctl>=0 else []); line=b""
while True:
  try: rd,_,_=select.select(fds,[],[])
  except InterruptedError: continue
  if m in rd:
    try: d=os.read(m,16384)
    except OSError: d=b""
    if not d: break
    os.write(1,d)
  if 0 in rd:
    d=os.read(0,16384)
    if d: os.write(m,d)
    else:
      for s in (signal.SIGHUP,signal.SIGKILL):
        try: os.killpg(pid,s)
        except OSError: pass
        time.sleep(0.5)
      sys.exit(129)
  if ctl in rd:
    d=os.read(ctl,4096)
    if not d: fds.remove(ctl); continue
    line+=d
    while b"\\n" in line:
      l,line=line.split(b"\\n",1)
      try: a,b=map(int,l.split()); size(a,b)
      except ValueError: pass
_,st=os.waitpid(pid,0)
sys.exit(os.waitstatus_to_exitcode(st) if hasattr(os,"waitstatus_to_exitcode") else 0)
`;

function ptyCommand() {
  const own = process.env.CCAPP_PTYHOST || path.join(HERE, "lib", "ptyhost");
  if (fs.existsSync(own)) return [own];
  const py = [PREFIX && path.join(PREFIX, "bin", "python3"), path.join(CFG.runtime, "..", "devbin", "python3")]
    .find((p) => p && fs.existsSync(p));
  return py ? [py, "-c", PY_PTY] : null;
}

// ── 应用内终端：新开 / 读写 / 关闭 ──────────────────────────────────
export function termEnv() {
  const env = toolEnv();
  delete env.CCAPP_NODUMP;
  for (const k of ["CI", "NO_COLOR", "CLAUDE_CODE_SHELL", "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "CLAUDECODE", "CLAUDE_CODE_ENTRYPOINT", "CCAPP_RUN"]) delete env[k];   // 终端里用户自己起的东西不算运行任务，网关重启时别当孤儿清
  env.TERM = "xterm-256color";
  env.COLORTERM = "truecolor";
  // C.UTF-8 是 glibc 内建的（开发端的 bash 是 glibc 版，没带 locale 数据）；不设的话 readline 把中文显示成 \344\270…
  if (!/utf-?8/i.test(env.LC_ALL || env.LANG || "")) env.LANG = "C.UTF-8";
  // …而它在哪儿找 locale 是编译期写死的：开发端的 locale 数据在工具链的 glibc 目录里，得用 LOCPATH 指过去
  const loc = path.join(PATHS.toolchain, "dshtc", "prefix", "glibc", "lib", "locale");
  if (!PREFIX && !env.LOCPATH && fs.existsSync(loc)) env.LOCPATH = loc;
  env.CCAPP_TERMINAL = "1";
  // AGY 模式下终端即便绕过包装脚本直接调真实 agy 二进制，也保持禁用内置后台原地自更新（必须为精确字符串 "true"）；Codex 模式彻底清除 AGY 专属变量
  if (getEngineName() === "codex") { delete env.AGY_CLI_DISABLE_AUTO_UPDATE; delete env.CCAPP_AGY; }
  else env.AGY_CLI_DISABLE_AUTO_UPDATE = "true";
  // 终端里直接敲 claude 也用应用配的这家：claudeEnv 不带密钥（防 env 泄漏），这里只给钥匙文件的路径，见 termKeyFile
  const kf = termKeyFile();
  if (kf) env.CCAPP_KEY_FILE = kf; else delete env.CCAPP_KEY_FILE;
  // 经加载器：claudeEnv 摘掉了 LD_PRELOAD（给 glibc 用的），终端这边全是 bionic，得挂回 termux-exec，ptyhost 才拉得起 shell
  if (process.env.CCAPP_BIONIC_PRELOAD) env.LD_PRELOAD = process.env.CCAPP_BIONIC_PRELOAD;
  return env;
}

function termInfo(t) {
  return { id: t.id, title: t.title, cols: t.cols, rows: t.rows, created: t.created, alive: t.alive, code: t.code };
}

/** 从项目页「在终端打开」带来的目录：不是目录就退到工作区（工作区也不可用再退 home）。
 *  返回 note = 用户带来的那个不可用的目录，开好后在终端里说一声（FIND-045：以前静默换目录，用户以为就在那个项目里） */
export function resolveTermCwd(want) {
  let note = "";
  let cwd = typeof want === "string" && want ? want : CFG.workspace;
  try { if (!fs.statSync(cwd).isDirectory()) { if (cwd !== CFG.workspace) note = cwd; cwd = CFG.workspace; } }
  catch { if (cwd !== CFG.workspace) note = cwd; cwd = CFG.workspace; }
  try { if (!fs.statSync(cwd).isDirectory()) cwd = CFG.home; } catch { cwd = CFG.home; }
  return { cwd, note };
}

/** 终端进程退出的代码：被信号结束时按 128+信号号报（以前不管什么信号都报 128，看不出是 TERM 还是 KILL，FIND-045） */
const exitCodeOf = (code, sig) => code ?? (sig ? 128 + (os.constants.signals[sig] || 0) : null);

/**
 * 手动登录终端要敲的命令 + 给用户的提示（D-02）。
 * agy 没有区分个人/企业的登录子命令，选哪种账号由用户在 agy 登录界面里点：
 * 个人选「Google OAuth」，企业选「Use a Google Cloud project」→「Continue with Google Cloud」
 * （见 Antigravity 官方认证文档）。所以这里不能靠换命令区分，只能把 method 原样传进来、
 * 再把该点的入口写进提示——以前前端把 enterprise 压成 true、网关又一律敲 `SSH_CONNECTION=1 agy`，
 * 企业登录就静默变成了“自己在界面里选”，用户按个人流程走完才发现登错了账号。
 * 没装 agy 时不敲任何命令：以前退化成另一个产品的登录命令。
 * 返回 { cmd: 要敲的命令（含 \r）或 null, hint: 打印到终端的提示 }。
 */
export function loginTermCommand(login, hasAgy, codex = undefined) {
  if (codex === undefined) return authPort().formatLoginCommand(login, hasAgy);
  if (codex) {
    if (!hasAgy) return { cmd: null, hint: tz("Codex CLI 未安装。请先到 设置 → 更新 安装，再回来登录。") };
    return {
      cmd: "codex login\r",
      hint: tz("在终端中运行 codex login 完成 ChatGPT / OpenAI 账户授权。"),
    };
  }
  const enterprise = login === "enterprise" || login === "console" || login === "business";
  if (!hasAgy) return { cmd: null, hint: tz("Antigravity CLI (agy) 未安装。请先到 设置 → 更新 安装，再回来登录。") };
  return {
    cmd: "SSH_CONNECTION=1 agy\r",
    hint: enterprise
      ? tz("企业账号登录：在 agy 登录界面选择「Use a Google Cloud project」→「Continue with Google Cloud」，用企业账号完成授权。")
      : tz("个人账号登录：在 agy 登录界面选择「Google OAuth」，用个人 Google 账号完成授权。"),
  };
}

/**
 * 组装终端子进程环境：
 * - Codex 引擎下自动拉起本地 CONNECT 隧道并注入带鉴权的 HTTPS_PROXY / ALL_PROXY / NO_PROXY，
 *   解决 Android 静态 musl codex 在终端内 DNS 无法解析的问题；
 * - login=true（OAuth 手动登录终端）时剥离 ANTHROPIC_* / OPENAI_* / CODEX_*（保留 CODEX_HOME）及密钥文件路径，
 *   防止残留 API Key 环境变量劫持 `codex login` / `agy` 登录流程。
 */
export async function buildTermSpawnEnv({ login = false, codex = undefined, baseEnv = null } = {}) {
  const env = baseEnv ? { ...baseEnv } : termEnv();
  if (codex !== false && (codex === undefined || isEnginePortsBound())) {
    await proxyPort().prepareTermSpawnEnv({ env, login: !!login });
  }
  if (login) {
    for (const k of Object.keys(env)) {
      if (/^ANTHROPIC_|^CCAPP_KEY_FILE$|^CCAPP_CODEX_KEY_FILE$/.test(k)) delete env[k];
      else if (/^(OPENAI_|CODEX_)/i.test(k) && k !== "CODEX_HOME") delete env[k];
    }
  }
  return env;
}

async function termNew({ cols, rows, login, cwd: want } = {}) {
  for (const [id, t] of TERMS) if (!t.alive) TERMS.delete(id);   // 已退出的不占名额
  // 满了先清掉已退出的（留着只是给用户看最后的输出）
  if (TERMS.size >= TERM_MAX) for (const [k, x] of TERMS) if (!x.alive && TERMS.size >= TERM_MAX) TERMS.delete(k);
  if (TERMS.size >= TERM_MAX) return { error: `too many terminals (${TERM_MAX})` };
  const pc = ptyCommand();
  if (!pc) return { error: "no pty helper (ptyhost / python3)" };
  cols = Math.max(20, Math.min(500, cols | 0 || 80));
  rows = Math.max(5, Math.min(300, rows | 0 || 24));
  const shell = ensureShell();
  // want：从项目页「在终端打开」带来的目录；不是目录就退到工作区（工作区也不可用再退 home），落哪儿会说一声
  const { cwd, note: cwdNote } = resolveTermCwd(want);
  // reg-models F-2 / R-155：终端开启不碰 settings.json；终端里的 agy 按上次 ACP 轮次由 syncAgySettings 同步完的配置跑。
  // login：给手动登录用的终端。环境和账户登录一样清掉第三方厂商的地址 / 密钥 / 模型，
  // 开好后替用户敲下 SSH_CONNECTION=1 agy（Remote SSH OAuth 流程），并把该点的登录入口
  // 写进终端提示——授权码由用户贴给 agy 自己的提示，网关只当字节通道
  const env = await buildTermSpawnEnv({ login: !!login });
  const seq = nextTermSeq();
  const id = seq.toString(36) + crypto.randomBytes(8).toString("hex");   // 别靠 Math.random 那 20 来位（审查 低20）
  // 终端里的每个进程都带着这个标记：关闭终端时按它把 setsid 跑掉的后代也找出来（200-4.04）
  env.CCAPP_TERM_ID = id;
  const child = spawn(pc[0], [...pc.slice(1), String(rows), String(cols), shell], {
    cwd, env, detached: true, stdio: ["pipe", "pipe", "pipe", "pipe"],
  });
  const t = {
    id, title: `${path.basename(shell) === "bash" ? "bash" : "sh"} ${seq}`, cols, rows,
    created: Date.now(), alive: true, code: null, child,
    buf: "", total: 0, subs: new Set(), dec: new StringDecoder("utf8"),
    decErr: new StringDecoder("utf8"),   // MIG-29：stderr 同样用 StringDecoder，别按块 toString 切坏多字节字符
  };
  const out = (s) => {
    if (!s) return;
    t.buf += s; t.total += s.length;
    if (t.buf.length > TERM_RING) t.buf = t.buf.slice(t.buf.length - TERM_RING);
    for (const r of t.subs) sseSend(r, "o", s, t);
  };
  child.stdout.on("data", (d) => out(t.dec.write(d)));
  child.stderr.on("data", (d) => out(t.decErr.write(d)));     // 只有 ptyhost 自己的报错走这里
  if (cwdNote) out(`\r\n[${tz("目录不存在：{dir}，已改用 {cwd}", { dir: cwdNote, cwd })}]\r\n`);
  if (login) {
    // 先写提示、再敲命令：shell 起好约 400ms 后才敲，提示先进回放环，用户重连也看得到
    const hasCli = housekeepPort().isCliReady({ home: CFG.home });
    const { cmd, hint } = loginTermCommand(login, hasCli);
    setTimeout(() => {
      try { out(`\r\n[${hint}]\r\n`); if (cmd) child.stdin.write(cmd); } catch (e) { log(`[term] 写入初始命令失败：${e?.message || e}`); }
    }, 400);
  }
  child.stdin.on("error", () => {});
  child.stdio[3]?.on("error", () => {});
  const ended = (code) => {
    if (!t.alive) return;
    out(t.dec.end());
    out(t.decErr.end());
    t.alive = false;
    t.code = code;
    for (const r of t.subs) { sseSend(r, "exit", { code: t.code }); try { r.end(); } catch { /* 订阅连接已断开时 end 抛错不影响清理 */ } }
    t.subs.clear();
  };
  // 起不来（ENOENT/EACCES）时只有 error 和 close、没有 exit：这里也得收尾，不然占着名额永远「活着」（审查 v0.5.3 B4）
  child.on("error", (e) => { out(`\r\n[${e.message}]\r\n`); if (child.pid == null) ended(127); });
  // exit 时管道里可能还有没读完的尾巴：等 close（stdio 都关了）再收尾，最后几行才送得到（#97 02-006）。
  // 管道万一被漏到别的进程里一直不关，1 秒后照样收尾
  child.on("exit", (code, sig) => { const c = exitCodeOf(code, sig); setTimeout(() => ended(c), 1000).unref?.(); child.once("close", () => ended(c)); });
  TERMS.set(id, t);
  log(`[term] ${id} 打开 ${cols}x${rows} via ${path.basename(pc[0])}`);
  return { ok: true, term: termInfo(t) };
}

// 订阅者读得太慢（WebView 在后台被冻住）而终端一直在出字：待发的超过 8MB 就断掉它，前端重连时拿回放环续上，
// 别让一个冻住的连接把网关内存撑爆（审查 v0.5.20 02-004；事件总线同一规则见 bus.mjs）
const SSE_MAX = 8 * 1024 * 1024;
function sseSend(res, ev, data, t) {
  try {
    if (res.writableLength > SSE_MAX) { if (t) t.subs.delete(res); res.destroy(); return; }
    res.write(Buffer.from(`event: ${ev}\ndata: ${JSON.stringify(data)}\n\n`));
  } catch { /* SSE 客户端已断开，后续由 req close 移出订阅集 */ }
}

/** 这个终端名下还活着的进程（含自己 setsid 跑掉的）：按环境里的 CCAPP_TERM_ID 找。
 *  关闭终端后扫一次，别让 ✕ 只关掉前台、后台还留着一条会话（200-4.04）。只在杀终端时跑，平时不扫 */
function killTermProcs(id) {
  let pids = [];
  try {
    for (const d of fs.readdirSync("/proc")) {
      if (!/^\d+$/.test(d) || +d === process.pid) continue;
      let env = "";
      try { env = fs.readFileSync(`/proc/${d}/environ`, "latin1"); } catch { continue; }   // 同 uid 才读得到
      if (env.split("\0").includes("CCAPP_TERM_ID=" + id)) pids.push(+d);
    }
  } catch (e) { log(`[term] 扫描残留终端后代进程失败：${e?.message || e}`); }
  for (const p of pids) { try { process.kill(p, "SIGKILL"); } catch { /* 目标进程已退出（ESRCH） */ } }
  return pids.length;
}
function termKill(t) {
  if (!t) return;
  if (t.alive) { try { t.child.stdin.end(); } catch { /* 终端 stdin 管道已关闭 */ } setTimeout(() => { if (t.alive) killTree(t.child); }, 1500); }
  TERMS.delete(t.id);
  for (const r of t.subs) { try { r.end(); } catch { /* SSE 订阅连接已断开 */ } }
  t.subs.clear();
  // ptyhost 退出后，躲在 setsid 里的子孙还在：等它收完再扫一遍（关闭是用户明确要结束这个终端）
  setTimeout(() => { const n = killTermProcs(t.id); if (n) log(`[term] ${t.id} 关闭时结束了 ${n} 个后代进程`); }, 1600).unref?.();
}

async function handleTerm(req, res, p) {
  if (req.method === "GET" && p === "/api/term/list") {
    return sendJson(res, 200, { terms: [...TERMS.values()].map(termInfo), available: !!ptyCommand() });
  }
  if (req.method === "POST" && p === "/api/term/new") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const r = await termNew(b);
    return sendJson(res, r.error ? 400 : 200, r);
  }
  const m = p.match(/^\/api\/term\/([0-9a-z]+)\/(stream|in|resize|kill|rename)$/);
  if (!m) return sendJson(res, 404, { error: "not found" });
  const t = TERMS.get(m[1]);
  if (!t) return sendJson(res, 404, { error: "no such terminal" });
  const op = m[2];
  if (req.method === "GET" && op === "stream") {
    res.writeHead(200, {
      "content-type": "text/event-stream; charset=utf-8",
      "cache-control": "no-cache, no-transform",
      connection: "keep-alive",
      "x-accel-buffering": "no",
    });
    res.socket?.setNoDelay?.(true);
    // 带上累计输出的字符数：界面重连时只补没画过的那一段，已有的回滚和历史不用清掉（195-H.1）
    sseSend(res, "replay", { data: t.buf, total: t.total });
    if (!t.alive) { sseSend(res, "exit", { code: t.code }); return res.end(); }
    t.subs.add(res);
    const ka = setInterval(() => { try { res.write(": k\n\n"); } catch { /* SSE 心跳写入时客户端连接已关闭 */ } }, 25000);
    req.on("close", () => { clearInterval(ka); t.subs.delete(res); });
    return;
  }
  if (req.method !== "POST") return sendJson(res, 405, { error: "method" });
  if (op === "in") {
    const body = await readBody(req);
    // 进程已经退出：以前照样回 200，输入被静默吞掉（195-H.5）。现在明确告诉界面
    if (!t.alive) return sendJson(res, 409, { error: "exited", message: tz("终端进程已经退出，输入没有送出去") });
    try { t.child.stdin.write(body); } catch (e) { log(`[term] 写入终端输入失败 (${t.id})：${e?.message || e}`); }
    return sendJson(res, 200, { ok: true });
  }
  const b = await readJsonObj(req, res);
  if (!b) return;
  if (op === "resize") {
    t.cols = Math.max(20, Math.min(500, b.cols | 0 || t.cols));
    t.rows = Math.max(5, Math.min(300, b.rows | 0 || t.rows));
    if (t.alive) try { t.child.stdio[3].write(`${t.rows} ${t.cols}\n`); } catch (e) { log(`[term] 同步终端窗口尺寸失败 (${t.id})：${e?.message || e}`); }
    return sendJson(res, 200, { ok: true });
  }
  if (op === "rename") {
    t.title = String(b.title || "").slice(0, 40) || t.title;
    return sendJson(res, 200, { ok: true });
  }
  if (op === "kill") { termKill(t); return sendJson(res, 200, { ok: true }); }
}

// ── 路由：/api/term/ ──
export async function routeTerminal(req, res, u, p) {
  // ── 应用内终端 ──
  if (p.startsWith("/api/term/")) return handleTerm(req, res, p);
  return NEXT;
}
export const _termForTest = { sseSend, killTermProcs, exitCodeOf, buildTermSpawnEnv };   // 只给测试用
