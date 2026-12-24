// 子代理联络簿（gw/agents.mjs，ACP 落盘路径与私有目录隔离）
import "../gw/config.mjs";   // 放最前：没走 scripts/test.mjs（没有临时 home）就在这里拦下，下面一行都不跑
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { acpAgentDone, acpAgentMsg, acpAgentMsgOk, acpAgentResume, acpAgentSpawn, agentsDir, onShared, readAgentIndex } from "../gw/agents.mjs";

test("ACP 子代理联络簿：派出、长消息外置、恢复与汇报落盘（含 report.prev.md）", () => {
  const cwd = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "ag-"));
  const sid = "4a591756-e2e7";
  try {
    const spDir = acpAgentSpawn(cwd, sid, { id: "ag-alpha", name: "alpha", prompt: "你的名字是 alpha" });
    assert.ok(spDir && fs.readFileSync(path.join(spDir, "brief.md"), "utf8").includes("你的名字是 alpha"));
    assert.ok(fs.existsSync(path.join(cwd, ".cccodroid", ".gitignore")));

    const long = "x".repeat(400);
    const mf = acpAgentMsg(cwd, sid, { mid: "m1", from: "main", to: "ag-alpha", why: "补充任务", body: long });
    assert.ok(mf && fs.readFileSync(mf, "utf8").includes(long));
    acpAgentMsgOk(cwd, sid, { mid: "m1", ok: true });

    const r1 = acpAgentDone(cwd, sid, { id: "ag-alpha", dir: spDir, name: "alpha", status: "done", why: "第一轮完成", report: "第一份汇报" });
    assert.ok(r1 && fs.readFileSync(r1, "utf8").includes("第一份汇报"));

    acpAgentResume(cwd, sid, { id: "ag-alpha" });
    const r2 = acpAgentDone(cwd, sid, { id: "ag-alpha", dir: spDir, name: "alpha", status: "done", why: "第二轮完成", report: "第二份汇报" });
    assert.ok(r2 && fs.readFileSync(r2, "utf8").includes("第二份汇报"));
    assert.ok(fs.existsSync(path.join(spDir, "report.prev.md")));

    const idx = readAgentIndex(cwd, sid);
    assert.deepEqual(idx.map((x) => x.k), ["spawn", "msg", "msg_ok", "done", "resume", "done"]);
  } finally {
    fs.rmSync(cwd, { recursive: true, force: true });
  }
});

test("共享存储上的项目：联络簿改放 home 私有目录", () => {
  assert.equal(onShared("/sdcard/proj"), true);
  assert.equal(onShared("/storage/emulated/0/proj"), true);
  assert.equal(onShared(process.env.CCAPP_TMP), false);
  assert.ok(agentsDir("/sdcard/proj", "abcdef0123").startsWith(path.join(process.env.CCAPP_HOME, ".cccodroid", "agents") + path.sep));
  assert.ok(agentsDir("/sdcard/proj", "abcdef0123").endsWith(path.sep + "abcdef01"));
  assert.equal(agentsDir("/data/x/proj", "abcdef0123"), path.join("/data/x/proj", ".cccodroid", "agents", "abcdef01"));
});
