// ui-blocks.js —— 纯函数原生排版与增量块引擎（Classic Script，禁 ESM import/export，运行于 50ms vm 无权限沙箱）
// 沙箱入参：{ exports, highlightCode, defaultAssistantName? }，零模块级可变全局状态。
// 三条写边界：itemsToBlocks（历史页）| createLiveTurnState/reduceLiveEvent（活轮次归约）| applyNativePatch（纯文档补丁）
"use strict";

// ── 1. 纯解析与块构造（路径链接 / LaTeX / 行内 Markdown / 流式稳尾 / 段落合并 / 块工厂）──
var SCHEMA_VERSION = 1;

var LATEX_MAP = {
  "\\alpha": "α", "\\beta": "β", "\\gamma": "γ", "\\delta": "δ", "\\epsilon": "ε",
  "\\varepsilon": "ε", "\\zeta": "ζ", "\\eta": "η", "\\theta": "θ", "\\iota": "ι",
  "\\kappa": "κ", "\\lambda": "λ", "\\mu": "μ", "\\nu": "ν", "\\xi": "ξ",
  "\\pi": "π", "\\rho": "ρ", "\\sigma": "σ", "\\tau": "τ", "\\upsilon": "υ",
  "\\phi": "φ", "\\varphi": "φ", "\\chi": "χ", "\\psi": "ψ", "\\omega": "ω",
  "\\Gamma": "Γ", "\\Delta": "Δ", "\\Theta": "Θ", "\\Lambda": "Λ", "\\Xi": "Ξ",
  "\\Pi": "Π", "\\Sigma": "Σ", "\\Phi": "Φ", "\\Psi": "Ψ", "\\Omega": "Ω",
  "\\le": "≤", "\\leq": "≤", "\\ge": "≥", "\\geq": "≥", "\\ne": "≠", "\\neq": "≠",
  "\\approx": "≈", "\\equiv": "≡", "\\sim": "∼", "\\propto": "∝", "\\pm": "±",
  "\\mp": "∓", "\\times": "×", "\\div": "÷", "\\cdot": "·", "\\circ": "∘",
  "\\infty": "∞", "\\partial": "∂", "\\nabla": "∇", "\\forall": "∀", "\\exists": "∃",
  "\\in": "∈", "\\notin": "∉", "\\subset": "⊂", "\\subseteq": "⊆", "\\supset": "⊃",
  "\\supseteq": "⊇", "\\cup": "∪", "\\cap": "∩", "\\emptyset": "∅", "\\varnothing": "∅",
  "\\to": "→", "\\rightarrow": "→", "\\leftarrow": "←", "\\leftrightarrow": "↔",
  "\\Rightarrow": "⇒", "\\Leftarrow": "⇐", "\\Leftrightarrow": "⇔", "\\mapsto": "↦",
  "\\sum": "∑", "\\prod": "∏", "\\int": "∫", "\\iint": "∬", "\\iiint": "∭",
  "\\oint": "∮", "\\sqrt": "√", "\\ldots": "…", "\\cdots": "⋯", "\\dots": "…",
  "\\langle": "⟨", "\\rangle": "⟩", "\\degree": "°", "\\prime": "′", "\\,": " ", "\\;": " ", "\\quad": "  "
};

var SUP_MAP = {
  "0": "⁰", "1": "¹", "2": "²", "3": "³", "4": "⁴", "5": "⁵", "6": "⁶", "7": "⁷", "8": "⁸", "9": "⁹",
  "+": "⁺", "-": "⁻", "=": "⁼", "(": "⁽", ")": "⁾", "n": "ⁿ", "i": "ⁱ", "x": "ˣ", "y": "ʸ", "k": "ᵏ", "t": "ᵗ"
};

var SUB_MAP = {
  "0": "₀", "1": "₁", "2": "₂", "3": "₃", "4": "₄", "5": "₅", "6": "₆", "7": "₇", "8": "₈", "9": "₉",
  "+": "₊", "-": "₋", "=": "₌", "(": "₍", ")": "₎", "a": "ₐ", "e": "ₑ", "h": "ₕ", "i": "ᵢ",
  "j": "ⱼ", "k": "ₖ", "l": "ₗ", "m": "ₘ", "n": "ₙ", "o": "ₒ", "p": "ₚ", "r": "ᵣ", "s": "ₛ",
  "t": "ₜ", "u": "ᵤ", "v": "ᵥ", "x": "ₓ"
};

