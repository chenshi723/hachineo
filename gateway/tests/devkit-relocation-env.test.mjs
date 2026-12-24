// ─────────────────────────────────────────────────────────────────────
//  devkit-relocation-env.test.mjs —— S2.2 (F09) + S2.3 (F13 / F14) 离线反例与契约回归
// ─────────────────────────────────────────────────────────────────────
import { describe, it } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

import * as compCompat from "../gw/comp-compat.mjs";
import { buildSafeConfigToml } from "../gw/codex-guard.mjs";
import { buildShardLaunchEnv } from "../gw/codex-pool-helpers.mjs";
import { applyCrossPkgToolEnv } from "../gw/engine-catalog.mjs";
import { evaluateCodexArtifactContract } from "../gw/model-capabilities.mjs";

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");

function mkTmp(prefix) {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

function seedCrossPkgPrefix(root, pkg = "ha.chi.codnexture") {
  const filesDir = path.join(root, "data", "user", "0", pkg, "files");
  const usr = path.join(filesDir, "usr");
  for (const rel of [
    "lib/ossl-modules", "lib/gawk", "lib/jvm/java-21-openjdk/bin",
    "etc/tls/certs", "etc/fonts", "etc/ImageMagick-7",
    "libexec/git-core", "share/git-core/templates", "share/terminfo",
    "share/misc", "share/awk", "include/node", "glibc/lib", "bin",
  ]) {
    fs.mkdirSync(path.join(usr, rel), { recursive: true });
  }
  fs.writeFileSync(path.join(usr, "etc/tls/cert.pem"), "APP-CA\n");
  fs.writeFileSync(path.join(usr, "etc/tls/openssl.cnf"), "APP-OSSL\n");
  fs.writeFileSync(path.join(usr, "etc/fonts/fonts.conf"), "<fontconfig/>\n");
  fs.writeFileSync(path.join(usr, "share/misc/magic.mgc"), "MAGIC\n");
  fs.writeFileSync(path.join(usr, "lib/jvm/java-21-openjdk/bin/java"), "#!/bin/sh\necho java\n", { mode: 0o755 });
  fs.writeFileSync(path.join(usr, "glibc/lib/ld-linux-aarch64.so.1"), Buffer.from([0x7f, 0x45, 0x4c, 0x46, 2, 1, 1, 0]));
  fs.writeFileSync(path.join(usr, "bin/bash"), "#!/bin/sh\n", { mode: 0o755 });
  return { filesDir, usr };
}

/** 将 GitHub Actions paths-ignore glob 模式转为正则（支持 ** 与 *） */
function globToRegExp(glob) {
  let re = "^";
  for (let i = 0; i < glob.length; i++) {
    const ch = glob[i];
    if (ch === "*" && glob[i + 1] === "*") {
      if (glob[i + 2] === "/") {
        re += "(?:.*/)?";
        i += 2;
      } else {
        re += ".*";
        i += 1;
      }
    } else if (ch === "*") {
      re += "[^/]*";
    } else if ("\\.[]{}()+-?^$|".includes(ch)) {
      re += "\\" + ch;
    } else {
      re += ch;
    }
  }
  return new RegExp(re + "$");
}

function extractPathsIgnore(yml, eventName) {
  const re = new RegExp(`${eventName}:[\\s\\S]*?paths-ignore:\\s*\\[([^\\]]+)\\]`);
  const m = re.exec(yml);
  assert.ok(m, `apk.yml must define ${eventName}.paths-ignore`);
  return [...m[1].matchAll(/"([^"]+)"/g)].map((x) => x[1]);
}

function isIgnoredByPatterns(filePath, patterns) {
  return patterns.some((p) => globToRegExp(p).test(filePath));
}

// ── F09: 最终合并环境归属校验、自定义 CA 保留、异包阻断、诊断与真实工具可用性探测 ──

describe("S2.2 / F09: Cross-Package Merged Environment Ownership & Tool Probe", () => {
  it("classifies system_provided / app_managed / user_explicit / foreign_pkg and validates all 7 tool domains", (t) => {
    assert.equal(typeof compCompat.classifyEnvOwnership, "function", "comp-compat must export classifyEnvOwnership");
    assert.equal(typeof compCompat.resolveMergedCrossPkgEnv, "function", "comp-compat must export resolveMergedCrossPkgEnv");

    const tmp = mkTmp("devkit-env-owner-");
    t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
    const { filesDir, usr } = seedCrossPkgPrefix(tmp, "ha.chi.codnexture");
    const homeDir = path.join(filesDir, "home");
    fs.mkdirSync(homeDir, { recursive: true });
    const customCa = path.join(homeDir, "corp-custom-ca.pem");
    fs.writeFileSync(customCa, "-----BEGIN CERTIFICATE-----\nCORP\n-----END CERTIFICATE-----\n");

    assert.equal(compCompat.classifyEnvOwnership("/system/fonts", usr), "system_provided");
    assert.equal(compCompat.classifyEnvOwnership(path.join(usr, "etc/tls/cert.pem"), usr), "app_managed");
    assert.equal(compCompat.classifyEnvOwnership(filesDir, usr), "app_managed", "filesDir (TERMUX__ROOTFS) must classify as app_managed matching DevkitCrossPkgEnv.java");
    assert.equal(compCompat.classifyEnvOwnership(customCa, usr), "user_explicit");
    assert.equal(compCompat.classifyEnvOwnership("/data/data/ha.chi.neo/files/usr/etc/tls/cert.pem", usr), "foreign_pkg");

    const missingUserCa = path.join(homeDir, "nonexistent-user-ca.pem");
    const env = {
      SSL_CERT_FILE: customCa,
      CURL_CA_BUNDLE: missingUserCa,
      TYPST_FONT_PATHS: "/system/fonts",
      GIT_EXEC_PATH: "/data/data/ha.chi.neo/files/usr/libexec/git-core",
      GIT_TEMPLATE_DIR: "/data/user/0/ha.chi.neo/files/usr/share/git-core/templates",
      OPENSSL_CONF: "/data/data/ha.chi.neo/files/usr/etc/tls/openssl.cnf",
      JAVA_HOME: "/data/data/ha.chi.neo/files/usr/lib/jvm/java-21-openjdk",
      npm_config_nodedir: "/data/data/ha.chi.neo/files/usr",
      TERMINFO: "/data/data/ha.chi.neo/files/usr/share/terminfo",
      TERMINFO_DIRS: "/data/data/ha.chi.neo/files/usr/share/terminfo:/system/etc/terminfo",
      FONTCONFIG_FILE: "/data/data/ha.chi.neo/files/usr/etc/fonts/fonts.conf",
      LD_LIBRARY_PATH: "/data/data/ha.chi.neo/files/usr/lib:/system/lib64",
      CCAPP_LOADER: "/data/data/ha.chi.neo/files/usr/glibc/lib/ld-linux-aarch64.so.1",
      CCAPP_GLIBC_LIB: "/data/data/ha.chi.neo/files/usr/glibc/lib",
      SHELL: "/data/data/ha.chi.neo/files/usr/bin/bash",
      CCAPP_SHELL: "/data/data/ha.chi.neo/files/usr/bin/bash",
      PATH: "/data/data/ha.chi.neo/files/usr/bin:/system/bin",
    };

    const res = compCompat.resolveMergedCrossPkgEnv(usr, env);

    // 1) 保留有效自定义 CA & 系统路径
    assert.equal(env.SSL_CERT_FILE, customCa, "valid custom user CA must be preserved");
    assert.equal(res.ownership.SSL_CERT_FILE, "user_explicit");
    assert.equal(env.TYPST_FONT_PATHS, "/system/fonts", "system-provided font path must be preserved");
    assert.equal(res.ownership.TYPST_FONT_PATHS, "system_provided");

    // 2) 失效显式路径保留用户原值并产出明确诊断
    assert.equal(env.CURL_CA_BUNDLE, missingUserCa);
    assert.ok(
      res.diagnostics.some((d) => d.key === "CURL_CA_BUNDLE" && d.code === "invalid_explicit_path"),
      "invalid explicit CA path must emit structured invalid_explicit_path diagnostic",
    );

    // 3) 旧包路径绝不覆盖或残留在新包值中（7 大域全覆盖）
    assert.equal(env.GIT_EXEC_PATH, path.join(usr, "libexec/git-core"));
    assert.equal(env.GIT_TEMPLATE_DIR, path.join(usr, "share/git-core/templates"));
    assert.equal(env.OPENSSL_CONF, path.join(usr, "etc/tls/openssl.cnf"));
    assert.equal(env.JAVA_HOME, path.join(usr, "lib/jvm/java-21-openjdk"));
    assert.equal(env.npm_config_nodedir, usr);
    assert.equal(env.TERMINFO, path.join(usr, "share/terminfo"));
    assert.equal(env.FONTCONFIG_FILE, path.join(usr, "etc/fonts/fonts.conf"));
    assert.equal(env.CCAPP_LOADER, path.join(usr, "glibc/lib/ld-linux-aarch64.so.1"));
    assert.equal(env.CCAPP_GLIBC_LIB, path.join(usr, "glibc/lib"));
    assert.equal(env.SHELL, path.join(usr, "bin/bash"));
    assert.equal(env.CCAPP_SHELL, path.join(usr, "bin/bash"));
    assert.deepEqual(
      env.LD_LIBRARY_PATH.split(":"),
      ["/system/lib64"],
      "relocatable cross-pkg LD_LIBRARY_PATH must scrub foreign segment and omit global $PREFIX/lib while keeping /system/lib64",
    );
    // 非可等长重定位超长跨包（>18B）：保留全局 LD_LIBRARY_PATH=$PREFIX/lib 兜底
    const longEnv = { LD_LIBRARY_PATH: "/data/data/ha.chi.neo/files/usr/lib:/system/lib64" };
    compCompat.resolveMergedCrossPkgEnv(usr, longEnv, { appPkg: "com.example.very.long.pkg" });
    assert.deepEqual(
      longEnv.LD_LIBRARY_PATH.split(":"),
      [path.join(usr, "lib"), "/system/lib64"],
      "non-relocatable >18B cross-pkg must keep fallback $PREFIX/lib in LD_LIBRARY_PATH",
    );
    assert.deepEqual(
      env.TERMINFO_DIRS.split(":"),
      [path.join(usr, "share/terminfo"), "/system/etc/terminfo"],
      "TERMINFO_DIRS must scrub foreign pkg segment and keep own terminfo + /system/etc/terminfo",
    );
    assert.deepEqual(env.PATH.split(":"), ["/system/bin"], "PATH must scrub foreign pkg segment and keep /system/bin");

    // 4) flavor=36 TERMUX_APP__DATA_DIR 与 TERMUX_APP__LEGACY_DATA_DIR 双别名自动补齐、异包清洗、陈旧重复归一化与幂等性
    const dataDir = path.dirname(filesDir);
    assert.equal(env.TERMUX_APP__DATA_DIR, dataDir, "unset TERMUX_APP__DATA_DIR must be populated with actual dataDir");
    assert.equal(env.TERMUX_APP__LEGACY_DATA_DIR, "/data/data/ha.chi.codnexture", "unset TERMUX_APP__LEGACY_DATA_DIR must be /data/data/<ownPkg>");
    const rerunRes = compCompat.resolveMergedCrossPkgEnv(usr, env);
    assert.equal(rerunRes.ownership.TERMUX_APP__DATA_DIR, "app_managed");
    assert.equal(rerunRes.ownership.TERMUX_APP__LEGACY_DATA_DIR, "app_managed");
    assert.equal(
      rerunRes.diagnostics.some((d) => d.key === "TERMUX_APP__LEGACY_DATA_DIR" && d.code === "invalid_explicit_path"),
      false,
      "idempotent rerun must not emit false invalid_explicit_path for canonical /data/data/<ownPkg>",
    );

    const foreignDataEnv = {
      TERMUX_APP__DATA_DIR: "/data/data/ha.chi.neo",
      TERMUX_APP__LEGACY_DATA_DIR: "/data/user/0/ha.chi.neo",
    };
    const foreignDataRes = compCompat.resolveMergedCrossPkgEnv(usr, foreignDataEnv);
    assert.equal(foreignDataEnv.TERMUX_APP__DATA_DIR, dataDir);
    assert.equal(foreignDataEnv.TERMUX_APP__LEGACY_DATA_DIR, "/data/data/ha.chi.codnexture");
    assert.ok(foreignDataRes.diagnostics.some((d) => d.key === "TERMUX_APP__DATA_DIR" && d.code === "replaced_foreign_pkg"));
    assert.ok(foreignDataRes.diagnostics.some((d) => d.key === "TERMUX_APP__LEGACY_DATA_DIR" && d.code === "replaced_foreign_pkg"));

    const dupLegacyEnv = { TERMUX_APP__DATA_DIR: "/data/data/ha.chi.codnexture", TERMUX_APP__LEGACY_DATA_DIR: dataDir };
    const dupRes = compCompat.resolveMergedCrossPkgEnv(usr, dupLegacyEnv);
    assert.equal(dupLegacyEnv.TERMUX_APP__DATA_DIR, dataDir, "stale /data/data/<ownPkg> in TERMUX_APP__DATA_DIR must normalize back to primary dataDir");
    assert.equal(dupLegacyEnv.TERMUX_APP__LEGACY_DATA_DIR, "/data/data/ha.chi.codnexture", "stale duplicate own-pkg legacy dir must normalize to /data/data/<ownPkg>");
    assert.equal(dupRes.diagnostics.some((d) => d.key === "TERMUX_APP__DATA_DIR" && d.code === "invalid_explicit_path"), false);

    const subDataEnv = { TERMUX_APP__DATA_DIR: filesDir };
    compCompat.resolveMergedCrossPkgEnv(usr, subDataEnv);
    assert.equal(subDataEnv.TERMUX_APP__DATA_DIR, dataDir, "app-managed subdir in TERMUX_APP__DATA_DIR must normalize to dataDir");

    // 非 /files/usr 嵌套沙盒前缀（如测试沙盒 .../files/home/.cache/sandbox-1/usr）绝不可将 TERMUX_APP__DATA_DIR 误改成 .cache
    const nestedSandboxUsr = path.join(homeDir, ".cache", "sandbox-1", "usr");
    fs.mkdirSync(nestedSandboxUsr, { recursive: true });
    const nestedSandboxEnv = { TERMUX_APP__DATA_DIR: dataDir, TERMUX_APP__LEGACY_DATA_DIR: "/data/data/ha.chi.codnexture" };
    compCompat.resolveMergedCrossPkgEnv(nestedSandboxUsr, nestedSandboxEnv, { appPkg: "ha.chi.codnexture" });
    assert.equal(nestedSandboxEnv.TERMUX_APP__DATA_DIR, dataDir, "non-/files/usr nested sandbox prefix must NOT overwrite TERMUX_APP__DATA_DIR with .cache parent");
    assert.equal(nestedSandboxEnv.TERMUX_APP__LEGACY_DATA_DIR, "/data/data/ha.chi.codnexture");

    const toolEnvMap = {};
    applyCrossPkgToolEnv(toolEnvMap, usr);
    assert.equal(toolEnvMap.TERMUX_APP__DATA_DIR, dataDir, "applyCrossPkgToolEnv must populate TERMUX_APP__DATA_DIR when unset");
    assert.equal(toolEnvMap.TERMUX_APP__LEGACY_DATA_DIR, "/data/data/ha.chi.codnexture", "applyCrossPkgToolEnv must populate TERMUX_APP__LEGACY_DATA_DIR with /data/data/<ownPkg>");

    const mcpToml = buildSafeConfigToml({
      cwd: tmp,
      trusted: true,
      shellEnv: {
        PATH: "/system/bin",
        CCAPP_EXEC: "loader",
        CCAPP_BIONIC_PRELOAD: "/apk/libccexecshimb.so:/usr/lib/libtermux-exec-linker-ld-preload.so",
        TERMUX_APP__DATA_DIR: "/data/user/0/ha.chi.codnexture",
        TERMUX_APP__LEGACY_DATA_DIR: "/data/data/ha.chi.codnexture",
        TERMUX_EXEC__SYSTEM_LINKER_EXEC__MODE: "force",
        ANDROID__BUILD_VERSION_SDK: "35",
      },
      mcpServers: { demo: { command: "node", args: ["srv.mjs"] } },
    });
    const mcpEnvSec = mcpToml.split("[mcp_servers.demo.env]\n")[1] || "";
    assert.match(mcpEnvSec, /^TERMUX_APP__DATA_DIR = "\/data\/user\/0\/ha\.chi\.codnexture"$/m);
    assert.match(mcpEnvSec, /^TERMUX_APP__LEGACY_DATA_DIR = "\/data\/data\/ha\.chi\.codnexture"$/m);
    assert.match(mcpEnvSec, /^TERMUX_EXEC__SYSTEM_LINKER_EXEC__MODE = "force"$/m);
    assert.match(mcpEnvSec, /^ANDROID__BUILD_VERSION_SDK = "35"$/m);

    const anonData = path.join(tmp, "anon-data");
    const anonUsr = path.join(anonData, "files", "usr");
    fs.mkdirSync(anonUsr, { recursive: true });
    const anonEnv = {};
    compCompat.resolveMergedCrossPkgEnv(anonUsr, anonEnv, { appPkg: "../bad" });
    assert.equal(anonEnv.TERMUX_APP__DATA_DIR, anonData);
    assert.equal(anonEnv.TERMUX_APP__LEGACY_DATA_DIR, anonData, "invalid ownPkg must fall back legacy dir to dataDir");
  });

  it("buildShardLaunchEnv preserves valid baseEnv custom CA and blocks foreign-pkg overrides from baseEnv & optEnv", async (t) => {
    const tmp = mkTmp("devkit-shard-env-");
    t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
    const { filesDir, usr } = seedCrossPkgPrefix(tmp, "ha.chi.codnexture");
    const homeDir = path.join(filesDir, "home");
    fs.mkdirSync(homeDir, { recursive: true });
    const customCa = path.join(homeDir, "my-valid-ca.pem");
    fs.writeFileSync(customCa, "-----BEGIN CERTIFICATE-----\nVALID\n-----END CERTIFICATE-----\n");
    const brokenCa = path.join(homeDir, "broken-explicit-ca.pem");

    const baseEnv = {
      PATH: "/data/data/ha.chi.neo/files/usr/bin:/system/bin",
      SSL_CERT_FILE: customCa,
      REQUESTS_CA_BUNDLE: brokenCa,
      GIT_EXEC_PATH: "/data/data/ha.chi.neo/files/usr/libexec/git-core",
    };
    const { mergedEnv, shellEnv, envDiagnostics } = await buildShardLaunchEnv({
      useNetTunnel: false,
      opts: {
        prefix: usr,
        baseEnv,
        clientOptions: {
          env: {
            // 即使调用方 optEnv 带入旧包路径，也绝不允许覆盖新包值
            FONTCONFIG_FILE: "/data/data/ha.chi.neo/files/usr/etc/fonts/fonts.conf",
            JAVA_HOME: "/data/data/ha.chi.neo/files/usr/lib/jvm/java-21-openjdk",
          },
        },
      },
    });

    assert.equal(shellEnv.SSL_CERT_FILE, customCa, "buildShardLaunchEnv must NOT clobber valid user custom CA in shellEnv");
    assert.equal(mergedEnv.SSL_CERT_FILE, undefined, "mergedEnv overlay must NOT clobber valid baseEnv custom CA");
    assert.equal(shellEnv.GIT_EXEC_PATH, path.join(usr, "libexec/git-core"), "foreign GIT_EXEC_PATH must be replaced");
    assert.equal(mergedEnv.GIT_EXEC_PATH, path.join(usr, "libexec/git-core"), "mergedEnv must also neutralize baseEnv foreign GIT_EXEC_PATH");
    assert.equal(shellEnv.FONTCONFIG_FILE, path.join(usr, "etc/fonts/fonts.conf"), "optEnv foreign FONTCONFIG_FILE must be replaced");
    assert.equal(mergedEnv.FONTCONFIG_FILE, path.join(usr, "etc/fonts/fonts.conf"));
    assert.equal(shellEnv.JAVA_HOME, path.join(usr, "lib/jvm/java-21-openjdk"), "optEnv foreign JAVA_HOME must be replaced");
    assert.equal(shellEnv.TERMUX_APP__DATA_DIR, path.dirname(filesDir), "shellEnv must populate TERMUX_APP__DATA_DIR when unset");
    assert.equal(shellEnv.TERMUX_APP__LEGACY_DATA_DIR, "/data/data/ha.chi.codnexture", "shellEnv must populate TERMUX_APP__LEGACY_DATA_DIR with /data/data/<ownPkg>");
    assert.equal(mergedEnv.TERMUX_APP__DATA_DIR, path.dirname(filesDir), "mergedEnv must propagate TERMUX_APP__DATA_DIR");
    assert.equal(mergedEnv.TERMUX_APP__LEGACY_DATA_DIR, "/data/data/ha.chi.codnexture", "mergedEnv must propagate TERMUX_APP__LEGACY_DATA_DIR");
    assert.deepEqual(shellEnv.PATH.split(":"), ["/system/bin"], "shellEnv PATH must not leak foreign pkg");
    assert.ok(Array.isArray(envDiagnostics), "buildShardLaunchEnv should expose structured envDiagnostics");
    assert.ok(
      envDiagnostics.some((d) => d.key === "REQUESTS_CA_BUNDLE" && d.code === "invalid_explicit_path"),
      "broken explicit REQUESTS_CA_BUNDLE must produce diagnostic",
    );
  });

  it("probeToolUsability verifies launcher/shebang/ELF/symlink health beyond bare isFile()", (t) => {
    assert.equal(typeof compCompat.probeToolUsability, "function", "comp-compat must export probeToolUsability");
    const tmp = mkTmp("devkit-probe-");
    t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
    const { usr } = seedCrossPkgPrefix(tmp, "ha.chi.codnexture");

    const emptyFile = path.join(usr, "bin/empty");
    fs.writeFileSync(emptyFile, "");
    const foreignScript = path.join(usr, "bin/stale-script");
    fs.writeFileSync(foreignScript, "#!/data/data/ha.chi.neo/files/usr/bin/sh\necho hi\n", { mode: 0o755 });
    const goodScript = path.join(usr, "bin/good-script");
    fs.writeFileSync(goodScript, `#!${path.join(usr, "bin/bash")}\necho ok\n`, { mode: 0o755 });
    const goodElf = path.join(usr, "bin/good-elf");
    fs.writeFileSync(goodElf, Buffer.from([0x7f, 0x45, 0x4c, 0x46, 2, 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0]), { mode: 0o755 });
    const deadLink = path.join(usr, "bin/dead-link");
    fs.symlinkSync("/data/data/ha.chi.neo/files/usr/bin/missing", deadLink);

    assert.equal(compCompat.probeToolUsability(emptyFile, usr).usable, false, "0-byte file is not usable");
    assert.equal(compCompat.probeToolUsability(foreignScript, usr).usable, false, "foreign-pkg shebang script is not usable");
    assert.equal(compCompat.probeToolUsability(foreignScript, usr).reason, "foreign_pkg_shebang");
    assert.equal(compCompat.probeToolUsability(deadLink, usr).usable, false, "dangling/foreign symlink is not usable");
    assert.equal(compCompat.probeToolUsability(goodScript, usr).usable, true, "own-pkg valid shebang script is usable");
    assert.equal(compCompat.probeToolUsability(goodElf, usr).usable, true, "valid ELF binary is usable");
  });
});

// ── F13: codex-bin.yml 权限隔离/反双通道守卫 + MODIFICATIONS.txt 与 0.179.0 4 补丁及能力合同一致 ──

describe("S2.3 / F13: Codex Release Contract, Workflow Isolation & MODIFICATIONS.txt", () => {
  it("codex-bin.yml keeps build job strictly read-only without signing secrets and blocks dual-channel official release from M", () => {
    const yml = fs.readFileSync(path.join(REPO_ROOT, ".github/workflows/codex-bin.yml"), "utf8");

    // 1) 主仓不得监听 push: tags: 自动发正式 Codex Release（防止 M/P 双通道撞车）
    const onBlock = yml.split("\npermissions:")[0] || "";
    assert.equal(/\bpush:\s*\n\s*tags:/.test(onBlock), false, "M codex-bin.yml must NOT auto-publish on push: tags:");

    // 2) 默认版本对齐已批准的 rust-v0.179.0
    assert.match(yml, /default:\s*["']?rust-v0\.179\.0["']?/, "codex-bin.yml default codex_tag must be rust-v0.179.0");

    // 3) 构建作业只读、严禁接触签名私钥（私钥必须隔离在受保护的 publish-release 作业中）
    const buildJob = yml.split(/\n  publish-release:/)[0] || "";
    const publishJob = yml.split(/\n  publish-release:/)[1] || "";
    assert.ok(publishJob.length > 0, "publish-release job must exist");
    assert.equal(/secrets\.CODEX_MANIFEST_ED25519_KEY/.test(buildJob), false, "build job must NOT receive CODEX_MANIFEST_ED25519_KEY");
    assert.equal(/secrets\.HACHINEO_ED25519_KEY/.test(buildJob), false, "build job must NOT receive HACHINEO_ED25519_KEY");
    assert.equal(/contents:\s*write/.test(buildJob), false, "build job must NOT have contents: write");
    assert.match(publishJob, /environment:\s*codex-release/, "publish-release must use protected environment");
    assert.match(publishJob, /chenshi723\/codex-android-16k/, "publish-release must explicitly declare sole official P repo authority");
    assert.equal(/\s--latest\b/.test(publishJob), false, "M repo publish-release must NEVER promote --latest on official channel");
    assert.match(publishJob, /staging-/, "M repo staging publish must enforce staging-* tag prefix");
    assert.match(yml, /Cargo\.lock/, "codex-bin.yml must gate Cargo.lock drift");
  });

  it("third_party/codex/MODIFICATIONS.txt matches rust-v0.179.0 4-patch set without Cargo.lock drift and documents unknown-artifact contract", () => {
    const notice = fs.readFileSync(path.join(REPO_ROOT, "third_party/codex/MODIFICATIONS.txt"), "utf8");
    assert.match(notice, /rust-v0\.179\.0/, "MODIFICATIONS.txt must reflect approved rust-v0.179.0 baseline");
    assert.equal(notice.includes("rust-v0.178.0"), false, "MODIFICATIONS.txt must not remain on stale rust-v0.178.0");
    assert.equal(/Cargo\.lock\s*\|/.test(notice), false, "MODIFICATIONS.txt must not carry Cargo.lock drift diffstat");

    for (const [patchName, sha] of [
      ["0001-android-selinux-persist-noclobber-fallback.patch", "8e5e6af87057b12be41d11cea1cc637b8829ce2550c3982e18dc02f9cd44c470"],
      ["0002-android-musl-shell-detect-fallback.patch", "a419071acf5e49e2ccfdfd5ad0abe765cae29f96c4c93419316f0a437ac50930"],
      ["0003-android-code-mode-direct-fallback.patch", "537b713e2b3107d08705026a5c5f898f4cbb2ce752bb760d3f40963f96ee9979"],
      ["0004-android-suppress-fallback-warning-and-web-search-schema.patch", "a2123cff7c596ec1744c77df235a9fe442d3f1fb34e869d3cf69b848196fb0fa"],
    ]) {
      assert.ok(notice.includes(patchName), `MODIFICATIONS.txt must list ${patchName}`);
      assert.ok(notice.includes(sha), `MODIFICATIONS.txt must record exact sha256 for ${patchName}`);
    }

    assert.match(notice, /chenshi723\/codex-android-16k/, "MODIFICATIONS.txt must reference sole official issuer P repo");
    assert.match(notice, /unknown/i, "MODIFICATIONS.txt must state unknown-artifact capability contract");

    // 核对运行时未知工件合同：不可默认宣称具备 P3 codeModeDirectFallback
    const unknown = evaluateCodexArtifactContract({ version: "0.179.0", sha256Bin: "a".repeat(64) });
    assert.equal(unknown.status, "unknown_artifact");
    assert.equal(unknown.known, false);
    assert.equal(unknown.codeModeDirectFallback, null);
  });
});

// ── F14: apk.yml 路径过滤不得用 "**.md" 漏触发随包运行时/技能/帮助/许可资源构建 ──

describe("S2.3 / F14: apk.yml Trigger Path Filter Coverage", () => {
  it("push & pull_request paths-ignore never skip packaged runtime .md, skills, tool-intents, licenses or devkit scripts", () => {
    const yml = fs.readFileSync(path.join(REPO_ROOT, ".github/workflows/apk.yml"), "utf8");
    const pushIgnore = extractPathsIgnore(yml, "push");
    const prIgnore = extractPathsIgnore(yml, "pull_request");

    assert.equal(pushIgnore.includes("**.md"), false, "apk.yml push.paths-ignore must NOT contain blanket **.md");
    assert.equal(prIgnore.includes("**.md"), false, "apk.yml pull_request.paths-ignore must NOT contain blanket **.md");

    const mustTriggerApkCi = [
      "android/assets/TOOLS.md",
      "android/assets/runtime/hachineo-runtime/SKILL.md",
      "android/assets/runtime/hachineo-runtime/references/build.md",
      "android/assets/runtime/tool-intents.json",
      "android/assets/whatsnew/v0.3.5.zh.md",
      "android/assets/whatsnew-codex/v0.3.5.en.md",
      "gateway/web/help/zh.md",
      "gateway/web/help-codex/en.md",
      "third_party/codex/MODIFICATIONS.txt",
      "third_party/glibc/README.md",
      "third_party/7zip/README.md",
      "devkit/zip-relocate.mjs",
      "devkit/pgp.mjs",
      "devkit/devkit.mjs",
    ];
    for (const rel of mustTriggerApkCi) {
      assert.equal(isIgnoredByPatterns(rel, pushIgnore), false, `push.paths-ignore must NOT ignore packaged asset ${rel}`);
      assert.equal(isIgnoredByPatterns(rel, prIgnore), false, `pull_request.paths-ignore must NOT ignore packaged asset ${rel}`);
    }

    const pureDocsShouldStayIgnored = [
      "README.md",
      "RULES.md",
      "RULES-GATEWAY.md",
      "docs/known-issues.md",
      "tools/droidhand/README.md",
      "android/java/ha/chi/neo/README.md",
    ];
    for (const rel of pureDocsShouldStayIgnored) {
      assert.equal(isIgnoredByPatterns(rel, pushIgnore), true, `push.paths-ignore should still ignore pure doc ${rel}`);
      assert.equal(isIgnoredByPatterns(rel, prIgnore), true, `pull_request.paths-ignore should still ignore pure doc ${rel}`);
    }
  });
});
