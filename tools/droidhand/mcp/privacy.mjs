/**
 * DroidHand MCP privacy blocklist & stateless app_memory sanitization (Node.js ESM, zero deps).
 *
 * Parity with app_memory.py is verified by tests/fixtures/app_memory_sanitization_vectors.json.
 */

export const KEEPASS2ANDROID_PREFIX = "keepass2android.";

export const PROTECTED_PACKAGES = new Set([
  // 系统权限、安装包确认、凭据与 VPN 授权框
  "com.android.permissioncontroller",
  "com.google.android.permissioncontroller",
  "com.android.packageinstaller",
  "com.google.android.packageinstaller",
  "com.miui.packageinstaller",
  "com.miui.securitycenter",
  "com.oplus.appdetail",
  "com.vivo.permissionmanager",
  "com.huawei.systemmanager",
  "com.android.vpndialogs",
  "com.android.credentialmanager",
  "com.android.keychain",
  // 支付与数字钱包
  "com.eg.android.AlipayGphone",
  "com.unionpay",
  "com.paypal.android.p2pmobile",
  "com.google.android.apps.walletnfcrel",
  "com.mipay.wallet",
  "com.huawei.wallet",
  "com.finshell.wallet",
  "com.nearme.atlas",
  "com.vivo.wallet",
  // 手机银行与金融客户端
  "com.icbc",
  "com.chinamworld.main",
  "com.chinamworld.bocmbci",
  "com.android.bankabc",
  "com.bankcomm.Bankcomm",
  "cmb.pb",
  "com.yitong.mbank.psbc",
  "com.ecitic.bank.mobile",
  "cn.com.spdb.mobilebank.per",
  "cn.com.cmbc.newmbank",
  "com.cebbank.mobile.cemb",
  "com.pingan.paces.ccms",
  "com.cib.cibmb",
  "com.hxb.mobile.client",
  "com.webank.wemoney",
  "com.mybank.android.phone",
  "hk.com.hsbc.hsbchkmobilebanking",
  "com.chase.sig.android",
  // 2FA 动态口令与密码管理器
  "com.google.android.apps.authenticator2",
  "com.azure.authenticator",
  "com.duosecurity.duomobile",
  "com.authy.authy",
  "com.beemdevelopment.aegis",
  "org.fedorahosted.freeotp",
  "org.fedorahosted.freeotpplus",
  "me.jmh.authenticatorpro",
  "com.twofasapp",
  "com.x8bit.bitwarden",
  "com.agilebits.onepassword",
  "com.dashlane",
  "com.lastpass.lpandroid",
  "proton.android.pass",
  "com.kunzisoft.keepass.free",
  "com.kunzisoft.keepass.libre",
]);

export const COMPANION_HOST_PACKAGES = new Set([
  "ha.chi.neo",
  "ha.chi.codnexture",
]);

export const HOST_PACKAGES = new Set([
  "ha.chi.neo",
  "ha.chi.codnexture",
  "ha.chi.mia",
  "cc.codroid",
  "cc.fork.v4",
]);

export const SYSTEM_BLOCKED_PACKAGES = new Set([
  "com.local.droidhand",
  "com.android.systemui",
]);

function allowCompanionHosts() {
  return String(process.env.DROIDHAND_ALLOW_COMPANION_HOSTS || "").trim() === "1";
}

export function normalizePkg(pkg) {
  return typeof pkg === "string" ? pkg.trim() : "";
}

export function isProtectedPackage(pkg) {
  const p = normalizePkg(pkg);
  if (!p) return false;
  return PROTECTED_PACKAGES.has(p) || p.startsWith(KEEPASS2ANDROID_PREFIX);
}

export function isHostPackage(pkg) {
  const p = normalizePkg(pkg);
  if (!p || !HOST_PACKAGES.has(p)) return false;
  if (allowCompanionHosts() && COMPANION_HOST_PACKAGES.has(p)) return false;
  return true;
}

export const OWNED_BRIDGE_FEATURES = Object.freeze({
  screen_read: "bridge.a11y",
  screenshot: "bridge.a11y",
  screen_tap: "bridge.a11y",
  screen_swipe: "bridge.a11y",
  screen_input: "bridge.a11y",
  clipboard: "bridge.clipboard",
  joint_action: "bridge.batch",
  vscreen: "core.vscreen",
  ime: "bridge.ime",
  notifications: "bridge.notifications",
  intent_open: "bridge.intent",
  intent_share: "bridge.intent",
});

export const OWNED_BRIDGE_CLIENT_FEATURES = Object.freeze(
  Object.fromEntries(Object.keys(OWNED_BRIDGE_FEATURES).map((k) => [k, true])),
);

