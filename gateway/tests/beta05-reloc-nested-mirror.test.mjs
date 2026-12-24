// beta05 Item 1：嵌套镜像路径（lib/racket/compiled/data/data/<oldPkg>/files/usr 等）跨包重定位、
// Flyme 软链安全（严禁对软链调 renameSync）、beta04 损坏现场幂等原地自愈、reconcile 零告警与 modRemove 零残留回归测试。
import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { execFileSync, spawnSync } from "node:child_process";
import { relocateComponentStage, relocateCrossPkgTextAndLinks } from "../gw/comp-relocate.mjs";

const SH = fs.existsSync("/system/bin/sh") ? "/system/bin/sh" : "/bin/sh";
const TAR = fs.existsSync("/data/data/ha.chi.neo/files/usr/bin/tar") ? "/data/data/ha.chi.neo/files/usr/bin/tar" : "tar";
const sha256Buf = (buf) => crypto.createHash("sha256").update(buf).digest("hex");
const sha256File = (p) => sha256Buf(fs.readFileSync(p));
const makeTempDir = (tag) => fs.mkdtempSync(path.join(process.env.TMPDIR && fs.existsSync(process.env.TMPDIR) ? process.env.TMPDIR : os.tmpdir(), `${tag}-`));

function withFlymeRenameGuard(fn) {
  const orig = fs.renameSync;
  fs.renameSync = function guardedRename(src, dst) {
    for (const p of [src, dst]) {
      try {
        if (fs.lstatSync(p).isSymbolicLink()) throw new Error(`Flyme violation: renameSync on symlink ${p}`);
      } catch (e) {
        if (e && String(e.message || "").startsWith("Flyme violation:")) throw e;
      }
    }
    return orig.call(fs, src, dst);
  };
  return Promise.resolve().then(fn).finally(() => { fs.renameSync = orig; });
}

