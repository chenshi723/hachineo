import "../gw/config.mjs";
import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { extractAtPaths, mediaRefs } from "../gw/inlinemedia.mjs";
import { imageRefs } from "../gw/inlineimg.mjs";

const GW = path.join(path.dirname(fileURLToPath(import.meta.url)), "..", "gw");
const ROOT = fs.mkdtempSync(path.join(process.env.CCAPP_WORKSPACE, "review-w1-"));
let seq = 0;

function writeBrainTranscript(home, convId, lines) {
  const dir = path.join(home, ".gemini", "antigravity-cli", "brain", convId, ".system_generated", "logs");
  fs.mkdirSync(dir, { recursive: true });
  const fp = path.join(dir, "transcript.jsonl");
  fs.writeFileSync(fp, lines.map((l) => (typeof l === "string" ? l : JSON.stringify(l))).join("\n") + "\n");
  return fp;
}

function runScenario(setupFn, code) {
  const home = path.join(ROOT, "h" + ++seq);
  const ws = path.join(home, "ws");
  fs.mkdirSync(home, { recursive: true });
  fs.mkdirSync(ws, { recursive: true });
  setupFn?.(home);
  const src = `
    const fs = (await import("node:fs")).default;
    const path = (await import("node:path")).default;
    const { Readable } = await import("node:stream");
    const { CFG } = await import(${JSON.stringify(path.join(GW, "config.mjs"))});
    const P = await import(${JSON.stringify(path.join(GW, "providers.mjs"))});
    const U = await import(${JSON.stringify(path.join(GW, "usage.mjs"))});
    const A = await import(${JSON.stringify(path.join(GW, "agy-usage.mjs"))});
    (await import(${JSON.stringify(path.join(GW, "engine-agy-adapter.mjs"))})).bindAgyEnginePorts();
    const api = async (suffix, body) => {
      const url = new URL("/api/usage" + suffix, "http://localhost");
      const req = Object.assign(Readable.from(body ? [Buffer.from(JSON.stringify(body))] : []), { method: body ? "POST" : "GET" });
      let code = 0, data = null;
      await U.routeUsage(req, {
        writeHead(c) { code = c; },
        end(s) { data = JSON.parse(String(s || "{}")); },
      }, url, url.pathname);
      return { status: code, data };
    };
    const readJson = (f) => JSON.parse(fs.readFileSync(path.join(CFG.home, f), "utf8"));
    ${code}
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
    },
    encoding: "utf8",
    timeout: 30000,
  });
  return {
    rc: r.status,
    out: r.stdout.trim().split("\n").filter(Boolean).pop() || "",
    err: r.stderr,
  };
}

test("W1-06: 多后缀文件名（.pdf.bak / .png.bak / 末尾句点实文件）绝不误命中同目录同名媒体或图片", () => {
  const dir = path.join(ROOT, "media-refs");
  fs.mkdirSync(dir, { recursive: true });

  const secretPdf = path.join(dir, "secret.pdf");
  const secretBak = path.join(dir, "secret.pdf.bak");
  const photoPng = path.join(dir, "photo.png");
  const photoBak = path.join(dir, "photo.png.bak");
  const litPdf = path.join(dir, "literal.pdf");
  const litDot = path.join(dir, "literal.pdf.");
  const prosePdf = path.join(dir, "prose.pdf");
  const quotedPdf = path.join(dir, 'my "doc".pdf');

  fs.writeFileSync(secretPdf, "%PDF-1.4\n%%EOF\n");
  fs.writeFileSync(secretBak, "not a pdf backup");
  fs.writeFileSync(photoPng, Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 0]));
  fs.writeFileSync(photoBak, "not an image backup");
  fs.writeFileSync(litPdf, "%PDF-1.4\n%%EOF\n");
  fs.writeFileSync(litDot, "literal dot file");
  fs.writeFileSync(prosePdf, "%PDF-1.4\n%%EOF\n");
  fs.writeFileSync(quotedPdf, "%PDF-1.4\n%%EOF\n");

  assert.deepEqual(mediaRefs(`请看 @${secretBak}`), [], ".pdf.bak 绝不能匹配并泄露同目录 secret.pdf");
  assert.deepEqual(imageRefs(`请看 @${photoBak}`), [], ".png.bak 绝不能匹配并泄露同目录 photo.png");
  assert.deepEqual(mediaRefs(`请看 @${litDot}`), [], "真实存在的末尾句点文件 literal.pdf. 绝不能剥离成 literal.pdf");
  assert.deepEqual(mediaRefs(`Please inspect @${prosePdf}.`), [fs.realpathSync(prosePdf)], "英文句末句号仍可正常识别合法媒体");

  const escapedQuoted = `@"${quotedPdf.replace(/\\/g, "\\\\").replace(/"/g, '\\"')}"`;
  assert.deepEqual(extractAtPaths(escapedQuoted), [quotedPdf], "带转义双引号的 @\"...\" 完整反转义");
  assert.deepEqual(mediaRefs(escapedQuoted), [fs.realpathSync(quotedPdf)], "带转义引号的合法 PDF 可正常识别");
  assert.deepEqual(mediaRefs(`@"${secretBak}"`), [], "带引号的 .pdf.bak 同样必须拒绝");
});

