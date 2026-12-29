// 扩展页全链路生命周期、安全迁移、AGY 进程池驱逐与配置契约回归测试（隔离临时沙箱，绝不触碰真实用户目录）
import { CFG, PATHS, PREFIX } from "../gw/config.mjs";
import "./fixtures/uc-baseline.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "..", "..");
const tmpRoot = fs.mkdtempSync(path.join(process.env.CCAPP_WORKSPACE, "ext-lifecycle-"));
const sh = fs.existsSync("/system/bin/sh") ? "/system/bin/sh" : "/bin/sh";
const fakeAgy = path.join(tmpRoot, "fake-agy.sh");
const argvLog = path.join(tmpRoot, "argv.log");
const listOutFile = path.join(tmpRoot, "mcp-list.out");
const listErrFile = path.join(tmpRoot, "mcp-list.err");
const listCodeFile = path.join(tmpRoot, "mcp-list.code");
const failDisableOnceFile = path.join(tmpRoot, "mcp-disable-once.fail");
const failRemoveFlagFile = path.join(tmpRoot, "mcp-remove.fail");

fs.writeFileSync(fakeAgy, `#!${sh}
for a in "$@"; do printf '%s\\n' "$a"; done >> '${argvLog}'
printf '\\n' >> '${argvLog}'
if [ "$1" = "mcp" ] && [ "$2" = "list" ]; then
  [ -f '${listOutFile}' ] && cat '${listOutFile}'
  [ -f '${listErrFile}' ] && cat '${listErrFile}' >&2
  code=0; [ -f '${listCodeFile}' ] && code=$(cat '${listCodeFile}')
  exit "$code"
fi
if [ "$1" = "mcp" ] && [ "$2" = "disable" ] && [ "$3" = "race-mcp-a" ]; then
  sleep 0.15
  echo "simulated mcp disable failure" >&2
  exit 1
fi
if [ "$1" = "mcp" ] && [ "$2" = "disable" ] && [ -f '${failDisableOnceFile}' ]; then
  rm -f '${failDisableOnceFile}'
  sleep 0.12
  echo "simulated transient disable failure" >&2
  exit 1
fi
if [ "$1" = "mcp" ] && [ "$2" = "remove" ] && [ -f '${failRemoveFlagFile}' ]; then
  echo "simulated mcp remove failure" >&2
  exit 1
fi
exit 0
`, { mode: 0o700 });

const prevPaths = { agy: PATHS.agy, claude: PATHS.claude, loader: PATHS.loader };
PATHS.agy = fakeAgy;
PATHS.claude = process.execPath;
PATHS.loader = fakeAgy;

const { bindAgyEnginePorts } = await import("../gw/engine-agy-adapter.mjs");
bindAgyEnginePorts();
const {
  ACP_POOL, ACP_RETIRED_ENTRIES, ACP_LIVE_CLIENTS, borrowAcpPoolEntry, closeAcpEntryIfQuietAndMarked,
  evictAcpPoolForExtChange, hasAcpIdleBurst, isAcpPoolEntryCurrent, onAcpIdleSettled, registerAcpPoolEntry,
  releaseAcpIdleGate, setAcpPoolPermMode, stopAcpBgTask,
} = await import("../gw/acp-pool.mjs");
const { runAcpTurn } = await import("../gw/acp.mjs");
const { createAcpIdleBurstController } = await import("../gw/acp-idle-burst.mjs");
const { createAcpIdleWatcher } = await import("../gw/acp-idle-watch.mjs");
const { _extForTest, editMcp, addMcp, getMcp, routeExtensions } = await import("../gw/extensions.mjs");
const { _compForTest, COMP_DIR, compFsExclusive, compMigrateLegacySkills, compRemove } = await import("../gw/components.mjs");
const { readCompRecordFileStrict } = await import("../gw/comp-store.mjs");
const {
  SKILL_OWNER, SKILL_FILES_MANIFEST, writeSkillOwnershipFiles, readSkillOwnerStrict,
  removeOwnedSkillDir, reconcileLegacySkillDir, migrateOwnedSkillDir,
} = await import("../gw/comp-skill-own.mjs");
import { importSkill } from "../gw/skill-import.mjs";
const { publishToolSnapshot } = await import("../gw/runtime-assets.mjs");
const { commandRoutes } = await import("../gw/commands.mjs");
const { buildCapabilities } = await import("../gw/caps.mjs");
const { SETTINGS } = await import("../gw/settings-store.mjs");
const { NEXT } = await import("../gw/http.mjs");
const { extOff, saveExtOff, EXT_OFF_FILE } = await import("../gw/extoff.mjs");

const H = (...r) => path.join(CFG.home, ...r);
const put = (fp, content) => { fs.mkdirSync(path.dirname(fp), { recursive: true }); fs.writeFileSync(fp, content); };
const resetArgv = () => fs.rmSync(argvLog, { force: true });
const readCalls = () => fs.existsSync(argvLog)
  ? fs.readFileSync(argvLog, "utf8").split("\n\n").filter((b) => b.trim()).map((b) => b.split("\n").filter(Boolean))
  : [];

after(() => {
  Object.assign(PATHS, prevPaths);
  ACP_POOL.clear();
  ACP_RETIRED_ENTRIES.clear();
  ACP_LIVE_CLIENTS.clear();
  for (const rel of [".gemini", ".claude", ".claude.json"]) {
    fs.rmSync(H(rel), { recursive: true, force: true });
  }
  for (const id of [
    "mig-ok", "mig-collide", "mig-dup", "mig-sym", "snap-comp", "comp-race-a", "comp-race-b",
    "comp-same-id", "comp-h03-agy", "comp-rm-fail", "comp-skill-rm-fail",
  ]) {
    fs.rmSync(path.join(COMP_DIR, id + ".json"), { force: true });
  }
  fs.rmSync(EXT_OFF_FILE, { force: true });
  fs.rmSync(tmpRoot, { recursive: true, force: true });
});

// 1. 存量 AGY 组件技能安全迁移：正常迁移、用户自建冲突保护、软链拒绝、重复清理、迁移后可正常卸载
test("AGY 存量组件技能迁移：~/.claude/skills -> ~/.gemini/config/skills 安全护栏与卸载闭环", async () => {
  fs.mkdirSync(COMP_DIR, { recursive: true });
  const dkBase = _compForTest.compRecFile ? (() => {
    try { return JSON.parse(fs.readFileSync(path.join(PREFIX, ".devkit-ok"), "utf8")).sha256; } catch { return "dk-test"; }
  })() : "dk-test";

  // 1a) 正常带归属标记的遗留组件技能（内含用户手工新增的 notes.md 与 userdir/memo.txt）
  const srcOk = H(".claude", "skills", "mig-ok-sk");
  put(path.join(srcOk, "SKILL.md"), "---\nname: mig-ok-sk\ndescription: legacy comp skill\n---\nbody\n");
  writeSkillOwnershipFiles(srcOk, "mig-ok", ["SKILL.md"]);
  put(path.join(srcOk, "notes.md"), "USER_PERSONAL_NOTES\n");
  put(path.join(srcOk, "userdir", "memo.txt"), "USER_MEMO\n");
  assert.equal(_compForTest.compWriteRecord("mig-ok", {
    id: "mig-ok", state: "ok", base: dkBase, version: "1.0.0", bin: [], files: [], shared: [], skill: "mig-ok-sk", skillFiles: ["SKILL.md"],
  }), true);

  // 1b) 目标已被用户自建同名技能占用（无归属标记）→ 绝不覆盖
  const srcCol = H(".claude", "skills", "mig-collide-sk");
  const dstCol = H(".gemini", "config", "skills", "mig-collide-sk");
  put(path.join(srcCol, "SKILL.md"), "---\nname: mig-collide-sk\ndescription: comp\n---\ncomp\n");
  writeSkillOwnershipFiles(srcCol, "mig-collide", ["SKILL.md"]);
  put(path.join(dstCol, "SKILL.md"), "---\nname: mig-collide-sk\ndescription: user-owned\n---\nUSER_KEEP\n");
  assert.equal(_compForTest.compWriteRecord("mig-collide", {
    id: "mig-collide", state: "ok", base: dkBase, version: "1.0.0", bin: [], files: [], shared: [], skill: "mig-collide-sk",
  }), true);

  // 1c) 新旧两处都有同组件技能 → 自动清理旧副本
  const srcDup = H(".claude", "skills", "mig-dup-sk");
  const dstDup = H(".gemini", "config", "skills", "mig-dup-sk");
  put(path.join(srcDup, "SKILL.md"), "---\nname: mig-dup-sk\ndescription: old\n---\nold\n");
  writeSkillOwnershipFiles(srcDup, "mig-dup", ["SKILL.md"]);
  put(path.join(dstDup, "SKILL.md"), "---\nname: mig-dup-sk\ndescription: new\n---\nnew\n");
  writeSkillOwnershipFiles(dstDup, "mig-dup", ["SKILL.md"]);
  assert.equal(_compForTest.compWriteRecord("mig-dup", {
    id: "mig-dup", state: "ok", base: dkBase, version: "1.0.0", bin: [], files: [], shared: [], skill: "mig-dup-sk",
  }), true);

  // 1d) 源目录是软链 → 拒绝跟随迁移
  const outside = path.join(tmpRoot, "outside-skill");
  put(path.join(outside, "SKILL.md"), "---\nname: mig-sym-sk\n---\nsecret\n");
  put(path.join(outside, SKILL_OWNER), "mig-sym\n");
  fs.symlinkSync(outside, H(".claude", "skills", "mig-sym-sk"));
  assert.equal(_compForTest.compWriteRecord("mig-sym", {
    id: "mig-sym", state: "ok", base: dkBase, version: "1.0.0", bin: [], files: [], shared: [], skill: "mig-sym-sk",
  }), true);

  // 1e) 验证 compMigrateLegacySkills 受 compFsExclusive 串行互斥保护（持锁期间不抢跑）
  let releaseLock = null;
  let migratedDuringLock = false;
  const lockHeld = compFsExclusive(() => new Promise((r) => { releaseLock = r; }));
  const migPromise = _compForTest.compMigrateLegacySkills().then((r) => {
    if (releaseLock) migratedDuringLock = true;
    return r;
  });
  await new Promise((r) => setTimeout(r, 30));
  assert.equal(migratedDuringLock, false, "compMigrateLegacySkills 必须等待 compFsExclusive 锁释放");
  const unlock = releaseLock;
  releaseLock = null;
  unlock();
  await lockHeld;
  const res = await migPromise;
  assert.equal(res.migrated, 1, JSON.stringify(res));
  assert.equal(res.verified, 1, JSON.stringify(res));
  assert.equal(res.cleaned, 0, "B01/H02: 默认启动迁移不做破坏性自动删源");
  assert.equal(res.skipped, 2, JSON.stringify(res));

  // 验证 1a 已迁移且归属完好，且用户新增文件未进入受管清单；启动默认保留源目录防丢失
  const dstOk = H(".gemini", "config", "skills", "mig-ok-sk");
  assert.equal(fs.existsSync(srcOk), true, "默认启动迁移保留源副本直到显式校验清理");
  assert.equal(readSkillOwnerStrict(dstOk).owner, "mig-ok");
  assert.equal(fs.readFileSync(path.join(dstOk, "notes.md"), "utf8"), "USER_PERSONAL_NOTES\n");
  assert.equal(fs.readFileSync(path.join(dstOk, "userdir", "memo.txt"), "utf8"), "USER_MEMO\n");
  const manifestAfter = JSON.parse(fs.readFileSync(path.join(dstOk, SKILL_FILES_MANIFEST), "utf8"));
  assert.deepEqual(manifestAfter.files, ["SKILL.md"], "迁移绝不可把用户自建文件收编进受管清单");
  // 验证 1b 用户自建技能原样保留
  assert.match(fs.readFileSync(path.join(dstCol, "SKILL.md"), "utf8"), /USER_KEEP/);
  // 验证 1c 新副本完好
  assert.equal(readSkillOwnerStrict(dstDup).owner, "mig-dup");
  // 验证 1d 软链未迁移
  assert.equal(fs.existsSync(H(".gemini", "config", "skills", "mig-sym-sk")), false);

  // 1f) 重启再跑一次幂等；显式 cleanupSource:true 只清受管文件，绝不删旧目录里的用户非受管文件
  const resAgain = await _compForTest.compMigrateLegacySkills();
  assert.equal(resAgain.migrated, 0, "二次启动迁移应幂等");
  const resClean = await _compForTest.compMigrateLegacySkills({ cleanupSource: true });
  assert.equal(resClean.cleaned, 2, JSON.stringify(resClean));
  assert.equal(fs.existsSync(srcDup), false, "纯受管旧副本显式清理后删除");
  assert.equal(fs.existsSync(path.join(srcOk, "SKILL.md")), false, "旧副本受管 SKILL.md 已清理");
  assert.equal(fs.readFileSync(path.join(srcOk, "notes.md"), "utf8"), "USER_PERSONAL_NOTES\n", "H02: 未显式允许不得删旧目录用户非受管文件");
  assert.equal(fs.readFileSync(path.join(srcOk, "userdir", "memo.txt"), "utf8"), "USER_MEMO\n");

  // 验证 1a 迁移后卸载组件：仅删组件受管文件，完整保留用户自建的 notes.md 与 userdir/memo.txt
  const rm = await compRemove("mig-ok");
  assert.equal(rm.ok, true, JSON.stringify(rm));
  assert.equal(fs.existsSync(path.join(dstOk, "SKILL.md")), false, "卸载组件应删掉组件 SKILL.md");
  assert.equal(fs.existsSync(path.join(dstOk, SKILL_OWNER)), false, "卸载组件应删掉归属标记");
  assert.equal(fs.readFileSync(path.join(dstOk, "notes.md"), "utf8"), "USER_PERSONAL_NOTES\n", "卸载组件绝不可误删用户自建 notes.md");
  assert.equal(fs.readFileSync(path.join(dstOk, "userdir", "memo.txt"), "utf8"), "USER_MEMO\n", "卸载组件绝不可误删用户自建子目录文件");
});

