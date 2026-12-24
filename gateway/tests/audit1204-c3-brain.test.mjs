// 12-04 审计 Component 3：brain/ 只读预览的多模态读图 / 中间目录软链回归
import "../gw/config.mjs";   // 放最前：没走 scripts/test.mjs（没有临时 home）就在这里拦下
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { CFG } from "../gw/config.mjs";
import { isBrainArtifact } from "../gw/pathguard.mjs";
import { imageRefs, inlineImages, inlineImagesSync } from "../gw/inlineimg.mjs";

fs.mkdirSync(CFG.home, { recursive: true });
fs.mkdirSync(CFG.workspace, { recursive: true });

const geminiDir = path.join(CFG.home, ".gemini");
const agyRoot = path.join(geminiDir, "antigravity-cli");
const brainRoot = path.join(agyRoot, "brain");
const convDir = path.join(brainRoot, "conv-c3-1204");
const uploadedDir = path.join(convDir, ".user_uploaded");
const sysGenDir = path.join(convDir, ".system_generated");
for (const d of [uploadedDir, sysGenDir]) fs.mkdirSync(d, { recursive: true });

const PNG = Buffer.concat([Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]), Buffer.alloc(32)]);
const put = (p, b) => { fs.writeFileSync(p, b); return fs.realpathSync(p); };
const shot = put(path.join(convDir, "shot.png"), PNG);
const upPic = put(path.join(uploadedDir, "pic.png"), PNG);
const sysPic = put(path.join(sysGenDir, "x.png"), PNG);
const topPic = put(path.join(brainRoot, "top-c3.png"), PNG);
const notes = put(path.join(convDir, "notes.md"), Buffer.from("# notes\n"));
const fakePng = path.join(convDir, "fake.png");
fs.symlinkSync(notes, fakePng);   // 扩展名是 png、真实路径是 md
const secretPng = put(path.join(CFG.home, "c3-secret.png"), PNG);
const ON = { id: "custom-1", inlineImages: true };

after(() => {
  fs.rmSync(convDir, { recursive: true, force: true });
  fs.rmSync(topPic, { force: true });
  fs.rmSync(secretPng, { force: true });
});

// ── 后端 ────────────────────────────────────────────────────────────

test("P3-6 isBrainArtifact：.gemini / antigravity-cli 任一中间目录是软链就不认", () => {
  assert.equal(isBrainArtifact(shot), true);
  for (const dir of [geminiDir, agyRoot]) {
    const saved = dir + "-c3-real";
    fs.renameSync(dir, saved);
    try {
      fs.symlinkSync(saved, dir);
      const viaSym = path.join(brainRoot, "conv-c3-1204", "shot.png");
      assert.equal(isBrainArtifact(viaSym), false, `${path.basename(dir)} 是软链时不得放行`);
      assert.equal(isBrainArtifact(fs.realpathSync(viaSym)), false);
    } finally {
      fs.rmSync(dir, { force: true });
      fs.renameSync(saved, dir);
    }
  }
  assert.equal(isBrainArtifact(shot), true, "恢复后照常放行");
});

test("P2-12 inlineimg：brain/ 产物图片与前端缩略图一致放行；内部目录 / 顶层 / 非图片真身 / 私有目录一律不带", () => {
  assert.deepEqual(imageRefs(`看 @${shot} 和 @${upPic}，再看 @${shot}`), [shot, upPic]);
  const bl = inlineImagesSync(`@${shot}`, ON);
  assert.equal(bl.length, 1);
  assert.equal(bl[0].source.media_type, "image/png");
  assert.deepEqual(imageRefs(`@${sysPic} @${topPic} @${fakePng} @${secretPng}`), []);
  assert.deepEqual(inlineImagesSync(`@${sysPic} @${topPic} @${fakePng} @${secretPng}`, ON), []);
});

test("P2-12 inlineimg：brain/ 图片打开后 fstat 变成多链接（硬链替换）就不读", (t) => {
  const orig = fs.fstatSync;
  let bumped = false;
  t.mock.method(fs, "fstatSync", (fd, ...a) => {
    const s = orig(fd, ...a);
    if (!s.isFile()) return s;
    bumped = true;
    return Object.assign(Object.create(Object.getPrototypeOf(s)), s, { nlink: 2 });
  });
  assert.deepEqual(inlineImagesSync(`@${shot}`, ON), []);
  assert.equal(bumped, true);
});

test("P2-12 inlineimg：brain/ 硬链指向私有文件时 imageRefs 拒绝", (t) => {
  const hard = path.join(convDir, "hard.png");
  try { fs.linkSync(secretPng, hard); } catch (e) {
    if (/EPERM|EACCES|EXDEV|ENOTSUP/.test(String(e.code || ""))) return t.skip("文件系统禁止硬链");
    throw e;
  }
  try {
    assert.deepEqual(imageRefs(`@${hard}`), []);
    assert.deepEqual(inlineImagesSync(`@${hard}`, ON), []);
  } finally { fs.rmSync(hard, { force: true }); }
});

test("P2-12 inlineimg：brain/ 里的大图不交给 magick 缩（只走 Read）", async () => {
  const big = put(path.join(convDir, "big.png"), Buffer.concat([PNG, Buffer.alloc(4 * 1024 * 1024)]));
  const tmpDir = fs.mkdtempSync(path.join(CFG.workspace, "c3-shrink-"));
  const seen = [];
  const watcher = fs.watch(tmpDir, (_e, name) => seen.push(name));
  try {
    assert.deepEqual(await inlineImages(`@${big}`, ON, { tmpDir }), []);
    await new Promise((ok) => setTimeout(ok, 50));
    assert.deepEqual(seen.filter((n) => String(n).startsWith(".inline-work-")), [], "不得为 brain/ 大图建缩图工作目录");
  } finally {
    watcher.close();
    fs.rmSync(tmpDir, { recursive: true, force: true });
    fs.rmSync(big, { force: true });
  }
});
