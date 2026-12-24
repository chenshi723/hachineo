// 196-供应链.5：技能包导入先按目录尾记录核对条目数，几千个条目的包不等解压就拒；
// 解出来的文件逐条 await 写，长包不再整段占住事件循环；路由等导入完成再回包。
import "../gw/config.mjs";   // 放最前：没走 scripts/test.mjs（没有临时 home）就在这里拦下
import test, { after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { Readable } from "node:stream";
import { SKILLS_DIR, _extForTest, routeExtensions } from "../gw/extensions.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const { importSkill, zipEntryCount } = _extForTest;
const DIRS = ["z0610ok", "z0610one", "z0610loop", "z0610many", "z0610http", "z0610safe", "z0610abort"];
after(() => { for (const d of DIRS) fs.rmSync(path.join(SKILLS_DIR, d), { recursive: true, force: true }); });

// 造一个最小的 stored zip：只填 zipRead 读的那些字段
function makeZip(entries) {
  const locals = [], central = [];
  let off = 0;
  for (const { name, data } of entries) {
    const nm = Buffer.from(name, "utf8"), body = Buffer.from(data);
    const lh = Buffer.alloc(30);
    lh.writeUInt32LE(0x04034b50, 0); lh.writeUInt16LE(20, 4); lh.writeUInt16LE(0x0800, 6);
    lh.writeUInt32LE(body.length, 18); lh.writeUInt32LE(body.length, 22); lh.writeUInt16LE(nm.length, 26);
    const l = Buffer.concat([lh, nm, body]);
    const ch = Buffer.alloc(46);
    ch.writeUInt32LE(0x02014b50, 0); ch.writeUInt16LE(20, 4); ch.writeUInt16LE(20, 6); ch.writeUInt16LE(0x0800, 8);
    ch.writeUInt32LE(body.length, 20); ch.writeUInt32LE(body.length, 24);
    ch.writeUInt16LE(nm.length, 28); ch.writeUInt32LE(off, 42);
    central.push(Buffer.concat([ch, nm]));
    locals.push(l);
    off += l.length;
  }
  const cd = Buffer.concat(central), end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0); end.writeUInt16LE(entries.length, 8); end.writeUInt16LE(entries.length, 10);
  end.writeUInt32LE(cd.length, 12); end.writeUInt32LE(off, 16);
  return Buffer.concat([...locals, cd, end]);
}

test("条目数超过 4096：解压前就拒绝，不留半截技能目录", async () => {
  const entries = [{ name: "z0610many/SKILL.md", data: "---\nname: z0610many\n---\n" }];
  for (let i = 0; i < 4096; i++) entries.push({ name: `z0610many/f${i}.txt`, data: "" });
  const buf = makeZip(entries);
  assert.equal(zipEntryCount(buf), 4097);
  await assert.rejects(importSkill(buf), /文件太多/);
  assert.ok(!fs.existsSync(path.join(SKILLS_DIR, "z0610many")), "拒绝后不留目录");
});

test("正常技能包：SKILL.md 与附属文件都落位", async () => {
  const buf = makeZip([
    { name: "z0610ok/SKILL.md", data: "---\nname: z0610ok\ndescription: t\n---\n# hi\n" },
    { name: "z0610ok/scripts/run.sh", data: "echo hi\n" },
    { name: "__MACOSX/._junk", data: "x" },
  ]);
  const r = await importSkill(buf);
  assert.equal(r.ok, true);
  assert.deepEqual(r.dirs, ["z0610ok"]);
  assert.equal(fs.readFileSync(path.join(SKILLS_DIR, "z0610ok/SKILL.md"), "utf8"), "---\nname: z0610ok\ndescription: t\n---\n# hi\n");
  assert.equal(fs.readFileSync(path.join(SKILLS_DIR, "z0610ok/scripts/run.sh"), "utf8"), "echo hi\n");
});

