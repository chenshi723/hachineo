// 实战手册 Meta-Rule D 行为级回归测试：覆盖 Wave 1 减法重构与四路红队审计发现的核心边界与修复点。
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import http from "node:http";
import crypto from "node:crypto";
import { spawnSync } from "node:child_process";
import { test } from "node:test";
import assert from "node:assert/strict";
import { fileURLToPath } from "node:url";

const TESTS_DIR = path.dirname(fileURLToPath(import.meta.url));
const GW = path.join(TESTS_DIR, "..", "gw");
const ROOT = path.join(TESTS_DIR, "..", "..");

function makeSubEnv(home, extra = {}) {
  const clean = Object.fromEntries(Object.entries(process.env).filter(([k]) => !/^(CCAPP_|CLAUDE_CODE_|ANTHROPIC_)/.test(k)));
  return {
    ...clean,
    HOME: home,
    CCAPP_HOME: home,
    CCAPP_WORKSPACE: path.join(home, "ws"),
    CCAPP_PREFIX: "",
    CCAPP_TEST: "1",
    ...extra,
  };
}

function runSub(home, code, extraEnv = {}) {
  const r = spawnSync(process.execPath, ["--input-type=module", "-e", code], {
    env: makeSubEnv(home, extraEnv),
    encoding: "utf8",
    timeout: 30000,
  });
  return { rc: r.status, out: (r.stdout || "").trim(), err: r.stderr || "" };
}

