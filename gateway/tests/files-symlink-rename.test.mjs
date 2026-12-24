// Meizu Flyme 软链改名死锁回归：files.mjs / archiver.mjs / userconf.mjs / install-agy.mjs
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { Readable } from "node:stream";
import { fileURLToPath } from "node:url";
import { CFG } from "../gw/config.mjs";
import { routeFiles } from "../gw/files.mjs";
import { mergeInto } from "../gw/archiver.mjs";
import { _ucReset, ucPending, ucRevert } from "../gw/userconf.mjs";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");

function fakeRes() {
  const r = { code: 0, body: null, writeHead(c) { r.code = c; }, end(b) { r.body = b ? JSON.parse(String(b)) : null; } };
  return r;
}

function withRenameSymlinkGuard(fn) {
  const orig = fs.renameSync;
  fs.renameSync = function guardedRenameSync(src, dst) {
    let isSym = false;
    try { isSym = fs.lstatSync(src).isSymbolicLink(); } catch { /* 源不存在时交由原实现报错 */ }
    if (!isSym) { try { isSym = fs.lstatSync(dst).isSymbolicLink(); } catch { /* 目标不存在时放行 */ } }
    if (isSym) throw new Error(`MEIZU_DEADLOCK_GUARD: renameSync called on symlink ${src} -> ${dst}`);
    return orig.call(fs, src, dst);
  };
  return Promise.resolve()
    .then(() => fn())
    .finally(() => { fs.renameSync = orig; });
}

