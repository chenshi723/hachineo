// 上传图片按内容认格式（gw/imgfix.mjs，群友 11-08：抖音存的图名叫 .png，内容是 HEIF）
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { Readable } from "node:stream";
import { CFG, PATHS } from "../gw/config.mjs";
import { routeFiles, UPLOAD_DIR } from "../gw/files.mjs";
import { fixUploadedImage, sniffImage } from "../gw/imgfix.mjs";
import { imageRefs, inlineImages } from "../gw/inlineimg.mjs";
import { mimeOf, fileKind } from "../gw/http.mjs";
import { hasImageAtRef, transcriptItems } from "../gw/transcript.mjs";
import { locateUserTurn } from "../gw/sessionops.mjs";
import { parseImageDimsFromBuf } from "../gw/native.mjs";

function call(buf, name) {
  const res = { code: 0, body: null, writeHead(c) { res.code = c; }, setHeader() {}, end(b) { res.body = b ? JSON.parse(String(b)) : null; } };
  const req = Readable.from([buf]); req.method = "POST"; req.headers = {};
  const u = new URL("http://x/api/upload?name=" + encodeURIComponent(name));
  return routeFiles(req, res, u, u.pathname).then(() => res);
}

const dir = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "imgfix-"));
const wsDir = fs.mkdtempSync(path.join(CFG.workspace, "imgfix-ws-"));
after(() => {
  fs.rmSync(dir, { recursive: true, force: true });
  fs.rmSync(wsDir, { recursive: true, force: true });
});

const make = (fmt, size = "16x12", extraArgs = []) => {
  const f = path.join(dir, `x-${Date.now()}-${Math.random().toString(16).slice(2)}.${fmt}`);
  try {
    execFileSync("magick", ["-size", size, "xc:red", ...extraArgs, f], { stdio: "ignore" });
    return fs.readFileSync(f);
  } catch { return null; }
};

const mkFtyp = (major, ...compat) => {
  const size = 16 + compat.length * 4;
  const b = Buffer.alloc(size);
  b.writeUInt32BE(size, 0);
  b.write("ftyp", 4, "latin1");
  b.write(major, 8, "latin1");
  compat.forEach((c, idx) => b.write(c, 16 + idx * 4, "latin1"));
  return b;
};

const mkBox = (type, payload) => {
  const b = Buffer.alloc(8 + payload.length);
  b.writeUInt32BE(b.length, 0);
  b.write(type, 4, "latin1");
  payload.copy(b, 8);
  return b;
};

const mkFullBox = (type, ver, flags, payload) => {
  const hdr = Buffer.alloc(4);
  hdr[0] = ver;
  hdr[1] = (flags >> 16) & 0xff;
  hdr[2] = (flags >> 8) & 0xff;
  hdr[3] = flags & 0xff;
  return mkBox(type, Buffer.concat([hdr, payload]));
};

test("内容是 WebP / JPEG、名字叫 .png → 扩展名改成真实的；对得上的不动；不是图片的不管；残留 .imgfix-* 清理", async (t) => {
  const webp = make("webp"), png = make("png");
  if (!webp || !png) return t.skip("本机没有 magick 造样图");
  // 在首轮 upload 前放入超过 1 小时前的残留 .imgfix-* 目录，验证 uploadCleanParts 同步递归清理
  fs.mkdirSync(UPLOAD_DIR, { recursive: true });
  const staleDir = path.join(UPLOAD_DIR, ".imgfix-stale-test");
  fs.mkdirSync(staleDir, { recursive: true });
  fs.writeFileSync(path.join(staleDir, "leftover.tmp"), "x");
  const oldSec = (Date.now() - 2 * 3600e3) / 1000;
  fs.utimesSync(staleDir, oldSec, oldSec);

  const a = await call(webp, "comment_1.png");
  assert.equal(a.code, 200); assert.match(a.body.name, /comment_1\.webp$/);
  assert.equal(fs.existsSync(staleDir), false, "超过 1 小时的残留 .imgfix-* 临时目录必须被清理");
  const b = await call(png, "ok.png");
  assert.match(b.body.name, /ok\.png$/);
  const c = await call(Buffer.from("hello"), "notes.png");
  assert.match(c.body.name, /notes\.png$/, "认不出的不改");
  const d = await call(webp, "a.txt");
  assert.match(d.body.name, /a\.txt$/, "不是图片扩展名的不管");
  for (const r of [a, b, c, d]) fs.rmSync(r.body.path, { force: true });
});

