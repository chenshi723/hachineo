/**
 * DroidHand MCP app_memory persistence store (Node.js ESM, zero deps).
 *
 * Primary persistence path:
 *   Delegates field-level atomic merge + fcntl.flock + fsync + os.replace to the sibling
 *   app_memory.py narrow CLI (`python3 -B app_memory.py merge`), resolved from droidhand-mcp.mjs's directory.
 *
 * Strictly scoped JS fallback:
 *   Activated ONLY when spawning the Python interpreter fails with ENOENT (no Python available).
 *   Real failures (timeouts, EACCES, non-zero exit, disk/permission I/O errors) are NEVER swallowed
 *   into fallback. Note: .mjs.lock provides JS-to-JS exclusion only and is not cross-language flock.
 */

import { spawn } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { blockedErrorResponse } from "./handlers.mjs";
import {
  containsSensitiveText,
  isBlockedUri,
  isProtectedOrBlocked,
  mergeAppEntry,
  normalizePkg,
  sanitizeAppEntry,
  sanitizeMemoryDoc,
} from "./privacy.mjs";

export {
  containsSensitiveText,
  isBlockedUri,
  isProtectedOrBlocked,
  mergeAppEntry,
  normalizePkg,
  privacy,
  sanitizeAppEntry,
  sanitizeMemoryDoc,
} from "./privacy.mjs";

const MODULE_PARENT_DIR = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const DEFAULT_MERGE_TIMEOUT_MS = 10000;

export function resolveAppMemoryPyPath(entryDir) {
  const baseDir = typeof entryDir === "string" && entryDir.trim()
    ? path.resolve(entryDir)
    : MODULE_PARENT_DIR;
  return path.join(baseDir, "app_memory.py");
}

function isPidDead(pid) {
  if (!Number.isInteger(pid) || pid <= 0) return true;
  try {
    process.kill(pid, 0);
    return false;
  } catch (err) {
    return Boolean(err && err.code === "ESRCH");
  }
}

export async function withFallbackMjsLock(targetPath, fn, { timeoutMs = 3000 } = {}) {
  const resolved = path.resolve(targetPath);
  const dir = path.dirname(resolved);
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
  const lockPath = `${resolved}.mjs.lock`;
  const deadline = Date.now() + timeoutMs;
  let lockFd = null;

  while (lockFd === null) {
    try {
      lockFd = fs.openSync(
        lockPath,
        fs.constants.O_CREAT | fs.constants.O_EXCL | fs.constants.O_RDWR,
        0o600,
      );
      fs.writeFileSync(lockFd, `${process.pid}\n${Date.now()}\n`, "utf8");
      break;
    } catch (err) {
      if (!err || err.code !== "EEXIST") {
        throw err;
      }
      try {
        const st = fs.statSync(lockPath);
        let stale = Date.now() - st.mtimeMs > 10000;
        if (!stale) {
          const content = fs.readFileSync(lockPath, "utf8").trim();
          const ownerPid = content ? Number(content.split("\n")[0]) : 0;
          if (!Number.isInteger(ownerPid) || ownerPid <= 0) {
            stale = Date.now() - st.mtimeMs > 250;
          } else if (ownerPid !== process.pid && isPidDead(ownerPid)) {
            stale = true;
          }
        }
        if (stale) {
          fs.unlinkSync(lockPath);
          continue;
        }
      } catch {
        // Lockfile may have just been released; retry acquire.
      }
      if (Date.now() >= deadline) {
        throw Object.assign(new Error("app_memory_lock_timeout"), { errorCode: "app_memory_lock_timeout" });
      }
      await new Promise((r) => setTimeout(r, 15));
    }
  }

  try {
    return await fn(resolved);
  } finally {
    try {
      fs.closeSync(lockFd);
    } catch {
      // Ignore close failure during lock cleanup.
    }
    try {
      fs.unlinkSync(lockPath);
    } catch {
      // Ignore unlink failure if lockfile was already removed.
    }
  }
}

function readSingleMemoryFileUnlocked(targetPath) {
  try {
    const raw = fs.readFileSync(targetPath, "utf8");
    return sanitizeMemoryDoc(JSON.parse(raw));
  } catch (err) {
    if (err && (err.code === "ENOENT" || err instanceof SyntaxError)) {
      return { version: 1, apps: {} };
    }
    throw err;
  }
}

