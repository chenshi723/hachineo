// 九语 i18n 对齐、品牌卫生、词典键迁移与 /model 行为口径测试（替代旧 fix-d-copy / fix-reg-copy）
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { fileURLToPath } from "node:url";
import { CFG, PATHS } from "../gw/config.mjs";
import { _setSealed, sealed } from "../gw/edition.mjs";
import { _reloadProvidersForTest } from "../gw/providers.mjs";
import { SETTINGS, saveSettings } from "../gw/settings-store.mjs";
import { handleLocalCommand } from "../gw/modelcmd.mjs";
import { setSessModel } from "../gw/sessmodel.mjs";
import { reconcileNow } from "../gw/reconcile.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
const read = (rel) => fs.readFileSync(path.join(ROOT, rel), "utf8");
const ALL_LANGS = ["en", "ar", "es", "fr", "id", "ja", "ko", "ru", "zh-Hant"];
const NON_EN_LANGS = ["ar", "es", "fr", "id", "ja", "ko", "ru", "zh-Hant"];

// 模型决定类 6 个已迁移键：旧键（claude）必须全清，新键（Antigravity）九语齐备
const OLD_KEYS = [
  "（默认，由 claude 决定）",
  "（默认，由 claude 按模型决定）",
  "没指定模型 → <b>由 claude 自己决定</b>（官方账户当前默认 <code>{model}</code>）。",
  "claude 内置默认",
  "该厂商由 claude 自己决定模型，没有可切换的清单。要指定就改 <code>ccapp-providers.json</code> 的 <code>defaultModel</code>。",
  "没设，交给 claude 按窗口决定",
];
const NEW_KEYS = [
  "（默认，由 Antigravity 决定）",
  "（默认，由 Antigravity 按模型决定）",
  "没指定模型 → <b>由 Antigravity 自己决定</b>（官方账户当前默认 <code>{model}</code>）。",
  "Antigravity 内置默认",
  "该厂商由 Antigravity 自己决定模型，没有可切换的清单。要指定就改 <code>ccapp-providers.json</code> 的 <code>defaultModel</code>。",
  "没设，由 Antigravity 按模型窗口决定",
];

// lang-en.js 中允许出现 cccodroid / Claude Code 的仅限于真实磁盘路径与兼容旧 .claude/ 配置的安全拦截提示
const ALLOWED_LEGACY_LANG_EN_KEYS = new Set([
  "组件的运行数据（~/.cccodroid）",
  "共享目录 /sdcard/cccodroid",
  "这些 Claude Code 配置里有越权指令的特征（要模型无视规则、冒充系统消息这一类），HachiNeo 不加载它们，这一轮没有运行。改掉或删掉下面的内容后再发：\n{list}",
]);

function loadLangJsDict(lang, src) {
  const ctx = { window: { I18N_DICT: {} } };
  vm.runInNewContext(src, ctx);
  const dict = ctx.window.I18N_DICT[lang];
  assert.ok(dict && typeof dict === "object", `未能解析 lang-${lang}.js 词典`);
  return dict;
}

test("java-*.json 九语词典：键数 >= 550 且一致、零 cccodroid/Claude Code、镜像与更新通知键齐备", () => {
  const en = JSON.parse(read("android/assets/i18n/java-en.json"));
  const enKeys = Object.keys(en);
  assert.ok(enKeys.length >= 550, `java-en.json 键数 ${enKeys.length} 不应少于 550`);

  assert.equal(en["来自 hachineo.net 镜像"], "from the hachineo.net mirror");
  assert.equal(en[" · 来自 hachineo.net 镜像"], " · from the hachineo.net mirror");
  assert.equal(en["来自 cccodroid.net 镜像"], undefined);
  assert.equal(en[" · 来自 cccodroid.net 镜像"], undefined);
  assert.equal(en["HachiNeo 已更新到 v{0}"], "HachiNeo updated to v{0}");
  assert.match(en["HachiNeo 已更新到 v{0}（系统不让它在后台自己启动）"], /^HachiNeo updated to v\{0\}/);

  for (const lang of ALL_LANGS) {
    const dict = JSON.parse(read(`android/assets/i18n/java-${lang}.json`));
    const keys = Object.keys(dict);
    assert.ok(keys.length >= 550, `java-${lang}.json 键数 ${keys.length} 不应少于 550`);
    assert.equal(keys.length, enKeys.length, `java-${lang}.json 键数应与 java-en.json 一致`);
    for (const [k, v] of Object.entries(dict)) {
      assert.doesNotMatch(String(k), /cccodroid/, `java-${lang}.json 键仍含 cccodroid: ${JSON.stringify(k)}`);
      assert.doesNotMatch(String(k), /Claude Code/, `java-${lang}.json 键仍含 Claude Code: ${JSON.stringify(k)}`);
      assert.doesNotMatch(String(v), /cccodroid/, `java-${lang}.json 键 ${JSON.stringify(k)} 值仍含 cccodroid: ${JSON.stringify(v)}`);
      assert.doesNotMatch(String(v), /Claude Code/, `java-${lang}.json 键 ${JSON.stringify(k)} 值仍含 Claude Code: ${JSON.stringify(v)}`);
    }
    for (const reqKey of [
      "来自 hachineo.net 镜像",
      " · 来自 hachineo.net 镜像",
      "HachiNeo 已更新到 v{0}",
      "HachiNeo 已更新到 v{0}（系统不让它在后台自己启动）",
    ]) {
      assert.ok(typeof dict[reqKey] === "string" && dict[reqKey].length > 0, `java-${lang}.json 缺少或为空: ${reqKey}`);
    }
    assert.equal(dict["来自 cccodroid.net 镜像"], undefined, `java-${lang}.json 不应残留旧镜像键`);
    assert.equal(dict[" · 来自 cccodroid.net 镜像"], undefined, `java-${lang}.json 不应残留旧镜像前缀键`);
  }
});

