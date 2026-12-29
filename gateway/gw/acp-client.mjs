// ─────────────────────────────────────────────────────────────────────
//  acp-client.mjs —— ACP JSON-RPC 2.0 客户端传输、进程组终止与池键指纹
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import crypto from "node:crypto";
import readline from "node:readline";
import { spawn } from "node:child_process";
import { log } from "./config.mjs";
import { isChildKeyAliveFallback, listDescendantPids, readProcStartTicks } from "./acp-proc.mjs";

export const ACP_PROTOCOL_VERSION = 1;

/** session/prompt 的默认无活动假死超时：不传硬 timeoutMs 时不再无限等待（B12），也不一刀切误杀超 30 分钟的活跃长任务。
 *  仅当流式收到 JSON-RPC 消息（session/update、反向权限请求）或处于用户权限审批等待期时自动滑窗续期
 *  （不把后台 Go runtime GC/心跳 CPU 计入续期，避免真假死被架空），并设总墙钟兜底上限 ACP_MAX_PROMPT_TIMEOUT_MS。 */
export const ACP_DEFAULT_PROMPT_TIMEOUT_MS = Number(process.env.CCAPP_ACP_PROMPT_TIMEOUT_MS) > 0
  ? Number(process.env.CCAPP_ACP_PROMPT_TIMEOUT_MS)
  : 30 * 60 * 1000;
export const ACP_MAX_PROMPT_TIMEOUT_MS = Number(process.env.CCAPP_ACP_MAX_PROMPT_TIMEOUT_MS) > 0
  ? Number(process.env.CCAPP_ACP_MAX_PROMPT_TIMEOUT_MS)
  : 6 * 3600 * 1000;

/** 常驻 ACP 进程的收尾（MIG-19）：先摘下 /proc 整棵子孙树（覆盖 setsid / 独立进程组的后台 shell 命令），
 *  再 SIGTERM 整组与全部子孙；宽限期后经 startTicks 复核仍存活的节点补 SIGKILL，防止孤儿残留且杜绝 PID 复用误杀。 */
export const ACP_KILL_GRACE_MS = 3000;
export function killAcpChild(child, graceMs = ACP_KILL_GRACE_MS) {
  if (!child || !child.pid) return;
  const descPids = listDescendantPids(child.pid);
  const descSnap = descPids.map((p) => {
    const ticks = readProcStartTicks(p);
    return { pid: p, key: ticks ? `${p}:${ticks}` : `${p}:hidden` };
  });
  const killGroup = (sig) => {
    try { process.kill(-child.pid, sig); return true; }
    catch { try { child.kill(sig); } catch { /* 进程组与主进程均已退出（ESRCH） */ } return false; }
  };
  const killPidAndGroup = (p, sig) => {
    try { process.kill(-p, sig); } catch { /* 子孙进程组可能不存在或已退出 */ }
    try { process.kill(p, sig); } catch { /* 子孙进程可能已提前退出（ESRCH） */ }
  };
  if (graceMs <= 0) {
    killGroup("SIGKILL");
    for (const d of descSnap) killPidAndGroup(d.pid, "SIGKILL");
    return;
  }
  killGroup("SIGTERM");
  for (const d of descSnap) killPidAndGroup(d.pid, "SIGTERM");
  const t = setTimeout(() => {
    if (child.exitCode === null && child.signalCode == null) killGroup("SIGKILL");
    for (const d of descSnap) {
      if (isChildKeyAliveFallback(d.key)) killPidAndGroup(d.pid, "SIGKILL");
    }
  }, graceMs);
  t.unref?.();
}

/** 进程销毁/关闭/崩溃时对称收口该常驻条目的全部在跑子代理与后台任务，写联络簿并刷空前端 acpBg（P1-1） */

/**
 * 创建并管理一个 `agy acp` JSON-RPC 2.0 客户端连接。
 * @param {object} opts
 * @param {string} opts.bin - agy 可执行文件路径
 * @param {string[]} [opts.args] - 额外参数（默认 ["acp"]）
 * @param {string} opts.cwd - 工作目录（绝对路径）
 * @param {object} opts.env - 子进程环境变量
 * @param {(method: string, params: any) => void} [opts.onNotification]
 * @param {(method: string, params: any) => Promise<any>} [opts.onRequest]
 * @param {(line: string) => void} [opts.onStderr]
 */
