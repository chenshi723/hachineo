#!/usr/bin/env node
/**
 * scripts/stage5-gate.mjs —— Stage 5 统一可重复总门禁编排入口（默认严格只读）
 *
 * 模块分工：
 *   - scripts/stage5-gate-schema.mjs：契约校验、宿主隔离审计、短路径沙箱与待办渲染
 *   - scripts/stage5-gate-matrix.mjs：设备矩阵 RFC4180 CSV 解析与防串位变体覆盖校验
 *   - scripts/stage5-gate-checks.mjs：candidate-* / release-* 校验器与子进程调用封装
 *   - scripts/stage5-gate.mjs（本文件）：检查目录装配、--resume 缓存绑定、总编排与 CLI 入口
 *
 * 用法：
 *   node scripts/stage5-gate.mjs --profile <offline|candidate|release-check> --out <dir> \
 *     [--inputs <manifest.json>] [--only <id1,id2,...>] [--android-jar <path>] [--resume] [--list]
 */
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

import {
  VALID_PROFILES,
  auditHostEnvironment,
  buildIsolatedChildEnv,
  computeVerdicts,
  createSandbox,
  isExactInt,
  isPlainObject,
  renderTodoMarkdown,
  resolveAndroidJar,
  safeFileSha256,
  sha256String,
  validateGateResult,
  validateInputsManifest,
} from "./stage5-gate-schema.mjs";
import {
  DEVICE_MATRIX_HEADER,
  evaluateDeviceMatrixCsv,
  parseRfc4180Csv,
  rowMatchesVariant,
} from "./stage5-gate-matrix.mjs";
import {
  buildCandidateChecks,
  buildReleaseChecks,
  makeCmdCheck,
  runSubprocess,
} from "./stage5-gate-checks.mjs";

export {
  DEVICE_MATRIX_HEADER,
  auditHostEnvironment,
  buildIsolatedChildEnv,
  computeVerdicts,
  createSandbox,
  evaluateDeviceMatrixCsv,
  parseRfc4180Csv,
  renderTodoMarkdown,
  resolveAndroidJar,
  rowMatchesVariant,
  validateGateResult,
  validateInputsManifest,
};

const HERE = path.dirname(fileURLToPath(import.meta.url));
export const DEFAULT_REPO_ROOT = path.resolve(HERE, "..");

const STAGE5_GATE_MODULE_FILES = [
  "stage5-gate.mjs",
  "stage5-gate-schema.mjs",
  "stage5-gate-matrix.mjs",
  "stage5-gate-checks.mjs",
];

const TARGETED_REGRESSION_PATTERNS = [
  "install-codex",
  "codex-binary-seal",
  "codex-compact-usage",
  "codex-install-generation",
  "codex-update-freshness",
  "devkit-crosspkg",
  "devkit-relocation-env",
  "codex-crosspkg",
  "components-crosspkg",
  "codex-orchestration-bus",
  "droidhand-protocol-auth",
  "userconf",
  "codex-multi-custom",
  "stage5-contract-vectors",
  "harness-",
];

const CORE_SCRIPT_UNIT_TESTS = [
  "scripts/docs-link-check.test.mjs",
  "scripts/java-tests-registry.test.mjs",
  "scripts/native-host-lint.test.mjs",
  "scripts/gw-lint-rules.test.mjs",
  "scripts/version-order.test.mjs",
  "scripts/appconfig-parity.test.mjs",
  "scripts/release-manifest.test.mjs",
  "scripts/native-outputs.test.mjs",
  "scripts/stage5-gate.test.mjs",
];

function readRepoGitMeta(repoRoot, env) {
  const runGit = (args) => {
    const r = spawnSync("git", args, { cwd: repoRoot, encoding: "utf8", env });
    return r.status === 0 ? r.stdout.trim() : "";
  };
  const sourceSha = runGit(["rev-parse", "HEAD"]) || "0".repeat(40);
  const treeSha = runGit(["rev-parse", "HEAD^{tree}"]) || "0".repeat(40);
  const branch = runGit(["rev-parse", "--abbrev-ref", "HEAD"]) || "unknown";
  const dirtyOut = runGit(["status", "--porcelain"]);
  let dirtyDiffHash = "";
  if (dirtyOut.length > 0) {
    const diffOut = runGit(["diff", "HEAD"]);
    dirtyDiffHash = sha256String(`${dirtyOut}\n---\n${diffOut}`);
  }
  return { sourceSha, treeSha, branch, workingTreeDirty: dirtyOut.length > 0, dirtyDiffHash };
}

