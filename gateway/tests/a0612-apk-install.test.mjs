// 11-09 群友提：查看器打开 .apk 只有「分享」，加一个「安装」。复用自更新的 PackageInstaller 通道（Apk.install）；
// 这条通道 Claude 和脚本也连得上，所以只在前台受理、先过应用自己的确认框（源码断言，壳侧要真机验）
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const ROOT = path.join(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
const rd = (p) => fs.readFileSync(path.join(ROOT, p), "utf8");
const PRIV_MAIN = rd("android/java/ha/chi/neo/Priv.java");
const PRIV_GATE = rd("android/java/ha/chi/neo/PrivAuthGate.java");
const PRIV = PRIV_MAIN + "\n" + PRIV_GATE;
const block = (() => {
  const i = PRIV_MAIN.indexOf("private static JSONObject handleApkInstall(");
  assert.ok(i > 0, "找不到 handleApkInstall");
  return PRIV_MAIN.slice(i, PRIV_MAIN.indexOf("private static JSONObject handleUpdate(", i));
})();

test("应用侧：前台才受理；过分享同一道 guard；验的和装的是暂存的同一份；先确认再装；自己的新版本不走这里；留痕", () => {
  const at = (s) => { const i = block.indexOf(s); assert.ok(i >= 0, s); return i; };
  assert.ok(at("if (!foreground())") < at("Apk.stage("), "后台直接拒，不拷不问");
  assert.ok(at("Share.guard(ctx, f)") < at("Apk.stage("));
  assert.ok(at("Apk.archiveInfo(ctx, staged)") < at("confirm(text, PrivIo.caller(peerPid)"));
  assert.ok(at("ctx.getPackageName().equals(pi.packageName)") < at("confirm(text"));
  assert.ok(at("confirm(text") < at('Apk.install(ctx, staged, "file")'), "确认在安装之前");
  assert.match(block, /endsWith\("\.apk"\)/);
  assert.match(block, /finally \{ if \(staged != null\) staged\.delete\(\); \}/);
  assert.match(PRIV_MAIN, /case "apk_install":\s*resp = handleApkInstall\(req, peerPid\);/);
  assert.match(PRIV_MAIN, /op\.equals\("noask"\) \|\| op\.equals\("apk_install"\)\) \{/, "进特权命令记录");
  // confirm 只给「允许这一次」，不会被「10 分钟内不再问」带过去
  assert.match(PRIV_MAIN, /static boolean confirm\(String text, String who, String key\) \{ return PrivAuthGate\.confirm\(ctx, text, who, key\); \}/);
  assert.match(PRIV_GATE, /static boolean confirm\(Context ctx, String text, String who, String key\) \{ return ask\(ctx, text, who, key, false\); \}/);
});

test("确认框按来路换成「安装应用」的标题和说明，不说成以 Shizuku 身份跑命令（11-09 真机看到的）", () => {
  assert.match(PRIV, /key\.startsWith\("apk:"\) \? "apk"/);
  const ma = rd("android/java/ha/chi/neo/MainActivity.java") + "\n" + rd("android/java/ha/chi/neo/MainActivityDialogHelper.java");
  assert.match(ma, /"apk"\.equals\(i\.getStringExtra\("kind"\)\)\);/);
  assert.match(ma, /apk \? Tr\.t\("安装这个应用？"\)/);
  assert.match(ma, /: apk \? cmd \+ "\\n\\n" \+ Tr\.t\("点「允许」后还会弹出系统的安装确认。/);
});

test("安装结果：查看器装的给一句提示，用户取消不提示；不走更新页的状态", () => {
  const ev = rd("android/java/ha/chi/neo/Events.java");
  const i = ev.indexOf('if ("file".equals(what)) {');
  assert.ok(i > 0 && i < ev.indexOf("Updater.get(c).onInstallResult"));
  assert.match(ev.slice(i, i + 500), /STATUS_FAILURE_ABORTED[\s\S]*?Toast[\s\S]*?return;/);
});

test("网关只转 path 一个字符串字段；等确认的时间放长", () => {
  const d = rd("gateway/gw/devside.mjs");
  assert.match(d, /apk_install: \{ path: "string" \},/);
  assert.match(d, /"share_file", "apk_install",/);
  assert.match(d, /op === "apk_install" \? 120000/);
});

test("新文案都有 9 种译文", () => {
  for (const l of ["ar", "en", "es", "fr", "id", "ja", "ko", "ru", "zh-Hant"]) {
    const o = JSON.parse(rd(`android/assets/i18n/java-${l}.json`));
    for (const k of ["建不了暂存目录", "不是 .apk 文件", "不是有效的安装包", "HachiNeo 自己的新版本请到「设置 → 更新」里装",
      "安装应用「{0}」\n包名 {1}\n版本 {2}\n\n文件：{3}", "没有允许，没有安装", "安装应用", "已安装", "安装失败：", "请先把 HachiNeo 切到前台", "安装这个应用？",
      "点「允许」后还会弹出系统的安装确认。不是你自己点的「安装」、或者不认识这个安装包，就拒绝。"]) assert.ok(o[k], `${l} 缺 ${k}`);
  }
});
