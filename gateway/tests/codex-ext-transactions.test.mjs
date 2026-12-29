// Codex 扩展跨资源事务、复合修订号、瞬态错误区分、软链技能一致性与权限别名回归测试（H03/H07/H08/M04/M05/M06/M07）
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { CFG, PREFIX } from "../gw/config.mjs";
import { NEXT } from "../gw/http.mjs";
import { bindEnginePorts, isEnginePortsBound } from "../gw/engine-port.mjs";
import { CODEX_ENGINE_PORTS } from "../gw/engine-codex-adapter.mjs";
import { COMP_DIR, _compForTest, compRemove } from "../gw/components.mjs";
import { readCompRecordFileStrict } from "../gw/comp-store.mjs";
import { _extForTest, routeExtensions } from "../gw/extensions.mjs";
import { extOff, saveExtOff, EXT_OFF_FILE } from "../gw/extoff.mjs";
import { isCodexToolDisallowed, matchCodexToolRule } from "../gw/codex-turn-approval-payload.mjs";

const H = (...r) => path.join(CFG.home, ...r);
const put = (fp, text) => { fs.mkdirSync(path.dirname(fp), { recursive: true }); fs.writeFileSync(fp, text); };

function withCodexPorts(t) {
  if (isEnginePortsBound()) bindEnginePorts(null);
  bindEnginePorts(CODEX_ENGINE_PORTS);
  t.after(() => { bindEnginePorts(null); });
}

