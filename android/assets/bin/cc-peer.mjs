#!/usr/bin/env node
// ── 双端网关直连联动（Peer Bridge）独立命令行工具 ──
// 约束：
//   - 完全独立于 gw/*（确保加密发行版也能正常运行，零第三方依赖）；
//   - AI 轮次内（CCAPP_RUN_ID 或 CCAPP_PEER_OUTBOUND_TICKET 存在）仅允许经一次性票据调用 call/task/abort，
//     严禁读取 ~/.gateway-token，严禁调用任何管理命令（status/init/rotate/disable/pair/unpair）；
//   - HACHINEO_PEER_DEPTH >= 1 时硬拒任何出站或管理调用（单跳防套娃）；
//   - 独立终端手动运行管理命令或出站命令时，先经 /__proof?for=tool&n=<hex> 验证本机网关身份后再交 X-CC-Token；
//   - pair 禁止在命令行参数中传明文密钥，仅支持交互隐藏输入或 --token-stdin。
import http from "node:http";
import net from "node:net";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import crypto from "node:crypto";
import { fileURLToPath } from "node:url";

const MAX_PROMPT_BYTES = 400000;
const MAX_PROMPT_CHARS = 200000;
const MAX_RESP_BYTES = 2 * 1024 * 1024;
const POLL_INTERVAL_MS = 1500;
const CHAT_POLL_DEADLINE_MS = 240000;
const REVIEW_POLL_DEADLINE_MS = 360000;
const TERMINAL_STATES = new Set(["succeeded", "failed", "cancelled", "timed_out", "interrupted"]);
const SENSITIVE_FILE_RE = /(?:\.?ccapp-peer-(?:bridge|sessions)\.json(?:\.(?:tmp|bad)[^/]*)?|\.gateway-token\b|ccapp-(?:providers|config|seed|key)\.json\b|\bccapp-key\b|\bllama-api-key\b|api-providers[\w.-]*\.json\b|hachineo-auth\.json\b|\.codex\/(?:auth\.json|config\.toml)\b|\.codnexture\/shards\b|\.claude\/(?:\.credentials\.json|settings(?:\.local)?\.json)\b|\.claude\.json(?:\.backup.*)?\b|\.gemini\/(?:settings(?:\.local)?\.json|antigravity-cli\/(?:\.?credentials|oauth_creds|google_accounts|plugin-secrets|mcp-oauth-tokens|auth|session|accounts|settings)[\w.-]*)|\.ssh\b|\.gnupg\b|\.aws\/|\.docker\/config\.json\b|\.kube\/config\b|\.azure\/|\.config\/gcloud\/|\.config\/gh\/hosts\.ya?ml\b|\.git-credentials\b|\.netrc\b|\.npmrc\b|\.pypirc\b|\.yarnrc\.yml\b|\bpip\.conf\b|\.pgpass\b|\.my\.cnf\b|\.s3cfg\b|\.boto\b|\.terraformrc\b|credentials\.tfrc\.json\b|\.m2\/settings(?:-security)?\.xml\b|\.gradle\/gradle\.properties\b|\.cargo\/credentials(?:\.toml)?\b|\.(?:keystore|jks|p12|pfx|pem|key)\b|(?:^|\/)\.env(?:\.(?!(?:example|sample|template|dist)(?:$|\/))[\w.-]+)?$)/i;
const FORBIDDEN_SYSTEM_ROOT_RE = /^\/(?:proc|sys|dev|etc)(?:\/|$)/i;
const ADMIN_CMDS = new Set(["status", "init", "rotate", "disable", "enable", "pair", "unpair"]);
const SECRET_RE = /^hnp_[A-Za-z0-9_-]{32,128}$/;
const AI_WORKER_BIN_RE = /(?:^|\/)(?:agy|codex|claude)(?:$|\.exe$)/i;
const PTYHOST_BIN_RE = /(?:^|\/)(?:libccptyhost\.so|ptyhost)$/i;
const LOADER_WRAP_RE = /(?:^|\/)(?:libldlinux\.so|ld-linux[^/]*|libccrun\.so|libccstaticrun\.so|node)$/i;

function fail(code, msg, exitCode = 1) {
  process.stderr.write(`${JSON.stringify({ ok: false, error: code, message: msg })}\n`);
  process.exit(exitCode);
}

function defaultPort(env = process.env) {
  const envPort = Number(env.CCAPP_GW_PORT || env.PORT || 0);
  if (Number.isInteger(envPort) && envPort > 0 && envPort <= 65535) return envPort;
  const eng = String(env.APP_ENGINE || env.CCAPP_ENGINE || "agy").trim().toLowerCase();
  return eng === "codex" ? 9894 : 9893;
}

function tokenFilePath(env = process.env) {
  const home = env.CCAPP_HOME || env.HOME || "";
  return env.CCAPP_TOKEN_FILE || path.join(home, ".gateway-token");
}

