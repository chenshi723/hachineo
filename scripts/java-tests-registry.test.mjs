import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const REAL_SCRIPT = path.join(REPO_ROOT, "scripts", "java-tests.sh");
const REAL_TESTS_DIR = path.join(REPO_ROOT, "android", "tests");

function runRegistryCheck(scriptPath) {
  try {
    const stdout = execFileSync("sh", [scriptPath, "--check-registry-only"], {
      encoding: "utf8",
      stdio: ["ignore", "pipe", "pipe"],
    });
    return { status: 0, stdout, stderr: "" };
  } catch (err) {
    return {
      status: err.status ?? 1,
      stdout: String(err.stdout || ""),
      stderr: String(err.stderr || ""),
    };
  }
}

/** 创建包含完整 scripts/java-tests.sh 与精简占位 android/tests/ 树的临时副本 */
function makeTempWorkspace(t, { mutateScript, extraFiles = {}, removeFiles = [] } = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-java-reg-"));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  let scriptSrc = fs.readFileSync(REAL_SCRIPT, "utf8");
  if (mutateScript) scriptSrc = mutateScript(scriptSrc);
  const tmpScript = path.join(dir, "scripts", "java-tests.sh");
  fs.mkdirSync(path.dirname(tmpScript), { recursive: true });
  fs.writeFileSync(tmpScript, scriptSrc, "utf8");

  // 镜像当前仓库 android/tests/ 的全部 .java 路径（用轻量占位内容，速度毫秒级）
  function mirrorDir(srcDir, dstDir) {
    for (const e of fs.readdirSync(srcDir, { withFileTypes: true })) {
      const s = path.join(srcDir, e.name);
      const d = path.join(dstDir, e.name);
      if (e.isDirectory()) {
        fs.mkdirSync(d, { recursive: true });
        mirrorDir(s, d);
      } else if (e.isFile() && e.name.endsWith(".java")) {
        const rel = path.relative(REAL_TESTS_DIR, s).replace(/\\/g, "/");
        if (removeFiles.includes(rel)) continue;
        const body = rel.startsWith("stub/")
          ? "package stub; public class Stub {}\n"
          : "public class Placeholder { public static void main(String[] args) {} }\n";
        fs.writeFileSync(d, body, "utf8");
      }
    }
  }
  const tmpTests = path.join(dir, "android", "tests");
  fs.mkdirSync(tmpTests, { recursive: true });
  mirrorDir(REAL_TESTS_DIR, tmpTests);

  for (const [rel, content] of Object.entries(extraFiles)) {
    const full = path.join(tmpTests, rel);
    fs.mkdirSync(path.dirname(full), { recursive: true });
    fs.writeFileSync(full, content, "utf8");
  }
  return tmpScript;
}

function countJavaFiles(dir) {
  let n = 0;
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, e.name);
    if (e.isDirectory()) n += countJavaFiles(p);
    else if (e.isFile() && e.name.endsWith(".java")) n++;
  }
  return n;
}

function parseRegistrySummary(stdout) {
  const m = stdout.match(
    /PASS java-test-registry \(tier1=(\d+) \[(\d+) standalone \+ (\d+) loop\], tier2=(\d+) \[(\d+) standalone \+ (\d+) loop\], stubs\/fixtures=(\d+), total=(\d+)\)/,
  );
  assert.ok(m, `unexpected registry summary: ${stdout}`);
  return {
    tier1: Number(m[1]),
    tier1Standalone: Number(m[2]),
    tier1Loop: Number(m[3]),
    tier2: Number(m[4]),
    tier2Standalone: Number(m[5]),
    tier2Loop: Number(m[6]),
    stubs: Number(m[7]),
    total: Number(m[8]),
  };
}

test("real repo passes bidirectional registry check with exact counts and no silent skips", () => {
  const res = runRegistryCheck(REAL_SCRIPT);
  assert.equal(res.status, 0, res.stderr);
  const summary = parseRegistrySummary(res.stdout);
  assert.equal(summary.tier1, summary.tier1Standalone + summary.tier1Loop);
  assert.equal(summary.tier2, summary.tier2Standalone + summary.tier2Loop);
  assert.equal(summary.tier1 + summary.tier2 + summary.stubs, summary.total);
  assert.equal(summary.total, countJavaFiles(REAL_TESTS_DIR));
  assert.ok(summary.tier1 >= 18 && summary.tier2 >= 51, `unexpectedly small test counts: ${JSON.stringify(summary)}`);

  const src = fs.readFileSync(REAL_SCRIPT, "utf8");
  assert.doesNotMatch(src, /if \[ -f "\$_pf" \]/, "must not silently skip missing Tier-1 files");
  assert.doesNotMatch(src, /if \[ -f "\$_tf" \]/, "must not silently skip missing Tier-2 files");
});

