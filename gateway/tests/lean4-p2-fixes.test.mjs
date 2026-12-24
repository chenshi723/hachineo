// Lean 4 形式验证 P2 回归测试
// 覆盖剩余全部 P2 项：Access-CE3、Runs-CE9、Sched-CE7a、Sched-CE7b、Sched-CE8
// （另 3 项 P2：Bus-CE6、Queue-CE7b、Reconcile-CE6b 已在 lean4-p0p1-*.test.mjs 覆盖）
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import net from "node:net";
import path from "node:path";
import { Readable } from "node:stream";
import { spawn, spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";

const GW_DIR = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../gw");
const SERVER = new URL("../server.mjs", import.meta.url).pathname;
const { nextAt, routeSched, _schedForTest: S } = await import("../gw/sched.mjs");

const createdSchedIds = [];
after(() => {
  for (const id of createdSchedIds) {
    S.cancelRetry(id);
    const ti = S.DB.tasks.findIndex((t) => t.id === id);
    if (ti >= 0) S.DB.tasks.splice(ti, 1);
  }
});

async function freePort() {
  const srv = net.createServer();
  await new Promise((r) => srv.listen(0, "127.0.0.1", r));
  const port = srv.address().port;
  await new Promise((r) => srv.close(r));
  return port;
}

async function callSchedRoute(method, p, body) {
  const req = Object.assign(Readable.from([Buffer.from(JSON.stringify(body))]), { method, headers: {} });
  let code = 0, result = null;
  const res = { writeHead(c) { code = c; }, end(b) { result = JSON.parse(String(b)); } };
  await routeSched(req, res, new URL(p, "http://lean.invalid"), p);
  return { code, result };
}

// ── Access-CE3 (P2): 未鉴权非 /api/ 请求携带 X-CC-Lang 不得篡改全局 LAST_LANG ──
test("Access-CE3：未鉴权请求带 X-CC-Lang 不得改写全局 LAST_LANG，已鉴权请求正常更新", async () => {
  const home = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "lean-access-ce3-"));
  const port = await freePort();
  const env = {
    ...process.env,
    CCAPP_HOME: home,
    HOME: home,
    CCAPP_LOG: path.join(home, "gateway.log"),
    CCAPP_UI_HOST: "127.0.0.1",
  };
  delete env.NODE_TEST_CONTEXT;
  delete env.CCAPP_TEST;

  const child = spawn(process.execPath, [SERVER, String(port)], { env, stdio: ["ignore", "pipe", "pipe"] });
  let out = "";
  const ready = new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error("server startup timeout:\n" + out)), 15000);
    const onData = (d) => {
      out += d;
      if (out.includes("已启动")) { clearTimeout(timer); resolve(); }
    };
    child.stdout.on("data", onData);
    child.stderr.on("data", onData);
    child.once("exit", (c) => { clearTimeout(timer); reject(new Error(`server exited early (${c}):\n` + out)); });
  });

  try {
    await ready;
    const tok = fs.readFileSync(path.join(home, ".gateway-token"), "utf8").trim();
    const base = `http://127.0.0.1:${port}`;
    const firstLine = (j) => String(j?.body || "").split("\n")[0];

    // 1. 已鉴权请求设置 LAST_LANG = "en"
    const r1 = await fetch(`${base}/api/issue-draft`, {
      method: "GET",
      headers: { "x-cc-token": tok, "x-cc-lang": "en" },
    });
    assert.equal(r1.status, 200);
    const enHead = firstLine(await r1.json());
    assert.ok(enHead.startsWith("### ") && !/[\u4e00-\u9fff]/.test(enHead), `应为英文标题: ${enHead}`);

    // 2. 未鉴权非 /api/ 请求带 X-CC-Lang: es / fr —— 必须被忽略，不得污染 LAST_LANG
    const u1 = await fetch(`${base}/unauth-lang-probe`, {
      method: "POST",
      headers: { "x-cc-lang": "es" },
    });
    assert.equal(u1.status, 404);
    const u2 = await fetch(`${base}/index.html`, {
      method: "GET",
      headers: { "x-cc-lang": "fr" },
    });
    assert.ok(u2.status === 200 || u2.status === 404);

    // 3. 后续已鉴权请求不带 X-CC-Lang：仍应保持英文（LAST_LANG 未被未鉴权请求篡改为 es/fr）
    const r2 = await fetch(`${base}/api/issue-draft`, {
      method: "GET",
      headers: { "x-cc-token": tok },
    });
    assert.equal(r2.status, 200);
    const afterUnauthHead = firstLine(await r2.json());
    assert.equal(afterUnauthHead, enHead, `LAST_LANG 被未鉴权请求篡改：en=${enHead}, after=${afterUnauthHead}`);

    // 4. 已鉴权请求主动切到 es：应正常生效并持久到下一条不带头的已鉴权请求
    const r3 = await fetch(`${base}/api/issue-draft`, {
      method: "GET",
      headers: { "x-cc-token": tok, "x-cc-lang": "es" },
    });
    assert.equal(r3.status, 200);
    const esHead = firstLine(await r3.json());
    assert.notEqual(esHead, enHead, `已鉴权请求切换 X-CC-Lang: es 应返回西语标题，got=${esHead}`);

    const r4 = await fetch(`${base}/api/issue-draft`, {
      method: "GET",
      headers: { "x-cc-token": tok },
    });
    assert.equal(r4.status, 200);
    const afterEsHead = firstLine(await r4.json());
    assert.equal(afterEsHead, esHead, "已鉴权请求更新的 LAST_LANG 应在后续无头请求延续");
  } finally {
    child.kill("SIGTERM");
    await new Promise((r) => { const t = setTimeout(() => { child.kill("SIGKILL"); r(); }, 3000); child.once("exit", () => { clearTimeout(t); r(); }); });
    fs.rmSync(home, { recursive: true, force: true });
  }
});

