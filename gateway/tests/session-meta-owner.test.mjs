// R-59 回归：session-meta.mjs 独占会话元数据、定位与缓存（sessions → sessionops → session-meta 单向），
// 验证静态 2 环清零、单表共享、写盘失败精确回滚、同 ID 重建隔离与重启补偿
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { CFG, PATHS } from "../gw/config.mjs";
import * as meta from "../gw/session-meta.mjs";
import * as sessions from "../gw/sessions.mjs";
import * as ops from "../gw/sessionops.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();
import { scanJsModule } from "../../scripts/gw-lint.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "..", "gw");
const GW_URL = new URL("../gw/", import.meta.url).href;
const TEST_PROJ = path.join(PATHS.projects, "-session-meta-owner");
const PINS_FILE = path.join(CFG.home, "ccapp-session-pins.json");
const MISC_FILE = path.join(CFG.home, "ccapp-session-misc.json");

after(() => {
  fs.rmSync(TEST_PROJ, { recursive: true, force: true });
});

function makeSession(q = "元数据测试问") {
  const sid = crypto.randomUUID();
  fs.mkdirSync(TEST_PROJ, { recursive: true });
  const uUuid = crypto.randomUUID();
  const aUuid = crypto.randomUUID();
  const lines = [
    { type: "user", sessionId: sid, uuid: uUuid, parentUuid: null, cwd: CFG.workspace, timestamp: new Date().toISOString(), message: { role: "user", content: q } },
    { type: "assistant", sessionId: sid, uuid: aUuid, parentUuid: uUuid, cwd: CFG.workspace, timestamp: new Date().toISOString(), message: { role: "assistant", content: [{ type: "text", text: "回答" }] } },
  ];
  const file = path.join(TEST_PROJ, sid + ".jsonl");
  fs.writeFileSync(file, lines.map((x) => JSON.stringify(x)).join("\n") + "\n");
  return { sid, file };
}

function runIsolated(home, script) {
  const runtimeEnv = Object.fromEntries(Object.entries(process.env).filter(([k]) => /^(?:LD_|ANDROID_|TERMUX_)/.test(k)));
  const env = {
    ...runtimeEnv,
    HOME: home,
    CCAPP_HOME: home,
    CCAPP_TEST: "1",
    CCAPP_TMP: home,
    TMPDIR: home,
    TZ: "UTC",
    CCAPP_WORKSPACE: path.join(home, "workspace"),
    CCAPP_RUNTIME: path.join(home, "runtime"),
    CCAPP_PREFIX: path.join(home, "prefix"),
  };
  fs.mkdirSync(env.CCAPP_WORKSPACE, { recursive: true });
  const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
    cwd: home,
    env,
    encoding: "utf8",
    timeout: 15_000,
  });
  assert.ifError(r.error);
  return r;
}

test("1. 依赖方向：sessions → sessionops → session-meta 严格单向，sessionops 不再反引 sessions", () => {
  const opsLex = scanJsModule(fs.readFileSync(path.join(GW_DIR, "sessionops.mjs"), "utf8"));
  const opsStatic = [...opsLex.staticImportLines.keys()];
  const opsDyn = opsLex.dynamicImports.map((d) => d.specifier || d.expr);
  assert.equal(opsStatic.some((s) => /(?:^|\/)sessions\.mjs$/.test(String(s))), false, "sessionops 不得静态导入 sessions.mjs");
  assert.equal(opsDyn.some((s) => /(?:^|\/)sessions\.mjs$/.test(String(s))), false, "sessionops 不得动态导入 sessions.mjs");
  assert.equal(opsStatic.some((s) => String(s).includes("session-meta.mjs")), true, "sessionops 必须依赖 session-meta.mjs");

  const metaLex = scanJsModule(fs.readFileSync(path.join(GW_DIR, "session-meta.mjs"), "utf8"));
  const metaAll = [...metaLex.staticImportLines.keys(), ...metaLex.dynamicImports.map((d) => d.specifier || d.expr)];
  assert.equal(metaAll.some((s) => /(?:^|\/)sessions\.mjs$/.test(String(s)) || String(s).includes("sessionops.mjs")), false, "session-meta 不得反向依赖 sessions 或 sessionops");

  const sessLex = scanJsModule(fs.readFileSync(path.join(GW_DIR, "sessions.mjs"), "utf8"));
  const sessStatic = [...sessLex.staticImportLines.keys()];
  assert.equal(sessStatic.some((s) => String(s).includes("session-meta.mjs")), true);
  assert.equal(sessStatic.some((s) => String(s).includes("sessionops.mjs")), true);
});

