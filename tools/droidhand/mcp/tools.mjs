/**
 * Single-source descriptor table for DroidHand's 4 MCP tools (Node.js ESM, zero deps).
 *
 * Derives:
 *   - tools/list JSON schemas (dh_observe, dh_act, dh_batch, dh_manage)
 *   - dh_act action routing, allowed forwarded payload fields, aliases, and timeouts
 *   - dh_batch step alias normalization and top-level payload forwarding
 *   - dh_manage operation specs and serial vs. bypass (kill-switch) queue classification
 *   - Validated tools/call dispatcher so list/call/queue policies can never drift
 */

import { DEFAULT_TIMEOUT_MS } from "./bridge.mjs";

export const OBSERVE_MODES = ["tree", "visual", "both", "crop"];
export const ANCHOR_ENUM = ["center", "left", "right", "top", "bottom", "a11y"];
export const POST_OBSERVE_MODES = ["auto", "diff", "full", "visual", "none"];
export const POLICY_ENUM = ["normal", "safe"];
export const DIRECTION_ENUM = ["up", "down", "left", "right"];

export const BATCH_ENDPOINT = "/screen/batch";
export const BATCH_STEP_ALIAS = { from: "action", to: "op" };

export const BATCH_STEP_OPS = [
  "tap",
  "longpress",
  "input",
  "blind_input",
  "swipe",
  "pinch",
  "drag",
  "key",
  "wait_for",
  "wait_gone",
  "scroll_to",
  "dismiss_if",
  "assert",
];

// Shared schema building blocks (shared properties only; single-step and batch action sets stay separate).
function makeTargetAndGestureSchemas({ anchorDescription, refDescription }) {
  return {
    display: { type: "integer" },
    ref: refDescription ? { type: "string", description: refDescription } : { type: "string" },
    sig: { type: "string" },
    rev: { type: "integer" },
    anchor: {
      type: "string",
      enum: [...ANCHOR_ENUM],
      description: anchorDescription,
    },
    x: { type: "integer" },
    y: { type: "integer" },
    x1: { type: "integer" },
    y1: { type: "integer" },
    x2: { type: "integer" },
    y2: { type: "integer" },
    cx: { type: "integer" },
    cy: { type: "integer" },
    text: { type: "string" },
    desc: { type: "string" },
    key: { type: "string" },
    submit: { type: "boolean" },
    norm: { type: "boolean" },
    scale: { type: "number" },
    curve: { type: "number" },
    duration: { type: "integer" },
    hold_start: { type: "integer" },
    dwell_end: { type: "integer" },
    gone: { type: "boolean" },
    stable: { type: "boolean" },
    any: { type: "string" },
    package: { type: "string" },
    timeout_ms: { type: "integer" },
    policy: { type: "string", enum: [...POLICY_ENUM] },
    dry_run: { type: "boolean" },
    confirm_token: { type: "string" },
  };
}

// ---------------------------------------------------------------------------
// dh_act single-source action specs & argument descriptors
// ---------------------------------------------------------------------------

function waitTimeoutMs(args, baseTimeoutMs = DEFAULT_TIMEOUT_MS) {
  return Math.max(baseTimeoutMs, (Number(args?.timeout_ms) || 10000) + 5000);
}

export const ACT_ACTION_SPECS = Object.freeze({
  tap: Object.freeze({ endpoint: "/screen/tap" }),
  longpress: Object.freeze({ endpoint: "/screen/longpress" }),
  input: Object.freeze({
    endpoint: "/screen/input",
    blindEndpoint: "/screen/blind_input",
    resolveEndpoint(args) {
      return args?.blind ? "/screen/blind_input" : "/screen/input";
    },
  }),
  blind_input: Object.freeze({ endpoint: "/screen/blind_input" }),
  swipe: Object.freeze({ endpoint: "/screen/swipe" }),
  pinch: Object.freeze({ endpoint: "/screen/pinch" }),
  drag: Object.freeze({ endpoint: "/screen/drag" }),
  key: Object.freeze({ endpoint: "/screen/key" }),
  open: Object.freeze({ endpoint: "/intent/start" }),
  launch: Object.freeze({
    endpoint: "/app/launch",
    blockedArgKeys: Object.freeze(["query"]),
    aliases: Object.freeze([Object.freeze({ from: "query", to: "name" })]),
  }),
  shortcut: Object.freeze({ endpoint: "/app/shortcut" }),
  share: Object.freeze({ endpoint: "/intent/share" }),
  wait: Object.freeze({
    endpoint: "/screen/wait",
    computeTimeoutMs: waitTimeoutMs,
  }),
});

