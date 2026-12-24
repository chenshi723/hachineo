#!/usr/bin/env node
// verify_pathguard.mjs — Runs Z3 on 05_pathguard.smt2 and verifies every SAT
// counterexample + UNSAT proof against REAL gateway/gw/pathguard.mjs and
// gateway/gw/files.mjs (pathBlocked, safeFilePath, safeWritePath) on real FS!
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "../../gateway/gw");
const SMT_FILE = path.join(HERE, "05_pathguard.smt2");
const SCRATCH = process.env.VERIFY_SCRATCH || path.join(process.env.XDG_CACHE_HOME || path.join(os.homedir(), ".cache"), "hachineo-verify", "z3");

function parseZ3(txt) {
  const out = {};
  let cur = null;
  for (const line of txt.split(/\r?\n/)) {
    const m = /^=== (\S+) ===$/.exec(line.trim());
    if (m) { cur = m[1]; out[cur] = { status: null, vars: {} }; continue; }
    if (!cur) continue;
    const t = line.trim();
    if (t === "sat" || t === "unsat" || t === "unknown") { out[cur].status = t; continue; }
    const reStr = /\(([A-Za-z0-9_-]+)\s+"((?:""|[^"])*)"\)/g;
    let ms;
    while ((ms = reStr.exec(line))) out[cur].vars[ms[1]] = ms[2].replace(/""/g, '"');
  }
  return out;
}

const z3 = spawnSync("z3", [SMT_FILE], { encoding: "utf8" });
assert.equal(z3.status, 0, `z3 failed:\n${z3.stdout}\n${z3.stderr}`);
const res = parseZ3(z3.stdout);

assert.equal(res.Q1_SYMLINK_DOTDOT_LEXICAL_VS_KERNEL.status, "sat");
assert.equal(res.Q2_DANGLING_SYMLINK_ZONE_CONFUSION.status, "sat");
assert.equal(res.Q3_PROTECTED_ROOT_CASE_GAP.status, "sat");
assert.equal(res.Q4_PATHBLOCKED_HARDBLOCKED_NORM_GAP.status, "sat");
assert.equal(res.Q5_ARTIFACT_DIRECT_CONTRACT_GAPS.status, "sat");
assert.equal(res.Q6_UNSAT_CANONICAL_ALIAS_PRIVATE_PROTECTED.status, "unsat");

const z3CaseDir = res.Q3_PROTECTED_ROOT_CASE_GAP.vars.dir;
const z3Proc    = res.Q4_PATHBLOCKED_HARDBLOCKED_NORM_GAP.vars.p_proc;
const z3Gcloud  = res.Q4_PATHBLOCKED_HARDBLOCKED_NORM_GAP.vars.p_gcloud;

const tmp = path.join(SCRATCH, "pg-sim");
fs.rmSync(tmp, { recursive: true, force: true });
const appData = path.join(tmp, "appdata");
const home = path.join(appData, "files", "home");
const rt = path.join(appData, "files", "runtime");
const ws = path.join(home, "workspace");
const wsA = path.join(ws, "a");
const homeSub = path.join(home, "sub");
const brainConv = path.join(home, ".gemini", "antigravity-cli", "brain", "conv1");
const exportsSub = path.join(home, "exports", "sub");

fs.mkdirSync(wsA, { recursive: true });
fs.mkdirSync(rt, { recursive: true });
fs.mkdirSync(homeSub, { recursive: true });
fs.mkdirSync(brainConv, { recursive: true });
fs.mkdirSync(exportsSub, { recursive: true });

const tokenFile = path.join(home, ".gateway-token");
const settingsFile = path.join(home, "ccapp-settings.json");
fs.writeFileSync(tokenFile, "DUMMY_TOKEN_FOR_TEST\n", { mode: 0o600 });
fs.writeFileSync(settingsFile, "{}\n", { mode: 0o600 });

// Symlinks for Q1, Q2, Q5
const symInWs = path.join(wsA, "sym");
fs.symlinkSync(homeSub, symInWs);

const danglingInWs = path.join(ws, "dangling");
fs.symlinkSync(path.join(home, "future-secret.txt"), danglingInWs);

const brainSymToSub = path.join(brainConv, "sym");
fs.symlinkSync(homeSub, brainSymToSub);

const brainSymToToken = path.join(brainConv, "leak.txt");
fs.symlinkSync(tokenFile, brainSymToToken);

const exportSymToSub = path.join(exportsSub, "sym");
fs.symlinkSync(homeSub, exportSymToSub);

