// native-images.mjs 独立图片能力 + imgfix/inlineimg 共享预算与策略分离回归测试
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { CFG, PATHS, PREFIX } from "../gw/config.mjs";
import {
  IMAGE_PEEK_MAX_BYTES,
  enrichImageBlocks,
  parseImageDimsFromBuf,
  peekImageDims,
} from "../gw/native-images.mjs";
import {
  buildNativeSessionPage,
  loadUiBlocksSandbox,
  parseImageDimsFromBuf as nativeParseImageDimsFromBuf,
  peekImageDims as nativePeekImageDims,
} from "../gw/native.mjs";
import { MAGICK_LIMITS, buildMagickBudget, fixUploadedImage } from "../gw/imgfix.mjs";
import { inlineImages } from "../gw/inlineimg.mjs";
import { prepareMediaRefs, resolveMediaEntries } from "../gw/inlinemedia.mjs";

fs.mkdirSync(PATHS.projects, { recursive: true });
const wsDir = fs.mkdtempSync(path.join(CFG.workspace, "native-images-ws-"));
const tmpDir = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "native-images-tmp-"));
const projDir = fs.mkdtempSync(path.join(PATHS.projects, "native-images-proj-"));

after(() => {
  fs.rmSync(wsDir, { recursive: true, force: true });
  fs.rmSync(tmpDir, { recursive: true, force: true });
  fs.rmSync(projDir, { recursive: true, force: true });
});

function mkPng(w, h) {
  const b = Buffer.alloc(32);
  Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]).copy(b, 0);
  b.writeUInt32BE(w, 16);
  b.writeUInt32BE(h, 20);
  return b;
}

function mkGif(w, h) {
  const b = Buffer.alloc(20);
  b.write("GIF89a", 0, "ascii");
  b.writeUInt16LE(w, 6);
  b.writeUInt16LE(h, 8);
  return b;
}

function mkBmp(w, h) {
  const b = Buffer.alloc(30);
  b.write("BM", 0, "ascii");
  b.writeInt32LE(w, 18);
  b.writeInt32LE(h, 22);
  return b;
}

function mkWebpVp8x(w, h) {
  const b = Buffer.alloc(30);
  b.write("RIFF", 0, "ascii");
  b.write("WEBP", 8, "ascii");
  b.write("VP8X", 12, "ascii");
  const wm1 = w - 1;
  const hm1 = h - 1;
  b[24] = wm1 & 0xff;
  b[25] = (wm1 >> 8) & 0xff;
  b[26] = (wm1 >> 16) & 0xff;
  b[27] = hm1 & 0xff;
  b[28] = (hm1 >> 8) & 0xff;
  b[29] = (hm1 >> 16) & 0xff;
  return b;
}

function mkJpeg(w, h, orient = 0) {
  const parts = [Buffer.from([0xff, 0xd8])];
  if (orient) {
    const tiff = Buffer.alloc(26);
    tiff.write("II", 0, "latin1");
    tiff.writeUInt16LE(0x002a, 2);
    tiff.writeUInt32LE(8, 4);
    tiff.writeUInt16LE(1, 8);
    tiff.writeUInt16LE(0x0112, 10);
    tiff.writeUInt16LE(3, 12);
    tiff.writeUInt32LE(1, 14);
    tiff.writeUInt16LE(orient, 18);
    const payload = Buffer.concat([Buffer.from("Exif\0\0", "latin1"), tiff]);
    const hdr = Buffer.alloc(4);
    hdr[0] = 0xff;
    hdr[1] = 0xe1;
    hdr.writeUInt16BE(payload.length + 2, 2);
    parts.push(hdr, payload);
  }
  const sof = Buffer.alloc(11);
  sof[0] = 0xff;
  sof[1] = 0xc0;
  sof.writeUInt16BE(9, 2);
  sof[4] = 8;
  sof.writeUInt16BE(h, 5);
  sof.writeUInt16BE(w, 7);
  parts.push(sof, Buffer.from([0xff, 0xd9]));
  return Buffer.concat(parts);
}

