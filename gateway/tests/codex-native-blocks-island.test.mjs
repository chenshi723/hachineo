// Codex 原生 SSE / ui-blocks.js / Work Island / pathnote 适配回归测试
import "../gw/config.mjs";
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { EventEmitter } from "node:events";
import { Readable } from "node:stream";
import { fileURLToPath } from "node:url";

import { CFG, PATHS } from "../gw/config.mjs";
import { RUNS } from "../gw/runs.mjs";
import { endRun, runEmit } from "../gw/queue.mjs";
import { publish } from "../gw/bus.mjs";
import { bindEnginePorts, getEngineName, requireEnginePorts } from "../gw/engine-port.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
import {
  _resetNativeForTest,
  buildNativeSessionPage,
  highlightCode,
  loadUiBlocksSandbox,
  replayLiveBlocks,
  routeNative,
} from "../gw/native.mjs";
import { createWorkIsland } from "../gw/work-island-core.mjs";
import { pathWatch, settlePathNote, takePathNote } from "../gw/pathnote.mjs";

bindAgyEnginePorts();

const HERE = path.dirname(fileURLToPath(import.meta.url));
const UI_BLOCKS_SRC = fs.readFileSync(path.join(HERE, "..", "gw", "ui-blocks.js"), "utf8");
const plain = (v) => JSON.parse(JSON.stringify(v));

const ANDROID_KNOWN_BLOCKS = new Set([
  "msg_header", "paragraph", "msg_prose", "code", "table", "math", "image",
  "tool_group", "ag_mark", "perm_card", "note", "divider", "msg_footer",
]);

function makeMockRes() {
  const ee = new EventEmitter();
  let status = 200;
  const chunks = [];
  return Object.assign(ee, {
    destroyed: false,
    writableEnded: false,
    writableLength: 0,
    socket: { setNoDelay() {} },
    writeHead(code) { status = code; },
    setHeader() {},
    write(chunk) { chunks.push(Buffer.isBuffer(chunk) ? chunk.toString("utf8") : String(chunk)); return true; },
    end(chunk) {
      if (chunk) this.write(chunk);
      this.writableEnded = true;
      ee.emit("close");
    },
    destroy() { this.destroyed = true; ee.emit("close"); },
    get statusCode() { return status; },
    json() { return JSON.parse(chunks.join("")); },
    sseEvents() {
      const evs = [];
      for (const frame of chunks.join("").split("\n\n")) {
        let id = null, data = null;
        for (const l of frame.split("\n")) {
          if (l.startsWith("id: ")) id = l.slice(4);
          else if (l.startsWith("data: ")) data = l.slice(6);
        }
        if (data) {
          try { evs.push({ id, ev: JSON.parse(data) }); } catch { /* 忽略半帧 */ }
        }
      }
      return evs;
    },
  });
}

function makeMockReq(method, urlPath, headers = {}) {
  const req = Readable.from([]);
  req.method = method;
  req.url = urlPath;
  req.headers = headers;
  return req;
}

test("ui-blocks.js: ApplyPatch 分类为 edit、多文件摘要、4000 字富入参预览与 noteWrote 相对路径链接", () => {
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode, timeout: 50 });

  assert.equal(
    mod.summarizeToolInput("ApplyPatch", { files: ["/data/ws/src/app.ts", "/data/ws/src/util.ts"] }, "/data/ws"),
    "src/app.ts (+1)",
  );
  assert.equal(
    mod.summarizeToolInput("ApplyPatch", { changes: [{ path: "/data/ws/src/only.kt" }] }, "/data/ws"),
    "src/only.kt",
  );

  const bigDiff = "+" + "x".repeat(2200);
  const res = mod.itemsToBlocks([
    {
      role: "tool_use",
      id: "ap_1",
      name: "ApplyPatch",
      input: {
        files: ["/data/ws/src/alpha.ts", "/data/ws/src/beta.ts"],
        unifiedDiff: bigDiff,
      },
    },
    { role: "tool_result", id: "ap_1", ok: true, text: "patched 2 files" },
    {
      role: "tool_use",
      id: "ap_2",
      name: "FileChange",
      input: { changes: [{ path: "/data/ws/src/gamma.ts" }] },
    },
    { role: "tool_result", id: "ap_2", ok: true, text: "changed" },
    { role: "assistant", text: "已更新 alpha.ts:12、beta.ts 和 gamma.ts。" },
  ], { pageKey: "codex_ap", cwd: "/data/ws" });

  const tg = res.blocks.find((b) => b.type === "tool_group");
  assert.ok(tg, "ApplyPatch 应归入 tool_group");
  assert.equal(tg.summary, "修改 2 个文件", "ApplyPatch 与 FileChange 必须归类为 edit（修改文件）");
  assert.equal(tg.items[0].summary, "src/alpha.ts (+1)");
  assert.ok(tg.items[0].inputPreview.length > 1500, "ApplyPatch 入参预览应享受 4000 字富上限而非 1200 字截断");

  const para = res.blocks.find((b) => b.type === "paragraph");
  const links = para.spans.filter((s) => s.k === "link").map((s) => ({
    text: para.text.slice(s.s, s.e),
    url: s.a,
  }));
  assert.deepEqual(plain(links), [
    { text: "alpha.ts:12", url: "/data/ws/src/alpha.ts:12" },
    { text: "beta.ts", url: "/data/ws/src/beta.ts" },
    { text: "gamma.ts", url: "/data/ws/src/gamma.ts" },
  ]);
});

