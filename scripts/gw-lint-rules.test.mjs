// gw-lint-rules.test.mjs —— Offline unit tests for scripts/gw-lint-rules.mjs & scanJsModule token offsets
// Must run cleanly under plain `node --test` (WITHOUT --experimental-vm-modules).
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { scanJsModule } from "./gw-lint.mjs";
import {
  buildBracketPairs,
  checkExternalSpecifiers,
  checkLayerHierarchy,
  checkEmptyCatches,
  checkEmptyPromiseCatches,
  checkCommentOnlyEmptyCatches,
  stripJsComments,
  hasExplicitEmptyCatchExemption,
  isHollowEmptyCatchComment,
  checkTopLevelSideEffects,
  checkEngineIsolationWall,
  engineFamilyOf,
} from "./gw-lint-rules.mjs";

const SCRIPTS_DIR = path.dirname(fileURLToPath(import.meta.url));

function parseMod(code, extra = {}) {
  const lex = scanJsModule(code);
  return {
    code,
    tokens: lex.tokens,
    pairs: buildBracketPairs(lex.tokens),
    staticSpecifiers: extra.staticSpecifiers || [],
    literalDynamicImports: extra.literalDynamicImports || [],
  };
}

function makeTempRoot(files) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "gw-lint-rules-"));
  for (const [rel, content] of Object.entries(files)) {
    const abs = path.join(dir, rel);
    fs.mkdirSync(path.dirname(abs), { recursive: true });
    fs.writeFileSync(abs, content, "utf8");
  }
  return dir;
}

