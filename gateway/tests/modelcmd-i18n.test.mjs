// 网关本地斜杠命令（/model、/effort、/autocompact）跟随界面语言；型号、档位、命令与 Markdown 结构保持原样。
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG, reqLang } from "../gw/config.mjs";
import { handleLocalCommand } from "../gw/modelcmd.mjs";
import { termEnv } from "../gw/terminal.mjs";
import { agyEnv } from "../gw/claude.mjs";
import { applyProvider, upsertProvider } from "../gw/providers.mjs";
import { dropModelCache } from "../gw/models.mjs";
import { setSessModel } from "../gw/sessmodel.mjs";
import { SETTINGS, saveSettings } from "../gw/settings-store.mjs";

const providerFile = path.join(CFG.home, "ccapp-providers.json");
const provBefore = fs.existsSync(providerFile) ? fs.readFileSync(providerFile, "utf8") : null;
const savedSettings = {
  model: SETTINGS.model,
  effort: SETTINGS.effort,
  autoCompactWindow: SETTINGS.autoCompactWindow,
};

const levels = { supported_levels: ["low", "high"], default_level: "low" };
const inline = {
  data: [
    { id: "model-a", name: "Model A", context_window: 131072, input_modalities: ["text"], effort: levels },
    { id: "model-b", name: "Model B", context_window: 65536, input_modalities: ["text", "image"], effort: levels },
  ],
};
const created = upsertProvider("gemini-custom", {
  label: "Fixture",
  labelEn: "Fixture",
  baseUrl: "https://fixture.example.invalid",
  modelsUrl: "data:application/json," + encodeURIComponent(JSON.stringify(inline)),
  defaultModel: "model-a",
  fastModel: "model-a",
  apiKey: "fixture-only",
});
assert.equal(created.ok, true, JSON.stringify(created));

after(() => {
  reqLang({ headers: { "x-cc-lang": "zh" } });
  try {
    if (provBefore === null) fs.rmSync(providerFile, { force: true });
    else fs.writeFileSync(providerFile, provBefore);
    applyProvider();
    dropModelCache();
  } catch { /* 清理测试状态失败可忽略 */ }
  SETTINGS.model = savedSettings.model;
  SETTINGS.effort = savedSettings.effort;
  SETTINGS.autoCompactWindow = savedSettings.autoCompactWindow;
  saveSettings();
});

async function run(name, arg = "", sid = null) {
  const replies = [];
  await handleLocalCommand(name, arg, (text, tag) => { replies.push({ text, tag }); return { text, tag }; }, sid);
  assert.equal(replies.length, 1);
  return replies[0].text;
}

test("英文与阿拉伯语界面下 /model、/effort、/autocompact 均本地化且不混入中文", async () => {
  const sidCustom = crypto.randomUUID();
  setSessModel(sidCustom, { provider: created.id, model: "model-a", effort: "low" });
  const sidBuiltin = crypto.randomUUID();

  for (const lang of ["en", "ar"]) {
    reqLang({ headers: { "x-cc-lang": lang } });
    const unknown = await run("model", "opusplan", sidCustom);
    assert.match(unknown, /`opusplan`/);
    assert.match(unknown, /`model-a`/);
    assert.doesNotMatch(unknown, /\p{Script=Han}/u, `${lang}: ${unknown}`);
    if (lang === "en") assert.match(unknown, /No model `opusplan`/);

    // 内置 Google Antigravity 厂商在非中文下也不应混入「订阅登录」中文标签
    const builtinUnknown = await run("model", "opusplan", sidBuiltin);
    assert.doesNotMatch(builtinUnknown, /\p{Script=Han}/u, `${lang} builtin: ${builtinUnknown}`);

    for (const [name, arg] of [["model", ""], ["effort", ""], ["effort", "highest"], ["autocompact", ""], ["autocompact", "nonsense"],
      ["model", "model-b"], ["effort", "high"], ["autocompact", "400k"], ["autocompact", "50k"], ["autocompact", "off"]]) {
      const out = await run(name, arg, sidCustom);
      assert.doesNotMatch(out, /\p{Script=Han}/u, `${lang} ${name} ${arg}\n${out}`);
    }
  }
});

test("中文原行为保留，模型 ID 与命令格式不被翻译", async () => {
  const sid = crypto.randomUUID();
  setSessModel(sid, { provider: created.id, model: "model-a", effort: "low" });
  reqLang({ headers: { "x-cc-lang": "zh" } });
  const out = await run("model", "opusplan", sid);
  assert.match(out, /没有模型 `opusplan`/);
  assert.match(out, /`model-a`、`model-b`/);
});

test("新终端和 agy 运行环境都透传 CCAPP_LANG，且保留 UTF-8 locale", () => {
  reqLang({ headers: { "x-cc-lang": "en" } });
  const env = termEnv();
  assert.equal(env.CCAPP_LANG, "en");
  assert.equal(agyEnv().CCAPP_LANG, "en");
  assert.match(env.LC_ALL || env.LANG || "", /utf-?8/i);

  reqLang({ headers: { "x-cc-lang": "ar" } });
  assert.equal(termEnv().CCAPP_LANG, "ar");
  assert.equal(agyEnv().CCAPP_LANG, "ar");
});

test("对抗回归：未指定模型时 /effort 别名不漏空洞，阿拉伯语列表分隔带空格，且 tr() 不命中原型链", async () => {
  const { tr } = await import("../gw/config.mjs");
  assert.equal(tr("en", "toString"), "toString");
  assert.equal(tr("en", "constructor"), "constructor");

  const sidEmpty = crypto.randomUUID();
  setSessModel(sidEmpty, { provider: created.id, model: "", effort: "" });
  reqLang({ headers: { "x-cc-lang": "en" } });
  const out = await run("effort", "highest", sidEmpty);
  assert.doesNotMatch(out, /for\s*[;,.]|for\s+null/, out);

  reqLang({ headers: { "x-cc-lang": "ar" } });
  const arUnknown = await run("model", "opusplan", sidEmpty);
  assert.match(arUnknown, /`model-a`، `model-b`/, arUnknown);
});
