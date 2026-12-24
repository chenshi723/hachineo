import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { checkBrandReleaseIntegrity, checkDocs, checkGatewayDocsDrift } from "./docs-link-check.mjs";

const SCRIPT = fileURLToPath(new URL("./docs-link-check.mjs", import.meta.url));

function makeSyntheticRepo(files) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-docs-check-"));
  for (const [rel, content] of Object.entries(files)) {
    const full = path.join(dir, rel);
    fs.mkdirSync(path.dirname(full), { recursive: true });
    fs.writeFileSync(full, content, "utf8");
  }
  return dir;
}

function runCli(rootDir) {
  try {
    const stdout = execFileSync(process.execPath, [SCRIPT, "--root", rootDir], {
      encoding: "utf8",
      stdio: ["ignore", "pipe", "pipe"],
    });
    return { status: 0, stdout, stderr: "" };
  } catch (err) {
    return {
      status: err.status ?? 1,
      stdout: String(err.stdout || ""),
      stderr: String(err.stderr || ""),
    };
  }
}

test("valid relative links, anchors, external URLs, code blocks, and valid refs pass", (t) => {
  const dir = makeSyntheticRepo({
    "scripts/build.sh": "#!/bin/sh\n",
    "scripts/test.mjs": "console.log('ok');\n",
    "formal/AccessAuth.lean": "-- lean\n",
    "docs/guide.md": "# Guide\nBack to [README](../README.md#top).\n",
    "docs/icon.svg": "<svg/>",
    "android/assets/scripts/install-agy.mjs": "// sub-path script\n",
    "README.md": [
      "# Repo",
      "- [Guide](docs/guide.md)",
      "- [Guide section](docs/guide.md#intro?v=1)",
      "- [![Badge](docs/icon.svg)](docs/guide.md)",
      "- [Anchor](#repo)",
      "- [HTTPS](https://example.com/a) [HTTP](http://localhost:8080)",
      "- [Mail](mailto:test@example.com) [Data](data:text/plain,hi) [JS](javascript:void(0)) [File](file:///tmp/x)",
      "- Inline code ignored: `[not-a-link](missing.md)` and `` `[also-ignored](missing2.md)` ``",
      "- Active refs: `sh scripts/build.sh`, `node scripts/test.mjs`, `formal/AccessAuth.lean`",
      "- Sub-path script must not false-positive: `android/assets/scripts/install-agy.mjs`",
      "```markdown",
      "[fenced-broken](does-not-exist.md)",
      "Run `scripts/not-real.mjs` and `formal/Fake.lean`",
      "```",
      "~~~md",
      "[tilde-fenced-broken](does-not-exist-2.md)",
      "~~~",
    ].join("\n"),
  });
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const res = checkDocs(dir);
  assert.equal(res.errors.length, 0, JSON.stringify(res.errors));
  assert.equal(res.filesChecked, 2);
  assert.equal(res.linksChecked, 5);
  assert.equal(res.refsChecked, 3);

  const cli = runCli(dir);
  assert.equal(cli.status, 0, cli.stderr);
  assert.match(cli.stdout, /PASS docs-link-check/);
});

test("broken relative link fails via API and CLI with non-zero status", (t) => {
  const dir = makeSyntheticRepo({
    "README.md": "See [missing doc](docs/no-such-file.md#section).\n",
  });
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const res = checkDocs(dir);
  assert.equal(res.errors.length, 1);
  assert.equal(res.errors[0].kind, "broken-link");
  assert.equal(res.errors[0].file, "README.md");
  assert.equal(res.errors[0].line, 1);
  assert.equal(res.errors[0].target, "docs/no-such-file.md#section");

  const cli = runCli(dir);
  assert.notEqual(cli.status, 0);
  assert.match(cli.stderr, /broken-link/);
  assert.match(cli.stderr, /docs\/no-such-file\.md/);
});

