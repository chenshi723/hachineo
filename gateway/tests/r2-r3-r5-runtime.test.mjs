import "../gw/config.mjs";
import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const GW = path.join(path.dirname(fileURLToPath(import.meta.url)), "..", "gw");
const ROOT = fs.mkdtempSync(path.join(process.env.CCAPP_WORKSPACE, "r2-r3-r5-"));
let seq = 0;

function runScenario(setupFn, code) {
  const home = path.join(ROOT, "h" + ++seq);
  const ws = path.join(home, "ws");
  const binDir = path.join(home, "bin");
  fs.mkdirSync(home, { recursive: true });
  fs.mkdirSync(ws, { recursive: true });
  fs.mkdirSync(binDir, { recursive: true });
  setupFn?.({ home, ws, binDir });
  const src = `
    const fs = (await import("node:fs")).default;
    const path = (await import("node:path")).default;
    const crypto = (await import("node:crypto")).default;
    const { Readable } = await import("node:stream");
    const { CFG, PATHS } = await import(${JSON.stringify(path.join(GW, "config.mjs"))});
    const P = await import(${JSON.stringify(path.join(GW, "providers.mjs"))});
    const U = await import(${JSON.stringify(path.join(GW, "usage.mjs"))});
    const A = await import(${JSON.stringify(path.join(GW, "agy-usage.mjs"))});
    const { RUNS } = await import(${JSON.stringify(path.join(GW, "runs.mjs"))});
    const { SETTINGS } = await import(${JSON.stringify(path.join(GW, "settings-store.mjs"))});
    const { ACP_POOL, closeAllAcpClients } = await import(${JSON.stringify(path.join(GW, "acp-pool.mjs"))});
    const { startRun } = await import(${JSON.stringify(path.join(GW, "run.mjs"))});
    const { runAcpTurn, mergePromptUsage } = await import(${JSON.stringify(path.join(GW, "acp.mjs"))});
    const { parkAcpEntryInPool } = await import(${JSON.stringify(path.join(GW, "acp-idle.mjs"))});
    const { discoverSubagentBindings } = await import(${JSON.stringify(path.join(GW, "acp-subagents.mjs"))});
    const { ask: autotitleAsk, _runForTest: autotitleRun } = await import(${JSON.stringify(path.join(GW, "autotitle.mjs"))});
    const L = await import(${JSON.stringify(path.join(GW, "login.mjs"))});
    const { onPublish } = await import(${JSON.stringify(path.join(GW, "bus.mjs"))});
    const { forceEnd, abortRun } = await import(${JSON.stringify(path.join(GW, "queue.mjs"))});
    const { trustProject, projectRisks } = await import(${JSON.stringify(path.join(GW, "projtrust.mjs"))});
    const { ucPending, ucKeep } = await import(${JSON.stringify(path.join(GW, "userconf.mjs"))});
    (await import(${JSON.stringify(path.join(GW, "engine-agy-adapter.mjs"))})).bindAgyEnginePorts();
    const { writeAgySeal } = (() => {
      return {
        writeAgySeal: (binPath) => {
          const verDir = path.join(CFG.home, ".local", "share", "hachineo", "agy", "1.5.13");
          fs.mkdirSync(verDir, { recursive: true });
          const target = path.join(verDir, "agy");
          fs.copyFileSync(binPath, target);
          fs.chmodSync(target, 0o755);
          const hash = crypto.createHash("sha256").update(fs.readFileSync(target)).digest("hex");
          fs.writeFileSync(path.join(verDir, "manifest.json"), JSON.stringify({ version: "1.5.13", sha256: hash }));
          const cur = path.join(CFG.home, ".local", "share", "hachineo", "agy", "current");
          try { fs.unlinkSync(cur); } catch {}
          fs.symlinkSync("1.5.13", cur);
          PATHS.agy = target;
          return target;
        },
      };
    })();
    const readJson = (f) => JSON.parse(fs.readFileSync(path.join(CFG.home, f), "utf8"));
    const writeBrain = (convId, lines) => {
      const dir = path.join(CFG.home, ".gemini", "antigravity-cli", "brain", convId, ".system_generated", "logs");
      fs.mkdirSync(dir, { recursive: true });
      const fp = path.join(dir, "transcript.jsonl");
      fs.writeFileSync(fp, lines.map((l) => (typeof l === "string" ? l : JSON.stringify(l))).join("\\n") + "\\n");
      return fp;
    };
    const keepUc = () => {
      const ucp = ucPending(null);
      if (ucp && ucp.rels?.length) ucKeep(ucp.rels, ucp.ticket);
      const pr = projectRisks(CFG.workspace);
      if (pr) trustProject(CFG.workspace, pr.fp);
    };
    keepUc();
    try {
      ${code}
    } finally {
      closeAllAcpClients();
    }
    process.exit(0);
  `;
  const r = spawnSync(process.execPath, ["--input-type=module", "-e", src], {
    env: {
      ...process.env,
      CCAPP_TEST: "1",
      CCAPP_HOME: home,
      HOME: home,
      CCAPP_WORKSPACE: ws,
      CCAPP_PREFIX: "",
      CCAPP_ACP_KEEPALIVE: "0",
    },
    encoding: "utf8",
    timeout: 30000,
  });
  return {
    rc: r.status,
    out: r.stdout.trim().split("\n").filter(Boolean).pop() || "",
    stdout: r.stdout,
    err: r.stderr,
    home,
  };
}

function makeMockAgyBin(binDir, body) {
  const fp = path.join(binDir, "mock-agy.mjs");
  fs.writeFileSync(fp, `#!${process.execPath}\n${body}`, { mode: 0o755 });
  return fp;
}