// 1b. B01 + H01 + H02 深度行为回归：中间目录软链拒删护栏、目标缺文件补齐不删源、深层目录、复制后用户编辑防丢、删除失败保标记
test("B01+H01+H02: 中间目录软链护栏、残缺目标补齐、深层拷贝/超深显式报错、用户后写防丢与卸载失败保留记录", async () => {
  const sand = path.join(tmpRoot, "b01-h01-h02");
  fs.mkdirSync(sand, { recursive: true });

  // (a) B01：技能目录内中间子目录 docs 被替换成指向外部目录的软链 → 拒删外部文件、保留归属标记、返回 ok:false
  const outsideDir = path.join(sand, "outside-victim");
  put(path.join(outsideDir, "secret.md"), "DO_NOT_DELETE\n");
  const skSym = path.join(sand, "sk-mid-sym");
  put(path.join(skSym, "SKILL.md"), "---\nname: sk-mid-sym\n---\nbody\n");
  fs.symlinkSync(outsideDir, path.join(skSym, "docs"));
  writeSkillOwnershipFiles(skSym, "comp-mid-sym", ["SKILL.md", "docs/secret.md"]);
  const rmSym = removeOwnedSkillDir(skSym, "comp-mid-sym");
  assert.equal(rmSym.ok, false, "B01: 中间软链目录必须阻止清理并返回 ok:false");
  assert.ok(rmSym.failedFiles.some((f) => f.rel === "docs/secret.md" && f.reason === "symlink_ancestor"), JSON.stringify(rmSym));
  assert.equal(fs.readFileSync(path.join(outsideDir, "secret.md"), "utf8"), "DO_NOT_DELETE\n", "B01: 外部软链目标绝不可被删除");
  assert.equal(readSkillOwnerStrict(skSym).owner, "comp-mid-sym", "B01: 删除失败时必须保留归属标记供后续重试");
  assert.equal(fs.existsSync(path.join(skSym, SKILL_FILES_MANIFEST)), true, "B01: 删除失败时必须保留受管清单");

  // (b) H01：目标仅有 marker+manifest 却缺 SKILL.md 与受管文件 → 补齐缺失文件且绝不删掉最后一份完好源副本
  const srcPartial = path.join(sand, "src-partial");
  const dstPartial = path.join(sand, "dst-partial");
  put(path.join(srcPartial, "SKILL.md"), "---\nname: p\n---\ngood\n");
  put(path.join(srcPartial, "ref", "guide.md"), "GUIDE_V1\n");
  writeSkillOwnershipFiles(srcPartial, "comp-partial", ["SKILL.md", "ref/guide.md"]);
  fs.mkdirSync(dstPartial, { recursive: true });
  writeSkillOwnershipFiles(dstPartial, "comp-partial", ["SKILL.md", "ref/guide.md"]);
  // 目标缺 SKILL.md 与 ref/guide.md，先默认核对不删源，应自动补齐并核验通过
  const recRes = reconcileLegacySkillDir(srcPartial, dstPartial, "comp-partial", null, { cleanupSource: false });
  assert.equal(recRes.state, "verified", JSON.stringify(recRes));
  assert.equal(recRes.backfilled, true, JSON.stringify(recRes));
  assert.equal(fs.readFileSync(path.join(dstPartial, "SKILL.md"), "utf8"), "---\nname: p\n---\ngood\n");
  assert.equal(fs.readFileSync(path.join(dstPartial, "ref", "guide.md"), "utf8"), "GUIDE_V1\n");
  assert.equal(fs.existsSync(path.join(srcPartial, "SKILL.md")), true, "默认 reconcile 不删源");

  // (c) H01：10 层深目录完整迁移（旧限制 8 层曾静默截断）；34 层超深目录显式报错拒绝
  const srcDeep10 = path.join(sand, "src-deep10");
  const dstDeep10 = path.join(sand, "dst-deep10");
  const rel10 = "a/b/c/d/e/f/g/h/i/j/leaf.txt";
  put(path.join(srcDeep10, "SKILL.md"), "---\nname: deep10\n---\nok\n");
  put(path.join(srcDeep10, rel10), "DEEP_10_OK\n");
  writeSkillOwnershipFiles(srcDeep10, "comp-deep10", ["SKILL.md", rel10]);
  const mig10 = migrateOwnedSkillDir(srcDeep10, dstDeep10, "comp-deep10");
  assert.equal(mig10.migrated, true, JSON.stringify(mig10));
  assert.equal(fs.readFileSync(path.join(dstDeep10, rel10), "utf8"), "DEEP_10_OK\n", "10 层深技能文件必须完整迁出");

  const srcDeep34 = path.join(sand, "src-deep34");
  const dstDeep34 = path.join(sand, "dst-deep34");
  const rel34 = Array.from({ length: 34 }, (_, i) => `d${i}`).join("/") + "/leaf.txt";
  put(path.join(srcDeep34, "SKILL.md"), "---\nname: deep34\n---\nok\n");
  put(path.join(srcDeep34, rel34), "TOO_DEEP\n");
  writeSkillOwnershipFiles(srcDeep34, "comp-deep34", ["SKILL.md", rel34]);
  assert.throws(() => migrateOwnedSkillDir(srcDeep34, dstDeep34, "comp-deep34"), /skill_dir_too_deep/, "超过 32 层必须显式报错拒绝而非静默截断");
  assert.equal(fs.existsSync(dstDeep34), false, "超深失败时不得留下半迁移目标目录");
  assert.equal(fs.existsSync(path.join(srcDeep34, rel34)), true, "超深失败时源目录必须原样保留");

  // (d) H02：非受管用户文件在源端更新为 v2 后即使显式开启 cleanupSource+removeUnmanaged，也不得删除任一副本
  const srcEdit = path.join(sand, "src-edit");
  const dstEdit = path.join(sand, "dst-edit");
  put(path.join(srcEdit, "SKILL.md"), "---\nname: ed\n---\nok\n");
  put(path.join(srcEdit, "user.txt"), "v1");
  writeSkillOwnershipFiles(srcEdit, "comp-edit", ["SKILL.md"]);
  assert.equal(migrateOwnedSkillDir(srcEdit, dstEdit, "comp-edit", { cleanupSource: false }).migrated, true);
  // 模拟外部编辑器保存 user.txt=v2 到源目录
  fs.writeFileSync(path.join(srcEdit, "user.txt"), "v2-unsaved-to-dst");
  const cleanConflict = reconcileLegacySkillDir(srcEdit, dstEdit, "comp-edit", null, { cleanupSource: true, removeUnmanaged: true });
  assert.equal(cleanConflict.state, "cleaned", JSON.stringify(cleanConflict));
  assert.equal(fs.existsSync(path.join(srcEdit, "SKILL.md")), false, "受管文件已核验清理");
  assert.equal(fs.readFileSync(path.join(srcEdit, "user.txt"), "utf8"), "v2-unsaved-to-dst", "H02: 源端用户修改 v2 绝不可丢失");
  assert.equal(fs.readFileSync(path.join(dstEdit, "user.txt"), "utf8"), "v1", "H02: 目标端副本保留");

  // (e) B01：组件卸载时若技能清理遭遇中间软链失败，compRemove 必须标记 damaged 保留组件记录以便重试，绝不静默删记录
  const failSkDir = H(".gemini", "config", "skills", "comp-skill-rm-fail-sk");
  put(path.join(failSkDir, "SKILL.md"), "---\nname: comp-skill-rm-fail-sk\n---\nx\n");
  fs.symlinkSync(outsideDir, path.join(failSkDir, "docs"));
  writeSkillOwnershipFiles(failSkDir, "comp-skill-rm-fail", ["SKILL.md", "docs/secret.md"]);
  assert.equal(_compForTest.compWriteRecord("comp-skill-rm-fail", {
    id: "comp-skill-rm-fail", state: "ok", base: "dk-test", version: "1.0.0",
    bin: [], files: [], shared: [], skill: "comp-skill-rm-fail-sk", skillFiles: ["SKILL.md", "docs/secret.md"],
  }), true);
  const rmFail = await compRemove("comp-skill-rm-fail");
  assert.equal(rmFail.ok, false, "技能清理失败时 compRemove 必须返回 ok:false");
  assert.equal(rmFail.state, "damaged", "技能清理失败时返回值应标 state:damaged");
  assert.ok(rmFail.failedCount >= 1, JSON.stringify(rmFail));
  const recAfterFail = readCompRecordFileStrict(path.join(COMP_DIR, "comp-skill-rm-fail.json")).rec;
  assert.ok(recAfterFail && recAfterFail.state === "removing", "技能清理失败时磁盘记录应保留为 removing 供重试卸载");
  assert.equal(fs.readFileSync(path.join(outsideDir, "secret.md"), "utf8"), "DO_NOT_DELETE\n");

  // (f) H01：同归属目标的 SKILL.md 存在但被截断/无合法头部，或受管文件被截断为 0 字节时，reconcileLegacySkillDir(cleanupSource:true) 必须拒绝清理并保留源件
  const srcHash = path.join(sand, "src-hash");
  const dstHash = path.join(sand, "dst-hash");
  put(path.join(srcHash, "SKILL.md"), "---\nname: hash-sk\n---\nFULL_VALID_CONTENT\n");
  writeSkillOwnershipFiles(srcHash, "comp-hash", ["SKILL.md"]);
  put(path.join(dstHash, "SKILL.md"), "X"); // 仅 1 字节残缺副本
  writeSkillOwnershipFiles(dstHash, "comp-hash", ["SKILL.md"]);
  const hashRes = reconcileLegacySkillDir(srcHash, dstHash, "comp-hash", null, { cleanupSource: true });
  assert.equal(hashRes.action, "failed", JSON.stringify(hashRes));
  assert.equal(hashRes.reason, "target_invalid_skill_md", "残缺目标 SKILL.md 绝不可清理源目录");
  assert.equal(fs.readFileSync(path.join(srcHash, "SKILL.md"), "utf8"), "---\nname: hash-sk\n---\nFULL_VALID_CONTENT\n");

  const srcTrunc = path.join(sand, "src-trunc");
  const dstTrunc = path.join(sand, "dst-trunc");
  put(path.join(srcTrunc, "SKILL.md"), "---\nname: trunc-sk\n---\nVALID\n");
  put(path.join(srcTrunc, "docs", "help.txt"), "HELP_CONTENT\n");
  writeSkillOwnershipFiles(srcTrunc, "comp-trunc", ["SKILL.md", "docs/help.txt"]);
  put(path.join(dstTrunc, "SKILL.md"), "---\nname: trunc-sk\n---\nVALID\n");
  put(path.join(dstTrunc, "docs", "help.txt"), ""); // 0 字节截断受管文件
  writeSkillOwnershipFiles(dstTrunc, "comp-trunc", ["SKILL.md", "docs/help.txt"]);
  const truncRes = reconcileLegacySkillDir(srcTrunc, dstTrunc, "comp-trunc", null, { cleanupSource: true });
  assert.equal(truncRes.action, "failed", JSON.stringify(truncRes));
  assert.equal(truncRes.reason, "target_truncated_file", "0 字节截断受管文件绝不可清理源目录");
  assert.equal(fs.readFileSync(path.join(srcTrunc, "docs", "help.txt"), "utf8"), "HELP_CONTENT\n");

  // (g) 启动自愈重复两次 + 迁移后卸载闭环（Cat 1）
  const idTwice = "comp-mig-twice";
  const skTwice = "mig-twice-sk";
  const legTwice = H(".claude", "skills", skTwice);
  const actTwice = H(".gemini", "config", "skills", skTwice);
  put(path.join(legTwice, "SKILL.md"), "---\nname: mig-twice-sk\n---\nTWICE_OK\n");
  writeSkillOwnershipFiles(legTwice, idTwice, ["SKILL.md"]);
  assert.equal(_compForTest.compWriteRecord(idTwice, {
    id: idTwice, state: "ok", base: "dk-test", version: "1.0.0",
    bin: [], files: [], shared: [], skill: skTwice, skillFiles: ["SKILL.md"],
  }), true);
  const run1 = await compMigrateLegacySkills();
  assert.equal(run1.migrated, 1, JSON.stringify(run1));
  assert.equal(fs.existsSync(path.join(actTwice, "SKILL.md")), true);
  assert.equal(fs.existsSync(path.join(legTwice, "SKILL.md")), true, "默认迁移不自动删源");
  const run2 = await compMigrateLegacySkills();
  assert.equal(run2.migrated, 0);
  assert.equal(run2.verified >= 1, true, JSON.stringify(run2));
  const rmTwice = await compRemove(idTwice);
  assert.equal(rmTwice.ok, true, JSON.stringify(rmTwice));
  assert.equal(fs.existsSync(actTwice), false, "迁移后卸载应清理新目录");
  assert.equal(fs.existsSync(legTwice), false, "迁移后卸载应一并清理遗留同归属目录");
});