test("ui-blocks.js: command_delta 与 tool_update(replace:false) 增量追加不闪烁，超长保头尾，兼容 legacy 覆盖", () => {
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode, timeout: 50 });
  const st = mod.createLiveTurnState("r_cmd", "s_cmd", 1, { compactToolPatches: true, cwd: "/w" });
  let doc = { schemaEpoch: 1, blocks: [] };
  const feed = (ev) => {
    const patches = mod.reduceLiveEvent(st, ev);
    for (const p of patches) doc = mod.applyNativePatch(doc, p);
    return patches;
  };

  feed({ type: "run_start", runId: "r_cmd", sessionId: "s_cmd" });
  feed({ type: "tool_use", id: "cmd_1", name: "Bash", input: { command: "npm test" } });

  // 1) command_delta 逐片增量追加，不得覆写先前内容
  feed({ type: "command_delta", id: "cmd_1", delta: "line 1\n" });
  feed({ type: "command_delta", id: "cmd_1", delta: "line 2\n" });
  feed({ type: "tool_update", id: "cmd_1", output: "line 3\n", replace: false });
  const tg1 = doc.blocks.find((b) => b.type === "tool_group");
  assert.equal(tg1.items[0].outputPreview, "line 1\nline 2\nline 3\n");

  // 2) 空增量不得产生多余 patch
  assert.equal(feed({ type: "command_delta", id: "cmd_1", delta: "" }).length, 0);

  // 3) 超过 1600 字的持续流式追加：保留原始头部 + 省略标记 + 最新尾部，长度严格 <= 1600
  const headMark = "HEAD_START_TOKEN::" + "A".repeat(420);
  feed({ type: "tool_use", id: "cmd_2", name: "Bash", input: { command: "seq 1 500" } });
  feed({ type: "command_delta", id: "cmd_2", delta: headMark + "\n" });
  for (let i = 0; i < 20; i++) {
    feed({ type: "tool_update", id: "cmd_2", output: `chunk_${i}_${"B".repeat(120)}\n`, replace: false });
  }
  const tg2 = doc.blocks.find((b) => b.type === "tool_group");
  const entry2 = tg2.items.find((it) => it.id === "cmd_2");
  assert.ok(entry2.outputPreview.length <= 1600, `预览长度必须有界 <= 1600，实际 ${entry2.outputPreview.length}`);
  assert.ok(entry2.outputPreview.startsWith("HEAD_START_TOKEN::"), "超长增量追加应保留原始头部不闪烁");
  assert.ok(entry2.outputPreview.includes("\n…\n"), "超长增量追加应含头尾衔接省略符");
  assert.ok(entry2.outputPreview.includes("chunk_19_"), "超长增量追加应实时展示最新尾部");

  // 4) replace: true（Codex 背压降级全量快照）正确替换
  feed({ type: "tool_update", id: "cmd_2", output: "DEGRADED_SNAPSHOT_ONLY", replace: true, degraded: true });
  const afterRep = doc.blocks.find((b) => b.type === "tool_group").items.find((it) => it.id === "cmd_2");
  assert.equal(afterRep.outputPreview, "DEGRADED_SNAPSHOT_ONLY");

  // 5) Legacy AGY tool_update（未传 replace）保持既有覆盖行为
  feed({ type: "tool_update", id: "cmd_1", output: "AGY_FULL_SNAPSHOT" });
  const afterAgy = doc.blocks.find((b) => b.type === "tool_group").items.find((it) => it.id === "cmd_1");
  assert.equal(afterAgy.outputPreview, "AGY_FULL_SNAPSHOT");
});

