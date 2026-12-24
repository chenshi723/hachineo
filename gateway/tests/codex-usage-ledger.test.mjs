// Codex 用量与计费账本回归测试：真实 rollout 扫描/补算、三重算术防失真、67e3c56 四不变量、限流与 80% 压缩提示
import "../gw/config.mjs";
import { describe, it } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";

const GW_URL = new URL("../gw/", import.meta.url).href;

function makeSandbox(prefix = "codex-ledger-") {
  const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), prefix)));
  const home = path.join(root, "home");
  const workspace = path.join(root, "workspace");
  const codexHome = path.join(home, ".codex");
  fs.mkdirSync(home, { recursive: true });
  fs.mkdirSync(workspace, { recursive: true });
  fs.mkdirSync(path.join(codexHome, "sessions"), { recursive: true });
  return { root, home, workspace, codexHome };
}

function runInSandbox(box, code) {
  const runtimeEnv = Object.fromEntries(Object.entries(process.env).filter(([k]) => /^(?:LD_|ANDROID_|TERMUX_)/.test(k)));
  const env = {
    ...runtimeEnv,
    HOME: box.home,
    CCAPP_HOME: box.home,
    CCAPP_TEST: "1",
    CCAPP_ENGINE: "codex",
    APP_ENGINE: "codex",
    CODEX_HOME: box.codexHome,
    CCAPP_TMP: box.root,
    TMPDIR: box.root,
    TZ: "UTC",
    CCAPP_WORKSPACE: box.workspace,
    CCAPP_RUNTIME: path.join(box.root, "runtime"),
    CCAPP_PREFIX: path.join(box.root, "prefix"),
  };
  const r = spawnSync(process.execPath, ["--input-type=module", "-e", code], {
    cwd: box.home,
    env,
    encoding: "utf8",
    timeout: 30_000,
  });
  assert.ifError(r.error);
  assert.equal(r.status, 0, `stderr:\n${r.stderr}\nstdout:\n${r.stdout}`);
  const lines = r.stdout.trim().split("\n").filter(Boolean);
  return lines.length ? JSON.parse(lines[lines.length - 1]) : null;
}

function writeRollout(codexHome, relPath, records) {
  const fp = path.join(codexHome, "sessions", relPath);
  fs.mkdirSync(path.dirname(fp), { recursive: true });
  fs.writeFileSync(fp, records.map((r) => JSON.stringify(r)).join("\n") + "\n", "utf8");
  return fp;
}

