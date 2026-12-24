// mig/residue：迁移收尾 R-01–R-13、C-01–C-06、HACHINEO-MIGRATION 端口笔误。
// 先写红、再修绿。口径：只算用户可见处与行为影响处；B-02 真实磁盘路径、
// B-07 格式名/标记名/协议名/二进制名、历史引用不在此列，有意未改的在下面如实断言现状。
// R-02（notices.json）因签名钥匙不在本机而有意未改：下面只断言签名仍有效，
// 任何无重签的改动都会让这条变红。
import "../gw/config.mjs"; // 放最前：没走 scripts/test.mjs（没有临时 home）就在这里拦下
import { test } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
const read = (p) => fs.readFileSync(path.join(ROOT, p), "utf8");
const exists = (p) => fs.existsSync(path.join(ROOT, p));

// ── R-01 应用内帮助全文 ──
test("R-01 help/zh.md 不再写 cccodroid / 官方原版 Claude Code / cccodroid.net，写 HachiNeo 与 Antigravity", () => {
  const s = read("gateway/web/help/zh.md");
  // 唯一允许的 cccodroid 是真实磁盘路径 .cccodroid/agents/（子代理交代/汇报存放处）
  assert.equal((s.match(/cccodroid/g) || []).length, 1, "cccodroid 只应剩 .cccodroid/agents/ 一处");
  assert.match(s, /\.cccodroid\/agents\//);
  assert.doesNotMatch(s, /官方原版 Claude Code/);
  assert.doesNotMatch(s, /cccodroid\.net/);
  assert.match(s, /# HachiNeo 使用帮助/);
  assert.match(s, /hachineo\.apk/);
  assert.match(s, /hachineo-36\.apk/);
  assert.match(s, /Antigravity/);
  assert.match(s, /GitHub/);
  assert.doesNotMatch(s, /账户登录由 Claude Code 自己完成/);
});

test("R-01 help/en.md 不再写 cccodroid / official, unmodified Claude Code / cccodroid.net", () => {
  const s = read("gateway/web/help/en.md");
  // 唯一允许的 cccodroid 是真实磁盘路径 .cccodroid/agents/
  assert.equal((s.match(/cccodroid/g) || []).length, 1, "cccodroid 只应剩 .cccodroid/agents/ 一处");
  assert.match(s, /\.cccodroid\/agents\//);
  assert.doesNotMatch(s, /official, unmodified Claude Code/);
  assert.doesNotMatch(s, /cccodroid\.net/);
  assert.match(s, /# HachiNeo help/);
  assert.match(s, /hachineo\.apk/);
  assert.match(s, /hachineo-36\.apk/);
  assert.match(s, /Antigravity/);
});

// ── R-02 活通知文件：钥匙不在本机，不改内容，只守签名 ──
test("R-02 notices.json 签名仍有效（无钥匙改了就失效，整个通知源都会被拒）", () => {
  const pubPem = /-----BEGIN PUBLIC KEY-----\\n([A-Za-z0-9+/=]+)\\n/.exec(read("gateway/gw/notices.mjs"))[1];
  const pub = crypto.createPublicKey(`-----BEGIN PUBLIC KEY-----\n${pubPem}\n-----END PUBLIC KEY-----\n`);
  const body = fs.readFileSync(path.join(ROOT, "notices/notices.json"));
  const sig = fs.readFileSync(path.join(ROOT, "notices/notices.json.sig"), "utf8").trim();
  assert.equal(crypto.verify(null, body, pub, Buffer.from(sig, "base64")), true);
});

test("R-02b claude-code/verified.json 签名有效（与 notices.mjs 正式公钥配套）", () => {
  const pubPem = /-----BEGIN PUBLIC KEY-----\\n([A-Za-z0-9+/=]+)\\n/.exec(read("gateway/gw/notices.mjs"))[1];
  const pub = crypto.createPublicKey(`-----BEGIN PUBLIC KEY-----\n${pubPem}\n-----END PUBLIC KEY-----\n`);
  const body = fs.readFileSync(path.join(ROOT, "claude-code/verified.json"));
  const sig = fs.readFileSync(path.join(ROOT, "claude-code/verified.json.sig"), "utf8").trim();
  assert.equal(crypto.verify(null, body, pub, Buffer.from(sig, "base64")), true);
});

// ── R-03 发布脚本 SITE ──
test("R-03 notice/claude-verified 的 SITE 与运行时取数地址一致（raw.githubusercontent.com/chenshi723/hachineo/main/…）", () => {
  assert.match(read("scripts/notice.mjs"), /const SITE = "https:\/\/raw\.githubusercontent\.com\/chenshi723\/hachineo\/main\/notices\/notices\.json"/);
  assert.match(read("scripts/claude-verified.mjs"), /const SITE = "https:\/\/raw\.githubusercontent\.com\/chenshi723\/hachineo\/main\/claude-code\/verified\.json"/);
  assert.doesNotMatch(read("scripts/notice.mjs"), /cccodroid\.net/);
  assert.doesNotMatch(read("scripts/claude-verified.mjs"), /cccodroid\.net/);
  const pub = read("scripts/signed-pub.mjs");
  assert.doesNotMatch(pub, /cccodroid\.net/);
  assert.doesNotMatch(pub, /cccodroid-site\.service/);
  assert.match(pub, /GitHub raw/);
});

// ── R-06 网关报错文案 + 新词典键 ──
test("R-06 会话包导入报错写 HachiNeo，格式标识 cccodroid-sessions 保持不变", () => {
  const s = read("gateway/gw/sessionops.mjs");
  assert.match(s, /tz\("不是 HachiNeo 会话包"\)/);
  assert.doesNotMatch(s, /不是 cccodroid 会话包/);
  assert.match(s, /format: "cccodroid-sessions"/);
  assert.match(s, /manifest\.format !== "cccodroid-sessions"/);
  assert.match(read("gateway/web/lang-en.js"), /不是 HachiNeo 会话包/);
});

// ── R-08 终端包装与 guard 前缀 ──
test("R-08 cc-seal.mjs 终端前缀写 HachiNeo，不写 cccodroid", () => {
  const s = read("gateway/guard/cc-seal.mjs");
  assert.doesNotMatch(s, /cccodroid: /);
  assert.match(s, /process\.stderr\.write\("HachiNeo: " \+ m/);
});

test("R-08 guard 协议前缀改成 hachineo-guard", () => {
  assert.match(read("gateway/guard/cc-guard.mjs"), /hachineo-guard\|\$\{r\.cat\}\|\$\{r\.what\}/);
  assert.doesNotMatch(read("gateway/guard/cc-guard.mjs"), /cccodroid-guard/);
  assert.doesNotMatch(read("gateway/guard/cc-guard.mjs"), /cccodroid refuses to write this/);
  assert.doesNotMatch(read("gateway/gw/run.mjs"), /cccodroid-guard/);
});

// ── R-09 模型侧系统提示 ──
test("R-09 模型侧提示写 HachiNeo，自检二进制名 cccodroid-selftest 不动", async () => {
  assert.match(read("android/assets/TOOLS.md"), /HachiNeo/);
  assert.match(read("android/assets/TOOLS.md"), /cccodroid-selftest/);
  const { integrityNote } = await import("../gw/integrity.mjs");
  const agyNote = integrityNote("edited", "agy");
  assert.match(agyNote, /changed outside HachiNeo since your last turn/);
  const codexNote = integrityNote("edited", "codex");
  assert.match(codexNote, /changed outside Codnexture since your last turn/);
});

// ── R-10 agyEnv PATH ──
test("R-10 agyEnv 的 PATH 含 ~/.cccodroid/bin（方案 a，最小改动）", async () => {
  const { agyEnv } = await import("../gw/claude.mjs");
  const { providerById } = await import("../gw/providers.mjs");
  const { CFG } = await import("../gw/config.mjs");
  const env = agyEnv({ provider: providerById("antigravity"), sync: false });
  const parts = String(env.PATH || "").split(":");
  assert.ok(parts.includes(path.join(CFG.home, ".cccodroid", "bin")), "agyEnv PATH 缺 ~/.cccodroid/bin：" + env.PATH);
  assert.ok(parts.includes(path.join(CFG.home, ".hachineo", "bin")), "agyEnv PATH 仍应含 ~/.hachineo/bin");
});

// ── R-12/R-13 ──
test("R-12 Issue 模板问 HachiNeo 版本", () => {
  assert.match(read(".github/ISSUE_TEMPLATE/device.yml"), /告诉我们 HachiNeo 在你的机型上用得怎么样/);
  assert.match(read(".github/ISSUE_TEMPLATE/device.yml"), /label: HachiNeo 版本 \/ Version/);
  assert.match(read(".github/ISSUE_TEMPLATE/bug.yml"), /label: HachiNeo 版本 \/ Version/);
});

test("R-13 ship.mjs 部署目标明确停用", () => {
  const ship = read("scripts/ship.mjs");
  assert.match(ship, /已停用/);
  const siteBody = ship.slice(ship.indexOf("async site()"), ship.indexOf("async site()") + 1000);
  assert.match(siteBody, /已停用/);
  assert.doesNotMatch(siteBody, /systemctl start/, "已停用的 site() 不应再留旧 VPS 部署代码");
});

// ── C-01 孤儿键 ──
test("C-01 i18n/scan.mjs --all：孤儿键 0，九语仍全译", () => {
  const r = spawnSync(process.execPath, ["i18n/scan.mjs", "--all"], { cwd: ROOT, encoding: "utf8", timeout: 120000 });
  assert.equal(r.status, 0, "scan --all 应 exit 0：\n" + r.stdout + r.stderr);
  assert.doesNotMatch(r.stdout, /孤儿键/);
  const translated = [...r.stdout.matchAll(/已译 (\d+)\/(\d+)/g)];
  assert.equal(translated.length, 9, "应有九语的已译行：\n" + r.stdout);
  for (const [, a, b] of translated) assert.equal(a, b, `有缺译：已译 ${a}/${b}`);
  const enSrc = read("gateway/web/lang-en.js");
  // 误删后恢复的键：无汉字静态键 2 个 + 动态查键 17 个 + 补的缺译键 1 个（"API Key" 已随 Wave 1 收敛至官方厂商卡移除）
  for (const k of ["{p}：{n}", "「{n}」{w}", "Google Antigravity / Gemini",
    "查看或切换模型", "上下文", "压缩对话历史，释放上下文空间",
    "遇到了什么", "做了什么、想要什么结果、实际怎样。截图可以直接拖进来。", "怎么复现",
    "运行状态没保存上（存储可能满了或没有权限）：App 被系统结束时，这一轮可能没法恢复或继续。",
    "上次的运行状态没恢复（记录读不了或格式不对），中断的轮次和排队的消息不会出现；原文件已留底。",
    "名字只能用字母、数字、- 和 _，不超过 40 个字符", "和自带的命令重名了，换个名字",
    "指令内容不能是空的", "指令内容太长了（上限 64 KB）", "已经有同名的指令了",
    "最多导入 10 个字体，先删掉一个再导入", "这是字体集合（.ttc），浏览器用不了；请换成单个的 ttf / otf",
    "不是能用的字体文件，只支持 ttf、otf、woff、woff2", "界面加载失败，点此重试"]) {
    assert.ok(enSrc.includes(JSON.stringify(k) + ":"), `lang-en.js 应有键 ${k}`);
  }
  assert.doesNotMatch(enSrc, /请在 cccodroid 应用里打开/);
  assert.doesNotMatch(enSrc, /系统或 cccodroid 自带同名命令，换个名字/);
  assert.doesNotMatch(enSrc, /不是 cccodroid 会话包/);
});

// ── C-03 死文件 / 死引用 ──
test("C-03 install-claude.sh 已删；测试临时目录名前缀改成 hachineo-test-", () => {
  assert.equal(exists("android/assets/scripts/install-claude.sh"), false);
  assert.doesNotMatch(read("scripts/test.mjs"), /cccodroid-test-/);
  assert.match(read("scripts/test.mjs"), /hachineo-test-/);
  assert.doesNotMatch(read(".github/workflows/apk.yml"), /cccodroid-test-/);
  // devkit.yml：旧 cccodroid-test / cc.codtest 概念已废弃（注释里写明即可），不再有活的 target
  assert.match(read(".github/workflows/devkit.yml"), /旧 cccodroid-test \/ cc\.codtest 概念已废弃/);
  assert.doesNotMatch(read(".github/workflows/devkit.yml"), /target=cc\.codtest/);
  assert.match(read("gateway/web/vendor/cc-pick.js"), /HachiNeo 预览里的「选取元素」/);
  assert.match(read("gateway/web/vendor/cc-pick.js"), /HachiNeo 界面/);
  assert.match(read("gateway/web/vendor/cc-pick.js"), /\{cc:"pick"\}/);
  // install-claude.sh 删掉后，它的报错键也随之改名（九语键数与 en 保持完全一致）
  const en = JSON.parse(read("android/assets/i18n/java-en.json"));
  assert.equal(en["install-agy.sh 返回 "], "install-agy.sh returned ");
  assert.equal(en["install-claude.sh 返回 "], undefined);
  for (const l of ["ar", "es", "fr", "id", "ja", "ko", "ru", "zh-Hant"]) {
    const d = JSON.parse(read(`android/assets/i18n/java-${l}.json`));
    assert.equal(Object.keys(d).length, Object.keys(en).length);
    assert.ok("install-agy.sh 返回 " in d);
    assert.equal("install-claude.sh 返回 " in d, false);
  }
});

// ── C-04/C-05/C-06 ──
test("C-04 download-sources 两份文档已标注归档（镜像体系是 cccodroid 时代的）", () => {
  for (const f of ["docs/download-sources.md", "docs/download-sources.zh-CN.md"]) {
    assert.match(read(f), /归档|Archived|已过期|不再适用/);
    assert.match(read(f), /HachiNeo has no mirror|HachiNeo 没有.*镜像/);
  }
});

test("C-05 构建期脚本注释走 hachineo-components", () => {
  assert.match(read("devkit/components-index.mjs"), /hachineo-components 仓库的 CI/);
  assert.match(read("devkit/devkit.mjs"), /hachineo-components 仓库的 recipes\//);
});

test("C-06 零星注释与临时目录名", () => {
  assert.match(read("scripts/build.sh"), /HachiNeo 终端/);
  assert.match(read("scripts/java-tests.sh"), /hachineo-java-tests/);
  assert.match(read("scripts/test.mjs"), /在 HachiNeo 里跑时环境里有二十几个 CCAPP_\*/);
});

// ── HACHIMIA-MIGRATION.md 端口笔误 ──
test("HACHIMIA-MIGRATION.md 历史归档网关默认端口记录是 9793，不是 8793", () => {
  const s = read("docs/archive/HACHIMIA-MIGRATION.md");
  assert.match(s, /网关默认端口：`8791` → \*\*`9793`\*\*/);
  assert.doesNotMatch(s, /8793/);
});
