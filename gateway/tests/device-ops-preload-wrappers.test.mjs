// LD_PRELOAD 恢复（device-ops / imgfix）、Codex api_key + CCAPP_KEY_FILE、SDK 36 loader 包装回退与品牌文案一致性
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";
import { CFG } from "../gw/config.mjs";
import { ccMem } from "../gw/device-ops.mjs";
import { buildMagickBudget } from "../gw/imgfix.mjs";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
const SH = fs.existsSync("/system/bin/sh") ? "/system/bin/sh" : "/bin/sh";

test("imgfix.mjs buildMagickBudget：从宿主 process.env.CCAPP_BIONIC_PRELOAD 恢复 LD_PRELOAD，且忽略不可信入参", () => {
  const prev = process.env.CCAPP_BIONIC_PRELOAD;
  try {
    process.env.CCAPP_BIONIC_PRELOAD = "/data/app/lib/arm64/libccpreload.so";
    const { env } = buildMagickBudget(
      { PATH: "/usr/bin", CCAPP_BIONIC_PRELOAD: "/evil/preload.so", LD_PRELOAD: "/evil/other.so" },
      "/tmp/work",
    );
    assert.equal(env.LD_PRELOAD, "/data/app/lib/arm64/libccpreload.so");
    assert.equal(env.CCAPP_BIONIC_PRELOAD, "/data/app/lib/arm64/libccpreload.so");

    delete process.env.CCAPP_BIONIC_PRELOAD;
    const { env: env2 } = buildMagickBudget({ LD_PRELOAD: "/evil/other.so" }, "/tmp/work");
    assert.equal(env2.LD_PRELOAD, undefined);
  } finally {
    if (prev === undefined) delete process.env.CCAPP_BIONIC_PRELOAD;
    else process.env.CCAPP_BIONIC_PRELOAD = prev;
  }
});

test("device-ops.mjs ccMem：子进程环境恢复 process.env.CCAPP_BIONIC_PRELOAD 到 LD_PRELOAD", async () => {
  const src = fs.readFileSync(path.join(ROOT, "gateway", "gw", "device-ops.mjs"), "utf8");
  assert.match(src, /if\s*\(\s*process\.env\.CCAPP_BIONIC_PRELOAD\s*\)\s*env\.LD_PRELOAD\s*=\s*process\.env\.CCAPP_BIONIC_PRELOAD;/);

  // 运行时端到端：放一个假的 opt/ccmem/cc-mem.mjs，打印子进程拿到的 LD_PRELOAD
  const fakeDir = path.join(CFG.home, "..", "opt", "ccmem");
  const fakeBin = path.join(fakeDir, "cc-mem.mjs");
  const prev = process.env.CCAPP_BIONIC_PRELOAD;
  // 选用本机可被动态链接器安全加载的库路径：优先沿用宿主真实的 CCAPP_BIONIC_PRELOAD，其次系统 libz.so（Linux 上无效路径 ld.so 仅告警不退出）
  const safePreload = prev || (fs.existsSync("/system/lib64/libz.so") ? "/system/lib64/libz.so" : "/nonexistent/test-preload.so");
  fs.mkdirSync(fakeDir, { recursive: true });
  fs.writeFileSync(fakeBin, 'console.log(JSON.stringify({ preload: process.env.LD_PRELOAD || "" }));\n');
  try {
    process.env.CCAPP_BIONIC_PRELOAD = safePreload;
    const res = await ccMem(["status", "--json"]);
    assert.equal(res.ok, true, JSON.stringify(res));
    assert.equal(res.preload, safePreload);
  } finally {
    if (prev === undefined) delete process.env.CCAPP_BIONIC_PRELOAD;
    else process.env.CCAPP_BIONIC_PRELOAD = prev;
    fs.rmSync(fakeDir, { recursive: true, force: true });
  }
});