function hasActiveGatewayRun(runActivePaths) {
  for (const p of runActivePaths) {
    if (!p) continue;
    try {
      const st = fs.lstatSync(p);
      if (!st.isFile() || st.isSymbolicLink()) continue;
      const raw = fs.readFileSync(p, "utf8").trim();
      if (raw && raw !== "{}" && raw !== "[]") return true;
    } catch { /* .run-active 不存在或不可读按无活跃轮次处理 */ }
  }
  return false;
}

/**
 * 抗 env -i 的 AI 轮次血统核验（CE-7）：
 * 除检查当前环境变量外，向上沿 Linux /proc/<pid>/stat 追溯最多 64 层父进程，
 * 检查祖先 environ（CCAPP_RUN=1 / CCAPP_RUN_ID / CCAPP_PEER_OUTBOUND_TICKET / HACHINEO_PEER_DEPTH）
 * 与 cmdline（agy / codex / claude 工作进程）；若同 UID 祖先 /proc 不可读或孤儿进程处于活跃网关轮次，一律 fail-closed。
 */
export function detectAiTurnLineage({ env = process.env, startPid = process.ppid, procDir = "/proc", runActivePath = null, myUid = process.getuid?.() ?? null } = {}) {
  let inAiTurnFlag = Boolean(String(env.CCAPP_RUN_ID || "").trim() || String(env.CCAPP_PEER_OUTBOUND_TICKET || "").trim() || String(env.CCAPP_RUN || "").trim() === "1");
  let reason = inAiTurnFlag ? "ai_env_marker" : "";
  const rawEnvDepth = Number(env.HACHINEO_PEER_DEPTH || "0");
  let peerDepth = !Number.isFinite(rawEnvDepth) ? 1 : Math.max(0, rawEnvDepth);

  const runActivePaths = runActivePath !== null
    ? (Array.isArray(runActivePath) ? runActivePath : [runActivePath])
    : [...new Set([
      env.CCAPP_HOME ? path.join(env.CCAPP_HOME, ".run-active") : "",
      env.HOME ? path.join(env.HOME, ".run-active") : "",
      (() => { try { return path.join(os.homedir(), ".run-active"); } catch { /* 无法解析 homedir 时忽略 */ return ""; } })(),
      (() => { const tf = tokenFilePath(env); return tf ? path.join(path.dirname(tf), ".run-active") : ""; })(),
    ].filter(Boolean))];
  const activeRun = hasActiveGatewayRun(runActivePaths);

  if (!Number.isInteger(startPid) || startPid <= 1) {
    if (activeRun && !inAiTurnFlag) { inAiTurnFlag = true; reason = "ai_lineage_detached_orphan"; }
    return { inAiTurn: inAiTurnFlag, reason, peerDepth };
  }

  let pid = startPid;
  let sawPtyhost = false;
  const seen = new Set();
  for (let hop = 0; hop < 64 && pid > 1 && !seen.has(pid); hop++) {
    seen.add(pid);
    let stat = "";
    try {
      stat = fs.readFileSync(path.join(procDir, String(pid), "stat"), "utf8");
    } catch {
      /* 祖先 stat 不可读（如 Android 17 hidepid=invisible 下 nodump 进程）：未经过 ptyhost 且有活跃轮次或近亲则 fail-closed */
      if (!sawPtyhost && (activeRun || hop <= 1) && !inAiTurnFlag) {
        inAiTurnFlag = true;
        reason = "ai_lineage_unreadable_stat";
      }
      break;
    }
    const rp = stat.lastIndexOf(")");
    if (rp < 0) break;
    const comm = stat.slice(stat.indexOf("(") + 1, rp);
    const fields = stat.slice(rp + 2).split(" ");
    const ppid = Number(fields[1] || 0);

    // 跨入不同 UID 的系统祖先（如 root/zygote/sshd）即停止回溯，不误伤普通终端
    if (myUid != null) {
      try {
        const statusTxt = fs.readFileSync(path.join(procDir, String(pid), "status"), "utf8");
        const mUid = /^Uid:\s+(\d+)/m.exec(statusTxt);
        if (mUid && Number(mUid[1]) !== myUid) break;
      } catch { /* status 不可读继续检查其他字段 */ }
    }

    let argv = [];
    try {
      argv = fs.readFileSync(path.join(procDir, String(pid), "cmdline"), "utf8").split("\0").filter(Boolean);
    } catch { /* cmdline 不可读回退 comm */ }
    const bin0 = argv[0] || "";
    const bin1 = argv[1] || "";
    if (PTYHOST_BIN_RE.test(bin0) || PTYHOST_BIN_RE.test(bin1) || comm === "ptyhost" || comm === "libccptyhost.so") {
      sawPtyhost = true;
    }
    const isAiBin = AI_WORKER_BIN_RE.test(comm) || AI_WORKER_BIN_RE.test(bin0)
      || (LOADER_WRAP_RE.test(bin0) && AI_WORKER_BIN_RE.test(bin1));
    if (isAiBin && !inAiTurnFlag) {
      inAiTurnFlag = true;
      reason = "ai_lineage_cmdline";
    }

    let envEntries = null;
    try {
      envEntries = fs.readFileSync(path.join(procDir, String(pid), "environ"), "utf8").split("\0");
    } catch {
      /* 同 UID 祖先 environ 不可读且未经过 ptyhost、当前有活跃轮次时 fail-closed */
      if (!sawPtyhost && activeRun && !inAiTurnFlag) {
        inAiTurnFlag = true;
        reason = "ai_lineage_unreadable_environ";
      }
    }
    if (envEntries) {
      for (const e of envEntries) {
        if (e === "CCAPP_RUN=1" || (e.startsWith("CCAPP_RUN_ID=") && e.length > 13) || (e.startsWith("CCAPP_PEER_OUTBOUND_TICKET=") && e.length > 27)) {
          if (!inAiTurnFlag) { inAiTurnFlag = true; reason = "ai_lineage_environ"; }
        } else if (e.startsWith("HACHINEO_PEER_DEPTH=")) {
          const d = Number(e.slice(20));
          peerDepth = Math.max(peerDepth, !Number.isFinite(d) ? 1 : d);
        }
      }
    }
    pid = ppid;
  }
  return { inAiTurn: inAiTurnFlag, reason, peerDepth };
}

