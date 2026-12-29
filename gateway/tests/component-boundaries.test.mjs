// component-boundaries.test.mjs —— 组件 / 扩展 / 模块无环边界、单一 EXT_LOCK 串行交错与 compRecover 单飞回归测试
import { CFG, PATHS, PREFIX } from "../gw/config.mjs";
import "./fixtures/uc-baseline.mjs";
import { after, test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";
import { computeSccs } from "../../scripts/gw-lint.mjs";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
const GW_LINT = path.join(ROOT, "scripts", "gw-lint.mjs");

const COMP_SUBMODULES = [
  "gateway/gw/comp-store.mjs",
  "gateway/gw/comp-index.mjs",
  "gateway/gw/comp-manage.mjs",
  "gateway/gw/comp-recover.mjs",
  "gateway/gw/comp-install.mjs",
];
const FACADES = [
  "gateway/gw/components.mjs",
  "gateway/gw/extensions.mjs",
  "gateway/gw/modules.mjs",
];
const LOWER_CANDIDATES = [
  "gateway/gw/module-catalog.mjs",
  "gateway/gw/ext-cli.mjs",
  "gateway/gw/skill-meta.mjs",
  "gateway/gw/skill-import.mjs",
  "gateway/gw/gh-auth.mjs",
];

function extractGroupGraph(groupFiles) {
  const gwLintUrl = pathToFileURL(GW_LINT).href;
  const script = `
    import fs from "node:fs";
    import path from "node:path";
    import vm from "node:vm";
    import { scanJsModule } from ${JSON.stringify(gwLintUrl)};
    const root = ${JSON.stringify(ROOT)};
    const files = ${JSON.stringify(groupFiles)};
    const toPosix = (p) => p.replace(/\\\\/g, "/");
    const resolveRel = (from, spec) => toPosix(path.relative(root, path.resolve(path.dirname(path.join(root, from)), spec.replace(/[?#].*$/, ""))));
    const out = {};
    for (const f of files) {
      const code = fs.readFileSync(path.join(root, f), "utf8");
      const mod = new vm.SourceTextModule(code, { identifier: f });
      const lex = scanJsModule(code);
      const staticTargets = [];
      const dynamicTargets = [];
      const reqs = Array.isArray(mod.moduleRequests) ? mod.moduleRequests.map((r) => r.specifier) : [...(mod.dependencySpecifiers || [])];
      for (const spec of reqs) {
        if (spec.startsWith("./") || spec.startsWith("../")) staticTargets.push(resolveRel(f, spec));
      }
      for (const dyn of lex.dynamicImports) {
        if (dyn.kind === "literal" && (dyn.specifier.startsWith("./") || dyn.specifier.startsWith("../"))) {
          dynamicTargets.push(resolveRel(f, dyn.specifier));
        }
      }
      out[f] = { staticTargets: [...new Set(staticTargets)].sort(), dynamicTargets: [...new Set(dynamicTargets)].sort() };
    }
    process.stdout.write(JSON.stringify(out));
  `;
  const r = spawnSync(process.execPath, ["--experimental-vm-modules", "--input-type=module", "-e", script], {
    cwd: ROOT,
    encoding: "utf8",
    maxBuffer: 16 << 20,
  });
  assert.equal(r.status, 0, `graph probe failed: ${r.stderr}`);
  return JSON.parse(r.stdout);
}

test("组件 / 扩展 / 模块分组边界：静态、再导出与字面量动态边零回路，且下层不反引三门面", () => {
  for (const rel of [...FACADES, ...COMP_SUBMODULES, ...LOWER_CANDIDATES]) {
    assert.equal(fs.existsSync(path.join(ROOT, rel)), true, `必需模块缺失，不得静默跳过：${rel}`);
  }
  const lower = [...LOWER_CANDIDATES];
  const compSubs = [...COMP_SUBMODULES];
  const group = [...FACADES, ...compSubs, ...lower];
  const groupSet = new Set(group);
  const facadeSet = new Set(FACADES);

  const raw = extractGroupGraph(group);
  const staticAdj = new Map(group.map((f) => [f, new Set()]));
  const combinedAdj = new Map(group.map((f) => [f, new Set()]));

  for (const f of group) {
    for (const t of raw[f].staticTargets) {
      if (groupSet.has(t)) {
        staticAdj.get(f).add(t);
        combinedAdj.get(f).add(t);
      }
    }
    for (const t of raw[f].dynamicTargets) {
      if (groupSet.has(t)) combinedAdj.get(f).add(t);
    }
  }

  // 1. 分组子图严格无环（同时核静态含再导出 + 字面量动态导入）
  assert.deepEqual(computeSccs(group, staticAdj), [], "组件/扩展/模块分组不得存在静态环");
  assert.deepEqual(computeSccs(group, combinedAdj), [], "组件/扩展/模块分组不得存在动态环");

  // 2. 禁止 C（含拆分子模块）-> E / C -> M / E -> M / M -> E，且扩展域不再依赖会话事务模块
  const allEdgesOf = (f) => new Set([...raw[f].staticTargets, ...raw[f].dynamicTargets]);
  for (const cf of ["gateway/gw/components.mjs", ...compSubs]) {
    assert.equal(allEdgesOf(cf).has("gateway/gw/extensions.mjs"), false, `禁止 ${cf} -> extensions`);
    assert.equal(allEdgesOf(cf).has("gateway/gw/modules.mjs"), false, `禁止 ${cf} -> modules`);
  }
  assert.equal(allEdgesOf("gateway/gw/extensions.mjs").has("gateway/gw/modules.mjs"), false, "禁止 extensions -> modules");
  assert.equal(allEdgesOf("gateway/gw/modules.mjs").has("gateway/gw/extensions.mjs"), false, "禁止 modules -> extensions");
  assert.equal(allEdgesOf("gateway/gw/extensions.mjs").has("gateway/gw/sessionops.mjs"), false, "禁止 extensions -> sessionops");
  assert.equal(allEdgesOf("gateway/gw/skill-import.mjs").has("gateway/gw/sessionops.mjs"), false, "禁止 skill-import -> sessionops");

  // 3. 下层模块严禁反引三个门面
  for (const lf of lower) {
    for (const t of allEdgesOf(lf)) {
      assert.equal(facadeSet.has(t), false, `下层模块 ${lf} 禁止反引门面 ${t}`);
    }
  }

  // 4. 全仓 gw-lint 双图确认：允许既有外部大环存在，但本分组任一模块不得落入任何 SCC
  const lint = spawnSync(process.execPath, ["--experimental-vm-modules", GW_LINT, "--json"], {
    cwd: ROOT,
    encoding: "utf8",
    maxBuffer: 16 << 20,
  });
  assert.equal(lint.status, 0, `gw-lint failed: ${lint.stderr}\n${lint.stdout}`);
  const parsed = JSON.parse(lint.stdout);
  const inAnyScc = new Set([...parsed.stats.staticSccs.flat(), ...parsed.stats.dynamicSccs.flat()]);
  for (const f of group) {
    assert.equal(inAnyScc.has(f), false, `${f} 不得出现在全仓静态/动态 SCC 中`);
  }
});

// ── 行为测试：单一 EXT_LOCK 串行交错（forgetMcp + 失败补偿 setOff 无死锁、不互相覆盖）与 compRecover 单飞 ──
const tmpRoot = fs.mkdtempSync(path.join(process.env.CCAPP_WORKSPACE, "comp-bound-"));
const gateStarted = path.join(tmpRoot, "cli.started");
const gateRelease = path.join(tmpRoot, "cli.release");
const failCompMcp = path.join(tmpRoot, "fail-comp-mcp");
const fakeCli = path.join(tmpRoot, "fake-agy.sh");
const shBin = fs.existsSync("/system/bin/sh") ? "/system/bin/sh" : "/bin/sh";
fs.writeFileSync(
  fakeCli,
  `#!${shBin}\n` +
    `printf '1\\n' > '${gateStarted}'\n` +
    `i=0\n` +
    `while [ ! -f '${gateRelease}' ] && [ $i -lt 100 ]; do sleep 0.02; i=$((i+1)); done\n` +
    `for a in "$@"; do if [ "$a" = "cb_comp_mcp" ] && [ -f '${failCompMcp}' ]; then echo "mcp toggle failed" >&2; exit 1; fi; done\n` +
    `exit 0\n`,
  { mode: 0o700 }
);

const prevPaths = { agy: PATHS.agy, claude: PATHS.claude, loader: PATHS.loader };
PATHS.agy = fakeCli;
PATHS.claude = process.execPath;
PATHS.loader = fakeCli;

const { bindAgyEnginePorts } = await import("../gw/engine-agy-adapter.mjs");
bindAgyEnginePorts();
const { _extForTest, SKILLS_DIR } = await import("../gw/extensions.mjs");
const { withExtLock } = await import("../gw/ext-cli.mjs");
const { extOff, saveExtOff, EXT_OFF_FILE } = await import("../gw/extoff.mjs");
const { COMP_DIR, compFsExclusive, compRecover, _compForTest } = await import("../gw/components.mjs");

const H = (rel) => path.join(CFG.home, rel);
const putFile = (fp, content) => {
  fs.mkdirSync(path.dirname(fp), { recursive: true });
  fs.writeFileSync(fp, content);
};
const waitForFile = async (fp, timeoutMs = 3000) => {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (fs.existsSync(fp)) return;
    await new Promise((r) => setTimeout(r, 10));
  }
  throw new Error(`timeout waiting for ${fp}`);
};

