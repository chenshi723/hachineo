import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1") {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-usage-test-")));
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(ownTmp, "home");
  process.env.CCAPP_WORKSPACE = path.join(ownTmp, "work");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}

const {
  bindQuotaRefreshPort,
  flushCodexUsageState,
  formatWindowDuration,
  getLastCodexRateLimits,
  isQuotaRefreshPortBound,
  noteCodexRateLimits,
  notifyQuotaRefreshIfDue,
  parseAccountRateLimits,
  recordCodexRpcFallbackUsage,
  shouldPromptCompact,
  startCodexUsageSync,
  stopCodexUsageSync,
} = await import("../gw/codex-usage.mjs");

after(() => {
  stopCodexUsageSync();
  bindQuotaRefreshPort(null);
  if (ownTmp) {
    try { fs.rmSync(ownTmp, { recursive: true, force: true }); } catch { /* 清理测试目录失败可忽略 */ }
  }
});

describe("codex-usage.mjs (L1)", () => {
  it("parses GetAccountRateLimitsResponse preserving tri-state ordinaryUsageAllowed and dynamic window labels", () => {
    assert.equal(formatWindowDuration(300), "5h");
    assert.equal(formatWindowDuration(10080), "7d");
    assert.equal(formatWindowDuration(1440), "1d");
    assert.equal(formatWindowDuration(45), "45m");

    const parsed = parseAccountRateLimits({
      accountId: "acct_123",
      ordinaryUsageAllowed: null,
      rateLimits: {
        limitId: "codex",
        limitName: "Codex Default",
        planType: "pro",
        primary: { usedPercent: 24, windowDurationMins: 300, resetsAt: 1797373200 },
        secondary: { usedPercent: 12, windowDurationMins: 10080, resetsAt: 1797950400 },
        credits: { hasCredits: true, unlimited: false, balance: "15.00" },
        rateLimitReachedType: null,
        spendControlReached: false,
      },
      rateLimitsByLimitId: {
        codex_spark: {
          limitId: "codex_spark",
          primary: { usedPercent: 80, windowDurationMins: 300, resetsAt: 1797373200 },
          credits: { hasCredits: false, unlimited: false, balance: null },
        },
      },
      rateLimitResetCredits: {
        availableCount: 1,
        credits: [{ id: "rc_1", description: "Bonus reset", grantedAt: 1797300000, expiresAt: 1797900000, resetType: "primary" }],
      },
    });

    assert.equal(parsed.accountId, "acct_123");
    assert.equal(parsed.ordinaryUsageAllowed, null);
    assert.equal(parsed.rateLimits.primary.usedPercent, 24);
    assert.equal(parsed.rateLimits.primary.remainingPercent, 76);
    assert.equal(parsed.rateLimits.primary.durationLabel, "5h");
    assert.equal(parsed.rateLimits.secondary.durationLabel, "7d");
    assert.equal(parsed.rateLimits.credits.balance, "15.00");
    assert.equal(parsed.rateLimitsByLimitId.codex_spark.primary.remainingPercent, 20);
    assert.equal(parsed.rateLimitResetCredits.availableCount, 1);

    noteCodexRateLimits({ ordinaryUsageAllowed: true, rateLimits: { limitId: "codex" } });
    assert.equal(getLastCodexRateLimits().ordinaryUsageAllowed, true);
  });

  it("evaluates context compaction threshold accurately", () => {
    assert.equal(shouldPromptCompact(50_000, 0).shouldCompact, false);
    assert.equal(shouldPromptCompact(79_000, 100_000, 0.8).shouldCompact, false);
    assert.equal(shouldPromptCompact(80_000, 100_000, 0.8).shouldCompact, true);
  });

  it("enforces fail-closed quotaRefreshPort contract, idempotent sync timers, and deduplicated fallback usage", () => {
    bindQuotaRefreshPort(null);
    assert.equal(isQuotaRefreshPortBound(), false);
    assert.throws(() => notifyQuotaRefreshIfDue(), (e) => e.code === "QUOTA_REFRESH_PORT_UNBOUND");

    let calls = 0;
    bindQuotaRefreshPort(() => { calls++; return Promise.resolve(); });
    assert.equal(isQuotaRefreshPortBound(), true);
    assert.throws(() => bindQuotaRefreshPort(() => {}), (e) => e.code === "QUOTA_REFRESH_PORT_ALREADY_BOUND");
    notifyQuotaRefreshIfDue();
    assert.equal(calls, 1);

    assert.equal(startCodexUsageSync({ force: true, intervalMs: 60_000 }), true);
    assert.equal(startCodexUsageSync({ force: true, intervalMs: 60_000 }), false);
    assert.equal(stopCodexUsageSync(), true);

    assert.equal(recordCodexRpcFallbackUsage({ convId: "c1", turnId: "t_dup", model: "gpt-5.5", iTok: 100, oTok: 50, cTok: 20 }), true);
    assert.equal(recordCodexRpcFallbackUsage({ convId: "c1", turnId: "t_dup", model: "gpt-5.5", iTok: 100, oTok: 50, cTok: 20 }), false);
    assert.equal(flushCodexUsageState(true), true);
  });
});
