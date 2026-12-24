/**
 * scripts/stage5-gate-schema.mjs —— Stage 5 门禁公共契约、隔离环境与报告渲染模块
 *
 * 职责：
 *   - 宿主环境隔离审计（auditHostEnvironment）与子进程最小白名单环境构建（buildIsolatedChildEnv）
 *   - 短路径私有隔离沙箱创建（createSandbox，防止 Chromium 108B Unix Socket 路径截断）
 *   - 只读 android.jar 定位（resolveAndroidJar，绝不启用 ALLOW_NO_ANDROID_JAR=1）
 *   - gate-result.json 契约校验（validateGateResult）、双裁决聚合（computeVerdicts）与输入清单校验（validateInputsManifest）
 *   - 失败/阻塞待办清单渲染（renderTodoMarkdown）
 */
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

export const VALID_PROFILES = new Set(["offline", "candidate", "release-check"]);
export const VALID_CODE_VERDICTS = new Set(["PASS", "FAIL", "PENDING"]);
export const VALID_RELEASE_VERDICTS = new Set(["ADMITTED", "BLOCKED", "FAIL"]);
export const VALID_CHECK_STATUSES = new Set(["PASS", "FAIL", "BLOCKED", "NOT_RUN", "N_A"]);
export const HEX40_RE = /^[0-9a-f]{40}$/;
export const HEX64_RE = /^[0-9a-f]{64}$/;
export const ISO_UTC_RE = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?:Z|[+-]\d{2}:\d{2})$/;

// Android targetSdk >= 29 (W^X) 下 libtermux-exec-linker-ld-preload 与 loader 模式所需只读加载器变量
export const ANDROID_LOADER_WHITELIST = new Set([
  "CCAPP_EXEC",
  "CCAPP_LD",
  "CCAPP_BIONIC_PRELOAD",
  "CCAPP_GLIBC_LIB",
  "CCAPP_GLIBC_PRELOAD",
]);

export const EXPLICIT_FORBIDDEN_VARS = new Set([
  "CODEX_HOME",
  "CODEX_SQLITE_HOME",
  "CCAPP_HOME",
  "CCAPP_TOOL_SNAPSHOT",
  "NODE_OPTIONS",
  "APP_ENGINE",
]);

export const FORBIDDEN_PREFIX_RE = /^(?:CODEX_|CLAUDE_CODE_|ANTHROPIC_|OPENAI_|GEMINI_|NPM_CONFIG_|GIT_CONFIG_|GIT_DIR$|GIT_WORK_TREE$|GIT_INDEX_FILE$)/i;

const PRIVATE_SHORT_TMP_FALLBACK_PREFIX = "/data/user/0/ha.chi.neo/files/usr";
export const CHROMIUM_SOCKET_SUFFIX_SAMPLE = ".org.chromium.Chromium.XXXXXX/SingletonSocket";
export const MAX_UNIX_SUN_PATH_BYTES = 108;
// 108B sockaddr_un.sun_path 减去 Chromium 实际绑定路径 "/.org.chromium.Chromium.XXXXXX/SingletonSocket" (46B)、NUL 终止符 (1B) 与 1B 安全余量（共 48B）
const CHROMIUM_SOCKET_HEADROOM_BYTES = 48;
export const MAX_SANDBOX_TMPDIR_BYTES = MAX_UNIX_SUN_PATH_BYTES - CHROMIUM_SOCKET_HEADROOM_BYTES; // 60

export function isPlainObject(v) {
  return v !== null && typeof v === "object" && !Array.isArray(v);
}

export function hasKey(obj, key) {
  return Object.prototype.hasOwnProperty.call(obj, key) && obj[key] !== undefined && obj[key] !== null;
}

export function isExactInt(v) {
  return typeof v === "number" && Number.isSafeInteger(v);
}

export function isNonEmptyString(v) {
  return typeof v === "string" && v.length > 0;
}

export function isSafeRelPath(s) {
  if (!isNonEmptyString(s)) return false;
  if (s.startsWith("/") || s.includes("\\") || s.includes("\0") || /[\r\n]/.test(s)) return false;
  for (const part of s.split("/")) {
    if (!part || part === "." || part === "..") return false;
  }
  return true;
}

export function sha256File(filePath) {
  const h = crypto.createHash("sha256");
  h.update(fs.readFileSync(filePath));
  return h.digest("hex");
}

export function sha256String(text) {
  return crypto.createHash("sha256").update(text, "utf8").digest("hex");
}

