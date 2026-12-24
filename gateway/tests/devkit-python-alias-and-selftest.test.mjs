// devkit-python-alias-and-selftest.test.mjs —— Bug 7 回归测试：Python stdlib 文本重定位与陈旧 pyc 清理、/data/user/0 别名一致性、自检与 envfacts 尾部异常保留
import "../gw/config.mjs";
import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "..", "..");
const BASH = ["/system/bin/bash", "/bin/bash", "/usr/bin/bash", process.env.PREFIX ? path.join(process.env.PREFIX, "bin", "bash") : ""].find((p) => p && fs.existsSync(p));

const { CFG } = await import("../gw/config.mjs");
const { _modForTest } = await import("../gw/modules.mjs");
const { prependPathEntry, applyLoaderBinEnv, resetLoaderBinCache } = await import("../gw/loader-bin.mjs");
const { clipKeepTail, envFacts, compactDevkitFacts, ENV_FACTS } = await import("../gw/envfacts.mjs");

const TMP_DIRS = [];
after(() => {
  for (const d of TMP_DIRS) {
    try { fs.rmSync(d, { recursive: true, force: true }); } catch { /* 清理临时目录失败可忽略 */ }
  }
});

function mkTmp(prefix) {
  const d = fs.mkdtempSync(path.join(os.tmpdir(), prefix));
  TMP_DIRS.push(d);
  return d;
}

describe("modules.mjs Python stdlib 重定位与陈旧 __pycache__ 清理", () => {
  it("relocateModuleTree 重定位 Python stdlib / site-packages 文本并清除异包 __pycache__/*.pyc，同时保留干净 pyc", async () => {
    const tmp = mkTmp("mod-py-reloc-");
    const stageUsr = path.join(tmp, "stage-usr");
    const targetPrefix = path.join(tmp, "data", "user", "0", "ha.chi.codnexture", "files", "usr");
    fs.mkdirSync(path.join(targetPrefix, "bin"), { recursive: true });
    fs.mkdirSync(path.join(stageUsr, "lib/python3.14/__pycache__"), { recursive: true });
    fs.mkdirSync(path.join(stageUsr, "lib/python3.14/config-3.14"), { recursive: true });
    fs.mkdirSync(path.join(stageUsr, "lib/python3.14/site-packages/pip/_vendor"), { recursive: true });

    const subPy = path.join(stageUsr, "lib/python3.14/subprocess.py");
    const jsonFile = path.join(stageUsr, "lib/python3.14/_sysconfig_vars__android.json");
    const mkFile = path.join(stageUsr, "lib/python3.14/config-3.14/Makefile");
    const pipPy = path.join(stageUsr, "lib/python3.14/site-packages/pip/_vendor/certs.py");
    const stalePyc = path.join(stageUsr, "lib/python3.14/__pycache__/subprocess.cpython-314.pyc");
    const orphanForeignPyc = path.join(stageUsr, "lib/python3.14/__pycache__/posixpath.cpython-314.pyc");
    const cleanPy = path.join(stageUsr, "lib/python3.14/cleanmod.py");
    const cleanPyc = path.join(stageUsr, "lib/python3.14/__pycache__/cleanmod.cpython-314.pyc");

    fs.writeFileSync(subPy, "DEFAULT_SH = '/data/data/ha.chi.neo/files/usr/bin/sh'\n");
    fs.writeFileSync(path.join(stageUsr, "lib/python3.14/posixpath.py"), "DEFPATH = '/bin:/usr/bin'\n");
    fs.writeFileSync(jsonFile, '{"prefix":"/data/data/ha.chi.neo/files/usr"}\n');
    fs.writeFileSync(mkFile, "PREFIX=/data/data/ha.chi.neo/files/usr\n");
    fs.writeFileSync(pipPy, "CERT = '/data/data/ha.chi.neo/files/usr/etc/tls/cert.pem'\n");
    fs.writeFileSync(stalePyc, Buffer.concat([Buffer.from([0, 1, 2, 3]), Buffer.from("/data/data/ha.chi.neo/files/usr/bin/sh\0")]));
    fs.writeFileSync(orphanForeignPyc, Buffer.concat([Buffer.from([0, 1, 2, 3]), Buffer.from("/data/user/0/ha.chi.neo/files/usr/bin/sh\0")]));
    fs.writeFileSync(cleanPy, "VALUE = 42\n");
    fs.writeFileSync(cleanPyc, Buffer.concat([Buffer.from([0, 1, 2, 3]), Buffer.from("clean_bytecode_only")]));

    const res = await _modForTest.relocateModuleTree(stageUsr, targetPrefix);
    assert.equal(res.textFiles, 4);
    assert.equal(fs.readFileSync(subPy, "utf8"), `DEFAULT_SH = '${targetPrefix}/bin/sh'\n`);
    assert.equal(fs.readFileSync(jsonFile, "utf8"), `{"prefix":"${targetPrefix}"}\n`);
    assert.equal(fs.readFileSync(mkFile, "utf8"), `PREFIX=${targetPrefix}\n`);
    assert.equal(fs.readFileSync(pipPy, "utf8"), `CERT = '${targetPrefix}/etc/tls/cert.pem'\n`);
    assert.equal(fs.existsSync(stalePyc), false, "重写 .py 后对应 __pycache__/*.pyc 必须删除");
    assert.equal(fs.existsSync(orphanForeignPyc), false, "含异包路径的陈旧 __pycache__/*.pyc 必须删除");
    assert.equal(fs.existsSync(cleanPyc), true, "不含异包路径的干净 .pyc 应保留");
  });
});

