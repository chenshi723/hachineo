// ─────────────────────────────────────────────────────────────────────
//  provider-util.mjs —— 厂商 URL/并发工具、防 SSRF、DNS 钉死、恒定时间鉴权与 Android CA（L0 纯叶模块）
//
//  严格零内部相对路径 import（仅 node:* 内置），供 codex-proxy / install-codex 等共享。
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import dns from "node:dns";
import fs from "node:fs";
import net from "node:net";
import path from "node:path";

export const DEFAULT_OPENAI_MAX_CONCURRENCY = 6;
export const MIN_OPENAI_MAX_CONCURRENCY = 1;
export const MAX_OPENAI_MAX_CONCURRENCY = 16;
export const OPENAI_MODEL_RE = /^(?!.*:\/\/)[A-Za-z0-9_][A-Za-z0-9_.:/@+-]{0,199}$/;

const APEX_CA_DIR = "/apex/com.android.conscrypt/cacerts";
const SYSTEM_CA_DIR = "/system/etc/security/cacerts";
const ANDROID_CA_FILE_RE = /^[0-9a-f]{8}\.\d+$/;
const MAX_CA_FILE_BYTES = 65536;

// RFC / IANA 特殊用途地址表（依据 2026 IANA IPv4/IPv6 Special-Purpose Registry）
const BLOCKED_IPV4_CIDRS = [
  ["0.0.0.0", 8],
  ["10.0.0.0", 8],
  ["100.64.0.0", 10],
  ["127.0.0.0", 8],
  ["169.254.0.0", 16],
  ["172.16.0.0", 12],
  ["192.0.0.0", 24],
  ["192.0.2.0", 24],
  ["192.88.99.0", 24],
  ["192.168.0.0", 16],
  ["198.18.0.0", 15],
  ["198.51.100.0", 24],
  ["203.0.113.0", 24],
  ["224.0.0.0", 4],
  ["240.0.0.0", 4],
  ["255.255.255.255", 32],
];

const BLOCKED_IPV6_CIDRS = [
  ["::", 128],
  ["::1", 128],
  ["::ffff:0:0:0", 96],
  ["64:ff9b::", 96],
  ["64:ff9b:1::", 48],
  ["100::", 64],
  ["100:0:0:1::", 64],
  ["2001::", 23],
  ["2001::", 32],
  ["2001:2::", 48],
  ["2001:db8::", 32],
  ["2002::", 16],
  ["3fff::", 20],
  ["5f00::", 16],
  ["fc00::", 7],
  ["fe80::", 10],
  ["fec0::", 10],
  ["ff00::", 8],
];

/** 规范化 OpenAI / Responses 接口地址：仅允许 http(s)、禁止内嵌凭据、空路径补 /v1 */
export function normalizeBase(raw) {
  let u;
  try {
    u = new URL(String(raw || "").trim());
  } catch {
    throw new Error("Base URL must start with http:// or https://");
  }
  if (u.protocol !== "https:" && u.protocol !== "http:") {
    throw new Error("Base URL must start with http:// or https://");
  }
  if (u.username || u.password) {
    throw new Error("Base URL must not contain credentials");
  }
  u.search = "";
  u.hash = "";
  let p = u.pathname.replace(/\/+$/, "");
  if (!p) p = "/v1";
  return u.origin + p;
}

export function chatUrl(base) {
  const b = normalizeBase(base);
  if (/\/chat\/completions$/.test(b)) return b;
  return b.replace(/\/responses$/, "") + "/chat/completions";
}

export function responsesUrl(base) {
  const b = normalizeBase(base);
  if (/\/responses$/.test(b)) return b;
  return b.replace(/\/(?:chat\/completions|responses\/compact)$/, "") + "/responses";
}

export function responsesCompactUrl(base) {
  const b = normalizeBase(base);
  if (/\/responses\/compact$/.test(b)) return b;
  return responsesUrl(b) + "/compact";
}