test("beta05: 模块跨包安装嵌套镜像目录（racket.zo + 软链）-> MANIFEST.local/FILES/racket.list 全同步 -> reconcile 0 问题 -> modRemove 0 残留", () => {
  const ROOT = makeTempDir("b05-mod-nested");
  try {
    const DATA = path.join(ROOT, "data/user/0/ha.chi.codnexture");
    const FILES = path.join(DATA, "files");
    const FAKE_PREFIX = path.join(FILES, "usr");
    const FAKE_HOME = path.join(FILES, "home");
    const STAGE = path.join(FILES, "devkit-stage");
    const SRC = path.join(ROOT, "pkg-src");
    const MODREL = "libexec/devkit/modules/lisp";
    fs.mkdirSync(path.join(FAKE_PREFIX, "bin"), { recursive: true });
    fs.mkdirSync(path.join(FAKE_PREFIX, "libexec/devkit/modules/base"), { recursive: true });
    fs.mkdirSync(path.join(FAKE_PREFIX, "tmp"), { recursive: true });
    fs.mkdirSync(FAKE_HOME, { recursive: true });
    fs.mkdirSync(STAGE, { recursive: true });

    fs.symlinkSync(SH, path.join(FAKE_PREFIX, "bin/sh"));
    const realTar = execFileSync(SH, ["-c", `command -v "${TAR}" || command -v tar`], { encoding: "utf8" }).trim();
    fs.symlinkSync(realTar, path.join(FAKE_PREFIX, "bin/tar"));
    const realGzip = spawnSync(SH, ["-c", "command -v gzip"], { encoding: "utf8" }).stdout.trim();
    if (realGzip) fs.symlinkSync(realGzip, path.join(FAKE_PREFIX, "bin/gzip"));
    fs.writeFileSync(path.join(FAKE_PREFIX, ".devkit-ok"), JSON.stringify({ sha256: "b".repeat(64), base: "https://example.invalid/devkit/" }) + "\n");
    fs.writeFileSync(path.join(FILES, ".agy-uninstalled"), "1\n");
    fs.writeFileSync(path.join(FILES, ".codex-uninstalled"), "1\n");

    const OLD_MIRROR = "lib/racket/compiled/data/data/ha.chi.neo/files/usr/share/racket/collects";
    const NEW_MIRROR = "lib/racket/compiled/data/user/0/ha.chi.codnexture/files/usr/share/racket/collects";
    const putFile = (rel, content, mode = 0o644) => {
      const abs = path.join(SRC, "usr", rel);
      fs.mkdirSync(path.dirname(abs), { recursive: true });
      const buf = Buffer.isBuffer(content) ? content : Buffer.from(content, "latin1");
      fs.writeFileSync(abs, buf);
      fs.chmodSync(abs, mode);
      return { rel, buf };
    };
    const zoBuf = Buffer.concat([Buffer.from("#~zo-racket\0\x01\x02", "latin1"), Buffer.from("compiled-bytecode")]);
    const entries = [
      putFile(`${OLD_MIRROR}/a.zo`, zoBuf),
      putFile(`${OLD_MIRROR}/b.dep`, "((a . 1) (b . 2))\n"),
      putFile("bin/racket", "#!/data/data/ha.chi.neo/files/usr/bin/sh\necho /data/data/ha.chi.neo/files/usr/share/racket\n", 0o755),
    ];
    fs.symlinkSync("a.zo", path.join(SRC, "usr", `${OLD_MIRROR}/a-link.zo`));
    fs.symlinkSync("/data/data/ha.chi.neo/files/usr/bin/racket", path.join(SRC, "usr", `${OLD_MIRROR}/abs-link`));

    entries.push(putFile(
      "var/lib/dpkg/info/racket.list",
      [
        "/data/data/ha.chi.neo",
        "/data/data/ha.chi.neo/files",
        "/data/data/ha.chi.neo/files/usr",
        "/data/data/ha.chi.neo/files/usr/bin/racket",
        "/data/data/ha.chi.neo/files/usr/lib/racket/compiled/data",
        "/data/data/ha.chi.neo/files/usr/lib/racket/compiled/data/data",
        "/data/data/ha.chi.neo/files/usr/lib/racket/compiled/data/data/ha.chi.neo",
        "/data/data/ha.chi.neo/files/usr/lib/racket/compiled/data/data/ha.chi.neo/files",
        "/data/data/ha.chi.neo/files/usr/lib/racket/compiled/data/data/ha.chi.neo/files/usr",
        `/data/data/ha.chi.neo/files/usr/${OLD_MIRROR}/a.zo`,
        `/data/data/ha.chi.neo/files/usr/${OLD_MIRROR}/b.dep`,
        `/data/data/ha.chi.neo/files/usr/${OLD_MIRROR}/a-link.zo`,
        `/data/data/ha.chi.neo/files/usr/${OLD_MIRROR}/abs-link`,
      ].join("\n") + "\n",
    ));
    entries.push(putFile(
      `${MODREL}/FILES`,
      [
        "bin/racket",
        "var/lib/dpkg/info/racket.list",
        `${OLD_MIRROR}/a.zo`,
        `${OLD_MIRROR}/b.dep`,
        `${OLD_MIRROR}/a-link.zo`,
        `${OLD_MIRROR}/abs-link`,
      ].join("\n") + "\n",
    ));
    const origManifest = entries.map((e) => `${sha256Buf(e.buf)} ${e.buf.length} ${e.rel}`).join("\n") + "\n";
    putFile(`${MODREL}/MANIFEST`, origManifest);

    const tmpGz = path.join(ROOT, "lisp.tar.gz");
    execFileSync(realTar, ["-czf", tmpGz, "-C", SRC, "usr"]);
    const gzBuf = fs.readFileSync(tmpGz), gzSha = sha256Buf(gzBuf);
    fs.copyFileSync(tmpGz, path.join(STAGE, `lisp-${gzSha.slice(0, 12)}.tar.gz`));
    fs.writeFileSync(path.join(FAKE_PREFIX, "libexec/devkit/modules.json"), JSON.stringify({
      snapshot: "b05-nested",
      modules: [
        { id: "base", kind: "base", dir: "libexec/devkit/modules/base" },
        { id: "lisp", kind: "module", dir: MODREL, deps: ["base"], name: { zh: "Lisp", en: "Lisp" }, gz: { file: "lisp.tar.gz", bytes: gzBuf.length, sha256: gzSha }, installed: 4096 },
      ],
    }));

    const script = `
      import fs from "node:fs";
      const origRename = fs.renameSync;
      fs.renameSync = function(s, d) {
        for (const p of [s, d]) {
          try { if (fs.lstatSync(p).isSymbolicLink()) throw new Error("Flyme violation: renameSync on symlink " + p); }
          catch (e) { if (String(e.message || "").startsWith("Flyme violation:")) throw e; }
        }
        return origRename.call(fs, s, d);
      };
      const { _modForTest } = await import(${JSON.stringify(new URL("../gw/modules.mjs", import.meta.url).href)});
      const { bindAgyEnginePorts } = await import(${JSON.stringify(new URL("../gw/engine-agy-adapter.mjs", import.meta.url).href)});
      bindAgyEnginePorts();
      const { reconcileNow } = await import(${JSON.stringify(new URL("../gw/reconcile.mjs", import.meta.url).href)});
      const r = await _modForTest.modInstall("lisp");
      if (!r.ok) throw new Error("modInstall failed: " + JSON.stringify(r));
      const job = _modForTest.MOD_JOBS.get("lisp");
      const dl = Date.now() + 20000;
      while (job && !job.finished && Date.now() < dl) await new Promise((res) => setTimeout(res, 25));
      if (!job || !job.finished || job.error) throw new Error("job error: " + JSON.stringify(job));
      const rec = await reconcileNow();
      const nonInfo = rec.findings.filter((f) => f.level !== "info");
      if (nonInfo.length) throw new Error("unexpected reconcile findings: " + JSON.stringify(nonInfo));
      console.log(JSON.stringify({ phase: "installed", findings: nonInfo.length }));
    `;
    const runEnv = { ...process.env, CCAPP_TEST: "1", CCAPP_PREFIX: FAKE_PREFIX, PREFIX: FAKE_PREFIX, CCAPP_HOME: FAKE_HOME, HOME: FAKE_HOME };
    const res = spawnSync(process.execPath, ["--input-type=module", "-e", script], { env: runEnv, encoding: "utf8", timeout: 30000 });
    assert.equal(res.status, 0, `install+reconcile failed:\nSTDOUT: ${res.stdout}\nSTDERR: ${res.stderr}`);

    // 校验原始 MANIFEST 未被盲改，MANIFEST.local / FILES / racket.list 与磁盘 100% 一致
    assert.equal(fs.readFileSync(path.join(FAKE_PREFIX, MODREL, "MANIFEST"), "utf8"), origManifest, "原始 MANIFEST 不得被篡改");
    assert.equal(fs.existsSync(path.join(FAKE_PREFIX, "lib/racket/compiled/data/data")), false, "旧空目录 data/data 应已清理");
    assert.ok(fs.readFileSync(path.join(FAKE_PREFIX, `${NEW_MIRROR}/a.zo`)).equals(zoBuf), "a.zo 应完整迁移到新镜像目录");
    assert.equal(fs.readlinkSync(path.join(FAKE_PREFIX, `${NEW_MIRROR}/a-link.zo`)), "a.zo", "相对软链应安全搬移");
    assert.equal(fs.readlinkSync(path.join(FAKE_PREFIX, `${NEW_MIRROR}/abs-link`)), `${FAKE_PREFIX}/bin/racket`, "绝对软链应重写目标");

    const filesLines = fs.readFileSync(path.join(FAKE_PREFIX, MODREL, "FILES"), "utf8").trim().split("\n");
    assert.ok(filesLines.includes(`${NEW_MIRROR}/a.zo`) && !filesLines.some((l) => l.includes("ha.chi.neo")), `FILES 应全同步: ${filesLines}`);
    for (const rel of filesLines) assert.ok(fs.lstatSync(path.join(FAKE_PREFIX, rel)), `FILES 条目应在磁盘存在: ${rel}`);

    const listLines = fs.readFileSync(path.join(FAKE_PREFIX, "var/lib/dpkg/info/racket.list"), "utf8").trim().split("\n");
    assert.ok(listLines.includes(`${FAKE_PREFIX}/lib/racket/compiled/data/user`), "racket.list 应包含展开的 data/user");
    assert.ok(listLines.includes(`${FAKE_PREFIX}/lib/racket/compiled/data/user/0`), "racket.list 应包含展开的 data/user/0");
    assert.equal(listLines.some((l) => l.endsWith("/data/data")), false, "racket.list 不应残留已删空目录 data/data");
    assert.equal(listLines.some((l) => (l.startsWith(DATA) ? l.slice(DATA.length) : l).includes("ha.chi.neo")), false, "racket.list 不应残留旧包名");

    const localManLines = fs.readFileSync(path.join(FAKE_PREFIX, MODREL, "MANIFEST.local"), "utf8").trim().split("\n");
    assert.equal(localManLines.length, entries.length);
    for (const line of localManLines) {
      const [h, sz, rel] = line.split(" ");
      const abs = path.join(FAKE_PREFIX, rel);
      assert.equal(fs.statSync(abs).size, Number(sz), `MANIFEST.local size mismatch: ${rel}`);
      assert.equal(sha256File(abs), h, `MANIFEST.local sha256 mismatch: ${rel}`);
    }

    // 卸载模块：应清理全部重定位后的嵌套镜像文件，零残留
    const rmScript = `
      const { _modForTest } = await import(${JSON.stringify(new URL("../gw/modules.mjs", import.meta.url).href)});
      const r = await _modForTest.modRemove("lisp");
      if (!r.ok || !r.removed.includes("lisp")) throw new Error("modRemove failed: " + JSON.stringify(r));
    `;
    const rmRes = spawnSync(process.execPath, ["--input-type=module", "-e", rmScript], { env: runEnv, encoding: "utf8", timeout: 30000 });
    assert.equal(rmRes.status, 0, `modRemove failed:\nSTDOUT: ${rmRes.stdout}\nSTDERR: ${rmRes.stderr}`);
    assert.equal(fs.existsSync(path.join(FAKE_PREFIX, `${NEW_MIRROR}/a.zo`)), false, "卸载后 a.zo 不得残留");
    assert.equal(fs.existsSync(path.join(FAKE_PREFIX, "lib/racket")), false, "卸载后空目录 lib/racket 应清理干净");
    assert.equal(fs.existsSync(path.join(FAKE_PREFIX, MODREL)), false, "卸载后模块元数据目录应清理干净");
  } finally {
    fs.rmSync(ROOT, { recursive: true, force: true });
  }
});

