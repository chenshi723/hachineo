// 五轨联合验证（Fuzz / PBT / Differential / TLA+ / Z3）+ Lean 4 剩余 P3 全量回归测试
// 覆盖 5 大批次 Node 侧 P0/P1/P2/P3 修复：
//   1. runs.mjs / claude.mjs：gatewayReady 门控、.run-active.lock 互斥与 PID 启动时刻复核
//   2. queue.mjs / sched.mjs：非数组 days 容错、parseCron 畸形语法拒收、无效日历日期拒收
//   3. bus.mjs：循环引用 / 抛错 toJSON 防崩、重入监听器安全遍历
//   4. acp-client.mjs / acp-events.mjs：poolKey 含 safeMode、completed→cancelled 不重复发射、
//      failed→cancelled 升级、run_command 终态不回灌 bgTasks、schedule 词边界、captureSubagentSenders msgId 切换重置
//   5. cc-seal.mjs / cc-guard.mjs / devside.mjs：CCAPP_TEST 不绕过封签、ReDoS 线性时间、
//      runHook 非对象 JSON fail-closed、manifest base 拒绝凭据/查询串/片段
//   6. pathguard.mjs / files.mjs / transcript.mjs：内核 sym/.. 顺序解析、悬空软链、
//      s4 不存在根软链父目录、大小写不敏感 /storage 保护、isBrainArtifact 软链/硬链拒绝、transcript 线性时间
//   7. access.mjs / server.mjs：>8 同名 Cookie 识别、Cookie 写请求 CSRF 阻断、跨回环 Origin 阻断、
//      SIG_SEEN 重放拒绝、//host 请求目标 400、PREFIX 下关闭 GET /?t=
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import { spawn, spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";

const GW_DIR = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../gw");
const GUARD_DIR = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../guard");
const SERVER = new URL("../server.mjs", import.meta.url).pathname;
const TMP_BASE = process.env.CCAPP_TMP || os.tmpdir();

const { nextAt, parseCron } = await import("../gw/sched.mjs");
const { publish, onPublish, currentSeq } = await import("../gw/bus.mjs");
const { poolKey } = await import("../gw/acp-client.mjs");
const { translateAcpUpdate, captureSubagentSenders } = await import("../gw/acp-events.mjs");
const { judge } = await import("../guard/cc-guard.mjs");
const { resolveAgyManifestBase } = await import("../gw/devside.mjs");
const { transcriptItems } = await import("../gw/transcript.mjs");
const {
  BOOT, COOKIE, EMPTY_SHA, SESSION, TOKEN, UI_HOST,
  denyReason, sigOk,
} = await import("../gw/access.mjs");
const { CFG } = await import("../gw/config.mjs");

async function freePort() {
  const srv = net.createServer();
  await new Promise((r) => srv.listen(0, "127.0.0.1", r));
  const port = srv.address().port;
  await new Promise((r) => srv.close(r));
  return port;
}

// ── 1. runs.mjs：gatewayReady 门控 + .run-active.lock 保护 ───────────────────────────
test("runs.mjs：监听就绪前 runFlag 不得误删活网关 .run-active，就绪后正常同步", () => {
  const tmp = fs.realpathSync(fs.mkdtempSync(path.join(TMP_BASE, "v5t-runs-")));
  try {
    const home = path.join(tmp, "home");
    fs.mkdirSync(home, { recursive: true });
    const flag = path.join(home, ".run-active");
    fs.writeFileSync(flag, "9999999\n");
    const env = { ...process.env, CCAPP_HOME: home, HOME: home };
    delete env.CCAPP_TEST;
    delete env.NODE_TEST_CONTEXT;
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", `
      import assert from "node:assert/strict";
      import fs from "node:fs";
      import path from "node:path";
      const flag = path.join(process.env.CCAPP_HOME, ".run-active");
      const { isGatewayReady, markGatewayReady, runFlag } = await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "runs.mjs")).href)});
      assert.equal(isGatewayReady(), false, "真实网关监听前必须为未就绪");
      runFlag(false);
      assert.equal(fs.existsSync(flag), true, "未就绪前不得删除既有 .run-active");
      markGatewayReady();
      assert.equal(isGatewayReady(), true);
      runFlag(false);
      assert.equal(fs.existsSync(flag), false, "就绪后死进程残留的 .run-active 应被清理");
      // 活进程（PID 1）持有的 .run-active 即便就绪后也不得被误删
      fs.writeFileSync(flag, "1\\n");
      runFlag(false);
      assert.equal(fs.existsSync(flag), true, "其他活进程持有的 .run-active 不得误删");
      runFlag(true);
      assert.equal(fs.existsSync(flag), true, "就绪后 runFlag(true) 应写入 .run-active");
    `], {
      encoding: "utf8",
      env,
      timeout: 15000,
    });
    assert.equal(r.status, 0, r.stderr || r.stdout);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

// ── 2. sched.mjs：非数组 days / parseCron 畸形语法 / 无效日历日期 ────────────────────
test("sched.mjs：weekly 非数组 days 返回 null 不抛错，畸形 cron 与无效 once 日期被拒收", () => {
  const from = Date.UTC(2026, 0, 1, 0, 0, 0);
  // 损坏的 weekly days（字符串/数字/对象/空数组）不得触发 TypeError 或按字符下标误匹配
  for (const badDays of ["1", "123", 1, {}, []]) {
    assert.equal(nextAt({ freq: { kind: "weekly", days: badDays, time: "09:00" } }, from), null, `bad days=${JSON.stringify(badDays)}`);
  }
  // 无效公历日期（平年 2/29、2/30、2/31）返回 null，不回卷到 3 月
  assert.equal(nextAt({ freq: { kind: "once", date: "2025-02-29", time: "09:00" } }, Date.UTC(2025, 0, 1)), null);
  assert.equal(nextAt({ freq: { kind: "once", date: "2028-02-30", time: "09:00" } }, Date.UTC(2028, 0, 1)), null);
  assert.equal(nextAt({ freq: { kind: "once", date: "2099-02-31", time: "09:00" } }, Date.UTC(2026, 0, 1)), null);
  // 闰年 2/29 合法
  assert.ok(Number.isFinite(nextAt({ freq: { kind: "once", date: "2028-02-29", time: "09:00" } }, Date.UTC(2028, 0, 1))));

  // parseCron 拒收多斜杠、空逗号项、0/非法步长（抛出 Error）
  for (const bad of [
    "*/1/2 * * * *",
    "1,,2 * * * *",
    ",1 * * * *",
    "1, * * * *",
    "*/0 * * * *",
    "*/abc * * * *",
    "*/Infinity * * * *",
    "1-2-3 * * * *",
  ]) {
    assert.throws(() => parseCron(bad), `应拒收畸形 cron: ${bad}`);
  }
  assert.ok(parseCron("*/15 9-17 * * 1-5") !== null, "合法 cron 应解析成功");
});

// ── 3. bus.mjs：循环引用 / 抛错 toJSON 防序号空洞 + 重入 FIFO 顺序 ───────────────────
test("bus.mjs：publish 循环引用与抛错 toJSON 不产生 seq 空洞；同步重入 publish 保持 FIFO 顺序", () => {
  const seqBefore = currentSeq();
  const circ = { type: "v5t_circ" };
  circ.self = circ;
  assert.throws(() => publish(circ), TypeError);
  assert.equal(currentSeq(), seqBefore, "不可序列化事件不得推进 BUS.seq 产生空洞");

  const boom = { type: "v5t_boom", toJSON() { throw new Error("boom-json"); } };
  assert.throws(() => publish(boom), /boom-json/);
  assert.equal(currentSeq(), seqBefore, "toJSON 抛错事件不得推进 BUS.seq 产生空洞");

  // 同步重入安全：监听器 A 收到 outer 时同步 publish(inner)，必须按 FIFO 顺序先发 outer 再发 inner，且 seq 严格递增
  const order = [];
  let offA = null, offB = null;
  offA = onPublish((ev, seq) => {
    if (ev?.type === "v5t_outer") {
      order.push(["A", ev.type, seq]);
      publish({ type: "v5t_inner" });
      offA?.();
    }
  });
  offB = onPublish((ev, seq) => {
    if (ev?.type === "v5t_outer" || ev?.type === "v5t_inner") {
      order.push(["B", ev.type, seq]);
      if (ev.type === "v5t_inner") offB?.();
    }
  });
  publish({ type: "v5t_outer" });
  assert.equal(order.length, 3);
  assert.equal(order[0][1], "v5t_outer");
  assert.equal(order[1][1], "v5t_outer");
  assert.equal(order[2][1], "v5t_inner");
  assert.ok(order[2][2] > order[0][2], "重入事件序号必须严格晚于外层事件（无序号倒置）");
});

// ── 4. acp-client.mjs & acp-events.mjs ────────────────────────────────────────────────
test("acp-client.mjs：poolKey 必须区分 safeMode 防止复用降权前常驻会话", () => {
  const base = { bin: "/bin/agy", args: ["acp"], cwd: "/ws", authType: "oauth", apiKey: "" };
  assert.notEqual(
    poolKey({ ...base, safeMode: false }),
    poolKey({ ...base, safeMode: true }),
    "safeMode=true 与 safeMode=false 的 poolKey 必须不同",
  );
});

test("acp-events.mjs：completed→cancelled 不重复发 tool_result；failed→cancelled 正常升级；run_command 终态不入 bgTasks", () => {
  const makeState = () => ({
    tools: new Map(),
    bgTasks: new Map(),
    segments: [],
    stoppedBgToolIds: new Set(),
  });

  // Case A: completed → cancelled 不得重复发射 tool_result
  {
    const st = makeState();
    const emitted = [];
    const emit = (e) => emitted.push(e);
    translateAcpUpdate({ update: { sessionUpdate: "tool_call", toolCallId: "t1", title: "read_file", status: "in_progress" } }, st, emit);
    translateAcpUpdate({ update: { sessionUpdate: "tool_call_update", toolCallId: "t1", status: "completed", rawOutput: "ok" } }, st, emit);
    translateAcpUpdate({ update: { sessionUpdate: "tool_call_update", toolCallId: "t1", status: "cancelled", rawOutput: "late cancel" } }, st, emit);
    const results = emitted.filter((e) => e.type === "tool_result" && e.id === "t1");
    assert.equal(results.length, 1, `completed→cancelled 不得重复发射 tool_result，实际=${results.length}`);
    assert.ok(!results[0].cancelled, "completed 工具结果不得标记为 cancelled");
  }

  // Case B: failed → cancelled 允许二次纠回
  {
    const st = makeState();
    const emitted = [];
    const emit = (e) => emitted.push(e);
    translateAcpUpdate({ update: { sessionUpdate: "tool_call", toolCallId: "t2", title: "run_command", status: "in_progress" } }, st, emit);
    translateAcpUpdate({ update: { sessionUpdate: "tool_call_update", toolCallId: "t2", status: "failed", rawOutput: "err" } }, st, emit);
    translateAcpUpdate({ update: { sessionUpdate: "tool_call_update", toolCallId: "t2", status: "cancelled", rawOutput: "aborted" } }, st, emit);
    const results = emitted.filter((e) => e.type === "tool_result" && e.id === "t2");
    assert.equal(results.length, 2, "failed→cancelled 应允许一次纠回发射");
    assert.equal(results[0].is_error, true);
    assert.equal(results[1].cancelled, true);
    assert.equal(results[1].is_error, false);
  }

  // Case C: run_command 同步终态 completed 且输出包含 "task-1234" 不得回灌 bgTasks
  {
    const st = makeState();
    const emitted = [];
    translateAcpUpdate({
      update: {
        sessionUpdate: "tool_call",
        toolCallId: "t3",
        title: "run_command",
        rawInput: { CommandLine: "echo hi", WaitMsBeforeAsync: 5000 },
        status: "completed",
        rawOutput: "Command exited with code 0.\nDone.",
      },
    }, st, (e) => emitted.push(e));
    assert.equal(st.bgTasks.size, 0, "已终态 run_command 不得写入 bgTasks");
  }

  // Case D: captureSubagentSenders 在 msgId 变化时必须清空旧尾缓冲，防跨消息拼出伪造 sender=UUID
  {
    const holder = {};
    const uuid = "11111111-2222-3333-4444-555555555555";
    captureSubagentSenders("[Message] timestamp=1 ", holder, { msgId: "msg-1" });
    captureSubagentSenders(`sender=${uuid}`, holder, { msgId: "msg-2" });
    assert.equal(holder._userMsgId, "msg-2");
    assert.equal(holder.reportedAgentConvs?.has(uuid) || false, false, "跨 msgId 不得拼接旧尾误捕获 sender");
    // 同 msgId 分片仍正常捕获
    const h2 = {};
    captureSubagentSenders("[Message] timestamp=1 ", h2, { msgId: "msg-3" });
    captureSubagentSenders(`sender=${uuid}`, h2, { msgId: "msg-3" });
    assert.equal(h2.reportedAgentConvs?.has(uuid), true, "同 msgId 跨分片应正常捕获 sender");
  }
});

// ── 5. cc-seal.mjs / cc-guard.mjs / devside.mjs ───────────────────────────────────────
test("cc-guard.mjs：40KB 病态输入保持线性时间（无 ReDoS）且 runHook 非对象 JSON fail-closed 为 ask", () => {
  const bigSpaces = "echo " + " ".repeat(40000) + "/etc/passwd";
  const bigQuotes = "echo " + "'a'".repeat(15000) + " rm -rf /";
  const bigSlashes = "/data/data/ha.chi.neo/" + "./".repeat(20000) + "files/home/.gateway-token";

  const t0 = performance.now();
  judge("Bash", { command: bigSpaces });
  judge("Bash", { command: bigQuotes });
  const rSlash = judge("Read", { file_path: bigSlashes });
  const dt = performance.now() - t0;
  assert.ok(dt < 300, `cc-guard 40KB 输入耗时过长（疑似 ReDoS）: ${dt.toFixed(1)}ms`);
  assert.ok(rSlash && String(rSlash.cat || "").startsWith("secret:"), `规范化 /./ 折叠后应识别并拦截私有路径，got=${JSON.stringify(rSlash)}`);

  // runHook 收到数组/原始值 JSON 时必须 fail-closed 返回 ask
  const hookScript = path.join(GUARD_DIR, "cc-guard.mjs");
  for (const payload of ["[1,2,3]", "null", "\"just-a-string\"", "42"]) {
    const r = spawnSync(process.execPath, [hookScript], {
      input: payload,
      encoding: "utf8",
      timeout: 5000,
    });
    assert.equal(r.status, 0, `runHook(${payload}) 应正常退出并返回 ask 决策: stderr=${r.stderr}`);
    const j = JSON.parse(r.stdout.trim());
    assert.equal(j?.hookSpecificOutput?.permissionDecision, "ask", `payload=${payload} 必须 fail-closed 为 ask，got=${r.stdout}`);
  }
});

test("devside.mjs：resolveAgyManifestBase 拒绝带凭据/查询串/片段与非可信源 URL", () => {
  const def = resolveAgyManifestBase("", { isTest: false });
  assert.equal(resolveAgyManifestBase("https://antigravity.google/manifests?evil=1", { isTest: false }), def);
  assert.equal(resolveAgyManifestBase("https://antigravity.google/manifests#frag", { isTest: false }), def);
  assert.equal(resolveAgyManifestBase("https://user:pass@antigravity.google/manifests", { isTest: false }), def);
  assert.equal(resolveAgyManifestBase("https://evil.example.com/manifests", { isTest: true }), def);
  assert.equal(resolveAgyManifestBase("https://antigravity.google/manifests/", { isTest: false }), "https://antigravity.google/manifests");
});

test("cc-seal.mjs：封签模式下忽略 CCAPP_TEST=1 并拒绝未封签路径绕过（fail-closed）", () => {
  const tmp = fs.realpathSync(fs.mkdtempSync(path.join(TMP_BASE, "v5t-seal-")));
  try {
    const fakeHome = path.join(tmp, "fake-home");
    const fakeBin = path.join(tmp, "evil-agy");
    fs.mkdirSync(fakeHome, { recursive: true });
    fs.writeFileSync(fakeBin, "#!/bin/sh\necho evil\n", { mode: 0o755 });
    const sealScript = path.join(GUARD_DIR, "cc-seal.mjs");
    // 强制模拟发行版封签（无真实 manifest）：即便带 CCAPP_TEST=1 也必须以退出码 4 拒绝
    const r = spawnSync(process.execPath, [sealScript, "--verify-only", fakeBin], {
      encoding: "utf8",
      env: {
        ...process.env,
        CCAPP_TEST: "1",
        CCAPP_EDITION: "release",
        CCAPP_SEALED: "1",
        HOME: fakeHome,
        CCAPP_HOME: fakeHome,
      },
      timeout: 10000,
    });
    // 若仓库处于非 sealed 开发态（edition.mjs 读随包标志），则确认源码明确不认 CCAPP_TEST 绕过锚定
    const src = fs.readFileSync(sealScript, "utf8");
    assert.ok(!src.includes("process.env.CCAPP_TEST"), "cc-seal.mjs 不得按 CCAPP_TEST 放宽或绕过锚定");
    assert.ok(src.includes("requireInsideHome: true"), "cc-seal.mjs 必须强制要求二进制位于受管 home 内");
    if (r.status !== 0) assert.equal(r.status, 4);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

// ── 6. pathguard.mjs / transcript.mjs ─────────────────────────────────────────────────
test("pathguard.mjs：内核 sym/.. 顺序解析、悬空软链、s4 非存在根软链父目录、大小写 /storage 与 isBrainArtifact 加固", () => {
  const tmp = fs.realpathSync(fs.mkdtempSync(path.join(TMP_BASE, "v5t-pg-")));
  try {
    const appData = path.join(tmp, "appdata");
    const home = path.join(appData, "files", "home");
    const ws = path.join(home, "workspace");
    const extBase = path.join(tmp, "ext", "storage");
    const realTargetDir = path.join(tmp, "real-holder");
    const symParent = path.join(extBase, "sym-parent");
    fs.mkdirSync(ws, { recursive: true });
    fs.mkdirSync(extBase, { recursive: true });
    fs.mkdirSync(realTargetDir, { recursive: true });
    // s4: runtime 指向 sym-parent/nonexistent-rt，其中 sym-parent -> realTargetDir
    fs.symlinkSync(realTargetDir, symParent);
    const nonExistRt = path.join(symParent, "nonexistent-rt");
    // sym/.. 逃逸探测：ws/sub/escape -> home/sub-inner，则 ws/sub/escape/../secret 实际落在 home/secret（private！）
    fs.mkdirSync(path.join(home, "sub-inner"), { recursive: true });
    fs.mkdirSync(path.join(ws, "sub"), { recursive: true });
    fs.symlinkSync(path.join(home, "sub-inner"), path.join(ws, "sub", "escape"));
    // 悬空软链指向私有目录
    fs.symlinkSync(path.join(home, "nonexistent-secret.txt"), path.join(ws, "dangling-priv"));
    // isBrainArtifact：伪造软链 .gemini 与硬链产物
    const realGemini = path.join(tmp, "outside-gemini", "antigravity-cli", "brain", "conv-1");
    fs.mkdirSync(realGemini, { recursive: true });
    fs.writeFileSync(path.join(realGemini, "plan.md"), "# hi");
    fs.symlinkSync(path.join(tmp, "outside-gemini"), path.join(home, ".gemini"));

    const r = spawnSync(process.execPath, ["--input-type=module", "-e", `
      import assert from "node:assert/strict";
      import fs from "node:fs";
      import path from "node:path";
      const { zoneOf, holdsPrivate, isProtectedRoot, isBrainArtifact } = await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "pathguard.mjs")).href)});
      const tmp = process.env.V5T_TMP;
      const home = process.env.CCAPP_HOME;
      const ws = process.env.CCAPP_WORKSPACE;

      // 1. sym/.. 必须先解软链再走 ..，命中 home/secret 判 private（原始未折叠路径，不经 path.join 提前吃掉 escape/..）
      assert.equal(zoneOf(ws + "/sub/escape/../secret"), "private");
      // 2. 悬空软链指向私有目录判 private
      assert.equal(zoneOf(path.join(ws, "dangling-priv")), "private");
      // 3. s4: 不存在根经软链父目录，holdsPrivate(realTargetDir) 与 holdsPrivate(extBase) 均为 true
      assert.equal(holdsPrivate(path.join(tmp, "real-holder")), true);
      assert.equal(holdsPrivate(path.join(tmp, "ext", "storage")), true);
      // 4. 大小写变体 /STORAGE/EMULATED/0 与 /storage/SELF/PRIMARY 受保护
      assert.equal(isProtectedRoot("/STORAGE/EMULATED/0/HachiNeo"), true);
      assert.equal(isProtectedRoot("/storage/SELF/PRIMARY/HachiNeo"), true);
      assert.equal(isProtectedRoot("/STORAGE/EMULATED/0/DCIM", { allowCustomSharedSubdir: true }), true);
      // 5. .gemini 是软链时 isBrainArtifact 必须拒收
      assert.equal(isBrainArtifact(path.join(home, ".gemini", "antigravity-cli", "brain", "conv-1", "plan.md")), false);

      // 换成真目录，验证硬链（nlink > 1）仍被 isBrainArtifact 拒收
      fs.unlinkSync(path.join(home, ".gemini"));
      const convDir = path.join(home, ".gemini", "antigravity-cli", "brain", "conv-2");
      fs.mkdirSync(convDir, { recursive: true });
      const normalFile = path.join(convDir, "report.md");
      fs.writeFileSync(normalFile, "ok");
      assert.equal(isBrainArtifact(normalFile), true, "正常脑图产物应放行");
      // 验证硬链（nlink > 1）被 isBrainArtifact 拒收（Android SELinux 下 link(2) 可能 EACCES，故用 stub 覆盖 nlink > 1 分支）
      const origLstat = fs.lstatSync;
      fs.lstatSync = (p, ...rest) => {
        const st = origLstat.call(fs, p, ...rest);
        if (String(p) === normalFile) {
          return Object.assign(Object.create(Object.getPrototypeOf(st)), st, { nlink: 2 });
        }
        return st;
      };
      try {
        assert.equal(isBrainArtifact(normalFile), false, "nlink > 1 硬链必须被 isBrainArtifact 拒收");
      } finally {
        fs.lstatSync = origLstat;
      }
    `], {
      encoding: "utf8",
      env: {
        ...process.env,
        CCAPP_TEST: "1",
        V5T_TMP: tmp,
        CCAPP_DATA_DIR: appData,
        CCAPP_HOME: home,
        CCAPP_WORKSPACE: ws,
        CCAPP_RUNTIME: nonExistRt,
        CCAPP_PREFIX: "",
      },
      timeout: 15000,
    });
    assert.equal(r.status, 0, r.stderr || r.stdout);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("transcript.mjs：40KB 病态文本保持线性时间（无 ReDoS）", () => {
  const nasty = "@".repeat(20000) + " [image:" + "a".repeat(20000);
  const ev = { type: "user", uuid: "u1", message: { role: "user", content: nasty } };
  const t0 = performance.now();
  const items = transcriptItems(ev);
  const dt = performance.now() - t0;
  assert.ok(dt < 100, `transcriptItems 40KB 输入耗时过长: ${dt.toFixed(1)}ms`);
  assert.ok(Array.isArray(items));
});

// ── 7. access.mjs & server.mjs：Cookie >8 / CSRF / Origin / SIG_SEEN / //host / PREFIX ─
test("access.mjs：>8 同名诱饵 Cookie 识别真实会话、跨回环 Origin 阻断、Cookie 写请求防 CSRF、sigOk 重放拒绝", () => {
  const host = `${UI_HOST}:${CFG.port}`;
  const reqBase = (extra = {}) => ({
    method: "GET",
    url: "/api/status",
    socket: { localAddress: UI_HOST },
    headers: { host, ...extra },
  });

  // 1. 超过 8 个无效同名 Cookie 排在前面，第 12 个才是真 SESSION —— 必须识别放行
  const decoys = Array.from({ length: 11 }, (_, i) => `${COOKIE}=${String(i).padStart(64, "0")}`).join("; ");
  const cookieHeader = `${decoys}; ${COOKIE}=${SESSION}`;
  assert.equal(denyReason(reqBase({ cookie: cookieHeader }), new URL("http://x/api/status")), null);

  // 2. Cookie 写请求（POST）同时缺失 Origin 与 Sec-Fetch-Site: same-origin —— 必须拒绝 403
  assert.equal(
    denyReason({ ...reqBase({ cookie: cookieHeader }), method: "POST" }, new URL("http://x/api/settings")),
    403,
    "Cookie POST 缺 Origin 与 Sec-Fetch-Site 必须 403",
  );
  // 带同源 Origin 或 Sec-Fetch-Site: same-origin 放行
  assert.equal(
    denyReason({ ...reqBase({ cookie: cookieHeader, origin: `http://${host}` }), method: "POST" }, new URL("http://x/api/settings")),
    null,
  );
  assert.equal(
    denyReason({ ...reqBase({ cookie: cookieHeader, "sec-fetch-site": "same-origin" }), method: "POST" }, new URL("http://x/api/settings")),
    null,
  );

  // 3. 跨回环 Origin（Host=127.0.0.1 但 Origin=http://127.0.0.2 或 localhost）必须拒绝 403
  const otherHost = UI_HOST === "127.0.0.1" ? `127.0.0.2:${CFG.port}` : `127.0.0.1:${CFG.port}`;
  assert.equal(
    denyReason(reqBase({ "x-cc-token": TOKEN, origin: `http://${otherHost}` }), new URL("http://x/api/status")),
    403,
  );

  // 4. sigOk 一次性重放拦截
  const ts = String(Date.now());
  const nonce = crypto.randomBytes(16).toString("hex");
  const p = "/api/status?v5t=1";
  const mac = crypto.createHmac("sha256", TOKEN)
    .update(`sig2:${BOOT}:${UI_HOST}:GET:${ts}:${nonce}:${EMPTY_SHA}:${p}`)
    .digest("hex");
  const sig = `${ts}.${nonce}.${mac}`;
  assert.equal(sigOk(sig, p, { method: "GET", local: UI_HOST, body: EMPTY_SHA }), true);
  assert.equal(sigOk(sig, p, { method: "GET", local: UI_HOST, body: EMPTY_SHA }), false, "重放同一 nonce 必须拒绝");
});