export function modelsUrlOf(base) {
  const b = normalizeBase(base);
  if (/\/(?:chat\/completions|responses)$/.test(b)) {
    return b.replace(/\/(?:chat\/completions|responses)$/, "/models");
  }
  return b + "/models";
}

export function parseMaxConcurrency(raw) {
  let n;
  if (typeof raw === "number") {
    n = raw;
  } else if (typeof raw === "string") {
    const t = raw.trim();
    if (!/^\d+$/.test(t)) return null;
    n = Number(t);
  } else {
    return null;
  }
  if (!Number.isInteger(n) || n < MIN_OPENAI_MAX_CONCURRENCY || n > MAX_OPENAI_MAX_CONCURRENCY) {
    return null;
  }
  return n;
}

export function normalizeMaxConcurrency(raw) {
  return parseMaxConcurrency(raw) ?? DEFAULT_OPENAI_MAX_CONCURRENCY;
}

/** 线性时间无 ReDoS 脱敏（兼容 redactKey(raw) 与 redactKey(text, secret) 两种调用） */
export function redactKey(raw, secret = "") {
  let s = String(raw == null ? "" : raw);
  const k = secret == null ? "" : String(secret);
  if (k.length >= 8) {
    s = s.split(k).join("[REDACTED]");
    const enc = encodeURIComponent(k);
    if (enc !== k) s = s.split(enc).join("[REDACTED]");
    const encLower = enc.replace(/%[0-9A-F]{2}/g, (m) => m.toLowerCase());
    if (encLower !== enc && encLower !== k) s = s.split(encLower).join("[REDACTED]");
  }
  s = s.replace(/\b(https?|socks5h?)(:\/\/)([^:@/\s]{1,128}:[^@/\s]{1,256})(@)/gi, "$1$2[REDACTED:PROXY_AUTH]$4");
  s = s.replace(/\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{8,2048}/gi, "$1 [REDACTED:AUTH]");
  s = s.replace(/\bsk-(?:proj|svcacct|admin)-[A-Za-z0-9_-]{20,200}\b/g, "[REDACTED:OPENAI_KEY]");
  s = s.replace(/\bsk-[A-Za-z0-9_-]{8,200}\b/g, "[REDACTED:KEY]");
  s = s.replace(/\beyJ[A-Za-z0-9_-]{10,500}\.[A-Za-z0-9_-]{10,2000}\.[A-Za-z0-9_-]{10,500}\b/g, "[REDACTED:JWT]");
  return s;
}

/** 构造覆盖全量 RFC/IANA IPv4 与 IPv6 保留/私网/转换段的 net.BlockList */
export function createSsrfBlockList(opts = {}) {
  const allowLoopback = opts?.allowLoopback === true;
  const bl = new net.BlockList();
  for (const [addr, prefix] of BLOCKED_IPV4_CIDRS) {
    if (allowLoopback && addr === "127.0.0.0") continue;
    bl.addSubnet(addr, prefix, "ipv4");
  }
  for (const [addr, prefix] of BLOCKED_IPV6_CIDRS) {
    if (allowLoopback && addr === "::1") continue;
    bl.addSubnet(addr, prefix, "ipv6");
  }
  return bl;
}

const DEFAULT_STRICT_BLOCKLIST = createSsrfBlockList({ allowLoopback: false });
const DEFAULT_LOOPBACK_BLOCKLIST = createSsrfBlockList({ allowLoopback: true });

function parseIpv4Part(part) {
  if (!part) return null;
  if (/^0[xX][0-9a-fA-F]+$/.test(part)) {
    const v = Number.parseInt(part.slice(2), 16);
    return Number.isSafeInteger(v) ? v : null;
  }
  if (/^0[0-7]+$/.test(part)) {
    const v = Number.parseInt(part, 8);
    return Number.isSafeInteger(v) ? v : null;
  }
  if (/^(?:0|[1-9][0-9]*)$/.test(part)) {
    const v = Number.parseInt(part, 10);
    return Number.isSafeInteger(v) ? v : null;
  }
  return null;
}