// 2. H1 + H2：AGY ACP_POOL 扩展驱逐全链路（冷启在途不泄漏 + 后台活跃项 evictWhenQuiet 静默即关 + 降权不逃逸）
test("H1: 冷启在途回合被 evictAcpPoolForExtChange 标停后，lease.release 必须销毁子进程并执行 settle", async () => {
  ACP_POOL.clear();
  ACP_LIVE_CLIENTS.clear();
  const sid = `ext-cold-${Date.now()}`;
  const pidFile = path.join(tmpRoot, "cold-child.pid");
  const mockScript = path.join(tmpRoot, "mock-cold-evict.cjs");
  fs.writeFileSync(mockScript, `#!${process.execPath}
const fs = require("node:fs");
const readline = require("node:readline");
const sid = ${JSON.stringify(sid)};
fs.writeFileSync(${JSON.stringify(pidFile)}, String(process.pid));
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  const t = line.trim(); if (!t) return;
  const msg = JSON.parse(t);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { sessionCapabilities: { resume: {} } } } });
  if (msg.method === "session/new" || msg.method === "session/resume") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: sid, models: { currentModelId: "gemini-4-neon" } } });
  if (msg.method === "session/set_mode" || msg.method === "session/set_config_option") return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  if (msg.method === "session/prompt") {
    send({
      jsonrpc: "2.0", method: "session/update",
      params: { sessionId: sid, update: { sessionUpdate: "tool_call", toolCallId: "tc-bg-1", title: "schedule", rawInput: { DurationSeconds: 60, Prompt: "wait" }, status: "completed", rawOutput: { taskId: "sched-1" } } },
    });
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: sid, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "mid-turn-signal" } } } });
    setTimeout(() => send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } }), 60);
  }
});
`, { mode: 0o755 });

  let evictRet = null;
  const bgSnapshots = [];
  const res = await runAcpTurn({
    bin: process.execPath, args: [mockScript], cwd: tmpRoot, env: { ...process.env },
    sessionId: sid, prompt: "cold-evict", keepAlive: true,
    run: { id: "r-cold-evict", bgList: [], bgTasks: 0 },
    onBgChange: (list) => bgSnapshots.push(list),
    emit: (ev) => {
      if (!evictRet && ev.type === "text_delta" && String(ev.text || "").includes("mid-turn-signal")) {
        evictRet = evictAcpPoolForExtChange({ reason: "cold-mid-turn" });
      }
    },
  });
  assert.equal(res.ok, true, res.error || "");
  assert.deepEqual(evictRet, { closed: 0, deferred: 1 }, "在途冷启客户端应计入 deferred");
  assert.equal(ACP_POOL.has(sid), false, "标停的冷启客户端绝不可入池");
  assert.equal(ACP_LIVE_CLIENTS.size, 0, "销毁后应移出 ACP_LIVE_CLIENTS");
  assert.equal(bgSnapshots.length > 0 && bgSnapshots.at(-1).length === 0, true, "lease.release 销毁分支必须执行 settle 刷空 bgTasks");
  // 验证操作系统层面的子进程确实已退出（kill(pid, 0) 报 ESRCH），彻底排除进程泄漏
  const childPid = Number(fs.readFileSync(pidFile, "utf8").trim());
  assert.ok(childPid > 0, "应记录到冷启子进程 PID");
  let exited = false;
  for (let i = 0; i < 40; i++) {
    try { process.kill(childPid, 0); } catch (e) { if (e.code === "ESRCH") { exited = true; break; } }
    await new Promise((r) => setTimeout(r, 50));
  }
  assert.equal(exited, true, `冷启子进程 (pid=${childPid}) 必须在 lease.release 中真正关闭销毁`);
});

test("H2: 已入池带 idleBurst / bgTasks 项标 evictWhenQuiet：不截断收尾、降权照常生效、归零即关且拒绝复用", async () => {
  ACP_POOL.clear();
  ACP_LIVE_CLIENTS.clear();
  const sidBurst = "s-h2-burst";
  const setModeCalls = [];
  const pubEvents = [];
  const burstClient = {
    closed: false, child: null,
    close() { this.closed = true; },
    notify() {},
    request(method, params) {
      if (method === "session/set_mode") setModeCalls.push(params);
      return Promise.resolve({});
    },
  };
  const burstEntry = {
    sessionId: sidBurst, key: "k-h2", client: burstClient, busy: false,
    idleBurstActive: false, idleRun: null, bgTasks: new Map(), acpAgents: new Map(),
    knownToolIds: new Set(), cwd: tmpRoot, permMode: "acceptEdits", appliedPermMode: "acceptEdits",
    modes: { availableModes: [{ id: "default" }, { id: "acceptEdits" }] },
  };
  const reg = registerAcpPoolEntry(sidBurst, burstEntry);
  assert.equal(reg.ok, true);
  const ctrl = createAcpIdleBurstController({
    entry: burstEntry, sessionId: sidBurst, mountEpoch: reg.epoch,
    defaultDebounceMs: 40, multiStepDebounceMs: 40, toolDebounceMs: 40,
    hasActiveForegroundRun: () => false,
    publishEvent: (ev) => pubEvents.push(ev),
    persistAssistantOnly: () => {},
  });

  // 1) 开启 idleBurst
  ctrl.handleNotification("session/update", {
    sessionId: sidBurst, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "part1-" } },
  });
  assert.equal(burstEntry.idleBurstActive, true);

  // 2) 扩展变更驱逐：应标记 evictWhenQuiet 而非 forceCloseOnRelease，不打断当前 idleBurst
  const ev = evictAcpPoolForExtChange({ reason: "h2-test" });
  assert.deepEqual(ev, { closed: 0, deferred: 1 });
  assert.equal(burstEntry.evictWhenQuiet, true);
  assert.equal(burstEntry.forceCloseOnRelease, false);
  assert.equal(burstClient.closed, false);
  assert.equal(isAcpPoolEntryCurrent(sidBurst, burstEntry), true, "evictWhenQuiet 不得毒化 isAcpPoolEntryCurrent");

  // 3) 后续 chunk 不被半截吞掉，安全降权照常下发 session/set_mode
  ctrl.handleNotification("session/update", {
    sessionId: sidBurst, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "part2" } },
  });
  setAcpPoolPermMode("default", { clampOnly: true });
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(setModeCalls.length, 1, "evictWhenQuiet 项的安全降权绝不可逃逸");

  // 4) idleBurst 自然刷尾完成后，因无剩余后台任务，应立即自动关闭旧进程并移池
  for (let i = 0; i < 30 && !burstClient.closed; i++) await new Promise((r) => setTimeout(r, 20));
  const endEv = pubEvents.find((e) => e.type === "run_end");
  assert.ok(endEv, "idleBurst 必须完整收口发出 run_end");
  assert.equal(endEv.resultText, "part1-part2", "evictWhenQuiet 不得半截截断 idleBurst 正文");
  assert.equal(burstClient.closed, true, "idleBurst 收尾且后台归零后必须立即关闭旧进程");
  assert.equal(ACP_POOL.has(sidBurst), false, "关闭后必须从 ACP_POOL 移除");

  // 5) 带 bgTasks 的 evictWhenQuiet 项：stopAcpBgTask 清零时立刻关池
  const sidBg = "s-h2-bg";
  const bgClient = { closed: false, child: null, close() { this.closed = true; }, notify() {} };
  const bgEntry = {
    sessionId: sidBg, key: "k-bg", client: bgClient, busy: false,
    bgTasks: new Map([["t1", { id: "t1", type: "shell", childKey: "" }]]), acpAgents: new Map(),
  };
  registerAcpPoolEntry(sidBg, bgEntry);
  evictAcpPoolForExtChange({ reason: "h2-bg" });
  assert.equal(bgEntry.evictWhenQuiet, true);
  assert.equal(bgClient.closed, false);
  assert.equal(stopAcpBgTask(sidBg, "t1"), true);
  assert.equal(bgClient.closed, true, "单条停掉最后一个 bgTask 后 evictWhenQuiet 项应立即关闭");
  assert.equal(ACP_POOL.has(sidBg), false);

  // 6) borrowAcpPoolEntry 拒绝复用 evictWhenQuiet 项 + idleWatcher 在 poolBgWatch 归零时关闭
  const sidBorrow = "s-h2-borrow";
  const bClient = { closed: false, child: null, close() { this.closed = true; }, notify() {} };
  const bEntry = { sessionId: sidBorrow, key: "k-same", client: bClient, busy: false, bgTasks: new Map([["d1", { id: "d1", type: "daemon" }]]), acpAgents: new Map() };
  registerAcpPoolEntry(sidBorrow, bEntry);
  evictAcpPoolForExtChange({ reason: "h2-borrow" });
  const got = borrowAcpPoolEntry(sidBorrow, "k-same");
  assert.equal(got.reused, false, "borrowAcpPoolEntry 必须拒绝复用 evictWhenQuiet 项");
  assert.equal(bClient.closed, true);

  const sidWatch = "s-h2-watch";
  let watchClosed = false;
  const wClient = { closed: false, child: null, close() { this.closed = true; watchClosed = true; } };
  const wEntry = { sessionId: sidWatch, key: "k-w", client: wClient, busy: false, bgTasks: new Map([["w1", { id: "w1", type: "monitor", oneShot: true, expiresAt: Date.now() - 1000 }]]), acpAgents: new Map() };
  const wReg = registerAcpPoolEntry(sidWatch, wEntry);
  evictAcpPoolForExtChange({ reason: "h2-watch" });
  const watcher = createAcpIdleWatcher({
    entry: wEntry, sessionId: sidWatch, mountEpoch: wReg.epoch, activeBgPollMs: 120,
    hasActiveForegroundRun: () => false, hasActiveIdleBurst: () => false,
  });
  watcher.armPoolBgWatch();
  for (let i = 0; i < 20 && !watchClosed; i++) await new Promise((r) => setTimeout(r, 30));
  watcher.stop();
  assert.equal(watchClosed, true, "poolBgWatch 清理过期任务归零后应立即回收 evictWhenQuiet 进程");
  ACP_POOL.clear();
  ACP_LIVE_CLIENTS.clear();
});

