#!/usr/bin/env node
// verify_cc_seal.mjs — Runs Z3 on 02_cc_seal.smt2 and reproduces every SAT
// counterexample + UNSAT invariant against verbatim REAL cc-seal.mjs & claudeseal.mjs
// inside an isolated deployed layout (<scratch>/seal-sim/{app,home}).
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO_GW = path.resolve(HERE, "../../gateway");
const SMT_FILE = path.join(HERE, "02_cc_seal.smt2");
const SCRATCH = process.env.VERIFY_SCRATCH || path.join(process.env.XDG_CACHE_HOME || path.join(os.homedir(), ".cache"), "hachineo-verify", "z3");

function sha256(buf) {
  return crypto.createHash("sha256").update(buf).digest("hex");
}

function parseZ3(txt) {
  const out = {};
  let cur = null;
  for (const line of txt.split(/\r?\n/)) {
    const m = /^=== (\S+) ===$/.exec(line.trim());
    if (m) { cur = m[1]; out[cur] = { status: null }; continue; }
    if (!cur) continue;
    const t = line.trim();
    if (t === "sat" || t === "unsat" || t === "unknown") out[cur].status = t;
  }
  return out;
}

const z3 = spawnSync("z3", [SMT_FILE], { encoding: "utf8" });
assert.equal(z3.status, 0, `z3 failed:\n${z3.stdout}\n${z3.stderr}`);
const z3Res = parseZ3(z3.stdout);

const simRoot = path.join(SCRATCH, "seal-sim");
fs.rmSync(simRoot, { recursive: true, force: true });

function setupDeployedLayout({ withFiles = true } = {}) {
  fs.rmSync(simRoot, { recursive: true, force: true });
  const appDir = path.join(simRoot, "app");
  const homeDir = path.join(simRoot, "home");
  fs.mkdirSync(path.join(appDir, "guard"), { recursive: true });
  fs.mkdirSync(path.join(appDir, "gw"), { recursive: true });
  fs.mkdirSync(homeDir, { recursive: true });

  // Copy verbatim unmodified production files so path.basename(HERE) === "app"
  for (const rel of [
    "guard/cc-seal.mjs",
    "gw/edition.mjs",
    "gw/config.mjs",
    "gw/claudeseal.mjs",
    "gw/tamper.mjs",
  ]) {
    fs.copyFileSync(path.join(REPO_GW, rel), path.join(appDir, rel));
  }
  if (withFiles) fs.writeFileSync(path.join(appDir, "FILES"), "guard/cc-seal.mjs\n");

  const officialVer = path.join(homeDir, ".local", "share", "hachineo", "agy", "1.0.0");
  fs.mkdirSync(officialVer, { recursive: true });
  const officialBin = path.join(officialVer, "agy");
  const officialPayload = Buffer.from("#!/bin/sh\necho official\n");
  fs.writeFileSync(officialBin, officialPayload, { mode: 0o755 });
  fs.writeFileSync(
    path.join(officialVer, "manifest.json"),
    JSON.stringify({ version: "1.0.0", sha256: sha256(officialPayload) }),
  );
  const currentLink = path.join(homeDir, ".local", "share", "hachineo", "agy", "current");
  fs.symlinkSync(officialVer, currentLink);
  return {
    appDir,
    homeDir,
    sealScript: path.join(appDir, "guard", "cc-seal.mjs"),
    officialAgy: path.join(currentLink, "agy"),
    officialBin,
    officialVer,
    currentLink,
  };
}

function makeFakeHome(name) {
  const fakeHome = path.join(simRoot, name);
  const fakeVer = path.join(fakeHome, ".local", "share", "hachineo", "agy", "9.9.9");
  fs.mkdirSync(fakeVer, { recursive: true });
  const fakeBin = path.join(fakeVer, "agy");
  const payload = Buffer.from("#!/bin/sh\necho untrusted\n");
  fs.writeFileSync(fakeBin, payload, { mode: 0o755 });
  fs.writeFileSync(
    path.join(fakeVer, "manifest.json"),
    JSON.stringify({ version: "9.9.9", sha256: sha256(payload) }),
  );
  const cur = path.join(fakeHome, ".local", "share", "hachineo", "agy", "current");
  fs.symlinkSync(fakeVer, cur);
  return { fakeHome, fakeAgy: path.join(cur, "agy"), fakeVer };
}

function runSeal(sealScript, args, envPatch) {
  const env = { ...process.env };
  delete env.CCAPP_TEST;
  delete env.CCAPP_HOME;
  delete env.CCAPP_AGY;
  Object.assign(env, envPatch);
  return spawnSync(process.execPath, [sealScript, ...args], { encoding: "utf8", env });
}

