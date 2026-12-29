// ─────────────────────────────────────────────────────────────────────
//  transcript-locator.mjs —— 会话 JSONL 按顶层事件 UUID 定位与行首校验（L1）
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";

/** 解析整行 JSON 并严格校验顶层 ev.uuid === uuid，防止工具参数等嵌套 "uuid" 字段假命中（R2-M03）。 */
export function lineHasTopLevelUuid(rawLine, uuid) {
  if (!rawLine || !uuid) return false;
  const trimmed = rawLine.trim();
  if (!trimmed || trimmed[0] !== "{") return false;
  try {
    const ev = JSON.parse(trimmed);
    return Boolean(ev && typeof ev === "object" && ev.uuid === uuid);
  } catch {
    return false;
  }
}

/** 找顶层 ev.uuid === uuid 的那一行的起点（偏移失效时的兜底）。找不到返回 -1。
 *  start：从这个行首往后找；若 start 落在行中则先回退到真实行首，绝不把行中偏移误当行首返回。
 *  opts.fh：调用方已打开的只读 FileHandle，传入后全程复用该句柄读取且不关闭（R3-H05）。 */
export async function findLineOffset(file, uuid, start = 0, opts = null) {
  if (!uuid || typeof uuid !== "string") return -1;
  const needle = Buffer.from(`"uuid":"${uuid}"`), CH = 4 << 20;
  const externalFh = opts && typeof opts === "object" && opts.fh ? opts.fh : null;
  const fh = externalFh || await fs.promises.open(file, "r");
  try {
    const size = (await fh.stat()).size;
    let pos = Math.max(0, Math.min(Number(start) || 0, size));
    if (pos > 0) {
      const prev = Buffer.alloc(1); await fh.read(prev, 0, 1, pos - 1);
      if (prev[0] !== 10) {
        for (let back = pos; back > 0;) {
          const step = Math.min(64 << 10, back), b = Buffer.alloc(step);
          await fh.read(b, 0, step, back - step);
          const nl = b.lastIndexOf(10);
          if (nl >= 0) { pos = back - step + nl + 1; break; }
          back -= step; if (back === 0) pos = 0;
        }
      }
    }
    const startPos = pos;
    let carry = Buffer.alloc(0), base = pos;
    while (pos < size) {
      const chunk = Buffer.alloc(Math.min(CH, size - pos)); await fh.read(chunk, 0, chunk.length, pos);
      pos += chunk.length;
      const data = carry.length ? Buffer.concat([carry, chunk]) : chunk;
      let searchFrom = 0;
      let hit = data.indexOf(needle, searchFrom);
      while (hit >= 0) {
        const ls = data.lastIndexOf(10, hit) + 1;
        let le = data.indexOf(10, hit);
        if (le === -1) {
          if (pos >= size) le = data.length;
          else { searchFrom = ls; break; }
        }
        if (lineHasTopLevelUuid(data.toString("utf8", ls, le), uuid)) return base + ls;
        searchFrom = le + 1;
        hit = searchFrom < data.length ? data.indexOf(needle, searchFrom) : -1;
      }
      let keep = hit >= 0 ? searchFrom : Math.max(searchFrom, data.lastIndexOf(10) + 1);
      keep = Math.min(keep, data.length);
      if (data.length - keep > 64 << 20) keep = data.length;
      base += keep; carry = Buffer.from(data.subarray(keep));
    }
    return await findLineLoose(fh, size, uuid, startPos);
  } finally { if (!externalFh) await fh.close(); }
}

/** 慢路：兼容冒号后带空格（"uuid": "…"）的外部 JSONL；仍经 JSON.parse 校验顶层 ev.uuid === uuid。 */
async function findLineLoose(fh, size, uuid, pos) {
  if (!/^[\w-]{1,100}$/.test(uuid)) return -1;
  const CH = 4 << 20, val = Buffer.from(uuid), key = new RegExp(`"uuid"\\s*:\\s*"${uuid}"`);
  let carry = Buffer.alloc(0), base = pos;
  while (pos < size) {
    const chunk = Buffer.alloc(Math.min(CH, size - pos)); await fh.read(chunk, 0, chunk.length, pos);
    pos += chunk.length;
    const data = carry.length ? Buffer.concat([carry, chunk]) : chunk;
    let st = 0, hit = data.indexOf(val);
    while (hit >= 0) {
      st = data.lastIndexOf(10, hit) + 1;
      let nl = data.indexOf(10, hit);
      if (nl === -1) { if (pos >= size) nl = data.length; else break; }
      const raw = data.toString("utf8", st, nl);
      if (key.test(raw) && lineHasTopLevelUuid(raw, uuid)) return base + st;
      st = nl + 1; hit = st < data.length ? data.indexOf(val, st) : -1;
    }
    if (hit < 0) st = Math.max(st, data.lastIndexOf(10) + 1);
    st = Math.min(st, data.length);
    if (data.length - st > 64 << 20) st = data.length;
    base += st; carry = Buffer.from(data.subarray(st));
  }
  return -1;
}

/** 偏移 off 是否是某行的真实行首，且该行 JSON 顶层 ev.uuid === uuid（支持复用外部只读 fh）。 */
export async function lineHas(file, off, uuid, opts = null) {
  if (!uuid || typeof uuid !== "string") return false;
  const externalFh = opts && typeof opts === "object" && opts.fh ? opts.fh : null;
  const fh = externalFh || await fs.promises.open(file, "r");
  try {
    if (off > 0) { const p = Buffer.alloc(1); await fh.read(p, 0, 1, off - 1); if (p[0] !== 10) return false; }
    const needle = `"uuid":"${uuid}"`, CH = 256 << 10;
    const chunks = [];
    let pos = off, totalLen = 0;
    while (totalLen < 64 << 20) {
      const b = Buffer.alloc(CH); const { bytesRead } = await fh.read(b, 0, CH, pos);
      if (!bytesRead) break;
      const slice = b.subarray(0, bytesRead);
      const nl = slice.indexOf(10);
      const seg = nl >= 0 ? slice.subarray(0, nl) : slice;
      if (seg.length) { chunks.push(seg); totalLen += seg.length; }
      if (nl >= 0) break;
      pos += bytesRead;
    }
    const line = chunks.length === 1 ? chunks[0] : Buffer.concat(chunks, totalLen);
    const raw = line.toString("utf8");
    const maybe = line.includes(needle) || (/^[\w-]{1,100}$/.test(uuid) && new RegExp(`"uuid"\\s*:\\s*"${uuid}"`).test(raw));
    return maybe && lineHasTopLevelUuid(raw, uuid);
  } catch { return false; } finally { if (!externalFh) await fh.close(); }
}
