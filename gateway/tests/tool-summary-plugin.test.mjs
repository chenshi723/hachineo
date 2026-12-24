import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { syncAgyToolSummary } from "../gw/claude.mjs";
import { poolKey } from "../gw/acp.mjs";

function mkHome() {
  return fs.mkdtempSync(path.join(os.tmpdir(), "hm-tsum-"));
}

test("syncAgyToolSummary: 默认中文写入自管插件，幂等不重复写，切多语言更新，切英文自动清理", () => {
  const home = mkHome();
  try {
    const pDir = path.join(home, ".gemini", "config", "plugins", "hachineo-tool-summary");
    const pj = path.join(pDir, "plugin.json");
    const md = path.join(pDir, "rules", "AGENTS.md");

    const r1 = syncAgyToolSummary("zh", home);
    assert.equal(r1.changed, true);
    assert.equal(r1.lang, "zh");
    assert.equal(JSON.parse(fs.readFileSync(pj, "utf8")).managedBy, "HachiNeo");
    assert.match(fs.readFileSync(md, "utf8"), /工具说明（toolSummary 等）的写法/);

    const r2 = syncAgyToolSummary("zh", home);
    assert.equal(r2.changed, false);

    const r3 = syncAgyToolSummary("zh-Hant", home);
    assert.equal(r3.changed, true);
    assert.equal(r3.lang, "zh-Hant");
    assert.match(fs.readFileSync(md, "utf8"), /繁體中文/);

    const r4 = syncAgyToolSummary("ja", home);
    assert.equal(r4.changed, true);
    assert.equal(r4.lang, "ja");
    assert.match(fs.readFileSync(md, "utf8"), /日本語/);

    const r5 = syncAgyToolSummary("en", home);
    assert.equal(r5.removed, true);
    assert.equal(fs.existsSync(pDir), false);

    const r6 = syncAgyToolSummary("en", home);
    assert.equal(r6.changed, false);
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
});

test("syncAgyToolSummary: 用户已有手动 zh-tool-summary 时简体中文不重复生成，且不覆盖非自管目录或软链", () => {
  const home = mkHome();
  try {
    const plugins = path.join(home, ".gemini", "config", "plugins");
    const userZhRules = path.join(plugins, "zh-tool-summary", "rules");
    fs.mkdirSync(userZhRules, { recursive: true });
    fs.writeFileSync(path.join(userZhRules, "AGENTS.md"), "# custom zh\n");

    const r1 = syncAgyToolSummary("zh", home);
    assert.equal(r1.skipped, "user-zh-plugin");
    assert.equal(fs.existsSync(path.join(plugins, "hachineo-tool-summary")), false);

    // 切到日语仍正常创建自管插件，再切回简体中文则清理自管插件避免双份
    const r2 = syncAgyToolSummary("ja", home);
    assert.equal(r2.changed, true);
    assert.equal(fs.existsSync(path.join(plugins, "hachineo-tool-summary")), true);
    const r3 = syncAgyToolSummary("zh", home);
    assert.equal(r3.removed, true);
    assert.equal(r3.skipped, "user-zh-plugin");
    assert.equal(fs.existsSync(path.join(plugins, "hachineo-tool-summary")), false);

    // 非自管同名目录不得覆写或删除
    const customDir = path.join(plugins, "hachineo-tool-summary");
    fs.mkdirSync(customDir, { recursive: true });
    fs.writeFileSync(path.join(customDir, "plugin.json"), JSON.stringify({ name: "hachineo-tool-summary" }));
    assert.equal(syncAgyToolSummary("ja", home).skipped, "unmanaged");
    assert.equal(syncAgyToolSummary("en", home).skipped, "unmanaged");
    assert.equal(fs.existsSync(customDir), true);

    // 软链路径拒绝写入
    const symHome = mkHome();
    try {
      const target = mkHome();
      fs.mkdirSync(path.join(symHome, ".gemini", "config"), { recursive: true });
      fs.symlinkSync(target, path.join(symHome, ".gemini", "config", "plugins"));
      assert.equal(syncAgyToolSummary("zh", symHome).skipped, "symlink");
      assert.equal(fs.existsSync(path.join(target, "hachineo-tool-summary")), false);
      fs.rmSync(target, { recursive: true, force: true });
    } finally {
      fs.rmSync(symHome, { recursive: true, force: true });
    }
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
});

test("poolKey: CCAPP_UI_LANG 变化时刷新 ACP 池键，确保语言切换后新会话加载对应工具说明规则", () => {
  const base = { bin: "/bin/agy", args: ["acp"], cwd: "/tmp", authType: "antigravity", apiKey: "" };
  const kZh = poolKey({ ...base, env: { CCAPP_UI_LANG: "zh" } });
  const kEn = poolKey({ ...base, env: { CCAPP_UI_LANG: "en" } });
  const kZh2 = poolKey({ ...base, env: { CCAPP_UI_LANG: "zh" } });
  assert.notEqual(kZh, kEn);
  assert.equal(kZh, kZh2);
});
