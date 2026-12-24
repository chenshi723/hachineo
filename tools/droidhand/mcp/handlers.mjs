/**
 * MCP tool execution handlers for DroidHand (Node.js ESM, zero deps).
 *
 * Strictly driven by the unified descriptor table in mcp/tools.mjs.
 * External collaborators (bridge, privacy, vscreen, memory) are injected by droidhand-mcp.mjs.
 */

import { DEFAULT_TIMEOUT_MS } from "./bridge.mjs";
import {
  OWNED_BRIDGE_CLIENT_FEATURES,
  OWNED_BRIDGE_FEATURES,
  negotiateBridgeHandshake,
  routeCapability,
} from "./privacy.mjs";
import {
  ACT_ACTION_SPECS,
  BATCH_ENDPOINT,
  BATCH_OPTIONAL_FIELDS,
  MANAGE_OPS,
  MANAGE_OP_SPECS,
  OBSERVE_MODES,
  buildActPayload,
  normalizeBatchStep,
} from "./tools.mjs";

export function buildQuery(params) {
  const sp = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value === undefined || value === null || value === "") continue;
    if (typeof value === "boolean") {
      sp.set(key, value ? "1" : "0");
    } else {
      sp.set(key, String(value));
    }
  }
  const qs = sp.toString();
  return qs ? `?${qs}` : "";
}

export function blockedErrorResponse(pkg) {
  return {
    content: [{
      type: "text",
      text: JSON.stringify({
        ok: false,
        error: "protected_package_blocked",
        package: pkg || undefined,
        hint: "Target package is in protected/host/self blocklist and cannot be observed, controlled, or stored.",
      }),
    }],
    isError: true,
  };
}

export function extractImageAndCleanPayload(obj) {
  if (!obj || typeof obj !== "object") {
    return { clean: obj, imageBlock: null };
  }
  const clone = structuredClone(obj);
  let imageBlock = null;

  const obs = clone.observation;
  if (obs && typeof obs === "object" && obs.image && typeof obs.image === "object") {
    const img = obs.image;
    if (typeof img.base64 === "string" && img.base64.length > 0) {
      imageBlock = {
        type: "image",
        data: img.base64,
        mimeType: img.mime || img.mimeType || "image/jpeg",
      };
      delete img.base64;
    }
  }

  if (!imageBlock && typeof clone.preview_base64 === "string" && clone.preview_base64.length > 0) {
    imageBlock = {
      type: "image",
      data: clone.preview_base64,
      mimeType: clone.preview_mime || "image/jpeg",
    };
    delete clone.preview_base64;
  }

  return { clean: clone, imageBlock };
}

export function findBlockedPackageInTree(treeRes, privacy, requestedPkg = "") {
  if (requestedPkg && privacy.isProtectedOrBlocked(requestedPkg)) {
    return privacy.normalizePkg(requestedPkg);
  }
  if (!treeRes || typeof treeRes !== "object") {
    return null;
  }
  if (treeRes.package && privacy.isProtectedOrBlocked(treeRes.package)) {
    return privacy.normalizePkg(treeRes.package);
  }
  if (Array.isArray(treeRes.packages)) {
    for (const pkg of treeRes.packages) {
      if (pkg && privacy.isProtectedOrBlocked(pkg)) {
        return privacy.normalizePkg(pkg);
      }
    }
  }
  if (Array.isArray(treeRes.windows)) {
    for (const win of treeRes.windows) {
      const pkg = win && typeof win === "object" ? (win.package || win.pkg) : null;
      if (pkg && privacy.isProtectedOrBlocked(pkg)) {
        return privacy.normalizePkg(pkg);
      }
    }
  }
  if (Array.isArray(treeRes.nodes)) {
    for (const node of treeRes.nodes) {
      const pkg = node && typeof node === "object" ? (node.pkg || node.package) : null;
      if (pkg && privacy.isProtectedOrBlocked(pkg)) {
        return privacy.normalizePkg(pkg);
      }
    }
  }
  if (treeRes.observation && typeof treeRes.observation === "object") {
    const obsBlocked = findBlockedPackageInTree(treeRes.observation, privacy, "");
    if (obsBlocked) return obsBlocked;
  }
  return null;
}