describe("Codex usage ledger, rollout scanner, 67e3c56 invariants & run-settle", () => {
  it("scans rollouts incrementally with exact O(N) linear deltas, no cached double-count, and real BILL entries", () => {
    const box = makeSandbox("codex-linear-");
    try {
      const t0 = Math.floor((Date.now() - 2 * 3600e3) / 3600e3) * 3600e3;
      const sid = "11111111-1111-4111-8111-111111111111";
      const fp = writeRollout(box.codexHome, `2026/06/01/rollout-2026-06-01T10-00-00-${sid}.jsonl`, [
        { timestamp: new Date(t0).toISOString(), type: "session_meta", payload: { id: sid, cwd: box.workspace, model_provider: "openai" } },
        { timestamp: new Date(t0 + 1000).toISOString(), type: "turn_context", payload: { turn_id: "t1", model: "gpt-5.4" } },
        // Turn 1: 1000 input (800 cached -> 200 uncached), 200 out
        {
          timestamp: new Date(t0 + 2000).toISOString(),
          type: "event_msg",
          payload: {
            type: "token_count",
            info: {
              total_token_usage: { input_tokens: 1000, cached_input_tokens: 800, output_tokens: 200, reasoning_output_tokens: 50 },
              last_token_usage: { input_tokens: 1000, cached_input_tokens: 800, output_tokens: 200, reasoning_output_tokens: 50 },
              model_context_window: 272000,
            },
            rate_limits: { limit_id: "codex", primary: { used_percent: 35, window_minutes: 300, resets_at: 1800000000 } },
          },
        },
        // Turn 2: cumulative total grows by +1500 in (+1000 cached, +500 uncached), +150 out
        {
          timestamp: new Date(t0 + 4000).toISOString(),
          type: "event_msg",
          payload: {
            type: "token_count",
            info: {
              total_token_usage: { input_tokens: 2500, cached_input_tokens: 1800, output_tokens: 350 },
              last_token_usage: { input_tokens: 1500, cached_input_tokens: 1000, output_tokens: 150 },
            },
          },
        },
        // Duplicate Turn 2 snapshot (must yield 0 delta)
        {
          timestamp: new Date(t0 + 4100).toISOString(),
          type: "event_msg",
          payload: {
            type: "token_count",
            info: {
              total_token_usage: { input_tokens: 2500, cached_input_tokens: 1800, output_tokens: 350 },
              last_token_usage: { input_tokens: 1500, cached_input_tokens: 1000, output_tokens: 150 },
            },
          },
        },
        // Turn 3: ONLY total_token_usage (no last_token_usage): +2000 in (+1400 cached, +600 uncached), +250 out
        {
          timestamp: new Date(t0 + 6000).toISOString(),
          type: "event_msg",
          payload: {
            type: "token_count",
            info: {
              total_token_usage: { input_tokens: 4500, cached_input_tokens: 3200, output_tokens: 600 },
            },
          },
        },
      ]);

      const res1 = runInSandbox(box, `
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const UL = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});
        const r1 = await CU.scanCodexRollouts();
        const r2 = await CU.scanCodexRollouts();
        CU.flushCodexUsageState(true);
        const snap = UL.getUsageSnapshot("quarter");
        const rl = CU.getLastCodexRateLimits();
        console.log(JSON.stringify({ r1, r2, snap, rl }));
      `);

      assert.equal(res1.r1.ok, true);
      assert.equal(res1.r1.convs, 1);
      assert.equal(res1.r1.addedUsageSteps, 3, "Duplicate snapshot must be ignored");
      assert.equal(res1.r1.addedBillSteps, 3);
      assert.equal(res1.r2.addedUsageSteps, 0, "Second scan must be incremental no-op");
      assert.equal(res1.r2.addedBillSteps, 0);

      const q = Object.values(res1.snap.quarters)[0];
      assert.equal(q.i, 4500, "Linear O(N) total input (NOT O(N^2) and NOT input+cached)");
      assert.equal(q.c, 3200, "Cached subset must match cumulative total");
      assert.equal(q.o, 600, "Output must match cumulative total");
      assert.equal(q.mt["gpt-5.4"], 5100, "Model total = 4500 + 600 = 5100");
      assert.equal(res1.rl.rateLimits.primary.usedPercent, 35);
      assert.equal(res1.rl.rateLimits.primary.durationLabel, "5h");

      // Check real BILL entry on disk: uncachedIn = 4500 - 3200 = 1300, out = 600, cached = 3200
      const bill = JSON.parse(fs.readFileSync(path.join(box.home, "ccapp-billing.json"), "utf8"));
      assert.ok(bill["codex-openai"], "openai provider must classify to codex-openai BILL bucket");
      const [billHour, uncachedIn, outTok, cachedTok] = bill["codex-openai"].tok[0];
      assert.equal(billHour, Math.floor(t0 / 3600e3) * 3600e3);
      assert.equal(uncachedIn, 1300, "BILL uncached input = 4500 - 3200 = 1300");
      assert.equal(outTok, 600);
      assert.equal(cachedTok, 3200);

      // Append Turn 4 (+500 in, +300 cached, +100 out) and verify incremental delta
      fs.appendFileSync(fp, JSON.stringify({
        timestamp: new Date(t0 + 8000).toISOString(),
        type: "event_msg",
        payload: {
          type: "token_count",
          info: { total_token_usage: { input_tokens: 5000, cached_input_tokens: 3500, output_tokens: 700 } },
        },
      }) + "\n");

      const res2 = runInSandbox(box, `
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const UL = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});
        const r3 = await CU.scanCodexRollouts();
        CU.flushCodexUsageState(true);
        console.log(JSON.stringify({ r3, snap: UL.getUsageSnapshot("quarter") }));
      `);
      assert.equal(res2.r3.addedUsageSteps, 1);
      const q2 = Object.values(res2.snap.quarters)[0];
      assert.equal(q2.i, 5000);
      assert.equal(q2.c, 3500);
      assert.equal(q2.o, 700);
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("handles cached_input_tokens=800 out of input_tokens=1000 as 200 uncached + 800 cached = 1000 total across rollout, RPC, JSONL & usageMeter", () => {
    const box = makeSandbox("codex-cache-");
    try {
      const out = runInSandbox(box, `
        const UJ = await import(${JSON.stringify(GW_URL + "usage-jsonl.mjs")});
        const U = await import(${JSON.stringify(GW_URL + "usage.mjs")});
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const UL = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});

        // 1. splitUsageTokens & buildClaudeTurn (OpenAI/Codex vs Anthropic)
        const codexTurn = UJ.buildClaudeTurn("m-codex", 1700000000000, "gpt-5.4", { input_tokens: 1000, cached_input_tokens: 800, output_tokens: 200 });
        const claudeTurn = UJ.buildClaudeTurn("m-claude", 1700000000000, "claude-opus", { input_tokens: 200, cache_read_input_tokens: 800, cache_creation_input_tokens: 0, output_tokens: 200 });

        // 2. usageMeter with OpenAI/Codex cached_input_tokens
        const meterSum = { i: 0, o: 0, c: 0 };
        const m = U.usageMeter({
          sid: () => "s-meter",
          model: () => "gpt-5.4",
          add: (d) => { meterSum.i += d.i || 0; meterSum.o += d.o || 0; meterSum.c += d.c || 0; },
        });
        m.result({ usage: { input_tokens: 1000, cached_input_tokens: 800, output_tokens: 200 } }, true);
        m.close();

        // 3. recordCodexRpcFallbackUsage with OpenAI cached_input_tokens
        const bills = [];
        const ok = CU.recordCodexRpcFallbackUsage({
          convId: "c-cache",
          turnId: "t-cache-1",
          providerId: "codex-openai",
          model: "gpt-5.4",
          usage: { input_tokens: 1000, cached_input_tokens: 800, output_tokens: 200 },
          billAdd: (pid, d) => bills.push({ pid, d }),
        });
        CU.flushCodexUsageState(true);
        const snap = UL.getUsageSnapshot("quarter");
        console.log(JSON.stringify({ codexTurn, claudeTurn, meterSum, ok, bills, snap }));
      `);

      assert.equal(out.codexTurn.in, 200);
      assert.equal(out.codexTurn.cache, 800);
      assert.equal(out.codexTurn.in + out.codexTurn.cache, 1000);
      assert.equal(out.claudeTurn.in, 200);
      assert.equal(out.claudeTurn.cache, 800);
      assert.deepEqual(out.meterSum, { i: 1000, o: 200, c: 800 });
      assert.equal(out.ok, true);
      assert.deepEqual(out.bills, [{ pid: "codex-openai", d: { i: 1000, o: 200, c: 800 } }]);
      const q = Object.values(out.snap.quarters)[0];
      assert.equal(q.i, 1000, "Total input must be 1000, NOT 1800");
      assert.equal(q.c, 800);
      assert.equal(q.o, 200);
      assert.equal(q.mt["gpt-5.4"], 1200);
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("enforces 67e3c56 Invariant #1: scans >250 rollout files without 200-file truncation and increments cleanly", () => {
    const box = makeSandbox("codex-inv1-");
    try {
      const baseTs = Date.UTC(2026, 6, 1, 12, 0, 0);
      const count = 260;
      let lastSid = "";
      for (let i = 0; i < count; i++) {
        const hex = i.toString(16).padStart(12, "0");
        const sid = `22222222-2222-4222-8222-${hex}`;
        lastSid = sid;
        const day = String((i % 28) + 1).padStart(2, "0");
        writeRollout(box.codexHome, `2026/07/${day}/rollout-2026-07-${day}T12-00-00-${sid}.jsonl`, [
          { timestamp: new Date(baseTs + i * 1000).toISOString(), type: "session_meta", payload: { id: sid, model_provider: "codex-chatgpt" } },
          {
            timestamp: new Date(baseTs + i * 1000 + 500).toISOString(),
            type: "event_msg",
            payload: { type: "token_count", info: { total_token_usage: { input_tokens: 100, cached_input_tokens: 40, output_tokens: 20 } } },
          },
        ]);
      }

      const out = runInSandbox(box, `
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const UL = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});
        const hasLastBefore = CU.hasCodexTranscript(${JSON.stringify(lastSid)});
        const r1 = await CU.scanCodexRollouts();
        const r2 = await CU.scanCodexRollouts();
        CU.flushCodexUsageState(true);
        const snap = UL.getUsageSnapshot("quarter");
        let sumI = 0, sumC = 0, sumO = 0;
        for (const b of Object.values(snap.quarters)) { sumI += b.i; sumC += b.c; sumO += b.o; }
        console.log(JSON.stringify({ hasLastBefore, r1, r2, sumI, sumC, sumO, meta: CU.getCodexUsageStateMeta() }));
      `);

      assert.equal(out.hasLastBefore, true, "hasCodexTranscript must find file #260 (no 200-file cap)");
      assert.equal(out.r1.files, 260);
      assert.equal(out.r1.convs, 260);
      assert.equal(out.r1.addedUsageSteps, 260);
      assert.equal(out.r1.addedBillSteps, 260);
      assert.equal(out.r2.addedUsageSteps, 0);
      assert.equal(out.sumI, 26000);
      assert.equal(out.sumC, 10400);
      assert.equal(out.sumO, 5200);
      assert.equal(out.meta.fileCursorCount, 260);
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("enforces 67e3c56 Invariant #2: >600 turns NEVER replay or truncate (no slice(-500) bug)", () => {
    const box = makeSandbox("codex-inv2-");
    try {
      const sid = "33333333-3333-4333-8333-333333333333";
      const baseTs = Date.UTC(2026, 7, 1, 8, 0, 0);
      const turns = 650;
      const recs = [
        { timestamp: new Date(baseTs).toISOString(), type: "session_meta", payload: { id: sid, model_provider: "codex-openai" } },
      ];
      for (let i = 1; i <= turns; i++) {
        recs.push({
          timestamp: new Date(baseTs + i * 1000).toISOString(),
          type: "event_msg",
          payload: {
            type: "token_count",
            info: {
              total_token_usage: { input_tokens: i * 10, cached_input_tokens: i * 4, output_tokens: i * 2 },
              last_token_usage: { input_tokens: 10, cached_input_tokens: 4, output_tokens: 2 },
            },
          },
        });
      }
      writeRollout(box.codexHome, `2026/08/01/rollout-2026-08-01T08-00-00-${sid}.jsonl`, recs);

      const out = runInSandbox(box, `
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const UL = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});
        const r1 = await CU.scanCodexRollouts();
        const r2 = await CU.scanCodexRollouts();
        const imp = await CU.importCodexHistory();

        // Also test recordCodexTurns (>600 keys) & recordCodexRpcFallbackUsage (>600 turns)
        const keys = [];
        for (let i = 0; i < 650; i++) keys.push("a:turn-" + i);
        CU.recordCodexTurns(new Map([["sid-many-turns", keys]]));
        const turnSet = CU.getCodexTurns("sid-many-turns");

        for (let i = 0; i < 620; i++) {
          CU.recordCodexRpcFallbackUsage({ convId: "sid-rpc-many", turnId: "rpc-" + i, iTok: 10, oTok: 2, cTok: 4 });
        }
        const replayZero = CU.recordCodexRpcFallbackUsage({ convId: "sid-rpc-many", turnId: "rpc-0", iTok: 10, oTok: 2, cTok: 4 });
        CU.flushCodexUsageState(true);

        const snap = UL.getUsageSnapshot("quarter");
        let sidTok = 0;
        for (const b of Object.values(snap.quarters)) sidTok += (b.st[${JSON.stringify(sid)}] || 0);
        console.log(JSON.stringify({
          r1, r2, imp, sidTok,
          turnSetSize: turnSet.size,
          hasTurn0: turnSet.has("a:turn-0"),
          hasTurn649: turnSet.has("a:turn-649"),
          replayZero,
        }));
      `);

      assert.equal(out.r1.addedUsageSteps, 650);
      assert.equal(out.r2.addedUsageSteps, 0);
      assert.equal(out.imp.addedUsageSteps, 0, "importCodexHistory must NOT replay any of the 650 turns");
      assert.equal(out.sidTok, 650 * 12, "Exact linear sum: 650 * (10 in + 2 out)");
      assert.equal(out.turnSetSize, 650, "recordCodexTurns must retain all 650 keys (no slice(-500))");
      assert.equal(out.hasTurn0, true, "Earliest turn key must not be evicted");
      assert.equal(out.hasTurn649, true);
      assert.equal(out.replayZero, false, "RPC turn-0 must still be deduplicated after 620 turns");
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("enforces 67e3c56 Invariant #3: advanceCodexToEof clears stale state, sets ledgerCoveredUntilMs, and cold-start never double-imports", () => {
    const box = makeSandbox("codex-inv3-");
    try {
      const sid = "44444444-4444-4444-8444-444444444444";
      const t1 = Date.now() - 120_000;
      const tClear = Date.now() - 60_000;
      const tAfter = Date.now() - 10_000;
      const fp = writeRollout(box.codexHome, `2026/08/10/rollout-2026-08-10T01-00-00-${sid}.jsonl`, [
        { timestamp: new Date(t1).toISOString(), type: "session_meta", payload: { id: sid, model_provider: "codex-chatgpt" } },
        {
          timestamp: new Date(t1 + 1000).toISOString(),
          type: "event_msg",
          payload: { type: "token_count", info: { total_token_usage: { input_tokens: 1000, cached_input_tokens: 500, output_tokens: 100 } } },
        },
      ]);

      // Part A: advanceCodexToEof clears receipts & turns, advances cursor to EOF, sets ledgerCoveredUntilMs
      const partA = runInSandbox(box, `
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const UL = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});
        CU.recordCodexRpcFallbackUsage({ convId: "stale-c", turnId: "stale-t", iTok: 50, oTok: 10, cTok: 0 });
        CU.recordCodexTurns(new Map([["stale-c", ["a:stale"]]]));
        UL.clearUsageLedger({ all: true, now: ${tClear} });
        const adv = CU.advanceCodexToEof({ clearedAt: ${tClear} });
        const metaAfterAdv = CU.getCodexUsageStateMeta();
        const turnsAfterAdv = CU.getCodexTurns("stale-c").size;
        const scanAfterAdv = await CU.scanCodexRollouts();
        CU.flushCodexUsageState(true);
        console.log(JSON.stringify({ adv, metaAfterAdv, turnsAfterAdv, scanAfterAdv }));
      `);

      assert.equal(partA.adv.ok, true);
      assert.equal(partA.adv.filesAdvanced, 1);
      assert.equal(partA.metaAfterAdv.receiptCount, 0, "Stale receipts must be cleared");
      assert.equal(partA.turnsAfterAdv, 0, "Stale turns must be cleared");
      assert.ok(partA.metaAfterAdv.ledgerCoveredUntilMs >= tClear, "ledgerCoveredUntilMs must be set");
      assert.equal(partA.scanAfterAdv.addedUsageSteps, 0, "Pre-EOF rollout must not be scanned after advanceCodexToEof");

      // Add a late-arriving OLD rollout file (ts <= tClear) AND append a NEW turn (ts = tAfter > tClear)
      const oldSid = "44444444-4444-4444-8444-999999999999";
      writeRollout(box.codexHome, `2026/08/09/rollout-2026-08-09T01-00-00-${oldSid}.jsonl`, [
        { timestamp: new Date(t1).toISOString(), type: "session_meta", payload: { id: oldSid, model_provider: "codex-chatgpt" } },
        {
          timestamp: new Date(t1 + 500).toISOString(),
          type: "event_msg",
          payload: { type: "token_count", info: { total_token_usage: { input_tokens: 9999, cached_input_tokens: 0, output_tokens: 999 } } },
        },
      ]);
      fs.appendFileSync(fp, JSON.stringify({
        timestamp: new Date(tAfter).toISOString(),
        type: "event_msg",
        payload: { type: "token_count", info: { total_token_usage: { input_tokens: 1600, cached_input_tokens: 800, output_tokens: 180 } } },
      }) + "\n");

      const partB = runInSandbox(box, `
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const UL = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});
        const r = await CU.scanCodexRollouts();
        CU.flushCodexUsageState(true);
        const snap = UL.getUsageSnapshot("quarter");
        let sumI = 0, sumC = 0, sumO = 0;
        for (const b of Object.values(snap.quarters)) { sumI += b.i; sumC += b.c; sumO += b.o; }
        console.log(JSON.stringify({ r, sumI, sumC, sumO, batchId: UL.getUsageLastBrainBatchId() }));
      `);

      assert.equal(partB.r.addedUsageSteps, 1, "Only post-EOF turn must be counted; pre-cutoff file must be skipped");
      assert.equal(partB.sumI, 600, "Delta = 1600 - 1000 = 600");
      assert.equal(partB.sumC, 300, "Cached delta = 800 - 500 = 300");
      assert.equal(partB.sumO, 80, "Output delta = 180 - 100 = 80");
      assert.ok(partB.batchId, "Committed batch must persist lastBrainBatchId");

      // Part C: Delete codex usage state cache (cold-start state loss!) -> must NOT double-import covered history
      fs.rmSync(path.join(box.home, ".cache", "ccapp-codex-usage-state.json"), { force: true });
      const tFuture = Date.now() + 5000;
      fs.appendFileSync(fp, JSON.stringify({
        timestamp: new Date(tFuture).toISOString(),
        type: "event_msg",
        payload: { type: "token_count", info: { total_token_usage: { input_tokens: 2000, cached_input_tokens: 1000, output_tokens: 220 } } },
      }) + "\n");

      const partC = runInSandbox(box, `
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const UL = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});
        const r = await CU.scanCodexRollouts();
        CU.flushCodexUsageState(true);
        const snap = UL.getUsageSnapshot("quarter");
        let sumI = 0, sumO = 0;
        for (const b of Object.values(snap.quarters)) { sumI += b.i; sumO += b.o; }
        console.log(JSON.stringify({ r, sumI, sumO, meta: CU.getCodexUsageStateMeta() }));
      `);

      assert.ok(partC.meta.ledgerCoveredUntilMs > 0, "Cold start must restore ledgerCoveredUntilMs from lastBrainBatchId");
      assert.equal(partC.r.addedUsageSteps, 1, "Only the new post-batch turn may be counted after state loss");
      assert.equal(partC.sumI, 600 + 400, "Previous 600 + new delta (2000 - 1600 = 400) = 1000 (ZERO double-import)");
      assert.equal(partC.sumO, 80 + 40);
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("enforces 67e3c56 Invariant #4: accurately classifies all 4 Codex provider channels into BILL", () => {
    const box = makeSandbox("codex-inv4-");
    try {
      const ts = Math.floor((Date.now() - 3 * 3600e3) / 3600e3) * 3600e3;
      const channels = [
        { sid: "55555555-5555-4555-8555-000000000001", prov: "chatgpt", expectPid: "codex-chatgpt", inTok: 1000, cacheTok: 600, outTok: 100 },
        { sid: "55555555-5555-4555-8555-000000000002", prov: "openai", expectPid: "codex-openai", inTok: 2000, cacheTok: 1000, outTok: 200 },
        { sid: "55555555-5555-4555-8555-000000000003", prov: "codex-relay", expectPid: "codex-relay", inTok: 3000, cacheTok: 1500, outTok: 300 },
        { sid: "55555555-5555-4555-8555-000000000004", prov: "codex-custom", expectPid: "codex-custom", inTok: 4000, cacheTok: 2000, outTok: 400 },
      ];
      for (const ch of channels) {
        writeRollout(box.codexHome, `2026/09/01/rollout-2026-09-01T09-00-00-${ch.sid}.jsonl`, [
          { timestamp: new Date(ts).toISOString(), type: "session_meta", payload: { id: ch.sid, model_provider: ch.prov } },
          {
            timestamp: new Date(ts + 1000).toISOString(),
            type: "event_msg",
            payload: { type: "token_count", info: { total_token_usage: { input_tokens: ch.inTok, cached_input_tokens: ch.cacheTok, output_tokens: ch.outTok } } },
          },
        ]);
      }

      const out = runInSandbox(box, `
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const classified = {
          chatgpt: CU.classifyCodexProvider("chatgpt"),
          oauth: CU.classifyCodexProvider("", { authType: "chatgpt" }),
          openai: CU.classifyCodexProvider("openai"),
          relay: CU.classifyCodexProvider("my-proxy", { protocol: "codex-relay" }),
          custom: CU.classifyCodexProvider("codex-custom", { protocol: "codex-relay", custom: true }),
          customNamed: CU.classifyCodexProvider("my-vendor"),
        };
        const r = await CU.importCodexHistory();
        CU.flushCodexUsageState(true);
        console.log(JSON.stringify({ classified, r }));
      `);

      assert.equal(out.classified.chatgpt, "codex-chatgpt");
      assert.equal(out.classified.oauth, "codex-chatgpt");
      assert.equal(out.classified.openai, "codex-openai");
      assert.equal(out.classified.relay, "codex-relay");
      assert.equal(out.classified.custom, "codex-custom");
      assert.equal(out.classified.customNamed, "codex-custom");
      assert.equal(out.r.addedBillSteps, 4);

      const bill = JSON.parse(fs.readFileSync(path.join(box.home, "ccapp-billing.json"), "utf8"));
      assert.deepEqual(bill["codex-chatgpt"].tok[0].slice(1), [400, 100, 600]);
      assert.deepEqual(bill["codex-openai"].tok[0].slice(1), [1000, 200, 1000]);
      assert.deepEqual(bill["codex-relay"].tok[0].slice(1), [1500, 300, 1500]);
      assert.deepEqual(bill["codex-custom"].tok[0].slice(1), [2000, 400, 2000]);
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("hasCodexTranscript does not skip live accounting on project JSONL or empty rollouts, and reconciles delayed rollout flush without double-count", () => {
    const box = makeSandbox("codex-reconcile-");
    try {
      const sidProjOnly = "66666666-6666-4666-8666-000000000001";
      const sidMetaOnly = "66666666-6666-4666-8666-000000000002";
      // Create a project JSONL ONLY (must NOT make hasCodexTranscript return true!)
      const projFile = path.join(box.codexHome, "projects", "proj-a", `${sidProjOnly}.jsonl`);
      fs.mkdirSync(path.dirname(projFile), { recursive: true });
      fs.writeFileSync(projFile, JSON.stringify({ type: "user", message: { role: "user", content: "hi" } }) + "\n");

      // Create a metadata-only rollout (no token_count yet -> must return false!)
      const t0 = Date.now();
      const rolloutFp = writeRollout(box.codexHome, `2026/10/01/rollout-2026-10-01T00-00-00-${sidMetaOnly}.jsonl`, [
        { timestamp: new Date(t0).toISOString(), type: "session_meta", payload: { id: sidMetaOnly, model_provider: "codex-chatgpt" } },
        { timestamp: new Date(t0 + 100).toISOString(), type: "turn_context", payload: { turn_id: "run:live-1", model: "gpt-5.4" } },
      ]);

      const step1 = runInSandbox(box, `
        const { bindCodexEnginePorts } = await import(${JSON.stringify(GW_URL + "engine-codex-adapter.mjs")});
        bindCodexEnginePorts();
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const RS = await import(${JSON.stringify(GW_URL + "run-settle.mjs")});
        const UL = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});

        const hasProj = CU.hasCodexTranscript(${JSON.stringify(sidProjOnly)}, ${JSON.stringify(box.workspace)});
        const hasMeta = CU.hasCodexTranscript(${JSON.stringify(sidMetaOnly)}, ${JSON.stringify(box.workspace)});

        // Live turn settles via run-settle.mjs -> must NOT skip live RPC accounting
        const run = { id: "live-1", sessionId: ${JSON.stringify(sidMetaOnly)}, auto: null };
        const settle = RS.createTurnUsageSettler({
          run,
          P: { id: "codex-chatgpt", login: true },
          model: "gpt-5.4",
          message: "explain this",
          deps: { acpPool: new Map(), refreshAgyQuotaSoon: () => {} },
        });
        await settle({ ok: true, model: "gpt-5.4", usage: { input_tokens: 1000, cached_input_tokens: 700, output_tokens: 150 } });
        const snap = UL.getUsageSnapshot("quarter");
        console.log(JSON.stringify({ hasProj, hasMeta, snap }));
      `);

      assert.equal(step1.hasProj, false, "Project JSONL alone must NOT mark transcript as having rollout usage");
      assert.equal(step1.hasMeta, false, "Metadata-only rollout without token_count must return false");
      const q1 = Object.values(step1.snap.quarters)[0];
      assert.equal(q1.i, 1000);
      assert.equal(q1.c, 700);
      assert.equal(q1.o, 150);

      // Now Codex flushes the matching token_count to rollout -> receipt reconciliation MUST consume it with 0 double-count!
      fs.appendFileSync(rolloutFp, JSON.stringify({
        timestamp: new Date(t0 + 500).toISOString(),
        type: "event_msg",
        payload: {
          type: "token_count",
          info: { total_token_usage: { input_tokens: 1000, cached_input_tokens: 700, output_tokens: 150 } },
        },
      }) + "\n");

      const step2 = runInSandbox(box, `
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const UL = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});
        const hasAfterFlush = CU.hasCodexTranscript(${JSON.stringify(sidMetaOnly)});
        const scanRes = await CU.scanCodexRollouts();
        CU.flushCodexUsageState(true);
        const snap = UL.getUsageSnapshot("quarter");
        console.log(JSON.stringify({ hasAfterFlush, scanRes, snap }));
      `);

      assert.equal(step2.hasAfterFlush, true, "Once rollout contains token_count, hasCodexTranscript must return true");
      assert.equal(step2.scanRes.addedUsageSteps, 0, "Matching RPC receipt must prevent double-counting on rollout flush");
      assert.equal(step2.scanRes.addedBillSteps, 0);
      const q2 = Object.values(step2.snap.quarters)[0];
      assert.equal(q2.i, 1000, "Total input must remain 1000 (ZERO double-count)");
      assert.equal(q2.o, 150);
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("roundtrips readCodexRateLimits/readRateLimits and triggers 80% compact_recommended in run-settle.mjs", () => {
    const box = makeSandbox("codex-compact-");
    try {
      const out = runInSandbox(box, `
        const { bindCodexEnginePorts } = await import(${JSON.stringify(GW_URL + "engine-codex-adapter.mjs")});
        bindCodexEnginePorts();
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const RS = await import(${JSON.stringify(GW_URL + "run-settle.mjs")});

        // 1. Rate limits read + refresh + fallback
        const liveRes = await CU.readRateLimits({
          refresh: true,
          client: {
            readRateLimits: async () => ({
              accountId: "acct-live",
              ordinaryUsageAllowed: true,
              rateLimits: { limitId: "codex", primary: { usedPercent: 42, windowDurationMins: 300, resetsAt: 1800001000 } },
            }),
          },
        });
        const fallbackRes = await CU.readCodexRateLimits({
          refresh: true,
          client: { readRateLimits: async () => { throw new Error("offline"); } },
        });

        // 2. shouldPromptCompact both object and positional signatures
        const objBelow = CU.shouldPromptCompact({ contextUsed: 79000, contextWindow: 100000, threshold: 0.8 });
        const objAt = CU.shouldPromptCompact({ contextUsed: 80000, contextWindow: 100000, threshold: 0.8 });
        const posAt = CU.shouldPromptCompact(80000, 100000, 0.8);

        // 3. run-settle.mjs emits compact_recommended at >=80%, not below 80%, and skips feedAcpWindow for codex-relay
        const runSettleCase = async (usedCtx, ctxWin, provider) => {
          const emitted = [];
          let fedWin = false;
          const run = { id: "r-" + usedCtx, sessionId: "sid-" + usedCtx, cwd: "/tmp", ended: false, aborted: false, auto: null, sched: null };
          await RS.settleAcpTurn({
            run,
            item: { id: run.id },
            acpRes: { ok: true, resultText: "ok", durationMs: 10, model: "gpt-5.4", usage: { context_tokens: usedCtx, context_window: ctxWin } },
            P: provider,
            model: "gpt-5.4",
            effort: "medium",
            cwd: "/tmp",
            permMode: "default",
            message: "work",
            isSlashCmd: false,
            hasIntegNote: false,
            tBoot: Date.now() - 10,
            hadAcpSid: true,
            sfile: () => null,
            settleTurnUsage: async () => {},
            noteAcpInit: () => {},
            emit: (ev) => emitted.push(ev),
            autoTitle: () => {},
            port: { runTag: () => "[t]", clearInterrupted: () => {}, endRun: (r) => { r.ended = true; }, idleArm: () => {}, enqueue: () => {} },
            deps: {
              settlePathNote: () => {},
              sealSessionAsync: async () => {},
              currentModelInfo: () => ({ context_window: ctxWin }),
              feedAcpWindow: () => { fedWin = true; return true; },
              releaseAcpIdleGate: () => {},
              acpAutoCompactLine: () => null,
              settings: { permissionMode: "default" },
            },
          });
          return { emitted, fedWin };
        };

        const below = await runSettleCase(79000, 100000, { id: "codex-chatgpt", login: true });
        const above = await runSettleCase(220000, 272000, { id: "codex-chatgpt", login: true });
        const relay = await runSettleCase(170000, 200000, { id: "codex-custom", protocol: "codex-relay", custom: true });

        console.log(JSON.stringify({ liveRes, fallbackRes, objBelow, objAt, posAt, below, above, relay }));
      `);

      assert.equal(out.liveRes.accountId, "acct-live");
      assert.equal(out.liveRes.rateLimits.primary.usedPercent, 42);
      assert.equal(out.fallbackRes.accountId, "acct-live", "Offline error must fall back to cached rate limits");
      assert.equal(out.objBelow.shouldCompact, false);
      assert.equal(out.objAt.shouldCompact, true);
      assert.equal(out.objAt.contextUsed, 80000);
      assert.equal(out.posAt.shouldCompact, true);

      assert.equal(out.below.emitted.filter((e) => e.type === "compact_recommended").length, 0);
      const recEvs = out.above.emitted.filter((e) => e.type === "compact_recommended");
      assert.equal(recEvs.length, 1);
      assert.equal(recEvs[0].contextUsed, 220000);
      assert.equal(recEvs[0].contextWindow, 272000);
      assert.ok(recEvs[0].ratio >= 0.8);
      assert.equal(out.above.fedWin, true);

      assert.equal(out.relay.fedWin, false, "codex-relay must NOT pollute global WINDOWS via feedAcpWindow");
      assert.equal(out.relay.emitted.filter((e) => e.type === "compact_recommended").length, 1);
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("wires POST /api/usage/import -> /api/usage/clear -> /api/usage/import end-to-end under Codex ports without doubling BILL or losing post-cutoff steps", () => {
    const box = makeSandbox("codex-http-e2e-");
    try {
      const sid = "77777777-7777-4777-8777-777777777777";
      const tOld = Math.floor((Date.now() - 2 * 3600e3) / 3600e3) * 3600e3;
      const tCut = tOld + 30 * 60_000;
      const tPost = tCut + 60_000;
      writeRollout(box.codexHome, `2026/12/17/rollout-2026-12-17T01-00-00-${sid}.jsonl`, [
        { timestamp: new Date(tOld).toISOString(), type: "session_meta", payload: { id: sid, model_provider: "codex-openai" } },
        {
          timestamp: new Date(tOld + 1000).toISOString(),
          type: "event_msg",
          payload: { type: "token_count", info: { total_token_usage: { input_tokens: 1000, cached_input_tokens: 600, output_tokens: 100 } } },
        },
        {
          timestamp: new Date(tPost).toISOString(),
          type: "event_msg",
          payload: { type: "token_count", info: { total_token_usage: { input_tokens: 1800, cached_input_tokens: 1000, output_tokens: 220 } } },
        },
      ]);

      const out = runInSandbox(box, `
        const { Readable } = await import("node:stream");
        const { bindCodexEnginePorts } = await import(${JSON.stringify(GW_URL + "engine-codex-adapter.mjs")});
        bindCodexEnginePorts();
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const U = await import(${JSON.stringify(GW_URL + "usage.mjs")});
        const UL = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});
        const P = await import(${JSON.stringify(GW_URL + "providers.mjs")});

        // 1. Cutoff import imports only pre-cutoff step (1000 in, 600 cache, 100 out)
        const imp1 = await CU.importCodexHistory({ cutoff: ${tCut}, billAdd: P.noteTokenDelta, setBillLastBatchId: P.setBillLastBrainBatchId });
        // 2. Subsequent scan picks up post-cutoff delta (800 in, 400 cache, 120 out) without losing it!
        const scan1 = await CU.scanCodexRollouts({ billAdd: P.noteTokenDelta, setBillLastBatchId: P.setBillLastBrainBatchId });
        P.flushBill(true);
        const billAfterScan = structuredClone(P.BILL["codex-openai"]?.tok || []);

        const callApi = async (method, urlPath, body) => {
          const req = Readable.from(body ? [Buffer.from(JSON.stringify(body))] : []);
          req.method = method;
          req.headers = { "content-type": "application/json" };
          let status = 0, text = "";
          const res = {
            writeHead(code) { status = code; },
            end(chunk) { text += chunk ? String(chunk) : ""; },
          };
          await U.routeUsage(req, res, new URL("http://127.0.0.1" + urlPath), urlPath);
          return { status, body: JSON.parse(text) };
        };

        // 3. Clear all via HTTP -> re-import via HTTP -> USAGE restored, BILL NOT doubled!
        const clr = await callApi("POST", "/api/usage/clear", { all: true });
        const reimp = await callApi("POST", "/api/usage/import", {});
        const snap = UL.getUsageSnapshot("quarter");
        let sumI = 0, sumC = 0, sumO = 0;
        for (const b of Object.values(snap.quarters)) { sumI += b.i; sumC += b.c; sumO += b.o; }
        const billAfterReimp = structuredClone(P.BILL["codex-openai"]?.tok || []);
        console.log(JSON.stringify({ imp1, scan1, clr, reimp, sumI, sumC, sumO, billAfterScan, billAfterReimp }));
      `);

      assert.equal(out.imp1.addedUsageSteps, 1, "Cutoff import must import only pre-cutoff step");
      assert.equal(out.scan1.addedUsageSteps, 1, "Subsequent scan must pick up post-cutoff delta");
      assert.equal(out.clr.status, 200);
      assert.equal(out.reimp.status, 200);
      assert.equal(out.reimp.body.ok, true);
      assert.equal(out.sumI, 1800, "Re-import after clear must restore full 1800 input");
      assert.equal(out.sumC, 1000);
      assert.equal(out.sumO, 220);
      assert.deepEqual(out.billAfterReimp, out.billAfterScan, "Clear + re-import must NEVER double BILL");
      assert.deepEqual(out.billAfterScan[0].slice(1), [800, 220, 1000], "BILL = [800 uncached, 220 out, 1000 cached]");
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });
});