export function safeFileSha256(filePath) {
  if (!isNonEmptyString(filePath)) return "";
  try {
    const st = fs.statSync(String(filePath));
    if (!st.isFile()) return "NON_FILE";
    return sha256File(String(filePath));
  } catch {
    return "MISSING";
  }
}

/**
 * 校验宿主环境是否干净：拒绝继承任何真实运行态目录或代理/引擎注入变量。
 */
export function auditHostEnvironment(env = process.env) {
  const loaderMode = env.CCAPP_EXEC === "loader";
  const offending = [];

  for (const [k, v] of Object.entries(env)) {
    if (v === undefined || v === null || String(v) === "") continue;
    if (EXPLICIT_FORBIDDEN_VARS.has(k)) {
      offending.push(k);
      continue;
    }
    if (FORBIDDEN_PREFIX_RE.test(k)) {
      offending.push(k);
      continue;
    }
    if (k.startsWith("CCAPP_")) {
      if (k === "CCAPP_TEST" && String(v) === "1") continue;
      if (loaderMode && ANDROID_LOADER_WHITELIST.has(k)) continue;
      offending.push(k);
    }
  }

  offending.sort();
  return {
    clean: offending.length === 0,
    offending,
    remediation: offending.length > 0 ? `unset ${offending.join(" ")}` : "",
  };
}

/**
 * 在不读取用户业务配置的前提下定位只读 android.jar。
 */
export function resolveAndroidJar(explicitPath = "", baseEnv = process.env) {
  const candidates = [];
  if (explicitPath) candidates.push(path.resolve(explicitPath));
  if (baseEnv.ANDROID_JAR) candidates.push(path.resolve(baseEnv.ANDROID_JAR));
  if (baseEnv.ANDROID_HOME) {
    const platDir = path.join(baseEnv.ANDROID_HOME, "platforms");
    if (fs.existsSync(platDir)) {
      try {
        const plats = fs.readdirSync(platDir).sort().reverse();
        for (const p of plats) candidates.push(path.join(platDir, p, "android.jar"));
      } catch {
        // Ignore unreadable SDK platforms dir.
      }
    }
  }
  if (baseEnv.HOME) {
    candidates.push(path.join(baseEnv.HOME, ".bldtools", "android.jar"));
  }
  for (const c of candidates) {
    try {
      if (c && fs.statSync(c).isFile()) return fs.realpathSync(c);
    } catch {
      // Try next candidate path.
    }
  }
  return "";
}

/**
 * 构建子进程最小隔离环境（等价 env -i + Android targetSdk 36 W^X 只读加载器白名单）。
 */
export function buildIsolatedChildEnv(baseEnv, sandbox, androidJar = "") {
  const child = {};
  const keepReadOnly = [
    "PREFIX",
    "TERMUX__PREFIX",
    "LD_PRELOAD",
    "TERMUX_EXEC__SYSTEM_LINKER_EXEC__MODE",
    "TERMUX_APP__DATA_DIR",
    "TERMUX_APP__LEGACY_DATA_DIR",
    "ANDROID__BUILD_VERSION_SDK",
    "JAVA_HOME",
    "ANDROID_ROOT",
    "ANDROID_DATA",
  ];
  for (const k of keepReadOnly) {
    if (baseEnv[k]) child[k] = String(baseEnv[k]);
  }
  if (baseEnv.CCAPP_EXEC === "loader") {
    for (const k of ANDROID_LOADER_WHITELIST) {
      if (baseEnv[k]) child[k] = String(baseEnv[k]);
    }
  }
  const prefixBin = baseEnv.PREFIX ? path.join(baseEnv.PREFIX, "bin") : "";
  const rawPath = String(baseEnv.PATH || "");
  const pathParts = rawPath
    .split(":")
    .filter((d) => d && path.basename(path.resolve(d)) !== "loader-bin");
  if (prefixBin && !pathParts.includes(prefixBin)) pathParts.unshift(prefixBin);
  for (const sysBin of ["/system/bin", "/system/xbin", "/usr/bin", "/bin"]) {
    if (fs.existsSync(sysBin) && !pathParts.includes(sysBin)) pathParts.push(sysBin);
  }
  child.PATH = pathParts.join(":");
  child.HOME = sandbox.homeDir;
  child.CCAPP_HOME = sandbox.ccappHomeDir;
  child.CCAPP_WORKSPACE = sandbox.workspaceDir;
  child.XDG_CONFIG_HOME = sandbox.xdgConfigDir;
  child.XDG_CACHE_HOME = sandbox.xdgCacheDir;
  child.XDG_DATA_HOME = sandbox.xdgDataDir;
  child.TMPDIR = sandbox.tmpDir;
  child.CCAPP_TEST = "1";
  child.LANG = "C.UTF-8";
  child.TZ = "UTC";
  if (androidJar) child.ANDROID_JAR = androidJar;
  return child;
}

