import assert from "node:assert/strict";
import crypto from "node:crypto";
import { EventEmitter } from "node:events";
import fs from "node:fs";
import path from "node:path";
import { Readable } from "node:stream";
import { after, test } from "node:test";
import { fileURLToPath } from "node:url";

import { CFG, PATHS } from "../gw/config.mjs";
import {
  checkSessionAsync,
  forgetSeal,
  sealSession,
  sealSessionAsync,
  sessionAnchorAsync,
} from "../gw/integrity.mjs";
import {
  _getHlCacheKeysForTest,
  _resetNativeForTest,
  _setHighlightCodeForTest,
  buildNativeSessionPage,
  highlightCode,
  loadUiBlocksSandbox,
  maybeHotReload,
  routeNative,
} from "../gw/native.mjs";
import { RUNS } from "../gw/runs.mjs";
import { bindBusQueuePort } from "../gw/bus.mjs";
bindBusQueuePort({ flushPending: () => {}, replayableRuns: () => [...RUNS.values()], snapshot: () => ({ runs: [], queue: [] }) });
import {
  latestContextTokens,
  latestTailMeta,
  latestTurnStats,
  readSessionForward,
  readSessionPage,
  transcriptItems,
} from "../gw/transcript.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const UI_BLOCKS_SRC = fs.readFileSync(path.join(HERE, "..", "gw", "ui-blocks.js"), "utf8");
const plain = (v) => JSON.parse(JSON.stringify(v));

const CH = 256 * 1024;
const MAX_SCAN = 12 * 1024 * 1024;
const PROJ_DIR = path.join(PATHS.projects, "test-adv-native-transcript-integrity");
fs.mkdirSync(PROJ_DIR, { recursive: true });

after(() => {
  _resetNativeForTest();
  try { fs.rmSync(PROJ_DIR, { recursive: true, force: true }); } catch { /* 清理失败可忽略 */ }
});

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

function uLine(uuid, text) {
  return JSON.stringify({ type: "user", uuid, cwd: CFG.workspace, message: { role: "user", content: text } });
}

function aLine(uuid, text, {
  id = `m_${uuid}`,
  ctx = null,
  inTok = 0,
  cacheRead = 0,
  cacheCreate = 0,
  outTok = 0,
  dur = 0,
  model = "claude-sonnet-4",
  sidechain = false,
  meta = false,
  apiErr = false,
} = {}) {
  const usage = {};
  if (ctx != null) usage.context_tokens = ctx;
  if (inTok) usage.input_tokens = inTok;
  if (cacheRead) usage.cache_read_input_tokens = cacheRead;
  if (cacheCreate) usage.cache_creation_input_tokens = cacheCreate;
  if (outTok) usage.output_tokens = outTok;
  const msg = {
    role: "assistant",
    ...(id ? { id } : {}),
    model,
    content: [{ type: "text", text }],
    ...(Object.keys(usage).length ? { usage } : {}),
  };
  return JSON.stringify({
    type: "assistant",
    uuid,
    ...(dur ? { durationMs: dur } : {}),
    ...(sidechain ? { isSidechain: true } : {}),
    ...(meta ? { isMeta: true } : {}),
    ...(apiErr ? { isApiErrorMessage: true } : {}),
    message: msg,
  });
}

function compactLine(postTokens, { snake = false, omit = false } = {}) {
  if (omit) return JSON.stringify({ type: "system", subtype: "compact_boundary", compactMetadata: {} });
  if (snake) return JSON.stringify({ type: "system", subtype: "compact_boundary", compact_metadata: { post_tokens: postTokens } });
  return JSON.stringify({ type: "system", subtype: "compact_boundary", compactMetadata: { postTokens } });
}

function padNoiseLine(exactBytes) {
  const prefix = '{"type":"progress","p":"';
  const suffix = '"}\n';
  const bodyLen = Math.max(0, exactBytes - Buffer.byteLength(prefix) - Buffer.byteLength(suffix));
  return prefix + "x".repeat(bodyLen) + suffix;
}

/** 用与 native.mjs 相同口径组合 readSessionPage({ includeTailMeta: true }) + 按需 latestTailMeta */
async function resolveViaPagePlusFallback(file, { limit = 20, maxLine = 16 << 20 } = {}) {
  const page = await readSessionPage(file, { before: null, limit, maxLine, includeTailMeta: true });
  const needCtx = !(page.contextDone || page.tailExhausted);
  const needStats = !(page.turnStatsDone || page.tailExhausted);
  const fb = (needCtx || needStats)
    ? await latestTailMeta(file, { maxLine, needContext: needCtx, needTurnStats: needStats })
    : null;
  const contextTokens = needCtx ? fb.contextTokens : page.contextTokens;
  const turnStats = needStats ? fb.turnStats : page.turnStats;
  return { contextTokens, turnStats };
}

/** 校验给定 transcript 文件的 4 条路径（参考双调用 / latestTailMeta / readSessionPage+fallback / buildNativeSessionPage）100% 严格一致 */
async function assertExactTailMetaParity(name, file, {
  maxLine = 16 << 20,
  checkNative = true,
  expectedCtx = undefined,
  expectedDur = undefined,
  expectedOut = undefined,
  pageLimit = 20,
} = {}) {
  const refCtx = await latestContextTokens(file, { maxLine });
  const refStats = await latestTurnStats(file, { maxLine });
  const merged = await latestTailMeta(file, { maxLine });
  const pagePlus = await resolveViaPagePlusFallback(file, { limit: pageLimit, maxLine });

  assert.equal(merged.contextTokens, refCtx, `[${name}] latestTailMeta.contextTokens 与 latestContextTokens 偏差`);
  assert.deepEqual(merged.turnStats, refStats, `[${name}] latestTailMeta.turnStats 与 latestTurnStats 偏差`);

  assert.equal(pagePlus.contextTokens, refCtx, `[${name}] readSessionPage(includeTailMeta)+fallback contextTokens 偏差: got=${pagePlus.contextTokens} ref=${refCtx}`);
  assert.deepEqual(pagePlus.turnStats, refStats, `[${name}] readSessionPage(includeTailMeta)+fallback turnStats 偏差: got=${JSON.stringify(pagePlus.turnStats)} ref=${JSON.stringify(refStats)}`);

  if (expectedCtx !== undefined) {
    assert.equal(refCtx, expectedCtx, `[${name}] expected contextTokens=${expectedCtx} actual=${refCtx}`);
  }
  if (expectedDur !== undefined) {
    assert.equal(refStats.durationMs, expectedDur, `[${name}] expected durationMs=${expectedDur} actual=${refStats.durationMs}`);
  }
  if (expectedOut !== undefined) {
    assert.equal(refStats.outputTokens, expectedOut, `[${name}] expected outputTokens=${expectedOut} actual=${refStats.outputTokens}`);
  }

  if (checkNative) {
    const sid = path.basename(file, ".jsonl");
    const page = await buildNativeSessionPage(file, {
      id: sid,
      title: name,
      cwd: CFG.workspace,
      blockBudget: Math.max(20, pageLimit * 3),
      mergeProse: true,
    });
    const nativeCtx = Object.hasOwn(page, "contextTokens") ? page.contextTokens : null;
    const expectedNativeCtx = (typeof refCtx === "number" && Number.isFinite(refCtx) && refCtx >= 0) ? refCtx : null;
    assert.equal(nativeCtx, expectedNativeCtx, `[${name}] buildNativeSessionPage.contextTokens 偏差: got=${nativeCtx} ref=${expectedNativeCtx}`);
    assert.equal(page.lastRunDurationMs, refStats.durationMs, `[${name}] buildNativeSessionPage.lastRunDurationMs 偏差`);
    assert.equal(page.lastRunOutputTokens, refStats.outputTokens, `[${name}] buildNativeSessionPage.lastRunOutputTokens 偏差`);
  }
}

