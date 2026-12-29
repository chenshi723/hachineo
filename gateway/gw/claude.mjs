// ─────────────────────────────────────────────────────────────────────
//  claude.mjs —— 现役 Antigravity CLI (agy) 运行环境、进程树清理、二进制封签与安全模式
//  说明：模块文件名及部分兼容导出名（routeClaude / claudeBlocked）沿用历史兼容标识，
//  并非废弃代码；纯 agy 模式下所有 ACP 运行环境（agyEnv / syncAgySettings / ensureLoaderBin）、
//  辅助工具环境（toolEnv）、孤儿/进程树回收、封签核验（claudeseal.mjs）与安全模式均经由此处。
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import net from "node:net";
import path from "node:path";
import { CFG, LAST_LANG, PATHS, PREFIX, glibcEnv, log, tz } from "./config.mjs";
import { SETTINGS, buildPolicyContract as buildPolicyContractRaw, bumpPolicyEpoch, getPolicyEpoch } from "./settings-store.mjs";
export { bumpPolicyEpoch, getPolicyEpoch };
import { PROVIDER, keyOf } from "./providers.mjs";
import { cachedModels } from "./models.mjs";
import { sealEnv } from "./edition.mjs";
import { ucAppBegin, ucAppWrote } from "./userconf.mjs";
import { authPort, getEngineName, isEnginePortsBound, poolPort, proxyPort } from "./engine-port.mjs";
import { applyCrossPkgToolEnv, needsCrossPkgLdLibraryPath } from "./engine-catalog.mjs";
import { ensureLoaderBin } from "./loader-bin.mjs";
import { childrenOf, descendants, killRunProcs, killTree, reapOrphans } from "./claude-proc.mjs";
import { writeAtomic } from "./statefile.mjs";
import { NEXT, readJsonObj, sendJson } from "./http.mjs";

export { ensureLoaderBin, childrenOf, descendants, killRunProcs, killTree, reapOrphans };

// ── 给 claude 造一个它认得的 shell ────────────────────────────────────
// 安卓既没有 /bin/sh 也没有 bash：claude 扫 /bin、/usr/bin 找 bash/zsh，
// 找不到就抛 "No suitable shell found"。它认 CLAUDE_CODE_SHELL 覆盖，
// 但会校验路径形态必须是 bash/zsh —— 于是造个名叫 bash 的包装转发给 mksh。
let SHELL_PATH = null;
// 非安卓环境（CI 的 Linux）没有 /system/bin/sh：包装脚本的 shebang 和最终 exec 都要回落到 /bin/sh
const SYS_SH = fs.existsSync("/system/bin/sh") ? "/system/bin/sh" : "/bin/sh";
export function ensureShell() {
  if (SHELL_PATH) return SHELL_PATH;
  // 开发端（旧布局）没有 CCAPP_SHELL：有 files/cbash/bash（glibc 版真 bash）就用它。
  // /system/bin/sh 是 mksh —— claude 的 shell 快照开头 unalias -a，会把 mksh 靠别名实现的 local 一起删掉，
  // 快照里的 grep/find/pkill 函数于是每次都报 "local: inaccessible or not found"。
  const cbash = path.join(CFG.runtime, "..", "cbash", "bash");
  const want = process.env.CCAPP_SHELL || (!PREFIX && fs.existsSync(cbash) ? cbash : "");
  const real = want && fs.existsSync(want) ? want : SYS_SH;

  // 包一层再交给 claude，顺手卸掉 CLAUDE_CODE_EXECPATH：
  // claude 的 shell 快照把 grep/find 换成内置 ugrep/bfs，调法是 exec -a ugrep "$CLAUDE_CODE_EXECPATH" -G …，
  // 而这个变量 claude 填的是 process.execPath —— 我们经 glibc 加载器启动它，那就是 ld-linux-aarch64.so.1。
  // 加载器把 -G 当成程序名，于是 grep/find 全挂（"-G: cannot open shared object file"），
  // 模型就会退而用 env 之类的命令乱试。变量没了，快照里的函数自己会回落到 command grep / command find。
  const dir = PREFIX ? path.join(CFG.home, ".cache", "ccapp-shell") : path.join(CFG.runtime, "bin");
  const sh = path.join(dir, "bash");
  try {
    fs.mkdirSync(dir, { recursive: true });
    // 前缀布局再加一层：termux-exec。安卓没有 /usr/bin/env、/bin/bash，
    // 凡是 #!/usr/bin/env node|python3、#!/bin/bash 的脚本（npm 装的命令行、./configure、用户自己写的）
    // 直接执行都是 bad interpreter。termux-exec 在 execve 时把这些解释器改指到 $PREFIX/bin。
    // 必须在 bash 启动前就设上 —— 已经在跑的 bash 后来再 export 也救不了它自己的 exec（实测）。
    // 代价：glibc 程序继承到它会起不来（claude 本体就是），所以 app/bin/claude 包装里会先清掉。
    // 经加载器时用 termux-exec 的 linker 版（Env.java 给的 CCAPP_BIONIC_PRELOAD）：数据目录里的程序都改成经 linker64 起
    const tx = process.env.CCAPP_BIONIC_PRELOAD || (PREFIX ? path.join(PREFIX, "lib", "libtermux-exec-ld-preload.so") : "");
    const pre = tx && tx.split(":").every((p) => p && fs.existsSync(p)) ? 'export LD_PRELOAD="' + tx + '"\n' : "";
    const body = '#!' + SYS_SH + '\nunset CLAUDE_CODE_EXECPATH\n' + pre + 'exec "' + real + '" "$@"\n';
    let need = true;
    try { need = fs.readFileSync(sh, "utf8") !== body; } catch { /* 首次创建或旧包装不可读时重新写入 */ }
    if (need) writeAtomic(sh, body, { mode: 0o755 });
    fs.chmodSync(sh, 0o755);
    SHELL_PATH = sh;
  } catch (e) {
    log(`造 shell 包装失败: ${e.message}`);
    SHELL_PATH = SYS_SH;
  }
  return SHELL_PATH;
}

