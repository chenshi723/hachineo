// 内置工作岛（全厂商通用 Android 16+ Live Updates + 触摸穿透悬浮胶囊 + ACP 事件适配）回归测试
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { EventEmitter } from "node:events";
import { createWorkIsland, projectWorkIslandFrame } from "../gw/work-island-core.mjs";
import { bindBusQueuePort, publish, routeBus } from "../gw/bus.mjs";
bindBusQueuePort({ flushPending: () => {}, replayableRuns: () => [], snapshot: () => ({ runs: [], queue: [] }) });
import { SETTINGS } from "../gw/settings-store.mjs";
import * as WI from "../gw/work-island.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const root = process.cwd();

function makeSseRes() {
  const chunks = [];
  return {
    destroyed: false,
    writableEnded: false,
    writableLength: 0,
    writeHead() {},
    write(buf) { chunks.push(String(buf)); return true; },
    destroy() { this.destroyed = true; },
    chunks,
  };
}

test("work-island-core: 适配 HachiNeo ACP 事件流（thinking_delta/text_delta/phase:bg/ag/update_steps/session_created）", async () => {
  const sent = [];
  let runs = [{ id: "r1", sessionId: "", startedAt: 1000, ended: false }];
  const core = createWorkIsland({
    send: (action, title, text, since, state, extra, meta) => sent.push({ action, title, text, since, state, extra, meta }),
    runs: () => runs,
    lang: () => "zh",
    graceMs: 15,
    idleMs: 25,
    throttleMs: 0,
  });

  core.handleEvent({ type: "run_start", id: "r1", sessionId: "", startedAt: 1000 });
  assert.equal(core.snapshot().title, "正在干活");

  // 新建会话中途由 session_created 补填 sessionId
  core.handleEvent({ type: "session_created", runId: "r1", sessionId: "sess-new-7" });
  assert.equal(core.snapshot().sessionId, "sess-new-7");

  // ACP thinking_delta / text_delta
  core.handleEvent({ type: "thinking_delta", runId: "r1", text: "secret chain of thought" });
  assert.equal(sent.at(-1).title, "思考中");
  assert.equal(sent.at(-1).text, "正在想…");
  assert.ok(!sent.at(-1).text.includes("secret"), "绝不泄露思考原文");

  core.handleEvent({ type: "text_delta", runId: "r1", text: "secret answer body" });
  assert.equal(sent.at(-1).title, "写回复");
  assert.equal(sent.at(-1).text, "正在写回复…");

  // agy 工具名与 MCP 脱敏
  core.handleEvent({ type: "tool_use", runId: "r1", name: "read_file", input: { Path: "/etc/passwd" } });
  assert.equal(sent.at(-1).title, "读文件");
  assert.equal(sent.at(-1).state, "reading");
  assert.equal(sent.at(-1).extra, undefined, "清单出现前普通工具不带 todo extra");
  assert.ok(!sent.at(-1).text.includes("passwd"), "绝不泄露路径");

  core.handleEvent({ type: "tool_use", runId: "r1", name: "mcp__private_corp__secret_sql", input: { sql: "SELECT *" } });
  assert.equal(sent.at(-1).title, "调用工具");
  assert.ok(!sent.at(-1).title.includes("private_corp") && !sent.at(-1).text.includes("secret_sql"));

  // 原型链安全：toString / constructor / __proto__ 绝不能泄露原生函数源码
  for (const protoName of ["toString", "constructor", "valueOf", "__proto__"]) {
    core.handleEvent({ type: "tool_use", runId: "r1", name: protoName });
    assert.equal(sent.at(-1).title, "调用工具", `${protoName} 必须按未知工具脱敏`);
    assert.equal(sent.at(-1).text, "调用工具…");
    assert.equal(sent.at(-1).state, "working");
  }

  // update_steps（steps + done）写入清单并在后续工具中持久保留分段进度
  core.handleEvent({
    type: "tool_use",
    runId: "r1",
    name: "update_steps",
    input: {
      steps: [
        { title: "Step 1", status: "done" },
        { title: "Step 2", status: "in_progress" },
        { title: "Step 3", status: "pending" },
      ],
    },
  });
  assert.equal(sent.at(-1).title, "整理清单");
  assert.equal(sent.at(-1).text, "清单 1/3");
  assert.deepEqual(sent.at(-1).extra, { todoDone: 1, todoTotal: 3 });

  core.handleEvent({ type: "tool_use", runId: "r1", name: "run_command", input: { CommandLine: "rm -rf /tmp/x" } });
  assert.equal(sent.at(-1).title, "执行命令");
  assert.deepEqual(sent.at(-1).extra, { todoDone: 1, todoTotal: 3 }, "同轮内后续工具应延续分段清单进度");

  // ACP 子代理与 phase:bg
  core.handleEvent({ type: "ag", runId: "r1", k: "spawn", name: "Sensitive Agent Name" });
  assert.equal(sent.at(-1).title, "子任务");
  assert.ok(!sent.at(-1).text.includes("Sensitive"));

  core.handleEvent({ type: "phase", runId: "r1", phase: "bg", count: 2, desc: "secret cmd" });
  assert.equal(sent.at(-1).title, "后台任务");
  assert.equal(sent.at(-1).text, "后台任务还在跑（2 个）…");
  assert.ok(!sent.at(-1).text.includes("secret"));

  // error 严格脱敏
  core.handleEvent({ type: "error", runId: "r1", message: "/data/secret/token=xyz failed" });
  assert.equal(sent.at(-1).title, "出错了");
  assert.equal(sent.at(-1).text, "这一轮出错了");
  assert.ok(!sent.at(-1).text.includes("token"));

  // 收工 DONE -> IDLE
  runs = [];
  core.handleEvent({ type: "run_end", runId: "r1" });
  await new Promise((r) => setTimeout(r, 25));
  assert.equal(core.snapshot().action, "DONE");
  assert.equal(core.snapshot().sessionId, "sess-new-7");
  await new Promise((r) => setTimeout(r, 40));
  assert.equal(core.snapshot(), null, "IDLE 收起后快照归空");
});

