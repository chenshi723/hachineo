// 模块化工具包组件依赖计算（modulesMissingFor）行为契约回归：
// 共用小包允许跨模块重复携带，不得把「已装模块已提供」的包误报给未装模块（如 rust / php / native / legacy），
// 也不得对真正缺失的共享包同时要求装齐所有携带它的未装模块。
import "../gw/config.mjs";
import { after, beforeEach, test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { PREFIX } from "../gw/config.mjs";
import { modulesMissingFor } from "../gw/modules.mjs";

const DK = path.join(PREFIX, "libexec/devkit");
const MODS_DIR = path.join(DK, "modules");
const MJ_PATH = path.join(DK, "modules.json");

function resetModules() {
  fs.rmSync(MJ_PATH, { force: true });
  fs.rmSync(MODS_DIR, { recursive: true, force: true });
}

beforeEach(resetModules);
after(resetModules);

function pkgList(names) {
  return names.map((name) => ({ name, version: "1.0" }));
}

function writeModules(modules, installedIds = []) {
  fs.mkdirSync(DK, { recursive: true });
  fs.writeFileSync(MJ_PATH, JSON.stringify({ snapshot: "s-deps", modules }));
  const inst = new Set(installedIds);
  for (const m of modules) {
    if (m.kind === "base" || !inst.has(m.id)) continue;
    const d = path.join(PREFIX, m.dir);
    fs.mkdirSync(d, { recursive: true });
    fs.writeFileSync(path.join(d, "MANIFEST"), "");
    fs.writeFileSync(path.join(d, ".ok"), "{}\n");
  }
}

function realisticModules() {
  return [
    { id: "base", kind: "base", full: true, dir: "libexec/devkit", deps: [], installed: 300,
      name: { zh: "基础", en: "Base" }, packages: pkgList(["libc++", "zlib", "openssl"]) },
    { id: "lib-clang", kind: "shared", full: true, dir: "libexec/devkit/modules/lib-clang", deps: ["base"],
      users: ["build", "rust", "native"], installed: 480,
      name: { zh: "共享运行库（clang）", en: "Shared (clang)" }, packages: pkgList(["clang", "libxml2"]) },
    { id: "lib-guile", kind: "shared", full: true, dir: "libexec/devkit/modules/lib-guile", deps: ["base"],
      users: ["build", "lisp"], installed: 60,
      name: { zh: "共享运行库（guile）", en: "Shared (guile)" }, packages: pkgList(["guile", "libandroid-spawn", "libunistring"]) },
    { id: "lib-libllvm", kind: "shared", full: true, dir: "libexec/devkit/modules/lib-libllvm", deps: ["base"],
      users: ["build", "graphics", "media", "rust", "native"], installed: 160,
      name: { zh: "共享运行库（libllvm）", en: "Shared (libllvm)" }, packages: pkgList(["libllvm", "libxml2"]) },
    { id: "lib-openjdk-21", kind: "shared", full: true, dir: "libexec/devkit/modules/lib-openjdk-21", deps: ["base"],
      users: ["android", "jvm"], installed: 274,
      name: { zh: "共享运行库（openjdk-21）", en: "Shared (openjdk-21)" },
      packages: pkgList(["openjdk-21", "dbus", "pulseaudio", "libandroid-execinfo", "libandroid-spawn", "libltdl", "libx11"]) },
    { id: "cli", kind: "module", full: true, dir: "libexec/devkit/modules/cli", deps: ["base"], installed: 103,
      name: { zh: "命令行增强", en: "CLI extras" }, packages: pkgList(["libevent", "fontconfig"]) },
    { id: "build", kind: "module", full: true, dir: "libexec/devkit/modules/build",
      deps: ["base", "lib-clang", "lib-guile", "lib-libllvm"], installed: 117,
      name: { zh: "C/C++ 构建", en: "C/C++ build" }, packages: pkgList(["cmake", "make", "json-c", "libltdl"]) },
    { id: "android", kind: "module", full: true, dir: "libexec/devkit/modules/android",
      deps: ["base", "lib-openjdk-21"], installed: 24,
      name: { zh: "安卓打包", en: "Android packaging" }, packages: pkgList(["aapt2", "apksigner"]) },
    { id: "graphics", kind: "module", full: true, dir: "libexec/devkit/modules/graphics",
      deps: ["base", "lib-libllvm"], installed: 38,
      name: { zh: "GPU 图形", en: "GPU graphics" }, packages: pkgList(["mesa", "libx11"]) },
    { id: "media", kind: "module", full: true, dir: "libexec/devkit/modules/media",
      deps: ["base", "lib-libllvm"], installed: 195,
      name: { zh: "音视频", en: "Media" }, packages: pkgList(["ffmpeg", "libandroid-execinfo", "libx11"]) },
    { id: "extra", kind: "module", full: true, dir: "libexec/devkit/modules/extra", deps: ["base"], installed: 374,
      name: { zh: "文档与数据", en: "Docs & data" }, packages: pkgList(["pango", "libxml2", "libandroid-execinfo", "libltdl", "libx11"]) },
    { id: "rust", kind: "module", full: false, dir: "libexec/devkit/modules/rust",
      deps: ["base", "lib-clang", "lib-libllvm"], installed: 696,
      name: { zh: "Rust 语言", en: "Rust" }, packages: pkgList(["rust", "libandroid-execinfo"]) },
    { id: "jvm", kind: "module", full: false, dir: "libexec/devkit/modules/jvm",
      deps: ["base", "lib-openjdk-21"], installed: 339,
      name: { zh: "JVM 语言", en: "JVM" }, packages: pkgList(["kotlin"]) },
    { id: "php", kind: "module", full: false, dir: "libexec/devkit/modules/php", deps: ["base"], installed: 109,
      name: { zh: "PHP", en: "PHP" }, packages: pkgList(["php", "libxml2"]) },
    { id: "lisp", kind: "module", full: false, dir: "libexec/devkit/modules/lisp",
      deps: ["base", "lib-guile"], installed: 103,
      name: { zh: "Lisp 与 Scheme", en: "Lisp & Scheme" }, packages: pkgList(["sbcl"]) },
    { id: "native", kind: "module", full: false, dir: "libexec/devkit/modules/native",
      deps: ["base", "lib-clang", "lib-libllvm"], installed: 203,
      name: { zh: "现代编译型语言", en: "Modern compiled" }, packages: pkgList(["nim", "libandroid-spawn"]) },
    { id: "legacy", kind: "module", full: false, dir: "libexec/devkit/modules/legacy", deps: ["base"], installed: 35,
      name: { zh: "复古语言", en: "Retro languages" },
      packages: pkgList(["tcl", "json-c", "libandroid-execinfo", "libltdl", "libxml2"]) },
  ];
}

test("已装模块已提供共用小包时，不得把携带同包的未装模块（rust / php / native / legacy）误判为缺失", () => {
  writeModules(realisticModules(), [
    "lib-clang", "lib-guile", "lib-libllvm", "lib-openjdk-21",
    "cli", "build", "android", "graphics", "media", "extra",
  ]);
  // 无头 Chromium：依赖 libandroid-execinfo / libxml2 / libltdl 等已由已装模块提供的包
  assert.deepEqual(
    modulesMissingFor(["zlib", "dbus", "ffmpeg", "mesa", "pango", "libevent", "libunistring", "libandroid-execinfo", "libxml2", "libltdl"]),
    [],
  );
  // 安卓构建（Gradle）/ APK 检查工具：依赖 openjdk-21 + libandroid-execinfo + libandroid-spawn + libltdl
  assert.deepEqual(
    modulesMissingFor(["openjdk-21", "libandroid-execinfo", "libandroid-spawn", "libltdl", "libx11"]),
    [],
  );
  // 支持 { name, version } 对象形式 baseDeps
  assert.deepEqual(
    modulesMissingFor([{ name: "libandroid-execinfo", version: "0.1" }, { name: "libxml2", version: "2.15" }]),
    [],
  );
});

test("仅装 base 时对缺失依赖求最小覆盖，不连带报出多余模块", () => {
  writeModules(realisticModules(), []);
  // Gradle 只需 android（装 android 会自动带入 lib-openjdk-21，进而覆盖所有 5 个依赖包）
  const gradleMiss = modulesMissingFor(["openjdk-21", "libandroid-execinfo", "libandroid-spawn", "libltdl", "libx11"]);
  assert.deepEqual(gradleMiss.map((m) => m.id), ["android"]);

  // GPU 驱动只需 graphics，不会因为 libx11 / libxml2 扯出 media / extra / php / legacy
  const gpuMiss = modulesMissingFor(["mesa", "libllvm", "libx11", "libxml2"]);
  assert.deepEqual(gpuMiss.map((m) => m.id), ["graphics"]);

  // 仅缺多模块共用小包 libxml2 时，优先 full 默认模块中增量最小的 graphics（38 + 160 = 198），而非 legacy / php
  const xmlMiss = modulesMissingFor(["libxml2"]);
  assert.deepEqual(xmlMiss.map((m) => m.id), ["graphics"]);
});

test("唯一提供者（含 full: false 模块）必选且一次覆盖其顺带提供的共用包", () => {
  writeModules(realisticModules(), []);
  // 组件真正需要 rust（唯一在 rust）+ libandroid-execinfo（rust 与 extra/media/legacy 都有）
  // 必须只报 rust，不再额外报 extra 或 legacy
  const miss = modulesMissingFor(["rust", "libandroid-execinfo", "libxml2"]);
  assert.deepEqual(miss.map((m) => m.id), ["rust"]);
});

test("增量体积计入未装共享层：共享层未装时避开大共享层，共享层已装后再计增量", () => {
  const mods = [
    { id: "base", kind: "base", full: true, dir: "libexec/devkit", deps: [], installed: 100,
      name: { zh: "基础", en: "Base" }, packages: [] },
    { id: "lib-huge", kind: "shared", full: true, dir: "libexec/devkit/modules/lib-huge", deps: ["base"],
      users: ["mod-with-huge"], installed: 500,
      name: { zh: "大共享库", en: "Huge shared" }, packages: pkgList(["huge-core"]) },
    { id: "mod-direct", kind: "module", full: true, dir: "libexec/devkit/modules/mod-direct", deps: ["base"],
      installed: 120, name: { zh: "独立模块", en: "Direct" }, packages: pkgList(["common-lib"]) },
    { id: "mod-with-huge", kind: "module", full: true, dir: "libexec/devkit/modules/mod-with-huge",
      deps: ["base", "lib-huge"], installed: 20,
      name: { zh: "挂共享库的小模块", en: "Small with huge" }, packages: pkgList(["common-lib"]) },
  ];

  // lib-huge 未装：mod-direct (120) < mod-with-huge (20 + 500 = 520)
  writeModules(mods, []);
  assert.deepEqual(modulesMissingFor(["common-lib"]).map((m) => m.id), ["mod-direct"]);

  // lib-huge 已装：mod-with-huge 增量仅 20 < mod-direct (120)
  resetModules();
  writeModules(mods, ["lib-huge"]);
  assert.deepEqual(modulesMissingFor(["common-lib"]).map((m) => m.id), ["mod-with-huge"]);
});

test("兼容仅在 shared.users 声明关联（未写 deps）的模块表，且共享层孤立缺失时仍兜底拦截", () => {
  const mods = [
    { id: "base", kind: "base", dir: "libexec/devkit", packages: [] },
    { id: "lib-s", kind: "shared", dir: "libexec/devkit/modules/lib-s", users: ["u-big", "u-small"],
      installed: 100, name: { zh: "共享层", en: "Shared" }, packages: pkgList(["s-pkg"]) },
    { id: "u-big", kind: "module", dir: "libexec/devkit/modules/u-big", installed: 200,
      name: { zh: "大模块", en: "Big" }, packages: [] },
    { id: "u-small", kind: "module", dir: "libexec/devkit/modules/u-small", installed: 50,
      name: { zh: "小模块", en: "Small" }, packages: [] },
  ];

  // 两个 user 都没装：通过 shared.users 找到较小的 u-small
  writeModules(mods, []);
  assert.deepEqual(modulesMissingFor(["s-pkg"]).map((m) => m.id), ["u-small"]);

  // 异常状态：所有 user 已装，但共享层本身丢失 .ok → 兜底上报共享层本身，不误放行
  resetModules();
  writeModules(mods, ["u-big", "u-small"]);
  assert.deepEqual(modulesMissingFor(["s-pkg"]).map((m) => m.id), ["lib-s"]);
});

test("整包工具包（无 modules.json）、空依赖、未知包均安全返回 []", () => {
  assert.deepEqual(modulesMissingFor(["anything"]), []);
  writeModules(realisticModules(), []);
  assert.deepEqual(modulesMissingFor([]), []);
  assert.deepEqual(modulesMissingFor(null), []);
  assert.deepEqual(modulesMissingFor(["pkg-not-in-any-module"]), []);
});