// 2b. M2：setOff 联动 MCP 失败回滚时，绝不覆写并发成功写入的另一组件停用态
test("M2: setOff 联动 MCP 失败回滚只恢复当前 id，不抹掉并发成功的其他停用项", async () => {
  fs.mkdirSync(COMP_DIR, { recursive: true });
  const dkBase = (() => { try { return JSON.parse(fs.readFileSync(path.join(PREFIX, ".devkit-ok"), "utf8")).sha256; } catch { return "dk-test"; } })();
  assert.equal(_compForTest.compWriteRecord("comp-race-a", { id: "comp-race-a", state: "ok", base: dkBase, mcp: "race-mcp-a", files: [], shared: [] }), true);
  assert.equal(_compForTest.compWriteRecord("comp-race-b", { id: "comp-race-b", state: "ok", base: dkBase, files: [], shared: [] }), true);
  put(H(".gemini", "config", "mcp_config.json"), JSON.stringify({ mcpServers: { "race-mcp-a": { command: "node", args: ["a.mjs"] } } }));
  saveExtOff({ comp: [], mod: [], mcp: {} });

  const pA = _extForTest.setOff("comp", "comp-race-a", false);
  await new Promise((r) => setTimeout(r, 30));
  const pB = _extForTest.setOff("comp", "comp-race-b", false);
  const [rA, rB] = await Promise.all([pA, pB]);
  assert.equal(rB.ok, true, JSON.stringify(rB));
  assert.equal(rA.ok, false, "A 联动 MCP 失败应返回失败并回滚");
  const afterOff = extOff();
  assert.equal(afterOff.comp.includes("comp-race-a"), false, "A 失败后应从停用名单回滚");
  assert.equal(afterOff.comp.includes("comp-race-b"), true, "并发成功的 B 绝不可被 A 的回滚抹掉");
});