test("claude.mjs termKeyFile：Codex 模式兼容 api-providers.json 的 snake_case api_key 与 camelCase apiKey", () => {
  const dir = path.join(CFG.workspace, "codex-key-snake");
  fs.rmSync(dir, { recursive: true, force: true });
  const codexHome = path.join(dir, ".codex");
  fs.mkdirSync(codexHome, { recursive: true });
  fs.writeFileSync(
    path.join(codexHome, "api-providers.json"),
    JSON.stringify({
      providers: {
        snake_prov: { api_key: "  sk-snake-12345  " },
        camel_prov: { apiKey: "  sk-camel-67890  " },
        both_prov: { api_key: "sk-snake-wins", apiKey: "sk-camel-fallback" },
      },
    }),
  );
  try {
    const claudeUrl = new URL("../gw/claude.mjs", import.meta.url).href;
    const codexAdapterUrl = new URL("../gw/engine-codex-adapter.mjs", import.meta.url).href;
    const script = `
      import fs from "node:fs";
      import { bindCodexEnginePorts } from ${JSON.stringify(codexAdapterUrl)};
      bindCodexEnginePorts();
      import { termKeyFile } from ${JSON.stringify(claudeUrl)};
      const f1 = termKeyFile({ id: "snake_prov", group: "codex" });
      const f2 = termKeyFile({ id: "camel_prov", group: "codex" });
      const f3 = termKeyFile({ id: "both_prov", group: "codex" });
      console.log(JSON.stringify({
        k1: f1 ? fs.readFileSync(f1, "utf8") : "",
        k2: f2 ? fs.readFileSync(f2, "utf8") : "",
        k3: f3 ? fs.readFileSync(f3, "utf8") : "",
      }));
    `;
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
      encoding: "utf8",
      env: { ...process.env, CCAPP_ENGINE: "codex", CODEX_HOME: codexHome },
    });
    assert.equal(r.status, 0, r.stderr);
    const out = JSON.parse(r.stdout.trim());
    assert.equal(out.k1, "sk-snake-12345");
    assert.equal(out.k2, "sk-camel-67890");
    assert.equal(out.k3, "sk-snake-wins");
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("android/assets/bin/codex：未设 OPENAI_API_KEY 时读取 CCAPP_KEY_FILE 并 unset；不覆盖已有 key 且拒绝软链", () => {
  const envBin = spawnSync(SH, ["-c", "command -v env"], { encoding: "utf8" }).stdout.trim();
  assert.ok(envBin, "系统缺少 env 命令");
  const codexScript = path.join(ROOT, "android", "assets", "bin", "codex");
  const dir = path.join(CFG.workspace, "codex-key-wrapper");
  fs.rmSync(dir, { recursive: true, force: true });
  fs.mkdirSync(dir, { recursive: true });
  const keyFile = path.join(dir, "key.txt");
  const keyLink = path.join(dir, "key-link.txt");
  fs.writeFileSync(keyFile, "sk-from-ccapp-key-file", { mode: 0o600 });
  fs.symlinkSync(keyFile, keyLink);

  const baseEnv = { ...process.env, CCAPP_CODEX_BIN: envBin, CCAPP_EXEC: "direct" };
  delete baseEnv.OPENAI_API_KEY;
  delete baseEnv.CCAPP_STATIC_RUN;
  delete baseEnv.CCAPP_LOADER_BIN;
  delete baseEnv.CCAPP_NATIVE_LIB;

  try {
    // 1. 常规文件：导入 OPENAI_API_KEY 且 unset CCAPP_KEY_FILE
    const r1 = spawnSync(SH, [codexScript], { encoding: "utf8", env: { ...baseEnv, CCAPP_KEY_FILE: keyFile } });
    assert.equal(r1.status, 0, r1.stderr);
    assert.match(r1.stdout, /^OPENAI_API_KEY=sk-from-ccapp-key-file$/m);
    assert.doesNotMatch(r1.stdout, /^CCAPP_KEY_FILE=/m);

    // 2. 已显式设置 OPENAI_API_KEY：不得覆盖
    const r2 = spawnSync(SH, [codexScript], {
      encoding: "utf8",
      env: { ...baseEnv, OPENAI_API_KEY: "sk-explicit", CCAPP_KEY_FILE: keyFile },
    });
    assert.equal(r2.status, 0, r2.stderr);
    assert.match(r2.stdout, /^OPENAI_API_KEY=sk-explicit$/m);

    // 3. 软链 CCAPP_KEY_FILE：拒绝读取
    const r3 = spawnSync(SH, [codexScript], { encoding: "utf8", env: { ...baseEnv, CCAPP_KEY_FILE: keyLink } });
    assert.equal(r3.status, 0, r3.stderr);
    assert.doesNotMatch(r3.stdout, /^OPENAI_API_KEY=/m);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("包装脚本全部具备 targetSdk 36 loader-mode (/system/bin/linker64) 回退分支", () => {
  const wrappers = [
    ["android/assets/pre/pkg", "../bin/pkg.mjs"],
    ["android/assets/pre/apt", "../bin/pkg.mjs"],
    ["android/assets/pre/apt-get", "../bin/pkg.mjs"],
    ["android/assets/pre/xdg-open", "../bin/cli-bridge.mjs"],
    ["android/assets/pre/termux-open-url", "../bin/cli-bridge.mjs"],
    ["android/assets/pre/termux-clipboard-get", "../bin/cli-bridge.mjs"],
    ["android/assets/pre/termux-clipboard-set", "../bin/cli-bridge.mjs"],
    ["android/assets/bin/priv", "priv.mjs"],
    ["android/assets/bin/cc-mem", "cc-mem.mjs"],
  ];
  for (const [rel, target] of wrappers) {
    const src = fs.readFileSync(path.join(ROOT, rel), "utf8");
    assert.match(src, /"\$CCAPP_EXEC"\s*=\s*"loader"/, `${rel} 缺少 CCAPP_EXEC=loader 判定`);
    assert.match(src, /-z\s+"\$LD_PRELOAD"/, `${rel} 缺少 LD_PRELOAD 为空判定`);
    assert.ok(src.includes('[ -n "$CCAPP_BIONIC_PRELOAD" ] && export LD_PRELOAD="$CCAPP_BIONIC_PRELOAD"'), `${rel} 缺少 LD_PRELOAD 恢复`);
    assert.ok(src.includes('export TERMUX_EXEC__PROC_SELF_EXE="$PREFIX/bin/node"'), `${rel} 缺少 TERMUX_EXEC__PROC_SELF_EXE 导出`);
    assert.match(src, /exec \/system\/bin\/linker64 "\$PREFIX\/bin\/node"/, `${rel} 缺少 linker64 启动回退`);
    assert.ok(src.includes(target), `${rel} 应指向 ${target}`);
    const syn = spawnSync(SH, ["-n", path.join(ROOT, rel)], { encoding: "utf8" });
    assert.equal(syn.status, 0, `${rel} sh -n 语法失败: ${syn.stderr}`);
  }
  const adbPath = path.join(ROOT, "android/assets/pre/adb");
  const adbSrc = fs.readFileSync(adbPath, "utf8");
  assert.ok(adbSrc.includes('[ -n "$CCAPP_BIONIC_PRELOAD" ] && export LD_PRELOAD="$CCAPP_BIONIC_PRELOAD"'), "adb 缺少 LD_PRELOAD 恢复");
  assert.ok(adbSrc.includes('export TERMUX_EXEC__PROC_SELF_EXE="$REAL"'), "adb 缺少 TERMUX_EXEC__PROC_SELF_EXE 导出");
  assert.equal(spawnSync(SH, ["-n", adbPath], { encoding: "utf8" }).status, 0, "adb sh -n 失败");
});

test("device-ops.mjs deviceMcpAcpServer：loader 模式无 gwTx 时回退注入 CCAPP_BIONIC_PRELOAD", () => {
  const dir = path.join(CFG.workspace, "dev-mcp-preload-fallback");
  fs.rmSync(dir, { recursive: true, force: true });
  const appDir = path.join(dir, "app");
  const gwDir = path.join(dir, "gw");
  fs.mkdirSync(path.join(appDir, "bin"), { recursive: true });
  fs.mkdirSync(gwDir, { recursive: true });
  fs.cpSync(path.join(ROOT, "gateway", "gw"), path.join(appDir, "gw"), { recursive: true });
  fs.cpSync(path.join(ROOT, "gateway", "guard"), path.join(appDir, "guard"), { recursive: true });
  fs.writeFileSync(path.join(appDir, "bin", "device-mcp.mjs"), "// stub\n");
  const fakeNode = path.join(gwDir, "node");
  fs.writeFileSync(fakeNode, "elf", { mode: 0o755 });
  const devOpsUrl = pathToFileURL(path.join(appDir, "gw", "device-ops.mjs")).href;
  try {
    const script = `
      const { deviceMcpAcpServer } = await import(${JSON.stringify(devOpsUrl)});
      const srv = deviceMcpAcpServer({
        CCAPP_EXEC: "loader",
        CCAPP_GW_NODE: ${JSON.stringify(fakeNode)},
        CCAPP_GW_LIB: ${JSON.stringify(gwDir)},
        CCAPP_BIONIC_PRELOAD: "/app/lib/libccpreload.so",
        TERMUX_APP__DATA_DIR: "/data/user/0/ha.chi.codnexture",
        TERMUX_APP__LEGACY_DATA_DIR: "/data/data/ha.chi.codnexture",
        TERMUX_EXEC__SYSTEM_LINKER_EXEC__MODE: "force",
        ANDROID__BUILD_VERSION_SDK: "35",
      });
      console.log(JSON.stringify(srv));
    `;
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
      encoding: "utf8",
      env: { ...process.env, PREFIX: path.join(dir, "usr") },
    });
    assert.equal(r.status, 0, r.stderr);
    const srv = JSON.parse(r.stdout.trim());
    assert.ok(srv, "deviceMcpAcpServer 应返回配置");
    const pre = srv.env.find((e) => e.name === "LD_PRELOAD");
    assert.equal(pre && pre.value, "/app/lib/libccpreload.so");
    assert.equal(srv.env.find((e) => e.name === "TERMUX_APP__DATA_DIR")?.value, "/data/user/0/ha.chi.codnexture");
    assert.equal(srv.env.find((e) => e.name === "TERMUX_APP__LEGACY_DATA_DIR")?.value, "/data/data/ha.chi.codnexture");
    assert.equal(srv.env.find((e) => e.name === "TERMUX_EXEC__SYSTEM_LINKER_EXEC__MODE")?.value, "force");
    assert.equal(srv.env.find((e) => e.name === "ANDROID__BUILD_VERSION_SDK")?.value, "35");
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("android/assets/bin/codex：原生包不盲设 LD_LIBRARY_PATH，且 loader 模式从 CCAPP_BIONIC_PRELOAD 回退注入 LD_PRELOAD 策略", () => {
  const envBin = ["/system/bin/env", "/usr/bin/env", "/bin/env"].find((p) => fs.existsSync(p))
    || spawnSync(SH, ["-c", "command -v env"], { encoding: "utf8" }).stdout.trim();
  const echoBin = ["/system/bin/echo", "/bin/echo", "/usr/bin/echo"].find((p) => fs.existsSync(p))
    || spawnSync(SH, ["-c", "command -v echo"], { encoding: "utf8" }).stdout.trim();
  assert.ok(envBin && echoBin, "系统缺少 env 或 echo 命令");
  const codexScript = path.join(ROOT, "android", "assets", "bin", "codex");
  const dir = path.join(CFG.workspace, "codex-env-policy-coherence");
  fs.rmSync(dir, { recursive: true, force: true });
  const fakePrefix = path.join(dir, "cross-pkg", "files", "usr");
  fs.mkdirSync(path.join(fakePrefix, "lib"), { recursive: true });
  const fakeBin = path.join(dir, "fake-codex");
  fs.writeFileSync(fakeBin, "stub");
  try {
    // 1. 原生包 ha.chi.neo + 空 LD_LIBRARY_PATH：不注入 $PREFIX/lib
    const nativeEnv = { ...process.env, PREFIX: "/data/data/ha.chi.neo/files/usr", CCAPP_CODEX_BIN: envBin, CCAPP_EXEC: "direct" };
    delete nativeEnv.LD_LIBRARY_PATH; delete nativeEnv.LD_PRELOAD; delete nativeEnv.CCAPP_BIONIC_PRELOAD;
    delete nativeEnv.CCAPP_STATIC_RUN; delete nativeEnv.CCAPP_LOADER_BIN; delete nativeEnv.CCAPP_NATIVE_LIB;
    const rNat = spawnSync(SH, [codexScript], { encoding: "utf8", env: nativeEnv });
    assert.equal(rNat.status, 0, rNat.stderr);
    assert.doesNotMatch(rNat.stdout, /^LD_LIBRARY_PATH=/m);

    // 2. 跨包前缀 + loader 模式 + LD_PRELOAD 为空但 CCAPP_BIONIC_PRELOAD 存在：注入 LD_PRELOAD 与 LD_LIBRARY_PATH 策略
    const safePreload = process.env.CCAPP_BIONIC_PRELOAD
      || (fs.existsSync("/system/lib64/libz.so") ? "/system/lib64/libz.so" : "/vendor/lib/libccpreload.so");
    const crossEnv = {
      ...process.env,
      PREFIX: fakePrefix,
      CCAPP_CODEX_BIN: fakeBin,
      CCAPP_EXEC: "loader",
      CCAPP_STATIC_RUN: echoBin,
      CCAPP_BIONIC_PRELOAD: safePreload,
    };
    delete crossEnv.LD_LIBRARY_PATH; delete crossEnv.LD_PRELOAD; delete crossEnv.CCAPP_LOADER_BIN; delete crossEnv.CCAPP_NATIVE_LIB;
    // 在 shell 进程内 unset LD_PRELOAD 后再 source，确保即便宿主 execshim 在 spawn 时补回 LD_PRELOAD，仍真正覆盖 _PRELOAD 回退分支
    const rCross = spawnSync(SH, ["-c", 'unset LD_PRELOAD; _s=$1; shift; . "$_s"', "_", codexScript, "exec", "hi"], {
      encoding: "utf8",
      env: crossEnv,
    });
    assert.equal(rCross.status, 0, rCross.stderr);
    assert.ok(rCross.stdout.includes(`shell_environment_policy.set.LD_PRELOAD="${safePreload}"`), rCross.stdout);
    assert.ok(rCross.stdout.includes(`shell_environment_policy.set.LD_LIBRARY_PATH="${fakePrefix}/lib"`), rCross.stdout);

    // 3. 直接执行真实 android/assets/bin/codex（仅放行虚拟 $PREFIX/lib 目录检查，其余 100% 跑脚本原文逻辑）验证 /data/user/0、/data/user_de/0 可等长重定位跨包省略全局 LD_LIBRARY_PATH，超长跨包保留兜底
    const rawCodexSrc = fs.readFileSync(codexScript, "utf8");
    assert.ok(rawCodexSrc.includes('if [ -d "$PREFIX/lib" ]; then'), "android/assets/bin/codex 应包含 $PREFIX/lib 目录检查");
    const virtualCodexScript = path.join(dir, "codex-virtual-lib");
    fs.writeFileSync(virtualCodexScript, rawCodexSrc.replace('if [ -d "$PREFIX/lib" ]; then', "if true; then"), { mode: 0o755 });
    const runCodexWithVirtualPrefix = (virtualPrefix) => {
      const env = { ...crossEnv, PREFIX: virtualPrefix };
      return spawnSync(SH, ["-c", 'unset LD_LIBRARY_PATH; unset LD_PRELOAD; _s=$1; shift; . "$_s"', "_", virtualCodexScript, "exec", "hi"], { encoding: "utf8", env });
    };
    const rUser0Reloc = runCodexWithVirtualPrefix("/data/user/0/ha.chi.codnexture/files/usr");
    assert.equal(rUser0Reloc.status, 0, rUser0Reloc.stderr);
    assert.equal(rUser0Reloc.stdout.includes("shell_environment_policy.set.LD_LIBRARY_PATH"), false, rUser0Reloc.stdout);

    const rUserDeReloc = runCodexWithVirtualPrefix("/data/user_de/0/ha.chi.codnexture/files/usr");
    assert.equal(rUserDeReloc.status, 0, rUserDeReloc.stderr);
    assert.equal(rUserDeReloc.stdout.includes("shell_environment_policy.set.LD_LIBRARY_PATH"), false, rUserDeReloc.stdout);

    const rLongCross = runCodexWithVirtualPrefix("/data/user/0/com.example.very.long.pkg/files/usr");
    assert.equal(rLongCross.status, 0, rLongCross.stderr);
    assert.ok(rLongCross.stdout.includes('shell_environment_policy.set.LD_LIBRARY_PATH="/data/user/0/com.example.very.long.pkg/files/usr/lib"'), rLongCross.stdout);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("品牌字符串一致性：usb-adb / priv.mjs / cc-mem.mjs 根据 CCAPP_ENGINE 输出 Codnexture 或 HachiNeo，不再硬编码 cccodroid", () => {
  const badSock = path.join(CFG.workspace, "nonexistent-brand-priv.sock");
  const privMjs = path.join(ROOT, "android", "assets", "bin", "priv.mjs");
  const ccMemMjs = path.join(ROOT, "android", "assets", "bin", "cc-mem.mjs");
  const usbAdb = path.join(ROOT, "android", "assets", "bin", "usb-adb");

  // 1. priv.mjs：直连不存在的套接字触发错误提示（exec 分支）
  for (const [engine, expectBrand] of [["codex", "Codnexture"], ["agy", "HachiNeo"], ["", "HachiNeo"]]) {
    const env = { ...process.env, CCAPP_PRIV_SOCK: badSock, CCAPP_ENGINE: engine };
    delete env.APP_ENGINE;
    const r = spawnSync(process.execPath, [privMjs, "--", "true"], { encoding: "utf8", env });
    assert.equal(r.status, 125, r.stderr);
    assert.ok(r.stderr.includes(expectBrand), `priv.mjs (${engine || "default"}) 应含 ${expectBrand}，实得: ${r.stderr}`);
    assert.equal(r.stderr.includes("cccodroid"), false, `priv.mjs 不应再输出 cccodroid: ${r.stderr}`);
  }

  // 2. cc-mem.mjs：tame 命令未开开关时触发 requireEnabled 提示
  const memHome = path.join(CFG.workspace, "brand-ccmem-home");
  fs.rmSync(memHome, { recursive: true, force: true });
  fs.mkdirSync(memHome, { recursive: true });
  try {
    for (const [engine, expectBrand] of [["codex", "Codnexture"], ["agy", "HachiNeo"], ["", "HachiNeo"]]) {
      const env = { ...process.env, CCAPP_HOME: memHome, CCAPP_ENGINE: engine };
      delete env.APP_ENGINE;
      const r = spawnSync(process.execPath, [ccMemMjs, "tame", "com.example.foo"], { encoding: "utf8", env });
      assert.equal(r.status, 3, r.stderr);
      assert.ok(r.stderr.includes(expectBrand), `cc-mem.mjs (${engine || "default"}) 应含 ${expectBrand}，实得: ${r.stderr}`);
      assert.equal(r.stderr.includes("cccodroid"), false, `cc-mem.mjs 不应再输出 cccodroid: ${r.stderr}`);
    }
  } finally {
    fs.rmSync(memHome, { recursive: true, force: true });
  }

  // 3. usb-adb：list 连不上套接字时按 CCAPP_ENGINE 输出品牌名
  const hasPy = spawnSync(SH, ["-c", "command -v python3"], { encoding: "utf8" }).status === 0;
  if (hasPy) {
    for (const [engine, expectBrand] of [["codex", "Codnexture"], ["agy", "HachiNeo"], ["", "HachiNeo"]]) {
      const env = { ...process.env, CCAPP_PRIV_SOCK: badSock, CCAPP_ENGINE: engine };
      delete env.APP_ENGINE;
      const r = spawnSync("python3", [usbAdb, "list"], { encoding: "utf8", env });
      assert.notEqual(r.status, 0);
      assert.ok(r.stderr.includes(expectBrand), `usb-adb (${engine || "default"}) 应含 ${expectBrand}，实得: ${r.stderr}`);
      assert.equal(r.stderr.includes("cccodroid"), false, `usb-adb 不应再输出 cccodroid: ${r.stderr}`);
    }
  }
  const usbSrc = fs.readFileSync(usbAdb, "utf8");
  assert.equal(/连不上 cccodroid|cccodroid 没有回复/.test(usbSrc), false, "usb-adb 运行时提示不应硬编码 cccodroid");
});
