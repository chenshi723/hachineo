// R-63 回归：usage-jsonl.mjs 统一纯行解析与分块边界，agy-usage.mjs / usage.mjs 共享解析口径，
// 保持同步清空与异步采集外壳分离，覆盖分片、滑窗、超长行、迟到、截断与跨日场景。
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { scanJsModule } from "../../scripts/gw-lint.mjs";
import {
  buildClaudeTurn,
  createClaudeJsonlCollector,
  createClaudeTurnCollector,
  normAgyModel,
  parseBrainBatchTsMs,
  parseBrainTranscriptLine,
  parseClaudeJsonlLine,
  parseClaudeSubagentLine,
  readClaudeJsonlAsync,
  readClaudeJsonlSync,
  readLinesChunkedAsync,
  readLinesChunkedSync,
  sanitizeEnvelopeParent,
} from "../gw/usage-jsonl.mjs";
import { matchRecordedSteps } from "../gw/agy-usage.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "..", "gw");
const GW_URL = new URL("../gw/", import.meta.url).href;

function runIsolated(script) {
  const home = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "r63-usage-jsonl-")));
  const runtimeEnv = Object.fromEntries(Object.entries(process.env).filter(([k]) => /^(?:LD_|ANDROID_|TERMUX_)/.test(k)));
  const env = {
    ...runtimeEnv,
    HOME: home,
    CCAPP_HOME: home,
    CCAPP_TEST: "1",
    CCAPP_TMP: home,
    TMPDIR: home,
    TZ: "UTC",
    CCAPP_WORKSPACE: path.join(home, "workspace"),
    CCAPP_RUNTIME: path.join(home, "runtime"),
  };
  fs.mkdirSync(env.CCAPP_WORKSPACE, { recursive: true });
  try {
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
      cwd: home,
      env,
      encoding: "utf8",
      timeout: 25_000,
    });
    assert.ifError(r.error);
    assert.equal(r.status, 0, r.stderr || r.stdout || String(r.signal));
    return r.stdout.trim();
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
}

test("1. 分层与打包边界：usage-jsonl.mjs 为纯叶模块，usage/agy-usage 共用解析且无反向依赖", () => {
  const jsonlLex = scanJsModule(fs.readFileSync(path.join(GW_DIR, "usage-jsonl.mjs"), "utf8"));
  const jsonlSpecs = [...jsonlLex.staticImportLines.keys(), ...jsonlLex.dynamicImports.map((d) => d.specifier || d.expr)];
  assert.equal(jsonlLex.dynamicImports.length, 0, "usage-jsonl.mjs 不得包含动态 import()");
  assert.equal(jsonlSpecs.some((s) => String(s).startsWith(".")), false, "usage-jsonl.mjs 不得依赖任何其他 gw 模块");

  const agyLex = scanJsModule(fs.readFileSync(path.join(GW_DIR, "agy-usage.mjs"), "utf8"));
  const agySpecs = [...agyLex.staticImportLines.keys()];
  assert.equal(agySpecs.includes("./usage-jsonl.mjs"), true, "agy-usage.mjs 应使用共享 ./usage-jsonl.mjs");

  const usageLex = scanJsModule(fs.readFileSync(path.join(GW_DIR, "usage.mjs"), "utf8"));
  const usageSpecs = [...usageLex.staticImportLines.keys()];
  assert.equal(usageSpecs.includes("./usage-jsonl.mjs"), true, "usage.mjs 应使用共享 ./usage-jsonl.mjs");
  assert.equal(usageLex.dynamicImports.length, 0, "usage.mjs 不应再在补算循环中动态 import(node:readline)");

  // 核查 gateway/gw/ 无 .md 文件
  const mdFiles = fs.readdirSync(GW_DIR).filter((n) => n.endsWith(".md"));
  assert.deepEqual(mdFiles, [], "gateway/gw/ 严禁出现 .md 文件");
});