// ── 运行时工具环境与模型参数查询 ──────────────────────────────────────
/** 某个模型（缺省 = 全局设置里的）在某家（缺省 = 当前生效的）那边的真实参数（窗口 / 输出上限 / effort 档位）。
 *  那家的清单没拉过就用目录里写的 fallbackModels（原生厂商交给 Antigravity 自己决定默认模型；压缩线未设时让 Antigravity 自己按窗口比例决定） */
export function currentModelInfo(id = SETTINGS.model, p = PROVIDER) {
  const list = cachedModels(p);
  if (!Array.isArray(list) || !list.length) return {};
  const want = id || p.defaultModel;
  if (!want) return list[0] || {};
  // 只认同名的：清单里没有这个型号就当不知道，别借第一项的窗口（128k 的型号借来 1M 会越窗，#57 #82）
  return list.find((m) => m.id === want) || {};
}

/** 网关本机辅助工具（终端、cc-mem、curl、magick、batterystats）的干净运行环境，不注入任何大模型 API 变量 */
export function toolEnv() {
  const basePath = PREFIX ? [process.env.CCAPP_BIN && path.join(process.env.CCAPP_BIN, "..", "pre"), path.join(PREFIX, "bin"), path.join(CFG.home, ".hachineo", "bin"), path.join(CFG.home, ".codnexture", "bin"), path.join(CFG.home, ".cccodroid", "bin"), process.env.CCAPP_BIN, "/system/bin", "/system/xbin"].filter(Boolean).join(":") : [
    path.join(PATHS.toolchain, "payload", "bin"),
    path.join(CFG.runtime, "..", "devbin"),
    path.join(CFG.runtime, "node"),
    "/system/bin", "/system/xbin",
  ].join(":");
  const loaderBin = ensureLoaderBin(process.env);
  const realShell = ensureShell();
  const env = {
    ...process.env,
    HOME: CFG.home,
    // HachiNeo：用 $PREFIX/tmp —— 等长改写后，二进制里写死的默认临时目录正好就是它
    TMPDIR: PREFIX ? (fs.mkdirSync(path.join(PREFIX, "tmp"), { recursive: true }), path.join(PREFIX, "tmp")) : CFG.home,
    TERMINFO_DIRS: PREFIX ? path.join(PREFIX, "share", "terminfo") : path.join(PATHS.toolchain, "dshtc", "prefix", "share", "terminfo"),
    PATH: loaderBin ? (basePath ? `${loaderBin}:${basePath}` : loaderBin) : basePath,
    ...(loaderBin ? { CCAPP_LOADER_BIN: loaderBin, CCAPP_SHELL: process.env.CCAPP_SHELL || (PREFIX ? path.join(PREFIX, "bin", "bash") : realShell) } : {}),
    CCAPP_TOOLCHAIN: PATHS.toolchain,
    CCAPP_LANG: LAST_LANG, LD_LIBRARY_PATH: PREFIX ? (process.env.LD_LIBRARY_PATH || (needsCrossPkgLdLibraryPath(PREFIX) ? path.join(PREFIX, "lib") : "")) : PATHS.nodeLib,
    ...(getEngineName() === "codex" ? {} : { AGY_CLI_DISABLE_AUTO_UPDATE: "true" }),
    SHELL: loaderBin ? path.join(loaderBin, "bash") : realShell,
  };
  if (PREFIX) applyCrossPkgToolEnv(env, PREFIX);
  if (getEngineName() === "codex") { delete env.AGY_CLI_DISABLE_AUTO_UPDATE; delete env.CCAPP_AGY; }
  if (!env.LD_LIBRARY_PATH) delete env.LD_LIBRARY_PATH;
  sealEnv(env); delete env.CCAPP_TOKEN_FILE; return glibcEnv(env);
}

