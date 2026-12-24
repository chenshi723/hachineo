// R-89 共享合成边界向量：供 DOCX（docx-worker.js）与 Sheet（sheet-model.js / sheet-worker.js）差分对齐。
// 纯测试夹具，不引入任何生产资产；显式声明两套预检在短 PK 头（<22B）与条目数量上限（DOCX 20000 vs Sheet 仅 0xffff）上的有意差异。
import zlib from "node:zlib";

export const MIB = 1024 * 1024;
export const OFFICE_MAX_FILE_BYTES = 32 * MIB;
export const OFFICE_ZIP_ENTRY_MAX = 128 * MIB;
export const OFFICE_ZIP_TOTAL_MAX = 256 * MIB;
export const DOCX_ZIP_FILES_MAX = 20000;

/** 构造用于测试 zipExpandsTooMuch 的最小中央目录 ZIP 缓冲（仅填 EOCD 与 CDH 字段）。 */
export function makeSyntheticCentralZip(entrySizes, opts = {}) {
  const count = opts.actualEntries ?? entrySizes.length;
  const extraLen = opts.extraLen ?? 0;
  const cdEntryLen = 46 + extraLen;
  const cdLen = count * cdEntryLen;
  const trailing = opts.trailingBytes ?? 0;
  // 头部留 4 字节魔数，避免 CDH 覆盖前 2 字节 PK 签名（当 count=0 且无前缀时 EOCD 本身以 PK\x05\x06 开头）
  const prefix = count > 0 ? 4 : 0;
  const ab = new ArrayBuffer(prefix + cdLen + 22 + trailing);
  const u8 = new Uint8Array(ab);
  const dv = new DataView(ab);
  u8[0] = 0x50;
  u8[1] = 0x4b;
  for (let n = 0; n < count; n++) {
    const off = prefix + n * cdEntryLen;
    dv.setUint32(off, opts.corruptCdhSig && n === 0 ? 0xdeadbeef : 0x02014b50, true);
    dv.setUint32(off + 24, entrySizes[n] ?? 0, true);
    if (opts.cdExtraFieldOverride != null && n === count - 1) {
      dv.setUint16(off + 30, opts.cdExtraFieldOverride, true);
    } else if (extraLen) {
      dv.setUint16(off + 30, extraLen, true);
    }
  }
  const end = prefix + cdLen;
  dv.setUint32(end, 0x06054b50, true);
  dv.setUint16(end + 10, opts.countOverride ?? count, true);
  dv.setUint32(end + 12, opts.cdSizeOverride ?? cdLen, true);
  dv.setUint32(end + 16, opts.cdOffOverride ?? prefix, true);
  if (trailing > 0 && trailing <= 65535 && opts.writeCommentLen !== false) {
    dv.setUint16(end + 20, trailing, true);
  }
  return ab;
}

/** 构造真实最小 stored .docx（含合法 CRC-32），用于验证 docx-worker.js 端到端转换与 Worker 隔离。 */
export function makeMinimalStoredDocx(text = "R89 Office Vector OK") {
  const te = new TextEncoder();
  const entries = [
    [
      "[Content_Types].xml",
      '<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>',
    ],
    [
      "_rels/.rels",
      '<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>',
    ],
    [
      "word/document.xml",
      `<?xml version="1.0" encoding="UTF-8"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>${text}</w:t></w:r></w:p></w:body></w:document>`,
    ],
  ];
  const parts = [];
  const cds = [];
  let off = 0;
  for (const [name, content] of entries) {
    const nb = te.encode(name);
    const db = te.encode(content);
    const crc = zlib.crc32(db) >>> 0;
    const lh = new ArrayBuffer(30 + nb.length);
    const lv = new DataView(lh);
    lv.setUint32(0, 0x04034b50, true);
    lv.setUint16(4, 20, true);
    lv.setUint32(14, crc, true);
    lv.setUint32(18, db.length, true);
    lv.setUint32(22, db.length, true);
    lv.setUint16(26, nb.length, true);
    new Uint8Array(lh, 30).set(nb);
    const cd = new ArrayBuffer(46 + nb.length);
    const cv = new DataView(cd);
    cv.setUint32(0, 0x02014b50, true);
    cv.setUint16(4, 20, true);
    cv.setUint16(6, 20, true);
    cv.setUint32(16, crc, true);
    cv.setUint32(20, db.length, true);
    cv.setUint32(24, db.length, true);
    cv.setUint16(28, nb.length, true);
    cv.setUint32(42, off, true);
    new Uint8Array(cd, 46).set(nb);
    parts.push(new Uint8Array(lh), db);
    cds.push(new Uint8Array(cd));
    off += 30 + nb.length + db.length;
  }
  const cdSize = cds.reduce((a, b) => a + b.length, 0);
  const eocd = new ArrayBuffer(22);
  const ev = new DataView(eocd);
  ev.setUint32(0, 0x06054b50, true);
  ev.setUint16(8, entries.length, true);
  ev.setUint16(10, entries.length, true);
  ev.setUint32(12, cdSize, true);
  ev.setUint32(16, off, true);
  const all = [...parts, ...cds, new Uint8Array(eocd)];
  const out = new Uint8Array(all.reduce((a, b) => a + b.length, 0));
  let pos = 0;
  for (const chunk of all) {
    out.set(chunk, pos);
    pos += chunk.length;
  }
  return out.buffer;
}