test("nonexistent scripts/*.{mjs,sh} and formal/*.lean in active docs fail", (t) => {
  const dir = makeSyntheticRepo({
    "README.md": [
      "Run `node scripts/deleted.mjs` for checks.",
      "Also `sh scripts/missing.sh` (15 子包无环依赖).",
      "And verify `formal/Missing.lean`.",
    ].join("\n"),
  });
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const res = checkDocs(dir);
  assert.equal(res.errors.length, 3, JSON.stringify(res.errors));
  assert.deepEqual(
    res.errors.map((e) => [e.kind, e.target]),
    [
      ["missing-ref", "scripts/deleted.mjs"],
      ["missing-ref", "scripts/missing.sh"],
      ["missing-ref", "formal/Missing.lean"],
    ],
  );

  const cli = runCli(dir);
  assert.notEqual(cli.status, 0);
  assert.match(cli.stderr, /scripts\/deleted\.mjs/);
  assert.match(cli.stderr, /formal\/Missing\.lean/);
});

test("retired/negation sentences and historical/skipped docs do not false-positive", (t) => {
  const dir = makeSyntheticRepo({
    "README.md": [
      "- 已退役 `scripts/appjs.mjs` 与 `formal/Legacy.lean`",
      "- 严禁重新引入 `scripts/appjs.mjs`",
      "- 禁 `scripts/old.sh`",
      "- 已删 `scripts/gone.mjs`",
      "- 不再维护 `formal/OldSpec.lean`",
      "- retired `scripts/legacy.mjs`",
      "- removed: `scripts/legacy.sh`",
      "- deleted `formal/Deleted.lean`",
      "- 仓库无 `scripts/removed.mjs`",
    ].join("\n"),
    "docs/archive/legacy.md": "Broken [link](missing.md) and `scripts/appjs.mjs` and `formal/Old.lean`.\n",
    "docs/engineering/postmortem.md": "Historical ref `scripts/appjs.mjs` and `formal/Old.lean`.\n",
    "android/assets/whatsnew/v0.1.0.en.md": "Old note `scripts/appjs.mjs`.\n",
    "gateway/web/changelog/v0.1.md": "Old note `scripts/appjs.mjs`.\n",
    "node_modules/pkg/README.md": "Broken [x](missing.md) and `scripts/nope.mjs`.\n",
    "tools/droidhand/build/README.md": "Broken [x](missing.md).\n",
    "android/assets/app/TOOLS.md": "Broken [x](missing.md).\n",
    "dist/README.md": "Broken [x](missing.md).\n",
  });
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const res = checkDocs(dir);
  assert.equal(res.errors.length, 0, JSON.stringify(res.errors));

  const cli = runCli(dir);
  assert.equal(cli.status, 0, cli.stderr);
});

test("historical docs under docs/engineering/ still catch broken relative links", (t) => {
  const dir = makeSyntheticRepo({
    "docs/engineering/notes.md": "Broken relative link [oops](../nope.md) plus historical `scripts/appjs.mjs`.\n",
  });
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const res = checkDocs(dir);
  assert.equal(res.errors.length, 1);
  assert.equal(res.errors[0].kind, "broken-link");
  assert.equal(res.errors[0].file, "docs/engineering/notes.md");
});

const CERT_SHA = "54:17:D7:59:89:DB:D0:B0:56:37:51:EE:69:A8:8A:39:80:C0:AD:53:18:24:BD:DE:A4:1B:D7:CA:DE:F4:0A:90";

function makeValidBrandFiles(overrides = {}) {
  const readme = [
    "# HachiNeo",
    "Download: https://github.com/chenshi723/hachineo/releases/latest/download/hachineo.apk",
    `Cert SHA-256: ${CERT_SHA}`,
  ].join("\n") + "\n";
  return {
    "README.md": readme,
    "README.zh-CN.md": readme,
    "android/java/ha/chi/neo/Updater.java": 'static final String REPO = "chenshi723/hachineo";\n',
    "gateway/gw/ccverified.mjs": 'const URL = "https://raw.githubusercontent.com/chenshi723/hachineo/main/claude-code/verified.json";\n',
    "gateway/gw/notices.mjs": 'const URL = "https://raw.githubusercontent.com/chenshi723/hachineo/main/notices/notices.json";\n',
    "devkit-pin.json": '{"base":"https://github.com/chenshi723/hachineo/releases/download/v1/"}\n',
    "devkit-sources.txt": "https://github.com/chenshi723/hachineo\n",
    "scripts/release.sh": 'REPO="chenshi723/hachineo"\n',
    "scripts/ship.mjs": 'const REPO = "chenshi723/hachineo";\n',
    "scripts/changelog.mjs": 'const REPO = "chenshi723/hachineo";\n',
    "docs/archive/HACHIMIA-MIGRATION.md": "Repo: chenshi723/hachineo\n",
    ".github/ISSUE_TEMPLATE/config.yml": "url: https://github.com/chenshi723/hachineo/discussions\n",
    "scripts/publish-devkit.mjs": 'const REPO = "chenshi723/hachineo";\n',
    ...overrides,
  };
}

