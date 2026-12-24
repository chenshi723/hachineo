// 全仓「并发下载 502 / 事件循环阻塞 / 宿主拦截竞态 + 新工具包下中转桥生命周期」回归测试
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import crypto from "node:crypto";
import { PassThrough, Readable } from "node:stream";
import { spawnSync } from "node:child_process";
import { CFG, PREFIX } from "../gw/config.mjs";

const root = process.cwd();

function startTicks() {
  let ticks = 0, alive = true;
  const step = () => { if (!alive) return; ticks++; setImmediate(step); };
  setImmediate(step);
  return { stop: () => { alive = false; return ticks; } };
}

test("G-P0-6 usage.mjs: 调用 ccMem 走 execFile 路径返回对象而不抛 ReferenceError", async () => {
  const mod = await import("../gw/usage.mjs");
  assert.equal(typeof mod.routeUsage, "function");
  assert.equal(typeof mod.ccMem, "function");
  const stubDir = path.join(CFG.home, "..", "opt", "ccmem");
  const stubBin = path.join(stubDir, "cc-mem.mjs");
  fs.mkdirSync(stubDir, { recursive: true });
  fs.writeFileSync(stubBin, 'console.log(JSON.stringify({ argv: process.argv.slice(2), home: process.env.CCAPP_HOME }));\n');
  try {
    const r = await mod.ccMem(["--help"]);
    assert.equal(r.ok, true, JSON.stringify(r));
    assert.deepEqual(r.argv, ["--help"]);
    assert.equal(r.home, CFG.home);
  } finally {
    fs.rmSync(stubDir, { recursive: true, force: true });
  }
  const missing = await mod.ccMem(["--help"]);
  assert.equal(typeof missing.ok, "boolean");
});

