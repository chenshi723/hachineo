// 第一批回归与故障注入测试：解压 fail-closed、取消/空间提交一致性、7zz 警告区分、打包敏感规则统一
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import zlib from "node:zlib";
import { spawnSync } from "node:child_process";
import { Readable } from "node:stream";
import { CFG } from "../gw/config.mjs";
import {
  archiveList,
  collectSecretExcludes,
  routeArc,
  sanitizeTree,
  startCreate,
  startExtract,
} from "../gw/archiver.mjs";
import { zipList } from "../gw/zipread.mjs";
import { SEED_FILE } from "../gw/providers.mjs";

const CRC = (() => {
  const t = new Uint32Array(256);
  for (let i = 0; i < 256; i++) {
    let c = i;
    for (let k = 0; k < 8; k++) c = (c & 1) ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    t[i] = c >>> 0;
  }
  return (b) => {
    let c = 0xffffffff;
    for (let i = 0; i < b.length; i++) c = t[(c ^ b[i]) & 0xff] ^ (c >>> 8);
    return (c ^ 0xffffffff) >>> 0;
  };
})();

function makeZip(entries) {
  const parts = [], cds = [];
  let off = 0;
  for (const e of entries) {
    const nb = Buffer.from(e.name, "utf8");
    const raw = Buffer.isBuffer(e.data) ? e.data : Buffer.from(e.data || "", "utf8");
    const body = e.deflate ? zlib.deflateRawSync(raw) : raw;
    const method = e.deflate ? 8 : 0;
    const crc = CRC(raw);
    const lh = Buffer.alloc(30);
    lh.writeUInt32LE(0x04034b50, 0);
    lh.writeUInt16LE(20, 4);
    lh.writeUInt16LE(0x800, 6);
    lh.writeUInt16LE(method, 8);
    lh.writeUInt32LE(crc, 14);
    lh.writeUInt32LE(body.length, 18);
    lh.writeUInt32LE(raw.length, 22);
    lh.writeUInt16LE(nb.length, 26);
    parts.push(lh, nb, body);
    const cd = Buffer.alloc(46);
    cd.writeUInt32LE(0x02014b50, 0);
    cd.writeUInt16LE(20, 4);
    cd.writeUInt16LE(20, 6);
    cd.writeUInt16LE(0x800, 8);
    cd.writeUInt16LE(method, 10);
    cd.writeUInt32LE(crc, 16);
    cd.writeUInt32LE(body.length, 20);
    cd.writeUInt32LE(raw.length, 24);
    cd.writeUInt16LE(nb.length, 28);
    cd.writeUInt32LE(off, 42);
    cds.push(cd, nb);
    off += lh.length + nb.length + body.length;
  }
  const cdBuf = Buffer.concat(cds);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(entries.length, 8);
  eocd.writeUInt16LE(entries.length, 10);
  eocd.writeUInt32LE(cdBuf.length, 12);
  eocd.writeUInt32LE(off, 16);
  return Buffer.concat([...parts, cdBuf, eocd]);
}

async function waitJob(j, timeoutMs = 15000) {
  const deadline = Date.now() + timeoutMs;
  while (j.state === "running" && Date.now() < deadline) {
    await new Promise((ok) => setTimeout(ok, 15));
  }
  assert.notEqual(j.state, "running", `job ${j.id} timed out`);
  return j;
}

function findReal7z() {
  const repoRoot = path.resolve(process.cwd());
  return [
    process.env.CCAPP_7ZZ,
    path.join(repoRoot, "android", "prebuilt", "libcc7zz.so"),
    ...(process.env.PATH || "").split(":").filter(Boolean).map((d) => path.join(d, "7zz")),
  ].find((p) => p && fs.existsSync(p) && spawnSync(p, ["i"], { stdio: "ignore" }).status === 0) || "";
}