test("平滑升级：任意旧自定义厂商 ID + 跟随项目/定时任务/无厂商旧会话全部迁净并保留 effort，错拼 ID 仍 409", () => {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "w1-mig-"));
  try {
    fs.mkdirSync(path.join(home, "ws"), { recursive: true });
    fs.writeFileSync(path.join(home, "ccapp-providers.json"), JSON.stringify({
      active: "my-custom-proxy",
      providers: {
        "my-custom-proxy": { baseUrl: "https://old-proxy.invalid/v1", apiKey: "sk-old" },
        antigravity: { apiKey: "sk-stray-on-login" },
      },
    }));
    fs.writeFileSync(path.join(home, "ccapp-settings.json"), JSON.stringify({
      provider: null, model: "legacy-old-model", workIsland: true, outputStyle: "concise", localMode: true,
    }));
    fs.writeFileSync(path.join(home, "ccapp-projects.json"), JSON.stringify([
      { id: "p-follow", name: "跟随项目", path: path.join(home, "ws"), provider: "", model: "claude-3-7-sonnet", effort: "", perm: "", created: 1 },
      { id: "p-custom", name: "自定义项目", path: path.join(home, "ws"), provider: "my-custom-proxy", model: "deepseek-chat", effort: "", perm: "", created: 2 },
    ]));
    fs.writeFileSync(path.join(home, "ccapp-sched.json"), JSON.stringify({
      tasks: [
        { id: "t-follow", name: "跟随任务", on: false, provider: "", model: "deepseek-chat", effort: "" },
        { id: "t-custom", name: "自定义任务", on: false, provider: "my-custom-proxy", model: "old-m", effort: "" },
      ],
    }));
    const sid = crypto.randomUUID();
    fs.writeFileSync(path.join(home, "ccapp-session-models.json"), JSON.stringify({
      [sid]: { model: "gpt-4o", effort: "high", provider: null, at: Date.now() },
    }));

    const r = runSub(home, `
      const P = await import(${JSON.stringify(path.join(GW, "providers.mjs"))});
      const S = await import(${JSON.stringify(path.join(GW, "settings-store.mjs"))});
      const PJ = await import(${JSON.stringify(path.join(GW, "projects.mjs"))});
      (await import(${JSON.stringify(path.join(GW, "engine-agy-adapter.mjs"))})).bindAgyEnginePorts();
      const SC = await import(${JSON.stringify(path.join(GW, "sched.mjs"))});
      const SM = await import(${JSON.stringify(path.join(GW, "sessmodel.mjs"))});
      const RUN = await import(${JSON.stringify(path.join(GW, "run.mjs"))});
      const CAPS = await import(${JSON.stringify(path.join(GW, "caps.mjs"))});
      (await import(${JSON.stringify(path.join(GW, "engine-agy-adapter.mjs"))})).bindAgyEnginePorts();
      const http = (await import("node:http")).default;
      const { NEXT } = await import(${JSON.stringify(path.join(GW, "http.mjs"))});

      const pf = PJ.projectDefaults(PJ.projectById("p-follow"));
      const pc = PJ.projectDefaults(PJ.projectById("p-custom"));
      SC.migrateHiddenTaskPins();
      const tf = SC._schedForTest.DB.tasks.find((x) => x.id === "t-follow");
      const tc = SC._schedForTest.DB.tasks.find((x) => x.id === "t-custom");
      const eff = SM.effectiveModel(${JSON.stringify(sid)});
      const lostCustom = RUN.lostProvider({ sessionId: ${JSON.stringify(sid)} }, ${JSON.stringify(sid)}, { provider: "my-custom-proxy" });
      const lostTypo = RUN.lostProvider({}, null, { provider: "zz-never-configured" });
      const brief = P.providerBrief().find((x) => x.id === "antigravity");

      let statusBody = null;
      const srv = http.createServer(async (req, res) => {
        const u = new URL(req.url, "http://x");
        if ((await CAPS.routeCaps(req, res, u, u.pathname)) !== NEXT) return;
        res.writeHead(404).end();
      });
      await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
      statusBody = await (await fetch("http://127.0.0.1:" + srv.address().port + "/api/status")).json();
      srv.close();

      await new Promise((r) => setImmediate(r));
      console.log(JSON.stringify({
        active: P.PROVIDER.id,
        migratedFrom: P.PROVIDER_MIGRATED_FROM,
        hasWorkIsland: "workIsland" in S.SETTINGS,
        hasOutputStyle: "outputStyle" in S.SETTINGS,
        hasLocalMode: "localMode" in S.SETTINGS,
        pf, pc, tf, tc, eff, lostCustom, lostTypo,
        briefKeyMode: brief.keyMode,
        statusKeyMode: statusBody.keyMode,
      }));
    `);
    assert.equal(r.rc, 0, r.err);
    const out = JSON.parse(r.out.split("\n").pop());
    assert.equal(out.active, "antigravity");
    assert.equal(out.migratedFrom, "my-custom-proxy");
    assert.equal(out.hasWorkIsland, false);
    assert.equal(out.hasOutputStyle, false);
    assert.equal(out.hasLocalMode, false);
    assert.equal(out.pf.model, undefined, "跟随项目在全局迁移后应清空旧模型名");
    assert.equal(out.pc.provider, "antigravity");
    assert.equal(out.pc.model, undefined);
    assert.equal(out.tf.model, "", "跟随定时任务应清空旧模型名");
    assert.equal(out.tc.provider, "antigravity");
    assert.equal(out.eff.model, "", "无厂商旧会话应清空旧模型名");
    assert.equal(out.eff.effort, "high", "原有 effort 应保留");
    assert.equal(out.lostCustom, "", "历史上配置过 my-custom-proxy 的条目平滑迁移，不得 409");
    assert.match(out.lostTypo, /zz-never-configured/, "从未配置过的拼写错误仍须拦截");
    assert.equal(out.briefKeyMode, "login", "login 厂商有杂 key 时 keyMode 仍应为 login");
    assert.equal(out.statusKeyMode, "login", "/api/status keyMode 仍应为 login");
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
});