test("beta05: 已损坏的 beta04 现场原地自愈（含标准+非标准镜像根/.devkit-manifest/FILES/racket.list）且严格幂等", () => {
  const ROOT = makeTempDir("b05-self-heal");
  try {
    const FILES = path.join(ROOT, "data/user/0/ha.chi.codnexture/files");
    const FAKE_PREFIX = path.join(FILES, "usr");
    const FAKE_HOME = path.join(FILES, "home");
    const MODREL = "libexec/devkit/modules/lisp";
    fs.mkdirSync(path.join(FAKE_PREFIX, "libexec/devkit/modules/base"), { recursive: true });
    fs.mkdirSync(path.join(FAKE_PREFIX, MODREL), { recursive: true });
    fs.mkdirSync(path.join(FAKE_PREFIX, "var/lib/dpkg/info"), { recursive: true });
    fs.mkdirSync(path.join(FAKE_PREFIX, "bin"), { recursive: true });
    fs.mkdirSync(FAKE_HOME, { recursive: true });

    fs.writeFileSync(path.join(FAKE_PREFIX, ".devkit-ok"), JSON.stringify({ sha256: "c".repeat(64) }) + "\n");
    fs.writeFileSync(path.join(FILES, ".agy-uninstalled"), "1\n");
    fs.writeFileSync(path.join(FILES, ".codex-uninstalled"), "1\n");
    fs.writeFileSync(path.join(FAKE_PREFIX, "bin/racket"), "#!/bin/sh\n");

    // 复现 beta04 损坏现场：磁盘仍在 data/data/ha.chi.neo/...，但 MANIFEST / FILES 已写成 data/user/0/ha.chi.codnexture/...，
    // .devkit-manifest 仍保留旧路径，racket.list 混有半替换的旧目录行，且另有一个非标准镜像根 lib/custom/compiled
    const OLD_RKT = "lib/racket/compiled/data/data/ha.chi.neo/files/usr/share/racket";
    const NEW_RKT = "lib/racket/compiled/data/user/0/ha.chi.codnexture/files/usr/share/racket";
    const OLD_CUS = "lib/custom/compiled/data/data/ha.chi.neo/files/usr/pkg";
    const NEW_CUS = "lib/custom/compiled/data/user/0/ha.chi.codnexture/files/usr/pkg";
    fs.mkdirSync(path.join(FAKE_PREFIX, OLD_RKT), { recursive: true });
    fs.mkdirSync(path.join(FAKE_PREFIX, OLD_CUS), { recursive: true });

    const zoBuf = Buffer.from("ZO-DATA-1354");
    const cusBuf = Buffer.from("CUSTOM-MIRROR-DATA");
    fs.writeFileSync(path.join(FAKE_PREFIX, `${OLD_RKT}/main.zo`), zoBuf);
    fs.symlinkSync("main.zo", path.join(FAKE_PREFIX, `${OLD_RKT}/main-rel.zo`));
    fs.symlinkSync("/data/data/ha.chi.neo/files/usr/bin/racket", path.join(FAKE_PREFIX, `${OLD_RKT}/main-abs`));
    fs.writeFileSync(path.join(FAKE_PREFIX, `${OLD_CUS}/mod.bin`), cusBuf);

    fs.writeFileSync(path.join(FAKE_PREFIX, "libexec/devkit/modules.json"), JSON.stringify({
      snapshot: "b04-broken",
      modules: [
        { id: "base", kind: "base", dir: "libexec/devkit/modules/base" },
        { id: "lisp", kind: "module", dir: MODREL, deps: ["base"], name: { zh: "Lisp", en: "Lisp" } },
      ],
    }));
    fs.writeFileSync(path.join(FAKE_PREFIX, MODREL, ".ok"), '{"at":1}\n');
    const listBroken = [
      `${FAKE_PREFIX}/bin/racket`,
      `${FAKE_PREFIX}/lib/racket/compiled/data`,
      `${FAKE_PREFIX}/lib/racket/compiled/data/data`,
      `${FAKE_PREFIX}/lib/racket/compiled/data/data/ha.chi.neo`,
      `${FAKE_PREFIX}/lib/racket/compiled/data/data/ha.chi.neo/files`,
      `${FAKE_PREFIX}/${NEW_RKT}/main.zo`,
      `${FAKE_PREFIX}/${NEW_RKT}/main-rel.zo`,
      `${FAKE_PREFIX}/${NEW_RKT}/main-abs`,
    ].join("\n") + "\n";
    fs.writeFileSync(path.join(FAKE_PREFIX, "var/lib/dpkg/info/racket.list"), listBroken);
    fs.writeFileSync(path.join(FAKE_PREFIX, MODREL, "FILES"), [
      "bin/racket",
      "var/lib/dpkg/info/racket.list",
      `${NEW_RKT}/main.zo`,
      `${NEW_RKT}/main-rel.zo`,
      `${NEW_RKT}/main-abs`,
      `${NEW_CUS}/mod.bin`,
    ].join("\n") + "\n");
    fs.writeFileSync(path.join(FAKE_PREFIX, MODREL, "MANIFEST"), [
      `${sha256Buf(zoBuf)} ${zoBuf.length} ${NEW_RKT}/main.zo`,
      `${sha256Buf(cusBuf)} ${cusBuf.length} ${NEW_CUS}/mod.bin`,
      `${sha256Buf(Buffer.from(listBroken))} ${Buffer.byteLength(listBroken)} var/lib/dpkg/info/racket.list`,
    ].join("\n") + "\n");
    // .devkit-manifest 仍记录旧路径（与真实诊断包一致）
    fs.writeFileSync(path.join(FAKE_PREFIX, ".devkit-manifest"), [
      `${sha256Buf(zoBuf)} ${zoBuf.length} ${OLD_RKT}/main.zo`,
      `${sha256Buf(cusBuf)} ${cusBuf.length} ${OLD_CUS}/mod.bin`,
    ].join("\n") + "\n");

    const script = `
      import fs from "node:fs";
      const origRename = fs.renameSync;
      fs.renameSync = function(s, d) {
        for (const p of [s, d]) {
          try { if (fs.lstatSync(p).isSymbolicLink()) throw new Error("Flyme violation: renameSync on symlink " + p); }
          catch (e) { if (String(e.message || "").startsWith("Flyme violation:")) throw e; }
        }
        return origRename.call(fs, s, d);
      };
      const { bindAgyEnginePorts } = await import(${JSON.stringify(new URL("../gw/engine-agy-adapter.mjs", import.meta.url).href)});
      bindAgyEnginePorts();
      const { reconcileNow, healNestedMirrors } = await import(${JSON.stringify(new URL("../gw/reconcile.mjs", import.meta.url).href)});
      const r1 = await reconcileNow();
      const bad1 = r1.findings.filter((f) => f.level !== "info");
      if (bad1.length) throw new Error("self-heal pass1 still has findings: " + JSON.stringify(bad1));
      const h2 = healNestedMirrors(process.env.CCAPP_PREFIX, process.env.CCAPP_PREFIX, { scanMetadata: true });
      if (h2.movedDirs || h2.movedFiles || h2.syncedMeta) throw new Error("not idempotent: " + JSON.stringify(h2));
      const r2 = await reconcileNow();
      const bad2 = r2.findings.filter((f) => f.level !== "info");
      if (bad2.length) throw new Error("pass2 findings: " + JSON.stringify(bad2));
    `;
    const runEnv = { ...process.env, CCAPP_TEST: "1", CCAPP_PREFIX: FAKE_PREFIX, PREFIX: FAKE_PREFIX, CCAPP_HOME: FAKE_HOME, HOME: FAKE_HOME };
    const res = spawnSync(process.execPath, ["--input-type=module", "-e", script], { env: runEnv, encoding: "utf8", timeout: 30000 });
    assert.equal(res.status, 0, `self-heal failed:\nSTDOUT: ${res.stdout}\nSTDERR: ${res.stderr}`);

    assert.ok(fs.readFileSync(path.join(FAKE_PREFIX, `${NEW_RKT}/main.zo`)).equals(zoBuf));
    assert.ok(fs.readFileSync(path.join(FAKE_PREFIX, `${NEW_CUS}/mod.bin`)).equals(cusBuf));
    assert.equal(fs.readlinkSync(path.join(FAKE_PREFIX, `${NEW_RKT}/main-rel.zo`)), "main.zo");
    assert.equal(fs.readlinkSync(path.join(FAKE_PREFIX, `${NEW_RKT}/main-abs`)), `${FAKE_PREFIX}/bin/racket`);
    assert.equal(fs.existsSync(path.join(FAKE_PREFIX, "lib/racket/compiled/data/data")), false);
    assert.equal(fs.existsSync(path.join(FAKE_PREFIX, "lib/custom/compiled/data/data")), false);

    // .devkit-manifest 应已同步到新路径
    const dkMan = fs.readFileSync(path.join(FAKE_PREFIX, ".devkit-manifest"), "utf8");
    assert.ok(dkMan.includes(`${NEW_RKT}/main.zo`) && dkMan.includes(`${NEW_CUS}/mod.bin`));
    assert.equal(dkMan.includes("data/data/ha.chi.neo"), false);

    // MANIFEST.local 应更新 racket.list 的新 sha256 与 size
    const modLocal = fs.readFileSync(path.join(FAKE_PREFIX, MODREL, "MANIFEST.local"), "utf8");
    const newListPath = path.join(FAKE_PREFIX, "var/lib/dpkg/info/racket.list");
    assert.ok(modLocal.includes(`${sha256File(newListPath)} ${fs.statSync(newListPath).size} var/lib/dpkg/info/racket.list`));
  } finally {
    fs.rmSync(ROOT, { recursive: true, force: true });
  }
});

