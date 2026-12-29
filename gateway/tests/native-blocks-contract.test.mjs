import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { EventEmitter } from "node:events";
import { Readable } from "node:stream";
import { fileURLToPath } from "node:url";

import { CFG, PATHS } from "../gw/config.mjs";
import { _setSealed, sealed } from "../gw/edition.mjs";
import { BOOT, onPublish, publish, routeBus } from "../gw/bus.mjs";
import { EMPTY_SHA, TOKEN, BOOT as ACC_BOOT, sigOk } from "../gw/access.mjs";
import { RUNS } from "../gw/runs.mjs";
import { endRun, runEmit } from "../gw/queue.mjs";
import { routeSessions } from "../gw/sessions.mjs";
import { bindPurgeCleanupPort } from "../gw/sessionops.mjs";
import { forgetBookmarks, routeBookmarks } from "../gw/bookmarks.mjs";
import { transcriptItems } from "../gw/transcript.mjs";
import { deleteMessage } from "../gw/sessionops.mjs";
import { forgetSessModel, routeSessModel } from "../gw/sessmodel.mjs";
bindPurgeCleanupPort({ forgetBookmarks, forgetSessModel });
import {
  _resetNativeForTest,
  applyExtraToolResultsInPlace,
  buildNativeSessionPage,
  canHotReloadWorkspace,
  getSchemaEpoch,
  highlightCode,
  loadUiBlocksSandbox,
  maybeHotReload,
  parseImageDimsFromBuf,
  routeNative,
} from "../gw/native.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const HERE = path.dirname(fileURLToPath(import.meta.url));
const FIX_DIR = path.join(HERE, "fixtures", "native-blocks");
const NATIVE_MJS_PATH = path.join(HERE, "..", "gw", "native.mjs");
const EVENT_DISP_PATH = path.join(HERE, "fixtures", "native-event-disposition.json");
const UI_BLOCKS_SRC = fs.readFileSync(path.join(HERE, "..", "gw", "ui-blocks.js"), "utf8");

