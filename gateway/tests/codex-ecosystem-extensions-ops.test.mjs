// Codex 生态扩展、项目、任务、定时任务、终端、存储、开发端、公告与反馈回归测试（含 LIVE-E3-01）
import "../gw/config.mjs";   // 放最前：确保走 scripts/test.mjs 隔离目录
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { CFG } from "../gw/config.mjs";
import { NEXT } from "../gw/http.mjs";
import { bindEnginePorts, isEnginePortsBound } from "../gw/engine-port.mjs";
import { CODEX_ENGINE_PORTS } from "../gw/engine-codex-adapter.mjs";
import { COMP_DIR, devkitIdentity } from "../gw/components.mjs";
import { publishToolSnapshot } from "../gw/runtime-assets.mjs";
import { parseCodexMcpFromToml } from "../gw/engine-catalog.mjs";
import { _extForTest, addMcp, editMcp, getMcp, removeMcp, routeExtensions } from "../gw/extensions.mjs";
import { listMcp } from "../gw/ext-cli.mjs";
import { routeProjects } from "../gw/projects.mjs";
import { tasksDir, tasksOf, writeTasks } from "../gw/tasks.mjs";
import { isCodexApiKey, reapOrphans, routeClaude, termKeyFile } from "../gw/claude.mjs";
import { makeApprovalDispatcher } from "../gw/codex-turn-approval.mjs";
import { buildTermSpawnEnv } from "../gw/terminal.mjs";
import { cleanStorage, rmCheckedAsync, scanStorage } from "../gw/storage.mjs";
import { extOff, saveExtOff } from "../gw/extoff.mjs";
import { setGhProxyPreference } from "../gw/settings-store.mjs";
import { _devsideForTest, routeDevside } from "../gw/devside.mjs";
import { refreshVerified, startCcVerified, verifiedInfo } from "../gw/ccverified.mjs";
import { _noticesForTest } from "../gw/notices.mjs";
import { routeFeedback } from "../gw/feedback.mjs";

function withCodexPorts(t, { poolOverrides = {}, proxyOverrides = {} } = {}) {
  if (isEnginePortsBound()) bindEnginePorts(null);
  const ports = {
    ...CODEX_ENGINE_PORTS,
    pool: { ...CODEX_ENGINE_PORTS.pool, ...poolOverrides },
    proxy: { ...CODEX_ENGINE_PORTS.proxy, ...proxyOverrides },
  };
  bindEnginePorts(ports);
  t.after(() => { bindEnginePorts(null); });
  return ports;
}

