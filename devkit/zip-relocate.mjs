// ─────────────────────────────────────────────────────────────────────
//  zip-relocate.mjs —— Termux 等长前缀重定位与 ZIP/JMOD 归档纯字节变换
//
//  正本位于 devkit/zip-relocate.mjs（devkit 构建端直接使用）；
//  打 APK 时由 scripts/build.sh 同步复制到 android/assets/app/bin/zip-relocate.mjs，
//  纳入 TAG 与 FILES 完整性清单并由 AppFiles 部署/防篡改恢复，供设备端 pkg.mjs 导入。
//
//  约束：
//  - 纯字节/路径变换，零文件系统 IO、零网络、零依赖求解器；
//  - ZIP/JMOD 重建严格保持中央目录条目顺序、自定义前缀头（如 jmod 4 字节头）、
//    本地头 extra（如 jar 0xCAFE）与 stored/deflate 压缩方式；
//  - 无命中时原样返回原 Buffer（保证已签名 jar 等无命中归档逐字节一致）；
//  - 调用方自行管理专用规则（如 Go overlay 必须先于重定位、GBMB phar 跳过字节改写）。
// ─────────────────────────────────────────────────────────────────────
import zlib from "node:zlib";

export const TERMUX_PREFIX = "/data/data/com.termux/";
export const SIG_LOC = 0x04034b50;
export const SIG_CEN = 0x02014b50;
export const SIG_EOCD = 0x06054b50;
export const ZIP_EXT = Object.freeze([".jmod", ".jar", ".zip", ".whl", ".egg", ".aar", ".apk"]);

export function looksLikeZip(name) {
  if (typeof name !== "string") return false;
  const low = name.toLowerCase();
  return ZIP_EXT.some((e) => low.endsWith(e));
}

const CRC_TABLE = (() => {
  const t = new Int32Array(256);
  for (let n = 0; n < 256; n++) {
    let c = n;
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    t[n] = c;
  }
  return t;
})();

export function crc32(buf) {
  let c = -1;
  for (let i = 0; i < buf.length; i++) c = CRC_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
  return (c ^ -1) >>> 0;
}

/** 探测 zip 实际起点（兼容 jmod 等在 ZIP 数据前带 4/8 字节自定义头的归档） */
export function zipBase(buf) {
  if (!Buffer.isBuffer(buf) || buf.length < 4) return -1;
  for (const o of [0, 4, 8]) {
    if (o + 4 <= buf.length && buf.readUInt32LE(o) === SIG_LOC) return o;
  }
  return -1;
}

/**
 * 创建等长前缀重定位器：
 * - target 可传包名（如 "ha.chi.neo"）或完整前缀（如 "/data/data/ha.chi.neo/"）；
 * - swap(buf)        -> [outBuf, hits]：等长字节替换（无命中原样返回原引用）
 * - swapStr(str)     -> string：等长替换字符串（用于 symlink 目标、控制脚本、alternatives）
 * - pathOf(tarName)  -> string | null：剥离 com.termux/files/ 并将内嵌路径等长替换
 * - relocateBytes(relPath, buf) -> [outBuf, hits]：zip 类归档走 rewriteZip，其余走 swap
 */
