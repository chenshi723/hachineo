// codex-compact-usage.test.mjs —— Codex 上下文压缩用量归零根因与全链路回归测试（14 项强制场景）
// 覆盖：
//   1. A → B → C（上游 0.178/0.179 真实重算顺序）：估算 post=3200、~ 文案、落盘回读一致、下一轮真实用量清除估算
//   2. A → C → B（后置重算标估算；后置显式真实用量覆盖前置候选并清除估算）
//   3. A → C（无 B）：post=null、usageSource="unknown"、contextCleared+contextUnknown、绝不泄漏 150000
//   4. B → C（无 A，item/started 后直接重算）：post=3200、estimated=true
//   5. A → C → thread/compacted → B 与 A → B → C → thread/compacted（旧通知兼容且零重复完成事件）
//   6. 错 threadId 隔离（绝不串线程采信 B/C）
//   7. 同 itemId 跨 turnId 隔离与切轮清候选
//   8. 取消（AbortSignal / turn/completed interrupted）：严禁提交候选与落盘
//   9. 失败（turn/completed failed / non-retryable error）：严禁提交候选，严禁回退 prePhaseTokens 或累计 total
//  10. 缺分项旧快照 / 非零 cached 或 reasoning / null 或字符串 "0" / 仅累计 total：均不误判为重算或上下文
//  11. item/started 前陈旧重放 B & 并发多活跃压缩条目归属不清：均保未知（post=null）
//  12. 连续两次压缩（估算→估算、估算→未知绝不复用前一次 3200、单轮双压缩）
//  13. 轮内引擎自动压缩（codex-events + codex-turn + native 活页/SSE 透传、零计费污染、后续真回复覆盖）+ 网关 autocompact / idle 触发
//  14. 网关四态全链路一致（全新空会话 / 压缩后未知 / 压缩后估算 / 真实用量）及历史翻页隔离
import { describe, it, after, beforeEach } from "node:test";
import assert from "node:assert/strict";
import { EventEmitter } from "node:events";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1") {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-cmp-usage-test-")));
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(ownTmp, "home");
  process.env.CCAPP_WORKSPACE = path.join(ownTmp, "work");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}

const HERE = path.dirname(fileURLToPath(import.meta.url));
const UI_BLOCKS_SRC = fs.readFileSync(path.join(HERE, "..", "gw", "ui-blocks.js"), "utf8");

const { CFG } = await import("../gw/config.mjs");
const { runCodexCompactOnClient } = await import("../gw/codex-compact.mjs");
const { createCodexEventState, translateCodexNotification } = await import("../gw/codex-events.mjs");
const { createCodexPool } = await import("../gw/codex-pool.mjs");
const { runCodexTurn } = await import("../gw/codex-turn.mjs");
const {
  codexSessionFile,
  persistCodexCompactRecord,
  persistCodexTurn,
  persistCodexUserTurn,
} = await import("../gw/codex-store.mjs");
const { CODEX_ENGINE_PORTS } = await import("../gw/engine-codex-adapter.mjs");
const { bindEnginePorts } = await import("../gw/engine-port.mjs");
const { onPublish, publish } = await import("../gw/bus.mjs");
const { QUEUE, abortRun } = await import("../gw/queue.mjs");
const { RUNS } = await import("../gw/runs.mjs");
const { startRun } = await import("../gw/run.mjs");
const { clearIncomplete } = await import("../gw/incomplete.mjs");
const { latestContextTokens, latestTailMeta, readSessionPage } = await import("../gw/transcript.mjs");
const {
  buildNativeSessionPage,
  highlightCode,
  loadUiBlocksSandbox,
  routeNative,
} = await import("../gw/native.mjs");

// ── 夹具构造 ──
const USAGE_A = {
  last: { totalTokens: 150000, inputTokens: 149300, outputTokens: 700, cachedInputTokens: 0, reasoningOutputTokens: 0 },
  total: { totalTokens: 220000, inputTokens: 210000, outputTokens: 10000, cachedInputTokens: 0, reasoningOutputTokens: 0 },
};

const makeRecomputeB = (tok = 3200, totalTok = 220000) => ({
  last: { totalTokens: tok, inputTokens: 0, outputTokens: 0, cachedInputTokens: 0, reasoningOutputTokens: 0 },
  total: { totalTokens: totalTok, inputTokens: 210000, outputTokens: 10000, cachedInputTokens: 0, reasoningOutputTokens: 0 },
});

function makeFakeAsyncClient({ onCompact = null } = {}) {
  const notifListeners = new Set();
  const exitListeners = new Set();
  const client = {
    closed: false,
    isAlive: () => !client.closed,
    get notifCount() { return notifListeners.size; },
    addNotificationListener(fn) {
      notifListeners.add(fn);
      return () => { notifListeners.delete(fn); };
    },
    onExit(fn) {
      exitListeners.add(fn);
      return () => { exitListeners.delete(fn); };
    },
    emitNotif(method, params = {}) {
      for (const fn of [...notifListeners]) fn(method, params, { method, params });
    },
    async threadCompact(params) {
      if (typeof onCompact === "function") return await onCompact(params, client);
      return {};
    },
    async turnInterrupt() { return { ok: true }; },
  };
  return client;
}

function rebindPorts(ports) {
  bindEnginePorts(null);
  if (ports) bindEnginePorts(ports);
}

function renderLiveCompactNote(ev) {
  const uiMod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
  const st = uiMod.createLiveTurnState("r_cmp_ui", "thr_ui_cmp");
  uiMod.reduceLiveEvent(st, { type: "run_start", runId: "r_cmp_ui", sessionId: "thr_ui_cmp" });
  const patches = uiMod.reduceLiveEvent(st, ev);
  let lastText = "";
  for (const p of patches) {
    if (p.type === "patch_blocks" && Array.isArray(p.blocks)) {
      for (const b of p.blocks) if (b.type === "note") lastText = b.text;
    }
    if (p.type === "update_block" && p.patch?.text) lastText = p.patch.text;
  }
  return lastText;
}

async function callNativeSessionRoute(sid) {
  let status = 0;
  let body = "";
  const req = { method: "GET", headers: {} };
  const res = {
    writeHead(code) { status = code; },
    end(chunk) { body += String(chunk || ""); },
  };
  const u = new URL(`http://127.0.0.1/api/native/session/${encodeURIComponent(sid)}`);
  await routeNative(req, res, u, u.pathname);
  return { status, json: body ? JSON.parse(body) : null };
}

function readJsonlRecords(file) {
  return fs.readFileSync(file, "utf8").trim().split("\n").filter(Boolean).map((l) => JSON.parse(l));
}

function cleanupFiles(files, sids = []) {
  for (const s of sids) clearIncomplete(s);
  for (const f of files) {
    try { fs.rmSync(f, { force: true }); } catch { /* 清理测试文件忽略 */ }
  }
}

after(() => {
  bindEnginePorts(null);
  QUEUE.length = 0;
  RUNS.clear();
  if (ownTmp) {
    try { fs.rmSync(ownTmp, { recursive: true, force: true }); } catch { /* 清理临时目录忽略 */ }
  }
});

