// Queue run-mark, crash recovery, interrupted cards & incomplete session markers regression suite (R-151 template).
//
// Migrated legacy wave suites (21/21 tests preserved, zero assertion loss):
//   - a0610-main-runmark.test.mjs (10 tests: run-mark source of truth, dedup, bad-file keepBad, AA.5/AA.3/A.8/A.11/B.4/P.3)
//   - stab-d-incomplete.test.mjs  (4 tests: FIND-040 persistent incomplete session marker lifecycle)
//   - stab-d-recover-warn.test.mjs (2 tests: FIND-041 visible recoverWarns on bad run-mark / unwritable interrupted)
//   - v0519-interrupted.test.mjs  (5 tests: parallel multi-run interrupted recovery, per-id dismiss, legacy shape, cap 20)
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG, PATHS } from "../gw/config.mjs";
import { clearIncomplete, incompleteItem, incompleteOf, markIncomplete } from "../gw/incomplete.mjs";
import * as Q from "../gw/queue.mjs";
import { RUNS, TRASH_HOOKS } from "../gw/runs.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
import { serveRoutes } from "./fixtures/http-mock.mjs";

bindAgyEnginePorts();

const MARK = path.join(CFG.home, "ccapp-run-mark.json");
const INTR = path.join(CFG.home, "ccapp-interrupted.json");
const INCOMP_FILE = path.join(CFG.home, "ccapp-incomplete.json");
const sampleMark = {
  runs: [{ id: "x1", text: "还没建会话的提问", startedAt: 1 }],
  queue: [{ id: "q1", message: "排着的一条", at: 1 }],
};

function resetAll() {
  RUNS.clear();
  Q.setInterrupted([]);
  Q._resetRunMarkForTest();
  Q.QUEUE.length = 0;
  Q.RECOVER_WARNS.length = 0;
  fs.rmSync(INTR, { recursive: true, force: true });
  fs.rmSync(MARK, { recursive: true, force: true });
  clearIncomplete("sid-a");
  clearIncomplete("sid-b");
}
after(resetAll);

// ── 1. Migrated from a0610-main-runmark.test.mjs (10 tests) ──

test("中断记录写不上 → 运行标记原样留着；下次能写了再恢复，记录、排队消息都只有一份", () => {
  resetAll();
  fs.writeFileSync(MARK, JSON.stringify(sampleMark));
  fs.mkdirSync(INTR);
  Q.recoverRunMark();
  assert.deepEqual(JSON.parse(fs.readFileSync(MARK, "utf8")), sampleMark, "来源不能丢");
  fs.rmSync(INTR, { recursive: true, force: true });
  Q._resetRunMarkForTest();
  Q.setInterrupted([]);
  Q.QUEUE.length = 0;
  Q.recoverRunMark();
  assert.deepEqual(JSON.parse(fs.readFileSync(INTR, "utf8")).map((e) => e.id), ["x1"]);
  assert.deepEqual(Q.QUEUE.map((q) => q.id), ["q1"]);
  const m2 = JSON.parse(fs.readFileSync(MARK, "utf8"));
  assert.deepEqual(m2.runs, []);
  assert.deepEqual(m2.queue.map((q) => [q.id, q.held]), [["q1", true]]);
});

test("中断记录写好了、标记没来得及换就又被结束 → 再恢复一次不重复", () => {
  resetAll();
  fs.writeFileSync(MARK, JSON.stringify(sampleMark));
  Q.recoverRunMark();
  fs.writeFileSync(MARK, JSON.stringify(sampleMark));
  Q.QUEUE.length = 0;
  Q.recoverRunMark();
  assert.deepEqual(Q.INTERRUPTED.map((e) => e.id), ["x1"]);
  assert.deepEqual(Q.QUEUE.map((q) => q.id), ["q1"]);
});

test("两条不同的未建会话中断记录互不覆盖（#149-2 同一口径）", () => {
  resetAll();
  fs.writeFileSync(MARK, JSON.stringify({ runs: [{ id: "a", text: "一", startedAt: 1 }], queue: [] }));
  Q.recoverRunMark();
  fs.writeFileSync(MARK, JSON.stringify({ runs: [{ id: "b", text: "二", startedAt: 2 }], queue: [] }));
  Q.recoverRunMark();
  assert.deepEqual(Q.INTERRUPTED.map((e) => e.id), ["a", "b"]);
  assert.equal(fs.existsSync(MARK), false);
});

test("标记坏了 → 留底成 .bad-*，不当没有", () => {
  resetAll();
  fs.writeFileSync(MARK, '{"runs":[');
  Q.recoverRunMark();
  assert.equal(fs.existsSync(MARK), false);
  const bads = fs.readdirSync(CFG.home).filter((n) => n.startsWith("ccapp-run-mark.json.bad-"));
  assert.ok(bads.length >= 1);
  for (const b of bads) fs.rmSync(path.join(CFG.home, b));
});

