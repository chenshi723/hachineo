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
import {
  _resetNativeForTest,
  getSchemaEpoch,
  highlightCode,
  loadUiBlocksSandbox,
  maybeHotReload,
  replayLiveBlocks,
  routeNative,
} from "../gw/native.mjs";
import { flushAllPending, writeNativeClient } from "../gw/bus.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const HERE = path.dirname(fileURLToPath(import.meta.url));
const UI_BLOCKS_SRC = fs.readFileSync(path.join(HERE, "..", "gw", "ui-blocks.js"), "utf8");
const plain = (v) => JSON.parse(JSON.stringify(v));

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
          try { evs.push({ id, ev: JSON.parse(data) }); } catch {}
        }
      }
      return evs;
    },
  });
}

function makeMockReq(method, urlPath) {
  const req = Readable.from([]);
  req.method = method;
  req.url = urlPath;
  req.headers = {};
  return req;
}

test("回归：GET /api/native/session/:id 后连续 delta 合并入 run.log 时 skipRunId 不得重复拼接文本", async () => {
  const projDir = path.join(PATHS.projects, "test-native-race-1");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "native-race-delta-merge";
  const file = path.join(projDir, `${sid}.jsonl`);
  fs.writeFileSync(file, JSON.stringify({
    type: "user", uuid: "u-race-0", cwd: CFG.workspace, message: { role: "user", content: "hi" },
  }) + "\n");

  _resetNativeForTest();
  const run = {
    id: "r_race_merge", sessionId: sid, cwd: CFG.workspace, text: "q",
    startedAt: Date.now(), log: [], ended: false, pend: null, pendTimer: null,
  };
  RUNS.set(run.id, run);
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
  let sse1 = null, sse2 = null;

  try {
    runEmit(run, { type: "run_start", text: "q" });
    runEmit(run, { type: "delta", text: "Para 1.\n\n" });

    const r1 = makeMockRes();
    await routeNative(makeMockReq("GET", `/api/native/session/${sid}`), r1, new URL(`http://127.0.0.1/api/native/session/${sid}`), `/api/native/session/${sid}`);
    assert.equal(r1.statusCode, 200);
    const page1 = r1.json();

    // 紧接着同一条 delta 被 record() 原地合并进 run.log[last].text，再做第二次快照与续传
    runEmit(run, { type: "delta", text: "Para 2.\n\n" });
    const r2 = makeMockRes();
    await routeNative(makeMockReq("GET", `/api/native/session/${sid}`), r2, new URL(`http://127.0.0.1/api/native/session/${sid}`), `/api/native/session/${sid}`);
    assert.equal(r2.statusCode, 200);
    const page2 = r2.json();

    runEmit(run, { type: "delta", text: "Para 3." });

    sse1 = makeMockRes();
    const u1 = `/api/native/events?focus=${sid}&since=${encodeURIComponent(`${page1.busBoot}.${page1.busSeq}`)}&skipRunId=${encodeURIComponent(run.id)}`;
    await routeNative(makeMockReq("GET", u1), sse1, new URL("http://127.0.0.1" + u1), "/api/native/events");
    let doc1 = { schemaEpoch: page1.schemaEpoch, blocks: page1.blocks };
    for (const x of sse1.sseEvents()) doc1 = mod.applyNativePatch(doc1, x.ev);

    sse2 = makeMockRes();
    const u2 = `/api/native/events?focus=${sid}&since=${encodeURIComponent(`${page2.busBoot}.${page2.busSeq}`)}&skipRunId=${encodeURIComponent(run.id)}`;
    await routeNative(makeMockReq("GET", u2), sse2, new URL("http://127.0.0.1" + u2), "/api/native/events");
    let doc2 = { schemaEpoch: page2.schemaEpoch, blocks: page2.blocks };
    for (const x of sse2.sseEvents()) doc2 = mod.applyNativePatch(doc2, x.ev);

    const prose1 = doc1.blocks.filter((b) => b.msgId === `live:${run.id}:a1` && (b.type === "msg_prose" || b.type === "paragraph")).map((b) => b.text).join("\n\n");
    const prose2 = doc2.blocks.filter((b) => b.msgId === `live:${run.id}:a1` && (b.type === "msg_prose" || b.type === "paragraph")).map((b) => b.text).join("\n\n");
    assert.equal(prose1, "Para 1.\n\nPara 2.\n\nPara 3.");
    assert.equal(prose2, "Para 1.\n\nPara 2.\n\nPara 3.");
    assert.deepEqual(plain(doc1.blocks), plain(doc2.blocks));
  } finally {
    if (run.pendTimer) clearTimeout(run.pendTimer);
    RUNS.delete(run.id);
    sse1?.destroy();
    sse2?.destroy();
    fs.rmSync(file, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("回归：GET /api/native/session/:id 后运行在 /api/native/events 建连前 endRun 结束时不得擦除历史段落或卡在 streaming", async () => {
  const projDir = path.join(PATHS.projects, "test-native-race-2");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "native-race-endrun";
  const file = path.join(projDir, `${sid}.jsonl`);
  fs.writeFileSync(file, JSON.stringify({
    type: "user", uuid: "u-race-1", cwd: CFG.workspace, message: { role: "user", content: "hi" },
  }) + "\n");

  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });

  // Case A: delta + endRun between session fetch and events connect
  {
    _resetNativeForTest();
    const run = {
      id: "r_race_end_a", sessionId: sid, cwd: CFG.workspace, text: "q",
      startedAt: Date.now(), log: [], ended: false, pend: null, pendTimer: null,
    };
    RUNS.set(run.id, run);
    let sseRes = null;
    try {
      runEmit(run, { type: "run_start", text: "q" });
      runEmit(run, { type: "delta", text: "First paragraph.\n\n" });
      runEmit(run, { type: "delta", text: "Second paragraph." });

      const pRes = makeMockRes();
      await routeNative(makeMockReq("GET", `/api/native/session/${sid}`), pRes, new URL(`http://127.0.0.1/api/native/session/${sid}`), `/api/native/session/${sid}`);
      const page = pRes.json();

      runEmit(run, { type: "delta", text: "\n\nThird paragraph." });
      endRun(run);

      const evUrl = `/api/native/events?focus=${sid}&since=${encodeURIComponent(`${page.busBoot}.${page.busSeq}`)}&skipRunId=${encodeURIComponent(page.liveRunId)}`;
      sseRes = makeMockRes();
      await routeNative(makeMockReq("GET", evUrl), sseRes, new URL("http://127.0.0.1" + evUrl), "/api/native/events");

      let doc = { schemaEpoch: page.schemaEpoch, blocks: page.blocks };
      for (const x of sseRes.sseEvents()) doc = mod.applyNativePatch(doc, x.ev);

      const prose = doc.blocks.filter((b) => b.msgId === `live:${run.id}:a1` && (b.type === "msg_prose" || b.type === "paragraph")).map((b) => b.text).join("\n\n");
      const head = doc.blocks.find((b) => b.blockId === `live:${run.id}:a1:head`);
      const foot = doc.blocks.find((b) => b.blockId === `live:${run.id}:a1:foot`);
      assert.equal(prose, "First paragraph.\n\nSecond paragraph.\n\nThird paragraph.");
      assert.equal(head?.streaming, false);
      assert.ok(foot, "run_end 后必须补全 msg_footer");
    } finally {
      if (run.pendTimer) clearTimeout(run.pendTimer);
      RUNS.delete(run.id);
      sseRes?.destroy();
    }
  }

  // Case B: immediate endRun right after session fetch
  {
    _resetNativeForTest();
    const run = {
      id: "r_race_end_b", sessionId: sid, cwd: CFG.workspace, text: "q",
      startedAt: Date.now(), log: [], ended: false, pend: null, pendTimer: null,
    };
    RUNS.set(run.id, run);
    let sseRes = null;
    try {
      runEmit(run, { type: "run_start", text: "q" });
      runEmit(run, { type: "delta", text: "Only paragraph." });

      const pRes = makeMockRes();
      await routeNative(makeMockReq("GET", `/api/native/session/${sid}`), pRes, new URL(`http://127.0.0.1/api/native/session/${sid}`), `/api/native/session/${sid}`);
      const page = pRes.json();

      endRun(run);

      const evUrl = `/api/native/events?focus=${sid}&since=${encodeURIComponent(`${page.busBoot}.${page.busSeq}`)}&skipRunId=${encodeURIComponent(page.liveRunId)}`;
      sseRes = makeMockRes();
      await routeNative(makeMockReq("GET", evUrl), sseRes, new URL("http://127.0.0.1" + evUrl), "/api/native/events");

      let doc = { schemaEpoch: page.schemaEpoch, blocks: page.blocks };
      for (const x of sseRes.sseEvents()) doc = mod.applyNativePatch(doc, x.ev);

      const head = doc.blocks.find((b) => b.blockId === `live:${run.id}:a1:head`);
      const foot = doc.blocks.find((b) => b.blockId === `live:${run.id}:a1:foot`);
      assert.equal(head?.streaming, false, "run_end 后 head.streaming 必须转为 false");
      assert.ok(foot, "run_end 后必须生成 msg_footer");
    } finally {
      if (run.pendTimer) clearTimeout(run.pendTimer);
      RUNS.delete(run.id);
      sseRes?.destroy();
    }
  }

  fs.rmSync(file, { force: true });
  fs.rmSync(projDir, { recursive: true, force: true });
});

test("回归：/api/native/events 无论 focus 是否指向其他会话都必须透传 session_created", async () => {
  _resetNativeForTest();
  const run = {
    id: "r_sess_created_pt", sessionId: "sid-newly-created", cwd: CFG.workspace, text: "hi",
    startedAt: Date.now(), log: [], ended: false, pend: null, pendTimer: null,
  };
  RUNS.set(run.id, run);
  let sseOtherFocus = null;
  let sseBlankFocus = null;
  try {
    sseOtherFocus = makeMockRes();
    await routeNative(
      makeMockReq("GET", "/api/native/events?focus=sid-other-focused"),
      sseOtherFocus,
      new URL("http://127.0.0.1/api/native/events?focus=sid-other-focused"),
      "/api/native/events",
    );
    sseBlankFocus = makeMockRes();
    await routeNative(
      makeMockReq("GET", "/api/native/events"),
      sseBlankFocus,
      new URL("http://127.0.0.1/api/native/events"),
      "/api/native/events",
    );

    runEmit(run, { type: "session_created", sessionId: "sid-newly-created", runId: run.id, cwd: CFG.workspace });

    const hitOther = sseOtherFocus.sseEvents().find((x) => x.ev?.type === "session_created");
    const hitBlank = sseBlankFocus.sseEvents().find((x) => x.ev?.type === "session_created");
    assert.ok(hitOther, "focus 指向其他会话时也必须收到 session_created");
    assert.equal(hitOther.ev.sessionId, "sid-newly-created");
    assert.equal(hitOther.ev.runId, run.id);
    assert.ok(hitBlank, "无 focus（新对话页）时也必须收到 session_created");
    assert.equal(hitBlank.ev.sessionId, "sid-newly-created");
  } finally {
    if (run.pendTimer) clearTimeout(run.pendTimer);
    RUNS.delete(run.id);
    sseOtherFocus?.destroy();
    sseBlankFocus?.destroy();
  }
});

test("R-35 回归：GET /api/native/session/:id 与 /api/native/events?since=&skipRunId= 之间发生 sub_progress/sub_text/sub_resume/sub_done + endRun 时 ToolGroupBlock 精确收敛且无双拼接/状态回退", async () => {
  const projDir = path.join(PATHS.projects, "test-native-race-sub");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "native-race-sub-lifecycle";
  const file = path.join(projDir, `${sid}.jsonl`);
  fs.writeFileSync(file, JSON.stringify({
    type: "user", uuid: "u-race-sub-0", cwd: CFG.workspace, message: { role: "user", content: "历史消息" },
  }) + "\n");

  _resetNativeForTest();
  const run = {
    id: "r_race_sub_1", sessionId: sid, cwd: CFG.workspace, text: "派发子代理检查",
    startedAt: Date.now(), log: [], ended: false, pend: null, pendTimer: null,
  };
  RUNS.set(run.id, run);
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
  let sseRes = null;

  try {
    runEmit(run, { type: "run_start", text: "派发子代理检查" });
    runEmit(run, { type: "tool_use", id: "toolu_sub_race_1", name: "invoke_subagent", input: { name: "researcher" } });
    runEmit(run, { type: "tool_result", id: "toolu_sub_race_1", ok: true, isBgLaunch: true, text: "started" });
    runEmit(run, { type: "tool_use", id: "toolu_sub_race_2", name: "invoke_subagent", input: { name: "reviewer" } });
    runEmit(run, { type: "tool_result", id: "toolu_sub_race_2", ok: true, isBgLaunch: true, text: "started-2" });
    runEmit(run, { type: "sub_progress", id: "ag_race_1", toolId: "toolu_sub_race_1", summary: "阶段 1：扫描文件" });
    runEmit(run, { type: "sub_text", id: "ag_race_1", toolId: "toolu_sub_race_1", delta: "|chunk1" });

    // 1) 快照拉取：此时 toolu_sub_race_1 已有阶段 1 摘要与 started|chunk1
    const pRes = makeMockRes();
    await routeNative(
      makeMockReq("GET", `/api/native/session/${sid}`),
      pRes,
      new URL(`http://127.0.0.1/api/native/session/${sid}`),
      `/api/native/session/${sid}`,
    );
    assert.equal(pRes.statusCode, 200);
    const page = pRes.json();
    assert.equal(page.liveRunId, run.id);
    const snapTg = page.blocks.find((b) => b.type === "tool_group" && b.items?.some((it) => it.id === "toolu_sub_race_1"));
    assert.ok(snapTg, "初始快照必须包含后台子代理工具组");
    const snapE1 = snapTg.items.find((it) => it.id === "toolu_sub_race_1");
    assert.equal(snapE1.summary, "阶段 1：扫描文件");
    assert.equal(snapE1.outputPreview, "started|chunk1");
    assert.equal(snapE1.status, "background");

    // 2) 竞态窗口：建连 SSE 前发生 sub_progress / sub_text / sub_resume / sub_done 与 endRun
    runEmit(run, { type: "sub_progress", id: "ag_race_1", toolId: "toolu_sub_race_1", summary: "阶段 2：整理结论" });
    runEmit(run, { type: "sub_text", id: "ag_race_1", toolId: "toolu_sub_race_1", delta: "|chunk2" });
    runEmit(run, { type: "sub_resume", id: "ag_race_1", toolId: "toolu_sub_race_1" });
    runEmit(run, { type: "sub_done", id: "ag_race_1", toolId: "toolu_sub_race_1", status: "completed", ok: true });
    runEmit(run, { type: "sub_progress", id: "ag_race_2", toolId: "toolu_sub_race_2", summary: "审查中" });
    runEmit(run, { type: "sub_done", id: "ag_race_2", toolId: "toolu_sub_race_2", status: "completed", ok: true, summary: "审查通过" });
    const fullLogSnap = structuredClone(run.log);
    endRun(run);

    // 3) 携 since + skipRunId 建连续传并归约
    const evUrl = `/api/native/events?focus=${sid}&since=${encodeURIComponent(`${page.busBoot}.${page.busSeq}`)}&skipRunId=${encodeURIComponent(page.liveRunId)}`;
    sseRes = makeMockRes();
    await routeNative(makeMockReq("GET", evUrl), sseRes, new URL("http://127.0.0.1" + evUrl), "/api/native/events");
    const evs = sseRes.sseEvents();
    assert.equal(evs[0].ev.type, "hello");
    assert.equal(evs[0].ev.resume, true, "快照 + 缓冲完好时必须走 resume=true 续传");

    let doc = { schemaEpoch: page.schemaEpoch, blocks: page.blocks };
    for (const x of evs) doc = mod.applyNativePatch(doc, x.ev);

    const finalTg = doc.blocks.find((b) => b.type === "tool_group" && b.items?.some((it) => it.id === "toolu_sub_race_1"));
    assert.ok(finalTg, "归约后必须保留 ToolGroupBlock");
    assert.equal(finalTg.status, "done", "endRun 后工具组状态必须收口为 done，不得回退为 background/running");
    const finalE1 = finalTg.items.find((it) => it.id === "toolu_sub_race_1");
    assert.equal(finalE1.summary, "阶段 2：整理结论", "sub_progress 最新摘要必须精确生效");
    assert.equal(finalE1.outputPreview, "started|chunk1|chunk2", "sub_text 增量必须严格单次拼接（零双拼接）");
    assert.equal(finalE1.status, "done", "sub_done 之后状态必须保持 done");
    const finalE2 = finalTg.items.find((it) => it.id === "toolu_sub_race_2");
    assert.equal(finalE2.summary, "审查中");
    assert.equal(finalE2.outputPreview, "审查通过", "sub_done summary 输出必须精确生效一次");
    assert.equal(finalE2.status, "done");

    const head = doc.blocks.find((b) => b.blockId === `live:${run.id}:a1:head`);
    const foot = doc.blocks.find((b) => b.blockId === `live:${run.id}:a1:foot`);
    assert.equal(head?.streaming, false, "endRun 后 head.streaming 必须为 false");
    assert.ok(foot, "endRun 后必须补全 msg_footer");

    // 4) 与从零完整重放 run.log + run_end 的活块逐字段一致
    const stFull = mod.createLiveTurnState(run.id, sid, page.schemaEpoch, { mergeProse: true, compactToolPatches: true, cwd: CFG.workspace });
    let fullDoc = { schemaEpoch: page.schemaEpoch, blocks: [] };
    for (const lev of [...fullLogSnap, { type: "run_end", runId: run.id, sessionId: sid, aborted: false }]) {
      for (const p of mod.reduceLiveEvent(stFull, lev)) fullDoc = mod.applyNativePatch(fullDoc, p);
    }
    const gotLiveBlocks = doc.blocks.filter((b) => String(b.msgId || "").startsWith(`live:${run.id}:`));
    assert.deepEqual(plain(gotLiveBlocks), plain(fullDoc.blocks), "竞态续传最终块状态必须与从零全量重放 100% 等价");
  } finally {
    if (run.pendTimer) clearTimeout(run.pendTimer);
    RUNS.delete(run.id);
    sseRes?.destroy();
    fs.rmSync(file, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("R-81 回归：统一 replayLiveBlocks 在最新页/仅活跃无历史/正向已到底三路输出严格一致，未到底与历史翻页不挂活轮次", async () => {
  const projDir = path.join(PATHS.projects, "test-native-r81-unified-replay");
  fs.mkdirSync(projDir, { recursive: true });
  const sidHist = "native-r81-with-hist";
  const sidLiveOnly = "native-r81-live-only";
  const file = path.join(projDir, `${sidHist}.jsonl`);
  const histLines = Array.from({ length: 18 }, (_, i) => JSON.stringify({
    type: i % 2 === 0 ? "user" : "assistant",
    uuid: `u-r81-${i}`,
    cwd: CFG.workspace,
    message: {
      role: i % 2 === 0 ? "user" : "assistant",
      content: i % 2 === 0 ? `问题 ${i}` : [{ type: "text", text: `回答 ${i}：\n\n第 ${i} 段正文` }],
    },
  }));
  fs.writeFileSync(file, histLines.join("\n") + "\n");

  _resetNativeForTest();
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
  const runHist = {
    id: "r_r81_hist", sessionId: sidHist, cwd: CFG.workspace, text: "活轮次问题",
    startedAt: Date.now(), log: [], ended: false, pend: null, pendTimer: null,
  };
  const runOnly = {
    id: "r_r81_only", sessionId: sidLiveOnly, cwd: CFG.workspace, text: "无历史活轮次",
    startedAt: Date.now(), log: [], ended: false, pend: null, pendTimer: null,
  };
  RUNS.set(runHist.id, runHist);
  RUNS.set(runOnly.id, runOnly);

  try {
    const sampleEvents = [
      { type: "run_start", text: "实时问题" },
      { type: "delta", text: "第一段活文本。\n\n" },
      { type: "tool_use", id: "toolu_r81_1", name: "Read", input: { file_path: "/tmp/a.txt" } },
      { type: "tool_result", id: "toolu_r81_1", ok: true, text: "ok" },
      { type: "delta", text: "第二段收尾。" },
    ];
    for (const ev of sampleEvents) {
      runEmit(runHist, ev);
      runEmit(runOnly, ev);
    }
    flushAllPending();

    const expectedHist = replayLiveBlocks({ mod, epoch: 1 }, runHist.id, sidHist, runHist.log, { mergeProse: true, cwd: CFG.workspace });
    const expectedOnly = replayLiveBlocks({ mod, epoch: 1 }, runOnly.id, sidLiveOnly, runOnly.log, { mergeProse: true, cwd: CFG.workspace });
    assert.ok(expectedHist.length > 0 && expectedOnly.length > 0);

    // 1) 最新页（无 before）挂载活轮次
    const rLatest = makeMockRes();
    await routeNative(makeMockReq("GET", `/api/native/session/${sidHist}`), rLatest, new URL(`http://127.0.0.1/api/native/session/${sidHist}`), `/api/native/session/${sidHist}`);
    const pLatest = rLatest.json();
    const latestLive = pLatest.blocks.filter((b) => String(b.msgId || "").startsWith(`live:${runHist.id}:`));
    assert.deepEqual(plain(latestLive), plain(expectedHist), "最新页活轮次块必须与 replayLiveBlocks 逐字段一致");

    // 1b) 历史翻页（?before=）不得挂载活轮次
    const rOlder = makeMockRes();
    const olderUrl = `/api/native/session/${sidHist}?before=${encodeURIComponent(pLatest.cursor)}`;
    await routeNative(makeMockReq("GET", olderUrl), rOlder, new URL("http://127.0.0.1" + olderUrl), `/api/native/session/${sidHist}`);
    const pOlder = rOlder.json();
    assert.equal(pOlder.blocks.some((b) => String(b.msgId || "").startsWith(`live:${runHist.id}:`)), false, "历史翻页不得误挂活轮次");

    // 2) 仅活跃无历史文件
    const rOnly = makeMockRes();
    await routeNative(makeMockReq("GET", `/api/native/session/${sidLiveOnly}`), rOnly, new URL(`http://127.0.0.1/api/native/session/${sidLiveOnly}`), `/api/native/session/${sidLiveOnly}`);
    assert.equal(rOnly.statusCode, 200);
    const pOnly = rOnly.json();
    assert.equal(pOnly.size, 0);
    assert.equal(pOnly.hasMore, false);
    assert.deepEqual(plain(pOnly.blocks), plain(expectedOnly), "仅活跃无历史分支必须与 replayLiveBlocks 逐字段一致");

    // 3a) 正向翻页未到底（limit 很小导致 hasMoreNewer=true）不得提前挂活轮次
    const rFwdMid = makeMockRes();
    const midUrl = `/api/native/session/${sidHist}?after=0&limit=20`;
    await routeNative(makeMockReq("GET", midUrl), rFwdMid, new URL("http://127.0.0.1" + midUrl), `/api/native/session/${sidHist}`);
    const pFwdMid = rFwdMid.json();
    assert.equal(pFwdMid.hasMoreNewer, true);
    assert.equal(pFwdMid.blocks.some((b) => String(b.msgId || "").startsWith(`live:${runHist.id}:`)), false, "正向未到底时不得提前挂载活轮次");

    // 3b) 正向翻页已到底（hasMoreNewer=false）挂载活轮次
    const rFwdEnd = makeMockRes();
    const endUrl = `/api/native/session/${sidHist}?after=0&limit=400`;
    await routeNative(makeMockReq("GET", endUrl), rFwdEnd, new URL("http://127.0.0.1" + endUrl), `/api/native/session/${sidHist}`);
    const pFwdEnd = rFwdEnd.json();
    assert.equal(pFwdEnd.hasMoreNewer, false);
    const fwdEndLive = pFwdEnd.blocks.filter((b) => String(b.msgId || "").startsWith(`live:${runHist.id}:`));
    assert.deepEqual(plain(fwdEndLive), plain(expectedHist), "正向已到底分支活轮次块必须与 replayLiveBlocks 逐字段一致");
  } finally {
    if (runHist.pendTimer) clearTimeout(runHist.pendTimer);
    if (runOnly.pendTimer) clearTimeout(runOnly.pendTimer);
    RUNS.delete(runHist.id);
    RUNS.delete(runOnly.id);
    fs.rmSync(file, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("R-81 回归：等待前基线、跨 await 代际原子性与正式脚本 5 导出校验（保留探针 2 导出最小面）", async () => {
  const projDir = path.join(PATHS.projects, "test-native-r81-baseline-epoch");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "native-r81-baseline";
  const file = path.join(projDir, `${sid}.jsonl`);
  fs.writeFileSync(file, JSON.stringify({
    type: "user", uuid: "u-r81-base", cwd: CFG.workspace, message: { role: "user", content: "历史" },
  }) + "\n");

  const wsHotFile = path.join(CFG.workspace, "ui-blocks.js");
  const hadHot = fs.existsSync(wsHotFile);
  const prevHot = hadHot ? fs.readFileSync(wsHotFile, "utf8") : null;

  _resetNativeForTest();
  // 1) loadUiBlocksSandbox 通用探针保持 2 导出最小面
  const probeMod = loadUiBlocksSandbox(
    "exports.parseMarkdownBlocks = () => []; exports.itemsToBlocks = () => ({ blocks: [] });",
    { hl: null },
  );
  assert.equal(typeof probeMod.parseMarkdownBlocks, "function");
  assert.equal(typeof probeMod.itemsToBlocks, "function");

  // 2) 正式热重载必须校验全部 5 个运行时导出函数，缺任一活轮次导出则拒绝换代并保留旧版
  fs.writeFileSync(wsHotFile, "exports.parseMarkdownBlocks = () => []; exports.itemsToBlocks = () => ({ blocks: [] });", "utf8");
  const badHot = maybeHotReload({ force: true, withDevBridge: true });
  assert.equal(badHot.reloaded, false, "缺少 createLiveTurnState/reduceLiveEvent/applyNativePatch 的热载脚本必须拒绝");
  assert.match(String(badHot.error || ""), /createLiveTurnState/);
  assert.equal(getSchemaEpoch(), 1, "校验失败后 schemaEpoch 不得递增");

  // 3) 跨 await 期间 live.log 原地追加且发生合法热重载时，在途正向页响应仍守住等待前基线与捕获代际
  const run = {
    id: "r_r81_base", sessionId: sid, cwd: CFG.workspace, text: "q",
    startedAt: Date.now(), log: [], ended: false, pend: null, pendTimer: null,
  };
  RUNS.set(run.id, run);
  const origOpen = fs.promises.open;
  let injectedDuringAwait = false;
  try {
    runEmit(run, { type: "run_start", text: "q" });
    runEmit(run, { type: "delta", text: "BEFORE_AWAIT" });

    fs.promises.open = async (p, ...rest) => {
      if (!injectedDuringAwait && String(p) === file) {
        injectedDuringAwait = true;
        // 模拟 await 挂起期间 live.log 原地变更 + 合法热重载换代
        runEmit(run, { type: "delta", text: "_AFTER_AWAIT_MUTATION" });
        const mt = new Date(Date.now() + 8000);
        fs.writeFileSync(wsHotFile, UI_BLOCKS_SRC + "\n// r81-mid-await-reload\n", "utf8");
        fs.utimesSync(wsHotFile, mt, mt);
        const rel = maybeHotReload({ force: true, withDevBridge: true });
        assert.equal(rel.reloaded, true);
        assert.equal(rel.schemaEpoch, 2);
      }
      return origOpen(p, ...rest);
    };

    const res = makeMockRes();
    const url = `/api/native/session/${sid}?after=0&limit=120`;
    await routeNative(makeMockReq("GET", url), res, new URL("http://127.0.0.1" + url), `/api/native/session/${sid}`);
    assert.equal(injectedDuringAwait, true);
    const body = res.json();
    assert.equal(body.schemaEpoch, 1, "跨 await 热重载后在途响应必须保持等待前捕获的 schemaEpoch=1");
    const liveTexts = body.blocks
      .filter((b) => b.msgId === `live:${run.id}:a1` && (b.type === "msg_prose" || b.type === "paragraph"))
      .map((b) => b.text)
      .join("");
    assert.equal(liveTexts, "BEFORE_AWAIT", "正向分页在途响应绝不能重读 await 后变更的 live.log");
  } finally {
    fs.promises.open = origOpen;
    if (run.pendTimer) clearTimeout(run.pendTimer);
    RUNS.delete(run.id);
    if (hadHot) fs.writeFileSync(wsHotFile, prevHot, "utf8");
    else fs.rmSync(wsHotFile, { force: true });
    fs.rmSync(file, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
    _resetNativeForTest();
  }
});

test("R-81 回归：重放排空中的在途字节（__inflightBytes + __qb）计入字节预算，超限立即断开防失控", async () => {
  _resetNativeForTest();
  const sid = "native-r81-drain-budget";
  const run = {
    id: "r_r81_drain", sessionId: sid, cwd: CFG.workspace, text: "drain",
    startedAt: Date.now(), log: [], ended: false, pend: null, pendTimer: null,
  };
  RUNS.set(run.id, run);
  runEmit(run, { type: "run_start", text: "drain" });

  // 构造带精确可控背压的 mock res，令 finishNativeReplay 排空阶段停留在第一帧 writePaced 上
  const ee = new EventEmitter();
  let pauseWrites = false;
  let destroyed = false;
  const res = Object.assign(ee, {
    destroyed: false,
    writableEnded: false,
    writableLength: 0,
    socket: { setNoDelay() {} },
    writeHead() {},
    setHeader() {},
    write(chunk) {
      const len = Buffer.isBuffer(chunk) ? chunk.length : Buffer.byteLength(String(chunk));
      if (pauseWrites) {
        this.writableLength += len;
        return false;
      }
      return true;
    },
    end() { this.writableEnded = true; ee.emit("close"); },
    destroy() { destroyed = true; this.destroyed = true; ee.emit("close"); },
  });

  try {
    // 建连完成重放后进入实时态，然后开启背压触发 drainClientQueue，验证 __inflightBytes + __qb > LIVE_MAX(8 MiB) 立即断开
    await routeNative(
      makeMockReq("GET", `/api/native/events?focus=${sid}`),
      res,
      new URL(`http://127.0.0.1/api/native/events?focus=${sid}`),
      "/api/native/events",
    );
    pauseWrites = true;
    // 第一笔 5 MiB 触发 res.write 返回 false 并启动 drainClientQueue（挂起在 waitDrain，writableLength=5 MiB，res.__q=[]）
    const chunk5m = Buffer.alloc(5 * 1024 * 1024, 0x61);
    writeNativeClient(res, chunk5m);
    assert.equal(destroyed, false, "单笔 5 MiB 未超 LIVE_MAX(8 MiB) 应保持连接并进入排空队列");

    // 模拟第一批已出队正在排空（__inflightBytes = 5 MiB），再追加 4 MiB 到 __q（5 + 4 > 8 MiB）必须立刻触发断连
    res.writableLength = 0;
    ee.emit("drain");
    writeNativeClient(res, chunk5m); // 入 __q 后被 drainClientQueue 取出转入 __inflightBytes
    await new Promise((r) => setTimeout(r, 10));
    writeNativeClient(res, Buffer.alloc(4 * 1024 * 1024, 0x62));
    assert.equal(destroyed, true, "排空中的 __inflightBytes 与新排队 __qb 之和超 LIVE_MAX(8 MiB) 时必须立即断开");
  } finally {
    if (run.pendTimer) clearTimeout(run.pendTimer);
    RUNS.delete(run.id);
    if (!res.destroyed) res.destroy();
  }
});