function formatObserveTreeText(treeRes, { privacy, memory, extraMeta = null, includeHints = true }) {
  const lines = [];
  const meta = {};
  for (const k of ["ok", "mode", "rev", "package", "activity", "display", "screen", "count", "windowCount", "took_ms", "error", "hint"]) {
    if (treeRes[k] !== undefined) meta[k] = treeRes[k];
  }
  if (extraMeta) {
    Object.assign(meta, extraMeta);
  }
  lines.push(JSON.stringify(meta));

  if (typeof treeRes.compact_text === "string" && treeRes.compact_text.trim()) {
    lines.push(treeRes.compact_text.trimEnd());
  } else if (Array.isArray(treeRes.diff)) {
    for (const d of treeRes.diff) {
      lines.push(JSON.stringify(d));
    }
  } else if (Array.isArray(treeRes.nodes)) {
    for (const n of treeRes.nodes) {
      const ref = n.ref ? `${n.ref} ` : "";
      const txt = n.text || n.desc || n.agg || "";
      const c = n.norm_center || n.center;
      const coord = Array.isArray(c) ? ` (${c[0]},${c[1]})` : "";
      lines.push(`${ref}${n.class || "node"} "${txt}"${coord}`);
    }
  }

  if (includeHints && !findBlockedPackageInTree(treeRes, privacy)) {
    const hintsLine = memory.formatHints(treeRes.package);
    if (hintsLine) {
      lines.push(hintsLine);
    }
  }
  return lines.join("\n");
}

function formatActionResponse(res, { privacy, memory, includeHints = true }) {
  const blocked = findBlockedPackageInTree(res, privacy);
  if (blocked) {
    return blockedErrorResponse(blocked);
  }
  const { clean, imageBlock } = extractImageAndCleanPayload(res);
  const obs = clean && typeof clean === "object" ? clean.observation : null;
  let compactText = "";
  if (obs && typeof obs === "object" && typeof obs.compact_text === "string") {
    compactText = obs.compact_text;
    delete obs.compact_text;
  }

  const lines = [JSON.stringify(clean)];
  if (compactText.trim()) {
    lines.push(compactText.trimEnd());
  }

  const fgPkg = (obs && obs.package) || (clean && clean.package) || "";
  if (includeHints && fgPkg && !privacy.isProtectedOrBlocked(fgPkg) && clean?.ok !== false) {
    const hintsLine = memory.formatHints(fgPkg);
    if (hintsLine) {
      lines.push(hintsLine);
    }
  }

  const content = [{ type: "text", text: lines.join("\n") }];
  if (imageBlock) {
    content.push(imageBlock);
  }
  return {
    content,
    isError: clean?.ok === false,
  };
}

function isFormattedToolResult(val) {
  return Boolean(val && typeof val === "object" && Array.isArray(val.content));
}

export function validateManageOpHandlers(opHandlers) {
  const expected = new Set(MANAGE_OPS);
  const provided = new Set(Object.keys(opHandlers || {}));
  for (const op of expected) {
    if (typeof opHandlers?.[op] !== "function") {
      throw new Error(`Missing dh_manage handler for op: ${op}`);
    }
  }
  for (const op of provided) {
    if (!expected.has(op)) {
      throw new Error(`Unexpected unregistered dh_manage op handler: ${op}`);
    }
  }
}

