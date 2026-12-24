// ─────────────────────────────────────────────────────────────────────
//  codex-client.mjs —— Codex app-server 双向 stdio JSONL 客户端（L1）
//
//  严格遵守 Phase 0 真机铁律：
//    · 全程省略 "jsonrpc": "2.0"
//    · 全程保持 stdin 打开（#56370），仅在显式 close() 优雅关停时 end()
//    · 握手声明 capabilities: { experimentalApi: true, requiredHumanApproval: true,
//        mcpServerOpenaiFormElicitation: true,
//        optOutNotificationMethods: ["codex/event/*", "rawResponseItem/*"] }
//    · 探活仅用 process.kill(pid, 0)，严禁 fs.existsSync("/proc/" + pid)
//    · thread/revert 强制校验 beforeTurnId（拒绝误传 turnId）
//    · initialize 超时（默认 15s）或 SQLite WAL/SHM 损坏触发受控单次自愈重试（#36189）
// ─────────────────────────────────────────────────────────────────────
import { spawn } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { CFG, log } from "./config.mjs";
import { buildHardenedGitEnv, redactSecrets } from "./codex-guard.mjs";
import { resolveCodexGeneration } from "./install-codex-seal.mjs";
import { applyLoaderBinEnv } from "./loader-bin.mjs";

export const CODEX_PROTOCOL_VERSION = "v2";
// 上游 app-server/src/transport.rs:68 使用 exact HashSet 匹配通知名（不支持 * 通配），列出精确高频冗余事件名
export const DEFAULT_OPT_OUT_NOTIFICATIONS = Object.freeze([
  "rawResponseItem/completed",
  "codex/event/raw_response_item",
  "codex/event/agent_message_delta",
  "codex/event/agent_reasoning_delta",
  "codex/event/agent_reasoning_raw_content_delta",
  "codex/event/exec_command_output_delta",
  "codex/event/token_count",
]);
export const DEFAULT_RPC_TIMEOUT_MS = 30_000;
export const DEFAULT_INIT_TIMEOUT_MS = 15_000;
export const DEFAULT_KILL_GRACE_MS = 3_000;
export const DEFAULT_WAL_MAX_BYTES = 64 * 1024 * 1024;
export const MAX_LINE_BUFFER_BYTES = 64 * 1024 * 1024;
const MAX_STDERR_CHARS = 32 * 1024;
const SQLITE_TRANSIENT_RE = /database is locked|\bbusy\b|sqlite_busy|sqlite_locked/i;

/** Android 17 hidepid=invisible 下安全探活（仅用 kill(pid, 0)，绝不读 /proc/<pid>） */
export function isPidAlive(pid) {
  const n = Number(pid);
  if (!Number.isInteger(n) || n <= 1) return false;
  try { process.kill(n, 0); return true; }
  catch (err) { return err?.code === "EPERM"; }
}

/** 只读体检 CODEX_SQLITE_HOME（严禁删除或改名任何 WAL/SHM/state_*.sqlite，避免丢弃未 checkpoint 提交数据） */
export function inspectAndHealSqliteHome(sqliteHome, {
  walMaxBytes = DEFAULT_WAL_MAX_BYTES,
} = {}) {
  const dir = typeof sqliteHome === "string" && sqliteHome.trim() ? path.resolve(sqliteHome) : "";
  if (!dir) return { healed: false, actions: [], diagnostics: [] };
  let ents;
  try { ents = fs.readdirSync(dir, { withFileTypes: true }); }
  catch { /* SQLite 目录尚未创建或不可读时跳过 */ return { healed: false, actions: [], diagnostics: [] }; }

  const diagnostics = [];
  for (const ent of ents) {
    if (ent.isSymbolicLink() || !ent.isFile()) continue;
    const name = ent.name;
    if (name.includes(".corrupt.") || name.includes(".stale.")) continue;
    const fp = path.join(dir, name);
    try {
      const st = fs.lstatSync(fp);
      if (name.endsWith("-shm")) diagnostics.push({ type: "shm", file: name, bytes: st.size });
      else if (name.endsWith("-wal")) diagnostics.push({ type: "wal", file: name, bytes: st.size, oversized: st.size > walMaxBytes });
      else if (/^state_\d+\.sqlite$/.test(name)) diagnostics.push({ type: "db", file: name, bytes: st.size });
    } catch { /* 读取只读诊断文件状态失败跳过 */ }
  }
  return { healed: false, actions: [], diagnostics };
}

