// 图片随消息发（第三方兼容兜底）：认路径、认格式、开关、太大的跳过、历史不重复显示
import "../gw/config.mjs";   // 放最前：没走 scripts/test.mjs 就在这里拦下
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { CFG } from "../gw/config.mjs";

const dir = fs.mkdtempSync(path.join(process.env.CCAPP_WORKSPACE, "img-"));
const tmpBase = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "inlineimg-tmp-"));
const PNG = Buffer.concat([Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]), Buffer.alloc(32)]);
const JPG = Buffer.concat([Buffer.from([0xff, 0xd8, 0xff, 0xe0]), Buffer.alloc(32)]);
const put = (n, b) => { const p = path.join(dir, n); fs.writeFileSync(p, b); return p; };
const ON = { id: "custom-1", inlineImages: true };

const mkFtyp = (major, ...compat) => {
  const size = 16 + compat.length * 4;
  const b = Buffer.alloc(size);
  b.writeUInt32BE(size, 0);
  b.write("ftyp", 4, "latin1");
  b.write(major, 8, "latin1");
  compat.forEach((c, idx) => b.write(c, 16 + idx * 4, "latin1"));
  return b;
};

const makeRealImg = (fmt) => {
  const f = path.join(tmpBase, `sample-${Date.now()}-${Math.random().toString(16).slice(2)}.${fmt}`);
  try {
    execFileSync("magick", ["-size", "16x16", "xc:red", f], { stdio: "ignore" });
    return fs.readFileSync(f);
  } catch { return null; }
};

after(() => {
  fs.rmSync(dir, { recursive: true, force: true });
  fs.rmSync(tmpBase, { recursive: true, force: true });
});

test("认消息里的 @图片路径：去重、只要存在的、标点收尾也认", async () => {
  const { imageRefs } = await import("../gw/inlineimg.mjs");
  const a = put("a.png", PNG), b = put("b.jpg", JPG);
  assert.deepEqual(imageRefs(`看看 @${a} 和 @${b}，还有 @${a}`), [a, b]);
  assert.deepEqual(imageRefs(`@${dir}/没有.png @${dir}/x.txt`), []);
});

test("按文件头认格式；没勾不带", async () => {
  const { inlineImagesSync, inlineImages } = await import("../gw/inlineimg.mjs");
  const real = put("photo.png", JPG);                 // 扩展名写 png，实际是 jpeg
  const fake = put("fake.jpg", Buffer.from("不是图片，只是名字像".repeat(4)));
  const msg = `这是什么 @${real} @${fake}`;
  const bl = inlineImagesSync(msg, ON);
  assert.equal(bl.length, 1);
  assert.equal(bl[0].type, "image");
  assert.equal(bl[0].source.media_type, "image/jpeg");
  assert.equal(Buffer.from(bl[0].source.data, "base64").length, JPG.length);
  assert.deepEqual(inlineImagesSync(msg, { id: "custom-1" }), []);
  assert.equal((await inlineImages(msg, ON)).length, 1);
});

test("太大的图：插话里不缩、直接不带（留给 Read）；最多 5 张", async () => {
  const { inlineImagesSync } = await import("../gw/inlineimg.mjs");
  const big = put("big.png", Buffer.concat([PNG, Buffer.alloc(4 * 1024 * 1024)]));
  assert.deepEqual(inlineImagesSync(`@${big}`, ON), []);
  const many = Array.from({ length: 7 }, (_, i) => put(`m${i}.png`, PNG));
  assert.equal(inlineImagesSync(many.map((p) => "@" + p).join(" "), ON).length, 5);
});

test("太大的图不先整读进网关内存（审查 v0.5.20 07-012）：插话直接跳过，起轮前只读文件头再交给缩图", async () => {
  const { inlineImagesSync, inlineImages } = await import("../gw/inlineimg.mjs");
  const big = put("big8.png", Buffer.concat([PNG, Buffer.alloc(8 * 1024 * 1024)]));
  const huge = put("huge.png", PNG); fs.truncateSync(huge, 80 * 1024 * 1024);   // 稀疏文件：不真占 80MB
  const orig = fs.readFileSync, seen = [];
  fs.readFileSync = function (p, ...rest) { const r = orig.call(this, p, ...rest); if (p === big || p === huge) seen.push(r.length); return r; };
  try {
    assert.deepEqual(inlineImagesSync(`@${big}`, ON), []);
    await inlineImages(`@${big} @${huge}`, ON, { tmpDir: dir });
    await inlineImages(`@${big}`, ON);
  } finally { fs.readFileSync = orig; }
  assert.deepEqual(seen, [], "超过单图上限的原图一次都不该整读");
});

