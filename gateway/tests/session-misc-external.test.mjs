// 外部 / 无头会话（技能、脚本、终端里 claude -p）不藏，自动归进「杂项」；
// 网关自己开的、导入的都记过账，不归；用户移出过、改过名、置顶过的以用户为准。
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { Readable } from "node:stream";
import { PATHS } from "../gw/config.mjs";
import { listSessions, sessionMisc, PINS, NAMES, MISC, routeSessions } from "../gw/sessions.mjs";
import { noteManaged, managedSince } from "../gw/sessmanaged.mjs";

const dir = path.join(PATHS.projects, "zz-misc-external-test");
fs.mkdirSync(dir, { recursive: true });
const later = managedSince() + 60_000;   // 分界之后才出现的会话
const id = (n) => `00000000-0000-4000-9000-${String(n).padStart(12, "0")}`;

function write(n, text, entrypoint, at = later) {
  const sid = id(n), file = path.join(dir, sid + ".jsonl"), ts = new Date(at).toISOString();
  const lines = [
    { type: "user", sessionId: sid, uuid: sid + "-u", parentUuid: null, isSidechain: false, cwd: "/tmp",
      entrypoint, timestamp: ts, message: { role: "user", content: text } },
    { type: "assistant", sessionId: sid, uuid: sid + "-a", parentUuid: sid + "-u", isSidechain: false, cwd: "/tmp",
      entrypoint, timestamp: ts, message: { role: "assistant", content: [{ type: "text", text: "好" }] } },
  ];
  fs.writeFileSync(file, lines.map((x) => JSON.stringify(x)).join("\n") + "\n");
  return sid;
}
const row = (sid) => listSessions(500).find((x) => x.id === sid);

test("没记过账的 sdk-cli 会话：留在列表里，但归进杂项", () => {
  const sid = write(1, "技能子会话的提示词", "sdk-cli");
  const r = row(sid);
  assert.ok(r, "不藏：对话页的杂项组里要看得到、能清");
  assert.equal(r.misc, true);
});

test("网关开的会话（记过账）不归杂项", () => {
  const sid = write(2, "用户在应用里开的对话", "sdk-cli");
  noteManaged(sid);
  assert.equal(row(sid).misc, false);
});

test("交互式终端（entrypoint cli）和升级前的老会话不归杂项", () => {
  assert.equal(row(write(3, "终端里手开的", "cli")).misc, false);
  assert.equal(row(write(4, "升级前的老会话", "sdk-cli", managedSince() - 60_000)).misc, false);
});

test("用户移出过、改过名、置顶过的：以用户为准", () => {
  const a = write(5, "认错了，用户移出杂项", "sdk-cli");
  MISC[a] = false;
  assert.equal(row(a).misc, false);
  const b = write(6, "用户改过名", "sdk-cli");
  NAMES[b] = "我的对话";
  assert.equal(row(b).misc, false);
  const c = write(7, "用户置顶", "sdk-cli");
  PINS[c] = Date.now();
  assert.equal(row(c).misc, false);
  delete NAMES[b]; delete PINS[c]; delete MISC[a];
});

test("用户自己归入杂项的照旧算杂项，POST /api/session/:id/misc 可切换并写盘", async () => {
  const sid = write(8, "手动归入杂项", "cli");
  assert.equal(row(sid).misc, false);
  const call = async (body) => {
    const req = Readable.from([Buffer.from(JSON.stringify(body))]);
    req.method = "POST";
    const u = new URL(`http://x/api/session/${sid}/misc`);
    const res = { code: 0, body: null, writeHead(c) { this.code = c; }, end(b) { this.body = JSON.parse(String(b)); } };
    await routeSessions(req, res, u, u.pathname);
    return res;
  };
  const r1 = await call({ misc: true });
  assert.equal(r1.code, 200);
  assert.equal(r1.body.misc, true);
  assert.equal(row(sid).misc, true);
  assert.equal(sessionMisc(sid, { created: later, entrypoint: "cli" }), true);

  const r2 = await call({ misc: false });
  assert.equal(r2.code, 200);
  assert.equal(r2.body.misc, false);
  assert.equal(row(sid).misc, false);
  delete MISC[sid];
});