/** 解析标准及非标准 IPv4（十进制整数 / 八进制 / 十六进制 / 1–3 段简写），返回规范点分四段或 null */
function parseFlexibleIpv4(raw) {
  if (!raw || raw.includes(":")) return null;
  const trimmed = raw.endsWith(".") ? raw.slice(0, -1) : raw;
  if (!trimmed || trimmed.includes("..")) return null;
  const parts = trimmed.split(".");
  if (parts.length < 1 || parts.length > 4) return null;
  const nums = [];
  for (const p of parts) {
    const v = parseIpv4Part(p);
    if (v === null || v < 0) return null;
    nums.push(v);
  }
  let val = 0;
  if (nums.length === 1) {
    if (nums[0] > 0xffffffff) return null;
    val = nums[0];
  } else if (nums.length === 2) {
    if (nums[0] > 0xff || nums[1] > 0xffffff) return null;
    val = ((nums[0] << 24) >>> 0) + nums[1];
  } else if (nums.length === 3) {
    if (nums[0] > 0xff || nums[1] > 0xff || nums[2] > 0xffff) return null;
    val = (((nums[0] << 24) | (nums[1] << 16)) >>> 0) + nums[2];
  } else {
    if (nums.some((x) => x > 0xff)) return null;
    val = (((nums[0] << 24) | (nums[1] << 16) | (nums[2] << 8) | nums[3]) >>> 0);
  }
  return `${(val >>> 24) & 0xff}.${(val >>> 16) & 0xff}.${(val >>> 8) & 0xff}.${val & 0xff}`;
}

/** 将合法 IPv6 字符串解析为 8 个 16-bit 整数（支持 :: 压缩及尾随点分 IPv4） */
function parseIpv6Groups(raw) {
  if (!raw || !raw.includes(":")) return null;
  const doubleCount = raw.split("::").length - 1;
  if (doubleCount > 1) return null;
  const expandSide = (side) => {
    if (!side) return [];
    const tokens = side.split(":");
    const out = [];
    for (let i = 0; i < tokens.length; i++) {
      const tok = tokens[i];
      if (!tok) return null;
      if (tok.includes(".")) {
        if (i !== tokens.length - 1) return null;
        const v4 = parseFlexibleIpv4(tok);
        if (!v4) return null;
        const o = v4.split(".").map(Number);
        out.push((o[0] << 8) | o[1], (o[2] << 8) | o[3]);
      } else {
        if (!/^[0-9a-fA-F]{1,4}$/.test(tok)) return null;
        out.push(Number.parseInt(tok, 16));
      }
    }
    return out;
  };
  if (doubleCount === 0) {
    const g = expandSide(raw);
    return g && g.length === 8 ? g : null;
  }
  const [leftStr, rightStr] = raw.split("::");
  const left = expandSide(leftStr);
  const right = expandSide(rightStr);
  if (!left || !right || left.length + right.length >= 8) return null;
  const missing = 8 - left.length - right.length;
  return [...left, ...new Array(missing).fill(0), ...right];
}

function groupsToIpv4(hi16, lo16) {
  return `${(hi16 >>> 8) & 0xff}.${hi16 & 0xff}.${(lo16 >>> 8) & 0xff}.${lo16 & 0xff}`;
}

function stripIpDecorators(raw) {
  let s = String(raw).trim();
  if (s.startsWith("[") && s.endsWith("]")) s = s.slice(1, -1);
  const zoneIdx = s.indexOf("%");
  if (zoneIdx >= 0) s = s.slice(0, zoneIdx);
  return s.trim();
}

function isLoopbackIpv4(v4) {
  return typeof v4 === "string" && v4.startsWith("127.");
}