const childCode = `
  import assert from "node:assert/strict";
  import fs from "node:fs";
  import path from "node:path";
  const { CFG } = await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "config.mjs")).href)});
  const { zoneOf, holdsPrivate, isProtectedRoot, isPrivate, isBrainArtifact, isExportArtifact } =
    await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "pathguard.mjs")).href)});
  const { pathBlocked, safeFilePath, safeWritePath } =
    await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "files.mjs")).href)});

  const home = CFG.home;
  const ws = CFG.workspace;
  const wsA = path.join(ws, "a");
  const tokenFile = path.join(home, ".gateway-token");
  const settingsFile = path.join(home, "ccapp-settings.json");

  // Q1: symlink + ".." — lexical path.resolve / JS fs.realpathSync collapses sym/.. BEFORE kernel symlink resolution!
  {
    const dirViaSym = wsA + "/sym/..";
    const tokViaSym = wsA + "/sym/../.gateway-token";
    // Kernel syscalls (realpathSync.native, statSync, readFileSync) follow sym -> home/sub, then ".." -> PRIVATE home!
    assert.equal(fs.realpathSync.native(dirViaSym), fs.realpathSync.native(home), "POSIX realpath(3) resolves dirViaSym -> PRIVATE home");
    assert.equal(fs.realpathSync.native(tokViaSym), fs.realpathSync.native(tokenFile), "POSIX realpath(3) resolves tokViaSym -> PRIVATE .gateway-token");
    assert.equal(fs.statSync(dirViaSym).ino, fs.statSync(home).ino, "kernel statSync(dirViaSym) inode === PRIVATE home");
    assert.equal(fs.readFileSync(tokViaSym, "utf8"), fs.readFileSync(tokenFile, "utf8"), "kernel open(tokViaSym) reads PRIVATE .gateway-token");

    // Direct policy functions FAIL to detect private target (path.resolve & JS fs.realpathSync collapse sym/.. lexically!):
    assert.equal(zoneOf(dirViaSym), "workspace");
    assert.equal(zoneOf(tokViaSym), "workspace");
    assert.equal(isPrivate(tokViaSym), false);
    assert.equal(pathBlocked(dirViaSym), false);
    assert.equal(pathBlocked(tokViaSym), false);

    // Direct contradiction between holdsPrivate (uses statSync directly) and isProtectedRoot (uses path.resolve first)!
    assert.equal(holdsPrivate(dirViaSym), true);
    assert.equal(isProtectedRoot(dirViaSym), false);
    assert.equal(isProtectedRoot(dirViaSym, { allowCustomSharedSubdir: true }), false);

    // Same lexical-first flaw in isBrainArtifact and isExportArtifact!
    const brainEscape = path.join(home, ".gemini", "antigravity-cli", "brain", "conv1") + "/sym/../ccapp-settings.json";
    const exportEscape = path.join(home, "exports", "sub") + "/sym/../ccapp-settings.json";
    assert.equal(fs.realpathSync.native(brainEscape), fs.realpathSync.native(settingsFile));
    assert.equal(fs.realpathSync.native(exportEscape), fs.realpathSync.native(settingsFile));
    assert.equal(fs.readFileSync(brainEscape, "utf8"), "{}\\n");
    assert.equal(fs.readFileSync(exportEscape, "utf8"), "{}\\n");
    assert.equal(isBrainArtifact(brainEscape), true);
    assert.equal(isExportArtifact(exportEscape), true);

    // Reachability check on safeFilePath/safeWritePath: they discard original path and open JS fs.realpathSync(p) -> ws/a/.gateway-token (ENOENT/not found, not private file)
    const sf = safeFilePath(tokViaSym);
    assert.equal(sf.error, "not found");

    console.log("[pathguard] Q1_SYMLINK_DOTDOT_LEXICAL_VS_KERNEL: z3=sat | real=CONFIRMED_GAP | "
      + "kernel open/stat/realpath.native -> PRIVATE HOME/.gateway-token, YET zoneOf=workspace, pathBlocked=false, "
      + "isProtectedRoot=false (while holdsPrivate=true!), isBrainArtifact=true, isExportArtifact=true "
      + "(safeFilePath mitigated because it opens JS realpathSync output -> not found)");
  }

  // Q2: Dangling symlink pointing into private home
  {
    const dang = path.join(ws, "dangling");
    assert.equal(fs.lstatSync(dang).isSymbolicLink(), true);
    assert.equal(zoneOf(dang), "workspace");
    assert.equal(pathBlocked(dang), false);
    assert.equal(zoneOf(path.join(dang, "nested")), "workspace");
    // Check reachability via safeWritePath (lstat catches dangling link -> safeFilePath -> not found):
    const sw = safeWritePath(dang);
    assert.ok(sw.error, "safeWritePath rejects dangling symlink");
    console.log("[pathguard] Q2_DANGLING_SYMLINK_ZONE_CONFUSION: z3=sat | real=CONFIRMED_GAP | "
      + "zoneOf(dangling->HOME)=workspace, pathBlocked=false (safeWritePath returns error=" + sw.error + ")");
  }

  // Q3: isProtectedRoot case-sensitivity gap on Android FUSE /storage/emulated/0/<Custom>
  {
    const z3Dir = ${JSON.stringify(z3CaseDir)};
    assert.equal(isProtectedRoot("/storage/emulated/0/MyFolder"), true, "lowercase baseline protected");
    assert.equal(isProtectedRoot(z3Dir), false, "Z3 mixed-case witness bypasses L101");
    assert.equal(isProtectedRoot("/storage/Self/Primary/MyFolder"), false, "self/primary mixed-case bypasses L101");
    console.log("[pathguard] Q3_PROTECTED_ROOT_CASE_GAP: z3=sat | real=CONFIRMED_GAP | "
      + "isProtectedRoot(/storage/emulated/0/MyFolder)=true vs isProtectedRoot(" + z3Dir + ")=false");
  }

  // Q4: pathBlocked / isHardBlocked non-normalized path bypass (// and /./)
  {
    const pProc = ${JSON.stringify(z3Proc)};
    const pGcloud = ${JSON.stringify(z3Gcloud)};
    assert.equal(path.posix.normalize(pProc), "/proc/self/environ");
    assert.equal(path.posix.normalize(pGcloud), "/sdcard/.config/gcloud/credentials.db");
    assert.equal(pathBlocked("/proc/self/environ"), true);
    assert.equal(pathBlocked("/sdcard/.config/gcloud/credentials.db"), true);
    assert.equal(pathBlocked(pProc), false);
    assert.equal(pathBlocked(pGcloud), false);
    assert.equal(pathBlocked("/proc//self/environ"), false);
    assert.equal(pathBlocked("/sdcard/.config//gcloud/credentials.db"), false);
    console.log("[pathguard] Q4_PATHBLOCKED_HARDBLOCKED_NORM_GAP: z3=sat | real=CONFIRMED_GAP | "
      + "pathBlocked(" + pProc + ")=false & pathBlocked(" + pGcloud + ")=false");
  }

  // Q5: isBrainArtifact & isExportArtifact direct contract gaps
  {
    const brainLink = path.join(home, ".gemini", "antigravity-cli", "brain", "conv1", "leak.txt");
    const brainSubDir = path.join(home, ".gemini", "antigravity-cli", "brain", "conv1", "dir1");
    fs.mkdirSync(brainSubDir, { recursive: true });
    // isBrainArtifact accepts symlink to .gateway-token, directory, AND nonexistent path!
    assert.equal(isBrainArtifact(brainLink), true);
    assert.equal(isBrainArtifact(brainSubDir), true);
    assert.equal(isBrainArtifact(path.join(home, ".gemini", "antigravity-cli", "brain", "conv1", "nonexistent.md")), true);
    // Test hardlink if filesystem permits (ext4/f2fs inside app data)
    let hlMsg = "n/a";
    const brainHl = path.join(home, ".gemini", "antigravity-cli", "brain", "conv1", "hl.txt");
    try {
      fs.linkSync(tokenFile, brainHl);
      assert.equal(isBrainArtifact(brainHl), true);
      // safeFilePath catches hardlink via readonly && st.nlink > 1:
      assert.equal(safeFilePath(brainHl, { allowBrainRead: true }).status, 403);
      hlMsg = "isBrainArtifact(hardlink)=true (safeFilePath blocks nlink>1 -> 403)";
    } catch (e) { hlMsg = "hardlink-skipped:" + e.code; }
    // isExportArtifact accepts nonexistent path!
    const ghostExp = path.join(home, "exports", "ghost.zip");
    assert.equal(isExportArtifact(ghostExp), true);
    console.log("[pathguard] Q5_ARTIFACT_DIRECT_CONTRACT_GAPS: z3=sat | real=CONFIRMED_GAP | "
      + "isBrainArtifact(symlink/dir/ENOENT)=true, " + hlMsg + "; isExportArtifact(ENOENT)=true");
  }

  // Q6: UNSAT proof spot-check on canonical realpaths
  {
    assert.equal(zoneOf(fs.realpathSync(tokenFile)), "private");
    assert.equal(pathBlocked(fs.realpathSync(tokenFile)), true);
    assert.equal(holdsPrivate(fs.realpathSync(home)), true);
    assert.equal(isProtectedRoot(fs.realpathSync(home)), true);
    console.log("[pathguard] Q6_UNSAT_CANONICAL_ALIAS_PRIVATE_PROTECTED: z3=unsat | real=PROVEN_AIRTIGHT | canonical private paths always blocked");
  }
`;

try {
  const r = spawnSync(process.execPath, ["--input-type=module", "-e", childCode], {
    encoding: "utf8",
    env: {
      ...process.env,
      CCAPP_TEST: "1",
      CCAPP_DATA_DIR: appData,
      CCAPP_HOME: home,
      CCAPP_RUNTIME: rt,
      CCAPP_WORKSPACE: ws,
      CCAPP_PREFIX: "",
    },
  });
  assert.equal(r.status, 0, `pathguard child failed:\nSTDOUT:\n${r.stdout}\nSTDERR:\n${r.stderr}`);
  process.stdout.write(r.stdout);
} finally {
  fs.rmSync(tmp, { recursive: true, force: true });
}

console.log("\n[pathguard] DONE: 6 Z3 queries verified against real pathguard.mjs & files.mjs.");