test("0. scripts/gw-lint-rules.mjs has zero dependency on gw-lint.mjs or node:vm", () => {
  const src = fs.readFileSync(path.join(SCRIPTS_DIR, "gw-lint-rules.mjs"), "utf8");
  assert.doesNotMatch(src, /from\s+["']\.\/gw-lint\.mjs["']/);
  assert.doesNotMatch(src, /["']node:vm["']/);
});

test("1. scanJsModule emits exact [start, end) offsets satisfying src.slice(start, end) === raw without exprBefore", () => {
  const src = [
    "#!/usr/bin/env node",
    "// line comment",
    "/* block\ncomment */",
    'const s = "hello\\nworld", q = \'a\\\'b\';',
    "const r = /[/]abc\\d+/gi;",
    "const n = 10 / 2 + 0xff_00n + .5e-2;",
    "let a = 1; a /= 2; a >>>= 1; a ??= 3;",
    "const tpl = `head ${`inner ${1 + 2}`} mid ${obj?.prop ?? 0} tail`;",
    "const plain = `no sub`;",
    "class C { #priv = 1; m(...args) { return this.#priv; } }",
    'const d = import("./x.mjs");',
  ].join("\n");

  const lex = scanJsModule(src);
  assert.ok(lex.tokens.length > 50);
  for (const t of lex.tokens) {
    assert.equal(typeof t.start, "number", `missing start on ${JSON.stringify(t)}`);
    assert.equal(typeof t.end, "number", `missing end on ${JSON.stringify(t)}`);
    assert.equal(src.slice(t.start, t.end), t.raw, `offset mismatch on ${JSON.stringify(t)}`);
    assert.equal(Object.prototype.hasOwnProperty.call(t, "exprBefore"), false, "must not add exprBefore");
  }
  assert.deepEqual(lex.dynamicImports, [{ kind: "literal", specifier: "./x.mjs", line: 12 }]);
});

test("2. buildBracketPairs matches (), [], {}, and nested template_head..template_tail", () => {
  const src = "const x = fn([1, { a: `hi ${foo({ b: `in ${1}` })} end` }]);";
  const { tokens } = scanJsModule(src);
  const pairs = buildBracketPairs(tokens);
  assert.ok(pairs instanceof Int32Array);
  assert.equal(pairs.length, tokens.length);

  let matchedCount = 0;
  for (let i = 0; i < tokens.length; i++) {
    const j = pairs[i];
    if (j !== -1) {
      assert.equal(pairs[j], i, `asymmetric pair at ${i} <-> ${j}`);
      matchedCount++;
    }
  }
  // 2 parens, 1 bracket, 2 braces, 2 templates => 7 pairs => 14 matched tokens
  assert.equal(matchedCount, 14);
});

test("3. checkExternalSpecifiers enforces node:* allowlist, bans node:test, createRequire, escapes & missing files", () => {
  const root = makeTempRoot({
    "gateway/gw/ok.mjs": 'import fs from "node:fs";\nimport "./peer.mjs";\nexport const ok = fs;\n',
    "gateway/gw/peer.mjs": "export const p = 1;\n",
    "gateway/tests/helper.mjs": "export const h = 1;\n",
    "scripts/tool.mjs": "export const t = 1;\n",
  });
  try {
    // Valid case
    {
      const errors = [];
      const parsedModules = new Map([
        [
          "gateway/gw/ok.mjs",
          parseMod('import fs from "node:fs";\nimport "./peer.mjs";\n', {
            staticSpecifiers: [
              { specifier: "node:fs", line: 1 },
              { specifier: "./peer.mjs", line: 2 },
            ],
          }),
        ],
      ]);
      const res = checkExternalSpecifiers({ root, esmFiles: ["gateway/gw/ok.mjs"], parsedModules, errors });
      assert.equal(res.errorCount, 0);
      assert.deepEqual(errors, []);
    }

    // Disallowed non-relative specifiers & relative path escapes / gateway/tests / missing target
    {
      const errors = [];
      const code = [
        'import "fs";',
        'import "lodash";',
        'import "node:typo";',
        'import "node:test";',
        'import "node:test/reporters";',
        'import "file:///tmp/x.mjs";',
        'import "data:text/javascript,1";',
        'import "http://example.com/a.mjs";',
        'import "../../scripts/tool.mjs";',
        'import "../tests/helper.mjs";',
        'import "./does-not-exist.mjs";',
        'const a = () => import("../tests/helper.mjs");',
        'const b = () => import("lodash");',
      ].join("\n");
      const parsedModules = new Map([
        [
          "gateway/gw/bad.mjs",
          parseMod(code, {
            staticSpecifiers: [
              { specifier: "fs", line: 1 },
              { specifier: "lodash", line: 2 },
              { specifier: "node:typo", line: 3 },
              { specifier: "node:test", line: 4 },
              { specifier: "node:test/reporters", line: 5 },
              { specifier: "file:///tmp/x.mjs", line: 6 },
              { specifier: "data:text/javascript,1", line: 7 },
              { specifier: "http://example.com/a.mjs", line: 8 },
              { specifier: "../../scripts/tool.mjs", line: 9 },
              { specifier: "../tests/helper.mjs", line: 10 },
              { specifier: "./does-not-exist.mjs", line: 11 },
            ],
            literalDynamicImports: [
              { specifier: "../tests/helper.mjs", line: 12 },
              { specifier: "lodash", line: 13 },
            ],
          }),
        ],
      ]);
      const res = checkExternalSpecifiers({ root, esmFiles: ["gateway/gw/bad.mjs"], parsedModules, errors });
      assert.equal(res.errorCount, 13, JSON.stringify(errors, null, 2));
      assert.ok(errors.some((e) => e.includes("escapes gateway/")));
      assert.ok(errors.some((e) => e.includes("prod module must not import gateway/tests/")));
      assert.ok(errors.some((e) => e.includes("prod module must not dynamically import gateway/tests/")));
      assert.ok(errors.some((e) => e.includes("target does not exist")));
      assert.ok(errors.some((e) => e.includes("node:test")));
    }

    // createRequire bypass variants
    {
      const errors = [];
      const code = [
        'import { createRequire } from "node:module";',
        'import { "createRequire" as cr } from "node:module";',
        'import * as m from "node:module";',
        "const a = m.createRequire;",
        "const b = m?.createRequire;",
        'const c = m["createRequire"];',
        "const d = m['createRequire'];",
        "const e = m[`createRequire`];",
      ].join("\n");
      const parsedModules = new Map([
        [
          "gateway/gw/cr.mjs",
          parseMod(code, {
            staticSpecifiers: [{ specifier: "node:module", line: 1 }],
          }),
        ],
      ]);
      const res = checkExternalSpecifiers({ root, esmFiles: ["gateway/gw/cr.mjs"], parsedModules, errors });
      assert.equal(res.errorCount, 7, JSON.stringify(errors, null, 2));
    }
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test("4. checkLayerHierarchy enforces strict L0, workers/entrypoints no-incoming, monotonic rank, and metadata hygiene", () => {
  const esmFiles = [
    "gateway/gw/l0.mjs",
    "gateway/gw/l1.mjs",
    "gateway/gw/l2.mjs",
    "gateway/gw/l3.mjs",
    "gateway/gw/worker.mjs",
    "gateway/server.mjs",
    "gateway/boot.mjs",
  ];
  const validLayers = {
    schemaVersion: 1,
    layers: {
      L0: ["gateway/gw/l0.mjs"],
      L1: ["gateway/gw/l1.mjs"],
      L2: ["gateway/gw/l2.mjs"],
      L3: ["gateway/gw/l3.mjs"],
      workers: ["gateway/gw/worker.mjs"],
      entrypoints: ["gateway/boot.mjs", "gateway/server.mjs"],
    },
  };

  // Null layers skips cleanly
  {
    const errors = [];
    const res = checkLayerHierarchy({
      esmFiles,
      combinedAdj: new Map(esmFiles.map((f) => [f, new Set()])),
      combinedEdgeLines: new Map(),
      layersConfig: null,
      errors,
    });
    assert.deepEqual(res, { active: false, layeredModules: 0 });
    assert.deepEqual(errors, []);
  }

  // Valid DAG passes
  {
    const errors = [];
    const adj = new Map([
      ["gateway/gw/l0.mjs", new Set()],
      ["gateway/gw/l1.mjs", new Set(["gateway/gw/l0.mjs"])],
      ["gateway/gw/l2.mjs", new Set(["gateway/gw/l1.mjs"])],
      ["gateway/gw/l3.mjs", new Set(["gateway/gw/l2.mjs"])],
      ["gateway/gw/worker.mjs", new Set(["gateway/gw/l1.mjs"])],
      ["gateway/server.mjs", new Set(["gateway/gw/l3.mjs"])],
      ["gateway/boot.mjs", new Set(["gateway/gw/l1.mjs"])],
    ]);
    const res = checkLayerHierarchy({
      esmFiles,
      combinedAdj: adj,
      combinedEdgeLines: new Map(),
      layersConfig: validLayers,
      errors,
    });
    assert.deepEqual(res, { active: true, layeredModules: 7 });
    assert.deepEqual(errors, []);
  }

  // Violations: L0 outgoing, L1->L2, worker incoming, entrypoint->entrypoint, unregistered, unknown layer, dup, stale
  {
    const errors = [];
    const adj = new Map([
      ["gateway/gw/l0.mjs", new Set(["gateway/gw/l1.mjs"])],
      ["gateway/gw/l1.mjs", new Set(["gateway/gw/l2.mjs"])],
      ["gateway/gw/l2.mjs", new Set(["gateway/gw/worker.mjs"])],
      ["gateway/gw/l3.mjs", new Set()],
      ["gateway/gw/worker.mjs", new Set()],
      ["gateway/server.mjs", new Set(["gateway/boot.mjs"])],
      ["gateway/boot.mjs", new Set()],
      ["gateway/gw/unreg-zero.mjs", new Set()],
      ["gateway/gw/unreg-l0dep.mjs", new Set(["gateway/gw/l0.mjs"])],
      ["gateway/gw/unreg-l2dep.mjs", new Set(["gateway/gw/l2.mjs"])],
    ]);
    const brokenLayers = {
      layers: {
        ...validLayers.layers,
        L1: ["gateway/gw/l1.mjs", "gateway/gw/l0.mjs", "gateway/gw/deleted.mjs"],
        L99: ["gateway/gw/l3.mjs"],
      },
    };
    checkLayerHierarchy({
      esmFiles: [...esmFiles, "gateway/gw/unreg-zero.mjs", "gateway/gw/unreg-l0dep.mjs", "gateway/gw/unreg-l2dep.mjs"],
      combinedAdj: adj,
      combinedEdgeLines: new Map([["gateway/gw/l0.mjs -> gateway/gw/l1.mjs", 5]]),
      layersConfig: brokenLayers,
      errors,
    });
    assert.ok(errors.some((e) => e.includes('unknown layer "L99"')));
    assert.ok(errors.some((e) => e.includes('duplicate module "gateway/gw/l0.mjs"')));
    assert.ok(errors.some((e) => e.includes('stale/missing module "gateway/gw/deleted.mjs"')));
    assert.ok(errors.some((e) => e.includes("gateway/gw/unreg-zero.mjs") && e.includes(">= L0")));
    assert.ok(errors.some((e) => e.includes("gateway/gw/unreg-l0dep.mjs") && e.includes(">= L1")));
    assert.ok(errors.some((e) => e.includes("gateway/gw/unreg-l2dep.mjs") && e.includes(">= L2")));
    assert.ok(errors.some((e) => e.includes("L0 module must have 0 outgoing")));
    assert.ok(errors.some((e) => e.includes("layer violation (L1 -> L2")));
    assert.ok(errors.some((e) => e.includes("workers module must not have incoming")));
    assert.ok(errors.some((e) => e.includes("entrypoints module must not have incoming")));
  }
});

test("5. checkEmptyCatches matches try {} catch [(e)] { [;]* } with zero false positives and strict baseline hygiene", () => {
  const code = [
    "try { a(); } catch {}",                       // hit 1 (L1)
    "try { a(); } catch (e) {}",                   // hit 2 (L2)
    "try { a(); } catch ({ code }) { ; ; }",       // hit 3 (L3)
    "try { a(); } catch { /* intentional */ }",    // ok: block comment
    "try { a(); } catch (e) {\n  // ignore\n}",    // ok: line comment
    "try { a(); } catch (e) { log(e); }",          // ok: non-empty
    "const o = { catch(e) {}, catch: 1 };",        // ok: object method & prop
    "class P { catch(e) {} }",                     // ok: class method
    "Promise.resolve().catch(() => {});",          // ok: .catch()
    "obj.try(); { } catch (e) {}",                 // ok: obj.try() is not try-statement
  ].join("\n");

  const parsedModules = new Map([["gateway/gw/a.mjs", parseMod(code)]]);

  // Without baseline -> fails with 3 hits
  {
    const errors = [];
    const res = checkEmptyCatches({
      files: ["gateway/gw/a.mjs"],
      parsedModules,
      baselineMap: {},
      errors,
    });
    assert.equal(res.totalCount, 3);
    assert.deepEqual(res.byFile, { "gateway/gw/a.mjs": 3 });
    assert.deepEqual(
      res.hits.map((h) => h.line),
      [1, 2, 3]
    );
    assert.equal(errors.length, 1);
  }

  // With ceiling > actual (shrunk debt) -> 0 errors
  {
    const errors = [];
    checkEmptyCatches({
      files: ["gateway/gw/a.mjs"],
      parsedModules,
      baselineMap: { "gateway/gw/a.mjs": 5 },
      errors,
    });
    assert.deepEqual(errors, []);
  }

  // Hygiene: deleted file, zero, negative, non-integer -> errors
  {
    const errors = [];
    checkEmptyCatches({
      files: ["gateway/gw/a.mjs"],
      parsedModules,
      baselineMap: {
        "gateway/gw/deleted.mjs": 2,
        "gateway/gw/a.mjs": 0,
      },
      errors,
    });
    assert.ok(errors.some((e) => e.includes("deleted/out-of-scope file")));
    assert.ok(errors.some((e) => e.includes("positive integer")));
  }
});

test("5b. checkEmptyPromiseCatches detects uncommented empty .catch() handlers with zero false positives and strict baseline hygiene", () => {
  const code = [
    "Promise.resolve().catch(() => {});",                       // hit 1 (L1)
    "Promise.resolve().catch((e) => {});",                      // hit 2 (L2)
    "Promise.resolve().catch(async () => {});",                 // hit 3 (L3)
    "Promise.resolve().catch(e => {});",                        // hit 4 (L4)
    "Promise.resolve().catch(function() {});",                  // hit 5 (L5)
    "Promise.resolve().catch(() => { ; });",                    // hit 6 (L6)
    "p?.catch(() => {});",                                      // hit 7 (L7)
    "Promise.resolve().catch(() => {},);",                      // hit 8 (L8)
    "Promise.resolve().catch(async => {});",                    // hit 9 (L9: sync param named async)
    "Promise.resolve().catch(async function named(e) { ; });",  // hit 10 (L10)
    "Promise.resolve().catch(() => { /* cleanup */ });",        // ok: block comment
    "Promise.resolve().catch(() => {\n  // ignore\n});",        // ok: line comment
    "Promise.resolve().catch(() => null);",                     // ok: expression body
    "Promise.resolve().catch((e) => { log(e); });",             // ok: statement body
    "Promise.resolve().catch(async (e) => { log(e); });",       // ok: async statement body
    "Promise.resolve().catch(() => {}, extraArg);",             // ok: multiple args
    "Promise.resolve().catch(onErr);",                          // ok: function ref
  ].join("\n");

  const parsedModules = new Map([["gateway/gw/a.mjs", parseMod(code)]]);

  // Without baseline -> fails with 10 hits
  {
    const errors = [];
    const res = checkEmptyPromiseCatches({
      files: ["gateway/gw/a.mjs"],
      parsedModules,
      baselineMap: {},
      errors,
    });
    assert.equal(res.totalCount, 10);
    assert.deepEqual(res.byFile, { "gateway/gw/a.mjs": 10 });
    assert.deepEqual(
      res.hits.map((h) => h.line),
      [1, 2, 3, 4, 5, 6, 7, 8, 9, 10]
    );
    assert.equal(errors.length, 1);
    assert.match(errors[0], /exceeds baseline ceiling 0/);
  }

  // With ceiling > actual (reduced count) -> 0 errors
  {
    const errors = [];
    checkEmptyPromiseCatches({
      files: ["gateway/gw/a.mjs"],
      parsedModules,
      baselineMap: { "gateway/gw/a.mjs": 12 },
      errors,
    });
    assert.deepEqual(errors, []);
  }

  // Hygiene: deleted/non-existent file, zero, negative, non-integer -> errors
  {
    const errors = [];
    checkEmptyPromiseCatches({
      files: ["gateway/gw/a.mjs"],
      parsedModules,
      baselineMap: {
        "gateway/gw/deleted.mjs": 2,
        "gateway/gw/a.mjs": 0,
      },
      errors,
    });
    assert.ok(errors.some((e) => e.includes("deleted/out-of-scope file")));
    assert.ok(errors.some((e) => e.includes("positive integer")));
  }

  {
    const errors = [];
    checkEmptyPromiseCatches({
      files: ["gateway/gw/a.mjs"],
      parsedModules,
      baselineMap: { "gateway/gw/a.mjs": -1 },
      errors,
    });
    assert.ok(errors.some((e) => e.includes("positive integer")));
  }
});

test("6. checkTopLevelSideEffects detects real top-level timers/fs_write/signal and rejects false positives", () => {
  const truePositives = [
    'import fs from "node:fs";',
    'import * as fsNs from "node:fs";',
    'import { writeFileSync, unlinkSync as rmFile, "mkdirSync" as mk } from "node:fs";',
    "setTimeout(() => {}, 10);",                         // timer 1
    "setInterval(() => {}, 10);",                        // timer 2
    "queueMicrotask(() => {});",                         // timer 3
    "setImmediate(() => {});",                           // timer 4
    "globalThis.setTimeout(() => {}, 10);",              // timer 5 (anti-bypass)
    "global.setInterval(() => {}, 10);",                 // timer 6 (anti-bypass)
    'fs.writeFileSync("/tmp/a", "x");',                  // fs_write 1
    'fsNs.chmodSync("/tmp/a", 0o600);',                  // fs_write 2
    'writeFileSync("/tmp/a", "x");',                     // fs_write 3
    'rmFile("/tmp/a");',                                 // fs_write 4
    'mk("/tmp/d");',                                     // fs_write 5
    'process.on("SIGTERM", () => {});',                  // signal 1
    'process.once("SIGINT", () => {});',                 // signal 2
    'process.addListener("SIGHUP", () => {});',          // signal 3
    "if (LIVE) { if (flag) { setTimeout(() => {}, 1); } }", // timer 7 (nested blocks!)
    "switch (x) { case 1: { setTimeout(() => {}, 1); break; } default: { setInterval(() => {}, 1); } }", // timer 8, 9
    "lbl: { queueMicrotask(() => {}); }",                // timer 10
  ].join("\n");

  const safeCode = [
    'import fs from "node:fs";',
    "obj.setTimeout(() => {}, 10);",
    "x.globalThis.setTimeout(() => {}, 10);",
    'fs.readFileSync("/tmp/a", "utf8");',
    "onShutdown(() => { setTimeout(() => {}, 10); });",
    "function inside() { if (LIVE) { if (flag) { setTimeout(() => {}, 1); } } }",
    "const arrowDefault = (x = setTimeout(() => {}, 1)) => x;",
    "const objMethod = { m(x = setTimeout(() => {}, 1)) { setInterval(() => {}, 1); }, catch(e) { setTimeout(() => {}, 1); } };",
    "const ternObj = cond ? { a() { setTimeout(() => {}, 1); } } : { b() { setInterval(() => {}, 1); } };",
    "function helper() { setTimeout(() => {}, 1); }\n(a || b).run();",
    "class Safe extends mk({ a: 1 }) { timer = setTimeout(() => {}, 1); m(x = setTimeout(() => {}, 1)) { setInterval(() => {}, 1); } static m2() { setTimeout(() => {}, 1); } static() { setTimeout(() => {}, 1); } }",
    "const kw = { class: 1 };",
    "function makeLocalClass() { class Local { static { setTimeout(() => {}, 1); } static t = setInterval(() => {}, 1); } return Local; }",
    "const nestedArrow = a => b => setTimeout(() => {}, 1);",
    "const ternArrow = x => x ? setTimeout(() => {}, 1) : setInterval(() => {}, 1);",
  ].join("\n");

  // True positives test
  {
    const errors = [];
    const parsedModules = new Map([["gateway/gw/tp.mjs", parseMod(truePositives)]]);
    const res = checkTopLevelSideEffects({
      gwEsmFiles: ["gateway/gw/tp.mjs"],
      parsedModules,
      baselineMap: {},
      errors,
    });
    assert.deepEqual(res.byFile["gateway/gw/tp.mjs"], { timer: 10, fs_write: 5, signal: 3 }, JSON.stringify(res.hits, null, 2));
    assert.equal(res.totalCount, 18);
    assert.equal(errors.length, 3);
  }

  // Zero false positives on safe constructs
  {
    const errors = [];
    const parsedModules = new Map([["gateway/gw/safe.mjs", parseMod(safeCode)]]);
    const res = checkTopLevelSideEffects({
      gwEsmFiles: ["gateway/gw/safe.mjs"],
      parsedModules,
      baselineMap: {},
      errors,
    });
    assert.equal(res.totalCount, 0, JSON.stringify(res.hits, null, 2));
    assert.deepEqual(errors, []);
  }
});

test("7. checkTopLevelSideEffects catches top-level IIFEs, class static initializers, and expression-arrow pops", () => {
  const tricky = [
    'import fs from "node:fs";',
    "(function () { setTimeout(() => {}, 1); })();",                         // timer 1 (wrapped fn IIFE)
    "(async function () { setInterval(() => {}, 1); })();",                 // timer 2 (wrapped async fn IIFE)
    "!function () { queueMicrotask(() => {}); }();",                        // timer 3 (direct expr IIFE)
    "(function () { setImmediate(() => {}); }());",                         // timer 4 (Crockford IIFE)
    "(() => { setTimeout(() => {}, 1); })();",                              // timer 5 (arrow block IIFE)
    "(async () => { fs.chmodSync('/tmp/k', 0o600); })();",                  // fs_write 1 (async arrow block IIFE)
    "(() => setTimeout(() => {}, 1))();",                                   // timer 6 (arrow expr IIFE)
    "class Top { static { setTimeout(() => {}, 1); } static x = setInterval(() => {}, 1); static f = () => setTimeout(() => {}, 1); inst = setTimeout(() => {}, 1); }", // timer 7, 8 (f & inst safe!)
    "const o = { a: () => setTimeout(() => {}, 1), b: setInterval(() => {}, 1) };", // timer 9 (comma pops arrow!)
    "const t = `${x => setTimeout(() => {}, 1)} ${setTimeout(() => {}, 1)}`;",      // timer 10 (template_middle pops arrow!)
    "const c = cond ? x => setTimeout(() => {}, 1) : setInterval(() => {}, 1);",    // timer 11 (colon pops arrow!)
    "const n = a => b => x\nsetTimeout(() => {}, 1);",                      // timer 12 (ASI multi-pop!)
  ].join("\n");

  const errors = [];
  const parsedModules = new Map([["gateway/gw/tricky.mjs", parseMod(tricky)]]);
  const res = checkTopLevelSideEffects({
    gwEsmFiles: ["gateway/gw/tricky.mjs"],
    parsedModules,
    baselineMap: {},
    errors,
  });
  assert.deepEqual(res.byFile["gateway/gw/tricky.mjs"], { timer: 12, fs_write: 1, signal: 0 }, JSON.stringify(res.hits, null, 2));
});

test("8. checkTopLevelSideEffects enforces baseline hygiene and allows silent debt reduction", () => {
  const code = "setTimeout(() => {}, 1);\n";
  const parsedModules = new Map([["gateway/gw/a.mjs", parseMod(code)]]);

  // Debt reduction (actual 1 < ceiling 3) -> 0 error
  {
    const errors = [];
    checkTopLevelSideEffects({
      gwEsmFiles: ["gateway/gw/a.mjs"],
      parsedModules,
      baselineMap: { "gateway/gw/a.mjs": { timer: 3, note: "legacy" } },
      errors,
    });
    assert.deepEqual(errors, []);
  }

  // Bad baseline entries: deleted file, unknown key, negative, non-integer, zero sum
  {
    const errors = [];
    checkTopLevelSideEffects({
      gwEsmFiles: ["gateway/gw/a.mjs"],
      parsedModules: new Map([["gateway/gw/a.mjs", parseMod("export const a = 1;\n")]]),
      baselineMap: {
        "gateway/gw/gone.mjs": { timer: 1 },
        "gateway/gw/a.mjs": { timer: 0, bogus: 1 },
      },
      errors,
    });
    assert.ok(errors.some((e) => e.includes("deleted/out-of-scope file")));
    assert.ok(errors.some((e) => e.includes('unknown key "bogus"')));
  }

  {
    const errors = [];
    checkTopLevelSideEffects({
      gwEsmFiles: ["gateway/gw/a.mjs"],
      parsedModules: new Map([["gateway/gw/a.mjs", parseMod("export const a = 1;\n")]]),
      baselineMap: {
        "gateway/gw/a.mjs": { timer: 0, fs_write: 0, signal: 0, note: "stale" },
      },
      errors,
    });
    assert.ok(errors.some((e) => e.includes("zero total count")));
  }

  {
    const errors = [];
    checkTopLevelSideEffects({
      gwEsmFiles: ["gateway/gw/a.mjs"],
      parsedModules: new Map([["gateway/gw/a.mjs", parseMod("export const a = 1;\n")]]),
      baselineMap: {
        "gateway/gw/a.mjs": { timer: -1 },
      },
      errors,
    });
    assert.ok(errors.some((e) => e.includes("non-negative integer")));
  }
});

test("9. checkEngineIsolationWall enforces strict engine boundary across non-engine, adapters, server.mjs & cross-engine", () => {
  assert.equal(engineFamilyOf("gateway/gw/acp.mjs"), "agy");
  assert.equal(engineFamilyOf("gateway/gw/acp-pool.mjs"), "agy");
  assert.equal(engineFamilyOf("gateway/gw/agy-usage.mjs"), "agy");
  assert.equal(engineFamilyOf("gateway/gw/openaicompat.mjs"), "agy");
  assert.equal(engineFamilyOf("gateway/gw/openaicompat-codec.mjs"), "agy");
  assert.equal(engineFamilyOf("gateway/gw/teamwork-guard.mjs"), "agy");
  assert.equal(engineFamilyOf("gateway/gw/codex-pool.mjs"), "codex");
  assert.equal(engineFamilyOf("gateway/gw/engine-port.mjs"), null);
  assert.equal(engineFamilyOf("gateway/gw/engine-agy-adapter.mjs"), null);
  assert.equal(engineFamilyOf("gateway/gw/engine-codex-adapter.mjs"), null);
  assert.equal(engineFamilyOf("gateway/gw/queue.mjs"), null);
  assert.equal(engineFamilyOf("gateway/server.mjs"), null);

  // Valid wiring: same-family internals, matching adapters, and business/server -> engine-port/adapter
  {
    const esmFiles = [
      "gateway/gw/engine-port.mjs",
      "gateway/gw/engine-agy-adapter.mjs",
      "gateway/gw/engine-codex-adapter.mjs",
      "gateway/gw/acp.mjs",
      "gateway/gw/acp-pool.mjs",
      "gateway/gw/agy-usage.mjs",
      "gateway/gw/codex-turn.mjs",
      "gateway/gw/codex-pool.mjs",
      "gateway/gw/queue.mjs",
      "gateway/server.mjs",
    ];
    const adj = new Map([
      ["gateway/gw/engine-port.mjs", new Set()],
      ["gateway/gw/engine-agy-adapter.mjs", new Set(["gateway/gw/engine-port.mjs", "gateway/gw/acp.mjs", "gateway/gw/agy-usage.mjs"])],
      ["gateway/gw/engine-codex-adapter.mjs", new Set(["gateway/gw/engine-port.mjs", "gateway/gw/codex-turn.mjs", "gateway/gw/codex-pool.mjs"])],
      ["gateway/gw/acp.mjs", new Set(["gateway/gw/acp-pool.mjs"])],
      ["gateway/gw/acp-pool.mjs", new Set()],
      ["gateway/gw/agy-usage.mjs", new Set(["gateway/gw/acp-pool.mjs"])],
      ["gateway/gw/codex-turn.mjs", new Set(["gateway/gw/codex-pool.mjs"])],
      ["gateway/gw/codex-pool.mjs", new Set()],
      ["gateway/gw/queue.mjs", new Set(["gateway/gw/engine-port.mjs"])],
      ["gateway/server.mjs", new Set(["gateway/gw/engine-port.mjs", "gateway/gw/engine-agy-adapter.mjs", "gateway/gw/queue.mjs"])],
    ]);
    const errors = [];
    const res = checkEngineIsolationWall({ esmFiles, combinedAdj: adj, combinedEdgeLines: new Map(), errors });
    assert.equal(res.violationCount, 0);
    assert.deepEqual(errors, []);
  }

  // Violations: business -> agy, business -> codex, server -> agy, engine-port -> agy, cross-engine, wrong-family adapter
  {
    const esmFiles = [
      "gateway/gw/engine-port.mjs",
      "gateway/gw/engine-agy-adapter.mjs",
      "gateway/gw/acp.mjs",
      "gateway/gw/agy-creds.mjs",
      "gateway/gw/codex-pool.mjs",
      "gateway/gw/queue.mjs",
      "gateway/gw/providers.mjs",
      "gateway/gw/openaicompat.mjs",
      "gateway/server.mjs",
    ];
    const adj = new Map([
      ["gateway/gw/engine-port.mjs", new Set(["gateway/gw/acp.mjs"])],
      ["gateway/gw/engine-agy-adapter.mjs", new Set(["gateway/gw/codex-pool.mjs"])],
      ["gateway/gw/acp.mjs", new Set(["gateway/gw/codex-pool.mjs"])],
      ["gateway/gw/agy-creds.mjs", new Set()],
      ["gateway/gw/codex-pool.mjs", new Set(["gateway/gw/agy-creds.mjs"])],
      ["gateway/gw/queue.mjs", new Set(["gateway/gw/acp.mjs", "gateway/gw/codex-pool.mjs"])],
      ["gateway/gw/providers.mjs", new Set(["gateway/gw/openaicompat.mjs"])],
      ["gateway/gw/openaicompat.mjs", new Set()],
      ["gateway/server.mjs", new Set(["gateway/gw/agy-creds.mjs"])],
    ]);
    const errors = [];
    const res = checkEngineIsolationWall({
      esmFiles,
      combinedAdj: adj,
      combinedEdgeLines: new Map([["gateway/gw/queue.mjs -> gateway/gw/acp.mjs", 26]]),
      errors,
    });
    assert.equal(res.violationCount, 8, JSON.stringify(errors, null, 2));
    assert.ok(errors.some((e) => e.includes("gateway/gw/queue.mjs:26 -> gateway/gw/acp.mjs") && e.includes("route via gateway/gw/engine-port.mjs")));
    assert.ok(errors.some((e) => e.includes("gateway/gw/queue.mjs") && e.includes("gateway/gw/codex-pool.mjs")));
    assert.ok(errors.some((e) => e.includes("gateway/gw/providers.mjs") && e.includes("gateway/gw/openaicompat.mjs")));
    assert.ok(errors.some((e) => e.includes("gateway/server.mjs") && e.includes("gateway/gw/agy-creds.mjs")));
    assert.ok(errors.some((e) => e.includes("gateway/gw/engine-port.mjs") && e.includes("gateway/gw/acp.mjs")));
    assert.ok(errors.some((e) => e.includes("gateway/gw/engine-agy-adapter.mjs") && e.includes("must not import codex")));
    assert.ok(errors.some((e) => e.includes("cross-engine import agy -> codex forbidden")));
    assert.ok(errors.some((e) => e.includes("cross-engine import codex -> agy forbidden")));
  }
});

test("5c. ignoreComments mode detects comment-only empty catch/.catch() while honoring explicit exemption directives", () => {
  assert.equal(stripJsComments("/* a */ ; // b\n").trim(), ";");
  assert.equal(stripJsComments("const s = '/* keep */'; // drop").trim(), "const s = '/* keep */';");
  assert.equal(hasExplicitEmptyCatchExemption("/* gw-lint-allow-empty-catch: close fd best-effort */"), true);
  assert.equal(hasExplicitEmptyCatchExemption("/* gw-lint-allow-empty-catch: 忽略 */"), false);
  assert.equal(hasExplicitEmptyCatchExemption("/* gw-lint-allow-empty-catch: */"), false);
  assert.equal(isHollowEmptyCatchComment("/* 忽略 */"), true);
  assert.equal(isHollowEmptyCatchComment("// ignore"), true);
  assert.equal(isHollowEmptyCatchComment("/* */"), true);
  assert.equal(isHollowEmptyCatchComment("/* 清理临时文件失败不影响主流程 */"), false);

  const code = [
    "try { a(); } catch { /* 忽略 */ }",                                                      // L1: hollow comment -> hit
    "try { a(); } catch (e) { // ignore\n}",                                                 // L2-L3: hollow line comment -> hit at L2
    "try { a(); } catch { /* gw-lint-allow-empty-catch: */ }",                               // L4: empty directive -> hit
    "try { a(); } catch { /* gw-lint-allow-empty-catch: 清理临时目录失败不掩盖主错 */ }",    // L5: explicit exemption -> ok
    "try { a(); } catch { /* 清理过期缓存失败不影响主流程 */ }",                              // L6: cleanup comment -> hit under strict, ok under allowCleanupComment
    "Promise.resolve().catch(() => { /* TODO */ });",                                        // L7: promise hollow -> hit
    "Promise.resolve().catch(() => { /* gw-lint-allow-empty-catch: 尽力删临时文件 */ });",   // L8: promise explicit -> ok
    "Promise.resolve().catch(() => { /* 关闭连接失败不影响释放 */ });",                       // L9: promise cleanup
  ].join("\n");

  const parsedModules = new Map([["gateway/gw/sample.mjs", parseMod(code)]]);

  // Strict comment-ignoring mode: only explicit directive is exempt
  {
    const errors = [];
    const res = checkEmptyCatches({
      files: ["gateway/gw/sample.mjs"],
      parsedModules,
      baselineMap: {},
      errors,
      ignoreComments: true,
    });
    assert.deepEqual(res.hits.map((h) => h.line), [1, 2, 4, 6]);
    assert.equal(errors.length, 1);
  }

  // Comment-ignoring with cleanup-comment whitelist: L6 passes without forcing log()
  {
    const errors = [];
    const res = checkEmptyCatches({
      files: ["gateway/gw/sample.mjs"],
      parsedModules,
      baselineMap: {},
      errors,
      ignoreComments: true,
      allowCleanupComment: true,
    });
    assert.deepEqual(res.hits.map((h) => h.line), [1, 2, 4]);
    assert.equal(errors.length, 1);
  }

  // Promise .catch() ignoreComments mode
  {
    const errors = [];
    const res = checkEmptyPromiseCatches({
      files: ["gateway/gw/sample.mjs"],
      parsedModules,
      baselineMap: {},
      errors,
      ignoreComments: true,
      allowCleanupComment: true,
    });
    assert.deepEqual(res.hits.map((h) => h.line), [7]);
    assert.equal(errors.length, 1);
  }
});

test("5d. checkCommentOnlyEmptyCatches blocks hollow/unapproved comment-only catches while allowing best-effort cleanup", () => {
  const code = [
    "try { a(); } catch {}",                                                           // L1: bare empty (Rule 3)
    "try { a(); } catch { /* 忽略 */ }",                                               // L2: hollow -> error
    "try { a(); } catch (e) { // TODO\n}",                                             // L3-L4: hollow -> error at L3
    "try { a(); } catch { /* */ }",                                                    // L5: empty comment -> error
    "try { a(); } catch { /* gw-lint-allow-empty-catch: ignore */ }",                  // L6: hollow directive -> error
    "try { a(); } catch { /* gw-lint-allow-empty-catch: 尽力关闭只读 fd */ }",          // L7: valid directive -> ok
    "try { a(); } catch { /* 清理临时文件失败不影响返回 */ }",                          // L8: concrete cleanup -> ok in default, error in strictDirective
    "Promise.resolve().catch(() => { /* 可忽略 */ });",                                // L9: promise hollow -> error
    "Promise.resolve().catch(() => { /* 尽力清理过期缓存 */ });",                       // L10: promise concrete cleanup -> ok in default
    "try { a(); } catch { /* 忽略 */ /* ignore */ }",                                  // L11: multi-comment hollow -> error
    "try { a(); } catch (e) { cleanup(e); }",                                          // L12: real statement -> ok
  ].join("\n");

  const parsedModules = new Map([["gateway/gw/audit.mjs", parseMod(code)]]);

  // Default mode: rejects L2, L3, L5, L6, L9, L11; allows L7, L8, L10 without forcing log()
  {
    const errors = [];
    const res = checkCommentOnlyEmptyCatches({
      files: ["gateway/gw/audit.mjs"],
      parsedModules,
      errors,
    });
    assert.equal(res.totalCommentOnly, 9);
    assert.equal(res.violationCount, 6);
    assert.deepEqual(res.hits.map((h) => h.line), [2, 3, 5, 6, 9, 11]);
    assert.equal(errors.length, 1);
    assert.match(errors[0], /gw-lint-allow-empty-catch/);
  }

  // Strict directive mode with custom cleanup whitelist
  {
    const errors = [];
    const res = checkCommentOnlyEmptyCatches({
      files: ["gateway/gw/audit.mjs"],
      parsedModules,
      errors,
      strictDirective: true,
      allowComment: (txt) => /清理/.test(txt),
    });
    assert.deepEqual(res.hits.map((h) => h.line), [2, 3, 5, 6, 9, 11]);
    assert.equal(errors.length, 1);
  }

  // Strict directive mode without custom whitelist: L8 and L10 also flagged
  {
    const errors = [];
    const res = checkCommentOnlyEmptyCatches({
      files: ["gateway/gw/audit.mjs"],
      parsedModules,
      errors,
      strictDirective: true,
    });
    assert.deepEqual(res.hits.map((h) => h.line), [2, 3, 5, 6, 8, 9, 10, 11]);
  }
});
