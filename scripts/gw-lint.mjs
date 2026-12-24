#!/usr/bin/env node
// gw-lint.mjs —— Gateway 双图依赖、边界、体积与测试卫生静态门禁（零外部依赖）
// 必须运行在启用 V8 ESM 解析的 Node 环境：node --experimental-vm-modules scripts/gw-lint.mjs
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { fileURLToPath } from "node:url";
import {
  buildBracketPairs,
  checkExternalSpecifiers,
  checkLayerHierarchy,
  checkEmptyCatches,
  checkEmptyPromiseCatches,
  checkCommentOnlyEmptyCatches,
  checkTopLevelSideEffects,
  checkEngineIsolationWall,
} from "./gw-lint-rules.mjs";

const DEFAULT_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");

export const SOFT_LINE_LIMIT = 600;
export const HARD_LINE_LIMIT = 1000;
export const LEGACY_WAVE_TEST_RE = /^(fix-|wave|audit|meta-|a06|stab|v0\d|p[0-4]-|batch\d|review-|r\d+-)/;

const REGEX_BEFORE_KEYWORDS = new Set([
  "return", "throw", "case", "delete", "void", "typeof",
  "in", "instanceof", "new", "of", "await", "yield",
  "else", "do", "export", "default",
]);
const STMT_COND_KEYWORDS = new Set(["if", "while", "for", "with"]);

function toPosix(p) {
  return p.replace(/\\/g, "/");
}

function relPosix(rootDir, absPath) {
  return toPosix(path.relative(rootDir, absPath));
}

function walkFiles(dir, pred, out = []) {
  if (!fs.existsSync(dir)) return out;
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) walkFiles(full, pred, out);
    else if (pred(full, entry.name)) out.push(full);
  }
  return out;
}

export function lineCount(src) {
  if (!src) return 0;
  const lines = src.split("\n");
  return lines[lines.length - 1] === "" ? lines.length - 1 : lines.length;
}

function isIdentStart(ch) {
  if (!ch) return false;
  const code = ch.charCodeAt(0);
  if ((code >= 65 && code <= 90) || (code >= 97 && code <= 122) || code === 95 || code === 36) return true;
  if (code >= 128) return /[\p{ID_Start}$_]/u.test(ch);
  return false;
}

function isIdentPart(ch) {
  if (!ch) return false;
  const code = ch.charCodeAt(0);
  if (
    (code >= 65 && code <= 90) ||
    (code >= 97 && code <= 122) ||
    (code >= 48 && code <= 57) ||
    code === 95 ||
    code === 36
  ) {
    return true;
  }
  if (code >= 128) return /[\p{ID_Continue}$\u200C\u200D]/u.test(ch);
  return false;
}

function isLineTerminator(ch) {
  return ch === "\n" || ch === "\r" || ch === "\u2028" || ch === "\u2029";
}

function readEscape(src, pos, lineObj) {
  // pos points to char right after '\'
  const n = src.length;
  if (pos >= n) return { value: "", next: pos };
  const ch = src[pos];
  if (ch === "\r") {
    lineObj.line++;
    return { value: "", next: src[pos + 1] === "\n" ? pos + 2 : pos + 1 };
  }
  if (ch === "\n" || ch === "\u2028" || ch === "\u2029") {
    lineObj.line++;
    return { value: "", next: pos + 1 };
  }
  switch (ch) {
    case "n": return { value: "\n", next: pos + 1 };
    case "r": return { value: "\r", next: pos + 1 };
    case "t": return { value: "\t", next: pos + 1 };
    case "b": return { value: "\b", next: pos + 1 };
    case "f": return { value: "\f", next: pos + 1 };
    case "v": return { value: "\v", next: pos + 1 };
    case "0": return { value: "\0", next: pos + 1 };
    case "x": {
      const hex = src.slice(pos + 1, pos + 3);
      if (/^[0-9a-fA-F]{2}$/.test(hex)) return { value: String.fromCharCode(parseInt(hex, 16)), next: pos + 3 };
      return { value: ch, next: pos + 1 };
    }
    case "u": {
      if (src[pos + 1] === "{") {
        const end = src.indexOf("}", pos + 2);
        if (end > pos + 2) {
          const hex = src.slice(pos + 2, end);
          if (/^[0-9a-fA-F]+$/.test(hex)) {
            const cp = parseInt(hex, 16);
            if (cp <= 0x10ffff) return { value: String.fromCodePoint(cp), next: end + 1 };
          }
        }
        return { value: ch, next: pos + 1 };
      }
      const hex = src.slice(pos + 1, pos + 5);
      if (/^[0-9a-fA-F]{4}$/.test(hex)) return { value: String.fromCharCode(parseInt(hex, 16)), next: pos + 5 };
      return { value: ch, next: pos + 1 };
    }
    default:
      return { value: ch, next: pos + 1 };
  }
}

/**
 * Proper JS lexical scanner:
 * - Skips hashbang, // line comments, /* *\/ block comments, '...' / "..." strings,
 *   regex literals (with [...] class tracking & regex-vs-division disambiguation),
 *   and static text inside `...` templates.
 * - Recursively tokenizes real JS expressions inside `${...}` template interpolations
 *   (including arbitrarily nested templates and brace blocks).
 *
 * Returns:
 * - tokens: token array
 * - dynamicImports: Array<{ kind: "literal", specifier, line } | { kind: "non-literal", expr, line }>
 * - staticImportLines: Map<string, number> (first 1-based line number per static import/export specifier)
 */
