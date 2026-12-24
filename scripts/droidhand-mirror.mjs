#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
// ─────────────────────────────────────────────────────────────────────
//  droidhand-mirror.mjs —— DroidHand 单向镜像交付校验与离线导出器（R-150 · Q3=A）
//
//  规则（Q3=A）：
//    - 主仓 tools/droidhand/ 为唯一写源；
//    - 独立仓仅接收完整子树镜像 PR（含文件模式 mode），严禁双写与手工分叉；
//    - 辅助 APK 独立发布，与主 App 构建/发布流严格解耦。
//
//  用法：
//    node scripts/droidhand-mirror.mjs --check [--root <dir>] [--json]
//    node scripts/droidhand-mirror.mjs --check --mirror-repo <dir> [--mirror-ref HEAD] [--mirror-subdir tools/droidhand]
//    node scripts/droidhand-mirror.mjs --export-tar <out.tar> [--root <dir>]
// ─────────────────────────────────────────────────────────────────────
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const DEFAULT_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const DEFAULT_MANIFEST_REL = "scripts/droidhand-mirror.json";
const PROTOCOL_CONTRACT_REL = "tools/droidhand/tests/contracts/protocol-v3.json";
const HEX40_RE = /^[0-9a-f]{40}$/;
const ISO_DATE_RE = /^\d{4}-\d{2}-\d{2}$/;

const MAIN_RELEASE_FORBIDDEN_RE = [
  /tools\/droidhand\/build-apk\.sh/,
  /DroidHand-(?:debug|release)\.apk/,
  /gradle\s+:app:assemble/,
];
const DROIDHAND_CI_FORBIDDEN_RE = [
  /HACHIMIA_RELEASE_KEY/,
  /\bapk-release\b/,
  /scripts\/release\.sh/,
  /scripts\/ship\.mjs/,
];

function runGit(repoDir, args, { allowFail = false, encoding = "utf8" } = {}) {
  try {
    return {
      ok: true,
      stdout: execFileSync("git", ["-C", repoDir, "-c", "core.quotePath=false", ...args], {
        encoding,
        stdio: ["ignore", "pipe", "pipe"],
        maxBuffer: 64 << 20,
      }),
    };
  } catch (err) {
    if (allowFail) {
      return {
        ok: false,
        status: err.status ?? 1,
        stdout: String(err.stdout || ""),
        stderr: String(err.stderr || err.message || ""),
      };
    }
    throw err;
  }
}

function stripShellOrYamlComments(src) {
  return String(src || "")
    .split(/\r?\n/)
    .filter((line) => !line.trimStart().startsWith("#"))
    .join("\n");
}

function stripJsComments(src) {
  return String(src || "").replace(/\/\*[\s\S]*?\*\/|\/\/[^\n]*/g, "");
}