test("内容是 HEIF / AVIF、名字叫 .png 或伪装 douyin.jpg → 转成 JPEG 且返回 size 与落盘一致；超 64MB 跳过转码仅改后缀", async (t) => {
  const heic = make("heic"), avif = make("avif");
  if (!heic || sniffImage(heic)?.kind !== "heif") return t.skip("本机 magick 不支持生成 HEIC");
  for (const [fmt, src] of [["heic", heic], ["avif", avif]]) {
    if (!src || sniffImage(src)?.kind === "web") { t.diagnostic(`本机造不出 ${fmt}`); continue; }
    const r = await call(src, "douyin.png");
    assert.equal(r.code, 200);
    t.diagnostic(`${fmt} → ${r.body.name}`);
    if (/\.jpg$/.test(r.body.name)) assert.equal(sniffImage(fs.readFileSync(r.body.path))?.ext, ".jpg");
    else assert.match(r.body.name, new RegExp(`\\.${fmt}$`));
    assert.equal(r.body.size, fs.statSync(r.body.path).size, "上传返回的 size 必须与落盘文件一致");
    assert.ok(!fs.readdirSync(path.dirname(r.body.path)).some((n) => n.startsWith(".imgfix-")), "一次性目录要收掉");
    fs.rmSync(r.body.path, { force: true });
  }

  // 关键回归：伪装 .jpg 的 HEIC 原地转码后，fext === ext === ".jpg"，仍必须无条件刷新 size！
  const rJpg = await call(heic, "douyin.jpg");
  assert.equal(rJpg.code, 200);
  assert.match(rJpg.body.name, /douyin\.jpg$/);
  const diskSize = fs.statSync(rJpg.body.path).size;
  assert.equal(sniffImage(fs.readFileSync(rJpg.body.path))?.ext, ".jpg", "伪装 .jpg 的 HEIC 应原地转成真实 JPEG");
  assert.equal(rJpg.body.size, diskSize, "伪装 douyin.jpg 原地转码后返回的 size 必须等于转码后真实字节数");
  fs.rmSync(rJpg.body.path, { force: true });

  // .hif 与 .jfif 也纳入 IMG_EXT
  const rHif = await call(heic, "canon.hif");
  assert.equal(rHif.code, 200);
  assert.match(rHif.body.name, /canon\.jpg$/);
  assert.equal(rHif.body.size, fs.statSync(rHif.body.path).size);
  fs.rmSync(rHif.body.path, { force: true });

  // 超过 64 MB 的 HEIC 跳过 toJpeg 仅修正扩展名，防止 OOM
  const hugeHeic = path.join(dir, "huge.png");
  fs.writeFileSync(hugeHeic, heic);
  fs.truncateSync(hugeHeic, 65 * 1024 * 1024);
  const fixedExt = await fixUploadedImage(hugeHeic, ".png");
  assert.equal(fixedExt, ".heic", "超过 64 MB 应跳过转码并把扩展名修正为 .heic");
  assert.equal(fs.statSync(hugeHeic).size, 65 * 1024 * 1024, "超限文件原内容不应被改写");
});

