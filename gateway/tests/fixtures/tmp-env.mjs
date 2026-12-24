// Reusable isolated temp-env, file snapshot/restore, and subprocess gateway scenario fixture.
//
// Domain test migration template (R-151, providers first; follow the same pattern in separate PRs
// for `sched`, `queue`, and `acp`):
//   1. Place new tests at top-level `gateway/tests/<domain>-<aspect>.test.mjs` so `scripts/test.mjs`
//      flat discovery (`node scripts/test.mjs <domain>`) and `gw-lint.mjs` naming rules stay aligned.
//   2. Reuse `fixtures/tmp-env.mjs`, `fixtures/http-mock.mjs`, and `fixtures/mock-acp.mjs` instead of
//      re-implementing ad-hoc `mkdtempSync`, `http.createServer`, or mock JSON-RPC ACP scripts.
//   3. Preserve every existing assertion when migrating legacy wave files; once a legacy file is
//      fully migrated, delete it and shrink `scripts/gw-lint-baseline.json` (`legacyWaveTests`).
//   4. "迁完再收旧钩子" (migrate first, tighten hooks last): do NOT remove or narrow legacy test hooks
//      such as `_billForTest`, `_schedForTest`, `_extForTest`, or `CARD` until every consumer test in
//      that domain has been migrated onto public APIs / narrow reset+clock hooks.
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { after } from "node:test";
import { fileURLToPath } from "node:url";

export { createMockAcp } from "./mock-acp.mjs";

export const GATEWAY_GW_DIR = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..", "gw");

function resolveTmpBase(baseDir) {
  if (baseDir) return path.resolve(baseDir);
  if (process.env.CCAPP_WORKSPACE) return path.resolve(process.env.CCAPP_WORKSPACE);
  if (process.env.CCAPP_TMP) return path.resolve(process.env.CCAPP_TMP);
  return os.tmpdir();
}

/**
 * Create an isolated temporary directory and register automatic cleanup via `node:test`'s `after()`.
 */
export function createTempDir(prefix = "gw-test-", { baseDir, registerAfter = true } = {}) {
  const root = resolveTmpBase(baseDir);
  fs.mkdirSync(root, { recursive: true });
  const dir = fs.mkdtempSync(path.join(root, prefix));
  const cleanup = () => {
    try { fs.rmSync(dir, { recursive: true, force: true }); } catch { /* best-effort temp cleanup */ }
  };
  if (registerAfter) after(cleanup);
  return { dir, cleanup };
}

/**
 * Snapshot a file on disk and restore its exact pre-test state (or delete if absent) on `restore()`
 * and automatically in `after()` unless `registerAfter: false`.
 */
export function snapshotFile(filePath, { registerAfter = true } = {}) {
  const had = fs.existsSync(filePath);
  const prev = had ? fs.readFileSync(filePath) : null;
  let restored = false;
  const restore = () => {
    if (restored) return;
    restored = true;
    try {
      if (!had) {
        fs.rmSync(filePath, { force: true });
      } else {
        fs.mkdirSync(path.dirname(filePath), { recursive: true });
        fs.writeFileSync(filePath, prev);
      }
    } catch { /* best-effort fixture file restore */ }
  };
  if (registerAfter) after(restore);
  return { had, prev, restore };
}

/**
 * Run a gateway scenario in a fresh Node ESM subprocess with its own isolated `CCAPP_HOME` / `HOME` /
 * `CCAPP_WORKSPACE`, seeding optional files relative to `home` before modules load.
 *
 * The snippet receives `GW` (absolute path to `gateway/gw`), `HOME_DIR`, and `WS_DIR` as bindings,
 * and may print a final JSON line to stdout (parsed into `result.json` when valid).
 */
export function runGwScenario(files = {}, code = "", opts = {}) {
  const {
    prefix = "gw-scen-",
    baseDir,
    env: extraEnv = {},
    timeoutMs = 30000,
    registerAfter = true,
  } = opts;
  const { dir: home, cleanup } = createTempDir(prefix, { baseDir, registerAfter });
  const workspace = path.join(home, "ws");
  fs.mkdirSync(workspace, { recursive: true });

  for (const [rel, content] of Object.entries(files)) {
    const abs = path.join(home, rel);
    fs.mkdirSync(path.dirname(abs), { recursive: true });
    if (content && typeof content === "object" && Object.hasOwn(content, "content")) {
      const text = typeof content.content === "string" ? content.content : JSON.stringify(content.content);
      fs.writeFileSync(abs, text, content.mode ? { mode: content.mode } : undefined);
    } else {
      fs.writeFileSync(abs, typeof content === "string" ? content : JSON.stringify(content));
    }
  }

  const header = [
    `const GW = ${JSON.stringify(GATEWAY_GW_DIR)};`,
    `const HOME_DIR = ${JSON.stringify(home)};`,
    `const WS_DIR = ${JSON.stringify(workspace)};`,
  ].join("\n");
  const src = `${header}\n${code}\nprocess.exit(0);`;

  const childEnv = {
    ...process.env,
    CCAPP_TEST: "1",
    CCAPP_HOME: home,
    HOME: home,
    CCAPP_WORKSPACE: workspace,
    CCAPP_PREFIX: "",
    CCAPP_TMP: home,
    ...extraEnv,
  };
  for (const [k, v] of Object.entries(childEnv)) {
    if (v === undefined) delete childEnv[k];
  }

  const r = spawnSync(process.execPath, ["--input-type=module", "-e", src], {
    env: childEnv,
    encoding: "utf8",
    timeout: timeoutMs,
  });
  const stdout = r.stdout || "";
  const stderr = r.stderr || "";
  const out = stdout.trim().split("\n").pop() || "";
  let json = null;
  if (out) {
    try { json = JSON.parse(out); } catch { /* non-JSON stdout allowed */ }
  }
  return { rc: r.status, signal: r.signal, stdout, stderr, out, json, home, workspace, cleanup };
}