function inAiTurn(lineage = null) {
  return Boolean((lineage || detectAiTurnLineage()).inAiTurn);
}

function readHostTokenSafe(env = process.env) {
  const p = tokenFilePath(env);
  let st;
  try {
    st = fs.lstatSync(p);
  } catch {
    /* 无法读取网关令牌时按未启动或无权限处理 */
    return "";
  }
  if (!st.isFile() || st.isSymbolicLink() || st.size === 0 || st.size > 4096) return "";
  try {
    return fs.readFileSync(p, "utf8").trim();
  } catch {
    /* 令牌读取失败则返回空串拒绝继续 */
    return "";
  }
}

function timingSafeStr(a, b) {
  const ab = Buffer.from(String(a || ""));
  const bb = Buffer.from(String(b || ""));
  return ab.length === bb.length && crypto.timingSafeEqual(ab, bb);
}

export class SingleVerifiedSocketAgent extends http.Agent {
  constructor(port) {
    super({ keepAlive: true, maxSockets: 1 });
    this.targetPort = port;
    this.verifiedSocket = null;
    this.connectCount = 0;
  }

  createConnection(_opts, cb) {
    if (this.connectCount > 0) {
      const err = new Error("gateway_socket_reconnect_forbidden");
      if (typeof cb === "function") {
        cb(err);
        return undefined;
      }
      throw err;
    }
    this.connectCount += 1;
    const sock = net.connect({ host: "127.0.0.1", port: this.targetPort });
    this.verifiedSocket = sock;
    return sock;
  }
}

function loopbackRequest({ port, method, pathAndQuery, headers = {}, bodyBuf = Buffer.alloc(0), timeoutMs = 30000, agent = false, requireVerifiedSocket = false }) {
  return new Promise((resolve, reject) => {
    let settled = false;
    const done = (fn, val) => { if (!settled) { settled = true; fn(val); } };
    if (requireVerifiedSocket) {
      if (!(agent instanceof SingleVerifiedSocketAgent) || agent.connectCount !== 1 || !agent.verifiedSocket || agent.verifiedSocket.destroyed || !agent.verifiedSocket.writable) {
        done(reject, new Error("gateway_socket_reconnect_forbidden"));
        return;
      }
    }
    let req;
    try {
      req = http.request({
        host: "127.0.0.1",
        port,
        method,
        path: pathAndQuery,
        agent,
        timeout: timeoutMs,
        headers: {
          ...headers,
          host: `127.0.0.1:${port}`,
          ...(agent ? { connection: "keep-alive" } : {}),
          ...(bodyBuf.length ? { "content-length": String(bodyBuf.length) } : {}),
        },
      }, (res) => {
        if (agent instanceof SingleVerifiedSocketAgent && (agent.connectCount !== 1 || res.socket !== agent.verifiedSocket)) {
          req.destroy();
          done(reject, new Error("gateway_socket_mismatch"));
          return;
        }
        const chunks = [];
        let total = 0;
        res.on("data", (c) => {
          total += c.length;
          if (total > MAX_RESP_BYTES) {
            req.destroy();
            done(reject, new Error("response_too_large"));
            return;
          }
          chunks.push(c);
        });
        res.on("end", () => {
          done(resolve, { status: res.statusCode || 0, body: Buffer.concat(chunks, total).toString("utf8") });
        });
        res.on("error", (e) => done(reject, e));
      });
    } catch (e) {
      done(reject, e);
      return;
    }
    if (requireVerifiedSocket) {
      req.on("socket", (sock) => {
        if (sock !== agent.verifiedSocket || agent.connectCount !== 1) {
          req.destroy(new Error("gateway_socket_mismatch"));
        }
      });
    }
    req.on("timeout", () => { req.destroy(); done(reject, new Error("gateway_timeout")); });
    req.on("error", (e) => done(reject, e));
    if (bodyBuf.length) req.write(bodyBuf);
    req.end();
  });
}

