import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import {
  ANDROID_BUILD_MARKER,
  KOTLINC_MARKER,
  applyComponentCompatPatches,
  detectJavaHome,
  patchAndroidBuildScript,
  patchKotlincScript,
  syncJavaHomeEnv,
} from "../gw/comp-compat.mjs";

const OLD_ANDROID_BUILD_SCRIPT = `#!/usr/bin/env python3
import os
import shutil
import subprocess
import sys
import tempfile

PREFIX = os.environ.get("PREFIX") or sys.prefix
BIN = os.path.join(PREFIX, "bin")

def tool(name, required=True):
    path = os.path.join(BIN, name)
    if os.path.isfile(path) and os.access(path, os.X_OK):
        return path
    found = shutil.which(name)
    if found:
        return found
    if required:
        raise SystemExit(2)
    return None

def run(cmd, env=None, cwd=None, capture=False):
    p = subprocess.run(cmd, env=env, cwd=cwd, text=True, errors="replace",
                       stdout=subprocess.PIPE if capture else None,
                       stderr=subprocess.STDOUT if capture else None)
    return p.returncode, (p.stdout or "")

def java_home():
    java = shutil.which("java")
    if not java:
        return None
    return os.path.dirname(os.path.dirname(os.path.realpath(java)))

def cmd_selftest():
    tmp = tempfile.mkdtemp(prefix="android-build-", dir=os.environ.get("TMPDIR") or None)
    try:
        proj = os.path.join(tmp, "project")
        os.makedirs(os.path.join(proj, "src", "main", "java"))
        env = os.environ.copy()
        env["GRADLE_USER_HOME"] = os.path.join(tmp, "gradle-home")
        jh = java_home()
        if jh:
            env["JAVA_HOME"] = jh
        code, out = run([tool("gradle"), "--no-daemon", "--offline", "--console=plain", "-q", "jar"],
                        env=env, cwd=proj, capture=True)
        print(out.strip())
        return code
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

if __name__ == "__main__":
    mode = sys.argv[1] if len(sys.argv) > 1 else "java_home"
    if mode == "selftest":
        raise SystemExit(cmd_selftest())
    print(java_home() or "")
`;

const REALISTIC_KOTLINC_SCRIPT = `#!/usr/bin/env bash
findKotlinHome() {
    local source="\${BASH_SOURCE[0]}"
    while [ -h "$source" ] ; do
        local linked="$(readlink "$source")"
        local dir="$(cd -P "$(dirname "$source")" && cd -P "$(dirname "$linked")" && pwd)"
        source="$dir/$(basename "$linked")"
    done
    (cd -P "$(dirname "$source")/.." && pwd)
}

findJavaVersion() {
    regex='^.*version "([[:digit:]]+).*$'
    while read -r line; do
        if [[ "$line" =~ $regex ]]; then
            echo \${BASH_REMATCH[1]}
        fi
    done <<< $("\${JAVACMD:=java}" -version 2>&1)
}

KOTLIN_HOME="$(findKotlinHome)"
[ -n "$JAVA_OPTS" ] || JAVA_OPTS="-Xmx512M -Xms128M"

declare -a java_args
declare -a kotlin_args

while [ $# -gt 0 ]; do
  case "$1" in
    -D*)
      java_args=("\${java_args[@]}" "$1")
      shift
      ;;
    -J*)
      java_args=("\${java_args[@]}" "\${1:2}")
      if [ "x\${1:2}" = "x" ]; then
        echo "error: empty -J argument"
        exit 1
      fi
      shift
      ;;
    *)
      kotlin_args=("\${kotlin_args[@]}" "$1")
      shift
      ;;
  esac
done

if [ -z "$JAVACMD" -a -n "$JAVA_HOME" -a -x "$JAVA_HOME/bin/java" ]; then
    JAVACMD="$JAVA_HOME/bin/java"
fi

declare -a kotlin_app
java_version="$(findJavaVersion)"
kotlin_app=("\${KOTLIN_HOME}/lib/kotlin-preloader.jar" "org.jetbrains.kotlin.preloading.Preloader")

"\${JAVACMD:=java}" $JAVA_OPTS "\${java_args[@]}" -cp "\${kotlin_app[@]}" "\${kotlin_args[@]}"
`;

