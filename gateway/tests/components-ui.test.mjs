// Verify component lifecycle translations in every shipped lang-*.js dictionary.
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";

const WEB = new URL("../web/", import.meta.url);
const removingHint = "正在卸载，这一步不能取消，请等待完成";

test("component lifecycle strings have real translations in every shipped dictionary", () => {
  for (const code of ["en", "ar", "es", "fr", "ja", "ko", "ru", "zh-Hant", "id"]) {
    const box = { window: {} };
    vm.runInNewContext(fs.readFileSync(new URL(`lang-${code}.js`, WEB), "utf8"), box);
    for (const key of ["正在卸载…", removingHint]) {
      const translated = box.window.I18N_DICT[code][key];
      assert.equal(typeof translated, "string", `${code}: ${key}`);
      assert.notEqual(translated, key, `${code} does not fall back to Simplified Chinese`);
    }
  }
});