test("历史：原话里已有 @图片路径就不再补一行 [图片]；没有路径的照旧补", async () => {
  const { transcriptItems } = await import("../gw/transcript.mjs");
  const img = { type: "image", source: { type: "base64", media_type: "image/png", data: "AA==" } };
  const a = transcriptItems({ type: "user", uuid: "u1", message: { role: "user", content: [{ type: "text", text: `这是什么 @${dir}/a.png` }, img] } });
  assert.equal(a[0].text, `这是什么 @${dir}/a.png`);
  const b = transcriptItems({ type: "user", uuid: "u2", message: { role: "user", content: [{ type: "text", text: "这是什么" }, img] } });
  assert.equal(b[0].text, "这是什么\n[图片]");
});

test("接口设置：inlineImages 存得上、关掉就删、界面视图带出来", async () => {
  const http = await import("node:http");
  const { routeProviders } = await import("../gw/providers.mjs");
  const srv = http.createServer(async (req, res) => { const u = new URL(req.url, "http://x"); await routeProviders(req, res, u, u.pathname); });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  const post = async (p, body) => (await fetch(`http://127.0.0.1:${srv.address().port}${p}`, { method: "POST", body: JSON.stringify(body) })).json();
  try {
    const r = await post("/api/providers/save", { id: "gemini-custom", baseUrl: "https://api.example.com", defaultModel: "m", inlineImages: true });
    assert.equal(r.provider.inlineImages, true);
    const r2 = await post("/api/providers/save", { id: "gemini-custom", inlineImages: false });
    assert.equal(r2.provider.inlineImages, false);
    await post("/api/providers/save", { id: "gemini-custom", clearKey: true });
  } finally { srv.close(); }
});

test("run.mjs 接得上 inlineimg（导入不报错）", async () => {
  const m = await import("../gw/run.mjs");
  assert.equal(typeof m.startRun, "function");
});

test("HEIC / AVIF / BMP / .hif / .jfif 内联转码，以及含 */?/%02d 危险文件名安全拷贝至 work/in 转码", async (t) => {
  const { inlineImages, imageRefs } = await import("../gw/inlineimg.mjs");
  const heicBuf = makeRealImg("heic");
  const avifBuf = makeRealImg("avif");
  const bmpBuf = makeRealImg("bmp");
  if (!heicBuf || !avifBuf || !bmpBuf) return t.skip("本机 magick 不支持 HEIC/AVIF/BMP");

  const fHeic = put("norm.heic", heicBuf);
  const fAvif = put("norm.avif", avifBuf);
  const fBmp = put("norm.bmp", bmpBuf);
  const fHif = put("canon.hif", heicBuf);
  const fJfif = put("pic.jfif", JPG);
  assert.equal(imageRefs(`@${fHeic} @${fAvif} @${fBmp} @${fHif} @${fJfif}`).length, 5);

  const bl = await inlineImages(`@${fHeic} @${fAvif} @${fBmp} @${fHif} @${fJfif}`, ON, { tmpDir: tmpBase });
  assert.equal(bl.length, 5, "HEIC/AVIF/BMP/.hif/.jfif 全部应成功内联");
  for (const b of bl) assert.equal(b.source.media_type, "image/jpeg");

  // 危险文件名含 * ? %02d（在允许字符的 Linux/Android 文件系统测试；不传原始路径给 magick）
  let trickyPath = null;
  try {
    trickyPath = put("shot*a?%02d.heic", heicBuf);
  } catch (e) {
    if (/EINVAL|ENOENT|EPERM/.test(String(e.code || ""))) return t.skip("当前文件系统不允许 * / ? 文件名");
    throw e;
  }
  const trickyBlocks = await inlineImages(`看图 @"${trickyPath}"`, ON, { tmpDir: tmpBase });
  assert.equal(trickyBlocks.length, 1, "含 */?/%02d 文件名的 HEIC 应通过 work/in[0] 正常转码");
  assert.equal(trickyBlocks[0].source.media_type, "image/jpeg");

  // 再用 mock magick 验证 argv 绝不包含原始危险文件名
  const mockBin = fs.mkdtempSync(path.join(tmpBase, "mock-tricky-"));
  const argvLog = path.join(tmpBase, "tricky-argv.json");
  fs.writeFileSync(path.join(mockBin, "magick"), `#!${process.execPath}
const fs = require("node:fs");
const args = process.argv.slice(2);
fs.writeFileSync(${JSON.stringify(argvLog)}, JSON.stringify(args));
const out = args[args.length - 1].replace(/^jpg:/, "");
fs.writeFileSync(out, Buffer.from(${JSON.stringify(JPG.toString("base64"))}, "base64"));
`, { mode: 0o755 });
  const mockBlocks = await inlineImages(`@"${trickyPath}"`, ON, { tmpDir: tmpBase, env: { PATH: mockBin } });
  assert.equal(mockBlocks.length, 1);
  const args = JSON.parse(fs.readFileSync(argvLog, "utf8"));
  assert.ok(args.every((a) => !a.includes("*") && !a.includes("?") && !a.includes("%02d")), `magick argv 不得含用户危险文件名: ${JSON.stringify(args)}`);
  assert.ok(args.some((a) => a.endsWith("/in[0]")), "magick 输入应固定为 work/in[0]");
});

