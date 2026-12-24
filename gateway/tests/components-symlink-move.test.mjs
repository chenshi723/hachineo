// Meizu Flyme 软链改名死锁回归：comp-relocate.mjs 与 components.mjs
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { CFG } from "../gw/config.mjs";
import {
  moveEntryNoSymlinkRename,
  relocateTree,
  relocateCrossPkgTextAndLinks,
} from "../gw/comp-relocate.mjs";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");

function withRenameSymlinkGuard(fn) {
  const orig = fs.renameSync;
  const calls = [];
  fs.renameSync = function guardedRenameSync(src, dst) {
    let isSym = false;
    try { isSym = fs.lstatSync(src).isSymbolicLink(); } catch { /* 源不存在时放行原始错误 */ }
    if (!isSym) { try { isSym = fs.lstatSync(dst).isSymbolicLink(); } catch { /* 目标不存在时放行 */ } }
    if (isSym) throw new Error(`MEIZU_DEADLOCK_GUARD: renameSync called on symlink ${src} -> ${dst}`);
    calls.push([String(src), String(dst)]);
    return orig.call(fs, src, dst);
  };
  return Promise.resolve()
    .then(() => fn(calls))
    .finally(() => { fs.renameSync = orig; });
}

test("moveEntryNoSymlinkRename：有效软链、悬空软链与覆盖旧软链均不触发 fs.renameSync", async () => {
  const dir = path.join(CFG.workspace, "comp-sym-move");
  fs.rmSync(dir, { recursive: true, force: true });
  fs.mkdirSync(dir, { recursive: true });
  try {
    await withRenameSymlinkGuard((calls) => {
      const real = path.join(dir, "real.bin");
      fs.writeFileSync(real, "payload");

      // 1. 有效软链迁移
      const s1 = path.join(dir, "s1");
      const d1 = path.join(dir, "d1");
      fs.symlinkSync("real.bin", s1);
      moveEntryNoSymlinkRename(s1, d1);
      assert.equal(fs.existsSync(s1), false);
      assert.equal(fs.lstatSync(d1).isSymbolicLink(), true);
      assert.equal(fs.readlinkSync(d1), "real.bin");

      // 2. 悬空软链覆盖已有目标软链
      const s2 = path.join(dir, "dangling-src");
      const d2 = path.join(dir, "dangling-dst");
      fs.symlinkSync("nonexistent-target-a", s2);
      fs.symlinkSync("old-target-b", d2);
      moveEntryNoSymlinkRename(s2, d2);
      assert.throws(() => fs.lstatSync(s2), { code: "ENOENT" });
      assert.equal(fs.lstatSync(d2).isSymbolicLink(), true);
      assert.equal(fs.readlinkSync(d2), "nonexistent-target-a");

      // 3. 普通文件覆盖已有目标软链：必须先 unlink 目标软链再 rename，避免 Flyme dst 软链死锁
      const fOver = path.join(dir, "plain-over.txt");
      const symDst = path.join(dir, "existing-sym-dst");
      fs.writeFileSync(fOver, "fresh-file");
      fs.symlinkSync("old-target", symDst);
      moveEntryNoSymlinkRename(fOver, symDst);
      assert.equal(fs.lstatSync(symDst).isSymbolicLink(), false);
      assert.equal(fs.readFileSync(symDst, "utf8"), "fresh-file");

      // 4. 普通文件仍走 fs.renameSync
      const f1 = path.join(dir, "plain.txt");
      const f2 = path.join(dir, "plain-moved.txt");
      fs.writeFileSync(f1, "ok");
      moveEntryNoSymlinkRename(f1, f2);
      assert.equal(fs.readFileSync(f2, "utf8"), "ok");
      assert.equal(calls.length, 2);
      assert.deepEqual(calls[1], [f1, f2]);
    });
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("comp-relocate.mjs renameDirs：遇到名为旧包名的软链绝不调用 fs.renameSync", async () => {
  const root = path.join(CFG.workspace, "comp-reloc-symdir");
  fs.rmSync(root, { recursive: true, force: true });
  try {
    // 轨道 1：同长包名 relocateTree (cc.codroid -> ha.chi.neo)
    const stage1 = path.join(root, "stage1");
    const data1 = path.join(stage1, "data", "data");
    fs.mkdirSync(data1, { recursive: true });
    fs.symlinkSync("/data/data/cc.codroid/files/usr", path.join(data1, "cc.codroid"));
    await withRenameSymlinkGuard(async () => {
      const st1 = await relocateTree(stage1, "cc.codroid", "ha.chi.neo");
      assert.equal(st1.paths, 0, "软链不得按目录改名");
      assert.equal(fs.lstatSync(path.join(data1, "cc.codroid")).isSymbolicLink(), true);
      assert.equal(fs.readlinkSync(path.join(data1, "cc.codroid")), "/data/data/ha.chi.neo/files/usr");
    });

    // 轨道 2：跨包变长 relocateCrossPkgTextAndLinks (ha.chi.neo -> ha.chi.codnexture)
    const stage2 = path.join(root, "stage2");
    const data2 = path.join(stage2, "data", "user", "0");
    fs.mkdirSync(data2, { recursive: true });
    fs.symlinkSync("/data/user/0/ha.chi.neo/files/usr", path.join(data2, "ha.chi.neo"));
    await withRenameSymlinkGuard(async () => {
      const st2 = await relocateCrossPkgTextAndLinks(
        stage2,
        "/data/user/0/ha.chi.neo/files/usr",
        "/data/user/0/ha.chi.codnexture/files/usr",
      );
      assert.equal(st2.paths, 0, "软链不得按目录改名");
      assert.equal(fs.lstatSync(path.join(data2, "ha.chi.neo")).isSymbolicLink(), true);
      assert.equal(fs.readlinkSync(path.join(data2, "ha.chi.neo")), "/data/user/0/ha.chi.codnexture/files/usr");
    });
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test("components.mjs 及组件子模块所有单条搬移/备份/回滚位点均使用 moveEntryNoSymlinkRename（仅保留目录/下载临时文件 rename）", () => {
  const compFiles = [
    "components.mjs",
    "comp-store.mjs",
    "comp-index.mjs",
    "comp-manage.mjs",
    "comp-install.mjs",
    "comp-recover.mjs",
  ];
  let safeCallsTotal = 0;
  const renameLines = [];
  for (const name of compFiles) {
    const src = fs.readFileSync(path.join(ROOT, "gateway", "gw", name), "utf8");
    const calls = src.match(/\bmoveEntryNoSymlinkRename\s*\(/g) || [];
    if (calls.length > 0) {
      assert.match(src, /import\s+\{[^}]*\bmoveEntryNoSymlinkRename\b[^}]*\}\s+from\s+["']\.\/comp-relocate\.mjs["']/, `${name} 应从 comp-relocate.mjs 导入 moveEntryNoSymlinkRename`);
      safeCallsTotal += calls.length;
    }
    for (const l of src.split("\n")) {
      if (/\bfs\.renameSync\s*\(/.test(l)) renameLines.push(`${name}: ${l.trim()}`);
    }
  }
  assert.ok(safeCallsTotal >= 4, `期望至少 4 处 moveEntryNoSymlinkRename，实际 ${safeCallsTotal}`);
  assert.equal(renameLines.length, 2, `仅允许 stage/part 两个非软链 rename，实得: ${renameLines.join(" | ")}`);
  assert.ok(renameLines.every((l) => /renameSync\s*\(\s*(stage|part)\s*,/.test(l)));
});

test("modules.mjs 复用 moveEntryNoSymlinkRename 且不残留未用 DK 导入", () => {
  const src = fs.readFileSync(path.join(ROOT, "gateway", "gw", "modules.mjs"), "utf8");
  assert.match(src, /import\s+\{[^}]*\bmoveEntryNoSymlinkRename\b[^}]*\}\s+from\s+["']\.\/comp-relocate\.mjs["']/);
  assert.ok(src.includes("moveEntryNoSymlinkRename(src, dst);"), "modMoveIn 应调用 moveEntryNoSymlinkRename(src, dst)");
  assert.doesNotMatch(src, /import\s+\{[^}]*\bDK\b[^}]*\}\s+from\s+["']\.\/module-catalog\.mjs["']/);
});
