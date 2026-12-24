import test from "node:test";
import assert from "node:assert/strict";

import {
  _getHlCacheKeysForTest,
  _resetHighlightForTest,
  _setHighlightCodeForTest,
  gatedHighlightCode,
  highlightCode,
  highlightCodeBlocksInPlace,
  hljsHtmlToTokens,
  withDeferredHighlight,
} from "../gw/native-highlight.mjs";
import {
  _getHlCacheKeysForTest as nativeGetHlCacheKeys,
  _resetNativeForTest,
  _setHighlightCodeForTest as nativeSetHighlightCode,
  highlightCode as nativeHighlightCode,
  hljsHtmlToTokens as nativeHljsHtmlToTokens,
  loadUiBlocksSandbox,
} from "../gw/native.mjs";

test("native-highlight：hljsHtmlToTokens 精确解析嵌套 span、同类相邻合并与实体/代理对 UTF-16 偏移", () => {
  const html = '<span class="hljs-keyword">const</span> a = <span class="hljs-string">"&lt;&amp;&#x1f600;"</span> + <span class="hljs-number">4</span><span class="hljs-number">2</span>;';
  const tokens = hljsHtmlToTokens(html);
  assert.deepEqual(tokens, [
    { s: 0, e: 5, c: "keyword" },
    // "const a = " = 10; '"<&😀"' = 1 + 1 + 1 + 2 + 1 = 6 -> [10, 16)
    { s: 10, e: 16, c: "string" },
    // " + " = 3 -> 19; "4" + "2" merged into single number span [19, 21)
    { s: 19, e: 21, c: "number" },
  ]);
});

test("native-highlight：分档预算（流式 40 行/2KB、定稿 600 行/48KB）、未知语言与 LRU 缓存隔离", () => {
  _resetHighlightForTest();
  try {
    // 1) 流式短块高亮且不进入 HL_CACHE
    const shortJs = "const x = 42;\nfunction add(a, b) { return a + b; }";
    const streamToks = highlightCode("javascript", shortJs, true);
    assert.ok(streamToks.length > 0, "流式短块应产出高亮 tokens");
    assert.deepEqual(_getHlCacheKeysForTest(), [], "流式高亮绝不得污染 HL_CACHE");

    // 2) 流式超 40 行或超 2KB 均跳过
    const lines41 = Array.from({ length: 41 }, (_, i) => `const a${i} = ${i};`).join("\n");
    const longSingleLine = "const s = '" + "a".repeat(2100) + "';";
    assert.deepEqual(highlightCode("js", lines41, true), [], "流式 > 40 行必须返回空 tokens");
    assert.deepEqual(highlightCode("js", longSingleLine, true), [], "流式 > 2KB 必须返回空 tokens");

    // 3) 定稿 41 行正常高亮并命中 HL_CACHE；超 600 行或超 48KB 跳过
    const finalToks = highlightCode("js", lines41, false);
    assert.ok(finalToks.length > 0, "定稿 41 行必须正常高亮");
    assert.equal(_getHlCacheKeysForTest().length, 1, "定稿高亮结果应写入 HL_CACHE");
    assert.strictEqual(highlightCode("js", lines41, false), finalToks, "二次定稿查询应命中同一 LRU 缓存引用");

    const lines601 = Array.from({ length: 601 }, (_, i) => `const b${i} = ${i};`).join("\n");
    const over48k = "const big = '" + "x".repeat(49 * 1024) + "';";
    assert.deepEqual(highlightCode("js", lines601, false), [], "定稿 > 600 行必须跳过");
    assert.deepEqual(highlightCode("js", over48k, false), [], "定稿 > 48KB 必须跳过");

    // 4) 未知语言 / 空参数安全返回 []
    assert.deepEqual(highlightCode("nonexistent_lang_xyz", shortJs, false), []);
    assert.deepEqual(highlightCode("", shortJs, false), []);
    assert.deepEqual(highlightCode("js", "", false), []);

    // 5) HL_CACHE 超过 400 KiB 上限时按 LRU 淘汰最旧条目，且被访问的热条目刷新后不被淘汰
    _resetHighlightForTest();
    const makeBigSnippet = (i) =>
      `// block_${i}\n` + Array.from({ length: 120 }, (_, j) => `const v_${i}_${j} = ${j} + "pad_${i}_${j}";`).join("\n");
    const firstSnippet = makeBigSnippet(0);
    highlightCode("javascript", firstSnippet, false);
    highlightCode("javascript", makeBigSnippet(1), false);
    const touchedRef = highlightCode("javascript", firstSnippet, false); // 刷新 block_0 到 LRU 尾部，使 block_1 成为最旧条目
    let lastInserted = 1;
    let evicted = false;
    for (let i = 2; i < 100; i++) {
      highlightCode("javascript", makeBigSnippet(i), false);
      lastInserted = i;
      if (_getHlCacheKeysForTest().length < i + 1) {
        evicted = true;
        break;
      }
    }
    const keysAfterEvict = _getHlCacheKeysForTest();
    assert.equal(evicted, true, "HL_CACHE 超过 400 KiB 必须触发 LRU 淘汰");
    assert.strictEqual(highlightCode("javascript", firstSnippet, false), touchedRef, "LRU 刷新过的 block_0 应仍命中原缓存引用");
    assert.equal(keysAfterEvict.some((k) => k.includes("block_1\n")), false, "未刷新的最旧条目 block_1 应最先被 LRU 淘汰");
    assert.equal(keysAfterEvict.some((k) => k.includes(`block_${lastInserted}\n`)), true, "最新插入条目应保留在缓存中");
  } finally {
    _resetHighlightForTest();
  }
});