function mkTmpDir(t) {
  const base = process.env.CCAPP_TMP || process.env.TMPDIR || os.tmpdir();
  const dir = fs.mkdtempSync(path.join(base, "comp-compat-"));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  return dir;
}

function makeFakeJdk(rootDir, relName, { mode = 0o600 } = {}) {
  const jdk = path.join(rootDir, relName);
  const javaBin = path.join(jdk, "bin", "java");
  fs.mkdirSync(path.dirname(javaBin), { recursive: true });
  fs.writeFileSync(javaBin, "#!/bin/sh\necho fake-java\n", { mode });
  fs.chmodSync(javaBin, mode);
  return jdk;
}

function runPythonScript(scriptPath, args, env) {
  const py = process.env.PYTHON3 || "python3";
  const r = spawnSync(py, [scriptPath, ...args], { env, encoding: "utf8" });
  assert.equal(r.error, undefined, `python3 spawn failed: ${r.error?.message}`);
  return r;
}

test("android-build patch: targetSdk 36 loader-bin 在 PATH 首位且 usr/bin/java 无 X_OK 时正确返回真实 JDK", (t) => {
  const root = mkTmpDir(t);
  const usr = path.join(root, "usr");
  const loaderBin = path.join(root, "loader-bin");
  const fakeLibccrun = path.join(root, "fake", "data", "app", "lib", "arm64", "libccrun.so");
  fs.mkdirSync(path.join(usr, "bin"), { recursive: true });
  fs.mkdirSync(loaderBin, { recursive: true });
  fs.mkdirSync(path.dirname(fakeLibccrun), { recursive: true });
  fs.writeFileSync(fakeLibccrun, "#!/bin/sh\nexit 0\n", { mode: 0o755 });
  fs.chmodSync(fakeLibccrun, 0o755);
  fs.symlinkSync(fakeLibccrun, path.join(loaderBin, "java"));

  // 构造真实 JDK，故意 chmod 0o600（无 X_OK，模拟 Android 16 targetSdk 36 SELinux access(X_OK)=False）
  const jdk21 = makeFakeJdk(path.join(usr, "lib", "jvm"), "java-21-openjdk", { mode: 0o600 });
  fs.symlinkSync(path.join(jdk21, "bin", "java"), path.join(usr, "bin", "java"));

  const abPath = path.join(usr, "bin", "android-build");
  fs.writeFileSync(abPath, OLD_ANDROID_BUILD_SCRIPT, { mode: 0o750 });
  fs.chmodSync(abPath, 0o750);

  const baseEnv = {
    ...process.env,
    PREFIX: usr,
    PATH: `${loaderBin}:${path.join(usr, "bin")}:${process.env.PATH || "/usr/bin:/bin"}`,
  };
  delete baseEnv.JAVA_HOME;

  // 修补前复现 BUG-001：误判到 /fake/data/app/lib
  const before = runPythonScript(abPath, ["java_home"], baseEnv);
  assert.equal(before.status, 0, before.stderr);
  assert.equal(before.stdout.trim(), fs.realpathSync(path.join(root, "fake", "data", "app", "lib")));

  // 应用修补
  const res = applyComponentCompatPatches(usr);
  assert.deepEqual(res, { androidBuildPatched: true, kotlincPatched: false });
  assert.equal(fs.lstatSync(abPath).mode & 0o777, 0o750);

  // 修补后：即便 loader-bin/java 排在 PATH 首位且 usr/bin/java 无 X_OK，仍精准返回真实 JDK
  const after = runPythonScript(abPath, ["java_home"], baseEnv);
  assert.equal(after.status, 0, after.stderr);
  assert.equal(after.stdout.trim(), fs.realpathSync(jdk21));
  assert.ok(!after.stdout.includes("/data/app/"));

  // 去掉 usr/bin/java 时回落扫描 $PREFIX/lib/jvm，仍选中 java-21-openjdk
  fs.unlinkSync(path.join(usr, "bin", "java"));
  makeFakeJdk(path.join(usr, "lib", "jvm"), "java-17-openjdk", { mode: 0o600 });
  const viaScan = runPythonScript(abPath, ["java_home"], baseEnv);
  assert.equal(viaScan.status, 0, viaScan.stderr);
  assert.equal(viaScan.stdout.trim(), jdk21);

  // usr/bin/java 为普通文件（非软链）时不把 $PREFIX 当 JAVA_HOME，继续回落 lib/jvm
  fs.writeFileSync(path.join(usr, "bin", "java"), "#!/bin/sh\n", { mode: 0o600 });
  const viaWrapper = runPythonScript(abPath, ["java_home"], baseEnv);
  assert.equal(viaWrapper.status, 0, viaWrapper.stderr);
  assert.equal(viaWrapper.stdout.trim(), jdk21);
});