test("native.mjs + ui-blocks.js: Codex SSE 完整投影 switchedFrom / compact / context_compacted / plan_delta / plan_steps / codex_diff / command_delta 且全块兼容 Android BlockCodec", async () => {
  _resetNativeForTest();
  const sOld = "codex-old-rollout";
  const sNew = "codex-new-thread";
  const run = {
    id: "r_codex_full_1",
    sessionId: sOld,
    cwd: CFG.workspace,
    text: "修复并重构",
    startedAt: Date.now(),
    log: [],
    ended: false,
    pend: null,
    pendTimer: null,
  };
  RUNS.set(run.id, run);
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode, timeout: 50 });
  let sseRes = null;

  try {
    sseRes = makeMockRes();
    const evUrl = `/api/native/events?focus=${sOld}`;
    await routeNative(makeMockReq("GET", evUrl), sseRes, new URL("http://127.0.0.1" + evUrl), "/api/native/events");

    runEmit(run, { type: "run_start", text: "修复并重构" });
    // 1) rollout reset: init(switchedFrom) + note(session_rollout_reset, message) 去重且显示真实 message
    run.sessionId = sNew;
    runEmit(run, { type: "init", sessionId: sNew, switchedFrom: sOld });
    runEmit(run, {
      type: "note",
      kind: "session_rollout_reset",
      switchedFrom: sOld,
      sessionId: sNew,
      message: "历史会话上下文已重置，已自动切换到新线程续聊。",
    });

    // 2) compact running -> completed + context_compacted
    runEmit(run, { type: "compact", id: "cmp_1", status: "running" });
    runEmit(run, { type: "compact", id: "cmp_1", status: "completed", post: 4096 });
    runEmit(run, { type: "context_compacted", pre: 120000, post: 24000 });

    // 3) plan_delta 流式 Markdown 渲染（标题/加粗/表格/代码块/列表）+ plan_steps 结构化步骤（原地更新 + 合成 tasks 事件）
    runEmit(run, { type: "plan_delta", itemId: "plan_1", text: "## 实施计划\n\n1. **检查模块**\n" });
    runEmit(run, { type: "plan_delta", itemId: "plan_1", text: "2. 补齐测试\n\n| 项 | 状态 |\n| --- | --- |\n| 渲染 | 正常 |\n\n```js\nconst ok = true;\n```\n" });
    runEmit(run, { type: "plan", id: "plan_1", text: "## 实施计划\n\n1. **检查模块**\n2. 补齐测试\n\n| 项 | 状态 |\n| --- | --- |\n| 渲染 | 正常 |\n\n```js\nconst ok = true;\n```\n", status: "completed" });
    runEmit(run, {
      type: "plan_steps",
      threadId: sNew,
      turnId: "turn_1",
      explanation: "执行重构",
      plan: [
        { step: "定位缺陷", status: "completed" },
        { step: "修改代码", status: "inProgress" },
        { step: "回归测试", status: "pending" },
      ],
    });
    runEmit(run, {
      type: "plan_steps",
      threadId: sNew,
      turnId: "turn_1",
      explanation: "全部完成",
      plan: [
        { step: "定位缺陷", status: "completed" },
        { step: "修改代码", status: "completed" },
        { step: "回归测试", status: "completed" },
      ],
    });

    // 4) Bash command_delta + tool_update(replace: false) 高频连发合并追加不覆写 + tool_progress
    runEmit(run, { type: "tool_use", id: "sh_1", name: "Bash", input: { command: "npm test" } });
    runEmit(run, { type: "command_delta", id: "sh_1", delta: "pass A\n" });
    runEmit(run, { type: "command_delta", id: "sh_1", delta: "pass B\n" });
    runEmit(run, { type: "command_delta", id: "sh_1", delta: "pass B2\n" });
    runEmit(run, { type: "tool_update", id: "sh_1", output: "pass C\n", replace: false });
    runEmit(run, { type: "tool_progress", id: "sh_1", message: "正在汇总测试结果" });
    runEmit(run, { type: "tool_result", id: "sh_1", ok: true, text: "pass A\npass B\npass B2\npass C\n" });

    // 5) codex_diff / diff_updated 原地替换不重复 + Tier 3 patchFilePath 摘要
    runEmit(run, {
      type: "codex_diff",
      turnId: "turn_1",
      tier: 1,
      mode: "full",
      diff: "--- a/src/a.js\n+++ b/src/a.js\n@@ -1 +1 @@\n-old\n+new\n",
      files: [{ path: path.join(CFG.workspace, "src/a.js"), added: 1, removed: 1 }],
    });
    runEmit(run, {
      type: "diff_updated",
      turnId: "turn_1",
      tier: 2,
      mode: "collapsed",
      preview: "--- a/src/a.js\n+++ b/src/a.js\n@@ -1 +1 @@\n-old\n+new2\n",
      patchFilePath: "/tmp/codex-turn-1.patch",
      files: [
        { path: path.join(CFG.workspace, "src/a.js"), added: 2, removed: 1 },
        { path: path.join(CFG.workspace, "src/b.js"), added: 5, removed: 0 },
      ],
    });

    // 6) review_mode
    runEmit(run, { type: "review_mode", id: "rev_1", active: true });
    runEmit(run, { type: "review_mode", id: "rev_1", active: false, review: "LGTM" });

    runEmit(run, { type: "delta", text: "所有改动已完成。" });
    await new Promise((r) => setTimeout(r, 70));

    // 未落盘会话页接口：验证 extractLiveContextTokens 命中 context_compacted(post: 24000)
    const pRes = makeMockRes();
    await routeNative(
      makeMockReq("GET", `/api/native/session/${sNew}`),
      pRes,
      new URL(`http://127.0.0.1/api/native/session/${sNew}`),
      `/api/native/session/${sNew}`,
    );
    assert.equal(pRes.statusCode, 200);
    const snapPage = pRes.json();
    assert.equal(snapPage.contextTokens, 24000, "extractLiveContextTokens 应识别 context_compacted post");

    endRun(run);
    await new Promise((r) => setTimeout(r, 40));

    const evs = sseRes.sseEvents().map((x) => x.ev);
    const swEv = evs.find((e) => e.type === "session_switched");
    assert.ok(swEv, "init(switchedFrom) 必须发射 session_switched");
    assert.equal(swEv.fromSessionId, sOld);
    assert.equal(swEv.sessionId, sNew);

    assert.ok(evs.some((e) => e.type === "compacting" && e.runId === run.id), "compact(running) 应投影为 compacting");
    assert.ok(evs.some((e) => e.type === "compacted" && e.post === 4096), "compact(completed) 应投影为 compacted");
    assert.ok(evs.some((e) => e.type === "compacted" && e.post === 24000), "context_compacted 应投影为 compacted");

    const tasksEvs = evs.filter((e) => e.type === "tasks" && e.sessionId === sNew);
    assert.equal(tasksEvs.length, 2, "plan_steps 应投影为标准 tasks 事件");
    assert.deepEqual(tasksEvs[0].tasks.map((t) => [t.subject, t.status]), [
      ["定位缺陷", "completed"],
      ["修改代码", "in_progress"],
      ["回归测试", "pending"],
    ]);

    // 归约全部补丁并逐帧记录 sh_1 运行态输出预览与进度摘要
    let doc = { schemaEpoch: 1, blocks: [] };
    const shPreviews = [];
    let sawProgressSummary = false;
    for (const e of evs) {
      doc = mod.applyNativePatch(doc, e);
      if (e.type === "update_block" && Array.isArray(e.patch?.entryPatches)) {
        const ep = e.patch.entryPatches.find((it) => it && it.id === "sh_1");
        if (ep && !ep.status && typeof ep.outputPreview === "string") shPreviews.push(ep.outputPreview);
        if (ep && ep.summary === "正在汇总测试结果") sawProgressSummary = true;
      }
    }

    for (const b of doc.blocks) {
      assert.ok(ANDROID_KNOWN_BLOCKS.has(b.type), `块类型 ${b.type} 必须属于 Android BlockCodec 已知白名单`);
    }

    const resetNotes = doc.blocks.filter((b) => b.type === "note" && b.noteKey === "switched_from");
    assert.equal(resetNotes.length, 1, "init(switchedFrom) 与 session_rollout_reset note 必须去重为单个提示块");
    assert.match(resetNotes[0].text, /历史会话上下文已重置/);

    const cmpNotes = doc.blocks.filter((b) => b.type === "note" && b.kind === "compact");
    assert.equal(cmpNotes.length, 2, "compact(running->completed) 合并为 1 块，context_compacted 为第 2 块");
    assert.match(cmpNotes[0].text, /4,096/);
    assert.match(cmpNotes[1].text, /120,000 → 24,000/);

    const planRawNote = doc.blocks.find((b) => b.type === "note" && b.noteKey === "plan:plan_1");
    assert.equal(planRawNote, undefined, "plan_delta 不得退化为灰色纯文本 note 块");
    assert.ok(doc.blocks.some((b) => b.type === "paragraph" && b.variant === "heading" && b.text === "实施计划"), "plan_delta 标题必须解析为 heading 块");
    assert.ok(doc.blocks.some((b) => b.type === "paragraph" && b.variant === "list" && b.marker === "1." && b.text.includes("检查模块") && (b.spans || []).some((sp) => (sp.k || sp.kind) === "bold")), "plan_delta 有序列表与加粗必须解析为带样式的 Markdown 块");
    assert.ok(doc.blocks.some((b) => b.type === "table" && Array.isArray(b.headers) && b.headers[0] === "项"), "plan_delta 表格必须解析为 table 块");
    assert.ok(doc.blocks.some((b) => b.type === "code" && b.lang === "js" && String(b.code || "").includes("const ok = true;")), "plan_delta 代码块必须解析为 code 块");
    const footBlk = doc.blocks.find((b) => b.type === "msg_footer" && b.role === "assistant");
    assert.ok(footBlk && String(footBlk.copyText || "").includes("## 实施计划") && String(footBlk.copyText || "").includes("所有改动已完成。"), "Plan Markdown 内容必须纳入消息复制文本且与后续正文不粘连");

    const stepsNotes = doc.blocks.filter((b) => b.type === "note" && b.noteKey === "plan_steps");
    assert.equal(stepsNotes.length, 1, "多次 plan_steps 必须原地更新单个块不重复堆积");
    assert.match(stepsNotes[0].text, /3\/3/);
    assert.match(stepsNotes[0].text, /✓ 回归测试/);

    const diffNotes = doc.blocks.filter((b) => b.type === "note" && b.kind === "diff");
    const diffCodes = doc.blocks.filter((b) => b.type === "code" && b.lang === "diff");
    assert.equal(diffNotes.length, 1, "同轮多次 diff 摘要应原地更新");
    assert.equal(diffCodes.length, 1, "同轮多次 diff 代码块应原地替换不重复");
    assert.match(diffNotes[0].text, /2 个文件/);
    assert.match(diffNotes[0].text, /\+7 -1/);
    assert.match(diffNotes[0].text, /\/tmp\/codex-turn-1\.patch/);
    assert.match(diffCodes[0].code, /\+new2/);
    assert.equal(diffCodes[0].truncated, true);

    assert.ok(shPreviews.length >= 2, "command_delta 与 tool_update 应推送多个增量预览帧");
    for (let i = 1; i < shPreviews.length; i++) {
      assert.ok(shPreviews[i].startsWith(shPreviews[i - 1]), `第 ${i} 帧输出预览不得回退覆写前帧`);
    }
    assert.equal(shPreviews.at(-1), "pass A\npass B\npass B2\npass C\n", "所有高频分片必须无损拼接");
    assert.equal(sawProgressSummary, true, "tool_progress 应原地更新工具摘要");

    const revNote = doc.blocks.find((b) => b.type === "note" && b.noteKey === "review:rev_1");
    assert.ok(revNote && revNote.text.includes("LGTM"));
  } finally {
    if (run.pendTimer) clearTimeout(run.pendTimer);
    RUNS.delete(run.id);
    sseRes?.destroy();
  }
});

