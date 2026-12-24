// 阶段 4B 回归测试（[35]–[41][55] + N15）：
// 1. ACP poolKey 绑定 systemPromptAppend（含 A→B 与 A→空），syncSettings 失败在创建 client 前中止
// 2. 多目标项目说明（GEMINI.md 默认、AGENTS.md 可写、旧 CLAUDE.md 只读、expectedRevision 409、targetId 白名单）
// 3. 统一 resolveSkillRoots(engine)（AGY 主写 ~/.gemini/config/skills，保留 ~/.claude/skills 只读来源）
// 4. pathWatch 与 ui-blocks.js 链接语义对齐（已自动链接不误报、歧义/无后缀才提醒）
// 5. 按需 hachineo-runtime Skill + cc-tools 只读查询器（intents/lookup/which、多来源/停用拦截/损坏快照降级）
// 6. syncAgyToolSummary 保留用户改动 manifest 与额外文件
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { CFG } from "../gw/config.mjs";
import { poolKey } from "../gw/acp-client.mjs";
import { coldStartAcpSession } from "../gw/acp-handshake.mjs";
import { createInitialProjectInstruction, readProjectInstruction, resolveProjectInstructions, writeProjectInstruction } from "../gw/project-instr.mjs";
import { resolveSkillRoots } from "../gw/skill-meta.mjs";
import { pathWatch } from "../gw/pathnote.mjs";
import { syncAgyToolSummary } from "../gw/claude.mjs";
import { getHostBrief } from "../gw/host-brief.mjs";
import { publishToolSnapshot } from "../gw/runtime-assets.mjs";

const REPO_ROOT = path.resolve(path.dirname(new URL(import.meta.url).pathname), "../..");
const TMP = fs.mkdtempSync(path.join(CFG.workspace, "stage4b-"));

after(() => {
  fs.rmSync(TMP, { recursive: true, force: true });
});

test("[36] poolKey 强制计入 systemPromptAppend（A vs B vs 空串互不碰撞）且 syncSettings 失败在 createClient 前中止", async () => {
  const base = { bin: "agy", args: ["acp"], cwd: TMP, authType: "oauth-personal", apiKey: "", safeMode: false };
  const kA = poolKey({ ...base, systemPromptAppend: "BRIEF_A" });
  const kB = poolKey({ ...base, systemPromptAppend: "BRIEF_B" });
  const kEmpty = poolKey({ ...base, systemPromptAppend: "" });
  const kA2 = poolKey({ ...base, systemPromptAppend: "BRIEF_A" });
  assert.equal(kA, kA2);
  assert.notEqual(kA, kB);
  assert.notEqual(kA, kEmpty);
  assert.notEqual(kB, kEmpty);

  for (const badRes of [{ error: "disk full" }, { ok: false, message: "write failed" }, false]) {
    let created = 0;
    await assert.rejects(
      () => coldStartAcpSession({
        bin: "agy", args: ["acp"], cwd: TMP, env: {},
        syncSettings: () => badRes,
        systemPromptAppend: "BRIEF_A",
        makeHandlers: () => ({}),
        withSettingsLock: async (fn) => await fn(),
        createClient: () => { created++; return { request: async () => ({}) }; },
      }),
      (err) => err?.code === "ACP_SETTINGS_SYNC_FAILED",
    );
    assert.equal(created, 0, "syncSettings 失败时绝不能创建 ACP 客户端");
  }
});

test("[35] AGY 静态宿主短说明稳定且包含运行时 Skill 提示", () => {
  const bZh = getHostBrief({ engine: "agy", locale: "zh-CN", workspace: "/w/1", includeRuntimeSkillHint: true });
  const bZh2 = getHostBrief({ engine: "agy", locale: "zh-CN", workspace: "/w/2", includeRuntimeSkillHint: true });
  assert.equal(bZh.text, bZh2.text, "静态宿主短说明不得随 workspace/cwd 漂移");
  assert.match(bZh.text, /hachineo-runtime/);
  assert.ok(bZh.text.length < 600);
});

