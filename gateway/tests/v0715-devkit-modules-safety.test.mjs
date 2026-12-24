// v0.7.15 发版前修补回归：
// 1. 大模块安装/卸载写看门狗心跳、分批让出事件循环，完成后清心跳
// 2. 在线安装含 lib/guile 的模块后刷新 .go mtime（严格新于 .scm）
// 3. 卸载模块时，若共享运行库仍被已装组件或 pkg 包依赖，保留该共享层
// 4. 共享运行库名称消歧（devkit.mjs）
// 5. devkit.mjs unxzToFile 退出码竞态修复 + devkit.mjs / pkg.mjs GBMB phar 保护（CLI 绝对路径包装、库原样保留）
import "../gw/config.mjs";
import test, { after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import crypto from "node:crypto";
import zlib from "node:zlib";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { PREFIX } from "../gw/config.mjs";
import { _modForTest } from "../gw/modules.mjs";

const FILES = path.dirname(PREFIX);
const DK = path.join(PREFIX, "libexec/devkit");
const STAGE = path.join(FILES, "devkit-stage");
const COMP_DIR = path.join(FILES, "components");
const RUNS = path.join(COMP_DIR, ".runs");
const PKG_DIR = path.join(FILES, "pkg");
const OK = path.join(PREFIX, ".devkit-ok");
const savedOk = fs.existsSync(OK) ? fs.readFileSync(OK, "utf8") : null;
const TAR = spawnSync("sh", ["-c", "command -v tar"], { encoding: "utf8" }).stdout.trim();
const TMP = fs.mkdtempSync(path.join(os.tmpdir(), "v0715-mod-"));

function linkBin(name, target) {
  if (!target) return;
  fs.mkdirSync(path.join(PREFIX, "bin"), { recursive: true });
  const p = path.join(PREFIX, "bin", name);
  if (!fs.existsSync(p)) fs.symlinkSync(target, p);
}
if (TAR) linkBin("tar", TAR);

after(() => {
  fs.rmSync(path.join(DK, "modules.json"), { force: true });
  fs.rmSync(path.join(DK, "modules"), { recursive: true, force: true });
  fs.rmSync(path.join(PREFIX, "share", "v0715-bulk"), { recursive: true, force: true });
  fs.rmSync(path.join(PREFIX, "lib", "guile"), { recursive: true, force: true });
  fs.rmSync(path.join(PREFIX, "share", "guile"), { recursive: true, force: true });
  fs.rmSync(path.join(PREFIX, "bin", "v0715-and"), { force: true });
  fs.rmSync(path.join(PREFIX, "bin", "v0715-jdk"), { force: true });
  fs.rmSync(path.join(COMP_DIR, "comp-jdk-test.json"), { force: true });
  fs.rmSync(path.join(PKG_DIR, "installed.json"), { force: true });
  fs.rmSync(path.join(STAGE, "modhb"), { recursive: true, force: true });
  fs.rmSync(path.join(STAGE, "lib-guile"), { recursive: true, force: true });
  fs.rmSync(path.join(RUNS, "mod-modhb.installing"), { force: true });
  fs.rmSync(path.join(RUNS, "mod-lib-guile.installing"), { force: true });
  fs.rmSync(TMP, { recursive: true, force: true });
  if (savedOk == null) fs.rmSync(OK, { force: true });
  else fs.writeFileSync(OK, savedOk);
});

function buildModTar(id, dirRel, entries) {
  const root = path.join(TMP, id);
  fs.rmSync(root, { recursive: true, force: true });
  const manLines = [];
  const fileLines = [];
  for (const [rel, content, mtimeSec] of entries) {
    const abs = path.join(root, "usr", rel);
    fs.mkdirSync(path.dirname(abs), { recursive: true });
    const buf = Buffer.isBuffer(content) ? content : Buffer.from(content);
    fs.writeFileSync(abs, buf);
    if (mtimeSec) fs.utimesSync(abs, mtimeSec, mtimeSec);
    const h = crypto.createHash("sha256").update(buf).digest("hex");
    manLines.push(`${h} ${buf.length} ${rel}`);
    fileLines.push(rel);
  }
  const modDir = path.join(root, "usr", dirRel);
  fs.mkdirSync(modDir, { recursive: true });
  fs.writeFileSync(path.join(modDir, "MANIFEST"), manLines.join("\n") + "\n");
  fs.writeFileSync(path.join(modDir, "FILES"), fileLines.join("\n") + "\n");
  const gzPath = path.join(TMP, `${id}.tar.gz`);
  const r = spawnSync(TAR, ["-czf", gzPath, "-C", root, "usr"], { encoding: "utf8" });
  assert.equal(r.status, 0, r.stderr);
  const gz = fs.readFileSync(gzPath);
  const sha = crypto.createHash("sha256").update(gz).digest("hex");
  return { gz, sha };
}

test("大模块安装与卸载：写入看门狗心跳并分批让出，结束后清理心跳", { skip: TAR ? false : "无 tar" }, async () => {
  const id = "modhb", dirRel = `libexec/devkit/modules/${id}`;
  const entries = [];
  for (let i = 0; i < 320; i++) entries.push([`share/v0715-bulk/f-${i}.txt`, `payload-${i}`]);
  const { gz, sha } = buildModTar(id, dirRel, entries);
  fs.mkdirSync(DK, { recursive: true });
  fs.mkdirSync(STAGE, { recursive: true });
  fs.writeFileSync(OK, JSON.stringify({ sha256: "dk-v0715", base: "https://example.invalid/download/v1/" }));
  fs.writeFileSync(path.join(DK, "modules.json"), JSON.stringify({
    snapshot: "s-v0715",
    modules: [
      { id: "base", kind: "base", dir: "libexec/devkit" },
      { id, kind: "module", dir: dirRel, deps: ["base"], installed: 65536, gz: { file: `${id}.tar.gz`, bytes: gz.length, sha256: sha } },
    ],
  }));
  const stageGz = path.join(STAGE, `${id}-${sha.slice(0, 12)}.tar.gz`);
  fs.writeFileSync(stageGz, gz);

  const mark = path.join(RUNS, `mod-${id}.installing`);
  let sawInstallMove = false;
  const r = await _modForTest.modInstall(id);
  assert.equal(r.ok, true, JSON.stringify(r));
  const job = _modForTest.MOD_JOBS.get(id);
  const deadline = Date.now() + 15000;
  while (!(job && job.finished) && Date.now() < deadline) {
    if (fs.existsSync(mark)) {
      try {
        const j = JSON.parse(fs.readFileSync(mark, "utf8"));
        if (j.phase === "move" && j.moved >= 256 && j.at > 0 && j.gw === process.pid) sawInstallMove = true;
      } catch {}
    }
    await new Promise((ok) => setImmediate(ok));
  }
  await job.promise;
  assert.ok(job && job.finished && !job.error, `安装失败: ${job && job.error}`);
  assert.equal(sawInstallMove, true, "安装 >256 文件期间应写出 move 心跳");
  assert.equal(fs.existsSync(mark), false, "安装完成后心跳必须删掉");
  assert.ok(fs.existsSync(path.join(PREFIX, dirRel, ".ok")), "安装完成后应写 .ok");

  // 卸载同样产生心跳并在结束后清理
  let sawRemoveMove = false;
  let rmDone = false;
  const rmPromise = _modForTest.modRemove(id).finally(() => { rmDone = true; });
  const rmDeadline = Date.now() + 15000;
  while (!rmDone && Date.now() < rmDeadline) {
    if (fs.existsSync(mark)) {
      try {
        const j = JSON.parse(fs.readFileSync(mark, "utf8"));
        if (j.phase === "move" && j.moved >= 256) sawRemoveMove = true;
      } catch {}
    }
    await new Promise((ok) => setImmediate(ok));
  }
  const rm = await rmPromise;
  assert.equal(rm.ok, true, JSON.stringify(rm));
  assert.equal(sawRemoveMove, true, "卸载 >256 文件期间应写出 move 心跳");
  assert.equal(fs.existsSync(mark), false, "卸载完成后心跳必须删掉");
  assert.equal(fs.existsSync(path.join(PREFIX, "share/v0715-bulk/f-0.txt")), false);
});

test("在线安装 lib-guile 后刷新 .go 缓存时间戳，严格晚于 .scm 源码", { skip: TAR ? false : "无 tar" }, async () => {
  const id = "lib-guile", dirRel = `libexec/devkit/modules/${id}`;
  // 故意让 .go 比 .scm 旧 10 秒，模拟 tar 包时间戳顺序问题
  const scmTime = Math.floor(Date.now() / 1000) - 5;
  const goTime = scmTime - 10;
  const { gz, sha } = buildModTar(id, dirRel, [
    ["share/guile/3.0/ice-9/boot-9.scm", "(define x 1)\n", scmTime],
    ["lib/guile/3.0/ccache/ice-9/boot-9.go", "ELF-go-cache", goTime],
  ]);
  fs.mkdirSync(DK, { recursive: true });
  fs.mkdirSync(STAGE, { recursive: true });
  fs.writeFileSync(OK, JSON.stringify({ sha256: "dk-v0715", base: "https://example.invalid/download/v1/" }));
  fs.writeFileSync(path.join(DK, "modules.json"), JSON.stringify({
    snapshot: "s-v0715",
    modules: [
      { id: "base", kind: "base", dir: "libexec/devkit" },
      { id, kind: "shared", dir: dirRel, deps: ["base"], installed: 4096, gz: { file: `${id}.tar.gz`, bytes: gz.length, sha256: sha } },
    ],
  }));
  fs.writeFileSync(path.join(STAGE, `${id}-${sha.slice(0, 12)}.tar.gz`), gz);

  const r = await _modForTest.modInstall(id);
  assert.equal(r.ok, true, JSON.stringify(r));
  const job = _modForTest.MOD_JOBS.get(id);
  if (job) await job.promise;
  assert.ok(job && job.finished && !job.error, `安装失败: ${job && job.error}`);

  const scmSt = fs.statSync(path.join(PREFIX, "share/guile/3.0/ice-9/boot-9.scm"));
  const goSt = fs.statSync(path.join(PREFIX, "lib/guile/3.0/ccache/ice-9/boot-9.go"));
  assert.ok(goSt.mtimeMs > scmSt.mtimeMs, `.go (${goSt.mtimeMs}) 必须严格晚于 .scm (${scmSt.mtimeMs})`);
});

test("modRemove 卸载模块时：共享运行库仍被已装组件或 pkg 依赖则保留，无依赖时一起卸载", async () => {
  fs.mkdirSync(DK, { recursive: true });
  fs.mkdirSync(COMP_DIR, { recursive: true });
  fs.mkdirSync(PKG_DIR, { recursive: true });
  fs.writeFileSync(OK, JSON.stringify({ sha256: "dk-v0715" }));
  const setup = () => {
    fs.writeFileSync(path.join(DK, "modules.json"), JSON.stringify({
      snapshot: "s-v0715",
      modules: [
        { id: "base", kind: "base", dir: "libexec/devkit" },
        { id: "lib-openjdk-21", kind: "shared", dir: "libexec/devkit/modules/lib-openjdk-21", deps: ["base"],
          packages: [{ name: "openjdk-21", version: "21" }] },
        { id: "android", kind: "module", dir: "libexec/devkit/modules/android", deps: ["base", "lib-openjdk-21"],
          packages: [{ name: "apksigner", version: "1" }] },
      ],
    }));
    for (const [id, bin] of [["lib-openjdk-21", "bin/v0715-jdk"], ["android", "bin/v0715-and"]]) {
      const d = path.join(DK, "modules", id);
      fs.mkdirSync(d, { recursive: true });
      fs.writeFileSync(path.join(d, "MANIFEST"), `h 1 ${bin}\n`);
      fs.writeFileSync(path.join(d, "FILES"), `${bin}\n`);
      fs.writeFileSync(path.join(d, ".ok"), "{}\n");
      fs.mkdirSync(path.dirname(path.join(PREFIX, bin)), { recursive: true });
      fs.writeFileSync(path.join(PREFIX, bin), "x");
    }
  };

  // 场景 A：组件依赖 openjdk-21 → 卸 android 时必须保留 lib-openjdk-21
  setup();
  fs.writeFileSync(path.join(COMP_DIR, "comp-jdk-test.json"), JSON.stringify({
    id: "comp-jdk-test", state: "ok", base: "dk-v0715", files: [], shared: [], baseDeps: ["openjdk-21"],
  }));
  const r1 = await _modForTest.modRemove("android");
  assert.equal(r1.ok, true, JSON.stringify(r1));
  assert.deepEqual(r1.removed, ["android"]);
  assert.ok(fs.existsSync(path.join(PREFIX, "bin/v0715-jdk")), "被组件依赖的共享库文件不能删");
  assert.ok(fs.existsSync(path.join(DK, "modules/lib-openjdk-21/.ok")), "共享库 .ok 应保留");
  fs.rmSync(path.join(COMP_DIR, "comp-jdk-test.json"), { force: true });

  // 场景 B：pkg 依赖 openjdk-21 → 卸 android 时同样保留 lib-openjdk-21
  setup();
  fs.writeFileSync(path.join(PKG_DIR, "installed.json"), JSON.stringify({
    pkgs: { gradle: { deps: "openjdk-21 (>= 21)", files: [] } },
  }));
  const r2 = await _modForTest.modRemove("android");
  assert.equal(r2.ok, true, JSON.stringify(r2));
  assert.deepEqual(r2.removed, ["android"]);
  assert.ok(fs.existsSync(path.join(PREFIX, "bin/v0715-jdk")), "被 pkg 依赖的共享库文件不能删");
  fs.rmSync(path.join(PKG_DIR, "installed.json"), { force: true });

  // 场景 C：无任何组件或 pkg 依赖 → 卸 android 时一并卸掉 lib-openjdk-21
  setup();
  const r3 = await _modForTest.modRemove("android");
  assert.equal(r3.ok, true, JSON.stringify(r3));
  assert.deepEqual(r3.removed, ["android", "lib-openjdk-21"]);
  assert.equal(fs.existsSync(path.join(PREFIX, "bin/v0715-jdk")), false, "无依赖的共享库应一并卸载");
});

function buildUstar(entries) {
  const chunks = [];
  for (const { name, type = "0", mode = 0o644, data = Buffer.alloc(0) } of entries) {
    const body = Buffer.isBuffer(data) ? data : Buffer.from(data);
    const size = type === "0" ? body.length : 0;
    const h = Buffer.alloc(512);
    h.write(name.slice(0, 100), 0);
    h.write(mode.toString(8).padStart(7, "0") + "\0", 100);
    h.write("0000000\0", 108);
    h.write("0000000\0", 116);
    h.write(size.toString(8).padStart(11, "0") + "\0", 124);
    h.write("00000000000\0", 136);
    h.write("        ", 148);
    h.write(type, 156);
    h.write("ustar\0", 257);
    h.write("00", 263);
    let sum = 0;
    for (const b of h) sum += b;
    h.write(sum.toString(8).padStart(6, "0") + "\0 ", 148);
    chunks.push(h);
    if (size) {
      chunks.push(body);
      const rem = size % 512;
      if (rem) chunks.push(Buffer.alloc(512 - rem));
    }
  }
  chunks.push(Buffer.alloc(1024));
  return Buffer.concat(chunks);
}

function buildAr(members) {
  const chunks = [Buffer.from("!<arch>\n")];
  for (const { name, data } of members) {
    const body = Buffer.isBuffer(data) ? data : Buffer.from(data);
    const hdr = Buffer.alloc(60, 0x20);
    hdr.write(name.slice(0, 16), 0);
    hdr.write("0", 16);
    hdr.write("0", 28);
    hdr.write("0", 34);
    hdr.write("100644", 40);
    hdr.write(String(body.length), 48);
    hdr.write("`\n", 58);
    chunks.push(hdr, body);
    if (body.length % 2 === 1) chunks.push(Buffer.from("\n"));
  }
  return Buffer.concat(chunks);
}

function readTarEntries(buf) {
  const str = (b) => { const i = b.indexOf(0); return b.subarray(0, i < 0 ? b.length : i).toString("utf8"); };
  const out = new Map();
  for (let off = 0; off + 512 <= buf.length;) {
    const h = buf.subarray(off, off + 512);
    if (h.every((x) => x === 0)) break;
    const size = parseInt(str(h.subarray(124, 136)).trim() || "0", 8);
    const type = String.fromCharCode(h[156] || 48);
    const name = str(h.subarray(0, 100));
    const mode = parseInt(str(h.subarray(100, 108)).trim() || "0", 8);
    const data = Buffer.from(buf.subarray(off + 512, off + 512 + size));
    off += 512 + Math.ceil(size / 512) * 512;
    out.set(name, { type, mode, data });
  }
  return out;
}

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");
const DEVKIT_SCRIPT = path.join(REPO_ROOT, "devkit/devkit.mjs");
const PKG_SCRIPT = path.join(REPO_ROOT, "android/assets/bin/pkg.mjs");

test("行为回归：devkit.mjs GBMB phar 保护（CLI 绝对路径包装 + 库原样保留）与 unxzToFile 退出码竞态", () => {
  const shBin = fs.existsSync("/system/bin/sh") ? "/system/bin/sh" : "/bin/sh";
  const work = path.join(TMP, "devkit-phar-unxz");
  const cacheDir = path.join(work, "cache");
  const outOk = path.join(work, "out-ok");
  const outFail = path.join(work, "out-fail");
  const bootOk = path.join(work, "boot-ok");
  const bootFail = path.join(work, "boot-fail");
  fs.mkdirSync(cacheDir, { recursive: true });
  fs.mkdirSync(path.join(bootOk, "bin"), { recursive: true });
  fs.mkdirSync(path.join(bootFail, "bin"), { recursive: true });

  const cliPhar = Buffer.concat([
    Buffer.from("#!/data/data/com.termux/files/usr/bin/php\n<?php __HALT_COMPILER(); ?>"),
    Buffer.alloc(40, 0x42),
    Buffer.from("GBMB"),
  ]);
  const libPhar = Buffer.concat([
    Buffer.from("#!/data/data/com.termux/files/usr/bin/php\n<?php /* /data/data/com.termux/ lib */ ?>"),
    Buffer.alloc(40, 0x55),
    Buffer.from("GBMB"),
  ]);
  const plainSh = Buffer.from("#!/data/data/com.termux/files/usr/bin/sh\necho /data/data/com.termux/files/usr\n");

  const rawDataTar = buildUstar([
    { name: "./data/data/com.termux/files/usr/bin/", type: "5", mode: 0o755 },
    { name: "./data/data/com.termux/files/usr/bin/mycomposer", type: "0", mode: 0o755, data: cliPhar },
    { name: "./data/data/com.termux/files/usr/share/php/", type: "5", mode: 0o755 },
    { name: "./data/data/com.termux/files/usr/share/php/foo.phar", type: "0", mode: 0o644, data: libPhar },
    { name: "./data/data/com.termux/files/usr/bin/plain-sh", type: "0", mode: 0o755, data: plainSh },
  ]);
  const ctrlGz = zlib.gzipSync(buildUstar([]));
  const deb = buildAr([
    { name: "debian-binary", data: "2.0\n" },
    { name: "control.tar.gz", data: ctrlGz },
    { name: "data.tar.xz", data: rawDataTar },
  ]);
  const debSha = crypto.createHash("sha256").update(deb).digest("hex");
  const debName = "demo-phar_1.0.0_aarch64.deb";
  fs.writeFileSync(path.join(cacheDir, debName), deb);

  const planFile = path.join(work, "modules.plan.json");
  fs.writeFileSync(planFile, JSON.stringify({
    snapshot: "test-snap",
    base: "base",
    full: ["demo-phar"],
    records: {
      "demo-phar": {
        version: "1.0.0", license: "MIT", file: `pool/main/d/demo-phar/${debName}`,
        sha256: debSha, size: deb.length, isize: 4096, source: "demo-phar", homepage: "", deps: "", repo: "main",
      },
    },
    blocks: [
      { id: "testmod", kind: "module", deps: [], packages: ["demo-phar"] },
    ],
  }));

  // 1) 成功路径：stdout 写完先关闭（out finish 早于 child exit），随后子进程退出 0 -> 必须正常完成并校验 phar 保护
  const xzOk = path.join(bootOk, "bin/xz");
  fs.writeFileSync(xzOk, `#!${shBin}\nif [ "$1" = "--version" ]; then echo "xz fake"; exit 0; fi\ncat\nexec 1>&-\nsleep 0.03\nexit 0\n`, { mode: 0o755 });
  const rOk = spawnSync(process.execPath, [
    DEVKIT_SCRIPT, "build", "--block", "testmod", "--plan", planFile,
    "--target", "ha.chi.neo", "--out", outOk, "--cache", cacheDir,
  ], {
    env: { ...process.env, DEVKIT_BOOT: bootOk, PATH: `${path.join(bootOk, "bin")}:${process.env.PATH || ""}` },
    encoding: "utf8",
  });
  assert.equal(rOk.status, 0, `devkit build 应成功:\n${rOk.stdout}\n${rOk.stderr}`);

  const entries = readTarEntries(fs.readFileSync(path.join(outOk, "devkit-testmod-ha.chi.neo.tar")));
  const wrap = entries.get("usr/bin/mycomposer");
  const pharBin = entries.get("usr/bin/mycomposer.phar");
  const libOut = entries.get("usr/share/php/foo.phar");
  const plainOut = entries.get("usr/bin/plain-sh");
  assert.ok(wrap && pharBin && libOut && plainOut, `产出 tar 缺条目: ${JSON.stringify([...entries.keys()])}`);
  const wrapTxt = wrap.data.toString("utf8");
  assert.ok(wrapTxt.startsWith("#!/data/data/ha.chi.neo/files/usr/bin/sh\n"), wrapTxt);
  assert.ok(wrapTxt.includes('PHP="/data/data/ha.chi.neo/files/usr/bin/php"'), wrapTxt);
  assert.ok(wrapTxt.includes('PHAR="/data/data/ha.chi.neo/files/usr/bin/mycomposer.phar"'), wrapTxt);
  assert.ok(wrapTxt.includes('exec /system/bin/linker64 "$PHP" "$PHAR" "$@"'), wrapTxt);
  assert.ok(wrapTxt.includes('exec "$PHP" "$PHAR" "$@"'), wrapTxt);
  assert.ok(pharBin.data.equals(cliPhar), "CLI GBMB phar 原始字节与签名必须丝毫不改");
  assert.ok(libOut.data.equals(libPhar), "库 .phar 必须原样保留、字节完全一致");
  assert.equal(entries.has("usr/share/php/foo.phar.phar"), false, "库 .phar 不应再套 .phar 后缀或生成包装脚本");
  assert.equal(plainOut.data.toString("utf8"), "#!/data/data/ha.chi.neo/files/usr/bin/sh\necho /data/data/ha.chi.neo/files/usr\n");

  // 2) 竞态路径：stdout 完整吐出并关闭（out finish 先触发），子进程延迟后非零退出 7 -> unxzToFile 必须等到 child exit 并失败
  const xzFail = path.join(bootFail, "bin/xz");
  fs.writeFileSync(xzFail, `#!${shBin}\nif [ "$1" = "--version" ]; then echo "xz fake"; exit 0; fi\ncat\nexec 1>&-\nsleep 0.08\nexit 7\n`, { mode: 0o755 });
  const rFail = spawnSync(process.execPath, [
    DEVKIT_SCRIPT, "build", "--block", "testmod", "--plan", planFile,
    "--target", "ha.chi.neo", "--out", outFail, "--cache", cacheDir,
  ], {
    env: { ...process.env, DEVKIT_BOOT: bootFail, PATH: `${path.join(bootFail, "bin")}:${process.env.PATH || ""}` },
    encoding: "utf8",
  });
  assert.notEqual(rFail.status, 0, "xz 子进程在 out finish 之后非零退出时，unxzToFile 必须报错而非成功");
  assert.match(rFail.stderr + rFail.stdout, /xz -dc 退出码 7/);
});

test("行为回归：devkit.mjs modules --merge 为不同共享运行库层生成消歧名称", () => {
  const work = path.join(TMP, "devkit-shared-name");
  const outDir = path.join(work, "out");
  fs.mkdirSync(outDir, { recursive: true });
  const planFile = path.join(work, "modules.plan.json");
  const plan = {
    snapshot: "snap-test",
    base: "base",
    full: [],
    blocks: [
      { id: "base", kind: "base", deps: [], packages: [] },
      { id: "lib-openjdk-21", kind: "shared", deps: ["base"], users: ["android", "jvm"], packages: [] },
      { id: "lib-guile", kind: "shared", deps: ["base"], users: ["build", "debug"], packages: [] },
    ],
  };
  fs.writeFileSync(planFile, JSON.stringify(plan));
  for (const b of plan.blocks) {
    fs.writeFileSync(path.join(outDir, `MANIFEST-${b.id}`), "");
    fs.writeFileSync(path.join(outDir, `module-${b.id}.lock.json`), JSON.stringify({
      id: b.id, kind: b.kind, deps: b.deps, users: b.users || [],
      target: "ha.chi.neo", dir: b.kind === "base" ? "libexec/devkit" : `libexec/devkit/modules/${b.id}`,
      gz: { file: `${b.id}.tar.gz`, bytes: 128, sha256: "0".repeat(64) },
      tar: { file: `${b.id}.tar`, bytes: 256, sha256: "0".repeat(64) },
      installed: 256, files: 0, commands: [], firstRun: [], alternatives: [], packages: [],
    }));
  }

  // 离线 preload：仅桩掉 loadRepo 的 fetch 与 pgp 验签，真实执行 devkit.mjs modules --plan --merge
  const preload = path.join(work, "offline-preload.mjs");
  fs.writeFileSync(preload, `
import zlib from "node:zlib";
import crypto from "node:crypto";
import { register } from "node:module";
const hookSrc = "export async function load(url, ctx, next) { if (url.endsWith('/devkit/pgp.mjs')) return { format: 'module', shortCircuit: true, source: 'export const TERMUX_KEYS = []; export function verifyDetached() { return true; }' }; return next(url, ctx); }";
register("data:text/javascript;base64," + Buffer.from(hookSrc).toString("base64"));
const pkgGz = zlib.gzipSync(Buffer.from(""));
const gzSha = crypto.createHash("sha256").update(pkgGz).digest("hex");
const relText = "Date: Thu, 01 Jan 2026 00:00:00 UTC\\nSHA256:\\n " + gzSha + " " + pkgGz.length + " main/binary-aarch64/Packages.gz\\n " + gzSha + " " + pkgGz.length + " stable/binary-aarch64/Packages.gz\\n";
globalThis.fetch = async (url) => {
  const s = String(url);
  if (s.endsWith("/Packages.gz")) return new Response(pkgGz, { status: 200 });
  if (s.endsWith("/Release.gpg")) return new Response("sig", { status: 200 });
  if (s.endsWith("/Release")) return new Response(relText, { status: 200 });
  return new Response("not found", { status: 404 });
};
`);
  const r = spawnSync(process.execPath, [
    "--import", preload, DEVKIT_SCRIPT, "modules",
    "--plan", planFile, "--merge", "--target", "ha.chi.neo", "--out", outDir,
  ], { encoding: "utf8" });
  assert.equal(r.status, 0, `devkit modules --merge 应成功:\n${r.stdout}\n${r.stderr}`);
  const mj = JSON.parse(fs.readFileSync(path.join(outDir, "modules.json"), "utf8"));
  const jdk = mj.modules.find((m) => m.id === "lib-openjdk-21");
  const guile = mj.modules.find((m) => m.id === "lib-guile");
  assert.deepEqual(jdk?.name, { zh: "共享运行库（openjdk-21）", en: "Shared libraries (openjdk-21)" });
  assert.deepEqual(guile?.name, { zh: "共享运行库（guile）", en: "Shared libraries (guile)" });
});

test("行为回归：pkg.mjs GBMB phar 保护（CLI 绝对路径包装 + W^X linker64 回退 + 库 .phar 原样保留）", { skip: TAR ? false : "无 tar" }, () => {
  const work = path.join(TMP, "pkg-phar-roundtrip");
  const vFiles = "/data/data/aa.test.pk/files";
  const rFiles = path.join(work, "files");
  const rUsr = path.join(rFiles, "usr");
  const rPkg = path.join(rFiles, "pkg");
  fs.mkdirSync(path.join(rUsr, "bin"), { recursive: true });
  fs.mkdirSync(path.join(rPkg, "index"), { recursive: true });
  fs.mkdirSync(path.join(rPkg, "cache"), { recursive: true });
  fs.symlinkSync(TAR, path.join(rUsr, "bin/tar"));
  fs.writeFileSync(path.join(rUsr, ".devkit-ok"), JSON.stringify({ sha256: "dk-pkg-test" }));

  const cliPhar = Buffer.concat([
    Buffer.from("#!/data/data/com.termux/files/usr/bin/php\n<?php __HALT_COMPILER(); ?>"),
    Buffer.alloc(40, 0x33),
    Buffer.from("GBMB"),
  ]);
  const libPhar = Buffer.concat([
    Buffer.from("#!/data/data/com.termux/files/usr/bin/php\n<?php /* /data/data/com.termux/ lib */ ?>"),
    Buffer.alloc(40, 0x44),
    Buffer.from("GBMB"),
  ]);
  const plainSh = Buffer.from("#!/data/data/com.termux/files/usr/bin/sh\necho /data/data/com.termux/files/usr\n");

  const dataGz = zlib.gzipSync(buildUstar([
    { name: "./data/data/com.termux/files/usr/bin/", type: "5", mode: 0o755 },
    { name: "./data/data/com.termux/files/usr/bin/mycomposer", type: "0", mode: 0o755, data: cliPhar },
    { name: "./data/data/com.termux/files/usr/share/php/", type: "5", mode: 0o755 },
    { name: "./data/data/com.termux/files/usr/share/php/foo.phar", type: "0", mode: 0o644, data: libPhar },
    { name: "./data/data/com.termux/files/usr/bin/plain-sh", type: "0", mode: 0o755, data: plainSh },
  ]));
  const ctrlGz = zlib.gzipSync(buildUstar([]));
  const deb = buildAr([
    { name: "debian-binary", data: "2.0\n" },
    { name: "control.tar.gz", data: ctrlGz },
    { name: "data.tar.gz", data: dataGz },
  ]);
  const debSha = crypto.createHash("sha256").update(deb).digest("hex");
  const debName = "demo-phar_1.0.0_aarch64.deb";
  fs.writeFileSync(path.join(rPkg, "cache", debName), deb);

  const now = Date.now();
  fs.writeFileSync(path.join(rPkg, "index/main.json"), JSON.stringify({
    at: now, date: "test", from: "https://example.invalid/",
    pkgs: {
      "demo-phar": { v: "1.0.0", f: `pool/main/d/demo-phar/${debName}`, h: debSha, s: deb.length, i: 4096, d: "", p: "", t: "phar test", hp: "" },
    },
  }));
  fs.writeFileSync(path.join(rPkg, "index/glibc.json"), JSON.stringify({ at: now, date: "test", from: "https://example.invalid/", pkgs: {} }));
  fs.writeFileSync(path.join(rPkg, "index/x11.json"), JSON.stringify({ at: now, date: "test", from: "https://example.invalid/", pkgs: {} }));

  const preload = path.join(work, "pkg-sandbox.mjs");
  fs.writeFileSync(preload, `
import fs from "node:fs";
import cp from "node:child_process";
import { syncBuiltinESMExports } from "node:module";
const V = ${JSON.stringify(vFiles)};
const R = ${JSON.stringify(rFiles)};
const map = (x) => (typeof x === "string" && (x === V || x.startsWith(V + "/")) ? R + x.slice(V.length) : x);
for (const fn of ["existsSync","mkdirSync","rmSync","readFileSync","writeFileSync","openSync","statSync","lstatSync","readdirSync","chmodSync","unlinkSync","readlinkSync","realpathSync","statfsSync","rmdirSync"]) {
  const orig = fs[fn];
  fs[fn] = function (p, ...rest) { return orig.call(this, map(p), ...rest); };
}
for (const fn of ["renameSync","symlinkSync"]) {
  const orig = fs[fn];
  fs[fn] = function (a, b, ...rest) { return orig.call(this, fn === "renameSync" ? map(a) : a, map(b), ...rest); };
}
const origSpawn = cp.spawnSync;
cp.spawnSync = function (cmd, args = [], opts) {
  return origSpawn.call(this, map(cmd), Array.isArray(args) ? args.map(map) : args, opts);
};
syncBuiltinESMExports();
`);

  const pkgBinDir = path.join(work, "bin");
  fs.mkdirSync(pkgBinDir, { recursive: true });
  fs.copyFileSync(PKG_SCRIPT, path.join(pkgBinDir, "pkg.mjs"));
  fs.copyFileSync(path.join(REPO_ROOT, "devkit/pgp.mjs"), path.join(pkgBinDir, "pgp.mjs"));
  fs.copyFileSync(path.join(REPO_ROOT, "devkit/zip-relocate.mjs"), path.join(pkgBinDir, "zip-relocate.mjs"));
  fs.copyFileSync(path.join(REPO_ROOT, "android/assets/bin/lockcheck.mjs"), path.join(pkgBinDir, "lockcheck.mjs"));
  fs.copyFileSync(path.join(REPO_ROOT, "android/assets/bin/cli-i18n.mjs"), path.join(pkgBinDir, "cli-i18n.mjs"));

  const r = spawnSync(process.execPath, [
    "--import", preload, path.join(pkgBinDir, "pkg.mjs"), "install", "--unverified", "demo-phar",
  ], {
    env: { ...process.env, PREFIX: `${vFiles}/usr`, CCAPP_PREFIX: `${vFiles}/usr`, HOME: work },
    encoding: "utf8",
  });
  assert.equal(r.status, 0, `pkg install 应成功:\n${r.stdout}\n${r.stderr}`);

  const wrapTxt = fs.readFileSync(path.join(rUsr, "bin/mycomposer"), "utf8");
  assert.ok(wrapTxt.startsWith("#!/system/bin/sh\n"), wrapTxt);
  assert.ok(wrapTxt.includes('PHP="/data/data/aa.test.pk/files/usr/bin/php"'), wrapTxt);
  assert.ok(wrapTxt.includes('PHAR="/data/data/aa.test.pk/files/usr/bin/mycomposer.phar"'), wrapTxt);
  assert.ok(wrapTxt.includes('[ -n "$CCAPP_BIONIC_PRELOAD" ] && export LD_PRELOAD="$CCAPP_BIONIC_PRELOAD"'), wrapTxt);
  assert.ok(wrapTxt.includes('export TERMUX_EXEC__PROC_SELF_EXE="$PHP"'), wrapTxt);
  assert.ok(wrapTxt.includes('exec /system/bin/linker64 "$PHP" "$PHAR" "$@"'), wrapTxt);
  assert.ok(wrapTxt.includes('exec "$PHP" "$PHAR" "$@"'), wrapTxt);
  assert.ok(fs.readFileSync(path.join(rUsr, "bin/mycomposer.phar")).equals(cliPhar), "CLI GBMB phar 原件必须逐字节未改");
  assert.ok(fs.readFileSync(path.join(rUsr, "share/php/foo.phar")).equals(libPhar), "库 .phar 必须逐字节保留");
  assert.equal(fs.existsSync(path.join(rUsr, "share/php/foo.phar.phar")), false, "库 .phar 不应改名或包装");
  assert.equal(fs.readFileSync(path.join(rUsr, "bin/plain-sh"), "utf8"), "#!/data/data/aa.test.pk/files/usr/bin/sh\necho /data/data/aa.test.pk/files/usr\n");
  const installed = JSON.parse(fs.readFileSync(path.join(rPkg, "installed.json"), "utf8"));
  assert.equal(installed.pkgs?.["demo-phar"]?.state, "ok");
});
