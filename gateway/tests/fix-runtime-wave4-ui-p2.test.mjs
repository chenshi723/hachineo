// 第 4 波（收官波）专项回归测试：W3-F1..W3-F4 + C-08.1..C-08.5 + A-06..A-10
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { fileURLToPath } from "node:url";
import { CFG, PATHS } from "../gw/config.mjs";
import { encodeProjectDir, acpSessionFile, runAcpTurn, closeAcpSession } from "../gw/acp.mjs";
import { ACP_POOL } from "../gw/acp-pool.mjs";
import { prepareAcpTurnInput } from "../gw/run-prepare.mjs";
import { imageRefs } from "../gw/inlineimg.mjs";
import { transcriptItems } from "../gw/transcript.mjs";
import { routeUsage } from "../gw/usage.mjs";
import { QUEUE, laneOfItem } from "../gw/queue.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "../..");
const readRepo = (rel) => fs.readFileSync(path.join(REPO, rel), "utf8");

// ── Step 0 (W3-F1..W3-F4) 回归校验 ──────────────────────────────────────────
test("W3-F1..W3-F4: runAcpTurn restrictMode/idle disallowedTools + post-negotiate abort + reconcile + prepareAcpTurnInput", async () => {
  const workDir = fs.mkdtempSync(path.join(CFG.workspace, "w3-acp-real-"));
  const sid1 = `w3-restrict-${crypto.randomUUID()}`;
  const sidAbort = `w3-abort-${crypto.randomUUID()}`;
  const trace1 = path.join(workDir, "trace1.jsonl");
  const traceAbort = path.join(workDir, "trace-abort.jsonl");
  fs.writeFileSync(trace1, "");
  fs.writeFileSync(traceAbort, "");

  const writeAcpEntry = (dir, { sid, traceFile, waitMidTurnSetMode = false }) => {
    fs.mkdirSync(dir, { recursive: true });
    const entryPath = path.join(dir, "acp");
    const src = `#!${process.execPath}
"use strict";
const fs = require("node:fs");
const path = require("node:path");
const readline = require("node:readline");
const SID = ${JSON.stringify(sid)};
const TRACE = ${JSON.stringify(traceFile)};
const WAIT_MID = ${JSON.stringify(Boolean(waitMidTurnSetMode))};
const WORK_DIR = ${JSON.stringify(dir)};
const trace = (rec) => fs.appendFileSync(TRACE, JSON.stringify(rec) + "\\n");
const send = (obj) => process.stdout.write(JSON.stringify(obj) + "\\n");

trace({ type: "spawn", argv: process.argv.slice(2) });
let pendingPrompt = null;
let promptDone = false;
const pendingIdlePerms = new Map();

function finishPendingPrompt() {
  if (!pendingPrompt) return;
  const cur = pendingPrompt;
  pendingPrompt = null;
  if (cur.timer) clearTimeout(cur.timer);
  promptDone = true;
  send({ jsonrpc: "2.0", id: cur.id, result: { stopReason: "end_turn" } });
}

const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  const raw = line.trim();
  if (!raw) return;
  const msg = JSON.parse(raw);

  if (pendingIdlePerms.has(msg.id) && (Object.hasOwn(msg, "result") || Object.hasOwn(msg, "error"))) {
    const label = pendingIdlePerms.get(msg.id);
    pendingIdlePerms.delete(msg.id);
    trace({ type: "idle_perm_res", label, result: msg.result ?? null, error: msg.error ?? null });
    return;
  }

  if (msg.id === undefined) {
    trace({ type: "notify", method: msg.method });
    if (msg.method === "test/trigger_idle_perms") {
      const opts = [
        { optionId: "allow_once", kind: "allow_once" },
        { optionId: "allow_always", kind: "allow_always" },
        { optionId: "reject_once", kind: "reject_once" },
      ];
      pendingIdlePerms.set(901, "bash");
      send({
        jsonrpc: "2.0",
        id: 901,
        method: "session/request_permission",
        params: {
          sessionId: SID,
          toolCall: { toolCallId: "tc-idle-bash", title: "run_command", name: "run_command", kind: "execute", rawInput: { CommandLine: "echo hi" } },
          options: opts,
        },
      });
      pendingIdlePerms.set(902, "read");
      send({
        jsonrpc: "2.0",
        id: 902,
        method: "session/request_permission",
        params: {
          sessionId: SID,
          toolCall: { toolCallId: "tc-idle-read", title: "read_file", name: "read_file", kind: "read", rawInput: { path: path.join(WORK_DIR, "ok.txt") } },
          options: opts,
        },
      });
    }
    return;
  }

  trace({ type: "req", method: msg.method, params: msg.params ?? null });
  if (msg.method === "initialize") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { sessionCapabilities: { resume: {} } } } });
  }
  if (msg.method === "session/new" || msg.method === "session/resume") {
    return send({
      jsonrpc: "2.0",
      id: msg.id,
      result: {
        sessionId: SID,
        models: { currentModelId: "gemini-4-neon" },
        modes: { currentModeId: "default", availableModes: [{ id: "default" }, { id: "accept-edits" }, { id: "bypassPermissions" }] },
      },
    });
  }
  if (msg.method === "session/set_mode") {
    trace({ type: "set_mode", modeId: msg.params?.modeId || "", midTurn: Boolean(pendingPrompt) });
    send({ jsonrpc: "2.0", id: msg.id, result: { ok: true } });
    if (pendingPrompt) finishPendingPrompt();
    return;
  }
  if (msg.method === "session/set_config_option") {
    return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  }
  if (msg.method === "session/prompt") {
    trace({ type: "prompt" });
    send({
      jsonrpc: "2.0",
      method: "session/update",
      params: { sessionId: SID, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "mid-turn-ready" } } },
    });
    if (WAIT_MID && !promptDone) {
      pendingPrompt = { id: msg.id, timer: setTimeout(finishPendingPrompt, 3000) };
      return;
    }
    return send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
  }
});
`;
    fs.writeFileSync(entryPath, src, { mode: 0o755 });
    return entryPath;
  };

  const readTrace = (file) => fs.readFileSync(file, "utf8").split("\n").filter(Boolean).map((l) => JSON.parse(l));
  const waitUntil = async (pred, ms = 3000) => {
    const end = Date.now() + ms;
    while (Date.now() < end) {
      if (pred()) return true;
      await new Promise((r) => setTimeout(r, 15));
    }
    return Boolean(pred());
  };

  try {
    // 1) W3-F1 真实 runAcpTurn 行为闭环：bypassPermissions + disallowedTools:["Bash"]
    const dir1 = path.join(workDir, "case-restrict");
    writeAcpEntry(dir1, { sid: sid1, traceFile: trace1, waitMidTurnSetMode: true });
    const run1 = { id: "r-w3-restrict", bgList: [], bgTasks: 0 };
    let midSetModeP = null;
    const r1 = await runAcpTurn({
      bin: process.execPath,
      args: ["acp"],
      cwd: dir1,
      env: { ...process.env },
      sessionId: sid1,
      prompt: "test restrictMode",
      permMode: "bypassPermissions",
      disallowedTools: ["Bash"],
      run: run1,
      keepAlive: true,
      emit: (ev) => {
        if (!midSetModeP && ev.type === "text_delta" && String(ev.text || "").includes("mid-turn-ready")) {
          midSetModeP = run1.setMode("bypassPermissions");
        }
      },
    });
    if (midSetModeP) await midSetModeP;
    assert.equal(r1.ok, true, r1.error || "");

    const evs1 = readTrace(trace1);
    const spawn1 = evs1.find((e) => e.type === "spawn");
    assert.ok(spawn1, "应真实派生 ACP mock 进程");
    assert.equal(
      spawn1.argv.includes("--dangerously-skip-permissions"),
      false,
      `存在 disallowedTools 时绝不得注入 --dangerously-skip-permissions，实际 argv=${JSON.stringify(spawn1.argv)}`,
    );
    const setModes1 = evs1.filter((e) => e.type === "set_mode");
    assert.ok(setModes1.length >= 2, `应观测到握手与回合中两次 set_mode，实际=${JSON.stringify(setModes1)}`);
    assert.equal(setModes1[0].modeId, "default", "握手阶段 restrictMode 必须把 bypassPermissions 压回 default");
    assert.equal(setModes1[0].midTurn, false);
    assert.equal(setModes1[1].modeId, "default", "回合中 run.setMode(bypassPermissions) 仍必须压回 default");
    assert.equal(setModes1[1].midTurn, true);

    // 入池后由真实常驻进程反向发 session/request_permission，走真实 acp-idle.mjs 裁决
    const parked = ACP_POOL.get(sid1);
    assert.ok(parked, "keepAlive 回合结束后应入 ACP_POOL");
    parked.client.notify("test/trigger_idle_perms", {});
    const gotIdle = await waitUntil(() => readTrace(trace1).filter((e) => e.type === "idle_perm_res").length >= 2);
    assert.equal(gotIdle, true, "应收到两条空闲权限反向 RPC 响应");
    const idleRes = readTrace(trace1).filter((e) => e.type === "idle_perm_res");
    const bashRes = idleRes.find((e) => e.label === "bash");
    const readRes = idleRes.find((e) => e.label === "read");
    assert.deepEqual(
      bashRes?.result,
      { outcome: { outcome: "selected", optionId: "reject_once" } },
      "空闲池中 disallowedTools 命中的 run_command (Bash) 必须被 acp-idle.mjs 拒绝",
    );
    assert.deepEqual(
      readRes?.result,
      { outcome: { outcome: "selected", optionId: "allow_once" } },
      "空闲池中未被禁用的 read_file 在 bypassPermissions 下应返回 allow_once",
    );

    // 2) W3-F2 真实 post-negotiate abort (acp.mjs:405)：在 negotiate 完成前标记 aborted -> 不发 prompt、不入池
    const dirAbort = path.join(workDir, "case-abort");
    writeAcpEntry(dirAbort, { sid: sidAbort, traceFile: traceAbort, waitMidTurnSetMode: false });
    const runAbort = { id: "r-w3-abort", bgList: [], bgTasks: 0 };
    const rAbort = await runAcpTurn({
      bin: process.execPath,
      args: ["acp"],
      cwd: dirAbort,
      env: { ...process.env },
      sessionId: sidAbort,
      prompt: "must-abort-before-prompt",
      permMode: "default",
      run: runAbort,
      keepAlive: true,
      emit: (ev) => {
        if (ev.type === "init") runAbort.aborted = true;
      },
    });
    assert.equal(rAbort.ok, false, "post-negotiate abort 必须返回 ok:false");
    assert.equal(readTrace(traceAbort).some((e) => e.type === "prompt"), false, "aborted 后绝不得发送 session/prompt");
    assert.equal(ACP_POOL.has(sidAbort), false, "aborted 后绝不得将客户端入池");

    // 3) W3-F3: agyReconcileCli 卸载标记校验
    const { agyReconcileCli } = await import("../gw/agy-ext-ops.mjs");
    const recTmp = fs.mkdtempSync(path.join(CFG.home, "w3-rec-"));
    const fakePrefix = path.join(recTmp, "usr");
    fs.mkdirSync(fakePrefix, { recursive: true });
    const prevAgyPath = PATHS.agy;
    PATHS.agy = path.join(recTmp, "nonexistent-agy-bin");
    try {
      assert.equal(agyReconcileCli({ prefix: fakePrefix }).length, 1, "无卸载标记且缺 agy 时应报错");
      fs.writeFileSync(path.join(recTmp, ".agy-uninstalled"), "1\n");
      assert.equal(agyReconcileCli({ prefix: fakePrefix }).length, 0, "有 .agy-uninstalled 标记时不应报缺 agy");
      fs.unlinkSync(path.join(recTmp, ".agy-uninstalled"));
      fs.writeFileSync(path.join(recTmp, ".claude-uninstalled"), "1\n");
      assert.equal(agyReconcileCli({ prefix: fakePrefix }).length, 0, "兼容 .claude-uninstalled 旧标记时不应报缺 agy");
    } finally {
      PATHS.agy = prevAgyPath;
      fs.rmSync(recTmp, { recursive: true, force: true });
    }

    // 4) W3-F4: 真实 prepareAcpTurnInput 自定义指令展开 -> isSlashCmd 转为 false
    const cmdDir = path.join(workDir, ".claude", "commands");
    fs.mkdirSync(cmdDir, { recursive: true });
    fs.writeFileSync(path.join(cmdDir, "w4expand.md"), "---\ndescription: wave4 test cmd\n---\nExpanded body: $ARGUMENTS\n");
    const expanded = prepareAcpTurnInput("/w4expand alpha beta", { cwd: workDir, syncOnly: true });
    assert.equal(expanded.isSlashCmd, false, "自定义常用指令展开后 isSlashCmd 必须为 false");
    assert.equal(expanded.displayMsg, "/w4expand alpha beta");
    assert.match(expanded.acpPrompt, /Expanded body: alpha beta/);
    const builtinSlash = prepareAcpTurnInput("/compact", { cwd: workDir, syncOnly: true });
    assert.equal(builtinSlash.isSlashCmd, true, "未展开的内建斜杠命令应保持 isSlashCmd === true");
  } finally {
    closeAcpSession(sid1, { immediate: true });
    closeAcpSession(sidAbort, { immediate: true });
    fs.rmSync(workDir, { recursive: true, force: true });
  }
});

