// ─────────────────────────────────────────────────────────────────────
//  device-ops.mjs —— 设备查询与提权调用端口（ccMem / deviceMcpAcpServer / privCall / devPrivStatus）
//  说明：严格位于下层（仅依赖 config / claude 与 Node 内置模块），
//        绝不反向引入 usage / devside / agy-usage / login / notices / ccverified。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import net from "node:net";
import path from "node:path";
import { execFile } from "node:child_process";
import { CFG, HERE, PREFIX, tz } from "./config.mjs";
import { toolEnv } from "./claude.mjs";
import { getEngineName, isEnginePortsBound } from "./engine-port.mjs";
import { engineProfile } from "./engine-catalog.mjs";
import {
  DEVICE_PROTOCOL_VERSION,
  DEVICE_BUILD_ID,
  DEVICE_PROTECTED_PACKAGES,
  DEVICE_HOST_PACKAGES,
  DEVICE_OUTCOME_STATUSES,
  isProtectedDevicePackage,
  negotiateDeviceHandshake,
  classifyDeviceOutcome,
  createDeviceAuthCoordinator,
} from "./device.mjs";

export {
  DEVICE_PROTOCOL_VERSION,
  DEVICE_BUILD_ID,
  DEVICE_PROTECTED_PACKAGES,
  DEVICE_HOST_PACKAGES,
  DEVICE_OUTCOME_STATUSES,
  isProtectedDevicePackage,
  negotiateDeviceHandshake,
  classifyDeviceOutcome,
  createDeviceAuthCoordinator,
};

/** 动态解析当前应用包的提权套接字路径（绝不硬编码单个包名，适配 ha.chi.neo / ha.chi.codnexture） */
export function resolvePrivSock(env = process.env) {
  const e = env || process.env;
  if (e.CCAPP_PRIV_SOCK) return String(e.CCAPP_PRIV_SOCK);
  if (e.CCAPP_RUNTIME) return path.join(String(e.CCAPP_RUNTIME), ".priv.sock");
  const envPref = e.PREFIX || e.CCAPP_PREFIX;
  if (envPref) return path.join(path.dirname(String(envPref)), ".priv.sock");
  if (CFG.runtime) return path.join(CFG.runtime, ".priv.sock");
  if (PREFIX) return path.join(path.dirname(PREFIX), ".priv.sock");
  return path.join(path.dirname(CFG.home), ".priv.sock");
}

/** 内存管家：跑 cc-mem 拿 JSON。hachineo 里它和网关同在 app/bin；开发端在 files/opt/ccmem */
export function ccMem(args, timeoutMs = 90000) {
  const bin = [path.join(HERE, "bin", "cc-mem.mjs"), path.join(CFG.home, "..", "opt", "ccmem", "cc-mem.mjs")].find((f) => fs.existsSync(f));
  if (!bin) return Promise.resolve({ ok: false, message: tz("找不到 cc-mem") });
  const env = toolEnv();
  if (process.env.CCAPP_BIONIC_PRELOAD) env.LD_PRELOAD = process.env.CCAPP_BIONIC_PRELOAD;
  for (const k of Object.keys(env)) if (/^(ANTHROPIC|CLAUDE)_/.test(k)) delete env[k];
  env.CCAPP_HOME = CFG.home;
  return new Promise((resolve) => {
    execFile(process.execPath, [bin, ...args], { env, timeout: timeoutMs, maxBuffer: 16 << 20 }, (err, out, errOut) => {
      try { return resolve({ ok: true, ...JSON.parse(out) }); } catch { /* 非 JSON 输出回落为错误消息 */ }
      resolve({ ok: false, message: (errOut || out || (err && err.message) || "").trim().slice(0, 400) });
    });
  });
}

/** ACP `session/new` / `session/resume` 使用的内置设备工具 stdio MCP Server 描述（C-01）。
 *  不是 hachineo 布局、或脚本不在就返回 null。
 *  在 targetSdk 36（CCAPP_EXEC === "loader"）下通过 `/system/bin/linker64` + `files/gw/node`（附 LD_LIBRARY_PATH / LD_PRELOAD / TERMUX_EXEC__PROC_SELF_EXE）
 *  启动 `bin/device-mcp.mjs`，避免 `agy` 直接 execve 数据目录里的 node 报 EACCES。 */
