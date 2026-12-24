// F-3：tasksOf 会话任务清单目录读取与目录穿越防护（/goal 已下线，保留 tasksOf）。
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { CFG } from "../gw/config.mjs";
import { tasksOf } from "../gw/tasks.mjs";

const dir = path.join(CFG.home, ".claude", "tasks", "agy-sess-001");
after(() => fs.rmSync(dir, { recursive: true, force: true }));

test("F-3 tasksOf('agy-sess-001') 读到清单；'../' 被拒", () => {
  fs.mkdirSync(dir, { recursive: true });
  fs.writeFileSync(path.join(dir, "1.json"), JSON.stringify({ id: "1", subject: "做 A", status: "pending" }));
  fs.writeFileSync(path.join(dir, "2.json"), JSON.stringify({ id: "2", subject: "做 B", status: "in_progress" }));
  const list = tasksOf("agy-sess-001");
  assert.ok(Array.isArray(list) && list.length === 2, "应读到 2 条，实际：" + JSON.stringify(list));
  assert.equal(list[0].subject, "做 A");
  assert.equal(tasksOf("../x"), null);
  assert.equal(tasksOf(""), null);
});