test("sniffImage: mif1+avif / msf1+avis、boxSize 边界 (0/1/8)、视频 isom+mp41+mif1 与 hevc 拒绝、http .hif/.jfif 映射", () => {
  // 1) 正常 HEIC / MIAF / AVIF 嗅探与 mif1/msf1 不提前短路
  assert.deepEqual(sniffImage(mkFtyp("heic", "mif1", "heic")), { ext: ".heic", kind: "heif" });
  assert.deepEqual(sniffImage(mkFtyp("miaf", "mif1", "heic")), { ext: ".heic", kind: "heif" });
  assert.deepEqual(sniffImage(mkFtyp("iso8", "mif1", "avif")), { ext: ".avif", kind: "avif" });
  assert.deepEqual(sniffImage(mkFtyp("mif1", "avif", "miaf")), { ext: ".avif", kind: "avif" }, "mif1+avif 不得提前短路成 .heic");
  assert.deepEqual(sniffImage(mkFtyp("msf1", "avis", "miaf")), { ext: ".avif", kind: "avif" }, "msf1+avis 应识别为 .avif");
  assert.deepEqual(sniffImage(mkFtyp("mif1", "qt  ", "heic")), { ext: ".heic", kind: "heif" }, "含明确 heic 品牌的 mif1 静态图应识别");

  // 2) boxSize 边界：0、8（<16）、1（64 位 largesize）
  const box0 = Buffer.alloc(24);
  box0.writeUInt32BE(0, 0); box0.write("ftyp", 4, "latin1"); box0.write("heic", 8, "latin1");
  assert.equal(sniffImage(box0), null, "boxSize === 0 必须拒绝");

  const box8 = Buffer.alloc(24);
  box8.writeUInt32BE(8, 0); box8.write("ftyp", 4, "latin1"); box8.write("heic", 8, "latin1");
  assert.equal(sniffImage(box8), null, "2 <= boxSize < 16 必须拒绝");

  const box1Short = Buffer.alloc(20);
  box1Short.writeUInt32BE(1, 0); box1Short.write("ftyp", 4, "latin1");
  assert.equal(sniffImage(box1Short), null, "boxSize === 1 但长度 < 24 必须拒绝");

  const box1Valid = Buffer.alloc(32);
  box1Valid.writeUInt32BE(1, 0);
  box1Valid.write("ftyp", 4, "latin1");
  box1Valid.writeBigUInt64BE(32n, 8);
  box1Valid.write("mif1", 16, "latin1");
  box1Valid.write("avif", 24, "latin1");
  box1Valid.write("miaf", 28, "latin1");
  assert.deepEqual(sniffImage(box1Valid), { ext: ".avif", kind: "avif" }, "boxSize === 1 64 位 largesize 应正确读取 major 与 compat");

  const box1BadLarge = Buffer.alloc(32);
  box1BadLarge.writeUInt32BE(1, 0); box1BadLarge.write("ftyp", 4, "latin1"); box1BadLarge.writeBigUInt64BE(16n, 8);
  box1BadLarge.write("heic", 16, "latin1");
  assert.equal(sniffImage(box1BadLarge), null, "largesize < 24 必须拒绝");

  // 3) 视频主品牌与兼容品牌拒绝（含 isom+mp41+mif1、移除无条件 hevc/hevx）
  assert.equal(sniffImage(mkFtyp("mp42", "isom", "hevc")), null, "mp42 视频不误判为静态图");
  assert.equal(sniffImage(mkFtyp("isom", "mp41", "mif1")), null, "isom+mp41+mif1 视频必须拒绝");
  for (const vm of ["isom", "iso2", "iso5", "iso6", "dash", "avc1", "3gp7", "3g2b", "m4b ", "mp4v"]) {
    assert.equal(sniffImage(mkFtyp(vm, "mif1", "heic")), null, `视频主品牌 ${JSON.stringify(vm)} 必须拒绝`);
  }
  assert.equal(sniffImage(mkFtyp("mif1", "mp41", "hevc")), null, "mif1 含视频兼容品牌 mp41 且无明确静态图品牌必须拒绝");
  assert.equal(sniffImage(mkFtyp("msf1", "mp42", "hevc")), null, "msf1 含 mp42 且无明确静态图品牌必须拒绝");
  assert.equal(sniffImage(mkFtyp("hevc", "isom")), null, "hevc 不再无条件视为静态图");
  assert.equal(sniffImage(mkFtyp("hevx", "iso8")), null, "hevx 不再无条件视为静态图");

  // 4) http.mjs MIME 与 fileKind 映射补齐 .heic / .heif / .hif / .jfif
  assert.equal(mimeOf("a.heic"), "image/heic");
  assert.equal(mimeOf("a.heif"), "image/heif");
  assert.equal(mimeOf("a.hif"), "image/heif");
  assert.equal(mimeOf("a.jfif"), "image/jpeg");
  assert.equal(fileKind("a.heic", false), "image");
  assert.equal(fileKind("a.heif", false), "image");
  assert.equal(fileKind("a.hif", false), "image");
  assert.equal(fileKind("a.jfif", false), "image");
});