test("已下线功能接口返回 404 且 /goal 不被本地斜杠命令拦截", () => {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "w1-404-"));
  try {
    fs.mkdirSync(path.join(home, "ws"), { recursive: true });
    const r = runSub(home, `
      const http = (await import("node:http")).default;
      const { NEXT } = await import(${JSON.stringify(path.join(GW, "http.mjs"))});
      const { routeSettings } = await import(${JSON.stringify(path.join(GW, "settings.mjs"))});
      const { routeProviders } = await import(${JSON.stringify(path.join(GW, "providers.mjs"))});
      const { routeComponents } = await import(${JSON.stringify(path.join(GW, "components.mjs"))});
      const { LOCAL_CMD_RE } = await import(${JSON.stringify(path.join(GW, "modelcmd.mjs"))});
      const { routeQueue } = await import(${JSON.stringify(path.join(GW, "queue.mjs"))});
      (await import(${JSON.stringify(path.join(GW, "engine-agy-adapter.mjs"))})).bindAgyEnginePorts();
      const srv = http.createServer(async (req, res) => {
        const u = new URL(req.url, "http://x");
        for (const fn of [routeSettings, routeProviders, routeComponents, routeQueue]) {
          if ((await fn(req, res, u, u.pathname)) !== NEXT) return;
        }
        res.writeHead(404).end();
      });
      await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
      const base = "http://127.0.0.1:" + srv.address().port;
      const statuses = {};
      for (const p of ["/api/work-island", "/api/bridge-config", "/api/bridge-models", "/api/goal"]) {
        statuses[p] = (await fetch(base + p)).status;
      }
      srv.close();
      console.log(JSON.stringify({ statuses, goalMatch: LOCAL_CMD_RE.test("/goal list") }));
    `);
    assert.equal(r.rc, 0, r.err);
    const out = JSON.parse(r.out.split("\n").pop());
    for (const [p, st] of Object.entries(out.statuses)) assert.equal(st, 404, `${p} 应返回 404`);
    assert.equal(out.goalMatch, false, "/goal 不得再被 LOCAL_CMD_RE 拦截");
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
});

test("tasksCheck & tasksOf：路径遍历防护、deleted/坏 JSON 过滤、变更去重与消失推送 null", () => {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "w1-tasks-"));
  try {
    fs.mkdirSync(path.join(home, "ws"), { recursive: true });
    const r = runSub(home, `
      const fs = (await import("node:fs")).default;
      const path = (await import("node:path")).default;
      const { onPublish } = await import(${JSON.stringify(path.join(GW, "bus.mjs"))});
      const { tasksOf, tasksCheck } = await import(${JSON.stringify(path.join(GW, "tasks.mjs"))});
      const evs = [];
      onPublish((e) => { if (e.type === "tasks") evs.push(e); });
      assert.equal(tasksOf(".."), null);
      assert.equal(tasksOf("../x"), null);
      const sid = "sess-task-1";
      const tdir = path.join(${JSON.stringify(home)}, ".claude/tasks", sid);
      fs.mkdirSync(tdir, { recursive: true });
      fs.writeFileSync(path.join(tdir, "1.json"), JSON.stringify({ id: "1", subject: "kept", status: "in_progress" }));
      fs.writeFileSync(path.join(tdir, "2.json"), JSON.stringify({ id: "2", subject: "gone", status: "deleted" }));
      fs.writeFileSync(path.join(tdir, "3.json"), "{broken json");
      tasksCheck(sid);
      tasksCheck(sid); // 未变化不得重复推送
      fs.rmSync(tdir, { recursive: true, force: true });
      tasksCheck(sid); // 消失应推送 null
      console.log(JSON.stringify(evs));
    `);
    assert.equal(r.rc, 0, r.err);
    const evs = JSON.parse(r.out.split("\n").pop());
    assert.equal(evs.length, 2, "去重后应推送初始一次 + 清空一次");
    assert.equal(evs[0].tasks.length, 1);
    assert.equal(evs[0].tasks[0].subject, "kept");
    assert.equal(evs[1].tasks, null);
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
});

test("sched PATCH 支持部分 freq 更新，合并无效范围回 400（不抛 500）", () => {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "w1-sched-"));
  try {
    fs.mkdirSync(path.join(home, "ws"), { recursive: true });
    fs.writeFileSync(path.join(home, "ccapp-sched.json"), JSON.stringify({
      tasks: [
        { id: "c1", name: "c1", prompt: "go", on: false, freq: { kind: "cron", cron: "30 8 * * 1-5" }, session: "new", perm: "ro" },
        { id: "e1", name: "e1", prompt: "go", on: false, freq: { kind: "every", from: "08:00", to: "18:00", hours: 2 }, session: "new", perm: "ro" },
      ],
    }));
    const r = runSub(home, `
      const http = (await import("node:http")).default;
      const { NEXT } = await import(${JSON.stringify(path.join(GW, "http.mjs"))});
      const { routeSched } = await import(${JSON.stringify(path.join(GW, "sched.mjs"))});
      (await import(${JSON.stringify(path.join(GW, "engine-agy-adapter.mjs"))})).bindAgyEnginePorts();
      const srv = http.createServer(async (req, res) => {
        const u = new URL(req.url, "http://x");
        if ((await routeSched(req, res, u, u.pathname)) !== NEXT) return;
        res.writeHead(404).end();
      });
      await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
      const base = "http://127.0.0.1:" + srv.address().port;
      const rCron = await fetch(base + "/api/sched/c1", { method: "PATCH", body: JSON.stringify({ freq: { kind: "cron" }, name: "c1b" }) });
      const rEvery = await fetch(base + "/api/sched/e1", { method: "PATCH", body: JSON.stringify({ freq: { kind: "every", from: "20:00" } }) });
      srv.close();
      console.log(JSON.stringify({ sCron: rCron.status, bCron: await rCron.json(), sEvery: rEvery.status }));
    `);
    assert.equal(r.rc, 0, r.err);
    const out = JSON.parse(r.out.split("\n").pop());
    assert.equal(out.sCron, 200);
    assert.equal(out.bCron.task.freq.cron, "30 8 * * 1-5");
    assert.equal(out.sEvery, 400, "合并后时段非法应返回 400 而非未捕获 500");
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
});