test("brain/ 内 HEIC/AVIF 安全读 Buffer 转码（不把 brain 路径给 magick）且绝不饿死后续正常 .png", async () => {
  const { inlineImages } = await import("../gw/inlineimg.mjs");
  const convDir = path.join(CFG.home, ".gemini", "antigravity-cli", "brain", "conv-inline-heic", ".user_uploaded");
  fs.mkdirSync(convDir, { recursive: true });
  const mockBin = fs.mkdtempSync(path.join(tmpBase, "mock-brain-"));
  const emptyBin = fs.mkdtempSync(path.join(tmpBase, "empty-bin-"));
  const dumpLog = path.join(tmpBase, "brain-magick.log");
  fs.writeFileSync(dumpLog, "");
  fs.writeFileSync(path.join(mockBin, "magick"), `#!${process.execPath}
const fs = require("node:fs");
const args = process.argv.slice(2);
fs.appendFileSync(${JSON.stringify(dumpLog)}, JSON.stringify(args) + "\\n");
const out = args[args.length - 1].replace(/^jpg:/, "");
fs.writeFileSync(out, Buffer.from(${JSON.stringify(JPG.toString("base64"))}, "base64"));
`, { mode: 0o755 });

  try {
    const brainHeics = Array.from({ length: 5 }, (_, i) => {
      const f = path.join(convDir, `b${i}.heic`);
      fs.writeFileSync(f, mkFtyp("heic", "mif1", "heic"));
      return fs.realpathSync(f);
    });
    const normalPng = put("after-brain.png", PNG);

    // 1) 有 magick：brain/ HEIC 安全经 safeReadImage -> work/in 转码，绝不把 brain/ 路径传给 magick
    const okBlocks = await inlineImages(`@${brainHeics[0]} @${normalPng}`, ON, { tmpDir: tmpBase, env: { PATH: mockBin } });
    assert.equal(okBlocks.length, 2, "brain/ HEIC 与正常 PNG 应全部内联");
    assert.deepEqual(okBlocks.map((b) => b.source.media_type), ["image/jpeg", "image/png"]);
    const logged = fs.readFileSync(dumpLog, "utf8");
    assert.ok(!logged.includes("brain"), `绝不能把 brain/ 路径传给外部 magick: ${logged}`);
    assert.ok(logged.includes("/in[0]"));

    // 2) 无 magick 降级：5 张 brain/ HEIC 转码失败但绝不饿死第 6 张正常 .png，也不留残留 work 目录
    const workDir = fs.mkdtempSync(path.join(tmpBase, "no-magick-work-"));
    const msg6 = [...brainHeics, normalPng].map((p) => "@" + p).join(" ");
    const degBlocks = await inlineImages(msg6, ON, { tmpDir: workDir, env: { PATH: emptyBin } });
    assert.equal(degBlocks.length, 1, "5 张转不了的 brain/ HEIC 绝不能饿死后面的正常 .png");
    assert.equal(degBlocks[0].source.media_type, "image/png");
    assert.deepEqual(fs.readdirSync(workDir).filter((n) => n.startsWith(".inline-work-")), [], "失败后临时工作目录必须清理干净");
  } finally {
    fs.rmSync(path.join(CFG.home, ".gemini", "antigravity-cli", "brain", "conv-inline-heic"), { recursive: true, force: true });
  }
});