after(() => {
  Object.assign(PATHS, prevPaths);
  for (const rel of [".gemini/config/skills/cb-skill", ".claude/skills/cb-skill", ".claude/settings.json", ".claude/settings.json.bak", ".claude.json"]) {
    fs.rmSync(H(rel), { recursive: true, force: true });
  }
  fs.rmSync(path.join(COMP_DIR, "cb-comp.json"), { force: true });
  fs.rmSync(path.join(COMP_DIR, "cb-rec.json"), { force: true });
  fs.rmSync(EXT_OFF_FILE, { force: true });
  fs.rmSync(tmpRoot, { recursive: true, force: true });
});

test("单一 EXT_LOCK 串行：disableMcp 持锁期间交错 forgetMcp 与联动 MCP 失败的 setOff 无死锁且回滚不覆盖并发名单修改", async () => {
  // 准备：活跃 MCP cb_hold 与组件自带 MCP cb_comp_mcp，已停用 MCP cb_gone_1 / cb_gone_2，带 MCP 与技能的已装组件 cb-comp
  putFile(H(".claude.json"), JSON.stringify({
    mcpServers: {
      cb_hold: { command: "node", args: ["a.mjs"] },
      cb_comp_mcp: { command: "node", args: ["comp-mcp.mjs"] },
    },
  }));
  assert.equal(saveExtOff({
    comp: [],
    mod: [],
    mcp: {
      cb_gone_1: { command: "node", args: ["g1.mjs"] },
      cb_gone_2: { command: "node", args: ["g2.mjs"] },
    },
  }), true);
  putFile(path.join(SKILLS_DIR, "cb-skill", "SKILL.md"), "---\nname: cb-skill\ndescription: test\n---\nbody\n");
  fs.mkdirSync(COMP_DIR, { recursive: true });
  assert.equal(_compForTest.compWriteRecord("cb-comp", {
    id: "cb-comp", state: "ok", base: "dk-cb", version: "1.0.0", bin: [], files: [], shared: [], skill: "cb-skill", mcp: "cb_comp_mcp",
  }), true);
  fs.writeFileSync(failCompMcp, "1\n");

  fs.rmSync(gateStarted, { force: true });
  fs.rmSync(gateRelease, { force: true });

  // 1) disableMcp 先拿到 EXT_LOCK 并停在假 CLI 门闩处；随后并发排队 forgetMcp 与联动 MCP 会失败回滚的 setOff
  const pDisable = _extForTest.disableMcp("cb_hold");
  await waitForFile(gateStarted);
  const pForget = _extForTest.forgetMcp("cb_gone_1");
  const pSetOffFail = _extForTest.setOff("comp", "cb-comp", false);

  // 放行假 CLI，并在有限超时内等全部落定（若 setOff 在锁内重入 withExtLock 会立刻死锁超时）
  fs.writeFileSync(gateRelease, "go\n");
  const [rDisable, rForget, rSetOff] = await Promise.race([
    Promise.all([pDisable, pForget, pSetOffFail]),
    new Promise((_, rej) => setTimeout(() => rej(new Error("EXT_LOCK deadlock detected")), 4000)),
  ]);

  assert.equal(rDisable.ok, true, JSON.stringify(rDisable));
  assert.equal(rForget.ok, true, JSON.stringify(rForget));
  assert.equal(rSetOff.ok, false, "联动 MCP 停用失败应让 setOff 失败并触发补偿回滚");

  const after1 = extOff();
  assert.equal(after1.mcp.cb_gone_1, undefined, "forgetMcp 删除的 cb_gone_1 不得被 setOff 回滚复活");
  assert.ok(after1.mcp.cb_gone_2, "无关条目 cb_gone_2 必须保留");
  assert.equal(after1.comp.includes("cb-comp"), false, "setOff 失败后 cb-comp 必须从停用名单回滚");

  // 2) 反向顺序：锁内先排失败的 setOff，再排 forgetMcp，同样不得死锁或丢名单更新
  let releaseManual;
  const manualGate = new Promise((res) => { releaseManual = res; });
  const pHold = withExtLock(() => manualGate);
  const pFailFirst = _extForTest.setOff("comp", "cb-comp", false);
  const pForgetSecond = _extForTest.forgetMcp("cb_gone_2");
  releaseManual();
  const [, rFailFirst, rForgetSecond] = await Promise.race([
    Promise.all([pHold, pFailFirst, pForgetSecond]),
    new Promise((_, rej) => setTimeout(() => rej(new Error("EXT_LOCK reverse-order deadlock")), 4000)),
  ]);
  assert.equal(rFailFirst.ok, false);
  assert.equal(rForgetSecond.ok, true, JSON.stringify(rForgetSecond));
  const after2 = extOff();
  assert.equal(after2.mcp.cb_gone_2, undefined, "后排的 forgetMcp 应成功删除 cb_gone_2");
  assert.equal(after2.comp.includes("cb-comp"), false, "失败的 setOff 回滚后不应残留 cb-comp");

  // 3) 恢复联动 MCP 成功后，setOff 关/开同步更新停用名单且不向 ~/.claude/settings.json 写入假 skillOverrides
  fs.rmSync(failCompMcp, { force: true });
  putFile(H(".claude/settings.json"), JSON.stringify({ permissions: { allow: ["Read"] } }, null, 2));
  const rOff = await _extForTest.setOff("comp", "cb-comp", false);
  assert.equal(rOff.ok, true, JSON.stringify(rOff));
  assert.ok(extOff().comp.includes("cb-comp"));
  assert.equal(JSON.parse(fs.readFileSync(H(".claude/settings.json"), "utf8")).skillOverrides, undefined);
  const rOn = await _extForTest.setOff("comp", "cb-comp", true);
  assert.equal(rOn.ok, true, JSON.stringify(rOn));
  assert.equal(extOff().comp.includes("cb-comp"), false);
});

