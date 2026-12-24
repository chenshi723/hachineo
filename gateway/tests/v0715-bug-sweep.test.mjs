// v0.7.15 全仓排查批量修复回归测试
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import crypto from "node:crypto";
import { Readable } from "node:stream";
import { spawnSync } from "node:child_process";
import { CFG, PREFIX } from "../gw/config.mjs";

test("projectSlug: 超过 200 字符按 sha256 截断（与 sessions.mjs 一致）", async () => {
  const { projectSlug } = await import("../gw/projects.mjs");
  const longCwd = "/storage/emulated/0/" + "nested-dir/".repeat(25) + "app";
  const slug = projectSlug(longCwd);
  const raw = longCwd.replace(/[^A-Za-z0-9]/g, "-");
  const expected = raw.slice(0, 200) + "-" + crypto.createHash("sha256").update(longCwd).digest("hex").slice(0, 8);
  assert.equal(slug, expected);
  assert.equal(projectSlug("/sdcard/proj"), "-sdcard-proj");
});

test("files /api/file/rename: 同名已存在目录返回 409 而非 400 is a directory", async () => {
  const { routeFiles } = await import("../gw/files.mjs");
  const base = path.join(CFG.workspace, "ren-dir-" + Date.now());
  const d1 = path.join(base, "dirA"), d2 = path.join(base, "dirB");
  fs.mkdirSync(d1, { recursive: true });
  fs.mkdirSync(d2, { recursive: true });
  const fakeRes = () => ({ code: 0, body: null, writeHead(c) { this.code = c; }, end(b) { this.body = b ? JSON.parse(String(b)) : null; } });
  try {
    const u = new URL(`http://x/api/file/rename?from=${encodeURIComponent(d1)}&name=dirB`);
    const res = fakeRes();
    await routeFiles({ method: "POST", headers: {} }, res, u, u.pathname);
    assert.equal(res.code, 409, "重命名到另一个已存在目录应返回 409 exists");
    // 同名改自己（dev+ino 相同，模拟 /sdcard 仅改大小写）应放行返回 200
    const uSame = new URL(`http://x/api/file/rename?from=${encodeURIComponent(d1)}&name=dirA`);
    const resSame = fakeRes();
    await routeFiles({ method: "POST", headers: {} }, resSame, uSame, uSame.pathname);
    assert.equal(resSame.code, 200, "同 inode 目录改名（含大小写变体）不应误吃 400 is a directory");
  } finally {
    fs.rmSync(base, { recursive: true, force: true });
  }
});

