// ─────────────────────────────────────────────────────────────────────
//  codex-tunnel.mjs —— Android 静态 musl Codex 专用防 SSRF 回环 CONNECT 隧道（L1）
//
//  原因：Android 平台不存在 /etc/resolv.conf，静态 musl 构建的 codex 进程
//  无法直接通过 musl getaddrinfo 解析公网域名；经本机 Node (Bionic libc)
//  回环 CONNECT 隧道统一完成 DNS 解析、SSRF BlockList 校验与 DNS Pinning，
//  同时要求每次 CONNECT 携带恒定时间比对的 Proxy-Authorization Basic 凭据，
//  阻断同机其他应用借道滥用。
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import http from "node:http";
import net from "node:net";
import { log } from "./config.mjs";
import { onShutdown } from "./crashguard.mjs";
import { createSsrfBlockList, resolveAndPinHost, sha256TimingSafeEqual } from "./provider-util.mjs";

const LOCAL_HOST = "127.0.0.1";
const TUNNEL_USER = "codex";
const DEFAULT_CONNECT_TIMEOUT_MS = 15_000;
const DEFAULT_SOCKET_IDLE_MS = 10 * 60 * 1000;
const DEFAULT_HAPPY_EYEBALLS_TIMEOUT_MS = 250;

let sharedTunnelPromise = null;
let sharedTunnel = null;
const ACTIVE_TUNNELS = new Set();
const GLOBAL_ALLOWED_RELAY_ENDPOINTS = new Set(); // "host:port"（仅用户显式配置的 HTTPS 自定义中转站非 443 端口）
const FORBIDDEN_TUNNEL_PORTS = new Set([22, 23, 25, 53, 110, 135, 139, 143, 445, 3306, 5432, 6379, 27017]);

function endpointKeyOf(rawUrl) {
  const s = String(rawUrl || "").trim();
  if (!s) return "";
  try {
    const u = new URL(s);
    if (u.protocol !== "https:") return "";
    const host = u.hostname.replace(/^\[|\]$/g, "").toLowerCase();
    const port = u.port ? Number(u.port) : 443;
    if (!host || !Number.isInteger(port) || port < 1 || port > 65535 || FORBIDDEN_TUNNEL_PORTS.has(port)) return "";
    return `${host}:${port}`;
  } catch { return ""; }
}

/** 登记用户显式配置的 HTTPS 自定义中转站 host:port（放宽非 443 端口，但仍严格执行 SSRF BlockList 与 DNS Pinning） */
export function allowCodexTunnelEndpoint(rawUrl) {
  const k = endpointKeyOf(rawUrl);
  if (!k) return false;
  GLOBAL_ALLOWED_RELAY_ENDPOINTS.add(k);
  if (GLOBAL_ALLOWED_RELAY_ENDPOINTS.size > 64) {
    const first = GLOBAL_ALLOWED_RELAY_ENDPOINTS.values().next().value;
    if (first) GLOBAL_ALLOWED_RELAY_ENDPOINTS.delete(first);
  }
  return true;
}

export function clearCodexTunnelEndpoints() {
  GLOBAL_ALLOWED_RELAY_ENDPOINTS.clear();
}

/** 移除单条已登记的 HTTPS 自定义中转站端点（支持 URL 或 host:port） */
export function removeCodexTunnelEndpoint(rawUrl) {
  const fromUrl = endpointKeyOf(rawUrl);
  if (fromUrl) return GLOBAL_ALLOWED_RELAY_ENDPOINTS.delete(fromUrl);
  const parsed = parseConnectAuthority(rawUrl);
  if (!parsed) return false;
  const k = `${parsed.host.replace(/^\[|\]$/g, "").toLowerCase()}:${parsed.port}`;
  return GLOBAL_ALLOWED_RELAY_ENDPOINTS.delete(k);
}

/** 原子替换当前全局放行的自定义 HTTPS 中转站端点列表（先清空再逐条登记） */
export function setCodexTunnelEndpoints(urls) {
  GLOBAL_ALLOWED_RELAY_ENDPOINTS.clear();
  let added = 0;
  for (const raw of Array.isArray(urls) ? urls : []) {
    if (allowCodexTunnelEndpoint(raw)) added++;
  }
  return added;
}

/** 返回当前放行的全局自定义 HTTPS 中转站端点快照 */
export function listCodexTunnelEndpoints() {
  return [...GLOBAL_ALLOWED_RELAY_ENDPOINTS];
}

function parseConnectAuthority(raw) {
  const s = String(raw || "").trim();
  if (!s) return null;
  let host = "";
  let portStr = "";
  if (s.startsWith("[")) {
    const close = s.indexOf("]");
    if (close <= 1 || s[close + 1] !== ":") return null;
    host = s.slice(1, close);
    portStr = s.slice(close + 2);
  } else {
    const colon = s.lastIndexOf(":");
    if (colon <= 0) return null;
    host = s.slice(0, colon);
    portStr = s.slice(colon + 1);
  }
  const port = Number(portStr);
  if (!host || !Number.isInteger(port) || port < 1 || port > 65535) return null;
  return { host, port };
}