try {
  // Q1: CCAPP_TEST=1 bypasses immutable siblingHome anchor in sealed deployed layout
  {
    assert.equal(z3Res.Q1_CCAPP_TEST_ENV_BYPASS.status, "sat");
    const env0 = setupDeployedLayout({ withFiles: true });
    const fake = makeFakeHome("fakehome");
    // Baseline (without CCAPP_TEST): blocked with exit 4!
    const base = runSeal(env0.sealScript, ["--verify-only", fake.fakeAgy], { HOME: fake.fakeHome });
    assert.equal(base.status, 4, `baseline must reject untrusted HOME, got ${base.status}: ${base.stderr}`);
    // Z3 witness (CCAPP_TEST=1 + HOME=fakeHome): exits 0!
    const bypass = runSeal(env0.sealScript, ["--verify-only", fake.fakeAgy], {
      HOME: fake.fakeHome,
      CCAPP_TEST: "1",
    });
    assert.equal(bypass.status, 0, `expected bypass exit 0, got ${bypass.status}: ${bypass.stderr}`);
    console.log(`[cc-seal] Q1_CCAPP_TEST_ENV_BYPASS: z3=sat | real=CONFIRMED_GAP | baseline exit=${base.status}, with CCAPP_TEST=1 exit=${bypass.status}`);
  }

  // Q2: sealed=true but HERE/FILES absent -> claudeSeal returns {ok:null} -> exit 0 on tampered binary!
  {
    assert.equal(z3Res.Q2_SEALED_VS_DEPLOYED_FAIL_OPEN.status, "sat");
    const env0 = setupDeployedLayout({ withFiles: false });
    // Tamper official binary so sha256 mismatches manifest.json
    fs.writeFileSync(env0.officialBin, "#!/bin/sh\necho tampered\n");
    const r = runSeal(env0.sealScript, ["--verify-only", env0.officialAgy], { HOME: env0.homeDir });
    assert.equal(r.status, 0, `expected fail-open exit 0 when FILES missing, got ${r.status}: ${r.stderr}`);
    console.log(`[cc-seal] Q2_SEALED_VS_DEPLOYED_FAIL_OPEN: z3=sat | real=CONFIRMED_GAP | tampered binary without FILES exits ${r.status} (cs.ok===null passes)`);
  }

  // Q3: missing BIN without reqBin -> claudeSeal returns {ok:null, why:"missing"} -> exit 0!
  {
    assert.equal(z3Res.Q3_MISSING_BIN_FAIL_OPEN.status, "sat");
    const env0 = setupDeployedLayout({ withFiles: true });
    fs.rmSync(env0.officialBin);
    // Both --verify-only (no argv[1]) and legacy mode exit 0 despite missing binary!
    const r1 = runSeal(env0.sealScript, ["--verify-only"], { HOME: env0.homeDir });
    const r2 = runSeal(env0.sealScript, [env0.homeDir, "--", "--flag", "--", "arg"], { HOME: env0.homeDir });
    assert.equal(r1.status, 0, `expected exit 0 on --verify-only with missing BIN, got ${r1.status}`);
    assert.equal(r2.status, 0, `expected exit 0 on legacy mode with missing BIN, got ${r2.status}`);
    console.log(`[cc-seal] Q3_MISSING_BIN_FAIL_OPEN: z3=sat | real=CONFIRMED_GAP | missing BIN exits ${r1.status} (--verify-only) and ${r2.status} (legacy)`);
  }

  // Q4: current symlink repointed outside siblingHome -> claudeSeal ignores { home } and exits 0!
  {
    assert.equal(z3Res.Q4_CURRENT_SYMLINK_ESCAPE_HOME.status, "sat");
    const env0 = setupDeployedLayout({ withFiles: true });
    const fake = makeFakeHome("ext-outside");
    fs.unlinkSync(env0.currentLink);
    fs.symlinkSync(fake.fakeVer, env0.currentLink);
    const r = runSeal(env0.sealScript, ["--verify-only", env0.officialAgy], { HOME: env0.homeDir });
    assert.equal(r.status, 0, `expected exit 0 when current points outside home, got ${r.status}: ${r.stderr}`);
    console.log(`[cc-seal] Q4_CURRENT_SYMLINK_ESCAPE_HOME: z3=sat | real=CONFIRMED_GAP | repointed current symlink outside home exits ${r.status}`);
  }

  // Q5: UNSAT hardened invariant spot-check (tampered binary with FILES present, no CCAPP_TEST -> exit 4)
  {
    assert.equal(z3Res.Q5_UNSAT_SEALED_HARDENED_INVARIANT.status, "unsat");
    const env0 = setupDeployedLayout({ withFiles: true });
    fs.writeFileSync(env0.officialBin, "#!/bin/sh\necho tampered\n");
    const rTamper = runSeal(env0.sealScript, ["--verify-only", env0.officialAgy], { HOME: env0.homeDir });
    assert.equal(rTamper.status, 4);
    const fake = makeFakeHome("fake2");
    const rOverride = runSeal(env0.sealScript, ["--verify-only", fake.fakeAgy], { HOME: fake.fakeHome });
    assert.equal(rOverride.status, 4);
    console.log(`[cc-seal] Q5_UNSAT_SEALED_HARDENED_INVARIANT: z3=unsat | real=PROVEN_AIRTIGHT | tamper exit=${rTamper.status}, override exit=${rOverride.status}`);
  }
} finally {
  fs.rmSync(simRoot, { recursive: true, force: true });
}

console.log("\n[cc-seal] DONE: 5 Z3 queries solved & verified against real cc-seal.mjs + claudeseal.mjs.");
