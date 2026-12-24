// 私有数据加密整体备份的网关边界、进程隔离、启动恢复顺序与九语词典守卫
import { test } from "node:test";
import assert from "node:assert/strict";
import http from "node:http";
import net from "node:net";
import path from "node:path";
import fs from "node:fs";
import { routeDevside } from "../gw/devside.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const read = (p) => fs.readFileSync(new URL(p, import.meta.url), "utf8");

test("private_backup 只转 export/import 模式，密码、密钥与路径不经过原生 socket", async (t) => {
  const calls = [];
  const original = process.env.CCAPP_PRIV_SOCK;
  const sock = path.join(process.env.CCAPP_TMP, "private-backup.sock");
  process.env.CCAPP_PRIV_SOCK = sock;
  t.after(() => { if (original === undefined) delete process.env.CCAPP_PRIV_SOCK; else process.env.CCAPP_PRIV_SOCK = original; });
  const app = net.createServer((client) => {
    client.setEncoding("utf8");
    let input = "";
    client.on("data", (chunk) => {
      input += chunk;
      if (!input.includes("\n")) return;
      calls.push(JSON.parse(input));
      client.end(JSON.stringify({ ok: true, asked: true }) + "\n");
    });
  });
  await new Promise((ok) => app.listen(sock, ok));
  t.after(() => app.close());

  const server = http.createServer(async (req, res) => {
    const u = new URL(req.url, "http://localhost");
    await routeDevside(req, res, u, u.pathname);
  });
  await new Promise((ok) => server.listen(0, "127.0.0.1", ok));
  t.after(() => server.close());

  const url = `http://127.0.0.1:${server.address().port}/api/app/private_backup`;
  const post = (body) => fetch(url, { method: "POST", body: JSON.stringify(body) });

  for (const body of [{}, { mode: "delete" }, { mode: 1 }]) {
    assert.equal((await post(body)).status, 400, JSON.stringify(body));
  }
  assert.deepEqual(calls, []);

  for (const mode of ["export", "import"]) {
    const r = await post({ mode, password: mode === "export" ? 42 : "must-not-cross-gateway", apiKey: "fake", path: "/data/private" });
    assert.equal(r.status, 200);
    assert.deepEqual(await r.json(), { ok: true, asked: true });
  }
  assert.deepEqual(calls, [{ op: "private_backup", mode: "export" }, { op: "private_backup", mode: "import" }]);
});