test("195-AA.5：运行标记带上重发要用的参数和定时任务身份；长提问存到 64K 并标出截断", () => {
  resetAll();
  const long = "长".repeat((64 << 10) + 10);
  RUNS.set("rm-aa5", {
    id: "rm-aa5", sessionId: null, text: long, startedAt: 5,
    req: { projectId: "p1", pin: { model: "m" }, permissionMode: "plan" },
    sched: { taskId: "t1", runKey: "k" },
  });
  try {
    assert.equal(Q.saveRunMark(), true);
    const r = JSON.parse(fs.readFileSync(MARK, "utf8")).runs.find((x) => x.id === "rm-aa5");
    assert.equal(r.text.length, 64 << 10);
    assert.equal(r.textCut, true);
    assert.deepEqual(r.req, { projectId: "p1", pin: { model: "m" }, permissionMode: "plan" });
    assert.deepEqual(r.sched, { taskId: "t1", runKey: "k" });
    RUNS.delete("rm-aa5");
    Q.recoverRunMark();
    const e = Q.INTERRUPTED.find((x) => x.id === "rm-aa5");
    assert.equal(e.req.projectId, "p1");
    assert.equal(e.textCut, true);
    assert.equal(e.sched.taskId, "t1");
  } finally { RUNS.delete("rm-aa5"); }
});

test("195-AA.3：被系统结束的定时任务轮次 → 补记一次失败，接着的对话写回 lastSid；再恢复一次不重复记", async () => {
  resetAll();
  const { _schedForTest: S } = await import("../gw/sched.mjs");
  const keep = S.snapshot();
  const id = "aa3-" + Date.now().toString(36);
  const task = { id, name: "AA3", prompt: "做事", on: true, freq: { kind: "once" }, nextAt: null, busy: "run", session: "same", perm: "read" };
  S.seed({ tasks: [...keep.tasks, task] });
  try {
    const sid = "11111111-2222-4333-8444-555555555555";
    const m = {
      runs: [
        { id: "r-aa3", sessionId: sid, text: "做事", startedAt: 1000, sched: { taskId: id, key: "k1" } },
        { id: "r-trial", text: "试跑", startedAt: 1001, sched: { taskId: id, key: "k2", trial: true } },
      ],
      queue: [],
    };
    fs.writeFileSync(MARK, JSON.stringify(m));
    Q.recoverRunMark();
    const mine = () => S.snapshot().runlog.filter((x) => x.taskId === id);
    assert.equal(mine().length, 1, "试跑不记");
    assert.equal(mine()[0].st, "err");
    assert.equal(mine()[0].runId, "r-aa3");
    assert.equal(mine()[0].at, 1000);
    assert.equal(S.snapshot().tasks.find((x) => x.id === id)?.lastSid, sid);
    fs.writeFileSync(MARK, JSON.stringify(m));
    Q.recoverRunMark();
    assert.equal(mine().length, 1, "同一轮不重复记");
  } finally { S.reset(); S.seed(keep); }
});

test("195-A.8：被结束的那轮按标记里拍的底重新封签——只往后追加的照常干净，前面被改的标 edited", async () => {
  resetAll();
  const { sealSession, checkSession, sessionAnchor } = await import("../gw/integrity.mjs");
  const dir = path.join(PATHS.projects, "-a8");
  fs.mkdirSync(dir, { recursive: true });
  const mk = () => {
    const sid = crypto.randomUUID(), f = path.join(dir, sid + ".jsonl");
    fs.writeFileSync(f, JSON.stringify({ type: "user", sessionId: sid, message: { role: "user", content: "一" } }) + "\n");
    sealSession(sid, f);
    return { sid, f, base: sessionAnchor(f) };
  };
  const a = mk(), b = mk();
  fs.appendFileSync(a.f, '{"type":"assistant"}\n');
  fs.writeFileSync(b.f, fs.readFileSync(b.f, "utf8").replace("一", "壹") + '{"type":"assistant"}\n');
  fs.writeFileSync(MARK, JSON.stringify({
    runs: [
      { id: "a8a", sessionId: a.sid, text: "x", startedAt: 1, sealBase: a.base },
      { id: "a8b", sessionId: b.sid, text: "y", startedAt: 2, sealBase: b.base },
    ],
    queue: [],
  }));
  Q.recoverRunMark();
  assert.equal(checkSession(a.sid, a.f), null, "只追加：不提醒模型");
  assert.equal(checkSession(b.sid, b.f), "edited");
  fs.rmSync(dir, { recursive: true, force: true });
});

