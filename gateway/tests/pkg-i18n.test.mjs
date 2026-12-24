// pkg CLI 跟随应用语言；未显式传 CCAPP_LANG 时按 POSIX locale 回退，机器输出不翻译。
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { cliLang, L } from "../../android/assets/bin/cli-i18n.mjs";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");
const PKG = path.join(ROOT, "android/assets/bin/pkg.mjs");
const oldLang = process.env.CCAPP_LANG;

function withLang(lang, fn) {
  if (lang == null) delete process.env.CCAPP_LANG; else process.env.CCAPP_LANG = lang;
  try { return fn(); } finally { if (oldLang == null) delete process.env.CCAPP_LANG; else process.env.CCAPP_LANG = oldLang; }
}

test("应用语言优先，独立终端可回退到系统 locale", () => {
  assert.equal(cliLang({ CCAPP_LANG: "en", LANG: "zh_CN.UTF-8" }), "en");
  assert.equal(cliLang({ LANG: "en_US.UTF-8" }), "en");
  assert.equal(cliLang({ LC_ALL: "ja_JP.UTF-8", LANG: "en_US.UTF-8" }), "ja");
  assert.equal(cliLang({ LANG: "ar_SA.UTF-8" }), "ar");
  assert.equal(cliLang({ LANG: "zh_TW.UTF-8" }), "zh-Hant");
  assert.equal(cliLang({ LANG: "zh_CN.UTF-8" }), "zh");
  assert.equal(cliLang({ LANG: "de_DE.UTF-8" }), "en");
  assert.equal(cliLang({}), "zh");
});

test("pkg 英文帮助与状态文案复用词典，变量与包名原样保留且品牌名正确", () => withLang("en", () => {
  assert.equal(L("仓库索引已更新"), "Repository indexes updated");
  const src = fs.readFileSync(PKG, "utf8");
  const m = src.match(/const HELP = L\("((?:[^"\\]|\\.)*)"\)/);
  assert.ok(m, "pkg HELP 应直接由 L() 生成");
  const helpEn = L(JSON.parse('"' + m[1] + '"'));
  assert.match(helpEn, /^Usage: pkg <command> \[arguments\]/);
  assert.match(helpEn, /<command>/);
  assert.doesNotMatch(helpEn, /cccodroid/i);
  assert.equal(L("仓库里没有 {name}", { name: "gradle-1.2" }), "No gradle-1.2 in the repositories");
}));

test("pkg 启动错误跟随 10 语（含 en/fr/ja/ar/zh），退出码不变", () => {
  const missing = path.join(process.env.CCAPP_TMP, "missing-prefix-i18n");
  const app = path.join(process.env.CCAPP_TMP, "pkg-i18n-app"), bin = path.join(app, "bin");
  fs.rmSync(app, { recursive: true, force: true });
  fs.mkdirSync(bin, { recursive: true });
  for (const [name, target] of [["pkg.mjs", PKG], ["cli-i18n.mjs", path.join(ROOT, "android/assets/bin/cli-i18n.mjs")],
    ["lockcheck.mjs", path.join(ROOT, "android/assets/bin/lockcheck.mjs")], ["pgp.mjs", path.join(ROOT, "devkit/pgp.mjs")],
    ["zip-relocate.mjs", path.join(ROOT, "devkit/zip-relocate.mjs")]])
    fs.copyFileSync(target, path.join(bin, name));
  fs.symlinkSync(path.join(ROOT, "gateway/web"), path.join(app, "web"));
  try {
    for (const lang of ["en", "fr", "ja", "ar", "zh"]) {
      const r = spawnSync(process.execPath, [path.join(bin, "pkg.mjs"), "help"], {
        env: { ...process.env, PREFIX: missing, CCAPP_PREFIX: "", CCAPP_LANG: lang }, encoding: "utf8",
      });
      assert.equal(r.status, 1, r.stderr);
      assert.doesNotMatch(r.stderr, /cccodroid/i, `${lang}: ${r.stderr}`);
      if (lang === "en") assert.match(r.stderr, /^pkg: The toolkit is not installed/);
      if (lang === "fr") assert.match(r.stderr, /^pkg : /, "法语冒号后也要分隔正文");
      if (lang === "ja" || lang === "zh") assert.doesNotMatch(r.stderr, /^pkg： /, "东亚全角冒号不额外加空格");
      if (lang === "en" || lang === "fr" || lang === "ar") assert.doesNotMatch(r.stderr, /\p{Script=Han}/u, `${lang}: ${r.stderr}`);
    }
  } finally {
    fs.rmSync(app, { recursive: true, force: true });
  }
});

test("pkg 全部 9 份非简中词典均即时加载（含阿拉伯语）", () => {
  for (const lang of ["en", "ar", "es", "fr", "id", "ja", "ko", "ru", "zh-Hant"]) withLang(lang, () => {
    assert.notEqual(L("仓库索引已更新"), "仓库索引已更新", lang);
    const out = L("仓库里没有 {name}", { name: "nano-9.0" });
    assert.ok(out.includes("nano-9.0"), `${lang}: ${out}`);
    assert.doesNotMatch(out, /\{name\}/, lang);
    assert.doesNotMatch(out, /cccodroid/i, lang);
  });
});

test("pkg --json 与 list-all 保持机器输出格式不变", () => {
  const src = fs.readFileSync(PKG, "utf8");
  assert.match(src, /if \(json\) \{ console\.log\(JSON\.stringify\(d,/);
  assert.match(src, /case "list-all": for \(const n of \[\.\.\.index\(\)\.pkgs\.keys\(\)\]\.sort\(\)\) console\.log\(n\);/);
});

test("对抗回归：cliLang 兼容旧安卓 in_ID、防词首误匹配与原型链注入", () => {
  assert.equal(cliLang({ LANG: "in_ID.UTF-8" }), "id");
  assert.equal(cliLang({ CCAPP_LANG: "in" }), "id");
  assert.equal(cliLang({ CCAPP_LANG: "constructor", LANG: "ja_JP.UTF-8" }), "ja");
  assert.equal(cliLang({ CCAPP_LANG: "constructor" }), "zh");
  assert.equal(cliLang({ LANG: "POSIX" }), "zh");
  assert.equal(cliLang({ LANG: "C.UTF-8" }), "zh");
  assert.equal(cliLang({ CCAPP_LANG: "../../etc/passwd" }), "zh");
  withLang("en", () => {
    assert.equal(L("toString"), "toString");
    assert.equal(L("constructor"), "constructor");
    assert.equal(L("Hello {toString}", {}), "Hello {toString}");
    assert.equal(L("仓库里没有 {name}", { name: "{other}" }), "No {other} in the repositories");
  });
});