const ROUTE_CAPABILITIES = Object.freeze({
  "/screen/tree": "screen_read",
  "/screen/current": "screen_read",
  "/screen/find": "screen_read",
  "/screen/wait": "screen_read",
  "/screen/shot": "screenshot",
  "/screen/tap": "screen_tap",
  "/screen/longpress": "screen_tap",
  "/screen/swipe": "screen_swipe",
  "/screen/pinch": "screen_swipe",
  "/screen/drag": "screen_swipe",
  "/screen/input": "screen_input",
  "/screen/blind_input": "screen_input",
  "/screen/key": "screen_input",
  "/clipboard": "clipboard",
  "/screen/batch": "joint_action",
  "/vscreen/create": "vscreen",
  "/vscreen/status": "vscreen",
  "/vscreen/register": "vscreen",
  "/vscreen/destroy": "vscreen",
  "/vscreen/clear": "vscreen",
  "/vscreen/slots": "vscreen",
  "/vscreen/slot/create": "vscreen",
  "/vscreen/slot/destroy": "vscreen",
  "/vscreen/slot/idle": "vscreen",
  "/ime/status": "ime",
  "/ime/restore": "ime",
  "/notifications": "notifications",
  "/notifications/wait": "notifications",
  "/notifications/reply": "notifications",
  "/app/launch": "intent_open",
  "/app/shortcut": "intent_open",
  "/intent/start": "intent_open",
  "/intent/share": "intent_share",
});

export function routeCapability(reqPath) {
  const clean = typeof reqPath === "string" ? reqPath.split("?", 1)[0] : "";
  return Object.prototype.hasOwnProperty.call(ROUTE_CAPABILITIES, clean) ? ROUTE_CAPABILITIES[clean] : null;
}

const LEGACY_PROVEN_FEATURES = new Set([
  "screen_read",
  "screenshot",
  "screen_tap",
  "screen_swipe",
  "screen_input",
  "clipboard",
  "intent_open",
  "intent_share",
]);

function resolveCurrentCallerPkg(explicitCaller = "") {
  const direct = normalizePkg(explicitCaller);
  if (direct) return direct;
  return normalizePkg(process.env.DROIDHAND_CALLER_PACKAGE || process.env.CCAPP_PACKAGE || "");
}

export function isProtectedOrBlocked(pkg, currentCallerPkg = "") {
  const p = normalizePkg(pkg);
  if (!p) return false;
  const caller = resolveCurrentCallerPkg(currentCallerPkg);
  if (caller && p === caller) return true;
  return isProtectedPackage(p) || isHostPackage(p) || SYSTEM_BLOCKED_PACKAGES.has(p);
}

/**
 * Negotiate Protocol v3 bridge handshake ({ protocolVersion, buildId, features }).
 * Unknown/unowned features default to disabled; legacy servers only enable mutually proven features.
 */
export function negotiateBridgeHandshake(payload, clientFeatures = null) {
  if (!payload || typeof payload !== "object" || Array.isArray(payload)) {
    return { ok: false, status: "unsupported", error: "invalid_handshake" };
  }
  const rawVer = payload.protocolVersion !== undefined ? payload.protocolVersion : payload.protocol;
  if (typeof rawVer !== "number" || !Number.isInteger(rawVer) || rawVer <= 0 || rawVer > 3) {
    return { ok: false, status: "unsupported", error: "unsupported_protocol" };
  }
  const buildId = typeof payload.buildId === "string" ? payload.buildId.trim() : "";
  const rawFeatures = payload.features;
  if (rawFeatures !== undefined && (typeof rawFeatures !== "object" || rawFeatures === null || Array.isArray(rawFeatures))) {
    return { ok: false, status: "unsupported", error: "invalid_features" };
  }
  if (rawVer === 3 && payload.protocolVersion !== undefined && !buildId) {
    return { ok: false, status: "unsupported", error: "missing_build_id" };
  }
  const legacyPeer = rawVer < 3 || !rawFeatures;
  const clientSet = clientFeatures && typeof clientFeatures === "object" ? clientFeatures : null;
  const features = {};
  for (const name of Object.keys(OWNED_BRIDGE_FEATURES)) {
    const peerSupported = legacyPeer
      ? LEGACY_PROVEN_FEATURES.has(name)
      : rawFeatures[name] === true;
    const clientSupported = clientSet ? clientSet[name] === true : true;
    features[name] = Boolean(peerSupported && clientSupported);
  }
  return {
    ok: true,
    protocolVersion: rawVer,
    buildId: buildId || (typeof payload.version === "string" ? `legacy-${payload.version}` : "legacy"),
    legacyPeer,
    features,
  };
}