test("brand/release-link integrity passes on valid HachiNeo layout (API and CLI)", (t) => {
  const dir = makeSyntheticRepo(makeValidBrandFiles());
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const brand = checkBrandReleaseIntegrity(dir);
  assert.equal(brand.checked, 12);
  assert.equal(brand.errors.length, 0, JSON.stringify(brand.errors));

  const res = checkDocs(dir);
  assert.equal(res.brandChecked, 12);
  assert.equal(res.errors.length, 0, JSON.stringify(res.errors));

  const cli = runCli(dir);
  assert.equal(cli.status, 0, cli.stderr);
  assert.match(cli.stdout, /PASS docs-link-check.*12 brand files/);
});

test("brand/release-link integrity rejects legacy brand, cert, or download URL regressions in READMEs", (t) => {
  const dir = makeSyntheticRepo(makeValidBrandFiles({
    "README.md": [
      "# legacy",
      "Install cccodroid for Claude Code via https://downloads.claude.ai/app.apk",
      "Old cert B7:03:61:59",
    ].join("\n") + "\n",
  }));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const brand = checkBrandReleaseIntegrity(dir);
  const targets = brand.errors.filter((e) => e.file === "README.md").map((e) => e.target);
  for (const expected of ["# HachiNeo", "chenshi723/hachineo", "hachineo.apk", CERT_SHA, "cccodroid", "Claude Code", "downloads.claude.ai", "B7:03:61:59 (legacy cert fingerprint)"]) {
    assert.ok(targets.includes(expected), `README.md 应检出 ${expected}，实际: ${JSON.stringify(targets)}`);
  }

  const cli = runCli(dir);
  assert.notEqual(cli.status, 0);
  assert.match(cli.stderr, /brand-readme/);
});

test("brand/release-link integrity rejects greyoak111/hachimia or wrong REPO in release/doc files", (t) => {
  const dir = makeSyntheticRepo(makeValidBrandFiles({
    "scripts/release.sh": 'REPO="greyoak111/hachimia"\n',
    "scripts/publish-devkit.mjs": 'const REPO = "greyoak111/hachimia";\n',
  }));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const brand = checkBrandReleaseIntegrity(dir);
  assert.ok(brand.errors.some((e) => e.file === "scripts/release.sh" && e.kind === "brand-repo-url" && e.target === "greyoak111/hachimia"));
  assert.ok(brand.errors.some((e) => e.file === "scripts/publish-devkit.mjs" && e.kind === "brand-repo-url" && e.target === 'const REPO = "chenshi723/hachineo"'));

  const cli = runCli(dir);
  assert.notEqual(cli.status, 0);
  assert.match(cli.stderr, /brand-repo-url/);
  assert.match(cli.stderr, /greyoak111\/hachimia/);
});