test("shrink 严格环境变量白名单：不含 CCAPP_PRIV_SESS / CCAPP_GW_* / CCAPP_RUN_* / 凭据；支持 AbortSignal 取消", async () => {
  const { inlineImages } = await import("../gw/inlineimg.mjs");
  const heic = put("env-test.heic", mkFtyp("heic", "mif1", "heic"));
  const mockBin = fs.mkdtempSync(path.join(tmpBase, "mock-env-"));
  const envDump = path.join(tmpBase, "env-whitelist.json");
  fs.writeFileSync(path.join(mockBin, "magick"), `#!${process.execPath}
const fs = require("node:fs");
const args = process.argv.slice(2);
fs.writeFileSync(${JSON.stringify(envDump)}, JSON.stringify(process.env));
const out = args[args.length - 1].replace(/^jpg:/, "");
fs.writeFileSync(out, Buffer.from(${JSON.stringify(JPG.toString("base64"))}, "base64"));
`, { mode: 0o755 });

  const bl = await inlineImages(`@${heic}`, ON, {
    tmpDir: tmpBase,
    env: {
      PATH: mockBin,
      LANG: "en_US.UTF-8",
      LC_ALL: "en_US.UTF-8",
      MAGICK_CONFIGURE_PATH: "/opt/magick",
      CCAPP_PRIV_SESS: "secret-priv-sess",
      CCAPP_GW_PORT: "19999",
      CCAPP_GW_PID: "42",
      CCAPP_RUN_ID: "run-99",
      ANTHROPIC_API_KEY: "sk-ant-secret",
      EXTRA_LEAK: "nope",
    },
  });
  assert.equal(bl.length, 1);
  const childEnv = JSON.parse(fs.readFileSync(envDump, "utf8"));
  for (const forbidden of ["CCAPP_PRIV_SESS", "CCAPP_GW_PORT", "CCAPP_GW_PID", "CCAPP_RUN_ID", "ANTHROPIC_API_KEY", "EXTRA_LEAK"]) {
    assert.equal(childEnv[forbidden], undefined, `严禁向 magick 泄露 ${forbidden}`);
  }
  assert.equal(childEnv.LANG, "en_US.UTF-8");
  assert.equal(childEnv.LC_ALL, "en_US.UTF-8");
  assert.equal(childEnv.MAGICK_CONFIGURE_PATH, "/opt/magick");
  assert.equal(childEnv.HOME, childEnv.TMPDIR);

  // AbortSignal：1) 预取消立即返回空且不起子进程
  const slowBin = fs.mkdtempSync(path.join(tmpBase, "mock-slow-"));
  const spawnedFlag = path.join(tmpBase, "slow-spawned.txt");
  fs.writeFileSync(path.join(slowBin, "magick"), `#!${process.execPath}
const fs = require("node:fs");
fs.writeFileSync(${JSON.stringify(spawnedFlag)}, "spawned");
setTimeout(() => {}, 15000);
`, { mode: 0o755 });

  const preAbort = new AbortController();
  preAbort.abort();
  const resPre = await inlineImages(`@${heic}`, ON, { tmpDir: tmpBase, env: { PATH: slowBin }, signal: preAbort.signal });
  assert.deepEqual(resPre, []);
  assert.equal(fs.existsSync(spawnedFlag), false, "预取消的 signal 不应拉起 magick");

  // AbortSignal：2) 运行中取消快速中止子进程并清理 work 目录
  const midAbort = new AbortController();
  const workAbortDir = fs.mkdtempSync(path.join(tmpBase, "abort-work-"));
  const t0 = Date.now();
  setTimeout(() => midAbort.abort(), 80);
  const resMid = await inlineImages(`@${heic}`, ON, { tmpDir: workAbortDir, env: { PATH: slowBin }, signal: midAbort.signal });
  const elapsed = Date.now() - t0;
  assert.deepEqual(resMid, []);
  assert.ok(elapsed < 2000, `AbortSignal 应在 2s 内中止运行中的 magick，实际 ${elapsed}ms`);
  assert.deepEqual(fs.readdirSync(workAbortDir).filter((n) => n.startsWith(".inline-work-")), [], "取消后应清理临时目录");
});