test("2. 单一所有者：sessions 兼容再导出与 session-meta 指向完全同一份状态表和缓存实例", () => {
  assert.strictEqual(sessions.NAMES, meta.NAMES);
  assert.strictEqual(sessions.PINS, meta.PINS);
  assert.strictEqual(sessions.MISC, meta.MISC);
  assert.strictEqual(sessions.PEEK_CACHE, meta.PEEK_CACHE);
  assert.strictEqual(sessions.findSessionFile, meta.findSessionFile);
  assert.strictEqual(sessions.peekSession, meta.peekSession);
  assert.strictEqual(sessions.listSessions, meta.listSessions);
  assert.strictEqual(ops.realWorkspace, meta.realWorkspace);
});

test("3. 元数据写盘失败精确回滚，且同尺寸换 inode 重写立即失效 PEEK_CACHE", (t) => {
  const s = makeSession("原问-AAAAA");
  assert.equal(meta.setSessionName(s.sid, "初始标题"), true);
  assert.equal(meta.setSessionPin(s.sid, 42), true);
  assert.equal(meta.setSessionMisc(s.sid, true), true);

  const origRename = fs.renameSync;
  const mock = t.mock.method(fs, "renameSync", (a, b) => {
    if (b === PATHS.names || b === PINS_FILE || b === MISC_FILE) {
      throw Object.assign(new Error("synthetic EIO"), { code: "EIO" });
    }
    return origRename(a, b);
  });
  try {
    assert.equal(meta.setSessionName(s.sid, "覆盖失败标题"), false);
    assert.equal(meta.NAMES[s.sid], "初始标题", "改名写盘失败必须回滚内存原值");

    assert.equal(meta.clearSessionPin(s.sid), false);
    assert.equal(meta.PINS[s.sid], 42, "清置顶写盘失败必须回滚内存原值");

    assert.equal(meta.forgetMisc(s.sid), false);
    assert.equal(meta.MISC[s.sid], true, "清杂项写盘失败必须回滚内存原值");

    assert.equal(meta.clearSessionMeta(s.sid), false);
    assert.equal(meta.NAMES[s.sid], "初始标题");
    assert.equal(meta.PINS[s.sid], 42);
  } finally {
    mock.mock.restore();
  }

  // 同尺寸、同 mtime、换 inode 重写：peekSession 必须感知新内容
  const p1 = meta.peekSession(s.file);
  assert.equal(p1.title, "原问-AAAAA");
  const st1 = fs.statSync(s.file);
  const rewritten = fs.readFileSync(s.file, "utf8").replace("原问-AAAAA", "新问-BBBBB");
  const tmp = s.file + ".swap";
  fs.writeFileSync(tmp, rewritten);
  fs.utimesSync(tmp, st1.atime, st1.mtime);
  fs.renameSync(tmp, s.file);
  assert.equal(meta.peekSession(s.file).title, "新问-BBBBB");

  assert.equal(meta.clearSessionMeta(s.sid), true);
  assert.equal(meta.forgetMisc(s.sid), true);
});