export function writeAppMemoryAtomic(target, memory) {
  const resolved = path.resolve(target);
  const dir = path.dirname(resolved);
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
  const tmpName = `.app_memory.${process.pid}.${crypto.randomBytes(6).toString("hex")}.tmp`;
  const tmpPath = path.join(dir, tmpName);
  const sanitized = sanitizeMemoryDoc(memory);
  const payload = JSON.stringify(sanitized, null, 2);
  let fd = null;
  try {
    fd = fs.openSync(tmpPath, fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_EXCL, 0o600);
    fs.writeFileSync(fd, payload, "utf8");
    fs.fsyncSync(fd);
    fs.closeSync(fd);
    fd = null;
    fs.chmodSync(tmpPath, 0o600);
    fs.renameSync(tmpPath, resolved);
  } catch (err) {
    if (fd !== null) {
      try {
        fs.closeSync(fd);
      } catch {
        // Ignore close failure while unwinding write error.
      }
    }
    try {
      fs.unlinkSync(tmpPath);
    } catch {
      // Ignore temp cleanup failure.
    }
    throw err;
  }
  return resolved;
}

export async function mergeAndSaveAppMemoryFallback(targetPath, pkg, cleanDelta, { lockTimeoutMs = 3000 } = {}) {
  const cleanPkg = normalizePkg(pkg);
  if (!cleanPkg || isProtectedOrBlocked(cleanPkg)) {
    throw Object.assign(new Error("protected_package_blocked"), { errorCode: "protected_package_blocked" });
  }
  const sanitizedDelta = sanitizeAppEntry(cleanDelta);
  if (Object.keys(sanitizedDelta).length === 0) {
    throw Object.assign(new Error("empty_or_rejected_memory"), { errorCode: "empty_or_rejected_memory" });
  }
  return withFallbackMjsLock(targetPath, (resolved) => {
    const mem = readSingleMemoryFileUnlocked(resolved);
    const mergedEntry = mergeAppEntry(mem.apps[cleanPkg] || {}, sanitizedDelta);
    mem.apps[cleanPkg] = mergedEntry;
    writeAppMemoryAtomic(resolved, mem);
    return { target: resolved, entry: mergedEntry, backend: "js_fallback" };
  }, { timeoutMs: lockTimeoutMs });
}

export function mergeMemoryWithPythonModule({
  targetPath,
  pkg,
  cleanDelta,
  entryDir,
  env = process.env,
  spawnFn = spawn,
  pythonBin = null,
  timeoutMs = null,
}) {
  const pyExec = pythonBin || env?.DROIDHAND_PYTHON || "python3";
  const scriptPath = resolveAppMemoryPyPath(entryDir);
  const envTimeout = Number(env?.DROIDHAND_MEMORY_MERGE_TIMEOUT_MS);
  const effectiveTimeout = Number.isFinite(timeoutMs) && timeoutMs > 0
    ? timeoutMs
    : (Number.isFinite(envTimeout) && envTimeout >= 100 ? envTimeout : DEFAULT_MERGE_TIMEOUT_MS);

  return new Promise((resolve, reject) => {
    let settled = false;
    let stdout = "";
    let stderr = "";
    let child;

    const finishResolve = (val) => {
      if (settled) return;
      settled = true;
      resolve(val);
    };
    const finishReject = (err) => {
      if (settled) return;
      settled = true;
      reject(err);
    };

    try {
      child = spawnFn(pyExec, ["-B", scriptPath, "merge"], {
        stdio: ["pipe", "pipe", "pipe"],
        env: { ...env, PYTHONDONTWRITEBYTECODE: "1" },
      });
    } catch (err) {
      finishReject(err);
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
      }, 500).unref?.();
      finishReject(Object.assign(
        new Error(`app_memory_merge_timeout (${effectiveTimeout}ms)`),
        { code: "ETIMEDOUT", errorCode: "app_memory_merge_timeout" },
      ));
    }, effectiveTimeout);
    timer.unref?.();

    child.stdout.on("data", (d) => {
      stdout += d.toString("utf8");
    });
    child.stderr.on("data", (d) => {
      stderr += d.toString("utf8");
    });
    child.stdin.on("error", () => {
      // Ignore EPIPE when child exits before consuming stdin; close handler reports actual exit error.
    });
    child.on("error", (err) => {
      clearTimeout(timer);
      finishReject(err);
    });
    child.on("close", (code) => {
      clearTimeout(timer);
      let parsed = null;
      if (stdout.trim()) {
        try {
          parsed = JSON.parse(stdout);
        } catch {
          // Handled below as invalid JSON response.
        }
      }
      if (code !== 0) {
        const detail = (parsed && (parsed.detail || parsed.error)) || stderr.trim().slice(0, 240) || `exit_${code}`;
        finishReject(Object.assign(
          new Error(`app_memory_merge_failed (${code}): ${detail}`),
          { errorCode: (parsed && parsed.error) || "app_memory_merge_failed" },
        ));
        return;
      }
      if (!parsed || typeof parsed !== "object" || parsed.ok !== true) {
        finishReject(Object.assign(
          new Error(`app_memory_merge_invalid_response: ${stdout.slice(0, 200)}`),
          { errorCode: (parsed && parsed.error) || "app_memory_merge_failed" },
        ));
        return;
      }
      finishResolve({
        target: parsed.target || path.resolve(targetPath),
        entry: sanitizeAppEntry(parsed.entry || cleanDelta),
        backend: "python",
      });
    });

    child.stdin.end(JSON.stringify({
      target: path.resolve(targetPath),
      pkg,
      delta: cleanDelta,
    }));
  });
}

