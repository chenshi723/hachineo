// e 组 FIND-045：终端 cwd 静默回落、信号统一报 128。
import { CFG } from "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const root = fs.mkdtempSync(path.join(process.env.CCAPP_WORKSPACE, "stab-e-out-"));
const { resolveTermCwd, _termForTest } = await import("../gw/terminal.mjs");
after(() => { fs.rmSync(root, { recursive: true, force: true }); });

test("FIND-045：终端带来的目录不存在时回落到工作区，并给出提示用的原目录", () => {
  const missing = path.join(root, "no-such-dir");
  const r = resolveTermCwd(missing);
  assert.equal(r.cwd, CFG.workspace);
  assert.equal(r.note, missing);
  const ok = resolveTermCwd(root);
  assert.equal(ok.cwd, root);
  assert.equal(ok.note, "");
  const none = resolveTermCwd(undefined);
  assert.equal(none.cwd, CFG.workspace);
  assert.equal(none.note, "");
});

test("FIND-045：终端被信号结束时按 128+信号号报", () => {
  assert.equal(_termForTest.exitCodeOf(null, "SIGKILL"), 128 + (os.constants.signals.SIGKILL || 0));
  assert.equal(_termForTest.exitCodeOf(null, "SIGTERM"), 143);
  assert.equal(_termForTest.exitCodeOf(7, null), 7);
  assert.equal(_termForTest.exitCodeOf(null, null), null);
});