test("checkGatewayDocsDrift passes on clean RULES-GATEWAY.md with documented writer and ignores strings/comments", (t) => {
  const dir = makeSyntheticRepo({
    "RULES-GATEWAY.md": [
      "# Gateway Rules",
      "| 层级 | 层级定义 |",
      "| --- | --- |",
      "| `L0` | 基础设施与无状态工具 |",
      "```markdown",
      "全仓共 206 个生产 ESM，分层比例 19/42/39/22。",
      "| L0 | 19 |",
      "```",
      "### 4.1 持久化状态唯一写者",
      "| 领域 | 真实落盘路径 | 唯一写所有者（`gateway/gw/`） | 备注 |",
      "| --- | --- | --- | --- |",
      "| **配置** | `<shared\\|home>/a.json` | `documented-writer.mjs`（原子写） | |",
      "| **无持久化状态模块** | `work-island.mjs`：纯内存 | — | |",
      "### 4.2 内存状态唯一写者",
      "- `runs.mjs`：管理会话内存表",
    ].join("\n") + "\n",
    "gateway/gw/statefile.mjs": "export function writeAtomic() {}\nexport function saveState() {}\n",
    "gateway/gw/documented-writer.mjs": 'import { writeAtomic } from "./statefile.mjs";\nwriteAtomic("/tmp/a", "1");\n',
    "gateway/gw/comment-and-string-only.mjs": [
      'import { writeAtomic, saveState } from "./statefile.mjs";',
      "// writeAtomic('/tmp/x', '1');",
      "/* saveState('/tmp/y', {}); */",
      'const msg = "writeAtomic(ignored) and saveState(ignored)";',
      "const tpl = `saveState(ignored) ${1 + 2}`;",
    ].join("\n") + "\n",
  });
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const drift = checkGatewayDocsDrift(dir);
  assert.equal(drift.checked, 1);
  assert.equal(drift.errors.length, 0, JSON.stringify(drift.errors));

  const docsRes = checkDocs(dir);
  assert.equal(docsRes.errors.length, 0, JSON.stringify(docsRes.errors));

  const cli = runCli(dir);
  assert.equal(cli.status, 0, cli.stderr);
});

test("checkGatewayDocsDrift catches stale and new hardcoded counts in RULES-GATEWAY.md while skipping fenced blocks", (t) => {
  const dir = makeSyntheticRepo({
    "RULES-GATEWAY.md": [
      "# Gateway Rules",
      "```",
      "全仓共 999 个生产 ESM，分层比例 19/42/39/22。",
      "| L0 | 99 |",
      "```",
      "全仓共 126 个生产 ESM，分层比例 19/42/39/22。",
      "当前共 206 个生产 ESM。",
      "| L0 | 19 |",
    ].join("\n") + "\n",
  });
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const drift = checkGatewayDocsDrift(dir);
  assert.equal(drift.errors.length, 4, JSON.stringify(drift.errors));
  assert.ok(drift.errors.every((e) => e.kind === "docs-drift" && e.file === "RULES-GATEWAY.md"));
  assert.ok(drift.errors.some((e) => e.target.includes("126")));
  assert.ok(drift.errors.some((e) => e.target.includes("206")));
  assert.ok(drift.errors.some((e) => e.target.includes("19/42/39/22")));
  assert.ok(drift.errors.some((e) => e.target.includes("| L0 | 19 |")));

  const cli = runCli(dir);
  assert.notEqual(cli.status, 0);
  assert.match(cli.stderr, /docs-drift/);
});