test("settings & projects 写盘失败时回滚内存与下游状态", () => {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "w1-atom-"));
  try {
    fs.mkdirSync(path.join(home, "ws/p1"), { recursive: true });
    fs.writeFileSync(path.join(home, "ccapp-settings.json"), JSON.stringify({ effort: "high", model: "gemini-4-neon" }));
    fs.writeFileSync(path.join(home, "ccapp-projects.json"), JSON.stringify([
      { id: "p1", name: "orig-name", path: path.join(home, "ws/p1"), provider: "", model: "", effort: "", perm: "", created: 1 },
    ]));
    const r = runSub(home, `
      const fs = (await import("node:fs")).default;
      const http = (await import("node:http")).default;
      const { NEXT } = await import(${JSON.stringify(path.join(GW, "http.mjs"))});
      const S = await import(${JSON.stringify(path.join(GW, "settings.mjs"))});
      const PJ = await import(${JSON.stringify(path.join(GW, "projects.mjs"))});
      (await import(${JSON.stringify(path.join(GW, "engine-agy-adapter.mjs"))})).bindAgyEnginePorts();
      const origRename = fs.renameSync;
      fs.renameSync = (a, b) => {
        if (String(b).endsWith("ccapp-settings.json") || String(b).endsWith("ccapp-projects.json")) throw Object.assign(new Error("EIO"), { code: "EIO" });
        return origRename.call(fs, a, b);
      };
      const srv = http.createServer(async (req, res) => {
        const u = new URL(req.url, "http://x");
        for (const fn of [S.routeSettings, PJ.routeProjects]) if ((await fn(req, res, u, u.pathname)) !== NEXT) return;
        res.writeHead(404).end();
      });
      await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
      const base = "http://127.0.0.1:" + srv.address().port;
      const rs = await fetch(base + "/api/settings", { method: "POST", body: JSON.stringify({ effort: "low", provider: "gemini-key" }) });
      const rp = await fetch(base + "/api/projects/p1", { method: "PATCH", body: JSON.stringify({ name: "dirty-name" }) });
      srv.close();
      console.log(JSON.stringify({
        sStatus: rs.status, effortAfter: S.SETTINGS.effort, modelAfter: S.SETTINGS.model,
        pStatus: rp.status, projNameAfter: PJ.projectById("p1").name,
      }));
    `);
    assert.equal(r.rc, 0, r.err);
    const out = JSON.parse(r.out.split("\n").pop());
    assert.equal(out.sStatus, 500);
    assert.equal(out.effortAfter, "high", "settings 写盘失败必须回滚内存 effort");
    assert.equal(out.modelAfter, "gemini-4-neon", "settings 写盘失败切换 provider 时不得清空 model");
    assert.equal(out.pStatus, 500);
    assert.equal(out.projNameAfter, "orig-name", "project PATCH 写盘失败必须回滚 name");
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
});

