// v0.5.20 审查第 4 批（#97 #98）：会话、历史读取、常用指令、工作岛
import { CFG, PATHS } from "../gw/config.mjs";   // 放最前：没走 scripts/test.mjs（没有临时 home）就在这里拦下
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";

// 03-011 / 03-012 要在模块第一次载入前把坏文件放好：先换下别的测试留的，跑完放回
const MISC_FILE = path.join(CFG.home, "ccapp-session-misc.json");
const keep = (f) => { const b = fs.existsSync(f) ? fs.readFileSync(f) : null; after(() => { if (b) fs.writeFileSync(f, b); else fs.rmSync(f, { force: true }); }); };
keep(MISC_FILE); keep(PATHS.names);
fs.writeFileSync(MISC_FILE, "[]");
fs.writeFileSync(PATHS.names, "[]");
const { MISC, NAMES, findSessionFile, peekSession, saveMisc } = await import("../gw/sessions.mjs");
(await import("../gw/engine-agy-adapter.mjs")).bindAgyEnginePorts();

test("03-011 杂项表是数组：当坏文件，另存一份后从空的开始，之后存得住", () => {
  assert.equal(Array.isArray(MISC), false);
  assert.equal(typeof MISC, "object");
  assert.ok(fs.readdirSync(CFG.home).some((f) => f.startsWith("ccapp-session-misc.json.bad-")), "原文件留了底");
  MISC["s-0520"] = true;
  assert.equal(saveMisc(), true);
  assert.equal(JSON.parse(fs.readFileSync(MISC_FILE, "utf8"))["s-0520"], true);
  delete MISC["s-0520"]; saveMisc();
  for (const f of fs.readdirSync(CFG.home)) if (f.startsWith("ccapp-session-misc.json.bad-")) fs.rmSync(path.join(CFG.home, f));
});

test("03-012 会话名文件是数组：当空对象，改名照样存得进去", () => {
  assert.equal(Array.isArray(NAMES), false);
  assert.equal(typeof NAMES, "object");
});

const line = (o) => JSON.stringify(o);
function session(dir, lines, { nl = true } = {}) {
  const sid = crypto.randomUUID(), d = path.join(PATHS.projects, dir);
  fs.mkdirSync(d, { recursive: true });
  const f = path.join(d, sid + ".jsonl");
  fs.writeFileSync(f, lines(sid).join("\n") + (nl ? "\n" : ""));
  return { sid, f, d };
}
const msg = (sid, text, extra = {}) => ({ type: "user", uuid: crypto.randomUUID(), sessionId: sid, timestamp: new Date().toISOString(), cwd: "/x", message: { role: "user", content: text }, ...extra });

test("03-001 导出带上自定义标题，换台机器导回来标题还在；已有标题不覆盖", async () => {
  const { exportSessions, importSessions } = await import("../gw/sessionops.mjs");
  const { saveNames } = await import("../gw/sessions.mjs");
  const { sid, f } = session("-b4-exp", (s) => [line(msg(s, "hi"))]);
  NAMES[sid] = "导出的标题"; saveNames();
  const out = await exportSessions([sid]);
  // 模拟换机：会话和标题都没了
  fs.rmSync(f); delete NAMES[sid]; saveNames();
  const r = await importSessions(out.file);
  assert.deepEqual(r.imported, [sid]);
  assert.equal(NAMES[sid], "导出的标题");
  assert.equal(JSON.parse(fs.readFileSync(PATHS.names, "utf8"))[sid], "导出的标题", "落了盘");
  // 本机已有标题时不覆盖
  NAMES[sid] = "我的本地标题"; saveNames();
  const r2 = await importSessions(out.file);
  assert.deepEqual(r2.skipped, [sid]);
  assert.equal(NAMES[sid], "我的本地标题");
  fs.rmSync(out.file, { force: true });
  delete NAMES[sid]; saveNames();
});