test("inlineimg 真实调用：白名单剥离 CCAPP_PRIV_SESS/CCAPP_GW_* 并注入 magick 资源限额", async () => {
  const mockBinDir = fs.mkdtempSync(path.join(dir, "mock-bin-"));
  const dumpFile = path.join(dir, "magick-env-dump.json");
  const fakeJpg = Buffer.concat([Buffer.from([0xff, 0xd8, 0xff, 0xe0]), Buffer.alloc(32)]);
  const mockMagick = path.join(mockBinDir, "magick");
  fs.writeFileSync(mockMagick, `#!${process.execPath}
const fs = require("node:fs");
const args = process.argv.slice(2);
const outArg = args[args.length - 1].replace(/^jpg:/, "");
fs.writeFileSync(${JSON.stringify(dumpFile)}, JSON.stringify({ env: process.env, argv: args }));
fs.writeFileSync(outArg, Buffer.from(${JSON.stringify(fakeJpg.toString("base64"))}, "base64"));
`, { mode: 0o755 });

  const heicFile = path.join(wsDir, "sample.heic");
  fs.writeFileSync(heicFile, mkFtyp("heic", "mif1", "heic"));
  assert.deepEqual(imageRefs(`@${heicFile}`), [fs.realpathSync(heicFile)]);

  const blocks = await inlineImages(`看图 @${heicFile}`, { id: "custom-1", inlineImages: true }, {
    tmpDir: dir,
    env: {
      PATH: mockBinDir,
      LANG: "C.UTF-8",
      CCAPP_PRIV_SESS: "priv-secret-token-must-strip",
      CCAPP_GW_PORT: "18080",
      CCAPP_GW_PID: "9999",
      CCAPP_RUN_ID: "run-leak-test",
      GEMINI_API_KEY: "AIza-secret-must-strip",
      CUSTOM_TOKEN: "tok-must-strip",
    },
  });
  assert.equal(blocks.length, 1);
  assert.equal(blocks[0].source.media_type, "image/jpeg");

  const dump = JSON.parse(fs.readFileSync(dumpFile, "utf8"));
  assert.equal(dump.env.CCAPP_PRIV_SESS, undefined, "CCAPP_PRIV_SESS 绝不能泄露给 magick");
  assert.equal(dump.env.CCAPP_GW_PORT, undefined, "CCAPP_GW_PORT 绝不能泄露给 magick");
  assert.equal(dump.env.CCAPP_GW_PID, undefined, "CCAPP_GW_PID 绝不能泄露给 magick");
  assert.equal(dump.env.CCAPP_RUN_ID, undefined, "CCAPP_RUN_ID 绝不能泄露给 magick");
  assert.equal(dump.env.GEMINI_API_KEY, undefined, "GEMINI_API_KEY 绝不能泄露给 magick");
  assert.equal(dump.env.CUSTOM_TOKEN, undefined, "非白名单变量绝不能泄露给 magick");
  assert.equal(dump.env.LANG, "C.UTF-8");
  assert.ok(dump.env.HOME && dump.env.HOME === dump.env.TMPDIR && path.basename(dump.env.HOME).startsWith(".inline-work-"));
  assert.ok(dump.argv.includes("-limit") && dump.argv.includes("256MiB") && dump.argv.includes("512MiB") && dump.argv.includes("32768") && dump.argv.includes("120MP"));
  assert.ok(dump.argv.some((a) => a.endsWith("/in[0]")), "应通过无特殊字符的 work/in[0] 喂给 magick");
});

