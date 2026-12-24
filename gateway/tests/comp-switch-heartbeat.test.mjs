// 复核 P2-14：>256 文件的 compSwitch——心跳文件在搬移期间出现、最后删掉，
// committed 在提交点落盘，进度按文件数走满。
import "../gw/config.mjs";   // 放最前：没走 scripts/test.mjs（没有临时 home）就在这里拦下
import test, { after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { PREFIX } from "../gw/config.mjs";

const COMP_DIR = path.join(path.dirname(PREFIX), "components");
const stage = path.join(COMP_DIR, ".staging");
const RUNS = path.join(COMP_DIR, ".runs");
fs.mkdirSync(stage, { recursive: true });
const ID = "hb-0618";
const UPG_ID = ID + "-upg";
const N = 600;
const UPG_N = 300;
const VECTORS = JSON.parse(fs.readFileSync(new URL("./fixtures/install-heartbeat-vectors.json", import.meta.url), "utf8"));

const m = await import("../gw/components.mjs");
const { compSwitch, compWriteRecord } = m._compForTest;
const { compRecord, uptimeMs, bootId } = m;

function assertHeartbeatContract(raw, expectedId, allowedPhases = VECTORS.schema.allowedPhases) {
  assert.ok(Buffer.byteLength(raw, "utf8") <= VECTORS.schema.maxBytes, "心跳 JSON 大小不超过 4096 字节");
  const j = JSON.parse(raw);
  for (const key of VECTORS.schema.requiredKeys) {
    assert.ok(Object.prototype.hasOwnProperty.call(j, key), `心跳缺契约字段 ${key}`);
  }
  assert.equal(j.id, expectedId, "心跳 id 与组件一致");
  assert.ok(allowedPhases.includes(j.phase), `心跳 phase=${j.phase} 必须在放行列表内`);
  assert.ok(Number.isInteger(j.moved) && j.moved >= 0, `心跳 moved 非法: ${j.moved}`);
  assert.ok(Number.isInteger(j.at) && j.at > 0, `心跳 at 必须为正整数单调毫秒: ${j.at}`);
  assert.equal(j.gw, process.pid, "心跳 gw 与当前网关 pid 一致");
  assert.equal(j.boot, bootId(), "心跳 boot 与本机 boot_id 一致");
  return j;
}

after(() => {
  for (const cid of [ID, ID + "-guard", UPG_ID]) {
    fs.rmSync(path.join(COMP_DIR, cid + ".json"), { force: true });
    fs.rmSync(path.join(COMP_DIR, cid + ".json.prev"), { force: true });
    fs.rmSync(path.join(stage, cid), { recursive: true, force: true });
    fs.rmSync(path.join(stage, cid + ".old"), { recursive: true, force: true });
    fs.rmSync(path.join(RUNS, cid + ".installing"), { force: true });
  }
  fs.rmSync(path.join(PREFIX, "bin", "g"), { force: true });
  for (let i = 0; i < N; i++) fs.rmSync(path.join(PREFIX, "bin", "hb-" + i), { force: true });
  for (let i = 0; i < UPG_N; i++) fs.rmSync(path.join(PREFIX, "bin", "hbu-" + i), { force: true });
});

test("600 文件搬移：心跳契约完整、at 单调、committed 落盘、进度按文件数走满", async () => {
  // 全新安装（无旧记录）：新版树 600 个文件
  const tree = path.join(stage, ID);
  for (let i = 0; i < N; i++) {
    const f = path.join(tree, "usr", "bin", "hb-" + i);
    fs.mkdirSync(path.dirname(f), { recursive: true });
    fs.writeFileSync(f, "v2-" + i);
  }
  const tStart = uptimeMs();
  const job = { phase: "", done: 0, total: 0, files: false };
  const mark = path.join(RUNS, ID + ".installing");
  let saw = 0;
  const beats = [];
  const p = compSwitch(ID, { source: "official", version: "2.0.0", base: "dk", bin: [], requires: [], baseDeps: [] }, tree, job);
  // 让 compSwitch 先跑一拍（它每 256 条 / 每 40ms 让出事件循环），下面的轮询才能和它交错看到心跳
  await new Promise((r) => setImmediate(r));
  for (let i = 0; i < 200 && fs.existsSync(mark); i++) {
    let raw = null; try { raw = fs.readFileSync(mark, "utf8"); } catch {}
    if (raw) {
      let j = null; try { j = assertHeartbeatContract(raw, ID); } catch (e) { throw e; }
      beats.push(j);
      // 只数 move 阶段且 moved>0 的心跳：开头的 switch beat(0) 不算数（复核 R2-P2-6：别让测试全绿但行为没测到）
      if (j.phase === "move" && j.moved > 0) saw++;
    }
    await new Promise((r) => setImmediate(r));
  }
  const rec = await p;
  const tEnd = uptimeMs();
  assert.ok(rec.committed && rec.moved, "提交点 committed / 搬完 moved 都落盘");
  assert.ok(job.files && job.total === N && job.done === N, "进度按文件数走满");
  assert.ok(saw > 0 && beats.length > 0, "搬移期间 move 心跳出现过");
  for (let i = 0; i < beats.length; i++) {
    assert.ok(beats[i].at >= tStart - 1000 && beats[i].at <= tEnd + 1000,
      `心跳 at=${beats[i].at} 应落在 uptimeMs 区间 [${tStart - 1000}, ${tEnd + 1000}]`);
    if (i > 0) assert.ok(beats[i].at >= beats[i - 1].at, `心跳 at 必须单调不减: ${beats[i - 1].at} -> ${beats[i].at}`);
  }
  assert.equal(fs.existsSync(mark), false, "心跳最后删掉");
  for (let i = 0; i < N; i++) assert.equal(fs.readFileSync(path.join(PREFIX, "bin", "hb-" + i), "utf8"), "v2-" + i);
  assert.equal(compRecord(ID).state, "installing", "switch 只写 installing，ok 在收尾段写");
});

test("300 文件升级搬移：backup / move 心跳均符合跨语言共享契约向量", async () => {
  const files = [];
  const tree = path.join(stage, UPG_ID);
  for (let i = 0; i < UPG_N; i++) {
    const rel = "bin/hbu-" + i;
    files.push(rel);
    const oldF = path.join(PREFIX, rel);
    fs.mkdirSync(path.dirname(oldF), { recursive: true });
    fs.writeFileSync(oldF, "v1-" + i);
    const newF = path.join(tree, "usr", rel);
    fs.mkdirSync(path.dirname(newF), { recursive: true });
    fs.writeFileSync(newF, "v2-" + i);
  }
  compWriteRecord(UPG_ID, { id: UPG_ID, state: "ok", version: "1.0.0", files, shared: [] });
  const mark = path.join(RUNS, UPG_ID + ".installing");
  const phases = new Set();
  const beats = [];
  const p = compSwitch(UPG_ID, { source: "official", version: "2.0.0", base: "dk", bin: [], requires: [], baseDeps: [] },
    tree, { phase: "", done: 0, total: 0, files: false });
  for (let i = 0; i < 300; i++) {
    if (fs.existsSync(mark)) {
      let raw = null; try { raw = fs.readFileSync(mark, "utf8"); } catch {}
      if (raw) {
        const j = assertHeartbeatContract(raw, UPG_ID);
        phases.add(j.phase);
        beats.push(j);
      }
    }
    await new Promise((r) => setImmediate(r));
    if (beats.length > 0 && !fs.existsSync(mark)) break;
  }
  await p;
  assert.ok(beats.length > 0, "升级期间至少观察到一条心跳");
  for (let i = 1; i < beats.length; i++) {
    assert.ok(beats[i].at >= beats[i - 1].at, "升级心跳 at 单调不减");
  }
  assert.ok([...phases].every((ph) => VECTORS.schema.allowedPhases.includes(ph)), "升级观察到的全部 phase 都在共享契约内");
  // 验证共享向量表结构与 JS 解析口径一致
  const hostBoot = bootId();
  const allowed = new Set(VECTORS.schema.allowedPhases);
  for (const vec of VECTORS.parseVectors) {
    const raw = vec.json
      .replaceAll(VECTORS.schema.hostBootPlaceholder, hostBoot)
      .replaceAll("__PAD_4200__", "x".repeat(4200));
    let parsedAt = null;
    try {
      const obj = JSON.parse(raw);
      if (obj && typeof obj === "object" && !Array.isArray(obj)
        && Number.isInteger(obj.at) && obj.at > 0 && obj.at <= vec.now
        && typeof obj.phase === "string" && allowed.has(obj.phase)
        && (!Object.prototype.hasOwnProperty.call(obj, "boot") || obj.boot === hostBoot)) {
        parsedAt = obj.at;
      }
    } catch {}
    assert.equal(parsedAt, vec.expectedAt, `共享向量 ${vec.name} 解析结果应与契约一致`);
    const fresh = parsedAt != null && vec.now - parsedAt < VECTORS.schema.installGraceMs;
    assert.equal(fresh, vec.expectedFresh, `共享向量 ${vec.name} 新鲜度判定应与契约一致`);
    if (Object.prototype.hasOwnProperty.call(vec, "fileExpectedAt")) {
      const fileAt = Buffer.byteLength(raw, "utf8") <= VECTORS.schema.maxBytes ? parsedAt : null;
      assert.equal(fileAt, vec.fileExpectedAt, `共享向量 ${vec.name} 超大文件过滤应与契约一致`);
    }
  }
});

test("R2-P2-3 残留 .old 时 compSwitch 在改记录之前就停手", async () => {
  // 上次回滚失败留下的 .old + 一个 ok 旧记录：重装必须报错停手，不能先覆盖 .prev / 记录再报错
  const gid = ID + "-guard";
  fs.mkdirSync(path.join(stage, gid + ".old"), { recursive: true });
  fs.writeFileSync(path.join(stage, gid + ".old", "x"), "old");
  compWriteRecord(gid, { id: gid, state: "ok", version: "1.0.0", files: [], shared: [] });
  const tree = path.join(stage, gid);
  fs.mkdirSync(path.join(tree, "usr", "bin"), { recursive: true });
  fs.writeFileSync(path.join(tree, "usr", "bin", "g"), "v2");
  await assert.rejects(compSwitch(gid, { source: "official", version: "2.0.0", base: "dk", bin: [], requires: [], baseDeps: [] }, tree,
    { phase: "", done: 0, total: 0, files: false }));
  const got = compRecord(gid);
  assert.equal(got.state, "ok"); assert.equal(got.version, "1.0.0", "旧记录没被覆盖");
  assert.equal(fs.existsSync(path.join(COMP_DIR, gid + ".json.prev")), false, ".prev 没被改写");
  assert.ok(fs.existsSync(path.join(stage, gid + ".old")), "残留备份还在，留给恢复");
});

test("R-97 两写端（components.mjs / modules.mjs）与 InstallHeartbeat.java / GatewayService.java 共用同一解析规范", () => {
  const repoRoot = path.resolve(path.dirname(new URL(import.meta.url).pathname), "../..");
  const hbJava = fs.readFileSync(path.join(repoRoot, "android/java/ha/chi/neo/InstallHeartbeat.java"), "utf8");
  const gwJava = fs.readFileSync(path.join(repoRoot, "android/java/ha/chi/neo/GatewayService.java"), "utf8");
  const compJs = fs.readFileSync(path.join(repoRoot, "gateway/gw/components.mjs"), "utf8");
  const modJs = fs.readFileSync(path.join(repoRoot, "gateway/gw/modules.mjs"), "utf8");

  const stripComments = (s) => s.replace(/\/\*[\s\S]*?\*\/|\/\/[^\n]*/g, " ");
  const hbCode = stripComments(hbJava);
  const gwCode = stripComments(gwJava);

  // 1) GatewayService 只消费 InstallHeartbeat 与自有宽限阈值，不再内嵌解析器
  assert.match(gwCode, /InstallHeartbeat\.latestBeatAt\(/);
  assert.match(gwCode, /InstallHeartbeat\.isFresh\(/);
  assert.doesNotMatch(gwCode, /\bparseBeatAt\s*\(/, "GatewayService 不应保留已迁出的 parseBeatAt 解析器");
  assert.doesNotMatch(hbCode, /\bGatewayService\b/, "InstallHeartbeat 不得反向依赖 GatewayService");
  assert.match(hbCode, new RegExp(`MAX_BYTES\\s*=\\s*${VECTORS.schema.maxBytes}\\b`));
  for (const ph of VECTORS.schema.allowedPhases) {
    assert.ok(hbCode.includes(`"${ph}"`), `InstallHeartbeat.java 应放行 phase=${ph}`);
  }

  // 2) 两写端均落盘到 COMP_RUN_DIR/*.installing 且写入完整 6 字段 {id, phase, moved, at: uptimeMs(), gw: process.pid, boot: bootId()}
  for (const [label, src] of [["components.mjs", compJs], ["modules.mjs", modJs]]) {
    assert.match(src, /\.installing/, `${label} 应写 .installing 心跳文件`);
    assert.match(src, /at:\s*uptimeMs\(\)/, `${label} 应写单调毫秒 at: uptimeMs()`);
    assert.match(src, /gw:\s*process\.pid/, `${label} 应写当前网关 gw: process.pid`);
    assert.match(src, /boot:\s*bootId\(\)/, `${label} 应写开机代号 boot: bootId()`);
  }

  // 3) 参考规范对拍 4096/4097 边界、截断残片、跨 boot、未来时间、多行乱序取最新与损坏行忽略
  const allowed = new Set(VECTORS.schema.allowedPhases);
  const parseRef = (raw, now, expectedBoot) => {
    if (Buffer.byteLength(raw, "utf8") > VECTORS.schema.maxBytes) return null;
    const parseOne = (text) => {
      try {
        const obj = JSON.parse(text);
        if (!obj || typeof obj !== "object" || Array.isArray(obj)) return null;
        if (!Number.isInteger(obj.at) || obj.at <= 0 || obj.at > now) return null;
        if (typeof obj.phase !== "string" || !allowed.has(obj.phase)) return null;
        if (Object.prototype.hasOwnProperty.call(obj, "boot") && obj.boot !== expectedBoot) return null;
        return obj.at;
      } catch { return null; }
    };
    const single = parseOne(raw);
    if (single !== null) return single;
    let best = 0;
    for (const line of raw.split("\n")) {
      const got = parseOne(line.trim());
      if (got !== null && got > best) best = got;
    }
    return best > 0 ? best : null;
  };

  const now = 1_000_000;
  const pfx = `{"id":"exact","phase":"move","moved":1,"at":999500,"gw":1,"boot":"boot-A","pad":"`;
  const sfx = `"}`;
  const padLen = VECTORS.schema.maxBytes - Buffer.byteLength(pfx + sfx, "utf8");
  const exact4096 = pfx + "x".repeat(padLen) + sfx;
  const exact4097 = pfx + "x".repeat(padLen + 1) + sfx;
  assert.equal(Buffer.byteLength(exact4096, "utf8"), 4096);
  assert.equal(Buffer.byteLength(exact4097, "utf8"), 4097);
  assert.equal(parseRef(exact4096, now, "boot-A"), 999500, "精确 4096 字节通过");
  assert.equal(parseRef(exact4097, now, "boot-A"), null, "精确 4097 字节拒绝");
  assert.equal(parseRef(exact4096, now, "boot-B"), null, "跨 boot 变更拒绝");
  assert.equal(parseRef(`{"id":"cut","phase":"move","at":999900,"boo`, now, "boot-A"), null, "截断残片拒绝");
  const multiLine = [
    "corrupt-{",
    `{"id":"a","phase":"switch","moved":0,"at":999100,"gw":1,"boot":"boot-A"}`,
    `{"id":"future","phase":"move","moved":1,"at":1000500,"gw":1,"boot":"boot-A"}`,
    `{"id":"other-boot","phase":"move","moved":1,"at":999990,"gw":1,"boot":"boot-OLD"}`,
    `{"id":"best","phase":"recover","moved":2,"at":999700,"gw":1,"boot":"boot-A"}`,
    `{"id":"older","phase":"backup","moved":3,"at":999400,"gw":1,"boot":"boot-A"}`,
  ].join("\n");
  assert.equal(parseRef(multiLine, now, "boot-A"), 999700, "多行乱序忽略损坏/未来/跨boot行并取最新有效值");
});