// ── C-08.5: 长路径 encodeProjectDir + 桥损坏自救 + overlayfs ctimeNs 豁免 ───
test("C-08.5: encodeProjectDir 长路径截断哈希对齐 projEnc 且 acpSessionFile 兼容旧路径", () => {
  const shortPath = "/data/user/0/ha.chi.neo/files/home/workspace/demo";
  assert.equal(encodeProjectDir(shortPath), shortPath.replace(/[^A-Za-z0-9]/g, "-"));

  const longPath = "/data/user/0/ha.chi.neo/files/home/workspace/" + "very-long-segment-".repeat(20) + "leaf";
  const enc = encodeProjectDir(longPath);
  const raw = longPath.replace(/[^A-Za-z0-9]/g, "-");
  const expected = raw.slice(0, 200) + "-" + crypto.createHash("sha256").update(path.resolve(longPath)).digest("hex").slice(0, 8);
  assert.equal(enc, expected);
  assert.ok(enc.length <= 209, `编码目录长度应 <=209，实际 ${enc.length}`);

  const f = acpSessionFile(longPath, "11111111-2222-4333-8444-555555555555");
  assert.ok(f.includes(path.sep + expected + path.sep), `会话文件应落在截断哈希目录下: ${f}`);
});

test("C-08.5: projects 含只读记忆端点", () => {
  const pj = readRepo("gateway/gw/projects.mjs");
  assert.ok(pj.includes('if (sub === "/memory")'));
  assert.ok(pj.includes("function readMemoryFile("));
});