test("fails with non-zero exit when a registered Tier-1 or Tier-2 test file is missing", (t) => {
  // Missing Tier-1 loop file
  const s1 = makeTempWorkspace(t, {
    removeFiles: ["ha/chi/neo/NativeBlockCodecTest.java"],
  });
  const r1 = runRegistryCheck(s1);
  assert.notEqual(r1.status, 0);
  assert.match(r1.stderr, /\[missing\]/);
  assert.match(r1.stderr, /ha\.chi\.neo\.NativeBlockCodecTest/);

  // Missing Tier-2 loop file
  const s2 = makeTempWorkspace(t, {
    removeFiles: ["ha/chi/neo/ui/model/Wave0FoundationTest.java"],
  });
  const r2 = runRegistryCheck(s2);
  assert.notEqual(r2.status, 0);
  assert.match(r2.stderr, /\[missing\]/);
  assert.match(r2.stderr, /ha\.chi\.neo\.ui\.model\.Wave0FoundationTest/);

  // Missing standalone Tier-1 file
  const s3 = makeTempWorkspace(t, {
    removeFiles: ["ha/chi/neo/Ed25519Vectors.java"],
  });
  const r3 = runRegistryCheck(s3);
  assert.notEqual(r3.status, 0);
  assert.match(r3.stderr, /\[missing\]/);
  assert.match(r3.stderr, /ha\.chi\.neo\.Ed25519Vectors/);
});

test("fails with non-zero exit on duplicate registration within or across Tier-1 and Tier-2", (t) => {
  // Duplicate within TIER1_LOOP
  const s1 = makeTempWorkspace(t, {
    mutateScript: (src) =>
      src.replace(
        "ha.chi.neo.NativeBlockCodecTest\n",
        "ha.chi.neo.NativeBlockCodecTest\nha.chi.neo.NativeBlockCodecTest\n",
      ),
  });
  const r1 = runRegistryCheck(s1);
  assert.notEqual(r1.status, 0);
  assert.match(r1.stderr, /\[duplicate\]/);
  assert.match(r1.stderr, /ha\.chi\.neo\.NativeBlockCodecTest/);

  // Duplicate across TIER1_LOOP and TIER2_LOOP
  const s2 = makeTempWorkspace(t, {
    mutateScript: (src) =>
      src.replace(
        "ha.chi.neo.Stab2LHostTest\n",
        "ha.chi.neo.Stab2LHostTest\nha.chi.neo.NativeBlockCodecTest\n",
      ),
  });
  const r2 = runRegistryCheck(s2);
  assert.notEqual(r2.status, 0);
  assert.match(r2.stderr, /\[duplicate\]/);
  assert.match(r2.stderr, /TIER1_LOOP.*TIER2_LOOP/);
});

test("fails with non-zero exit when an unregistered .java test with main exists under android/tests/ha/", (t) => {
  const s = makeTempWorkspace(t, {
    extraFiles: {
      "ha/chi/neo/OrphanNewTest.java":
        "package ha.chi.neo;\npublic final class OrphanNewTest { public static void main(String[] args) {} }\n",
      "ha/chi/neo/ui/shell/OrphanNestedTest.java":
        "package ha.chi.neo.ui.shell;\npublic final class OrphanNestedTest { static public void main(String... args) {} }\n",
    },
  });
  const r = runRegistryCheck(s);
  assert.notEqual(r.status, 0);
  assert.match(r.stderr, /\[unregistered\]/);
  assert.match(r.stderr, /OrphanNewTest/);
  assert.match(r.stderr, /OrphanNestedTest/);
});

test("classifies stubs and non-main helper fixtures under stubs/fixtures without false positives", (t) => {
  const base = parseRegistrySummary(runRegistryCheck(REAL_SCRIPT).stdout);
  const s = makeTempWorkspace(t, {
    extraFiles: {
      "stub/android/os/FakeParcel.java":
        "package android.os;\npublic class FakeParcel { public static void main(String[] args) {} }\n",
      "ha/chi/neo/TestFixtureHelper.java": [
        "package ha.chi.neo;",
        "// public static void main(String[] args) {} inside line comment",
        "/* public static void main(String[] args) {} inside block comment */",
        'public final class TestFixtureHelper { static final String S = "public static void main(String[] args)"; }',
      ].join("\n"),
    },
  });
  const r = runRegistryCheck(s);
  assert.equal(r.status, 0, r.stderr);
  const after = parseRegistrySummary(r.stdout);
  assert.equal(after.tier1, base.tier1);
  assert.equal(after.tier2, base.tier2);
  assert.equal(after.stubs, base.stubs + 2);
  assert.equal(after.total, base.total + 2);
});