test("195-A.11：正常收到 SIGTERM 退出的记 stop，下次启动中断记录带 cause；没打招呼就没了的不带", () => {
  resetAll();
  fs.writeFileSync(MARK, JSON.stringify({ stop: true, runs: [{ id: "a11a", text: "x", startedAt: 1 }], queue: [] }));
  Q.recoverRunMark();
  assert.equal(Q.INTERRUPTED.find((e) => e.id === "a11a").cause, "stop");
  resetAll();
  fs.writeFileSync(MARK, JSON.stringify({ runs: [{ id: "a11b", text: "x", startedAt: 1 }], queue: [] }));
  Q.recoverRunMark();
  assert.equal(Q.INTERRUPTED.find((e) => e.id === "a11b").cause, undefined);
});

test("195-B.4：待批的写文件请求内容很大 → 给界面的只带前 64K、记下原来的行数；命令不截；小的原样", () => {
  const big = "a\n".repeat(1 << 20);
  const v = Q.permView({ id: "p", tool: "Write", input: { file_path: "/x", content: big } });
  assert.ok(JSON.stringify(v).length < 100 << 10);
  assert.equal(v.inputCut.content.lines, (1 << 20) + 1);
  const cmd = "echo " + "b".repeat(200 << 10);
  assert.equal(Q.permView({ tool: "Bash", input: { command: cmd } }).input.command, cmd, "命令要看全");
  const small = { tool: "Write", input: { file_path: "/y", content: "hi" } };
  assert.equal(Q.permView(small), small);
});

test("195-P.3：还没起进程就被结束的那轮 → 中断记录标 unstarted", () => {
  resetAll();
  fs.writeFileSync(MARK, JSON.stringify({ runs: [{ id: "p3", sessionId: "s-p3", text: "x", startedAt: 1, unstarted: true }], queue: [] }));
  Q.recoverRunMark();
  assert.equal(Q.INTERRUPTED.find((e) => e.id === "p3").why, "unstarted");
});

// ── 2. Migrated from stab-d-incomplete.test.mjs (4 tests) ──

test("FIND-040：未完成标记会落盘，清掉后不再出现", () => {
  resetAll();
  assert.equal(incompleteOf("sid-a"), null);
  markIncomplete("sid-a", "r1");
  assert.ok(incompleteOf("sid-a"), "标记在");
  const saved = JSON.parse(fs.readFileSync(INCOMP_FILE, "utf8"));
  assert.equal(saved["sid-a"].runId, "r1", "落盘了");
  clearIncomplete("sid-a");
  assert.equal(incompleteOf("sid-a"), null);
  assert.equal(JSON.parse(fs.readFileSync(INCOMP_FILE, "utf8"))["sid-a"], undefined, "从文件里也删了");
});

test("FIND-040：历史末尾的提示只在这一页读到末尾、且没有正在生成的轮次时挂", () => {
  resetAll();
  markIncomplete("sid-a", "r1");
  assert.equal(incompleteItem("sid-a", { atEnd: false }), null, "不是末尾不挂");
  assert.equal(incompleteItem("sid-a", { atEnd: true, live: true }), null, "正在生成不挂");
  const it = incompleteItem("sid-a", { atEnd: true });
  assert.equal(it.role, "note");
  assert.equal(it.incomplete, true);
  assert.match(it.text, /没有正常结束/);
  assert.equal(incompleteItem("sid-a", { atEnd: true, live: false })?.incomplete, true);
  clearIncomplete("sid-a");
  assert.equal(incompleteItem("sid-a", { atEnd: true }), null, "清掉后不挂");
});

test("FIND-040：恢复上次的运行标记时，中断的会话补上持久标记（不依赖中断卡还在不在）", () => {
  resetAll();
  fs.writeFileSync(MARK, JSON.stringify({ runs: [{ id: "x9", sessionId: "sid-b", text: "提问", startedAt: 1 }], queue: [] }));
  Q.recoverRunMark();
  assert.ok(incompleteOf("sid-b"), "恢复后标记在");
  assert.equal(incompleteOf("sid-b").runId, "x9");
});

test("FIND-040：会话进回收站时标记跟着清掉", () => {
  resetAll();
  markIncomplete("sid-a", "r1");
  for (const h of TRASH_HOOKS) h("sid-a");
  assert.equal(incompleteOf("sid-a"), null);
});

// ── 3. Migrated from stab-d-recover-warn.test.mjs (2 tests) ──

const warns = () => (Q.snapshot().recoverWarns || []).map((w) => w.key);

test("FIND-041：运行标记坏了留底，并且给出可见警告", () => {
  resetAll();
  fs.writeFileSync(MARK, '{"runs":[');
  Q.recoverRunMark();
  assert.ok(warns().some((k) => k.includes("上次的运行状态没恢复")), "要能在快照里看见");
  const bads = fs.readdirSync(CFG.home).filter((n) => n.startsWith("ccapp-run-mark.json.bad-"));
  assert.ok(bads.length >= 1, "坏文件留底");
  for (const b of bads) fs.rmSync(path.join(CFG.home, b));
});