test("android-build patch: 保留合法外部 JAVA_HOME、修复无效/中毒 JAVA_HOME（含 selftest）", (t) => {
  const root = mkTmpDir(t);
  const usr = path.join(root, "usr");
  const loaderBin = path.join(root, "loader-bin");
  const fakeLibccrun = path.join(root, "fake", "data", "app", "lib", "arm64", "libccrun.so");
  fs.mkdirSync(path.join(usr, "bin"), { recursive: true });
  fs.mkdirSync(loaderBin, { recursive: true });
  fs.mkdirSync(path.dirname(fakeLibccrun), { recursive: true });
  fs.writeFileSync(fakeLibccrun, "#!/bin/sh\nexit 0\n", { mode: 0o755 });
  fs.chmodSync(fakeLibccrun, 0o755);
  fs.symlinkSync(fakeLibccrun, path.join(loaderBin, "java"));

  const jdk21 = makeFakeJdk(path.join(usr, "lib", "jvm"), "java-21-openjdk", { mode: 0o600 });
  const customJdk = makeFakeJdk(root, "custom-jdk", { mode: 0o600 });

  // 构造假 gradle 桩打印收到的 JAVA_HOME
  const fakeGradle = path.join(loaderBin, "gradle");
  fs.writeFileSync(fakeGradle, "#!/bin/sh\necho \"GRADLE_JAVA_HOME=$JAVA_HOME\"\n", { mode: 0o755 });
  fs.chmodSync(fakeGradle, 0o755);

  const abPath = path.join(usr, "bin", "android-build");
  fs.writeFileSync(abPath, OLD_ANDROID_BUILD_SCRIPT, { mode: 0o755 });
  assert.equal(patchAndroidBuildScript(usr), true);

  const baseEnv = {
    ...process.env,
    PREFIX: usr,
    PATH: `${loaderBin}:${path.join(usr, "bin")}:${process.env.PATH || "/usr/bin:/bin"}`,
  };

  // 1) 外部显式传入合法 JAVA_HOME：selftest 必须原样保留
  const rCustom = runPythonScript(abPath, ["selftest"], { ...baseEnv, JAVA_HOME: customJdk });
  assert.equal(rCustom.status, 0, rCustom.stderr);
  assert.equal(rCustom.stdout.trim(), `GRADLE_JAVA_HOME=${customJdk}`);

  // 2) 外部传入不存在的 JAVA_HOME：自动回落真实 JDK
  const rBad = runPythonScript(abPath, ["selftest"], { ...baseEnv, JAVA_HOME: path.join(root, "nonexistent-jdk") });
  assert.equal(rBad.status, 0, rBad.stderr);
  assert.equal(rBad.stdout.trim(), `GRADLE_JAVA_HOME=${jdk21}`);

  // 3) 外部传入误指 /data/app/... 的 JAVA_HOME：拒绝并回落真实 JDK
  const rDataApp = runPythonScript(abPath, ["java_home"], { ...baseEnv, JAVA_HOME: "/data/app/pkg-xyz/lib" });
  assert.equal(rDataApp.status, 0, rDataApp.stderr);
  assert.equal(rDataApp.stdout.trim(), jdk21);
});

