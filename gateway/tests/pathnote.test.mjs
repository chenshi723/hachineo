// 文件全路径提醒：回复只提文件名就给下一轮记一条；写了全路径、没提这个文件、子代理写的都不算
import "../gw/config.mjs";   // 放最前：没走 scripts/test.mjs 就在这里拦下
import { test } from "node:test";
import assert from "node:assert/strict";

const W = "/data/user/0/ha.chi.neo/files/home/workspace";
const asst = (content, extra = {}) => ({ type: "assistant", message: { role: "assistant", content }, ...extra });
const write = (p, name = "Write") => ({ type: "tool_use", id: "t" + Math.random(), name, input: { file_path: p } });
const say = (text) => ({ type: "text", text });

test("无歧义可自动链接的文件不发多余纠偏；同名歧义或无扩展名未链文件才记提醒，下一轮取一次就清", async () => {
  const { pathWatch, settlePathNote, takePathNote } = await import("../gw/pathnote.mjs");
  // 单文件无歧义：ui-blocks.js 已自动把 `index.html` / `game/main.js` 渲成可点链接，不应发纠偏提醒（[41]）
  const linked = pathWatch();
  linked.feed(asst([write(`${W}/game/index.html`), write(`${W}/game/main.js`, "Edit")]));
  linked.feed(asst([say("写好了 index.html，逻辑在 `game/main.js` 里。")]));
  assert.deepEqual(linked.lazy(), []);

  // 同名歧义（a/index.html 与 b/index.html）及无扩展名文件（Makefile）：ui-blocks.js 无法自动链接，应触发提醒
  const w = pathWatch();
  w.feed(asst([write(`${W}/a/index.html`), write(`${W}/b/index.html`, "Edit"), write(`${W}/proj/Makefile`)]));
  w.feed(asst([say("改好了 index.html 和 `Makefile`。")]));
  assert.deepEqual(w.lazy().map((x) => x.said), ["index.html", "index.html", "Makefile"]);
  settlePathNote("s1", w);
  const n = takePathNote("s1");
  assert.match(n, /index\.html → \/data\/user\/0\/ha\.chi\.neo\/files\/home\/workspace\/a\/index\.html/);
  assert.match(n, /Makefile → \/data\/user\/0\/ha\.chi\.neo\/files\/home\/workspace\/proj\/Makefile/);
  assert.match(n, /starting with \//);
  assert.equal(takePathNote("s1"), "");
});

test("写了全路径、压根没提、只是名字的一部分：都不算偷懒；这一轮写对了清掉旧提醒", async () => {
  const { pathWatch, settlePathNote, takePathNote } = await import("../gw/pathnote.mjs");
  const lazy = pathWatch();
  lazy.feed(asst([write(`${W}/p1/Makefile`)])); lazy.feed(asst([say("Makefile 好了")]));
  settlePathNote("s2", lazy);
  const good = pathWatch();
  good.feed(asst([write(`${W}/a.html`), write(`${W}/data.json`), write(`${W}/x/app.js`)]));
  good.feed(asst([say(`打开 ${W}/a.html 看效果。我还顺手调了配置，myapp.js 没动。`)]));
  assert.deepEqual(good.lazy(), []);
  settlePathNote("s2", good);
  assert.equal(takePathNote("s2"), "");
});

test("子代理写的、子代理说的不算；只认 Write / Edit / MultiEdit / NotebookEdit", async () => {
  const { pathWatch } = await import("../gw/pathnote.mjs");
  const w = pathWatch();
  w.feed(asst([write(`${W}/sub.html`)], { parent_tool_use_id: "toolu_1" }));
  w.feed(asst([{ type: "tool_use", id: "r", name: "Read", input: { file_path: `${W}/read.md` } }]));
  w.feed(asst([say("sub.html 和 read.md 都看过了")]));
  assert.deepEqual(w.lazy(), []);
});

test("常驻规则带上当前目录举例", async () => {
  const { previewHint } = await import("../gw/pathnote.mjs");
  const h = previewHint("/sdcard/proj");
  assert.match(h, /`\/sdcard\/proj\/index\.html`/);
  assert.match(h, /Only full absolute paths are tappable/);
  assert.match(h, /don.t wrap it in a Markdown link or a file:\/\/ URL/);
});