test("R1+R2 run.mjs: 正常回合含 brain 零双算 + 子代理归因 + 模型名规整 + parkAcpEntryInPool 绑定 provider", () => {
  const mainSid = crypto.randomUUID();
  const subSid = crypto.randomUUID();
  const r = runScenario(({ binDir }) => {
    makeMockAgyBin(binDir, `
      import fs from "node:fs";
      import path from "node:path";
      import readline from "node:readline";
      const home = process.env.CCAPP_HOME;
      const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
      const writeBrain = (cid, lines) => {
        const d = path.join(home, ".gemini", "antigravity-cli", "brain", cid, ".system_generated", "logs");
        fs.mkdirSync(d, { recursive: true });
        fs.writeFileSync(path.join(d, "transcript.jsonl"), lines.map((x) => JSON.stringify(x)).join("\\n") + "\\n");
      };
      if (process.argv[2] === "usage") {
        console.log(JSON.stringify({ command: { data: { groups: [{ name: "Gemini", buckets: [{ window: "5h", remaining_fraction: 0.9 }, { window: "weekly", remaining_fraction: 0.8 }] }] } } }));
        process.exit(0);
      }
      if (process.argv[2] === "models") { process.exit(0); }
      const rl = readline.createInterface({ input: process.stdin });
      rl.on("close", () => process.exit(0));
      rl.on("line", (line) => {
        const m = JSON.parse(line);
        if (m.method === "initialize") return send({ jsonrpc: "2.0", id: m.id, result: { protocolVersion: 1, agentCapabilities: { loadSession: true } } });
        if (m.method === "authenticate") return send({ jsonrpc: "2.0", id: m.id, result: { ok: true } });
        if (m.method === "session/new") return send({ jsonrpc: "2.0", id: m.id, result: { sessionId: ${JSON.stringify(mainSid)}, models: { currentModelId: "gemini-4-hydrogen-tiered-high" } } });
        if (m.method === "session/set_config_option" || m.method === "session/set_mode") return send({ jsonrpc: "2.0", id: m.id, result: { ok: true } });
        if (m.method === "session/prompt") {
          const ts = "2026-12-08T10:00:00.000Z";
          writeBrain(${JSON.stringify(mainSid)}, [
            { type: "USER_INPUT", step_index: 0, created_at: ts, content: "hi" },
            { type: "PLANNER_RESPONSE", step_index: 1, created_at: ts, model: "gemini-4-hydrogen-tiered-high", input_tokens: 100, cache_read_tokens: 50, output_tokens: 20 },
          ]);
          writeBrain(${JSON.stringify(subSid)}, [
            { type: "SYSTEM_MESSAGE", step_index: 0, created_at: ts, content: "[Message] timestamp=" + ts + " sender=" + ${JSON.stringify(mainSid)} + " content=work" },
            { type: "PLANNER_RESPONSE", step_index: 1, created_at: ts, model: "gemini-3.8-flash-high", input_tokens: 200, cache_read_tokens: 100, output_tokens: 30 },
          ]);
          send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(mainSid)}, update: { sessionUpdate: "tool_call", toolCallId: "tc1", title: "Run Read", rawInput: { Path: "/tmp/a" }, status: "completed", rawOutput: "ok" } } });
          send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(mainSid)}, update: { sessionUpdate: "user_message", messageId: "um1", content: { type: "text", text: "[Message] sender=" + ${JSON.stringify(subSid)} + " content=done" } } } });
          send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(mainSid)}, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "done" } } } });
          // promptRes.usage 刻意带不同值，验证有 brain 时绝不双算
          return send({ jsonrpc: "2.0", id: m.id, result: { stopReason: "end_turn", usage: { input_tokens: 9999, cache_read_input_tokens: 8888, output_tokens: 7777 } } });
        }
      });
    `);
  }, `
    writeAgySeal(path.join(CFG.home, "bin", "mock-agy.mjs"));
    // 开启 keepAlive 验证 parkAcpEntryInPool 绑定 providerId / providerLogin
    process.env.CCAPP_ACP_KEEPALIVE = "1";
    // 预设 cached models 避免 models 探测
    fs.mkdirSync(path.join(CFG.home, ".cache"), { recursive: true });
    fs.writeFileSync(path.join(CFG.home, ".cache", "ccapp-models-antigravity.json"), JSON.stringify({ at: Date.now(), models: [{ id: "gemini-4-hydrogen-tiered-high", name: "G4H" }] }));
    keepUc();
    await startRun({ id: "r-norm", message: "hello world", model: "gemini-4-hydrogen-tiered-high" });

    // 验证 parkAcpEntryInPool 绑定 providerId / providerLogin（LIVE=false 时 startRun 默认 keepAlive=false，显式传 keepAlive=true 验证入池）
    const keepSid = crypto.randomUUID();
    await runAcpTurn({
      bin: PATHS.agy, args: ["acp"], cwd: CFG.workspace, env: process.env,
      prompt: "pool bind check", model: "gemini-4-hydrogen-tiered-high",
      providerId: "antigravity-enterprise", providerLogin: true,
      run: { id: "r-pool-bind", bgList: [], bgTasks: 0 }, emit: () => {}, keepAlive: true,
    });
    const pooled = ACP_POOL.get(${JSON.stringify(mainSid)});
    const u = readJson("ccapp-usage.json");
    const b = readJson("ccapp-billing.json");
    const qBrain = String(Math.floor(Date.parse("2026-12-08T10:00:00.000Z") / 900e3));
    const nowQ = String(Math.floor(Date.now() / 900e3));
    console.log(JSON.stringify({
      pooledProviderId: pooled?.providerId || null,
      pooledProviderLogin: pooled?.providerLogin ?? null,
      qBrain: u.quarters[qBrain],
      nowQ: u.quarters[nowQ],
      bill: b.antigravity?.tok,
    }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  assert.equal(j.pooledProviderId, "antigravity-enterprise");
  assert.equal(j.pooledProviderLogin, true);
  // nowQ has m=1, t=1, tl=1 under normalized model "gemini-4-hydrogen"
  assert.equal(j.nowQ.m, 1);
  assert.equal(j.nowQ.t, 1);
  assert.equal(j.nowQ.tl, 1);
  assert.equal(j.nowQ.md["gemini-4-hydrogen"], 1);
  // qBrain has exact brain tokens (main: 150+20=170, sub: 300+30=330 -> total i=450, o=50, c=150), ZERO 9999/8888/7777
  assert.equal(j.qBrain.i, 450);
  assert.equal(j.qBrain.o, 50);
  assert.equal(j.qBrain.c, 150);
  assert.equal(j.qBrain.st[mainSid], 500);
  assert.equal(j.qBrain.st[subSid], undefined);
  assert.deepEqual(j.bill[0].slice(1), [300, 50, 150]);
});

test("R2 run.mjs: forceEnd / run.ended=true 中断与无 brain 回落路径均零丢账并立即落盘", () => {
  const r = runScenario(({ binDir }) => {
    makeMockAgyBin(binDir, `
      import readline from "node:readline";
      const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
      if (process.argv[2] === "models" || process.argv[2] === "usage") { process.exit(0); }
      const rl = readline.createInterface({ input: process.stdin });
      rl.on("close", () => process.exit(0));
      rl.on("line", (line) => {
        const m = JSON.parse(line);
        if (m.method === "initialize") return send({ jsonrpc: "2.0", id: m.id, result: { protocolVersion: 1, agentCapabilities: {} } });
        if (m.method === "authenticate") return send({ jsonrpc: "2.0", id: m.id, result: { ok: true } });
        if (m.method === "session/new") return send({ jsonrpc: "2.0", id: m.id, result: { sessionId: "sess-mock-no-brain", models: { currentModelId: "gemini-4-neon-high" } } });
        if (m.method === "session/set_config_option" || m.method === "session/set_mode") return send({ jsonrpc: "2.0", id: m.id, result: { ok: true } });
        if (m.method === "session/prompt") {
          send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: "sess-mock-no-brain", update: { sessionUpdate: "usage_update", usage: { inputTokens: 120, cachedReadTokens: 30, outputTokens: 25, used: 150, size: 200000 } } } });
          // 卡住不返回，等测试调用 forceEnd
        }
      });
    `);
  }, `
    writeAgySeal(path.join(CFG.home, "bin", "mock-agy.mjs"));
    fs.mkdirSync(path.join(CFG.home, ".cache"), { recursive: true });
    fs.writeFileSync(path.join(CFG.home, ".cache", "ccapp-models-antigravity.json"), JSON.stringify({ at: Date.now(), models: [{ id: "gemini-4-neon-high", name: "G4N" }] }));
    keepUc();
    const p = startRun({ id: "r-kill", message: "long task before kill", model: "gemini-4-neon-high" });
    const deadline = Date.now() + 5000;
    while (Date.now() < deadline) {
      const run = RUNS.get("r-kill");
      if (run && run.sessionId && run.forceFinish) break;
      await new Promise((ok) => setTimeout(ok, 25));
    }
    await new Promise((ok) => setTimeout(ok, 80));
    const run = RUNS.get("r-kill");
    abortRun(run, { userStopped: true });
    forceEnd(run);
    assert.equal(run.ended, true, "forceEnd 应先置 run.ended=true");
    await p;

    const u = readJson("ccapp-usage.json");
    const b = readJson("ccapp-billing.json");
    const q = String(Math.floor(Date.now() / 900e3));
    console.log(JSON.stringify({ q: u.quarters[q], bill: b.antigravity?.tok }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  assert.equal(j.q.m, 1);
  assert.equal(j.q.t, 0, "被强制结束的回合 t=0");
  assert.equal(j.q.i, 150);
  assert.equal(j.q.o, 25);
  assert.equal(j.q.c, 30);
  assert.equal(j.q.mt["gemini-4-neon"], 175, "模型名应规整为 gemini-4-neon");
  assert.deepEqual(j.bill[0].slice(1), [120, 25, 30]);
});

