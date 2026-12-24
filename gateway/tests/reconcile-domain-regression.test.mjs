// Reconcile domain regression suite (R-151 template).
//
// Migrated legacy wave suites (8/8 tests preserved, zero assertion loss):
//   - a0611-reconcile-cache.test.mjs   (1 test: cached findings with action validation on startup)
//   - a0611-reconcile-fix.test.mjs     (4 tests: fixPlan ordering/validation + module broken-doc-link vs missing-bin repair)
//   - a0611-reconcile-links.test.mjs   (2 tests: unowned vs owned broken symlink + /data/user_de/N alias)
//   - fix-x-reconcile-agyonly.test.mjs (1 test: pure-agy mode does not report missing claude binary)
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import os from "node:os";
import { spawnSync } from "node:child_process";
import { PATHS, PREFIX } from "../gw/config.mjs";
import { isAgyOnlyMode } from "../gw/providers.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
import { runGwScenario } from "./fixtures/tmp-env.mjs";
import { makeMockReqRes } from "./fixtures/http-mock.mjs";

bindAgyEnginePorts();
const { fixPlan, reconcileNow, reconcileRun, routeReconcile } = await import("../gw/reconcile.mjs");

// ── 1. Migrated from a0611-reconcile-cache.test.mjs (1 test) ──

test("带动作的缓存能读回；形状不对的动作丢掉、条目留着", { skip: !PREFIX && "没有工具包前缀：对账不跑" }, () => {
  const r = runGwScenario({
    ".cache/cccodroid/reconcile.json": {
      at: 1,
      ms: 1,
      findings: [
        { key: "comp-files:a", level: "error", k: "坏了", v: null, fix: "", act: { t: "comp", id: "a" } },
        { key: "comp-files:b", level: "error", k: "坏了", v: null, fix: "", act: { t: "comp", id: "../../x" } },
        { key: "z", level: "error", k: "坏了", v: null, fix: "", act: { t: "sh", id: "a" } },
      ],
    },
  }, `
    const { bindAgyEnginePorts } = await import(GW + "/engine-agy-adapter.mjs");
    bindAgyEnginePorts();
    const { fixPlan, routeReconcile } = await import(GW + "/reconcile.mjs");
    const body = await new Promise((done) => {
      const req = { method: "GET", headers: {} };
      const res = { req, writeHead() {}, end(b) { done(JSON.parse(String(b))); } };
      routeReconcile(req, res, new URL("http://x/api/reconcile"), "/api/reconcile");
    });
    console.log(JSON.stringify({
      pairs: body.findings.map((f) => [f.key, f.act]),
      hasFixPlan: typeof fixPlan === "function",
    }));
  `, { env: { CCAPP_PREFIX: PREFIX } });
  assert.equal(r.rc, 0, r.stderr);
  assert.deepEqual(r.json.pairs, [["comp-files:a", "comp"], ["comp-files:b", ""], ["z", ""]]);
  assert.equal(r.json.hasFixPlan, true);
});

// ── 2. Migrated from a0611-reconcile-fix.test.mjs (4 tests) ──

const mkFinding = (key, act, level = "error") => ({ key, level, k: key, v: null, fix: "", act });

test("排步骤：先模块、再组件，Claude Code 和工具包最后；同一个组件并成一步；info 和不能修的不排", () => {
  const F = [
    mkFinding("devkit", { t: "devkit" }),
    mkFinding("claude", { t: "claude" }),
    mkFinding("comp-files:a", { t: "comp", id: "a" }),
    mkFinding("comp-bin:a", { t: "comp", id: "a" }),
    mkFinding("mod-partial:m1", { t: "mod", id: "m1" }),
    mkFinding("comp-outdated:b", { t: "comp", id: "b" }, "info"),
    mkFinding("custom-files:x", null),
    mkFinding("comp-format:c", null),
  ];
  const s = fixPlan(F, "all");
  assert.deepEqual(s.map((x) => x.act.t + ":" + (x.act.id || "")), ["mod:m1", "comp:a", "claude:", "devkit:"]);
  assert.deepEqual(s[1].keys, ["comp-files:a", "comp-bin:a"]);
  assert.deepEqual(fixPlan(F, ["comp-bin:a"]).map((x) => x.act.id), ["a"], "只修选中的那条");
  assert.deepEqual(fixPlan(F, ["custom-files:x"]), [], "不能自动修的没有步骤");
});