test("中途插话 HEIC 异步解析：run.inject 保持同步返回 boolean、忽略 <system-reminder> 内 @path、主发送与 -32602 降级均保留图片", async () => {
  const { prepareAcpTurnInput } = await import("../gw/run.mjs");
  const { runAcpTurn } = await import("../gw/acp.mjs");
  const { putPathNote, takePathNote } = await import("../gw/pathnote.mjs");

  const heic = put("inject-photo.heic", mkFtyp("heic", "mif1", "heic"));
  const noteImg = put("note-only.png", PNG);
  const mockBin = fs.mkdtempSync(path.join(tmpBase, "mock-inj-"));
  fs.writeFileSync(path.join(mockBin, "magick"), `#!${process.execPath}
const fs = require("node:fs");
const args = process.argv.slice(2);
const out = args[args.length - 1].replace(/^jpg:/, "");
fs.writeFileSync(out, Buffer.from(${JSON.stringify(JPG.toString("base64"))}, "base64"));
`, { mode: 0o755 });

  // 1) syncOnly 默认（deferImages=false）行为 100% 不变
  const defSync = prepareAcpTurnInput(`看 @${noteImg}`, { cwd: dir, P: ON, syncOnly: true });
  assert.equal(Object.hasOwn(defSync, "resolveImages"), false);
  assert.equal(defSync.images.length, 1);

  // 2) deferImages: true 时，<system-reminder> 中的 @path 绝不能被提取为图片
  const sidNote = "sess-defer-note-" + Date.now();
  putPathNote(sidNote, `Reminder mentions @${noteImg}`);
  try {
    const pNoteOnly = prepareAcpTurnInput("纯文字插话", {
      cwd: dir, sessionId: sidNote, P: ON, tmpDir: tmpBase, env: { PATH: mockBin }, syncOnly: true, deferImages: true,
    });
    assert.equal(pNoteOnly.resolveImages, null, "<system-reminder> 内的 @path 绝不能触发 resolveImages");
    assert.ok(pNoteOnly.acpPrompt.includes("<system-reminder>") && pNoteOnly.acpPrompt.includes(`@${noteImg}`));
  } finally {
    takePathNote(sidNote);
  }

  // 3) 端到端 runAcpTurn：run.inject 同步返回 true，且 HEIC 异步转码后随第 2 次 session/prompt 发出（含 -32602 媒体降级仍保留图片）
  const wav = put("inject-aud.wav", Buffer.from("524946462400000057415645666d7420", "hex"));
  const promptLog = path.join(tmpBase, "inject-heic-prompts.jsonl");
  fs.writeFileSync(promptLog, "");
  const sid = "sess-inj-heic-" + Date.now();
  const mockAgy = path.join(tmpBase, "mock-agy-inj-heic.mjs");
  fs.writeFileSync(mockAgy, `#!${process.execPath}
import fs from "node:fs";
import readline from "node:readline";
const rl = readline.createInterface({ input: process.stdin });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
let firstId = null, count = 0;
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  if (!line.trim()) return;
  const m = JSON.parse(line);
  if (m.method === "initialize") return send({ jsonrpc: "2.0", id: m.id, result: { protocolVersion: 1, agentCapabilities: { promptCapabilities: { image: true, audio: true } } } });
  if (m.method === "session/new") return send({ jsonrpc: "2.0", id: m.id, result: { sessionId: ${JSON.stringify(sid)} } });
  if (m.method === "session/set_mode" || m.method === "session/set_config_option") return send({ jsonrpc: "2.0", id: m.id, result: {} });
  if (m.method === "session/prompt") {
    count++;
    fs.appendFileSync(${JSON.stringify(promptLog)}, JSON.stringify(m.params.prompt) + "\\n");
    if (count === 1) {
      firstId = m.id;
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "ready" } } } });
      return;
    }
    if (m.params.prompt.some((b) => b.type === "audio")) {
      return send({ jsonrpc: "2.0", id: m.id, error: { code: -32602, message: "audio rejected" } });
    }
    send({ jsonrpc: "2.0", id: firstId, result: { stopReason: "end_turn" } });
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "got-heic" } } } });
    return send({ jsonrpc: "2.0", id: m.id, result: { stopReason: "end_turn" } });
  }
});
`, { mode: 0o755 });

  const runObj = { id: "r-inj-heic-" + Date.now(), perms: new Map() };
  let injectedRet = null;
  const turnP = runAcpTurn({
    bin: process.execPath, args: [mockAgy], cwd: dir, env: process.env,
    prompt: "首轮", run: runObj, keepAlive: false,
    prepareInject: (it) => {
      const p = prepareAcpTurnInput(it.message, {
        cwd: dir, P: ON, tmpDir: tmpBase, env: { PATH: mockBin }, syncOnly: true, deferImages: true,
      });
      return { displayText: p.displayMsg, promptText: p.acpPrompt, isSlashCmd: p.isSlashCmd, images: p.images, resolveImages: p.resolveImages || null, media: p.media };
    },
    emit: (ev) => {
      if (injectedRet === null && ev.type === "text_delta" && ev.text === "ready") {
        injectedRet = runObj.inject({ message: `插话看图 @${heic} @${wav}`, cid: "cid-heic-1" });
      }
    },
  });
  const res = await turnP;
  assert.equal(injectedRet, true, "run.inject 必须同步返回 boolean true");
  assert.equal(res.ok, true);
  assert.equal(res.injectOutcomes?.["cid-heic-1"], "delivered");
  const prompts = fs.readFileSync(promptLog, "utf8").trim().split("\n").map((l) => JSON.parse(l));
  assert.equal(prompts.length, 3, "应依次发送：首轮、带 HEIC+WAV 的插话、遇 -32602 剥离 WAV 但保留 HEIC 图片的重试");
  assert.deepEqual(prompts[1].map((b) => b.type), ["text", "image", "audio"]);
  assert.equal(prompts[1][1].mimeType, "image/jpeg");
  assert.deepEqual(prompts[2].map((b) => b.type), ["text", "image"], "-32602 降级分支必须继续使用 resolvedImages");
  assert.equal(prompts[2][1].mimeType, "image/jpeg");
});

