// M-03: 跨包独立运行（ha.chi.codnexture 无 ha.chi.neo 时）的工具包与模块重定位、reconcile 软链校验、
// C 垫片异包前缀改写与 Java Installer.relocateCrossPkg 行为回归测试。
import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { execFileSync, spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "../..");
const SH = fs.existsSync("/system/bin/sh") ? "/system/bin/sh" : "/bin/sh";
const TAR = fs.existsSync("/data/data/ha.chi.neo/files/usr/bin/tar")
  ? "/data/data/ha.chi.neo/files/usr/bin/tar"
  : "tar";

function sha256Buf(buf) {
  return crypto.createHash("sha256").update(buf).digest("hex");
}

function makeTempDir(tag) {
  const base = process.env.TMPDIR && fs.existsSync(process.env.TMPDIR) ? process.env.TMPDIR : os.tmpdir();
  return fs.mkdtempSync(path.join(base, `${tag}-`));
}

// ── 1. modules.mjs: modInstall 端到端跨包重定位（先验 MANIFEST 再重定位，写 MANIFEST.local，ELF/GBMB 不破） ──
test("modules.mjs: modInstall 验签通过后重定位脚本/配置/绝对软链并保留 ELF 与 GBMB 原样", () => {
  const ROOT = makeTempDir("m03-modinstall");
  try {
    const FILES = path.join(ROOT, "files");
    const FAKE_PREFIX = path.join(FILES, "usr");
    const FAKE_HOME = path.join(FILES, "home");
    const STAGE = path.join(FILES, "devkit-stage");
    const SRC = path.join(ROOT, "pkg-src");
    const MODREL = "libexec/devkit/modules/demo-reloc";
    fs.mkdirSync(path.join(FAKE_PREFIX, "bin"), { recursive: true });
    fs.mkdirSync(path.join(FAKE_PREFIX, "libexec/devkit"), { recursive: true });
    fs.mkdirSync(path.join(FAKE_PREFIX, "tmp"), { recursive: true });
    fs.mkdirSync(FAKE_HOME, { recursive: true });
    fs.mkdirSync(STAGE, { recursive: true });

    // 给假 PREFIX 准备 bin/sh、bin/tar 和 bin/gzip（指向宿主真实工具）
    fs.symlinkSync(SH, path.join(FAKE_PREFIX, "bin/sh"));
    const realTar = execFileSync(SH, ["-c", `command -v "${TAR}" || command -v tar`], { encoding: "utf8" }).trim();
    fs.symlinkSync(realTar, path.join(FAKE_PREFIX, "bin/tar"));
    const realGzip = spawnSync(SH, ["-c", "command -v gzip"], { encoding: "utf8" }).stdout.trim();
    if (realGzip) fs.symlinkSync(realGzip, path.join(FAKE_PREFIX, "bin/gzip"));

    // 构造模拟模块包内容（按 ha.chi.neo / cc.codroid 前缀打包）
    const putFile = (rel, content, mode = 0o644) => {
      const abs = path.join(SRC, "usr", rel);
      fs.mkdirSync(path.dirname(abs), { recursive: true });
      const buf = Buffer.isBuffer(content) ? content : Buffer.from(content, "latin1");
      fs.writeFileSync(abs, buf);
      fs.chmodSync(abs, mode);
      return { rel, buf };
    };
    const entries = [];
    entries.push(putFile(
      `${MODREL}/first-run.sh`,
      `#!/data/data/ha.chi.neo/files/usr/bin/sh\n/data/data/ha.chi.neo/files/usr/${MODREL}/postinst/demo configure\n`,
      0o755,
    ));
    entries.push(putFile(
      `${MODREL}/postinst/demo`,
      `#!/data/data/ha.chi.neo/files/usr/bin/sh\nprintf '%s' "/data/data/ha.chi.neo/files/usr" > "/data/data/ha.chi.neo/files/usr/tmp/fr-marker"\n`,
      0o755,
    ));
    entries.push(putFile(
      "bin/npm",
      `#!/data/data/ha.chi.neo/files/usr/bin/env node\n// root=/data/data/ha.chi.neo/files/usr\n`,
      0o755,
    ));
    entries.push(putFile(
      "bin/pip",
      `#!/data/user/0/ha.chi.neo/files/usr/bin/python3.14\nimport sys\n`,
      0o755,
    ));
    entries.push(putFile(
      "libexec/git-core/git-demo-helper",
      `#!/data/data/cc.codroid/files/usr/bin/sh\necho ok\n`,
      0o755,
    ));
    entries.push(putFile(
      "lib/pkgconfig/demo.pc",
      `prefix=/data/data/ha.chi.neo/files/usr\nlibdir=\${prefix}/lib\nName: demo\n`,
      0o644,
    ));
    entries.push(putFile(
      "lib/libdemo.la",
      `libdir='/data/data/ha.chi.neo/files/usr/lib'\n`,
      0o644,
    ));
    entries.push(putFile(
      "lib/python3.14/_sysconfigdata__android.py",
      `build_time_vars = {'prefix': '/data/data/ha.chi.neo/files/usr'}\n`,
      0o644,
    ));
    entries.push(putFile("etc/tls/cert.pem", "-----BEGIN CERTIFICATE-----\nDEMO\n-----END CERTIFICATE-----\n", 0o644));
    entries.push(putFile("lib/libdemo.so.1", "dummy-so-target\n", 0o644));

    const elfOrig = Buffer.concat([
      Buffer.from([0x7f, 0x45, 0x4c, 0x46, 2, 1, 1, 0]),
      Buffer.alloc(32, 0),
      Buffer.from("/data/data/ha.chi.neo/files/usr/etc/tls/cert.pem\0", "latin1"),
    ]);
    entries.push(putFile("bin/demo-elf", elfOrig, 0o755));

    const pharOrig = Buffer.concat([
      Buffer.from("#!/data/data/ha.chi.neo/files/usr/bin/php\n<?php echo '/data/data/ha.chi.neo/files/usr'; __HALT_COMPILER(); ?>", "latin1"),
      Buffer.alloc(24, 0x41),
      Buffer.from("GBMB", "latin1"),
    ]);
    entries.push(putFile("bin/composer.phar", pharOrig, 0o755));

    // 绝对软链（指向异包前缀）
    fs.mkdirSync(path.join(SRC, "usr/lib/python3.14/site-packages/certifi"), { recursive: true });
    fs.symlinkSync(
      "/data/data/ha.chi.neo/files/usr/etc/tls/cert.pem",
      path.join(SRC, "usr/lib/python3.14/site-packages/certifi/cacert.pem"),
    );
    fs.symlinkSync(
      "/data/data/cc.codroid/files/usr/lib/libdemo.so.1",
      path.join(SRC, "usr/lib/libdemo.so"),
    );

    const manLines = entries.map(({ rel, buf }) => `${sha256Buf(buf)} ${buf.length} ${rel}`).join("\n") + "\n";
    fs.writeFileSync(path.join(SRC, "usr", MODREL, "MANIFEST"), manLines);
    const filesList = [
      ...entries.map((e) => e.rel),
      "lib/python3.14/site-packages/certifi/cacert.pem",
      "lib/libdemo.so",
      `${MODREL}/MANIFEST`,
      `${MODREL}/FILES`,
    ].join("\n") + "\n";
    fs.writeFileSync(path.join(SRC, "usr", MODREL, "FILES"), filesList);

    const tgz = path.join(ROOT, "demo-reloc.tar.gz");
    execFileSync(realTar, ["-czf", tgz, "-C", SRC, "usr"]);
    const gzBuf = fs.readFileSync(tgz);
    const gzSha = sha256Buf(gzBuf);
    fs.copyFileSync(tgz, path.join(STAGE, `demo-reloc-${gzSha.slice(0, 12)}.tar.gz`));

    fs.writeFileSync(
      path.join(FAKE_PREFIX, ".devkit-ok"),
      JSON.stringify({ base: "https://example.invalid/devkit/", sha256: "abc" }) + "\n",
    );
    fs.writeFileSync(
      path.join(FAKE_PREFIX, "libexec/devkit/modules.json"),
      JSON.stringify({
        snapshot: "2026-12-17",
        base: "https://example.invalid/devkit/",
        modules: [
          { id: "base", kind: "base", required: true, dir: "libexec/devkit" },
          {
            id: "demo-reloc",
            kind: "module",
            dir: MODREL,
            deps: ["base"],
            name: { zh: "测试重定位模块", en: "Demo Reloc" },
            gz: { file: "demo-reloc.tar.gz", bytes: gzBuf.length, sha256: gzSha },
            installed: 4096,
          },
        ],
      }),
    );

    // 在独立子进程里以 FAKE_PREFIX 启动 modules.mjs 执行真实 modInstall
    const script = `
      const { _modForTest } = await import(${JSON.stringify(new URL("../gw/modules.mjs", import.meta.url).href)});
      const r = await _modForTest.modInstall("demo-reloc");
      if (!r.ok) throw new Error("modInstall start failed: " + JSON.stringify(r));
      const job = _modForTest.MOD_JOBS.get("demo-reloc");
      const deadline = Date.now() + 20000;
      while (job && !job.finished && Date.now() < deadline) {
        await new Promise((res) => setTimeout(res, 25));
      }
      if (job && (!job.finished || job.error)) throw new Error("job failed: " + JSON.stringify(job));
    `;
    const runEnv = {
      ...process.env,
      CCAPP_TEST: "1",
      CCAPP_PREFIX: FAKE_PREFIX,
      PREFIX: FAKE_PREFIX,
      CCAPP_HOME: FAKE_HOME,
      HOME: FAKE_HOME,
    };
    const res = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
      env: runEnv,
      encoding: "utf8",
      timeout: 30000,
    });
    assert.equal(res.status, 0, `modInstall subprocess failed:\nSTDOUT: ${res.stdout}\nSTDERR: ${res.stderr}`);

    // 校验安装结果
    assert.ok(fs.existsSync(path.join(FAKE_PREFIX, MODREL, ".ok")), "模块应成功写入 .ok");
    assert.equal(
      fs.readFileSync(path.join(FAKE_PREFIX, "tmp/fr-marker"), "utf8"),
      FAKE_PREFIX,
      "first-run.sh + postinst 应已重定位并在 FAKE_PREFIX 下成功执行",
    );
    assert.ok(fs.readFileSync(path.join(FAKE_PREFIX, "bin/npm"), "utf8").startsWith(`#!${FAKE_PREFIX}/bin/env node\n`));
    assert.ok(fs.readFileSync(path.join(FAKE_PREFIX, "bin/pip"), "utf8").startsWith(`#!${FAKE_PREFIX}/bin/python3.14\n`));
    assert.ok(fs.readFileSync(path.join(FAKE_PREFIX, "libexec/git-core/git-demo-helper"), "utf8").startsWith(`#!${FAKE_PREFIX}/bin/sh\n`));
    assert.equal(fs.statSync(path.join(FAKE_PREFIX, "bin/npm")).mode & 0o100, 0o100, "脚本可执行位应保留");
    assert.ok(fs.readFileSync(path.join(FAKE_PREFIX, "lib/pkgconfig/demo.pc"), "utf8").includes(`prefix=${FAKE_PREFIX}\n`));
    assert.ok(fs.readFileSync(path.join(FAKE_PREFIX, "lib/libdemo.la"), "utf8").includes(`libdir='${FAKE_PREFIX}/lib'`));
    assert.ok(fs.readFileSync(path.join(FAKE_PREFIX, "lib/python3.14/_sysconfigdata__android.py"), "utf8").includes(`'prefix': '${FAKE_PREFIX}'`));

    assert.equal(
      fs.readlinkSync(path.join(FAKE_PREFIX, "lib/python3.14/site-packages/certifi/cacert.pem")),
      `${FAKE_PREFIX}/etc/tls/cert.pem`,
      "ha.chi.neo 绝对软链应重定位到当前 PREFIX",
    );
    assert.equal(
      fs.readlinkSync(path.join(FAKE_PREFIX, "lib/libdemo.so")),
      `${FAKE_PREFIX}/lib/libdemo.so.1`,
      "cc.codroid 绝对软链应重定位到当前 PREFIX",
    );

    assert.deepEqual(fs.readFileSync(path.join(FAKE_PREFIX, "bin/demo-elf")), elfOrig, "ELF 二进制必须逐字节原样保留");
    assert.deepEqual(fs.readFileSync(path.join(FAKE_PREFIX, "bin/composer.phar")), pharOrig, "GBMB 签名 phar 必须逐字节原样保留");

    // 校验 MANIFEST.local 与磁盘实际文件 sha256/size 完全一致
    const localMan = fs.readFileSync(path.join(FAKE_PREFIX, MODREL, "MANIFEST.local"), "utf8").trim().split("\n");
    assert.equal(localMan.length, entries.length);
    for (const line of localMan) {
      const [h, sz, rel] = line.split(" ");
      const b = fs.readFileSync(path.join(FAKE_PREFIX, rel));
      assert.equal(Number(sz), b.length, `MANIFEST.local size mismatch: ${rel}`);
      assert.equal(h, sha256Buf(b), `MANIFEST.local sha256 mismatch: ${rel}`);
    }
  } finally {
    fs.rmSync(ROOT, { recursive: true, force: true });
  }
});