function mkFtyp(major, ...compat) {
  const size = 16 + compat.length * 4;
  const b = Buffer.alloc(size);
  b.writeUInt32BE(size, 0);
  b.write("ftyp", 4, "latin1");
  b.write(major, 8, "latin1");
  compat.forEach((c, idx) => b.write(c, 16 + idx * 4, "latin1"));
  return b;
}

const VALID_JPG = mkJpeg(64, 48);

test("native.mjs 兼容再导出与 native-images.mjs 同一实现，解析全格式尺寸与异常边界", () => {
  assert.equal(nativeParseImageDimsFromBuf, parseImageDimsFromBuf);
  assert.equal(nativePeekImageDims, peekImageDims);

  assert.deepEqual(parseImageDimsFromBuf(mkPng(1920, 1080)), { width: 1920, height: 1080 });
  assert.deepEqual(parseImageDimsFromBuf(mkGif(320, 240)), { width: 320, height: 240 });
  assert.deepEqual(parseImageDimsFromBuf(mkBmp(640, -480)), { width: 640, height: 480 });
  assert.deepEqual(parseImageDimsFromBuf(mkWebpVp8x(1440, 900)), { width: 1440, height: 900 });
  assert.deepEqual(parseImageDimsFromBuf(mkJpeg(800, 600, 1)), { width: 800, height: 600 });
  assert.deepEqual(parseImageDimsFromBuf(mkJpeg(800, 600, 6)), { width: 600, height: 800 });
  assert.equal(parseImageDimsFromBuf(Buffer.from("plain text file content")), null);
  assert.equal(parseImageDimsFromBuf(Buffer.alloc(8)), null);
  assert.equal(parseImageDimsFromBuf(null), null);
});

test("peekImageDims: 缺图与未知尺寸语义分离、且对超大稀疏图仅读 <= 64 KiB", async () => {
  const missingRes = await peekImageDims(path.join(wsDir, "does-not-exist.png"));
  assert.deepEqual(missingRes, { missing: true, width: 0, height: 0 });

  const privateFile = path.join(CFG.home, "private-secret.png");
  fs.writeFileSync(privateFile, mkPng(100, 100));
  const blockedRes = await peekImageDims(privateFile);
  assert.deepEqual(blockedRes, { missing: true, width: 0, height: 0 }, "应用私有目录路径应按缺图/不可访问处理");
  fs.rmSync(privateFile, { force: true });

  const unknownFile = path.join(wsDir, "unknown.png");
  fs.writeFileSync(unknownFile, Buffer.from("not an image header at all"));
  const unknownRes = await peekImageDims(unknownFile);
  assert.deepEqual(unknownRes, { missing: false, width: 0, height: 0 }, "存在但不可识别的文件必须返回 missing=false 且 0x0");

  const hugePng = path.join(wsDir, "huge-sparse.png");
  fs.writeFileSync(hugePng, mkPng(4096, 2160));
  fs.truncateSync(hugePng, 10 * 1024 * 1024);

  const readSizes = [];
  const origOpen = fs.promises.open;
  fs.promises.open = async (p, ...rest) => {
    const fh = await origOpen(p, ...rest);
    if (String(p) === fs.realpathSync(hugePng)) {
      const origRead = fh.read.bind(fh);
      fh.read = async (buf, offset, length, position) => {
        readSizes.push(length);
        return origRead(buf, offset, length, position);
      };
    }
    return fh;
  };
  try {
    const hugeRes = await peekImageDims(hugePng);
    assert.deepEqual(hugeRes, { missing: false, width: 4096, height: 2160 });
    assert.equal(readSizes.length, 1);
    assert.equal(readSizes[0], IMAGE_PEEK_MAX_BYTES, "超大文件单次头部读取必须封顶 64 KiB");
  } finally {
    fs.promises.open = origOpen;
  }
});