/** 校验子树外单向镜像元数据与 Q3=A 政策约束 */
export function validateMirrorManifest(manifest) {
  const errors = [];
  if (!manifest || typeof manifest !== "object" || Array.isArray(manifest)) {
    return [{ kind: "invalid_manifest", message: "manifest must be a JSON object" }];
  }
  if (manifest.schemaVersion !== 1) {
    errors.push({ kind: "invalid_schema_version", expected: 1, actual: manifest.schemaVersion });
  }
  if (manifest.policy !== "Q3=A") {
    errors.push({ kind: "policy_violation", field: "policy", expected: "Q3=A", actual: manifest.policy });
  }
  if (manifest.writeSource !== "monorepo:tools/droidhand") {
    errors.push({ kind: "policy_violation", field: "writeSource", expected: "monorepo:tools/droidhand", actual: manifest.writeSource });
  }
  if (manifest.downstreamMode !== "full-subtree-mirror-pr-only") {
    errors.push({ kind: "policy_violation", field: "downstreamMode", expected: "full-subtree-mirror-pr-only", actual: manifest.downstreamMode });
  }
  if (manifest.dualWriteForbidden !== true) {
    errors.push({ kind: "policy_violation", field: "dualWriteForbidden", expected: true, actual: manifest.dualWriteForbidden });
  }
  if (manifest.subtreePath !== "tools/droidhand") {
    errors.push({ kind: "invalid_field", field: "subtreePath", expected: "tools/droidhand", actual: manifest.subtreePath });
  }
  if (typeof manifest.sourceCommit !== "string" || !HEX40_RE.test(manifest.sourceCommit)) {
    errors.push({ kind: "missing_or_invalid_field", field: "sourceCommit", message: "sourceCommit must be a 40-char lowercase git SHA" });
  }
  if (typeof manifest.sourceTree !== "string" || !HEX40_RE.test(manifest.sourceTree)) {
    errors.push({ kind: "missing_or_invalid_field", field: "sourceTree", message: "sourceTree must be a 40-char lowercase git tree hash" });
  }
  for (const reqStr of ["maintainer", "changeSummary"]) {
    if (typeof manifest[reqStr] !== "string" || !manifest[reqStr].trim()) {
      errors.push({ kind: "missing_required_field", field: reqStr });
    }
  }
  if (typeof manifest.syncedAt !== "string" || !ISO_DATE_RE.test(manifest.syncedAt)) {
    errors.push({ kind: "missing_or_invalid_field", field: "syncedAt", message: "syncedAt must match YYYY-MM-DD" });
  }
  if (!Array.isArray(manifest.executablePaths) || manifest.executablePaths.some((p) => typeof p !== "string" || !p.trim() || p.startsWith("/"))) {
    errors.push({ kind: "missing_or_invalid_field", field: "executablePaths" });
  } else {
    const sorted = [...new Set(manifest.executablePaths)].sort();
    if (JSON.stringify(sorted) !== JSON.stringify(manifest.executablePaths)) {
      errors.push({ kind: "unsorted_or_duplicate_field", field: "executablePaths", expected: sorted });
    }
  }

  const v = manifest.versions;
  if (!v || typeof v !== "object") {
    errors.push({ kind: "missing_required_field", field: "versions" });
  } else {
    if (!v.apkDefault || typeof v.apkDefault.versionName !== "string" || !v.apkDefault.versionName.trim()
      || !Number.isInteger(v.apkDefault.versionCode) || v.apkDefault.versionCode <= 0) {
      errors.push({ kind: "missing_or_invalid_field", field: "versions.apkDefault" });
    }
    if (typeof v.bridgeService !== "string" || !v.bridgeService.trim()) {
      errors.push({ kind: "missing_or_invalid_field", field: "versions.bridgeService" });
    }
    if (!v.mcpServer || typeof v.mcpServer.version !== "string" || !v.mcpServer.version.trim()
      || typeof v.mcpServer.mcpProtocol !== "string" || !v.mcpServer.mcpProtocol.trim()) {
      errors.push({ kind: "missing_or_invalid_field", field: "versions.mcpServer" });
    }
    if (!Number.isInteger(v.protocol) || v.protocol <= 0) {
      errors.push({ kind: "missing_or_invalid_field", field: "versions.protocol" });
    }
  }

  const rd = manifest.releaseDecoupling;
  if (!rd || typeof rd !== "object") {
    errors.push({ kind: "missing_required_field", field: "releaseDecoupling" });
  } else {
    if (rd.auxiliaryApkIndependentRelease !== true) {
      errors.push({ kind: "policy_violation", field: "releaseDecoupling.auxiliaryApkIndependentRelease", expected: true });
    }
    if (rd.auxiliaryApkCoupledInMainRelease !== false) {
      errors.push({ kind: "policy_violation", field: "releaseDecoupling.auxiliaryApkCoupledInMainRelease", expected: false });
    }
  }
  return errors;
}

/** 读取指定 git 仓库 ref/subdir 的精确 tree hash 与全量条目（含文件模式 mode） */
export function readGitTreeSnapshot(repoDir, ref = "HEAD", subdir = "tools/droidhand") {
  const cleanSubdir = String(subdir || "").replace(/^\/+|\/+$/g, "");
  const treeSpec = !cleanSubdir || cleanSubdir === "." ? `${ref}^{tree}` : `${ref}:${cleanSubdir}`;
  const rev = runGit(repoDir, ["rev-parse", "--verify", treeSpec], { allowFail: true });
  if (!rev.ok) {
    return { ok: false, error: "tree_not_found", treeSpec, detail: rev.stderr.trim() };
  }
  const treeHash = rev.stdout.trim();
  const ls = runGit(repoDir, ["ls-tree", "-r", "-z", treeHash], { allowFail: true });
  if (!ls.ok) {
    return { ok: false, error: "ls_tree_failed", treeHash, detail: ls.stderr.trim() };
  }
  const entries = new Map();
  for (const record of ls.stdout.split("\0")) {
    if (!record) continue;
    const tab = record.indexOf("\t");
    if (tab < 0) continue;
    const [mode, type, sha] = record.slice(0, tab).split(" ");
    const relPath = record.slice(tab + 1);
    entries.set(relPath, { mode, type, sha, path: relPath });
  }
  return { ok: true, treeHash, entries };
}