test("ui-blocks.js: 括号、加号、空格、中文与大写后缀的本地图行与 Markdown 图行均渲染为 image 块", async () => {
  const { createRequire } = await import("node:module");
  const req = createRequire(import.meta.url);
  const uiBlocks = req("../gw/ui-blocks.js");

  const userRes = uiBlocks.itemsToBlocks([
    { role: "user", text: "看图\n@/ws/uploads/20261211083626-comment_1.heic\n@/ws/uploads/20261211083626-comment_2.heif" }
  ]);
  const imgs = userRes.blocks.filter((b) => b.type === "image");
  const grids = userRes.blocks.filter((b) => b.type === "user_image_grid");
  const totalImgs = imgs.length + grids.reduce((n, g) => n + (g.images?.length || 0), 0);
  assert.equal(totalImgs, 2, ".heic 与 .heif 应渲染为图片块而非文档胶囊");
  assert.equal(userRes.blocks.filter((b) => b.type === "note").length, 0);

  const cases = [
    ["/ws/uploads/20261211-photo(1).heic", "/ws/uploads/20261211-photo(1).heic"],
    ["/ws/uploads/20261211-photo(1).HEIC", "/ws/uploads/20261211-photo(1).HEIC"],
    ["/ws/uploads/my folder/中文+图 (2).AVIF", "/ws/uploads/my folder/中文+图 (2).AVIF"],
    ["![pic](/ws/uploads/20261211-photo(1).heic)", "/ws/uploads/20261211-photo(1).heic"],
    ["![pic](/ws/uploads/my photo (1)+v2.HEIC)", "/ws/uploads/my photo (1)+v2.HEIC"],
    ['![中文](/ws/uploads/中文(1).avif "标题")', "/ws/uploads/中文(1).avif"],
  ];
  for (const [md, expectPath] of cases) {
    const bl = uiBlocks.parseMarkdownBlocks(md, { msgId: "m1", role: "assistant" });
    assert.equal(bl.length, 1, `应解析为单个 image 块: ${md}`);
    assert.equal(bl[0].type, "image", `应为 image 块: ${md}`);
    assert.equal(bl[0].path, expectPath);
  }

  // 一行两张 Markdown 图不能误合成单张
  const twoOnOneLine = uiBlocks.parseMarkdownBlocks("![a](/ws/1.png) ![b](/ws/2.png)", { msgId: "m2", role: "assistant" });
  assert.notEqual(twoOnOneLine[0].type, "image", "同一行两张图不应被 MD_IMG_LINE_RE 吞并成一张");
});