function isTunFakeIpV4(addr) {
  if (typeof addr !== "string") return false;
  const m = /^198\.(18|19)\.(\d{1,3})\.(\d{1,3})$/.exec(addr);
  return !!m && Number(m[2]) <= 255 && Number(m[3]) <= 255;
}

/**
 * 常见 Android 代理 TUN IPv6 Fake-IP 段（仅在 HTTPS 域名解析 allowTunFakeIp=true 下放行，严禁直连字面量与明文 HTTP）：
 * - fc00::/18（Clash / Mihomo / sing-box 默认）
 * - fd00::/18（v2rayNG / Xray / NekoBox / Exclave / Hiddify / sing-box 常用，如 fd00::1811）
 * - fdfe:dcba:9876::/64（Surge / Shadowrocket / 部分 Clash 订阅常用）
 * 继续严格封锁常规 RFC 4193 内网 ULA（如 fd12:...、fd00:4000::+、fc00:4000::+、fc40::/10）及 link-local fe80::/10。
 */
function isTunFakeIpV6Groups(groups) {
  if (!Array.isArray(groups) || groups.length !== 8) return false;
  if ((groups[0] === 0xfc00 || groups[0] === 0xfd00) && (groups[1] & 0xc000) === 0) return true;
  if (groups[0] === 0xfdfe && groups[1] === 0xdcba && groups[2] === 0x9876 && groups[3] === 0x0000) return true;
  return false;
}

function checkIpv4Blocked(v4, allowLoopback, blockList) {
  if (allowLoopback && isLoopbackIpv4(v4)) return false;
  const bl = blockList || (allowLoopback ? DEFAULT_LOOPBACK_BLOCKLIST : DEFAULT_STRICT_BLOCKLIST);
  return bl.check(v4, "ipv4");
}

/**
 * 判断 IP（含 IPv4 简写/八进制/整型、IPv6 zone id、::ffff 映射、NAT64、6to4、Teredo）是否被 SSRF 封禁。
 * 无法解析的畸形输入默认 fail-closed 返回 true。
 */