const EXTRA_ENV_DENY = /^(ANTHROPIC_(BASE_URL|API_KEY|AUTH_TOKEN|MODEL|SMALL_FAST_MODEL|DEFAULT_\w+_MODEL\w*)|CLAUDE_CODE_(SUBAGENT_MODEL|MAX_CONTEXT_TOKENS|AUTO_COMPACT_WINDOW|DISABLE_UNKNOWN_MODEL_WINDOW_ENFORCEMENT)|AGY_CLI_AUTO_COMPACT_OVERRIDE|LD_\w*|DYLD_\w*|NODE_\w*|BUN_\w*|PYTHON\w*|PERL5?\w*|RUBY\w*|GIT_\w*|SSL_\w*|OPENSSL_\w*|MAGIC|AWKPATH|AWKLIBPATH|REQUESTS_CA_BUNDLE|CURL_CA_BUNDLE|CLAUDE_CODE_OAUTH_TOKEN|CLAUDE_CODE_SHELL\w*|CLAUDE_CODE_ENTRYPOINT|CLAUDE_CODE_MANAGED_SETTINGS_PATH|CLAUDE_CODE_ADDITIONAL_DIRECTORIES_CLAUDE_MD|CLAUDE_COWORK_MEMORY_PATH_OVERRIDE|CLAUDE_CODE_USE_COWORK_PLUGINS|CLAUDE_CODE_PLUGIN_SEED_DIR|CLAUDE_CODE_DISABLE_AUTO_MEMORY|CLAUDE_CODE_GIT_BASH_PATH|CLAUDE_CONFIG_DIR|PATH|HOME|SHELL|BASH_ENV|ENV|PREFIX|TMPDIR|GCONV_PATH|LOCPATH|XDG_\w*|RUST\w*|CARGO_\w*|GO(FLAGS|PROXY|PATH|ROOT|TOOLCHAIN|ENV|BIN|CACHE|MODCACHE|EXPERIMENT|DEBUG|NOSUMDB|PRIVATE|INSECURE)|MAKE\w*|CC|CXX|CPP|AR|LD|EDITOR|VISUAL|PAGER|MANPAGER|LESS\w*|SUDO_ASKPASS|SSH_\w*|GNUPG\w*|NPM_CONFIG_\w*|JAVA_TOOL_OPTIONS|_JAVA_OPTIONS|JDK_JAVA_OPTIONS|LUA_\w*|TERMUX_\w*|CCAPP_\w*|ENOSYS_\w*|PROMPT_COMMAND|PS4|IFS|CDPATH|SHELLOPTS|BASHOPTS|GCC_\w*|COMPILER_PATH|LIBRARY_PATH|CPATH|C_INCLUDE_PATH|CPLUS_INCLUDE_PATH|OBJC_INCLUDE_PATH|PKG_CONFIG\w*|MAVEN_\w*|GRADLE_\w*|ANT_\w*|SBT_\w*|DENO_\w*|ELECTRON_\w*|NPM_\w*|YARN_\w*|PNPM_\w*|PIP_\w*|UV_\w*|CONDA_\w*|MAMBA_\w*|R_LIBS\w*|RSTUDIO_\w*|JULIA_\w*|DOTNET_\w*|COREHOST_\w*|TCL\w*|TK_LIBRARY|GEM_\w*|BUNDLE_\w*|HOSTALIASES|GLIBC_TUNABLES|RES_OPTIONS|LOCALDOMAIN|MALLOC_\w*|CLASSPATH|JDK_JAVA_OPTIONS|_JAVA_OPTIONS|TEXINPUTS|TEXMF\w*|BIBINPUTS|BSTINPUTS|LUAINPUTS|KPATHSEA\w*|GUILE_\w*|EMACS\w*|PHP_INI_\w*|PHPRC|OCAML\w*|CAML_LD_LIBRARY_PATH|ERL_\w*|VIMINIT|EXINIT|MYVIMRC|VIMRUNTIME|TERMINFO|TERMINFO_DIRS|FONTCONFIG_\w*|GTK_\w*|GIO_\w*|GDK_\w*|QT_\w*|MAGICK_\w*|SQLITE_\w*|WGETRC|CURL_HOME|NETRC|INPUTRC|ZDOTDIR|HISTFILE|TAR_OPTIONS|GZIP|BZIP2?|XZ_\w*|ZSTD_\w*)$/;
// 模型、各档映射、上下文窗口、压缩线由网关按界面所选设好，配置里的不能盖掉：界面显示一个、实际跑另一个，计费和超窗都对不上（0.6.9 审计 195-U.2）
// 上面第二行起是审查 10-29 第六份 低1 补的：iconv 模块路径、git 全局配置目录、构建工具钩子、编辑器/分页器、exec 垫片与本应用自己的变量；
// GCC_ 起是 v0.5.7 独立审查 L1 补的：编译器搜索路径、各家构建工具与包管理器的选项变量（都能让后续子进程加载别处的代码）
// HOSTALIASES 起是 v0.5.9 独立审查 A5 补的：glibc 按文件改域名解析、调运行时参数
// CLASSPATH 起是 v0.5.12 独立审查 低3 补的：Java 类路径与选项、TeX 系的输入路径、Guile / Emacs / PHP / OCaml / Erlang 的加载路径
// VIMINIT 起是 v0.5.14 独立审查 低-7 补的：vim 启动命令、终端能力库、字体与图形库模块、各工具的配置文件位置

// 进程树清理与孤儿回收（killTree / killRunProcs / reapOrphans / childrenOf / descendants）已拆至 ./claude-proc.mjs (L1) 并在此原名再导出。

/** 应用内终端 `bin/agy` 包装使用的 0600 密钥文件前缀（经 CCAPP_KEY_FILE 读入 GEMINI_API_KEY，见 termKeyFile）。
 *  历史 --settings / apiKeyHelper 机制已随纯 agy 架构移除。 */
const KEY_FILE = path.join(CFG.home, ".cache", "ccapp-key");

/** 安全模式（现役，用于 agy ACP 路径）：配置弄坏或需紧急收紧权限时由标记文件 .ccapp-safe-mode 开启：
 *  经 safeModePerm 将不问人的权限档位退回 default，在 run.mjs / acp.mjs / acp-idle.mjs 中关闭自定义命令展开与自动放行，
 *  并隔离 ACP 池键；不挪、不改任何用户配置文件，关掉即恢复。界面打不开时安卓启动页也可直接写此标记文件。 */
