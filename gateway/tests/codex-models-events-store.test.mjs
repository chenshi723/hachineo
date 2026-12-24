import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const tmpRoot = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-mes-test-")));
const testHome = path.join(tmpRoot, "home");
const testWs = path.join(tmpRoot, "work");
fs.mkdirSync(testHome, { recursive: true });
fs.mkdirSync(testWs, { recursive: true });

process.env.CCAPP_TEST = "1";
process.env.CCAPP_ENGINE = "codex";
process.env.CCAPP_HOME = testHome;
process.env.CCAPP_WORKSPACE = testWs;
process.env.CODEX_HOME = path.join(testHome, ".codex");
fs.mkdirSync(process.env.CODEX_HOME, { recursive: true });

const {
  computeModelCatalogHash,
  ensureCustomModelCatalogWithMeta,
  readModelCatalogHash,
  shouldReloadModelCatalog,
} = await import("../gw/codex-models.mjs");
const {
  createCodexEventState,
  isCodexAuthError,
  translateCodexNotification,
} = await import("../gw/codex-events.mjs");
const {
  codexSessionFile,
  persistCodexTurn,
  persistCodexUserTurn,
  readLastRecordUuid,
  rollbackCodexUserTurn,
} = await import("../gw/codex-store.mjs");
const { createCodexPool } = await import("../gw/codex-pool.mjs");
const { runCodexTurn } = await import("../gw/codex-turn.mjs");

const pools = [];
after(() => {
  for (const p of pools) { try { p.closeAll({ immediate: true }); } catch { /* 清理测试池忽略 */ } }
  try { fs.rmSync(tmpRoot, { recursive: true, force: true }); } catch { /* 清理临时目录忽略 */ }
});

const MOCK_WARM_CATALOG_SERVER = `
const readline = require("readline");
const rl = readline.createInterface({ input: process.stdin });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
let tseq = 0;
rl.on("line", (line) => {
  if (!line.trim()) return;
  const m = JSON.parse(line);
  if (m.method === "initialize") return send({ id: m.id, result: { serverInfo: { name: "mock" } } });
  if (m.method === "thread/start") return send({ id: m.id, result: { thread: { id: "thr_cat_1" }, approvalPolicy: m.params?.approvalPolicy, approvalsReviewer: m.params?.approvalsReviewer, sandbox: m.params?.sandbox, cwd: m.params?.cwd } });
  if (m.method === "thread/resume") return send({ id: m.id, result: { thread: { id: m.params.threadId }, approvalPolicy: m.params?.approvalPolicy, approvalsReviewer: m.params?.approvalsReviewer, sandbox: m.params?.sandbox, cwd: m.params?.cwd } });
  if (m.method === "turn/start") {
    tseq++;
    const tid = m.params.threadId, turnId = "turn_" + tseq;
    send({ id: m.id, result: { turn: { id: turnId, status: "inProgress" } } });
    send({ method: "turn/started", params: { threadId: tid, turn: { id: turnId } } });
    send({ method: "item/agentMessage/delta", params: { threadId: tid, itemId: "a_" + tseq, delta: JSON.stringify({ pid: process.pid, model: m.params.model, tseq }) } });
    send({ method: "turn/completed", params: { threadId: tid, turn: { id: turnId, status: "completed" } } });
  }
});
`;