export function isBlockedIp(ip, opts = {}) {
  if (typeof ip !== "string" || !ip.trim()) return true;
  const allowLoopback = opts?.allowLoopback === true;
  const allowTunFakeIp = opts?.allowTunFakeIp === true;
  const bl = opts?.blockList || (allowLoopback ? DEFAULT_LOOPBACK_BLOCKLIST : DEFAULT_STRICT_BLOCKLIST);
  const clean = stripIpDecorators(ip);
  if (!clean) return true;

  // 1. 先处理 IPv4（含非标准八进制/十六进制/整数/简写防绕过）
  if (!clean.includes(":")) {
    const v4 = parseFlexibleIpv4(clean);
    if (!v4) return true;
    if (allowTunFakeIp && isTunFakeIpV4(v4)) return false;
    return checkIpv4Blocked(v4, allowLoopback, bl);
  }

  // 2. 处理 IPv6（解包校验内嵌 IPv4 + 全量 IANA BlockList）
  const groups = parseIpv6Groups(clean);
  if (!groups) return true;
  const canonicalV6 = groups.map((g) => g.toString(16)).join(":");

  // ::1 回环显式判断
  const isV6Loopback = groups[0] === 0 && groups[1] === 0 && groups[2] === 0 && groups[3] === 0
    && groups[4] === 0 && groups[5] === 0 && groups[6] === 0 && groups[7] === 1;
  if (isV6Loopback) return !allowLoopback;

  // ::ffff:0:0/96 (IPv4-mapped IPv6，含 ::ffff:127.0.0.1 与 ::ffff:7f00:1) 解包校验内嵌 IPv4
  const isV4Mapped = groups[0] === 0 && groups[1] === 0 && groups[2] === 0 && groups[3] === 0
    && groups[4] === 0 && groups[5] === 0xffff;
  if (isV4Mapped) {
    const embedded = groupsToIpv4(groups[6], groups[7]);
    return checkIpv4Blocked(embedded, allowLoopback, bl);
  }

  // ::/96 历史 IPv4-compatible IPv6（除 ::1 外一律解包并阻断）
  const isV4Compat = groups[0] === 0 && groups[1] === 0 && groups[2] === 0
    && groups[3] === 0 && groups[4] === 0 && groups[5] === 0;
  if (isV4Compat) return true;

  // 64:ff9b::/96 (NAT64 well-known) 与 64:ff9b:1::/48 (NAT64 local-use) 解包校验内嵌 IPv4
  if (groups[0] === 0x0064 && groups[1] === 0xff9b) {
    if (groups[2] === 0 && groups[3] === 0 && groups[4] === 0 && groups[5] === 0) {
      const embedded = groupsToIpv4(groups[6], groups[7]);
      if (checkIpv4Blocked(embedded, allowLoopback, bl)) return true;
      return bl.check(canonicalV6, "ipv6");
    }
    if (groups[2] === 0x0001) {
      const embeddedTail = groupsToIpv4(groups[6], groups[7]);
      if (checkIpv4Blocked(embeddedTail, allowLoopback, bl)) return true;
      return bl.check(canonicalV6, "ipv6");
    }
  }

  // 2002::/16 (6to4) 解包 groups[1..2] 内嵌 IPv4
  if (groups[0] === 0x2002) {
    const embedded = groupsToIpv4(groups[1], groups[2]);
    if (checkIpv4Blocked(embedded, allowLoopback, bl)) return true;
    return bl.check(canonicalV6, "ipv6");
  }

  // 2001:0000::/32 (Teredo) 解包取反后的低 32 位客户端 IPv4
  if (groups[0] === 0x2001 && groups[1] === 0x0000) {
    const embedded = groupsToIpv4((~groups[6]) & 0xffff, (~groups[7]) & 0xffff);
    if (checkIpv4Blocked(embedded, allowLoopback, bl)) return true;
    return bl.check(canonicalV6, "ipv6");
  }

  if (allowTunFakeIp && isTunFakeIpV6Groups(groups)) return false;
  return bl.check(canonicalV6, "ipv6");
}

function ssrfError(message) {
  const err = new Error(message);
  err.code = "ERR_SSRF_BLOCKED";
  return err;
}

/** 按 Happy Eyeballs 交替排列已通过 SSRF 校验的 IPv6/IPv4 候选集合（去重，保留各族内 DNS 顺序） */
function orderHappyEyeballs(records) {
  const v4 = [];
  const v6 = [];
  const seen = new Set();
  let firstFamily = 0;
  for (const rec of records) {
    if (!rec?.address || seen.has(rec.address)) continue;
    seen.add(rec.address);
    if (!firstFamily) firstFamily = rec.family;
    if (rec.family === 6) v6.push(rec);
    else v4.push(rec);
  }
  if (!v4.length) return v6;
  if (!v6.length) return v4;
  const first = firstFamily === 6 ? v6 : v4;
  const second = firstFamily === 6 ? v4 : v6;
  const out = [];
  const len = Math.max(first.length, second.length);
  for (let i = 0; i < len; i++) {
    if (i < first.length) out.push(first[i]);
    if (i < second.length) out.push(second[i]);
  }
  return out;
}

function makePinnedLookup(expectedHost, candidates) {
  const normExpected = stripIpDecorators(expectedHost).replace(/\.+$/, "").toLowerCase();
  const list = Array.isArray(candidates) ? candidates : [];
  return function pinnedLookup(host, options, cb) {
    let callback = cb;
    let opts = options;
    if (typeof options === "function") {
      callback = options;
      opts = {};
    }
    const normReq = stripIpDecorators(String(host || "")).replace(/\.+$/, "").toLowerCase();
    if (normReq !== normExpected) {
      callback(ssrfError(`Pinned lookup host mismatch: ${normReq}`));
      return;
    }
    const wantFam = opts && (opts.family === 4 || opts.family === 6) ? opts.family : 0;
    const matched = wantFam ? list.filter((c) => c.family === wantFam) : list;
    if (opts && opts.all) {
      callback(null, (matched.length ? matched : list).map((c) => ({ address: c.address, family: c.family })));
      return;
    }
    const chosen = matched[0] || list[0];
    if (!chosen) {
      callback(ssrfError(`No pinned address available for ${normReq}`));
      return;
    }
    callback(null, chosen.address, chosen.family);
  };
}