test("R2 run.mjs: 含 brain 转录本时 forceEnd 中断仍入账且不与 usage_update 双算并立即落盘", () => {
  const brainSid = crypto.randomUUID();
  const r = runScenario(({ binDir }) => {
    makeMockAgyBin(binDir, `
      import fs from "node:fs";
      import path from "node:path";
      import readline from "node:readline";
      const home = process.env.CCAPP_HOME;
      const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
      if (process.argv[2] === "models" || process.argv[2] === "usage") { process.exit(0); }
      const rl = readline.createInterface({ input: process.stdin });
      rl.on("close", () => process.exit(0));
      rl.on("line", (line) => {
        const m = JSON.parse(line);
        if (m.method === "initialize") return send({ jsonrpc: "2.0", id: m.id, result: { protocolVersion: 1, agentCapabilities: {} } });
        if (m.method === "authenticate") return send({ jsonrpc: "2.0", id: m.id, result: { ok: true } });
        if (m.method === "session/new") return send({ jsonrpc: "2.0", id: m.id, result: { sessionId: ${JSON.stringify(brainSid)}, models: { currentModelId: "gemini-4-hydrogen-tiered-high" } } });
        if (m.method === "session/set_config_option" || m.method === "session/set_mode") return send({ jsonrpc: "2.0", id: m.id, result: { ok: true } });
        if (m.method === "session/prompt") {
          const ts = "2026-12-08T13:00:00.000Z";
          const d = path.join(home, ".gemini", "antigravity-cli", "brain", ${JSON.stringify(brainSid)}, ".system_generated", "logs");
          fs.mkdirSync(d, { recursive: true });
          fs.writeFileSync(path.join(d, "transcript.jsonl"), [
            JSON.stringify({ type: "USER_INPUT", step_index: 0, created_at: ts, content: "work" }),
            JSON.stringify({ type: "PLANNER_RESPONSE", step_index: 1, created_at: ts, model: "gemini-4-hydrogen-tiered-high", input_tokens: 180, cache_read_tokens: 70, output_tokens: 35 }),
            JSON.stringify({ type: "CHECKPOINT", step_index: 2, created_at: ts, model: "gemini-4-hydrogen-tiered-high", input_tokens: 20, cache_read_tokens: 30, output_tokens: 15 }),
          ].join("\\n") + "\\n");
          // 发送不同的 usage_update，验证存在 brain 时中断收口绝不双算
          send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(brainSid)}, update: { sessionUpdate: "usage_update", usage: { inputTokens: 8888, cachedReadTokens: 7777, outputTokens: 6666, used: 1000, size: 200000 } } } });
        }
      });
    `);
  }, `
    writeAgySeal(path.join(CFG.home, "bin", "mock-agy.mjs"));
    fs.mkdirSync(path.join(CFG.home, ".cache"), { recursive: true });
    fs.writeFileSync(path.join(CFG.home, ".cache", "ccapp-models-antigravity.json"), JSON.stringify({ at: Date.now(), models: [{ id: "gemini-4-hydrogen-tiered-high", name: "G4H" }] }));
    keepUc();
    const p = startRun({ id: "r-kill-brain", message: "long task with brain before kill", model: "gemini-4-hydrogen-tiered-high" });
    const deadline = Date.now() + 5000;
    const tp = path.join(CFG.home, ".gemini", "antigravity-cli", "brain", ${JSON.stringify(brainSid)}, ".system_generated", "logs", "transcript.jsonl");
    while (Date.now() < deadline) {
      const run = RUNS.get("r-kill-brain");
      if (run && run.sessionId && run.forceFinish && fs.existsSync(tp)) break;
      await new Promise((ok) => setTimeout(ok, 25));
    }
    await new Promise((ok) => setTimeout(ok, 60));
    const run = RUNS.get("r-kill-brain");
    abortRun(run, { userStopped: true });
    forceEnd(run);
    await p;

    const u = readJson("ccapp-usage.json");
    const b = readJson("ccapp-billing.json");
    const qNow = String(Math.floor(Date.now() / 900e3));
    const qBrain = String(Math.floor(Date.parse("2026-12-08T13:00:00.000Z") / 900e3));
    console.log(JSON.stringify({ qNow: u.quarters[qNow], qBrain: u.quarters[qBrain], bill: b.antigravity?.tok }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  assert.equal(j.qNow.m, 1);
  assert.equal(j.qNow.t, 0, "被强制结束的回合 t=0");
  // brain tokens: i=(180+70)+(20+30)=300, o=35+15=50, c=70+30=100; ZERO 8888/7777/6666
  assert.equal(j.qBrain.i, 300);
  assert.equal(j.qBrain.o, 50);
  assert.equal(j.qBrain.c, 100);
  assert.equal(j.qBrain.st[brainSid], 350);
  assert.equal(j.qBrain.mt["gemini-4-hydrogen"], 350);
  assert.deepEqual(j.bill[0].slice(1), [200, 50, 100]);
});

test("R3 acp.mjs: mergePromptUsage 单元测试与并发注入 prompt 端到端累计 + catch 返回 model", () => {
  const r = runScenario(({ binDir }) => {
    makeMockAgyBin(binDir, `
      import readline from "node:readline";
      const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
      const rl = readline.createInterface({ input: process.stdin });
      let promptN = 0;
      const mode = process.env.MOCK_ACP_MODE || "inject";
      rl.on("close", () => process.exit(0));
      rl.on("line", (line) => {
        const m = JSON.parse(line);
        if (m.method === "initialize") return send({ jsonrpc: "2.0", id: m.id, result: { protocolVersion: 1, agentCapabilities: {} } });
        if (m.method === "session/new") return send({ jsonrpc: "2.0", id: m.id, result: { sessionId: "sess-inj-1", models: { currentModelId: "gemini-4-carbon-high" } } });
        if (m.method === "session/set_config_option" || m.method === "session/set_mode") return send({ jsonrpc: "2.0", id: m.id, result: { ok: true } });
        if (m.method === "session/prompt") {
          if (mode === "crash") {
            process.exit(1);
          }
          promptN++;
          const n = promptN;
          setTimeout(() => {
            send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: "sess-inj-1", update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "p" + n } } } });
            send({
              jsonrpc: "2.0",
              id: m.id,
              result: n === 1
                ? { stopReason: "end_turn", usage: { input_tokens: 100, cache_read_input_tokens: 40, output_tokens: 20, context_tokens: 140, context_window: 200000 } }
                : { stopReason: "end_turn", usage: { input_tokens: 200, cache_read_input_tokens: 60, output_tokens: 30, context_tokens: 390, context_window: 200000 } },
            });
          }, n === 1 ? 60 : 150);
        }
      });
    `);
  }, `
    // 1. 单元测试 mergePromptUsage
    const u1 = mergePromptUsage(
      { input_tokens: 100, inputTokens: 100, cache_read_input_tokens: 50, cachedReadTokens: 50, cache_creation_input_tokens: 10, output_tokens: 20, total_tokens: 180, context_tokens: 160, used: 160, context_window: 200000, size: 200000 },
      { input_tokens: 250, inputTokens: 250, cache_read_input_tokens: 70, cachedReadTokens: 70, cache_creation_input_tokens: 5, output_tokens: 35, total_tokens: 360, context_tokens: 480, used: 0, context_window: 200000, size: 0 },
    );

    // 2. 端到端并发 run.inject
    const bin = path.join(CFG.home, "bin", "mock-agy.mjs");
    const run = { id: "r-inj", bgList: [], bgTasks: 0 };
    const turnP = runAcpTurn({
      bin, args: [], cwd: CFG.workspace, env: process.env,
      prompt: "first", run, emit: (ev) => {
        if (ev.type === "phase" && ev.phase === "wait") {
          setTimeout(() => { run.inject?.({ message: "second injected" }); }, 20);
        }
      }, keepAlive: false,
    });
    const res = await turnP;

    // 3. catch 分支也返回 model
    process.env.MOCK_ACP_MODE = "crash";
    const crashRes = await runAcpTurn({
      bin, args: [], cwd: CFG.workspace, env: process.env,
      prompt: "boom", model: "gemini-4-neon-high", run: { id: "r-crash", bgList: [], bgTasks: 0 }, emit: () => {}, keepAlive: false,
    });
    delete process.env.MOCK_ACP_MODE;

    console.log(JSON.stringify({ u1, resUsage: res.usage, crashModel: crashRes.model, crashOk: crashRes.ok }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  assert.equal(j.u1.input_tokens, 350);
  assert.equal(j.u1.inputTokens, 350);
  assert.equal(j.u1.cache_read_input_tokens, 120);
  assert.equal(j.u1.cachedReadTokens, 120);
  assert.equal(j.u1.cache_creation_input_tokens, 15);
  assert.equal(j.u1.output_tokens, 55);
  assert.equal(j.u1.total_tokens, 540);
  assert.equal(j.u1.context_tokens, 480);
  assert.equal(j.u1.used, 160, "next=0 时保留 prev 非零快照");
  assert.equal(j.u1.context_window, 200000);
  assert.equal(j.u1.size, 200000);

  assert.equal(j.resUsage.input_tokens, 300);
  assert.equal(j.resUsage.cache_read_input_tokens, 100);
  assert.equal(j.resUsage.output_tokens, 50);
  assert.equal(j.resUsage.context_tokens, 390);
  assert.equal(j.resUsage.context_window, 200000);

  assert.equal(j.crashOk, false);
  assert.equal(j.crashModel, "gemini-4-neon-high");
});

