import crypto from "node:crypto";
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

import {
  DEFAULT_REPO_ROOT,
  DEVICE_MATRIX_HEADER,
  auditHostEnvironment,
  buildCheckCatalog,
  buildIsolatedChildEnv,
  createSandbox,
  evaluateDeviceMatrixCsv,
  parseCliArgs,
  parseRfc4180Csv,
  rowMatchesVariant,
  runStage5Gate,
  validateGateResult,
} from "./stage5-gate.mjs";
import {
  CHROMIUM_SOCKET_SUFFIX_SAMPLE,
  MAX_SANDBOX_TMPDIR_BYTES,
  MAX_UNIX_SUN_PATH_BYTES,
} from "./stage5-gate-schema.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GATE_SCRIPT = path.join(HERE, "stage5-gate.mjs");
const GATE_FIXTURE_PATH = path.join(
  DEFAULT_REPO_ROOT,
  "gateway",
  "tests",
  "fixtures",
  "stage5-contracts",
  "gate-result.json"
);

const FAKE_SHA = "2a0ea0953235bcc62a29d87d200c2f7036ff1750";
const FAKE_TREE = "8f34a27cdb918312f6c83a8c007ccdc5b1752de5";

function makeCleanEnv(extra = {}) {
  const base = {
    PATH: process.env.PATH || "/usr/bin:/bin",
    TMPDIR: process.env.TMPDIR || os.tmpdir(),
    LANG: "C.UTF-8",
    TZ: "UTC",
  };
  for (const k of [
    "PREFIX",
    "LD_PRELOAD",
    "TERMUX_EXEC__SYSTEM_LINKER_EXEC__MODE",
    "TERMUX_APP__DATA_DIR",
    "TERMUX_APP__LEGACY_DATA_DIR",
    "ANDROID__BUILD_VERSION_SDK",
    "JAVA_HOME",
    "ANDROID_ROOT",
    "ANDROID_DATA",
  ]) {
    if (process.env[k]) base[k] = process.env[k];
  }
  if (process.env.CCAPP_EXEC === "loader") {
    for (const k of ["CCAPP_EXEC", "CCAPP_LD", "CCAPP_BIONIC_PRELOAD", "CCAPP_GLIBC_LIB", "CCAPP_GLIBC_PRELOAD"]) {
      if (process.env[k]) base[k] = process.env[k];
    }
  }
  return { ...base, ...extra };
}

function makeTempDir(prefix = "s5gt.") {
  const base = process.env.TMPDIR || os.tmpdir();
  fs.mkdirSync(base, { recursive: true });
  return fs.realpathSync(fs.mkdtempSync(path.join(base, prefix)));
}

test("stage5-gate: auditHostEnvironment rejects dirty host vars and allows read-only Android loader whitelist", () => {
  const dirty = auditHostEnvironment({
    PATH: "/usr/bin",
    CODEX_HOME: "/data/real/.codex",
    CODEX_SQLITE_HOME: "/data/real/.codex-db",
    CCAPP_HOME: "/data/real/.ccapp",
    CCAPP_TOOL_SNAPSHOT: "/data/real/snap.json",
    NODE_OPTIONS: "--max-old-space-size=4096",
    OPENAI_API_KEY: "sk-test",
    CCAPP_USER_DATA: "/data/real/user",
  });
  assert.equal(dirty.clean, false);
  for (const k of [
    "CODEX_HOME",
    "CODEX_SQLITE_HOME",
    "CCAPP_HOME",
    "CCAPP_TOOL_SNAPSHOT",
    "NODE_OPTIONS",
    "OPENAI_API_KEY",
    "CCAPP_USER_DATA",
  ]) {
    assert.ok(dirty.offending.includes(k), `expected ${k} to be flagged`);
  }
  assert.ok(dirty.remediation.startsWith("unset "));

  const cleanLoader = auditHostEnvironment({
    PATH: "/data/usr/bin:/system/bin",
    CCAPP_EXEC: "loader",
    CCAPP_LD: "/data/lib/ld.so",
    CCAPP_BIONIC_PRELOAD: "/data/lib/preload.so",
    CCAPP_TEST: "1",
  });
  assert.equal(cleanLoader.clean, true);
  assert.deepEqual(cleanLoader.offending, []);
});

test("stage5-gate: validateGateResult matches all 6 vectors in gate-result.json contract fixture", () => {
  const doc = JSON.parse(fs.readFileSync(GATE_FIXTURE_PATH, "utf8"));
  assert.equal(doc.contractId, "gate-result");
  for (const v of doc.vectors) {
    const res = validateGateResult(v.input);
    assert.equal(res.valid, v.expectedValid, `vector ${v.id}: ${JSON.stringify(res)}`);
    assert.equal(res.errorCode, v.expectedErrorCode, `vector ${v.id}: ${JSON.stringify(res)}`);
  }
});

test("stage5-gate: runStage5Gate refuses unclean host env before executing any check", () => {
  const outDir = makeTempDir();
  let executed = false;
  try {
    assert.throws(
      () =>
        runStage5Gate({
          profile: "offline",
          outDir,
          env: makeCleanEnv({ CODEX_HOME: "/tmp/real-codex" }),
          repoMetaOverride: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE, branch: "feat/test", workingTreeDirty: false },
          catalogOverride: [
            {
              caseId: "mock-check",
              group: "static",
              profiles: ["offline"],
              run() {
                executed = true;
                return { status: "PASS", exitCode: 0, reason: "", log: "ok\n", durationMs: 1 };
              },
            },
          ],
        }),
      (err) => err.code === "ERR_ENV_NOT_ISOLATED" && err.offending.includes("CODEX_HOME")
    );
    assert.equal(executed, false, "no check may run when host env is dirty");
  } finally {
    fs.rmSync(outDir, { recursive: true, force: true });
  }
});

test("stage5-gate: failing check -> non-zero FAIL; fixed check -> offline PASS with releaseVerdict=BLOCKED", () => {
  const outDir = makeTempDir();
  try {
    let shouldFail = true;
    const makeCatalog = () => [
      {
        caseId: "alpha-lint",
        group: "static",
        profiles: ["offline", "candidate", "release-check"],
        run() {
          return shouldFail
            ? { status: "FAIL", exitCode: 1, reason: "injected bad vector", log: "FAIL bad vector\n", durationMs: 5 }
            : { status: "PASS", exitCode: 0, reason: "", log: "PASS\n", durationMs: 4 };
        },
      },
      {
        caseId: "release-only-check",
        group: "release",
        profiles: ["release-check"],
        run() {
          return { status: "PASS", exitCode: 0, reason: "", log: "PASS\n", durationMs: 2 };
        },
      },
    ];

    // 1) Known-bad failure must return non-zero & codeVerdict=FAIL
    const failReport = runStage5Gate({
      profile: "offline",
      outDir,
      env: makeCleanEnv(),
      repoMetaOverride: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE, branch: "feat/test", workingTreeDirty: false },
      catalogOverride: makeCatalog(),
    });
    assert.equal(failReport.exitCode, 1);
    assert.equal(failReport.codeVerdict, "FAIL");
    assert.equal(failReport.releaseVerdict, "FAIL");
    assert.equal(validateGateResult(failReport).valid, true);
    const todoFail = fs.readFileSync(path.join(outDir, "todo.md"), "utf8");
    assert.ok(todoFail.includes("alpha-lint") && todoFail.includes("injected bad vector"));

    // 2) After fix, offline passes codeVerdict=PASS, exitCode=0, while releaseVerdict stays BLOCKED
    shouldFail = false;
    const passReport = runStage5Gate({
      profile: "offline",
      outDir,
      env: makeCleanEnv(),
      repoMetaOverride: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE, branch: "feat/test", workingTreeDirty: false },
      catalogOverride: makeCatalog(),
    });
    assert.equal(passReport.exitCode, 0);
    assert.equal(passReport.codeVerdict, "PASS");
    assert.equal(passReport.releaseVerdict, "BLOCKED");
    assert.equal(passReport.counts.pass, 1);
    assert.equal(passReport.counts.na, 1);
    assert.equal(validateGateResult(passReport).valid, true);

    // 3) Same catalog under release-check with all required passing yields releaseVerdict=ADMITTED
    const relReport = runStage5Gate({
      profile: "release-check",
      outDir,
      env: makeCleanEnv(),
      repoMetaOverride: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE, branch: "feat/test", workingTreeDirty: false },
      catalogOverride: makeCatalog(),
    });
    assert.equal(relReport.exitCode, 0);
    assert.equal(relReport.codeVerdict, "PASS");
    assert.equal(relReport.releaseVerdict, "ADMITTED");
    assert.equal(validateGateResult(relReport).valid, true);
  } finally {
    fs.rmSync(outDir, { recursive: true, force: true });
  }
});