function verifyProxyAuth(req, expectedToken, user = TUNNEL_USER) {
  const raw = req.headers["proxy-authorization"];
  if (typeof raw !== "string" || !raw.trim()) return false;
  const sp = raw.indexOf(" ");
  if (sp <= 0) return false;
  if (raw.slice(0, sp).toLowerCase() !== "basic") return false;
  let decoded;
  try { decoded = Buffer.from(raw.slice(sp + 1).trim(), "base64").toString("utf8"); } catch { return false; }
  const colon = decoded.indexOf(":");
  if (colon < 0) return false;
  const u = decoded.slice(0, colon);
  const p = decoded.slice(colon + 1);
  return sha256TimingSafeEqual(u, user) && sha256TimingSafeEqual(p, expectedToken);
}

function rejectSocket(sock, statusLine) {
  if (!sock || sock.destroyed) return;
  try {
    sock.end(`HTTP/1.1 ${statusLine}\r\nConnection: close\r\nContent-Length: 0\r\n\r\n`);
  } catch { /* 关闭已断开客户端连接时忽略异常 */ }
}

/** 创建独立 SSRF 校验 + 鉴权回环 CONNECT 隧道实例 */
export async function createCodexNetTunnel(opts = {}) {
  const allowLoopback = opts.allowLoopback === true;
  const allowPlainHttpPorts = opts.allowPlainHttpPorts === true;
  const connectTimeoutMs = Number.isInteger(opts.connectTimeoutMs) && opts.connectTimeoutMs > 0
    ? opts.connectTimeoutMs : DEFAULT_CONNECT_TIMEOUT_MS;
  const happyEyeballsTimeoutMs = Number.isInteger(opts.happyEyeballsTimeoutMs) && opts.happyEyeballsTimeoutMs > 0
    ? opts.happyEyeballsTimeoutMs : DEFAULT_HAPPY_EYEBALLS_TIMEOUT_MS;
  const socketIdleMs = Number.isInteger(opts.socketIdleMs) && opts.socketIdleMs > 0
    ? opts.socketIdleMs : DEFAULT_SOCKET_IDLE_MS;
  const token = typeof opts.token === "string" && opts.token.length >= 16
    ? opts.token : crypto.randomBytes(24).toString("hex");
  const blockList = opts.blockList || createSsrfBlockList({ allowLoopback });
  const localAllowedEndpoints = new Set();
  for (const raw of Array.isArray(opts.allowedEndpoints) ? opts.allowedEndpoints : []) {
    const k = endpointKeyOf(raw) || (/^[^:/\s]+:\d{1,5}$/.test(String(raw || "").trim()) ? String(raw).trim().toLowerCase() : "");
    if (k) {
      const p = Number(k.slice(k.lastIndexOf(":") + 1));
      if (!FORBIDDEN_TUNNEL_PORTS.has(p)) localAllowedEndpoints.add(k);
    }
  }
  const isAllowedRelayPort = (host, port) => {
    if (FORBIDDEN_TUNNEL_PORTS.has(port)) return false;
    const k = `${String(host || "").replace(/^\[|\]$/g, "").toLowerCase()}:${port}`;
    return localAllowedEndpoints.has(k) || GLOBAL_ALLOWED_RELAY_ENDPOINTS.has(k);
  };
  const liveSockets = new Set();
  let closed = false;

  const server = http.createServer((_req, res) => {
    res.writeHead(405, { "content-type": "text/plain; charset=utf-8", "connection": "close" });
    res.end("CONNECT only");
  });

  server.on("connect", async (req, clientSock, head) => {
    liveSockets.add(clientSock);
    clientSock.once("close", () => liveSockets.delete(clientSock));
    clientSock.on("error", () => { /* 客户端异常断开由 close 统一回收 */ });

    if (closed) { rejectSocket(clientSock, "503 Service Unavailable"); return; }
    if (!verifyProxyAuth(req, token)) {
      if (!clientSock.destroyed) {
        try {
          clientSock.end("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"codex-tunnel\"\r\nConnection: close\r\nContent-Length: 0\r\n\r\n");
        } catch { /* 写 407 失败忽略 */ }
      }
      return;
    }

    const parsed = parseConnectAuthority(req.url);
    if (!parsed) { rejectSocket(clientSock, "400 Bad Request"); return; }
    const relayPortOk = isAllowedRelayPort(parsed.host, parsed.port);
    if (!allowPlainHttpPorts && parsed.port !== 443 && !relayPortOk && !allowLoopback) {
      rejectSocket(clientSock, "403 Forbidden");
      return;
    }

    let pinned;
    try {
      pinned = await resolveAndPinHost(parsed.host, {
        allowLoopback,
        allowTunFakeIp: parsed.port === 443 || relayPortOk,
        lookupFn: opts.lookupFn,
        blockList,
      });
    } catch {
      rejectSocket(clientSock, "403 Forbidden");
      return;
    }
    if (closed || clientSock.destroyed) return;

    const connectOpts = Array.isArray(pinned.addresses) && pinned.addresses.length > 1 && typeof pinned.lookup === "function"
      ? {
          host: pinned.hostname,
          port: parsed.port,
          lookup: pinned.lookup,
          autoSelectFamily: true,
          autoSelectFamilyAttemptTimeout: happyEyeballsTimeoutMs,
        }
      : { host: pinned.address, port: parsed.port, family: pinned.family };
    const up = net.connect(connectOpts);
    liveSockets.add(up);
    up.once("close", () => liveSockets.delete(up));
    up.setTimeout(connectTimeoutMs);
    clientSock.setTimeout(socketIdleMs);

    let established = false;
    const teardown = () => {
      if (!up.destroyed) up.destroy();
      if (!clientSock.destroyed) clientSock.destroy();
    };

    up.once("connect", () => {
      if (closed || clientSock.destroyed) { teardown(); return; }
      established = true;
      up.setTimeout(socketIdleMs);
      clientSock.write("HTTP/1.1 200 Connection Established\r\n\r\n");
      if (head && head.length > 0) up.write(head);
      up.pipe(clientSock);
      clientSock.pipe(up);
    });
    up.on("timeout", () => {
      if (!established) rejectSocket(clientSock, "504 Gateway Timeout");
      teardown();
    });
    clientSock.on("timeout", teardown);
    up.on("error", () => {
      if (!established) rejectSocket(clientSock, "502 Bad Gateway");
      teardown();
    });
    clientSock.on("error", teardown);
  });

  await new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(0, LOCAL_HOST, () => { server.off("error", reject); resolve(); });
  });
  server.unref?.();

  const addr = server.address();
  const port = typeof addr === "object" && addr ? addr.port : 0;
  const proxyUrl = `http://${TUNNEL_USER}:${token}@${LOCAL_HOST}:${port}`;

  const handle = {
    host: LOCAL_HOST,
    port,
    user: TUNNEL_USER,
    token,
    proxyUrl,
    get closed() { return closed; },
    async close() {
      if (closed) return;
      closed = true;
      ACTIVE_TUNNELS.delete(handle);
      if (sharedTunnel === handle) sharedTunnel = null;
      for (const s of [...liveSockets]) { try { s.destroy(); } catch { /* 忽略已关套接字 */ } }
      liveSockets.clear();
      await new Promise((resolve) => {
        try { server.closeAllConnections?.(); } catch { /* 忽略连接清理异常 */ }
        server.close(() => resolve());
      });
    },
  };
  if (opts.registerGlobal !== false) ACTIVE_TUNNELS.add(handle);
  return handle;
}