test("archiver: 打包自动排除 .config/gcloud、大小写变体凭据目录与凭据文件，同时保留 ext4 同名大小写文件", async () => {
  const { routeArc } = await import("../gw/archiver.mjs");
  const { zipList } = await import("../gw/zipread.mjs");
  const seven = process.env.CCAPP_7ZZ || [
    path.join(process.cwd(), "android", "prebuilt", "libcc7zz.so"),
    ...(process.env.PATH || "").split(":").filter(Boolean).map((d) => path.join(d, "7zz")),
  ].find((p) => fs.existsSync(p) && spawnSync(p, ["i"], { stdio: "ignore" }).status === 0);
  if (!seven) return;   // 无可执行 7zz 的环境跳过
  const prev7z = process.env.CCAPP_7ZZ;
  process.env.CCAPP_7ZZ = seven;
  const base = path.join(CFG.workspace, "arc-sec-" + Date.now());
  const src = path.join(base, "pack");
  const dest = path.join(base, "out.zip");
  fs.mkdirSync(path.join(src, ".SSH"), { recursive: true });
  fs.mkdirSync(path.join(src, ".config", "gcloud"), { recursive: true });
  fs.writeFileSync(path.join(src, ".SSH", "priv"), "secret1");
  fs.writeFileSync(path.join(src, ".config", "gcloud", "adc.json"), "secret2");
  fs.writeFileSync(path.join(src, "ID_RSA"), "secret3");
  fs.writeFileSync(path.join(src, "foo.txt"), "lower");
  fs.writeFileSync(path.join(src, "Foo.txt"), "upper");
  const call = async (p, body) => {
    const req = Readable.from([Buffer.from(JSON.stringify(body))]);
    req.method = "POST"; req.headers = {};
    const res = { code: 0, body: null, writeHead(c) { this.code = c; }, setHeader() {}, end(b) { this.body = b ? JSON.parse(String(b)) : null; } };
    await routeArc(req, res, new URL("http://x" + p), p);
    return res;
  };
  try {
    const r = await call("/api/arc/create", { items: [src], dest, format: "zip" });
    assert.equal(r.code, 200, JSON.stringify(r.body));
    let job;
    for (let i = 0; i < 200; i++) {
      const req = Readable.from([]); req.method = "GET"; req.headers = {};
      const res = { code: 0, body: null, writeHead(c) { this.code = c; }, setHeader() {}, end(b) { this.body = b ? JSON.parse(String(b)) : null; } };
      await routeArc(req, res, new URL("http://x/api/arc/job?id=" + r.body.id), "/api/arc/job");
      job = res.body;
      if (job.state !== "running") break;
      await new Promise((ok) => setTimeout(ok, 40));
    }
    assert.equal(job.state, "done", JSON.stringify(job));
    const names = zipList(dest).entries.map((e) => e.path);
    assert.ok(names.includes("pack/foo.txt"), "普通文件应打入压缩包");
    assert.ok(names.includes("pack/Foo.txt"), "ext4 大小写不同普通文件应同时保留");
    assert.ok(!names.some((n) => /\.ssh|gcloud|id_rsa/i.test(n)), "凭据目录和文件不应打入压缩包: " + JSON.stringify(names));
  } finally {
    if (prev7z === undefined) delete process.env.CCAPP_7ZZ; else process.env.CCAPP_7ZZ = prev7z;
    fs.rmSync(base, { recursive: true, force: true });
  }
});

test("extensions.mjs: mcpAddArgs 复用 parseStdioTarget 正确处理转义引号", async () => {
  const { _extForTest, parseStdioTarget } = await import("../gw/extensions.mjs");
  const cmd = 'node -e "console.log(\\"hi\\")"';
  const argv = _extForTest.mcpAddArgs("stdio", "demo-mcp", cmd, ["NODE_ENV=test"], []);
  const dashIdx = argv.indexOf("--");
  assert.ok(dashIdx >= 0, `mcpAddArgs 应包含 -- 分隔符: ${JSON.stringify(argv)}`);
  assert.deepEqual(argv.slice(dashIdx), ["--", "node", "-e", 'console.log("hi")']);
  assert.deepEqual(parseStdioTarget(cmd), ["node", "-e", 'console.log("hi")']);
});