describe("Codex 上下文压缩用量归零根因与 14 项全链路回归", () => {
  beforeEach(() => {
    QUEUE.length = 0;
    RUNS.clear();
  });

  it("1. A → B → C（上游 0.178/0.179 顺序）：提取估算 3200、~ 文案、落盘回读一致，下一轮真实用量清除估算", async () => {
    const sid = `cmp_s1_abc_${Date.now()}`;
    const file = codexSessionFile(CFG.workspace, sid);
    const events = [];
    const offBus = onPublish((ev) => events.push(ev));
    try {
      persistCodexTurn({
        cwd: CFG.workspace, sessionId: sid, userText: "请先分析日志", assistantText: "分析完毕。",
        model: "gpt-5.4", usage: { input_tokens: 149300, output_tokens: 700, context_tokens: 150000 },
      });

      let compactRes = null;
      rebindPorts({
        ...CODEX_ENGINE_PORTS,
        pool: {
          ...CODEX_ENGINE_PORTS.pool,
          compactThread: async (opts) => {
            const client = makeFakeAsyncClient({
              onCompact: () => {
                setTimeout(() => {
                  client.emitNotif("turn/started", { threadId: opts.sessionId, turn: { id: "t_s1" } });
                  client.emitNotif("item/started", { threadId: opts.sessionId, turnId: "t_s1", item: { id: "c1", type: "contextCompaction" } });
                  client.emitNotif("thread/tokenUsage/updated", { threadId: opts.sessionId, turnId: "t_s1", tokenUsage: USAGE_A });
                  client.emitNotif("thread/tokenUsage/updated", { threadId: opts.sessionId, turnId: "t_s1", tokenUsage: makeRecomputeB(3200) });
                  client.emitNotif("item/completed", { threadId: opts.sessionId, turnId: "t_s1", item: { id: "c1", type: "contextCompaction" } });
                  client.emitNotif("turn/completed", { threadId: opts.sessionId, turn: { id: "t_s1", status: "completed" } });
                }, 10);
                return {};
              },
            });
            compactRes = await CODEX_ENGINE_PORTS.pool.compactThread({ ...opts, client });
            return compactRes;
          },
        },
      });

      await startRun({ id: `r_${sid}`, message: "/compact", sessionId: sid, cwd: CFG.workspace, at: Date.now() });

      assert.equal(compactRes?.ok, true);
      assert.equal(compactRes?.post, 3200, "A→B→C 必须提取重算估算值 3200，绝不可返回 null");
      assert.equal(compactRes?.estimated, true, "重算估算值必须标记 estimated=true");
      assert.equal(compactRes?.usageSource, "estimated");

      const evCmp = events.find((e) => e.type === "compacted" && e.runId === `r_${sid}`);
      assert.ok(evCmp, "必须发出 compacted 事件");
      assert.equal(evCmp.pre, 150000);
      assert.equal(evCmp.post, 3200);
      assert.equal(evCmp.estimated, true, "compacted 事件必须透传 estimated=true");

      assert.equal(renderLiveCompactNote(evCmp), "上下文已压缩：150,000 → ~3,200 tokens");
      assert.equal(renderLiveCompactNote({ type: "compacted", post: 3200, estimated: true }), "上下文已压缩：~3,200 tokens");

      // JSONL 落盘与回读一致
      const recs = readJsonlRecords(file);
      const boundary = recs.findLast((r) => r.type === "system" && r.subtype === "compact_boundary");
      const notice = recs.findLast((r) => r.isCompactNotice === true);
      assert.equal(boundary?.compactMetadata?.postTokens, 3200);
      assert.equal(boundary?.compactMetadata?.estimated, true);
      assert.equal(boundary?.compactMetadata?.usageSource, "estimated");
      assert.equal(notice?.message?.content?.[0]?.text, "上下文已压缩：150,000 → ~3,200 tokens");

      const tail = await latestTailMeta(file);
      assert.equal(tail.contextTokens, 3200);
      assert.equal(tail.contextEstimated, true);
      assert.equal(tail.contextUnknown, false);

      const page = await buildNativeSessionPage(file, { id: sid, title: "s1", cwd: CFG.workspace, blockBudget: 40 });
      assert.equal(page.contextTokens, 3200);
      assert.equal(page.contextEstimated, true);
      assert.equal(Object.hasOwn(page, "contextCleared"), false);
      assert.equal(Object.hasOwn(page, "contextUnknown"), false);

      // 下一轮真实消息用量（3500）自动清除估算标记
      persistCodexTurn({
        cwd: CFG.workspace, sessionId: sid, userText: "继续", assistantText: "好的。",
        model: "gpt-5.4", usage: { input_tokens: 3300, output_tokens: 200, context_tokens: 3500 },
      });
      const pageAfterNext = await buildNativeSessionPage(file, { id: sid, title: "s1", cwd: CFG.workspace, blockBudget: 40 });
      assert.equal(pageAfterNext.contextTokens, 3500);
      assert.equal(Object.hasOwn(pageAfterNext, "contextEstimated"), false, "下一轮真实用量到达后必须清除 contextEstimated");
      assert.equal(Object.hasOwn(pageAfterNext, "contextUnknown"), false);
    } finally {
      offBus();
      rebindPorts(null);
      cleanupFiles([file], [sid]);
    }
  });

  it("2. A → C → B（后置重算标估算；后置显式真实用量覆盖前置候选并清除估算）", async () => {
    // 2a. A → C → B(零分项重算)
    const cEst = makeFakeAsyncClient({
      onCompact: () => {
        setTimeout(() => {
          cEst.emitNotif("turn/started", { threadId: "thr_s2a", turn: { id: "t2a" } });
          cEst.emitNotif("item/started", { threadId: "thr_s2a", turnId: "t2a", item: { id: "c1", type: "contextCompaction" } });
          cEst.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s2a", turnId: "t2a", tokenUsage: USAGE_A });
          cEst.emitNotif("item/completed", { threadId: "thr_s2a", turnId: "t2a", item: { id: "c1", type: "contextCompaction" } });
          cEst.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s2a", turnId: "t2a", tokenUsage: makeRecomputeB(3200) });
          cEst.emitNotif("turn/completed", { threadId: "thr_s2a", turn: { id: "t2a", status: "completed" } });
        }, 10);
        return {};
      },
    });
    const rEst = await runCodexCompactOnClient({ client: cEst, threadId: "thr_s2a", timeoutMs: 2000 });
    assert.equal(rEst.ok, true);
    assert.equal(rEst.post, 3200);
    assert.equal(rEst.estimated, true, "后置到达的零分项重算同样必须标识 estimated=true");
    assert.equal(rEst.usageSource, "estimated");

    // 2b. A → B(3200 估算候选) → C → 显式后置真实用量(4100) 覆盖候选
    const cOver = makeFakeAsyncClient({
      onCompact: () => {
        setTimeout(() => {
          cOver.emitNotif("turn/started", { threadId: "thr_s2b", turn: { id: "t2b" } });
          cOver.emitNotif("item/started", { threadId: "thr_s2b", turnId: "t2b", item: { id: "c1", type: "contextCompaction" } });
          cOver.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s2b", turnId: "t2b", tokenUsage: USAGE_A });
          cOver.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s2b", turnId: "t2b", tokenUsage: makeRecomputeB(3200) });
          cOver.emitNotif("item/completed", { threadId: "thr_s2b", turnId: "t2b", item: { id: "c1", type: "contextCompaction" } });
          cOver.emitNotif("thread/tokenUsage/updated", {
            threadId: "thr_s2b", turnId: "t2b",
            tokenUsage: { last: { totalTokens: 4100, inputTokens: 3700, outputTokens: 400 } },
          });
          cOver.emitNotif("turn/completed", { threadId: "thr_s2b", turn: { id: "t2b", status: "completed" } });
        }, 10);
        return {};
      },
    });
    const rOver = await runCodexCompactOnClient({ client: cOver, threadId: "thr_s2b", timeoutMs: 2000 });
    assert.equal(rOver.ok, true);
    assert.equal(rOver.post, 4100, "显式后置用量必须优先覆盖前置候选");
    assert.equal(rOver.estimated, false, "非零分项的显式后置用量应清除估算标志");
    assert.equal(rOver.usageSource, "actual");
  });

  it("3. A → C（无 B）：post=null、usageSource=unknown、落盘与回读标记 contextUnknown+contextCleared 绝不泄漏旧值", async () => {
    const sid = `cmp_s3_ac_${Date.now()}`;
    const file = codexSessionFile(CFG.workspace, sid);
    try {
      persistCodexTurn({
        cwd: CFG.workspace, sessionId: sid, userText: "长上下文", assistantText: "已处理。",
        model: "gpt-5.4", usage: { input_tokens: 149300, output_tokens: 700, context_tokens: 150000 },
      });
      const client = makeFakeAsyncClient({
        onCompact: () => {
          setTimeout(() => {
            client.emitNotif("turn/started", { threadId: sid, turn: { id: "t3" } });
            client.emitNotif("item/started", { threadId: sid, turnId: "t3", item: { id: "c1", type: "contextCompaction" } });
            client.emitNotif("thread/tokenUsage/updated", { threadId: sid, turnId: "t3", tokenUsage: USAGE_A });
            client.emitNotif("item/completed", { threadId: sid, turnId: "t3", item: { id: "c1", type: "contextCompaction" } });
            client.emitNotif("turn/completed", { threadId: sid, turn: { id: "t3", status: "completed" } });
          }, 10);
          return {};
        },
      });

      const res = await CODEX_ENGINE_PORTS.pool.compactThread({
        sessionId: sid, cwd: CFG.workspace, preCompactCtx: 150000, client,
      });
      assert.equal(res.ok, true);
      assert.equal(res.compacted, true);
      assert.equal(res.post, null);
      assert.equal(res.estimated, false);
      assert.equal(res.usageSource, "unknown");

      const recs = readJsonlRecords(file);
      const boundary = recs.findLast((r) => r.type === "system" && r.subtype === "compact_boundary");
      assert.equal(boundary?.compactMetadata?.usageSource, "unknown");
      assert.equal(Object.hasOwn(boundary?.compactMetadata || {}, "postTokens"), false);

      const tail = await latestTailMeta(file);
      assert.equal(tail.contextTokens, null);
      assert.equal(tail.contextEstimated, false);
      assert.equal(tail.contextUnknown, true, "无 postTokens 的 compact_boundary 必须返回 contextUnknown=true");

      const page = await buildNativeSessionPage(file, { id: sid, title: "s3", cwd: CFG.workspace, blockBudget: 40 });
      assert.equal(Object.hasOwn(page, "contextTokens"), false);
      assert.equal(page.contextCleared, true);
      assert.equal(page.contextUnknown, true, "压缩后未知必须在原生页明确返回 contextUnknown=true");
      assert.equal(Object.hasOwn(page, "contextEstimated"), false);
    } finally {
      cleanupFiles([file], [sid]);
    }
  });

  it("4. B → C（无 A，item/started 后直接推送重算）：采用估算 3200", async () => {
    const client = makeFakeAsyncClient({
      onCompact: () => {
        setTimeout(() => {
          client.emitNotif("turn/started", { threadId: "thr_s4", turn: { id: "t4" } });
          client.emitNotif("item/started", { threadId: "thr_s4", turnId: "t4", item: { id: "c1", type: "contextCompaction" } });
          client.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s4", turnId: "t4", tokenUsage: makeRecomputeB(3200) });
          client.emitNotif("item/completed", { threadId: "thr_s4", turnId: "t4", item: { id: "c1", type: "contextCompaction" } });
          client.emitNotif("turn/completed", { threadId: "thr_s4", turn: { id: "t4", status: "completed" } });
        }, 10);
        return {};
      },
    });
    const res = await runCodexCompactOnClient({ client, threadId: "thr_s4", timeoutMs: 2000 });
    assert.equal(res.ok, true);
    assert.equal(res.compacted, true);
    assert.equal(res.post, 3200);
    assert.equal(res.estimated, true);
    assert.equal(res.usageSource, "estimated");
  });

  it("5. A → C → 旧 thread/compacted → B 与 A → B → C → thread/compacted：兼容且零重复完成", async () => {
    // 5a. A → C → thread/compacted → B
    const c5a = makeFakeAsyncClient({
      onCompact: () => {
        setTimeout(() => {
          c5a.emitNotif("turn/started", { threadId: "thr_s5a", turn: { id: "t5a" } });
          c5a.emitNotif("item/started", { threadId: "thr_s5a", turnId: "t5a", item: { id: "c1", type: "contextCompaction" } });
          c5a.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s5a", turnId: "t5a", tokenUsage: USAGE_A });
          c5a.emitNotif("item/completed", { threadId: "thr_s5a", turnId: "t5a", item: { id: "c1", type: "contextCompaction" } });
          c5a.emitNotif("thread/compacted", { threadId: "thr_s5a", turnId: "t5a" });
          c5a.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s5a", turnId: "t5a", tokenUsage: makeRecomputeB(3200) });
          c5a.emitNotif("turn/completed", { threadId: "thr_s5a", turn: { id: "t5a", status: "completed" } });
        }, 10);
        return {};
      },
    });
    const r5a = await runCodexCompactOnClient({ client: c5a, threadId: "thr_s5a", timeoutMs: 2000 });
    assert.equal(r5a.ok, true);
    assert.equal(r5a.post, 3200);
    assert.equal(r5a.estimated, true);

    // 5b. A → B → C → thread/compacted 在事件翻译器里只发 1 条 compact(completed)
    const st = createCodexEventState({ threadId: "thr_s5b" });
    const out = [];
    const emit = (e) => out.push(e);
    translateCodexNotification("turn/started", { threadId: "thr_s5b", turn: { id: "t5b" } }, st, emit);
    translateCodexNotification("item/started", { threadId: "thr_s5b", turnId: "t5b", item: { id: "c1", type: "contextCompaction" } }, st, emit);
    translateCodexNotification("thread/tokenUsage/updated", { threadId: "thr_s5b", turnId: "t5b", tokenUsage: USAGE_A }, st, emit);
    translateCodexNotification("thread/tokenUsage/updated", { threadId: "thr_s5b", turnId: "t5b", tokenUsage: makeRecomputeB(3200) }, st, emit);
    translateCodexNotification("item/completed", { threadId: "thr_s5b", turnId: "t5b", item: { id: "c1", type: "contextCompaction" } }, st, emit);
    translateCodexNotification("thread/compacted", { threadId: "thr_s5b", turnId: "t5b" }, st, emit);

    const completedEvs = out.filter((e) => e.type === "compact" && e.status === "completed");
    assert.equal(completedEvs.length, 1, "item/completed 后紧跟旧 thread/compacted 不得重复发第二条完成事件");
    assert.equal(completedEvs[0].post, 3200);
    assert.equal(completedEvs[0].estimated, true);
  });

  it("6. 错 threadId 隔离：绝不采信其他线程的 B 或完成通知", async () => {
    const client = makeFakeAsyncClient({
      onCompact: () => {
        setTimeout(() => {
          client.emitNotif("turn/started", { threadId: "thr_s6_main", turn: { id: "t6" } });
          client.emitNotif("item/started", { threadId: "thr_s6_main", turnId: "t6", item: { id: "c1", type: "contextCompaction" } });
          client.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s6_main", turnId: "t6", tokenUsage: USAGE_A });
          // 干扰线程推送 B 与 C
          client.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s6_other", turnId: "t6", tokenUsage: makeRecomputeB(3200) });
          client.emitNotif("item/completed", { threadId: "thr_s6_other", turnId: "t6", item: { id: "c1", type: "contextCompaction" } });
          client.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s6_other", turnId: "t6", tokenUsage: { last: { totalTokens: 4100 } } });
          // 主线程完成但无自己的 B
          client.emitNotif("item/completed", { threadId: "thr_s6_main", turnId: "t6", item: { id: "c1", type: "contextCompaction" } });
          client.emitNotif("turn/completed", { threadId: "thr_s6_main", turn: { id: "t6", status: "completed" } });
        }, 10);
        return {};
      },
    });
    const res = await runCodexCompactOnClient({ client, threadId: "thr_s6_main", timeoutMs: 2000 });
    assert.equal(res.ok, true);
    assert.equal(res.post, null, "其他线程的 B/post 绝不能污染主线程结果");
    assert.equal(res.usageSource, "unknown");
  });

  it("7. 同 itemId 跨 turnId 隔离：旧轮次候选与晚到通知绝不串轮污染新压缩", async () => {
    const client = makeFakeAsyncClient({
      onCompact: () => {
        setTimeout(() => {
          // 7a. turn/started(t_new) 之前来自旧轮 t_old 的同 id 候选
          client.emitNotif("item/started", { threadId: "thr_s7", turnId: "t_old", item: { id: "cmp_same", type: "contextCompaction" } });
          client.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s7", turnId: "t_old", tokenUsage: makeRecomputeB(9999) });
          // 新压缩轮次开始 -> 必须清空旧轮候选
          client.emitNotif("turn/started", { threadId: "thr_s7", turn: { id: "t_new" } });
          client.emitNotif("item/started", { threadId: "thr_s7", turnId: "t_new", item: { id: "cmp_same", type: "contextCompaction" } });
          client.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s7", turnId: "t_new", tokenUsage: USAGE_A });
          // 7b. 新轮进行中夹杂旧轮晚到的 B(8888)
          client.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s7", turnId: "t_old", tokenUsage: makeRecomputeB(8888) });
          client.emitNotif("item/completed", { threadId: "thr_s7", turnId: "t_new", item: { id: "cmp_same", type: "contextCompaction" } });
          client.emitNotif("turn/completed", { threadId: "thr_s7", turn: { id: "t_new", status: "completed" } });
        }, 10);
        return {};
      },
    });
    const res = await runCodexCompactOnClient({ client, threadId: "thr_s7", timeoutMs: 2000 });
    assert.equal(res.ok, true);
    assert.equal(res.post, null, "跨 turnId 的同 itemId 候选绝不可串轮采信");
    assert.equal(res.usageSource, "unknown");
  });

  it("8. 取消（AbortSignal 与 turn/completed interrupted）：严禁提交候选与落盘", async () => {
    const sidAbort = `cmp_s8_abort_${Date.now()}`;
    const sidIntr = `cmp_s8_intr_${Date.now()}`;
    const fAbort = codexSessionFile(CFG.workspace, sidAbort);
    const fIntr = codexSessionFile(CFG.workspace, sidIntr);
    try {
      persistCodexTurn({
        cwd: CFG.workspace, sessionId: sidAbort, userText: "q", assistantText: "a",
        model: "gpt-5.4", usage: { input_tokens: 40000, output_tokens: 200, context_tokens: 40200 },
      });
      persistCodexTurn({
        cwd: CFG.workspace, sessionId: sidIntr, userText: "q", assistantText: "a",
        model: "gpt-5.4", usage: { input_tokens: 40000, output_tokens: 200, context_tokens: 40200 },
      });

      // 8a. AbortSignal 在 B 之后触发
      const ctrl = new AbortController();
      const cAbort = makeFakeAsyncClient({
        onCompact: () => {
          setTimeout(() => {
            cAbort.emitNotif("turn/started", { threadId: sidAbort, turn: { id: "t8a" } });
            cAbort.emitNotif("item/started", { threadId: sidAbort, turnId: "t8a", item: { id: "c1", type: "contextCompaction" } });
            cAbort.emitNotif("thread/tokenUsage/updated", { threadId: sidAbort, turnId: "t8a", tokenUsage: makeRecomputeB(3200) });
            ctrl.abort();
          }, 10);
          return {};
        },
      });
      const rAbort = await CODEX_ENGINE_PORTS.pool.compactThread({
        sessionId: sidAbort, cwd: CFG.workspace, preCompactCtx: 40200, client: cAbort, signal: ctrl.signal,
      });
      assert.equal(rAbort.ok, false);
      assert.equal(rAbort.compacted, false);
      assert.equal(rAbort.post, null);
      assert.equal(await latestContextTokens(fAbort), 40200, "取消压缩不得写入 compact_boundary");

      // 8b. B → C 后 turn/completed(interrupted)
      const cIntr = makeFakeAsyncClient({
        onCompact: () => {
          setTimeout(() => {
            cIntr.emitNotif("turn/started", { threadId: sidIntr, turn: { id: "t8b" } });
            cIntr.emitNotif("item/started", { threadId: sidIntr, turnId: "t8b", item: { id: "c1", type: "contextCompaction" } });
            cIntr.emitNotif("thread/tokenUsage/updated", { threadId: sidIntr, turnId: "t8b", tokenUsage: makeRecomputeB(3200) });
            cIntr.emitNotif("item/completed", { threadId: sidIntr, turnId: "t8b", item: { id: "c1", type: "contextCompaction" } });
            cIntr.emitNotif("turn/completed", { threadId: sidIntr, turn: { id: "t8b", status: "interrupted" } });
          }, 10);
          return {};
        },
      });
      const rIntr = await CODEX_ENGINE_PORTS.pool.compactThread({
        sessionId: sidIntr, cwd: CFG.workspace, preCompactCtx: 40200, client: cIntr,
      });
      assert.equal(rIntr.ok, false);
      assert.equal(rIntr.compacted, false);
      assert.equal(rIntr.post, null);
      assert.equal(await latestContextTokens(fIntr), 40200, "interrupted 压缩不得写入 compact_boundary");
    } finally {
      cleanupFiles([fAbort, fIntr], [sidAbort, sidIntr]);
    }
  });

  it("9. 失败（turn/completed failed / non-retryable error）：严禁提交候选，严禁回退 prePhaseTokens 或累计 total", async () => {
    const sid = `cmp_s9_fail_${Date.now()}`;
    const file = codexSessionFile(CFG.workspace, sid);
    try {
      persistCodexTurn({
        cwd: CFG.workspace, sessionId: sid, userText: "q", assistantText: "a",
        model: "gpt-5.4", usage: { input_tokens: 50000, output_tokens: 200, context_tokens: 50200 },
      });

      // 9a. A → B → C → turn/completed(failed)
      const cFail = makeFakeAsyncClient({
        onCompact: () => {
          setTimeout(() => {
            cFail.emitNotif("turn/started", { threadId: sid, turn: { id: "t9a" } });
            cFail.emitNotif("item/started", { threadId: sid, turnId: "t9a", item: { id: "c1", type: "contextCompaction" } });
            cFail.emitNotif("thread/tokenUsage/updated", { threadId: sid, turnId: "t9a", tokenUsage: USAGE_A });
            cFail.emitNotif("thread/tokenUsage/updated", { threadId: sid, turnId: "t9a", tokenUsage: makeRecomputeB(3200) });
            cFail.emitNotif("item/completed", { threadId: sid, turnId: "t9a", item: { id: "c1", type: "contextCompaction" } });
            cFail.emitNotif("turn/completed", { threadId: sid, turn: { id: "t9a", status: "failed", error: { message: "compact failed" } } });
          }, 10);
          return {};
        },
      });
      const rFail = await CODEX_ENGINE_PORTS.pool.compactThread({
        sessionId: sid, cwd: CFG.workspace, preCompactCtx: 50200, client: cFail,
      });
      assert.equal(rFail.ok, false);
      assert.equal(rFail.compacted, false);
      assert.equal(rFail.post, null);
      assert.equal(await latestContextTokens(file), 50200, "失败压缩绝不得落盘覆盖原有上下文");

      // 9b. non-retryable error（无 turn 包装）
      const cErr = makeFakeAsyncClient({
        onCompact: () => {
          setTimeout(() => {
            cErr.emitNotif("item/started", { threadId: "thr_s9b", item: { id: "c1", type: "contextCompaction" } });
            cErr.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s9b", tokenUsage: makeRecomputeB(3200) });
            cErr.emitNotif("error", { threadId: "thr_s9b", willRetry: false, error: { message: "fatal compact err" } });
          }, 10);
          return {};
        },
      });
      const rErr = await runCodexCompactOnClient({ client: cErr, threadId: "thr_s9b", timeoutMs: 2000, quietSettleMs: 30 });
      assert.equal(rErr.ok, false);
      assert.equal(rErr.compacted, false);
      assert.equal(rErr.post, null);
    } finally {
      cleanupFiles([file], [sid]);
    }
  });

  it("10. 缺分项旧快照 / 非零 cached 或 reasoning / 非数字 0 / 仅累计 total：绝不误判为重算或压缩后上下文", async () => {
    const cases = [
      ["missing_breakdown", { last: { totalTokens: 168000 } }, false],
      ["nonzero_cached", { last: { totalTokens: 3200, inputTokens: 0, outputTokens: 0, cachedInputTokens: 100, reasoningOutputTokens: 0 } }, false],
      ["nonzero_reasoning", { last: { totalTokens: 3200, inputTokens: 0, outputTokens: 0, cachedInputTokens: 0, reasoningOutputTokens: 50 } }, false],
      ["null_input", { last: { totalTokens: 3200, inputTokens: null, outputTokens: 0 } }, false],
      ["string_zero", { last: { totalTokens: 3200, inputTokens: "0", outputTokens: "0" } }, false],
      ["total_only_before_c", { total: { totalTokens: 220000, inputTokens: 0, outputTokens: 0 } }, false],
      ["total_only_after_c", { total: { totalTokens: 220000, inputTokens: 210000, outputTokens: 10000 } }, true],
    ];
    for (const [label, usagePayload, afterC] of cases) {
      const tid = `thr_s10_${label}`;
      const client = makeFakeAsyncClient({
        onCompact: () => {
          setTimeout(() => {
            client.emitNotif("turn/started", { threadId: tid, turn: { id: "t10" } });
            client.emitNotif("item/started", { threadId: tid, turnId: "t10", item: { id: "c1", type: "contextCompaction" } });
            if (!afterC) {
              client.emitNotif("thread/tokenUsage/updated", { threadId: tid, turnId: "t10", tokenUsage: usagePayload });
            }
            client.emitNotif("item/completed", { threadId: tid, turnId: "t10", item: { id: "c1", type: "contextCompaction" } });
            if (afterC) {
              client.emitNotif("thread/tokenUsage/updated", { threadId: tid, turnId: "t10", tokenUsage: usagePayload });
            }
            client.emitNotif("turn/completed", { threadId: tid, turn: { id: "t10", status: "completed" } });
          }, 5);
          return {};
        },
      });
      const res = await runCodexCompactOnClient({ client, threadId: tid, timeoutMs: 2000 });
      assert.equal(res.ok, true, `${label}: 压缩本身应成功`);
      assert.equal(res.post, null, `${label}: 绝不得误判为 postTokens (got ${res.post})`);
      assert.equal(res.usageSource, "unknown", `${label}: usageSource 应为 unknown`);
    }
  });

  it("11. item/started 之前的陈旧重放 B 与并发多活跃压缩条目：均不得采信（post=null）", async () => {
    // 11a. 陈旧重放 B 在 item/started 之前到达
    const cReplay = makeFakeAsyncClient({
      onCompact: () => {
        setTimeout(() => {
          cReplay.emitNotif("turn/started", { threadId: "thr_s11a", turn: { id: "t11a" } });
          cReplay.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s11a", turnId: "t11a", tokenUsage: makeRecomputeB(4444) });
          cReplay.emitNotif("item/started", { threadId: "thr_s11a", turnId: "t11a", item: { id: "c1", type: "contextCompaction" } });
          cReplay.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s11a", turnId: "t11a", tokenUsage: USAGE_A });
          cReplay.emitNotif("item/completed", { threadId: "thr_s11a", turnId: "t11a", item: { id: "c1", type: "contextCompaction" } });
          cReplay.emitNotif("turn/completed", { threadId: "thr_s11a", turn: { id: "t11a", status: "completed" } });
        }, 10);
        return {};
      },
    });
    const rReplay = await runCodexCompactOnClient({ client: cReplay, threadId: "thr_s11a", timeoutMs: 2000 });
    assert.equal(rReplay.ok, true);
    assert.equal(rReplay.post, null, "item/started 之前重放的零分项快照绝不可当作新估算");
    assert.equal(rReplay.usageSource, "unknown");

    // 11b. 并发多活跃压缩条目（c1 + c2 同时活跃，B 归属不清）
    const cMulti = makeFakeAsyncClient({
      onCompact: () => {
        setTimeout(() => {
          cMulti.emitNotif("turn/started", { threadId: "thr_s11b", turn: { id: "t11b" } });
          cMulti.emitNotif("item/started", { threadId: "thr_s11b", turnId: "t11b", item: { id: "c1", type: "contextCompaction" } });
          cMulti.emitNotif("item/started", { threadId: "thr_s11b", turnId: "t11b", item: { id: "c2", type: "contextCompaction" } });
          cMulti.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s11b", turnId: "t11b", tokenUsage: makeRecomputeB(3200) });
          cMulti.emitNotif("item/completed", { threadId: "thr_s11b", turnId: "t11b", item: { id: "c1", type: "contextCompaction" } });
          cMulti.emitNotif("item/completed", { threadId: "thr_s11b", turnId: "t11b", item: { id: "c2", type: "contextCompaction" } });
          cMulti.emitNotif("turn/completed", { threadId: "thr_s11b", turn: { id: "t11b", status: "completed" } });
        }, 10);
        return {};
      },
    });
    const rMulti = await runCodexCompactOnClient({ client: cMulti, threadId: "thr_s11b", timeoutMs: 2000 });
    assert.equal(rMulti.ok, true);
    assert.equal(rMulti.post, null, "多并发活跃压缩条目归属不清时必须保留未知");
    assert.equal(rMulti.usageSource, "unknown");
  });

  it("12. 连续两次压缩：估算→估算更新为新值；估算→未知不得复用旧估算；单轮双顺序压缩互不污染", async () => {
    const sid = `cmp_s12_double_${Date.now()}`;
    const file = codexSessionFile(CFG.workspace, sid);
    try {
      persistCodexTurn({
        cwd: CFG.workspace, sessionId: sid, userText: "u1", assistantText: "a1",
        model: "gpt-5.4", usage: { input_tokens: 149300, output_tokens: 700, context_tokens: 150000 },
      });

      const runCompactWith = async (turnId, recomputeTok) => {
        const c = makeFakeAsyncClient({
          onCompact: () => {
            setTimeout(() => {
              c.emitNotif("turn/started", { threadId: sid, turn: { id: turnId } });
              c.emitNotif("item/started", { threadId: sid, turnId, item: { id: `c_${turnId}`, type: "contextCompaction" } });
              c.emitNotif("thread/tokenUsage/updated", { threadId: sid, turnId, tokenUsage: USAGE_A });
              if (recomputeTok != null) {
                c.emitNotif("thread/tokenUsage/updated", { threadId: sid, turnId, tokenUsage: makeRecomputeB(recomputeTok) });
              }
              c.emitNotif("item/completed", { threadId: sid, turnId, item: { id: `c_${turnId}`, type: "contextCompaction" } });
              c.emitNotif("turn/completed", { threadId: sid, turn: { id: turnId, status: "completed" } });
            }, 10);
            return {};
          },
        });
        return await CODEX_ENGINE_PORTS.pool.compactThread({ sessionId: sid, cwd: CFG.workspace, preCompactCtx: 150000, client: c });
      };

      // 第 1 次：估算 3200
      const r1 = await runCompactWith("t12_1", 3200);
      assert.equal(r1.post, 3200);
      assert.equal(r1.estimated, true);
      const p1 = await buildNativeSessionPage(file, { id: sid, title: "s12", cwd: CFG.workspace, blockBudget: 40 });
      assert.equal(p1.contextTokens, 3200);
      assert.equal(p1.contextEstimated, true);

      // 第 2 次：估算 1800
      const r2 = await runCompactWith("t12_2", 1800);
      assert.equal(r2.post, 1800);
      assert.equal(r2.estimated, true);
      const p2 = await buildNativeSessionPage(file, { id: sid, title: "s12", cwd: CFG.workspace, blockBudget: 40 });
      assert.equal(p2.contextTokens, 1800);
      assert.equal(p2.contextEstimated, true);

      // 第 3 次：无 B -> 未知（绝不复用 1800！）
      const r3 = await runCompactWith("t12_3", null);
      assert.equal(r3.post, null);
      assert.equal(r3.usageSource, "unknown");
      const p3 = await buildNativeSessionPage(file, { id: sid, title: "s12", cwd: CFG.workspace, blockBudget: 40 });
      assert.equal(Object.hasOwn(p3, "contextTokens"), false, "二次压缩未知时绝不可回退复用前一次的 1800");
      assert.equal(p3.contextCleared, true);
      assert.equal(p3.contextUnknown, true);

      // 12c. 单轮内连续两次顺序压缩：第 1 次 3200，第 2 次无 B -> 最终必须为未知 null
      const cSeq = makeFakeAsyncClient({
        onCompact: () => {
          setTimeout(() => {
            cSeq.emitNotif("turn/started", { threadId: "thr_s12c", turn: { id: "t12c" } });
            cSeq.emitNotif("item/started", { threadId: "thr_s12c", turnId: "t12c", item: { id: "c1", type: "contextCompaction" } });
            cSeq.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s12c", turnId: "t12c", tokenUsage: makeRecomputeB(3200) });
            cSeq.emitNotif("item/completed", { threadId: "thr_s12c", turnId: "t12c", item: { id: "c1", type: "contextCompaction" } });
            // 第二次压缩开始且没有新的 B
            cSeq.emitNotif("item/started", { threadId: "thr_s12c", turnId: "t12c", item: { id: "c2", type: "contextCompaction" } });
            cSeq.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s12c", turnId: "t12c", tokenUsage: USAGE_A });
            cSeq.emitNotif("item/completed", { threadId: "thr_s12c", turnId: "t12c", item: { id: "c2", type: "contextCompaction" } });
            cSeq.emitNotif("turn/completed", { threadId: "thr_s12c", turn: { id: "t12c", status: "completed" } });
          }, 10);
          return {};
        },
      });
      const rSeq = await runCodexCompactOnClient({ client: cSeq, threadId: "thr_s12c", timeoutMs: 2000 });
      assert.equal(rSeq.ok, true);
      assert.equal(rSeq.post, null, "同轮第二次压缩未知时不得沿用第一次压缩的 3200");
      assert.equal(rSeq.usageSource, "unknown");
    } finally {
      cleanupFiles([file], [sid]);
    }
  });

  it("13. 轮内引擎自动压缩（events+turn+native 活页/SSE、零计费污染、后续真回复覆盖）与 autocompact/idle 触发", async () => {
    // 13a. codex-events 轮内自动压缩：计费不污染 + compact 事件带 post/estimated + native 活页一致 + 后续真实回复覆盖
    const prevTot = { inputTokens: 100000, cachedInputTokens: 0, cacheWriteInputTokens: 0, outputTokens: 5000, reasoningOutputTokens: 0 };
    const st = createCodexEventState({ threadId: "thr_s13a", prevTotalUsage: prevTot, knownContextWindow: 200000 });
    const evs = [];
    const emit = (e) => evs.push(e);

    translateCodexNotification("turn/started", { threadId: "thr_s13a", turn: { id: "t13a" } }, st, emit);
    // 轮内正常第一步：新增 input=149300, output=700
    translateCodexNotification("thread/tokenUsage/updated", {
      threadId: "thr_s13a", turnId: "t13a",
      tokenUsage: {
        last: { totalTokens: 150000, inputTokens: 149300, outputTokens: 700, cachedInputTokens: 0, reasoningOutputTokens: 0 },
        total: { totalTokens: 255000, inputTokens: 249300, outputTokens: 5700, cachedInputTokens: 0, reasoningOutputTokens: 0 },
      },
    }, st, emit);
    const baseBeforeCmp = { ...st.turnBaseTotalUsage };
    const lastTotBeforeCmp = { ...st.lastTotalUsage };

    // 引擎触发轮内自动压缩：item/started → B(3200 零分项重算，total 被异常清零也不得污染基线) → item/completed → thread/compacted
    translateCodexNotification("item/started", { threadId: "thr_s13a", turnId: "t13a", item: { id: "auto_c1", type: "contextCompaction" } }, st, emit);
    translateCodexNotification("thread/tokenUsage/updated", {
      threadId: "thr_s13a", turnId: "t13a",
      tokenUsage: {
        last: { totalTokens: 3200, inputTokens: 0, outputTokens: 0, cachedInputTokens: 0, reasoningOutputTokens: 0 },
        total: { totalTokens: 3200, inputTokens: 0, outputTokens: 0, cachedInputTokens: 0, reasoningOutputTokens: 0 },
      },
    }, st, emit);
    assert.deepEqual(st.turnBaseTotalUsage, baseBeforeCmp, "重算零分项快照绝不得修改 turnBaseTotalUsage");
    assert.deepEqual(st.lastTotalUsage, lastTotBeforeCmp, "重算零分项快照绝不得修改 lastTotalUsage");

    translateCodexNotification("item/completed", { threadId: "thr_s13a", turnId: "t13a", item: { id: "auto_c1", type: "contextCompaction" } }, st, emit);
    translateCodexNotification("thread/compacted", { threadId: "thr_s13a", turnId: "t13a" }, st, emit);

    const cmpDone = evs.filter((e) => e.type === "compact" && e.status === "completed");
    assert.equal(cmpDone.length, 1, "轮内自动压缩只发一条 completed 事件");
    assert.equal(cmpDone[0].post, 3200);
    assert.equal(cmpDone[0].estimated, true);
    assert.equal(st.usage?.context_tokens, 3200, "state.usage 必须更新为压缩后 3200，避免 run_end 写回旧 150k");
    assert.equal(st.usage?.context_estimated, true);
    assert.equal(st.usage?.input_tokens, 149300, "计费 input_tokens 保持精确，不被重算覆盖或清零");

    // 验证 native.mjs 活会话页与 SSE 事件投影
    const sidLive = `thr_s13_live_${Date.now()}`;
    const liveLog = [
      { type: "run_start", runId: "r_live_13", sessionId: sidLive },
      ...evs.map((e) => ({ ...e, runId: "r_live_13", sessionId: sidLive })),
    ];
    RUNS.set("r_live_13", { id: "r_live_13", sessionId: sidLive, cwd: CFG.workspace, ended: false, startedAt: Date.now(), log: liveLog });
    const liveResp = await callNativeSessionRoute(sidLive);
    assert.equal(liveResp.status, 200);
    assert.equal(liveResp.json.contextTokens, 3200, "轮内自动压缩后活页应为 3200 而非 contextCleared");
    assert.equal(liveResp.json.contextEstimated, true);
    assert.equal(Object.hasOwn(liveResp.json, "contextCleared"), false);
    assert.equal(Object.hasOwn(liveResp.json, "contextUnknown"), false);

    // 验证 SSE /api/native/events 透传 compact(completed, post: 3200, estimated: true) -> compacted
    rebindPorts(CODEX_ENGINE_PORTS);
    const sseChunks = [];
    const sseReq = new EventEmitter();
    sseReq.method = "GET";
    sseReq.headers = {};
    const sseRes = new EventEmitter();
    sseRes.writableEnded = false;
    sseRes.destroyed = false;
    sseRes.writeHead = () => {};
    sseRes.write = (chunk) => { sseChunks.push(String(chunk)); return true; };
    sseRes.end = () => { sseRes.writableEnded = true; };
    try {
      const sseUrl = new URL(`http://127.0.0.1/api/native/events?focus=${encodeURIComponent(sidLive)}`);
      const ssePromise = routeNative(sseReq, sseRes, sseUrl, sseUrl.pathname);
      await new Promise((r) => setTimeout(r, 30));
      publish({ type: "compact", id: "auto_c1", status: "completed", pre: 150000, post: 3200, estimated: true, runId: "r_live_13", sessionId: sidLive });
      await new Promise((r) => setTimeout(r, 20));
      sseReq.emit("close");
      await ssePromise;
    } finally {
      rebindPorts(null);
    }
    const sseEvents = sseChunks
      .join("")
      .split("\n\n")
      .map((blk) => blk.split("\n").find((l) => l.startsWith("data: ")))
      .filter(Boolean)
      .map((l) => JSON.parse(l.slice(6)));
    const sseCompacted = sseEvents.findLast((e) => e.type === "compacted" && e.sessionId === sidLive);
    assert.ok(sseCompacted, "SSE 必须把 compact(completed) 投影为 compacted 事件");
    assert.equal(sseCompacted.post, 3200);
    assert.equal(sseCompacted.estimated, true, "SSE 投影 compacted 必须透传 estimated=true");
    RUNS.delete("r_live_13");

    // 同一轮后续真实回复用量到达（last=4500, in=4100, out=400）-> 清除估算且增量计费精确（149300+4100=153400）
    translateCodexNotification("thread/tokenUsage/updated", {
      threadId: "thr_s13a", turnId: "t13a",
      tokenUsage: {
        last: { totalTokens: 4500, inputTokens: 4100, outputTokens: 400, cachedInputTokens: 0, reasoningOutputTokens: 0 },
        total: { totalTokens: 259500, inputTokens: 253400, outputTokens: 6100, cachedInputTokens: 0, reasoningOutputTokens: 0 },
      },
    }, st, emit);
    assert.equal(st.usage?.context_tokens, 4500);
    assert.equal(Boolean(st.usage?.context_estimated), false, "后续真实回复必须清除 context_estimated");
    assert.equal(st.usage?.input_tokens, 153400, "轮内压缩后再回复不得重复计费");
    assert.equal(st.usage?.output_tokens, 1100);

    // 13b. 真实 runCodexTurn 轮内自动压缩且轮末无后续回复 -> 落盘边界与回读一致
    const turnSid = `thr_s13b_turn_${Date.now()}`;
    const turnFile = codexSessionFile(CFG.workspace, turnSid);
    const shardsBase = fs.mkdtempSync(path.join(os.tmpdir(), "codex-s13b-shards-"));
    const pool = createCodexPool({ shardsBaseDir: shardsBase });
    const mockTurnScript = `
const rl = require('node:readline').createInterface({ input: process.stdin, crlfDelay: Infinity });
const w = (o) => process.stdout.write(JSON.stringify(o) + '\\n');
rl.on('line', (line) => {
  if (!line.trim()) return;
  const m = JSON.parse(line);
  if (m.method === 'initialized') return;
  if (m.method === 'initialize') { w({ id: m.id, result: { userAgent: 'mock/0.179.0' } }); return; }
  if (m.method === 'thread/start') { w({ id: m.id, result: { thread: { id: ${JSON.stringify(turnSid)} }, approvalPolicy: m.params?.approvalPolicy, approvalsReviewer: m.params?.approvalsReviewer, sandbox: m.params?.sandbox, cwd: m.params?.cwd } }); return; }
  if (m.method === 'turn/start') {
    const tid = m.params.threadId, turnId = 'turn_auto_1';
    w({ id: m.id, result: { turn: { id: turnId } } });
    w({ method: 'turn/started', params: { threadId: tid, turn: { id: turnId } } });
    w({ method: 'thread/tokenUsage/updated', params: { threadId: tid, turnId, tokenUsage: { last: { totalTokens: 150000, inputTokens: 149300, outputTokens: 700, cachedInputTokens: 0, reasoningOutputTokens: 0 }, total: { totalTokens: 150000, inputTokens: 149300, outputTokens: 700, cachedInputTokens: 0, reasoningOutputTokens: 0 } } } });
    w({ method: 'item/started', params: { threadId: tid, turnId, item: { id: 'c_auto', type: 'contextCompaction' } } });
    w({ method: 'thread/tokenUsage/updated', params: { threadId: tid, turnId, tokenUsage: { last: { totalTokens: 3200, inputTokens: 0, outputTokens: 0, cachedInputTokens: 0, reasoningOutputTokens: 0 }, total: { totalTokens: 150000, inputTokens: 149300, outputTokens: 700, cachedInputTokens: 0, reasoningOutputTokens: 0 } } } });
    w({ method: 'item/completed', params: { threadId: tid, turnId, item: { id: 'c_auto', type: 'contextCompaction' } } });
    w({ method: 'turn/completed', params: { threadId: tid, turn: { id: turnId, status: 'completed' } } });
    return;
  }
  w({ id: m.id, result: {} });
});`;
    try {
      const turnRes = await runCodexTurn({
        cwd: CFG.workspace, prompt: "整理上下文", model: "gpt-5.4", pool,
        emit: () => {},
        clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", mockTurnScript] } },
      });
      assert.equal(turnRes.ok, true);
      assert.equal(turnRes.sawCompacted, true);
      assert.equal(turnRes.usage?.context_tokens, 3200);
      assert.equal(turnRes.usage?.context_estimated, true);
      const turnPage = await buildNativeSessionPage(turnFile, { id: turnSid, title: "s13b", cwd: CFG.workspace, blockBudget: 40 });
      assert.equal(turnPage.contextTokens, 3200);
      assert.equal(turnPage.contextEstimated, true);
      const recs = readJsonlRecords(turnFile);
      assert.ok(recs.some((r) => r.type === "system" && r.subtype === "compact_boundary" && r.compactMetadata?.postTokens === 3200 && r.compactMetadata?.estimated === true));
    } finally {
      pool.closeAll({ immediate: true });
      cleanupFiles([turnFile], [turnSid]);
      try { fs.rmSync(shardsBase, { recursive: true, force: true }); } catch { /* 清理分片目录忽略 */ }
    }

    // 13c. 网关 autocompact 与 idle 自动压缩触发同样透传 post=3200 与 estimated=true
    for (const trig of ["autocompact", "idle"]) {
      const sidTrig = `cmp_s13_${trig}_${Date.now()}`;
      const fTrig = codexSessionFile(CFG.workspace, sidTrig);
      const evTrig = [];
      const offTrig = onPublish((e) => evTrig.push(e));
      try {
        persistCodexTurn({
          cwd: CFG.workspace, sessionId: sidTrig, userText: "u", assistantText: "a",
          model: "gpt-5.4", usage: { input_tokens: 149300, output_tokens: 700, context_tokens: 150000 },
        });
        rebindPorts({
          ...CODEX_ENGINE_PORTS,
          pool: {
            ...CODEX_ENGINE_PORTS.pool,
            compactThread: async (opts) => {
              const client = makeFakeAsyncClient({
                onCompact: () => {
                  setTimeout(() => {
                    client.emitNotif("turn/started", { threadId: opts.sessionId, turn: { id: `t_${trig}` } });
                    client.emitNotif("item/started", { threadId: opts.sessionId, turnId: `t_${trig}`, item: { id: "c1", type: "contextCompaction" } });
                    client.emitNotif("thread/tokenUsage/updated", { threadId: opts.sessionId, turnId: `t_${trig}`, tokenUsage: USAGE_A });
                    client.emitNotif("thread/tokenUsage/updated", { threadId: opts.sessionId, turnId: `t_${trig}`, tokenUsage: makeRecomputeB(3200) });
                    client.emitNotif("item/completed", { threadId: opts.sessionId, turnId: `t_${trig}`, item: { id: "c1", type: "contextCompaction" } });
                    client.emitNotif("turn/completed", { threadId: opts.sessionId, turn: { id: `t_${trig}`, status: "completed" } });
                  }, 10);
                  return {};
                },
              });
              return await CODEX_ENGINE_PORTS.pool.compactThread({ ...opts, client });
            },
          },
        });
        await startRun({ id: `r_${sidTrig}`, message: "/compact", sessionId: sidTrig, cwd: CFG.workspace, auto: trig, preCompactCtx: 150000, at: Date.now() });
        const cmpEv = evTrig.find((e) => e.type === "compacted" && e.runId === `r_${sidTrig}`);
        assert.ok(cmpEv, `${trig}: 必须发出 compacted`);
        assert.equal(cmpEv.trigger, trig);
        assert.equal(cmpEv.post, 3200);
        assert.equal(cmpEv.estimated, true);
        const pageTrig = await buildNativeSessionPage(fTrig, { id: sidTrig, title: trig, cwd: CFG.workspace, blockBudget: 40 });
        assert.equal(pageTrig.contextTokens, 3200);
        assert.equal(pageTrig.contextEstimated, true);
      } finally {
        offTrig();
        rebindPorts(null);
        cleanupFiles([fTrig], [sidTrig]);
      }
    }
  });

  it("14. 网关四态全链路一致：全新空会话 / 压缩后未知 / 压缩后估算 / 真实用量 + 历史翻页不泄露状态", async () => {
    const sidFresh = `cmp_s14_fresh_${Date.now()}`;
    const sidLiveFresh = `cmp_s14_livefresh_${Date.now()}`;
    const sidFlow = `cmp_s14_flow_${Date.now()}`;
    const fFresh = codexSessionFile(CFG.workspace, sidFresh);
    const fFlow = codexSessionFile(CFG.workspace, sidFlow);
    try {
      // 14a. 全新空会话（仅 user 消息未有回复，以及活会话 !found）-> 既无 contextTokens 也无 contextUnknown/contextEstimated/contextCleared
      persistCodexUserTurn({ cwd: CFG.workspace, sessionId: sidFresh, userText: "你好" });
      const freshTail = await latestTailMeta(fFresh);
      assert.equal(freshTail.contextTokens, null);
      assert.equal(freshTail.contextUnknown, false);
      assert.equal(freshTail.contextEstimated, false);
      const freshPage = await buildNativeSessionPage(fFresh, { id: sidFresh, title: "fresh", cwd: CFG.workspace, blockBudget: 20 });
      assert.equal(Object.hasOwn(freshPage, "contextTokens"), false);
      assert.equal(Object.hasOwn(freshPage, "contextUnknown"), false);
      assert.equal(Object.hasOwn(freshPage, "contextEstimated"), false);
      assert.equal(Object.hasOwn(freshPage, "contextCleared"), false);

      RUNS.set("r_live_fresh", {
        id: "r_live_fresh", sessionId: sidLiveFresh, cwd: CFG.workspace, ended: false, startedAt: Date.now(),
        log: [{ type: "run_start", runId: "r_live_fresh", sessionId: sidLiveFresh }],
      });
      const liveFresh = await callNativeSessionRoute(sidLiveFresh);
      assert.equal(liveFresh.status, 200);
      assert.equal(Object.hasOwn(liveFresh.json, "contextTokens"), false);
      assert.equal(Object.hasOwn(liveFresh.json, "contextUnknown"), false);
      assert.equal(Object.hasOwn(liveFresh.json, "contextEstimated"), false);
      assert.equal(Object.hasOwn(liveFresh.json, "contextCleared"), false);
      RUNS.delete("r_live_fresh");

      // 构造多轮历史以触发真实分页
      for (let i = 0; i < 6; i++) {
        persistCodexTurn({
          cwd: CFG.workspace, sessionId: sidFlow,
          userText: `问题 ${i + 1}`, assistantText: `回复 ${i + 1}：${"内容 ".repeat(20)}`,
          model: "gpt-5.4", usage: { input_tokens: 10000 + i * 5000, output_tokens: 300, context_tokens: 10300 + i * 5000 },
        });
      }

      // 14b. 压缩后未知
      persistCodexCompactRecord({
        cwd: CFG.workspace, sessionId: sidFlow, preTokens: 35300, postTokens: null,
        estimated: false, usageSource: "unknown", onlyIfExists: true,
      });
      const pUnknown = await buildNativeSessionPage(fFlow, { id: sidFlow, title: "flow", cwd: CFG.workspace, blockBudget: 12 });
      assert.equal(Object.hasOwn(pUnknown, "contextTokens"), false);
      assert.equal(pUnknown.contextCleared, true);
      assert.equal(pUnknown.contextUnknown, true);
      assert.equal(Object.hasOwn(pUnknown, "contextEstimated"), false);

      // 历史旧页 (?before=...) 不得泄露四态字段
      assert.equal(pUnknown.hasMore, true);
      const older = await buildNativeSessionPage(fFlow, { id: sidFlow, title: "flow", cwd: CFG.workspace, before: pUnknown.cursor, blockBudget: 12 });
      assert.equal(Object.hasOwn(older, "contextTokens"), false);
      assert.equal(Object.hasOwn(older, "contextCleared"), false);
      assert.equal(Object.hasOwn(older, "contextUnknown"), false);
      assert.equal(Object.hasOwn(older, "contextEstimated"), false);

      // 14c. 压缩后估算
      persistCodexCompactRecord({
        cwd: CFG.workspace, sessionId: sidFlow, preTokens: 35300, postTokens: 3200,
        estimated: true, usageSource: "estimated", onlyIfExists: true,
      });
      const pEst = await buildNativeSessionPage(fFlow, { id: sidFlow, title: "flow", cwd: CFG.workspace, blockBudget: 12 });
      assert.equal(pEst.contextTokens, 3200);
      assert.equal(pEst.contextEstimated, true);
      assert.equal(Object.hasOwn(pEst, "contextCleared"), false);
      assert.equal(Object.hasOwn(pEst, "contextUnknown"), false);

      // 14d. 真实用量
      persistCodexTurn({
        cwd: CFG.workspace, sessionId: sidFlow, userText: "继续", assistantText: "完成。",
        model: "gpt-5.4", usage: { input_tokens: 3300, output_tokens: 200, context_tokens: 3500 },
      });
      const pActual = await buildNativeSessionPage(fFlow, { id: sidFlow, title: "flow", cwd: CFG.workspace, blockBudget: 12 });
      assert.equal(pActual.contextTokens, 3500);
      assert.equal(Object.hasOwn(pActual, "contextEstimated"), false);
      assert.equal(Object.hasOwn(pActual, "contextCleared"), false);
      assert.equal(Object.hasOwn(pActual, "contextUnknown"), false);
    } finally {
      cleanupFiles([fFresh, fFlow], [sidFresh, sidLiveFresh, sidFlow]);
    }
  });

  it("15. A1/A2/A3 幂等（ABCC & ABCLL）：重复 item/completed 或重复 thread/compacted 不清估算、不发第二次完成", async () => {
    for (const mode of ["ABCC", "ABCLL"]) {
      const sid = `cmp_s15_${mode}_${Date.now()}`;
      const file = codexSessionFile(CFG.workspace, sid);
      const events = [];
      const offBus = onPublish((ev) => events.push(ev));
      let compactCalls = 0;
      let turnStartCalls = 0;
      try {
        persistCodexTurn({
          cwd: CFG.workspace, sessionId: sid, userText: "u", assistantText: "a",
          model: "gpt-5.4", usage: { input_tokens: 149300, output_tokens: 700, context_tokens: 150000 },
        });
        rebindPorts({
          ...CODEX_ENGINE_PORTS,
          pool: {
            ...CODEX_ENGINE_PORTS.pool,
            compactThread: async (opts) => {
              const client = makeFakeAsyncClient({
                onCompact: () => {
                  compactCalls++;
                  setTimeout(() => {
                    client.emitNotif("turn/started", { threadId: opts.sessionId, turn: { id: "t15" } });
                    client.emitNotif("item/started", { threadId: opts.sessionId, turnId: "t15", item: { id: "c1", type: "contextCompaction" } });
                    client.emitNotif("thread/tokenUsage/updated", { threadId: opts.sessionId, turnId: "t15", tokenUsage: USAGE_A });
                    client.emitNotif("thread/tokenUsage/updated", { threadId: opts.sessionId, turnId: "t15", tokenUsage: makeRecomputeB(3200) });
                    client.emitNotif("item/completed", { threadId: opts.sessionId, turnId: "t15", item: { id: "c1", type: "contextCompaction" } });
                    if (mode === "ABCC") {
                      client.emitNotif("item/completed", { threadId: opts.sessionId, turnId: "t15", item: { id: "c1", type: "contextCompaction" } });
                    } else {
                      client.emitNotif("thread/compacted", { threadId: opts.sessionId, turnId: "t15" });
                      client.emitNotif("thread/compacted", { threadId: opts.sessionId, turnId: "t15" });
                    }
                    client.emitNotif("turn/completed", { threadId: opts.sessionId, turn: { id: "t15", status: "completed" } });
                  }, 10);
                  return {};
                },
              });
              client.turnStart = async () => { turnStartCalls++; return {}; };
              return await CODEX_ENGINE_PORTS.pool.compactThread({ ...opts, client });
            },
          },
        });
        await startRun({ id: `r_${sid}`, message: "/compact", sessionId: sid, cwd: CFG.workspace, at: Date.now() });
        assert.equal(compactCalls, 1, `${mode}: 只能调用 1 次 threadCompact`);
        assert.equal(turnStartCalls, 0, `${mode}: 绝不可触发额外模型请求`);
        const cmpEvs = events.filter((e) => e.type === "compacted" && e.runId === `r_${sid}`);
        assert.equal(cmpEvs.length, 1, `${mode}: 只允许发 1 次 compacted`);
        assert.equal(cmpEvs[0].post, 3200);
        assert.equal(cmpEvs[0].estimated, true);
        const tail = await latestTailMeta(file);
        assert.equal(tail.contextTokens, 3200);
        assert.equal(tail.contextEstimated, true);
        assert.equal(tail.contextUnknown, false);
        const page = await buildNativeSessionPage(file, { id: sid, title: mode, cwd: CFG.workspace, blockBudget: 40 });
        assert.equal(page.contextTokens, 3200);
        assert.equal(page.contextEstimated, true);
      } finally {
        offBus();
        rebindPorts(null);
        cleanupFiles([file], [sid]);
      }

      // 轮内转译 + 活页验证
      const st = createCodexEventState({ threadId: `thr_inline_${mode}` });
      const evs = [];
      const emit = (e) => evs.push(e);
      translateCodexNotification("turn/started", { threadId: `thr_inline_${mode}`, turn: { id: "t15_in" } }, st, emit);
      translateCodexNotification("item/started", { threadId: `thr_inline_${mode}`, turnId: "t15_in", item: { id: "c1", type: "contextCompaction" } }, st, emit);
      translateCodexNotification("thread/tokenUsage/updated", { threadId: `thr_inline_${mode}`, turnId: "t15_in", tokenUsage: USAGE_A }, st, emit);
      translateCodexNotification("thread/tokenUsage/updated", { threadId: `thr_inline_${mode}`, turnId: "t15_in", tokenUsage: makeRecomputeB(3200) }, st, emit);
      translateCodexNotification("item/completed", { threadId: `thr_inline_${mode}`, turnId: "t15_in", item: { id: "c1", type: "contextCompaction" } }, st, emit);
      if (mode === "ABCC") {
        translateCodexNotification("item/completed", { threadId: `thr_inline_${mode}`, turnId: "t15_in", item: { id: "c1", type: "contextCompaction" } }, st, emit);
      } else {
        translateCodexNotification("thread/compacted", { threadId: `thr_inline_${mode}`, turnId: "t15_in" }, st, emit);
        translateCodexNotification("thread/compacted", { threadId: `thr_inline_${mode}`, turnId: "t15_in" }, st, emit);
      }
      assert.equal(evs.filter((e) => e.type === "compact" && e.status === "completed").length, 1);
      assert.equal(st.usage?.context_tokens, 3200);
      assert.equal(st.usage?.context_estimated, true);
      const liveSid = `live_${mode}_${Date.now()}`;
      RUNS.set(`r_${liveSid}`, {
        id: `r_${liveSid}`, sessionId: liveSid, cwd: CFG.workspace, ended: false, startedAt: Date.now(),
        log: [{ type: "run_start", runId: `r_${liveSid}`, sessionId: liveSid }, ...evs.map((e) => ({ ...e, runId: `r_${liveSid}`, sessionId: liveSid }))],
      });
      const liveResp = await callNativeSessionRoute(liveSid);
      RUNS.delete(`r_${liveSid}`);
      assert.equal(liveResp.json.contextTokens, 3200);
      assert.equal(liveResp.json.contextEstimated, true);
    }
  });

  it("16. A1/A2/A3 重放保护与实际值优先（ABCA & ABCUB）：旧快照重放不回退 150k、实际值不被晚到估算覆盖、真实大值不误杀", async () => {
    // 16a. ABCA（命令入口 + JSONL 冷读 + 原生页）
    const sidA = `cmp_s16_abca_${Date.now()}`;
    const fA = codexSessionFile(CFG.workspace, sidA);
    const evA = [];
    const offA = onPublish((e) => evA.push(e));
    try {
      persistCodexTurn({
        cwd: CFG.workspace, sessionId: sidA, userText: "u", assistantText: "a",
        model: "gpt-5.4", usage: { input_tokens: 149300, output_tokens: 700, context_tokens: 150000 },
      });
      rebindPorts({
        ...CODEX_ENGINE_PORTS,
        pool: {
          ...CODEX_ENGINE_PORTS.pool,
          compactThread: async (opts) => {
            const client = makeFakeAsyncClient({
              onCompact: () => {
                setTimeout(() => {
                  client.emitNotif("turn/started", { threadId: opts.sessionId, turn: { id: "t16a" } });
                  client.emitNotif("item/started", { threadId: opts.sessionId, turnId: "t16a", item: { id: "c1", type: "contextCompaction" } });
                  client.emitNotif("thread/tokenUsage/updated", { threadId: opts.sessionId, turnId: "t16a", tokenUsage: USAGE_A });
                  client.emitNotif("thread/tokenUsage/updated", { threadId: opts.sessionId, turnId: "t16a", tokenUsage: makeRecomputeB(3200) });
                  client.emitNotif("item/completed", { threadId: opts.sessionId, turnId: "t16a", item: { id: "c1", type: "contextCompaction" } });
                  client.emitNotif("thread/tokenUsage/updated", { threadId: opts.sessionId, turnId: "t16a", tokenUsage: USAGE_A });
                  client.emitNotif("turn/completed", { threadId: opts.sessionId, turn: { id: "t16a", status: "completed" } });
                }, 10);
                return {};
              },
            });
            return await CODEX_ENGINE_PORTS.pool.compactThread({ ...opts, client });
          },
        },
      });
      await startRun({ id: `r_${sidA}`, message: "/compact", sessionId: sidA, cwd: CFG.workspace, at: Date.now() });
      const cmpEv = evA.find((e) => e.type === "compacted" && e.runId === `r_${sidA}`);
      assert.equal(cmpEv?.post, 3200, "ABCA: 旧快照 A 重放绝不可覆盖 3200");
      assert.equal(cmpEv?.estimated, true);
      const tailA = await latestTailMeta(fA);
      assert.equal(tailA.contextTokens, 3200);
      assert.equal(tailA.contextEstimated, true);
      const pageA = await buildNativeSessionPage(fA, { id: sidA, title: "abca", cwd: CFG.workspace, blockBudget: 40 });
      assert.equal(pageA.contextTokens, 3200);
      assert.equal(pageA.contextEstimated, true);
    } finally {
      offA();
      rebindPorts(null);
      cleanupFiles([fA], [sidA]);
    }

    // 16b. 轮内 ABCA 拒收重放，同时正常更大的后续真实用量（160k 且累计推进）不被误杀
    const stReplay = createCodexEventState({ threadId: "thr_s16_in" });
    const evsReplay = [];
    const emitR = (e) => evsReplay.push(e);
    translateCodexNotification("turn/started", { threadId: "thr_s16_in", turn: { id: "t16_in" } }, stReplay, emitR);
    translateCodexNotification("item/started", { threadId: "thr_s16_in", turnId: "t16_in", item: { id: "c1", type: "contextCompaction" } }, stReplay, emitR);
    translateCodexNotification("thread/tokenUsage/updated", { threadId: "thr_s16_in", turnId: "t16_in", tokenUsage: USAGE_A }, stReplay, emitR);
    translateCodexNotification("thread/tokenUsage/updated", { threadId: "thr_s16_in", turnId: "t16_in", tokenUsage: makeRecomputeB(3200) }, stReplay, emitR);
    translateCodexNotification("item/completed", { threadId: "thr_s16_in", turnId: "t16_in", item: { id: "c1", type: "contextCompaction" } }, stReplay, emitR);
    translateCodexNotification("thread/tokenUsage/updated", { threadId: "thr_s16_in", turnId: "t16_in", tokenUsage: USAGE_A }, stReplay, emitR);
    assert.equal(stReplay.usage?.context_tokens, 3200);
    assert.equal(stReplay.usage?.context_estimated, true);
    // 真实新回复（160k、非零分项、累计推进）必须被采信
    translateCodexNotification("thread/tokenUsage/updated", {
      threadId: "thr_s16_in", turnId: "t16_in",
      tokenUsage: {
        last: { totalTokens: 160000, inputTokens: 159000, outputTokens: 1000, cachedInputTokens: 0, reasoningOutputTokens: 0 },
        total: { totalTokens: 380000, inputTokens: 369000, outputTokens: 11000, cachedInputTokens: 0, reasoningOutputTokens: 0 },
      },
    }, stReplay, emitR);
    assert.equal(stReplay.usage?.context_tokens, 160000);
    assert.equal(Boolean(stReplay.usage?.context_estimated), false);

    // 16c. ABCUB：actual(3500) 后迟到 B(3200) 绝不降级
    const cCub = makeFakeAsyncClient({
      onCompact: () => {
        setTimeout(() => {
          cCub.emitNotif("turn/started", { threadId: "thr_s16_cub", turn: { id: "t16c" } });
          cCub.emitNotif("item/started", { threadId: "thr_s16_cub", turnId: "t16c", item: { id: "c1", type: "contextCompaction" } });
          cCub.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s16_cub", turnId: "t16c", tokenUsage: USAGE_A });
          cCub.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s16_cub", turnId: "t16c", tokenUsage: makeRecomputeB(3200) });
          cCub.emitNotif("item/completed", { threadId: "thr_s16_cub", turnId: "t16c", item: { id: "c1", type: "contextCompaction" } });
          cCub.emitNotif("thread/tokenUsage/updated", {
            threadId: "thr_s16_cub", turnId: "t16c",
            tokenUsage: { last: { totalTokens: 3500, inputTokens: 3100, outputTokens: 400 } },
          });
          cCub.emitNotif("thread/tokenUsage/updated", { threadId: "thr_s16_cub", turnId: "t16c", tokenUsage: makeRecomputeB(3200) });
          cCub.emitNotif("turn/completed", { threadId: "thr_s16_cub", turn: { id: "t16c", status: "completed" } });
        }, 10);
        return {};
      },
    });
    const rCub = await runCodexCompactOnClient({ client: cCub, threadId: "thr_s16_cub", timeoutMs: 2000 });
    assert.equal(rCub.ok, true);
    assert.equal(rCub.post, 3500);
    assert.equal(rCub.estimated, false);
    assert.equal(rCub.usageSource, "actual");
  });

  it("17. A1/A2/A3 累计隔离（ABCT/legacyTotal）、错轮围栏（ABCX）与原生活页同步（ABCD）", async () => {
    // 17a. legacyTotal: AC 后 thread/compacted 只带 total=220000 -> 保持 unknown，绝不写 220000
    const sidLeg = `cmp_s17_leg_${Date.now()}`;
    const fLeg = codexSessionFile(CFG.workspace, sidLeg);
    try {
      persistCodexTurn({
        cwd: CFG.workspace, sessionId: sidLeg, userText: "u", assistantText: "a",
        model: "gpt-5.4", usage: { input_tokens: 149300, output_tokens: 700, context_tokens: 150000 },
      });
      const cLeg = makeFakeAsyncClient({
        onCompact: () => {
          setTimeout(() => {
            cLeg.emitNotif("turn/started", { threadId: sidLeg, turn: { id: "t17l" } });
            cLeg.emitNotif("item/started", { threadId: sidLeg, turnId: "t17l", item: { id: "c1", type: "contextCompaction" } });
            cLeg.emitNotif("thread/tokenUsage/updated", { threadId: sidLeg, turnId: "t17l", tokenUsage: USAGE_A });
            cLeg.emitNotif("item/completed", { threadId: sidLeg, turnId: "t17l", item: { id: "c1", type: "contextCompaction" } });
            cLeg.emitNotif("thread/compacted", {
              threadId: sidLeg, turnId: "t17l",
              tokenUsage: { total: { totalTokens: 220000, inputTokens: 210000, outputTokens: 10000 } },
            });
            cLeg.emitNotif("turn/completed", { threadId: sidLeg, turn: { id: "t17l", status: "completed" } });
          }, 10);
          return {};
        },
      });
      const rLeg = await CODEX_ENGINE_PORTS.pool.compactThread({ sessionId: sidLeg, cwd: CFG.workspace, preCompactCtx: 150000, client: cLeg });
      assert.equal(rLeg.ok, true);
      assert.equal(rLeg.post, null);
      assert.equal(rLeg.usageSource, "unknown");
      const pageLeg = await buildNativeSessionPage(fLeg, { id: sidLeg, title: "leg", cwd: CFG.workspace, blockBudget: 40 });
      assert.equal(Object.hasOwn(pageLeg, "contextTokens"), false);
      assert.equal(pageLeg.contextUnknown, true);
    } finally {
      cleanupFiles([fLeg], [sidLeg]);
    }

    // 17b. 轮内 ABCT + ABCX：累计 total=220000 与错轮 turnId="t_old" 均绝不写回 state.usage 或发 usage 事件
    const st = createCodexEventState({ threadId: "thr_s17_in" });
    const evs = [];
    const emit = (e) => evs.push(e);
    translateCodexNotification("turn/started", { threadId: "thr_s17_in", turn: { id: "t17_cur" } }, st, emit);
    translateCodexNotification("item/started", { threadId: "thr_s17_in", turnId: "t17_cur", item: { id: "c1", type: "contextCompaction" } }, st, emit);
    translateCodexNotification("thread/tokenUsage/updated", { threadId: "thr_s17_in", turnId: "t17_cur", tokenUsage: USAGE_A }, st, emit);
    translateCodexNotification("thread/tokenUsage/updated", { threadId: "thr_s17_in", turnId: "t17_cur", tokenUsage: makeRecomputeB(3200) }, st, emit);
    translateCodexNotification("item/completed", { threadId: "thr_s17_in", turnId: "t17_cur", item: { id: "c1", type: "contextCompaction" } }, st, emit);
    const evCountAfterC = evs.length;
    translateCodexNotification("thread/tokenUsage/updated", {
      threadId: "thr_s17_in", turnId: "t17_cur",
      tokenUsage: { total: { totalTokens: 220000, inputTokens: 210000, outputTokens: 10000 } },
    }, st, emit);
    assert.equal(translateCodexNotification("thread/tokenUsage/updated", {
      threadId: "thr_s17_in", turnId: "t17_old", tokenUsage: USAGE_A,
    }, st, emit), false);
    assert.equal(evs.length, evCountAfterC, "ABCT 与 ABCX 均不可发出虚假 usage 事件");
    assert.equal(st.usage?.context_tokens, 3200);
    assert.equal(st.usage?.context_estimated, true);

    // 17c. ABCD：thread/compacted 携带 postTokens=3711 -> 完成仍为 1 次，且实时同步 state.usage 与原生活页为 3711(非估算)
    translateCodexNotification("thread/compacted", { threadId: "thr_s17_in", turnId: "t17_cur", postTokens: 3711 }, st, emit);
    assert.equal(evs.filter((e) => e.type === "compact" && e.status === "completed").length, 1);
    assert.equal(st.usage?.context_tokens, 3711);
    assert.equal(Boolean(st.usage?.context_estimated), false);
    const liveSid = `live_abcd_${Date.now()}`;
    RUNS.set(`r_${liveSid}`, {
      id: `r_${liveSid}`, sessionId: liveSid, cwd: CFG.workspace, ended: false, startedAt: Date.now(),
      log: [{ type: "run_start", runId: `r_${liveSid}`, sessionId: liveSid }, ...evs.map((e) => ({ ...e, runId: `r_${liveSid}`, sessionId: liveSid }))],
    });
    const liveAbcd = await callNativeSessionRoute(liveSid);
    RUNS.delete(`r_${liveSid}`);
    assert.equal(liveAbcd.json.contextTokens, 3711);
    assert.equal(Object.hasOwn(liveAbcd.json, "contextEstimated"), false);
  });

  it("18. A1 开始态与确认完成分离：仅有 item/started + A/B 缺 C/L 时 turn/completed 不伪造 compacted:true", async () => {
    const sid = `cmp_s18_startonly_${Date.now()}`;
    const file = codexSessionFile(CFG.workspace, sid);
    const events = [];
    const offBus = onPublish((e) => events.push(e));
    let compactCalls = 0;
    let turnStartCalls = 0;
    try {
      persistCodexTurn({
        cwd: CFG.workspace, sessionId: sid, userText: "u", assistantText: "a",
        model: "gpt-5.4", usage: { input_tokens: 149300, output_tokens: 700, context_tokens: 150000 },
      });
      rebindPorts({
        ...CODEX_ENGINE_PORTS,
        pool: {
          ...CODEX_ENGINE_PORTS.pool,
          compactThread: async (opts) => {
            const client = makeFakeAsyncClient({
              onCompact: () => {
                compactCalls++;
                setTimeout(() => {
                  client.emitNotif("turn/started", { threadId: opts.sessionId, turn: { id: "t18" } });
                  client.emitNotif("item/started", { threadId: opts.sessionId, turnId: "t18", item: { id: "c1", type: "contextCompaction" } });
                  client.emitNotif("thread/tokenUsage/updated", { threadId: opts.sessionId, turnId: "t18", tokenUsage: USAGE_A });
                  client.emitNotif("thread/tokenUsage/updated", { threadId: opts.sessionId, turnId: "t18", tokenUsage: makeRecomputeB(3200) });
                  client.emitNotif("turn/completed", { threadId: opts.sessionId, turn: { id: "t18", status: "completed" } });
                }, 10);
                return {};
              },
            });
            client.turnStart = async () => { turnStartCalls++; return {}; };
            return await CODEX_ENGINE_PORTS.pool.compactThread({ ...opts, client });
          },
        },
      });
      await startRun({ id: `r_${sid}`, message: "/compact", sessionId: sid, cwd: CFG.workspace, at: Date.now() });
      assert.equal(compactCalls, 1);
      assert.equal(turnStartCalls, 0);
      assert.equal(events.some((e) => e.type === "compacted" && e.runId === `r_${sid}`), false, "仅有开始态绝不可发出 compacted");
      assert.equal(events.some((e) => e.type === "error" && e.runId === `r_${sid}`), true, "缺完成确认应发出 error");
      assert.equal(await latestContextTokens(file), 150000, "未确认压缩绝不可写入 compact_boundary 或清零上下文");
    } finally {
      offBus();
      rebindPorts(null);
      cleanupFiles([file], [sid]);
    }
  });
});