/**
 * 与 gateway/tests/fixtures/stage5-contracts/gate-result.json 完全一致的自检校验器。
 */
export function validateGateResult(obj) {
  const fail = (errorCode, detail) => ({ valid: false, errorCode, detail });
  if (!isPlainObject(obj)) return fail("ERR_CORRUPTED_INPUT", "report must be object");
  if (!hasKey(obj, "schemaVersion")) return fail("ERR_MISSING_FIELD", "missing schemaVersion");
  if (!isExactInt(obj.schemaVersion)) return fail("ERR_CORRUPTED_INPUT", "schemaVersion not integer");
  if (obj.schemaVersion !== 1) return fail("ERR_UNKNOWN_VERSION", `unsupported schemaVersion=${obj.schemaVersion}`);

  for (const f of ["profile", "sourceSha", "treeSha", "generatedAt", "codeVerdict", "releaseVerdict", "exitCode", "counts", "checks"]) {
    if (!hasKey(obj, f)) return fail("ERR_MISSING_FIELD", `missing ${f}`);
  }
  if (!VALID_PROFILES.has(obj.profile)) return fail("ERR_CORRUPTED_INPUT", "invalid profile");
  if (typeof obj.sourceSha !== "string" || !HEX40_RE.test(obj.sourceSha)) return fail("ERR_CORRUPTED_INPUT", "invalid sourceSha");
  if (typeof obj.treeSha !== "string" || !HEX40_RE.test(obj.treeSha)) return fail("ERR_CORRUPTED_INPUT", "invalid treeSha");
  if (typeof obj.generatedAt !== "string" || !ISO_UTC_RE.test(obj.generatedAt)) return fail("ERR_CORRUPTED_INPUT", "invalid generatedAt");
  if (!VALID_CODE_VERDICTS.has(obj.codeVerdict)) return fail("ERR_CORRUPTED_INPUT", "invalid codeVerdict");
  if (!VALID_RELEASE_VERDICTS.has(obj.releaseVerdict)) return fail("ERR_CORRUPTED_INPUT", "invalid releaseVerdict");
  if (!isExactInt(obj.exitCode) || obj.exitCode < 0) return fail("ERR_CORRUPTED_INPUT", "invalid exitCode");
  if (!isPlainObject(obj.counts)) return fail("ERR_CORRUPTED_INPUT", "counts must be object");
  for (const k of ["pass", "fail", "blocked", "notRun", "na"]) {
    if (!hasKey(obj.counts, k)) return fail("ERR_MISSING_FIELD", `missing counts.${k}`);
    if (!isExactInt(obj.counts[k]) || obj.counts[k] < 0) return fail("ERR_CORRUPTED_INPUT", `invalid counts.${k}`);
  }
  if (!Array.isArray(obj.checks) || obj.checks.length === 0) return fail("ERR_CORRUPTED_INPUT", "checks must be non-empty array");

  const tally = { pass: 0, fail: 0, blocked: 0, notRun: 0, na: 0 };
  const seen = new Set();
  let reqFail = 0;
  let reqIncomplete = 0;
  let reqNa = 0;

  for (const item of obj.checks) {
    if (!isPlainObject(item)) return fail("ERR_CORRUPTED_INPUT", "check item not object");
    for (const k of ["caseId", "required", "status", "exitCode", "logRelPath", "reason"]) {
      if (!hasKey(item, k)) return fail("ERR_MISSING_FIELD", `missing check.${k}`);
    }
    if (!isNonEmptyString(item.caseId) || seen.has(item.caseId)) return fail("ERR_CORRUPTED_INPUT", "invalid/duplicate caseId");
    seen.add(item.caseId);
    if (typeof item.required !== "boolean") return fail("ERR_CORRUPTED_INPUT", "check.required not boolean");
    if (!VALID_CHECK_STATUSES.has(item.status)) return fail("ERR_CORRUPTED_INPUT", "invalid check.status");
    if (!isExactInt(item.exitCode)) return fail("ERR_CORRUPTED_INPUT", "invalid check.exitCode");
    if (!isSafeRelPath(item.logRelPath)) return fail("ERR_CORRUPTED_INPUT", "invalid check.logRelPath");
    if (typeof item.reason !== "string") return fail("ERR_CORRUPTED_INPUT", "invalid check.reason");

    if (item.status === "PASS") tally.pass++;
    else if (item.status === "FAIL") tally.fail++;
    else if (item.status === "BLOCKED") tally.blocked++;
    else if (item.status === "NOT_RUN") tally.notRun++;
    else if (item.status === "N_A") tally.na++;

    if (item.required) {
      if (item.status === "FAIL") reqFail++;
      else if (item.status === "BLOCKED" || item.status === "NOT_RUN") reqIncomplete++;
      else if (item.status === "N_A") reqNa++;
    }
  }

  for (const k of ["pass", "fail", "blocked", "notRun", "na"]) {
    if (tally[k] !== obj.counts[k]) return fail("ERR_CORRUPTED_INPUT", `counts.${k} mismatch`);
  }
  if (reqNa > 0) return fail("ERR_CORRUPTED_INPUT", "required check cannot be N_A");
  if (reqFail > 0) {
    if (obj.codeVerdict !== "FAIL" || obj.exitCode === 0 || obj.releaseVerdict === "ADMITTED") {
      return fail("ERR_CORRUPTED_INPUT", "required FAIL must yield FAIL and non-zero exit");
    }
  } else if (reqIncomplete > 0) {
    if (obj.codeVerdict === "PASS" || obj.exitCode === 0 || obj.releaseVerdict === "ADMITTED") {
      return fail("ERR_CORRUPTED_INPUT", "required BLOCKED/NOT_RUN must not pass");
    }
  } else if (obj.codeVerdict !== "PASS" || obj.exitCode !== 0) {
    return fail("ERR_CORRUPTED_INPUT", "all required PASS must yield codeVerdict=PASS and exitCode=0");
  }
  if (obj.profile !== "release-check" && obj.releaseVerdict === "ADMITTED") {
    return fail("ERR_CORRUPTED_INPUT", "only release-check may admit release");
  }
  if (obj.releaseVerdict === "ADMITTED" && (obj.codeVerdict !== "PASS" || obj.exitCode !== 0)) {
    return fail("ERR_CORRUPTED_INPUT", "ADMITTED requires codeVerdict=PASS and exitCode=0");
  }
  return { valid: true, errorCode: "", detail: "" };
}