async function verifyLocalGatewayProof(port, token, agent) {
  const nonce = crypto.randomBytes(16).toString("hex");
  const resp = await loopbackRequest({
    port,
    method: "GET",
    pathAndQuery: `/__proof?for=tool&n=${encodeURIComponent(nonce)}`,
    timeoutMs: 8000,
    agent,
  });
  if (resp.status !== 200) throw new Error("gateway_proof_failed");
  const parts = resp.body.trim().split(/\s+/);
  if (parts.length !== 2) throw new Error("gateway_proof_invalid");
  const [boot, gotMac] = parts;
  if (!/^[0-9a-f]{32}$/.test(boot) || !/^[0-9a-f]{64}$/.test(gotMac)) {
    throw new Error("gateway_proof_invalid");
  }
  const wantMac = crypto.createHmac("sha256", token).update(`tproof:${nonce}:${boot}:127.0.0.1`).digest("hex");
  if (!timingSafeStr(gotMac, wantMac)) throw new Error("gateway_proof_mismatch");
  return true;
}

async function verifyLocalPeerTicketProof(port, ticket, agent) {
  const nonce = crypto.randomBytes(16).toString("hex");
  const tid = crypto.createHash("sha256").update(`tid:${ticket}`).digest("hex").slice(0, 16);
  const resp = await loopbackRequest({
    port,
    method: "GET",
    pathAndQuery: `/__proof?for=peer&n=${encodeURIComponent(nonce)}&tid=${encodeURIComponent(tid)}`,
    timeoutMs: 8000,
    agent,
  });
  if (resp.status !== 200) throw new Error("gateway_proof_failed");
  const parts = resp.body.trim().split(/\s+/);
  if (parts.length !== 2) throw new Error("gateway_proof_invalid");
  const [boot, gotMac] = parts;
  if (!/^[0-9a-f]{32}$/.test(boot) || !/^[0-9a-f]{64}$/.test(gotMac)) {
    throw new Error("gateway_proof_invalid");
  }
  const wantMac = crypto.createHmac("sha256", ticket).update(`ptproof:${nonce}:${boot}:127.0.0.1`).digest("hex");
  if (!timingSafeStr(gotMac, wantMac)) throw new Error("gateway_proof_mismatch");
  return true;
}

async function buildAuthHeaders(port, { allowTicket = false, agent = false, lineage = null, env = process.env, throwOnFail = false } = {}) {
  const raise = (code, msg, exitCode) => {
    if (throwOnFail) throw Object.assign(new Error(`${code}: ${msg}`), { code, exitCode });
    fail(code, msg, exitCode);
  };
  if (inAiTurn(lineage)) {
    if (!allowTicket) raise("admin_forbidden_in_ai_turn", "AI 对话轮次内禁止执行管理命令", 4);
    const ticket = String(env.CCAPP_PEER_OUTBOUND_TICKET || "").trim();
    if (!ticket) raise("missing_outbound_ticket", "当前轮次没有有效的联动出站票据", 4);
    try {
      await verifyLocalPeerTicketProof(port, ticket, agent);
    } catch (e) {
      raise(String(e?.message || "gateway_proof_failed"), "本机网关身份核验未通过，拒绝发送出站票据", 3);
    }
    return { "x-cc-peer-ticket": ticket };
  }
  const token = readHostTokenSafe(env);
  if (!token) raise("missing_gateway_token", "未找到本机网关令牌，请确认应用正在运行", 3);
  try {
    await verifyLocalGatewayProof(port, token, agent);
  } catch (e) {
    raise(String(e?.message || "gateway_proof_failed"), "本机网关身份核验未通过，拒绝发送凭据", 3);
  }
  return { "x-cc-token": token };
}