function makeMockRes() {
  const ee = new EventEmitter();
  const chunks = [];
  return Object.assign(ee, {
    destroyed: false,
    writableEnded: false,
    writableLength: 0,
    statusCode: 200,
    headers: {},
    socket: { setNoDelay() {} },
    writeHead(code, h = {}) { this.statusCode = code; this.headers = h; },
    setHeader(k, v) { this.headers[k.toLowerCase()] = v; },
    write(chunk) { chunks.push(Buffer.isBuffer(chunk) ? chunk.toString("utf8") : String(chunk)); return true; },
    end(chunk) {
      if (chunk) this.write(chunk);
      this.writableEnded = true;
      ee.emit("close");
    },
    destroy() { this.destroyed = true; ee.emit("close"); },
    get text() { return chunks.join(""); },
    json() { return JSON.parse(chunks.join("")); },
    sseEvents() {
      const evs = [];
      for (const frame of chunks.join("").split("\n\n")) {
        const lines = frame.split("\n");
        let id = null, data = null;
        for (const l of lines) {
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

function makeMockReq(method, urlPath, { headers = {}, body = null } = {}) {
  const raw = body == null ? "" : (typeof body === "string" ? body : JSON.stringify(body));
  const req = Readable.from(raw ? [Buffer.from(raw, "utf8")] : []);
  req.method = method;
  req.url = urlPath;
  req.headers = Object.fromEntries(Object.entries(headers).map(([k, v]) => [k.toLowerCase(), v]));
  return req;
}

const plain = (v) => JSON.parse(JSON.stringify(v));

// ── 1. 双向黄金快照契约（13 份全覆盖 + 6 类 kind 穷举校验） ──────────────
function verifyGoldenFixture(fix, name, mod) {
  assert.ok(fix && typeof fix === "object", `${name} 黄金样本必须是对象`);
  const fixOpts = fix.options || {};
  if (fix.kind === "markdown") {
    const got = mod.parseMarkdownBlocks(fix.input.text, {
      msgId: fix.input.msgId,
      role: fix.input.role,
      streaming: false,
      ...fixOpts,
    });
    assert.deepEqual(plain(got), fix.expectedBlocks, `${name} 块结构与黄金快照不一致`);
  } else if (fix.kind === "items") {
    const conv = mod.itemsToBlocks(fix.items, { pageKey: "p7", ...fixOpts });
    for (const b of conv.blocks) {
      if (b.type === "image" && b.path === "/remote/only/missing.png") b.missing = true;
      if (b.type === "image" && b.path === "/workspace/arch.png") { b.width = 1280; b.height = 720; }
    }
    assert.deepEqual(plain(conv.blocks), fix.expectedBlocks, `${name} itemsToBlocks 输出不一致`);
  } else if (fix.kind === "stream_equivalence") {
    const st = mod.createLiveTurnState(fix.runId, fix.sessionId, 1, fixOpts);
    const patches = [];
    let doc = { schemaEpoch: 1, blocks: [] };
    for (const ev of fix.events) {
      for (const p of mod.reduceLiveEvent(st, ev)) {
        patches.push(p);
        doc = mod.applyNativePatch(doc, p);
      }
    }
    assert.deepEqual(plain(patches), fix.expectedPatches, `${name} 增量原语序列漂移`);
    assert.deepEqual(plain(doc.blocks), fix.expectedBlocks, `${name} 归约结果与黄金块列表不一致`);
    // 若带 fullMarkdown，额外验证流式归约与单次全量解析完全等价
    if (fix.fullMarkdown) {
      const stFull = mod.createLiveTurnState(fix.runId, fix.sessionId, 1, fixOpts);
      let fullDoc = { schemaEpoch: 1, blocks: [] };
      const fullEvs = [
        fix.events[0],
        { type: "delta", runId: fix.runId, sessionId: fix.sessionId, text: fix.fullMarkdown },
        fix.events[fix.events.length - 1],
      ];
      for (const ev of fullEvs) {
        for (const p of mod.reduceLiveEvent(stFull, ev)) fullDoc = mod.applyNativePatch(fullDoc, p);
      }
      assert.deepEqual(plain(doc.blocks), plain(fullDoc.blocks), `${name} 流式增量归约与全量解析不等价`);
    }
  } else if (fix.kind === "reducer_patches") {
    let doc = { schemaEpoch: fix.initialEpoch, blocks: fix.initialBlocks };
    for (const p of fix.patches) doc = mod.applyNativePatch(doc, p);
    assert.equal(doc.schemaEpoch, fix.expectedEpoch, `${name} schemaEpoch 不符`);
    assert.deepEqual(plain(doc.blocks), fix.expectedBlocks, `${name} 乱序丢弃 / reset_live 结果不符`);
  } else if (fix.kind === "compound_cursor") {
    const rebuilt = Array.from({ length: 260 }, (_, i) => `第 ${i} 段超长内容：` + "性能压测文本".repeat(130)).join("\n\n");
    assert.equal(rebuilt.length, 206328, `${name} 确定性 260 段文本字符数必须为 206328`);
    assert.equal(fix.totalChars, 206328, `${name} fix.totalChars 必须为 206328`);
    const blocks = mod.parseMarkdownBlocks(rebuilt, { msgId: "a:big200k", role: "assistant", streaming: false });
    assert.equal(blocks.length, 260, `${name} 解析块数必须为 260`);
    assert.equal(fix.totalBlocks, 260, `${name} fix.totalBlocks 必须为 260`);
    assert.deepEqual(plain(blocks[0]), fix.sampleFirstBlock, `${name} 首块与 sampleFirstBlock 不一致`);
    assert.deepEqual(plain(blocks[259]), fix.sampleLastBlock, `${name} 尾块与 sampleLastBlock 不一致`);

    assert.ok(Array.isArray(fix.slices) && fix.slices.length === 3, `${name} 必须包含 3 段倒序切片 (120/120/20)`);
    const expectedCounts = [120, 120, 20];
    const expectedCursors = ["1024:140", "1024:20", "1024:0"];
    const seenIds = new Set();
    const reconstructedOrder = [];
    let end = blocks.length;
    for (let i = 0; i < fix.slices.length; i++) {
      const s = fix.slices[i];
      const start = Math.max(0, end - 120);
      const chunk = blocks.slice(start, end);
      assert.equal(s.cursor, expectedCursors[i], `${name} slice[${i}] 复合游标漂移`);
      assert.equal(s.cursor, `1024:${start}`, `${name} slice[${i}] 复合游标与倒序切片起点不匹配`);
      assert.equal(s.count, expectedCounts[i], `${name} slice[${i}] 切片块数必须为 ${expectedCounts[i]}`);
      assert.equal(s.count, chunk.length, `${name} slice[${i}] 切片块数与实际切片长度不匹配`);
      assert.equal(s.firstBlockId, chunk[0].blockId, `${name} slice[${i}] firstBlockId 不匹配`);
      assert.equal(s.lastBlockId, chunk[chunk.length - 1].blockId, `${name} slice[${i}] lastBlockId 不匹配`);
      for (const b of chunk) {
        assert.equal(seenIds.has(b.blockId), false, `${name} 切片存在重复 blockId: ${b.blockId}`);
        seenIds.add(b.blockId);
      }
      reconstructedOrder.unshift(...chunk.map((b) => b.blockId));
      end = start;
    }
    assert.equal(end, 0, `${name} 倒序切片未覆盖到索引 0`);
    assert.equal(seenIds.size, 260, `${name} 全部切片去重后总块数必须为 260`);
    assert.deepEqual(reconstructedOrder, plain(blocks.map((b) => b.blockId)), `${name} 全部 260 块必须连续零空洞零重复`);
  } else if (fix.kind === "cross_page_and_unknown") {
    const olderBlocks = structuredClone(fix.olderPage.blocks);
    applyExtraToolResultsInPlace(olderBlocks, fix.newerPage.toolResults, mod);
    const tg = olderBlocks.find((b) => b.type === "tool_group" && Array.isArray(b.items) && b.items.some((it) => it.id === fix.expectedCorrelatedToolId));
    assert.ok(tg, `${name} 未找到目标跨页工具组 (${fix.expectedCorrelatedToolId})`);
    const entry = tg.items.find((it) => it.id === fix.expectedCorrelatedToolId);
    assert.ok(entry, `${name} 未找到目标跨页工具项 (${fix.expectedCorrelatedToolId})`);
    assert.equal(entry.id, fix.expectedCorrelatedToolId, `${name} correlated toolId 不匹配`);
    assert.equal(entry.status, fix.expectedCorrelatedStatus, `${name} 工具项状态未回填为 ${fix.expectedCorrelatedStatus}`);
    assert.equal(tg.status, fix.expectedCorrelatedStatus, `${name} 工具组聚合状态未回填为 ${fix.expectedCorrelatedStatus}`);
    assert.equal(entry.outputPreview, fix.expectedCorrelatedOutput, `${name} 工具项输出预览回填不匹配`);

    const unk = olderBlocks.find((b) => b.type === fix.expectedUnknownType);
    assert.ok(unk, `${name} 缺少未知块类型 ${fix.expectedUnknownType}`);
    assert.equal(unk.type, fix.expectedUnknownType, `${name} 未知块 type 漂移`);
    assert.equal(unk.text, fix.expectedUnknownFallback, `${name} 未知块 fallback text 漂移`);

    // 经 applyNativePatch 归约与跨 epoch reset_live 后未知块必须完整保留
    let doc = { schemaEpoch: fix.olderPage.schemaEpoch || 1, blocks: [] };
    doc = mod.applyNativePatch(doc, {
      type: "patch_blocks",
      msgId: olderBlocks[0].msgId,
      schemaEpoch: fix.olderPage.schemaEpoch || 1,
      fromIndex: 0,
      deleteCount: 0,
      blocks: structuredClone(olderBlocks),
    });
    doc = mod.applyNativePatch(doc, {
      type: "patch_blocks",
      msgId: fix.newerPage.blocks[0].msgId,
      schemaEpoch: fix.newerPage.schemaEpoch || 1,
      fromIndex: 0,
      deleteCount: 0,
      blocks: structuredClone(fix.newerPage.blocks),
    });
    doc = mod.applyNativePatch(doc, {
      type: "reset_live",
      schemaEpoch: (fix.olderPage.schemaEpoch || 1) + 1,
    });
    const unkAfter = doc.blocks.find((b) => b.blockId === unk.blockId);
    assert.ok(unkAfter, `${name} 未知块经 applyNativePatch 后丢失`);
    assert.equal(unkAfter.type, fix.expectedUnknownType, `${name} 未知块经 applyNativePatch 后 type 改变`);
    assert.equal(unkAfter.text, fix.expectedUnknownFallback, `${name} 未知块经 applyNativePatch 后 text 改变`);

    // 合并 older + newer 去重后必须产出 3 个唯一块
    const mergedMap = new Map();
    for (const b of [...olderBlocks, ...fix.newerPage.blocks]) {
      if (!mergedMap.has(b.blockId)) mergedMap.set(b.blockId, b);
    }
    assert.equal(mergedMap.size, 3, `${name} older+newer 合并去重后必须恰有 3 个唯一块`);
    assert.equal(doc.blocks.length, 3, `${name} applyNativePatch 合并结果必须恰有 3 块`);
    assert.deepEqual(
      doc.blocks.map((b) => b.type),
      ["tool_group", fix.expectedUnknownType, "paragraph"],
      `${name} 合并块顺序必须为 [tool_group, unknown, paragraph]`,
    );
  } else {
    assert.fail(`${name}: 未支持的黄金夹具 kind="${fix.kind}"`);
  }
}

test("黄金快照 01~13：ui-blocks.js 沙箱输出与全部黄金契约严格一致", () => {
  const files = fs.readdirSync(FIX_DIR).filter((f) => f.endsWith(".json")).sort();
  assert.ok(files.length >= 13, `期望至少 13 份黄金样本，实际 ${files.length}`);
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
  const seenNames = new Set();
  const verifiedFiles = [];

  for (const name of files) {
    const fix = JSON.parse(fs.readFileSync(path.join(FIX_DIR, name), "utf8"));
    assert.ok(typeof fix.name === "string" && fix.name.length > 0, `${name} 缺少合法 fix.name`);
    assert.equal(seenNames.has(fix.name), false, `发现重复黄金夹具名 fix.name="${fix.name}" (${name})`);
    seenNames.add(fix.name);
    verifyGoldenFixture(fix, name, mod);
    verifiedFiles.push(name);
  }
  assert.equal(verifiedFiles.length, files.length, "磁盘上全部黄金样本文件必须 100% 校验无遗漏");
  assert.ok(verifiedFiles.length >= 13, `已校验黄金样本数必须 >= 13，实际 ${verifiedFiles.length}`);
});

test("R-34 负向自测：verifyGoldenFixture 必须拦截未知 kind、篡改游标/切片数(11)与篡改跨页工具 ID/状态(12)", () => {
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
  assert.throws(
    () => verifyGoldenFixture({ name: "bad-kind", kind: "unknown_future_kind" }, "bad-kind.json", mod),
    /未支持的黄金夹具 kind/,
    "未知 kind 必须 fail-fast 抛出断言异常",
  );

  const fix11 = JSON.parse(fs.readFileSync(path.join(FIX_DIR, "11-large-200kb-compound-cursor.json"), "utf8"));
  const badCursor11 = structuredClone(fix11);
  badCursor11.slices[0].cursor = "1024:141";
  assert.throws(
    () => verifyGoldenFixture(badCursor11, "11-mut-cursor.json", mod),
    "篡改夹具 11 复合游标必须抛出断言异常",
  );
  const badCount11 = structuredClone(fix11);
  badCount11.slices[1].count = 119;
  assert.throws(
    () => verifyGoldenFixture(badCount11, "11-mut-count.json", mod),
    "篡改夹具 11 切片块数必须抛出断言异常",
  );

  const fix12 = JSON.parse(fs.readFileSync(path.join(FIX_DIR, "12-cross-page-tool-result-and-unknown.json"), "utf8"));
  const badToolId12 = structuredClone(fix12);
  badToolId12.expectedCorrelatedToolId = "toolu_cross_wrong";
  assert.throws(
    () => verifyGoldenFixture(badToolId12, "12-mut-toolid.json", mod),
    "篡改夹具 12 expectedCorrelatedToolId 必须抛出断言异常",
  );
  const badStatus12 = structuredClone(fix12);
  badStatus12.expectedCorrelatedStatus = "error";
  assert.throws(
    () => verifyGoldenFixture(badStatus12, "12-mut-status.json", mod),
    "篡改夹具 12 expectedCorrelatedStatus 必须抛出断言异常",
  );
});

// ── 2. vm.runInNewContext(50ms) 无权限沙箱安全锁 ──────────────────────
test("vm.runInNewContext 沙箱拒绝 fs / process / require / eval / Function 并对死循环 50ms 熔断", () => {
  const probe = `
    exports.parseMarkdownBlocks = function() { return []; };
    exports.itemsToBlocks = function() { return { blocks: [], orphanToolResults: {} }; };
    exports.hasProcess = typeof process !== "undefined";
    exports.hasRequire = typeof require !== "undefined";
    exports.hasFs = typeof fs !== "undefined";
    exports.evalBlocked = (function() { try { eval("1+1"); return false; } catch (e) { return true; } })();
    exports.fnBlocked = (function() { try { new Function("return 1")(); return false; } catch (e) { return true; } })();
    exports.escapeBlocked = (function() { try { return !this.constructor.constructor("return process")(); } catch (e) { return true; } })();
  `;
  const mod = loadUiBlocksSandbox(probe);
  assert.equal(mod.hasProcess, false, "沙箱内不得暴露 process");
  assert.equal(mod.hasRequire, false, "沙箱内不得暴露 require");
  assert.equal(mod.hasFs, false, "沙箱内不得暴露 fs");
  assert.equal(mod.evalBlocked, true, "沙箱内禁止 eval");
  assert.equal(mod.fnBlocked, true, "沙箱内禁止 new Function");
  assert.equal(mod.escapeBlocked, true, "沙箱内禁止 constructor.constructor 逃逸");

  const t0 = Date.now();
  assert.throws(() => {
    loadUiBlocksSandbox("while (true) {}", { timeout: 50 });
  }, /timed out/i, "死循环必须在 50ms 内超时熔断");
  assert.ok(Date.now() - t0 < 1500, "超时熔断应迅速返回");
});

// ── 3. 工作区热重载 WITH_DEV_BRIDGE 硬门控与 reset_live 广播 ──────────
test("封包版未开 WITH_DEV_BRIDGE 时即使设 CCAPP_DEV_UIBLOCKS=1 也禁止热重载；开启后 ≥500ms 节流并广播 reset_live", async () => {
  const prevSealed = sealed();
  const prevEnv = process.env.CCAPP_DEV_UIBLOCKS;
  const wsHotFile = path.join(CFG.workspace, "ui-blocks.js");
  try {
    _resetNativeForTest();
    _setSealed(true);
    process.env.CCAPP_DEV_UIBLOCKS = "1";
    fs.writeFileSync(wsHotFile, UI_BLOCKS_SRC + "\n// hot-v1\n");

    assert.equal(canHotReloadWorkspace({ withDevBridge: false }), false, "SEALED=true 且无 WITH_DEV_BRIDGE 时绝不允许热重载");
    const denied = maybeHotReload({ withDevBridge: false, force: true });
    assert.equal(denied.allowed, false);
    assert.equal(denied.reloaded, false);
    assert.equal(getSchemaEpoch(), 1);

    // 挂一条原生 SSE 订阅以验证热重载广播 reset_live
    const sseReq = makeMockReq("GET", "/api/native/events");
    const sseRes = makeMockRes();
    await routeNative(sseReq, sseRes, new URL("http://127.0.0.1/api/native/events"), "/api/native/events");

    const ok1 = maybeHotReload({ withDevBridge: true, force: true });
    assert.equal(ok1.reloaded, true);
    assert.equal(ok1.schemaEpoch, 2);

    // 500ms 节流生效（非 force 立即重调应被节流）
    const throttled = maybeHotReload({ withDevBridge: true, force: false });
    assert.equal(throttled.throttled, true);
    assert.equal(throttled.reloaded, false);

    // 写入损坏脚本时保留旧版本且不抛崩
    fs.writeFileSync(wsHotFile, "syntax error {{{");
    const bad = maybeHotReload({ withDevBridge: true, force: true });
    assert.equal(bad.reloaded, false);
    assert.ok(bad.error);
    assert.equal(getSchemaEpoch(), 2);

    const resetEv = sseRes.sseEvents().find((x) => x.ev.type === "reset_live");
    assert.ok(resetEv, "热重载后应向原生 SSE 广播 reset_live");
    assert.equal(resetEv.ev.schemaEpoch, 2);
    sseRes.destroy();
  } finally {
    fs.rmSync(wsHotFile, { force: true });
    _setSealed(prevSealed);
    if (prevEnv === undefined) delete process.env.CCAPP_DEV_UIBLOCKS;
    else process.env.CCAPP_DEV_UIBLOCKS = prevEnv;
    _resetNativeForTest();
  }
});

// ── 4. vendor/hljs 分档高亮预算（流式 40 行/2KB，定稿 600 行/48KB） ──
test("vendor/hljs 分档预算：流式超 40 行/2KB 跳过高亮，定稿 41~600 行正常高亮，超 600 行跳过", () => {
  const shortJs = "const a = 1;\nfunction foo(x) { return x + a; }";
  assert.ok(highlightCode("js", shortJs, true).length > 0, "流式短代码块应有高亮 token");

  const lines50 = Array.from({ length: 50 }, (_, i) => `const v${i} = ${i};`).join("\n");
  assert.equal(highlightCode("js", lines50, true).length, 0, "流式 > 40 行必须跳过高亮保 60ms 零抖动");
  assert.ok(highlightCode("js", lines50, false).length > 0, "定稿 50 行必须高亮");

  const lines650 = Array.from({ length: 650 }, (_, i) => `const v${i} = ${i};`).join("\n");
  assert.equal(highlightCode("js", lines650, false).length, 0, "定稿 > 600 行必须跳过高亮");
});

// ── 5. 200 KB 单条消息复合游标切片 + 跨页 tool_result + PNG 宽高窥探 ──
test("/api/native/session/:id 支持 200KB 复合游标切片、跨页 tool_result 关联与本地图片头尺寸窥探", async () => {
  const projDir = path.join(PATHS.projects, "test-native-proj");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "native-big-200k-test";
  const file = path.join(projDir, `${sid}.jsonl`);

  // 造一个 1x1 真实 PNG 用于头尺寸窥探（1280x720）
  const pngFile = path.join(CFG.workspace, "probe-1280x720.png");
  const pngBuf = Buffer.alloc(32);
  Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]).copy(pngBuf, 0);
  pngBuf.writeUInt32BE(1280, 16);
  pngBuf.writeUInt32BE(720, 20);
  fs.writeFileSync(pngFile, pngBuf);
  assert.deepEqual(parseImageDimsFromBuf(pngBuf), { width: 1280, height: 720 });

  // 构造跨页 tool_use + tool_result + 200KB 超长回复 + 本地图片
  const bigParas = Array.from({ length: 180 }, (_, i) => `段落 #${i}：` + "超长回复内容测试".repeat(120)).join("\n\n");
  const lines = [
    JSON.stringify({ type: "user", uuid: "u-1", cwd: CFG.workspace, message: { role: "user", content: "执行命令并画图" } }),
    JSON.stringify({ type: "assistant", uuid: "a-1", message: { role: "assistant", content: [{ type: "tool_use", id: "toolu_x1", name: "run_command", input: { CommandLine: "echo hi" } }] } }),
    JSON.stringify({ type: "user", uuid: "u-tr1", message: { role: "user", content: [{ type: "tool_result", tool_use_id: "toolu_x1", content: "hi from cross page" }] } }),
    JSON.stringify({ type: "assistant", uuid: "a-img", message: { role: "assistant", content: [{ type: "text", text: `看图：\n\n${pngFile}\n\n/definitely/missing/img.png` }] } }),
    JSON.stringify({ type: "assistant", uuid: "a-big", message: { role: "assistant", content: [{ type: "text", text: bigParas }] } }),
  ];
  fs.writeFileSync(file, lines.join("\n") + "\n");

  try {
    // 第 1 页（最新，预算 60 块 -> 切到 a-big 尾部并用复合游标）
    const p1 = await buildNativeSessionPage(file, { id: sid, title: "大图大消息", cwd: CFG.workspace, blockBudget: 60 });
    assert.equal(p1.blocks.length, 60);
    assert.equal(p1.hasMore, true);
    assert.match(p1.cursor, /^\d+:[1-9]\d*$/, `超长消息应返回非零 blockIndex 复合游标，实际 ${p1.cursor}`);

    // 继续按复合游标往前翻直至读完全部块
    const seenIds = new Set(p1.blocks.map((b) => b.blockId));
    let cur = p1.cursor, more = p1.hasMore, guard = 0;
    const allPages = [p1];
    while (more && guard++ < 15) {
      const pn = await buildNativeSessionPage(file, { id: sid, title: "大图大消息", cwd: CFG.workspace, before: cur, blockBudget: 60 });
      for (const b of pn.blocks) {
        assert.equal(seenIds.has(b.blockId), false, `翻页出现重复 blockId: ${b.blockId}`);
        seenIds.add(b.blockId);
      }
      allPages.push(pn);
      cur = pn.cursor;
      more = pn.hasMore;
    }
    assert.equal(more, false, "应翻到文件头");
    const allBlocks = allPages.flatMap((p) => p.blocks);
    const imgOk = allBlocks.find((b) => b.type === "image" && b.path === pngFile);
    assert.ok(imgOk, "应提取出本地 PNG ImageBlock");
    assert.equal(imgOk.width, 1280);
    assert.equal(imgOk.height, 720);
    assert.equal(imgOk.missing, false);

    const imgMiss = allBlocks.find((b) => b.type === "image" && b.path === "/definitely/missing/img.png");
    assert.ok(imgMiss, "应提取出缺失图片 ImageBlock");
    assert.equal(imgMiss.missing, true);

    const tg = allBlocks.find((b) => b.type === "tool_group" && b.items?.some((it) => it.id === "toolu_x1"));
    assert.ok(tg, "应包含跨页工具组");
    const entry = tg.items.find((it) => it.id === "toolu_x1");
    assert.equal(entry.status, "done", "跨页 tool_result 必须回填状态为 done");
    assert.match(entry.outputPreview, /hi from cross page/);
  } finally {
    fs.rmSync(file, { force: true });
    fs.rmSync(pngFile, { force: true });
  }
});

// ── 6. /api/native/events 独立连接配额 + Last-Event-ID 续传 + 非总线变更广播 ──
test("/api/native/events 独立连接配额不被 35 条 WebView 流挤掉，且接收 Last-Event-ID 续传与全部会话元数据变更", async () => {
  // 1) 建立原生流
  const nReq = makeMockReq("GET", "/api/native/events");
  const nRes = makeMockRes();
  await routeNative(nReq, nRes, new URL("http://127.0.0.1/api/native/events"), "/api/native/events");
  const hello = nRes.sseEvents().find((x) => x.ev.type === "hello");
  assert.ok(hello, "原生流首帧应发 hello");
  const startSeq = hello.ev.busSeq;

  // 2) 连续开 35 条普通 /api/events 连接（超过 CLIENTS_MAX = 32），验证不会误杀原生流
  const webClients = [];
  for (let i = 0; i < 35; i++) {
    const r = makeMockReq("GET", "/api/events");
    const w = makeMockRes();
    await routeBus(r, w, new URL("http://127.0.0.1/api/events"), "/api/events");
    webClients.push(w);
  }
  assert.equal(nRes.destroyed, false, "普通 WebView 事件流满载不得误杀原生事件流");
  for (const w of webClients) w.destroy();

  // 3) 触发非总线元数据变更：rename / pin / misc / trash / restore / purge / bookmarks / sessmodel
  const projDir = path.join(PATHS.projects, "test-native-mut");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "native-mut-sess-1";
  const sf = path.join(projDir, `${sid}.jsonl`);
  fs.writeFileSync(sf, [
    JSON.stringify({ type: "user", uuid: "11111111-1111-1111-1111-111111111111", cwd: CFG.workspace, message: { role: "user", content: "hello mut" } }),
    JSON.stringify({ type: "assistant", uuid: "22222222-2222-2222-2222-222222222222", parentUuid: "11111111-1111-1111-1111-111111111111", message: { role: "assistant", content: [{ type: "text", text: "reply mut" }] } }),
  ].join("\n") + "\n");

  const callJson = async (router, method, p, body) => {
    const rq = makeMockReq(method, p, { body });
    const rs = makeMockRes();
    await router(rq, rs, new URL("http://127.0.0.1" + p), p);
    return rs;
  };
  await callJson(routeSessions, "POST", `/api/session/${sid}/rename`, { title: "新名称" });
  await callJson(routeSessions, "POST", `/api/session/${sid}/pin`, { pin: true });
  await callJson(routeSessions, "POST", `/api/session/${sid}/misc`, { misc: true });
  await callJson(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: "11111111-1111-1111-1111-111111111111", role: "user", para: 0, excerpt: "hello" });
  await callJson(routeSessModel, "POST", "/api/session-model", { id: sid, effort: "high" });
  const delRes = await callJson(routeSessions, "POST", `/api/session/${sid}/delmsg`, { which: "bot", userText: "hello mut", uuid: "11111111-1111-1111-1111-111111111111" });
  const delBody = delRes.json();
  if (delBody.ok && delBody.undo) {
    await callJson(routeSessions, "POST", `/api/session/${sid}/undodel`, { undo: delBody.undo });
  }
  await callJson(routeSessions, "POST", "/api/sessions/trash", { ids: [sid] });
  await callJson(routeSessions, "POST", "/api/trash/restore", { ids: [sid] });
  await callJson(routeSessions, "DELETE", `/api/session/${sid}`, null);
  await callJson(routeSessions, "POST", "/api/trash/purge", { ids: [sid] });

  const gotTypes = nRes.sseEvents().map((x) => `${x.ev.type}:${x.ev.op || ""}`);
  assert.ok(gotTypes.includes("session_meta:rename"), "应广播 rename");
  assert.ok(gotTypes.includes("session_meta:pin"), "应广播 pin");
  assert.ok(gotTypes.includes("session_meta:misc"), "应广播 misc");
  assert.ok(gotTypes.includes("bookmarks_changed:add"), "应广播 bookmarks");
  assert.ok(gotTypes.includes("session_model:"), "应广播 sessmodel");
  assert.ok(gotTypes.includes("session_msg_deleted:"), "应广播 delmsg");
  assert.ok(gotTypes.includes("session_msg_restored:"), "应广播 undodel");
  assert.ok(gotTypes.includes("sessions_changed:trash"), "应广播 trash");
  assert.ok(gotTypes.includes("sessions_changed:restore"), "应广播 restore");
  assert.ok(gotTypes.includes("sessions_changed:purge"), "应广播 purge");

  // 4) 用 Last-Event-ID 续传新开一条原生流，验证收到中间全部增量事件
  const r2 = makeMockReq("GET", "/api/native/events", { headers: { "last-event-id": `${BOOT}.${startSeq}` } });
  const w2 = makeMockRes();
  await routeNative(r2, w2, new URL("http://127.0.0.1/api/native/events"), "/api/native/events");
  const evs2 = w2.sseEvents();
  assert.equal(evs2[0].ev.type, "hello");
  assert.equal(evs2[0].ev.resume, true, "携带合法 Last-Event-ID 必须走 BUS.ring 续传");
  assert.ok(evs2.some((x) => x.ev.type === "session_meta" && x.ev.op === "rename"), "续传必须补发错过的 rename 事件");
  assert.equal(evs2[evs2.length - 1].ev.type, "sync");

  nRes.destroy();
  w2.destroy();
});

// ── 7. access.mjs SIG_SEEN 扩至 8000 并按 ts + 60e3 防重放 ────────────
test("access.mjs SIG_SEEN 支持 8000 容量防重放（超过旧 2000 上限仍拦截重放）", () => {
  const now = Date.now();
  const sign = (ts, nonce, p) => {
    const mac = crypto.createHmac("sha256", TOKEN)
      .update(`sig2:${ACC_BOOT}:127.0.0.2:GET:${ts}:${nonce}:${EMPTY_SHA}:${p}`)
      .digest("hex");
    return `${ts}.${nonce}.${mac}`;
  };
  const firstNonce = "a".repeat(32);
  const firstSig = sign(now, firstNonce, "/api/native/session/s1");
  assert.equal(sigOk(firstSig, "/api/native/session/s1"), true);

  // 再灌入 2500 条不同签名（超过老上限 2000，但仍在 8000 容量内）
  for (let i = 0; i < 2500; i++) {
    const n = i.toString(16).padStart(32, "0");
    assert.equal(sigOk(sign(now, n, "/api/native/session/s1"), "/api/native/session/s1"), true);
  }
  assert.equal(sigOk(firstSig, "/api/native/session/s1"), false, "2500 条内首个签名仍须被防重放拦截");
});

// ── 8. Wave 1 (RC-4): 35 条消息多轮会话复合游标连续向前翻页零丢块 + 跨页 tool_result 就地回填等价 ──
test("RC-4：35 轮多消息会话非零 blockIndex 复合游标连续向前翻页与全量解析 100% 零丢块等价，且跨页 tool_result 就地回填一致", async () => {
  const projDir = path.join(PATHS.projects, "test-native-rc4");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "native-rc4-35turns";
  const file = path.join(projDir, `${sid}.jsonl`);

  // 构造 35 轮对话（70+ JSONL 行，跨越 readSessionForward 旧 24 条上限），中间夹带多段正文与跨页 tool_use / tool_result
  const jsonLines = [];
  const rawItemsForCompare = [];
  for (let i = 0; i < 35; i++) {
    const uid = `u-rc4-${i}`;
    const aid = `a-rc4-${i}`;
    jsonLines.push(JSON.stringify({
      type: "user", uuid: uid, cwd: CFG.workspace,
      message: { role: "user", content: `第 ${i} 轮提问：请展开分析细节 #${i}` },
    }));
    if (i === 12 || i === 24) {
      const tid = `toolu_rc4_${i}`;
      jsonLines.push(JSON.stringify({
        type: "assistant", uuid: aid,
        message: {
          role: "assistant",
          content: [
            { type: "tool_use", id: tid, name: "read_file", input: { Path: `/tmp/f${i}.txt` } },
          ],
        },
      }));
      jsonLines.push(JSON.stringify({
        type: "user", uuid: `utr-rc4-${i}`,
        message: {
          role: "user",
          content: [{ type: "tool_result", tool_use_id: tid, content: `cross-page-output-${i}` }],
        },
      }));
      jsonLines.push(JSON.stringify({
        type: "assistant", uuid: `${aid}-post`,
        message: {
          role: "assistant",
          content: [{ type: "text", text: `工具 ${i} 执行完成。\n\n第 ${i} 轮第二段总结。\n\n第 ${i} 轮第三段结论。` }],
        },
      }));
    } else {
      jsonLines.push(JSON.stringify({
        type: "assistant", uuid: aid,
        message: {
          role: "assistant",
          content: [{
            type: "text",
            text: `第 ${i} 轮回答第一段。\n\n第 ${i} 轮回答第二段，包含 \`code_${i}\`。\n\n第 ${i} 轮回答第三段。`,
          }],
        },
      }));
    }
  }
  fs.writeFileSync(file, jsonLines.join("\n") + "\n");

  try {
    // 1) 用 blockBudget = 120 连续从尾部翻到头部，触发非零 blockIndex 复合游标（itemLimit=40 产出 > 120 块）
    const p1 = await buildNativeSessionPage(file, { id: sid, title: "35轮多消息", cwd: CFG.workspace, blockBudget: 120 });
    assert.equal(p1.blocks.length, 120, "首屏页应精确按 120 块截断");
    assert.equal(p1.hasMore, true);
    assert.match(p1.cursor, /^\d+:[1-9]\d*$/, `复合游标必须严格保持 2 段非零格式，实际 ${p1.cursor}`);

    const pages = [p1];
    const seenIds = new Set(p1.blocks.map((b) => b.blockId));
    let cur = p1.cursor;
    let more = p1.hasMore;
    let guard = 0;
    while (more && guard++ < 30) {
      const pn = await buildNativeSessionPage(file, { id: sid, title: "35轮多消息", cwd: CFG.workspace, before: cur, blockBudget: 120 });
      assert.ok(pn.blocks.length > 0, `翻页第 ${guard} 页不得返回空块列表 (before=${cur})`);
      for (const b of pn.blocks) {
        assert.equal(seenIds.has(b.blockId), false, `翻页出现重复 blockId: ${b.blockId}`);
        seenIds.add(b.blockId);
      }
      pages.unshift(pn);
      cur = pn.cursor;
      more = pn.hasMore;
    }
    assert.equal(more, false, "应完整翻到会话开头");

    const pagedBlocks = pages.flatMap((p) => p.blocks);

    // 2) 与单页大预算全量解析对比：块数、消息覆盖与跨页 tool_result 状态必须 100% 等价
    const single = await buildNativeSessionPage(file, { id: sid, title: "35轮多消息", cwd: CFG.workspace, blockBudget: 400 });
    // 收集全量页（如超过 400 块则继续翻，否则 single 即全量）
    let fullBlocks = single.blocks;
    if (single.hasMore) {
      const fullPages = [single];
      let fc = single.cursor, fm = single.hasMore, fg = 0;
      while (fm && fg++ < 10) {
        const fpn = await buildNativeSessionPage(file, { id: sid, title: "35轮多消息", cwd: CFG.workspace, before: fc, blockBudget: 400 });
        fullPages.unshift(fpn);
        fc = fpn.cursor; fm = fpn.hasMore;
      }
      fullBlocks = fullPages.flatMap((p) => p.blocks);
    }

    // 核对 35 轮所有 user 提问与所有 tool_group 全部零丢块
    for (let i = 0; i < 35; i++) {
      const hasUser = pagedBlocks.some((b) => b.type === "paragraph" && b.role === "user" && b.text.includes(`第 ${i} 轮提问`));
      assert.equal(hasUser, true, `第 ${i} 轮用户消息不得丢失`);
    }
    assert.equal(pagedBlocks.length, fullBlocks.length, `120 块分页总块数 (${pagedBlocks.length}) 必须等于全量块数 (${fullBlocks.length})`);

    // 校验两处工具组状态与输出预览（无论是否跨页都必须为 done 且带精确输出）
    for (const idx of [12, 24]) {
      const tid = `toolu_rc4_${idx}`;
      const tg = pagedBlocks.find((b) => b.type === "tool_group" && b.items?.some((it) => it.id === tid));
      assert.ok(tg, `应包含工具组 ${tid}`);
      assert.equal(tg.status, "done", `工具组 ${tid} 状态必须为 done`);
      const entry = tg.items.find((it) => it.id === tid);
      assert.equal(entry.status, "done", `工具项 ${tid} 状态必须为 done`);
      assert.equal(entry.outputPreview, `cross-page-output-${idx}`, `工具项 ${tid} 输出预览必须精确回填`);
    }
  } finally {
    fs.rmSync(file, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

// ── 9. P2 书签精准锚点路由：GET /api/native/session/:id?anchor=<uuid>&off=<off> ──
test("P2：/api/native/session/:id?anchor=<uuid>&off=<off> 支持按字节偏移或全文扫描直接定位早期历史消息", async () => {
  const projDir = path.join(PATHS.projects, "test-native-anchor");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "native-anchor-jump-1";
  const file = path.join(projDir, `${sid}.jsonl`);

  const targetUuid = "33333333-3333-3333-3333-333333333333";
  let targetByteOff = -1;
  let content = "";
  for (let i = 0; i < 40; i++) {
    const uLine = JSON.stringify({
      type: "user", uuid: `u-anc-${i}`, cwd: CFG.workspace,
      message: { role: "user", content: `早期对话第 ${i} 问` },
    }) + "\n";
    content += uLine;
    const aid = i === 5 ? targetUuid : `a-anc-${i}`;
    if (i === 5) targetByteOff = Buffer.byteLength(content, "utf8");
    const aLine = JSON.stringify({
      type: "assistant", uuid: aid,
      message: { role: "assistant", content: [{ type: "text", text: `第 ${i} 轮回答\n\n第 ${i} 轮补充细节` }] },
    }) + "\n";
    content += aLine;
  }
  fs.writeFileSync(file, content);

  try {
    // 1) 带精确 off + anchor：一步直达第 5 轮，不靠 120 块尾部页
    const p1 = `/api/native/session/${sid}?anchor=${encodeURIComponent(targetUuid)}&off=${targetByteOff}&limit=60`;
    const r1 = makeMockReq("GET", p1);
    const w1 = makeMockRes();
    await routeNative(r1, w1, new URL("http://127.0.0.1" + p1), `/api/native/session/${sid}`);
    assert.equal(w1.statusCode, 200);
    const j1 = w1.json();
    assert.equal(j1.anchored, true, "命中锚点应标记 anchored=true");
    assert.ok(j1.blocks.some((b) => b.msgId === `a:${targetUuid}`), "返回块必须包含目标书签消息");
    assert.equal(j1.hasMore, true, "第 5 轮之前还有 0~4 轮，hasMore 应为 true");

    // 2) 不带 off（仅 anchor uuid）：全文回退扫描同样直达目标消息
    const p2 = `/api/native/session/${sid}?anchor=${encodeURIComponent(targetUuid)}&limit=60`;
    const r2 = makeMockReq("GET", p2);
    const w2 = makeMockRes();
    await routeNative(r2, w2, new URL("http://127.0.0.1" + p2), `/api/native/session/${sid}`);
    assert.equal(w2.statusCode, 200);
    const j2 = w2.json();
    assert.equal(j2.anchored, true);
    assert.ok(j2.blocks.some((b) => b.msgId === `a:${targetUuid}`), "仅传 anchor 也应精准命中目标消息");
  } finally {
    fs.rmSync(file, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

// ── 10. M3: mergeProse 流式分片与 2400 字符上限全量等价 ────────────────
test("M3：mergeProse=true 任意分片流式归约与 parseMarkdownBlocks 逐字段等价（含 2400 字符拆块）", () => {
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
  const bigA = "A".repeat(1300);
  const bigB = "B".repeat(1300);
  const fullMd = `${bigA}\n\n${bigB}\n\n短段一 **加粗**\n\n短段二 \`code\`\n\n## 标题\n\n尾段`;
  const st = mod.createLiveTurnState("r_mp", "s_mp", 1, { mergeProse: true });
  let doc = { schemaEpoch: 1, blocks: [] };
  const push = (ev) => {
    for (const p of mod.reduceLiveEvent(st, ev)) doc = mod.applyNativePatch(doc, p);
  };
  push({ type: "run_start", runId: "r_mp", sessionId: "s_mp" });
  for (let i = 0; i < fullMd.length; i += 200) {
    push({ type: "delta", runId: "r_mp", sessionId: "s_mp", text: fullMd.slice(i, i + 200) });
  }
  push({ type: "run_end", runId: "r_mp", sessionId: "s_mp", aborted: false });

  const bodyOnly = doc.blocks.filter((b) => b.type !== "msg_header" && b.type !== "msg_footer");
  const direct = mod.parseMarkdownBlocks(fullMd, {
    msgId: "live:r_mp:a1", role: "assistant", streaming: false, idPrefix: "live:r_mp:a1:s0b", mergeProse: true,
  });
  assert.deepEqual(plain(bodyOnly), plain(direct), "分片流式合并应与单次全量解析 100% 等价");
  assert.equal(bodyOnly[0].type, "paragraph", "超 2400 字符首段不与次段合并，保持 paragraph");
  assert.equal(bodyOnly[1].type, "msg_prose", "bigB + 短段一应合并为 msg_prose");
});

// ── 11. M3: /api/native/session/:id + /api/native/events 原子快照去重 ────
test("M3：/api/native/session/:id 与 /api/native/events?since=...&skipRunId=... 原子建连零重复零丢帧", async () => {
  const projDir = path.join(PATHS.projects, "test-native-dedup");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "native-dedup-1";
  const file = path.join(projDir, `${sid}.jsonl`);
  fs.writeFileSync(file, JSON.stringify({
    type: "user", uuid: "u-dd-0", cwd: CFG.workspace, message: { role: "user", content: "历史问题" },
  }) + "\n");

  const run = {
    id: "r_dd_1", sessionId: sid, cwd: CFG.workspace, text: "实时提问",
    startedAt: Date.now(), log: [], ended: false, pend: null, pendTimer: null,
  };
  RUNS.set(run.id, run);
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
  let sseRes = null, sseResStale = null;

  try {
    runEmit(run, { type: "run_start", text: "实时提问" });
    runEmit(run, { type: "delta", text: "第一段。\n\n" });
    runEmit(run, { type: "delta", text: "第二段。" }); // 故意留存在 run.pend 待 flushAllPending 冲刷

    const pReq = makeMockReq("GET", `/api/native/session/${sid}`);
    const pRes = makeMockRes();
    await routeNative(pReq, pRes, new URL(`http://127.0.0.1/api/native/session/${sid}`), `/api/native/session/${sid}`);
    assert.equal(pRes.statusCode, 200);
    const page = pRes.json();
    assert.equal(page.busBoot, BOOT);
    assert.ok(page.busSeq > 0);
    assert.equal(page.liveRunId, run.id);
    assert.ok(page.blocks.some((b) => b.type === "msg_prose" && b.text.includes("第二段")), "GET session 应先 flush 并合并 msg_prose");

    // 快照之后继续发射增量与工具调用
    runEmit(run, { type: "tool_use", id: "tu_dd", name: "read_file", input: { Path: "/tmp/x" } });
    runEmit(run, { type: "tool_result", id: "tu_dd", ok: true, text: "done_dd" });
    runEmit(run, { type: "delta", text: "后续正文。" });
    runEmit(run, { type: "run_end", aborted: false });

    const evUrl = `/api/native/events?focus=${sid}&since=${encodeURIComponent(`${page.busBoot}.${page.busSeq}`)}&skipRunId=${encodeURIComponent(page.liveRunId)}`;
    sseRes = makeMockRes();
    await routeNative(makeMockReq("GET", evUrl), sseRes, new URL("http://127.0.0.1" + evUrl), "/api/native/events");
    const evs = sseRes.sseEvents();
    assert.equal(evs[0].ev.type, "hello");
    assert.equal(evs[0].ev.resume, true);
    assert.equal(evs.some((x) => x.ev.type === "patch_blocks" && x.ev.msgId === `live:${run.id}:u0`), false, "命中 skipRunId 不得重发历史用户块");
    assert.ok(evs.some((x) => x.ev.type === "update_block" && x.ev.patch?.entryPatches), "应下发 compactToolPatches entryPatches");

    let doc = { schemaEpoch: page.schemaEpoch, blocks: page.blocks };
    for (const x of evs) doc = mod.applyNativePatch(doc, x.ev);

    // 与从零完整重放整个会话+run.log 对比
    const fullPage = await buildNativeSessionPage(file, { id: sid, title: page.title, cwd: CFG.workspace, excludeFrom: run.startedAt, liveRun: run, mergeProse: true });
    assert.deepEqual(plain(doc.blocks), plain(fullPage.blocks), "原子快照 + skipRunId 增量归约必须与全量重放 100% 一致");

    // 过期 since 时 resume=false，必须忽略 skipRunId 并完整重放
    const staleUrl = `/api/native/events?focus=${sid}&since=oldboot.1&skipRunId=${encodeURIComponent(page.liveRunId)}`;
    sseResStale = makeMockRes();
    await routeNative(makeMockReq("GET", staleUrl), sseResStale, new URL("http://127.0.0.1" + staleUrl), "/api/native/events");
    const staleEvs = sseResStale.sseEvents();
    assert.equal(staleEvs[0].ev.resume, false);
    assert.ok(staleEvs.some((x) => x.ev.type === "patch_blocks" && x.ev.msgId === `live:${run.id}:u0`), "resume=false 时必须忽略 skipRunId 完整重放");
  } finally {
    if (run.pendTimer) clearTimeout(run.pendTimer);
    RUNS.delete(run.id);
    sseRes?.destroy();
    sseResStale?.destroy();
    fs.rmSync(file, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

// ── 12. Wave 0 (#ctxbar): /api/native/session/:id contextTokens 契约 ────
test("Wave 0 (#ctxbar)：/api/native/session/:id 最新页与 anchor 返回 contextTokens，历史翻页与 post=null 压缩边界省略 contextTokens", async () => {
  const projDir = path.join(PATHS.projects, "test-native-ctx");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "native-ctx-tokens-1";
  const file = path.join(projDir, `${sid}.jsonl`);

  const targetUuid = "44444444-4444-4444-4444-444444444444";
  let targetByteOff = -1;
  let content = "";
  for (let i = 0; i < 30; i++) {
    content += JSON.stringify({
      type: "user", uuid: `u-ctx-${i}`, cwd: CFG.workspace,
      message: { role: "user", content: `上下文轮次 ${i}` },
    }) + "\n";
    const aid = i === 2 ? targetUuid : `a-ctx-${i}`;
    if (i === 2) targetByteOff = Buffer.byteLength(content, "utf8");
    content += JSON.stringify({
      type: "assistant", uuid: aid,
      message: {
        role: "assistant",
        id: `msg_${i}`,
        content: [{ type: "text", text: `第 ${i} 轮正文第一段。\n\n第 ${i} 轮正文第二段。` }],
        usage: { context_tokens: 1000 + i * 500 },
      },
    }) + "\n";
  }
  fs.writeFileSync(file, content);

  const getJson = async (urlPath) => {
    const rq = makeMockReq("GET", urlPath);
    const rs = makeMockRes();
    await routeNative(rq, rs, new URL("http://127.0.0.1" + urlPath), `/api/native/session/${sid}`);
    assert.equal(rs.statusCode, 200);
    return rs.json();
  };

  let liveRun = null;
  try {
    // 1) 最新页从 transcript usage 读取 contextTokens (i=29 => 1000 + 29*500 = 15500)
    const latest1 = await getJson(`/api/native/session/${sid}?limit=20`);
    assert.equal(latest1.contextTokens, 15500, "最新页应从 transcript usage 返回最新 contextTokens");
    assert.equal(latest1.hasMore, true);

    // 2) 历史翻页 (?before=...) 必须省略 contextTokens
    const older1 = await getJson(`/api/native/session/${sid}?before=${encodeURIComponent(latest1.cursor)}&limit=20`);
    assert.equal(Object.hasOwn(older1, "contextTokens"), false, "历史翻页 ?before=... 不得返回 contextTokens");

    // 3) 书签锚点 (?anchor=...) 应返回最新 contextTokens
    const anchored1 = await getJson(`/api/native/session/${sid}?anchor=${encodeURIComponent(targetUuid)}&off=${targetByteOff}&limit=20`);
    assert.equal(anchored1.anchored, true);
    assert.equal(anchored1.contextTokens, 15500, "带 anchor 路由也应返回最新 contextTokens");

    // 4) transcript compact_boundary 带 postTokens 覆盖旧 usage
    fs.appendFileSync(file, JSON.stringify({
      type: "system", subtype: "compact_boundary", uuid: "cb-1",
      compactMetadata: { postTokens: 4321 },
    }) + "\n");
    const latestCompacted = await getJson(`/api/native/session/${sid}?limit=20`);
    assert.equal(latestCompacted.contextTokens, 4321, "compact_boundary 应更新最新页 contextTokens");

    // 5) 活轮次 run.log 的 usage 与 compacted 优先覆盖，且 post: null / "" 时在压缩边界停扫并省略 contextTokens
    liveRun = {
      id: "r_ctx_live_1", sessionId: sid, cwd: CFG.workspace, text: "实时上下文测试",
      startedAt: Date.now(), log: [], ended: false, pend: null, pendTimer: null,
    };
    RUNS.set(liveRun.id, liveRun);
    runEmit(liveRun, { type: "run_start", text: "实时上下文测试" });
    runEmit(liveRun, { type: "usage", contextTokens: 22334, contextWindow: 200000 });

    const liveLatest = await getJson(`/api/native/session/${sid}?limit=20`);
    assert.equal(liveLatest.contextTokens, 22334, "活轮次 usage 应覆盖 transcript contextTokens");

    const liveAnchored = await getJson(`/api/native/session/${sid}?anchor=${encodeURIComponent(targetUuid)}&off=${targetByteOff}&limit=20`);
    assert.equal(liveAnchored.contextTokens, 22334, "活轮次 usage 应同步覆盖 anchor 路由 contextTokens");

    const liveOlder = await getJson(`/api/native/session/${sid}?before=${encodeURIComponent(liveLatest.cursor)}&limit=20`);
    assert.equal(Object.hasOwn(liveOlder, "contextTokens"), false, "存在活轮次时历史翻页仍不得返回 contextTokens");

    // compacted 带 post: null 必须停在边界并省略 contextTokens（不得返回 0，也不得越界读取 22334 或 4321）
    runEmit(liveRun, { type: "compacted", post: null });
    const afterNullCompact = await getJson(`/api/native/session/${sid}?limit=20`);
    assert.equal(Object.hasOwn(afterNullCompact, "contextTokens"), false, "run.log compacted post: null 必须省略 contextTokens 且不返回 0");
    assert.equal(afterNullCompact.contextTokens, undefined);

    // compacted 带 post: "" 同样必须停在边界并省略 contextTokens
    liveRun.log.push({ type: "usage", contextTokens: 33445, sessionId: sid, runId: liveRun.id });
    liveRun.log.push({ type: "compacted", post: "", sessionId: sid, runId: liveRun.id });
    const afterEmptyCompact = await getJson(`/api/native/session/${sid}?limit=20`);
    assert.equal(Object.hasOwn(afterEmptyCompact, "contextTokens"), false, "run.log compacted post: \"\" 必须省略 contextTokens 且不越界");

    // 边界之后新来的 usage 正常生效，compacted 带有效数值也正常生效
    runEmit(liveRun, { type: "compacted", post: 5120 });
    const afterNumericCompact = await getJson(`/api/native/session/${sid}?limit=20`);
    assert.equal(afterNumericCompact.contextTokens, 5120, "compacted 带数值 post 时应返回 post");
  } finally {
    if (liveRun) {
      if (liveRun.pendTimer) clearTimeout(liveRun.pendTimer);
      RUNS.delete(liveRun.id);
    }
    fs.rmSync(file, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

// ── 13. Wave 0 (#ctxbar): 未落盘新会话 (!found && live) 与 /api/native/events 透传 ──
test("Wave 0 (#ctxbar)：未落盘活轮次 (!found && live) 返回 contextTokens，/api/native/events 原样透传 usage/compacted/compacting", async () => {
  const sid = "native-unpersisted-ctx-1";
  const run = {
    id: "r_unpersisted_ctx", sessionId: sid, cwd: CFG.workspace, text: "未落盘首轮",
    startedAt: Date.now(), log: [], ended: false, pend: null, pendTimer: null,
  };
  RUNS.set(run.id, run);
  let sseRes = null;

  try {
    runEmit(run, { type: "run_start", text: "未落盘首轮" });
    runEmit(run, { type: "delta", text: "正在回复中" });
    runEmit(run, { type: "usage", contextTokens: 18432, contextWindow: 200000 });

    const rq = makeMockReq("GET", `/api/native/session/${sid}`);
    const rs = makeMockRes();
    await routeNative(rq, rs, new URL(`http://127.0.0.1/api/native/session/${sid}`), `/api/native/session/${sid}`);
    assert.equal(rs.statusCode, 200);
    const page = rs.json();
    assert.equal(page.size, 0);
    assert.equal(page.liveRunId, run.id);
    assert.equal(page.contextTokens, 18432, "未落盘活轮次 (!found && live) 应返回 contextTokens");

    // 验证 /api/native/events 原样透传 usage / compacting / compacted
    sseRes = makeMockRes();
    const evUrl = `/api/native/events?focus=${sid}&since=${encodeURIComponent(`${page.busBoot}.${page.busSeq}`)}`;
    await routeNative(
      makeMockReq("GET", evUrl),
      sseRes,
      new URL(`http://127.0.0.1${evUrl}`),
      "/api/native/events",
    );

    runEmit(run, { type: "compacting" });
    runEmit(run, { type: "compacted", post: 3210 });
    runEmit(run, { type: "usage", contextTokens: 3500, contextWindow: 200000 });

    const evs = sseRes.sseEvents().map((x) => x.ev);
    const compactingEv = evs.find((e) => e.type === "compacting" && e.runId === run.id);
    const compactedEv = evs.find((e) => e.type === "compacted" && e.runId === run.id);
    const usageEv = evs.find((e) => e.type === "usage" && e.runId === run.id);
    assert.ok(compactingEv, "SSE 应透传 compacting 事件");
    assert.equal(compactingEv.sessionId, sid);
    assert.ok(compactedEv, "SSE 应透传 compacted 事件");
    assert.equal(compactedEv.post, 3210);
    assert.ok(usageEv, "SSE 应透传 usage 事件");
    assert.equal(usageEv.contextTokens, 3500);
    assert.equal(usageEv.contextWindow, 200000);
  } finally {
    if (run.pendTimer) clearTimeout(run.pendTimer);
    RUNS.delete(run.id);
    sseRes?.destroy();
  }
});

// ── 14. R1.1(A): 本地路径 / file:/// / :line(:col) / 反引号路径 / WROTE_RE ──
test("R1.1(A)：ui-blocks.js 解析本地路径、带空格路径、file:///、反引号路径与 WROTE_RE 并防误伤与 ReDoS", () => {
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode, timeout: 50 });

  const line = "打开 /sdcard/a.md、/data/a b.ts:12:4、file:///storage/emulated/0/%E6%96%87%E4%BB%B6.txt:8 和 `file:///data/a.md` 以及 `/sdcard/b.kt:9`，忽略 /api/file、1/2 与 foo/data/bar.txt。";
  const parsed = mod.parseInline(line);
  const links = parsed.spans.filter((s) => s.k === "link").map((s) => ({
    text: parsed.text.slice(s.s, s.e),
    url: s.a,
  }));
  assert.deepEqual(plain(links), [
    { text: "/sdcard/a.md", url: "/sdcard/a.md" },
    { text: "/data/a b.ts:12:4", url: "/data/a b.ts:12:4" },
    { text: "file:///storage/emulated/0/%E6%96%87%E4%BB%B6.txt:8", url: "/storage/emulated/0/文件.txt:8" },
    { text: "file:///data/a.md", url: "/data/a.md" },
    { text: "/sdcard/b.kt:9", url: "/sdcard/b.kt:9" },
  ]);
  const codes = parsed.spans.filter((s) => s.k === "code").map((s) => parsed.text.slice(s.s, s.e));
  assert.deepEqual(plain(codes), ["file:///data/a.md", "/sdcard/b.kt:9"]);

  // WROTE_RE：唯一文件匹配，重名歧义文件不猜测
  const res = mod.itemsToBlocks([
    { role: "tool_use", id: "t1", name: "write_file", input: { Path: "/data/ws/unique.ts" } },
    { role: "tool_result", id: "t1", ok: true, text: "ok" },
    { role: "tool_use", id: "t2", name: "edit_file", input: { TargetFile: "/data/ws/a/dup.js" } },
    { role: "tool_result", id: "t2", ok: true, text: "ok" },
    { role: "tool_use", id: "t3", name: "Edit", input: { file_path: "/data/ws/b/dup.js" } },
    { role: "tool_result", id: "t3", ok: true, text: "ok" },
    { role: "assistant", text: "已修改 unique.ts:18 和 `unique.ts:5`，但 dup.js 重名跳过，而 a/dup.js 唯一。" },
  ], { pageKey: "pw", cwd: "/data/ws" });
  const para = res.blocks.find((b) => b.type === "paragraph");
  assert.ok(para, "应产出段落块");
  const wLinks = para.spans.filter((s) => s.k === "link").map((s) => ({
    text: para.text.slice(s.s, s.e),
    url: s.a,
  }));
  assert.deepEqual(plain(wLinks), [
    { text: "unique.ts:18", url: "/data/ws/unique.ts:18" },
    { text: "unique.ts:5", url: "/data/ws/unique.ts:5" },
    { text: "a/dup.js", url: "/data/ws/a/dup.js" },
  ]);

  // ReDoS 防护：20KB 病态路径串与 50KB 重复反引号在 50ms 沙箱内迅速完成
  const evil = "/sdcard" + "/a b".repeat(4000) + " end";
  const t0 = Date.now();
  const rEvil = mod.parseInline(evil);
  assert.equal(rEvil.text, evil);
  assert.ok(Date.now() - t0 < 100, "路径解析不得产生灾难性回溯");

  for (const ticks of [30000, 50 * 1024]) {
    const bt = "`".repeat(ticks);
    const tBt = Date.now();
    const rBt = mod.parseInline(bt);
    assert.equal(rBt.text, bt);
    assert.ok(Date.now() - tBt < 50, `${ticks} 连续反引号必须在 50ms 内线性完成`);
  }

  // 含单层配平圆括号的 [label](url) 不应截断
  const parenMd = "[doc (v1)](/sdcard/a(1).md) 与 [note](</sdcard/My Files/b(2).md>)";
  const rParen = mod.parseInline(parenMd);
  const pLinks = rParen.spans.filter((s) => s.k === "link").map((s) => ({
    text: rParen.text.slice(s.s, s.e),
    url: s.a,
  }));
  assert.deepEqual(plain(pLinks), [
    { text: "doc (v1)", url: "/sdcard/a(1).md" },
    { text: "note", url: "/sdcard/My Files/b(2).md" },
  ]);

  // Defect #6：引号含空格路径、中文括号【「《、反引号 CLI 命令过滤与线性复杂度
  const edgeLine = '打开 "/sdcard/My Folder/a b.pdf"、\'/data/Sub Dir/x y.kt:7\'、【/sdcard/foo/bar.md】、「/sdcard/a.md」、《file:///sdcard/notes.md#L10-L20》，以及 `/sdcard/My Folder/report 2026.pdf`、`/data/data/ha.chi.neo/a.java:42`、`/sdcard/a.md#L10-L20`，但忽略 `/data/local/tmp/mytool --flag=1 foo`、`/data/local/tmp/mytool && echo ok`、`/data/local/tmp/mytool | grep x`、`/data/local/tmp/mytool key=val`。';
  const rEdge = mod.parseInline(edgeLine);
  const eLinks = rEdge.spans.filter((s) => s.k === "link").map((s) => ({
    text: rEdge.text.slice(s.s, s.e),
    url: s.a,
  }));
  assert.deepEqual(plain(eLinks), [
    { text: "/sdcard/My Folder/a b.pdf", url: "/sdcard/My Folder/a b.pdf" },
    { text: "/data/Sub Dir/x y.kt:7", url: "/data/Sub Dir/x y.kt:7" },
    { text: "/sdcard/foo/bar.md", url: "/sdcard/foo/bar.md" },
    { text: "/sdcard/a.md", url: "/sdcard/a.md" },
    { text: "file:///sdcard/notes.md#L10-L20", url: "/sdcard/notes.md#L10-L20" },
    { text: "/sdcard/My Folder/report 2026.pdf", url: "/sdcard/My Folder/report 2026.pdf" },
    { text: "/data/data/ha.chi.neo/a.java:42", url: "/data/data/ha.chi.neo/a.java:42" },
    { text: "/sdcard/a.md#L10-L20", url: "/sdcard/a.md#L10-L20" },
  ]);

  // 病态反引号串与长引号路径线性时间校验（50ms 预算内）
  for (const bad of [
    "`/sdcard/" + "a ".repeat(8000) + "`",
    "`/sdcard/ " + "a".repeat(20000) + "`",
    '打开 "' + "/sdcard" + "/a b".repeat(3000) + '" 看看',
  ]) {
    const tStart = Date.now();
    mod.parseInline(bad);
    assert.ok(Date.now() - tStart < 100, "病态输入必须线性时间完成（防 ReDoS）");
  }
});

// ── 15. R-35: 冻结 28 项 PASSTHROUGH_TYPES 与 GATED_LIVE_TYPES 双向契约 ──
function parseStringSetFromSource(src, constName) {
  const re = new RegExp(`const\\s+${constName}\\s*=\\s*new\\s+Set\\s*\\(\\s*\\[([\\s\\S]*?)\\]\\s*\\)\\s*;`);
  const m = re.exec(src);
  assert.ok(m, `无法从 gateway/gw/native.mjs 解析 ${constName}`);
  const body = m[1].replace(/\/\/[^\n]*/g, "").replace(/\/\*[\s\S]*?\*\//g, "");
  const rawTokens = body.split(",").map((s) => s.trim()).filter(Boolean);
  assert.ok(rawTokens.length > 0, `${constName} 不得为空集合`);
  const values = [];
  for (const tok of rawTokens) {
    const sm = /^"([^"]+)"$|^'([^']+)'$/.exec(tok);
    assert.ok(sm, `${constName} 包含无法解析的非常量项: ${tok}`);
    values.push(sm[1] ?? sm[2]);
  }
  const set = new Set(values);
  assert.equal(set.size, values.length, `${constName} 源码定义存在重复项`);
  return set;
}

test("R-35：gateway/gw/native.mjs PASSTHROUGH_TYPES(26) 与 GATED_LIVE_TYPES 同 native-event-disposition.json 严格 1-to-1 双射", () => {
  const nativeSrc = fs.readFileSync(NATIVE_MJS_PATH, "utf8");
  const passthroughSet = parseStringSetFromSource(nativeSrc, "PASSTHROUGH_TYPES");
  const gatedLiveSet = parseStringSetFromSource(nativeSrc, "GATED_LIVE_TYPES");
  assert.equal(passthroughSet.size, 26, `PASSTHROUGH_TYPES 数量应冻结为 26，实际 ${passthroughSet.size}`);

  const spec = JSON.parse(fs.readFileSync(EVENT_DISP_PATH, "utf8"));
  assert.equal(spec.schemaVersion, 1);
  assert.equal(spec.passthroughCount, 26);
  assert.ok(Array.isArray(spec.events), "events 必须是数组");
  assert.equal(spec.events.length, 26, `disposition.events 必须恰有 26 项，实际 ${spec.events.length}`);

  const seenIds = new Set();
  const seenTypes = new Set();
  const counts = { direct: 0, patched: 0, ignored: 0 };
  for (const e of spec.events) {
    assert.ok(typeof e.id === "string" && e.id.length > 0, "event 缺少非空 id");
    assert.equal(seenIds.has(e.id), false, `重复 event.id: ${e.id}`);
    seenIds.add(e.id);
    assert.ok(typeof e.type === "string" && e.type.length > 0, `event ${e.id} 缺少非空 type`);
    assert.equal(seenTypes.has(e.type), false, `重复 event.type: ${e.type}`);
    seenTypes.add(e.type);
    assert.ok(
      e.disposition === "direct" || e.disposition === "patched" || e.disposition === "ignored",
      `非法 disposition="${e.disposition}" (${e.type})`,
    );
    counts[e.disposition]++;
    assert.equal(
      Boolean(e.gatedLive),
      gatedLiveSet.has(e.type),
      `${e.type} 的 gatedLive=${e.gatedLive} 与 native.mjs GATED_LIVE_TYPES 不一致`,
    );
    assert.equal(typeof e.emitsUiPatch, "boolean", `${e.type} 缺少布尔 emitsUiPatch`);
    assert.ok(typeof e.javaEventClass === "string" && e.javaEventClass.length > 0, `${e.type} 缺少 javaEventClass`);
    assert.ok(typeof e.reason === "string" && e.reason.length > 0, `${e.type} 缺少 reason`);
    assert.ok(e.sample && typeof e.sample === "object" && e.sample.type === e.type, `${e.type} sample.type 不匹配`);
    if (e.disposition === "patched") {
      assert.equal(e.javaEventClass, "Heartbeat");
      assert.equal(e.gatedLive, true);
      assert.equal(e.emitsUiPatch, true);
      assert.equal(e.patchType, "update_block");
    } else if (e.disposition === "ignored") {
      assert.equal(e.javaEventClass, "Heartbeat");
      assert.equal(e.gatedLive, false);
      assert.equal(e.emitsUiPatch, false);
      assert.equal(e.localSync, "NativeWorkspaceSessionOps.reloadCurrent");
      assert.equal(e.externalSync, "reconnect_full_sync_only");
    } else {
      assert.notEqual(e.javaEventClass, "Heartbeat", `direct 事件 ${e.type} 不得映射到 Heartbeat`);
    }
  }
  assert.deepEqual(counts, { direct: 21, patched: 3, ignored: 2 }, "事件分类计数必须为 21 direct / 3 patched / 2 ignored");
  assert.deepEqual([...seenTypes].sort(), [...passthroughSet].sort(), "disposition.events 必须与 PASSTHROUGH_TYPES 精确 1-to-1 双射");

  // 同步校验 controlEvents (8 项)
  assert.ok(Array.isArray(spec.controlEvents) && spec.controlEvents.length === 8, "controlEvents 必须恰有 8 项");
  const wantCtrl = ["hb", "hello", "patch_blocks", "reset_live", "reset_msg", "session_switched", "sync", "update_block"];
  const ctrlTypes = new Set();
  const ctrlIds = new Set();
  for (const c of spec.controlEvents) {
    assert.ok(typeof c.id === "string" && c.id.length > 0 && !ctrlIds.has(c.id), `重复或空 controlEvent id: ${c.id}`);
    ctrlIds.add(c.id);
    assert.ok(typeof c.type === "string" && !ctrlTypes.has(c.type), `重复或空 controlEvent type: ${c.type}`);
    ctrlTypes.add(c.type);
    assert.ok(typeof c.javaEventClass === "string" && c.javaEventClass.length > 0);
    assert.ok(c.sample && typeof c.sample === "object" && c.sample.type === c.type);
  }
  assert.deepEqual([...ctrlTypes].sort(), wantCtrl);
});

// ── 16. R-35: 活轮次 sub_progress/sub_text/sub_resume 单次 update_block + post-run_end sub_done/bg_done/ag:done 透传 ──
test("R-35：活轮次 sub_progress/sub_text/sub_resume 逐条恰好发 1 次 update_block，且 run_end 后 sub_done/bg_done/ag:done 仍干净透传", async () => {
  _resetNativeForTest();
  const sid = "native-r35-sub-sse";
  const run = {
    id: "r_r35_sub_1", sessionId: sid, cwd: CFG.workspace, text: "派发后台任务",
    startedAt: Date.now(), log: [], ended: false, pend: null, pendTimer: null,
  };
  RUNS.set(run.id, run);
  let sseRes = null;

  try {
    sseRes = makeMockRes();
    const evUrl = `/api/native/events?focus=${sid}`;
    await routeNative(makeMockReq("GET", evUrl), sseRes, new URL("http://127.0.0.1" + evUrl), "/api/native/events");

    runEmit(run, { type: "run_start", text: "派发后台任务" });
    runEmit(run, { type: "tool_use", id: "toolu_sub_a", name: "invoke_subagent", input: { name: "researcher" } });
    runEmit(run, { type: "tool_result", id: "toolu_sub_a", ok: true, isBgLaunch: true, text: "launched" });
    runEmit(run, { type: "tool_use", id: "toolu_bg_b", name: "run_command", input: { CommandLine: "sleep 1" } });
    runEmit(run, { type: "tool_result", id: "toolu_bg_b", ok: true, isBgLaunch: true, text: "bg-started" });
    runEmit(run, { type: "tool_use", id: "toolu_sub_c", name: "invoke_subagent", input: { name: "checker" } });
    runEmit(run, { type: "tool_result", id: "toolu_sub_c", ok: true, isBgLaunch: true, text: "checker-launched" });
    runEmit(run, { type: "tool_use", id: "toolu_bg_d", name: "run_command", input: { CommandLine: "echo fast" } });
    runEmit(run, { type: "tool_result", id: "toolu_bg_d", ok: true, isBgLaunch: true, text: "fast-started" });
    runEmit(run, { type: "tool_use", id: "toolu_sub_e", name: "invoke_subagent", input: { name: "summarizer" } });
    runEmit(run, { type: "tool_result", id: "toolu_sub_e", ok: true, isBgLaunch: true, text: "sum-launched" });
    runEmit(run, { type: "ag", k: "spawn", id: "ag_live_1", toolId: "toolu_sub_a", name: "researcher", by: "main" });
    runEmit(run, { type: "ag", k: "spawn", id: "ag_live_e", toolId: "toolu_sub_e", name: "summarizer", by: "main" });

    const sliceFrom = (startIdx) => sseRes.sseEvents().slice(startIdx).map((x) => x.ev);

    // 1) sub_progress -> 恰好 1 个 update_block + 1 个 passthrough
    let mark = sseRes.sseEvents().length;
    runEmit(run, { type: "sub_progress", id: "ag_live_1", toolId: "toolu_sub_a", summary: "正在读取索引" });
    let deltaEvs = sliceFrom(mark);
    let updProg = deltaEvs.filter((e) => e.type === "update_block");
    assert.equal(updProg.length, 1, "sub_progress 必须恰好发射 1 次 update_block");
    assert.equal(updProg[0].patch?.entryPatches?.[0]?.summary, "正在读取索引");
    assert.equal(deltaEvs.filter((e) => e.type === "sub_progress").length, 1);

    // 2) sub_text -> 恰好 1 个 update_block + 1 个 passthrough
    mark = sseRes.sseEvents().length;
    runEmit(run, { type: "sub_text", id: "ag_live_1", toolId: "toolu_sub_a", delta: "\n命中 3 项" });
    deltaEvs = sliceFrom(mark);
    let updTxt = deltaEvs.filter((e) => e.type === "update_block");
    assert.equal(updTxt.length, 1, "sub_text 必须恰好发射 1 次 update_block");
    assert.equal(updTxt[0].patch?.entryPatches?.[0]?.outputPreview, "launched\n命中 3 项");
    assert.equal(deltaEvs.filter((e) => e.type === "sub_text").length, 1);

    // 3) sub_resume -> 恰好 1 个 update_block + 1 个 passthrough
    mark = sseRes.sseEvents().length;
    runEmit(run, { type: "sub_resume", id: "ag_live_1", toolId: "toolu_sub_a" });
    deltaEvs = sliceFrom(mark);
    let updRes = deltaEvs.filter((e) => e.type === "update_block");
    assert.equal(updRes.length, 1, "sub_resume 必须恰好发射 1 次 update_block");
    assert.equal(updRes[0].patch?.entryPatches?.[0]?.status, "background");
    assert.equal(deltaEvs.filter((e) => e.type === "sub_resume").length, 1);

    // 4) 活轮次内 sub_done / bg_done / ag:done -> 逐条恰好发射 1 次 update_block + 原样透传
    mark = sseRes.sseEvents().length;
    runEmit(run, { type: "sub_done", id: "ag_c", toolId: "toolu_sub_c", status: "completed", ok: true, summary: "检查完成" });
    deltaEvs = sliceFrom(mark);
    assert.equal(deltaEvs.filter((e) => e.type === "update_block").length, 1, "活轮次 sub_done 必须恰好发射 1 次 update_block");
    assert.equal(deltaEvs.filter((e) => e.type === "sub_done").length, 1);

    mark = sseRes.sseEvents().length;
    runEmit(run, { type: "bg_done", id: "bg_d", toolId: "toolu_bg_d", status: "done", ok: true, summary: "fast ok" });
    deltaEvs = sliceFrom(mark);
    assert.equal(deltaEvs.filter((e) => e.type === "update_block").length, 1, "活轮次 bg_done 必须恰好发射 1 次 update_block");
    assert.equal(deltaEvs.filter((e) => e.type === "bg_done").length, 1);

    mark = sseRes.sseEvents().length;
    runEmit(run, { type: "ag", k: "done", id: "ag_live_e", toolId: "toolu_sub_e", name: "summarizer", by: "main", status: "done", summary: "总结完成" });
    deltaEvs = sliceFrom(mark);
    assert.equal(deltaEvs.filter((e) => e.type === "update_block").length, 1, "活轮次 ag:done 必须恰好发射 1 次 tool_group update_block");
    assert.equal(deltaEvs.filter((e) => e.type === "patch_blocks" && e.blocks?.[0]?.type === "ag_mark").length, 1, "活轮次 ag:done 应产出 1 个 ag_mark");
    assert.equal(deltaEvs.filter((e) => e.type === "ag" && e.k === "done").length, 1);

    // 5) 结束主轮次：ctx.liveRuns 回收 run.id，随后晚到的 sub_done / bg_done / ag:done 仍须干净透传且不重开 liveRuns
    endRun(run);
    mark = sseRes.sseEvents().length;
    publish({ type: "sub_done", sessionId: sid, runId: run.id, id: "ag_live_1", toolId: "toolu_sub_a", status: "completed", ok: true, summary: "子代理完成" });
    publish({ type: "bg_done", sessionId: sid, runId: run.id, id: "bg_1", toolId: "toolu_bg_b", status: "done", ok: true, summary: "后台命令完成" });
    publish({ type: "ag", k: "done", sessionId: sid, runId: run.id, id: "ag_live_1", toolId: "toolu_sub_a", name: "researcher", by: "main", status: "done" });

    const postEnd = sliceFrom(mark);
    assert.equal(postEnd.filter((e) => e.type === "update_block" || e.type === "patch_blocks").length, 0,
      "run_end 后 GATED_LIVE_TYPES 不得重建 liveRuns 或发多余 UI patch");
    assert.equal(postEnd.filter((e) => e.type === "sub_done" && e.toolId === "toolu_sub_a").length, 1, "post-run_end sub_done 必须干净透传");
    assert.equal(postEnd.filter((e) => e.type === "bg_done" && e.toolId === "toolu_bg_b").length, 1, "post-run_end bg_done 必须干净透传");
    assert.equal(postEnd.filter((e) => e.type === "ag" && e.k === "done" && e.id === "ag_live_1").length, 1, "post-run_end ag:done 必须干净透传");
  } finally {
    if (run.pendTimer) clearTimeout(run.pendTimer);
    RUNS.delete(run.id);
    sseRes?.destroy();
  }
});

// ── 17. R-35: 前向分页 (?after=) 连续步进到尾部 + 仅尾页挂载活块契约 ────
test("R-35：/api/native/session/:id 前向分页 (?anchor= + ?after=) 零空洞零重复步进至尾部，且活块仅在 !hasMoreNewer 时挂载", async () => {
  const projDir = path.join(PATHS.projects, "test-native-r35-fwd");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "native-r35-forward-1";
  const file = path.join(projDir, `${sid}.jsonl`);

  const lines = [];
  for (let i = 0; i < 32; i++) {
    lines.push(JSON.stringify({
      type: "user", uuid: `u-fwd-${i}`, cwd: CFG.workspace,
      message: { role: "user", content: `前向分页第 ${i} 问` },
    }));
    lines.push(JSON.stringify({
      type: "assistant", uuid: `a-fwd-${i}`,
      message: { role: "assistant", content: [{ type: "text", text: `前向分页第 ${i} 答` }] },
    }));
  }
  fs.writeFileSync(file, lines.join("\n") + "\n");

  const run = {
    id: "r_r35_fwd_live", sessionId: sid, cwd: CFG.workspace, text: "最新实时追问",
    startedAt: Date.now() + 60_000, log: [], ended: false, pend: null, pendTimer: null,
  };
  RUNS.set(run.id, run);
  runEmit(run, { type: "run_start", text: "最新实时追问" });
  runEmit(run, { type: "delta", text: "尚未落盘的尾页活内容" });

  const getPage = async (urlPath) => {
    const rq = makeMockReq("GET", urlPath);
    const rs = makeMockRes();
    await routeNative(rq, rs, new URL("http://127.0.0.1" + urlPath), `/api/native/session/${sid}`);
    assert.equal(rs.statusCode, 200);
    return rs.json();
  };

  try {
    // 1) 从 anchor=start 起步：应返回 anchored=true、hasMoreNewer=true、非空 nextCursor，且不得提前附带活块
    const p0 = await getPage(`/api/native/session/${sid}?anchor=start&limit=36`);
    assert.equal(p0.anchored, true);
    assert.equal(p0.hasMoreNewer, true);
    assert.match(p0.nextCursor, /^[1-9]\d*:0$/, `锚定中段页应返回合法 nextCursor，实际 ${p0.nextCursor}`);
    assert.equal(p0.blocks.some((b) => String(b.msgId || "").startsWith("live:")), false, "hasMoreNewer=true 时绝不得挂载 live:* 块");

    // 2) 按 ?after=<nextCursor> 连续前向翻页到尾部
    const pages = [p0];
    const seenPersistedIds = new Set(p0.blocks.map((b) => b.blockId));
    let nextCur = p0.nextCursor;
    let moreNewer = p0.hasMoreNewer;
    let guard = 0;
    while (moreNewer && guard++ < 20) {
      const pn = await getPage(`/api/native/session/${sid}?after=${encodeURIComponent(nextCur)}&limit=36`);
      assert.equal(pn.anchored, false, "?after= 续读页 anchored 必须为 false");
      const hasLive = pn.blocks.some((b) => String(b.msgId || "").startsWith("live:"));
      if (pn.hasMoreNewer) {
        assert.match(pn.nextCursor, /^[1-9]\d*:0$/);
        assert.equal(hasLive, false, "非尾页 (?after= 且 hasMoreNewer=true) 不得挂载活块");
      } else {
        assert.equal(pn.nextCursor, "", "到达真实尾部后 nextCursor 必须为空串");
        assert.equal(hasLive, true, "到达真实尾部 (!hasMoreNewer) 时必须挂载活轮次 live:* 块");
      }
      for (const b of pn.blocks) {
        if (String(b.msgId || "").startsWith("live:")) continue;
        assert.equal(seenPersistedIds.has(b.blockId), false, `前向分页出现重复持久化 blockId: ${b.blockId}`);
        seenPersistedIds.add(b.blockId);
      }
      pages.push(pn);
      nextCur = pn.nextCursor;
      moreNewer = pn.hasMoreNewer;
    }

    assert.equal(moreNewer, false, "必须完整走到文件尾部");
    assert.ok(pages.length >= 3, `期望至少 3 页前向续读，实际 ${pages.length}`);

    // 3) 全部 32 轮持久化消息顺序完整零空洞
    const allPersisted = pages.flatMap((pg) => pg.blocks).filter((b) => !String(b.msgId || "").startsWith("live:"));
    const foundTurns = [];
    for (const b of allPersisted) {
      const m = b.type === "paragraph" && b.role === "user" && /^前向分页第 (\d+) 问$/.exec(b.text);
      if (m) foundTurns.push(Number(m[1]));
    }
    assert.deepEqual(foundTurns, Array.from({ length: 32 }, (_, i) => i), "前向分页所有 32 轮提问必须严格按序零空洞零重复");

    // 4) 复合游标 <byteOff>:<blockIdx> 传入 ?after= 时严格从块偏移续读（不静默重置为 :0），越界时拒返 409（R2-H04）
    const byteOff = p0.nextCursor.split(":")[0];
    const fromCompound = await getPage(`/api/native/session/${sid}?after=${encodeURIComponent(`${byteOff}:12`)}&limit=36`);
    assert.equal(fromCompound.cursor, `${byteOff}:12`);
    const fromZeroTail = allPersisted.slice(p0.blocks.length + 12);
    assert.deepEqual(
      plain(fromCompound.blocks.filter((b) => !String(b.msgId || "").startsWith("live:")).slice(0, 12)),
      plain(fromZeroTail.slice(0, 12)),
      "复合游标 ?after=<off>:12 必须精确对齐从 <off> 起第 12 块开始续读",
    );
    const oobRq = makeMockReq("GET", `/api/native/session/${sid}?after=${encodeURIComponent(`${byteOff}:9999`)}&limit=36`);
    const oobRs = makeMockRes();
    await routeNative(oobRq, oobRs, new URL(`http://127.0.0.1/api/native/session/${sid}?after=${encodeURIComponent(`${byteOff}:9999`)}&limit=36`), `/api/native/session/${sid}`);
    assert.equal(oobRs.statusCode, 409, "越界复合游标 ?after=<off>:9999 必须拒绝 409 而非静默倒退回 :0");
  } finally {
    if (run.pendTimer) clearTimeout(run.pendTimer);
    RUNS.delete(run.id);
    fs.rmSync(file, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

// ── 18. R-35: 断线 Last-Event-ID 续传过滤与陈旧 boot 降级全量重连 ────────
test("R-35：断线 Last-Event-ID 续传补发 session_msg_deleted/restored 与作用域 perm_mode，跳过 state/全局 perm_mode，陈旧 boot 返回 resume=false", async () => {
  _resetNativeForTest();
  const sid = "native-r35-catchup";
  let rInit = null, rResume = null, rStale = null;

  try {
    rInit = makeMockRes();
    await routeNative(
      makeMockReq("GET", `/api/native/events?focus=${sid}`),
      rInit,
      new URL(`http://127.0.0.1/api/native/events?focus=${sid}`),
      "/api/native/events",
    );
    const hello0 = rInit.sseEvents().find((x) => x.ev.type === "hello");
    assert.ok(hello0, "首次建连必须收到 hello");
    const lastId = `${BOOT}.${hello0.ev.busSeq}`;
    rInit.destroy();

    // 断线期间发布混合事件
    publish({ type: "state", runs: [], queue: [], interrupted: [] });
    publish({ type: "perm_mode", mode: "plan" }); // 全局无作用域 perm_mode -> 必须跳过
    publish({ type: "perm_mode", mode: "acceptEdits", sessionId: sid }); // 会话作用域 perm_mode -> 必须补发
    publish({ type: "session_msg_deleted", sessionId: sid, which: "bot", removed: 1, size: 128 });
    publish({ type: "session_msg_restored", sessionId: sid });

    // 1) 同 boot 携带 Last-Event-ID 续传
    rResume = makeMockRes();
    await routeNative(
      makeMockReq("GET", `/api/native/events?focus=${sid}`, { headers: { "last-event-id": lastId } }),
      rResume,
      new URL(`http://127.0.0.1/api/native/events?focus=${sid}`),
      "/api/native/events",
    );
    const evs = rResume.sseEvents().map((x) => x.ev);
    assert.equal(evs[0].type, "hello");
    assert.equal(evs[0].resume, true);
    const syncIdx = evs.findIndex((e) => e.type === "sync");
    assert.ok(syncIdx > 0, "续传尾帧必须包含 sync");
    const catchup = evs.slice(1, syncIdx);

    assert.equal(catchup.some((e) => e.type === "state"), false, "续传环必须跳过历史 state 快照防状态倒流");
    assert.equal(
      catchup.some((e) => e.type === "perm_mode" && !e.sessionId && !e.runId),
      false,
      "续传环必须跳过无作用域全局 perm_mode",
    );
    assert.equal(
      catchup.some((e) => e.type === "perm_mode" && e.sessionId === sid && e.mode === "acceptEdits"),
      true,
      "续传环必须补发带 sessionId 作用域的 perm_mode",
    );
    assert.equal(
      catchup.some((e) => e.type === "session_msg_deleted" && e.sessionId === sid),
      true,
      "续传环必须补发 session_msg_deleted",
    );
    assert.equal(
      catchup.some((e) => e.type === "session_msg_restored" && e.sessionId === sid),
      true,
      "续传环必须补发 session_msg_restored",
    );

    // 2) 陈旧 boot 重连必须降级 resume=false
    rStale = makeMockRes();
    await routeNative(
      makeMockReq("GET", `/api/native/events?focus=${sid}`, { headers: { "last-event-id": "staleboot000.1" } }),
      rStale,
      new URL(`http://127.0.0.1/api/native/events?focus=${sid}`),
      "/api/native/events",
    );
    const staleEvs = rStale.sseEvents().map((x) => x.ev);
    assert.equal(staleEvs[0].type, "hello");
    assert.equal(staleEvs[0].resume, false, "陈旧 boot 重连必须返回 resume=false");
    assert.equal(staleEvs[staleEvs.length - 1].type, "sync");
  } finally {
    rInit?.destroy();
    rResume?.destroy();
    rStale?.destroy();
  }
});

// ── 19. R-77: 内聚纯构造（公式跨度 + 货币分支、图片/段落/注记、历史与实时块形一致） ──
test("R-77：emitMath 公式跨度平移与货币分支保留、图片块形状/ID 递增与历史实时块形等价", () => {
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });

  // 1) \(...\) 与 $...$ 经统一 emitMath 产出完全等价的 math + 上下标平移跨度；货币判断仅留在 $...$ 分支
  const pParen = mod.parseInline("前 \\(x^{abc} + \\alpha_0\\) 后", 0, null, false);
  const pDollar = mod.parseInline("前 $x^{abc} + \\alpha_0$ 后", 0, null, false);
  assert.deepEqual(plain(pParen), plain(pDollar), "\\(...\\) 与 $...$ 公式输出与跨度平移必须完全等价");
  assert.equal(pDollar.spans.some((s) => s.k === "math" && s.a === "x^{abc} + \\alpha_0"), true);
  const supSpan = pDollar.spans.find((s) => s.k === "sup");
  assert.ok(supSpan, "不可映射上标应生成平移后的 sup span");
  assert.equal(pDollar.text.slice(supSpan.s, supSpan.e), "abc");

  const currency = mod.parseInline("价格 $10 和 $20 元，另有 \\(10\\) 与 $10+x$", 0, null, false);
  assert.equal(currency.text.includes("$10 和 $20"), true, "$10 和 $20 货币分支必须保留为普通文本");
  const mathSpans = plain(currency.spans).filter((s) => s.k === "math");
  assert.deepEqual(
    mathSpans.map((s) => s.a),
    ["10", "10+x"],
    "\\(10\\) 不受货币分支拦截，非纯数字空白的 $10+x$ 仍按公式解析",
  );

  // 2) 图片块统一构造：本地 Markdown / 远程 Markdown / 单行本地路径 / 用户 @图片与大附件，保持 nextId() 连续递增
  const userBlocks = plain(mod.parseMarkdownBlocks(
    "标题\n===\n\n![本地](/data/a.png)\n\n![远端](https://example.com/b.jpg)\n\n/sdcard/c.webp\n\n@/sdcard/d.png [附件：/sdcard/big.png · 9 MB，文件较大没有直接读入，需要时按路径读取]",
    { msgId: "u:img77", role: "user", streaming: false },
  ));
  assert.deepEqual(
    userBlocks.map((b) => [b.blockId, b.type]),
    [
      ["u:img77:b0", "paragraph"],
      ["u:img77:b1", "image"],
      ["u:img77:b2", "image"],
      ["u:img77:b3", "image"],
      ["u:img77:b4", "image"],
      ["u:img77:b5", "note"],
    ],
    "nextId() 序列与各块类型必须严格连续不变",
  );
  assert.deepEqual(plain(userBlocks[1]), {
    blockId: "u:img77:b1", msgId: "u:img77", role: "user", type: "image",
    path: "/data/a.png", url: "", alt: "本地", width: 0, height: 0, missing: false,
  });
  assert.deepEqual(plain(userBlocks[2]), {
    blockId: "u:img77:b2", msgId: "u:img77", role: "user", type: "image",
    path: "", url: "https://example.com/b.jpg", alt: "远端", width: 0, height: 0, missing: false,
  });
  assert.deepEqual(plain(userBlocks[3]), {
    blockId: "u:img77:b3", msgId: "u:img77", role: "user", type: "image",
    path: "/sdcard/c.webp", url: "", alt: "/sdcard/c.webp", width: 0, height: 0, missing: false,
  });
  assert.deepEqual(plain(userBlocks[4]), {
    blockId: "u:img77:b4", msgId: "u:img77", role: "user", type: "image",
    path: "/sdcard/d.png", url: "", alt: "/sdcard/d.png", width: 0, height: 0, missing: false,
  });
  assert.equal(userBlocks[5].role, "user");
  assert.equal(userBlocks[5].text, "📎 /sdcard/big.png");

  // 3) 历史 itemsToBlocks 与实时 reduceLiveEvent 共用 msg_header / tool_group / hookctx / ag_mark / incomplete / msg_footer 构造，字段形完全一致
  const hist = mod.itemsToBlocks([
    { role: "hookctx", uuid: "a77", event: "PreToolUse", text: "1234567890" },
    { role: "thinking", uuid: "a77", text: "分析问题" },
    { role: "tool_use", uuid: "a77", id: "t77", name: "read_file", input: { Path: "/w/foo.js" } },
    { role: "tool_result", id: "t77", ok: true, text: "ok" },
    { role: "ag_mark", uuid: "a77", name: "Researcher", status: "stopped" },
    { role: "assistant", uuid: "a77", text: "完成", durationMs: 1500, interrupted: true },
  ], { pageKey: "p77", cwd: "/w" }).blocks;

  const st = mod.createLiveTurnState("r77", "s77", 1, { cwd: "/w", compactToolPatches: true });
  let liveDoc = { schemaEpoch: 1, blocks: [] };
  for (const ev of [
    { type: "run_start", runId: "r77", sessionId: "s77" },
    { type: "hook_ctx", event: "PreToolUse", text: "1234567890" },
    { type: "thinking_delta", text: "分析问题" },
    { type: "tool_use", id: "t77", name: "read_file", input: { Path: "/w/foo.js" } },
    { type: "tool_result", id: "t77", ok: true, text: "ok" },
    { type: "ag", k: "done", id: "ag77", name: "Researcher", by: "main", status: "stopped" },
    { type: "delta", text: "完成" },
    { type: "run_end", aborted: true, durationMs: 1500 },
  ]) {
    for (const p of mod.reduceLiveEvent(st, ev)) liveDoc = mod.applyNativePatch(liveDoc, p);
  }

  const shapeOf = (blocks) => plain(blocks).map((c) => {
    delete c.blockId;
    delete c.msgId;
    if (c.type === "tool_group") {
      c.items = c.items.map((it) => {
        const ic = { ...it };
        if (ic.kind === "thinking") delete ic.id;
        return ic;
      });
    }
    return c;
  });
  assert.deepEqual(shapeOf(liveDoc.blocks), shapeOf(hist), "历史与实时经统一构造器产出的所有块结构与字段必须逐块完全一致");
});

// ── 20. R-78: 状态写权分区回归（开放段 / replacePrev / 跨页结果 / epoch 失效） ──
test("R-78：开放段与思考关闭发帧、replacePrev 合并补丁、跨页结果回填与 schemaEpoch 失效隔离", () => {
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
  const runSeq = (events, opts = {}) => {
    const st = mod.createLiveTurnState("r78", "s78", opts.epoch || 1, {
      mergeProse: !!opts.mergeProse,
      compactToolPatches: opts.compactToolPatches !== false,
      cwd: opts.cwd || "/w",
    });
    let doc = { schemaEpoch: opts.epoch || 1, blocks: [] };
    const patches = [];
    for (const ev of events) {
      const ps = mod.reduceLiveEvent(st, ev);
      for (const p of ps) {
        patches.push(plain(p));
        doc = mod.applyNativePatch(doc, p);
      }
    }
    return { st, doc, patches };
  };

  // 1) 开放段：局部回撤 / 全量清空 / 全量覆盖 assistant_text / 思考关闭独立发帧 vs 随新工具合发
  const openRun = runSeq([
    { type: "run_start", runId: "r78", sessionId: "s78" },
    { type: "thinking_delta", text: "先思考" },
    // tool_use 必须把关闭思考 + 追加工具合并到同一帧 update_block
    { type: "tool_use", id: "tu78_1", name: "read_file", input: { Path: "/w/a.js" } },
    { type: "tool_result", id: "tu78_1", ok: true, text: "a" },
    // 新一轮思考紧跟正文 delta -> 必须单独发 update_block 关闭思考再发正文 patch_blocks
    { type: "thinking_delta", text: "再思考" },
    { type: "delta", text: "第一段正文\n\n第二段未完成" },
    { type: "discard_partial", text: 3 }, // 修剪“未完成” -> “第二段”
    { type: "assistant_text", text: "全量覆盖第一段\n\n全量覆盖第二段" },
    { type: "discard_partial", text: true }, // 整段清空
    { type: "discard_partial", text: true }, // 已空再次丢弃不得发多余补丁
    { type: "delta", text: "最终正文" },
    { type: "run_end", aborted: false },
  ]);
  const toolUsePatch = openRun.patches.find(
    (p) => p.type === "update_block" && p.patch?.entryPatches?.some((ep) => ep.id === "tu78_1"),
  );
  assert.ok(toolUsePatch, "tool_use 必须发出工具组 update_block");
  assert.equal(
    toolUsePatch.patch.entryPatches.some((ep) => ep.status === "done" && ep.id.startsWith("think_")),
    true,
    "tool_use 必须将前置思考结束与新工具合发在同一帧",
  );
  const soloThinkClose = openRun.patches.filter(
    (p) => p.type === "update_block"
      && Array.isArray(p.patch?.entryPatches)
      && p.patch.entryPatches.length === 1
      && p.patch.entryPatches[0].id.startsWith("think_")
      && p.patch.entryPatches[0].status === "done",
  );
  assert.equal(soloThinkClose.length, 1, "正文 delta 必须独立发一帧 update_block 关闭前置思考");
  const finalParas = plain(openRun.doc.blocks).filter((b) => b.type === "paragraph");
  assert.deepEqual(finalParas.map((b) => b.text), ["最终正文"], "开放段回撤/覆盖/清空后最终只保留收口正文");

  // 2) replacePrev：mergeProse=true 跨冻结边界与收口精确回退 1 块，超过 2400 字不触发 replacePrev 且与单次解析等价
  const p1 = "第一段内容。";
  const p2 = "第二段内容。";
  const p3 = "第三段内容。";
  const p4Long = "超长段" + "甲".repeat(2395);
  const fullMd = [p1, p2, p3, p4Long].join("\n\n");
  const proseStream = runSeq([
    { type: "run_start", runId: "r78", sessionId: "s78" },
    { type: "delta", text: p1 + "\n\n" + p2 + "\n\n尾1\n" }, // 冻结 p1（segOpenProse=[p1]），p2+尾1 待冻
    { type: "delta", text: "\n" + p3 + "\n\n尾2\n" }, // 触发 replacePrev 将 p2 合并进 p1:prose
    { type: "delta", text: "\n" },
    { type: "run_end", aborted: false },
  ], { mergeProse: true });
  const proseReplacePatch = proseStream.patches.find(
    (p) => p.type === "patch_blocks"
      && p.fromIndex === 1
      && p.deleteCount >= 2
      && p.blocks.some((b) => b.type === "msg_prose" && b.blockId.endsWith(":prose")),
  );
  assert.ok(proseReplacePatch, "mergeProse 跨冻结边界必须触发 replacePrev（fromIndex 回退 1 并原地替换为 msg_prose）");

  const splitFull = runSeq([
    { type: "run_start", runId: "r78", sessionId: "s78" },
    { type: "delta", text: p1 + "\n\n" },
    { type: "delta", text: p2 + "\n\n" },
    { type: "delta", text: p3 + "\n\n" },
    { type: "delta", text: p4Long },
    { type: "run_end", aborted: false },
  ], { mergeProse: true });
  const oneShot = runSeq([
    { type: "run_start", runId: "r78", sessionId: "s78" },
    { type: "delta", text: fullMd },
    { type: "run_end", aborted: false },
  ], { mergeProse: true });
  assert.deepEqual(plain(splitFull.doc.blocks), plain(oneShot.doc.blocks), "含 2400 字上限的 replacePrev 流式合并必须与一次性解析逐块等价");
  const mergedBlocks = plain(splitFull.doc.blocks).filter((b) => b.type === "msg_prose" || b.type === "paragraph");
  assert.equal(mergedBlocks.length, 2, "前 3 段应合并为 1 个 msg_prose，超 2400 字的第 4 段独立成 paragraph");
  assert.equal(mergedBlocks[0].type, "msg_prose");
  assert.equal(mergedBlocks[1].type, "paragraph");

  // 3) 跨页结果：newerPage 仅吐出孤儿 tool_result，olderPage 通过 toolResultsMap 或 applyExtraToolResultsInPlace 准确回填
  const newerConv = mod.itemsToBlocks([
    { role: "tool_result", id: "cross_ok", ok: true, text: "跨页成功" },
    { role: "tool_result", id: "cross_err", ok: false, text: "跨页失败" },
    { role: "tool_use", id: "local_t", name: "read_file", input: { Path: "/w/local.js" } },
    { role: "tool_result", id: "local_t", ok: true, text: "同页消费" },
  ], { pageKey: "p_new" });
  const orphans = plain(newerConv.orphanToolResults);
  assert.deepEqual(Object.keys(orphans).sort(), ["cross_err", "cross_ok"], "同页已消费的 tool_result 不得进入 orphanToolResults");

  const olderItems = [
    { role: "tool_use", id: "cross_ok", name: "read_file", input: { Path: "/w/ok.js" } },
    { role: "tool_use", id: "cross_err", name: "run_command", input: { CommandLine: "false" } },
    { role: "tool_use", id: "still_missing", name: "read_file", input: { Path: "/w/miss.js" } },
  ];
  const olderResolved = mod.itemsToBlocks(olderItems, { pageKey: "p_old", toolResultsMap: orphans, live: false });
  const tgResolved = plain(olderResolved.blocks).find((b) => b.type === "tool_group");
  assert.deepEqual(
    tgResolved.items.map((it) => [it.id, it.status, it.outputPreview]),
    [
      ["cross_ok", "done", "跨页成功"],
      ["cross_err", "error", "跨页失败"],
      ["still_missing", "unknown", ""],
    ],
    "itemsToBlocks 通过 toolResultsMap 回填跨页结果且未匹配项按 !live 标 unknown",
  );
  const olderUnresolved = plain(mod.itemsToBlocks(olderItems, { pageKey: "p_old", live: false }).blocks);
  applyExtraToolResultsInPlace(olderUnresolved, orphans, mod);
  const tgLookahead = olderUnresolved.find((b) => b.type === "tool_group");
  assert.deepEqual(tgLookahead.items, tgResolved.items, "applyExtraToolResultsInPlace 跨页回填应与 toolResultsMap 产出一致条目状态");

  // 4) schemaEpoch 失效与补丁应用纯度：过时 epoch 丢弃、<=epoch 的 reset_live 忽略、>epoch 仅清 live:* 且不篡改入参
  const histBlk = { blockId: "a:h1:b0", msgId: "a:h1", role: "assistant", type: "paragraph", variant: "body", level: 0, indent: 0, marker: "", checked: false, text: "历史正文", spans: [] };
  const liveBlk = { blockId: "live:r78:a1:head", msgId: "live:r78:a1", role: "assistant", type: "msg_header", label: "Antigravity", badge: "", streaming: true };
  const initDoc = { schemaEpoch: 3, blocks: [histBlk, liveBlk] };
  const initSnapshot = plain(initDoc);

  // 同/旧 epoch reset_live 必须被忽略
  const sameReset = mod.applyNativePatch(initDoc, { type: "reset_live", schemaEpoch: 3 });
  assert.deepEqual(plain(sameReset), initSnapshot, "reset_live schemaEpoch <= 当前值不得清空 live 块");

  // 旧 epoch patch_blocks / update_block / reset_msg 全部必须被丢弃
  assert.deepEqual(
    plain(mod.applyNativePatch(initDoc, { type: "patch_blocks", msgId: "live:r78:a1", schemaEpoch: 2, fromIndex: 0, deleteCount: 1, blocks: [] })),
    initSnapshot,
    "过时 schemaEpoch 的 patch_blocks 必须被丢弃",
  );
  assert.deepEqual(
    plain(mod.applyNativePatch(initDoc, { type: "update_block", blockId: "live:r78:a1:head", schemaEpoch: 2, patch: { badge: "过时" } })),
    initSnapshot,
    "过时 schemaEpoch 的 update_block 必须被丢弃",
  );
  assert.deepEqual(
    plain(mod.applyNativePatch(initDoc, { type: "reset_msg", msgId: "a:h1", schemaEpoch: 2, blocks: [] })),
    initSnapshot,
    "过时 schemaEpoch 的 reset_msg 必须被丢弃",
  );

  // 新 epoch reset_live 仅清理 live:* 块、保留历史块，并拦截旧 epoch 后续补丁、放行新 epoch 补丁
  const afterReset = mod.applyNativePatch(initDoc, { type: "reset_live", schemaEpoch: 4 });
  assert.equal(afterReset.schemaEpoch, 4);
  assert.deepEqual(plain(afterReset.blocks), [histBlk], "新 epoch reset_live 必须仅清 live:* 块并完整保留历史块");
  assert.deepEqual(plain(initDoc), initSnapshot, "applyNativePatch 严禁原地篡改入参文档对象");

  const staleAfterReset = mod.applyNativePatch(afterReset, {
    type: "patch_blocks", msgId: "live:r78:a1", schemaEpoch: 3, fromIndex: 0, deleteCount: 0, blocks: [liveBlk],
  });
  assert.deepEqual(plain(staleAfterReset.blocks), [histBlk], "reset_live 升代后旧 epoch=3 的补丁必须被丢弃");

  const freshLive = { ...liveBlk, blockId: "live:r78:a2:head", msgId: "live:r78:a2" };
  const accepted = mod.applyNativePatch(afterReset, {
    type: "patch_blocks", msgId: "live:r78:a2", schemaEpoch: 4, fromIndex: 0, deleteCount: 0, blocks: [freshLive],
  });
  assert.deepEqual(plain(accepted.blocks), [histBlk, freshLive], "新 epoch=4 的补丁应正常合入文档");
});

test("Audit4 P2-2: buildNativeSessionPage 回溯到 user 后仅调用一次 toBlocks 且 blockId 与最终 pageCursor 对齐", async () => {
  const nativeSrc = fs.readFileSync(NATIVE_MJS_PATH, "utf8");
  const loopMatch = nativeSrc.match(/(while\s*\(pageCursor\s*>\s*0[\s\S]*?\})\s*\n\s*const conv = toBlocks\(pageCursor\);/);
  assert.ok(loopMatch, "native.mjs 必须在 rewind 循环结束后单次调用 toBlocks(pageCursor)");
  assert.equal(loopMatch[1].includes("toBlocks("), false, "rewind 循环体内不得重复调用 toBlocks");

  // 构造跨分块会话：第一条为 user，随后连续 70 条 tool_use/tool_result 跨越 itemLimit，验证回溯后 blockId 前缀一致
  const sid = "native-rewind-single-toblocks";
  const projDir = path.join(PATHS.projects, "rewind-test");
  fs.mkdirSync(projDir, { recursive: true });
  const file = path.join(projDir, `${sid}.jsonl`);
  const rows = [
    { type: "user", uuid: "u-root", message: { role: "user", content: "检查全部模块" } },
  ];
  for (let i = 0; i < 65; i++) {
    rows.push({
      type: "assistant",
      message: { role: "assistant", content: [{ type: "tool_use", id: `t_${i}`, name: "Read", input: { file_path: `/ws/f${i}.txt` } }] },
    });
    rows.push({
      type: "user",
      message: { role: "user", content: [{ type: "tool_result", tool_use_id: `t_${i}`, content: `ok_${i}` }] },
    });
  }
  rows.push({ type: "assistant", message: { role: "assistant", content: [{ type: "text", text: "全部检查完成。" }] } });
  fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join("\n") + "\n", "utf8");

  const page = await buildNativeSessionPage(file, { id: sid, cursor: "", budget: 120, itemLimit: 20, cwd: "/ws" });
  assert.ok(page.blocks.length > 0, "回溯后的历史页应返回有效 blocks");
  assert.ok(page.blocks.some((b) => b.type === "paragraph" && b.text === "检查全部模块"), "应完整回溯至 user 起始消息");
  const [cursorByte] = String(page.cursor || "0:0").split(":");
  assert.equal(cursorByte, "0", "回溯至文件头部后 pageCursor 应归 0");
  const anonBlocks = page.blocks.filter((b) => /^o\d+:/.test(b.blockId));
  for (const b of anonBlocks) {
    assert.ok(b.blockId.startsWith(`o${cursorByte}:`), `blockId(${b.blockId}) 必须对齐最终 pageCursor(${cursorByte})`);
  }
});

test("H2: 81 组工具重型首轮 + 19 轮后续问答：尾页锚点与反向复合游标拼接后与完整排版逐块一致", async () => {
  const sid = "native-h2-heavy-tool-reverse-cursor";
  const projDir = path.join(PATHS.projects, "h2-reverse-test");
  fs.mkdirSync(projDir, { recursive: true });
  const file = path.join(projDir, `${sid}.jsonl`);

  const u0 = "10000000-0000-4000-8000-000000000000";
  const a0Text = "10000000-0000-4000-8000-000000000001";
  const rows = [
    { type: "user", sessionId: sid, uuid: u0, cwd: "/ws", message: { role: "user", content: "第一轮重工具提问" } },
  ];
  for (let i = 0; i < 81; i++) {
    const tid = `h2_tool_${i}`;
    rows.push({ type: "assistant", sessionId: sid, uuid: `10000000-0000-4000-8000-${String(100 + i * 2).padStart(12, "0")}`, message: { role: "assistant", content: [{ type: "tool_use", id: tid, name: "Bash", input: { command: `cmd ${i}` } }] } });
    rows.push({ type: "user", sessionId: sid, uuid: `10000000-0000-4000-8000-${String(101 + i * 2).padStart(12, "0")}`, message: { role: "user", content: [{ type: "tool_result", tool_use_id: tid, content: `out_${i}` }] } });
  }
  rows.push({ type: "assistant", sessionId: sid, uuid: a0Text, message: { role: "assistant", content: [{ type: "text", text: "第一轮最终完整正文 H2_FINAL_TEXT" }] } });

  let lastAsstUuid = "";
  for (let t = 1; t <= 19; t++) {
    const uId = `20000000-0000-4000-8000-${String(t * 2).padStart(12, "0")}`;
    const aId = `20000000-0000-4000-8000-${String(t * 2 + 1).padStart(12, "0")}`;
    lastAsstUuid = aId;
    const qText = t === 5 ? "# 带标题和列表的提问\n\n- 项一\n- 项二\n- 项三" : `后续提问 ${t}`;
    rows.push({ type: "user", sessionId: sid, uuid: uId, cwd: "/ws", message: { role: "user", content: qText } });
    rows.push({ type: "assistant", sessionId: sid, uuid: aId, message: { role: "assistant", content: [{ type: "text", text: `后续回答 ${t}` }] } });
  }
  fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join("\n") + "\n", "utf8");

  const getPage = async (urlPath) => {
    const rq = makeMockReq("GET", urlPath);
    const rs = makeMockRes();
    await routeNative(rq, rs, new URL("http://127.0.0.1" + urlPath), `/api/native/session/${sid}`);
    assert.equal(rs.statusCode, 200);
    return rs.json();
  };

  try {
    // 完整排版基线
    const fullItems = rows.flatMap((r) => transcriptItems(r));
    const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC);
    const fullBlocks = mod.itemsToBlocks(fullItems, { pageKey: "o0", mergeProse: true, cwd: "/ws" }).blocks;

    // 锚点跳转最后一条助手回复（默认 limit=120）
    const rawBuf = fs.readFileSync(file);
    const lastOff = rawBuf.indexOf(Buffer.from(`"uuid":"${lastAsstUuid}"`, "utf8"));
    const lineStart = rawBuf.lastIndexOf(0x0a, lastOff) + 1;
    const anchorPage = await getPage(`/api/native/session/${sid}?anchor=${encodeURIComponent(lastAsstUuid)}&off=${lineStart}&limit=120`);
    assert.equal(anchorPage.anchored, true);
    assert.equal(anchorPage.hasMore, true, "超过 120 块时锚点页应有前置旧页");

    // 按返回的复合游标持续向旧翻页直到开头
    const pages = [anchorPage];
    let cur = anchorPage.cursor;
    let hasMore = anchorPage.hasMore;
    for (let step = 0; step < 10 && hasMore; step++) {
      const older = await getPage(`/api/native/session/${sid}?before=${encodeURIComponent(cur)}&limit=120`);
      pages.unshift(older);
      cur = older.cursor;
      hasMore = older.hasMore;
    }
    assert.equal(hasMore, false, "反翻应完整到达文件开头");

    const stitched = pages.flatMap((p) => p.blocks);
    assert.equal(stitched.length, fullBlocks.length, `拼接块数(${stitched.length}) 必须与完整排版(${fullBlocks.length}) 一致`);
    assert.ok(stitched.some((b) => String(b.text || "").includes("H2_FINAL_TEXT")), "第一轮最终正文绝不能在反向翻页中丢失");
    const firstToolGroup = stitched.find((b) => b.type === "tool_group" && b.msgId === `a:${a0Text}`);
    assert.ok(firstToolGroup, `第一轮工具组必须归属正确 UUID a:${a0Text}（不得退化为合成 o0:m2）`);
    assert.equal(firstToolGroup.items.length, 81, "第一轮工具组必须完整包含全部 81 条工具记录");

    // 逐块核对 blockId、msgId、type、text 与 footer 顺序
    for (let i = 0; i < fullBlocks.length; i++) {
      assert.equal(stitched[i].blockId, fullBlocks[i].blockId, `第 ${i} 块 blockId 不一致`);
      assert.equal(stitched[i].msgId, fullBlocks[i].msgId, `第 ${i} 块 msgId 不一致`);
      assert.equal(stitched[i].type, fullBlocks[i].type, `第 ${i} 块 type 不一致`);
      assert.equal(stitched[i].text ?? "", fullBlocks[i].text ?? "", `第 ${i} 块正文不一致`);
    }
  } finally {
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("M-05: 单轮超 300 块的长助手回复：anchor 严格守住 limit=120 并通过复合 nextCursor 完整续翻", async () => {
  const sid = "native-m05-giant-turn-budget";
  const projDir = path.join(PATHS.projects, "m05-giant-test");
  fs.mkdirSync(projDir, { recursive: true });
  const file = path.join(projDir, `${sid}.jsonl`);

  const u0 = "30000000-0000-4000-8000-000000000000";
  const a0 = "30000000-0000-4000-8000-000000000001";
  const giantMd = Array.from({ length: 150 }, (_, i) => `长轮次段落 ${i}\n\n\`\`\`js\nconst item_${i} = ${i};\n\`\`\``).join("\n\n");
  const rows = [
    { type: "user", sessionId: sid, uuid: u0, cwd: "/ws", message: { role: "user", content: "生成 150 段代码" } },
    { type: "assistant", sessionId: sid, uuid: a0, message: { role: "assistant", content: [{ type: "text", text: giantMd }] } },
  ];
  fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join("\n") + "\n", "utf8");

  const getPage = async (urlPath) => {
    const rq = makeMockReq("GET", urlPath);
    const rs = makeMockRes();
    await routeNative(rq, rs, new URL("http://127.0.0.1" + urlPath), `/api/native/session/${sid}`);
    assert.equal(rs.statusCode, 200);
    return rs.json();
  };

  try {
    const fullItems = rows.flatMap((r) => transcriptItems(r));
    const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC);
    const fullBlocks = mod.itemsToBlocks(fullItems, { pageKey: "o0", mergeProse: true, cwd: "/ws" }).blocks;
    assert.ok(fullBlocks.length > 300, `前置条件：完整块数(${fullBlocks.length}) 应超过 300`);

    const rawBuf = fs.readFileSync(file);
    const aOff = rawBuf.lastIndexOf(0x0a, rawBuf.indexOf(Buffer.from(a0, "utf8"))) + 1;
    const first = await getPage(`/api/native/session/${sid}?anchor=${encodeURIComponent(a0)}&off=${aOff}&limit=120`);
    assert.equal(first.anchored, true);
    assert.ok(first.blocks.length <= 120, `anchor 页绝不能突破 limit=120，实际 ${first.blocks.length}`);
    assert.equal(first.hasMoreNewer, true, "长轮次超预算切片后必须返回 hasMoreNewer=true");
    assert.match(first.nextCursor, /^\d+:\d+$/, `nextCursor 必须带块内索引复合游标: ${first.nextCursor}`);

    // 沿 nextCursor 持续向新翻页，并校验总块与完整排版一致（零丢失、零重复）
    const collected = [...first.blocks];
    let afterCur = first.nextCursor;
    let moreNewer = first.hasMoreNewer;
    for (let step = 0; step < 10 && moreNewer; step++) {
      const next = await getPage(`/api/native/session/${sid}?after=${encodeURIComponent(afterCur)}&limit=120`);
      assert.ok(next.blocks.length > 0 && next.blocks.length <= 120, `第 ${step + 1} 次续页块数应在 1..120，实际 ${next.blocks.length}`);
      collected.push(...next.blocks);
      afterCur = next.nextCursor;
      moreNewer = next.hasMoreNewer;
    }
    assert.equal(moreNewer, false, "续翻应完整到达轮次末尾");
    const firstIdxInFull = fullBlocks.findIndex((b) => b.blockId === collected[0].blockId);
    assert.ok(firstIdxInFull >= 0, "首块必须对齐完整排版");
    const expectedTail = fullBlocks.slice(firstIdxInFull);
    assert.equal(collected.length, expectedTail.length, "复合 nextCursor 续翻后块总数必须严格一致（无丢无重）");
    for (let i = 0; i < expectedTail.length; i++) {
      assert.equal(collected[i].blockId, expectedTail[i].blockId, `续翻第 ${i} 块 blockId 不一致`);
    }
    // 确认最终交付的代码块均已完成延迟高亮补色
    const codeBlks = collected.filter((b) => b.type === "code");
    assert.equal(codeBlks.length, 150, "应完整交付全部 150 个代码块");
    assert.ok(codeBlks.every((b) => Array.isArray(b.tokens) && b.tokens.length > 0), "每个交付代码块都应完成高亮补色");
  } finally {
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("R2-H04: 65 轮普通问答与混合长代码轮次：anchor -> ?after= 复合游标连续续翻零倒退零重复，越界游标拒返 409", async () => {
  const projDir = path.join(PATHS.projects, "r2-h04-forward-compound");
  fs.mkdirSync(projDir, { recursive: true });
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC);

  const runScenario = async (sid, rows, anchorUuid, limit = 120) => {
    const file = path.join(projDir, `${sid}.jsonl`);
    fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join("\n") + "\n", "utf8");
    const fullItems = rows.flatMap((r) => transcriptItems(r));
    const fullBlocks = mod.itemsToBlocks(fullItems, { pageKey: "o0", mergeProse: true, cwd: "/ws" }).blocks;

    const getPage = async (urlPath, expectStatus = 200) => {
      const rq = makeMockReq("GET", urlPath);
      const rs = makeMockRes();
      await routeNative(rq, rs, new URL("http://127.0.0.1" + urlPath), `/api/native/session/${sid}`);
      assert.equal(rs.statusCode, expectStatus, `${urlPath} 期望 HTTP ${expectStatus}，实际 ${rs.statusCode}`);
      return rs.json();
    };

    const rawBuf = fs.readFileSync(file);
    const off = rawBuf.lastIndexOf(0x0a, rawBuf.indexOf(Buffer.from(`"uuid":"${anchorUuid}"`, "utf8"))) + 1;
    const first = await getPage(`/api/native/session/${sid}?anchor=${encodeURIComponent(anchorUuid)}&off=${off}&limit=${limit}`);
    assert.equal(first.anchored, true);
    assert.equal(first.hasMoreNewer, true, `${sid}: 中间锚点应存在后续新页`);

    const collected = [...first.blocks];
    const seenIds = new Set(first.blocks.map((b) => b.blockId));
    let cur = first.nextCursor;
    let moreNewer = first.hasMoreNewer;
    for (let step = 0; step < 30 && moreNewer; step++) {
      const next = await getPage(`/api/native/session/${sid}?after=${encodeURIComponent(cur)}&limit=${limit}`);
      assert.notEqual(next.cursor, "0:0", `${sid}: 第 ${step + 1} 步 ?after=${cur} 绝不得回退到 0:0`);
      for (const b of next.blocks) {
        assert.equal(seenIds.has(b.blockId), false, `${sid}: 续页出现重复 blockId=${b.blockId} (after=${cur})`);
        seenIds.add(b.blockId);
      }
      collected.push(...next.blocks);
      cur = next.nextCursor;
      moreNewer = next.hasMoreNewer;
    }
    assert.equal(moreNewer, false, `${sid}: 应完整续翻至文件末尾`);

    const startIdx = fullBlocks.findIndex((b) => b.blockId === collected[0].blockId);
    assert.ok(startIdx >= 0, `${sid}: 首块应能对齐完整排版`);
    const expectedTail = fullBlocks.slice(startIdx);
    assert.equal(collected.length, expectedTail.length, `${sid}: 续翻拼接块数(${collected.length})必须等于完整后缀(${expectedTail.length})`);
    for (let i = 0; i < expectedTail.length; i++) {
      assert.equal(collected[i].blockId, expectedTail[i].blockId, `${sid}: 第 ${i} 块 blockId 乱序或错位`);
      assert.equal(collected[i].msgId, expectedTail[i].msgId, `${sid}: 第 ${i} 块 msgId 错位`);
      assert.equal(collected[i].text ?? "", expectedTail[i].text ?? "", `${sid}: 第 ${i} 块正文错位`);
    }

    // 越界复合游标绝不能静默归零返回第 0 块，必须明确拒绝 409 cursor_out_of_range
    const bad = await getPage(`/api/native/session/${sid}?after=${encodeURIComponent("0:99999")}&limit=${limit}`, 409);
    assert.equal(bad.error, "cursor_out_of_range", `${sid}: 越界复合游标必须返回 cursor_out_of_range`);
  };

  try {
    // 场景 1：65 轮普通一问一答，锚定 A20，limit=120
    const rows65 = [];
    let a20Uuid = "";
    for (let i = 0; i < 65; i++) {
      const u = `40000000-0000-4000-8000-${String(i * 2).padStart(12, "0")}`;
      const a = `40000000-0000-4000-8000-${String(i * 2 + 1).padStart(12, "0")}`;
      if (i === 20) a20Uuid = a;
      rows65.push({ type: "user", sessionId: "s65", uuid: u, cwd: "/ws", message: { role: "user", content: `Q${i}` } });
      rows65.push({ type: "assistant", sessionId: "s65", uuid: a, message: { role: "assistant", content: [{ type: "text", text: `A${i}` }] } });
    }
    await runScenario("native-r2-h04-65turns", rows65, a20Uuid, 120);

    // 场景 2：20 轮普通问答 + 一轮含 100 个代码块的长回复 + 10 轮尾随问答
    const rowsMix = [];
    let anchorMix = "";
    for (let i = 0; i < 20; i++) {
      const u = `50000000-0000-4000-8000-${String(i * 2).padStart(12, "0")}`;
      const a = `50000000-0000-4000-8000-${String(i * 2 + 1).padStart(12, "0")}`;
      if (i === 18) anchorMix = a;
      rowsMix.push({ type: "user", sessionId: "smix", uuid: u, cwd: "/ws", message: { role: "user", content: `MQ${i}` } });
      rowsMix.push({ type: "assistant", sessionId: "smix", uuid: a, message: { role: "assistant", content: [{ type: "text", text: `MA${i}` }] } });
    }
    const bigCodeMd = Array.from({ length: 100 }, (_, i) => `代码段 ${i}\n\n\`\`\`js\nconst c_${i} = ${i};\n\`\`\``).join("\n\n");
    rowsMix.push(
      { type: "user", sessionId: "smix", uuid: "50000000-0000-4000-8000-000000001000", cwd: "/ws", message: { role: "user", content: "BIG_CODE_Q" } },
      { type: "assistant", sessionId: "smix", uuid: "50000000-0000-4000-8000-000000001001", message: { role: "assistant", content: [{ type: "text", text: bigCodeMd }] } },
    );
    for (let i = 0; i < 10; i++) {
      rowsMix.push(
        { type: "user", sessionId: "smix", uuid: `50000000-0000-4000-8000-${String(2000 + i * 2).padStart(12, "0")}`, cwd: "/ws", message: { role: "user", content: `TAIL_Q${i}` } },
        { type: "assistant", sessionId: "smix", uuid: `50000000-0000-4000-8000-${String(2001 + i * 2).padStart(12, "0")}`, message: { role: "assistant", content: [{ type: "text", text: `TAIL_A${i}` }] } },
      );
    }
    await runScenario("native-r2-h04-mixed-code", rowsMix, anchorMix, 120);
  } finally {
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("R3-H03 & R3-L03: 复合游标 ?after=byte:idx 必须读满整页预算（不退化成 8 块微页），且不可见孤立起点+tool_result 渲染独立成条", async () => {
  const projDir = path.join(PATHS.projects, "r3-h03-compound-budget-and-orphan-tr");
  fs.mkdirSync(projDir, { recursive: true });
  try {
    // 1) 构造第 1 轮含 63 个代码块（约 128 块）+ 后续 20 轮普通问答：
    //    锚定第 1 轮首页返回 120 块并给出 nextCursor=0:120，随后 ?after=0:120&limit=120 必须尽量读满 120 块，绝不能退化成仅 8 块的微页
    const sid = "native-r3-h03-micropage";
    const file = path.join(projDir, `${sid}.jsonl`);
    const u0 = "60000000-0000-4000-8000-000000000001";
    const a0 = "60000000-0000-4000-8000-000000000002";
    const bigTurn = Array.from({ length: 63 }, (_, i) => `段落 ${i}\n\n\`\`\`js\nconst v_${i} = ${i};\n\`\`\``).join("\n\n");
    const rows = [
      { type: "user", sessionId: sid, uuid: u0, cwd: "/ws", message: { role: "user", content: "BIG_Q" } },
      { type: "assistant", sessionId: sid, uuid: a0, message: { role: "assistant", content: [{ type: "text", text: bigTurn }] } },
    ];
    for (let i = 0; i < 20; i++) {
      rows.push(
        { type: "user", sessionId: sid, uuid: `60000000-0000-4000-8000-${String(100 + i * 2).padStart(12, "0")}`, cwd: "/ws", message: { role: "user", content: `FOLLOW_Q_${i}` } },
        { type: "assistant", sessionId: sid, uuid: `60000000-0000-4000-8000-${String(101 + i * 2).padStart(12, "0")}`, message: { role: "assistant", content: [{ type: "text", text: `FOLLOW_A_${i}` }] } },
      );
    }
    fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join("\n") + "\n", "utf8");

    const getPage = async (urlPath) => {
      const rq = makeMockReq("GET", urlPath);
      const rs = makeMockRes();
      await routeNative(rq, rs, new URL("http://127.0.0.1" + urlPath), `/api/native/session/${sid}`);
      assert.equal(rs.statusCode, 200, `${urlPath} 期望 200 实际 ${rs.statusCode}`);
      return rs.json();
    };

    const p0 = await getPage(`/api/native/session/${sid}?anchor=${encodeURIComponent(u0)}&off=0&limit=120`);
    assert.equal(p0.blocks.length, 120);
    assert.equal(p0.hasMoreNewer, true);
    assert.equal(p0.nextCursor, "0:120");

    const p1 = await getPage(`/api/native/session/${sid}?after=${encodeURIComponent(p0.nextCursor)}&limit=120`);
    assert.ok(p1.blocks.length >= 100, `R3-H03: ?after=0:120&limit=120 应填满后续轮次预算（>=100 块），实际仅 ${p1.blocks.length} 块`);
    assert.ok(p1.blocks.some((b) => String(b.text || "").includes("FOLLOW_A_10")), "续页应连续携带后续多轮问答");

    // 2) R3-L03 盲区补测：真实 deleteMessage 产生不可见孤立起点 + tool_result + 助手正文渲染链路（buildNativeSessionPage 与 routeNative）
    const sid2 = "native-r3-l03-inv-tr-orphan";
    const file2 = path.join(projDir, `${sid2}.jsonl`);
    const q2DelUuid = "70000000-0000-4000-8000-000000000009";
    const rows2 = [
      { type: "user", sessionId: sid2, uuid: "70000000-0000-4000-8000-000000000001", cwd: "/ws", message: { role: "user", content: "Q1" } },
      { type: "assistant", sessionId: sid2, uuid: "70000000-0000-4000-8000-000000000002", message: { role: "assistant", content: [{ type: "text", text: "FIRST_REPLY" }] } },
      { type: "user", sessionId: sid2, uuid: q2DelUuid, cwd: "/ws", message: { role: "user", content: "Q2_TO_DELETE" } },
      { type: "progress", sessionId: sid2, uuid: "70000000-0000-4000-8000-000000000003", data: { k: "orphan-inv" } },
      { type: "user", sessionId: sid2, uuid: "70000000-0000-4000-8000-000000000004", cwd: "/ws", message: { role: "user", content: [{ type: "tool_result", tool_use_id: "tu_l03", content: "ok" }] } },
      { type: "assistant", sessionId: sid2, uuid: "70000000-0000-4000-8000-000000000005", message: { role: "assistant", content: [{ type: "text", text: "SECOND_ORPHAN_REPLY" }] } },
    ];
    fs.writeFileSync(file2, rows2.map((r) => JSON.stringify(r)).join("\n") + "\n", "utf8");
    const del2 = deleteMessage(sid2, "Q2_TO_DELETE", 0, "user", q2DelUuid);
    assert.equal(del2.ok, true, JSON.stringify(del2));
    const page2 = await buildNativeSessionPage(file2, {
      id: sid2, title: "orphan-tr", cwd: "/ws", blockBudget: 120, mergeProse: true,
    });
    const r1 = page2.blocks.find((b) => String(b.text || "").includes("FIRST_REPLY"));
    const r2 = page2.blocks.find((b) => String(b.text || "").includes("SECOND_ORPHAN_REPLY"));
    assert.ok(r1 && r2 && r1.msgId !== r2.msgId, "R3-L03: buildNativeSessionPage 遇到不可见孤立起点+tool_result 必须切分两条助手消息");
  } finally {
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});