export function computeVerdicts(profile, checks) {
  const counts = { pass: 0, fail: 0, blocked: 0, notRun: 0, na: 0 };
  let reqFail = 0;
  let reqIncomplete = 0;

  for (const item of checks) {
    if (item.status === "PASS") counts.pass++;
    else if (item.status === "FAIL") counts.fail++;
    else if (item.status === "BLOCKED") counts.blocked++;
    else if (item.status === "NOT_RUN") counts.notRun++;
    else if (item.status === "N_A") counts.na++;

    if (item.required) {
      if (item.status === "FAIL") reqFail++;
      else if (item.status === "BLOCKED" || item.status === "NOT_RUN") reqIncomplete++;
    }
  }

  let codeVerdict = "PASS";
  let releaseVerdict = profile === "release-check" ? "ADMITTED" : "BLOCKED";
  let exitCode = 0;

  if (reqFail > 0) {
    codeVerdict = "FAIL";
    releaseVerdict = "FAIL";
    exitCode = 1;
  } else if (reqIncomplete > 0) {
    codeVerdict = "PENDING";
    releaseVerdict = "BLOCKED";
    exitCode = 1;
  }

  return { counts, codeVerdict, releaseVerdict, exitCode };
}

export function validateInputsManifest(manifest, expected = {}) {
  const errors = [];
  if (!isPlainObject(manifest)) return { ok: false, errors: ["inputs manifest must be a JSON object"] };
  if (manifest.schemaVersion !== 1) errors.push(`unsupported inputs schemaVersion=${manifest.schemaVersion}`);
  if (typeof manifest.sourceSha !== "string" || !HEX40_RE.test(manifest.sourceSha)) {
    errors.push("invalid or missing sourceSha (40-char lowercase hex required)");
  } else if (expected.sourceSha && manifest.sourceSha !== expected.sourceSha) {
    errors.push(`sourceSha mismatch: manifest=${manifest.sourceSha} repo=${expected.sourceSha}`);
  }
  if (typeof manifest.treeSha !== "string" || !HEX40_RE.test(manifest.treeSha)) {
    errors.push("invalid or missing treeSha (40-char lowercase hex required)");
  } else if (expected.treeSha && manifest.treeSha !== expected.treeSha) {
    errors.push(`treeSha mismatch: manifest=${manifest.treeSha} repo=${expected.treeSha}`);
  }
  if (!isPlainObject(manifest.artifacts)) {
    errors.push("missing artifacts object");
  } else if (isPlainObject(manifest.artifacts.apks)) {
    for (const [variantId, entry] of Object.entries(manifest.artifacts.apks)) {
      if (!isPlainObject(entry)) {
        errors.push(`artifacts.apks.${variantId} must be an object`);
        continue;
      }
      if (!isNonEmptyString(entry.path)) {
        errors.push(`artifacts.apks.${variantId}.path is required`);
      }
      if (!isNonEmptyString(entry.sha256) || !HEX64_RE.test(String(entry.sha256).toLowerCase())) {
        errors.push(`artifacts.apks.${variantId}.sha256 must be 64-char hex`);
      }
    }
  }
  return { ok: errors.length === 0, errors };
}