/** 逐文件对拍两棵 git tree（显式区分 mode_mismatch、content_mismatch、extra、missing） */
export function diffTreeSnapshots(upstreamSnap, mirrorSnap) {
  const diffs = [];
  const allPaths = new Set([...upstreamSnap.entries.keys(), ...mirrorSnap.entries.keys()]);
  for (const relPath of [...allPaths].sort()) {
    const up = upstreamSnap.entries.get(relPath);
    const mi = mirrorSnap.entries.get(relPath);
    if (up && !mi) {
      diffs.push({ kind: "missing_in_mirror", path: relPath, upstreamMode: up.mode, upstreamSha: up.sha });
      continue;
    }
    if (!up && mi) {
      diffs.push({ kind: "extra_in_mirror", path: relPath, mirrorMode: mi.mode, mirrorSha: mi.sha });
      continue;
    }
    if (up.mode !== mi.mode) {
      diffs.push({ kind: "mode_mismatch", path: relPath, upstreamMode: up.mode, mirrorMode: mi.mode, sameBlob: up.sha === mi.sha });
    }
    if (up.type !== mi.type || up.sha !== mi.sha) {
      diffs.push({ kind: "content_mismatch", path: relPath, upstreamSha: up.sha, mirrorSha: mi.sha });
    }
  }
  return {
    ok: diffs.length === 0 && upstreamSnap.treeHash === mirrorSnap.treeHash,
    treeMatch: upstreamSnap.treeHash === mirrorSnap.treeHash,
    upstreamTree: upstreamSnap.treeHash,
    mirrorTree: mirrorSnap.treeHash,
    diffs,
  };
}

/** 校验 manifest 四维版本矩阵与 protocol-v3.json 单一协议真源一致 */
export function verifyVersionMatrixParity(manifest, protocolContract) {
  const errors = [];
  const mv = manifest?.versions;
  const pv = protocolContract?.versions;
  if (!mv || !pv) {
    return [{ kind: "version_matrix_missing" }];
  }
  const checks = [
    ["apkDefault.versionName", pv.apk_default?.version_name, mv.apkDefault?.versionName],
    ["apkDefault.versionCode", pv.apk_default?.version_code, mv.apkDefault?.versionCode],
    ["bridgeService", pv.bridge_service?.version, mv.bridgeService],
    ["mcpServer.version", pv.mcp_server?.version, mv.mcpServer?.version],
    ["mcpServer.mcpProtocol", pv.mcp_server?.mcp_protocol, mv.mcpServer?.mcpProtocol],
    ["protocol", pv.protocol, mv.protocol],
  ];
  for (const [field, expected, actual] of checks) {
    if (expected !== actual) {
      errors.push({ kind: "version_matrix_mismatch", field, expected, actual });
    }
  }
  return errors;
}

