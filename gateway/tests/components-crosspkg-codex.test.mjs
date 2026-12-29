// M-04 行为回归：
// 1. comp-relocate.mjs 双轨跨包迁移（轨道 1 等长二进制 cc.codroid → ha.chi.neo；轨道 2 变长软链/脚本/配置 → ha.chi.codnexture）
// 2. components.mjs 在 17 字节包名 ha.chi.codnexture 下免 CCAPP_COMP_TARGET_PKG 选包、先验 MANIFEST 再双轨迁移、执行 first-run.sh 并传 PREFIX
// 3. skill-meta.mjs + components.mjs 引擎感知技能目录（Codex 落 ~/.codex/skills，AGY 落 ~/.claude/skills；安装/补装/卸载一致）
// 4. android/assets/bin/pkg.mjs 解除 10 字节启动退出锁，在 ha.chi.codnexture 下 help/list/verified/install/uninstall 全通且双轨迁移安全
// 5. codex-instructions.mjs 清理硬编码 /sdcard/hachineo 回退，改用 /sdcard/codnexture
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
import {
  DEFAULT_BINARY_TARGET_PKG,
  isBinaryBuffer,
  relocateComponentStage,
  relocateCrossPkgTextAndLinks,
  resolveBinaryTargetPkg,
} from "../gw/comp-relocate.mjs";
import { buildCodexAndroidDeveloperInstructions } from "../gw/codex-instructions.mjs";

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");
const PKG_SCRIPT = path.join(REPO_ROOT, "android/assets/bin/pkg.mjs");
const TAR = spawnSync("sh", ["-c", "command -v tar"], { encoding: "utf8" }).stdout.trim();
const GZIP = spawnSync("sh", ["-c", "command -v gzip"], { encoding: "utf8" }).stdout.trim();
const SH = spawnSync("sh", ["-c", "command -v sh"], { encoding: "utf8" }).stdout.trim() || "/bin/sh";
const CURL = spawnSync("sh", ["-c", "command -v curl"], { encoding: "utf8" }).stdout.trim();
const TMP = fs.mkdtempSync(path.join(os.tmpdir(), "comp-crosspkg-codex-"));

after(() => {
  fs.rmSync(TMP, { recursive: true, force: true });
});

function crc32(buf) {
  let c = -1;
  for (let i = 0; i < buf.length; i++) {
    c ^= buf[i];
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
  }
  return (c ^ -1) >>> 0;
}

/** 构造最小合法 ZIP 归档（含 deflate 条目） */
function makeZip(entries) {
  const locals = [];
  const cens = [];
  let off = 0;
  for (const { name, data, deflate = true } of entries) {
    const nb = Buffer.from(name, "utf8");
    const raw = Buffer.isBuffer(data) ? data : Buffer.from(data, "utf8");
    const body = deflate ? zlib.deflateRawSync(raw) : raw;
    const method = deflate ? 8 : 0;
    const crc = crc32(raw);

    const lh = Buffer.alloc(30);
    lh.writeUInt32LE(0x04034b50, 0);
    lh.writeUInt16LE(20, 4);
    lh.writeUInt16LE(method, 8);
    lh.writeUInt32LE(crc, 14);
    lh.writeUInt32LE(body.length, 18);
    lh.writeUInt32LE(raw.length, 22);
    lh.writeUInt16LE(nb.length, 26);
    locals.push(lh, nb, body);

    const cen = Buffer.alloc(46);
    cen.writeUInt32LE(0x02014b50, 0);
    cen.writeUInt16LE(20, 4);
    cen.writeUInt16LE(20, 6);
    cen.writeUInt16LE(method, 10);
    cen.writeUInt32LE(crc, 16);
    cen.writeUInt32LE(body.length, 20);
    cen.writeUInt32LE(raw.length, 24);
    cen.writeUInt16LE(nb.length, 28);
    cen.writeUInt32LE(off, 42);
    cens.push(cen, nb);
    off += 30 + nb.length + body.length;
  }
  const cd = Buffer.concat(cens);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(entries.length, 8);
  eocd.writeUInt16LE(entries.length, 10);
  eocd.writeUInt32LE(cd.length, 12);
  eocd.writeUInt32LE(off, 16);
  return Buffer.concat([...locals, cd, eocd]);
}

function readZipEntry(buf, wantName) {
  const eocd = buf.lastIndexOf(Buffer.from([0x50, 0x4b, 0x05, 0x06]));
  assert.ok(eocd >= 0, "合法 ZIP 应包含 EOCD");
  const nent = buf.readUInt16LE(eocd + 10);
  let p = buf.readUInt32LE(eocd + 16);
  for (let i = 0; i < nent; i++) {
    assert.equal(buf.readUInt32LE(p), 0x02014b50);
    const method = buf.readUInt16LE(p + 10);
    const crc = buf.readUInt32LE(p + 16);
    const csize = buf.readUInt32LE(p + 20);
    const nlen = buf.readUInt16LE(p + 28);
    const elen = buf.readUInt16LE(p + 30);
    const clen = buf.readUInt16LE(p + 32);
    const lo = buf.readUInt32LE(p + 42);
    const name = buf.subarray(p + 46, p + 46 + nlen).toString("utf8");
    p += 46 + nlen + elen + clen;
    if (name !== wantName) continue;
    const lnlen = buf.readUInt16LE(lo + 26);
    const lelen = buf.readUInt16LE(lo + 28);
    const payload = buf.subarray(lo + 30 + lnlen + lelen, lo + 30 + lnlen + lelen + csize);
    const raw = method === 8 ? zlib.inflateRawSync(payload) : payload;
    assert.equal(crc32(raw), crc, `ZIP 条目 ${name} CRC32 必须一致`);
    return raw;
  }
  return null;
}

function buildUstar(entries) {
  const blocks = [];
  for (const e of entries) {
    const hdr = Buffer.alloc(512, 0);
    const data = e.data ? (Buffer.isBuffer(e.data) ? e.data : Buffer.from(e.data, "utf8")) : Buffer.alloc(0);
    hdr.write(e.name, 0, 100, "utf8");
    hdr.write((e.mode ?? (e.type === "5" ? 0o755 : 0o644)).toString(8).padStart(7, "0"), 100, 7, "ascii");
    hdr.write("0000000", 108, 7, "ascii");
    hdr.write("0000000", 116, 7, "ascii");
    hdr.write(data.length.toString(8).padStart(11, "0"), 124, 11, "ascii");
    hdr.write(Math.floor(Date.now() / 1000).toString(8).padStart(11, "0"), 136, 11, "ascii");
    hdr.fill(0x20, 148, 156);
    hdr.write(e.type || "0", 156, 1, "ascii");
    if (e.linkname) hdr.write(e.linkname, 157, 100, "utf8");
    hdr.write("ustar\0", 257, 6, "ascii");
    hdr.write("00", 263, 2, "ascii");
    let sum = 0;
    for (let i = 0; i < 512; i++) sum += hdr[i];
    hdr.write(sum.toString(8).padStart(6, "0") + "\0 ", 148, 8, "ascii");
    blocks.push(hdr);
    if (data.length) {
      blocks.push(data);
      const pad = (512 - (data.length % 512)) % 512;
      if (pad) blocks.push(Buffer.alloc(pad, 0));
    }
  }
  blocks.push(Buffer.alloc(1024, 0));
  return Buffer.concat(blocks);
}