test("applyComponentCompatPatches: 严格幂等、保留权限、不破坏外部软链、无残留临时文件", (t) => {
  const root = mkTmpDir(t);
  const usr = path.join(root, "usr");
  const abPath = path.join(usr, "bin", "android-build");
  const ktPath = path.join(usr, "opt", "kotlin", "bin", "kotlinc");
  fs.mkdirSync(path.dirname(abPath), { recursive: true });
  fs.mkdirSync(path.dirname(ktPath), { recursive: true });
  fs.writeFileSync(abPath, OLD_ANDROID_BUILD_SCRIPT, { mode: 0o750 });
  fs.chmodSync(abPath, 0o750);
  fs.writeFileSync(ktPath, REALISTIC_KOTLINC_SCRIPT, { mode: 0o700 });
  fs.chmodSync(ktPath, 0o700);

  const first = applyComponentCompatPatches(usr);
  assert.deepEqual(first, { androidBuildPatched: true, kotlincPatched: true });

  const abOnce = fs.readFileSync(abPath, "utf8");
  const ktOnce = fs.readFileSync(ktPath, "utf8");
  assert.ok(abOnce.includes(ANDROID_BUILD_MARKER));
  assert.ok(ktOnce.includes(KOTLINC_MARKER));
  assert.equal(fs.lstatSync(abPath).mode & 0o777, 0o750);
  assert.equal(fs.lstatSync(ktPath).mode & 0o777, 0o700);

  // 第二次调用严格幂等
  const second = applyComponentCompatPatches(usr);
  assert.deepEqual(second, { androidBuildPatched: false, kotlincPatched: false });
  assert.equal(fs.readFileSync(abPath, "utf8"), abOnce);
  assert.equal(fs.readFileSync(ktPath, "utf8"), ktOnce);
  assert.equal(fs.lstatSync(abPath).mode & 0o777, 0o750);
  assert.equal(fs.lstatSync(ktPath).mode & 0o777, 0o700);

  // 无临时文件残留
  assert.deepEqual(fs.readdirSync(path.dirname(abPath)).filter((n) => n.includes(".compat-")), []);
  assert.deepEqual(fs.readdirSync(path.dirname(ktPath)).filter((n) => n.includes(".compat-")), []);

  // 软链安全：目标为软链时不改写也不破坏外部目标
  const usrLink = path.join(root, "usr-link");
  const extAb = path.join(root, "external-ab");
  const extKt = path.join(root, "external-kt");
  fs.writeFileSync(extAb, OLD_ANDROID_BUILD_SCRIPT, { mode: 0o755 });
  fs.writeFileSync(extKt, REALISTIC_KOTLINC_SCRIPT, { mode: 0o755 });
  fs.mkdirSync(path.join(usrLink, "bin"), { recursive: true });
  fs.mkdirSync(path.join(usrLink, "opt", "kotlin", "bin"), { recursive: true });
  fs.symlinkSync(extAb, path.join(usrLink, "bin", "android-build"));
  fs.symlinkSync(extKt, path.join(usrLink, "opt", "kotlin", "bin", "kotlinc"));

  assert.deepEqual(applyComponentCompatPatches(usrLink), { androidBuildPatched: false, kotlincPatched: false });
  assert.equal(fs.lstatSync(path.join(usrLink, "bin", "android-build")).isSymbolicLink(), true);
  assert.equal(fs.lstatSync(path.join(usrLink, "opt", "kotlin", "bin", "kotlinc")).isSymbolicLink(), true);
  assert.equal(fs.readFileSync(extAb, "utf8"), OLD_ANDROID_BUILD_SCRIPT);
  assert.equal(fs.readFileSync(extKt, "utf8"), REALISTIC_KOTLINC_SCRIPT);

  // 空目录 / 不存在路径兜底不抛出
  assert.deepEqual(applyComponentCompatPatches(""), { androidBuildPatched: false, kotlincPatched: false });
  assert.deepEqual(applyComponentCompatPatches(path.join(root, "missing")), { androidBuildPatched: false, kotlincPatched: false });
});

