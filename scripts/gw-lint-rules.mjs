// gw-lint-rules.mjs —— Pure zero-dependency static rule engine for scripts/gw-lint.mjs
// Strictly forbidden from importing scripts/gw-lint.mjs or node:vm so unit tests run
// under plain `node --test` without --experimental-vm-modules.
import fs from "node:fs";
import path from "node:path";
import { isBuiltin } from "node:module";

function toPosix(p) {
  return p.replace(/\\/g, "/");
}

function isPropAccess(tokens, idx) {
  if (idx <= 0) return false;
  const prev = tokens[idx - 1];
  return prev.type === "punct" && (prev.value === "." || prev.value === "?.");
}

function isTestsPath(relPath) {
  return relPath === "gateway/tests" || relPath.startsWith("gateway/tests/");
}

/**
 * Match (), [], {}, and template_head..template_tail pairs in O(N).
 * Returns Int32Array where pairs[i] = matching token index, or -1 if unpaired.
 */
export function buildBracketPairs(tokens) {
  const n = tokens.length;
  const pairs = new Int32Array(n);
  pairs.fill(-1);
  const stack = [];

  for (let i = 0; i < n; i++) {
    const tok = tokens[i];
    if (tok.type === "punct") {
      const v = tok.value;
      if (v === "(") stack.push({ idx: i, close: ")" });
      else if (v === "[") stack.push({ idx: i, close: "]" });
      else if (v === "{") stack.push({ idx: i, close: "}" });
      else if (v === ")" || v === "]" || v === "}") {
        for (let s = stack.length - 1; s >= 0; s--) {
          if (stack[s].close === v) {
            const open = stack[s];
            stack.length = s;
            pairs[open.idx] = i;
            pairs[i] = open.idx;
            break;
          }
        }
      }
    } else if (tok.type === "template_head") {
      stack.push({ idx: i, close: "template_tail" });
    } else if (tok.type === "template_tail") {
      for (let s = stack.length - 1; s >= 0; s--) {
        if (stack[s].close === "template_tail") {
          const open = stack[s];
          stack.length = s;
          pairs[open.idx] = i;
          pairs[i] = open.idx;
          break;
        }
      }
    }
  }
  return pairs;
}

/**
 * Rule 1: Zero external npm deps, strict node:* builtin allowlist (excluding node:test),
 * ban createRequire bypasses, and block relative path escapes / gateway/tests / missing targets.
 */