/**
 * 解析并钉死目标主机全部安全 IP（单次 dns.lookup({ all: true, verbatim: true })，任一记录命中黑名单即整体拒绝），
 * 返回 { hostname, ip, address, family, addresses, lookup } 供 Happy Eyeballs 回退并杜绝 DNS Rebinding。
 */
export async function resolveAndPinHost(hostname, opts = {}) {
  const allowLoopback = opts?.allowLoopback === true;
  const allowTunFakeIp = opts?.allowTunFakeIp === true;
  const bl = opts?.blockList || (allowLoopback ? DEFAULT_LOOPBACK_BLOCKLIST : DEFAULT_STRICT_BLOCKLIST);
  const lookupFn = typeof opts?.lookupFn === "function"
    ? opts.lookupFn
    : (h, o) => dns.promises.lookup(h, o);

  if (typeof hostname !== "string" || !hostname.trim()) {
    throw ssrfError("Empty hostname rejected by SSRF guard");
  }
  const stripped = stripIpDecorators(hostname).replace(/\.+$/, "");
  if (!stripped || /[\s\x00-\x1f\x7f/@]/.test(stripped)) {
    throw ssrfError("Invalid hostname rejected by SSRF guard");
  }

  // 直接 IP 字面量（含非标准八进制/整数/简写 IPv4 与 IPv6；不豁免 Fake-IP）
  const looksLikeNonStdV4 = !stripped.includes(":") && /^[0-9a-fA-FxX.]+$/.test(stripped) && parseFlexibleIpv4(stripped) !== null;
  if (net.isIP(stripped) || looksLikeNonStdV4) {
    if (isBlockedIp(stripped, { allowLoopback, blockList: bl })) {
      throw ssrfError(`Blocked IP literal: ${stripped}`);
    }
    const canonical = stripped.includes(":") ? stripped : parseFlexibleIpv4(stripped);
    const family = stripped.includes(":") ? 6 : 4;
    const single = [{ address: canonical, family }];
    return {
      hostname: stripped,
      ip: canonical,
      address: canonical,
      family,
      addresses: single,
      lookup: makePinnedLookup(stripped, single),
    };
  }

  const lower = stripped.toLowerCase();
  if (!allowLoopback && (lower === "localhost" || lower.endsWith(".localhost") || lower.endsWith(".local") || lower.endsWith(".internal"))) {
    throw ssrfError(`Blocked local hostname: ${stripped}`);
  }

  let rawRecords;
  try {
    rawRecords = await lookupFn(stripped, { all: true, verbatim: true });
  } catch (err) {
    const e = new Error(`DNS lookup failed for ${stripped}: ${err?.message || err}`);
    e.code = err?.code || "ERR_DNS_LOOKUP";
    throw e;
  }

  const list = Array.isArray(rawRecords) ? rawRecords : (rawRecords ? [rawRecords] : []);
  if (!list.length) {
    throw ssrfError(`DNS lookup returned no records for ${stripped}`);
  }

  const validated = [];
  for (const rec of list) {
    const addr = typeof rec === "string" ? rec : rec?.address;
    if (typeof addr !== "string" || isBlockedIp(addr, { allowLoopback, allowTunFakeIp, blockList: bl })) {
      throw ssrfError(`DNS record for ${stripped} resolved to blocked IP: ${addr}`);
    }
    const fam = rec?.family === 6 || addr.includes(":") ? 6 : 4;
    validated.push({ address: addr, family: fam });
  }

  const ordered = orderHappyEyeballs(validated);
  const pinned = ordered[0];
  return {
    hostname: stripped,
    ip: pinned.address,
    address: pinned.address,
    family: pinned.family,
    addresses: ordered,
    lookup: makePinnedLookup(stripped, ordered),
  };
}