export function scanJsModule(src) {
  const tokens = [];
  const n = src.length;
  const lineObj = { line: 1 };
  let i = 0;

  // Hashbang at byte 0
  if (src[0] === "#" && src[1] === "!") {
    i = 2;
    while (i < n && !isLineTerminator(src[i])) i++;
  }

  let exprAllowed = true;
  const parenStack = [];
  const templateStack = [];

  function emit(type, value, raw, line, start, end) {
    tokens.push({ type, value, raw, line, start, end });
  }

  function prevToken() {
    return tokens.length ? tokens[tokens.length - 1] : null;
  }

  function advanceNewline() {
    const ch = src[i];
    if (ch === "\r" && src[i + 1] === "\n") {
      i += 2;
      lineObj.line++;
    } else if (isLineTerminator(ch)) {
      i++;
      lineObj.line++;
    }
  }

  function scanTemplateChunk(isStart) {
    const startIdx = i;
    const startLine = lineObj.line;
    i++; // skip opening '`' or closing '}' of interpolation
    let value = "";
    while (i < n) {
      const ch = src[i];
      if (ch === "\\") {
        const esc = readEscape(src, i + 1, lineObj);
        value += esc.value;
        i = esc.next;
        continue;
      }
      if (ch === "`") {
        i++;
        const raw = src.slice(startIdx, i);
        if (isStart) {
          emit("template_no_sub", value, raw, startLine, startIdx, i);
        } else {
          templateStack.pop();
          emit("template_tail", value, raw, startLine, startIdx, i);
        }
        exprAllowed = false;
        return;
      }
      if (ch === "$" && src[i + 1] === "{") {
        i += 2;
        const raw = src.slice(startIdx, i);
        if (isStart) {
          templateStack.push({ braceDepth: 0 });
          emit("template_head", value, raw, startLine, startIdx, i);
        } else {
          // Staying in same template frame with braceDepth reset to 0
          emit("template_middle", value, raw, startLine, startIdx, i);
        }
        exprAllowed = true;
        return;
      }
      if (isLineTerminator(ch)) {
        if (ch === "\r" && src[i + 1] === "\n") {
          value += "\n";
          i += 2;
          lineObj.line++;
        } else {
          value += ch === "\r" ? "\n" : ch;
          i++;
          lineObj.line++;
        }
        continue;
      }
      value += ch;
      i++;
    }
    // Unterminated template safeguard
    const raw = src.slice(startIdx, i);
    emit(isStart ? "template_no_sub" : "template_tail", value, raw, startLine, startIdx, i);
    if (!isStart && templateStack.length) templateStack.pop();
    exprAllowed = false;
  }

  while (i < n) {
    const ch = src[i];

    // Whitespace & line terminators
    if (ch === " " || ch === "\t" || ch === "\v" || ch === "\f" || ch === "\u00a0" || ch === "\ufeff") {
      i++;
      continue;
    }
    if (isLineTerminator(ch)) {
      advanceNewline();
      continue;
    }

    // Comments or regex or division
    if (ch === "/") {
      const next = src[i + 1];
      if (next === "/") {
        i += 2;
        while (i < n && !isLineTerminator(src[i])) i++;
        continue;
      }
      if (next === "*") {
        i += 2;
        while (i < n) {
          if (src[i] === "*" && src[i + 1] === "/") {
            i += 2;
            break;
          }
          if (isLineTerminator(src[i])) advanceNewline();
          else i++;
        }
        continue;
      }
      if (exprAllowed) {
        const startIdx = i;
        const startLine = lineObj.line;
        i++; // skip opening '/'
        let inClass = false;
        while (i < n) {
          const rc = src[i];
          if (rc === "\\") {
            if (i + 1 < n && !isLineTerminator(src[i + 1])) i += 2;
            else i++;
            continue;
          }
          if (rc === "[" && !inClass) {
            inClass = true;
            i++;
            continue;
          }
          if (rc === "]" && inClass) {
            inClass = false;
            i++;
            continue;
          }
          if (rc === "/" && !inClass) {
            i++;
            break;
          }
          if (isLineTerminator(rc)) break;
          i++;
        }
        while (i < n && /[a-zA-Z]/.test(src[i])) i++;
        const raw = src.slice(startIdx, i);
        emit("regex", raw, raw, startLine, startIdx, i);
        exprAllowed = false;
        continue;
      }
      const startLine = lineObj.line;
      if (next === "=") {
        emit("punct", "/=", "/=", startLine, i, i + 2);
        i += 2;
      } else {
        emit("punct", "/", "/", startLine, i, i + 1);
        i++;
      }
      exprAllowed = true;
      continue;
    }

    // String literals
    if (ch === "'" || ch === '"') {
      const quote = ch;
      const startIdx = i;
      const startLine = lineObj.line;
      i++;
      let value = "";
      while (i < n && src[i] !== quote) {
        if (src[i] === "\\") {
          const esc = readEscape(src, i + 1, lineObj);
          value += esc.value;
          i = esc.next;
          continue;
        }
        if (isLineTerminator(src[i])) break;
        value += src[i];
        i++;
      }
      if (i < n && src[i] === quote) i++;
      emit("string", value, src.slice(startIdx, i), startLine, startIdx, i);
      exprAllowed = false;
      continue;
    }

    // Template literals
    if (ch === "`") {
      scanTemplateChunk(true);
      continue;
    }

    // Template interpolation close '}' vs normal '}'
    if (ch === "}") {
      if (templateStack.length > 0 && templateStack[templateStack.length - 1].braceDepth === 0) {
        scanTemplateChunk(false);
        continue;
      }
      if (templateStack.length > 0) templateStack[templateStack.length - 1].braceDepth--;
      emit("punct", "}", "}", lineObj.line, i, i + 1);
      exprAllowed = true;
      i++;
      continue;
    }

    if (ch === "{") {
      if (templateStack.length > 0) templateStack[templateStack.length - 1].braceDepth++;
      emit("punct", "{", "{", lineObj.line, i, i + 1);
      exprAllowed = true;
      i++;
      continue;
    }

    // Numbers (including .5)
    if ((ch >= "0" && ch <= "9") || (ch === "." && src[i + 1] >= "0" && src[i + 1] <= "9")) {
      const startIdx = i;
      const startLine = lineObj.line;
      if (ch === "0" && (src[i + 1] === "x" || src[i + 1] === "X" || src[i + 1] === "o" || src[i + 1] === "O" || src[i + 1] === "b" || src[i + 1] === "B")) {
        i += 2;
        while (i < n && /[0-9a-fA-F_]/.test(src[i])) i++;
        if (src[i] === "n") i++;
      } else {
        while (i < n && /[0-9_]/.test(src[i])) i++;
        if (src[i] === ".") {
          i++;
          while (i < n && /[0-9_]/.test(src[i])) i++;
        }
        if (src[i] === "e" || src[i] === "E") {
          i++;
          if (src[i] === "+" || src[i] === "-") i++;
          while (i < n && /[0-9_]/.test(src[i])) i++;
        }
        if (src[i] === "n") i++;
      }
      const raw = src.slice(startIdx, i);
      emit("number", raw, raw, startLine, startIdx, i);
      exprAllowed = false;
      continue;
    }

    // Private identifiers (#foo) & identifiers / keywords
    if ((ch === "#" && isIdentStart(src[i + 1])) || isIdentStart(ch)) {
      const startIdx = i;
      const startLine = lineObj.line;
      const prev = prevToken();
      if (ch === "#") i++;
      i++;
      while (i < n && isIdentPart(src[i])) i++;
      const value = src.slice(startIdx, i);
      emit("ident", value, value, startLine, startIdx, i);
      const isProp = prev && prev.type === "punct" && (prev.value === "." || prev.value === "?.");
      exprAllowed = !isProp && REGEX_BEFORE_KEYWORDS.has(value);
      continue;
    }

    // Parentheses (track if/while/for/with condition parens for regex disambiguation)
    if (ch === "(") {
      const prev = prevToken();
      const prevPrev = tokens.length >= 2 ? tokens[tokens.length - 2] : null;
      const isProp = prevPrev && prevPrev.type === "punct" && (prevPrev.value === "." || prevPrev.value === "?.");
      const afterStmtCond = Boolean(prev && prev.type === "ident" && !isProp && STMT_COND_KEYWORDS.has(prev.value));
      parenStack.push({ afterStmtCond });
      emit("punct", "(", "(", lineObj.line, i, i + 1);
      exprAllowed = true;
      i++;
      continue;
    }

    if (ch === ")") {
      const info = parenStack.pop();
      emit("punct", ")", ")", lineObj.line, i, i + 1);
      exprAllowed = Boolean(info && info.afterStmtCond);
      i++;
      continue;
    }

    if (ch === "[") {
      emit("punct", "[", "[", lineObj.line, i, i + 1);
      exprAllowed = true;
      i++;
      continue;
    }

    if (ch === "]") {
      emit("punct", "]", "]", lineObj.line, i, i + 1);
      exprAllowed = false;
      i++;
      continue;
    }

    // Multi-char and single-char punctuators
    const startLine = lineObj.line;
    const s3 = src.slice(i, i + 3);
    const s2 = src.slice(i, i + 2);
    let punct = ch;
    if (s3 === "..." || s3 === "===" || s3 === "!==" || s3 === ">>>" || s3 === "**=" || s3 === "<<=" || s3 === ">>=" || s3 === "&&=" || s3 === "||=" || s3 === "??=") {
      if (src.slice(i, i + 4) === ">>>=") punct = ">>>=";
      else punct = s3;
    } else if (
      s2 === "?." && !(src[i + 2] >= "0" && src[i + 2] <= "9")
    ) {
      punct = "?.";
    } else if (
      s2 === "=>" || s2 === "++" || s2 === "--" || s2 === "&&" || s2 === "||" || s2 === "??" ||
      s2 === "==" || s2 === "!=" || s2 === "<=" || s2 === ">=" || s2 === "<<" || s2 === ">>" ||
      s2 === "**" || s2 === "+=" || s2 === "-=" || s2 === "*=" || s2 === "%=" || s2 === "&=" ||
      s2 === "|=" || s2 === "^="
    ) {
      punct = s2;
    }
    emit("punct", punct, punct, startLine, i, i + punct.length);
    i += punct.length;
    if (punct === "." || punct === "?." || punct === "++" || punct === "--") {
      exprAllowed = false;
    } else {
      exprAllowed = true;
    }
  }

  // Extract dynamic import(...) call expressions and static import/export line locations
  const dynamicImports = [];
  const staticImportLines = new Map();

  for (let idx = 0; idx < tokens.length; idx++) {
    const tok = tokens[idx];
    if (tok.type !== "ident") continue;
    const prev = idx > 0 ? tokens[idx - 1] : null;
    if (prev && prev.type === "punct" && (prev.value === "." || prev.value === "?.")) continue;

    if (tok.value === "import") {
      const next = tokens[idx + 1];
      if (!next) continue;

      // Dynamic import(...)
      if (next.type === "punct" && next.value === "(") {
        let depth = 0;
        let closeIdx = -1;
        let firstArgEnd = -1;
        for (let j = idx + 2; j < tokens.length; j++) {
          const t = tokens[j];
          if (t.type === "punct" && (t.value === "(" || t.value === "[" || t.value === "{")) {
            depth++;
          } else if (t.type === "template_head") {
            depth++;
          } else if (t.type === "punct" && (t.value === ")" || t.value === "]" || t.value === "}")) {
            if (depth === 0 && t.value === ")") {
              closeIdx = j;
              if (firstArgEnd === -1) firstArgEnd = j;
              break;
            }
            depth--;
          } else if (t.type === "template_tail") {
            depth--;
          } else if (depth === 0 && firstArgEnd === -1 && t.type === "punct" && t.value === ",") {
            firstArgEnd = j;
          }
        }
        if (closeIdx === -1) continue;
        // Skip object/class method definitions: `import(x) { ... }`
        const afterClose = tokens[closeIdx + 1];
        if (afterClose && afterClose.type === "punct" && afterClose.value === "{") continue;

        const argTokens = tokens.slice(idx + 2, firstArgEnd);
        if (
          argTokens.length === 1 &&
          (argTokens[0].type === "string" || argTokens[0].type === "template_no_sub")
        ) {
          dynamicImports.push({
            kind: "literal",
            specifier: argTokens[0].value,
            line: tok.line,
          });
        } else {
          const expr = argTokens.map((t) => t.raw ?? t.value).join(" ").trim();
          dynamicImports.push({
            kind: "non-literal",
            expr,
            line: tok.line,
          });
        }
        continue;
      }

      // Static side-effect import "spec"
      if (next.type === "string") {
        if (!staticImportLines.has(next.value)) staticImportLines.set(next.value, tok.line);
        continue;
      }

      // Static import ... from "spec" (skip import.meta)
      if (!(next.type === "punct" && next.value === ".")) {
        let braceDepth = 0;
        for (let k = idx + 1; k < tokens.length; k++) {
          const t = tokens[k];
          if (t.type === "punct" && t.value === "{") braceDepth++;
          else if (t.type === "punct" && t.value === "}") braceDepth = Math.max(0, braceDepth - 1);
          else if (braceDepth === 0 && t.type === "punct" && t.value === ";") break;
          else if (braceDepth === 0 && t.type === "ident" && (t.value === "import" || t.value === "export")) break;
          else if (braceDepth === 0 && t.type === "ident" && t.value === "from" && tokens[k + 1]?.type === "string") {
            const spec = tokens[k + 1].value;
            if (!staticImportLines.has(spec)) staticImportLines.set(spec, tok.line);
            break;
          }
        }
      }
      continue;
    }

    // Static re-export: export { ... } from "spec" / export * from "spec" / export * as ns from "spec"
    if (tok.value === "export") {
      const next = tokens[idx + 1];
      if (!next) continue;
      if (next.type === "punct" && next.value === "{") {
        let braceDepth = 1;
        let k = idx + 2;
        while (k < tokens.length && braceDepth > 0) {
          if (tokens[k].type === "punct" && tokens[k].value === "{") braceDepth++;
          else if (tokens[k].type === "punct" && tokens[k].value === "}") braceDepth--;
          k++;
        }
        if (braceDepth === 0 && tokens[k]?.type === "ident" && tokens[k].value === "from" && tokens[k + 1]?.type === "string") {
          const spec = tokens[k + 1].value;
          if (!staticImportLines.has(spec)) staticImportLines.set(spec, tok.line);
        }
      } else if (next.type === "punct" && next.value === "*") {
        if (tokens[idx + 2]?.type === "ident" && tokens[idx + 2].value === "from" && tokens[idx + 3]?.type === "string") {
          const spec = tokens[idx + 3].value;
          if (!staticImportLines.has(spec)) staticImportLines.set(spec, tok.line);
        } else if (
          tokens[idx + 2]?.type === "ident" &&
          tokens[idx + 2].value === "as" &&
          tokens[idx + 4]?.type === "ident" &&
          tokens[idx + 4].value === "from" &&
          tokens[idx + 5]?.type === "string"
        ) {
          const spec = tokens[idx + 5].value;
          if (!staticImportLines.has(spec)) staticImportLines.set(spec, tok.line);
        }
      }
    }
  }

  return { tokens, dynamicImports, staticImportLines };
}