test("enrichImageBlocks: 同页同路径只探测一次，并保留非图与无路径块不变", async () => {
  const imgA = path.join(wsDir, "dedup-a.png");
  const imgUnknown = path.join(wsDir, "dedup-unknown.png");
  fs.writeFileSync(imgA, mkPng(640, 360));
  fs.writeFileSync(imgUnknown, Buffer.from("just-bytes-not-a-valid-img"));
  const realA = fs.realpathSync(imgA);
  const realUnknown = fs.realpathSync(imgUnknown);

  const opens = [];
  const origOpen = fs.promises.open;
  fs.promises.open = async (p, ...rest) => {
    opens.push(String(p));
    return origOpen(p, ...rest);
  };
  try {
    const blocks = [
      { type: "text", text: "hello" },
      { type: "image", path: imgA },
      { type: "image", path: imgA },
      { type: "image", path: imgUnknown },
      { type: "image", path: path.join(wsDir, "missing.png") },
      { type: "image", url: "https://example.com/a.png" },
    ];
    await enrichImageBlocks(blocks);
    assert.equal(opens.filter((p) => p === realA).length, 1, "同页同路径必须只 open 探测一次");
    assert.equal(opens.filter((p) => p === realUnknown).length, 1);
    assert.deepEqual({ m: blocks[1].missing, w: blocks[1].width, h: blocks[1].height }, { m: false, w: 640, h: 360 });
    assert.deepEqual({ m: blocks[2].missing, w: blocks[2].width, h: blocks[2].height }, { m: false, w: 640, h: 360 });
    assert.deepEqual({ m: blocks[3].missing, w: blocks[3].width, h: blocks[3].height }, { m: false, w: 0, h: 0 });
    assert.deepEqual({ m: blocks[4].missing, w: blocks[4].width, h: blocks[4].height }, { m: true, w: 0, h: 0 });
    assert.equal(blocks[5].missing, undefined, "无本地 path 的外链图块不应被改写");
  } finally {
    fs.promises.open = origOpen;
  }
});

test("沙箱能力隔离与切片后延迟取图：ui-blocks.js 无文件权限，被预算裁掉的历史图片不被打开", async () => {
  const probeSrc = `
    exports.parseMarkdownBlocks = () => [];
    exports.itemsToBlocks = () => ({ blocks: [] });
    exports.checkCaps = () => ({
      hasFs: typeof fs !== "undefined",
      hasPeek: typeof peekImageDims !== "undefined",
      hasEnrich: typeof enrichImageBlocks !== "undefined",
      hasProcess: typeof process !== "undefined",
      hasRequire: typeof require !== "undefined",
    });
  `;
  const mod = loadUiBlocksSandbox(probeSrc, { hl: null });
  assert.deepEqual({ ...mod.checkCaps() }, {
    hasFs: false,
    hasPeek: false,
    hasEnrich: false,
    hasProcess: false,
    hasRequire: false,
  });

  const oldImg = path.join(wsDir, "cropped-old.png");
  const newImg = path.join(wsDir, "visible-new.png");
  fs.writeFileSync(oldImg, mkPng(500, 300));
  fs.writeFileSync(newImg, mkPng(800, 450));
  const realOld = fs.realpathSync(oldImg);
  const realNew = fs.realpathSync(newImg);

  const sessFile = path.join(projDir, "lazy-image-slice.jsonl");
  const bigParas = Array.from({ length: 45 }, (_, i) => `段落 ${i}：测试切片把前图裁出本页`).join("\n\n");
  const lines = [
    JSON.stringify({ type: "user", uuid: "u1", cwd: CFG.workspace, message: { role: "user", content: "看旧图" } }),
    JSON.stringify({ type: "assistant", uuid: "a1", message: { role: "assistant", content: [{ type: "text", text: `旧图：\n\n${oldImg}\n\n${bigParas}\n\n新图：\n\n${newImg}` }] } }),
  ];
  fs.writeFileSync(sessFile, lines.join("\n") + "\n");

  const openedImages = [];
  const origOpen = fs.promises.open;
  fs.promises.open = async (p, ...rest) => {
    const s = String(p);
    if (s === realOld || s === realNew) openedImages.push(s);
    return origOpen(p, ...rest);
  };
  try {
    const page = await buildNativeSessionPage(sessFile, {
      id: "lazy-image-slice",
      title: "延迟取图测试",
      cwd: CFG.workspace,
      blockBudget: 20,
    });
    assert.equal(page.hasMore, true);
    assert.equal(openedImages.includes(realOld), false, "被预算裁出窗口的历史图片不应提前打开探测");
    assert.equal(openedImages.filter((x) => x === realNew).length, 1, "窗口内可见图片应被探测一次");
    const visBlock = page.blocks.find((b) => b.type === "image" && b.path === newImg);
    assert.ok(visBlock);
    assert.equal(visBlock.missing, false);
    assert.equal(visBlock.width, 800);
    assert.equal(visBlock.height, 450);
  } finally {
    fs.promises.open = origOpen;
  }
});

