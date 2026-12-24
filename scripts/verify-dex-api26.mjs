#!/usr/bin/env node
// verify-dex-api26.mjs —— 构建期 DEX API-26 兼容性门禁（纯 Node，零外部依赖）
// 扫描构建目录（classes*.dex）、单个 .dex 或成品 .apk 中真实 DEX 表的 type_ids / proto_ids / method_ids，
// 拦截未被 d8 --min-api 26 脱糖且在 Android API 26（及以下高版本）缺失或仅桌面 JDK 存在的标准库引用。
// 用法：node scripts/verify-dex-api26.mjs <buildDir | apkPath | dexPath>
import fs from "node:fs";
import path from "node:path";
import zlib from "node:zlib";
import { fileURLToPath } from "node:url";

const DEX_NAME_RE = /^classes(\d+)?\.dex$/;
const DEX_VER_RE = /^0(3[5-9]|4[01])$/;
const DEX_ENDIAN_CONSTANT = 0x12345678;

export const FORBIDDEN_TYPES = new Set([
  "Ljava/lang/ProcessHandle;",
  "Ljava/lang/ProcessHandle$Info;",
  "Ljava/util/HexFormat;",
  "Ljava/util/SequencedCollection;",
  "Ljava/util/SequencedMap;",
  "Ljava/util/SequencedSet;",
]);

export const FORBIDDEN_TYPE_PREFIXES = [
  "Ljava/net/http/",
];

export const FORBIDDEN_METHODS = new Map([
  ["Ljava/nio/file/Files;", new Set(["readString", "writeString", "mismatch"])],
  ["Ljava/nio/file/Path;", new Set(["of"])],
  ["Ljava/io/InputStream;", new Set(["readAllBytes", "readNBytes", "transferTo"])],
  ["Ljava/io/OutputStream;", new Set(["nullOutputStream"])],
  ["Ljava/io/Reader;", new Set(["transferTo", "nullReader"])],
  ["Ljava/io/Writer;", new Set(["nullWriter"])],
  ["Ljava/lang/Process;", new Set(["pid", "toHandle", "onExit", "descendants", "children", "info", "supportsNormalTermination"])],
  ["Ljava/lang/String;", new Set([
    "isBlank", "strip", "stripLeading", "stripTrailing", "repeat",
    "lines", "indent", "transform", "formatted", "translateEscapes", "stripIndent",
  ])],
  ["Ljava/util/stream/Stream;", new Set(["toList", "takeWhile", "dropWhile"])],
  ["Ljava/util/Optional;", new Set(["isEmpty", "or", "stream", "ifPresentOrElse"])],
  ["Ljava/util/List;", new Set(["getFirst", "getLast", "removeFirst", "removeLast", "reversed", "of", "copyOf"])],
  ["Ljava/util/Set;", new Set(["of", "copyOf"])],
  ["Ljava/util/Map;", new Set(["of", "ofEntries", "entry", "copyOf"])],
]);

// API 33+ Charset 重载（minSdk 26 抛 NoSuchMethodError，d8 不脱糖）
export const FORBIDDEN_SIGNATURES = new Set([
  "Ljava/io/ByteArrayOutputStream;->toString(Ljava/nio/charset/Charset;)Ljava/lang/String;",
  "Ljava/net/URLEncoder;->encode(Ljava/lang/String;Ljava/nio/charset/Charset;)Ljava/lang/String;",
  "Ljava/net/URLDecoder;->decode(Ljava/lang/String;Ljava/nio/charset/Charset;)Ljava/lang/String;",
]);

function dexSortOrder(name) {
  const m = DEX_NAME_RE.exec(name);
  return m ? Number(m[1] || 1) : Number.MAX_SAFE_INTEGER;
}

function readUleb128(buf, off) {
  let result = 0;
  let shift = 0;
  let p = off;
  for (let i = 0; i < 5; i++) {
    if (p >= buf.length) throw new Error(`DEX ULEB128 越界: off=0x${off.toString(16)}`);
    const b = buf[p++];
    result |= (b & 0x7f) << shift;
    if ((b & 0x80) === 0) return { value: result >>> 0, nextOff: p };
    shift += 7;
  }
  throw new Error(`DEX ULEB128 超过 5 字节: off=0x${off.toString(16)}`);
}