test("checkGatewayDocsDrift catches undocumented writers including aliased and dynamic statefile imports", (t) => {
  const dir = makeSyntheticRepo({
    "RULES-GATEWAY.md": [
      "# Gateway Rules",
      "### 4.1 持久化状态唯一写者",
      "| 领域 | 路径 | 唯一写所有者（`gateway/gw/`） | 备注 |",
      "| --- | --- | --- | --- |",
      "| **配置** | `~/ok.json` | `documented.mjs` | |",
      "# 五、后续章节",
      "| **其他** | `~/x.json` | `after-h1.mjs` | 不应计入 4.1 |",
    ].join("\n") + "\n",
    "gateway/gw/statefile.mjs": "export function writeAtomic() {}\nexport function saveState() {}\n",
    "gateway/gw/documented.mjs": 'import { saveState } from "./statefile.mjs";\nsaveState("/tmp/ok", {});\n',
    "gateway/gw/new-writer.mjs": 'import { writeAtomic } from "./statefile.mjs";\nexport function flush() { return writeAtomic("/tmp/new", "x"); }\n',
    "gateway/gw/aliased-writer.mjs": 'import { writeAtomic as atomicWrite } from "./statefile.mjs";\nexport function flush() { return atomicWrite("/tmp/alias", "x"); }\n',
    "gateway/gw/dynamic-writer.mjs": 'export async function flush() { const { saveState } = await import("./statefile.mjs"); return saveState("/tmp/dyn", {}); }\n',
    "gateway/gw/dynamic-ns-writer.mjs": 'export async function flush() { const sf = await import("./statefile.mjs"); return sf.writeAtomic("/tmp/dyn2", "x"); }\n',
    "gateway/gw/after-h1.mjs": 'import { saveState } from "./statefile.mjs";\nsaveState("/tmp/after-h1", {});\n',
    "gateway/gw/false-positive-string.mjs": 'const s = "writeAtomic(notACall)";\nconst r = /saveState\\(/;\n',
  });
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const drift = checkGatewayDocsDrift(dir);
  assert.deepEqual(
    drift.errors.map((e) => [e.kind, e.target]),
    [
      ["docs-ledger-missing", "after-h1.mjs"],
      ["docs-ledger-missing", "aliased-writer.mjs"],
      ["docs-ledger-missing", "dynamic-ns-writer.mjs"],
      ["docs-ledger-missing", "dynamic-writer.mjs"],
      ["docs-ledger-missing", "new-writer.mjs"],
    ],
  );

  const cli = runCli(dir);
  assert.notEqual(cli.status, 0);
  assert.match(cli.stderr, /docs-ledger-missing/);
  assert.match(cli.stderr, /new-writer\.mjs/);
  assert.match(cli.stderr, /aliased-writer\.mjs/);
  assert.match(cli.stderr, /dynamic-writer\.mjs/);
});

test("checkGatewayDocsDrift fails closed when ### 4.1 heading is missing, renamed, or lacks a Markdown table", (t) => {
  const renamedDir = makeSyntheticRepo({
    "RULES-GATEWAY.md": [
      "# Gateway Rules",
      "## 4.1 持久化状态唯一写者",
      "| 领域 | 路径 | 唯一写所有者（`gateway/gw/`） |",
      "| --- | --- | --- |",
      "| **配置** | `~/a.json` | `writer.mjs` |",
    ].join("\n") + "\n",
    "gateway/gw/statefile.mjs": "export function saveState() {}\n",
    "gateway/gw/writer.mjs": 'import { saveState } from "./statefile.mjs";\nsaveState("/tmp/a", {});\n',
  });
  t.after(() => fs.rmSync(renamedDir, { recursive: true, force: true }));

  const renamedRes = checkGatewayDocsDrift(renamedDir);
  assert.equal(renamedRes.errors.length, 1, JSON.stringify(renamedRes.errors));
  assert.equal(renamedRes.errors[0].kind, "docs-ledger-missing-section");
  assert.equal(renamedRes.errors[0].target, "### 4.1");

  const renamedCli = runCli(renamedDir);
  assert.notEqual(renamedCli.status, 0);
  assert.match(renamedCli.stderr, /docs-ledger-missing-section/);

  const noTableDir = makeSyntheticRepo({
    "RULES-GATEWAY.md": [
      "# Gateway Rules",
      "### 4.1 持久化状态唯一写者",
      "- `writer.mjs`：仅列表无表格，不能绕过",
    ].join("\n") + "\n",
    "gateway/gw/statefile.mjs": "export function saveState() {}\n",
    "gateway/gw/writer.mjs": 'import { saveState } from "./statefile.mjs";\nsaveState("/tmp/a", {});\n',
  });
  t.after(() => fs.rmSync(noTableDir, { recursive: true, force: true }));

  const noTableRes = checkGatewayDocsDrift(noTableDir);
  assert.equal(noTableRes.errors.length, 1, JSON.stringify(noTableRes.errors));
  assert.equal(noTableRes.errors[0].kind, "docs-ledger-missing-section");
});