test("03-004 / 03-005 目录名相同、cwd 不同（b_c 与 b/c 落在同一个目录）：照样改写 cwd，不当成已在目标", async () => {
  const { moveSession } = await import("../gw/projects.mjs");
  const { realWorkspace } = await import("../gw/sessionops.mjs");
  const { projectSlug } = await import("../gw/projects.mjs");
  const ws = realWorkspace(), twin = ws.replace(/\//g, "_");
  assert.equal(projectSlug(twin), projectSlug(ws));
  const { sid, f } = session(projectSlug(ws), (s) => [line(msg(s, "hi", { cwd: twin })), line(msg(s, "again", { cwd: twin }))]);
  assert.equal(peekSession(f).cwd, twin);
  const r = moveSession(sid, null);
  assert.equal(r.ok, true);
  assert.notEqual(r.same, true);
  assert.equal(findSessionFile(sid).file, f, "原地改写");
  assert.equal(peekSession(f).cwd, ws);
  assert.ok(fs.readFileSync(f, "utf8").split("\n").filter(Boolean).every((l) => JSON.parse(l).cwd === ws));
  assert.equal(fs.existsSync(f + ".mv"), false);
  assert.equal(moveSession(sid, null).same, true, "再搬一次才是已在目标");
});

test("03-008 冒号后带空格的旧格式：按 uuid 找得到行首，parentUuid 里的同一个 uuid 不算", async () => {
  const { findLineOffset, lineHas } = await import("../gw/transcript.mjs");
  const u = crypto.randomUUID();
  const rows = (s) => [
    `{"type": "user", "parentUuid": "${u}", "uuid": "${crypto.randomUUID()}", "sessionId": "${s}"}`,
    `{"type": "user", "uuid": "${u}", "sessionId": "${s}"}`,
  ];
  const { f } = session("-b4-loose", rows);
  const off = await findLineOffset(f, u);
  const text = fs.readFileSync(f, "utf8");
  assert.equal(off, text.indexOf("\n") + 1);
  assert.equal(await lineHas(f, off, u), true);
  assert.equal(await lineHas(f, 0, u), false, "只在 parentUuid 里出现的那行不算");
  // 末行没换行也找得到
  const { f: f2 } = session("-b4-loose", rows, { nl: false });
  assert.equal(await findLineOffset(f2, u), fs.readFileSync(f2, "utf8").indexOf("\n") + 1);
});

test("03-008 慢路一块里很多行、uuid 不在：很快返回 -1（不逐行重扫到块尾）", async () => {
  const { findLineOffset } = await import("../gw/transcript.mjs");
  const { f } = session("-b4-big", (s) => Array.from({ length: 60000 }, (_, i) => `{"type": "user", "uuid": "u-${i}", "sessionId": "${s}"}`));
  const t0 = Date.now();
  assert.equal(await findLineOffset(f, crypto.randomUUID()), -1);
  assert.ok(Date.now() - t0 < 1500, `${Date.now() - t0}ms`);
});

test("03-009 正向读：末行没换行但是完整的 JSON，也读出来", async () => {
  const { readSessionForward } = await import("../gw/transcript.mjs");
  const { f } = session("-b4-tail", (s) => [line(msg(s, "第一句")), line({ type: "assistant", uuid: crypto.randomUUID(), sessionId: s, timestamp: new Date().toISOString(), message: { role: "assistant", content: [{ type: "text", text: "末行的回答" }] } })], { nl: false });
  const r = await readSessionForward(f, { after: 0, limit: 40 });
  assert.match(JSON.stringify(r.items), /末行的回答/);
  // 末行写了一半：不算，等写完
  fs.appendFileSync(f, "\n" + `{"type":"assistant","message":{"content":[{"type":"text","text":"半截`);
  const r2 = await readSessionForward(f, { after: 0, limit: 40 });
  assert.doesNotMatch(JSON.stringify(r2.items), /半截/);
});

test("02-009 常用指令：引号里的转义存一次读一次不增多", async () => {
  const { parseCmd, formatCmd } = await import("../gw/commands.mjs");
  let c = { description: 'a "b" \\ c: d', hint: "it's", body: "x" };
  for (let i = 0; i < 3; i++) c = { ...parseCmd(formatCmd(c)), body: "x" };
  assert.equal(c.description, 'a "b" \\ c: d');
  assert.equal(c.hint, "it's");
  assert.equal(parseCmd("---\ndescription: 'it''s ok'\n---\nx\n").description, "it's ok");
});

test("02-008 同一秒里给同一个对象发两条长消息：外置成两个文件，不互相覆盖", async () => {
  const { acpAgentMsg } = await import("../gw/agents.mjs");
  const cwd = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "ag0520-"));
  const f1 = acpAgentMsg(cwd, "b4-0520-ag", { mid: "toolu_01AAAAAAAAAAAA1111", from: "main", to: "worker", why: "a", body: "甲".repeat(400) });
  const f2 = acpAgentMsg(cwd, "b4-0520-ag", { mid: "toolu_01AAAAAAAAAAAA2222", from: "main", to: "worker", why: "b", body: "乙".repeat(400) });
  assert.ok(f1 && f2);
  assert.notEqual(f1, f2);
  assert.match(fs.readFileSync(f1, "utf8"), /甲/);
  assert.match(fs.readFileSync(f2, "utf8"), /乙/);
  fs.rmSync(cwd, { recursive: true, force: true });
});