export async function callGateway(port, { method, pathAndQuery, payload = null, allowTicket = false, timeoutMs = 45000, lineage = null, env = process.env, throwOnFail = false }) {
  const raise = (code, msg, exitCode) => {
    if (throwOnFail) throw Object.assign(new Error(`${code}: ${msg}`), { code, exitCode });
    fail(code, msg, exitCode);
  };
  // 严格将 /__proof 身份验证与业务请求绑定在同一条物理 TCP 套接字上：禁止静默重连另开新连接
  const agent = new SingleVerifiedSocketAgent(port);
  try {
    const authHeaders = await buildAuthHeaders(port, { allowTicket, agent, lineage, env, throwOnFail });
    const bodyBuf = payload !== null ? Buffer.from(JSON.stringify(payload), "utf8") : Buffer.alloc(0);
    const headers = {
      ...authHeaders,
      ...(bodyBuf.length ? { "content-type": "application/json; charset=utf-8" } : {}),
    };
    let resp;
    try {
      resp = await loopbackRequest({
        port, method, pathAndQuery, headers, bodyBuf, timeoutMs, agent, requireVerifiedSocket: true,
      });
    } catch (e) {
      raise("gateway_unreachable", `无法连接本机网关 (${e?.code || e?.message || "error"})`, 3);
    }
    let data;
    try {
      data = JSON.parse(resp.body);
    } catch {
      /* 网关响应非 JSON 时返回错误 */
      raise("invalid_gateway_response", `网关返回非 JSON 内容 (HTTP ${resp.status})`, 3);
    }
    return { status: resp.status, data };
  } finally {
    agent.destroy();
  }
}

/** 收到 SIGTERM/SIGINT 时向本机网关尽最大努力发送 /api/peer-admin/abort，释放对端并发槽位（CE-11）。 */
export async function sendBestEffortAbort(port, target, taskId, { allowTicket = true, timeoutMs = 1500, lineage = null, env = process.env } = {}) {
  if (!target || !taskId) return false;
  try {
    const r = await callGateway(port, {
      method: "POST",
      pathAndQuery: "/api/peer-admin/abort",
      payload: { target, id: taskId },
      allowTicket,
      timeoutMs,
      lineage,
      env,
      throwOnFail: true,
    });
    return r.status >= 200 && r.status < 300;
  } catch {
    /* 退出前尽最大努力取消远端任务，失败时不阻塞进程退出 */
    return false;
  }
}

function readAllStdin(maxBytes = MAX_PROMPT_BYTES) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    process.stdin.on("data", (c) => {
      const buf = Buffer.isBuffer(c) ? c : Buffer.from(c);
      total += buf.length;
      if (total > maxBytes) {
        reject(new Error("prompt_too_large"));
        process.stdin.destroy();
        return;
      }
      chunks.push(buf);
    });
    process.stdin.on("end", () => resolve(Buffer.concat(chunks, total).toString("utf8")));
    process.stdin.on("error", reject);
  });
}

function promptHiddenSecret(label) {
  return new Promise((resolve, reject) => {
    if (!process.stdin.isTTY) {
      reject(new Error("tty_required_or_use_token_stdin"));
      return;
    }
    process.stderr.write(label);
    const stdin = process.stdin;
    let buf = "";
    const wasRaw = stdin.isRaw;
    stdin.setRawMode(true);
    stdin.resume();
    stdin.setEncoding("utf8");
    const onData = (ch) => {
      if (ch === "\n" || ch === "\r" || ch === "\u0004") {
        stdin.off("data", onData);
        stdin.setRawMode(Boolean(wasRaw));
        stdin.pause();
        process.stderr.write("\n");
        resolve(buf.trim());
      } else if (ch === "\u0003") {
        stdin.off("data", onData);
        stdin.setRawMode(Boolean(wasRaw));
        stdin.pause();
        process.stderr.write("\n");
        reject(new Error("cancelled"));
      } else if (ch === "\u007f" || ch === "\b") {
        buf = buf.slice(0, -1);
      } else {
        buf += ch;
      }
    };
    stdin.on("data", onData);
  });
}

function allowedPromptRoots() {
  const rawRoots = [process.cwd(), process.env.CCAPP_WORKSPACE].filter((x) => typeof x === "string" && x.trim());
  const out = [];
  for (const r of rawRoots) {
    try {
      const rr = fs.realpathSync(r);
      if (rr && !out.includes(rr)) out.push(rr);
    } catch { /* 忽略不存在的候选根目录 */ }
  }
  return out;
}

function isWithinAllowedRoots(realPath, roots) {
  for (const r of roots) {
    const pref = r.endsWith(path.sep) ? r : r + path.sep;
    if (realPath === r || realPath.startsWith(pref)) return true;
  }
  return false;
}

