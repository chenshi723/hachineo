import fs from "node:fs";
import { execFileSync } from "node:child_process";

// ── 设备信息：给 Claude 一份读准的硬件底子 ──
// 不给的话模型会拿型号去猜（群友的天玑 700 被说成骁龙 888）。芯片以系统属性和内核为准：
// ro.soc.*（安卓 12 起才有）→ ro.board.platform / ro.hardware（联发科是 mt6833 这种代号，高通是 taro 这种平台名）。
// 只在网关启动后第一次用到时读一遍，之后复用
let cached = null;
export function deviceFacts() {
  if (cached !== null) return cached;
  cached = "";
  const p = {};
  try {
    const out = execFileSync("/system/bin/getprop", [], { encoding: "utf8", timeout: 3000, maxBuffer: 4 << 20 });
    for (const m of out.matchAll(/^\[([^\]]+)\]: \[([^\]]*)\]$/gm)) p[m[1]] = m[2].trim();
  } catch { return cached; }
  const g = (...ks) => { for (const k of ks) if (p[k]) return p[k]; return ""; };
  const lines = [];
  const maker = g("ro.product.manufacturer"), brand = g("ro.product.brand"), model = g("ro.product.model");
  const market = g("ro.product.marketname", "ro.product.vendor.marketname", "ro.vendor.product.marketname", "ro.vivo.market.name",
    "ro.vendor.oplus.market.name", "ro.config.marketing_name", "ro.product.odm.marketname");
  lines.push(`- 机型：${maker}${brand && brand.toLowerCase() !== maker.toLowerCase() ? `（${brand}）` : ""} ${model}${market ? `，商品名「${market}」` : ""}`);
  lines.push(`- 系统：Android ${g("ro.build.version.release")}（SDK ${g("ro.build.version.sdk")}），${g("ro.product.cpu.abi")}`);
  const soc = [g("ro.soc.manufacturer"), g("ro.soc.model")].filter(Boolean).join(" ");
  const plat = [["ro.board.platform", g("ro.board.platform")], ["ro.hardware", g("ro.hardware")], ["ro.hardware.chipname", g("ro.hardware.chipname", "ro.chipname")]]
    .filter(([, v]) => v).map(([k, v]) => `${k}=${v}`).join("，");
  let hw = ""; try { hw = (fs.readFileSync("/proc/cpuinfo", "utf8").match(/^Hardware\s*:\s*(.+)$/m) || [])[1] || ""; } catch { /* 部分沙箱/平台不可读 /proc/cpuinfo 时省略 Hardware 字段 */ }
  lines.push(`- 芯片：${soc || "（系统未提供 ro.soc.model）"}${plat ? `；${plat}` : ""}${hw ? `；/proc/cpuinfo Hardware=${hw.trim()}` : ""}`);
  // CPU：按最高频率分簇，如 4×2.02 GHz + 3×2.75 GHz + 1×3.19 GHz
  try {
    const fq = {};
    for (const d of fs.readdirSync("/sys/devices/system/cpu").filter((x) => /^cpu\d+$/.test(x))) {
      let f = 0; try { f = Number(fs.readFileSync(`/sys/devices/system/cpu/${d}/cpufreq/cpuinfo_max_freq`, "utf8")); } catch { /* 受限内核不可读单核频率节点时按 0 归组 */ }
      fq[f] = (fq[f] || 0) + 1;
    }
    const n = Object.values(fq).reduce((a, b) => a + b, 0);
    const parts = Object.keys(fq).map(Number).sort((a, b) => a - b).filter((f) => f > 0).map((f) => `${fq[f]}×${(f / 1e6).toFixed(2)} GHz`);
    if (n) lines.push(`- CPU：${n} 核${parts.length ? `（${parts.join(" + ")}）` : ""}`);
  } catch { /* 非 Linux 或不可访问 /sys/devices/system/cpu 时跳过 CPU 核数行 */ }
  let gpu = "";
  try { gpu = fs.readFileSync("/sys/class/kgsl/kgsl-3d0/gpu_model", "utf8").trim(); } catch { /* 非高通 Adreno 设备无 kgsl sysfs 节点 */ }
  if (!gpu && fs.existsSync("/dev/kgsl-3d0")) gpu = "Adreno";
  if (!gpu && fs.existsSync("/dev/mali0")) gpu = "Mali";
  if (gpu) lines.push(`- GPU：${gpu}`);
  try {
    const kb = Number((fs.readFileSync("/proc/meminfo", "utf8").match(/^MemTotal:\s*(\d+)/m) || [])[1]);
    if (kb) lines.push(`- 内存：${(kb / 1048576).toFixed(1)} GB`);
  } catch { /* 不可读 /proc/meminfo 时省略内存行 */ }
  lines.push("- 说到这台设备的芯片、型号时以上面的读数为准，不要按机型编号去推测；平台代号（如 mt6833、taro）对应的商品名拿不准就照实说代号");
  cached = lines.join("\n");
  return cached;
}

