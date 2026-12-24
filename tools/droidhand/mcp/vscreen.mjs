/**
 * DroidHand MCP virtual display adapter (Node.js ESM, zero deps).
 *
 * Responsibilities:
 *   - Reuse an existing virtual screen via bridge POST /vscreen/create, OR
 *     delegate creation ONCE to the sibling droidhand.py CLI (resolved from
 *     droidhand-mcp.mjs's entrypoint directory, with DROIDHAND_CLI override).
 *   - Never replicate CLI privileged creation, registration, or vscreen-state.json lifecycle.
 *   - Preserve R-24 blast-radius isolation: per-slot destroy (display > 0) calls
 *     ONLY POST /vscreen/slot/destroy and never escalates to whole-core /vscreen/destroy.
 */

import { spawn } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { buildQuery } from "./handlers.mjs";

const MODULE_PARENT_DIR = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");

export function resolveCliPath({ entryDir, env = process.env } = {}) {
  const override = typeof env?.DROIDHAND_CLI === "string" ? env.DROIDHAND_CLI.trim() : "";
  if (override) {
    return override;
  }
  const baseDir = typeof entryDir === "string" && entryDir.trim()
    ? path.resolve(entryDir)
    : MODULE_PARENT_DIR;
  return path.join(baseDir, "droidhand.py");
}

export function redactTokenText(text, token) {
  let out = typeof text === "string" ? text : "";
  if (token && token.length >= 6) {
    out = out.split(token).join("***");
  }
  return out;
}

export function parseLastJsonObject(raw) {
  if (typeof raw !== "string") return null;
  const trimmed = raw.trim();
  if (!trimmed) return null;
  try {
    const parsed = JSON.parse(trimmed);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      return parsed;
    }
  } catch {
    // Fall back to line-by-line scan below.
  }
  const lines = trimmed.split(/\r?\n/);
  for (let i = lines.length - 1; i >= 0; i--) {
    const line = lines[i].trim();
    if (!line.startsWith("{")) continue;
    try {
      const parsed = JSON.parse(line);
      if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
        return parsed;
      }
    } catch {
      // Keep scanning earlier lines.
    }
  }
  return null;
}

export function buildCreateCliArgs(cliPath, args = {}) {
  const cliArgs = [cliPath, "--json", "vscreen", "create"];

  if (args.preset !== undefined && args.preset !== null && args.preset !== "") {
    const preset = String(args.preset).trim().toLowerCase();
    if (preset !== "fast" && preset !== "default") {
      return {
        ok: false,
        error: "invalid_preset",
        preset: args.preset,
        hint: "preset must be 'fast' or 'default'.",
      };
    }
    cliArgs.push("--preset", preset);
  }

  if (args.independent_power === true) {
    cliArgs.push("--independent-power");
  }

  for (const [key, flag, minVal] of [
    ["width", "--width", 1],
    ["height", "--height", 1],
    ["dpi", "--dpi", 1],
    ["max_slots", "--max-slots", 1],
    ["idle_exit", "--idle-exit", 0],
  ]) {
    if (args[key] !== undefined && args[key] !== null) {
      if (!Number.isInteger(args[key]) || args[key] < minVal) {
        return {
          ok: false,
          error: "invalid_parameter",
          parameter: key,
        };
      }
      cliArgs.push(flag, String(args[key]));
    }
  }

  if (args.force === true) {
    cliArgs.push("--force");
  }

  return { ok: true, cliArgs };
}