test("要修工具包时，已装模块的缺文件交给工具包修复（它按已装的模块重装），没装完的模块照修", () => {
  const F = [
    mkFinding("devkit", { t: "devkit" }),
    mkFinding("mod-files:m1", { t: "mod", id: "m1" }),
    mkFinding("mod-files-list:m2", { t: "mod", id: "m2" }),
    mkFinding("mod-partial:m3", { t: "mod", id: "m3" }),
  ];
  assert.deepEqual(fixPlan(F, "all").map((x) => x.act.t + ":" + (x.act.id || "")), ["mod:m3", "devkit:"]);
});

test("动作形状不对的不排（缓存同 uid 能改）", () => {
  const F = [
    mkFinding("comp-files:../x", { t: "comp", id: "../x" }),
    mkFinding("z", { t: "rm-rf" }),
    mkFinding("y", "comp"),
  ];
  assert.deepEqual(fixPlan(F, "all"), []);
});

const DK = PREFIX ? path.join(PREFIX, "libexec/devkit") : "";
const STAGE = PREFIX ? path.join(path.dirname(PREFIX), "devkit-stage") : "";
const OK = PREFIX ? path.join(PREFIX, ".devkit-ok") : "";
const ID = "rcf0611";
const MODREL = `libexec/devkit/modules/${ID}`;
const BIN = `bin/${ID}-tool`, DOC = `share/doc/${ID}/copyright`;
const saved = OK && fs.existsSync(OK) ? fs.readFileSync(OK, "utf8") : null;
const TAR = spawnSync("sh", ["-c", "command -v tar"], { encoding: "utf8" }).stdout.trim();
const SRC = fs.mkdtempSync(path.join(os.tmpdir(), "rcf0611-"));
const TOOL = "#!/bin/sh\necho ok\n";
const H = crypto.createHash("sha256").update(TOOL).digest("hex");
fs.mkdirSync(path.join(SRC, "usr", MODREL), { recursive: true });
fs.mkdirSync(path.join(SRC, "usr", "bin"), { recursive: true });
fs.writeFileSync(path.join(SRC, "usr", BIN), TOOL);
fs.writeFileSync(path.join(SRC, "usr", MODREL, "MANIFEST"), `${H} ${Buffer.byteLength(TOOL)} ${BIN}\n`);
fs.writeFileSync(path.join(SRC, "usr", MODREL, "FILES"), `${BIN}\n${DOC}\n`);
const GZFILE = path.join(SRC, `${ID}.tar.gz`);
const tarred = TAR ? spawnSync(TAR, ["-czf", GZFILE, "-C", SRC, "usr"], { encoding: "utf8" }) : null;
const GZ = tarred && tarred.status === 0 ? fs.readFileSync(GZFILE) : null;
const SHA = GZ ? crypto.createHash("sha256").update(GZ).digest("hex") : "";
const SKIP_MOD = !PREFIX ? "没有工具包前缀" : !TAR ? "环境里没有 tar" : !GZ ? "造不出测试包" : false;
if (!SKIP_MOD) {
  fs.mkdirSync(path.join(PREFIX, "bin"), { recursive: true });
  const p = path.join(PREFIX, "bin", "tar");
  if (!fs.existsSync(p)) fs.symlinkSync(TAR, p);
}

const INFO = PREFIX ? path.join(PREFIX, "var/lib/dpkg/info") : "";
const LIST = INFO && path.join(INFO, "rcl0611.list");
const LIST_UDE = INFO && path.join(INFO, "rcl0611-ude.list");
const P = (r) => path.join(PREFIX, r);

