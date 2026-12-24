// ─────────────────────────────────────────────────────────────────────
//  native-images.mjs —— 原生会话图片尺寸窥探与块补全独立叶模块
//
//  单写边界：独占本地图片头格式尺寸解析（PNG / GIF / BMP / WebP /
//  ISO BMFF HEIC·AVIF / JPEG+EXIF Orientation）、有界头部读取（≤ 64 KiB）
//  与同页路径去重块补全（enrichImageBlocks）。
//  不导入宿主 native.mjs，不向 ui-blocks.js 沙箱暴露任何文件访问能力。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import { safeFilePath } from "./files.mjs";

export const IMAGE_PEEK_MAX_BYTES = 65536;

function readIsoBox(buf, off, limit) {
  if (off + 8 > limit) return null;
  const size32 = buf.readUInt32BE(off);
  const type = buf.toString("latin1", off + 4, off + 8);
  let hdr = 8;
  let end = limit;
  if (size32 === 1) {
    if (off + 16 > limit) return null;
    const big = buf.readBigUInt64BE(off + 8);
    if (big < 16n) return null;
    hdr = 16;
    const rem = BigInt(limit - off);
    end = big < rem ? off + Number(big) : limit;
  } else if (size32 === 0) {
    end = limit;
  } else if (size32 < 8) {
    return null;
  } else {
    end = off + size32 < limit ? off + size32 : limit;
  }
  const dataStart = off + hdr;
  if (dataStart > end) return null;
  return { type, dataStart, end, next: end };
}

function parseIsoBmffDims(buf) {
  if (!buf || buf.length < 16 || buf.toString("latin1", 4, 8) !== "ftyp") return null;
  const limit = buf.length;
  let off = 0, topGuard = 0;
  let metaBox = null;
  while (off + 8 <= limit && topGuard++ < 256) {
    const box = readIsoBox(buf, off, limit);
    if (!box || box.next <= off) break;
    if (box.type === "meta") { metaBox = box; break; }
    off = box.next;
  }
  if (!metaBox) return null;
  // meta 是 FullBox（4 字节 version + flags）
  let mOff = metaBox.dataStart + 4;
  if (mOff + 8 > metaBox.end) return null;
  let primaryItemId = null;
  let iprpBox = null;
  let mGuard = 0;
  while (mOff + 8 <= metaBox.end && mGuard++ < 256) {
    const child = readIsoBox(buf, mOff, metaBox.end);
    if (!child || child.next <= mOff) break;
    if (child.type === "pitm" && child.dataStart + 6 <= child.end) {
      const ver = buf[child.dataStart];
      if (ver === 0 && child.dataStart + 6 <= child.end) primaryItemId = buf.readUInt16BE(child.dataStart + 4);
      else if (ver >= 1 && child.dataStart + 8 <= child.end) primaryItemId = buf.readUInt32BE(child.dataStart + 4);
    } else if (child.type === "iprp") {
      iprpBox = child;
    }
    mOff = child.next;
  }
  if (!iprpBox) return null;
  const ipcoProps = [null]; // ISO/IEC 23008-12 1-based property indices
  const ipmaMap = new Map();
  let rOff = iprpBox.dataStart, rGuard = 0;
  while (rOff + 8 <= iprpBox.end && rGuard++ < 64) {
    const box = readIsoBox(buf, rOff, iprpBox.end);
    if (!box || box.next <= rOff) break;
    if (box.type === "ipco") {
      let pOff = box.dataStart, pGuard = 0;
      while (pOff + 8 <= box.end && pGuard++ < 512) {
        const prop = readIsoBox(buf, pOff, box.end);
        if (!prop || prop.next <= pOff) break;
        if (prop.type === "ispe" && prop.dataStart + 12 <= prop.end) {
          const w = buf.readUInt32BE(prop.dataStart + 4);
          const h = buf.readUInt32BE(prop.dataStart + 8);
          ipcoProps.push(w > 0 && h > 0 ? { type: "ispe", width: w, height: h } : null);
        } else if (prop.type === "irot" && prop.dataStart + 1 <= prop.end) {
          const angle = buf[prop.dataStart] & 0x03;
          ipcoProps.push({ type: "irot", swap: angle === 1 || angle === 3 });
        } else {
          ipcoProps.push(null);
        }
        pOff = prop.next;
      }
    } else if (box.type === "ipma" && box.dataStart + 8 <= box.end) {
      const ver = buf[box.dataStart];
      const flags = (buf[box.dataStart + 1] << 16) | (buf[box.dataStart + 2] << 8) | buf[box.dataStart + 3];
      const entryCount = Math.min(buf.readUInt32BE(box.dataStart + 4), 1024);
      const idBytes = ver < 1 ? 2 : 4;
      const idxBytes = (flags & 1) ? 2 : 1;
      let pos = box.dataStart + 8;
      for (let e = 0; e < entryCount; e++) {
        if (pos + idBytes + 1 > box.end) break;
        const itemId = idBytes === 2 ? buf.readUInt16BE(pos) : buf.readUInt32BE(pos);
        pos += idBytes;
        const assocCount = buf[pos++];
        if (pos + assocCount * idxBytes > box.end) break;
        let list = ipmaMap.get(itemId);
        if (!list) { list = []; ipmaMap.set(itemId, list); }
        for (let a = 0; a < assocCount; a++) {
          const raw = idxBytes === 2 ? buf.readUInt16BE(pos) : buf[pos];
          pos += idxBytes;
          list.push(idxBytes === 2 ? (raw & 0x7fff) : (raw & 0x7f));
        }
      }
    }
    rOff = box.next;
  }
  let chosen = null;
  let swap = false;
  const primaryIndices = primaryItemId != null ? ipmaMap.get(primaryItemId) : null;
  if (primaryIndices && primaryIndices.length) {
    for (const idx of primaryIndices) {
      const p = ipcoProps[idx];
      if (!p) continue;
      if (p.type === "ispe") chosen = p;
      else if (p.type === "irot" && p.swap) swap = true;
    }
  }
  if (!chosen) {
    let bestArea = 0;
    for (let i = 1; i < ipcoProps.length; i++) {
      const p = ipcoProps[i];
      if (!p) continue;
      if (p.type === "ispe") {
        const area = p.width * p.height;
        if (area > bestArea) { bestArea = area; chosen = p; }
      } else if (p.type === "irot" && p.swap) {
        swap = true;
      }
    }
  }
  if (!chosen) return null;
  return swap ? { width: chosen.height, height: chosen.width } : { width: chosen.width, height: chosen.height };
}