test("beta05: comp-relocate.mjs 准确将 data/data/<oldPkg>/files/usr 与裸包镜像目录迁至 data/user/0/<toPkg> 且跳过 MANIFEST/FILES 盲改", async () => {
  const ROOT = makeTempDir("b05-comp-reloc");
  try {
    const stageUsr = path.join(ROOT, "stage/usr");
    const oldRkt = "lib/racket/compiled/data/data/ha.chi.neo/files/usr/share/racket";
    const newRkt = "lib/racket/compiled/data/user/0/ha.chi.codnexture/files/usr/share/racket";
    const oldGdb = "share/gdb/auto-load/data/data/ha.chi.neo";
    const newGdb = "share/gdb/auto-load/data/user/0/ha.chi.codnexture";
    fs.mkdirSync(path.join(stageUsr, oldRkt), { recursive: true });
    fs.mkdirSync(path.join(stageUsr, oldGdb), { recursive: true });
    fs.mkdirSync(path.join(stageUsr, "var/lib/dpkg/info"), { recursive: true });
    fs.mkdirSync(path.join(stageUsr, "libexec/devkit/components/demo"), { recursive: true });

    fs.writeFileSync(path.join(stageUsr, `${oldRkt}/x.zo`), Buffer.from("ZO\0BIN"));
    fs.symlinkSync("x.zo", path.join(stageUsr, `${oldRkt}/x-link.zo`));
    fs.writeFileSync(path.join(stageUsr, `${oldGdb}/demo.py`), "# /data/data/ha.chi.neo/files/usr/lib/libx.so\n");
    fs.writeFileSync(path.join(stageUsr, "var/lib/dpkg/info/demo.list"), [
      "/data/data/ha.chi.neo/files/usr/lib/racket/compiled/data/data",
      `/data/data/ha.chi.neo/files/usr/${oldRkt}/x.zo`,
      `/data/data/ha.chi.neo/files/usr/${oldGdb}`,
      `/data/data/ha.chi.neo/files/usr/${oldGdb}/demo.py`,
    ].join("\n") + "\n");
    const manRaw = `abcd 6 ${oldRkt}/x.zo\n`;
    const filesRaw = `${oldRkt}/x.zo\n`;
    fs.writeFileSync(path.join(stageUsr, "libexec/devkit/components/demo/MANIFEST"), manRaw);
    fs.writeFileSync(path.join(stageUsr, "libexec/devkit/components/demo/FILES"), filesRaw);

    const toPrefix = "/data/user/0/ha.chi.codnexture/files/usr";
    await withFlymeRenameGuard(async () => {
      const st = await relocateCrossPkgTextAndLinks(stageUsr, ["ha.chi.neo"], toPrefix);
      assert.ok(st.paths >= 2, `应搬移至少 2 个嵌套镜像目录，实际 ${st.paths}`);
    });

    assert.ok(fs.existsSync(path.join(stageUsr, `${newRkt}/x.zo`)));
    assert.equal(fs.readlinkSync(path.join(stageUsr, `${newRkt}/x-link.zo`)), "x.zo");
    assert.equal(fs.readFileSync(path.join(stageUsr, `${newGdb}/demo.py`), "utf8"), `# ${toPrefix}/lib/libx.so\n`);
    assert.equal(fs.existsSync(path.join(stageUsr, "lib/racket/compiled/data/data")), false);
    assert.equal(fs.existsSync(path.join(stageUsr, "share/gdb/auto-load/data/data")), false);

    const listOut = fs.readFileSync(path.join(stageUsr, "var/lib/dpkg/info/demo.list"), "utf8");
    assert.ok(listOut.includes(`${toPrefix}/lib/racket/compiled/data/user\n`));
    assert.ok(listOut.includes(`${toPrefix}/lib/racket/compiled/data/user/0\n`));
    assert.ok(listOut.includes(`${toPrefix}/${newRkt}/x.zo\n`));
    assert.ok(listOut.includes(`${toPrefix}/${newGdb}\n`));
    assert.ok(listOut.includes(`${toPrefix}/${newGdb}/demo.py\n`));
    assert.equal(listOut.includes("data/data"), false);

    // MANIFEST 与 FILES 不被盲改
    assert.equal(fs.readFileSync(path.join(stageUsr, "libexec/devkit/components/demo/MANIFEST"), "utf8"), manRaw);
    assert.equal(fs.readFileSync(path.join(stageUsr, "libexec/devkit/components/demo/FILES"), "utf8"), filesRaw);

    // 再验 relocateComponentStage 双轨入口（data/user/0/<toPkg>）
    const stage2 = path.join(ROOT, "stage2/usr");
    fs.mkdirSync(path.join(stage2, oldRkt), { recursive: true });
    fs.writeFileSync(path.join(stage2, `${oldRkt}/y.zo`), Buffer.from("ZO2\0BIN"));
    await withFlymeRenameGuard(async () => {
      const r2 = await relocateComponentStage(stage2, { fromPkg: "ha.chi.neo", ownPkg: "ha.chi.codnexture", toPrefix, compat: false });
      assert.equal(r2.didTrack2, true);
      assert.ok(r2.paths >= 1);
    });
    assert.ok(fs.existsSync(path.join(stage2, `${newRkt}/y.zo`)));
  } finally {
    fs.rmSync(ROOT, { recursive: true, force: true });
  }
});