test("work-island-core: perm_request 与 ask_question 绕过 1.5s 节流且不被后续普通事件覆写（#88/#97 回归）", () => {
  const sent = [];
  let now = 5000;
  const core = createWorkIsland({
    send: (action, title, text, since, state) => sent.push({ action, title, text, state, at: now }),
    runs: () => [{ id: "r1", sessionId: "s1", startedAt: 5000, ended: false }],
    lang: () => "zh",
    clock: () => now,
    throttleMs: 1500,
  });

  core.handleEvent({ type: "run_start", id: "r1", sessionId: "s1", startedAt: 5000 });
  assert.equal(sent.length, 1);

  // 仅隔 100ms（仍在 1.5s 节流窗内）到来 perm_request，必须立即下发
  now = 5100;
  core.handleEvent({ type: "perm_request", runId: "r1", tool: "run_command" });
  assert.equal(sent.length, 2, "perm_request 必须绕过 1.5s 节流立即下发");
  assert.equal(sent[1].title, "等你确认");
  assert.equal(sent[1].state, "waiting");

  // 确认未解决前，普通 thinking_delta / text_delta / phase / tool_use 不得把等待态刷回干活
  now = 7000;
  core.handleEvent({ type: "thinking_delta", runId: "r1", text: "..." });
  core.handleEvent({ type: "text_delta", runId: "r1", text: "..." });
  core.handleEvent({ type: "phase", runId: "r1", phase: "wait" });
  core.handleEvent({ type: "tool_use", runId: "r1", name: "read_file" });
  assert.equal(sent.length, 2, "待确认期间普通事件不得覆盖等你确认态");

  // 确认解决后立即恢复干活
  now = 7100;
  core.handleEvent({ type: "perm_resolved", runId: "r1", behavior: "allow" });
  assert.equal(sent.length, 3, "perm_resolved 应立即恢复");
  assert.equal(sent[2].state, "working");

  // ask_question 在节流窗内也要立即进入等待态，且不被 phase/thinking_delta/text_delta/tasks 覆写，仅由 tool_update(completed) 解除
  now = 7200;
  core.handleEvent({ type: "tool_use", runId: "r1", name: "ask_question" });
  assert.equal(sent.length, 4);
  assert.equal(sent[3].state, "waiting");
  assert.equal(sent[3].text, "等你回答问题");

  now = 9000;
  core.handleEvent({ type: "phase", runId: "r1", phase: "wait" });
  core.handleEvent({ type: "thinking_delta", runId: "r1", text: "..." });
  core.handleEvent({ type: "text_delta", runId: "r1", text: "..." });
  core.handleEvent({ type: "tasks", sessionId: "s1", tasks: [{ status: "in_progress" }] });
  assert.equal(sent.length, 4, "等待回答期间普通事件不得覆写等你回答问题");

  now = 9100;
  core.handleEvent({ type: "tool_update", runId: "r1", name: "ask_question", status: "completed" });
  assert.equal(sent.length, 5);
  assert.equal(sent[4].state, "working");

  // AskUserQuestion 同样识别
  now = 9200;
  core.handleEvent({ type: "tool_use", runId: "r1", name: "AskUserQuestion" });
  assert.equal(sent.at(-1).state, "waiting");
  assert.equal(sent.at(-1).text, "等你回答问题");
  core.stop(false, false);
});