function isSqliteTransientBusy(err, stderrText) {
  const combined = `${err?.message || ""} ${stderrText || ""}`;
  return SQLITE_TRANSIENT_RE.test(combined);
}

/** 解析 codex app-server 启动规范（支持注入 spawnSpec、CCAPP_STATIC_RUN 及 linker64 沙盒通道） */
export function resolveCodexSpawnSpec({
  spawnSpec = null,
  codexBin = "",
  staticRun = "",
  viaLinker = process.env.CCAPP_STATIC_RUN_VIA_LINKER === "1",
  linkerPath = "/system/bin/linker64",
  extraArgs = [],
  codexHome = "",
  codexSqliteHome = "",
  runId = "",
  shell = "",
  env = null,
  trusted = false,
  setExpectedPpid = true,
} = {}) {
  const baseEnv = buildHardenedGitEnv({ ...process.env, ...(env || {}) }, { trusted: Boolean(trusted) });
  if (!env || !Object.prototype.hasOwnProperty.call(env, "CCAPP_RUN")) baseEnv.CCAPP_RUN = "1";
  if (codexHome) baseEnv.CODEX_HOME = codexHome;
  if (codexSqliteHome) baseEnv.CODEX_SQLITE_HOME = codexSqliteHome;
  if (runId) baseEnv.CCAPP_RUN_ID = String(runId);
  applyLoaderBinEnv(baseEnv, { preserveExplicitShell: Boolean(shell) });
  if (shell) baseEnv.SHELL = shell;
  else if (!baseEnv.SHELL) baseEnv.SHELL = "/system/bin/sh";

  if (spawnSpec && typeof spawnSpec === "object" && spawnSpec.command) {
    const merged = { ...baseEnv, ...(spawnSpec.env || {}) };
    if (spawnSpec.env && (spawnSpec.env.CCAPP_EXEC || spawnSpec.env.CCAPP_LOADER_BIN || spawnSpec.env.CCAPP_LOADER_RUN)) {
      applyLoaderBinEnv(merged, { preserveExplicitShell: Boolean(shell || spawnSpec.env?.SHELL) });
    }
    return {
      command: String(spawnSpec.command),
      args: Array.isArray(spawnSpec.args) ? spawnSpec.args.map(String) : [],
      env: merged,
    };
  }

  let bin = String(codexBin || "").trim();
  if (!bin) {
    const gen = resolveCodexGeneration({ home: baseEnv.CCAPP_HOME || CFG.home });
    if (gen.source === "generation") bin = gen.binaryPath;
    else if (gen.corruptPointer) bin = "";
    else bin = String(baseEnv.CCAPP_CODEX_BIN || baseEnv.CCAPP_CODEX || gen.binaryPath || path.join(CFG.home, ".codnexture", "bin", "codex"));
  }
  const execMode = String(baseEnv.CCAPP_EXEC || "").trim();
  const loader = String(staticRun || (execMode === "direct" ? "" : (baseEnv.CCAPP_STATIC_RUN || "")) || "");
  const tailArgs = ["app-server", "--stdio", ...(Array.isArray(extraArgs) ? extraArgs.map(String) : [])];

  if (loader) {
    if (setExpectedPpid) baseEnv.CCAPP_EXPECTED_PPID = String(process.pid);
    // 默认 fail-closed 开启 PR_SET_DUMPABLE=0（绝不意外继承宿主调试环境的 CCAPP_NODUMP=0）
    if (!env || !Object.prototype.hasOwnProperty.call(env, "CCAPP_NODUMP")) baseEnv.CCAPP_NODUMP = "1";
    const execArgs = ["--ccapp-static-exec", bin, "--", "codex", ...tailArgs];
    if (viaLinker) {
      return { command: String(linkerPath || "/system/bin/linker64"), args: [loader, ...execArgs], env: baseEnv };
    }
    return { command: loader, args: execArgs, env: baseEnv };
  }
  return { command: bin, args: tailArgs, env: baseEnv };
}