export function buildCheckCatalog(profile) {
  const ALL = ["offline", "candidate", "release-check"];
  const CAND_REL = ["candidate", "release-check"];
  const REL_ONLY = ["release-check"];

  const offlineChecks = [
    makeCmdCheck(
      { caseId: "gw-lint", group: "static", profiles: ALL },
      "node",
      ["--experimental-vm-modules", "scripts/gw-lint.mjs", "--json"],
      {
        postCheck(res) {
          let parsed = null;
          try {
            parsed = JSON.parse(res.stdout.trim());
          } catch {
            // Non-JSON output handled below as FAIL.
          }
          const errs = Array.isArray(parsed?.errors) ? parsed.errors.length : -1;
          const warns = Array.isArray(parsed?.warnings) ? parsed.warnings.length : -1;
          const ok = res.exitCode === 0 && parsed?.ok === true && errs === 0 && warns === 0;
          const reason = ok
            ? ""
            : `gw-lint failed (exit=${res.exitCode}, errors=${errs}, warnings=${warns})`;
          return {
            status: ok ? "PASS" : "FAIL",
            exitCode: ok ? 0 : (res.exitCode || 1),
            reason,
            log: `$ node --experimental-vm-modules scripts/gw-lint.mjs --json\n\n${res.output}`,
            durationMs: res.durationMs,
          };
        },
      }
    ),
    makeCmdCheck(
      { caseId: "native-lint", group: "static", profiles: ALL },
      "node",
      ["scripts/native-lint.mjs"]
    ),
    makeCmdCheck(
      { caseId: "native-host-lint", group: "static", profiles: ALL },
      "node",
      ["scripts/native-host-lint.mjs"]
    ),
    makeCmdCheck(
      { caseId: "i18n-scan", group: "static", profiles: ALL },
      "node",
      ["i18n/scan.mjs", "--all"]
    ),
    makeCmdCheck(
      { caseId: "docs-link-check", group: "static", profiles: ALL },
      "node",
      ["scripts/docs-link-check.mjs"]
    ),
    makeCmdCheck(
      { caseId: "scripts-unit-tests", group: "rules", profiles: ALL },
      "node",
      ["--test", ...CORE_SCRIPT_UNIT_TESTS]
    ),
    makeCmdCheck(
      { caseId: "stage5-contract-vectors-node", group: "contracts", profiles: ALL },
      "node",
      ["scripts/test.mjs", "stage5-contract-vectors"]
    ),
    {
      caseId: "targeted-regressions",
      group: "gateway",
      profiles: ALL,
      dependsOn: ["gw-lint"],
      scriptPaths: ["scripts/test.mjs"],
      run(ctx) {
        const testsDir = path.join(ctx.repoRoot, "gateway", "tests");
        const allTests = fs.existsSync(testsDir)
          ? fs.readdirSync(testsDir).filter((f) => f.endsWith(".test.mjs")).sort()
          : [];
        const unmatched = [];
        const matched = new Set();
        for (const pat of TARGETED_REGRESSION_PATTERNS) {
          const hits = allTests.filter((f) => f.includes(pat));
          if (hits.length === 0) unmatched.push(pat);
          for (const h of hits) matched.add(h);
        }
        if (unmatched.length > 0 || matched.size === 0) {
          return {
            status: "FAIL",
            exitCode: 1,
            reason: `Empty match for targeted regression patterns: ${unmatched.join(", ")}`,
            log: `Unmatched patterns: ${JSON.stringify(unmatched)}\nMatched files: ${JSON.stringify([...matched].sort())}\n`,
            durationMs: 0,
          };
        }
        const res = runSubprocess("node", ["scripts/test.mjs", ...TARGETED_REGRESSION_PATTERNS], {
          cwd: ctx.repoRoot,
          env: ctx.childEnv,
          timeoutMs: 300_000,
        });
        const matchedList = [...matched].sort();
        return {
          status: res.exitCode === 0 ? "PASS" : "FAIL",
          exitCode: res.exitCode,
          reason: res.exitCode === 0 ? "" : `targeted regressions failed (exit=${res.exitCode})`,
          log: `Matched ${matchedList.length} test files:\n${matchedList.map((f) => `  - ${f}`).join("\n")}\n\n${res.output}`,
          durationMs: res.durationMs,
        };
      },
    },
    makeCmdCheck(
      { caseId: "gateway-full-tests", group: "gateway", profiles: ALL, dependsOn: ["targeted-regressions"] },
      "node",
      ["scripts/test.mjs"],
      { timeoutMs: 600_000 }
    ),
    makeCmdCheck(
      { caseId: "native-tools-browser", group: "gateway", profiles: ALL },
      "node",
      ["scripts/test-native-tools-browser.mjs"],
      { timeoutMs: 180_000 }
    ),
    makeCmdCheck(
      { caseId: "java-tests", group: "android", profiles: ALL },
      "sh",
      ["scripts/java-tests.sh"],
      { requiresAndroidJar: true, timeoutMs: 420_000 }
    ),
    makeCmdCheck(
      { caseId: "pbt-strict", group: "pbt", profiles: ALL },
      "sh",
      ["verify/pbt/run.sh", "--strict"],
      { requiresAndroidJar: true, timeoutMs: 420_000 }
    ),
    makeCmdCheck(
      { caseId: "droidhand-lint", group: "droidhand", profiles: ALL },
      "python3",
      ["-B", "tools/droidhand/toolchain/droidhand-lint.py", "--check"]
    ),
    makeCmdCheck(
      { caseId: "droidhand-protocol-sync", group: "droidhand", profiles: ALL },
      "python3",
      ["-B", "tools/droidhand/toolchain/protocol_v3_sync.py", "--check"]
    ),
    makeCmdCheck(
      { caseId: "droidhand-unittest", group: "droidhand", profiles: ALL },
      "python3",
      ["-B", "-m", "unittest", "discover", "-s", "tools/droidhand/tests", "-v"],
      { requiresAndroidJar: true, timeoutMs: 300_000 }
    ),
    makeCmdCheck(
      { caseId: "droidhand-mirror-test", group: "droidhand", profiles: ALL },
      "node",
      ["--test", "scripts/droidhand-mirror.test.mjs"]
    ),
    makeCmdCheck(
      { caseId: "droidhand-mirror-check", group: "droidhand", profiles: ALL },
      "node",
      (ctx) => {
        const mirrorRepo = ctx.inputs?.droidhandMirrorRepo;
        return mirrorRepo
          ? ["scripts/droidhand-mirror.mjs", "--check", "--mirror-repo", String(mirrorRepo)]
          : ["scripts/droidhand-mirror.mjs", "--check"];
      }
    ),
    makeCmdCheck(
      { caseId: "release-gate-prebuild", group: "release", profiles: ALL },
      "node",
      ["scripts/release-gate.mjs", "--prebuild"],
      { timeoutMs: 300_000 }
    ),
  ];

  const catalog = [
    ...offlineChecks,
    ...buildCandidateChecks(CAND_REL),
    ...buildReleaseChecks(REL_ONLY),
  ];

  return catalog.map((c) => ({
    ...c,
    required: c.profiles.includes(profile),
  }));
}