export function renderTodoMarkdown(report) {
  const lines = [
    `# Stage 5 Gate TODO (${report.profile})`,
    "",
    `- **Generated At**: \`${report.generatedAt}\``,
    `- **Source SHA**: \`${report.sourceSha}\``,
    `- **Tree SHA**: \`${report.treeSha}\``,
    `- **Code Verdict**: \`${report.codeVerdict}\``,
    `- **Release Verdict**: \`${report.releaseVerdict}\``,
    `- **Exit Code**: \`${report.exitCode}\``,
    `- **Counts**: PASS=${report.counts.pass}, FAIL=${report.counts.fail}, BLOCKED=${report.counts.blocked}, NOT_RUN=${report.counts.notRun}, N_A=${report.counts.na}`,
    "",
  ];

  const failed = report.checks.filter((c) => c.status === "FAIL");
  const blocked = report.checks.filter((c) => c.status === "BLOCKED");
  const notRun = report.checks.filter((c) => c.status === "NOT_RUN");

  if (failed.length === 0 && blocked.length === 0 && notRun.length === 0) {
    lines.push("## Status", "", "- All required checks in this profile passed.", "");
  }
  if (failed.length > 0) {
    lines.push("## Failed Checks (Must Fix)", "");
    for (const c of failed) {
      lines.push(`- [ ] \`${c.caseId}\` (exit=${c.exitCode}): ${c.reason || "failed"} — see \`${c.logRelPath}\``);
    }
    lines.push("");
  }
  if (blocked.length > 0) {
    lines.push("## Blocked Checks (External Inputs / Artifacts Needed)", "");
    for (const c of blocked) {
      lines.push(`- [ ] \`${c.caseId}\`: ${c.reason || "blocked"} — see \`${c.logRelPath}\``);
    }
    lines.push("");
  }
  if (notRun.length > 0) {
    lines.push("## Not Run Checks", "");
    for (const c of notRun) {
      lines.push(`- [ ] \`${c.caseId}\`: ${c.reason || "not run"} — see \`${c.logRelPath}\``);
    }
    lines.push("");
  }

  lines.push(
    "## Re-run Command",
    "",
    "```sh",
    `unset CODEX_HOME CODEX_SQLITE_HOME CCAPP_HOME CCAPP_TOOL_SNAPSHOT NODE_OPTIONS`,
    `node scripts/stage5-gate.mjs --profile ${report.profile} --out <out-dir>${report.inputsPath ? ` --inputs ${report.inputsPath}` : ""} --resume`,
    "```",
    ""
  );
  return lines.join("\n");
}

function isForbiddenTmpPath(p) {
  const norm = path.resolve(String(p || ""));
  return norm === "/data/local/tmp" || norm.startsWith("/data/local/tmp/");
}

function isWritableDir(dirPath) {
  try {
    const st = fs.statSync(dirPath);
    if (!st.isDirectory()) return false;
    fs.accessSync(dirPath, fs.constants.W_OK | fs.constants.X_OK);
    return true;
  } catch {
    return false;
  }
}

