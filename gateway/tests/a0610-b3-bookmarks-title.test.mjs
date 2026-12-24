// 0.6.10 车道 b3：书签列表的标题跟会话列表同一口径（用户改名/自动起名 > 第一句提问），以及按锚点+偏移跳转。
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG, PATHS } from "../gw/config.mjs";
import { NAMES } from "../gw/sessions.mjs";
import { bindBusQueuePort } from "../gw/bus.mjs";
import { routeNative } from "../gw/native.mjs";
bindBusQueuePort({ flushPending: () => {}, replayableRuns: () => [], snapshot: () => ({ runs: [], queue: [] }) });
import { findLineOffset } from "../gw/transcript.mjs";

const BM_FILE = path.join(CFG.home, "ccapp-bookmarks.json");
const DIR = path.join(PATHS.projects, "-b3-bm");
const RENAMED = crypto.randomUUID(), PLAIN = crypto.randomUUID();
const MARK_UUID = crypto.randomUUID();

function mkSession(sid, q, extra = []) {
  fs.mkdirSync(DIR, { recursive: true });
  const rows = [
    JSON.stringify({
      type: "user", sessionId: sid, uuid: crypto.randomUUID(), cwd: CFG.workspace,
      timestamp: new Date().toISOString(), message: { role: "user", content: q },
    }),
    ...extra.map((x) => JSON.stringify(x)),
  ];
  fs.writeFileSync(path.join(DIR, sid + ".jsonl"), rows.join("\n") + "\n");
}
mkSession(RENAMED, "第一句提问甲", [
  { type: "user", sessionId: RENAMED, uuid: MARK_UUID, cwd: CFG.workspace, timestamp: new Date().toISOString(), message: { role: "user", content: "锚点这一句" } },
]);
mkSession(PLAIN, "第一句提问丙");
fs.writeFileSync(BM_FILE, JSON.stringify([RENAMED, PLAIN].map((sid, i) => ({
  id: "b" + i, sid, uuid: crypto.randomUUID(), off: 0, para: 0, role: "user", excerpt: "", at: i,
}))));

process.env.CCAPP_TEST = "1";
const { routeBookmarks } = await import("../gw/bookmarks.mjs");

after(() => fs.rmSync(DIR, { recursive: true, force: true }));

const call = async (router, method, url) => {
  const u = new URL(url, "http://x"), res = { code: 0, body: null, writeHead(c) { this.code = c; }, end(b) { this.body = JSON.parse(b.toString()); } };
  await router({ method }, res, u, u.pathname);
  return res;
};

test("书签标题：改名/自动起名优先，没有时用第一句提问", async () => {
  NAMES[RENAMED] = "我改的名字";
  const r = await call(routeBookmarks, "GET", "/api/bookmarks");
  assert.equal(r.code, 200);
  const title = new Map(r.body.items.map((x) => [x.sid, x.title]));
  assert.equal(title.get(RENAMED), "我改的名字", "改名要盖过首问");
  assert.equal(title.get(PLAIN), "第一句提问丙", "没有时仍用首问");
  delete NAMES[RENAMED];
});

test("书签跳转：anchor + off 定位到目标消息，缺失返回 -1 且接口回落最新页", async () => {
  const f = path.join(DIR, RENAMED + ".jsonl");
  const off = fs.readFileSync(f, "utf8").indexOf("\n") + 1;
  const r = await call(routeNative, "GET", `/api/native/session/${RENAMED}?anchor=${MARK_UUID}&off=${off}`);
  assert.equal(r.code, 200);
  assert.equal(r.body.anchored, true);
  assert.ok(r.body.blocks.some((b) => b.msgId === "u:" + MARK_UUID));
  const missOff = await findLineOffset(f, "00000000-0000-0000-0000-000000000000");
  assert.equal(missOff, -1);
  const missRes = await call(routeNative, "GET", `/api/native/session/${RENAMED}?anchor=00000000-0000-0000-0000-000000000000`);
  assert.equal(missRes.code, 200);
  assert.ok(!missRes.body.anchored, "锚点缺失时应平滑回落到常规页（anchored 不为 true）");
});