test("2. 纯行解析与去重顺序：同 id 按首次顺序留最后值，input+cache_creation 合并，子代理保留 isSidechain", () => {
  assert.equal(normAgyModel("gemini-4-neon-tiered-xhigh"), "gemini-4-neon");
  assert.equal(normAgyModel(""), "antigravity");

  const cutoff = Date.parse("2026-12-08T00:00:00.000Z");
  const col = createClaudeJsonlCollector({ cutoff, collectOldKeys: true });

  const lines = [
    // pre-cutoff user (无 uuid，按 ts:lineNo 建键)
    JSON.stringify({ type: "user", timestamp: "2026-12-07T23:55:00.000Z", message: { role: "user", content: "q1" } }),
    // sidechain 主会话必须忽略
    JSON.stringify({ type: "assistant", isSidechain: true, uuid: "sc1", timestamp: "2026-12-07T23:56:00.000Z", message: { id: "m-sc", model: "gemini-4-neon-high", usage: { input_tokens: 99, output_tokens: 9 } } }),
    // synthetic 必须忽略
    JSON.stringify({ type: "assistant", uuid: "syn1", timestamp: "2026-12-07T23:56:30.000Z", message: { id: "m-syn", model: "<synthetic>", usage: { input_tokens: 99, output_tokens: 9 } } }),
    // m1 首次流式分片（较早值）
    JSON.stringify({ type: "assistant", uuid: "a1a", timestamp: "2026-12-07T23:57:00.000Z", message: { id: "m1", model: "claude-opus-5-5-high", content: [{ type: "tool_use", id: "tl-1" }], usage: { input_tokens: 100, cache_creation_input_tokens: 25, cache_read_input_tokens: 40, output_tokens: 5 } } }),
    // m2 使用 uuid 兜底（无 message.id）且跨日落入 cutoff 后：turns 必须收集，但 oldKeys 不收
    JSON.stringify({ type: "assistant", uuid: "u-m2", timestamp: "2026-12-08T00:05:00.000Z", message: { model: "gemini-4-hydrogen-tiered-low", usage: { input_tokens: 50, cache_creation_input_tokens: 10, cache_read_input_tokens: 20, output_tokens: 15 } } }),
    // m1 迟到最终分片：保持 m1 在 m2 之前，但覆盖为最终值
    JSON.stringify({ type: "assistant", uuid: "a1b", timestamp: "2026-12-07T23:57:30.000Z", message: { id: "m1", model: "claude-opus-5-5-high", usage: { input_tokens: 100, cache_creation_input_tokens: 25, cache_read_input_tokens: 40, output_tokens: 80 } } }),
    // 截断坏 JSON 必须静默跳过
    '{"type":"assistant","timestamp":"2026-12-08T00:06:00.000Z","message":{"id":"broken"',
  ];
  for (const l of lines) col.onLine(l, 0, false);
  const res = col.result();

  assert.deepEqual(res.turns.map((t) => t.id), ["m1", "u-m2"], "同 id 更新必须保持首次出现顺序");
  assert.deepEqual(res.turns[0], {
    id: "m1",
    tsMs: Date.parse("2026-12-07T23:57:30.000Z"),
    model: "claude-opus-5-5",
    in: 125,
    cache: 40,
    out: 80,
  });
  assert.deepEqual(res.turns[1], {
    id: "u-m2",
    tsMs: Date.parse("2026-12-08T00:05:00.000Z"),
    model: "gemini-4-hydrogen",
    in: 60,
    cache: 20,
    out: 15,
  });
  assert.ok(res.oldKeys.includes(`u:${Date.parse("2026-12-07T23:55:00.000Z")}:1`));
  assert.ok(res.oldKeys.includes("a:m1"));
  assert.ok(res.oldKeys.includes("tl:tl-1"));
  assert.equal(res.oldKeys.includes("a:u-m2"), false, "cutoff 之后记录不得写入 oldKeys");

  // 子代理行：isSidechain=true 仍解析，且使用同一 buildClaudeTurn 口径
  const sub = parseClaudeSubagentLine(JSON.stringify({
    type: "assistant",
    isSidechain: true,
    timestamp: "2026-12-08T00:01:00.000Z",
    sessionId: "main-1",
    message: {
      id: "sub-msg-1",
      model: "gemini-3.8-flash-medium",
      usage: { input_tokens: 30, cache_creation_input_tokens: 5, cache_read_input_tokens: 12, output_tokens: 7 },
    },
  }));
  assert.ok(sub);
  assert.deepEqual(sub.turn, buildClaudeTurn("sub-msg-1", Date.parse("2026-12-08T00:01:00.000Z"), "gemini-3.8-flash-medium", {
    input_tokens: 30, cache_creation_input_tokens: 5, cache_read_input_tokens: 12, output_tokens: 7,
  }));
  assert.equal(parseClaudeJsonlLine(JSON.stringify({ type: "user", isMeta: true, timestamp: "2026-12-08T00:00:00Z", message: { role: "user", content: "meta" } }), 1), null);
  assert.equal(createClaudeTurnCollector().add(null), false);
});

