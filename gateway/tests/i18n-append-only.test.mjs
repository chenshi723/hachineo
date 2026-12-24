// i18n 键表只许在末尾追加（v0.2.3）：lang-en.js 的第 n 个键 = 各语言 txt 的序号 n，
// 中间插一条或删一条，8 种语言 txt 后面几千行的序号就全部错位（译文张冠李戴，而且 diff 巨大没法审）。
// 和 git 里 HEAD 的那份比：HEAD 的键序列必须是现在键序列的前缀。没有 git / 不在仓库里就跳过。
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");
const REL = "gateway/web/lang-en.js";
const keysOf = (src) => [...src.matchAll(/^ {2}("(?:[^"\\]|\\.)*"):/gm)].map((m) => JSON.parse(m[1]));

test("lang-en.js 的键只在末尾追加，不在中间插入 / 删除 / 挪动", (t) => {
  let head;
  try { head = execFileSync("git", ["show", `HEAD:${REL}`], { cwd: ROOT, encoding: "utf8", maxBuffer: 64 << 20, stdio: ["ignore", "pipe", "ignore"] }); }
  catch { t.skip("没有 git 或不在仓库里"); return; }
  const before = keysOf(head), now = keysOf(fs.readFileSync(path.join(ROOT, REL), "utf8"));
  assert.ok(before.length > 100, "HEAD 的键表解析不出来");
  const at = before.findIndex((k, i) => now[i] !== k);
  assert.equal(at, -1, at < 0 ? "" : `第 ${at + 1} 个键变了：HEAD 是 ${JSON.stringify(before[at])}，现在是 ${JSON.stringify(now[at])}。新文案请加到 lang-en.js 末尾，各语言 txt 末尾按新序号追加`);
});

test("各语言 txt 的序号都落在键表范围内，且不重复", () => {
  const n = keysOf(fs.readFileSync(path.join(ROOT, REL), "utf8")).length;
  const dir = path.join(ROOT, "i18n");
  for (const f of fs.readdirSync(dir).filter((x) => /^lang-.+\.txt$/.test(x))) {
    const seen = new Set();
    for (const line of fs.readFileSync(path.join(dir, f), "utf8").split("\n")) {
      const m = /^(\d+)\t/.exec(line); if (!m) continue;
      const k = +m[1];
      assert.ok(k >= 1 && k <= n, `${f} 序号 ${k} 超出键表（共 ${n} 个键）`);
      assert.ok(!seen.has(k), `${f} 序号 ${k} 重复`);
      seen.add(k);
    }
  }
});
