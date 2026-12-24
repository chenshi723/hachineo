// SPDX-License-Identifier: Apache-2.0
// R-150（Q3=A）：DroidHand 单向镜像交付元数据、git tree/mode 对拍、分叉拒收与发布解耦离线单测
import { test } from "node:test";
import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import {
  diffTreeSnapshots,
  exportMirrorArchive,
  readGitTreeSnapshot,
  validateMirrorManifest,
  verifyMirrorSync,
  verifyReleaseDecoupling,
  verifyVersionMatrixParity,
} from "./droidhand-mirror.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "..");
const CLI_SCRIPT = path.join(HERE, "droidhand-mirror.mjs");
const REAL_MANIFEST = JSON.parse(fs.readFileSync(path.join(HERE, "droidhand-mirror.json"), "utf8"));
const REAL_CONTRACT = JSON.parse(
  fs.readFileSync(path.join(REPO, "tools/droidhand/tests/contracts/protocol-v3.json"), "utf8"),
);

function git(dir, args) {
  return execFileSync("git", ["-C", dir, "-c", "core.quotePath=false", ...args], {
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
  }).trim();
}

function initGitRepo(dir) {
  fs.mkdirSync(dir, { recursive: true });
  git(dir, ["init", "-q"]);
  git(dir, ["config", "user.name", "Mirror Tester"]);
  git(dir, ["config", "user.email", "mirror@example.invalid"]);
}

function writeFile(root, rel, content, mode = 0o644) {
  const full = path.join(root, rel);
  fs.mkdirSync(path.dirname(full), { recursive: true });
  fs.writeFileSync(full, content, "utf8");
  fs.chmodSync(full, mode);
}

function makeSyntheticWorkspace(tmpRoot) {
  const upstream = path.join(tmpRoot, "upstream");
  const mirror = path.join(tmpRoot, "mirror");
  initGitRepo(upstream);
  initGitRepo(mirror);

  const subtreeFiles = [
    ["tools/droidhand/build-apk.sh", "#!/usr/bin/env bash\necho ok\n", 0o755],
    ["tools/droidhand/droidhand.py", "#!/usr/bin/env python3\nprint('ok')\n", 0o755],
    ["tools/droidhand/README.md", "# DroidHand Synthetic\n", 0o644],
    ["tools/droidhand/tests/contracts/protocol-v3.json", JSON.stringify(REAL_CONTRACT, null, 2) + "\n", 0o644],
  ];
  for (const [rel, body, mode] of subtreeFiles) {
    writeFile(upstream, rel, body, mode);
    writeFile(mirror, rel, body, mode);
  }

  writeFile(
    upstream,
    ".github/workflows/apk.yml",
    'name: apk\non:\n  push:\n    paths-ignore: ["docs/**", "tools/droidhand/**", "scripts/droidhand-mirror.*", ".github/workflows/droidhand.yml"]\n',
  );
  writeFile(
    upstream,
    ".github/workflows/droidhand.yml",
    "name: droidhand\njobs:\n  check:\n    steps:\n      - run: python3 -B tools/droidhand/toolchain/droidhand-lint.py --check\n      - run: python3 -B tools/droidhand/toolchain/protocol_v3_sync.py --check\n      - run: node scripts/droidhand-mirror.mjs --check\n",
  );
  writeFile(upstream, "scripts/build.sh", "#!/bin/sh\necho main-apk\n", 0o755);
  writeFile(upstream, "scripts/release.sh", "#!/bin/sh\necho main-release\n", 0o755);
  writeFile(upstream, "scripts/ship.mjs", "console.log('main-ship');\n", 0o644);

  git(upstream, ["add", "."]);
  git(upstream, ["commit", "-q", "-m", "init upstream"]);
  const sourceCommit = git(upstream, ["rev-parse", "HEAD"]);
  const sourceTree = git(upstream, ["rev-parse", "HEAD:tools/droidhand"]);

  const manifest = structuredClone(REAL_MANIFEST);
  manifest.sourceCommit = sourceCommit;
  manifest.sourceTree = sourceTree;
  manifest.executablePaths = ["build-apk.sh", "droidhand.py"];
  writeFile(upstream, "scripts/droidhand-mirror.json", JSON.stringify(manifest, null, 2) + "\n");
  git(upstream, ["add", "scripts/droidhand-mirror.json"]);
  git(upstream, ["commit", "-q", "-m", "record mirror manifest"]);

  git(mirror, ["add", "."]);
  git(mirror, ["commit", "-q", "-m", "mirror initial sync"]);

  return { upstream, mirror, sourceCommit, sourceTree, manifest };
}