// ── Runs-CE9 (P2): runFlag 写盘失败期间状态反复翻转不得泄漏多个重试定时器 ──
test("Runs-CE9：syncFlag 取消既有 flagTimer，反复翻转状态后活跃重试定时器恒 <= 1", () => {
  const home = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "lean-runs-ce9-"));
  try {
    // 放一个同名目录挡住 .run-active，令 runFlag(true) 写盘失败并排重试定时器
    fs.mkdirSync(path.join(home, ".run-active"));
    const script = `
      const active = new Set();
      let maxActive = 0;
      const origSet = globalThis.setTimeout;
      const origClear = globalThis.clearTimeout;
      globalThis.setTimeout = function(fn, ms, ...args) {
        const h = origSet.call(this, (...a) => { active.delete(h); return fn(...a); }, ms, ...args);
        active.add(h);
        if (active.size > maxActive) maxActive = active.size;
        return h;
      };
      globalThis.clearTimeout = function(h) {
        active.delete(h);
        return origClear.call(this, h);
      };
      const runs = await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "runs.mjs")).href)});
      const traces = [];
      for (let i = 0; i < 10; i++) {
        runs.runFlag(true);
        traces.push(active.size);
        runs.runFlag(false);
        traces.push(active.size);
      }
      runs.runFlag(true);
      const afterTrue = active.size;
      runs.runFlag(false);
      const afterFalse = active.size;
      console.log(JSON.stringify({ maxActive, afterTrue, afterFalse, traces }));
      process.exit(0);
    `;
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
      env: { ...process.env, CCAPP_HOME: home, HOME: home, CCAPP_TEST: "1" },
      encoding: "utf8",
      timeout: 15000,
    });
    assert.equal(r.status, 0, r.stderr || r.stdout);
    const out = JSON.parse(r.stdout.trim().split("\n").pop());
    assert.ok(out.maxActive <= 1, `活跃重试定时器超过 1 个（发生泄漏）: ${JSON.stringify(out)}`);
    assert.equal(out.afterTrue, 1, "写失败后应恰好挂 1 个重试定时器");
    assert.equal(out.afterFalse, 0, "切回 false 成功后必须清掉旧重试定时器");
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
});

