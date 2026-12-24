// ─────────────────────────────────────────────────────────────────────
//  native-highlight.mjs —— 原生代码块语法高亮独立叶模块
//
//  单写边界：独占 vendor/hljs 沙箱实例、分档高亮预算、400 KiB LRU 缓存
//  与同步延迟区间（withDeferredHighlight / gatedHighlightCode）。
//  不导入宿主 native.mjs，不向 ui-blocks.js 沙箱暴露任何文件访问能力。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { PATHS, log } from "./config.mjs";
import { APP } from "./appfiles.mjs";

const HL_STREAM_MAX_CHARS = 2048;
const HL_STREAM_MAX_LINES = 40;
const HL_FINAL_MAX_CHARS = 48 * 1024;
const HL_FINAL_MAX_LINES = 600;
const HL_CACHE_MAX_BYTES = 400 * 1024;

const HL_CACHE = new Map();
let hlCacheBytes = 0;

function loadHljs() {
  try {
    let code = null;
    if (APP) {
      const buf = APP.code("web/vendor/hljs/highlight.min.js");
      if (buf) code = buf.toString("utf8");
    } else {
      const f = path.join(PATHS.web, "vendor", "hljs", "highlight.min.js");
      if (fs.existsSync(f)) code = fs.readFileSync(f, "utf8");
    }
    if (!code) return null;
    const ctx = Object.create(null);
    ctx.self = ctx;
    ctx.window = ctx;
    ctx.globalThis = ctx;
    vm.runInNewContext(code, ctx, { timeout: 2000, filename: "highlight.min.js" });
    return ctx.hljs && typeof ctx.hljs.highlight === "function" ? ctx.hljs : null;
  } catch (e) {
    log("[native] 加载 vendor/hljs 失败：" + (e?.message || e));
    return null;
  }
}

const HLJS = loadHljs();

function countLinesBounded(str, limit) {
  let lines = 1, at = -1;
  while ((at = str.indexOf("\n", at + 1)) >= 0) {
    if (++lines > limit) return lines;
  }
  return lines;
}

function normalizeHlClass(raw) {
  const s = String(raw || "");
  if (s.includes("comment") || s.includes("quote")) return "comment";
  if (s.includes("string") || s.includes("regexp") || s.includes("template")) return "string";
  if (s.includes("number")) return "number";
  if (s.includes("keyword") || s.includes("selector-tag")) return "keyword";
  if (s.includes("literal")) return "literal";
  if (s.includes("built_in") || s.includes("builtin")) return "built_in";
  if (s.includes("type") || s.includes("class")) return "type";
  if (s.includes("title") || s.includes("function") || s.includes("section")) return "title";
  if (s.includes("attr") || s.includes("property") || s.includes("tag") || s.includes("name")) return "attr";
  if (s.includes("meta") || s.includes("doctag")) return "meta";
  if (s.includes("addition")) return "addition";
  if (s.includes("deletion")) return "deletion";
  if (s.includes("variable") || s.includes("params")) return "variable";
  if (s.includes("operator") || s.includes("symbol")) return "operator";
  if (s.includes("punctuation")) return "punctuation";
  return "";
}

/** 将 hljs 输出的极简 HTML 线性扫描为 UTF-16 span 数组 [{ s, e, c }] */
export function hljsHtmlToTokens(html) {
  const s = String(html || "");
  const out = [];
  const stack = [];
  let i = 0, n = s.length, pos = 0;

  while (i < n) {
    if (s[i] === "<") {
      const gt = s.indexOf(">", i + 1);
      if (gt < 0) break;
      const tag = s.slice(i + 1, gt);
      if (tag.startsWith("/")) {
        if (stack.length) stack.pop();
      } else if (tag.startsWith("span")) {
        const m = /class="([^"]+)"/.exec(tag);
        stack.push(m ? normalizeHlClass(m[1]) : "");
      }
      i = gt + 1;
      continue;
    }
    const startPos = pos;
    while (i < n && s[i] !== "<") {
      if (s[i] === "&") {
        const semi = s.indexOf(";", i + 1);
        if (semi > i && semi - i <= 8) {
          const ent = s.slice(i + 1, semi);
          if (ent === "lt" || ent === "gt" || ent === "amp" || ent === "quot" || ent === "#x27" || ent === "#39") {
            pos += 1;
            i = semi + 1;
            continue;
          }
          if (ent.startsWith("#x")) {
            const cp = parseInt(ent.slice(2), 16);
            if (Number.isFinite(cp) && cp >= 0) {
              pos += cp > 0xffff ? 2 : 1;
              i = semi + 1;
              continue;
            }
          } else if (ent.startsWith("#")) {
            const cp = parseInt(ent.slice(1), 10);
            if (Number.isFinite(cp) && cp >= 0) {
              pos += cp > 0xffff ? 2 : 1;
              i = semi + 1;
              continue;
            }
          }
        }
      }
      pos += 1;
      i += 1;
    }
    const cls = stack.length ? stack[stack.length - 1] : "";
    if (cls && pos > startPos) {
      const prev = out.length ? out[out.length - 1] : null;
      if (prev && prev.c === cls && prev.e === startPos) prev.e = pos;
      else out.push({ s: startPos, e: pos, c: cls });
    }
  }
  return out;
}