// ── Protocol v3 受保护包 / 宿主包单一真源、握手协商、逐范围单次授权与显式结果分类 ──
export const KEEPASS2ANDROID_PREFIX = "keepass2android.";

export const DEVICE_PROTECTED_PACKAGES = new Set([
  "com.android.permissioncontroller", "com.google.android.permissioncontroller",
  "com.android.packageinstaller", "com.google.android.packageinstaller",
  "com.miui.packageinstaller", "com.miui.securitycenter",
  "com.oplus.appdetail", "com.vivo.permissionmanager", "com.huawei.systemmanager",
  "com.android.vpndialogs", "com.android.credentialmanager", "com.android.keychain",
  "com.eg.android.AlipayGphone", "com.unionpay", "com.paypal.android.p2pmobile",
  "com.google.android.apps.walletnfcrel", "com.mipay.wallet", "com.huawei.wallet",
  "com.finshell.wallet", "com.nearme.atlas", "com.vivo.wallet",
  "com.icbc", "com.chinamworld.main", "com.chinamworld.bocmbci", "com.android.bankabc",
  "com.bankcomm.Bankcomm", "cmb.pb", "com.yitong.mbank.psbc", "com.ecitic.bank.mobile",
  "cn.com.spdb.mobilebank.per", "cn.com.cmbc.newmbank", "com.cebbank.mobile.cemb",
  "com.pingan.paces.ccms", "com.cib.cibmb", "com.hxb.mobile.client",
  "com.webank.wemoney", "com.mybank.android.phone", "hk.com.hsbc.hsbchkmobilebanking", "com.chase.sig.android",
  "com.google.android.apps.authenticator2", "com.azure.authenticator", "com.duosecurity.duomobile",
  "com.authy.authy", "com.beemdevelopment.aegis", "org.fedorahosted.freeotp", "org.fedorahosted.freeotpplus",
  "me.jmh.authenticatorpro", "com.twofasapp",
  "com.x8bit.bitwarden", "com.agilebits.onepassword", "com.dashlane", "com.lastpass.lpandroid",
  "proton.android.pass", "com.kunzisoft.keepass.free", "com.kunzisoft.keepass.libre",
]);

export const DEVICE_COMPANION_HOST_PACKAGES = new Set(["ha.chi.neo", "ha.chi.codnexture"]);
export const DEVICE_HOST_PACKAGES = new Set(["ha.chi.neo", "ha.chi.codnexture", "ha.chi.mia", "cc.codroid", "cc.fork.v4"]);
export const DEVICE_SYSTEM_BLOCKED_PACKAGES = new Set(["com.android.systemui", "com.local.droidhand"]);

export function isProtectedDevicePackage(pkg, opts = {}) {
  const p = typeof pkg === "string" ? pkg.trim() : "";
  if (!p) return false;
  const caller = typeof opts?.currentCallerPkg === "string" && opts.currentCallerPkg.trim()
    ? opts.currentCallerPkg.trim()
    : String(process.env.DROIDHAND_CALLER_PACKAGE || process.env.CCAPP_PACKAGE || "").trim();
  if (caller && p === caller) return true;
  return DEVICE_PROTECTED_PACKAGES.has(p)
    || p.startsWith(KEEPASS2ANDROID_PREFIX)
    || DEVICE_HOST_PACKAGES.has(p)
    || DEVICE_SYSTEM_BLOCKED_PACKAGES.has(p);
}

export const DEVICE_PROTOCOL_VERSION = 3;
export const DEVICE_BUILD_ID = "hachineo-gateway-device-p3";

export const DEVICE_CAPABILITY_OWNERS = Object.freeze({
  device_status: "host.devicetools",
  notify: "host.devicetools",
  open: "host.devicetools",
  share_file: "host.devicetools",
  app_list: "host.devicetools",
  screen_read: "bridge.a11y",
  screenshot: "bridge.a11y",
  screen_tap: "bridge.a11y",
  screen_swipe: "bridge.a11y",
  screen_input: "bridge.a11y",
  screen_type: "host.a11y",
  screen_key: "host.a11y",
  clipboard_read: "host.devicetools",
  clipboard_write: "host.devicetools",
  clipboard: "bridge.clipboard",
  joint_action: "bridge.batch",
  vscreen: "core.vscreen",
  ime: "bridge.ime",
  notifications: "bridge.notifications",
  intent_open: "bridge.intent",
  intent_share: "bridge.intent",
});