test("最终恢复切换只在独立进程，启动恢复先于首选项读取，回调码不冲突", () => {
  const main = read("../../android/java/ha/chi/neo/PrivateBackup.java");
  const service = read("../../android/java/ha/chi/neo/PrivateBackupService.java");
  const activity = read("../../android/java/ha/chi/neo/MainActivity.java");
  const gateway = read("../../android/java/ha/chi/neo/GatewayService.java");
  const manifest = read("../../android/AndroidManifest.xml");
  const bridge = read("../../android/java/ha/chi/neo/NativeHostBridge.java");
  const card = read("../../android/java/ha/chi/neo/ui/settings/TroubleBackupCard.java");

  assert.ok(!main.includes("PrivateBackupStore.commit("), "主进程不得直接提交恢复");
  assert.ok(main.includes("startForegroundService(service)") && main.includes("putBinder"));
  assert.ok(main.includes("p.exportName + \".part\"") && main.includes("DocumentsContract.renameDocument"));
  assert.ok(service.includes("death.linkToDeath") && service.includes("PrivateBackupStore.commitLocked(work, null)"));
  assert.ok(service.includes("PrivateBackupStore.withLock(root") && service.includes("killProcess"));
  assert.ok(service.includes("START_NOT_STICKY") && service.includes("relaunch.send()"));
  assert.match(manifest, /android:name="\.PrivateBackupService"[\s\S]*?android:process=":privatebackup"[\s\S]*?android:exported="false"/);

  for (const src of [activity, gateway]) {
    const recover = src.indexOf("PrivateBackup.recoverAtStartup");
    const tr = src.indexOf("Tr.init(");
    assert.ok(recover >= 0 && tr > recover, "Tr.init 不得先于事务恢复");
  }
  assert.ok(activity.indexOf("PrivateBackup.recoverAtStartup") < activity.indexOf("setTheme(uiDark() ?"));
  assert.ok(gateway.includes("pending && !PrivateBackup.committedOnly(this)"), "活动事务仍须阻断网关");
  assert.ok(gateway.includes("boolean retained = pending;") && gateway.includes("if (!pending)"),
    "仅留底待迁移时不得再次等恢复锁");
  assert.equal(activity.split("bootGate.setInitialPending(getIntent())").length - 1, 1, "恢复完成不得覆盖等待期间的新 Intent");
  assert.ok(activity.includes("if (backupRecoveryInFlight) { bootGate.setInitialPending(i); return; }"));
  assert.ok(activity.includes("if (backupRecoveryInFlight) { backupRecoveryResumed = true; return; }"));
  assert.ok(activity.includes("if (backupRecoveryResumed) { backupRecoveryResumed = false; resumeAfterBackupRecovery(); }"));
  assert.equal(activity.split("if (backupRecoveryInFlight) { backupRecoveryResumed = false; super.on").length - 1, 2,
    "等待页 onPause/onStop 均不得提前构造数据组件");

  // 纯原生排障页直接通过 NativeHostBridge 发起并订阅，不依赖 WebView
  assert.ok(bridge.includes("requestPrivateBackup") && bridge.includes("setPrivateBackupListener"));
  assert.ok(card.includes("NativeHostBridge.requestPrivateBackup") && card.includes("NativeHostBridge.setPrivateBackupListener"));
  assert.ok(!card.includes("WebView"), "排障备份卡片必须为纯原生实现");

  // 对抗回归：广播入口防提前加载 SharedPreferences、GatewayService 异常早退先 startForeground、自身 SAF 拒绝、API 34+ BAL 选项
  const sysEvents = read("../../android/java/ha/chi/neo/SysEvents.java");
  const schedAlarm = read("../../android/java/ha/chi/neo/SchedAlarm.java");
  assert.ok(sysEvents.indexOf("PrivateBackup.hasPending(c)") >= 0 && sysEvents.indexOf("PrivateBackup.hasPending(c)") < sysEvents.indexOf("Tr.init(c)"));
  assert.ok(schedAlarm.includes("PrivateBackup.hasPending(c) && !PrivateBackup.committedOnly(c)"));
  assert.ok(gateway.includes("startBackupMinimalFg()"));
  assert.ok(main.includes("MainActivity.isOwnAuthority(") && main.includes("MODE_BACKGROUND_ACTIVITY_START_ALLOWED"));
  assert.ok(service.includes("MODE_BACKGROUND_ACTIVITY_START_ALLOWED") && service.includes("postTapToOpen(relaunch)"));
});

test("原生备份文案在九组 Android 词典中齐备、占位符一致且无旧品牌词", () => {
  const sources = [
    "../../android/java/ha/chi/neo/PrivateBackup.java",
    "../../android/java/ha/chi/neo/PrivateBackupService.java",
    "../../android/java/ha/chi/neo/ui/settings/TroubleBackupCard.java",
  ].map(read).join("\n");
  const required = new Set();
  for (const m of sources.matchAll(/(?:Tr|NativeTheme)\.[tf]\(([\s\S]*?)\)/g)) {
    for (const s of m[1].matchAll(/"((?:[^"\\]|\\.)*)"/g)) {
      const value = JSON.parse(`"${s[1]}"`);
      if (/\p{Script=Han}/u.test(value)) required.add(value);
    }
  }
  required.add("上次私有备份恢复没有完成，自动回滚也失败了。为避免带着半新半旧的数据运行，应用已停止启动。请保留数据并导出诊断信息，不要反复尝试导入。");
  assert.ok(required.size >= 40, `实际抽到 ${required.size} 个原生键`);
  for (const lang of ["en", "zh-Hant", "fr", "es", "ru", "ar", "ja", "ko", "id"]) {
    const dict = JSON.parse(read(`../../android/assets/i18n/java-${lang}.json`));
    for (const key of required) {
      assert.equal(typeof dict[key], "string", `${lang} 缺 ${key}`);
      assert.ok(dict[key].length > 0, `${lang} 空译 ${key}`);
      assert.doesNotMatch(dict[key], /cccodroid|Claude Code/i, `${lang} 残留旧品牌词: ${key}`);
      const want = [...key.matchAll(/\{\d+\}/g)].map((x) => x[0]).sort();
      const got = [...dict[key].matchAll(/\{\d+\}/g)].map((x) => x[0]).sort();
      assert.deepEqual(got, want, `${lang} 占位符不符 ${key}`);
    }
  }
});