describe("loader-bin.mjs /data/user/0 与 /data/data 路径别名一致性", () => {
  it("prependPathEntry 对 /data/user/0 与 /data/data 同包别名去重", () => {
    const a = "/data/user/0/ha.chi.codnexture/files/loader-bin";
    const b = "/data/data/ha.chi.codnexture/files/loader-bin";
    assert.equal(prependPathEntry(`${b}:/system/bin`, a), `${a}:/system/bin`);
    assert.equal(prependPathEntry(`${a}:${b}:/system/bin`, a), `${a}:/system/bin`);
  });

  it("applyLoaderBinEnv 识别 /data/data 与 /data/user/0 跨别名下的 SHELL 属于 loader-bin，不污染 CCAPP_SHELL", () => {
    const tmp = mkTmp("loader-alias-");
    const fakeRun = path.join(tmp, "libccrun.so");
    fs.writeFileSync(fakeRun, "stub", { mode: 0o755 });
    const lb = path.join(tmp, "loader-bin");
    // 若运行在 Android (/data/data 或 /data/user/0)，故意给 SHELL 传相反前缀别名以真正命中 aliasKey 归一化路径
    const swapAlias = (p) => (p.startsWith("/data/user/0/") ? `/data/data/${p.slice(13)}`
      : p.startsWith("/data/data/") ? `/data/user/0/${p.slice(11)}` : p);
    const lbAlt = swapAlias(lb);
    resetLoaderBinCache();
    const env = {
      CCAPP_EXEC: "loader",
      CCAPP_LOADER_RUN: fakeRun,
      CCAPP_LOADER_BIN: lb,
      PREFIX: path.join(tmp, "usr"),
      SHELL: path.join(lbAlt, "bash"),
      PATH: `${lbAlt}:/system/bin`,
    };
    applyLoaderBinEnv(env);
    assert.equal(env.CCAPP_SHELL, path.join(tmp, "usr", "bin", "bash"), "跨别名 SHELL 指向 loader-bin/bash 时 CCAPP_SHELL 必须回退真实 bash");
    assert.equal(env.SHELL, path.join(lb, "bash"));
    assert.equal(env.PATH, `${lb}:/system/bin`, "PATH 中相反别名 loader-bin 必须去重");
  });
});