export const privacy = Object.freeze({
  normalizePkg,
  isProtectedPackage,
  isHostPackage,
  isProtectedOrBlocked,
  negotiateBridgeHandshake,
});

// ---------------------------------------------------------------------------
// Stateless sanitization rules (exact parity with app_memory.py)
// ---------------------------------------------------------------------------

const SECRET_FIELD_NAMES = new Set([
  "password",
  "passcode",
  "pin",
  "otp",
  "secret",
  "token",
  "confirm_token",
  "lease_token",
  "core_id",
  "bearer",
  "authorization",
  "cookie",
  "x-droidhand-token",
  "x-droidhand-vscreen",
  "x-droidhand-lease",
]);

const INPUT_TEXT_OPS = new Set(["input", "blind_input", "notifications_reply"]);
const SENSITIVE_TEXT_RE = /(?:\b(?:token|confirm_token|lease_token|core_id|password|passcode|otp|2fa|pin|secret|authorization|cookie)\s*[:=]\s*\S+|\bBearer\s+\S+|(?:验证码|校验码|动态码|安全码|动态口令|一次性密码|支付密码).{0,16}\d{4,8})/i;
const BLOCKED_URI_PREFIXES = ["file:", "intent:", "android-app:", "content://com.local.droidhand"];
const BLOCKED_URI_RE = /(?:^|[\s"'(=])(?:file:|intent:|android-app:|content:\/\/com\.local\.droidhand)/i;

export function containsSensitiveText(value) {
  return typeof value === "string" && SENSITIVE_TEXT_RE.test(value);
}

export function isBlockedUri(value) {
  if (typeof value !== "string") return false;
  const trimmed = value.trim().toLowerCase();
  if (!trimmed) return false;
  return BLOCKED_URI_PREFIXES.some((prefix) => trimmed.startsWith(prefix)) || BLOCKED_URI_RE.test(trimmed);
}

function parsePositiveInt(raw) {
  if (typeof raw === "boolean" || raw === null || raw === undefined) return 0;
  if (typeof raw === "number") {
    return Number.isInteger(raw) && raw > 0 ? raw : 0;
  }
  if (typeof raw === "string") {
    const trimmed = raw.trim();
    if (!/^[+-]?\d+$/.test(trimmed)) return 0;
    const n = Number(trimmed);
    return Number.isSafeInteger(n) && n > 0 ? n : 0;
  }
  return 0;
}

export function sanitizeStepValue(val) {
  if (typeof val === "string") {
    if (containsSensitiveText(val) || isBlockedUri(val)) return undefined;
    return val;
  }
  if (Array.isArray(val)) {
    const out = [];
    for (const item of val) {
      const cleaned = sanitizeStepValue(item);
      if (cleaned !== undefined) out.push(cleaned);
    }
    return out;
  }
  if (val && typeof val === "object") {
    const out = {};
    for (const [k, v] of Object.entries(val)) {
      if (SECRET_FIELD_NAMES.has(String(k).toLowerCase())) continue;
      const cleaned = sanitizeStepValue(v);
      if (cleaned !== undefined) out[k] = cleaned;
    }
    return out;
  }
  return val;
}

export function sanitizeSteps(steps) {
  if (!Array.isArray(steps)) return [];
  const cleaned = [];
  for (const raw of steps) {
    if (!raw || typeof raw !== "object" || Array.isArray(raw)) continue;
    const op = String(raw.op || raw.action || "").trim().toLowerCase();
    const item = {};
    for (const [k, v] of Object.entries(raw)) {
      const kl = String(k).toLowerCase();
      if (SECRET_FIELD_NAMES.has(kl)) {
        continue;
      }
      if (kl === "text") {
        if (INPUT_TEXT_OPS.has(op)) {
          continue;
        }
        if (raw.password || containsSensitiveText(String(v)) || isBlockedUri(String(v))) {
          continue;
        }
      }
      const sanitizedVal = sanitizeStepValue(v);
      if (sanitizedVal !== undefined) {
        item[k] = sanitizedVal;
      }
    }
    if (Object.keys(item).length > 0) {
      cleaned.push(item);
    }
  }
  return cleaned;
}

export function sanitizeDeeplinks(deeplinks) {
  if (!Array.isArray(deeplinks)) return [];
  const result = [];
  const seen = new Set();
  for (const entry of deeplinks) {
    if (!entry || typeof entry !== "object" || Array.isArray(entry)) continue;
    const uri = typeof entry.uri === "string" ? entry.uri.trim() : "";
    const label = typeof entry.label === "string" ? entry.label.trim() : "";
    if (!uri) continue;
    if (isBlockedUri(uri) || containsSensitiveText(uri) || containsSensitiveText(label) || isBlockedUri(label)) {
      continue;
    }
    if (seen.has(uri)) continue;
    seen.add(uri);
    result.push({ label: label.slice(0, 80), uri: uri.slice(0, 512) });
  }
  return result;
}

export function sanitizeStrList(items, maxItems = 32, maxLen = 160) {
  if (!Array.isArray(items)) return [];
  const result = [];
  const seen = new Set();
  for (const item of items) {
    if (typeof item !== "string") continue;
    const val = item.trim();
    if (!val || val.length > maxLen || containsSensitiveText(val) || isBlockedUri(val)) {
      continue;
    }
    if (!seen.has(val)) {
      seen.add(val);
      result.push(val);
    }
    if (result.length >= maxItems) break;
  }
  return result;
}

export function sanitizeAppEntry(entry) {
  if (!entry || typeof entry !== "object" || Array.isArray(entry)) {
    return {};
  }
  const out = {};
  if (typeof entry.profile === "string") {
    const prof = entry.profile.trim();
    if (prof && !containsSensitiveText(prof) && !isBlockedUri(prof)) {
      out.profile = prof.slice(0, 64);
    }
  }
  const vc = parsePositiveInt(entry.version_code);
  if (vc > 0) {
    out.version_code = vc;
  }
  const deeplinks = sanitizeDeeplinks(entry.deeplinks);
  if (deeplinks.length > 0) {
    out.deeplinks = deeplinks;
  }
  if (entry.recipes && typeof entry.recipes === "object" && !Array.isArray(entry.recipes)) {
    const recipesOut = {};
    for (const [task, rec] of Object.entries(entry.recipes)) {
      if (typeof task !== "string" || !task.trim() || containsSensitiveText(task) || isBlockedUri(task)) {
        continue;
      }
      if (!rec || typeof rec !== "object" || Array.isArray(rec)) continue;
      const steps = sanitizeSteps(rec.steps);
      if (steps.length === 0) continue;
      recipesOut[task.trim().slice(0, 120)] = {
        version_code: parsePositiveInt(rec.version_code),
        steps,
        updated_at: parsePositiveInt(rec.updated_at),
      };
    }
    if (Object.keys(recipesOut).length > 0) {
      out.recipes = recipesOut;
    }
  }
  const skipTexts = sanitizeStrList(entry.skip_texts);
  if (skipTexts.length > 0) {
    out.skip_texts = skipTexts;
  }
  const hints = sanitizeStrList(entry.hints);
  if (hints.length > 0) {
    out.hints = hints;
  }
  return out;
}

export function sanitizeMemoryDoc(data) {
  const appsOut = {};
  if (data && typeof data === "object" && !Array.isArray(data)
    && data.apps && typeof data.apps === "object" && !Array.isArray(data.apps)) {
    for (const [pkg, entry] of Object.entries(data.apps)) {
      const cleanPkg = normalizePkg(pkg);
      if (!cleanPkg || isProtectedOrBlocked(cleanPkg)) continue;
      const cleaned = sanitizeAppEntry(entry);
      if (Object.keys(cleaned).length > 0) {
        appsOut[cleanPkg] = cleaned;
      }
    }
  }
  return { version: 1, apps: appsOut };
}

export function mergeAppEntry(existingRaw, deltaRaw) {
  const existing = sanitizeAppEntry(existingRaw);
  const delta = sanitizeAppEntry(deltaRaw);
  if (delta.profile) existing.profile = delta.profile;
  if (delta.version_code) existing.version_code = delta.version_code;
  if (delta.hints) {
    const merged = sanitizeStrList([...(existing.hints || []), ...delta.hints], 64);
    if (merged.length > 0) existing.hints = merged.slice(-20);
  }
  if (delta.skip_texts) {
    const merged = sanitizeStrList([...(existing.skip_texts || []), ...delta.skip_texts], 64);
    if (merged.length > 0) existing.skip_texts = merged.slice(-20);
  }
  if (delta.deeplinks) {
    const merged = sanitizeDeeplinks([...(existing.deeplinks || []), ...delta.deeplinks]);
    if (merged.length > 0) existing.deeplinks = merged.slice(0, 20);
  }
  if (delta.recipes) {
    existing.recipes = { ...(existing.recipes || {}), ...delta.recipes };
  }
  return sanitizeAppEntry(existing);
}