test("checkGatewayDocsDrift prevents non-writer whitelist smuggling via 无持久化状态模块, remarks, parentheticals, or prose", (t) => {
  const dir = makeSyntheticRepo({
    "RULES-GATEWAY.md": [
      "# Gateway Rules",
      "### 4.1 持久化状态唯一写者",
      "> 说明中提到 `prose-smuggled.mjs` 不应算作写者。",
      "| 领域 | 路径 | 唯一写所有者（`gateway/gw/`） | 备注 |",
      "| --- | --- | --- | --- |",
      "| **配置** | `~/ok.json` | `real-owner.mjs`（委托自 `paren-note.mjs`） | 退役模块 `remark-retired.mjs` |",
      "| **无持久化状态模块** | `stateless-col2.mjs`：纯内存 | `stateless-col3.mjs` | 非写者 |",
      "| | `stateless-cont.mjs` | `stateless-cont-col3.mjs` | 续行仍属无持久化 |",
    ].join("\n") + "\n",
    "gateway/gw/statefile.mjs": "export function saveState() {}\n",
    "gateway/gw/real-owner.mjs": 'import { saveState } from "./statefile.mjs";\nsaveState("/tmp/ok", {});\n',
    "gateway/gw/prose-smuggled.mjs": 'import { saveState } from "./statefile.mjs";\nsaveState("/tmp/1", {});\n',
    "gateway/gw/paren-note.mjs": 'import { saveState } from "./statefile.mjs";\nsaveState("/tmp/2", {});\n',
    "gateway/gw/remark-retired.mjs": 'import { saveState } from "./statefile.mjs";\nsaveState("/tmp/3", {});\n',
    "gateway/gw/stateless-col2.mjs": 'import { saveState } from "./statefile.mjs";\nsaveState("/tmp/4", {});\n',
    "gateway/gw/stateless-col3.mjs": 'import { saveState } from "./statefile.mjs";\nsaveState("/tmp/5", {});\n',
    "gateway/gw/stateless-cont-col3.mjs": 'import { saveState } from "./statefile.mjs";\nsaveState("/tmp/6", {});\n',
  });
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const drift = checkGatewayDocsDrift(dir);
  assert.deepEqual(
    drift.errors.map((e) => [e.kind, e.target]),
    [
      ["docs-ledger-missing", "paren-note.mjs"],
      ["docs-ledger-missing", "prose-smuggled.mjs"],
      ["docs-ledger-missing", "remark-retired.mjs"],
      ["docs-ledger-missing", "stateless-col2.mjs"],
      ["docs-ledger-missing", "stateless-col3.mjs"],
      ["docs-ledger-missing", "stateless-cont-col3.mjs"],
    ],
  );
});

test("checkGatewayDocsDrift does not false-positive on local writeAtomic declarations or member saveState calls without statefile import", (t) => {
  const dir = makeSyntheticRepo({
    "RULES-GATEWAY.md": [
      "# Gateway Rules",
      "### 4.1 持久化状态唯一写者",
      "| 领域 | 路径 | 唯一写所有者（`gateway/gw/`） | 备注 |",
      "| --- | --- | --- | --- |",
      "| **配置** | `~/ok.json` | `real-owner.mjs` | |",
    ].join("\n") + "\n",
    "gateway/gw/statefile.mjs": "export function saveState() {}\nexport function writeAtomic() {}\nexport function loadState() {}\n",
    "gateway/gw/real-owner.mjs": 'import { saveState } from "./statefile.mjs";\nsaveState("/tmp/ok", {});\n',
    "gateway/gw/local-helper.mjs": [
      "function writeAtomic(p, data) { return [p, data]; }",
      "export function run(obj) {",
      '  writeAtomic("/tmp/local", "x");',
      '  obj.saveState("/tmp/member", {});',
      '  obj?.writeAtomic("/tmp/member2", "y");',
      "}",
    ].join("\n") + "\n",
    "gateway/gw/reader-only.mjs": [
      'import { loadState } from "./statefile.mjs";',
      "function writeAtomic(p, data) { return [p, data]; }",
      "export function inspect(obj) {",
      '  loadState("/tmp/r", {});',
      '  writeAtomic("/tmp/local", "x");',
      '  return obj.saveState("/tmp/member", {});',
      "}",
    ].join("\n") + "\n",
    "gateway/gw/unused-import-member-call.mjs": [
      'import { saveState } from "./statefile.mjs";',
      "export const helper = { saveState(x) { return x; } };",
      "export function run() { return helper.saveState(1); }",
    ].join("\n") + "\n",
  });
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const drift = checkGatewayDocsDrift(dir);
  assert.equal(drift.errors.length, 0, JSON.stringify(drift.errors));
});