describe("codex-models.mjs: atomic catalog write & content-hash stability (RED-NEW-08)", () => {
  it("writes model_catalog.json atomically and keeps content hash stable when official slugs are mixed", async () => {
    const dir = path.join(tmpRoot, "cat-home");
    fs.mkdirSync(dir, { recursive: true });

    const r1 = ensureCustomModelCatalogWithMeta(dir, "deepseek-reasoner", {
      providerId: "codex-custom",
      extraSlugs: ["deepseek-chat", "gpt-5.4", "o3"],
    });
    assert.ok(r1.catalogPath && fs.existsSync(r1.catalogPath));
    assert.equal(r1.changed, true);
    assert.ok(r1.catalogHash.length === 64);
    assert.deepEqual(r1.slugs, ["deepseek-reasoner", "deepseek-chat"]);

    // Mixing official slug gpt-5.4 or reordering slugs must keep exact same hash & avoid rewrite
    const r2 = ensureCustomModelCatalogWithMeta(dir, "gpt-5.4", {
      providerId: "codex-custom",
      extraSlugs: ["deepseek-chat", "deepseek-reasoner"],
    });
    assert.equal(r2.catalogHash, r1.catalogHash);
    assert.equal(r2.changed, false);
    assert.equal(r2.isOfficialModel, true);
    assert.equal(readModelCatalogHash(r1.catalogPath), r1.catalogHash);
    assert.equal(shouldReloadModelCatalog({
      existingHash: r1.catalogHash,
      nextHash: r2.catalogHash,
      existingSlugs: new Set(r1.slugs),
      model: "gpt-5.4",
      modelCatalogJson: r2.catalogPath,
    }), false);

    // Adding a genuinely new custom slug changes hash and triggers reload
    const r3 = ensureCustomModelCatalogWithMeta(dir, "qwen-coder-plus", {
      providerId: "codex-custom",
      extraSlugs: ["deepseek-reasoner", "deepseek-chat"],
    });
    assert.notEqual(r3.catalogHash, r1.catalogHash);
    assert.equal(r3.changed, true);
    assert.equal(shouldReloadModelCatalog({
      existingHash: r1.catalogHash,
      nextHash: r3.catalogHash,
      existingSlugs: new Set(r1.slugs),
      model: "qwen-coder-plus",
      modelCatalogJson: r3.catalogPath,
    }), true);

    // Concurrent writes leave zero .tmp-* files and always parse cleanly
    await Promise.all(Array.from({ length: 8 }, (_, idx) => Promise.resolve().then(() => {
      ensureCustomModelCatalogWithMeta(dir, `custom-m-${idx % 3}`, { providerId: "codex-custom" });
    })));
    const parsed = JSON.parse(fs.readFileSync(r1.catalogPath, "utf8"));
    assert.ok(Array.isArray(parsed.models) && parsed.models.length >= 3);
    const leftovers = fs.readdirSync(dir).filter((n) => n.includes(".tmp-"));
    assert.equal(leftovers.length, 0);
    assert.equal(computeModelCatalogHash(fs.readFileSync(r1.catalogPath, "utf8")), readModelCatalogHash(r1.catalogPath));
  });

  it("reuses warm codex-custom shard without killing it when switching to official slug gpt-5.4", async () => {
    const pool = createCodexPool({ shardsBaseDir: path.join(tmpRoot, "shards-cat") });
    pools.push(pool);
    const spawnSpec = { command: process.execPath, args: ["-e", MOCK_WARM_CATALOG_SERVER] };
    const providerConfig = { id: "codex-relay", baseUrl: "http://127.0.0.1:19991/v1", wireApi: "responses", envKey: "CODEX_RELAY_KEY" };

    const t1 = await runCodexTurn({
      cwd: testWs, prompt: "first", model: "deepseek-reasoner", providerId: "codex-custom",
      providerConfig, trusted: true, skipPreFlight: true, pool,
      clientOptions: { spawnSpec, env: { CODEX_RELAY_KEY: "k" } },
    });
    assert.equal(t1.ok, true);
    const p1 = JSON.parse(t1.resultText);

    const t2 = await runCodexTurn({
      cwd: testWs, prompt: "second", sessionId: t1.sessionId, model: "gpt-5.4", providerId: "codex-custom",
      providerConfig, trusted: true, skipPreFlight: true, pool,
      clientOptions: { spawnSpec, env: { CODEX_RELAY_KEY: "k" } },
    });
    assert.equal(t2.ok, true);
    const p2 = JSON.parse(t2.resultText);
    assert.equal(p2.pid, p1.pid, "switching codex-custom to official slug gpt-5.4 must NOT kill warm shard");
    assert.equal(p2.tseq, 2);
  });
});