test("3. 超长行跳过、活文件半行等待与历史 EOF 同步/异步外壳等价", async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "r63-chunk-"));
  try {
    const f = path.join(dir, "sample.jsonl");
    const l1 = JSON.stringify({ type: "user", uuid: "u1", timestamp: "2026-12-07T23:59:00.000Z", message: { role: "user", content: "first" } });
    // 超过测试上限 maxSingleLine=256 的超长行（跨多个 readChunk=64）
    const oversized = JSON.stringify({ type: "assistant", uuid: "big", timestamp: "2026-12-07T23:59:10.000Z", message: { id: "m-big", model: "gemini-4-neon", content: "X".repeat(320), usage: { input_tokens: 1, output_tokens: 1 } } });
    const l3 = JSON.stringify({ type: "assistant", uuid: "a3", timestamp: "2026-12-08T00:01:00.000Z", message: { id: "m3", model: "gemini-4-neon-high", usage: { input_tokens: 70, cache_read_input_tokens: 10, output_tokens: 20 } } });
    const halfTail = JSON.stringify({ type: "assistant", uuid: "a4", timestamp: "2026-12-08T00:02:00.000Z", message: { id: "m4", model: "gemini-4-neon-low", usage: { input_tokens: 40, cache_read_input_tokens: 0, output_tokens: 5 } } });

    // CRLF + 超长行 + 无末尾换行尾行
    fs.writeFileSync(f, `${l1}\r\n${oversized}\n${l3}\n${halfTail}`);
    const st = fs.lstatSync(f);

    // A) 活文件模式（includeTrailingEof: false）：保留半行未消费，同步与异步结果完全一致
    const liveSyncLines = [];
    const liveSyncPos = readLinesChunkedSync(f, st, 0, (line, off, skipped) => liveSyncLines.push({ line, off, skipped }), {
      includeTrailingEof: false, readChunk: 64, maxSingleLine: 256,
    });
    const liveAsyncLines = [];
    const liveAsyncPos = await readLinesChunkedAsync(f, st, 0, (line, off, skipped) => liveAsyncLines.push({ line, off, skipped }), {
      includeTrailingEof: false, readChunk: 64, maxSingleLine: 256,
    });
    assert.equal(liveSyncPos, liveAsyncPos);
    assert.deepEqual(liveSyncLines, liveAsyncLines);
    assert.equal(liveSyncLines.length, 3, "活文件应读出 l1 + skipped(oversized) + l3，并把无换行尾行留到下次");
    assert.equal(liveSyncLines[1].skipped, true);
    assert.equal(liveSyncLines[1].line, null);
    assert.equal(liveSyncLines[2].line, l3);
    assert.equal(liveSyncPos, Buffer.byteLength(`${l1}\r\n${oversized}\n${l3}\n`), "游标必须停在半行起点");

    // 补上末尾换行（模拟迟到写完）后从 liveSyncPos 增量续读，精确拿到 m4
    fs.appendFileSync(f, "\n");
    const st2 = fs.lstatSync(f);
    const lateLines = [];
    const endPos = readLinesChunkedSync(f, st2, liveSyncPos, (line, off, skipped) => lateLines.push({ line, off, skipped }), {
      includeTrailingEof: false, readChunk: 64, maxSingleLine: 256,
    });
    assert.equal(endPos, st2.size);
    assert.equal(lateLines.length, 1);
    assert.equal(lateLines[0].line, halfTail);

    // B) 历史 EOF 模式：readClaudeJsonlSync（同步清空用）绝不返回 Promise，且与异步版逐项相等
    fs.writeFileSync(f, `${l1}\r\n${oversized}\n${l3}\n${halfTail}`);
    const syncParsed = readClaudeJsonlSync(f, {
      cutoff: Date.parse("2026-12-08T00:01:30.000Z"),
      collectOldKeys: true,
      readChunk: 64,
      maxSingleLine: 256,
    });
    assert.equal(typeof syncParsed?.then, "undefined", "readClaudeJsonlSync 必须保持同步返回");
    const asyncParsed = await readClaudeJsonlAsync(f, {
      cutoff: Date.parse("2026-12-08T00:01:30.000Z"),
      collectOldKeys: true,
      readChunk: 64,
      maxSingleLine: 256,
    });
    assert.deepEqual(syncParsed, asyncParsed);
    assert.deepEqual(syncParsed.turns.map((t) => t.id), ["m3", "m4"]);
    assert.ok(syncParsed.oldKeys.includes("u:u1"));
    assert.ok(syncParsed.oldKeys.includes("a:m3"));
    assert.equal(syncParsed.oldKeys.includes("a:m4"), false);

    // C) Brain 纯行解析 + 滑窗边界复核
    const meta = { refs: [], firstTs: 0, firstType: null, hasUser: false, envelopeParent: null, lastModel: "" };
    const step = parseBrainTranscriptLine(
      JSON.stringify({ type: "PLANNER_RESPONSE", step_index: 2, created_at: "2026-12-08T00:01:00.000Z", model: "gemini-4-neon-xhigh", input_tokens: 70, cache_read_tokens: 10, output_tokens: 20 }),
      128,
      "11111111-1111-4111-8111-111111111111",
      meta,
      st2,
    );
    assert.equal(step.model, "gemini-4-neon");
    assert.equal(step.stepKey, 2);
    const matched = matchRecordedSteps([step], [syncParsed.turns[0]]);
    assert.deepEqual(matched.matches.map((m) => m.stepKeys), [[2]]);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("4. 端到端回归：迟到补全、截断重写、跨日分桶与同步清空后重补零双算", () => {
  const sid = crypto.randomUUID();
  const out = runIsolated(`
    import assert from "node:assert/strict";
    import fs from "node:fs";
    import path from "node:path";
    import { Readable } from "node:stream";
    const { CFG } = await import(${JSON.stringify(GW_URL + "config.mjs")});
    const U = await import(${JSON.stringify(GW_URL + "usage.mjs")});
    const A = await import(${JSON.stringify(GW_URL + "agy-usage.mjs")});
    (await import(${JSON.stringify(GW_URL + "engine-agy-adapter.mjs")})).bindAgyEnginePorts();
    const J = await import(${JSON.stringify(GW_URL + "usage-jsonl.mjs")});
    const L = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});
    (await import(${JSON.stringify(GW_URL + "engine-agy-adapter.mjs")})).bindAgyEnginePorts();

    assert.strictEqual(A.normAgyModel, J.normAgyModel, "agy-usage.mjs 应向下再导出同一 normAgyModel");
    assert.strictEqual(A.readClaudeJsonlSync, J.readClaudeJsonlSync, "agy-usage.mjs 应向下再导出同一 readClaudeJsonlSync");

    const sid = ${JSON.stringify(sid)};
    const tDay1 = "2026-12-07T23:55:00.000Z";
    const tDay2 = "2026-12-08T00:05:00.000Z";
    const qDay1 = String(L.usageQuarter(Date.parse(tDay1)));
    const qDay2 = String(L.usageQuarter(Date.parse(tDay2)));
    assert.notEqual(qDay1, qDay2, "跨日时间戳必须落入不同刻钟桶");

    // 写入跨日 Claude JSONL（含同 message.id 迟到终值 + 截断尾行 + 子代理 token）
    const pdir = path.join(CFG.home, ".claude", "projects", "-ws");
    fs.mkdirSync(pdir, { recursive: true });
    fs.writeFileSync(path.join(pdir, sid + ".jsonl"), [
      JSON.stringify({ type: "user", uuid: "u-d1", sessionId: sid, timestamp: tDay1, message: { role: "user", content: "day1 prompt" } }),
      JSON.stringify({ type: "assistant", uuid: "a-d1-part", sessionId: sid, timestamp: tDay1, message: { id: "m-d1", role: "assistant", model: "gemini-4-neon-high", usage: { input_tokens: 100, cache_creation_input_tokens: 20, cache_read_input_tokens: 30, output_tokens: 10 }, content: [] } }),
      JSON.stringify({ type: "assistant", uuid: "a-d1-final", sessionId: sid, timestamp: tDay1, message: { id: "m-d1", role: "assistant", model: "gemini-4-neon-high", usage: { input_tokens: 100, cache_creation_input_tokens: 20, cache_read_input_tokens: 30, output_tokens: 50 }, content: [{ type: "tool_use", id: "tl-d1" }] } }),
      JSON.stringify({ type: "user", uuid: "u-d2", sessionId: sid, timestamp: tDay2, message: { role: "user", content: "day2 prompt" } }),
      JSON.stringify({ type: "assistant", uuid: "a-d2", sessionId: sid, timestamp: tDay2, message: { id: "m-d2", role: "assistant", model: "claude-opus-5-5-xhigh", usage: { input_tokens: 200, cache_read_input_tokens: 50, output_tokens: 40 }, content: [] } }),
      '{"type":"assistant","timestamp":"2026-12-08T00:06:00.000Z","message":{"id":"trunc"',
    ].join("\\n") + "\\n");

    const subDir = path.join(pdir, sid, "subagents");
    fs.mkdirSync(subDir, { recursive: true });
    fs.writeFileSync(path.join(subDir, "agent-1.jsonl"), JSON.stringify({
      type: "assistant", isSidechain: true, sessionId: sid, timestamp: tDay2,
      message: { id: "sub-d2", role: "assistant", model: "gemini-3.8-flash-low", usage: { input_tokens: 40, cache_read_input_tokens: 10, output_tokens: 5 } },
    }) + "\\n");

    // 写入 Brain transcript：包含跨日步骤 + 初始半行（迟到）
    const bDir = path.join(CFG.home, ".gemini", "antigravity-cli", "brain", sid, ".system_generated", "logs");
    fs.mkdirSync(bDir, { recursive: true });
    const bFile = path.join(bDir, "transcript.jsonl");
    const step0 = JSON.stringify({ type: "PLANNER_RESPONSE", step_index: 0, created_at: tDay1, model: "gemini-4-neon-high", input_tokens: 120, cache_read_tokens: 30, output_tokens: 50 });
    const step1Full = JSON.stringify({ type: "PLANNER_RESPONSE", step_index: 1, created_at: tDay2, model: "claude-opus-5-5-xhigh", input_tokens: 200, cache_read_tokens: 50, output_tokens: 40 });
    fs.writeFileSync(bFile, step0 + "\\n" + step1Full.slice(0, 48));

    const api = async (suffix, body) => {
      const url = new URL("/api/usage" + suffix, "http://localhost");
      const req = Object.assign(Readable.from(body ? [Buffer.from(JSON.stringify(body))] : []), { method: body ? "POST" : "GET" });
      let code = 0, data = null;
      await U.routeUsage(req, { writeHead(c) { code = c; }, end(s) { data = JSON.parse(String(s || "{}")); } }, url, url.pathname);
      return { status: code, data };
    };

    // 1) 首次实时扫描：只拿到 step0，step1 半行等待
    const s1 = await A.scanAgyBrain({ focusConvs: [sid] });
    assert.equal(s1.addedUsageSteps, 1);

    // 2) 迟到写完 step1：补扫精确拿到 step1，跨日落入 qDay2
    fs.appendFileSync(bFile, step1Full.slice(48) + "\\n");
    const s2 = await A.scanAgyBrain({ focusConvs: [sid] });
    assert.equal(s2.addedUsageSteps, 1);

    // 3) 截断重写 Brain transcript（文件变小）：仅留 step0，offset 归零但不双算 step0
    fs.writeFileSync(bFile, step0 + "\\n");
    const s3 = await A.scanAgyBrain({ focusConvs: [sid] });
    assert.equal(s3.addedUsageSteps, 0);
    // 恢复完整两步后测试同步清空 -> 重补
    fs.writeFileSync(bFile, step0 + "\\n" + step1Full + "\\n");
    const cRes = await api("/clear", { all: true });
    assert.equal(cRes.status, 200);
    const imp = await api("/import", {});
    assert.equal(imp.status, 200);
    assert.equal(imp.data.ok, true);

    const diskU = JSON.parse(fs.readFileSync(path.join(CFG.home, "ccapp-usage.json"), "utf8"));
    const diskB = JSON.parse(fs.readFileSync(path.join(CFG.home, "ccapp-billing.json"), "utf8"));
    // qDay1: m=1, t=1, tl=1, i=120+30=150, o=50, c=30
    assert.equal(diskU.quarters[qDay1].m, 1);
    assert.equal(diskU.quarters[qDay1].tl, 1);
    assert.equal(diskU.quarters[qDay1].i, 150);
    assert.equal(diskU.quarters[qDay1].o, 50);
    assert.equal(diskU.quarters[qDay1].c, 30);
    // qDay2: main step1 (i=250, o=40, c=50) + subagent (i=50, o=5, c=10) => i=300, o=45, c=60
    assert.equal(diskU.quarters[qDay2].m, 1);
    assert.equal(diskU.quarters[qDay2].i, 300);
    assert.equal(diskU.quarters[qDay2].o, 45);
    assert.equal(diskU.quarters[qDay2].c, 60);
    // BILL 跨越两个小时且清空后重补绝不翻倍
    assert.equal(diskB.antigravity.tok.length, 2);
    assert.deepEqual(diskB.antigravity.tok[0].slice(1), [120, 50, 30]);
    assert.deepEqual(diskB.antigravity.tok[1].slice(1), [200, 40, 50]);
    console.log(JSON.stringify({ ok: true }));
  `);
  assert.equal(JSON.parse(out).ok, true);
});

test("5. envelopeParent 防污染与备份丢状态冷启零翻倍回归", () => {
  const mainDel = crypto.randomUUID();
  const sub1 = crypto.randomUUID();
  const sub2 = crypto.randomUUID();
  const mainAlive = crypto.randomUUID();
  const aliveSub = crypto.randomUUID();
  const oaiConv = crypto.randomUUID();

  // A) 单元验证：主会话收到 sender=system 或子代理 UUID 回报绝不写脏 envelopeParent；子代理第 1 行信封正常识别
  const mainMeta = { refs: [], firstTs: 0, firstType: null, hasUser: false, envelopeParent: null, lastModel: "" };
  const fakeSt = { birthtimeMs: Date.parse("2026-12-15T01:00:00Z"), mtimeMs: Date.parse("2026-12-15T01:00:00Z") };
  parseBrainTranscriptLine(JSON.stringify({ type: "USER_INPUT", step_index: 0, created_at: "2026-12-15T01:00:00Z", content: "hi" }), 0, mainDel, mainMeta, fakeSt);
  parseBrainTranscriptLine(JSON.stringify({ type: "SYSTEM_MESSAGE", step_index: 2, created_at: "2026-12-15T01:01:00Z", content: "[Message] sender=system background done" }), 120, mainDel, mainMeta, fakeSt);
  assert.equal(mainMeta.envelopeParent, null, "主会话收到 sender=system 绝不得写入 envelopeParent");
  parseBrainTranscriptLine(JSON.stringify({ type: "SYSTEM_MESSAGE", step_index: 3, created_at: "2026-12-15T01:02:00Z", content: `[Message] sender=${sub1} child reply` }), 240, mainDel, mainMeta, fakeSt);
  assert.equal(mainMeta.envelopeParent, null, "主会话收到子代理回报绝不得反向指向子代理");

  const subMeta = { refs: [], firstTs: 0, firstType: null, hasUser: false, envelopeParent: null, lastModel: "" };
  parseBrainTranscriptLine(JSON.stringify({ type: "SYSTEM_MESSAGE", step_index: 0, created_at: "2026-12-15T01:00:10Z", content: "bootstrap notice" }), 0, sub1, subMeta, fakeSt);
  parseBrainTranscriptLine(JSON.stringify({ type: "SYSTEM_MESSAGE", step_index: 1, created_at: "2026-12-15T01:00:11Z", content: `[Message] sender=${mainDel} task` }), 100, sub1, subMeta, fakeSt);
  assert.equal(subMeta.envelopeParent, mainDel.toLowerCase(), "子代理第 1 行信封应正确识别父会话 UUID");

  assert.equal(sanitizeEnvelopeParent("system", mainDel, "SYSTEM_MESSAGE", false), null);
  assert.equal(sanitizeEnvelopeParent(sub1, mainDel, "USER_INPUT", true), null);
  assert.equal(sanitizeEnvelopeParent(mainDel, sub1, "SYSTEM_MESSAGE", false), mainDel.toLowerCase());
  const sampleTs = Date.parse("2026-12-14T01:59:19.000Z");
  assert.equal(parseBrainBatchTsMs(`${sampleTs.toString(36)}-a1b2c3d4e5f6`), sampleTs);
  assert.equal(parseBrainBatchTsMs("invalid-batch"), 0);

  // B) 端到端验证：带 lastBrainBatchId 的账本丢失 .cache/ccapp-agy-usage-state.json 后冷启引导零翻倍、零子代理泄漏、零错账，且新步照常入账
  const out = runIsolated(`
    import assert from "node:assert/strict";
    import fs from "node:fs";
    import path from "node:path";
    const home = process.env.CCAPP_HOME;

    const mainDel = ${JSON.stringify(mainDel)};
    const sub1 = ${JSON.stringify(sub1)};
    const sub2 = ${JSON.stringify(sub2)};
    const mainAlive = ${JSON.stringify(mainAlive)};
    const aliveSub = ${JSON.stringify(aliveSub)};
    const oaiConv = ${JSON.stringify(oaiConv)};

    const tOld = "2026-12-13T10:00:00.000Z";
    const tSub1 = "2026-12-13T10:00:10.000Z";
    const tSub2 = "2026-12-13T10:00:20.000Z";
    const tOai = "2026-12-13T11:00:00.000Z";
    const tBatch = Date.parse("2026-12-14T01:59:00.000Z");
    const tNew = "2026-12-14T03:00:00.000Z";
    const batchId = tBatch.toString(36) + "-abcdef012345";

    const qOld = String(Math.floor(Date.parse(tOld) / 900e3));
    const qOai = String(Math.floor(Date.parse(tOai) / 900e3));
    const qNew = String(Math.floor(Date.parse(tNew) / 900e3));
    const hOld = Math.floor(Date.parse(tOld) / 3600e3) * 3600e3;
    const hOai = Math.floor(Date.parse(tOai) / 3600e3) * 3600e3;

    // 先写好预置账本与转录本，再加载模块（模拟备份恢复后冷启动）
    fs.writeFileSync(path.join(home, "ccapp-usage.json"), JSON.stringify({
      v: 2, since: Date.parse("2026-12-01T00:00:00Z"), imported: Date.parse("2026-12-01T00:00:00Z"),
      off: false, hours: {}, lastBrainBatchId: batchId,
      quarters: {
        [qOld]: {
          m: 2, t: 2, tl: 5, i: 1500, o: 150, c: 300,
          s: [mainDel, mainAlive], md: { "gemini-4-neon": 2 },
          mt: { "gemini-4-neon": 1650 },
          st: { [mainDel]: 1100, [mainAlive]: 550 },
        },
        [qOai]: {
          m: 1, t: 1, tl: 0, i: 600, o: 40, c: 256,
          s: [oaiConv], md: { "gpt-6.3-astra": 1 },
          mt: { "gpt-6.3-astra": 640 },
          st: { [oaiConv]: 640 },
        },
      },
    }));
    fs.writeFileSync(path.join(home, "ccapp-billing.json"), JSON.stringify({
      antigravity: { since: Date.parse("2026-12-01T00:00:00Z"), spends: [], spentOld: 0, tok: [[hOld, 1200, 150, 300]], tokOld: { in: 0, out: 0, cache: 0 } },
      openai: { since: Date.parse("2026-12-13T00:00:00Z"), spends: [], spentOld: 0, tok: [[hOai, 344, 40, 256]], tokOld: { in: 0, out: 0, cache: 0 } },
      __meta: { lastBrainBatchId: batchId },
    }));

    // 仅 mainAlive 还留在 ~/.claude/projects；mainDel 与 oaiConv 已删
    const pdir = path.join(home, ".claude", "projects", "-ws");
    fs.mkdirSync(pdir, { recursive: true });
    fs.writeFileSync(path.join(pdir, mainAlive + ".jsonl"), JSON.stringify({
      type: "assistant", uuid: "a1", sessionId: mainAlive, timestamp: tOld,
      message: { id: "m-alive", role: "assistant", model: "gemini-4-neon", usage: { input_tokens: 200, cache_read_input_tokens: 50, output_tokens: 25 }, content: [] },
    }) + "\\n");

    const writeBrain = (cid, rows) => {
      const d = path.join(home, ".gemini", "antigravity-cli", "brain", cid, ".system_generated", "logs");
      fs.mkdirSync(d, { recursive: true });
      fs.writeFileSync(path.join(d, "transcript.jsonl"), rows.map((x) => JSON.stringify(x)).join("\\n") + "\\n");
    };
    // mainDel：收到过 sender=system 与子代理回报 sender=sub1
    writeBrain(mainDel, [
      { type: "USER_INPUT", step_index: 0, created_at: tOld, content: "run task" },
      { type: "SYSTEM_MESSAGE", step_index: 1, created_at: tOld, content: "[Message] sender=system notice" },
      { type: "SYSTEM_MESSAGE", step_index: 2, created_at: tSub1, content: "[Message] sender=" + sub1 + " done" },
      { type: "PLANNER_RESPONSE", step_index: 3, created_at: tOld, model: "gemini-4-neon-xhigh", input_tokens: 400, cache_read_tokens: 100, output_tokens: 50 },
    ]);
    // 两层子代理：sub1 -> mainDel，sub2 -> sub1（第 1 行信封）
    writeBrain(sub1, [
      { type: "SYSTEM_MESSAGE", step_index: 0, created_at: tSub1, content: "[Message] sender=" + mainDel + " sub1" },
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: tSub1, model: "gemini-4-neon-xhigh", input_tokens: 250, cache_read_tokens: 50, output_tokens: 25 },
    ]);
    writeBrain(sub2, [
      { type: "SYSTEM_MESSAGE", step_index: 0, created_at: tSub2, content: "init" },
      { type: "SYSTEM_MESSAGE", step_index: 1, created_at: tSub2, content: "[Message] sender=" + sub1 + " sub2" },
      { type: "PLANNER_RESPONSE", step_index: 2, created_at: tSub2, model: "gemini-4-neon-xhigh", input_tokens: 150, cache_read_tokens: 50, output_tokens: 25 },
    ]);
    // mainAlive + aliveSub（其中 mainAlive 还有 1 步晚于 batchId 的新步骤）
    writeBrain(mainAlive, [
      { type: "USER_INPUT", step_index: 0, created_at: tOld, content: "alive" },
      { type: "SYSTEM_MESSAGE", step_index: 1, created_at: tSub1, content: "[Message] sender=" + aliveSub + " ok" },
      { type: "PLANNER_RESPONSE", step_index: 2, created_at: tOld, model: "gemini-4-neon-xhigh", input_tokens: 200, cache_read_tokens: 50, output_tokens: 25 },
      { type: "PLANNER_RESPONSE", step_index: 3, created_at: tNew, model: "gemini-4-neon-xhigh", input_tokens: 80, cache_read_tokens: 20, output_tokens: 10 },
    ]);
    writeBrain(aliveSub, [
      { type: "SYSTEM_MESSAGE", step_index: 0, created_at: tSub1, content: "[Message] sender=" + mainAlive + " child" },
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: tSub1, model: "gemini-4-neon-xhigh", input_tokens: 200, cache_read_tokens: 50, output_tokens: 25 },
    ]);
    // oaiConv：已删的 OpenAI 兼容会话，brain 里是 gemini-3.1-pro 占位名
    writeBrain(oaiConv, [
      { type: "USER_INPUT", step_index: 0, created_at: tOai, content: "oai" },
      { type: "SYSTEM_MESSAGE", step_index: 1, created_at: tOai, content: "[Message] sender=system ping" },
      { type: "PLANNER_RESPONSE", step_index: 2, created_at: tOai, model: "gemini-3.1-pro-low", input_tokens: 344, cache_read_tokens: 256, output_tokens: 40 },
    ]);

    const { CFG } = await import(${JSON.stringify(GW_URL + "config.mjs")});
    const A = await import(${JSON.stringify(GW_URL + "agy-usage.mjs")});
    (await import(${JSON.stringify(GW_URL + "engine-agy-adapter.mjs")})).bindAgyEnginePorts();

    await A.scanAgyBrain();
    const u = JSON.parse(fs.readFileSync(path.join(CFG.home, "ccapp-usage.json"), "utf8"));
    const b = JSON.parse(fs.readFileSync(path.join(CFG.home, "ccapp-billing.json"), "utf8"));
    const s = JSON.parse(fs.readFileSync(path.join(CFG.home, ".cache", "ccapp-agy-usage-state.json"), "utf8"));

    // 历史刻钟零翻倍、零子代理泄漏、零 gemini-3.1-pro 错账
    assert.equal(u.quarters[qOld].i, 1500);
    assert.equal(u.quarters[qOld].o, 150);
    assert.equal(u.quarters[qOld].st[mainDel], 1100);
    assert.equal(u.quarters[qOld].st[mainAlive], 550);
    assert.equal(u.quarters[qOld].st[sub1], undefined);
    assert.equal(u.quarters[qOld].st[sub2], undefined);
    assert.equal(u.quarters[qOld].st[aliveSub], undefined);
    assert.equal(u.quarters[qOai].i, 600);
    assert.equal(u.quarters[qOai].mt["gemini-3.1-pro"], undefined);
    assert.equal(u.quarters[qOai].mt["gpt-6.3-astra"], 640);
    // 晚于 batchId 的新步骤照常入账
    assert.equal(u.quarters[qNew].i, 100);
    assert.equal(u.quarters[qNew].o, 10);
    assert.equal(u.quarters[qNew].st[mainAlive], 110);
    // billing 历史不翻倍，仅新增 tNew 的 antigravity 一步
    assert.deepEqual(b.antigravity.tok[0].slice(1), [1200, 150, 300]);
    assert.deepEqual(b.antigravity.tok[1].slice(1), [80, 10, 20]);
    assert.deepEqual(b.openai.tok[0].slice(1), [344, 40, 256]);
    // state 中主会话 envelopeParent 保持干净为 null
    assert.equal(s.convs[mainDel].envelopeParent, null);
    assert.equal(s.convs[mainAlive].envelopeParent, null);
    assert.equal(s.convs[oaiConv].envelopeParent, null);
    assert.equal(s.convs[sub1].envelopeParent, mainDel.toLowerCase());
    assert.equal(s.convs[sub2].envelopeParent, sub1.toLowerCase());
    console.log(JSON.stringify({ ok: true }));
  `);
  assert.equal(JSON.parse(out).ok, true);
});