/** 恒定时间比对：先对双方做 SHA-256 32 字节摘要再 timingSafeEqual，消除长度侧信道 */
export function sha256TimingSafeEqual(a, b) {
  const toBuf = (v) => (Buffer.isBuffer(v) ? v : (v instanceof Uint8Array ? Buffer.from(v) : Buffer.from(String(v ?? ""), "utf8")));
  const da = crypto.createHash("sha256").update(toBuf(a)).digest();
  const db = crypto.createHash("sha256").update(toBuf(b)).digest();
  return crypto.timingSafeEqual(da, db);
}

function readCaDir(dirPath, { now, maxCertBytes, readdirSync, lstatSync, readFileSync }) {
  let names;
  try {
    names = readdirSync(dirPath);
  } catch {
    return { exists: false, nonEmpty: false, cas: [] };
  }
  if (!Array.isArray(names) || names.length === 0) {
    return { exists: true, nonEmpty: false, cas: [] };
  }
  const seen = new Set();
  const cas = [];
  for (const name of names) {
    if (!ANDROID_CA_FILE_RE.test(name)) continue;
    const full = path.join(dirPath, name);
    let st;
    try {
      st = lstatSync(full);
    } catch {
      continue;
    }
    if (st.isSymbolicLink() || !st.isFile() || st.size <= 0 || st.size > maxCertBytes) continue;
    let raw;
    try {
      raw = readFileSync(full);
    } catch {
      continue;
    }
    let cert;
    try {
      cert = new crypto.X509Certificate(raw);
    } catch {
      continue;
    }
    if (cert.ca !== true) continue;
    const fromMs = Date.parse(cert.validFrom);
    const toMs = Date.parse(cert.validTo);
    if (!Number.isFinite(fromMs) || !Number.isFinite(toMs) || now < fromMs || now > toMs) continue;
    const fp = cert.fingerprint256;
    if (!fp || seen.has(fp)) continue;
    seen.add(fp);
    cas.push(cert.toString());
  }
  return { exists: true, nonEmpty: true, cas };
}

/**
 * 按 AOSP Conscrypt TrustedCertificateStore.shouldUseApex() 互斥语义加载 Android 系统根证书：
 * 优先仅读 /apex/com.android.conscrypt/cacerts；仅当其不存在或为空目录时才回退 /system/etc/security/cacerts。
 * 绝不合并两目录，防止把 Mainline OTA 已吊销的旧根证书重新引入信任锚。
 */
export function loadAndroidTrustedCas(opts = {}) {
  const apexDir = opts.apexDir ?? APEX_CA_DIR;
  const systemDir = opts.systemDir ?? SYSTEM_CA_DIR;
  const now = Number.isFinite(opts.now) ? opts.now : Date.now();
  const maxCertBytes = Number.isInteger(opts.maxCertBytes) && opts.maxCertBytes > 0 ? opts.maxCertBytes : MAX_CA_FILE_BYTES;
  const io = {
    now,
    maxCertBytes,
    readdirSync: opts.readdirSync || fs.readdirSync,
    lstatSync: opts.lstatSync || fs.lstatSync,
    readFileSync: opts.readFileSync || fs.readFileSync,
  };

  const apex = readCaDir(apexDir, io);
  if (apex.exists && apex.nonEmpty) {
    Object.defineProperty(apex.cas, "source", { value: "apex", enumerable: false });
    return apex.cas;
  }
  const sys = readCaDir(systemDir, io);
  Object.defineProperty(sys.cas, "source", { value: sys.exists && sys.nonEmpty ? "system" : "none", enumerable: false });
  return sys.cas;
}