export function createRelocator(target, fromPrefix = TERMUX_PREFIX) {
  const from = String(fromPrefix || TERMUX_PREFIX);
  const rawTarget = String(target || "");
  const to = rawTarget.startsWith("/") ? rawTarget : `/data/data/${rawTarget}/`;
  if (to.length !== from.length) {
    const wantPkgLen = from.length - "/data/data/".length - 1;
    throw new Error(`目标包名须恰好 ${wantPkgLen} 个字符（"${rawTarget}" 长度不匹配）`);
  }
  const A = Buffer.from(from);
  const B = Buffer.from(to);
  const fromRel = from.slice(1);
  const toRel = to.slice(1);
  const filesPre = fromRel + "files/";

  const swap = (buf) => {
    let i = buf.indexOf(A);
    if (i < 0) return [buf, 0];
    const out = Buffer.from(buf);
    let n = 0;
    for (; i >= 0; i = out.indexOf(A, i + A.length)) {
      B.copy(out, i);
      n++;
    }
    return [out, n];
  };

  const swapStr = (s) => swap(Buffer.from(String(s)))[0].toString();

  const pathOf = (name) => {
    const n = String(name || "").replace(/^\.\//, "");
    // 文件名中间也可能嵌着前缀（如 gdb auto-load 脚本按库绝对路径存放），同样等长替换
    return n.startsWith(filesPre) ? n.slice(filesPre.length).split(fromRel).join(toRel) : null;
  };

  const relocateBytes = (relPath, buf) => (looksLikeZip(relPath) ? rewriteZip(buf, swap) : swap(buf));

  return { from, to, swap, swapStr, pathOf, relocateBytes };
}

/**
 * 对 zip/jmod 类归档做等长前缀改写：条目名及解压后的内容各跑一遍 swap。
 * 严格保持中央目录条目顺序、压缩方式、自定义前置头与本地 extra；
 * 非 zip / zip64 / 结构异常 / 无命中时原样返回 [buf, 0]。
 */
export function rewriteZip(buf, swap) {
  const base = zipBase(buf);
  if (base < 0) return [buf, 0];

  let eocd = -1; // 从尾部找 EOCD（注释最长 65535）
  for (let i = buf.length - 22; i >= base && i >= buf.length - 22 - 65535; i--) {
    if (buf.readUInt32LE(i) === SIG_EOCD) { eocd = i; break; }
  }
  if (eocd < 0) return [buf, 0];

  const nent = buf.readUInt16LE(eocd + 10);
  const cdOff = buf.readUInt32LE(eocd + 16) + base;
  if (nent === 0xffff || cdOff === 0xffffffff) return [buf, 0]; // zip64：不处理

  let hits = 0;
  let pos = base;
  let p = cdOff;
  const locals = [];
  const cens = [];

  for (let i = 0; i < nent; i++) {
    if (p + 46 > buf.length || buf.readUInt32LE(p) !== SIG_CEN) return [buf, 0];
    const cen = Buffer.from(buf.subarray(p, p + 46));
    const nlen = cen.readUInt16LE(28);
    const elen = cen.readUInt16LE(30);
    const clen = cen.readUInt16LE(32);
    if (p + 46 + nlen + elen + clen > buf.length) return [buf, 0];

    const name = Buffer.from(buf.subarray(p + 46, p + 46 + nlen));
    const extra = Buffer.from(buf.subarray(p + 46 + nlen, p + 46 + nlen + elen));
    const comment = Buffer.from(buf.subarray(p + 46 + nlen + elen, p + 46 + nlen + elen + clen));
    const method = cen.readUInt16LE(10);
    const csize = cen.readUInt32LE(20);
    const lo = cen.readUInt32LE(42) + base;
    p += 46 + nlen + elen + clen;

    if (lo + 30 > buf.length || buf.readUInt32LE(lo) !== SIG_LOC) return [buf, 0];
    const lnlen = buf.readUInt16LE(lo + 26);
    const lelen = buf.readUInt16LE(lo + 28);
    if (lo + 30 + lnlen + lelen + csize > buf.length) return [buf, 0];

    const lhOut = Buffer.from(buf.subarray(lo, lo + 30));
    // 本地头有自己的名字与 extra（jar 首条常带 0xCAFE extra），长度未必与中央目录相同，必须原样带上
    const lname = Buffer.from(buf.subarray(lo + 30, lo + 30 + lnlen));
    const lextra = buf.subarray(lo + 30 + lnlen, lo + 30 + lnlen + lelen);

    const [nameOut, kn] = swap(name); // 条目名（等长，长度不变）
    const [lnameOut] = swap(lname);
    hits += kn;

    let data = Buffer.from(buf.subarray(lo + 30 + lnlen + lelen, lo + 30 + lnlen + lelen + csize));
    let usize = cen.readUInt32LE(24);
    let crc = cen.readUInt32LE(16);
    if (method === 8) { // deflate：解开 → 改 → 压回
      let raw;
      try { raw = zlib.inflateRawSync(data); } catch { /* 损坏/异常 deflate 流按原档退回 */ return [buf, 0]; }
      const [dec, k] = swap(raw);
      if (k) {
        hits += k;
        data = zlib.deflateRawSync(dec, { level: 9 });
        usize = dec.length;
        crc = crc32(dec);
        cen.writeUInt32LE(data.length, 20);
        cen.writeUInt32LE(usize, 24);
        cen.writeUInt32LE(crc, 16);
      }
    } else if (method === 0) { // stored：明文，直接换
      const [d, k] = swap(data);
      if (k) {
        hits += k;
        data = d;
        crc = crc32(d);
        cen.writeUInt32LE(crc, 16);
      }
    } else {
      return [buf, 0]; // 不认识的压缩方式，原样退回
    }

    // 大小与 CRC 已写进本地头，数据描述符不再搬运 —— 清掉标志位 3，否则流式读取会去找它
    lhOut.writeUInt16LE(lhOut.readUInt16LE(6) & ~8, 6);
    cen.writeUInt16LE(cen.readUInt16LE(8) & ~8, 8);
    cen.writeUInt32LE(pos - base, 42); // 新的本地头偏移（与原档一样相对 zip 起点）
    lhOut.writeUInt32LE(data.length, 18);
    lhOut.writeUInt32LE(usize, 22);
    lhOut.writeUInt32LE(crc, 14);
    locals.push(lhOut, lnameOut, lextra, data);
    cens.push(cen, nameOut, extra, comment);
    pos += 30 + lnlen + lelen + data.length;
  }

  // 一处没命中就原档返回：重建会丢掉数据描述符等细节，签名过的 jar / 校验和也就不再逐字节一致
  if (!hits) return [buf, 0];
  const cdBuf = Buffer.concat(cens);
  const eocdOut = Buffer.from(buf.subarray(eocd, eocd + 22));
  eocdOut.writeUInt32LE(cdBuf.length, 12);
  eocdOut.writeUInt32LE(pos - base, 16);
  return [Buffer.concat([buf.subarray(0, base), ...locals, cdBuf, eocdOut, buf.subarray(eocd + 22)]), hits];
}