function resolveRelativeSpecifier(rootDir, fromRelPath, spec) {
  const cleanSpec = spec.replace(/[?#].*$/, "");
  const fromAbs = path.join(rootDir, fromRelPath);
  return relPosix(rootDir, path.resolve(path.dirname(fromAbs), cleanSpec));
}

function isRelativeSpecifier(spec) {
  return spec.startsWith("./") || spec.startsWith("../");
}

function isTestsPath(relPath) {
  return relPath === "gateway/tests" || relPath.startsWith("gateway/tests/");
}

/** Tarjan's strongly connected components (returns only non-singleton SCCs, size > 1). */
export function computeSccs(nodes, adj) {
  let index = 0;
  const stack = [];
  const onStack = new Set();
  const idxMap = new Map();
  const lowMap = new Map();
  const sccs = [];

  function strongconnect(v) {
    idxMap.set(v, index);
    lowMap.set(v, index);
    index++;
    stack.push(v);
    onStack.add(v);

    const neighbors = [...(adj.get(v) || [])].sort();
    for (const w of neighbors) {
      if (!adj.has(w)) continue;
      if (!idxMap.has(w)) {
        strongconnect(w);
        lowMap.set(v, Math.min(lowMap.get(v), lowMap.get(w)));
      } else if (onStack.has(w)) {
        lowMap.set(v, Math.min(lowMap.get(v), idxMap.get(w)));
      }
    }

    if (lowMap.get(v) === idxMap.get(v)) {
      const scc = [];
      let w;
      do {
        w = stack.pop();
        onStack.delete(w);
        scc.push(w);
      } while (w !== v);
      if (scc.length > 1) sccs.push(scc.sort());
    }
  }

  for (const node of nodes) {
    if (!idxMap.has(node)) strongconnect(node);
  }
  return sccs.sort((a, b) => b.length - a.length || a[0].localeCompare(b[0]));
}

export function collectIntraSccEdges(sccs, adj) {
  const edges = new Set();
  for (const scc of sccs) {
    const memberSet = new Set(scc);
    for (const u of scc) {
      for (const v of adj.get(u) || []) {
        if (memberSet.has(v)) edges.add(`${u} -> ${v}`);
      }
    }
  }
  // Include self-loops as cycle edges as well
  for (const [u, vs] of adj) {
    if (vs.has(u)) edges.add(`${u} -> ${u}`);
  }
  return [...edges].sort();
}

/** Compute BFS shortest path from `to` back to `from`, returning cycle [from, to, ..., from]. */
export function findShortestCycle(from, to, adj) {
  if (from === to) return [from, to];
  const visited = new Set([to]);
  const parent = new Map();
  const queue = [to];
  let head = 0;

  while (head < queue.length) {
    const cur = queue[head++];
    const neighbors = [...(adj.get(cur) || [])].sort();
    for (const next of neighbors) {
      if (next === from) {
        const rev = [];
        let node = cur;
        while (node !== undefined) {
          rev.push(node);
          node = parent.get(node);
        }
        rev.reverse();
        return [from, ...rev, from];
      }
      if (!visited.has(next) && adj.has(next)) {
        visited.add(next);
        parent.set(next, cur);
        queue.push(next);
      }
    }
  }
  return null;
}

function checkGraphAgainstBaseline({
  graphLabel,
  nodes,
  adj,
  edgeLines,
  baselineSccs,
  baselineCycleEdges,
  errors,
}) {
  const currentSccs = computeSccs(nodes, adj);
  const currentCycleEdges = collectIntraSccEdges(currentSccs, adj);
  const baseSccSets = (baselineSccs || []).map((members) => new Set(members));
  const allowedCycleEdges = new Set(baselineCycleEdges || []);

  // 1. Shrink-only SCC subset check: every non-singleton SCC must be a subset of a SINGLE baseline SCC
  for (const scc of currentSccs) {
    const isSubsetOfSingleBase = baseSccSets.some((bSet) => scc.every((node) => bSet.has(node)));
    if (!isSubsetOfSingleBase) {
      const overlappedBases = baseSccSets.filter((bSet) => scc.some((node) => bSet.has(node)));
      if (overlappedBases.length > 1) {
        errors.push(
          `[${graphLabel}] SCC merge violation (${scc.length} modules merged ${overlappedBases.length} disjoint baseline SCCs): ${scc.join(", ")}`
        );
      } else {
        const base = overlappedBases[0];
        const added = base ? scc.filter((node) => !base.has(node)) : scc;
        errors.push(
          `[${graphLabel}] SCC violation (${scc.length} modules not subset of any baseline SCC; new members: ${added.join(", ")})`
        );
      }
    }
  }

  // 2. Shrink-only intra-SCC edge check (plus self-loops) with BFS shortest cycle diagnostic
  for (const edgeKey of currentCycleEdges) {
    if (!allowedCycleEdges.has(edgeKey)) {
      const [from, to] = edgeKey.split(" -> ");
      const line = edgeLines.get(edgeKey) ?? 1;
      const cycle = findShortestCycle(from, to, adj);
      const cycleText = cycle ? cycle.join(" -> ") : `${from} -> ${to} -> ... -> ${from}`;
      errors.push(`${from}:${line} -> ${to} -> shortest cycle: ${cycleText} [${graphLabel}]`);
    }
  }

  return { currentSccs, currentCycleEdges };
}

function realOrResolve(p) {
  try {
    return fs.realpathSync(p);
  } catch {
    return path.resolve(p);
  }
}

function sameDir(a, b) {
  return realOrResolve(a) === realOrResolve(b);
}

function loadBaseline(rootDir, baseline, baselinePath) {
  if (baseline !== undefined) return baseline || {};
  const fp = baselinePath || path.join(rootDir, "scripts", "gw-lint-baseline.json");
  if (!fs.existsSync(fp)) {
    throw new Error(`Baseline file not found: ${fp}`);
  }
  return JSON.parse(fs.readFileSync(fp, "utf8"));
}

function loadLayers(rootDir, layers, layersPath) {
  if (layers !== undefined) return layers;
  if (layersPath) {
    if (!fs.existsSync(layersPath)) {
      throw new Error(`Layers file not found: ${layersPath}`);
    }
    return JSON.parse(fs.readFileSync(layersPath, "utf8"));
  }
  const fp = path.join(rootDir, "scripts", "gw-layers.json");
  if (fs.existsSync(fp)) {
    return JSON.parse(fs.readFileSync(fp, "utf8"));
  }
  if (sameDir(rootDir, DEFAULT_ROOT)) {
    throw new Error(`Layers file not found: ${fp}`);
  }
  return null;
}

/**
 * Run all gateway static/dynamic graph, boundary, size, architecture layer,
 * empty-catch, top-level side-effect, and test-hygiene checks.
 * Requires `node --experimental-vm-modules` (vm.SourceTextModule).
 */
export function runGwLint({
  rootDir = DEFAULT_ROOT,
  baseline,
  baselinePath,
  layers,
  layersPath,
  collectDetails = false,
} = {}) {
  if (typeof vm.SourceTextModule !== "function") {
    throw new Error(
      "gw-lint requires Node.js vm.SourceTextModule; run with: node --experimental-vm-modules scripts/gw-lint.mjs"
    );
  }

  const root = path.resolve(rootDir);
  const base = loadBaseline(root, baseline, baselinePath);
  const layersConfig = loadLayers(root, layers, layersPath);
  const errors = [];
  const warnings = [];

  // 1. Collect ESM production modules in scope
  const esmAbsFiles = [
    ...walkFiles(path.join(root, "gateway", "gw"), (_, name) => name.endsWith(".mjs")),
    ...walkFiles(path.join(root, "gateway", "guard"), (_, name) => name.endsWith(".mjs")),
    path.join(root, "gateway", "server.mjs"),
    path.join(root, "gateway", "boot.mjs"),
  ].filter((abs) => fs.existsSync(abs));

  const esmFiles = [...new Set(esmAbsFiles.map((abs) => relPosix(root, abs)))].sort();
  const esmSet = new Set(esmFiles);

  // Classic script explicitly tracked separately
  const classicRel = "gateway/gw/ui-blocks.js";
  const classicAbs = path.join(root, classicRel);
  const classicFiles = fs.existsSync(classicAbs) ? [classicRel] : [];

  const prodLineCounts = new Map();
  const parsedModules = new Map();

  // 2. Verify classic script gateway/gw/ui-blocks.js (single read + lexical scan, reused by Rule 3)
  for (const cf of classicFiles) {
    const code = fs.readFileSync(path.join(root, cf), "utf8");
    prodLineCounts.set(cf, lineCount(code));
    try {
      new vm.Script(code, { filename: cf });
    } catch (err) {
      errors.push(`${cf}: classic script must not contain ESM import/export or syntax errors (${err.message})`);
    }
    const lex = scanJsModule(code);
    for (const dyn of lex.dynamicImports) {
      errors.push(`${cf}:${dyn.line}: classic script must not use dynamic import()`);
    }
    parsedModules.set(cf, {
      code,
      tokens: lex.tokens,
      pairs: buildBracketPairs(lex.tokens),
      staticSpecifiers: [],
      literalDynamicImports: [],
    });
  }

  // 3. Extract exact static & dynamic graphs + full specifier & token records
  const staticAdj = new Map(esmFiles.map((f) => [f, new Set()]));
  const dynamicOnlyAdj = new Map(esmFiles.map((f) => [f, new Set()]));
  const combinedAdj = new Map(esmFiles.map((f) => [f, new Set()]));
  const staticEdgeLines = new Map();
  const combinedEdgeLines = new Map();
  const foundNonLiteralDynamicImports = [];

  for (const f of esmFiles) {
    const abs = path.join(root, f);
    const code = fs.readFileSync(abs, "utf8");
    prodLineCounts.set(f, lineCount(code));

    // Lexical scan for dynamic imports + static import line numbers + rule tokens
    const lex = scanJsModule(code);

    // Exact static imports & re-exports via V8 vm.SourceTextModule
    let mod;
    try {
      mod = new vm.SourceTextModule(code, { identifier: f });
    } catch (err) {
      errors.push(`${f}: failed to parse ESM module via vm.SourceTextModule (${err.message})`);
      continue;
    }

    const rawStaticSpecifiers = Array.isArray(mod.moduleRequests)
      ? mod.moduleRequests.map((req) => req.specifier)
      : Array.isArray(mod.dependencySpecifiers)
        ? [...mod.dependencySpecifiers]
        : [];

    const staticSpecifiers = [];
    for (const spec of rawStaticSpecifiers) {
      const line = lex.staticImportLines.get(spec) ?? 1;
      staticSpecifiers.push({ specifier: spec, line });
      if (!isRelativeSpecifier(spec)) continue;
      const target = resolveRelativeSpecifier(root, f, spec);
      if (isTestsPath(target)) continue;

      if (esmSet.has(target)) {
        const edgeKey = `${f} -> ${target}`;
        staticAdj.get(f).add(target);
        combinedAdj.get(f).add(target);
        if (!staticEdgeLines.has(edgeKey)) staticEdgeLines.set(edgeKey, line);
        if (!combinedEdgeLines.has(edgeKey)) combinedEdgeLines.set(edgeKey, line);
      }
    }

    // Dynamic imports from lexical scanner
    const literalDynamicImports = [];
    for (const dyn of lex.dynamicImports) {
      if (dyn.kind === "literal") {
        const spec = dyn.specifier;
        literalDynamicImports.push({ specifier: spec, line: dyn.line });
        if (!isRelativeSpecifier(spec)) continue;
        const target = resolveRelativeSpecifier(root, f, spec);
        if (isTestsPath(target)) continue;
        if (esmSet.has(target)) {
          const edgeKey = `${f} -> ${target}`;
          dynamicOnlyAdj.get(f).add(target);
          combinedAdj.get(f).add(target);
          if (!combinedEdgeLines.has(edgeKey)) combinedEdgeLines.set(edgeKey, dyn.line);
        }
      } else {
        foundNonLiteralDynamicImports.push({ file: f, line: dyn.line, expr: dyn.expr });
      }
    }

    parsedModules.set(f, {
      code,
      tokens: lex.tokens,
      pairs: buildBracketPairs(lex.tokens),
      staticSpecifiers,
      literalDynamicImports,
    });
  }

  // 4. Verify non-literal dynamic imports against baseline.nonLiteralDynamicImports
  const allowedNonLiteralByFile = new Map();
  for (const entry of base.nonLiteralDynamicImports || []) {
    if (!entry || typeof entry.file !== "string" || !entry.file.trim() || typeof entry.reason !== "string" || !entry.reason.trim()) {
      errors.push("baseline.nonLiteralDynamicImports entries must specify non-empty { file, reason }");
      continue;
    }
    const prev = allowedNonLiteralByFile.get(entry.file) || 0;
    const count = typeof entry.maxCount === "number" && entry.maxCount > 0 ? entry.maxCount : 1;
    allowedNonLiteralByFile.set(entry.file, prev + count);
  }
  const seenNonLiteralByFile = new Map();
  for (const item of foundNonLiteralDynamicImports) {
    const seen = (seenNonLiteralByFile.get(item.file) || 0) + 1;
    seenNonLiteralByFile.set(item.file, seen);
    const allowed = allowedNonLiteralByFile.get(item.file) || 0;
    if (seen > allowed) {
      errors.push(
        `${item.file}:${item.line}: unlisted non-literal dynamic import(${item.expr}) (must be listed in baseline.nonLiteralDynamicImports with { file, reason })`
      );
    }
  }

  // 5. Dual-graph shrink-only SCC & intra-SCC edge checks
  const staticCheck = checkGraphAgainstBaseline({
    graphLabel: "static",
    nodes: esmFiles,
    adj: staticAdj,
    edgeLines: staticEdgeLines,
    baselineSccs: base.staticSccs || [],
    baselineCycleEdges: base.staticCycleEdges || [],
    errors,
  });

  const combinedCheck = checkGraphAgainstBaseline({
    graphLabel: "static+dynamic",
    nodes: esmFiles,
    adj: combinedAdj,
    edgeLines: combinedEdgeLines,
    baselineSccs: base.dynamicSccs || [],
    baselineCycleEdges: base.dynamicCycleEdges || [],
    errors,
  });

  // 6. Prod file physical line size check (shrink-only baseline)
  const largeBaseline = base.largeFiles || {};
  let largeFilesCount = 0;
  for (const [f, lc] of [...prodLineCounts.entries()].sort((a, b) => a[0].localeCompare(b[0]))) {
    if (lc > SOFT_LINE_LIMIT) largeFilesCount++;
    if (Object.prototype.hasOwnProperty.call(largeBaseline, f)) {
      const ceiling = largeBaseline[f];
      if (lc > ceiling) {
        errors.push(`${f}: ${lc} lines exceeds shrink-only baseline ceiling ${ceiling} (split instead of growing)`);
      }
    } else if (lc > HARD_LINE_LIMIT) {
      errors.push(`${f}: ${lc} lines exceeds hard limit ${HARD_LINE_LIMIT} (split into focused modules)`);
    } else if (lc > SOFT_LINE_LIMIT) {
      warnings.push(`${f}: ${lc} lines exceeds soft limit ${SOFT_LINE_LIMIT} (consider splitting before reaching ${HARD_LINE_LIMIT})`);
    }
  }

  // 7. Wave/date/audit-named test file guard in gateway/tests/
  const legacyTestSet = new Set();
  for (const name of base.legacyWaveTests || []) {
    legacyTestSet.add(path.basename(name));
  }
  const testsDir = path.join(root, "gateway", "tests");
  let legacyWaveTestsCount = 0;
  if (fs.existsSync(testsDir)) {
    const testFiles = fs.readdirSync(testsDir).filter((name) => name.endsWith(".test.mjs")).sort();
    for (const name of testFiles) {
      if (!LEGACY_WAVE_TEST_RE.test(name)) continue;
      legacyWaveTestsCount++;
      if (!legacyTestSet.has(name)) {
        errors.push(
          `gateway/tests/${name}: wave/date/audit-named test file is forbidden (use semantic <domain>-<aspect>.test.mjs naming)`
        );
      }
    }
  }

  // 8. Architectural baseline-lock rules (external specifiers, layers, empty catch, top-level side effects)
  const extRes = checkExternalSpecifiers({
    root,
    esmFiles,
    parsedModules,
    errors,
  });

  const layerRes = checkLayerHierarchy({
    esmFiles,
    combinedAdj,
    combinedEdgeLines,
    layersConfig,
    errors,
  });

  const allTrackedFiles = [...esmFiles, ...classicFiles];
  const emptyCatchRes = checkEmptyCatches({
    files: allTrackedFiles,
    parsedModules,
    baselineMap: base.emptyCatchBaseline,
    errors,
  });

  const emptyPromiseCatchRes = checkEmptyPromiseCatches({
    files: allTrackedFiles,
    parsedModules,
    baselineMap: base.emptyPromiseCatchBaseline,
    errors,
  });

  const commentOnlyEmptyCatchRes = checkCommentOnlyEmptyCatches({
    files: allTrackedFiles,
    parsedModules,
    errors,
  });

  const gwEsmFiles = esmFiles.filter((f) => f.startsWith("gateway/gw/") && f !== "gateway/gw/zip-worker.mjs");
  const sideEffectRes = checkTopLevelSideEffects({
    gwEsmFiles,
    parsedModules,
    baselineMap: base.topLevelSideEffects,
    errors,
  });

  const engineWallRes = checkEngineIsolationWall({
    esmFiles,
    combinedAdj,
    combinedEdgeLines,
    errors,
  });

  // Compute exact graph stats
  let staticEdges = 0;
  for (const vs of staticAdj.values()) staticEdges += vs.size;
  let dynamicEdges = 0;
  for (const vs of dynamicOnlyAdj.values()) dynamicEdges += vs.size;
  let combinedEdges = 0;
  for (const vs of combinedAdj.values()) combinedEdges += vs.size;

  const result = {
    ok: errors.length === 0,
    errors,
    warnings,
    stats: {
      esmModules: esmFiles.length,
      classicScripts: classicFiles.length,
      staticEdges,
      dynamicEdges,
      combinedEdges,
      staticSccs: staticCheck.currentSccs,
      dynamicSccs: combinedCheck.currentSccs,
      staticCycleEdges: staticCheck.currentCycleEdges,
      dynamicCycleEdges: combinedCheck.currentCycleEdges,
      nonLiteralDynamicImports: foundNonLiteralDynamicImports,
      largeFilesCount,
      legacyWaveTestsCount,
      layeredModules: layerRes.layeredModules,
      externalSpecifierErrors: extRes.errorCount,
      emptyCatchCount: emptyCatchRes.totalCount,
      emptyPromiseCatchCount: emptyPromiseCatchRes.totalCount,
      commentOnlyEmptyCatchCount: commentOnlyEmptyCatchRes.totalCommentOnly,
      hollowCommentEmptyCatchCount: commentOnlyEmptyCatchRes.violationCount,
      topLevelSideEffectCount: sideEffectRes.totalCount,
      engineIsolationViolations: engineWallRes.violationCount,
    },
  };

  if (collectDetails) {
    result._details = {
      prodLineCounts: Object.fromEntries([...prodLineCounts.entries()].sort((a, b) => a[0].localeCompare(b[0]))),
      emptyCatchByFile: emptyCatchRes.byFile,
      emptyPromiseCatchByFile: emptyPromiseCatchRes.byFile,
      topLevelSideEffectsByFile: sideEffectRes.byFile,
      sideEffectHits: sideEffectRes.hits,
      currentBaseline: base,
    };
  }

  return result;
}

function parseCliArgs(argv) {
  let rootDir = DEFAULT_ROOT;
  let baselinePath;
  let layersPath;
  let json = false;
  let dumpBaseline = false;
  let explainSideEffects = false;
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--root" && argv[i + 1]) rootDir = path.resolve(argv[++i]);
    else if (a === "--baseline" && argv[i + 1]) baselinePath = path.resolve(argv[++i]);
    else if (a === "--layers" && argv[i + 1]) layersPath = path.resolve(argv[++i]);
    else if (a === "--json") json = true;
    else if (a === "--dump-baseline") dumpBaseline = true;
    else if (a === "--explain-side-effects") explainSideEffects = true;
  }
  return { rootDir, baselinePath, layersPath, json, dumpBaseline, explainSideEffects };
}

function fmtSccs(sccs) {
  return sccs.length ? sccs.map((s) => s.length).join("+") : "0";
}

function printSideEffectAudit(hits) {
  for (const h of hits) {
    console.error(`${h.file}:${h.line} [${h.kind}] ${h.snippet}`);
  }
}

function buildTightenedBaselineDump(details) {
  const largeFiles = {};
  for (const [f, lc] of Object.entries(details.prodLineCounts)) {
    if (lc > SOFT_LINE_LIMIT) largeFiles[f] = lc;
  }

  const emptyCatchBaseline = {};
  for (const f of Object.keys(details.emptyCatchByFile).sort()) {
    const count = details.emptyCatchByFile[f];
    if (count > 0) emptyCatchBaseline[f] = count;
  }

  const emptyPromiseCatchBaseline = {};
  for (const f of Object.keys(details.emptyPromiseCatchByFile || {}).sort()) {
    const count = details.emptyPromiseCatchByFile[f];
    if (count > 0) emptyPromiseCatchBaseline[f] = count;
  }

  const existingSe = (details.currentBaseline && details.currentBaseline.topLevelSideEffects) || {};
  const topLevelSideEffects = {};
  for (const f of Object.keys(details.topLevelSideEffectsByFile).sort()) {
    const c = details.topLevelSideEffectsByFile[f];
    const entry = {};
    if (c.timer > 0) entry.timer = c.timer;
    if (c.fs_write > 0) entry.fs_write = c.fs_write;
    if (c.signal > 0) entry.signal = c.signal;
    if (existingSe[f] && typeof existingSe[f].note === "string" && existingSe[f].note.trim()) {
      entry.note = existingSe[f].note;
    }
    if (Object.keys(entry).length > 0) topLevelSideEffects[f] = entry;
  }

  return { largeFiles, emptyCatchBaseline, emptyPromiseCatchBaseline, topLevelSideEffects };
}

function main() {
  const { rootDir, baselinePath, layersPath, json, dumpBaseline, explainSideEffects } = parseCliArgs(
    process.argv.slice(2)
  );
  const needDetails = dumpBaseline || explainSideEffects;
  let res;
  try {
    res = runGwLint({ rootDir, baselinePath, layersPath, collectDetails: needDetails });
  } catch (err) {
    if (json) {
      console.log(JSON.stringify({ ok: false, errors: [err.message], warnings: [] }, null, 2));
    } else {
      console.error(`✗ gw-lint: ${err.message}`);
    }
    process.exit(1);
  }

  if (dumpBaseline) {
    printSideEffectAudit(res._details.sideEffectHits);
    const dumped = buildTightenedBaselineDump(res._details);
    console.log(JSON.stringify(dumped, null, 2));
    process.exit(0);
  }

  if (explainSideEffects) {
    printSideEffectAudit(res._details.sideEffectHits);
  }

  if (json) {
    const out = { ok: res.ok, errors: res.errors, warnings: res.warnings, stats: res.stats };
    console.log(JSON.stringify(out, null, 2));
    process.exit(res.ok ? 0 : 1);
  }

  if (res.warnings.length) {
    console.warn(`⚠ gw-lint 检出 ${res.warnings.length} 条软警告：`);
    for (const w of res.warnings) console.warn("  - " + w);
  }

  if (!res.ok) {
    console.error(`✗ gw-lint 检出 ${res.errors.length} 处违规：`);
    for (const e of res.errors) console.error("  - " + e);
    process.exit(1);
  }

  const s = res.stats;
  console.log(
    `✓ gw-lint 通过（${s.esmModules} ESM + ${s.classicScripts} classic · ${s.staticEdges} static + ${s.dynamicEdges} dynamic edges · layers ${s.layeredModules}/${s.esmModules} · SCC static ${fmtSccs(s.staticSccs)} / combined ${fmtSccs(s.dynamicSccs)} · ${s.largeFilesCount} large files · ${s.emptyCatchCount} empty catch · ${s.emptyPromiseCatchCount} empty .catch · ${s.topLevelSideEffectCount} top-level SE · ${s.legacyWaveTestsCount} legacy tests）`
  );
}

function isMainModule() {
  if (!process.argv[1]) return false;
  try {
    return fs.realpathSync(process.argv[1]) === fs.realpathSync(fileURLToPath(import.meta.url));
  } catch {
    return path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
  }
}

if (isMainModule()) {
  main();
}