function decodeMutf8Slice(buf, start, end) {
  const units = [];
  let p = start;
  while (p < end) {
    const b0 = buf[p++];
    if ((b0 & 0x80) === 0) {
      units.push(b0);
    } else if ((b0 & 0xe0) === 0xc0) {
      if (p >= end) throw new Error("DEX MUTF-8 2-byte 截断");
      const b1 = buf[p++];
      if ((b1 & 0xc0) !== 0x80) throw new Error("DEX MUTF-8 2-byte 无效尾字节");
      units.push(((b0 & 0x1f) << 6) | (b1 & 0x3f));
    } else if ((b0 & 0xf0) === 0xe0) {
      if (p + 1 >= end) throw new Error("DEX MUTF-8 3-byte 截断");
      const b1 = buf[p++];
      const b2 = buf[p++];
      if ((b1 & 0xc0) !== 0x80 || (b2 & 0xc0) !== 0x80) throw new Error("DEX MUTF-8 3-byte 无效尾字节");
      units.push(((b0 & 0x0f) << 12) | ((b1 & 0x3f) << 6) | (b2 & 0x3f));
    } else {
      throw new Error(`DEX MUTF-8 非法首字节 0x${b0.toString(16)}`);
    }
  }
  if (units.length <= 4096) return String.fromCharCode(...units);
  let out = "";
  for (let i = 0; i < units.length; i += 4096) {
    out += String.fromCharCode(...units.slice(i, i + 4096));
  }
  return out;
}

export function parseDex(dexBuf, label = "classes.dex") {
  if (!Buffer.isBuffer(dexBuf) || dexBuf.length < 0x70) {
    throw new Error(`${label}: 无效 DEX 文件（长度不足 0x70）`);
  }
  if (dexBuf.subarray(0, 4).toString("ascii") !== "dex\n" || dexBuf[7] !== 0) {
    throw new Error(`${label}: 无效 DEX magic`);
  }
  const version = dexBuf.subarray(4, 7).toString("ascii");
  if (!DEX_VER_RE.test(version)) {
    throw new Error(`${label}: 不支持的 DEX 版本 ${version}（期望 035..041）`);
  }
  const endianTag = dexBuf.readUInt32LE(40);
  if (endianTag !== DEX_ENDIAN_CONSTANT) {
    throw new Error(`${label}: 非 little-endian DEX（endian_tag=0x${endianTag.toString(16)}）`);
  }

  const stringIdsSize = dexBuf.readUInt32LE(56);
  const stringIdsOff = dexBuf.readUInt32LE(60);
  const typeIdsSize = dexBuf.readUInt32LE(64);
  const typeIdsOff = dexBuf.readUInt32LE(68);
  const protoIdsSize = dexBuf.readUInt32LE(72);
  const protoIdsOff = dexBuf.readUInt32LE(76);
  const methodIdsSize = dexBuf.readUInt32LE(88);
  const methodIdsOff = dexBuf.readUInt32LE(92);

  if (stringIdsSize > 0 && (stringIdsOff < 0x70 || stringIdsOff + stringIdsSize * 4 > dexBuf.length)) {
    throw new Error(`${label}: string_ids 表越界`);
  }
  if (typeIdsSize > 0 && (typeIdsOff < 0x70 || typeIdsOff + typeIdsSize * 4 > dexBuf.length)) {
    throw new Error(`${label}: type_ids 表越界`);
  }
  if (protoIdsSize > 0 && (protoIdsOff < 0x70 || protoIdsOff + protoIdsSize * 12 > dexBuf.length)) {
    throw new Error(`${label}: proto_ids 表越界`);
  }
  if (methodIdsSize > 0 && (methodIdsOff < 0x70 || methodIdsOff + methodIdsSize * 8 > dexBuf.length)) {
    throw new Error(`${label}: method_ids 表越界`);
  }

  const strings = new Array(stringIdsSize);
  for (let i = 0; i < stringIdsSize; i++) {
    const dataOff = dexBuf.readUInt32LE(stringIdsOff + i * 4);
    if (dataOff >= dexBuf.length) {
      throw new Error(`${label}: string_data_off[${i}] 越界`);
    }
    const { nextOff } = readUleb128(dexBuf, dataOff);
    const nul = dexBuf.indexOf(0, nextOff);
    if (nul < 0) throw new Error(`${label}: 字符串[${i}] 缺少 NUL 终止符`);
    let hasNonAscii = false;
    for (let p = nextOff; p < nul; p++) {
      if (dexBuf[p] >= 0x80) {
        hasNonAscii = true;
        break;
      }
    }
    strings[i] = hasNonAscii ? decodeMutf8Slice(dexBuf, nextOff, nul) : dexBuf.toString("utf8", nextOff, nul);
  }

  const types = new Array(typeIdsSize);
  for (let i = 0; i < typeIdsSize; i++) {
    const descIdx = dexBuf.readUInt32LE(typeIdsOff + i * 4);
    if (descIdx >= stringIdsSize) {
      throw new Error(`${label}: type_ids[${i}] 越界 (${descIdx} >= ${stringIdsSize})`);
    }
    types[i] = strings[descIdx];
  }

  const protos = new Array(protoIdsSize);
  for (let i = 0; i < protoIdsSize; i++) {
    const pOff = protoIdsOff + i * 12;
    const shortyIdx = dexBuf.readUInt32LE(pOff);
    const retIdx = dexBuf.readUInt32LE(pOff + 4);
    const paramsOff = dexBuf.readUInt32LE(pOff + 8);
    if (shortyIdx >= stringIdsSize || retIdx >= typeIdsSize) {
      throw new Error(`${label}: proto_ids[${i}] 索引越界`);
    }
    let paramDesc = "";
    if (paramsOff !== 0) {
      if (paramsOff + 4 > dexBuf.length) throw new Error(`${label}: proto_ids[${i}].parameters_off 越界`);
      const paramCount = dexBuf.readUInt32LE(paramsOff);
      if (paramsOff + 4 + paramCount * 2 > dexBuf.length) {
        throw new Error(`${label}: proto_ids[${i}] type_list 越界`);
      }
      for (let k = 0; k < paramCount; k++) {
        const tIdx = dexBuf.readUInt16LE(paramsOff + 4 + k * 2);
        if (tIdx >= typeIdsSize) throw new Error(`${label}: proto_ids[${i}] 参数类型索引越界`);
        paramDesc += types[tIdx];
      }
    }
    protos[i] = `(${paramDesc})${types[retIdx]}`;
  }

  const methods = new Array(methodIdsSize);
  for (let i = 0; i < methodIdsSize; i++) {
    const mOff = methodIdsOff + i * 8;
    const classIdx = dexBuf.readUInt16LE(mOff);
    const protoIdx = dexBuf.readUInt16LE(mOff + 2);
    const nameIdx = dexBuf.readUInt32LE(mOff + 4);
    if (classIdx >= typeIdsSize || protoIdx >= protoIdsSize || nameIdx >= stringIdsSize) {
      throw new Error(`${label}: method_ids[${i}] 索引越界`);
    }
    methods[i] = {
      classDesc: types[classIdx],
      proto: protos[protoIdx],
      name: strings[nameIdx],
    };
  }

  return { version, strings, types, protos, methods };
}