const safeFile = () => path.join(CFG.home, ".ccapp-safe-mode");
const noGuardFile = () => path.join(CFG.home, ".ccapp-noguard");
export const NO_GUARD_CONFIRM = "I_ACCEPT_NO_GUARD_RISK";
var SAFE_MODE_HOOKS, NO_GUARD_HOOKS;
const addHook = (arr, fn) => { if (typeof fn === "function" && !arr.includes(fn)) arr.push(fn); };
export const onSafeModeChange = (fn) => addHook(SAFE_MODE_HOOKS ||= [], fn);
export const onNoGuardChange = (fn) => addHook(NO_GUARD_HOOKS ||= [], fn);
export const safeMode = () => fs.existsSync(safeFile());
/** 无守卫放行（仅交互式 bypassPermissions 下跳过敏感操作守卫；安全模式优先覆盖且硬件/DroidHand 仍逐次确认） */
export const noGuardBypass = () => !safeMode() && fs.existsSync(noGuardFile());
/** 安全模式下不让用不问人的权限模式，退回「每次都问」 */
export const safeModePerm = (mode) => (safeMode() && ["bypassPermissions", "auto", "acceptEdits"].includes(mode) ? "default" : mode);
export const buildPolicyContract = (requestedMode = "default") => buildPolicyContractRaw(requestedMode, { safe: safeMode(), noGuard: noGuardBypass() });
function revokeDeviceLeases(reason = "downgrade") {
  const sock = process.env.CCAPP_PRIV_SOCK || (process.env.CCAPP_RUNTIME ? path.join(process.env.CCAPP_RUNTIME, ".priv.sock") : (PREFIX ? path.join(path.dirname(PREFIX), ".priv.sock") : (CFG.runtime ? path.join(CFG.runtime, ".priv.sock") : "")));
  if (!sock) return;
  try {
    const s = net.connect({ path: sock }, () => s.end(JSON.stringify({ op: "dev_revoke", reason }) + "\n"));
    s.on("error", () => { /* 无提权套接字或尚未启动时忽略 */ });
    s.unref?.();
  } catch { /* 套接字不可达时忽略 */ }
}
export function setNoGuardBypass(on) {
  const nf = noGuardFile();
  if (on) {
    if (!writeAtomic(nf, String(Date.now()), { mode: 0o600 })) fs.writeFileSync(nf, String(Date.now()), { mode: 0o600 });
    try { fs.chmodSync(nf, 0o600); } catch { /* 忽略非 POSIX chmod 失败 */ }
  } else { try { fs.unlinkSync(nf); } catch { /* 文件不存在忽略 */ } revokeDeviceLeases("downgrade"); }
  bumpPolicyEpoch();
  ledger("no-guard", true, on ? "开启无守卫放行（全部放行下跳过敏感操作守卫）" : "关闭无守卫放行");
  log(on ? "开启无守卫放行（仅全部放行生效）" : "关闭无守卫放行");
  for (const fn of NO_GUARD_HOOKS || []) try { fn(noGuardBypass()); } catch (e) { log(`[no-guard] hook error: ${e?.message || e}`); }
}
function setSafeMode(on) {
  const sf = safeFile();
  if (on) {
    if (!writeAtomic(sf, String(Date.now()))) fs.writeFileSync(sf, String(Date.now()));
    try { fs.unlinkSync(noGuardFile()); } catch { /* 未开启无守卫忽略 */ }
    revokeDeviceLeases("downgrade");
  } else try { fs.unlinkSync(sf); } catch (e) { if (e?.code !== "ENOENT") log(`[safe-mode] 删除安全模式标记失败：${e?.message || e}`); }
  bumpPolicyEpoch();
  ledger("safe-mode", true, on ? "进入安全模式（界面开启）" : "退出安全模式");
  log(on ? "进入安全模式" : "退出安全模式");
  if (isEnginePortsBound()) try { poolPort().applySafeMode?.(!!on); } catch (e) { log(`[safe-mode] pool error: ${e?.message || e}`); }
  for (const fn of SAFE_MODE_HOOKS || []) try { fn(!!on); } catch (e) { log(`[safe-mode] hook error: ${e?.message || e}`); }
}

/** 修复账本（安卓壳记安装 / 校验 / 修复，网关记安全模式），一行一条 JSON。没给路径就不记 */
export function ledger(kind, ok, msg, detail) {
  const f = process.env.CCAPP_LEDGER;
  if (!f) return;
  try { fs.appendFileSync(f, JSON.stringify({ at: Date.now(), kind, ok, msg, ...(detail ? { detail } : {}) }) + "\n"); } catch (e) { log(`[ledger] 写入修复账本失败：${e?.message || e}`); }
}
export function readLedger(n = 100) {
  const f = process.env.CCAPP_LEDGER;
  if (!f) return null;
  try {
    return fs.readFileSync(f, "utf8").trim().split("\n").reverse().slice(0, n)
      .map((l) => { try { return JSON.parse(l); } catch { return null; } }).filter(Boolean);
  } catch (e) { if (e.code === "ENOENT") return []; throw e; }   // 还没记过账才是空；读不了要报错，别装成「没有记录」（审查 #52 D-07）
}

/** 应用内终端里自己敲的 agy 用哪把钥匙：和网关起的一样不进环境变量，单放一个 0600 文件，
 *  终端环境里只给路径（CCAPP_KEY_FILE），bin/agy 包装见到它就读进 GEMINI_API_KEY。 */
const termKeyPath = (p) => KEY_FILE + "-term-" + String(p.id).replace(/[^\w.-]/g, "_");
export function isCodexApiKey(p, key) {
  return !!(p && !p.login && (p.group === "codex" || p.authType === "openai-api-key" || p.protocol === "codex-relay" || p.protocol === "openai") && key);
}
export function termKeyFile(p = PROVIDER) {
  const file = termKeyPath(p);
  let key = "";
  if (isEnginePortsBound()) {
    key = authPort().termKeyMaterial(p) || "";
  } else {
    const rawKey = keyOf(p) || (typeof p?.apiKey === "string" ? p.apiKey.trim() : "");
    key = isGeminiApiKey(p, rawKey) ? rawKey : "";
  }
  if (!key) { try { fs.unlinkSync(file); } catch { /* 旧密钥文件不存在时忽略 */ } return ""; }
  try {
    fs.mkdirSync(path.dirname(file), { recursive: true });
    if (!writeAtomic(file, key, { mode: 0o600 })) return "";
    fs.chmodSync(file, 0o600);
    return file;
  } catch (e) { log("写终端密钥文件失败: " + e.message); return ""; }
}

