#!/usr/bin/env node
/**
 * DroidHand thin persistent 4-tool stdio MCP server (Node.js ESM, zero npm deps).
 *
 * Exposes exactly 4 tools over MCP JSON-RPC 2.0 (newline-delimited stdin/stdout):
 *   - dh_observe
 *   - dh_act
 *   - dh_batch
 *   - dh_manage
 *
 * Owns stdio framing, request IDs, serial action queue / kill-switch bypass, and in-flight
 * process lifetime. Delegates transport, tool descriptors/handlers, virtual display CLI
 * delegation, and app_memory persistence to sibling ./mcp/*.mjs modules.
 */

import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import readline from "node:readline";
import { fileURLToPath } from "node:url";
import { BridgeClient } from "./mcp/bridge.mjs";
import { createToolHandlers } from "./mcp/handlers.mjs";
import { createMemoryStore, privacy } from "./mcp/memory.mjs";
import { createToolDispatcher } from "./mcp/tools.mjs";
import { createVscreenAdapter } from "./mcp/vscreen.mjs";

const SERVER_NAME = "droidhand";
const SERVER_VERSION = "1.3.3";
const MCP_PROTOCOL_VERSION = "2024-11-05";

const ENTRY_DIR = path.dirname(fileURLToPath(import.meta.url));

// Fallback Android host app home directories when HOME is unset in spawned MCP stdio environments.
const FALLBACK_HOME_DIRS = [
  ...["ha.chi.neo", "ha.chi.codnexture"].flatMap((pkg) => [
    path.join("/data/data", pkg, "files", "home"),
    path.join("/data/user/0", pkg, "files", "home"),
  ]),
  path.join("/data/data", "com.termux", "files", "home"),
];

function candidateConfigPaths() {
  const paths = [];
  if (process.env.DROIDHAND_CONFIG) {
    paths.push(process.env.DROIDHAND_CONFIG);
  }
  const home = os.homedir();
  if (home) {
    paths.push(path.join(home, ".config", "droidhand", "config.json"));
  }
  for (const fallbackHome of FALLBACK_HOME_DIRS) {
    paths.push(path.join(fallbackHome, ".config", "droidhand", "config.json"));
  }
  return [...new Set(paths)];
}

function loadConfigFile() {
  for (const filePath of candidateConfigPaths()) {
    try {
      const raw = fs.readFileSync(filePath, "utf8");
      const parsed = JSON.parse(raw);
      if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
        return parsed;
      }
    } catch {
      // Ignore missing or unreadable candidate files.
    }
  }
  return {};
}

function primaryAppMemoryPath() {
  if (process.env.DROIDHAND_APP_MEMORY) {
    return process.env.DROIDHAND_APP_MEMORY;
  }
  const home = os.homedir();
  return path.join(home || FALLBACK_HOME_DIRS[1], ".config", "droidhand", "app_memory.json");
}

function candidateAppMemoryPaths() {
  const paths = [primaryAppMemoryPath()];
  if (!process.env.DROIDHAND_APP_MEMORY) {
    for (const fallbackHome of FALLBACK_HOME_DIRS) {
      paths.push(path.join(fallbackHome, ".config", "droidhand", "app_memory.json"));
    }
  }
  return [...new Set(paths)];
}

const bridge = new BridgeClient({ loadConfig: loadConfigFile });
const vscreen = createVscreenAdapter({ bridge, entryDir: ENTRY_DIR });
const memory = createMemoryStore({
  entryDir: ENTRY_DIR,
  primaryPath: primaryAppMemoryPath,
  candidatePaths: candidateAppMemoryPaths,
});
const dispatcher = createToolDispatcher(
  createToolHandlers({ bridge, privacy, vscreen, memory }),
);

// ---------------------------------------------------------------------------
// Stdio MCP JSON-RPC 2.0 loop
// ---------------------------------------------------------------------------

function writeRpc(payload) {
  process.stdout.write(`${JSON.stringify(payload)}\n`);
}

function sendResult(id, result) {
  writeRpc({ jsonrpc: "2.0", id, result });
}

function sendError(id, code, message, data = undefined) {
  const error = { code, message };
  if (data !== undefined) {
    error.data = data;
  }
  writeRpc({ jsonrpc: "2.0", id, error });
}

async function handleRpcMessage(msg) {
  if (!msg || typeof msg !== "object" || Array.isArray(msg) || msg.jsonrpc !== "2.0" || typeof msg.method !== "string") {
    const id = msg && typeof msg === "object" && "id" in msg ? msg.id : null;
    sendError(id, -32600, "Invalid Request");
    return;
  }

  const hasId = Object.prototype.hasOwnProperty.call(msg, "id") && msg.id !== undefined && msg.id !== null;
  const { id, method, params } = msg;

  switch (method) {
    case "initialize": {
      if (!hasId) return;
      sendResult(id, {
        protocolVersion: MCP_PROTOCOL_VERSION,
        capabilities: {
          tools: {},
        },
        serverInfo: {
          name: SERVER_NAME,
          version: SERVER_VERSION,
        },
      });
      return;
    }
    case "notifications/initialized":
    case "notifications/cancelled": {
      if (hasId) {
        sendResult(id, {});
      }
      return;
    }
    case "ping": {
      if (hasId) {
        sendResult(id, {});
      }
      return;
    }
    case "tools/list": {
      if (!hasId) return;
      sendResult(id, { tools: dispatcher.listTools() });
      return;
    }
    case "tools/call": {
      if (!hasId) return;
      if (!params || typeof params !== "object" || Array.isArray(params) || typeof params.name !== "string") {
        sendError(id, -32602, "Invalid params: tools/call requires { name, arguments? }");
        return;
      }
      const toolName = params.name;
      const args = params.arguments && typeof params.arguments === "object" && !Array.isArray(params.arguments)
        ? params.arguments
        : {};
      const result = await dispatcher.callTool(toolName, args);
      sendResult(id, result);
      return;
    }
    default: {
      if (hasId) {
        sendError(id, -32601, `Method not found: ${method}`);
      }
    }
  }
}

function main() {
  const rl = readline.createInterface({
    input: process.stdin,
    crlfDelay: Infinity,
  });

  let actionQueue = Promise.resolve();
  const inFlight = new Set();
  let stdinClosed = false;

  const maybeExit = () => {
    if (stdinClosed && inFlight.size === 0) {
      bridge.close();
      process.exit(0);
    }
  };

  const dispatchItem = (msg) => {
    const runTask = async () => {
      await handleRpcMessage(msg);
    };

    let taskPromise;
    if (dispatcher.shouldQueue(msg)) {
      taskPromise = actionQueue.then(runTask);
      actionQueue = taskPromise.catch(() => {
        // Error isolation: keep serial action queue advancing after a failed task.
      });
    } else {
      taskPromise = runTask();
    }

    const tracked = taskPromise
      .catch((err) => {
        process.stderr.write(`droidhand-mcp error: ${String(err?.stack || err)}\n`);
      })
      .finally(() => {
        inFlight.delete(tracked);
        maybeExit();
      });
    inFlight.add(tracked);
  };

  rl.on("line", (line) => {
    const trimmed = line.trim();
    if (!trimmed) return;
    let msg;
    try {
      msg = JSON.parse(trimmed);
    } catch {
      sendError(null, -32700, "Parse error");
      return;
    }
    if (Array.isArray(msg)) {
      for (const item of msg) {
        dispatchItem(item);
      }
    } else {
      dispatchItem(msg);
    }
  });

  rl.on("close", () => {
    stdinClosed = true;
    maybeExit();
  });
}

main();