function isForbiddenType(typeDesc) {
  const elem = typeDesc.replace(/^\[+/, "");
  if (FORBIDDEN_TYPES.has(elem)) return true;
  for (const prefix of FORBIDDEN_TYPE_PREFIXES) {
    if (elem.startsWith(prefix)) return true;
  }
  return false;
}

function isForbiddenMethod(classDesc, methodName) {
  const set = FORBIDDEN_METHODS.get(classDesc);
  return Boolean(set && set.has(methodName));
}

export function scanDexBuffer(dexBuf, dexName = "classes.dex") {
  const parsed = parseDex(dexBuf, dexName);
  const hits = [];
  const seen = new Set();
  const addHit = (ref) => {
    const entry = `${dexName}: ${ref}`;
    if (!seen.has(entry)) {
      seen.add(entry);
      hits.push(entry);
    }
  };

  for (const typeDesc of parsed.types) {
    if (isForbiddenType(typeDesc)) addHit(typeDesc);
  }
  for (const { classDesc, name, proto } of parsed.methods) {
    if (isForbiddenType(classDesc) || isForbiddenMethod(classDesc, name)) {
      addHit(`${classDesc}->${name}`);
    } else if (FORBIDDEN_SIGNATURES.has(`${classDesc}->${name}${proto}`)) {
      addHit(`${classDesc}->${name}${proto}`);
    }
  }
  return { dexName, version: parsed.version, typeCount: parsed.types.length, methodCount: parsed.methods.length, hits };
}

export function readDexEntriesFromApk(apkBuf) {
  const minEocd = Math.max(0, apkBuf.length - 65557);
  let eocd = apkBuf.length - 22;
  while (eocd >= minEocd && apkBuf.readUInt32LE(eocd) !== 0x06054b50) eocd--;
  if (eocd < minEocd || eocd < 0) throw new Error("无效 APK/ZIP（找不到 ZIP EOCD）");
  const count = apkBuf.readUInt16LE(eocd + 10);
  const cdOff = apkBuf.readUInt32LE(eocd + 16);
  const entries = [];
  let p = cdOff;
  for (let i = 0; i < count; i++) {
    if (p + 46 > apkBuf.length || apkBuf.readUInt32LE(p) !== 0x02014b50) {
      throw new Error("ZIP 中央目录损坏");
    }
    const method = apkBuf.readUInt16LE(p + 10);
    const compSize = apkBuf.readUInt32LE(p + 20);
    const nameLen = apkBuf.readUInt16LE(p + 28);
    const extraLen = apkBuf.readUInt16LE(p + 30);
    const commentLen = apkBuf.readUInt16LE(p + 32);
    const localOff = apkBuf.readUInt32LE(p + 42);
    const name = apkBuf.toString("utf8", p + 46, p + 46 + nameLen);
    p += 46 + nameLen + extraLen + commentLen;
    if (!DEX_NAME_RE.test(name)) continue;
    if (localOff + 30 > apkBuf.length || apkBuf.readUInt32LE(localOff) !== 0x04034b50) {
      throw new Error(`ZIP 本地文件头损坏（${name}）`);
    }
    const lNameLen = apkBuf.readUInt16LE(localOff + 26);
    const lExtraLen = apkBuf.readUInt16LE(localOff + 28);
    const dataStart = localOff + 30 + lNameLen + lExtraLen;
    if (dataStart + compSize > apkBuf.length) {
      throw new Error(`ZIP 条目数据越界（${name}）`);
    }
    const raw = apkBuf.subarray(dataStart, dataStart + compSize);
    let data;
    if (method === 0) data = raw;
    else if (method === 8) data = zlib.inflateRawSync(raw);
    else throw new Error(`不支持的 ZIP 压缩方式 ${method}（${name}）`);
    entries.push({ name, data });
  }
  entries.sort((a, b) => dexSortOrder(a.name) - dexSortOrder(b.name));
  return entries;
}

export function readDexEntriesFromDir(dirPath) {
  const names = fs.readdirSync(dirPath)
    .filter((n) => DEX_NAME_RE.test(n))
    .sort((a, b) => dexSortOrder(a) - dexSortOrder(b));
  return names.map((name) => ({ name, data: fs.readFileSync(path.join(dirPath, name)) }));
}

export function verifyDexTarget(targetPath) {
  if (!targetPath || !fs.existsSync(targetPath)) {
    throw new Error(`找不到目标路径：${targetPath || "(空)"}`);
  }
  const st = fs.statSync(targetPath);
  let dexEntries;
  if (st.isDirectory()) {
    dexEntries = readDexEntriesFromDir(targetPath);
  } else if (targetPath.endsWith(".dex")) {
    dexEntries = [{ name: path.basename(targetPath), data: fs.readFileSync(targetPath) }];
  } else {
    dexEntries = readDexEntriesFromApk(fs.readFileSync(targetPath));
  }
  if (dexEntries.length === 0) {
    throw new Error(`未找到任何 classes*.dex：${targetPath}`);
  }
  const hits = [];
  const details = [];
  for (const { name, data } of dexEntries) {
    const res = scanDexBuffer(data, name);
    details.push(res);
    hits.push(...res.hits);
  }
  return { targetPath, dexCount: dexEntries.length, details, hits };
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const target = process.argv[2];
  if (!target || process.argv.length > 3) {
    console.error("用法：node scripts/verify-dex-api26.mjs <buildDir | apkPath | dexPath>");
    process.exit(1);
  }
  try {
    const res = verifyDexTarget(target);
    if (res.hits.length > 0) {
      console.error(`✗ verify-dex-api26 检出 ${res.hits.length} 处 API-26 不兼容引用（${target} · ${res.dexCount} 个 dex）：`);
      for (const h of res.hits) console.error("  - " + h);
      process.exit(1);
    }
    console.log(`✓ verify-dex-api26 通过（${target} · ${res.dexCount} 个 dex · 0 处不兼容引用）`);
  } catch (err) {
    console.error(`✗ verify-dex-api26 失败：${err.message}`);
    process.exit(1);
  }
}