test("native-highlight：withDeferredHighlight 嵌套深度、异常 finally 复位与 highlightCodeBlocksInPlace 降级", () => {
  _resetHighlightForTest();
  try {
    let calls = 0;
    _setHighlightCodeForTest((lang, code, streaming) => {
      calls++;
      return [{ s: 0, e: code.length, c: `${lang}:${streaming ? "s" : "f"}` }];
    });

    // 区间外正常转发
    assert.deepEqual(gatedHighlightCode("js", "let a=1;", false), [{ s: 0, e: 8, c: "js:f" }]);
    assert.equal(calls, 1);

    // 嵌套延迟区间内全部短路返回 []，退出外层后立即恢复
    const innerRes = withDeferredHighlight(() => {
      assert.deepEqual(gatedHighlightCode("js", "let b=2;", false), []);
      const nested = withDeferredHighlight(() => gatedHighlightCode("py", "x = 1", true));
      assert.deepEqual(nested, []);
      assert.deepEqual(gatedHighlightCode("js", "let c=3;", false), []);
      return "ok";
    });
    assert.equal(innerRes, "ok");
    assert.equal(calls, 1, "同步延迟区间内绝不能调用 activeHighlightCode");
    assert.deepEqual(gatedHighlightCode("js", "let d=4;", false), [{ s: 0, e: 8, c: "js:f" }]);
    assert.equal(calls, 2);

    // 同步抛错后 finally 必须复位深度
    assert.throws(() => {
      withDeferredHighlight(() => {
        assert.deepEqual(gatedHighlightCode("js", "x", false), []);
        throw new Error("sync failure inside defer");
      });
    }, /sync failure inside defer/);
    assert.deepEqual(gatedHighlightCode("js", "let e=5;", false), [{ s: 0, e: 8, c: "js:f" }]);
    assert.equal(calls, 3);

    // highlightCodeBlocksInPlace：跳过非代码块与已高亮块，且高亮抛错安全退回素颜
    const existingTokens = [{ s: 0, e: 3, c: "pre" }];
    const blocks = [
      { type: "paragraph", text: "plain" },
      { type: "code", lang: "js", code: "foo", tokens: existingTokens },
      { type: "code", lang: "py", code: "x=1", tokens: [] },
      { type: "code", lang: "", code: "nolang", tokens: [] },
    ];
    highlightCodeBlocksInPlace(blocks);
    assert.strictEqual(blocks[1].tokens, existingTokens, "已有非空 tokens 的代码块不得重复高亮");
    assert.deepEqual(blocks[2].tokens, [{ s: 0, e: 3, c: "py:f" }], "空 tokens 代码块应按定稿模式补色");
    assert.deepEqual(blocks[3].tokens, [], "无语言代码块保持素颜");

    _setHighlightCodeForTest(() => { throw new Error("hl boom"); });
    const fallbackBlk = [{ type: "code", lang: "js", code: "const z = 1;", tokens: [] }];
    assert.doesNotThrow(() => highlightCodeBlocksInPlace(fallbackBlk));
    assert.deepEqual(fallbackBlk[0].tokens, [], "高亮器抛错时应安全退回素颜");
  } finally {
    _resetHighlightForTest();
  }
});

test("native-highlight 与 native.mjs 共享唯一状态真源且沙箱仅暴露 { exports, highlightCode }", () => {
  _resetNativeForTest();
  try {
    assert.strictEqual(nativeHighlightCode, highlightCode, "native.mjs 必须直接委托 native-highlight.mjs 的 highlightCode");
    assert.strictEqual(nativeHljsHtmlToTokens, hljsHtmlToTokens, "native.mjs 必须直接委托 hljsHtmlToTokens");

    // 通过 native.mjs 注入与缓存观察必须操作同一份状态，无双份缓存
    nativeHighlightCode("javascript", "const sharedCacheCheck = 79;", false);
    assert.deepEqual(nativeGetHlCacheKeys(), _getHlCacheKeysForTest());
    assert.equal(_getHlCacheKeysForTest().some((k) => k.includes("sharedCacheCheck")), true);

    let hooked = 0;
    nativeSetHighlightCode((lang, code, streaming) => {
      hooked++;
      return highlightCode(lang, code, streaming);
    });
    gatedHighlightCode("js", "const viaNativeHook = 1;", false);
    assert.equal(hooked, 1, "native._setHighlightCodeForTest 必须写入 native-highlight 的唯一 activeHighlightCode");

    // 沙箱只获 { exports, highlightCode }，不泄露额外宿主/高亮内部符号
    const probeMod = loadUiBlocksSandbox(`
      exports.parseMarkdownBlocks = function() { return []; };
      exports.itemsToBlocks = function() { return { blocks: [], orphanToolResults: {} }; };
      exports.globalKeys = Object.getOwnPropertyNames(this).filter(function(k) {
        return k === "exports" || k === "highlightCode" || k === "withDeferredHighlight" || k === "APP" || k === "PATHS" || k === "fs" || k === "process";
      }).sort();
      exports.hlType = typeof highlightCode;
    `);
    assert.deepEqual(JSON.parse(JSON.stringify(probeMod.globalKeys)), ["exports", "highlightCode"]);
    assert.equal(probeMod.hlType, "function");
  } finally {
    _resetNativeForTest();
  }
});