// 3. AGY MCP：listMcp 报错透传 + streamable-http / disabled 解析 + mcp_config.json 无损编辑 + 拒绝 SSE + forgetMcp
test("AGY MCP：列表报错不吞错、解析 streamable-http/disabled、无损编辑保留扩展字段、拒绝 SSE", async () => {
  // 3a) listMcp 非零退出码不再吞成空数组
  fs.writeFileSync(listOutFile, "");
  fs.writeFileSync(listErrFile, "agy backend unavailable\n");
  fs.writeFileSync(listCodeFile, "2");
  const srv = http.createServer(async (req, res) => {
    const u = new URL(req.url, "http://127.0.0.1");
    if ((await routeExtensions(req, res, u, u.pathname)) !== NEXT) return;
    res.writeHead(404).end();
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  const base = `http://127.0.0.1:${srv.address().port}`;
  try {
    const errRes = await fetch(`${base}/api/ext/mcp`).then((r) => r.json());
    assert.equal(errRes.ok, false);
    assert.match(errRes.message, /agy backend unavailable/);

    // 3b) 表格解析支持 streamable-http（无 target 列也可）与原生 disabled 状态
    put(H(".gemini", "config", "mcp_config.json"), JSON.stringify({
      mcpServers: {
        shttp: { url: "https://mcp.example.com/mcp", headers: { Authorization: "Bearer secret" }, timeout: 90, oauth: { clientId: "cid" } },
        off1: { command: "node", args: ["off.mjs"], cwd: "/tmp/work", disabled: true },
      },
    }, null, 2));
    fs.writeFileSync(listOutFile, [
      "NAME       TYPE             STATUS    TARGET",
      "shttp      streamable-http  enabled   https://mcp.example.com/mcp",
      "off1       stdio            disabled",
    ].join("\n") + "\n");
    fs.writeFileSync(listErrFile, "");
    fs.writeFileSync(listCodeFile, "0");

    const listRes = await fetch(`${base}/api/ext/mcp`).then((r) => r.json());
    assert.equal(listRes.items.length, 2);
    const shttp = listRes.items.find((x) => x.name === "shttp");
    const off1 = listRes.items.find((x) => x.name === "off1");
    assert.equal(shttp.ok, true);
    assert.equal(shttp.disabled, false);
    assert.equal(off1.ok, false);
    assert.equal(off1.disabled, true);
    assert.match(off1.target, /node off\.mjs/);

    // 3c) 无损编辑 ~/.gemini/config/mcp_config.json 保留 timeout / oauth / cwd / disabled；且保留原生 serverUrl 键名（L3）
    put(H(".gemini", "config", "mcp_config.json"), JSON.stringify({
      mcpServers: {
        shttp: { url: "https://mcp.example.com/mcp", headers: { Authorization: "Bearer secret" }, timeout: 90, oauth: { clientId: "cid" } },
        surl: { serverUrl: "https://old-su.example.com/mcp", timeout: 45 },
        off1: { command: "node", args: ["off.mjs"], cwd: "/tmp/work", disabled: true },
      },
    }, null, 2));
    resetArgv();
    const ed = await editMcp({
      name: "shttp", transport: "http", target: "https://mcp.example.com/v2",
      env: [], headers: ["X-Extra: 1"], dropEnv: [], dropHeaders: [],
    });
    assert.equal(ed.ok, true, JSON.stringify(ed));
    const edSu = await editMcp({
      name: "surl", transport: "http", target: "https://new-su.example.com/mcp",
      env: [], headers: [], dropEnv: [], dropHeaders: [],
    });
    assert.equal(edSu.ok, true, JSON.stringify(edSu));
    assert.equal(readCalls().length, 0, "mcp_config.json 无损直写不应走 remove+add CLI 丢扩展字段");
    const afterJson = JSON.parse(fs.readFileSync(H(".gemini", "config", "mcp_config.json"), "utf8"));
    assert.equal(afterJson.mcpServers.shttp.url, "https://mcp.example.com/v2");
    assert.equal(afterJson.mcpServers.shttp.timeout, 90);
    assert.deepEqual(afterJson.mcpServers.shttp.oauth, { clientId: "cid" });
    assert.deepEqual(afterJson.mcpServers.shttp.headers, { Authorization: "Bearer secret", "X-Extra": "1" });
    assert.equal(afterJson.mcpServers.surl.serverUrl, "https://new-su.example.com/mcp", "L3: 原使用 serverUrl 应保持写回 serverUrl");
    assert.equal(afterJson.mcpServers.surl.url, undefined, "L3: 不应改写成 url");
    assert.equal(afterJson.mcpServers.surl.timeout, 45);
    const missingGet = await getMcp({ name: "no-such-mcp" });
    assert.equal(missingGet.ok, false);
    assert.equal(missingGet.notFound, true, "L2: 不存在 MCP 应显式返回 notFound: true");

    // 3d) 拒绝不支持的 SSE 传输
    const sseAdd = await addMcp({ name: "bad-sse", transport: "sse", target: "https://example.com/sse" });
    assert.equal(sseAdd.ok, false);
    assert.match(sseAdd.message, /SSE/);

    // 3e) forgetMcp 支持移除原生禁用的 mcp_config.json 条目
    resetArgv();
    const fgt = await _extForTest.forgetMcp("off1");
    assert.equal(fgt.ok, true, JSON.stringify(fgt));
    assert.deepEqual(readCalls().at(-1), ["mcp", "remove", "off1"]);
  } finally {
    srv.close();
  }
});

// 4. AGY 插件自带技能扫描（只列已启用插件，跳过已停用插件与软链）
test("AGY listSkills 展示已启用插件自带技能，跳过已停用插件", () => {
  put(H(".gemini", "config", "config.json"), JSON.stringify({
    plugins: { "plg-on": { enabled: true }, "plg-off": { enabled: false } },
  }));
  put(H(".gemini", "config", "plugins", "plg-on", "plugin.json"), JSON.stringify({ name: "plg-on" }));
  put(H(".gemini", "config", "plugins", "plg-on", "skills", "my-plug-skill", "SKILL.md"), "---\nname: my-plug-skill\ndescription: from plugin\n---\nhi\n");
  put(H(".gemini", "config", "plugins", "plg-off", "plugin.json"), JSON.stringify({ name: "plg-off" }));
  put(H(".gemini", "config", "plugins", "plg-off", "skills", "hidden-plug-skill", "SKILL.md"), "---\nname: hidden-plug-skill\ndescription: disabled\n---\nhi\n");

  const list = _extForTest.listSkills();
  const onSk = list.find((x) => x.dir === "my-plug-skill");
  const offSk = list.find((x) => x.dir === "hidden-plug-skill");
  assert.ok(onSk, "应发现已启用插件自带技能");
  assert.equal(onSk.source, "plugin:plg-on");
  assert.equal(onSk.readonly, true);
  assert.equal(onSk.deletable, false);
  assert.equal(onSk.toggleable, false);
  assert.equal(offSk, undefined, "已停用插件的技能不得列出");
});

// 5. 动态 tool-snapshot.json + cc-tools 查询全部模块与组件及其停用态
test("publishToolSnapshot 动态覆盖模块与组件命令及停用态，cc-tools which 准确拦截停用提供方", () => {
  const fakeUsr = path.join(tmpRoot, "snap-usr");
  const fakeBin = path.join(fakeUsr, "bin");
  const fakeCompDir = path.join(tmpRoot, "components");
  fs.mkdirSync(fakeBin, { recursive: true });
  fs.mkdirSync(path.join(fakeUsr, "libexec", "devkit", "modules", "extra-mod"), { recursive: true });
  fs.mkdirSync(fakeCompDir, { recursive: true });

  // 构造已装模块、未装模块与已装组件，以及它们的可执行命令
  put(path.join(fakeUsr, "libexec", "devkit", "modules.json"), JSON.stringify({
    modules: [
      { id: "extra-mod", kind: "opt", dir: "libexec/devkit/modules/extra-mod", key: ["my-mod-tool"], commands: ["my-mod-tool"] },
      { id: "absent-mod", kind: "opt", dir: "libexec/devkit/modules/absent-mod", key: ["ghost-mod-tool"], commands: ["ghost-mod-tool"] },
    ],
  }));
  put(path.join(fakeUsr, "libexec", "devkit", "modules", "extra-mod", ".ok"), "ok\n");
  put(path.join(fakeUsr, "libexec", "devkit", "modules", "extra-mod", "MANIFEST"), "0 0 bin/my-mod-tool\n");
  fs.writeFileSync(path.join(fakeBin, "my-mod-tool"), "#!/bin/sh\nexit 0\n", { mode: 0o755 });
  fs.writeFileSync(path.join(fakeBin, "my-comp-tool"), "#!/bin/sh\nexit 0\n", { mode: 0o755 });
  put(path.join(fakeCompDir, "snap-comp.json"), JSON.stringify({
    id: "snap-comp", version: "2.0.0", state: "ok", bin: ["my-comp-tool"], files: ["bin/my-comp-tool"],
  }));

  const intentsFile = path.join(tmpRoot, "test-intents.json");
  put(intentsFile, JSON.stringify({
    intents: { demo: ["ghost-comp-tool", "ghost-mod-tool"] },
    commands: {
      "ghost-comp-tool": { providers: [{ kind: "component", id: "absent-comp" }] },
      "ghost-mod-tool": { providers: [{ kind: "module", id: "absent-mod" }] },
    },
  }));
  const snapPath = path.join(tmpRoot, "tool-snapshot.json");
  const pub1 = publishToolSnapshot({
    prefix: fakeUsr, intentsPath: intentsFile, outPath: snapPath,
    offOverride: { comp: ["snap-comp", "absent-comp"], mod: ["absent-mod"] },
  });
  assert.equal(pub1.ok, true, JSON.stringify(pub1));
  const snap = JSON.parse(fs.readFileSync(snapPath, "utf8"));
  assert.equal(snap.modules["extra-mod"].state, "installed");
  assert.equal(snap.modules["absent-mod"].state, "missing", "L4: 未安装模块即便在 extOff 里也应标 missing");
  assert.equal(snap.components["snap-comp"].state, "disabled");
  assert.equal(snap.commands["ghost-comp-tool"].providers[0].state, "missing", "L4: 未安装组件即便在 extOff 里也应标 missing");
  assert.equal(snap.commands["ghost-mod-tool"].providers[0].state, "missing", "L4: 未安装模块在 commands 中也应标 missing");

  // L4: 体积超限时拒绝写入并保留既有快照
  const oversized = publishToolSnapshot({
    prefix: fakeUsr, intentsPath: intentsFile, outPath: snapPath,
    offOverride: { comp: [], mod: [] }, maxBytes: 128,
  });
  assert.equal(oversized.ok, false);
  assert.equal(oversized.error, "snapshot_too_large");

  const ccTools = path.join(REPO, "android", "assets", "bin", "cc-tools.mjs");
  const rMod = spawnSync(process.execPath, [ccTools, "which", "my-mod-tool"], {
    env: { ...process.env, PATH: fakeBin, CCAPP_TOOL_SNAPSHOT: snapPath }, encoding: "utf8",
  });
  assert.equal(rMod.status, 0, rMod.stderr);
  const jMod = JSON.parse(rMod.stdout);
  assert.equal(jMod.resolution, "resolved");
  assert.equal(jMod.providers.find((p) => p.id === "extra-mod")?.state, "installed");

  const rComp = spawnSync(process.execPath, [ccTools, "which", "my-comp-tool"], {
    env: { ...process.env, PATH: fakeBin, CCAPP_TOOL_SNAPSHOT: snapPath }, encoding: "utf8",
  });
  assert.equal(rComp.status, 0, rComp.stderr);
  const jComp = JSON.parse(rComp.stdout);
  assert.equal(jComp.resolution, "unavailable", "已停用组件命令不得按可用上报");
  assert.equal(jComp.blockedByDisabledProvider, true);
});

// 6. 常用指令与内置命令重名校验忽略大小写 + caps.mjs permRules 不读 AGY 忽略的 .claude/settings.json
test("commands.mjs 重名校验忽略大小写；caps.mjs permRules 不再虚报 .claude/settings.json", async () => {
  const srv = http.createServer(async (req, res) => {
    const u = new URL(req.url, "http://127.0.0.1");
    if ((await commandRoutes(() => ["clear", "model", "plan"])(req, res, u, u.pathname)) !== NEXT) return;
    res.writeHead(404).end();
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  const base = `http://127.0.0.1:${srv.address().port}`;
  try {
    const r = await fetch(`${base}/api/commands/save`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ scope: "user", name: "MODEL", body: "hello", fresh: true }),
    }).then((x) => x.json());
    assert.equal(r.ok, false);
    assert.match(r.message, /重名/);
  } finally {
    srv.close();
  }

  // caps.mjs 不应扫描 ~/.claude/settings.json 的 permissions，仅反映 SETTINGS.allowedTools/disallowedTools
  put(H(".claude", "settings.json"), JSON.stringify({ permissions: { allow: ["FakeClaudeAllow"], deny: ["FakeClaudeDeny"] } }));
  const prevAllowed = SETTINGS.allowedTools;
  const prevDisallowed = SETTINGS.disallowedTools;
  try {
    SETTINGS.allowedTools = ["read_file"];
    SETTINGS.disallowedTools = ["run_command"];
    const caps = buildCapabilities();
    assert.deepEqual(caps.rules.allow, ["read_file"]);
    assert.deepEqual(caps.rules.deny, ["run_command"]);
    assert.deepEqual(caps.rules.ask, []);
  } finally {
    SETTINGS.allowedTools = prevAllowed;
    SETTINGS.disallowedTools = prevDisallowed;
  }
});

// 7. L1: POST /api/ext/skills/import 真实 HTTP 正常导入与客户端中途断连取消行为测试
function makeStoredZip(entries) {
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

test("L1: POST /api/ext/skills/import 真实 HTTP 正常导入并处理中途断连取消而不崩", async () => {
  const serverErrors = [];
  const srv = http.createServer(async (req, res) => {
    try {
      const u = new URL(req.url, "http://127.0.0.1");
      if ((await routeExtensions(req, res, u, u.pathname)) !== NEXT) return;
      res.writeHead(404).end();
    } catch (e) {
      serverErrors.push(e);
      if (!res.writableEnded && !res.destroyed) res.writeHead(500).end();
    }
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  const { port } = srv.address();
  try {
    // 7a) 正常 HTTP 导入技能包
    const okZip = makeStoredZip([
      { name: "l1-http-ok/SKILL.md", data: "---\nname: l1-http-ok\ndescription: ok\n---\nhi\n" },
    ]);
    const okRes = await fetch(`http://127.0.0.1:${port}/api/ext/skills/import`, {
      method: "POST", body: okZip,
    }).then((r) => r.json());
    assert.equal(okRes.ok, true, JSON.stringify(okRes));
    assert.deepEqual(okRes.dirs, ["l1-http-ok"]);
    assert.equal(fs.existsSync(H(".gemini", "config", "skills", "l1-http-ok", "SKILL.md")), true);

    // 7b) 中途客户端强断：服务端 readBodyBuf 收到 AbortSignal 安静退出，不写半截目录也不抛未捕获异常
    const abortZip = makeStoredZip([
      { name: "l1-http-abort/SKILL.md", data: "---\nname: l1-http-abort\n---\nabort\n" },
    ]);
    await new Promise((resolve) => {
      const cReq = http.request({
        hostname: "127.0.0.1", port, path: "/api/ext/skills/import", method: "POST",
        headers: { "content-length": String(abortZip.length) },
      });
      cReq.on("error", () => resolve());
      cReq.write(abortZip.subarray(0, Math.floor(abortZip.length / 2)));
      setTimeout(() => { cReq.destroy(); setTimeout(resolve, 60); }, 25);
    });
    assert.equal(serverErrors.length, 0, `断连不应触发服务端异常: ${serverErrors.map((e) => e.message).join("; ")}`);
    assert.equal(fs.existsSync(H(".gemini", "config", "skills", "l1-http-abort")), false, "中途断连绝不可留下半截技能目录");

    // 7c) 断连后同一服务仍健康响应后续请求
    const probe = await fetch(`http://127.0.0.1:${port}/api/ext/off`).then((r) => r.json());
    assert.ok(Array.isArray(probe.comp));
  } finally {
    srv.close();
  }
});

// 8. H04 + H05 + H06：ACP 驱逐精密时序回归（首包前窗口与末 shell 唤醒、前台封账延迟回放、同会话新消息退役保活与降权覆盖）
test("H04+H05+H06: ACP 驱逐首包前唤醒、延迟队列封账回放与同会话退役保活不误杀子代理", async () => {
  ACP_POOL.clear();
  ACP_RETIRED_ENTRIES.clear();
  ACP_LIVE_CLIENTS.clear();

  // 8a) H04：最后一个被监听 shell 自然退出时 onBgWake 先于静默回收，首包前窗口打开 burst 收齐两帧正文且只关闭一次
  const sidH04 = "s-h04-preframe";
  let closeCount4 = 0, wakeCount4 = 0;
  const persisted4 = [];
  const pub4 = [];
  const client4 = { closed: false, child: { pid: 12345, exitCode: null, signalCode: null }, close() { this.closed = true; closeCount4++; }, notify() {} };
  const entry4 = {
    sessionId: sidH04, key: "k-h04", client: client4, busy: false,
    idleBurstActive: false, idleRun: null, bgTasks: new Map([["sh-last", { id: "sh-last", type: "shell", childKey: "999999:1" }]]),
    acpAgents: new Map(), knownToolIds: new Set(), nudgedBgTasks: new Set(),
  };
  const reg4 = registerAcpPoolEntry(sidH04, entry4);
  evictAcpPoolForExtChange({ reason: "h04-test" });
  assert.equal(entry4.evictWhenQuiet, true);
  let burstCtrl4 = null;
  const watcher4 = createAcpIdleWatcher({
    entry: entry4, sessionId: sidH04, mountEpoch: reg4.epoch,
    allowBgWake: true, bgPollMs: 20, bgGraceMs: 0,
    probeBgShell: () => false, isPidAlive: () => false, listChildren: () => [],
    hasActiveForegroundRun: () => false,
    hasActiveIdleBurst: () => Boolean(entry4.idleBurstActive || entry4.idleBurstOpening || burstCtrl4?.hasPendingWork?.()),
    onBgWake: () => {
      wakeCount4++;
      // 模拟 shell 退出触发模型无通知续写：两帧正文先后到达
      burstCtrl4.handleNotification("session/update", {
        sessionId: sidH04, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "first-" } },
      });
      setTimeout(() => {
        burstCtrl4.handleNotification("session/update", {
          sessionId: sidH04, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "second" } },
        });
      }, 15);
    },
  });
  burstCtrl4 = createAcpIdleBurstController({
    entry: entry4, sessionId: sidH04, mountEpoch: reg4.epoch,
    defaultDebounceMs: 45, multiStepDebounceMs: 45, toolDebounceMs: 45,
    hasActiveForegroundRun: () => false,
    publishEvent: (ev) => pub4.push(ev),
    persistAssistantOnly: (payload) => persisted4.push(payload.assistantText),
    pruneExitedWatchShells: () => watcher4.pruneExitedWatchShells(),
  });
  // 启动真实 bgShellWatch 定时轮询：最后 shell 退出时 onBgWake 必须先打开 burst，绝不可在首帧前关停进程
  assert.equal(watcher4.armBgShellWatch(), true);
  for (let i = 0; i < 60 && !client4.closed; i++) await new Promise((r) => setTimeout(r, 20));
  watcher4.stop();
  assert.equal(wakeCount4, 1, "H04: 最后 shell 退出必须准确触发一次补唤醒");
  assert.equal(closeCount4, 1, "H04: 收尾后必须且仅关闭一次");
  assert.equal(persisted4.at(-1), "first-second", "H04: 两帧正文必须完整持久化，不得截断");
  assert.equal(pub4.find((e) => e.type === "run_end")?.resultText, "first-second");

  // 8b) H05：前台封账门闸关闭期间收到两帧 session/update → 延迟队列非空阻止驱逐，放行后完整回放持久化再关闭一次
  const sidH05 = "s-h05-deferred";
  let fgActive = true, closeCount5 = 0;
  const persisted5 = [];
  const client5 = { closed: false, child: null, close() { this.closed = true; closeCount5++; }, notify() {} };
  const entry5 = {
    sessionId: sidH05, key: "k-h05", client: client5, busy: false,
    idleBurstActive: false, idleRun: null, bgTasks: new Map(), acpAgents: new Map(), knownToolIds: new Set(),
  };
  const reg5 = registerAcpPoolEntry(sidH05, entry5);
  const ctrl5 = createAcpIdleBurstController({
    entry: entry5, sessionId: sidH05, mountEpoch: reg5.epoch,
    defaultDebounceMs: 40, multiStepDebounceMs: 40, toolDebounceMs: 40,
    hasActiveForegroundRun: () => fgActive,
    publishEvent: () => {},
    persistAssistantOnly: (payload) => persisted5.push(payload.assistantText),
  });
  entry5.releaseIdleGate = () => ctrl5.releaseIdleGate();
  entry5.hasPendingIdleWork = () => ctrl5.hasPendingWork();
  ctrl5.handleNotification("session/update", {
    sessionId: sidH05, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "def1-" } },
  });
  ctrl5.handleNotification("session/update", {
    sessionId: sidH05, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "def2" } },
  });
  assert.equal(entry5.idleDeferredCount, 2, "H05: 前台门闸未开时通知应进入 deferred 队列");
  const ev5 = evictAcpPoolForExtChange({ reason: "h05-test" });
  assert.equal(ev5.deferred, 1, "H05: 存在待回放通知时应延迟驱逐而非立关");
  assert.equal(closeAcpEntryIfQuietAndMarked(sidH05, entry5), false, "H05: 待回放未空前绝不可静默关停");
  assert.equal(client5.closed, false);

  // 前台封账完成释放门闸：回放两帧并完整持久化，然后仅关闭一次
  fgActive = false;
  releaseAcpIdleGate(sidH05);
  for (let i = 0; i < 40 && !client5.closed; i++) await new Promise((r) => setTimeout(r, 20));
  assert.equal(persisted5.at(-1), "def1-def2", "H05: 延迟队列两帧必须完整回放并持久化");
  assert.equal(closeCount5, 1, "H05: 回放收口后必须仅关闭一次");

  // 8c) H06：evictWhenQuiet 项带运行中子代理与 monitor 时同会话来新消息 → 移入退役集合保活、不杀子代理、降权照常生效、归零单次销毁
  const sidH06 = "s-h06-retired";
  let closeCount6 = 0;
  const clampCalls6 = [];
  const client6 = {
    closed: false, child: null,
    close() { this.closed = true; closeCount6++; },
    notify() {},
    request(method, params) { if (method === "session/set_mode") clampCalls6.push(params); return Promise.resolve({}); },
  };
  const entry6 = {
    sessionId: sidH06, key: "k-h06", client: client6, busy: false,
    bgTasks: new Map([["m1", { id: "m1", type: "monitor" }]]),
    acpAgents: new Map([["ag1", { id: "ag1", name: "sub", status: "running" }]]),
    permMode: "acceptEdits", appliedPermMode: "acceptEdits",
    modes: { availableModes: [{ id: "default" }, { id: "acceptEdits" }] },
  };
  registerAcpPoolEntry(sidH06, entry6);
  evictAcpPoolForExtChange({ reason: "h06-test" });
  assert.equal(entry6.evictWhenQuiet, true);

  // 同会话新回合借池：不应强杀带有限后台任务的旧进程，应移入退役集合保活
  const borrow6 = borrowAcpPoolEntry(sidH06, "k-h06");
  assert.equal(borrow6.reused, false);
  assert.equal(borrow6.retired, true, "H06: 含有限后台任务的 evictWhenQuiet 项应移入退役集合而非强杀");
  assert.equal(client6.closed, false, "H06: 退役保活项绝不可被借池逻辑强杀");
  assert.equal(ACP_POOL.has(sidH06), false, "活跃槽位已释放供新回合冷启");
  assert.equal(ACP_RETIRED_ENTRIES.has(entry6), true);
  assert.equal(hasAcpIdleBurst(sidH06), true, "H06: 队列检查应感知退役项的有限后台工作");

  // 权限降权必须覆盖退役集合中的运行项
  setAcpPoolPermMode("default", { clampOnly: true });
  await new Promise((r) => setTimeout(r, 15));
  assert.equal(clampCalls6.length, 1, "H06: 安全降权必须同样送达退役保活项");

  // 停掉 monitor 后子代理仍在运行，保持存活；再停子代理后归零即单次销毁并移出退役集合
  assert.equal(stopAcpBgTask(sidH06, "m1"), true);
  assert.equal(client6.closed, false, "子代理仍在运行，不应提前销毁");
  assert.equal(stopAcpBgTask(sidH06, "ag1"), true);
  assert.equal(closeCount6, 1, "H06: 退役项全部有限后台归零后应立即且仅销毁一次");
  assert.equal(ACP_RETIRED_ENTRIES.has(entry6), false);

  // 8d) H04(Case A)：首帧直接到达 openIdleBurst 同步摘除最后一个已退出 shell，期间绝不可同步关池，第二帧完整送达且零残留计时器
  const sidH04Direct = "s-h04-direct-first-frame";
  let closeCount4Direct = 0;
  const persisted4Direct = [];
  const pub4Direct = [];
  const client4Direct = { closed: false, child: { pid: 22345, exitCode: null, signalCode: null }, close() { this.closed = true; closeCount4Direct++; }, notify() {} };
  const entry4Direct = {
    sessionId: sidH04Direct, key: "k-h04d", client: client4Direct, busy: false,
    idleBurstActive: false, idleRun: null, bgTasks: new Map([["sh-direct", { id: "sh-direct", type: "shell", childKey: "888888:1" }]]),
    acpAgents: new Map(), knownToolIds: new Set(), nudgedBgTasks: new Set(),
  };
  const reg4Direct = registerAcpPoolEntry(sidH04Direct, entry4Direct);
  evictAcpPoolForExtChange({ reason: "h04-direct-frame" });
  const watcher4Direct = createAcpIdleWatcher({
    entry: entry4Direct, sessionId: sidH04Direct, mountEpoch: reg4Direct.epoch,
    probeBgShell: () => ({ active: false }), isPidAlive: () => false, listChildren: () => [],
    hasActiveForegroundRun: () => false,
    hasActiveIdleBurst: () => Boolean(entry4Direct.idleBurstActive || entry4Direct.idleBurstOpening),
  });
  const burstCtrl4Direct = createAcpIdleBurstController({
    entry: entry4Direct, sessionId: sidH04Direct, mountEpoch: reg4Direct.epoch,
    defaultDebounceMs: 35, multiStepDebounceMs: 35, toolDebounceMs: 35,
    hasActiveForegroundRun: () => false,
    publishEvent: (ev) => pub4Direct.push(ev),
    persistAssistantOnly: (payload) => persisted4Direct.push(payload.assistantText),
    pruneExitedWatchShells: () => watcher4Direct.pruneExitedWatchShells(),
  });
  burstCtrl4Direct.handleNotification("session/update", {
    sessionId: sidH04Direct, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "first-" } },
  });
  assert.equal(client4Direct.closed, false, "H04 Case A: 首帧清理最后 shell 期间绝不可同步关池");
  assert.equal(entry4Direct.idleBurstActive, true);
  assert.equal(ACP_POOL.get(sidH04Direct), entry4Direct, "H04 Case A: 首帧后 entry 必须仍在池中，不得脱离池");
  burstCtrl4Direct.handleNotification("session/update", {
    sessionId: sidH04Direct, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "second" } },
  });
  for (let i = 0; i < 40 && !client4Direct.closed; i++) await new Promise((r) => setTimeout(r, 20));
  assert.equal(persisted4Direct.at(-1), "first-second", "H04 Case A: 两帧正文必须完整持久化");
  assert.equal(pub4Direct.find((e) => e.type === "run_end")?.resultText, "first-second");
  assert.equal(closeCount4Direct, 1, "H04 Case A: 收尾后必须仅关闭一次");
  assert.equal(watcher4Direct.stopped, true, "H04 Case A: 退出后观察器必须全部停干净无残留定时器");

  // 8e) H06：watcher tryEvictQuiet 关池必须触发 onAcpIdleSettled 唤醒队列；无期限持久 monitor 不得无限阻塞队列但仍退役保活
  const settledSids = [];
  onAcpIdleSettled((sid) => settledSids.push(sid));
  const sidWakeQ = "s-h06-watch-wake";
  const wqClient = { closed: false, child: null, close() { this.closed = true; } };
  const wqEntry = {
    sessionId: sidWakeQ, key: "k-wq", client: wqClient, busy: false,
    bgTasks: new Map([["fin-m", { id: "fin-m", type: "monitor", oneShot: true, expiresAt: Date.now() - 500 }]]),
    acpAgents: new Map(),
  };
  const wqReg = registerAcpPoolEntry(sidWakeQ, wqEntry);
  evictAcpPoolForExtChange({ reason: "h06-watch-wake" });
  assert.equal(hasAcpIdleBurst(sidWakeQ), true, "有限 monitor 排空期应延后派发");
  const wqWatcher = createAcpIdleWatcher({
    entry: wqEntry, sessionId: sidWakeQ, mountEpoch: wqReg.epoch, activeBgPollMs: 120,
    hasActiveForegroundRun: () => false, hasActiveIdleBurst: () => false,
  });
  wqWatcher.armPoolBgWatch();
  for (let i = 0; i < 30 && (!wqClient.closed || !settledSids.includes(sidWakeQ)); i++) await new Promise((r) => setTimeout(r, 25));
  wqWatcher.stop();
  assert.equal(wqClient.closed, true, "有限 monitor 过期归零后应回收");
  assert.equal(settledSids.includes(sidWakeQ), true, "H06: tryEvictQuiet 关闭排空项后必须通知 onAcpIdleSettled 唤醒等待队列");

  const sidPersistMon = "s-h06-persist-mon";
  const pmClient = { closed: false, child: null, close() { this.closed = true; } };
  const pmEntry = {
    sessionId: sidPersistMon, key: "k-pm", client: pmClient, busy: false,
    bgTasks: new Map([["pm-1", { id: "pm-1", type: "monitor" }]]), // 无期限持续 monitor
    acpAgents: new Map(),
  };
  registerAcpPoolEntry(sidPersistMon, pmEntry);
  evictAcpPoolForExtChange({ reason: "h06-persist-mon" });
  assert.equal(hasAcpIdleBurst(sidPersistMon), false, "H06: 无期限持久 monitor 不得无限期阻塞队列派发");
  const pmBorrow = borrowAcpPoolEntry(sidPersistMon, "k-pm");
  assert.equal(pmBorrow.retired, true, "H06: 新消息借池时持久 monitor 进程应退役保活而非误杀");
  assert.equal(pmClient.closed, false);

  ACP_POOL.clear();
  ACP_RETIRED_ENTRIES.clear();
  ACP_LIVE_CLIENTS.clear();
});

