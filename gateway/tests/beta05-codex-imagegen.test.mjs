// Codnexture 0.3.4-beta05 Item 5: Codex built-in imageGeneration end-to-end regression tests
import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1") {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "beta05-codex-imagegen-")));
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(ownTmp, "home");
  process.env.CCAPP_WORKSPACE = path.join(ownTmp, "work");
  process.env.CCAPP_RUNTIME = path.join(ownTmp, "runtime");
  process.env.CCAPP_TMP = path.join(ownTmp, "tmp");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_RUNTIME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_TMP, { recursive: true });
}

const { CFG } = await import("../gw/config.mjs");
const {
  MAX_BASE64_CHARS,
  MAX_GENERATED_IMAGE_BYTES,
  detectImageExt,
  formatImageGenFailure,
  formatImageGenMarkdown,
  materializeCodexGeneratedImage,
} = await import("../gw/codex-imagegen.mjs");
const {
  createCodexEventState,
  translateCodexNotification,
} = await import("../gw/codex-events.mjs");
const {
  MAX_LINE_BUFFER_BYTES,
  createCodexClient,
} = await import("../gw/codex-client.mjs");
const { buildCodexTurnInput } = await import("../gw/codex-turn-inputs.mjs");
const { buildForbiddenRoots } = await import("../gw/codex-turn-approval.mjs");
const { codexSessionFile, persistCodexTurn } = await import("../gw/codex-store.mjs");
const { readSessionForward } = await import("../gw/transcript.mjs");
const { safeFilePath } = await import("../gw/files.mjs");
const { enrichImageBlocks, peekImageDims } = await import("../gw/native-images.mjs");
const { highlightCode, loadUiBlocksSandbox } = await import("../gw/native.mjs");

const HERE = path.dirname(fileURLToPath(import.meta.url));
const UI_BLOCKS_SRC = fs.readFileSync(path.join(HERE, "..", "gw", "ui-blocks.js"), "utf8");
const uiBlocks = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode, timeout: 100 });

const cleanupPaths = [];
after(() => {
  for (const p of cleanupPaths.reverse()) {
    try { fs.rmSync(p, { recursive: true, force: true }); } catch { /* 清理测试目录失败忽略 */ }
  }
  if (ownTmp) {
    try { fs.rmSync(ownTmp, { recursive: true, force: true }); } catch { /* 清理独立测试根目录失败忽略 */ }
  }
});

function makePng(w = 512, h = 384, seed = 1) {
  const buf = Buffer.alloc(64);
  Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]).copy(buf, 0);
  buf.writeUInt32BE(13, 8);
  buf.write("IHDR", 12, "ascii");
  buf.writeUInt32BE(w, 16);
  buf.writeUInt32BE(h, 20);
  buf[24] = 8;
  buf[25] = 6;
  buf[60] = seed & 0xff;
  return buf;
}

function makeGif(w = 320, h = 240, ver = "89a") {
  const buf = Buffer.alloc(24);
  buf.write(`GIF${ver}`, 0, "ascii");
  buf.writeUInt16LE(w, 6);
  buf.writeUInt16LE(h, 8);
  return buf;
}

function makeJpeg() {
  return Buffer.from([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10, 0x4a, 0x46, 0x49, 0x46, 0xff, 0xd9]);
}

function makeWebp() {
  const buf = Buffer.alloc(20);
  buf.write("RIFF", 0, "ascii");
  buf.writeUInt32LE(12, 4);
  buf.write("WEBP", 8, "ascii");
  buf.write("VP8 ", 12, "ascii");
  return buf;
}

function runLiveReducer(events, { cwd = CFG.workspace, runId = "run_img" } = {}) {
  const liveSt = uiBlocks.createLiveTurnState(runId, cwd, { mergeProse: true });
  let doc = { schemaEpoch: 1, blocks: [] };
  const feed = (ev) => {
    const patches = uiBlocks.reduceLiveEvent(liveSt, ev);
    for (const p of patches) doc = uiBlocks.applyNativePatch(doc, p);
  };
  feed({ type: "run_start", text: "生成图片" });
  for (const ev of events) feed(ev);
  feed({ type: "run_end" });
  return JSON.parse(JSON.stringify(doc.blocks));
}

function proseTextOf(blocks) {
  return blocks
    .filter((b) => b.type === "paragraph" || b.type === "msg_prose")
    .map((b) => String(b.text || ""))
    .join("\n");
}