function computeResumeBindings(ctx, catalog) {
  const gateScriptSha256 = sha256String(
    STAGE5_GATE_MODULE_FILES.map((name) => `${name}:${safeFileSha256(path.join(HERE, name))}`).join("\n")
  );
  const artJsonPath =
    ctx.inputs?.artifacts?.manifestPath ||
    ctx.inputs?.evidence?.artifactsJsonPath ||
    ctx.inputs?.artifactsPath ||
    (ctx.inputsPath && fs.existsSync(path.join(path.dirname(ctx.inputsPath), "artifacts.json"))
      ? path.join(path.dirname(ctx.inputsPath), "artifacts.json")
      : "");
  const apkFileDigests = {};
  if (isPlainObject(ctx.inputs?.artifacts?.apks)) {
    for (const variantId of Object.keys(ctx.inputs.artifacts.apks).sort()) {
      const p = ctx.inputs.artifacts.apks[variantId]?.path;
      apkFileDigests[variantId] = p ? safeFileSha256(String(p)) : "";
    }
  }
  const shared = {
    gateScriptSha256,
    sourceSha: ctx.repoMeta.sourceSha,
    treeSha: ctx.repoMeta.treeSha,
    dirtyDiffHash: ctx.repoMeta.dirtyDiffHash || "",
    profile: ctx.profile,
    inputsSha256: ctx.inputsSha256 || "",
    artifactsJsonSha256: safeFileSha256(artJsonPath),
    deviceMatrixSha256: safeFileSha256(ctx.inputs?.evidence?.deviceMatrixPath),
    codexProtocolSha256: safeFileSha256(ctx.inputs?.evidence?.codexProtocol?.reportPath),
    releaseManifestSha256: safeFileSha256(ctx.inputs?.artifacts?.releaseManifestPath),
    sha256SumsSha256: safeFileSha256(ctx.inputs?.artifacts?.sha256SumsPath),
    stagingReadbackSha256: safeFileSha256(ctx.inputs?.evidence?.stagingReadbackPath),
    apkFileDigests,
    androidJarPath: ctx.androidJar || "",
    androidJarSha256: ctx.androidJar ? safeFileSha256(ctx.androidJar) : "",
  };
  const checkKeys = new Map();
  for (const check of catalog) {
    const scriptDigests = {};
    const paths = Array.isArray(check.scriptPaths) ? [...check.scriptPaths].sort() : [];
    for (const sp of paths) {
      const abs = path.isAbsolute(sp) ? sp : path.join(ctx.repoRoot, sp);
      scriptDigests[sp] = safeFileSha256(abs);
    }
    checkKeys.set(
      check.caseId,
      sha256String(JSON.stringify({ ...shared, caseId: check.caseId, scriptDigests }))
    );
  }
  return { shared, checkKeys };
}