/** 构造拉起原生 agy 的 [程序, 参数] */
export const agyCmd = (extra = []) => [PATHS.agy, Array.isArray(extra) ? [...extra] : []];
/** 剥除 agy 启动时 Go glog 吐出的 Android 时区提示行，避免污染 JSON 解析与错误摘要 */
export const stripAgyGlog = (s) => String(s || "").split("\n").filter((l) => !/logging before google\.Init:/i.test(l)).join("\n").trim();

/** 起 agy 之前核程序本身（claudeseal.mjs）：对不上返回给人看的原因，能起返回 ""。
 *  开会话以外的路也要核：mcp list、doctor、登录、补档、扩展命令都会执行它（审查 11-05 第 16 组 1） */
export async function claudeBlocked() {
  if (getEngineName() === "codex") return "";
  const { claudeSeal } = await import("./claudeseal.mjs");
  const s = await claudeSeal().catch((e) => ({ ok: false, why: e.message }));
  return s.ok !== false ? "" : tz("Antigravity CLI 程序核验没过，这次没有运行：{why}", { why: String(s.why || "") });
}

// ── 路由：/api/safe-mode & /api/guard/bypass-all ──
export async function routeClaude(req, res, u, p) {
  if (req.method === "POST" && p === "/api/safe-mode") {
    const b = await readJsonObj(req, res); if (!b) return;
    setSafeMode(!!b.on);
    return sendJson(res, 200, { ok: true, safeMode: safeMode(), noGuard: noGuardBypass(), policyContract: buildPolicyContract("default") });
  }
  if (req.method === "POST" && p === "/api/guard/bypass-all") {
    const b = await readJsonObj(req, res); if (!b) return;
    const on = !!b.on;
    if (on && safeMode()) return sendJson(res, 409, { error: "安全模式已开启，请先关闭安全模式" });
    if (on && b.confirm !== NO_GUARD_CONFIRM) return sendJson(res, 400, { error: "missing confirm" });
    setNoGuardBypass(on);
    return sendJson(res, 200, { ok: true, noGuard: noGuardBypass(), safeMode: safeMode(), policyContract: buildPolicyContract("bypassPermissions") });
  }
  return NEXT;
}


// ── Antigravity CLI (agy) 环境与 settings.json 同步（API Key / 自定义 Gemini 端点 / ADC） ──
/** 厂商是否按 Gemini API Key 模式驱动 agy：authStyle/authType 已声明
 *  gemini-api-key，或明确声明 protocol:"gemini"；登录类厂商永远不算。 */
