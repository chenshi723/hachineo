// R-103：原生库清单（七源八库 + 独立预编译 7zz + 辅助脚本 + 派生加载器）离线联检单测
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import {
  checkNativeOutputs,
  parseBuildShNativeOutputs,
  parseEnvJavaNativeConsumers,
} from "./check-native-outputs.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "..");
const REAL_MANIFEST = JSON.parse(fs.readFileSync(path.join(HERE, "native-outputs.json"), "utf8"));
const REAL_BUILD = fs.readFileSync(path.join(REPO, "scripts/build.sh"), "utf8");
const REAL_ENV = fs.readFileSync(path.join(REPO, "android/java/ha/chi/neo/Env.java"), "utf8");
const REAL_NATIVE_FILES = fs.readdirSync(path.join(REPO, "android/native"), { withFileTypes: true })
  .filter((e) => e.isFile())
  .map((e) => e.name)
  .sort();

function cloneManifest() {
  return structuredClone(REAL_MANIFEST);
}

test("正例：真实仓库七源八库、预编译 7zz、execpath.cjs 与 libldlinux.so 全量联检通过（API + CLI）", () => {
  const res = checkNativeOutputs({ root: REPO });
  assert.equal(res.ok, true, `真实仓库联检失败：\n${res.errors.join("\n")}`);
  assert.deepEqual(res.summary, {
    cSources: 7,
    compiledLibs: 8,
    prebuiltLibs: 1,
    nativeHelpers: 1,
    derivedLoaders: 1,
  });

  // 显式核对同源双变体：exec-shim.c -> libccexecshim.so (glibc) + libccexecshimb.so (bionic)
  const parsedBuild = parseBuildShNativeOutputs(REAL_BUILD);
  const execShimBuilds = parsedBuild.compiled.filter((x) => x.source === "android/native/exec-shim.c");
  assert.deepEqual(execShimBuilds.map((x) => x.output), ["libccexecshim.so", "libccexecshimb.so"]);
  assert.equal(execShimBuilds[0].flags.includes("-DBIONIC"), false);
  assert.equal(execShimBuilds[1].flags.includes("-DBIONIC"), true);
  assert.equal(execShimBuilds[1].flags.includes("-ldl"), true);

  // 7zz 只在 prebuiltCopies / prebuiltShaChecks 中，绝不在 compiled 中
  assert.equal(parsedBuild.compiled.some((x) => x.output === "libcc7zz.so"), false);
  assert.ok(parsedBuild.prebuiltCopies.includes("libcc7zz.so"));
  assert.ok(parsedBuild.prebuiltShaChecks.includes("libcc7zz.so"));

  // Env.java 消费解析核对
  const parsedEnv = parseEnvJavaNativeConsumers(REAL_ENV);
  for (const lib of [
    "libccenosys.so",
    "libccenosysrun.so",
    "libccptyhost.so",
    "libccexecshim.so",
    "libccexecshimb.so",
    "libccrun.so",
    "libccnodump.so",
    "libccstaticrun.so",
    "libcc7zz.so",
    "libldlinux.so",
  ]) {
    assert.ok(parsedEnv.nlibs.has(lib), `Env.java 应消费 ${lib}`);
  }

  // CLI 入口可独立执行
  const cli = spawnSync(process.execPath, [path.join(HERE, "check-native-outputs.mjs"), "--root", REPO], {
    encoding: "utf8",
  });
  assert.equal(cli.status, 0, `CLI 退出非零:\n${cli.stderr}\n${cli.stdout}`);
  assert.match(cli.stdout, /PASS native-outputs \(7 C sources -> 8 compiled \.so, 1 prebuilt \[7zz\]/);
});

test("反例 1（漏映射必红）：新增未登记 .c 源、build.sh 漏编或 Env.java 引用未登记库均必红", () => {
  // 1a. android/native/ 新增未登记 .c 文件
  const r1 = checkNativeOutputs({
    manifest: cloneManifest(),
    buildShSrc: REAL_BUILD,
    envJavaSrc: REAL_ENV,
    nativeDirFiles: [...REAL_NATIVE_FILES, "mystery-tool.c"],
    checkFilesystem: false,
  });
  assert.equal(r1.ok, false);
  assert.ok(r1.errors.some((e) => /未在清单 compiled 登记的 C 源文件.*mystery-tool\.c/.test(e)), r1.errors.join("\n"));

  // 1b. build.sh 漏编 libccptyhost.so
  const buildMissingPty = REAL_BUILD.replace(
    /\$CC_ANDROID[^\n]*ptyhost\.c"|\$CC_ANDROID[^\n]*\\\n\s*-o\s+"\$NL\/libccptyhost\.so"\s+"\$A\/native\/ptyhost\.c"/,
    "# removed ptyhost build",
  );
  const r2 = checkNativeOutputs({
    manifest: cloneManifest(),
    buildShSrc: buildMissingPty,
    envJavaSrc: REAL_ENV,
    nativeDirFiles: REAL_NATIVE_FILES,
    checkFilesystem: false,
  });
  assert.equal(r2.ok, false);
  assert.ok(r2.errors.some((e) => /scripts\/build\.sh 缺少清单声明的编译产物：libccptyhost\.so/.test(e)), r2.errors.join("\n"));

  // 1c. Env.java 引用清单未登记的 libccghost.so
  const envExtraLib = REAL_ENV.replace(
    'e.put("CCAPP_PTYHOST", nlib("libccptyhost.so"));',
    'e.put("CCAPP_PTYHOST", nlib("libccptyhost.so"));\n        e.put("CCAPP_GHOST", nlib("libccghost.so"));',
  );
  const r3 = checkNativeOutputs({
    manifest: cloneManifest(),
    buildShSrc: REAL_BUILD,
    envJavaSrc: envExtraLib,
    nativeDirFiles: REAL_NATIVE_FILES,
    checkFilesystem: false,
  });
  assert.equal(r3.ok, false);
  assert.ok(r3.errors.some((e) => /Env\.java 引用了清单未登记的原生库：libccghost\.so/.test(e)), r3.errors.join("\n"));

  // 1d. Env.java 漏暴露 CCAPP_LOADER_RUN
  const envDropRun = REAL_ENV.replace('e.put("CCAPP_LOADER_RUN", nlib("libccrun.so"));', "// removed");
  const r4 = checkNativeOutputs({
    manifest: cloneManifest(),
    buildShSrc: REAL_BUILD,
    envJavaSrc: envDropRun,
    nativeDirFiles: REAL_NATIVE_FILES,
    checkFilesystem: false,
  });
  assert.equal(r4.ok, false);
  assert.ok(r4.errors.some((e) => /Env\.java 未将.*libccrun\.so.*CCAPP_LOADER_RUN/.test(e)), r4.errors.join("\n"));
});

test("反例 2（同源双变体缺一或标志错配必红）：exec-shim.c 缺 bionic 变体、缺 -DBIONIC 或误加 -DBIONIC 到 glibc 均必红", () => {
  // 2a. build.sh 删掉 bionic 变体 libccexecshimb.so
  const buildDropBionic = REAL_BUILD.replace(
    /\$CC_ANDROID\s+-DBIONIC[\s\S]*?-o\s+"\$NL\/libccexecshimb\.so"\s+"\$A\/native\/exec-shim\.c"\s+-ldl/,
    "# removed bionic variant",
  );
  const r1 = checkNativeOutputs({
    manifest: cloneManifest(),
    buildShSrc: buildDropBionic,
    envJavaSrc: REAL_ENV,
    nativeDirFiles: REAL_NATIVE_FILES,
    checkFilesystem: false,
  });
  assert.equal(r1.ok, false);
  assert.ok(r1.errors.some((e) => /缺少清单声明的编译产物：libccexecshimb\.so/.test(e)), r1.errors.join("\n"));

  // 2b. build.sh 编译 libccexecshimb.so 时漏了 -DBIONIC
  const buildNoBionicMacro = REAL_BUILD.replace("$CC_ANDROID -DBIONIC -O2", "$CC_ANDROID -O2");
  const r2 = checkNativeOutputs({
    manifest: cloneManifest(),
    buildShSrc: buildNoBionicMacro,
    envJavaSrc: REAL_ENV,
    nativeDirFiles: REAL_NATIVE_FILES,
    checkFilesystem: false,
  });
  assert.equal(r2.ok, false);
  assert.ok(r2.errors.some((e) => /libccexecshimb\.so.*缺少必需编译标志 -DBIONIC/.test(e)), r2.errors.join("\n"));

  // 2c. 清单把 exec-shim.c 的两个变体都写成同一 variant 名
  const dupVariantManifest = cloneManifest();
  dupVariantManifest.compiled.find((c) => c.output === "libccexecshimb.so").variant = "glibc";
  const r3 = checkNativeOutputs({
    manifest: dupVariantManifest,
    buildShSrc: REAL_BUILD,
    envJavaSrc: REAL_ENV,
    nativeDirFiles: REAL_NATIVE_FILES,
    checkFilesystem: false,
  });
  assert.equal(r3.ok, false);
  assert.ok(r3.errors.some((e) => /同源多变体.*exec-shim\.c.*重复 variant="glibc"/.test(e)), r3.errors.join("\n"));
});

test("反例 3（7zz 混入编译源必红）：清单或 build.sh 将 libcc7zz.so 混入 C 源码编译项均必红", () => {
  // 3a. 清单把 libcc7zz.so 放进 compiled
  const badManifest1 = cloneManifest();
  badManifest1.compiled.push({
    output: "libcc7zz.so",
    source: "android/native/7zz.c",
    variant: "default",
    kind: "executable",
    requiredFlags: ["-O2"],
    forbiddenFlags: [],
    envVars: ["CCAPP_7ZZ"],
    consumers: ["android/java/ha/chi/neo/Env.java"],
  });
  const r1 = checkNativeOutputs({
    manifest: badManifest1,
    buildShSrc: REAL_BUILD,
    envJavaSrc: REAL_ENV,
    nativeDirFiles: REAL_NATIVE_FILES,
    checkFilesystem: false,
  });
  assert.equal(r1.ok, false);
  assert.ok(r1.errors.some((e) => /预编译产物严禁混入 C 源码编译清单 compiled.*libcc7zz\.so/.test(e)), r1.errors.join("\n"));

  // 3b. build.sh 用 $CC_ANDROID 编译 libcc7zz.so
  const badBuild7zz = REAL_BUILD + '\n$CC_ANDROID -O2 -o "$NL/libcc7zz.so" "$A/native/7zz.c"\n';
  const r2 = checkNativeOutputs({
    manifest: cloneManifest(),
    buildShSrc: badBuild7zz,
    envJavaSrc: REAL_ENV,
    nativeDirFiles: REAL_NATIVE_FILES,
    checkFilesystem: false,
  });
  assert.equal(r2.ok, false);
  assert.ok(r2.errors.some((e) => /严禁将预编译 7zz 混入 \$CC_ANDROID 编译命令/.test(e)), r2.errors.join("\n"));

  // 3c. android/native/ 混入 libcc7zz.so
  const r3 = checkNativeOutputs({
    manifest: cloneManifest(),
    buildShSrc: REAL_BUILD,
    envJavaSrc: REAL_ENV,
    nativeDirFiles: [...REAL_NATIVE_FILES, "libcc7zz.so"],
    checkFilesystem: false,
  });
  assert.equal(r3.ok, false);
  assert.ok(r3.errors.some((e) => /android\/native\/ 不得混入预编译产物或二进制库.*libcc7zz\.so/.test(e)), r3.errors.join("\n"));

  // 3d. 清单删掉 prebuilt 里的 libcc7zz.so
  const badManifestNoPrebuilt = cloneManifest();
  badManifestNoPrebuilt.prebuilt = [];
  const r4 = checkNativeOutputs({
    manifest: badManifestNoPrebuilt,
    buildShSrc: REAL_BUILD,
    envJavaSrc: REAL_ENV,
    nativeDirFiles: REAL_NATIVE_FILES,
    checkFilesystem: false,
  });
  assert.equal(r4.ok, false);
  assert.ok(r4.errors.some((e) => /prebuilt 必须单列预编译产物 libcc7zz\.so/.test(e)), r4.errors.join("\n"));
});

test("反例 4（7zz 校验缺失或辅助脚本缺失必红）：build.sh 缺 sha256 核验或 execpath.cjs 复制必红", () => {
  const buildNo7zzSha = REAL_BUILD.replace(/sha256sum libcc7zz\.so/, "echo skip-7zz-sha");
  const r1 = checkNativeOutputs({
    manifest: cloneManifest(),
    buildShSrc: buildNo7zzSha,
    envJavaSrc: REAL_ENV,
    nativeDirFiles: REAL_NATIVE_FILES,
    checkFilesystem: false,
  });
  assert.equal(r1.ok, false);
  assert.ok(r1.errors.some((e) => /缺少预编译产物 SHA-256 校验：libcc7zz\.so/.test(e)), r1.errors.join("\n"));

  const buildNoHelper = REAL_BUILD.replace('cp "$A/native/execpath.cjs" "$A/assets/app/lib/"', "# removed helper");
  const r2 = checkNativeOutputs({
    manifest: cloneManifest(),
    buildShSrc: buildNoHelper,
    envJavaSrc: REAL_ENV,
    nativeDirFiles: REAL_NATIVE_FILES,
    checkFilesystem: false,
  });
  assert.equal(r2.ok, false);
  assert.ok(r2.errors.some((e) => /缺少原生辅助脚本复制：android\/native\/execpath\.cjs/.test(e)), r2.errors.join("\n"));
});