// ── 2. modules.mjs: relocateModuleTree 等长短软链 ELF 补丁 + /files/home 文本与扩面路径 + HachiNeo 本体零改动 ──
test("modules.mjs: relocateModuleTree 等长短软链改写 ELF（护住 skip 列表）、扩面文本与 /files/home，且对 ha.chi.neo 无副作用", async () => {
  const { relocateModuleTree } = await import("../gw/modules.mjs");
  const ROOT = makeTempDir("m03-modglibc");
  try {
    const codData = path.join(ROOT, "data/user/0/ha.chi.codnexture");
    const codPrefix = path.join(codData, "files/usr");
    const codHome = path.join(codData, "files/home");
    fs.mkdirSync(codPrefix, { recursive: true });
    fs.mkdirSync(codHome, { recursive: true });

    const stageUsr = path.join(ROOT, "stage-usr");
    for (const d of [
      "glibc/lib", "bin", "lib", "libexec/installed-tests", "etc/profile.d",
      "include/node", "var/lib/dpkg/info", "lib/node_modules/demo",
      "share/bash-completion", "share/awk", "share/git-core", "share/examples",
    ]) fs.mkdirSync(path.join(stageUsr, d), { recursive: true });

    const elfHead = Buffer.from([0x7f, 0x45, 0x4c, 0x46, 2, 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0]);
    const libcOrig = Buffer.concat([
      elfHead,
      Buffer.from("/data/data/ha.chi.neo/files/usr/glibc/etc/resolv.conf\0/data/data/ha.chi.neo/files/usr/glibc/etc/hosts\0", "ascii"),
    ]);
    const sshOrig = Buffer.concat([
      elfHead,
      Buffer.from(
        "/data/data/ha.chi.neo/files/usr/etc/ssh\0"
        + "/data/user/0/ha.chi.neo/files/usr/bin/sh\0"
        + "/data/data/ha.chi.neo/files/home/.ssh\0"
        + "/data/user/0/ha.chi.neo/files/home/.ssh\0"
        + "/data/data/ha.chi.neo/files/usr2/keep\0",
        "ascii",
      ),
    ]);
    const ldsoOrig = Buffer.concat([elfHead, Buffer.from("/data/data/ha.chi.neo/files/usr/glibc/lib\0", "ascii")]);
    const termuxExecOrig = Buffer.concat([elfHead, Buffer.from("/data/data/ha.chi.neo/files/usr/bin\0", "ascii")]);
    const termuxCoreOrig = Buffer.concat([elfHead, Buffer.from("/data/data/ha.chi.neo/files/usr/tmp\0", "ascii")]);
    const termuxTestOrig = Buffer.concat([elfHead, Buffer.from("/data/data/ha.chi.neo/files/usr/bin\0", "ascii")]);

    fs.writeFileSync(path.join(stageUsr, "glibc/lib/libc.so.6"), libcOrig);
    fs.writeFileSync(path.join(stageUsr, "bin/ssh"), sshOrig, { mode: 0o755 });
    fs.writeFileSync(path.join(stageUsr, "glibc/lib/ld-linux-aarch64.so.1"), ldsoOrig);
    fs.writeFileSync(path.join(stageUsr, "lib/libtermux-exec-ld-preload.so"), termuxExecOrig);
    fs.writeFileSync(path.join(stageUsr, "lib/libtermux-core.so"), termuxCoreOrig);
    fs.writeFileSync(path.join(stageUsr, "libexec/installed-tests/termux-exec-test"), termuxTestOrig);

    fs.writeFileSync(path.join(stageUsr, "bin/script"), "#!/data/data/ha.chi.neo/files/usr/bin/sh\n", { mode: 0o755 });
    fs.writeFileSync(path.join(stageUsr, "etc/profile.d/init-termux-properties.sh"), "HOME_DIR=/data/data/ha.chi.neo/files/home\n");
    fs.writeFileSync(path.join(stageUsr, "include/node/config.gypi"), "'node_prefix': '/data/data/ha.chi.neo/files/usr'\n");
    fs.writeFileSync(path.join(stageUsr, "var/lib/dpkg/info/demo.list"), "/data/data/ha.chi.neo/files/usr/bin/ssh\n");
    fs.writeFileSync(path.join(stageUsr, "lib/node_modules/demo/cfg.js"), "export const p = '/data/data/ha.chi.neo/files/usr';\n");
    fs.writeFileSync(path.join(stageUsr, "share/bash-completion/demo"), "P=/data/data/ha.chi.neo/files/usr/etc\n");
    fs.writeFileSync(path.join(stageUsr, "share/awk/demo.awk"), "# /data/data/ha.chi.neo/files/usr/share/awk\n");
    fs.writeFileSync(path.join(stageUsr, "share/git-core/demo"), "D=/data/data/ha.chi.neo/files/usr/libexec/git-core\n");
    fs.writeFileSync(path.join(stageUsr, "share/examples/demo"), "H=/data/user/0/ha.chi.neo/files/home\n");

    // HachiNeo 本体（ha.chi.neo）必须直接跳过、零改动
    const noopRes = await relocateModuleTree(stageUsr, "/data/user/0/ha.chi.neo/files/usr");
    assert.equal(noopRes.textFiles, 0);
    assert.equal(noopRes.elfFiles, 0);
    assert.equal(noopRes.glibcLibs, 0);
    assert.equal(noopRes.symlinks, 0);
    assert.deepEqual(fs.readFileSync(path.join(stageUsr, "glibc/lib/libc.so.6")), libcOrig);

    // Codnexture（ha.chi.codnexture）
    const codRes = await relocateModuleTree(stageUsr, codPrefix);
    assert.equal(codRes.textFiles, 9);
    assert.equal(codRes.elfFiles, 2);
    assert.equal(codRes.glibcLibs, 1);

    // 等长短软链自动创建（无双斜杠）
    assert.equal(fs.readlinkSync(path.join(codData, "us")), "files/usr");
    assert.equal(fs.readlinkSync(path.join(codData, "hom")), "files/home");

    const patchedLibc = fs.readFileSync(path.join(stageUsr, "glibc/lib/libc.so.6"));
    assert.equal(patchedLibc.length, libcOrig.length, "glibc .so 字节长度必须严格等长不变");
    assert.ok(patchedLibc.includes(Buffer.from("/data/data/ha.chi.codnexture/us/glibc/etc/resolv.conf\0", "ascii")));
    assert.ok(patchedLibc.includes(Buffer.from("/data/data/ha.chi.codnexture/us/glibc/etc/hosts\0", "ascii")));
    assert.equal(patchedLibc.includes(Buffer.from("//")), false, "严禁出现双斜杠路径");

    const patchedSsh = fs.readFileSync(path.join(stageUsr, "bin/ssh"));
    assert.equal(patchedSsh.length, sshOrig.length, "ELF 长度必须严格不变");
    assert.ok(patchedSsh.includes(Buffer.from("/data/data/ha.chi.codnexture/us/etc/ssh\0", "ascii")));
    assert.ok(patchedSsh.includes(Buffer.from("/data/user/0/ha.chi.codnexture/us/bin/sh\0", "ascii")));
    assert.ok(patchedSsh.includes(Buffer.from("/data/data/ha.chi.codnexture/hom/.ssh\0", "ascii")));
    assert.ok(patchedSsh.includes(Buffer.from("/data/user/0/ha.chi.codnexture/hom/.ssh\0", "ascii")));
    assert.ok(patchedSsh.includes(Buffer.from("/data/data/ha.chi.neo/files/usr2/keep\0", "ascii")), "非路径边界 usr2 不得误改");

    // 关键保护 ELF 逐字节不动
    assert.deepEqual(fs.readFileSync(path.join(stageUsr, "glibc/lib/ld-linux-aarch64.so.1")), ldsoOrig);
    assert.deepEqual(fs.readFileSync(path.join(stageUsr, "lib/libtermux-exec-ld-preload.so")), termuxExecOrig);
    assert.deepEqual(fs.readFileSync(path.join(stageUsr, "lib/libtermux-core.so")), termuxCoreOrig);
    assert.deepEqual(fs.readFileSync(path.join(stageUsr, "libexec/installed-tests/termux-exec-test")), termuxTestOrig);

    // 文本覆盖 /files/home 与全部扩面路径
    assert.equal(fs.readFileSync(path.join(stageUsr, "etc/profile.d/init-termux-properties.sh"), "utf8"), `HOME_DIR=${codHome}\n`);
    assert.equal(fs.readFileSync(path.join(stageUsr, "include/node/config.gypi"), "utf8"), `'node_prefix': '${codPrefix}'\n`);
    assert.equal(fs.readFileSync(path.join(stageUsr, "var/lib/dpkg/info/demo.list"), "utf8"), `${codPrefix}/bin/ssh\n`);
    assert.equal(fs.readFileSync(path.join(stageUsr, "lib/node_modules/demo/cfg.js"), "utf8"), `export const p = '${codPrefix}';\n`);
    assert.equal(fs.readFileSync(path.join(stageUsr, "share/examples/demo"), "utf8"), `H=${codHome}\n`);

    // 幂等性：再次执行零改动
    const second = await relocateModuleTree(stageUsr, codPrefix);
    assert.equal(second.textFiles, 0);
    assert.equal(second.elfFiles, 0);
    assert.equal(second.symlinks, 0);
  } finally {
    fs.rmSync(ROOT, { recursive: true, force: true });
  }
});