async function serveExt() {
  const srv = http.createServer(async (req, res) => {
    try {
      const u = new URL(req.url, "http://127.0.0.1");
      if ((await routeExtensions(req, res, u, u.pathname)) !== NEXT) return;
      res.writeHead(404).end();
    } catch (e) {
      res.writeHead(500, { "content-type": "application/json" }).end(JSON.stringify({ ok: false, message: e?.message || String(e) }));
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

// 1. H08 + H03：Codex 组件含用户预先关闭的技能 + 含 tools 子表的 MCP → precheck 拒前不动技能；精确回滚保留原 enabled=false
test("H08+H03: Codex 组件含预关技能与 MCP tools 子表，预检拒写不动技能；精确快照回滚保留原 enabled=false", async (t) => {
  withCodexPorts(t);
  const codexDir = H(".codex");
  const cfgPath = path.join(codexDir, "config.toml");
  const skillDir = path.join(codexDir, "skills", "tx-user-off-sk");
  const binPath = path.join(PREFIX, "bin", "tx-subtable-mcp");
  put(path.join(skillDir, "SKILL.md"), "---\nname: tx-user-off-sk\ndescription: test\n---\nbody\n");
  put(binPath, "#!/bin/sh\nexit 0\n");
  fs.mkdirSync(COMP_DIR, { recursive: true });
  const compId = "tx-subtable-comp";
  assert.equal(_compForTest.compWriteRecord(compId, {
    id: compId, state: "ok", base: "dk-tx", version: "1.0.0",
    bin: ["tx-subtable-mcp"], files: ["bin/tx-subtable-mcp"], shared: [],
    skill: "tx-user-off-sk", mcp: "tx_sub_mcp", mcpTarget: binPath, mcpBin: "tx-subtable-mcp",
  }), true);
  saveExtOff({ comp: [], mod: [], mcp: {} });

  const skillFile = path.join(fs.realpathSync(skillDir), "SKILL.md");
  const initialToml = [
    'model = "gpt-5.4"',
    "",
    "[[skills.config]]",
    `path = ${JSON.stringify(skillFile)}`,
    "enabled = false",
    "",
    "[mcp_servers.tx_sub_mcp]",
    `command = ${JSON.stringify(binPath)}`,
    "",
    "[mcp_servers.tx_sub_mcp.tools]",
    'allow = ["read"]',
    "",
  ].join("\n");
  put(cfgPath, initialToml);

  t.after(() => {
    fs.rmSync(codexDir, { recursive: true, force: true });
    fs.rmSync(path.join(COMP_DIR, compId + ".json"), { force: true });
    fs.rmSync(binPath, { force: true });
    fs.rmSync(EXT_OFF_FILE, { force: true });
  });

  // 1a) 停用组件：MCP tools 子表在预检阶段被拒绝，不修改技能覆盖、不污染 extOff
  const rDisable = await _extForTest.setOff("comp", compId, false);
  assert.equal(rDisable.ok, false, "含 tools 子表的 MCP 停用必须失败");
  assert.equal(extOff().comp.includes(compId), false, "预检失败不得把组件写入停用名单");
  const afterPrecheck = fs.readFileSync(cfgPath, "utf8");
  assert.match(afterPrecheck, /enabled\s*=\s*false/, "用户预先关闭的技能必须原样保持 enabled = false");
  assert.equal(afterPrecheck, initialToml, "预检失败不应改动 config.toml");

  // 1b) 直接验证组件技能精确快照与恢复（H08）：对原本 enabled=false 的技能做切换再恢复，绝不误改写为 enabled=true
  const snapRes = await CODEX_ENGINE_PORTS.pool.toggleComponentSkill("tx-user-off-sk", false);
  assert.equal(snapRes.ok, true);
  assert.ok(snapRes.snapshot, "toggleComponentSkill 必须返回精确前态快照");
  const restoreRes = await CODEX_ENGINE_PORTS.pool.toggleComponentSkill("tx-user-off-sk", true, { restoreSnapshot: snapRes.snapshot });
  assert.equal(restoreRes.ok, true, JSON.stringify(restoreRes));
  const afterRestore = fs.readFileSync(cfgPath, "utf8");
  assert.match(afterRestore, /enabled\s*=\s*false/, "按前态快照恢复后必须仍为 enabled = false（绝不能把原 disabled 技能翻成 enabled=true）");
  assert.equal(_extForTest.listSkills().find((s) => s.dir === "tx-user-off-sk")?.mode, "off");

  // 1c) H08 真实 setOff 事务中段故障注入：预检通过并完成技能写入后，联动 MCP 失败 → 回滚精确恢复用户原有 enabled=false 且清除 extOff
  const cleanToml = [
    'model = "gpt-5.4"',
    "",
    "[[skills.config]]",
    `path = ${JSON.stringify(skillFile)}`,
    "enabled = false",
    "",
    "[mcp_servers.tx_sub_mcp]",
    `command = ${JSON.stringify(binPath)}`,
    "",
  ].join("\n");
  put(cfgPath, cleanToml);
  saveExtOff({ comp: [], mod: [], mcp: {} });
  let failRealDisable = false;
  let corruptBeforeRollback = false;
  bindEnginePorts(null);
  bindEnginePorts({
    ...CODEX_ENGINE_PORTS,
    pool: {
      ...CODEX_ENGINE_PORTS.pool,
      disableMcp: async (name, opts) => {
        if (opts?.precheckOnly) return CODEX_ENGINE_PORTS.pool.disableMcp(name, opts);
        if (failRealDisable) {
          if (corruptBeforeRollback) {
            fs.appendFileSync(cfgPath, "\n# external concurrent edit before rollback\n");
          }
          return { ok: false, reason: "injected_mcp_fail", message: "injected mcp disable error" };
        }
        return CODEX_ENGINE_PORTS.pool.disableMcp(name, opts);
      },
    },
  });

  failRealDisable = true;
  corruptBeforeRollback = false;
  const rMidFail = await _extForTest.setOff("comp", compId, false);
  assert.equal(rMidFail.ok, false);
  assert.equal(rMidFail.rollbackFailed, undefined, "正常回滚成功时不应标 rollbackFailed");
  assert.equal(extOff().comp.includes(compId), false, "回滚后组件不得残留在停用名单");
  assert.equal(_extForTest.listSkills().find((s) => s.dir === "tx-user-off-sk")?.mode, "off", "H08: setOff 事务回滚后原已关闭技能必须保持 off");

  // 1d) H08 回滚写失败/版本漂移故障注入：回滚绝不吞错，必须显式返回 rollbackFailed: true
  put(cfgPath, cleanToml);
  saveExtOff({ comp: [], mod: [], mcp: {} });
  corruptBeforeRollback = true;
  const rRbFail = await _extForTest.setOff("comp", compId, false);
  assert.equal(rRbFail.ok, false);
  assert.equal(rRbFail.rollbackFailed, true, "H08: 回滚遇 config.toml 版本冲突/不可写时必须显式上报 rollbackFailed:true，严禁吞错");
  assert.ok(rRbFail.rollbackError, JSON.stringify(rRbFail));
});

// 2. H03：Codex 组件 MCP 改名 + 用户同名新建 HTTP MCP → 停用/卸载绝不误伤用户同名 HTTP 条目
test("H03: Codex 组件 MCP 改名后用户同名新建 HTTP，组件停用与卸载只操作归属项、绝不误伤用户 MCP", async (t) => {
  withCodexPorts(t);
  const codexDir = H(".codex");
  const cfgPath = path.join(codexDir, "config.toml");
  const binPath = path.join(PREFIX, "bin", "bundled-mcp-bin");
  put(binPath, "#!/bin/sh\nexit 0\n");
  fs.mkdirSync(COMP_DIR, { recursive: true });
  const compId = "h03-codex-comp";
  assert.equal(_compForTest.compWriteRecord(compId, {
    id: compId, state: "ok", base: "dk-h03", version: "1.0.0",
    bin: ["bundled-mcp-bin"], files: ["bin/bundled-mcp-bin"], shared: [],
    mcp: "bundled", mcpTarget: binPath, mcpBin: "bundled-mcp-bin",
  }), true);
  saveExtOff({ comp: [], mod: [], mcp: {} });
  put(cfgPath, `[mcp_servers.bundled]\ncommand = ${JSON.stringify(binPath)}\n`);

  const { srv, req } = await serveExt();
  t.after(() => {
    srv.close();
    fs.rmSync(codexDir, { recursive: true, force: true });
    fs.rmSync(path.join(COMP_DIR, compId + ".json"), { force: true });
    fs.rmSync(binPath, { force: true });
    fs.rmSync(EXT_OFF_FILE, { force: true });
  });

  // 2a) 用户将组件 MCP bundled 改名为 renamed
  const list0 = await req("GET", "/api/ext/mcp");
  assert.equal(list0.status, 200);
  const ed = await req("POST", "/api/ext/mcp/edit", {
    name: "bundled", newName: "renamed", transport: "stdio", target: binPath,
    expectedRevision: list0.body.revision,
  });
  assert.equal(ed.status, 200);
  assert.equal(ed.body.ok, true, JSON.stringify(ed.body));
  assert.equal(readCompRecordFileStrict(path.join(COMP_DIR, compId + ".json")).rec?.mcp, "renamed", "组件记录应自动联动更新为新名 renamed");

  // 2b) 用户以原名 bundled 新建自己的 HTTP MCP
  const list1 = await req("GET", "/api/ext/mcp");
  const addUser = await req("POST", "/api/ext/mcp/add", {
    name: "bundled", transport: "http", target: "https://user-owned.example.com/mcp",
    expectedRevision: list1.body.revision,
  });
  assert.equal(addUser.status, 200);
  assert.equal(addUser.body.ok, true, JSON.stringify(addUser.body));

  // 2c) 停用组件：应停用 renamed，且用户新建的 HTTP bundled 完好无损
  const offRes = await _extForTest.setOff("comp", compId, false);
  assert.equal(offRes.ok, true, JSON.stringify(offRes));
  const tomlAfterOff = fs.readFileSync(cfgPath, "utf8");
  assert.match(tomlAfterOff, /\[mcp_servers\.bundled\][\s\S]*url = "https:\/\/user-owned\.example\.com\/mcp"/, "用户同名 HTTP bundled 必须完好保留");
  assert.match(tomlAfterOff, /\[mcp_servers\.renamed\][\s\S]*enabled = false/, "组件改名后的 renamed 应被停用");

  // 2d) 卸载组件：移除 renamed，用户 HTTP bundled 依然完好
  const rmRes = await compRemove(compId);
  assert.equal(rmRes.ok, true, JSON.stringify(rmRes));
  const tomlAfterRm = fs.readFileSync(cfgPath, "utf8");
  assert.match(tomlAfterRm, /\[mcp_servers\.bundled\][\s\S]*url = "https:\/\/user-owned\.example\.com\/mcp"/, "卸载组件后用户 HTTP bundled 仍完好");
  assert.equal(tomlAfterRm.includes("[mcp_servers.renamed]"), false, "卸载组件应移除归属的 renamed MCP");
});

// 3. M04 + M05：Codex 仅 off 的旧 sse MCP 复合修订号并发 409 防护 + 瞬态 config.toml 损坏不误报 notFound:true
test("M04+M05: Codex off-only 旧 sse MCP 强制复合修订号并发 409 且不透传 +off: 给 TOML；损坏 TOML 报 transientError 而非 notFound", async (t) => {
  withCodexPorts(t);
  const codexDir = H(".codex");
  const cfgPath = path.join(codexDir, "config.toml");
  put(cfgPath, 'model = "gpt-5.4"\n\n[mcp_servers.active_one]\nurl = "https://active.example.com/mcp"\n');
  saveExtOff({
    comp: [], mod: [],
    mcp: {
      legacy_sse: { type: "sse", url: "https://legacy-sse.example.com/events", headers: { Authorization: "Bearer tok1" } },
    },
  });

  const { srv, req } = await serveExt();
  t.after(() => {
    srv.close();
    fs.rmSync(codexDir, { recursive: true, force: true });
    fs.rmSync(EXT_OFF_FILE, { force: true });
  });

  // 3a) GET /api/ext/mcp 返回含 +off: 的复合修订号，且与列表同快照一致
  const listA = await req("GET", "/api/ext/mcp");
  assert.equal(listA.status, 200);
  const rev1 = listA.body.revision;
  assert.ok(rev1.includes("+off:"), `存在 extOff.mcp 时修订号应包含 +off: 片段，实际=${rev1}`);
  assert.ok(listA.body.items.some((x) => x.name === "legacy_sse" && x.disabled === true));

  // 3b) 缺 expectedRevision 编辑 off-only MCP -> 409
  const noRevEdit = await req("POST", "/api/ext/mcp/edit", {
    name: "legacy_sse", transport: "http", target: "https://legacy-v2.example.com/mcp",
  });
  assert.equal(noRevEdit.status, 409);
  assert.equal(noRevEdit.body.code, "REVISION_CONFLICT");

  // 3c) 客户端 A 用 rev1 成功编辑 off-only MCP；客户端 B 持旧 rev1 编辑与遗忘均返回 409
  const editA = await req("POST", "/api/ext/mcp/edit", {
    name: "legacy_sse", transport: "http", target: "https://legacy-v2.example.com/mcp",
    expectedRevision: rev1,
  });
  assert.equal(editA.status, 200);
  assert.equal(editA.body.ok, true, JSON.stringify(editA.body));
  const rev2 = editA.body.revision;
  assert.ok(rev2 && rev2 !== rev1, "编辑 off-only MCP 后复合修订号必须变化");

  const staleEditB = await req("POST", "/api/ext/mcp/edit", {
    name: "legacy_sse", transport: "http", target: "https://stale-b.example.com/mcp",
    expectedRevision: rev1,
  });
  assert.equal(staleEditB.status, 409);
  assert.equal(staleEditB.body.code, "REVISION_CONFLICT");

  const staleForgetB = await req("POST", "/api/ext/mcp/forget", {
    name: "legacy_sse", expectedRevision: rev1,
  });
  assert.equal(staleForgetB.status, 409);
  assert.equal(staleForgetB.body.code, "REVISION_CONFLICT");

  // 3d) 携带复合修订号 rev2 写入活跃 config.toml（addMcp）必须正确剥离 +off: 而不报错
  const addWithComposite = await req("POST", "/api/ext/mcp/add", {
    name: "added_with_comp_rev", transport: "http", target: "https://added.example.com/mcp",
    expectedRevision: rev2,
  });
  assert.equal(addWithComposite.status, 200);
  assert.equal(addWithComposite.body.ok, true, JSON.stringify(addWithComposite.body));

  // 3e) 用最新修订号遗忘 legacy_sse 后，extOff.mcp 清空，修订号恢复纯 TOML rev
  const listAfterAdd = await req("GET", "/api/ext/mcp");
  const forgetOk = await req("POST", "/api/ext/mcp/forget", {
    name: "legacy_sse", expectedRevision: listAfterAdd.body.revision,
  });
  assert.equal(forgetOk.status, 200);
  assert.equal(forgetOk.body.ok, true, JSON.stringify(forgetOk.body));
  assert.equal(extOff().mcp.legacy_sse, undefined);

  // 3f) M05：将 config.toml 替换成软链（触发严格读取失败）→ GET /api/ext/mcp/get 必须报 notFound:false + transientError:true，恢复后可正常读取
  const savedToml = fs.readFileSync(cfgPath, "utf8");
  const externalToml = path.join(codexDir, "outside.toml");
  put(externalToml, savedToml);
  fs.rmSync(cfgPath, { force: true });
  fs.symlinkSync(externalToml, cfgPath);

  const detErr = await req("GET", "/api/ext/mcp/get?name=active_one");
  assert.equal(detErr.body.ok, false);
  assert.equal(detErr.body.notFound, false, "M05: config.toml 读取失败绝不可误报 notFound: true");
  assert.equal(detErr.body.transientError, true, "M05: 读取失败应标 transientError: true");

  // 3f2) M05：同一瞬态读取失败下，GET /api/ext/skills 也必须返回 ok:false + transientError:true，绝不可退化成全启用空修订号
  const skErr = await req("GET", "/api/ext/skills");
  assert.equal(skErr.body.ok, false, "M05: config.toml 读取失败时 GET /api/ext/skills 必须报失败");
  assert.equal(skErr.body.transientError, true);

  // 恢复可读后，正常拿回 active_one，且真正不存在的条目才报 notFound: true
  fs.rmSync(cfgPath, { force: true });
  put(cfgPath, savedToml);
  const detRecovered = await req("GET", "/api/ext/mcp/get?name=active_one");
  assert.equal(detRecovered.body.ok, true, JSON.stringify(detRecovered.body));
  assert.equal(detRecovered.body.name, "active_one");
  const detMissing = await req("GET", "/api/ext/mcp/get?name=definitely_missing");
  assert.equal(detMissing.body.ok, false);
  assert.equal(detMissing.body.notFound, true);
});

// 4. M06：Codex 软链技能（路径独占 [[skills.config]]）发现/开关/读回一致，失效软链标不可开关
test("M06: Codex 软链技能按统一规范路径读写并读回校验，断链技能标 toggleable:false 且拒绝写入", async (t) => {
  withCodexPorts(t);
  const codexDir = H(".codex");
  const cfgPath = path.join(codexDir, "config.toml");
  const skillsRoot = path.join(codexDir, "skills");
  const realTarget = path.join(CFG.workspace, "codex-real-skill-" + Date.now());
  put(path.join(realTarget, "SKILL.md"), "---\nname: sym-skill\ndescription: symlinked skill\n---\nbody\n");
  fs.mkdirSync(skillsRoot, { recursive: true });
  fs.symlinkSync(realTarget, path.join(skillsRoot, "sym-skill"));
  fs.symlinkSync(path.join(CFG.workspace, "nonexistent-target-dir"), path.join(skillsRoot, "broken-sym"));

  const realSkillMd = path.join(fs.realpathSync(realTarget), "SKILL.md");
  put(cfgPath, [
    "[[skills.config]]",
    `path = ${JSON.stringify(realSkillMd)}`,
    "enabled = false",
    "",
  ].join("\n"));

  t.after(() => {
    fs.rmSync(codexDir, { recursive: true, force: true });
    fs.rmSync(realTarget, { recursive: true, force: true });
  });

  // 4a) 发现阶段正确识别软链技能被路径独占规则关闭，断链标不可开关
  const list0 = _extForTest.listSkills();
  const sym0 = list0.find((s) => s.dir === "sym-skill");
  assert.ok(sym0, "应列出有效软链技能");
  assert.equal(sym0.mode, "off", "应匹配到真实路径的 enabled=false 覆盖");
  assert.equal(sym0.toggleable, true);

  const broken = list0.find((s) => s.dir === "broken-sym");
  if (broken) assert.equal(broken.toggleable, false, "失效软链不得提供可用开关");
  const badToggle = await _extForTest.setSkillMode("broken-sym", "off");
  assert.equal(badToggle.ok, false, "失效软链必须拒绝切换");

  // 4b) 启用 sym-skill：真正切回 on 且读回一致（不再假成功 no-op）
  const onRes = await _extForTest.setSkillMode("sym-skill", "on");
  assert.equal(onRes.ok, true, JSON.stringify(onRes));
  assert.equal(_extForTest.listSkills().find((s) => s.dir === "sym-skill")?.mode, "on");

  // 4c) 再次关闭 sym-skill：写回并读回 off
  const offRes = await _extForTest.setSkillMode("sym-skill", "off");
  assert.equal(offRes.ok, true, JSON.stringify(offRes));
  assert.equal(_extForTest.listSkills().find((s) => s.dir === "sym-skill")?.mode, "off");
});

// 5. M07：Codex 网关侧 disallowedTools=["Write","exec_command"] 与 Java CapsModels 类别别名严格一致
test("M07: 网关侧 disallowedTools=['Write','exec_command'] 拦截 apply_patch 与 shell_command，作用域规则不误放宽", () => {
  const disallowed = ["Write", "exec_command"];
  assert.equal(isCodexToolDisallowed("apply_patch", "edit", disallowed), true, "Write 应拦截 apply_patch");
  assert.equal(isCodexToolDisallowed("shell_command", "execute", disallowed), true, "exec_command 应拦截 shell_command");
  assert.equal(isCodexToolDisallowed("APPLY_PATCH", "", disallowed), true, "大小写不敏感匹配");
  assert.equal(isCodexToolDisallowed("apply_patch", "edit", ["write_file"]), true, "M07: write_file 与 apply_patch 类别对齐");
  assert.equal(isCodexToolDisallowed("apply_patch", "edit", ["edit_file"]), true, "M07: edit_file 与 apply_patch 类别对齐");
  assert.equal(isCodexToolDisallowed("shell_command", "execute", ["run_command"]), true, "M07: run_command 与 shell_command 类别对齐");
  assert.equal(isCodexToolDisallowed("shell_command", "execute", ["run_shell"]), true, "M07: run_shell 与 shell_command 类别对齐");
  assert.equal(isCodexToolDisallowed("read_file", "read", disallowed), false, "无关读工具不被误拦");

  // 作用域规则仅在路径/命令命中时匹配，不触发无作用域整类拦截
  const scoped = ["Write(secrets/*)", "exec_command(rm *)"];
  assert.equal(isCodexToolDisallowed("apply_patch", "edit", scoped), false, "带作用域规则不应误当全量拒绝");
  assert.equal(matchCodexToolRule("apply_patch", "edit", scoped, { filePath: "secrets/key.pem" }), true);
  assert.equal(matchCodexToolRule("apply_patch", "edit", scoped, { filePath: "src/app.js" }), false);
  assert.equal(matchCodexToolRule("shell_command", "execute", scoped, { command: "rm -rf build" }), true);
  assert.equal(matchCodexToolRule("shell_command", "execute", scoped, { command: "ls -la" }), false);
});