export function createAcpClient({ bin, args = ["acp"], cwd, env, onNotification, onRequest, onStderr, onClose }) {
  const childEnv = {
    ...(env || process.env),
    AGY_CLI_DISABLE_AUTO_UPDATE: "true",
    DBUS_SESSION_BUS_ADDRESS: (env || process.env).DBUS_SESSION_BUS_ADDRESS || "unix:path=/nonexistent",
  };
  const child = spawn(bin, args, {
    cwd,
    env: childEnv,
    stdio: ["pipe", "pipe", "pipe"],
    detached: true,
  });

  const handlers = { onNotification, onRequest, onStderr, onClose };
  let nextId = 1;
  const pending = new Map(); // id -> { resolve, reject, timer }
  let closed = false;
  let stderrTail = "";

  const rejectAll = (err) => {
    for (const [id, p] of pending) {
      clearTimeout(p.timer);
      p.reject(err);
      pending.delete(id);
    }
  };

  child.stdin.on("error", () => {});
  child.stderr.setEncoding("utf8");
  child.stderr.on("data", (chunk) => {
    const s = String(chunk);
    stderrTail = (stderrTail + s).slice(-4096);
    handlers.onStderr?.(s);
  });

  // ACP 要求 NDJSON，但 agent 可能吐多行 pretty-JSON：解析失败的行先缓冲，
  // 括号平衡后再拼起来解析；拼不出的才丢弃，并把完整内容记进诊断日志（MIG-23）。
  let jsonBuf = "";
  const JSON_BUF_MAX = 1 << 20;
  // 括号深度（跳过字符串内与转义字符）：>0 说明这段 JSON 还没收完
  const jsonDepth = (s) => {
    let depth = 0, inStr = false, esc = false;
    for (const ch of s) {
      if (inStr) { if (esc) esc = false; else if (ch === "\\") esc = true; else if (ch === '"') inStr = false; continue; }
      if (ch === '"') inStr = true;
      else if (ch === "{" || ch === "[") depth++;
      else if (ch === "}" || ch === "]") depth--;
    }
    return depth;
  };
  const tryParseJson = (s) => { try { return JSON.parse(s); } catch { return undefined; } };
  const handleJsonLine = (line) => {
    const t = line.trim();
    if (!t) return undefined;
    let msg = tryParseJson(t);
    if (msg !== undefined) { jsonBuf = ""; return msg; }
    if (jsonBuf) {
      // 上一段没拼完、新行自己却是完整 JSON：旧缓冲已是死内容，记下来再处理新行
      const staled = jsonBuf;
      jsonBuf = "";
      const alone = tryParseJson(t);
      if (alone !== undefined) {
        log(`[acp] 丢弃的非 JSON stdout 内容: ${staled}`);
        return alone;
      }
      jsonBuf = staled;
    }
    const candidate = jsonBuf ? jsonBuf + "\n" + t : t;
    if (jsonDepth(candidate) > 0) {
      if (candidate.length > JSON_BUF_MAX) {
        log(`[acp] 非 JSON stdout 内容超长（${candidate.length} 字节），丢弃: ${candidate}`);
        jsonBuf = "";
        return undefined;
      }
      jsonBuf = candidate;
      return undefined;
    }
    msg = tryParseJson(candidate);
    if (msg !== undefined) { jsonBuf = ""; return msg; }
    log(`[acp] 非 JSON stdout 行: ${candidate}`);
    jsonBuf = "";
    return undefined;
  };

  const rl = readline.createInterface({ input: child.stdout, crlfDelay: Infinity });
  rl.on("line", (line) => {
    const msg = handleJsonLine(line);
    if (msg === undefined || msg === null) return;
    // 1. 对我们请求的响应
    if (msg.id !== undefined && (Object.prototype.hasOwnProperty.call(msg, "result") || Object.prototype.hasOwnProperty.call(msg, "error"))) {
      const p = pending.get(msg.id);
      if (!p) return;
      pending.delete(msg.id);
      clearTimeout(p.timer);
      if (msg.error) {
        const e = new Error(msg.error.message || `ACP error ${msg.error.code}`);
        e.code = msg.error.code;
        e.data = msg.error.data;
        p.reject(e);
      } else {
        p.resolve(msg.result);
      }
      return;
    }
    // 2. Agent 反向请求（如 session/request_permission）
    if (msg.id !== undefined && typeof msg.method === "string") {
      for (const p of pending.values()) p.touch?.();
      Promise.resolve()
        .then(() => (handlers.onRequest ? handlers.onRequest(msg.method, msg.params || {}) : Promise.reject(new Error(`Unsupported client method: ${msg.method}`))))
        .then((result) => writeMsg({ jsonrpc: "2.0", id: msg.id, result }))
        .catch((err) => writeMsg({ jsonrpc: "2.0", id: msg.id, error: { code: err?.code || -32603, message: String(err?.message || err) } }));
      return;
    }
    // 3. Agent 通知（如 session/update）
    if (typeof msg.method === "string") {
      for (const p of pending.values()) p.touch?.();
      try { handlers.onNotification?.(msg.method, msg.params || {}); } catch (e) { log(`[acp] 通知处理异常: ${e.message}`); }
    }
  });

  let closeDelivered = false;
  let exitGraceTimer = null;
  const deliverClose = (code, signal) => {
    if (closeDelivered) return;
    closeDelivered = true;
    closed = true;
    if (exitGraceTimer) { clearTimeout(exitGraceTimer); exitGraceTimer = null; }
    if (jsonBuf) { log(`[acp] 进程退出时仍有未拼完的 stdout 内容: ${jsonBuf}`); jsonBuf = ""; }
    try { rl.close(); } catch { /* readline 接口已关闭 */ }
    rejectAll(new Error(signal ? `agy acp terminated by ${signal}` : `agy acp exited with code ${code}`));
    try { handlers.onClose?.(code, signal); } catch (e) { log(`[acp] onClose 回调异常：${e?.message || e}`); }
  };
  child.on("error", (err) => {
    closed = true;
    if (exitGraceTimer) { clearTimeout(exitGraceTimer); exitGraceTimer = null; }
    rejectAll(err);
  });
  child.on("exit", (code, signal) => {
    if (closeDelivered || exitGraceTimer) return;
    // 若子孙进程继承了 stdout/stderr 管道导致 Node 迟迟不发 close，500ms 后主动兜底释放挂起 RPC 与锁（Law 6）
    exitGraceTimer = setTimeout(() => deliverClose(code, signal), 500);
    exitGraceTimer.unref?.();
  });
  child.on("close", (code, signal) => deliverClose(code, signal));

  function writeMsg(obj) {
    if (closed || !child.stdin.writable) return false;
    try {
      child.stdin.write(JSON.stringify(obj) + "\n");
      return true;
    } catch { return false; }
  }

  function request(method, params = {}, timeoutOrOpts = 120000) {
    if (closed) return Promise.reject(new Error("ACP process already closed"));
    const id = nextId++;
    const isObj = timeoutOrOpts && typeof timeoutOrOpts === "object";
    const hardMs = isObj ? Number(timeoutOrOpts.timeoutMs) || 0 : Number(timeoutOrOpts) || 0;
    const idleMs = isObj ? Number(timeoutOrOpts.idleTimeoutMs) || 0 : 0;
    const maxTotalMs = isObj ? Number(timeoutOrOpts.maxTotalMs) || 0 : 0;
    const shouldExtend = isObj && typeof timeoutOrOpts.shouldExtend === "function" ? timeoutOrOpts.shouldExtend : null;
    return new Promise((resolve, reject) => {
      const startedAt = Date.now();
      const entry = { resolve, reject, timer: null, lastActivityAt: startedAt, touch: null };
      if (idleMs > 0) {
        entry.touch = () => { entry.lastActivityAt = Date.now(); };
        const arm = (delayMs) => {
          const t = setTimeout(() => {
            if (!pending.has(id)) return;
            const now = Date.now();
            if (maxTotalMs > 0 && now - startedAt >= maxTotalMs) {
              pending.delete(id);
              reject(Object.assign(new Error(`ACP request timeout: ${method}`), { code: "ETIMEDOUT" }));
              return;
            }
            const elapsed = now - entry.lastActivityAt;
            if (elapsed < idleMs) {
              const remCap = maxTotalMs > 0 ? Math.max(10, maxTotalMs - (now - startedAt)) : idleMs;
              arm(Math.min(remCap, Math.max(10, idleMs - elapsed)));
              return;
            }
            let extend = false;
            try { extend = !!shouldExtend?.(); } catch (e) { log(`[acp] shouldExtend 检查异常：${e?.message || e}`); }
            if (extend) {
              entry.lastActivityAt = now;
              const remCap = maxTotalMs > 0 ? Math.max(10, maxTotalMs - (now - startedAt)) : idleMs;
              arm(Math.min(remCap, idleMs));
              return;
            }
            pending.delete(id);
            reject(Object.assign(new Error(`ACP request timeout: ${method}`), { code: "ETIMEDOUT" }));
          }, delayMs);
          t.unref?.();
          entry.timer = t;
        };
        arm(maxTotalMs > 0 ? Math.min(idleMs, maxTotalMs) : idleMs);
      } else if (hardMs > 0) {
        const t = setTimeout(() => {
          pending.delete(id);
          reject(Object.assign(new Error(`ACP request timeout: ${method}`), { code: "ETIMEDOUT" }));
        }, hardMs);
        t.unref?.();
        entry.timer = t;
      }
      pending.set(id, entry);
      if (!writeMsg({ jsonrpc: "2.0", id, method, params })) {
        if (entry.timer) clearTimeout(entry.timer);
        pending.delete(id);
        reject(new Error(`ACP stdin write failed: ${method}`));
      }
    });
  }

  function notify(method, params = {}) {
    return writeMsg({ jsonrpc: "2.0", method, params });
  }

  function setHandlers(next) {
    handlers.onNotification = next?.onNotification;
    handlers.onRequest = next?.onRequest;
    handlers.onStderr = next?.onStderr;
    handlers.onClose = next?.onClose;
  }

  function close() {
    closed = true;
    if (exitGraceTimer) { clearTimeout(exitGraceTimer); exitGraceTimer = null; }
    try { child.stdin.end(); } catch { /* 子进程 stdin 管道已关闭 */ }
    try { rl.close(); } catch { /* readline 通道已关闭 */ }
    rejectAll(new Error("ACP client closed"));
  }

  return {
    child,
    request,
    notify,
    setHandlers,
    close,
    get stderr() { return stderrTail; },
    get closed() { return closed; },
  };
}