describe("beta05 Codex built-in imageGeneration", () => {
  it("1. copies private shard savedPath to workspace/uploads/generated, leaves source intact, passes safeFilePath+peekImageDims, and renders identical ImageBlock in live SSE and persisted transcript", async () => {
    const shardDir = path.join(CFG.home, ".codnexture", "shards", "shard_img_01", "home", "generated_images", "thr_e2e_1");
    fs.mkdirSync(shardDir, { recursive: true });
    cleanupPaths.push(path.join(CFG.home, ".codnexture"));

    const pngBuf = makePng(512, 384, 7);
    const shardFile = path.join(shardDir, "call_cat_01.png");
    fs.writeFileSync(shardFile, pngBuf);

    // Confirm raw shard path is blocked by pathguard/files.mjs & peekImageDims
    const blockedCheck = safeFilePath(shardFile);
    assert.ok(blockedCheck.error, "private shard savedPath must be rejected by safeFilePath");
    assert.deepEqual(await peekImageDims(shardFile), { missing: true, width: 0, height: 0 }, "private shard savedPath must be rejected by peekImageDims");

    const state = createCodexEventState({ threadId: "thr_e2e_1", workspace: CFG.workspace });
    const events = [];
    const emit = (e) => events.push(e);

    translateCodexNotification("item/started", {
      threadId: "thr_e2e_1",
      item: { type: "imageGeneration", id: "ig_e2e_1", status: "inProgress", revisedPrompt: "" },
    }, state, emit);

    const startEv = events.find((e) => e.type === "tool_use" && e.id === "ig_e2e_1");
    assert.ok(startEv);
    assert.equal(startEv.input.savedPath, undefined, "started event must not expose private shard path");

    const rawPrompt = "A cozy cat [reading] <books>\nin warm sunlight";
    translateCodexNotification("item/completed", {
      threadId: "thr_e2e_1",
      item: {
        type: "imageGeneration",
        id: "ig_e2e_1",
        status: "completed",
        revisedPrompt: rawPrompt,
        savedPath: shardFile,
        result: null,
        failure: null,
      },
    }, state, emit);

    const resultEv = events.find((e) => e.type === "tool_result" && e.id === "ig_e2e_1");
    assert.ok(resultEv && resultEv.ok === true);
    const matPath = resultEv.text;
    cleanupPaths.push(matPath);

    const expectedDir = path.resolve(CFG.workspace, "uploads", "generated");
    assert.equal(path.dirname(matPath), expectedDir);
    assert.match(path.basename(matPath), /^[A-Za-z0-9_-]+\.png$/);

    // Original shard file must remain untouched
    assert.equal(fs.existsSync(shardFile), true);
    assert.deepEqual(fs.readFileSync(shardFile), pngBuf);

    // Materialized file must be a regular file with exact bytes and pass /api/file + peekImageDims
    const st = fs.lstatSync(matPath);
    assert.equal(st.isSymbolicLink(), false);
    assert.equal(st.isFile(), true);
    assert.deepEqual(fs.readFileSync(matPath), pngBuf);

    const allowedCheck = safeFilePath(matPath);
    assert.ok(!allowedCheck.error && allowedCheck.file, `safeFilePath should allow workspace generated image: ${JSON.stringify(allowedCheck)}`);
    assert.deepEqual(await peekImageDims(matPath), { missing: false, width: 512, height: 384 });

    // Live SSE ui-blocks reducer must emit an ImageBlock
    const liveBlocks = runLiveReducer(events, { runId: "run_e2e_1" });
    const liveImg = liveBlocks.find((b) => b.type === "image");
    assert.ok(liveImg, `live SSE blocks must contain ImageBlock, got: ${JSON.stringify(liveBlocks.map((b) => b.type))}`);
    assert.equal(liveImg.path, matPath);
    assert.equal(liveImg.alt, "A cozy cat reading books in warm sunlight");

    // Persist via codex-store -> reload via transcript.mjs -> itemsToBlocks + enrichImageBlocks
    const sid = `sess_beta05_img_${Date.now()}`;
    persistCodexTurn({
      cwd: CFG.workspace,
      sessionId: sid,
      userText: "帮我画一只晒太阳看书的猫",
      assistantText: state.text,
      thinking: state.thinking,
      tools: [...state.tools.values()],
      segments: state.segments,
      model: "gpt-5.4",
    });
    const sessFile = codexSessionFile(CFG.workspace, sid);
    cleanupPaths.push(sessFile);

    const page = await readSessionForward(sessFile, { after: 0, limit: 50 });
    const historyRes = uiBlocks.itemsToBlocks(page.items, { pageKey: "hist_e2e_1", cwd: CFG.workspace, mergeProse: true });
    const historyBlocks = JSON.parse(JSON.stringify(historyRes.blocks));
    await enrichImageBlocks(historyBlocks);

    const histImg = historyBlocks.find((b) => b.type === "image");
    assert.ok(histImg, "reloaded transcript blocks must contain ImageBlock");
    assert.equal(histImg.path, liveImg.path);
    assert.equal(histImg.alt, liveImg.alt);
    assert.equal(histImg.missing, false);
    assert.equal(histImg.width, 512);
    assert.equal(histImg.height, 384);
  });

  it("2. falls back to base64 item.result for PNG (with data URI prefix) and GIF when savedPath is absent/missing", async () => {
    assert.equal(detectImageExt(makePng()), "png");
    assert.equal(detectImageExt(makeGif(10, 10, "87a")), "gif");
    assert.equal(detectImageExt(makeGif(10, 10, "89a")), "gif");
    assert.equal(detectImageExt(makeJpeg()), "jpg");
    assert.equal(detectImageExt(makeWebp()), "webp");
    assert.equal(detectImageExt(Buffer.from("not an image")), null);

    const pngBuf = makePng(256, 256, 2);
    const pngB64 = `data:image/png;base64,\n${pngBuf.toString("base64").slice(0, 16)}\n${pngBuf.toString("base64").slice(16)}`;
    const gifBuf = makeGif(320, 240, "89a");

    const state = createCodexEventState({ threadId: "thr_b64", workspace: CFG.workspace });
    const events = [];

    translateCodexNotification("item/completed", {
      threadId: "thr_b64",
      item: { type: "imageGeneration", id: "ig_png_b64", status: "completed", revisedPrompt: "Neon skyline", result: pngB64 },
    }, state, (e) => events.push(e));

    translateCodexNotification("item/completed", {
      threadId: "thr_b64",
      item: {
        type: "imageGeneration",
        id: "ig_gif_b64",
        status: "completed",
        revisedPrompt: "Spinning star",
        savedPath: path.join(CFG.home, "nonexistent-dir", "missing.gif"),
        result: gifBuf.toString("base64"),
      },
    }, state, (e) => events.push(e));

    const pngRes = events.find((e) => e.type === "tool_result" && e.id === "ig_png_b64");
    const gifRes = events.find((e) => e.type === "tool_result" && e.id === "ig_gif_b64");
    assert.ok(pngRes?.text?.endsWith(".png"));
    assert.ok(gifRes?.text?.endsWith(".gif"));
    cleanupPaths.push(pngRes.text, gifRes.text);

    assert.deepEqual(await peekImageDims(pngRes.text), { missing: false, width: 256, height: 256 });
    assert.deepEqual(await peekImageDims(gifRes.text), { missing: false, width: 320, height: 240 });

    const liveBlocks = runLiveReducer(events, { runId: "run_b64" });
    const imgs = liveBlocks.filter((b) => b.type === "image");
    assert.equal(imgs.length, 2);
    assert.equal(imgs[0].path, pngRes.text);
    assert.equal(imgs[1].path, gifRes.text);
  });

  it("3. rejects symlinks (source & target), non-image magic bytes, and > 32 MiB payloads", () => {
    const tmp = fs.mkdtempSync(path.join(CFG.workspace, "img-sec-"));
    cleanupPaths.push(tmp);

    // 3a. Source symlink rejection
    const realPng = path.join(tmp, "real.png");
    const symPng = path.join(tmp, "link.png");
    fs.writeFileSync(realPng, makePng(64, 64, 9));
    fs.symlinkSync(realPng, symPng);

    const symRes = materializeCodexGeneratedImage({ savedPath: symPng }, { workspace: CFG.workspace, threadId: "t_sec", itemId: "sym" });
    assert.equal(symRes.ok, false);
    assert.equal(symRes.reason, "symlink_rejected");

    // 3b. Target output symlink rejection
    const targetBuf = makePng(80, 80, 11);
    const first = materializeCodexGeneratedImage(
      { result: targetBuf.toString("base64") },
      { workspace: CFG.workspace, threadId: "t_out", itemId: "symout" },
    );
    assert.equal(first.ok, true);
    const decoy = path.join(tmp, "decoy.txt");
    fs.writeFileSync(decoy, "DO_NOT_OVERWRITE");
    fs.unlinkSync(first.path);
    fs.symlinkSync(decoy, first.path);
    cleanupPaths.push(first.path);

    const outSymRes = materializeCodexGeneratedImage(
      { result: targetBuf.toString("base64") },
      { workspace: CFG.workspace, threadId: "t_out", itemId: "symout" },
    );
    assert.equal(outSymRes.ok, false);
    assert.equal(outSymRes.reason, "output_symlink_rejected");
    assert.equal(fs.readFileSync(decoy, "utf8"), "DO_NOT_OVERWRITE");

    // 3c. Non-image magic bytes (both file & base64)
    const fakeFile = path.join(tmp, "fake.png");
    fs.writeFileSync(fakeFile, "<html><body>not a png</body></html>");
    const fakeFileRes = materializeCodexGeneratedImage({ savedPath: fakeFile }, { workspace: CFG.workspace, threadId: "t_sec", itemId: "fake1" });
    assert.equal(fakeFileRes.ok, false);
    assert.equal(fakeFileRes.reason, "invalid_image_magic");

    const fakeB64Res = materializeCodexGeneratedImage(
      { result: Buffer.from("plain text pretending to be png").toString("base64") },
      { workspace: CFG.workspace, threadId: "t_sec", itemId: "fake2" },
    );
    assert.equal(fakeB64Res.ok, false);
    assert.equal(fakeB64Res.reason, "invalid_image_magic");

    // 3d. > 32 MiB file (sparse file, instant)
    const bigFile = path.join(tmp, "huge.png");
    const fd = fs.openSync(bigFile, "w");
    try {
      fs.writeSync(fd, makePng(100, 100, 3));
      fs.ftruncateSync(fd, MAX_GENERATED_IMAGE_BYTES + 1);
    } finally {
      fs.closeSync(fd);
    }
    const bigFileRes = materializeCodexGeneratedImage({ savedPath: bigFile }, { workspace: CFG.workspace, threadId: "t_sec", itemId: "big1" });
    assert.equal(bigFileRes.ok, false);
    assert.equal(bigFileRes.reason, "image_too_large");

    // 3e. > 32 MiB base64 payload
    const bigB64 = "A".repeat(Math.ceil(((MAX_GENERATED_IMAGE_BYTES + 12) * 4) / 3));
    const bigB64Res = materializeCodexGeneratedImage({ result: bigB64 }, { workspace: CFG.workspace, threadId: "t_sec", itemId: "big2" });
    assert.equal(bigB64Res.ok, false);
    assert.ok(bigB64Res.reason === "image_too_large" || bigB64Res.reason === "base64_too_large");

    const overCharCapRes = materializeCodexGeneratedImage(
      { result: "A".repeat(MAX_BASE64_CHARS + 32) },
      { workspace: CFG.workspace, threadId: "t_sec", itemId: "big3" },
    );
    assert.equal(overCharCapRes.ok, false);
    assert.equal(overCharCapRes.reason, "base64_too_large");
  });

  it("4. deduplicates duplicate item/completed notifications with the same id", () => {
    const pngBuf = makePng(128, 128, 15);
    const state = createCodexEventState({ threadId: "thr_dup", workspace: CFG.workspace });
    const events = [];
    const payload = {
      threadId: "thr_dup",
      item: { type: "imageGeneration", id: "ig_dup_1", status: "completed", revisedPrompt: "Minimal logo", result: pngBuf.toString("base64") },
    };

    translateCodexNotification("item/completed", payload, state, (e) => events.push(e));
    translateCodexNotification("item/completed", payload, state, (e) => events.push(e));

    const toolResEvs = events.filter((e) => e.type === "tool_result" && e.id === "ig_dup_1");
    const textDeltaEvs = events.filter((e) => e.type === "text_delta" && e.itemId === "ig_dup_1");
    assert.equal(toolResEvs.length, 1);
    assert.equal(textDeltaEvs.length, 1);
    cleanupPaths.push(toolResEvs[0].text);

    const occurrences = state.text.split(toolResEvs[0].text).length - 1;
    assert.equal(occurrences, 1, "materialized image markdown must appear only once");
  });

  it("5. formats usageLimitExceeded and structured failures into friendly redacted messages", () => {
    const withSec = formatImageGenFailure({ type: "usageLimitExceeded", limitId: "image_gen", resetsAt: 1797600000 });
    assert.match(withSec, /^生图额度已用完（重置时间：\d{4}-\d{2}-\d{2} \d{2}:\d{2}）$/);

    const withMs = formatImageGenFailure({ type: "usage_limit_exceeded", resets_at: 1797600000 * 1000 });
    assert.equal(withMs, withSec);

    const withoutReset = formatImageGenFailure({ type: "usage_limit_exceeded" });
    assert.equal(withoutReset, "生图额度已用完，请稍后再试");

    const redacted = formatImageGenFailure({ message: "upstream auth failed with sk-proj-1234567890abcdefghijklmnop" });
    assert.ok(!redacted.includes("sk-proj-1234567890"), "secrets inside failure messages must be redacted");

    const state = createCodexEventState({ threadId: "thr_fail", workspace: CFG.workspace });
    const events = [];
    translateCodexNotification("item/started", {
      threadId: "thr_fail",
      item: { type: "imageGeneration", id: "ig_fail_1", status: "inProgress" },
    }, state, (e) => events.push(e));
    translateCodexNotification("item/completed", {
      threadId: "thr_fail",
      item: {
        type: "imageGeneration",
        id: "ig_fail_1",
        status: "failed",
        revisedPrompt: "sunset",
        failure: { type: "usageLimitExceeded", limitId: "image_gen", resetsAt: 1797600000 },
      },
    }, state, (e) => events.push(e));

    const tr = events.find((e) => e.type === "tool_result" && e.id === "ig_fail_1");
    assert.ok(tr);
    assert.equal(tr.ok, false);
    assert.equal(tr.is_error, true);
    assert.equal(tr.text, withSec);
    assert.equal(state.text, "", "failed image generation must not emit markdown image");
  });

  it("6. keeps preceding and following agentMessage prose separate from inline ImageBlock in both live SSE and persisted reload", async () => {
    const pngBuf = makePng(400, 300, 21);
    const state = createCodexEventState({ threadId: "thr_mix", workspace: CFG.workspace });
    const events = [];
    const emit = (e) => events.push(e);

    // Preceding prose with NO trailing newline
    translateCodexNotification("item/agentMessage/delta", {
      threadId: "thr_mix",
      itemId: "msg_before",
      delta: "好的，正在生成插画。",
    }, state, emit);
    translateCodexNotification("item/completed", {
      threadId: "thr_mix",
      item: { type: "agentMessage", id: "msg_before", text: "好的，正在生成插画。" },
    }, state, emit);

    // Image generation (completed directly without item/started to test lead separator in same stream)
    translateCodexNotification("item/completed", {
      threadId: "thr_mix",
      item: {
        type: "imageGeneration",
        id: "ig_mid",
        status: "completed",
        revisedPrompt: "Watercolor mountain lake",
        result: pngBuf.toString("base64"),
      },
    }, state, emit);

    // Following prose
    translateCodexNotification("item/agentMessage/delta", {
      threadId: "thr_mix",
      itemId: "msg_after",
      delta: "插画已画好，如需调整色调请告诉我。",
    }, state, emit);
    translateCodexNotification("item/completed", {
      threadId: "thr_mix",
      item: { type: "agentMessage", id: "msg_after", text: "插画已画好，如需调整色调请告诉我。" },
    }, state, emit);

    const imgTr = events.find((e) => e.type === "tool_result" && e.id === "ig_mid");
    assert.ok(imgTr?.text);
    cleanupPaths.push(imgTr.text);

    // Check markdown helper separator logic directly
    assert.equal(formatImageGenMarkdown("/w/a.png", "", ""), "![AI 生成图片](</w/a.png>)\n\n");
    assert.equal(formatImageGenMarkdown("/w/a.png", "p", "abc"), "\n\n![p](</w/a.png>)\n\n");
    assert.equal(formatImageGenMarkdown("/w/a.png", "p", "abc\n"), "\n![p](</w/a.png>)\n\n");
    assert.equal(formatImageGenMarkdown("/w/a.png", "p", "abc\n\n"), "![p](</w/a.png>)\n\n");

    // Live SSE check
    const liveBlocks = runLiveReducer(events, { runId: "run_mix" });
    const liveImgs = liveBlocks.filter((b) => b.type === "image");
    assert.equal(liveImgs.length, 1);
    assert.equal(liveImgs[0].path, imgTr.text);
    const liveProse = proseTextOf(liveBlocks);
    assert.ok(liveProse.includes("好的，正在生成插画。"));
    assert.ok(liveProse.includes("插画已画好，如需调整色调请告诉我。"));
    assert.ok(!liveProse.includes(imgTr.text), "image markdown must not merge into prose");

    // Persisted JSONL reload check
    const sid = `sess_beta05_mix_${Date.now()}`;
    persistCodexTurn({
      cwd: CFG.workspace,
      sessionId: sid,
      userText: "画一幅山水画",
      assistantText: state.text,
      tools: [...state.tools.values()],
      segments: state.segments,
      model: "gpt-5.4",
    });
    const sessFile = codexSessionFile(CFG.workspace, sid);
    cleanupPaths.push(sessFile);

    const page = await readSessionForward(sessFile, { after: 0, limit: 50 });
    const histBlocks = JSON.parse(JSON.stringify(
      uiBlocks.itemsToBlocks(page.items, { pageKey: "hist_mix", cwd: CFG.workspace, mergeProse: true }).blocks
    ));
    const histImgs = histBlocks.filter((b) => b.type === "image");
    assert.equal(histImgs.length, 1);
    assert.equal(histImgs[0].path, imgTr.text);
    const histProse = proseTextOf(histBlocks);
    assert.ok(histProse.includes("好的，正在生成插画。"));
    assert.ok(histProse.includes("插画已画好，如需调整色调请告诉我。"));
    assert.ok(!histProse.includes(imgTr.text), "reloaded image markdown must not merge into prose");
  });

  it("7. codex-client.mjs raises MAX_LINE_BUFFER_BYTES to 64 MiB and receives an > 16 MiB JSONL notification without CODEX_FRAME_TOO_LARGE", async () => {
    assert.equal(MAX_LINE_BUFFER_BYTES, 64 * 1024 * 1024);

    const BIG_B64_LEN = 18 * 1024 * 1024;
    const mockScript = `
      const readline = require('node:readline');
      const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
      const write = (o) => process.stdout.write(JSON.stringify(o) + '\\n');
      rl.on('line', (line) => {
        if (!line.trim()) return;
        const msg = JSON.parse(line);
        if (msg.method === 'initialize') {
          write({ id: msg.id, result: { userAgent: 'mock-codex/0.179.0' } });
          return;
        }
        if (msg.method === 'mock/emitBigImage') {
          const bigResult = 'A'.repeat(${BIG_B64_LEN});
          write({
            method: 'item/completed',
            params: {
              threadId: 'thr_big_frame',
              item: { type: 'imageGeneration', id: 'ig_big', status: 'completed', result: bigResult }
            }
          });
          write({ id: msg.id, result: { sentBytes: bigResult.length } });
          return;
        }
        if (msg.method === 'mock/ping') {
          write({ id: msg.id, result: { pong: true } });
        }
      });
      rl.on('close', () => process.exit(0));
    `;

    const received = [];
    const client = createCodexClient({
      spawnSpec: { command: process.execPath, args: ["-e", mockScript] },
      onNotification: (method, params) => received.push({ method, params }),
      rpcTimeoutMs: 15_000,
    });

    try {
      await client.initialize();
      const sent = await client.request("mock/emitBigImage", {});
      assert.equal(sent.sentBytes, BIG_B64_LEN);

      const bigNotif = received.find((n) => n.method === "item/completed" && n.params?.item?.id === "ig_big");
      assert.ok(bigNotif, "18 MiB JSONL notification must arrive without being dropped by frame cap");
      assert.equal(bigNotif.params.item.result.length, BIG_B64_LEN);

      // Client must remain healthy after the large frame
      const ping = await client.request("mock/ping", {});
      assert.equal(ping.pong, true);
    } finally {
      await client.close();
    }
  });

  it("8. rejects symlinked uploads dir or uploads/generated dir before writing (output_dir_invalid)", () => {
    const pngB64 = makePng(64, 64, 31).toString("base64");

    // 8a. Symlinked uploads directory -> rejected before creating generated/
    const wsA = fs.mkdtempSync(path.join(os.tmpdir(), "b05-sym-uploads-"));
    const outsideA = fs.mkdtempSync(path.join(os.tmpdir(), "b05-sym-out-a-"));
    cleanupPaths.push(wsA, outsideA);
    fs.symlinkSync(outsideA, path.join(wsA, "uploads"));

    const resA = materializeCodexGeneratedImage({ result: pngB64 }, { workspace: wsA, threadId: "t_symu", itemId: "i1" });
    assert.equal(resA.ok, false);
    assert.equal(resA.reason, "output_dir_invalid");
    assert.equal(fs.existsSync(path.join(outsideA, "generated")), false, "绝不能跟随软链 uploads 在外部建 generated 目录");

    // 8b. Real uploads dir + symlinked uploads/generated -> rejected
    const wsB = fs.mkdtempSync(path.join(os.tmpdir(), "b05-sym-gen-"));
    const outsideB = fs.mkdtempSync(path.join(os.tmpdir(), "b05-sym-out-b-"));
    cleanupPaths.push(wsB, outsideB);
    fs.mkdirSync(path.join(wsB, "uploads"), { recursive: true });
    fs.symlinkSync(outsideB, path.join(wsB, "uploads", "generated"));

    const resB = materializeCodexGeneratedImage({ result: pngB64 }, { workspace: wsB, threadId: "t_symg", itemId: "i2" });
    assert.equal(resB.ok, false);
    assert.equal(resB.reason, "output_dir_invalid");
    assert.deepEqual(fs.readdirSync(outsideB), [], "绝不能向外部软链 generated 目录落盘");
  });

  it("9. handles !mat.ok without savedPath leak, cancelled/declined, generating/inProgress, and flushes think-split before finishTool", () => {
    // 9a. !mat.ok -> failed status, Chinese error with reason, NEVER leaks raw item.savedPath
    const secretSavedPath = path.join(CFG.home, ".codnexture", "private-shard", "secret-dir", "not-found.png");
    const stFail = createCodexEventState({ threadId: "thr_matfail", workspace: CFG.workspace });
    const evFail = [];
    translateCodexNotification("item/completed", {
      threadId: "thr_matfail",
      item: {
        type: "imageGeneration",
        id: "ig_matfail",
        status: "completed",
        revisedPrompt: "missing file",
        savedPath: secretSavedPath,
      },
    }, stFail, (e) => evFail.push(e));
    const trFail = evFail.find((e) => e.type === "tool_result" && e.id === "ig_matfail");
    assert.ok(trFail);
    assert.equal(trFail.ok, false);
    assert.equal(trFail.is_error, true);
    assert.match(trFail.text, /图片保存失败/);
    assert.ok(trFail.text.includes("saved_path_unreadable"), `应包含可读原因码: ${trFail.text}`);
    assert.equal(trFail.text.includes(secretSavedPath), false, "严禁将私有 savedPath 原样暴露到 tool_result");
    assert.equal(stFail.text, "", "落盘失败不得输出 Markdown 图片");

    // 9b. cancelled / canceled / declined -> finishTool cancelled:true, no image emitted
    for (const stName of ["cancelled", "canceled", "declined"]) {
      const stCan = createCodexEventState({ threadId: `thr_${stName}`, workspace: CFG.workspace });
      const evCan = [];
      translateCodexNotification("item/completed", {
        threadId: `thr_${stName}`,
        item: { type: "imageGeneration", id: `ig_${stName}`, status: stName, revisedPrompt: "aborted art" },
      }, stCan, (e) => evCan.push(e));
      const tr = evCan.find((e) => e.type === "tool_result" && e.id === `ig_${stName}`);
      assert.ok(tr, `${stName} 应下发 tool_result`);
      assert.equal(tr.cancelled, true, `${stName} 应标记 cancelled:true`);
      assert.equal(tr.text, "");
      assert.equal(stCan.text, "", `${stName} 不得输出图片`);
    }

    // 9c. generating / inProgress without payload -> ensureToolStart only, no finishTool until real completed arrives
    const stGen = createCodexEventState({ threadId: "thr_gen", workspace: CFG.workspace });
    const evGen = [];
    for (const stName of ["generating", "inProgress", "in_progress"]) {
      translateCodexNotification("item/completed", {
        threadId: "thr_gen",
        item: { type: "imageGeneration", id: "ig_gen_1", status: stName, revisedPrompt: "loading..." },
      }, stGen, (e) => evGen.push(e));
    }
    assert.equal(evGen.filter((e) => e.type === "tool_use" && e.id === "ig_gen_1").length, 1);
    assert.equal(evGen.filter((e) => e.type === "tool_result" && e.id === "ig_gen_1").length, 0, "进行中状态不得提前 finishTool");
    translateCodexNotification("item/completed", {
      threadId: "thr_gen",
      item: { type: "imageGeneration", id: "ig_gen_1", status: "completed", revisedPrompt: "done!", result: makePng(96, 96, 42).toString("base64") },
    }, stGen, (e) => evGen.push(e));
    const genTr = evGen.find((e) => e.type === "tool_result" && e.id === "ig_gen_1");
    assert.ok(genTr && genTr.ok === true);
    cleanupPaths.push(genTr.text);

    // 9d. flushThinkSplit runs BEFORE finishTool so buffered prose precedes tool_result & image markdown
    const stFlush = createCodexEventState({ threadId: "thr_flush", workspace: CFG.workspace });
    const evFlush = [];
    translateCodexNotification("item/agentMessage/delta", {
      threadId: "thr_flush",
      itemId: "msg_pre",
      delta: "先想一下<thi", // 尾部半截标签会暂留在 think splitter 缓冲中，直到 flushThinkSplit 才吐出
    }, stFlush, (e) => evFlush.push(e));
    translateCodexNotification("item/completed", {
      threadId: "thr_flush",
      item: { type: "imageGeneration", id: "ig_flush", status: "completed", revisedPrompt: "flushed", result: makePng(64, 64, 55).toString("base64") },
    }, stFlush, (e) => evFlush.push(e));
    const idxFlushTail = evFlush.findIndex((e) => e.type === "text_delta" && e.text.includes("<thi"));
    const idxToolRes = evFlush.findIndex((e) => e.type === "tool_result" && e.id === "ig_flush");
    assert.ok(idxFlushTail >= 0 && idxToolRes > idxFlushTail, `缓冲尾字必须在 finishTool 之前 flush，事件顺序：${JSON.stringify(evFlush.map((e) => e.type))}`);
    cleanupPaths.push(evFlush[idxToolRes].text);
  });

  it("10. codex-turn-inputs allows <workspace>/uploads/generated/*.png when cwd is on /sdcard while blocking secrets and symlink escapes", () => {
    const genDir = path.resolve(CFG.workspace, "uploads", "generated");
    fs.mkdirSync(genDir, { recursive: true });
    const genImg = path.join(genDir, `sdcard_followup_${Date.now()}.png`);
    fs.writeFileSync(genImg, makePng(64, 64, 61));
    cleanupPaths.push(genImg);

    const envInWs = path.join(CFG.workspace, ".env");
    const authInWs = path.join(CFG.workspace, "auth.json");
    const pemInWs = path.join(CFG.workspace, "private.pem");
    const outsideTarget = path.join(os.tmpdir(), `b05-escape-target-${Date.now()}.png`);
    const symEscape = path.join(genDir, `escape_${Date.now()}.png`);
    fs.writeFileSync(envInWs, "SECRET=1\n");
    fs.writeFileSync(authInWs, "{}\n");
    fs.writeFileSync(pemInWs, "-----BEGIN PRIVATE KEY-----\n");
    fs.writeFileSync(outsideTarget, makePng(32, 32, 62));
    fs.symlinkSync(outsideTarget, symEscape);
    cleanupPaths.push(envInWs, authInWs, pemInWs, outsideTarget, symEscape);

    const sdcardCwd = "/sdcard/my-codex-project";
    const forbidden = buildForbiddenRoots(sdcardCwd, [path.join(CFG.home, ".codex"), path.join(CFG.home, ".codnexture")]);

    // 10a. Follow-up turn referencing @<workspace>/uploads/generated/... via prompt, explicit localImage, and media
    const fromPrompt = buildCodexTurnInput(
      `请基于这张图继续改 @${genImg}`,
      [],
      { cwd: sdcardCwd, forbiddenRoots: forbidden },
    );
    const promptPaths = fromPrompt.filter((x) => x.type === "localImage").map((x) => x.path);
    assert.ok(promptPaths.includes(fs.realpathSync.native(genImg)), `/sdcard cwd 必须允许引用工作区生成图: ${JSON.stringify(promptPaths)}`);

    const fromMedia = buildCodexTurnInput(
      "调整构图",
      [{ type: "localImage", path: genImg }],
      {
        cwd: sdcardCwd,
        forbiddenRoots: forbidden,
        media: [{ kind: "image", file: genImg, mimeType: "image/png" }],
      },
    );
    assert.ok(fromMedia.some((x) => x.type === "localImage" && x.path === path.resolve(genImg)));

    // 10b. Secrets and symlink escapes inside workspace must STILL be blocked
    const blockedCases = [
      envInWs,
      authInWs,
      pemInWs,
      path.join(CFG.workspace, ".credentials.json"),
      path.join(CFG.workspace, ".ssh", "id_rsa"),
      path.join(CFG.home, ".codex", "auth.json"),
      symEscape,
    ];
    const blockedInput = buildCodexTurnInput(
      "try blocked",
      blockedCases.map((p) => ({ type: "localImage", path: p })),
      { cwd: sdcardCwd, forbiddenRoots: forbidden },
    );
    assert.deepEqual(blockedInput.filter((x) => x.type === "localImage"), [], "敏感文件与逃逸工作区软链必须全部拦截");
  });

  it("11. codex-client incremental chunk buffer handles multi-chunk frames and drops oversized frames then recovers", async () => {
    const mockScript = `
      const readline = require('node:readline');
      const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
      const write = (o) => process.stdout.write(JSON.stringify(o) + '\\n');
      rl.on('line', (line) => {
        if (!line.trim()) return;
        const msg = JSON.parse(line);
        if (msg.method === 'initialize') { write({ id: msg.id, result: { ok: true } }); return; }
        if (msg.method === 'mock/chunked') {
          const payload = JSON.stringify({ method: 'item/completed', params: { item: { id: 'chk1', data: 'X'.repeat(1600) } } }) + '\\n';
          for (let i = 0; i < payload.length; i += 257) process.stdout.write(payload.slice(i, i + 257));
          write({ id: msg.id, result: { ok: true } });
          return;
        }
        if (msg.method === 'mock/oversize') {
          const huge = '{"junk":"' + 'Z'.repeat(5000) + '"}\\n' + JSON.stringify({ method: 'item/completed', params: { item: { id: 'after_over' } } }) + '\\n';
          process.stdout.write(huge.slice(0, 2600));
          setTimeout(() => process.stdout.write(huge.slice(2600)), 10);
          return;
        }
        if (msg.method === 'mock/ping') { write({ id: msg.id, result: { alive: true } }); }
      });
      rl.on('close', () => process.exit(0));
    `;
    const received = [];
    const client = createCodexClient({
      spawnSpec: { command: process.execPath, args: ["-e", mockScript] },
      maxLineBufferBytes: 2048,
      onNotification: (method, params) => received.push({ method, params }),
      rpcTimeoutMs: 5000,
    });
    try {
      await client.initialize();
      const chk = await client.request("mock/chunked", {});
      assert.equal(chk.ok, true);
      const chkNotif = received.find((n) => n.params?.item?.id === "chk1");
      assert.equal(chkNotif?.params?.item?.data?.length, 1600, "多块拼接合法帧必须完整解析");
      let afterOverResolve = null;
      const afterOverPromise = new Promise((resolve) => { afterOverResolve = resolve; });
      client.addNotificationListener((_m, params) => {
        if (params?.item?.id === "after_over") afterOverResolve?.();
      });
      await assert.rejects(() => client.request("mock/oversize", {}), (err) => err?.code === "CODEX_FRAME_TOO_LARGE");
      // Wait for oversized tail chunk + recovery frame before issuing subsequent ping
      await Promise.race([afterOverPromise, new Promise((_, rej) => setTimeout(() => rej(new Error("timeout waiting after_over")), 3000))]);
      const pong = await client.request("mock/ping", {});
      assert.equal(pong.alive, true);
      assert.ok(received.some((n) => n.params?.item?.id === "after_over"), "超限帧丢弃至换行后必须恢复接收后续合法帧");
    } finally {
      await client.close();
    }
  });
});