test("正例：真实主仓单向镜像清单、tree/mode、版本矩阵、发布解耦与 tar 导出全通过（API + CLI）", () => {
  const report = verifyMirrorSync({ root: REPO });
  assert.equal(report.ok, true, `真实仓库校验失败：\n${JSON.stringify(report.errors, null, 2)}`);
  assert.equal(report.policy, "Q3=A");
  assert.equal(report.sourceTree, report.headTree);
  assert.equal(report.executableCount, 4);
  assert.ok(report.fileCount >= 70);

  const cli = spawnSync(process.execPath, [CLI_SCRIPT, "--check", "--json", "--root", REPO], { encoding: "utf8" });
  assert.equal(cli.status, 0, cli.stderr + cli.stdout);
  const parsed = JSON.parse(cli.stdout);
  assert.equal(parsed.ok, true);
  assert.equal(parsed.errors.length, 0);

  // 离线纯净导出 tar 包（保留精确跟踪文件且不碰远端）
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "dh-mirror-export-"));
  try {
    const tarPath = path.join(tmp, "droidhand-subtree.tar");
    const exp = exportMirrorArchive({ root: REPO, outPath: tarPath });
    assert.equal(exp.ok, true, JSON.stringify(exp));
    assert.ok(fs.existsSync(tarPath) && fs.statSync(tarPath).size > 1024);
    const listed = execFileSync("tar", ["-tf", tarPath], { encoding: "utf8" }).split(/\r?\n/).filter(Boolean);
    assert.ok(listed.includes("build-apk.sh"));
    assert.ok(listed.includes("PROTOCOL-V3.md"));
    assert.equal(listed.some((f) => f.startsWith("build/")), false);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("正例：合成主仓与完整独立镜像仓（含 100755 可执行模式与稀疏检出）双向对拍通过", () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "dh-mirror-ok-"));
  try {
    const { upstream, mirror, sourceTree } = makeSyntheticWorkspace(tmp);
    const res = verifyMirrorSync({ root: upstream, mirrorRepo: mirror, mirrorBaseTree: sourceTree });
    assert.equal(res.ok, true, JSON.stringify(res.errors, null, 2));
    assert.equal(res.mirror.treeMatch, true);
    assert.equal(res.mirror.diffs.length, 0);

    // CLI 对拍验证
    const cli = spawnSync(
      process.execPath,
      [CLI_SCRIPT, "--check", "--root", upstream, "--mirror-repo", mirror, "--mirror-base-tree", sourceTree, "--json"],
      { encoding: "utf8" },
    );
    assert.equal(cli.status, 0, cli.stderr + cli.stdout);
    assert.equal(JSON.parse(cli.stdout).ok, true);

    // 独立仓根目录直接承接子树（--mirror-subdir .）同样支持
    const rootMirror = path.join(tmp, "root-mirror");
    initGitRepo(rootMirror);
    const tarOut = path.join(tmp, "export.tar");
    assert.equal(exportMirrorArchive({ root: upstream, outPath: tarOut }).ok, true);
    execFileSync("tar", ["-xf", tarOut, "-C", rootMirror]);
    git(rootMirror, ["add", "."]);
    git(rootMirror, ["commit", "-q", "-m", "root mirror"]);
    const rootRes = verifyMirrorSync({ root: upstream, mirrorRepo: rootMirror, mirrorSubdir: "." });
    assert.equal(rootRes.ok, true, JSON.stringify(rootRes.errors, null, 2));
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("反例 1（文件模式差异必红）：同内容但 100755 vs 100644 权限位漂移必须拒收", () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "dh-mirror-mode-"));
  try {
    const { upstream, mirror, sourceTree } = makeSyntheticWorkspace(tmp);
    // 镜像仓保持 build-apk.sh 字节内容完全不变，仅把 100755 改成 100644
    git(mirror, ["update-index", "--chmod=-x", "tools/droidhand/build-apk.sh"]);
    git(mirror, ["commit", "-q", "-m", "strip exec bit on mirror"]);

    const res = verifyMirrorSync({ root: upstream, mirrorRepo: mirror, mirrorBaseTree: sourceTree });
    assert.equal(res.ok, false);
    const modeErr = res.errors.find((e) => e.kind === "mode_mismatch" && e.path === "build-apk.sh");
    assert.ok(modeErr, JSON.stringify(res.errors, null, 2));
    assert.equal(modeErr.upstreamMode, "100755");
    assert.equal(modeErr.mirrorMode, "100644");
    assert.equal(modeErr.sameBlob, true);
    assert.ok(res.errors.some((e) => e.kind === "downstream_divergence"));

    // 主仓意外把普通文件改成 100755 同样必红
    git(upstream, ["update-index", "--chmod=+x", "tools/droidhand/README.md"]);
    git(upstream, ["commit", "-q", "-m", "unexpected exec bit on README"]);
    const upRes = verifyMirrorSync({ root: upstream, allowLag: true });
    assert.equal(upRes.ok, false);
    assert.ok(upRes.errors.some((e) => e.kind === "executable_mode_mismatch"), JSON.stringify(upRes.errors));
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("反例 2（独立仓分叉 / 反向漂移 / 擅自双写 / 漏同步必红）", () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "dh-mirror-diverge-"));
  try {
    const { upstream, mirror, sourceTree } = makeSyntheticWorkspace(tmp);

    // 2a. 镜像仓擅自修改文件内容（反向漂移）+ 新增未授权文件（双写）+ 删文件（漏同步）
    writeFile(mirror, "tools/droidhand/README.md", "# Edited directly in standalone mirror\n", 0o644);
    writeFile(mirror, "tools/droidhand/standalone-only.txt", "forbidden dual write\n", 0o644);
    fs.unlinkSync(path.join(mirror, "tools/droidhand/droidhand.py"));
    git(mirror, ["add", "-A"]);
    git(mirror, ["commit", "-q", "-m", "manual divergent edits in mirror"]);

    const cli = spawnSync(
      process.execPath,
      [CLI_SCRIPT, "--check", "--root", upstream, "--mirror-repo", mirror, "--mirror-base-tree", sourceTree, "--json"],
      { encoding: "utf8" },
    );
    assert.notEqual(cli.status, 0);
    const rep = JSON.parse(cli.stdout);
    const kinds = new Set(rep.errors.map((e) => e.kind));
    assert.ok(kinds.has("downstream_divergence"), JSON.stringify(rep.errors));
    assert.ok(kinds.has("mirror_tree_mismatch"), JSON.stringify(rep.errors));
    assert.ok(kinds.has("content_mismatch"), JSON.stringify(rep.errors));
    assert.ok(kinds.has("extra_in_mirror"), JSON.stringify(rep.errors));
    assert.ok(kinds.has("missing_in_mirror"), JSON.stringify(rep.errors));

    // 2b. 镜像仓工作树未提交脏改动同样拒收
    writeFile(mirror, "tools/droidhand/untracked.tmp", "dirty\n", 0o644);
    const dirtyRes = verifyMirrorSync({ root: upstream, mirrorRepo: mirror });
    assert.equal(dirtyRes.ok, false);
    assert.ok(dirtyRes.errors.some((e) => e.kind === "mirror_dirty_worktree"), JSON.stringify(dirtyRes.errors));
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("反例 3（主仓未记录改动与脏工作树必红）", () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "dh-mirror-unrecorded-"));
  try {
    const { upstream } = makeSyntheticWorkspace(tmp);

    // 3a. 工作树未提交修改
    writeFile(upstream, "tools/droidhand/README.md", "# Uncommitted edit\n", 0o644);
    const dirty = verifyMirrorSync({ root: upstream });
    assert.equal(dirty.ok, false);
    assert.ok(dirty.errors.some((e) => e.kind === "dirty_upstream_worktree"), JSON.stringify(dirty.errors));

    // 3b. 主仓提交子树改动但未更新 scripts/droidhand-mirror.json
    git(upstream, ["add", "tools/droidhand/README.md"]);
    git(upstream, ["commit", "-q", "-m", "upstream subtree change without manifest update"]);
    const unrec = verifyMirrorSync({ root: upstream });
    assert.equal(unrec.ok, false);
    assert.ok(unrec.errors.some((e) => e.kind === "unrecorded_upstream_change"), JSON.stringify(unrec.errors));

    // --allow-lag 仅报告滞后警告但不报错（用于观察主仓领先镜像点）
    const lagged = verifyMirrorSync({ root: upstream, allowLag: true });
    assert.equal(lagged.ok, true, JSON.stringify(lagged.errors));
    assert.ok(lagged.warnings.some((w) => w.kind === "upstream_ahead_of_mirror_record"));

    // 3c. exportMirrorArchive 拒绝从未同步/脏记录导出
    const badExp = exportMirrorArchive({ root: upstream, outPath: path.join(tmp, "out.tar") });
    assert.equal(badExp.ok, false);
    assert.ok(badExp.errors.some((e) => e.kind === "unrecorded_upstream_change"));
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("反例 4（缺必填元数据、违反 Q3=A 与四维版本矩阵漂移必红）", () => {
  // 4a. 缺必填字段与违规 Q3 策略
  const badManifest = structuredClone(REAL_MANIFEST);
  badManifest.policy = "Q3=B";
  badManifest.dualWriteForbidden = false;
  badManifest.writeSource = "standalone";
  badManifest.sourceCommit = "not-a-sha";
  badManifest.sourceTree = "";
  badManifest.maintainer = "   ";
  badManifest.changeSummary = "";
  badManifest.syncedAt = "2026/12/15";
  badManifest.releaseDecoupling.auxiliaryApkCoupledInMainRelease = true;

  const metaErrors = validateMirrorManifest(badManifest);
  const fields = new Set(metaErrors.map((e) => e.field));
  for (const expectedField of [
    "policy",
    "dualWriteForbidden",
    "writeSource",
    "sourceCommit",
    "sourceTree",
    "maintainer",
    "changeSummary",
    "syncedAt",
    "releaseDecoupling.auxiliaryApkCoupledInMainRelease",
  ]) {
    assert.ok(fields.has(expectedField), `missing error for ${expectedField}: ${JSON.stringify(metaErrors)}`);
  }

  // 4b. 四维版本矩阵任一维度漂移必红
  const badVer = structuredClone(REAL_MANIFEST);
  badVer.versions.apkDefault.versionName = "1.3.0";
  badVer.versions.apkDefault.versionCode = 99;
  badVer.versions.bridgeService = "1.3.1";
  badVer.versions.mcpServer.version = "1.2.9";
  badVer.versions.mcpServer.mcpProtocol = "2024-01-01";
  badVer.versions.protocol = 2;
  const verErrors = verifyVersionMatrixParity(badVer, REAL_CONTRACT);
  assert.equal(verErrors.length, 6, JSON.stringify(verErrors));
});

test("反例 5（主 App 发布/CI 与 DroidHand 耦合违例必红）", () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "dh-mirror-couple-"));
  try {
    const { upstream, manifest } = makeSyntheticWorkspace(tmp);
    // 主 App apk.yml 删掉 tools/droidhand/** 忽略并耦合辅助 APK 构建
    writeFile(upstream, ".github/workflows/apk.yml", "name: apk\njobs:\n  b:\n    steps:\n      - run: bash tools/droidhand/build-apk.sh\n");
    // 主发布脚本耦合 DroidHand-debug.apk
    writeFile(upstream, "scripts/release.sh", "#!/bin/sh\ncp tools/droidhand/build/outputs/apk/debug/DroidHand-debug.apk dist/\n");
    // DroidHand 独立工作流越权引用主 App 发布密钥且漏掉门禁
    writeFile(upstream, ".github/workflows/droidhand.yml", "name: droidhand\nenv:\n  K: ${{ secrets.HACHIMIA_RELEASE_KEY }}\n");

    const errs = verifyReleaseDecoupling(upstream, manifest);
    const kinds = new Set(errs.map((e) => e.kind));
    assert.ok(kinds.has("release_coupling_violation"), JSON.stringify(errs));
    assert.ok(kinds.has("workflow_decoupling_missing"), JSON.stringify(errs));
    assert.ok(kinds.has("droidhand_workflow_missing_gate"), JSON.stringify(errs));
    assert.ok(errs.some((e) => e.file === "scripts/release.sh" && e.kind === "release_coupling_violation"));
    assert.ok(errs.some((e) => e.file === ".github/workflows/droidhand.yml" && e.kind === "release_coupling_violation"));
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("正/反例辅助：diffTreeSnapshots 精确识别纯模式差异与路径增删", () => {
  const a = readGitTreeSnapshot(REPO, "HEAD", "tools/droidhand");
  assert.equal(a.ok, true);
  const b = { ok: true, treeHash: "0".repeat(40), entries: new Map([...a.entries].map(([k, v]) => [k, { ...v }])) };
  b.entries.get("build-apk.sh").mode = "100644";
  const diff = diffTreeSnapshots(a, b);
  assert.equal(diff.ok, false);
  assert.equal(diff.diffs.length, 1);
  assert.deepEqual(diff.diffs[0], {
    kind: "mode_mismatch",
    path: "build-apk.sh",
    upstreamMode: "100755",
    mirrorMode: "100644",
    sameBlob: true,
  });
});