async function serveRoute(route) {
  const srv = http.createServer(async (req, res) => {
    try {
      const u = new URL(req.url, "http://127.0.0.1");
      if ((await route(req, res, u, u.pathname)) !== NEXT) return;
      res.writeHead(404).end();
    } catch (e) {
      res.writeHead(500, { "content-type": "application/json" }).end(JSON.stringify({ error: e?.message || String(e), stack: e?.stack }));
    }
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  const base = `http://127.0.0.1:${srv.address().port}`;
  return {
    srv,
    async req(method, p, body) {
      const r = await fetch(base + p, {
        method,
        headers: body !== undefined ? { "content-type": "application/json" } : undefined,
        body: body !== undefined ? JSON.stringify(body) : undefined,
      });
      return { status: r.status, body: await r.json() };
    },
  };
}

// ── 1. LIVE-E3-01：~/.codex/skills/.system 隐藏系统目录保护 ──────────────────────
test("LIVE-E3-01: ~/.codex/skills/.system 不被列为孤儿/可编辑技能，内置技能只读且禁止删除", async (t) => {
  const skillsRoot = path.join(CFG.home, ".codex", "skills");
  const sysDir = path.join(skillsRoot, ".system");
  const builtinDir = path.join(sysDir, "skill-creator");
  const hiddenDir = path.join(skillsRoot, ".hidden-cache");
  const myDir = path.join(skillsRoot, "my-custom-skill");
  const orphanDir = path.join(skillsRoot, "broken-orphan");
  fs.mkdirSync(builtinDir, { recursive: true });
  fs.mkdirSync(hiddenDir, { recursive: true });
  fs.mkdirSync(myDir, { recursive: true });
  fs.mkdirSync(orphanDir, { recursive: true });
  fs.writeFileSync(path.join(builtinDir, "SKILL.md"), "---\nname: skill-creator\ndescription: Built-in helper\n---\nBody\n");
  fs.writeFileSync(path.join(myDir, "SKILL.md"), "---\nname: my-custom-skill\ndescription: User skill\n---\nBody\n");

  withCodexPorts(t, {
    poolOverrides: {
      discoverSkills: () => ([
        {
          name: "codex-discovered-sys",
          description: "Discovered system skill",
          dir: path.join(sysDir, "codex-discovered-sys"),
          skillFile: path.join(sysDir, "codex-discovered-sys", "SKILL.md"),
          scope: "system",
        },
      ]),
    },
  });

  const { srv, req } = await serveRoute(routeExtensions);
  t.after(() => srv.close());
  t.after(() => fs.rmSync(skillsRoot, { recursive: true, force: true }));

  const listed = await req("GET", "/api/ext/skills");
  assert.equal(listed.status, 200);
  const skills = listed.body.items;

  // .system 与 .hidden-cache 绝不能出现在列表里（既非孤儿、也非可编辑技能）
  assert.equal(skills.find((s) => s.dir === ".system" || s.name === ".system"), undefined, ".system 不得被当成技能或孤儿");
  assert.equal(skills.find((s) => s.dir === ".hidden-cache" || s.name === ".hidden-cache"), undefined, "点前缀隐藏目录不得被列为技能或孤儿");

  // 普通用户技能可编辑可删，真正失败导入的孤儿目录仍可识别
  const mine = skills.find((s) => s.dir === "my-custom-skill");
  assert.ok(mine && mine.readonly === false && mine.deletable === true);
  const orphan = skills.find((s) => s.dir === "broken-orphan");
  assert.ok(orphan && orphan.orphan === true && orphan.deletable === true);

  // .system 内置技能必须标为只读、系统来源、不可删除
  const sysSkill = skills.find((s) => s.dir === "skill-creator");
  assert.ok(sysSkill, "应列出 .system 下的合法内置技能");
  assert.equal(sysSkill.readonly, true);
  assert.equal(sysSkill.source, "system");
  assert.equal(sysSkill.deletable, false);
  assert.equal(sysSkill.orphan, undefined);

  const discSkill = skills.find((s) => s.dir === "codex-discovered-sys");
  assert.ok(discSkill, "应合并 poolPort().discoverSkills 返回的系统技能");
  assert.equal(discSkill.readonly, true);
  assert.equal(discSkill.source, "system");
  assert.equal(discSkill.deletable, false);

  // 删除与启停保护：直接调用及 HTTP 接口均拒绝操作 .system / .hidden-cache / 内置技能
  assert.equal(_extForTest.deleteSkill(".system").ok, false);
  assert.equal(_extForTest.deleteSkill(".hidden-cache").ok, false);
  assert.equal(_extForTest.deleteSkill(".system/skill-creator").ok, false);
  assert.equal(_extForTest.deleteSkill("skill-creator").ok, false);
  assert.equal((await _extForTest.setSkillMode(".system", "off")).ok, false);

  const delHttp = await req("POST", "/api/ext/skills/delete", { dir: ".system" });
  assert.equal(delHttp.status, 200);
  assert.equal(delHttp.body.ok, false);

  // 确认 .system 目录与内置技能文件完好无损
  assert.ok(fs.existsSync(path.join(builtinDir, "SKILL.md")));
});

// ── 2. Codex MCP 保字段写 TOML、热重载、实时状态、extOff 对齐与 ~/.agents/skills ──
test("Codex MCP 保字段 TOML 更新、热重载、实时状态、extOff 迁移与 ~/.agents/skills 开关对齐", async (t) => {
  const codexDir = path.join(CFG.home, ".codex");
  const cfgFile = path.join(codexDir, "config.toml");
  const agentsSkillDir = path.join(CFG.home, ".agents", "skills", "shared-agent");
  fs.mkdirSync(codexDir, { recursive: true });
  fs.mkdirSync(agentsSkillDir, { recursive: true });
  fs.writeFileSync(path.join(agentsSkillDir, "SKILL.md"), "---\nname: shared-agent\ndescription: Shared agent skill\n---\nHi\n");

  fs.writeFileSync(cfgFile, [
    'model = "gpt-5.4"',
    "",
    "# 保留注释",
    "[mcp_servers.rich]",
    'command = "npx"',
    'args = ["-y", "rich-mcp"]',
    'enabled_tools = ["read", "search"]',
    'disabled_tools = ["drop_table"]',
    "startup_timeout_sec = 45",
    "tool_timeout_sec = 120",
    'oauth_resource = "https://mcp.example/res"',
    'bearer_token_env_var = "MY_MCP_TOKEN"',
    "required = true",
    'cwd = "/tmp"',
    "",
    "[mcp_servers.rich.env_http_headers]",
    'X-Custom = "ENV_VAL"',
    "",
  ].join("\n"));

  let reloadCount = 0;
  withCodexPorts(t, {
    poolOverrides: {
      reloadMcpServers: async () => { reloadCount += 1; return { ok: true, reloaded: 1, results: [], errors: [] }; },
      mcpManager: () => ({
        getCachedStatus: () => ({
          servers: [{
            name: "rich",
            status: "ready",
            tools: ["t1", "t2", "t3", "t4", "t5", "t6", "t7"],
            authStatus: "authenticated",
            error: "",
          }],
        }),
      }),
      discoverSkills: () => ([]),
    },
  });

  const { srv, req } = await serveRoute(routeExtensions);
  t.after(() => srv.close());
  t.after(() => {
    fs.rmSync(codexDir, { recursive: true, force: true });
    fs.rmSync(path.join(CFG.home, ".agents"), { recursive: true, force: true });
    const o = extOff();
    o.mcp = {};
    saveExtOff(o);
  });

  // listMcp 合并 mcpManager 实时状态
  const list1 = await _extForTest.listMcp();
  const rich1 = list1.find((x) => x.name === "rich");
  assert.ok(rich1);
  assert.equal(rich1.ok, true);
  assert.equal(rich1.status, "ready");
  assert.equal(rich1.toolsCount, 7);
  assert.equal(rich1.authStatus, "authenticated");

  // editMcp 更新 args/env 后保留全部 Codex 扩展字段与子表
  const ed = await editMcp({
    origName: "rich",
    name: "rich",
    transport: "stdio",
    target: "npx -y rich-mcp-v2",
    env: ["FOO=bar"],
  });
  assert.equal(ed.ok, true, JSON.stringify(ed));
  assert.equal(reloadCount, 1, "editMcp 后应触发 reloadMcpServers");
  const afterEdit = fs.readFileSync(cfgFile, "utf8");
  for (const keep of [
    'enabled_tools = ["read", "search"]',
    'disabled_tools = ["drop_table"]',
    "startup_timeout_sec = 45",
    "tool_timeout_sec = 120",
    'oauth_resource = "https://mcp.example/res"',
    'bearer_token_env_var = "MY_MCP_TOKEN"',
    "required = true",
    'cwd = "/tmp"',
    "[mcp_servers.rich.env_http_headers]",
    'X-Custom = "ENV_VAL"',
  ]) {
    assert.ok(afterEdit.includes(keep), `editMcp 不应丢弃字段：${keep}\n实际内容:\n${afterEdit}`);
  }

  // disable / enable 保持扩展字段且触发热重载
  const dis = await _extForTest.disableMcp("rich");
  assert.equal(dis.ok, true);
  assert.equal(reloadCount, 2);
  assert.match(fs.readFileSync(cfgFile, "utf8"), /enabled = false/);
  const ena = await _extForTest.enableMcp("rich");
  assert.equal(ena.ok, true);
  assert.equal(reloadCount, 3);
  assert.ok(fs.readFileSync(cfgFile, "utf8").includes('oauth_resource = "https://mcp.example/res"'));

  // addMcp & removeMcp & POST /api/ext/mcp/reload 触发热重载
  const added = await addMcp({ name: "extra", transport: "http", target: "https://mcp.example/sse" });
  assert.equal(added.ok, true);
  assert.equal(reloadCount, 4);
  const removed = await removeMcp("extra");
  assert.equal(removed.ok, true);
  assert.equal(reloadCount, 5);
  const relHttp = await req("POST", "/api/ext/mcp/reload", {});
  assert.equal(relHttp.status, 200);
  assert.equal(relHttp.body.ok, true);
  assert.equal(reloadCount, 6);

  // extOff().mcp 遗留停用项在 Codex 下可见、可读，并在 enableMcp 时迁回 config.toml
  const offState = extOff();
  offState.mcp["legacy-off"] = { transport: "http", url: "https://legacy.example/mcp" };
  saveExtOff(offState);
  const listWithLegacy = await _extForTest.listMcp();
  const leg = listWithLegacy.find((x) => x.name === "legacy-off");
  assert.ok(leg && leg.disabled === true);
  const gotLeg = await getMcp({ name: "legacy-off" });
  assert.equal(gotLeg.ok, true);
  assert.equal(gotLeg.target, "https://legacy.example/mcp");
  const enaLeg = await _extForTest.enableMcp("legacy-off");
  assert.equal(enaLeg.ok, true);
  assert.ok(fs.readFileSync(cfgFile, "utf8").includes("[mcp_servers.legacy-off]"));
  assert.equal(extOff().mcp["legacy-off"], undefined, "迁移后应清出 extOff().mcp");
  assert.equal(reloadCount, 7);

  // forgetMcp 也能清掉 extOff().mcp 里的遗留停用项并触发热重载
  const off2 = extOff();
  off2.mcp["legacy-forget"] = { transport: "http", url: "https://forget.example/mcp" };
  saveExtOff(off2);
  const fgt = await _extForTest.forgetMcp("legacy-forget");
  assert.equal(fgt.ok, true);
  assert.equal(extOff().mcp["legacy-forget"], undefined);
  assert.equal(reloadCount, 8);

  // ~/.agents/skills 支持启停切换但禁止删除
  const sk1 = _extForTest.listSkills();
  const ag = sk1.find((s) => s.dir === "shared-agent");
  assert.ok(ag && ag.source === "agents" && ag.toggleable === true && ag.deletable === false);
  const tog = await _extForTest.setSkillMode("shared-agent", "off");
  assert.equal(tog.ok, true, JSON.stringify(tog));
  const sk2 = _extForTest.listSkills();
  assert.equal(sk2.find((s) => s.dir === "shared-agent")?.mode, "off");
  assert.equal(_extForTest.deleteSkill("shared-agent").ok, false, "~/.agents/skills 技能不可删除");

  // H3: 旧无-path 禁用块经 UI 启用可成功解锁；带-path 禁用块经组件重启用可恢复；path-only 禁用块准确显示为 off
  const legacyDir = path.join(CFG.home, ".codex", "skills", "legacy-no-path");
  const compSkDir = path.join(CFG.home, ".codex", "skills", "comp-path-sk");
  const pathOnlyDir = path.join(CFG.home, ".agents", "skills", "path-only-sk");
  for (const [d, nm] of [[legacyDir, "legacy-no-path"], [compSkDir, "comp-path-sk"], [pathOnlyDir, "path-only-sk"]]) {
    fs.mkdirSync(d, { recursive: true });
    fs.writeFileSync(path.join(d, "SKILL.md"), `---\nname: ${nm}\ndescription: test\n---\nbody\n`);
  }
  const compReal = fs.realpathSync(compSkDir);
  const pathOnlyReal = fs.realpathSync(pathOnlyDir);
  fs.appendFileSync(cfgFile, "\n" + [
    "[[skills.config]]",
    'name = "legacy-no-path"',
    "enabled = false",
    "",
    "[[skills.config]]",
    `path = ${JSON.stringify(compReal)}`,
    'name = "comp-path-sk"',
    "enabled = false",
    "",
    "[[skills.config]]",
    `path = ${JSON.stringify(pathOnlyReal)}`,
    "enabled = false",
    "",
  ].join("\n"));
  const beforeH3 = _extForTest.listSkills();
  assert.equal(beforeH3.find((s) => s.dir === "legacy-no-path")?.mode, "off");
  assert.equal(beforeH3.find((s) => s.dir === "comp-path-sk")?.mode, "off");
  assert.equal(beforeH3.find((s) => s.dir === "path-only-sk")?.mode, "off", "H3: path-only 禁用条目必须准确显示为 off");

  // 1) UI 启用旧无-path 禁用块：不得锁死
  const unlockLegacy = await _extForTest.setSkillMode("legacy-no-path", "on");
  assert.equal(unlockLegacy.ok, true, JSON.stringify(unlockLegacy));
  assert.equal(_extForTest.listSkills().find((s) => s.dir === "legacy-no-path")?.mode, "on", "H3: 旧无-path 禁用块必须可解锁");

  // 2) 组件恢复带-path 禁用块
  const { codexToggleComponentSkill } = await import("../gw/codex-ext-ops.mjs");
  assert.equal(codexToggleComponentSkill("comp-path-sk", true).ok, true);
  assert.equal(_extForTest.listSkills().find((s) => s.dir === "comp-path-sk")?.mode, "on", "H3: 组件启用必须解除带-path 禁用块");

  // 3) UI 解锁 path-only 禁用块
  const unlockPathOnly = await _extForTest.setSkillMode("path-only-sk", "on");
  assert.equal(unlockPathOnly.ok, true, JSON.stringify(unlockPathOnly));
  assert.equal(_extForTest.listSkills().find((s) => s.dir === "path-only-sk")?.mode, "on", "H3: path-only 禁用块必须可解锁");

  // M3 + L2: 遗留 type: "sse" 编辑回显归为 "http"（不误判为 stdio），缺失项带 notFound: true
  const offSse = extOff();
  offSse.mcp["legacy-sse"] = { type: "sse", url: "https://legacy-sse.example/sse" };
  saveExtOff(offSse);
  const gotSse = await getMcp({ name: "legacy-sse" });
  assert.equal(gotSse.ok, true);
  assert.equal(gotSse.transport, "http", "M3: 遗留 sse 必须归为 http 而非 stdio");
  const gotMissing = await getMcp({ name: "nonexistent-mcp" });
  assert.equal(gotMissing.ok, false);
  assert.equal(gotMissing.notFound, true, "L2: 不存在的 MCP 必须显式返回 notFound: true");
});

// ── 3. runtime-assets.mjs：publishToolSnapshot 动态覆盖已装与停用的可选组件和模块 ──
test("runtime-assets.mjs: publishToolSnapshot 准确列出已装组件与停用组件", async (t) => {
  fs.mkdirSync(COMP_DIR, { recursive: true });
  const dkBase = devkitIdentity()?.sha256;
  const okFile = path.join(COMP_DIR, "test-playwright.json");
  const offFile = path.join(COMP_DIR, "test-git-lfs.json");
  fs.writeFileSync(okFile, JSON.stringify({ id: "test-playwright", version: "1.2.3", state: "ok", bin: ["playwright-cli"], ...(dkBase ? { base: dkBase } : {}) }));
  fs.writeFileSync(offFile, JSON.stringify({ id: "test-git-lfs", version: "3.5.0", state: "ok", bin: ["git-lfs"], ...(dkBase ? { base: dkBase } : {}) }));
  const rOff = await _extForTest.setOff("comp", "test-git-lfs", false);
  assert.equal(rOff.ok, true, JSON.stringify(rOff));
  const snapOut = path.join(CFG.home, ".codnexture", "tool-snapshot-test.json");
  t.after(() => {
    fs.rmSync(okFile, { force: true });
    fs.rmSync(offFile, { force: true });
    fs.rmSync(snapOut, { force: true });
    const o = extOff();
    o.comp = o.comp.filter((x) => x !== "test-git-lfs");
    saveExtOff(o);
  });

  const pub = publishToolSnapshot({ engine: "codex", outPath: snapOut });
  assert.equal(pub.ok, true, JSON.stringify(pub));
  const snap = JSON.parse(fs.readFileSync(snapOut, "utf8"));
  assert.equal(snap.components?.["test-playwright"]?.state, "installed");
  assert.equal(snap.components?.["test-git-lfs"]?.state, "disabled");
  assert.equal(snap.commands?.["playwright-cli"]?.providers?.find((p) => p.id === "test-playwright")?.state, "installed");
  assert.equal(snap.commands?.["git-lfs"]?.providers?.find((p) => p.id === "test-git-lfs")?.state, "disabled");
});

// ── 4. projects.mjs：Codex 读取 .codex/config.toml MCP、AGENTS.override.md 与 .codex/* ──
test("projects.mjs: Codex 下读取 .codex/config.toml MCP（含 .mcp.json 兜底）与 AGENTS/规则文件且拒绝软链", async (t) => {
  withCodexPorts(t);
  const projDir = fs.mkdtempSync(path.join(CFG.workspace, "codex-proj-"));
  const outsideSecret = path.join(os.tmpdir(), `outside-secret-${Date.now()}.txt`);
  fs.writeFileSync(outsideSecret, "TOP-SECRET");
  fs.mkdirSync(path.join(projDir, ".codex", "rules"), { recursive: true });
  fs.writeFileSync(path.join(projDir, ".codex", "config.toml"), [
    "[mcp_servers.proj_toml]",
    'command = "node"',
    'args = ["server.js"]',
  ].join("\n"));
  fs.writeFileSync(path.join(projDir, ".mcp.json"), JSON.stringify({
    mcpServers: { proj_json: { command: "python3", args: ["mcp.py"] } },
  }));
  fs.writeFileSync(path.join(projDir, "AGENTS.md"), "# Main Agents\n");
  fs.writeFileSync(path.join(projDir, "AGENTS.override.md"), "# Override Agents\n");
  fs.writeFileSync(path.join(projDir, ".codex", "rules", "safe.rules"), 'allow = ["ls"]\n');
  fs.symlinkSync(outsideSecret, path.join(projDir, ".codex", "evil.toml"));

  const { srv, req } = await serveRoute(routeProjects);
  let pid = "";
  t.after(async () => {
    if (pid) await req("DELETE", `/api/projects/${pid}`).catch(() => {});
    srv.close();
    fs.rmSync(projDir, { recursive: true, force: true });
    fs.rmSync(outsideSecret, { force: true });
  });

  const created = await req("POST", "/api/projects", { name: "CodexProj", mode: "dir", path: projDir });
  assert.equal(created.status, 200, JSON.stringify(created.body));
  pid = created.body.project.id;

  // GET /api/projects/:id 返回 .codex/config.toml + .mcp.json 合并 MCP
  const detail = await req("GET", `/api/projects/${pid}`);
  assert.equal(detail.status, 200);
  const mcps = detail.body.mcp;
  assert.ok(Array.isArray(mcps));
  assert.ok(mcps.includes("proj_toml"), "应读出 .codex/config.toml 的 MCP: " + JSON.stringify(mcps));
  assert.ok(mcps.includes("proj_json"), "应保留 .mcp.json 兜底 MCP: " + JSON.stringify(mcps));

  // GET /api/projects/:id/memory 列出 AGENTS.override.md / AGENTS.md / .codex/* 且过滤软链
  const memList = await req("GET", `/api/projects/${pid}/memory`);
  assert.equal(memList.status, 200);
  const names = memList.body.files.map((f) => f.name);
  assert.ok(names.includes("AGENTS.override.md"));
  assert.ok(names.includes("AGENTS.md"));
  assert.ok(names.includes(".codex/config.toml"));
  assert.ok(names.includes(".codex/rules/safe.rules"));
  assert.ok(!names.includes(".codex/evil.toml"), "软链不得出现在项目记忆列表");

  const readOv = await req("GET", `/api/projects/${pid}/memory?file=${encodeURIComponent("AGENTS.override.md")}`);
  assert.equal(readOv.status, 200);
  assert.match(readOv.body.text, /Override Agents/);

  const readRule = await req("GET", `/api/projects/${pid}/memory?file=${encodeURIComponent(".codex/rules/safe.rules")}`);
  assert.equal(readRule.status, 200);
  assert.match(readRule.body.text, /allow = \["ls"\]/);

  const readEvil = await req("GET", `/api/projects/${pid}/memory?file=${encodeURIComponent(".codex/evil.toml")}`);
  assert.equal(readEvil.status, 403);

  const readTrav = await req("GET", `/api/projects/${pid}/memory?file=${encodeURIComponent("../outside")}`);
  assert.ok([400, 403].includes(readTrav.status), "路径遍历应被拒绝: " + readTrav.status);

  // GET /api/projects/:id/instr 返回 AGENTS.md 及 overrideText
  const instr = await req("GET", `/api/projects/${pid}/instr`);
  assert.equal(instr.status, 200);
  assert.equal(instr.body.exists, true);
  assert.match(instr.body.text, /Main Agents/);
  assert.equal(instr.body.overrideExists, true);
  assert.match(instr.body.overrideText, /Override Agents/);
});

// ── 5. tasks.mjs：Codex 读写 ~/.codex/tasks，AGY 读写 ~/.claude/tasks ──────────
test("tasks.mjs: Codex 引擎使用 ~/.codex/tasks，AGY 引擎保持 ~/.claude/tasks", (t) => {
  const sid = "task-engine-split-test";
  t.after(() => {
    fs.rmSync(path.join(CFG.home, ".codex", "tasks", sid), { recursive: true, force: true });
    fs.rmSync(path.join(CFG.home, ".claude", "tasks", sid), { recursive: true, force: true });
  });

  // Codex 模式
  withCodexPorts(t);
  assert.equal(tasksDir(), path.join(CFG.home, ".codex", "tasks"));
  const wr = writeTasks(sid, [{ id: "1", subject: "Codex task", status: "in_progress" }]);
  assert.equal(wr, true);
  assert.ok(fs.existsSync(path.join(CFG.home, ".codex", "tasks", sid, "1.json")));
  assert.equal(fs.existsSync(path.join(CFG.home, ".claude", "tasks", sid, "1.json")), false);
  assert.equal(tasksOf(sid)[0]?.subject, "Codex task");

  // 切回 AGY 模式
  bindEnginePorts(null);
  assert.equal(tasksDir(), path.join(CFG.home, ".claude", "tasks"));
  const wrAgy = writeTasks(sid, [{ id: "1", subject: "AGY task", status: "pending" }]);
  assert.equal(wrAgy, true);
  assert.ok(fs.existsSync(path.join(CFG.home, ".claude", "tasks", sid, "1.json")));
  assert.equal(tasksOf(sid)[0]?.subject, "AGY task");
});

// ── 6. claude.mjs：reapOrphans 识别 codex app-server、安全模式联动、termKeyFile ──
test("claude.mjs: reapOrphans 识别孤儿 codex app-server，safe-mode 联动分片，termKeyFile 支持 Codex API Key", async (t) => {
  // 6a. reapOrphans：仅杀掉孤儿（ppid=1 且原网关已死）codex app-server
  const fakeProc = fs.mkdtempSync(path.join(os.tmpdir(), "fake-proc-"));
  const makeProc = (pid, ppid, cmdline, environ) => {
    const dir = path.join(fakeProc, String(pid));
    fs.mkdirSync(dir, { recursive: true });
    fs.writeFileSync(path.join(dir, "stat"), `${pid} (codex) S ${ppid} 1 1 0 -1 0 0 0 0 0 0 0 0 20 0 1 0 100 0 0`);
    fs.writeFileSync(path.join(dir, "cmdline"), cmdline);
    fs.writeFileSync(path.join(dir, "environ"), environ);
  };
  makeProc(91001, 1, "codex\0app-server\0--listen\0stdio://\0", "CCAPP_GW_PID=999999999\0HOME=/tmp\0");
  makeProc(91002, 1, "codex\0app-server\0", `CCAPP_GW_PID=${process.pid}\0`);
  makeProc(91003, 4321, "codex\0app-server\0", "CCAPP_GW_PID=999999999\0");
  makeProc(91004, 1, "/system/bin/sleep\x0060\x00", "FOO=bar\x00");

  const killed = [];
  t.after(() => fs.rmSync(fakeProc, { recursive: true, force: true }));
  const reaped = reapOrphans({
    procDir: fakeProc,
    uid: process.getuid(),
    killFn: (pid, sig) => killed.push([pid, sig]),
    force: true,
  });
  assert.equal(reaped.length, 1);
  assert.equal(reaped[0][0], 91001);
  assert.ok(killed.some(([pid, sig]) => Math.abs(pid) === 91001 && (sig === "SIGKILL" || sig === "SIGTERM")), JSON.stringify(killed));
  assert.ok(killed.every(([pid]) => Math.abs(pid) === 91001), "不得误杀存活网关或非孤儿进程: " + JSON.stringify(killed));

  // 6b. POST /api/safe-mode 通知 poolPort().applySafeMode
  const safeCalls = [];
  withCodexPorts(t, {
    poolOverrides: { applySafeMode: (on) => safeCalls.push(on) },
  });
  const { srv, req } = await serveRoute(routeClaude);
  t.after(() => srv.close());
  const onRes = await req("POST", "/api/safe-mode", { on: true });
  assert.equal(onRes.status, 200);
  const offRes = await req("POST", "/api/safe-mode", { on: false });
  assert.equal(offRes.status, 200);
  assert.deepEqual(safeCalls, [true, false]);

  // 6c. termKeyFile 支持 Codex API Key（含 api-providers.json 兜底）且 AGY 下仍拒绝 OpenAI key
  const codexProvider = { id: "codex-custom", protocol: "openai", auth: "apikey", apiKey: "sk-codex-direct-key" };
  assert.equal(isCodexApiKey(codexProvider, codexProvider.apiKey), true);
  const kf = termKeyFile(codexProvider);
  assert.ok(kf && fs.existsSync(kf), "Codex API Key 模式应生成受控密钥文件");
  assert.equal(fs.readFileSync(kf, "utf8"), "sk-codex-direct-key");
  assert.equal(fs.statSync(kf).mode & 0o777, 0o600);

  // api-providers.json 兜底读取
  const apiProvPath = path.join(CFG.home, ".codex", "api-providers.json");
  fs.mkdirSync(path.dirname(apiProvPath), { recursive: true });
  fs.writeFileSync(apiProvPath, JSON.stringify({ providers: { "codex-file-prov": { apiKey: "sk-codex-from-file" } } }));
  t.after(() => fs.rmSync(apiProvPath, { force: true }));
  const kfFile = termKeyFile({ id: "codex-file-prov", protocol: "openai", auth: "apikey" });
  assert.ok(kfFile && fs.existsSync(kfFile));
  assert.equal(fs.readFileSync(kfFile, "utf8"), "sk-codex-from-file");

  // AGY 模式下不得将 openai protocol 密钥写入 GEMINI_API_KEY 密钥文件
  bindEnginePorts(null);
  assert.equal(termKeyFile({ id: "openai-custom", protocol: "openai", auth: "apikey", apiKey: "sk-must-not-leak" }), "");
});

// ── 8. terminal.mjs：Codex 隧道代理注入与 login=true 环境清洗 ───────────────────
test("terminal.mjs: Codex 终端自动拉起隧道注入代理，login=true 剥离 OPENAI_*/CODEX_* 并保留 CODEX_HOME", async (t) => {
  let tunnelEnsured = 0;
  const proxyUrl = "http://codex:tok123@127.0.0.1:43210";
  withCodexPorts(t, {
    proxyOverrides: {
      ensureTunnel: async () => { tunnelEnsured += 1; return { proxyUrl }; },
      tunnelEnv: (tun) => ({
        HTTPS_PROXY: tun.proxyUrl,
        HTTP_PROXY: tun.proxyUrl,
        https_proxy: tun.proxyUrl,
        http_proxy: tun.proxyUrl,
        NO_PROXY: "127.0.0.1,localhost,::1",
        no_proxy: "127.0.0.1,localhost,::1",
      }),
    },
  });

  const normalEnv = await buildTermSpawnEnv({
    login: false,
    baseEnv: {
      PATH: "/usr/bin",
      OPENAI_API_KEY: "sk-keep-in-normal-term",
      CODEX_HOME: "/tmp/my-codex-home",
    },
  });
  assert.equal(tunnelEnsured, 1);
  assert.equal(normalEnv.HTTPS_PROXY, proxyUrl);
  assert.equal(normalEnv.ALL_PROXY, proxyUrl);
  assert.equal(normalEnv.NO_PROXY, "127.0.0.1,localhost,::1");
  assert.equal(normalEnv.OPENAI_API_KEY, "sk-keep-in-normal-term");

  const loginEnv = await buildTermSpawnEnv({
    login: true,
    baseEnv: {
      PATH: "/usr/bin",
      OPENAI_API_KEY: "sk-stale-openai",
      OPENAI_BASE_URL: "https://relay.invalid/v1",
      CODEX_API_KEY: "sk-stale-codex",
      CODEX_BASE_URL: "https://relay.invalid",
      CODEX_HOME: "/tmp/my-codex-home",
      CCAPP_KEY_FILE: "/tmp/keyfile",
      ANTHROPIC_API_KEY: "sk-ant",
    },
  });
  assert.equal(tunnelEnsured, 2);
  assert.equal(loginEnv.HTTPS_PROXY, proxyUrl, "login 终端仍需隧道代理解决 musl DNS");
  assert.equal(loginEnv.ALL_PROXY, proxyUrl);
  assert.equal(loginEnv.NO_PROXY, "127.0.0.1,localhost,::1");
  assert.equal(loginEnv.OPENAI_API_KEY, undefined);
  assert.equal(loginEnv.OPENAI_BASE_URL, undefined);
  assert.equal(loginEnv.CODEX_API_KEY, undefined);
  assert.equal(loginEnv.CODEX_BASE_URL, undefined);
  assert.equal(loginEnv.CCAPP_KEY_FILE, undefined);
  assert.equal(loginEnv.ANTHROPIC_API_KEY, undefined);
  assert.equal(loginEnv.CODEX_HOME, "/tmp/my-codex-home", "login 终端应保留 CODEX_HOME");
});

// ── 9. storage.mjs：.codex/log 清理放行、usage 状态保护、.codnexture/shards 与共享路径 ──
test("storage.mjs: 放行 .codex/log 与 .codnexture/shards 清理，保护 auth.json 与 codex-usage 状态，无硬编码 /sdcard/hachineo", async (t) => {
  withCodexPorts(t);
  const oldMs = Date.now() - 40 * 86400e3;
  const oldDate = new Date(oldMs);

  const codexLogDir = path.join(CFG.home, ".codex", "log");
  const oldLog = path.join(codexLogDir, "old.log");
  const authJson = path.join(CFG.home, ".codex", "auth.json");
  const shardDir = path.join(CFG.home, ".codnexture", "shards", "shard-stale");
  const shardFile = path.join(shardDir, "state.db");
  const codexBin = path.join(CFG.home, ".codnexture", "bin", "codex");
  const usageState = path.join(CFG.home, ".cache", "ccapp-codex-usage-state.json");

  fs.mkdirSync(codexLogDir, { recursive: true });
  fs.mkdirSync(shardDir, { recursive: true });
  fs.mkdirSync(path.dirname(codexBin), { recursive: true });
  fs.mkdirSync(path.dirname(usageState), { recursive: true });
  fs.writeFileSync(oldLog, "x".repeat(2048));
  fs.writeFileSync(authJson, '{"tokens":{}}');
  fs.writeFileSync(shardFile, "y".repeat(4096));
  fs.writeFileSync(codexBin, "binary");
  fs.writeFileSync(usageState, '{"version":1}');
  fs.utimesSync(oldLog, oldDate, oldDate);
  fs.utimesSync(shardFile, oldDate, oldDate);
  fs.utimesSync(shardDir, oldDate, oldDate);

  const prevShared = process.env.CCAPP_SHARED;
  delete process.env.CCAPP_SHARED;
  t.after(() => {
    if (prevShared === undefined) delete process.env.CCAPP_SHARED;
    else process.env.CCAPP_SHARED = prevShared;
    fs.rmSync(path.join(CFG.home, ".codex"), { recursive: true, force: true });
    fs.rmSync(path.join(CFG.home, ".codnexture"), { recursive: true, force: true });
    fs.rmSync(usageState, { force: true });
    fs.rmSync(path.join(CFG.home, "ccapp-storage.json"), { force: true });
  });

  // 保护验证：核心文件不可删
  const rAuth = await rmCheckedAsync(authJson, [path.join(CFG.home, ".codex")]);
  assert.equal(rAuth.ok, false);
  assert.equal(rAuth.why, "protected");
  const rUsage = await rmCheckedAsync(usageState, [path.join(CFG.home, ".cache")]);
  assert.equal(rUsage.ok, false);
  assert.equal(rUsage.why, "protected");
  const rBin = await rmCheckedAsync(codexBin, [path.join(CFG.home, ".codnexture")]);
  assert.equal(rBin.ok, false);
  assert.equal(rBin.why, "protected");

  // 清理 junk：旧 .codex/log 与旧 .codnexture/shards 被真正清理（不被 NEVER 拦下）
  const rec = await cleanStorage(["junk"]);
  assert.equal(rec.skipped, 0, "旧日志与旧分片不得被 NEVER 拦截为 skipped");
  assert.ok(rec.n >= 2);
  assert.equal(fs.existsSync(oldLog), false);
  assert.equal(fs.existsSync(shardDir), false);
  assert.equal(fs.existsSync(authJson), true);
  assert.equal(fs.existsSync(codexBin), true);
  assert.equal(fs.existsSync(usageState), true);

  // scanStorage 共享路径按引擎推导，不再硬编码 /sdcard/hachineo
  const scan = await scanStorage();
  assert.equal(scan.programs.sharedPath, "/sdcard/codnexture");
  const storageSrc = fs.readFileSync(new URL("../gw/storage.mjs", import.meta.url), "utf8");
  assert.ok(!storageSrc.includes('"/sdcard/hachineo"'), "storage.mjs 不得残留硬编码 /sdcard/hachineo");
});

// ── 10. devside.mjs & ccverified.mjs：.gh-proxy 加速、跳过 verifiedInfo、全限定 Activity ──
test("devside.mjs & ccverified.mjs: Codex manifest 走 .gh-proxy 兜底、跳过 AGY verifiedInfo、修复 MainActivity 组件名", async (t) => {
  withCodexPorts(t);
  _devsideForTest.clearVersionCache();

  // .gh-proxy 关闭时仅直连；开启时追加 gh-proxy.com 备用地址
  setGhProxyPreference(false, { syncMarker: true });
  assert.equal(_devsideForTest.codexManifestUrls().length, 1);
  setGhProxyPreference(true, { syncMarker: true });
  const urls = _devsideForTest.codexManifestUrls();
  assert.equal(urls.length, 2);
  assert.match(urls[1], /^https:\/\/gh-proxy\.com\/github\.com\//);

  const crypto = await import("node:crypto");
  const { canonicalManifestPayload } = await import("../gw/install-codex.mjs");
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ed25519");
  const pubPem = publicKey.export({ type: "spki", format: "pem" });
  const manifestBody = {
    version: "rust-v0.180.0",
    codex_version: "codex-cli 0.180.0",
    asset: "codex-aarch64-unknown-linux-musl.zst",
    sha256Zst: "a".repeat(64),
    sha256Bin: "b".repeat(64),
    sizeZst: 1024,
  };
  const validSig = crypto.sign(null, canonicalManifestPayload(manifestBody), privateKey).toString("base64");
  const seenPaths = [];
  const mockManifestSrv = http.createServer((req, res) => {
    seenPaths.push(req.url);
    if (req.url === "/direct/manifest.json") {
      res.writeHead(503, { connection: "close" });
      res.end("blocked");
      return;
    }
    if (req.url === "/gh-proxy/manifest.json") {
      res.writeHead(200, { "content-type": "application/json", connection: "close" });
      res.end(JSON.stringify({ ...manifestBody, signature: validSig }));
      return;
    }
    res.writeHead(404, { connection: "close" });
    res.end("not found");
  });
  await new Promise((r) => mockManifestSrv.listen(0, "127.0.0.1", r));
  const mBase = `http://127.0.0.1:${mockManifestSrv.address().port}`;
  _devsideForTest.setCodexOptsOverride({
    urls: [`${mBase}/direct/manifest.json`, `${mBase}/gh-proxy/manifest.json`],
    fetchOpts: { allowLoopback: true, publicKeyPem: pubPem, requireSignature: true },
  });
  const origFetch = globalThis.fetch;
  const seenFetchUrls = [];
  globalThis.fetch = async (url, init) => {
    const s = String(url);
    if (s.startsWith("http://127.0.0.1:")) return origFetch(url, init);
    seenFetchUrls.push(s);
    throw new Error("unexpected fetch: " + s);
  };
  t.after(async () => {
    globalThis.fetch = origFetch;
    _devsideForTest.setCodexOptsOverride(null);
    setGhProxyPreference(false, { syncMarker: true });
    _devsideForTest.clearVersionCache();
    mockManifestSrv.closeAllConnections?.();
    await new Promise((r) => mockManifestSrv.close(r));
  });

  const { srv, req } = await serveRoute(routeDevside);
  t.after(() => srv.close());
  const verRes = await req("GET", "/api/claude/versions?refresh=1");
  assert.equal(verRes.status, 200);
  assert.equal(verRes.body.ok, true);
  assert.equal(verRes.body.latest, "0.180.0");
  assert.deepEqual(seenPaths, ["/direct/manifest.json", "/gh-proxy/manifest.json"], "直连失败后应走备用代理源并验签");
  assert.equal("verified" in verRes.body, false, "Codex 下不得合并 AGY verifiedInfo");
  assert.equal("bad" in verRes.body, false);

  // ccverified.mjs 在 Codex 下短路不发网、不启定时器
  const beforeCount = seenFetchUrls.length;
  await refreshVerified(true);
  const vi = await verifiedInfo("zh");
  assert.deepEqual(vi, { verified: {}, bad: {}, verifiedError: "" });
  assert.equal(startCcVerified({ force: true }), false);
  assert.equal(seenFetchUrls.length, beforeCount, "ccverified 在 Codex 下不得发起网络请求");

  // toFront 使用显式全限定组件名 ${pkg}/ha.chi.neo.MainActivity
  const devSrc = fs.readFileSync(new URL("../gw/devside.mjs", import.meta.url), "utf8");
  assert.match(devSrc, /\$\{pkg\}\/ha\.chi\.neo\.MainActivity/);
  assert.doesNotMatch(devSrc, /\$\{pkg\}\/\.MainActivity/);
});

// ── 11. notices.mjs：按 app / engine 过滤公告 ──────────────────────────────────
test("notices.mjs: 按 app / engine 过滤公告，未限定公告双端均可见", (t) => {
  _noticesForTest.setData({
    notices: [
      { id: "n-all", title: "All", body: "Common" },
      { id: "n-agy", engine: "agy", title: "AGY", body: "Only AGY" },
      { id: "n-hachineo", app: "hachineo", title: "HN", body: "Only HachiNeo" },
      { id: "n-codex", engine: "codex", title: "Codex", body: "Only Codex" },
      { id: "n-codnexture", apps: ["codnexture"], title: "CN", body: "Only Codnexture" },
    ],
  });
  t.after(() => _noticesForTest.setData(null));

  withCodexPorts(t);
  const codexIds = _noticesForTest.active("zh").map((x) => x.id);
  assert.deepEqual(codexIds, ["n-all", "n-codex", "n-codnexture"]);

  bindEnginePorts(null);
  const agyIds = _noticesForTest.active("zh").map((x) => x.id);
  assert.deepEqual(agyIds, ["n-all", "n-agy", "n-hachineo"]);
});

// ── 12. feedback.mjs：按引擎区分 ISSUE_REPO 与标题前缀 ─────────────────────────
test("feedback.mjs: Codex 下指向 codnexture 仓库与 [Codnexture] 前缀，AGY 保持 hachineo 与 [HachiNeo]", async (t) => {
  const { srv, req } = await serveRoute(routeFeedback);
  t.after(() => srv.close());

  withCodexPorts(t);
  const rCodex = await req("GET", "/api/issue-draft");
  assert.equal(rCodex.status, 200);
  assert.ok(rCodex.body.title.startsWith("[Codnexture] "), "Codex 标题前缀: " + rCodex.body.title);
  assert.ok(rCodex.body.url.startsWith("https://github.com/chenshi723/codnexture/issues/new?"), rCodex.body.url);
  assert.match(rCodex.body.body, /\| Engine \| codex \|/);
  assert.match(rCodex.body.body, /Filled in by Codnexture/);

  bindEnginePorts(null);
  const rAgy = await req("GET", "/api/issue-draft");
  assert.equal(rAgy.status, 200);
  assert.ok(rAgy.body.title.startsWith("[HachiNeo] "), "AGY 标题前缀: " + rAgy.body.title);
  assert.ok(rAgy.body.url.startsWith("https://github.com/chenshi723/hachineo/issues/new?"), rAgy.body.url);
  assert.match(rAgy.body.body, /\| Engine \| agy \|/);
  assert.match(rAgy.body.body, /Filled in by HachiNeo/);
});

test("Audit3 P0-4 & P2-6: ext-cli 引号感知剥离、headers 子表替换、孤儿副表停用清理、空 extOff 拒写与含方括号表头保护", async (t) => {
  const codexDir = path.join(CFG.home, ".codex");
  const cfgFile = path.join(codexDir, "config.toml");
  fs.mkdirSync(codexDir, { recursive: true });
  withCodexPorts(t, {
    poolOverrides: {
      reloadMcpServers: async () => ({ ok: true, reloaded: 0, results: [], errors: [] }),
    },
  });
  t.after(() => {
    fs.rmSync(codexDir, { recursive: true, force: true });
    const o = extOff();
    o.mcp = {};
    saveExtOff(o);
  });

  // 1. Quote-aware stripManagedTomlLines + headers subtable replacement + [projects.".../app[1]"] protection
  fs.writeFileSync(cfgFile, [
    "[mcp_servers.qtest]",
    'command = "npx"',
    'args = ["[not-open", "ok"]',
    "startup_timeout_sec = 55",
    "",
    "[mcp_servers.qtest.headers]",
    'X-Old = "1"',
    "",
    '[projects."/data/user/0/ha.chi.neo/files/home/workspace/app[1]"]',
    'trust_level = "trusted"',
    "",
    "[mcp_servers.orphan_only.env_http_headers]",
    'X-Orphan = "ENV_O"',
    "",
  ].join("\n"));

  const ed = await editMcp({
    origName: "qtest",
    name: "qtest",
    transport: "http",
    target: "https://mcp.example/v2",
    headers: ["X-New: 2"],
  });
  assert.equal(ed.ok, true, JSON.stringify(ed));
  const afterEdit = fs.readFileSync(cfgFile, "utf8");
  assert.ok(afterEdit.includes("startup_timeout_sec = 55"), "quoted '[' in args must NOT eat subsequent lines");
  assert.doesNotMatch(afterEdit, /\[mcp_servers\.qtest\.headers\]/, "legacy headers subtable must be stripped on edit");
  assert.match(afterEdit, /\[mcp_servers\.qtest\.http_headers\]\nX-Old = "1"\nX-New = "2"/);
  assert.ok(afterEdit.includes('[projects."/data/user/0/ha.chi.neo/files/home/workspace/app[1]"]'), "bracketed project header must survive");

  // 2. disableMcp cleanly removes orphan-subtable-only entries instead of failing
  const disOrphan = await _extForTest.disableMcp("orphan_only");
  assert.equal(disOrphan.ok, true, JSON.stringify(disOrphan));
  const afterOrphan = fs.readFileSync(cfgFile, "utf8");
  assert.doesNotMatch(afterOrphan, /orphan_only/);
  assert.ok(afterOrphan.includes('[projects."/data/user/0/ha.chi.neo/files/home/workspace/app[1]"]'));

  // 3. enableMcp MUST NOT write empty entry from corrupted extOff().mcp
  const off = extOff();
  off.mcp["broken-empty"] = { transport: "stdio" };
  saveExtOff(off);
  const enBroken = await _extForTest.enableMcp("broken-empty");
  assert.equal(enBroken.ok, false, "enableMcp must reject empty entry with neither url nor command");
  assert.doesNotMatch(fs.readFileSync(cfgFile, "utf8"), /broken-empty/);

  // 4. P1 #5: Transport-switch cleanup (http->stdio & stdio->http), explicit cwd/bearerTokenEnvVar overwrite, orphan listMcp filter, & P2 #13 multiline array header guard
  fs.writeFileSync(cfgFile, [
    "[mcp_servers.sw]",
    'url = "https://mcp.example/sse"',
    'bearer_token_env_var = "OLD_TOK"',
    "enabled = true",
    "startup_timeout_sec = 30",
    "[mcp_servers.sw.env_http_headers]",
    'Authorization = "OLD_HDR_ENV"',
    "[mcp_servers.sw.oauth]",
    'client_id = "cid-old"',
    "",
    "[mcp_servers.orphan_sub.env_http_headers]",
    'X-Only = "ENV_ONLY"',
    "",
    "[mcp_servers.arr_hdr]",
    'command = "node"',
    "args = [",
    '  "[x]",',
    '  ["nested"],',
    '  "srv.js"',
    "]",
    "startup_timeout_sec = 42",
    "",
  ].join("\n"));

  // listMcp must filter out orphan_sub (no url/command)
  const listed0 = await listMcp();
  assert.equal(listed0.some((m) => m.name === "orphan_sub"), false, "listMcp must hide orphan subtable-only entries");
  assert.equal(listed0.some((m) => m.name === "sw"), true);

  // P2 #13: multiline array containing ["nested"] must NOT split [mcp_servers.arr_hdr]
  const parsedArr = parseCodexMcpFromToml(fs.readFileSync(cfgFile, "utf8"));
  const arrMcp = parsedArr.find((m) => m.name === "arr_hdr");
  assert.ok(arrMcp, "arr_hdr parsed cleanly");
  assert.equal(arrMcp.startupTimeoutSec, 42, "keys after multiline array with bracketed line must remain in same section");

  // http -> stdio must strip bearer_token_env_var, env_http_headers, oauth and set cwd cleanly
  const toStdio = await editMcp({
    name: "sw",
    transport: "stdio",
    target: "node local.js",
    cwd: "/ws/a",
    env: ["FOO=1"],
  });
  assert.equal(toStdio.ok, true, JSON.stringify(toStdio));
  const afterStdio = fs.readFileSync(cfgFile, "utf8");
  assert.doesNotMatch(afterStdio, /bearer_token_env_var/);
  assert.doesNotMatch(afterStdio, /\[mcp_servers\.sw\.env_http_headers\]/);
  assert.doesNotMatch(afterStdio, /\[mcp_servers\.sw\.oauth\]/);
  assert.match(afterStdio, /cwd = "\/ws\/a"/);
  assert.match(afterStdio, /startup_timeout_sec = 30/);

  // Explicit cwd edit overwrites old cwd cleanly without duplicate key
  const updCwd = await editMcp({ name: "sw", transport: "stdio", target: "node local.js", cwd: "/ws/b" });
  assert.equal(updCwd.ok, true, JSON.stringify(updCwd));
  const afterCwd = fs.readFileSync(cfgFile, "utf8");
  assert.equal((afterCwd.match(/^\s*cwd\s*=/gm) || []).length, 1);
  assert.match(afterCwd, /cwd = "\/ws\/b"/);

  // Add env_vars manually then switch stdio -> http: must strip cwd, env_vars, env subtable
  fs.writeFileSync(cfgFile, afterCwd.replace('cwd = "/ws/b"', 'cwd = "/ws/b"\nenv_vars = ["HOME"]'));
  const toHttp = await editMcp({
    name: "sw",
    transport: "http",
    target: "https://mcp.example/v3",
    bearerTokenEnvVar: "NEW_TOK",
    headers: ["X-H: 1"],
  });
  assert.equal(toHttp.ok, true, JSON.stringify(toHttp));
  const afterHttp = fs.readFileSync(cfgFile, "utf8");
  assert.doesNotMatch(afterHttp, /^\s*cwd\s*=/m);
  assert.doesNotMatch(afterHttp, /^\s*env_vars\s*=/m);
  assert.doesNotMatch(afterHttp, /\[mcp_servers\.sw\.env\]/);
  assert.match(afterHttp, /bearer_token_env_var = "NEW_TOK"/);

  // Explicit bearerTokenEnvVar edit overwrites old value cleanly
  const updTok = await editMcp({
    name: "sw",
    transport: "http",
    target: "https://mcp.example/v3",
    bearerTokenEnvVar: "ROTATED_TOK",
  });
  assert.equal(updTok.ok, true, JSON.stringify(updTok));
  const afterTok = fs.readFileSync(cfgFile, "utf8");
  assert.equal((afterTok.match(/^\s*bearer_token_env_var\s*=/gm) || []).length, 1);
  assert.match(afterTok, /bearer_token_env_var = "ROTATED_TOK"/);
});