test("stage5-gate: candidate & release-check fail-closed when --inputs or required artifacts are missing/bad", () => {
  const tmp = makeTempDir();
  try {
    // Only evaluate candidate/release catalog entries directly (without running full offline repo suites)
    const candChecks = buildCheckCatalog("candidate").filter((c) => c.group === "candidate");
    const outMissing = path.join(tmp, "missing-inputs");
    const rMissing = runStage5Gate({
      profile: "candidate",
      outDir: outMissing,
      env: makeCleanEnv(),
      repoMetaOverride: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE, branch: "feat/test", workingTreeDirty: false },
      catalogOverride: candChecks,
    });
    assert.equal(rMissing.exitCode, 1);
    assert.equal(rMissing.codeVerdict, "PENDING");
    assert.equal(rMissing.releaseVerdict, "BLOCKED");
    assert.ok(rMissing.counts.blocked >= 1);
    assert.equal(validateGateResult(rMissing).valid, true);

    // Bad manifest with mismatched sourceSha -> FAIL
    const badManifest = path.join(tmp, "bad-inputs.json");
    fs.writeFileSync(
      badManifest,
      JSON.stringify({
        schemaVersion: 1,
        sourceSha: "1111111111111111111111111111111111111111",
        treeSha: FAKE_TREE,
        artifacts: {},
      }),
      "utf8"
    );
    const outBad = path.join(tmp, "bad-inputs");
    const rBad = runStage5Gate({
      profile: "candidate",
      outDir: outBad,
      inputsPath: badManifest,
      env: makeCleanEnv(),
      repoMetaOverride: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE, branch: "feat/test", workingTreeDirty: false },
      catalogOverride: candChecks,
    });
    assert.equal(rBad.exitCode, 1);
    assert.equal(rBad.codeVerdict, "FAIL");
    assert.equal(validateGateResult(rBad).valid, true);

    // release-check with testingSignatureOnly=true -> FAIL (never ADMITTED)
    const relChecks = buildCheckCatalog("release-check").filter((c) => c.caseId === "release-signoff");
    const testSigManifest = path.join(tmp, "test-sig.json");
    fs.writeFileSync(
      testSigManifest,
      JSON.stringify({
        schemaVersion: 1,
        sourceSha: FAKE_SHA,
        treeSha: FAKE_TREE,
        artifacts: {},
        signoff: { approved: true, releaseOwner: "qa", testingSignatureOnly: true },
      }),
      "utf8"
    );
    const outRel = path.join(tmp, "rel-testsig");
    const rRel = runStage5Gate({
      profile: "release-check",
      outDir: outRel,
      inputsPath: testSigManifest,
      env: makeCleanEnv(),
      repoMetaOverride: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE, branch: "feat/test", workingTreeDirty: false },
      catalogOverride: relChecks,
    });
    assert.equal(rRel.exitCode, 1);
    assert.equal(rRel.codeVerdict, "FAIL");
    assert.equal(rRel.releaseVerdict, "FAIL");
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("stage5-gate: --resume reuses matching PASS, reruns FAIL + downstream, and invalidates on treeSha change", () => {
  const outDir = makeTempDir();
  try {
    const calls = { a: 0, b: 0, c: 0 };
    let bFails = true;
    const makeCatalog = () => [
      {
        caseId: "step-a",
        group: "static",
        profiles: ["offline"],
        run() {
          calls.a++;
          return { status: "PASS", exitCode: 0, reason: "", log: "a ok\n", durationMs: 3 };
        },
      },
      {
        caseId: "step-b",
        group: "static",
        profiles: ["offline"],
        dependsOn: ["step-a"],
        run() {
          calls.b++;
          return bFails
            ? { status: "FAIL", exitCode: 1, reason: "b boom", log: "b fail\n", durationMs: 3 }
            : { status: "PASS", exitCode: 0, reason: "", log: "b ok\n", durationMs: 3 };
        },
      },
      {
        caseId: "step-c",
        group: "static",
        profiles: ["offline"],
        dependsOn: ["step-b"],
        run() {
          calls.c++;
          return { status: "PASS", exitCode: 0, reason: "", log: "c ok\n", durationMs: 3 };
        },
      },
    ];

    // Run 1: a=PASS, b=FAIL, c=PASS -> overall FAIL
    const r1 = runStage5Gate({
      profile: "offline",
      outDir,
      env: makeCleanEnv(),
      repoMetaOverride: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE, branch: "feat/test", workingTreeDirty: false },
      catalogOverride: makeCatalog(),
    });
    assert.equal(r1.exitCode, 1);
    assert.deepEqual(calls, { a: 1, b: 1, c: 1 });

    // Run 2 (--resume): a reused (still 1), b reruns and passes (2), c depends on b so reruns (2)
    bFails = false;
    const r2 = runStage5Gate({
      profile: "offline",
      outDir,
      resume: true,
      env: makeCleanEnv(),
      repoMetaOverride: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE, branch: "feat/test", workingTreeDirty: false },
      catalogOverride: makeCatalog(),
    });
    assert.equal(r2.exitCode, 0);
    assert.deepEqual(calls, { a: 1, b: 2, c: 2 });
    assert.equal(r2.checks.find((x) => x.caseId === "step-a").reused, true);
    assert.equal(r2.checks.find((x) => x.caseId === "step-b").reused, false);
    assert.equal(r2.checks.find((x) => x.caseId === "step-c").reused, false);

    // Run 3 (--resume with changed treeSha): cache invalidated, all 3 rerun
    const r3 = runStage5Gate({
      profile: "offline",
      outDir,
      resume: true,
      env: makeCleanEnv(),
      repoMetaOverride: {
        sourceSha: FAKE_SHA,
        treeSha: "ffffffffffffffffffffffffffffffffffffffff",
        branch: "feat/test",
        workingTreeDirty: false,
      },
      catalogOverride: makeCatalog(),
    });
    assert.equal(r3.exitCode, 0);
    assert.deepEqual(calls, { a: 2, b: 3, c: 3 });
  } finally {
    fs.rmSync(outDir, { recursive: true, force: true });
  }
});

test("stage5-gate: isolated child env never inherits host secrets or ALLOW_NO_ANDROID_JAR", () => {
  const sandbox = {
    homeDir: "/tmp/s/h",
    ccappHomeDir: "/tmp/s/c",
    workspaceDir: "/tmp/s/w",
    xdgConfigDir: "/tmp/s/xc",
    xdgCacheDir: "/tmp/s/xk",
    xdgDataDir: "/tmp/s/xd",
    tmpDir: "/tmp/s/t",
  };
  const child = buildIsolatedChildEnv(
    {
      PATH: "/usr/bin:/bin",
      CODEX_HOME: "/leak/codex",
      OPENAI_API_KEY: "sk-leak",
      ALLOW_NO_ANDROID_JAR: "1",
    },
    sandbox,
    ""
  );
  assert.equal(child.CODEX_HOME, undefined);
  assert.equal(child.OPENAI_API_KEY, undefined);
  assert.equal(child.ALLOW_NO_ANDROID_JAR, undefined);
  assert.equal(child.CCAPP_TEST, "1");
  assert.equal(child.HOME, sandbox.homeDir);
  assert.equal(child.TMPDIR, sandbox.tmpDir);

  // Also check missing android.jar marks java-tests BLOCKED
  const javaCheck = buildCheckCatalog("offline").find((c) => c.caseId === "java-tests");
  const outDir = makeTempDir();
  try {
    const r = runStage5Gate({
      profile: "offline",
      outDir,
      env: makeCleanEnv({ HOME: outDir }), // HOME has no .bldtools/android.jar
      repoMetaOverride: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE, branch: "feat/test", workingTreeDirty: false },
      catalogOverride: [javaCheck],
    });
    assert.equal(r.exitCode, 1);
    assert.equal(r.checks[0].status, "BLOCKED");
    assert.ok(r.checks[0].reason.includes("android.jar"));
  } finally {
    fs.rmSync(outDir, { recursive: true, force: true });
  }
});

