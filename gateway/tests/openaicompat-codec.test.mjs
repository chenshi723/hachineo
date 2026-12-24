// R-83 回归：openaicompat-codec.mjs 独立纯协议编解码单测（请求/响应/SSE 流式与非流式、取消与结束帧、错误体契约）
import test from "node:test";
import assert from "node:assert/strict";
import {
  BadCompletion,
  BadRequest,
  ERRORS,
  HttpError,
  MAX_FRAME,
  OPENAI_EFFORTS,
  candidate,
  collect,
  extractMaxTokenCap,
  fallbackOpenAiBody,
  formatErrorResponse,
  formatSseCandidate,
  normalizeEffort,
  redactKey,
  toMessages,
  toOpenAI,
  translateCompletion,
  usageOf,
} from "../gw/openaicompat-codec.mjs";

async function* chunksOf(items) {
  for (const item of items) yield item;
}

test("请求转换：系统提示、正文、思考跳过、纯 thoughtSignature 跳过、fileData 拒 400 与多媒体降级", () => {
  const req = {
    systemInstruction: { parts: [{ text: "sys-a" }, { text: "sys-b" }] },
    contents: [
      {
        role: "user",
        parts: [
          { text: "看图" },
          { inlineData: { mimeType: "image/png", data: "iVBORw0KGgo=" } },
          { inlineData: { mimeType: "application/pdf", data: "JVBERi0xLjQ=" } },
        ],
      },
      {
        role: "model",
        parts: [
          { text: "内部思考", thought: true },
          { thoughtSignature: "sig-only" },
          { text: "已收到" },
        ],
      },
    ],
    generationConfig: {
      temperature: 0.3,
      topP: 0.9,
      maxOutputTokens: 2048,
      stopSequences: ["END"],
      responseMimeType: "application/json",
      responseSchema: { type: "OBJECT", properties: { ok: { type: "BOOLEAN", nullable: true } }, required: ["ok"] },
    },
    tools: [
      { googleSearch: {} },
      {
        functionDeclarations: [
          { name: "read_file", description: "read", parameters: { type: "OBJECT", properties: { p: { type: "STRING" } } } },
          { name: "write_file", parameters: { type: "OBJECT", properties: {} } },
        ],
      },
    ],
    toolConfig: { functionCallingConfig: { mode: "ANY", allowedFunctionNames: ["read_file"] } },
  };

  const out = toOpenAI(req, "gpt-4.1", true, "HIGH");
  assert.equal(out.model, "gpt-4.1");
  assert.equal(out.stream, true);
  assert.deepEqual(out.stream_options, { include_usage: true });
  assert.equal(out.reasoning_effort, "high");
  assert.equal(out.max_tokens, 2048);
  assert.equal(out.temperature, 0.3);
  assert.equal(out.top_p, 0.9);
  assert.deepEqual(out.stop, ["END"]);
  assert.equal(Object.getPrototypeOf(out.response_format.json_schema.schema), null, "schema 使用无原型对象防原型污染");
  assert.deepEqual(JSON.parse(JSON.stringify(out.response_format)), {
    type: "json_schema",
    json_schema: {
      name: "gemini_response",
      schema: { type: "object", properties: { ok: { type: ["boolean", "null"] } }, required: ["ok"] },
    },
  });
  assert.equal(out.tools.length, 1);
  assert.equal(out.tools[0].function.name, "read_file");
  assert.deepEqual(out.tool_choice, { type: "function", function: { name: "read_file" } });

  assert.equal(out.messages[0].role, "system");
  assert.equal(out.messages[0].content, "sys-a\nsys-b");
  assert.equal(out.messages[1].role, "user");
  assert.equal(Array.isArray(out.messages[1].content), true);
  assert.equal(out.messages[1].content[1].type, "image_url");
  assert.match(out.messages[1].content[2].text, /Inline media omitted \(application\/pdf/);
  assert.deepEqual(out.messages[2], { role: "assistant", content: "已收到" });

  // 未显式指定 effort 时绝不注入 reasoning_effort
  const noEffort = toOpenAI({ contents: [{ role: "user", parts: [{ text: "hi" }] }], generationConfig: { thinkingConfig: { thinkingBudget: 4096 } } }, "gpt-4o", false, "");
  assert.equal("reasoning_effort" in noEffort, false);

  // fileData 仍返回 BadRequest (400)
  assert.throws(
    () => toMessages({ contents: [{ role: "user", parts: [{ fileData: { fileUri: "gs://x" } }] }] }),
    BadRequest,
  );
});

test("请求转换：交错并行工具调用与异步系统消息顺延、缺结果报错、优先级分类", () => {
  const messages = toMessages({
    contents: [
      { role: "user", parts: [{ text: "开始" }] },
      {
        role: "model",
        parts: [
          { functionCall: { id: "c1", name: "t1", args: { a: 1 } } },
          { functionCall: { id: "c2", name: "t2", args: { b: 2 } } },
        ],
      },
      // 第一个结果与中间插话交错
      { role: "model", parts: [{ functionResponse: { id: "c1", name: "t1", response: { r: 1 } } }, { thoughtSignature: "sig" }] },
      { role: "user", parts: [{ text: "<SYSTEM_MESSAGE>ping</SYSTEM_MESSAGE>" }] },
      { role: "function", parts: [{ functionResponse: { id: "c2", name: "t2", response: { r: 2 } } }] },
    ],
  });
  assert.deepEqual(messages.map((m) => m.role), ["user", "assistant", "tool", "tool", "user"]);
  assert.equal(messages[2].tool_call_id, "c1");
  assert.equal(messages[3].tool_call_id, "c2");
  assert.equal(messages[4].content, "<SYSTEM_MESSAGE>ping</SYSTEM_MESSAGE>");

  // 缺失工具结果必须抛 BadRequest
  assert.throws(
    () => toMessages({
      contents: [
        { role: "user", parts: [{ text: "hi" }] },
        { role: "model", parts: [{ functionCall: { id: "c1", name: "t1", args: {} } }] },
      ],
    }),
    BadRequest,
  );
});

test("400 参数降级、脱敏与 effort 归一化", () => {
  const b1 = fallbackOpenAiBody(
    { model: "o3", max_tokens: 65536, stream_options: { include_usage: true }, temperature: 0.7, top_p: 0.9, reasoning_effort: "high" },
    "Unsupported parameter: max_tokens is not supported with this model. Use max_completion_tokens instead. stream_options unsupported. temperature does not support 0.7. top_p is unsupported.",
  );
  assert.equal(b1.max_tokens, undefined);
  assert.equal(b1.max_completion_tokens, 65536);
  assert.equal(b1.stream_options, undefined);
  assert.equal(b1.temperature, undefined);
  assert.equal(b1.top_p, undefined);
  assert.equal(b1.reasoning_effort, "high", "绝不静默丢弃用户显式 reasoning_effort");

  const b2 = fallbackOpenAiBody({ max_tokens: 65536 }, "max_tokens must be <= 8192");
  assert.equal(b2.max_tokens, 8192);
  assert.equal(extractMaxTokenCap("上限为 4096", 16384), 4096);
  assert.equal(fallbackOpenAiBody({ max_tokens: 100 }, "unrelated error"), null);

  const secret = "sk-secret12345678";
  assert.equal(redactKey(`Bearer ${secret} failed with ${secret}`, secret), "Bearer … failed with …");
  assert.equal(normalizeEffort("XHIGH"), "xhigh");
  assert.equal(normalizeEffort("bogus"), "");
  assert.deepEqual(OPENAI_EFFORTS, ["low", "medium", "high", "xhigh"]);
});

test("非流式响应解码：reasoning + text + tool_calls + usage 扣减与错误响应", async () => {
  const payload = {
    choices: [{
      index: 0,
      message: {
        reasoning_content: "先分析",
        content: "答案是 42",
        tool_calls: [{ id: "tc_1", type: "function", function: { name: "calc", arguments: '{"x":42}' } }],
      },
      finish_reason: "tool_calls",
    }],
    usage: {
      prompt_tokens: 100,
      completion_tokens: 50,
      total_tokens: 150,
      prompt_tokens_details: { cached_tokens: 20 },
      completion_tokens_details: { reasoning_tokens: 15 },
    },
  };

  let gotJson = null;
  const res = await translateCompletion(chunksOf([Buffer.from(JSON.stringify(payload), "utf8")]), {
    stream: false,
    apiKey: "sk-testkey9999",
    onJson: (p) => { gotJson = p; },
  });
  assert.deepEqual(res, gotJson);
  assert.equal(res.candidates[0].finishReason, "STOP");
  assert.deepEqual(res.candidates[0].content.parts, [
    { text: "先分析", thought: true },
    { text: "答案是 42" },
    { functionCall: { id: "tc_1", name: "calc", args: { x: 42 } } },
  ]);
  assert.deepEqual(res.usageMetadata, {
    promptTokenCount: 100,
    candidatesTokenCount: 35,
    totalTokenCount: 150,
    cachedContentTokenCount: 20,
    thoughtsTokenCount: 15,
  });

  // 非流式下空 choices 必须抛 BadCompletion
  await assert.rejects(
    () => translateCompletion(chunksOf([Buffer.from(JSON.stringify({ choices: [] }), "utf8")]), { stream: false }),
    BadCompletion,
  );

  // 上游内嵌 error 脱敏并抛 BadCompletion
  await assert.rejects(
    () => translateCompletion(chunksOf([Buffer.from(JSON.stringify({ error: { message: "bad key sk-secret12345678" } }), "utf8")]), {
      stream: false,
      apiKey: "sk-secret12345678",
    }),
    (err) => err instanceof BadCompletion && !err.message.includes("sk-secret12345678") && err.message.includes("Upstream error:"),
  );
});

test("流式 SSE 编解码：事件次序、跨分片多字节 UTF-8、工具参数拼接、空 choices usage 与结束帧", async () => {
  const fullUtf8 = "你好世界🌍";
  const sseText = [
    'data: {"choices":[{"index":0,"delta":{"reasoning_content":"想一想"}}]}\n\n',
    `data: {"choices":[{"index":0,"delta":{"content":"${fullUtf8}"}}]}\n\n`,
    'data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_a","function":{"name":"run_","arguments":"{\\"k\\":"}}]}}]}\n\n',
    'data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"name":"cmd","arguments":"\\"v\\"}"}}]},"finish_reason":"tool_calls"}]}\n\n',
    'data: {"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5}}\n\n',
    "data: [DONE]\n\n",
  ].join("");

  // 逐 2 字节切片强制跨越中文与 emoji UTF-8 边界和 SSE 换行分隔符
  const raw = Buffer.from(sseText, "utf8");
  const pieces = [];
  for (let i = 0; i < raw.length; i += 2) pieces.push(raw.subarray(i, i + 2));

  const frames = [];
  await translateCompletion(chunksOf(pieces), {
    stream: true,
    onFrame: async (parts, reason, usage, isFinal) => {
      frames.push({ parts, reason, usage, isFinal, wire: formatSseCandidate(parts, reason, usage) });
    },
  });

  assert.equal(frames.length, 3, "思考帧 + 正文帧 + 末尾汇总工具/结束/用量帧，共 3 帧");
  assert.deepEqual(frames[0].parts, [{ text: "想一想", thought: true }]);
  assert.equal(frames[0].isFinal, false);
  assert.equal(frames[0].reason, undefined);

  assert.deepEqual(frames[1].parts, [{ text: fullUtf8 }]);
  assert.equal(frames[1].isFinal, false);
  assert.match(frames[1].wire, /^data: \{.*\}\n\n$/);

  assert.equal(frames[2].isFinal, true);
  assert.equal(frames[2].reason, "STOP");
  assert.deepEqual(frames[2].parts, [{ functionCall: { id: "call_a", name: "run_cmd", args: { k: "v" } } }]);
  assert.deepEqual(frames[2].usage, { promptTokenCount: 10, candidatesTokenCount: 5, totalTokenCount: 15 });
});

test("流式 SSE 结束帧边界：缺尾空行 [DONE]、缺 finish_reason 回落 STOP、不完整流与超长帧拒 502", async () => {
  // 1. 缺尾空行且漏发 finish_reason：仍应正常结束并回落 STOP
  const frames = [];
  await translateCompletion(
    chunksOf([Buffer.from('data: {"choices":[{"delta":{"content":"ok"}}]}\n\ndata: [DONE]\n', "utf8")]),
    {
      stream: true,
      onFrame: async (parts, reason, usage, isFinal) => frames.push({ parts, reason, usage, isFinal }),
    },
  );
  assert.equal(frames.length, 2);
  assert.deepEqual(frames[0].parts, [{ text: "ok" }]);
  assert.equal(frames[1].isFinal, true);
  assert.equal(frames[1].reason, "STOP");

  // 2. 无 [DONE] 且无数据：抛 BadCompletion
  await assert.rejects(
    () => translateCompletion(chunksOf([Buffer.from("data: [DONE]\n\n", "utf8")]), { stream: true, onFrame: () => {} }),
    BadCompletion,
  );

  // 3. 截断未收尾：抛 BadCompletion
  await assert.rejects(
    () => translateCompletion(chunksOf([Buffer.from('data: {"choices":[{"delta":{"content":"hi"}}]}\n\ndata: {"half":', "utf8")]), {
      stream: true,
      onFrame: () => {},
    }),
    BadCompletion,
  );

  // 4. 单帧超 MAX_FRAME：抛 BadCompletion
  const huge = Buffer.from(`data: ${"x".repeat(MAX_FRAME + 32)}\n\n`, "utf8");
  await assert.rejects(
    () => translateCompletion(chunksOf([huge]), { stream: true, onFrame: () => {} }),
    BadCompletion,
  );
});

test("流式与非流式取消语义：预中止与流中途 abort 均立即抛 aborted 且不再发结束帧", async () => {
  // 1. 预中止
  const ac0 = new AbortController();
  ac0.abort();
  let called0 = 0;
  await assert.rejects(
    () => translateCompletion(chunksOf([Buffer.from('data: {"choices":[{"delta":{"content":"a"}}]}\n\n', "utf8")]), {
      stream: true,
      signal: ac0.signal,
      onFrame: () => { called0++; },
    }),
    /aborted/,
  );
  assert.equal(called0, 0);

  // 2. 流中途取消：收到首帧后中止，绝不发第二帧或结束帧
  const ac1 = new AbortController();
  const seenFrames = [];
  async function* slowChunks() {
    yield Buffer.from('data: {"choices":[{"delta":{"content":"first"}}]}\n\n', "utf8");
    ac1.abort();
    yield Buffer.from('data: {"choices":[{"delta":{"content":"second"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n', "utf8");
  }
  await assert.rejects(
    () => translateCompletion(slowChunks(), {
      stream: true,
      signal: ac1.signal,
      onFrame: async (parts, reason, usage, isFinal) => seenFrames.push({ parts, reason, isFinal }),
    }),
    /aborted/,
  );
  assert.equal(seenFrames.length, 1);
  assert.deepEqual(seenFrames[0], { parts: [{ text: "first" }], reason: undefined, isFinal: false });
});

test("错误码与错误体格式映射保持原契约（HttpError / BadRequest / BadCompletion / 未知异常）", () => {
  assert.deepEqual(formatErrorResponse(new HttpError(401, "Invalid local bridge key.")), {
    status: 401,
    body: { error: { code: 401, status: ERRORS[401], message: "Invalid local bridge key." } },
  });
  assert.deepEqual(formatErrorResponse(new HttpError(429, "Local bridge queue is full.")), {
    status: 429,
    body: { error: { code: 429, status: "RESOURCE_EXHAUSTED", message: "Local bridge queue is full." } },
  });
  assert.deepEqual(formatErrorResponse(new BadRequest("Missing contents.")), {
    status: 400,
    body: { error: { code: 400, status: "INVALID_ARGUMENT", message: "Missing contents." } },
  });
  assert.deepEqual(formatErrorResponse(new BadCompletion("Invalid completion JSON.")), {
    status: 502,
    body: { error: { code: 502, status: "UNAVAILABLE", message: "Invalid completion JSON." } },
  });
  assert.deepEqual(formatErrorResponse(new Error("ECONNRESET")), {
    status: 502,
    body: { error: { code: 502, status: "UNAVAILABLE", message: "The local bridge connection failed." } },
  });

  // candidate 与 collect/usageOf 边界
  assert.deepEqual(candidate([], "MAX_TOKENS", usageOf({ prompt_tokens: 1, completion_tokens: 2 })), {
    candidates: [{ index: 0, finishReason: "MAX_TOKENS" }],
    usageMetadata: { promptTokenCount: 1, candidatesTokenCount: 2, totalTokenCount: 3 },
  });
  const col = collect();
  col.push({ choices: [{ delta: { content: "x" }, finish_reason: "content_filter" }] }, true);
  assert.equal(col.finish(true).reason, "SAFETY");
});