export function createVscreenAdapter({
  bridge,
  entryDir,
  env = process.env,
  spawnFn = spawn,
  existsSyncFn = fs.existsSync,
  pythonBin = null,
} = {}) {
  if (!bridge) {
    throw new Error("createVscreenAdapter requires a bridge client");
  }

  function delegateCreateCli(args = {}) {
    const cliPath = resolveCliPath({ entryDir, env });
    if (!existsSyncFn(cliPath)) {
      return Promise.resolve({
        ok: false,
        error: "cli_not_found",
        path: cliPath,
        hint: "droidhand.py CLI script not found next to droidhand-mcp.mjs.",
      });
    }

    const built = buildCreateCliArgs(cliPath, args);
    if (!built.ok) {
      return Promise.resolve(built);
    }

    bridge.refreshCredentialsIfNeeded();
    const childEnv = {
      ...env,
      PYTHONDONTWRITEBYTECODE: "1",
      DROIDHAND_URL: bridge.endpoint.baseUrl,
    };
    if (bridge.token) {
      childEnv.DROIDHAND_TOKEN = bridge.token;
    }

    const requestedTimeout = Number(args.timeout_ms);
    const timeoutMs = Number.isFinite(requestedTimeout) && requestedTimeout > 0
      ? Math.max(5000, Math.min(requestedTimeout, 120000))
      : 95000;
    const pyExec = pythonBin || env?.DROIDHAND_PYTHON || "python3";

    return new Promise((resolve) => {
      let settled = false;
      let stdout = "";
      let stderr = "";
      let child;
      const finish = (payload) => {
        if (settled) return;
        settled = true;
        resolve(payload);
      };

      try {
        child = spawnFn(pyExec, built.cliArgs, {
          stdio: ["ignore", "pipe", "pipe"],
          env: childEnv,
        });
      } catch (err) {
        finish({
          ok: false,
          error: "python3_spawn_failed",
          detail: redactTokenText(String(err?.message || err), bridge.token),
        });
        return;
      }

      const timer = setTimeout(() => {
        try {
          child.kill("SIGTERM");
        } catch {
          // Ignore termination failure on already-exited child.
        }
        setTimeout(() => {
          try {
            child.kill("SIGKILL");
          } catch {
            // Ignore kill failure on already-exited child.
          }
        }, 1000).unref?.();
        finish({
          ok: false,
          error: "vscreen_create_timeout",
          timeout_ms: timeoutMs,
        });
      }, timeoutMs);
      timer.unref?.();

      child.stdout.on("data", (chunk) => {
        stdout += chunk.toString("utf8");
      });
      child.stderr.on("data", (chunk) => {
        stderr += chunk.toString("utf8");
      });
      child.on("error", (err) => {
        clearTimeout(timer);
        finish({
          ok: false,
          error: "python3_spawn_failed",
          detail: redactTokenText(String(err?.message || err), bridge.token),
        });
      });
      child.on("close", (code) => {
        clearTimeout(timer);
        const parsed = parseLastJsonObject(stdout);
        if (parsed) {
          delete parsed.token;
          if (code !== 0 && parsed.ok === undefined) {
            parsed.ok = false;
          }
          finish(parsed);
          return;
        }
        const rawDetail = (stderr || stdout).trim().slice(0, 500);
        finish({
          ok: false,
          error: "vscreen_create_failed",
          exit_code: code,
          detail: redactTokenText(rawDetail, bridge.token),
        });
      });
    });
  }

  async function create(args = {}) {
    if (args.force === true) {
      const ks = await bridge.json("/kill_switch", "GET");
      if (!ks.ok) {
        return ks;
      }
      if (ks.active === true) {
        return { ok: false, error: "kill_switch_active" };
      }
      return delegateCreateCli(args);
    }

    const payload = {};
    if (args.display !== undefined) payload.display = args.display;
    if (args.preset !== undefined) payload.preset = args.preset;
    if (args.independent_power !== undefined) payload.independent_power = args.independent_power;

    const pre = await bridge.json("/vscreen/create", "POST", payload);
    if (pre.ok) {
      return pre;
    }
    if (pre.error === "privileged_create_required") {
      return delegateCreateCli(args);
    }
    return pre;
  }

  async function status(args = {}) {
    const qs = args.display !== undefined && args.display > 0
      ? buildQuery({ display: args.display })
      : "";
    return bridge.json(`/vscreen/status${qs}`, "GET");
  }

  async function clear(args = {}) {
    const payload = {};
    if (args.display !== undefined && args.display > 0) {
      payload.display = args.display;
    }
    return bridge.json("/vscreen/clear", "POST", payload);
  }

  async function destroy(args = {}) {
    if (args.display !== undefined && args.display > 0) {
      const res = await bridge.json("/vscreen/slot/destroy", "POST", { display: args.display });
      if (!res.ok && res.http === 404 && res.error === "not_found") {
        return {
          ...res,
          ok: false,
          hint: "Per-slot destroy (/vscreen/slot/destroy) is not supported by this bridge; omit display to explicitly destroy all virtual screens.",
        };
      }
      return res;
    }
    return bridge.json("/vscreen/destroy", "POST", {});
  }

  async function slots() {
    return bridge.json("/vscreen/slots", "GET");
  }

  return {
    create,
    status,
    clear,
    destroy,
    slots,
    resolveCliPath: () => resolveCliPath({ entryDir, env }),
  };
}