export function deviceMcpAcpServer(env = process.env) {
  const f = path.join(HERE, "bin", "device-mcp.mjs");
  if (!PREFIX || !fs.existsSync(f)) return null;
  const gwNode = env.CCAPP_GW_NODE || (CFG.runtime ? path.join(CFG.runtime, "gw", "node") : "");
  const gwLib = env.CCAPP_GW_LIB || (gwNode ? path.dirname(gwNode) : "");
  let hasGwNode = false;
  try { hasGwNode = !!gwNode && fs.statSync(gwNode).isFile(); } catch { /* 未找到随包 gw/node 时回退 process.execPath */ }
  const nodeBin = hasGwNode ? gwNode : process.execPath;
  const engine = String(env.CCAPP_ENGINE || env.APP_ENGINE || (isEnginePortsBound() ? getEngineName() : "") || engineProfile().engine).trim();
  const mcpEnv = [
    { name: "CCAPP_PRIV_SOCK", value: resolvePrivSock(env) },
    { name: "CCAPP_ENGINE", value: engine },
  ];
  if (hasGwNode && gwLib) {
    const usrLib = PREFIX ? path.join(PREFIX, "lib") : "";
    const ldPath = usrLib && usrLib !== gwLib && fs.existsSync(usrLib) ? `${gwLib}:${usrLib}` : gwLib;
    mcpEnv.push({ name: "LD_LIBRARY_PATH", value: ldPath });
  }
  if (env.CCAPP_EXEC === "loader") {
    const gwTx = gwLib ? path.join(gwLib, "libtermux-exec-linker-ld-preload.so") : "";
    if (gwTx && fs.existsSync(gwTx)) {
      const basePre = String(env.CCAPP_BIONIC_PRELOAD || "");
      const pre = basePre
        ? (basePre.includes("libtermux-exec-linker-ld-preload.so")
            ? basePre.replace(/[^:]*libtermux-exec-linker-ld-preload\.so/, gwTx)
            : `${basePre}:${gwTx}`)
        : gwTx;
      mcpEnv.push({ name: "LD_PRELOAD", value: pre });
    } else if (env.CCAPP_BIONIC_PRELOAD) {
      mcpEnv.push({ name: "LD_PRELOAD", value: String(env.CCAPP_BIONIC_PRELOAD) });
    }
    mcpEnv.push({ name: "TERMUX_EXEC__PROC_SELF_EXE", value: nodeBin });
    for (const k of ["TERMUX_APP__DATA_DIR", "TERMUX_APP__LEGACY_DATA_DIR", "TERMUX_EXEC__SYSTEM_LINKER_EXEC__MODE", "ANDROID__BUILD_VERSION_SDK"]) {
      if (env[k]) mcpEnv.push({ name: k, value: String(env[k]) });
    }
    const args = hasGwNode ? [nodeBin, "--openssl-config=/dev/null", f] : [nodeBin, f];
    return { name: "device", command: "/system/bin/linker64", args, env: mcpEnv };
  }
  const args = hasGwNode ? ["--openssl-config=/dev/null", f] : [f];
  return { name: "device", command: nodeBin, args, env: mcpEnv };
}

/** 开发端的 priv 状态：真跑一次 priv 'id -u'（rish → Shizuku），拿到 2000/0 才算就绪 */
export function devPrivStatus() {
  return new Promise((ok) => {
    execFile("priv", ["id -u"], { timeout: 8000, env: process.env }, (e, out, err) => {
      const uid = String(out || "").trim();
      if (uid === "2000" || uid === "0") return ok({ state: "ok", installed: true, running: true, granted: true, uid: +uid, wireless: false, paired: true, dev: true });
      const msg = String(err || out || (e && e.message) || "").trim();
      ok({
        state: /not running|binder|没在运行|isn't running/i.test(msg) ? "not_running" : "no_permission",
        installed: true, running: false, granted: false,
        wireless: false, paired: true, dev: true, message: msg.slice(0, 200),
      });
    });
  });
}

/** 问应用进程里的提权中转（Priv.java）。只在 hachineo 布局下存在 */
export function privCall(req, timeoutMs = 20000) {
  return new Promise((resolve) => {
    if (!PREFIX) {
      if (req.op === "status") return devPrivStatus().then(resolve);
      return resolve({ ok: false, state: "unsupported", message: tz("开发端的 Shizuku 由 Shizuku 应用自己管理（priv 走 rish）") });
    }
    const MAX_RESP = 16 << 20;
    const s = net.connect({ path: resolvePrivSock(process.env) }, () => s.write(JSON.stringify(req) + "\n"));
    const chunks = [];
    let bytes = 0, settled = false;
    const done = (v) => { if (settled) return; settled = true; clearTimeout(t); resolve(v); };
    const t = setTimeout(() => { s.destroy(); done({ ok: false, message: tz("超时") }); }, timeoutMs);
    t.unref?.();
    s.on("data", (d) => {
      if (settled) return;
      const b = Buffer.isBuffer(d) ? d : Buffer.from(d);
      bytes += b.length;
      if (bytes > MAX_RESP) { s.destroy(); done({ ok: false, message: "response too large" }); return; }
      chunks.push(b);
    });
    s.on("end", () => {
      const buf = Buffer.concat(chunks, bytes).toString("utf8");
      try { done(JSON.parse(buf)); } catch { done({ ok: false, message: buf.slice(0, 200) }); }
    });
    s.on("error", (e) => { done({ ok: false, state: "unreachable", message: e.message }); });
  });
}

/** 为设备工具结果补齐 Protocol v3 显式状态（submitted / prefilled / waiting_user / succeeded / cancelled / timed_out / unsupported）。 */
export function normalizePrivDeviceResponse(action, res) {
  const base = res && typeof res === "object" ? res : { ok: false, message: "invalid_response" };
  const outcome = classifyDeviceOutcome(action, base);
  return { ...base, status: outcome.status, executed: outcome.executed };
}