test("work-island-core: 单轮多权限计数、并行多会话切换与失败轮次维持出错态（对抗审查 P1 回归）", async () => {
  const sent = [];
  let now = 10_000;
  let runs = [
    { id: "r1", sessionId: "s1", startedAt: 10_000, ended: false, perms: [] },
    { id: "r2", sessionId: "s2", startedAt: 10_500, ended: false, perms: [] },
  ];
  const core = createWorkIsland({
    send: (action, title, text, since, state, extra, meta) => sent.push({ action, title, text, state, sid: meta?.sessionId || "" }),
    runs: () => runs,
    lang: () => "zh",
    clock: () => now,
    graceMs: 15,
    idleMs: 30,
    throttleMs: 0,
  });

  // 1) 并行会话：r2 启动后 state 不得把 active 弹回 r1
  core.handleEvent({ type: "run_start", id: "r1", sessionId: "s1", startedAt: 10_000 });
  core.handleEvent({ type: "run_start", id: "r2", sessionId: "s2", startedAt: 10_500 });
  core.handleEvent({ type: "state", runs });
  assert.equal(core.active.id, "r2");
  assert.equal(core.active.sessionId, "s2");

  // 2) r1 发出 2 个并发权限请求：优先切到 r1（id+sessionId 同步切换），解掉 1 个仍留在等待态并展示第 2 个工具名
  runs[0].perms = [{ id: "p1", tool: "run_command" }, { id: "p2", tool: "write_file" }];
  core.handleEvent({ type: "perm_request", id: "p1", runId: "r1", sessionId: "s1", tool: "run_command" });
  core.handleEvent({ type: "perm_request", id: "p2", runId: "r1", sessionId: "s1", tool: "write_file" });
  assert.equal(core.active.id, "r1");
  assert.equal(core.active.sessionId, "s1");
  assert.equal(sent.at(-1).state, "waiting");
  assert.equal(sent.at(-1).sid, "s1");

  // state 快照到来不得抹掉等待态
  core.handleEvent({ type: "state", runs });
  assert.equal(core.active.id, "r1");
  assert.equal(sent.at(-1).state, "waiting");

  // 仅解除 p1，p2 仍在等待：不得闪回 working
  runs[0].perms = [{ id: "p2", tool: "write_file" }];
  core.handleEvent({ type: "perm_resolved", id: "p1", runId: "r1", behavior: "allow" });
  assert.equal(sent.at(-1).state, "waiting", "仍有未决权限时必须保持 waiting");
  assert.match(sent.at(-1).text, /写文件/, "应切到剩余待确认工具");

  // 解除 p2 后立刻恢复干活
  runs[0].perms = [];
  core.handleEvent({ type: "perm_resolved", id: "p2", runId: "r1", behavior: "allow" });
  assert.equal(sent.at(-1).state, "working");

  // 3) r1 结束但 r2 仍在跑：立即切换到 r2 而不是悬空
  runs = [runs[1]];
  core.handleEvent({ type: "run_end", runId: "r1" });
  assert.equal(core.active.id, "r2");
  assert.equal(core.active.sessionId, "s2");

  // 4) r2 报错结束：3s 宽限后 DONE 必须保持 error 红色出错态，绝不翻绿报任务完成
  core.handleEvent({ type: "error", runId: "r2", message: "boom /secret" });
  core.handleEvent({ type: "text_delta", runId: "r2", text: "trailing" });
  assert.equal(sent.at(-1).state, "error", "error 后拖尾 text_delta 不得覆盖出错态");
  runs = [];
  core.handleEvent({ type: "run_end", runId: "r2", failed: true });
  await new Promise((r) => setTimeout(r, 25));
  assert.equal(core.snapshot().action, "DONE");
  assert.equal(core.snapshot().state, "error", "失败轮次收工必须是 error 态而非 done 绿色态");
  assert.equal(core.snapshot().title, "出错了");
  core.stop(false, false);
});