// ── A-06 & A-09: Java 宿主原子同步、PID 持久化、剥离令牌与 bin/claude ────────
test("A-06 & A-09: Java 宿主剥离 CCAPP_TOKEN_FILE、.gateway.pid 收割、AppFiles.ensureSynced、Env.proc 与 bin/claude 延迟 unset", () => {
  const share = readRepo("android/java/ha/chi/neo/Share.java");
  assert.ok(share.includes('pb.environment().remove("CCAPP_TOKEN_FILE")'));
  assert.ok(share.includes("env.proc("));

  const upd = [
    "android/java/ha/chi/neo/Updater.java",
    "android/java/ha/chi/neo/UpdaterClaudeFlow.java",
    "android/java/ha/chi/neo/UpdaterAppFlow.java",
    "android/java/ha/chi/neo/UpdaterDevkitStaging.java",
    "android/java/ha/chi/neo/UpdaterDevkitOps.java",
  ].map(readRepo).join("\n");
  assert.ok(upd.includes('pb.environment().remove("CCAPP_TOKEN_FILE")'));
  assert.ok(upd.includes("env.proc("));

  const ins = [
    "android/java/ha/chi/neo/Installer.java",
    "android/java/ha/chi/neo/InstallerAssetStage.java",
    "android/java/ha/chi/neo/InstallerCarryHelper.java",
  ].map(readRepo).join("\n");
  assert.ok(ins.includes('pb.environment().remove("CCAPP_TOKEN_FILE")'));
  assert.ok(ins.includes("env.proc(cmd)"));

  const gw = readRepo("android/java/ha/chi/neo/GatewayService.java");
  assert.ok(gw.includes('GW_PID_FILE = ".gateway.pid"'));
  assert.ok(gw.includes("writeGatewayPid(env.files, gpid, gst)"));
  assert.ok(gw.includes("readGatewayPid(env.files)"));
  assert.ok(gw.includes("AppFiles.ensureSynced("));

  const appf = readRepo("android/java/ha/chi/neo/AppFiles.java");
  assert.ok(appf.includes("static synchronized SyncResult ensureSynced("));

  const main = readRepo("android/java/ha/chi/neo/MainActivity.java");
  assert.ok(main.includes("AppFiles.ensureSynced("));

  const envJava = readRepo("android/java/ha/chi/neo/Env.java");
  assert.ok(envJava.includes("ProcessBuilder proc(String... argv)"));
  assert.ok(envJava.includes('e.put("TERMUX_EXEC__PROC_SELF_EXE", cmd.get(1))'));
  assert.ok(envJava.includes('e.put("ANDROID__BUILD_VERSION_SDK", String.valueOf(android.os.Build.VERSION.SDK_INT))'));
});