/** 带显式执行状态分类的设备工具提权调用（不改变既有 privCall 原始返回形状）。 */
export async function privDeviceCall(action, req, timeoutMs = 20000) {
  const res = await privCall(req, timeoutMs);
  return normalizePrivDeviceResponse(action, res);
}

/** 网关设备会话：串联 Protocol v3 握手协商、逐范围单次授权消费、即时撤销与重连隔离。 */
export function createDeviceBridgeSession({
  transport = privCall,
  now = Date.now,
  leaseTtlMs = 30_000,
  confirm = async () => true,
  connectionId = "",
} = {}) {
  const coord = createDeviceAuthCoordinator({ now, leaseTtlMs });
  let seq = 0;
  let active = null;

  async function handshake(clientHello = { protocolVersion: DEVICE_PROTOCOL_VERSION, buildId: DEVICE_BUILD_ID }) {
    const cid = (clientHello && clientHello.connection_id) || connectionId || `gw-${process.pid}-${++seq}`;
    const statusRes = await transport({ op: "dev_status" }, 5000);
    if (!statusRes || statusRes.ok !== true) {
      active = null;
      return { ok: false, status: "cancelled", executed: false, error: (statusRes && (statusRes.error || statusRes.message)) || "status_unavailable" };
    }
    const neg = negotiateDeviceHandshake(clientHello, statusRes);
    if (!neg.ok) {
      active = null;
      return { ok: false, status: "unsupported", executed: false, error: neg.error || "unsupported_protocol" };
    }
    let serverHandshake = null;
    if (Number(statusRes.protocolVersion || statusRes.protocol || 0) >= DEVICE_PROTOCOL_VERSION) {
      serverHandshake = await transport({
        op: "dev_handshake",
        protocolVersion: clientHello.protocolVersion,
        buildId: clientHello.buildId,
        features: clientHello.features,
        connection_id: cid,
      }, 5000);
      if (!serverHandshake || serverHandshake.ok !== true) {
        active = null;
        return {
          ok: false,
          status: (serverHandshake && serverHandshake.status) || "unsupported",
          executed: false,
          error: (serverHandshake && (serverHandshake.error || serverHandshake.message)) || "handshake_rejected",
        };
      }
    }
    const conn = coord.reconnect((serverHandshake && serverHandshake.connection_id) || cid);
    active = {
      connectionId: conn.connectionId,
      epoch: conn.epoch,
      serverEpoch: Number((serverHandshake && serverHandshake.revocation_epoch) || statusRes.revocationEpoch || 0),
      features: (serverHandshake && serverHandshake.features) || neg.features,
      protocolVersion: neg.protocolVersion,
      buildId: neg.buildId,
    };
    return { ok: true, status: "succeeded", ...active };
  }

  async function revoke(reason = "manual", notifyServer = true) {
    active = null;
    const rev = coord.revoke(reason);
    if (notifyServer) {
      try { await transport({ op: "dev_revoke", reason }, 3000); } catch { /* 服务端撤销通知失败时本地仍已撤销 */ }
    }
    return rev;
  }

  async function call(tool, args = {}, opts = {}) {
    if (!active) {
      return { ok: false, status: "cancelled", executed: false, error: "session_revoked" };
    }
    const scope = String(opts.scope || tool || "").trim();
    if (!scope || !Object.prototype.hasOwnProperty.call(active.features, scope)) {
      return { ok: false, status: "unsupported", executed: false, error: "unsupported_scope" };
    }
    if (active.features[scope] !== true) {
      return { ok: false, status: "unsupported", executed: false, error: "capability_disabled" };
    }
    const requestId = String(opts.requestId || `${active.connectionId}-${++seq}`);
    const reqEpoch = opts.epoch !== undefined ? opts.epoch : active.epoch;
    const reqRes = coord.requestConfirmation({ requestId, scope, connectionId: active.connectionId });
    if (!reqRes.ok) return reqRes;

    const approved = await confirm({ tool, scope, args, requestId, connectionId: active.connectionId, epoch: reqRes.epoch });
    const resolved = coord.resolveConfirmation({
      requestId,
      approved: approved === true,
      connectionId: active.connectionId,
      epoch: reqEpoch,
    });
    if (!resolved.ok) return resolved;

    const consumed = coord.consumeScopeLease({ requestId, scope, connectionId: active.connectionId });
    if (!consumed.ok) return consumed;

    const payload = {
      op: "dev",
      tool,
      args: args || {},
      connection_id: active.connectionId,
      request_id: requestId,
    };
    if (active.serverEpoch > 0) payload.revocation_epoch = active.serverEpoch;
    const raw = await transport(payload, opts.timeoutMs || 20000);
    if (raw && (raw.error === "session_revoked" || raw.error === "revoked_or_mismatched_epoch")) {
      active = null;
      coord.revoke(raw.error);
    }
    return normalizePrivDeviceResponse(tool, raw);
  }

  return {
    handshake,
    call,
    revoke,
    getSession: () => (active ? { ...active, features: { ...active.features } } : null),
    getEpoch: () => coord.getEpoch(),
  };
}