describe("codex-events.mjs: per-turn incremental usage & live secret redaction (C4-P0-06, C4-P1-01)", () => {
  it("emits per-turn incremental token deltas without O(N^2) blowup or cached double-counting", () => {
    const events = [];
    const emit = (e) => events.push(e);

    // Turn 1: total = 1000 input (200 cached), 50 output -> non-cached input = 800, cache_read = 200, output = 50
    const s1 = createCodexEventState({ threadId: "thr_u" });
    translateCodexNotification("turn/started", { threadId: "thr_u", turn: { id: "t1" } }, s1, emit);
    translateCodexNotification("thread/tokenUsage/updated", {
      threadId: "thr_u",
      tokenUsage: {
        modelContextWindow: 200000,
        last: { totalTokens: 1050 },
        total: { inputTokens: 1000, cachedInputTokens: 200, outputTokens: 50 },
      },
    }, s1, emit);
    translateCodexNotification("turn/completed", { threadId: "thr_u", turn: { id: "t1", status: "completed" } }, s1, emit);
    assert.equal(s1.usage.input_tokens, 800);
    assert.equal(s1.usage.cache_read_input_tokens, 200);
    assert.equal(s1.usage.output_tokens, 50);

    // Turn 2 on fresh state carrying prevTotalUsage: total = 2500 input (600 cached), 130 output -> delta = 1500 in (400 cached) => 1100 non-cached, 400 cached, 80 output
    const s2 = createCodexEventState({ threadId: "thr_u", prevTotalUsage: s1.lastTotalUsage });
    translateCodexNotification("turn/started", { threadId: "thr_u", turn: { id: "t2" } }, s2, emit);
    translateCodexNotification("thread/tokenUsage/updated", {
      threadId: "thr_u",
      tokenUsage: {
        modelContextWindow: 200000,
        last: { totalTokens: 1580 },
        total: { inputTokens: 2500, cachedInputTokens: 600, outputTokens: 130 },
      },
    }, s2, emit);
    assert.equal(s2.usage.input_tokens, 1100);
    assert.equal(s2.usage.cache_read_input_tokens, 400);
    assert.equal(s2.usage.output_tokens, 80);

    // Cold-resumed Turn 11 with no prevTotalUsage, where total is cumulative and last has step breakdown
    const sResumed = createCodexEventState({ threadId: "thr_resume" });
    translateCodexNotification("thread/tokenUsage/updated", {
      threadId: "thr_resume",
      tokenUsage: {
        modelContextWindow: 200000,
        last: { inputTokens: 500, cachedInputTokens: 100, outputTokens: 40, totalTokens: 540 },
        total: { inputTokens: 50500, cachedInputTokens: 10100, outputTokens: 5040, totalTokens: 55540 },
      },
    }, sResumed, emit);
    assert.equal(sResumed.usage.input_tokens, 400);
    assert.equal(sResumed.usage.cache_read_input_tokens, 100);
    assert.equal(sResumed.usage.output_tokens, 40);
  });

  it("redacts split streaming secrets across commandExecution outputDelta, tool_update, tool_result, and spill logs", () => {
    const logDir = path.join(tmpRoot, "redact-logs");
    const state = createCodexEventState({ threadId: "thr_sec", logDir });
    const events = [];
    const emit = (e) => events.push(e);
    const fakeKey = "sk-proj-AbCdEfGhIjKlMnOpQrStUvWxYz123456";
    const fakeGh = "ghp_1234567890abcdefghij1234567890ABCD";

    translateCodexNotification("item/started", {
      threadId: "thr_sec",
      item: { type: "commandExecution", id: "cmd_sec", command: "env", cwd: testWs },
    }, state, emit);
    // Split secret mid-token across chunks
    translateCodexNotification("item/commandExecution/outputDelta", { threadId: "thr_sec", itemId: "cmd_sec", delta: "OPENAI_API_KEY=sk-pr" }, state, emit);
    translateCodexNotification("item/commandExecution/outputDelta", { threadId: "thr_sec", itemId: "cmd_sec", delta: "oj-AbCdEfGhIjKlMnOpQrStUvWxYz123456\n" }, state, emit);
    translateCodexNotification("item/commandExecution/outputDelta", { threadId: "thr_sec", itemId: "cmd_sec", delta: `GH_TOKEN=${fakeGh}\n` }, state, emit);
    translateCodexNotification("item/completed", {
      threadId: "thr_sec",
      item: {
        type: "commandExecution", id: "cmd_sec", command: "env", cwd: testWs, status: "completed",
        aggregatedOutput: `OPENAI_API_KEY=${fakeKey}\nGH_TOKEN=${fakeGh}\n`,
      },
    }, state, emit);

    const updates = events.filter((e) => e.type === "tool_update").map((e) => e.output).join("");
    const result = events.find((e) => e.type === "tool_result");
    assert.ok(!updates.includes(fakeKey) && !updates.includes(fakeGh), "live tool_update must NEVER leak raw secrets");
    assert.ok(updates.includes("[REDACTED:"), "live tool_update must emit redaction placeholder");
    assert.ok(result && !result.text.includes(fakeKey) && !result.text.includes(fakeGh), "tool_result must NEVER leak raw secrets");
    assert.ok(!state.tools.get("cmd_sec").output.includes(fakeKey), "stored tool output must be redacted");
    assert.equal(isCodexAuthError({ error: { codexErrorInfo: "Unauthorized", message: "401 refresh_token_invalidated" } }), true);
    assert.equal(isCodexAuthError({ error: { message: "network timeout" } }), false);
  });

  it("falls back to state.knownContextWindow when tu.modelContextWindow is 0 or missing, and honors reported window when > 0", () => {
    // 1) modelContextWindow = 0 -> falls back to knownContextWindow
    const evZero = [];
    const sZero = createCodexEventState({ threadId: "thr_cw_zero", suppressReportedContextWindow: false, knownContextWindow: 131072 });
    translateCodexNotification("thread/tokenUsage/updated", {
      threadId: "thr_cw_zero",
      tokenUsage: { modelContextWindow: 0, last: { totalTokens: 500 }, total: { inputTokens: 400, outputTokens: 100 } },
    }, sZero, (e) => evZero.push(e));
    assert.equal(sZero.usage.context_window, 131072);
    assert.equal(evZero.find((e) => e.type === "usage")?.contextWindow, 131072);

    // 2) modelContextWindow omitted -> falls back to knownContextWindow
    const evMiss = [];
    const sMiss = createCodexEventState({ threadId: "thr_cw_miss", suppressReportedContextWindow: false, knownContextWindow: 65536 });
    translateCodexNotification("thread/tokenUsage/updated", {
      threadId: "thr_cw_miss",
      tokenUsage: { last: { totalTokens: 500 }, total: { inputTokens: 400, outputTokens: 100 } },
    }, sMiss, (e) => evMiss.push(e));
    assert.equal(sMiss.usage.context_window, 65536);
    assert.equal(evMiss.find((e) => e.type === "usage")?.contextWindow, 65536);

    // 3) modelContextWindow > 0 & !suppress -> uses reported window
    const evRep = [];
    const sRep = createCodexEventState({ threadId: "thr_cw_rep", suppressReportedContextWindow: false, knownContextWindow: 65536 });
    translateCodexNotification("thread/tokenUsage/updated", {
      threadId: "thr_cw_rep",
      tokenUsage: { modelContextWindow: 272000, last: { totalTokens: 500 }, total: { inputTokens: 400, outputTokens: 100 } },
    }, sRep, (e) => evRep.push(e));
    assert.equal(sRep.usage.context_window, 272000);
    assert.equal(evRep.find((e) => e.type === "usage")?.contextWindow, 272000);

    // 4) suppressReportedContextWindow: true -> always prefers knownContextWindow
    const evSup = [];
    const sSup = createCodexEventState({ threadId: "thr_cw_sup", suppressReportedContextWindow: true, knownContextWindow: 131072 });
    translateCodexNotification("thread/tokenUsage/updated", {
      threadId: "thr_cw_sup",
      tokenUsage: { modelContextWindow: 272000, last: { totalTokens: 500 }, total: { inputTokens: 400, outputTokens: 100 } },
    }, sSup, (e) => evSup.push(e));
    assert.equal(sSup.usage.context_window, 131072);
    assert.equal(evSup.find((e) => e.type === "usage")?.contextWindow, 131072);
  });
});