// ── A-07: 新会话车道隔离与定时任务忙等含未挂起队列 ──────────────────────────
test("A-07: 新会话独立车道互不串入且 sched fireNow 计入未挂起 QUEUE 项", () => {
  const a = { id: "r_new_a", sessionId: null, follow: null };
  const b = { id: "r_new_b", sessionId: null, follow: null };
  assert.equal(laneOfItem(a), "n:r_new_a");
  assert.equal(laneOfItem(b), "n:r_new_b");
  assert.notEqual(laneOfItem(a), laneOfItem(b));

  const qSrc = readRepo("gateway/gw/queue.mjs");
  assert.ok(qSrc.includes("!!item.follow && (item.follow === run.id || laneOfItem(item) === run.lane)"),
    "新会话（!sessionId && !follow）不得在 tryInject 中误注入已有轮次");

  const scSrc = readRepo("gateway/gw/sched.mjs");
  assert.ok(scSrc.includes("const busySlots = () => RUNS.size + runnableQueueCount();"));
  assert.ok(scSrc.includes("while (busySlots() >= maxParallel())"));
});

// ── A-08: 带空格引号图片路径 @"..." 提取与历史去重 ──────────────────────────
test("A-08: inlineimg imageRefs 与 transcriptItems 正确支持带空格引号附图 @\"/path/with space.png\"", () => {
  const dir = path.join(CFG.workspace, "wave4-img dir");
  fs.mkdirSync(dir, { recursive: true });
  const imgFile = path.join(dir, "my screen shot.png");
  const pngHeader = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0x00, 0x00, 0x0d]);
  fs.writeFileSync(imgFile, pngHeader);
  try {
    const refs = imageRefs(`请看这张图 @"${imgFile}" 谢谢`);
    assert.deepEqual(refs, [imgFile]);

    const items = transcriptItems({
      type: "user",
      uuid: "u-img-space",
      message: {
        role: "user",
        content: [
          { type: "text", text: `请看这张图 @"${imgFile}"` },
          { type: "image", source: { type: "base64", media_type: "image/png", data: pngHeader.toString("base64") } },
        ],
      },
    });
    assert.equal(items.length, 1);
    assert.equal(items[0].role, "user");
    assert.ok(!items[0].text.includes("[图片]"), `已有 @\"...\" 路径不应多出 [图片]: ${items[0].text}`);

    const plainItems = transcriptItems({
      type: "user",
      uuid: "u-img-plain",
      message: {
        role: "user",
        content: [
          { type: "text", text: "没有路径的纯图消息" },
          { type: "image", source: { type: "base64", media_type: "image/png", data: pngHeader.toString("base64") } },
        ],
      },
    });
    assert.ok(plainItems[0].text.includes("[图片]"), "无路径图片消息仍应保留 [图片] 占位");
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

// ── A-10: usageImport 单文件容错 + 前端生命周期 ──────────────────────────────

test("A-10: usageImport 单文件读错（如目录冒名 .jsonl / 并发删除）不中断整轮统计补算", async () => {
  const projDir = path.join(PATHS.projects, "wave4-usage-resilience");
  fs.mkdirSync(projDir, { recursive: true });
  // 用同名目录模拟 createReadStream 异步 EISDIR 错误，且旁边放一个合法历史会话
  const badJsonl = path.join(projDir, "bad-dir.jsonl");
  fs.mkdirSync(badJsonl, { recursive: true });
  const goodSid = "99999999-aaaa-4bbb-8ccc-dddddddddddd";
  const goodJsonl = path.join(projDir, `${goodSid}.jsonl`);
  const oldTs = new Date(Date.now() - 48 * 3600e3).toISOString();
  fs.writeFileSync(goodJsonl, [
    JSON.stringify({ type: "user", uuid: "u-w4-1", sessionId: goodSid, timestamp: oldTs, message: { role: "user", content: "hello usage resilience" } }),
    JSON.stringify({ type: "assistant", uuid: "a-w4-1", sessionId: goodSid, timestamp: oldTs, message: { id: "msg-w4-1", role: "assistant", model: "claude-sonnet-4-6", content: [{ type: "text", text: "ok" }], usage: { input_tokens: 10, output_tokens: 5 } } }),
  ].join("\n") + "\n");
  try {
    let status = 0, body = null;
    const { Readable } = await import("node:stream");
    const req = Object.assign(Readable.from([Buffer.from("{}")]), { method: "POST", headers: {} });
    const res = {
      writeHead(code) { status = code; },
      end(chunk) { body = JSON.parse(String(chunk || "{}")); },
    };
    await routeUsage(req, res, new URL("http://localhost/api/usage/import"), "/api/usage/import");
    assert.equal(status, 200);
    assert.equal(body?.ok, true);
    assert.ok(body.prompts >= 1, `遇到损坏/不可读 .jsonl 后仍应完成其余文件导入，got=${JSON.stringify(body)}`);
  } finally {
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});