export const ACT_ACTIONS = Object.freeze(Object.keys(ACT_ACTION_SPECS));

const ACT_SHARED_SCHEMAS = makeTargetAndGestureSchemas({
  refDescription: "Compact element handle e.g. @e5.",
  anchorDescription:
    "Click anchor inside @eN ref bounds for tap/longpress (default: center; use 'left' or 'a11y' for wide full-row web buttons).",
});

// Exact ordered parameter descriptors for dh_act; drives both inputSchema.properties and payload forwarding.
export const ACT_ARG_DESCRIPTORS = Object.freeze({
  action: {
    forward: false,
    schema: {
      type: "string",
      enum: [...ACT_ACTIONS],
      description: "Action type to perform.",
    },
  },
  display: { forward: false, schema: ACT_SHARED_SCHEMAS.display },
  ref: { forward: true, schema: ACT_SHARED_SCHEMAS.ref },
  sig: { forward: true, schema: { type: "string", description: "8-hex anti-misclick signature for ref." } },
  rev: { forward: true, schema: { type: "integer", description: "Snapshot revision for ref." } },
  anchor: { forward: true, schema: ACT_SHARED_SCHEMAS.anchor },
  x: { forward: true, schema: ACT_SHARED_SCHEMAS.x },
  y: { forward: true, schema: ACT_SHARED_SCHEMAS.y },
  x1: { forward: true, schema: ACT_SHARED_SCHEMAS.x1 },
  y1: { forward: true, schema: ACT_SHARED_SCHEMAS.y1 },
  x2: { forward: true, schema: ACT_SHARED_SCHEMAS.x2 },
  y2: { forward: true, schema: ACT_SHARED_SCHEMAS.y2 },
  cx: { forward: true, schema: ACT_SHARED_SCHEMAS.cx },
  cy: { forward: true, schema: ACT_SHARED_SCHEMAS.cy },
  text: { forward: true, schema: ACT_SHARED_SCHEMAS.text },
  desc: { forward: true, schema: ACT_SHARED_SCHEMAS.desc },
  key: { forward: true, schema: ACT_SHARED_SCHEMAS.key },
  uri: { forward: true, schema: { type: "string" } },
  alias: { forward: true, schema: { type: "string" } },
  query: { forward: true, schema: { type: "string" } },
  id: { forward: true, schema: { type: "string" } },
  file_path: { forward: true, schema: { type: "string" } },
  package: { forward: true, schema: ACT_SHARED_SCHEMAS.package },
  submit: { forward: true, schema: ACT_SHARED_SCHEMAS.submit },
  blind: { forward: false, schema: { type: "boolean" } },
  norm: { forward: true, schema: ACT_SHARED_SCHEMAS.norm },
  scale: { forward: true, schema: ACT_SHARED_SCHEMAS.scale },
  curve: { forward: true, schema: ACT_SHARED_SCHEMAS.curve },
  duration: { forward: true, schema: ACT_SHARED_SCHEMAS.duration },
  hold_start: { forward: true, schema: ACT_SHARED_SCHEMAS.hold_start },
  dwell_end: { forward: true, schema: ACT_SHARED_SCHEMAS.dwell_end },
  gone: { forward: true, schema: ACT_SHARED_SCHEMAS.gone },
  stable: { forward: true, schema: ACT_SHARED_SCHEMAS.stable },
  any: { forward: true, schema: ACT_SHARED_SCHEMAS.any },
  timeout_ms: { forward: true, schema: ACT_SHARED_SCHEMAS.timeout_ms },
  observe: {
    forward: false,
    schema: {
      type: "string",
      enum: [...POST_OBSERVE_MODES],
      description: "Post-action observation mode (default: auto).",
    },
  },
  policy: { forward: true, schema: ACT_SHARED_SCHEMAS.policy },
  dry_run: { forward: true, schema: ACT_SHARED_SCHEMAS.dry_run },
  confirm_token: { forward: true, schema: ACT_SHARED_SCHEMAS.confirm_token },
});