function parseJpegExifOrientation(buf, segDataStart, segEnd) {
  if (segDataStart + 14 > segEnd) return 0;
  if (buf.toString("latin1", segDataStart, segDataStart + 6) !== "Exif\0\0") return 0;
  const tiff = segDataStart + 6;
  const bo0 = buf[tiff], bo1 = buf[tiff + 1];
  const le = bo0 === 0x49 && bo1 === 0x49;
  const be = bo0 === 0x4d && bo1 === 0x4d;
  if (!le && !be) return 0;
  const u16 = (o) => (le ? buf.readUInt16LE(o) : buf.readUInt16BE(o));
  const u32 = (o) => (le ? buf.readUInt32LE(o) : buf.readUInt32BE(o));
  if (u16(tiff + 2) !== 0x002a) return 0;
  const ifd0Off = u32(tiff + 4);
  const ifd0 = tiff + ifd0Off;
  if (ifd0 < tiff || ifd0 + 2 > segEnd) return 0;
  const entries = Math.min(u16(ifd0), 256);
  for (let e = 0; e < entries; e++) {
    const ent = ifd0 + 2 + e * 12;
    if (ent + 12 > segEnd) break;
    if (u16(ent) === 0x0112) {
      const type = u16(ent + 2);
      const count = u32(ent + 4);
      if (type === 3 && count >= 1) return u16(ent + 8);
      break;
    }
  }
  return 0;
}