test("kotlinc patch: bash -n 语法合法、Android 下默认注入 -Dkotlin.colors.enabled=false 且不覆盖显式配置", (t) => {
  const root = mkTmpDir(t);
  const usr = path.join(root, "usr");
  const ktPath = path.join(usr, "opt", "kotlin", "bin", "kotlinc");
  fs.mkdirSync(path.dirname(ktPath), { recursive: true });
  fs.writeFileSync(ktPath, REALISTIC_KOTLINC_SCRIPT, { mode: 0o755 });

  assert.equal(patchKotlincScript(usr), true);
  const patched = fs.readFileSync(ktPath, "utf8");
  assert.ok(patched.includes(KOTLINC_MARKER));
  assert.ok(patched.includes('"-Dkotlin.colors.enabled=false"'));
  assert.ok(patched.indexOf(KOTLINC_MARKER) < patched.indexOf('"${JAVACMD:=java}" $JAVA_OPTS'));

  // 1) bash -n 校验脚本语法合法
  const syntax = spawnSync("bash", ["-n", ktPath], { encoding: "utf8" });
  assert.equal(syntax.error, undefined, `bash spawn failed: ${syntax.error?.message}`);
  assert.equal(syntax.status, 0, `bash -n failed: ${syntax.stderr}`);

  // 2) 真实 bash 执行分支验证（若在非 Android Linux CI 上无 /system/bin/linker64，构造副本将哨兵指向临时存在文件以实测全部逻辑）
  const bashBin = spawnSync("sh", ["-c", "command -v bash"], { encoding: "utf8" }).stdout.trim() || "/usr/bin/env bash";
  const fakeJava = path.join(root, "fake-java");
  fs.writeFileSync(
    fakeJava,
    `#!${bashBin}
if [ "$1" = "-version" ]; then
  echo 'openjdk version "21.0.13.1" 2026-01-01' >&2
  exit 0
fi
for a in "$@"; do
  printf '%s\\n' "$a"
done
`,
    { mode: 0o755 },
  );
  fs.chmodSync(fakeJava, 0o755);

  let runTarget = ktPath;
  if (!fs.existsSync("/system/bin/linker64")) {
    const markerFile = path.join(root, "fake-linker64");
    fs.writeFileSync(markerFile, "1");
    runTarget = path.join(usr, "opt", "kotlin", "bin", "kotlinc-android-sim");
    fs.writeFileSync(runTarget, patched.replace("/system/bin/linker64", markerFile), { mode: 0o755 });
    fs.chmodSync(runTarget, 0o755);
  }

  const runKt = (args, extraEnv = {}) => {
    const env = { ...process.env, JAVACMD: fakeJava, ...extraEnv };
    if (!("JAVA_OPTS" in extraEnv)) delete env.JAVA_OPTS;
    const r = spawnSync("bash", [runTarget, ...args], { env, encoding: "utf8" });
    assert.equal(r.status, 0, r.stderr);
    return r.stdout.split("\n").filter(Boolean);
  };

  // 默认：注入 -Dkotlin.colors.enabled=false
  const defArgs = runKt(["-version"]);
  assert.ok(defArgs.includes("-Dkotlin.colors.enabled=false"), `expected disable flag in: ${defArgs.join(" ")}`);

  // 用户显式 -Dkotlin.colors.enabled=true：不覆盖、不重复追加 =false
  const explicitD = runKt(["-Dkotlin.colors.enabled=true", "-version"]);
  assert.ok(explicitD.includes("-Dkotlin.colors.enabled=true"));
  assert.ok(!explicitD.includes("-Dkotlin.colors.enabled=false"));

  // 用户显式 -J-Dkotlin.colors.enabled=true：不覆盖、不重复追加 =false
  const explicitJ = runKt(["-J-Dkotlin.colors.enabled=true", "-version"]);
  assert.ok(explicitJ.includes("-Dkotlin.colors.enabled=true"));
  assert.ok(!explicitJ.includes("-Dkotlin.colors.enabled=false"));

  // 用户通过 JAVA_OPTS 显式设置：不覆盖、不重复追加 =false
  const viaOpts = runKt(["-version"], { JAVA_OPTS: "-Xmx256M -Dkotlin.colors.enabled=true" });
  assert.ok(viaOpts.includes("-Dkotlin.colors.enabled=true"));
  assert.ok(!viaOpts.includes("-Dkotlin.colors.enabled=false"));
});