// ── B1. Transcript Edge-Case & Boundary Fuzzing (30 组极端样例 100% 严格等价) ──
test("transcript.mjs & native.mjs 30 组极端边界模糊测试：与参考 latestContextTokens + latestTurnStats 100% 等价", async () => {
  const cases = [];
  const writeCase = (name, content, opts = {}) => {
    const file = path.join(PROJ_DIR, `fuzz-${cases.length + 1}-${name.replace(/[^a-zA-Z0-9_-]/g, "_")}.jsonl`);
    if (Buffer.isBuffer(content)) fs.writeFileSync(file, content);
    else fs.writeFileSync(file, content, "utf8");
    cases.push({ name, file, opts });
  };

  // 1. 空文件（0 字节）
  writeCase("empty-0b", "", { expectedCtx: null, expectedDur: 0, expectedOut: 0 });

  // 2. 纯空白与混合换行
  writeCase("whitespace-only", "\n\n   \r\n\t\n\r\n", { expectedCtx: null, expectedDur: 0, expectedOut: 0 });

  // 3. 单行 assistant 无尾部 \n
  writeCase("single-assistant-no-nl", aLine("a1", "solo", { ctx: 4200, dur: 1234, outTok: 56 }), {
    expectedCtx: 4200, expectedDur: 1234, expectedOut: 56,
  });

  // 4. 单行 user 无尾部 \n
  writeCase("single-user-no-nl", uLine("u1", "hello"), { expectedCtx: null, expectedDur: 0, expectedOut: 0 });

  // 5. 全文件 CRLF (\r\n)
  writeCase("crlf-only", [
    uLine("u1", "q1"),
    aLine("a1", "r1", { ctx: 1000, dur: 500, outTok: 10 }),
    uLine("u2", "q2"),
    aLine("a2", "r2", { ctx: 8888, dur: 2345, outTok: 678 }),
  ].join("\r\n") + "\r\n", { expectedCtx: 8888, expectedDur: 2345, expectedOut: 678 });

  // 6. 混合 LF / CRLF + 多空行 + 无尾换行
  writeCase("mixed-lf-crlf",
    uLine("u1", "q1") + "\r\n\r\n" +
    aLine("a1", "r1", { inTok: 100, cacheRead: 200, cacheCreate: 300, dur: 777, outTok: 99 }) + "\n\n\r\n" +
    uLine("u2", "q2"),
    { expectedCtx: 600, expectedDur: 777, expectedOut: 99 },
  );

  // 7. 文件尾损坏/截断 JSON 行
  writeCase("corrupt-truncated-eof",
    [uLine("u1", "q1"), aLine("a1", "r1", { ctx: 3333, dur: 1111, outTok: 222 }), '{"type":"assistant","message":{"usage":{"context_tokens":99999'].join("\n"),
    { expectedCtx: 3333, expectedDur: 1111, expectedOut: 222 },
  );

  // 8. 夹杂 NUL 字节与非法 UTF-8 字节序列（中段 + 尾部）
  writeCase("binary-nul-invalid-utf8", Buffer.concat([
    Buffer.from(uLine("u1", "q1") + "\n"),
    Buffer.from([0x00, 0xff, 0xfe, 0x80, 0x0a]),
    Buffer.from(aLine("a1", "r1", { ctx: 5555, dur: 444, outTok: 33 }) + "\n"),
    Buffer.from('{"broken":\x00\x00'),
    Buffer.from([0xc0, 0xaf, 0xff, 0x00, 0x0a]),
    Buffer.from([0x00, 0x00, 0x00]),
  ]), { expectedCtx: 5555, expectedDur: 444, expectedOut: 33 });

  // 9. compact_boundary(postTokens=1234) 在 assistant 之后（页内）
  writeCase("compact-after-assistant-post1234", [
    uLine("u1", "q1"),
    aLine("a1", "r1", { ctx: 90000, dur: 4321, outTok: 987 }),
    compactLine(1234),
  ].join("\n") + "\n", { expectedCtx: 1234, expectedDur: 4321, expectedOut: 987 });

  // 10. compact_boundary(postTokens=0) 零值有效
  writeCase("compact-after-assistant-post0", [
    uLine("u1", "q1"),
    aLine("a1", "r1", { ctx: 90000, dur: 2222, outTok: 333 }),
    compactLine(0),
  ].join("\n") + "\n", { expectedCtx: 0, expectedDur: 2222, expectedOut: 333 });

  // 11. compact_boundary 无 postTokens（context 必须停止并返回 null，turnStats 仍向前找到！）
  writeCase("compact-after-assistant-no-post", [
    uLine("u1", "q1"),
    aLine("a1", "r1", { ctx: 90000, dur: 6543, outTok: 321 }),
    compactLine(null, { omit: true }),
  ].join("\n") + "\n", { expectedCtx: null, expectedDur: 6543, expectedOut: 321 });

  // 12. compact_boundary snake_case compact_metadata.post_tokens
  writeCase("compact-snake-post", [
    uLine("u1", "q1"),
    aLine("a1", "r1", { ctx: 70000, dur: 111, outTok: 22 }),
    compactLine(4567, { snake: true }),
  ].join("\n") + "\n", { expectedCtx: 4567, expectedDur: 111, expectedOut: 22 });

  // 13. compact_boundary 在 assistant 之前（新 assistant 覆盖）
  writeCase("compact-before-assistant", [
    compactLine(1000),
    uLine("u1", "q1"),
    aLine("a1", "r1", { ctx: 25000, dur: 1500, outTok: 250 }),
  ].join("\n") + "\n", { expectedCtx: 25000, expectedDur: 1500, expectedOut: 250 });

  // 14. compact_boundary 跨 256KiB 块边界且在第一页之外（assistant 更早）
  {
    const lines = [
      uLine("u0", "q0"),
      aLine("a0", "r0", { ctx: 80000, dur: 3210, outTok: 456 }),
      compactLine(2468),
    ];
    for (let i = 0; i < 35; i++) {
      lines.push(padNoiseLine(9000).trimEnd());
      lines.push(uLine(`u-pad-${i}`, `msg ${i}`));
    }
    writeCase("compact-across-chunk-outside-page", lines.join("\n") + "\n", {
      expectedCtx: 2468, expectedDur: 3210, expectedOut: 456, pageLimit: 12,
    });
  }

  // 15. compact_boundary 在页内，assistant turnStats 在跨块第一页之外
  {
    const lines = [
      uLine("u0", "q0"),
      aLine("a0", "r0", { ctx: 99999, dur: 8765, outTok: 432 }),
    ];
    for (let i = 0; i < 30; i++) {
      lines.push(padNoiseLine(10000).trimEnd());
      lines.push(uLine(`u-pad2-${i}`, `q ${i}`));
    }
    lines.push(compactLine(333));
    writeCase("compact-in-page-stats-across-chunk", lines.join("\n") + "\n", {
      expectedCtx: 333, expectedDur: 8765, expectedOut: 432, pageLimit: 12,
    });
  }

  // 16. 尾部 isSidechain: true assistant（必须忽略）
  writeCase("skip-sidechain-eof", [
    uLine("u1", "q1"),
    aLine("a1", "real", { ctx: 11111, dur: 1001, outTok: 101 }),
    aLine("a2", "side", { ctx: 999999, dur: 99999, outTok: 9999, sidechain: true }),
  ].join("\n") + "\n", { expectedCtx: 11111, expectedDur: 1001, expectedOut: 101 });

  // 17. 尾部 isMeta: true assistant（必须忽略）
  writeCase("skip-meta-eof", [
    uLine("u1", "q1"),
    aLine("a1", "real", { ctx: 22222, dur: 2002, outTok: 202 }),
    aLine("a2", "meta", { ctx: 999999, dur: 99999, outTok: 9999, meta: true }),
  ].join("\n") + "\n", { expectedCtx: 22222, expectedDur: 2002, expectedOut: 202 });

  // 18. 尾部 model="<synthetic>" assistant（必须忽略）
  writeCase("skip-synthetic-eof", [
    uLine("u1", "q1"),
    aLine("a1", "real", { ctx: 33333, dur: 3003, outTok: 303 }),
    aLine("a2", "synth", { ctx: 999999, dur: 99999, outTok: 9999, model: "<synthetic>" }),
  ].join("\n") + "\n", { expectedCtx: 33333, expectedDur: 3003, expectedOut: 303 });

  // 19. 尾部 isApiErrorMessage: true assistant（必须忽略）
  writeCase("skip-api-error-eof", [
    uLine("u1", "q1"),
    aLine("a1", "real", { ctx: 44444, dur: 4004, outTok: 404 }),
    aLine("a2", "err", { ctx: 999999, dur: 99999, outTok: 9999, apiErr: true }),
  ].join("\n") + "\n", { expectedCtx: 44444, expectedDur: 4004, expectedOut: 404 });

  // 20. 旧版脏 ACP context_tokens (>1M 且 === promptTokens 且无 message.id)：contextOf 跳过但 turnStatsOf 照取
  writeCase("legacy-dirty-acp-ctx", [
    uLine("u1", "q1"),
    aLine("a1", "older", { ctx: 15000, dur: 1111, outTok: 111 }),
    uLine("u2", "q2"),
    aLine("a2", "dirty", { id: "", ctx: 2_000_000, inTok: 1_500_000, cacheRead: 500_000, dur: 5555, outTok: 555 }),
  ].join("\n") + "\n", { expectedCtx: 15000, expectedDur: 5555, expectedOut: 555 });

  // 21. 全部 4 种跳过记录堆叠在尾部，真记录埋在 2 个块之前
  {
    const lines = [
      uLine("u0", "q0"),
      aLine("a0", "buried", { ctx: 66666, dur: 6006, outTok: 606 }),
    ];
    for (let i = 0; i < 65; i++) lines.push(padNoiseLine(9000).trimEnd());
    lines.push(aLine("as1", "s", { ctx: 1, dur: 1, outTok: 1, sidechain: true }));
    lines.push(aLine("as2", "m", { ctx: 2, dur: 2, outTok: 2, meta: true }));
    lines.push(aLine("as3", "y", { ctx: 3, dur: 3, outTok: 3, model: "<synthetic>" }));
    lines.push(aLine("as4", "e", { ctx: 4, dur: 4, outTok: 4, apiErr: true }));
    writeCase("all-4-skips-stacked-eof", lines.join("\n") + "\n", {
      expectedCtx: 66666, expectedDur: 6006, expectedOut: 606,
    });
  }

  // 22-25. 精确 256 KiB - 1 / 256 KiB / 256 KiB + 1 / 512 KiB 块边界尺寸
  const makeExactSizeCase = (label, targetSize, targetLineStr) => {
    const head = targetLineStr + "\n";
    const tail = uLine("u-tail", "tail") + "\n";
    const needPad = targetSize - Buffer.byteLength(head) - Buffer.byteLength(tail);
    assert.ok(needPad > 100);
    const chunks = [head];
    let rem = needPad;
    while (rem > 1000) {
      const sz = Math.min(4096, rem - 100);
      chunks.push(padNoiseLine(sz));
      rem -= sz;
    }
    chunks.push(padNoiseLine(rem));
    chunks.push(tail);
    const buf = Buffer.from(chunks.join(""), "utf8");
    assert.equal(buf.length, targetSize, `${label} 文件精确尺寸必须等于 ${targetSize}`);
    writeCase(label, buf, { expectedCtx: 25600, expectedDur: 2560, expectedOut: 256 });
  };
  const boundaryAssistant = aLine("a-bnd", "boundary", { ctx: 25600, dur: 2560, outTok: 256 });
  makeExactSizeCase("exact-256k-minus-1", CH - 1, boundaryAssistant);
  makeExactSizeCase("exact-256k", CH, boundaryAssistant);
  makeExactSizeCase("exact-256k-plus-1", CH + 1, boundaryAssistant);
  makeExactSizeCase("exact-512k", CH * 2, boundaryAssistant);

  // 26. 精确块边界 nl === 0（chunk2[0] === '\n'，目标行紧贴 chunk1 末尾）
  {
    const a = aLine("a-nl0", "nl0-target", { ctx: 19200, dur: 1920, outTok: 192 });
    const tail = "\n" + uLine("u-nl0", "after-nl0") + "\n";
    // 让 `a` 紧贴 offset = CH 结束，使 chunk2[0] === '\n' (offset === CH)
    const preLen = CH - Buffer.byteLength(a);
    const chunks = [];
    let rem = preLen;
    while (rem > 1000) {
      const sz = Math.min(4096, rem - 100);
      chunks.push(padNoiseLine(sz));
      rem -= sz;
    }
    chunks.push(padNoiseLine(rem));
    chunks.push(a);
    chunks.push(tail);
    const buf = Buffer.from(chunks.join(""), "utf8");
    assert.equal(buf[CH], 10, "offset=CH 必须是换行符以命中 nl===0 分支");
    writeCase("chunk-boundary-nl-zero", buf, { expectedCtx: 19200, expectedDur: 1920, expectedOut: 192 });
  }

  // 27. 超长行 > maxLine (custom maxLine: 4096) 跨 256 KiB 块触发 carryOver = true
  {
    const smallValid = aLine("a-small-valid", "valid-before-oversized", { ctx: 7171, dur: 717, outTok: 71 });
    const hugeOversized = aLine("a-huge-over", "Z".repeat(6000), { ctx: 999999, dur: 99999, outTok: 9999 });
    // 把超长行刚好骑跨在 256 KiB 块边界上，迫使 carry 跨越两块并触发 carryOver=true
    const headPart = smallValid + "\n";
    const preNeed = CH - Buffer.byteLength(headPart) - 2000;
    const chunks = [headPart];
    let rem = preNeed;
    while (rem > 1000) {
      const sz = Math.min(2048, rem - 100);
      chunks.push(padNoiseLine(sz));
      rem -= sz;
    }
    chunks.push(padNoiseLine(rem));
    chunks.push(hugeOversized + "\n");
    chunks.push(uLine("u-after-huge", "end") + "\n");
    writeCase("oversized-mid-across-chunk", chunks.join(""), {
      maxLine: 4096, checkNative: false, expectedCtx: 7171, expectedDur: 717, expectedOut: 71,
    });
  }

  // 28. 超长行 > maxLine (custom maxLine: 4096) 位于文件第 0 行（offset 0，无前导换行！）
  {
    const hugeLine0 = aLine("a-line0-over", "L".repeat(5000), { ctx: 888888, dur: 88888, outTok: 8888 });
    writeCase("oversized-at-offset-0", hugeLine0 + "\n" + uLine("u-after-0", "ok") + "\n", {
      maxLine: 4096, checkNative: false, expectedCtx: null, expectedDur: 0, expectedOut: 0,
    });
  }

  // 29. 超长行跨 2 块，在块 2 中 carryLen <= 4096，拼上块 1 offset 0 后总长 > 4096
  {
    // 文件总长 5200 字节，在 4096 限制下跨单行 offset 0（且在 256KiB + 1000 下也测试跨块 carryLen + end > maxLine）
    const hugeLine0TwoChunks = aLine("a-line0-2ch", "Q".repeat(CH + 500), { ctx: 777777, dur: 77777, outTok: 7777 });
    writeCase("oversized-at-offset-0-two-chunks", hugeLine0TwoChunks + "\n" + uLine("u-after-2ch", "ok") + "\n", {
      maxLine: CH + 200, checkNative: false, expectedCtx: null, expectedDur: 0, expectedOut: 0,
    });
  }

  // 30. 最新有效 assistant 的 durationMs=0 / output_tokens=0 必须止步于此，不得越过去拿旧 assistant 的统计
  writeCase("latest-assistant-zero-stats-stops", [
    uLine("u1", "q1"),
    aLine("a1", "old", { ctx: 12000, dur: 9876, outTok: 543 }),
    uLine("u2", "q2"),
    aLine("a2", "new-zero-stats", { ctx: 0, dur: 0, outTok: 0 }),
  ].join("\n") + "\n", { expectedCtx: 12000, expectedDur: 0, expectedOut: 0 });

  assert.ok(cases.length >= 25, `模糊用例总数应 ≥ 25，实际 ${cases.length}`);
  for (const c of cases) {
    await assertExactTailMetaParity(c.name, c.file, c.opts);
  }
});