/** 从工具输出中提取首行摘要 */

const ACP_ENV_KEY_VARS = [
  "GOOGLE_GEMINI_BASE_URL",
  "HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy", "ALL_PROXY", "all_proxy", "NO_PROXY", "no_proxy",
  "CCAPP_PRIV_SESS",
  "CCAPP_UI_LANG",
  "HACHINEO_PEER_DEPTH",
  "CCAPP_PEER_OUTBOUND_CAP",
  "AGY_CLI_AUTO_COMPACT_OVERRIDE",
  "AGY_CLI_MODEL_API_MAX_RETRIES",
];

// 全局 ~/.gemini/antigravity-cli/settings.json 串行握手锁（C-05）：
// 仅包裹冷启动时的 syncSettings → spawn → initialize（对齐 autotitle.mjs），
// 避免多会话异构厂商并发冷启互相覆盖 modelProvider / customModelsConfig，同时避免慢网络 session/resume|load|new 队头阻塞无关会话。
// 支持可选 { signal } 提前取消句柄：等锁期间 abort 立即拒绝且不破坏前任持锁覆盖，待前任放锁后自动跳过并续传锁链。
let AGY_SETTINGS_LOCK = Promise.resolve();
export function withAgySettingsLock(fn, { signal } = {}) {
  if (signal?.aborted) return Promise.reject(new Error("aborted before spawn"));
  const prev = AGY_SETTINGS_LOCK;
  let release;
  AGY_SETTINGS_LOCK = new Promise((r) => { release = r; });
  if (!signal) {
    return prev.then(fn, fn).finally(() => release());
  }
  return new Promise((resolve, reject) => {
    let settled = false;
    let entered = false;
    const onAbort = () => {
      if (settled || entered) return;
      settled = true;
      reject(new Error("aborted before spawn"));
    };
    signal.addEventListener("abort", onAbort, { once: true });
    prev.then(() => {
      signal.removeEventListener("abort", onAbort);
      if (settled || signal.aborted) {
        if (!settled) {
          settled = true;
          reject(new Error("aborted before spawn"));
        }
        release();
        return;
      }
      entered = true;
      Promise.resolve().then(fn).then(
        (val) => { settled = true; release(); resolve(val); },
        (err) => { settled = true; release(); reject(err); },
      );
    });
  });
}


