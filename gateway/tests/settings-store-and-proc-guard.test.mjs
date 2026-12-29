// 回归：SETTINGS 唯一写者 setter 契约（P2-3）与 /proc 限权/词典容错行为（P2-2）
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { CFG, PATHS, setLangReader, tr } from "../gw/config.mjs";
import { SETTINGS, pruneDisallowedModelSettings, setPermissionModeSetting } from "../gw/settings-store.mjs";
import { acpChildActive, listDescendantPids, readSubtreeCpuTicks } from "../gw/acp-proc.mjs";

const tmpRoot = fs.mkdtempSync(path.join(CFG.workspace, "settings-proc-guard-"));
const origModel = SETTINGS.model;
const origTitleModel = SETTINGS.titleModel;
const origPerm = SETTINGS.permissionMode;

after(() => {
  setLangReader(null);
  SETTINGS.model = origModel;
  SETTINGS.titleModel = origTitleModel;
  SETTINGS.permissionMode = origPerm;
  try { fs.rmSync(tmpRoot, { recursive: true, force: true }); } catch { /* 清理临时目录失败可忽略 */ }
});

test("settings-store setter：setPermissionModeSetting 与 pruneDisallowedModelSettings 正确收敛写权并落盘", () => {
  // 1. 非法权限模式被拒绝且不改状态
  const prev = SETTINGS.permissionMode;
  const bad = setPermissionModeSetting("not-a-mode", { persist: false });
  assert.equal(bad.ok, false);
  assert.equal(SETTINGS.permissionMode, prev);

  // 2. 合法权限模式更新并落盘
  const ok1 = setPermissionModeSetting("acceptEdits", { persist: true });
  assert.equal(ok1.ok, true);
  assert.equal(ok1.saved, true);
  assert.equal(SETTINGS.permissionMode, "acceptEdits");
  const disk = JSON.parse(fs.readFileSync(PATHS.settings, "utf8"));
  assert.equal(disk.permissionMode, "acceptEdits");

  // 3. pruneDisallowedModelSettings 清理失效模型与标题模型，但保留 titleModel="off"
  SETTINGS.model = "disallowed-m";
  SETTINGS.titleModel = "disallowed-t";
  const r1 = pruneDisallowedModelSettings(["allowed-1", "allowed-2"]);
  assert.equal(r1.dirty, true);
  assert.equal(r1.saved, true);
  assert.equal(SETTINGS.model, null);
  assert.equal(SETTINGS.titleModel, null);

  SETTINGS.model = "allowed-1";
  SETTINGS.titleModel = "off";
  const r2 = pruneDisallowedModelSettings(["allowed-1"]);
  assert.equal(r2.dirty, false);
  assert.equal(SETTINGS.model, "allowed-1");
  assert.equal(SETTINGS.titleModel, "off");
});

test("acp-proc 限权与缺失目录安全：listDescendantPids / readSubtreeCpuTicks / acpChildActive 不崩不抛", () => {
  const missingDir = path.join(tmpRoot, "no-such-proc");
  assert.deepEqual(listDescendantPids(process.pid, missingDir), []);
  assert.equal(readSubtreeCpuTicks(process.pid, missingDir), -1);

  // 非目录（ENOTDIR）与无权目录（EACCES，若非 root）均不崩溃
  const filePath = path.join(tmpRoot, "not-a-dir");
  fs.writeFileSync(filePath, "x");
  assert.deepEqual(listDescendantPids(process.pid, filePath), []);
  assert.equal(readSubtreeCpuTicks(process.pid, filePath), -1);

  const lockedDir = path.join(tmpRoot, "locked-proc");
  fs.mkdirSync(lockedDir, { mode: 0o000 });
  try {
    assert.deepEqual(listDescendantPids(process.pid, lockedDir), []);
    const act = acpChildActive(99999999, -1, Date.now(), lockedDir);
    assert.equal(act.active, false);
  } finally {
    try { fs.chmodSync(lockedDir, 0o700); } catch { /* 恢复临时目录权限失败可忽略 */ }
  }
});

test("config.mjs langDict：缺失词典（ENOENT）与损坏词典均安全回退中文不崩溃", () => {
  // 未内置语种走 ENOENT，回退原文
  assert.equal(tr("zz", "保存成功"), "保存成功");

  // 注入损坏词典脚本，捕获 SyntaxError 后回退中文不抛错
  setLangReader(() => Buffer.from("window.I18N_DICT = {{{ broken", "utf8"));
  assert.equal(tr("xx", "保存成功"), "保存成功");
  setLangReader(null);
});