/** 创建双向 JSONL stdio Codex 客户端 */
export function createCodexClient({
  spawnSpec = null, codexBin = "", staticRun = "",
  viaLinker = process.env.CCAPP_STATIC_RUN_VIA_LINKER === "1", linkerPath = "/system/bin/linker64",
  extraArgs = [], cwd = CFG.workspace, codexHome = "", codexSqliteHome = "",
  runId = "", shell = "", env = null, trusted = false, setExpectedPpid = true,
  initTimeoutMs = DEFAULT_INIT_TIMEOUT_MS, rpcTimeoutMs = DEFAULT_RPC_TIMEOUT_MS,
  walSelfHeal = true, walMaxBytes = DEFAULT_WAL_MAX_BYTES, maxLineBufferBytes = MAX_LINE_BUFFER_BYTES,
  canMutateSqliteHome = null,
  onNotification = null, onRequest = null, onStderr = null, onClose = null, onExit = null,
} = {}) {
  const makeCodexError = (code, msg) => Object.assign(new Error(msg), { code });
  const sqliteMutationAllowed = () => (typeof canMutateSqliteHome === "function" && Boolean(canMutateSqliteHome()));
  const spec = resolveCodexSpawnSpec({
    spawnSpec, codexBin, staticRun, viaLinker, linkerPath, extraArgs,
    codexHome, codexSqliteHome, runId, shell, env, trusted, setExpectedPpid,
  });
  const effectiveSqliteHome = codexSqliteHome || spec.env?.CODEX_SQLITE_HOME || "";
  const defaultInitTimeout = Math.max(100, Number(initTimeoutMs) || DEFAULT_INIT_TIMEOUT_MS);
  const defaultRpcTimeout = Math.max(100, Number(rpcTimeoutMs) || DEFAULT_RPC_TIMEOUT_MS);
  const maxLineBytes = Math.max(1024, Number(maxLineBufferBytes) || MAX_LINE_BUFFER_BYTES);

  let child = null, handlers = { onNotification, onRequest, onStderr, onClose };
  const exitListeners = new Set(typeof onExit === "function" ? [onExit] : []), notifListeners = new Set();
  const pending = new Map(), healHistory = [];
  let nextId = 1, closed = false, exited = false, explicitlyClosed = false, initInProgress = false, initHealAttempted = false;
  let initialized = false, initResult = null, stdoutChunks = [], stdoutBytes = 0, droppingOversizedLine = false, stderrText = "";
  let termTimer = null, killTimer = null;

  const isGroupAlive = (pid) => {
    const n = Number(pid);
    if (!Number.isInteger(n) || n <= 1) return false;
    try { process.kill(-n, 0); return true; }
    catch (err) { /* ESRCH 表示整个进程组均已退出 */ return err?.code === "EPERM" || isPidAlive(n); }
  };

  const killGroupOf = (proc, sig) => {
    if (!proc) return;
    const pid = proc.pid;
    if (Number.isInteger(pid) && pid > 1) {
      try { process.kill(-pid, sig); return; }
      catch (err) { /* ESRCH 表示进程组已不存在；其他错误回退杀单进程 */ if (err?.code === "ESRCH") return; }
    }
    try { proc.kill(sig); } catch { /* 进程已退出时忽略信号错误 */ }
  };

  const forceKillAndWait = (proc, waitMs = 300) => {
    if (!proc) return Promise.resolve();
    try { proc.stdin?.destroy(); } catch { /* 销毁卡死进程 stdin 忽略 */ }
    if (proc.exitCode !== null || proc.signalCode !== null) return Promise.resolve();
    return new Promise((resolve) => {
      let settled = false;
      const done = () => { if (!settled) { settled = true; clearTimeout(t); resolve(); } };
      const t = setTimeout(done, Math.max(50, waitMs));
      t.unref?.();
      proc.once("exit", done);
      proc.once("close", done);
      killGroupOf(proc, "SIGKILL");
    });
  };

  const clearKillTimers = () => {
    if (termTimer) { clearTimeout(termTimer); termTimer = null; }
    if (killTimer) { clearTimeout(killTimer); killTimer = null; }
  };

  const rejectAllPending = (reason) => {
    for (const [id, entry] of pending) {
      clearTimeout(entry.timer);
      entry.reject(reason);
      pending.delete(id);
    }
  };

  const writeRaw = (obj) => {
    if (closed || !child || !child.stdin || child.stdin.destroyed || child.stdin.writableEnded) {
      throw Object.assign(new Error("codex client stdin is closed"), { code: "CODEX_CLIENT_CLOSED" });
    }
    // 铁律：严禁输出 "jsonrpc": "2.0"
    const payload = { ...obj };
    if ("jsonrpc" in payload) delete payload.jsonrpc;
    child.stdin.write(JSON.stringify(payload) + "\n");
  };

  const handleServerRequest = async (msg) => {
    const id = msg.id;
    const method = String(msg.method || "");
    const params = msg.params ?? {};
    if (typeof handlers.onRequest !== "function") {
      try { writeRaw({ id, error: { code: -32601, message: `Unhandled server request: ${method}` } }); }
      catch { /* 客户端已关闭时忽略回包失败 */ }
      return;
    }
    try {
      const result = await handlers.onRequest(method, params, id);
      if (closed) return;
      if (result === undefined) {
        writeRaw({ id, error: { code: -32601, message: `Unhandled server request: ${method}` } });
      } else if (result && typeof result === "object" && result.__rpcError) {
        writeRaw({ id, error: { code: Number(result.code) || -32000, message: String(result.message || "Request rejected") } });
      } else {
        writeRaw({ id, result });
      }
    } catch (err) {
      if (closed) return;
      try {
        writeRaw({ id, error: { code: Number(err?.code) || -32000, message: String(err?.message || err || "Handler error") } });
      } catch { /* 回写错误期间管道断开可忽略 */ }
    }
  };

  const processLine = (rawLine) => {
    const line = rawLine.trim();
    if (!line) return;
    let msg;
    try { msg = JSON.parse(line); }
    catch {
      log(`[codex-client] 忽略非 JSON 输出: ${redactSecrets(line).slice(0, 160)}`);
      return;
    }
    if (!msg || typeof msg !== "object") return;

    if (msg.id !== undefined && typeof msg.method === "string") {
      handleServerRequest(msg);
      return;
    }
    if (msg.id !== undefined) {
      const entry = pending.get(msg.id);
      if (!entry) return;
      pending.delete(msg.id);
      clearTimeout(entry.timer);
      if (msg.error) {
        const err = Object.assign(
          new Error(String(msg.error.message || JSON.stringify(msg.error))),
          { code: msg.error.code ?? -32000, data: msg.error.data, rpcError: msg.error },
        );
        entry.reject(err);
      } else {
        entry.resolve(msg.result);
      }
      return;
    }
    if (typeof msg.method === "string") {
      const params = msg.params ?? {};
      try { handlers.onNotification?.(msg.method, params, msg); }
      catch (err) { log(`[codex-client] 通知处理异常 (${msg.method}): ${err?.message || err}`); }
      for (const fn of [...notifListeners]) { try { fn(msg.method, params, msg); } catch { /* 附加通知监听异常可忽略 */ } }
    }
  };

  const handleOversizedFrame = (byteLen) => {
    log(`[codex-client] stdout 单帧超限 (${byteLen} > ${maxLineBytes} bytes)，丢弃至换行边界并广播 lane fault`);
    const err = Object.assign(
      new Error(`codex stdout frame exceeded ${maxLineBytes} bytes (${byteLen} bytes)`),
      { code: "CODEX_FRAME_TOO_LARGE", limitBytes: maxLineBytes, observedBytes: byteLen },
    );
    rejectAllPending(err);
    const faultParams = { code: "CODEX_FRAME_TOO_LARGE", message: err.message, limitBytes: maxLineBytes, observedBytes: byteLen };
    try { handlers.onNotification?.("codex/laneFault", faultParams, { method: "codex/laneFault", params: faultParams }); } catch { /* lane fault 通知异常忽略 */ }
    for (const fn of [...notifListeners]) { try { fn("codex/laneFault", faultParams, { method: "codex/laneFault", params: faultParams }); } catch { /* 附加监听异常忽略 */ } }
  };

  const sweepGroupOrphans = (proc) => {
    if (!proc || !isGroupAlive(proc.pid)) return;
    killGroupOf(proc, "SIGTERM");
    const orphanKill = setTimeout(() => {
      if (isGroupAlive(proc.pid)) killGroupOf(proc, "SIGKILL");
    }, 300);
    orphanKill.unref?.();
  };

  const finishClosed = (code, signal, err = null, proc = child) => {
    clearKillTimers();
    stdoutChunks = []; stdoutBytes = 0;
    const alreadyExited = exited;
    closed = true;
    exited = true;
    const reason = err || Object.assign(new Error(`codex app-server exited (code=${code}, signal=${signal})`), { code: "CODEX_EXITED", exitCode: code, signal });
    rejectAllPending(reason);
    sweepGroupOrphans(proc);
    if (!alreadyExited || err) {
      const payload = { code, signal, error: err };
      try { handlers.onClose?.(payload); } catch { /* 关闭回调异常可忽略 */ }
      for (const fn of [...exitListeners]) {
        try { fn(payload); } catch { /* 持久退出监听异常可忽略 */ }
      }
    }
  };

  const attachProcess = () => {
    stdoutChunks = []; stdoutBytes = 0;
    droppingOversizedLine = false;
    stderrText = "";
    const proc = spawn(spec.command, spec.args, {
      cwd: cwd || CFG.workspace,
      env: spec.env,
      stdio: ["pipe", "pipe", "pipe"],
      detached: true,
    });
    child = proc;

    proc.stdout?.setEncoding("utf8");
    proc.stdout?.on("data", (chunk) => {
      if (proc !== child) return;
      const data = String(chunk || "");
      for (let pos = 0; pos < data.length;) {
        if (droppingOversizedLine) {
          const nl = data.indexOf("\n", pos);
          if (nl < 0) return;
          droppingOversizedLine = false; pos = nl + 1; continue;
        }
        const nl = data.indexOf("\n", pos);
        if (nl < 0) {
          const tail = pos === 0 ? data : data.slice(pos), total = stdoutBytes + Buffer.byteLength(tail, "utf8");
          if (total > maxLineBytes) { stdoutChunks = []; stdoutBytes = 0; droppingOversizedLine = true; handleOversizedFrame(total); }
          else { stdoutChunks.push(tail); stdoutBytes = total; }
          break;
        }
        const seg = data.slice(pos, nl), lineBytes = stdoutBytes + Buffer.byteLength(seg, "utf8");
        pos = nl + 1;
        if (lineBytes > maxLineBytes) { stdoutChunks = []; stdoutBytes = 0; handleOversizedFrame(lineBytes); continue; }
        let line = seg;
        if (stdoutChunks.length) { if (seg) stdoutChunks.push(seg); line = stdoutChunks.join(""); stdoutChunks = []; stdoutBytes = 0; }
        processLine(line);
      }
    });

    proc.stderr?.setEncoding("utf8");
    proc.stderr?.on("data", (chunk) => {
      if (proc !== child) return;
      const clean = redactSecrets(String(chunk || ""));
      stderrText = (stderrText + clean).slice(-MAX_STDERR_CHARS);
      try { handlers.onStderr?.(clean); } catch { /* stderr 回调异常不阻断进程监控 */ }
    });

    proc.stdin?.on("error", (err) => { if (proc === child && !closed) log(`[codex-client] stdin 异常: ${err?.code || err?.message || err}`); });
    proc.on("error", (err) => { if (proc === child) finishClosed(null, null, err, proc); });
    proc.on("exit", () => { if (proc === child) sweepGroupOrphans(proc); });
    proc.on("close", (code, signal) => {
      if (proc !== child) return;
      const reason = Object.assign(new Error(`codex app-server exited (code=${code}, signal=${signal})`), { code: "CODEX_EXITED", exitCode: code, signal });
      if (initInProgress && !initHealAttempted && walSelfHeal && !explicitlyClosed && effectiveSqliteHome && isSqliteTransientBusy(reason, stderrText)) {
        rejectAllPending(reason);
        sweepGroupOrphans(proc);
        return;
      }
      finishClosed(code, signal, null, proc);
    });
    return proc;
  };

  attachProcess();

  const request = (method, params = {}, timeoutMs = defaultRpcTimeout) => {
    if (closed) return Promise.reject(Object.assign(new Error(`codex client closed before ${method}`), { code: "CODEX_CLIENT_CLOSED" }));
    const id = nextId++;
    const ms = Math.max(100, Number(timeoutMs) || defaultRpcTimeout);
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        pending.delete(id);
        reject(Object.assign(new Error(`codex RPC timeout (${method}, ${ms}ms)`), { code: "CODEX_RPC_TIMEOUT", method }));
      }, ms);
      timer.unref?.();
      pending.set(id, { resolve, reject, timer, method });
      try {
        writeRaw({ id, method, params });
      } catch (err) {
        clearTimeout(timer);
        pending.delete(id);
        reject(err);
      }
    });
  };

  const notify = (method, params = {}) => {
    if (closed) return false;
    try { writeRaw({ method, params }); return true; }
    catch { /* 管道关闭时通知静默返回 false */ return false; }
  };

  const reply = (id, result = {}) => {
    if (closed) return false;
    try { writeRaw({ id, result }); return true; }
    catch { /* 管道关闭时回包静默返回 false */ return false; }
  };

  const initialize = async (capabilitiesOverride = {}, clientInfoOverride = {}, timeoutMs = defaultInitTimeout) => {
    const ms = Math.max(100, Number(timeoutMs) || defaultInitTimeout);
    const params = {
      clientInfo: {
        name: process.env.CCAPP_APP_NAME || "Codnexture",
        title: process.env.CCAPP_APP_NAME || "Codnexture",
        version: process.env.CCAPP_APP_VERSION || "0.1.0",
        ...clientInfoOverride,
      },
      capabilities: {
        experimentalApi: true,
        requiredHumanApproval: true,
        mcpServerOpenaiFormElicitation: true,
        optOutNotificationMethods: [...DEFAULT_OPT_OUT_NOTIFICATIONS],
        ...capabilitiesOverride,
      },
    };
    initInProgress = true;
    try {
      const res = await request("initialize", params, ms);
      notify("initialized", {});
      initialized = true;
      initResult = res;
      return res;
    } catch (err) {
      if (initHealAttempted || !walSelfHeal || explicitlyClosed || !effectiveSqliteHome || !isSqliteTransientBusy(err, stderrText)) {
        if (!closed && (!child || child.exitCode !== null || child.signalCode !== null)) finishClosed(child?.exitCode ?? null, child?.signalCode ?? null, err, child);
        throw err;
      }
      initHealAttempted = true;
      const errBrief = redactSecrets(String(err?.message || err?.code || "init_failed"));
      log(`[codex-client] initialize 遇到 SQLite 瞬态锁忙 (${err?.code || "ERR"}: ${errBrief.slice(0, 120)})，执行无损退避重试: ${effectiveSqliteHome}`);
      const hungProc = child;
      child = null;
      rejectAllPending(makeCodexError("CODEX_HEAL_RESPAWN", "codex client respawning after transient sqlite busy"));
      await forceKillAndWait(hungProc, 300);
      if (explicitlyClosed) throw makeCodexError("CODEX_CLIENT_CLOSED", "codex client closed during sqlite retry");

      const diag = inspectAndHealSqliteHome(effectiveSqliteHome, { walMaxBytes });
      healHistory.push({
        stage: "retry_transient_busy",
        trigger: err?.code || "SQLITE_BUSY",
        actions: [],
        diagnostics: diag.diagnostics,
        mutationAllowed: sqliteMutationAllowed(),
      });
      await new Promise((r) => { const t = setTimeout(r, 150); t.unref?.(); });
      if (explicitlyClosed) throw makeCodexError("CODEX_CLIENT_CLOSED", "codex client closed before respawn");

      closed = false;
      attachProcess();
      try {
        const res = await request("initialize", params, ms);
        notify("initialized", {});
        initialized = true;
        initResult = res;
        healHistory.push({ stage: "retry_succeeded", actions: [] });
        log(`[codex-client] SQLite 瞬态锁忙无损重试通过`);
        return res;
      } catch (retryErr) {
        healHistory.push({ stage: "retry_failed_preserved", actions: [] });
        log(`[codex-client] SQLite 重试仍失败，已保留全部状态库与 WAL 原文件未做删改`);
        finishClosed(null, null, retryErr, child);
        throw retryErr;
      }
    } finally {
      initInProgress = false;
    }
  };

  const close = ({ graceMs = DEFAULT_KILL_GRACE_MS, immediate = false } = {}) => {
    explicitlyClosed = true;
    const proc = child;
    if (exited) return;
    closed = true;
    rejectAllPending(Object.assign(new Error("codex client closed"), { code: "CODEX_CLIENT_CLOSED" }));
    clearKillTimers();
    if (!proc || !isGroupAlive(proc.pid)) { finishClosed(proc?.exitCode ?? null, proc?.signalCode ?? null, null, proc); return; }
    if (immediate) {
      try { proc.stdin?.destroy(); } catch { /* 销毁 stdin 失败可忽略 */ }
      killGroupOf(proc, "SIGKILL");
      return;
    }
    try {
      if (proc.stdin && !proc.stdin.destroyed && !proc.stdin.writableEnded) proc.stdin.end();
    } catch { /* 关闭 stdin 失败可忽略 */ }
    const waitMs = Math.max(0, Number(graceMs) || 0);
    termTimer = setTimeout(() => {
      termTimer = null;
      if (!isGroupAlive(proc.pid)) return;
      killGroupOf(proc, "SIGTERM");
      killTimer = setTimeout(() => {
        killTimer = null;
        if (isGroupAlive(proc.pid)) killGroupOf(proc, "SIGKILL");
      }, 1500);
      killTimer.unref?.();
    }, waitMs);
    termTimer.unref?.();
  };

  const threadRevert = (params = {}, timeoutMs) => {
    if (!params || typeof params !== "object") throw new TypeError("thread/revert params must be an object");
    if (typeof params.threadId !== "string" || !params.threadId.trim()) throw new TypeError("thread/revert requires non-empty threadId");
    if (typeof params.beforeTurnId !== "string" || !params.beforeTurnId.trim()) {
      throw new TypeError("thread/revert requires non-empty beforeTurnId (do not pass turnId)");
    }
    return request("thread/revert", { threadId: params.threadId, beforeTurnId: params.beforeTurnId }, timeoutMs);
  };

  return {
    get child() { return child; },
    get pid() { return child?.pid ?? null; },
    get closed() { return closed; },
    get exited() { return exited; },
    get initialized() { return initialized; },
    get initResult() { return initResult; },
    get stderr() { return stderrText; },
    get pendingCount() { return pending.size; },
    get healHistory() { return [...healHistory]; },
    isAlive: () => !closed && Boolean(child) && child.exitCode === null && child.signalCode === null && isPidAlive(child.pid),
    isProcessAlive: () => !exited && Boolean(child) && child.exitCode === null && child.signalCode === null && isPidAlive(child.pid),
    getHandlers() { return { ...handlers }; },
    setHandlers(next = {}) { handlers = { ...handlers, ...next }; },
    onExit(fn) { if (typeof fn !== "function") return () => {}; exitListeners.add(fn); return () => { exitListeners.delete(fn); }; },
    addNotificationListener(fn) { if (typeof fn !== "function") return () => {}; notifListeners.add(fn); return () => { notifListeners.delete(fn); }; },
    request, notify, reply, initialize, close,
    threadStart: (params = {}, t) => request("thread/start", params, t),
    threadResume: (params = {}, t) => request("thread/resume", params, t),
    threadFork: (params = {}, t) => request("thread/fork", params, t),
    threadList: (params = {}, t) => request("thread/list", params, t),
    threadRevert,
    threadTurnsList: (params = {}, t) => request("thread/turns/list", params, t),
    threadItemsList: (params = {}, t) => request("thread/items/list", params, t),
    threadCompact: (params = {}, t) => request("thread/compact/start", params, t),
    threadArchive: (params = {}, t) => request("thread/archive", params, t),
    turnStart: (params = {}, t) => request("turn/start", params, t),
    turnSteer: (params = {}, t) => request("turn/steer", params, t),
    turnInterrupt: (params = {}, t) => request("turn/interrupt", params, t),
    readRateLimits: (params = {}, t) => request("account/rateLimits/read", params, t),
    readUsage: (params = null, t) => request("account/usage/read", params, t),
    accountRead: (params = {}, t) => request("account/read", params, t),
    accountLoginStart: (params = {}, t) => request("account/login/start", params, t),
    accountLoginCancel: (params = {}, t) => request("account/login/cancel", params, t),
    accountLogout: (params = {}, t) => request("account/logout", params, t),
    modelList: (params = {}, t) => request("model/list", params, t),
  };
}