test("[37] 项目说明多目标合同：AGY 默认 GEMINI.md、AGENTS.md 可写、旧 CLAUDE.md 只读、expectedRevision 冲突 409、禁止任意 targetId", () => {
  const dir = path.join(TMP, "proj-multi");
  fs.mkdirSync(dir, { recursive: true });
  const proj = { id: "p-multi", path: dir };

  // 初始空目录：创建项目应落盘 GEMINI.md
  const init1 = createInitialProjectInstruction(dir, "# Hello Gemini", { engine: "agy" });
  assert.equal(init1.written, true);
  assert.equal(init1.fileName, "GEMINI.md");
  assert.equal(fs.readFileSync(path.join(dir, "GEMINI.md"), "utf8"), "# Hello Gemini\n");

  // 已有旧 CLAUDE.md 的目录：不覆盖且报 instrSkipped
  const legacyDir = path.join(TMP, "proj-legacy");
  fs.mkdirSync(legacyDir, { recursive: true });
  fs.writeFileSync(path.join(legacyDir, "CLAUDE.md"), "# Old\n");
  const initLegacy = createInitialProjectInstruction(legacyDir, "# New", { engine: "agy" });
  assert.equal(initLegacy.instrSkipped, true);
  assert.equal(fs.existsSync(path.join(legacyDir, "GEMINI.md")), false);

  // 放入旧 CLAUDE.md + 共享 AGENTS.md，读默认 target (gemini) 并核对 sources 列表
  fs.writeFileSync(path.join(dir, "CLAUDE.md"), "# Legacy Claude\n");
  fs.writeFileSync(path.join(dir, "AGENTS.md"), "# Shared Agents\n");
  const rGem = readProjectInstruction(proj, { engine: "agy" });
  assert.equal(rGem.status, 200);
  assert.equal(rGem.body.targetId, "gemini");
  assert.equal(rGem.body.name, "GEMINI.md");
  assert.equal(rGem.body.requiresNewSession, true);
  assert.ok(rGem.body.revision && rGem.body.revision !== "absent");
  assert.deepEqual(rGem.body.sources.map((s) => s.targetId), ["gemini", "agents", "claude_legacy"]);
  assert.equal(rGem.body.sources.find((s) => s.targetId === "claude_legacy").editable, false);

  // 只读预览旧 CLAUDE.md 成功，但 PUT 写旧 CLAUDE.md 被拒 403
  const rOld = readProjectInstruction(proj, { engine: "agy", targetId: "claude_legacy" });
  assert.equal(rOld.status, 200);
  assert.equal(rOld.body.text, "# Legacy Claude\n");
  assert.equal(rOld.body.editable, false);
  const wOld = writeProjectInstruction(proj, { targetId: "claude_legacy", text: "hack" }, { engine: "agy" });
  assert.equal(wOld.status, 403);
  assert.equal(wOld.body.error, "readonly_target");

  // 任意路径 / 未知 targetId 拒绝 400
  const wBad = writeProjectInstruction(proj, { targetId: "../secret.txt", text: "x" }, { engine: "agy" });
  assert.equal(wBad.status, 400);
  assert.equal(wBad.body.error, "invalid_target");

  // 乐观锁：过期的 expectedRevision 返回 409 revision_conflict
  const wStale = writeProjectInstruction(proj, { targetId: "gemini", expectedRevision: "deadbeef00000000", text: "v2" }, { engine: "agy" });
  assert.equal(wStale.status, 409);
  assert.equal(wStale.body.error, "revision_conflict");
  assert.equal(wStale.body.currentRevision, rGem.body.revision);

  // 正确的 expectedRevision 写入成功并返回新 revision；AGENTS.md 也可编辑
  const wOk = writeProjectInstruction(proj, { targetId: "gemini", expectedRevision: rGem.body.revision, text: "# Updated Gemini" }, { engine: "agy" });
  assert.equal(wOk.status, 200);
  assert.equal(wOk.body.ok, true);
  assert.notEqual(wOk.body.revision, rGem.body.revision);

  const agentsRev = rGem.body.sources.find((s) => s.targetId === "agents").revision;
  const wAgents = writeProjectInstruction(proj, { targetId: "agents", expectedRevision: agentsRev, text: "# Updated Agents" }, { engine: "agy" });
  assert.equal(wAgents.status, 200);
  assert.equal(fs.readFileSync(path.join(dir, "AGENTS.md"), "utf8"), "# Updated Agents\n");

  // Codex 模式仍默认 AGENTS.md
  const codexRes = resolveProjectInstructions({ engine: "codex", projectPath: dir });
  assert.equal(codexRes.defaultTargetId, "agents");
  assert.equal(codexRes.defaultFileName, "AGENTS.md");
});

