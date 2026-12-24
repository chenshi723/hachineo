// Shared mock ACP (JSON-RPC 2.0) test helper.
// Uses CommonJS script files so both `bin: process.execPath, args: [script]` and
// extensionless `bin: process.execPath, args: ["acp"], cwd: dir` work under Android W^X without EACCES.
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const DEFAULT_MODES = {
  currentModeId: "default",
  availableModes: [{ id: "default" }, { id: "accept-edits" }, { id: "plan" }],
};
const DEFAULT_PERM_OPTIONS = [
  { optionId: "allow_once", kind: "allow_once" },
  { optionId: "allow_always", kind: "allow_always" },
  { optionId: "reject_once", kind: "reject_once" },
];

function buildWorkerSource(configPath, tracePath) {
  return `#!${process.execPath}
"use strict";
const fs = require("node:fs");
const readline = require("node:readline");
if (process.argv[2] === "models") process.exit(0);

const CONFIG_PATH = ${JSON.stringify(configPath)};
const TRACE_PATH = ${JSON.stringify(tracePath)};
const DEFAULT_OPTIONS = ${JSON.stringify(DEFAULT_PERM_OPTIONS)};
const readCfg = () => JSON.parse(fs.readFileSync(CONFIG_PATH, "utf8"));
const trace = (rec) => fs.appendFileSync(TRACE_PATH, JSON.stringify(rec) + "\\n");
const send = (obj) => process.stdout.write(JSON.stringify(obj) + "\\n");

trace({ type: "spawn", argv: process.argv.slice(2), fullArgv: process.argv, pid: process.pid });
let permSeq = 900, activePrompt = null;

function finishPrompt(stopReason) {
  if (!activePrompt) return;
  const cur = activePrompt; activePrompt = null;
  if (cur.timer) clearTimeout(cur.timer);
  const cfg = readCfg();
  if (stopReason === "end_turn" && cfg.replyText) {
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: cfg.sessionId,
      update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: cfg.replyText } } } });
  }
  const result = { stopReason, ...(cfg.usage ? { usage: cfg.usage } : {}) };
  if (cfg.promptDelayMs > 0 && stopReason === "end_turn") setTimeout(() => send({ jsonrpc: "2.0", id: cur.id, result }), cfg.promptDelayMs);
  else send({ jsonrpc: "2.0", id: cur.id, result });
}

function sendNextPermission() {
  if (!activePrompt) return;
  const next = activePrompt.perms.shift();
  if (!next) return finishPrompt("end_turn");
  const cfg = readCfg();
  const reqId = ++permSeq;
  activePrompt.waitingPermId = reqId;
  const params = {
    sessionId: cfg.sessionId,
    toolCall: next.toolCall || { toolCallId: "tc-" + reqId, title: "run_command", name: "run_command", rawInput: { CommandLine: "echo hi" } },
    options: Array.isArray(next.options) ? next.options : DEFAULT_OPTIONS,
  };
  trace({ type: "permission_sent", id: reqId, params });
  send({ jsonrpc: "2.0", id: reqId, method: "session/request_permission", params });
  if (activePrompt.timer) clearTimeout(activePrompt.timer);
  activePrompt.timer = setTimeout(() => finishPrompt("end_turn"), Number(cfg.permissionTimeoutMs) > 0 ? Number(cfg.permissionTimeoutMs) : 5000);
}

const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  const raw = line.trim();
  if (!raw) return;
  let msg; try { msg = JSON.parse(raw); } catch { return; }

  if (activePrompt && msg.id === activePrompt.waitingPermId && (Object.hasOwn(msg, "result") || Object.hasOwn(msg, "error"))) {
    trace({ type: "permission_response", id: msg.id, result: msg.result ?? null, error: msg.error ?? null });
    activePrompt.waitingPermId = null;
    if (activePrompt.timer) { clearTimeout(activePrompt.timer); activePrompt.timer = null; }
    sendNextPermission();
    return;
  }
  if (typeof msg.method !== "string") return;
  if (msg.id === undefined) {
    trace({ type: "notify", method: msg.method, params: msg.params ?? null });
    if (msg.method === "session/cancel") finishPrompt("cancelled");
    return;
  }
  trace({ type: "request", method: msg.method, id: msg.id, params: msg.params ?? null });
  const cfg = readCfg();

  if (msg.method === "initialize") {
    return send({ jsonrpc: "2.0", id: msg.id, result: {
      protocolVersion: 1, agentInfo: { name: "mock-acp", version: "1.0.0" },
      agentCapabilities: cfg.agentCapabilities || {}, authMethods: Array.isArray(cfg.authMethods) ? cfg.authMethods : [],
    } });
  }
  if (msg.method === "authenticate" || msg.method === "session/set_mode" || msg.method === "session/set_config_option") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { ok: true } });
  }
  if (msg.method === "session/new" || msg.method === "session/resume" || msg.method === "session/load") {
    return send({ jsonrpc: "2.0", id: msg.id, result: {
      sessionId: cfg.sessionId, ...(cfg.modes ? { modes: cfg.modes } : {}),
      ...(cfg.models ? { models: cfg.models } : {}), ...(cfg.configOptions ? { configOptions: cfg.configOptions } : {}),
    } });
  }
  if (msg.method === "session/prompt") {
    const reqs = Array.isArray(cfg.permissionRequest) ? cfg.permissionRequest.slice() : (cfg.permissionRequest ? [cfg.permissionRequest] : []);
    activePrompt = { id: msg.id, perms: reqs, waitingPermId: null, timer: null };
    sendNextPermission();
    return;
  }
  send({ jsonrpc: "2.0", id: msg.id, error: { code: -32601, message: "unsupported method: " + msg.method } });
});
`;
}