function agyBinFingerprint(bin) {
  if (!bin || typeof bin !== "string" || (!bin.includes("/") && !bin.includes("\\"))) return "";
  try {
    const real = fs.realpathSync(bin);
    const st = fs.statSync(real);
    if (!st.isFile()) return "";
    return `${real}:${st.ino}:${st.size}:${Math.trunc(st.mtimeMs)}`;
  } catch {
    return "";
  }
}

export function poolKey({ bin, args, cwd, authType, apiKey, env = null, extraEnv = null, extraModels = null, addDirs = [], mcpServers = [], safeMode = false, systemPromptAppend = "" }) {
  const keyHash = apiKey ? crypto.createHash("sha256").update(String(apiKey)).digest("hex").slice(0, 12) : "";
  const envSlice = {};
  if (env && typeof env === "object") {
    for (const k of ACP_ENV_KEY_VARS) if (env[k] != null && env[k] !== "") envSlice[k] = String(env[k]);
  }
  const extraEnvPairs = extraEnv && typeof extraEnv === "object"
    ? Object.keys(extraEnv).sort().map((k) => [k, String(extraEnv[k])])
    : [];
  const modelIds = Array.isArray(extraModels)
    ? extraModels.map((m) => (typeof m === "string" ? m : m?.id || "")).filter(Boolean).sort()
    : [];
  const normDirs = Array.isArray(addDirs) ? addDirs.filter((d) => typeof d === "string" && d.trim()) : [];
  const normMcp = Array.isArray(mcpServers) ? mcpServers : [];
  // 计入真实二进制路径与 inode/size/mtime 指纹：更新页切换 current 软链或升级 agy 后，
  // 下一轮对话立即淘汰池里旧版常驻进程并拉起新版二进制（兑现「下一轮对话起生效」且让能力页版本同步更新）。
  const binFp = agyBinFingerprint(bin);
  // [36] systemPromptAppend 无论非空还是空串都必须计入绑定指纹，保证 A→B 与 A→空均不复用旧会话进程
  const sysAppendHash = crypto.createHash("sha256").update(String(systemPromptAppend || "")).digest("hex").slice(0, 16);
  // 按会话隔离出站票据哈希（不把票据明文放进 envSlice，兼顾同会话热复用与跨会话隔离）
  const peerTicketHash = env?.CCAPP_PEER_OUTBOUND_TICKET
    ? crypto.createHash("sha256").update(String(env.CCAPP_PEER_OUTBOUND_TICKET)).digest("hex").slice(0, 16)
    : "";
  const cfgHash = crypto.createHash("sha256")
    .update(JSON.stringify({ envSlice, extraEnvPairs, modelIds, normDirs, normMcp, safeMode: !!safeMode, sysAppendHash, peerTicketHash, ...(binFp ? { binFp } : {}) }))
    .digest("hex")
    .slice(0, 16);
  return JSON.stringify([bin, args, cwd, authType || "", keyHash, cfgHash]);
}

