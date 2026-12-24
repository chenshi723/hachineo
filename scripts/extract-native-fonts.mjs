#!/usr/bin/env node
/**
 * 将 gateway/web/fonts/ 下的内置 WOFF2（OTTO/CFF，无表变换）与 WOFF1（ccmono.woff）
 * 解码为 Android Typeface / CustomFallbackBuilder 可直接 mmap 加载的 .otf / .ttf。
 *
 * 用法：node scripts/extract-native-fonts.mjs [srcDir] [outDir]
 * 零外部依赖，仅用 Node 内置 zlib（brotliDecompressSync / inflateSync）。
 */
import fs from "node:fs";
import path from "node:path";
import zlib from "node:zlib";
import { fileURLToPath } from "node:url";

const KNOWN_WOFF2_TAGS = [
  "cmap", "head", "hhea", "hmtx", "maxp", "name", "OS/2", "post",
  "cvt ", "fpgm", "glyf", "loca", "prep", "CFF ", "VORG", "EBDT",
  "EBLC", "gasp", "hdmx", "kern", "LTSH", "PCLT", "VDMX", "vhea",
  "vmtx", "BASE", "GDEF", "GPOS", "GSUB", "EBSC", "JSTF", "MATH",
  "CBDT", "CBLC", "COLR", "CPAL", "SVG ", "sbix", "acnt", "avar",
  "bdat", "bloc", "bsln", "cvar", "fdsc", "feat", "fmtx", "fvar",
  "gvar", "hsty", "just", "lcar", "mort", "morx", "opbd", "prop",
  "trak", "Zapf", "Silf", "Glat", "Gloc", "Feat", "Sill",
];

function sfntChecksum(buf) {
  let sum = 0;
  const n = buf.length;
  for (let i = 0; i < n; i += 4) {
    const b0 = buf[i] || 0;
    const b1 = i + 1 < n ? buf[i + 1] : 0;
    const b2 = i + 2 < n ? buf[i + 2] : 0;
    const b3 = i + 3 < n ? buf[i + 3] : 0;
    const word = ((b0 << 24) >>> 0) + (b1 << 16) + (b2 << 8) + b3;
    sum = (sum + word) >>> 0;
  }
  return sum;
}

function buildSfnt(flavor, tables) {
  const sorted = [...tables].sort((a, b) => (a.tag < b.tag ? -1 : a.tag > b.tag ? 1 : 0));
  const numTables = sorted.length;
  let searchRange = 1, entrySelector = 0;
  while (searchRange * 2 <= numTables) { searchRange *= 2; entrySelector++; }
  searchRange *= 16;
  const rangeShift = numTables * 16 - searchRange;

  const headerSize = 12 + numTables * 16;
  let totalSize = headerSize;
  const offsets = [];
  for (const t of sorted) {
    offsets.push(totalSize);
    totalSize += (t.data.length + 3) & ~3;
  }

  const out = Buffer.alloc(totalSize);
  out.writeUInt32BE(flavor >>> 0, 0);
  out.writeUInt16BE(numTables, 4);
  out.writeUInt16BE(searchRange, 6);
  out.writeUInt16BE(entrySelector, 8);
  out.writeUInt16BE(rangeShift, 10);

  let headOffset = -1;
  for (let i = 0; i < numTables; i++) {
    const t = sorted[i];
    const off = offsets[i];
    const data = Buffer.from(t.data);
    if (t.tag === "head" && data.length >= 12) {
      data.writeUInt32BE(0, 8); // clear checkSumAdjustment before checksumming
      headOffset = off;
    }
    const csum = sfntChecksum(data);
    const rec = 12 + i * 16;
    out.write(t.tag, rec, 4, "latin1");
    out.writeUInt32BE(csum, rec + 4);
    out.writeUInt32BE(off, rec + 8);
    out.writeUInt32BE(data.length, rec + 12);
    data.copy(out, off);
  }

  if (headOffset >= 0) {
    const whole = sfntChecksum(out);
    const adj = (0xB1B0AFBA - whole) >>> 0;
    out.writeUInt32BE(adj, headOffset + 8);
  }
  return out;
}