export function createMockAcp(options = {}) {
  const owned = !options.dir;
  const dir = options.dir
    ? path.resolve(options.dir)
    : fs.mkdtempSync(path.join(process.env.CCAPP_TMP || os.tmpdir(), "mock-acp-"));
  fs.mkdirSync(dir, { recursive: true });

  const configPath = path.join(dir, "config.json");
  const traceFile = path.join(dir, "trace.jsonl");
  const script = path.join(dir, "mock-acp.cjs");
  const acpEntry = path.join(dir, "acp");
  const state = {
    sessionId: options.sessionId || "mock-acp-sess-1",
    authMethods: options.authMethods ?? [],
    agentCapabilities: options.agentCapabilities ?? {},
    modes: options.modes === undefined ? DEFAULT_MODES : options.modes,
    models: options.models ?? null,
    configOptions: options.configOptions ?? null,
    permissionRequest: options.permissionRequest ?? null,
    replyText: options.replyText ?? "mock-ok",
    promptDelayMs: options.promptDelayMs ?? 0,
    permissionTimeoutMs: options.permissionTimeoutMs ?? 5000,
    usage: options.usage ?? null,
  };
  const writeConfig = () => fs.writeFileSync(configPath, JSON.stringify(state));
  writeConfig();
  fs.writeFileSync(traceFile, "");

  const workerSrc = buildWorkerSource(configPath, traceFile);
  fs.writeFileSync(script, workerSrc, { mode: 0o755 });
  fs.writeFileSync(acpEntry, workerSrc, { mode: 0o755 });

  const readTrace = () => (fs.existsSync(traceFile)
    ? fs.readFileSync(traceFile, "utf8").split("\n").filter(Boolean).map((l) => JSON.parse(l))
    : []);

  return {
    dir, script, bin: process.execPath, args: [script],
    acpBin: process.execPath, acpArgs: ["acp"], acpCwd: dir, execBin: script, traceFile, readTrace,
    spawns: () => readTrace().filter((r) => r.type === "spawn"),
    requests: (method) => readTrace().filter((r) => r.type === "request" && (!method || r.method === method)),
    authCalls: () => readTrace().filter((r) => r.type === "request" && r.method === "authenticate").map((r) => r.params),
    setModeCalls: () => readTrace().filter((r) => r.type === "request" && r.method === "session/set_mode").map((r) => r.params),
    permissionDecisions: () => readTrace().filter((r) => r.type === "permission_response").map((r) => ({
      id: r.id, result: r.result, error: r.error,
      outcome: r.result?.outcome?.outcome ?? null, optionId: r.result?.outcome?.optionId ?? null,
    })),
    resetTrace: () => fs.writeFileSync(traceFile, ""),
    updateConfig: (patch) => { Object.assign(state, patch); writeConfig(); },
    cleanup: () => { if (owned) fs.rmSync(dir, { recursive: true, force: true }); },
  };
}