function tryAllocateSandboxInParent(parentDir) {
  if (!parentDir || isForbiddenTmpPath(parentDir)) return null;
  let realParent;
  try {
    if (!fs.existsSync(parentDir)) {
      const estTmp = path.join(path.resolve(parentDir), "s50000", "t");
      if (
        Buffer.byteLength(estTmp, "utf8") > MAX_SANDBOX_TMPDIR_BYTES ||
        Buffer.byteLength(path.join(estTmp, CHROMIUM_SOCKET_SUFFIX_SAMPLE), "utf8") >= MAX_UNIX_SUN_PATH_BYTES
      ) {
        return null;
      }
      fs.mkdirSync(parentDir, { recursive: true, mode: 0o700 });
    }
    if (!isWritableDir(parentDir)) return null;
    realParent = fs.realpathSync(parentDir);
  } catch {
    return null;
  }
  if (isForbiddenTmpPath(realParent)) return null;

  for (let attempt = 0; attempt < 16; attempt++) {
    const shortId = crypto.randomBytes(2).toString("hex");
    const candidateRoot = path.join(realParent, `s5${shortId}`);
    const candidateTmp = path.join(candidateRoot, "t");
    if (
      Buffer.byteLength(candidateTmp, "utf8") > MAX_SANDBOX_TMPDIR_BYTES ||
      Buffer.byteLength(path.join(candidateTmp, CHROMIUM_SOCKET_SUFFIX_SAMPLE), "utf8") >= MAX_UNIX_SUN_PATH_BYTES
    ) {
      return null;
    }
    try {
      fs.mkdirSync(candidateRoot, { mode: 0o700 });
      fs.mkdirSync(candidateTmp, { mode: 0o700 });
      return { root: candidateRoot, tmpDir: candidateTmp };
    } catch (e) {
      if (e?.code === "EEXIST") continue;
      return null;
    }
  }
  return null;
}

export function createSandbox(baseEnv = process.env, opts = {}) {
  const callerTmp = String(baseEnv.TMPDIR || "").trim();
  const prefixBase = String(baseEnv.PREFIX || process.env.PREFIX || PRIVATE_SHORT_TMP_FALLBACK_PREFIX).trim();
  const prefixTmp = prefixBase ? path.join(prefixBase, "tmp") : "";
  const fallbackOsTmp = opts.fallbackTmpDir !== undefined
    ? String(opts.fallbackTmpDir || "").trim()
    : os.tmpdir();

  let allocated = null;
  // 1. 优先使用调用方短且可写的私有 TMPDIR（绝不使用 /data/local/tmp，且保证子进程 TMPDIR <= MAX_SANDBOX_TMPDIR_BYTES）
  if (callerTmp && !isForbiddenTmpPath(callerTmp)) {
    allocated = tryAllocateSandboxInParent(callerTmp);
  }
  // 2. 否则回退到 $PREFIX/tmp/s5<short>/t
  if (!allocated && prefixTmp) {
    allocated = tryAllocateSandboxInParent(prefixTmp);
  }
  // 3. 若调用方 TMPDIR 与 PREFIX/tmp 均超长或不可写，安全回退到 os.tmpdir()（仍严禁 /data/local/tmp）
  if (!allocated && fallbackOsTmp) {
    allocated = tryAllocateSandboxInParent(fallbackOsTmp);
  }
  if (!allocated) {
    const err = new Error(
      `Failed to allocate short writable private TMPDIR (<= ${MAX_SANDBOX_TMPDIR_BYTES}B, Chromium SingletonSocket < ${MAX_UNIX_SUN_PATH_BYTES}B); ` +
      `caller TMPDIR=${callerTmp || "(unset)"}, prefixTmp=${prefixTmp || "(unset)"}, fallback=${fallbackOsTmp || "(unset)"}`
    );
    err.code = "ERR_SHORT_TMPDIR_UNAVAILABLE";
    throw err;
  }

  const root = allocated.root;
  const sandbox = {
    root,
    homeDir: path.join(root, "h"),
    ccappHomeDir: path.join(root, "c"),
    workspaceDir: path.join(root, "w"),
    xdgConfigDir: path.join(root, "xc"),
    xdgCacheDir: path.join(root, "xk"),
    xdgDataDir: path.join(root, "xd"),
    tmpDir: allocated.tmpDir,
    sentinelPath: path.join(root, "h", ".stage5-sentinel"),
    sentinelToken: `stage5-sentinel-${Date.now()}-${Math.random().toString(16).slice(2)}`,
  };
  for (const d of [
    sandbox.homeDir,
    sandbox.ccappHomeDir,
    sandbox.workspaceDir,
    sandbox.xdgConfigDir,
    sandbox.xdgCacheDir,
    sandbox.xdgDataDir,
  ]) {
    fs.mkdirSync(d, { recursive: true, mode: 0o700 });
  }
  fs.writeFileSync(sandbox.sentinelPath, sandbox.sentinelToken, "utf8");
  return sandbox;
}