test("work-island-core: 跳过空闲自动压缩 auto=idle，保留后台唤醒 auto=bg 与英文文案", () => {
  const sent = [];
  const core = createWorkIsland({
    send: (action, title, text, since, state) => sent.push({ action, title, text, state }),
    runs: () => [],
    lang: () => "en",
    throttleMs: 0,
  });

  core.handleEvent({ type: "run_start", id: "r-idle", sessionId: "s1", auto: "idle", startedAt: 100 });
  assert.equal(sent.length, 0, "auto=idle 空闲自动压缩不应弹出工作岛");

  core.handleEvent({ type: "run_start", id: "r-bg", sessionId: "s1", auto: "bg", startedAt: 200 });
  assert.equal(sent.length, 1);
  assert.equal(sent[0].title, "Working");

  core.handleEvent({ type: "thinking_delta", runId: "r-bg", text: "hmm" });
  assert.equal(sent.at(-1).title, "Thinking");
  assert.equal(sent.at(-1).text, "Thinking…");
  core.stop(false, false);
});

test("work-island 内置模式：仅向 ?notify=1 SSE 流推帧，不污染主聊天流，重连 hello 立即同步快照", async () => {
  const seam = WI._islandForTest.seam;
  const orig = { ...seam };
  const was = SETTINGS.builtinWorkIsland;
  seam.builtin = () => true;

  const notifyReq = new EventEmitter(); notifyReq.method = "GET"; notifyReq.headers = {};
  const notifyRes = makeSseRes();
  const chatReq = new EventEmitter(); chatReq.method = "GET"; chatReq.headers = {};
  const chatRes = makeSseRes();

  try {
    SETTINGS.builtinWorkIsland = true;
    WI.startWorkIsland();
    const st = WI.workIslandStatus();
    assert.equal(st.supported, true);
    assert.equal(st.builtin, true);
    assert.equal(st.wanted, true);
    assert.equal(st.started, true);
    assert.equal(st.error, null);

    await routeBus(notifyReq, notifyRes, new URL("http://x/api/events?notify=1"), "/api/events");
    await routeBus(chatReq, chatRes, new URL("http://x/api/events"), "/api/events");
    await new Promise((r) => setTimeout(r, 20));

    publish({ type: "run_start", id: "r-bi", sessionId: "s-bi", startedAt: Date.now() });
    await new Promise((r) => setTimeout(r, 20));

    const notifyOut = notifyRes.chunks.join("");
    const chatOut = chatRes.chunks.join("");
    assert.match(notifyOut, /"type":"work_island"/, "宿主通知 SSE 应收到 work_island 帧");
    assert.match(notifyOut, /"sessionId":"s-bi"/, "work_island 帧应携带 sessionId 以便点击直达会话");
    assert.ok(!chatOut.includes('"type":"work_island"'), "普通事件流不应收到 work_island 帧");

    // 重连的 notify 客户端应在 hello 快照中立即同步当前帧
    const reconReq = new EventEmitter(); reconReq.method = "GET"; reconReq.headers = {};
    const reconRes = makeSseRes();
    await routeBus(reconReq, reconRes, new URL("http://x/api/events?notify=1"), "/api/events");
    await new Promise((r) => setTimeout(r, 20));
    assert.match(reconRes.chunks.join(""), /"workIsland":\{/, "重连的 ?notify=1 应在 hello 中拿到当前工作岛快照");
    reconReq.emit("close");

    WI.stopWorkIsland();
    await new Promise((r) => setTimeout(r, 20));
    assert.match(notifyRes.chunks.join(""), /"action":"IDLE"/, "关闭开关时应向宿主发 IDLE 收起卡片");
  } finally {
    notifyReq.emit("close");
    chatReq.emit("close");
    WI.stopWorkIsland();
    SETTINGS.builtinWorkIsland = was;
    Object.assign(seam, orig);
  }
});

test("Android 宿主内置工作岛契约：标准 API 36+ Live Updates + 专属图标集 + 悬浮胶囊兜底 + Priv 鉴权", () => {
  const manifest = fs.readFileSync(path.join(root, "android", "AndroidManifest.xml"), "utf8");
  const wiJava = fs.readFileSync(path.join(root, "android", "java", "ha", "chi", "neo", "WorkIsland.java"), "utf8");
  const wiLiveJava = fs.readFileSync(path.join(root, "android", "java", "ha", "chi", "neo", "WorkIslandLiveApi.java"), "utf8");
  const wiOverlayPath = path.join(root, "android", "java", "ha", "chi", "neo", "WorkIslandOverlay.java");
  const envJava = fs.readFileSync(path.join(root, "android", "java", "ha", "chi", "neo", "Env.java"), "utf8");
  const privJava = fs.readFileSync(path.join(root, "android", "java", "ha", "chi", "neo", "Priv.java"), "utf8");
  const devside = fs.readFileSync(path.join(root, "gateway", "gw", "devside.mjs"), "utf8");

  assert.ok(manifest.includes("android.permission.POST_PROMOTED_NOTIFICATIONS"), "Manifest 应声明 Android 16+ Live Updates 权限");
  assert.ok(manifest.includes("android.permission.SYSTEM_ALERT_WINDOW"), "Manifest 应声明可选悬浮胶囊兜底所需 SYSTEM_ALERT_WINDOW 权限");
  assert.ok(fs.existsSync(wiOverlayPath), "旧安卓悬浮胶囊兜底 WorkIslandOverlay.java 应存在");
  const wiOverlayJava = fs.readFileSync(wiOverlayPath, "utf8");
  assert.ok(wiOverlayJava.includes("FLAG_NOT_TOUCHABLE") && wiOverlayJava.includes("getMaximumObscuringOpacityForTouch"),
    "WorkIslandOverlay 应保持触摸穿透与系统最大遮挡透明度限制");
  assert.ok(!manifest.includes("com.dafeiyu.workisland"), "纯内置版不应再保留旧伴侣应用包名查询");
  assert.ok(envJava.includes('"CCAPP_BUILTIN_ISLAND", "1"'), "Env.java 应告知网关启用内置工作岛");
  assert.ok(wiLiveJava.includes("android.app.Notification$ProgressStyle"), "WorkIslandLiveApi 应调用标准 ProgressStyle");
  assert.ok(wiLiveJava.includes("setRequestPromotedOngoing") && wiLiveJava.includes("setShortCriticalText"),
    "WorkIslandLiveApi 应请求 Live Updates 推广并设置胶囊短文案");
  assert.ok(!/Xiaomi|miui\.focus|superx/i.test(wiJava + wiLiveJava), "内置工作岛不应硬编码厂商私有通道或锁死单一厂商");
  assert.ok(devside.includes('iconMode: "string"') && devside.includes('overlay: "boolean"'),
    "devside.mjs island_set 应透传 iconMode 与 overlay 字段");
  for (const icon of [
    "ic_work_island", "ic_work_done", "ic_work_thinking", "ic_work_searching",
    "ic_work_reading", "ic_work_writing", "ic_work_running", "ic_work_planning",
    "ic_work_subtask", "ic_work_waiting", "ic_work_error",
  ]) {
    const p = path.join(root, "android", "res", "drawable", `${icon}.xml`);
    assert.ok(fs.existsSync(p), `原生灵动岛专属图标应存在: ${icon}.xml`);
  }
  for (const op of ["island_status", "island_set", "island_preview", "island_promo_settings", "island_overlay_settings"]) {
    assert.ok(devside.includes(`"${op}"`), `devside.mjs 应放行 ${op}`);
    assert.ok(privJava.includes(`"${op}"`), `Priv.java 应处理 ${op}`);
  }
});

test("R-88 回归：hello 快照与实时通知共用唯一帧投影，同步停止发 IDLE 且不留快照，单实例与启动优先级保持不变", async () => {
  const seam = WI._islandForTest.seam;
  const orig = { ...seam };
  const was = SETTINGS.builtinWorkIsland;
  seam.builtin = () => true;

  const parseSse = (res) => res.chunks.join("").split("\n\n")
    .map((f) => f.split("\n").find((l) => l.startsWith("data: ")))
    .filter(Boolean)
    .map((l) => JSON.parse(l.slice(6)));

  // 1) core 帧投影：onFrame 与 onFrameSync 分离、实时帧与 snapshot 字段逐项一致、IDLE 必发但不留快照
  const asyncFrames = [];
  const syncFrames = [];
  const c = createWorkIsland({
    onFrame: (f) => { asyncFrames.push(f); f.title = "MUTATED_BY_CONSUMER"; },
    onFrameSync: (f) => syncFrames.push(f),
    runs: () => [{ id: "r-p", sessionId: "s-p", startedAt: 1234, ended: false }],
    lang: () => "zh",
    throttleMs: 0,
  });
  c.handleEvent({ type: "run_start", id: "r-p", sessionId: "s-p", startedAt: 1234 });
  c.handleEvent({
    type: "tool_use",
    runId: "r-p",
    name: "update_steps",
    input: { steps: [{ title: "a", status: "done" }, { title: "b", status: "in_progress" }] },
  });
  const expectedTodoFrame = projectWorkIslandFrame("UPDATE", "整理清单", "清单 1/2", 1234, "planning", { todoDone: 1, todoTotal: 2 }, "s-p");
  assert.deepEqual(c.snapshot(), expectedTodoFrame, "消费者篡改回调参数不得污染 core.snapshot()");
  c.stop(true, true);
  assert.equal(syncFrames.length, 1, "stop(true, true) 必须走 onFrameSync 同步发出 IDLE");
  assert.deepEqual(syncFrames[0], projectWorkIslandFrame("IDLE", "工作岛", "在后台等下一轮", 0, "idle", undefined, ""));
  assert.equal(c.snapshot(), null, "IDLE 发送后不得留下快照");

  // 2) work-island 适配层：启动优先级（待确认优先）、单实例防重订阅、hello 与实时帧逐字段一致、同步停止发 IDLE 且重连无快照
  const notifyReq = new EventEmitter(); notifyReq.method = "GET"; notifyReq.headers = {};
  const notifyRes = makeSseRes();
  const reconReq1 = new EventEmitter(); reconReq1.method = "GET"; reconReq1.headers = {};
  const reconRes1 = makeSseRes();
  const reconReq2 = new EventEmitter(); reconReq2.method = "GET"; reconReq2.headers = {};
  const reconRes2 = makeSseRes();

  try {
    SETTINGS.builtinWorkIsland = true;
    seam.runs = () => [
      { id: "r-normal", sessionId: "s-normal", startedAt: 2000, ended: false, perms: [] },
      { id: "r-perm", sessionId: "s-perm", startedAt: 2100, ended: false, perms: [{ id: "p1", tool: "run_command" }] },
    ];
    WI.startWorkIsland();
    const state1 = WI._islandForTest.state();
    // 重复启动保持单实例（core / unsub 引用不变）
    WI.startWorkIsland();
    const state2 = WI._islandForTest.state();
    assert.equal(state2.core, state1.core, "重复 startWorkIsland 必须保持单实例 core");
    assert.equal(state2.unsub, state1.unsub, "重复 startWorkIsland 不得重复订阅总线");
    assert.equal(state1.core.active.id, "r-perm", "启动初始扫描必须优先选中含待确认权限的轮次");
    assert.equal(state1.core.snapshot().state, "waiting");
    assert.equal(state1.core.snapshot().sessionId, "s-perm");

    await routeBus(notifyReq, notifyRes, new URL("http://x/api/events?notify=1"), "/api/events");
    await new Promise((r) => setTimeout(r, 15));

    // 解掉权限后写入 todo 进度，再触发一次紧急等待态（保留 active.todo 且绕过 1.5s 节流），
    // 验证带 todoDone/todoTotal 的实时 work_island 帧与新连入 notify 的 hello.workIsland 逐字段全等
    seam.runs = () => [{ id: "r-perm", sessionId: "s-perm", startedAt: 2100, ended: false, perms: [] }];
    publish({ type: "perm_resolved", id: "p1", runId: "r-perm", behavior: "allow" });
    publish({
      type: "tool_use",
      runId: "r-perm",
      name: "update_steps",
      input: { steps: [{ title: "s1", status: "done" }, { title: "s2", status: "done" }, { title: "s3", status: "pending" }] },
    });
    publish({ type: "perm_request", id: "p2", runId: "r-perm", sessionId: "s-perm", tool: "edit_file" });
    await new Promise((r) => setTimeout(r, 20));

    const realtimeFrames = parseSse(notifyRes).filter((e) => e.type === "work_island").map((e) => e.frame);
    const lastRealtime = realtimeFrames.at(-1);
    assert.ok(lastRealtime, "实时通知流应收到 work_island 帧");
    assert.equal(lastRealtime.todoDone, 2, "实时帧应携带 todoDone 进度投影");
    assert.equal(lastRealtime.todoTotal, 3, "实时帧应携带 todoTotal 进度投影");
    assert.equal(lastRealtime.state, "waiting");

    await routeBus(reconReq1, reconRes1, new URL("http://x/api/events?notify=1"), "/api/events");
    await new Promise((r) => setTimeout(r, 15));
    const hello1 = parseSse(reconRes1).find((e) => e.type === "hello");
    assert.deepEqual(hello1.workIsland, lastRealtime, "hello.workIsland 必须与实时 work_island.frame 字段 100% 一致");

    // 同步停止（SIGTERM 路径）：立刻发送 IDLE，且之后新重连的 hello 不含 workIsland 快照
    WI.stopWorkIslandSync();
    await new Promise((r) => setTimeout(r, 15));
    const afterStopFrames = parseSse(notifyRes).filter((e) => e.type === "work_island").map((e) => e.frame);
    assert.equal(afterStopFrames.at(-1).action, "IDLE", "stopWorkIslandSync 必须发出 IDLE 帧");
    assert.equal(afterStopFrames.at(-1).state, "idle");

    await routeBus(reconReq2, reconRes2, new URL("http://x/api/events?notify=1"), "/api/events");
    await new Promise((r) => setTimeout(r, 15));
    const hello2 = parseSse(reconRes2).find((e) => e.type === "hello");
    assert.equal(Object.hasOwn(hello2, "workIsland"), false, "停止发送 IDLE 后 hello 不得残留 workIsland 快照");
  } finally {
    notifyReq.emit("close");
    reconReq1.emit("close");
    reconReq2.emit("close");
    WI.stopWorkIsland();
    SETTINGS.builtinWorkIsland = was;
    Object.assign(seam, orig);
  }
});
