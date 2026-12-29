// F5（11-09，2026-12 收口）：AGY 停用 / 启用 —— AGY 技能砍掉假 4 档 skillOverrides；
// AGY 用户级 MCP 走原生 agy mcp disable / enable（兼容迁移旧 extOff.mcp）；组件 / 模块停用反映进 tool-snapshot.json
import { PATHS, CFG } from "../gw/config.mjs";
import "./fixtures/uc-baseline.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { _setSealed } from "../gw/edition.mjs";

const root = fs.mkdtempSync(path.join(process.env.CCAPP_WORKSPACE, "f5-"));
const cli = path.join(root, "fake-cli.sh"), argLog = path.join(root, "argv.log");
const sh = fs.existsSync("/system/bin/sh") ? "/system/bin/sh" : "/bin/sh";
let exitCode = 0;
const writeCli = () => fs.writeFileSync(cli, `#!${sh}\nfor a in "$@"; do printf '%s\\n' "$a"; done > '${argLog}'\nprintf '\\n' >> '${argLog}'\nexit ${exitCode}\n`, { mode: 0o700 });
const prev = { agy: PATHS.agy, claude: PATHS.claude, loader: PATHS.loader };
PATHS.agy = cli; PATHS.claude = process.execPath; PATHS.loader = cli;
const { bindAgyEnginePorts } = await import("../gw/engine-agy-adapter.mjs");
bindAgyEnginePorts();
const { _extForTest, SKILLS_DIR } = await import("../gw/extensions.mjs");
const { extOff, saveExtOff, EXT_OFF_FILE } = await import("../gw/extoff.mjs");
const X = _extForTest;
const H = (r) => path.join(CFG.home, r);
const put = (f, s) => { fs.mkdirSync(path.dirname(f), { recursive: true }); fs.writeFileSync(f, s); };
const lastArgv = () => { const a = fs.readFileSync(argLog, "utf8").split("\n"); const i = a.indexOf("mcp"); return a.slice(i).filter(Boolean); };
after(() => {
  Object.assign(PATHS, prev); _setSealed(true);
  for (const r of [".gemini/config/skills/f5a", ".gemini/config/skills/f5b", ".claude/skills/f5a", ".claude/skills/f5b", ".claude/settings.json", ".claude.json", "sealproj-f5"]) fs.rmSync(H(r), { recursive: true, force: true });
  fs.rmSync(EXT_OFF_FILE, { force: true }); fs.rmSync(root, { recursive: true, force: true });
});

test("AGY 技能模式：拒绝假 4 档 skillOverrides，不碰 ~/.claude/settings.json，列表标 toggleable=false", async () => {
  _setSealed(false);
  put(path.join(SKILLS_DIR, "f5a/SKILL.md"), "---\nname: 显示名\ndescription: d\n---\nx\n");
  put(H(".claude/settings.json"), JSON.stringify({ permissions: { allow: ["Read"] } }));
  const r1 = await X.setSkillMode("f5a", "name-only");
  assert.equal(r1.ok, false);
  assert.match(r1.message, /不支持切换技能模式/);
  assert.equal(JSON.parse(fs.readFileSync(H(".claude/settings.json"), "utf8")).skillOverrides, undefined);
  const item = X.listSkills().find((s) => s.dir === "f5a");
  assert.equal(item.mode, "on");
  assert.equal(item.toggleable, false);
  assert.equal(item.deletable, true);
  assert.equal((await X.setSkillMode("../etc", "off")).ok, false);
});

test("AGY MCP 原生停用 / 启用与旧 extOff.mcp 平滑迁移", async () => {
  _setSealed(false);
  const def = { command: "node", args: ["srv.mjs"], env: { K: "v" } };
  put(H(".claude.json"), JSON.stringify({ mcpServers: { f5m: def } }));
  exitCode = 0; writeCli();
  assert.equal((await X.disableMcp("f5m")).ok, true);
  assert.deepEqual(lastArgv(), ["mcp", "disable", "f5m"]);
  assert.equal((await X.enableMcp("f5m")).ok, true);
  assert.deepEqual(lastArgv(), ["mcp", "enable", "f5m"]);
  // 失败时原样透传失败
  exitCode = 1; writeCli();
  assert.equal((await X.disableMcp("f5m")).ok, false);
  // 旧 extOff.mcp 遗留条目仍可见并能平滑启用恢复
  exitCode = 0; writeCli();
  saveExtOff({ comp: [], mod: [], mcp: { legacy_m: def } });
  assert.equal(fs.statSync(EXT_OFF_FILE).mode & 0o777, 0o600);
  const li = (await X.listMcp()).find((m) => m.name === "legacy_m");
  assert.equal(li.disabled, true);
  assert.equal(li.target, "node srv.mjs [env: K]", "环境变量只亮名字，不亮值");
  assert.equal((await X.enableMcp("legacy_m")).ok, true);
  assert.deepEqual(lastArgv(), ["mcp", "add", "--type", "stdio", "-e", "K=v", "legacy_m", "--", "node", "srv.mjs"]);
  assert.equal(extOff().mcp.legacy_m, undefined);
  // 不是用户级的不给停；名字乱填拒绝
  assert.equal((await X.disableMcp("nope")).ok, false);
  assert.equal((await X.disableMcp("-rf")).ok, false);
  assert.equal((await X.enableMcp("nope")).ok, false);
});

test("组件 / 模块：没装的组件、不认识的模块、乱填的 kind 都拒绝，名单不动", async () => {
  assert.equal((await X.setOff("comp", "not-installed", false)).ok, false);
  assert.equal((await X.setOff("mod", "nope", false)).ok, false);
  assert.equal((await X.setOff("evil", "x", false)).ok, false);
  assert.equal((await X.setOff("comp", "../x", false)).ok, false);
  assert.deepEqual(extOff().comp, []); assert.deepEqual(extOff().mod, []);
});

test("工具快照：runtime-assets.mjs 按 extOff 标记停用模块与组件，不保留废弃 envFacts", () => {
  const rtSrc = fs.readFileSync(new URL("../gw/runtime-assets.mjs", import.meta.url), "utf8");
  assert.ok(rtSrc.includes("offComp.has("));
  assert.ok(rtSrc.includes("offMod.has("));
  const efSrc = fs.readFileSync(new URL("../gw/envfacts.mjs", import.meta.url), "utf8");
  assert.ok(!efSrc.includes("export function envFacts("));
  assert.ok(!efSrc.includes("export function compactDevkitFacts("));
});