export function createToolHandlers({ bridge, privacy, vscreen, memory }) {
  let localSession = null;

  function activeSession() {
    if (bridge && bridge.handshakeState !== undefined && bridge.handshakeState !== null) {
      return bridge.handshakeState;
    }
    return localSession;
  }

  function revokeSession(reason = "revoked") {
    if (typeof bridge?.revokeLocalSession === "function") bridge.revokeLocalSession(reason);
    if (localSession) localSession = { ...localSession, active: false, revokedReason: reason };
  }

  function gateCapability(cap) {
    const st = activeSession();
    if (!st) return null;
    if (!st.active) {
      return {
        content: [{ type: "text", text: JSON.stringify({
          ok: false, status: st.failed ? "unsupported" : "cancelled",
          executed: false, error: st.error || st.revokedReason || "session_revoked",
        }) }],
        isError: true,
      };
    }
    if (cap && (!Object.prototype.hasOwnProperty.call(OWNED_BRIDGE_FEATURES, cap) || st.features[cap] !== true)) {
      return {
        content: [{ type: "text", text: JSON.stringify({
          ok: false, status: "unsupported", executed: false, error: "capability_disabled", capability: cap,
        }) }],
        isError: true,
      };
    }
    return null;
  }

  async function dh_observe(args = {}) {
    const mode = args.mode || "tree";
    const display = Number.isInteger(args.display) ? args.display : 0;
    const max = args.max !== undefined ? Number(args.max) : 768;
    const quality = args.quality !== undefined ? Number(args.quality) : 65;
    const includeHints = args.app_hints !== false;

    if (args.package && privacy.isProtectedOrBlocked(args.package)) {
      return blockedErrorResponse(args.package);
    }
    if (!OBSERVE_MODES.includes(mode)) {
      return {
        content: [{ type: "text", text: JSON.stringify({ ok: false, error: "invalid_mode", mode }) }],
        isError: true,
      };
    }
    if (mode === "crop" && !args.crop) {
      return {
        content: [{
          type: "text",
          text: JSON.stringify({ ok: false, error: "missing_crop", hint: "mode='crop' requires crop='x1,y1,x2,y2'" }),
        }],
        isError: true,
      };
    }

    const treeQuery = buildQuery({
      display: display > 0 ? display : undefined,
      norm: args.norm !== undefined ? Boolean(args.norm) : true,
      actionable: args.actionable !== undefined ? Boolean(args.actionable) : undefined,
      brief: args.brief !== undefined ? Boolean(args.brief) : undefined,
      compact: args.compact !== undefined ? Boolean(args.compact) : true,
      package: args.package || undefined,
      diff_from: args.diff_from !== undefined ? args.diff_from : undefined,
    });

    const needTree = mode === "tree" || mode === "both";
    const needImage = mode === "visual" || mode === "both" || mode === "crop";
    if (needTree) {
      const blockedCap = gateCapability("screen_read");
      if (blockedCap) return blockedCap;
    }
    if (needImage) {
      const blockedCap = gateCapability("screenshot");
      if (blockedCap) return blockedCap;
    }

    let treeRes = null;
    if (needTree) {
      treeRes = await bridge.json(`/screen/tree${treeQuery}`, "GET");
      if (!treeRes.ok) {
        return {
          content: [{ type: "text", text: JSON.stringify(treeRes) }],
          isError: true,
        };
      }
      const blockedPkg = findBlockedPackageInTree(treeRes, privacy, args.package);
      if (blockedPkg) {
        return blockedErrorResponse(blockedPkg);
      }
    }

    if (!needImage) {
      return {
        content: [{ type: "text", text: formatObserveTreeText(treeRes, { privacy, memory, includeHints }) }],
        isError: false,
      };
    }

    const shotQuery = buildQuery({
      display: display > 0 ? display : undefined,
      format: "jpg",
      max: max > 0 ? max : 768,
      quality: quality > 0 ? quality : 65,
      grid: args.grid !== undefined ? Boolean(args.grid) : undefined,
      som: args.som !== undefined ? Boolean(args.som) : (mode === "both" && !args.grid ? true : undefined),
      crop: args.crop || undefined,
      norm_crop: args.crop && args.norm ? true : undefined,
    });

    const shotRes = await bridge.binaryOrJson(`/screen/shot${shotQuery}`);
    if (shotRes.kind !== "image") {
      return {
        content: [{ type: "text", text: JSON.stringify(shotRes.data) }],
        isError: true,
      };
    }

    const shotMeta = {
      image_width: shotRes.width,
      image_height: shotRes.height,
      dhash: shotRes.dhash,
      som: args.som !== undefined ? Boolean(args.som) : (mode === "both" && !args.grid),
      crop: args.crop || undefined,
    };

    let text;
    if (treeRes) {
      text = formatObserveTreeText(treeRes, { privacy, memory, extraMeta: shotMeta, includeHints });
    } else {
      const meta = { ok: true, mode, display, ...shotMeta };
      const lines = [JSON.stringify(meta)];
      if (includeHints && args.package && !privacy.isProtectedOrBlocked(args.package)) {
        const hintsLine = memory.formatHints(args.package);
        if (hintsLine) lines.push(hintsLine);
      }
      text = lines.join("\n");
    }

    return {
      content: [
        { type: "text", text },
        { type: "image", data: shotRes.base64, mimeType: shotRes.mimeType },
      ],
      isError: false,
    };
  }

  async function dh_act(args = {}) {
    const action = args.action;
    if (!action || typeof action !== "string") {
      return {
        content: [{ type: "text", text: JSON.stringify({ ok: false, error: "missing_action" }) }],
        isError: true,
      };
    }

    if (args.package && privacy.isProtectedOrBlocked(args.package)) {
      return blockedErrorResponse(args.package);
    }

    const spec = Object.prototype.hasOwnProperty.call(ACT_ACTION_SPECS, action)
      ? ACT_ACTION_SPECS[action]
      : null;
    if (!spec) {
      return {
        content: [{ type: "text", text: JSON.stringify({ ok: false, error: "unknown_action", action }) }],
        isError: true,
      };
    }

    if (Array.isArray(spec.blockedArgKeys)) {
      for (const argKey of spec.blockedArgKeys) {
        if (args[argKey] && privacy.isProtectedOrBlocked(args[argKey])) {
          return blockedErrorResponse(args[argKey]);
        }
      }
    }

    const payload = buildActPayload(spec, args);
    const endpoint = typeof spec.resolveEndpoint === "function" ? spec.resolveEndpoint(args) : spec.endpoint;
    const blockedCap = gateCapability(routeCapability(endpoint));
    if (blockedCap) return blockedCap;
    const timeoutMs = typeof spec.computeTimeoutMs === "function"
      ? spec.computeTimeoutMs(args, DEFAULT_TIMEOUT_MS)
      : DEFAULT_TIMEOUT_MS;

    const res = await bridge.json(endpoint, "POST", payload, timeoutMs);
    if ((action === "open" || action === "share") && res && res.ok === true) {
      if (!res.status) res.status = "prefilled";
      res.executed = false;
    } else if ((action === "launch" || action === "shortcut") && res && res.ok === true) {
      if (!res.status) res.status = "submitted";
      res.executed = false;
    }
    return formatActionResponse(res, { privacy, memory, includeHints: true });
  }

  async function dh_batch(args = {}) {
    if (!Array.isArray(args.steps) || args.steps.length === 0) {
      return {
        content: [{ type: "text", text: JSON.stringify({ ok: false, error: "missing_steps" }) }],
        isError: true,
      };
    }
    const blockedCap = gateCapability("joint_action");
    if (blockedCap) return blockedCap;

    const normalizedSteps = [];
    for (const rawStep of args.steps) {
      if (rawStep && typeof rawStep === "object" && !Array.isArray(rawStep)
        && rawStep.package && privacy.isProtectedOrBlocked(rawStep.package)) {
        return blockedErrorResponse(rawStep.package);
      }
      normalizedSteps.push(normalizeBatchStep(rawStep));
    }

    const payload = {
      steps: normalizedSteps,
      display: Number.isInteger(args.display) ? args.display : 0,
      observe: args.observe !== undefined ? args.observe : "auto",
      stop_on_error: args.stop_on_error !== undefined ? Boolean(args.stop_on_error) : true,
    };
    for (const { key, kind } of BATCH_OPTIONAL_FIELDS) {
      if (args[key] !== undefined) {
        payload[key] = kind === "boolean" ? Boolean(args[key]) : args[key];
      }
    }

    const res = await bridge.json(BATCH_ENDPOINT, "POST", payload, Math.max(DEFAULT_TIMEOUT_MS, 45000));
    return formatActionResponse(res, { privacy, memory, includeHints: true });
  }

  const manageOpHandlers = {
    health: async () => {
      const res = await bridge.json("/health", "GET");
      if (!res || typeof res !== "object" || res.ok !== true) return res;
      const hs = typeof bridge.handshake === "function"
        ? await bridge.handshake()
        : await bridge.json("/handshake", "POST", {
            protocolVersion: 3,
            buildId: "droidhand-mcp-v3",
            features: OWNED_BRIDGE_CLIENT_FEATURES,
          });
      if (hs && hs.ok === false && hs.error && hs.error !== "not_found"
        && hs.http !== 404 && hs.http !== 405 && hs.http !== 501) {
        localSession = { active: false, failed: true, error: hs.error, features: {} };
        return { ...hs, status: hs.status || "unsupported", executed: false };
      }
      if (hs && hs.ok === true && (hs.protocolVersion !== undefined || hs.protocol !== undefined)) {
        const neg = negotiateBridgeHandshake(hs, OWNED_BRIDGE_CLIENT_FEATURES);
        if (!neg.ok) {
          localSession = { active: false, failed: true, error: neg.error, features: {} };
          return { ok: false, status: "unsupported", executed: false, error: neg.error };
        }
        if (typeof bridge.bindHandshake === "function") bridge.bindHandshake(hs);
        localSession = {
          active: true,
          connectionId: hs.connection_id || "mcp-local",
          epoch: Number(hs.revocation_epoch || 0),
          features: neg.features,
        };
        return { ...res, handshake: { ...hs, features: neg.features } };
      }
      if (res.protocolVersion !== undefined || res.protocol !== undefined) {
        return { ...res, handshake: negotiateBridgeHandshake(res) };
      }
      return res;
    },
    apps: (args) => {
      const qs = buildQuery({ q: args.query || undefined, launchable: 1 });
      return bridge.json(`/apps${qs}`, "GET");
    },
    vscreen_create: (args) => gateCapability("vscreen") || vscreen.create(args),
    vscreen_status: (args) => gateCapability("vscreen") || vscreen.status(args),
    vscreen_clear: (args) => gateCapability("vscreen") || vscreen.clear(args),
    vscreen_destroy: (args) => gateCapability("vscreen") || vscreen.destroy(args),
    vscreen_slots: () => gateCapability("vscreen") || vscreen.slots(),
    notifications: (args) => {
      const blocked = gateCapability("notifications");
      if (blocked) return blocked;
      const qs = buildQuery({ package: args.package || undefined });
      return bridge.json(`/notifications${qs}`, "GET");
    },
    notifications_wait: (args) => {
      const blocked = gateCapability("notifications");
      if (blocked) return blocked;
      const qs = buildQuery({
        package: args.package || undefined,
        timeout_ms: args.timeout_ms !== undefined ? args.timeout_ms : undefined,
      });
      const waitTimeout = MANAGE_OP_SPECS.notifications_wait.computeTimeoutMs(args, DEFAULT_TIMEOUT_MS);
      return bridge.json(`/notifications/wait${qs}`, "GET", undefined, waitTimeout);
    },
    notifications_reply: (args) => {
      const blocked = gateCapability("notifications");
      if (blocked) return blocked;
      const payload = {};
      if (args.key !== undefined) payload.key = args.key;
      if (args.text !== undefined) payload.text = args.text;
      if (args.package !== undefined) payload.package = args.package;
      return bridge.json("/notifications/reply", "POST", payload);
    },
    kill_switch: async (args) => {
      if (typeof args.active === "boolean") {
        const res = await bridge.json("/kill_switch", "POST", { active: args.active });
        if (args.active === true || res?.active === true) revokeSession("kill_switch");
        return res;
      }
      const res = await bridge.json("/kill_switch", "GET");
      if (res?.active === true) revokeSession("kill_switch");
      return res;
    },
    memory_get: (args) => memory.get(args),
    memory_record: (args) => memory.record(args),
  };

  validateManageOpHandlers(manageOpHandlers);

  async function dh_manage(args = {}) {
    const op = args.op;
    if (!op || typeof op !== "string") {
      return {
        content: [{ type: "text", text: JSON.stringify({ ok: false, error: "missing_op" }) }],
        isError: true,
      };
    }

    const opSpec = Object.prototype.hasOwnProperty.call(MANAGE_OP_SPECS, op) ? MANAGE_OP_SPECS[op] : null;
    if (!opSpec) {
      return {
        content: [{ type: "text", text: JSON.stringify({ ok: false, error: "unknown_op", op }) }],
        isError: true,
      };
    }

    if (opSpec.checkBlockedPackage && args.package && privacy.isProtectedOrBlocked(args.package)) {
      return blockedErrorResponse(args.package);
    }

    const res = await manageOpHandlers[op](args);
    if (isFormattedToolResult(res)) {
      return res;
    }
    return {
      content: [{ type: "text", text: JSON.stringify(res) }],
      isError: res?.ok === false,
    };
  }

  return {
    dh_observe,
    dh_act,
    dh_batch,
    dh_manage,
  };
}