export function createMemoryStore({
  entryDir,
  primaryPath,
  candidatePaths,
  env = process.env,
  spawnFn = spawn,
  pythonBin = null,
  mergeTimeoutMs = null,
} = {}) {
  const resolvePrimary = typeof primaryPath === "function" ? primaryPath : () => primaryPath;
  const resolveCandidates = typeof candidatePaths === "function"
    ? candidatePaths
    : () => (Array.isArray(candidatePaths) ? candidatePaths : [resolvePrimary()]);

  function load() {
    for (const filePath of resolveCandidates()) {
      if (!filePath) continue;
      try {
        const raw = fs.readFileSync(filePath, "utf8");
        return sanitizeMemoryDoc(JSON.parse(raw));
      } catch {
        // Ignore missing or unreadable candidate files.
      }
    }
    return { version: 1, apps: {} };
  }

  function formatHints(pkg) {
    const cleanPkg = normalizePkg(pkg);
    if (!cleanPkg || isProtectedOrBlocked(cleanPkg)) {
      return null;
    }
    const mem = load();
    const entry = mem.apps[cleanPkg];
    if (!entry || typeof entry !== "object") {
      return null;
    }
    const parts = [];
    if (typeof entry.profile === "string" && entry.profile.trim()) {
      parts.push(`profile=${entry.profile.trim()}`);
    }
    if (Array.isArray(entry.hints) && entry.hints.length > 0) {
      const h = entry.hints.filter((x) => typeof x === "string" && x.trim()).slice(0, 4);
      if (h.length > 0) parts.push(`hints=${h.join(" | ")}`);
    }
    if (Array.isArray(entry.deeplinks) && entry.deeplinks.length > 0) {
      const dl = entry.deeplinks
        .filter((x) => x && typeof x.uri === "string" && x.uri.trim())
        .slice(0, 3)
        .map((x) => (x.label ? `${x.label}:${x.uri}` : x.uri));
      if (dl.length > 0) parts.push(`deeplinks=${dl.join(", ")}`);
    }
    if (Array.isArray(entry.skip_texts) && entry.skip_texts.length > 0) {
      const sk = entry.skip_texts.filter((x) => typeof x === "string" && x.trim()).slice(0, 5);
      if (sk.length > 0) parts.push(`skip=${sk.join("/")}`);
    }
    if (entry.recipes && typeof entry.recipes === "object") {
      const recipeNames = Object.keys(entry.recipes).slice(0, 4);
      if (recipeNames.length > 0) parts.push(`recipes=${recipeNames.join(",")}`);
    }
    if (parts.length === 0) {
      return null;
    }
    return `# app_hints (${cleanPkg}): ${parts.join("; ")}`;
  }

  async function mergeAndSave(targetPath, pkg, cleanDelta) {
    try {
      return await mergeMemoryWithPythonModule({
        targetPath,
        pkg,
        cleanDelta,
        entryDir,
        env,
        spawnFn,
        pythonBin,
        timeoutMs: mergeTimeoutMs,
      });
    } catch (err) {
      // Strictly fall back to JS ONLY when no Python interpreter is available (ENOENT on spawn).
      if (!err || err.code !== "ENOENT") {
        throw err;
      }
      return mergeAndSaveAppMemoryFallback(targetPath, pkg, cleanDelta);
    }
  }

  function get(args = {}) {
    const pkg = normalizePkg(args.package);
    if (pkg && isProtectedOrBlocked(pkg)) {
      return blockedErrorResponse(pkg);
    }
    const mem = load();
    if (pkg) {
      const entry = mem.apps[pkg] || null;
      return {
        ok: true,
        package: pkg,
        found: Boolean(entry),
        entry,
        app_hints: formatHints(pkg),
      };
    }
    const safeApps = {};
    for (const [k, v] of Object.entries(mem.apps)) {
      if (!isProtectedOrBlocked(k)) {
        safeApps[k] = v;
      }
    }
    return {
      ok: true,
      count: Object.keys(safeApps).length,
      packages: Object.keys(safeApps),
      apps: safeApps,
    };
  }

  async function record(args = {}) {
    const pkg = normalizePkg(args.package);
    if (!pkg) {
      return { ok: false, error: "missing_package" };
    }
    if (isProtectedOrBlocked(pkg)) {
      return blockedErrorResponse(pkg);
    }

    const delta = {};
    let rejectedReason = null;

    if (args.preset && typeof args.preset === "string") {
      const prof = args.preset.trim();
      if (containsSensitiveText(prof) || isBlockedUri(prof)) {
        rejectedReason = "sensitive_content_rejected";
      } else if (prof) {
        delta.profile = prof.slice(0, 64);
      }
    }

    if (typeof args.text === "string" && args.text.trim()) {
      const rawText = args.text.trim();
      let parsedObj = null;
      if (rawText.startsWith("{")) {
        try {
          const candidate = JSON.parse(rawText);
          if (candidate && typeof candidate === "object" && !Array.isArray(candidate)) {
            parsedObj = candidate;
          }
        } catch {
          // Treat as plain hint string.
        }
      }
      if (parsedObj) {
        const candidateEntry = sanitizeAppEntry(parsedObj);
        if (Object.keys(candidateEntry).length === 0) {
          rejectedReason = "sensitive_or_empty_memory";
        } else {
          Object.assign(delta, candidateEntry);
        }
      } else if (containsSensitiveText(rawText) || isBlockedUri(rawText)) {
        rejectedReason = "sensitive_content_rejected";
      } else if (rawText.length <= 160) {
        delta.hints = [rawText];
      } else {
        rejectedReason = "empty_or_rejected_memory";
      }
    }

    const cleanDelta = sanitizeAppEntry(delta);
    if (rejectedReason && Object.keys(cleanDelta).length === 0) {
      return {
        ok: false,
        error: rejectedReason,
        package: pkg,
        hint: "Secrets, OTPs, typed text, and blocked URIs (file:/intent:/android-app:/content://com.local.droidhand*) cannot be stored in app_memory.json.",
      };
    }
    if (Object.keys(cleanDelta).length === 0) {
      return {
        ok: false,
        error: rejectedReason || "empty_or_rejected_memory",
        package: pkg,
      };
    }

    const target = resolvePrimary();
    let saved;
    try {
      saved = await mergeAndSave(target, pkg, cleanDelta);
    } catch (err) {
      return {
        ok: false,
        error: err?.errorCode || "app_memory_merge_failed",
        package: pkg,
        detail: String(err?.message || err),
      };
    }
    return {
      ok: true,
      package: pkg,
      path: saved.target,
      entry: saved.entry,
      app_hints: formatHints(pkg),
      ...(rejectedReason ? { warning: rejectedReason } : {}),
    };
  }

  return {
    load,
    formatHints,
    mergeAndSave,
    get,
    record,
  };
}