test("beta05-audit: 原生 ha.chi.neo 即使 scanMetadata=true 也不被自愈改动，且不建锁文件", () => {
  const ROOT = makeTempDir("b05-native-skip");
  try {
    const FAKE_PREFIX = path.join(ROOT, "data/data/ha.chi.neo/files/usr");
    const FAKE_HOME = path.join(ROOT, "data/data/ha.chi.neo/files/home");
    const foreignMirror = "lib/racket/compiled/data/data/cc.codroid/files/usr/share/racket";
    fs.mkdirSync(path.join(FAKE_PREFIX, foreignMirror), { recursive: true });
    fs.mkdirSync(FAKE_HOME, { recursive: true });
    fs.writeFileSync(path.join(FAKE_PREFIX, `${foreignMirror}/keep.zo`), Buffer.from("KEEP-NATIVE"));
    fs.writeFileSync(path.join(FAKE_PREFIX, ".devkit-manifest"), `deadbeef 11 ${foreignMirror}/keep.zo\n`);

    const script = `
      const { healNestedMirrors } = await import(${JSON.stringify(new URL("../gw/reconcile.mjs", import.meta.url).href)});
      const res = healNestedMirrors(process.env.CCAPP_PREFIX, process.env.CCAPP_PREFIX, { scanMetadata: true });
      console.log(JSON.stringify(res));
    `;
    const runEnv = { ...process.env, CCAPP_TEST: "1", CCAPP_PREFIX: FAKE_PREFIX, PREFIX: FAKE_PREFIX, CCAPP_HOME: FAKE_HOME, HOME: FAKE_HOME };
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], { env: runEnv, encoding: "utf8", timeout: 20000 });
    assert.equal(r.status, 0, `native skip failed:\n${r.stdout}\n${r.stderr}`);
    assert.deepEqual(JSON.parse(r.stdout.trim()), { movedDirs: 0, movedFiles: 0, syncedMeta: 0 });
    assert.equal(fs.existsSync(path.join(FAKE_PREFIX, `${foreignMirror}/keep.zo`)), true, "ha.chi.neo 镜像文件不得被移动");
    assert.equal(fs.existsSync(path.join(FAKE_PREFIX, "tmp/.mirror-heal.lock")), false, "ha.chi.neo 不得创建锁文件");
  } finally {
    fs.rmSync(ROOT, { recursive: true, force: true });
  }
});