export function runStage5Gate(options) {
  const {
    profile = "offline",
    outDir,
    inputsPath = "",
    only = null,
    resume = false,
    androidJar = "",
    repoRoot = DEFAULT_REPO_ROOT,
    env = process.env,
    catalogOverride = null,
    repoMetaOverride = null,
  } = options || {};

  if (!VALID_PROFILES.has(profile)) {
    throw new Error(`Invalid --profile "${profile}". Expected one of: offline, candidate, release-check`);
  }
  if (!outDir) {
    throw new Error("Missing required --out <dir>");
  }

  // 1. Fail-closed host environment isolation audit
  const envAudit = auditHostEnvironment(env);
  if (!envAudit.clean) {
    const err = new Error(
      `Host environment is not isolated; refusing to run. Offending vars: ${envAudit.offending.join(", ")}. Run: ${envAudit.remediation}`
    );
    err.code = "ERR_ENV_NOT_ISOLATED";
    err.offending = envAudit.offending;
    err.remediation = envAudit.remediation;
    throw err;
  }

  const resolvedOut = path.resolve(outDir);
  const logsDir = path.join(resolvedOut, "logs");
  fs.mkdirSync(logsDir, { recursive: true });

  // 2. Load optional/required inputs manifest
  let inputs = null;
  let inputsSha256 = "";
  let inputsLoadError = "";
  if (inputsPath) {
    const absInputs = path.resolve(inputsPath);
    if (!fs.existsSync(absInputs)) {
      inputsLoadError = `inputs file not found: ${absInputs}`;
    } else {
      try {
        const raw = fs.readFileSync(absInputs, "utf8");
        inputsSha256 = sha256String(raw);
        inputs = JSON.parse(raw);
      } catch (e) {
        inputsLoadError = `invalid JSON in ${absInputs}: ${e.message}`;
      }
    }
  }

  // In offline mode, an explicitly supplied broken --inputs file must still fail closed.
  if (profile === "offline" && inputsPath && inputsLoadError) {
    const err = new Error(inputsLoadError);
    err.code = "ERR_INVALID_INPUTS";
    throw err;
  }

  // 3. Create isolated execution sandbox + sentinel
  const sandbox = createSandbox(env);
  const resolvedAndroidJar = resolveAndroidJar(androidJar, env);
  const childEnv = buildIsolatedChildEnv(env, sandbox, resolvedAndroidJar);
  const repoMeta = repoMetaOverride || readRepoGitMeta(repoRoot, childEnv);

  const catalog = catalogOverride
    ? catalogOverride.map((c) => ({ ...c, required: c.profiles.includes(profile) }))
    : buildCheckCatalog(profile);

  const onlySet = Array.isArray(only) && only.length > 0 ? new Set(only) : null;
  if (onlySet) {
    const knownIds = new Set(catalog.map((c) => c.caseId));
    const unknown = [...onlySet].filter((id) => !knownIds.has(id));
    if (unknown.length > 0) {
      fs.rmSync(sandbox.root, { recursive: true, force: true });
      const err = new Error(`Unknown --only check id(s): ${unknown.join(", ")}`);
      err.code = "ERR_UNKNOWN_CHECK";
      throw err;
    }
  }

  const ctx = {
    profile,
    repoRoot,
    repoMeta,
    inputsPath: inputsPath ? path.resolve(inputsPath) : "",
    inputs,
    inputsSha256,
    inputsLoadError,
    androidJar: resolvedAndroidJar,
    childEnv,
    sandbox,
  };

  const resumeBindings = computeResumeBindings(ctx, catalog);

  // 4. Optional --resume cache reuse (bound to HEAD, tree, dirty diff, profile, inputs/artifacts/matrix/scripts SHA-256, and android.jar)
  const prevReportPath = path.join(resolvedOut, "gate-results.json");
  const reusablePass = new Map();
  if (resume && fs.existsSync(prevReportPath) && !repoMeta.workingTreeDirty) {
    try {
      const prev = JSON.parse(fs.readFileSync(prevReportPath, "utf8"));
      if (
        prev.schemaVersion === 1 &&
        prev.profile === profile &&
        prev.sourceSha === repoMeta.sourceSha &&
        prev.treeSha === repoMeta.treeSha &&
        (prev.dirtyDiffHash || "") === (repoMeta.dirtyDiffHash || "") &&
        (prev.inputsSha256 || "") === inputsSha256 &&
        prev.workingTreeDirty === false &&
        Array.isArray(prev.checks)
      ) {
        for (const item of prev.checks) {
          const expectedKey = resumeBindings.checkKeys.get(item.caseId);
          if (item.status === "PASS" && expectedKey && item.cacheKey === expectedKey) {
            reusablePass.set(item.caseId, item);
          }
        }
      }
    } catch {
      // Corrupt previous report -> ignore cache and rerun everything.
    }
  }

  const results = [];
  const statusById = new Map();
  const reusedById = new Set();

  try {
    for (const check of catalog) {
      const logRelPath = `logs/${check.caseId}.log`;
      const logAbsPath = path.join(resolvedOut, logRelPath);
      const cacheKey = resumeBindings.checkKeys.get(check.caseId) || "";

      if (!check.required) {
        const reason = `Not applicable in ${profile} profile`;
        fs.writeFileSync(logAbsPath, `N_A: ${reason}\n`, "utf8");
        const entry = {
          caseId: check.caseId,
          required: false,
          status: "N_A",
          exitCode: -1,
          logRelPath,
          reason,
          durationMs: 0,
          reused: false,
          cacheKey,
        };
        results.push(entry);
        statusById.set(check.caseId, "N_A");
        continue;
      }

      if (onlySet && !onlySet.has(check.caseId)) {
        const reason = "Skipped by --only filter (partial run)";
        fs.writeFileSync(logAbsPath, `NOT_RUN: ${reason}\n`, "utf8");
        const entry = {
          caseId: check.caseId,
          required: true,
          status: "NOT_RUN",
          exitCode: -1,
          logRelPath,
          reason,
          durationMs: 0,
          reused: false,
          cacheKey,
        };
        results.push(entry);
        statusById.set(check.caseId, "NOT_RUN");
        continue;
      }

      // Check whether any dependency was freshly rerun or did not PASS -> invalidate downstream reuse
      const deps = Array.isArray(check.dependsOn) ? check.dependsOn : [];
      const depNotReusedOrNotPass = deps.some((d) => statusById.get(d) !== "PASS" || !reusedById.has(d));

      if (reusablePass.has(check.caseId) && !depNotReusedOrNotPass) {
        const cached = reusablePass.get(check.caseId);
        if (!fs.existsSync(logAbsPath)) {
          fs.writeFileSync(logAbsPath, "PASS (reused from identical --resume run)\n", "utf8");
        }
        const entry = {
          caseId: check.caseId,
          required: true,
          status: "PASS",
          exitCode: 0,
          logRelPath,
          reason: "",
          durationMs: Number(cached.durationMs || 0),
          reused: true,
          cacheKey,
        };
        results.push(entry);
        statusById.set(check.caseId, "PASS");
        reusedById.add(check.caseId);
        continue;
      }

      const out = check.run(ctx);
      fs.writeFileSync(logAbsPath, String(out.log || ""), "utf8");
      const entry = {
        caseId: check.caseId,
        required: true,
        status: out.status,
        exitCode: isExactInt(out.exitCode) ? out.exitCode : -1,
        logRelPath,
        reason: String(out.reason || ""),
        durationMs: Number(out.durationMs || 0),
        reused: false,
        cacheKey,
      };
      results.push(entry);
      statusById.set(check.caseId, out.status);
    }

    // Verify sandbox sentinel remained intact
    const sentinelOk =
      fs.existsSync(sandbox.sentinelPath) &&
      fs.readFileSync(sandbox.sentinelPath, "utf8") === sandbox.sentinelToken;
    if (!sentinelOk) {
      const logRelPath = "logs/sandbox-sentinel.log";
      fs.writeFileSync(path.join(resolvedOut, logRelPath), "FAIL: sandbox sentinel was deleted or modified!\n", "utf8");
      results.push({
        caseId: "sandbox-sentinel",
        required: true,
        status: "FAIL",
        exitCode: 1,
        logRelPath,
        reason: "Isolated sandbox sentinel file was deleted or modified during gate run",
        durationMs: 0,
        reused: false,
      });
    }
  } finally {
    fs.rmSync(sandbox.root, { recursive: true, force: true });
  }

  const verdicts = computeVerdicts(profile, results);
  const report = {
    schemaVersion: 1,
    profile,
    sourceSha: repoMeta.sourceSha,
    treeSha: repoMeta.treeSha,
    branch: repoMeta.branch,
    workingTreeDirty: repoMeta.workingTreeDirty,
    dirtyDiffHash: repoMeta.dirtyDiffHash || "",
    inputsPath: inputsPath ? path.resolve(inputsPath) : "",
    inputsSha256,
    resumeContext: resumeBindings.shared,
    partialRun: Boolean(onlySet),
    generatedAt: new Date().toISOString().replace(/\.\d{3}Z$/, "Z"),
    codeVerdict: verdicts.codeVerdict,
    releaseVerdict: verdicts.releaseVerdict,
    exitCode: verdicts.exitCode,
    counts: verdicts.counts,
    checks: results,
  };

  const selfCheck = validateGateResult(report);
  if (!selfCheck.valid) {
    throw new Error(`Internal gate-result contract violation: ${selfCheck.errorCode} (${selfCheck.detail})`);
  }

  fs.writeFileSync(path.join(resolvedOut, "gate-results.json"), JSON.stringify(report, null, 2) + "\n", "utf8");
  fs.writeFileSync(path.join(resolvedOut, "todo.md"), renderTodoMarkdown(report), "utf8");
  return report;
}