test("transcript.mjs 不误判 .heic.bak；sessionops.mjs 复用线性 hasImageAtRef 无 ReDoS 且支持引号路径", () => {
  assert.equal(hasImageAtRef("@/ws/photo.heic"), true);
  assert.equal(hasImageAtRef("@/ws/photo.heic.bak"), false, ".heic.bak 不得误判为图片引用");
  assert.equal(hasImageAtRef("@/ws/photo.png.gz"), false);
  assert.equal(hasImageAtRef('@"/ws/my photo.heic"'), true);
  assert.equal(hasImageAtRef('@"/ws/my photo.heic.bak"'), false);

  const imgBlk = { type: "image", source: { type: "base64", media_type: "image/png", data: "AA==" } };
  const bakItems = transcriptItems({
    type: "user", uuid: "u-bak",
    message: { role: "user", content: [{ type: "text", text: "日志 @/ws/photo.heic.bak" }, imgBlk] },
  });
  assert.equal(bakItems[0].text, "日志 @/ws/photo.heic.bak\n[图片]", ".heic.bak 不是图片路径，应保留 [图片] 占位");

  const realItems = transcriptItems({
    type: "user", uuid: "u-heic",
    message: { role: "user", content: [{ type: "text", text: '看图 @"/ws/my photo.heic"' }, imgBlk] },
  });
  assert.equal(realItems[0].text, '看图 @"/ws/my photo.heic"', "真实引号 HEIC 路径不重复补 [图片]");

  // sessionops locateUserTurn：ReDoS 线性时间 + 引号路径识别
  const projDir = path.join(PATHS.projects, "a0610-sessionops-proj");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "11111111-2222-4333-8444-555555555555";
  const sfile = path.join(projDir, `${sid}.jsonl`);
  const redosText = "@/".repeat(40000) + "not_an_image";
  const quotedText = '请看这张图 @"/ws/my photo.heic"';
  const lines = [
    JSON.stringify({ type: "user", uuid: "u-redos", cwd: wsDir, message: { role: "user", content: [{ type: "text", text: redosText }, imgBlk] } }),
    JSON.stringify({ type: "user", uuid: "u-quoted", cwd: wsDir, message: { role: "user", content: [{ type: "text", text: quotedText }, imgBlk] } }),
  ];
  fs.writeFileSync(sfile, lines.join("\n") + "\n");
  try {
    const t0 = performance.now();
    const loc = locateUserTurn(sid, quotedText, 0);
    const dt = performance.now() - t0;
    assert.equal(loc.ok, true, "带引号 HEIC 路径的轮次应精确命中 locateUserTurn（不因多补 [图片] 失配）");
    assert.equal(loc.best, 1);
    assert.ok(dt < 300, `sessionops locateUserTurn 应线性完成无 ReDoS，实际耗时 ${dt.toFixed(1)}ms`);
  } finally {
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("native.mjs parseImageDimsFromBuf: ISO BMFF ispe+irot (HEIC/AVIF) 与 JPEG EXIF Orientation 5-8 宽高互换", () => {
  // 1) 合成 ISO BMFF：ftyp + meta(pitm + iprp(ipco(ispe 160x120 缩略图, ispe 1920x1080 主图, irot angle=1 90°), ipma))
  const ispeThumb = mkFullBox("ispe", 0, 0, (() => { const b = Buffer.alloc(8); b.writeUInt32BE(160, 0); b.writeUInt32BE(120, 4); return b; })());
  const ispeMain = mkFullBox("ispe", 0, 0, (() => { const b = Buffer.alloc(8); b.writeUInt32BE(1920, 0); b.writeUInt32BE(1080, 4); return b; })());
  const irot90 = mkBox("irot", Buffer.from([1]));
  const pitm = mkFullBox("pitm", 0, 0, Buffer.from([0x00, 0x02])); // primary itemId = 2
  // ipma: entryCount=2; item 1 -> [prop 1]; item 2 -> [prop 2, prop 3]
  const ipmaPayload = Buffer.from([
    0x00, 0x00, 0x00, 0x02,
    0x00, 0x01, 0x01, 0x01,
    0x00, 0x02, 0x02, 0x02, 0x03,
  ]);
  const ipma = mkFullBox("ipma", 0, 0, ipmaPayload);
  const ipco = mkBox("ipco", Buffer.concat([ispeThumb, ispeMain, irot90]));
  const iprp = mkBox("iprp", Buffer.concat([ipco, ipma]));
  const meta = mkFullBox("meta", 0, 0, Buffer.concat([pitm, iprp]));
  const synthRotated = Buffer.concat([mkFtyp("heic", "mif1", "heic"), meta]);
  assert.deepEqual(parseImageDimsFromBuf(synthRotated), { width: 1080, height: 1920 }, "应按主项 ispe + irot(90°) 互换宽高");

  // 无 ipma/pitm 的最小 AVIF（ispe 800x600，irot=2 180° 不互换）
  const ispeAvif = mkFullBox("ispe", 0, 0, (() => { const b = Buffer.alloc(8); b.writeUInt32BE(800, 0); b.writeUInt32BE(600, 4); return b; })());
  const irot180 = mkBox("irot", Buffer.from([2]));
  const synthAvif = Buffer.concat([
    mkFtyp("avif", "mif1", "avif"),
    mkFullBox("meta", 0, 0, mkBox("iprp", mkBox("ipco", Buffer.concat([ispeAvif, irot180])))),
  ]);
  assert.deepEqual(parseImageDimsFromBuf(synthAvif), { width: 800, height: 600 });

  // 2) 真实 magick 产出的 HEIC / 旋转 HEIC / AVIF
  const realHeic = make("heic", "320x180");
  if (realHeic) assert.deepEqual(parseImageDimsFromBuf(realHeic), { width: 320, height: 180 });
  const realRotHeic = make("heic", "320x180", ["-orient", "RightTop"]);
  if (realRotHeic) assert.deepEqual(parseImageDimsFromBuf(realRotHeic), { width: 180, height: 320 });
  const realAvif = make("avif", "640x400");
  if (realAvif) assert.deepEqual(parseImageDimsFromBuf(realAvif), { width: 640, height: 400 });

  // 3) JPEG EXIF Orientation 5-8 宽高互换（同时测小端 II 与大端 MM）
  const mkJpegWithOrient = (w, h, orient, littleEndian) => {
    const tiff = Buffer.alloc(26);
    tiff.write(littleEndian ? "II" : "MM", 0, "latin1");
    const w16 = (v, o) => (littleEndian ? tiff.writeUInt16LE(v, o) : tiff.writeUInt16BE(v, o));
    const w32 = (v, o) => (littleEndian ? tiff.writeUInt32LE(v, o) : tiff.writeUInt32BE(v, o));
    w16(42, 2); w32(8, 4);     // IFD0 at offset 8
    w16(1, 8);                 // 1 entry
    w16(0x0112, 10); w16(3, 12); w32(1, 14); w16(orient, 18); // Orientation tag
    const app1Body = Buffer.concat([Buffer.from("Exif\0\0", "latin1"), tiff]);
    const app1 = Buffer.alloc(4 + app1Body.length);
    app1[0] = 0xff; app1[1] = 0xe1; app1.writeUInt16BE(app1Body.length + 2, 2);
    app1Body.copy(app1, 4);
    const sof0 = Buffer.from([0xff, 0xc0, 0x00, 0x0b, 0x08, (h >> 8) & 0xff, h & 0xff, (w >> 8) & 0xff, w & 0xff, 0x01, 0x01, 0x11, 0x00]);
    return Buffer.concat([Buffer.from([0xff, 0xd8]), app1, sof0, Buffer.from([0xff, 0xd9])]);
  };
  assert.deepEqual(parseImageDimsFromBuf(mkJpegWithOrient(800, 600, 1, true)), { width: 800, height: 600 });
  assert.deepEqual(parseImageDimsFromBuf(mkJpegWithOrient(800, 600, 6, true)), { width: 600, height: 800 }, "EXIF II Orientation=6 应互换宽高");
  assert.deepEqual(parseImageDimsFromBuf(mkJpegWithOrient(800, 600, 8, false)), { width: 600, height: 800 }, "EXIF MM Orientation=8 应互换宽高");
  assert.deepEqual(parseImageDimsFromBuf(mkJpegWithOrient(800, 600, 5, false)), { width: 600, height: 800 }, "EXIF MM Orientation=5 应互换宽高");
  assert.deepEqual(parseImageDimsFromBuf(mkJpegWithOrient(800, 600, 7, true)), { width: 600, height: 800 }, "EXIF II Orientation=7 应互换宽高");
});