test("[40] + N15 resolveSkillRoots 按引擎统一目录：AGY 主写 ~/.gemini/config/skills，Codex 主写 ~/.codex/skills", () => {
  const fakeHome = path.join(TMP, "home-roots");
  const agyRoots = resolveSkillRoots("agy", fakeHome);
  assert.equal(agyRoots.primary, path.join(fakeHome, ".gemini", "config", "skills"));
  assert.equal(agyRoots.primaryRel, ".gemini/config/skills");
  assert.ok(agyRoots.extra.some((e) => e.source === "claude-legacy" && e.dir === path.join(fakeHome, ".claude", "skills")));
  assert.ok(agyRoots.extra.some((e) => e.source === "agents" && e.dir === path.join(fakeHome, ".agents", "skills")));

  const codexRoots = resolveSkillRoots("codex", fakeHome);
  assert.equal(codexRoots.primary, path.join(fakeHome, ".codex", "skills"));
  assert.equal(codexRoots.primaryRel, ".codex/skills");
  assert.ok(codexRoots.extra.some((e) => e.source === "system" && e.requireMeta === true));
});

test("[41] pathWatch 与 ui-blocks.js 链接合同对齐：已自动链接不误报、同名歧义与无后缀才提醒", () => {
  const w1 = pathWatch();
  w1.feed({ type: "assistant", message: { content: [
    { type: "tool_use", name: "Write", input: { file_path: path.join(TMP, "demo.html") } },
    { type: "text", text: "已经写好 `demo.html`，直接点开看。" },
  ] } });
  assert.deepEqual(w1.lazy(), []);

  const w2 = pathWatch();
  w2.feed({ type: "assistant", message: { content: [
    { type: "tool_use", name: "Write", input: { file_path: path.join(TMP, "a/index.html") } },
    { type: "tool_use", name: "Write", input: { file_path: path.join(TMP, "b/index.html") } },
    { type: "text", text: "已更新 `index.html`。" },
  ] } });
  assert.equal(w2.lazy().length, 2, "两个不同目录下的同名文件只提 basename 时存在歧义，必须提醒写全路径");
});

test("§5.2 hachineo-runtime 资产齐全且 cc-tools 只读查询器遵守状态分层、多来源合并、停用拦截与降级", () => {
  const skillDir = path.join(REPO_ROOT, "android/assets/runtime/hachineo-runtime");
  assert.ok(fs.existsSync(path.join(skillDir, "SKILL.md")));
  for (const ref of ["build.md", "media.md", "debug.md", "locale.md"]) {
    assert.ok(fs.existsSync(path.join(skillDir, "references", ref)), `missing reference ${ref}`);
  }
  const ccTools = path.join(REPO_ROOT, "android/assets/bin/cc-tools.mjs");
  const binDir = path.join(TMP, "fake-bin");
  fs.mkdirSync(binDir, { recursive: true });
  const fakeErl = path.join(binDir, "erl");
  fs.writeFileSync(fakeErl, "#!/bin/sh\nexit 0\n", { mode: 0o755 });

  // 合成多提供方场景：module beam missing + component gleam installed，PATH 上有 erl
  const snapFile = path.join(TMP, "tool-snapshot.json");
  fs.writeFileSync(snapFile, JSON.stringify({
    schema: 1,
    snapshotRevision: "fixture-4b",
    commands: {
      erl: {
        providers: [
          { kind: "module", id: "beam", state: "missing" },
          { kind: "component", id: "gleam", state: "installed", path: fakeErl },
        ],
        capability: "unknown",
        verifiedAt: null,
      },
      disabledcmd: {
        providers: [{ kind: "component", id: "demo", state: "disabled", path: path.join(binDir, "disabledcmd") }],
        capability: "verified",
        verifiedAt: 12345,
      },
    },
  }));
  fs.writeFileSync(path.join(binDir, "disabledcmd"), "#!/bin/sh\nexit 0\n", { mode: 0o755 });

  const runCc = (args, extraEnv = {}) => spawnSync(process.execPath, [ccTools, ...args], {
    env: { ...process.env, PATH: binDir, CCAPP_TOOL_SNAPSHOT: snapFile, ...extraEnv },
    encoding: "utf8",
  });

  const rLookup = runCc(["lookup", "runtime.erlang"]);
  assert.equal(rLookup.status, 0, rLookup.stderr);
  const jLookup = JSON.parse(rLookup.stdout);
  assert.equal(jLookup.ok, true);
  assert.equal(jLookup.snapshotFound, true);
  const erlInfo = jLookup.candidates.find((c) => c.command === "erl");
  assert.equal(erlInfo.resolution, "resolved");
  assert.equal(erlInfo.capability, "unknown", "可解析不等于能力已验证");
  assert.equal(erlInfo.providers.find((p) => p.kind === "module" && p.id === "beam").state, "missing");
  assert.equal(erlInfo.providers.find((p) => p.kind === "component" && p.id === "gleam").state, "installed");

  // 命中的 PATH 文件归属已停用来源时，必须报 unavailable，不能放行
  const rDis = runCc(["which", "disabledcmd"]);
  assert.equal(rDis.status, 0);
  const jDis = JSON.parse(rDis.stdout);
  assert.equal(jDis.resolution, "unavailable");
  assert.equal(jDis.blockedByDisabledProvider, true);
  assert.equal(jDis.capability, "unknown");

  // 损坏快照自动降级到静态字典，不崩溃且能力回到 unknown
  const badSnap = path.join(TMP, "corrupt-snapshot.json");
  fs.writeFileSync(badSnap, "{corrupt json");
  const rDeg = runCc(["lookup", "office.convert"], { CCAPP_TOOL_SNAPSHOT: badSnap });
  assert.equal(rDeg.status, 0);
  const jDeg = JSON.parse(rDeg.stdout);
  assert.equal(jDeg.snapshotFound, false);
  assert.ok(jDeg.candidates.some((c) => c.command === "soffice" && c.capability === "unknown"));

  // 非法命令名（含斜杠或 shell 元字符）直接拒 2
  const rBad = runCc(["which", "../sh;id"]);
  assert.equal(rBad.status, 2);
});