export const ACT_FORWARD_KEYS = Object.freeze(
  Object.entries(ACT_ARG_DESCRIPTORS)
    .filter(([, desc]) => desc.forward)
    .map(([key]) => key),
);

function buildPropertiesFromDescriptors(descriptors) {
  const props = {};
  for (const [key, desc] of Object.entries(descriptors)) {
    props[key] = desc.schema;
  }
  return props;
}

export function buildActPayload(actionSpec, args = {}) {
  const payload = {
    display: Number.isInteger(args.display) ? args.display : 0,
    observe: args.observe !== undefined ? args.observe : "auto",
  };
  for (const key of ACT_FORWARD_KEYS) {
    if (args[key] !== undefined) {
      payload[key] = args[key];
    }
  }
  if (Array.isArray(actionSpec?.aliases)) {
    for (const { from, to } of actionSpec.aliases) {
      if (payload[from] && !payload[to]) {
        payload[to] = payload[from];
      }
    }
  }
  return payload;
}

// ---------------------------------------------------------------------------
// dh_batch step schema & normalization
// ---------------------------------------------------------------------------

const BATCH_STEP_SHARED = makeTargetAndGestureSchemas({
  refDescription: "Compact element handle e.g. @e5.",
  anchorDescription: "Click anchor within @eN ref bounds (use 'left' or 'a11y' for wide web rows).",
});

const BATCH_STEP_PROPERTIES = {
  op: {
    type: "string",
    enum: [...BATCH_STEP_OPS],
    description: "Step operation name (required; 'action' is accepted as an alias).",
  },
  action: { type: "string", description: "Alias for 'op'." },
  display: BATCH_STEP_SHARED.display,
  ref: BATCH_STEP_SHARED.ref,
  sig: BATCH_STEP_SHARED.sig,
  rev: BATCH_STEP_SHARED.rev,
  anchor: BATCH_STEP_SHARED.anchor,
  x: BATCH_STEP_SHARED.x,
  y: BATCH_STEP_SHARED.y,
  x1: BATCH_STEP_SHARED.x1,
  y1: BATCH_STEP_SHARED.y1,
  x2: BATCH_STEP_SHARED.x2,
  y2: BATCH_STEP_SHARED.y2,
  cx: BATCH_STEP_SHARED.cx,
  cy: BATCH_STEP_SHARED.cy,
  text: BATCH_STEP_SHARED.text,
  desc: BATCH_STEP_SHARED.desc,
  key: BATCH_STEP_SHARED.key,
  exact: { type: "boolean" },
  index: { type: "integer" },
  clear: { type: "boolean" },
  submit: BATCH_STEP_SHARED.submit,
  norm: BATCH_STEP_SHARED.norm,
  scale: BATCH_STEP_SHARED.scale,
  curve: BATCH_STEP_SHARED.curve,
  duration: BATCH_STEP_SHARED.duration,
  hold_start: BATCH_STEP_SHARED.hold_start,
  dwell_end: BATCH_STEP_SHARED.dwell_end,
  direction: { type: "string", enum: [...DIRECTION_ENUM] },
  max_swipes: { type: "integer" },
  gone: BATCH_STEP_SHARED.gone,
  stable: BATCH_STEP_SHARED.stable,
  any: BATCH_STEP_SHARED.any,
  package: BATCH_STEP_SHARED.package,
  timeout_ms: BATCH_STEP_SHARED.timeout_ms,
  wait_ms: { type: "integer" },
  policy: BATCH_STEP_SHARED.policy,
  dry_run: BATCH_STEP_SHARED.dry_run,
  confirm_token: BATCH_STEP_SHARED.confirm_token,
};

export const BATCH_OPTIONAL_FIELDS = Object.freeze([
  { key: "policy", kind: "raw" },
  { key: "norm", kind: "boolean" },
  { key: "dry_run", kind: "boolean" },
  { key: "confirm_token", kind: "raw" },
]);

export function normalizeBatchStep(rawStep) {
  if (!rawStep || typeof rawStep !== "object" || Array.isArray(rawStep)) {
    return rawStep;
  }
  const step = { ...rawStep };
  const { from, to } = BATCH_STEP_ALIAS;
  if ((!step[to] || typeof step[to] !== "string" || !step[to].trim())
    && typeof step[from] === "string" && step[from].trim()) {
    step[to] = step[from].trim();
  }
  return step;
}

