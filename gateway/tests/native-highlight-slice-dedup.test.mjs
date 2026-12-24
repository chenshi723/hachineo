import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { EventEmitter } from "node:events";
import { Readable } from "node:stream";
import { fileURLToPath } from "node:url";

import { CFG, PATHS } from "../gw/config.mjs";
import { _setSealed, sealed } from "../gw/edition.mjs";
import { RUNS } from "../gw/runs.mjs";
import { bindBusQueuePort } from "../gw/bus.mjs";
bindBusQueuePort({ flushPending: () => {}, replayableRuns: () => [...RUNS.values()], snapshot: () => ({ runs: [], queue: [] }) });
import { checkSessionAsync, sealSession, sessionAnchorAsync } from "../gw/integrity.mjs";
import { readSessionForward, readSessionPage } from "../gw/transcript.mjs";
import {
  _getHlCacheKeysForTest,
  _resetNativeForTest,
  _setHighlightCodeForTest,
  buildNativeSessionPage,
  canHotReloadWorkspace,
  getSchemaEpoch,
  highlightCode,
  loadUiBlocksSandbox,
  maybeHotReload,
  routeNative,
} from "../gw/native.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const UI_BLOCKS_SRC = fs.readFileSync(path.join(HERE, "..", "gw", "ui-blocks.js"), "utf8");
const plain = (v) => JSON.parse(JSON.stringify(v));

function makeMockRes() {
  const ee = new EventEmitter();
  let status = 200;
  let headers = {};
  const chunks = [];
  return Object.assign(ee, {
    destroyed: false,
    writableEnded: false,
    writableLength: 0,
    socket: { setNoDelay() {} },
    writeHead(code, h = {}) { status = code; headers = h; },
    setHeader(k, v) { headers[k.toLowerCase()] = v; },
    write(chunk) { chunks.push(Buffer.isBuffer(chunk) ? chunk.toString("utf8") : String(chunk)); return true; },
    end(chunk) {
      if (chunk) this.write(chunk);
      this.writableEnded = true;
      ee.emit("close");
    },
    destroy() { this.destroyed = true; ee.emit("close"); },
    get statusCode() { return status; },
    json() { return JSON.parse(chunks.join("")); },
  });
}

function makeMockReq(method, urlPath) {
  const req = Readable.from([]);
  req.method = method;
  req.url = urlPath;
  req.headers = {};
  return req;
}

function withFileOpenCounter(targetFile, fn) {
  const origOpen = fs.promises.open;
  let count = 0;
  fs.promises.open = function wrappedOpen(p, ...rest) {
    if (String(p) === targetFile) count++;
    return origOpen.call(fs.promises, p, ...rest);
  };
  return Promise.resolve()
    .then(() => fn(() => count, () => { count = 0; }))
    .finally(() => { fs.promises.open = origOpen; });
}