// ── 3. reconcile.mjs: 纯 lstatSync 检查，跨包/重定位软链不误报，真缺文件照报 ──
test("reconcile.mjs: 跨包绝对软链与重定位软链不误报坏包，真缺失文件与断链照常检出", () => {
  const ROOT = makeTempDir("m03-reconcile");
  try {
    const FAKE_PREFIX = path.join(ROOT, "data/user/0/ha.chi.codnexture/files/usr");
    const FAKE_HOME = path.join(ROOT, "data/user/0/ha.chi.codnexture/files/home");
    const INFO = path.join(FAKE_PREFIX, "var/lib/dpkg/info");
    fs.mkdirSync(INFO, { recursive: true });
    fs.mkdirSync(path.join(FAKE_PREFIX, "etc/tls"), { recursive: true });
    fs.mkdirSync(path.join(FAKE_PREFIX, "bin"), { recursive: true });
    fs.mkdirSync(path.join(FAKE_PREFIX, "lib"), { recursive: true });
    fs.mkdirSync(FAKE_HOME, { recursive: true });
    fs.writeFileSync(path.join(FAKE_PREFIX, ".devkit-ok"), JSON.stringify({ sha256: "abc" }) + "\n");
    fs.writeFileSync(path.join(FAKE_PREFIX, "etc/tls/cert.pem"), "ok\n");

    // 1) 重定位后的绝对软链（目标在当前 PREFIX 内）
    fs.symlinkSync(`${FAKE_PREFIX}/etc/tls/cert.pem`, path.join(FAKE_PREFIX, "lib/cacert-reloc.pem"));
    // 2) 未重定位的异包绝对软链（目标文件在当前 PREFIX 内存在，即使 /data/data/ha.chi.neo/... 不存在也不应误报）
    fs.symlinkSync("/data/data/ha.chi.neo/files/usr/etc/tls/cert.pem", path.join(FAKE_PREFIX, "lib/cacert-foreign.pem"));
    // 3) 打包时就悬空且无归属的软链
    fs.symlinkSync("unowned-missing-target", path.join(FAKE_PREFIX, "bin/unowned-link"));
    // 4) 目标归清单管但被删掉的断链 + 真缺失文件
    fs.symlinkSync(`${FAKE_PREFIX}/lib/libbroken.so.1`, path.join(FAKE_PREFIX, "lib/libbroken.so"));

    const pre = "/data/data/ha.chi.neo/files/usr/";
    fs.writeFileSync(
      path.join(INFO, "okpkg.list"),
      ["etc/tls/cert.pem", "lib/cacert-reloc.pem", "lib/cacert-foreign.pem", "bin/unowned-link"].map((r) => pre + r).join("\n") + "\n",
    );
    fs.writeFileSync(
      path.join(INFO, "badpkg.list"),
      ["lib/libbroken.so", "lib/libbroken.so.1", "bin/truly-missing"].map((r) => pre + r).join("\n") + "\n",
    );

    const script = `
      const { bindAgyEnginePorts } = await import(${JSON.stringify(new URL("../gw/engine-agy-adapter.mjs", import.meta.url).href)});
      bindAgyEnginePorts();
      const { reconcileNow } = await import(${JSON.stringify(new URL("../gw/reconcile.mjs", import.meta.url).href)});
      const r = await reconcileNow();
      process.stdout.write(JSON.stringify(r));
    `;
    const res = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
      env: {
        ...process.env,
        CCAPP_TEST: "1",
        CCAPP_PREFIX: FAKE_PREFIX,
        PREFIX: FAKE_PREFIX,
        CCAPP_HOME: FAKE_HOME,
        HOME: FAKE_HOME,
      },
      encoding: "utf8",
      timeout: 15000,
    });
    assert.equal(res.status, 0, res.stderr);
    const out = JSON.parse(res.stdout);
    const prefixFinding = out.findings.find((f) => f.key === "list-prefix");
    assert.equal(prefixFinding, undefined, "异包 devkit 的 ha.chi.neo .list 不应触发 list-prefix");
    const listFinding = out.findings.find((f) => f.key === "list-files");
    assert.ok(listFinding, JSON.stringify(out.findings));
    const samples = listFinding.samples || [];
    assert.ok(!samples.some((s) => s.startsWith("okpkg")), `okpkg 不应误报坏包: ${JSON.stringify(samples)}`);
    const badSample = samples.find((s) => s.startsWith("badpkg"));
    assert.ok(badSample && badSample.includes("badpkg：3"), `badpkg 应检出 3 处缺失（断链 + 删掉的目标 + 真缺失文件），实得: ${JSON.stringify(samples)}`);
  } finally {
    fs.rmSync(ROOT, { recursive: true, force: true });
  }
});