export function isGeminiApiKey(p, key) {
  // OpenAI 兼容接口虽然也用 authType=gemini-api-key 过 agy 的 authenticate，但它的 Key 是上游的，
  // 绝不能当 GEMINI_API_KEY 注入 agy 或写进终端密钥文件（会直接发给 Google）。
  if (p?.protocol === "openai") return false;
  return !!(p && !p.login && (p.authStyle === "gemini-api-key" || p.authType === "gemini-api-key" || p.protocol === "gemini") && key);
}
export function syncAgySettings(p = PROVIDER, key = keyOf(p)) {
  const dir = path.join(CFG.home, ".gemini", "antigravity-cli");
  const file = path.join(dir, "settings.json");
  // 只有 Gemini 协议才算 API Key 模式：group/custom 不能当依据，否则自定义 Bearer 端点
  // 也会被写成 modelProvider=gemini（C3）。protocol:"gemini" 是厂商的明确声明，算数（rem-C2）。
  // OpenAI 兼容接口也走 agy 的 Gemini API Key 模式，但密钥由网关内置的本地转发层代管。
  const isApiKey = isGeminiApiKey(p, key) || p?.protocol === "openai";
  // A14：解析失败时不得静默重置成 {} 再写回——那会丢掉用户原有配置。
  // 原文件保留不动，只记日志并返回 error；调用方（agyEnv）按旧配置继续跑。
  let obj;
  try {
    obj = JSON.parse(fs.readFileSync(file, "utf8"));
  } catch (e) {
    if (e.code === "ENOENT") obj = {};
    else {
      log(`[agy] settings.json 解析失败，保留原文件不动：${e.message}`);
      return { file, isApiKey, error: `settings.json 解析失败：${e.message}` };
    }
  }
  if (typeof obj !== "object" || obj === null || Array.isArray(obj)) {
    log("[agy] settings.json 不是 JSON 对象，保留原文件不动");
    return { file, isApiKey, error: "settings.json 不是 JSON 对象" };
  }
  let changed = false;
  if (isApiKey) {
    if (obj.modelProvider !== "gemini") { obj.modelProvider = "gemini"; changed = true; }
    // 自定义 Gemini 端点声明的模型写入官方 customModelsConfig，供 agy 识别非默认模型名。
    // OpenAI 兼容接口不写：模型名由网关本地转发层统一替换，agy 仍用自带模型清单，
    // 写进去反而会让 agy 去认一个上游模型名。
    if (isGeminiApiKey(p, key)) {
      const baseClean = String(p.baseUrl || "").trim().replace(/^https?:\/\//i, "").replace(/\/+$/, "");
      // 只比 hostname：官方地址带路径（如 /v1beta）时整串比较会误判为自定义端点（C4）
      let baseHost = "";
      try { baseHost = new URL(String(p.baseUrl || "").trim()).hostname; } catch { baseHost = baseClean.split("/")[0] || ""; }
      const isCustomEp = !!baseClean && !/^generativelanguage\.googleapis\.com$/i.test(baseHost);
      const modelIds = [...new Set([
        p.defaultModel,
        p.fastModel,
        ...((Array.isArray(p.extraModels) ? p.extraModels : []).map((m) => (typeof m === "string" ? m : m?.id))),
      ].filter((x) => typeof x === "string" && x.trim()))];
      if (isCustomEp && modelIds.length) {
        // MIG-13：modelName 格式已按官方文档核对一半——官方文档（antigravity.google/docs/settings，
        // CLI 设置页“customModelsConfig and gcp”一节）写明 modelName 形如
        // `gemini-api://<base_url>/models/<model>`，与下面 host-only 端点的写法一致。
        // 但文档没写 <base_url> 带路径段（如 https://proxy.example.com/v1beta）时怎么写，
        // 本机无 agy、无真机，带路径的写法未验证——核对前不要改格式。真机验证方法：
        // 配一个带路径的自定义 Gemini 端点，跑 `agy models` 看自定义模型是否出现。
        const nextCustom = {
          customModels: modelIds.map((id) => ({
            modelName: `gemini-api://${baseClean}/models/${id}`,
            label: id,
          })),
        };
        if (JSON.stringify(obj.customModelsConfig) !== JSON.stringify(nextCustom)) {
          obj.customModelsConfig = nextCustom;
          changed = true;
        }
      } else if ("customModelsConfig" in obj) {
        delete obj.customModelsConfig;
        changed = true;
      }
    } else if ("customModelsConfig" in obj) {
      delete obj.customModelsConfig;
      changed = true;
    }
  } else {
    if ("modelProvider" in obj) { delete obj.modelProvider; changed = true; }
    if ("customModelsConfig" in obj) { delete obj.customModelsConfig; changed = true; }
  }
  if (changed) {
    const ucb = ucAppBegin();
    try {
      fs.mkdirSync(dir, { recursive: true });
      // A14：原子写——先写同目录临时文件（随机名、0600、独占创建），fsync 后 rename。
      // 同步函数内无 await，读-改-写本身不会被同进程交错；rename 保证读者永远看到
      // 完整的新旧其一，不会读到写一半的文件。失败时临时文件尽力清掉，原文件不动。
      const tmp = file + "." + crypto.randomBytes(12).toString("hex") + ".tmp";
      const fd = fs.openSync(tmp, "wx", 0o600);
      try {
        fs.writeFileSync(fd, JSON.stringify(obj, null, 2) + "\n");
        fs.fsyncSync(fd);
      } finally { fs.closeSync(fd); }
      try { fs.renameSync(tmp, file); } catch (e) { try { fs.rmSync(tmp, { force: true }); } catch { /* 清理失败临时文件，不覆盖主错误 */ } throw e; }
      ucAppWrote([".gemini/antigravity-cli/settings.json"], ucb, {
        ".gemini/antigravity-cli/settings.json": ["modelProvider", "customModelsConfig"],
      });
    } catch (e) {
      log(`[agy] 写入 settings.json 失败: ${e.message}`);
      return { file, isApiKey, error: `写入 settings.json 失败：${e.message}` };
    }
  }
  return { file, isApiKey };
}

// ── 按界面语言同步 agy 工具说明规则插件（~/.gemini/config/plugins/hachineo-tool-summary）──
// agy 内置 run_command 工具的 toolSummary 字段描述默认是英文；通过 agy 原生全局插件发现目录
// （~/.gemini/config/plugins/）随当前界面语言同步一条轻量规则，让手机端/新装设备也能开箱显示中文等本地化步骤说明。
// 安全与边界：
//   · 只写由内置白名单映射生成的静态规则文本，绝不拼入用户输入
//   · 逐级检查 lstat，绝不跟随软链；只修改/清理带 managedBy:"HachiNeo" 标记的自管目录
//   · 英文界面移除自管插件（沿用 agy 原生英文摘要，零额外上下文开销）
//   · 简体中文界面若用户已手动装有 zh-tool-summary 插件，跳过重复生成避免双份规则
const TOOL_SUMMARY_RULES = {
  zh: `## 工具说明（toolSummary 等）的写法
- 用中文写，简短，动词开头。
- 保留英文：产品名和工具名（git、npm、APK、Chromium 等）、文件名、路径、命令、代码标识符（如 \`style.css\`、\`--fg3\`）。
- 翻成中文：动作和描述（查找、运行、修改、检查、打包等）。
- 中英文之间加一个空格。

示例：
- 查找界面截图
- 运行前端测试
- 修改 style.css 的工具行样式
- 重新打包 APK（targetSdk 36）
- 提交改动到 git
`,
};
const TOOL_SUMMARY_PLUGIN_OBJ = Object.freeze({
  name: "hachineo-tool-summary",
  displayName: "HachiNeo Tool Summary Language",
  description: "Aligns short tool call summaries (toolSummary, etc.) with the active HachiNeo UI language.",
  managedBy: "HachiNeo",
});
const TOOL_SUMMARY_PLUGIN_JSON = JSON.stringify(TOOL_SUMMARY_PLUGIN_OBJ, null, 2) + "\n";

function isPristineToolSummaryManifest(raw) {
  if (raw === TOOL_SUMMARY_PLUGIN_JSON) return true;
  try {
    const j = JSON.parse(raw);
    if (!j || typeof j !== "object" || Array.isArray(j)) return false;
    const keys = Object.keys(j).sort();
    const wantKeys = Object.keys(TOOL_SUMMARY_PLUGIN_OBJ).sort();
    return keys.length === wantKeys.length && wantKeys.every((k, i) => keys[i] === k && j[k] === TOOL_SUMMARY_PLUGIN_OBJ[k]);
  } catch { /* 非法 JSON 视为非原始受管清单 */ return false; }
}

function normToolSummaryLang(lang) {
  const s = String(lang || "zh").trim();
  if (!s || /^en(?:-|$)/i.test(s)) return null;
  if (/^zh(?:-|$)/i.test(s)) return "zh";
  return null;
}

const KNOWN_TOOL_SUMMARY_CONTENTS = new Set(Object.values(TOOL_SUMMARY_RULES));

export function syncAgyToolSummary(lang = LAST_LANG, home = CFG.home) {
  const code = normToolSummaryLang(lang);
  const isSymlink = (p) => { try { return fs.lstatSync(p).isSymbolicLink(); } catch { /* 路径不存在视为非软链 */ return false; } };
  const gDir = path.join(home, ".gemini"), cfgDir = path.join(gDir, "config"), pluginsDir = path.join(cfgDir, "plugins");
  const pluginDir = path.join(pluginsDir, "hachineo-tool-summary"), rulesDir = path.join(pluginDir, "rules");
  const pjPath = path.join(pluginDir, "plugin.json"), mdPath = path.join(rulesDir, "AGENTS.md");
  const pjRel = ".gemini/config/plugins/hachineo-tool-summary/plugin.json";
  const mdRel = ".gemini/config/plugins/hachineo-tool-summary/rules/AGENTS.md";
  const isRealHome = path.resolve(home) === path.resolve(CFG.home);
  const rmEmpty = (d) => { try { fs.rmdirSync(d); } catch { /* 目录非空或不存在时保留用户文件 */ } };
  try {
    for (const p of [gDir, cfgDir, pluginsDir, pluginDir, rulesDir, pjPath, mdPath]) {
      if (isSymlink(p)) return { lang: code || "en", skipped: "symlink" };
    }
    const exists = fs.existsSync(pluginDir);
    let curPj = "", curMd = "";
    if (exists) {
      try { curPj = fs.readFileSync(pjPath, "utf8"); } catch { /* 读取 plugin.json 失败视为非受管 */ }
      let managed = false;
      try { const j = JSON.parse(curPj); managed = !!(j && typeof j === "object" && j.managedBy === "HachiNeo"); }
      catch { /* 无法解析 plugin.json 视为非受管 */ }
      if (!managed) return { lang: code || "en", skipped: "unmanaged" };
      // [55] 用户若修改过受管 plugin.json（即使保留 managedBy 字段），切语言/切英文一律拒写拒删
      if (!isPristineToolSummaryManifest(curPj)) return { lang: code || "en", skipped: "user-modified-manifest", file: pjPath };
    }
    const userZhMd = path.join(pluginsDir, "zh-tool-summary", "rules", "AGENTS.md");
    const hasUserZh = code === "zh" && !isSymlink(path.join(pluginsDir, "zh-tool-summary"))
      && !isSymlink(path.join(pluginsDir, "zh-tool-summary", "rules")) && !isSymlink(userZhMd) && fs.existsSync(userZhMd);
    let mdPresent = false;
    try {
      const st = fs.lstatSync(mdPath);
      if (!st.isFile()) return { lang: code || "en", skipped: "non-regular", file: mdPath };
      curMd = fs.readFileSync(mdPath, "utf8");
      mdPresent = true;
    } catch (e) {
      if (e?.code !== "ENOENT") return { lang: code || "en", skipped: "read-error", file: mdPath };
    }
    if (!code || hasUserZh) {
      if (exists) {
        if (mdPresent && !KNOWN_TOOL_SUMMARY_CONTENTS.has(curMd)) return { lang: code || "en", skipped: "user-modified", file: mdPath };
        const ucb = isRealHome ? ucAppBegin() : null;
        if (mdPresent && KNOWN_TOOL_SUMMARY_CONTENTS.has(curMd)) { try { fs.unlinkSync(mdPath); } catch { /* 已移除则忽略 */ } }
        rmEmpty(rulesDir);
        let hasExtraEntries = false;
        try { hasExtraEntries = fs.readdirSync(pluginDir).some((n) => n !== "plugin.json"); } catch { hasExtraEntries = true; }
        if (!hasExtraEntries) {
          try { fs.unlinkSync(pjPath); } catch { /* 已移除则忽略 */ }
          rmEmpty(pluginDir);
        }
        if (ucb) ucAppWrote([pjRel, mdRel], ucb);
        return { lang: code || "en", removed: true, ...(hasUserZh ? { skipped: "user-zh-plugin" } : {}) };
      }
      return { lang: code || "en", changed: false, ...(hasUserZh ? { skipped: "user-zh-plugin" } : {}) };
    }
    if (mdPresent && !KNOWN_TOOL_SUMMARY_CONTENTS.has(curMd)) return { lang: code, skipped: "user-modified", file: mdPath };
    const wantMd = TOOL_SUMMARY_RULES[code];
    if (curPj === TOOL_SUMMARY_PLUGIN_JSON && curMd === wantMd) return { lang: code, changed: false, file: mdPath };
    const ucb = isRealHome ? ucAppBegin() : null;
    fs.mkdirSync(rulesDir, { recursive: true });
    if (curPj !== TOOL_SUMMARY_PLUGIN_JSON && !writeAtomic(pjPath, TOOL_SUMMARY_PLUGIN_JSON)) return { lang: code, error: "write plugin.json failed" };
    if (curMd !== wantMd && !writeAtomic(mdPath, wantMd)) return { lang: code, error: "write AGENTS.md failed" };
    if (ucb) ucAppWrote([pjRel, mdRel], ucb);
    return { lang: code, changed: true, file: mdPath };
  } catch (e) {
    log(`[agy] 同步工具说明插件失败: ${e.message}`);
    return { lang: code || "en", error: e.message };
  }
}

// ensureLoaderBin 已抽取至 ./loader-bin.mjs (L1)，本文件顶部 import 并原名 re-export 保持兼容。

export function agyEnv(o = {}) {
  const p = o.provider || PROVIDER;
  const key = keyOf(p);
  // sync:false = 只组装环境，不碰 ~/.gemini/antigravity-cli/settings.json。
  // 登录探针（login.mjs 的 authEnv）必须用它：只读操作不得删掉 API Key 模式的配置（A4）。
  // 真跑（run.mjs / caps.mjs）默认同步，切换厂商时 settings.json 跟着走。
  if (o.sync !== false) syncAgySettings(p, key);
  const basePath = PREFIX
    ? [process.env.CCAPP_BIN && path.join(process.env.CCAPP_BIN, "..", "pre"), path.join(PREFIX, "bin"), path.join(CFG.home, ".hachineo", "bin"), path.join(CFG.home, ".codnexture", "bin"), path.join(CFG.home, ".cccodroid", "bin"), process.env.CCAPP_BIN, "/system/bin", "/system/xbin"].filter(Boolean).join(":")
    : process.env.PATH;
  const loaderBin = ensureLoaderBin(process.env);
  const env = {
    ...process.env,
    HOME: CFG.home,
    TMPDIR: PREFIX ? (fs.mkdirSync(path.join(PREFIX, "tmp"), { recursive: true }), path.join(PREFIX, "tmp")) : CFG.home,
    TERMINFO_DIRS: PREFIX ? path.join(PREFIX, "share", "terminfo") : (process.env.TERMINFO_DIRS || ""),
    // 兼容旧版 ~/.cccodroid/bin，避免已存放的外部脚本解析不到
    PATH: loaderBin ? (basePath ? `${loaderBin}:${basePath}` : loaderBin) : basePath,
    CCAPP_PROVIDER: p.id || "antigravity", CCAPP_LANG: LAST_LANG,
    CCAPP_RUN: "1", NO_COLOR: "1",
    // 禁用 agy 内置后台自更新（auto_updater.go 严格校验 == "true"，填 "1" 无效；且不认 CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC）：
    // 否则 agy 会在对话期间原地覆写 realpath(current/agy)，导致版本目录名与真实二进制脱节、破坏 manifest.json sha256 封签，
    // 且无视用户的「关闭自动更新」与「固定版本」设置。
    AGY_CLI_DISABLE_AUTO_UPDATE: "true",
    // Android 无桌面 org.freedesktop.secrets 服务：$PREFIX/bin 在 PATH 中时，若此变量为空，agy (go-keyring / auth_store.go)
    // 每次启动都会经 dbus-launch 派生孤儿 dbus-daemon --syslog --fork 进程后再回退 plugin-secrets.json。
    DBUS_SESSION_BUS_ADDRESS: process.env.DBUS_SESSION_BUS_ADDRESS || "unix:path=/nonexistent",
  };
  if (loaderBin) {
    env.CCAPP_LOADER_BIN = loaderBin;
    env.CCAPP_SHELL = env.CCAPP_SHELL || (PREFIX ? path.join(PREFIX, "bin", "bash") : SYS_SH);
    env.SHELL = path.join(loaderBin, "bash");
  }
  if (PREFIX && fs.existsSync(path.join(PREFIX, "etc", "tls", "cert.pem"))) {
    env.SSL_CERT_FILE = env.SSL_CERT_FILE || path.join(PREFIX, "etc", "tls", "cert.pem");
  }
  delete env.CCAPP_TOKEN_FILE;
  delete env.CCAPP_PROTOCOL;
  delete env.CCAPP_MANAGED_PLUGINS_VER;
  delete env.CCAPP_OPENAI_ALLOW_WORKFLOW;
  delete env.GEMINI_API_KEY;
  delete env.GOOGLE_GEMINI_BASE_URL;
  delete env.AGY_ADC_AUTH;
  delete env.AGY_CLI_AUTO_COMPACT_OVERRIDE;
  if (p?.protocol === "openai") {
    // OpenAI 兼容接口：agy 只拿到本机转发层的一次性密钥和回环地址，上游 Key 不进 agy 环境。
    // 按 (model, effort) 取对应的本机密钥；入口没起好时什么都不注入（调用方负责先 ensure），agy 会按未配置处理。
    const ing = proxyPort().ingressFor(p, o.effort || "", o.model || "");
    if (ing) {
      env.GEMINI_API_KEY = ing.key;
      env.GOOGLE_GEMINI_BASE_URL = ing.url;
    }
    // 抑制 agy 默认 8 次指数退避重试风暴（允许 extraEnv 覆盖）
    if (!String(env.AGY_CLI_MODEL_API_MAX_RETRIES || "").trim()) {
      env.AGY_CLI_MODEL_API_MAX_RETRIES = "3";
    }
  } else if (isGeminiApiKey(p, key)) {
    // 只有 Gemini 协议才注入 GEMINI_API_KEY：明确声明 protocol:"gemini" 或
    // authStyle/authType 为 gemini-api-key 时按 Gemini 方式受控注入。
    env.GEMINI_API_KEY = key;
    if (p.baseUrl && !/^https:\/\/generativelanguage\.googleapis\.com\/?$/i.test(p.baseUrl)) {
      env.GOOGLE_GEMINI_BASE_URL = p.baseUrl;
    }
  }
  // C-05：合入厂商配置的 extraEnv（与 claudeEnv 同口径过滤敏感内部变量，不许覆盖密钥/端点/加载器/自更新锁变量）
  for (const [k, v] of Object.entries(p.extraEnv || {})) {
    if (/^[A-Z_][A-Z0-9_]*$/.test(k) && !EXTRA_ENV_DENY.test(k) && !/^(GEMINI_API_KEY|GOOGLE_GEMINI_BASE_URL|AGY_ADC_AUTH|AGY_CLI_DISABLE_AUTO_UPDATE|AGY_CLI_AUTO_COMPACT_OVERRIDE)$/.test(k)) {
      env[k] = String(v);
    }
  }
  sealEnv(env);
  delete env.CCAPP_TOKEN_FILE;
  return env;
}