after(() => {
  if (PREFIX) {
    fs.rmSync(path.join(DK, "modules.json"), { force: true });
    fs.rmSync(path.join(PREFIX, MODREL), { recursive: true, force: true });
    fs.rmSync(path.join(PREFIX, BIN), { force: true });
    fs.rmSync(path.join(PREFIX, "share/doc", ID), { recursive: true, force: true });
    if (GZ) {
      fs.rmSync(path.join(STAGE, ID), { recursive: true, force: true });
      fs.rmSync(path.join(STAGE, `${ID}-${SHA.slice(0, 12)}.tar.gz`), { force: true });
    }
    if (saved == null) fs.rmSync(OK, { force: true });
    else fs.writeFileSync(OK, saved);
    for (const r of [
      "bin/rcl0611-open", "lib/librcl0611.so", "lib/librcl0611.so.1",
      "lib/librcl0611-ok.so", "lib/librcl0611-ok.so.1",
      "lib/librcl0611-ude.so", "lib/librcl0611-ude.so.1",
    ]) fs.rmSync(P(r), { force: true });
    fs.rmSync(LIST, { force: true });
    fs.rmSync(LIST_UDE, { force: true });
  }
  fs.rmSync(SRC, { recursive: true, force: true });
});

async function callReconcile(method, p, body) {
  const { req, res, parsedUrl } = makeMockReqRes({ method, url: p, body });
  await routeReconcile(req, res, parsedUrl, parsedUrl.pathname);
  return { code: res.statusCode, body: res.json() };
}

test("文档断链不算缺；真缺的命令照报，带模块「修补」；修补重装后再核就没了", { skip: SKIP_MOD }, async () => {
  fs.mkdirSync(DK, { recursive: true });
  fs.writeFileSync(OK, JSON.stringify({ sha256: "dk0611", base: "https://example.invalid/download/v1/" }));
  fs.writeFileSync(path.join(DK, "modules.json"), JSON.stringify({
    snapshot: "s1",
    modules: [
      { id: "base", kind: "base", dir: "libexec/devkit/modules/base" },
      {
        id: ID, kind: "module", dir: MODREL, deps: ["base"], installed: 4096, name: { zh: "测试模块" },
        gz: { file: `${ID}.tar.gz`, bytes: GZ.length, sha256: SHA },
      },
    ],
  }));
  fs.mkdirSync(path.join(PREFIX, MODREL), { recursive: true });
  fs.writeFileSync(path.join(PREFIX, MODREL, "MANIFEST"), "x\n");
  fs.writeFileSync(path.join(PREFIX, MODREL, "FILES"), `${BIN}\n${DOC}\n`);
  fs.writeFileSync(path.join(PREFIX, MODREL, ".ok"), "{}\n");
  fs.mkdirSync(path.join(PREFIX, "share/doc", ID), { recursive: true });
  fs.symlinkSync("../../LICENSES/Nope.txt", path.join(PREFIX, DOC));
  fs.rmSync(path.join(PREFIX, BIN), { force: true });

  const r = await reconcileNow();
  const mine = r.findings.filter((x) => x.key.endsWith(":" + ID));
  assert.equal(mine.length, 1, JSON.stringify(mine));
  assert.equal(mine[0].key, "mod-files:" + ID);
  assert.deepEqual(mine[0].v.n, 1, "只有命令算缺，文档断链不算");
  assert.deepEqual(mine[0].samples, [BIN]);
  assert.deepEqual(mine[0].act, { t: "mod", id: ID });

  await reconcileRun();
  fs.mkdirSync(STAGE, { recursive: true });
  fs.writeFileSync(path.join(STAGE, `${ID}-${SHA.slice(0, 12)}.tar.gz`), GZ);
  const start = await callReconcile("POST", "/api/reconcile/fix", { keys: ["mod-files:" + ID] });
  assert.equal(start.body.ok, true, JSON.stringify(start.body));
  assert.equal(start.body.steps.length, 1);
  let j;
  for (let i = 0; i < 400; i++) {
    j = (await callReconcile("GET", "/api/reconcile/fix")).body;
    if (!j.running) break;
    await new Promise((ok) => setTimeout(ok, 25));
  }
  assert.equal(j.running, false, "修补要跑完");
  assert.equal(j.steps[0].state, "ok", JSON.stringify(j.steps));
  assert.equal(fs.readFileSync(path.join(PREFIX, BIN), "utf8"), TOOL, "命令按模块包重装回来");
  const again = (await callReconcile("GET", "/api/reconcile")).body;
  assert.ok(!again.findings.some((x) => x.key.endsWith(":" + ID)), "修补完自动再核，问题没了");

  const bad = await callReconcile("POST", "/api/reconcile/fix", { keys: "rm -rf" });
  assert.equal(bad.code, 400);
  const none = await callReconcile("POST", "/api/reconcile/fix", { keys: ["custom-files:zzz"] });
  assert.equal(none.body.ok, false, "没有能修的就不起任务");
});