test("W1-07 (B6-04): 清空用量 → 聊新回合 B → 两次历史补算，B 绝不重复记两次", () => {
  const sidA = crypto.randomUUID();
  const sidB = crypto.randomUUID();
  const tOld = "2026-12-06T10:00:00.000Z";
  const tClear = Date.parse("2026-12-08T00:00:00.000Z");
  const tNew = "2026-12-08T12:00:00.000Z";

  const r = runScenario((home) => {
    const qOld = String(Math.floor(Date.parse(tOld) / 900e3));
    const hOld = Math.floor(Date.parse(tOld) / 3600e3) * 3600e3;

    // 初始存在历史 A（sidA step 1: 100 in + 50 cache + 20 out = 170 total）
    fs.writeFileSync(path.join(home, "ccapp-usage.json"), JSON.stringify({
      v: 2, since: Date.parse("2026-12-05T00:00:00.000Z"), imported: Date.parse("2026-12-06T00:00:00.000Z"), off: false, hours: {},
      quarters: {
        [qOld]: { m: 1, t: 1, tl: 0, i: 150, o: 20, c: 50, s: [sidA], md: { "gemini-4-neon": 1 }, mt: { "gemini-4-neon": 170 }, st: { [sidA]: 170 } },
      },
    }));
    fs.writeFileSync(path.join(home, "ccapp-billing.json"), JSON.stringify({
      antigravity: { since: Date.parse("2026-12-05T00:00:00.000Z"), spends: [], spentOld: 0, tok: [[hOld, 100, 20, 50]], tokOld: { in: 0, out: 0, cache: 0 } },
    }));
    const pdir = path.join(home, ".claude", "projects", "-ws");
    fs.mkdirSync(pdir, { recursive: true });
    fs.writeFileSync(path.join(pdir, `${sidA}.jsonl`), JSON.stringify({
      type: "assistant", uuid: "a1", sessionId: sidA, timestamp: tOld,
      message: { id: "m1", role: "assistant", model: "gemini-4-neon", usage: { input_tokens: 100, cache_read_input_tokens: 50, output_tokens: 20 }, content: [] },
    }) + "\n");
    writeBrainTranscript(home, sidA, [
      { type: "USER_INPUT", step_index: 0, created_at: tOld, content: "old" },
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: tOld, model: "gemini-4-neon-high", input_tokens: 100, cache_read_tokens: 50, output_tokens: 20 },
    ]);
  }, `
    // 1. 清空用量
    await api("/clear", { all: true });
    // 强制把 clearedAt 设到 tClear（在 tOld 之后、tNew 之前），模拟现实时间推进
    const stAfterClear = A.getAgyUsageState();
    stAfterClear.clearedAt = ${tClear};

    // 2. 清空后在原会话 sidA 追加新回合 step 2（200+0+30=230），并在新会话 sidB 产生新回合 step 1（300+0+40=340）
    const tpA = path.join(CFG.home, ".gemini", "antigravity-cli", "brain", ${JSON.stringify(sidA)}, ".system_generated", "logs", "transcript.jsonl");
    fs.appendFileSync(tpA, JSON.stringify({
      type: "PLANNER_RESPONSE", step_index: 2, created_at: ${JSON.stringify(tNew)}, model: "gemini-4-neon-high",
      input_tokens: 200, cache_read_tokens: 0, output_tokens: 30,
    }) + "\\n");
    const dirB = path.join(CFG.home, ".gemini", "antigravity-cli", "brain", ${JSON.stringify(sidB)}, ".system_generated", "logs");
    fs.mkdirSync(dirB, { recursive: true });
    fs.writeFileSync(path.join(dirB, "transcript.jsonl"), JSON.stringify({
      type: "PLANNER_RESPONSE", step_index: 1, created_at: ${JSON.stringify(tNew)}, model: "gemini-4-hydrogen-high",
      input_tokens: 300, cache_read_tokens: 0, output_tokens: 40,
    }) + "\\n");

    const scan1 = await A.scanAgyBrain();
    // 3. 首次点击历史补算
    await api("/import", {});
    const u1 = readJson("ccapp-usage.json");
    const b1 = readJson("ccapp-billing.json");
    // 4. 第二次点击历史补算（必须完全幂等）
    await api("/import", {});
    const u2 = readJson("ccapp-usage.json");
    const b2 = readJson("ccapp-billing.json");
    console.log(JSON.stringify({ scan1, u1, b1, u2, b2 }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  const qOld = String(Math.floor(Date.parse(tOld) / 900e3));
  const qNew = String(Math.floor(Date.parse(tNew) / 900e3));
  const hOld = Math.floor(Date.parse(tOld) / 3600e3) * 3600e3;
  const hNew = Math.floor(Date.parse(tNew) / 3600e3) * 3600e3;

  assert.equal(j.scan1.addedUsageSteps, 2, "清空后实时扫描应仅入账 2 个新步骤");
  assert.equal(j.u1.quarters[qOld].st[sidA], 170, "清空前历史 A 恢复 170");
  assert.equal(j.u1.quarters[qNew].st[sidA], 230, "原会话清空后新回合 step 2 绝不得翻倍成 460");
  assert.equal(j.u1.quarters[qNew].st[sidB], 340, "新会话清空后新回合绝不得翻倍成 680");
  assert.deepEqual(j.b1.antigravity.tok, [
    [hOld, 100, 20, 50],
    [hNew, 500, 70, 0],
  ], "BILL 历史 A 与新回合 B 均严格计一次");
  assert.deepEqual(j.u2.quarters, j.u1.quarters, "第二次补算必须零增量");
  assert.deepEqual(j.b2.antigravity.tok, j.b1.antigravity.tok, "第二次补算 BILL 必须零增量");
});

test("W1-07 (B6-02 & B6-07): scanAgyBrain 永不抛同步异常且 importBrainHistory 同批重复 stepKey 仅入账一次", () => {
  const cidDup = crypto.randomUUID();
  const t = "2026-12-08T10:00:00.000Z";
  const r = runScenario((home) => {
    writeBrainTranscript(home, cidDup, [
      { type: "PLANNER_RESPONSE", step_index: 5, created_at: t, model: "gemini-4-neon-high", input_tokens: 100, cache_read_tokens: 20, output_tokens: 10 },
      { type: "PLANNER_RESPONSE", step_index: 5, created_at: t, model: "gemini-4-neon-high", input_tokens: 100, cache_read_tokens: 20, output_tokens: 10 },
    ]);
  }, `
    // B6-07: importBrainHistory 遇同批重复 step_index=5 只入账一次且返回精确 added=1
    const res = await A.importBrainHistory();
    A.flushAgyUsageState(true);
    const u = readJson("ccapp-usage.json");
    const b = readJson("ccapp-billing.json");

    // B6-02: scanAgyBrain 在已引导状态下对故障抛出必须返回 rejected Promise 而非同步 throw
    const origOpen = fs.openSync;
    const cidErr = ${JSON.stringify(crypto.randomUUID())};
    const errDir = path.join(CFG.home, ".gemini", "antigravity-cli", "brain", cidErr, ".system_generated", "logs");
    fs.mkdirSync(errDir, { recursive: true });
    const errFile = path.join(errDir, "transcript.jsonl");
    fs.writeFileSync(errFile, JSON.stringify({ type: "PLANNER_RESPONSE", step_index: 1, created_at: ${JSON.stringify(t)}, model: "gemini-4-neon", input_tokens: 10, cache_read_tokens: 0, output_tokens: 5 }) + "\\n");

    let syncThrew = false;
    let asyncRejected = false;
    fs.openSync = (p, ...rest) => {
      if (String(p) === errFile) {
        const err = new Error("simulated EACCES");
        err.code = "EACCES";
        throw err;
      }
      return origOpen(p, ...rest);
    };
    try {
      const p = A.scanAgyBrain({ focusConvs: [cidErr] });
      await p.catch(() => { asyncRejected = true; });
    } catch {
      syncThrew = true;
    } finally {
      fs.openSync = origOpen;
    }

    // ENOENT（轮换瞬间消失）应静默跳过并保留旧游标，不抛错且不阻断其他文件
    const cidOk = ${JSON.stringify(crypto.randomUUID())};
    const okDir = path.join(CFG.home, ".gemini", "antigravity-cli", "brain", cidOk, ".system_generated", "logs");
    fs.mkdirSync(okDir, { recursive: true });
    const okFile = path.join(okDir, "transcript.jsonl");
    fs.writeFileSync(okFile, JSON.stringify({ type: "PLANNER_RESPONSE", step_index: 1, created_at: ${JSON.stringify(t)}, model: "gemini-4-neon", input_tokens: 40, cache_read_tokens: 0, output_tokens: 10 }) + "\\n");
    fs.openSync = (p, ...rest) => {
      if (String(p) === errFile) {
        const err = new Error("gone");
        err.code = "ENOENT";
        throw err;
      }
      return origOpen(p, ...rest);
    };
    let enoentScan;
    try {
      enoentScan = await A.scanAgyBrain({ focusConvs: [cidErr, cidOk] });
    } finally {
      fs.openSync = origOpen;
    }
    const errOffsetAfterEnoent = A.getAgyUsageState().convs[cidErr]?.offset ?? -1;

    console.log(JSON.stringify({ res, u, b, syncThrew, asyncRejected, enoentScan, errOffsetAfterEnoent }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  const q = String(Math.floor(Date.parse(t) / 900e3));
  assert.equal(j.res.addedUsageSteps, 1, "同批重复 step_index=5 只能记入 usage 1 次");
  assert.equal(j.res.addedBillSteps, 1, "同批重复 step_index=5 只能记入 billing 1 次");
  assert.equal(j.u.quarters[q].st[cidDup], 130, "重复步骤只计 100+20+10=130，不翻倍成 260");
  assert.deepEqual(j.b.antigravity.tok[0].slice(1), [100, 10, 20], "billing 只计一次");
  assert.equal(j.syncThrew, false, "scanAgyBrain 绝不能同步抛出绕过 .catch()");
  assert.equal(j.asyncRejected, true, "非 ENOENT 错误必须以 rejected Promise 传播");
  assert.equal(j.enoentScan.addedUsageSteps, 1, "单文件 ENOENT 不得阻断同批其余会话入账");
  assert.equal(j.errOffsetAfterEnoent, 0, "ENOENT 文件游标必须保持 0 待下轮重试");
});

test.after(() => {
  fs.rmSync(ROOT, { recursive: true, force: true });
});