/** 校验主 App 构建/发布流与 DroidHand 独立校验/发布解耦 */
export function verifyReleaseDecoupling(rootDir, manifest) {
  const errors = [];
  const rd = manifest?.releaseDecoupling || {};
  const mainWorkflowRel = rd.mainAppWorkflow || ".github/workflows/apk.yml";
  const droidhandWorkflowRel = rd.droidhandWorkflow || ".github/workflows/droidhand.yml";
  const mainScripts = Array.isArray(rd.mainReleaseScripts) ? rd.mainReleaseScripts : ["scripts/build.sh", "scripts/release.sh", "scripts/ship.mjs"];

  const mainWfPath = path.join(rootDir, mainWorkflowRel);
  if (!fs.existsSync(mainWfPath)) {
    errors.push({ kind: "missing_workflow", file: mainWorkflowRel });
  } else {
    const wfSrc = stripShellOrYamlComments(fs.readFileSync(mainWfPath, "utf8"));
    for (const re of MAIN_RELEASE_FORBIDDEN_RE) {
      if (re.test(wfSrc)) {
        errors.push({ kind: "release_coupling_violation", file: mainWorkflowRel, pattern: String(re) });
      }
    }
    if (!wfSrc.includes("tools/droidhand/**")) {
      errors.push({ kind: "workflow_decoupling_missing", file: mainWorkflowRel, expected: "tools/droidhand/** in paths-ignore" });
    }
  }

  for (const rel of mainScripts) {
    const full = path.join(rootDir, rel);
    if (!fs.existsSync(full)) continue;
    const raw = fs.readFileSync(full, "utf8");
    const cleaned = rel.endsWith(".mjs") ? stripJsComments(raw) : stripShellOrYamlComments(raw);
    for (const re of MAIN_RELEASE_FORBIDDEN_RE) {
      if (re.test(cleaned)) {
        errors.push({ kind: "release_coupling_violation", file: rel, pattern: String(re) });
      }
    }
  }

  const dhWfPath = path.join(rootDir, droidhandWorkflowRel);
  if (!fs.existsSync(dhWfPath)) {
    errors.push({ kind: "missing_workflow", file: droidhandWorkflowRel });
  } else {
    const dhWf = stripShellOrYamlComments(fs.readFileSync(dhWfPath, "utf8"));
    for (const re of DROIDHAND_CI_FORBIDDEN_RE) {
      if (re.test(dhWf)) {
        errors.push({ kind: "release_coupling_violation", file: droidhandWorkflowRel, pattern: String(re) });
      }
    }
    for (const mustHave of ["droidhand-lint.py", "protocol_v3_sync.py", "droidhand-mirror.mjs"]) {
      if (!dhWf.includes(mustHave)) {
        errors.push({ kind: "droidhand_workflow_missing_gate", file: droidhandWorkflowRel, expected: mustHave });
      }
    }
  }
  return errors;
}