// ── Sched-CE7a (P2): 时钟回拨使待重试时刻超 24.85 天时分段定时，不触发 32 位溢出立刻误跑 ──
test("Sched-CE7a：restoreRetries 遇到超过 2^31-1 ms 的重试时刻分段定时，无 TimeoutOverflowWarning 且不立刻误触发", () => {
  const home = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "lean-sched-ce7a-"));
  try {
    const now = Date.now();
    const farRetryAt = now + 3_000_000_000; // > 2147483647 (TIMEOUT_MAX)
    fs.writeFileSync(path.join(home, "ccapp-sched.json"), JSON.stringify({
      tasks: [{
        id: "t-ce7a", name: "ovf", prompt: "hi", on: true,
        freq: { kind: "daily", time: "09:00" }, nextAt: null,
        session: "new", perm: "ro", busy: "queue", missed: "skip", notify: "none",
        saveSession: false, carryLast: false, cond: { wifi: false, charging: false, battery: 0 },
        limitCost: 0, limitMin: 15, retry: 1, until: { kind: "ever" }, runsDone: 0,
      }],
      retries: [{ taskId: "t-ce7a", at: farRetryAt, attempt: 1, allowAutoOff: false }],
      pending: [], missed: [], sids: [], dailyBudget: 0, lastTick: now, allowLogin: true, spent: {}, monthly: {}, monthlySeeded: true,
    }));
    const script = `
      const warnings = [];
      process.on("warning", (w) => warnings.push(w.name + ":" + w.message));
      const delays = [];
      const origSet = globalThis.setTimeout;
      globalThis.setTimeout = function(fn, ms, ...args) {
        delays.push(ms);
        return origSet.call(this, fn, ms, ...args);
      };
      const mod = await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "sched.mjs")).href)});
      await new Promise((r) => origSet(r, 80));
      const persisted = mod._schedForTest.DB.retries.find((x) => x.taskId === "t-ce7a") || null;
      const firedCount = mod._schedForTest.runlog().filter((x) => x.taskId === "t-ce7a").length;
      const hasRetry = mod._schedForTest.hasRetry("t-ce7a");
      mod._schedForTest.cancelRetry("t-ce7a");
      console.log(JSON.stringify({ warnings, delays, persistedAt: persisted?.at ?? null, firedCount, hasRetry }));
      process.exit(0);
    `;
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
      env: { ...process.env, CCAPP_HOME: home, HOME: home, CCAPP_TEST: "1" },
      encoding: "utf8",
      timeout: 15000,
    });
    assert.equal(r.status, 0, r.stderr || r.stdout);
    const out = JSON.parse(r.stdout.trim().split("\n").pop());
    assert.deepEqual(out.warnings, [], `不应产生 TimeoutOverflowWarning: ${JSON.stringify(out.warnings)}`);
    assert.ok(out.delays.includes(2147483647), `超上限延迟应分段为 TIMEOUT_MAX(2147483647)，got=${JSON.stringify(out.delays)}`);
    assert.ok(out.delays.every((d) => d <= 2147483647), `任意定时器不得超过 32 位上限，got=${JSON.stringify(out.delays)}`);
    assert.equal(out.persistedAt, farRetryAt, "分段等待期间不得丢弃或提前消耗持久化重试时刻");
    assert.equal(out.firedCount, 0, "不得因 32 位溢出折成 1ms 而提前误触发");
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
});

// ── Sched-CE7b (P2): 时钟回拨后启动重排不早于 lastFiredAt，防止已跑过的每日任务被拉回今天重跑 ──
test("Sched-CE7b：NTP 时钟回拨后重启，startup 重排从 max(now, lastFiredAt) 起算，不把明天任务拉回今天", () => {
  const home = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "lean-sched-ce7b-"));
  try {
    const now = Date.now();
    // 选一个比当前晚 10 分钟的本地 HH:MM，模拟「今天该点已跑过、nextAt 已排到明天，然后时钟回拨了 10 分钟」
    const slotToday = new Date(Math.floor(now / 60000) * 60000 + 10 * 60_000);
    const hh = String(slotToday.getHours()).padStart(2, "0");
    const mm = String(slotToday.getMinutes()).padStart(2, "0");
    const lastFiredAt = slotToday.getTime() + 5_000;
    const tomorrowSlot = new Date(slotToday);
    tomorrowSlot.setDate(tomorrowSlot.getDate() + 1);
    const savedNextAt = tomorrowSlot.getTime();

    fs.writeFileSync(path.join(home, "ccapp-sched.json"), JSON.stringify({
      tasks: [{
        id: "t-ce7b", name: "ntp-rollback", prompt: "hi", on: true,
        freq: { kind: "daily", time: `${hh}:${mm}` },
        nextAt: savedNextAt,
        lastFiredAt,
        session: "new", perm: "ro", busy: "queue", missed: "skip", notify: "none",
        saveSession: false, carryLast: false, cond: { wifi: false, charging: false, battery: 0 },
        limitCost: 0, limitMin: 15, retry: 0, until: { kind: "ever" }, runsDone: 1,
      }],
      retries: [], pending: [], missed: [], sids: [], dailyBudget: 0, lastTick: now, allowLogin: true, spent: {}, monthly: {}, monthlySeeded: true,
    }));

    const script = `
      const mod = await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "sched.mjs")).href)});
      const t = mod._schedForTest.DB.tasks.find((x) => x.id === "t-ce7b");
      console.log(JSON.stringify({ nextAt: t?.nextAt ?? null }));
      process.exit(0);
    `;
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
      env: { ...process.env, CCAPP_HOME: home, HOME: home, CCAPP_TEST: "1" },
      encoding: "utf8",
      timeout: 15000,
    });
    assert.equal(r.status, 0, r.stderr || r.stdout);
    const out = JSON.parse(r.stdout.trim().split("\n").pop());
    assert.ok(out.nextAt != null && out.nextAt > lastFiredAt,
      `启动重排把 nextAt 拉回到了 lastFiredAt 之前（会今日双跑）：nextAt=${out.nextAt}, lastFiredAt=${lastFiredAt}, slotToday=${slotToday.getTime()}`);
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
});