test("detectJavaHome / syncJavaHomeEnv: 探测真实 JDK、修复损坏 JAVA_HOME、保留合法 JAVA_HOME", (t) => {
  const root = mkTmpDir(t);
  const usr = path.join(root, "usr");
  fs.mkdirSync(path.join(usr, "bin"), { recursive: true });

  // 未装 JDK 时返回 null 且不写入 env
  assert.equal(detectJavaHome(usr), null);
  const emptyEnv = {};
  assert.equal(syncJavaHomeEnv(usr, emptyEnv), null);
  assert.equal("JAVA_HOME" in emptyEnv, false);

  // 安装多个 JDK：扫描 lib/jvm 时优先选含 java-21 的目录（即便无 X_OK）
  makeFakeJdk(path.join(usr, "lib", "jvm"), "java-17-openjdk", { mode: 0o600 });
  const jdk21 = makeFakeJdk(path.join(usr, "lib", "jvm"), "java-21-openjdk", { mode: 0o600 });
  makeFakeJdk(path.join(usr, "lib", "jvm"), "java-25-openjdk", { mode: 0o600 });
  assert.equal(detectJavaHome(usr), jdk21);

  // usr/bin/java 软链指向特定 JDK 时优先采用该规范目录
  const jdk17 = path.join(usr, "lib", "jvm", "java-17-openjdk");
  fs.symlinkSync(path.join(jdk17, "bin", "java"), path.join(usr, "bin", "java"));
  assert.equal(detectJavaHome(usr), fs.realpathSync(jdk17));

  // usr/bin/java 误指 loader-bin 时排除并回落 lib/jvm
  const loaderBin = path.join(root, "loader-bin");
  fs.mkdirSync(loaderBin, { recursive: true });
  fs.writeFileSync(path.join(loaderBin, "java"), "#!/bin/sh\n", { mode: 0o755 });
  fs.unlinkSync(path.join(usr, "bin", "java"));
  fs.symlinkSync(path.join(loaderBin, "java"), path.join(usr, "bin", "java"));
  assert.equal(detectJavaHome(usr), jdk21);

  // syncJavaHomeEnv: 空值补齐
  const e1 = {};
  assert.equal(syncJavaHomeEnv(usr, e1), jdk21);
  assert.equal(e1.JAVA_HOME, jdk21);

  // syncJavaHomeEnv: 损坏或误指 /data/app/ 的 JAVA_HOME 被修复
  const e2 = { JAVA_HOME: "/data/app/ha.chi.neo-xxx/lib" };
  assert.equal(syncJavaHomeEnv(usr, e2), jdk21);
  assert.equal(e2.JAVA_HOME, jdk21);

  const e3 = { JAVA_HOME: path.join(root, "does-not-exist") };
  assert.equal(syncJavaHomeEnv(usr, e3), jdk21);
  assert.equal(e3.JAVA_HOME, jdk21);

  // syncJavaHomeEnv: 合法用户自配 JAVA_HOME 原样保留
  const customJdk = makeFakeJdk(root, "my-custom-jdk", { mode: 0o600 });
  const e4 = { JAVA_HOME: customJdk };
  assert.equal(syncJavaHomeEnv(usr, e4), customJdk);
  assert.equal(e4.JAVA_HOME, customJdk);
});