// ── B1b. > 12 MiB Huge File MAX_SCAN Boundary Torture ──────────────────────
test("大于 12 MiB 超大日志边界全覆盖：MAX_SCAN-64KiB / MAX_SCAN-1KiB 块内截页 / MAX_SCAN+256KiB（含尾有项与尾无项）100% 等价", async () => {
  const buildHugeFile = (fileName, builder) => {
    const file = path.join(PROJ_DIR, fileName);
    const fd = fs.openSync(file, "w");
    try { builder(fd); } finally { fs.closeSync(fd); }
    return file;
  };
  const writeBytesOfNoise = (fd, totalBytes) => {
    const chunkLine = padNoiseLine(32768);
    let rem = totalBytes;
    while (rem >= 32768) {
      fs.writeSync(fd, chunkLine);
      rem -= 32768;
    }
    if (rem > 100) {
      fs.writeSync(fd, padNoiseLine(rem));
    } else if (rem > 0) {
      fs.writeSync(fd, "\n".repeat(rem));
    }
  };

  // Case H1: 目标在 MAX_SCAN - 64 KiB（必须找到！）
  const fH1 = buildHugeFile("huge-h1-minus-64k.jsonl", (fd) => {
    writeBytesOfNoise(fd, 512 * 1024);
    fs.writeSync(fd, uLine("uh1", "q") + "\n");
    fs.writeSync(fd, aLine("ah1", "target-h1", { ctx: 64000, dur: 6400, outTok: 640 }) + "\n");
    const tailUser = uLine("uh1-end", "end") + "\n";
    writeBytesOfNoise(fd, MAX_SCAN - 64 * 1024 - Buffer.byteLength(tailUser));
    fs.writeSync(fd, tailUser);
  });
  await assertExactTailMetaParity("huge-MAX_SCAN-minus-64KiB", fH1, {
    expectedCtx: 64000, expectedDur: 6400, expectedOut: 640, pageLimit: 20,
  });

  // Case H2: 目标在 MAX_SCAN - 1 KiB 且第 48 块内因 limit=2 提前截页（P1-1 极限边界，必须找到！）
  const fH2 = buildHugeFile("huge-h2-minus-1k-early-return.jsonl", (fd) => {
    writeBytesOfNoise(fd, 512 * 1024);
    const target = aLine("ah2", "target-h2", { ctx: 91919, dur: 9191, outTok: 919 }) + "\n";
    const midUser = uLine("uh2-mid", "mid-break") + "\n";
    const endUser = uLine("uh2-end", "end") + "\n";
    // 把 target 放在距文件尾 MAX_SCAN - 1024 处（仍在第 48 块最前端），midUser 在同块后半段触发 limit=2 提前截页
    const gapBetweenTargetAndMid = 100 * 1024;
    const afterMid = MAX_SCAN - 1024 - Buffer.byteLength(target) - gapBetweenTargetAndMid - Buffer.byteLength(midUser) - Buffer.byteLength(endUser);
    fs.writeSync(fd, target);
    writeBytesOfNoise(fd, gapBetweenTargetAndMid);
    fs.writeSync(fd, midUser);
    writeBytesOfNoise(fd, afterMid);
    fs.writeSync(fd, endUser);
  });
  // 注意：用 limit=2 与 routeNative/?limit=2 一并验证 P1-1 极限边界
  await assertExactTailMetaParity("huge-MAX_SCAN-minus-1KiB-early-return", fH2, {
    expectedCtx: 91919, expectedDur: 9191, expectedOut: 919, pageLimit: 2, checkNative: false,
  });
  {
    const sid = path.basename(fH2, ".jsonl");
    const rq = makeMockReq("GET", `/api/native/session/${sid}?limit=2`);
    const rs = makeMockRes();
    await routeNative(rq, rs, new URL(`http://127.0.0.1/api/native/session/${sid}?limit=2`), `/api/native/session/${sid}`);
    assert.equal(rs.statusCode, 200);
    const body = rs.json();
    assert.equal(body.contextTokens, 91919);
    assert.equal(body.lastRunDurationMs, 9191);
    assert.equal(body.lastRunOutputTokens, 919);
  }

  // Case H3: 目标在 MAX_SCAN + 256 KiB（超出 MAX_SCAN），尾部有 1 条 user 消息 -> 必须与 latestContextTokens 一致返回 null / {0,0}
  const fH3 = buildHugeFile("huge-h3-plus-256k-with-tail-item.jsonl", (fd) => {
    fs.writeSync(fd, uLine("uh3", "old") + "\n");
    fs.writeSync(fd, aLine("ah3", "too-old", { ctx: 55555, dur: 5555, outTok: 555 }) + "\n");
    const endUser = uLine("uh3-end", "end") + "\n";
    writeBytesOfNoise(fd, MAX_SCAN + 256 * 1024 - Buffer.byteLength(endUser));
    fs.writeSync(fd, endUser);
  });
  await assertExactTailMetaParity("huge-MAX_SCAN-plus-256KiB-with-tail-item", fH3, {
    expectedCtx: null, expectedDur: 0, expectedOut: 0, pageLimit: 20,
  });

  // Case H4: 目标在 MAX_SCAN + 256 KiB（超出 MAX_SCAN），且最后 12+ MiB 全是不可渲染噪音（items.length===0 会越过 MAX_SCAN 继续找首条消息）
  // 关键不变量：readSessionPage 越过 MAX_SCAN 找可渲染项时，绝对不得从 MAX_SCAN 之外窃取 contextTokens / turnStats，必须与 latestContextTokens / latestTurnStats 100% 一致！
  const fH4 = buildHugeFile("huge-h4-plus-256k-zero-tail-items.jsonl", (fd) => {
    fs.writeSync(fd, uLine("uh4", "old") + "\n");
    fs.writeSync(fd, aLine("ah4", "too-old-zero-tail", { ctx: 44444, dur: 4444, outTok: 444 }) + "\n");
    writeBytesOfNoise(fd, MAX_SCAN + 256 * 1024);
  });
  await assertExactTailMetaParity("huge-MAX_SCAN-plus-256KiB-zero-tail-items", fH4, {
    expectedCtx: null, expectedDur: 0, expectedOut: 0, pageLimit: 20,
  });

  // 立即清理 50+ MiB 临时超大测试文件，避免占空间
  for (const f of [fH1, fH2, fH3, fH4]) fs.rmSync(f, { force: true });
});