describe("cccodroid-selftest 与 envfacts.mjs 失败尾部保留及 which 别名兼容", () => {
  it("cccodroid-selftest clip_fail 保留长 Python 回溯首尾且 which 测试兼容同 inode 别名路径", () => {
    assert.ok(BASH, "需要 bash 执行 selftest 片段测试");
    const selftestPath = path.join(REPO, "android/assets/bin/cccodroid-selftest");
    const src = fs.readFileSync(selftestPath, "utf8");
    const clipStart = src.indexOf("clip_fail()");
    const clipEnd = src.indexOf("\nt() {");
    assert.ok(clipStart > 0 && clipEnd > clipStart, "selftest 应定义 clip_fail()");
    const clipDef = src.slice(clipStart, clipEnd);

    const longTraceback = "  Traceback   (most recent call last):\n\t\t"
      + "  File \"/data/user/0/ha.chi.codnexture/files/usr/lib/python3.14/subprocess.py\", line 1950, in _execute_child\n"
      + "  " + "x".repeat(420) + "\n"
      + "FileNotFoundError: [Errno 2] No such file or directory: '/data/data/ha.chi.neo/files/usr/bin/sh'  \n";

    const r = spawnSync(BASH, ["-c", `${clipDef}\nprintf '%s' "$TB" | clip_fail 320`], {
      env: { ...process.env, TB: longTraceback },
      encoding: "utf8",
    });
    assert.equal(r.status, 0, r.stderr);
    assert.ok(r.stdout.length <= 320, `输出超长: ${r.stdout.length}`);
    assert.ok(r.stdout.startsWith("Traceback (most recent call last):"), r.stdout);
    assert.equal(/\s{2,}|\t/.test(r.stdout), false, `空白应全部折叠为单空格: ${r.stdout}`);
    assert.ok(r.stdout.includes(" ... "), r.stdout);
    assert.ok(r.stdout.includes("FileNotFoundError: [Errno 2] No such file or directory: '/data/data/ha.chi.neo/files/usr/bin/sh'"), r.stdout);

    // 验证 which 判断逻辑支持 symlink/bind 别名（-ef）
    const tmp = mkTmp("selftest-which-");
    const realUsr = path.join(tmp, "real-usr");
    const aliasUsr = path.join(tmp, "alias-usr");
    fs.mkdirSync(path.join(realUsr, "bin"), { recursive: true });
    fs.symlinkSync(realUsr, aliasUsr);
    const fakeWhich = path.join(realUsr, "bin", "which");
    fs.writeFileSync(fakeWhich, "#!/bin/sh\nexit 0\n", { mode: 0o755 });
    const wr = spawnSync(BASH, ["-c", `
      PREFIX=${JSON.stringify(aliasUsr)}
      w=${JSON.stringify(fakeWhich)}
      [ "$w" = "$PREFIX/bin/which" ] || [ "$w" -ef "$PREFIX/bin/which" ]
    `], { encoding: "utf8" });
    assert.equal(wr.status, 0, "不同路径别名但指向同一 inode 的 which 应判通过");
  });

  it("envfacts.clipKeepTail 保留测试名前缀、首尾异常原因并压平控制符，envFacts 与 compactDevkitFacts 透传尾部异常", () => {
    const raw = "subprocess shell (rc=1) :: Traceback (most recent call last):\n"
      + "  File \"subprocess.py\", line 1950\n"
      + "  " + "A".repeat(400) + "\n"
      + "FileNotFoundError: No such file '/data/data/ha.chi.neo/files/usr/bin/sh'";
    const clipped = clipKeepTail(raw, 220);
    assert.ok(clipped.length <= 220, `clipped.length=${clipped.length}`);
    assert.ok(clipped.startsWith("subprocess shell (rc=1) :: Traceback"), clipped);
    assert.ok(clipped.includes(" … "), clipped);
    assert.ok(clipped.endsWith("'/data/data/ha.chi.neo/files/usr/bin/sh'"), clipped);
    assert.equal(/[\r\n\u0000-\u001f]/.test(clipped), false, "不得残留换行或控制符");

    if (ENV_FACTS) {
      const prevExists = fs.existsSync(ENV_FACTS);
      const prevRaw = prevExists ? fs.readFileSync(ENV_FACTS, "utf8") : null;
      try {
        fs.writeFileSync(ENV_FACTS, JSON.stringify({
          key: "test-key",
          at: Date.now(),
          pass: 10,
          fail: [raw],
          info: [],
        }));
        const fullFacts = envFacts();
        const compactFacts = compactDevkitFacts();
        assert.ok(fullFacts.includes("FileNotFoundError"), fullFacts);
        assert.ok(compactFacts.includes("FileNotFoundError"), compactFacts);
      } finally {
        if (prevExists) fs.writeFileSync(ENV_FACTS, prevRaw);
        else fs.rmSync(ENV_FACTS, { force: true });
      }
    }
  });
});
