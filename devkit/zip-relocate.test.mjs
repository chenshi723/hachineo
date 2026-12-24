// R-102：devkit/zip-relocate.mjs 纯归档变换单测
// 覆盖：二进制 ZIP/JMOD 往返、symlink/前缀重定位、无命中逐字节保真、Go overlay 先于重定位、
//       build.sh 资产复制与 TAG/FILES 清单及篡改恢复契约。
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import zlib from "node:zlib";
import crypto from "node:crypto";
import { spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";
import {
  SIG_CEN,
  SIG_EOCD,
  SIG_LOC,
  TERMUX_PREFIX,
  ZIP_EXT,
  crc32,
  createRelocator,
  looksLikeZip,
  rewriteZip,
  zipBase,
} from "./zip-relocate.mjs";
import { loadGoOverlay } from "./go-overlay.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "..");

/** 合成合法 ZIP / JMOD 归档（支持前置头、stored/deflate、本地 extra、数据描述符标志、EOCD 注释） */
function buildSyntheticZip(entries, { prefix = Buffer.alloc(0), comment = Buffer.alloc(0) } = {}) {
  const locals = [];
  const cens = [];
  let offset = 0;

  for (const e of entries) {
    const nameBuf = Buffer.from(e.name, "utf8");
    const raw = Buffer.isBuffer(e.data) ? e.data : Buffer.from(e.data, "utf8");
    const method = e.method ?? 8;
    const comp = method === 8 ? zlib.deflateRawSync(raw, { level: 6 }) : raw;
    const crc = crc32(raw);
    const flags = e.flags ?? 0;
    const localExtra = e.localExtra || Buffer.alloc(0);
    const cenExtra = e.cenExtra || Buffer.alloc(0);
    const cenComment = e.cenComment || Buffer.alloc(0);

    const lh = Buffer.alloc(30);
    lh.writeUInt32LE(SIG_LOC, 0);
    lh.writeUInt16LE(20, 4);
    lh.writeUInt16LE(flags, 6);
    lh.writeUInt16LE(method, 8);
    lh.writeUInt32LE((flags & 8) ? 0 : crc, 14);
    lh.writeUInt32LE((flags & 8) ? 0 : comp.length, 18);
    lh.writeUInt32LE((flags & 8) ? 0 : raw.length, 22);
    lh.writeUInt16LE(nameBuf.length, 26);
    lh.writeUInt16LE(localExtra.length, 28);

    // 若设置 bit 3，紧跟数据描述符（rewriteZip 重建后应清 bit 3 并将真实值写回本地头）
    let dd = Buffer.alloc(0);
    if (flags & 8) {
      dd = Buffer.alloc(16);
      dd.writeUInt32LE(0x08074b50, 0);
      dd.writeUInt32LE(crc, 4);
      dd.writeUInt32LE(comp.length, 8);
      dd.writeUInt32LE(raw.length, 12);
    }

    const cen = Buffer.alloc(46);
    cen.writeUInt32LE(SIG_CEN, 0);
    cen.writeUInt16LE(20, 4);
    cen.writeUInt16LE(20, 6);
    cen.writeUInt16LE(flags, 8);
    cen.writeUInt16LE(method, 10);
    cen.writeUInt32LE(crc, 16);
    cen.writeUInt32LE(comp.length, 20);
    cen.writeUInt32LE(raw.length, 24);
    cen.writeUInt16LE(nameBuf.length, 28);
    cen.writeUInt16LE(cenExtra.length, 30);
    cen.writeUInt16LE(cenComment.length, 32);
    cen.writeUInt32LE(offset, 42);

    locals.push(lh, nameBuf, localExtra, comp, dd);
    cens.push(cen, nameBuf, cenExtra, cenComment);
    offset += lh.length + nameBuf.length + localExtra.length + comp.length + dd.length;
  }

  const cd = Buffer.concat(cens);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(SIG_EOCD, 0);
  eocd.writeUInt16LE(entries.length, 8);
  eocd.writeUInt16LE(entries.length, 10);
  eocd.writeUInt32LE(cd.length, 12);
  eocd.writeUInt32LE(offset, 16);
  eocd.writeUInt16LE(comment.length, 20);
  return Buffer.concat([prefix, ...locals, cd, eocd, comment]);
}

/** 独立校验式解析 ZIP/JMOD，用于核对顺序、extra、flags、CRC32 与解压数据 */
function parseSyntheticZip(buf) {
  const base = zipBase(buf);
  assert.ok(base >= 0, "找不到 ZIP 起点");
  let eocd = -1;
  for (let i = buf.length - 22; i >= base && i >= buf.length - 22 - 65535; i--) {
    if (buf.readUInt32LE(i) === SIG_EOCD) { eocd = i; break; }
  }
  assert.ok(eocd >= 0, "找不到 EOCD");
  const nent = buf.readUInt16LE(eocd + 10);
  const cdOff = buf.readUInt32LE(eocd + 16) + base;
  const commentLen = buf.readUInt16LE(eocd + 20);
  const comment = buf.subarray(eocd + 22, eocd + 22 + commentLen);

  let p = cdOff;
  const entries = [];
  for (let i = 0; i < nent; i++) {
    assert.equal(buf.readUInt32LE(p), SIG_CEN, `条目 ${i} 中央目录魔数损坏`);
    const cenFlags = buf.readUInt16LE(p + 8);
    const method = buf.readUInt16LE(p + 10);
    const crc = buf.readUInt32LE(p + 16);
    const csize = buf.readUInt32LE(p + 20);
    const usize = buf.readUInt32LE(p + 24);
    const nlen = buf.readUInt16LE(p + 28);
    const elen = buf.readUInt16LE(p + 30);
    const clen = buf.readUInt16LE(p + 32);
    const name = buf.subarray(p + 46, p + 46 + nlen).toString("utf8");
    const cenExtra = Buffer.from(buf.subarray(p + 46 + nlen, p + 46 + nlen + elen));
    const cenComment = Buffer.from(buf.subarray(p + 46 + nlen + elen, p + 46 + nlen + elen + clen));
    const lo = buf.readUInt32LE(p + 42) + base;
    p += 46 + nlen + elen + clen;

    assert.equal(buf.readUInt32LE(lo), SIG_LOC, `条目 ${name} 本地头魔数损坏`);
    const locFlags = buf.readUInt16LE(lo + 6);
    const locCrc = buf.readUInt32LE(lo + 14);
    const locCsize = buf.readUInt32LE(lo + 18);
    const locUsize = buf.readUInt32LE(lo + 22);
    const lnlen = buf.readUInt16LE(lo + 26);
    const lelen = buf.readUInt16LE(lo + 28);
    const lname = buf.subarray(lo + 30, lo + 30 + lnlen).toString("utf8");
    const localExtra = Buffer.from(buf.subarray(lo + 30 + lnlen, lo + 30 + lnlen + lelen));
    const comp = buf.subarray(lo + 30 + lnlen + lelen, lo + 30 + lnlen + lelen + csize);
    const data = method === 0 ? Buffer.from(comp) : zlib.inflateRawSync(comp);

    assert.equal(data.length, usize, `条目 ${name} 解压长度与中央目录不符`);
    assert.equal(crc32(data), crc, `条目 ${name} CRC32 与中央目录不符`);
    assert.equal(locCrc, crc, `条目 ${name} 本地头 CRC32 与中央目录不符`);
    assert.equal(locCsize, csize, `条目 ${name} 本地头压缩大小不符`);
    assert.equal(locUsize, usize, `条目 ${name} 本地头解压大小不符`);
    assert.equal(lname, name, `条目 ${name} 本地头文件名与中央目录不符`);
    entries.push({ name, method, data, cenFlags, locFlags, localExtra, cenExtra, cenComment });
  }
  return { base, prefix: Buffer.from(buf.subarray(0, base)), entries, comment };
}

test("createRelocator：包名校验、二进制等长替换、symlink 目标与内嵌 tar 路径重定位", () => {
  const rByPkg = createRelocator("ha.chi.neo");
  const rByPrefix = createRelocator("/data/data/ha.chi.neo/", TERMUX_PREFIX);
  assert.equal(rByPkg.to, "/data/data/ha.chi.neo/");
  assert.equal(rByPrefix.to, "/data/data/ha.chi.neo/");

  assert.throws(() => createRelocator("short"), /恰好 10 个字符/);
  assert.throws(() => createRelocator("too.long.pkg.name"), /恰好 10 个字符/);

  // 二进制多处命中 + 等长保证
  const binIn = Buffer.from("\x7fELF\0/data/data/com.termux/files/usr/lib:/data/data/com.termux/files/usr/glibc/lib\0");
  const [binOut, hits] = rByPkg.swap(binIn);
  assert.equal(hits, 2);
  assert.equal(binOut.length, binIn.length);
  assert.equal(binOut.includes(Buffer.from(TERMUX_PREFIX)), false);
  assert.equal(binOut.toString("latin1"), "\x7fELF\0/data/data/ha.chi.neo/files/usr/lib:/data/data/ha.chi.neo/files/usr/glibc/lib\0");

  // 无命中直接返回原 Buffer 引用（零拷贝）
  const cleanBuf = Buffer.from("no-prefix-here");
  const [sameRef, zeroHits] = rByPkg.swap(cleanBuf);
  assert.strictEqual(sameRef, cleanBuf);
  assert.equal(zeroHits, 0);

  // symlink 目标替换（绝对路径替换、相对路径不变）
  assert.equal(rByPkg.swapStr("/data/data/com.termux/files/usr/bin/python3.12"), "/data/data/ha.chi.neo/files/usr/bin/python3.12");
  assert.equal(rByPkg.swapStr("../lib/libssl.so.3"), "../lib/libssl.so.3");

  // tar 内嵌路径重定位（含 gdb auto-load 脚本与前缀外条目过滤）
  assert.equal(rByPkg.pathOf("./data/data/com.termux/files/usr/bin/git"), "usr/bin/git");
  assert.equal(
    rByPkg.pathOf("./data/data/com.termux/files/usr/share/gdb/auto-load/data/data/com.termux/files/usr/lib/libz.so.1-gdb.py"),
    "usr/share/gdb/auto-load/data/data/ha.chi.neo/files/usr/lib/libz.so.1-gdb.py",
  );
  assert.equal(rByPkg.pathOf("./etc/outside"), null);

  // ZIP 扩展名判定（大小写不敏感）
  for (const ext of ZIP_EXT) {
    assert.equal(looksLikeZip(`usr/lib/sample${ext}`), true);
    assert.equal(looksLikeZip(`usr/lib/sample${ext.toUpperCase()}`), true);
  }
  assert.equal(looksLikeZip("usr/bin/node"), false);
});

test("ZIP/JMOD 二进制往返：保持 jmod 头、条目顺序、0xCAFE extra、stored/deflate、清 bit3 并精确重算 CRC", () => {
  const R = createRelocator("ha.chi.neo");
  const jmodMagic = Buffer.from([0x4a, 0x4d, 0x01, 0x00]); // JM\x01\x00 (4 字节 JMOD 前置头)
  const jarExtra = Buffer.from([0xfe, 0xca, 0x00, 0x00]); // 0xCAFE jar marker
  const eocdComment = Buffer.from("tail-comment", "utf8");

  const orig = buildSyntheticZip([
    {
      name: "META-INF/MANIFEST.MF",
      method: 0,
      flags: 8, // 含数据描述符，验证清 bit 3
      localExtra: jarExtra,
      data: "Manifest-Version: 1.0\nHome: /data/data/com.termux/files/usr\n",
    },
    {
      name: "bin/java",
      method: 8, // deflate
      data: Buffer.from("\x7fELF\0RPATH=/data/data/com.termux/files/usr/lib\0/data/data/com.termux/files/usr/glibc/lib\0"),
    },
    {
      name: "resources/data/data/com.termux/files/usr/cfg.txt",
      method: 8,
      data: "unchanged-body-only-entry-name-hits",
    },
    {
      name: "classes/Untouched.class",
      method: 8,
      data: Buffer.from([0xca, 0xfe, 0xba, 0xbe, 0x00, 0x00, 0x00, 0x41]),
    },
  ], { prefix: jmodMagic, comment: eocdComment });

  assert.equal(zipBase(orig), 4);
  const [rewritten, hits] = R.relocateBytes("usr/lib/jvm/jmods/java.base.jmod", orig);
  assert.equal(hits, 4, "应命中 stored(1) + deflate(2) + entry name(1) = 4 处");
  assert.notStrictEqual(rewritten, orig);

  const parsed = parseSyntheticZip(rewritten);
  assert.equal(parsed.base, 4);
  assert.ok(parsed.prefix.equals(jmodMagic), "JMOD 4 字节头必须原样保留");
  assert.ok(parsed.comment.equals(eocdComment), "EOCD 注释尾巴必须原样保留");
  assert.deepEqual(
    parsed.entries.map((e) => e.name),
    [
      "META-INF/MANIFEST.MF",
      "bin/java",
      "resources/data/data/ha.chi.neo/files/usr/cfg.txt",
      "classes/Untouched.class",
    ],
    "中央目录条目顺序必须严格保持不变（防止 jlink 报 invalid data structure）",
  );
  assert.equal(parsed.entries[0].method, 0);
  assert.equal(parsed.entries[0].locFlags & 8, 0, "本地头 bit 3 必须清除");
  assert.equal(parsed.entries[0].cenFlags & 8, 0, "中央目录 bit 3 必须清除");
  assert.ok(parsed.entries[0].localExtra.equals(jarExtra), "本地头 0xCAFE extra 必须原样保留");
  assert.equal(parsed.entries[0].data.toString("utf8"), "Manifest-Version: 1.0\nHome: /data/data/ha.chi.neo/files/usr\n");
  assert.equal(parsed.entries[1].method, 8);
  assert.equal(
    parsed.entries[1].data.toString("latin1"),
    "\x7fELF\0RPATH=/data/data/ha.chi.neo/files/usr/lib\0/data/data/ha.chi.neo/files/usr/glibc/lib\0",
  );
  assert.equal(parsed.entries[2].data.toString("utf8"), "unchanged-body-only-entry-name-hits");
  assert.ok(parsed.entries[3].data.equals(Buffer.from([0xca, 0xfe, 0xba, 0xbe, 0x00, 0x00, 0x00, 0x41])));
});

test("ZIP 无命中与异常结构：签名 jar 无命中必须逐字节原样返回，畸形/zip64/未知算法安全退回", () => {
  const R = createRelocator("ha.chi.neo");
  const signedJar = buildSyntheticZip([
    { name: "META-INF/CERT.SF", method: 8, flags: 8, data: "Signature-Version: 1.0\nSHA-256-Digest: abc\n" },
    { name: "app/Main.class", method: 0, data: Buffer.from([0xca, 0xfe, 0xba, 0xbe]) },
  ], { comment: Buffer.from("signed") });

  const [sameJar, zeroHits] = rewriteZip(signedJar, R.swap);
  assert.equal(zeroHits, 0);
  assert.strictEqual(sameJar, signedJar, "无命中归档必须逐字节原样返回（不破坏签名）");

  // 非 ZIP
  const nonZip = Buffer.from("plain text /data/data/com.termux/");
  const [nzOut, nzHits] = rewriteZip(nonZip, R.swap);
  assert.strictEqual(nzOut, nonZip);
  assert.equal(nzHits, 0);

  // 未知压缩方式（method=99）安全退回
  const badMethodZip = buildSyntheticZip([
    { name: "x.txt", method: 0, data: "/data/data/com.termux/x" },
  ]);
  const cenOff = badMethodZip.readUInt32LE(badMethodZip.length - 6);
  badMethodZip.writeUInt16LE(99, cenOff + 10);
  const [bmOut, bmHits] = rewriteZip(badMethodZip, R.swap);
  assert.strictEqual(bmOut, badMethodZip);
  assert.equal(bmHits, 0);

  // zip64（nent=0xffff）安全退回
  const z64 = Buffer.from(signedJar);
  const eocdPos = z64.lastIndexOf(Buffer.from([0x50, 0x4b, 0x05, 0x06]));
  z64.writeUInt16LE(0xffff, eocdPos + 10);
  const [z64Out, z64Hits] = rewriteZip(z64, R.swap);
  assert.strictEqual(z64Out, z64);
  assert.equal(z64Hits, 0);

  // 截断缓冲安全退回
  const truncated = signedJar.subarray(0, signedJar.length - 30);
  const [trOut, trHits] = rewriteZip(truncated, R.swap);
  assert.strictEqual(trOut, truncated);
  assert.equal(trHits, 0);
});

test("Go overlay 顺序红线：devkit.mjs 严格先执行 GO_OVERLAY.replace 再执行等长重定位", (t) => {
  const devkitSrc = fs.readFileSync(path.join(HERE, "devkit.mjs"), "utf8");
  const idxOverlay = devkitSrc.indexOf('if (n === "golang") input = GO_OVERLAY.replace(clean, input);');
  const idxReloc = devkitSrc.indexOf("looksLikeZip(clean) ? rewriteZip(input, R.swap) : R.swap(input)", idxOverlay);
  assert.ok(idxOverlay > 0, "devkit.mjs 必须保留 GO_OVERLAY.replace");
  assert.ok(idxReloc > idxOverlay, "devkit.mjs 必须保证 GO_OVERLAY.replace 严格先于重定位");

  // 行为正反例：原包 go 二进制含 com.termux 前缀；先 overlay（校验原 deb 哈希并替换）再重定位成功；反之必报错
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-overlay-order-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const root = path.join(tmp, "overlay");
  const patch = path.join(tmp, "go.patch");
  fs.writeFileSync(patch, "go patch\n");
  const sha = (b) => crypto.createHash("sha256").update(b).digest("hex");
  const reqFiles = [
    "usr/lib/go/bin/go",
    "usr/lib/go/bin/gofmt",
    "usr/lib/go/src/syscall/exec_unix.go",
    "usr/lib/go/src/syscall/exec_linux.go",
    "usr/lib/go/src/runtime/runtime1.go",
  ];
  const pkg = { version: "3:1.27.5", sha256: "a".repeat(64) };
  const info = {
    format: 4, package: "golang", version: pkg.version, goVersion: "go1.27.5",
    debSha256: pkg.sha256, patchSha256: sha(fs.readFileSync(patch)),
    goos: "android", goarch: "arm64", internalLink: true,
    runtimeArgvFix: "android-arm64-goargs-system-linker64",
    execveFallback: "android-arm64-eacces-system-linker64",
    files: [],
  };
  const origBytes = new Map();
  for (const rel of reqFiles) {
    const before = Buffer.from(`orig:${rel}:/data/data/com.termux/files/usr`);
    const after = Buffer.from(`rebuilt:${rel}:/data/data/com.termux/files/usr`);
    origBytes.set(rel, before);
    const dest = path.join(root, rel);
    fs.mkdirSync(path.dirname(dest), { recursive: true });
    fs.writeFileSync(dest, after);
    info.files.push({ path: rel, originalSha256: sha(before), sha256: sha(after), size: after.length });
  }
  fs.writeFileSync(path.join(root, "rebuild-info.json"), JSON.stringify(info));

  const R = createRelocator("ha.chi.neo");
  // 正例：先 GO_OVERLAY.replace，再 R.relocateBytes
  const overlayOk = loadGoOverlay(root, pkg, patch);
  for (const rel of reqFiles) {
    const afterOverlay = overlayOk.replace(rel, origBytes.get(rel));
    const [finalBytes, hits] = R.relocateBytes(rel, afterOverlay);
    assert.equal(hits, 1);
    assert.equal(finalBytes.toString("utf8"), `rebuilt:${rel}:/data/data/ha.chi.neo/files/usr`);
  }
  overlayOk.finish();

  // 反例：若错误地先重定位再 overlay，原包哈希变化会立即触发 GO_OVERLAY 拒绝
  const overlayBad = loadGoOverlay(root, pkg, patch);
  const [relocFirst] = R.relocateBytes(reqFiles[0], origBytes.get(reqFiles[0]));
  assert.throws(() => overlayBad.replace(reqFiles[0], relocFirst), /原包内容/);
});

test("打包资产复制、TAG/FILES 清单、AppFiles 恢复语义与两端接线契约", (t) => {
  const buildSrc = fs.readFileSync(path.join(REPO, "scripts/build.sh"), "utf8");
  const devkitSrc = fs.readFileSync(path.join(HERE, "devkit.mjs"), "utf8");
  const pkgSrc = fs.readFileSync(path.join(REPO, "android/assets/bin/pkg.mjs"), "utf8");

  // 1. build.sh 复制 zip-relocate.mjs 进 app/bin 且 app/bin/* 纳入 TAG 和 FILES
  assert.match(buildSrc, /cp "\$ROOT\/devkit\/zip-relocate\.mjs" "\$A\/assets\/app\/bin\/"/);
  assert.match(buildSrc, /"\$A\/assets\/app\/bin\/"\*/);

  // 2. 两端都导入共享模块且不保留重复 rewriteZip / CRC_TABLE 实现，同时保持各自独立的依赖求解器
  assert.match(devkitSrc, /from "\.\/zip-relocate\.mjs"/);
  assert.match(pkgSrc, /from "\.\/zip-relocate\.mjs"/);
  assert.doesNotMatch(devkitSrc, /\bfunction rewriteZip\s*\(/);
  assert.doesNotMatch(pkgSrc, /\bfunction rewriteZip\s*\(/);
  assert.doesNotMatch(devkitSrc, /\bconst CRC_TABLE\s*=/);
  assert.doesNotMatch(pkgSrc, /\bconst CRC_TABLE\s*=/);
  // 各自独立求解器仍留在原处
  assert.match(devkitSrc, /\bfunction unzip\s*\(/, "devkit.mjs 保留 wheel 专用 unzip");
  assert.match(pkgSrc, /\bconst VERIFIED\s*=/, "pkg.mjs 保留端上白名单与独立求解器");

  // 3. 离线模拟 APK 打包后的 assets/app/bin 布局：FILES 清单覆盖、篡改检出恢复与运行时 import 解析
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-zip-reloc-assets-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const apkAppDir = path.join(tmp, "apk-assets-app");
  const binDir = path.join(apkAppDir, "bin");
  fs.mkdirSync(binDir, { recursive: true });
  for (const [src, name] of [
    [path.join(REPO, "android/assets/bin/pkg.mjs"), "pkg.mjs"],
    [path.join(REPO, "android/assets/bin/lockcheck.mjs"), "lockcheck.mjs"],
    [path.join(REPO, "devkit/pgp.mjs"), "pgp.mjs"],
    [path.join(REPO, "devkit/zip-relocate.mjs"), "zip-relocate.mjs"],
  ]) {
    fs.copyFileSync(src, path.join(binDir, name));
  }

  // 生成与 build.sh:206 完全等价的 FILES 清单
  const sha = (f) => crypto.createHash("sha256").update(fs.readFileSync(f)).digest("hex");
  const manifestLines = fs.readdirSync(binDir).sort().map((n) => `${sha(path.join(binDir, n))} bin/${n}`);
  const filesManifest = path.join(apkAppDir, "FILES");
  fs.writeFileSync(filesManifest, manifestLines.join("\n") + "\n");

  const expectedMap = new Map(
    fs.readFileSync(filesManifest, "utf8").trim().split("\n").map((l) => [l.slice(65), l.slice(0, 64)]),
  );
  assert.ok(expectedMap.has("bin/zip-relocate.mjs"), "FILES 清单必须登记 bin/zip-relocate.mjs");
  assert.equal(expectedMap.get("bin/zip-relocate.mjs"), sha(path.join(REPO, "devkit/zip-relocate.mjs")));

  // 模拟部署到设备 files/app 并篡改 bin/zip-relocate.mjs -> 校验必须检出并从 APK 镜像恢复
  const deployedDir = path.join(tmp, "device-files-app");
  fs.cpSync(apkAppDir, deployedDir, { recursive: true });
  const targetMod = path.join(deployedDir, "bin/zip-relocate.mjs");
  fs.appendFileSync(targetMod, "\n// tampered\n");
  const tampered = [...expectedMap.entries()]
    .filter(([rel, want]) => sha(path.join(deployedDir, rel)) !== want)
    .map(([rel]) => rel);
  assert.deepEqual(tampered, ["bin/zip-relocate.mjs"]);
  // 按安装包镜像还原
  fs.copyFileSync(path.join(apkAppDir, "bin/zip-relocate.mjs"), targetMod);
  assert.equal(sha(targetMod), expectedMap.get("bin/zip-relocate.mjs"));

  // 验证打包后目录中 ./zip-relocate.mjs 相对 import 在真实 Node ESM 下可正常解析并执行
  const probe = spawnSync(
    process.execPath,
    [
      "--input-type=module",
      "-e",
      `import { createRelocator } from ${JSON.stringify(pathToFileURL(targetMod).href)}; const R = createRelocator("ha.chi.neo"); if (R.swapStr("/data/data/com.termux/files/usr") !== "/data/data/ha.chi.neo/files/usr") process.exit(2);`,
    ],
    { encoding: "utf8" },
  );
  assert.equal(probe.status, 0, `打包后 zip-relocate.mjs 动态导入失败:\n${probe.stderr}`);
});