// ── 1. Highlight-After-Slice：仅高亮切片后保留的代码块，输出 100% 等价且零 HL_CACHE 污染 ──
test("native.mjs 先切片再高亮：最新页与复合游标翻页仅对返回切片内的代码块调 highlightCode 且与全量高亮深度等价", async () => {
  const projDir = path.join(PATHS.projects, "test-native-hl-slice");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "native-hl-slice-1";
  const file = path.join(projDir, `${sid}.jsonl`);

  // 构造一条 ~180KB 单条回复，含 36 个各不相同的代码块（外加 1 个 620 行超预算定稿块）
  const sections = [];
  for (let i = 0; i < 36; i++) {
    const lang = i % 3 === 0 ? "javascript" : i % 3 === 1 ? "python" : "java";
    const snippet = lang === "javascript"
      ? `export function fn_${i}(x) { return x + ${i}; }`
      : lang === "python"
        ? `def py_fn_${i}(x):\n    return x * ${i + 1}`
        : `public class Cls${i} { int v = ${i}; }`;
    sections.push(`段落 ${i}：${"长文本填充内容".repeat(400)}\n\n\`\`\`${lang}\n${snippet}\n\`\`\``);
  }
  const over600 = Array.from({ length: 620 }, (_, i) => `const line_${i} = ${i};`).join("\n");
  sections.push(`超预算块：\n\n\`\`\`js\n${over600}\n\`\`\``);

  const lines = [
    JSON.stringify({ type: "user", uuid: "u-hl-1", cwd: CFG.workspace, message: { role: "user", content: "生成大量代码块" } }),
    JSON.stringify({
      type: "assistant",
      uuid: "a-hl-1",
      durationMs: 4321,
      message: {
        role: "assistant",
        id: "msg_hl_1",
        content: [{ type: "text", text: sections.join("\n\n") }],
        usage: { context_tokens: 24680, output_tokens: 9876 },
      },
    }),
  ];
  fs.writeFileSync(file, lines.join("\n") + "\n");

  try {
    // 1) 最新页切片（budget=30，远小于总块数 ~76）
    _resetNativeForTest();
    const hlCallsLatest = [];
    _setHighlightCodeForTest((lang, code, streaming) => {
      hlCallsLatest.push({ lang, code, streaming });
      return highlightCode(lang, code, streaming);
    });

    const page1 = await buildNativeSessionPage(file, { id: sid, title: "切片高亮", cwd: CFG.workspace, blockBudget: 30, mergeProse: true });
    assert.equal(page1.blocks.length, 30);
    assert.equal(page1.hasMore, true);
    assert.match(page1.cursor, /^\d+:[1-9]\d*$/, "应返回非零 blockIndex 复合游标");

    const codeBlocksInPage1 = page1.blocks.filter((b) => b.type === "code");
    assert.ok(codeBlocksInPage1.length >= 5 && codeBlocksInPage1.length < 20, `期望切片内有少量代码块，实际 ${codeBlocksInPage1.length}`);
    assert.equal(hlCallsLatest.length, codeBlocksInPage1.length, "highlightCode 调用次数必须严格等于返回切片内的代码块数，绝不对被裁掉的块白算");
    assert.ok(hlCallsLatest.every((c) => c.streaming === false), "历史定稿代码块均应以 streaming=false 高亮");

    // 验证被裁掉的早期代码块（如 fn_0 / py_fn_1）未进入 HL_CACHE
    const cacheKeys1 = _getHlCacheKeysForTest();
    const sliceCodeSet1 = new Set(codeBlocksInPage1.map((b) => b.code));
    for (const k of cacheKeys1) {
      const cachedCode = k.slice(k.indexOf("\0") + 1);
      assert.equal(sliceCodeSet1.has(cachedCode), true, "HL_CACHE 只能包含返回切片内的代码块，不得被丢弃块污染");
    }
    assert.equal(cacheKeys1.some((k) => k.includes("fn_0")), false, "被裁掉的首个代码块绝不能污染 HL_CACHE");

    // 验证 >600 行定稿块遵守 600 行预算（tokens 为空），正常块 tokens 非空
    const bigCodeBlock = codeBlocksInPage1.find((b) => b.lineCount === 620);
    assert.ok(bigCodeBlock, "返回切片末尾应包含 620 行代码块");
    assert.deepEqual(bigCodeBlock.tokens, [], "超过 600 行的定稿代码块必须遵守预算返回空 tokens");
    const smallCodeBlocks = codeBlocksInPage1.filter((b) => b.lineCount < 600);
    assert.ok(smallCodeBlocks.every((b) => Array.isArray(b.tokens) && b.tokens.length > 0), "切片内正常代码块必须全部产出高亮 tokens");

    // 与“全量高亮后再切片”基线逐字段深度比对，证明 100% 契约等价
    const fullMod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
    const rawPage = await readSessionPage(file, { before: null, limit: 12 });
    const fullConv = fullMod.itemsToBlocks(rawPage.items, { pageKey: "o" + rawPage.cursor, mergeProse: true, cwd: CFG.workspace, live: false });
    const expectedSlice1 = fullConv.blocks.slice(fullConv.blocks.length - 30);
    assert.deepEqual(plain(page1.blocks), plain(expectedSlice1), "先切片再高亮的输出必须与全量高亮后再切片 100% 深度一致");

    // 2) 复合游标翻页（cur.blockIndex > 0 分支）同样仅高亮切片内代码块且 100% 等价
    _resetNativeForTest();
    const hlCallsPage2 = [];
    _setHighlightCodeForTest((lang, code, streaming) => {
      hlCallsPage2.push({ lang, code, streaming });
      return highlightCode(lang, code, streaming);
    });

    const page2 = await buildNativeSessionPage(file, { id: sid, title: "切片高亮", cwd: CFG.workspace, before: page1.cursor, blockBudget: 30, mergeProse: true });
    assert.equal(page2.blocks.length, 30);
    const codeBlocksInPage2 = page2.blocks.filter((b) => b.type === "code");
    assert.ok(codeBlocksInPage2.length >= 5);
    assert.equal(hlCallsPage2.length, codeBlocksInPage2.length, "复合游标翻页同样只能对返回切片内的代码块调 highlightCode");

    const curIdx = Number(page1.cursor.split(":")[1]);
    const fwdRaw = await readSessionForward(file, { after: 0, limit: 12 });
    const fullFwdConv = fullMod.itemsToBlocks(fwdRaw.items, { pageKey: "o0", mergeProse: true, cwd: CFG.workspace, live: false });
    const expectedSlice2 = fullFwdConv.blocks.slice(Math.max(0, curIdx - 30), curIdx);
    assert.deepEqual(plain(page2.blocks), plain(expectedSlice2), "复合游标翻页输出必须与全量高亮基线 100% 深度一致");

    // 3) 活轮次流式追加块仍严格遵守 40 行/2KB 流式预算，不被历史高亮逻辑误改
    _resetNativeForTest();
    const stream50Lines = Array.from({ length: 50 }, (_, i) => `const live_${i} = ${i};`).join("\n");
    const liveRun = {
      id: "run-hl-live-1",
      sessionId: sid,
      cwd: CFG.workspace,
      log: [
        { type: "run_start", runId: "run-hl-live-1", sessionId: sid, text: "继续写代码" },
        { type: "delta", runId: "run-hl-live-1", sessionId: sid, text: "短块：\n\n```js\nconst ok = 1;\n```\n\n未闭合长块：\n\n```js\n" + stream50Lines },
      ],
    };
    const pageWithLive = await buildNativeSessionPage(file, {
      id: sid, title: "切片+流式", cwd: CFG.workspace, blockBudget: 30, mergeProse: true, liveRun,
    });
    const liveCodeBlocks = pageWithLive.blocks.filter((b) => b.type === "code" && String(b.msgId || "").startsWith("live:"));
    assert.equal(liveCodeBlocks.length, 2);
    assert.ok(liveCodeBlocks[0].tokens.length > 0, "活轮次已闭合短代码块应正常高亮");
    assert.equal(liveCodeBlocks[1].closed, false);
    assert.deepEqual(liveCodeBlocks[1].tokens, [], "活轮次未闭合 >40 行代码块必须遵守流式 40 行预算，绝不被误当定稿高亮");
  } finally {
    _resetNativeForTest();
    fs.rmSync(file, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

// ── 2. 去重 latestTurnStats / latestContextTokens 尾部文件读取（覆盖全部 5 种会话读取路径） ──
test("/api/native/session/:id 消除重复尾部读取，并在最新页/回退页/历史翻页/锚点/纯活轮次下保持全部统计字段一致", async () => {
  const projDir = path.join(PATHS.projects, "test-native-tail-dedup");
  fs.mkdirSync(projDir, { recursive: true });
  const sidNormal = "native-tail-dedup-normal";
  const fileNormal = path.join(projDir, `${sidNormal}.jsonl`);
  const sidFallback = "native-tail-dedup-fallback";
  const fileFallback = path.join(projDir, `${sidFallback}.jsonl`);

  // 正常会话：尾部含 usage + durationMs + output_tokens
  const normalLines = [
    JSON.stringify({ type: "user", uuid: "u-n1", cwd: CFG.workspace, message: { role: "user", content: "第一问" } }),
    JSON.stringify({
      type: "assistant", uuid: "a-n1", durationMs: 1200,
      message: { role: "assistant", id: "m_n1", content: [{ type: "text", text: "第一答" }], usage: { context_tokens: 1111, output_tokens: 222 } },
    }),
    JSON.stringify({ type: "user", uuid: "u-n2", cwd: CFG.workspace, message: { role: "user", content: "第二问" } }),
    JSON.stringify({
      type: "assistant", uuid: "a-n2", durationMs: 5678,
      message: { role: "assistant", id: "m_n2", content: [{ type: "text", text: "第二答" }], usage: { context_tokens: 45678, output_tokens: 3456 } },
    }),
  ];
  fs.writeFileSync(fileNormal, normalLines.join("\n") + "\n");

  // 尾部多轮无 usage 会话：需要回退扫出早期 context_tokens，但末轮 turnStats 已在第一页命中
  const fbLines = [
    JSON.stringify({ type: "user", uuid: "u-f0", cwd: CFG.workspace, message: { role: "user", content: "带用量首问" } }),
    JSON.stringify({
      type: "assistant", uuid: "a-f0", durationMs: 900,
      message: { role: "assistant", id: "m_f0", content: [{ type: "text", text: "带用量首答" }], usage: { context_tokens: 27182, output_tokens: 111 } },
    }),
  ];
  for (let i = 0; i < 25; i++) {
    fbLines.push(JSON.stringify({ type: "user", uuid: `u-ft-${i}`, cwd: CFG.workspace, message: { role: "user", content: `尾部问 ${i}` } }));
    fbLines.push(JSON.stringify({
      type: "assistant", uuid: `a-ft-${i}`, durationMs: i === 24 ? 8888 : 100,
      message: { role: "assistant", content: [{ type: "text", text: `尾部答 ${i}` }], ...(i === 24 ? { usage: { output_tokens: 777 } } : {}) },
    }));
  }
  fs.writeFileSync(fileFallback, fbLines.join("\n") + "\n");

  const liveOnlySid = "native-live-only-dedup";
  const liveOnlyRun = {
    id: "run-live-only-1",
    sessionId: liveOnlySid,
    cwd: CFG.workspace,
    text: "全新活会话问题",
    startedAt: Date.now(),
    ended: false,
    log: [
      { type: "run_start", runId: "run-live-only-1", sessionId: liveOnlySid, text: "全新活会话问题" },
      { type: "delta", runId: "run-live-only-1", sessionId: liveOnlySid, text: "实时输出中" },
      { type: "usage", runId: "run-live-only-1", sessionId: liveOnlySid, contextTokens: 12345, outputTokens: 654 },
    ],
  };

  try {
    // 场景 1：正常最新页 -> 仅 open 1 次（readSessionPage 一次拿到正文 + contextTokens + turnStats，零二次尾部读）
    await withFileOpenCounter(fileNormal, async (getCount, reset) => {
      reset();
      const rq = makeMockReq("GET", `/api/native/session/${sidNormal}`);
      const rs = makeMockRes();
      await routeNative(rq, rs, new URL(`http://127.0.0.1/api/native/session/${sidNormal}`), `/api/native/session/${sidNormal}`);
      assert.equal(rs.statusCode, 200);
      const body = rs.json();
      assert.equal(getCount(), 1, "正常最新页只需 1 次 async open（readSessionPage 复用尾部元数据，不再重复调 latestTurnStats/latestContextTokens）");
      assert.equal(body.contextTokens, 45678);
      assert.equal(body.lastRunDurationMs, 5678);
      assert.equal(body.lastRunOutputTokens, 3456);

      // 场景 2：锚点 ?anchor=start -> 仅 open 2 次（1 次 readSessionForward + 1 次合并 latestTailMeta，而非 3 次）
      reset();
      const rqAnc = makeMockReq("GET", `/api/native/session/${sidNormal}?anchor=start`);
      const rsAnc = makeMockRes();
      await routeNative(rqAnc, rsAnc, new URL(`http://127.0.0.1/api/native/session/${sidNormal}?anchor=start`), `/api/native/session/${sidNormal}`);
      assert.equal(rsAnc.statusCode, 200);
      const bodyAnc = rsAnc.json();
      assert.equal(getCount(), 2, "anchor 路径必须合并尾部读取为 1 次 latestTailMeta（总 open=2，而非 3）");
      assert.equal(bodyAnc.anchored, true);
      assert.equal(bodyAnc.contextTokens, 45678);
      assert.equal(bodyAnc.lastRunDurationMs, 5678);
      assert.equal(bodyAnc.lastRunOutputTokens, 3456);

      // 场景 3：正向 ?after=0 -> 同样仅 open 2 次
      reset();
      const rqAft = makeMockReq("GET", `/api/native/session/${sidNormal}?after=0`);
      const rsAft = makeMockRes();
      await routeNative(rqAft, rsAft, new URL(`http://127.0.0.1/api/native/session/${sidNormal}?after=0`), `/api/native/session/${sidNormal}`);
      assert.equal(rsAft.statusCode, 200);
      const bodyAft = rsAft.json();
      assert.equal(getCount(), 2, "after 路径同样总 open=2");
      assert.equal(bodyAft.anchored, false);
      assert.equal(bodyAft.contextTokens, 45678);
      assert.equal(bodyAft.lastRunDurationMs, 5678);
      assert.equal(bodyAft.lastRunOutputTokens, 3456);
    });

    // 场景 4：尾部无 usage 需回退扫描 + 历史翻页 ?before=
    await withFileOpenCounter(fileFallback, async (getCount, reset) => {
      reset();
      const rq = makeMockReq("GET", `/api/native/session/${sidFallback}?limit=20`);
      const rs = makeMockRes();
      await routeNative(rq, rs, new URL(`http://127.0.0.1/api/native/session/${sidFallback}?limit=20`), `/api/native/session/${sidFallback}`);
      assert.equal(rs.statusCode, 200);
      const body = rs.json();
      assert.equal(getCount(), 2, "尾部缺 usage 回退时仅 1 次 readSessionPage + 1 次按需 latestTailMeta（总 open=2，而非 3）");
      assert.equal(body.contextTokens, 27182);
      assert.equal(body.lastRunDurationMs, 8888);
      assert.equal(body.lastRunOutputTokens, 777);

      // 历史翻页 ?before= -> 仅 open 1 次且不带尾部统计字段
      reset();
      const rqOld = makeMockReq("GET", `/api/native/session/${sidFallback}?before=${encodeURIComponent(body.cursor)}&limit=20`);
      const rsOld = makeMockRes();
      await routeNative(rqOld, rsOld, new URL(`http://127.0.0.1/api/native/session/${sidFallback}?before=${encodeURIComponent(body.cursor)}&limit=20`), `/api/native/session/${sidFallback}`);
      assert.equal(rsOld.statusCode, 200);
      const bodyOld = rsOld.json();
      assert.equal(getCount(), 1, "历史翻页不应触发任何尾部元数据读取");
      assert.equal(Object.hasOwn(bodyOld, "contextTokens"), false);
      assert.equal(Object.hasOwn(bodyOld, "lastRunDurationMs"), false);
      assert.equal(Object.hasOwn(bodyOld, "lastRunOutputTokens"), false);
    });

    // 场景 5：纯活轮次（!found && live）
    RUNS.set(liveOnlyRun.id, liveOnlyRun);
    const rqLive = makeMockReq("GET", `/api/native/session/${liveOnlySid}`);
    const rsLive = makeMockRes();
    await routeNative(rqLive, rsLive, new URL(`http://127.0.0.1/api/native/session/${liveOnlySid}`), `/api/native/session/${liveOnlySid}`);
    assert.equal(rsLive.statusCode, 200);
    const bodyLive = rsLive.json();
    assert.equal(bodyLive.contextTokens, 12345);
    assert.equal(bodyLive.lastRunDurationMs, 0);
    assert.equal(bodyLive.lastRunOutputTokens, 654);
    assert.equal(bodyLive.liveRunId, liveOnlyRun.id);
  } finally {
    RUNS.delete(liveOnlyRun.id);
    fs.rmSync(fileNormal, { force: true });
    fs.rmSync(fileFallback, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

// ── 3. integrity.mjs checkSessionAsync({ withAnchor: true }) 单次哈希合并 ──
test("integrity.mjs checkSessionAsync({ withAnchor: true }) 单次全文件读取同时完成封签核验与拍底", async () => {
  const projDir = path.join(PATHS.projects, "test-integrity-single-pass");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "integ-single-pass-1";
  const file = path.join(projDir, `${sid}.jsonl`);
  fs.writeFileSync(file, JSON.stringify({ type: "user", message: { role: "user", content: "hello" } }) + "\n");

  try {
    sealSession(sid, file);
    const expectedAnchor = await sessionAnchorAsync(file);

    await withFileOpenCounter(file, async (getCount, reset) => {
      // 1) 干净会话：仅 open 1 次
      reset();
      const clean = await checkSessionAsync(sid, file, { withAnchor: true });
      assert.equal(getCount(), 1, "干净会话核验 + 拍底只需 1 次文件读取");
      assert.equal(clean.flag, null);
      assert.deepEqual(clean.anchor, expectedAnchor);

      // 2) 外部篡改后：仅 open 1 次即同时检出 edited 与返回新锚点
      fs.appendFileSync(file, JSON.stringify({ type: "assistant", message: { role: "assistant", content: [{ type: "text", text: "tampered" }] } }) + "\n");
      const tamperedAnchor = await sessionAnchorAsync(file);
      reset();
      const edited = await checkSessionAsync(sid, file, { withAnchor: true });
      assert.equal(getCount(), 1, "被改会话核验 + 拍底只需 1 次文件读取");
      assert.equal(edited.flag, "edited");
      assert.deepEqual(edited.anchor, tamperedAnchor);

      // 3) 已有 flag 的会话：仍仅 open 1 次拿锚点，且保留 flag
      reset();
      const flagged = await checkSessionAsync(sid, file, { withAnchor: true });
      assert.equal(getCount(), 1, "已有 flag 的会话拍底只需 1 次文件读取");
      assert.equal(flagged.flag, "edited");
      assert.deepEqual(flagged.anchor, tamperedAnchor);

      // 4) 无记录旧会话：仅 open 1 次拿锚点，flag 为 null
      reset();
      const unsealed = await checkSessionAsync("unsealed-sid-xyz", file, { withAnchor: true });
      assert.equal(getCount(), 1);
      assert.equal(unsealed.flag, null);
      assert.deepEqual(unsealed.anchor, tamperedAnchor);

      // 5) 兼容旧调用签名（不传 withAnchor 仍返回 string|null）
      assert.equal(await checkSessionAsync(sid, file), "edited");
      assert.equal(await checkSessionAsync(sid, null, { withAnchor: true }).then((r) => r.flag), "edited");
    });
  } finally {
    fs.rmSync(file, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

// ── 5. R-79 回归：迁出高亮叶模块后并发请求不串色 & 热重载失败保留旧版且不触碰封包拒绝策略 ──
test("R-79：并发混合会话请求不串色且不污染缓存，热重载失败保留旧版脚本与高亮能力并维持封包拒绝语义", async () => {
  const projDir = path.join(PATHS.projects, "test-native-r79-hl");
  fs.mkdirSync(projDir, { recursive: true });
  const sidJs = "r79-conc-js";
  const sidPy = "r79-conc-py";
  const fileJs = path.join(projDir, `${sidJs}.jsonl`);
  const filePy = path.join(projDir, `${sidPy}.jsonl`);
  const wsHotFile = path.join(CFG.workspace, "ui-blocks.js");
  const prevSealed = sealed();

  const makeSessionFile = (filePath, prefix, lang, makeSnippet) => {
    const sections = [];
    for (let i = 0; i < 24; i++) {
      sections.push(`第 ${i} 段：${"内容填充".repeat(200)}\n\n\`\`\`${lang}\n${makeSnippet(i)}\n\`\`\``);
    }
    const lines = [
      JSON.stringify({ type: "user", uuid: `u-${prefix}`, cwd: CFG.workspace, message: { role: "user", content: `prompt ${prefix}` } }),
      JSON.stringify({
        type: "assistant",
        uuid: `a-${prefix}`,
        message: { role: "assistant", id: `m-${prefix}`, content: [{ type: "text", text: sections.join("\n\n") }] },
      }),
    ];
    fs.writeFileSync(filePath, lines.join("\n") + "\n");
  };

  makeSessionFile(fileJs, "js", "javascript", (i) => `export const JS_MARK_${i} = ${i} + "js";`);
  makeSessionFile(filePy, "py", "python", (i) => `def py_mark_${i}(v):\n    return v * ${i + 2}`);

  const liveRun = {
    id: "run-r79-live",
    sessionId: sidPy,
    cwd: CFG.workspace,
    text: "live",
    startedAt: Date.now() + 60_000,
    ended: false,
    log: [
      { type: "run_start", runId: "run-r79-live", sessionId: sidPy, text: "live" },
      {
        type: "delta",
        runId: "run-r79-live",
        sessionId: sidPy,
        text: "```java\nclass LiveOk { int x = 1; }\n```\n\n```java\n" + Array.from({ length: 45 }, (_, i) => `int l${i} = ${i};`).join("\n"),
      },
    ],
  };

  try {
    // 1) 并发混合请求（最新页切片 / 复合游标 / ?after=0 / 活轮次流式）：各请求严格只得自身代码块高亮，互不串色、不泄漏延迟深度
    _resetNativeForTest();
    RUNS.set(liveRun.id, liveRun);
    const seedJs = await buildNativeSessionPage(fileJs, { id: sidJs, cwd: CFG.workspace, blockBudget: 20, mergeProse: true });
    _resetNativeForTest();
    const seenCalls = [];
    _setHighlightCodeForTest((lang, code, streaming) => {
      seenCalls.push({ lang, code, streaming });
      return highlightCode(lang, code, streaming);
    });

    const callPage = async (urlPath) => {
      const rq = makeMockReq("GET", urlPath);
      const rs = makeMockRes();
      const u = new URL(`http://127.0.0.1${urlPath}`);
      await routeNative(rq, rs, u, u.pathname);
      assert.equal(rs.statusCode, 200);
      return rs.json();
    };

    const responses = await Promise.all([
      callPage(`/api/native/session/${sidJs}?limit=20`),
      callPage(`/api/native/session/${sidJs}?before=${encodeURIComponent(seedJs.cursor)}&limit=20`),
      callPage(`/api/native/session/${sidPy}?limit=20`),
      callPage(`/api/native/session/${sidPy}?after=0&limit=20`),
      callPage(`/api/native/session/${sidJs}?limit=20`),
      callPage(`/api/native/session/${sidPy}?limit=20`),
    ]);

    for (const [idx, body] of responses.entries()) {
      const expectLang = (idx === 0 || idx === 1 || idx === 4) ? "javascript" : "python";
      for (const b of body.blocks) {
        if (!b || b.type !== "code") continue;
        if (String(b.msgId || "").startsWith("live:")) {
          if (b.closed) assert.ok(b.tokens.length > 0, "并发下活轮次已闭合短代码块仍应正常高亮");
          else assert.deepEqual(b.tokens, [], "并发下活轮次未闭合 >40 行代码块仍遵守流式预算");
          continue;
        }
        assert.equal(b.lang, expectLang, `请求 #${idx} 代码块语言不得跨请求串扰`);
        assert.deepEqual(plain(b.tokens), plain(highlightCode(b.lang, b.code, false)), `请求 #${idx} 高亮 tokens 必须与自身代码精确一致`);
      }
    }
    // sidJs 只走了切片查询，被裁掉的首个代码块 JS_MARK_0 绝不能被高亮或污染 HL_CACHE
    assert.equal(seenCalls.some((c) => c.code.includes("JS_MARK_0")), false, "并发下 sidJs 被裁掉的 JS_MARK_0 绝不能进入高亮");
    assert.equal(_getHlCacheKeysForTest().some((k) => k.includes("JS_MARK_0")), false, "并发下 JS_MARK_0 绝不能污染 HL_CACHE");

    // 2) 热重载失败保留旧版回归 + 封包拒绝策略不变
    RUNS.delete(liveRun.id);
    _resetNativeForTest();
    _setSealed(true);
    fs.writeFileSync(wsHotFile, UI_BLOCKS_SRC + "\n// r79-valid-v2\n");
    assert.equal(canHotReloadWorkspace({ withDevBridge: false }), false, "封包版未开 withDevBridge 必须继续拒绝热重载");
    const denied = maybeHotReload({ withDevBridge: false, force: true });
    assert.equal(denied.allowed, false);
    assert.equal(denied.reloaded, false);
    assert.equal(getSchemaEpoch(), 1);

    // 合法热重载切到 epoch=2（注入唯一标记以便验证失败后仍留旧版 v2）
    const taggedV2 = UI_BLOCKS_SRC.replace('label: msgRoleLabel(role)', 'label: msgRoleLabel(role) + " [v2]"');
    assert.notEqual(taggedV2, UI_BLOCKS_SRC, "应成功构造带 v2 标记的合法沙箱脚本");
    fs.writeFileSync(wsHotFile, taggedV2);
    const okReload = maybeHotReload({ withDevBridge: true, force: true });
    assert.equal(okReload.reloaded, true);
    assert.equal(okReload.schemaEpoch, 2);

    // 依次写入三类损坏脚本（语法错、缺导出、死循环熔断），均须失败且保留旧版 v2 与高亮能力
    const brokenCases = [
      { label: "syntax", src: "function broken( {" },
      { label: "missing-exports", src: "exports.parseMarkdownBlocks = function() { return []; };" },
      { label: "timeout", src: "while (true) {}" },
    ];
    for (let ci = 0; ci < brokenCases.length; ci++) {
      const bc = brokenCases[ci];
      const mt = new Date(Date.now() + (ci + 2) * 5000);
      fs.writeFileSync(wsHotFile, bc.src);
      fs.utimesSync(wsHotFile, mt, mt);
      const failRes = maybeHotReload({ withDevBridge: true, force: true });
      assert.equal(failRes.reloaded, false, `损坏脚本 (${bc.label}) 热重载必须失败`);
      assert.ok(failRes.error, `损坏脚本 (${bc.label}) 必须返回错误信息`);
      assert.equal(getSchemaEpoch(), 2, `损坏脚本 (${bc.label}) 失败后 schemaEpoch 必须停留在旧版 2`);

      const pageAfterFail = await buildNativeSessionPage(fileJs, { id: sidJs, cwd: CFG.workspace, blockBudget: 20, mergeProse: true });
      assert.equal(pageAfterFail.schemaEpoch, 2, "失败后渲染必须继续使用旧版 schemaEpoch=2");
      const codeBlk = pageAfterFail.blocks.find((b) => b.type === "code");
      assert.ok(codeBlk && codeBlk.tokens.length > 0, `损坏脚本 (${bc.label}) 失败后旧版仍须正常高亮代码块`);
      const anyV2Header = pageAfterFail.blocks.find((b) => b.type === "msg_header");
      if (anyV2Header) assert.match(anyV2Header.label, /\[v2\]$/, "失败后必须继续运行旧版 v2 脚本");
    }
    // 验证顶部含 msg_header 的 ?after=0 路径确实跑的是旧版 v2
    const rqHead = makeMockReq("GET", `/api/native/session/${sidJs}?after=0&limit=20`);
    const rsHead = makeMockRes();
    await routeNative(rqHead, rsHead, new URL(`http://127.0.0.1/api/native/session/${sidJs}?after=0&limit=20`), `/api/native/session/${sidJs}`);
    assert.equal(rsHead.statusCode, 200);
    const headBody = rsHead.json();
    assert.equal(headBody.schemaEpoch, 2);
    assert.ok(headBody.blocks.some((b) => b.type === "msg_header" && /\[v2\]$/.test(b.label)), "热重载失败后必须完整保留旧版 v2 沙箱实例");
    assert.ok(headBody.blocks.some((b) => b.type === "code" && b.tokens.length > 0), "热重载失败后 ?after=0 路径仍须保留完整高亮");
  } finally {
    RUNS.delete(liveRun.id);
    fs.rmSync(wsHotFile, { force: true });
    _setSealed(prevSealed);
    _resetNativeForTest();
    fs.rmSync(fileJs, { force: true });
    fs.rmSync(filePy, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

// ── 4. P1-1 回归：>12 MiB 跨块提前返回时 tailExhausted 绝不误判为 true ──
test("大于 12 MiB 日志在块内提前截页时，tailExhausted 不得误判，仍能回退找回 contextTokens 与 turnStats", async () => {
  const projDir = path.join(PATHS.projects, "test-native-huge-tail-meta");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "native-huge-tail-meta-1";
  const file = path.join(projDir, `${sid}.jsonl`);

  try {
    const fd = fs.openSync(file, "w");
    try {
      // 前置 ~1 MiB 填充 + 目标带用量/统计的助手记录（位于第 48 个 256 KiB 块前半段、距文件尾 < 12 MiB）
      const padNoise = JSON.stringify({ type: "progress", data: "x".repeat(4000) }) + "\n";
      for (let i = 0; i < 200; i++) fs.writeSync(fd, padNoise);
      fs.writeSync(fd, JSON.stringify({ type: "user", uuid: "u-target", cwd: CFG.workspace, message: { role: "user", content: "目标问题" } }) + "\n");
      fs.writeSync(fd, JSON.stringify({
        type: "assistant", uuid: "a-target", durationMs: 9999,
        message: { role: "assistant", id: "m_target", content: [{ type: "text", text: "目标回答" }], usage: { context_tokens: 77777, output_tokens: 555 } },
      }) + "\n");
      // 紧跟 ~120 KiB 噪音，然后放入触发 limit=2 提前截页的 user（落在第 48 块后半段，距尾 < 12 MiB）
      for (let i = 0; i < 30; i++) fs.writeSync(fd, padNoise);
      fs.writeSync(fd, JSON.stringify({ type: "user", uuid: "u-mid", cwd: CFG.workspace, message: { role: "user", content: "块内截页问" } }) + "\n");
      // 之后写 ~12.35 MiB 无 usage 噪音 + 文件尾 1 条 user 消息（使前 47 块仅 1 条未凑够 limit=2，第 48 块在 u-mid 处块内提前返回）
      const filler = JSON.stringify({ type: "progress", data: "y".repeat(60000) }) + "\n";
      let written = 0;
      while (written < 12_350_000) {
        fs.writeSync(fd, filler);
        written += Buffer.byteLength(filler);
      }
      fs.writeSync(fd, JSON.stringify({ type: "user", uuid: "u-end", cwd: CFG.workspace, message: { role: "user", content: "末尾单条" } }) + "\n");
    } finally {
      fs.closeSync(fd);
    }

    const rq = makeMockReq("GET", `/api/native/session/${sid}?limit=2`);
    const rs = makeMockRes();
    await routeNative(rq, rs, new URL(`http://127.0.0.1/api/native/session/${sid}?limit=2`), `/api/native/session/${sid}`);
    assert.equal(rs.statusCode, 200);
    const body = rs.json();
    assert.equal(body.contextTokens, 77777, "块内提前截页不得误设 tailExhausted=true 而丢失 contextTokens");
    assert.equal(body.lastRunDurationMs, 9999, "块内提前截页不得丢失 lastRunDurationMs");
    assert.equal(body.lastRunOutputTokens, 555, "块内提前截页不得丢失 lastRunOutputTokens");
  } finally {
    fs.rmSync(file, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

// ── 5. R-79 回归：迁出高亮叶模块后并发请求不串色 & 热重载失败保留旧版且不触碰封包拒绝策略 ──
test("R-79：并发混合会话请求不串色且不污染缓存，热重载失败保留旧版脚本与高亮能力并维持封包拒绝语义", async () => {
  const projDir = path.join(PATHS.projects, "test-native-r79-hl");
  fs.mkdirSync(projDir, { recursive: true });
  const sidJs = "r79-conc-js";
  const sidPy = "r79-conc-py";
  const fileJs = path.join(projDir, `${sidJs}.jsonl`);
  const filePy = path.join(projDir, `${sidPy}.jsonl`);
  const wsHotFile = path.join(CFG.workspace, "ui-blocks.js");
  const prevSealed = sealed();

  const makeSessionFile = (filePath, prefix, lang, makeSnippet) => {
    const sections = [];
    for (let i = 0; i < 24; i++) {
      sections.push(`第 ${i} 段：${"内容填充".repeat(200)}\n\n\`\`\`${lang}\n${makeSnippet(i)}\n\`\`\``);
    }
    const lines = [
      JSON.stringify({ type: "user", uuid: `u-${prefix}`, cwd: CFG.workspace, message: { role: "user", content: `prompt ${prefix}` } }),
      JSON.stringify({
        type: "assistant",
        uuid: `a-${prefix}`,
        message: { role: "assistant", id: `m-${prefix}`, content: [{ type: "text", text: sections.join("\n\n") }] },
      }),
    ];
    fs.writeFileSync(filePath, lines.join("\n") + "\n");
  };

  makeSessionFile(fileJs, "js", "javascript", (i) => `export const JS_MARK_${i} = ${i} + "js";`);
  makeSessionFile(filePy, "py", "python", (i) => `def py_mark_${i}(v):\n    return v * ${i + 2}`);

  const liveRun = {
    id: "run-r79-live",
    sessionId: sidPy,
    cwd: CFG.workspace,
    text: "live",
    startedAt: Date.now() + 60_000,
    ended: false,
    log: [
      { type: "run_start", runId: "run-r79-live", sessionId: sidPy, text: "live" },
      {
        type: "delta",
        runId: "run-r79-live",
        sessionId: sidPy,
        text: "```java\nclass LiveOk { int x = 1; }\n```\n\n```java\n" + Array.from({ length: 45 }, (_, i) => `int l${i} = ${i};`).join("\n"),
      },
    ],
  };

  try {
    // 1) 并发混合请求（最新页切片 / 复合游标 / ?after=0 / 活轮次流式）：各请求严格只得自身代码块高亮，互不串色、不泄漏延迟深度
    _resetNativeForTest();
    RUNS.set(liveRun.id, liveRun);
    const seedJs = await buildNativeSessionPage(fileJs, { id: sidJs, cwd: CFG.workspace, blockBudget: 20, mergeProse: true });
    _resetNativeForTest();
    const seenCalls = [];
    _setHighlightCodeForTest((lang, code, streaming) => {
      seenCalls.push({ lang, code, streaming });
      return highlightCode(lang, code, streaming);
    });

    const callPage = async (urlPath) => {
      const rq = makeMockReq("GET", urlPath);
      const rs = makeMockRes();
      const u = new URL(`http://127.0.0.1${urlPath}`);
      await routeNative(rq, rs, u, u.pathname);
      assert.equal(rs.statusCode, 200);
      return rs.json();
    };

    const responses = await Promise.all([
      callPage(`/api/native/session/${sidJs}?limit=20`),
      callPage(`/api/native/session/${sidJs}?before=${encodeURIComponent(seedJs.cursor)}&limit=20`),
      callPage(`/api/native/session/${sidPy}?limit=20`),
      callPage(`/api/native/session/${sidPy}?after=0&limit=20`),
      callPage(`/api/native/session/${sidJs}?limit=20`),
      callPage(`/api/native/session/${sidPy}?limit=20`),
    ]);

    for (const [idx, body] of responses.entries()) {
      const expectLang = (idx === 0 || idx === 1 || idx === 4) ? "javascript" : "python";
      for (const b of body.blocks) {
        if (!b || b.type !== "code") continue;
        if (String(b.msgId || "").startsWith("live:")) {
          if (b.closed) assert.ok(b.tokens.length > 0, "并发下活轮次已闭合短代码块仍应正常高亮");
          else assert.deepEqual(b.tokens, [], "并发下活轮次未闭合 >40 行代码块仍遵守流式预算");
          continue;
        }
        assert.equal(b.lang, expectLang, `请求 #${idx} 代码块语言不得跨请求串扰`);
        assert.deepEqual(plain(b.tokens), plain(highlightCode(b.lang, b.code, false)), `请求 #${idx} 高亮 tokens 必须与自身代码精确一致`);
      }
    }
    // sidJs 只走了切片查询，被裁掉的首个代码块 JS_MARK_0 绝不能被高亮或污染 HL_CACHE
    assert.equal(seenCalls.some((c) => c.code.includes("JS_MARK_0")), false, "并发下 sidJs 被裁掉的 JS_MARK_0 绝不能进入高亮");
    assert.equal(_getHlCacheKeysForTest().some((k) => k.includes("JS_MARK_0")), false, "并发下 JS_MARK_0 绝不能污染 HL_CACHE");

    // 2) 热重载失败保留旧版回归 + 封包拒绝策略不变
    RUNS.delete(liveRun.id);
    _resetNativeForTest();
    _setSealed(true);
    fs.writeFileSync(wsHotFile, UI_BLOCKS_SRC + "\n// r79-valid-v2\n");
    assert.equal(canHotReloadWorkspace({ withDevBridge: false }), false, "封包版未开 withDevBridge 必须继续拒绝热重载");
    const denied = maybeHotReload({ withDevBridge: false, force: true });
    assert.equal(denied.allowed, false);
    assert.equal(denied.reloaded, false);
    assert.equal(getSchemaEpoch(), 1);

    // 合法热重载切到 epoch=2（注入唯一标记以便验证失败后仍留旧版 v2）
    const taggedV2 = UI_BLOCKS_SRC.replace('label: msgRoleLabel(role)', 'label: msgRoleLabel(role) + " [v2]"');
    assert.notEqual(taggedV2, UI_BLOCKS_SRC, "应成功构造带 v2 标记的合法沙箱脚本");
    fs.writeFileSync(wsHotFile, taggedV2);
    const okReload = maybeHotReload({ withDevBridge: true, force: true });
    assert.equal(okReload.reloaded, true);
    assert.equal(okReload.schemaEpoch, 2);

    // 依次写入三类损坏脚本（语法错、缺导出、死循环熔断），均须失败且保留旧版 v2 与高亮能力
    const brokenCases = [
      { label: "syntax", src: "function broken( {" },
      { label: "missing-exports", src: "exports.parseMarkdownBlocks = function() { return []; };" },
      { label: "timeout", src: "while (true) {}" },
    ];
    for (let ci = 0; ci < brokenCases.length; ci++) {
      const bc = brokenCases[ci];
      const mt = new Date(Date.now() + (ci + 2) * 5000);
      fs.writeFileSync(wsHotFile, bc.src);
      fs.utimesSync(wsHotFile, mt, mt);
      const failRes = maybeHotReload({ withDevBridge: true, force: true });
      assert.equal(failRes.reloaded, false, `损坏脚本 (${bc.label}) 热重载必须失败`);
      assert.ok(failRes.error, `损坏脚本 (${bc.label}) 必须返回错误信息`);
      assert.equal(getSchemaEpoch(), 2, `损坏脚本 (${bc.label}) 失败后 schemaEpoch 必须停留在旧版 2`);

      const pageAfterFail = await buildNativeSessionPage(fileJs, { id: sidJs, cwd: CFG.workspace, blockBudget: 20, mergeProse: true });
      assert.equal(pageAfterFail.schemaEpoch, 2, "失败后渲染必须继续使用旧版 schemaEpoch=2");
      const codeBlk = pageAfterFail.blocks.find((b) => b.type === "code");
      assert.ok(codeBlk && codeBlk.tokens.length > 0, `损坏脚本 (${bc.label}) 失败后旧版仍须正常高亮代码块`);
      const anyV2Header = pageAfterFail.blocks.find((b) => b.type === "msg_header");
      if (anyV2Header) assert.match(anyV2Header.label, /\[v2\]$/, "失败后必须继续运行旧版 v2 脚本");
    }
    // 验证顶部含 msg_header 的 ?after=0 路径确实跑的是旧版 v2
    const rqHead = makeMockReq("GET", `/api/native/session/${sidJs}?after=0&limit=20`);
    const rsHead = makeMockRes();
    await routeNative(rqHead, rsHead, new URL(`http://127.0.0.1/api/native/session/${sidJs}?after=0&limit=20`), `/api/native/session/${sidJs}`);
    assert.equal(rsHead.statusCode, 200);
    const headBody = rsHead.json();
    assert.equal(headBody.schemaEpoch, 2);
    assert.ok(headBody.blocks.some((b) => b.type === "msg_header" && /\[v2\]$/.test(b.label)), "热重载失败后必须完整保留旧版 v2 沙箱实例");
    assert.ok(headBody.blocks.some((b) => b.type === "code" && b.tokens.length > 0), "热重载失败后 ?after=0 路径仍须保留完整高亮");
  } finally {
    RUNS.delete(liveRun.id);
    fs.rmSync(wsHotFile, { force: true });
    _setSealed(prevSealed);
    _resetNativeForTest();
    fs.rmSync(fileJs, { force: true });
    fs.rmSync(filePy, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});