test("4. 同 ID 重建与重启补偿：崩溃停在 notify 后，同 ID 重建不受旧删除波及，无活副本则跨重启补清并可恢复", () => {
  const home = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "r59-restart-")));
  try {
    const sidRebuild = crypto.randomUUID();
    const sidRecover = crypto.randomUUID();

    // 进程 1：创建两个带自定义标题与置顶的会话，都在进入 notify 阶段后立即中断退出
    for (const [sid, title, pin] of [[sidRebuild, "旧标题-重建", 111], [sidRecover, "旧标题-恢复", 222]]) {
      const r1 = runIsolated(home, `
        import fs from "node:fs";
        import path from "node:path";
        import crypto from "node:crypto";
        const { CFG, PATHS } = await import(${JSON.stringify(GW_URL + "config.mjs")});
        const meta = await import(${JSON.stringify(GW_URL + "session-meta.mjs")});
        const ops = await import(${JSON.stringify(GW_URL + "sessionops.mjs")});
    (await import(${JSON.stringify(GW_URL + "engine-agy-adapter.mjs")})).bindAgyEnginePorts();
        const sid = ${JSON.stringify(sid)};
        const dir = path.join(PATHS.projects, "-r59-proj");
        fs.mkdirSync(dir, { recursive: true });
        const f = path.join(dir, sid + ".jsonl");
        fs.writeFileSync(f, JSON.stringify({ type: "user", sessionId: sid, uuid: crypto.randomUUID(), parentUuid: null, cwd: CFG.workspace, message: { role: "user", content: "old" } }) + "\\n");
        meta.setSessionName(sid, ${JSON.stringify(title)});
        meta.setSessionPin(sid, ${pin});
        const metaPath = path.join(CFG.home, ".ccapp-trash", sid, "meta.json");
        const origRename = fs.renameSync;
        fs.renameSync = (a, b) => {
          origRename(a, b);
          if (b === metaPath && JSON.parse(fs.readFileSync(metaPath, "utf8")).tx?.phase === "notify") process.exit(97);
        };
        ops.trashSession(sid);
        process.exit(98);
      `);
      assert.equal(r1.status, 97, r1.stderr || r1.stdout);
    }

    // 进程 2（模拟重启）：
    // - sidRebuild：在补偿前用同 ID 重建新的活会话并写入新标题/新置顶 → recoverTrash 绝不能清掉新记录的 NAMES/PINS
    // - sidRecover：无活副本 → recoverTrash 补清旧 NAMES/PINS 并推进到 ready，随后 restoreSession 完整还原旧标题/旧置顶
    const r2 = runIsolated(home, `
      import assert from "node:assert/strict";
      import fs from "node:fs";
      import path from "node:path";
      import crypto from "node:crypto";
      const { CFG, PATHS } = await import(${JSON.stringify(GW_URL + "config.mjs")});
      const meta = await import(${JSON.stringify(GW_URL + "session-meta.mjs")});
      const ops = await import(${JSON.stringify(GW_URL + "sessionops.mjs")});
    (await import(${JSON.stringify(GW_URL + "engine-agy-adapter.mjs")})).bindAgyEnginePorts();

      const sidRebuild = ${JSON.stringify(sidRebuild)};
      const sidRecover = ${JSON.stringify(sidRecover)};

      // 同 ID 重建新会话及新元数据
      const dir = path.join(PATHS.projects, "-r59-proj");
      fs.writeFileSync(path.join(dir, sidRebuild + ".jsonl"), JSON.stringify({ type: "user", sessionId: sidRebuild, uuid: crypto.randomUUID(), parentUuid: null, cwd: CFG.workspace, message: { role: "user", content: "rebuilt" } }) + "\\n");
      assert.equal(meta.setSessionName(sidRebuild, "重建后的新标题"), true);
      assert.equal(meta.setSessionPin(sidRebuild, 999), true);

      // 重启两阶段补偿
      ops.recoverTrash({ hooks: false });
      ops.recoverTrash();

      // 同 ID 重建会话的新标题、新置顶必须完好保留
      assert.equal(meta.NAMES[sidRebuild], "重建后的新标题");
      assert.equal(meta.PINS[sidRebuild], 999);
      assert.equal(JSON.parse(fs.readFileSync(PATHS.names, "utf8"))[sidRebuild], "重建后的新标题");
      assert.equal(JSON.parse(fs.readFileSync(path.join(CFG.home, "ccapp-session-pins.json"), "utf8"))[sidRebuild], 999);

      // 无活副本的 sidRecover：补偿清掉旧表并收口到 ready，再恢复应还原旧标题与旧置顶
      assert.equal(meta.NAMES[sidRecover], undefined);
      assert.equal(meta.PINS[sidRecover], undefined);
      const mRec = JSON.parse(fs.readFileSync(path.join(CFG.home, ".ccapp-trash", sidRecover, "meta.json"), "utf8"));
      assert.equal(mRec.tx.phase, "ready");
      assert.equal(ops.restoreSession(sidRecover).ok, true);
      assert.equal(meta.NAMES[sidRecover], "旧标题-恢复");
      assert.equal(meta.PINS[sidRecover], 222);
      assert.equal(JSON.parse(fs.readFileSync(PATHS.names, "utf8"))[sidRecover], "旧标题-恢复");
      assert.equal(JSON.parse(fs.readFileSync(path.join(CFG.home, "ccapp-session-pins.json"), "utf8"))[sidRecover], 222);
      console.log("OK");
    `);
    assert.equal(r2.status, 0, r2.stderr || r2.stdout);
    assert.equal(r2.stdout.trim().split("\n").pop(), "OK");
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
});
