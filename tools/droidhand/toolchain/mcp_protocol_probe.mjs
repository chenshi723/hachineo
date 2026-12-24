#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
// Synthetic-bridge MCP tools/call probe for Protocol v3 single-source sync (R-149).

import path from "node:path";
import { pathToFileURL } from "node:url";

const rootDir = path.resolve(process.argv[2] || process.cwd());
const importRel = (rel) => import(pathToFileURL(path.join(rootDir, rel)).href);

const { createToolDispatcher, ACT_ACTIONS, MANAGE_OPS, OBSERVE_MODES } = await importRel("mcp/tools.mjs");
const { createToolHandlers } = await importRel("mcp/handlers.mjs");
const { createVscreenAdapter } = await importRel("mcp/vscreen.mjs");

const calls = [];
const errors = [];

const fakeBridge = {
  endpoint: { baseUrl: "http://127.0.0.1:18765" },
  token: "fake-token",
  refreshCredentialsIfNeeded() {},
  async json(reqPath, method = "GET", body = undefined) {
    const clean = String(reqPath).split("?")[0];
    calls.push({ method: String(method).toUpperCase(), path: clean, body: body ?? null });
    if (clean === "/vscreen/status") return { ok: true, registered: true, core_alive: true, display_id: 5 };
    if (clean === "/vscreen/create") return { ok: true, reused: true, display_id: 5 };
    if (clean === "/screen/tree") return { ok: true, rev: 1, package: "com.example.demo", compact_text: "@e1 ok" };
    return { ok: true, rev: 1, package: "com.example.demo", display_id: 5 };
  },
  async binaryOrJson(reqPath) {
    calls.push({ method: "GET", path: String(reqPath).split("?")[0], body: null });
    return { kind: "image", width: 720, height: 1560, dhash: "0", base64: "AAAA", mimeType: "image/jpeg" };
  },
};

const vscreen = createVscreenAdapter({ bridge: fakeBridge, entryDir: rootDir });
const dispatcher = createToolDispatcher(createToolHandlers({
  bridge: fakeBridge,
  vscreen,
  privacy: { isProtectedOrBlocked: () => false, normalizePkg: (p) => String(p || "").toLowerCase() },
  memory: { formatHints: () => "", get: () => ({ ok: true }), record: () => ({ ok: true }) },
}));

const runCall = async (toolName, args) => {
  const res = await dispatcher.callTool(toolName, args);
  if (res?.isError) errors.push({ toolName, args, res });
};

for (const mode of OBSERVE_MODES) {
  await runCall("dh_observe", mode === "crop" ? { mode, crop: "0,0,100,100" } : { mode });
}

const actSamples = {
  launch: { query: "com.example.demo" },
  input: { text: "hi" },
  blind_input: { text: "hi" },
  tap: { x: 10, y: 20 },
  longpress: { x: 10, y: 20 },
  swipe: { x1: 1, y1: 2, x2: 3, y2: 4 },
  drag: { x1: 1, y1: 2, x2: 3, y2: 4 },
  pinch: { cx: 100, cy: 100, scale: 1.5 },
  key: { key: "back" },
  open: { uri: "https://example.invalid" },
  shortcut: { package: "com.example.demo", id: "sc1" },
  share: { file_path: "/tmp/a.txt" },
  wait: { text: "ok" },
};
for (const action of ACT_ACTIONS) {
  await runCall("dh_act", { action, ...(actSamples[action] || {}) });
}
await runCall("dh_act", { action: "input", text: "blind", blind: true });
await runCall("dh_batch", { steps: [{ action: "tap", x: 10, y: 20 }] });

for (const op of MANAGE_OPS) {
  if (op === "notifications_reply") {
    await runCall("dh_manage", { op, key: "k1", text: "hi" });
  } else if (op === "kill_switch") {
    await runCall("dh_manage", { op });
    await runCall("dh_manage", { op, active: true });
  } else if (op === "vscreen_destroy") {
    await runCall("dh_manage", { op });
    await runCall("dh_manage", { op, display: 5 });
  } else if (op === "memory_record") {
    await runCall("dh_manage", { op, package: "com.example.demo", notes: "n" });
  } else {
    await runCall("dh_manage", { op });
  }
}

const routes = {};
for (const c of calls) {
  if (!routes[c.path]) routes[c.path] = new Set();
  routes[c.path].add(c.method);
}
console.log(JSON.stringify({
  routes: Object.fromEntries(Object.entries(routes).sort().map(([k, v]) => [k, [...v].sort()])),
  errors,
  launchQueryAliasToName: calls.find((c) => c.path === "/app/launch")?.body?.name === "com.example.demo",
  batchActionAliasToOp: calls.find((c) => c.path === "/screen/batch")?.body?.steps?.[0]?.op === "tap",
  inputBlindAliasRouted: Boolean(calls.find((c) => c.path === "/screen/blind_input" && c.body?.text === "blind")),
}));