test("beta05-audit: 组件 files/components/<id>.json 镜像缺失触发深度自愈并原子同步（跳过软链 JSON）", () => {
  const ROOT = makeTempDir("b05-comp-json-heal");
  try {
    const FILES = path.join(ROOT, "data/user/0/ha.chi.codnexture/files");
    const FAKE_PREFIX = path.join(FILES, "usr");
    const FAKE_HOME = path.join(FILES, "home");
    const COMP_DIR = path.join(FILES, "components");
    const SHA = "d".repeat(64);
    fs.mkdirSync(path.join(FAKE_PREFIX, "libexec/devkit/modules/base"), { recursive: true });
    fs.mkdirSync(COMP_DIR, { recursive: true });
    fs.mkdirSync(FAKE_HOME, { recursive: true });
    fs.writeFileSync(path.join(FAKE_PREFIX, ".devkit-ok"), JSON.stringify({ sha256: SHA }) + "\n");
    fs.writeFileSync(path.join(FILES, ".agy-uninstalled"), "1\n");
    fs.writeFileSync(path.join(FILES, ".codex-uninstalled"), "1\n");
    fs.writeFileSync(path.join(FAKE_PREFIX, "libexec/devkit/modules.json"), JSON.stringify({
      snapshot: "b05-comp",
      modules: [{ id: "base", kind: "base", dir: "libexec/devkit/modules/base" }],
    }));

    // 仅在组件 JSON 中记录的非标准镜像根，磁盘文件仍在旧 ha.chi.neo 镜像目录，而组件 JSON 记着新路径（触发 comp-files/comp-shared -> sawMirrorMissing）
    const OLD_C = "lib/compcustom/compiled/data/data/ha.chi.neo/files/usr/share";
    const NEW_C = "lib/compcustom/compiled/data/user/0/ha.chi.codnexture/files/usr/share";
    const OLD_S = "lib/compshared/compiled/data/data/ha.chi.neo/files/usr/lib";
    const NEW_S = "lib/compshared/compiled/data/user/0/ha.chi.codnexture/files/usr/lib";
    fs.mkdirSync(path.join(FAKE_PREFIX, OLD_C), { recursive: true });
    fs.mkdirSync(path.join(FAKE_PREFIX, OLD_S), { recursive: true });
    fs.writeFileSync(path.join(FAKE_PREFIX, `${OLD_C}/tool.zo`), Buffer.from("COMP-ZO"));
    fs.writeFileSync(path.join(FAKE_PREFIX, `${OLD_S}/shared.zo`), Buffer.from("SHARED-ZO"));

    // 组件 A 的 files 写新路径（磁盘在旧路径，触发 sawMirrorMissing），同时另有一条旧路径在 shared 中验证同步回写
    const compAPath = path.join(COMP_DIR, "demo-comp.json");
    fs.writeFileSync(compAPath, JSON.stringify({
      state: "ok", base: SHA, bin: [],
      files: [`${NEW_C}/tool.zo`],
      shared: [`${OLD_S}/shared.zo`],
    }) + "\n");
    // 软链组件 JSON（指向外部文件）必须被跳过，绝不覆写外部目标
    const outsideJson = path.join(ROOT, "outside-comp.json");
    const outsideOrig = JSON.stringify({ state: "ok", base: SHA, files: [`${OLD_C}/tool.zo`] }) + "\n";
    fs.writeFileSync(outsideJson, outsideOrig);
    fs.symlinkSync(outsideJson, path.join(COMP_DIR, "sym-comp.json"));

    const script = `
      const { bindAgyEnginePorts } = await import(${JSON.stringify(new URL("../gw/engine-agy-adapter.mjs", import.meta.url).href)});
      bindAgyEnginePorts();
      const { reconcileNow } = await import(${JSON.stringify(new URL("../gw/reconcile.mjs", import.meta.url).href)});
      const r = await reconcileNow();
      const bad = r.findings.filter((f) => f.level !== "info" && f.key !== "comp-unreadable:sym-comp");
      if (bad.length) throw new Error("unexpected findings: " + JSON.stringify(bad));
    `;
    const runEnv = { ...process.env, CCAPP_TEST: "1", CCAPP_PREFIX: FAKE_PREFIX, PREFIX: FAKE_PREFIX, CCAPP_HOME: FAKE_HOME, HOME: FAKE_HOME };
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], { env: runEnv, encoding: "utf8", timeout: 25000 });
    assert.equal(r.status, 0, `comp json self-heal failed:\n${r.stdout}\n${r.stderr}`);

    assert.equal(fs.readFileSync(path.join(FAKE_PREFIX, `${NEW_C}/tool.zo`), "utf8"), "COMP-ZO");
    assert.equal(fs.readFileSync(path.join(FAKE_PREFIX, `${NEW_S}/shared.zo`), "utf8"), "SHARED-ZO");
    const syncedA = JSON.parse(fs.readFileSync(compAPath, "utf8"));
    assert.deepEqual(syncedA.files, [`${NEW_C}/tool.zo`]);
    assert.deepEqual(syncedA.shared, [`${NEW_S}/shared.zo`]);
    assert.equal(fs.readFileSync(outsideJson, "utf8"), outsideOrig, "软链组件 JSON 指向的外部文件不得被改动");
  } finally {
    fs.rmSync(ROOT, { recursive: true, force: true });
  }
});

