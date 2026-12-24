// rem/review-fixes：审查新漏报（rem-review-report.md 条件 3）——Share.java 诊断包残留。
// 诊断包文件名用户在系统分享面板/文件管理里可见，包内 diagnostics.txt 首行用户发给维护者时可见。
// 只断言诊断包相关 4 行；~/.cccodroid-env.json（:270/:272）是真实磁盘路径，不在本次范围。
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
const read = (p) => fs.readFileSync(path.join(ROOT, p), "utf8");

test("rem/review-fixes Share.java 诊断包文件名与包内首行写 HachiNeo，旧前缀清干净", () => {
  const s = read("android/java/ha/chi/neo/Share.java");
  const helper = read("android/java/ha/chi/neo/ShareCodexHelper.java");
  const meta = read("android/java/ha/chi/neo/EngineMeta.java");
  // 诊断包文件名（双引擎由 ShareCodexHelper.logZipPrefix() 动态生成 hachineo-logs- / codnexture-logs-）
  assert.match(s, /ShareCodexHelper\.logZipPrefix\(\)\s*\+\s*stamp\s*\+\s*"\.zip"/);
  assert.match(helper, /\(codex\s*\?\s*"codnexture"\s*:\s*"hachineo"\)\s*\+\s*"-logs-"/);
  assert.doesNotMatch(s, /cccodroid-logs/);
  assert.doesNotMatch(helper, /cccodroid-logs/);
  // 旧包清理前缀须同步覆盖双品牌，绝无旧 cccodroid 前缀
  assert.match(s, /ShareCodexHelper\.isOldLogZipName\(/);
  assert.match(helper, /startsWith\("hachineo-logs-"\)/);
  assert.match(helper, /startsWith\("codnexture-logs-"\)/);
  // 注释同行改名
  assert.match(s, /files\/cache\/share\/<slug>-logs-\*\.zip/);
  // diagnostics.txt 首行由 EngineMeta.currentAppLabel() 按引擎输出 HachiNeo / Codnexture
  assert.match(s, /sb\.append\(EngineMeta\.currentAppLabel\(\)\)\.append\(' '\)\.append\(c\.getPackageManager\(\)/);
  assert.match(meta, /"HachiNeo"/);
  assert.match(meta, /"Codnexture"/);
  assert.doesNotMatch(s, /sb\.append\("cccodroid "\)/);
});