function readSafePromptFile(filePath) {
  if (!filePath || typeof filePath !== "string" || filePath.includes("\0")) fail("invalid_file", "无效的文件路径", 2);
  const abs = path.resolve(filePath);
  if (FORBIDDEN_SYSTEM_ROOT_RE.test(abs) || SENSITIVE_FILE_RE.test(abs)) fail("sensitive_file_blocked", "拒绝读取系统或疑似包含凭据的文件", 4);
  let lst;
  try {
    lst = fs.lstatSync(abs);
  } catch {
    /* 无法访问文件时给出明确错误 */
    fail("file_not_found", "无法访问指定文件", 2);
  }
  if (!lst.isFile() || lst.isSymbolicLink()) fail("invalid_file_type", "仅允许读取普通文件（拒绝软链接）", 2);
  let real = abs;
  try {
    real = fs.realpathSync(abs);
  } catch {
    /* 无法解析真实路径时拒绝继续 */
    fail("file_not_found", "无法解析指定文件真实路径", 2);
  }
  if (FORBIDDEN_SYSTEM_ROOT_RE.test(real) || SENSITIVE_FILE_RE.test(real)) fail("sensitive_file_blocked", "拒绝读取系统或疑似包含凭据的文件", 4);
  const roots = allowedPromptRoots();
  if (!roots.length || !isWithinAllowedRoots(real, roots)) {
    fail("file_outside_allowed_root", "仅允许读取当前受控工作目录内的文件", 4);
  }
  let fd = -1;
  try {
    const flags = fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW || 0);
    fd = fs.openSync(real, flags);
    const fst = fs.fstatSync(fd);
    if (!fst.isFile() || fst.dev !== lst.dev || fst.ino !== lst.ino) {
      fail("file_identity_changed", "文件身份在校验后发生变化，拒绝读取", 4);
    }
    if (fst.size > MAX_PROMPT_BYTES) fail("prompt_too_large", "文件体积超过联动文本上限", 2);
    const buf = fs.readFileSync(fd);
    if (buf.length > MAX_PROMPT_BYTES) fail("prompt_too_large", "文件体积超过联动文本上限", 2);
    const text = buf.toString("utf8");
    if (text.length > MAX_PROMPT_CHARS) fail("prompt_too_large", "文件字符数超过联动文本上限", 2);
    return text;
  } catch (e) {
    if (e?.code === "ELOOP") fail("invalid_file_type", "仅允许读取普通文件（拒绝软链接）", 2);
    fail("file_read_failed", `读取指定文件失败 (${e?.code || "error"})`, 2);
  } finally {
    if (fd >= 0) {
      try { fs.closeSync(fd); } catch { /* 关闭文件描述符失败忽略 */ }
    }
  }
}

function parseFlags(args) {
  const pos = [];
  const flags = {};
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (!a.startsWith("--")) {
      pos.push(a);
      continue;
    }
    const eq = a.indexOf("=");
    if (eq >= 0) {
      flags[a.slice(2, eq)] = a.slice(eq + 1);
      continue;
    }
    const key = a.slice(2);
    if (key === "stdin" || key === "token-stdin" || key === "sync" || key === "no-wait" || key === "json" || key === "clear-peers" || key === "reset") {
      flags[key] = true;
      continue;
    }
    if (i + 1 >= args.length) fail("missing_flag_value", `参数 --${key} 缺少取值`, 2);
    flags[key] = args[++i];
  }
  return { pos, flags };
}

function sleep(ms) {
  return new Promise((r) => setTimeout(r, ms));
}

function printHelp() {
  process.stdout.write([
    "用法：cc-peer <命令> [参数]",
    "",
    "管理命令（仅限用户在独立终端手动运行，AI 轮次内禁止）：",
    "  status                          查看本机联动状态与已配对端",
    "  init [--reset]                  初始化并启用本机入站密钥（配置损坏时可用 --reset 显式重置）",
    "  rotate                          轮换入站密钥并作废旧任务与旧会话句柄",
    "  disable [--clear-peers]         关闭入站服务（可选同时解除全部对端配对）",
    "  pair <alias> [--token-stdin]    绑定对端入站密钥（禁命令行明文参数）",
    "  unpair <alias>                  解除指定对端配对",
    "",
    "联动命令（支持 AI 轮次内凭一次性票据单跳调用）：",
    "  call <target> --mode <chat|review> [--project <id>] [--conversation <pc_...>]",
    "       [--sync] [--idem <key>] [--no-wait] [--json]",
    "       (--prompt <text> | --stdin | --file <path>)",
    "  task <target> <pt_...> [--offset <n>] [--limit <n>] [--json]",
    "  abort <target> <pt_...>",
    "",
  ].join("\n"));
}