export function parseCliArgs(argv) {
  const opts = {
    profile: "offline",
    outDir: "",
    inputsPath: "",
    only: null,
    androidJar: "",
    resume: false,
    list: false,
    help: false,
  };
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === "--help" || arg === "-h") {
      opts.help = true;
    } else if (arg === "--list") {
      opts.list = true;
    } else if (arg === "--resume") {
      opts.resume = true;
    } else if (arg === "--profile") {
      opts.profile = argv[++i] || "";
    } else if (arg.startsWith("--profile=")) {
      opts.profile = arg.slice("--profile=".length);
    } else if (arg === "--out") {
      opts.outDir = argv[++i] || "";
    } else if (arg.startsWith("--out=")) {
      opts.outDir = arg.slice("--out=".length);
    } else if (arg === "--inputs") {
      opts.inputsPath = argv[++i] || "";
    } else if (arg.startsWith("--inputs=")) {
      opts.inputsPath = arg.slice("--inputs=".length);
    } else if (arg === "--only") {
      const raw = argv[++i] || "";
      opts.only = raw.split(",").map((s) => s.trim()).filter(Boolean);
    } else if (arg.startsWith("--only=")) {
      const raw = arg.slice("--only=".length);
      opts.only = raw.split(",").map((s) => s.trim()).filter(Boolean);
    } else if (arg === "--android-jar") {
      opts.androidJar = argv[++i] || "";
    } else if (arg.startsWith("--android-jar=")) {
      opts.androidJar = arg.slice("--android-jar=".length);
    } else {
      throw new Error(`Unknown CLI argument: ${arg}`);
    }
  }
  return opts;
}