test("gateway/web/lang-*.js 与 i18n/lang-*.txt：九语序号对齐、6 组模型键迁移完成、lang-en.js 零历史品牌泄漏", () => {
  const enSrc = read("gateway/web/lang-en.js");
  const enDict = loadLangJsDict("en", enSrc);
  const enKeys = Object.keys(enDict);
  assert.ok(enKeys.length > 2000, `lang-en.js 词条数过少: ${enKeys.length}`);

  // 1) 6 组旧键已清、新键齐全、旧英文值不残留
  for (const k of OLD_KEYS) assert.equal(Object.hasOwn(enDict, k), false, `lang-en.js 仍有旧 key：${k}`);
  for (const k of NEW_KEYS) assert.equal(Object.hasOwn(enDict, k), true, `lang-en.js 缺新 key：${k}`);
  assert.doesNotMatch(enSrc, /claude decides/i, "lang-en.js 仍有 claude decides");
  assert.doesNotMatch(enSrc, /claude's built-in default/i, "lang-en.js 仍有 claude's built-in default");
  assert.doesNotMatch(enSrc, /lets claude pick the model/i, "lang-en.js 仍有 lets claude pick the model");

  // 2) 「全部放行」与网关报错等用户可见键使用 HachiNeo / Antigravity
  const allowAllKey = enKeys.find((k) => k.includes("Antigravity 将不再询问，可以直接改写、删除文件，运行任意命令，访问网络"));
  assert.ok(allowAllKey, "lang-en.js 应包含 Antigravity「全部放行」确认框词条");
  assert.match(String(enDict[allowAllKey]), /Antigravity will stop asking/);
  for (const snippet of [
    "打开 HachiNeo 发一条消息",
    "Antigravity CLI 程序和官方签名清单对不上",
    "找不到 Antigravity CLI (agy) 程序",
    "Antigravity CLI 的用户级配置",
  ]) {
    assert.ok(enKeys.some((k) => k.includes(snippet)), `lang-en.js 应包含词条片段: ${snippet}`);
  }

  // 3) 用户可见 lang-en.js 零未登记的 cccodroid / Claude Code 残留
  for (const [k, v] of Object.entries(enDict)) {
    if (ALLOWED_LEGACY_LANG_EN_KEYS.has(k)) continue;
    assert.doesNotMatch(k, /cccodroid|Claude Code/i, `lang-en.js 键含未登记历史品牌词: ${JSON.stringify(k)}`);
    if (typeof v === "string") {
      assert.doesNotMatch(v, /cccodroid|Claude Code/i, `lang-en.js 值含未登记历史品牌词: ${JSON.stringify(k)} => ${JSON.stringify(v)}`);
    }
  }

  // 4) 其余 8 语 lang-*.js 与 i18n/lang-*.txt 序号严格对齐
  for (const lang of NON_EN_LANGS) {
    const dictSrc = read(`gateway/web/lang-${lang}.js`);
    const dict = loadLangJsDict(lang, dictSrc);
    const dictKeys = Object.keys(dict);
    assert.equal(dictKeys.length, enKeys.length, `lang-${lang}.js 词条数应与 lang-en.js 一致`);
    for (const k of OLD_KEYS) assert.equal(Object.hasOwn(dict, k), false, `lang-${lang}.js 仍有旧 key：${k}`);
    for (const k of NEW_KEYS) assert.equal(Object.hasOwn(dict, k), true, `lang-${lang}.js 缺新 key：${k}`);
    assert.doesNotMatch(dictSrc, /由 claude 决定/, `lang-${lang}.js 仍有“由 claude 决定”`);
    assert.doesNotMatch(dictSrc, /claude 自己决定/, `lang-${lang}.js 仍有“claude 自己决定”`);

    const txtLines = read(`i18n/lang-${lang}.txt`).split("\n");
    const byIdx = new Map();
    for (const line of txtLines) {
      const tab = line.indexOf("\t");
      if (tab > 0) byIdx.set(Number(line.slice(0, tab)), line.slice(tab + 1));
    }
    for (const k of NEW_KEYS) {
      const idx = enKeys.indexOf(k) + 1;
      assert.ok(idx > 0, `lang-en.js 缺序号键 ${k}`);
      const val = byIdx.get(idx);
      assert.ok(typeof val === "string" && val.length > 0, `i18n/lang-${lang}.txt 缺序号 ${idx} (${k})`);
      assert.ok(val.includes("Antigravity"), `i18n/lang-${lang}.txt:${idx} 译文未同步 Antigravity: ${val}`);
      assert.ok(!val.includes("claude"), `i18n/lang-${lang}.txt:${idx} 译文仍含 claude: ${val}`);
    }
  }
});

test("modelcmd.mjs /model 与 /autocompact 行为口径：回复写 Antigravity，绝不写「由 claude 决定」", async () => {
  const prevModel = SETTINGS.model;
  const prevEffort = SETTINGS.effort;
  const prevAuto = SETTINGS.autoCompactWindow;
  const prevSealed = sealed();
  const sid = "i18n-brand-model-test-" + Date.now();
  const replies = [];
  const capture = (text, tag) => { replies.push({ text: String(text), tag }); return text; };
  try {
    // 1) 默认 Antigravity 厂商（无指定模型）调用 /model
    SETTINGS.model = null;
    SETTINGS.effort = null;
    await handleLocalCommand("model", "", capture, null);
    assert.equal(replies.length, 1);
    assert.equal(replies[0].tag, "model");
    assert.match(replies[0].text, /Antigravity/);
    assert.doesNotMatch(replies[0].text, /由 claude 决定|由 claude 自己决定/);

    // 2) 开发版未配置模型清单的厂商（空清单会话）调用 /model 与 /model <unknown>
    _setSealed(false);
    _reloadProvidersForTest();
    setSessModel(sid, { provider: "openai", model: "" });
    await handleLocalCommand("model", "", capture, sid);
    assert.match(replies[1].text, /该厂商由 Antigravity 自己决定模型/);
    assert.doesNotMatch(replies[1].text, /由 claude 决定|由 claude 自己决定/);

    await handleLocalCommand("model", "no-such-model", capture, sid);
    assert.match(replies[2].text, /原生厂商由 Antigravity 自己决定模型/);
    assert.doesNotMatch(replies[2].text, /由 claude 决定|由 claude 自己决定/);

    // 3) /autocompact off 恢复默认口径
    await handleLocalCommand("autocompact", "off", capture, null);
    assert.match(replies[3].text, /由 Antigravity 按模型窗口决定/);
    assert.doesNotMatch(replies[3].text, /由 claude 决定|交给 claude/);
  } finally {
    _setSealed(prevSealed);
    _reloadProvidersForTest();
    SETTINGS.model = prevModel;
    SETTINGS.effort = prevEffort;
    SETTINGS.autoCompactWindow = prevAuto;
    saveSettings();
    setSessModel(sid, { provider: "", model: "", effort: "" });
  }
});

test("reconcileNow 缺失 Antigravity CLI 报错文案写 Antigravity CLI，不写 Claude Code", async () => {
  const prevAgy = PATHS.agy;
  PATHS.agy = path.join(CFG.workspace, "i18n-missing-agy-probe");
  try {
    const r = await reconcileNow();
    const hit = r.findings.find((f) => f.key === "agy");
    assert.ok(hit, `应报缺失 agy: ${JSON.stringify(r.findings)}`);
    assert.match(hit.k, /Antigravity CLI/);
    assert.doesNotMatch(hit.k, /Claude Code/);
    assert.match(hit.fix, /Antigravity CLI/);
    assert.doesNotMatch(hit.fix, /Claude Code/);
  } finally {
    PATHS.agy = prevAgy;
  }
});