// ── 4. C 垫片（exec-shim.c & loader-run.c）：编译 + 16KB 校验 + 非 /bin 异包路径真实执行改写 ──
test("C shims (exec-shim.c & loader-run.c): 16KB 对齐编译通过并真实改写异包非 /bin 子路径与 #! 解释器", (t) => {
  const cc = process.env.CC_ANDROID || "cc";
  const hasCc = spawnSync(SH, ["-c", `command -v "${cc}"`]).status === 0;
  if (!hasCc) return;
  if (process.arch !== "arm64") {
    const hasClang = spawnSync(SH, ["-c", "command -v clang"]).status === 0;
    if (hasClang) {
      const tmpObj = path.join(makeTempDir("m03-cshim-a64"), "exec-shim.o");
      try {
        const rCross = spawnSync("clang", [
          "--target=aarch64-linux-gnu", "-c", "-O2", "-fPIC", "-nostdlib", "-fno-stack-protector",
          "-Wall", "-Wextra", "-o", tmpObj, path.join(REPO, "android/native/exec-shim.c"),
        ], { encoding: "utf8" });
        assert.equal(rCross.status, 0, `aarch64 exec-shim 交叉编译检查失败:\n${rCross.stderr}`);
      } finally {
        fs.rmSync(path.dirname(tmpObj), { recursive: true, force: true });
      }
    }
    t.skip(`非 arm64 宿主（${process.arch}）：跳过 AArch64 C 垫片链接与本机实跑`);
    return;
  }
  const ROOT = makeTempDir("m03-cshim");
  try {
    const outGlibc = path.join(ROOT, "libccexecshim.so");
    const outBionic = path.join(ROOT, "libccexecshimb.so");
    const outRun = path.join(ROOT, "libccrun.so");

    execFileSync(cc, [
      "-Wall", "-Wextra", "-O2", "-shared", "-fPIC", "-nostdlib", "-fno-stack-protector",
      "-Wl,-z,noexecstack", "-Wl,--hash-style=both",
      "-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384",
      "-o", outGlibc, path.join(REPO, "android/native/exec-shim.c"),
    ], { stdio: "pipe" });
    execFileSync(cc, [
      "-Wall", "-Wextra", "-DBIONIC", "-O2", "-shared", "-fPIC", "-fno-stack-protector",
      "-Wl,-z,noexecstack", "-Wl,--hash-style=both",
      "-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384",
      "-o", outBionic, path.join(REPO, "android/native/exec-shim.c"), "-ldl",
    ], { stdio: "pipe" });
    execFileSync(cc, [
      "-Wall", "-Wextra", "-O2",
      "-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384",
      "-o", outRun, path.join(REPO, "android/native/loader-run.c"),
    ], { stdio: "pipe" });

    // 校验 16KB PT_LOAD 对齐
    if (spawnSync(SH, ["-c", "command -v readelf"]).status === 0) {
      for (const bin of [outGlibc, outBionic, outRun]) {
        const ph = execFileSync("readelf", ["-lW", bin], { encoding: "utf8" });
        let loads = 0;
        for (const line of ph.split("\n")) {
          const cols = line.trim().split(/\s+/);
          if (cols[0] !== "LOAD") continue;
          const off = BigInt(cols[1]), va = BigInt(cols[2]), align = BigInt(cols[cols.length - 1]);
          assert.ok(align >= 16384n, `${path.basename(bin)} PT_LOAD align < 16384`);
          assert.equal(va % 16384n, off % 16384n, `${path.basename(bin)} PT_LOAD not congruent mod 16384`);
          loads++;
        }
        assert.ok(loads >= 1);
      }
    }

    // 构造假 PREFIX 与 loader-bin，实跑 libccrun.so 验证异包 #! 与非 /bin PATH 改写
    const FAKE_PREFIX = path.join(ROOT, "codnexture-usr");
    const LOADER_BIN = path.join(ROOT, "loader-bin");
    fs.mkdirSync(path.join(FAKE_PREFIX, "bin"), { recursive: true });
    fs.mkdirSync(path.join(FAKE_PREFIX, "libexec/custom"), { recursive: true });
    fs.mkdirSync(path.join(FAKE_PREFIX, "libexec/git-core"), { recursive: true });
    fs.mkdirSync(LOADER_BIN, { recursive: true });

    fs.writeFileSync(
      path.join(FAKE_PREFIX, "libexec/custom/myinterp"),
      `#!${SH}\necho "INTERP_REWRITTEN:$1"\n`,
      { mode: 0o755 },
    );
    fs.writeFileSync(
      path.join(FAKE_PREFIX, "bin/script-neo"),
      "#!/data/data/ha.chi.neo/files/usr/libexec/custom/myinterp\n# payload\n",
      { mode: 0o755 },
    );
    fs.writeFileSync(
      path.join(FAKE_PREFIX, "bin/script-cod"),
      "#!/data/data/cc.codroid/files/usr/libexec/custom/myinterp\n# payload\n",
      { mode: 0o755 },
    );
    fs.writeFileSync(
      path.join(FAKE_PREFIX, "libexec/git-core/git-demo-sub"),
      `#!${SH}\necho "GIT_CORE_REWRITTEN"\n`,
      { mode: 0o755 },
    );
    fs.symlinkSync(outRun, path.join(LOADER_BIN, "script-neo"));
    fs.symlinkSync(outRun, path.join(LOADER_BIN, "script-cod"));
    fs.symlinkSync(outRun, path.join(LOADER_BIN, "git-demo-sub"));

    const cleanEnv = {
      ...process.env,
      HOME: ROOT,
      PREFIX: FAKE_PREFIX,
      CCAPP_EXEC: fs.existsSync("/system/bin/linker64") ? "loader" : "direct",
      CCAPP_LOADER_BIN: LOADER_BIN,
      CCAPP_LOADER_RUN: outRun,
      PATH: `${LOADER_BIN}:${FAKE_PREFIX}/bin:/data/data/ha.chi.neo/files/usr/libexec/git-core:/system/bin:/bin`,
    };
    const rNeo = spawnSync(path.join(LOADER_BIN, "script-neo"), [], { env: cleanEnv, encoding: "utf8" });
    assert.equal(rNeo.status, 0, `loader-run script-neo failed: status=${rNeo.status} err=${rNeo.error} stderr=${rNeo.stderr}`);
    assert.ok(rNeo.stdout.includes("INTERP_REWRITTEN:"), `stdout=${rNeo.stdout}`);

    const rCod = spawnSync(path.join(LOADER_BIN, "script-cod"), [], { env: cleanEnv, encoding: "utf8" });
    assert.equal(rCod.status, 0, `loader-run script-cod failed: status=${rCod.status} err=${rCod.error} stderr=${rCod.stderr}`);
    assert.ok(rCod.stdout.includes("INTERP_REWRITTEN:"), `stdout=${rCod.stdout}`);

    const rGit = spawnSync(path.join(LOADER_BIN, "git-demo-sub"), [], { env: cleanEnv, encoding: "utf8" });
    assert.equal(rGit.status, 0, `loader-run git-demo-sub failed: status=${rGit.status} err=${rGit.error} stderr=${rGit.stderr}`);
    assert.equal(rGit.stdout.trim(), "GIT_CORE_REWRITTEN");

    // 实跑 exec-shim.c（LD_PRELOAD=新编 libccexecshimb.so + 既有 termux-exec）验证直接 execve 异包非 /bin 路径 + execvp 异包 PATH
    const harnessC = path.join(ROOT, "exec-harness.c");
    const harnessBin = path.join(ROOT, "exec-harness");
    fs.writeFileSync(
      harnessC,
      `#include <stdio.h>
#include <string.h>
#include <unistd.h>
int main(int argc, char **argv) {
  if (argc >= 3 && strcmp(argv[1], "execve") == 0) {
    char *av[] = { argv[2], NULL };
    extern char **environ;
    execve(argv[2], av, environ);
    perror("execve");
    return 99;
  }
  if (argc >= 3 && strcmp(argv[1], "execvp") == 0) {
    char *av[] = { argv[2], NULL };
    execvp(argv[2], av);
    perror("execvp");
    return 99;
  }
  return 2;
}
`,
    );
    execFileSync(cc, ["-O2", "-o", harnessBin, harnessC], { stdio: "pipe" });
    const termuxPreload = String(process.env.CCAPP_BIONIC_PRELOAD || process.env.LD_PRELOAD || "")
      .split(":")
      .filter((x) => x && !x.endsWith("libccexecshimb.so") && !x.endsWith("libccexecshim.so"))
      .join(":");
    const mergedPreload = termuxPreload ? `${outBionic}:${termuxPreload}` : outBionic;
    const shimEnv = {
      ...process.env,
      HOME: ROOT,
      PREFIX: FAKE_PREFIX,
      CCAPP_LD: process.env.CCAPP_LD || "/system/bin/linker64",
      LD_PRELOAD: mergedPreload,
      CCAPP_BIONIC_PRELOAD: mergedPreload,
      PATH: `/data/data/ha.chi.neo/files/usr/libexec/git-core:${FAKE_PREFIX}/bin:/system/bin:/bin`,
    };
    const e1 = spawnSync(harnessBin, ["execve", "/data/data/ha.chi.neo/files/usr/libexec/git-core/git-demo-sub"], {
      env: shimEnv,
      encoding: "utf8",
    });
    assert.equal(e1.status, 0, `exec-shim execve failed: status=${e1.status} err=${e1.error} stderr=${e1.stderr}`);
    assert.equal(e1.stdout.trim(), "GIT_CORE_REWRITTEN");

    const e2 = spawnSync(harnessBin, ["execve", "/data/user/0/ha.chi.neo/files/usr/bin/script-neo"], {
      env: shimEnv,
      encoding: "utf8",
    });
    assert.equal(e2.status, 0, `exec-shim shebang failed: status=${e2.status} err=${e2.error} stderr=${e2.stderr}`);
    assert.ok(e2.stdout.includes("INTERP_REWRITTEN:"), `stdout=${e2.stdout}`);

    const e3 = spawnSync(harnessBin, ["execvp", "git-demo-sub"], {
      env: shimEnv,
      encoding: "utf8",
    });
    assert.equal(e3.status, 0, `exec-shim execvp foreign PATH failed: status=${e3.status} err=${e3.error} stderr=${e3.stderr}`);
    assert.equal(e3.stdout.trim(), "GIT_CORE_REWRITTEN");
  } finally {
    fs.rmSync(ROOT, { recursive: true, force: true });
  }
});