test("components.mjs: reapComponentRuns 正确剥离 11 字符 .installing 后缀", async () => {
  const { COMP_DIR, COMP_RUN_DIR, _compForTest } = await import("../gw/components.mjs");
  const { compWriteRecord, reapComponentRuns } = _compForTest;
  const deadGw = 99999999;
  const ids = ["a", "ab", "fo", "foo"];
  const abMark = path.join(COMP_RUN_DIR, "ab.installing");
  const fooMark = path.join(COMP_RUN_DIR, "foo.installing");
  fs.mkdirSync(COMP_DIR, { recursive: true });
  fs.mkdirSync(COMP_RUN_DIR, { recursive: true });
  try {
    // 场景 1：ab / foo 自身记录为 installing，dead-PID 心跳必须保留给 compRecover（若错用 -12 截成 a / fo 会误删）
    assert.ok(compWriteRecord("ab", { id: "ab", state: "installing", files: [] }));
    assert.ok(compWriteRecord("foo", { id: "foo", state: "installing", files: [] }));
    fs.rmSync(path.join(COMP_DIR, "a.json"), { force: true });
    fs.rmSync(path.join(COMP_DIR, "fo.json"), { force: true });
    fs.writeFileSync(abMark, JSON.stringify({ id: "ab", gw: deadGw }));
    fs.writeFileSync(fooMark, JSON.stringify({ id: "foo", gw: deadGw }));
    reapComponentRuns();
    assert.equal(fs.existsSync(abMark), true, "ab 处于 installing 时不应因 -12 误截成 a 而被提前收割");
    assert.equal(fs.existsSync(fooMark), true, "foo 处于 installing 时不应因 -12 误截成 fo 而被提前收割");

    // 场景 2：前缀 a / fo 设为 installing，而 ab 已 ok、foo 无记录 -> 两者都必须被准确收割（若错用 -12 会误留）
    assert.ok(compWriteRecord("a", { id: "a", state: "installing", files: [] }));
    assert.ok(compWriteRecord("fo", { id: "fo", state: "installing", files: [] }));
    assert.ok(compWriteRecord("ab", { id: "ab", state: "ok", files: [] }));
    fs.rmSync(path.join(COMP_DIR, "foo.json"), { force: true });
    reapComponentRuns();
    assert.equal(fs.existsSync(abMark), false, "ab 已 ok，stale .installing 应被准确收割");
    assert.equal(fs.existsSync(fooMark), false, "foo 无记录，stale .installing 应被准确收割");
  } finally {
    for (const id of ids) fs.rmSync(path.join(COMP_DIR, `${id}.json`), { force: true });
    fs.rmSync(abMark, { force: true });
    fs.rmSync(fooMark, { force: true });
  }
});

test("pget.mjs: 分段并行 Range 下载走异步 fh.write，输出逐字节一致且事件循环持续让出", async () => {
  const { pget } = await import("../gw/pget.mjs");
  const curlBin = path.join(PREFIX, "bin", "curl");
  assert.ok(fs.existsSync(curlBin), "测试环境应提供 curl");
  const total = 16 << 20; // >= 2 * MIN_SEG (8 MiB)，触发真正的多段并行 Range + fh.write 路径
  const payload = Buffer.allocUnsafe(total);
  for (let i = 0; i < total; i += 4) payload.writeUInt32LE((i * 2654435761) >>> 0, i);
  const rangeHeaders = [];
  const server = http.createServer((req, res) => {
    const m = /^bytes=(\d+)-(\d+)$/.exec(String(req.headers.range || ""));
    if (!m) {
      res.writeHead(200, { "content-length": total, "accept-ranges": "bytes" });
      return res.end(payload);
    }
    const start = Number(m[1]), end = Math.min(Number(m[2]), total - 1);
    const slice = payload.subarray(start, end + 1);
    rangeHeaders.push(`${start}-${end}`);
    res.writeHead(206, {
      "content-range": `bytes ${start}-${end}/${total}`,
      "content-length": slice.length,
      "accept-ranges": "bytes",
    });
    res.end(slice);
  });
  await new Promise((ok) => server.listen(0, "127.0.0.1", ok));
  const url = `http://127.0.0.1:${server.address().port}/blob.bin`;
  const dir = path.join(CFG.workspace, "pget-async-" + Date.now());
  const outFile = path.join(dir, "blob.bin.part");
  fs.mkdirSync(dir, { recursive: true });
  let ticks = 0, alive = true;
  const tick = () => { if (!alive) return; ticks++; setImmediate(tick); };
  setImmediate(tick);
  try {
    const err = await pget({ curl: curlBin, url, file: outFile, total, n: 2 });
    alive = false;
    assert.equal(err, "", `pget 应成功: ${err}`);
    assert.ok(ticks > 0, `分段异步写入期间事件循环必须让出（ticks=${ticks}）`);
    assert.ok(rangeHeaders.filter((r) => r !== "0-0").length >= 2, `应发生多段 Range 请求: ${JSON.stringify(rangeHeaders)}`);
    assert.equal(fs.existsSync(outFile + ".seg"), false, "完成后应清理 .seg 文件");
    const got = fs.readFileSync(outFile);
    assert.equal(got.length, total);
    assert.ok(got.equals(payload), "多段并行写入产物必须逐字节一致");
  } finally {
    alive = false;
    server.close();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