test("[55] syncAgyToolSummary 保护用户额外文件与用户改过的 plugin.json", () => {
  const h = path.join(TMP, "home-summary");
  fs.mkdirSync(h, { recursive: true });
  const r1 = syncAgyToolSummary("zh-CN", h);
  assert.equal(r1.changed, true);
  const pluginDir = path.join(h, ".gemini/config/plugins/hachineo-tool-summary");
  const extraFile = path.join(pluginDir, "user-note.md");
  fs.writeFileSync(extraFile, "keep me\n");
  const r2 = syncAgyToolSummary("en", h);
  assert.equal(r2.removed, true);
  assert.equal(fs.readFileSync(extraFile, "utf8"), "keep me\n", "切回英文不得删除受管目录里的用户额外文件");

  // 重新生成后若用户修改 plugin.json，拒绝覆盖或删除
  syncAgyToolSummary("zh-CN", h);
  const pj = path.join(pluginDir, "plugin.json");
  const customPj = JSON.stringify({ name: "hachineo-tool-summary", version: "1.0.0", managedBy: "HachiNeo", custom: true }, null, 2);
  fs.writeFileSync(pj, customPj);
  const r3 = syncAgyToolSummary("en", h);
  assert.equal(r3.skipped, "user-modified-manifest");
  assert.equal(fs.readFileSync(pj, "utf8"), customPj);
});