// 9. H07 + H03（AGY）：同 ID 并发与反向操作串行 + 三方对拍 + 组件 MCP 改名不误伤用户同名 HTTP + 卸载失败保留可重试记录
test("H07+H03(AGY): 同 ID 并发串行三方一致、组件 MCP 改名防误伤用户同名 HTTP、MCP 删失败保留重试态", async () => {
  fs.mkdirSync(COMP_DIR, { recursive: true });
  const dkBase = (() => { try { return JSON.parse(fs.readFileSync(path.join(PREFIX, ".devkit-ok"), "utf8")).sha256; } catch { return "dk-test"; } })();

  // 9a) H07：同 ID 两次并发停用，第一次 CLI 失败回滚，第二次成功 → 最终 extOff 与 tool-snapshot.json 均与最后成功操作一致
  const binSame = path.join(PREFIX, "bin", "same-id-mcp");
  put(binSame, "#!/bin/sh\nexit 0\n");
  assert.equal(_compForTest.compWriteRecord("comp-same-id", {
    id: "comp-same-id", state: "ok", base: dkBase, version: "1.0.0",
    bin: ["same-id-mcp"], files: ["bin/same-id-mcp"], shared: [],
    mcp: "same-id-mcp", mcpTarget: binSame, mcpBin: "same-id-mcp",
  }), true);
  put(H(".gemini", "config", "mcp_config.json"), JSON.stringify({ mcpServers: { "same-id-mcp": { command: binSame } } }));
  saveExtOff({ comp: [], mod: [], mcp: {} });
  fs.writeFileSync(failDisableOnceFile, "1\n");

  const [s1, s2] = await Promise.all([
    _extForTest.setOff("comp", "comp-same-id", false),
    _extForTest.setOff("comp", "comp-same-id", false),
  ]);
  assert.equal(s1.ok, false, "首次停用应因模拟 CLI 失败返回 false");
  assert.equal(s2.ok, true, "第二次排队停用应成功");
  assert.equal(extOff().comp.includes("comp-same-id"), true, "最终 extOff 必须停用 comp-same-id");

  // 反向并发：先关后开，串行队列保证最终态匹配最后一次操作（启用）
  const [opp1, opp2] = await Promise.all([
    _extForTest.setOff("comp", "comp-same-id", false),
    _extForTest.setOff("comp", "comp-same-id", true),
  ]);
  assert.equal(opp1.ok, true);
  assert.equal(opp2.ok, true);
  assert.equal(extOff().comp.includes("comp-same-id"), false, "反向并发后最终态应为启用");

  // 9b) H03（AGY）：组件 MCP 改名后用户同名新建 HTTP，组件停用/卸载只操作改名后的归属项，绝不误伤用户 HTTP
  const binH03 = path.join(PREFIX, "bin", "h03-agy-bin");
  put(binH03, "#!/bin/sh\nexit 0\n");
  assert.equal(_compForTest.compWriteRecord("comp-h03-agy", {
    id: "comp-h03-agy", state: "ok", base: dkBase, version: "1.0.0",
    bin: ["h03-agy-bin"], files: ["bin/h03-agy-bin"], shared: [],
    mcp: "agy-bundled", mcpTarget: binH03, mcpBin: "h03-agy-bin",
  }), true);
  put(H(".gemini", "config", "mcp_config.json"), JSON.stringify({ mcpServers: { "agy-bundled": { command: binH03 } } }));

  const edRen = await editMcp({ name: "agy-bundled", newName: "agy-renamed", transport: "stdio", target: binH03 });
  assert.equal(edRen.ok, true, JSON.stringify(edRen));
  assert.equal(readCompRecordFileStrict(path.join(COMP_DIR, "comp-h03-agy.json")).rec?.mcp, "agy-renamed");

  // 用户在 mcp_config.json 中以原名 agy-bundled 新建 HTTP MCP
  const cfgObj = JSON.parse(fs.readFileSync(H(".gemini", "config", "mcp_config.json"), "utf8"));
  cfgObj.mcpServers["agy-bundled"] = { serverUrl: "https://user.example.com/mcp" };
  put(H(".gemini", "config", "mcp_config.json"), JSON.stringify(cfgObj, null, 2));

  resetArgv();
  assert.equal((await _extForTest.setOff("comp", "comp-h03-agy", false)).ok, true);
  const disableCalls = readCalls().filter((c) => c[0] === "mcp" && c[1] === "disable");
  assert.ok(disableCalls.some((c) => c[2] === "agy-renamed"), "停用应命中组件改名后的 agy-renamed");
  assert.equal(disableCalls.some((c) => c[2] === "agy-bundled"), false, "停用绝不可误伤用户同名 HTTP agy-bundled");

  // 9c) H03：卸载时 owned MCP 删除失败 → 保留 state=removing + mcpPendingRemove=true 记录供重试，重试成功后删记录
  fs.writeFileSync(failRemoveFlagFile, "1\n");
  const rmFail = await compRemove("comp-h03-agy");
  assert.equal(rmFail.ok, false, "MCP 删除失败时 compRemove 必须返回失败");
  const pendingRec = readCompRecordFileStrict(path.join(COMP_DIR, "comp-h03-agy.json")).rec;
  assert.ok(pendingRec && pendingRec.state === "removing" && pendingRec.mcpPendingRemove === true, "失败后应保留可重试的 removing 记录");

  fs.rmSync(failRemoveFlagFile, { force: true });
  resetArgv();
  const rmRetry = await compRemove("comp-h03-agy");
  assert.equal(rmRetry.ok, true, JSON.stringify(rmRetry));
  assert.equal(fs.existsSync(path.join(COMP_DIR, "comp-h03-agy.json")), false, "重试成功后应清理组件记录");
  assert.equal(JSON.parse(fs.readFileSync(H(".gemini", "config", "mcp_config.json"), "utf8")).mcpServers["agy-bundled"].serverUrl, "https://user.example.com/mcp");

  // 9d) H03：旧版组件记录仅含 files:["bin/..."]（无 mcpTarget/mcpBin）首次卸载因 MCP 失败进入 removing 后，
  // 即使后续同名被用户 stdio MCP 占领，重试卸载仍必须按保留的 mcpOwnedTargets 精准识别归属并跳过用户 stdio MCP
  const binLegacy = path.join(PREFIX, "bin", "h03-leg-bin");
  put(binLegacy, "#!/bin/sh\nexit 0\n");
  assert.equal(_compForTest.compWriteRecord("comp-h03-legacy", {
    id: "comp-h03-legacy", state: "ok", base: dkBase, version: "1.0.0",
    bin: [], files: ["bin/h03-leg-bin"], shared: [], mcp: "leg-mcp",
  }), true);
  put(H(".gemini", "config", "mcp_config.json"), JSON.stringify({ mcpServers: { "leg-mcp": { command: binLegacy } } }));
  fs.writeFileSync(failRemoveFlagFile, "1\n");
  const legFail = await compRemove("comp-h03-legacy");
  assert.equal(legFail.ok, false);
  const legPending = readCompRecordFileStrict(path.join(COMP_DIR, "comp-h03-legacy.json")).rec;
  assert.ok(legPending && Array.isArray(legPending.mcpOwnedTargets) && legPending.mcpOwnedTargets.includes(binLegacy),
    "首次卸载写 removing 记录时必须保留从 files 派生的 mcpOwnedTargets");
  // 重试前用户把 leg-mcp 换成了自己的 stdio MCP
  put(H(".gemini", "config", "mcp_config.json"), JSON.stringify({ mcpServers: { "leg-mcp": { command: "node", args: ["user-own-stdio.mjs"] } } }));
  fs.rmSync(failRemoveFlagFile, { force: true });
  resetArgv();
  const legRetry = await compRemove("comp-h03-legacy");
  assert.equal(legRetry.ok, true, JSON.stringify(legRetry));
  assert.equal(readCalls().some((c) => c[0] === "mcp" && c[1] === "remove" && c[2] === "leg-mcp"), false,
    "H03: 重试卸载绝不可按名误删已变成用户 stdio 定义的同名 MCP");

  fs.rmSync(binSame, { force: true });
  fs.rmSync(binH03, { force: true });
  fs.rmSync(binLegacy, { force: true });
});

