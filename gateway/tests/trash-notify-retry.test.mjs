import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";

const MARK = "ccapp-run-mark.json";
const INTR = "ccapp-interrupted.json";

function fixture(t, { queueFirst = false } = {}) {
  const home = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "trash-retry-home-")));
  t.after(() => fs.rmSync(home, { recursive: true, force: true }));
  const gwUrl = new URL("../gw/", import.meta.url).href;
  const boot = (code) => {
    const runtimeEnv = Object.fromEntries(Object.entries(process.env).filter(([k]) => /^(?:LD_|ANDROID_|TERMUX_)/.test(k)));
    const env = {
      ...runtimeEnv, HOME: home, CCAPP_HOME: home, CCAPP_TEST: "1", CCAPP_TMP: home, TMPDIR: home, TZ: "UTC", PATH: home,
      XDG_CONFIG_HOME: home, XDG_CACHE_HOME: home, XDG_DATA_HOME: home,
      CCAPP_WORKSPACE: path.join(home, "workspace"), CCAPP_RUNTIME: path.join(home, "runtime"),
      CCAPP_PREFIX: path.join(home, "prefix"), CCAPP_CLAUDE: path.join(home, "does-not-exist"),
    };
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", `
      import assert from 'node:assert/strict';
      import fs from 'node:fs';
      import net from 'node:net';
      import path from 'node:path';
      globalThis.fetch = net.Socket.prototype.connect = () => { throw new Error('unexpected connection from fixture'); };
      const gw = ${JSON.stringify(gwUrl)};
      let Q;
      if (${queueFirst}) {
        Q = await import(new URL('queue.mjs', gw));
        await import(new URL('providers.mjs', gw));
      } else {
        await import(new URL('providers.mjs', gw));
        Q = await import(new URL('queue.mjs', gw));
      }
      const { bindAgyEnginePorts } = await import(new URL('engine-agy-adapter.mjs', gw));
      bindAgyEnginePorts();
      const MARK = ${JSON.stringify(MARK)}, INTR = ${JSON.stringify(INTR)};
      const get = (file) => JSON.parse(fs.readFileSync(file, 'utf8'));
      const openSession = (sid) => {
        fs.mkdirSync('.claude/projects/fixture', { recursive: true });
        fs.writeFileSync(path.join('.claude/projects/fixture', sid + '.jsonl'), '{}\\n');
      };
      const failingRename = (pred) => {
        const previous = fs.renameSync;
        fs.renameSync = (a, b) => {
          const rel = path.relative(process.cwd(), b);
          if (pred(rel, path.basename(b), a)) throw Object.assign(new Error('synthetic I/O failure'), { code: 'EIO' });
          return previous(a, b);
        };
        return () => { fs.renameSync = previous; };
      };
      ${code}
      process.exit(0);
    `], { cwd: home, env, encoding: "utf8", timeout: 15_000 });
    assert.ifError(r.error);
    assert.equal(r.status, 0, r.stderr || r.stdout || String(r.signal));
  };
  return { boot };
}

const SID = "trash-retry-session";
const INCOMPLETE = "ccapp-incomplete.json";
const setup = `
  const sid = ${JSON.stringify(SID)}, incomplete = ${JSON.stringify(INCOMPLETE)};
  const meta = path.join('.ccapp-trash', sid, 'meta.json');
  const ops = await import(new URL('sessionops.mjs', gw));
  const { incompleteOf, markIncomplete } = await import(new URL('incomplete.mjs', gw));
`;

test("回收通知的写盘失败可以重试，不把仅在内存里的移除当作完成", (t) => {
  for (const file of [MARK, INTR, INCOMPLETE]) {
    const f = fixture(t);
    f.boot(setup + `
      openSession(sid);
      const keep = { id: 'keep', message: 'another session', held: true };
      const receipt = { id: 'keep-receipt' };
      Q.QUEUE.push(keep, { id: 'remove', sessionId: sid, message: 'fixture', held: true });
      assert(Q.setInterrupted([receipt, { id: 'old', sessionId: sid }]));
      assert(markIncomplete(sid, 'old'));
      assert(Q.publishState());
      const file = ${JSON.stringify(file)}, before = fs.readFileSync(file, 'utf8');
      const undo = failingRename((dest) => dest === file);
      assert.throws(() => ops.trashSession(sid), undefined, file);
      assert.equal(get(meta).tx.phase, 'notify', file);
      assert.equal(fs.readFileSync(file, 'utf8'), before, file);
      assert.deepEqual(Q.QUEUE, [keep]);
      assert.deepEqual(Q.INTERRUPTED, [receipt]);
      assert.equal(incompleteOf(sid), null);
      assert.throws(() => ops.restoreSession(sid), undefined, file);
      assert.equal(get(meta).tx.phase, 'notify', file);
      undo();
      ops.recoverTrash();
      assert.equal(get(meta).tx.phase, 'ready', file);
      assert.deepEqual(get(MARK).queue, [keep]);
      assert.deepEqual(get(INTR), [receipt]);
      assert.equal(get(incomplete)[sid], undefined);
      assert(ops.restoreSession(sid).ok);
    `);
  }
});

test("重启会落盘清除回收会话的旧中断记录，恢复后不会回来", (t) => {
  for (const queueFirst of [false, true]) {
    const f = fixture(t, { queueFirst });
    f.boot(setup + `
      openSession(sid);
      assert(Q.setInterrupted([{ id: 'old', sessionId: sid }]));
      const rename = fs.renameSync;
      fs.renameSync = (a, b) => {
        rename(a, b);
        if (path.relative(process.cwd(), b) === meta && get(meta).tx.phase === 'notify') process.exit(0);
      };
      ops.trashSession(sid);
      assert.fail('没在通知落盘后停止');
    `);
    f.boot(setup + `
      assert.equal(get(meta).tx.phase, 'notify');
      assert.equal(get(INTR)[0].sessionId, sid);
      // HachiNeo：login.mjs 为发订阅档位事件 import 了 bus.mjs（ACP 适配 c1bea1e），
      // providers 先加载时 queue 也经 login→bus 提前进入，sessions/sessionops 已求值完毕，
      // 加载时 sessionGone 过滤就能跑，旧卡两种顺序都不会进内存；上游无此边，先加载
      // providers 时 queue 在 sessionops 求值中途跑，SID_RE/TRASH_DIR 尚在 TDZ，过滤抛错才留卡。
      assert.deepEqual(Q.INTERRUPTED.map((e) => e.id), []);
      ops.recoverTrash({ hooks: false });
      Q.recoverRunMark();
      // 内存里没留卡时通知清理无物可清：重注一张旧卡，仍由这次通知清理覆盖到。
      assert(Q.setInterrupted([{ id: 'old', sessionId: sid }]));
      ops.recoverTrash();
      assert.equal(get(meta).tx.phase, 'ready');
      assert.deepEqual(Q.INTERRUPTED, []);
      assert.equal(fs.existsSync(INTR), false);
      assert(ops.restoreSession(sid).ok);
    `);
    f.boot(`assert.deepEqual(Q.INTERRUPTED, []);`);
  }
});