test("compRecover 保持单飞去重且复用 compFsExclusive 串行尾链", async () => {
  fs.mkdirSync(COMP_DIR, { recursive: true });
  assert.equal(_compForTest.compWriteRecord("cb-rec", {
    id: "cb-rec", state: "installing", base: "dk-cb", version: "1.0.0", bin: [], files: [], shared: [],
  }), true);

  let releaseFs;
  const fsGate = new Promise((res) => { releaseFs = res; });
  const holder = compFsExclusive(() => fsGate);

  let p1Done = false, p2Done = false;
  const p1 = compRecover().then(() => { p1Done = true; });
  const inFlight1 = _compForTest.compRecovering();
  const p2 = compRecover().then(() => { p2Done = true; });
  const inFlight2 = _compForTest.compRecovering();
  assert.ok(inFlight1, "恢复进行中应登记单飞 Promise");
  assert.strictEqual(inFlight1, inFlight2, "并发 compRecover 必须复用同一个在途单飞 Promise");

  await new Promise((r) => setTimeout(r, 30));
  assert.equal(p1Done, false, "compFsExclusive 持锁期间 compRecover 不得越锁提前完成");
  assert.equal(p2Done, false, "第二次并发 compRecover 也必须等待同一单飞任务");

  releaseFs();
  await Promise.all([holder, p1, p2]);
  assert.equal(p1Done, true);
  assert.equal(p2Done, true);
  assert.equal(_compForTest.compRecovering(), null, "恢复完成后单飞登记应清空");
  assert.ok(PREFIX);
});