test("§5.2 tool-intents.json 全量命令对齐真实 devkit 模块/组件名，且多来源停用拦截兼容 loader-bin 入口", () => {
  const dictPath = path.join(REPO_ROOT, "android/assets/runtime/tool-intents.json");
  const dict = JSON.parse(fs.readFileSync(dictPath, "utf8"));
  const intentCmds = [...new Set(Object.values(dict.intents).flat())];
  for (const cmd of intentCmds) {
    assert.ok(dict.commands[cmd], `command ${cmd} listed in intents must be declared in commands`);
    assert.ok(Array.isArray(dict.commands[cmd].providers) && dict.commands[cmd].providers.length > 0, `command ${cmd} must have providers`);
  }

  // 构造模拟 devkit prefix（包含 base/go/rust/build/lib-clang/extra/beam/media/android + libreoffice/gleam 组件）
  const fakeRoot = path.join(TMP, "fake-files");
  const fakePrefix = path.join(fakeRoot, "usr");
  const fakeBin = path.join(fakePrefix, "bin");
  const fakeLoaderBin = path.join(fakeRoot, "loader-bin");
  const fakeCompDir = path.join(fakeRoot, "components");
  const fakeHome = path.join(TMP, "snap-home");
  fs.mkdirSync(fakeBin, { recursive: true });
  fs.mkdirSync(fakeLoaderBin, { recursive: true });
  fs.mkdirSync(fakeCompDir, { recursive: true });
  fs.mkdirSync(fakeHome, { recursive: true });
  const dkDir = path.join(fakePrefix, "libexec", "devkit");
  fs.mkdirSync(dkDir, { recursive: true });

  const modIds = ["lib-clang", "build", "extra", "go", "rust", "media", "android", "lib-openjdk-21"];
  const mods = [
    { id: "base", kind: "base", dir: "libexec/devkit" },
    { id: "beam", kind: "module", dir: "libexec/devkit/modules/beam" },
    ...modIds.map((id) => ({ id, kind: id.startsWith("lib-") ? "shared" : "module", dir: `libexec/devkit/modules/${id}` })),
  ];
  fs.writeFileSync(path.join(dkDir, "modules.json"), JSON.stringify({ modules: mods }));
  for (const id of modIds) {
    const d = path.join(fakePrefix, "libexec", "devkit", "modules", id);
    fs.mkdirSync(d, { recursive: true });
    fs.writeFileSync(path.join(d, "MANIFEST"), "");
    fs.writeFileSync(path.join(d, ".ok"), "1\n");
  }
  fs.writeFileSync(path.join(fakeCompDir, "libreoffice.json"), JSON.stringify({ state: "ok", files: ["bin/office-convert", "bin/soffice"] }));
  fs.writeFileSync(path.join(fakeCompDir, "gleam.json"), JSON.stringify({ state: "ok", files: ["bin/erl", "bin/escript"] }));
  for (const cmd of ["go", "rustc", "cargo", "clang", "typst", "magick", "soffice", "erl", "node", "aapt2", "java"]) {
    fs.writeFileSync(path.join(fakeBin, cmd), "#!/bin/sh\nexit 0\n", { mode: 0o755 });
    fs.writeFileSync(path.join(fakeLoaderBin, cmd), "#!/bin/sh\nexit 0\n", { mode: 0o755 });
  }

  // 1) 正常启用态：go/rustc/cargo/clang/typst/magick/soffice/erl/node/aapt2/java 全部应有 installed 来源
  const pub1 = publishToolSnapshot({ home: fakeHome, engine: "agy", prefix: fakePrefix, offOverride: { comp: [], mod: [] } });
  assert.equal(pub1.ok, true);
  const snap1 = JSON.parse(fs.readFileSync(pub1.path, "utf8"));
  for (const [cmd, wantKind, wantId] of [
    ["go", "module", "go"],
    ["rustc", "module", "rust"],
    ["cargo", "module", "rust"],
    ["clang", "module", "lib-clang"],
    ["typst", "module", "extra"],
    ["magick", "module", "extra"],
    ["soffice", "component", "libreoffice"],
    ["erl", "component", "gleam"],
    ["node", "module", "base"],
    ["aapt2", "module", "android"],
    ["java", "module", "lib-openjdk-21"],
  ]) {
    const p = snap1.commands[cmd]?.providers?.find((x) => x.kind === wantKind && x.id === wantId);
    assert.equal(p?.state, "installed", `${cmd} should recognize ${wantKind}:${wantId} as installed`);
  }

  // 2) 多来源停用拦截：停用 libreoffice 组件（pkg:libreoffice 为 missing），且 PATH 命中 loader-bin/soffice 时必须报 unavailable；
  //    而停用 beam 模块但 gleam 组件已装时，erl 仍可解析
  const pub2 = publishToolSnapshot({ home: fakeHome, engine: "agy", prefix: fakePrefix, offOverride: { comp: ["libreoffice"], mod: ["beam"] } });
  assert.equal(pub2.ok, true);
  const ccTools = path.join(REPO_ROOT, "android/assets/bin/cc-tools.mjs");
  const rSoffice = spawnSync(process.execPath, [ccTools, "which", "soffice"], {
    env: { ...process.env, PATH: fakeLoaderBin, CCAPP_TOOL_SNAPSHOT: pub2.path },
    encoding: "utf8",
  });
  assert.equal(rSoffice.status, 0, rSoffice.stderr);
  const jSoffice = JSON.parse(rSoffice.stdout);
  assert.equal(jSoffice.resolution, "unavailable", "disabled libreoffice + missing pkg must block loader-bin/soffice");
  assert.equal(jSoffice.blockedByDisabledProvider, true);

  const rErl = spawnSync(process.execPath, [ccTools, "which", "erl"], {
    env: { ...process.env, PATH: fakeLoaderBin, CCAPP_TOOL_SNAPSHOT: pub2.path },
    encoding: "utf8",
  });
  assert.equal(rErl.status, 0, rErl.stderr);
  const jErl = JSON.parse(rErl.stdout);
  assert.equal(jErl.resolution, "resolved", "disabled beam with installed gleam must keep erl resolved");
  assert.equal(jErl.blockedByDisabledProvider, undefined);
});
