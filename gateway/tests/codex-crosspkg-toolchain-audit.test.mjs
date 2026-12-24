// Pillar 2: 跨包工具链与原生加载器加固回归测试
// 覆盖：
//   1. exec-shim.c (glibc -nostdlib & bionic -DBIONIC) + loader-run.c：16KB PT_LOAD 对齐、零 RWE、零 libc 依赖(-nostdlib)
//   2. exec-shim.c & loader-run.c 行为审计：
//      (a) 异包路径 /data/data/ha.chi.neo/files/usr/... 在 $PREFIX/<subpath> 存在（或源不存在）时准确改写
//      (b) 当 PREFIX=/tmp/empty-stage 指向空暂存目录时，绝不把已存在的真实可执行文件改写为不存在路径导致 ENOENT
//   3. pkg.mjs 跨包重定位审计（ha.chi.codnexture 17B + 超长包名无 ha.chi.neo 静默回退 + 跨包环境变量与品牌推导）
//   4. comp-compat.mjs 审计（android-build JAVA_HOME 探测与异包/realpath 阻断、kotlinc Jansi/Bionic 防护、syncCrossPkgEnv）
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import zlib from "node:zlib";
import { execFileSync, spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import {
  ANDROID_BUILD_MARKER,
  KOTLINC_MARKER,
  applyComponentCompatPatches,
  detectJavaHome,
  extractAndroidPkg,
  patchAndroidBuildScript,
  patchKotlincScript,
  syncCrossPkgEnv,
  syncJavaHomeEnv,
} from "../gw/comp-compat.mjs";
import { crc32 } from "../../devkit/zip-relocate.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "../..");
const SH = fs.existsSync("/system/bin/sh") ? "/system/bin/sh" : "/bin/sh";
const TMP_BASE = fs.realpathSync(process.env.CCAPP_TMP || process.env.TMPDIR || os.tmpdir());
const WORK = fs.mkdtempSync(path.join(TMP_BASE, "cx-pillar2-"));
after(() => fs.rmSync(WORK, { recursive: true, force: true }));

function findTool(candidates) {
  for (const name of candidates) {
    const r = spawnSync(SH, ["-c", `command -v "${name}"`], { encoding: "utf8" });
    const p = (r.stdout || "").trim();
    if (r.status === 0 && p) return p;
  }
  return "";
}

const CC = findTool(["clang", "cc", "gcc"]);
const CAN_BUILD_HOST_SHIM = Boolean(CC) && process.arch === "arm64";
const CLANG = findTool(["clang"]);
const READELF = findTool(["readelf", "llvm-readelf"]);
const TAR = findTool(["tar"]);
const GZIP = findTool(["gzip"]);
const PYTHON3 = findTool(["python3"]);
const BASH = findTool(["bash"]);
const REAL_NODE = fs.realpathSync(process.execPath);
const HOST_PREFIX = process.env.PREFIX && fs.existsSync(path.join(process.env.PREFIX, "bin"))
  ? process.env.PREFIX.replace(/\/+$/, "")
  : path.dirname(path.dirname(REAL_NODE));

// 缓存编译产物，避免重复编译并可供 pkg.mjs 子进程按新 exec-shim 运行
let compiledCache = null;
function compileNativeShims() {
  if (compiledCache) return compiledCache;
  if (!CAN_BUILD_HOST_SHIM) return null;
  const outDir = path.join(WORK, "native-build");
  fs.mkdirSync(outDir, { recursive: true });
  const shimSrc = path.join(REPO, "android/native/exec-shim.c");
  const runSrc = path.join(REPO, "android/native/loader-run.c");
  const outGlibc = path.join(outDir, "libccexecshim.so");
  const outBionic = path.join(outDir, "libccexecshimb.so");
  const outRun = path.join(outDir, "libccrun.so");

  execFileSync(CC, [
    "-O2", "-Wall", "-Wextra", "-Werror", "-shared", "-fPIC", "-nostdlib", "-fno-stack-protector",
    "-Wl,-z,noexecstack", "-Wl,--hash-style=both",
    "-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384",
    "-o", outGlibc, shimSrc,
  ], { stdio: "pipe" });

  execFileSync(CC, [
    "-DBIONIC", "-O2", "-Wall", "-Wextra", "-Werror", "-shared", "-fPIC", "-fno-stack-protector",
    "-Wl,-z,noexecstack", "-Wl,--hash-style=both",
    "-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384",
    "-o", outBionic, shimSrc, "-ldl",
  ], { stdio: "pipe" });

  execFileSync(CC, [
    "-O2", "-Wall", "-Wextra", "-Werror",
    "-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384",
    "-o", outRun, runSrc,
  ], { stdio: "pipe" });

  // C 测试驱动：先用宿主合法 PREFIX 启起来（加载新编 libccexecshimb.so），再在进程内 setenv("PREFIX", ...) 后调 execve/execvp
  const harnessSrc = path.join(outDir, "exec-harness.c");
  const harnessBin = path.join(outDir, "exec-harness");
  fs.writeFileSync(harnessSrc, `#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
int main(int argc, char **argv) {
  if (argc < 4) return 2;
  const char *pf = argv[1];
  const char *mode = argv[2];
  const char *target = argv[3];
  if (strcmp(pf, "-") == 0) unsetenv("PREFIX");
  else setenv("PREFIX", pf, 1);
  char **av = calloc((size_t)(argc - 2), sizeof(char *));
  if (!av) return 3;
  for (int i = 3; i < argc; i++) av[i - 3] = argv[i];
  av[argc - 3] = NULL;
  if (strcmp(mode, "execve") == 0) {
    extern char **environ;
    execve(target, av, environ);
    perror("execve");
    return 99;
  }
  if (strcmp(mode, "execvp") == 0) {
    execvp(target, av);
    perror("execvp");
    return 99;
  }
  return 2;
}
`);
  execFileSync(CC, ["-O2", "-Wall", "-Wextra", "-Werror", "-o", harnessBin, harnessSrc], { stdio: "pipe" });

  const termuxPreload = String(process.env.CCAPP_BIONIC_PRELOAD || process.env.LD_PRELOAD || "")
    .split(":")
    .filter((x) => x && !x.endsWith("libccexecshimb.so") && !x.endsWith("libccexecshim.so"))
    .join(":");
  const mergedPreload = termuxPreload ? `${outBionic}:${termuxPreload}` : outBionic;
  compiledCache = { outGlibc, outBionic, outRun, harnessBin, mergedPreload };
  return compiledCache;
}

// 构造简易 tar/ar/zip 夹具（供 pkg.mjs 端到端测试）
function tarOctal(val, width) {
  const s = val.toString(8).padStart(width - 1, "0");
  return Buffer.from(`${s}\0`, "ascii");
}
function buildUstar(entries) {
  const chunks = [];
  for (const e of entries) {
    const hdr = Buffer.alloc(512, 0);
    Buffer.from(e.name, "utf8").copy(hdr, 0, 0, Math.min(100, Buffer.byteLength(e.name)));
    tarOctal(e.mode ?? (e.type === "5" ? 0o755 : 0o644), 8).copy(hdr, 100);
    tarOctal(0, 8).copy(hdr, 108);
    tarOctal(0, 8).copy(hdr, 116);
    const data = e.type === "0" ? (Buffer.isBuffer(e.data) ? e.data : Buffer.from(e.data || "", "utf8")) : Buffer.alloc(0);
    tarOctal(data.length, 12).copy(hdr, 124);
    tarOctal(Math.floor(Date.now() / 1000), 12).copy(hdr, 136);
    hdr.fill(0x20, 148, 156);
    hdr[156] = (e.type || "0").charCodeAt(0);
    if (e.linkname) Buffer.from(e.linkname, "utf8").copy(hdr, 157, 0, Math.min(100, Buffer.byteLength(e.linkname)));
    Buffer.from("ustar\0", "ascii").copy(hdr, 257);
    Buffer.from("00", "ascii").copy(hdr, 263);
    let sum = 0;
    for (let i = 0; i < 512; i++) sum += hdr[i];
    Buffer.from(`${sum.toString(8).padStart(6, "0")}\0 `, "ascii").copy(hdr, 148);
    chunks.push(hdr);
    if (data.length) {
      chunks.push(data);
      const pad = (512 - (data.length % 512)) % 512;
      if (pad) chunks.push(Buffer.alloc(pad, 0));
    }
  }
  chunks.push(Buffer.alloc(1024, 0));
  return Buffer.concat(chunks);
}
function buildAr(members) {
  const chunks = [Buffer.from("!<arch>\n", "ascii")];
  for (const m of members) {
    const data = Buffer.isBuffer(m.data) ? m.data : Buffer.from(m.data, "utf8");
    const hdr = Buffer.from(
      `${m.name.padEnd(16, " ").slice(0, 16)}${"0".padEnd(12, " ")}${"0".padEnd(6, " ")}${"0".padEnd(6, " ")}${"100644".padEnd(8, " ")}${String(data.length).padEnd(10, " ")}\`\n`,
      "ascii",
    );
    chunks.push(hdr, data);
    if (data.length % 2 === 1) chunks.push(Buffer.from("\n", "ascii"));
  }
  return Buffer.concat(chunks);
}
function makeFakeElf(str) {
  return Buffer.concat([
    Buffer.from([0x7f, 0x45, 0x4c, 0x46, 2, 1, 1, 0]),
    Buffer.alloc(24, 0),
    Buffer.from(`${str}\0`, "latin1"),
  ]);
}
function makeZip(entries) {
  const locals = [];
  const centrals = [];
  let off = 0;
  for (const e of entries) {
    const nameBuf = Buffer.from(e.name, "utf8");
    const raw = Buffer.isBuffer(e.data) ? e.data : Buffer.from(e.data, "utf8");
    const comp = zlib.deflateRawSync(raw);
    const c = crc32(raw);
    const lh = Buffer.alloc(30);
    lh.writeUInt32LE(0x04034b50, 0);
    lh.writeUInt16LE(20, 4);
    lh.writeUInt16LE(8, 8);
    lh.writeUInt32LE(c, 14);
    lh.writeUInt32LE(comp.length, 18);
    lh.writeUInt32LE(raw.length, 22);
    lh.writeUInt16LE(nameBuf.length, 26);
    locals.push(lh, nameBuf, comp);

    const ch = Buffer.alloc(46);
    ch.writeUInt32LE(0x02014b50, 0);
    ch.writeUInt16LE(20, 4);
    ch.writeUInt16LE(20, 6);
    ch.writeUInt16LE(8, 10);
    ch.writeUInt32LE(c, 16);
    ch.writeUInt32LE(comp.length, 20);
    ch.writeUInt32LE(raw.length, 24);
    ch.writeUInt16LE(nameBuf.length, 28);
    ch.writeUInt32LE(off, 42);
    centrals.push(ch, nameBuf);
    off += lh.length + nameBuf.length + comp.length;
  }
  const cdBuf = Buffer.concat(centrals);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(entries.length, 8);
  eocd.writeUInt16LE(entries.length, 10);
  eocd.writeUInt32LE(cdBuf.length, 12);
  eocd.writeUInt32LE(off, 16);
  return Buffer.concat([...locals, cdBuf, eocd]);
}
function readZipEntries(buf) {
  const out = new Map();
  let eocd = -1;
  for (let i = buf.length - 22; i >= 0; i--) {
    if (buf.readUInt32LE(i) === 0x06054b50) { eocd = i; break; }
  }
  assert.ok(eocd >= 0, "invalid zip");
  const n = buf.readUInt16LE(eocd + 10);
  let pos = buf.readUInt32LE(eocd + 16);
  for (let i = 0; i < n; i++) {
    assert.equal(buf.readUInt32LE(pos), 0x02014b50);
    const method = buf.readUInt16LE(pos + 10);
    const compSize = buf.readUInt32LE(pos + 20);
    const nlen = buf.readUInt16LE(pos + 28);
    const elen = buf.readUInt16LE(pos + 30);
    const clen = buf.readUInt16LE(pos + 32);
    const lhoff = buf.readUInt32LE(pos + 42);
    const name = buf.subarray(pos + 46, pos + 46 + nlen).toString("utf8");
    const lnlen = buf.readUInt16LE(lhoff + 26);
    const lelen = buf.readUInt16LE(lhoff + 28);
    const payload = buf.subarray(lhoff + 30 + lnlen + lelen, lhoff + 30 + lnlen + lelen + compSize);
    out.set(name, method === 8 ? zlib.inflateRawSync(payload) : payload);
    pos += 46 + nlen + elen + clen;
  }
  return out;
}

// ── 1. exec-shim.c & loader-run.c 编译与 16KB / 无 RWE / -nostdlib 契约审计 ──
test("1. exec-shim.c (glibc -nostdlib & bionic) 与 loader-run.c 16KB 对齐、零 RWE、零警告编译", { skip: CC ? false : "无 C 编译器" }, (t) => {
  // 源码静态检查：exec-shim.c -nostdlib 不得引入 libc stat/lstat/access，必须用 NR_newfstatat
  const shimPath = path.join(REPO, "android/native/exec-shim.c");
  const shimSrc = fs.readFileSync(shimPath, "utf8");
  assert.match(shimSrc, /path_exists\s*\(/);
  assert.match(shimSrc, /if\s*\(\s*!path_exists\(r\)\s*&&\s*path_exists\(p\)\s*\)\s*return\s+0\s*;/);
  assert.match(shimSrc, /if\s*\(\s*!path_exists\(out\)\s*&&\s*path_exists\(p\)\s*\)\s*return\s+0\s*;/);

  const runSrc = fs.readFileSync(path.join(REPO, "android/native/loader-run.c"), "utf8");
  assert.match(runSrc, /if\s*\(\s*!file_exists_stat\(out\)\s*&&\s*file_exists_stat\(p\)\s*\)\s*return\s+0\s*;/);

  if (!CAN_BUILD_HOST_SHIM) {
    if (CLANG) {
      const objA64 = path.join(WORK, "exec-shim-a64.o");
      const rCross = spawnSync(CLANG, [
        "--target=aarch64-linux-gnu", "-c", "-O2", "-fPIC", "-nostdlib", "-fno-stack-protector",
        "-Wall", "-Wextra", "-Werror", "-o", objA64, shimPath,
      ], { encoding: "utf8" });
      assert.equal(rCross.status, 0, `aarch64 exec-shim 交叉编译检查失败:\n${rCross.stderr}`);
    }
    t.skip(`非 arm64 宿主（${process.arch}）：已完成源码静态与 aarch64 -c 校验，跳过本机链接与 16KB ELF 校验`);
    return;
  }

  const built = compileNativeShims();
  assert.ok(built);

  if (READELF) {
    for (const bin of [built.outGlibc, built.outBionic, built.outRun]) {
      const ph = execFileSync(READELF, ["-lW", bin], { encoding: "utf8" });
      assert.equal(/\bRWE\b/.test(ph), false, `${path.basename(bin)} 不得出现 RWE 段:\n${ph}`);
      let loads = 0;
      let sawStack = false;
      for (const line of ph.split("\n")) {
        const cols = line.trim().split(/\s+/);
        if (cols[0] === "GNU_STACK") {
          sawStack = true;
          assert.equal(line.includes("RWE") || /\bE\b/.test(cols.slice(6).join(" ")), false, `${path.basename(bin)} GNU_STACK 不得可执行`);
        }
        if (cols[0] !== "LOAD") continue;
        const off = BigInt(cols[1]);
        const va = BigInt(cols[2]);
        const align = BigInt(cols[cols.length - 1]);
        assert.ok(align >= 16384n, `${path.basename(bin)} PT_LOAD 对齐 < 16384: ${line}`);
        assert.equal(va % 16384n, off % 16384n, `${path.basename(bin)} PT_LOAD 未按 16384 同余: ${line}`);
        loads++;
      }
      assert.ok(loads >= 1, `${path.basename(bin)} 缺少 PT_LOAD`);
      assert.ok(sawStack, `${path.basename(bin)} 缺少 GNU_STACK`);
    }

    // glibc 版以 -nostdlib 编译，不得出现 libc.so.6 / libdl.so 依赖
    const dyn = execFileSync(READELF, ["-dW", built.outGlibc], { encoding: "utf8" });
    assert.equal(/\(NEEDED\)/.test(dyn), false, `libccexecshim.so (-nostdlib) 不应有 DT_NEEDED:\n${dyn}`);
  }
});

// ── 2. exec-shim.c 行为审计：正例改写 + 空 PREFIX 绝不误杀已存在真实二进制 ──
test("2. exec-shim.c 行为审计：异包路径按需改写，且 PREFIX 指向空暂存目录时不把真实可执行文件误改写为 ENOENT", { skip: CAN_BUILD_HOST_SHIM ? false : (CC ? `需要 arm64 宿主（当前 ${process.arch}）` : "无 C 编译器") }, () => {
  const built = compileNativeShims();
  const stageFull = path.join(WORK, "stage-full");
  const stageEmpty = path.join(WORK, "stage-empty");
  fs.mkdirSync(path.join(stageFull, "bin"), { recursive: true });
  fs.mkdirSync(path.join(stageFull, "libexec/custom"), { recursive: true });
  fs.mkdirSync(stageEmpty, { recursive: true });

  // 仅存在于 stageFull 的目标（真实 ha.chi.neo 中不存在）
  fs.writeFileSync(
    path.join(stageFull, "libexec/custom/stage-only"),
    `#!${SH}\necho "STAGE_ONLY_OK"\n`,
    { mode: 0o755 },
  );
  fs.writeFileSync(
    path.join(stageFull, "libexec/custom/myinterp"),
    `#!${SH}\necho "INTERP_STAGE_OK:$1"\n`,
    { mode: 0o755 },
  );
  fs.writeFileSync(
    path.join(stageFull, "bin/script-foreign"),
    "#!/data/data/ha.chi.neo/files/usr/libexec/custom/myinterp\n# body\n",
    { mode: 0o755 },
  );

  // 同时存在于异包源路径（ha.chi.neo / cc.codroid，见 exec-shim.c is_foreign_devkit_path）与 stageFull 的目标：cand 存在时仍应改写到 stageFull
  const hostTrue = path.join(HOST_PREFIX, "bin/true");
  const isForeignDevkitHost = /^\/data\/(?:data|user\/\d+)\/(?:ha\.chi\.neo|cc\.codroid)\/files\/usr(?:\/|$)/.test(HOST_PREFIX);
  const foreignTrue = isForeignDevkitHost && fs.existsSync(hostTrue)
    ? hostTrue
    : (fs.existsSync("/data/data/ha.chi.neo/files/usr/bin/true") ? "/data/data/ha.chi.neo/files/usr/bin/true" : "");
  const hasForeignTrue = Boolean(foreignTrue);
  if (hasForeignTrue) {
    fs.writeFileSync(
      path.join(stageFull, "bin/true"),
      `#!${SH}\necho "STAGE_OVERRIDE_OK"\n`,
      { mode: 0o755 },
    );
  }

  // 真实存在的宿主脚本（带指向 HOST_PREFIX/bin/sh 的 #!）用于验证空 PREFIX 下 shebang 不被误杀
  const hostSh = fs.existsSync(path.join(HOST_PREFIX, "bin/sh")) ? path.join(HOST_PREFIX, "bin/sh") : "";
  const realShebangScript = path.join(stageEmpty, "uses-host-sh");
  if (hostSh) {
    fs.writeFileSync(realShebangScript, `#!${hostSh}\necho "HOST_SHEBANG_SURVIVED"\n`, { mode: 0o755 });
  }

  const baseEnv = {
    ...process.env,
    CCAPP_LD: process.env.CCAPP_LD || "/system/bin/linker64",
    LD_PRELOAD: built.mergedPreload,
    CCAPP_BIONIC_PRELOAD: built.mergedPreload,
  };

  // (a1) 异包不存在源 + stageFull 存在目标 -> 改写成功
  const r1 = spawnSync(
    built.harnessBin,
    [stageFull, "execve", "/data/data/ha.chi.neo/files/usr/libexec/custom/stage-only"],
    { env: baseEnv, encoding: "utf8" },
  );
  assert.equal(r1.status, 0, `a1 failed: rc=${r1.status} err=${r1.error} stderr=${r1.stderr}`);
  assert.equal(r1.stdout.trim(), "STAGE_ONLY_OK");

  // (a2) 异包源与目标均存在 -> cand 存在，仍改写到 stageFull；非异包源（如 ha.chi.codnexture）保持原路径不误改
  if (hasForeignTrue) {
    const r2 = spawnSync(
      built.harnessBin,
      [stageFull, "execve", foreignTrue],
      { env: baseEnv, encoding: "utf8" },
    );
    assert.equal(r2.status, 0, `a2 failed: rc=${r2.status} stderr=${r2.stderr}`);
    assert.equal(r2.stdout.trim(), "STAGE_OVERRIDE_OK");
  } else if (fs.existsSync(hostTrue)) {
    const r2Same = spawnSync(
      built.harnessBin,
      [stageFull, "execve", hostTrue],
      { env: baseEnv, encoding: "utf8" },
    );
    assert.equal(r2Same.status, 0, `a2 non-foreign hostTrue failed: rc=${r2Same.status} stderr=${r2Same.stderr}`);
  }

  // (a3) 异包 #! 与异包 PATH 的 execvp -> 改写成功
  const r3 = spawnSync(
    built.harnessBin,
    [stageFull, "execve", "/data/user/0/ha.chi.neo/files/usr/bin/script-foreign"],
    { env: baseEnv, encoding: "utf8" },
  );
  assert.equal(r3.status, 0, `a3 failed: rc=${r3.status} stderr=${r3.stderr}`);
  assert.ok(r3.stdout.includes("INTERP_STAGE_OK:"), r3.stdout);

  const r4 = spawnSync(
    built.harnessBin,
    [stageFull, "execvp", "stage-only"],
    { env: { ...baseEnv, PATH: `/data/data/ha.chi.neo/files/usr/libexec/custom:/system/bin:/bin` }, encoding: "utf8" },
  );
  assert.equal(r4.status, 0, `a4 failed: rc=${r4.status} stderr=${r4.stderr}`);
  assert.equal(r4.stdout.trim(), "STAGE_ONLY_OK");

  // (b1) 关键回归：PREFIX=stageEmpty（空目录）时，execve 已存在的真实 node 不得被误改写为 ENOENT
  const rNoClobberNode = spawnSync(
    built.harnessBin,
    [stageEmpty, "execve", REAL_NODE, "-e", "process.stdout.write('NODE_SURVIVED')"],
    { env: baseEnv, encoding: "utf8" },
  );
  assert.equal(rNoClobberNode.status, 0, `b1 execve node clobbered: rc=${rNoClobberNode.status} stderr=${rNoClobberNode.stderr}`);
  assert.equal(rNoClobberNode.stdout, "NODE_SURVIVED");

  // (b2) 关键回归：PREFIX=stageEmpty 时，execvp("node") 在含真实 PREFIX/bin 的 PATH 下不得被误改写为 ENOENT
  const rNoClobberVp = spawnSync(
    built.harnessBin,
    [stageEmpty, "execvp", "node", "-e", "process.stdout.write('EXECVP_SURVIVED')"],
    { env: { ...baseEnv, PATH: `${HOST_PREFIX}/bin:/system/bin:/bin` }, encoding: "utf8" },
  );
  assert.equal(rNoClobberVp.status, 0, `b2 execvp node clobbered: rc=${rNoClobberVp.status} stderr=${rNoClobberVp.stderr}`);
  assert.equal(rNoClobberVp.stdout, "EXECVP_SURVIVED");

  // (b3) 关键回归：PREFIX=stageEmpty 时，#! 指向已存在的 HOST_PREFIX/bin/sh 不得被误改写为 ENOENT
  if (hostSh) {
    const rNoClobberSh = spawnSync(
      built.harnessBin,
      [stageEmpty, "execve", realShebangScript],
      { env: baseEnv, encoding: "utf8" },
    );
    assert.equal(rNoClobberSh.status, 0, `b3 shebang clobbered: rc=${rNoClobberSh.status} stderr=${rNoClobberSh.stderr}`);
    assert.equal(rNoClobberSh.stdout.trim(), "HOST_SHEBANG_SURVIVED");
  }
});

// ── 3. loader-run.c 行为审计：异包改写 + 空 PREFIX 不误杀真实二进制与 #! ──
test("3. loader-run.c 行为审计：异包改写生效，且 PREFIX=empty-stage 时不把真实命令 / #! / CCAPP_SHELL 改坏为 not found", { skip: CAN_BUILD_HOST_SHIM ? false : (CC ? `需要 arm64 宿主（当前 ${process.arch}）` : "无 C 编译器") }, () => {
  const built = compileNativeShims();
  const stageFull = path.join(WORK, "lr-full");
  const stageEmpty = path.join(WORK, "lr-empty");
  const loaderBin = path.join(WORK, "lr-loader-bin");
  fs.mkdirSync(path.join(stageFull, "libexec/custom"), { recursive: true });
  fs.mkdirSync(path.join(stageFull, "bin"), { recursive: true });
  fs.mkdirSync(path.join(stageEmpty, "bin"), { recursive: true });
  fs.mkdirSync(loaderBin, { recursive: true });

  fs.writeFileSync(
    path.join(stageFull, "libexec/custom/lr-tool"),
    `#!${SH}\necho "LR_REWRITTEN_OK"\n`,
    { mode: 0o755 },
  );
  fs.symlinkSync(built.outRun, path.join(loaderBin, "lr-tool"));
  fs.symlinkSync(built.outRun, path.join(loaderBin, "node"));
  fs.symlinkSync(built.outRun, path.join(loaderBin, "sh"));

  const hostSh = fs.existsSync(path.join(HOST_PREFIX, "bin/sh")) ? path.join(HOST_PREFIX, "bin/sh") : "";
  if (hostSh) {
    fs.writeFileSync(
      path.join(stageEmpty, "bin/host-sh-caller"),
      `#!${hostSh}\necho "LR_SHEBANG_SURVIVED"\n`,
      { mode: 0o755 },
    );
    fs.symlinkSync(built.outRun, path.join(loaderBin, "host-sh-caller"));
  }

  const baseEnv = {
    ...process.env,
    LD_PRELOAD: built.mergedPreload,
    CCAPP_BIONIC_PRELOAD: built.mergedPreload,
    CCAPP_EXEC: fs.existsSync("/system/bin/linker64") ? "loader" : "direct",
    CCAPP_LOADER_BIN: loaderBin,
    CCAPP_LOADER_RUN: built.outRun,
  };

  // (a) 正例：loader-run 改写异包 PATH 指向 stageFull
  const rPos = spawnSync(
    built.harnessBin,
    [stageFull, "execve", path.join(loaderBin, "lr-tool")],
    {
      env: { ...baseEnv, PATH: `${loaderBin}:/data/data/ha.chi.neo/files/usr/libexec/custom:/system/bin:/bin` },
      encoding: "utf8",
    },
  );
  assert.equal(rPos.status, 0, `loader-run positive failed: rc=${rPos.status} stderr=${rPos.stderr}`);
  assert.equal(rPos.stdout.trim(), "LR_REWRITTEN_OK");

  // (b1) 回归：PREFIX=stageEmpty，PATH 指向真实 HOST_PREFIX/bin -> loader-run 不得 clobber node
  const rNode = spawnSync(
    built.harnessBin,
    [stageEmpty, "execve", path.join(loaderBin, "node"), "-e", "process.stdout.write('LR_NODE_SURVIVED')"],
    {
      env: { ...baseEnv, PATH: `${loaderBin}:${HOST_PREFIX}/bin:/system/bin:/bin` },
      encoding: "utf8",
    },
  );
  assert.equal(rNode.status, 0, `loader-run node clobbered: rc=${rNode.status} stderr=${rNode.stderr}`);
  assert.equal(rNode.stdout, "LR_NODE_SURVIVED");

  // (b2) 回归：PREFIX=stageEmpty，#! 指向已存在 HOST_PREFIX/bin/sh -> loader-run 不得 clobber #!
  if (hostSh) {
    const rSb = spawnSync(
      built.harnessBin,
      [stageEmpty, "execve", path.join(loaderBin, "host-sh-caller")],
      {
        env: { ...baseEnv, PATH: `${loaderBin}:${stageEmpty}/bin:/system/bin:/bin` },
        encoding: "utf8",
      },
    );
    assert.equal(rSb.status, 0, `loader-run shebang clobbered: rc=${rSb.status} stderr=${rSb.stderr}`);
    assert.equal(rSb.stdout.trim(), "LR_SHEBANG_SURVIVED");

    // (b3) 回归：PREFIX=stageEmpty，CCAPP_SHELL 指向已存在 HOST_PREFIX/bin/sh -> 不得 clobber CCAPP_SHELL
    const rSh = spawnSync(
      built.harnessBin,
      [stageEmpty, "execve", path.join(loaderBin, "sh"), "-c", "echo LR_SHELL_SURVIVED"],
      {
        env: { ...baseEnv, CCAPP_SHELL: hostSh, PATH: `${loaderBin}:${stageEmpty}/bin` },
        encoding: "utf8",
      },
    );
    assert.equal(rSh.status, 0, `loader-run CCAPP_SHELL clobbered: rc=${rSh.status} stderr=${rSh.stderr}`);
    assert.equal(rSh.stdout.trim(), "LR_SHELL_SURVIVED");
  }

  // (c) 回归：flavor=36 /data/user/0 <-> /data/data 路径别名交叉传入 CCAPP_LOADER_BIN 与 PATH / argv[0] 时，
  //     compiled libccrun.so (loader-run.c) 仍准确剥离 loader-bin 并解析真实命令而不自递归或 not found
  const swapDataAlias = (p) => (p.startsWith("/data/user/0/") ? `/data/data/${p.slice(13)}`
    : p.startsWith("/data/data/") ? `/data/user/0/${p.slice(11)}` : "");
  const altLoaderBin = swapDataAlias(loaderBin);
  if (altLoaderBin && fs.existsSync(altLoaderBin)) {
    const rAlias = spawnSync(
      built.harnessBin,
      [stageFull, "execve", path.join(altLoaderBin, "lr-tool")],
      {
        env: {
          ...baseEnv,
          CCAPP_LOADER_BIN: loaderBin,
          PATH: `${altLoaderBin}:/data/data/ha.chi.neo/files/usr/libexec/custom:/system/bin:/bin`,
        },
        encoding: "utf8",
      },
    );
    assert.equal(rAlias.status, 0, `loader-run /data/user/0 <-> /data/data alias failed: rc=${rAlias.status} stderr=${rAlias.stderr}`);
    assert.equal(rAlias.stdout.trim(), "LR_REWRITTEN_OK");
  }
});

// ── 4. pkg.mjs 跨包路径重定位与零 ha.chi.neo 静默回退审计 ──
test("4. pkg.mjs 跨包审计：ha.chi.codnexture (17B) 全链路零 ha.chi.neo 回退、完整跨包 ENV 注入，超长包名亦不回退 ha.chi.neo", { skip: TAR ? false : "无 tar" }, () => {
  const built = compileNativeShims();
  const pkgSrcPath = path.join(REPO, "android/assets/bin/pkg.mjs");

  // 辅助：在一个虚拟包名沙盒下跑 pkg.mjs，注意不向 spawnSync(process.execPath) 传假 PREFIX
  function runPkgScenario(pkgName, trailingSlash = false, { compressData = true } = {}) {
    const scDir = path.join(WORK, `pkg-${pkgName.replace(/[^a-z0-9]/gi, "_")}`);
    const vData = `/data/data/${pkgName}`;
    const vFiles = `${vData}/files`;
    const vPrefix = `${vFiles}/usr`;
    const rFiles = path.join(scDir, "files");
    const rUsr = path.join(rFiles, "usr");
    const rPkg = path.join(rFiles, "pkg");
    const rInfo = path.join(rUsr, "var/lib/dpkg/info");
    for (const d of [
      "bin", "lib/ossl-modules", "lib/gawk", "etc/tls/certs",
      "share/misc", "share/awk", "share/git-core/templates", "share/terminfo",
      "libexec/git-core", "var/lib/dpkg/info",
    ]) fs.mkdirSync(path.join(rUsr, d), { recursive: true });
    fs.mkdirSync(path.join(rPkg, "index"), { recursive: true });
    fs.mkdirSync(path.join(rPkg, "cache"), { recursive: true });
    fs.symlinkSync(TAR, path.join(rUsr, "bin/tar"));
    fs.symlinkSync(SH, path.join(rUsr, "bin/sh"));
    if (GZIP) fs.symlinkSync(GZIP, path.join(rUsr, "bin/gzip"));
    fs.writeFileSync(path.join(rUsr, "etc/tls/cert.pem"), "CERT\n");
    fs.writeFileSync(path.join(rUsr, "etc/tls/openssl.cnf"), "openssl_conf = def\n");
    fs.writeFileSync(path.join(rUsr, "share/misc/magic.mgc"), "MAGIC\n");
    fs.writeFileSync(path.join(rUsr, ".devkit-ok"), JSON.stringify({ sha256: "audit-dk" }));

    const elfBytes = makeFakeElf(
      "/data/data/com.termux/files/usr/lib:/data/user/0/com.termux/files/usr/etc:"
      + "/data/data/com.termux/files/home/.ssh:/data/data/com.termux/files/usr2/keep",
    );
    const soBytes = makeFakeElf("/data/data/com.termux/files/usr/etc/tls/cert.pem");
    const jarBytes = makeZip([
      { name: "data/data/com.termux/files/usr/meta.txt", data: "p=/data/data/com.termux/files/usr/share\n" },
    ]);
    const envDumpFile = path.join(scDir, "postinst-env.txt");
    const dataTar = buildUstar([
      { name: "./data/data/com.termux/files/usr/bin/", type: "5", mode: 0o755 },
      { name: "./data/data/com.termux/files/usr/bin/audit-bin", type: "0", mode: 0o755, data: elfBytes },
      { name: "./data/data/com.termux/files/usr/bin/audit-sh", type: "0", mode: 0o755, data: "#!/data/data/com.termux/files/usr/bin/sh\necho /data/data/cc.codroid/files/usr /data/data/ha.chi.neo/files/home\n" },
      { name: "./data/data/com.termux/files/usr/bin/audit-link", type: "2", mode: 0o777, linkname: "/data/data/com.termux/files/usr/bin/audit-bin" },
      { name: "./data/data/com.termux/files/usr/lib/", type: "5", mode: 0o755 },
      { name: "./data/data/com.termux/files/usr/lib/libaudit.so", type: "0", mode: 0o644, data: soBytes },
      { name: "./data/data/com.termux/files/usr/lib/audit.jar", type: "0", mode: 0o644, data: jarBytes },
    ]);
    const dataMember = compressData
      ? { name: "data.tar.gz", data: zlib.gzipSync(dataTar) }
      : { name: "data.tar", data: dataTar };
    const ctrlGz = zlib.gzipSync(buildUstar([
      {
        name: "./postinst",
        type: "0",
        mode: 0o755,
        data: `#!/data/data/com.termux/files/usr/bin/sh
{
  echo "PREFIX=$PREFIX"
  echo "TERMUX__PREFIX=$TERMUX__PREFIX"
  echo "TERMUX__ROOTFS=$TERMUX__ROOTFS"
  echo "LD_LIBRARY_PATH=$LD_LIBRARY_PATH"
  echo "OPENSSL_CONF=$OPENSSL_CONF"
  echo "OPENSSL_MODULES=$OPENSSL_MODULES"
  echo "SSL_CERT_DIR=$SSL_CERT_DIR"
  echo "REQUESTS_CA_BUNDLE=$REQUESTS_CA_BUNDLE"
  echo "GIT_SSL_CAINFO=$GIT_SSL_CAINFO"
  echo "GIT_EXEC_PATH=$GIT_EXEC_PATH"
  echo "GIT_TEMPLATE_DIR=$GIT_TEMPLATE_DIR"
  echo "AWKPATH=$AWKPATH"
  echo "AWKLIBPATH=$AWKLIBPATH"
  echo "TERMINFO=$TERMINFO"
  echo "TERMINFO_DIRS=$TERMINFO_DIRS"
  echo "PATH=$PATH"
} > "$AUDIT_ENV_OUT"
`,
      },
    ]));
    const deb = buildAr([
      { name: "debian-binary", data: "2.0\n" },
      { name: "control.tar.gz", data: ctrlGz },
      dataMember,
    ]);
    const debSha = crypto.createHash("sha256").update(deb).digest("hex");
    const debName = "audit-pkg_1.0.0_aarch64.deb";
    fs.writeFileSync(path.join(rPkg, "cache", debName), deb);
    const now = Date.now();
    fs.writeFileSync(path.join(rPkg, "index/main.json"), JSON.stringify({
      at: now, date: "test", from: "https://example.invalid/",
      pkgs: { "audit-pkg": { v: "1.0.0", f: `pool/main/a/audit-pkg/${debName}`, h: debSha, s: deb.length, i: 4096, d: "", p: "", t: "audit", hp: "" } },
    }));
    fs.writeFileSync(path.join(rPkg, "index/glibc.json"), JSON.stringify({ at: now, date: "test", from: "https://example.invalid/", pkgs: {} }));
    fs.writeFileSync(path.join(rPkg, "index/x11.json"), JSON.stringify({ at: now, date: "test", from: "https://example.invalid/", pkgs: {} }));

    const pkgBinDir = path.join(scDir, "pkgbin");
    fs.mkdirSync(pkgBinDir, { recursive: true });
    fs.copyFileSync(pkgSrcPath, path.join(pkgBinDir, "pkg.mjs"));
    fs.copyFileSync(path.join(REPO, "devkit/pgp.mjs"), path.join(pkgBinDir, "pgp.mjs"));
    fs.copyFileSync(path.join(REPO, "devkit/zip-relocate.mjs"), path.join(pkgBinDir, "zip-relocate.mjs"));
    fs.copyFileSync(path.join(REPO, "android/assets/bin/lockcheck.mjs"), path.join(pkgBinDir, "lockcheck.mjs"));
    fs.copyFileSync(path.join(REPO, "android/assets/bin/cli-i18n.mjs"), path.join(pkgBinDir, "cli-i18n.mjs"));

    const preload = path.join(scDir, "preload.mjs");
    fs.writeFileSync(preload, `
import fs from "node:fs";
import cp from "node:child_process";
import { syncBuiltinESMExports } from "node:module";
// 在 Node 启动后再切换至虚拟 CCAPP_PREFIX，避免宿主旧版 exec-shim 在父进程 spawn 时改写 node 路径
delete process.env.PREFIX;
process.env.CCAPP_PREFIX = ${JSON.stringify(trailingSlash ? vPrefix + "/" : vPrefix)};
delete process.env.CCAPP_ENGINE;
delete process.env.APP_ENGINE;
for (const k of ["LD_LIBRARY_PATH","TERMUX__PREFIX","TERMUX__ROOTFS","CURL_CA_BUNDLE","SSL_CERT_FILE","REQUESTS_CA_BUNDLE","GIT_SSL_CAINFO","SSL_CERT_DIR","OPENSSL_CONF","OPENSSL_MODULES","MAGIC","GIT_EXEC_PATH","GIT_TEMPLATE_DIR","AWKPATH","AWKLIBPATH","TERMINFO","TERMINFO_DIRS"]) {
  delete process.env[k];
}
if (process.env.AUDIT_CLEAR_PATH === "1") delete process.env.PATH;
const V = ${JSON.stringify(vData)};
const R = ${JSON.stringify(scDir)};
const R_REAL = (() => { try { return fs.realpathSync(R); } catch { return R; } })();
const inRealRoot = (x) => x === R || x.startsWith(R + "/") || x === R_REAL || x.startsWith(R_REAL + "/");
const map = (x) => (typeof x === "string" && !inRealRoot(x) && (x === V || x.startsWith(V + "/")) ? R + x.slice(V.length) : x);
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

    const env = {
      ...process.env,
      HOME: scDir,
      CCAPP_LANG: "zh",
      AUDIT_ENV_OUT: envDumpFile,
      ...(built ? { LD_PRELOAD: built.mergedPreload, CCAPP_BIONIC_PRELOAD: built.mergedPreload } : {}),
    };
    const run = (...args) => spawnSync(
      REAL_NODE,
      ["--import", preload, path.join(pkgBinDir, "pkg.mjs"), ...args],
      { env, encoding: "utf8" },
    );
    return { scDir, vData, vFiles, vPrefix, rUsr, rInfo, envDumpFile, elfBytes, soBytes, run, env };
  }

  // (a) ha.chi.codnexture (17B，带末尾斜杠)：全链路短软链改写、零 ha.chi.neo 残留、自动推断 Codnexture 品牌、完整跨包 ENV
  const cx = runPkgScenario("ha.chi.codnexture", true, { compressData: false });
  // 验证未设 CCAPP_ENGINE 时自动推断 Codnexture 品牌
  const unv = cx.run("install", "audit-pkg");
  assert.notEqual(unv.status, 0);
  assert.match(unv.stderr, /Codnexture/, `ha.chi.codnexture 应自动呈现 Codnexture 品牌: ${unv.stderr}`);
  assert.doesNotMatch(unv.stderr, /HachiNeo/);

  // 清空 PATH 测试不产生末尾冒号（POSIX 当前目录泄露）
  const ins = spawnSync(
    REAL_NODE,
    ["--import", path.join(cx.scDir, "preload.mjs"), path.join(cx.scDir, "pkgbin/pkg.mjs"), "install", "--unverified", "audit-pkg"],
    { env: { ...cx.env, AUDIT_CLEAR_PATH: "1" }, encoding: "utf8" },
  );
  assert.equal(ins.status, 0, `pkg install codnexture failed:\n${ins.stdout}\n${ins.stderr}`);

  assert.equal(fs.readlinkSync(path.join(cx.scDir, "us")), "files/usr");
  assert.equal(fs.readlinkSync(path.join(cx.scDir, "hom")), "files/home");

  const elfOut = fs.readFileSync(path.join(cx.rUsr, "bin/audit-bin"));
  assert.equal(elfOut.length, cx.elfBytes.length, "ELF 长度必须严格不变");
  assert.ok(elfOut.includes(Buffer.from("/data/data/ha.chi.codnexture/us/lib")));
  assert.ok(elfOut.includes(Buffer.from("/data/user/0/ha.chi.codnexture/us/etc")));
  assert.ok(elfOut.includes(Buffer.from("/data/data/ha.chi.codnexture/hom/.ssh")));
  assert.ok(elfOut.includes(Buffer.from("/data/data/com.termux/files/usr2/keep")), "非路径边界 usr2 应保持原样");
  assert.equal(elfOut.includes(Buffer.from("ha.chi.neo")), false, "ha.chi.codnexture ELF 不得出现 ha.chi.neo");

  const soOut = fs.readFileSync(path.join(cx.rUsr, "lib/libaudit.so"));
  assert.equal(soOut.length, cx.soBytes.length);
  assert.ok(soOut.includes(Buffer.from("/data/data/ha.chi.codnexture/us/etc/tls/cert.pem")));
  assert.equal(soOut.includes(Buffer.from("ha.chi.neo")), false);

  const jarMap = readZipEntries(fs.readFileSync(path.join(cx.rUsr, "lib/audit.jar")));
  const jarEntryName = [...jarMap.keys()][0];
  assert.equal(jarEntryName, "data/data/ha.chi.codnexture/us/meta.txt");
  assert.equal(jarMap.get(jarEntryName).toString("utf8"), "p=/data/data/ha.chi.codnexture/us/share\n");

  const shOut = fs.readFileSync(path.join(cx.rUsr, "bin/audit-sh"), "utf8");
  assert.equal(shOut, `#!${cx.vPrefix}/bin/sh\necho ${cx.vPrefix} ${cx.vFiles}/home\n`);
  assert.equal(fs.readlinkSync(path.join(cx.rUsr, "bin/audit-link")), `${cx.vPrefix}/bin/audit-bin`);

  const envKv = Object.fromEntries(
    fs.readFileSync(cx.envDumpFile, "utf8").trim().split("\n").map((l) => {
      const idx = l.indexOf("=");
      return [l.slice(0, idx), l.slice(idx + 1)];
    }),
  );
  assert.equal(envKv.PREFIX, cx.vPrefix);
  assert.equal(envKv.TERMUX__PREFIX, cx.vPrefix);
  assert.equal(envKv.TERMUX__ROOTFS, cx.vFiles);
  assert.equal(envKv.LD_LIBRARY_PATH, "", "等长短链可重定位跨包（ha.chi.codnexture）不应注入全局 LD_LIBRARY_PATH");
  assert.equal(envKv.OPENSSL_CONF, `${cx.vPrefix}/etc/tls/openssl.cnf`);
  assert.equal(envKv.OPENSSL_MODULES, `${cx.vPrefix}/lib/ossl-modules`);
  assert.equal(envKv.SSL_CERT_DIR, `${cx.vPrefix}/etc/tls/certs`);
  assert.equal(envKv.REQUESTS_CA_BUNDLE, `${cx.vPrefix}/etc/tls/cert.pem`);
  assert.equal(envKv.GIT_SSL_CAINFO, `${cx.vPrefix}/etc/tls/cert.pem`);
  assert.equal(envKv.GIT_EXEC_PATH, `${cx.vPrefix}/libexec/git-core`);
  assert.equal(envKv.GIT_TEMPLATE_DIR, `${cx.vPrefix}/share/git-core/templates`);
  assert.equal(envKv.AWKPATH, `${cx.vPrefix}/share/awk`);
  assert.equal(envKv.AWKLIBPATH, `${cx.vPrefix}/lib/gawk`);
  assert.equal(envKv.TERMINFO, `${cx.vPrefix}/share/terminfo`);
  assert.equal(envKv.TERMINFO_DIRS, `${cx.vPrefix}/share/terminfo`);
  assert.equal(envKv.PATH.endsWith(":"), false, `PATH 不得出现末尾冒号: ${envKv.PATH}`);

  // (b) 超长跨包名（>18B，无短软链对）：严禁静默把 ELF/SO/JAR 回退改写到 /data/data/ha.chi.neo/
  const longPkg = runPkgScenario("com.example.very.long.pkg", false);
  const longIns = longPkg.run("install", "--unverified", "audit-pkg");
  assert.equal(longIns.status, 0, `long pkg install failed:\n${longIns.stdout}\n${longIns.stderr}`);
  const longElf = fs.readFileSync(path.join(longPkg.rUsr, "bin/audit-bin"));
  assert.equal(longElf.includes(Buffer.from("ha.chi.neo")), false, "超长跨包名不得把二进制静默回退到 ha.chi.neo");
  assert.ok(longElf.equals(longPkg.elfBytes), "无法等长短链迁移时应保留原 ELF 字节，严禁污染为异包");
  assert.equal(fs.readFileSync(path.join(longPkg.rUsr, "bin/audit-sh"), "utf8"), `#!${longPkg.vPrefix}/bin/sh\necho ${longPkg.vPrefix} ${longPkg.vFiles}/home\n`);
  const longEnvKv = Object.fromEntries(
    fs.readFileSync(longPkg.envDumpFile, "utf8").trim().split("\n").map((l) => {
      const idx = l.indexOf("=");
      return [l.slice(0, idx), l.slice(idx + 1)];
    }),
  );
  assert.equal(longEnvKv.LD_LIBRARY_PATH, `${longPkg.vPrefix}/lib`, "超长不可等长重定位跨包仍应保留 LD_LIBRARY_PATH 兜底");
});

// ── 5. comp-compat.mjs 审计：android-build JAVA_HOME（含异包与 realpath 防护）、kotlinc Jansi 防护、syncCrossPkgEnv ──
test("5. comp-compat.mjs 审计：JAVA_HOME 异包/realpath 阻断、kotlinc Bionic 防护、syncCrossPkgEnv 与代码卫生", () => {
  // 代码卫生门禁：< 600 行、零空 catch {}、仅 L1 依赖
  const compatSrc = fs.readFileSync(path.join(REPO, "gateway/gw/comp-compat.mjs"), "utf8");
  assert.ok(compatSrc.split("\n").length < 600, "comp-compat.mjs 必须 < 600 行");
  assert.equal(/catch\s*(?:\([^)]*\))?\s*\{\s*\}/.test(compatSrc), false, "comp-compat.mjs 不得出现空 catch {}");
  const imports = [...compatSrc.matchAll(/from\s+["']([^"']+)["']/g)].map((m) => m[1]);
  assert.deepEqual(imports.sort(), ["./config.mjs", "node:fs", "node:path"]);

  // 包名提取
  assert.equal(extractAndroidPkg("/data/data/ha.chi.codnexture/files/usr"), "ha.chi.codnexture");
  assert.equal(extractAndroidPkg("/data/user/0/ha.chi.neo/files/usr"), "ha.chi.neo");
  assert.equal(extractAndroidPkg("/data/user_de/10/cc.codroid/files/usr"), "cc.codroid");
  assert.equal(extractAndroidPkg("/opt/jdk-21"), "");

  // 构造跨包模拟前缀树与文件
  const cxRoot = path.join(WORK, "compat-cx");
  const usr = path.join(cxRoot, "usr");
  const loaderBin = path.join(cxRoot, "loader-bin");
  for (const d of [
    "bin", "lib/ossl-modules", "lib/gawk", "lib/jvm/java-21-openjdk/bin",
    "etc/tls/certs", "etc/fonts", "etc/ImageMagick-7",
    "share/misc", "share/awk", "share/git-core/templates", "share/terminfo",
    "libexec/git-core", "include/node", "opt/kotlin/bin",
  ]) fs.mkdirSync(path.join(usr, d), { recursive: true });
  fs.mkdirSync(loaderBin, { recursive: true });

  const jdk21 = path.join(usr, "lib/jvm/java-21-openjdk");
  fs.writeFileSync(path.join(jdk21, "bin/java"), "#!/bin/sh\n", { mode: 0o600 });
  fs.writeFileSync(path.join(usr, "etc/tls/cert.pem"), "CERT\n");
  fs.writeFileSync(path.join(usr, "etc/tls/openssl.cnf"), "cnf\n");
  fs.writeFileSync(path.join(usr, "share/misc/magic.mgc"), "mgc\n");
  fs.writeFileSync(path.join(usr, "etc/fonts/fonts.conf"), "<fontconfig/>\n");

  // 构造指向 /data/app 的软链假 JDK（测试 realpath 阻断）
  const fakeDataApp = path.join(cxRoot, "fake-data-app-link");
  const fakeAppDir = path.join(cxRoot, "data/app/pkg-1/lib");
  fs.mkdirSync(path.join(fakeAppDir, "bin"), { recursive: true });
  fs.writeFileSync(path.join(fakeAppDir, "bin/java"), "#!/bin/sh\n", { mode: 0o755 });
  fs.symlinkSync(fakeAppDir, fakeDataApp);

  // syncCrossPkgEnv 补齐全部工具链环境变量并自动联动 JAVA_HOME
  const env1 = {};
  const applied1 = syncCrossPkgEnv(usr, env1);
  assert.equal(env1.SSL_CERT_FILE, path.join(usr, "etc/tls/cert.pem"));
  assert.equal(env1.CURL_CA_BUNDLE, path.join(usr, "etc/tls/cert.pem"));
  assert.equal(env1.REQUESTS_CA_BUNDLE, path.join(usr, "etc/tls/cert.pem"));
  assert.equal(env1.GIT_SSL_CAINFO, path.join(usr, "etc/tls/cert.pem"));
  assert.equal(env1.NODE_EXTRA_CA_CERTS, path.join(usr, "etc/tls/cert.pem"));
  assert.equal(env1.OPENSSL_CONF, path.join(usr, "etc/tls/openssl.cnf"));
  assert.equal(env1.OPENSSL_MODULES, path.join(usr, "lib/ossl-modules"));
  assert.equal(env1.SSL_CERT_DIR, path.join(usr, "etc/tls/certs"));
  assert.equal(env1.MAGIC, path.join(usr, "share/misc/magic.mgc"));
  assert.equal(env1.AWKPATH, path.join(usr, "share/awk"));
  assert.equal(env1.AWKLIBPATH, path.join(usr, "lib/gawk"));
  assert.equal(env1.npm_config_nodedir, usr);
  assert.equal(env1.GIT_EXEC_PATH, path.join(usr, "libexec/git-core"));
  assert.equal(env1.GIT_TEMPLATE_DIR, path.join(usr, "share/git-core/templates"));
  assert.equal(env1.TERMINFO, path.join(usr, "share/terminfo"));
  assert.equal(env1.TERMINFO_DIRS, path.join(usr, "share/terminfo"));
  assert.equal(env1.FONTCONFIG_FILE, path.join(usr, "etc/fonts/fonts.conf"));
  assert.equal(env1.MAGICK_CONFIGURE_PATH, path.join(usr, "etc/ImageMagick-7"));
  assert.equal(env1.JAVA_HOME, jdk21);
  assert.equal(applied1.JAVA_HOME, jdk21);

  // syncJavaHomeEnv / syncCrossPkgEnv 拒绝被异包 ha.chi.neo 污染的路径（模拟 ha.chi.codnexture 环境）
  const hostJdk = detectJavaHome(HOST_PREFIX);
  const envPoisoned = {
    JAVA_HOME: hostJdk || "/data/data/ha.chi.neo/files/usr/lib/jvm/java-21-openjdk",
    SSL_CERT_FILE: "/data/data/ha.chi.neo/files/usr/etc/tls/cert.pem",
    LD_LIBRARY_PATH: "/data/data/ha.chi.neo/files/usr/lib",
    TERMUX__PREFIX: "/data/data/ha.chi.neo/files/usr",
    OPENSSL_CONF: "/custom/external/openssl.cnf", // 外部自定义配置必须保留
  };
  // 双根夹具校验 syncJavaHomeEnv：
  // 1) 无 JDK 的异包前缀（使用独立合成包名，避免在 ha.chi.codnexture 宿主上命中本包真实 JDK）：必须拒绝宿主/异包 JAVA_HOME 并返回 null
  const envPoisonedAbsent = { JAVA_HOME: envPoisoned.JAVA_HOME };
  assert.equal(syncJavaHomeEnv("/data/data/org.audit.absent/files/usr", envPoisonedAbsent), null);
  // 2) 有自有 JDK 的前缀遇到 loader-bin 假 JAVA_HOME：必须拒绝并切换到目标前缀自己的 jdk21
  fs.mkdirSync(path.join(loaderBin, "bin"), { recursive: true });
  fs.writeFileSync(path.join(loaderBin, "bin/java"), "#!/bin/sh\n", { mode: 0o755 });
  const envLoaderPoisoned = { JAVA_HOME: loaderBin };
  assert.equal(syncJavaHomeEnv(usr, envLoaderPoisoned), jdk21);
  assert.equal(envLoaderPoisoned.JAVA_HOME, jdk21);
  // 同理 syncCrossPkgEnv 遇到外部路径保留、异包路径覆写
  const envKeepCustom = { OPENSSL_CONF: "/custom/external/openssl.cnf", MAGIC: "/custom/my.mgc" };
  syncCrossPkgEnv(usr, envKeepCustom);
  assert.equal(envKeepCustom.OPENSSL_CONF, "/custom/external/openssl.cnf");
  assert.equal(envKeepCustom.MAGIC, "/custom/my.mgc");
  assert.equal(envKeepCustom.JAVA_HOME, jdk21);

  // android-build 补丁 + 真 Python 行为测试（不向 spawnSync 传假 PREFIX，在 Python 进程内设 os.environ["PREFIX"]）
  const abPath = path.join(usr, "bin/android-build");
  fs.writeFileSync(abPath, `#!/usr/bin/env python3
import os, shutil, sys
PREFIX = os.environ.get("PREFIX") or sys.prefix
BIN = os.path.join(PREFIX, "bin")

def java_home():
    java = shutil.which("java")
    if not java:
        return None
    return os.path.dirname(os.path.dirname(os.path.realpath(java)))

print(java_home() or "")
`, { mode: 0o755 });
  const ktPath = path.join(usr, "opt/kotlin/bin/kotlinc");
  fs.writeFileSync(ktPath, `#!/usr/bin/env bash
declare -a java_args
JAVA_OPTS="\${JAVA_OPTS:-}"
while [ $# -gt 0 ]; do
  case "$1" in
    -D*) java_args=("\${java_args[@]}" "$1"); shift ;;
    *) shift ;;
  esac
done
"\${JAVACMD:=java}" $JAVA_OPTS "\${java_args[@]}"
`, { mode: 0o755 });

  const patched = applyComponentCompatPatches(usr);
  assert.deepEqual(patched, { androidBuildPatched: true, kotlincPatched: true });
  assert.deepEqual(applyComponentCompatPatches(usr), { androidBuildPatched: false, kotlincPatched: false });
  assert.ok(fs.readFileSync(abPath, "utf8").includes(ANDROID_BUILD_MARKER));
  assert.ok(fs.readFileSync(ktPath, "utf8").includes(KOTLINC_MARKER));
  assert.equal(patchAndroidBuildScript(usr), false);
  assert.equal(patchKotlincScript(usr), false);

  if (PYTHON3) {
    const pyRunner = `
import os, runpy, sys
os.environ["PREFIX"] = sys.argv[2]
jh = sys.argv[3]
if jh == "__UNSET__":
    os.environ.pop("JAVA_HOME", None)
else:
    os.environ["JAVA_HOME"] = jh
runpy.run_path(sys.argv[1], run_name="__main__")
`;
    const runAb = (pfx, jh) => {
      const r = spawnSync(PYTHON3, ["-c", pyRunner, abPath, pfx, jh], {
        env: { ...process.env, PATH: `${loaderBin}:${path.join(usr, "bin")}:${process.env.PATH || "/system/bin:/bin"}` },
        encoding: "utf8",
      });
      assert.equal(r.status, 0, `android-build python failed: ${r.stderr}`);
      return r.stdout.trim();
    };
    assert.equal(runAb(usr, "__UNSET__"), jdk21);
    assert.equal(runAb(usr, "/data/app/ha.chi.codnexture-1/lib"), jdk21);
    assert.equal(runAb(usr, path.join(cxRoot, "loader-bin")), jdk21);
    // 软链指向 /data/app 样式目录或真实 /data/app 必须被 realpath 检查拦截
    const linkToLoader = path.join(cxRoot, "sneaky-loader-link");
    fs.mkdirSync(path.join(loaderBin, "bin"), { recursive: true });
    fs.writeFileSync(path.join(loaderBin, "bin/java"), "#!/bin/sh\n", { mode: 0o755 });
    fs.symlinkSync(loaderBin, linkToLoader);
    assert.equal(runAb(usr, linkToLoader), jdk21);
    // 异包 JAVA_HOME（构造与 hostJdk 必然异包的合成前缀，避免在 ha.chi.codnexture 本包内跑测试时误成同包）必须被 _bad 拒绝
    if (hostJdk) {
      const foreignPrefix = hostJdk.includes("ha.chi.codnexture")
        ? "/data/data/ha.chi.neo/files/usr"
        : "/data/data/ha.chi.codnexture/files/usr";
      assert.equal(runAb(foreignPrefix, hostJdk), "");
    }
  }

  if (BASH) {
    const syn = spawnSync(BASH, ["-n", ktPath], { encoding: "utf8" });
    assert.equal(syn.status, 0, `kotlinc bash -n failed: ${syn.stderr}`);
    const fakeJava = path.join(cxRoot, "fake-java");
    fs.writeFileSync(fakeJava, `#!/bin/sh\nfor a in "$@"; do printf '%s\\n' "$a"; done\n`, { mode: 0o755 });
    let ktRun = ktPath;
    if (!fs.existsSync("/system/bin/linker64")) {
      const marker = path.join(cxRoot, "linker64-sim");
      fs.writeFileSync(marker, "1");
      ktRun = path.join(cxRoot, "kotlinc-sim");
      fs.writeFileSync(ktRun, fs.readFileSync(ktPath, "utf8").replace("/system/bin/linker64", marker), { mode: 0o755 });
    }
    const envKt = { ...process.env, JAVACMD: fakeJava };
    delete envKt.JAVA_OPTS;
    const defOut = spawnSync(BASH, [ktRun], { env: envKt, encoding: "utf8" });
    assert.equal(defOut.status, 0, defOut.stderr);
    assert.ok(defOut.stdout.includes("-Dkotlin.colors.enabled=false"), defOut.stdout);

    const expOut = spawnSync(BASH, [ktRun, "-Dkotlin.colors.enabled=true"], { env: envKt, encoding: "utf8" });
    assert.equal(expOut.status, 0, expOut.stderr);
    assert.ok(expOut.stdout.includes("-Dkotlin.colors.enabled=true"));
    assert.equal(expOut.stdout.includes("-Dkotlin.colors.enabled=false"), false);
  }
});
