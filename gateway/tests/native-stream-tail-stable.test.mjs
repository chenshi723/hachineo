import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { highlightCode, loadUiBlocksSandbox } from "../gw/native.mjs";

// 流式尾段排版稳定：中间帧不再出现"先露 ** / # / ``` / | 再变样式"的来回跳变；最终结果与全量解析 100% 等价。
const HERE = path.dirname(fileURLToPath(import.meta.url));
const SRC = fs.readFileSync(path.join(HERE, "..", "gw", "ui-blocks.js"), "utf8");
const mod = loadUiBlocksSandbox(SRC, { hl: highlightCode });
const plain = (v) => JSON.parse(JSON.stringify(v));

test("stabilizeStreamTail：行内标记提前闭合 / 悬空标记隐藏", () => {
  const s = mod.stabilizeStreamTail;
  assert.equal(s("先看 **缓冲越深"), "先看 **缓冲越深**");
  assert.equal(s("先看 **"), "先看 ");
  assert.equal(s("先看 **缓冲越深*"), "先看 **缓冲越深**");
  assert.equal(s("完整 **加粗** 后"), "完整 **加粗** 后");
  assert.equal(s("含 `Region"), "含 `Region`");
  assert.equal(s("带 ~~删除"), "带 ~~删除~~");
  assert.equal(s("见 [文档](https://x.co"), "见 文档");
  assert.equal(s("见 [文档]("), "见 文档");
  assert.equal(s("见 [文档](rel/path"), "见 [文档](rel/path", "相对路径最终不是链接，保持原样");
  assert.equal(s("数组 [1, 2"), "数组 [1, 2", "字面方括号不隐藏");
  assert.equal(s("2 * 3 = 6"), "2 * 3 = 6");
  assert.equal(s("代码 `a` 与 **b**"), "代码 `a` 与 **b**");
});

test("stabilizeStreamTail：半截块标记 / 未成形表格 / 未换行围栏先压住", () => {
  const s = mod.stabilizeStreamTail;
  assert.equal(s("上一段。\n\n#"), "上一段。\n\n");
  assert.equal(s("上一段。\n\n## "), "上一段。\n\n");
  assert.equal(s("1. 第一\n2."), "1. 第一\n");
  assert.equal(s("1. 第一\n2. **"), "1. 第一\n");
  assert.equal(s("- a\n-"), "- a\n");
  assert.equal(s("> "), "");
  assert.equal(s("## 标题"), "## 标题");
  assert.equal(s("段落\n\n```ja"), "段落\n");
  assert.equal(s("```js\nlet a = `x"), "```js\nlet a = `x", "代码块内部不动");
  assert.equal(s("```js\nlet a;\n``"), "```js\nlet a;");
  assert.equal(s("段\n\n| 项 | 值 |"), "段\n");
  assert.equal(s("段\n\n| 项 | 值 |\n|---|"), "段\n");
  assert.equal(s("| 项 | 值 |\n|---|---|\n"), "| 项 | 值 |\n|---|---|\n");
  assert.equal(s("| 项 | 值 |\n|---|---|\n| a | b"), "| 项 | 值 |\n|---|---|");
  assert.equal(s("| 项 | 值 |\n|---|---|\n| a |"), "| 项 | 值 |\n|---|---|");
  assert.equal(s("| 项 | 值 |\n|---|---|\n| a | b |"), "| 项 | 值 |\n|---|---|\n| a | b |");
});

const RICH = [
  "## 方案对比", "",
  "先看结论：**缓冲越深越稳**，但是延迟越高。详见 [Pacer](https://example.com/p.java) 里的 `bufferSec()` 方法。", "",
  "1. **第一点**：开头放慢。", "2. **第二点**：收尾放慢。", "- 子项一，带 ~~删除线~~ 的内容", "- 子项二", "",
  "> 引用里也有 **加粗** 内容。", "",
  "| 方案 | 延迟 | 平滑 |", "|---|---|---|", "| 一 | 低 | 中 |", "| 二 | 高 | 好 |", "",
  "```java", "int a = 1;", "```", "",
  "最后一段，数组 [1, 2, 3] 和 2 * 3 这样的写法要原样保留。", "",
].join("\n");

function replay(md, sizes) {
  const st = mod.createLiveTurnState("rt", "st", 1, { mergeProse: true, compactToolPatches: true });
  let doc = { schemaEpoch: 1, blocks: [] };
  const frames = [];
  const push = (ev) => { for (const p of mod.reduceLiveEvent(st, ev)) doc = mod.applyNativePatch(doc, p); };
  push({ type: "run_start", runId: "rt", sessionId: "st" });
  for (let i = 0, k = 0; i < md.length; k++) {
    const n = sizes[k % sizes.length];
    push({ type: "delta", runId: "rt", sessionId: "st", text: md.slice(i, i + n) });
    i += n;
    frames.push(plain(doc.blocks));
  }
  push({ type: "run_end", runId: "rt", sessionId: "st", aborted: false });
  return { frames, final: plain(doc.blocks) };
}

test("分片流式：中间帧零裸露 Markdown 标记，最终结果与一次性解析等价", () => {
  const whole = replay(RICH, [RICH.length]).final;
  for (const sizes of [[1], [2, 3], [4], [5, 7, 3], [9, 1, 13]]) {
    const { frames, final } = replay(RICH, sizes);
    assert.deepEqual(final, whole, `分片 ${sizes} 最终结果应与一次性解析等价`);
    for (const blocks of frames) {
      for (const b of blocks) {
        if (b.type !== "paragraph" && b.type !== "msg_prose") continue;
        const t = String(b.text || "");
        assert.ok(!/\*\*|~~|`|\]\(/.test(t), `分片 ${sizes} 中间帧不应裸露行内标记：${JSON.stringify(t)}`);
        assert.ok(!/^\s*(#{1,6}|\|)/.test(t), `分片 ${sizes} 中间帧不应出现裸露的 # / |：${JSON.stringify(t)}`);
        assert.ok(t.trim() !== "" || b.variant === "list", `分片 ${sizes} 中间帧不应出现空正文段`);
      }
      for (const b of blocks) {
        if (b.type === "code") assert.ok(b.lang === "" || b.lang === "java", `代码块语言不应半截：${b.lang}`);
      }
    }
  }
});
