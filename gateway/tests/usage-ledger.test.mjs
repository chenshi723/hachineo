// R-62 回归：usage-ledger.mjs 作为用量账本唯一写者下沉独立模块，
// 切断 agy-usage.mjs -> usage.mjs 回边，保持原导出同一引用、agy-journal.mjs 提交序、逐段恢复与清空隔离
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { scanJsModule } from "../../scripts/gw-lint.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "..", "gw");
const GW_URL = new URL("../gw/", import.meta.url).href;

function runIsolated(script) {
  const home = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "r62-usage-ledger-")));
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
      timeout: 20_000,
    });
    assert.ifError(r.error);
    assert.equal(r.status, 0, r.stderr || r.stdout || String(r.signal));
    return r.stdout.trim();
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
}

test("1. 分层边界：usage-ledger.mjs 严格下层且零反向依赖，agy-usage.mjs 不再导入 usage.mjs", () => {
  const ledgerLex = scanJsModule(fs.readFileSync(path.join(GW_DIR, "usage-ledger.mjs"), "utf8"));
  const ledgerSpecs = [...ledgerLex.staticImportLines.keys(), ...ledgerLex.dynamicImports.map((d) => d.specifier || d.expr)];
  assert.equal(ledgerLex.dynamicImports.length, 0, "usage-ledger.mjs 不得包含动态 import()");
  for (const forbidden of ["usage.mjs", "agy-usage.mjs", "devside.mjs", "login.mjs", "notices.mjs", "ccverified.mjs"]) {
    assert.equal(ledgerSpecs.some((s) => String(s).includes(forbidden)), false, `usage-ledger.mjs 不得反向依赖 ${forbidden}`);
  }

  for (const agyFile of [
    "agy-usage.mjs",
    "agy-usage-match.mjs",
    "agy-usage-store.mjs",
    "agy-usage-resolve.mjs",
    "agy-usage-bootstrap.mjs",
    "agy-usage-import.mjs",
  ]) {
    const lex = scanJsModule(fs.readFileSync(path.join(GW_DIR, agyFile), "utf8"));
    const specs = [...lex.staticImportLines.keys(), ...lex.dynamicImports.map((d) => d.specifier || d.expr)];
    assert.equal(specs.some((s) => String(s).endsWith("/usage.mjs") || s === "./usage.mjs"), false, `${agyFile} 不得静态或动态导入 usage.mjs`);
    if (agyFile === "agy-usage.mjs") {
      assert.equal(specs.some((s) => String(s).includes("usage-ledger.mjs")), true, "agy-usage.mjs 应通过 usage-ledger.mjs 交批次");
    }
  }
});

test("2. 账本唯一所有权与兼容再导出：usage.mjs 与 usage-ledger.mjs 共享同一 USAGE 对象与函数引用", () => {
  const out = runIsolated(`
    import assert from "node:assert/strict";
    const ledger = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});
    const usage = await import(${JSON.stringify(GW_URL + "usage.mjs")});

    assert.strictEqual(usage.USAGE, ledger.USAGE, "USAGE 必须保持同一对象引用，严禁复制");
    assert.strictEqual(usage.usageAdd, ledger.usageAdd);
    assert.strictEqual(usage.flushUsage, ledger.flushUsage);

    const ts = Date.parse("2026-06-01T10:12:00Z");
    const q = ledger.usageQuarter(ts);
    ledger.usageAdd({ m: 1, t: 1, i: 120, o: 30, c: 20 }, "sid-owner", "gemini-4-neon", ts);
    assert.equal(usage.USAGE.quarters[q].i, 120);
    assert.equal(usage.USAGE.quarters[q].st["sid-owner"], 150);

    // stripUsageQuarterXi 经账本唯一写者清理遗留 xi 字段
    ledger.USAGE.quarters[q].xi = { m: 1, i: 5 };
    assert.equal(ledger.stripUsageQuarterXi(), true);
    assert.equal("xi" in ledger.USAGE.quarters[q], false);
    assert.equal(ledger.stripUsageQuarterXi(), false);

    assert.equal(ledger.flushUsage(true), true);
    console.log(JSON.stringify({ ok: true }));
  `);
  assert.equal(JSON.parse(out).ok, true);
});