// 10. M08：2.35 MiB 合法大组件记录纳入快照且停用命令被拦；损坏记录令快照标 incomplete，cc-tools 不把无归属 PATH 命中误报为 resolved
test("M08: 2.35 MiB 大组件记录完整入快照并拦停用命令；损坏记录标 incomplete 防止 cc-tools 误报 resolved", () => {
  const m08Dir = path.join(tmpRoot, "m08-snap");
  const fakeUsr = path.join(m08Dir, "usr");
  const fakeBin = path.join(fakeUsr, "bin");
  const fakeCompDir = path.join(m08Dir, "components");
  fs.mkdirSync(fakeBin, { recursive: true });
  fs.mkdirSync(fakeCompDir, { recursive: true });

  fs.writeFileSync(path.join(fakeBin, "huge-tool"), "#!/bin/sh\nexit 0\n", { mode: 0o755 });
  fs.writeFileSync(path.join(fakeBin, "mystery-tool"), "#!/bin/sh\nexit 0\n", { mode: 0o755 });

  // 构造 22,000 个较长文件路径（~2.45 MiB，超过旧 2 MiB 上限但在新 8 MiB 上限内）
  const hugeFiles = ["bin/huge-tool"];
  for (let i = 0; i < 22000; i++) {
    hugeFiles.push(`share/huge-comp/bundled-assets-pack/category-bucket-${String(i % 100).padStart(2, "0")}/nested-module-resource-item-${String(i).padStart(6, "0")}.dat`);
  }
  const hugeRecPath = path.join(fakeCompDir, "huge-comp.json");
  put(hugeRecPath, JSON.stringify({ id: "huge-comp", version: "1.0.0", state: "ok", bin: ["huge-tool"], files: hugeFiles }));
  const hugeBytes = fs.statSync(hugeRecPath).size;
  assert.ok(hugeBytes > 2 * 1024 * 1024 && hugeBytes < 8 * 1024 * 1024, `测试记录应在 2-8 MiB 区间，实际=${hugeBytes}`);

  const intentsPath = path.join(m08Dir, "intents.json");
  put(intentsPath, JSON.stringify({ intents: {}, commands: {} }));
  const snapPath = path.join(m08Dir, "tool-snapshot.json");

  const pub1 = publishToolSnapshot({ prefix: fakeUsr, intentsPath, outPath: snapPath, offOverride: { comp: ["huge-comp"], mod: [] } });
  assert.equal(pub1.ok, true, JSON.stringify(pub1));
  const snap1 = JSON.parse(fs.readFileSync(snapPath, "utf8"));
  assert.equal(snap1.incomplete, undefined, "全部记录合法时不应标 incomplete");
  assert.equal(snap1.components["huge-comp"]?.state, "disabled", "M08: 2.35 MiB 合法记录必须纳入快照并标 disabled");

  const ccTools = path.join(REPO, "android", "assets", "bin", "cc-tools.mjs");
  const rHuge = spawnSync(process.execPath, [ccTools, "which", "huge-tool"], {
    env: { ...process.env, PATH: fakeBin, CCAPP_TOOL_SNAPSHOT: snapPath }, encoding: "utf8",
  });
  assert.equal(rHuge.status, 0, rHuge.stderr);
  const jHuge = JSON.parse(rHuge.stdout);
  assert.equal(jHuge.resolution, "unavailable", "M08: 大记录停用组件命令必须报 unavailable");
  assert.equal(jHuge.blockedByDisabledProvider, true);

  // 写入一条损坏组件记录 → 快照必须标 incomplete:true，且 cc-tools 不得将无归属 PATH 命中报成 resolved
  put(path.join(fakeCompDir, "corrupt-comp.json"), "{broken json");
  const pub2 = publishToolSnapshot({ prefix: fakeUsr, intentsPath, outPath: snapPath, offOverride: { comp: ["huge-comp"], mod: [] } });
  assert.equal(pub2.ok, true, JSON.stringify(pub2));
  const snap2 = JSON.parse(fs.readFileSync(snapPath, "utf8"));
  assert.equal(snap2.incomplete, true, "存在损坏组件记录时快照必须标 incomplete:true");
  assert.ok(snap2.incompleteComponents?.some((x) => x.id === "corrupt-comp"));

  const rMystery = spawnSync(process.execPath, [ccTools, "which", "mystery-tool"], {
    env: { ...process.env, PATH: fakeBin, CCAPP_TOOL_SNAPSHOT: snapPath }, encoding: "utf8",
  });
  assert.equal(rMystery.status, 0, rMystery.stderr);
  const jMystery = JSON.parse(rMystery.stdout);
  assert.equal(jMystery.resolution, "unknown", "M08: 快照不完整时无归属 PATH 命中绝不可报为 resolved");
  assert.equal(jMystery.resolvedPath, null);
  assert.equal(jMystery.unverifiedByIncompleteSnapshot, true);

  // 静态字典中引用了损坏组件（corrupt-comp）所拥有的命令：停用时应 unavailable，未停用但损坏时应 unknown，均不得误报 resolved
  fs.writeFileSync(path.join(fakeBin, "static-corrupt-tool"), "#!/bin/sh\nexit 0\n", { mode: 0o755 });
  put(intentsPath, JSON.stringify({
    intents: { demo: ["static-corrupt-tool"] },
    commands: { "static-corrupt-tool": { providers: [{ kind: "component", id: "corrupt-comp" }] } },
  }));
  assert.equal(publishToolSnapshot({ prefix: fakeUsr, intentsPath, outPath: snapPath, offOverride: { comp: ["corrupt-comp"], mod: [] } }).ok, true);
  const jStaticDis = JSON.parse(spawnSync(process.execPath, [ccTools, "which", "static-corrupt-tool"], {
    env: { ...process.env, PATH: fakeBin, CCAPP_TOOL_SNAPSHOT: snapPath }, encoding: "utf8",
  }).stdout);
  assert.equal(jStaticDis.resolution, "unavailable", "M08: 静态字典引用已停用且记录损坏的组件时必须拦截为 unavailable");
  assert.equal(jStaticDis.blockedByDisabledProvider, true);

  assert.equal(publishToolSnapshot({ prefix: fakeUsr, intentsPath, outPath: snapPath, offOverride: { comp: [], mod: [] } }).ok, true);
  const jStaticUnk = JSON.parse(spawnSync(process.execPath, [ccTools, "which", "static-corrupt-tool"], {
    env: { ...process.env, PATH: fakeBin, CCAPP_TOOL_SNAPSHOT: snapPath }, encoding: "utf8",
  }).stdout);
  assert.equal(jStaticUnk.resolution, "unknown", "M08: 静态字典引用记录损坏组件且未确认安装时不得误报 resolved");
  assert.equal(jStaticUnk.resolvedPath, null);
  assert.equal(jStaticUnk.unverifiedByIncompleteSnapshot, true);
});