test("imgfix 与 inlineimg 共享预算构造（buildMagickBudget），但 85/90 质量、缩放与取消策略严格分开", async () => {
  // 1) 纯预算构造校验：白名单环境变量、W^X 仅取 process.env、隔离 HOME/TMPDIR、防调用方篡改 MAGICK_LIMITS
  const prevWx = process.env.CCAPP_LD;
  process.env.CCAPP_LD = "/vendor/lib/ld-test.so";
  try {
    const b1 = buildMagickBudget({
      PATH: "/custom/bin",
      LANG: "C.UTF-8",
      CCAPP_LD: "/untrusted/override",
      CCAPP_PRIV_SESS: "secret-sess",
      ANTHROPIC_API_KEY: "sk-secret",
    }, "/tmp/work-isolated");
    assert.equal(b1.env.HOME, "/tmp/work-isolated");
    assert.equal(b1.env.TMPDIR, "/tmp/work-isolated");
    assert.equal(b1.env.PATH, "/custom/bin");
    assert.equal(b1.env.LANG, "C.UTF-8");
    assert.equal(b1.env.CCAPP_LD, "/vendor/lib/ld-test.so", "W^X 变量必须只从网关 process.env 继承");
    assert.equal(b1.env.CCAPP_PRIV_SESS, undefined);
    assert.equal(b1.env.ANTHROPIC_API_KEY, undefined);
    assert.deepEqual(b1.limits, [...MAGICK_LIMITS]);
    b1.limits.push("tamper");
    assert.equal(MAGICK_LIMITS.includes("tamper"), false, "共享限额数组不可被调用方污染");
  } finally {
    if (prevWx === undefined) delete process.env.CCAPP_LD;
    else process.env.CCAPP_LD = prevWx;
  }

  // 2) mock magick 实测对比 inlineimg(85 + resize + AbortSignal) vs imgfix(90 + 无 resize + 超 64MB 跳过)
  const mockBin = fs.mkdtempSync(path.join(tmpDir, "mock-magick-sep-"));
  const inlineLog = path.join(tmpDir, "inline-magick-args.json");
  const imgfixLog = path.join(tmpDir, "imgfix-magick-args.json");
  const mkMock = (logPath) => `#!${process.execPath}
const fs = require("node:fs");
const args = process.argv.slice(2);
fs.writeFileSync(${JSON.stringify(logPath)}, JSON.stringify({ argv: args, env: process.env }));
const out = args[args.length - 1].replace(/^jpg:/, "");
fs.writeFileSync(out, Buffer.from(${JSON.stringify(VALID_JPG.toString("base64"))}, "base64"));
`;

  const heicInline = path.join(wsDir, "sep-inline.heic");
  fs.writeFileSync(heicInline, mkFtyp("heic", "mif1", "heic"));
  fs.writeFileSync(path.join(mockBin, "magick"), mkMock(inlineLog), { mode: 0o755 });

  const inlineRes = await inlineImages(`@${heicInline}`, { id: "custom-1", inlineImages: true }, {
    tmpDir,
    env: { PATH: mockBin, CCAPP_PRIV_SESS: "must-not-leak" },
  });
  assert.equal(inlineRes.length, 1);
  const inlineDump = JSON.parse(fs.readFileSync(inlineLog, "utf8"));
  assert.deepEqual(inlineDump.argv.slice(0, MAGICK_LIMITS.length), [...MAGICK_LIMITS]);
  assert.ok(inlineDump.argv.includes("-resize") && inlineDump.argv.includes("1568x1568>"), "inlineimg 必须保留 1568x1568> 缩放");
  const qInlineIdx = inlineDump.argv.indexOf("-quality");
  assert.equal(inlineDump.argv[qInlineIdx + 1], "85", "inlineimg 质量必须保持 85");
  assert.equal(inlineDump.env.CCAPP_PRIV_SESS, undefined);

  // inlineimg 支持 AbortSignal 预取消（不启动 magick）
  const ac = new AbortController();
  ac.abort();
  const abortedRes = await inlineImages(`@${heicInline}`, { id: "custom-1", inlineImages: true }, {
    tmpDir,
    env: { PATH: mockBin },
    signal: ac.signal,
  });
  assert.deepEqual(abortedRes, []);

  // imgfix：在测试隔离 PREFIX/bin 下放临时 mock magick（toolEnv PATH 优先），结束后还原
  assert.ok(PREFIX, "测试环境必须具备隔离 PREFIX");
  const prefixMagick = path.join(PREFIX, "bin", "magick");
  const hadPrefixMagick = fs.existsSync(prefixMagick);
  const savedMagick = hadPrefixMagick ? fs.readFileSync(prefixMagick) : null;
  const heicUpload = path.join(tmpDir, "sep-upload.png");
  fs.writeFileSync(heicUpload, mkFtyp("heic", "mif1", "heic"));
  try {
    fs.writeFileSync(prefixMagick, mkMock(imgfixLog), { mode: 0o755 });
    const fixedExt = await fixUploadedImage(heicUpload, ".png");
    assert.equal(fixedExt, ".jpg");
    const fixDump = JSON.parse(fs.readFileSync(imgfixLog, "utf8"));
    assert.deepEqual(fixDump.argv.slice(0, MAGICK_LIMITS.length), [...MAGICK_LIMITS]);
    assert.equal(fixDump.argv.includes("-resize"), false, "imgfix 不得混入 inlineimg 的 -resize");
    const qFixIdx = fixDump.argv.indexOf("-quality");
    assert.equal(fixDump.argv[qFixIdx + 1], "90", "imgfix 质量必须保持 90");
    assert.equal(fixDump.env.CCAPP_PRIV_SESS, undefined);

    // imgfix 超 64 MB 跳过转码仅修后缀（不调 magick）
    fs.rmSync(imgfixLog, { force: true });
    const hugeHeic = path.join(tmpDir, "sep-huge.png");
    fs.writeFileSync(hugeHeic, mkFtyp("heic", "mif1", "heic"));
    fs.truncateSync(hugeHeic, 65 * 1024 * 1024);
    assert.equal(await fixUploadedImage(hugeHeic, ".png"), ".heic");
    assert.equal(fs.existsSync(imgfixLog), false, "超 64 MB 上传 HEIC 不应触发 magick");
  } finally {
    if (hadPrefixMagick) fs.writeFileSync(prefixMagick, savedMagick, { mode: 0o755 });
    else fs.rmSync(prefixMagick, { force: true });
  }
});