// ---------------------------------------------------------------------------
// dh_manage single-source op specs (enum + queue classification + guards)
// ---------------------------------------------------------------------------

export const MANAGE_OP_SPECS = Object.freeze({
  health: Object.freeze({ queue: "bypass", checkBlockedPackage: false }),
  apps: Object.freeze({ queue: "bypass", checkBlockedPackage: false }),
  vscreen_create: Object.freeze({ queue: "serial", checkBlockedPackage: false }),
  vscreen_status: Object.freeze({ queue: "bypass", checkBlockedPackage: false }),
  vscreen_clear: Object.freeze({ queue: "serial", checkBlockedPackage: false }),
  vscreen_destroy: Object.freeze({ queue: "serial", checkBlockedPackage: false }),
  vscreen_slots: Object.freeze({ queue: "bypass", checkBlockedPackage: false }),
  notifications: Object.freeze({ queue: "bypass", checkBlockedPackage: true }),
  notifications_wait: Object.freeze({
    queue: "bypass",
    checkBlockedPackage: true,
    computeTimeoutMs: waitTimeoutMs,
  }),
  notifications_reply: Object.freeze({ queue: "serial", checkBlockedPackage: true }),
  kill_switch: Object.freeze({ queue: "bypass", checkBlockedPackage: false }),
  memory_get: Object.freeze({ queue: "bypass", checkBlockedPackage: false }),
  memory_record: Object.freeze({ queue: "serial", checkBlockedPackage: false }),
});

export const MANAGE_OPS = Object.freeze(Object.keys(MANAGE_OP_SPECS));

// ---------------------------------------------------------------------------
// Unified 4-tool descriptor table
// ---------------------------------------------------------------------------

export const TOOL_DESCRIPTORS = Object.freeze([
  Object.freeze({
    name: "dh_observe",
    description: "Observe device screen (compact UI tree, visual screenshot with SoM/grid/crop, or both) with lazy # app_hints injection.",
    queuePolicy: "serial",
    shouldQueue() {
      return true;
    },
    inputSchema: {
      type: "object",
      properties: {
        display: { type: "integer", description: "Target display ID (0=main display)." },
        mode: { type: "string", enum: [...OBSERVE_MODES], description: "Observation mode (default: tree)." },
        norm: { type: "boolean", description: "Normalize coordinates to 0-1000 (default: true)." },
        actionable: { type: "boolean", description: "Only include actionable UI nodes." },
        brief: { type: "boolean", description: "Emit brief tree representation." },
        compact: { type: "boolean", description: "Emit @eN compact semantic tree (default: true)." },
        crop: { type: "string", description: "Crop region x1,y1,x2,y2 for mode='crop' or visual." },
        max: { type: "integer", description: "Max longest edge pixels for image (default: 768)." },
        quality: { type: "integer", description: "JPEG quality 30-100 (default: 65)." },
        grid: { type: "boolean", description: "Overlay 0-1000 coordinate grid." },
        som: { type: "boolean", description: "Overlay [N] Set-of-Mark boxes matching @eN handles." },
        package: { type: "string", description: "Filter tree to package name." },
        diff_from: { type: "integer", description: "Prior rev number for incremental diff." },
        app_hints: { type: "boolean", description: "Inject # app_hints from local app_memory.json (default: true)." },
      },
      additionalProperties: false,
    },
  }),
  Object.freeze({
    name: "dh_act",
    description: "Execute a single UI or system action (tap, input, swipe, pinch, drag, key, open, launch, shortcut, share, wait) with closed-loop observation.",
    queuePolicy: "serial",
    shouldQueue() {
      return true;
    },
    inputSchema: {
      type: "object",
      properties: buildPropertiesFromDescriptors(ACT_ARG_DESCRIPTORS),
      required: ["action"],
      additionalProperties: false,
    },
  }),
  Object.freeze({
    name: "dh_batch",
    description: "Execute a declarative multi-step local macro via POST /screen/batch. Each step uses 'op' (alias 'action' also accepted).",
    queuePolicy: "serial",
    shouldQueue() {
      return true;
    },
    inputSchema: {
      type: "object",
      properties: {
        steps: {
          type: "array",
          items: {
            type: "object",
            properties: BATCH_STEP_PROPERTIES,
            additionalProperties: true,
          },
          description: "Ordered list of batch macro steps (each step uses 'op', e.g. {op:'tap', ref:'@e3'}).",
        },
        display: { type: "integer" },
        norm: { type: "boolean" },
        observe: { type: "string", enum: [...POST_OBSERVE_MODES] },
        policy: { type: "string", enum: [...POLICY_ENUM] },
        dry_run: { type: "boolean" },
        confirm_token: { type: "string" },
        stop_on_error: { type: "boolean" },
      },
      required: ["steps"],
      additionalProperties: false,
    },
  }),
  Object.freeze({
    name: "dh_manage",
    description: "Manage DroidHand bridge health, apps, virtual screens/slots, notifications, kill switch, and local privacy-preserving app memory.",
    queuePolicy: "by_op",
    shouldQueue(args = {}) {
      const op = typeof args?.op === "string" ? args.op : "";
      return MANAGE_OP_SPECS[op]?.queue === "serial";
    },
    inputSchema: {
      type: "object",
      properties: {
        op: {
          type: "string",
          enum: [...MANAGE_OPS],
          description: "Management operation.",
        },
        display: { type: "integer" },
        query: { type: "string" },
        preset: { type: "string" },
        independent_power: { type: "boolean" },
        width: { type: "integer", description: "Virtual display width in pixels (320-2560)." },
        height: { type: "integer", description: "Virtual display height in pixels (320-2560)." },
        dpi: { type: "integer", description: "Virtual display density DPI (120-640)." },
        max_slots: { type: "integer", description: "Maximum virtual display slots (1-3)." },
        idle_exit: { type: "integer", description: "Auto-destroy idle timeout in seconds (0=disable)." },
        force: { type: "boolean", description: "Force recreate virtual display if one already exists." },
        package: { type: "string" },
        key: { type: "string" },
        text: { type: "string" },
        active: { type: "boolean" },
        timeout_ms: { type: "integer" },
      },
      required: ["op"],
      additionalProperties: false,
    },
  }),
]);