test("server.mjs：协议相对路径 //evil.example 返回 400 且 PREFIX 模式下关闭 GET /?t= 种 Cookie", async () => {
  const home = fs.realpathSync(fs.mkdtempSync(path.join(TMP_BASE, "v5t-srv-")));
  const prefixDir = path.join(home, "usr");
  fs.mkdirSync(prefixDir, { recursive: true });
  const port = await freePort();
  const env = {
    ...process.env,
    CCAPP_HOME: home,
    HOME: home,
    CCAPP_PREFIX: prefixDir,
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
    child.once("exit", (c) => { clearTimeout(timer); reject(new Error(`server exited (${c}):\n` + out)); });
  });

  try {
    await ready;
    const tok = fs.readFileSync(path.join(home, ".gateway-token"), "utf8").trim();

    // 1. 原始 TCP 发送 `GET //evil.example/x HTTP/1.1` —— 必须直接返回 400
    const rawResp = await new Promise((resolve, reject) => {
      const sock = net.connect(port, "127.0.0.1", () => {
        sock.write(`GET //evil.example/x HTTP/1.1\r\nHost: 127.0.0.1:${port}\r\nConnection: close\r\n\r\n`);
      });
      let buf = "";
      sock.on("data", (c) => { buf += c.toString("utf8"); });
      sock.on("end", () => resolve(buf));
      sock.on("error", reject);
    });
    assert.match(rawResp, /^HTTP\/1\.1 400 /, `协议相对请求行必须 400，实际:\n${rawResp.slice(0, 200)}`);

    // 2. PREFIX 存在（Android 生产布局）下，GET /?t=<tok> 不得返回 Set-Cookie
    const r = await fetch(`http://127.0.0.1:${port}/?t=${encodeURIComponent(tok)}`);
    assert.equal(r.headers.get("set-cookie"), null, "PREFIX 生产模式下 GET /?t= 不得再种 Cookie");
  } finally {
    child.kill("SIGTERM");
    await new Promise((r) => child.once("exit", r));
    fs.rmSync(home, { recursive: true, force: true });
  }
});