test("native.mjs + ui-blocks.js: 动态助手名称（Codex 模式渲染 Codnexture，AGY 模式保持 Antigravity 零回归）", async () => {
  const projDir = path.join(PATHS.projects, "test-codex-assistant-name");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "codex-dyn-name-1";
  const file = path.join(projDir, `${sid}.jsonl`);
  fs.writeFileSync(file, [
    JSON.stringify({ type: "user", uuid: "u1", cwd: CFG.workspace, message: { role: "user", content: "你好" } }),
    JSON.stringify({ type: "assistant", uuid: "a1", message: { role: "assistant", content: [{ type: "text", text: "你好！" }] } }),
  ].join("\n") + "\n");

  const prevEngine = CFG.engine;
  const prevAppName = CFG.appName;
  const prevEnvApp = process.env.CCAPP_APP_NAME;

  try {
    // 1) AGY 模式默认严格返回 Antigravity
    delete CFG.engine;
    delete CFG.appName;
    delete process.env.CCAPP_APP_NAME;
    bindAgyEnginePorts();
    assert.equal(getEngineName(), "agy");
    const agyPage = await buildNativeSessionPage(file, { id: sid, cwd: CFG.workspace, mergeProse: true });
    const agyHdr = agyPage.blocks.find((b) => b.type === "msg_header" && b.role === "assistant");
    const agyUser = agyPage.blocks.find((b) => b.type === "msg_header" && b.role === "user");
    assert.equal(agyHdr.label, "Antigravity");
    assert.equal(agyUser.label, "你");

    // 2) Codex 引擎绑定模式自动渲染 Codnexture（历史页 + replayLiveBlocks）
    const agyPorts = requireEnginePorts();
    bindEnginePorts(null);
    bindEnginePorts({ ...agyPorts, name: "codex" });
    assert.equal(getEngineName(), "codex");
    const codexPage = await buildNativeSessionPage(file, { id: sid, cwd: CFG.workspace, mergeProse: true });
    assert.equal(codexPage.blocks.find((b) => b.type === "msg_header" && b.role === "assistant").label, "Codnexture");
    assert.equal(codexPage.blocks.find((b) => b.type === "msg_header" && b.role === "user").label, "你");

    const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode, timeout: 50 });
    const liveBlocks = replayLiveBlocks({ mod, epoch: 1 }, "r_dyn_1", sid, [
      { type: "run_start", text: "hello" },
      { type: "delta", text: "hi" },
    ], { cwd: CFG.workspace });
    assert.equal(liveBlocks.find((b) => b.type === "msg_header" && b.role === "assistant").label, "Codnexture");

    // 2b) 即使端口为 agy，CFG.engine = "codex" 同样生效
    bindEnginePorts(null);
    bindAgyEnginePorts();
    CFG.engine = "codex";
    const cfgCodexPage = await buildNativeSessionPage(file, { id: sid, cwd: CFG.workspace, mergeProse: true });
    assert.equal(cfgCodexPage.blocks.find((b) => b.type === "msg_header" && b.role === "assistant").label, "Codnexture");

    // 3) CFG.appName 显式覆盖优先，且沙箱 defaultAssistantName 直接生效
    CFG.appName = "Codex";
    const overridePage = await buildNativeSessionPage(file, { id: sid, cwd: CFG.workspace, mergeProse: true });
    assert.equal(overridePage.blocks.find((b) => b.type === "msg_header" && b.role === "assistant").label, "Codex");

    const sbMod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode, timeout: 50, assistantName: "Codnexture" });
    const sbBlocks = sbMod.itemsToBlocks([{ role: "assistant", text: "ok" }]).blocks;
    assert.equal(sbBlocks.find((b) => b.type === "msg_header" && b.role === "assistant").label, "Codnexture");
  } finally {
    if (prevEngine === undefined) delete CFG.engine; else CFG.engine = prevEngine;
    if (prevAppName === undefined) delete CFG.appName; else CFG.appName = prevAppName;
    if (prevEnvApp === undefined) delete process.env.CCAPP_APP_NAME; else process.env.CCAPP_APP_NAME = prevEnvApp;
    bindEnginePorts(null);
    bindAgyEnginePorts();
    fs.rmSync(file, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("work-island-core.mjs: 识别 Codex 工具（ApplyPatch/WebSearch/McpTool/SubAgent/requestUserInput/elicitation）与 compact/plan_steps/plan_delta", () => {
  const sent = [];
  let curLang = "zh";
  const core = createWorkIsland({
    onFrame: (f) => sent.push(f),
    runs: () => [{ id: "r_cx", sessionId: "thr_cx_1", startedAt: 1000, ended: false }],
    lang: () => curLang,
    throttleMs: 0,
  });

  core.handleEvent({ type: "run_start", id: "r_cx", sessionId: "thr_cx_1", startedAt: 1000 });

  // ApplyPatch -> writing / 改文件
  core.handleEvent({ type: "tool_use", runId: "r_cx", name: "ApplyPatch", input: { files: ["/secret/a.ts"] } });
  assert.equal(sent.at(-1).state, "writing");
  assert.equal(sent.at(-1).title, "改文件");
  assert.ok(!sent.at(-1).text.includes("secret"), "不得泄露文件路径");

  // ImageView / Sleep / ImageGeneration / WebSearch / McpTool / SubAgent
  core.handleEvent({ type: "tool_use", runId: "r_cx", name: "ImageView" });
  assert.equal(sent.at(-1).state, "reading");
  assert.equal(sent.at(-1).title, "看图片");

  core.handleEvent({ type: "tool_use", runId: "r_cx", name: "WebSearch" });
  assert.equal(sent.at(-1).state, "searching");

  core.handleEvent({ type: "tool_use", runId: "r_cx", name: "McpTool" });
  assert.equal(sent.at(-1).state, "working");
  assert.equal(sent.at(-1).title, "调用扩展");

  core.handleEvent({ type: "tool_use", runId: "r_cx", name: "SubAgent" });
  assert.equal(sent.at(-1).state, "subtask");
  assert.equal(sent.at(-1).title, "子任务");

  // plan_delta -> planning（脱敏不泄内容）
  core.handleEvent({ type: "plan_delta", runId: "r_cx", text: "SECRET_PLAN_TEXT" });
  assert.equal(sent.at(-1).state, "planning");
  assert.equal(sent.at(-1).title, "制定计划");
  assert.ok(!sent.at(-1).text.includes("SECRET_PLAN_TEXT"));

  // plan_steps -> planning + todoDone/todoTotal 进度投影
  core.handleEvent({
    type: "plan_steps",
    runId: "r_cx",
    threadId: "thr_cx_1",
    plan: [
      { step: "s1", status: "completed" },
      { step: "s2", status: "inProgress" },
      { step: "s3", status: "pending" },
    ],
  });
  assert.equal(sent.at(-1).state, "planning");
  assert.equal(sent.at(-1).text, "清单 1/3");
  assert.equal(sent.at(-1).todoDone, 1);
  assert.equal(sent.at(-1).todoTotal, 3);

  // compact running -> thinking/整理上下文；completed -> working/继续
  core.handleEvent({ type: "compact", runId: "r_cx", status: "running" });
  assert.equal(sent.at(-1).state, "thinking");
  assert.equal(sent.at(-1).title, "整理上下文");

  core.handleEvent({ type: "compact", runId: "r_cx", status: "completed" });
  assert.equal(sent.at(-1).state, "working");

  // item/tool/requestUserInput（作为 perm_request 与 tool_use）-> 紧急 waiting 且不被普通事件覆盖
  core.handleEvent({ type: "perm_request", id: "p_q1", runId: "r_cx", sessionId: "thr_cx_1", tool: "item/tool/requestUserInput" });
  assert.equal(sent.at(-1).state, "waiting");
  assert.equal(sent.at(-1).text, "等你回答问题");

  const lenBeforeBlocked = sent.length;
  core.handleEvent({ type: "compact", runId: "r_cx", status: "running" });
  core.handleEvent({ type: "plan_delta", runId: "r_cx", text: "ignored while waiting" });
  assert.equal(sent.length, lenBeforeBlocked, "等待回答期间 compact/plan_delta 不得覆写 waiting");

  core.handleEvent({ type: "perm_resolved", id: "p_q1", runId: "r_cx", behavior: "allow" });
  assert.equal(sent.at(-1).state, "working");

  // 英文文案验证 mcpServer/elicitation/request 与 ApplyPatch
  curLang = "en";
  core.handleEvent({ type: "tool_use", runId: "r_cx", name: "ApplyPatch" });
  assert.equal(sent.at(-1).title, "Editing");
  assert.equal(sent.at(-1).state, "writing");

  core.handleEvent({ type: "perm_request", id: "p_el", runId: "r_cx", sessionId: "thr_cx_1", tool: "mcpServer/elicitation/request" });
  assert.equal(sent.at(-1).state, "waiting");
  assert.equal(sent.at(-1).text, "Waiting for approval: a form");

  core.handleEvent({ type: "perm_resolved", id: "p_el", runId: "r_cx", behavior: "allow" });
  core.handleEvent({ type: "context_compacted", runId: "r_cx" });
  assert.equal(sent.at(-1).state, "working");

  core.stop(false, false);
});

test("pathnote.mjs: ApplyPatch 与 FileChange 纳入 WRITE_TOOLS 并识别 file_path / files[] / changes[]", () => {
  const W = "/data/user/0/ha.chi.neo/files/home/workspace";
  const asst = (content, extra = {}) => ({ type: "assistant", message: { role: "assistant", content }, ...extra });

  const w = pathWatch();
  w.feed(asst([
    { type: "tool_use", id: "ap1", name: "ApplyPatch", input: { files: [`${W}/src/one.ts`, `${W}/src/two.ts`] } },
    { type: "tool_use", id: "ap2", name: "ApplyPatch", input: { changes: [{ path: `${W}/src/three.ts` }] } },
    { type: "tool_use", id: "fc1", name: "FileChange", input: { file_path: `${W}/src/four.ts` } },
    { type: "tool_use", id: "ap_sub", name: "ApplyPatch", input: { files: [`${W}/src/ignored.ts`] } },
  ]));
  // 子代理 ApplyPatch 不应计入
  const wSub = pathWatch();
  wSub.feed(asst([{ type: "tool_use", id: "sub1", name: "ApplyPatch", input: { files: [`${W}/src/sub.ts`] } }], { parent_tool_use_id: "p1" }));
  wSub.feed(asst([{ type: "text", text: "改了 sub.ts" }]));
  assert.deepEqual(wSub.lazy(), []);

  w.feed(asst([{ type: "text", text: `已修改one.ts与src/two.ts与three.ts，以及完整路径 ${W}/src/four.ts。` }]));
  assert.deepEqual(
    w.lazy().map((x) => [x.said, x.file]),
    [
      ["one.ts", `${W}/src/one.ts`],
      ["src/two.ts", `${W}/src/two.ts`],
      ["three.ts", `${W}/src/three.ts`],
    ],
  );
  // [41] 带边界可被原生 ui-blocks.js 自动链接的提及不发冗余提醒
  const wLinked = pathWatch();
  wLinked.feed(asst([{ type: "tool_use", id: "ap_l", name: "ApplyPatch", input: { files: [`${W}/src/one.ts`] } }]));
  wLinked.feed(asst([{ type: "text", text: "已修改 `one.ts`。" }]));
  assert.deepEqual(wLinked.lazy(), []);
  settlePathNote("codex-pn-1", w);
  const note = takePathNote("codex-pn-1");
  assert.match(note, /one\.ts → \/data\/user\/0\/ha\.chi\.neo\/files\/home\/workspace\/src\/one\.ts/);
  assert.equal(takePathNote("codex-pn-1"), "");
});

test("Audit4 P1-1: ui-blocks summarizeToolInput 对 Codex/MCP/Plan/Patch 权限入参产出清晰摘要且零裸 JSON 泄漏", () => {
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode, timeout: 50 });
  assert.equal(
    mod.summarizeToolInput("mcpServer/elicitation/request", { message: "请输入 API Token", serverName: "github", requestedSchema: { type: "object" } }, "/ws"),
    "请输入 API Token",
  );
  assert.equal(
    mod.summarizeToolInput("mcpServer/elicitation/request", { serverName: "linear", requestedSchema: { type: "object" } }, "/ws"),
    "linear",
  );
  assert.equal(
    mod.summarizeToolInput("item/permissions/requestApproval", { reason: "允许写入缓存目录", permissions: { fileSystem: { write: ["/tmp"] } } }, "/ws"),
    "允许写入缓存目录",
  );
  assert.equal(
    mod.summarizeToolInput("item/permissions/requestApproval", { permissions: { fileSystem: { write: ["/tmp"] }, network: { enabled: true } } }, "/ws"),
    "fileSystem, network",
  );
  assert.equal(
    mod.summarizeToolInput("mcp:github/create_issue", { server: "github", tool: "create_issue", arguments: { title: "bug" } }, "/ws"),
    "github/create_issue",
  );
  assert.equal(
    mod.summarizeToolInput("mcp:github/create_issue", { reason: "创建追踪单", arguments: { title: "bug" } }, "/ws"),
    "创建追踪单",
  );
  assert.equal(
    mod.summarizeToolInput("ApplyPatch", { changes: [], grantRoot: "/ws/src/app" }, "/ws"),
    "src/app",
  );
  assert.equal(
    mod.summarizeToolInput("ApplyPatch", { changes: [], reason: "批量更新配置文件" }, "/ws"),
    "批量更新配置文件",
  );
  assert.equal(
    mod.summarizeToolInput("ApplyPatch", { changes: [], missingDiff: true }, "/ws"),
    "",
  );
  assert.equal(
    mod.summarizeToolInput("ExitPlanMode", { plan: "\n# 修复分页死循环\n1. 增加计数上限" }, "/ws"),
    "修复分页死循环",
  );
  assert.equal(
    mod.summarizeToolInput("exit_plan_mode", { allowedPrompts: [{ tool: "Bash", prompt: "test" }] }, "/ws"),
    "",
  );
  assert.equal(
    mod.summarizeToolInput("item/tool/requestUserInput", { questions: [{ header: "选择数据库", prompt: "使用哪种存储？" }] }, "/ws"),
    "选择数据库",
  );
  assert.equal(
    mod.summarizeToolInput("item/tool/requestUserInput", { questions: [{ prompt: "请输入部署环境" }] }, "/ws"),
    "请输入部署环境",
  );
});

