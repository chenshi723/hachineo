// v0.6.2 审查复核补的回归测试：#123-4 屏幕工具等待时长
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";

const take = (text, start, end) => { const i = text.indexOf(start), j = text.indexOf(end, i); assert.ok(i >= 0 && j > i, start); return text.slice(i, j); };

test("屏幕工具和剪贴板同档等 70 秒，长于应用那头 60 秒的确认（#123-4）", () => {
  const src = fs.readFileSync(new URL("../../android/assets/bin/device-mcp.mjs", import.meta.url), "utf8");
  const call = take(src, "async function callTool(", "  if (!r.ok)");
  const ask = vm.runInNewContext("(name) => { " + call.match(/const ask = [^;]+;/)[0] + " return ask ? " + call.match(/ask \? (\d+)/)[1] + " : 0; }");
  for (const n of ["screen_read", "screen_tap", "screenshot", "clipboard_read", "clipboard_write", "open"]) assert.equal(ask(n), 70000, n);
  assert.equal(ask("device_status"), 0);
});