// ── B2. Concurrent 24-Way /api/native/session/:id + Compound-Cursor Storm ───
test("24 路并发交错 /api/native/session/:id 压力风暴：零 deferHighlightDepth 串扰、零丢弃块高亮、异常后自动复位且流式 40 行/2KB 预算严格生效", async () => {
  const langs = ["javascript", "python", "java", "bash"];
  const sessions = [];
  for (let s = 0; s < 4; s++) {
    const sid = `adv-hl-storm-s${s}`;
    const file = path.join(PROJ_DIR, `${sid}.jsonl`);
    const sections = [];
    for (let i = 0; i < 28; i++) {
      const lang = langs[(s + i) % langs.length];
      const tag = `S${s}_BLK${i}`;
      const code = lang === "javascript"
        ? `export function ${tag}(v) { return v + ${i}; }`
        : lang === "python"
          ? `def ${tag}(v):\n    return v * ${i + 1}`
          : lang === "java"
            ? `class ${tag} { int x = ${i}; }`
            : `echo "${tag}=${i}"`;
      sections.push(`会话 ${s} 段落 ${i}：${"长文填充".repeat(60)}\n\n\`\`\`${lang}\n${code}\n\`\`\``);
    }
    const lines = [
      uLine(`u-s${s}-0`, `问题 0 for ${sid}`),
      aLine(`a-s${s}-0`, sections.slice(0, 14).join("\n\n"), { ctx: 10000 + s * 1000, dur: 1000 + s * 100, outTok: 200 + s * 10 }),
      uLine(`u-s${s}-1`, `问题 1 for ${sid}`),
      aLine(`a-s${s}-1`, sections.slice(14).join("\n\n"), { ctx: 20000 + s * 1000, dur: 2000 + s * 100, outTok: 400 + s * 10 }),
    ];
    fs.writeFileSync(file, lines.join("\n") + "\n");
    sessions.push({ sid, file, anchorUuid: `u-s${s}-1` });
  }

  // 为 session #3 挂一个活跃 liveRun，含：1 个闭合短块、1 个未闭合 50 行长块（超 40 行预算）、1 个未闭合 3KB 单行块（超 2KB 预算）
  const liveSid = sessions[3].sid;
  const live50Lines = Array.from({ length: 50 }, (_, i) => `const live_line_${i} = ${i};`).join("\n");
  const live3KbSingle = `const huge = "${"a".repeat(2600)}";`;
  const liveRun = {
    id: "run-adv-hl-storm-live",
    sessionId: liveSid,
    cwd: CFG.workspace,
    text: "实时写三段代码",
    startedAt: Date.now() + 60_000,
    ended: false,
    log: [
      { type: "run_start", runId: "run-adv-hl-storm-live", sessionId: liveSid, text: "实时写三段代码" },
      {
        type: "delta",
        runId: "run-adv-hl-storm-live",
        sessionId: liveSid,
        text: "短块：\n\n```js\nconst liveShort = 42;\n```\n\n超40行：\n\n```js\n" + live50Lines,
      },
    ],
  };

  // 另外准备一个单独测试 2KB 单行流式预算的 liveRun2
  const liveRun2Kb = {
    id: "run-adv-hl-storm-live-2kb",
    sessionId: sessions[2].sid,
    cwd: CFG.workspace,
    text: "实时写超长单行",
    startedAt: Date.now() + 60_000,
    ended: false,
    log: [
      { type: "run_start", runId: "run-adv-hl-storm-live-2kb", sessionId: sessions[2].sid, text: "实时写超长单行" },
      { type: "delta", runId: "run-adv-hl-storm-live-2kb", sessionId: sessions[2].sid, text: "超2KB：\n\n```js\n" + live3KbSingle },
    ],
  };

  const fullMod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
  const verifyCodeTokensParity = (blocks, label) => {
    for (const b of blocks) {
      if (!b || b.type !== "code") continue;
      const isLive = String(b.msgId || "").startsWith("live:");
      if (isLive) continue;
      const expected = highlightCode(b.lang, b.code, false);
      assert.deepEqual(plain(b.tokens), plain(expected), `[${label}] 历史代码块 tokens 与全量高亮不一致: ${b.code.slice(0, 40)}`);
    }
  };

  const callRoute = async (urlPath) => {
    const rq = makeMockReq("GET", urlPath);
    const rs = makeMockRes();
    const u = new URL(`http://127.0.0.1${urlPath}`);
    await routeNative(rq, rs, u, u.pathname);
    assert.equal(rs.statusCode, 200, `${urlPath} 应返回 200`);
    return rs.json();
  };

  try {
    // 1) 先独立验证切片隔离：对 session[0] 与 session[1] 仅做最新页 + 复合游标切片，确认零丢弃块进入 highlightCode
    _resetNativeForTest();
    const sliceHlSeen = [];
    _setHighlightCodeForTest((lang, code, streaming) => {
      sliceHlSeen.push({ lang, code, streaming });
      return highlightCode(lang, code, streaming);
    });

    const p0Latest = await callRoute(`/api/native/session/${sessions[0].sid}?limit=24`);
    assert.equal(p0Latest.blocks.length, 24);
    assert.match(p0Latest.cursor, /^\d+:[1-9]\d*$/);
    const p0Codes = new Set(p0Latest.blocks.filter((b) => b.type === "code").map((b) => b.code));
    assert.equal(sliceHlSeen.length, p0Codes.size, "session[0] 最新页仅可高亮切片内代码块");
    assert.ok(sliceHlSeen.every((c) => p0Codes.has(c.code) && c.streaming === false));
    assert.equal(sliceHlSeen.some((c) => c.code.includes("S0_BLK0")), false, "被裁掉的 S0_BLK0 绝不能被高亮");

    const beforeCount = sliceHlSeen.length;
    const p0Prev = await callRoute(`/api/native/session/${sessions[0].sid}?before=${encodeURIComponent(p0Latest.cursor)}&limit=24`);
    assert.equal(p0Prev.blocks.length, 24);
    const p0PrevCalls = sliceHlSeen.slice(beforeCount);
    const p0PrevCodes = new Set(p0Prev.blocks.filter((b) => b.type === "code").map((b) => b.code));
    assert.equal(p0PrevCalls.length, p0PrevCodes.size, "session[0] 复合游标翻页仅可高亮切片内代码块");
    assert.ok(p0PrevCalls.every((c) => p0PrevCodes.has(c.code) && c.streaming === false));
    assert.equal(p0PrevCalls.some((c) => c.code.includes("S0_BLK0")), false, "被裁掉的早期块仍绝不能被高亮");

    // 2) 24 路高并发交错风暴（混合最新页 / 复合游标 / ?anchor= / ?after=0 / 活轮次流式块）
    //    关键设计：session[0] 只接受切片查询（最新页 + 复合游标），因此 S0_BLK0 在整个 24 路并发风暴期间也绝不可出现在 highlightCode 调用日志中！
    _resetNativeForTest();
    RUNS.set(liveRun.id, liveRun);
    const stormCalls = [];
    _setHighlightCodeForTest((lang, code, streaming) => {
      stormCalls.push({ lang, code, streaming });
      return highlightCode(lang, code, streaming);
    });

    const p1Seed = await callRoute(`/api/native/session/${sessions[1].sid}?limit=24`);
    const p2Seed = await callRoute(`/api/native/session/${sessions[2].sid}?limit=24`);
    stormCalls.length = 0; // 清零种子调用，只测 24 路并发风暴本身

    const stormQueries = [
      // 6 路 session[0] 仅切片（最新页 + 复合游标）
      { label: "s0-latest-1", url: `/api/native/session/${sessions[0].sid}?limit=24` },
      { label: "s0-before-1", url: `/api/native/session/${sessions[0].sid}?before=${encodeURIComponent(p0Latest.cursor)}&limit=24` },
      { label: "s0-latest-2", url: `/api/native/session/${sessions[0].sid}?limit=24` },
      { label: "s0-before-2", url: `/api/native/session/${sessions[0].sid}?before=${encodeURIComponent(p0Latest.cursor)}&limit=24` },
      { label: "s0-latest-3", url: `/api/native/session/${sessions[0].sid}?limit=24` },
      { label: "s0-before-3", url: `/api/native/session/${sessions[0].sid}?before=${encodeURIComponent(p0Latest.cursor)}&limit=24` },
      // 6 路 session[1]（最新页 / 复合游标 / anchor / after）
      { label: "s1-latest", url: `/api/native/session/${sessions[1].sid}?limit=24` },
      { label: "s1-before", url: `/api/native/session/${sessions[1].sid}?before=${encodeURIComponent(p1Seed.cursor)}&limit=24` },
      { label: "s1-anchor-start", url: `/api/native/session/${sessions[1].sid}?anchor=start&limit=24` },
      { label: "s1-anchor-uuid", url: `/api/native/session/${sessions[1].sid}?anchor=${sessions[1].anchorUuid}&limit=24` },
      { label: "s1-after-0", url: `/api/native/session/${sessions[1].sid}?after=0&limit=24` },
      { label: "s1-before-2", url: `/api/native/session/${sessions[1].sid}?before=${encodeURIComponent(p1Seed.cursor)}&limit=24` },
      // 6 路 session[2]（最新页 / 复合游标 / anchor / after）
      { label: "s2-latest", url: `/api/native/session/${sessions[2].sid}?limit=24` },
      { label: "s2-before", url: `/api/native/session/${sessions[2].sid}?before=${encodeURIComponent(p2Seed.cursor)}&limit=24` },
      { label: "s2-anchor-start", url: `/api/native/session/${sessions[2].sid}?anchor=start&limit=24` },
      { label: "s2-anchor-uuid", url: `/api/native/session/${sessions[2].sid}?anchor=${sessions[2].anchorUuid}&limit=24` },
      { label: "s2-after-0", url: `/api/native/session/${sessions[2].sid}?after=0&limit=24` },
      { label: "s2-latest-2", url: `/api/native/session/${sessions[2].sid}?limit=24` },
      // 6 路 session[3]（带活跃 liveRun 流式代码块的最新页 / anchor / after）
      { label: "s3-live-1", url: `/api/native/session/${sessions[3].sid}?limit=24`, checkLive: true },
      { label: "s3-live-2", url: `/api/native/session/${sessions[3].sid}?limit=24`, checkLive: true },
      { label: "s3-live-3", url: `/api/native/session/${sessions[3].sid}?limit=24`, checkLive: true },
      { label: "s3-anchor-uuid", url: `/api/native/session/${sessions[3].sid}?anchor=${sessions[3].anchorUuid}&limit=24`, checkAnchorCappedLive: true },
      { label: "s3-after-0", url: `/api/native/session/${sessions[3].sid}?after=0&limit=24` },
      { label: "s3-live-4", url: `/api/native/session/${sessions[3].sid}?limit=24`, checkLive: true },
    ];
    assert.equal(stormQueries.length, 24);

    const results = await Promise.all(stormQueries.map(async (q) => ({ q, body: await callRoute(q.url) })));

    const verifyLiveBlocks = (blocks, label) => {
      const liveCodes = blocks.filter((b) => b.type === "code" && String(b.msgId || "").startsWith("live:"));
      assert.equal(liveCodes.length, 2, `${label} 活轮次应含 2 个代码块`);
      assert.ok(liveCodes[0].tokens.length > 0, `${label} 活轮次闭合短代码块必须正常高亮`);
      assert.equal(liveCodes[1].closed, false);
      assert.deepEqual(liveCodes[1].tokens, [], `${label} 活轮次未闭合 50 行块必须遵守 40 行流式预算`);
    };

    for (const { q, body } of results) {
      assert.ok(body.blocks.length > 0, `${q.label} 必须返回非空块`);
      verifyCodeTokensParity(body.blocks, q.label);
      if (q.checkLive) {
        verifyLiveBlocks(body.blocks, q.label);
      }
      if (q.checkAnchorCappedLive) {
        // M-05 锚点页严格遵守 limit=24 预算：后续历史块未发完前不可提前插入 live:*，沿 nextCursor 续页到末尾后必须携带活轮次代码块
        assert.equal(body.blocks.length, 24, `${q.label} 必须严格遵守 limit=24 预算`);
        assert.equal(body.hasMoreNewer, true, `${q.label} 仍有未发完的历史块`);
        assert.match(body.nextCursor, /^\d+:24$/);
        assert.equal(
          body.blocks.filter((b) => String(b.msgId || "").startsWith("live:")).length,
          0,
          `${q.label} 尚有后续历史块时不得把 live:* 插在历史中间`,
        );
        const tailPage = await callRoute(`/api/native/session/${sessions[3].sid}?after=${encodeURIComponent(body.nextCursor)}&limit=24`);
        assert.equal(tailPage.hasMoreNewer, false);
        verifyCodeTokensParity(tailPage.blocks, `${q.label}->after`);
        verifyLiveBlocks(tailPage.blocks, `${q.label}->after`);
      }
    }

    // 确认整个 24 路并发风暴中 session[0] 被裁掉的 S0_BLK0 从未被传进 highlightCode，也未进入 HL_CACHE
    assert.equal(stormCalls.some((c) => c.code.includes("S0_BLK0")), false, "24 路并发风暴中绝不能对被裁掉的 S0_BLK0 调 highlightCode");
    assert.equal(_getHlCacheKeysForTest().some((k) => k.includes("S0_BLK0")), false, "被裁掉的 S0_BLK0 绝不能污染 HL_CACHE");

    // 3) 独立校验 2KB 单行流式预算
    RUNS.set(liveRun2Kb.id, liveRun2Kb);
    const body2Kb = await callRoute(`/api/native/session/${sessions[2].sid}?limit=24`);
    const live2KbCodes = body2Kb.blocks.filter((b) => b.type === "code" && String(b.msgId || "").startsWith("live:"));
    assert.equal(live2KbCodes.length, 1);
    assert.equal(live2KbCodes[0].closed, false);
    assert.deepEqual(live2KbCodes[0].tokens, [], "未闭合 >2KB 单行流式代码块必须遵守 2KB 预算");
    RUNS.delete(liveRun2Kb.id);

    // 4) 中途抛错恢复：迫使 withDeferredHighlight 内部的 mod.itemsToBlocks 同步抛出异常，
    //    验证 try/finally 一定把 deferHighlightDepth 归零，随后请求绝不会因深度泄漏而退回素颜！
    const wsUiBlocks = path.join(CFG.workspace, "ui-blocks.js");
    const hadWsUi = fs.existsSync(wsUiBlocks);
    const prevWsUi = hadWsUi ? fs.readFileSync(wsUiBlocks, "utf8") : null;
    try {
      // 写一个带爆炸触发器的临时热重载 ui-blocks.js（只在检测到特殊标记时抛出同步异常）
      const throwingSrc = `
        "use strict";
        exports.parseMarkdownBlocks = function(text) {
          return [{ blockId: "b0", msgId: "m0", role: "assistant", type: "paragraph", variant: "body", text: String(text || ""), spans: [] }];
        };
        exports.itemsToBlocks = function(items) {
          for (var i = 0; i < (items || []).length; i++) {
            if (String(items[i].text || "").indexOf("__BOOM_THROW_MID_PARSE__") >= 0) {
              throw new Error("boom inside deferred highlight");
            }
          }
          var hl = typeof highlightCode === "function" ? highlightCode : null;
          var toks = hl ? hl("javascript", "const afterThrow = 1;", false) : [];
          return {
            blocks: [{ blockId: "c0", msgId: "m0", role: "assistant", type: "code", lang: "javascript", code: "const afterThrow = 1;", tokens: toks, closed: true, lineCount: 1, truncated: false }],
            orphanToolResults: {}
          };
        };
        exports.createLiveTurnState = function() { return {}; };
        exports.reduceLiveEvent = function() { return []; };
        exports.applyNativePatch = function(doc) { return doc; };
      `;
      fs.writeFileSync(wsUiBlocks, throwingSrc, "utf8");
      const reloadRes = maybeHotReload({ force: true, withDevBridge: true });
      assert.equal(reloadRes.reloaded, true, "测试应成功热载带抛错钩子的沙箱脚本");

      const boomFile = path.join(PROJ_DIR, "adv-boom-throw.jsonl");
      fs.writeFileSync(boomFile, uLine("u-boom", "__BOOM_THROW_MID_PARSE__") + "\n");
      await assert.rejects(
        () => buildNativeSessionPage(boomFile, { id: "adv-boom-throw", cwd: CFG.workspace, blockBudget: 24 }),
        /boom inside deferred highlight/,
      );

      // 抛错之后立刻用不走 withDeferredHighlight 的 ?after=0 路径检验 gatedHighlightCode：
      // 若 deferHighlightDepth 未被 finally 归零，gatedHighlightCode 会错误返回 []！
      const okFile = path.join(PROJ_DIR, "adv-after-boom.jsonl");
      fs.writeFileSync(okFile, uLine("u-ok", "normal") + "\n");
      const rqAfter = makeMockReq("GET", "/api/native/session/adv-after-boom?after=0");
      const rsAfter = makeMockRes();
      await routeNative(rqAfter, rsAfter, new URL("http://127.0.0.1/api/native/session/adv-after-boom?after=0"), "/api/native/session/adv-after-boom");
      assert.equal(rsAfter.statusCode, 200);
      const afterBody = rsAfter.json();
      assert.equal(afterBody.blocks.length, 1);
      assert.ok(afterBody.blocks[0].tokens.length > 0, "withDeferredHighlight 抛错后 deferHighlightDepth 必须归零，绝不能导致后续高亮静默变空");
      fs.rmSync(boomFile, { force: true });
      fs.rmSync(okFile, { force: true });
    } finally {
      if (hadWsUi) fs.writeFileSync(wsUiBlocks, prevWsUi, "utf8");
      else fs.rmSync(wsUiBlocks, { force: true });
      _resetNativeForTest();
    }

    // 与全量未延迟沙箱逐块比对最终确认（session[0] 最新页）
    const rawP0 = await readSessionPage(sessions[0].file, { before: null, limit: 12 });
    const fullP0 = fullMod.itemsToBlocks(rawP0.items, { pageKey: "o" + rawP0.cursor, mergeProse: true, cwd: CFG.workspace, live: false });
    assert.deepEqual(plain(p0Latest.blocks), plain(fullP0.blocks.slice(fullP0.blocks.length - 24)));
  } finally {
    RUNS.delete(liveRun.id);
    RUNS.delete(liveRun2Kb.id);
    _resetNativeForTest();
    for (const s of sessions) fs.rmSync(s.file, { force: true });
  }
});