const LEGACY_PROVEN_DEVICE_FEATURES = new Set([
  "device_status", "notify", "open", "app_list",
  "screen_read", "screenshot", "screen_tap", "screen_swipe", "screen_input",
  "clipboard_read", "clipboard_write", "clipboard", "intent_open", "intent_share",
]);

export const DEVICE_OUTCOME_STATUSES = Object.freeze([
  "submitted", "prefilled", "waiting_user", "succeeded", "cancelled", "timed_out", "unsupported",
]);

const PREFILL_ONLY_ACTIONS = new Set([
  "open", "dial", "sms", "email", "calendar_event",
  "share", "share_file", "share_text", "intent_start", "intent_share",
]);

/** Protocol v3 握手与能力协商：未知/无归属能力默认不可用；旧客户端仅开启双方已证明保守交集。 */
export function negotiateDeviceHandshake(clientHello, serverState = null) {
  if (!clientHello || typeof clientHello !== "object" || Array.isArray(clientHello)) {
    return { ok: false, status: "unsupported", error: "invalid_handshake" };
  }
  const clientVer = clientHello.protocolVersion;
  if (typeof clientVer !== "number" || !Number.isInteger(clientVer) || clientVer <= 0 || clientVer > DEVICE_PROTOCOL_VERSION) {
    return { ok: false, status: "unsupported", error: "unsupported_protocol" };
  }
  const clientBuild = typeof clientHello.buildId === "string" ? clientHello.buildId.trim() : "";
  if (!clientBuild) {
    return { ok: false, status: "unsupported", error: "missing_build_id" };
  }
  if (clientHello.features !== undefined && (typeof clientHello.features !== "object" || clientHello.features === null || Array.isArray(clientHello.features))) {
    return { ok: false, status: "unsupported", error: "invalid_features" };
  }
  const srv = serverState && typeof serverState === "object" ? serverState : {};
  const srvVer = Number.isInteger(srv.protocolVersion) && srv.protocolVersion > 0
    ? Math.min(DEVICE_PROTOCOL_VERSION, srv.protocolVersion)
    : DEVICE_PROTOCOL_VERSION;
  const srvBuild = typeof srv.buildId === "string" && srv.buildId.trim() ? srv.buildId.trim() : DEVICE_BUILD_ID;
  const srvFeats = srv.features && typeof srv.features === "object" ? srv.features : {};
  const legacyClient = clientVer < DEVICE_PROTOCOL_VERSION || clientHello.features === undefined;
  const features = {};
  for (const cap of Object.keys(DEVICE_CAPABILITY_OWNERS)) {
    const srvOk = srvFeats[cap] === true;
    const cliOk = legacyClient ? LEGACY_PROVEN_DEVICE_FEATURES.has(cap) : clientHello.features[cap] === true;
    features[cap] = Boolean(srvOk && cliOk);
  }
  return {
    ok: true,
    protocolVersion: Math.min(srvVer, clientVer),
    buildId: srvBuild,
    legacyClient,
    features,
  };
}

/** 显式区分执行结果：打开预填与通知永不标作 succeeded。 */
export function classifyDeviceOutcome(action, result) {
  const act = String(action || "").trim().toLowerCase();
  const r = result && typeof result === "object" ? result : {};
  if (r.ok === true) {
    if (PREFILL_ONLY_ACTIONS.has(act) || r.shown === "opened" || r.shown === "notification") {
      if (r.shown === "notification" || r.status === "waiting_user") {
        return { status: "waiting_user", executed: false };
      }
      return { status: "prefilled", executed: false };
    }
    if (r.submitted === true || r.status === "submitted") {
      return { status: "submitted", executed: false };
    }
    if (r.status === "waiting_user") {
      return { status: "waiting_user", executed: false };
    }
    return { status: "succeeded", executed: true };
  }
  const err = String(r.error || "").trim().toLowerCase();
  const state = String(r.state || "").trim().toLowerCase();
  if (r.dry_run === true || err === "dry_run_preview" || err === "confirmation_required" || r.status === "waiting_user") {
    return { status: "waiting_user", executed: false };
  }
  if (state === "unsupported" || r.status === "unsupported" || err === "unsupported" || err === "unsupported_protocol" || err === "unsupported_scope" || err === "capability_disabled" || err === "missing_build_id" || err === "invalid_features") {
    return { status: "unsupported", executed: false };
  }
  if (r.status === "timed_out" || /timeout|timed_out/.test(err)) {
    return { status: "timed_out", executed: false };
  }
  return { status: "cancelled", executed: false };
}