test("beta05-audit: etc/apt/sources.list 走普通文本替换（不按 dpkg .list 去重或裸包名改写）", async () => {
  const ROOT = makeTempDir("b05-sources-list");
  try {
    const stageUsr = path.join(ROOT, "stage/usr");
    fs.mkdirSync(path.join(stageUsr, "etc/apt"), { recursive: true });
    fs.mkdirSync(path.join(stageUsr, "var/lib/dpkg/info"), { recursive: true });
    const sourcesOrig = [
      "# mirror comment",
      "# mirror comment",
      "deb [trusted=yes] file:///data/data/ha.chi.neo/files/usr/apt stable main",
      "deb [trusted=yes] https://packages.termux.dev/apt/termux-main stable main",
      "# ref /data/data/ha.chi.neo",
    ].join("\n") + "\n";
    fs.writeFileSync(path.join(stageUsr, "etc/apt/sources.list"), sourcesOrig);
    fs.writeFileSync(path.join(stageUsr, "var/lib/dpkg/info/sample.list"), [
      "/data/data/ha.chi.neo",
      "/data/data/ha.chi.neo/files/usr/bin/a",
      "/data/data/ha.chi.neo/files/usr/bin/a",
    ].join("\n") + "\n");

    const toPrefix = "/data/user/0/ha.chi.codnexture/files/usr";
    await relocateCrossPkgTextAndLinks(stageUsr, ["ha.chi.neo"], toPrefix);

    const sourcesAfter = fs.readFileSync(path.join(stageUsr, "etc/apt/sources.list"), "utf8");
    const lines = sourcesAfter.trimEnd().split("\n");
    assert.equal(lines.length, 5, "sources.list 重复注释行不得被 dpkg 去重删掉");
    assert.equal(lines[0], "# mirror comment");
    assert.equal(lines[1], "# mirror comment");
    assert.equal(lines[2], `deb [trusted=yes] file://${toPrefix}/apt stable main`);
    assert.equal(lines[4], "# ref /data/data/ha.chi.neo", "非 dpkg .list 不应做裸包名行锚定替换");

    const dpkgAfter = fs.readFileSync(path.join(stageUsr, "var/lib/dpkg/info/sample.list"), "utf8").trimEnd().split("\n");
    assert.deepEqual(dpkgAfter, ["/data/user/0/ha.chi.codnexture", `${toPrefix}/bin/a`], "dpkg info *.list 仍走专用去重与改写");
  } finally {
    fs.rmSync(ROOT, { recursive: true, force: true });
  }
});