test("3. 逐段恢复与同进程失败重试：保持 agy-journal.mjs 顺序（journal→usage→bill→state→clear）且零双算/零漏刷", () => {
  const out = runIsolated(`
    import assert from "node:assert/strict";
    import fs from "node:fs";
    import path from "node:path";
    const { CFG } = await import(${JSON.stringify(GW_URL + "config.mjs")});
    const ledger = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});
    const journal = await import(${JSON.stringify(GW_URL + "agy-journal.mjs")});

    const jFile = path.join(CFG.home, ".cache", "r62-test-journal.json");
    const usageFile = path.join(CFG.home, "ccapp-usage.json");
    const ts = Date.parse("2026-06-02T08:05:00Z");
    const q = ledger.usageQuarter(ts);
    const batch = {
      v: 1,
      batchId: "batch-r62-retry",
      usageOps: [{ d: { i: 500, o: 100, c: 50 }, sid: "sid-j1", model: "gemini-4-neon", ts }],
      billOps: [{ pid: "antigravity", d: { i: 500, o: 100, c: 50 }, ts }],
      stateMarks: { ok: true },
    };

    const trace = [];
    let billBatch = "";
    let flushedBillBatch = "";
    const hooks = {
      getUsageBatchId: ledger.getUsageLastBrainBatchId,
      setUsageBatchId: (id) => { trace.push("setUsageBatchId"); ledger.setUsageLastBrainBatchId(id); },
      getFlushedUsageBatchId: ledger.getFlushedUsageBatchId,
      setFlushedUsageBatchId: (id) => { trace.push("setFlushedUsageBatchId"); ledger.setFlushedUsageBatchId(id); },
      applyUsageOp: (op) => { trace.push("applyUsageOp"); ledger.usageAdd(op.d, op.sid, op.model, op.ts); },
      flushUsage: () => { trace.push("flushUsage"); return ledger.flushUsage(false); },
      getBillBatchId: () => billBatch,
      setBillBatchId: (id) => { trace.push("setBillBatchId"); billBatch = id; },
      getFlushedBillBatchId: () => flushedBillBatch,
      setFlushedBillBatchId: (id) => { trace.push("setFlushedBillBatchId"); flushedBillBatch = id; },
      applyBillOp: () => { trace.push("applyBillOp"); },
      flushBill: () => { trace.push("flushBill"); return true; },
      applyStateMarks: () => { trace.push("applyStateMarks"); },
      flushState: () => { trace.push("flushState"); return true; },
    };

    // 1) 让 ccapp-usage.json 落盘失败（替换为同名目录），触发同进程 usage 刷盘失败
    fs.rmSync(usageFile, { force: true });
    fs.mkdirSync(usageFile);
    const failRes = journal.executeBrainCommitBatch(jFile, batch, hooks);
    assert.equal(failRes.ok, false);
    assert.equal(failRes.phase, "usage");
    assert.equal(ledger.getUsageLastBrainBatchId(), batch.batchId, "内存批次号已记录防止重算");
    assert.notEqual(ledger.getFlushedUsageBatchId(), batch.batchId, "落盘未成功时已刷盘批次号绝不得推进");
    assert.equal(fs.existsSync(jFile), true, "失败后提交日志必须保留等待恢复");

    // 2) 恢复磁盘可写并在同进程重试：必须跳过 applyUsageOp（零双算），补跑 flushUsage 后按序完成 bill -> state -> 删日志
    fs.rmSync(usageFile, { recursive: true, force: true });
    trace.length = 0;
    const retryRes = journal.executeBrainCommitBatch(jFile, batch, hooks, { skipJournalWrite: true });
    assert.equal(retryRes.ok, true);
    assert.deepEqual(trace, [
      "flushUsage",
      "setFlushedUsageBatchId",
      "applyBillOp",
      "setBillBatchId",
      "flushBill",
      "setFlushedBillBatchId",
      "applyStateMarks",
      "flushState",
    ]);
    assert.equal(ledger.USAGE.quarters[q].i, 500, "同进程重试后绝不能双算 USAGE");
    assert.equal(ledger.getFlushedUsageBatchId(), batch.batchId);
    assert.equal(fs.existsSync(jFile), false, "提交完成后日志应清理");
    const disk = JSON.parse(fs.readFileSync(usageFile, "utf8"));
    assert.equal(disk.lastBrainBatchId, batch.batchId);
    assert.equal(disk.quarters[q].i, 500);
    console.log(JSON.stringify({ ok: true }));
  `);
  assert.equal(JSON.parse(out).ok, true);
});