export function decodeWoff1(buf) {
  if (buf.length < 44 || buf.toString("latin1", 0, 4) !== "wOFF") {
    throw new Error("Invalid WOFF1 header");
  }
  const flavor = buf.readUInt32BE(4);
  const numTables = buf.readUInt16BE(12);
  const tables = [];
  for (let i = 0; i < numTables; i++) {
    const rec = 44 + i * 20;
    const tag = buf.toString("latin1", rec, rec + 4);
    const offset = buf.readUInt32BE(rec + 4);
    const compLen = buf.readUInt32BE(rec + 8);
    const origLen = buf.readUInt32BE(rec + 12);
    const raw = buf.subarray(offset, offset + compLen);
    const data = compLen < origLen ? zlib.inflateSync(raw) : Buffer.from(raw);
    if (data.length !== origLen) {
      throw new Error(`WOFF1 table ${tag} length mismatch: ${data.length} != ${origLen}`);
    }
    tables.push({ tag, data });
  }
  return { flavor, buf: buildSfnt(flavor, tables) };
}

export function decodeWoff2(buf) {
  if (buf.length < 48 || buf.toString("latin1", 0, 4) !== "wOF2") {
    throw new Error("Invalid WOFF2 header");
  }
  const flavor = buf.readUInt32BE(4);
  const numTables = buf.readUInt16BE(12);
  const totalCompressedSize = buf.readUInt32BE(20);
  let p = 48;
  const readBase128 = () => {
    let v = 0;
    for (let i = 0; i < 5; i++) {
      if (p >= buf.length) throw new Error("Unexpected EOF in UIntBase128");
      const b = buf[p++];
      if (i === 0 && b === 0x80) throw new Error("Leading zero in UIntBase128");
      v = (v * 128) + (b & 0x7f);
      if (!(b & 0x80)) return v;
    }
    throw new Error("UIntBase128 overflow");
  };

  const entries = [];
  for (let i = 0; i < numTables; i++) {
    const flags = buf[p++];
    const tagIdx = flags & 0x3f;
    const xf = (flags >> 6) & 3;
    let tag;
    if (tagIdx === 63) {
      tag = buf.toString("latin1", p, p + 4);
      p += 4;
    } else {
      tag = KNOWN_WOFF2_TAGS[tagIdx];
      if (!tag) throw new Error(`Unknown WOFF2 table index ${tagIdx}`);
    }
    const origLen = readBase128();
    const isGlyfLoca = tagIdx === 10 || tagIdx === 11;
    const transformed = isGlyfLoca ? (xf === 0) : (xf !== 0);
    if (transformed) {
      throw new Error(`Unsupported WOFF2 transform xf=${xf} on table ${tag}`);
    }
    entries.push({ tag, origLen });
  }

  const stream = zlib.brotliDecompressSync(buf.subarray(p, p + totalCompressedSize));
  let off = 0;
  const tables = [];
  for (const e of entries) {
    if (off + e.origLen > stream.length) {
      throw new Error(`WOFF2 stream truncated at table ${e.tag}`);
    }
    tables.push({ tag: e.tag, data: stream.subarray(off, off + e.origLen) });
    off += e.origLen;
  }
  return { flavor, buf: buildSfnt(flavor, tables) };
}

export function extractNativeFonts(srcDir, outDir) {
  fs.mkdirSync(outDir, { recursive: true });
  const results = [];
  for (const name of fs.readdirSync(srcDir).sort()) {
    const full = path.join(srcDir, name);
    let dec;
    if (name.endsWith(".woff2")) {
      dec = decodeWoff2(fs.readFileSync(full));
    } else if (name.endsWith(".woff")) {
      dec = decodeWoff1(fs.readFileSync(full));
    } else {
      continue;
    }
    const ext = dec.flavor === 0x4f54544f ? ".otf" : ".ttf";
    const outName = name.replace(/\.woff2?$/, ext);
    const outPath = path.join(outDir, outName);
    fs.writeFileSync(outPath, dec.buf);
    results.push({ src: name, out: outName, bytes: dec.buf.length, ext });
  }
  return results;
}

if (process.argv[1] && fs.realpathSync(process.argv[1]) === fs.realpathSync(fileURLToPath(import.meta.url))) {
  const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
  const srcDir = process.argv[2] || path.join(root, "gateway/web/fonts");
  const outDir = process.argv[3] || path.join(root, "android/assets/native-fonts");
  const res = extractNativeFonts(srcDir, outDir);
  const totalMb = (res.reduce((s, r) => s + r.bytes, 0) / 1048576).toFixed(2);
  console.log(`✓ 解码内置原生字体 ${res.length} 个（${totalMb} MB）→ ${outDir}`);
}
