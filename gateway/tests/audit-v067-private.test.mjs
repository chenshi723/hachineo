// 11-05 安全审查的回归：这些路径都是「同 uid 可写的配置/安装目录」，不能把网关带崩或把密钥交出去。
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { CFG } from "../gw/config.mjs";
import { readHeadFile, readSmallFile } from "../gw/saferead.mjs";

test("readSmallFile：FIFO 立即返回 null，不会阻塞事件循环", () => {
  const f = path.join(CFG.home, "fifo-probe");
  try { fs.rmSync(f, { force: true }); } catch {}
  try { execFileSync("mkfifo", [f]); } catch { return; }   // 平台没有 mkfifo 就跳过
  const t = Date.now();
  assert.equal(readSmallFile(f, 1024), null);
  assert.ok(Date.now() - t < 1000);
  fs.rmSync(f, { force: true });
});

test("readHeadFile：大文件返回前 max 字节，不因超限整份读不到", () => {
  const f = path.join(CFG.home, "head-probe");
  fs.writeFileSync(f, "x".repeat(5000) + "TAIL");
  assert.equal((readHeadFile(f, 4000) || "").length, 4000);
  fs.rmSync(f, { force: true });
});