test("sanitizeTree + startExtract: 目录枚举失败、条目检查失败、必要删除失败均 fail-closed 且不合并进目标目录", async () => {
  const root = path.join(CFG.workspace, "arc-sec-sanitize-" + Date.now());
  fs.rmSync(root, { recursive: true, force: true });
  fs.mkdirSync(root, { recursive: true });
  const zfile = path.join(root, "sample.zip");
  fs.writeFileSync(zfile, makeZip([
    { name: "dir/ok.txt", data: "payload", deflate: true },
    { name: "root.txt", data: "root-payload" },
  ]));

  const origReaddir = fs.promises.readdir;
  const origLstat = fs.promises.lstat;
  const origUnlink = fs.promises.unlink;
  try {
    // 1) 目录枚举失败（真实 chmod 000 + startExtract 注入 readdir 失败）
    const manualStage = path.join(root, "stage-chmod");
    const lockedSub = path.join(manualStage, "locked");
    fs.mkdirSync(lockedSub, { recursive: true });
    fs.symlinkSync("/etc/hosts", path.join(lockedSub, "escape"));
    fs.chmodSync(lockedSub, 0o000);
    try {
      // 非 root 用户下 chmod 000 必然 EACCES；若以 root 运行则回退到注入校验
      const canRead = (() => { try { fs.readdirSync(lockedSub); return true; } catch { return false; } })();
      if (!canRead) {
        await assert.rejects(() => sanitizeTree(manualStage), (e) => e && (e.code === "EACCES" || e.code === "EPERM"));
      }
    } finally {
      fs.chmodSync(lockedSub, 0o755);
    }

    // 1b) startExtract 过程中目录枚举失败：不得进入 mergeInto
    const dest1 = path.join(root, "dest-readdir-fail");
    fs.promises.readdir = async (p, ...rest) => {
      if (String(p).includes(".cc-unpack-") && String(p).endsWith(path.sep + "dir")) {
        throw Object.assign(new Error("injected readdir failure"), { code: "EACCES" });
      }
      return origReaddir.call(fs.promises, p, ...rest);
    };
    const j1 = await waitJob(startExtract(zfile, { dest: dest1 }));
    fs.promises.readdir = origReaddir;
    assert.equal(j1.state, "error", JSON.stringify(j1));
    assert.match(j1.error, /injected readdir failure/);
    assert.equal(fs.existsSync(dest1), false, "目录枚举失败绝不能把暂存目录合并进目标目录");

    // 2) 条目检查（lstat）失败：不得进入 mergeInto
    const dest2 = path.join(root, "dest-lstat-fail");
    fs.promises.lstat = async (p, ...rest) => {
      if (String(p).includes(".cc-unpack-") && String(p).endsWith("ok.txt")) {
        throw Object.assign(new Error("injected lstat EIO"), { code: "EIO" });
      }
      return origLstat.call(fs.promises, p, ...rest);
    };
    const j2 = await waitJob(startExtract(zfile, { dest: dest2 }));
    fs.promises.lstat = origLstat;
    assert.equal(j2.state, "error", JSON.stringify(j2));
    assert.match(j2.error, /injected lstat EIO/);
    assert.equal(fs.existsSync(dest2), false, "条目检查失败绝不能合并进目标目录");

    // 3) 必要删除失败：越界软链删除失败 + 特殊文件删除失败均必须上抛终止
    const symStage = path.join(root, "stage-sym");
    fs.mkdirSync(symStage, { recursive: true });
    const badLink = path.join(symStage, "escape-link");
    fs.symlinkSync("/etc/hosts", badLink);
    fs.promises.unlink = async (p) => {
      if (String(p) === badLink) throw Object.assign(new Error("injected unlink EPERM"), { code: "EPERM" });
      return origUnlink.call(fs.promises, p);
    };
    await assert.rejects(() => sanitizeTree(symStage), /injected unlink EPERM/);
    fs.promises.unlink = origUnlink;
    assert.equal(fs.lstatSync(badLink).isSymbolicLink(), true);

    // 3b) 特殊文件（非普通文件、非目录、非软链）删除失败必须上抛终止
    const dest3 = path.join(root, "dest-special-unlink-fail");
    fs.promises.lstat = async (p, ...rest) => {
      const st = await origLstat.call(fs.promises, p, ...rest);
      if (String(p).includes(".cc-unpack-") && String(p).endsWith("ok.txt")) {
        return { isSymbolicLink: () => false, isDirectory: () => false, isFile: () => false };
      }
      return st;
    };
    fs.promises.unlink = async (p) => {
      if (String(p).includes(".cc-unpack-") && String(p).endsWith("ok.txt")) {
        throw Object.assign(new Error("cannot unlink special file"), { code: "EACCES" });
      }
      return origUnlink.call(fs.promises, p);
    };
    const j3 = await waitJob(startExtract(zfile, { dest: dest3 }));
    fs.promises.lstat = origLstat;
    fs.promises.unlink = origUnlink;
    assert.equal(j3.state, "error", JSON.stringify(j3));
    assert.match(j3.error, /cannot unlink special file/);
    assert.equal(fs.existsSync(dest3), false, "特殊文件删除失败绝不能合并进目标目录");
  } finally {
    fs.promises.readdir = origReaddir;
    fs.promises.lstat = origLstat;
    fs.promises.unlink = origUnlink;
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test("startExtract: 异步 sanitizeTree 期间取消/空间不足不得合并，提交后迟到取消保持 done，暂存清理失败单独记录日志", async () => {
  const root = path.join(CFG.workspace, "arc-sec-cancel-" + Date.now());
  fs.rmSync(root, { recursive: true, force: true });
  fs.mkdirSync(root, { recursive: true });
  const zfile = path.join(root, "sample.zip");
  fs.writeFileSync(zfile, makeZip([{ name: "inside/a.txt", data: "hello" }]));

  const origReaddir = fs.promises.readdir;
  const origRm = fs.promises.rm;
  const origStatfs = fs.statfsSync;
  try {
    // 1) 在 sanitizeTree 异步检查期间触发取消：状态必须为 cancelled 且 dest 不存在（未合并）
    const destCancel = path.join(root, "dest-cancel");
    let cancelJob = null;
    fs.promises.readdir = async (p, ...rest) => {
      if (String(p).includes(".cc-unpack-") && cancelJob) {
        cancelJob.ac.abort();
      }
      return origReaddir.call(fs.promises, p, ...rest);
    };
    cancelJob = startExtract(zfile, { dest: destCancel });
    await waitJob(cancelJob);
    fs.promises.readdir = origReaddir;
    assert.equal(cancelJob.state, "cancelled", JSON.stringify(cancelJob));
    assert.equal(fs.existsSync(destCancel), false, "取消后的解压绝不能把文件合并进目标目录");

    // 2) 在 sanitizeTree 异步检查期间触发空间不足（spaceWatch）：状态必须为 ENOSPC 且 dest 不存在
    const destSpace = path.join(root, "dest-space");
    let lowSpace = false;
    fs.statfsSync = (p, ...rest) => {
      if (lowSpace && String(p).includes(".cc-unpack-")) {
        return { bavail: 1, bsize: 4096 };
      }
      return origStatfs.call(fs, p, ...rest);
    };
    fs.promises.readdir = async (p, ...rest) => {
      if (String(p).includes(".cc-unpack-")) {
        lowSpace = true;
        await new Promise((ok) => setTimeout(ok, 1200));
      }
      return origReaddir.call(fs.promises, p, ...rest);
    };
    const spaceJob = await waitJob(startExtract(zfile, { dest: destSpace }));
    fs.promises.readdir = origReaddir;
    fs.statfsSync = origStatfs;
    assert.equal(spaceJob.state, "error", JSON.stringify(spaceJob));
    assert.equal(spaceJob.code, "ENOSPC", JSON.stringify(spaceJob));
    assert.equal(fs.existsSync(destSpace), false, "空间不足时绝不能合并进目标目录");

    // 3) mergeInto 已提交后、清理暂存目录阶段迟到取消 + 清理失败：状态必须保持 done（不谎报 cancelled）且单独记录清理失败
    const destCommitted = path.join(root, "dest-committed");
    let commitJob = null;
    fs.promises.rm = async (p, opts) => {
      if (String(p).includes(".cc-unpack-") && commitJob) {
        commitJob.ac.abort();
        throw Object.assign(new Error("stage busy"), { code: "EBUSY" });
      }
      return origRm.call(fs.promises, p, opts);
    };
    commitJob = startExtract(zfile, { dest: destCommitted });
    await waitJob(commitJob);
    fs.promises.rm = origRm;
    assert.equal(commitJob.state, "done", `已提交后迟到取消必须保持 done: ${JSON.stringify(commitJob)}`);
    assert.equal(fs.readFileSync(path.join(destCommitted, "inside/a.txt"), "utf8"), "hello");
    assert.match(commitJob.stageCleanupError || "", /EBUSY|stage busy/, `暂存目录清理失败应单独记录: ${JSON.stringify(commitJob)}`);
  } finally {
    fs.promises.readdir = origReaddir;
    fs.promises.rm = origRm;
    fs.statfsSync = origStatfs;
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test("startCreate + extract7z: 区分完整成功（exit 0）与 7zz 警告退出（exit 1），且打包前取消不落盘", async () => {
  const root = path.join(CFG.workspace, "arc-sec-7zwarn-" + Date.now());
  fs.rmSync(root, { recursive: true, force: true });
  const src = path.join(root, "src");
  fs.mkdirSync(src, { recursive: true });
  fs.writeFileSync(path.join(src, "a.txt"), "ok");

  const fake7z = path.join(root, "fake7z");
  fs.writeFileSync(fake7z, `#!/bin/sh
mode="$FAKE7Z_MODE"
if [ "$1" = "l" ]; then
  printf 'Type = 7z\\n----------\\nPath = a.txt\\nSize = 2\\nPacked Size = 2\\nAttributes = ....A\\n\\n'
  if [ "$mode" = "list-warn" ]; then
    echo "WARNING: some non-fatal warning" >&2
    exit 1
  fi
  exit 0
fi
if [ "$1" = "x" ]; then
  echo "WARNING: cannot open locked file" >&2
  exit 1
fi
if [ "$1" = "a" ]; then
  out=""
  for arg in "$@"; do
    case "$arg" in
      *.tmp) out="$arg" ;;
    esac
  done
  [ -n "$out" ] && printf 'PK\\003\\004dummy' > "$out"
  if [ "$mode" = "create-warn" ]; then
    echo "WARNING: Permission denied on locked.bin" >&2
    exit 1
  fi
  if [ "$mode" = "create-slow" ]; then
    sleep 1
    exit 0
  fi
  exit 0
fi
exit 0
`, { mode: 0o755 });

  const prev7z = process.env.CCAPP_7ZZ;
  const prevMode = process.env.FAKE7Z_MODE;
  process.env.CCAPP_7ZZ = fake7z;
  try {
    // 1) startCreate exit 0：完整成功
    process.env.FAKE7Z_MODE = "create-ok";
    const destOk = path.join(root, "ok.zip");
    const jOk = await waitJob(startCreate({ items: [src], dest: destOk, format: "zip", level: 1 }));
    assert.equal(jOk.state, "done", JSON.stringify(jOk));
    assert.equal(jOk.exitCode, 0);
    assert.equal(jOk.warning, false);
    assert.equal(fs.existsSync(destOk), true);

    // 2) startCreate exit 1：区分 7zz 警告退出
    process.env.FAKE7Z_MODE = "create-warn";
    const destWarn = path.join(root, "warn.zip");
    const jWarn = await waitJob(startCreate({ items: [src], dest: destWarn, format: "zip", level: 1 }));
    assert.equal(jWarn.state, "done", JSON.stringify(jWarn));
    assert.equal(jWarn.exitCode, 1);
    assert.equal(jWarn.warning, true);
    assert.match(jWarn.warningDetail || "", /Permission denied/);

    // 3) startCreate 取消时不把 tmp 改名落盘到 dest
    process.env.FAKE7Z_MODE = "create-slow";
    const destAborted = path.join(root, "aborted.zip");
    const jCancel = startCreate({ items: [src], dest: destAborted, format: "zip", level: 1 });
    await new Promise((ok) => setTimeout(ok, 80));
    jCancel.ac.abort();
    await waitJob(jCancel);
    assert.equal(jCancel.state, "cancelled", JSON.stringify(jCancel));
    assert.equal(fs.existsSync(destAborted), false, "取消后的压缩任务不应生成目标压缩包");

    // 4) extract7z 遇 7zz exit 1 必须失败并标记 7Z_WARNING，不合并进 dest
    process.env.FAKE7Z_MODE = "list-warn";
    const dummy7z = path.join(root, "sample.7z");
    fs.writeFileSync(dummy7z, "7z-fake-header");
    const lst = await archiveList(dummy7z);
    assert.equal(lst.warning, true);
    assert.equal(lst.exitCode, 1);
    const destExt = path.join(root, "ext-warn");
    const jExt = await waitJob(startExtract(dummy7z, { dest: destExt }));
    assert.equal(jExt.state, "error", JSON.stringify(jExt));
    assert.equal(jExt.code, "7Z_WARNING");
    assert.equal(jExt.exitCode, 1);
    assert.equal(fs.existsSync(destExt), false);

    // 5) tar2 解压时外层解压进程非零退出（即使内层 tar 返回 0）必须 fail-closed 拦截，不得合并进 dest
    const fakeTar2 = path.join(root, "fake7z-tar2");
    fs.writeFileSync(fakeTar2, `#!/bin/sh
if [ "$1" = "l" ]; then
  printf 'Path = a.txt\\nSize = 2\\nPacked Size = 2\\nAttributes = ....A\\n\\n'
  exit 0
fi
if [ "$1" = "x" ] && [ "$2" = "-so" ]; then
  printf 'dummy-tar-stream'
  if [ "$FAKE7Z_TAR2_OUTER_FAIL" = "1" ]; then
    exit 2
  fi
  exit 0
fi
if [ "$1" = "x" ]; then
  cat >/dev/null
  exit 0
fi
exit 0
`, { mode: 0o755 });
    process.env.CCAPP_7ZZ = fakeTar2;
    const prevTar2 = process.env.FAKE7Z_TAR2_OUTER_FAIL;
    try {
      delete process.env.FAKE7Z_TAR2_OUTER_FAIL;
      const dummyTgz = path.join(root, "outerfail.tar.gz");
      fs.writeFileSync(dummyTgz, "gz-dummy");
      const tar2List = await archiveList(dummyTgz);
      assert.equal(tar2List.kind, "tar2");
      process.env.FAKE7Z_TAR2_OUTER_FAIL = "1";
      const destTar2Fail = path.join(root, "ext-tar2-fail");
      const jTar2 = await waitJob(startExtract(dummyTgz, { dest: destTar2Fail }));
      assert.equal(jTar2.state, "error", JSON.stringify(jTar2));
      assert.equal(jTar2.exitCode, 2);
      assert.equal(fs.existsSync(destTar2Fail), false, "tar2 外层失败严禁合并进 dest");
    } finally {
      if (prevTar2 === undefined) delete process.env.FAKE7Z_TAR2_OUTER_FAIL; else process.env.FAKE7Z_TAR2_OUTER_FAIL = prevTar2;
      process.env.CCAPP_7ZZ = fake7z;
    }

    // 6) 含换行符的敏感路径（无论目录名还是文件名含换行）无法经 -x@exFile 安全排除：必须 fail-closed 中止打包
    const nlDir = path.join(root, "nl-proj");
    fs.mkdirSync(nlDir, { recursive: true });
    let createdNl = false;
    try {
      const nlSub = path.join(nlDir, "sub\ndir");
      fs.mkdirSync(nlSub, { recursive: true });
      fs.writeFileSync(path.join(nlSub, "auth.json"), "secret-nl-dir");
      fs.writeFileSync(path.join(nlDir, "auth.json\nevil"), "secret-nl-file");
      createdNl = true;
    } catch { /* 个别文件系统禁止换行文件名时跳过 */ }
    if (createdNl) {
      const exNl = await collectSecretExcludes([nlDir]);
      assert.ok(exNl.some((x) => x.includes("sub\ndir/auth.json")), `应命中含换行目录中的 auth.json: ${JSON.stringify(exNl)}`);
      assert.ok(exNl.some((x) => x.includes("auth.json\nevil")), `isSecretName 应命中含换行文件名: ${JSON.stringify(exNl)}`);
      const destNl = path.join(root, "nl.zip");
      const jNl = await waitJob(startCreate({ items: [nlDir], dest: destNl, format: "zip", level: 1 }));
      assert.equal(jNl.state, "error", JSON.stringify(jNl));
      assert.equal(jNl.code, "UNSAFE_EXCLUDE_PATH");
      assert.equal(fs.existsSync(destNl), false, "含换行敏感路径必须 fail-closed 拒绝打包");
    }
  } finally {
    if (prev7z === undefined) delete process.env.CCAPP_7ZZ; else process.env.CCAPP_7ZZ = prev7z;
    if (prevMode === undefined) delete process.env.FAKE7Z_MODE; else process.env.FAKE7Z_MODE = prevMode;
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test("打包敏感文件规则统一复用 files.mjs（嵌套敏感变体排除 + 顶层敏感目录拒绝 + 扫描失败 fail-closed）", async () => {
  const root = path.join(CFG.workspace, "arc-sec-pack-" + Date.now());
  fs.rmSync(root, { recursive: true, force: true });
  const src = path.join(root, "proj");
  fs.mkdirSync(path.join(src, "nested", ".codex"), { recursive: true });
  fs.mkdirSync(path.join(src, "nested", ".codnexture", "shards"), { recursive: true });
  fs.mkdirSync(path.join(src, "nested", "deep"), { recursive: true });
  fs.writeFileSync(path.join(src, "nested", "keep.txt"), "safe-content");
  fs.writeFileSync(path.join(src, "nested", ".codex", "readme.txt"), "safe-doc");
  // 以下均属于 files.mjs 的 isSecretName / pathBlocked 覆盖范围，此前 archiver-fs 仅靠 SECRET_NAMES 精确匹配会漏网
  fs.writeFileSync(path.join(src, "nested", "deep", "auth.json.bak"), "secret-auth-bak");
  fs.writeFileSync(path.join(src, "nested", "deep", "api-providers-prod.json"), "secret-api-prod");
  fs.writeFileSync(path.join(src, "nested", "deep", "ccapp-providers.backup.json"), "secret-ccapp-bak");
  fs.writeFileSync(path.join(src, "nested", "deep", ".ccapp-peer-bridge.json.tmp"), "secret-peer-tmp");
  fs.writeFileSync(path.join(src, "nested", "deep", "ccapp-peer-sessions.json.bad"), "secret-peer-bad");
  fs.writeFileSync(path.join(src, "nested", ".codex", "config.toml"), "secret-codex-cfg");
  fs.writeFileSync(path.join(src, "nested", ".codex", "auth.json.1"), "secret-codex-auth");
  fs.writeFileSync(path.join(src, "nested", ".codnexture", "shards", "s1.json"), "secret-shard");

  let seedHardlink = null;
  if (SEED_FILE && fs.existsSync(SEED_FILE)) {
    try {
      seedHardlink = path.join(src, "nested", "plain-seed-alias.txt");
      fs.linkSync(SEED_FILE, seedHardlink);
    } catch { seedHardlink = null; }
  }

  const origReaddir = fs.promises.readdir;
  const origLstat = fs.promises.lstat;
  const prev7z = process.env.CCAPP_7ZZ;
  try {
    // 1) collectSecretExcludes 必须命中全部嵌套敏感条目
    const ex = await collectSecretExcludes([src]);
    for (const mustExclude of [
      "proj/nested/deep/auth.json.bak",
      "proj/nested/deep/api-providers-prod.json",
      "proj/nested/deep/ccapp-providers.backup.json",
      "proj/nested/deep/.ccapp-peer-bridge.json.tmp",
      "proj/nested/deep/ccapp-peer-sessions.json.bad",
      "proj/nested/.codex/config.toml",
      "proj/nested/.codex/auth.json.1",
      "proj/nested/.codnexture/shards",
    ]) {
      assert.ok(ex.includes(mustExclude), `缺少排除项 ${mustExclude}，实际=${JSON.stringify(ex)}`);
    }
    if (seedHardlink) {
      assert.ok(ex.includes("proj/nested/plain-seed-alias.txt"), "SEED_FILE 硬链别名必须排除");
    }
    assert.ok(!ex.includes("proj/nested/keep.txt"));
    assert.ok(!ex.includes("proj/nested/.codex/readme.txt"));

    // 2) 检查不可靠时（readdir 或 lstat 失败）fail-closed 中止打包
    fs.promises.readdir = async (p, ...rest) => {
      if (String(p).endsWith(path.sep + "deep")) throw Object.assign(new Error("unreadable subdir"), { code: "EACCES" });
      return origReaddir.call(fs.promises, p, ...rest);
    };
    await assert.rejects(() => collectSecretExcludes([src]), /unreadable subdir/);
    const destFail = path.join(root, "should-not-exist.zip");
    const jFail = await waitJob(startCreate({ items: [src], dest: destFail, format: "zip", level: 1 }));
    fs.promises.readdir = origReaddir;
    assert.equal(jFail.state, "error", JSON.stringify(jFail));
    assert.match(jFail.error, /unreadable subdir/);
    assert.equal(fs.existsSync(destFail), false, "敏感文件扫描失败时严禁继续打包");

    fs.promises.lstat = async (p, ...rest) => {
      if (String(p).endsWith("keep.txt")) throw Object.assign(new Error("lstat failed"), { code: "EIO" });
      return origLstat.call(fs.promises, p, ...rest);
    };
    await assert.rejects(() => collectSecretExcludes([src]), /lstat failed/);
    fs.promises.lstat = origLstat;

    // 3) 路由 /api/arc/create 直接拒绝顶层敏感目录（如 auth.json 伪装目录或 .codnexture/shards）
    const fakeAuthDir = path.join(root, "auth.json");
    fs.mkdirSync(fakeAuthDir, { recursive: true });
    const callCreate = async (items, dest) => {
      const req = Readable.from([Buffer.from(JSON.stringify({ items, dest, format: "zip" }))]);
      req.method = "POST"; req.headers = {};
      const res = { code: 0, body: null, writeHead(c) { this.code = c; }, setHeader() {}, end(b) { this.body = b ? JSON.parse(String(b)) : null; } };
      await routeArc(req, res, new URL("http://x/api/arc/create"), "/api/arc/create");
      return res;
    };
    const rAuthDir = await callCreate([fakeAuthDir], path.join(root, "bad1.zip"));
    assert.equal(rAuthDir.code, 403, JSON.stringify(rAuthDir.body));
    const rShardDir = await callCreate([path.join(src, "nested", ".codnexture", "shards")], path.join(root, "bad2.zip"));
    assert.equal(rShardDir.code, 403, JSON.stringify(rShardDir.body));

    // 4) 用真实 7zz 实测 zip 与 tar.gz 端到端打包，确认嵌套敏感文件完全不进入压缩包
    const seven = findReal7z();
    if (seven) {
      process.env.CCAPP_7ZZ = seven;
      const outZip = path.join(root, "clean.zip");
      const jZip = await waitJob(startCreate({ items: [src], dest: outZip, format: "zip", level: 1 }));
      assert.equal(jZip.state, "done", JSON.stringify(jZip));
      assert.equal(jZip.warning, false);
      const zipEntries = zipList(outZip).entries.map((e) => e.path);
      assert.ok(zipEntries.includes("proj/nested/keep.txt"), `普通文件应保留: ${JSON.stringify(zipEntries)}`);
      assert.ok(zipEntries.includes("proj/nested/.codex/readme.txt"), `非敏感 .codex 文件应保留: ${JSON.stringify(zipEntries)}`);
      for (const bad of zipEntries) {
        assert.doesNotMatch(bad, /auth\.json|api-providers|ccapp-providers|ccapp-peer|config\.toml|shards/i, `敏感文件漏进 zip: ${bad}`);
      }

      const outTgz = path.join(root, "clean.tar.gz");
      const jTgz = await waitJob(startCreate({ items: [src], dest: outTgz, format: "tar.gz", level: 1 }));
      assert.equal(jTgz.state, "done", JSON.stringify(jTgz));
      assert.equal(jTgz.warning, false);
      const tgzEntries = (await archiveList(outTgz)).entries.map((e) => e.path);
      assert.ok(tgzEntries.includes("proj/nested/keep.txt"), `tar.gz 普通文件应保留: ${JSON.stringify(tgzEntries)}`);
      for (const bad of tgzEntries) {
        assert.doesNotMatch(bad, /auth\.json|api-providers|ccapp-providers|ccapp-peer|config\.toml|shards/i, `敏感文件漏进 tar.gz: ${bad}`);
      }
    }
  } finally {
    fs.promises.readdir = origReaddir;
    fs.promises.lstat = origLstat;
    if (prev7z === undefined) delete process.env.CCAPP_7ZZ; else process.env.CCAPP_7ZZ = prev7z;
    fs.rmSync(root, { recursive: true, force: true });
  }
});