function hlCachePut(key, tokens) {
  const bytes = key.length * 2 + tokens.length * 32 + 64;
  if (bytes > HL_CACHE_MAX_BYTES / 4) return tokens;
  if (HL_CACHE.has(key)) {
    hlCacheBytes -= HL_CACHE.get(key).bytes;
    HL_CACHE.delete(key);
  }
  while (hlCacheBytes + bytes > HL_CACHE_MAX_BYTES && HL_CACHE.size) {
    const oldestKey = HL_CACHE.keys().next().value;
    hlCacheBytes -= HL_CACHE.get(oldestKey).bytes;
    HL_CACHE.delete(oldestKey);
  }
  HL_CACHE.set(key, { tokens, bytes });
  hlCacheBytes += bytes;
  return tokens;
}

export function highlightCode(lang, code, streaming = false) {
  if (!HLJS || typeof lang !== "string" || !lang || typeof code !== "string" || !code) return [];
  const normLang = lang.trim().toLowerCase();
  const maxChars = streaming ? HL_STREAM_MAX_CHARS : HL_FINAL_MAX_CHARS;
  const maxLines = streaming ? HL_STREAM_MAX_LINES : HL_FINAL_MAX_LINES;
  if (code.length > maxChars || countLinesBounded(code, maxLines) > maxLines) return [];
  if (!HLJS.getLanguage(normLang)) return [];

  if (!streaming) {
    const key = normLang + "\0" + code;
    const hit = HL_CACHE.get(key);
    if (hit) {
      HL_CACHE.delete(key);
      HL_CACHE.set(key, hit);
      return hit.tokens;
    }
    try {
      const html = HLJS.highlight(code, { language: normLang, ignoreIllegals: true }).value;
      return hlCachePut(key, hljsHtmlToTokens(html));
    } catch { return []; }
  }
  try {
    const html = HLJS.highlight(code, { language: normLang, ignoreIllegals: true }).value;
    return hljsHtmlToTokens(html);
  } catch { return []; }
}

let activeHighlightCode = highlightCode;
let deferHighlightDepth = 0;

/** 注入给 ui-blocks.js 沙箱的受门控高亮回调：同步延迟区间内返回空数组，区外走 activeHighlightCode */
export function gatedHighlightCode(lang, code, streaming = false) {
  if (deferHighlightDepth > 0) return [];
  return activeHighlightCode(lang, code, streaming);
}

/** 同步延迟区间：仅覆盖同步排版转换并用 finally 立即复位，绝不跨越 await */
export function withDeferredHighlight(fn) {
  deferHighlightDepth++;
  try {
    return fn();
  } finally {
    deferHighlightDepth--;
  }
}

/** 切片后就地补色：仅对最终返回页内且尚未高亮的代码块按定稿预算执行高亮 */
export function highlightCodeBlocksInPlace(blocks) {
  if (!Array.isArray(blocks) || typeof activeHighlightCode !== "function") return;
  for (const b of blocks) {
    if (!b || b.type !== "code" || !b.lang || !b.code) continue;
    if (Array.isArray(b.tokens) && b.tokens.length > 0) continue;
    try {
      const res = activeHighlightCode(b.lang, b.code, false);
      if (Array.isArray(res)) b.tokens = res;
    } catch { /* 沙箱高亮失败退回素颜 */ }
  }
}

/** 测试辅助：替换高亮函数 / 观测 HL_CACHE / 复位高亮缓存与延迟深度 */
export function _setHighlightCodeForTest(fn) {
  activeHighlightCode = typeof fn === "function" ? fn : highlightCode;
}

export function _getHlCacheKeysForTest() {
  return [...HL_CACHE.keys()];
}

export function _resetHighlightForTest() {
  HL_CACHE.clear();
  hlCacheBytes = 0;
  activeHighlightCode = highlightCode;
  deferHighlightDepth = 0;
}
