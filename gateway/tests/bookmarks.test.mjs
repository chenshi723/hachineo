// 书签（gw/bookmarks.mjs）：历史条目带 uuid、从某一页起点往后找行首、刚答完的回复按正文开头从文件尾认领
import "../gw/config.mjs";   // 放最前：没走 scripts/test.mjs（没有临时 home）就在这里拦下，下面一行都不跑
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { execFileSync } from "node:child_process";
import { Readable } from "node:stream";
import { CFG, PATHS } from "../gw/config.mjs";
import { findLineOffset, lineHas, readSessionForward, readSessionPage, transcriptItems } from "../gw/transcript.mjs";
import { claimTail, exportBookmarksMarkdown, routeBookmarks } from "../gw/bookmarks.mjs";
import { fsTypeOfPath } from "../gw/bookmarks-export.mjs";
import { bindBusQueuePort } from "../gw/bus.mjs";
import { loadUiBlocksSandbox, routeNative } from "../gw/native.mjs";
import { isExportArtifact } from "../gw/pathguard.mjs";
import { deleteMessage, getOrphanHeads, getSessionEditSnapshot, undoDelete } from "../gw/sessionops.mjs";
import { rewriteCwd } from "../gw/sessionops-edits.mjs";
import { rewindTurn } from "../gw/session-fork.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const DIR = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "bookmarks-"));
const UI_BLOCKS_SRC = fs.readFileSync(new URL("../gw/ui-blocks.js", import.meta.url), "utf8");
bindBusQueuePort({ flushPending: () => {}, replayableRuns: () => [], snapshot: () => ({ runs: [], queue: [] }) });

function build(n) {
  const lines = [], ids = [];
  for (let i = 0; i < n; i++) {
    const u = { type: "user", uuid: crypto.randomUUID(), message: { role: "user", content: `问题 ${i}` } };
    const a = { type: "assistant", uuid: crypto.randomUUID(), message: { role: "assistant", content: [{ type: "text", text: `回答 ${i}\n\n第二段 ${i}` }] } };
    lines.push(u, a); ids.push([u.uuid, a.uuid]);
  }
  const file = path.join(DIR, crypto.randomUUID() + ".jsonl");
  fs.writeFileSync(file, lines.map((l) => JSON.stringify(l)).join("\n") + "\n");
  return { file, ids, lines };
}

function callRoute(router, method, urlPath, bodyObj = null, extraHeaders = {}) {
  const u = new URL("http://127.0.0.1" + urlPath);
  const raw = bodyObj == null ? "" : JSON.stringify(bodyObj);
  const req = Object.assign(
    Readable.from(raw ? [Buffer.from(raw, "utf8")] : []),
    { method, headers: { "content-type": "application/json", ...extraHeaders } },
  );
  let status = 0, payload = null;
  const res = {
    req,
    writeHead(code) { status = code; },
    end(buf) { payload = buf ? JSON.parse(buf.toString("utf8")) : null; },
  };
  return router(req, res, u, u.pathname).then(() => ({ status, json: payload }));
}

test("提问和回复正文都带上 uuid", () => {
  const { lines } = build(1);
  assert.equal(transcriptItems(lines[0])[0].uuid, lines[0].uuid);
  assert.equal(transcriptItems(lines[1])[0].uuid, lines[1].uuid);
});

test("findLineOffset 从给定行首往后找，结果和从头找一致；起点在目标之后就找不到", async () => {
  const { file, ids } = build(40);
  const target = ids[37][1];
  const full = await findLineOffset(file, target);
  assert.ok(full > 0);
  const page = await readSessionPage(file, { limit: 10 });
  assert.ok(page.cursor > 0 && page.cursor < full);
  assert.equal(await findLineOffset(file, target, page.cursor), full);
  assert.equal(await findLineOffset(file, ids[0][0], page.cursor), -1);
  const line = fs.readFileSync(file).subarray(full).toString("utf8").split("\n")[0];
  assert.equal(JSON.parse(line).uuid, target);
});

test("claimTail 认领最后一条开头相同的回复，角色不同不算", async () => {
  const { file, ids } = build(5);
  const r = await claimTail(file, "assistant", "回答 3");
  assert.equal(r.uuid, ids[3][1]);
  assert.equal(r.off, await findLineOffset(file, ids[3][1]));
  assert.equal(await claimTail(file, "user", "回答 3"), null);
  assert.equal((await claimTail(file, "user", "问题 4")).uuid, ids[4][0]);
  assert.equal(await claimTail(file, "assistant", ""), null);
});

test("工具前置 + 多段正文助手回复：itemsToBlocks 保留首正文 uuid，claimTail 跨段认领一致", async () => {
  const u1 = crypto.randomUUID(), t1 = crypto.randomUUID(), tr1 = crypto.randomUUID();
  const aSeg1 = crypto.randomUUID(), t2 = crypto.randomUUID(), tr2 = crypto.randomUUID(), aSeg2 = crypto.randomUUID();
  const u2 = crypto.randomUUID(), aDup1 = crypto.randomUUID(), t3 = crypto.randomUUID(), tr3 = crypto.randomUUID(), aDup2 = crypto.randomUUID();
  const seg1 = "找到了！你的照片在旧目录里，我现在把它们搬进新项目目录。";
  const seg2 = "搞定！已经把所有相关内容搬到「新项目」目录里了，包括原图、渲染结果和配置文件。";
  const rows = [
    { type: "user", uuid: u1, cwd: CFG.workspace, message: { role: "user", content: "把文件搬到新项目" } },
    { type: "assistant", uuid: t1, message: { role: "assistant", content: [{ type: "tool_use", id: "call_1", name: "Bash", input: { command: "ls" } }] } },
    { type: "user", uuid: tr1, message: { role: "user", content: [{ type: "tool_result", tool_use_id: "call_1", content: "ok" }] } },
    { type: "assistant", uuid: aSeg1, message: { role: "assistant", content: [{ type: "text", text: seg1 }] } },
    { type: "assistant", uuid: t2, message: { role: "assistant", content: [{ type: "tool_use", id: "call_2", name: "Bash", input: { command: "mv a b" } }] } },
    { type: "user", uuid: tr2, message: { role: "user", content: [{ type: "tool_result", tool_use_id: "call_2", content: "moved" }] } },
    { type: "assistant", uuid: aSeg2, message: { role: "assistant", content: [{ type: "text", text: seg2 }] } },
    // 第二轮同样开头的多段回复，用于校验 nth 跳过计数
    { type: "user", uuid: u2, cwd: CFG.workspace, message: { role: "user", content: "再来一次" } },
    { type: "assistant", uuid: aDup1, message: { role: "assistant", content: [{ type: "text", text: seg1 }] } },
    { type: "assistant", uuid: t3, message: { role: "assistant", content: [{ type: "tool_use", id: "call_3", name: "Bash", input: { command: "echo hi" } }] } },
    { type: "user", uuid: tr3, message: { role: "user", content: [{ type: "tool_result", tool_use_id: "call_3", content: "hi" }] } },
    { type: "assistant", uuid: aDup2, message: { role: "assistant", content: [{ type: "text", text: seg2 }] } },
  ];
  const file = path.join(DIR, crypto.randomUUID() + ".jsonl");
  fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join("\n") + "\n");

  const items = rows.flatMap((r) => transcriptItems(r));
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC);
  const conv = mod.itemsToBlocks(items, { pageKey: "o0", mergeProse: true, cwd: CFG.workspace });
  const footers = conv.blocks.filter((b) => b.type === "msg_footer" && b.role === "assistant");
  assert.equal(footers.length, 2);
  assert.equal(footers[0].msgId, `a:${aSeg1}`, "以 tool_use 开头的助手轮次必须绑定首段正文 uuid");
  assert.equal(footers[1].msgId, `a:${aDup1}`);

  const head200 = `${seg1}\n\n${seg2}`.slice(0, 200);
  const hitLatest = await claimTail(file, "assistant", head200, 0);
  assert.equal(hitLatest?.uuid, aDup1, "nth=0 应认领较新的多段回复首正文 uuid");
  const hitEarlier = await claimTail(file, "assistant", head200, 1);
  assert.equal(hitEarlier?.uuid, aSeg1, "nth=1 应跳过较新轮次认领上一轮首正文 uuid");
  assert.equal(hitEarlier?.off, await findLineOffset(file, aSeg1));
});