export function checkExternalSpecifiers({ root, esmFiles, parsedModules, errors }) {
  let errorCount = 0;
  const pushErr = (msg) => {
    errors.push(msg);
    errorCount++;
  };

  for (const f of esmFiles) {
    const mod = parsedModules.get(f);
    if (!mod) continue;
    const { tokens, staticSpecifiers = [], literalDynamicImports = [] } = mod;

    const checkSpec = (spec, line, isDynamic) => {
      if (spec.startsWith("./") || spec.startsWith("../")) {
        const cleanSpec = spec.replace(/[?#].*$/, "");
        const fromAbs = path.join(root, f);
        const absTarget = path.resolve(path.dirname(fromAbs), cleanSpec);
        const target = toPosix(path.relative(root, absTarget));
        if (!target.startsWith("gateway/")) {
          pushErr(
            `${f}:${line}: prod module relative ${isDynamic ? "dynamic " : ""}import escapes gateway/ (${spec} -> ${target})`
          );
          return;
        }
        if (isTestsPath(target)) {
          pushErr(
            `${f}:${line}: prod module must not ${isDynamic ? "dynamically " : ""}import gateway/tests/ (${target})`
          );
          return;
        }
        if (!fs.existsSync(absTarget)) {
          pushErr(
            `${f}:${line}: prod module ${isDynamic ? "dynamic " : ""}import target does not exist (${spec} -> ${target})`
          );
        }
        return;
      }

      if (spec === "node:test" || spec.startsWith("node:test/")) {
        pushErr(`${f}:${line}: prod module must not import test-only builtin "${spec}"`);
        return;
      }
      if (!spec.startsWith("node:") || !isBuiltin(spec)) {
        pushErr(
          `${f}:${line}: prod module must only import allowed node:* builtins (disallowed specifier "${spec}")`
        );
      }
    };

    for (const item of staticSpecifiers) {
      checkSpec(item.specifier, item.line ?? 1, false);
    }
    for (const item of literalDynamicImports) {
      checkSpec(item.specifier, item.line ?? 1, true);
    }

    // Check createRequire bypasses in token stream
    const tlen = tokens.length;
    for (let i = 0; i < tlen; i++) {
      const tok = tokens[i];

      // 1) Named import/re-export of createRequire from "node:module"
      if (tok.type === "ident" && (tok.value === "import" || tok.value === "export") && !isPropAccess(tokens, i)) {
        let braceStart = -1;
        let braceEnd = -1;
        let fromSpec = null;
        let depth = 0;
        for (let k = i + 1; k < tlen; k++) {
          const t = tokens[k];
          if (t.type === "punct" && t.value === "{") {
            if (depth === 0 && braceStart === -1) braceStart = k;
            depth++;
          } else if (t.type === "punct" && t.value === "}") {
            depth = Math.max(0, depth - 1);
            if (depth === 0 && braceStart !== -1 && braceEnd === -1) braceEnd = k;
          } else if (depth === 0 && t.type === "punct" && t.value === ";") {
            break;
          } else if (depth === 0 && t.type === "ident" && (t.value === "import" || t.value === "export")) {
            break;
          } else if (depth === 0 && t.type === "ident" && t.value === "from" && tokens[k + 1]?.type === "string") {
            fromSpec = tokens[k + 1].value;
            break;
          }
        }
        if (fromSpec === "node:module" && braceStart !== -1 && braceEnd > braceStart) {
          let expectExportedName = true;
          for (let k = braceStart + 1; k < braceEnd; k++) {
            const t = tokens[k];
            if (t.type === "punct" && t.value === ",") {
              expectExportedName = true;
              continue;
            }
            if (expectExportedName) {
              if ((t.type === "ident" || t.type === "string") && t.value === "createRequire") {
                pushErr(`${f}:${t.line}: prod module must not import createRequire from "node:module"`);
              }
              expectExportedName = false;
            }
          }
        }
        continue;
      }

      // 2) Property access: .createRequire / ?.createRequire
      if (tok.type === "punct" && (tok.value === "." || tok.value === "?.")) {
        const next = tokens[i + 1];
        if (next && next.type === "ident" && next.value === "createRequire") {
          pushErr(`${f}:${next.line}: prod module must not access createRequire (${tok.value}createRequire)`);
        }
        continue;
      }

      // 3) Bracket access: ["createRequire"] / ['createRequire'] / [`createRequire`]
      if (tok.type === "punct" && tok.value === "[") {
        const key = tokens[i + 1];
        const close = tokens[i + 2];
        if (
          key &&
          (key.type === "string" || key.type === "template_no_sub") &&
          key.value === "createRequire" &&
          close &&
          close.type === "punct" &&
          close.value === "]"
        ) {
          pushErr(`${f}:${key.line}: prod module must not access createRequire (["createRequire"])`);
        }
      }
    }
  }

  return { errorCount };
}

const LAYER_META = {
  L0: { rank: 0, maxOutRank: -1, noIncoming: false },
  L1: { rank: 1, maxOutRank: 1, noIncoming: false },
  L2: { rank: 2, maxOutRank: 2, noIncoming: false },
  L3: { rank: 3, maxOutRank: 3, noIncoming: false },
  workers: { rank: 1, maxOutRank: 1, noIncoming: true },
  entrypoints: { rank: 3, maxOutRank: 3, noIncoming: true },
};

const RANK_TO_LAYER = ["L0", "L1", "L2", "L3"];

/**
 * Rule 2: Strict 4-layer + workers/entrypoints unidirectional dependency hierarchy.
 */
export function checkLayerHierarchy({ esmFiles, combinedAdj, combinedEdgeLines, layersConfig, errors }) {
  if (!layersConfig) {
    return { active: false, layeredModules: 0 };
  }

  const esmSet = new Set(esmFiles);
  const fileToLayer = new Map();
  const layersObj = layersConfig.layers;

  if (!layersObj || typeof layersObj !== "object" || Array.isArray(layersObj)) {
    errors.push("scripts/gw-layers.json: missing valid 'layers' object");
    return { active: true, layeredModules: 0 };
  }

  for (const [layerName, list] of Object.entries(layersObj)) {
    if (!Object.prototype.hasOwnProperty.call(LAYER_META, layerName)) {
      errors.push(`scripts/gw-layers.json: unknown layer "${layerName}"`);
      continue;
    }
    if (!Array.isArray(list)) {
      errors.push(`scripts/gw-layers.json: layer "${layerName}" must be an array`);
      continue;
    }
    for (const file of list) {
      if (typeof file !== "string" || !file.trim()) {
        errors.push(`scripts/gw-layers.json: layer "${layerName}" contains invalid file entry`);
        continue;
      }
      if (fileToLayer.has(file)) {
        errors.push(
          `scripts/gw-layers.json: duplicate module "${file}" (declared in both ${fileToLayer.get(file)} and ${layerName})`
        );
        continue;
      }
      fileToLayer.set(file, layerName);
      if (!esmSet.has(file)) {
        errors.push(`scripts/gw-layers.json: stale/missing module "${file}" in layer ${layerName}`);
      }
    }
  }

  let layeredModules = 0;
  for (const f of esmFiles) {
    if (fileToLayer.has(f)) {
      layeredModules++;
      continue;
    }
    const deps = [...(combinedAdj.get(f) || [])];
    let minLayer = "L0";
    if (deps.length > 0) {
      let maxDepRank = 0;
      for (const dep of deps) {
        const depLayer = fileToLayer.get(dep);
        if (depLayer && LAYER_META[depLayer]) {
          maxDepRank = Math.max(maxDepRank, LAYER_META[depLayer].rank);
        }
      }
      // L0 forbids all outgoing internal deps, so any outgoing edge requires at least L1
      const reqRank = Math.min(3, Math.max(1, maxDepRank));
      minLayer = RANK_TO_LAYER[reqRank];
    }
    errors.push(
      `${f}: unregistered in scripts/gw-layers.json (outgoing deps require >= ${minLayer}; register per RULES-GATEWAY.md)`
    );
  }

  for (const from of esmFiles) {
    const fromLayer = fileToLayer.get(from);
    if (!fromLayer) continue;
    const fromMeta = LAYER_META[fromLayer];
    const targets = [...(combinedAdj.get(from) || [])].sort();

    for (const to of targets) {
      const toLayer = fileToLayer.get(to);
      if (!toLayer) continue;
      const toMeta = LAYER_META[toLayer];
      const line = combinedEdgeLines.get(`${from} -> ${to}`) ?? 1;

      if (fromLayer === "L0") {
        errors.push(
          `${from}:${line} -> ${to}: L0 module must have 0 outgoing internal dependencies (target is ${toLayer})`
        );
      } else if (toMeta.noIncoming) {
        errors.push(
          `${from}:${line} -> ${to}: ${toLayer} module must not have incoming dependencies (from ${fromLayer})`
        );
      } else if (toMeta.rank > fromMeta.maxOutRank) {
        errors.push(
          `${from}:${line} -> ${to}: layer violation (${fromLayer} -> ${toLayer} forbidden; ${fromLayer} max allowed target is L${fromMeta.maxOutRank})`
        );
      }
    }
  }

  return { active: true, layeredModules };
}

const HOLLOW_EMPTY_CATCH_COMMENT_RE =
  /^(?:忽略|可忽略|忽略异常|忽略错误|忽略失败|跳过|空|无|不处理|暂不处理|ignore|ignored|noop|no-op|empty|todo|fixme|suppress|swallow|pass|ok|best[\s-]*effort)[\s.!！。…:：-]*$/i;
const EMPTY_CATCH_ALLOW_TAG_RE = /\bgw-lint-allow-empty-catch\b/i;
const EMPTY_CATCH_ALLOW_REASON_RE = /\bgw-lint-allow-empty-catch\s*:\s*(.+)$/i;

/** Strip // and /* *\/ comments while keeping string/template literals intact. */
export function stripJsComments(src) {
  const s = String(src || "");
  let out = "";
  let i = 0;
  const n = s.length;
  while (i < n) {
    const ch = s[i];
    if (ch === "'" || ch === '"' || ch === "`") {
      const q = ch;
      out += ch;
      i++;
      while (i < n) {
        const c = s[i];
        out += c;
        i++;
        if (c === "\\" && i < n) {
          out += s[i];
          i++;
          continue;
        }
        if (c === q) break;
      }
      continue;
    }
    if (ch === "/" && s[i + 1] === "/") {
      i += 2;
      while (i < n && s[i] !== "\n" && s[i] !== "\r" && s[i] !== "\u2028" && s[i] !== "\u2029") i++;
      continue;
    }
    if (ch === "/" && s[i + 1] === "*") {
      i += 2;
      while (i < n && !(s[i] === "*" && s[i + 1] === "/")) i++;
      i = i < n ? i + 2 : n;
      continue;
    }
    out += ch;
    i++;
  }
  return out;
}

function extractJsCommentParts(src) {
  const s = String(src || "");
  const parts = [];
  let i = 0;
  const n = s.length;
  while (i < n) {
    if (s[i] === "/" && s[i + 1] === "/") {
      let j = i + 2;
      while (j < n && s[j] !== "\n" && s[j] !== "\r" && s[j] !== "\u2028" && s[j] !== "\u2029") j++;
      const t = s.slice(i + 2, j).trim();
      if (t) parts.push(t);
      i = j;
      continue;
    }
    if (s[i] === "/" && s[i + 1] === "*") {
      let j = i + 2;
      while (j < n && !(s[j] === "*" && s[j + 1] === "/")) j++;
      const t = s
        .slice(i + 2, j)
        .split(/\r?\n/)
        .map((line) => line.replace(/^\s*\*+\s?/, "").trim())
        .filter(Boolean)
        .join(" ")
        .trim();
      if (t) parts.push(t);
      i = j < n ? j + 2 : n;
      continue;
    }
    i++;
  }
  return parts;
}

/** Extract trimmed comment bodies from a catch-block interior. */
export function extractJsCommentText(src) {
  return extractJsCommentParts(src).join(" ").trim();
}

function isHollowReasonText(text) {
  const cleaned = String(text || "").replace(/^[\s\-–—:：.,;!?！？。…/*]+|[\s\-–—:：.,;!?！？。…/*]+$/g, "").trim();
  if (!cleaned) return true;
  return HOLLOW_EMPTY_CATCH_COMMENT_RE.test(cleaned);
}

/** True when comment explicitly opts in via `gw-lint-allow-empty-catch: <concrete reason>`. */
export function hasExplicitEmptyCatchExemption(inner) {
  const text = extractJsCommentText(inner);
  if (!EMPTY_CATCH_ALLOW_TAG_RE.test(text)) return false;
  const m = EMPTY_CATCH_ALLOW_REASON_RE.exec(text);
  if (!m) return false;
  return !isHollowReasonText(m[1]);
}

/** True when a comment-only catch body contains only empty/placeholder filler or a malformed exemption tag. */
export function isHollowEmptyCatchComment(inner) {
  const parts = extractJsCommentParts(inner);
  if (parts.length === 0) return true;
  const text = parts.join(" ").trim();
  if (EMPTY_CATCH_ALLOW_TAG_RE.test(text)) {
    return !hasExplicitEmptyCatchExemption(inner);
  }
  return isHollowReasonText(text) || parts.every(isHollowReasonText);
}

function isCatchBodyEmpty(inner, { ignoreComments = false, allowExplicitExemption = true, allowCleanupComment = false } = {}) {
  if (/^[\s;]*$/.test(inner)) return true;
  if (!ignoreComments) return false;
  if (!/^[\s;]*$/.test(stripJsComments(inner))) return false;
  if (allowExplicitExemption && hasExplicitEmptyCatchExemption(inner)) return false;
  if (allowCleanupComment && !isHollowEmptyCatchComment(inner)) return false;
  return true;
}

function collectZeroStmtCatchBlocks(code, tokens, pairs) {
  const out = [];
  for (let idx = 0; idx < tokens.length; idx++) {
    const tok = tokens[idx];
    if (tok.type !== "ident" || tok.value !== "catch") continue;

    // 1. try { ... } catch [(e)] { [;]* }
    if (idx >= 2 && tokens[idx - 1]?.type === "punct" && tokens[idx - 1].value === "}") {
      const tryOpen = pairs[idx - 1];
      if (tryOpen > 0) {
        const tryTok = tokens[tryOpen - 1];
        if (tryTok && tryTok.type === "ident" && tryTok.value === "try" && !isPropAccess(tokens, tryOpen - 1)) {
          let openIdx = idx + 1;
          if (tokens[openIdx]?.type === "punct" && tokens[openIdx].value === "(") {
            const pClose = pairs[openIdx];
            if (pClose > openIdx) openIdx = pClose + 1;
            else continue;
          }
          const openTok = tokens[openIdx];
          if (openTok && openTok.type === "punct" && openTok.value === "{") {
            const closeIdx = pairs[openIdx];
            if (closeIdx > openIdx) {
              let allSemi = true;
              for (let k = openIdx + 1; k < closeIdx; k++) {
                if (!(tokens[k].type === "punct" && tokens[k].value === ";")) {
                  allSemi = false;
                  break;
                }
              }
              if (allSemi) {
                out.push({ kind: "try", line: tok.line, inner: code.slice(openTok.end, tokens[closeIdx].start) });
              }
            }
          }
          continue;
        }
      }
    }

    // 2. .catch(...) / ?.catch(...)
    if (idx >= 1 && tokens[idx - 1]?.type === "punct" && (tokens[idx - 1].value === "." || tokens[idx - 1].value === "?.")) {
      const openParen = tokens[idx + 1];
      if (!openParen || openParen.type !== "punct" || openParen.value !== "(") continue;
      const callClose = pairs[idx + 1];
      if (callClose <= idx + 1) continue;

      let p = idx + 2;
      const maybeAsync =
        tokens[p]?.type === "ident" &&
        tokens[p].value === "async" &&
        tokens[p + 1] &&
        !(tokens[p + 1].type === "punct" && tokens[p + 1].value === "=>") &&
        tokens[p].line === tokens[p + 1].line;
      if (maybeAsync) p++;

      let bodyOpenIdx = -1;
      if (tokens[p]?.type === "punct" && tokens[p].value === "(") {
        const pClose = pairs[p];
        if (pClose > p && tokens[pClose + 1]?.type === "punct" && tokens[pClose + 1].value === "=>") {
          bodyOpenIdx = pClose + 2;
        }
      } else if (tokens[p]?.type === "ident" && tokens[p].value === "function") {
        let k = p + 1;
        if (tokens[k]?.type === "ident") k++;
        if (tokens[k]?.type === "punct" && tokens[k].value === "(") {
          const pClose = pairs[k];
          if (pClose > k) bodyOpenIdx = pClose + 1;
        }
      } else if (tokens[p]?.type === "ident" && tokens[p + 1]?.type === "punct" && tokens[p + 1].value === "=>") {
        bodyOpenIdx = p + 2;
      }

      if (bodyOpenIdx === -1) continue;
      const bodyOpen = tokens[bodyOpenIdx];
      if (!bodyOpen || bodyOpen.type !== "punct" || bodyOpen.value !== "{") continue;
      const bodyClose = pairs[bodyOpenIdx];
      if (bodyClose <= bodyOpenIdx) continue;

      const isSingleArg =
        bodyClose + 1 === callClose ||
        (tokens[bodyClose + 1]?.type === "punct" &&
          tokens[bodyClose + 1].value === "," &&
          bodyClose + 2 === callClose);
      if (!isSingleArg) continue;

      let allSemi = true;
      for (let k = bodyOpenIdx + 1; k < bodyClose; k++) {
        if (!(tokens[k].type === "punct" && tokens[k].value === ";")) {
          allSemi = false;
          break;
        }
      }
      if (allSemi) {
        out.push({ kind: "promise", line: tok.line, inner: code.slice(bodyOpen.end, tokens[bodyClose].start) });
      }
    }
  }
  return out;
}

/**
 * Rule 3: Exact syntactic empty catch detection (try { ... } catch [(...)] { [;]* }).
 * Set `ignoreComments: true` to strip JS comments when checking emptiness (with optional
 * `allowExplicitExemption` / `allowCleanupComment` exemptions).
 * Baseline is shrink-only: actual < ceiling yields 0 errors and 0 warnings.
 */
export function checkEmptyCatches({
  files,
  parsedModules,
  baselineMap,
  errors,
  ignoreComments = false,
  allowExplicitExemption = true,
  allowCleanupComment = false,
}) {
  const fileSet = new Set(files);
  const base = baselineMap || {};
  const validCeilings = new Map();

  if (typeof base !== "object" || Array.isArray(base)) {
    errors.push("baseline.emptyCatchBaseline must be an object");
  } else {
    for (const f of Object.keys(base).sort()) {
      const ceiling = base[f];
      if (!fileSet.has(f)) {
        errors.push(`baseline.emptyCatchBaseline references deleted/out-of-scope file: ${f}`);
        continue;
      }
      if (typeof ceiling !== "number" || !Number.isInteger(ceiling) || ceiling <= 0) {
        errors.push(`baseline.emptyCatchBaseline["${f}"] must be a positive integer (got ${JSON.stringify(ceiling)})`);
        continue;
      }
      validCeilings.set(f, ceiling);
    }
  }

  const byFile = {};
  const hits = [];
  let totalCount = 0;

  for (const f of files) {
    const mod = parsedModules.get(f);
    if (!mod) continue;
    const { code, tokens, pairs } = mod;
    const fileHits = [];

    for (let idx = 0; idx < tokens.length; idx++) {
      const tok = tokens[idx];
      if (tok.type !== "ident" || tok.value !== "catch") continue;
      if (idx < 2) continue;
      const prev = tokens[idx - 1];
      if (!prev || prev.type !== "punct" || prev.value !== "}") continue;

      const tryOpen = pairs[idx - 1];
      if (tryOpen <= 0) continue;
      const tryTok = tokens[tryOpen - 1];
      if (!tryTok || tryTok.type !== "ident" || tryTok.value !== "try") continue;
      if (isPropAccess(tokens, tryOpen - 1)) continue;

      let openIdx = idx + 1;
      const afterCatch = tokens[openIdx];
      if (afterCatch && afterCatch.type === "punct" && afterCatch.value === "(") {
        const pClose = pairs[openIdx];
        if (pClose <= openIdx) continue;
        openIdx = pClose + 1;
      }
      const openTok = tokens[openIdx];
      if (!openTok || openTok.type !== "punct" || openTok.value !== "{") continue;
      const closeIdx = pairs[openIdx];
      if (closeIdx <= openIdx) continue;

      let allSemi = true;
      for (let k = openIdx + 1; k < closeIdx; k++) {
        if (!(tokens[k].type === "punct" && tokens[k].value === ";")) {
          allSemi = false;
          break;
        }
      }
      if (!allSemi) continue;

      const inner = code.slice(openTok.end, tokens[closeIdx].start);
      if (isCatchBodyEmpty(inner, { ignoreComments, allowExplicitExemption, allowCleanupComment })) {
        fileHits.push({ file: f, line: tok.line });
        hits.push({ file: f, line: tok.line });
      }
    }

    if (fileHits.length > 0) {
      byFile[f] = fileHits.length;
      totalCount += fileHits.length;
    }

    const ceiling = validCeilings.get(f) ?? 0;
    if (fileHits.length > ceiling) {
      const linesText = fileHits.slice(0, 12).map((h) => h.line).join(", ") + (fileHits.length > 12 ? ", ..." : "");
      errors.push(
        `${f}: ${fileHits.length} uncommented empty catch block(s) exceeds baseline ceiling ${ceiling} (lines: ${linesText}; handle or log the error; only cleanup/resource-release fallbacks may remain empty with a brief inline comment explaining why)`
      );
    }
  }

  return { totalCount, byFile, hits };
}

/**
 * Rule 3b: Exact syntactic empty Promise .catch() handler detection
 * (`.catch(<cb>)` / `?.catch(<cb>)` with `[async] (<params>) => { [;]* }`,
 * `[async] <ident> => { [;]* }`, or `[async] function [<name>](<params>) { [;]* }`).
 * Set `ignoreComments: true` to strip JS comments when checking emptiness.
 * Baseline is shrink-only: actual < ceiling yields 0 errors and 0 warnings.
 */
export function checkEmptyPromiseCatches({
  files,
  parsedModules,
  baselineMap,
  errors,
  ignoreComments = false,
  allowExplicitExemption = true,
  allowCleanupComment = false,
}) {
  const fileSet = new Set(files);
  const base = baselineMap || {};
  const validCeilings = new Map();

  if (typeof base !== "object" || Array.isArray(base)) {
    errors.push("baseline.emptyPromiseCatchBaseline must be an object");
  } else {
    for (const f of Object.keys(base).sort()) {
      const ceiling = base[f];
      if (!fileSet.has(f)) {
        errors.push(`baseline.emptyPromiseCatchBaseline references deleted/out-of-scope file: ${f}`);
        continue;
      }
      if (typeof ceiling !== "number" || !Number.isInteger(ceiling) || ceiling <= 0) {
        errors.push(`baseline.emptyPromiseCatchBaseline["${f}"] must be a positive integer (got ${JSON.stringify(ceiling)})`);
        continue;
      }
      validCeilings.set(f, ceiling);
    }
  }

  const byFile = {};
  const hits = [];
  let totalCount = 0;

  for (const f of files) {
    const mod = parsedModules.get(f);
    if (!mod) continue;
    const { code, tokens, pairs } = mod;
    const fileHits = [];

    for (let idx = 1; idx < tokens.length; idx++) {
      const tok = tokens[idx];
      if (tok.type !== "ident" || tok.value !== "catch") continue;

      const prev = tokens[idx - 1];
      if (!prev || prev.type !== "punct" || (prev.value !== "." && prev.value !== "?.")) continue;

      const openParen = tokens[idx + 1];
      if (!openParen || openParen.type !== "punct" || openParen.value !== "(") continue;
      const callClose = pairs[idx + 1];
      if (callClose <= idx + 1) continue;

      let p = idx + 2;
      const maybeAsync =
        tokens[p]?.type === "ident" &&
        tokens[p].value === "async" &&
        tokens[p + 1] &&
        !(tokens[p + 1].type === "punct" && tokens[p + 1].value === "=>") &&
        tokens[p].line === tokens[p + 1].line;
      if (maybeAsync) p++;

      let bodyOpenIdx = -1;
      if (tokens[p]?.type === "punct" && tokens[p].value === "(") {
        const pClose = pairs[p];
        if (pClose > p && tokens[pClose + 1]?.type === "punct" && tokens[pClose + 1].value === "=>") {
          bodyOpenIdx = pClose + 2;
        }
      } else if (tokens[p]?.type === "ident" && tokens[p].value === "function") {
        let k = p + 1;
        if (tokens[k]?.type === "ident") k++;
        if (tokens[k]?.type === "punct" && tokens[k].value === "(") {
          const pClose = pairs[k];
          if (pClose > k) {
            bodyOpenIdx = pClose + 1;
          }
        }
      } else if (
        tokens[p]?.type === "ident" &&
        tokens[p + 1]?.type === "punct" &&
        tokens[p + 1].value === "=>"
      ) {
        bodyOpenIdx = p + 2;
      }

      if (bodyOpenIdx === -1) continue;
      const bodyOpen = tokens[bodyOpenIdx];
      if (!bodyOpen || bodyOpen.type !== "punct" || bodyOpen.value !== "{") continue;
      const bodyClose = pairs[bodyOpenIdx];
      if (bodyClose <= bodyOpenIdx) continue;

      const isSingleArg =
        bodyClose + 1 === callClose ||
        (tokens[bodyClose + 1]?.type === "punct" &&
          tokens[bodyClose + 1].value === "," &&
          bodyClose + 2 === callClose);
      if (!isSingleArg) continue;

      let allSemi = true;
      for (let k = bodyOpenIdx + 1; k < bodyClose; k++) {
        if (!(tokens[k].type === "punct" && tokens[k].value === ";")) {
          allSemi = false;
          break;
        }
      }
      if (!allSemi) continue;

      const inner = code.slice(bodyOpen.end, tokens[bodyClose].start);
      if (isCatchBodyEmpty(inner, { ignoreComments, allowExplicitExemption, allowCleanupComment })) {
        fileHits.push({ file: f, line: tok.line });
        hits.push({ file: f, line: tok.line });
      }
    }

    if (fileHits.length > 0) {
      byFile[f] = fileHits.length;
      totalCount += fileHits.length;
    }

    const ceiling = validCeilings.get(f) ?? 0;
    if (fileHits.length > ceiling) {
      const linesText = fileHits.slice(0, 12).map((h) => h.line).join(", ") + (fileHits.length > 12 ? ", ..." : "");
      errors.push(
        `${f}: ${fileHits.length} uncommented empty .catch() handler(s) exceeds baseline ceiling ${ceiling} (lines: ${linesText}; handle or log the error; only cleanup/resource-release fallbacks may remain empty with a brief inline comment explaining why)`
      );
    }
  }

  return { totalCount, byFile, hits };
}

/**
 * Rule 3c: Comment-only empty catch audit (strips comments before testing statement presence).
 * Prevents hollow placeholder comments (e.g. `/* 忽略 *\/`, `// ignore`, `/* TODO *\/`, empty `/* *\/`)
 * from bypassing empty-catch detection, while supporting explicit best-effort cleanup exemptions
 * (`/* gw-lint-allow-empty-catch: <concrete reason> *\/`) without forcing noisy blanket log() calls.
 * When `strictDirective` is true, every comment-only empty catch must carry an explicit exemption
 * directive (or match an optional custom `allowComment(text, hit)` whitelist).
 */
export function checkCommentOnlyEmptyCatches({
  files,
  parsedModules,
  errors,
  strictDirective = false,
  allowComment = null,
}) {
  const byFile = {};
  const hits = [];
  const commentOnlyHits = [];
  let totalCommentOnly = 0;
  let violationCount = 0;

  for (const f of files) {
    const mod = parsedModules.get(f);
    if (!mod) continue;
    const { code, tokens, pairs } = mod;
    const fileViolations = [];

    for (const block of collectZeroStmtCatchBlocks(code, tokens, pairs)) {
      if (/^[\s;]*$/.test(block.inner)) continue; // handled by Rule 3 / 3b
      if (!/^[\s;]*$/.test(stripJsComments(block.inner))) continue;
      totalCommentOnly++;
      const comment = extractJsCommentText(block.inner);
      const entry = { file: f, line: block.line, kind: block.kind, comment };
      commentOnlyHits.push(entry);

      if (hasExplicitEmptyCatchExemption(block.inner)) continue;
      const hollow = isHollowEmptyCatchComment(block.inner);
      const allowedByCustom = !hollow && typeof allowComment === "function" && !!allowComment(comment, entry);
      if (hollow || (strictDirective && !allowedByCustom)) {
        fileViolations.push(entry);
        hits.push(entry);
      }
    }

    if (fileViolations.length > 0) {
      byFile[f] = fileViolations.length;
      violationCount += fileViolations.length;
      const linesText = fileViolations.slice(0, 12).map((h) => `${h.line}(${h.kind})`).join(", ") + (fileViolations.length > 12 ? ", ..." : "");
      errors.push(
        `${f}: ${fileViolations.length} comment-only empty catch block(s) with hollow/unapproved comment (lines: ${linesText}; handle the error or annotate genuine best-effort cleanup with /* gw-lint-allow-empty-catch: <concrete reason> */ — do not add blanket log() in tight cleanup loops)`
      );
    }
  }

  return { totalCommentOnly, violationCount, byFile, hits, commentOnlyHits };
}

const FS_SYNC_WRITE_FNS = new Set([
  "writeFileSync",
  "appendFileSync",
  "mkdirSync",
  "rmSync",
  "unlinkSync",
  "renameSync",
  "chmodSync",
  "copyFileSync",
]);

const TIMER_FNS = new Set(["setTimeout", "setInterval", "queueMicrotask", "setImmediate"]);
const SIGNAL_FNS = new Set(["on", "once", "addListener"]);
const CONTROL_FLOW_PAREN_KEYWORDS = new Set(["if", "for", "while", "with", "switch", "catch"]);

const EXPR_INTRO_PUNCTS = new Set([
  "(", "[", ",", "=", "+=", "-=", "*=", "/=", "%=", "**=", "<<=", ">>=", ">>>=",
  "&=", "|=", "^=", "&&=", "||=", "??=", "?", "&&", "||", "??",
  "==", "!=", "===", "!==", "<", "<=", ">", ">=",
  "+", "-", "*", "/", "%", "**", "&", "|", "^", "<<", ">>", ">>>",
  "!", "~", "...",
]);

const EXPR_INTRO_KEYWORDS = new Set([
  "return", "throw", "yield", "await", "of", "in", "void", "typeof", "delete", "new", "instanceof",
]);

const LINE_CONT_PREV_PUNCTS = new Set([
  "(", "[", "{", ",", "=", "+=", "-=", "*=", "/=", "%=", "**=", "<<=", ">>=", ">>>=",
  "&=", "|=", "^=", "&&=", "||=", "??=", "?", ":", "&&", "||", "??",
  "==", "!=", "===", "!==", "<", "<=", ">", ">=",
  "+", "-", "*", "/", "%", "**", "&", "|", "^", "<<", ">>", ">>>",
  "!", "~", "...", ".", "?.", "=>",
]);

const LINE_CONT_PREV_KEYWORDS = new Set(["await", "of", "in", "void", "typeof", "delete", "new", "instanceof"]);
const LINE_CONT_NEXT_PUNCTS = new Set([".", "?.", "?", ":", "&&", "||", "??", "(", "[", ")", "]", "}"]);

const ALLOWED_SIDE_EFFECT_KEYS = new Set(["timer", "fs_write", "signal", "note"]);
const SIDE_EFFECT_COUNT_KEYS = ["timer", "fs_write", "signal"];

function extractFsBindings(tokens) {
  const fsNamespaces = new Set();
  const fsDirectSyncFns = new Set();
  const n = tokens.length;

  for (let i = 0; i < n; i++) {
    const tok = tokens[i];
    if (tok.type !== "ident" || tok.value !== "import" || isPropAccess(tokens, i)) continue;
    const next = tokens[i + 1];
    if (!next || next.type === "string" || (next.type === "punct" && (next.value === "(" || next.value === "."))) {
      continue;
    }

    let fromIdx = -1;
    let braceDepth = 0;
    for (let k = i + 1; k < n; k++) {
      const t = tokens[k];
      if (t.type === "punct" && t.value === "{") braceDepth++;
      else if (t.type === "punct" && t.value === "}") braceDepth = Math.max(0, braceDepth - 1);
      else if (braceDepth === 0 && t.type === "punct" && t.value === ";") break;
      else if (braceDepth === 0 && t.type === "ident" && (t.value === "import" || t.value === "export")) break;
      else if (braceDepth === 0 && t.type === "ident" && t.value === "from" && tokens[k + 1]?.type === "string") {
        fromIdx = k;
        break;
      }
    }
    if (fromIdx === -1) continue;
    if (tokens[fromIdx + 1].value !== "node:fs") continue;

    // Parse clause tokens[i+1 .. fromIdx-1]
    let k = i + 1;
    // Default import: `import fs from "node:fs"` or `import fs, { ... } from "node:fs"`
    if (k < fromIdx && tokens[k].type === "ident") {
      fsNamespaces.add(tokens[k].value);
      k++;
      if (k < fromIdx && tokens[k].type === "punct" && tokens[k].value === ",") k++;
    }
    // Namespace import: `* as fsMod`
    if (
      k + 2 < fromIdx &&
      tokens[k].type === "punct" &&
      tokens[k].value === "*" &&
      tokens[k + 1].type === "ident" &&
      tokens[k + 1].value === "as" &&
      tokens[k + 2].type === "ident"
    ) {
      fsNamespaces.add(tokens[k + 2].value);
      continue;
    }
    // Named imports: `{ writeFileSync, unlinkSync as rmFile, "mkdirSync" as mk }`
    if (k < fromIdx && tokens[k].type === "punct" && tokens[k].value === "{") {
      let j = k + 1;
      while (j < fromIdx && !(tokens[j].type === "punct" && tokens[j].value === "}")) {
        const impTok = tokens[j];
        if (impTok.type === "punct" && impTok.value === ",") {
          j++;
          continue;
        }
        if (impTok.type === "ident" || impTok.type === "string") {
          const importedName = impTok.value;
          let localName = impTok.type === "ident" ? impTok.value : null;
          j++;
          if (j + 1 < fromIdx && tokens[j].type === "ident" && tokens[j].value === "as" && tokens[j + 1].type === "ident") {
            localName = tokens[j + 1].value;
            j += 2;
          }
          if (localName && FS_SYNC_WRITE_FNS.has(importedName)) {
            fsDirectSyncFns.add(localName);
          }
        } else {
          j++;
        }
      }
    }
  }

  return { fsNamespaces, fsDirectSyncFns };
}

function isExprIntroducerBefore(tokens, idx, scopeTop, ternaryColonIndices, allowArrowPrev = false) {
  if (idx <= 0) return false;
  const prev = tokens[idx - 1];
  if (prev.type === "template_head" || prev.type === "template_middle") return true;
  if (prev.type === "punct") {
    if (EXPR_INTRO_PUNCTS.has(prev.value)) return true;
    if (allowArrowPrev && prev.value === "=>") return true;
    if (prev.value === ":") {
      return scopeTop.kind === "obj" || ternaryColonIndices.has(idx - 1);
    }
    return false;
  }
  if (prev.type === "ident" && !isPropAccess(tokens, idx - 1)) {
    if (EXPR_INTRO_KEYWORDS.has(prev.value)) return true;
    if (prev.value === "default" && idx >= 2) {
      const prevPrev = tokens[idx - 2];
      if (prevPrev.type === "ident" && prevPrev.value === "export" && !isPropAccess(tokens, idx - 2)) {
        return true;
      }
    }
  }
  return false;
}

function isAsiLineBreak(prevTok, curTok) {
  if (!prevTok || !curTok || prevTok.line === curTok.line) return false;
  if (prevTok.type === "template_head" || prevTok.type === "template_middle") return false;
  if (prevTok.type === "punct" && LINE_CONT_PREV_PUNCTS.has(prevTok.value)) return false;
  if (prevTok.type === "ident" && LINE_CONT_PREV_KEYWORDS.has(prevTok.value)) return false;
  if (curTok.type === "punct" && LINE_CONT_NEXT_PUNCTS.has(curTok.value)) return false;
  if (curTok.type === "template_middle" || curTok.type === "template_tail") return false;
  return true;
}

function unwrapParensAround(tokens, pairs, startIdx, endIdx) {
  let left = startIdx;
  let right = endIdx;
  let wrapped = false;
  while (
    left > 0 &&
    tokens[left - 1].type === "punct" &&
    tokens[left - 1].value === "(" &&
    pairs[left - 1] === right + 1
  ) {
    left--;
    right++;
    wrapped = true;
  }
  return { left, right, wrapped };
}

function isFollowedByCall(tokens, idx) {
  const next = tokens[idx + 1];
  if (!next || next.type !== "punct") return false;
  if (next.value === "(") return true;
  if (next.value === "?." && tokens[idx + 2]?.type === "punct" && tokens[idx + 2].value === "(") return true;
  return false;
}

function hasTopLevelCommaBetween(tokens, pairs, startIdx, endIdx) {
  let k = startIdx;
  while (k < endIdx) {
    const t = tokens[k];
    if (t.type === "punct" && (t.value === "(" || t.value === "[" || t.value === "{")) {
      const close = pairs[k];
      k = close > k ? close + 1 : k + 1;
      continue;
    }
    if (t.type === "template_head") {
      const close = pairs[k];
      k = close > k ? close + 1 : k + 1;
      continue;
    }
    if (t.type === "punct" && t.value === ",") return true;
    k++;
  }
  return false;
}

function scanTopLevelSideEffectsForFile(file, code, tokens, pairs) {
  const lines = code.split(/\r\n|\r|\n/);
  const { fsNamespaces, fsDirectSyncFns } = extractFsBindings(tokens);
  const n = tokens.length;

  const scopeStack = [{ kind: "root", closeIdx: -1, fnDelta: 0, ternaryDepth: 0 }];
  const exprArrows = [];
  const staticFieldInits = [];
  const braceSpec = new Map();
  const iifeParamOpens = new Set();
  const staticEqIndices = new Set();
  const ternaryColonIndices = new Set();

  let fnDepth = 0;
  const counts = { timer: 0, fs_write: 0, signal: 0 };
  const fileHits = [];

  const topScope = () => scopeStack[scopeStack.length - 1];

  const pushScope = (frame) => {
    scopeStack.push(frame);
    fnDepth += frame.fnDelta;
  };

  const popScope = () => {
    if (scopeStack.length <= 1) return null;
    const frame = scopeStack.pop();
    fnDepth -= frame.fnDelta;
    return frame;
  };

  const popExprArrowsIfNeeded = (tok, prevTok, isTemplateMiddlePhase = false) => {
    const asi = !isTemplateMiddlePhase && isAsiLineBreak(prevTok, tok);
    while (exprArrows.length > 0) {
      const top = exprArrows[exprArrows.length - 1];
      if (top.d < 0) {
        exprArrows.pop();
        fnDepth -= top.fnDelta;
        continue;
      }
      if (isTemplateMiddlePhase) break;
      if (top.d === 0) {
        if (tok.type === "punct" && (tok.value === ";" || tok.value === ",")) {
          exprArrows.pop();
          fnDepth -= top.fnDelta;
          continue;
        }
        if (tok.type === "punct" && tok.value === ":" && top.arrowTernaryDepth === 0) {
          exprArrows.pop();
          fnDepth -= top.fnDelta;
          continue;
        }
        if (asi) {
          exprArrows.pop();
          fnDepth -= top.fnDelta;
          continue;
        }
      }
      break;
    }
  };

  const popStaticFieldInitsIfNeeded = (tok, prevTok) => {
    const asi = isAsiLineBreak(prevTok, tok);
    while (staticFieldInits.length > 0) {
      const top = staticFieldInits[staticFieldInits.length - 1];
      if (scopeStack.length !== top.scopeDepth) break;
      const shouldPop =
        (tok.type === "punct" && (tok.value === ";" || tok.value === "}")) ||
        asi;
      if (!shouldPop) break;
      staticFieldInits.pop();
      fnDepth -= top.fnDelta;
    }
  };

  for (let i = 0; i < n; i++) {
    const tok = tokens[i];
    const prevTok = i > 0 ? tokens[i - 1] : null;

    // 1. Update exprArrows depth for closing delimiters BEFORE pop checks
    if (tok.type === "template_middle") {
      for (const a of exprArrows) a.d--;
      popExprArrowsIfNeeded(tok, prevTok, true);
      for (const a of exprArrows) a.d++;
      continue;
    }

    if (
      (tok.type === "punct" && (tok.value === ")" || tok.value === "]" || tok.value === "}")) ||
      tok.type === "template_tail"
    ) {
      for (const a of exprArrows) a.d--;
    }

    // Pop any completed expression-body arrows first (e.g. `static f = () => x\nnext`)
    popExprArrowsIfNeeded(tok, prevTok, false);

    // Track arrow-level ternary `?` / `:` at d === 0
    if (exprArrows.length > 0 && tok.type === "punct") {
      const topArrow = exprArrows[exprArrows.length - 1];
      if (topArrow.d === 0) {
        if (tok.value === "?") {
          topArrow.arrowTernaryDepth++;
        } else if (tok.value === ":" && topArrow.arrowTernaryDepth > 0) {
          topArrow.arrowTernaryDepth--;
        }
      }
    }

    // Pop any completed static field initializers at class-body depth
    popStaticFieldInitsIfNeeded(tok, prevTok);

    // 2. Pop matching scope frame on closing delimiters
    if (
      (tok.type === "punct" && (tok.value === ")" || tok.value === "]" || tok.value === "}")) ||
      tok.type === "template_tail"
    ) {
      if (topScope().closeIdx === i) {
        popScope();
      }
      continue;
    }

    // 3. Update exprArrows depth for opening delimiters
    if (
      (tok.type === "punct" && (tok.value === "(" || tok.value === "[" || tok.value === "{")) ||
      tok.type === "template_head"
    ) {
      for (const a of exprArrows) a.d++;
    }

    if (tok.type === "template_head") {
      pushScope({ kind: "tpl", closeIdx: pairs[i], fnDelta: 0, ternaryDepth: 0 });
      continue;
    }

    // 4. Track scope-level ternary `?` / `:` (for distinguishing `cond ? { a: 1 } : { b: 2 }` from `case 1: { ... }`)
    if (tok.type === "punct" && tok.value === "?") {
      topScope().ternaryDepth++;
      continue;
    }
    if (tok.type === "punct" && tok.value === ":") {
      if (topScope().ternaryDepth > 0) {
        topScope().ternaryDepth--;
        ternaryColonIndices.add(i);
      }
      continue;
    }

    // 5. Static field `=` trigger (pre-tagged inside direct class body)
    if (tok.type === "punct" && tok.value === "=" && staticEqIndices.has(i)) {
      staticFieldInits.push({ scopeDepth: scopeStack.length, fnDelta: -1 });
      fnDepth += -1;
      continue;
    }

    // 6. Keyword lookaheads: class, static, function
    if (tok.type === "ident" && tok.value === "class" && !isPropAccess(tokens, i)) {
      // Ignore object property key `{ class: 1 }` or class method named `class()`
      const next = tokens[i + 1];
      if (!(next && next.type === "punct" && (next.value === ":" || next.value === "(" || next.value === "," || next.value === "}"))) {
        // Scan at same bracket depth to locate class body `{`, skipping `extends mk({ a: 1 })`
        let k = i + 1;
        while (k < n) {
          const t = tokens[k];
          if (t.type === "punct" && (t.value === "(" || t.value === "[")) {
            const close = pairs[k];
            k = close > k ? close + 1 : k + 1;
            continue;
          }
          if (t.type === "template_head") {
            const close = pairs[k];
            k = close > k ? close + 1 : k + 1;
            continue;
          }
          if (t.type === "punct" && t.value === "{") {
            braceSpec.set(k, { kind: "class", fnDelta: 1 });
            break;
          }
          if (t.type === "punct" && (t.value === ";" || t.value === "}")) break;
          k++;
        }
      }
      continue;
    }

    if (tok.type === "ident" && tok.value === "static" && topScope().kind === "class" && !isPropAccess(tokens, i)) {
      const next = tokens[i + 1];
      if (next && next.type === "punct" && next.value === "{") {
        // `static { ... }` block
        braceSpec.set(i + 1, { kind: "block", fnDelta: -1 });
      } else if (next && !(next.type === "punct" && (next.value === "(" || next.value === "=" || next.value === ";"))) {
        // Check `static <fieldName> = <expr>` (skip methods `static m() {}`, `static async m() {}`, `static get x() {}`)
        let fieldEnd = i + 1;
        if (next.type === "punct" && next.value === "[") {
          const close = pairs[i + 1];
          if (close > i + 1) fieldEnd = close + 1;
        } else if (next.type === "ident" || next.type === "string" || next.type === "number") {
          fieldEnd = i + 2;
        }
        if (tokens[fieldEnd]?.type === "punct" && tokens[fieldEnd].value === "=") {
          staticEqIndices.add(fieldEnd);
        }
      }
      continue;
    }

    if (tok.type === "ident" && tok.value === "function" && !isPropAccess(tokens, i)) {
      let fnStart = i;
      if (
        i > 0 &&
        tokens[i - 1].type === "ident" &&
        tokens[i - 1].value === "async" &&
        !isPropAccess(tokens, i - 1) &&
        tokens[i - 1].line === tok.line
      ) {
        fnStart = i - 1;
      }
      let k = i + 1;
      if (tokens[k]?.type === "punct" && tokens[k].value === "*") k++;
      if (tokens[k]?.type === "ident") k++;
      if (tokens[k]?.type === "punct" && tokens[k].value === "(") {
        const pOpen = k;
        const pClose = pairs[pOpen];
        if (pClose > pOpen && tokens[pClose + 1]?.type === "punct" && tokens[pClose + 1].value === "{") {
          const bodyOpen = pClose + 1;
          const bodyClose = pairs[bodyOpen];
          let isIife = false;
          if (fnDepth === 0 && bodyClose > bodyOpen) {
            const directExprIife =
              isExprIntroducerBefore(tokens, fnStart, topScope(), ternaryColonIndices, true) &&
              isFollowedByCall(tokens, bodyClose);
            const { right, wrapped } = unwrapParensAround(tokens, pairs, fnStart, bodyClose);
            const wrappedIife = wrapped && isFollowedByCall(tokens, right);
            isIife = directExprIife || wrappedIife;
          }
          if (isIife) {
            braceSpec.set(bodyOpen, { kind: "iife", fnDelta: 0 });
            iifeParamOpens.add(pOpen);
          } else {
            braceSpec.set(bodyOpen, { kind: "fn", fnDelta: 1 });
          }
        }
      }
      continue;
    }

    // 7. Arrow operator `=>`
    if (tok.type === "punct" && tok.value === "=>") {
      let arrowStart = i - 1;
      if (arrowStart >= 0 && tokens[arrowStart].type === "punct" && tokens[arrowStart].value === ")") {
        const pOpen = pairs[arrowStart];
        if (pOpen >= 0) arrowStart = pOpen;
      }
      if (
        arrowStart > 0 &&
        tokens[arrowStart - 1].type === "ident" &&
        tokens[arrowStart - 1].value === "async" &&
        !isPropAccess(tokens, arrowStart - 1) &&
        tokens[arrowStart - 1].line === tokens[arrowStart].line
      ) {
        arrowStart--;
      }

      const next = tokens[i + 1];
      if (next && next.type === "punct" && next.value === "{") {
        const bodyOpen = i + 1;
        const bodyClose = pairs[bodyOpen];
        let isIife = false;
        if (fnDepth === 0 && bodyClose > bodyOpen) {
          const { right, wrapped } = unwrapParensAround(tokens, pairs, arrowStart, bodyClose);
          if (wrapped && isFollowedByCall(tokens, right)) {
            isIife = true;
          }
        }
        braceSpec.set(bodyOpen, isIife ? { kind: "iife", fnDelta: 0 } : { kind: "fn", fnDelta: 1 });
      } else {
        // Expression-body arrow `=> expr`
        let isIife = false;
        if (
          fnDepth === 0 &&
          arrowStart > 0 &&
          tokens[arrowStart - 1].type === "punct" &&
          tokens[arrowStart - 1].value === "("
        ) {
          const firstClose = pairs[arrowStart - 1];
          if (firstClose > i && !hasTopLevelCommaBetween(tokens, pairs, i + 1, firstClose)) {
            const { right, wrapped } = unwrapParensAround(tokens, pairs, arrowStart, firstClose - 1);
            if (wrapped && isFollowedByCall(tokens, right)) {
              isIife = true;
            }
          }
        }
        const delta = isIife ? 0 : 1;
        exprArrows.push({ d: 0, arrowTernaryDepth: 0, fnDelta: delta });
        fnDepth += delta;
      }
      continue;
    }

    // 8. Opening parens `(` with O(1) parameter lookahead
    if (tok.type === "punct" && tok.value === "(") {
      const pClose = pairs[i];
      if (pClose > i) {
        const afterClose = tokens[pClose + 1];
        if (afterClose && afterClose.type === "punct" && afterClose.value === "=>") {
          // Arrow params: check if this is a top-level arrow IIFE so we don't suppress default-param side effects in IIFE
          let arrowStart = i;
          if (
            arrowStart > 0 &&
            tokens[arrowStart - 1].type === "ident" &&
            tokens[arrowStart - 1].value === "async" &&
            !isPropAccess(tokens, arrowStart - 1) &&
            tokens[arrowStart - 1].line === tok.line
          ) {
            arrowStart--;
          }
          let isArrowIife = false;
          if (fnDepth === 0) {
            const afterArrow = tokens[pClose + 2];
            if (afterArrow && afterArrow.type === "punct" && afterArrow.value === "{") {
              const bodyClose = pairs[pClose + 2];
              if (bodyClose > pClose + 2) {
                const { right, wrapped } = unwrapParensAround(tokens, pairs, arrowStart, bodyClose);
                isArrowIife = wrapped && isFollowedByCall(tokens, right);
              }
            } else if (arrowStart > 0 && tokens[arrowStart - 1].type === "punct" && tokens[arrowStart - 1].value === "(") {
              const firstClose = pairs[arrowStart - 1];
              if (firstClose > pClose + 1 && !hasTopLevelCommaBetween(tokens, pairs, pClose + 2, firstClose)) {
                const { right, wrapped } = unwrapParensAround(tokens, pairs, arrowStart, firstClose - 1);
                isArrowIife = wrapped && isFollowedByCall(tokens, right);
              }
            }
          }
          pushScope({ kind: "param", closeIdx: pClose, fnDelta: isArrowIife ? 0 : 1, ternaryDepth: 0 });
          continue;
        }

        if (afterClose && afterClose.type === "punct" && afterClose.value === "{") {
          const inMemberContainer = topScope().kind === "obj" || topScope().kind === "class";
          const isControlFlow =
            !inMemberContainer &&
            ((prevTok?.type === "ident" && !isPropAccess(tokens, i - 1) && CONTROL_FLOW_PAREN_KEYWORDS.has(prevTok.value)) ||
              (prevTok?.type === "ident" &&
                prevTok.value === "await" &&
                !isPropAccess(tokens, i - 1) &&
                tokens[i - 2]?.type === "ident" &&
                tokens[i - 2].value === "for" &&
                !isPropAccess(tokens, i - 2)));

          if (!isControlFlow) {
            const isIifeParam = iifeParamOpens.has(i);
            pushScope({ kind: "param", closeIdx: pClose, fnDelta: isIifeParam ? 0 : 1, ternaryDepth: 0 });
            if (!braceSpec.has(pClose + 1)) {
              braceSpec.set(pClose + 1, { kind: "fn", fnDelta: 1 });
            }
            continue;
          }
        }
      }
      pushScope({ kind: "paren", closeIdx: pClose, fnDelta: 0, ternaryDepth: 0 });
      continue;
    }

    if (tok.type === "punct" && tok.value === "[") {
      pushScope({ kind: "bracket", closeIdx: pairs[i], fnDelta: 0, ternaryDepth: 0 });
      continue;
    }

    // 9. Opening brace `{` classification (never reuses scanJsModule's exprAllowed)
    if (tok.type === "punct" && tok.value === "{") {
      const closeIdx = pairs[i];
      const spec = braceSpec.get(i);
      if (spec) {
        pushScope({ kind: spec.kind, closeIdx, fnDelta: spec.fnDelta, ternaryDepth: 0 });
      } else if (isExprIntroducerBefore(tokens, i, topScope(), ternaryColonIndices, false)) {
        pushScope({ kind: "obj", closeIdx, fnDelta: 0, ternaryDepth: 0 });
      } else {
        pushScope({ kind: "block", closeIdx, fnDelta: 0, ternaryDepth: 0 });
      }
      continue;
    }

    // 10. Top-level side-effect call matching (only when fnDepth === 0)
    if (fnDepth !== 0 || tok.type !== "ident") continue;
    const next = tokens[i + 1];
    if (!next || next.type !== "punct" || next.value !== "(") continue;

    const propAccess = isPropAccess(tokens, i);
    let hitKind = null;

    if (TIMER_FNS.has(tok.value)) {
      if (!propAccess) {
        hitKind = "timer";
      } else if (
        i >= 2 &&
        tokens[i - 2].type === "ident" &&
        (tokens[i - 2].value === "globalThis" || tokens[i - 2].value === "global") &&
        !isPropAccess(tokens, i - 2)
      ) {
        // Anti-bypass: globalThis.setTimeout(...) / global.setInterval(...) are flagged
        hitKind = "timer";
      }
    } else if (!propAccess && fsDirectSyncFns.has(tok.value)) {
      hitKind = "fs_write";
    } else if (propAccess && i >= 2 && FS_SYNC_WRITE_FNS.has(tok.value)) {
      const owner = tokens[i - 2];
      if (owner.type === "ident" && fsNamespaces.has(owner.value) && !isPropAccess(tokens, i - 2)) {
        hitKind = "fs_write";
      }
    } else if (propAccess && i >= 2 && SIGNAL_FNS.has(tok.value)) {
      const owner = tokens[i - 2];
      if (owner.type === "ident" && owner.value === "process" && !isPropAccess(tokens, i - 2)) {
        hitKind = "signal";
      }
    }

    if (hitKind) {
      counts[hitKind]++;
      fileHits.push({
        file,
        line: tok.line,
        kind: hitKind,
        snippet: (lines[tok.line - 1] ?? "").trim(),
      });
    }
  }

  return { counts, fileHits };
}

/**
 * Rule 4: Precise top-level side-effect guard for gateway/gw/*.mjs (excluding zip-worker.mjs).
 * Tracks timers, synchronous fs writes, and process signal hooks at module load scope.
 */
export function checkTopLevelSideEffects({ gwEsmFiles, parsedModules, baselineMap, errors }) {
  const gwSet = new Set(gwEsmFiles);
  const base = baselineMap || {};
  const validCeilings = new Map();

  if (typeof base !== "object" || Array.isArray(base)) {
    errors.push("baseline.topLevelSideEffects must be an object");
  } else {
    for (const f of Object.keys(base).sort()) {
      const entry = base[f];
      if (!gwSet.has(f)) {
        errors.push(`baseline.topLevelSideEffects references deleted/out-of-scope file: ${f}`);
        continue;
      }
      if (!entry || typeof entry !== "object" || Array.isArray(entry)) {
        errors.push(`baseline.topLevelSideEffects["${f}"] must be an object`);
        continue;
      }

      let entryOk = true;
      for (const k of Object.keys(entry)) {
        if (!ALLOWED_SIDE_EFFECT_KEYS.has(k)) {
          errors.push(`baseline.topLevelSideEffects["${f}"] contains unknown key "${k}" (allowed: timer, fs_write, signal, note)`);
          entryOk = false;
        }
      }
      if (entry.note !== undefined && typeof entry.note !== "string") {
        errors.push(`baseline.topLevelSideEffects["${f}"].note must be a string`);
        entryOk = false;
      }

      const norm = { timer: 0, fs_write: 0, signal: 0 };
      for (const k of SIDE_EFFECT_COUNT_KEYS) {
        if (entry[k] !== undefined) {
          if (typeof entry[k] !== "number" || !Number.isInteger(entry[k]) || entry[k] < 0) {
            errors.push(`baseline.topLevelSideEffects["${f}"].${k} must be a non-negative integer (got ${JSON.stringify(entry[k])})`);
            entryOk = false;
          } else {
            norm[k] = entry[k];
          }
        }
      }

      if (entryOk && norm.timer + norm.fs_write + norm.signal === 0) {
        errors.push(`baseline.topLevelSideEffects["${f}"] has zero total count (remove stale entry)`);
        entryOk = false;
      }
      if (entryOk) {
        validCeilings.set(f, norm);
      }
    }
  }

  const byFile = {};
  const hits = [];
  let totalCount = 0;

  for (const f of gwEsmFiles) {
    const mod = parsedModules.get(f);
    if (!mod) continue;
    const { counts, fileHits } = scanTopLevelSideEffectsForFile(f, mod.code, mod.tokens, mod.pairs);
    const sum = counts.timer + counts.fs_write + counts.signal;
    if (sum > 0) {
      byFile[f] = counts;
      totalCount += sum;
      for (const h of fileHits) hits.push(h);
    }

    const ceiling = validCeilings.get(f) || { timer: 0, fs_write: 0, signal: 0 };
    for (const k of SIDE_EFFECT_COUNT_KEYS) {
      if (counts[k] > ceiling[k]) {
        const kindHits = fileHits.filter((h) => h.kind === k);
        const detail = kindHits.slice(0, 6).map((h) => `L${h.line}`).join(", ") + (kindHits.length > 6 ? ", ..." : "");
        errors.push(
          `${f}: top-level ${k} side effect count ${counts[k]} exceeds baseline ceiling ${ceiling[k]} (${detail})`
        );
      }
    }
  }

  return { totalCount, byFile, hits };
}

const ENGINE_ADAPTER_RE = /^gateway\/gw\/engine-([a-z0-9]+)-adapter\.mjs$/;

/**
 * Classify engine-internal modules by family ("agy" | "codex" | null).
 * Adapters (`engine-*-adapter.mjs`) and the abstract port (`engine-port.mjs`) return null.
 */
export function engineFamilyOf(relPath) {
  if (typeof relPath !== "string" || !relPath.startsWith("gateway/gw/")) return null;
  const base = relPath.slice("gateway/gw/".length);
  if (base.includes("/")) return null;
  if (
    base === "acp.mjs" ||
    base.startsWith("acp-") ||
    base.startsWith("agy-") ||
    base === "openaicompat.mjs" ||
    base.startsWith("openaicompat-") ||
    base === "teamwork-guard.mjs"
  ) {
    return "agy";
  }
  if (base.startsWith("codex-")) {
    return "codex";
  }
  return null;
}

/**
 * Rule 5: Engine isolation wall.
 * Forbids non-engine modules (including server.mjs & engine-port.mjs) from directly
 * importing (static or literal dynamic) engine-internal files (acp*, agy-*, openaicompat*,
 * teamwork-guard.mjs, codex-*). Only same-family engine internals and the matching
 * engine-<family>-adapter.mjs may import that family's modules.
 */
export function checkEngineIsolationWall({ esmFiles, combinedAdj, combinedEdgeLines, errors }) {
  let violationCount = 0;

  for (const from of esmFiles) {
    const fromFamily = engineFamilyOf(from);
    const adapterMatch = from.match(ENGINE_ADAPTER_RE);
    const adapterFamily = adapterMatch ? adapterMatch[1] : null;
    const targets = [...(combinedAdj.get(from) || [])].sort();

    for (const to of targets) {
      const toFamily = engineFamilyOf(to);
      if (!toFamily) continue;
      if (fromFamily === toFamily) continue;
      if (adapterFamily === toFamily) continue;

      const line = combinedEdgeLines.get(`${from} -> ${to}`) ?? 1;
      if (fromFamily && fromFamily !== toFamily) {
        errors.push(
          `${from}:${line} -> ${to}: engine isolation violation (cross-engine import ${fromFamily} -> ${toFamily} forbidden)`
        );
      } else if (adapterFamily && adapterFamily !== toFamily) {
        errors.push(
          `${from}:${line} -> ${to}: engine isolation violation (adapter engine-${adapterFamily}-adapter.mjs must not import ${toFamily} engine module)`
        );
      } else {
        errors.push(
          `${from}:${line} -> ${to}: engine isolation violation (non-engine module must not import ${toFamily} engine module directly; route via gateway/gw/engine-port.mjs)`
        );
      }
      violationCount++;
    }
  }

  return { violationCount };
}