function printUsage() {
  console.log(
    [
      "Usage: node scripts/stage5-gate.mjs --profile <offline|candidate|release-check> --out <dir> [options]",
      "",
      "Options:",
      "  --profile <name>     Gate profile: offline (default) | candidate | release-check",
      "  --out <dir>          Output directory for gate-results.json, todo.md, and logs/",
      "  --inputs <file>      Inputs manifest JSON (required for candidate & release-check)",
      "  --only <a,b,...>     Run only listed caseIds (unselected required checks recorded NOT_RUN)",
      "  --android-jar <path> Explicit read-only android.jar path (never sets ALLOW_NO_ANDROID_JAR=1)",
      "  --resume             Reuse PASS results from identical SHA/tree/profile/inputs clean run",
      "  --list               List checks in selected profile and exit",
      "  -h, --help           Show this help message",
    ].join("\n")
  );
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isMain) {
  try {
    const opts = parseCliArgs(process.argv.slice(2));
    if (opts.help) {
      printUsage();
      process.exit(0);
    }
    if (!VALID_PROFILES.has(opts.profile)) {
      console.error(`ERROR: invalid --profile "${opts.profile}"`);
      process.exit(2);
    }
    if (opts.list) {
      const catalog = buildCheckCatalog(opts.profile);
      for (const c of catalog) {
        console.log(`${c.required ? "[REQ]" : "[N_A]"} ${c.caseId} (${c.group})`);
      }
      process.exit(0);
    }
    if (!opts.outDir) {
      console.error("ERROR: --out <dir> is required");
      printUsage();
      process.exit(2);
    }
    const report = runStage5Gate(opts);
    console.log(
      `Stage 5 Gate [${report.profile}] codeVerdict=${report.codeVerdict} releaseVerdict=${report.releaseVerdict} ` +
        `(PASS=${report.counts.pass} FAIL=${report.counts.fail} BLOCKED=${report.counts.blocked} NOT_RUN=${report.counts.notRun} N_A=${report.counts.na})`
    );
    console.log(`Report: ${path.join(path.resolve(opts.outDir), "gate-results.json")}`);
    console.log(`TODO:   ${path.join(path.resolve(opts.outDir), "todo.md")}`);
    process.exit(report.exitCode);
  } catch (err) {
    console.error(`ERROR [${err.code || "ERR_STAGE5_GATE"}]: ${err.message}`);
    process.exit(err.code === "ERR_ENV_NOT_ISOLATED" || err.code === "ERR_UNKNOWN_CHECK" ? 2 : 1);
  }
}