// ── 5. devkit.mjs first-run.sh 模板使用 ${PREFIX:-...} + Java Installer.relocateCrossPkg 实测 ──
test("devkit.mjs first-run.sh 使用 PREFIX 变量 & Java Installer.relocateCrossPkg 端到端行为验证", () => {
  const dkSrc = fs.readFileSync(path.join(REPO, "devkit/devkit.mjs"), "utf8");
  assert.match(dkSrc, /PREFIX="\\\$\{PREFIX:-\$\{R\.to\}files\/usr\}"/);
  assert.match(dkSrc, /"\$PREFIX\/\$\{pRel\}" configure/);
  assert.match(dkSrc, /const py = "\$PREFIX\/bin\/python3";/);

  // 魅族 Flyme D-state 死锁门禁：DevkitCrossPkgRelocator 严禁对软链调用 renameTo
  const relocJavaSrc = fs.readFileSync(path.join(REPO, "android/java/ha/chi/neo/DevkitCrossPkgRelocator.java"), "utf8");
  assert.equal(/\brenameTo\s*\(/.test(relocJavaSrc), false, "DevkitCrossPkgRelocator 不得对软链使用 renameTo（防 Flyme bb_inode_rename 死锁）");
  assert.match(relocJavaSrc, /Files\.deleteIfExists\(/);
  assert.match(relocJavaSrc, /Files\.createSymbolicLink\(/);

  // boot.mjs 恢复并清理 CCAPP_CHILD_OPENSSL_MODULES（与 OPENSSL_CONF 隔离口径一致）
  const bootSrc = fs.readFileSync(path.join(REPO, "gateway/boot.mjs"), "utf8");
  assert.match(bootSrc, /CCAPP_CHILD_OPENSSL_MODULES/);

  const hasJavac = spawnSync(SH, ["-c", "command -v javac"]).status === 0;
  if (!hasJavac) return;

  const ROOT = makeTempDir("m03-javareloc");
  try {
    const stubDir = path.join(ROOT, "stub/ha/chi/neo");
    const jsonStubDir = path.join(ROOT, "stub/org/json");
    const androidOsStubDir = path.join(ROOT, "stub/android/os");
    const outDir = path.join(ROOT, "classes");
    fs.mkdirSync(stubDir, { recursive: true });
    fs.mkdirSync(jsonStubDir, { recursive: true });
    fs.mkdirSync(androidOsStubDir, { recursive: true });
    fs.mkdirSync(outDir, { recursive: true });
    fs.writeFileSync(
      path.join(androidOsStubDir, "Process.java"),
      `package android.os;
public final class Process {
  public static int myPid() { return 12345; }
}
`,
    );
    fs.writeFileSync(
      path.join(jsonStubDir, "JSONArray.java"),
      `package org.json;
public class JSONArray {
  public int length() { return 0; }
  public JSONObject optJSONObject(int i) { return null; }
}
`,
    );
    fs.writeFileSync(
      path.join(jsonStubDir, "JSONObject.java"),
      `package org.json;
public class JSONObject {
  public JSONObject() {}
  public JSONObject(String s) {}
  public boolean optBoolean(String k) { return false; }
  public boolean optBoolean(String k, boolean d) { return d; }
  public int optInt(String k) { return 0; }
  public String optString(String k) { return ""; }
  public String optString(String k, String d) { return d; }
  public JSONArray optJSONArray(String k) { return null; }
  public JSONObject optJSONObject(String k) { return null; }
}
`,
    );
    fs.writeFileSync(
      path.join(stubDir, "Installer.java"),
      `package ha.chi.neo;
public final class Installer {
  public static final String LOCAL_MANIFEST = "MANIFEST.local";
  public static final String MANIFEST = "MANIFEST";
}
`,
    );
    fs.writeFileSync(
      path.join(stubDir, "AppConfig.java"),
      `package ha.chi.neo;
public final class AppConfig {
  public static final String APP_PKG = "ha.chi.codnexture";
  public static final String MAIN_PKG = "ha.chi.neo";
  public static final int PORT = 9894;
  public static final boolean BRIDGE_ONLY = false;
  public static final boolean WITH_DEV_BRIDGE = false;
  public static final String APP_LABEL = "Codnexture";
  public static final String APP_ENGINE = "codex";
}
`,
    );
    fs.writeFileSync(
      path.join(stubDir, "RelocHarness.java"),
      `package ha.chi.neo;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
public final class RelocHarness {
  public static void main(String[] args) throws Exception {
    File root = new File(args[0]);
    File filesDir = new File(root, "files");
    File usr = new File(filesDir, "usr");
    File home = new File(filesDir, "home");
    home.mkdirs();
    for (String d : new String[]{
      "libexec/devkit/postinst", "libexec/devkit/modules/demo", "libexec/git-core",
      "libexec/installed-tests", "bin", "lib/pkgconfig", "lib/python3.14",
      "lib/node_modules/a", "lib/gawk", "lib/ossl-modules", "etc/tls/certs",
      "etc/profile.d", "glibc/lib", "include/node", "var/lib/dpkg/info",
      "share/misc", "share/bash-completion", "share/awk", "share/git-core", "share/examples"
    }) new File(usr, d).mkdirs();

    Files.writeString(new File(usr, "libexec/devkit/first-run.sh").toPath(),
        "#!/data/data/ha.chi.neo/files/usr/bin/sh\\n/data/data/ha.chi.neo/files/usr/libexec/devkit/postinst/p configure\\n");
    Files.writeString(new File(usr, "bin/pip").toPath(),
        "#!/data/data/ha.chi.neo/files/usr/bin/python3.14\\n");
    new File(usr, "bin/pip").setExecutable(true, false);
    Files.writeString(new File(usr, "libexec/git-core/git-sub").toPath(),
        "#!/data/user/0/ha.chi.neo/files/usr/bin/sh\\n");
    Files.writeString(new File(usr, "lib/pkgconfig/a.pc").toPath(),
        "prefix=/data/data/ha.chi.neo/files/usr\\n");
    Files.writeString(new File(usr, "lib/liba.la").toPath(),
        "libdir='/data/data/cc.codroid/files/usr/lib'\\n");
    Files.writeString(new File(usr, "lib/python3.14/_sysconfigdata__android.py").toPath(),
        "v = '/data/data/ha.chi.neo/files/usr'\\n");
    Files.writeString(new File(usr, "etc/profile.d/init-termux-properties.sh").toPath(),
        "H=/data/data/ha.chi.neo/files/home\\nU=/data/data/ha.chi.neo/files/usr\\n");
    Files.writeString(new File(usr, "include/node/config.gypi").toPath(),
        "'node_prefix': '/data/data/ha.chi.neo/files/usr'\\n");
    Files.writeString(new File(usr, "var/lib/dpkg/info/demo.list").toPath(),
        "/data/data/ha.chi.neo/files/usr/bin/pip\\n");
    Files.writeString(new File(usr, "lib/node_modules/a/cfg.js").toPath(),
        "const P='/data/data/ha.chi.neo/files/usr';\\n");
    Files.writeString(new File(usr, "share/bash-completion/x").toPath(),
        "X=/data/data/ha.chi.neo/files/usr/etc\\n");
    Files.writeString(new File(usr, "share/awk/a.awk").toPath(),
        "# /data/data/ha.chi.neo/files/usr/share/awk\\n");
    Files.writeString(new File(usr, "share/git-core/x").toPath(),
        "G=/data/data/ha.chi.neo/files/usr/libexec/git-core\\n");
    Files.writeString(new File(usr, "share/examples/x").toPath(),
        "E=/data/user/0/ha.chi.neo/files/home\\n");
    Files.writeString(new File(usr, "etc/tls/cert.pem").toPath(), "CERT\\n");
    Files.writeString(new File(usr, "share/misc/magic.mgc").toPath(), "MAGIC\\n");
    Files.createSymbolicLink(new File(usr, "lib/cacert.pem").toPath(),
        Paths.get("/data/data/ha.chi.neo/files/usr/etc/tls/cert.pem"));
    Files.createSymbolicLink(new File(usr, "bin/.reloc-lnk-stale").toPath(), Paths.get("pip"));

    byte[] elfHead = new byte[]{0x7f, 'E', 'L', 'F', 2, 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0};
    byte[] binElf = concat(elfHead, (
        "/data/data/ha.chi.neo/files/usr/etc/x\\0"
        + "/data/user/0/ha.chi.neo/files/usr/bin/sh\\0"
        + "/data/data/ha.chi.neo/files/home/.ssh\\0"
        + "/data/user/0/ha.chi.neo/files/home/.ssh\\0"
        + "/data/data/ha.chi.neo/files/usr2/keep\\0"
    ).getBytes(StandardCharsets.US_ASCII));
    Files.write(new File(usr, "bin/real-elf").toPath(), binElf);

    byte[] libcOrig = concat(elfHead,
        "/data/data/ha.chi.neo/files/usr/glibc/etc/resolv.conf\\0/data/data/ha.chi.neo/files/usr/glibc/etc/hosts\\0"
            .getBytes(StandardCharsets.US_ASCII));
    byte[] ldsoOrig = concat(elfHead, "/data/data/ha.chi.neo/files/usr/glibc/lib\\0".getBytes(StandardCharsets.US_ASCII));
    byte[] tExecOrig = concat(elfHead, "/data/data/ha.chi.neo/files/usr/bin\\0".getBytes(StandardCharsets.US_ASCII));
    byte[] tCoreOrig = concat(elfHead, "/data/data/ha.chi.neo/files/usr/tmp\\0".getBytes(StandardCharsets.US_ASCII));
    byte[] tTestOrig = concat(elfHead, "/data/data/ha.chi.neo/files/usr/bin\\0".getBytes(StandardCharsets.US_ASCII));
    Files.write(new File(usr, "glibc/lib/libc.so.6").toPath(), libcOrig);
    Files.write(new File(usr, "glibc/lib/ld-linux-aarch64.so.1").toPath(), ldsoOrig);
    Files.write(new File(usr, "lib/libtermux-exec-ld-preload.so").toPath(), tExecOrig);
    Files.write(new File(usr, "lib/libtermux-core.so").toPath(), tCoreOrig);
    Files.write(new File(usr, "libexec/installed-tests/termux-exec-t").toPath(), tTestOrig);

    // 1) HachiNeo 本体必须无副作用跳过
    DevkitCrossPkgRelocator.RelocateStats noop = DevkitCrossPkgRelocator.relocateCrossPkg(usr, filesDir, "ha.chi.neo");
    if (noop.symlinks != 0 || noop.textFiles != 0 || noop.elfFiles != 0 || noop.glibcLibs != 0)
      throw new AssertionError("ha.chi.neo should noop");

    // 2) Codnexture 独立重定位（短软链 us/hom，零双斜杠）
    DevkitCrossPkgRelocator.RelocateStats st = DevkitCrossPkgRelocator.relocateFreshInstall(usr, filesDir, home, "ha.chi.codnexture");
    if (st.symlinks != 1) throw new AssertionError("symlinks=" + st.symlinks);
    if (st.textFiles != 14) throw new AssertionError("textFiles=" + st.textFiles);
    if (st.elfFiles != 2) throw new AssertionError("elfFiles=" + st.elfFiles);
    if (st.glibcLibs != 1 || st.glibcHits != 2) throw new AssertionError("glibc=" + st.glibcLibs + "/" + st.glibcHits);

    String tp = usr.getPath(), hp = home.getPath();
    if (!Files.readString(new File(usr, "libexec/devkit/first-run.sh").toPath()).contains(tp + "/libexec/devkit/postinst/p"))
      throw new AssertionError("first-run not relocated");
    if (!Files.readString(new File(usr, "bin/pip").toPath()).startsWith("#!" + tp + "/bin/python3.14"))
      throw new AssertionError("pip not relocated");
    if (!new File(usr, "bin/pip").canExecute()) throw new AssertionError("pip exec bit lost");
    if (!Files.readString(new File(usr, "lib/liba.la").toPath()).contains(tp + "/lib"))
      throw new AssertionError("la not relocated");
    if (!Files.readString(new File(usr, "etc/profile.d/init-termux-properties.sh").toPath()).equals("H=" + hp + "\\nU=" + tp + "\\n"))
      throw new AssertionError("profile.d home/usr not relocated");
    if (!Files.readString(new File(usr, "include/node/config.gypi").toPath()).contains(tp))
      throw new AssertionError("config.gypi not relocated");
    if (!Files.readString(new File(usr, "var/lib/dpkg/info/demo.list").toPath()).equals(tp + "/bin/pip\\n"))
      throw new AssertionError("dpkg list not relocated");
    if (!Files.readString(new File(usr, "share/examples/x").toPath()).equals("E=" + hp + "\\n"))
      throw new AssertionError("share/examples home not relocated");
    if (!Files.readSymbolicLink(new File(usr, "lib/cacert.pem").toPath()).toString().equals(tp + "/etc/tls/cert.pem"))
      throw new AssertionError("symlink not relocated");
    if (Files.exists(new File(usr, "bin/.reloc-lnk-stale").toPath(), LinkOption.NOFOLLOW_LINKS))
      throw new AssertionError("stale .reloc-lnk not removed");
    if (!Files.readSymbolicLink(new File(root, "us").toPath()).toString().equals("files/usr"))
      throw new AssertionError("dataDir/us symlink missing");
    if (!Files.readSymbolicLink(new File(root, "hom").toPath()).toString().equals("files/home"))
      throw new AssertionError("dataDir/hom symlink missing");
    if (!Files.readString(new File(usr, DevkitCrossPkgRelocator.MARKER_V2).toPath()).trim().equals("ha.chi.codnexture"))
      throw new AssertionError("v2 marker missing");

    byte[] binNew = Files.readAllBytes(new File(usr, "bin/real-elf").toPath());
    if (binNew.length != binElf.length) throw new AssertionError("bin ELF length changed");
    String binStr = new String(binNew, StandardCharsets.ISO_8859_1);
    if (!binStr.contains("/data/data/ha.chi.codnexture/us/etc/x\\0")
        || !binStr.contains("/data/user/0/ha.chi.codnexture/us/bin/sh\\0")
        || !binStr.contains("/data/data/ha.chi.codnexture/hom/.ssh\\0")
        || !binStr.contains("/data/user/0/ha.chi.codnexture/hom/.ssh\\0")
        || !binStr.contains("/data/data/ha.chi.neo/files/usr2/keep\\0"))
      throw new AssertionError("bin ELF short-symlink patch mismatch: " + binStr);

    byte[] libcNew = Files.readAllBytes(new File(usr, "glibc/lib/libc.so.6").toPath());
    if (libcNew.length != libcOrig.length) throw new AssertionError("libc length changed");
    String libcStr = new String(libcNew, StandardCharsets.ISO_8859_1);
    if (!libcStr.contains("/data/data/ha.chi.codnexture/us/glibc/etc/resolv.conf\\0") || libcStr.contains("//"))
      throw new AssertionError("libc resolv.conf not cleanly patched: " + libcStr);

    if (!Arrays.equals(Files.readAllBytes(new File(usr, "glibc/lib/ld-linux-aarch64.so.1").toPath()), ldsoOrig))
      throw new AssertionError("ld-linux modified");
    if (!Arrays.equals(Files.readAllBytes(new File(usr, "lib/libtermux-exec-ld-preload.so").toPath()), tExecOrig))
      throw new AssertionError("libtermux-exec modified");
    if (!Arrays.equals(Files.readAllBytes(new File(usr, "lib/libtermux-core.so").toPath()), tCoreOrig))
      throw new AssertionError("libtermux-core modified");
    if (!Arrays.equals(Files.readAllBytes(new File(usr, "libexec/installed-tests/termux-exec-t").toPath()), tTestOrig))
      throw new AssertionError("installed-tests/termux-* modified");

    // 3) 18 字节包名短软链（u / hm）
    File pkg18 = new File(root, "pkg18"); pkg18.mkdirs();
    DevkitCrossPkgRelocator.ensureShortSymlinks(pkg18, "ha.chi.codnexture1");
    if (!Files.readSymbolicLink(new File(pkg18, "u").toPath()).toString().equals("files/usr")
        || !Files.readSymbolicLink(new File(pkg18, "hm").toPath()).toString().equals("files/home"))
      throw new AssertionError("18-byte pkg short symlinks mismatch");

    // 4) 存量安装 migrateExistingInstall（升级 v1 files//g + 补丁 ELF/文本 + 重算 .devkit-manifest / MANIFEST.local + 写 v2 标记 + 幂等）
    File migData = new File(root, "mig-data");
    File migUsr = new File(migData, "files/usr");
    File migHome = new File(migData, "files/home");
    new File(migUsr, "bin").mkdirs();
    new File(migUsr, "glibc/lib").mkdirs();
    new File(migUsr, "etc/profile.d").mkdirs();
    new File(migUsr, "libexec/devkit/modules/m1").mkdirs();
    migHome.mkdirs();
    byte[] v1Libc = concat(elfHead, "/data/data/ha.chi.codnexture/files//g/etc/resolv.conf\\0".getBytes(StandardCharsets.US_ASCII));
    byte[] unpatchedSsh = concat(elfHead, "/data/data/ha.chi.neo/files/usr/etc/ssh\\0".getBytes(StandardCharsets.US_ASCII));
    byte[] unpatchedProf = "HOME=/data/data/ha.chi.neo/files/home\\n".getBytes(StandardCharsets.UTF_8);
    Files.write(new File(migUsr, "glibc/lib/libc.so.6").toPath(), v1Libc);
    Files.write(new File(migUsr, "bin/ssh").toPath(), unpatchedSsh);
    Files.write(new File(migUsr, "etc/profile.d/init.sh").toPath(), unpatchedProf);
    Files.writeString(new File(migUsr, ".devkit-manifest").toPath(),
        sha(v1Libc) + " " + v1Libc.length + " glibc/lib/libc.so.6\\n"
        + sha(unpatchedSsh) + " " + unpatchedSsh.length + " bin/ssh\\n"
        + sha(unpatchedProf) + " " + unpatchedProf.length + " etc/profile.d/init.sh\\n");
    Files.writeString(new File(migUsr, "libexec/devkit/modules/m1/MANIFEST.local").toPath(),
        sha(unpatchedSsh) + " " + unpatchedSsh.length + " bin/ssh\\n");

    boolean ran1 = DevkitCrossPkgRelocator.migrateExistingInstall(migData, migUsr, migHome, "ha.chi.codnexture");
    if (!ran1) throw new AssertionError("migrateExistingInstall first call should return true");
    byte[] migLibc = Files.readAllBytes(new File(migUsr, "glibc/lib/libc.so.6").toPath());
    byte[] migSsh = Files.readAllBytes(new File(migUsr, "bin/ssh").toPath());
    byte[] migProf = Files.readAllBytes(new File(migUsr, "etc/profile.d/init.sh").toPath());
    if (!new String(migLibc, StandardCharsets.ISO_8859_1).contains("/data/data/ha.chi.codnexture/us/glibc/etc/resolv.conf\\0"))
      throw new AssertionError("v1 files//g not upgraded to us/glibc");
    if (!new String(migSsh, StandardCharsets.ISO_8859_1).contains("/data/data/ha.chi.codnexture/us/etc/ssh\\0"))
      throw new AssertionError("mig ssh not patched");
    if (!new String(migProf, StandardCharsets.UTF_8).equals("HOME=" + migHome.getPath() + "\\n"))
      throw new AssertionError("mig prof not relocated");
    String dm = Files.readString(new File(migUsr, ".devkit-manifest").toPath());
    if (!dm.contains(sha(migLibc) + " " + migLibc.length + " glibc/lib/libc.so.6")
        || !dm.contains(sha(migSsh) + " " + migSsh.length + " bin/ssh")
        || !dm.contains(sha(migProf) + " " + migProf.length + " etc/profile.d/init.sh"))
      throw new AssertionError(".devkit-manifest not rebased: " + dm);
    String ml = Files.readString(new File(migUsr, "libexec/devkit/modules/m1/MANIFEST.local").toPath());
    if (!ml.contains(sha(migSsh) + " " + migSsh.length + " bin/ssh"))
      throw new AssertionError("MANIFEST.local not rebased: " + ml);
    Files.delete(new File(migData, "us").toPath());
    boolean ran2 = DevkitCrossPkgRelocator.migrateExistingInstall(migData, migUsr, migHome, "ha.chi.codnexture");
    if (ran2) throw new AssertionError("migrateExistingInstall second call should fast-skip");
    if (!Files.readSymbolicLink(new File(migData, "us").toPath()).toString().equals("files/usr"))
      throw new AssertionError("migrateExistingInstall fast-skip should still repair missing us symlink");

    // 5) DevkitCrossPkgEnv 新增 6 个 Layer-2 环境变量
    Map<String, String> envMap = new HashMap<>();
    DevkitCrossPkgEnv.apply(envMap, usr, "ha.chi.codnexture", "ha.chi.neo");
    if (!new File(usr, "share/misc/magic.mgc").getPath().equals(envMap.get("MAGIC")))
      throw new AssertionError("MAGIC missing: " + envMap.get("MAGIC"));
    if (!new File(usr, "share/awk").getPath().equals(envMap.get("AWKPATH")))
      throw new AssertionError("AWKPATH missing");
    if (!new File(usr, "lib/gawk").getPath().equals(envMap.get("AWKLIBPATH")))
      throw new AssertionError("AWKLIBPATH missing");
    if (!new File(usr, "lib/ossl-modules").getPath().equals(envMap.get("OPENSSL_MODULES")))
      throw new AssertionError("OPENSSL_MODULES missing");
    if (!new File(usr, "etc/tls/certs").getPath().equals(envMap.get("SSL_CERT_DIR")))
      throw new AssertionError("SSL_CERT_DIR missing");
    if (!usr.getPath().equals(envMap.get("npm_config_nodedir")))
      throw new AssertionError("npm_config_nodedir missing");

    System.out.println("JAVA_RELOC_OK");
  }
  static byte[] concat(byte[] a, byte[] b) {
    byte[] r = new byte[a.length + b.length];
    System.arraycopy(a, 0, r, 0, a.length);
    System.arraycopy(b, 0, r, a.length, b.length);
    return r;
  }
  static String sha(byte[] b) throws Exception {
    byte[] d = MessageDigest.getInstance("SHA-256").digest(b);
    StringBuilder sb = new StringBuilder(64);
    for (byte x : d) sb.append(String.format("%02x", x & 0xff));
    return sb.toString();
  }
}
`,
    );

    const compile = spawnSync("javac", [
      "--release", "17", "-encoding", "UTF-8", "-nowarn", "-d", outDir,
      path.join(REPO, "android/java/ha/chi/neo/ui/model/MiniJson.java"),
      path.join(REPO, "android/java/ha/chi/neo/ui/model/JsonWriter.java"),
      path.join(androidOsStubDir, "Process.java"),
      path.join(jsonStubDir, "JSONArray.java"),
      path.join(jsonStubDir, "JSONObject.java"),
      path.join(stubDir, "Installer.java"),
      path.join(stubDir, "AppConfig.java"),
      path.join(REPO, "android/java/ha/chi/neo/DevkitByteScanner.java"),
      path.join(REPO, "android/java/ha/chi/neo/DevkitRelocIo.java"),
      path.join(REPO, "android/java/ha/chi/neo/DevkitRelocArchive.java"),
      path.join(REPO, "android/java/ha/chi/neo/DevkitRelocVerify.java"),
      path.join(REPO, "android/java/ha/chi/neo/DevkitNestedMirrorRelocator.java"),
      path.join(REPO, "android/java/ha/chi/neo/DevkitCrossPkgRelocator.java"),
      path.join(REPO, "android/java/ha/chi/neo/DevkitCrossPkgEnv.java"),
      path.join(stubDir, "RelocHarness.java"),
    ], { encoding: "utf8" });
    assert.equal(compile.status, 0, `javac failed:\n${compile.stderr}`);

    const workDir = path.join(ROOT, "work");
    fs.mkdirSync(workDir, { recursive: true });
    const run = spawnSync("java", ["-cp", outDir, "ha.chi.neo.RelocHarness", workDir], { encoding: "utf8" });
    assert.equal(run.status, 0, `RelocHarness failed:\nSTDOUT: ${run.stdout}\nSTDERR: ${run.stderr}`);
    assert.equal(run.stdout.trim(), "JAVA_RELOC_OK");
  } finally {
    fs.rmSync(ROOT, { recursive: true, force: true });
  }
});