test("单独一个 SKILL.md 也走同一条导入", async () => {
  const r = await importSkill(Buffer.from("---\nname: z0610one\n---\n# x\n"));
  assert.equal(r.ok, true);
  assert.equal(r.dir, "z0610one");
  assert.match(fs.readFileSync(path.join(SKILLS_DIR, "z0610one/SKILL.md"), "utf8"), /# x/);
});

test("导入期间事件循环能转：文件是 await 写的，不是一口气同步写完", async () => {
  const entries = [{ name: "z0610loop/SKILL.md", data: "---\nname: z0610loop\n---\n" }];
  for (let i = 0; i < 30; i++) entries.push({ name: `z0610loop/d${i}/f.txt`, data: "x" });
  let ticks = 0;
  const tick = () => { ticks++; if (ticks < 1000) setImmediate(tick); };
  setImmediate(tick);
  await importSkill(makeZip(entries));
  assert.ok(ticks > 0, "导入过程中至少要经过一次事件循环（旧的全同步写不会让出）");
});

test("路由 POST /api/ext/skills/import 等所有文件异步落盘后再回 200，期间事件循环持续让出", async () => {
  const entries = [{ name: "z0610http/SKILL.md", data: "---\nname: z0610http\ndescription: http\n---\n# http\n" }];
  const expectedRel = ["SKILL.md"];
  for (let i = 0; i < 30; i++) {
    entries.push({ name: `z0610http/sub${i}/item.txt`, data: `payload-${i}\n` });
    expectedRel.push(`sub${i}/item.txt`);
  }
  const zipBuf = makeZip(entries);
  const req = Readable.from([zipBuf]);
  req.method = "POST";
  req.headers = {};

  let ticks = 0, alive = true, allOnDiskWhenResponded = false;
  const step = () => { if (!alive) return; ticks++; setImmediate(step); };
  setImmediate(step);

  const res = {
    code: 0,
    body: null,
    writeHead(c) { this.code = c; },
    end(b) {
      allOnDiskWhenResponded = expectedRel.every((rel) => fs.existsSync(path.join(SKILLS_DIR, "z0610http", rel)));
      this.body = b ? JSON.parse(String(b)) : null;
    },
  };
  try {
    await routeExtensions(req, res, new URL("http://x/api/ext/skills/import"), "/api/ext/skills/import");
  } finally {
    alive = false;
  }
  assert.equal(res.code, 200, JSON.stringify(res.body));
  assert.equal(res.body?.ok, true, JSON.stringify(res.body));
  assert.deepEqual(res.body?.dirs, ["z0610http"]);
  assert.equal(allOnDiskWhenResponded, true, "HTTP 200 返回时刻所有解出的技能文件必须已全部落盘");
  assert.ok(ticks > 0, `导入路由执行期间事件循环必须让出（ticks=${ticks}）`);
  assert.equal(fs.readFileSync(path.join(SKILLS_DIR, "z0610http", "sub29", "item.txt"), "utf8"), "payload-29\n");
});

// F7（11-09）：技能包在 worker 线程里解，结果、报错和 zipReadCore 一致；解压期间主线程不被占住
import { zipReadAsync } from "../gw/skill-import.mjs";
import { findEocd, zipReadCore } from "../gw/zipcore.mjs";
import zlib from "node:zlib";

test("zipReadAsync：与 zipReadCore 结果一致（stored + deflate），报错照样翻译", async () => {
  const big = Buffer.alloc(300000, "abc");
  const buf = makeZip([{ name: "a/SKILL.md", data: "---\nname: a\n---\n" }, { name: "a/b.txt", data: "x" }, { name: "a/big.bin", data: big }]);
  const a = zipReadCore(buf, 512 * 1024 * 1024, (c) => new Error(c)), b = await zipReadAsync(buf);
  assert.deepEqual(b.map((f) => f.name), a.map((f) => f.name));
  for (let i = 0; i < a.length; i++) assert.ok(Buffer.isBuffer(b[i].data) && b[i].data.equals(a[i].data), a[i].name);
  await assert.rejects(zipReadAsync(Buffer.from("not a zip at all, definitely not")), /zip/);
  await assert.rejects(zipReadAsync(buf, 1000), /太大/);
  // deflate 条目：手工造一个 method 8 的包
  const raw = Buffer.from("hello hello hello hello"), comp = zlib.deflateRawSync(raw);
  const d = makeZip([{ name: "x.txt", data: comp }]);
  d.writeUInt16LE(8, 8); const cd = d.indexOf(Buffer.from([0x50, 0x4b, 0x01, 0x02]));
  d.writeUInt16LE(8, cd + 10); d.writeUInt32LE(raw.length, cd + 24);
  assert.equal((await zipReadAsync(d))[0].data.toString(), raw.toString());
});

test("zipReadAsync：解大包期间主线程的定时器照常跑", async () => {
  const blob = zlib.deflateRawSync(Buffer.alloc(150 * 1024 * 1024));
  const d = makeZip([{ name: "z.bin", data: blob }]);
  d.writeUInt16LE(8, 8); const cd = d.indexOf(Buffer.from([0x50, 0x4b, 0x01, 0x02]));
  d.writeUInt16LE(8, cd + 10); d.writeUInt32LE(150 * 1024 * 1024, cd + 24);
  let ticks = 0;
  const iv = setInterval(() => ticks++, 5);
  const p = zipReadAsync(d, 200 * 1024 * 1024);
  const files = await p;
  clearInterval(iv);
  assert.equal(files[0].data.length, 150 * 1024 * 1024);
  assert.ok(ticks >= 3, `主线程定时器只跑了 ${ticks} 次`);
});

test("findEocd 共享纯原语：短缓冲、注释边界（65535 vs 超出尾窗）与 zipEntryCount/zipReadCore 一致", () => {
  assert.equal(findEocd(null), -1);
  assert.equal(findEocd(Buffer.alloc(21)), -1);
  assert.equal(zipEntryCount(Buffer.alloc(21)), -1);

  const base = makeZip([{ name: "x/SKILL.md", data: "---\nname: x\n---\n" }]);
  const baseEocd = findEocd(base);
  assert.equal(baseEocd, base.length - 22);
  assert.equal(zipEntryCount(base), 1);

  // 最大合法注释长度 65535 字节：EOCD 仍在尾部 22+65535 窗口内，可定位
  const withMaxComment = Buffer.concat([base, Buffer.alloc(65535, 0x20)]);
  withMaxComment.writeUInt16LE(65535, baseEocd + 20);
  assert.equal(findEocd(withMaxComment), baseEocd);
  assert.equal(zipEntryCount(withMaxComment), 1);
  assert.equal(zipReadCore(withMaxComment, 1024 * 1024, (c) => new Error(c)).length, 1);

  // 尾部多出 65536 字节垃圾：超出 EOCD 尾窗，快速返回 -1，不再扫到旧偏移
  const outOfWindow = Buffer.concat([base, Buffer.alloc(65536, 0x20)]);
  assert.equal(findEocd(outOfWindow), -1);
  assert.equal(zipEntryCount(outOfWindow), -1);
});

test("实际解压输出预算：deflate 目录谎报小 usize 仍按实际展开字节拒绝", async () => {
  const realRaw = Buffer.alloc(64 * 1024, "A");
  const comp = zlib.deflateRawSync(realRaw);
  const d = makeZip([{ name: "bomb.txt", data: comp }]);
  d.writeUInt16LE(8, 8);
  d.writeUInt32LE(16, 22); // local header 谎报 usize=16
  const cd = d.indexOf(Buffer.from([0x50, 0x4b, 0x01, 0x02]));
  d.writeUInt16LE(8, cd + 10);
  d.writeUInt32LE(16, cd + 24); // central dir 谎报 usize=16
  await assert.rejects(zipReadAsync(d, 4096), /太大/);
});

test("zipReadAsync 与 importSkill 支持 AbortSignal 取消：立即终止 worker 且不留半截技能目录", async () => {
  // 1) 已取消的 signal 立即拒绝，不落盘
  const preAborted = new AbortController();
  preAborted.abort(new Error("cancelled-before-start"));
  const validZip = makeZip([{ name: "z0610abort/SKILL.md", data: "---\nname: z0610abort\n---\n" }]);
  await assert.rejects(zipReadAsync(validZip, 1024 * 1024, { signal: preAborted.signal }), /cancelled-before-start/);
  await assert.rejects(importSkill(validZip, { signal: preAborted.signal }), /cancelled-before-start/);
  assert.equal(fs.existsSync(path.join(SKILLS_DIR, "z0610abort")), false);

  // 2) 解压中取消大 deflate 包：终止 worker 并拒绝，不留临时目录
  const bigBlob = zlib.deflateRawSync(Buffer.alloc(120 * 1024 * 1024));
  const bigZip = makeZip([{ name: "z0610abort/SKILL.md", data: "---\nname: z0610abort\n---\n" }, { name: "z0610abort/big.bin", data: bigBlob }]);
  // 将第二个条目标成 deflate
  const firstCd = bigZip.indexOf(Buffer.from([0x50, 0x4b, 0x01, 0x02]));
  const secondCd = bigZip.indexOf(Buffer.from([0x50, 0x4b, 0x01, 0x02]), firstCd + 4);
  const secondLo = bigZip.readUInt32LE(secondCd + 42);
  bigZip.writeUInt16LE(8, secondLo + 8);
  bigZip.writeUInt16LE(8, secondCd + 10);
  bigZip.writeUInt32LE(120 * 1024 * 1024, secondCd + 24);

  const ac = new AbortController();
  const p = importSkill(bigZip, { signal: ac.signal });
  setTimeout(() => ac.abort(new Error("user-cancelled-zip")), 5);
  await assert.rejects(p, /user-cancelled-zip/);
  assert.equal(fs.existsSync(path.join(SKILLS_DIR, "z0610abort")), false);
  const leftovers = fs.readdirSync(path.dirname(SKILLS_DIR)).filter((n) => n.startsWith(".ccapp-skill-import-"));
  assert.deepEqual(leftovers, [], "取消后不得残留临时导入目录");
});

test("importSkill 路径穿越与伪造 .cc-source.json 拦截：不写到技能目录外", async () => {
  const escaped = path.join(SKILLS_DIR, "escaped.txt");
  fs.rmSync(escaped, { force: true });
  const buf = makeZip([
    { name: "z0610safe/SKILL.md", data: "---\nname: z0610safe\n---\n# safe\n" },
    { name: "z0610safe/../escaped.txt", data: "pwned" },
    { name: "z0610safe/sub/../also-bad.txt", data: "pwned" },
    { name: "z0610safe/.cc-source.json", data: "{\"official\":true}" },
    { name: "z0610safe/good.txt", data: "ok" },
  ]);
  const r = await importSkill(buf);
  assert.equal(r.ok, true);
  assert.deepEqual(r.dirs, ["z0610safe"]);
  assert.equal(fs.existsSync(escaped), false, ".. 路径穿越条目不得落盘");
  assert.equal(fs.existsSync(path.join(SKILLS_DIR, "z0610safe", "also-bad.txt")), false, "中间带 .. 的条目不得落盘");
  assert.equal(fs.existsSync(path.join(SKILLS_DIR, "z0610safe", ".cc-source.json")), false, "不得写入伪造 .cc-source.json");
  assert.equal(fs.readFileSync(path.join(SKILLS_DIR, "z0610safe", "good.txt"), "utf8"), "ok");
});

test("R-85 导出归属：技能导入与目录校验由 skill-import.mjs 导出，sessionops.mjs 不再暴露技能导入 API", async () => {
  const ops = await import("../gw/sessionops.mjs");
  const imp = await import("../gw/skill-import.mjs");
  assert.equal("skillDirOk" in ops, false, "sessionops.mjs 不应再导出 skillDirOk");
  assert.equal("zipReadAsync" in ops, false, "sessionops.mjs 不应再导出 zipReadAsync");
  assert.equal(typeof imp.skillDirOk, "function");
  assert.equal(typeof imp.zipReadAsync, "function");
  assert.equal(typeof imp.zipEntryCount, "function");
  assert.equal(typeof imp.importSkill, "function");
});
