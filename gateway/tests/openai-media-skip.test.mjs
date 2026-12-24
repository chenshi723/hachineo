import "../gw/config.mjs";
import test, { after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { CFG } from "../gw/config.mjs";
import { prepareAcpTurnInput } from "../gw/run.mjs";

const workDir = fs.mkdtempSync(path.join(CFG.workspace, "openai-media-skip-"));

after(() => {
  fs.rmSync(workDir, { recursive: true, force: true });
});

function writeFixture(name, buf) {
  const p = path.join(workDir, name);
  fs.writeFileSync(p, buf);
  return p;
}

test("prepareAcpTurnInput skips prepareMediaRefs for protocol=openai while preserving @path and image inlining", async () => {
  const mp4 = writeFixture("clip.mp4", Buffer.from("000000186674797069736f6d0000020069736f6d69736f32", "hex"));
  const png = writeFixture("pic.png", Buffer.concat([Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]), Buffer.alloc(16)]));
  const P_OA_NO_IMG = { id: "oa", protocol: "openai", inlineImages: false };
  const P_OA_WITH_IMG = { id: "oa", protocol: "openai", inlineImages: true };

  // 1. Existing valid .mp4 under workspace with inlineImages=false (async & syncOnly)
  const msgExisting = `检查视频 @${mp4}`;
  const prepAsync = await prepareAcpTurnInput(msgExisting, { cwd: workDir, P: P_OA_NO_IMG, syncOnly: false });
  assert.deepEqual(prepAsync.media, [], "async: openai 协议必须跳过 prepareMediaRefs");
  assert.deepEqual(prepAsync.images, []);
  assert.ok(prepAsync.acpPrompt.includes(`@${mp4}`), "async: acpPrompt 必须原样保留 @path");
  assert.ok(prepAsync.displayMsg.includes(`@${mp4}`), "async: displayMsg 必须原样保留 @path");

  const prepSync = prepareAcpTurnInput(msgExisting, { cwd: workDir, P: P_OA_NO_IMG, syncOnly: true });
  assert.deepEqual(prepSync.media, [], "syncOnly: openai 协议必须跳过 prepareMediaRefs");
  assert.deepEqual(prepSync.images, []);
  assert.ok(prepSync.acpPrompt.includes(`@${mp4}`), "syncOnly: acpPrompt 必须原样保留 @path");

  // 2. Literal @/path/to/clip.mp4 path check (async & syncOnly)
  const msgLiteral = "请看 @/path/to/clip.mp4";
  const litAsync = await prepareAcpTurnInput(msgLiteral, { cwd: workDir, P: P_OA_NO_IMG, syncOnly: false });
  assert.deepEqual(litAsync.media, []);
  assert.ok(litAsync.acpPrompt.includes("@/path/to/clip.mp4"));

  const litSync = prepareAcpTurnInput(msgLiteral, { cwd: workDir, P: P_OA_NO_IMG, syncOnly: true });
  assert.deepEqual(litSync.media, []);
  assert.ok(litSync.acpPrompt.includes("@/path/to/clip.mp4"));

  // 3. inlineImages=true still inlines supported PNG images while skipping .mp4 media refs
  const msgMixed = `看图和视频 @${png} @${mp4}`;
  const mixAsync = await prepareAcpTurnInput(msgMixed, { cwd: workDir, P: P_OA_WITH_IMG, syncOnly: false });
  assert.deepEqual(mixAsync.media, [], "async: openai 协议即使 inlineImages=true 也必须跳过 prepareMediaRefs");
  assert.equal(mixAsync.images.length, 1, "async: openai 协议应保留 wantsInline 图片内联");
  assert.equal(mixAsync.images[0].source?.media_type, "image/png");
  assert.ok(mixAsync.acpPrompt.includes(`@${mp4}`));

  const mixSync = prepareAcpTurnInput(msgMixed, { cwd: workDir, P: P_OA_WITH_IMG, syncOnly: true });
  assert.deepEqual(mixSync.media, [], "syncOnly: openai 协议即使 inlineImages=true 也必须跳过 prepareMediaRefs");
  assert.equal(mixSync.images.length, 1, "syncOnly: openai 协议应保留 wantsInline 图片内联");
  assert.equal(mixSync.images[0].source?.media_type, "image/png");
  assert.ok(mixSync.acpPrompt.includes(`@${mp4}`));

  // 4. Case-insensitive / padded protocol=" OpenAI " also skips prepareMediaRefs
  const caseAsync = await prepareAcpTurnInput(msgExisting, { cwd: workDir, P: { id: "oa", protocol: " OpenAI ", inlineImages: false }, syncOnly: false });
  assert.deepEqual(caseAsync.media, [], "async: 大小写/空白 openai 协议也必须跳过 prepareMediaRefs");
});

test("prepareAcpTurnInput keeps prepareMediaRefs active for non-openai providers", async () => {
  const mp4 = writeFixture("ag-clip.mp4", Buffer.from("000000186674797069736f6d0000020069736f6d69736f32", "hex"));
  const pdf = writeFixture("ag-doc.pdf", Buffer.from("%PDF-1.4\n%%EOF\n"));
  const P_AG = { id: "ag", protocol: "antigravity" };
  const msg = `查看 @${mp4} 与 @${pdf}`;

  const prepAsync = await prepareAcpTurnInput(msg, { cwd: workDir, P: P_AG, syncOnly: false });
  assert.deepEqual(prepAsync.media, [
    { lazy: true, file: fs.realpathSync(mp4) },
    { lazy: true, file: fs.realpathSync(pdf) },
  ], "async: 非 openai 协议必须照常调用 prepareMediaRefs 返回 lazy 引用");

  const prepSync = prepareAcpTurnInput(msg, { cwd: workDir, P: P_AG, syncOnly: true });
  assert.deepEqual(prepSync.media, [
    { lazy: true, file: fs.realpathSync(mp4) },
    { lazy: true, file: fs.realpathSync(pdf) },
  ], "syncOnly: 非 openai 协议必须照常调用 prepareMediaRefs 返回 lazy 引用");

  const slashPrep = await prepareAcpTurnInput(`/compact @${mp4}`, { cwd: workDir, P: P_AG, syncOnly: false });
  assert.equal(slashPrep.isSlashCmd, true);
  assert.deepEqual(slashPrep.media, [], "斜杠命令不得解析媒体");
});
