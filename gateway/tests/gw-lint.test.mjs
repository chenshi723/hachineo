// gw-lint.test.mjs —— Gateway 双图依赖、边界、体积与测试卫生门禁（scripts/gw-lint.mjs）回归测试
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import vm from "node:vm";
import { execFileSync, spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";
import { runGwLint, scanJsModule } from "../../scripts/gw-lint.mjs";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
const GW_LINT = path.join(ROOT, "scripts", "gw-lint.mjs");

function tmpBase() {
  const candidates = [process.env.CCAPP_TMP, process.env.TMPDIR, os.tmpdir(), path.join(os.homedir(), ".cache")].filter(Boolean);
  for (const dir of candidates) {
    try {
      fs.mkdirSync(dir, { recursive: true });
      fs.accessSync(dir, fs.constants.W_OK);
      return fs.realpathSync(dir);
    } catch {}
  }
  throw new Error("no writable temporary directory available");
}

function withFixture(files, baseline, fn) {
  const dir = fs.mkdtempSync(path.join(tmpBase(), "gw-lint-fix-"));
  try {
    fs.mkdirSync(path.join(dir, "gateway", "gw"), { recursive: true });
    fs.mkdirSync(path.join(dir, "gateway", "guard"), { recursive: true });
    fs.mkdirSync(path.join(dir, "gateway", "tests"), { recursive: true });
    fs.mkdirSync(path.join(dir, "scripts"), { recursive: true });
    for (const [relPath, content] of Object.entries(files)) {
      const abs = path.join(dir, relPath);
      fs.mkdirSync(path.dirname(abs), { recursive: true });
      fs.writeFileSync(abs, content, "utf8");
    }
    const baseObj = baseline ?? {
      schemaVersion: 1,
      staticSccs: [],
      staticCycleEdges: [],
      dynamicSccs: [],
      dynamicCycleEdges: [],
      nonLiteralDynamicImports: [],
      largeFiles: {},
      legacyWaveTests: [],
    };
    const baselinePath = path.join(dir, "scripts", "gw-lint-baseline.json");
    fs.writeFileSync(baselinePath, JSON.stringify(baseObj, null, 2) + "\n", "utf8");
    return fn(dir, baselinePath, baseObj);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
}

function runCliJson(args = [], { withVmFlag = true } = {}) {
  const nodeArgs = withVmFlag ? ["--experimental-vm-modules", GW_LINT, "--json", ...args] : [GW_LINT, "--json", ...args];
  const r = spawnSync(process.execPath, nodeArgs, {
    cwd: ROOT,
    encoding: "utf8",
    maxBuffer: 16 << 20,
  });
  let parsed = null;
  try {
    parsed = JSON.parse(r.stdout);
  } catch {}
  return { status: r.status, stdout: r.stdout, stderr: r.stderr, json: parsed };
}

function runApiInVm(rootDir, baseline) {
  if (typeof vm.SourceTextModule === "function") {
    return runGwLint({ rootDir, baseline });
  }
  const gwLintUrl = pathToFileURL(GW_LINT).href;
  const script = `
    import { runGwLint } from ${JSON.stringify(gwLintUrl)};
    const res = runGwLint({ rootDir: ${JSON.stringify(rootDir)}, baseline: ${JSON.stringify(baseline)} });
    process.stdout.write(JSON.stringify(res));
  `;
  const out = execFileSync(process.execPath, ["--experimental-vm-modules", "--input-type=module", "-e", script], {
    cwd: ROOT,
    encoding: "utf8",
    maxBuffer: 16 << 20,
  });
  return JSON.parse(out);
}

test("1. real repo passes exit 0 and confirms zero cycles in both static and dynamic graphs after R-64", () => {
  // Default human-readable CLI run (execFileSync must exit 0)
  const humanOut = execFileSync(process.execPath, ["--experimental-vm-modules", GW_LINT], {
    cwd: ROOT,
    encoding: "utf8",
    maxBuffer: 16 << 20,
  });
  assert.match(humanOut, /gw-lint 通过/);

  // Structured JSON CLI verification of exact graph metrics
  const r = runCliJson();
  assert.equal(r.status, 0, `stderr=${r.stderr}\nstdout=${r.stdout}`);
  assert.equal(r.json.ok, true);
  assert.deepEqual(r.json.errors, []);
  assert.deepEqual(r.json.warnings, []);

  const s = r.json.stats;
  assert.equal(s.classicScripts, 1);
  assert.ok(s.esmModules >= 120, `expected >= 120 ESM modules, got ${s.esmModules}`);
  assert.equal(s.layeredModules, s.esmModules, `expected 100% layer coverage, got ${s.layeredModules}/${s.esmModules}`);
  assert.equal(s.externalSpecifierErrors, 0, `expected 0 external specifier errors, got ${s.externalSpecifierErrors}`);
  assert.equal(s.engineIsolationViolations, 0, `expected 0 engine isolation violations, got ${s.engineIsolationViolations}`);
  assert.ok(typeof s.emptyCatchCount === "number" && s.emptyCatchCount >= 0);
  assert.ok(typeof s.topLevelSideEffectCount === "number" && s.topLevelSideEffectCount >= 0);
  assert.ok(s.staticEdges >= 500, `expected ~542 static edges, got ${s.staticEdges}`);
  assert.deepEqual(
    s.staticSccs,
    [],
    `expected zero staticSccs after R-64, got: ${JSON.stringify(s.staticSccs)}`
  );
  assert.deepEqual(
    s.staticCycleEdges,
    [],
    `expected zero staticCycleEdges after R-64, got: ${JSON.stringify(s.staticCycleEdges)}`
  );
  assert.deepEqual(
    s.dynamicSccs,
    [],
    `expected zero dynamicSccs after R-64, got: ${JSON.stringify(s.dynamicSccs)}`
  );
  assert.deepEqual(
    s.dynamicCycleEdges,
    [],
    `expected zero dynamicCycleEdges after R-64, got: ${JSON.stringify(s.dynamicCycleEdges)}`
  );
  const allSccMembers = new Set([...s.staticSccs.flat(), ...s.dynamicSccs.flat()]);
  for (const mod of [
    "gateway/gw/components.mjs",
    "gateway/gw/extensions.mjs",
    "gateway/gw/modules.mjs",
    "gateway/gw/module-catalog.mjs",
    "gateway/gw/ext-cli.mjs",
    "gateway/gw/skill-meta.mjs",
    "gateway/gw/gh-auth.mjs",
    "gateway/gw/acp.mjs",
    "gateway/gw/acp-idle.mjs",
    "gateway/gw/acp-pool.mjs",
    "gateway/gw/acp-subagents.mjs",
    "gateway/gw/agy-usage.mjs",
    "gateway/gw/appfiles.mjs",
    "gateway/gw/autotitle.mjs",
    "gateway/gw/bookmarks.mjs",
    "gateway/gw/bus.mjs",
    "gateway/gw/caps.mjs",
    "gateway/gw/ccverified.mjs",
    "gateway/gw/claude.mjs",
    "gateway/gw/commands.mjs",
    "gateway/gw/device-ops.mjs",
    "gateway/gw/devside.mjs",
    "gateway/gw/files.mjs",
    "gateway/gw/http.mjs",
    "gateway/gw/imgfix.mjs",
    "gateway/gw/inlineimg.mjs",
    "gateway/gw/inlinemedia.mjs",
    "gateway/gw/leftover.mjs",
    "gateway/gw/login.mjs",
    "gateway/gw/model-codec.mjs",
    "gateway/gw/modelcmd.mjs",
    "gateway/gw/models.mjs",
    "gateway/gw/notices.mjs",
    "gateway/gw/projects.mjs",
    "gateway/gw/providers.mjs",
    "gateway/gw/queue.mjs",
    "gateway/gw/run.mjs",
    "gateway/gw/run-intent.mjs",
    "gateway/gw/run-permissions.mjs",
    "gateway/gw/run-prepare.mjs",
    "gateway/gw/run-settle.mjs",
    "gateway/gw/session-meta.mjs",
    "gateway/gw/session-pins.mjs",
    "gateway/gw/sessionops.mjs",
    "gateway/gw/sessions.mjs",
    "gateway/gw/sessmodel.mjs",
    "gateway/gw/tasks.mjs",
    "gateway/gw/terminal.mjs",
    "gateway/gw/usage.mjs",
    "gateway/gw/usage-ledger.mjs",
  ]) {
    assert.equal(allSccMembers.has(mod), false, `${mod} 不应再出现在任何环中`);
  }
  const staticMembers = new Set(s.staticSccs.flat());
  for (const mod of [
    "gateway/gw/bookmarks.mjs",
    "gateway/gw/login.mjs",
    "gateway/gw/modelcmd.mjs",
    "gateway/gw/projects.mjs",
    "gateway/gw/queue.mjs",
    "gateway/gw/sessionops.mjs",
    "gateway/gw/sessions.mjs",
    "gateway/gw/sessmodel.mjs",
  ]) {
    assert.equal(staticMembers.has(mod), false, `${mod} 不应再出现在静态环中`);
  }
  const addedInDynamic = s.dynamicSccs.flat().filter((m) => !staticMembers.has(m)).sort();
  assert.deepEqual(addedInDynamic, []);
});

test("2. running WITHOUT --experimental-vm-modules exits non-zero with clear error (never silently passes)", () => {
  // CLI subprocess without flag
  const r = spawnSync(process.execPath, [GW_LINT], { cwd: ROOT, encoding: "utf8" });
  assert.notEqual(r.status, 0);
  assert.match(r.stderr, /--experimental-vm-modules/);
  assert.match(r.stderr, /SourceTextModule/);

  // In-process API check when running under normal node (without --experimental-vm-modules)
  if (typeof vm.SourceTextModule !== "function") {
    assert.throws(
      () => runGwLint({ rootDir: ROOT }),
      /--experimental-vm-modules/
    );
  }
});

test("3. commented-out fake import (like agy-creds.mjs) is ignored", () => {
  withFixture(
    {
      "gateway/gw/a.mjs": [
        '// 旧的 `import { hasAgySessionFiles } from "./b.mjs"` 不用改。',
        '/* import { fake } from "./b.mjs"; export { x } from "./b.mjs"; import("./b.mjs"); */',
        "export const a = 1;",
      ].join("\n"),
      "gateway/gw/b.mjs": 'import { a } from "./a.mjs";\nexport const b = a + 1;\n',
    },
    undefined,
    (dir, baselinePath, baseObj) => {
      const cli = runCliJson(["--root", dir, "--baseline", baselinePath]);
      assert.equal(cli.status, 0, JSON.stringify(cli.json));
      assert.equal(cli.json.stats.staticEdges, 1);
      assert.equal(cli.json.stats.dynamicEdges, 0);
      assert.deepEqual(cli.json.stats.staticSccs, []);

      // Also verify programmatic runGwLint API
      const api = runApiInVm(dir, baseObj);
      assert.equal(api.ok, true);
      assert.equal(api.stats.staticEdges, 1);
    }
  );
});

test("4. export { x } from './b.mjs' re-export IS counted in static graph", () => {
  withFixture(
    {
      "gateway/gw/a.mjs": 'export { b } from "./b.mjs";\n',
      "gateway/gw/b.mjs": 'import { c } from "./c.mjs";\nexport const b = c;\n',
      "gateway/gw/c.mjs": 'export * from "./a.mjs";\nexport const c = 1;\n',
    },
    undefined,
    (dir, baselinePath) => {
      const r = runCliJson(["--root", dir, "--baseline", baselinePath]);
      assert.notEqual(r.status, 0);
      assert.equal(r.json.stats.staticEdges, 3);
      assert.deepEqual(r.json.stats.staticSccs, [
        ["gateway/gw/a.mjs", "gateway/gw/b.mjs", "gateway/gw/c.mjs"],
      ]);
      assert.ok(
        r.json.errors.some((e) => e.includes("gateway/gw/a.mjs:1 -> gateway/gw/b.mjs -> shortest cycle:")),
        `expected re-export edge diagnostic, got: ${JSON.stringify(r.json.errors)}`
      );
    }
  );
});

test("5. literal dynamic import and template-interpolation dynamic import ARE counted; string/template text ignored", () => {
  withFixture(
    {
      "gateway/gw/a.mjs": [
        'const fake1 = "import(\'./c.mjs\')";',
        "const fake2 = `static text import('./c.mjs') and ${1 + 2} more import('./c.mjs')`;",
        'const fake3 = /import\\(\\"\\.\\/c\\.mjs\\"\\)/;',
        'const fake4 = { import(x) { return x; } };',
        'fake4.import("./c.mjs");',
        'export async function loadB() { return import("./b.mjs"); }',
        'export async function loadC() { return `val=${await import(`./c.mjs`)}`; }',
      ].join("\n"),
      "gateway/gw/b.mjs": 'import { loadB } from "./a.mjs";\nexport const b = loadB;\n',
      "gateway/gw/c.mjs": 'import { loadC } from "./a.mjs";\nexport const c = loadC;\n',
    },
    undefined,
    (dir, baselinePath) => {
      const r = runCliJson(["--root", dir, "--baseline", baselinePath]);
      assert.notEqual(r.status, 0);
      // Static graph has only b->a and c->a (no static cycles)
      assert.equal(r.json.stats.staticEdges, 2);
      assert.deepEqual(r.json.stats.staticSccs, []);
      // Dynamic graph counts both literal import("./b.mjs") and template-interp import(`./c.mjs`), ignoring fakes
      assert.equal(r.json.stats.dynamicEdges, 2);
      assert.deepEqual(r.json.stats.dynamicSccs, [
        ["gateway/gw/a.mjs", "gateway/gw/b.mjs", "gateway/gw/c.mjs"],
      ]);
      assert.ok(
        r.json.errors.some((e) => e.includes("gateway/gw/a.mjs:6 -> gateway/gw/b.mjs -> shortest cycle: gateway/gw/a.mjs -> gateway/gw/b.mjs -> gateway/gw/a.mjs")),
        `expected a->b dynamic cycle on line 6, got: ${JSON.stringify(r.json.errors)}`
      );
      assert.ok(
        r.json.errors.some((e) => e.includes("gateway/gw/a.mjs:7 -> gateway/gw/c.mjs -> shortest cycle: gateway/gw/a.mjs -> gateway/gw/c.mjs -> gateway/gw/a.mjs")),
        `expected a->c template-interp dynamic cycle on line 7, got: ${JSON.stringify(r.json.errors)}`
      );
    }
  );

  // Verify lexer directly handles nested templates, regex char classes, and non-literal templates
  const lex = scanJsModule([
    'const r = /[/]import("./no1.mjs")/g;',
    'const s = `outer ${`inner ${import("./yes1.mjs")}`} import("./no2.mjs")`;',
    'const d = import("./yes2.mjs", { with: { type: "json" } });',
    'const nl = import(`./dyn-${x}.mjs`);',
  ].join("\n"));
  assert.deepEqual(lex.dynamicImports, [
    { kind: "literal", specifier: "./yes1.mjs", line: 2 },
    { kind: "literal", specifier: "./yes2.mjs", line: 3 },
    { kind: "non-literal", expr: "`./dyn-${ x }.mjs`", line: 4 },
  ]);
});

test("6. unlisted non-literal import(x) fails, while listed { file, reason } passes", () => {
  withFixture(
    {
      "gateway/gw/loader.mjs": "export async function load(x) { return import(x); }\n",
    },
    undefined,
    (dir, baselinePath, baseObj) => {
      const failRes = runCliJson(["--root", dir, "--baseline", baselinePath]);
      assert.notEqual(failRes.status, 0);
      assert.ok(
        failRes.json.errors.some((e) => e.includes("gateway/gw/loader.mjs:1") && e.includes("unlisted non-literal dynamic import")),
        `expected unlisted non-literal error, got: ${JSON.stringify(failRes.json.errors)}`
      );

      // Listing it in baseline.nonLiteralDynamicImports with { file, reason } passes
      const allowedBase = {
        ...baseObj,
        nonLiteralDynamicImports: [{ file: "gateway/gw/loader.mjs", reason: "Controlled plugin loader" }],
      };
      const passRes = runApiInVm(dir, allowedBase);
      assert.equal(passRes.ok, true, JSON.stringify(passRes.errors));
    }
  );
});

test("7. new 2-node and 3-node cycles fail and print BFS shortest cycle path", () => {
  // 2-node cycle
  withFixture(
    {
      "gateway/gw/a.mjs": 'import { b } from "./b.mjs";\nexport const a = b;\n',
      "gateway/gw/b.mjs": 'import { a } from "./a.mjs";\nexport const b = a;\n',
    },
    undefined,
    (dir, baselinePath) => {
      const r = runCliJson(["--root", dir, "--baseline", baselinePath]);
      assert.notEqual(r.status, 0);
      assert.ok(
        r.json.errors.some((e) => e.includes("gateway/gw/a.mjs:1 -> gateway/gw/b.mjs -> shortest cycle: gateway/gw/a.mjs -> gateway/gw/b.mjs -> gateway/gw/a.mjs")),
        `missing 2-node shortest cycle diagnostic: ${JSON.stringify(r.json.errors)}`
      );
    }
  );

  // 3-node cycle (with an extra longer detour to prove BFS picks the shortest cycle)
  withFixture(
    {
      "gateway/gw/a.mjs": 'import { b } from "./b.mjs";\nexport const a = b;\n',
      "gateway/gw/b.mjs": 'import { c } from "./c.mjs";\nimport { d } from "./d.mjs";\nexport const b = c + d;\n',
      "gateway/gw/c.mjs": 'import { a } from "./a.mjs";\nexport const c = a;\n',
      "gateway/gw/d.mjs": 'import { e } from "./e.mjs";\nexport const d = e;\n',
      "gateway/gw/e.mjs": 'import { a } from "./a.mjs";\nexport const e = a;\n',
    },
    undefined,
    (dir, baselinePath) => {
      const r = runCliJson(["--root", dir, "--baseline", baselinePath]);
      assert.notEqual(r.status, 0);
      assert.ok(
        r.json.errors.some((e) =>
          e.includes("gateway/gw/a.mjs:1 -> gateway/gw/b.mjs -> shortest cycle: gateway/gw/a.mjs -> gateway/gw/b.mjs -> gateway/gw/c.mjs -> gateway/gw/a.mjs")
        ),
        `expected 3-node shortest cycle a->b->c->a, got: ${JSON.stringify(r.json.errors)}`
      );
    }
  );

  // Merging two disjoint baseline SCCs fails; shrinking an existing SCC passes
  withFixture(
    {
      "gateway/gw/a.mjs": 'import "./b.mjs";\n',
      "gateway/gw/b.mjs": 'import "./a.mjs";\nimport "./c.mjs";\n',
      "gateway/gw/c.mjs": 'import "./d.mjs";\n',
      "gateway/gw/d.mjs": 'import "./c.mjs";\nimport "./a.mjs";\n',
    },
    {
      staticSccs: [
        ["gateway/gw/a.mjs", "gateway/gw/b.mjs"],
        ["gateway/gw/c.mjs", "gateway/gw/d.mjs"],
      ],
      staticCycleEdges: [
        "gateway/gw/a.mjs -> gateway/gw/b.mjs",
        "gateway/gw/b.mjs -> gateway/gw/a.mjs",
        "gateway/gw/c.mjs -> gateway/gw/d.mjs",
        "gateway/gw/d.mjs -> gateway/gw/c.mjs",
      ],
      dynamicSccs: [
        ["gateway/gw/a.mjs", "gateway/gw/b.mjs"],
        ["gateway/gw/c.mjs", "gateway/gw/d.mjs"],
      ],
      dynamicCycleEdges: [
        "gateway/gw/a.mjs -> gateway/gw/b.mjs",
        "gateway/gw/b.mjs -> gateway/gw/a.mjs",
        "gateway/gw/c.mjs -> gateway/gw/d.mjs",
        "gateway/gw/d.mjs -> gateway/gw/c.mjs",
      ],
      nonLiteralDynamicImports: [],
      largeFiles: {},
      legacyWaveTests: [],
    },
    (dir, baselinePath) => {
      const r = runCliJson(["--root", dir, "--baseline", baselinePath]);
      assert.notEqual(r.status, 0);
      assert.ok(
        r.json.errors.some((e) => e.includes("SCC merge violation")),
        `expected SCC merge violation, got: ${JSON.stringify(r.json.errors)}`
      );
    }
  );
});

test("8. prod file importing gateway/tests/ fails (both static and dynamic)", () => {
  withFixture(
    {
      "gateway/tests/helper.mjs": "export const h = 1;\n",
      "gateway/gw/a.mjs": 'import { h } from "../tests/helper.mjs";\nexport const a = h;\n',
      "gateway/gw/b.mjs": 'export async function load() { return import("../tests/helper.mjs"); }\n',
    },
    undefined,
    (dir, baselinePath) => {
      const r = runCliJson(["--root", dir, "--baseline", baselinePath]);
      assert.notEqual(r.status, 0);
      assert.ok(
        r.json.errors.some((e) => e.includes("gateway/gw/a.mjs:1") && e.includes("gateway/tests/")),
        `missing static prod->tests error: ${JSON.stringify(r.json.errors)}`
      );
      assert.ok(
        r.json.errors.some((e) => e.includes("gateway/gw/b.mjs:1") && e.includes("gateway/tests/")),
        `missing dynamic prod->tests error: ${JSON.stringify(r.json.errors)}`
      );
    }
  );
});

test("9. file size guard: new >1000-line fails, growing baseline large file fails, new >600-line warns only", () => {
  const mkLines = (n) => Array.from({ length: n }, (_, i) => `export const v${i} = ${i};`).join("\n") + "\n";

  // New >1000-line prod file fails; existing baseline file growing by 1 line fails
  withFixture(
    {
      "gateway/gw/huge-new.mjs": mkLines(1001),
      "gateway/gw/legacy-big.mjs": mkLines(751),
      "gateway/gw/medium-new.mjs": mkLines(650),
    },
    {
      staticSccs: [],
      staticCycleEdges: [],
      dynamicSccs: [],
      dynamicCycleEdges: [],
      nonLiteralDynamicImports: [],
      largeFiles: { "gateway/gw/legacy-big.mjs": 750 },
      legacyWaveTests: [],
    },
    (dir, baselinePath) => {
      const r = runCliJson(["--root", dir, "--baseline", baselinePath]);
      assert.notEqual(r.status, 0);
      assert.ok(
        r.json.errors.some((e) => e.includes("gateway/gw/huge-new.mjs") && e.includes("1001")),
        `expected >1000-line hard fail: ${JSON.stringify(r.json.errors)}`
      );
      assert.ok(
        r.json.errors.some((e) => e.includes("gateway/gw/legacy-big.mjs") && e.includes("751") && e.includes("750")),
        `expected baseline ceiling growth fail: ${JSON.stringify(r.json.errors)}`
      );
      assert.ok(
        r.json.warnings.some((w) => w.includes("gateway/gw/medium-new.mjs") && w.includes("650")),
        `expected >600-line soft warning: ${JSON.stringify(r.json.warnings)}`
      );
    }
  );

  // New >600-line (<=1000) prod file alone passes with soft warning; shrinking baseline file passes
  withFixture(
    {
      "gateway/gw/legacy-big.mjs": mkLines(700),
      "gateway/gw/medium-new.mjs": mkLines(650),
    },
    {
      staticSccs: [],
      staticCycleEdges: [],
      dynamicSccs: [],
      dynamicCycleEdges: [],
      nonLiteralDynamicImports: [],
      largeFiles: { "gateway/gw/legacy-big.mjs": 750 },
      legacyWaveTests: [],
    },
    (dir, baselinePath) => {
      const r = runCliJson(["--root", dir, "--baseline", baselinePath]);
      assert.equal(r.status, 0, JSON.stringify(r.json));
      assert.equal(r.json.warnings.length, 1);
      assert.match(r.json.warnings[0], /gateway\/gw\/medium-new\.mjs/);
    }
  );
});

test("10. test naming guard: new fix-foo.test.mjs fails while <domain>-<aspect>.test.mjs passes", () => {
  withFixture(
    {
      "gateway/gw/a.mjs": "export const a = 1;\n",
      "gateway/tests/session-replay.test.mjs": 'import { test } from "node:test";\ntest("ok", () => {});\n',
      "gateway/tests/wave1-legacy.test.mjs": 'import { test } from "node:test";\ntest("ok", () => {});\n',
      "gateway/tests/fix-foo.test.mjs": 'import { test } from "node:test";\ntest("bad", () => {});\n',
    },
    {
      staticSccs: [],
      staticCycleEdges: [],
      dynamicSccs: [],
      dynamicCycleEdges: [],
      nonLiteralDynamicImports: [],
      largeFiles: {},
      legacyWaveTests: ["wave1-legacy.test.mjs"],
    },
    (dir, baselinePath) => {
      const r = runCliJson(["--root", dir, "--baseline", baselinePath]);
      assert.notEqual(r.status, 0);
      assert.equal(r.json.errors.length, 1, JSON.stringify(r.json.errors));
      assert.match(r.json.errors[0], /gateway\/tests\/fix-foo\.test\.mjs/);
      assert.match(r.json.errors[0], /<domain>-<aspect>\.test\.mjs/);
    }
  );

  // Removing fix-foo.test.mjs leaves only semantic name + allowlisted legacy test -> passes
  withFixture(
    {
      "gateway/gw/a.mjs": "export const a = 1;\n",
      "gateway/tests/session-replay.test.mjs": 'import { test } from "node:test";\ntest("ok", () => {});\n',
      "gateway/tests/wave1-legacy.test.mjs": 'import { test } from "node:test";\ntest("ok", () => {});\n',
    },
    {
      staticSccs: [],
      staticCycleEdges: [],
      dynamicSccs: [],
      dynamicCycleEdges: [],
      nonLiteralDynamicImports: [],
      largeFiles: {},
      legacyWaveTests: ["wave1-legacy.test.mjs"],
    },
    (dir, baselinePath) => {
      const r = runCliJson(["--root", dir, "--baseline", baselinePath]);
      assert.equal(r.status, 0, JSON.stringify(r.json));
    }
  );
});

test("11. classic script gateway/gw/ui-blocks.js fails if ESM import/export or dynamic import() is added", () => {
  withFixture(
    {
      "gateway/gw/ui-blocks.js": '"use strict";\nexport const bad = 1;\n',
    },
    undefined,
    (dir, baselinePath) => {
      const r = runCliJson(["--root", dir, "--baseline", baselinePath]);
      assert.notEqual(r.status, 0);
      assert.ok(
        r.json.errors.some((e) => e.includes("gateway/gw/ui-blocks.js") && e.includes("classic script")),
        `expected ui-blocks.js ESM error: ${JSON.stringify(r.json.errors)}`
      );
    }
  );
});

test("12. external specifier guard blocks bare packages, node:test, createRequire, path escapes & missing targets", () => {
  withFixture(
    {
      "scripts/tool.mjs": "export const t = 1;\n",
      "gateway/gw/ok.mjs": 'import fs from "node:fs";\nexport const ok = fs;\n',
      "gateway/gw/bad-pkg.mjs": 'import _ from "lodash";\nimport { test } from "node:test";\nexport const x = [_, test];\n',
      "gateway/gw/bad-cr.mjs": 'import { createRequire } from "node:module";\nimport * as m from "node:module";\nexport const cr = [createRequire, m.createRequire, m["createRequire"]];\n',
      "gateway/gw/bad-rel.mjs": 'import { t } from "../../scripts/tool.mjs";\nimport "./ghost.mjs";\nexport const r = t;\n',
    },
    undefined,
    (dir, baselinePath) => {
      const r = runCliJson(["--root", dir, "--baseline", baselinePath]);
      assert.notEqual(r.status, 0);
      assert.ok(r.json.stats.externalSpecifierErrors >= 7, JSON.stringify(r.json.errors));
      assert.ok(r.json.errors.some((e) => e.includes("bad-pkg.mjs") && e.includes('"lodash"')));
      assert.ok(r.json.errors.some((e) => e.includes("bad-pkg.mjs") && e.includes('"node:test"')));
      assert.ok(r.json.errors.some((e) => e.includes("bad-cr.mjs") && e.includes("createRequire")));
      assert.ok(r.json.errors.some((e) => e.includes("bad-rel.mjs") && e.includes("escapes gateway/")));
      assert.ok(r.json.errors.some((e) => e.includes("bad-rel.mjs") && e.includes("does not exist")));
    }
  );
});

test("13. layer hierarchy guard enforces L0 zero-out, monotonic rank, no-incoming workers/entrypoints & full coverage", () => {
  const validLayers = {
    schemaVersion: 1,
    layers: {
      L0: ["gateway/gw/l0.mjs"],
      L1: ["gateway/gw/l1.mjs"],
      L2: ["gateway/gw/l2.mjs"],
      L3: [],
      workers: ["gateway/gw/w.mjs"],
      entrypoints: ["gateway/server.mjs"],
    },
  };

  // Valid layered DAG passes
  withFixture(
    {
      "scripts/gw-layers.json": JSON.stringify(validLayers, null, 2) + "\n",
      "gateway/gw/l0.mjs": "export const l0 = 1;\n",
      "gateway/gw/l1.mjs": 'import { l0 } from "./l0.mjs";\nexport const l1 = l0;\n',
      "gateway/gw/l2.mjs": 'import { l1 } from "./l1.mjs";\nexport const l2 = l1;\n',
      "gateway/gw/w.mjs": 'import { l1 } from "./l1.mjs";\nexport const w = l1;\n',
      "gateway/server.mjs": 'import { l2 } from "./gw/l2.mjs";\nexport const s = l2;\n',
    },
    undefined,
    (dir, baselinePath) => {
      const r = runCliJson(["--root", dir, "--baseline", baselinePath]);
      assert.equal(r.status, 0, JSON.stringify(r.json));
      assert.equal(r.json.stats.layeredModules, 5);
    }
  );

  // Layer violations: L0->L1, L1->L2, L2->worker, unregistered module
  withFixture(
    {
      "scripts/gw-layers.json": JSON.stringify(validLayers, null, 2) + "\n",
      "gateway/gw/l0.mjs": 'import { l1 } from "./l1.mjs";\nexport const l0 = l1;\n',
      "gateway/gw/l1.mjs": 'import { l2 } from "./l2.mjs";\nexport const l1 = l2;\n',
      "gateway/gw/l2.mjs": 'import { w } from "./w.mjs";\nexport const l2 = w;\n',
      "gateway/gw/w.mjs": "export const w = 1;\n",
      "gateway/server.mjs": "export const s = 1;\n",
      "gateway/gw/extra.mjs": 'import { l2 } from "./l2.mjs";\nexport const e = l2;\n',
    },
    undefined,
    (dir, baselinePath) => {
      const r = runCliJson(["--root", dir, "--baseline", baselinePath]);
      assert.notEqual(r.status, 0);
      assert.ok(r.json.errors.some((e) => e.includes("L0 module must have 0 outgoing")));
      assert.ok(r.json.errors.some((e) => e.includes("layer violation (L1 -> L2")));
      assert.ok(r.json.errors.some((e) => e.includes("workers module must not have incoming")));
      assert.ok(r.json.errors.some((e) => e.includes("gateway/gw/extra.mjs") && e.includes(">= L2")));
    }
  );
});

test("14. empty catch guard blocks new uncommented empty catch, allows commented catch and silent debt reduction", () => {
  withFixture(
    {
      "gateway/gw/a.mjs": [
        "export function f() {",
        "  try { return 1; } catch {}",
        "  try { return 2; } catch (e) { ; }",
        "  try { return 3; } catch { /* intentional */ }",
        "  return { catch(e) {} };",
        "}",
      ].join("\n"),
    },
    undefined,
    (dir, baselinePath, baseObj) => {
      const failRes = runCliJson(["--root", dir, "--baseline", baselinePath]);
      assert.notEqual(failRes.status, 0);
      assert.equal(failRes.json.stats.emptyCatchCount, 2);
      assert.ok(failRes.json.errors.some((e) => e.includes("gateway/gw/a.mjs") && e.includes("empty catch")));

      // Higher baseline ceiling (debt shrunk) passes with 0 errors and 0 warnings
      const shrunkRes = runApiInVm(dir, {
        ...baseObj,
        emptyCatchBaseline: { "gateway/gw/a.mjs": 4 },
      });
      assert.equal(shrunkRes.ok, true, JSON.stringify(shrunkRes.errors));
      assert.deepEqual(shrunkRes.warnings, []);
    }
  );
});

test("15. top-level side-effect guard catches real module-load effects, ignores safe scopes & zip-worker.mjs", () => {
  withFixture(
    {
      "gateway/gw/bad.mjs": [
        'import fs from "node:fs";',
        "globalThis.setTimeout(() => {}, 10);",
        "(() => { fs.chmodSync('/tmp/x', 0o600); })();",
        "class C { static { setInterval(() => {}, 10); } inst = setTimeout(() => {}, 10); }",
        'process.on("SIGTERM", () => {});',
        "export const safe = (x = setTimeout(() => {}, 10)) => x;",
      ].join("\n"),
      "gateway/gw/zip-worker.mjs": "setInterval(() => {}, 1000);\n",
    },
    undefined,
    (dir, baselinePath, baseObj) => {
      const failRes = runCliJson(["--root", dir, "--baseline", baselinePath]);
      assert.notEqual(failRes.status, 0);
      // bad.mjs has 2 timers + 1 fs_write + 1 signal = 4 (inst & default param safe; zip-worker.mjs excluded)
      assert.equal(failRes.json.stats.topLevelSideEffectCount, 4, JSON.stringify(failRes.json));
      assert.ok(failRes.json.errors.some((e) => e.includes("gateway/gw/bad.mjs") && e.includes("top-level timer")));
      assert.ok(failRes.json.errors.some((e) => e.includes("gateway/gw/bad.mjs") && e.includes("top-level fs_write")));
      assert.ok(failRes.json.errors.some((e) => e.includes("gateway/gw/bad.mjs") && e.includes("top-level signal")));

      const passRes = runApiInVm(dir, {
        ...baseObj,
        topLevelSideEffects: { "gateway/gw/bad.mjs": { timer: 3, fs_write: 1, signal: 1, note: "fixture" } },
      });
      assert.equal(passRes.ok, true, JSON.stringify(passRes.errors));
      assert.deepEqual(passRes.warnings, []);
    }
  );
});

test("16. --dump-baseline outputs tightened JSON on stdout and side-effect audit lines on stderr", () => {
  const mkLines = (n) => Array.from({ length: n }, (_, i) => `export const v${i} = ${i};`).join("\n") + "\n";
  withFixture(
    {
      "gateway/gw/big.mjs": mkLines(620),
      "gateway/gw/shrunk.mjs": mkLines(120),
      "gateway/gw/se.mjs": "try { a(); } catch {}\nsetTimeout(() => {}, 50);\n",
    },
    {
      schemaVersion: 1,
      staticSccs: [],
      staticCycleEdges: [],
      dynamicSccs: [],
      dynamicCycleEdges: [],
      nonLiteralDynamicImports: [],
      largeFiles: { "gateway/gw/big.mjs": 700, "gateway/gw/shrunk.mjs": 650 },
      legacyWaveTests: [],
    },
    (dir, baselinePath) => {
      const r = spawnSync(
        process.execPath,
        ["--experimental-vm-modules", GW_LINT, "--root", dir, "--baseline", baselinePath, "--dump-baseline"],
        { cwd: ROOT, encoding: "utf8", maxBuffer: 16 << 20 }
      );
      assert.equal(r.status, 0, `stderr=${r.stderr}\nstdout=${r.stdout}`);
      const dumped = JSON.parse(r.stdout);
      assert.deepEqual(dumped.largeFiles, { "gateway/gw/big.mjs": 620 });
      assert.deepEqual(dumped.emptyCatchBaseline, { "gateway/gw/se.mjs": 1 });
      assert.deepEqual(dumped.topLevelSideEffects, { "gateway/gw/se.mjs": { timer: 1 } });
      assert.match(r.stderr, /gateway\/gw\/se\.mjs:2 \[timer\] setTimeout/);
    }
  );
});

test("17. missing gw-layers.json is silently skipped in synthetic fixtures, while explicit missing --layers fails closed", () => {
  withFixture(
    {
      "gateway/gw/a.mjs": "export const a = 1;\n",
    },
    undefined,
    (dir, baselinePath) => {
      // Synthetic fixture without scripts/gw-layers.json -> passes with layeredModules: 0
      const okRes = runCliJson(["--root", dir, "--baseline", baselinePath]);
      assert.equal(okRes.status, 0, JSON.stringify(okRes.json));
      assert.equal(okRes.json.stats.layeredModules, 0);

      // Explicit missing --layers path -> fails closed non-zero
      const missingPath = path.join(dir, "scripts", "missing-layers.json");
      const failRes = runCliJson(["--root", dir, "--baseline", baselinePath, "--layers", missingPath]);
      assert.notEqual(failRes.status, 0);
      assert.ok(failRes.json.errors.some((e) => e.includes("Layers file not found")));
    }
  );
});

test("18. engine isolation wall blocks static and dynamic non-engine/server/cross-engine imports of acp*/agy-*/openaicompat*/codex-*", () => {
  withFixture(
    {
      "gateway/gw/engine-port.mjs": "export const port = {};\n",
      "gateway/gw/acp.mjs": "export const a = 1;\n",
      "gateway/gw/codex-pool.mjs": "export const c = 1;\n",
      "gateway/gw/engine-agy-adapter.mjs": 'import { a } from "./acp.mjs";\nimport { port } from "./engine-port.mjs";\nexport const ok = [a, port];\n',
      "gateway/gw/biz-static.mjs": 'import { a } from "./acp.mjs";\nexport const b = a;\n',
      "gateway/gw/biz-dyn.mjs": 'export const load = () => import("./codex-pool.mjs");\n',
      "gateway/server.mjs": 'import { a } from "./gw/acp.mjs";\nexport const s = a;\n',
    },
    undefined,
    (dir, baselinePath) => {
      const r = runCliJson(["--root", dir, "--baseline", baselinePath]);
      assert.notEqual(r.status, 0);
      assert.equal(r.json.stats.engineIsolationViolations, 3, JSON.stringify(r.json.errors));
      assert.ok(r.json.errors.some((e) => e.includes("biz-static.mjs") && e.includes("acp.mjs") && e.includes("engine isolation")));
      assert.ok(r.json.errors.some((e) => e.includes("biz-dyn.mjs") && e.includes("codex-pool.mjs") && e.includes("engine isolation")));
      assert.ok(r.json.errors.some((e) => e.includes("server.mjs") && e.includes("acp.mjs") && e.includes("engine isolation")));
    }
  );
});