test("FIND-041：中断记录写不上时标记留着下次再试，并且给出可见警告", () => {
  resetAll();
  fs.writeFileSync(MARK, JSON.stringify({ runs: [{ id: "w1", text: "提问", startedAt: 1 }], queue: [] }));
  fs.mkdirSync(INTR);
  fs.writeFileSync(path.join(INTR, "x"), "x");
  Q.recoverRunMark();
  assert.ok(warns().some((k) => k.includes("运行状态没保存上")), "要能在快照里看见");
  assert.ok(fs.existsSync(MARK), "来源不能丢，下次启动再试");
});

// ── 4. Migrated from v0519-interrupted.test.mjs (5 tests) ──

const sidN = (n) => `0000000${n}-0000-4000-8000-000000000000`;

test("三轮同时被结束：三条中断记录各归各的会话，没建会话的那轮也留着", () => {
  resetAll();
  fs.writeFileSync(MARK, JSON.stringify({
    runs: [
      { id: "r1", sessionId: sidN(1), text: "一", startedAt: 1 },
      { id: "r3", sessionId: sidN(3), text: "三", startedAt: 3 },
      { id: "r2", sessionId: sidN(2), text: "二", startedAt: 2 },
      { id: "r4", text: "还没建会话", startedAt: 4 },
      { id: "r5", sessionId: sidN(5), text: "答完了只等后台", startedAt: 5, done: true },
    ],
    queue: [],
  }));
  Q.recoverRunMark();
  assert.deepEqual(Q.INTERRUPTED.map((e) => e.id), ["r1", "r2", "r3", "r4"]);
  assert.deepEqual(JSON.parse(fs.readFileSync(INTR, "utf8")).map((e) => e.id), ["r1", "r2", "r3", "r4"]);
  assert.deepEqual(Q.snapshot().interrupted.map((e) => e.sessionId || ""), [sidN(1), sidN(2), sidN(3), ""]);
  assert.equal(fs.existsSync(MARK), false);
});

test("再断一次：上次没处理的留着，同一会话以新的为准", () => {
  fs.writeFileSync(MARK, JSON.stringify({ runs: [{ id: "r2b", sessionId: sidN(2), text: "二又断", startedAt: 9 }], queue: [] }));
  Q.recoverRunMark();
  assert.deepEqual(Q.INTERRUPTED.map((e) => e.id), ["r1", "r3", "r4", "r2b"]);
});

test("某个会话接着跑起来只清它自己的；忽略按 id 只去一条，不带 id 全清（旧界面）", async () => {
  Q.clearInterrupted(sidN(1));
  assert.deepEqual(Q.INTERRUPTED.map((e) => e.id), ["r3", "r4", "r2b"]);
  Q.clearInterrupted(undefined);
  assert.deepEqual(Q.INTERRUPTED.map((e) => e.id), ["r3", "r4", "r2b"]);

  const srv = await serveRoutes(Q.routeQueue);
  const postRaw = (body) => srv.request("/api/interrupted/dismiss", { method: "POST", body });
  assert.equal((await postRaw(JSON.stringify({ id: "r3" }))).status, 200);
  assert.deepEqual(Q.INTERRUPTED.map((e) => e.id), ["r4", "r2b"]);
  assert.equal((await postRaw(JSON.stringify({ id: "r4" }))).status, 200);
  assert.deepEqual(Q.INTERRUPTED.map((e) => e.id), ["r2b"]);
  assert.equal((await postRaw("")).status, 200);
  assert.deepEqual(Q.INTERRUPTED, []);
  assert.equal(fs.existsSync(INTR), false);
});

test("旧版本留下的单条中断记录照样认", () => {
  Q.setInterrupted({ id: "old", sessionId: sidN(7), text: "旧格式", at: 1 });
  assert.deepEqual(Q.INTERRUPTED.map((e) => e.id), ["old"]);
  Q.setInterrupted(null);
  assert.deepEqual(Q.INTERRUPTED, []);
});

test("忽略请求体坏了回 400，不当成全清；最多留 20 条", async () => {
  Q.setInterrupted(Array.from({ length: 25 }, (_, i) => ({
    id: "x" + i,
    sessionId: sidN(1).replace("00000001", String(10000000 + i)),
  })));
  assert.equal(Q.INTERRUPTED.length, 20);
  assert.equal(Q.INTERRUPTED[0].id, "x5");
  const srv = await serveRoutes(Q.routeQueue);
  const r = await srv.request("/api/interrupted/dismiss", { method: "POST", body: "{坏" });
  assert.equal(r.status, 400);
  assert.equal(Q.INTERRUPTED.length, 20);
  Q.setInterrupted([]);
});