test("stage5-gate: real CLI subprocess enforces env isolation and emits contract-valid report for --only", () => {
  // 1) --list works cleanly
  const listRes = spawnSync("node", [GATE_SCRIPT, "--profile", "offline", "--list"], {
    cwd: DEFAULT_REPO_ROOT,
    env: makeCleanEnv(),
    encoding: "utf8",
  });
  assert.equal(listRes.status, 0, listRes.stderr);
  assert.ok(listRes.stdout.includes("[REQ] gw-lint"));
  assert.ok(listRes.stdout.includes("[N_A] release-signoff"));

  // 2) Dirty env is refused with exit code 2
  const outDirty = makeTempDir();
  try {
    const dirtyRes = spawnSync("node", [GATE_SCRIPT, "--profile", "offline", "--out", outDirty], {
      cwd: DEFAULT_REPO_ROOT,
      env: makeCleanEnv({ CODEX_HOME: "/tmp/unclean", NODE_OPTIONS: "--trace-warnings" }),
      encoding: "utf8",
    });
    assert.equal(dirtyRes.status, 2);
    assert.ok(dirtyRes.stderr.includes("CODEX_HOME"));
    assert.ok(dirtyRes.stderr.includes("NODE_OPTIONS"));
    assert.equal(fs.existsSync(path.join(outDirty, "gate-results.json")), false);
  } finally {
    fs.rmSync(outDirty, { recursive: true, force: true });
  }

  // 3) Real isolated partial run (--only stage5-contract-vectors-node,docs-link-check)
  // Selected checks genuinely PASS while unselected required checks stay NOT_RUN -> codeVerdict=PENDING, exitCode=1 (no fake PASS!)
  const outPartial = makeTempDir();
  try {
    const runRes = spawnSync(
      "node",
      [
        GATE_SCRIPT,
        "--profile",
        "offline",
        "--only",
        "stage5-contract-vectors-node,docs-link-check",
        "--out",
        outPartial,
      ],
      {
        cwd: DEFAULT_REPO_ROOT,
        env: makeCleanEnv(),
        encoding: "utf8",
        timeout: 120_000,
      }
    );
    assert.equal(runRes.status, 1, `partial run must not fake exit 0; stdout=${runRes.stdout} stderr=${runRes.stderr}`);
    const reportPath = path.join(outPartial, "gate-results.json");
    assert.ok(fs.existsSync(reportPath), "gate-results.json written");
    assert.ok(fs.existsSync(path.join(outPartial, "todo.md")), "todo.md written");
    const report = JSON.parse(fs.readFileSync(reportPath, "utf8"));
    assert.equal(validateGateResult(report).valid, true, JSON.stringify(validateGateResult(report)));
    assert.equal(report.partialRun, true);
    assert.equal(report.codeVerdict, "PENDING");
    assert.equal(report.releaseVerdict, "BLOCKED");
    assert.equal(report.checks.find((c) => c.caseId === "stage5-contract-vectors-node").status, "PASS");
    assert.equal(report.checks.find((c) => c.caseId === "docs-link-check").status, "PASS");
    assert.equal(report.checks.find((c) => c.caseId === "gw-lint").status, "NOT_RUN");
    assert.equal(report.checks.find((c) => c.caseId === "release-signoff").status, "N_A");
  } finally {
    fs.rmSync(outPartial, { recursive: true, force: true });
  }
});

test("stage5-gate: parseCliArgs parses --flag=value and rejects unknown flags", () => {
  const parsed = parseCliArgs([
    "--profile=candidate",
    "--out=/tmp/out",
    "--inputs=/tmp/in.json",
    "--only=gw-lint,native-lint",
    "--android-jar=/tmp/android.jar",
    "--resume",
  ]);
  assert.equal(parsed.profile, "candidate");
  assert.equal(parsed.outDir, "/tmp/out");
  assert.equal(parsed.inputsPath, "/tmp/in.json");
  assert.deepEqual(parsed.only, ["gw-lint", "native-lint"]);
  assert.equal(parsed.androidJar, "/tmp/android.jar");
  assert.equal(parsed.resume, true);
  assert.throws(() => parseCliArgs(["--unknown-flag"]), /Unknown CLI argument/);
});

function sha256Hex(bufOrStr) {
  return crypto.createHash("sha256").update(bufOrStr).digest("hex");
}

function csvEscape(v) {
  const s = String(v ?? "");
  if (s.includes(",") || s.includes('"') || s.includes("\n") || s.includes("\r")) {
    return `"${s.replace(/"/g, '""')}"`;
  }
  return s;
}

function buildDeviceMatrixCsv(rows) {
  return [DEVICE_MATRIX_HEADER.join(","), ...rows.map((r) => DEVICE_MATRIX_HEADER.map((k) => csvEscape(r[k])).join(","))].join("\n") + "\n";
}

function makeFullMatrixRows({
  sourceSha = FAKE_SHA,
  agySha = "a".repeat(64),
  codexSha = "b".repeat(64),
  status = "PASS",
  verifiedItems = 'cold start, "quoted, item"',
  missingOrBlocker = "",
} = {}) {
  const out = [];
  for (const sdk of ["Android 15", "Android 16", "Android 17"]) {
    for (const ps of ["4096", "16384"]) {
      out.push({
        caseId: `DM-${sdk.replace(/\s+/g, "")}-${ps}-AGY`,
        sourceSha,
        artifactSha: agySha,
        engine_variant: "A1/A2 (HachiNeo agy)",
        android_sdk: sdk,
        page_size_bytes: ps,
        device_type: "physical_device",
        install_source: "adb_sideload",
        status,
        verified_items: verifiedItems,
        missing_or_blocker: missingOrBlocker,
        owner: "qa",
      });
      out.push({
        caseId: `DM-${sdk.replace(/\s+/g, "")}-${ps}-CODEX`,
        sourceSha,
        artifactSha: codexSha,
        engine_variant: "C1/C2/B1/B2/Y1/Y2 (Codnexture codex)",
        android_sdk: sdk,
        page_size_bytes: ps,
        device_type: "physical_device",
        install_source: "adb_sideload",
        status,
        verified_items: verifiedItems,
        missing_or_blocker: missingOrBlocker,
        owner: "qa",
      });
    }
  }
  return out;
}

test("stage5-gate D1: parseRfc4180Csv parses quoted commas, escaped quotes, CRLF, and rejects malformed CSV", () => {
  const valid = parseRfc4180Csv('a,b,c\r\n"hello, ""world""","line1\nline2",plain\r\n');
  assert.equal(valid.ok, true);
  assert.deepEqual(valid.rows, [
    ["a", "b", "c"],
    ['hello, "world"', "line1\nline2", "plain"],
  ]);

  const unclosed = parseRfc4180Csv('a,b\n"unclosed,field\n');
  assert.equal(unclosed.ok, false);
  assert.match(unclosed.error, /Unclosed quoted/);

  const trailingChar = parseRfc4180Csv('a,b\n"ok"bad,val\n');
  assert.equal(trailingChar.ok, false);
  assert.match(trailingChar.error, /after closing quote/);

  const unescapedQuote = parseRfc4180Csv('a,b\nfoo"bar,val\n');
  assert.equal(unescapedQuote.ok, false);
  assert.match(unescapedQuote.error, /Unescaped quote/);
});

