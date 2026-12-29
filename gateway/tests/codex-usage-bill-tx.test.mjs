// Codex LIVE 账单事务化拒写与收据两阶段提交回归测试（P1-06）
import { describe, it } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import zlib from "node:zlib";
import { spawnSync } from "node:child_process";

const GW_URL = new URL("../gw/", import.meta.url).href;

function makeSandbox(prefix = "codex-bill-tx-") {
  const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), prefix)));
  const home = path.join(root, "home");
  const workspace = path.join(root, "workspace");
  const codexHome = path.join(home, ".codex");
  fs.mkdirSync(home, { recursive: true });
  fs.mkdirSync(workspace, { recursive: true });
  fs.mkdirSync(path.join(codexHome, "sessions"), { recursive: true });
  return { root, home, workspace, codexHome };
}

function runSubprocess(box, code, { live = false } = {}) {
  const runtimeEnv = Object.fromEntries(Object.entries(process.env).filter(([k]) => /^(?:LD_|ANDROID_|TERMUX_)/.test(k)));
  const logFile = path.join(box.root, "gateway.log");
  const env = {
    ...runtimeEnv,
    HOME: box.home,
    CCAPP_HOME: box.home,
    CCAPP_ENGINE: "codex",
    APP_ENGINE: "codex",
    CODEX_HOME: box.codexHome,
    CCAPP_TMP: box.root,
    TMPDIR: box.root,
    TZ: "UTC",
    CCAPP_LOG: logFile,
    CCAPP_WORKSPACE: box.workspace,
    CCAPP_RUNTIME: path.join(box.root, "runtime"),
    CCAPP_PREFIX: path.join(box.root, "prefix"),
  };
  if (!live) env.CCAPP_TEST = "1";
  const r = spawnSync(process.execPath, ["--input-type=module", "-e", code], {
    cwd: box.home,
    env,
    encoding: "utf8",
    timeout: 30_000,
  });
  assert.ifError(r.error);
  assert.equal(r.status, 0, `stderr:\n${r.stderr}\nstdout:\n${r.stdout}`);
  const lines = r.stdout.trim().split("\n").filter(Boolean);
  const logText = fs.existsSync(logFile) ? fs.readFileSync(logFile, "utf8") : "";
  return { data: lines.length ? JSON.parse(lines[lines.length - 1]) : null, logText };
}

function writeRollout(codexHome, relPath, records) {
  const fp = path.join(codexHome, "sessions", relPath);
  fs.mkdirSync(path.dirname(fp), { recursive: true });
  const lines = records.map((r) => JSON.stringify(r) + "\n");
  fs.writeFileSync(fp, lines.join(""), "utf8");
  const offsets = [];
  let off = 0;
  for (const line of lines) {
    offsets.push(off);
    off += Buffer.byteLength(line, "utf8");
  }
  return { fp, offsets, size: off };
}