/** 构造注入给静态 musl codex 子进程的代理环境变量（回环直连不走隧道） */
export function codexNetTunnelEnv(tunnel) {
  if (!tunnel?.proxyUrl) return {};
  const noProxy = "127.0.0.1,localhost,::1";
  return {
    HTTPS_PROXY: tunnel.proxyUrl,
    HTTP_PROXY: tunnel.proxyUrl,
    https_proxy: tunnel.proxyUrl,
    http_proxy: tunnel.proxyUrl,
    NO_PROXY: noProxy,
    no_proxy: noProxy,
  };
}

/** 获取或按需懒启动共享回环 CONNECT 隧道（无顶层副作用，单飞合并） */
export async function ensureCodexNetTunnel(opts = {}) {
  if (sharedTunnel && !sharedTunnel.closed) return sharedTunnel;
  if (sharedTunnelPromise) return sharedTunnelPromise;
  sharedTunnelPromise = createCodexNetTunnel(opts).then((t) => {
    sharedTunnel = t;
    sharedTunnelPromise = null;
    log(`[codex-tunnel] Android musl CONNECT 隧道就绪: 127.0.0.1:${t.port}`);
    return t;
  }, (err) => {
    sharedTunnelPromise = null;
    throw err;
  });
  return sharedTunnelPromise;
}

export async function closeCodexNetTunnel() {
  const list = [...ACTIVE_TUNNELS];
  sharedTunnel = null;
  sharedTunnelPromise = null;
  await Promise.all(list.map((t) => t.close()));
  return list.length;
}

onShutdown("codex-tunnel", () => {
  closeCodexNetTunnel().catch(() => { /* 退出清理忽略异常 */ });
});