/** 执行完整单向镜像校验（主仓元数据/tree/mode/版本/解耦 + 可选独立镜像仓对拍） */
export function verifyMirrorSync({
  root = DEFAULT_ROOT,
  manifestPath = null,
  manifest = null,
  ref = "HEAD",
  mirrorRepo = null,
  mirrorRef = "HEAD",
  mirrorSubdir = "tools/droidhand",
  mirrorBaseTree = null,
  allowLag = false,
  checkWorktree = true,
  checkDecoupling = true,
} = {}) {
  const absRoot = path.resolve(root);
  const resolvedManifestPath = manifestPath ? path.resolve(manifestPath) : path.join(absRoot, DEFAULT_MANIFEST_REL);
  const errors = [];
  const warnings = [];

  let data = manifest;
  if (!data) {
    if (!fs.existsSync(resolvedManifestPath)) {
      return { ok: false, errors: [{ kind: "missing_manifest", path: resolvedManifestPath }], warnings };
    }
    try {
      data = JSON.parse(fs.readFileSync(resolvedManifestPath, "utf8"));
    } catch (err) {
      return { ok: false, errors: [{ kind: "invalid_manifest_json", detail: String(err.message || err) }], warnings };
    }
  }

  errors.push(...validateMirrorManifest(data));

  const contractPath = path.join(absRoot, PROTOCOL_CONTRACT_REL);
  if (!fs.existsSync(contractPath)) {
    errors.push({ kind: "missing_protocol_contract", path: PROTOCOL_CONTRACT_REL });
  } else {
    const protocolContract = JSON.parse(fs.readFileSync(contractPath, "utf8"));
    errors.push(...verifyVersionMatrixParity(data, protocolContract));
  }

  const headSnap = readGitTreeSnapshot(absRoot, ref, data.subtreePath || "tools/droidhand");
  if (!headSnap.ok) {
    errors.push({ kind: "upstream_tree_unreadable", ...headSnap });
  }

  let sourceSnap = null;
  if (typeof data.sourceCommit === "string" && HEX40_RE.test(data.sourceCommit)) {
    const anc = runGit(absRoot, ["merge-base", "--is-ancestor", data.sourceCommit, ref], { allowFail: true });
    if (!anc.ok) {
      errors.push({ kind: "source_commit_not_ancestor", sourceCommit: data.sourceCommit, ref });
    }
    sourceSnap = readGitTreeSnapshot(absRoot, data.sourceCommit, data.subtreePath || "tools/droidhand");
    if (!sourceSnap.ok) {
      errors.push({ kind: "source_commit_tree_unreadable", sourceCommit: data.sourceCommit, ...sourceSnap });
    } else if (sourceSnap.treeHash !== data.sourceTree) {
      errors.push({ kind: "source_commit_tree_mismatch", expected: data.sourceTree, actual: sourceSnap.treeHash });
    }
  }

  if (headSnap.ok && typeof data.sourceTree === "string" && HEX40_RE.test(data.sourceTree)) {
    if (headSnap.treeHash !== data.sourceTree) {
      const lagDiff = sourceSnap?.ok ? diffTreeSnapshots(headSnap, sourceSnap).diffs : [];
      if (allowLag) {
        warnings.push({ kind: "upstream_ahead_of_mirror_record", recordedTree: data.sourceTree, headTree: headSnap.treeHash, changedFiles: lagDiff.length });
      } else {
        errors.push({ kind: "unrecorded_upstream_change", recordedTree: data.sourceTree, headTree: headSnap.treeHash, diffs: lagDiff });
      }
    }
    const actualExecs = [...headSnap.entries.values()]
      .filter((e) => e.mode === "100755")
      .map((e) => e.path)
      .sort();
    const expectedExecs = Array.isArray(data.executablePaths) ? [...data.executablePaths].sort() : [];
    if (JSON.stringify(actualExecs) !== JSON.stringify(expectedExecs)) {
      errors.push({ kind: "executable_mode_mismatch", expected: expectedExecs, actual: actualExecs });
    }
    const symlinks = [...headSnap.entries.values()].filter((e) => e.mode === "120000").map((e) => e.path);
    if (symlinks.length > 0) {
      errors.push({ kind: "forbidden_symlink_in_subtree", paths: symlinks });
    }
  }

  if (checkWorktree && headSnap.ok) {
    const wt = runGit(absRoot, ["status", "--porcelain", "--", data.subtreePath || "tools/droidhand"], { allowFail: true });
    if (wt.ok && wt.stdout.trim()) {
      errors.push({ kind: "dirty_upstream_worktree", entries: wt.stdout.trim().split(/\r?\n/) });
    }
  }

  if (checkDecoupling) {
    errors.push(...verifyReleaseDecoupling(absRoot, data));
  }

  let mirrorResult = null;
  if (mirrorRepo) {
    const absMirror = path.resolve(mirrorRepo);
    const targetUpstream = sourceSnap?.ok ? sourceSnap : headSnap;
    const mirrorSnap = readGitTreeSnapshot(absMirror, mirrorRef, mirrorSubdir);
    if (!mirrorSnap.ok) {
      errors.push({ kind: "mirror_tree_unreadable", mirrorRepo: absMirror, ...mirrorSnap });
    } else if (targetUpstream?.ok) {
      const mwt = runGit(
        absMirror,
        mirrorSubdir && mirrorSubdir !== "." ? ["status", "--porcelain", "--", mirrorSubdir] : ["status", "--porcelain"],
        { allowFail: true },
      );
      if (mwt.ok && mwt.stdout.trim()) {
        errors.push({ kind: "mirror_dirty_worktree", mirrorRepo: absMirror, entries: mwt.stdout.trim().split(/\r?\n/) });
      }
      const treeDiff = diffTreeSnapshots(targetUpstream, mirrorSnap);
      mirrorResult = treeDiff;
      if (!treeDiff.ok) {
        if (mirrorBaseTree && mirrorSnap.treeHash !== mirrorBaseTree && mirrorSnap.treeHash !== targetUpstream.treeHash) {
          errors.push({
            kind: "downstream_divergence",
            baseTree: mirrorBaseTree,
            upstreamTree: targetUpstream.treeHash,
            mirrorTree: mirrorSnap.treeHash,
            message: "Mirror repo diverged from recorded baseTree (forbidden dual-write or manual edit); replay or discard downstream edits before mirroring.",
          });
        }
        errors.push({
          kind: "mirror_tree_mismatch",
          upstreamTree: targetUpstream.treeHash,
          mirrorTree: mirrorSnap.treeHash,
          diffCount: treeDiff.diffs.length,
        });
        errors.push(...treeDiff.diffs);
      }
    }
  }

  return {
    ok: errors.length === 0,
    policy: data.policy,
    sourceCommit: data.sourceCommit,
    sourceTree: data.sourceTree,
    headTree: headSnap.ok ? headSnap.treeHash : null,
    fileCount: headSnap.ok ? headSnap.entries.size : 0,
    executableCount: Array.isArray(data.executablePaths) ? data.executablePaths.length : 0,
    mirror: mirrorResult,
    warnings,
    errors,
  };
}