// ── C. integrity.mjs Single-Pass SHA-256 Torture ───────────────────────────
test("integrity.mjs checkSessionAsync({ withAnchor: true }) 单遍 SHA-256 极限压测：全边界等价、单次 open 与 16 路并发风暴", async () => {
  const createdFiles = [];
  const createdSids = [];
  const trackSid = (s) => { createdSids.push(s); return s; };
  const makeFile = (name, buf) => {
    const f = path.join(PROJ_DIR, name);
    fs.writeFileSync(f, buf);
    createdFiles.push(f);
    return f;
  };

  /** 用成对克隆会话（sidA 走合并单遍，sidB 走独立双调用）验证 100% 严格等价与单次 fs.promises.open */
  async function assertPairedParity(label, file, {
    setupSeal = null, // null | { flag?, contentBefore? }
    mutateAfterSeal = null,
    expectFlag,
    expectAnchorNull = false,
    expectOpens = 1,
  } = {}) {
    const sidMerged = trackSid(`adv-integ-m-${label}-${crypto.randomBytes(3).toString("hex")}`);
    const sidRef = trackSid(`adv-integ-r-${label}-${crypto.randomBytes(3).toString("hex")}`);

    if (setupSeal) {
      const fInit = setupSeal.fileForSeal ?? file;
      sealSession(sidMerged, fInit, setupSeal.sealOpts || {});
      sealSession(sidRef, fInit, setupSeal.sealOpts || {});
    }
    if (mutateAfterSeal) mutateAfterSeal();

    let mergedRes;
    await withFileOpenCounter(file || "__NONE__", async (getCount, reset) => {
      reset();
      mergedRes = await checkSessionAsync(sidMerged, file, { withAnchor: true });
      assert.equal(getCount(), expectOpens, `[${label}] 合并调用应恰好执行 ${expectOpens} 次 fs.promises.open，实际 ${getCount()}`);
    });

    const refFlag = await checkSessionAsync(sidRef, file);
    const refAnchor = await sessionAnchorAsync(file);

    assert.equal(mergedRes.flag, refFlag, `[${label}] flag 与独立 checkSessionAsync 不一致`);
    assert.deepEqual(mergedRes.anchor, refAnchor, `[${label}] anchor 与独立 sessionAnchorAsync 不一致`);
    if (expectFlag !== undefined) assert.equal(mergedRes.flag, expectFlag, `[${label}] expected flag=${expectFlag}`);
    if (expectAnchorNull) assert.equal(mergedRes.anchor, null, `[${label}] expected anchor=null`);
    else assert.ok(mergedRes.anchor && typeof mergedRes.anchor.hash === "string" && mergedRes.anchor.hash.length === 64);

    return mergedRes;
  }

  try {
    // 1. 0 字节文件（未封签 / 已封签干净 / 追加生长 / 截回 0 字节）
    const fEmpty = makeFile("integ-0b.jsonl", Buffer.alloc(0));
    const emptySha = crypto.createHash("sha256").update(Buffer.alloc(0)).digest("hex");
    const r0Unsealed = await assertPairedParity("0b-unsealed", fEmpty, { expectFlag: null });
    assert.deepEqual(r0Unsealed.anchor, { size: 0, hash: emptySha });
    await assertPairedParity("0b-sealed-clean", fEmpty, { setupSeal: {}, expectFlag: null });
    await assertPairedParity("0b-append-growth", fEmpty, {
      setupSeal: {},
      mutateAfterSeal: () => fs.writeFileSync(fEmpty, "x"),
      expectFlag: "edited",
    });
    await assertPairedParity("truncate-back-to-0b", fEmpty, {
      setupSeal: {},
      mutateAfterSeal: () => fs.truncateSync(fEmpty, 0),
      expectFlag: "edited",
    });

    // 2. 缺失文件（ENOENT）：未封签 / 已封签无 flag / 已封签带 flag
    const fMissing = path.join(PROJ_DIR, "integ-does-not-exist.jsonl");
    const fTmpForSeal = makeFile("integ-tmp-for-missing.jsonl", Buffer.from("seed\n"));
    await assertPairedParity("enoent-unsealed", fMissing, { expectFlag: null, expectAnchorNull: true, expectOpens: 1 });
    await assertPairedParity("enoent-sealed-clean", fMissing, {
      setupSeal: { fileForSeal: fTmpForSeal },
      expectFlag: null,
      expectAnchorNull: true,
      expectOpens: 1,
    });
    await assertPairedParity("enoent-sealed-imported", fMissing, {
      setupSeal: { fileForSeal: fTmpForSeal, sealOpts: { flag: "imported" } },
      expectFlag: "imported",
      expectAnchorNull: true,
      expectOpens: 1,
    });

    // 3. file = null / "" 以及 sid = "" / null
    await assertPairedParity("null-file-unsealed", null, { expectFlag: null, expectAnchorNull: true, expectOpens: 0 });
    await assertPairedParity("null-file-flagged", null, {
      setupSeal: { fileForSeal: fTmpForSeal, sealOpts: { flag: "imported" } },
      expectFlag: "imported",
      expectAnchorNull: true,
      expectOpens: 0,
    });
    assert.deepEqual(await checkSessionAsync("", fTmpForSeal, { withAnchor: true }), { flag: null, anchor: null });
    assert.deepEqual(await checkSessionAsync(null, fTmpForSeal, { withAnchor: true }), { flag: null, anchor: null });

    // 4. 多 MB 文件（~3.5 MiB 跨越 4 个 1 MiB 读取块）+ 原地单字节翻转（同尺寸！）+ 尾部追加 + 截断 1 字节
    const multiMbBuf = crypto.randomBytes(3 * 1024 * 1024 + 512 * 1024 + 13);
    const fMulti = makeFile("integ-multi-mb.bin", multiMbBuf);
    await assertPairedParity("multi-mb-clean", fMulti, { setupSeal: {}, expectFlag: null });

    // 同文件大小原地翻转中间 1 字节（检验绝不只看 size！）
    await assertPairedParity("multi-mb-inplace-1byte-flip-same-size", fMulti, {
      setupSeal: {},
      mutateAfterSeal: () => {
        const fd = fs.openSync(fMulti, "r+");
        try {
          const mid = 1_500_000;
          const b = Buffer.alloc(1);
          fs.readSync(fd, b, 0, 1, mid);
          b[0] ^= 0xff;
          fs.writeSync(fd, b, 0, 1, mid);
        } finally {
          fs.closeSync(fd);
        }
      },
      expectFlag: "edited",
    });

    // 仅追加增长
    await assertPairedParity("multi-mb-append-only", fMulti, {
      setupSeal: {},
      mutateAfterSeal: () => fs.appendFileSync(fMulti, Buffer.from("extra-tail-line\n")),
      expectFlag: "edited",
    });

    // 截断 1 字节
    await assertPairedParity("multi-mb-truncate-1byte", fMulti, {
      setupSeal: {},
      mutateAfterSeal: () => fs.truncateSync(fMulti, fs.statSync(fMulti).size - 1),
      expectFlag: "edited",
    });

    // 5. 非 UTF-8 二进制文件（全 0x00..0xFF 字节、孤立代理/非法 UTF-8 序列）
    const nonUtf8 = Buffer.alloc(1_500_000);
    for (let i = 0; i < nonUtf8.length; i++) nonUtf8[i] = (i * 131 + 17) & 0xff;
    const fBin = makeFile("integ-non-utf8.bin", nonUtf8);
    const binClean = await assertPairedParity("non-utf8-binary-clean", fBin, { setupSeal: {}, expectFlag: null });
    assert.equal(binClean.anchor.hash, crypto.createHash("sha256").update(nonUtf8).digest("hex"));

    // 6. 已有 flag ("imported" / "edited") 保持不丢失且仍单次 open 取最新 anchor
    await assertPairedParity("preexisting-flag-imported", fBin, {
      setupSeal: { sealOpts: { flag: "imported" } },
      expectFlag: "imported",
    });
    await assertPairedParity("preexisting-flag-edited-after-change", fBin, {
      setupSeal: { sealOpts: { flag: "edited" } },
      mutateAfterSeal: () => fs.appendFileSync(fBin, Buffer.from([0x00, 0xff])),
      expectFlag: "edited",
    });

    // 7. 16 路并发 checkSessionAsync({ withAnchor: true }) 同会话风暴（干净 / 首次检出篡改 / 已有 flag）
    const fStorm = makeFile("integ-16way-storm.bin", crypto.randomBytes(2 * 1024 * 1024 + 777));
    const sidStormClean = trackSid("adv-integ-storm-clean");
    const sidStormTamper = trackSid("adv-integ-storm-tamper");
    const sidStormFlagged = trackSid("adv-integ-storm-flagged");
    sealSession(sidStormClean, fStorm);
    sealSession(sidStormTamper, fStorm);
    sealSession(sidStormFlagged, fStorm, { flag: "imported" });

    // 7a: 干净会话 16 路并发 -> 恰好 16 次 open，全部返回 { flag: null, anchor }
    const expectedCleanAnchor = await sessionAnchorAsync(fStorm);
    await withFileOpenCounter(fStorm, async (getCount, reset) => {
      reset();
      const results = await Promise.all(
        Array.from({ length: 16 }, () => checkSessionAsync(sidStormClean, fStorm, { withAnchor: true }))
      );
      assert.equal(getCount(), 16, "16 路并发核验每路应恰好 open 1 次");
      for (const r of results) {
        assert.equal(r.flag, null);
        assert.deepEqual(r.anchor, expectedCleanAnchor);
      }
    });

    // 7b: 外部原地改写 1 字节后 16 路并发 -> 恰好 16 次 open，全部检出 edited + 新 anchor，且封签盘文件完好
    {
      const fd = fs.openSync(fStorm, "r+");
      try {
        const b = Buffer.alloc(1);
        fs.readSync(fd, b, 0, 1, 123456);
        b[0] ^= 0x5a;
        fs.writeSync(fd, b, 0, 1, 123456);
      } finally {
        fs.closeSync(fd);
      }
    }
    const expectedTamperedAnchor = await sessionAnchorAsync(fStorm);
    await withFileOpenCounter(fStorm, async (getCount, reset) => {
      reset();
      const results = await Promise.all(
        Array.from({ length: 16 }, () => checkSessionAsync(sidStormTamper, fStorm, { withAnchor: true }))
      );
      assert.equal(getCount(), 16, "篡改态 16 路并发核验每路应恰好 open 1 次");
      for (const r of results) {
        assert.equal(r.flag, "edited");
        assert.deepEqual(r.anchor, expectedTamperedAnchor);
      }
    });

    // 7c: 已有 imported 标记 16 路并发 -> 恰好 16 次 open，全部保留 imported + 新 anchor
    await withFileOpenCounter(fStorm, async (getCount, reset) => {
      reset();
      const results = await Promise.all(
        Array.from({ length: 16 }, () => checkSessionAsync(sidStormFlagged, fStorm, { withAnchor: true }))
      );
      assert.equal(getCount(), 16, "预标态 16 路并发核验每路应恰好 open 1 次");
      for (const r of results) {
        assert.equal(r.flag, "imported");
        assert.deepEqual(r.anchor, expectedTamperedAnchor);
      }
    });

    // 校验磁盘封签 JSON 未因并发写损坏
    const sealJson = JSON.parse(fs.readFileSync(path.join(CFG.home, "ccapp-session-seals.json"), "utf8"));
    assert.equal(sealJson[sidStormTamper]?.flag, "edited");
    assert.equal(sealJson[sidStormFlagged]?.flag, "imported");

    // 8. run.mjs 端到端闭环：checkSessionAsync({ withAnchor: true }) 产出的 anchor 作为 sealSessionAsync({ base })
    const fRoundTrip = makeFile("integ-roundtrip.jsonl", Buffer.from(uLine("u1", "turn1") + "\n"));
    const sidRt = trackSid("adv-integ-roundtrip");
    sealSession(sidRt, fRoundTrip);
    const pre1 = await checkSessionAsync(sidRt, fRoundTrip, { withAnchor: true });
    assert.equal(pre1.flag, null);
    // 模拟本轮正常只往后追加 -> sealSessionAsync(base=pre1.anchor) 保持干净
    fs.appendFileSync(fRoundTrip, aLine("a1", "reply1") + "\n");
    await sealSessionAsync(sidRt, fRoundTrip, { base: pre1.anchor });
    assert.equal(await checkSessionAsync(sidRt, fRoundTrip), null, "仅尾部追加后用单遍 anchor 封签必须保持干净");
    // 模拟运行期间篡改前缀字节 -> sealSessionAsync(base=pre2.anchor) 必须抓出 edited
    const pre2 = await checkSessionAsync(sidRt, fRoundTrip, { withAnchor: true });
    assert.equal(pre2.flag, null);
    const curBytes = fs.readFileSync(fRoundTrip);
    curBytes[0] = curBytes[0] ^ 0x01;
    fs.writeFileSync(fRoundTrip, Buffer.concat([curBytes, Buffer.from(aLine("a2", "reply2") + "\n")]));
    await sealSessionAsync(sidRt, fRoundTrip, { base: pre2.anchor });
    assert.equal(await checkSessionAsync(sidRt, fRoundTrip), "edited", "运行期间改写前缀必须被 base=anchor 检出 edited");
  } finally {
    for (const s of createdSids) forgetSeal(s);
    for (const f of createdFiles) fs.rmSync(f, { force: true });
  }
});

