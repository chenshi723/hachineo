// R2 P1-02：modRemove 与 rmPycacheFor 必须校验 $PREFIX 祖先目录无软链且 realpath 落在 $PREFIX 内，
// 防止同 uid 替换模块目录或 __pycache__ 为外部软链后，卸载/清理误删 $PREFIX 外文件或目录。
import "../gw/config.mjs";
import test, { after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { PREFIX } from "../gw/config.mjs";
import { _modForTest } from "../gw/modules.mjs";

const DK = path.join(PREFIX, "libexec/devkit");
const MOD_JSON = path.join(DK, "modules.json");
const OK_FILE = path.join(PREFIX, ".devkit-ok");
const savedModJson = fs.existsSync(MOD_JSON) ? fs.readFileSync(MOD_JSON, "utf8") : null;
const savedOk = fs.existsSync(OK_FILE) ? fs.readFileSync(OK_FILE, "utf8") : null;

const CLEANUP_PATHS = [];
const track = (p) => { CLEANUP_PATHS.push(p); return p; };
const mkVictim = (tag) => track(fs.mkdtempSync(path.join(os.tmpdir(), `mod-pycache-victim-${tag}-`)));

after(() => {
  for (const p of CLEANUP_PATHS.reverse()) {
    try { fs.rmSync(p, { recursive: true, force: true }); } catch { /* 清理测试目录失败忽略 */ }
  }
  if (savedModJson == null) fs.rmSync(MOD_JSON, { force: true });
  else fs.writeFileSync(MOD_JSON, savedModJson);
  if (savedOk == null) fs.rmSync(OK_FILE, { force: true });
  else fs.writeFileSync(OK_FILE, savedOk);
});

test("modRemove 遇到指向 $PREFIX 外目录的祖先软链时，绝不删除目标文件、__pycache__ 或目录", async () => {
  fs.mkdirSync(DK, { recursive: true });
  fs.writeFileSync(OK_FILE, JSON.stringify({ sha256: "dk-pycache-safety" }));

  const victimDir = mkVictim("modremove");
  const victimPy = path.join(victimDir, "mod.py");
  const victimPcDir = path.join(victimDir, "__pycache__");
  const victimPyc = path.join(victimPcDir, "mod.cpython-314.pyc");
  const victimSubDir = path.join(victimDir, "empty-sub");
  fs.mkdirSync(victimPcDir, { recursive: true });
  fs.mkdirSync(victimSubDir, { recursive: true });
  fs.writeFileSync(victimPy, "VICTIM_PY = 1\n");
  fs.writeFileSync(victimPyc, "VICTIM_PYC");

  const sitePkgs = path.join(PREFIX, "lib/python3.14/site-packages");
  fs.mkdirSync(sitePkgs, { recursive: true });
  const pkgALink = track(path.join(sitePkgs, "pkgA"));
  fs.rmSync(pkgALink, { recursive: true, force: true });
  fs.symlinkSync(victimDir, pkgALink);

  // 同时准备同一模块内合法前缀下文件、合法 __pycache__ 与合法符号链接，确认正常清理不受影响
  const legitDir = track(path.join(sitePkgs, "legit-pkg-safety"));
  const legitPc = path.join(legitDir, "__pycache__");
  fs.mkdirSync(legitPc, { recursive: true });
  const legitPy = path.join(legitDir, "ok.py");
  const legitPyc = path.join(legitPc, "ok.cpython-314.pyc");
  fs.writeFileSync(legitPy, "OK = 1\n");
  fs.writeFileSync(legitPyc, "OK_PYC");

  const binDir = path.join(PREFIX, "bin");
  fs.mkdirSync(binDir, { recursive: true });
  const safeLink = track(path.join(binDir, "py-safety-link"));
  fs.rmSync(safeLink, { force: true });
  fs.symlinkSync("/system/bin/sh", safeLink);

  // 另建一个真实目录但 __pycache__ 为外部软链的包
  const victimPcTarget = mkVictim("pc-symlink");
  const victimPcFile = path.join(victimPcTarget, "mod2.cpython-314.pyc");
  fs.writeFileSync(victimPcFile, "VICTIM_PC_TARGET");
  const pkgBDir = track(path.join(sitePkgs, "pkgB-real"));
  fs.mkdirSync(pkgBDir, { recursive: true });
  const pkgBPy = path.join(pkgBDir, "mod2.py");
  fs.writeFileSync(pkgBPy, "MOD2 = 1\n");
  fs.symlinkSync(victimPcTarget, path.join(pkgBDir, "__pycache__"));

  const modDir = track(path.join(DK, "modules/pysafe1"));
  fs.mkdirSync(modDir, { recursive: true });
  fs.writeFileSync(MOD_JSON, JSON.stringify({
    snapshot: "s-py-safety",
    modules: [
      { id: "base", kind: "base", dir: "libexec/devkit/modules/base" },
      { id: "pysafe1", kind: "module", dir: "libexec/devkit/modules/pysafe1", deps: ["base"] },
    ],
  }));
  fs.writeFileSync(path.join(modDir, "MANIFEST"), "h 1 lib/python3.14/site-packages/pkgA/mod.py\n");
  fs.writeFileSync(path.join(modDir, ".ok"), '{"at":1}\n');
  fs.writeFileSync(path.join(modDir, "FILES"), [
    "lib/python3.14/site-packages/pkgA/mod.py",
    "lib/python3.14/site-packages/pkgA/empty-sub/ghost.txt",
    "lib/python3.14/site-packages/legit-pkg-safety/ok.py",
    "lib/python3.14/site-packages/pkgB-real/mod2.py",
    "bin/py-safety-link",
  ].join("\n") + "\n");

  const r = await _modForTest.modRemove("pysafe1");
  assert.equal(r.ok, true, JSON.stringify(r));
  assert.deepEqual(r.removed, ["pysafe1"]);

  // 外部受害目录与文件必须完好无损
  assert.equal(fs.existsSync(victimPy), true, "祖先目录为外部软链时不得删除外部 mod.py");
  assert.equal(fs.readFileSync(victimPy, "utf8"), "VICTIM_PY = 1\n");
  assert.equal(fs.existsSync(victimPyc), true, "祖先目录为外部软链时不得删除外部 __pycache__/*.pyc");
  assert.equal(fs.readFileSync(victimPyc, "utf8"), "VICTIM_PYC");
  assert.equal(fs.existsSync(victimPcDir), true, "外部 __pycache__ 目录不得被 rmdir");
  assert.equal(fs.existsSync(victimSubDir), true, "外部空子目录不得被 rmdir");
  assert.equal(fs.existsSync(victimDir), true, "外部受害目录本身不得被删除");

  // __pycache__ 软链指向外部目录时，仅删真实 mod2.py，不删外部 .pyc 或目录
  assert.equal(fs.existsSync(pkgBPy), false, "前缀内真实 mod2.py 应正常卸载");
  assert.equal(fs.existsSync(victimPcFile), true, "软链 __pycache__ 指向外部时不得删除外部 .pyc");
  assert.equal(fs.existsSync(victimPcTarget), true, "软链 __pycache__ 目标目录不得被删除");

  // 前缀内合法文件、合法 __pycache__ 与合法符号链接本身应正常清理
  assert.equal(fs.existsSync(legitPy), false, "前缀内合法 ok.py 应被删除");
  assert.equal(fs.existsSync(legitPyc), false, "前缀内合法 __pycache__/ok.*.pyc 应被删除");
  assert.equal(fs.existsSync(legitDir), false, "清空后的前缀内目录应被 rmdir");
  assert.throws(() => fs.lstatSync(safeLink), "前缀内合法软链条目本身应被 unlink");
});

test("rmPycacheFor 拒绝经软链祖先、软链 __pycache__ 或前缀外路径删除外部字节码，且正常清理前缀内字节码", () => {
  const victimDir = mkVictim("rmpycache");
  const victimPc = path.join(victimDir, "__pycache__");
  fs.mkdirSync(victimPc, { recursive: true });
  const victimPy = path.join(victimDir, "mod.py");
  const victimSibPyc = path.join(victimDir, "mod.pyc");
  const victimSibPyo = path.join(victimDir, "mod.pyo");
  const victimCachePyc = path.join(victimPc, "mod.cpython-314.pyc");
  fs.writeFileSync(victimPy, "X = 1\n");
  fs.writeFileSync(victimSibPyc, "KEEP_SIB_PYC");
  fs.writeFileSync(victimSibPyo, "KEEP_SIB_PYO");
  fs.writeFileSync(victimCachePyc, "KEEP_CACHE_PYC");

  const sitePkgs = path.join(PREFIX, "lib/python3.14/site-packages");
  fs.mkdirSync(sitePkgs, { recursive: true });
  const pkgALink = track(path.join(sitePkgs, "pkgA-rmpy"));
  fs.rmSync(pkgALink, { recursive: true, force: true });
  fs.symlinkSync(victimDir, pkgALink);

  // 1) 祖先目录为外部软链
  _modForTest.rmPycacheFor(path.join(pkgALink, "mod.py"));
  assert.equal(fs.existsSync(victimSibPyc), true, "经软链祖先调用 rmPycacheFor 不得删外部同级 .pyc");
  assert.equal(fs.existsSync(victimSibPyo), true, "经软链祖先调用 rmPycacheFor 不得删外部同级 .pyo");
  assert.equal(fs.existsSync(victimCachePyc), true, "经软链祖先调用 rmPycacheFor 不得删外部 __pycache__/*.pyc");

  // 2) 直接传入前缀外路径
  _modForTest.rmPycacheFor(victimPy);
  assert.equal(fs.existsSync(victimSibPyc), true, "前缀外路径不得删除同级 .pyc");
  assert.equal(fs.existsSync(victimCachePyc), true, "前缀外路径不得删除 __pycache__/*.pyc");

  // 3) 真实目录内合法 .pyc 被清，但软链子项指向的外部文件不受影响
  const victimLeaf = path.join(victimDir, "leaf-victim.pyc");
  fs.writeFileSync(victimLeaf, "KEEP_LEAF");
  const realDir = track(path.join(sitePkgs, "pkgC-real"));
  const realPc = path.join(realDir, "__pycache__");
  fs.mkdirSync(realPc, { recursive: true });
  const realPy = path.join(realDir, "ok.py");
  const realSibPyc = path.join(realDir, "ok.pyc");
  const realCachePyc = path.join(realPc, "ok.cpython-314.pyc");
  const symChildPyc = path.join(realPc, "ok.cpython-314.opt-1.pyc");
  fs.writeFileSync(realPy, "Y = 2\n");
  fs.writeFileSync(realSibPyc, "DEL_SIB");
  fs.writeFileSync(realCachePyc, "DEL_CACHE");
  fs.symlinkSync(victimLeaf, symChildPyc);

  _modForTest.rmPycacheFor(realPy);
  assert.equal(fs.existsSync(realSibPyc), false, "前缀内真实同级 .pyc 应被清理");
  assert.equal(fs.existsSync(realCachePyc), false, "前缀内真实 __pycache__/*.pyc 应被清理");
  assert.equal(fs.existsSync(victimLeaf), true, "软链子项指向的外部目标文件不得被删除");
  assert.equal(fs.lstatSync(symChildPyc).isSymbolicLink(), true, "软链子项本身不得被跟随删除");
});
