#!/usr/bin/env node
// verify-apk-no-devbridge.mjs —— 正式包成品 APK 二次验尸（护栏 5 / 安全红线）
// 强断言正式发布 APK 的 AndroidManifest.xml 与 classes*.dex 绝不含 DevBridgeProvider / ha.chi.neo.devbridge / ha.chi.codnexture.devbridge / DEV_BRIDGE / sharedUserId
// 用法：node scripts/verify-apk-no-devbridge.mjs <apkPath> [aapt2Bin]
import fs from "node:fs";
import zlib from "node:zlib";
import { spawnSync } from "node:child_process";

const args = process.argv.slice(2);
const flags = args.filter((a) => a.startsWith("--"));
if (flags.length > 0) {
  console.error("✗ verify-apk-no-devbridge: P4 单 APK 不支持参数 " + flags.join(", "));
  process.exit(1);
}
const pos = args.filter((a) => !a.startsWith("--"));
const apkPath = pos[0];
const aapt2Bin = pos[1] || "aapt2";

if (!apkPath || !fs.existsSync(apkPath)) {
  console.error("✗ verify-apk-no-devbridge: 找不到 APK：" + (apkPath || "(空)"));
  process.exit(1);
}

/** 读取 ZIP 中央目录并解压指定条目（零外部依赖，兼容 Android APK） */
function readApkEntries(buf) {
  let eocd = buf.length - 22;
  while (eocd >= 0 && buf.readUInt32LE(eocd) !== 0x06054b50) eocd--;
  if (eocd < 0) throw new Error("无效 APK（找不到 ZIP EOCD）");
  const count = buf.readUInt16LE(eocd + 10);
  const cdOff = buf.readUInt32LE(eocd + 16);
  const out = new Map();
  let p = cdOff;
  for (let i = 0; i < count; i++) {
    if (buf.readUInt32LE(p) !== 0x02014b50) throw new Error("ZIP 中央目录损坏");
    const method = buf.readUInt16LE(p + 10);
    const compSize = buf.readUInt32LE(p + 20);
    const nameLen = buf.readUInt16LE(p + 28);
    const extraLen = buf.readUInt16LE(p + 30);
    const commentLen = buf.readUInt16LE(p + 32);
    const localOff = buf.readUInt32LE(p + 42);
    const name = buf.toString("utf8", p + 46, p + 46 + nameLen);
    p += 46 + nameLen + extraLen + commentLen;
    if (name !== "AndroidManifest.xml" && !/^classes\d*\.dex$/.test(name)) continue;
    const lNameLen = buf.readUInt16LE(localOff + 26);
    const lExtraLen = buf.readUInt16LE(localOff + 28);
    const dataStart = localOff + 30 + lNameLen + lExtraLen;
    const raw = buf.subarray(dataStart, dataStart + compSize);
    let data;
    if (method === 0) data = raw;
    else if (method === 8) data = zlib.inflateRawSync(raw);
    else throw new Error(`不支持的 ZIP 压缩方式 ${method}（${name}）`);
    out.set(name, data);
  }
  return out;
}