test("52 步长轮次自动回溯保留用户气泡，且历史 <think> 拆分为可折叠思考项", async () => {
  const f = path.join(PROJ_DIR, "long-turn-52steps-and-think.jsonl");
  const lines = [uLine("u_top", "帮我排查这个 52 步长任务")];
  for (let i = 0; i < 52; i++) {
    const id = `tu_${i}`;
    lines.push(JSON.stringify({
      type: "assistant",
      uuid: `a_tu_${i}`,
      message: { role: "assistant", model: "deepseek-v4", content: [{ type: "tool_use", id, name: "Bash", input: { command: `echo step_${i}` } }] },
    }));
    lines.push(JSON.stringify({
      type: "user",
      uuid: `u_tr_${i}`,
      message: { role: "user", content: [{ type: "tool_result", tool_use_id: id, content: `out_${i}` }] },
    }));
  }
  lines.push(aLine("a_final", "<think>内部推理过程</think>\n\n全部 52 步已完成", { ctx: 42000, model: "deepseek-v4" }));
  fs.writeFileSync(f, lines.join("\n") + "\n", "utf8");

  // 1) transcriptItems 拆分历史 <think>...</think>
  const parsedFinal = transcriptItems(JSON.parse(lines[lines.length - 1]));
  assert.equal(parsedFinal.length, 2);
  assert.equal(parsedFinal[0].role, "thinking");
  assert.equal(parsedFinal[0].text, "内部推理过程");
  assert.equal(parsedFinal[1].role, "assistant");
  assert.equal(parsedFinal[1].text, "全部 52 步已完成");

  // 2) buildNativeSessionPage 首屏加载必须自动往前多读并保留顶部用户消息气泡 + 折叠思考块
  const page = await buildNativeSessionPage(f, {
    id: "long-turn-52",
    title: "52 steps",
    cwd: CFG.workspace,
    blockBudget: 80,
    mergeProse: true,
  });
  const userPara = page.blocks.find((b) => b.role === "user" && b.type === "paragraph");
  assert.ok(userPara && userPara.text.includes("帮我排查这个 52 步长任务"), "首屏必须保留 52 步工具组上方的用户提问气泡");
  const tg = page.blocks.find((b) => b.type === "tool_group");
  assert.ok(tg && tg.items.length >= 52, `应包含全部 52 个步骤及思考项，实际 ${tg?.items?.length}`);
  assert.ok(tg.items.some((it) => it.kind === "thinking" && String(it.outputPreview || "").includes("内部推理过程")), "历史 <think> 应折叠进思考步骤");
  const finalPara = page.blocks.find((b) => b.role === "assistant" && b.type === "paragraph");
  assert.ok(finalPara && finalPara.text === "全部 52 步已完成", "正文不得残留 <think> 标签");

  // 3) P1 #4: 历史加载与实时 createThinkTagSplitter 保持同口径：支持 <thinking>/<thought> 且不误拆正文与代码块内的字面标签
  const multiText = [
    "  \n<think>第一步思考</think>",
    "<thinking>第二步思考</thinking>",
    "<thought>第三步思考</thought>\r\n\r\n",
    "正文提到 <think>literal</think> 与 <thought>keep</thought>\n```xml\n<thinking>code</thinking>\n```",
  ].join("\n");
  const parsedMulti = transcriptItems(JSON.parse(aLine("a_multi_think", multiText, { ctx: 43000, model: "deepseek-v4" })));
  assert.deepEqual(parsedMulti.map((x) => x.role), ["thinking", "thinking", "thinking", "assistant"]);
  assert.deepEqual(parsedMulti.slice(0, 3).map((x) => x.text), ["第一步思考", "第二步思考", "第三步思考"]);
  assert.equal(
    parsedMulti[3].text,
    "正文提到 <think>literal</think> 与 <thought>keep</thought>\n```xml\n<thinking>code</thinking>\n```",
  );
  const proseOnly = "先说正文\n<think>这不是思考块</think>\n```md\n<thought>fence</thought>\n```";
  const parsedProse = transcriptItems(JSON.parse(aLine("a_prose_tag", proseOnly, { ctx: 44000, model: "deepseek-v4" })));
  assert.equal(parsedProse.length, 1);
  assert.equal(parsedProse[0].role, "assistant");
  assert.equal(parsedProse[0].text, proseOnly);
});