test("G-P0-1/G-P1-1 components.mjs: compList 热路径不触发 heal 且读盘一致，并发 compStart 仅允许一个占位提交", async () => {
  const dkSha = "a".repeat(64);
  const compDir = path.join(path.dirname(PREFIX), "components");
  const okFile = path.join(PREFIX, ".devkit-ok");
  const savedOk = fs.existsSync(okFile) ? fs.readFileSync(okFile, "utf8") : null;
  const skillSrcDir = path.join(PREFIX, "share", "hachineo", "components", "r502-list", "skill");
  const skillsRoot = path.join(CFG.home, ".claude", "skills");
  const heldResponses = [];
  const tarPayload = Buffer.from("not-used-cancelled");
  const tarSha = crypto.createHash("sha256").update(tarPayload).digest("hex");
  const server = http.createServer((req, res) => {
    if (req.url === "/preset.json") {
      res.writeHead(200, { "content-type": "application/json" });
      return res.end(JSON.stringify({
        components: {
          "r502-race": {
            name: { zh: "并发测试", en: "Race Test" },
            builds: [{
              base: dkSha, version: "1.0.0", sha256: tarSha,
              url: `http://127.0.0.1:${server.address().port}/r502-race.tar.gz`,
              bytes: tarPayload.length, installed: 4096, bin: [], baseDeps: [],
            }],
          },
        },
      }));
    }
    if (req.url === "/r502-race.tar.gz") {
      res.writeHead(200, { "content-type": "application/gzip" });
      heldResponses.push(res);
      return;
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((ok) => server.listen(0, "127.0.0.1", ok));
  const baseUrl = `http://127.0.0.1:${server.address().port}`;
  const envKeys = [
    "CCAPP_COMPONENTS_INDEX", "CCAPP_COMPONENTS_INDEX_MIRROR",
    "CCAPP_COMPONENTS_COMMUNITY_INDEX", "CCAPP_COMPONENTS_COMMUNITY_INDEX_MIRROR",
    "CCAPP_COMPONENTS_MIRROR_BASE", "CCAPP_COMPONENTS_ALLOW_UNSIGNED",
  ];
  const savedEnv = Object.fromEntries(envKeys.map((k) => [k, process.env[k]]));
  let activeJob = null;
  try {
    fs.mkdirSync(compDir, { recursive: true });
    fs.rmSync(path.join(compDir, "index.cache"), { force: true });
    fs.writeFileSync(okFile, JSON.stringify({ sha256: dkSha }));
    Object.assign(process.env, {
      CCAPP_COMPONENTS_INDEX: baseUrl + "/preset.json",
      CCAPP_COMPONENTS_INDEX_MIRROR: "",
      CCAPP_COMPONENTS_COMMUNITY_INDEX: "",
      CCAPP_COMPONENTS_COMMUNITY_INDEX_MIRROR: "",
      CCAPP_COMPONENTS_MIRROR_BASE: "",
      CCAPP_COMPONENTS_ALLOW_UNSIGNED: "1",
    });

    const m = await import("../gw/components.mjs?r502=" + Date.now());
    const { compList, compStart, compWriteRecord, compRecordInfo } = m._compForTest;

    // 造一条 >4KB 大记录（命中 COMP_REC_CACHE）+ 挂着一个未补装技能 + 一条依赖它的记录
    fs.mkdirSync(skillSrcDir, { recursive: true });
    fs.writeFileSync(path.join(skillSrcDir, "SKILL.md"), "---\nname: r502-heal-probe\n---\n# probe\n");
    const bigFiles = Array.from({ length: 200 }, (_, i) => `share/r502-list/file-${String(i).padStart(4, "0")}.txt`);
    assert.ok(compWriteRecord("r502-list", {
      id: "r502-list", state: "ok", base: dkSha, version: "1.0.0", sha256: "1".repeat(64),
      bin: [], files: bigFiles, shared: [], skill: "",
    }));
    assert.ok(compWriteRecord("r502-dep", {
      id: "r502-dep", state: "ok", base: dkSha, version: "1.0.0", sha256: "2".repeat(64),
      bin: [], files: [], shared: [], requires: ["r502-list"],
    }));

    const info1 = compRecordInfo("r502-list");
    const info2 = compRecordInfo("r502-list");
    assert.equal(info1, info2, "大记录在 stat 不变时应命中 COMP_REC_CACHE");

    const listed = await compList(false);
    assert.equal(listed.supported, true);
    assert.equal(fs.existsSync(path.join(skillsRoot, "r502-heal-probe")), false, "热路径 compList 不应执行 compHealSkills 产生写盘副作用");
    const listItem = listed.items.find((x) => x.id === "r502-list");
    assert.ok(listItem, "compList 应包含 r502-list");
    assert.deepEqual(listItem.usedBy.map((u) => u.id), ["r502-dep"], "compList 应通过 recMap 一致报告依赖关系");

    assert.ok(compWriteRecord("r502-list", { ...info1.rec, version: "2.0.0" }));
    assert.equal(compRecordInfo("r502-list").rec.version, "2.0.0", "写入新记录后缓存必须立即失效");

    // 并发 compStart：预置暂存树并在 breathe 窗口后并发拉起两次，只允许 1 个提交占位，另一个返回 busy
    const stageTree = path.join(compDir, ".staging", "r502-race");
    fs.mkdirSync(stageTree, { recursive: true });
    for (let i = 0; i < 40; i++) fs.writeFileSync(path.join(stageTree, `old-${i}.txt`), "x");
    await new Promise((ok) => setTimeout(ok, 55));
    const [s1, s2] = await Promise.all([compStart("r502-race"), compStart("r502-race")]);
    const winners = [s1, s2].filter((x) => x && x.job && x.r && x.r.ok);
    const losers = [s1, s2].filter((x) => !x || !x.job);
    assert.equal(winners.length, 1, `并发 compStart 只能提交 1 个任务: ${JSON.stringify([s1.r || s1, s2.r || s2])}`);
    assert.equal(losers.length, 1);
    assert.equal(losers[0].ok, false);
    assert.equal(losers[0].message, "busy");
    activeJob = winners[0].job;
  } finally {
    if (activeJob) {
      activeJob.cancelled = true;
      for (const r of heldResponses) { try { r.destroy(); } catch {} }
      await activeJob.promise.catch(() => {});
    }
    for (const r of heldResponses) { try { r.destroy(); } catch {} }
    server.close();
    for (const k of envKeys) {
      if (savedEnv[k] === undefined) delete process.env[k];
      else process.env[k] = savedEnv[k];
    }
    fs.rmSync(path.join(compDir, "r502-list.json"), { force: true });
    fs.rmSync(path.join(compDir, "r502-dep.json"), { force: true });
    fs.rmSync(path.join(compDir, "r502-race.json"), { force: true });
    fs.rmSync(path.join(compDir, "index.cache"), { force: true });
    fs.rmSync(path.join(compDir, ".staging", "r502-race"), { recursive: true, force: true });
    fs.rmSync(path.join(PREFIX, "share", "hachineo", "components", "r502-list"), { recursive: true, force: true });
    fs.rmSync(path.join(skillsRoot, "r502-heal-probe"), { recursive: true, force: true });
    if (savedOk == null) fs.rmSync(okFile, { force: true });
    else fs.writeFileSync(okFile, savedOk);
  }
});

test("G-P0-2 modules.mjs: 并发 modInstall / modRemove 同一模块互斥，仅允许一个提交", async () => {
  const tarBin = spawnSync("sh", ["-c", "command -v tar"], { encoding: "utf8" }).stdout.trim();
  assert.ok(tarBin, "测试环境需要 tar");
  const { _modForTest, modRepair } = await import("../gw/modules.mjs");
  const dkDir = path.join(PREFIX, "libexec", "devkit");
  const stageDir = path.join(path.dirname(PREFIX), "devkit-stage");
  const okFile = path.join(PREFIX, ".devkit-ok");
  const savedOk = fs.existsSync(okFile) ? fs.readFileSync(okFile, "utf8") : null;
  const tarLink = path.join(PREFIX, "bin", "tar");
  const hadTarLink = fs.existsSync(tarLink);
  const work = path.join(CFG.workspace, "r502-mod-" + Date.now());
  const id = "r502mod";
  const dirRel = `libexec/devkit/modules/${id}`;
  let gz = null, sha = "";
  try {
    if (!hadTarLink) {
      fs.mkdirSync(path.dirname(tarLink), { recursive: true });
      fs.symlinkSync(tarBin, tarLink);
    }
    const payload = "r502-mod-payload\n";
    const pHash = crypto.createHash("sha256").update(payload).digest("hex");
    const relFile = `share/${id}/hello.txt`;
    fs.mkdirSync(path.join(work, "usr", path.dirname(relFile)), { recursive: true });
    fs.mkdirSync(path.join(work, "usr", dirRel), { recursive: true });
    fs.writeFileSync(path.join(work, "usr", relFile), payload);
    fs.writeFileSync(path.join(work, "usr", dirRel, "MANIFEST"), `${pHash} ${Buffer.byteLength(payload)} ${relFile}\n`);
    fs.writeFileSync(path.join(work, "usr", dirRel, "FILES"), `${relFile}\n`);
    const gzPath = path.join(work, `${id}.tar.gz`);
    const tr = spawnSync(tarBin, ["-czf", gzPath, "-C", work, "usr"], { encoding: "utf8" });
    assert.equal(tr.status, 0, tr.stderr);
    gz = fs.readFileSync(gzPath);
    sha = crypto.createHash("sha256").update(gz).digest("hex");

    fs.mkdirSync(dkDir, { recursive: true });
    fs.mkdirSync(stageDir, { recursive: true });
    fs.writeFileSync(okFile, JSON.stringify({ sha256: "dk-r502", base: "https://example.invalid/v1/" }));
    fs.writeFileSync(path.join(dkDir, "modules.json"), JSON.stringify({
      snapshot: "s-r502",
      modules: [
        { id: "base", kind: "base", dir: "libexec/devkit" },
        { id, kind: "module", dir: dirRel, deps: ["base"], installed: 4096, gz: { file: `${id}.tar.gz`, bytes: gz.length, sha256: sha } },
      ],
    }));

    const stageGz = path.join(stageDir, `${id}-${sha.slice(0, 12)}.tar.gz`);
    const stageTree = path.join(stageDir, id);
    const seedStage = () => {
      fs.writeFileSync(stageGz, gz);
      fs.mkdirSync(stageTree, { recursive: true });
      for (let i = 0; i < 40; i++) fs.writeFileSync(path.join(stageTree, `stale-${i}.txt`), "x");
    };

    // 1) 并发两次 modInstall 同一未装模块：首调用在 await rmTreeBatched 窗口持 modStarting，次调用必须被互斥拒绝
    seedStage();
    await new Promise((ok) => setTimeout(ok, 55));
    const [m1, m2] = await Promise.all([_modForTest.modInstall(id), _modForTest.modInstall(id)]);
    const okInst = [m1, m2].filter((x) => x.ok);
    const busyInst = [m1, m2].filter((x) => !x.ok);
    assert.equal(okInst.length, 1, `并发 modInstall 只能成功 1 个: ${JSON.stringify([m1, m2])}`);
    assert.equal(busyInst.length, 1);
    const job1 = _modForTest.MOD_JOBS.get(id);
    if (job1) await job1.promise;
    assert.ok(fs.existsSync(path.join(PREFIX, dirRel, ".ok")), "获胜的 modInstall 应完成安装");

    // 2) 并发 modRepair（内部走 modStart + modStarting）与 modRemove 同一已装模块：必须互斥，仅 1 个提交
    seedStage();
    await new Promise((ok) => setTimeout(ok, 55));
    const [rRep, rRem] = await Promise.all([modRepair(id), _modForTest.modRemove(id)]);
    assert.equal([rRep.ok, rRem.ok].filter(Boolean).length, 1,
      `并发 modRepair/modRemove 只能 1 个提交: ${JSON.stringify({ rRep: { ok: rRep.ok, message: rRep.message }, rRem })}`);
    if (rRep.ok) {
      const err = await rRep.done;
      assert.equal(err, "");
      const cleanup = await _modForTest.modRemove(id);
      assert.equal(cleanup.ok, true, JSON.stringify(cleanup));
    }
    assert.equal(fs.existsSync(path.join(PREFIX, dirRel, ".ok")), false, "最终应卸载干净");
  } finally {
    fs.rmSync(work, { recursive: true, force: true });
    fs.rmSync(path.join(dkDir, "modules.json"), { force: true });
    fs.rmSync(path.join(PREFIX, dirRel), { recursive: true, force: true });
    fs.rmSync(path.join(PREFIX, "share", id), { recursive: true, force: true });
    fs.rmSync(path.join(stageDir, id), { recursive: true, force: true });
    if (sha) fs.rmSync(path.join(stageDir, `${id}-${sha.slice(0, 12)}.tar.gz`), { force: true });
    if (!hadTarLink) fs.rmSync(tarLink, { force: true });
    if (savedOk == null) fs.rmSync(okFile, { force: true });
    else fs.writeFileSync(okFile, savedOk);
  }
});

test("G-P0-3/G-P1-4 archiver.mjs: previewEntry 单飞去重 + >64KB 打包/解压排除 .ssh 且事件循环持续让出", async () => {
  const { archiveList, collectSecretExcludes, previewEntry, startCreate, startExtract } = await import("../gw/archiver.mjs");
  const seven = process.env.CCAPP_7ZZ || [
    path.join(root, "android", "prebuilt", "libcc7zz.so"),
    ...(process.env.PATH || "").split(":").filter(Boolean).map((d) => path.join(d, "7zz")),
  ].find((p) => fs.existsSync(p) && spawnSync(p, ["i"], { stdio: "ignore" }).status === 0);
  const prev7z = process.env.CCAPP_7ZZ;
  if (seven) process.env.CCAPP_7ZZ = seven;

  const base = path.join(CFG.workspace, "r502-arc-" + Date.now());
  const srcDir = path.join(base, "bundle");
  const outDir = path.join(base, "extracted");
  const arc7z = path.join(base, "bundle.7z");
  const bigBuf = Buffer.alloc(256 * 1024);
  for (let i = 0; i < bigBuf.length; i++) bigBuf[i] = (i * 31 + 17) & 0xff;
  fs.mkdirSync(path.join(srcDir, ".ssh"), { recursive: true });
  fs.writeFileSync(path.join(srcDir, ".ssh", "id_rsa"), "top-secret-key");
  fs.writeFileSync(path.join(srcDir, "big.bin"), bigBuf);
  for (let i = 0; i < 300; i++) fs.writeFileSync(path.join(srcDir, `f-${i}.txt`), `v-${i}`);

  try {
    // 无论有无 7zz，均验证 collectSecretExcludes 大目录异步分片让出事件循环并排除 .ssh
    const scanT = startTicks();
    const excludes = await collectSecretExcludes([srcDir]);
    const scanTicks = scanT.stop();
    assert.ok(excludes.some((e) => /\.ssh$/i.test(e)), `应排除 .ssh: ${JSON.stringify(excludes)}`);
    assert.ok(scanTicks > 0, `大目录凭据扫描期间事件循环应让出（ticks=${scanTicks}）`);

    if (!seven) return;

    // 1) 打包 >64KB + 300 文件 + .ssh 排除，验证打包期间事件循环让出
    const packT = startTicks();
    const packJob = startCreate({ items: [srcDir], dest: arc7z, format: "7z", level: 1 });
    for (let i = 0; i < 400 && packJob.state === "running"; i++) await new Promise((ok) => setTimeout(ok, 20));
    const packTicks = packT.stop();
    assert.equal(packJob.state, "done", JSON.stringify(packJob));
    assert.ok(packTicks > 0, `打包期间事件循环应持续让出（ticks=${packTicks}）`);
    const list = await archiveList(arc7z);
    assert.ok(list.entries.some((e) => e.path === "bundle/big.bin"), "大文件应打入归档");
    assert.ok(!list.entries.some((e) => /\.ssh|id_rsa/i.test(e.path)), `.ssh 不应打入归档: ${JSON.stringify(list.entries.map((e) => e.path))}`);

    // 2) 并发 previewEntry 单飞去重（7z 走 extractOne 流背压 >64KB）：两次并发返回完全同一对象引用，内容逐字节一致，且期间事件循环让出
    const prevT = startTicks();
    const [p1, p2] = await Promise.all([
      previewEntry(arc7z, "bundle/big.bin"),
      previewEntry(arc7z, "bundle/big.bin"),
    ]);
    const prevTicks = prevT.stop();
    assert.strictEqual(p1, p2, "并发 previewEntry 同一条目必须命中 PREV_INFLIGHT 单飞去重");
    assert.equal(p1.size, bigBuf.length);
    assert.ok(fs.readFileSync(p1.path).equals(bigBuf), "流背压解压的大预览文件必须逐字节一致");
    assert.ok(prevTicks > 0, `大文件预览期间事件循环应让出（ticks=${prevTicks}）`);

    // 3) 解压 300+ 文件 + >64KB 文件（覆盖 extract7z + 异步 sanitizeTree + 异步清 stage）
    const extT = startTicks();
    const extJob = startExtract(arc7z, { dest: outDir });
    for (let i = 0; i < 400 && extJob.state === "running"; i++) await new Promise((ok) => setTimeout(ok, 20));
    const extTicks = extT.stop();
    assert.equal(extJob.state, "done", JSON.stringify(extJob));
    assert.ok(extTicks > 0, `解压期间事件循环应让出（ticks=${extTicks}）`);
    assert.ok(fs.readFileSync(path.join(outDir, "bundle", "big.bin")).equals(bigBuf));
    assert.equal(fs.existsSync(path.join(outDir, "bundle", ".ssh")), false);
  } finally {
    if (prev7z === undefined) delete process.env.CCAPP_7ZZ; else process.env.CCAPP_7ZZ = prev7z;
    fs.rmSync(base, { recursive: true, force: true });
    fs.rmSync(path.join(CFG.workspace, ".cache", "archive-preview"), { recursive: true, force: true });
  }
});

test("G-P0-4 storage.mjs: rmCheckedAsync 异步安全删除目录树", async () => {
  const mod = await import("../gw/storage.mjs");
  assert.equal(typeof mod.rmCheckedAsync, "function");
  const base = path.join(CFG.workspace, "st-async-" + Date.now());
  const sub = path.join(base, "nested");
  fs.mkdirSync(sub, { recursive: true });
  fs.writeFileSync(path.join(sub, "a.txt"), "hello");
  const r = await mod.rmCheckedAsync(base, [CFG.workspace]);
  assert.equal(r.ok, true);
  assert.equal(fs.existsSync(base), false);
});

test("G-P1-5 integrity.mjs: 异步 anchor/seal/check 与同步语义一致", async () => {
  const integ = await import("../gw/integrity.mjs");
  const dir = path.join(CFG.workspace, "integ-async-" + Date.now());
  const file = path.join(dir, "s.jsonl");
  fs.mkdirSync(dir, { recursive: true });
  const sid = crypto.randomUUID();
  fs.writeFileSync(file, JSON.stringify({ type: "user", uuid: "u1", sessionId: sid, message: { role: "user", content: "hi" } }) + "\n");
  try {
    const syncA = integ.sessionAnchor(file);
    const asyncA = await integ.sessionAnchorAsync(file);
    assert.deepEqual(asyncA, syncA);
    await integ.sealSessionAsync(sid, file);
    const chk = await integ.checkSessionAsync(sid, file);
    assert.deepEqual(chk, integ.checkSession(sid, file));
    assert.equal(chk, null);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("fonts.mjs: 满额时先认重再判断数量，避免并发导入把已有字体的文件删掉", async () => {
  const { FONT_COUNT, routeFonts } = await import("../gw/fonts.mjs");
  const fontsDir = path.join(CFG.home, "fonts");
  fs.rmSync(fontsDir, { recursive: true, force: true });
  const makeStubTtf = (tag) => Buffer.concat([
    Buffer.from([0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00]),
    Buffer.from(`stub-font-${tag}`),
  ]);
  const makeRes = () => ({
    code: 0, body: null,
    writeHead(c) { this.code = c; },
    end(b) { this.body = b ? JSON.parse(String(b)) : null; },
  });
  const postSyncFont = async (name, buf) => {
    const req = Readable.from([buf]);
    req.method = "POST"; req.headers = {};
    const res = makeRes();
    const u = new URL(`http://x/api/fonts?name=${encodeURIComponent(name)}`);
    await routeFonts(req, res, u, u.pathname);
    return res;
  };
  try {
    // 先导入 FONT_COUNT - 1 个字体，记录第 0 个字体的内容与磁盘路径
    const font0Buf = makeStubTtf("f0");
    let font0Id = "";
    for (let i = 0; i < FONT_COUNT - 1; i++) {
      const buf = i === 0 ? font0Buf : makeStubTtf(`f${i}`);
      const r = await postSyncFont(`font-${i}.ttf`, buf);
      assert.equal(r.code, 200, JSON.stringify(r.body));
      if (i === 0) font0Id = r.body.font.id;
    }
    const font0File = path.join(fontsDir, `${font0Id}.ttf`);
    assert.equal(fs.existsSync(font0File), true);

    // 并发窗：在达到满额前先放行两个在途上传（一个重传已有 font0，一个传全新的第 11 个字体）
    const dupStream = new PassThrough(); dupStream.method = "POST"; dupStream.headers = {};
    const dupRes = makeRes();
    const extraStream = new PassThrough(); extraStream.method = "POST"; extraStream.headers = {};
    const extraRes = makeRes();
    const dupPromise = routeFonts(dupStream, dupRes, new URL("http://x/api/fonts?name=font-0-dup.ttf"), "/api/fonts");
    const extraPromise = routeFonts(extraStream, extraRes, new URL("http://x/api/fonts?name=font-extra.ttf"), "/api/fonts");

    // 此时将第 FONT_COUNT 个字体写满上限
    const rLast = await postSyncFont(`font-${FONT_COUNT - 1}.ttf`, makeStubTtf(`f${FONT_COUNT - 1}`));
    assert.equal(rLast.code, 200, JSON.stringify(rLast.body));

    // 现在放完两个在途上传：dup 必须命中已有记录返回 200 dup:true 且保留原文件；extra 必须 400 且清理临时文件
    const extraBuf = makeStubTtf("f-overflow");
    const extraId = crypto.createHash("sha256").update(extraBuf).digest("hex").slice(0, 12);
    dupStream.end(font0Buf);
    extraStream.end(extraBuf);
    await Promise.all([dupPromise, extraPromise]);

    assert.equal(dupRes.code, 200, JSON.stringify(dupRes.body));
    assert.equal(dupRes.body.ok, true);
    assert.equal(dupRes.body.dup, true);
    assert.equal(dupRes.body.font.id, font0Id);
    assert.equal(fs.existsSync(font0File), true, "满额重传已有字体绝不能把已有字体文件删掉");
    assert.ok(fs.readFileSync(font0File).equals(font0Buf));

    assert.equal(extraRes.code, 400, JSON.stringify(extraRes.body));
    assert.equal(extraRes.body.error, "too many");
    assert.equal(fs.existsSync(path.join(fontsDir, `${extraId}.ttf`)), false, "满额拒绝的新字体文件应清理");
  } finally {
    fs.rmSync(fontsDir, { recursive: true, force: true });
  }
});

test("A-P0-1..5 Android 宿主: ProofFlight 纪元/单飞、fetchStatic 限时限流、PAUSE_LOCK 引用计数与异步停网关", () => {
  const envSrc = fs.readFileSync(path.join(root, "android", "java", "ha", "chi", "neo", "Env.java"), "utf8");
  const gwSrc = fs.readFileSync(path.join(root, "android", "java", "ha", "chi", "neo", "GatewayService.java"), "utf8");
  const mainSrc = fs.readFileSync(path.join(root, "android", "java", "ha", "chi", "neo", "MainActivity.java"), "utf8");
  assert.ok(envSrc.includes("class ProofFlight") && envSrc.includes("bootEpoch"), "Env.java 应使用 ProofFlight + bootEpoch 防跨代单飞污染");
  assert.ok(envSrc.includes("setConnectTimeout(1000)") && envSrc.includes("setReadTimeout(5000)"), "fetchStatic 应设短超时避免拖死 WebView 线程");
  assert.ok(gwSrc.includes("PAUSE_LOCK") && gwSrc.includes("pauseCount") && gwSrc.includes("killGatewayAsync"), "GatewayService 应采用 PAUSE_LOCK 引用计数与异步停网关");
  assert.ok(gwSrc.includes("shutdownIfIdle("), "watchFreeze 应快照 startSeq 并调用 shutdownIfIdle");
  assert.ok(/killGatewayAsync\(\(\) -> \{[\s\S]{0,400}?shouldFinishStop\(stopping, mySeq, startSeq\)/.test(gwSrc),
    "异步停机的收尾必须在杀完网关后复核 startSeq，用户重开界面时不能继续停");
  assert.ok(mainSrc.includes("DEVKIT_APPLYING") && mainSrc.includes("IK_LOCK"), "MainActivity 应具备 DEVKIT_APPLYING CAS 与 IK_LOCK");
  // pause 已改成引用计数：暂停窗口内想再踢一次网关，必须用不计数 pauseKick，
  // 否则「pause(true) 两次 + pause(false) 一次」会漏掉一次计数，放行后网关永远起不来
  const frSrc = fs.readFileSync(path.join(root, "android", "java", "ha", "chi", "neo", "FactoryReset.java"), "utf8");
  assert.ok(gwSrc.includes("static void pauseKick()"), "GatewayService 应提供不改变引用计数的 pauseKick");
  assert.ok(mainSrc.includes("GatewayService.pauseKick();"), "deployAssets 的 finally 应用 pauseKick 补刀");
  assert.ok(frSrc.includes("GatewayService.pauseKick();"), "FactoryReset 的 finally 应用 pauseKick 补刀");
  // onBoot 异常隔离与主线程 Looper 投递：无 Looper 后台线程（ui-prove / WebView IO 线程）直接调 3 参 CookieManager.setCookie
  // 会抛 IllegalStateException；必须投递到主线程 Looper 调用且在 Env.invokeOnBoot 独立捕获，避免打翻 proveBootOnce 触发 61ms 死循环
  assert.ok(envSrc.includes("static void invokeOnBoot(") && /invokeOnBoot\([\s\S]{0,400}?catch \(Throwable /.test(envSrc),
    "Env.java 应通过 invokeOnBoot 独立隔离 onBoot 回调异常");
  assert.ok(envSrc.includes("fetchStatic 失败 ") && envSrc.includes("\" HTTP \" + code"),
    "Env.fetchStatic 应记录非 200 与异常日志而非静默吞错");
  // P4 单包原生切面：MainActivity 零 writeGatewayCookie / CookieManager.setCookie，showNative 接通 notifyGatewayReady()，隔离面统一禁 Cookie
  assert.ok(!mainSrc.includes("writeGatewayCookie") && !mainSrc.includes("CookieManager.setCookie"),
    "P4 MainActivity 不应再写入 WebView Cookie");
  assert.ok(/showNative\([\s\S]{0,1600}?Env\.onBoot\s*=\s*myOnBoot\s*=\s*\([^)]*\)\s*->\s*\{[\s\S]{0,200}?NativeHostBridge\.notifyGatewayReady\(\);\s*ui\.post\(/.test(mainSrc),
    "MainActivity.showNative 应将 Env.onBoot 接到 NativeHostBridge.notifyGatewayReady() 与 ui.post");
  const toolPaneSrc = fs.readFileSync(path.join(root, "android", "java", "ha", "chi", "neo", "ui", "web", "ToolWebPane.java"), "utf8");
  assert.ok(toolPaneSrc.includes("setAcceptThirdPartyCookies(view, false)"),
    "ToolWebPane 应禁用第三方 Cookie 并保持随机 .invalid 虚拟源隔离（主进程 0 网关 Cookie）");
});

test("Shizuku & 静默自更新 502 防护：Priv 不用标准带参 waitFor/isAlive，Updater 前台静默装不提前杀网关", () => {
  const privSrc = ["Priv.java", "PrivBinderHelper.java", "PrivAuthGate.java", "PrivCommandExec.java"]
    .map((f) => fs.readFileSync(path.join(root, "android", "java", "ha", "chi", "neo", f), "utf8"))
    .join("\n");
  const updSrc = ["Updater.java", "UpdaterAppFlow.java", "UpdaterClaudeFlow.java", "UpdaterDevkitStaging.java", "UpdaterDevkitOps.java", "UpdaterVersionHelper.java"]
    .map((f) => fs.readFileSync(path.join(root, "android", "java", "ha", "chi", "neo", f), "utf8"))
    .join("\n");
  assert.ok(!privSrc.includes(".waitFor(timeoutMs"), "Priv.java 严禁对 ShizukuRemoteProcess 调用未重写的 Process.waitFor(long, TimeUnit)");
  assert.ok(!privSrc.includes("p.isAlive()"), "Priv.java 严禁对 ShizukuRemoteProcess 调用未重写的 Process.isAlive()");
  assert.ok(privSrc.includes("waitProcess(p, timeoutMs)") && privSrc.includes("processAlive(p)"), "Priv.java 应统一通过 waitProcess / processAlive 处理远端进程");
  assert.ok(privSrc.includes("stageLog = \"/data/local/tmp/upd-\""), "Priv.pipeInstall 应使用每次调用独占的日志路径防跨应用与残留污染");
  assert.ok(!updSrc.includes("Priv.granted() && !gatewayBusy()"), "Updater.java 静默安装前必须以实测 Priv.verified() 为准");
  assert.ok(/boolean fg = MainActivity\.appForeground\(\);\s*if \(!fg\) GatewayService\.pause\(true\);/.test(updSrc),
    "Updater.installApp 在界面处于前台时不应提前 pause(true) 杀掉网关导致全界面连环 502");
});