/** 仅从已校验的上游提交导出纯净跟踪子树 tar 包（含精确文件模式，不含忽略构建产物） */
export function exportMirrorArchive({ root = DEFAULT_ROOT, manifestPath = null, outPath }) {
  if (!outPath) {
    throw new Error("exportMirrorArchive requires outPath");
  }
  const check = verifyMirrorSync({ root, manifestPath, checkDecoupling: false });
  if (!check.ok) {
    return { ok: false, errors: check.errors };
  }
  const absOut = path.resolve(outPath);
  fs.mkdirSync(path.dirname(absOut), { recursive: true });
  runGit(path.resolve(root), ["archive", "--format=tar", `--output=${absOut}`, `${check.sourceCommit}:tools/droidhand`]);
  return { ok: true, outPath: absOut, sourceCommit: check.sourceCommit, sourceTree: check.sourceTree, fileCount: check.fileCount };
}

function parseCliArgs(argv) {
  const opts = {
    root: DEFAULT_ROOT,
    manifestPath: null,
    ref: "HEAD",
    mirrorRepo: null,
    mirrorRef: "HEAD",
    mirrorSubdir: "tools/droidhand",
    mirrorBaseTree: null,
    exportTar: null,
    allowLag: false,
    checkWorktree: true,
    json: false,
  };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--check") continue;
    else if (a === "--root" && argv[i + 1]) opts.root = argv[++i];
    else if (a === "--manifest" && argv[i + 1]) opts.manifestPath = argv[++i];
    else if (a === "--ref" && argv[i + 1]) opts.ref = argv[++i];
    else if (a === "--mirror-repo" && argv[i + 1]) opts.mirrorRepo = argv[++i];
    else if (a === "--mirror-ref" && argv[i + 1]) opts.mirrorRef = argv[++i];
    else if (a === "--mirror-subdir" && argv[i + 1]) opts.mirrorSubdir = argv[++i];
    else if (a === "--mirror-base-tree" && argv[i + 1]) opts.mirrorBaseTree = argv[++i];
    else if (a === "--export-tar" && argv[i + 1]) opts.exportTar = argv[++i];
    else if (a === "--allow-lag") opts.allowLag = true;
    else if (a === "--no-worktree-check") opts.checkWorktree = false;
    else if (a === "--json") opts.json = true;
    else if (a === "--help" || a === "-h") {
      console.log("Usage: node scripts/droidhand-mirror.mjs --check [--root <dir>] [--mirror-repo <dir>] [--export-tar <file>] [--json]");
      process.exit(0);
    } else {
      console.error(`Unknown argument: ${a}`);
      process.exit(2);
    }
  }
  return opts;
}

function main() {
  const opts = parseCliArgs(process.argv.slice(2));
  if (opts.exportTar) {
    const res = exportMirrorArchive({ root: opts.root, manifestPath: opts.manifestPath, outPath: opts.exportTar });
    if (opts.json) console.log(JSON.stringify(res, null, 2));
    else if (res.ok) console.log(`PASS droidhand-mirror export (${res.fileCount} files, tree=${res.sourceTree.slice(0, 12)}) -> ${res.outPath}`);
    else {
      for (const e of res.errors) console.error(`FAIL [${e.kind}] ${JSON.stringify(e)}`);
    }
    process.exit(res.ok ? 0 : 1);
  }
  const report = verifyMirrorSync(opts);
  if (opts.json) {
    console.log(JSON.stringify(report, null, 2));
  } else {
    for (const w of report.warnings) console.warn(`WARN [${w.kind}] ${JSON.stringify(w)}`);
    for (const e of report.errors) console.error(`FAIL [${e.kind}] ${JSON.stringify(e)}`);
    const status = report.ok ? "PASS" : "FAIL";
    console.log(
      `${status} droidhand-mirror (${report.policy || "?"}, files=${report.fileCount}, exec=${report.executableCount}, tree=${String(report.headTree || "").slice(0, 12)}, errors=${report.errors.length})`,
    );
  }
  process.exit(report.ok ? 0 : 1);
}

if (process.argv[1] && fs.realpathSync(process.argv[1]) === fs.realpathSync(fileURLToPath(import.meta.url))) {
  main();
}