// ── Sched-CE8 (P2): clean() 与 nextAt() 严格校验真实日历日期，拒绝 2026-99-99 / 2099-02-31 / 非闰年 02-29 ──
test("Sched-CE8：拒绝伪日期（2026-99-99、2099-02-31、2100-02-29、2026-04-31），放行合法闰日 2028-02-29", async () => {
  // 1. until.date 伪日期必须回 400
  for (const badDate of ["2026-99-99", "2099-02-31", "2026-02-29", "2100-02-29", "2026-04-31", "2026-00-10"]) {
    const r = await callSchedRoute("POST", "/api/sched", {
      name: "bad-until", prompt: "hi",
      freq: { kind: "daily", time: "09:00" },
      until: { kind: "date", date: badDate },
    });
    assert.equal(r.code, 400, `until.date=${badDate} 必须被拒绝，got=${JSON.stringify(r)}`);
  }

  // 2. freq.kind=once 伪日期必须回 400
  for (const badDate of ["2099-02-31", "2026-99-99", "2100-02-29", "2026-06-31"]) {
    const r = await callSchedRoute("POST", "/api/sched", {
      name: "bad-once", prompt: "hi",
      freq: { kind: "once", date: badDate, time: "09:00" },
    });
    assert.equal(r.code, 400, `once.date=${badDate} 必须被拒绝，got=${JSON.stringify(r)}`);
  }

  // 3. 非 once 类型附带的非法 freq.date 也必须回 400
  const rExtra = await callSchedRoute("POST", "/api/sched", {
    name: "bad-extra-date", prompt: "hi",
    freq: { kind: "daily", time: "09:00", date: "2099-02-31" },
  });
  assert.equal(rExtra.code, 400, "附带的非法 freq.date 必须被拒绝");

  // 4. nextAt 对盘上遗留的伪 once 日期也不得静默顺延成 3 月 3 日
  assert.equal(nextAt({ freq: { kind: "once", date: "2099-02-31", time: "09:00" } }, Date.UTC(2026, 0, 1)), null);
  assert.equal(nextAt({ freq: { kind: "once", date: "2026-99-99", time: "09:00" } }, Date.UTC(2026, 0, 1)), null);

  // 5. 合法闰日 2028-02-29 正常放行
  const okOnce = await callSchedRoute("POST", "/api/sched", {
    name: "leap-once", prompt: "hi",
    freq: { kind: "once", date: "2028-02-29", time: "09:00" },
  });
  assert.equal(okOnce.code, 200, `合法闰日应放行，got=${JSON.stringify(okOnce)}`);
  if (okOnce.result?.task?.id) createdSchedIds.push(okOnce.result.task.id);

  const okUntil = await callSchedRoute("POST", "/api/sched", {
    name: "leap-until", prompt: "hi",
    freq: { kind: "daily", time: "09:00" },
    until: { kind: "date", date: "2028-02-29" },
  });
  assert.equal(okUntil.code, 200, `合法闰日到期日应放行，got=${JSON.stringify(okUntil)}`);
  if (okUntil.result?.task?.id) createdSchedIds.push(okUntil.result.task.id);
});
