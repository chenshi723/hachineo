// 第三批回归与故障注入测试：组件升级备份/提交顺序、启动恢复凭据、卸载失败保留记录、孤儿进程保守识别、千级异常日志控量
import "../gw/config.mjs";
import test, { after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { spawn, spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { PREFIX } from "../gw/config.mjs";
import { COMP_DIR, COMP_RUN_DIR, compRecord, compRecords, compRemove, compRecover, reapComponentRuns, _compForTest } from "../gw/components.mjs";

const {
  compWriteRecord,
  compRecFile,
  compSwitch,
  compState,
  compInjectMoveError,
  compClearMoveError,
  matchesMarkedProcess,
} = _compForTest;

const STAGE = path.join(COMP_DIR, ".staging");
const DKOK = path.join(PREFIX, ".devkit-ok");
const DKSAVED = fs.existsSync(DKOK) ? fs.readFileSync(DKOK, "utf8") : null;
const DK_SHA = "dk-tx-b3";
fs.mkdirSync(COMP_DIR, { recursive: true });
fs.mkdirSync(STAGE, { recursive: true });
fs.writeFileSync(DKOK, JSON.stringify({ sha256: DK_SHA }));

const CREATED_IDS = [
  "tx-prevfail",
  "tx-rbprev",
  "tx-rbprev-real",
  "tx-commitfail",
  "tx-crashpost",
  "tx-rmio",
  "tx-rmpyc",
  "tx-rmown-a",
  "tx-rmown-b",
  "tx-rmenoent",
];
const CREATED_PREFIX_RELS = [
  "bin/tx-prevfail",
  "bin/tx-rbprev",
  "bin/tx-rbprev-new",
  "bin/tx-rbprev-real",
  "bin/tx-rbprev-real-new",
  "bin/tx-cf-old",
  "bin/tx-cf-new",
  "bin/tx-cp-v1only",
  "bin/tx-cp-common",
  "bin/tx-cp-v2new",
  "bin/tx-rmio-1",
  "bin/tx-rmio-2",
  "lib/tx-rmpyc.py",
  "lib/__pycache__/tx-rmpyc.cpython-312.pyc",
  "bin/tx-rmown-shared",
  "bin/tx-rmown-aonly",
  "bin/tx-rmown-b",
  "bin/tx-rmenoent-gone",
];

const put = (rel, text) => {
  const f = path.join(PREFIX, rel);
  fs.mkdirSync(path.dirname(f), { recursive: true });
  fs.writeFileSync(f, text);
};
const read = (rel) => fs.readFileSync(path.join(PREFIX, rel), "utf8");
const makeTree = (id, files) => {
  const root = path.join(STAGE, id);
  fs.rmSync(root, { recursive: true, force: true });
  for (const [rel, text] of Object.entries(files)) {
    const f = path.join(root, "usr", rel);
    fs.mkdirSync(path.dirname(f), { recursive: true });
    fs.writeFileSync(f, text);
  }
  return root;
};
const BUILD = (v) => ({ source: "official", version: v, sha256: "sha-" + v, base: DK_SHA, bin: [], requires: [], baseDeps: [] });

after(() => {
  compClearMoveError();
  for (const id of CREATED_IDS) {
    fs.rmSync(compRecFile(id), { force: true });
    fs.rmSync(compRecFile(id) + ".prev", { force: true });
    fs.rmSync(path.join(STAGE, id), { recursive: true, force: true });
    fs.rmSync(path.join(STAGE, id + ".old"), { recursive: true, force: true });
  }
  for (const rel of CREATED_PREFIX_RELS) fs.rmSync(path.join(PREFIX, rel), { force: true });
  if (DKSAVED == null) fs.rmSync(DKOK, { force: true });
  else fs.writeFileSync(DKOK, DKSAVED);
});

test("升级事务持久化节点 1：writeAtomic(prevFile) 失败时立即中止，绝不覆盖旧记录或改动 $PREFIX", async () => {
  const id = "tx-prevfail";
  put("bin/tx-prevfail", "v1-content");
  assert.equal(compWriteRecord(id, {
    id, version: "1.0.0", state: "ok", base: DK_SHA, at: 1, files: ["bin/tx-prevfail"], shared: [],
  }), true);
  const root = makeTree(id, { "bin/tx-prevfail": "v2-content" });

  const origRename = fs.renameSync;
  fs.renameSync = (src, dst) => {
    if (String(dst).endsWith(`${id}.json.prev`)) {
      throw Object.assign(new Error("ENOSPC writing .prev"), { code: "ENOSPC" });
    }
    return origRename.call(fs, src, dst);
  };
  try {
    await assert.rejects(() => compSwitch(id, BUILD("2.0.0"), root), /安装记录写不进去/);
  } finally {
    fs.renameSync = origRename;
  }
  assert.equal(read("bin/tx-prevfail"), "v1-content", "$PREFIX 文件未被触碰");
  const cur = compRecord(id);
  assert.equal(cur.state, "ok");
  assert.equal(cur.version, "1.0.0", "旧记录必须原样保持 1.0.0 ok");
  assert.equal(fs.existsSync(compRecFile(id) + ".prev"), false);
});

test("升级事务持久化节点 2：回滚后写回旧记录失败时保留 .prev，下次重启恢复退回旧版而非误判新版 ok", async () => {
  const id = "tx-rbprev";
  put("bin/tx-rbprev", "v1-bin");
  assert.equal(compWriteRecord(id, {
    id, version: "1.0.0", state: "ok", base: DK_SHA, at: 1, files: ["bin/tx-rbprev"], shared: [],
  }), true);
  // v2 包含同名文件与一个触发搬移失败的新文件
  const root = makeTree(id, { "bin/tx-rbprev": "v2-bin", "bin/tx-rbprev-new": "v2-extra" });
  compInjectMoveError((rel) => rel === "bin/tx-rbprev-new");

  const origRename = fs.renameSync;
  let recWrites = 0;
  fs.renameSync = (src, dst) => {
    if (String(dst) === compRecFile(id)) {
      recWrites++;
      // 第 1 次写入为 installing 新记录（允许成功）；回滚期间写回旧记录与 rolledBack 章均模拟磁盘满失败
      if (recWrites >= 2) throw Object.assign(new Error("ENOSPC restoring old rec"), { code: "ENOSPC" });
    }
    return origRename.call(fs, src, dst);
  };
  try {
    await assert.rejects(() => compSwitch(id, BUILD("2.0.0"), root), /EACCES/);
  } finally {
    fs.renameSync = origRename;
    compClearMoveError();
  }

  assert.equal(read("bin/tx-rbprev"), "v1-bin", "旧版二进制已放回 $PREFIX");
  assert.equal(fs.existsSync(compRecFile(id) + ".prev"), true, "旧记录写回失败前严禁删除 .prev 备份");
  assert.equal(compRecord(id).state, "installing");

  // 模拟 compStart 失败收尾已把暂存树删除，且把 installing 记录缩减为仅含同名文件（极端场景：missing=0 但无 committed/moved）
  fs.rmSync(root, { recursive: true, force: true });
  const staleRec = compRecord(id);
  staleRec.files = ["bin/tx-rbprev"];
  delete staleRec.rolledBack;
  assert.equal(compWriteRecord(id, staleRec), true);

  // 重启恢复：存在 .prev 且无 committed/moved，严禁把旧版文件误补为 2.0.0 ok，必须退回 1.0.0 ok
  await compRecover();
  const recovered = compRecord(id);
  assert.equal(recovered.state, "ok");
  assert.equal(recovered.version, "1.0.0", "启动恢复必须退回 1.0.0，绝不能误判为 2.0.0 ok");
  assert.equal(fs.existsSync(compRecFile(id) + ".prev"), false, "旧记录恢复成功后才清 .prev");
  assert.equal(read("bin/tx-rbprev"), "v1-bin");

  // 真实未篡改场景：v2 新增了 bin/tx-rbprev-real-new，回滚删掉新文件后磁盘满导致写旧记录与 rolledBack 章均失败
  // 此时 rec.files 仍含已删除的 v2 新文件（missing=1），但 prev 全部文件完整：重启恢复必须成功退回 1.0.0，不能永久卡在 installing
  const idReal = "tx-rbprev-real";
  put("bin/tx-rbprev-real", "v1-real");
  assert.equal(compWriteRecord(idReal, {
    id: idReal, version: "1.0.0", state: "ok", base: DK_SHA, at: 1, files: ["bin/tx-rbprev-real"], shared: [],
  }), true);
  const rootReal = makeTree(idReal, { "bin/tx-rbprev-real": "v2-real", "bin/tx-rbprev-real-new": "v2-new" });
  compInjectMoveError((rel) => rel === "bin/tx-rbprev-real-new");
  let realWrites = 0;
  fs.renameSync = (src, dst) => {
    if (String(dst) === compRecFile(idReal)) {
      realWrites++;
      if (realWrites >= 2) throw Object.assign(new Error("ENOSPC real rollback"), { code: "ENOSPC" });
    }
    return origRename.call(fs, src, dst);
  };
  try {
    await assert.rejects(() => compSwitch(idReal, BUILD("2.0.0"), rootReal), /EACCES/);
  } finally {
    fs.renameSync = origRename;
    compClearMoveError();
  }
  fs.rmSync(rootReal, { recursive: true, force: true });
  // 注意：这里不篡改 installing 记录，保留其真实的 v2 files 列表（含已回滚删掉的新文件）
  assert.ok(compRecord(idReal).files.includes("bin/tx-rbprev-real-new"));
  assert.equal(fs.existsSync(path.join(PREFIX, "bin/tx-rbprev-real-new")), false);
  await compRecover();
  const recoveredReal = compRecord(idReal);
  assert.equal(recoveredReal.state, "ok", "真实回滚后重启必须恢复为 1.0.0 ok，不得因 v2 新文件不存在而卡死在 installing");
  assert.equal(recoveredReal.version, "1.0.0");
  assert.equal(fs.existsSync(compRecFile(idReal) + ".prev"), false);
  assert.equal(read("bin/tx-rbprev-real"), "v1-real");
});

test("升级事务持久化节点 3：新提交点 committed 落盘失败时保留备份并完整回滚，提交后崩溃重启可收尾清理", async () => {
  // 场景 A：搬完新版但写 committed:true 落盘失败 -> 备份与 .prev 均未删，直接回滚到 1.0.0
  const id = "tx-commitfail";
  put("bin/tx-cf-old", "v1-cf");
  assert.equal(compWriteRecord(id, {
    id, version: "1.0.0", state: "ok", base: DK_SHA, at: 1, files: ["bin/tx-cf-old"], shared: [],
  }), true);
  const root = makeTree(id, { "bin/tx-cf-old": "v2-cf", "bin/tx-cf-new": "v2-only" });

  const origRename = fs.renameSync;
  let recWrites = 0;
  fs.renameSync = (src, dst) => {
    if (String(dst) === compRecFile(id)) {
      recWrites++;
      // 第 1 次是写 installing 计划，第 2 次是写 committed:true（注入失败），第 3 次是回滚写回 old（放行）
      if (recWrites === 2) throw Object.assign(new Error("EIO commit write"), { code: "EIO" });
    }
    return origRename.call(fs, src, dst);
  };
  try {
    await assert.rejects(() => compSwitch(id, BUILD("2.0.0"), root), /安装记录写不进去/);
  } finally {
    fs.renameSync = origRename;
  }
  assert.equal(read("bin/tx-cf-old"), "v1-cf", "提交点写失败必须回滚旧文件");
  assert.equal(fs.existsSync(path.join(PREFIX, "bin/tx-cf-new")), false, "提交点写失败必须撤回新文件");
  assert.equal(compRecord(id).state, "ok");
  assert.equal(compRecord(id).version, "1.0.0");
  assert.equal(fs.existsSync(compRecFile(id) + ".prev"), false);
  assert.equal(fs.existsSync(path.join(STAGE, id + ".old")), false);

  // 场景 B：committed:true 已可靠落盘，在清理 .old / 旧独有文件 / .prev 前崩溃 -> 启动恢复收口
  const id2 = "tx-crashpost";
  put("bin/tx-cp-v1only", "old-only");
  put("bin/tx-cp-common", "v2-common");
  put("bin/tx-cp-v2new", "v2-new");
  fs.writeFileSync(compRecFile(id2) + ".prev", JSON.stringify({
    id: id2, version: "1.0.0", state: "ok", base: DK_SHA, files: ["bin/tx-cp-v1only", "bin/tx-cp-common"], shared: [],
  }));
  assert.equal(compWriteRecord(id2, {
    id: id2, version: "2.0.0", state: "installing", committed: true, moved: true, base: DK_SHA,
    files: ["bin/tx-cp-common", "bin/tx-cp-v2new"], shared: [],
  }), true);
  const bak2 = path.join(STAGE, id2 + ".old");
  fs.mkdirSync(path.join(bak2, "bin"), { recursive: true });
  fs.writeFileSync(path.join(bak2, "bin/tx-cp-common"), "v1-common");
  await compRecover();
  const got2 = compRecord(id2);
  assert.equal(got2.state, "ok");
  assert.equal(got2.version, "2.0.0");
  assert.equal(read("bin/tx-cp-common"), "v2-common");
  assert.equal(read("bin/tx-cp-v2new"), "v2-new");
  assert.equal(fs.existsSync(path.join(PREFIX, "bin/tx-cp-v1only")), false, "提交后崩溃恢复应清理旧版独有文件");
  assert.equal(fs.existsSync(bak2), false, "提交后崩溃恢复应清理 .old 备份");
  assert.equal(fs.existsSync(compRecFile(id2) + ".prev"), false, "提交后崩溃恢复应清理 .prev");
});

test("卸载失败严禁报成功：文件删除 I/O 错误与共享归属写失败保留可重试异常态，修复后重试成功", async () => {
  // 1) 文件删除遇非 ENOENT 真实 I/O 失败
  const id = "tx-rmio";
  put("bin/tx-rmio-1", "one");
  put("bin/tx-rmio-2", "two");
  assert.equal(compWriteRecord(id, {
    id, version: "1.0.0", state: "ok", base: DK_SHA, files: ["bin/tx-rmio-1", "bin/tx-rmio-2"], shared: [], bin: [],
  }), true);

  const origUnlink = fs.unlinkSync;
  fs.unlinkSync = (p) => {
    if (String(p).endsWith("tx-rmio-2")) throw Object.assign(new Error("EACCES locked file"), { code: "EACCES" });
    return origUnlink.call(fs, p);
  };
  let rFail;
  try {
    rFail = await compRemove(id);
  } finally {
    fs.unlinkSync = origUnlink;
  }
  assert.equal(rFail.ok, false, "真实 I/O 删除失败严禁返回 ok: true");
  assert.equal(rFail.state, "damaged");
  assert.equal(rFail.failedFiles, 1);
  assert.equal(fs.existsSync(compRecFile(id)), true, "卸载失败时严禁删除安装记录");
  const retained = compRecord(id);
  assert.equal(retained.state, "removing");
  assert.deepEqual(retained.files, ["bin/tx-rmio-2"]);
  assert.equal(compState(id, null, { sha256: DK_SHA }, {}), "damaged");

  // 清除故障后重试卸载：完成清理并删记录
  const rRetry = await compRemove(id);
  assert.equal(rRetry.ok, true, JSON.stringify(rRetry));
  assert.equal(fs.existsSync(path.join(PREFIX, "bin/tx-rmio-2")), false);
  assert.equal(fs.existsSync(compRecFile(id)), false);

  // 2) 共享文件所有权转移写盘失败 -> 严禁删除安装记录并返回 ok: true
  const idA = "tx-rmown-a", idB = "tx-rmown-b";
  put("bin/tx-rmown-shared", "shared-data");
  put("bin/tx-rmown-aonly", "a-only");
  put("bin/tx-rmown-b", "b-only");
  assert.equal(compWriteRecord(idA, {
    id: idA, version: "1.0.0", state: "ok", base: DK_SHA, files: ["bin/tx-rmown-shared", "bin/tx-rmown-aonly"], shared: [], bin: [],
  }), true);
  assert.equal(compWriteRecord(idB, {
    id: idB, version: "1.0.0", state: "ok", base: DK_SHA, files: ["bin/tx-rmown-b"], shared: ["bin/tx-rmown-shared"], bin: [],
  }), true);

  const origRename = fs.renameSync;
  fs.renameSync = (src, dst) => {
    if (String(dst) === compRecFile(idB)) throw Object.assign(new Error("ENOSPC transfer"), { code: "ENOSPC" });
    return origRename.call(fs, src, dst);
  };
  let rOwnFail;
  try {
    rOwnFail = await compRemove(idA);
  } finally {
    fs.renameSync = origRename;
  }
  assert.equal(rOwnFail.ok, false, "共享所有权转移写入失败严禁返回 ok: true");
  assert.equal(rOwnFail.ownershipFailures, 1);
  assert.equal(fs.existsSync(compRecFile(idA)), true, "所有权转移失败必须保留原组件记录");
  assert.equal(compRecord(idA).state, "removing");
  assert.deepEqual(compRecord(idA).files, ["bin/tx-rmown-shared"]);
  assert.ok(compRecords().has(idA), "removing 状态记录仍须受 compRecords() 保护，防共享文件被误删");

  // 重试卸载：成功把共享文件转记给 B 并移除 A 记录
  const rOwnRetry = await compRemove(idA);
  assert.equal(rOwnRetry.ok, true, JSON.stringify(rOwnRetry));
  assert.equal(fs.existsSync(compRecFile(idA)), false);
  assert.ok(compRecord(idB).files.includes("bin/tx-rmown-shared"));
  assert.equal(fs.existsSync(path.join(PREFIX, "bin/tx-rmown-shared")), true);

  // 3) ENOENT 不应阻塞卸载成功
  const idEno = "tx-rmenoent";
  assert.equal(compWriteRecord(idEno, {
    id: idEno, version: "1.0.0", state: "ok", base: DK_SHA, files: ["bin/tx-rmenoent-gone"], shared: [], bin: [],
  }), true);
  const rEno = await compRemove(idEno);
  assert.equal(rEno.ok, true, JSON.stringify(rEno));
  assert.equal(fs.existsSync(compRecFile(idEno)), false);

  // 4) .py 删除成功但对应 __pycache__/*.pyc 删除遇 EACCES：必须保留 .py 路径供重试真正清理残留 .pyc
  const idPyc = "tx-rmpyc";
  put("lib/tx-rmpyc.py", "print(1)\n");
  put("lib/__pycache__/tx-rmpyc.cpython-312.pyc", "pyc-bytes");
  assert.equal(compWriteRecord(idPyc, {
    id: idPyc, version: "1.0.0", state: "ok", base: DK_SHA, files: ["lib/tx-rmpyc.py"], shared: [], bin: [],
  }), true);
  fs.unlinkSync = (p) => {
    if (String(p).endsWith("tx-rmpyc.cpython-312.pyc")) throw Object.assign(new Error("EACCES pyc"), { code: "EACCES" });
    return origUnlink.call(fs, p);
  };
  let rPycFail;
  try {
    rPycFail = await compRemove(idPyc);
  } finally {
    fs.unlinkSync = origUnlink;
  }
  assert.equal(rPycFail.ok, false, ".pyc 删除失败严禁返回 ok: true");
  assert.ok(compRecord(idPyc).files.includes("lib/tx-rmpyc.py"), "重试记录必须保留父 .py 路径，否则重试不会清理残留 .pyc");
  const rPycRetry = await compRemove(idPyc);
  assert.equal(rPycRetry.ok, true, JSON.stringify(rPycRetry));
  assert.equal(fs.existsSync(path.join(PREFIX, "lib/__pycache__/tx-rmpyc.cpython-312.pyc")), false, "重试卸载必须真正清理残留 .pyc");
  assert.equal(fs.existsSync(compRecFile(idPyc)), false);
});

test("孤儿进程保守识别：readProcCmdline 失败或空命令严禁误杀，子串碰撞不误杀", async () => {
  assert.equal(matchesMarkedProcess(null, { pid: 12345, cmd: "/usr/bin/tar" }), false);
  assert.equal(matchesMarkedProcess("", { pid: 12345, cmd: "/usr/bin/tar" }), false);
  assert.equal(matchesMarkedProcess("/usr/bin/tar\0-xf\0a.tgz\0", { pid: 12345, cmd: "" }), false);
  assert.equal(matchesMarkedProcess("/usr/bin/tar\0-xf\0a.tgz\0", { pid: 12345 }), false);
  assert.equal(matchesMarkedProcess(`${process.execPath}\0-e\0x\0`, { pid: process.pid, cmd: process.execPath }), false);
  // 严禁子串匹配：cmd="sh" 不得命中 ssh 或 bash
  assert.equal(matchesMarkedProcess("/usr/bin/ssh\0user@host\0", { pid: 12345, cmd: "/bin/sh" }), false);
  assert.equal(matchesMarkedProcess("/usr/bin/bash\0-c\0echo hi\0", { pid: 12345, cmd: "/bin/sh" }), false);
  // 正常精确匹配与经 sh/加载器包装的目标程序匹配
  assert.equal(matchesMarkedProcess("/usr/bin/tar\0-xf\0a.tgz\0", { pid: 12345, cmd: "/usr/bin/tar" }), true);
  assert.equal(matchesMarkedProcess("/system/bin/sh\0/usr/bin/soffice\0--headless\0", { pid: 12345, cmd: "/usr/bin/soffice" }), true);
  // 通用壳（如 first-run.sh 的 sh）遇 PID 复用为无关 /system/bin/sh 时，参数或精确路径不符绝不能误杀
  assert.equal(
    matchesMarkedProcess("/system/bin/sh\0-c\0sleep 999\0", { pid: 12345, cmd: "/data/user/0/ha.chi.neo/files/usr/bin/sh", args: "/data/user/0/ha.chi.neo/files/usr/libexec/devkit/components/demo/first-run.sh" }),
    false,
  );
  assert.equal(
    matchesMarkedProcess("/data/user/0/ha.chi.neo/files/usr/bin/sh\0/data/user/0/ha.chi.neo/files/usr/libexec/devkit/components/demo/first-run.sh\0", { pid: 12345, cmd: "/data/user/0/ha.chi.neo/files/usr/bin/sh", args: "/data/user/0/ha.chi.neo/files/usr/libexec/devkit/components/demo/first-run.sh" }),
    true,
  );

  // 端到端行为验证：活着的无关子进程对应一条 cmd="" 的坏标记文件，reapComponentRuns 绝不能误杀该进程
  const child = spawn(process.execPath, ["-e", "setTimeout(() => {}, 15000)"], { detached: true, stdio: "ignore" });
  const mark = path.join(COMP_RUN_DIR, `empty-cmd-${child.pid}.json`);
  fs.mkdirSync(COMP_RUN_DIR, { recursive: true });
  fs.writeFileSync(mark, JSON.stringify({ pid: child.pid, gw: 99999998, cmd: "", args: "" }));
  try {
    const killed = reapComponentRuns();
    assert.equal(killed, 0, "空 cmd 标记绝不能误杀进程");
    // 确认子进程依然存活
    let stillAlive = false;
    try { process.kill(child.pid, 0); stillAlive = true; } catch {}
    assert.equal(stillAlive, true, "空 cmd 标记不得结束真实子进程");
    assert.equal(fs.existsSync(mark), false, "坏标记文件应被清理");
  } finally {
    try { process.kill(-child.pid, "SIGKILL"); } catch {}
    try { child.kill("SIGKILL"); } catch {}
    fs.rmSync(mark, { force: true });
  }
});

test("千级批量文件清理异常日志聚合控量：1200 次 EACCES 只产生 O(1) 条聚合日志而非刷盘风暴", () => {
  const here = path.dirname(fileURLToPath(import.meta.url));
  const compStoreUrl = path.resolve(here, "../gw/comp-store.mjs");
  const probeTmp = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "comp-log-storm-"));
  const logFile = path.join(probeTmp, "storm.log");
  const treeDir = path.join(probeTmp, "tree");
  fs.mkdirSync(treeDir, { recursive: true });
  for (let i = 0; i < 1200; i++) fs.writeFileSync(path.join(treeDir, `f-${i}.txt`), "x");

  const script = `
    import fs from "node:fs";
    import { rmTreeBatched } from ${JSON.stringify("file://" + compStoreUrl)};
    const origUnlink = fs.unlinkSync;
    fs.unlinkSync = () => { throw Object.assign(new Error("EACCES storm"), { code: "EACCES" }); };
    const r = await rmTreeBatched(${JSON.stringify(treeDir)});
    fs.unlinkSync = origUnlink;
    process.stdout.write("\\nRESULT:" + JSON.stringify(r) + "\\n");
  `;
  const env = { ...process.env, CCAPP_LOG: logFile };
  delete env.CCAPP_TEST;
  delete env.NODE_TEST_CONTEXT;
  try {
    const res = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
      env,
      encoding: "utf8",
      timeout: 15000,
    });
    assert.equal(res.status, 0, `subprocess failed: ${res.stderr}`);
    const resultLine = res.stdout.split("\n").find((l) => l.startsWith("RESULT:"));
    assert.ok(resultLine, `missing RESULT line in stdout: ${res.stdout}`);
    const stats = JSON.parse(resultLine.slice("RESULT:".length));
    assert.equal(stats.fileErrors, 1200);
    const lines = fs.readFileSync(logFile, "utf8").trim().split("\n").filter(Boolean);
    assert.ok(lines.length >= 1 && lines.length <= 3, `千级异常应聚合为 O(1) 行日志，实际 ${lines.length} 行`);
    assert.match(lines.join("\n"), /共 1200 项.*EACCES/, `聚合日志应包含总数与首例错误码：${lines.join("\n")}`);
  } finally {
    fs.rmSync(probeTmp, { recursive: true, force: true });
  }
});