test("R1+R3 acp-subagents.mjs + acp-idle.mjs: registerBrainParent 即时绑定 + flushIdle 记账(有/无 brain) + refreshAgyQuotaSoon", () => {
  const mainSid = crypto.randomUUID();
  const subCid = crypto.randomUUID();
  const noBrainSid = crypto.randomUUID();

  const r = runScenario(({ binDir }) => {
    makeMockAgyBin(binDir, `
      import fs from "node:fs";
      if (process.argv[2] === "usage") {
        fs.appendFileSync(process.env.QUOTA_CALL_LOG, "usage\\n");
        console.log(JSON.stringify({ command: { data: { groups: [{ name: "Gemini", buckets: [{ window: "5h", remaining_fraction: 0.95 }, { window: "weekly", remaining_fraction: 0.85 }] }] } } }));
        process.exit(0);
      }
      process.exit(0);
    `);
  }, `
    const qLog = path.join(CFG.home, "quota-idle.log");
    fs.writeFileSync(qLog, "");
    process.env.QUOTA_CALL_LOG = qLog;
    PATHS.agy = path.join(CFG.home, "bin", "mock-agy.mjs");

    // 1. 验证 discoverSubagentBindings 调用 registerBrainParent
    const brainDir = path.join(CFG.home, ".gemini", "antigravity-cli", "brain");
    const ts = "2026-12-08T11:00:00.000Z";
    writeBrain(${JSON.stringify(mainSid)}, [
      { type: "USER_INPUT", step_index: 0, created_at: ts, content: "spawn" },
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: ts, model: "gemini-4-neon-high", input_tokens: 80, cache_read_tokens: 20, output_tokens: 15, content: "Created the following subagent: {\\"conversationId\\":\\"" + ${JSON.stringify(subCid)} + "\\",\\"role\\":\\"coder\\"}" },
    ]);
    // 注意：subCid transcript 刻意不带 [Message] sender=... 信封，仅靠 discoverSubagentBindings -> registerBrainParent 归因
    writeBrain(${JSON.stringify(subCid)}, [
      { type: "SYSTEM_MESSAGE", step_index: 0, created_at: ts, content: "[Message] timestamp=" + ts + " sender=" + ${JSON.stringify(mainSid)} + " content=do" },
    ]);
    const agents = new Map([["ag1", { id: "ag1", convId: null, logPath: null, name: "coder", prompt: "do", status: "running", startedAt: Date.parse(ts) }]]);
    const cursor = { offset: 0, discovered: new Map() };
    const discOk = discoverSubagentBindings({ sessionId: ${JSON.stringify(mainSid)}, brainDir, agents, cursor });
    const regParent = A.getAgyUsageState().convs[${JSON.stringify(subCid)}]?.parentConv;

    // 追加 subCid token 步骤并走 flushIdle
    fs.appendFileSync(path.join(brainDir, ${JSON.stringify(subCid)}, ".system_generated", "logs", "transcript.jsonl"),
      JSON.stringify({ type: "PLANNER_RESPONSE", step_index: 1, created_at: ts, model: "gemini-3.8-flash-low", input_tokens: 50, cache_read_tokens: 10, output_tokens: 8 }) + "\\n");

    const { EventEmitter } = await import("node:events");
    const mkClient = () => {
      const c = new EventEmitter();
      c.closed = false;
      c.child = null;
      c.setHandlers = (h) => { c._h = h; };
      c.close = () => { c.closed = true; };
      c.notify = () => {};
      return c;
    };

    const c1 = mkClient();
    const state1 = { knownToolIds: new Set(), usage: null, acpAgents: agents, reportedAgentConvs: new Set([${JSON.stringify(subCid)}]) };
    parkAcpEntryInPool({
      client: c1, activeSessionId: ${JSON.stringify(mainSid)}, pKey: "k1", originRunId: "r1", originStart: 0,
      cwd: CFG.workspace, sessModels: { currentModelId: "gemini-4-neon-high" }, model: "gemini-4-neon-high", modelApplied: "gemini-4-neon-high",
      permMode: "default", effectivePermMode: "default", providerId: "antigravity", providerLogin: true,
      state: state1, bgTasks: new Map(), subagentScanCursor: cursor, turnNudgedBgTasks: new Set(), retiredTaskIds: new Set(),
      brainDir, knownChildKeys: new Set(), daemonChildKeys: new Set(),
      probeBgShell: () => ({ active: false }), isPidAlive: () => false, attributeBgTaskChild: () => {}, isBenignStderr: () => false,
    });
    const e1 = ACP_POOL.get(${JSON.stringify(mainSid)});
    // 模拟 idleBurst 并直接触发 flushIdle
    c1._h.onNotification("session/update", { sessionId: ${JSON.stringify(mainSid)}, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "idle reply" } } });
    c1._h.onNotification("session/update", { sessionId: ${JSON.stringify(mainSid)}, update: { sessionUpdate: "usage_update", usage: { inputTokens: 777, outputTokens: 88 } } });
    e1.flushIdle(true);

    // 2. 无 brain 回落路径（noBrainSid）
    const c2 = mkClient();
    const state2 = { knownToolIds: new Set(), usage: null, acpAgents: new Map(), reportedAgentConvs: new Set() };
    parkAcpEntryInPool({
      client: c2, activeSessionId: ${JSON.stringify(noBrainSid)}, pKey: "k2", originRunId: "r2", originStart: 0,
      cwd: CFG.workspace, sessModels: { currentModelId: "gemini-4-carbon-medium" }, model: "gemini-4-carbon-medium", modelApplied: "gemini-4-carbon-medium",
      permMode: "default", effectivePermMode: "default", providerId: "gemini-key", providerLogin: false,
      state: state2, bgTasks: new Map(), subagentScanCursor: { offset: 0, discovered: new Map() }, turnNudgedBgTasks: new Set(), retiredTaskIds: new Set(),
      brainDir, knownChildKeys: new Set(), daemonChildKeys: new Set(),
      probeBgShell: () => ({ active: false }), isPidAlive: () => false, attributeBgTaskChild: () => {}, isBenignStderr: () => false,
    });
    const e2 = ACP_POOL.get(${JSON.stringify(noBrainSid)});
    c2._h.onNotification("session/update", { sessionId: ${JSON.stringify(noBrainSid)}, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "fallback idle" } } });
    c2._h.onNotification("session/update", { sessionId: ${JSON.stringify(noBrainSid)}, update: { sessionUpdate: "usage_update", usage: { inputTokens: 40, cachedReadTokens: 10, outputTokens: 12 } } });
    e2.flushIdle(true);

    // 轮询等待 1500ms refreshAgyQuotaSoon 防抖及 mock-agy 执行落地（避免高并发池下固定 1750ms 抖动）
    const qDeadline = Date.now() + 5000;
    while (Date.now() < qDeadline) {
      const cnt = fs.readFileSync(qLog, "utf8").trim().split("\\n").filter(Boolean).length;
      if (cnt >= 1) break;
      await new Promise((ok) => setTimeout(ok, 40));
    }

    const u = readJson("ccapp-usage.json");
    const b = readJson("ccapp-billing.json");
    const q1 = String(Math.floor(Date.parse(ts) / 900e3));
    const qNow = String(Math.floor(Date.now() / 900e3));
    console.log(JSON.stringify({
      discOk,
      regParent,
      q1StMain: u.quarters[q1]?.st?.[${JSON.stringify(mainSid)}],
      q1I: u.quarters[q1]?.i,
      qNowStFallback: u.quarters[qNow]?.st?.[${JSON.stringify(noBrainSid)}],
      qNowMtCarbon: u.quarters[qNow]?.mt?.["gemini-4-carbon"],
      agyBill: b.antigravity?.tok,
      gkBill: b["gemini-key"]?.tok,
      quotaCalls: fs.readFileSync(qLog, "utf8").trim().split("\\n").filter(Boolean).length,
    }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  assert.equal(j.discOk, true);
  assert.equal(j.regParent, mainSid);
  // main: 100+15=115, sub: 60+8=68 -> 183, 绝不含 777+88
  assert.equal(j.q1StMain, 183);
  assert.equal(j.q1I, 160);
  // fallback: 50+12=62 under gemini-4-carbon
  assert.equal(j.qNowStFallback, 62);
  assert.equal(j.qNowMtCarbon, 62);
  assert.deepEqual(j.agyBill[0].slice(1), [130, 23, 30]);
  assert.deepEqual(j.gkBill[0].slice(1), [40, 12, 10]);
  assert.ok(j.quotaCalls >= 1, "providerLogin=true 时 flushIdle 应触发 refreshAgyQuotaSoon");
});

test("R3 autotitle.mjs: brainConvId 路径防双算 + -p 无 brain 回落路径（含校验失败仍入账）", () => {
  const sidBrain = crypto.randomUUID();
  const titleConv = crypto.randomUUID();
  const sidPrint = crypto.randomUUID();

  const r = runScenario(({ binDir }) => {
    makeMockAgyBin(binDir, `
      import fs from "node:fs";
      import path from "node:path";
      const home = process.env.CCAPP_HOME;
      const mode = process.env.MOCK_AT_MODE || "brain";
      const ts = "2026-12-08T12:00:00.000Z";
      if (mode === "brain") {
        const d = path.join(home, ".gemini", "antigravity-cli", "brain", ${JSON.stringify(titleConv)}, ".system_generated", "logs");
        fs.mkdirSync(d, { recursive: true });
        fs.writeFileSync(path.join(d, "transcript.jsonl"), JSON.stringify({
          type: "PLANNER_RESPONSE", step_index: 1, created_at: ts, model: "gemini-3.8-flash-high",
          input_tokens: 90, cache_read_tokens: 30, output_tokens: 15,
        }) + "\\n");
        console.log(JSON.stringify({
          session_id: ${JSON.stringify(titleConv)},
          result: '{"1":"修复用量统计防重"}',
          usage: { input_tokens: 999, cache_read_tokens: 888, output_tokens: 777 },
        }));
      } else {
        // -p 无 brain 且标题刻意校验失败（带标点），验证仍入账
        console.log(JSON.stringify({
          result: '{"1":"你好！"}',
          usage: { input_tokens: 60, cache_read_input_tokens: 20, output_tokens: 10 },
        }));
      }
    `);
  }, `
    PATHS.agy = path.join(CFG.home, "bin", "mock-agy.mjs");
    const pdir = path.join(PATHS.projects, "-ws");
    fs.mkdirSync(pdir, { recursive: true });
    const mkSess = (sid) => fs.writeFileSync(path.join(pdir, sid + ".jsonl"), [
      JSON.stringify({ type: "user", uuid: "u1", sessionId: sid, timestamp: "2026-12-08T12:00:00.000Z", message: { role: "user", content: "修复用量防重" } }),
      JSON.stringify({ type: "assistant", uuid: "a1", sessionId: sid, timestamp: "2026-12-08T12:00:05.000Z", message: { role: "assistant", content: [{ type: "text", text: "已修复" }] } }),
    ].join("\\n") + "\\n");
    mkSess(${JSON.stringify(sidBrain)});
    mkSess(${JSON.stringify(sidPrint)});

    process.env.MOCK_AT_MODE = "brain";
    await autotitleRun(${JSON.stringify(sidBrain)}, P.providerById("antigravity"), "gemini-3.8-flash-high");

    process.env.MOCK_AT_MODE = "print";
    await autotitleRun(${JSON.stringify(sidPrint)}, P.providerById("gemini-key"), "gemini-3.8-flash-low");

    const u = readJson("ccapp-usage.json");
    const b = readJson("ccapp-billing.json");
    const qBrain = String(Math.floor(Date.parse("2026-12-08T12:00:00.000Z") / 900e3));
    const qNow = String(Math.floor(Date.now() / 900e3));
    console.log(JSON.stringify({
      qBrainSt: u.quarters[qBrain]?.st,
      qBrainI: u.quarters[qBrain]?.i,
      qNowStPrint: u.quarters[qNow]?.st?.[${JSON.stringify(sidPrint)}],
      qNowI: u.quarters[qNow]?.i,
      qNowC: u.quarters[qNow]?.c,
      agyBill: b.antigravity?.tok,
      gkBill: b["gemini-key"]?.tok,
    }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  // brainConvId path: 90+30+15=135 attributed to sidBrain, zero double-count (no 999/888/777)
  assert.equal(j.qBrainSt[sidBrain], 135);
  assert.equal(j.qBrainSt[titleConv], undefined);
  assert.equal(j.qBrainI, 120);
  assert.deepEqual(j.agyBill[0].slice(1), [90, 15, 30]);

  // -p fallback path: 2 rounds failed validation -> each round 60+20+10=90 -> 180
  assert.equal(j.qNowStPrint, 180);
  assert.equal(j.qNowI, 160);
  assert.equal(j.qNowC, 40);
  assert.deepEqual(j.gkBill[0].slice(1), [120, 20, 40]);
});

test("R5 login.mjs: refreshAgyQuotaIfDue 150s 节流 + 非登录模式跳过 + 失败标 stale/staleReason（不置 st.stale）+ 恢复清 stale + 无缓存保持 null", () => {
  const r = runScenario(({ binDir }) => {
    makeMockAgyBin(binDir, `
      import fs from "node:fs";
      const mode = fs.existsSync(process.env.MODE_FILE) ? fs.readFileSync(process.env.MODE_FILE, "utf8").trim() : "ok";
      if (process.argv[2] === "usage" || process.argv.includes("/usage")) {
        fs.appendFileSync(process.env.CALL_LOG, mode + "\\n");
        if (mode === "ok") {
          console.log(JSON.stringify({ command: { data: { groups: [{ name: "Gemini", buckets: [{ window: "5h", remaining_fraction: 0.8 }, { window: "weekly", remaining_fraction: 0.7 }] }] } } }));
          process.exit(0);
        }
        if (mode === "elig") {
          console.error("Eligibility check failed: Antigravity is not currently available in your location.");
          process.exit(1);
        }
        if (mode === "err") {
          console.error("network timeout");
          process.exit(1);
        }
      }
      if (process.argv[2] === "models") {
        console.log("gemini-3.8-flash\\tGemini 3.8 Flash");
        process.exit(0);
      }
      process.exit(1);
    `);
  }, `
    const modeFile = path.join(CFG.home, "qmode.txt");
    const callLog = path.join(CFG.home, "qcalls.log");
    process.env.MODE_FILE = modeFile;
    process.env.CALL_LOG = callLog;
    fs.writeFileSync(callLog, "");
    PATHS.agy = path.join(CFG.home, "bin", "mock-agy.mjs");

    const pubEvents = [];
    onPublish((e) => { if (e.type === "quota") pubEvents.push(e); });

    // 1. 无缓存时失败 -> 保持 null
    fs.writeFileSync(modeFile, "elig");
    const qNull = await L.fetchAgyQuota(true);

    // 2. 成功拉取 -> 清除 stale，写入缓存
    fs.writeFileSync(modeFile, "ok");
    const qOk1 = await L.fetchAgyQuota(true);
    const pubAfterOk = pubEvents.length;

    // 3. 遇到地区资格错误 -> 标记 limits.stale=true, staleReason="eligibility"，首次广播 quota
    fs.writeFileSync(modeFile, "elig");
    const qElig1 = await L.fetchAgyQuota(true);
    const pubAfterElig1 = pubEvents.length;
    // 重复相同失败不再重复广播 quota
    const qElig2 = await L.fetchAgyQuota(true);
    const pubAfterElig2 = pubEvents.length;

    // 4. 一般错误 -> staleReason="error"
    fs.writeFileSync(modeFile, "err");
    const qErr = await L.fetchAgyQuota(true);

    // 5. /api/login/status 外层 st.stale 不得被置位，limits.stale 为 true
    const url = new URL("/api/login/status", "http://localhost");
    const req = Object.assign(Readable.from([]), { method: "GET" });
    let statusBody = null;
    await L.routeLogin(req, { writeHead() {}, end(s) { statusBody = JSON.parse(String(s)); } }, url, url.pathname);

    // 6. 恢复成功 -> 清除 stale / staleReason
    fs.writeFileSync(modeFile, "ok");
    const qRecovered = await L.fetchAgyQuota(true);

    // 7. 150s 节流与非登录模式守卫
    const waitCallCount = async (want) => {
      const deadline = Date.now() + 3000;
      while (Date.now() < deadline) {
        const n = fs.readFileSync(callLog, "utf8").trim().split("\\n").filter(Boolean).length;
        if (n >= want) break;
        await new Promise((ok) => setTimeout(ok, 25));
      }
      // 等待 in-flight 的 fetchAgyQuota（含 /credits）彻底完成，确保 AGY_QUOTA_INFLIGHT 已清空
      await L.fetchAgyQuota(true).catch(() => {});
    };
    const countBefore = fs.readFileSync(callLog, "utf8").trim().split("\\n").filter(Boolean).length;
    const t0 = Date.now() + 500_000;
    const due1 = L.refreshAgyQuotaIfDue(t0);
    await waitCallCount(countBefore + 1);
    const dueWithin = L.refreshAgyQuotaIfDue(t0 + 60_000);
    const dueAfter = L.refreshAgyQuotaIfDue(t0 + L.AGY_QUOTA_ACTIVE_THROTTLE_MS + 10);
    await waitCallCount(countBefore + 2);

    // 切到 gemini-key (非登录模式) 且无活跃 login run -> 跳过
    const prevProv = SETTINGS.provider;
    SETTINGS.provider = "gemini-key";
    P.applyProvider();
    const dueKeyOnly = L.refreshAgyQuotaIfDue(t0 + 400_000);
    // 有活跃 login RUNS 时即使全局为 gemini-key 也允许刷新
    RUNS.set("r-login-active", { id: "r-login-active", provider: "antigravity", ended: false });
    const dueActiveLoginRun = L.refreshAgyQuotaIfDue(t0 + 400_000);
    await waitCallCount(countBefore + 3);
    RUNS.delete("r-login-active");
    SETTINGS.provider = prevProv;
    P.applyProvider();

    // 8. 并发调用 fetchAgyQuota(true) 单飞锁测试：必须仅派生 1 次 agy 子进程（防 await claudeBlocked() 期间竞态绕过）
    const callsBeforeConcurrent = fs.readFileSync(callLog, "utf8").trim().split("\\n").filter(Boolean).length;
    const concRes = await Promise.all([
      L.fetchAgyQuota(true),
      L.fetchAgyQuota(true),
      L.fetchAgyQuota(true),
      L.fetchAgyQuota(true),
      L.fetchAgyQuota(true),
    ]);
    const callsAfterConcurrent = fs.readFileSync(callLog, "utf8").trim().split("\\n").filter(Boolean).length;

    console.log(JSON.stringify({
      qNull,
      qOk1Stale: qOk1?.stale || false,
      qElig1: { stale: qElig1?.stale, reason: qElig1?.staleReason },
      pubAfterOk, pubAfterElig1, pubAfterElig2,
      qErrReason: qErr?.staleReason,
      statusOuterStale: statusBody?.stale || false,
      statusLimitsStale: statusBody?.limits?.stale || false,
      qRecStale: "stale" in (qRecovered || {}),
      qRecReason: "staleReason" in (qRecovered || {}),
      due1, dueWithin, dueAfter, dueKeyOnly, dueActiveLoginRun,
      concLen: concRes.length,
      concUsed: concRes.map((x) => x?.fiveHour?.used),
      concSpawns: callsAfterConcurrent - callsBeforeConcurrent,
    }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  assert.equal(j.qNull, null);
  assert.equal(j.qOk1Stale, false);
  assert.equal(j.qElig1.stale, true);
  assert.equal(j.qElig1.reason, "eligibility");
  assert.equal(j.pubAfterElig1, j.pubAfterOk + 1, "首次转 stale 应广播一次 quota");
  assert.equal(j.pubAfterElig2, j.pubAfterElig1, "重复同类 stale 不应反复广播 quota");
  assert.equal(j.qErrReason, "error");
  assert.equal(j.statusOuterStale, false, "外层 st.stale 绝不能置位");
  assert.equal(j.statusLimitsStale, true, "limits.stale 应为 true");
  assert.equal(j.qRecStale, false, "恢复成功后应清除 stale");
  assert.equal(j.qRecReason, false, "恢复成功后应清除 staleReason");
  assert.equal(j.due1, true);
  assert.equal(j.dueWithin, false, "150s 内应被节流");
  assert.equal(j.dueAfter, true, "超过 150s 应触发刷新");
  assert.equal(j.dueKeyOnly, false, "非登录模式且无活跃 login 任务不得空跑刷新");
  assert.equal(j.dueActiveLoginRun, true, "有活跃 login 任务时应放行刷新");
  assert.equal(j.concLen, 5);
  assert.deepEqual(j.concUsed, [20, 20, 20, 20, 20]);
  assert.equal(j.concSpawns, 1, "5 路并发 fetchAgyQuota(true) 必须单飞去重，仅派生 1 次 agy usage");
});

test("R5 login.mjs: ?refresh=quota 跳过 agy models 仅强刷额度，?refresh=1 已登录态并发执行 authStatus 与 fetchAgyQuota", () => {
  const r = runScenario(({ binDir }) => {
    makeMockAgyBin(binDir, `
      import fs from "node:fs";
      const cmd = process.argv[2] || "";
      const delayMs = Number(process.env.MOCK_DELAY_MS || "0");
      const done = () => {
        if (cmd === "usage" || process.argv.includes("/usage")) {
          fs.appendFileSync(process.env.USAGE_LOG, Date.now() + "\\n");
          console.log(JSON.stringify({ command: { data: { groups: [{ name: "Gemini", buckets: [{ window: "5h", remaining_fraction: 0.55 }, { window: "weekly", remaining_fraction: 0.88 }] }] } } }));
          process.exit(0);
        }
        if (process.argv.includes("/credits")) {
          console.log(JSON.stringify({ command: { data: { remaining_credits: 0 } } }));
          process.exit(0);
        }
        if (cmd === "models") {
          fs.appendFileSync(process.env.MODELS_LOG, Date.now() + "\\n");
          console.log("gemini-3.8-flash\\tGemini 3.8 Flash");
          process.exit(0);
        }
        process.exit(1);
      };
      if (delayMs > 0) setTimeout(done, delayMs);
      else done();
    `);
  }, `
    const usageLog = path.join(CFG.home, "u.log");
    const modelsLog = path.join(CFG.home, "m.log");
    fs.writeFileSync(usageLog, "");
    fs.writeFileSync(modelsLog, "");
    process.env.USAGE_LOG = usageLog;
    process.env.MODELS_LOG = modelsLog;
    PATHS.agy = path.join(CFG.home, "bin", "mock-agy.mjs");

    const countLines = (f) => fs.readFileSync(f, "utf8").trim().split("\\n").filter(Boolean).length;
    const callRoute = async (rawUrl) => {
      const url = new URL(rawUrl, "http://localhost");
      const req = Object.assign(Readable.from([]), { method: "GET" });
      let body = null;
      await L.routeLogin(req, { writeHead() {}, end(s) { body = JSON.parse(String(s)); } }, url, url.pathname);
      return body;
    };

    // 1. 先建立已登录缓存
    const auth0 = await L.authStatus(true);
    const mAfterBoot = countLines(modelsLog);

    // 2. ?refresh=quota：已登录态必须跳过 agy models（0 次新增 models 调用），仅强刷官方额度
    const uBeforeQuota = countLines(usageLog);
    const quotaOnlyRes = await callRoute("/api/login/status?refresh=quota");
    const mAfterQuotaOnly = countLines(modelsLog);
    const uAfterQuotaOnly = countLines(usageLog);

    // 3. ?refresh=1：已登录态应并发执行 authStatus(true) 与 fetchAgyQuota(true)
    process.env.MOCK_DELAY_MS = "400";
    const t0 = Date.now();
    const fullRefRes = await callRoute("/api/login/status?refresh=1");
    const fullRefMs = Date.now() - t0;
    const mAfterFull = countLines(modelsLog);
    const uAfterFull = countLines(usageLog);

    console.log(JSON.stringify({
      auth0LoggedIn: auth0.loggedIn,
      quotaOnlyLoggedIn: quotaOnlyRes.loggedIn,
      quotaOnlyUsed5h: quotaOnlyRes.limits?.fiveHour?.used,
      modelsDeltaQuotaOnly: mAfterQuotaOnly - mAfterBoot,
      usageDeltaQuotaOnly: uAfterQuotaOnly - uBeforeQuota,
      fullRefLoggedIn: fullRefRes.loggedIn,
      fullRefUsed7d: fullRefRes.limits?.sevenDay?.used,
      modelsDeltaFull: mAfterFull - mAfterQuotaOnly,
      usageDeltaFull: uAfterFull - uAfterQuotaOnly,
      fullRefMs,
    }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  assert.equal(j.auth0LoggedIn, true);
  assert.equal(j.quotaOnlyLoggedIn, true);
  assert.equal(j.quotaOnlyUsed5h, 45);
  assert.equal(j.modelsDeltaQuotaOnly, 0, "?refresh=quota 已登录态不得重复执行 agy models");
  assert.equal(j.usageDeltaQuotaOnly, 1, "?refresh=quota 应触发一次 agy usage 强刷");
  assert.equal(j.fullRefLoggedIn, true);
  assert.equal(j.fullRefUsed7d, 12);
  assert.equal(j.modelsDeltaFull, 1, "?refresh=1 仍应刷新一次 agy models");
  assert.equal(j.usageDeltaFull, 1, "?refresh=1 应刷新一次 agy usage");
  assert.ok(j.fullRefMs < 750, `并发执行双 400ms 子进程应远快于串行 800ms，实测 ${j.fullRefMs}ms`);
});

test.after(() => {
  fs.rmSync(ROOT, { recursive: true, force: true });
});