// ── 3. Migrated from a0611-reconcile-links.test.mjs (2 tests) ──

test("断链：目标没人负责的不算缺，目标在清单里却被删了的照报", { skip: !PREFIX && "没有工具包前缀" }, async () => {
  fs.mkdirSync(INFO, { recursive: true });
  fs.mkdirSync(P("bin"), { recursive: true });
  fs.mkdirSync(P("lib"), { recursive: true });
  const pre = "/data/data/cc.test/files/usr/";
  fs.writeFileSync(LIST, ["bin/rcl0611-open", "lib/librcl0611.so", "lib/librcl0611.so.1", "lib/librcl0611-ok.so", "lib/librcl0611-ok.so.1"].map((r) => pre + r).join("\n") + "\n");
  fs.symlinkSync("termux-open-not-shipped", P("bin/rcl0611-open"));
  fs.symlinkSync("librcl0611.so.1", P("lib/librcl0611.so"));
  fs.writeFileSync(P("lib/librcl0611-ok.so.1"), "x");
  fs.symlinkSync("librcl0611-ok.so.1", P("lib/librcl0611-ok.so"));

  const r = await reconcileNow();
  const f = r.findings.find((x) => x.key === "list-files");
  assert.ok(f, JSON.stringify(r.findings.map((x) => x.key)));
  const line = (f.samples || []).find((s) => s.startsWith("rcl0611"));
  assert.ok(line, JSON.stringify(f.samples));
  assert.match(line, /^rcl0611：2（lib\/librcl0611\.so）$/, "缺的是被删的库和指向它的软链两条，不含没人负责的断链");
});

test("linkTargetOwned：/data/user_de/N 拼写的绝对链接目标也归清单管（06-路径别名）", { skip: !PREFIX && "没有工具包前缀" }, async () => {
  const ude = "/data/user_de/0/cc.test/files/usr/";
  fs.writeFileSync(LIST_UDE, [ude + "lib/librcl0611-ude.so", ude + "lib/librcl0611-ude.so.1"].join("\n") + "\n");
  fs.symlinkSync(ude + "lib/librcl0611-ude.so.1", P("lib/librcl0611-ude.so"));

  const r = await reconcileNow();
  const f = r.findings.find((x) => x.key === "list-files");
  assert.ok(f, JSON.stringify(r.findings.map((x) => x.key)));
  const line = (f.samples || []).find((s) => s.startsWith("rcl0611-ude"));
  assert.ok(line, JSON.stringify(f.samples));
  assert.match(line, /^rcl0611-ude：2（lib\/librcl0611-ude\.so）$/, "user_de 拼写的断链要照报两条");
});

// ── 4. Migrated from fix-x-reconcile-agyonly.test.mjs (1 test) ──

test("reconcile（纯 agy）：agy 在、claude 不在时不得报 claude 缺失", async () => {
  fs.mkdirSync(path.dirname(PATHS.agy), { recursive: true });
  fs.writeFileSync(PATHS.agy, "#!/bin/sh\n", { mode: 0o755 });
  try {
    assert.equal(fs.existsSync(PATHS.claude), false, "前置：claude 二进制不存在");
    assert.equal(isAgyOnlyMode(), true, "前置：应处于纯 agy 模式");
    const r = await reconcileNow();
    assert.ok(!r.findings.some((f) => f.key === "claude"),
      "纯 agy 模式下不得报 claude 缺失：" + JSON.stringify(r.findings.filter((f) => f.key === "claude")));
  } finally {
    try { fs.rmSync(PATHS.agy, { force: true }); } catch { /* ignore cleanup */ }
  }
});