function buildAr(members) {
  const chunks = [Buffer.from("!<arch>\n", "ascii")];
  for (const m of members) {
    const body = Buffer.isBuffer(m.data) ? m.data : Buffer.from(m.data, "utf8");
    const hdr =
      m.name.padEnd(16, " ") +
      "0".padEnd(12, " ") +
      "0".padEnd(6, " ") +
      "0".padEnd(6, " ") +
      "100644".padEnd(8, " ") +
      String(body.length).padEnd(10, " ") +
      "`\n";
    chunks.push(Buffer.from(hdr, "ascii"), body);
    if (body.length % 2 === 1) chunks.push(Buffer.from("\n", "ascii"));
  }
  return Buffer.concat(chunks);
}

function makeFakeElf(embeddedPath) {
  return Buffer.concat([
    Buffer.from([0x7f, 0x45, 0x4c, 0x46, 0x02, 0x01, 0x01, 0x00]),
    Buffer.alloc(16, 0x00),
    Buffer.from(embeddedPath, "utf8"),
    Buffer.from([0x00, 0x00, 0xaa, 0xbb, 0xcc, 0xdd]),
  ]);
}

test("comp-relocate 双轨迁移：ha.chi.codnexture（17B）ELF/.so/ZIP 等长改写到 us/hom 短软链，软链/文本直写规范路径", async () => {
  assert.equal(DEFAULT_BINARY_TARGET_PKG, "ha.chi.neo");
  assert.equal(resolveBinaryTargetPkg("ha.chi.codnexture", "cc.codroid"), "ha.chi.codnexture");
  assert.equal(resolveBinaryTargetPkg("ha.chi.codnexture1", "cc.codroid"), "ha.chi.codnexture1");
  assert.equal(resolveBinaryTargetPkg("ha.chi.codnexture.too.long", "cc.codroid"), "ha.chi.neo");
  assert.equal(resolveBinaryTargetPkg("ha.chi.neo", "cc.codroid"), "ha.chi.neo");
  assert.equal(resolveBinaryTargetPkg("", "cc.codroid"), "");

  const elfBuf = makeFakeElf("/data/data/cc.codroid/files/usr/lib:/data/data/cc.codroid/files/home/.cfg");
  const soBuf = makeFakeElf("/data/data/cc.codroid/files/usr/lib:/data/user/0/cc.codroid/files/usr/lib");
  const skipElf = makeFakeElf("/data/data/cc.codroid/files/usr/bin");
  const nulBin = Buffer.from("BIN\0/data/data/cc.codroid/files/usr/share\0END");
  const jarBuf = makeZip([{ name: "meta.txt", data: "home=/data/data/cc.codroid/files/usr/share/demo\n" }]);

  assert.equal(isBinaryBuffer(elfBuf), true);
  assert.equal(isBinaryBuffer(jarBuf), true);
  assert.equal(isBinaryBuffer(nulBin), true);
  assert.equal(isBinaryBuffer(Buffer.from("#!/data/data/ha.chi.neo/files/usr/bin/sh\necho ok\n")), false);

  const stageUsr = path.join(TMP, "stage-dual-track", "usr");
  fs.mkdirSync(path.join(stageUsr, "bin"), { recursive: true });
  fs.mkdirSync(path.join(stageUsr, "lib/pkgconfig"), { recursive: true });
  fs.mkdirSync(path.join(stageUsr, "libexec/devkit/components/demo"), { recursive: true });
  fs.mkdirSync(path.join(stageUsr, "var/lib/dpkg/info"), { recursive: true });
  fs.mkdirSync(path.join(stageUsr, "share/gdb/auto-load/data/data/cc.codroid"), { recursive: true });

  fs.writeFileSync(path.join(stageUsr, "bin/demo-elf"), elfBuf, { mode: 0o755 });
  fs.writeFileSync(path.join(stageUsr, "lib/libdemo.so"), soBuf, { mode: 0o644 });
  fs.writeFileSync(path.join(stageUsr, "lib/libtermux-exec.so"), skipElf, { mode: 0o644 });
  fs.writeFileSync(path.join(stageUsr, "lib/demo.jar"), jarBuf, { mode: 0o644 });
  fs.writeFileSync(path.join(stageUsr, "lib/data.bin"), nulBin, { mode: 0o644 });
  fs.writeFileSync(
    path.join(stageUsr, "bin/demo-sh"),
    "#!/data/data/cc.codroid/files/usr/bin/env sh\nROOT=/data/data/cc.codroid/files/usr\nHOME_D=/data/data/cc.codroid/files/home\n",
  );
  fs.chmodSync(path.join(stageUsr, "bin/demo-sh"), 0o555);
  fs.writeFileSync(
    path.join(stageUsr, "libexec/devkit/components/demo/first-run.sh"),
    "#!/data/data/cc.codroid/files/usr/bin/sh\necho /data/data/cc.codroid/files/usr/etc\n",
    { mode: 0o755 },
  );
  fs.writeFileSync(
    path.join(stageUsr, "lib/pkgconfig/demo.pc"),
    "prefix=/data/data/cc.codroid/files/usr\nlibdir=${prefix}/lib\nName: demo\n",
  );
  fs.writeFileSync(
    path.join(stageUsr, "lib/libdemo.la"),
    "libdir='/data/data/cc.codroid/files/usr/lib'\ndependency_libs=' -L/data/user/0/cc.codroid/files/usr/lib'\n",
  );
  fs.writeFileSync(
    path.join(stageUsr, "var/lib/dpkg/info/demo.list"),
    "/data/data/cc.codroid/files/usr/bin/demo-elf\n/data/data/cc.codroid/files/usr/share/gdb/auto-load/data/data/cc.codroid\n",
  );
  fs.writeFileSync(
    path.join(stageUsr, "share/gdb/auto-load/data/data/cc.codroid/demo.py"),
    "# /data/data/cc.codroid/files/usr/lib/libdemo.so\n",
  );
  fs.symlinkSync("/data/data/cc.codroid/files/usr/bin/demo-elf", path.join(stageUsr, "bin/abs-link"));
  fs.symlinkSync("/data/user/0/cc.codroid/files/usr/bin/demo-elf", path.join(stageUsr, "bin/user0-link"));
  fs.symlinkSync("libdemo.so", path.join(stageUsr, "lib/libdemo.so.1"));

  const codexPrefix = "/data/data/ha.chi.codnexture/files/usr";
  const codexHome = "/data/data/ha.chi.codnexture/files/home";
  const res = await relocateComponentStage(stageUsr, {
    fromPkg: "cc.codroid",
    ownPkg: "ha.chi.codnexture",
    toPrefix: codexPrefix,
    compat: true,
  });

  assert.equal(res.binaryTargetPkg, "ha.chi.codnexture");
  assert.deepEqual(res.shortSymlinks, { usr: "us", home: "hom" });
  assert.equal(res.didTrack1, true);
  assert.equal(res.didTrack2, true);
  assert.ok(res.skippedBinary >= 4, `应跳过 ELF/.so/ZIP/含 NUL 二进制，实际 skippedBinary=${res.skippedBinary}`);

  // 轨道 1 二进制：长度完全不变、ELF 头完好、落到等长短软链 ha.chi.codnexture/us 与 hom（零回退 ha.chi.neo）
  const outElf = fs.readFileSync(path.join(stageUsr, "bin/demo-elf"));
  assert.equal(outElf.length, elfBuf.length);
  assert.deepEqual(outElf.subarray(0, 4), Buffer.from([0x7f, 0x45, 0x4c, 0x46]));
  assert.ok(outElf.includes(Buffer.from("/data/data/ha.chi.codnexture/us/lib")));
  assert.ok(outElf.includes(Buffer.from("/data/data/ha.chi.codnexture/hom/.cfg")));
  assert.equal(outElf.includes(Buffer.from("ha.chi.neo")), false);
  assert.equal(outElf.includes(Buffer.from("cc.codroid")), false);

  const outSo = fs.readFileSync(path.join(stageUsr, "lib/libdemo.so"));
  assert.equal(outSo.length, soBuf.length);
  assert.ok(outSo.includes(Buffer.from("/data/data/ha.chi.codnexture/us/lib")));
  assert.ok(outSo.includes(Buffer.from("/data/user/0/ha.chi.codnexture/us/lib")));
  assert.equal(outSo.includes(Buffer.from("ha.chi.neo")), false);

  // 保护名单 ELF（libtermux-exec*）必须逐字节不动
  assert.deepEqual(fs.readFileSync(path.join(stageUsr, "lib/libtermux-exec.so")), skipElf);

  const outNul = fs.readFileSync(path.join(stageUsr, "lib/data.bin"));
  assert.equal(outNul.length, nulBin.length);
  assert.ok(outNul.includes(Buffer.from("/data/data/ha.chi.codnexture/us/share")));
  assert.equal(outNul.includes(Buffer.from("ha.chi.neo")), false);

  const outJar = fs.readFileSync(path.join(stageUsr, "lib/demo.jar"));
  const jarEntry = readZipEntry(outJar, "meta.txt");
  assert.equal(jarEntry.toString("utf8"), "home=/data/data/ha.chi.codnexture/us/share/demo\n");

  // 轨道 2 软链与文本文件：变长迁到 ha.chi.codnexture 规范路径（覆盖 /files/usr 与 /files/home），相对软链与只读权限保留
  assert.equal(fs.readlinkSync(path.join(stageUsr, "bin/abs-link")), `${codexPrefix}/bin/demo-elf`);
  assert.equal(fs.readlinkSync(path.join(stageUsr, "bin/user0-link")), `${codexPrefix}/bin/demo-elf`);
  assert.equal(fs.readlinkSync(path.join(stageUsr, "lib/libdemo.so.1")), "libdemo.so");
  assert.equal(
    fs.readFileSync(path.join(stageUsr, "bin/demo-sh"), "utf8"),
    `#!${codexPrefix}/bin/env sh\nROOT=${codexPrefix}\nHOME_D=${codexHome}\n`,
  );
  assert.equal(fs.statSync(path.join(stageUsr, "bin/demo-sh")).mode & 0o777, 0o555);
  assert.equal(
    fs.readFileSync(path.join(stageUsr, "libexec/devkit/components/demo/first-run.sh"), "utf8"),
    `#!${codexPrefix}/bin/sh\necho ${codexPrefix}/etc\n`,
  );
  assert.equal(
    fs.readFileSync(path.join(stageUsr, "lib/pkgconfig/demo.pc"), "utf8"),
    `prefix=${codexPrefix}\nlibdir=\${prefix}/lib\nName: demo\n`,
  );
  assert.equal(
    fs.readFileSync(path.join(stageUsr, "lib/libdemo.la"), "utf8"),
    `libdir='${codexPrefix}/lib'\ndependency_libs=' -L${codexPrefix}/lib'\n`,
  );
  assert.equal(
    fs.readFileSync(path.join(stageUsr, "var/lib/dpkg/info/demo.list"), "utf8"),
    `${codexPrefix}/bin/demo-elf\n${codexPrefix}/share/gdb/auto-load/data/data/ha.chi.codnexture\n`,
  );
  assert.equal(
    fs.readFileSync(path.join(stageUsr, "share/gdb/auto-load/data/data/ha.chi.codnexture/demo.py"), "utf8"),
    `# ${codexPrefix}/lib/libdemo.so\n`,
  );

  // 单路径数组模式 + compat=false 原生 ha.chi.neo 构建在 ha.chi.codnexture 上仍走轨道 2
  const singleDir = path.join(TMP, "stage-single-paths");
  fs.mkdirSync(singleDir, { recursive: true });
  const fTxt = path.join(singleDir, "cfg.sh");
  const fElf = path.join(singleDir, "bin.elf");
  const fLnk = path.join(singleDir, "run");
  fs.writeFileSync(fTxt, "#!/data/data/ha.chi.neo/files/usr/bin/sh\n");
  const nativeElf = makeFakeElf("/data/data/ha.chi.neo/files/usr/lib");
  fs.writeFileSync(fElf, nativeElf);
  fs.symlinkSync("/data/user/0/ha.chi.neo/files/usr/bin/sh", fLnk);
  const sRes = await relocateCrossPkgTextAndLinks(
    [fTxt, fElf, fLnk],
    "/data/data/ha.chi.neo/files/usr",
    codexPrefix,
  );
  assert.equal(sRes.files, 1);
  assert.equal(sRes.links, 1);
  assert.equal(sRes.skippedBinary, 1);
  assert.equal(fs.readFileSync(fTxt, "utf8"), `#!${codexPrefix}/bin/sh\n`);
  assert.equal(fs.readlinkSync(fLnk), `${codexPrefix}/bin/sh`);
  assert.ok(fs.readFileSync(fElf).equals(nativeElf));
});