test("Bug 4 回归：inlineImages/inlineImagesSync 附带原路径，Codex buildCodexTurnInput 按 realpath 去重不重复发图（A->A, AB->AB）", async () => {
  const { inlineImages, inlineImagesSync } = await import("../gw/inlineimg.mjs");
  const { buildCodexTurnInput } = await import("../gw/codex-turn-inputs.mjs");

  const imgA = put("dedupe-a.png", PNG);
  const imgB = put("dedupe-b.jpg", JPG);
  const aliasDir = path.join(tmpBase, "alias-ws-link");
  try { fs.unlinkSync(aliasDir); } catch { /* 清理旧软链 */ }
  fs.symlinkSync(dir, aliasDir);
  const aliasA = path.join(aliasDir, "dedupe-a.png");

  // 1) 单图 A：inlineImages 带出 path -> Codex 只发 1 张（不追加重复 localImage）
  const promptA = `帮我看图 @${imgA}`;
  const inlinedA = await inlineImages(promptA, ON);
  assert.equal(inlinedA.length, 1);
  assert.equal(inlinedA[0].path, fs.realpathSync.native(imgA));
  const itemsA = buildCodexTurnInput(promptA, inlinedA, { cwd: dir, rawPrompt: promptA });
  const imgItemsA = itemsA.filter((it) => it.type === "image" || it.type === "localImage");
  assert.equal(imgItemsA.length, 1, "单图 A 不得重复发送为 AA");
  assert.equal(imgItemsA[0].type, "image");

  // 2) 双图 AB（含 inlineImagesSync）：只发 2 张
  const promptAB = `对比这两张 @${imgA} @${imgB}`;
  const inlinedAB = inlineImagesSync(promptAB, ON);
  assert.equal(inlinedAB.length, 2);
  const itemsAB = buildCodexTurnInput(promptAB, inlinedAB, { cwd: dir, rawPrompt: promptAB });
  const imgItemsAB = itemsAB.filter((it) => it.type === "image" || it.type === "localImage");
  assert.equal(imgItemsAB.length, 2, "双图 AB 不得重复发送为 ABAB");

  // 3) Android /data/user/0 -> /data/data 软链别名场景：images.path 用软链路径、prompt 用真实路径（及反向）均不重复
  const aliasItems = buildCodexTurnInput(
    `对比 @${imgA}`,
    [{ type: "image", path: aliasA, source: { type: "base64", media_type: "image/png", data: PNG.toString("base64") } }],
    { cwd: dir, rawPrompt: `对比 @${imgA}` },
  );
  assert.equal(
    aliasItems.filter((it) => it.type === "image" || it.type === "localImage").length,
    1,
    "软链别名路径与 realpath 指向同一文件时必须去重",
  );
  const aliasMediaItems = buildCodexTurnInput(
    `看 @${aliasA}`,
    [],
    { cwd: dir, rawPrompt: `看 @${aliasA}`, media: [{ kind: "image", mimeType: "image/png", file: imgA, data: PNG.toString("base64") }] },
  );
  assert.equal(
    aliasMediaItems.filter((it) => it.type === "image" || it.type === "localImage").length,
    1,
    "media 图片与软链 @ref 指向同一文件时必须去重",
  );
});