test("Bug 2 回归：work-island-core 遇到 willRetry 与非致命错误不锁死在出错态，致命错误下 run_busy/perm_resolved 不翻回 working", async () => {
  const sent = [];
  let runs = [{ id: "r_retry", sessionId: "s_retry", startedAt: 1000, ended: false, perms: [] }];
  const core = createWorkIsland({
    send: (action, title, text, since, state) => sent.push({ action, title, text, since, state }),
    runs: () => runs,
    lang: () => "zh",
    clock: () => 5000,
    graceMs: 10,
    idleMs: 30,
    throttleMs: 0,
  });

  core.handleEvent({ type: "run_start", id: "r_retry", sessionId: "s_retry", startedAt: 1000 });
  core.handleEvent({ type: "error", runId: "r_retry", willRetry: true, message: "Reconnecting... 1/5" });
  assert.equal(core.active.failed, false, "willRetry 不得把 active.failed 置真");
  assert.equal(sent.at(-1).title, "重试中");
  assert.equal(sent.at(-1).state, "thinking");

  // 恢复后继续输出文本和工具，且非致命错误（steer_failed / store_write_failed / perm_mode_switch_failed）不破坏正常流
  core.handleEvent({ type: "text_delta", runId: "r_retry", text: "ok" });
  assert.equal(sent.at(-1).state, "writing");
  assert.equal(sent.at(-1).title, "写回复");
  core.handleEvent({ type: "error", runId: "r_retry", kind: "steer_failed", message: "TURN_ENDED_BEFORE_STEER" });
  core.handleEvent({ type: "error", runId: "r_retry", kind: "store_write_failed", message: "disk full" });
  core.handleEvent({ type: "error", runId: "r_retry", kind: "perm_mode_switch_failed", recoverable: true, message: "rejected" });
  assert.equal(core.active.failed, false);
  assert.equal(sent.at(-1).state, "writing");

  // 正常结束应翻绿 DONE，而非错误态
  runs = [];
  core.handleEvent({ type: "run_end", runId: "r_retry" });
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(core.snapshot().action, "DONE");
  assert.equal(core.snapshot().state, "done");

  // 致命错误后 run_busy / tool_update / perm_resolved 不得把状态覆盖回 working
  runs = [{ id: "r_fatal", sessionId: "s_fatal", startedAt: 6000, ended: false, perms: [] }];
  core.handleEvent({ type: "run_start", id: "r_fatal", sessionId: "s_fatal", startedAt: 6000 });
  core.handleEvent({ type: "perm_request", id: "p1", runId: "r_fatal", tool: "Bash" });
  core.handleEvent({ type: "error", runId: "r_fatal", message: "fatal crash" });
  assert.equal(core.active.failed, true);
  assert.equal(sent.at(-1).state, "error");
  core.handleEvent({ type: "run_busy", runId: "r_fatal" });
  core.handleEvent({ type: "perm_resolved", id: "p1", runId: "r_fatal" });
  assert.equal(sent.at(-1).state, "error", "致命错误后 perm_resolved/run_busy 不得覆盖 error 态");
  core.stop(false, false);
});