test("components.mjs 在 ha.chi.codnexture（17B，无 CCAPP_COMP_TARGET_PKG）下端到端安装、先验 MANIFEST、执行 first-run.sh 且技能落 ~/.codex/skills", { skip: TAR && CURL ? false : "无 tar/curl" }, () => {
  const work = path.join(TMP, "comp-codex-e2e");
  const fakeHome = path.join(work, "home");
  const fakePrefix = path.join(work, "data/data/ha.chi.codnexture/files/usr");
  fs.mkdirSync(path.join(fakeHome), { recursive: true });
  fs.mkdirSync(path.join(fakePrefix, "bin"), { recursive: true });
  fs.mkdirSync(path.join(fakePrefix, "libexec/devkit"), { recursive: true });
  fs.symlinkSync(TAR, path.join(fakePrefix, "bin/tar"));
  if (GZIP) fs.symlinkSync(GZIP, path.join(fakePrefix, "bin/gzip"));
  fs.symlinkSync(CURL, path.join(fakePrefix, "bin/curl"));
  fs.symlinkSync(SH, path.join(fakePrefix, "bin/sh"));

  const dkSha = "a".repeat(64);
  fs.writeFileSync(path.join(fakePrefix, ".devkit-ok"), JSON.stringify({ sha256: dkSha }));
  fs.writeFileSync(path.join(fakePrefix, "libexec/devkit/FILES"), "");
  fs.writeFileSync(path.join(fakePrefix, "libexec/devkit/MANIFEST"), "");
  fs.writeFileSync(path.join(fakePrefix, ".devkit-manifest"), "");

  // 打包一个模拟上游 cc.codroid 组件（含 ELF、软链、脚本、.pc/.la、first-run.sh、SKILL.md）
  function packComponent(id, { tamperAfterManifest = false } = {}) {
    const src = path.join(work, "pkg-src-" + id + (tamperAfterManifest ? "-bad" : ""));
    fs.rmSync(src, { recursive: true, force: true });
    const usr = path.join(src, "usr");
    const lx = `libexec/devkit/components/${id}`;
    fs.mkdirSync(path.join(usr, "bin"), { recursive: true });
    fs.mkdirSync(path.join(usr, "lib/pkgconfig"), { recursive: true });
    fs.mkdirSync(path.join(usr, lx), { recursive: true });
    fs.mkdirSync(path.join(usr, `share/cccodroid/components/${id}/skill`), { recursive: true });

    const elf = makeFakeElf("/data/data/cc.codroid/files/usr/lib");
    const marker = path.join(work, `first-run-${id}.out`);
    const files = [
      ["bin/demo-elf", elf, 0o755],
      ["bin/demo-sh", "#!/data/data/cc.codroid/files/usr/bin/sh\necho /data/data/cc.codroid/files/usr\n", 0o755],
      ["lib/pkgconfig/demo.pc", "prefix=/data/data/cc.codroid/files/usr\nName: demo\n", 0o644],
      ["lib/libdemo.la", "libdir='/data/data/cc.codroid/files/usr/lib'\n", 0o644],
      [
        `${lx}/first-run.sh`,
        `#!/data/data/cc.codroid/files/usr/bin/sh\nprintf '%s|%s' "$PREFIX" "/data/data/cc.codroid/files/usr" > "$TEST_FIRST_RUN_MARKER"\n`,
        0o755,
      ],
      [
        `share/cccodroid/components/${id}/skill/SKILL.md`,
        `---\nname: ${id}-skill\ndescription: Cross-pkg Codex skill\n---\n# ${id}\n`,
        0o644,
      ],
    ];
    const manLines = [];
    for (const [rel, content, mode] of files) {
      const abs = path.join(usr, rel);
      const buf = Buffer.isBuffer(content) ? content : Buffer.from(content, "utf8");
      fs.writeFileSync(abs, buf, { mode });
      const h = crypto.createHash("sha256").update(buf).digest("hex");
      manLines.push(`${h} ${buf.length} ${rel}`);
    }
    fs.symlinkSync("/data/data/cc.codroid/files/usr/bin/demo-elf", path.join(usr, "bin/demo-link"));
    fs.writeFileSync(path.join(usr, lx, "MANIFEST"), manLines.join("\n") + "\n");
    if (tamperAfterManifest) {
      fs.writeFileSync(path.join(usr, "bin/demo-sh"), "#!/data/data/cc.codroid/files/usr/bin/sh\necho TAMPERED\n", { mode: 0o755 });
    }
    const gz = path.join(work, `${id}${tamperAfterManifest ? "-bad" : ""}.tar.gz`);
    const r = spawnSync(TAR, ["-czf", gz, "-C", src, "usr"], { encoding: "utf8" });
    assert.equal(r.status, 0, r.stderr);
    const rawGz = fs.readFileSync(gz);
    return {
      gz,
      rawGz,
      sha256: crypto.createHash("sha256").update(rawGz).digest("hex"),
      bytes: rawGz.length,
      elfLen: elf.length,
      marker,
    };
  }

  const good = packComponent("demo-codex");
  const bad = packComponent("demo-bad", { tamperAfterManifest: true });

  const runner = path.join(work, "run-comp-codex.mjs");
  fs.writeFileSync(runner, `
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { pathToFileURL } from "node:url";

const repoRoot = ${JSON.stringify(REPO_ROOT)};
const { PREFIX, CFG } = await import(pathToFileURL(path.join(repoRoot, "gateway/gw/config.mjs")).href);
const { SKILLS_DIR, activeSkillsDir } = await import(pathToFileURL(path.join(repoRoot, "gateway/gw/skill-meta.mjs")).href);
const { _compForTest, compIndexCache, compRemove, compHealSkills, compRecord, skillDst } =
  await import(pathToFileURL(path.join(repoRoot, "gateway/gw/components.mjs")).href);

assert.equal(_compForTest.ownPkgId(), "ha.chi.codnexture");
assert.equal(activeSkillsDir(), path.join(CFG.home, ".codex", "skills"));
assert.equal(SKILLS_DIR, path.join(CFG.home, ".codex", "skills"));
assert.equal(skillDst("demo-codex-skill"), path.join(CFG.home, ".codex", "skills", "demo-codex-skill"));

const goodGz = fs.readFileSync(${JSON.stringify(good.gz)});
const badGz = fs.readFileSync(${JSON.stringify(bad.gz)});
const srv = http.createServer((req, res) => {
  if (req.url === "/good.tar.gz") { res.writeHead(200, { "Content-Length": goodGz.length }); res.end(goodGz); return; }
  if (req.url === "/bad.tar.gz") { res.writeHead(200, { "Content-Length": badGz.length }); res.end(badGz); return; }
  res.writeHead(404); res.end();
});
await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
const base = \`http://127.0.0.1:\${srv.address().port}\`;

try {
  // 1) compBuildFor 在 17B ha.chi.codnexture 下能选出上游 cc.codroid 兼容构建
  const upstreamEntry = {
    source: "community",
    signed: true,
    builds: [{
      base: "b".repeat(64),
      baseTag: "2026.12.01",
      version: "1.0.0",
      upstream: "1.0.0",
      url: "https://github.com/greyoak111/cccodroid-components/releases/download/demo/demo.tar.gz",
      sha256: ${JSON.stringify(good.sha256)},
      bytes: ${good.bytes},
      installed: 4096,
      baseDeps: [],
      skill: "usr/share/cccodroid/components/demo-codex/skill",
    }],
  };
  const picked = _compForTest.compBuildFor(upstreamEntry, { sha256: ${JSON.stringify(dkSha)} }, { "demo-codex": upstreamEntry });
  assert.ok(picked, "ha.chi.codnexture 必须能选中上游 cc.codroid 兼容构建");
  assert.equal(picked._compat, true);

  // 2) 端到端安装（将预下好的压缩包放到暂存区，直接走真实解包 → MANIFEST 校验 → 双轨迁移 → 切换 → first-run.sh → 技能落盘）
  const stageDir = path.join(path.dirname(PREFIX), "components", ".staging");
  fs.mkdirSync(stageDir, { recursive: true });
  fs.writeFileSync(path.join(stageDir, "demo-codex-" + ${JSON.stringify(good.sha256)}.slice(0, 12) + ".tar.gz"), goodGz);
  fs.writeFileSync(path.join(stageDir, "demo-bad-" + ${JSON.stringify(bad.sha256)}.slice(0, 12) + ".tar.gz"), badGz);

  compIndexCache.at = Date.now();
  compIndexCache.error = "";
  compIndexCache.data = {
    components: {
      "demo-codex": {
        source: "community",
        signed: true,
        builds: [{
          ...upstreamEntry.builds[0],
          url: "https://github.com/greyoak111/cccodroid-components/releases/download/demo/good.tar.gz",
        }],
      },
      "demo-bad": {
        source: "community",
        signed: true,
        builds: [{
          base: "b".repeat(64),
          baseTag: "2026.12.01",
          version: "1.0.0",
          upstream: "1.0.0",
          url: "https://github.com/greyoak111/cccodroid-components/releases/download/demo/bad.tar.gz",
          sha256: ${JSON.stringify(bad.sha256)},
          bytes: ${bad.bytes},
          installed: 4096,
          baseDeps: [],
        }],
      },
    },
  };

  // 先验证 MANIFEST 校验在迁移之前执行：篡改文件必然被拒且 $PREFIX 不留痕
  const badStart = await _compForTest.compStart("demo-bad");
  assert.ok(badStart.job, JSON.stringify(badStart));
  await badStart.job.promise;
  assert.ok(badStart.job.error, "被篡改的组件包必须在 MANIFEST 校验阶段失败");
  assert.equal(fs.existsSync(path.join(PREFIX, "bin/demo-sh")), false);

  // 再验证正常组件端到端安装
  const start = await _compForTest.compStart("demo-codex");
  assert.ok(start.job, JSON.stringify(start));
  await start.job.promise;
  assert.equal(start.job.error, "", "demo-codex 安装应成功，实际错误：" + start.job.error);

  const rec = compRecord("demo-codex");
  assert.equal(rec?.state, "ok");
  assert.equal(rec?.skill, "demo-codex-skill");

  // ELF 等长短软链迁到 ha.chi.codnexture/us，自动建 dataDir/us 与 hom；软链、脚本、.pc/.la、first-run.sh 变长迁到当前 $PREFIX
  const elfDisk = fs.readFileSync(path.join(PREFIX, "bin/demo-elf"));
  assert.equal(elfDisk.length, ${good.elfLen});
  assert.deepEqual(elfDisk.subarray(0, 4), Buffer.from([0x7f, 0x45, 0x4c, 0x46]));
  assert.ok(elfDisk.includes(Buffer.from("/data/data/ha.chi.codnexture/us/lib")));
  assert.equal(elfDisk.includes(Buffer.from("ha.chi.neo")), false);
  const compDataDir = path.dirname(path.dirname(PREFIX));
  assert.equal(fs.readlinkSync(path.join(compDataDir, "us")), "files/usr");
  assert.equal(fs.readlinkSync(path.join(compDataDir, "hom")), "files/home");

  assert.equal(fs.readlinkSync(path.join(PREFIX, "bin/demo-link")), path.join(PREFIX, "bin/demo-elf"));
  assert.equal(fs.readFileSync(path.join(PREFIX, "bin/demo-sh"), "utf8"), \`#!\${PREFIX}/bin/sh\\necho \${PREFIX}\\n\`);
  assert.equal(fs.readFileSync(path.join(PREFIX, "lib/pkgconfig/demo.pc"), "utf8"), \`prefix=\${PREFIX}\\nName: demo\\n\`);
  assert.equal(fs.readFileSync(path.join(PREFIX, "lib/libdemo.la"), "utf8"), \`libdir='\${PREFIX}/lib'\\n\`);

  // first-run.sh 既已完成文本迁移，也收到正确的 PREFIX 环境变量
  assert.equal(fs.readFileSync(${JSON.stringify(good.marker)}, "utf8"), \`\${PREFIX}|\${PREFIX}\`);

  // 技能落盘 ~/.codex/skills 而非 ~/.claude/skills
  const codexSkill = path.join(CFG.home, ".codex", "skills", "demo-codex-skill");
  const claudeSkill = path.join(CFG.home, ".claude", "skills", "demo-codex-skill");
  assert.equal(fs.existsSync(path.join(codexSkill, "SKILL.md")), true);
  assert.equal(fs.existsSync(claudeSkill), false);

  // compHealSkills 在 Codex 引擎下补装到 ~/.codex/skills
  fs.rmSync(codexSkill, { recursive: true, force: true });
  rec.skill = "";
  _compForTest.compWriteRecord("demo-codex", rec);
  await compHealSkills();
  assert.equal(fs.existsSync(path.join(codexSkill, "SKILL.md")), true);
  assert.equal(fs.existsSync(claudeSkill), false);
  assert.equal(compRecord("demo-codex")?.skill, "demo-codex-skill");

  // 卸载连同 ~/.codex/skills 里的组件技能一起清干净
  const rm = await compRemove("demo-codex");
  assert.equal(rm.ok, true, JSON.stringify(rm));
  assert.equal(fs.existsSync(codexSkill), false);
  assert.equal(fs.existsSync(path.join(PREFIX, "bin/demo-elf")), false);
} finally {
  srv.close();
}
`);

  const env = {
    ...process.env,
    CCAPP_TEST: "1",
    CCAPP_ENGINE: "codex",
    APP_ENGINE: "codex",
    CCAPP_HOME: fakeHome,
    HOME: fakeHome,
    CCAPP_PREFIX: fakePrefix,
    PREFIX: fakePrefix,
    CCAPP_WORKSPACE: path.join(work, "ws"),
    CCAPP_COMPONENTS_ALLOW_UNSIGNED: "1",
    CCAPP_COMPONENTS_MIRROR_BASE: "",
    TEST_FIRST_RUN_MARKER: good.marker,
  };
  delete env.CCAPP_COMP_TARGET_PKG;
  delete env.CODEX_HOME;

  const r = spawnSync(process.execPath, [runner], { env, encoding: "utf8" });
  assert.equal(r.status, 0, `Codex 组件回归脚本失败:\nstdout:\n${r.stdout}\nstderr:\n${r.stderr}`);

  // 再验证 AGY 引擎主写 ~/.gemini/config/skills，同时保留 ~/.claude/skills 作只读迁移来源（[40] + N15）
  const agyHome = path.join(work, "agy-home");
  fs.mkdirSync(agyHome, { recursive: true });
  const agyEnv = {
    ...process.env,
    CCAPP_TEST: "1",
    CCAPP_ENGINE: "agy",
    APP_ENGINE: "agy",
    CCAPP_HOME: agyHome,
    HOME: agyHome,
    CCAPP_PREFIX: fakePrefix,
    CCAPP_WORKSPACE: path.join(work, "ws"),
  };
  delete agyEnv.CODEX_HOME;
  const agyCheck = spawnSync(process.execPath, [
    "--input-type=module",
    "-e",
    `import assert from "node:assert/strict";
     import path from "node:path";
     import { pathToFileURL } from "node:url";
     const root = ${JSON.stringify(REPO_ROOT)};
     const { activeSkillsDir, resolveSkillRoots, SKILLS_DIR } = await import(pathToFileURL(path.join(root, "gateway/gw/skill-meta.mjs")).href);
     const { skillDst } = await import(pathToFileURL(path.join(root, "gateway/gw/components.mjs")).href);
     const want = path.join(${JSON.stringify(agyHome)}, ".gemini", "config", "skills");
     assert.equal(activeSkillsDir(), want);
     assert.equal(SKILLS_DIR, want);
     assert.equal(skillDst("demo"), path.join(want, "demo"));
     const roots = resolveSkillRoots("agy", ${JSON.stringify(agyHome)});
     assert.equal(roots.primary, want);
     assert.equal(roots.extra.some((x) => x.source === "claude-legacy"), false);
     assert.ok(roots.extra.some((x) => x.source === "agents" && x.dir === path.join(${JSON.stringify(agyHome)}, ".agents", "skills")));`,
  ], { env: agyEnv, encoding: "utf8" });
  assert.equal(agyCheck.status, 0, `AGY 技能目录回归失败:\n${agyCheck.stdout}\n${agyCheck.stderr}`);
});