test("userconf：回合进行中并发 ucAppWrote 认下技能写入后，ucAfterRun 不得产生误报", () => {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "w1-ucsnap-"));
  try {
    fs.mkdirSync(path.join(home, "ws"), { recursive: true });
    const r = runSub(home, `
      const fs = (await import("node:fs")).default;
      const path = (await import("node:path")).default;
      const UC = await import(${JSON.stringify(path.join(GW, "userconf.mjs"))});
      const run = { id: "r-snap-1", sessionId: "s-snap-1" };
      assert.deepEqual(UC.ucBeforeRun(run), []);
      const b = UC.ucAppBegin();
      const sdir = path.join(${JSON.stringify(home)}, ".claude/skills/comp-x");
      fs.mkdirSync(sdir, { recursive: true });
      fs.writeFileSync(path.join(sdir, "SKILL.md"), "# skill");
      UC.ucAppWrote([".claude/skills/comp-x"], b);
      UC.ucAfterRun(run);
      const nextRun = { id: "r-snap-2", sessionId: "s-snap-1" };
      console.log(JSON.stringify({ nextDrift: UC.ucBeforeRun(nextRun), pending: UC.ucPending() }));
    `);
    assert.equal(r.rc, 0, r.err);
    const out = JSON.parse(r.out.split("\n").pop());
    assert.deepEqual(out.nextDrift, []);
    assert.equal(out.pending, null);
    assert.doesNotMatch(r.out, /这一轮运行期间有改动/, "已通过 ucAppWrote 认下的改动不得触发误报");
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
});