test("inlinemedia 延迟读取与总字节预算边界回归", async () => {
  const wav1 = path.join(wsDir, "lazy-1.wav");
  const wav2 = path.join(wsDir, "lazy-2.wav");
  const wavBytes = Buffer.concat([Buffer.from("RIFF\x24\x00\x00\x00WAVEfmt "), Buffer.alloc(184)]);
  fs.writeFileSync(wav1, wavBytes);
  fs.writeFileSync(wav2, wavBytes);

  const refs = prepareMediaRefs(`@${wav1} @${wav2}`);
  assert.equal(refs.length, 2);
  assert.ok(refs.every((r) => r.lazy && !r.data));

  let opens = 0;
  const origOpen = fs.promises.open;
  fs.promises.open = async (...args) => { opens++; return origOpen(...args); };
  try {
    const skipped = await resolveMediaEntries(refs, { audio: false, embeddedContext: false });
    assert.deepEqual(skipped, []);
    assert.equal(opens, 0, "不支持能力时不得打开媒体文件");

    const capped = await resolveMediaEntries(refs, { audio: true, embeddedContext: false }, { maxTotalBytes: wavBytes.length + 10 });
    assert.equal(capped.length, 1, "超出 maxTotalBytes 预算的第二个媒体文件应跳过");
    assert.equal(capped[0].mimeType, "audio/wav");
  } finally {
    fs.promises.open = origOpen;
  }
});