test("stage5-gate D1: candidate-device-matrix enforces RFC4180 schema, status-only adjudication, unique keys, SHA binding, and coverage", () => {
  const tmp = makeTempDir();
  try {
    const agySha = "a".repeat(64);
    const codexSha = "b".repeat(64);
    const ctxBase = {
      repoMeta: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE },
      inputs: {
        schemaVersion: 1,
        sourceSha: FAKE_SHA,
        treeSha: FAKE_TREE,
        artifacts: {
          apks: {
            A1: { path: "/fake/a1.apk", sha256: agySha, engine: "agy" },
            C1: { path: "/fake/c1.apk", sha256: codexSha, engine: "codex" },
          },
        },
      },
    };

    // 1) All required rows PASS with quoted commas/quotes AND notes containing "first-boot fail" -> PASS
    const passCsv = buildDeviceMatrixCsv(
      makeFullMatrixRows({
        agySha,
        codexSha,
        status: "PASS",
        verifiedItems: 'boot, "compact, usage", cold-start',
        missingOrBlocker: 'historical note: "first-boot fail" resolved in rc2',
      })
    );
    const passRes = evaluateDeviceMatrixCsv(passCsv, ctxBase);
    assert.equal(passRes.status, "PASS", passRes.log);
    assert.equal(passRes.exitCode, 0);

    // 2) NOT_RUN with "first-boot fail" in missing_or_blocker -> BLOCKED (never false FAIL!)
    const notRunRows = makeFullMatrixRows({
      agySha: "NOT_BUILT",
      codexSha: "NOT_BUILT",
      status: "NOT_RUN",
      verifiedItems: "",
      missingOrBlocker: "Missing signed APKs (+ first-boot fail & compatible rollback)",
    });
    const notRunRes = evaluateDeviceMatrixCsv(buildDeviceMatrixCsv(notRunRows), ctxBase);
    assert.equal(notRunRes.status, "BLOCKED", notRunRes.log);
    assert.equal(notRunRes.exitCode, -1);

    // 3) Missing coverage (drop Android 17 16384 CODEX row) -> BLOCKED
    const incompleteRows = makeFullMatrixRows({ agySha, codexSha, status: "PASS" }).filter(
      (r) => r.caseId !== "DM-Android17-16384-CODEX"
    );
    const incompleteRes = evaluateDeviceMatrixCsv(buildDeviceMatrixCsv(incompleteRows), ctxBase);
    assert.equal(incompleteRes.status, "BLOCKED", incompleteRes.log);
    assert.match(incompleteRes.reason, /missing coverage/i);

    // 4) Explicit FAIL status -> FAIL
    const failRows = makeFullMatrixRows({ agySha, codexSha, status: "PASS" });
    failRows[0].status = "FAIL";
    const failRes = evaluateDeviceMatrixCsv(buildDeviceMatrixCsv(failRows), ctxBase);
    assert.equal(failRes.status, "FAIL");
    assert.equal(failRes.exitCode, 1);

    // 5) Invalid status PENDING -> FAIL (must not pass)
    const pendingStatusRows = makeFullMatrixRows({ agySha, codexSha, status: "PASS" });
    pendingStatusRows[0].status = "PENDING";
    const pendingStatusRes = evaluateDeviceMatrixCsv(buildDeviceMatrixCsv(pendingStatusRows), ctxBase);
    assert.equal(pendingStatusRes.status, "FAIL");
    assert.match(pendingStatusRes.log, /invalid status 'PENDING'/);

    // 6) Duplicate composite key -> FAIL
    const dupRows = makeFullMatrixRows({ agySha, codexSha, status: "PASS" });
    dupRows.push({ ...dupRows[0] });
    const dupRes = evaluateDeviceMatrixCsv(buildDeviceMatrixCsv(dupRows), ctxBase);
    assert.equal(dupRes.status, "FAIL");
    assert.match(dupRes.log, /duplicate composite key/);

    // 7) Wrong header -> FAIL
    const badHeaderCsv = "caseId,sourceSha,status\nDM-1," + FAKE_SHA + ",PASS\n";
    assert.equal(evaluateDeviceMatrixCsv(badHeaderCsv, ctxBase).status, "FAIL");

    // 8) Mismatched column count & unclosed quotes -> FAIL
    const badColsCsv = DEVICE_MATRIX_HEADER.join(",") + "\nonly,three,cols\n";
    assert.equal(evaluateDeviceMatrixCsv(badColsCsv, ctxBase).status, "FAIL");
    const unclosedCsv = DEVICE_MATRIX_HEADER.join(",") + '\nDM-1,' + FAKE_SHA + ',"unclosed\n';
    assert.equal(evaluateDeviceMatrixCsv(unclosedCsv, ctxBase).status, "FAIL");

    // 9) Artifact SHA mismatch against inputs.artifacts.apks -> FAIL
    const badArtRows = makeFullMatrixRows({ agySha: "f".repeat(64), codexSha, status: "PASS" });
    const badArtRes = evaluateDeviceMatrixCsv(buildDeviceMatrixCsv(badArtRows), ctxBase);
    assert.equal(badArtRes.status, "FAIL");
    assert.match(badArtRes.log, /artifactSha/);

    // 10) Source SHA mismatch -> FAIL
    const badSrcRows = makeFullMatrixRows({ sourceSha: "1".repeat(40), agySha, codexSha, status: "PASS" });
    const badSrcRes = evaluateDeviceMatrixCsv(buildDeviceMatrixCsv(badSrcRows), ctxBase);
    assert.equal(badSrcRes.status, "FAIL");
    assert.match(badSrcRes.log, /sourceSha mismatch/);

    // 11) End-to-end check catalog invocation reads file on disk
    const dmPath = path.join(tmp, "device-matrix.csv");
    fs.writeFileSync(dmPath, passCsv, "utf8");
    const dmCheck = buildCheckCatalog("candidate").find((c) => c.caseId === "candidate-device-matrix");
    const catRes = dmCheck.run({
      ...ctxBase,
      inputs: { ...ctxBase.inputs, evidence: { deviceMatrixPath: dmPath } },
    });
    assert.equal(catRes.status, "PASS", catRes.log);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("stage5-gate D2: buildIsolatedChildEnv preserves TERMUX__PREFIX and createSandbox enforces SingletonSocket < 108B & <= MAX_SANDBOX_TMPDIR_BYTES", () => {
  assert.equal(MAX_SANDBOX_TMPDIR_BYTES, 60);
  assert.equal(CHROMIUM_SOCKET_SUFFIX_SAMPLE, ".org.chromium.Chromium.XXXXXX/SingletonSocket");

  const sandbox = createSandbox(makeCleanEnv());
  try {
    assert.ok(
      Buffer.byteLength(sandbox.tmpDir, "utf8") <= MAX_SANDBOX_TMPDIR_BYTES,
      `sandbox.tmpDir too long (${Buffer.byteLength(sandbox.tmpDir, "utf8")}B > ${MAX_SANDBOX_TMPDIR_BYTES}B): ${sandbox.tmpDir}`
    );
    assert.match(sandbox.tmpDir, /\/s5[0-9a-f]{4}\/t$/);
    assert.ok(!sandbox.tmpDir.startsWith("/data/local/tmp"), "must never use /data/local/tmp");
    const sockPath = path.join(sandbox.tmpDir, CHROMIUM_SOCKET_SUFFIX_SAMPLE);
    assert.ok(Buffer.byteLength(sockPath, "utf8") < MAX_UNIX_SUN_PATH_BYTES, `SingletonSocket >= 108B: ${sockPath}`);

    const child = buildIsolatedChildEnv(
      {
        PATH: "/usr/bin:/bin",
        PREFIX: "/data/user/0/ha.chi.neo/files/usr",
        TERMUX__PREFIX: "/data/user/0/ha.chi.neo/files/usr",
        CODEX_HOME: "/leak/codex",
      },
      sandbox,
      ""
    );
    assert.equal(child.TERMUX__PREFIX, "/data/user/0/ha.chi.neo/files/usr");
    assert.equal(child.PREFIX, "/data/user/0/ha.chi.neo/files/usr");
    assert.equal(child.CODEX_HOME, undefined);
    assert.ok(Buffer.byteLength(child.TMPDIR, "utf8") <= MAX_SANDBOX_TMPDIR_BYTES);
  } finally {
    fs.rmSync(sandbox.root, { recursive: true, force: true });
  }

  // Simulated 43-char PREFIX/tmp (equivalent to /data/user/0/ha.chi.neo.codex/files/usr/tmp or ha.chi.codnexture)
  // Pick a short writable base (preferring $PREFIX/tmp or $TERMUX__PREFIX/tmp over a nested Stage5 sandbox TMPDIR)
  const pickShortWritableBase = () => {
    const cands = [
      process.env.TERMUX__PREFIX && path.join(process.env.TERMUX__PREFIX, "tmp"),
      process.env.PREFIX && path.join(process.env.PREFIX, "tmp"),
      process.env.TMPDIR,
      os.tmpdir(),
    ].filter(Boolean);
    let best = null;
    for (const c of cands) {
      try {
        const real = fs.realpathSync(c);
        if (real.startsWith("/data/local/tmp")) continue;
        fs.accessSync(real, fs.constants.W_OK);
        if (!best || Buffer.byteLength(real, "utf8") < Buffer.byteLength(best, "utf8")) best = real;
      } catch { /* 候选临时基目录不存在或不可写时跳过 */ }
    }
    return best || fs.realpathSync(process.env.TMPDIR || os.tmpdir());
  };
  const hostTmpBase = pickShortWritableBase();
  const shortPrefix = (process.env.TERMUX__PREFIX && fs.existsSync(path.join(process.env.TERMUX__PREFIX, "tmp")))
    ? process.env.TERMUX__PREFIX
    : ((process.env.PREFIX && fs.existsSync(path.join(process.env.PREFIX, "tmp")))
      ? process.env.PREFIX
      : (fs.existsSync("/data/user/0/ha.chi.neo/files/usr/tmp") ? "/data/user/0/ha.chi.neo/files/usr" : "/tmp"));
  const allocateExactLenDir = (targetBytes, fillChar = "p") => {
    const needLen = targetBytes - Buffer.byteLength(hostTmpBase, "utf8") - 1;
    assert.ok(needLen >= 1, `hostTmpBase too long (${hostTmpBase}) for ${targetBytes}B test dir`);
    for (let i = 0; i < 64; i++) {
      const tag = crypto.randomBytes(2).toString("hex");
      const name = needLen <= 1
        ? String.fromCharCode(97 + (i % 26))
        : (fillChar.repeat(Math.max(0, needLen - 4)) + tag).slice(0, needLen);
      const candidate = path.join(hostTmpBase, name);
      try {
        fs.mkdirSync(candidate, { mode: 0o700 });
        return candidate;
      } catch (e) {
        if (e?.code === "EEXIST") continue;
        throw e;
      }
    }
    throw new Error(`failed to allocate ${targetBytes}B dir under ${hostTmpBase}`);
  };

  const simPrefix = allocateExactLenDir(Math.max(39, Buffer.byteLength(hostTmpBase, "utf8") + 2), "p");
  const simPrefixTmp = path.join(simPrefix, "tmp");
  fs.mkdirSync(simPrefixTmp, { recursive: true, mode: 0o700 });
  assert.ok(Buffer.byteLength(simPrefixTmp, "utf8") >= 43, `expected >= 43B simulated PREFIX/tmp, got ${simPrefixTmp}`);
  try {
    const simSandbox = createSandbox(
      { TMPDIR: "/data/local/tmp", PREFIX: simPrefix },
      { fallbackTmpDir: "/data/local/tmp" }
    );
    try {
      assert.ok(
        simSandbox.tmpDir.startsWith(fs.realpathSync(simPrefixTmp) + path.sep),
        `expected sandbox under simulated 43-char PREFIX/tmp (${simPrefixTmp}), got ${simSandbox.tmpDir}`
      );
      assert.ok(Buffer.byteLength(simSandbox.tmpDir, "utf8") <= MAX_SANDBOX_TMPDIR_BYTES);
      const sock = path.join(simSandbox.tmpDir, CHROMIUM_SOCKET_SUFFIX_SAMPLE);
      assert.ok(Buffer.byteLength(sock, "utf8") < MAX_UNIX_SUN_PATH_BYTES, `SingletonSocket >= 108B: ${sock}`);
    } finally {
      fs.rmSync(simSandbox.root, { recursive: true, force: true });
    }
  } finally {
    fs.rmSync(simPrefix, { recursive: true, force: true });
  }

  // Exact 60-byte caller TMPDIR would produce a 69-byte sandbox tmpDir (69 + 46 = 115B >= 108B sun_path): must be rejected and fall back
  const callerTmp60 = allocateExactLenDir(60, "c");
  assert.equal(Buffer.byteLength(callerTmp60, "utf8"), 60);
  try {
    const sb60 = createSandbox({ TMPDIR: callerTmp60, PREFIX: shortPrefix });
    try {
      assert.ok(
        !sb60.tmpDir.startsWith(callerTmp60 + path.sep),
        `60B caller TMPDIR must be rejected instead of allocating 69B sandbox: ${sb60.tmpDir}`
      );
      assert.ok(
        Buffer.byteLength(sb60.tmpDir, "utf8") <= MAX_SANDBOX_TMPDIR_BYTES,
        `fallback tmpDir too long: ${sb60.tmpDir}`
      );
      const sock60 = path.join(sb60.tmpDir, CHROMIUM_SOCKET_SUFFIX_SAMPLE);
      assert.ok(Buffer.byteLength(sock60, "utf8") < MAX_UNIX_SUN_PATH_BYTES, `SingletonSocket >= 108B: ${sock60}`);
    } finally {
      fs.rmSync(sb60.root, { recursive: true, force: true });
    }

    assert.throws(
      () => createSandbox({ TMPDIR: callerTmp60, PREFIX: callerTmp60 }, { fallbackTmpDir: "/data/local/tmp" }),
      (err) => err.code === "ERR_SHORT_TMPDIR_UNAVAILABLE"
    );
  } finally {
    fs.rmSync(callerTmp60, { recursive: true, force: true });
  }

  // Fallback when caller passes /data/local/tmp or overly long TMPDIR / PREFIX
  const fallbackBase = makeTempDir("fb.");
  try {
    const fbSandbox = createSandbox({
      TMPDIR: "/data/local/tmp",
      PREFIX: shortPrefix,
    });
    try {
      assert.ok(!fbSandbox.tmpDir.startsWith("/data/local/tmp"));
      assert.ok(Buffer.byteLength(fbSandbox.tmpDir, "utf8") <= MAX_SANDBOX_TMPDIR_BYTES, `fallback tmpDir too long: ${fbSandbox.tmpDir}`);
    } finally {
      fs.rmSync(fbSandbox.root, { recursive: true, force: true });
    }

    const longCallerTmp = path.join(fallbackBase, "very-long-caller-tmpdir-exceeding-eighty-bytes-unix-socket-budget-by-far");
    const longCallerSandbox = createSandbox({
      TMPDIR: longCallerTmp,
      PREFIX: shortPrefix,
    });
    try {
      assert.ok(Buffer.byteLength(longCallerSandbox.tmpDir, "utf8") <= MAX_SANDBOX_TMPDIR_BYTES, `long caller TMPDIR must fall back: ${longCallerSandbox.tmpDir}`);
    } finally {
      fs.rmSync(longCallerSandbox.root, { recursive: true, force: true });
    }

    const longPrefix = path.join(fallbackBase, "this-prefix-path-is-deliberately-longer-than-eighty-characters-to-exceed-budget");
    assert.ok(Buffer.byteLength(longPrefix, "utf8") > 80);

    // Safe os.tmpdir() fallback when caller TMPDIR is forbidden and PREFIX > 80 chars
    // (When nested inside an outer Stage5 sandbox whose own TMPDIR leaves < 9B headroom, supply hostTmpBase as fallbackTmpDir.)
    const osTmpBudgetOk = Buffer.byteLength(os.tmpdir(), "utf8") + 9 <= MAX_SANDBOX_TMPDIR_BYTES;
    const osFallbackSandbox = createSandbox(
      {
        TMPDIR: "/data/local/tmp",
        PREFIX: longPrefix,
      },
      osTmpBudgetOk ? {} : { fallbackTmpDir: hostTmpBase }
    );
    try {
      assert.ok(!osFallbackSandbox.tmpDir.startsWith("/data/local/tmp"));
      assert.ok(Buffer.byteLength(osFallbackSandbox.tmpDir, "utf8") <= MAX_SANDBOX_TMPDIR_BYTES);
      const sock = path.join(osFallbackSandbox.tmpDir, CHROMIUM_SOCKET_SUFFIX_SAMPLE);
      assert.ok(Buffer.byteLength(sock, "utf8") < MAX_UNIX_SUN_PATH_BYTES);
    } finally {
      fs.rmSync(osFallbackSandbox.root, { recursive: true, force: true });
    }

    // Fail loudly when caller TMPDIR (>80B), PREFIX (>80B), and fallback are all unavailable/blocked
    assert.throws(
      () =>
        createSandbox(
          { TMPDIR: longCallerTmp, PREFIX: longPrefix },
          { fallbackTmpDir: "/data/local/tmp" }
        ),
      (err) => err.code === "ERR_SHORT_TMPDIR_UNAVAILABLE"
    );

    // Also verify end-to-end in a subprocess where process.env.TMPDIR & PREFIX both exceed 80B (os.tmpdir() inherits long TMPDIR)
    const subRes = spawnSync(
      process.execPath,
      [
        "--input-type=module",
        "-e",
        `import { createSandbox } from ${JSON.stringify(path.join(HERE, "stage5-gate-schema.mjs"))};
         try { createSandbox(process.env); process.exit(99); }
         catch (e) { console.error(e.code || e.message); process.exit(e.code === "ERR_SHORT_TMPDIR_UNAVAILABLE" ? 0 : 1); }`,
      ],
      {
        env: makeCleanEnv({ TMPDIR: longCallerTmp, PREFIX: longPrefix }),
        encoding: "utf8",
      }
    );
    assert.equal(subRes.status, 0, `expected ERR_SHORT_TMPDIR_UNAVAILABLE in subprocess: stdout=${subRes.stdout} stderr=${subRes.stderr}`);
  } finally {
    fs.rmSync(fallbackBase, { recursive: true, force: true });
  }
});

test("stage5-gate: strict content binding for candidate-codex-protocol, release-signed-manifest, and release-staging-readback", () => {
  const tmp = makeTempDir();
  try {
    const binSha = "c".repeat(64);
    const zstSha = "d".repeat(64);
    const noticesSha = "e".repeat(64);
    const apkSha = "a".repeat(64);
    const { publicKey, privateKey } = crypto.generateKeyPairSync("ed25519");
    const pubPem = publicKey.export({ type: "spki", format: "pem" });
    const assetName = "codex-aarch64-unknown-linux-musl.zst";
    const tag = "rust-v0.179.0";
    const payload = Buffer.from(`${tag}\n${assetName}\n${zstSha}\n${binSha}\n${noticesSha}\n`, "utf8");
    const sigB64 = crypto.sign(null, payload, privateKey).toString("base64");

    const manPath = path.join(tmp, "release-manifest.json");
    fs.writeFileSync(
      manPath,
      JSON.stringify({
        schemaVersion: 1,
        engine: "codex",
        tag,
        assetName,
        sha256Zst: zstSha,
        sha256Bin: binSha,
        noticesSha256: noticesSha,
        signature: sigB64,
      })
    );
    const sumsPath = path.join(tmp, "SHA256SUMS");
    fs.writeFileSync(sumsPath, `${zstSha}  ${assetName}\n${binSha}  codex\n`);

    const protoPath = path.join(tmp, "codex-protocol.json");
    fs.writeFileSync(
      protoPath,
      JSON.stringify({
        status: "PASS",
        sourceSha: FAKE_SHA,
        binarySha256: binSha,
        checks: [{ name: "initialize", status: "PASS" }],
      })
    );

    const rbPath = path.join(tmp, "staging-readback.json");
    fs.writeFileSync(
      rbPath,
      JSON.stringify({
        status: "PASS",
        sourceSha: FAKE_SHA,
        treeSha: FAKE_TREE,
        assets: [
          { name: "A1.apk", sha256: apkSha, sizeBytes: 1234 },
          { name: assetName, sha256: zstSha, sizeBytes: 5678 },
        ],
      })
    );

    const ctx = {
      repoRoot: DEFAULT_REPO_ROOT,
      repoMeta: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE },
      inputs: {
        schemaVersion: 1,
        sourceSha: FAKE_SHA,
        treeSha: FAKE_TREE,
        artifacts: {
          apks: { A1: { path: "/fake/a1.apk", sha256: apkSha } },
          codex: { sha256Bin: binSha },
          releaseManifestPath: manPath,
          sha256SumsPath: sumsPath,
          releasePublicKeyPem: pubPem,
        },
        evidence: {
          codexProtocol: { reportPath: protoPath, expectedBinarySha256: binSha },
          stagingReadbackPath: rbPath,
        },
      },
    };

    const protoCheck = buildCheckCatalog("release-check").find((c) => c.caseId === "candidate-codex-protocol");
    const manCheck = buildCheckCatalog("release-check").find((c) => c.caseId === "release-signed-manifest");
    const rbCheck = buildCheckCatalog("release-check").find((c) => c.caseId === "release-staging-readback");

    assert.equal(protoCheck.run(ctx).status, "PASS");
    assert.equal(manCheck.run(ctx).status, "PASS");
    assert.equal(rbCheck.run(ctx).status, "PASS");

    // Mutate SHA256SUMS to omit sha256Bin -> FAIL
    fs.writeFileSync(sumsPath, `${zstSha}  ${assetName}\n`);
    assert.equal(manCheck.run(ctx).status, "FAIL");
    fs.writeFileSync(sumsPath, `${zstSha}  ${assetName}\n${binSha}  codex\n`);

    // Tamper signature -> FAIL
    const badMan = JSON.parse(fs.readFileSync(manPath, "utf8"));
    badMan.signature = Buffer.alloc(64, 0x41).toString("base64");
    fs.writeFileSync(manPath, JSON.stringify(badMan));
    assert.equal(manCheck.run(ctx).status, "FAIL");

    // Tamper codex protocol binarySha256 -> FAIL
    fs.writeFileSync(protoPath, JSON.stringify({ status: "PASS", sourceSha: FAKE_SHA, binarySha256: "f".repeat(64) }));
    assert.equal(protoCheck.run(ctx).status, "FAIL");

    // Tamper staging readback to drop APK digest -> FAIL
    fs.writeFileSync(rbPath, JSON.stringify({ status: "PASS", sourceSha: FAKE_SHA, treeSha: FAKE_TREE, assets: [{ name: assetName, sha256: zstSha, sizeBytes: 5678 }] }));
    assert.equal(rbCheck.run(ctx).status, "FAIL");
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("stage5-gate: --resume invalidates cached PASS when referenced artifacts.json, device-matrix.csv, check script, or android.jar changes", () => {
  const tmp = makeTempDir();
  try {
    const outDir = path.join(tmp, "out");
    const inputsPath = path.join(tmp, "inputs.json");
    const artPath = path.join(tmp, "artifacts.json");
    const dmPath = path.join(tmp, "device-matrix.csv");
    const scriptPath = path.join(tmp, "check-helper.mjs");
    const jar1 = path.join(tmp, "android1.jar");
    const jar2 = path.join(tmp, "android2.jar");

    fs.writeFileSync(artPath, JSON.stringify({ sourceSha: FAKE_SHA, treeSha: FAKE_TREE, v: 1 }));
    fs.writeFileSync(dmPath, DEVICE_MATRIX_HEADER.join(",") + "\n");
    fs.writeFileSync(scriptPath, "export const v = 1;\n");
    fs.writeFileSync(jar1, "jar-bytes-1");
    fs.writeFileSync(jar2, "jar-bytes-2");
    fs.writeFileSync(
      inputsPath,
      JSON.stringify({
        schemaVersion: 1,
        sourceSha: FAKE_SHA,
        treeSha: FAKE_TREE,
        artifacts: { manifestPath: artPath },
        evidence: { deviceMatrixPath: dmPath },
      })
    );

    let runs = 0;
    const makeCatalog = () => [
      {
        caseId: "mock-scripted-check",
        group: "static",
        profiles: ["offline"],
        scriptPaths: [scriptPath],
        run() {
          runs++;
          return { status: "PASS", exitCode: 0, reason: "", log: "ok\n", durationMs: 1 };
        },
      },
    ];

    // 1) Initial run
    runStage5Gate({
      profile: "offline",
      outDir,
      inputsPath,
      androidJar: jar1,
      env: makeCleanEnv(),
      repoMetaOverride: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE, branch: "feat/test", workingTreeDirty: false, dirtyDiffHash: "" },
      catalogOverride: makeCatalog(),
    });
    assert.equal(runs, 1);

    // 2) Identical --resume reuses cache
    const reused = runStage5Gate({
      profile: "offline",
      outDir,
      inputsPath,
      androidJar: jar1,
      resume: true,
      env: makeCleanEnv(),
      repoMetaOverride: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE, branch: "feat/test", workingTreeDirty: false, dirtyDiffHash: "" },
      catalogOverride: makeCatalog(),
    });
    assert.equal(runs, 1);
    assert.equal(reused.checks[0].reused, true);

    // 3) Change referenced artifacts.json bytes -> invalidates cache
    fs.writeFileSync(artPath, JSON.stringify({ sourceSha: FAKE_SHA, treeSha: FAKE_TREE, v: 2 }));
    runStage5Gate({
      profile: "offline",
      outDir,
      inputsPath,
      androidJar: jar1,
      resume: true,
      env: makeCleanEnv(),
      repoMetaOverride: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE, branch: "feat/test", workingTreeDirty: false, dirtyDiffHash: "" },
      catalogOverride: makeCatalog(),
    });
    assert.equal(runs, 2);

    // 4) Change referenced device-matrix.csv bytes -> invalidates cache
    fs.writeFileSync(dmPath, DEVICE_MATRIX_HEADER.join(",") + "\n# changed\n");
    runStage5Gate({
      profile: "offline",
      outDir,
      inputsPath,
      androidJar: jar1,
      resume: true,
      env: makeCleanEnv(),
      repoMetaOverride: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE, branch: "feat/test", workingTreeDirty: false, dirtyDiffHash: "" },
      catalogOverride: makeCatalog(),
    });
    assert.equal(runs, 3);

    // 5) Change check script bytes -> invalidates cache
    fs.writeFileSync(scriptPath, "export const v = 2;\n");
    runStage5Gate({
      profile: "offline",
      outDir,
      inputsPath,
      androidJar: jar1,
      resume: true,
      env: makeCleanEnv(),
      repoMetaOverride: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE, branch: "feat/test", workingTreeDirty: false, dirtyDiffHash: "" },
      catalogOverride: makeCatalog(),
    });
    assert.equal(runs, 4);

    // 6) Change android.jar path or digest -> invalidates cache
    runStage5Gate({
      profile: "offline",
      outDir,
      inputsPath,
      androidJar: jar2,
      resume: true,
      env: makeCleanEnv(),
      repoMetaOverride: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE, branch: "feat/test", workingTreeDirty: false, dirtyDiffHash: "" },
      catalogOverride: makeCatalog(),
    });
    assert.equal(runs, 5);

    fs.writeFileSync(jar2, "jar-bytes-2-mutated");
    runStage5Gate({
      profile: "offline",
      outDir,
      inputsPath,
      androidJar: jar2,
      resume: true,
      env: makeCleanEnv(),
      repoMetaOverride: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE, branch: "feat/test", workingTreeDirty: false, dirtyDiffHash: "" },
      catalogOverride: makeCatalog(),
    });
    assert.equal(runs, 6);

    // 7) Change dirtyDiffHash -> invalidates cache
    runStage5Gate({
      profile: "offline",
      outDir,
      inputsPath,
      androidJar: jar2,
      resume: true,
      env: makeCleanEnv(),
      repoMetaOverride: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE, branch: "feat/test", workingTreeDirty: false, dirtyDiffHash: "deadbeef" },
      catalogOverride: makeCatalog(),
    });
    assert.equal(runs, 7);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("stage5-gate: candidate-apks-no-devbridge enforces non-empty files, sha256, sizeBytes, and requiredApks", () => {
  const tmp = makeTempDir();
  try {
    const emptyApk = path.join(tmp, "empty.apk");
    fs.writeFileSync(emptyApk, Buffer.alloc(0));
    const fakeApk = path.join(tmp, "fake.apk");
    const fakeBytes = Buffer.from("not-really-an-apk-but-non-empty");
    fs.writeFileSync(fakeApk, fakeBytes);
    const fakeSha = sha256Hex(fakeBytes);

    const noDevCheck = buildCheckCatalog("candidate").find((c) => c.caseId === "candidate-apks-no-devbridge");

    // Empty 0-byte APK -> FAIL
    const rEmpty = noDevCheck.run({
      repoRoot: DEFAULT_REPO_ROOT,
      childEnv: makeCleanEnv(),
      inputs: { artifacts: { apks: { A1: { path: emptyApk, sha256: sha256Hex(Buffer.alloc(0)) } } } },
    });
    assert.equal(rEmpty.status, "FAIL");
    assert.match(rEmpty.reason, /empty/i);

    // SHA-256 mismatch -> FAIL
    const rBadSha = noDevCheck.run({
      repoRoot: DEFAULT_REPO_ROOT,
      childEnv: makeCleanEnv(),
      inputs: { artifacts: { apks: { A1: { path: fakeApk, sha256: "0".repeat(64) } } } },
    });
    assert.equal(rBadSha.status, "FAIL");
    assert.match(rBadSha.reason, /SHA-256 mismatch/);

    // Size mismatch -> FAIL
    const rBadSize = noDevCheck.run({
      repoRoot: DEFAULT_REPO_ROOT,
      childEnv: makeCleanEnv(),
      inputs: { artifacts: { apks: { A1: { path: fakeApk, sha256: fakeSha, sizeBytes: fakeBytes.length + 10 } } } },
    });
    assert.equal(rBadSize.status, "FAIL");
    assert.match(rBadSize.reason, /Size mismatch/);

    // Missing requiredApks variant -> BLOCKED
    const rMissingReq = noDevCheck.run({
      repoRoot: DEFAULT_REPO_ROOT,
      childEnv: makeCleanEnv(),
      inputs: { artifacts: { requiredApks: ["A1", "A2"], apks: { A1: { path: fakeApk, sha256: fakeSha } } } },
    });
    assert.equal(rMissingReq.status, "BLOCKED");
    assert.match(rMissingReq.reason, /A2/);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("stage5-gate: rowMatchesVariant and evaluateDeviceMatrixCsv block same-engine multi-variant cross-contamination", () => {
  const c1Sha = "c".repeat(64);
  const c2Sha = "d".repeat(64);
  const multiOpts = {
    knownVariantIds: new Set(["c1", "c2"]),
    multiVariantEngines: new Set(["codex"]),
  };

  // Direct rowMatchesVariant invariants under same-engine multi-variant config
  assert.equal(rowMatchesVariant({ engine_variant: "C1 (Codnexture codex)" }, "C1", "codex", multiOpts), true);
  assert.equal(rowMatchesVariant({ engine_variant: "C1 (Codnexture codex)" }, "C2", "codex", multiOpts), false);
  assert.equal(rowMatchesVariant({ engine_variant: "Codnexture codex" }, "C1", "codex", multiOpts), false);
  assert.equal(rowMatchesVariant({ engine_variant: "Codnexture codex" }, "C2", "codex", multiOpts), false);
  assert.equal(rowMatchesVariant({ engine_variant: "C1/C2 (Codnexture codex)" }, "C1", "codex", multiOpts), true);
  assert.equal(rowMatchesVariant({ engine_variant: "C1/C2 (Codnexture codex)" }, "C2", "codex", multiOpts), true);

  // Unique engine still allows legacy engine-only fallback unless row names another known variant
  const singleOpts = {
    knownVariantIds: new Set(["a1", "c1"]),
    multiVariantEngines: new Set(),
  };
  assert.equal(rowMatchesVariant({ engine_variant: "HachiNeo agy" }, "A1", "agy", singleOpts), true);
  assert.equal(rowMatchesVariant({ engine_variant: "C1 (Codnexture codex)" }, "C2", "codex", {
    knownVariantIds: new Set(["c1", "c2"]),
    multiVariantEngines: new Set(),
  }), false);

  const ctxDualCodex = {
    repoMeta: { sourceSha: FAKE_SHA, treeSha: FAKE_TREE },
    inputs: {
      schemaVersion: 1,
      sourceSha: FAKE_SHA,
      treeSha: FAKE_TREE,
      artifacts: {
        apks: {
          C1: { path: "/fake/c1.apk", sha256: c1Sha, engine: "codex" },
          C2: { path: "/fake/c2.apk", sha256: c2Sha, engine: "codex" },
        },
      },
      evidence: {
        requiredSdks: ["15"],
        requiredPageSizes: ["4096"],
        requiredDeviceTypes: ["physical_device"],
      },
    },
  };

  // Only C1 row present -> C2 coverage must be BLOCKED (not falsely satisfied via 'codex' token)
  const onlyC1Csv = buildDeviceMatrixCsv([
    {
      caseId: "DM-15-4096-C1",
      sourceSha: FAKE_SHA,
      artifactSha: c1Sha,
      engine_variant: "C1 (Codnexture codex)",
      android_sdk: "Android 15",
      page_size_bytes: "4096",
      device_type: "physical_device",
      install_source: "adb_sideload",
      status: "PASS",
      verified_items: "boot",
      missing_or_blocker: "",
      owner: "qa",
    },
  ]);
  const onlyC1Res = evaluateDeviceMatrixCsv(onlyC1Csv, ctxDualCodex);
  assert.equal(onlyC1Res.status, "BLOCKED", onlyC1Res.log);
  assert.match(onlyC1Res.log, /C2\/Android-15\/4096\/physical_device/);

  // Generic engine-only row ('Codnexture codex') cannot satisfy C1 or C2 when both use codex
  const genericCsv = buildDeviceMatrixCsv([
    {
      caseId: "DM-15-4096-CODEX",
      sourceSha: FAKE_SHA,
      artifactSha: c1Sha,
      engine_variant: "Codnexture codex",
      android_sdk: "Android 15",
      page_size_bytes: "4096",
      device_type: "physical_device",
      install_source: "adb_sideload",
      status: "PASS",
      verified_items: "boot",
      missing_or_blocker: "",
      owner: "qa",
    },
  ]);
  const genericRes = evaluateDeviceMatrixCsv(genericCsv, ctxDualCodex);
  assert.equal(genericRes.status, "BLOCKED", genericRes.log);
  assert.match(genericRes.log, /C1\/Android-15\/4096\/physical_device/);
  assert.match(genericRes.log, /C2\/Android-15\/4096\/physical_device/);

  // C1 row carrying C2's digest -> FAIL (cannot slip through via shared engine token)
  const swappedShaCsv = buildDeviceMatrixCsv([
    {
      caseId: "DM-15-4096-C1",
      sourceSha: FAKE_SHA,
      artifactSha: c2Sha,
      engine_variant: "C1 (Codnexture codex)",
      android_sdk: "Android 15",
      page_size_bytes: "4096",
      device_type: "physical_device",
      install_source: "adb_sideload",
      status: "PASS",
      verified_items: "boot",
      missing_or_blocker: "",
      owner: "qa",
    },
    {
      caseId: "DM-15-4096-C2",
      sourceSha: FAKE_SHA,
      artifactSha: c2Sha,
      engine_variant: "C2 (Codnexture codex)",
      android_sdk: "Android 15",
      page_size_bytes: "4096",
      device_type: "physical_device",
      install_source: "adb_sideload",
      status: "PASS",
      verified_items: "boot",
      missing_or_blocker: "",
      owner: "qa",
    },
  ]);
  const swappedRes = evaluateDeviceMatrixCsv(swappedShaCsv, ctxDualCodex);
  assert.equal(swappedRes.status, "FAIL", swappedRes.log);
  assert.match(swappedRes.log, /does not match declared variant digest/);

  // Adversarial: single combined PASS row 'C1/C2 (Codnexture codex)' with only c1Sha when c1Sha !== c2Sha MUST FAIL (never PASS!)
  const combinedConflictCsv = buildDeviceMatrixCsv([
    {
      caseId: "DM-15-4096-C1C2",
      sourceSha: FAKE_SHA,
      artifactSha: c1Sha,
      engine_variant: "C1/C2 (Codnexture codex)",
      android_sdk: "Android 15",
      page_size_bytes: "4096",
      device_type: "physical_device",
      install_source: "adb_sideload",
      status: "PASS",
      verified_items: "boot",
      missing_or_blocker: "",
      owner: "qa",
    },
  ]);
  const combinedConflictRes = evaluateDeviceMatrixCsv(combinedConflictCsv, ctxDualCodex);
  assert.equal(combinedConflictRes.status, "FAIL", combinedConflictRes.log);
  assert.equal(combinedConflictRes.exitCode, 1);
  assert.match(combinedConflictRes.log, /cross-variant digest conflict/i);

  // Shared-SHA alias compatibility: when C1 and C2 genuinely share the exact same APK SHA-256, combined row passes cleanly
  const ctxSameShaAliases = {
    ...ctxDualCodex,
    inputs: {
      ...ctxDualCodex.inputs,
      artifacts: {
        apks: {
          C1: { path: "/fake/c1.apk", sha256: c1Sha, engine: "codex" },
          C2: { path: "/fake/c1-alias.apk", sha256: c1Sha, engine: "codex" },
        },
      },
    },
  };
  const sameShaAliasRes = evaluateDeviceMatrixCsv(combinedConflictCsv, ctxSameShaAliases);
  assert.equal(sameShaAliasRes.status, "PASS", sameShaAliasRes.log);

  // Proper distinct rows for C1 and C2 with matching SHAs -> PASS
  const validDualCsv = buildDeviceMatrixCsv([
    {
      caseId: "DM-15-4096-C1",
      sourceSha: FAKE_SHA,
      artifactSha: c1Sha,
      engine_variant: "C1 (Codnexture codex)",
      android_sdk: "Android 15",
      page_size_bytes: "4096",
      device_type: "physical_device",
      install_source: "adb_sideload",
      status: "PASS",
      verified_items: "boot",
      missing_or_blocker: "",
      owner: "qa",
    },
    {
      caseId: "DM-15-4096-C2",
      sourceSha: FAKE_SHA,
      artifactSha: c2Sha,
      engine_variant: "C2 (Codnexture codex)",
      android_sdk: "Android 15",
      page_size_bytes: "4096",
      device_type: "physical_device",
      install_source: "adb_sideload",
      status: "PASS",
      verified_items: "boot",
      missing_or_blocker: "",
      owner: "qa",
    },
  ]);
  const validDualRes = evaluateDeviceMatrixCsv(validDualCsv, ctxDualCodex);
  assert.equal(validDualRes.status, "PASS", validDualRes.log);
});