export const TOOL_MAP = new Map(TOOL_DESCRIPTORS.map((desc) => [desc.name, desc]));

export function listMcpTools() {
  return TOOL_DESCRIPTORS.map(({ name, description, inputSchema }) => ({
    name,
    description,
    inputSchema,
  }));
}

export function shouldQueueToolCall(toolName, args = {}) {
  const desc = TOOL_MAP.get(toolName);
  return desc ? Boolean(desc.shouldQueue(args)) : false;
}

export function isQueuedRpcMessage(msg) {
  if (!msg || typeof msg !== "object" || msg.method !== "tools/call") {
    return false;
  }
  const params = msg.params;
  if (!params || typeof params !== "object" || typeof params.name !== "string") {
    return false;
  }
  const args = params.arguments && typeof params.arguments === "object" && !Array.isArray(params.arguments)
    ? params.arguments
    : {};
  return shouldQueueToolCall(params.name, args);
}

/**
 * Bind handler implementations strictly 1:1 against TOOL_DESCRIPTORS so tools/list and tools/call cannot drift.
 */
export function createToolDispatcher(handlers) {
  if (!handlers || typeof handlers !== "object") {
    throw new Error("createToolDispatcher requires a handlers object");
  }
  const expectedNames = new Set(TOOL_DESCRIPTORS.map((t) => t.name));
  const providedNames = new Set(Object.keys(handlers));

  for (const name of expectedNames) {
    if (typeof handlers[name] !== "function") {
      throw new Error(`Missing MCP tool handler for ${name}`);
    }
  }
  for (const name of providedNames) {
    if (!expectedNames.has(name)) {
      throw new Error(`Unexpected unregistered MCP tool handler: ${name}`);
    }
  }

  const toolsList = listMcpTools();

  return {
    listTools() {
      return toolsList;
    },
    shouldQueue(msg) {
      return isQueuedRpcMessage(msg);
    },
    async callTool(toolName, args = {}) {
      if (!TOOL_MAP.has(toolName)) {
        return {
          content: [{ type: "text", text: JSON.stringify({ ok: false, error: "unknown_tool", tool: toolName }) }],
          isError: true,
        };
      }
      try {
        return await handlers[toolName](args);
      } catch (err) {
        return {
          content: [{
            type: "text",
            text: JSON.stringify({
              ok: false,
              error: "tool_execution_error",
              detail: String(err?.message || err),
            }),
          }],
          isError: true,
        };
      }
    },
  };
}