/** 逐范围单次授权协调器：单次同意绝不延展为会话授权；切后台/降权/退出/断连/停用/急停即时撤销，重连绝不恢复。 */
export function createDeviceAuthCoordinator({ now = Date.now, leaseTtlMs = 30_000 } = {}) {
  let epoch = 1;
  let activeConnectionId = null;
  const pending = new Map();
  const granted = new Map();
  const seenRequestIds = new Set();

  function reconnect(connectionId) {
    activeConnectionId = typeof connectionId === "string" && connectionId.trim() ? connectionId.trim() : null;
    return { ok: true, connectionId: activeConnectionId, epoch };
  }

  function revoke(reason = "revoked") {
    epoch += 1;
    pending.clear();
    granted.clear();
    return { revoked: true, reason: String(reason || "revoked"), epoch };
  }

  function requestConfirmation({ requestId, scope, connectionId } = {}) {
    const cap = typeof scope === "string" ? scope.trim() : "";
    if (!cap || !Object.prototype.hasOwnProperty.call(DEVICE_CAPABILITY_OWNERS, cap)) {
      return { ok: false, status: "unsupported", error: "unsupported_scope", executed: false };
    }
    const rid = typeof requestId === "string" ? requestId.trim() : "";
    const cid = typeof connectionId === "string" ? connectionId.trim() : "";
    if (!rid || !cid) {
      return { ok: false, status: "cancelled", error: "invalid_request", executed: false };
    }
    if (seenRequestIds.has(rid)) {
      return { ok: false, status: "cancelled", error: "duplicate_request_id", executed: false };
    }
    if (seenRequestIds.size >= 2048) {
      const oldest = seenRequestIds.values().next().value;
      if (oldest !== undefined) seenRequestIds.delete(oldest);
    }
    seenRequestIds.add(rid);
    const expiresAt = Number(now()) + Math.max(1, Number(leaseTtlMs) || 30_000);
    pending.set(rid, { requestId: rid, scope: cap, connectionId: cid, epoch, expiresAt });
    return { ok: true, status: "waiting_user", requestId: rid, scope: cap, connectionId: cid, epoch, executed: false };
  }

  function resolveConfirmation({ requestId, approved, connectionId, epoch: reqEpoch } = {}) {
    const rid = typeof requestId === "string" ? requestId.trim() : "";
    const entry = pending.get(rid);
    pending.delete(rid);
    if (!entry) {
      return { ok: false, status: "cancelled", error: "stale_or_missing_request", executed: false };
    }
    if (entry.epoch !== epoch || (reqEpoch !== undefined && reqEpoch !== epoch) || entry.connectionId !== connectionId) {
      return { ok: false, status: "cancelled", error: "revoked_or_mismatched_epoch", executed: false };
    }
    if (Number(now()) > entry.expiresAt) {
      return { ok: false, status: "timed_out", error: "confirmation_timed_out", executed: false };
    }
    if (approved !== true) {
      return { ok: false, status: "cancelled", error: "user_denied", executed: false };
    }
    const expiresAt = Number(now()) + Math.max(1, Number(leaseTtlMs) || 30_000);
    granted.set(rid, { scope: entry.scope, connectionId: entry.connectionId, epoch, expiresAt });
    return { ok: true, status: "waiting_user", granted: true, requestId: rid, scope: entry.scope, epoch, executed: false };
  }

  function consumeScopeLease({ requestId, scope, connectionId } = {}) {
    const rid = typeof requestId === "string" ? requestId.trim() : "";
    const entry = granted.get(rid);
    if (!entry || entry.epoch !== epoch) {
      granted.delete(rid);
      return { ok: false, status: "cancelled", error: "lease_missing_or_revoked", executed: false };
    }
    if (Number(now()) > entry.expiresAt) {
      granted.delete(rid);
      return { ok: false, status: "timed_out", error: "lease_timed_out", executed: false };
    }
    if (entry.scope !== scope || entry.connectionId !== connectionId) {
      return { ok: false, status: "cancelled", error: "scope_or_connection_mismatch", executed: false };
    }
    granted.delete(rid);
    return { ok: true, status: "succeeded", executed: true, scope: entry.scope, requestId: rid, epoch };
  }

  return {
    reconnect,
    revoke,
    requestConfirmation,
    resolveConfirmation,
    consumeScopeLease,
    getEpoch: () => epoch,
    getActiveConnectionId: () => activeConnectionId,
  };
}