// 11. M01 + M05（AGY）：stdio -> http -> stdio 写原生 serverUrl 并保留未知字段；损坏 mcp_config.json 不误报 notFound:true
test("M01+M05(AGY): stdio->http->stdio 写原生 serverUrl 保扩展字段；损坏配置报 transientError 而非 notFound", async () => {
  put(H(".gemini", "config", "mcp_config.json"), JSON.stringify({
    mcpServers: {
      conv: { command: "node", args: ["srv.mjs"], env: { API_KEY: "k1" }, timeout: 45, oauth: { clientId: "cid" } },
    },
  }, null, 2));

  // stdio -> http：必须写原生 serverUrl（而非 url），清理 command/args/env，保留 timeout/oauth
  const toHttp = await editMcp({
    name: "conv", transport: "http", target: "https://native.example.com/mcp",
    headers: ["Authorization: Bearer tok"], dropEnv: [], dropHeaders: [],
  });
  assert.equal(toHttp.ok, true, JSON.stringify(toHttp));
  const afterHttp = JSON.parse(fs.readFileSync(H(".gemini", "config", "mcp_config.json"), "utf8")).mcpServers.conv;
  assert.equal(afterHttp.serverUrl, "https://native.example.com/mcp", "M01: stdio->http 必须写原生 serverUrl");
  assert.equal(afterHttp.url, undefined, "M01: stdio->http 不应写旧键 url");
  assert.equal(afterHttp.command, undefined);
  assert.equal(afterHttp.env, undefined);
  assert.deepEqual(afterHttp.headers, { Authorization: "Bearer tok" });
  assert.equal(afterHttp.timeout, 45);
  assert.deepEqual(afterHttp.oauth, { clientId: "cid" });

  // http -> stdio：清理 serverUrl/headers，写回 command/args/env，保留 timeout/oauth
  const toStdio = await editMcp({
    name: "conv", transport: "stdio", target: "node srv2.mjs",
    env: ["NEW_ENV=1"], dropEnv: [], dropHeaders: [],
  });
  assert.equal(toStdio.ok, true, JSON.stringify(toStdio));
  const afterStdio = JSON.parse(fs.readFileSync(H(".gemini", "config", "mcp_config.json"), "utf8")).mcpServers.conv;
  assert.equal(afterStdio.command, "node");
  assert.deepEqual(afterStdio.args, ["srv2.mjs"]);
  assert.deepEqual(afterStdio.env, { NEW_ENV: "1" });
  assert.equal(afterStdio.serverUrl, undefined);
  assert.equal(afterStdio.url, undefined);
  assert.equal(afterStdio.headers, undefined);
  assert.equal(afterStdio.timeout, 45);

  // M05：损坏 mcp_config.json → getMcp / editMcp / disableMcp 均绝不可误报 notFound:true，应报 transientError:true
  put(H(".gemini", "config", "mcp_config.json"), "{not-valid-json");
  const badGet = await getMcp({ name: "conv" });
  assert.equal(badGet.ok, false);
  assert.equal(badGet.notFound, false, "M05: 配置损坏/读取异常不得误报 notFound:true");
  assert.equal(badGet.transientError, true);
  const badEdit = await editMcp({ name: "conv", transport: "http", target: "https://x.example.com/mcp" });
  assert.equal(badEdit.ok, false);
  assert.equal(badEdit.notFound, false);
  assert.equal(badEdit.transientError, true);
  const badPrecheck = await _extForTest.disableMcp("conv", { precheckOnly: true });
  assert.equal(badPrecheck.ok, false);
  assert.equal(badPrecheck.notFound, false);
  assert.equal(badPrecheck.transientError, true);

  // M01 真实隔离 AGY CLI 回读验收（显式传入 AGY_REAL_BIN 时运行，全程隔离临时 HOME，绝不触碰真实用户配置）
  const realAgyBin = String(process.env.AGY_REAL_BIN || "").trim();
  if (realAgyBin && fs.existsSync(realAgyBin)) {
    const isoHome = fs.mkdtempSync(path.join(tmpRoot, "agy-real-m01-"));
    const isoEnv = { ...process.env, HOME: isoHome, XDG_CONFIG_HOME: path.join(isoHome, ".config"), AGY_CLI_DISABLE_AUTO_UPDATE: "true", CCAPP_AGY: realAgyBin };
    const agyLauncher = (process.env.PATH || "").split(path.delimiter).filter(Boolean).map((d) => path.join(d, "agy")).find((f) => fs.existsSync(f)) || realAgyBin;
    const addR = spawnSync(agyLauncher, ["mcp", "add", "--type", "stdio", "real_conv", "--", "node", "srv.mjs"], { env: isoEnv, encoding: "utf8", timeout: 15000 });
    assert.equal(addR.status, 0, addR.stderr || addR.stdout);
    const realCfgPath = path.join(isoHome, ".gemini", "config", "mcp_config.json");
    const prevHome = CFG.home;
    CFG.home = isoHome;
    try {
      const convR = await editMcp({ name: "real_conv", transport: "http", target: "https://real-agy.example.com/mcp", headers: [], dropEnv: [], dropHeaders: [] });
      assert.equal(convR.ok, true, JSON.stringify(convR));
    } finally {
      CFG.home = prevHome;
    }
    const savedObj = JSON.parse(fs.readFileSync(realCfgPath, "utf8")).mcpServers.real_conv;
    assert.equal(savedObj.serverUrl, "https://real-agy.example.com/mcp", "真实 AGY 1.6.4 写盘必须使用 serverUrl");
    assert.equal(savedObj.url, undefined);
    const listR = spawnSync(agyLauncher, ["mcp", "list"], { env: isoEnv, encoding: "utf8", timeout: 15000 });
    assert.equal(listR.status, 0, listR.stderr);
    assert.match(listR.stdout, /real_conv\s+http\s+enabled\s+https:\/\/real-agy\.example\.com\/mcp/, "真实 AGY CLI 必须正确回读转换后的 HTTP serverUrl");
  }
});

// 12. M03：多技能 ZIP 两阶段导入 — 第二根暂存中断零半装、无残留暂存目录；提交后即使断连也在 finally 驱逐进程池且重复导入干净跳过
test("M03: 多技能 ZIP 暂存中止零半装且清暂存目录；提交后断连仍驱逐进程池且重复导入跳过已有技能", async () => {
  const skillsDest = H(".gemini", "config", "skills");
  const configDir = H(".gemini", "config");
  fs.mkdirSync(skillsDest, { recursive: true });

  // 12a) 确定性两阶段中止：在第一个技能 alpha 刚暂存完、第二个技能 beta 开始暂存时精确触发 AbortSignal → alpha 绝不落盘，零 .ccapp-skill-import-* 残留
  const bigBetaEntries = [
    { name: "m03-alpha/SKILL.md", data: "---\nname: m03-alpha\ndescription: a\n---\nhi\n" },
    { name: "m03-beta/SKILL.md", data: "---\nname: m03-beta\ndescription: b\n---\nhi\n" },
  ];
  for (let i = 0; i < 40; i++) bigBetaEntries.push({ name: `m03-beta/files/f${i}.txt`, data: `payload-${i}\n` });
  const bigTwoSkillZip = makeStoredZip(bigBetaEntries);
  const ac = new AbortController();
  const stagedSeen = [];
  await assert.rejects(
    () => importSkill(bigTwoSkillZip, {
      signal: ac.signal,
      onStaged: (dir) => { stagedSeen.push(dir); if (dir === "m03-alpha") ac.abort(new Error("mid-beta-disconnect")); },
    }),
    (err) => err?.name === "AbortError" || err?.code === "ABORT_ERR" || /mid-beta-disconnect/.test(String(err?.message || ""))
  );
  assert.deepEqual(stagedSeen, ["m03-alpha"], "必须确定性在 alpha 暂存完毕后、beta 阶段触发中止");
  assert.equal(fs.existsSync(path.join(skillsDest, "m03-alpha")), false, "M03: 第二根暂存取消绝不可留下 alpha 半装");
  assert.equal(fs.existsSync(path.join(skillsDest, "m03-beta")), false);
  assert.equal(fs.readdirSync(configDir).filter((n) => n.startsWith(".ccapp-skill-import-")).length, 0, "M03: 暂存目录必须清理干净");

  // 12a2) 提交阶段并发同名跳过：alpha 暂存后被并发占位跳过、beta 正常提交 → 跳过项的暂存目录也必须清理零残留
  const raceZip = makeStoredZip([
    { name: "m03-race-skip/SKILL.md", data: "---\nname: m03-race-skip\n---\nskip\n" },
    { name: "m03-race-ok/SKILL.md", data: "---\nname: m03-race-ok\n---\nok\n" },
  ]);
  const raceRes = await importSkill(raceZip, {
    onStaged: (dir) => {
      if (dir === "m03-race-ok") put(path.join(skillsDest, "m03-race-skip", "SKILL.md"), "---\nname: m03-race-skip\n---\npreexisting\n");
    },
  });
  assert.equal(raceRes.ok, true);
  assert.deepEqual(raceRes.dirs, ["m03-race-ok"]);
  assert.equal(raceRes.skipped.some((x) => x.name === "m03-race-skip"), true);
  assert.equal(fs.readdirSync(configDir).filter((n) => n.startsWith(".ccapp-skill-import-")).length, 0, "M03: 提交阶段跳过项的暂存目录不得泄漏");

  // 12b) 正常 HTTP 导入与提交后客户端提前断连：AGY 进程池在 finally 准确驱逐，重复导入干净跳过已有技能
  const twoSkillZip = makeStoredZip([
    { name: "m03-alpha/SKILL.md", data: "---\nname: m03-alpha\ndescription: a\n---\nhi\n" },
    { name: "m03-beta/SKILL.md", data: "---\nname: m03-beta\ndescription: b\n---\nhi\n" },
  ]);
  ACP_POOL.clear();
  let evictedByImport = 0;
  registerAcpPoolEntry("s-m03-evict", {
    sessionId: "s-m03-evict", key: "k-m03", busy: false, bgTasks: new Map(), acpAgents: new Map(),
    client: { closed: false, child: null, close() { this.closed = true; evictedByImport++; } },
  });
  const srv = http.createServer(async (req, res) => {
    const u = new URL(req.url, "http://127.0.0.1");
    if ((await routeExtensions(req, res, u, u.pathname)) !== NEXT) return;
    res.writeHead(404).end();
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  const { port } = srv.address();
  try {
    const r1 = await fetch(`http://127.0.0.1:${port}/api/ext/skills/import`, { method: "POST", body: twoSkillZip }).then((r) => r.json());
    assert.equal(r1.ok, true, JSON.stringify(r1));
    assert.deepEqual(r1.dirs.sort(), ["m03-alpha", "m03-beta"]);
    assert.equal(evictedByImport, 1, "M03: 导入落盘后必须驱逐常驻 ACP 进程池一次");

    // 重复导入：安全跳过已有目录并明确汇报原因
    const r2 = await fetch(`http://127.0.0.1:${port}/api/ext/skills/import`, { method: "POST", body: twoSkillZip }).then((r) => r.json());
    assert.equal(r2.ok, false, "全部跳过时返回 ok:false 并报告 skipped 原因");
    assert.match(r2.message || "", /m03-alpha/);
    assert.match(r2.message || "", /m03-beta/);

    // 提交后未读响应体即断开：仍不留残留且进程池驱逐生效
    const thirdZip = makeStoredZip([{ name: "m03-gamma/SKILL.md", data: "---\nname: m03-gamma\n---\ngamma\n" }]);
    let evictedAfterCommit = 0;
    registerAcpPoolEntry("s-m03-after-commit", {
      sessionId: "s-m03-after-commit", key: "k-m03-2", busy: false, bgTasks: new Map(), acpAgents: new Map(),
      client: { closed: false, child: null, close() { this.closed = true; evictedAfterCommit++; } },
    });
    await new Promise((resolve) => {
      const cReq = http.request({
        hostname: "127.0.0.1", port, path: "/api/ext/skills/import", method: "POST",
        headers: { "content-length": String(thirdZip.length) },
      }, (res) => { res.destroy(); resolve(); });
      cReq.on("error", () => resolve());
      cReq.end(thirdZip);
    });
    for (let i = 0; i < 30 && evictedAfterCommit === 0; i++) await new Promise((r) => setTimeout(r, 20));
    assert.equal(fs.existsSync(path.join(skillsDest, "m03-gamma", "SKILL.md")), true);
    assert.equal(evictedAfterCommit, 1, "M03: 即使响应阶段断连，已提交导入也必须在 finally 驱逐进程池");
  } finally {
    srv.close();
    ACP_POOL.clear();
  }
});