var IMG_EXT_RE = /\.(png|jpe?g|jfif|gif|webp|bmp|avif|heic|heif|hif)$/i;
var LOCAL_IMG_LINE_RE = /^(\/(?:[\w.\-+()\u4e00-\u9fff][\w.\-+() \u4e00-\u9fff]*\/)*[\w.\-+()\u4e00-\u9fff][\w.\-+() \u4e00-\u9fff]*\.(?:png|jpe?g|jfif|gif|webp|bmp|avif|heic|heif|hif))$/i;
var MD_IMG_LINE_RE = /^!\[([^\]]*)\]\((?:<([^><\r\n]+)>|((?:[^()"\r\n\s]|(?:\([^()"\r\n]*\))| (?![ "]))+))(?:\s+"[^"\r\n]*")?\)$/;
var SAFE_URL_RE = /^(?:https?:\/\/|mailto:|file:\/\/|\/)/i;
var BIG_HEAD = "[附件：/";
var BIG_TAIL = "，文件较大没有直接读入，需要时按路径读取]";
var PCH = "\\w.\\-+@%~=#?&" + String.fromCharCode(0x4e00) + "-" + String.fromCharCode(0x9fff)
  + String.fromCodePoint(0x1f300) + "-" + String.fromCodePoint(0x1faff)
  + String.fromCodePoint(0x200d) + String.fromCodePoint(0xfe0f)
  + String.fromCodePoint(0x1f3fb) + "-" + String.fromCodePoint(0x1f3ff);
var PCHS = PCH + " ";
var PATH_RE = new RegExp("(^|[\\s(（【「《\\[:：,，、;'\"`“‘])((?:\\/storage|\\/sdcard|\\/data|\\/mnt)(?:\\/[" + PCH + "]+)+\\/?)(:\\d+(?::\\d+)?)?", "gu");
var PATH_SPACE_RE = new RegExp("(^|[\\s(（【「《\\[:：,，、;'\"`“‘])((?:\\/storage|\\/sdcard|\\/data|\\/mnt)(?:\\/[" + PCHS + "]+(?<! ))*\\/[" + PCHS + "]+?\\.[A-Za-z0-9]{1,8})(:\\d+(?::\\d+)?)?(?=$|[\\s)）】」》\\]:：,，、;'\"*”’。！？!?&]|\\.(?=$|[\\s)）】」》\\]'\"”’]))", "gu");
var FILE_URL_RE = /(^|[\s(（【「《\[:：,，、;'"`“‘*])file:\/\/(?:localhost)?(\/[^\s<>"'`）)】」》\]}”’！？，。；、\u0000]+)/g;
var WROTE_RE = /(^|[\s(（【「《\[:：,，、;'"*“‘])((?:\.\/)?[\w.\-\u4e00-\u9fff]+(?:\/[\w.\-\u4e00-\u9fff]+)*\.[A-Za-z0-9]{1,8})(:\d+(?::\d+)?)?(?=$|[\s)）】」》\]:：,，、;'"*”’。！？!?&]|\.(?:$|\s))/g;
var WROTE_TOOL_RE = /^(Write|Edit|MultiEdit|NotebookEdit|ApplyPatch|apply_patch|FileChange|file_change|write_file|edit_file|replace_file_content|multi_replace_file_content|write file|edit file|replace file)$/i;
var CODE_PATH_RE = /^((?:\/storage|\/sdcard|\/data|\/mnt)\/[^\n\r]+)$/;
var CODE_PATH_REJECT_RE = /(?:[\u0000-\u001f|;<>$`"]|&&|\|\||\s(?:--?[A-Za-z0-9]|--(?:\s|$)|\/|&(?:\s|$)|'|[^\s/]*=))/;
var CODE_FILE_URL_RE = /^file:\/\/(?:localhost)?(\/[^\s<>"'\n]+)$/;
var CODE_WROTE_RE = /^((?:\.\/)?[\w.\-\u4e00-\u9fff]+(?:\/[\w.\-\u4e00-\u9fff]+)*\.[A-Za-z0-9]{1,8})(:\d+(?::\d+)?)?$/;

function decodeFileUrlTarget(raw) {
  if (!raw || String(raw).indexOf("\u0000") >= 0) return null;
  var p;
  try { p = decodeURIComponent(String(raw)); } catch (_e) { return null; }
  return (!/^\/[^/]/.test(p) || /["'<>&`\u0000-\u001f]/.test(p)) ? null : p;
}

function noteWrote(wroteMap, name, input) {
  if (!wroteMap || !input || typeof input !== "object") return;
  var raw = displayToolName(name, input);
  var norm = String(raw || "").trim().replace(/^run\s+/i, "").replace(/\s*\([^)]+\)$/, "").trim();
  if (!WROTE_TOOL_RE.test(norm)) return;
  function addP(p) {
    if (typeof p !== "string" || p.charAt(0) !== "/" || /["'<>&`\u0000-\u001f]/.test(p)) return;
    var parts = p.split("/").filter(Boolean);
    for (var i = parts.length - 1; i >= Math.max(1, parts.length - 4); i--) {
      var k = parts.slice(i).join("/");
      wroteMap[k] = (Object.prototype.hasOwnProperty.call(wroteMap, k) && wroteMap[k] !== p) ? null : p;
    }
  }
  addP(input.file_path || input.notebook_path || input.Path || input.TargetFile || input.AbsolutePath || input.path);
  if (Array.isArray(input.files)) { for (var fi = 0; fi < input.files.length; fi++) addP(input.files[fi]); }
  if (Array.isArray(input.changes)) {
    for (var ci = 0; ci < input.changes.length; ci++) {
      var ch = input.changes[ci];
      addP(ch && typeof ch === "object" ? (ch.path || ch.filePath) : ch);
    }
  }
}

function wroteOf(wroteMap, key) {
  if (!wroteMap) return null;
  var k = String(key || "").replace(/^\.\//, "");
  if (!k || !Object.prototype.hasOwnProperty.call(wroteMap, k)) return null;
  var v = wroteMap[k];
  return typeof v === "string" && v ? v : null;
}

function scanPlainPathLinks(seg, wroteMap) {
  if (!seg || seg.length > MAX_INLINE_LEN) return [];
  var hasRoot = seg.indexOf("/storage/") >= 0 || seg.indexOf("/sdcard/") >= 0
    || seg.indexOf("/data/") >= 0 || seg.indexOf("/mnt/") >= 0;
  var hasFile = seg.indexOf("file://") >= 0;
  var hasWrote = !!(wroteMap && seg.indexOf(".") >= 0);
  if (!hasRoot && !hasFile && !hasWrote) return [];

  var hits = [];
  function overlaps(a, b) {
    for (var hi = 0; hi < hits.length; hi++) {
      if (a < hits[hi].e && b > hits[hi].s) return true;
    }
    return false;
  }
  function addHit(s, e, a) {
    if (e > s && a && !overlaps(s, e)) hits.push({ s: s, e: e, a: a });
  }

  var m;
  if (hasFile) {
    FILE_URL_RE.lastIndex = 0;
    while ((m = FILE_URL_RE.exec(seg)) !== null) {
      var rawU = m[2];
      var tailF = (rawU.match(/[.,;:*]+$/) || [""])[0];
      var body = rawU.slice(0, rawU.length - tailF.length);
      var dec = decodeFileUrlTarget(body);
      if (dec) {
        addHit(m.index + m[1].length, m.index + m[0].length - tailF.length, dec);
      }
    }
  }
  if (hasRoot && seg.indexOf(" ") >= 0 && seg.indexOf(".") >= 0) {
    PATH_SPACE_RE.lastIndex = 0;
    while ((m = PATH_SPACE_RE.exec(seg)) !== null) {
      var ps = m[2], ls = m[3] || "";
      var tailS = ls ? "" : (ps.match(/[.]+$/) || [""])[0];
      var cleanS = ps.slice(0, ps.length - tailS.length);
      addHit(m.index + m[1].length, m.index + m[0].length - tailS.length, cleanS + ls);
    }
  }
  if (hasRoot) {
    PATH_RE.lastIndex = 0;
    while ((m = PATH_RE.exec(seg)) !== null) {
      var pr = m[2], lr = m[3] || "";
      var tailR = lr ? "" : (pr.match(/[.]+$/) || [""])[0];
      var cleanR = pr.slice(0, pr.length - tailR.length);
      addHit(m.index + m[1].length, m.index + m[0].length - tailR.length, cleanR + lr);
    }
  }
  if (hasWrote) {
    WROTE_RE.lastIndex = 0;
    while ((m = WROTE_RE.exec(seg)) !== null) {
      var fullW = wroteOf(wroteMap, m[2]);
      if (fullW) {
        addHit(m.index + m[1].length, m.index + m[0].length, fullW + (m[3] || ""));
      }
    }
  }
  if (hits.length > 1) hits.sort(function (a, b) { return a.s - b.s; });
  return hits;
}

function readBraced(s, pos) {
  if (s[pos] !== "{") return null;
  var depth = 0, i = pos;
  while (i < s.length) {
    if (s[i] === "\\" && i + 1 < s.length) { i += 2; continue; }
    if (s[i] === "{") depth++;
    else if (s[i] === "}") {
      depth--;
      if (depth === 0) return { inner: s.slice(pos + 1, i), end: i + 1 };
    }
    i++;
  }
  return null;
}

function mapScript(str, table) {
  var out = "";
  for (var i = 0; i < str.length; i++) {
    var mapped = table[str[i]];
    if (!mapped) return null;
    out += mapped;
  }
  return out;
}

function isComplexMath(tex) {
  var s = String(tex || "");
  if (/\\begin\{/.test(s)) return true;
  if (/\\(?:iint|iiint|iiiint|oint|oiint|substack|overbrace|underbrace|xrightarrow|xleftarrow|stackrel|overset|underset)/.test(s)) return true;
  if (/\\\\/.test(s)) return true;
  // 嵌套分数或超长多行公式视为复杂公式卡片
  var firstFrac = s.indexOf("\\frac");
  if (firstFrac >= 0 && s.indexOf("\\frac", firstFrac + 5) >= 0) return true;
  if (s.split("\n").length > 3) return true;
  return false;
}

var MAX_TEX_DEPTH = 16;
var MAX_TEX_CHARS = 8000;
var MAX_INLINE_DEPTH = 12;
var MAX_INLINE_LEN = 32768;
var MAX_TABLE_COLS = 64;
var MAX_TABLE_CELLS = 4000;
var MAX_COPY_CHARS = 60000;

function pushShiftedSpans(dst, srcSpans, base, clearArg) {
  for (var i = 0; i < srcSpans.length; i++) {
    var sp = srcSpans[i];
    dst.push({ s: base + sp.s, e: base + sp.e, k: sp.k, a: clearArg ? "" : sp.a });
  }
}

/** 将常用 LaTeX 数学表达式转为可读 Unicode + 上下标 span（不经 HTML，带递归深度与长度预算 B5-02） */
function texToUnicodeSpans(tex, depth) {
  var d = depth || 0;
  var src = String(tex || "").trim();
  if (!src) return { text: "", spans: [] };
  if (d > MAX_TEX_DEPTH || src.length > MAX_TEX_CHARS) {
    return { text: src.slice(0, MAX_TEX_CHARS), spans: [] };
  }
  var text = "";
  var spans = [];
  var i = 0;
  while (i < src.length) {
    var ch = src[i];
    if (ch === "\\") {
      if (src.slice(i, i + 5) === "\\frac") {
        var j = i + 5;
        while (j < src.length && src[j] === " ") j++;
        var num = readBraced(src, j);
        if (num) {
          var k = num.end;
          while (k < src.length && src[k] === " ") k++;
          var den = readBraced(src, k);
          if (den) {
            var numRes = texToUnicodeSpans(num.inner, d + 1);
            var denRes = texToUnicodeSpans(den.inner, d + 1);
            var wrapN = numRes.text.length > 1 && /[+\-\s]/.test(numRes.text);
            var wrapD = denRes.text.length > 1 && /[+\-\s]/.test(denRes.text);
            if (wrapN) text += "(";
            var baseN = text.length;
            text += numRes.text;
            pushShiftedSpans(spans, numRes.spans, baseN, false);
            if (wrapN) text += ")";
            text += "/";
            if (wrapD) text += "(";
            var baseD = text.length;
            text += denRes.text;
            pushShiftedSpans(spans, denRes.spans, baseD, false);
            if (wrapD) text += ")";
            i = den.end;
            continue;
          }
        }
      }
      if (src.slice(i, i + 5) === "\\sqrt") {
        var sj = i + 5;
        while (sj < src.length && src[sj] === " ") sj++;
        var rad = readBraced(src, sj);
        if (rad) {
          var radRes = texToUnicodeSpans(rad.inner, d + 1);
          text += "√(";
          var baseR = text.length;
          text += radRes.text;
          pushShiftedSpans(spans, radRes.spans, baseR, false);
          text += ")";
          i = rad.end;
          continue;
        }
      }
      if (src.slice(i, i + 5) === "\\text" || src.slice(i, i + 7) === "\\mathrm" || src.slice(i, i + 7) === "\\mathbf") {
        var cmdLen = src.slice(i, i + 5) === "\\text" ? 5 : 7;
        var tb = readBraced(src, i + cmdLen);
        if (tb) { text += tb.inner; i = tb.end; continue; }
      }
      var m = /^\\[A-Za-z]+|^\\[,;!]/.exec(src.slice(i));
      if (m) {
        var sym = LATEX_MAP[m[0]];
        if (sym !== undefined) { text += sym; i += m[0].length; continue; }
        if (m[0] === "\\left" || m[0] === "\\right") { i += m[0].length; continue; }
        text += m[0].slice(1);
        i += m[0].length;
        continue;
      }
      if (i + 1 < src.length) { text += src[i + 1]; i += 2; continue; }
    }
    if (ch === "^" || ch === "_") {
      var kind = ch === "^" ? "sup" : "sub";
      var tbl = ch === "^" ? SUP_MAP : SUB_MAP;
      var inner = "", nextI = i + 1;
      if (src[i + 1] === "{") {
        var grp = readBraced(src, i + 1);
        if (grp) { inner = grp.inner; nextI = grp.end; }
      } else if (i + 1 < src.length) {
        inner = src[i + 1];
        nextI = i + 2;
      }
      if (inner) {
        var uni = mapScript(inner, tbl);
        if (uni) {
          text += uni;
        } else {
          var subRes = texToUnicodeSpans(inner, d + 1);
          var st = text.length;
          text += subRes.text;
          if (text.length > st) spans.push({ s: st, e: text.length, k: kind, a: "" });
        }
        i = nextI;
        continue;
      }
    }
    if (ch === "{" || ch === "}") { i++; continue; }
    text += ch;
    i++;
  }
  return { text: text.replace(/\s{2,}/g, " ").trim(), spans: spans };
}

/** 单遍线性解析行内 Markdown（粗体/斜体/删除线/行内代码/链接/行内公式），未闭合分隔符缓存负结果防 O(N²)（B5-02） */
function parseInline(raw, depth, wroteMap, inLink) {
  var s = String(raw == null ? "" : raw);
  var d = depth || 0;
  if (d > MAX_INLINE_DEPTH || s.length > MAX_INLINE_LEN) {
    return { text: s, spans: [] };
  }
  var out = "";
  var spans = [];
  var plainBuf = "";
  var i = 0, n = s.length;
  var noMore = { lp: false, br: false, bi: false, b: false };
  var noTickLen = {};
  var badLinkRb = {};

  function flushPlain() {
    if (!plainBuf) return;
    var base = out.length;
    out += plainBuf;
    if (!inLink) {
      var hits = scanPlainPathLinks(plainBuf, wroteMap);
      for (var hi = 0; hi < hits.length; hi++) {
        spans.push({ s: base + hits[hi].s, e: base + hits[hi].e, k: "link", a: hits[hi].a });
      }
    }
    plainBuf = "";
  }

  function appendParsed(inner, kind, arg) {
    flushPlain();
    var start = out.length;
    var sub = parseInline(inner, d + 1, wroteMap, inLink || kind === "link");
    out += sub.text;
    var end = out.length;
    if (end > start) {
      spans.push({ s: start, e: end, k: kind, a: arg || "" });
      pushShiftedSpans(spans, sub.spans, start, false);
    }
  }

  function emitMath(texStr) {
    flushPlain();
    var uni = texToUnicodeSpans(texStr, 0);
    var stM = out.length;
    out += uni.text || texStr;
    if (out.length > stM) {
      spans.push({ s: stM, e: out.length, k: "math", a: texStr });
      pushShiftedSpans(spans, uni.spans, stM, true);
    }
  }

  while (i < n) {
    var c = s[i];

    // 转义字符
    if (c === "\\" && i + 1 < n) {
      var nx = s[i + 1];
      if (nx === "(" && !noMore.lp) {
        var closeParen = s.indexOf("\\)", i + 2);
        if (closeParen < 0) noMore.lp = true;
        else if (closeParen > i + 2) {
          emitMath(s.slice(i + 2, closeParen));
          i = closeParen + 2;
          continue;
        }
      }
      if ("\\`*_{}[]()#+-.!~$|".indexOf(nx) >= 0) {
        plainBuf += nx;
        i += 2;
        continue;
      }
    }

    // 行内代码（支持单/双反引号）
    if (c === "`") {
      var ticks = 1;
      while (i + ticks < n && s[i + ticks] === "`") ticks++;
      if (!noTickLen[ticks]) {
        var delim = s.slice(i, i + ticks);
        var closeTick = s.indexOf(delim, i + ticks);
        if (closeTick < 0) noTickLen[ticks] = true;
        else if (closeTick > i + ticks) {
          flushPlain();
          var codeContent = s.slice(i + ticks, closeTick);
          if (ticks > 1 && codeContent.length >= 2 && codeContent[0] === " " && codeContent[codeContent.length - 1] === " ") {
            codeContent = codeContent.slice(1, -1);
          }
          var stC = out.length;
          out += codeContent;
          if (out.length > stC) {
            if (!inLink) {
              var trimmedCode = codeContent.trim();
              var codeLink = null;
              var mfCode = CODE_FILE_URL_RE.exec(trimmedCode);
              if (mfCode) {
                codeLink = decodeFileUrlTarget(mfCode[1]);
              } else if (CODE_PATH_RE.test(trimmedCode) && !CODE_PATH_REJECT_RE.test(trimmedCode)) {
                codeLink = trimmedCode;
              } else if (wroteMap) {
                var mwCode = CODE_WROTE_RE.exec(trimmedCode);
                if (mwCode) {
                  var fwCode = wroteOf(wroteMap, mwCode[1]);
                  if (fwCode) codeLink = fwCode + (mwCode[2] || "");
                }
              }
              if (codeLink) spans.push({ s: stC, e: out.length, k: "link", a: codeLink });
            }
            spans.push({ s: stC, e: out.length, k: "code", a: "" });
          }
          i = closeTick + ticks;
          continue;
        }
      }
      plainBuf += s.slice(i, i + ticks);
      i += ticks;
      continue;
    }

    // 行内公式 $...$（避开货币 $5 或 $$）
    if (c === "$" && s[i + 1] !== "$" && s[i + 1] !== " " && i + 2 < n) {
      var closeDollar = -1;
      for (var dj = i + 1; dj < n; dj++) {
        if (s[dj] === "\n") break;
        if (s[dj] === "\\" && dj + 1 < n) { dj++; continue; }
        if (s[dj] === "$") {
          if (s[dj - 1] !== " " && s[dj + 1] !== "$") closeDollar = dj;
          break;
        }
      }
      if (closeDollar > i + 1) {
        var tex = s.slice(i + 1, closeDollar);
        // 避免把 "$10 和 $20" 误认成公式（货币判断仅保留在 $...$ 分支）
        if (!/^\d+(?:\.\d+)?(?:\s|$)/.test(tex)) {
          emitMath(tex);
          i = closeDollar + 1;
          continue;
        }
      }
    }

    // 链接 [label](url)（支持 URL 内单层配平圆括号及 <...> 包裹）
    if (c === "[" && !noMore.br) {
      var rb = s.indexOf("]", i + 1);
      if (rb < 0) noMore.br = true;
      else if (rb > i + 1 && s[rb + 1] === "(" && !badLinkRb[rb]) {
        var rp = -1;
        var url = "";
        if (s[rb + 2] === "<") {
          var gt = rb + 3;
          while (gt < n && s[gt] !== ">" && s[gt] !== "\n" && s[gt] !== "\r" && s[gt] !== "\u0000") gt++;
          if (gt > rb + 3 && s[gt] === ">" && s[gt + 1] === ")") {
            rp = gt + 1;
            url = s.slice(rb + 3, gt).trim();
          }
        } else {
          var lj = rb + 2, pDepth = 1;
          while (lj < n) {
            var lc = s[lj];
            if (lc === "\n" || lc === "\r" || lc === "\u0000" || lc === " " || lc === "\t") break;
            if (lc === "(") { pDepth++; if (pDepth > 2) break; }
            else if (lc === ")") { pDepth--; if (pDepth === 0) { rp = lj; break; } }
            lj++;
          }
          if (rp > rb + 2) url = s.slice(rb + 2, rp).trim();
        }
        if (rp < 0) {
          badLinkRb[rb] = true;
        } else if (url) {
          var label = s.slice(i + 1, rb);
          if (SAFE_URL_RE.test(url)) {
            appendParsed(label, "link", url);
            i = rp + 1;
            continue;
          }
        }
      }
    }

    // 粗斜体 ***...***
    if (c === "*" && s[i + 1] === "*" && s[i + 2] === "*" && s[i + 3] !== " " && !noMore.bi) {
      var closeBI = s.indexOf("***", i + 3);
      if (closeBI < 0) noMore.bi = true;
      else if (closeBI > i + 3 && s.indexOf("\n", i + 3) < 0 || (closeBI > i + 3 && s.indexOf("\n", i + 3) > closeBI)) {
        appendParsed(s.slice(i + 3, closeBI), "bold_italic", "");
        i = closeBI + 3;
        continue;
      }
    }

    // 粗体 **...**
    if (c === "*" && s[i + 1] === "*" && s[i + 2] !== " " && s[i + 2] !== "*" && !noMore.b) {
      var closeB = s.indexOf("**", i + 2);
      if (closeB < 0) noMore.b = true;
      else if (closeB > i + 2) {
        var nlB = s.indexOf("\n", i + 2);
        if (nlB < 0 || nlB > closeB) {
          appendParsed(s.slice(i + 2, closeB), "bold", "");
          i = closeB + 2;
          continue;
        }
      }
    }

    // 删除线 ~~...~~
    if (c === "~" && s[i + 1] === "~" && s[i + 2] !== "~") {
      var closeS = s.indexOf("~~", i + 2);
      if (closeS > i + 2) {
        var nlS = s.indexOf("\n", i + 2);
        if (nlS < 0 || nlS > closeS) {
          appendParsed(s.slice(i + 2, closeS), "strike", "");
          i = closeS + 2;
          continue;
        }
      }
    }

    // 斜体 *...*（前后非空白限制，防止乘法 2 * 3 * 4 误伤）
    if (c === "*" && s[i + 1] !== "*" && s[i + 1] !== " ") {
      var prevCh = i > 0 ? s[i - 1] : "";
      if (!prevCh || /[\s(\[{（【《“‘，、。；：！？—·]/.test(prevCh)) {
        var closeI = -1;
        for (var ij = i + 1; ij < n; ij++) {
          if (s[ij] === "\n") break;
          if (s[ij] === "*" && s[ij - 1] !== " " && s[ij - 1] !== "*" && s[ij + 1] !== "*") {
            closeI = ij;
            break;
          }
        }
        if (closeI > i + 1) {
          appendParsed(s.slice(i + 1, closeI), "italic", "");
          i = closeI + 1;
          continue;
        }
      }
    }

    plainBuf += c;
    i++;
  }
  flushPlain();
  return { text: out, spans: spans };
}

function isWs(ch) {
  return ch === " " || ch === "\t" || ch === "\n" || ch === "\r" || ch === "\f" || ch === "\v";
}

/** 复用 02-chat-view.js splitRefs 线性逆向扫描逻辑：提取用户消息末尾 @/路径 与大附件标签 */
function splitUserRefs(text) {
  var s = String(text || "");
  var end = s.length;
  while (end > 0 && isWs(s[end - 1])) end--;
  if (!end) return { body: s, refs: [] };
  var refs = [];
  var best = s.length;
  var bsBefore = function (idx) { var k = 0; for (var i = idx - 1; i >= 0 && s[i] === "\\"; i--) k++; return k; };
  while (end > 0) {
    var cut = -1, item = null;
    if (s[end - 1] === "]" && end >= BIG_HEAD.length + BIG_TAIL.length + 4 && s.slice(end - BIG_TAIL.length, end) === BIG_TAIL) {
      var sizeEnd = end - BIG_TAIL.length;
      var lineStart = s.lastIndexOf("\n", sizeEnd - 1) + 1;
      var sep = s.lastIndexOf(" · ", sizeEnd - 1);
      if (sep >= lineStart + BIG_HEAD.length) {
        var sizePart = s.slice(sep + 3, sizeEnd);
        if (sizePart.length && !/[\n·，\]]/.test(sizePart)) {
          var headPos = s.lastIndexOf(BIG_HEAD, sep - 1);
          if (headPos >= lineStart) {
            cut = headPos;
            item = { p: s.slice(headPos + BIG_HEAD.length - 1, sep), big: true };
          }
        }
      }
    }
    if (!item && s[end - 1] === '"' && bsBefore(end - 1) % 2 === 0) {
      for (var j = end - 2; j >= 1; j--) {
        if (s[j] === '"' && bsBefore(j) % 2 === 0) {
          if (s[j - 1] === "@") {
            cut = j - 1;
            var rawP = s.slice(j + 1, end - 1).replace(/\\(\\|"|n|r|t)/g, function (_, c) {
              return c === "n" ? "\n" : c === "r" ? "\r" : c === "t" ? "\t" : c;
            });
            item = { p: rawP };
          }
          break;
        }
      }
    }
    if (!item) {
      var ws = end;
      while (ws > 0 && !isWs(s[ws - 1])) ws--;
      var at = s.indexOf("@/", ws);
      if (at === ws && end > ws + 2) {
        cut = ws;
        item = { p: s.slice(ws + 1, end) };
      }
    }
    if (!item || cut < 0) break;
    if (cut > 0 && !isWs(s[cut - 1])) break;
    refs.unshift(item);
    best = cut;
    end = cut;
    while (end > 0 && isWs(s[end - 1])) end--;
  }
  return { body: s.slice(0, best).replace(/\s+$/, ""), refs: refs };
}

/**
 * 流式安全冻结边界（复用 02a-md-stream.js safeSplit 语义 + Setext ---/=== 护栏）：
 *  - 围栏代码、公式块、松散列表、多段引用内部不切；
 *  - 表格闭合后可冻；
 *  - 保留最近 1 个已闭合段落（未确认下一行非 Setext ---/=== 时不提前冻），保证流式与定稿全量等价。
 */
function safeSplit(src, from) {
  var s = String(src || "");
  var startFrom = Math.max(0, from || 0);
  var scan = /^[ \t]*```[^\n]*$|^[ \t]*(\$\$|\\\[|\\\])[ \t]*$/gm;
  scan.lastIndex = startFrom;
  var open = null, regionStart = startFrom, candidates = [], m;
  var LI = /^[ \t]*(?:[-*+]|\d+[.)])\s/;
  var IND = /^[ \t]+\S/;
  var BQ = /^[ \t]*>/;
  var TBL = /^[ \t]*\|.*\|[ \t]*$/;

  function lineBefore(pos) {
    var ps = s.lastIndexOf("\n", pos - 1);
    return s.slice(ps + 1, pos);
  }
  function lineAfter(pos) {
    var j = pos;
    while (j < s.length && s[j] === "\n") j++;
    if (j >= s.length) return "";
    var e = s.indexOf("\n", j);
    return s.slice(j, e < 0 ? s.length : e);
  }
  function isUnsafeBreak(pos) {
    var pv = lineBefore(pos);
    var nx = lineAfter(pos);
    if (!nx) return true; // 空行后面还没来内容，不提前切
    if ((LI.test(pv) || IND.test(pv)) && (LI.test(nx) || IND.test(nx))) return true;
    if (BQ.test(pv) && BQ.test(nx)) return true;
    if (TBL.test(pv) && TBL.test(nx)) return true;
    return false;
  }
  function collectBreaks(a, b) {
    var idx = s.indexOf("\n\n", Math.max(a, startFrom));
    while (idx >= 0 && idx < b) {
      if (idx > startFrom && !isUnsafeBreak(idx)) {
        candidates.push(idx + 2); // 冻结到空行之后，保证下一段以行首开始
      }
      idx = s.indexOf("\n\n", idx + 2);
    }
  }

  while ((m = scan.exec(s))) {
    var line = m[0];
    if (/^[ \t]*```/.test(line)) {
      if (open === "math") continue;
      if (open === "code") {
        if (/^[ \t]*```[ \t]*$/.test(line)) { open = null; regionStart = m.index + line.length; }
        continue;
      }
      if (/^[ \t]*```[ \t]*([^\s`]*)(?:[ \t]+.*)?$/.test(line)) { collectBreaks(regionStart, m.index); open = "code"; }
      continue;
    }
    var tok = m[1];
    if (open === "code") continue;
    if (!open) {
      if (tok === "\\]") continue;
      collectBreaks(regionStart, m.index);
      open = "math";
    } else if (tok === "$$" || tok === "\\]") {
      open = null;
      regionStart = m.index + line.length;
    }
  }
  if (!open) collectBreaks(regionStart, s.length);
  if (!candidates.length) return -1;

  // 若末尾处于已闭合围栏/公式/表格且后面已有非空新段，可直接取最后候选；
  // 若末尾段落后面尚未确认是否紧跟 Setext 线，则保留最后 1 段不冻（退回前一个候选）
  var lastCand = candidates[candidates.length - 1];
  var tailAfter = s.slice(lastCand);
  // 只要 tailAfter 里至少已经完整收掉一行非空文字且再跟了换行或已有独立块，前一段绝不可能再被 Setext 回改
  if (tailAfter.indexOf("\n") >= 0) return lastCand;
  // tailAfter 还是单行未换行，可能仍是紧贴上一段的续行或 Setext 线（但中间隔了 \n\n，Setext 只能紧跟无空行）
  // 如果 lastCand 紧前只有一个换行就危险；这里 candidates 均来自 \n\n 之后，所以前一段与 tailAfter 之间已有空行，
  // 仍按规格要求保留最近 1 个已闭合段作为缓冲（仅在 candidates.length >= 2 时冻结到倒数第 2 个，除非刚闭合围栏/表格）
  var beforeBreak = lineBefore(lastCand - 2);
  if (/^[ \t]*```[ \t]*$/.test(beforeBreak) || /^[ \t]*(\$\$|\\\])[ \t]*$/.test(beforeBreak) || TBL.test(beforeBreak)) {
    return lastCand;
  }
  return candidates.length >= 2 ? candidates[candidates.length - 2] : -1;
}

/**
 * 流式尾段排版稳定（仅作用于实时未冻结尾段的中间帧；run_end / finalizeTextSegment 仍按原文全量解析，最终结果不变）：
 *  - 行首只有半截块标记（#、-、1.、>、```lang 未换行等）时先压住这一行，等能判断类型再出，避免"先是普通字再变标题/列表"；
 *  - 表格在分隔行到达前先压住表头行，已成形表格压住未写完的最后一行，避免"先是一串竖线再变表格"；
 *  - 末行未闭合的 **、~~、` 、[链接]( 提前闭合或隐藏，避免"先露星号再消失变粗"导致整行左移重排。
 */
var STREAM_MARKER_ONLY_RE = /^[ \t]*(?:#{1,6}|[-*+]|\d{1,9}[.)]?|>+(?:[ \t]*>)*|[-=_*]{1,2}|\$\$?|\\\[?)[ \t]*$/;
var STREAM_FENCE_RE = /^[ \t]*(`{3,}|~{3,})/;
var STREAM_TBL_ROW_RE = /^[ \t]*\|/;
var STREAM_TBL_SEP_RE = /^[ \t]*\|?[ \t]*:?-{1,}:?[ \t]*(\|[ \t]*:?-*:?[ \t]*)*\|?[ \t]*$/;
var STREAM_URL_PREFIXES = ["https://", "http://", "mailto:", "file://"];

function countPipes(line) {
  var c = 0;
  for (var i = 0; i < line.length; i++) if (line[i] === "|" && line[i - 1] !== "\\") c++;
  return c;
}

function closeStreamInline(line) {
  var stack = [], i = 0, n = line.length;
  while (i < n) {
    var c = line[i];
    if (c === "\\" && i + 1 < n) { i += 2; continue; }
    var top = stack.length ? stack[stack.length - 1] : null;
    if (c === "`") {
      if (top && top.m === "`") stack.pop(); else stack.push({ m: "`", at: i });
      i++; continue;
    }
    if (top && top.m === "`") { i++; continue; }
    if (c === "*" && line[i + 1] === "*") {
      var bi = -1;
      for (var k = stack.length - 1; k >= 0; k--) if (stack[k].m === "**") { bi = k; break; }
      if (bi >= 0) stack.splice(bi); else if (line[i + 2] !== " ") stack.push({ m: "**", at: i });
      i += 2; continue;
    }
    if (c === "~" && line[i + 1] === "~") {
      var si = -1;
      for (var k2 = stack.length - 1; k2 >= 0; k2--) if (stack[k2].m === "~~") { si = k2; break; }
      if (si >= 0) stack.splice(si); else stack.push({ m: "~~", at: i });
      i += 2; continue;
    }
    i++;
  }
  var out = line;
  var topOpen = stack.length ? stack[stack.length - 1] : null;
  if (topOpen && (topOpen.m === "**" || topOpen.m === "~~") && out.length > topOpen.at + 2
      && out[out.length - 1] === topOpen.m[0] && out[out.length - 2] !== topOpen.m[0]) {
    out = out.slice(0, -1);
  }
  for (var j = stack.length - 1; j >= 0; j--) {
    var op = stack[j];
    if (out.slice(op.at + op.m.length).trim() === "") out = out.slice(0, op.at);
    else out += op.m;
  }
  if (!stack.length) out = out.replace(/(^|[ \t\u3000(\uff08])[*~_]{1,3}$/, "$1");
  var lm = /(!?)\[([^\[\]\n]*)\]\(([^)\s]*)$/.exec(out);
  if (lm && !lm[1] && (!lm[3] || SAFE_URL_RE.test(lm[3]) || STREAM_URL_PREFIXES.some(function (p) {
    return p.indexOf(lm[3].toLowerCase()) === 0;
  }))) {
    out = out.slice(0, lm.index) + lm[2];
  }
  return out;
}

function stabilizeStreamTail(src) {
  var s = String(src || "");
  if (!s) return s;
  var lines = s.split("\n");
  var inFence = null;
  for (var i = 0; i < lines.length - 1; i++) {
    var fm = STREAM_FENCE_RE.exec(lines[i]);
    if (fm) {
      if (!inFence) inFence = fm[1][0];
      else if (fm[1][0] === inFence && /^[ \t]*(`{3,}|~{3,})[ \t]*$/.test(lines[i])) inFence = null;
    }
  }
  var last = lines[lines.length - 1];
  if (inFence) {
    if (/^[ \t]*[`~]{1,}[ \t]*$/.test(last) && last.trim()) lines.pop();
    return lines.join("\n");
  }
  if (STREAM_FENCE_RE.test(last) || /^[ \t]*`{1,2}$/.test(last)) {
    lines.pop();
    return lines.join("\n");
  }
  var lastIdx = lines.length - 1;
  var trailingEmpty = last === "";
  var tEnd = trailingEmpty ? lastIdx - 1 : lastIdx;
  var tStart = tEnd;
  while (tStart >= 0 && STREAM_TBL_ROW_RE.test(lines[tStart])) tStart--;
  tStart++;
  if (tStart <= tEnd) {
    var sepIdx = tStart + 1;
    var sepDone = sepIdx <= tEnd && sepIdx < lastIdx
      && STREAM_TBL_SEP_RE.test(lines[sepIdx]) && lines[sepIdx].indexOf("-") >= 0;
    if (!sepDone) {
      lines.length = tStart;
    } else if (!trailingEmpty && lastIdx > sepIdx
        && (!/\|[ \t]*$/.test(last) || countPipes(last) < countPipes(lines[tStart]))) {
      lines.pop();
    }
    return lines.join("\n");
  }
  last = closeStreamInline(last);
  if (STREAM_MARKER_ONLY_RE.test(last) && last.trim()) last = "";
  lines[lines.length - 1] = last;
  return lines.join("\n");
}

function indentOf(line) {
  var m = /^[ \t]*/.exec(line);
  return m ? m[0].replace(/\t/g, "    ").length : 0;
}

function parseTableAlign(sepRow) {
  var cells = sepRow.replace(/^\||\|$/g, "").split("|");
  var out = [];
  for (var i = 0; i < cells.length; i++) {
    var c = cells[i].trim();
    var left = c[0] === ":";
    var right = c[c.length - 1] === ":";
    out.push(left && right ? "center" : right ? "right" : "left");
  }
  return out;
}

function splitTableRow(row) {
  var s = row.trim().replace(/^\||\|$/g, "");
  var cells = [], cur = "";
  for (var i = 0; i < s.length; i++) {
    if (s[i] === "\\" && s[i + 1] === "|") { cur += "|"; i++; continue; }
    if (s[i] === "|") { cells.push(cur.trim()); cur = ""; continue; }
    cur += s[i];
  }
  cells.push(cur.trim());
  return cells;
}

function isSetextLine(raw) {
  if (/^[ \t]*={3,}[ \t]*$/.test(raw)) return 1;
  if (/^[ \t]*-{3,}[ \t]*$/.test(raw)) return 2;
  return 0;
}

/**
 * 将一段 Markdown 正文转为确定性 Block 数组。
 * opts: { msgId, role, streaming, blockIndexOffset, idPrefix, mergeProse }
 */
var PROSE_MERGE_MAX_CHARS = 2400;

function isMergeableBody(b) {
  return !!b && b.role === "assistant" && b.type === "paragraph" && b.variant === "body";
}

function makeMsgProseBlock(grp) {
  var text = "", spans = [];
  for (var i = 0; i < grp.length; i++) {
    if (i > 0) text += "\n\n";
    var off = text.length, gb = grp[i];
    text += gb.text;
    if (Array.isArray(gb.spans)) pushShiftedSpans(spans, gb.spans, off, false);
  }
  return { blockId: grp[0].blockId + ":prose", msgId: grp[0].msgId, role: "assistant", type: "msg_prose", text: text, spans: spans };
}

function makeParagraphBlock(blockId, msgId, role, variant, text, spans, extra) {
  var ex = extra || null;
  return {
    blockId: blockId, msgId: msgId, role: role, type: "paragraph", variant: variant,
    level: ex && ex.level ? ex.level : 0, indent: ex && ex.indent ? ex.indent : 0,
    marker: ex && ex.marker ? ex.marker : "", checked: !!(ex && ex.checked), text: text, spans: spans
  };
}

function makeImageBlock(blockId, msgId, role, imgPath, url, alt) {
  return { blockId: blockId, msgId: msgId, role: role, type: "image", path: imgPath || "", url: url || "", alt: alt || "", width: 0, height: 0, missing: false };
}

function makeNoteBlock(blockId, msgId, role, noteKey, kind, text) {
  return { blockId: blockId, msgId: msgId, role: role, type: "note", noteKey: noteKey || "", kind: kind || "info", text: String(text == null ? "" : text) };
}

var DEFAULT_ASSISTANT_NAME = (typeof defaultAssistantName === "string" && defaultAssistantName.trim()) ? defaultAssistantName.trim() : "";

function msgRoleLabel(role) {
  if (role === "user") return "你";
  if (role === "system") return "命令";
  return DEFAULT_ASSISTANT_NAME || "Antigravity";
}

function makeMsgHeaderBlock(msgId, role, badge, streaming, assistantName) {
  var hdr = { blockId: msgId + ":head", msgId: msgId, role: role, type: "msg_header", label: msgRoleLabel(role), badge: badge || "", streaming: !!streaming };
  var custom = typeof assistantName === "string" ? assistantName.trim() : "";
  if (custom && role !== "user" && role !== "system") hdr.label = custom;
  return hdr;
}

function makeMsgFooterBlock(msgId, role, copyText, copyTruncated) {
  var raw = String(copyText || ""), trunc = !!copyTruncated || raw.length > MAX_COPY_CHARS;
  var blk = { blockId: msgId + ":foot", msgId: msgId, role: role, type: "msg_footer", meta: "", copyText: trunc ? raw.slice(0, MAX_COPY_CHARS) : raw, streaming: false };
  if (trunc) blk.copyTextTruncated = true;
  return blk;
}

function makeToolGroupBlock(blockId, msgId, role, entries, itemsOverride) {
  var meta = summarizeGroupTitle(entries);
  return { blockId: blockId, msgId: msgId, role: role || "assistant", type: "tool_group", title: meta.title, summary: meta.summary, status: meta.status, expanded: false, items: itemsOverride || entries };
}

function makeThinkingEntry(id, text, status, previewCap) {
  var s = String(text || "");
  return { id: id, kind: "thinking", name: "思考过程", summary: fmtChars(s.length), inputPreview: "", outputPreview: s.slice(0, previewCap), status: status };
}

function makeToolEntry(id, rawName, input, cwd, outputPreview, status) {
  return { id: id, kind: "tool", name: displayToolName(rawName, input), summary: summarizeToolInput(rawName, input, cwd), inputPreview: previewToolInput(rawName, input), outputPreview: outputPreview || "", status: status };
}

function formatHookCtxText(eventName, text) {
  return "钩子（" + String(eventName || "context") + "）往这一轮的上下文里加了 " + fmtComma(String(text || "").length) + " 字";
}

function normalizeAgMarkStatus(rawStatus) {
  return (rawStatus === "failed" || rawStatus === "error") ? "error" : (rawStatus === "stopped" ? "stopped" : "done");
}

function formatAgMarkText(name, agStatus, explicitText) {
  if (explicitText) return String(explicitText);
  var label = agStatus === "error" ? "失败" : agStatus === "stopped" ? "已停止" : "完成";
  return "← " + name + " " + label;
}

function makeAgMarkBlock(blockId, msgId, name, status, text) {
  return {
    blockId: blockId, msgId: msgId, role: "assistant", type: "ag_mark",
    name: name, status: status, text: text
  };
}

function mapLedgerEntryStatus(rawStatus, allowRunning) {
  var s = String(rawStatus || "").toLowerCase();
  if (allowRunning && (s === "running" || s === "pending" || s === "in_progress")) return "background";
  if (s === "failed" || s === "error" || s === "timeout" || s === "timed_out") return "error";
  if (s === "stopped" || s === "cancelled" || s === "canceled" || s === "aborted") return "cancelled";
  return "done";
}

function mergeProseWithOpen(blocks, open) {
  if (!Array.isArray(blocks) || !blocks.length) return { replacePrev: false, blocks: [], openProse: open || null };
  var canJoinFirst = !!(open && isMergeableBody(blocks[0]) && blocks[0].msgId === open.blocks[0].msgId && open.textLen + 2 + blocks[0].text.length <= PROSE_MERGE_MAX_CHARS);
  var feed = canJoinFirst ? open.blocks.concat(blocks) : blocks;
  var out = [], grp = [], curLen = 0;
  function flushGrp() {
    if (!grp.length) return;
    out.push(grp.length >= 2 ? makeMsgProseBlock(grp) : grp[0]);
    grp = []; curLen = 0;
  }
  for (var i = 0; i < feed.length; i++) {
    var b = feed[i];
    if (isMergeableBody(b)) {
      if (!grp.length) { grp.push(b); curLen = b.text.length; }
      else if (b.msgId === grp[0].msgId && curLen + 2 + b.text.length <= PROSE_MERGE_MAX_CHARS) { grp.push(b); curLen += 2 + b.text.length; }
      else { flushGrp(); grp.push(b); curLen = b.text.length; }
    } else { flushGrp(); out.push(b); }
  }
  var nextOpen = grp.length ? { blocks: grp.slice(), textLen: curLen } : null;
  flushGrp();
  return { replacePrev: canJoinFirst, blocks: out, openProse: nextOpen };
}

function mergeProseBlocks(blocks) {
  return !Array.isArray(blocks) || blocks.length < 2 ? blocks : mergeProseWithOpen(blocks, null).blocks;
}

function parseMarkdownBlocks(text, opts) {
  var o = opts || {};
  var msgId = String(o.msgId || "m0");
  var role = String(o.role || "assistant");
  var streaming = !!o.streaming;
  var mergeProse = !!o.mergeProse;
  var seq = Number(o.blockIndexOffset || 0) || 0;
  var idPrefix = o.idPrefix || (msgId + ":b");
  var wroteMap = o.wroteMap || null;
  var hl = typeof highlightCode === "function" ? highlightCode : null;

  var blocks = [];
  var nextId = function () { return idPrefix + (seq++); };
  function pushPara(variant, pText, pSpans, extra) {
    blocks.push(makeParagraphBlock(nextId(), msgId, role, variant, pText, pSpans, extra));
  }
  function pushParsedPara(variant, rawText, extra) {
    var parsed = parseInline(rawText, 0, wroteMap, false);
    pushPara(variant, parsed.text, parsed.spans, extra);
  }
  function pushImg(imgPath, url, alt) {
    blocks.push(makeImageBlock(nextId(), msgId, role, imgPath, url, alt));
  }

  var source = String(text == null ? "" : text).replace(/\r\n?/g, "\n");
  var extraUserRefs = [];
  if (role === "user") {
    var split = splitUserRefs(source);
    source = split.body;
    extraUserRefs = split.refs;
  }

  var lines = source.split("\n");
  var paraBuf = [];
  var bqBuf = [];
  var tblBuf = [];
  var inCode = false, codeLang = "", codeBuf = [];
  var inMath = false, mathBuf = [];

  function flushPara() {
    if (!paraBuf.length) return;
    var joined = paraBuf.join("\n").trim();
    paraBuf = [];
    if (!joined) return;
    // 纯单行图片语法或单行本地图片路径提取为独立 ImageBlock
    var mdImg = MD_IMG_LINE_RE.exec(joined);
    if (mdImg) {
      var u = (mdImg[2] || mdImg[3] || "").trim();
      var isLocal = u.charAt(0) === "/";
      pushImg(isLocal ? u : "", isLocal ? "" : u, mdImg[1] || "");
      return;
    }
    var locImg = LOCAL_IMG_LINE_RE.exec(joined);
    if (locImg) {
      pushImg(locImg[1], "", locImg[1]);
      return;
    }
    pushParsedPara("body", joined, null);
  }

  function flushBq() {
    if (!bqBuf.length) return;
    var joined = bqBuf.join("\n").trim();
    bqBuf = [];
    if (!joined) return;
    pushParsedPara("quote", joined, { level: 1 });
  }

  function flushTable() {
    if (!tblBuf.length) return;
    var rowsRaw = tblBuf;
    tblBuf = [];
    if (rowsRaw.length === 1) {
      paraBuf.push(rowsRaw[0]);
      flushPara();
      return;
    }
    var rawHeaders = splitTableRow(rowsRaw[0]);
    var alignments = [];
    var startRow = 1;
    if (rowsRaw.length >= 2 && /^[\s:|.\-]+$/.test(rowsRaw[1].replace(/\|/g, " ")) && rowsRaw[1].indexOf("-") >= 0) {
      alignments = parseTableAlign(rowsRaw[1]);
      startRow = 2;
    }
    var rawRows = [];
    var colCount = rawHeaders.length;
    for (var r = startRow; r < rowsRaw.length; r++) {
      var splitCells = splitTableRow(rowsRaw[r]);
      if (splitCells.length > colCount) colCount = splitCells.length;
      rawRows.push(splitCells);
    }
    // 补齐前先检查总单元格数与列数预算，避免稀疏巨表按 rows * maxCols 爆炸（B5-02）
    if (colCount > MAX_TABLE_COLS || (rawRows.length + 1) * colCount > MAX_TABLE_CELLS) {
      pushPara("body", rowsRaw.join("\n"), [], null);
      return;
    }
    var headers = rawHeaders.map(function (c) { return parseInline(c).text; });
    var rows = [];
    for (var ri = 0; ri < rawRows.length; ri++) {
      rows.push(rawRows[ri].map(function (c) { return parseInline(c).text; }));
    }
    while (headers.length < colCount) headers.push("");
    while (alignments.length < colCount) alignments.push("left");
    for (var rj = 0; rj < rows.length; rj++) while (rows[rj].length < colCount) rows[rj].push("");
    blocks.push({
      blockId: nextId(), msgId: msgId, role: role, type: "table",
      headers: headers, rows: rows, alignments: alignments
    });
  }

  function pushCode(lang, buf, closed) {
    var codeStr = buf.join("\n");
    var tokens = [];
    if (hl && lang && codeStr) {
      try {
        var res = hl(lang, codeStr, streaming && !closed);
        if (Array.isArray(res)) tokens = res;
      } catch (_e) { /* 沙箱高亮失败退回素颜 */ }
    }
    blocks.push({
      blockId: nextId(), msgId: msgId, role: role, type: "code",
      lang: lang || "", code: codeStr, tokens: tokens,
      closed: !!closed, lineCount: buf.length || 1, truncated: false
    });
  }

  function pushMath(texStr) {
    var clean = String(texStr || "").trim();
    var complex = clean.length > MAX_TEX_CHARS || isComplexMath(clean);
    var uni = clean.length > MAX_TEX_CHARS ? { text: clean.slice(0, MAX_TEX_CHARS), spans: [] } : texToUnicodeSpans(clean, 0);
    blocks.push({
      blockId: nextId(), msgId: msgId, role: role, type: "math",
      tex: clean, unicode: uni.text || clean, spans: uni.spans, complex: complex
    });
  }

  for (var li = 0; li < lines.length; li++) {
    var raw = lines[li];

    // 围栏代码块（闭合只认不带 info string 的围栏，防止嵌套 ```js 误收尾）
    var fence = (inCode ? /^[ \t]*```[ \t]*$/ : /^[ \t]*```[ \t]*([^\s`]*)(?:[ \t]+.*)?$/).exec(raw);
    if (fence && !inMath) {
      if (inCode) {
        pushCode(codeLang, codeBuf, true);
        inCode = false; codeLang = ""; codeBuf = [];
      } else {
        flushPara(); flushBq(); flushTable();
        inCode = true; codeLang = (fence[1] || "").toLowerCase(); codeBuf = [];
      }
      continue;
    }
    if (inCode) { codeBuf.push(raw); continue; }

    // 块级公式
    if (inMath) {
      if (/^[ \t]*(\$\$|\\\])[ \t]*$/.test(raw)) {
        pushMath(mathBuf.join("\n"));
        inMath = false; mathBuf = [];
      } else {
        mathBuf.push(raw);
      }
      continue;
    }
    var m1 = /^[ \t]*\$\$(.+?)\$\$[ \t]*$/.exec(raw) || /^[ \t]*\\\[(.+?)\\\][ \t]*$/.exec(raw);
    if (m1) {
      flushPara(); flushBq(); flushTable();
      pushMath(m1[1]);
      continue;
    }
    if (/^[ \t]*(\$\$|\\\[)[ \t]*$/.test(raw)) {
      flushPara(); flushBq(); flushTable();
      inMath = true; mathBuf = [];
      continue;
    }

    // Setext 标题回改（紧跟在非空段落后的 === / ---）
    if (paraBuf.length > 0 && !bqBuf.length && !tblBuf.length) {
      var setextLv = isSetextLine(raw);
      if (setextLv > 0) {
        var headText = paraBuf.join(" ").trim();
        paraBuf = [];
        pushParsedPara("heading", headText, { level: setextLv });
        continue;
      }
    }

    // 表格行
    if (/^[ \t]*\|.*\|[ \t]*$/.test(raw)) {
      flushPara(); flushBq();
      tblBuf.push(raw.trim());
      continue;
    }
    flushTable();

    // 引用块
    var bq = /^[ \t]*>\s?(.*)$/.exec(raw);
    if (bq) {
      flushPara();
      bqBuf.push(bq[1]);
      continue;
    }
    flushBq();

    // ATX 标题
    var ah = /^(#{1,4})\s+(.*)$/.exec(raw);
    if (ah) {
      flushPara();
      pushParsedPara("heading", ah[2].trim(), { level: ah[1].length });
      continue;
    }

    // 分隔线
    if (/^[ \t]*([-*_])[ \t]*\1[ \t]*\1[ \t\-*_]*$/.test(raw)) {
      flushPara();
      blocks.push({ blockId: nextId(), msgId: msgId, role: role, type: "divider" });
      continue;
    }

    // 无序列表 / 任务清单
    var ul = /^[ \t]*[-*+]\s+(.*)$/.exec(raw);
    if (ul) {
      flushPara();
      var indU = Math.min(6, Math.floor(indentOf(raw) / 2));
      var task = /^\[([ xX])\]\s+(.*)$/.exec(ul[1]);
      if (task) {
        var checked = task[1] !== " ";
        pushParsedPara("task", task[2], { indent: indU, marker: checked ? "☑" : "☐", checked: checked });
      } else {
        pushParsedPara("list", ul[1], { indent: indU, marker: "•" });
      }
      continue;
    }

    // 有序列表
    var ol = /^[ \t]*(\d+)[.)]\s+(.*)$/.exec(raw);
    if (ol) {
      flushPara();
      var indO = Math.min(6, Math.floor(indentOf(raw) / 2));
      pushParsedPara("list", ol[2], { indent: indO, marker: ol[1] + "." });
      continue;
    }

    // 空行
    if (!raw.trim()) {
      flushPara();
      continue;
    }

    // 独立图片行在段落中间也直接切开
    var trimmed = raw.trim();
    if (MD_IMG_LINE_RE.test(trimmed) || LOCAL_IMG_LINE_RE.test(trimmed)) {
      flushPara();
      paraBuf.push(trimmed);
      flushPara();
      continue;
    }

    paraBuf.push(raw);
  }

  if (inCode) pushCode(codeLang, codeBuf, false);
  if (inMath && mathBuf.length) {
    pushPara("body", "$$ " + mathBuf.join(" "), [], null);
  }
  flushPara();
  flushBq();
  flushTable();

  // 用户消息末尾的 @图片路径 渲染为独立 ImageBlock，非图片附件渲染为引用条
  for (var rfi = 0; rfi < extraUserRefs.length; rfi++) {
    var rf = extraUserRefs[rfi];
    if (!rf.big && IMG_EXT_RE.test(rf.p)) {
      pushImg(rf.p, "", rf.p);
    } else {
      blocks.push(makeNoteBlock(nextId(), msgId, role, "", "info", "📎 " + rf.p));
    }
  }

  return mergeProse && role === "assistant" ? mergeProseBlocks(blocks) : blocks;
}

// ── 2. 工具摘要与纯格式化 ──────────────────────────────────────────
function fmtDur(ms, fine) {
  if (!Number.isFinite(ms)) return "0s";
  var s = Math.max(0, ms / 1000);
  if (s < (fine ? 59.95 : 60)) return (fine ? s.toFixed(1) : Math.floor(s)) + "s";
  var totalSec = fine ? Math.round(s) : Math.floor(s);
  var m = Math.floor(totalSec / 60);
  if (m < 60) {
    var sec = totalSec % 60;
    return m + "m " + (sec < 10 ? "0" : "") + sec + "s";
  }
  var minRem = m % 60;
  return Math.floor(m / 60) + "h " + (minRem < 10 ? "0" : "") + minRem + "m";
}

function fmtChars(n) {
  var v = Number(n) || 0;
  if (v < 1000) return v + " 字";
  return (v / 1000).toFixed(1) + "k 字";
}

function fmtComma(n) {
  var v = Math.round(Number(n) || 0);
  return String(v).replace(/\B(?=(\d{3})+(?!\d))/g, ",");
}

function normAliasPath(p) {
  var s = String(p || "");
  if (s.indexOf("/data/user/0/") === 0) return "/data/data/" + s.slice("/data/user/0/".length);
  return s;
}

function shortPath(p, cwd) {
  var s = String(p || "").trim();
  if (!s || !cwd) return s;
  var c = String(cwd).trim().replace(/\/+$/, "");
  if (!c) return s;
  if (s === c) return ".";
  if (s.indexOf(c + "/") === 0) return s.slice(c.length + 1);
  var ns = normAliasPath(s);
  var nc = normAliasPath(c);
  if (ns === nc) return ".";
  if (ns.indexOf(nc + "/") === 0) return ns.slice(nc.length + 1);
  return s;
}

function clipToolArg(s) {
  var t = String(s || "").trim().replace(/\s+/g, " ");
  return t.length > 90 ? t.slice(0, 90) + "…" : t;
}

function baseNameOfTool(name, input) {
  var raw = String(name || "").trim()
    .replace(/^run\s+/i, "")
    .replace(/^default_api:/i, "")
    .replace(/^mcp__[^_]+__/i, "")
    .replace(/\s*\([^)]+\)$/, "")
    .trim();
  if (!raw && input && typeof input === "object") {
    if (typeof input.Recipient === "string" && typeof input.Message === "string") return "send_message";
    if (typeof input.TypeName === "string" && typeof input.Prompt === "string") return "invoke_subagent";
    if (typeof input.CommandLine === "string") return "run_command";
    if (Array.isArray(input.questions)) return "ask_question";
    if (Array.isArray(input.steps) || Array.isArray(input.Steps)) return "update_steps";
    if (Array.isArray(input.todos)) return "TodoWrite";
    if (typeof input.CronExpression === "string" || input.DurationSeconds != null) return "schedule";
  }
  return raw;
}

function displayToolName(name, input) {
  var bn = baseNameOfTool(name, input);
  return bn || String(name || "Tool");
}

function isAgentToolName(name, input) {
  var bn = baseNameOfTool(name, input).toLowerCase();
  return bn === "invoke_subagent" || bn === "run_workflow" || bn === "task" || bn === "agent";
}

function isAsyncAgentResult(name, input, text, ok) {
  if (ok === false) return false;
  var bn = baseNameOfTool(name, input).toLowerCase();
  if (!(bn === "invoke_subagent" || bn === "run_workflow" || bn === "task" || bn === "agent")) return false;
  if (input && typeof input === "object" && input.run_in_background === true) return true;
  var t = String(text || "");
  if (!t.trim()) return bn === "invoke_subagent" || (bn === "run_workflow" && !(input && typeof input === "object" && Number(input.WaitMsBeforeAsync) > 0));
  if (bn === "run_workflow") {
    var wfHead = t.split(/\r?\n(?:Output|Logs):\r?\n/)[0].split(/\r?\n/, 8).join("\n");
    if (/^Workflow\s+"[\s\S]*?"\s+completed\./im.test(wfHead) && !/^Tool is running (?:as a background task|in the background)\b/im.test(wfHead)) return false;
    return /^Tool is running (?:as a background task|in the background)\b|\b(?:TaskId|task[_\s-]?id)["':=\s]+\S*task-\d+|Task logs are available at:|running\s+in\s+(?:the\s+)?background|background\s+task|started\s+in\s+background|conversation[_ ]?id|logAbsoluteUri|已转入后台|后台运行/i.test(wfHead);
  }
  return /async|background|conversation[_ ]?id|launched|started\s+in\s+background|logAbsoluteUri|已转入后台|后台运行/i.test(t);
}

function isShellToolName(name, input) {
  var bn = baseNameOfTool(name, input).toLowerCase();
  return bn === "bash" || bn === "run_command" || bn === "shell" || bn === "execute_command" || bn === "terminal";
}

function isBgShellResult(name, input, text, ok) {
  if (ok === false) return false;
  if (!isShellToolName(name, input)) return false;
  var t = String(text || "");
  var head = t.split(/\r?\n/, 6).join("\n");
  if (/^Command (?:exited with code \d+|was terminated by signal)/m.test(head)) return false;
  if (input && typeof input === "object" && (input.IsDaemon === true || input.run_in_background === true)) return true;
  if (!head) return false;
  return /background\s+command|running\s+in\s+(?:the\s+)?background|command\s+is\s+still\s+running|still\s+running.*background|background\s+task|已转入后台|后台运行/i.test(head);
}

function toolCategory(name, input) {
  var bn = baseNameOfTool(name, input).toLowerCase();
  if (bn === "read_file" || bn === "view_file" || bn === "view_file_outline" || bn === "view_code_item" || bn === "read" || bn === "list_dir" || bn === "imageview") return "read";
  if (bn === "edit_file" || bn === "write_file" || bn === "write_to_file" || bn === "replace_file_content" || bn === "multi_replace_file_content" || bn === "edit" || bn === "write" || bn === "multiedit" || bn === "notebookedit" || bn === "generate_image" || bn === "applypatch" || bn === "apply_patch" || bn === "filechange" || bn === "file_change") return "edit";
  if (isShellToolName(name, input) || bn === "command_status" || bn === "send_command_input" || bn === "read_terminal") return "shell";
  if (bn === "grep_search" || bn === "grep" || bn === "find_by_name" || bn === "glob" || bn === "search_web" || bn === "read_url_content" || bn === "webfetch" || bn === "websearch") return "search";
  return "other";
}

function stepSummary(cats) {
  var parts = [];
  if (cats.read) parts.push("读取 " + cats.read + " 个文件");
  if (cats.edit) parts.push("修改 " + cats.edit + " 个文件");
  if (cats.shell) parts.push("运行 " + cats.shell + " 条命令");
  if (cats.search) parts.push("搜索 " + cats.search + " 次");
  if (cats.other) parts.push("其他 " + cats.other + " 步");
  return parts.join(" · ");
}

function summarizeToolInput(name, input, cwd) {
  if (!input || typeof input !== "object") return "";
  if (typeof input.toolSummary === "string" && input.toolSummary.trim()) return clipToolArg(input.toolSummary);
  var rawBn = baseNameOfTool(name, input), bn = rawBn.toLowerCase();
  if (isShellToolName(name, input) && typeof input.description === "string" && input.description.trim()) return clipToolArg(input.description);
  if (bn === "send_message" || bn === "sendmessage" || (typeof input.Recipient === "string" && typeof input.Message === "string")) {
    var rawRec = String(input.Recipient || input.recipient || "").trim(), recShort = rawRec ? ("→ " + rawRec.slice(0, 12)) : "";
    var msg = String(input.Message || input.message || "").trim().replace(/\s+/g, " ");
    if (recShort || msg) return clipToolArg(recShort && msg ? (recShort + " · " + msg) : (recShort || msg));
  }
  if (bn === "invoke_subagent" || bn === "run_workflow" || (typeof input.TypeName === "string" && typeof input.Prompt === "string")) {
    var role = String(input.Role || input.role || input.TypeName || "").trim(), pr = String(input.Prompt || input.prompt || input.Description || input.description || "").trim();
    if (role || pr) return clipToolArg(role && pr ? (role + " · " + pr) : (role || pr));
  }
  if (bn === "manage_task" || bn === "manage_subagents") {
    var act = String(input.Action || "").trim(), tgt = String(input.TaskId || input.Input || (Array.isArray(input.ConversationIds) ? input.ConversationIds.join(",") : "") || "").trim();
    if (act || tgt) return clipToolArg(act && tgt ? (act + " " + tgt) : (act || tgt));
  }
  if (bn === "schedule") {
    var when = String(input.CronExpression || (input.DurationSeconds != null ? input.DurationSeconds + "s" : "") || "").trim(), scPr = String(input.Prompt || "").trim();
    if (when || scPr) return clipToolArg(when && scPr ? (when + " · " + scPr) : (when || scPr));
  }
  if (bn === "ask_question" || bn === "askuserquestion" || bn === "item/tool/requestuserinput" || Array.isArray(input.questions)) {
    var qs = Array.isArray(input.questions) ? input.questions : [];
    var q0 = qs[0] && typeof qs[0] === "object" ? String(qs[0].question || qs[0].header || qs[0].prompt || "").trim() : String(qs[0] || "").trim();
    var qTxt = q0 || String(input.question || input.prompt || input.header || "").trim();
    if (qTxt) return clipToolArg(qs.length > 1 ? (qTxt + " (+" + (qs.length - 1) + ")") : qTxt);
    if (bn === "item/tool/requestuserinput") return "";
  }
  if (bn === "mcpserver/elicitation/request") {
    var eMsg = String(input.message || input.title || input.serverName || input.server || "").trim();
    return eMsg ? clipToolArg(eMsg) : "";
  }
  if (bn === "item/permissions/requestapproval") {
    var permRsn = String(input.reason || "").trim();
    if (permRsn) return clipToolArg(permRsn);
    var pObj = input.permissions;
    var pScope = Array.isArray(pObj) ? pObj.filter(Boolean).join(", ")
      : (pObj && typeof pObj === "object" ? Object.keys(pObj).filter(function (k) { return pObj[k]; }).join(", ") : String(input.scope || "").trim());
    return pScope ? clipToolArg(pScope) : "";
  }
  if (bn.indexOf("mcp:") === 0) {
    var mReason = String(input.reason || input.message || input.description || "").trim();
    if (mReason) return clipToolArg(mReason);
    var mSrv = String(input.server || input.serverName || "").trim(), mTool = String(input.tool || input.toolName || "").trim();
    var mLbl = (mSrv && mTool) ? (mSrv + "/" + mTool) : (mSrv || mTool || rawBn.slice(4));
    return mLbl ? clipToolArg(mLbl) : "";
  }
  if (bn === "exitplanmode" || bn === "exit_plan_mode") {
    var pLines = String(input.plan || "").split(/\r?\n/);
    for (var pli = 0; pli < pLines.length; pli++) {
      var pl = pLines[pli].replace(/^#+\s*/, "").trim();
      if (pl) return clipToolArg(pl);
    }
    return "";
  }
  if (bn === "update_steps" || bn === "todowrite" || Array.isArray(input.steps) || Array.isArray(input.Steps) || Array.isArray(input.todos)) {
    var steps = Array.isArray(input.steps) ? input.steps : (Array.isArray(input.Steps) ? input.Steps : (Array.isArray(input.todos) ? input.todos : []));
    if (steps.length) {
      var doneCnt = 0;
      for (var si = 0; si < steps.length; si++) {
        var sst = String((steps[si] && (steps[si].status || steps[si].Status)) || "").toLowerCase();
        if (sst === "done" || sst === "completed") doneCnt++;
      }
      return doneCnt + "/" + steps.length;
    }
  }
  if (bn === "applypatch" || bn === "apply_patch" || bn === "filechange" || bn === "file_change") {
    var pfList = [];
    if (Array.isArray(input.files)) {
      for (var pfi = 0; pfi < input.files.length; pfi++) if (typeof input.files[pfi] === "string" && input.files[pfi].trim()) pfList.push(input.files[pfi].trim());
    } else if (Array.isArray(input.changes)) {
      for (var pci = 0; pci < input.changes.length; pci++) {
        var cp = input.changes[pci] && (input.changes[pci].path || input.changes[pci].filePath || input.changes[pci].rel);
        if (typeof cp === "string" && cp.trim()) pfList.push(cp.trim());
      }
    }
    if (pfList.length) {
      var fp0 = shortPath(pfList[0], cwd);
      return clipToolArg(pfList.length > 1 ? (fp0 + " (+" + (pfList.length - 1) + ")") : fp0);
    }
    var apFb = (typeof input.grantRoot === "string" && input.grantRoot.trim()) ? shortPath(input.grantRoot.trim(), cwd) : String(input.reason || "").trim();
    return apFb ? clipToolArg(apFb) : "";
  }
  if (bn === "userconfig") {
    var uParts = [], ch = Array.isArray(input.changes) ? input.changes : [], prc = Array.isArray(input.procs) ? input.procs : [], rel0 = "";
    for (var ui = 0; ui < ch.length; ui++) { var r = ch[ui] && typeof ch[ui].rel === "string" ? ch[ui].rel.trim() : ""; if (r) { rel0 = r; break; } }
    if (rel0) uParts.push((rel0.startsWith("~/") || rel0.startsWith("/") ? rel0 : "~/" + rel0) + (ch.length > 1 ? " (+" + (ch.length - 1) + ")" : ""));
    if (prc.length) uParts.push(prc.length + " 个后台进程");
    return clipToolArg(uParts.join(" · "));
  }
  if (bn === "projectconfig") {
    var pDir = typeof input.dir === "string" && input.dir.trim() ? shortPath(input.dir.trim(), cwd) : "", pRisks = Array.isArray(input.risks) ? input.risks.length : 0;
    return clipToolArg(pDir && pRisks ? (pDir + " · " + pRisks + " 项风险") : (pDir || (pRisks ? pRisks + " 项风险" : "")));
  }
  var fpRaw = input.Path || input.AbsolutePath || input.file_path || input.TargetFile || input.path;
  if ((bn === "read_file" || bn === "view_file" || bn === "read") && typeof fpRaw === "string" && fpRaw.trim()) {
    return clipToolArg(shortPath(fpRaw, cwd) + ((input.StartLine || input.EndLine) ? (":" + (input.StartLine || 1) + "-" + (input.EndLine || "")) : ""));
  }
  var keys = ["command", "CommandLine", "file_path", "Path", "TargetFile", "AbsolutePath", "ScriptPath", "DirectoryPath", "SearchPath", "TargetDirectory", "path", "pattern", "Pattern", "query", "Query", "url", "Url", "skill", "Skill", "description", "Description", "Role", "prompt", "Prompt"];
  var pathKeys = { file_path: 1, Path: 1, TargetFile: 1, AbsolutePath: 1, ScriptPath: 1, DirectoryPath: 1, SearchPath: 1, TargetDirectory: 1, path: 1 };
  for (var i = 0; i < keys.length; i++) {
    var k = keys[i], v = input[k];
    if (typeof v === "string" && v.trim()) return clipToolArg(pathKeys[k] ? shortPath(v, cwd) : v);
  }
  try {
    if (Object.keys(input).length) { var j = JSON.stringify(input); if (j && j !== "{}") return clipToolArg(j); }
  } catch (_e) { /* 无法序列化时返回空摘要 */ }
  return "";
}

function previewToolInput(name, input) {
  var bn = baseNameOfTool(name, input).toLowerCase();
  var rich = bn === "update_steps" || bn === "todowrite" || bn === "edit" || bn === "multiedit" || bn === "write"
    || bn === "edit_file" || bn === "write_file" || bn === "write_to_file" || bn === "replace_file_content"
    || bn === "multi_replace_file_content" || bn === "applypatch" || bn === "apply_patch" || bn === "filechange" || bn === "file_change";
  return previewJson(input, rich ? 4000 : 1200);
}

function previewJson(v, maxLen) {
  var cap = maxLen || 1200;
  if (v == null) return "";
  if (typeof v === "string") return v.length > cap ? v.slice(0, cap) + "…" : v;
  try {
    var s = JSON.stringify(v, null, 2);
    return s.length > cap ? s.slice(0, cap) + "…" : s;
  } catch (_e) { return String(v).slice(0, cap); }
}

function summarizeGroupTitle(entries) {
  var tools = 0, thinks = 0, running = 0, bg = 0, errs = 0, interr = 0, unk = 0, cancel = 0, okTool = 0, okThink = 0;
  var cats = { read: 0, edit: 0, shell: 0, search: 0, other: 0 };
  for (var i = 0; i < entries.length; i++) {
    var e = entries[i];
    if (!e) continue;
    var isTool = e.kind !== "thinking";
    if (!isTool) thinks++;
    else {
      tools++;
      cats[toolCategory(e.name, null)]++;
    }
    if (e.status === "running") running++;
    else if (e.status === "background") bg++;
    else if (e.status === "error") errs++;
    else if (e.status === "interrupted" || e.status === "stopped") interr++;
    else if (e.status === "unknown") unk++;
    else if (e.status === "cancelled") { if (isTool) cancel++; }
    else if (isTool) okTool++;
    else okThink++;
  }
  var ok = tools > 0 ? okTool : okThink;
  var parts = [];
  if (thinks) parts.push("思考");
  if (tools) parts.push(tools + " 个步骤");
  var title = parts.length ? parts.join(" · ") : "执行步骤";
  var status = running > 0 ? "running"
    : bg > 0 ? "background"
    : errs > 0 ? "error"
    : interr > 0 ? "interrupted"
    : unk > 0 ? "unknown"
    : (cancel > 0 && ok === 0) ? "cancelled"
    : "done";
  var last = entries[entries.length - 1];
  var summary = (tools >= 2 && running === 0 && bg === 0) ? stepSummary(cats) : "";
  if (!summary && last) summary = last.summary || last.name || "";
  return { title: title, status: status, summary: summary };
}

// ── 3. 历史转换（单写边界：仅写本页 blocks 与 orphanToolResults）────
/**
 * 将历史页 transcript items 转为扁平 UiBlock 数组（含跨页 tool_result 关联）。
 * opts: { pageKey, toolResultsMap, mergeProse }
 * 返回 { blocks, orphanToolResults }
 */
function itemsToBlocks(items, opts) {
  var o = opts || {};
  var pageKey = String(o.pageKey || "p0"), knownResults = o.toolResultsMap || {}, mergeProse = !!o.mergeProse;
  var cwd = String(o.cwd || ""), live = !!o.live;
  var assistantName = (typeof o.assistantName === "string" && o.assistantName.trim()) ? o.assistantName.trim() : ((typeof o.appName === "string" && o.appName.trim()) ? o.appName.trim() : "");
  var agentsList = Array.isArray(o.agents) ? o.agents : [], bgList = Array.isArray(o.bgList) ? o.bgList : [], list = Array.isArray(items) ? items : [];
  var orphanMap = null;
  if (o.orphanHeads && typeof o.orphanHeads.forEach === "function") {
    o.orphanHeads.forEach(function (v) { if (v) { if (!orphanMap) orphanMap = Object.create(null); orphanMap[String(v)] = true; } });
  }

  // 第一遍收集本页内的 tool_result 与 ag_mark，同时记录跨页孤儿结果供前页回填
  var pageResults = {}, usedToolIds = {}, pageAgMarks = [];
  for (var i = 0; i < list.length; i++) {
    var it = list[i];
    if (!it || typeof it !== "object") continue;
    if (it.role === "tool_result" && it.id) {
      pageResults[it.id] = { ok: it.ok !== false, text: String(it.text || ""), cancelled: !!it.cancelled };
    } else if (it.role === "ag_mark") {
      pageAgMarks.push({ idx: i, id: String(it.id || ""), name: String(it.name || ""), status: String(it.status || "done") });
    }
  }

  // 顺序折叠 agentsList 中的 spawn -> resume -> done/失败终态（兼容预折叠摘要对象）
  var foldedAgents = [], foldedByKey = Object.create(null);
  for (var fai = 0; fai < agentsList.length; fai++) {
    var fag = agentsList[fai];
    if (!fag || typeof fag !== "object") continue;
    var fk = typeof fag.k === "string" ? fag.k.toLowerCase() : "";
    if (fk === "msg" || fk === "msg_ok") continue;
    var fid = fag.id != null && String(fag.id) !== "" ? String(fag.id) : "";
    var ftid = (fag.toolId != null && String(fag.toolId) !== "") ? String(fag.toolId) : (fag.tool != null && String(fag.tool) !== "" ? String(fag.tool) : "");
    var fcid = (fag.conversationId != null && String(fag.conversationId) !== "") ? String(fag.conversationId) : (fag.convId != null && String(fag.convId) !== "" ? String(fag.convId) : "");
    var fkey = fid || ftid || fcid;
    if (!fkey) continue;
    var frec = foldedByKey[fkey] || (ftid ? foldedByKey[ftid] : null) || (fcid ? foldedByKey[fcid] : null);
    if (!frec) { frec = { id: fid, toolId: ftid, conversationId: fcid, status: "" }; foldedAgents.push(frec); }
    else { if (fid && !frec.id) frec.id = fid; if (ftid && !frec.toolId) frec.toolId = ftid; if (fcid && !frec.conversationId) frec.conversationId = fcid; }
    if (frec.id) foldedByKey[frec.id] = frec;
    if (frec.toolId) foldedByKey[frec.toolId] = frec;
    if (frec.conversationId) foldedByKey[frec.conversationId] = frec;
    if (fk === "spawn" || fk === "resume") frec.status = fag.status ? String(fag.status) : "running";
    else if (fk === "done") frec.status = fag.status ? String(fag.status) : "done";
    else if (fag.status != null && String(fag.status) !== "") frec.status = String(fag.status);
    else if (!frec.status) frec.status = "running";
  }

  function resolveAsyncAgentReplayStatus(tid, itemIdx, input, resText) {
    var txt = String(resText || ""), roleName = input && typeof input === "object" ? String(input.Role || input.TypeName || "") : "", exactSt = null, fuzzySt = null;
    for (var ai = 0; ai < foldedAgents.length; ai++) {
      var ag = foldedAgents[ai];
      if ((ag.toolId && ag.toolId === tid) || (ag.id && ag.id === tid)) exactSt = mapLedgerEntryStatus(ag.status, true);
      else if ((ag.id && txt.indexOf(ag.id) >= 0) || (ag.conversationId && txt.indexOf(ag.conversationId) >= 0)) fuzzySt = mapLedgerEntryStatus(ag.status, true);
    }
    if (exactSt || fuzzySt) return exactSt || fuzzySt;
    for (var wi = 0; wi < bgList.length; wi++) {
      var wb = bgList[wi];
      if (wb && typeof wb === "object" && (wb.toolId === tid || wb.id === tid)) return "background";
    }
    for (var mi = 0; mi < pageAgMarks.length; mi++) {
      var mk = pageAgMarks[mi];
      if (mk.idx <= itemIdx) continue;
      if ((mk.id && txt.indexOf(mk.id) >= 0) || (mk.name && roleName && mk.name === roleName)) return mapLedgerEntryStatus(mk.status, false);
    }
    return live ? "background" : "done";
  }

  function resolveBgShellReplayStatus(tid, input, resText) {
    var txt = String(resText || ""), cmd = input && typeof input === "object" ? String(input.CommandLine || input.command || "") : "";
    for (var bi = 0; bi < bgList.length; bi++) {
      var bg = bgList[bi];
      if (!bg || typeof bg !== "object") continue;
      if ((bg.toolId && bg.toolId === tid) || (bg.id && txt.indexOf(String(bg.id)) >= 0) || (cmd && bg.cmd && String(bg.cmd) === cmd)) {
        return mapLedgerEntryStatus(bg.status || "running", true);
      }
    }
    return live ? "background" : "done";
  }

  var blocks = [], msgSeq = 0, curMsgId = null, curRole = null, curHeaderBlock = null;
  var curBodyIdx = 0, curCopyParts = [], curMsgInterrupted = false, pendingTools = [], toolGroupSeq = 0, curEvUuid = "";
  var wroteMap = Object.create(null);
  function itemEvUuid(it) { return (it && (it.eventUuid || it.uuid)) ? String(it.eventUuid || it.uuid) : ""; }
  function applyItemDuration(it) { if (curHeaderBlock && curHeaderBlock.role === "assistant" && typeof it.durationMs === "number" && Number.isFinite(it.durationMs) && it.durationMs > 0) curHeaderBlock.badge = "用时 " + fmtDur(it.durationMs, true); }
  function applyItemInterrupted(it) { if (it && it.interrupted) curMsgInterrupted = true; }
  function flushTools() {
    if (!pendingTools.length) return;
    blocks.push(makeToolGroupBlock(curMsgId + ":tg:" + (pendingTools[0].id || ("g" + (toolGroupSeq++))), curMsgId, curRole || "assistant", pendingTools, null));
    pendingTools = [];
  }
  function closeMessage() {
    if (!curMsgId) return;
    flushTools();
    if (curMsgInterrupted) blocks.push(makeNoteBlock(curMsgId + ":incomplete", curMsgId, "note", "incomplete", "incomplete", "已中断"));
    blocks.push(makeMsgFooterBlock(curMsgId, curRole, curCopyParts.join("\n\n")));
    curMsgId = null; curRole = null; curHeaderBlock = null; curBodyIdx = 0; curCopyParts = []; curMsgInterrupted = false; curEvUuid = "";
  }
  function findTurnAssistantUuid(startIdx) {
    var startUid = itemEvUuid(list[startIdx]);
    for (var j = startIdx; j < list.length; j++) {
      var it = list[j];
      if (!it || typeof it !== "object") continue;
      if (it.role === "user" || it.role === "system" || it.role === "note") break;
      var jUid = itemEvUuid(it);
      if (j > startIdx && (it.orphanHead || (orphanMap && jUid && orphanMap[jUid] && jUid !== startUid))) break;
      if (it.role !== "assistant") continue;
      if (it.compact || (!it.interrupted && /^上下文已压缩[：（]/.test(String(it.text || "").trim()))) break;
      if (it.uuid) return it.uuid;
    }
    return null;
  }
  function openMessage(role, uuid, startIdx) {
    var itemAt = typeof startIdx === "number" ? list[startIdx] : null;
    var evUid = itemAt ? itemEvUuid(itemAt) : (uuid ? String(uuid) : "");
    var orphanSplit = role === "assistant" && (Boolean(itemAt && itemAt.orphanHead) || Boolean(orphanMap && evUid && orphanMap[evUid] && evUid !== curEvUuid));
    if (curRole === role && curMsgId && role === "assistant" && !orphanSplit) { if (evUid) curEvUuid = evUid; return; }
    closeMessage(); msgSeq++; curRole = role; curEvUuid = evUid;
    var resolvedUuid = uuid || (role === "assistant" && typeof startIdx === "number" ? findTurnAssistantUuid(startIdx) : null);
    curMsgId = resolvedUuid ? (role.charAt(0) + ":" + resolvedUuid) : (pageKey + ":m" + msgSeq);
    curBodyIdx = 0; curCopyParts = []; curMsgInterrupted = false;
    blocks.push(curHeaderBlock = makeMsgHeaderBlock(curMsgId, role, "", false, assistantName));
  }

  for (var idx = 0; idx < list.length; idx++) {
    var item = list[idx];
    if (!item || typeof item !== "object") continue;
    if (item.role === "tool_result") {
      if (item.orphanHead || (orphanMap && itemEvUuid(item) && orphanMap[itemEvUuid(item)])) closeMessage();
      continue;
    }
    if (item.role === "note") {
      closeMessage();
      var noteId = pageKey + ":n" + idx;
      var noteKind = item.kind ? String(item.kind) : (item.compact ? "compact" : item.incomplete ? "incomplete" : "info");
      blocks.push(makeNoteBlock(noteId, noteId, "note", item.key || "", noteKind, item.text || ""));
      continue;
    }

    if (item.role === "hookctx") {
      openMessage("assistant", item.uuid || null, idx);
      flushTools();
      applyItemDuration(item);
      applyItemInterrupted(item);
      blocks.push(makeNoteBlock(curMsgId + ":hook:" + (curBodyIdx++), curMsgId, "note", "hookctx", "hookctx", formatHookCtxText(item.event, item.text)));
      continue;
    }

    if (item.role === "user" || item.role === "system") {
      var uRole = item.role === "system" ? "system" : "user";
      openMessage(uRole, item.uuid || null);
      var uText = String(item.text || "");
      curCopyParts.push(uText);
      var uBlocks = parseMarkdownBlocks(uText, {
        msgId: curMsgId, role: uRole, streaming: false, blockIndexOffset: curBodyIdx
      });
      curBodyIdx += uBlocks.length;
      for (var ub = 0; ub < uBlocks.length; ub++) blocks.push(uBlocks[ub]);
      closeMessage();
      continue;
    }

    if (item.role === "thinking") {
      if (!String(item.text || "").length) continue;
      openMessage("assistant", item.uuid || null, idx);
      applyItemDuration(item);
      applyItemInterrupted(item);
      pendingTools.push(makeThinkingEntry("think_" + idx, item.text, "done", 1600));
      continue;
    }

    if (item.role === "tool_use") {
      noteWrote(wroteMap, item.name, item.input);
      openMessage("assistant", item.uuid || null, idx);
      applyItemDuration(item);
      applyItemInterrupted(item);
      var tid = String(item.id || ("t_" + idx));
      usedToolIds[tid] = true;
      var res = pageResults[tid] || knownResults[tid] || null;
      var st;
      if (!res) st = live ? "running" : "unknown";
      else if (res.cancelled) st = "cancelled";
      else if (!res.ok) st = "error";
      else if (isAsyncAgentResult(item.name, item.input, res.text, true) || (isAgentToolName(item.name, item.input) && (!!foldedByKey[tid] || bgList.some(function (b) { return b && (b.toolId === tid || b.id === tid); })))) st = resolveAsyncAgentReplayStatus(tid, idx, item.input, res.text);
      else if (isBgShellResult(item.name, item.input, res.text, true)) st = resolveBgShellReplayStatus(tid, item.input, res.text);
      else st = "done";
      pendingTools.push(makeToolEntry(tid, item.name, item.input, cwd, res ? String(res.text || "").slice(0, 1600) : "", st));
      continue;
    }

    if (item.role === "ag_mark") {
      openMessage("assistant", item.uuid || null, idx);
      flushTools();
      applyItemDuration(item);
      applyItemInterrupted(item);
      var agNameH = String(item.name || "agent");
      var agStH = normalizeAgMarkStatus(item.status);
      var agTextH = formatAgMarkText(agNameH, agStH, item.text);
      var prevBlk = blocks.length ? blocks[blocks.length - 1] : null;
      if (prevBlk && prevBlk.type === "ag_mark" && prevBlk.msgId === curMsgId) {
        prevBlk.name = prevBlk.name + " · " + agNameH;
        prevBlk.status = agStH;
        prevBlk.text = prevBlk.text + " · " + agTextH;
      } else blocks.push(makeAgMarkBlock(curMsgId + ":ag:" + (curBodyIdx++), curMsgId, agNameH, agStH, agTextH));
      continue;
    }

    if (item.role === "assistant") {
      var aText = String(item.text || "");
      if (item.compact || (!item.interrupted && /^上下文已压缩[：（]/.test(aText.trim()))) {
        closeMessage();
        var cmpNoteId = pageKey + ":n" + idx;
        blocks.push(makeNoteBlock(cmpNoteId, cmpNoteId, "note", "compact", "compact", aText.trim()));
        continue;
      }
      openMessage("assistant", item.uuid || null, idx);
      flushTools();
      applyItemDuration(item);
      applyItemInterrupted(item);
      if (aText) {
        curCopyParts.push(aText);
        var aBlocks = parseMarkdownBlocks(aText, {
          msgId: curMsgId, role: "assistant", streaming: false, blockIndexOffset: curBodyIdx, wroteMap: wroteMap
        });
        curBodyIdx += aBlocks.length;
        for (var ab = 0; ab < aBlocks.length; ab++) blocks.push(aBlocks[ab]);
      }
      continue;
    }
  }
  closeMessage();

  var orphanToolResults = {};
  var rKeys = Object.keys(pageResults);
  for (var rk = 0; rk < rKeys.length; rk++) {
    if (!usedToolIds[rKeys[rk]]) orphanToolResults[rKeys[rk]] = pageResults[rKeys[rk]];
  }
  if (mergeProse) blocks = mergeProseBlocks(blocks);
  return { blocks: blocks, orphanToolResults: orphanToolResults };
}

// ── 4. 实时事件族归约（单写边界：归约器独占活轮次 st 写权与发帧次序）─
/**
 * 纯函数流式增量状态机：将原始 bus 事件转为 patch_blocks / update_block / reset_msg 原语，
 * 保证任意分片流式执行后与全量解析严格等价。
 */
function createLiveTurnState(runId, sessionId, schemaEpoch, opts) {
  var o = opts || {};
  var aName = (typeof o.assistantName === "string" && o.assistantName.trim()) ? o.assistantName.trim() : ((typeof o.appName === "string" && o.appName.trim()) ? o.appName.trim() : "");
  return {
    runId: String(runId || "r0"), sessionId: sessionId || "", schemaEpoch: Number(schemaEpoch || 1),
    mergeProse: !!o.mergeProse, compactToolPatches: !!o.compactToolPatches, cwd: String(o.cwd || ""), assistantName: aName,
    startedAt: 0, turnSeq: 0, msgId: "", headerEmitted: false, idle: false, sys: false,
    segSeq: 0, segText: "", segFrozenChar: 0, segFrozenRawCount: 0, segFrozenBlocks: 0, segOpenProse: null, segTailCount: 0, segBaseIndex: 0,
    totalMsgBlocks: 0, entrySeq: 0,
    activeToolGroupId: "", activeToolGroupEntries: [], groupEntries: {}, groupBlockIndex: {}, toolToGroup: {}, toolMeta: {}, agToolByAgent: {}, lastBgToolId: "",
    thinkCharCounts: {}, thinkItemToId: {}, noteKeys: {}, cmpGen: 0, openPerms: {}, lastAgMark: null,
    planText: "", planItemId: "", planActiveId: "", planRanges: {}, diffCodeSlots: {},
    hasAnyContent: false, copyParts: [], copyChars: 0, copyTruncated: false, wroteMap: Object.create(null), ended: false
  };
}

// 4a) 活轮次写入原语（所有对 st 的写入和补丁发射均收拢在此，零模块级全局状态）
function liveEmitPatchBlocks(ctx, msgId, fromIndex, deleteCount, blocks) {
  ctx.out.push({ type: "patch_blocks", sessionId: ctx.sid, runId: ctx.st.runId, msgId: msgId, schemaEpoch: ctx.epoch, fromIndex: fromIndex, deleteCount: deleteCount, blocks: blocks });
}
function liveEmitUpdateBlock(ctx, msgId, blockId, patch) {
  ctx.out.push({ type: "update_block", sessionId: ctx.sid, runId: ctx.st.runId, msgId: msgId, schemaEpoch: ctx.epoch, blockId: blockId, patch: patch });
}
function liveAppendMsgBlock(ctx, block) {
  var st = ctx.st;
  liveEmitPatchBlocks(ctx, st.msgId, st.totalMsgBlocks, 0, [block]);
  st.totalMsgBlocks++;
  st.segBaseIndex = st.totalMsgBlocks;
}
function liveMakeToolUpdatePatch(st, meta, epList, targetEntries) {
  var listRef = targetEntries || st.activeToolGroupEntries;
  return st.compactToolPatches
    ? { title: meta.title, summary: meta.summary, status: meta.status, entryPatches: epList }
    : { title: meta.title, summary: meta.summary, status: meta.status, items: listRef.slice() };
}
function liveEmitToolGroupUpdate(ctx, gid, entries, epList) {
  var meta = summarizeGroupTitle(entries);
  liveEmitUpdateBlock(ctx, ctx.st.msgId, gid, liveMakeToolUpdatePatch(ctx.st, meta, epList, entries));
}
function liveCloseToolGroup(st) { st.activeToolGroupId = ""; st.activeToolGroupEntries = []; }
function liveThinkLen(st, e) { return st.thinkCharCounts[e.id] != null ? st.thinkCharCounts[e.id] : String(e.outputPreview || "").length; }
function liveHasCurrentMsgContent(st) { return st.totalMsgBlocks > 1 || !!st.segText || st.copyParts.some(Boolean); }
function liveShiftIndices(st, from, delta) {
  if (st.segBaseIndex > from) st.segBaseIndex += delta;
  var k, keys = Object.keys(st.groupBlockIndex); for (k = 0; k < keys.length; k++) if (st.groupBlockIndex[keys[k]] > from) st.groupBlockIndex[keys[k]] += delta;
  keys = Object.keys(st.diffCodeSlots || {}); for (k = 0; k < keys.length; k++) if (st.diffCodeSlots[keys[k]] > from) st.diffCodeSlots[keys[k]] += delta;
  keys = Object.keys(st.planRanges || {});
  for (k = 0; k < keys.length; k++) { var rs = st.planRanges[keys[k]]; for (var ri = 0; ri < rs.length; ri++) if (rs[ri].from > from) rs[ri].from += delta; }
}
function liveDropPlanRanges(ctx, pid) {
  var st = ctx.st, rs = st.planRanges && st.planRanges[pid];
  if (!rs || !rs.length) return;
  delete st.planRanges[pid];
  for (var i = rs.length - 1; i >= 0; i--) {
    var r = rs[i];
    if (r.count > 0) { liveEmitPatchBlocks(ctx, st.msgId, r.from, r.count, []); st.totalMsgBlocks = Math.max(1, st.totalMsgBlocks - r.count); liveShiftIndices(st, r.from, -r.count); }
    if (r.copyIdx >= 0 && r.copyIdx < st.copyParts.length) st.copyParts[r.copyIdx] = null;
  }
  var kept = st.copyParts.filter(Boolean); st.copyChars = kept.length ? kept.join("\n\n").length : 0;
}
function liveCloseRunningThinks(entries) {
  var closed = [];
  for (var i = 0; i < entries.length; i++) {
    if (entries[i].kind === "thinking" && entries[i].status === "running") { entries[i].status = "done"; closed.push({ id: entries[i].id, status: "done" }); }
  }
  return closed;
}
function liveRemoveThinkEntries(ctx, gid, pred) {
  var st = ctx.st, entries = st.groupEntries[gid] || (gid === st.activeToolGroupId ? st.activeToolGroupEntries : null);
  if (!Array.isArray(entries) || !entries.length) return false;
  var removed = false;
  for (var i = entries.length - 1; i >= 0; i--) {
    var e = entries[i];
    if (!e || e.kind !== "thinking" || !pred(e)) continue;
    entries.splice(i, 1);
    delete st.toolToGroup[e.id]; delete st.thinkCharCounts[e.id];
    var tk = Object.keys(st.thinkItemToId);
    for (var j = 0; j < tk.length; j++) if (st.thinkItemToId[tk[j]] === e.id) delete st.thinkItemToId[tk[j]];
    removed = true;
  }
  if (!removed) return false;
  if (!entries.length) {
    var blkIdx = st.groupBlockIndex[gid];
    delete st.groupEntries[gid]; delete st.groupBlockIndex[gid];
    if (st.activeToolGroupId === gid) liveCloseToolGroup(st);
    if (typeof blkIdx === "number") {
      liveEmitPatchBlocks(ctx, st.msgId, blkIdx, 1, []);
      st.totalMsgBlocks = Math.max(1, st.totalMsgBlocks - 1);
      liveShiftIndices(st, blkIdx, -1);
    }
    if (!liveHasCurrentMsgContent(st)) st.hasAnyContent = false;
  } else {
    var meta = summarizeGroupTitle(entries);
    liveEmitUpdateBlock(ctx, st.msgId, gid, { title: meta.title, summary: meta.summary, status: meta.status, items: entries.slice() });
  }
  return true;
}
function liveCloseGroupThinks(ctx, gid, emitUpdate) {
  var st = ctx.st, entries = st.groupEntries[gid] || (gid === st.activeToolGroupId ? st.activeToolGroupEntries : null);
  if (!Array.isArray(entries) || !entries.length) return [];
  liveRemoveThinkEntries(ctx, gid, function (e) { return e.status === "running" && liveThinkLen(st, e) === 0; });
  if (!st.groupEntries[gid]) return [];
  var closed = liveCloseRunningThinks(entries);
  if (emitUpdate && closed.length) liveEmitToolGroupUpdate(ctx, gid, entries, closed);
  return closed;
}
function livePruneEmptyThinks(ctx) {
  var st = ctx.st, gids = Object.keys(st.groupBlockIndex);
  for (var i = 0; i < gids.length; i++) liveRemoveThinkEntries(ctx, gids[i], function (e) { return liveThinkLen(st, e) === 0; });
}
function liveResetSegmentFreeze(st) { st.segFrozenChar = 0; st.segFrozenRawCount = 0; st.segFrozenBlocks = 0; st.segOpenProse = null; st.segTailCount = 0; }
function liveResetSegment(st, baseIndex) { st.segText = ""; liveResetSegmentFreeze(st); st.segBaseIndex = baseIndex; }

function liveReplaceOpenSegment(ctx, delCount) {
  var st = ctx.st;
  liveResetSegmentFreeze(st);
  var blocks = st.segText ? parseMarkdownBlocks(stabilizeStreamTail(st.segText), {
    msgId: st.msgId, role: "assistant", streaming: true,
    blockIndexOffset: 0, idPrefix: st.msgId + ":s" + st.segSeq + "b", mergeProse: st.mergeProse, wroteMap: st.wroteMap
  }) : [];
  liveEmitPatchBlocks(ctx, st.msgId, st.segBaseIndex, delCount, blocks);
  st.segTailCount = blocks.length;
  st.totalMsgBlocks = st.segBaseIndex + blocks.length;
}

function liveEnsureAssistantMsg(ctx) {
  var st = ctx.st;
  if (st.msgId && st.headerEmitted) return;
  st.turnSeq++;
  st.msgId = "live:" + st.runId + ":a" + st.turnSeq;
  st.headerEmitted = true;
  st.segSeq = 0;
  liveResetSegment(st, 1);
  st.totalMsgBlocks = 1;
  liveCloseToolGroup(st);
  st.groupBlockIndex = {}; st.thinkItemToId = {};
  st.thinkCharCounts = {}; st.noteKeys = {}; st.cmpGen = 0;
  st.planText = ""; st.planItemId = ""; st.planActiveId = ""; st.planRanges = {}; st.diffCodeSlots = {};
  if (!st.openPerms) st.openPerms = {};
  st.lastAgMark = null; st.hasAnyContent = false; st.copyParts = []; st.copyChars = 0; st.copyTruncated = false;
  liveEmitPatchBlocks(ctx, st.msgId, 0, 0, [
    makeMsgHeaderBlock(st.msgId, st.sys ? "system" : "assistant", st.idle ? "等待中" : "", true, st.assistantName)
  ]);
}

function liveFinalizeTextSegment(ctx) {
  var st = ctx.st, finPlanId = st.planActiveId;
  st.planActiveId = "";
  if (!st.segText) return;
  var segStart = st.segBaseIndex, tailSrc = st.segText.slice(st.segFrozenChar), prefix = st.msgId + ":s" + st.segSeq + "b";
  var rawFinal = parseMarkdownBlocks(tailSrc, { msgId: st.msgId, role: "assistant", streaming: false, blockIndexOffset: st.mergeProse ? st.segFrozenRawCount : st.segFrozenBlocks, idPrefix: prefix, wroteMap: st.wroteMap });
  var finalBlocks = rawFinal, fromIdx = st.segBaseIndex + st.segFrozenBlocks, delCnt = st.segTailCount;
  if (st.mergeProse) { var resFinal = mergeProseWithOpen(rawFinal, st.segOpenProse); finalBlocks = resFinal.blocks; if (resFinal.replacePrev) { fromIdx -= 1; delCnt += 1; } }
  liveEmitPatchBlocks(ctx, st.msgId, fromIdx, delCnt, finalBlocks);
  st.totalMsgBlocks = fromIdx + finalBlocks.length;
  var pushedCopyIdx = -1, sepLen = st.copyChars > 0 ? 2 : 0, rem = MAX_COPY_CHARS - st.copyChars - sepLen;
  if (rem > 0) {
    var piece = st.segText.length > rem ? (st.copyTruncated = true, st.segText.slice(0, rem)) : st.segText;
    pushedCopyIdx = st.copyParts.length; st.copyParts.push(piece); st.copyChars += sepLen + piece.length;
  } else st.copyTruncated = true;
  if (finPlanId && (st.totalMsgBlocks > segStart || pushedCopyIdx >= 0)) { (st.planRanges[finPlanId] = st.planRanges[finPlanId] || []).push({ from: segStart, count: st.totalMsgBlocks - segStart, copyIdx: pushedCopyIdx }); }
  st.segSeq++; liveResetSegment(st, st.totalMsgBlocks);
}

function liveAppendToolEntry(ctx, entry, extraPatches) {
  var st = ctx.st;
  liveEnsureAssistantMsg(ctx);
  liveFinalizeTextSegment(ctx);
  st.hasAnyContent = true;
  st.lastAgMark = null;
  if (!st.activeToolGroupId) {
    st.activeToolGroupId = st.msgId + ":tg:" + entry.id;
    st.activeToolGroupEntries = [entry];
    st.groupEntries[st.activeToolGroupId] = st.activeToolGroupEntries;
    st.groupBlockIndex[st.activeToolGroupId] = st.totalMsgBlocks;
    st.toolToGroup[entry.id] = st.activeToolGroupId;
    var groupItems = st.compactToolPatches ? [Object.assign({}, entry)] : st.activeToolGroupEntries.slice();
    liveAppendMsgBlock(ctx, makeToolGroupBlock(st.activeToolGroupId, st.msgId, "assistant", st.activeToolGroupEntries, groupItems));
  } else {
    st.activeToolGroupEntries.push(entry);
    st.toolToGroup[entry.id] = st.activeToolGroupId;
    var eps = extraPatches && extraPatches.length ? extraPatches.concat([Object.assign({}, entry)]) : [Object.assign({}, entry)];
    liveEmitToolGroupUpdate(ctx, st.activeToolGroupId, st.activeToolGroupEntries, eps);
  }
}

function liveFindGroupAndEntryByToolId(st, tid) {
  if (tid && st.toolToGroup[tid]) {
    var gidFound = st.toolToGroup[tid];
    var arrFound = st.groupEntries[gidFound] || (gidFound === st.activeToolGroupId ? st.activeToolGroupEntries : null);
    if (arrFound) {
      for (var k = 0; k < arrFound.length; k++) {
        if (arrFound[k] && arrFound[k].id === tid) return { gid: gidFound, entries: arrFound, entry: arrFound[k] };
      }
    }
  }
  return null;
}

function liveFindBgEntryFallback(st, kindPredicate) {
  var gids = Object.keys(st.groupEntries);
  for (var gi = gids.length - 1; gi >= 0; gi--) {
    var gId = gids[gi];
    var arr = st.groupEntries[gId];
    if (!Array.isArray(arr)) continue;
    for (var ei = arr.length - 1; ei >= 0; ei--) {
      var e = arr[ei];
      if (!e || e.kind !== "tool" || e.status !== "background") continue;
      var tMeta = st.toolMeta[e.id] || {};
      if (!kindPredicate || kindPredicate(tMeta.rawName || tMeta.name || e.name, tMeta.input)) {
        return { gid: gId, entries: arr, entry: e };
      }
    }
  }
  return null;
}

function liveEmitUserMessage(ctx, text, tag) {
  var uMsgId = "live:" + ctx.st.runId + ":u" + tag;
  var head = makeMsgHeaderBlock(uMsgId, "user", "", false);
  var body = parseMarkdownBlocks(text || "", { msgId: uMsgId, role: "user", streaming: false, blockIndexOffset: 0 });
  var foot = makeMsgFooterBlock(uMsgId, "user", text || "");
  liveEmitPatchBlocks(ctx, uMsgId, 0, 0, [head].concat(body, [foot]));
}

// 4b) 正文与思考流事件族（delta / text_delta / assistant_text / thinking* / discard_partial）
function livePushTextDelta(ctx, delta, isFull) {
  var st = ctx.st;
  liveEnsureAssistantMsg(ctx);
  if (st.activeToolGroupId && st.activeToolGroupEntries.length) liveCloseGroupThinks(ctx, st.activeToolGroupId, true);
  liveCloseToolGroup(st);
  st.hasAnyContent = true;
  st.lastAgMark = null;
  if (!st.segText && st.segTailCount === 0) st.segBaseIndex = st.totalMsgBlocks;
  st.segText = isFull ? String(delta || "") : (st.segText + String(delta || ""));
  if (isFull) {
    // 全量覆盖时重置本段冻结边界并整段替换
    liveReplaceOpenSegment(ctx, st.segFrozenBlocks + st.segTailCount);
    return;
  }

  var prefix = st.msgId + ":s" + st.segSeq + "b";
  var splitAt = safeSplit(st.segText, st.segFrozenChar);
  var newlyFrozen = [];
  var prevFrozenBlocks = st.segFrozenBlocks;
  var prevTailCount = st.segTailCount;
  var replacePrev = false;
  if (splitAt > st.segFrozenChar) {
    var frozenSlice = st.segText.slice(st.segFrozenChar, splitAt);
    var rawFrozen = parseMarkdownBlocks(frozenSlice, {
      msgId: st.msgId, role: "assistant", streaming: false,
      blockIndexOffset: st.mergeProse ? st.segFrozenRawCount : st.segFrozenBlocks, idPrefix: prefix, wroteMap: st.wroteMap
    });
    st.segFrozenChar = splitAt;
    if (st.mergeProse) {
      st.segFrozenRawCount += rawFrozen.length;
      var resF = mergeProseWithOpen(rawFrozen, st.segOpenProse);
      newlyFrozen = resF.blocks;
      replacePrev = resF.replacePrev;
      st.segOpenProse = resF.openProse;
      st.segFrozenBlocks = (st.segFrozenBlocks - (replacePrev ? 1 : 0)) + newlyFrozen.length;
    } else {
      newlyFrozen = rawFrozen;
      st.segFrozenBlocks += newlyFrozen.length;
    }
  }
  var tailSlice = stabilizeStreamTail(st.segText.slice(st.segFrozenChar));
  var tailBlocks = tailSlice ? parseMarkdownBlocks(tailSlice, {
    msgId: st.msgId, role: "assistant", streaming: true,
    blockIndexOffset: st.mergeProse ? st.segFrozenRawCount : st.segFrozenBlocks,
    idPrefix: prefix, mergeProse: st.mergeProse, wroteMap: st.wroteMap
  }) : [];
  var combined = newlyFrozen.length ? newlyFrozen.concat(tailBlocks) : tailBlocks;
  var fromIdx = st.segBaseIndex + prevFrozenBlocks - (replacePrev ? 1 : 0);
  var delCount = prevTailCount + (replacePrev ? 1 : 0);
  liveEmitPatchBlocks(ctx, st.msgId, fromIdx, delCount, combined);
  st.segTailCount = tailBlocks.length;
  st.totalMsgBlocks = st.segBaseIndex + st.segFrozenBlocks + st.segTailCount;
}

function liveHandleThinking(ctx, ev) {
  var st = ctx.st, itemKey = ev.itemId != null && ev.itemId !== "" ? String(ev.itemId) : "";
  liveEnsureAssistantMsg(ctx);
  liveFinalizeTextSegment(ctx);
  st.hasAnyContent = true;
  st.lastAgMark = null;
  var tChunk = String(ev.text || ""), existing = null;
  if (st.activeToolGroupEntries.length) {
    var lastE = st.activeToolGroupEntries[st.activeToolGroupEntries.length - 1];
    if (lastE.kind === "thinking" && lastE.status === "running") existing = lastE;
  }
  if (existing) {
    var prevLen = liveThinkLen(st, existing);
    if (tChunk === "" && prevLen > 0) return;
    if (itemKey) st.thinkItemToId[itemKey] = existing.id;
    var isCumulativeSnapshot = ev.type === "thinking" && (
      ev.full === true
      || (existing.outputPreview && tChunk.length >= prevLen && tChunk.indexOf(existing.outputPreview.slice(0, Math.min(40, existing.outputPreview.length))) === 0)
    );
    var nextLen = isCumulativeSnapshot ? tChunk.length : (prevLen + tChunk.length);
    st.thinkCharCounts[existing.id] = nextLen;
    existing.outputPreview = (isCumulativeSnapshot ? tChunk : (existing.outputPreview + tChunk)).slice(0, 2000);
    existing.summary = fmtChars(nextLen);
    liveEmitToolGroupUpdate(ctx, st.activeToolGroupId, st.activeToolGroupEntries, [{ id: existing.id, summary: existing.summary, outputPreview: existing.outputPreview }]);
  } else {
    var baseThId = "think_" + st.totalMsgBlocks;
    var newThId = (st.thinkCharCounts[baseThId] == null && !st.toolToGroup[baseThId]) ? baseThId : (baseThId + "_" + (st.entrySeq = (st.entrySeq || 0) + 1));
    st.thinkCharCounts[newThId] = tChunk.length;
    if (itemKey) st.thinkItemToId[itemKey] = newThId;
    liveAppendToolEntry(ctx, makeThinkingEntry(newThId, tChunk, "running", 2000), null);
  }
}

function liveFindDiscardThinkTarget(st, itemId) {
  if (itemId != null && itemId !== "") {
    var mappedId = st.thinkItemToId[String(itemId)];
    if (!mappedId) return null;
    var byId = liveFindGroupAndEntryByToolId(st, mappedId);
    return (byId && byId.entry && byId.entry.kind === "thinking" && st.groupBlockIndex[byId.gid] != null) ? byId : null;
  }
  if (st.activeToolGroupId && st.activeToolGroupEntries.length) {
    for (var i = st.activeToolGroupEntries.length - 1; i >= 0; i--) {
      var ae = st.activeToolGroupEntries[i];
      if (ae && ae.kind === "thinking" && ae.status === "running") return { gid: st.activeToolGroupId, entries: st.activeToolGroupEntries, entry: ae };
    }
  }
  var gids = Object.keys(st.groupBlockIndex);
  for (var gi = gids.length - 1; gi >= 0; gi--) {
    var arr = st.groupEntries[gids[gi]];
    if (!Array.isArray(arr)) continue;
    for (var ei = arr.length - 1; ei >= 0; ei--) {
      if (arr[ei] && arr[ei].kind === "thinking" && arr[ei].status === "running") return { gid: gids[gi], entries: arr, entry: arr[ei] };
    }
  }
  return null;
}

function liveHandleDiscardPartial(ctx, ev) {
  var st = ctx.st;
  if (ev.text && st.segText) {
    var delAll = st.segFrozenBlocks + st.segTailCount, trimN = typeof ev.text === "number" ? ev.text : st.segText.length;
    if (trimN >= st.segText.length) {
      st.segText = ""; liveResetSegmentFreeze(st);
      if (delAll > 0) { liveEmitPatchBlocks(ctx, st.msgId, st.segBaseIndex, delAll, []); st.totalMsgBlocks = st.segBaseIndex; }
      if (!liveHasCurrentMsgContent(st)) st.hasAnyContent = false;
    } else if (trimN > 0) {
      st.segText = st.segText.slice(0, st.segText.length - trimN); liveReplaceOpenSegment(ctx, delAll);
    }
  }
  if (ev.think) {
    var found = liveFindDiscardThinkTarget(st, ev.itemId);
    if (found) {
      var thE = found.entry, oldThLen = liveThinkLen(st, thE);
      if (ev.emptyOnly && oldThLen > 0) return;
      var cutTh = typeof ev.think === "number" ? ev.think : oldThLen;
      var newThLen = Math.max(0, oldThLen - cutTh);
      if (newThLen === 0) {
        liveRemoveThinkEntries(ctx, found.gid, function (e) { return e.id === thE.id; });
      } else {
        st.thinkCharCounts[thE.id] = newThLen;
        if (thE.outputPreview.length > newThLen) thE.outputPreview = thE.outputPreview.slice(0, newThLen);
        thE.summary = fmtChars(newThLen);
        liveEmitToolGroupUpdate(ctx, found.gid, found.entries, [{ id: thE.id, summary: thE.summary, outputPreview: thE.outputPreview, status: thE.status }]);
      }
    }
  }
}

// 4c) 工具与权限事件族（tool_use / tool_update / tool_result / perm_request / perm_resolved）
function liveHandleToolUse(ctx, ev) {
  var st = ctx.st;
  if (ev.parent) return;
  noteWrote(st.wroteMap, ev.name, ev.input);
  var closedThinks = st.activeToolGroupId ? liveCloseGroupThinks(ctx, st.activeToolGroupId, false) : [];
  var tuBase = "t_" + st.totalMsgBlocks;
  var tuId = ev.id ? String(ev.id)
    : (!st.toolToGroup[tuBase] ? tuBase : (tuBase + "_" + (st.entrySeq = (st.entrySeq || 0) + 1)));
  var tuEntry = makeToolEntry(tuId, ev.name, ev.input, st.cwd, "", "running");
  st.toolMeta[tuId] = { name: tuEntry.name, rawName: String(ev.name || ""), input: ev.input || null, bg: false };
  liveAppendToolEntry(ctx, tuEntry, closedThinks);
}

function appendBoundedPreview(prev, chunk, cap) {
  var c = cap || 1600, next = (prev || "") + String(chunk || "");
  if (next.length <= c) return next;
  var h = Math.min(400, Math.floor(c / 4));
  return next.slice(0, h) + "\n…\n" + next.slice(-(c - h - 3));
}

function liveHandleToolUpdate(ctx, ev) {
  var st = ctx.st, tid = ev.id || ev.itemId || ev.toolId || "";
  if (ev.parent || !tid) return;
  var uFound = liveFindGroupAndEntryByToolId(st, tid);
  if (!uFound) return;
  var uEntry = uFound.entry, uMeta = st.toolMeta[tid] || {}, updEp = { id: tid }, changed = false;
  if (ev.name || ev.input) {
    if (ev.name) uMeta.rawName = String(ev.name);
    if (ev.input) { uMeta.input = ev.input; noteWrote(st.wroteMap, uMeta.rawName || ev.name || uEntry.name, ev.input); }
    st.toolMeta[tid] = uMeta;
    var newDisp = displayToolName(uMeta.rawName || uEntry.name, ev.input || uMeta.input);
    if (newDisp && newDisp !== uEntry.name) { uEntry.name = newDisp; updEp.name = newDisp; changed = true; }
  }
  if (ev.input) { uEntry.inputPreview = previewToolInput(uMeta.rawName || ev.name || uEntry.name, ev.input); updEp.inputPreview = uEntry.inputPreview; changed = true; }
  var isInc = ev.type === "command_delta" || ev.replace === false || (ev.replace !== true && typeof ev.delta === "string");
  if (isInc) {
    var inc = ev.delta != null ? ev.delta : (ev.output != null ? ev.output : ev.text);
    if (typeof inc === "string" && inc) { uEntry.outputPreview = appendBoundedPreview(uEntry.outputPreview, inc, 1600); updEp.outputPreview = uEntry.outputPreview; changed = true; }
  } else if (typeof ev.output === "string") {
    uEntry.outputPreview = (ev.replace === true && ev.output.length > 1600) ? appendBoundedPreview("", ev.output, 1600) : ev.output.slice(-1600);
    updEp.outputPreview = uEntry.outputPreview; changed = true;
  }
  if (ev.status && (ev.status === "background" || ev.status === "running")) { uEntry.status = ev.status; updEp.status = ev.status; changed = true; }
  if (ev.type !== "command_delta" || ev.name || ev.input) {
    var sum = summarizeToolInput(uMeta.rawName || ev.name || uEntry.name, ev.input || uMeta.input, st.cwd);
    if (sum) { uEntry.summary = sum; updEp.summary = sum; changed = true; }
  }
  if (changed) liveEmitToolGroupUpdate(ctx, uFound.gid, uFound.entries, [updEp]);
}

function liveHandleToolProgress(ctx, ev) {
  var tid = ev.id || ev.toolId || "", msg = String(ev.message || ev.text || "").trim();
  if (!tid || !msg) return;
  var f = liveFindGroupAndEntryByToolId(ctx.st, tid);
  if (!f) return;
  f.entry.summary = clipToolArg(msg);
  liveEmitToolGroupUpdate(ctx, f.gid, f.entries, [{ id: f.entry.id, summary: f.entry.summary }]);
}

function liveHandleToolResult(ctx, ev) {
  var st = ctx.st;
  if (ev.parent) return;
  var gid = st.toolToGroup[ev.id];
  var entries = gid ? (st.groupEntries[gid] || (gid === st.activeToolGroupId ? st.activeToolGroupEntries : null)) : null;
  var tMeta = st.toolMeta[ev.id] || {};
  var resOk = ev.ok !== false;
  var resCancelled = !!ev.cancelled;
  var resText = String(ev.text || "");
  var isBg = !resCancelled && resOk && !tMeta.subEnded && (
    Boolean(ev.isBgLaunch) ||
    isAsyncAgentResult(tMeta.rawName || tMeta.name, tMeta.input, resText, resOk) ||
    isBgShellResult(tMeta.rawName || tMeta.name, tMeta.input, resText, resOk)
  );
  var resStatus = resCancelled ? "cancelled" : (!resOk ? "error" : (isBg ? "background" : "done"));
  tMeta.done = !isBg;
  tMeta.resolvedStatus = resStatus;
  if (tMeta.done) tMeta.input = null; // 工具已完成，释放完整入参对象防长轮次累积内存（B5-04）
  st.toolMeta[ev.id] = tMeta;
  if (isBg) {
    tMeta.bg = true;
    st.lastBgToolId = ev.id;
    if (ev.agentId) st.agToolByAgent[String(ev.agentId)] = ev.id;
    var cidM = resText.match(/(?:ConversationId|conversation_id|conversationId|agentId)["':\s=]+([0-9a-f]{8}-[0-9a-f-]{4,}|[a-zA-Z0-9_-]{4,})/i);
    if (cidM && cidM[1]) st.agToolByAgent[cidM[1]] = ev.id;
  }
  var resEp = null;
  if (gid && entries) {
    for (var rj = 0; rj < entries.length; rj++) {
      if (entries[rj] && entries[rj].id === ev.id) {
        var nextPreview = resText.slice(0, 1600);
        entries[rj] = Object.assign({}, entries[rj], { status: resStatus, outputPreview: nextPreview });
        resEp = { id: ev.id, status: resStatus, outputPreview: nextPreview };
        break;
      }
    }
  }
  if (gid && (gid === st.activeToolGroupId || isBg) && entries) {
    liveEmitToolGroupUpdate(ctx, gid, entries, resEp ? [resEp] : []);
  } else if (gid) {
    liveEmitUpdateBlock(ctx, st.msgId, gid, {
      toolResult: { id: ev.id, ok: resOk, cancelled: resCancelled, text: resText.slice(0, 1600) }
    });
  }
}

function liveHandlePermRequest(ctx, ev) {
  var st = ctx.st;
  liveEnsureAssistantMsg(ctx); liveFinalizeTextSegment(ctx); liveCloseToolGroup(st);
  st.hasAnyContent = true; st.lastAgMark = null;
  var pid = String(ev.id || ("p_" + st.totalMsgBlocks)), permBlkId = st.msgId + ":perm:" + pid;
  if (!st.openPerms) st.openPerms = {};
  st.openPerms[pid] = { msgId: st.msgId, blockId: permBlkId };
  var permToolName = displayToolName(ev.tool || ev.name || "", ev.input);
  if (!ev.tool && !ev.name && permToolName === "Tool") permToolName = "权限确认";
  var blk = {
    blockId: permBlkId, msgId: st.msgId, role: "assistant", type: "perm_card", permId: pid,
    toolName: permToolName || "权限确认", summary: summarizeToolInput(ev.tool || ev.name, ev.input, st.cwd),
    detail: previewJson(ev.input, 1200), decision: "", resolved: false
  };
  if (Number(ev.serverEpoch) > 0) blk.serverEpoch = Number(ev.serverEpoch);
  if (ev.bootId) blk.bootId = String(ev.bootId);
  if (typeof ev.hasAlways === "boolean") blk.hasAlways = ev.hasAlways;
  if (ev.isHumanCheckpoint) blk.isHumanCheckpoint = true;
  var permCwd = String(ev.cwd || (ev.input && (ev.input.cwd || ev.input.dir || ev.input.workingDirectory)) || "").trim();
  if (permCwd) blk.cwd = permCwd;
  var permReason = String(ev.reason || (ev.input && ev.input.reason) || "").trim();
  if (permReason) blk.reason = permReason;
  liveAppendMsgBlock(ctx, blk);
}

function liveHandlePermResolved(ctx, ev) {
  var st = ctx.st;
  var rPid = String(ev.id || "");
  var openRec = st.openPerms && st.openPerms[rPid];
  if (!openRec && !st.msgId) return;
  var targetMsgId = (openRec && typeof openRec === "object") ? openRec.msgId : st.msgId;
  var targetBlkId = (openRec && typeof openRec === "object") ? openRec.blockId : (typeof openRec === "string" ? openRec : (st.msgId + ":perm:" + rPid));
  if (st.openPerms) delete st.openPerms[rPid];
  var pBeh = String(ev.behavior || "done");
  var pDec = (pBeh === "allow" && ev.always) ? "allow_always"
    : (pBeh === "deny" && ev.expired) ? "expired"
    : (pBeh === "deny" && ev.interrupt) ? "interrupt"
    : pBeh;
  liveEmitUpdateBlock(ctx, targetMsgId, targetBlkId, { decision: pDec, resolved: true });
}

// 4d) 后台任务与子代理事件族（sub_progress / sub_text / sub_resume / sub_done / bg_done / ag）
function liveHandleBgSubEvent(ctx, ev) {
  var st = ctx.st;
  var targetTid = ev.toolId || (ev.id ? (st.agToolByAgent[String(ev.id)] || (st.toolToGroup[ev.id] ? ev.id : "")) : "");
  var matchObj = targetTid ? liveFindGroupAndEntryByToolId(st, targetTid) : null;
  if (!matchObj) {
    matchObj = liveFindBgEntryFallback(st, ev.type === "bg_done" ? isShellToolName : isAgentToolName);
  }
  if (!matchObj) return;
  var mEntry = matchObj.entry;
  var mEp = { id: mEntry.id };
  if (ev.type === "sub_progress") {
    var spSum = String(ev.summary || ev.text || "").trim();
    if (spSum) { mEntry.summary = clipToolArg(spSum); mEp.summary = mEntry.summary; }
  } else if (ev.type === "sub_text") {
    var stTxt = String(ev.delta || ev.text || "");
    if (stTxt) { mEntry.outputPreview = (ev.delta ? (mEntry.outputPreview + stTxt) : stTxt).slice(-1600); mEp.outputPreview = mEntry.outputPreview; }
  } else if (ev.type === "sub_resume") {
    mEntry.status = "background"; mEp.status = "background";
  } else {
    var sdSt = (ev.cancelled || ev.status === "stopped" || ev.status === "cancelled") ? "cancelled"
      : (ev.ok === false || ev.status === "failed" || ev.status === "error") ? "error" : "done";
    mEntry.status = sdSt; mEp.status = sdSt;
    var sdMeta = st.toolMeta[mEntry.id] || {};
    sdMeta.subEnded = true; sdMeta.done = true; sdMeta.resolvedStatus = sdSt;
    st.toolMeta[mEntry.id] = sdMeta;
    var sdOut = ev.text || ev.output || ev.summary;
    if (typeof sdOut === "string" && sdOut) { mEntry.outputPreview = sdOut.slice(-1600); mEp.outputPreview = mEntry.outputPreview; }
  }
  liveEmitToolGroupUpdate(ctx, matchObj.gid, matchObj.entries, [mEp]);
}

function liveHandleAgEvent(ctx, ev) {
  var st = ctx.st;
  if (ev.k === "spawn") {
    if (ev.id) { var spTid = ev.toolId || st.lastBgToolId || ""; if (spTid && st.toolToGroup[spTid]) st.agToolByAgent[String(ev.id)] = spTid; }
    return;
  }
  if (ev.k === "resume") {
    var rsTid = ev.toolId || (ev.id ? st.agToolByAgent[String(ev.id)] : "");
    var rsObj = rsTid ? liveFindGroupAndEntryByToolId(st, rsTid) : null;
    if (rsObj) { rsObj.entry.status = "background"; liveEmitToolGroupUpdate(ctx, rsObj.gid, rsObj.entries, [{ id: rsObj.entry.id, status: "background" }]); }
    return;
  }
  if (ev.k !== "done") return;
  var agStL = normalizeAgMarkStatus(ev.status);
  var agToolSt = agStL === "error" ? "error" : (agStL === "stopped" ? "cancelled" : "done");
  var agTid = ev.toolId || (ev.id ? st.agToolByAgent[String(ev.id)] : "");
  var agObj = agTid ? liveFindGroupAndEntryByToolId(st, agTid) : liveFindBgEntryFallback(st, isAgentToolName);
  if (agObj) {
    agObj.entry.status = agToolSt;
    var agMetaEntry = st.toolMeta[agObj.entry.id] || {};
    agMetaEntry.subEnded = true; agMetaEntry.done = true; agMetaEntry.resolvedStatus = agToolSt;
    st.toolMeta[agObj.entry.id] = agMetaEntry;
    var agEp = { id: agObj.entry.id, status: agToolSt };
    if (typeof ev.summary === "string" && ev.summary) { agObj.entry.outputPreview = ev.summary.slice(0, 1600); agEp.outputPreview = agObj.entry.outputPreview; }
    liveEmitToolGroupUpdate(ctx, agObj.gid, agObj.entries, [agEp]);
  }
  if (ev.by && ev.by !== "main") return;
  liveEnsureAssistantMsg(ctx); liveFinalizeTextSegment(ctx); liveCloseToolGroup(st);
  st.hasAnyContent = true;
  var agNameL = String(ev.name || ev.id || "agent"), agTextL = formatAgMarkText(agNameL, agStL, ev.text);
  if (st.lastAgMark && st.lastAgMark.msgId === st.msgId) {
    st.lastAgMark.names.push(agNameL); st.lastAgMark.texts.push(agTextL);
    liveEmitUpdateBlock(ctx, st.msgId, st.lastAgMark.blockId, { name: st.lastAgMark.names.join(" · "), status: agStL, text: st.lastAgMark.texts.join(" · ") });
  } else {
    var agBlockId = st.msgId + ":ag:" + String(ev.id || st.totalMsgBlocks);
    st.lastAgMark = { blockId: agBlockId, msgId: st.msgId, names: [agNameL], texts: [agTextL] };
    liveAppendMsgBlock(ctx, makeAgMarkBlock(agBlockId, st.msgId, agNameL, agStL, agTextL));
  }
}

// 4e) 注记与上下文压缩事件族（hook_ctx / compacting / compacted / compact / plan / diff / note / error）
function liveHandleHookCtx(ctx, ev) {
  var st = ctx.st;
  liveEnsureAssistantMsg(ctx); liveFinalizeTextSegment(ctx); liveCloseToolGroup(st);
  st.hasAnyContent = true; st.lastAgMark = null;
  liveAppendMsgBlock(ctx, makeNoteBlock(st.msgId + ":hook:" + st.totalMsgBlocks, st.msgId, "note", "hookctx", "hookctx", formatHookCtxText(ev.event, ev.text)));
}

function liveHandleNoteOrError(ctx, ev) {
  var st = ctx.st, isRetryErr = ev.type === "error" && !!ev.willRetry;
  liveEnsureAssistantMsg(ctx); liveFinalizeTextSegment(ctx); if (!isRetryErr) liveCloseToolGroup(st);
  st.hasAnyContent = true; st.lastAgMark = null;
  var nk = isRetryErr ? "reconnecting" : (ev.type === "error" ? "" : String(ev.key || (ev.kind === "session_rollout_reset" ? "switched_from" : "")));
  var nText = ev.type === "error"
    ? String(ev.message || "执行出错") + (ev.detail ? "\n" + ev.detail : "")
    : String(ev.text != null ? ev.text : (ev.message != null ? ev.message : ""));
  var nKind = (ev.type === "error" && !isRetryErr) ? "error" : String(ev.kind || "info");
  if (nk && st.noteKeys[nk]) {
    liveEmitUpdateBlock(ctx, st.msgId, st.noteKeys[nk], { text: nText, kind: nKind });
  } else {
    var nbId = st.msgId + ":note:" + (nk || ("i" + st.totalMsgBlocks));
    if (nk) st.noteKeys[nk] = nbId;
    liveAppendMsgBlock(ctx, makeNoteBlock(nbId, st.msgId, "note", nk, nKind, nText));
  }
}

function liveHandleCompaction(ctx, ev) {
  var st = ctx.st, cst = String(ev.status || "").toLowerCase();
  var isStart = ev.type === "compacting" || (ev.type === "compact" && (cst === "running" || cst === "in_progress" || cst === "started"));
  if (isStart) {
    liveHandleNoteOrError(ctx, { type: "note", key: "cmp" + st.cmpGen, kind: "compact", text: String(ev.message || ev.text || "正在压缩上下文…") });
    return;
  }
  var pre = ev.pre != null ? ev.pre : ev.preTokens, post = ev.post != null ? ev.post : ev.postTokens;
  var hasPair = pre != null && post != null && Number(pre) > 0 && Number(post) > 0;
  var estMark = (ev.estimated || ev.approx) ? "~" : "";
  var cmpText = hasPair
    ? ("上下文已压缩：" + fmtComma(pre) + " → " + estMark + fmtComma(post) + " tokens")
    : (ev.summaryLen != null ? ("上下文已压缩（摘要约 " + fmtComma(ev.summaryLen) + " 字）")
    : ((post != null && Number(post) > 0) ? ("上下文已压缩：" + estMark + fmtComma(post) + " tokens") : String(ev.message || ev.text || "上下文已压缩")));
  liveHandleNoteOrError(ctx, { type: "note", key: "cmp" + (st.cmpGen++), kind: "compact", text: cmpText });
}

function liveHandlePlan(ctx, ev) {
  var st = ctx.st;
  if (ev.type === "plan_steps") {
    var steps = Array.isArray(ev.plan) ? ev.plan : (Array.isArray(ev.steps) ? ev.steps : []);
    var expl = ev.explanation ? String(ev.explanation).trim() : "";
    if (!steps.length && !expl) return;
    var doneN = 0, lines = [];
    for (var pi = 0; pi < steps.length; pi++) {
      var sp = steps[pi];
      if (!sp || typeof sp !== "object") continue;
      var sst = String(sp.status || "").toLowerCase(), isDone = sst === "completed" || sst === "done", isProg = sst === "in_progress" || sst === "inprogress";
      if (isDone) doneN++;
      var lbl = String(sp.step || sp.title || sp.subject || sp.content || "").trim();
      if (lbl) lines.push((isDone ? "✓ " : (isProg ? "▶ " : "○ ")) + lbl);
    }
    var hdr = (steps.length ? ("计划步骤 (" + doneN + "/" + steps.length + ")") : "计划步骤") + (expl ? (" · " + expl) : "");
    liveHandleNoteOrError(ctx, { type: "note", key: "plan_steps", kind: "plan", text: lines.length ? (hdr + "\n" + lines.join("\n")) : hdr });
    return;
  }
  var pid = String(ev.itemId || ev.id || st.planItemId || "live"), txt = String(ev.text != null ? ev.text : (ev.delta != null ? ev.delta : ""));
  if (ev.type === "plan_delta") {
    if (!txt) return;
    if (st.planItemId !== pid) { if (st.segText) liveFinalizeTextSegment(ctx); st.planItemId = pid; st.planText = ""; }
    else if (st.segText && st.planActiveId !== pid) liveFinalizeTextSegment(ctx);
    st.planActiveId = pid; st.planText += txt; livePushTextDelta(ctx, txt, false); return;
  }
  if (txt && (st.planItemId !== pid || !st.planText || txt !== st.planText)) {
    var isPref = st.planItemId === pid && !!st.planText && txt.indexOf(st.planText) === 0, tail = isPref ? txt.slice(st.planText.length) : txt;
    if (st.segText && st.planActiveId !== pid) liveFinalizeTextSegment(ctx);
    if (!isPref) liveDropPlanRanges(ctx, pid);
    st.planItemId = pid; st.planActiveId = pid; st.planText = txt;
    if (tail) livePushTextDelta(ctx, tail, !isPref);
  }
  if (ev.status === "completed" && st.planActiveId === pid) liveFinalizeTextSegment(ctx);
}

function liveHandleDiff(ctx, ev) {
  var st = ctx.st, turnKey = String(ev.turnId || ev.id || "cur"), diffKey = "diff:" + turnKey;
  var files = Array.isArray(ev.files) ? ev.files : [], names = [], addN = 0, delN = 0;
  for (var di = 0; di < files.length; di++) {
    var f = files[di], fp = f && typeof f === "object" ? (f.path || f.filePath || "") : String(f || "");
    if (fp) names.push(shortPath(fp, st.cwd));
    if (f && typeof f === "object") { addN += Number(f.added || 0); delN += Number(f.removed || 0); }
  }
  if (!addN && Number(ev.added) > 0) addN = Number(ev.added);
  if (!delN && Number(ev.removed) > 0) delN = Number(ev.removed);
  var hdr = "变更摘要" + (files.length ? (" · " + files.length + " 个文件") : "")
    + ((addN || delN) ? (" (+" + addN + " -" + delN + ")") : (Number(ev.lines) > 0 ? (" (" + ev.lines + " 行)") : ""))
    + (ev.summary ? (" · " + String(ev.summary).trim()) : "");
  var parts = [hdr];
  if (names.length) parts.push(names.slice(0, 6).join(", ") + (names.length > 6 ? (" …+" + (names.length - 6)) : ""));
  if (ev.patchFilePath) parts.push("完整补丁：" + String(ev.patchFilePath));
  liveHandleNoteOrError(ctx, { type: "note", key: diffKey, kind: "diff", text: parts.join("\n") });
  var rawDiff = ev.diff || ev.patch || ev.unifiedDiff || ev.preview || "";
  if (typeof rawDiff === "string" && rawDiff.trim()) {
    var clipped = rawDiff.length > 6000 ? (rawDiff.slice(0, 6000) + "\n…（已截断）") : rawDiff;
    var diffTokens = [];
    if (typeof highlightCode === "function") {
      try { var rTok = highlightCode("diff", clipped, false); if (Array.isArray(rTok)) diffTokens = rTok; }
      catch (_e) { /* 沙箱高亮失败退回素颜 */ }
    }
    var codeBlk = {
      blockId: st.msgId + ":diff:" + turnKey, msgId: st.msgId, role: "assistant", type: "code", lang: "diff",
      code: clipped, tokens: diffTokens, closed: true, lineCount: clipped.split("\n").length || 1,
      truncated: rawDiff.length > 6000 || Number(ev.tier) >= 2 || ev.mode === "collapsed" || ev.mode === "spilled"
    };
    if (!st.diffCodeSlots) st.diffCodeSlots = {};
    if (st.diffCodeSlots[diffKey] != null) liveEmitPatchBlocks(ctx, st.msgId, st.diffCodeSlots[diffKey], 1, [codeBlk]);
    else { st.diffCodeSlots[diffKey] = st.totalMsgBlocks; liveAppendMsgBlock(ctx, codeBlk); }
  }
}

function liveHandleReviewMode(ctx, ev) {
  var txt = ev.active ? "已进入代码审查模式" : (ev.review ? ("代码审查完成：" + String(ev.review).slice(0, 400)) : "已退出代码审查模式");
  liveHandleNoteOrError(ctx, { type: "note", key: "review:" + String(ev.id || "0"), kind: "info", text: txt });
}

// 4f) 轮次生命周期事件族（run_start / run_idle / run_busy / inject / run_end）
function liveHandleRunStart(ctx, ev) {
  var st = ctx.st, cmdText = String(ev.text || "").trim();
  st.startedAt = Number.isFinite(ev.startedAt) ? ev.startedAt : (Number.isFinite(ev.at) ? ev.at : 0);
  st.idle = false;
  st.sys = !!(ev.sys || /^\/(?:model|mode|perm|compact|login|logout|clear|cost|status|help|memory|mcp|hooks|agents|skills|doctor|bug|init|review|terminal-setup)\b/i.test(cmdText));
  if (ev.auto === "bg") {
    liveHandleNoteOrError(ctx, { type: "note", key: "auto-bg-" + st.runId, kind: "info", text: String(ev.text || "后台任务触发自动继续") });
  } else if (ev.auto === "autocompact") {
    liveHandleNoteOrError(ctx, { type: "note", key: "cmp" + st.cmpGen, kind: "compact", text: String(ev.text || "上下文接近上限，正在自动压缩…") });
  } else if (ev.auto !== "idle" && ev.text) {
    liveEmitUserMessage(ctx, ev.text, "0");
  }
  liveEnsureAssistantMsg(ctx);
}

function liveHandleRunIdleBusy(ctx, isIdle) {
  var st = ctx.st;
  st.idle = isIdle;
  if (st.headerEmitted) liveEmitUpdateBlock(ctx, st.msgId, st.msgId + ":head", { badge: isIdle ? "等待中" : "" });
}

function liveHandleInject(ctx, ev) {
  var st = ctx.st;
  if (st.headerEmitted) {
    livePruneEmptyThinks(ctx);
    liveFinalizeTextSegment(ctx);
    liveEmitUpdateBlock(ctx, st.msgId, st.msgId + ":head", { streaming: false });
    liveEmitPatchBlocks(ctx, st.msgId, st.totalMsgBlocks, 0, [makeMsgFooterBlock(st.msgId, st.sys ? "system" : "assistant", st.copyParts.filter(Boolean).join("\n\n"), st.copyTruncated)]);
  }
  st.headerEmitted = false; st.msgId = ""; st.sys = false;
  liveEmitUserMessage(ctx, ev.text || "", String(st.turnSeq + 1));
  liveEnsureAssistantMsg(ctx);
}

function liveHandleRunEnd(ctx, ev) {
  var st = ctx.st, cut = !!(ev.aborted && !ev.retired), bad = !!ev.failed;
  st.ended = true;
  if (!st.headerEmitted) return;
  if (ev.localCommand && ev.resultText) livePushTextDelta(ctx, String(ev.resultText), false);
  livePruneEmptyThinks(ctx);
  if (!st.hasAnyContent && !cut && !bad && !ev.retired) livePushTextDelta(ctx, "（无输出）", false);
  liveFinalizeTextSegment(ctx);
  var openPermKeys = Object.keys(st.openPerms || {});
  for (var opi = 0; opi < openPermKeys.length; opi++) {
    var opRec = st.openPerms[openPermKeys[opi]];
    if (!opRec) continue;
    liveEmitUpdateBlock(ctx, typeof opRec === "object" ? opRec.msgId : st.msgId, typeof opRec === "object" ? opRec.blockId : opRec, { decision: "stopped", resolved: true });
  }
  st.openPerms = {};

  var endGroupIds = Object.keys(st.groupEntries);
  for (var egi = 0; egi < endGroupIds.length; egi++) {
    var egId = endGroupIds[egi], egList = st.groupEntries[egId];
    if (!Array.isArray(egList)) continue;
    var endEps = [];
    for (var ei = 0; ei < egList.length; ei++) {
      var ee = egList[ei];
      if (!ee || ee.status !== "running" || (st.toolMeta[ee.id] && st.toolMeta[ee.id].done)) continue;
      ee.status = (ee.kind === "thinking") ? "done" : (bad ? "error" : cut ? "interrupted" : "done");
      endEps.push({ id: ee.id, status: ee.status });
    }
    if (endEps.length || egId === st.activeToolGroupId) liveEmitToolGroupUpdate(ctx, egId, egList, endEps);
  }
  if ((bad || cut) && st.noteKeys && st.noteKeys["cmp" + st.cmpGen]) {
    liveEmitUpdateBlock(ctx, st.msgId, st.noteKeys["cmp" + st.cmpGen], { text: cut ? "上下文压缩已中断" : "上下文压缩失败", kind: "compact" });
    st.cmpGen++;
  }
  if (bad && ev.error) liveAppendMsgBlock(ctx, makeNoteBlock(st.msgId + ":note:err", st.msgId, "note", "error", "error", String(ev.error)));
  if (cut) liveAppendMsgBlock(ctx, makeNoteBlock(st.msgId + ":incomplete", st.msgId, "note", "incomplete", "incomplete", "已中断"));
  var dur = (typeof ev.durationMs === "number" && Number.isFinite(ev.durationMs) && ev.durationMs > 0) ? ev.durationMs
    : (typeof ev.at === "number" && Number.isFinite(ev.at) && st.startedAt > 0 && ev.at > st.startedAt ? ev.at - st.startedAt : 0);
  var headPatch = { streaming: false };
  if (dur > 0) headPatch.badge = "用时 " + fmtDur(dur, true);
  else if (st.idle) headPatch.badge = "";
  liveEmitUpdateBlock(ctx, st.msgId, st.msgId + ":head", headPatch);
  liveEmitPatchBlocks(ctx, st.msgId, st.totalMsgBlocks, 0, [makeMsgFooterBlock(st.msgId, st.sys ? "system" : "assistant", st.copyParts.filter(Boolean).join("\n\n"), st.copyTruncated)]);
  st.totalMsgBlocks++;
}

function reduceLiveEvent(st, ev) {
  var out = [];
  if (!st || !ev || typeof ev !== "object") return out;
  var sid = ev.sessionId || st.sessionId || "";
  if (ev.sessionId) st.sessionId = ev.sessionId;
  var ctx = { st: st, out: out, sid: sid, epoch: st.schemaEpoch };
  switch (ev.type) {
    case "init":
      if (ev.switchedFrom && !st.noteKeys["acp-session-switched"]) {
        liveHandleNoteOrError(ctx, { type: "note", key: "switched_from", kind: "session_rollout_reset", text: String(ev.message || ev.text || "历史会话上下文已重置，已自动切换到新线程续聊。") });
      }
      break;
    case "run_start": liveHandleRunStart(ctx, ev); break;
    case "run_idle": liveHandleRunIdleBusy(ctx, true); break;
    case "run_busy": liveHandleRunIdleBusy(ctx, false); break;
    case "inject": liveHandleInject(ctx, ev); break;
    case "run_end": liveHandleRunEnd(ctx, ev); break;
    case "delta":
    case "text_delta": if (ev.text) { if (st.planActiveId) liveFinalizeTextSegment(ctx); livePushTextDelta(ctx, ev.text, false); } break;
    case "assistant_text": if (ev.text) { if (st.planActiveId) liveFinalizeTextSegment(ctx); livePushTextDelta(ctx, ev.text, true); } break;
    case "thinking_delta":
    case "thinking": liveHandleThinking(ctx, ev); break;
    case "discard_partial": liveHandleDiscardPartial(ctx, ev); break;
    case "tool_use": liveHandleToolUse(ctx, ev); break;
    case "tool_update":
    case "command_delta": liveHandleToolUpdate(ctx, ev); break;
    case "tool_progress": liveHandleToolProgress(ctx, ev); break;
    case "tool_result": liveHandleToolResult(ctx, ev); break;
    case "perm_request": liveHandlePermRequest(ctx, ev); break;
    case "perm_resolved": liveHandlePermResolved(ctx, ev); break;
    case "sub_progress":
    case "sub_text":
    case "sub_resume":
    case "sub_done":
    case "bg_done": liveHandleBgSubEvent(ctx, ev); break;
    case "ag": liveHandleAgEvent(ctx, ev); break;
    case "hook_ctx": liveHandleHookCtx(ctx, ev); break;
    case "compacting":
    case "compacted":
    case "compact":
    case "context_compacted": liveHandleCompaction(ctx, ev); break;
    case "plan_delta":
    case "plan":
    case "plan_steps": liveHandlePlan(ctx, ev); break;
    case "diff_updated":
    case "codex_diff": liveHandleDiff(ctx, ev); break;
    case "review_mode": liveHandleReviewMode(ctx, ev); break;
    case "note":
    case "error": liveHandleNoteOrError(ctx, ev); break;
    default: break;
  }
  return out;
}

// ── 5. 补丁应用（单写边界：纯函数产出下一版文档快照，不改入参）──────
function findMsgBlockRange(list, msgId) {
  var first = -1, count = 0;
  for (var i = 0; i < list.length; i++) {
    if (list[i].msgId === msgId) {
      if (first < 0) first = i;
      count++;
    }
  }
  return { first: first, count: count };
}

function applyEntryPatchesToItems(items, patches) {
  var next = Array.isArray(items) ? items.slice() : [];
  for (var pi = 0; pi < patches.length; pi++) {
    var ep = patches[pi];
    if (!ep || !ep.id) continue;
    var idx = -1;
    for (var k = 0; k < next.length; k++) if (next[k] && next[k].id === ep.id) { idx = k; break; }
    if (idx >= 0) {
      var m = Object.assign({}, next[idx]);
      var flds = ["kind", "name", "summary", "inputPreview", "outputPreview", "status"];
      var clearable = { summary: 1, inputPreview: 1, outputPreview: 1 };
      for (var fi = 0; fi < flds.length; fi++) {
        var fk = flds[fi];
        if (Object.prototype.hasOwnProperty.call(ep, fk) && ep[fk] != null && (clearable[fk] || ep[fk] !== "")) m[fk] = ep[fk];
      }
      next[idx] = m;
    } else {
      next.push({
        id: String(ep.id), kind: ep.kind || "tool", name: ep.name || "",
        summary: ep.summary || "", inputPreview: ep.inputPreview || "",
        outputPreview: ep.outputPreview || "", status: ep.status || "done"
      });
    }
  }
  return next;
}

/** 纯函数客户端等价归约器（供网关契约测试与 Java BlockReducer 双向对拍） */
function applyNativePatch(state, ev) {
  var st = state || { schemaEpoch: 1, blocks: [] };
  if (!ev || typeof ev !== "object") return st;
  if (ev.type === "reset_live") {
    var ne = Number(ev.schemaEpoch || 0);
    if (ne > st.schemaEpoch) {
      return { schemaEpoch: ne, blocks: st.blocks.filter(function (b) { return !String(b.msgId || "").startsWith("live:"); }) };
    }
    return st;
  }
  if (ev.schemaEpoch != null && Number(ev.schemaEpoch) < st.schemaEpoch) {
    return st; // 丢弃乱序/过时 schemaEpoch
  }
  var nextEpoch = ev.schemaEpoch != null ? Math.max(st.schemaEpoch, Number(ev.schemaEpoch)) : st.schemaEpoch;
  var list = st.blocks.slice();

  if (ev.type === "patch_blocks") {
    var mid = String(ev.msgId || "");
    var range = findMsgBlockRange(list, mid);
    var incoming = Array.isArray(ev.blocks) ? ev.blocks : [];
    if (range.first < 0) {
      list = list.concat(incoming);
    } else if (Number(ev.fromIndex || 0) === 0 && Number(ev.deleteCount || 0) === 0 && incoming.length && incoming[0].blockId === list[range.first].blockId) {
      list.splice.apply(list, [range.first, range.count].concat(incoming));
    } else {
      var from = Math.max(0, Math.min(range.count, Number(ev.fromIndex || 0)));
      var del = Math.max(0, Math.min(range.count - from, Number(ev.deleteCount || 0)));
      list.splice.apply(list, [range.first + from, del].concat(incoming));
    }
    return { schemaEpoch: nextEpoch, blocks: list };
  }

  if (ev.type === "update_block") {
    var bid = String(ev.blockId || "");
    var patch = ev.patch || {};
    for (var j = 0; j < list.length; j++) {
      if (list[j].blockId !== bid) continue;
      var cur = Object.assign({}, list[j]);
      if (patch.toolResult && cur.type === "tool_group" && Array.isArray(cur.items)) {
        var tr = patch.toolResult;
        cur.items = cur.items.map(function (it) {
          if (it.id !== tr.id) return it;
          return Object.assign({}, it, {
            status: tr.cancelled ? "cancelled" : (tr.ok === false ? "error" : "done"),
            outputPreview: tr.text || ""
          });
        });
        var meta = summarizeGroupTitle(cur.items);
        cur.title = meta.title; cur.summary = meta.summary; cur.status = meta.status;
      } else if (cur.type === "tool_group" && (Array.isArray(patch.entryPatches) || (patch.entryPatch && typeof patch.entryPatch === "object"))) {
        var epList = Array.isArray(patch.entryPatches) ? patch.entryPatches : [patch.entryPatch];
        cur.items = applyEntryPatchesToItems(cur.items, epList);
        var metaEp = summarizeGroupTitle(cur.items);
        cur.title = patch.title != null ? patch.title : metaEp.title;
        cur.summary = patch.summary != null ? patch.summary : metaEp.summary;
        cur.status = patch.status != null ? patch.status : metaEp.status;
      } else {
        Object.assign(cur, patch);
      }
      list[j] = cur;
      break;
    }
    return { schemaEpoch: nextEpoch, blocks: list };
  }

  if (ev.type === "reset_msg") {
    var rep = Array.isArray(ev.blocks) ? ev.blocks : [];
    var rRange = findMsgBlockRange(list, String(ev.msgId || ""));
    if (rRange.first < 0) list = list.concat(rep);
    else list.splice.apply(list, [rRange.first, rRange.count].concat(rep));
    return { schemaEpoch: nextEpoch, blocks: list };
  }

  return { schemaEpoch: nextEpoch, blocks: list };
}

// ── 6. 经典脚本导出表 ──────────────────────────────────────────────
Object.assign(exports, {
  SCHEMA_VERSION: SCHEMA_VERSION, fmtDur: fmtDur, fmtChars: fmtChars, fmtComma: fmtComma, shortPath: shortPath,
  displayToolName: displayToolName, isAsyncAgentResult: isAsyncAgentResult, isBgShellResult: isBgShellResult,
  summarizeToolInput: summarizeToolInput, summarizeGroupTitle: summarizeGroupTitle, safeSplit: safeSplit,
  stabilizeStreamTail: stabilizeStreamTail, parseInline: parseInline, texToUnicodeSpans: texToUnicodeSpans,
  isComplexMath: isComplexMath, parseMarkdownBlocks: parseMarkdownBlocks, itemsToBlocks: itemsToBlocks,
  createLiveTurnState: createLiveTurnState, reduceLiveEvent: reduceLiveEvent, applyNativePatch: applyNativePatch
});
