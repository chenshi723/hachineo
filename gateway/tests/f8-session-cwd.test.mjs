// F8（0.6.9 审计 200-S-07）：同一个会话号出现在两个项目目录里时，给了这一轮的工作目录就取 claude 按它会读的那份
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import crypto from "node:crypto";
import { PATHS } from "../gw/config.mjs";
import { findSessionFile } from "../gw/sessions.mjs";
import { resolveRunSessionFile } from "../gw/run.mjs";
import { projectRunMarkRun } from "../gw/queue-plan.mjs";
import { runGwScenario } from "./fixtures/tmp-env.mjs";

const enc = (p) => p.replace(/[^a-zA-Z0-9]/g, "-");
const sid = crypto.randomUUID();
const work = fs.mkdtempSync(path.join(os.tmpdir(), "f8-"));
const wantDir = path.join(PATHS.projects, enc(fs.realpathSync(work)));
const otherDir = path.join(PATHS.projects, "-a-f8-first");   // 排序上在前：不给 cwd 时会先取到它
after(() => { for (const d of [wantDir, otherDir, work]) fs.rmSync(d, { recursive: true, force: true }); });

test("给 cwd：取那个目录下的那份；不给：照旧按目录顺序", () => {
  fs.mkdirSync(wantDir, { recursive: true }); fs.mkdirSync(otherDir, { recursive: true });
  fs.writeFileSync(path.join(wantDir, sid + ".jsonl"), "{}\n");
  fs.writeFileSync(path.join(otherDir, sid + ".jsonl"), "{}\n");
  assert.equal(findSessionFile(sid, work).file, path.join(wantDir, sid + ".jsonl"));
  assert.ok(findSessionFile(sid));
  // 那个目录下没有：退回按目录顺序
  fs.rmSync(path.join(wantDir, sid + ".jsonl"));
  assert.equal(findSessionFile(sid, work).file, path.join(otherDir, sid + ".jsonl"));
  // 防穿越照旧
  assert.equal(findSessionFile("../x", work), null);
});

test("这一轮的核对 / 封签按 run.cwd 找；运行标记带上 cwd，重启补封签也按它找", () => {
  fs.mkdirSync(wantDir, { recursive: true });
  fs.mkdirSync(otherDir, { recursive: true });
  const wantFile = path.join(wantDir, sid + ".jsonl");
  const otherFile = path.join(otherDir, sid + ".jsonl");
  fs.writeFileSync(wantFile, '{"dir":"want"}\n');
  fs.writeFileSync(otherFile, '{"dir":"other"}\n');

  // 1) run.mjs 解析本轮会话文件严格按 run.cwd 命中目标目录而非字母序更早目录
  assert.equal(resolveRunSessionFile({ sessionId: sid, cwd: work }), wantFile);
  assert.equal(resolveRunSessionFile({ sessionId: null, cwd: work }), null);

  // 2) 运行标记投影保留 run.cwd（无 cwd 时省略）
  const projectedWithCwd = projectRunMarkRun({ id: "r-f8", sessionId: sid, cwd: work, text: "hi", startedAt: 1000 });
  assert.equal(projectedWithCwd.cwd, work);
  const projectedNoCwd = projectRunMarkRun({ id: "r-f8-no", sessionId: sid, text: "hi", startedAt: 1000 });
  assert.equal("cwd" in projectedNoCwd, false);

  // 3) 真实崩溃恢复 recoverRunMark() 按标记里的 cwd 定位并补封签 wantDir 下的会话文件（不误封排序在前的 otherDir）
  const r = runGwScenario({}, `
    import fs from "node:fs";
    import path from "node:path";
    import crypto from "node:crypto";
    const { PATHS, CFG } = await import(GW + "/config.mjs");
    const { bindAgyEnginePorts } = await import(GW + "/engine-agy-adapter.mjs");
    bindAgyEnginePorts();
    const { recoverRunMark } = await import(GW + "/queue.mjs");
    const { checkSession } = await import(GW + "/integrity.mjs");

    const enc = (p) => p.replace(/[^a-zA-Z0-9]/g, "-");
    const sid = crypto.randomUUID();
    const cwd = path.join(WS_DIR, "proj-f8");
    fs.mkdirSync(cwd, { recursive: true });
    const wantDir = path.join(PATHS.projects, enc(fs.realpathSync(cwd)));
    const otherDir = path.join(PATHS.projects, "-a-f8-first");
    fs.mkdirSync(wantDir, { recursive: true });
    fs.mkdirSync(otherDir, { recursive: true });

    const baseLine = '{"type":"user","msg":"start"}\\n';
    const wantFile = path.join(wantDir, sid + ".jsonl");
    const otherFile = path.join(otherDir, sid + ".jsonl");
    fs.writeFileSync(wantFile, baseLine + '{"type":"assistant","msg":"appended"}\\n');
    fs.writeFileSync(otherFile, '{"type":"user","msg":"different-file-content-xyz"}\\n');

    const sealBase = {
      size: Buffer.byteLength(baseLine),
      hash: crypto.createHash("sha256").update(baseLine).digest("hex"),
    };
    fs.writeFileSync(path.join(CFG.home, "ccapp-run-mark.json"), JSON.stringify({
      runs: [{ id: "r-f8-crash", sessionId: sid, cwd, text: "recover me", startedAt: Date.now() - 5000, sealBase }],
      queue: [],
    }));

    recoverRunMark();
    const wantCheck = checkSession(sid, wantFile);
    const otherCheck = checkSession(sid, otherFile);
    console.log(JSON.stringify({ wantCheck, otherCheck }));
  `);
  assert.equal(r.rc, 0, r.stderr);
  assert.equal(r.json.wantCheck, null, "按 cwd 找到的 wantFile 应完成补封签且校验干净");
  assert.notEqual(r.json.otherCheck, null, "otherFile 不应被误封为有效记录");
});
