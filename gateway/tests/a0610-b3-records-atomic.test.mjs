// 0.6.10 车道 b3：组件记录原子写、读不出来时区分「没有」和「坏了」（195-Z.10 / 195-Z.11）
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { COMP_DIR, compRecord, _compForTest } from "../gw/components.mjs";

const { compWriteRecord, compRecordInfo, compRecFile } = _compForTest;
const rec = (id) => path.join(COMP_DIR, id + ".json");
const COMP_IDS = ["b3-miss", "b3-bad", "b3-atomic", "b3-fail", "b3-big"];

after(() => {
  for (const id of COMP_IDS) fs.rmSync(rec(id), { recursive: true, force: true });
});

test("compRecordInfo：没有记录是 missing，坏记录是 bad，坏文件原地保留", () => {
  fs.mkdirSync(COMP_DIR, { recursive: true });
  assert.deepEqual(compRecordInfo("b3-miss"), { rec: null, missing: true, bad: false });
  const f = compRecFile("b3-bad");
  fs.writeFileSync(f, "{坏了");
  const info = compRecordInfo("b3-bad");
  assert.equal(info.missing, false);
  assert.equal(info.bad, true, "坏记录要认成 bad，不能当成没有");
  assert.equal(info.rec, null);
  // 不能用 loadState 那样把坏文件改名：改完下次列表按 <id>.json 就找不到这个组件了（Z.11 的老毛病）
  assert.ok(fs.existsSync(f), "坏记录要留在原地，组件才不会被当成没装");
  fs.writeFileSync(f, JSON.stringify({ id: "b3-bad", state: "ok" }));
  assert.equal(compRecord("b3-bad").state, "ok");
});

test("compWriteRecord：原子写成功可读回；写失败返回 false，不动旧记录、不留临时文件", () => {
  fs.mkdirSync(COMP_DIR, { recursive: true });
  assert.equal(compWriteRecord("b3-atomic", { id: "b3-atomic", state: "installing", files: ["bin/x"] }), true);
  assert.deepEqual(compRecord("b3-atomic"), { id: "b3-atomic", state: "installing", files: ["bin/x"] });
  // 用一个非空目录占住记录路径：最后换名那步必失败（root / 非 root 都成立），不用改目录权限
  const blocker = rec("b3-fail");
  fs.mkdirSync(blocker, { recursive: true });
  fs.writeFileSync(path.join(blocker, "x"), "占位");
  assert.equal(compWriteRecord("b3-fail", { id: "b3-fail" }), false, "写不进去要如实返回 false");
  assert.ok(!fs.readdirSync(COMP_DIR).some((n) => n.includes(".tmp-")), "失败要把临时文件清掉");
});

test("compRecordInfo：共享清单大的记录（>1MB，melt 实测 1.1MB）要能读出来", () => {
  fs.mkdirSync(COMP_DIR, { recursive: true });
  // 19k 条共享路径，模拟 melt 的 x11 闭包（2026-11-16 真机验证：记录 1,096,028 字节，超 1MB 默认上限被判坏）
  const shared = [];
  for (let i = 0; i < 19000; i++) shared.push(`share/cccodroid/base/file-${String(i).padStart(5, "0")}-with-a-long-ish-name.txt`);
  assert.equal(compWriteRecord("b3-big", { id: "b3-big", state: "ok", shared }), true);
  assert.ok(fs.statSync(rec("b3-big")).size > 1 << 20, "测试前提：记录确实超过 1 MB");
  const info = compRecordInfo("b3-big");
  assert.equal(info.bad, false, "超过 1 MB 不能判坏");
  assert.equal(info.rec.state, "ok");
  assert.equal(info.rec.shared.length, 19000);
});