function containsNeedle(buf, needle) {
  if (buf.includes(Buffer.from(needle, "utf8"))) return true;
  if (buf.includes(Buffer.from(needle, "utf16le"))) return true;
  return false;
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

function readDexStrings(dexBuf) {
  if (dexBuf.length < 0x70 || dexBuf.subarray(0, 4).toString("ascii") !== "dex\n") {
    throw new Error("无效 DEX 文件头");
  }
  const stringIdsSize = dexBuf.readUInt32LE(0x38);
  const stringIdsOff = dexBuf.readUInt32LE(0x3c);
  if (stringIdsSize > 0 && (stringIdsOff < 0x70 || stringIdsOff + stringIdsSize * 4 > dexBuf.length)) {
    throw new Error(`DEX string_ids 表越界: off=0x${stringIdsOff.toString(16)} size=${stringIdsSize}`);
  }
  const out = [];
  for (let i = 0; i < stringIdsSize; i++) {
    const stringDataOff = dexBuf.readUInt32LE(stringIdsOff + i * 4);
    if (stringDataOff >= dexBuf.length) {
      throw new Error(`DEX string_data_off[${i}] 越界: 0x${stringDataOff.toString(16)}`);
    }
    const { nextOff } = readUleb128(dexBuf, stringDataOff);
    const nul = dexBuf.indexOf(0, nextOff);
    if (nul < 0) throw new Error(`DEX 字符串[${i}] 缺少 0x00 终止符`);
    let hasNonAscii = false;
    for (let p = nextOff; p < nul; p++) {
      if (dexBuf[p] >= 0x80) {
        hasNonAscii = true;
        break;
      }
    }
    out.push(hasNonAscii ? decodeMutf8Slice(dexBuf, nextOff, nul) : dexBuf.toString("utf8", nextOff, nul));
  }
  return out;
}

const BENIGN_DEV_BRIDGE_DEX_STRINGS = new Set([
  "WITH_DEV_BRIDGE",
  "CCAPP_WITH_DEV_BRIDGE",
]);

const apkBuf = fs.readFileSync(apkPath);
const entries = readApkEntries(apkBuf);
const manifest = entries.get("AndroidManifest.xml");
if (!manifest) {
  console.error("✗ APK 缺少 AndroidManifest.xml：" + apkPath);
  process.exit(1);
}
const dexNames = [...entries.keys()].filter((n) => /^classes\d*\.dex$/.test(n)).sort();
if (dexNames.length === 0) {
  console.error("✗ APK 缺少 classes.dex：" + apkPath);
  process.exit(1);
}

const findings = [];

// 1. 二进制 AndroidManifest.xml 扫描（同时扫 UTF-8 与 UTF-16LE 字符串池）
const manifestBanned = [
  "DevBridgeProvider",
  "ha.chi.neo.devbridge",
  "ha.chi.neo.permission.DEV_BRIDGE",
  "ha.chi.codnexture.devbridge",
  "ha.chi.codnexture.permission.DEV_BRIDGE",
  "DEV_BRIDGE",
  "sharedUserId",
];
for (const token of manifestBanned) {
  if (containsNeedle(manifest, token)) {
    findings.push(`AndroidManifest.xml 二进制检出违禁标识: ${token}`);
  }
}

// 2. 若本机或 CI 存在 aapt2，再做一次解码态 xmlstrings/xmltree 复核
const dump = spawnSync(aapt2Bin, ["dump", "xmlstrings", apkPath, "--file", "AndroidManifest.xml"], { encoding: "utf8" });
if (dump.status === 0) {
  for (const token of manifestBanned) {
    if (dump.stdout.includes(token)) {
      findings.push(`aapt2 xmlstrings 检出违禁标识: ${token}`);
    }
  }
} else {
  const tree = spawnSync(aapt2Bin, ["dump", "xmltree", apkPath, "--file", "AndroidManifest.xml"], { encoding: "utf8" });
  if (tree.status === 0) {
    for (const token of manifestBanned) {
      if (tree.stdout.includes(token)) {
        findings.push(`aapt2 xmltree 检出违禁标识: ${token}`);
      }
    }
  }
}

// 3. classes*.dex 二进制字节码验尸
const dexBanned = [
  "Lha/chi/neo/DevBridgeProvider;",
  "DevBridgeProvider",
  "ha.chi.neo.devbridge",
  "ha.chi.codnexture.devbridge",
  "DEV_BRIDGE",
];
for (const dexName of dexNames) {
  const dexBuf = entries.get(dexName);
  for (const token of dexBanned) {
    if (token === "DEV_BRIDGE") continue; // DEV_BRIDGE 走 string_ids 精确全串比对，放行 AppConfig/Env 历史常量名
    if (dexBuf.includes(Buffer.from(token, "utf8"))) {
      findings.push(`${dexName} 检出违禁类/字符串: ${token}`);
    }
  }
  try {
    for (const s of readDexStrings(dexBuf)) {
      if (s.includes("DEV_BRIDGE") && !BENIGN_DEV_BRIDGE_DEX_STRINGS.has(s)) {
        findings.push(`${dexName} 检出违禁 DEX 字符串: ${s}`);
      }
    }
  } catch (e) {
    findings.push(`${dexName} string_ids 解析失败: ${e.message}`);
  }
}

if (findings.length) {
  console.error(`✗ APK 产物验尸失败（${apkPath}）：`);
  for (const f of findings) console.error("  - " + f);
  process.exit(1);
}
console.log(`✓ APK 产物验尸通过（${apkPath} · Manifest + ${dexNames.length} 个 dex 均无 DevBridgeProvider）`);