test("files.mjs /api/file/rename：重命名有效软链与悬空软链均不调用 fs.renameSync", async () => {
  const dir = path.join(CFG.workspace, "files-sym-rename");
  fs.rmSync(dir, { recursive: true, force: true });
  fs.mkdirSync(dir, { recursive: true });
  try {
    fs.writeFileSync(path.join(dir, "target.txt"), "data");
    const validLink = path.join(dir, "link-a");
    const danglingLink = path.join(dir, "dangling-a");
    fs.symlinkSync("target.txt", validLink);
    fs.symlinkSync("does-not-exist", danglingLink);

    await withRenameSymlinkGuard(async () => {
      // 1. 有效软链改名
      const req1 = Readable.from([]); req1.method = "POST"; req1.headers = {};
      const res1 = fakeRes();
      const u1 = new URL(`http://x/api/file/rename?from=${encodeURIComponent(validLink)}&name=link-b`);
      await routeFiles(req1, res1, u1, "/api/file/rename");
      assert.equal(res1.code, 200, JSON.stringify(res1.body));
      const validDst = path.join(dir, "link-b");
      assert.throws(() => fs.lstatSync(validLink), { code: "ENOENT" });
      assert.equal(fs.lstatSync(validDst).isSymbolicLink(), true);
      assert.equal(fs.readlinkSync(validDst), "target.txt");

      // 2. 悬空软链改名
      const req2 = Readable.from([]); req2.method = "POST"; req2.headers = {};
      const res2 = fakeRes();
      const u2 = new URL(`http://x/api/file/rename?from=${encodeURIComponent(danglingLink)}&name=dangling-b`);
      await routeFiles(req2, res2, u2, "/api/file/rename");
      assert.equal(res2.code, 200, JSON.stringify(res2.body));
      const danglingDst = path.join(dir, "dangling-b");
      assert.throws(() => fs.lstatSync(danglingLink), { code: "ENOENT" });
      assert.equal(fs.lstatSync(danglingDst).isSymbolicLink(), true);
      assert.equal(fs.readlinkSync(danglingDst), "does-not-exist");

      // 3. sameInode 软链（硬链接到同一软链 inode）改名同样不得调用 fs.renameSync
      const hlSrc = path.join(dir, "hl-sym-a");
      const hlDst = path.join(dir, "hl-sym-b");
      fs.symlinkSync("target.txt", hlSrc);
      let linked = false;
      try { fs.linkSync(hlSrc, hlDst); linked = true; } catch { /* 部分文件系统禁止硬链接软链 */ }
      if (linked) {
        const req3 = Readable.from([]); req3.method = "POST"; req3.headers = {};
        const res3 = fakeRes();
        const u3 = new URL(`http://x/api/file/rename?from=${encodeURIComponent(hlSrc)}&name=hl-sym-b`);
        await routeFiles(req3, res3, u3, "/api/file/rename");
        assert.equal(res3.code, 200, JSON.stringify(res3.body));
        assert.throws(() => fs.lstatSync(hlSrc), { code: "ENOENT" });
        assert.equal(fs.lstatSync(hlDst).isSymbolicLink(), true);
        assert.equal(fs.readlinkSync(hlDst), "target.txt");
      }
    });
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("archiver.mjs mergeInto：合并含软链与悬空软链的暂存目录到已有目录时不调用 fs.renameSync", async () => {
  const base = path.join(CFG.workspace, "archiver-sym-merge");
  fs.rmSync(base, { recursive: true, force: true });
  const stage = path.join(base, "stage");
  const dest = path.join(base, "dest");
  fs.mkdirSync(stage, { recursive: true });
  fs.mkdirSync(dest, { recursive: true });
  try {
    fs.writeFileSync(path.join(stage, "a.txt"), "hello");
    fs.symlinkSync("a.txt", path.join(stage, "sym-valid"));
    fs.symlinkSync("missing-file", path.join(stage, "sym-dangling"));
    // dest 里已有同名文件，验证 uniquePath 与软链安全迁移协同工作
    fs.writeFileSync(path.join(dest, "sym-valid"), "existing");

    await withRenameSymlinkGuard(() => {
      mergeInto(stage, dest);
    });
    assert.equal(fs.readFileSync(path.join(dest, "a.txt"), "utf8"), "hello");
    assert.equal(fs.lstatSync(path.join(dest, "sym-valid (2)")).isSymbolicLink(), true);
    assert.equal(fs.readlinkSync(path.join(dest, "sym-valid (2)")), "a.txt");
    assert.equal(fs.lstatSync(path.join(dest, "sym-dangling")).isSymbolicLink(), true);
    assert.equal(fs.readlinkSync(path.join(dest, "sym-dangling")), "missing-file");
    assert.deepEqual(fs.readdirSync(stage), []);
  } finally {
    fs.rmSync(base, { recursive: true, force: true });
  }
});

test("userconf.mjs ucRevert/moveAway：隔离新增相对软链与绝对软链均不调用 fs.renameSync", async () => {
  const H = (rel) => path.join(CFG.home, rel);
  const extTarget = path.join(CFG.workspace, "uc-ext-target.md");
  const UC_CLEAN = [".claude", ".claude.json", ".gemini", ".codex", ".agents", ".codnexture", ".ccapp-userconf", "ccapp-userconf.json"];
  for (const r of UC_CLEAN) {
    fs.rmSync(H(r), { recursive: true, force: true });
  }
  fs.rmSync(extTarget, { force: true });
  _ucReset();
  try {
    fs.mkdirSync(H(".claude/skills/s"), { recursive: true });
    fs.writeFileSync(H(".claude/skills/s/SKILL.md"), "---\nname: s\n---\n");
    fs.writeFileSync(extTarget, "external-skill-body\n");
    // 建立基线
    assert.equal(ucPending(), null);

    // 新增相对软链与绝对软链
    fs.symlinkSync("SKILL.md", H(".claude/skills/s/valid-link.md"));
    fs.symlinkSync(extTarget, H(".claude/skills/s/abs-link.md"));
    const p = ucPending();
    assert.ok(p && p.rels.includes(".claude/skills/s/valid-link.md"));
    assert.ok(p.rels.includes(".claude/skills/s/abs-link.md"));

    await withRenameSymlinkGuard(() => {
      const r = ucRevert([".claude/skills/s/valid-link.md", ".claude/skills/s/abs-link.md"]);
      assert.deepEqual(r.failed, []);
      assert.throws(() => fs.lstatSync(H(".claude/skills/s/valid-link.md")), { code: "ENOENT" });
      assert.throws(() => fs.lstatSync(H(".claude/skills/s/abs-link.md")), { code: "ENOENT" });
      const qValid = path.join(r.quarantine, ".claude/skills/s/valid-link.md");
      const qAbs = path.join(r.quarantine, ".claude/skills/s/abs-link.md");
      assert.equal(fs.lstatSync(qValid).isSymbolicLink(), true);
      assert.equal(fs.readlinkSync(qValid), "SKILL.md");
      assert.equal(fs.lstatSync(qAbs).isSymbolicLink(), true);
      assert.equal(fs.readlinkSync(qAbs), extTarget);
    });
  } finally {
    for (const r of UC_CLEAN) {
      fs.rmSync(H(r), { recursive: true, force: true });
    }
    fs.rmSync(extTarget, { force: true });
    _ucReset();
  }
});

test("install-agy.mjs switchCurrentLink：先删后建软链，不再对临时软链调 fs.renameSync", () => {
  const src = fs.readFileSync(path.join(ROOT, "android", "assets", "scripts", "install-agy.mjs"), "utf8");
  const m = src.match(/function switchCurrentLink\([\s\S]*?\n\}/);
  assert.ok(m, "找不到 switchCurrentLink 函数");
  assert.equal(/\brenameSync\b/.test(m[0]), false, "switchCurrentLink 不应调用 renameSync");
  assert.match(m[0], /unlinkSync\s*\(\s*cur\s*\)/);
  assert.match(m[0], /symlinkSync\s*\(\s*ver\s*,\s*cur\s*\)/);
});