test("4. 写失败回滚与清空隔离：setUsageOff / clearUsageLedger / markUsageImportComplete 保持原值且全清隔离范围", () => {
  const out = runIsolated(`
    import assert from "node:assert/strict";
    import fs from "node:fs";
    import path from "node:path";
    const { CFG } = await import(${JSON.stringify(GW_URL + "config.mjs")});
    const ledger = await import(${JSON.stringify(GW_URL + "usage-ledger.mjs")});

    const usageFile = path.join(CFG.home, "ccapp-usage.json");
    const t1 = Date.parse("2026-06-01T00:05:00Z");
    const t2 = Date.parse("2026-06-15T12:05:00Z");
    const q1 = ledger.usageQuarter(t1);
    const q2 = ledger.usageQuarter(t2);
    ledger.usageAdd({ m: 1, i: 100 }, "s1", "m1", t1);
    ledger.usageAdd({ m: 2, i: 200 }, "s2", "m1", t2);
    assert.equal(ledger.flushUsage(true), true);
    assert.equal(ledger.markUsageImportComplete(123456), true);

    // 写失败回滚：开关、完成标记、清空均不得破坏内存原状态
    fs.rmSync(usageFile, { force: true });
    fs.mkdirSync(usageFile);
    assert.deepEqual(ledger.setUsageOff(true), { ok: false, off: false });
    assert.equal(ledger.USAGE.off, false);
    assert.equal(ledger.markUsageImportComplete(999999), false);
    assert.equal(ledger.USAGE.imported, 123456);
    const failClear = ledger.clearUsageLedger({ all: true, now: 888888 });
    assert.equal(failClear.ok, false);
    assert.equal(failClear.error, "write_failed");
    assert.equal(ledger.USAGE.quarters[q1].i, 100);
    assert.equal(ledger.USAGE.quarters[q2].i, 200);

    // 恢复可写：区间清空只清落入区间的桶；非法区间返回 bad range；全清返回 prevUsage 快照
    fs.rmSync(usageFile, { recursive: true, force: true });
    assert.deepEqual(ledger.clearUsageLedger({ all: false, from: 200, to: 100 }), { ok: false, error: "bad range" });
    const rangeRes = ledger.clearUsageLedger({ all: false, from: Date.parse("2026-06-10T00:00:00Z"), to: Date.parse("2026-06-20T00:00:00Z") });
    assert.equal(rangeRes.ok, true);
    assert.equal(ledger.USAGE.quarters[q1].i, 100, "区间外刻钟应保留");
    assert.equal(ledger.USAGE.quarters[q2], undefined, "区间内刻钟应清除");

    const allRes = ledger.clearUsageLedger({ all: true, now: 777777 });
    assert.equal(allRes.ok, true);
    assert.equal(allRes.clearedAt, 777777);
    assert.equal(allRes.prevUsage.quarters[q1].i, 100, "全清应返回清空前的 prevUsage 供脑账本建基线");
    assert.deepEqual(ledger.USAGE.quarters, {});
    assert.equal(ledger.USAGE.since, 777777);
    assert.equal(ledger.USAGE.imported, 777777);
    console.log(JSON.stringify({ ok: true }));
  `);
  assert.equal(JSON.parse(out).ok, true);
});