async function main() {
  const argv = process.argv.slice(2);
  if (!argv.length || argv[0] === "-h" || argv[0] === "--help" || argv[0] === "help") {
    printHelp();
    return;
  }

  const lineage = detectAiTurnLineage();
  const depth = Math.max(Number(process.env.HACHINEO_PEER_DEPTH || "0"), lineage.peerDepth || 0);
  if (!Number.isFinite(depth) || depth >= 1) {
    fail("peer_depth_exceeded", "当前处于联动轮次内，禁止再次向外发起联动调用（单跳限制）", 4);
  }

  const cmd = argv[0];
  const { pos, flags } = parseFlags(argv.slice(1));
  const port = defaultPort();

  if (ADMIN_CMDS.has(cmd)) {
    if (inAiTurn(lineage)) fail("admin_forbidden_in_ai_turn", "AI 对话轮次内禁止执行管理命令", 4);
    if (cmd === "status") {
      const r = await callGateway(port, { method: "GET", pathAndQuery: "/api/peer-admin/status", lineage });
      process.stdout.write(JSON.stringify(r.data, null, 2) + "\n");
      process.exit(r.status >= 200 && r.status < 300 ? 0 : 1);
    }
    if (cmd === "init") {
      const r = await callGateway(port, { method: "POST", pathAndQuery: "/api/peer-admin/init", payload: flags.reset ? { reset: true } : {}, lineage });
      process.stdout.write(JSON.stringify(r.data, null, 2) + "\n");
      process.exit(r.status >= 200 && r.status < 300 ? 0 : 1);
    }
    if (cmd === "rotate") {
      const r = await callGateway(port, { method: "POST", pathAndQuery: "/api/peer-admin/rotate", payload: {}, lineage });
      process.stdout.write(JSON.stringify(r.data, null, 2) + "\n");
      process.exit(r.status >= 200 && r.status < 300 ? 0 : 1);
    }
    if (cmd === "disable") {
      const r = await callGateway(port, {
        method: "POST",
        pathAndQuery: "/api/peer-admin/disable",
        payload: flags["clear-peers"] ? { clearPeers: true } : {},
        lineage,
      });
      process.stdout.write(JSON.stringify(r.data, null, 2) + "\n");
      process.exit(r.status >= 200 && r.status < 300 ? 0 : 1);
    }
    if (cmd === "pair") {
      if (pos.length !== 1) fail("invalid_args", "用法：cc-peer pair <hachineo|codnexture> [--token-stdin]（禁止命令行直接传密钥）", 2);
      const alias = pos[0].trim().toLowerCase();
      let secret = "";
      if (flags["token-stdin"]) {
        secret = (await readAllStdin(4096)).trim();
      } else {
        try {
          secret = await promptHiddenSecret(`请输入 ${alias} 的联动密钥: `);
        } catch (e) {
          fail(String(e?.message || "secret_input_failed"), "未获取到密钥（非交互终端请用 --token-stdin）", 2);
        }
      }
      if (!SECRET_RE.test(secret)) fail("invalid_peer_secret", "联动密钥格式不正确", 2);
      const r = await callGateway(port, { method: "POST", pathAndQuery: "/api/peer-admin/pair", payload: { alias, secret }, lineage });
      process.stdout.write(JSON.stringify(r.data, null, 2) + "\n");
      process.exit(r.status >= 200 && r.status < 300 ? 0 : 1);
    }
    if (cmd === "unpair") {
      if (pos.length !== 1) fail("invalid_args", "用法：cc-peer unpair <hachineo|codnexture>", 2);
      const alias = pos[0].trim().toLowerCase();
      const r = await callGateway(port, { method: "POST", pathAndQuery: "/api/peer-admin/unpair", payload: { alias }, lineage });
      process.stdout.write(JSON.stringify(r.data, null, 2) + "\n");
      process.exit(r.status >= 200 && r.status < 300 ? 0 : 1);
    }
  }

  if (cmd === "task") {
    if (pos.length !== 2) fail("invalid_args", "用法：cc-peer task <target> <pt_...> [--offset <n>] [--limit <n>]", 2);
    const qs = new URLSearchParams({
      target: pos[0].trim().toLowerCase(),
      id: pos[1].trim(),
      offset: String(flags.offset ?? "0"),
      limit: String(flags.limit ?? "32768"),
    }).toString();
    const r = await callGateway(port, { method: "GET", pathAndQuery: `/api/peer-admin/task?${qs}`, allowTicket: true, lineage });
    process.stdout.write(JSON.stringify(r.data, null, 2) + "\n");
    process.exit(r.status >= 200 && r.status < 300 ? 0 : 1);
  }

  if (cmd === "abort") {
    if (pos.length !== 2) fail("invalid_args", "用法：cc-peer abort <target> <pt_...>", 2);
    const r = await callGateway(port, {
      method: "POST",
      pathAndQuery: "/api/peer-admin/abort",
      payload: { target: pos[0].trim().toLowerCase(), id: pos[1].trim() },
      allowTicket: true,
      lineage,
    });
    process.stdout.write(JSON.stringify(r.data, null, 2) + "\n");
    process.exit(r.status >= 200 && r.status < 300 ? 0 : 1);
  }

  if (cmd === "call") {
    if (pos.length !== 1) fail("invalid_args", "用法：cc-peer call <target> --mode <chat|review> (--prompt <text>|--stdin|--file <path>)", 2);
    const target = pos[0].trim().toLowerCase();
    const mode = String(flags.mode || "chat").trim();
    if (mode !== "chat" && mode !== "review") fail("peer_mode_unsupported", "第一阶段仅支持 chat 与 review 模式", 2);
    let promptText = "";
    const srcCount = (flags.prompt !== undefined ? 1 : 0) + (flags.stdin ? 1 : 0) + (flags.file ? 1 : 0);
    if (srcCount !== 1) fail("invalid_args", "请且仅请指定 --prompt、--stdin 或 --file 之一", 2);
    if (flags.prompt !== undefined) promptText = String(flags.prompt);
    else if (flags.stdin) {
      try { promptText = await readAllStdin(MAX_PROMPT_BYTES); }
      catch { fail("prompt_too_large", "标准输入文本超出上限", 2); }
    } else promptText = readSafePromptFile(String(flags.file));
    if (!promptText.trim()) fail("empty_prompt", "发送文本不能为空", 2);
    if (promptText.length > MAX_PROMPT_CHARS || Buffer.byteLength(promptText, "utf8") > MAX_PROMPT_BYTES) {
      fail("prompt_too_large", "文本超出联动上限", 2);
    }

    const payload = { target, mode, prompt: promptText };
    if (flags.conversation) payload.conversationId = String(flags.conversation);
    if (flags.project) payload.projectId = String(flags.project);
    if (flags.sync) payload.sync = true;
    if (flags.idem) payload.idempotencyKey = String(flags.idem);

    const created = await callGateway(port, {
      method: "POST",
      pathAndQuery: "/api/peer-admin/call",
      payload,
      allowTicket: true,
      lineage,
    });
    if (created.status < 200 || created.status >= 300 || !created.data?.ok) {
      process.stdout.write(JSON.stringify(created.data, null, 2) + "\n");
      process.exit(1);
    }
    if (flags["no-wait"]) {
      process.stdout.write(JSON.stringify(created.data, null, 2) + "\n");
      return;
    }

    const taskId = created.data.taskId;
    let signalAborting = false;
    const onTermSignal = (sig) => {
      if (signalAborting) return;
      signalAborting = true;
      const exitCode = sig === "SIGINT" ? 130 : 143;
      sendBestEffortAbort(port, target, taskId, { allowTicket: true, timeoutMs: 1200, lineage })
        .finally(() => process.exit(exitCode));
    };
    const onSigTerm = () => onTermSignal("SIGTERM");
    const onSigInt = () => onTermSignal("SIGINT");
    process.on("SIGTERM", onSigTerm);
    process.on("SIGINT", onSigInt);

    const pollDeadline = Date.now() + (mode === "review" ? REVIEW_POLL_DEADLINE_MS : CHAT_POLL_DEADLINE_MS);
    while (!signalAborting) {
      if (Date.now() > pollDeadline) {
        process.off("SIGTERM", onSigTerm);
        process.off("SIGINT", onSigInt);
        fail("client_poll_timeout", `等待对端任务 ${taskId} 超时，请稍后用 cc-peer task 查看或 cc-peer abort 取消`, 1);
      }
      await sleep(POLL_INTERVAL_MS);
      if (signalAborting) break;
      const qs = new URLSearchParams({ target, id: taskId, offset: "0", limit: "32768" }).toString();
      const poll = await callGateway(port, { method: "GET", pathAndQuery: `/api/peer-admin/task?${qs}`, allowTicket: true, lineage });
      if (signalAborting) break;
      if (poll.status < 200 || poll.status >= 300 || !poll.data?.ok) {
        process.off("SIGTERM", onSigTerm);
        process.off("SIGINT", onSigInt);
        process.stdout.write(JSON.stringify(poll.data, null, 2) + "\n");
        process.exit(1);
      }
      if (TERMINAL_STATES.has(poll.data.state)) {
        process.off("SIGTERM", onSigTerm);
        process.off("SIGINT", onSigInt);
        if (flags.json) {
          process.stdout.write(JSON.stringify(poll.data, null, 2) + "\n");
        } else {
          process.stdout.write(`[${poll.data.state}] taskId=${poll.data.taskId} conversationId=${poll.data.conversationId}\n`);
          if (poll.data.errorCode) process.stdout.write(`errorCode=${poll.data.errorCode}\n`);
          if (poll.data.result) process.stdout.write(poll.data.result + "\n");
          if (poll.data.hasMore) {
            process.stdout.write(`(还有更多内容，可用: cc-peer task ${target} ${taskId} --offset ${poll.data.nextOffset})\n`);
          }
          if (poll.data.deniedTotal > 0) {
            process.stdout.write(`(本轮拒绝工具次数: ${poll.data.deniedTotal})\n`);
          }
        }
        process.exit(poll.data.state === "succeeded" ? 0 : 1);
      }
    }
    return;
  }

  fail("unknown_command", `未知命令: ${cmd}（运行 cc-peer --help 查看用法）`, 2);
}

function isMainModule() {
  try {
    const entry = process.argv[1];
    if (!entry) return false;
    return fs.realpathSync(entry) === fs.realpathSync(fileURLToPath(import.meta.url));
  } catch {
    /* 无法解析入口路径时按直接运行处理 */
    return Boolean(process.argv[1]);
  }
}

if (isMainModule()) {
  main().catch((e) => {
    fail("cli_error", String(e?.message || e), 1);
  });
}