test("Bug 2 回归：ui-blocks.js 对 willRetry 错误不渲染红错块、不关闭活跃工具组，并原地更新重连提示", () => {
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode, timeout: 50 });
  const st = mod.createLiveTurnState("r_ui_retry", "s_ui_retry", 1, { compactToolPatches: true, cwd: "/ws" });
  let doc = { schemaEpoch: 1, blocks: [] };
  const feed = (ev) => {
    const patches = mod.reduceLiveEvent(st, ev);
    for (const p of patches) doc = mod.applyNativePatch(doc, p);
    return patches;
  };

  feed({ type: "run_start", runId: "r_ui_retry", sessionId: "s_ui_retry" });
  feed({ type: "tool_use", id: "t1", name: "Bash", input: { command: "echo hi" } });
  const grpBlock = doc.blocks.find((b) => b.type === "tool_group");
  assert.ok(grpBlock, "工具调用应打开 tool_group");

  feed({ type: "error", willRetry: true, message: "Reconnecting... 1/5" });
  const notes1 = doc.blocks.filter((b) => b.type === "note");
  assert.equal(notes1.length, 1, "willRetry 应产生非错误 note 块");
  assert.equal(notes1[0].kind, "info", "willRetry 不得渲染为 red error 块");
  assert.equal(notes1[0].noteKey, "reconnecting");
  assert.equal(notes1[0].text, "Reconnecting... 1/5");

  feed({ type: "error", willRetry: true, message: "Reconnecting... 2/5" });
  const notes2 = doc.blocks.filter((b) => b.type === "note");
  assert.equal(notes2.length, 1, "第二次 willRetry 应原地更新同一重连提示块，不重复追加");
  assert.equal(notes2[0].text, "Reconnecting... 2/5");
  assert.equal(notes2[0].kind, "info");

  // 重连成功后原工具组的 tool_result 仍能走完整 tool_group 更新把状态翻成 done
  feed({ type: "tool_result", id: "t1", ok: true, text: "hi" });
  const grpAfter = doc.blocks.find((b) => b.blockId === grpBlock.blockId);
  assert.ok(grpAfter, "原工具组应保留");
  assert.equal(grpAfter.items[0].status, "done", "willRetry 不得截断原工具组，tool_result 应把条目翻成 done");
  assert.equal(grpAfter.status, "done", "工具组整体状态应翻成 done，不得滞留运行中");
});