test("尾页书签锚点自动向前补齐前置上下文，且 /api/bookmarks/export 导出完整正文 Markdown", async () => {
  const projDir = path.join(PATHS.projects, "-bm-tail-export");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = crypto.randomUUID();
  const file = path.join(projDir, `${sid}.jsonl`);

  const rows = [];
  let lastAsstUuid = "", firstMultiUuid = "";
  const segA = "第一段短正文，不足两百字。";
  const segB = "第二段完整正文：" + "包含详细步骤与代码说明。".repeat(12);
  for (let i = 0; i < 6; i++) {
    rows.push({ type: "user", sessionId: sid, uuid: crypto.randomUUID(), cwd: CFG.workspace, message: { role: "user", content: `轮次提问 ${i}` } });
    if (i === 4) {
      firstMultiUuid = crypto.randomUUID();
      rows.push({ type: "assistant", sessionId: sid, uuid: crypto.randomUUID(), message: { role: "assistant", content: [{ type: "tool_use", id: "c_exp", name: "Bash", input: { command: "pwd" } }] } });
      rows.push({ type: "user", sessionId: sid, uuid: crypto.randomUUID(), message: { role: "user", content: [{ type: "tool_result", tool_use_id: "c_exp", content: "/ws" }] } });
      rows.push({ type: "assistant", sessionId: sid, uuid: firstMultiUuid, message: { role: "assistant", content: [{ type: "text", text: segA }] } });
      rows.push({ type: "assistant", sessionId: sid, uuid: crypto.randomUUID(), message: { role: "assistant", content: [{ type: "text", text: segB }] } });
    } else {
      const aUuid = crypto.randomUUID();
      if (i === 5) lastAsstUuid = aUuid;
      rows.push({ type: "assistant", sessionId: sid, uuid: aUuid, message: { role: "assistant", content: [{ type: "text", text: `轮次回答 ${i}` }] } });
    }
  }
  fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join("\n") + "\n");

  try {
    // 1) 尾页最后一条回复加书签后按 anchor+off 跳转：应补齐前置轮次，不孤悬单条回复
    const lastOff = await findLineOffset(file, lastAsstUuid);
    const anc = await callRoute(routeNative, "GET", `/api/native/session/${sid}?anchor=${lastAsstUuid}&off=${lastOff}&limit=120`);
    assert.equal(anc.status, 200);
    assert.equal(anc.json.anchored, true);
    assert.equal(anc.json.hasMoreNewer, false);
    assert.ok(anc.json.blocks.some((b) => b.msgId === `a:${lastAsstUuid}`), "尾页锚点应包含最后一条书签回复");
    assert.ok(anc.json.blocks.some((b) => String(b.text || "").includes("轮次提问 0")), "尾页锚点应向前补齐前置上下文");

    // 2) 添加多段回复书签并调用 POST /api/bookmarks/export 导出完整正文 Markdown
    const add1 = await callRoute(routeBookmarks, "POST", "/api/bookmarks", {
      session: sid, role: "assistant", head: `${segA}\n\n${segB}`.slice(0, 200), excerpt: segA,
    });
    assert.equal(add1.status, 200);
    assert.equal(add1.json.item.uuid, firstMultiUuid);

    const add2 = await callRoute(routeBookmarks, "POST", "/api/bookmarks", {
      session: sid, uuid: lastAsstUuid, role: "assistant", excerpt: "轮次回答 5",
    });
    assert.equal(add2.status, 200);

    const emptyExp = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: [] });
    assert.equal(emptyExp.status, 400);

    const exp = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", {
      ids: [add1.json.item.id, add2.json.item.id],
    });
    assert.equal(exp.status, 200);
    assert.equal(exp.json.ok, true);
    assert.equal(exp.json.count, 2);
    assert.match(exp.json.file, /bookmarks-\d{8}-\d{6}(?:-\d+)?\.md$/);
    const md = fs.readFileSync(exp.json.file, "utf8");
    assert.ok(md.includes("## 轮次提问 0"), "导出 Markdown 应按会话标题分组");
    assert.ok(md.includes(segA) && md.includes(segB), "导出 Markdown 应包含跨工具多段助手回复的完整正文");
    assert.ok(md.includes("轮次回答 5"), "导出 Markdown 应包含第二条选中书签的完整正文");
    assert.equal(typeof exportBookmarksMarkdown, "function");
  } finally {
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("书签导出跨超长工具链（>80 items）完整采集正文，且空正文书签绝不跨轮次泄漏下一轮回答", async () => {
  const projDir = path.join(PATHS.projects, "-bm-export-boundary");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = crypto.randomUUID();
  const file = path.join(projDir, `${sid}.jsonl`);

  const toolOnlyUuid = crypto.randomUUID();
  const nextReplyUuid = crypto.randomUUID();
  const longStartUuid = crypto.randomUUID();
  const rows = [
    { type: "user", sessionId: sid, uuid: crypto.randomUUID(), cwd: CFG.workspace, message: { role: "user", content: "边界测试会话" } },
    { type: "assistant", sessionId: sid, uuid: toolOnlyUuid, message: { role: "assistant", content: [{ type: "tool_use", id: "c_only", name: "Bash", input: { command: "true" } }] } },
    { type: "user", sessionId: sid, uuid: crypto.randomUUID(), message: { role: "user", content: [{ type: "tool_result", tool_use_id: "c_only", content: "ok" }] } },
    { type: "user", sessionId: sid, uuid: crypto.randomUUID(), cwd: CFG.workspace, message: { role: "user", content: "下一轮问题" } },
    { type: "assistant", sessionId: sid, uuid: nextReplyUuid, message: { role: "assistant", content: [{ type: "text", text: "绝不能泄漏给上一轮的密文回答" }] } },
    { type: "user", sessionId: sid, uuid: crypto.randomUUID(), cwd: CFG.workspace, message: { role: "user", content: "超长工具链问题" } },
    { type: "assistant", sessionId: sid, uuid: longStartUuid, message: { role: "assistant", content: [{ type: "text", text: "超长工具链开头段" }] } },
  ];
  for (let i = 0; i < 45; i++) {
    const tid = `c_long_${i}`;
    rows.push({ type: "assistant", sessionId: sid, uuid: crypto.randomUUID(), message: { role: "assistant", content: [{ type: "tool_use", id: tid, name: "Bash", input: { command: `echo ${i}` } }] } });
    rows.push({ type: "user", sessionId: sid, uuid: crypto.randomUUID(), message: { role: "user", content: [{ type: "tool_result", tool_use_id: tid, content: String(i) }] } });
  }
  rows.push({ type: "assistant", sessionId: sid, uuid: crypto.randomUUID(), message: { role: "assistant", content: [{ type: "text", text: "超长工具链收尾段" }] } });
  fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join("\n") + "\n");

  try {
    const addEmpty = await callRoute(routeBookmarks, "POST", "/api/bookmarks", {
      session: sid, uuid: toolOnlyUuid, role: "assistant", excerpt: "仅工具轮次摘录",
    });
    assert.equal(addEmpty.status, 200);
    const addLong = await callRoute(routeBookmarks, "POST", "/api/bookmarks", {
      session: sid, uuid: longStartUuid, role: "assistant", excerpt: "超长工具链开头段",
    });
    assert.equal(addLong.status, 200);

    const expEmpty = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: [addEmpty.json.item.id] });
    assert.equal(expEmpty.status, 200);
    const mdEmpty = fs.readFileSync(expEmpty.json.file, "utf8");
    assert.ok(mdEmpty.includes("仅工具轮次摘录"), "空正文旧书签应回落到摘录");
    assert.ok(!mdEmpty.includes("绝不能泄漏给上一轮的密文回答"), "空正文书签绝不能越过 user 边界导出下一轮回复");

    const expLong = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: [addLong.json.item.id] });
    assert.equal(expLong.status, 200);
    const mdLong = fs.readFileSync(expLong.json.file, "utf8");
    assert.ok(mdLong.includes("超长工具链开头段") && mdLong.includes("超长工具链收尾段"), "超过 80 条工具记录的整轮回答应完整导出首尾全部正文");
    assert.equal(isExportArtifact(expLong.json.file), true, "导出的 .md 应通过 pathguard isExportArtifact 只读下载校验");

    // 批量删除
    const del = await callRoute(routeBookmarks, "POST", "/api/bookmarks/del", {
      ids: [addEmpty.json.item.id, addLong.json.item.id],
    });
    assert.equal(del.status, 200);
    assert.equal(del.json.removed, 2);
    fs.rmSync(expEmpty.json.file, { force: true });
    fs.rmSync(expLong.json.file, { force: true });
  } finally {
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("claimTail 绝不误认上一轮中间段；工具重型尾页回填与预算切片保锚点且中段锚点不拆分气泡", async () => {
  const projDir = path.join(PATHS.projects, "-bm-anchor-hardening");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = crypto.randomUUID();
  const file = path.join(projDir, `${sid}.jsonl`);

  const midToolTextUuid = crypto.randomUUID();
  const tailToolTextUuid = crypto.randomUUID();
  const rows = [];
  // 前置大量代码块轮次，用于校验 tail backfill 会按 budget 切片且不丢锚点
  for (let i = 0; i < 12; i++) {
    rows.push({ type: "user", sessionId: sid, uuid: crypto.randomUUID(), cwd: CFG.workspace, message: { role: "user", content: `前置提问 ${i}` } });
    const bigBody = Array.from({ length: 6 }, (_, k) => `段落 ${i}-${k}\n\n\`\`\`js\nconst v_${i}_${k} = ${k};\n\`\`\``).join("\n\n");
    rows.push({ type: "assistant", sessionId: sid, uuid: crypto.randomUUID(), message: { role: "assistant", content: [{ type: "text", text: bigBody }] } });
  }
  // 中段工具前置助手轮次
  rows.push({ type: "user", sessionId: sid, uuid: crypto.randomUUID(), cwd: CFG.workspace, message: { role: "user", content: "中段工具前置提问" } });
  rows.push({ type: "assistant", sessionId: sid, uuid: crypto.randomUUID(), message: { role: "assistant", content: [{ type: "tool_use", id: "c_mid_0", name: "Bash", input: { command: "ls" } }] } });
  rows.push({ type: "user", sessionId: sid, uuid: crypto.randomUUID(), message: { role: "user", content: [{ type: "tool_result", tool_use_id: "c_mid_0", content: "mid-ok" }] } });
  rows.push({ type: "assistant", sessionId: sid, uuid: midToolTextUuid, message: { role: "assistant", content: [{ type: "text", text: "中段第一段" }] } });
  rows.push({ type: "assistant", sessionId: sid, uuid: crypto.randomUUID(), message: { role: "assistant", content: [{ type: "text", text: "独立短句命中测试" }] } });
  // 尾部工具重型轮次（22 次工具调用 = 44 条原始记录 >= itemLimit，但折叠成单行工具组）
  rows.push({ type: "user", sessionId: sid, uuid: crypto.randomUUID(), cwd: CFG.workspace, message: { role: "user", content: "尾部重工具提问" } });
  for (let i = 0; i < 22; i++) {
    const tid = `c_tail_${i}`;
    rows.push({ type: "assistant", sessionId: sid, uuid: crypto.randomUUID(), message: { role: "assistant", content: [{ type: "tool_use", id: tid, name: "Bash", input: { command: `step ${i}` } }] } });
    rows.push({ type: "user", sessionId: sid, uuid: crypto.randomUUID(), message: { role: "user", content: [{ type: "tool_result", tool_use_id: tid, content: "ok" }] } });
  }
  rows.push({ type: "assistant", sessionId: sid, uuid: tailToolTextUuid, message: { role: "assistant", content: [{ type: "text", text: "尾部短总结" }] } });
  fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join("\n") + "\n");

  try {
    // 1) claimTail 绝不把上一轮第二段误认成独立轮次
    assert.equal(await claimTail(file, "assistant", "独立短句命中测试"), null, "claimTail 不应跨轮误认中间段");

    // 2) 中段工具前置锚点应回溯到所属 user 边界，避免工具组被拆成独立气泡
    const midOff = await findLineOffset(file, midToolTextUuid);
    const midRes = await callRoute(routeNative, "GET", `/api/native/session/${sid}?anchor=${midToolTextUuid}&off=${midOff}&limit=40`);
    assert.equal(midRes.status, 200);
    assert.equal(midRes.json.anchored, true);
    assert.ok(midRes.json.blocks.some((b) => b.msgId === `a:${midToolTextUuid}` && b.type === "tool_group"),
      "中段工具前置锚点必须包含前置 tool_group 且同属 a:<uuid>");

    // 3) 尾部工具重型回复（>40 raw items 但折叠后块数很少）应向前补齐上下文，并严格按 budget 切片且保留目标锚点
    const tailOff = await findLineOffset(file, tailToolTextUuid);
    const tailRes = await callRoute(routeNative, "GET", `/api/native/session/${sid}?anchor=${tailToolTextUuid}&off=${tailOff}&limit=30`);
    assert.equal(tailRes.status, 200);
    assert.equal(tailRes.json.anchored, true);
    assert.equal(tailRes.json.hasMoreNewer, false);
    assert.equal(tailRes.json.hasMore, true);
    assert.ok(tailRes.json.blocks.length <= 30, `尾页回填块数不得超过 budget(30)，实际 ${tailRes.json.blocks.length}`);
    assert.ok(tailRes.json.blocks.some((b) => b.msgId === `a:${tailToolTextUuid}`), "尾页切片后必须保留目标书签锚点");
    assert.ok(tailRes.json.blocks.some((b) => String(b.text || "").includes("中段第一段") || String(b.text || "").includes("前置提问")),
      "工具重型尾页折叠后不足一屏时应向前补齐前置上下文");
  } finally {
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("书签导出保留代码块多空行、自动闭合未闭合围栏、本地化无标题会话并拒绝软链导出目录", async () => {
  const projDir = path.join(PATHS.projects, "-bm-export-fmt-sec");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = crypto.randomUUID();
  const file = path.join(projDir, `${sid}.jsonl`);

  const codeUuid = crypto.randomUUID();
  const unclosedUuid = crypto.randomUUID();
  const codeReply = "示例：\n\n```js\nfunction a() {}\n\n\nfunction b() {}\n```";
  const unclosedReply = "被截断的代码：\n\n```python\ndef broken():\n    return 1";
  // 无普通 user 首问行（模拟无标题会话 peekSession -> "(无标题)"），用压缩摘要行分隔两轮
  const rows = [
    { type: "assistant", sessionId: sid, uuid: codeUuid, message: { role: "assistant", content: [{ type: "text", text: codeReply }] } },
    { type: "user", sessionId: sid, uuid: crypto.randomUUID(), isCompactSummary: true, message: { role: "user", content: "summary" } },
    { type: "assistant", sessionId: sid, uuid: unclosedUuid, message: { role: "assistant", content: [{ type: "text", text: unclosedReply }] } },
  ];
  fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join("\n") + "\n");

  const sidUntitled = crypto.randomUUID();
  const untitledFile = path.join(projDir, `${sidUntitled}.jsonl`);
  const untitledToolUuid = crypto.randomUUID();
  fs.writeFileSync(untitledFile, JSON.stringify({
    type: "assistant", sessionId: sidUntitled, uuid: untitledToolUuid,
    message: { role: "assistant", content: [{ type: "tool_use", id: "u_t1", name: "Bash", input: { command: "pwd" } }] },
  }) + "\n");

  const bmIds = [];
  const createdFiles = [];
  const exportsDir = path.join(CFG.home, "exports");
  const backupExports = path.join(CFG.home, `exports-bak-${process.pid}`);
  try {
    const a1 = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: codeUuid, role: "assistant", excerpt: "code" });
    const a2 = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: unclosedUuid, role: "assistant", excerpt: "unclosed" });
    const a3 = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sidUntitled, uuid: untitledToolUuid, role: "assistant", excerpt: "untitled excerpt" });
    assert.equal(a1.status, 200);
    assert.equal(a2.status, 200);
    assert.equal(a3.status, 200);
    bmIds.push(a1.json.item.id, a2.json.item.id, a3.json.item.id);

    // 1) 英文导出：无标题会话本地化为 (Untitled)，保留代码块三连换行，且自动闭合未闭合围栏不吞掉后续章节
    const expEn = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: bmIds }, { "x-cc-lang": "en" });
    assert.equal(expEn.status, 200);
    createdFiles.push(expEn.json.file);
    const md = fs.readFileSync(expEn.json.file, "utf8");
    assert.ok(md.includes("# Bookmarks export"), "英文导出标题应本地化");
    assert.ok(md.includes("- Exported at: "), "英文导出元数据应使用英文冒号");
    assert.ok(md.includes("## (Untitled)") && !md.includes("(无标题)"), "英文导出不应泄漏中文 (无标题)");
    assert.ok(md.includes("function a() {}\n\n\nfunction b() {}"), "导出不得破坏代码块内部连续空行");
    assert.ok(md.includes("return 1\n```\n"), "未闭合代码围栏应在条目末尾自动补齐闭合标记");

    // 2) 软链 exports/ 目录必须返回 403 且不泄漏内部路径
    const targetDir = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "bm-sym-target-"));
    if (fs.existsSync(exportsDir)) fs.renameSync(exportsDir, backupExports);
    fs.symlinkSync(targetDir, exportsDir);
    try {
      const symRes = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: bmIds });
      assert.equal(symRes.status, 403, "软链 exports 目录应返回 403");
      assert.ok(!String(symRes.json.error || "").includes(CFG.home), "错误消息不得泄漏内部磁盘路径");
    } finally {
      fs.rmSync(exportsDir, { force: true });
      if (fs.existsSync(backupExports)) fs.renameSync(backupExports, exportsDir);
      fs.rmSync(targetDir, { recursive: true, force: true });
    }
  } finally {
    if (bmIds.length) await callRoute(routeBookmarks, "POST", "/api/bookmarks/del", { ids: bmIds });
    for (const f of createdFiles) fs.rmSync(f, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("H1: 删除后一轮提问后孤立回复不串入前一轮导出/排版，undoDelete 恢复边界", async () => {
  const projDir = path.join(PATHS.projects, "-bm-h1-orphan");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = crypto.randomUUID();
  const file = path.join(projDir, `${sid}.jsonl`);

  const q1 = crypto.randomUUID(), a1 = crypto.randomUUID();
  const q2 = crypto.randomUUID(), a2 = crypto.randomUUID();
  const q3 = crypto.randomUUID(), a3Tool = crypto.randomUUID(), q4 = crypto.randomUUID(), a4Tool = crypto.randomUUID(), a4Text = crypto.randomUUID();
  const rows = [
    { type: "user", sessionId: sid, uuid: q1, cwd: CFG.workspace, message: { role: "user", content: "第一问 Q1" } },
    { type: "assistant", sessionId: sid, uuid: a1, message: { role: "assistant", content: [{ type: "text", text: "第一答 A1 专属正文" }] } },
    { type: "user", sessionId: sid, uuid: q2, cwd: CFG.workspace, message: { role: "user", content: "第二问 Q2" } },
    { type: "assistant", sessionId: sid, uuid: a2, message: { role: "assistant", content: [{ type: "text", text: "第二答 A2 隐私回答绝不能串入 A1" }] } },
    { type: "user", sessionId: sid, uuid: q3, cwd: CFG.workspace, message: { role: "user", content: "第三问 Q3" } },
    { type: "assistant", sessionId: sid, uuid: a3Tool, message: { role: "assistant", content: [{ type: "tool_use", id: "c_h1_empty", name: "Bash", input: { command: "true" } }] } },
    { type: "user", sessionId: sid, uuid: crypto.randomUUID(), message: { role: "user", content: [{ type: "tool_result", tool_use_id: "c_h1_empty", content: "ok" }] } },
    { type: "user", sessionId: sid, uuid: q4, cwd: CFG.workspace, message: { role: "user", content: "第四问 Q4" } },
    { type: "assistant", sessionId: sid, uuid: a4Tool, message: { role: "assistant", content: [{ type: "tool_use", id: "c_h1_next", name: "Bash", input: { command: "echo hi" } }] } },
    { type: "user", sessionId: sid, uuid: crypto.randomUUID(), message: { role: "user", content: [{ type: "tool_result", tool_use_id: "c_h1_next", content: "hi" }] } },
    { type: "assistant", sessionId: sid, uuid: a4Text, message: { role: "assistant", content: [{ type: "text", text: "第四答 A4 工具前置正文绝不能串入 A3" }] } },
  ];
  fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join("\n") + "\n");

  const bmIds = [];
  const outFiles = [];
  try {
    const b1 = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: a1, role: "assistant", excerpt: "第一答 A1" });
    const b3 = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: a3Tool, role: "assistant", excerpt: "空正文中断摘录" });
    assert.equal(b1.status, 200);
    assert.equal(b3.status, 200);
    bmIds.push(b1.json.item.id, b3.json.item.id);

    // 真实单删 Q2 与 Q4，登记孤立回复起点 a2 与 a4Tool
    const d2 = deleteMessage(sid, "第二问 Q2", 0, "user", q2);
    assert.equal(d2.ok, true, JSON.stringify(d2));
    assert.equal(getOrphanHeads(sid)?.has(a2), true, "删除 Q2 后 A2 必须登记为孤立起点");

    const exp1 = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: [b1.json.item.id] });
    assert.equal(exp1.status, 200);
    outFiles.push(exp1.json.file);
    const md1 = fs.readFileSync(exp1.json.file, "utf8");
    assert.ok(md1.includes("第一答 A1 专属正文"), "A1 导出应保留自身正文");
    assert.ok(!md1.includes("第二答 A2 隐私回答"), "删除 Q2 后导出 A1 绝不能串入孤立回复 A2");

    // 校验原生排版与 claimTail 同样识别孤立边界
    const afterDelItems = fs.readFileSync(file, "utf8").trim().split("\n").flatMap((l) => transcriptItems(JSON.parse(l)));
    const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC);
    const conv = mod.itemsToBlocks(afterDelItems, { pageKey: "o0", mergeProse: true, cwd: CFG.workspace, orphanHeads: getOrphanHeads(sid) });
    const a1Footer = conv.blocks.find((b) => b.type === "msg_footer" && b.msgId === `a:${a1}`);
    const a2Footer = conv.blocks.find((b) => b.type === "msg_footer" && b.msgId === `a:${a2}`);
    assert.ok(a1Footer && a2Footer, "itemsToBlocks 必须把 A1 和孤立 A2 拆成独立助手气泡");
    assert.ok(!String(a1Footer.copyText || "").includes("第二答 A2"), "A1 footer.copyText 不得串入 A2");
    const claimedA2 = await claimTail(file, "assistant", "第二答 A2 隐私回答", 0, getOrphanHeads(sid));
    assert.equal(claimedA2?.uuid, a2, "claimTail 必须能单独认领孤立回复 A2");

    // 再删 Q4，验证空正文中断回复 A3 不串入工具前置的孤立回复 A4
    const d4 = deleteMessage(sid, "第四问 Q4", 0, "user", q4);
    assert.equal(d4.ok, true, JSON.stringify(d4));
    const exp3 = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: [b3.json.item.id] });
    assert.equal(exp3.status, 200);
    outFiles.push(exp3.json.file);
    const md3 = fs.readFileSync(exp3.json.file, "utf8");
    assert.ok(md3.includes("空正文中断摘录"), "空正文中断回复 A3 应回落到摘录");
    assert.ok(!md3.includes("第四答 A4 工具前置正文"), "空正文中断回复 A3 绝不能串入孤立工具前置回复 A4");

    // 撤销删除 Q4 后正常恢复
    const u4 = undoDelete(sid, d4.undo);
    assert.equal(u4.ok, true, JSON.stringify(u4));
    assert.equal(getOrphanHeads(sid)?.has(a4Tool) ?? false, false, "undoDelete 后应清除对应的孤立起点");
  } finally {
    if (bmIds.length) await callRoute(routeBookmarks, "POST", "/api/bookmarks/del", { ids: bmIds });
    for (const f of outFiles) fs.rmSync(f, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("H3 & H5: 超 32 MiB 上限(413)或剩余磁盘不足(507)整单失败，不发布半截 .md 且无残留 .part-*", async () => {
  const projDir = path.join(PATHS.projects, "-bm-h3-h5-limits");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = crypto.randomUUID();
  const file = path.join(projDir, `${sid}.jsonl`);

  // 写入 2 个会话共 68 条约 505 KiB 的助手回复（单会话不超过 PER_SESSION=50，单条 < 512 KiB，合计 ~34 MiB > 32 MiB）
  const chunkBody = "Z".repeat(505 * 1024);
  const sid2 = crypto.randomUUID();
  const file2 = path.join(projDir, `${sid2}.jsonl`);
  const entries = [];
  for (const [curSid, curFile] of [[sid, file], [sid2, file2]]) {
    const ws = fs.createWriteStream(curFile, "utf8");
    for (let i = 0; i < 34; i++) {
      const u = crypto.randomUUID(), a = crypto.randomUUID();
      entries.push({ sid: curSid, uuid: a, idx: entries.length });
      ws.write(JSON.stringify({ type: "user", sessionId: curSid, uuid: u, cwd: CFG.workspace, message: { role: "user", content: `big q ${entries.length}` } }) + "\n");
      ws.write(JSON.stringify({ type: "assistant", sessionId: curSid, uuid: a, message: { role: "assistant", content: [{ type: "text", text: `reply-${entries.length}-` + chunkBody }] } }) + "\n");
    }
    await new Promise((res, rej) => { ws.on("finish", res); ws.on("error", rej); ws.end(); });
  }

  const exportsDir = path.join(CFG.home, "exports");
  const listExports = () => (fs.existsSync(exportsDir) ? fs.readdirSync(exportsDir) : []);
  const bmIds = [];
  const origStatfs = fs.statfsSync;
  try {
    for (const ent of entries) {
      const r = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: ent.sid, uuid: ent.uuid, role: "assistant", excerpt: `reply-${ent.idx}` });
      assert.equal(r.status, 200);
      bmIds.push(r.json.item.id);
    }

    // 1) 模拟剩余磁盘 18 MiB（可用预算 10 MiB）导出 25 条 (~12.6 MiB) -> 507 整单失败，不发布任何新 .md 与 .part-*
    const beforeLow = new Set(listExports());
    fs.statfsSync = () => ({ bavail: (18 << 20) / 4096, bsize: 4096 });
    try {
      const lowRes = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: bmIds.slice(0, 25) });
      assert.equal(lowRes.status, 507, `低空间应返回 507，实际 ${lowRes.status}: ${JSON.stringify(lowRes.json)}`);
      assert.equal(lowRes.json.ok, false);
    } finally {
      fs.statfsSync = origStatfs;
    }
    const addedLow = listExports().filter((f) => !beforeLow.has(f));
    assert.deepEqual(addedLow, [], `507 失败不得残留任何 .md 或 .part-* 文件: ${addedLow}`);

    // 2) 真实触发 32 MiB 总量限额（68 条 ~34 MiB）-> 413 整单失败，不发布任何新 .md 与 .part-*
    const beforeCap = new Set(listExports());
    const capRes = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: bmIds });
    assert.equal(capRes.status, 413, `超 32 MiB 应返回 413，实际 ${capRes.status}: ${JSON.stringify(capRes.json)}`);
    assert.equal(capRes.json.ok, false);
    const addedCap = listExports().filter((f) => !beforeCap.has(f));
    assert.deepEqual(addedCap, [], `413 失败不得残留任何 .md 或 .part-* 文件: ${addedCap}`);
  } finally {
    fs.statfsSync = origStatfs;
    if (bmIds.length) await callRoute(routeBookmarks, "POST", "/api/bookmarks/del", { ids: bmIds });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("H4: rewriteCwd 缩短前置行导致旧偏移落在行内时，findLineOffset 回溯到真实行首并完整导出 A1+A2", async () => {
  const projDir = path.join(PATHS.projects, "-bm-h4-rewrite-cwd");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = crypto.randomUUID();
  const file = path.join(projDir, `${sid}.jsonl`);

  const longCwd = "/very/long/original/workspace/directory/path/that/will/shrink/significantly";
  const u1 = crypto.randomUUID(), a1 = crypto.randomUUID(), a2 = crypto.randomUUID();
  const rows = [
    { type: "user", sessionId: sid, uuid: u1, cwd: longCwd, message: { role: "user", content: "测试 cwd 改写" } },
    { type: "assistant", sessionId: sid, cwd: longCwd, padding: "x".repeat(120), uuid: a1, message: { role: "assistant", content: [{ type: "text", text: "answer_a1_first_segment" }] } },
    { type: "assistant", sessionId: sid, cwd: longCwd, uuid: a2, message: { role: "assistant", content: [{ type: "text", text: "answer_a2_second_segment" }] } },
  ];
  fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join("\n") + "\n");

  const bmIds = [];
  const outFiles = [];
  try {
    const add = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: a1, role: "assistant", excerpt: "answer_a1" });
    assert.equal(add.status, 200);
    bmIds.push(add.json.item.id);
    const staleOff = add.json.item.off;

    // 改写为极短 cwd，使旧 staleOff 恰好落在新 a1 行内部、uuid 字段之前
    rewriteCwd(file, "/s", sid);
    const trueOff = await findLineOffset(file, a1);
    const rawBuf = fs.readFileSync(file);
    const uuidPos = rawBuf.indexOf(Buffer.from(a1, "utf8"), trueOff);
    assert.ok(staleOff > trueOff && staleOff < uuidPos, `前置条件：staleOff(${staleOff}) 应落在 trueOff(${trueOff}) 与 uuidPos(${uuidPos}) 之间`);

    assert.equal(await findLineOffset(file, a1, staleOff), trueOff, "findLineOffset 遇到行内 hint 必须回溯到真实行首");

    const exp = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: bmIds });
    assert.equal(exp.status, 200);
    outFiles.push(exp.json.file);
    const md = fs.readFileSync(exp.json.file, "utf8");
    assert.ok(md.includes("answer_a1_first_segment"), "改写 cwd 后导出不能丢失第一段 answer_a1");
    assert.ok(md.includes("answer_a2_second_segment"), "改写 cwd 后导出应包含第二段 answer_a2");
  } finally {
    if (bmIds.length) await callRoute(routeBookmarks, "POST", "/api/bookmarks/del", { ids: bmIds });
    for (const f of outFiles) fs.rmSync(f, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("M-01 & M-02: 220k 助手正文不被 200k UI 截断、用户/助手统一 512 KiB UTF-8 截断且保留缩进与围栏", async () => {
  const projDir = path.join(PATHS.projects, "-bm-m01-m02");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = crypto.randomUUID();
  const file = path.join(projDir, `${sid}.jsonl`);

  const uBig = crypto.randomUUID(), a220k = crypto.randomUUID();
  const uIndent = crypto.randomUUID(), aIndent = crypto.randomUUID();
  const uEmoji = crypto.randomUUID(), aEmoji = crypto.randomUUID();
  const uCr = crypto.randomUUID(), aCr = crypto.randomUUID();
  const user530k = "U".repeat(530 * 1024) + "USER_TAIL_BEYOND_512K";
  const asst220k = "A".repeat(219_980) + "ASST_TAIL_220K_OK";
  const indentedBody = "    x=1\n    y=2\n\n    ```js\n    const k = 1;\n    ```";
  const emojiOver512k = "中".repeat(174_750) + "🚀".repeat(40); // 174750*3 = 524250 bytes, +40*4 = 524410 > 524288
  const crFenceBody = "```js\rconst crOnly = 1;\r```";

  const rows = [
    { type: "user", sessionId: sid, uuid: uBig, cwd: CFG.workspace, message: { role: "user", content: user530k } },
    { type: "assistant", sessionId: sid, uuid: a220k, message: { role: "assistant", content: [{ type: "text", text: asst220k }] } },
    { type: "user", sessionId: sid, uuid: uIndent, cwd: CFG.workspace, message: { role: "user", content: "缩进与围栏测试" } },
    { type: "assistant", sessionId: sid, uuid: aIndent, message: { role: "assistant", content: [{ type: "text", text: indentedBody }] } },
    { type: "user", sessionId: sid, uuid: uEmoji, cwd: CFG.workspace, message: { role: "user", content: "多字节截断测试" } },
    { type: "assistant", sessionId: sid, uuid: aEmoji, message: { role: "assistant", content: [{ type: "text", text: emojiOver512k }] } },
    { type: "user", sessionId: sid, uuid: uCr, cwd: CFG.workspace, message: { role: "user", content: "单独 CR 测试" } },
    { type: "assistant", sessionId: sid, uuid: aCr, message: { role: "assistant", content: [{ type: "text", text: crFenceBody }] } },
  ];
  fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join("\n") + "\n");

  const bmIds = [];
  const outFiles = [];
  try {
    const b220 = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: a220k, role: "assistant", excerpt: "220k" });
    const bUser = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: uBig, role: "user", excerpt: "530k" });
    const bInd = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: aIndent, role: "assistant", excerpt: "indent" });
    const bEmo = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: aEmoji, role: "assistant", excerpt: "emoji" });
    const bCr = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: aCr, role: "assistant", excerpt: "cr" });
    for (const r of [b220, bUser, bInd, bEmo, bCr]) {
      assert.equal(r.status, 200);
      bmIds.push(r.json.item.id);
    }

    // 1) 220k 助手回复完整导出，不被 200000 聊天预览限制提前截断
    const e220 = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: [b220.json.item.id] });
    assert.equal(e220.status, 200);
    outFiles.push(e220.json.file);
    assert.equal(e220.json.truncatedItems || 0, 0);
    const md220 = fs.readFileSync(e220.json.file, "utf8");
    assert.ok(md220.includes("ASST_TAIL_220K_OK"), "220k 助手正文导出绝不能被 200k UI 限制截断");
    assert.ok(!md220.includes("仅显示前"), "220k 导出不应包含聊天预览截断提示");

    // 2) 530k 用户提问受统一 512 KiB UTF-8 字节上限约束并回报 truncatedItems
    const eUser = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: [bUser.json.item.id] });
    assert.equal(eUser.status, 200);
    outFiles.push(eUser.json.file);
    assert.equal(eUser.json.truncatedItems, 1);
    const mdUser = fs.readFileSync(eUser.json.file, "utf8");
    assert.ok(!mdUser.includes("USER_TAIL_BEYOND_512K"), "超 512 KiB 用户提问应按统一上限截断");

    // 3) 中文+emoji 跨 512 KiB 字节边界截断不产生非法 UTF-8 (U+FFFD)
    const eEmo = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: [bEmo.json.item.id] });
    assert.equal(eEmo.status, 200);
    outFiles.push(eEmo.json.file);
    assert.equal(eEmo.json.truncatedItems, 1);
    const mdEmo = fs.readFileSync(eEmo.json.file, "utf8");
    assert.ok(!mdEmo.includes("\uFFFD"), "UTF-8 字节边界截断不得拆分多字节字符产生 U+FFFD");

    // 4) 缩进保留 + 4 空格缩进反引号不误补闭合 + 单独 CR 围栏不重复补闭合
    const eFmt = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: [bInd.json.item.id, bCr.json.item.id] });
    assert.equal(eFmt.status, 200);
    outFiles.push(eFmt.json.file);
    const mdFmt = fs.readFileSync(eFmt.json.file, "utf8");
    assert.ok(mdFmt.includes("\n    x=1\n    y=2\n"), "导出必须保留首行 4 空格代码缩进");
    assert.ok(mdFmt.includes("    ```js\n    const k = 1;\n    ```\n"), "4 空格缩进围栏必须原样保留");
    assert.ok(!mdFmt.includes("    ```\n```"), "4 空格缩进反引号不得触发误补闭合围栏");
    assert.ok(mdFmt.includes("```js\nconst crOnly = 1;\n```\n"), "单独 CR 换行应归一为 LF 且正确识别已闭合围栏");
    assert.ok(!mdFmt.includes("const crOnly = 1;\n```\n```"), "单独 CR 已闭合围栏不得被重复补闭合");
  } finally {
    if (bmIds.length) await callRoute(routeBookmarks, "POST", "/api/bookmarks/del", { ids: bmIds });
    for (const f of outFiles) fs.rmSync(f, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("M-03: claimTail 精确优先匹配且宽松歧义 fail-closed，不再误认领空白折叠不同的轮次", async () => {
  const u1 = crypto.randomUUID(), a1 = crypto.randomUUID();
  const u2 = crypto.randomUUID(), a2 = crypto.randomUUID();
  const u3 = crypto.randomUUID(), a3 = crypto.randomUUID();
  const u4 = crypto.randomUUID(), a4 = crypto.randomUUID();
  const rows = [
    { type: "user", uuid: u1, message: { role: "user", content: "q1" } },
    { type: "assistant", uuid: a1, message: { role: "assistant", content: [{ type: "text", text: "a\n\nb" }] } },
    { type: "user", uuid: u2, message: { role: "user", content: "q2" } },
    { type: "assistant", uuid: a2, message: { role: "assistant", content: [{ type: "text", text: "a b diff" }] } },
    { type: "user", uuid: u3, message: { role: "user", content: "q3" } },
    { type: "assistant", uuid: a3, message: { role: "assistant", content: [{ type: "text", text: "x\n\ny first" }] } },
    { type: "user", uuid: u4, message: { role: "user", content: "q4" } },
    { type: "assistant", uuid: a4, message: { role: "assistant", content: [{ type: "text", text: "x  y second" }] } },
  ];
  const file = path.join(DIR, crypto.randomUUID() + ".jsonl");
  fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join("\n") + "\n");

  // 精确匹配优先：a\n\nb 必须命中第一轮 a1，而不是空白折叠后匹配的 a2
  const exactHit = await claimTail(file, "assistant", "a\n\nb", 0);
  assert.equal(exactHit?.uuid, a1, "精确匹配必须优先命中第一轮 a1 而非空白折叠匹配的第二轮 a2");

  // 仅宽松匹配且存在多轮歧义（x\n\ny 与 x  y 均不精确匹配 "x y"）时必须 fail-closed 返回 null
  const ambig = await claimTail(file, "assistant", "x y", 0);
  assert.equal(ambig, null, "宽松空白匹配出现多轮歧义时必须 fail-closed 返回 null");

  // 仅宽松匹配且唯一候选时允许兜底命中
  const uniqueLoose = await claimTail(file, "assistant", "a   b   diff", 0);
  assert.equal(uniqueLoose?.uuid, a2, "唯一无歧义的宽松匹配仍应正确命中");
});

test("M-04: claimTail 在 8 MiB 窗口边界 -1 / 0(LF) / +1 字节处绝不误认领残缺轮次中间正文", async () => {
  const TAIL_CAP = 8 * 1024 * 1024;
  for (const delta of [-1, 0, 1]) {
    const file = path.join(DIR, `m04-cutoff-${delta}-${crypto.randomUUID()}.jsonl`);
    const u1 = crypto.randomUUID(), aReal = crypto.randomUUID(), aMid = crypto.randomUUID();
    const headLines = [
      JSON.stringify({ type: "user", uuid: u1, message: { role: "user", content: "长轮次提问" } }),
      JSON.stringify({ type: "assistant", uuid: aReal, message: { role: "assistant", content: [{ type: "text", text: "REAL_TURN_START" }] } }),
    ].join("\n") + "\n";
    const midLine = JSON.stringify({
      type: "assistant", uuid: aMid,
      message: { role: "assistant", content: [{ type: "text", text: "MIDDLE_SHOULD_NOT_CLAIM" }] },
    }) + "\n";
    // 让 midLine 之后的尾随数据长度 + midLine 长度 精确对齐 TAIL_CAP + delta，使 8 MiB 截断点分别落在 midLine 前的 LF 之前/之上/之后
    const tailPadPayload = "P".repeat(200_000);
    const tailChunks = [];
    let tailBytes = Buffer.byteLength(midLine, "utf8");
    let seq = 0;
    while (tailBytes + 205_000 < TAIL_CAP) {
      const line = JSON.stringify({
        type: "assistant", uuid: crypto.randomUUID(),
        message: { role: "assistant", content: [{ type: "tool_use", id: `t_${seq++}`, name: "Bash", input: { data: tailPadPayload } }] },
      }) + "\n";
      tailChunks.push(line);
      tailBytes += Buffer.byteLength(line, "utf8");
    }
    const baseTailLine = JSON.stringify({
      type: "assistant", uuid: crypto.randomUUID(),
      message: { role: "assistant", content: [{ type: "tool_use", id: "t_adjust", name: "Bash", input: { data: "" } }] },
    }) + "\n";
    const remNeeded = TAIL_CAP - tailBytes - Buffer.byteLength(baseTailLine, "utf8") + delta;
    assert.ok(remNeeded >= 0, `remNeeded 应非负: ${remNeeded}`);
    const adjustLine = JSON.stringify({
      type: "assistant", uuid: crypto.randomUUID(),
      message: { role: "assistant", content: [{ type: "tool_use", id: "t_adjust", name: "Bash", input: { data: "Q".repeat(remNeeded) } }] },
    }) + "\n";
    const beforeMidLine = JSON.stringify({
      type: "assistant", uuid: crypto.randomUUID(),
      message: { role: "assistant", content: [{ type: "tool_use", id: "t_before", name: "Bash", input: { data: "B".repeat(4096) } }] },
    }) + "\n";

    const fullContent = headLines + beforeMidLine + midLine + tailChunks.join("") + adjustLine;
    fs.writeFileSync(file, fullContent, "utf8");
    const totalSize = fs.statSync(file).size;
    const windowFrom = totalSize - TAIL_CAP;
    const midOff = Buffer.byteLength(headLines + beforeMidLine, "utf8");
    // delta=0 时 windowFrom 恰好等于 midOff（即前一个字节 midOff-1 是 LF）；测 windowFrom === midOff - 1 (LF 本身) 也需精准覆盖！
    // 调整：用 delta 控制 windowFrom = midOff - 1 + delta -> delta=0 时首字节正是 0x0a (LF)
    assert.equal(windowFrom, midOff + delta, "窗口偏移应与预期差值匹配");

    const hit = await claimTail(file, "assistant", "MIDDLE_SHOULD_NOT_CLAIM");
    assert.equal(hit, null, `delta=${delta} 时残缺轮次的中间正文绝不能被误认领`);
    fs.rmSync(file, { force: true });
  }
  // 额外显式构造 windowFrom 恰好落在字节 0x0a (LF) 本身上的场景（delta=-1 即 midOff - 1）
  {
    const file = path.join(DIR, `m04-exact-lf-${crypto.randomUUID()}.jsonl`);
    const u1 = crypto.randomUUID(), aReal = crypto.randomUUID(), aMid = crypto.randomUUID();
    const head = JSON.stringify({ type: "user", uuid: u1, message: { role: "user", content: "q" } }) + "\n"
      + JSON.stringify({ type: "assistant", uuid: aReal, message: { role: "assistant", content: [{ type: "text", text: "START" }] } }) + "\n"
      + JSON.stringify({ type: "assistant", uuid: crypto.randomUUID(), message: { role: "assistant", content: [{ type: "tool_use", id: "tb", name: "Bash", input: { data: "X".repeat(2048) } }] } }) + "\n";
    const mid = JSON.stringify({ type: "assistant", uuid: aMid, message: { role: "assistant", content: [{ type: "text", text: "LF_BOUNDARY_MIDDLE" }] } }) + "\n";
    const tailChunks = [];
    let tailBytes = Buffer.byteLength(mid, "utf8") + 1; // +1 包含 mid 之前的那个 LF 字节
    let seq = 0;
    const big = "P".repeat(200_000);
    while (tailBytes + 205_000 < TAIL_CAP) {
      const l = JSON.stringify({ type: "assistant", uuid: crypto.randomUUID(), message: { role: "assistant", content: [{ type: "tool_use", id: `lf_${seq++}`, name: "Bash", input: { data: big } }] } }) + "\n";
      tailChunks.push(l);
      tailBytes += Buffer.byteLength(l, "utf8");
    }
    const base = JSON.stringify({ type: "assistant", uuid: crypto.randomUUID(), message: { role: "assistant", content: [{ type: "tool_use", id: "lf_adj", name: "Bash", input: { data: "" } }] } }) + "\n";
    const rem = TAIL_CAP - tailBytes - Buffer.byteLength(base, "utf8");
    const adj = JSON.stringify({ type: "assistant", uuid: crypto.randomUUID(), message: { role: "assistant", content: [{ type: "tool_use", id: "lf_adj", name: "Bash", input: { data: "Q".repeat(rem) } }] } }) + "\n";
    fs.writeFileSync(file, head + mid + tailChunks.join("") + adj, "utf8");
    const sz = fs.statSync(file).size;
    const fd = fs.openSync(file, "r");
    const b1 = Buffer.alloc(1);
    fs.readSync(fd, b1, 0, 1, sz - TAIL_CAP);
    fs.closeSync(fd);
    assert.equal(b1[0], 0x0a, "验证窗口首字节精确等于 LF (0x0a)");
    assert.equal(await claimTail(file, "assistant", "LF_BOUNDARY_MIDDLE"), null, "窗口首字节恰好为 LF 时绝不能误认领残缺轮次");
    fs.rmSync(file, { force: true });
  }
});

// ── Round-2 深度行为回归：R2-H01 / R2-H02 / R2-H03 / R2-H05 / R2-M01~M05 ──

test("R2-H01: 删除 Q2 保留孤立 A2 后，再删除 A1（含空 replyUuid 工具轮）绝不连删 A2，撤销后完整恢复", async () => {
  const projDir = path.join(PATHS.projects, "r2-h01-orphan-delete");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "r2-h01-" + crypto.randomUUID();
  const file = path.join(projDir, `${sid}.jsonl`);
  const u1 = crypto.randomUUID(), a1 = crypto.randomUUID(), u2 = crypto.randomUUID(), a2 = crypto.randomUUID();
  const rows = [
    { type: "user", sessionId: sid, uuid: u1, cwd: CFG.workspace, message: { role: "user", content: "Q1" } },
    { type: "assistant", sessionId: sid, uuid: a1, message: { role: "assistant", content: [{ type: "text", text: "ANSWER_A1" }] } },
    { type: "user", sessionId: sid, uuid: u2, cwd: CFG.workspace, message: { role: "user", content: "Q2" } },
    { type: "assistant", sessionId: sid, uuid: a2, message: { role: "assistant", content: [{ type: "text", text: "ORPHAN_A2_MUST_SURVIVE" }] } },
  ];
  fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join("\n") + "\n");

  try {
    // 1) 仅删除 Q2，A2 成为孤立回复
    const delQ2 = deleteMessage(sid, "Q2", 0, "user", u2);
    assert.equal(delQ2.ok, true, JSON.stringify(delQ2));
    assert.equal(getOrphanHeads(sid)?.has(a2), true);

    // 2) 删除 A1：A2 必须完整保留，不得连带进入 drop
    const delA1 = deleteMessage(sid, "Q1", 0, "bot", u1, a1);
    assert.equal(delA1.ok, true, JSON.stringify(delA1));
    assert.equal(delA1.removed, 1, "删除 A1 仅应移除 A1 本身");
    const afterDelA1 = fs.readFileSync(file, "utf8");
    assert.ok(!afterDelA1.includes("ANSWER_A1"), "A1 应已删除");
    assert.ok(afterDelA1.includes("ORPHAN_A2_MUST_SURVIVE"), "孤立回复 A2 必须完整保留");

    // 3) 试图通过 Q1 再删除 A2（replyUuid 指向孤立段或空 replyUuid 遇到孤立起点）必须拒绝 409
    const tryDelA2 = deleteMessage(sid, "Q1", 0, "bot", u1, a2);
    assert.equal(tryDelA2.status, 409, "目标 replyUuid 落在孤立段时必须返回 409");
    const tryDelEmpty = deleteMessage(sid, "Q1", 0, "bot", u1, "");
    assert.equal(tryDelEmpty.status, 409, "Q1 后紧邻孤立起点且 replyUuid 为空时必须返回 409 拒绝误删 A2");

    // 4) 撤销删除 A1 -> [Q1, A1, A2] 与孤立边界均恢复正确
    const undoA1 = undoDelete(sid, delA1.undo);
    assert.equal(undoA1.ok, true, JSON.stringify(undoA1));
    const restored = fs.readFileSync(file, "utf8");
    assert.ok(restored.includes("ANSWER_A1") && restored.includes("ORPHAN_A2_MUST_SURVIVE"));
    assert.equal(getOrphanHeads(sid)?.has(a2), true, "撤销删除 A1 后 A2 的孤立边界必须保持");

    // 5) 工具前置空 replyUuid 场景：删除工具回复 A1（replyUuid=""）同样必须在 A2 孤立起点处硬停
    const sidTool = "r2-h01-tool-" + crypto.randomUUID();
    const fTool = path.join(projDir, `${sidTool}.jsonl`);
    const tu1 = crypto.randomUUID(), tt1 = crypto.randomUUID(), tu2 = crypto.randomUUID(), ta2 = crypto.randomUUID();
    fs.writeFileSync(fTool, [
      { type: "user", sessionId: sidTool, uuid: tu1, cwd: CFG.workspace, message: { role: "user", content: "TQ1" } },
      { type: "assistant", sessionId: sidTool, uuid: tt1, message: { role: "assistant", content: [{ type: "tool_use", id: "t_only", name: "Bash", input: { command: "echo 1" } }] } },
      { type: "user", sessionId: sidTool, uuid: tu2, cwd: CFG.workspace, message: { role: "user", content: "TQ2" } },
      { type: "assistant", sessionId: sidTool, uuid: ta2, message: { role: "assistant", content: [{ type: "text", text: "TOOL_ORPHAN_A2" }] } },
    ].map((r) => JSON.stringify(r)).join("\n") + "\n");
    assert.equal(deleteMessage(sidTool, "TQ2", 0, "user", tu2).ok, true);
    const delToolOnly = deleteMessage(sidTool, "TQ1", 0, "bot", tu1, "");
    assert.equal(delToolOnly.ok, true, JSON.stringify(delToolOnly));
    assert.equal(delToolOnly.removed, 1, "空 replyUuid 删除工具轮仅应移除工具行");
    assert.ok(fs.readFileSync(fTool, "utf8").includes("TOOL_ORPHAN_A2"), "空 replyUuid 删除工具轮绝不能连删孤立 A2");
  } finally {
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("R2-H02: 孤立回复以不可见事件（progress/system/isMeta/hook_additional_context）开头时，UI/认领/导出均不串轮", async () => {
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC);
  const projDir = path.join(PATHS.projects, "r2-h02-invisible-orphan");
  fs.mkdirSync(projDir, { recursive: true });
  const cases = [
    { name: "progress", mkEvent: (sid, id) => ({ type: "progress", sessionId: sid, uuid: id, data: { msg: "working" } }) },
    { name: "system", mkEvent: (sid, id) => ({ type: "system", sessionId: sid, uuid: id, subtype: "turn_duration", durationMs: 120 }) },
    { name: "isMeta", mkEvent: (sid, id) => ({ type: "user", sessionId: sid, uuid: id, isMeta: true, message: { role: "user", content: "meta" } }) },
    { name: "hook_additional_context", mkEvent: (sid, id) => ({ type: "attachment", sessionId: sid, uuid: id, attachment: { type: "hook_additional_context", hookEvent: "PreToolUse", content: ["ctx"] } }) },
  ];

  const bmIds = [];
  const outFiles = [];
  try {
    for (const c of cases) {
      const sid = `r2-h02-${c.name}-` + crypto.randomUUID();
      const file = path.join(projDir, `${sid}.jsonl`);
      const u1 = crypto.randomUUID(), a1 = crypto.randomUUID(), u2 = crypto.randomUUID();
      const invId = crypto.randomUUID(), a2 = crypto.randomUUID();
      const rows = [
        { type: "user", sessionId: sid, uuid: u1, cwd: CFG.workspace, message: { role: "user", content: `Q1_${c.name}` } },
        { type: "assistant", sessionId: sid, uuid: a1, message: { role: "assistant", content: [{ type: "text", text: `ANSWER_A1_${c.name}` }] } },
        { type: "user", sessionId: sid, uuid: u2, cwd: CFG.workspace, message: { role: "user", content: `Q2_${c.name}` } },
        c.mkEvent(sid, invId),
        { type: "assistant", sessionId: sid, uuid: a2, message: { role: "assistant", content: [{ type: "text", text: `SECRET_A2_${c.name}` }] } },
      ];
      fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join("\n") + "\n");

      const bmRes = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: a1, role: "assistant", excerpt: `A1_${c.name}` });
      assert.equal(bmRes.status, 200);
      bmIds.push(bmRes.json.item.id);

      const del = deleteMessage(sid, `Q2_${c.name}`, 0, "user", u2);
      assert.equal(del.ok, true, `${c.name}: 删除 Q2 应成功: ${JSON.stringify(del)}`);
      const orphans = getOrphanHeads(sid);
      assert.equal(orphans?.has(invId), true, `${c.name}: 不可见首事件应登记为孤立起点`);

      // 1) readSessionPage & readSessionForward + ui-blocks.js 必须分离 A1 与 A2
      const pgBack = await readSessionPage(file, { limit: 100, orphanHeads: orphans });
      const blocksBack = mod.itemsToBlocks(pgBack.items, { pageKey: "o0", orphanHeads: orphans }).blocks;
      const footersBack = blocksBack.filter((b) => b.type === "msg_footer");
      assert.equal(footersBack.length, 3, `${c.name}: 反向读 UI 应拆成 [Q1, A1, A2] 3 条独立消息`);
      assert.ok(!footersBack[1].copyText.includes(`SECRET_A2_${c.name}`), `${c.name}: 反向读 A1 footer 不得混入 A2`);
      assert.ok(footersBack[2].copyText.includes(`SECRET_A2_${c.name}`), `${c.name}: 反向读 A2 footer 应独立显示`);

      const pgFwd = await readSessionForward(file, { after: 0, limit: 100, orphanHeads: orphans });
      const blocksFwd = mod.itemsToBlocks(pgFwd.items, { pageKey: "o0", orphanHeads: orphans }).blocks;
      const footersFwd = blocksFwd.filter((b) => b.type === "msg_footer");
      assert.equal(footersFwd.length, 3, `${c.name}: 正向读 UI 应拆成 [Q1, A1, A2] 3 条独立消息`);
      assert.ok(!footersFwd[1].copyText.includes(`SECRET_A2_${c.name}`), `${c.name}: 正向读 A1 footer 不得混入 A2`);

      // 2) claimTail 单独认领 A1 与 A2 必须各自命中对应 UUID
      assert.equal((await claimTail(file, "assistant", `ANSWER_A1_${c.name}`, 0, orphans))?.uuid, a1, `${c.name}: claimTail(A1) 应命中 a1`);
      assert.equal((await claimTail(file, "assistant", `SECRET_A2_${c.name}`, 0, orphans))?.uuid, a2, `${c.name}: claimTail(A2) 应命中 a2`);

      // 3) 导出 A1 绝不能混入 A2
      const exp = await exportBookmarksMarkdown([bmRes.json.item.id]);
      outFiles.push(exp.file);
      const md = fs.readFileSync(exp.file, "utf8");
      assert.ok(md.includes(`ANSWER_A1_${c.name}`), `${c.name}: 导出应包含 A1`);
      assert.ok(!md.includes(`SECRET_A2_${c.name}`), `${c.name}: 导出 A1 绝不能混入孤立 A2`);

      // 4) 撤销删除后边界恢复正常
      assert.equal(undoDelete(sid, del.undo).ok, true);
      assert.equal(Boolean(getOrphanHeads(sid)?.has(invId)), false, `${c.name}: 撤销删除后应清理孤立起点`);
    }
  } finally {
    if (bmIds.length) await callRoute(routeBookmarks, "POST", "/api/bookmarks/del", { ids: bmIds });
    for (const f of outFiles) fs.rmSync(f, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("R2-H03: 导出异步读取中途并发执行 deleteMessage(Q2) / undoDelete，绝不以旧代 orphanHeads 跨轮泄露 A2", async () => {
  const projDir = path.join(PATHS.projects, "r2-h03-concurrent-delete");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "r2-h03-" + crypto.randomUUID();
  const file = path.join(projDir, `${sid}.jsonl`);
  const u1 = crypto.randomUUID(), a1 = crypto.randomUUID(), u2 = crypto.randomUUID(), a2 = crypto.randomUUID();
  fs.writeFileSync(file, [
    { type: "user", sessionId: sid, uuid: u1, cwd: CFG.workspace, message: { role: "user", content: "Q1" } },
    { type: "assistant", sessionId: sid, uuid: a1, message: { role: "assistant", content: [{ type: "text", text: "CONCURRENT_A1" }] } },
    { type: "user", sessionId: sid, uuid: u2, cwd: CFG.workspace, message: { role: "user", content: "Q2" } },
    { type: "assistant", sessionId: sid, uuid: a2, message: { role: "assistant", content: [{ type: "text", text: "CONCURRENT_SECRET_A2" }] } },
  ].map((r) => JSON.stringify(r)).join("\n") + "\n");

  const bmIds = [];
  const outFiles = [];
  const origOpen = fs.promises.open;
  try {
    const bm = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: a1, role: "assistant", excerpt: "A1" });
    assert.equal(bm.status, 200);
    bmIds.push(bm.json.item.id);

    // 1) 在导出首次打开会话文件时并发删除 Q2（模拟 T3-T5 竞态窗口）：导出必须检测到代次变化并重读最新孤立边界
    let injectedDel = false;
    let undoToken = "";
    fs.promises.open = async function (p, ...rest) {
      if (!injectedDel && String(p) === file) {
        injectedDel = true;
        const d = deleteMessage(sid, "Q2", 0, "user", u2);
        assert.equal(d.ok, true, JSON.stringify(d));
        undoToken = d.undo;
      }
      return origOpen.call(this, p, ...rest);
    };
    const genBefore = getSessionEditSnapshot(sid).gen;
    const exp1 = await exportBookmarksMarkdown([bm.json.item.id]);
    fs.promises.open = origOpen;
    outFiles.push(exp1.file);
    assert.equal(injectedDel, true, "应成功在导出读取期间注入并发删除 Q2");
    assert.ok(getSessionEditSnapshot(sid).gen > genBefore, "删除操作应推进会话编辑代次");
    const md1 = fs.readFileSync(exp1.file, "utf8");
    assert.ok(md1.includes("CONCURRENT_A1"));
    assert.ok(!md1.includes("CONCURRENT_SECRET_A2"), "并发删除 Q2 后导出 A1 绝不能混入 A2");

    // 2) 同样覆盖 undoDelete 并发路径：导出读取期间执行撤销删除，代次同样推进且导出一致
    let injectedUndo = false;
    fs.promises.open = async function (p, ...rest) {
      if (!injectedUndo && String(p) === file) {
        injectedUndo = true;
        const u = undoDelete(sid, undoToken);
        assert.equal(u.ok, true, JSON.stringify(u));
      }
      return origOpen.call(this, p, ...rest);
    };
    const genBeforeUndo = getSessionEditSnapshot(sid).gen;
    const exp2 = await exportBookmarksMarkdown([bm.json.item.id]);
    fs.promises.open = origOpen;
    outFiles.push(exp2.file);
    assert.equal(injectedUndo, true);
    assert.ok(getSessionEditSnapshot(sid).gen > genBeforeUndo, "撤销删除也应推进会话编辑代次");
    const md2 = fs.readFileSync(exp2.file, "utf8");
    assert.ok(md2.includes("CONCURRENT_A1") && !md2.includes("CONCURRENT_SECRET_A2"));
  } finally {
    fs.promises.open = origOpen;
    if (bmIds.length) await callRoute(routeBookmarks, "POST", "/api/bookmarks/del", { ids: bmIds });
    for (const f of outFiles) fs.rmSync(f, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("R2-H05: 临时文件/目录身份被替换时拒绝 403 且不误删替换文件；FUSE 无硬链时安全回退私有目录且零覆盖竞态", async () => {
  const projDir = path.join(PATHS.projects, "r2-h05-atomic-publish");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "r2-h05-" + crypto.randomUUID();
  const file = path.join(projDir, `${sid}.jsonl`);
  const u1 = crypto.randomUUID(), a1 = crypto.randomUUID();
  fs.writeFileSync(file, [
    { type: "user", sessionId: sid, uuid: u1, cwd: CFG.workspace, message: { role: "user", content: "Q" } },
    { type: "assistant", sessionId: sid, uuid: a1, message: { role: "assistant", content: [{ type: "text", text: "ATOMIC_BODY" }] } },
  ].map((r) => JSON.stringify(r)).join("\n") + "\n");

  const bmIds = [];
  const outFiles = [];
  const origFsync = fs.fsyncSync;
  const origLink = fs.linkSync;
  const prevShared = process.env.CCAPP_SHARED;
  const sharedRoot = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "r2-h05-shared-"));
  try {
    const bm = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: a1, role: "assistant", excerpt: "ATOMIC" });
    assert.equal(bm.status, 200);
    bmIds.push(bm.json.item.id);
    process.env.CCAPP_SHARED = sharedRoot;
    const sharedExports = path.join(sharedRoot, "exports");

    // 场景 1：fsync 前把 .part-* 替换成第三方文件 -> 必须返回 403，且第三方替换文件必须完好保留（绝不 rmSync 误删）
    let replacedTmpPath = "";
    let movedOrigTmp = "";
    fs.fsyncSync = function (fd) {
      origFsync.call(this, fd);
      if (!replacedTmpPath) {
        const part = fs.readdirSync(sharedExports).find((n) => n.startsWith(".part-bookmarks-"));
        if (part) {
          replacedTmpPath = path.join(sharedExports, part);
          movedOrigTmp = path.join(sharedRoot, "moved-orig.part");
          fs.renameSync(replacedTmpPath, movedOrigTmp);
          fs.writeFileSync(replacedTmpPath, "INNOCENT_REPLACEMENT_FILE", "utf8");
        }
      }
    };
    const r1 = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: [bm.json.item.id] });
    fs.fsyncSync = origFsync;
    assert.equal(r1.status, 403, "临时文件身份变化必须拒绝发布 (403)");
    assert.equal(fs.readFileSync(replacedTmpPath, "utf8"), "INNOCENT_REPLACEMENT_FILE", "拒绝发布后绝不能误删替换文件");
    fs.rmSync(replacedTmpPath, { force: true });
    fs.rmSync(movedOrigTmp, { force: true });

    // 场景 2：fsync 前把 exports 目录整体替换 -> 必须返回 403，且新目录及其内容完好保留
    let movedExportsDir = "";
    let sentinelInNewDir = "";
    fs.fsyncSync = function (fd) {
      origFsync.call(this, fd);
      if (!movedExportsDir) {
        movedExportsDir = path.join(sharedRoot, "exports-old");
        fs.renameSync(sharedExports, movedExportsDir);
        fs.mkdirSync(sharedExports, { recursive: true });
        sentinelInNewDir = path.join(sharedExports, "keep-me.md");
        fs.writeFileSync(sentinelInNewDir, "KEEP_NEW_DIR_FILE", "utf8");
      }
    };
    const r2 = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: [bm.json.item.id] });
    fs.fsyncSync = origFsync;
    assert.equal(r2.status, 403, "exports 目录身份变化必须拒绝发布 (403)");
    assert.equal(fs.readFileSync(sentinelInNewDir, "utf8"), "KEEP_NEW_DIR_FILE", "目录替换后不得误删新目录中的任何文件");
    fs.rmSync(movedExportsDir, { recursive: true, force: true });
    fs.rmSync(sentinelInNewDir, { force: true });

    // 场景 3：模拟 FUSE 不支持硬链接（linkSync 抛 EACCES）且目标文件发生碰撞 -> 通过 RENAME_NOREPLACE 原子跳过碰撞文件，原目标完好保留
    fs.linkSync = function () {
      const err = new Error("EACCES: FUSE hardlink unsupported");
      err.code = "EACCES";
      throw err;
    };
    const collideStamp = new Date().toISOString().slice(0, 19).replace(/[-:]/g, "").replace("T", "-");
    const preCollide = path.join(sharedExports, `bookmarks-${collideStamp}.md`);
    fs.writeFileSync(preCollide, "PRE_EXISTING_COLLISION_MUST_SURVIVE", "utf8");
    const r3 = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: [bm.json.item.id] });
    fs.linkSync = origLink;
    assert.equal(r3.status, 200, `无硬链环境下应通过 RENAME_NOREPLACE 安全原子发布，实际 ${r3.status}: ${JSON.stringify(r3.json)}`);
    assert.equal(fs.readFileSync(preCollide, "utf8"), "PRE_EXISTING_COLLISION_MUST_SURVIVE", "同名已有文件绝不得被覆写");
    assert.notEqual(r3.json.file, preCollide, "碰撞时必须发布到递增序号的新文件名");
    assert.ok(fs.readFileSync(r3.json.file, "utf8").includes("ATOMIC_BODY"));
    assert.equal(fs.readdirSync(sharedExports).filter((n) => n.startsWith(".part-")).length, 0, "共享目录不得残留 .part-* 临时文件");
    fs.rmSync(preCollide, { force: true });
    outFiles.push(r3.json.file);

    // 场景 4：共享目录同时拒绝硬链与内核 RENAME_NOREPLACE -> 绝不调用 GNU mv 静默退化，直接回退私有目录原子发布（shared: false）
    const fakeBinFallback = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "r2-h05-bin-fb-"));
    const realMv = execFileSync("sh", ["-c", "command -v mv"], { encoding: "utf8" }).trim();
    const realPy = execFileSync("sh", ["-c", "command -v python3 || true"], { encoding: "utf8" }).trim();
    const prevPath = process.env.PATH;
    try {
      const mvCalledFlag = path.join(fakeBinFallback, "mv-called");
      const mvArgsLog = path.join(fakeBinFallback, "mv-args");
      const fakeMvFb = path.join(fakeBinFallback, "mv");
      const fakePyFb = path.join(fakeBinFallback, "python3");
      // 4A：内核直调对共享目录返回 EINVAL (exit 11) -> 即使 PATH 里有宽容 mv，也必须禁止调用 mv 并直接回退私有目录
      fs.writeFileSync(fakeMvFb, `#!/bin/sh\necho "$*" > "${mvArgsLog}"\ntouch "${mvCalledFlag}"\nexec "${realMv}" "$@"\n`, { mode: 0o755 });
      fs.writeFileSync(
        fakePyFb,
        `#!/bin/sh\ncase "$*" in\n  *"${sharedExports}"*) printf '22'; exit 11;;\n  *) ${realPy ? `exec "${realPy}" "$@"` : "exit 120"};;\nesac\n`,
        { mode: 0o755 },
      );
      process.env.PATH = `${fakeBinFallback}:${prevPath}`;
      fs.linkSync = function (src, dst) {
        if (String(dst).startsWith(sharedExports)) {
          const err = new Error("EACCES: shared hardlink unsupported");
          err.code = "EACCES";
          throw err;
        }
        return origLink.call(this, src, dst);
      };
      const r4 = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: [bm.json.item.id] });
      assert.equal(r4.status, 200, `共享目录内核拒绝 RENAME_NOREPLACE 时应回退私有目录发布，实际 ${r4.status}: ${JSON.stringify(r4.json)}`);
      assert.equal(r4.json.shared, false, "回退私有目录发布后 shared 必须为 false");
      assert.equal(fs.existsSync(mvCalledFlag), false, "R3-H01: 内核明确拒绝 RENAME_NOREPLACE 后绝不得降级调用 GNU mv");
      assert.ok(r4.json.file.startsWith(path.join(CFG.home, "exports")), `产物应落盘私有目录: ${r4.json.file}`);
      assert.ok(fs.readFileSync(r4.json.file, "utf8").includes("ATOMIC_BODY"));
      outFiles.push(r4.json.file);

      // 4B：无 python3 助手 (exit 120) 时在受支持本地文件系统上才允许兜底 mv，且必须携带 --no-copy
      fs.rmSync(mvCalledFlag, { force: true });
      fs.rmSync(mvArgsLog, { force: true });
      fs.writeFileSync(fakePyFb, "#!/bin/sh\nexit 120\n", { mode: 0o755 });
      fs.writeFileSync(
        fakeMvFb,
        `#!/bin/sh\necho "$*" > "${mvArgsLog}"\ntouch "${mvCalledFlag}"\ncase "$*" in\n  *"${sharedExports}"*) echo "mv: unsupported" >&2; exit 1;;\n  *) exec "${realMv}" "$@";;\nesac\n`,
        { mode: 0o755 },
      );
      const r4b = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: [bm.json.item.id] });
      assert.equal(r4b.status, 200, `无 python3 时应按文件系统白名单兜底并回退私有目录: ${JSON.stringify(r4b.json)}`);
      assert.equal(r4b.json.shared, false);
      if (fs.existsSync(mvArgsLog)) {
        const mvArgs = fs.readFileSync(mvArgsLog, "utf8");
        assert.ok(mvArgs.includes("--no-copy") && mvArgs.includes("--update=none-fail"), `R3-H01: 兜底 mv 必须携带 --update=none-fail --no-copy，实际: ${mvArgs}`);
      }
      outFiles.push(r4b.json.file);

      // 场景 5：若连私有目录也同时拒绝硬链与 RENAME_NOREPLACE -> 必须 fail-closed（绝不回退普通 rename 覆盖已有目标）
      fs.writeFileSync(fakePyFb, "#!/bin/sh\nprintf '22'; exit 11\n", { mode: 0o755 });
      fs.writeFileSync(fakeMvFb, `#!/bin/sh\necho "mv: unrecognized option '--update'" >&2\nexit 1\n`, { mode: 0o755 });
      fs.linkSync = function () {
        const err = new Error("EPERM: hardlink blocked everywhere");
        err.code = "EPERM";
        throw err;
      };
      const r5 = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: [bm.json.item.id] });
      assert.ok(r5.status >= 400, `硬链与 RENAME_NOREPLACE 均不可用时必须 fail-closed，实际 ${r5.status}`);
    } finally {
      process.env.PATH = prevPath;
      fs.linkSync = origLink;
      fs.rmSync(fakeBinFallback, { recursive: true, force: true });
    }
  } finally {
    fs.fsyncSync = origFsync;
    fs.linkSync = origLink;
    if (prevShared === undefined) delete process.env.CCAPP_SHARED;
    else process.env.CCAPP_SHARED = prevShared;
    if (bmIds.length) await callRoute(routeBookmarks, "POST", "/api/bookmarks/del", { ids: bmIds });
    for (const f of outFiles) fs.rmSync(f, { force: true });
    fs.rmSync(sharedRoot, { recursive: true, force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("R2-M01: 单会话删除 201 轮提问后全部 201 个孤立起点持久落盘，新进程重启后首轮导出仍不串轮", async () => {
  const projDir = path.join(PATHS.projects, "r2-m01-orphan-201");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "r2-m01-" + crypto.randomUUID();
  const file = path.join(projDir, `${sid}.jsonl`);
  const rows = [];
  const uIds = [], aIds = [];
  for (let i = 0; i < 202; i++) {
    const u = crypto.randomUUID(), a = crypto.randomUUID();
    uIds.push(u); aIds.push(a);
    rows.push({ type: "user", sessionId: sid, uuid: u, cwd: CFG.workspace, message: { role: "user", content: `Q_${i}` } });
    rows.push({ type: "assistant", sessionId: sid, uuid: a, message: { role: "assistant", content: [{ type: "text", text: `B${i}_END_MARKER` }] } });
  }
  fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join("\n") + "\n");

  const bmIds = [];
  const outFiles = [];
  try {
    const bm0 = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: aIds[0], role: "assistant", excerpt: "B0" });
    assert.equal(bm0.status, 200);
    bmIds.push(bm0.json.item.id);

    // 保留 Q_0，连续删除其余 201 个提问
    for (let i = 1; i < 202; i++) {
      const d = deleteMessage(sid, `Q_${i}`, 0, "user", uIds[i]);
      assert.equal(d.ok, true, `删除 Q_${i} 应成功: ${JSON.stringify(d)}`);
    }
    assert.equal(getOrphanHeads(sid).size, 201, "内存中应保留全部 201 个孤立起点");

    // 校验磁盘持久化文件保留全部 201 个起点（不再被 slice(-200) 裁掉最老的 B1）
    const persisted = JSON.parse(fs.readFileSync(path.join(CFG.home, "ccapp-session-orphans.json"), "utf8"));
    assert.equal(persisted[sid]?.length, 201, "磁盘必须完整持久化全部 201 个孤立起点");

    // 启动全新 Node 子进程模拟网关重启，验证重载后的孤立边界与书签导出仍完整隔离 B0 与 B1
    const script = `
      import "./gateway/gw/config.mjs";
      import fs from "node:fs";
      import { getOrphanHeads } from "./gateway/gw/sessionops.mjs";
      import { exportBookmarksMarkdown } from "./gateway/gw/bookmarks.mjs";
      const sid = process.env.TEST_SID;
      const bmId = process.env.TEST_BMID;
      const orphans = getOrphanHeads(sid);
      const exp = await exportBookmarksMarkdown([bmId]);
      const md = fs.readFileSync(exp.file, "utf8");
      fs.rmSync(exp.file, { force: true });
      process.stdout.write(JSON.stringify({ orphanCount: orphans.size, hasB0: md.includes("B0_END_MARKER"), hasB1: md.includes("B1_END_MARKER") }));
    `;
    const repoRoot = path.resolve(path.dirname(new URL(import.meta.url).pathname), "../..");
    const rawOut = execFileSync(process.execPath, ["--input-type=module", "-e", script], {
      cwd: repoRoot,
      env: { ...process.env, TEST_SID: sid, TEST_BMID: bm0.json.item.id },
      encoding: "utf8",
    });
    const restartRes = JSON.parse(rawOut);
    assert.equal(restartRes.orphanCount, 201, "重启后必须完整重载全部 201 个孤立起点");
    assert.equal(restartRes.hasB0, true);
    assert.equal(restartRes.hasB1, false, "重启后导出 B0 绝不能重新串入 B1");
  } finally {
    if (bmIds.length) await callRoute(routeBookmarks, "POST", "/api/bookmarks/del", { ids: bmIds });
    for (const f of outFiles) fs.rmSync(f, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("R2-M02: 200 字符边界空格、CRLF 截断、代理对边界与 8 MiB 窗口外精确匹配均不再误认领", async () => {
  // 1) 第 200 个字符恰好为空格（199 个 x + " A" vs 199 个 x + "B"）
  const f1 = path.join(DIR, `r2-m02-sp-${crypto.randomUUID()}.jsonl`);
  const a1 = crypto.randomUUID(), a2 = crypto.randomUUID();
  fs.writeFileSync(f1, [
    { type: "user", uuid: crypto.randomUUID(), message: { role: "user", content: "q1" } },
    { type: "assistant", uuid: a1, message: { role: "assistant", content: [{ type: "text", text: "x".repeat(199) + " A" }] } },
    { type: "user", uuid: crypto.randomUUID(), message: { role: "user", content: "q2" } },
    { type: "assistant", uuid: a2, message: { role: "assistant", content: [{ type: "text", text: "x".repeat(199) + "B" }] } },
  ].map((r) => JSON.stringify(r)).join("\n") + "\n");
  const headSp = "x".repeat(199) + " "; // 与 Android DrawerLogic.normalizeBookmarkHead 产出一致
  assert.equal((await claimTail(f1, "assistant", headSp, 0))?.uuid, a1, "第 200 字符空格不得被二次 trimEnd 导致误认领后续回复");
  fs.rmSync(f1, { force: true });

  // 2) CRLF 位于截断位置之前 + emoji 代理对位于第 199/200 字符
  const f2 = path.join(DIR, `r2-m02-crlf-${crypto.randomUUID()}.jsonl`);
  const b1 = crypto.randomUUID(), b2 = crypto.randomUUID();
  const body1 = "a\r\n".repeat(66) + "X😀TAIL1"; // 归一化后 66*2 + 1 = 133；扩展到 199 边界：
  const bodySur1 = "a\r\n".repeat(99) + "😀FIRST"; // 归一化后 len=198 + "😀"(2) = 200
  const bodySur2 = "a\r\n".repeat(99) + "🚀SECOND";
  const bodyShift1 = "a\r\n".repeat(99) + "Z😀FIRST"; // 归一化后 index 198='Z', 199=high surrogate -> 截断到 199
  fs.writeFileSync(f2, [
    { type: "user", uuid: crypto.randomUUID(), message: { role: "user", content: "q1" } },
    { type: "assistant", uuid: b1, message: { role: "assistant", content: [{ type: "text", text: bodyShift1 }] } },
    { type: "user", uuid: crypto.randomUUID(), message: { role: "user", content: "q2" } },
    { type: "assistant", uuid: b2, message: { role: "assistant", content: [{ type: "text", text: bodySur2 }] } },
  ].map((r) => JSON.stringify(r)).join("\n") + "\n");
  const normHead = "a\n".repeat(99) + "Z"; // 199 字符，不拆分代理对
  assert.equal((await claimTail(f2, "assistant", normHead, 0))?.uuid, b1, "CRLF 归一与代理对安全截断必须精确命中第一轮");
  assert.ok(body1.length > 0 && bodySur1.length > 0);
  fs.rmSync(f2, { force: true });

  // 3) 精确匹配在 8 MiB 窗口之外、窗口内仅有宽松匹配 -> 必须返回 null，绝不误认领窗口内宽松候选
  const f3 = path.join(DIR, `r2-m02-8m-${crypto.randomUUID()}.jsonl`);
  const c1 = crypto.randomUUID(), c2 = crypto.randomUUID();
  const chunks = [
    JSON.stringify({ type: "user", uuid: crypto.randomUUID(), message: { role: "user", content: "q1" } }) + "\n",
    JSON.stringify({ type: "assistant", uuid: c1, message: { role: "assistant", content: [{ type: "text", text: "a\n\nb" }] } }) + "\n",
  ];
  const pad = "Z".repeat(256 * 1024);
  for (let i = 0; i < 36; i++) {
    chunks.push(JSON.stringify({ type: "progress", uuid: crypto.randomUUID(), data: { blob: pad } }) + "\n");
  }
  chunks.push(
    JSON.stringify({ type: "user", uuid: crypto.randomUUID(), message: { role: "user", content: "q2" } }) + "\n",
    JSON.stringify({ type: "assistant", uuid: c2, message: { role: "assistant", content: [{ type: "text", text: "a b different" }] } }) + "\n",
  );
  fs.writeFileSync(f3, chunks.join(""), "utf8");
  assert.ok(fs.statSync(f3).size > 8 * 1024 * 1024, "测试文件应大于 8 MiB");
  assert.equal(await claimTail(f3, "assistant", "a\n\nb", 0), null, "8 MiB 截断扫描未找到精确候选时绝不得回退宽松匹配误认领 c2");
  fs.rmSync(f3, { force: true });
});

test("R2-M03: findLineOffset/lineHas 严格校验顶层 ev.uuid，跳过工具输入中的嵌套 uuid 字串（紧凑与带空格 JSON）", async () => {
  const projDir = path.join(PATHS.projects, "r2-m03-nested-uuid");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "r2-m03-" + crypto.randomUUID();
  const file = path.join(projDir, `${sid}.jsonl`);
  const u0 = crypto.randomUUID(), a0 = crypto.randomUUID();
  const u1 = crypto.randomUUID(), targetUuid = crypto.randomUUID();
  const u2 = crypto.randomUUID(), a2 = crypto.randomUUID();
  const rows = [
    { type: "user", sessionId: sid, uuid: u0, cwd: CFG.workspace, message: { role: "user", content: "Q0_BIG_" + "P".repeat(2500) } },
    { type: "assistant", sessionId: sid, uuid: a0, message: { role: "assistant", content: [{ type: "text", text: "A0" }] } },
    { type: "user", sessionId: sid, uuid: u1, cwd: CFG.workspace, message: { role: "user", content: "Q1" } },
    { type: "assistant", sessionId: sid, uuid: targetUuid, message: { role: "assistant", content: [{ type: "text", text: "REAL_TARGET_FULL_BODY" }] } },
    { type: "user", sessionId: sid, uuid: u2, cwd: CFG.workspace, message: { role: "user", content: "Q2" } },
    // 后续工具输入中包含与目标完全相同的嵌套 "uuid":"<target>"（紧凑和带空格两种形式）
    { type: "assistant", sessionId: sid, uuid: a2, message: { role: "assistant", content: [{ type: "tool_use", id: "t_nest", name: "Bash", input: { rawCompact: `{"uuid":"${targetUuid}"}`, rawSpaced: `{"uuid": "${targetUuid}"}` } }] } },
  ];
  fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join("\n") + "\n");

  const bmIds = [];
  const outFiles = [];
  try {
    const bm = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: targetUuid, role: "assistant", excerpt: "SHORT_EXCERPT" });
    assert.equal(bm.status, 200);
    bmIds.push(bm.json.item.id);
    const oldOff = bm.json.item.off;

    // 删除 Q0 使真实偏移大幅前移，此时 oldOff 落在 targetUuid 之后、嵌套工具行之前
    const del = deleteMessage(sid, "Q0_BIG_" + "P".repeat(2500), 0, "user", u0);
    assert.equal(del.ok, true, JSON.stringify(del));

    const realOff = await findLineOffset(file, targetUuid);
    assert.ok(realOff >= 0 && realOff < oldOff, "删除 Q0 后真实偏移应前移到 oldOff 之前");
    assert.equal(await findLineOffset(file, targetUuid, oldOff), -1, "带过期 oldOff 向后查绝不能误命中后续工具输入中的嵌套 uuid");
    const toolLineOff = await findLineOffset(file, a2);
    assert.equal(await lineHas(file, toolLineOff, targetUuid), false, "lineHas 绝不能把工具输入中的嵌套 uuid 当成顶层事件 uuid");

    // 原生锚点路由 + 书签导出均应正确回退全文件重搜并命中真实消息
    const navRes = await callRoute(routeNative, "GET", `/api/native/session/${sid}?anchor=${encodeURIComponent(targetUuid)}&off=${oldOff}&limit=120`);
    assert.equal(navRes.status, 200);
    assert.equal(navRes.json.anchored, true);
    assert.ok(navRes.json.blocks.some((b) => String(b.text || "").includes("REAL_TARGET_FULL_BODY")), "锚点路由应完整定位到真实消息");

    const exp = await exportBookmarksMarkdown([bm.json.item.id]);
    outFiles.push(exp.file);
    assert.equal(exp.excerptOnlyCount || 0, 0, "偏移失效遇到嵌套 uuid 时导出不得降级为摘录");
    assert.ok(fs.readFileSync(exp.file, "utf8").includes("REAL_TARGET_FULL_BODY"), "导出必须包含完整正文");
  } finally {
    if (bmIds.length) await callRoute(routeBookmarks, "POST", "/api/bookmarks/del", { ids: bmIds });
    for (const f of outFiles) fs.rmSync(f, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("R2-M04: 末行无 LF 换行符且恰好到达 limit*4 分页上限时，锚点页与书签导出均不得漏掉最后一段正文", async () => {
  const projDir = path.join(PATHS.projects, "r2-m04-no-trailing-lf");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "r2-m04-" + crypto.randomUUID();
  const file = path.join(projDir, `${sid}.jsonl`);
  const u1 = crypto.randomUUID(), aFinal = crypto.randomUUID();
  const rows = [
    { type: "user", sessionId: sid, uuid: u1, cwd: CFG.workspace, message: { role: "user", content: "Q_NO_LF" } },
  ];
  // 160 对工具调用 = 320 条 item（刚好触达 export 的 limit=80 -> 80*4=320；同时验证 native limit=40 -> 40*4=160）
  for (let i = 0; i < 160; i++) {
    const tid = `nolf_t_${i}`;
    rows.push({ type: "assistant", sessionId: sid, uuid: crypto.randomUUID(), message: { role: "assistant", content: [{ type: "tool_use", id: tid, name: "Bash", input: { command: `c${i}` } }] } });
    rows.push({ type: "user", sessionId: sid, uuid: crypto.randomUUID(), message: { role: "user", content: [{ type: "tool_result", tool_use_id: tid, content: `r${i}` }] } });
  }
  rows.push({ type: "assistant", sessionId: sid, uuid: aFinal, message: { role: "assistant", content: [{ type: "text", text: "FINAL_TEXT_WITHOUT_TRAILING_LF" }] } });
  // 故意不加末尾 \n
  fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join("\n"), "utf8");

  const bmIds = [];
  const outFiles = [];
  try {
    // 1) readSessionForward 在刚好触发 limit*4 时返回末行起点而非 EOF，下次续读可完整拿到末行
    const chunk1 = await readSessionForward(file, { after: 0, limit: 80 });
    assert.ok(chunk1.next < fs.statSync(file).size, "未消费的无 LF 末行必须保留起点作为 next，不得直接跳到 EOF");
    const chunk2 = await readSessionForward(file, { after: chunk1.next, limit: 80 });
    assert.ok(chunk2.items.some((it) => String(it.text || "").includes("FINAL_TEXT_WITHOUT_TRAILING_LF")), "续读必须完整读取无 LF 末行正文");

    // 2) 原生锚点页（limit=40 -> limit*4=160）必须包含最终正文
    const navRes = await callRoute(routeNative, "GET", `/api/native/session/${sid}?anchor=${encodeURIComponent(u1)}&off=0&limit=40`);
    assert.equal(navRes.status, 200);
    assert.ok(navRes.json.blocks.some((b) => String(b.text || "").includes("FINAL_TEXT_WITHOUT_TRAILING_LF")), "原生锚点页不得漏掉无 LF 末行正文");

    // 3) 给第一条工具行或最终正文加书签，书签全文导出必须完整包含末行正文
    const firstToolUuid = rows[1].uuid;
    const bm = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: firstToolUuid, role: "assistant", excerpt: "tool" });
    assert.equal(bm.status, 200);
    bmIds.push(bm.json.item.id);
    const exp = await exportBookmarksMarkdown([bm.json.item.id]);
    outFiles.push(exp.file);
    assert.ok(fs.readFileSync(exp.file, "utf8").includes("FINAL_TEXT_WITHOUT_TRAILING_LF"), "书签导出绝不得静默漏掉无 LF 末行正文");
  } finally {
    if (bmIds.length) await callRoute(routeBookmarks, "POST", "/api/bookmarks/del", { ids: bmIds });
    for (const f of outFiles) fs.rmSync(f, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("R2-M05: 原消息已删仅剩书签时，导出返回 excerptOnlyCount=1 并在 Markdown 中显式标注仅含摘录（中英文）", async () => {
  const projDir = path.join(PATHS.projects, "r2-m05-excerpt-notice");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "r2-m05-" + crypto.randomUUID();
  const file = path.join(projDir, `${sid}.jsonl`);
  const u1 = crypto.randomUUID(), a1 = crypto.randomUUID();
  fs.writeFileSync(file, [
    { type: "user", sessionId: sid, uuid: u1, cwd: CFG.workspace, message: { role: "user", content: "Q1" } },
    { type: "assistant", sessionId: sid, uuid: a1, message: { role: "assistant", content: [{ type: "text", text: "ORIGINAL_FULL_BODY" }] } },
  ].map((r) => JSON.stringify(r)).join("\n") + "\n");

  const bmIds = [];
  const outFiles = [];
  try {
    const bm = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: a1, role: "assistant", excerpt: "EXCERPT_ONLY_FALLBACK" });
    assert.equal(bm.status, 200);
    bmIds.push(bm.json.item.id);

    // 删除原回复，仅保留书签
    assert.equal(deleteMessage(sid, "Q1", 0, "bot", u1, a1).ok, true);

    const expZh = await exportBookmarksMarkdown([bm.json.item.id], { lang: "zh" });
    outFiles.push(expZh.file);
    assert.equal(expZh.count, 1);
    assert.equal(expZh.excerptOnlyCount, 1);
    const mdZh = fs.readFileSync(expZh.file, "utf8");
    assert.ok(mdZh.includes("EXCERPT_ONLY_FALLBACK"));
    assert.ok(mdZh.includes("仅导出书签摘录"), "中文 Markdown 必须显式标注仅导出书签摘录");

    const expEn = await exportBookmarksMarkdown([bm.json.item.id], { lang: "en" });
    outFiles.push(expEn.file);
    assert.equal(expEn.excerptOnlyCount, 1);
    const mdEn = fs.readFileSync(expEn.file, "utf8");
    assert.ok(/only the bookmark excerpt/i.test(mdEn), `英文 Markdown 必须显式标注仅摘录: ${mdEn}`);
  } finally {
    if (bmIds.length) await callRoute(routeBookmarks, "POST", "/api/bookmarks/del", { ids: bmIds });
    for (const f of outFiles) fs.rmSync(f, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("R3-H01: 直调内核 SYS_renameat2(RENAME_NOREPLACE) 零调 mv 完成碰撞跳过；fsTypeOfPath 识别 FUSE；私有回落不足空间返 507", async () => {
  // 1) fsTypeOfPath 解析合成 mountinfo：准确区分 f2fs / fuse / sdcardfs / 转义空格挂载点
  const sampleMountInfo = [
    "17 1 254:71 / /data rw,noatime - f2fs /dev/block/dm-71 rw",
    "18 17 0:162 / /storage/emulated/0 rw,nosuid - fuse /dev/fuse rw",
    "19 18 0:163 / /storage/emulated/0/My\\040USB rw - exfat /dev/block/sda1 rw",
    "20 1 8:1 / /var/tmp rw - ext4 /dev/sda1 rw",
  ].join("\n");
  assert.equal(fsTypeOfPath("/data/user/0/ha.chi.neo/files/home/exports", sampleMountInfo), "f2fs");
  assert.equal(fsTypeOfPath("/storage/emulated/0/hachineo/exports", sampleMountInfo), "fuse");
  assert.equal(fsTypeOfPath("/storage/emulated/0/My USB/exports", sampleMountInfo), "exfat");
  assert.equal(fsTypeOfPath("/var/tmp/exports", sampleMountInfo), "ext4");

  const projDir = path.join(PATHS.projects, "r3-h01-syscall-and-space");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "r3-h01-" + crypto.randomUUID();
  const file = path.join(projDir, `${sid}.jsonl`);
  const u1 = crypto.randomUUID(), a1 = crypto.randomUUID();
  fs.writeFileSync(file, [
    { type: "user", sessionId: sid, uuid: u1, cwd: CFG.workspace, message: { role: "user", content: "Q" } },
    { type: "assistant", sessionId: sid, uuid: a1, message: { role: "assistant", content: [{ type: "text", text: "R3_H01_BODY" }] } },
  ].map((r) => JSON.stringify(r)).join("\n") + "\n");

  const bmIds = [];
  const outFiles = [];
  const prevShared = process.env.CCAPP_SHARED;
  const prevPath = process.env.PATH;
  const origLink = fs.linkSync;
  const origStatfs = fs.statfsSync;
  const sharedRoot = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "r3-h01-shared-"));
  const poisonBin = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "r3-h01-poison-"));
  try {
    const bm = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: a1, role: "assistant", excerpt: "H01" });
    assert.equal(bm.status, 200);
    bmIds.push(bm.json.item.id);
    process.env.CCAPP_SHARED = sharedRoot;
    const sharedExports = path.join(sharedRoot, "exports");

    // 2) 真实内核 SYS_renameat2：投毒 mv（一旦调用直接 exit 99 并落标记）且禁用硬链 -> 必须零调用 mv 完成发布与同秒 EEXIST 碰撞跳过
    const mvPoisonFlag = path.join(poisonBin, "mv-poison-hit");
    fs.writeFileSync(path.join(poisonBin, "mv"), `#!/bin/sh\ntouch "${mvPoisonFlag}"\nexit 99\n`, { mode: 0o755 });
    process.env.PATH = `${poisonBin}:${prevPath}`;
    fs.linkSync = () => { const e = new Error("EACCES"); e.code = "EACCES"; throw e; };
    const rA = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: [bm.json.item.id] });
    const rB = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: [bm.json.item.id] });
    assert.equal(rA.status, 200, `直调 renameat2 发布应成功: ${JSON.stringify(rA.json)}`);
    assert.equal(rB.status, 200, `同秒碰撞经 EEXIST 跳过发布应成功: ${JSON.stringify(rB.json)}`);
    assert.notEqual(rA.json.file, rB.json.file, "两次同秒发布绝不能覆写同一目标文件");
    assert.equal(fs.existsSync(mvPoisonFlag), false, "存在 python3 时应直调内核 SYS_renameat2，完全不经过 GNU mv");
    outFiles.push(rA.json.file, rB.json.file);

    // 3) 私有目录回落前空间不足校验：共享目录有 1 GiB 但内核拒 RENAME_NOREPLACE，私有目录仅剩 4 MiB -> 必须返 507 且零残留
    fs.writeFileSync(path.join(poisonBin, "python3"), "#!/bin/sh\nprintf '22'; exit 11\n", { mode: 0o755 });
    const privExports = path.join(CFG.home, "exports");
    const privBefore = fs.existsSync(privExports) ? fs.readdirSync(privExports) : [];
    fs.statfsSync = (p) => {
      if (String(p).startsWith(privExports)) return { bavail: (4 << 20) / 4096, bsize: 4096 };
      return { bavail: (1024 << 20) / 4096, bsize: 4096 };
    };
    const r507 = await callRoute(routeBookmarks, "POST", "/api/bookmarks/export", { ids: [bm.json.item.id] });
    assert.equal(r507.status, 507, `私有回落目录空间不足必须返回 507，实际 ${r507.status}: ${JSON.stringify(r507.json)}`);
    const privAfter = fs.existsSync(privExports) ? fs.readdirSync(privExports) : [];
    assert.deepEqual(privAfter, privBefore, "私有目录空间不足返 507 后不得残留任何 .part-* 或半截产物");
    assert.equal(fs.readdirSync(sharedExports).filter((n) => n.startsWith(".part-")).length, 0, "共享目录不得残留 .part-* 临时文件");
  } finally {
    fs.statfsSync = origStatfs;
    fs.linkSync = origLink;
    process.env.PATH = prevPath;
    if (prevShared === undefined) delete process.env.CCAPP_SHARED;
    else process.env.CCAPP_SHARED = prevShared;
    if (bmIds.length) await callRoute(routeBookmarks, "POST", "/api/bookmarks/del", { ids: bmIds });
    for (const f of outFiles) fs.rmSync(f, { force: true });
    fs.rmSync(poisonBin, { recursive: true, force: true });
    fs.rmSync(sharedRoot, { recursive: true, force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("R3-H02: 孤立起点为 tool_result 或不可见事件紧跟 tool_result 时，正反向分页、ui-blocks 与导出均不串轮", async () => {
  const projDir = path.join(PATHS.projects, "r3-h02-tool-result-orphan");
  fs.mkdirSync(projDir, { recursive: true });
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC);
  const bmIds = [];
  const outFiles = [];

  const runCase = async (name, withLeadingInvisible) => {
    const sid = `r3-h02-${name}-${crypto.randomUUID()}`;
    const file = path.join(projDir, `${sid}.jsonl`);
    const u1 = crypto.randomUUID(), a1 = crypto.randomUUID(), u2 = crypto.randomUUID();
    const inv = crypto.randomUUID(), trUuid = crypto.randomUUID(), a2 = crypto.randomUUID();
    const rows = [
      { type: "user", sessionId: sid, uuid: u1, cwd: CFG.workspace, message: { role: "user", content: "Q1" } },
      { type: "assistant", sessionId: sid, uuid: a1, message: { role: "assistant", content: [{ type: "text", text: `A1_ONLY_${name}` }] } },
      { type: "user", sessionId: sid, uuid: u2, cwd: CFG.workspace, message: { role: "user", content: "Q2_DEL" } },
    ];
    if (withLeadingInvisible) {
      rows.push({ type: "progress", sessionId: sid, uuid: inv, data: { step: 1 } });
    }
    rows.push(
      { type: "user", sessionId: sid, uuid: trUuid, cwd: CFG.workspace, message: { role: "user", content: [{ type: "tool_result", tool_use_id: `tu_${name}`, content: "tool-out" }] } },
      { type: "assistant", sessionId: sid, uuid: a2, message: { role: "assistant", content: [{ type: "text", text: `A2_SECRET_${name}` }] } },
    );
    fs.writeFileSync(file, rows.map((r) => JSON.stringify(r)).join("\n") + "\n");

    const bm = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: a1, role: "assistant", excerpt: `A1_${name}` });
    assert.equal(bm.status, 200);
    bmIds.push(bm.json.item.id);

    const del = deleteMessage(sid, "Q2_DEL", 0, "user", u2);
    assert.equal(del.ok, true, JSON.stringify(del));
    const orphans = getOrphanHeads(sid);
    assert.equal(orphans.has(withLeadingInvisible ? inv : trUuid), true, `${name}: 孤立起点应落在首条剩余事件`);

    // 1) 正向读取与反向读取均必须跨过 tool_result 把 orphanHead 传递给 A2
    const fwd = await readSessionForward(file, { after: 0, limit: 20, orphanHeads: orphans });
    const a2Fwd = fwd.items.find((it) => it.role === "assistant" && String(it.text || "").includes(`A2_SECRET_${name}`));
    assert.equal(a2Fwd?.orphanHead, true, `${name}: readSessionForward 必须跨 tool_result 把 orphanHead 传给 A2`);

    const back = await readSessionPage(file, { limit: 20, orphanHeads: orphans });
    const a2Back = back.items.find((it) => it.role === "assistant" && String(it.text || "").includes(`A2_SECRET_${name}`));
    assert.equal(a2Back?.orphanHead, true, `${name}: readSessionPage 必须跨 tool_result 把 orphanHead 传给 A2`);

    // 2) ui-blocks.js 直接接收 tool_result 带 orphanHead 时也必须强制切分 A1 与 A2
    const rawItems = [
      { role: "assistant", uuid: a1, eventUuid: a1, text: `A1_ONLY_${name}` },
      { role: "tool_result", id: `tu_${name}`, ok: true, text: "tool-out", eventUuid: trUuid, orphanHead: true },
      { role: "assistant", uuid: a2, eventUuid: a2, text: `A2_SECRET_${name}` },
    ];
    const directBlocks = mod.itemsToBlocks(rawItems, { pageKey: "o0", mergeProse: true }).blocks;
    const b1 = directBlocks.find((b) => String(b.text || "").includes(`A1_ONLY_${name}`));
    const b2 = directBlocks.find((b) => String(b.text || "").includes(`A2_SECRET_${name}`));
    assert.ok(b1 && b2 && b1.msgId !== b2.msgId, `${name}: ui-blocks itemsToBlocks 遇到带 orphanHead 的 tool_result 必须切分消息`);

    // 3) 原生会话路由必须渲染成两条独立助手消息，书签导出 A1 绝不能串入 A2
    const navRes = await callRoute(routeNative, "GET", `/api/native/session/${sid}?limit=120`);
    assert.equal(navRes.status, 200);
    const nb1 = navRes.json.blocks.find((b) => String(b.text || "").includes(`A1_ONLY_${name}`));
    const nb2 = navRes.json.blocks.find((b) => String(b.text || "").includes(`A2_SECRET_${name}`));
    assert.ok(nb1 && nb2 && nb1.msgId !== nb2.msgId, `${name}: routeNative 必须把 A1 与 A2 拆分为两条独立消息`);

    const exp = await exportBookmarksMarkdown([bm.json.item.id]);
    outFiles.push(exp.file);
    const md = fs.readFileSync(exp.file, "utf8");
    assert.ok(md.includes(`A1_ONLY_${name}`), `${name}: 导出应包含 A1`);
    assert.ok(!md.includes(`A2_SECRET_${name}`), `${name}: 导出 A1 绝不能串入 A2`);
  };

  try {
    await runCase("inv-then-tr", true);
    await runCase("tr-head", false);
  } finally {
    if (bmIds.length) await callRoute(routeBookmarks, "POST", "/api/bookmarks/del", { ids: bmIds });
    for (const f of outFiles) fs.rmSync(f, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("R3-H05: 单句柄一致读仅打开会话文件 1 次并捕获同尺寸 mtime 改写；rewindTurn 递增代次并清理截断后的失效孤立边界", async () => {
  const projDir = path.join(PATHS.projects, "r3-h05-single-fh-and-rewind");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "r3-h05-" + crypto.randomUUID();
  const file = path.join(projDir, `${sid}.jsonl`);
  const u1 = crypto.randomUUID(), a1 = crypto.randomUUID();
  const u2 = crypto.randomUUID(), a2 = crypto.randomUUID();
  const u3 = crypto.randomUUID(), a3 = crypto.randomUUID();
  const u4 = crypto.randomUUID(), a4 = crypto.randomUUID();
  fs.writeFileSync(file, [
    { type: "user", sessionId: sid, uuid: u1, cwd: CFG.workspace, message: { role: "user", content: "Q1" } },
    { type: "assistant", sessionId: sid, uuid: a1, message: { role: "assistant", content: [{ type: "text", text: "A1_BODY" }] } },
    { type: "user", sessionId: sid, uuid: u2, cwd: CFG.workspace, message: { role: "user", content: "Q2" } },
    { type: "assistant", sessionId: sid, uuid: a2, message: { role: "assistant", content: [{ type: "text", text: "A2_ORPHAN_KEPT" }] } },
    { type: "user", sessionId: sid, uuid: u3, cwd: CFG.workspace, message: { role: "user", content: "Q3_REWIND_HERE" } },
    { type: "assistant", sessionId: sid, uuid: a3, message: { role: "assistant", content: [{ type: "text", text: "A3_DROPPED" }] } },
    { type: "user", sessionId: sid, uuid: u4, cwd: CFG.workspace, message: { role: "user", content: "Q4_DEL" } },
    { type: "assistant", sessionId: sid, uuid: a4, message: { role: "assistant", content: [{ type: "text", text: "A4_ORPHAN_DROPPED" }] } },
  ].map((r) => JSON.stringify(r)).join("\n") + "\n");

  const bmIds = [];
  const outFiles = [];
  const origOpen = fs.promises.open;
  try {
    // 1) 单句柄复测：带过期 off（强迫同时经过 lineHas + findLineOffset + readSessionForward），单次导出仅 open 会话文件 1 次
    const bm = await callRoute(routeBookmarks, "POST", "/api/bookmarks", { session: sid, uuid: a3, role: "assistant", excerpt: "A3" });
    assert.equal(bm.status, 200);
    bmIds.push(bm.json.item.id);
    // 故意通过重写首行长度让已保存 off 失效，触发 lineHas -> findLineOffset -> readSessionForward 完整链路
    const origRaw = fs.readFileSync(file, "utf8");
    fs.writeFileSync(file, origRaw.replace('"Q1"', '"Q1_SHIFTED_OFF"'));

    let openCount = 0;
    fs.promises.open = function (p, ...rest) {
      if (String(p) === file) openCount++;
      return origOpen.call(this, p, ...rest);
    };
    const exp1 = await exportBookmarksMarkdown([bm.json.item.id]);
    fs.promises.open = origOpen;
    outFiles.push(exp1.file);
    assert.equal(openCount, 1, `R3-H05: 单次一致读全程复用同一只读句柄，open 次数应为 1，实际 ${openCount}`);
    assert.ok(fs.readFileSync(exp1.file, "utf8").includes("A3_DROPPED"));

    // 2) 同尺寸原地覆盖改写（仅 mtimeMs 变化，inode 与 size 均不变）：每次读后改动 mtime 必须触发重试，连续 3 次返回 409
    let touchCount = 0;
    fs.promises.open = async function (p, ...rest) {
      const fh = await origOpen.call(this, p, ...rest);
      if (String(p) === file) {
        const origClose = fh.close.bind(fh);
        fh.close = async () => {
          const r = await origClose();
          touchCount++;
          const future = new Date(Date.now() + touchCount * 5000);
          fs.utimesSync(file, future, future);
          return r;
        };
      }
      return fh;
    };
    await assert.rejects(
      () => exportBookmarksMarkdown([bm.json.item.id]),
      (err) => err && err.status === 409,
      "R3-H05: 同尺寸原地改写导致 mtimeMs 变化时必须触发重试并在耗尽后返 409",
    );
    fs.promises.open = origOpen;
    assert.equal(touchCount, 3, "应完整重试 3 次后返回 409");

    // 3) rewindTurn 必须推进 SESSION_EDIT_GEN，同时清理被截断行的失效 ORPHAN_HEADS、保留截断前的合法 ORPHAN_HEADS
    assert.equal(deleteMessage(sid, "Q2", 0, "user", u2).ok, true);
    assert.equal(deleteMessage(sid, "Q4_DEL", 0, "user", u4).ok, true);
    assert.equal(getOrphanHeads(sid).has(a2), true, "前置条件：a2 为孤立起点");
    assert.equal(getOrphanHeads(sid).has(a4), true, "前置条件：a4 为孤立起点");
    const genBeforeRewind = getSessionEditSnapshot(sid).gen;
    const rw = await rewindTurn(sid, { uuid: u3 });
    assert.equal(rw.ok, true, JSON.stringify(rw));
    assert.ok(getSessionEditSnapshot(sid).gen > genBeforeRewind, "R3-H05: rewindTurn 必须递增 SESSION_EDIT_GEN");
    const afterOrphans = getOrphanHeads(sid);
    assert.equal(afterOrphans.has(a2), true, "截断位置之前的孤立起点 a2 必须保留");
    assert.equal(afterOrphans.has(a4), false, "被 rewindTurn 截断掉的失效孤立起点 a4 必须被清理");
  } finally {
    fs.promises.open = origOpen;
    if (bmIds.length) await callRoute(routeBookmarks, "POST", "/api/bookmarks/del", { ids: bmIds });
    for (const f of outFiles) fs.rmSync(f, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("R3-M01: 项目子目录不可读时 saveOrphans 不误清在用孤立边界；saveOrphans 失败时 deleteMessage 不留脏盘", async () => {
  const projA = path.join(PATHS.projects, "r3-m01-proj-a");
  const projB = path.join(PATHS.projects, "r3-m01-proj-b");
  fs.mkdirSync(projA, { recursive: true });
  fs.mkdirSync(projB, { recursive: true });
  const sidA = "r3-m01-a-" + crypto.randomUUID();
  const sidB = "r3-m01-b-" + crypto.randomUUID();
  const fileA = path.join(projA, `${sidA}.jsonl`);
  const fileB = path.join(projB, `${sidB}.jsonl`);
  const ua1 = crypto.randomUUID(), aa1 = crypto.randomUUID(), ua2 = crypto.randomUUID(), aa2 = crypto.randomUUID();
  const ub1 = crypto.randomUUID(), ab1 = crypto.randomUUID(), ub2 = crypto.randomUUID(), ab2 = crypto.randomUUID();
  const ua3 = crypto.randomUUID(), aa3 = crypto.randomUUID();
  fs.writeFileSync(fileA, [
    { type: "user", sessionId: sidA, uuid: ua1, cwd: CFG.workspace, message: { role: "user", content: "QA1" } },
    { type: "assistant", sessionId: sidA, uuid: aa1, message: { role: "assistant", content: [{ type: "text", text: "AA1" }] } },
    { type: "user", sessionId: sidA, uuid: ua2, cwd: CFG.workspace, message: { role: "user", content: "QA2" } },
    { type: "assistant", sessionId: sidA, uuid: aa2, message: { role: "assistant", content: [{ type: "text", text: "AA2" }] } },
    { type: "user", sessionId: sidA, uuid: ua3, cwd: CFG.workspace, message: { role: "user", content: "QA3" } },
    { type: "assistant", sessionId: sidA, uuid: aa3, message: { role: "assistant", content: [{ type: "text", text: "AA3" }] } },
  ].map((r) => JSON.stringify(r)).join("\n") + "\n");
  fs.writeFileSync(fileB, [
    { type: "user", sessionId: sidB, uuid: ub1, cwd: CFG.workspace, message: { role: "user", content: "QB1" } },
    { type: "assistant", sessionId: sidB, uuid: ab1, message: { role: "assistant", content: [{ type: "text", text: "AB1" }] } },
    { type: "user", sessionId: sidB, uuid: ub2, cwd: CFG.workspace, message: { role: "user", content: "QB2" } },
    { type: "assistant", sessionId: sidB, uuid: ab2, message: { role: "assistant", content: [{ type: "text", text: "AB2" }] } },
  ].map((r) => JSON.stringify(r)).join("\n") + "\n");

  const origStatSync = fs.statSync;
  const origOpenSync = fs.openSync;
  try {
    // 先让 sidB 产生一个持久孤立起点 ab2
    assert.equal(deleteMessage(sidB, "QB2", 0, "user", ub2).ok, true);
    assert.equal(getOrphanHeads(sidB).has(ab2), true);

    // 1) 模拟 projB 子目录瞬间 EACCES 不可读（sessionFilePresence 返回 unreadable），此时触发 sidA 删除调用 saveOrphans()：绝不能把 sidB 的孤立边界清掉
    fs.statSync = function (p, ...rest) {
      if (String(p).startsWith(projB + path.sep)) {
        const e = new Error("EACCES: projB unreadable");
        e.code = "EACCES";
        throw e;
      }
      return origStatSync.call(this, p, ...rest);
    };
    assert.equal(deleteMessage(sidA, "QA2", 0, "user", ua2).ok, true);
    fs.statSync = origStatSync;
    assert.equal(getOrphanHeads(sidB).has(ab2), true, "R3-M01: 子目录不可读时 saveOrphans 绝不得清空 sidB 的在用孤立边界");
    const persisted = JSON.parse(fs.readFileSync(path.join(CFG.home, "ccapp-session-orphans.json"), "utf8"));
    assert.ok(Array.isArray(persisted[sidB]) && persisted[sidB].includes(ab2), "R3-M01: 落盘文件中必须完整保留 sidB 孤立边界");

    // 2) 模拟盘满 ENOSPC 导致 saveOrphans() 落盘失败（writeAtomic 通过 openSync 创建 .ccapp-session-orphans.json.tmp-*）：
    //    deleteMessage 必须在 rename 替换会话文件前就失败，原文件字节不变且零 .tmp-del-* 残留
    const beforeBytes = fs.readFileSync(fileA, "utf8");
    fs.openSync = function (p, ...rest) {
      if (path.basename(String(p)).includes("ccapp-session-orphans.json")) {
        const e = new Error("ENOSPC: no space left");
        e.code = "ENOSPC";
        throw e;
      }
      return origOpenSync.call(this, p, ...rest);
    };
    const delFail = deleteMessage(sidA, "QA3", 0, "user", ua3);
    fs.openSync = origOpenSync;
    assert.equal(delFail.ok, false, "saveOrphans 落盘失败时 deleteMessage 必须返回失败");
    assert.equal(delFail.status, 500);
    assert.equal(fs.readFileSync(fileA, "utf8"), beforeBytes, "R3-M01: saveOrphans 失败时原会话文件必须一字节未改");
    assert.equal(fs.readdirSync(projA).filter((n) => n.includes(".tmp-del-")).length, 0, "R3-M01: 失败后不得残留 .tmp-del-* 临时文件");
    assert.equal(getOrphanHeads(sidA).has(aa3), false, "失败后内存 ORPHAN_HEADS 必须完整回滚");
  } finally {
    fs.statSync = origStatSync;
    fs.openSync = origOpenSync;
    fs.rmSync(projA, { recursive: true, force: true });
    fs.rmSync(projB, { recursive: true, force: true });
  }
});

test("R3-L01: findLineOffset 慢路与 lineHas 分块读取跨 >256 KiB 大行仍精准命中（含外部句柄复用）", async () => {
  const f = path.join(DIR, `r3-l01-bigline-${crypto.randomUUID()}.jsonl`);
  const targetUuid = crypto.randomUUID();
  const bigLine = JSON.stringify({ type: "progress", uuid: crypto.randomUUID(), blob: "M".repeat(600 * 1024) });
  // 带空格的 uuid 键触发 findLineLoose 慢路扫描
  const targetLine = `{ "type": "assistant", "uuid" : "${targetUuid}", "message": { "role": "assistant", "content": [{ "type": "text", "text": "${"N".repeat(320 * 1024)}" }] } }`;
  fs.writeFileSync(f, `${bigLine}\n${targetLine}\n`, "utf8");
  const expectedOff = Buffer.byteLength(bigLine, "utf8") + 1;
  try {
    const fh = await fs.promises.open(f, "r");
    try {
      assert.equal(await findLineOffset(f, targetUuid, 0, { fh }), expectedOff, "慢路跨 600 KiB 大行应精准定位目标偏移");
      assert.equal(await lineHas(f, expectedOff, targetUuid, { fh }), true, "lineHas 线性分块读取 320 KiB 目标行应返回 true");
      assert.equal(await lineHas(f, 0, targetUuid, { fh }), false, "lineHas 不得把前一行 600 KiB 错判为目标 uuid");
    } finally {
      await fh.close();
    }
  } finally {
    fs.rmSync(f, { force: true });
  }
});