/** 从头部缓冲区解析图片展示宽高（含 ISO BMFF irot 与 JPEG EXIF Orientation 5-8 旋向修正） */
export function parseImageDimsFromBuf(buf) {
  if (!buf || buf.length < 16) return null;
  // PNG: 89 50 4E 47 0D 0A 1A 0A, IHDR width/height at 16..24
  if (buf.length >= 24 && buf[0] === 0x89 && buf[1] === 0x50 && buf[2] === 0x4e && buf[3] === 0x47) {
    const w = buf.readUInt32BE(16), h = buf.readUInt32BE(20);
    return w > 0 && h > 0 ? { width: w, height: h } : null;
  }
  // GIF87a / GIF89a
  if (buf[0] === 0x47 && buf[1] === 0x49 && buf[2] === 0x46) {
    const w = buf.readUInt16LE(6), h = buf.readUInt16LE(8);
    return w > 0 && h > 0 ? { width: w, height: h } : null;
  }
  // BMP
  if (buf.length >= 26 && buf[0] === 0x42 && buf[1] === 0x4d) {
    const w = buf.readInt32LE(18), h = Math.abs(buf.readInt32LE(22));
    return w > 0 && h > 0 ? { width: w, height: h } : null;
  }
  // WebP: RIFF....WEBP
  if (buf.length >= 30 && buf.toString("ascii", 0, 4) === "RIFF" && buf.toString("ascii", 8, 12) === "WEBP") {
    const chunk = buf.toString("ascii", 12, 16);
    if (chunk === "VP8 " && buf.length >= 30) {
      const w = buf.readUInt16LE(26) & 0x3fff, h = buf.readUInt16LE(28) & 0x3fff;
      return w > 0 && h > 0 ? { width: w, height: h } : null;
    }
    if (chunk === "VP8L" && buf.length >= 25) {
      const b0 = buf[21], b1 = buf[22], b2 = buf[23], b3 = buf[24];
      const w = 1 + (((b1 & 0x3f) << 8) | b0);
      const h = 1 + (((b3 & 0x0f) << 10) | (b2 << 2) | ((b1 & 0xc0) >> 6));
      return w > 0 && h > 0 ? { width: w, height: h } : null;
    }
    if (chunk === "VP8X" && buf.length >= 30) {
      const w = 1 + (buf[24] | (buf[25] << 8) | (buf[26] << 16));
      const h = 1 + (buf[27] | (buf[28] << 8) | (buf[29] << 16));
      return w > 0 && h > 0 ? { width: w, height: h } : null;
    }
  }
  // ISO BMFF (HEIC / HEIF / AVIF): meta -> iprp -> ipco -> ispe + irot
  if (buf.toString("latin1", 4, 8) === "ftyp") {
    return parseIsoBmffDims(buf);
  }
  // JPEG: FF D8 ... APP1(EXIF Orientation) + SOF
  if (buf[0] === 0xff && buf[1] === 0xd8) {
    let i = 2;
    let orientation = 0;
    let dims = null;
    while (i + 2 <= buf.length) {
      if (buf[i] !== 0xff) { i++; continue; }
      while (i < buf.length && buf[i] === 0xff) i++;
      if (i >= buf.length) break;
      const marker = buf[i++];
      if (marker === 0xd9 || marker === 0xda) break;
      if (marker === 0x01 || (marker >= 0xd0 && marker <= 0xd8)) continue;
      if (i + 2 > buf.length) break;
      const segLen = buf.readUInt16BE(i);
      if (segLen < 2 || i + segLen > buf.length) break;
      if (marker === 0xe1 && !orientation) {
        orientation = parseJpegExifOrientation(buf, i + 2, i + segLen);
      } else if (!dims && marker >= 0xc0 && marker <= 0xcf && marker !== 0xc4 && marker !== 0xc8 && marker !== 0xcc && i + 7 <= buf.length) {
        const h = buf.readUInt16BE(i + 3), w = buf.readUInt16BE(i + 5);
        if (w > 0 && h > 0) dims = { width: w, height: h };
      }
      if (dims && orientation) break;
      i += segLen;
    }
    if (!dims) return null;
    return orientation >= 5 && orientation <= 8 ? { width: dims.height, height: dims.width } : dims;
  }
  return null;
}

/** 校验路径并有界窥探本地图片前 64 KiB 头部，区分缺图（missing: true）与未知尺寸（missing: false, 0x0） */
export async function peekImageDims(filePath) {
  const r = safeFilePath(filePath, { allowBrainRead: true });
  if (r.error) return { missing: true, width: 0, height: 0 };
  let fh = null;
  try {
    fh = await fs.promises.open(r.file, "r");
    const buf = Buffer.alloc(Math.min(IMAGE_PEEK_MAX_BYTES, Math.max(32, r.size || IMAGE_PEEK_MAX_BYTES)));
    const { bytesRead } = await fh.read(buf, 0, buf.length, 0);
    const dims = parseImageDimsFromBuf(buf.subarray(0, bytesRead));
    return { missing: false, width: dims ? dims.width : 0, height: dims ? dims.height : 0 };
  } catch {
    return { missing: true, width: 0, height: 0 };
  } finally {
    if (fh) {
      try { await fh.close(); } catch { /* 忽略图片句柄关闭异常 */ }
    }
  }
}

/** 对最终返回页内 image 块按路径去重补全 missing / width / height */
export async function enrichImageBlocks(blocks) {
  const seen = new Map();
  for (const b of blocks || []) {
    if (!b || b.type !== "image" || !b.path) continue;
    let info = seen.get(b.path);
    if (!info) {
      info = await peekImageDims(b.path);
      seen.set(b.path, info);
    }
    b.missing = !!info.missing;
    b.width = info.width || 0;
    b.height = info.height || 0;
  }
}