describe("Codex usage & billing transactional refusal (P1-06)", () => {
  it("LIVE unbound sink refuses rollout billing transactionally, preserves cursor/ledger, then bills exact-once after bindCodexBillSink", () => {
    const box = makeSandbox("codex-live-rollout-tx-");
    try {
      const t0 = Math.floor((Date.now() - 2 * 3600e3) / 3600e3) * 3600e3;
      const sid = "aaaaaaaa-1111-4111-8111-111111111111";
      const { fp, offsets } = writeRollout(box.codexHome, `2026/06/01/rollout-2026-06-01T10-00-00-${sid}.jsonl`, [
        { timestamp: new Date(t0).toISOString(), type: "session_meta", payload: { id: sid, cwd: box.workspace, model_provider: "openai" } },
        { timestamp: new Date(t0 + 500).toISOString(), type: "turn_context", payload: { turn_id: "turn-live-1", model: "gpt-5.4" } },
        {
          timestamp: new Date(t0 + 1000).toISOString(),
          type: "event_msg",
          payload: {
            type: "token_count",
            info: { total_token_usage: { input_tokens: 1000, cached_input_tokens: 600, output_tokens: 200 } },
          },
        },
        {
          timestamp: new Date(t0 + 2000).toISOString(),
          type: "event_msg",
          payload: {
            type: "token_count",
            info: { total_token_usage: { input_tokens: 1500, cached_input_tokens: 800, output_tokens: 350 } },
          },
        },
      ]);
      const firstStepOffset = offsets[2];

      const { data, logText } = runSubprocess(box, `
        import fs from "node:fs";
        import path from "node:path";
        const CFG_MOD = await import(${JSON.stringify(GW_URL + "config.mjs")});
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const UL = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});

        // 1. LIVE mode, boundBillSink === null -> transactional refusal
        const scan1 = await CU.scanCodexRollouts();
        CU.flushCodexUsageState(true);
        const stateAfter1 = JSON.parse(fs.readFileSync(path.join(CFG_MOD.CFG.home, ".cache", "ccapp-codex-usage-state.json"), "utf8"));
        const cursor1 = stateAfter1.fileCursors[${JSON.stringify(fp)}];
        const snap1 = structuredClone(UL.getUsageSnapshot("quarter"));
        const billExists1 = fs.existsSync(path.join(CFG_MOD.CFG.home, "ccapp-billing.json"));

        // 2. Bind bill sink -> rescan bills exact-once
        const spyCalls = [];
        CU.bindCodexBillSink((pid, delta, ts) => { spyCalls.push({ pid, delta, ts }); });
        const scan2 = await CU.scanCodexRollouts();
        const scan3 = await CU.scanCodexRollouts();
        CU.flushCodexUsageState(true);
        const snap2 = UL.getUsageSnapshot("quarter");
        const billExists2 = fs.existsSync(path.join(CFG_MOD.CFG.home, "ccapp-billing.json"));

        console.log(JSON.stringify({
          live: CFG_MOD.LIVE,
          scan1, cursor1, snap1, billExists1,
          scan2, scan3, spyCalls, snap2, billExists2,
        }));
      `, { live: true });

      assert.equal(data.live, true);
      assert.equal(data.scan1.ok, false);
      assert.equal(data.scan1.billRefused, true);
      assert.equal(data.scan1.addedBillSteps, 0);
      assert.equal(data.scan1.addedUsageSteps, 0);
      assert.equal(data.cursor1.offset, firstStepOffset, "cursor must pause at first unbilled step offset");
      assert.equal(data.cursor1.maxBillOffset, -1);
      assert.equal(data.cursor1.maxUsageOffset, -1);
      assert.equal(data.billExists1, false, "ccapp-billing.json must remain untouched");
      assert.equal(Object.keys(data.snap1.quarters).length, 0, "usage ledger must stay empty on bill refusal");

      const warnMatches = logText.match(/账单写入被拒绝/g) || [];
      assert.equal(warnMatches.length, 1, "bill refusal warning must log once per scan");

      assert.equal(data.scan2.ok, true);
      assert.equal(data.scan2.billRefused, false);
      assert.equal(data.scan2.addedBillSteps, 2);
      assert.equal(data.scan2.addedUsageSteps, 2);
      assert.equal(data.scan3.ok, true);
      assert.equal(data.scan3.billRefused, false);
      assert.equal(data.scan3.addedBillSteps, 0);
      assert.equal(data.scan3.addedUsageSteps, 0);
      assert.equal(data.billExists2, false, "sink-backed LIVE billing must not write ccapp-billing.json directly");
      assert.equal(data.spyCalls.length, 2, "2 steps billed exact-once across scan2 + scan3");
      assert.deepEqual(data.spyCalls[0].delta, { i: 1000, o: 200, c: 600 });
      assert.deepEqual(data.spyCalls[1].delta, { i: 500, o: 150, c: 200 });
      assert.equal(data.spyCalls[0].pid, "codex-openai");

      const q = Object.values(data.snap2.quarters)[0];
      assert.equal(q.i, 1500);
      assert.equal(q.c, 800);
      assert.equal(q.o, 350);
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("LIVE recordCodexRpcFallbackUsage with unbound sink returns false with zero state mutation, then rollout scan bills exact-once after bind", () => {
    const box = makeSandbox("codex-live-rpc-tx-");
    try {
      const t0 = Math.floor((Date.now() - 3600e3) / 3600e3) * 3600e3;
      const sid = "bbbbbbbb-2222-4222-8222-222222222222";
      writeRollout(box.codexHome, `2026/06/02/rollout-2026-06-02T10-00-00-${sid}.jsonl`, [
        { timestamp: new Date(t0).toISOString(), type: "session_meta", payload: { id: sid, cwd: box.workspace, model_provider: "codex-openai" } },
        { timestamp: new Date(t0 + 200).toISOString(), type: "turn_context", payload: { turn_id: "rpc-live-1", model: "gpt-5.4" } },
        {
          timestamp: new Date(t0 + 1000).toISOString(),
          type: "event_msg",
          payload: {
            type: "token_count",
            info: { total_token_usage: { input_tokens: 1200, cached_input_tokens: 700, output_tokens: 180 } },
          },
        },
      ]);

      const { data } = runSubprocess(box, `
        import fs from "node:fs";
        import path from "node:path";
        const CFG_MOD = await import(${JSON.stringify(GW_URL + "config.mjs")});
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const UL = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});

        // 1. Unbound sink in LIVE mode -> recordCodexRpcFallbackUsage must refuse with zero mutation
        const rpcOk = CU.recordCodexRpcFallbackUsage({
          convId: ${JSON.stringify(sid)},
          rootSid: ${JSON.stringify(sid)},
          turnId: "rpc-live-1",
          providerId: "codex-openai",
          model: "gpt-5.4",
          totalUsage: { input_tokens: 1200, cached_input_tokens: 700, output_tokens: 180 },
          tsMs: ${t0 + 1000},
        });
        CU.flushCodexUsageState(true);
        const state1 = JSON.parse(fs.readFileSync(path.join(CFG_MOD.CFG.home, ".cache", "ccapp-codex-usage-state.json"), "utf8"));
        const snap1 = structuredClone(UL.getUsageSnapshot("quarter"));
        const billExists1 = fs.existsSync(path.join(CFG_MOD.CFG.home, "ccapp-billing.json"));

        // 2. Bind sink -> rollout scan picks up full usage & bills exact-once
        const bills = [];
        CU.bindCodexBillSink((pid, delta, ts) => { bills.push({ pid, delta, ts }); });
        const scan1 = await CU.scanCodexRollouts();
        const scan2 = await CU.scanCodexRollouts();
        const snap2 = UL.getUsageSnapshot("quarter");

        console.log(JSON.stringify({
          live: CFG_MOD.LIVE,
          rpcOk,
          receiptsCount: Object.keys(state1.receipts || {}).length,
          sessionTotalsCount: Object.keys(state1.sessionTotals || {}).length,
          snap1Quarters: Object.keys(snap1.quarters).length,
          billExists1,
          scan1, scan2, bills, snap2,
        }));
      `, { live: true });

      assert.equal(data.live, true);
      assert.equal(data.rpcOk, false);
      assert.equal(data.receiptsCount, 0, "refused RPC fallback must NOT write receipt");
      assert.equal(data.sessionTotalsCount, 0, "refused RPC fallback must NOT mutate sessionTotals");
      assert.equal(data.snap1Quarters, 0, "refused RPC fallback must NOT call usageAdd");
      assert.equal(data.billExists1, false);
      assert.equal(data.scan1.ok, true);
      assert.equal(data.scan1.addedUsageSteps, 1);
      assert.equal(data.scan1.addedBillSteps, 1);
      assert.equal(data.scan2.addedUsageSteps, 0);
      assert.equal(data.scan2.addedBillSteps, 0);
      assert.equal(data.bills.length, 1);
      assert.deepEqual(data.bills[0].delta, { i: 1200, o: 180, c: 700 });
      const q = Object.values(data.snap2.quarters)[0];
      assert.equal(q.i, 1200);
      assert.equal(q.c, 700);
      assert.equal(q.o, 180);
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("preserves partial RPC receipt when custom billAdd returns false, then retry bills ONLY remaining half with zero double-billing", () => {
    const box = makeSandbox("codex-partial-receipt-tx-");
    try {
      const t0 = Date.UTC(2026, 5, 1, 12, 0, 0);
      const sid = "cccccccc-3333-4333-8333-333333333333";
      const { fp, offsets } = writeRollout(box.codexHome, `2026/06/03/rollout-2026-06-03T12-00-00-${sid}.jsonl`, [
        { timestamp: new Date(t0).toISOString(), type: "session_meta", payload: { id: sid, cwd: box.workspace, model_provider: "codex-openai" } },
        { timestamp: new Date(t0 + 200).toISOString(), type: "turn_context", payload: { turn_id: "turn-half-1", model: "gpt-5.4" } },
        {
          timestamp: new Date(t0 + 1000).toISOString(),
          type: "event_msg",
          payload: {
            type: "token_count",
            info: { total_token_usage: { input_tokens: 1000, cached_input_tokens: 400, output_tokens: 200 } },
          },
        },
      ]);

      const { data } = runSubprocess(box, `
        import fs from "node:fs";
        import path from "node:path";
        const CFG_MOD = await import(${JSON.stringify(GW_URL + "config.mjs")});
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const UL = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});

        const rpcBills = [];
        // Record partial RPC receipt covering exactly half (using a far-apart tsMs to also prove turnId matching survives pause/resume!)
        const rpcOk = CU.recordCodexRpcFallbackUsage({
          convId: ${JSON.stringify(sid)},
          rootSid: ${JSON.stringify(sid)},
          turnId: "turn-half-1",
          providerId: "codex-openai",
          model: "gpt-5.4",
          usage: { input_tokens: 500, cached_input_tokens: 200, output_tokens: 100 },
          tsMs: ${t0 + 3600_000},
          billAdd: (pid, d) => { rpcBills.push({ pid, d }); },
        });

        // 1. Rollout scan with failing billAdd -> must refuse WITHOUT consuming partial receipt!
        const scanFail = await CU.scanCodexRollouts({ billAdd: () => false });
        CU.flushCodexUsageState(true);
        const stateAfterFail = JSON.parse(fs.readFileSync(path.join(CFG_MOD.CFG.home, ".cache", "ccapp-codex-usage-state.json"), "utf8"));
        const recAfterFail = stateAfterFail.receipts["turn-half-1"];
        const cursorAfterFail = stateAfterFail.fileCursors[${JSON.stringify(fp)}];

        // 2. Retry with succeeding billAdd -> bills ONLY remaining half (500 in, 200 cache, 100 out)
        const retryBills = [];
        const scanRetry = await CU.scanCodexRollouts({ billAdd: (pid, d) => { retryBills.push({ pid, d }); } });
        const scanThird = await CU.scanCodexRollouts({ billAdd: (pid, d) => { retryBills.push({ pid, d }); } });
        CU.flushCodexUsageState(true);
        const stateAfterRetry = JSON.parse(fs.readFileSync(path.join(CFG_MOD.CFG.home, ".cache", "ccapp-codex-usage-state.json"), "utf8"));
        const recAfterRetry = stateAfterRetry.receipts["turn-half-1"];
        const snap = UL.getUsageSnapshot("quarter");

        console.log(JSON.stringify({
          rpcOk, rpcBills,
          scanFail, recAfterFail, cursorAfterFail,
          scanRetry, scanThird, retryBills, recAfterRetry, snap,
        }));
      `);

      assert.equal(data.rpcOk, true);
      assert.deepEqual(data.rpcBills, [{ pid: "codex-openai", d: { i: 500, o: 100, c: 200 } }]);
      assert.equal(data.scanFail.ok, false);
      assert.equal(data.scanFail.billRefused, true);
      assert.equal(data.scanFail.addedUsageSteps, 0);
      assert.equal(data.scanFail.addedBillSteps, 0);
      assert.equal(data.recAfterFail.consumed, false, "partial receipt must stay unconsumed on bill refusal");
      assert.equal(data.recAfterFail.remTotalIn, 500);
      assert.equal(data.recAfterFail.remOut, 100);
      assert.equal(data.recAfterFail.remCache, 200);
      assert.equal(data.cursorAfterFail.offset, offsets[2]);
      assert.equal(data.cursorAfterFail.maxBillOffset, -1);

      assert.equal(data.scanRetry.ok, true);
      assert.equal(data.scanRetry.billRefused, false);
      assert.equal(data.scanRetry.addedUsageSteps, 1);
      assert.equal(data.scanRetry.addedBillSteps, 1);
      assert.equal(data.scanThird.addedUsageSteps, 0);
      assert.equal(data.scanThird.addedBillSteps, 0);
      assert.deepEqual(data.retryBills, [{ pid: "codex-openai", d: { i: 500, o: 100, c: 200 } }], "retry must bill ONLY remaining half");
      assert.equal(data.recAfterRetry.consumed, true);
      assert.equal(data.recAfterRetry.remTotalIn, 0);

      let sumI = 0, sumC = 0, sumO = 0;
      for (const b of Object.values(data.snap.quarters)) { sumI += b.i; sumC += b.c; sumO += b.o; }
      assert.equal(sumI, 1000, "exact total input = 500 (RPC) + 500 (rollout remainder)");
      assert.equal(sumC, 400);
      assert.equal(sumO, 200);
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("resets cursor.offset on file truncation so bill refusal does not retain stale EOF offset", () => {
    const box = makeSandbox("codex-trunc-tx-");
    try {
      const t0 = Date.UTC(2026, 5, 5, 10, 0, 0);
      const sid = "dddddddd-4444-4444-8444-444444444444";
      const rel = `2026/06/05/rollout-2026-06-05T10-00-00-${sid}.jsonl`;
      const longPad = "x".repeat(400);
      const initial = writeRollout(box.codexHome, rel, [
        { timestamp: new Date(t0).toISOString(), type: "session_meta", payload: { id: sid, cwd: `${box.workspace}/${longPad}`, model_provider: "codex-openai" } },
        {
          timestamp: new Date(t0 + 1000).toISOString(),
          type: "event_msg",
          payload: { type: "token_count", info: { total_token_usage: { input_tokens: 300, cached_input_tokens: 100, output_tokens: 50 } } },
        },
      ]);

      const { data: step1 } = runSubprocess(box, `
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const r1 = await CU.scanCodexRollouts({ billAdd: () => {} });
        CU.flushCodexUsageState(true);
        console.log(JSON.stringify({ r1 }));
      `);
      assert.equal(step1.r1.addedBillSteps, 1);

      // Truncate & rewrite with a much shorter file (smaller than previous cursor.offset)
      const truncated = writeRollout(box.codexHome, rel, [
        { timestamp: new Date(t0 + 5000).toISOString(), type: "session_meta", payload: { id: sid, model_provider: "codex-openai" } },
        {
          timestamp: new Date(t0 + 6000).toISOString(),
          type: "event_msg",
          payload: { type: "token_count", info: { total_token_usage: { input_tokens: 700, cached_input_tokens: 200, output_tokens: 90 } } },
        },
      ]);
      assert.ok(truncated.size < initial.size, "truncated file must be shorter than initial EOF");
      // Make maxBillOffset < truncated step offset (already true if truncated step offset > old maxBillOffset? No, old maxBillOffset was >500; so test a 2nd step or reset!)
      // Write a file whose total size is still < initial.size, or test cursor.offset directly when paused at firstSkippedOffset:
      const truncatedWithCutoff = writeRollout(box.codexHome, rel, [
        { timestamp: new Date(t0 + 5000).toISOString(), type: "session_meta", payload: { id: sid, model_provider: "codex-openai" } },
        {
          timestamp: new Date(t0 + 6000).toISOString(),
          type: "event_msg",
          payload: { type: "token_count", info: { total_token_usage: { input_tokens: 700, cached_input_tokens: 200, output_tokens: 90 } } },
        },
      ]);
      const { data: step2 } = runSubprocess(box, `
        import fs from "node:fs";
        import path from "node:path";
        const CFG_MOD = await import(${JSON.stringify(GW_URL + "config.mjs")});
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const rCut = await CU.importCodexHistory({ cutoff: ${t0 + 5500}, billAdd: () => {} });
        CU.flushCodexUsageState(true);
        const st = JSON.parse(fs.readFileSync(path.join(CFG_MOD.CFG.home, ".cache", "ccapp-codex-usage-state.json"), "utf8"));
        console.log(JSON.stringify({ rCut, cur: st.fileCursors[${JSON.stringify(truncatedWithCutoff.fp)}] }));
      `);
      assert.equal(step2.cur.offset, truncatedWithCutoff.offsets[1], "truncated pause must NOT retain pre-truncation EOF offset");
      assert.ok(step2.cur.offset < initial.size);
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("handles .jsonl.zst LIVE bill refusal and mid-file resume when decompressed offset exceeds compressed size", { skip: typeof zlib.zstdCompressSync !== "function" || typeof zlib.zstdDecompressSync !== "function" }, () => {
    const box = makeSandbox("codex-zst-bill-tx-");
    try {
      const t0 = Math.floor((Date.now() - 2 * 3600e3) / 3600e3) * 3600e3;
      const sid = "eeeeeeee-5555-4555-8555-555555555555";
      const rel = `2026/06/06/rollout-2026-06-06T10-00-00-${sid}.jsonl.zst`;
      const fp = path.join(box.codexHome, "sessions", rel);
      fs.mkdirSync(path.dirname(fp), { recursive: true });
      const pad = "a".repeat(2400);
      const records = [
        { timestamp: new Date(t0).toISOString(), type: "session_meta", payload: { id: sid, cwd: `${box.workspace}/${pad}`, model_provider: "openai" } },
        { timestamp: new Date(t0 + 200).toISOString(), type: "turn_context", payload: { turn_id: "turn-zst-1", model: "gpt-5.4" } },
        {
          timestamp: new Date(t0 + 1000).toISOString(),
          type: "event_msg",
          payload: { type: "token_count", info: { total_token_usage: { input_tokens: 1000, cached_input_tokens: 600, output_tokens: 200 } } },
        },
        {
          timestamp: new Date(t0 + 2000).toISOString(),
          type: "event_msg",
          payload: { type: "token_count", info: { total_token_usage: { input_tokens: 1700, cached_input_tokens: 900, output_tokens: 350 } } },
        },
        {
          timestamp: new Date(t0 + 3000).toISOString(),
          type: "event_msg",
          payload: { type: "token_count", info: { total_token_usage: { input_tokens: 2100, cached_input_tokens: 1100, output_tokens: 450 } } },
        },
      ];
      const lines = records.map((r) => JSON.stringify(r) + "\n");
      const offsets = [];
      let decompressedSize = 0;
      for (const line of lines) {
        offsets.push(decompressedSize);
        decompressedSize += Buffer.byteLength(line, "utf8");
      }
      const compressed = zlib.zstdCompressSync(Buffer.from(lines.join(""), "utf8"));
      fs.writeFileSync(fp, compressed);
      assert.ok(offsets[2] > compressed.length, `decompressed step1 offset (${offsets[2]}) must exceed compressed size (${compressed.length})`);
      assert.ok(offsets[3] > compressed.length, `decompressed step2 offset (${offsets[3]}) must exceed compressed size (${compressed.length})`);

      const { data } = runSubprocess(box, `
        import fs from "node:fs";
        import path from "node:path";
        const CFG_MOD = await import(${JSON.stringify(GW_URL + "config.mjs")});
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const UL = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});
        const statePath = path.join(CFG_MOD.CFG.home, ".cache", "ccapp-codex-usage-state.json");
        const readCur = () => {
          CU.flushCodexUsageState(true);
          return JSON.parse(fs.readFileSync(statePath, "utf8")).fileCursors[${JSON.stringify(fp)}];
        };

        // 1. LIVE unbound sink -> refuses at step 1 (offsets[2] > compressed.length)
        const scan1 = await CU.scanCodexRollouts();
        const cur1 = readCur();
        const hasWhilePaused = CU.hasCodexTranscript(${JSON.stringify(sid)});

        // 2. Bind sink that accepts ONLY step 1, then refuses step 2 -> pauses mid-file at offsets[3]
        const bills = [];
        let allowCalls = 1;
        CU.bindCodexBillSink((pid, delta, ts) => {
          if (allowCalls <= 0) return false;
          allowCalls--;
          bills.push({ pid, delta, ts });
          return true;
        });
        const scan2 = await CU.scanCodexRollouts();
        const cur2 = readCur();

        // 3. Bind succeeding sink -> resumes at offsets[3], reconstructs ctx & lastTotal, bills step 2 & step 3 exact-once
        CU.bindCodexBillSink((pid, delta, ts) => { bills.push({ pid, delta, ts }); return true; });
        const scan3 = await CU.scanCodexRollouts();
        const cur3 = readCur();
        const scan4 = await CU.scanCodexRollouts();
        const snap = UL.getUsageSnapshot("quarter");

        console.log(JSON.stringify({ scan1, cur1, hasWhilePaused, scan2, cur2, scan3, cur3, scan4, bills, snap }));
      `, { live: true });

      assert.equal(data.scan1.ok, false);
      assert.equal(data.scan1.billRefused, true);
      assert.equal(data.scan1.addedBillSteps, 0);
      assert.equal(data.scan1.addedUsageSteps, 0);
      assert.equal(data.cur1.offset, offsets[2], "paused .jsonl.zst cursor must store decompressed step offset");
      assert.equal(data.cur1.decompressedSize, decompressedSize, "paused .jsonl.zst cursor must store decompressedSize");
      assert.equal(data.cur1.size, compressed.length);
      assert.equal(data.hasWhilePaused, true);

      assert.equal(data.scan2.ok, false);
      assert.equal(data.scan2.billRefused, true);
      assert.equal(data.scan2.addedBillSteps, 1);
      assert.equal(data.scan2.addedUsageSteps, 1);
      assert.equal(data.cur2.offset, offsets[3], "mid-file pause must land on step 2 decompressed offset");
      assert.equal(data.cur2.decompressedSize, decompressedSize);

      assert.equal(data.scan3.ok, true);
      assert.equal(data.scan3.billRefused, false);
      assert.equal(data.scan3.addedBillSteps, 2, "must resume and bill ONLY step 2 and step 3");
      assert.equal(data.scan3.addedUsageSteps, 2);
      assert.equal(data.cur3.offset, decompressedSize, "completed .jsonl.zst cursor must equal decompressedSize");
      assert.equal(data.cur3.decompressedSize, decompressedSize);

      assert.equal(data.scan4.ok, true);
      assert.equal(data.scan4.addedBillSteps, 0, "rescan at EOF must fast-skip with zero double-bill");
      assert.equal(data.scan4.addedUsageSteps, 0);

      assert.equal(data.bills.length, 3);
      assert.deepEqual(data.bills.map((b) => ({ pid: b.pid, delta: b.delta })), [
        { pid: "codex-openai", delta: { i: 1000, o: 200, c: 600 } },
        { pid: "codex-openai", delta: { i: 700, o: 150, c: 300 } },
        { pid: "codex-openai", delta: { i: 400, o: 100, c: 200 } },
      ]);
      const q = Object.values(data.snap.quarters)[0];
      assert.equal(q.i, 2100);
      assert.equal(q.c, 1100);
      assert.equal(q.o, 450);
      assert.equal(q.mt["gpt-5.4"], 2550);

      // 4. Truncate/rewrite .jsonl.zst to a smaller compressed file with a fresh step at offset 0 -> must reset & bill
      const shortZstLine = JSON.stringify({
        timestamp: new Date(t0 + 9000).toISOString(),
        type: "event_msg",
        payload: {
          type: "token_count",
          model: "gpt-5.4",
          model_provider: "codex-openai",
          info: { total_token_usage: { input_tokens: 333, cached_input_tokens: 111, output_tokens: 44 } },
        },
      }) + "\n";
      const shortCompressed = zlib.zstdCompressSync(Buffer.from(shortZstLine, "utf8"));
      assert.ok(shortCompressed.length < compressed.length, "rewritten .jsonl.zst must be smaller to trigger compressed truncation");
      fs.writeFileSync(fp, shortCompressed);

      const { data: afterTrunc } = runSubprocess(box, `
        import fs from "node:fs";
        import path from "node:path";
        const CFG_MOD = await import(${JSON.stringify(GW_URL + "config.mjs")});
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const bills = [];
        CU.bindCodexBillSink((pid, delta) => { bills.push({ pid, delta }); return true; });
        const scanTrunc = await CU.scanCodexRollouts();
        const scanTrunc2 = await CU.scanCodexRollouts();
        CU.flushCodexUsageState(true);
        const cur = JSON.parse(fs.readFileSync(path.join(CFG_MOD.CFG.home, ".cache", "ccapp-codex-usage-state.json"), "utf8")).fileCursors[${JSON.stringify(fp)}];
        console.log(JSON.stringify({ scanTrunc, scanTrunc2, bills, cur }));
      `, { live: true });

      assert.equal(afterTrunc.scanTrunc.ok, true);
      assert.equal(afterTrunc.scanTrunc.addedUsageSteps, 1);
      assert.equal(afterTrunc.scanTrunc.addedBillSteps, 1);
      assert.equal(afterTrunc.scanTrunc2.addedUsageSteps, 0);
      assert.equal(afterTrunc.scanTrunc2.addedBillSteps, 0);
      assert.deepEqual(afterTrunc.bills, [{ pid: "codex-openai", delta: { i: 333, o: 44, c: 111 } }]);
      assert.equal(afterTrunc.cur.maxUsageOffset, 0);
      assert.equal(afterTrunc.cur.maxBillOffset, 0);
      assert.equal(afterTrunc.cur.decompressedSize, Buffer.byteLength(shortZstLine, "utf8"));
      assert.equal(afterTrunc.cur.offset, Buffer.byteLength(shortZstLine, "utf8"));
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("reimportCleared with late LIVE bill refusal records historical usage exact-once and bills post-clear step exact-once on retry", () => {
    const box = makeSandbox("codex-reimport-cleared-tx-");
    try {
      const now = Date.now();
      const t0 = now - 60_000;
      const tClear = now + 2_000;
      const tPost = now + 10_000;
      const sid = "ffffffff-6666-4666-8666-666666666666";
      const rel = `2026/06/07/rollout-2026-06-07T10-00-00-${sid}.jsonl`;
      const initial = writeRollout(box.codexHome, rel, [
        { timestamp: new Date(t0).toISOString(), type: "session_meta", payload: { id: sid, cwd: box.workspace, model_provider: "codex-openai" } },
        { timestamp: new Date(t0 + 200).toISOString(), type: "turn_context", payload: { turn_id: "turn-hist-1", model: "gpt-5.4" } },
        {
          timestamp: new Date(t0 + 1000).toISOString(),
          type: "event_msg",
          payload: { type: "token_count", info: { total_token_usage: { input_tokens: 1000, cached_input_tokens: 400, output_tokens: 100 } } },
        },
        {
          timestamp: new Date(t0 + 2000).toISOString(),
          type: "event_msg",
          payload: { type: "token_count", info: { total_token_usage: { input_tokens: 1500, cached_input_tokens: 600, output_tokens: 150 } } },
        },
      ]);

      const postLine = JSON.stringify({
        timestamp: new Date(tPost).toISOString(),
        type: "event_msg",
        payload: { type: "token_count", info: { total_token_usage: { input_tokens: 2100, cached_input_tokens: 800, output_tokens: 250 } } },
      }) + "\n";

      const { data } = runSubprocess(box, `
        import fs from "node:fs";
        import path from "node:path";
        const CFG_MOD = await import(${JSON.stringify(GW_URL + "config.mjs")});
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const UL = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});
        const statePath = path.join(CFG_MOD.CFG.home, ".cache", "ccapp-codex-usage-state.json");

        // 1. Initial scan with bound sink, then clear usage ledger & advanceCodexToEof
        const initialBills = [];
        CU.bindCodexBillSink((pid, delta) => { initialBills.push({ pid, delta }); return true; });
        const scanInit = await CU.scanCodexRollouts();
        UL.clearUsageLedger({ all: true, now: ${tClear} });
        const adv = CU.advanceCodexToEof({ clearedAt: ${tClear} });

        // 2. Append new post-clear step and unbind LIVE sink
        fs.appendFileSync(${JSON.stringify(initial.fp)}, ${JSON.stringify(postLine)}, "utf8");
        CU.bindCodexBillSink(null);

        // 3. Import history while unbound -> restores historical usage (< clearedOffset), refuses post-clear bill
        const prep1 = await CU.prepareCodexImport();
        const imp1 = await CU.importCodexHistory({ wasCleared: prep1.wasCleared });
        CU.flushCodexUsageState(true);
        const st1 = JSON.parse(fs.readFileSync(statePath, "utf8"));
        const cur1 = st1.fileCursors[${JSON.stringify(initial.fp)}];
        const snap1 = structuredClone(UL.getUsageSnapshot("quarter"));

        // 4. Bind sink and retry importCodexHistory({ wasCleared: true }) (even with explicit wasCleared: true)
        const retryBills = [];
        CU.bindCodexBillSink((pid, delta) => { retryBills.push({ pid, delta }); return true; });
        const imp2 = await CU.importCodexHistory({ wasCleared: true });
        const imp3 = await CU.importCodexHistory({ wasCleared: true });
        const scanAfter = await CU.scanCodexRollouts();
        CU.flushCodexUsageState(true);
        const snap2 = UL.getUsageSnapshot("quarter");

        console.log(JSON.stringify({
          scanInit, initialBills, adv, prep1, imp1,
          clearedAtAfterImp1: st1.clearedAt, cur1, snap1,
          imp2, imp3, scanAfter, retryBills, snap2,
        }));
      `, { live: true });

      const sumSnap = (snap) => Object.values(snap.quarters).reduce(
        (acc, b) => ({ i: acc.i + b.i, c: acc.c + b.c, o: acc.o + b.o }),
        { i: 0, c: 0, o: 0 },
      );

      assert.equal(data.scanInit.addedBillSteps, 2);
      assert.equal(data.adv.filesAdvanced, 1);
      assert.equal(data.prep1.wasCleared, true);
      assert.equal(data.imp1.ok, false);
      assert.equal(data.imp1.billRefused, true);
      assert.equal(data.imp1.addedUsageSteps, 2, "historical steps before clearedOffset must be restored on attempt 1");
      assert.equal(data.imp1.addedBillSteps, 0, "historical steps must not re-bill and post-clear step must be refused");
      assert.equal(data.cur1.clearedOffset, 0, "clearedOffset must clear immediately once refusal is >= clearedOffset");
      assert.equal(data.cur1.offset, initial.size, "cursor must pause right at the post-clear step offset");
      assert.equal(data.clearedAtAfterImp1, 0, "st.clearedAt must clear when no file retains clearedOffset > 0");

      assert.deepEqual(sumSnap(data.snap1), { i: 1500, c: 600, o: 150 });

      assert.equal(data.imp2.ok, true);
      assert.equal(data.imp2.billRefused, false);
      assert.equal(data.imp2.addedUsageSteps, 1, "retry must record ONLY the post-clear step (zero historical double-count)");
      assert.equal(data.imp2.addedBillSteps, 1, "retry must bill ONLY the post-clear step");
      assert.equal(data.imp3.addedUsageSteps, 0);
      assert.equal(data.imp3.addedBillSteps, 0);
      assert.equal(data.scanAfter.addedUsageSteps, 0);
      assert.equal(data.scanAfter.addedBillSteps, 0);
      assert.deepEqual(data.retryBills, [{ pid: "codex-openai", delta: { i: 600, o: 100, c: 200 } }]);

      assert.deepEqual(sumSnap(data.snap2), { i: 2100, c: 800, o: 250 }, "historical 1500 (once) + post-clear 600 (once) = 2100");
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("resets stale maxUsageOffset, maxBillOffset, and clearedOffset on truncation so a new shorter step at offset 0 is recorded and billed", () => {
    const box = makeSandbox("codex-trunc-offset0-");
    try {
      const t0 = Math.floor((Date.now() - 2 * 3600e3) / 3600e3) * 3600e3;
      const sid = "99999999-7777-4777-8777-777777777777";
      const rel = `2026/06/08/rollout-2026-06-08T10-00-00-${sid}.jsonl`;
      const longPad = "z".repeat(500);
      const initial = writeRollout(box.codexHome, rel, [
        { timestamp: new Date(t0).toISOString(), type: "session_meta", payload: { id: sid, cwd: `${box.workspace}/${longPad}`, model_provider: "codex-openai" } },
        {
          timestamp: new Date(t0 + 1000).toISOString(),
          type: "event_msg",
          payload: { type: "token_count", info: { total_token_usage: { input_tokens: 300, cached_input_tokens: 100, output_tokens: 50 } } },
        },
      ]);
      assert.ok(initial.offsets[1] > 500, "initial step offset must be well above 0");

      const { data: before } = runSubprocess(box, `
        import fs from "node:fs";
        import path from "node:path";
        const CFG_MOD = await import(${JSON.stringify(GW_URL + "config.mjs")});
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const bills = [];
        const scan1 = await CU.scanCodexRollouts({ billAdd: (pid, d) => { bills.push({ pid, d }); return true; } });
        CU.flushCodexUsageState(true);
        const st = JSON.parse(fs.readFileSync(path.join(CFG_MOD.CFG.home, ".cache", "ccapp-codex-usage-state.json"), "utf8"));
        console.log(JSON.stringify({ scan1, bills, cur: st.fileCursors[${JSON.stringify(initial.fp)}] }));
      `);
      assert.equal(before.scan1.addedBillSteps, 1);
      assert.equal(before.cur.maxBillOffset, initial.offsets[1]);
      assert.equal(before.cur.maxUsageOffset, initial.offsets[1]);

      // Truncate & overwrite with a single shorter token_count line literally at byte offset 0!
      const truncated = writeRollout(box.codexHome, rel, [
        {
          timestamp: new Date(t0 + 5000).toISOString(),
          type: "event_msg",
          payload: {
            type: "token_count",
            model: "gpt-5.4",
            model_provider: "codex-openai",
            info: { total_token_usage: { input_tokens: 777, cached_input_tokens: 222, output_tokens: 88 } },
          },
        },
      ]);
      assert.equal(truncated.offsets[0], 0);
      assert.ok(truncated.size < initial.size, "truncated file must be shorter than previous cursor.offset");

      const { data: after } = runSubprocess(box, `
        import fs from "node:fs";
        import path from "node:path";
        const CFG_MOD = await import(${JSON.stringify(GW_URL + "config.mjs")});
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const UL = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});
        const bills = [];
        const scan2 = await CU.scanCodexRollouts({ billAdd: (pid, d) => { bills.push({ pid, d }); return true; } });
        const scan3 = await CU.scanCodexRollouts({ billAdd: (pid, d) => { bills.push({ pid, d }); return true; } });
        CU.flushCodexUsageState(true);
        const st = JSON.parse(fs.readFileSync(path.join(CFG_MOD.CFG.home, ".cache", "ccapp-codex-usage-state.json"), "utf8"));
        console.log(JSON.stringify({ scan2, scan3, bills, cur: st.fileCursors[${JSON.stringify(truncated.fp)}], snap: UL.getUsageSnapshot("quarter") }));
      `);

      assert.equal(after.scan2.ok, true);
      assert.equal(after.scan2.addedUsageSteps, 1, "new step at offset 0 after truncation must NOT be blocked by stale maxUsageOffset");
      assert.equal(after.scan2.addedBillSteps, 1, "new step at offset 0 after truncation must NOT be blocked by stale maxBillOffset");
      assert.equal(after.scan3.addedUsageSteps, 0);
      assert.equal(after.scan3.addedBillSteps, 0);
      assert.deepEqual(after.bills, [{ pid: "codex-openai", d: { i: 777, o: 88, c: 222 } }]);
      assert.equal(after.cur.maxUsageOffset, 0);
      assert.equal(after.cur.maxBillOffset, 0);
      assert.equal(after.cur.clearedOffset, 0);
      assert.equal(after.cur.offset, truncated.size);

      const q = Object.values(after.snap.quarters)[0];
      assert.equal(q.i, 300 + 777);
      assert.equal(q.c, 100 + 222);
      assert.equal(q.o, 50 + 88);
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("preserves committed watermarks when only an uncommitted trailing partial line is truncated (no double-count)", () => {
    const box = makeSandbox("codex-partial-tail-trunc-");
    try {
      const t0 = Math.floor((Date.now() - 2 * 3600e3) / 3600e3) * 3600e3;
      const sid = "12121212-8888-4888-8888-888888888888";
      const rel = `2026/06/09/rollout-2026-06-09T10-00-00-${sid}.jsonl`;
      const initial = writeRollout(box.codexHome, rel, [
        { timestamp: new Date(t0).toISOString(), type: "session_meta", payload: { id: sid, cwd: box.workspace, model_provider: "codex-openai" } },
        { timestamp: new Date(t0 + 200).toISOString(), type: "turn_context", payload: { turn_id: "turn-tail-1", model: "gpt-5.4" } },
        {
          timestamp: new Date(t0 + 1000).toISOString(),
          type: "event_msg",
          payload: { type: "token_count", info: { total_token_usage: { input_tokens: 100, cached_input_tokens: 0, output_tokens: 20 } } },
        },
      ]);
      const committedLen = initial.size;
      const partialTail = "{\"timestamp\":\"2026-06-09"; // 24 bytes, uncommitted incomplete JSON line
      assert.equal(Buffer.byteLength(partialTail, "utf8"), 24);
      fs.appendFileSync(initial.fp, partialTail, "utf8");
      assert.equal(fs.statSync(initial.fp).size, committedLen + 24);

      const nextLine = JSON.stringify({
        timestamp: new Date(t0 + 2000).toISOString(),
        type: "event_msg",
        payload: { type: "token_count", info: { total_token_usage: { input_tokens: 160, cached_input_tokens: 20, output_tokens: 35 } } },
      }) + "\n";

      const { data } = runSubprocess(box, `
        import fs from "node:fs";
        import path from "node:path";
        const CFG_MOD = await import(${JSON.stringify(GW_URL + "config.mjs")});
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const UL = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});
        const statePath = path.join(CFG_MOD.CFG.home, ".cache", "ccapp-codex-usage-state.json");
        const fp = ${JSON.stringify(initial.fp)};
        const readCur = () => {
          CU.flushCodexUsageState(true);
          return JSON.parse(fs.readFileSync(statePath, "utf8")).fileCursors[fp];
        };

        const bills = [];
        CU.bindCodexBillSink((pid, delta) => { bills.push({ pid, delta }); return true; });

        // 1. First scan bills committed step (100 input), stops at committedLen before 24B incomplete tail
        const scan1 = await CU.scanCodexRollouts();
        const cur1 = readCur();
        const snap1 = structuredClone(UL.getUsageSnapshot("quarter"));

        // 2. Remove ONLY the uncommitted 24B trailing partial line (file shrinks from committedLen+24 to committedLen)
        fs.truncateSync(fp, ${committedLen});
        const scan2 = await CU.scanCodexRollouts();
        const cur2 = readCur();
        const scan3 = await CU.scanCodexRollouts();
        const snap3 = structuredClone(UL.getUsageSnapshot("quarter"));

        // 3. Append a subsequent cumulative step (total 160 -> delta 60) -> lastTotal watermark must still hold
        fs.appendFileSync(fp, ${JSON.stringify(nextLine)}, "utf8");
        const scan4 = await CU.scanCodexRollouts();
        const snap4 = structuredClone(UL.getUsageSnapshot("quarter"));

        console.log(JSON.stringify({ scan1, cur1, snap1, scan2, cur2, scan3, snap3, scan4, snap4, bills }));
      `, { live: true });

      const sumSnap = (snap) => Object.values(snap.quarters).reduce(
        (acc, b) => ({ i: acc.i + b.i, c: acc.c + b.c, o: acc.o + b.o }),
        { i: 0, c: 0, o: 0 },
      );

      assert.equal(data.scan1.ok, true);
      assert.equal(data.scan1.addedUsageSteps, 1);
      assert.equal(data.scan1.addedBillSteps, 1);
      assert.equal(data.cur1.offset, committedLen);
      assert.equal(data.cur1.size, committedLen + 24);
      assert.deepEqual(sumSnap(data.snap1), { i: 100, c: 0, o: 20 });

      // Trimming uncommitted tail must NOT trigger truncation reset or double-count!
      assert.equal(data.scan2.ok, true);
      assert.equal(data.scan2.addedUsageSteps, 0, "trimming uncommitted trailing partial line must NOT double-count usage");
      assert.equal(data.scan2.addedBillSteps, 0, "trimming uncommitted trailing partial line must NOT double-bill");
      assert.equal(data.scan3.addedUsageSteps, 0);
      assert.equal(data.scan3.addedBillSteps, 0);
      assert.equal(data.cur2.offset, committedLen);
      assert.equal(data.cur2.size, committedLen);
      assert.equal(data.cur2.maxUsageOffset, initial.offsets[2]);
      assert.equal(data.cur2.maxBillOffset, initial.offsets[2]);
      assert.deepEqual(sumSnap(data.snap3), { i: 100, c: 0, o: 20 }, "total usage must remain 100, NOT 200");

      // Subsequent cumulative step must compute exact delta (60 in, 20 cache, 15 out) against preserved lastTotal
      assert.equal(data.scan4.ok, true);
      assert.equal(data.scan4.addedUsageSteps, 1);
      assert.equal(data.scan4.addedBillSteps, 1);
      assert.deepEqual(sumSnap(data.snap4), { i: 160, c: 20, o: 35 });
      assert.deepEqual(data.bills, [
        { pid: "codex-openai", delta: { i: 100, o: 20, c: 0 } },
        { pid: "codex-openai", delta: { i: 60, o: 15, c: 20 } },
      ]);
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("serializes concurrent rollout scans (zero double-billing / receipt theft) and refuses advancing state file when flushBill fails", () => {
    const box = makeSandbox("codex-concurrent-scan-");
    try {
      const t0 = Date.UTC(2026, 5, 2, 10, 0, 0);
      const sid = "dddddddd-4444-4444-8444-444444444444";
      writeRollout(box.codexHome, `2026/06/02/rollout-2026-06-02T10-00-00-${sid}.jsonl`, [
        { timestamp: new Date(t0).toISOString(), type: "session_meta", payload: { id: sid, cwd: box.workspace, model_provider: "codex-openai" } },
        { timestamp: new Date(t0 + 200).toISOString(), type: "turn_context", payload: { turn_id: "turn-conc-1", model: "gpt-5.4" } },
        { timestamp: new Date(t0 + 1000).toISOString(), type: "event_msg", payload: { type: "token_count", info: { total_token_usage: { input_tokens: 800, cached_input_tokens: 200, output_tokens: 150 } } } },
      ]);

      const { data } = runSubprocess(box, `
        import fs from "node:fs";
        import path from "node:path";
        const CFG_MOD = await import(${JSON.stringify(GW_URL + "config.mjs")});
        const CU = await import(${JSON.stringify(GW_URL + "codex-usage.mjs")});
        const UL = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});
        const stateFile = path.join(CFG_MOD.CFG.home, ".cache", "ccapp-codex-usage-state.json");

        let allowFlushBill = false;
        let flushCalls = 0;
        const bills = [];
        CU.bindCodexBillSink({
          billAdd: (pid, delta) => { bills.push({ pid, delta }); return true; },
          flushBill: () => { flushCalls++; return allowFlushBill; },
        });

        // Concurrent scans while flushBill returns false -> serialized, billed once, state file NOT persisted prematurely
        const [s1, s2, s3] = await Promise.all([
          CU.scanCodexRollouts(),
          CU.scanCodexConv(${JSON.stringify(sid)}),
          CU.scanCodexRollouts(),
        ]);
        const existsBeforeFlush = fs.existsSync(stateFile);

        // Once flushBill succeeds, flushCodexUsageState persists state file cleanly
        allowFlushBill = true;
        const flushedOk = CU.flushCodexUsageState(false);
        const existsAfterFlush = fs.existsSync(stateFile);
        const snap = UL.getUsageSnapshot("quarter");
        console.log(JSON.stringify({ s1, s2, s3, bills, flushCalls, existsBeforeFlush, flushedOk, existsAfterFlush, snap }));
      `, { live: true });

      assert.equal(data.bills.length, 1, "concurrent scans must be serialized and bill exactly once");
      assert.deepEqual(data.bills[0].delta, { i: 800, o: 150, c: 200 });
      assert.equal(data.s1.addedUsageSteps + data.s2.addedUsageSteps + data.s3.addedUsageSteps, 1);
      assert.equal(data.existsBeforeFlush, false, "state file must NOT be written when flushBill fails");
      assert.equal(data.flushedOk, true);
      assert.equal(data.existsAfterFlush, true);
      assert.ok(data.flushCalls >= 2);
      const q = Object.values(data.snap.quarters)[0];
      assert.equal(q.i, 800);
      assert.equal(q.c, 200);
      assert.equal(q.o, 150);
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });
});