test("beta05-audit: 跨进程锁 .mirror-heal.lock（活跃锁跳过、超时陈旧锁接管）与符号链/穿越 rootRel 防护及非空目录合并", () => {
  const ROOT = makeTempDir("b05-lock-and-sec");
  try {
    const FILES = path.join(ROOT, "data/user/0/ha.chi.codnexture/files");
    const FAKE_PREFIX = path.join(FILES, "usr");
    const FAKE_HOME = path.join(FILES, "home");
    const OUTSIDE = path.join(ROOT, "outside-victim");
    const OLD_RKT = "lib/racket/compiled/data/data/ha.chi.neo/files/usr/share/racket";
    const NEW_RKT = "lib/racket/compiled/data/user/0/ha.chi.codnexture/files/usr/share/racket";
    fs.mkdirSync(path.join(FAKE_PREFIX, OLD_RKT, "sub"), { recursive: true });
    fs.mkdirSync(path.join(FAKE_PREFIX, NEW_RKT, "sub"), { recursive: true });
    fs.mkdirSync(path.join(FAKE_PREFIX, NEW_RKT, "collide-as-dir"), { recursive: true });
    fs.mkdirSync(path.join(FAKE_PREFIX, "tmp"), { recursive: true });
    fs.mkdirSync(path.join(OUTSIDE, "data/data/ha.chi.neo/files/usr/bin"), { recursive: true });
    fs.mkdirSync(FAKE_HOME, { recursive: true });

    fs.writeFileSync(path.join(FAKE_PREFIX, `${OLD_RKT}/sub/moved.zo`), "MOVED");
    fs.writeFileSync(path.join(FAKE_PREFIX, `${NEW_RKT}/sub/existing.zo`), "EXISTING");
    // 源为普通文件而目标为同名目录：必须安全跳过不抛 EISDIR
    fs.writeFileSync(path.join(FAKE_PREFIX, `${OLD_RKT}/collide-as-dir`), "FILE_OVER_DIR");
    fs.writeFileSync(path.join(FAKE_PREFIX, `${NEW_RKT}/collide-as-dir/keep.txt`), "KEEP_DIR");
    fs.writeFileSync(path.join(OUTSIDE, "data/data/ha.chi.neo/files/usr/bin/secret"), "UNTOUCHED");

    // 1) 恶意元数据条目：.. 穿越、绝对路径、符号链中间目录、符号链目标目录
    fs.symlinkSync(OUTSIDE, path.join(FAKE_PREFIX, "lib/sym-escape"));
    const symDstRoot = path.join(FAKE_PREFIX, "lib/symdst");
    fs.mkdirSync(path.join(symDstRoot, "data/data/ha.chi.neo/files/usr/bin"), { recursive: true });
    fs.mkdirSync(path.join(symDstRoot, "data/user/0"), { recursive: true });
    fs.symlinkSync(OUTSIDE, path.join(symDstRoot, "data/user/0/ha.chi.codnexture"));
    fs.writeFileSync(path.join(symDstRoot, "data/data/ha.chi.neo/files/usr/bin/a"), "SYMDST_A");

    fs.writeFileSync(path.join(FAKE_PREFIX, ".devkit-manifest"), [
      "aaaa 1 ../outside-victim/data/data/ha.chi.neo/files/usr/bin/secret",
      "bbbb 1 /etc/data/data/ha.chi.neo/files/usr/bin/x",
      "cccc 1 lib/sym-escape/data/data/ha.chi.neo/files/usr/bin/secret",
      "dddd 1 lib/symdst/data/data/ha.chi.neo/files/usr/bin/a",
    ].join("\n") + "\n");

    // 2) 活跃锁存在时 healNestedMirrors 不得改动任何文件
    const lockPath = path.join(FAKE_PREFIX, "tmp/.mirror-heal.lock");
    fs.writeFileSync(lockPath, "99999:" + Date.now() + "\n");

    const script = `
      import fs from "node:fs";
      import path from "node:path";
      const origRename = fs.renameSync;
      fs.renameSync = function(s, d) {
        for (const p of [s, d]) {
          try { if (fs.lstatSync(p).isSymbolicLink()) throw new Error("Flyme violation: " + p); }
          catch (e) { if (String(e.message || "").startsWith("Flyme violation:")) throw e; }
        }
        return origRename.call(fs, s, d);
      };
      const { healNestedMirrors } = await import(${JSON.stringify(new URL("../gw/reconcile.mjs", import.meta.url).href)});
      const pfx = process.env.CCAPP_PREFIX;
      const lockedRes = healNestedMirrors(pfx, pfx, { scanMetadata: true });
      const lockFile = path.join(pfx, "tmp/.mirror-heal.lock");
      const stale = new Date(Date.now() - 180_000);
      fs.utimesSync(lockFile, stale, stale);
      const healedRes = healNestedMirrors(pfx, pfx, { scanMetadata: true });
      console.log(JSON.stringify({ lockedRes, healedRes, lockLeft: fs.existsSync(lockFile) }));
    `;
    const runEnv = { ...process.env, CCAPP_TEST: "1", CCAPP_PREFIX: FAKE_PREFIX, PREFIX: FAKE_PREFIX, CCAPP_HOME: FAKE_HOME, HOME: FAKE_HOME };
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], { env: runEnv, encoding: "utf8", timeout: 25000 });
    assert.equal(r.status, 0, `lock+sec test failed:\n${r.stdout}\n${r.stderr}`);
    const out = JSON.parse(r.stdout.trim());

    assert.deepEqual(out.lockedRes, { movedDirs: 0, movedFiles: 0, syncedMeta: 0 }, "活跃锁期间必须跳过自愈");
    assert.ok(out.healedRes.movedFiles >= 1, "陈旧锁（>120s）应被清理并完成自愈");
    assert.equal(out.lockLeft, false, "自愈完成后必须在 finally 中清理锁文件");

    // 校验非空目录安全合并 & 碰撞目录保留
    assert.equal(fs.readFileSync(path.join(FAKE_PREFIX, `${NEW_RKT}/sub/moved.zo`), "utf8"), "MOVED");
    assert.equal(fs.readFileSync(path.join(FAKE_PREFIX, `${NEW_RKT}/sub/existing.zo`), "utf8"), "EXISTING");
    assert.equal(fs.readFileSync(path.join(FAKE_PREFIX, `${NEW_RKT}/collide-as-dir/keep.txt`), "utf8"), "KEEP_DIR");

    // 校验所有恶意穿越与软链目标均未被触碰
    assert.equal(fs.readFileSync(path.join(OUTSIDE, "data/data/ha.chi.neo/files/usr/bin/secret"), "utf8"), "UNTOUCHED");
    assert.equal(fs.existsSync(path.join(OUTSIDE, "files")), false, "绝不能通过符号链目标目录向外部写入");
    assert.equal(fs.readFileSync(path.join(symDstRoot, "data/data/ha.chi.neo/files/usr/bin/a"), "utf8"), "SYMDST_A");
  } finally {
    fs.rmSync(ROOT, { recursive: true, force: true });
  }
});