/**
 * 共享合成边界向量表：
 * - `sheetPreflight` / `docxPreflight` 为 `zipExpandsTooMuch(ab)` 的精确布尔预期。
 * - 凡两者不同的向量必须附 `divergenceReason`，防止后续维护者误将两套预检合并。
 */
export const OFFICE_ZIP_BOUNDARY_VECTORS = [
  {
    id: "non_pk_short",
    description: "非 PK 短数据（<22B）：不按 ZIP 预检拦截",
    build: () => new TextEncoder().encode("plain text").buffer,
    sheetPreflight: false,
    docxPreflight: false,
  },
  {
    id: "non_pk_long",
    description: "非 PK 常规数据（>=22B，例如旧 XLS/CSV/PDF 头）：不按 ZIP 预检拦截",
    build: () => {
      const u8 = new Uint8Array(64);
      u8.set([0x25, 0x50, 0x44, 0x46]); // %PDF
      return u8.buffer;
    },
    sheetPreflight: false,
    docxPreflight: false,
  },
  {
    id: "short_pk_header_3b",
    description: "短 PK 头（3B：PK\\x01）：Sheet 立即判 tooBig，DOCX 放过给 mammoth 报 read",
    build: () => Uint8Array.from([0x50, 0x4b, 0x01]).buffer,
    sheetPreflight: true,
    docxPreflight: false,
    divergenceReason: "short-PK(<22B): sheet-model.js 先判 PK 再判 length<22 返 true(tooBig)；docx-worker.js 合并为 length<22||!PK 返 false，交 mammoth 报普通读取错(read)。",
  },
  {
    id: "short_pk_header_21b",
    description: "短 PK 头边界（21B，恰少于 EOCD 22B）：Sheet 判 true，DOCX 判 false",
    build: () => {
      const u8 = new Uint8Array(21);
      u8.set([0x50, 0x4b, 0x03, 0x04]);
      return u8.buffer;
    },
    sheetPreflight: true,
    docxPreflight: false,
    divergenceReason: "short-PK(<22B): 21B 边界同样体现两套预检对截断短 PK 头的分歧。",
  },
  {
    id: "pk_no_eocd_24b",
    description: ">=22B 但缺少 EOCD 的 PK 截断包：两边均拦截为 true",
    build: () => {
      const u8 = new Uint8Array(24);
      u8.set([0x50, 0x4b, 0x01]);
      return u8.buffer;
    },
    sheetPreflight: true,
    docxPreflight: true,
  },
  {
    id: "single_entry_at_128mib",
    description: "单条目恰好 128 MiB：两边均允许通过预检",
    build: () => makeSyntheticCentralZip([OFFICE_ZIP_ENTRY_MAX]),
    sheetPreflight: false,
    docxPreflight: false,
  },
  {
    id: "single_entry_over_128mib",
    description: "单条目 128 MiB + 1：两边均拦截为 true",
    build: () => makeSyntheticCentralZip([OFFICE_ZIP_ENTRY_MAX + 1]),
    sheetPreflight: true,
    docxPreflight: true,
  },
  {
    id: "cumulative_at_256mib",
    description: "累计展开恰好 256 MiB（2×128 MiB）：两边均允许通过预检",
    build: () => makeSyntheticCentralZip([OFFICE_ZIP_ENTRY_MAX, OFFICE_ZIP_ENTRY_MAX]),
    sheetPreflight: false,
    docxPreflight: false,
  },
  {
    id: "cumulative_over_256mib",
    description: "累计展开 256 MiB + 1（128+128+1B）：两边均拦截为 true",
    build: () => makeSyntheticCentralZip([OFFICE_ZIP_ENTRY_MAX, OFFICE_ZIP_ENTRY_MAX, 1]),
    sheetPreflight: true,
    docxPreflight: true,
  },
  {
    id: "zip64_count_ffff",
    description: "ZIP64 条目数哨兵（0xffff）：两边均拦截为 true",
    build: () => makeSyntheticCentralZip([], { countOverride: 0xffff }),
    sheetPreflight: true,
    docxPreflight: true,
  },
  {
    id: "zip64_cdoff_ffffffff",
    description: "ZIP64 中央目录偏移哨兵（0xffffffff）：两边均拦截为 true",
    build: () => makeSyntheticCentralZip([], { cdOffOverride: 0xffffffff }),
    sheetPreflight: true,
    docxPreflight: true,
  },
  {
    id: "zip64_cdsize_ffffffff",
    description: "ZIP64 中央目录尺寸哨兵（0xffffffff）：两边均拦截为 true",
    build: () => makeSyntheticCentralZip([], { cdSizeOverride: 0xffffffff }),
    sheetPreflight: true,
    docxPreflight: true,
  },
  {
    id: "zip64_entry_usize_ffffffff",
    description: "ZIP64 单条目尺寸哨兵（0xffffffff）：两边均拦截为 true",
    build: () => makeSyntheticCentralZip([0xffffffff]),
    sheetPreflight: true,
    docxPreflight: true,
  },
  {
    id: "corrupt_cdh_sig",
    description: "损坏的中央目录条目签名：两边均拦截为 true",
    build: () => makeSyntheticCentralZip([16], { corruptCdhSig: true }),
    sheetPreflight: true,
    docxPreflight: true,
  },
  {
    id: "cdh_overflow_past_eocd",
    description: "条目扩展长度越过 EOCD 边界（off > end）：两边均拦截为 true",
    build: () => makeSyntheticCentralZip([16], { cdExtraFieldOverride: 64 }),
    sheetPreflight: true,
    docxPreflight: true,
  },
  {
    id: "entry_count_at_20000",
    description: "条目数恰好 20,000（零字节条目）：DOCX 与 Sheet 均通过预检",
    build: () => makeSyntheticCentralZip(new Array(DOCX_ZIP_FILES_MAX).fill(0)),
    sheetPreflight: false,
    docxPreflight: false,
  },
  {
    id: "entry_count_20001_over_docx_limit",
    description: "条目数 20,001（超过 DOCX_ZIP_FILES=20000）：DOCX 判 true(tooBig)，Sheet 判 false",
    build: () => makeSyntheticCentralZip(new Array(DOCX_ZIP_FILES_MAX + 1).fill(0)),
    sheetPreflight: false,
    docxPreflight: true,
    divergenceReason: "entry-count-cap: docx-worker.js 强制限制 count <= DOCX_ZIP_FILES(20000)；sheet-model.js 不限 20000，仅拦截 ZIP64 哨兵 0xffff。",
  },
  {
    id: "eocd_with_max_comment_65535",
    description: "尾部含最大合法注释 65,535B：EOCD 仍在窗口内，两边均通过预检",
    build: () => makeSyntheticCentralZip([64], { trailingBytes: 65535 }),
    sheetPreflight: false,
    docxPreflight: false,
  },
  {
    id: "eocd_beyond_comment_window_65536",
    description: "尾部垃圾 65,536B 将 EOCD 推出尾窗：两边均找不到 EOCD 并拦截为 true",
    build: () => makeSyntheticCentralZip([64], { trailingBytes: 65536, writeCommentLen: false }),
    sheetPreflight: true,
    docxPreflight: true,
  },
];