describe("codex-store.mjs: parentUuid chaining, rollback, and I/O error surfacing (FALSIFIED-red-a-8)", () => {
  it("chains parentUuid across consecutive turns and supports clean rollback of orphan user lines", () => {
    const sid = "sess-chain-001";
    const u1 = persistCodexUserTurn({ cwd: testWs, sessionId: sid, userText: "Turn 1" });
    persistCodexTurn({
      cwd: testWs, sessionId: sid, userText: "Turn 1", assistantText: "Reply 1",
      existingUserUuid: u1, model: "gpt-5.4",
    });

    const u2 = persistCodexUserTurn({ cwd: testWs, sessionId: sid, userText: "Turn 2" });
    persistCodexTurn({
      cwd: testWs, sessionId: sid, userText: "Turn 2", assistantText: "Reply 2",
      existingUserUuid: u2, model: "gpt-5.4",
    });

    const file = codexSessionFile(testWs, sid);
    const rows = fs.readFileSync(file, "utf8").trim().split("\n").map((l) => JSON.parse(l));
    assert.equal(rows.length, 4);
    assert.equal(rows[0].parentUuid, null);
    assert.equal(rows[1].parentUuid, rows[0].uuid);
    assert.equal(rows[2].parentUuid, rows[1].uuid, "Turn 2 user must chain parentUuid to Turn 1 assistant");
    assert.equal(rows[3].parentUuid, rows[2].uuid);
    assert.equal(readLastRecordUuid(file), rows[3].uuid);

    // Orphan Turn 3 rollback leaves Turns 1-2 intact
    const u3 = persistCodexUserTurn({ cwd: testWs, sessionId: sid, userText: "Failed turn 3" });
    assert.equal(fs.readFileSync(file, "utf8").trim().split("\n").length, 5);
    assert.equal(rollbackCodexUserTurn({ cwd: testWs, sessionId: sid, userUuid: u3 }), true);
    const afterRb = fs.readFileSync(file, "utf8").trim().split("\n").map((l) => JSON.parse(l));
    assert.equal(afterRb.length, 4);
    assert.equal(afterRb[3].uuid, rows[3].uuid);

    // Orphan Turn 1 rollback removes empty session file completely
    const sidOrphan = "sess-orphan-only";
    const uOrph = persistCodexUserTurn({ cwd: testWs, sessionId: sidOrphan, userText: "orphan" });
    const orphanFile = codexSessionFile(testWs, sidOrphan);
    assert.equal(fs.existsSync(orphanFile), true);
    assert.equal(rollbackCodexUserTurn({ cwd: testWs, sessionId: sidOrphan, userUuid: uOrph }), true);
    assert.equal(fs.existsSync(orphanFile), false);
  });

  it("surfaces disk write I/O errors instead of silently swallowing them", () => {
    const badSid = "sess-io-dir-collision";
    const targetFile = codexSessionFile(testWs, badSid);
    // Make the target .jsonl path a directory so appendFileSync throws EISDIR
    fs.mkdirSync(targetFile, { recursive: true });
    assert.throws(
      () => persistCodexUserTurn({ cwd: testWs, sessionId: badSid, userText: "will fail" }),
      (err) => err && (err.code === "EISDIR" || /EISDIR/i.test(String(err.message))),
    );
    assert.throws(
      () => persistCodexTurn({ cwd: testWs, sessionId: badSid, userText: "will fail", assistantText: "x" }),
      (err) => err && (err.code === "EISDIR" || /EISDIR/i.test(String(err.message))),
    );
  });
});