test("pkg.mjs 解除 10 字节启动锁：ha.chi.codnexture 下 help/list/verified/install/uninstall 全通且 ELF/ZIP 走等长短软链 us/hom、软链/脚本/配置直写规范路径", { skip: TAR ? false : "无 tar" }, () => {
  const work = path.join(TMP, "pkg-codnexture");
  const vData = "/data/data/ha.chi.codnexture";
  const vFiles = `${vData}/files`;
  const vPrefix = `${vFiles}/usr`;
  const vHome = `${vFiles}/home`;
  const rFiles = path.join(work, "files");
  const rUsr = path.join(rFiles, "usr");
  const rPkg = path.join(rFiles, "pkg");
  const rInfo = path.join(rUsr, "var/lib/dpkg/info");
  fs.mkdirSync(path.join(rUsr, "bin"), { recursive: true });
  fs.mkdirSync(path.join(rUsr, "etc/tls"), { recursive: true });
  fs.mkdirSync(path.join(rUsr, "share/misc"), { recursive: true });
  fs.mkdirSync(rInfo, { recursive: true });
  fs.mkdirSync(path.join(rPkg, "index"), { recursive: true });
  fs.mkdirSync(path.join(rPkg, "cache"), { recursive: true });
  fs.symlinkSync(TAR, path.join(rUsr, "bin/tar"));
  if (GZIP) fs.symlinkSync(GZIP, path.join(rUsr, "bin/gzip"));
  fs.symlinkSync(SH, path.join(rUsr, "bin/sh"));
  fs.writeFileSync(path.join(rUsr, "etc/tls/cert.pem"), "CERT\n");
  fs.writeFileSync(path.join(rUsr, "share/misc/magic.mgc"), "MAGIC\n");
  fs.writeFileSync(path.join(rUsr, ".devkit-ok"), JSON.stringify({ sha256: "dk-codnexture-test" }));

  // 模拟底座 devkit 留下的 ha.chi.neo 路径 .list，验证 owners() 在跨包下仍认得出底座文件
  fs.writeFileSync(path.join(rUsr, "share/base-owned.txt"), "keep-me\n");
  fs.writeFileSync(path.join(rInfo, "base-core.list"), "/data/data/ha.chi.neo/files/usr/share/base-owned.txt\n");

  const elfPayload = makeFakeElf("/data/data/com.termux/files/usr/lib:/data/data/com.termux/files/home/.cfg");
  const pkgJarPayload = makeZip([{ name: "cfg.txt", data: "prefix=/data/data/com.termux/files/usr/share/demo\n" }]);
  const cliPhar = Buffer.concat([
    Buffer.from("#!/data/data/com.termux/files/usr/bin/php\n<?php __HALT_COMPILER(); ?>"),
    Buffer.alloc(40, 0x33),
    Buffer.from("GBMB"),
  ]);
  const libPhar = Buffer.concat([
    Buffer.from("#!/data/data/com.termux/files/usr/bin/php\n<?php /* /data/data/com.termux/ */ ?>"),
    Buffer.alloc(40, 0x44),
    Buffer.from("GBMB"),
  ]);
  const postinstMarker = path.join(work, "postinst-ran.txt");

  const dataGz = zlib.gzipSync(buildUstar([
    { name: "./data/data/com.termux/files/usr/bin/", type: "5", mode: 0o755 },
    { name: "./data/data/com.termux/files/usr/bin/native-elf", type: "0", mode: 0o755, data: elfPayload },
    { name: "./data/data/com.termux/files/usr/bin/native-link", type: "2", mode: 0o777, linkname: "/data/data/com.termux/files/usr/bin/native-elf" },
    { name: "./data/data/com.termux/files/usr/bin/run-tool", type: "0", mode: 0o755, data: "#!/data/data/com.termux/files/usr/bin/sh\necho /data/data/com.termux/files/usr /data/data/com.termux/files/home\n" },
    { name: "./data/data/com.termux/files/usr/bin/demo-phar", type: "0", mode: 0o755, data: cliPhar },
    { name: "./data/data/com.termux/files/usr/lib/", type: "5", mode: 0o755 },
    { name: "./data/data/com.termux/files/usr/lib/demo.jar", type: "0", mode: 0o644, data: pkgJarPayload },
    { name: "./data/data/com.termux/files/usr/lib/libdemo.la", type: "0", mode: 0o644, data: "libdir='/data/data/com.termux/files/usr/lib'\n" },
    { name: "./data/data/com.termux/files/usr/lib/libnative.so", type: "2", mode: 0o777, linkname: "libnative.so.1" },
    { name: "./data/data/com.termux/files/usr/lib/pkgconfig/", type: "5", mode: 0o755 },
    { name: "./data/data/com.termux/files/usr/lib/pkgconfig/demo.pc", type: "0", mode: 0o644, data: "prefix=/data/data/com.termux/files/usr\nName: demo\n" },
    { name: "./data/data/com.termux/files/usr/share/php/", type: "5", mode: 0o755 },
    { name: "./data/data/com.termux/files/usr/share/php/lib.phar", type: "0", mode: 0o644, data: libPhar },
    { name: "./data/data/com.termux/files/usr/share/base-owned.txt", type: "0", mode: 0o644, data: "overwrite-attempt\n" },
  ]));
  const ctrlGz = zlib.gzipSync(buildUstar([
    {
      name: "./postinst",
      type: "0",
      mode: 0o755,
      data: `#!/data/data/com.termux/files/usr/bin/sh\nprintf '%s|%s|%s|%s|%s' "$PREFIX" "/data/data/com.termux/files/usr" "$CURL_CA_BUNDLE" "$SSL_CERT_FILE" "$MAGIC" > "$TEST_POSTINST_MARKER"\n`,
    },
  ]));
  const deb = buildAr([
    { name: "debian-binary", data: "2.0\n" },
    { name: "control.tar.gz", data: ctrlGz },
    { name: "data.tar.gz", data: dataGz },
  ]);
  const debSha = crypto.createHash("sha256").update(deb).digest("hex");
  const debName = "demo-crosspkg_1.2.3_aarch64.deb";
  fs.writeFileSync(path.join(rPkg, "cache", debName), deb);

  const now = Date.now();
  fs.writeFileSync(path.join(rPkg, "index/main.json"), JSON.stringify({
    at: now, date: "test", from: "https://example.invalid/",
    pkgs: {
      "demo-crosspkg": { v: "1.2.3", f: `pool/main/d/demo-crosspkg/${debName}`, h: debSha, s: deb.length, i: 8192, d: "", p: "", t: "crosspkg test", hp: "" },
    },
  }));
  fs.writeFileSync(path.join(rPkg, "index/glibc.json"), JSON.stringify({ at: now, date: "test", from: "https://example.invalid/", pkgs: {} }));
  fs.writeFileSync(path.join(rPkg, "index/x11.json"), JSON.stringify({ at: now, date: "test", from: "https://example.invalid/", pkgs: {} }));

  const preload = path.join(work, "pkg-sandbox.mjs");
  fs.writeFileSync(preload, `
import fs from "node:fs";
import cp from "node:child_process";
import { syncBuiltinESMExports } from "node:module";
const V = ${JSON.stringify(vData)};
const R = ${JSON.stringify(work)};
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

  const pkgBinDir = path.join(work, "bin");
  fs.mkdirSync(pkgBinDir, { recursive: true });
  fs.copyFileSync(PKG_SCRIPT, path.join(pkgBinDir, "pkg.mjs"));
  fs.copyFileSync(path.join(REPO_ROOT, "devkit/pgp.mjs"), path.join(pkgBinDir, "pgp.mjs"));
  fs.copyFileSync(path.join(REPO_ROOT, "devkit/zip-relocate.mjs"), path.join(pkgBinDir, "zip-relocate.mjs"));
  fs.copyFileSync(path.join(REPO_ROOT, "android/assets/bin/lockcheck.mjs"), path.join(pkgBinDir, "lockcheck.mjs"));
  fs.copyFileSync(path.join(REPO_ROOT, "android/assets/bin/cli-i18n.mjs"), path.join(pkgBinDir, "cli-i18n.mjs"));

  const cleanEnv = { ...process.env, PREFIX: vPrefix, CCAPP_PREFIX: vPrefix, HOME: work, CCAPP_LANG: "zh", TEST_POSTINST_MARKER: postinstMarker };
  delete cleanEnv.CURL_CA_BUNDLE;
  delete cleanEnv.SSL_CERT_FILE;
  delete cleanEnv.MAGIC;
  const runPkg = (...args) => spawnSync(
    process.execPath,
    ["--import", preload, path.join(pkgBinDir, "pkg.mjs"), ...args],
    { env: cleanEnv, encoding: "utf8" },
  );

  // 1) help / list / verified 不再因 17 字节包名退出
  for (const sub of ["help", "list", "verified"]) {
    const r = runPkg(sub);
    assert.equal(r.status, 0, `pkg ${sub} 在 ha.chi.codnexture 下应成功:\n${r.stdout}\n${r.stderr}`);
    assert.doesNotMatch(r.stderr, /10 个字符|10 characters/);
  }

  // 2) install --unverified 完整走双轨迁移（短软链二进制 + 规范路径文本/软链）
  const ins = runPkg("install", "--unverified", "demo-crosspkg");
  assert.equal(ins.status, 0, `pkg install 应成功:\n${ins.stdout}\n${ins.stderr}`);

  assert.equal(fs.readlinkSync(path.join(work, "us")), "files/usr");
  assert.equal(fs.readlinkSync(path.join(work, "hom")), "files/home");

  const elfOut = fs.readFileSync(path.join(rUsr, "bin/native-elf"));
  assert.equal(elfOut.length, elfPayload.length);
  assert.deepEqual(elfOut.subarray(0, 4), Buffer.from([0x7f, 0x45, 0x4c, 0x46]));
  assert.ok(elfOut.includes(Buffer.from("/data/data/ha.chi.codnexture/us/lib")));
  assert.ok(elfOut.includes(Buffer.from("/data/data/ha.chi.codnexture/hom/.cfg")));
  assert.equal(elfOut.includes(Buffer.from("ha.chi.neo")), false);
  assert.equal(elfOut.includes(Buffer.from("com.termux")), false);

  const jarOut = readZipEntry(fs.readFileSync(path.join(rUsr, "lib/demo.jar")), "cfg.txt");
  assert.equal(jarOut.toString("utf8"), "prefix=/data/data/ha.chi.codnexture/us/share/demo\n");

  assert.equal(fs.readlinkSync(path.join(rUsr, "bin/native-link")), `${vPrefix}/bin/native-elf`);
  assert.equal(fs.readlinkSync(path.join(rUsr, "lib/libnative.so")), "libnative.so.1");
  assert.equal(fs.readFileSync(path.join(rUsr, "bin/run-tool"), "utf8"), `#!${vPrefix}/bin/sh\necho ${vPrefix} ${vHome}\n`);
  assert.equal(fs.readFileSync(path.join(rUsr, "lib/pkgconfig/demo.pc"), "utf8"), `prefix=${vPrefix}\nName: demo\n`);
  assert.equal(fs.readFileSync(path.join(rUsr, "lib/libdemo.la"), "utf8"), `libdir='${vPrefix}/lib'\n`);

  const wrapTxt = fs.readFileSync(path.join(rUsr, "bin/demo-phar"), "utf8");
  assert.ok(wrapTxt.startsWith("#!/system/bin/sh\n"), wrapTxt);
  assert.ok(wrapTxt.includes(`PHP="${vPrefix}/bin/php"`), wrapTxt);
  assert.ok(wrapTxt.includes(`PHAR="${vPrefix}/bin/demo-phar.phar"`), wrapTxt);
  assert.ok(wrapTxt.includes('[ -n "$CCAPP_BIONIC_PRELOAD" ] && export LD_PRELOAD="$CCAPP_BIONIC_PRELOAD"'), wrapTxt);
  assert.ok(wrapTxt.includes('export TERMUX_EXEC__PROC_SELF_EXE="$PHP"'), wrapTxt);
  assert.ok(fs.readFileSync(path.join(rUsr, "bin/demo-phar.phar")).equals(cliPhar));
  assert.ok(fs.readFileSync(path.join(rUsr, "share/php/lib.phar")).equals(libPhar));

  assert.equal(
    fs.readFileSync(postinstMarker, "utf8"),
    `${vPrefix}|${vPrefix}|${vPrefix}/etc/tls/cert.pem|${vPrefix}/etc/tls/cert.pem|${vPrefix}/share/misc/magic.mgc`,
  );
  assert.equal(fs.readFileSync(path.join(rUsr, "share/base-owned.txt"), "utf8"), "keep-me\n");

  const listTxt = fs.readFileSync(path.join(rInfo, "demo-crosspkg.list"), "utf8");
  assert.ok(listTxt.includes(`${vPrefix}/bin/native-elf\n`), listTxt);

  const ls = runPkg("list");
  assert.equal(ls.status, 0, ls.stderr);
  assert.match(ls.stdout, /demo-crosspkg\s+1\.2\.3/);

  // 3) uninstall 清理本包文件并保留 ha.chi.neo 底座 .list 认领的共享文件
  const rm = runPkg("uninstall", "demo-crosspkg");
  assert.equal(rm.status, 0, `pkg uninstall 应成功:\n${rm.stdout}\n${rm.stderr}`);
  assert.equal(fs.existsSync(path.join(rUsr, "bin/native-elf")), false);
  assert.equal(fs.existsSync(path.join(rUsr, "bin/run-tool")), false);
  assert.equal(fs.readFileSync(path.join(rUsr, "share/base-owned.txt"), "utf8"), "keep-me\n");
});

test("codex-instructions.mjs 未设 CCAPP_SHARED 时绝不回退 /sdcard/hachineo，默认落 /sdcard/codnexture 且保留 pkg install 指引", () => {
  const prevShared = process.env.CCAPP_SHARED;
  try {
    delete process.env.CCAPP_SHARED;
    const outDefault = buildCodexAndroidDeveloperInstructions({
      cwd: "/data/data/ha.chi.codnexture/files/home/workspace",
      workspace: "/data/data/ha.chi.codnexture/files/home/workspace",
      deviceSummary: "",
      envSummary: "",
    });
    assert.ok(outDefault.includes("/sdcard/codnexture"), outDefault);
    assert.equal(outDefault.includes("/sdcard/hachineo"), false, outDefault);
    assert.ok(outDefault.includes("pkg install"), outDefault);

    const outEmpty = buildCodexAndroidDeveloperInstructions({
      cwd: "/data/data/ha.chi.codnexture/files/home/workspace",
      workspace: "/data/data/ha.chi.codnexture/files/home/workspace",
      sharedDir: "",
      deviceSummary: "",
      envSummary: "",
    });
    assert.ok(outEmpty.includes("/sdcard/codnexture"), outEmpty);
    assert.equal(outEmpty.includes("/sdcard/hachineo"), false, outEmpty);

    process.env.CCAPP_SHARED = "/sdcard/codnexture-user";
    const outEnv = buildCodexAndroidDeveloperInstructions({
      cwd: "/data/data/ha.chi.codnexture/files/home/workspace",
      workspace: "/data/data/ha.chi.codnexture/files/home/workspace",
      deviceSummary: "",
      envSummary: "",
    });
    assert.ok(outEnv.includes("/sdcard/codnexture-user"), outEnv);
    assert.equal(outEnv.includes("/sdcard/hachineo"), false, outEnv);

    const outExplicit = buildCodexAndroidDeveloperInstructions({
      cwd: "/workspace",
      workspace: "/workspace",
      sharedDir: "/sdcard/explicit-dir",
      deviceSummary: "",
      envSummary: "",
    });
    assert.ok(outExplicit.includes("/sdcard/explicit-dir"), outExplicit);
  } finally {
    if (prevShared === undefined) delete process.env.CCAPP_SHARED;
    else process.env.CCAPP_SHARED = prevShared;
  }
});