test("acp & components & bigfile：coldInit 锁内先查 aborted 不调用 syncSettings、跨工具包清理 openai-bridge、bigfile 拒绝跟随软链、testProvider 多语 401/403/200", async () => {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "w1-compacp-"));
  const pre = path.join(home, "prefix");
  const victim = path.join(home, "victim.txt");
  const sealVictim = path.join(home, "seal-victim.txt");
  try {
    fs.mkdirSync(path.join(home, "ws"), { recursive: true });
    fs.mkdirSync(path.join(home, "components"), { recursive: true });
    fs.mkdirSync(path.join(home, ".claude/skills/bridge-skill"), { recursive: true });
    fs.mkdirSync(path.join(home, ".local/share"), { recursive: true });
    fs.mkdirSync(path.join(pre, "lib/openai-bridge"), { recursive: true });
    fs.writeFileSync(path.join(pre, ".devkit-ok"), JSON.stringify({ sha256: "new-devkit-sha" }));
    fs.writeFileSync(path.join(pre, "lib/openai-bridge/c.js"), "old");
    fs.writeFileSync(path.join(home, ".claude/skills/bridge-skill/SKILL.md"), "# old");
    // Stage 4.2 P0-5 归属证明：仅携带组件归属标记的技能允许随下线组件清理，无归属标记的用户同名目录保持不动
    fs.writeFileSync(path.join(home, ".claude/skills/bridge-skill/.cccodroid-component"), "openai-bridge\n");
    fs.writeFileSync(victim, "keep-victim");
    fs.writeFileSync(sealVictim, "untouched");
    fs.symlinkSync(victim, path.join(home, ".local/share/ccr-bridge-kit"));
    fs.symlinkSync(sealVictim, path.join(home, "symlink-dst.txt"));
    fs.writeFileSync(path.join(home, "components/openai-bridge.json"), JSON.stringify({
      id: "openai-bridge", state: "ok", base: "old-devkit-sha", files: ["lib/openai-bridge/c.js"], shared: [], skill: "bridge-skill",
    }));

    const r = runSub(home, `
      const fs = (await import("node:fs")).default;
      const path = (await import("node:path")).default;
      const http = (await import("node:http")).default;
      const { NEXT } = await import(${JSON.stringify(path.join(GW, "http.mjs"))});
      const C = await import(${JSON.stringify(path.join(GW, "components.mjs"))});
      await C.compRecover();
      const { withAgySettingsLock, runAcpTurn } = await import(${JSON.stringify(path.join(GW, "acp.mjs"))});
      const { lineWriter } = await import(${JSON.stringify(path.join(GW, "bigfile.mjs"))});
      const { routeProviders, upsertProvider } = await import(${JSON.stringify(path.join(GW, "providers.mjs"))});
      (await import(${JSON.stringify(path.join(GW, "engine-agy-adapter.mjs"))})).bindAgyEnginePorts();

      let syncCalled = false;
      let releaseLock;
      const blocker = new Promise((res) => { releaseLock = res; });
      const lockHolder = withAgySettingsLock(() => blocker);
      const fakeRun = { aborted: false, ended: false };
      const abortedTurn = runAcpTurn({
        bin: "/nonexistent-bin",
        args: ["acp"],
        cwd: ${JSON.stringify(path.join(home, "ws"))},
        env: process.env,
        prompt: "hi",
        run: fakeRun,
        syncSettings: () => { syncCalled = true; },
        emit: () => {},
      });
      await new Promise((r) => setTimeout(r, 20));
      fakeRun.aborted = true;
      releaseLock();
      await lockHolder;
      const turnRes = await abortedTurn;

      let symlinkBlocked = false;
      try { lineWriter(${JSON.stringify(path.join(home, "symlink-dst.txt"))}); }
      catch (e) { symlinkBlocked = e.code === "ELOOP" || e.code === "EEXIST"; }

      let apiStatus = 401;
      const apiSrv = http.createServer((req, res) => {
        req.resume();
        res.writeHead(apiStatus, { "content-type": "application/json" });
        res.end(JSON.stringify(apiStatus === 200 ? { models: [{ name: "models/g1" }] } : { error: { message: "nope" } }));
      });
      await new Promise((ok) => apiSrv.listen(0, "127.0.0.1", ok));
      const base = "http://127.0.0.1:" + apiSrv.address().port;
      upsertProvider("gemini-custom", { baseUrl: base, defaultModel: "g1", apiKey: "AIzaFakeTestKey" });
      const provSrv = http.createServer(async (req, res) => {
        const u = new URL(req.url, "http://x");
        if ((await routeProviders(req, res, u, u.pathname)) !== NEXT) return;
        res.writeHead(404).end();
      });
      await new Promise((ok) => provSrv.listen(0, "127.0.0.1", ok));
      const pUrl = "http://127.0.0.1:" + provSrv.address().port + "/api/providers/test";
      const en401 = await (await fetch(pUrl, { method: "POST", headers: { "x-cc-lang": "en" }, body: JSON.stringify({ id: "gemini-custom" }) })).json();
      apiStatus = 403;
      const en403 = await (await fetch(pUrl, { method: "POST", headers: { "x-cc-lang": "en" }, body: JSON.stringify({ id: "gemini-custom" }) })).json();
      apiStatus = 200;
      const en200 = await (await fetch(pUrl, { method: "POST", headers: { "x-cc-lang": "en" }, body: JSON.stringify({ id: "gemini-custom" }) })).json();
      provSrv.close();
      apiSrv.close();

      console.log(JSON.stringify({
        syncCalled,
        turnAborted: !turnRes.ok && /aborted/i.test(String(turnRes.error || "")),
        symlinkBlocked,
        sealVictim: fs.readFileSync(${JSON.stringify(sealVictim)}, "utf8"),
        en401: en401.message,
        en403: en403.message,
        en200: en200.message,
        skillExists: fs.existsSync(${JSON.stringify(path.join(home, ".claude/skills/bridge-skill"))}),
        kitExists: (() => { try { fs.lstatSync(${JSON.stringify(path.join(home, ".local/share/ccr-bridge-kit"))}); return true; } catch { return false; } })(),
        victimContent: fs.readFileSync(${JSON.stringify(victim)}, "utf8"),
      }));
    `, { CCAPP_PREFIX: pre });
    assert.equal(r.rc, 0, r.err);
    const out = JSON.parse(r.out.split("\n").pop());
    assert.equal(out.syncCalled, false, "排队中被中止的冷启动不得调用 syncSettings 污染 settings.json");
    assert.equal(out.turnAborted, true, "应在 spawn 前快速中止");
    assert.equal(out.symlinkBlocked, true, "lineWriter 必须 O_NOFOLLOW 拒绝跟随软链");
    assert.equal(out.sealVictim, "untouched");
    assert.match(out.en401, /Invalid key/i, "401 测试文案应经 i18n 翻译");
    assert.match(out.en403, /403.*region/i, "403 测试文案应经 i18n 翻译");
    assert.match(out.en200, /Key works/i, "200 模型清单测试文案应经 i18n 翻译");
    assert.equal(out.skillExists, false, "跨工具包升级时 legacy bridge skill 也应清理");
    assert.equal(out.kitExists, false, "ccr-bridge-kit 软链本身应清理");
    assert.equal(out.victimContent, "keep-victim", "不得跟随 ccr-bridge-kit 软链删除目标文件");
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
});
