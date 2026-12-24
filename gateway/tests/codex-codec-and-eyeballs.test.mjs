import test from "node:test";
import assert from "node:assert/strict";
import http from "node:http";
import net from "node:net";
import { Readable } from "node:stream";
import {
  clearRememberedModelReasoning,
  createChatToResponsesTranslator,
  hasRememberedModelReasoning,
  rememberModelReasoning,
  responsesToChatRequest,
  stringifyToolOutput,
  translateChatStreamToResponses,
} from "../gw/codex-proxy-codec.mjs";
import { isBlockedIp, resolveAndPinHost } from "../gw/provider-util.mjs";
import { createCodexProxyServer } from "../gw/codex-proxy.mjs";
import {
  allowCodexTunnelEndpoint,
  clearCodexTunnelEndpoints,
  createCodexNetTunnel,
  listCodexTunnelEndpoints,
  removeCodexTunnelEndpoint,
  setCodexTunnelEndpoints,
} from "../gw/codex-tunnel.mjs";

function sendConnectRaw(tunnelPort, targetAuthority, authHeader) {
  return new Promise((resolve, reject) => {
    const sock = net.connect({ host: "127.0.0.1", port: tunnelPort });
    let buf = "";
    const timer = setTimeout(() => { sock.destroy(); reject(new Error("CONNECT timeout")); }, 4000);
    sock.on("connect", () => {
      sock.write(`CONNECT ${targetAuthority} HTTP/1.1\r\nHost: ${targetAuthority}\r\nProxy-Authorization: ${authHeader}\r\n\r\n`);
    });
    sock.on("data", (chunk) => {
      buf += chunk.toString("utf8");
      const idx = buf.indexOf("\r\n\r\n");
      if (idx >= 0) {
        clearTimeout(timer);
        const header = buf.slice(0, idx);
        const rest = buf.slice(idx + 4);
        resolve({ header, rest, sock });
      }
    });
    sock.on("error", (err) => { clearTimeout(timer); reject(err); });
    sock.on("end", () => {
      clearTimeout(timer);
      if (!buf.includes("\r\n\r\n")) resolve({ header: buf, rest: "", sock });
    });
  });
}

test("M-10 DeepSeek V3.2 思考模式与动态记忆：requireReasoningOnTools 覆盖所有思考模型与动态记住的模型", async () => {
  clearRememberedModelReasoning();
  const baseToolTurn = {
    input: [
      { type: "message", role: "user", content: [{ type: "input_text", text: "run pwd" }] },
      { type: "function_call", call_id: "call_1", name: "exec_command", arguments: "{\"cmd\":\"pwd\"}" },
      { type: "function_call_output", call_id: "call_1", output: "/workspace" },
    ],
    tools: [{ type: "function", name: "exec_command", parameters: { type: "object", properties: {} } }],
  };

  for (const model of ["deepseek-chat", "deepseek-reasoner", "DeepSeek-Chat", "openai/deepseek-chat", "qwq-32b", "kimi-k2.5", "glm-4.7"]) {
    const { body } = responsesToChatRequest({ ...baseToolTurn, model });
    const assistantMsg = body.messages.find((m) => m.role === "assistant");
    assert.equal(assistantMsg.reasoning_content, "", `${model} 工具调用轮次必须补齐 reasoning_content`);
  }

  // 有显式 reasoning 项时应完整保留原文而非覆盖为空串
  const withThinking = responsesToChatRequest({
    model: "deepseek-chat",
    input: [
      { type: "message", role: "user", content: "check" },
      { type: "reasoning", summary: [{ type: "summary_text", text: "need to inspect files" }] },
      { type: "function_call", call_id: "call_2", name: "exec_command", arguments: "{}" },
    ],
  });
  assert.equal(withThinking.body.messages[1].reasoning_content, "need to inspect files");

  // 普通未知模型默认不注入 reasoning_content
  const plainBefore = responsesToChatRequest({ ...baseToolTurn, model: "custom-next-1", providerId: "relay-a" }, { providerId: "relay-a" });
  assert.equal(plainBefore.body.messages.find((m) => m.role === "assistant").reasoning_content, undefined);

  // 一旦上游响应流中返回了 reasoning_content，translator 自动动态记忆该 (providerId, model)
  const sse = [
    `data: ${JSON.stringify({ id: "cmpl_1", choices: [{ index: 0, delta: { reasoning_content: "dynamic thought" } }] })}\n\n`,
    `data: ${JSON.stringify({ id: "cmpl_1", choices: [{ index: 0, delta: { content: "done" }, finish_reason: "stop" }] })}\n\n`,
    "data: [DONE]\n\n",
  ];
  await translateChatStreamToResponses(Readable.from(sse), { model: "custom-next-1", providerId: "relay-a", emit: () => {} });
  assert.equal(hasRememberedModelReasoning("relay-a", "custom-next-1"), true);

  // 后续工具调用轮次即使历史中缺 reasoning 项，也会自动补 reasoning_content: ""
  const plainAfter = responsesToChatRequest({ ...baseToolTurn, model: "custom-next-1" }, { providerId: "relay-a" });
  assert.equal(plainAfter.body.messages.find((m) => m.role === "assistant").reasoning_content, "");

  // 其他厂商同名模型不受污染；直接显式 rememberModelReasoning 也生效
  const otherProv = responsesToChatRequest({ ...baseToolTurn, model: "custom-next-1" }, { providerId: "relay-b" });
  assert.equal(otherProv.body.messages.find((m) => m.role === "assistant").reasoning_content, undefined);
  rememberModelReasoning("relay-b", "custom-next-1");
  const otherProvAfter = responsesToChatRequest({ ...baseToolTurn, model: "custom-next-1" }, { providerId: "relay-b" });
  assert.equal(otherProvAfter.body.messages.find((m) => m.role === "assistant").reasoning_content, "");
  clearRememberedModelReasoning();
});

test("M-10 Codec 交错文本、交错思考与分片工具名切换（fc_N / ctc_N 绝不污染）", () => {
  // 1) text -> tool_call -> text 必须开新 msg_2，绝不污染已关闭的 msg_0
  const events1 = [];
  const tr1 = createChatToResponsesTranslator({ emit: (type, payload) => events1.push({ type, payload }), model: "deepseek-chat" });
  tr1.onChatChunk({ choices: [{ index: 0, delta: { content: "Checking..." } }] });
  tr1.onChatChunk({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, id: "call_x", function: { name: "exec_command", arguments: "{\"cmd\":\"ls\"}" } }] } }] });
  tr1.onChatChunk({ choices: [{ index: 0, delta: { content: "All set!" }, finish_reason: "stop" }] });
  const done1 = tr1.finish();

  const addedMsgs = events1.filter((e) => e.type === "response.output_item.added" && e.payload.item.type === "message");
  assert.equal(addedMsgs.length, 2, "工具调用后的新文本必须创建第二个 message 项");
  assert.equal(addedMsgs[0].payload.item.id, "msg_0");
  assert.equal(addedMsgs[1].payload.item.id, "msg_2");
  assert.deepEqual(done1.output.map((it) => [it.id, it.type]), [
    ["msg_0", "message"],
    ["fc_1", "function_call"],
    ["msg_2", "message"],
  ]);
  assert.equal(done1.output[0].content[0].text, "Checking...");
  assert.equal(done1.output[2].content[0].text, "All set!");

  // 2) 交错思考 reasoning -> text -> reasoning -> text 各自独立输出项
  const events2 = [];
  const tr2 = createChatToResponsesTranslator({ emit: (type, payload) => events2.push({ type, payload }), model: "deepseek-reasoner" });
  tr2.onChatChunk({ choices: [{ index: 0, delta: { reasoning_content: "thought-1" } }] });
  tr2.onChatChunk({ choices: [{ index: 0, delta: { content: "answer-1" } }] });
  tr2.onChatChunk({ choices: [{ index: 0, delta: { reasoning_content: "thought-2" } }] });
  tr2.onChatChunk({ choices: [{ index: 0, delta: { content: "answer-2" }, finish_reason: "stop" }] });
  const done2 = tr2.finish();
  assert.deepEqual(done2.output.map((it) => [it.id, it.type]), [
    ["rs_0", "reasoning"],
    ["msg_1", "message"],
    ["rs_2", "reasoning"],
    ["msg_3", "message"],
  ]);
  assert.equal(done2.output[0].summary[0].text, "thought-1");
  assert.equal(done2.output[2].summary[0].text, "thought-2");

  // 3) 分片自定义工具名 "apply_" + "patch" 绝不提前发出错误 fc_0，最终干净输出 ctc_0
  const events3 = [];
  const tr3 = createChatToResponsesTranslator({
    emit: (type, payload) => events3.push({ type, payload }),
    customToolNames: new Set(["apply_patch"]),
    model: "deepseek-chat",
  });
  tr3.onChatChunk({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, id: "call_patch", function: { name: "apply_", arguments: "" } }] } }] });
  tr3.onChatChunk({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, function: { name: "patch", arguments: "" } }] } }] });
  tr3.onChatChunk({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, function: { arguments: JSON.stringify({ input: "*** Begin Patch\n*** End Patch" }) } }] }, finish_reason: "tool_calls" }] });
  const done3 = tr3.finish();
  assert.equal(events3.filter((e) => e.payload?.item?.type === "function_call").length, 0, "分片 custom 工具名期间不得提前发 function_call");
  assert.equal(done3.output.length, 1);
  assert.equal(done3.output[0].id, "ctc_0");
  assert.equal(done3.output[0].type, "custom_tool_call");
  assert.equal(done3.output[0].name, "apply_patch");
  assert.equal(done3.output[0].input, "*** Begin Patch\n*** End Patch");

  // 4) 分片普通工具名 "exec_" + "command" 与部分中转站重复发送完整名均能干净拼装
  const tr4 = createChatToResponsesTranslator({ emit: () => {}, model: "deepseek-chat" });
  tr4.onChatChunk({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, id: "call_cmd", function: { name: "exec_", arguments: "" } }] } }] });
  tr4.onChatChunk({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, function: { name: "command", arguments: "" } }] } }] });
  tr4.onChatChunk({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, function: { name: "exec_command", arguments: "{\"cmd\":\"id\"}" } }] }, finish_reason: "tool_calls" }] });
  const done4 = tr4.finish();
  assert.equal(done4.output[0].id, "fc_0");
  assert.equal(done4.output[0].name, "exec_command");
  assert.equal(done4.output[0].arguments, "{\"cmd\":\"id\"}");
});

test("M-10 stringifyToolOutput 拦截 input_image 与 base64 data URI 防止撑爆上下文", () => {
  const pngB64 = Buffer.alloc(900, 0x41).toString("base64"); // 900 bytes -> 1200 b64 chars
  const pngUri = `data:image/png;base64,${pngB64}`;

  assert.equal(stringifyToolOutput({ type: "input_image", image_url: pngUri }), "[image omitted: image/png, 900 bytes]");
  assert.equal(
    stringifyToolOutput([
      { type: "input_text", text: "screenshot taken" },
      { type: "input_image", image_url: { url: pngUri } },
    ]),
    "screenshot taken\n[image omitted: image/png, 900 bytes]",
  );
  assert.equal(stringifyToolOutput(pngUri), "[image omitted: image/png, 900 bytes]");

  const nested = stringifyToolOutput({ status: "ok", preview: `inline:${pngUri}:end` });
  assert.ok(nested.includes("[image omitted: image/png, 900 bytes]"));
  assert.ok(!nested.includes(pngB64.slice(0, 40)));

  const { body } = responsesToChatRequest({
    model: "gpt-5.4",
    input: [
      { type: "function_call", call_id: "c_img", name: "screenshot", arguments: "{}" },
      { type: "function_call_output", call_id: "c_img", output: [{ type: "input_image", image_url: pngUri }] },
    ],
  });
  const toolMsg = body.messages.find((m) => m.role === "tool");
  assert.equal(toolMsg.content, "[image omitted: image/png, 900 bytes]");
});

test("M-10 provider-util IPv6 Fake-IP (fc00::/18、fd00::/18、fdfe:dcba:9876::/64) 与 resolveAndPinHost 全量安全集合", async () => {
  // allowTunFakeIp: true 放行常见代理 TUN IPv6 Fake-IP 段，继续阻断常规 RFC 4193 ULA 与 link-local
  assert.equal(isBlockedIp("fc00::1", { allowTunFakeIp: true }), false);
  assert.equal(isBlockedIp("fc00:3fff:ffff:ffff::1", { allowTunFakeIp: true }), false);
  assert.equal(isBlockedIp("fd00::1811", { allowTunFakeIp: true }), false, "v2rayNG/NekoBox/sing-box fd00::/18 Fake-IP 应放行");
  assert.equal(isBlockedIp("fd00:3fff:ffff:ffff::1", { allowTunFakeIp: true }), false);
  assert.equal(isBlockedIp("fdfe:dcba:9876::1", { allowTunFakeIp: true }), false, "Surge/Shadowrocket/Clash fdfe:dcba:9876::/64 Fake-IP 应放行");
  assert.equal(isBlockedIp("fc00:4000::1", { allowTunFakeIp: true }), true, "超出 fc00::/18 必须继续拦截");
  assert.equal(isBlockedIp("fd00:4000::1", { allowTunFakeIp: true }), true, "超出 fd00::/18 必须继续拦截");
  assert.equal(isBlockedIp("fc40::1", { allowTunFakeIp: true }), true, "常规 ULA fc40::/10 必须继续拦截");
  assert.equal(isBlockedIp("fd12:3456:789a::1", { allowTunFakeIp: true }), true, "常规 RFC 4193 内网 ULA 必须继续拦截");
  assert.equal(isBlockedIp("fdfe:dcba:9876:1::1", { allowTunFakeIp: true }), true, "超出 fdfe:dcba:9876::/64 必须继续拦截");
  assert.equal(isBlockedIp("fe80::1", { allowTunFakeIp: true }), true, "link-local fe80::/10 必须继续拦截");

  // allowTunFakeIp: false / 默认必须拦截全部 fc00::/7
  assert.equal(isBlockedIp("fc00::1", { allowTunFakeIp: false }), true);
  assert.equal(isBlockedIp("fd00::1811", { allowTunFakeIp: false }), true);
  assert.equal(isBlockedIp("fdfe:dcba:9876::1", { allowTunFakeIp: false }), true);
  assert.equal(isBlockedIp("fc00::1"), true);
  assert.equal(isBlockedIp("fd00::1811"), true);

  // 域名经 DNS 解析到 IPv6 Fake-IP 在 allowTunFakeIp: true 下放行；但直连字面量依然拒绝
  const fakePin = await resolveAndPinHost("api.deepseek.com", {
    allowTunFakeIp: true,
    lookupFn: async () => [{ address: "fc00::1234", family: 6 }],
  });
  assert.equal(fakePin.ip, "fc00::1234");
  assert.equal(fakePin.family, 6);
  const fakePinFd = await resolveAndPinHost("github.com", {
    allowTunFakeIp: true,
    lookupFn: async () => [{ address: "fd00::1811", family: 6 }],
  });
  assert.equal(fakePinFd.ip, "fd00::1811");
  assert.equal(fakePinFd.family, 6);
  await assert.rejects(
    () => resolveAndPinHost("fc00::1234", { allowTunFakeIp: true }),
    (e) => e?.code === "ERR_SSRF_BLOCKED",
  );
  await assert.rejects(
    () => resolveAndPinHost("fd00::1811", { allowTunFakeIp: true }),
    (e) => e?.code === "ERR_SSRF_BLOCKED",
  );
  await assert.rejects(
    () => resolveAndPinHost("fdfe:dcba:9876::1", { allowTunFakeIp: true }),
    (e) => e?.code === "ERR_SSRF_BLOCKED",
  );

  // 多记录全量校验：全部安全时按 Happy Eyeballs 交替返回；混入任意私网地址时 fail-closed 整组拒绝
  const pinned = await resolveAndPinHost("dual.example.test", {
    lookupFn: async () => [
      { address: "2606:4700::1", family: 6 },
      { address: "2606:4700::2", family: 6 },
      { address: "1.1.1.1", family: 4 },
    ],
  });
  assert.equal(pinned.ip, "2606:4700::1");
  assert.equal(pinned.address, "2606:4700::1");
  assert.deepEqual(pinned.addresses, [
    { address: "2606:4700::1", family: 6 },
    { address: "1.1.1.1", family: 4 },
    { address: "2606:4700::2", family: 6 },
  ]);

  const allFromLookup = await new Promise((resolve, reject) => {
    pinned.lookup("dual.example.test", { all: true }, (err, list) => (err ? reject(err) : resolve(list)));
  });
  assert.deepEqual(allFromLookup, pinned.addresses);
  await assert.rejects(
    () => new Promise((resolve, reject) => pinned.lookup("evil.example.test", { all: true }, (err, list) => (err ? reject(err) : resolve(list)))),
    (e) => e?.code === "ERR_SSRF_BLOCKED",
  );

  await assert.rejects(
    () => resolveAndPinHost("mixed.example.test", {
      lookupFn: async () => [{ address: "1.1.1.1", family: 4 }, { address: "10.0.0.1", family: 4 }],
    }),
    (e) => e?.code === "ERR_SSRF_BLOCKED",
  );
});

test("M-10 纯安全集合 Happy Eyeballs：IPv6 不可达时自动回退安全 IPv4 且绝不触发二次 DNS（Proxy + Tunnel）", async () => {
  // 1) 上游 HTTP 服务仅监听 127.0.0.1（::1 同端口无人监听，模拟 Android IPv6 不可达）
  const upSrv = http.createServer((_req, res) => {
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({
      id: "chat_he",
      choices: [{ index: 0, message: { role: "assistant", content: "eyeballs-v4-ok" }, finish_reason: "stop" }],
    }));
  });
  await new Promise((r) => upSrv.listen(0, "127.0.0.1", r));
  const upPort = upSrv.address().port;

  let proxyLookups = 0;
  const proxy = await createCodexProxyServer({
    baseUrl: `http://eyeballs-proxy.example.test:${upPort}/v1`,
    apiKey: "sk-he",
    wireApi: "chat",
    model: "deepseek-chat",
    allowLoopback: true,
    happyEyeballsTimeoutMs: 40,
    registerGlobal: false,
    lookupFn: async () => {
      proxyLookups++;
      return [{ address: "::1", family: 6 }, { address: "127.0.0.1", family: 4 }];
    },
  });

  // 2) TCP echo 服务仅监听 127.0.0.1，验证 codex-tunnel 同样支持纯安全集合 Happy Eyeballs
  const echoSrv = net.createServer((sock) => sock.pipe(sock));
  await new Promise((r) => echoSrv.listen(0, "127.0.0.1", r));
  const echoPort = echoSrv.address().port;

  let tunnelLookups = 0;
  const tunnel = await createCodexNetTunnel({
    allowLoopback: true,
    allowPlainHttpPorts: true,
    happyEyeballsTimeoutMs: 40,
    registerGlobal: false,
    lookupFn: async () => {
      tunnelLookups++;
      return [{ address: "::1", family: 6 }, { address: "127.0.0.1", family: 4 }];
    },
  });

  try {
    const body = Buffer.from(JSON.stringify({ model: "deepseek-chat", input: "ping", stream: false }), "utf8");
    const proxyResp = await new Promise((resolve, reject) => {
      const req = http.request({
        host: "127.0.0.1",
        port: proxy.port,
        path: "/v1/responses",
        method: "POST",
        headers: {
          host: `127.0.0.1:${proxy.port}`,
          authorization: proxy.authHeader,
          "content-type": "application/json",
          "content-length": body.length,
        },
      }, (res) => {
        const chunks = [];
        res.on("data", (c) => chunks.push(c));
        res.on("end", () => resolve({ status: res.statusCode, text: Buffer.concat(chunks).toString("utf8") }));
        res.on("error", reject);
      });
      req.on("error", reject);
      req.end(body);
    });
    assert.equal(proxyResp.status, 200);
    assert.equal(JSON.parse(proxyResp.text).output[0].content[0].text, "eyeballs-v4-ok");
    assert.equal(proxyLookups, 1, "Proxy 回退 IPv4 绝不得触发二次 DNS 解析");

    const auth = `Basic ${Buffer.from(`${tunnel.user}:${tunnel.token}`).toString("base64")}`;
    const conn = await sendConnectRaw(tunnel.port, `eyeballs-tunnel.example.test:${echoPort}`, auth);
    try {
      assert.ok(conn.header.includes("200 Connection Established"), `expected 200, got ${conn.header}`);
      const echoed = await new Promise((resolve, reject) => {
        conn.sock.once("data", (d) => resolve(d.toString("utf8")));
        conn.sock.once("error", reject);
        conn.sock.write("hello-v4-fallback");
      });
      assert.equal(echoed, "hello-v4-fallback");
      assert.equal(tunnelLookups, 1, "Tunnel 回退 IPv4 绝不得触发二次 DNS 解析");
    } finally {
      conn.sock.destroy();
    }
  } finally {
    await Promise.all([
      proxy.close(),
      tunnel.close(),
      new Promise((r) => { try { upSrv.closeAllConnections?.(); } catch { /* 清理测试连接 */ } upSrv.close(() => r()); }),
      new Promise((r) => echoSrv.close(() => r())),
    ]);
  }
});

test("M-10 codex-tunnel 端点白名单清理：removeCodexTunnelEndpoint / clearCodexTunnelEndpoints / setCodexTunnelEndpoints", async () => {
  clearCodexTunnelEndpoints();
  const lookedUp = [];
  const tunnel = await createCodexNetTunnel({
    allowLoopback: false,
    registerGlobal: false,
    lookupFn: async (host) => {
      lookedUp.push(host);
      return [{ address: "10.0.0.99", family: 4 }]; // 私网地址，用于探测是否通过了端口白名单进入 DNS 校验
    },
  });
  const auth = `Basic ${Buffer.from(`${tunnel.user}:${tunnel.token}`).toString("base64")}`;

  try {
    assert.equal(allowCodexTunnelEndpoint("https://relay-a.example.test:8443/v1"), true);
    assert.equal(allowCodexTunnelEndpoint("https://relay-b.example.test:9443/v1"), true);
    assert.deepEqual(listCodexTunnelEndpoints().sort(), ["relay-a.example.test:8443", "relay-b.example.test:9443"]);

    // 放行状态：relay-a:8443 进入 lookupFn（随后被私网 SSRF 挡下）
    const r1 = await sendConnectRaw(tunnel.port, "relay-a.example.test:8443", auth);
    r1.sock.destroy();
    assert.ok(r1.header.includes("403"));
    assert.deepEqual(lookedUp, ["relay-a.example.test"]);

    // removeCodexTunnelEndpoint 移除 relay-a -> 不再进入 lookupFn，直接 403；relay-b 仍保留
    assert.equal(removeCodexTunnelEndpoint("https://relay-a.example.test:8443/v1"), true);
    assert.equal(removeCodexTunnelEndpoint("https://relay-a.example.test:8443/v1"), false);
    lookedUp.length = 0;
    const r2 = await sendConnectRaw(tunnel.port, "relay-a.example.test:8443", auth);
    r2.sock.destroy();
    assert.ok(r2.header.includes("403"));
    assert.equal(lookedUp.length, 0, "已移除的自定义中转端口不得再触发 DNS 查询");

    const r3 = await sendConnectRaw(tunnel.port, "relay-b.example.test:9443", auth);
    r3.sock.destroy();
    assert.deepEqual(lookedUp, ["relay-b.example.test"]);

    // clearCodexTunnelEndpoints 清空所有已放行端点 -> relay-b 也不再进入 lookupFn
    clearCodexTunnelEndpoints();
    assert.deepEqual(listCodexTunnelEndpoints(), []);
    lookedUp.length = 0;
    const r4 = await sendConnectRaw(tunnel.port, "relay-b.example.test:9443", auth);
    r4.sock.destroy();
    assert.ok(r4.header.includes("403"));
    assert.equal(lookedUp.length, 0, "clearCodexTunnelEndpoints 后所有旧放行中转主机必须彻底吊销");

    // setCodexTunnelEndpoints 原子替换并过滤非法协议与危险端口
    const count = setCodexTunnelEndpoints([
      "https://relay-c.example.test:7443/v1",
      "http://plain.example.test:7443/v1",
      "https://ssh.example.test:22/v1",
    ]);
    assert.equal(count, 1);
    assert.deepEqual(listCodexTunnelEndpoints(), ["relay-c.example.test:7443"]);
  } finally {
    clearCodexTunnelEndpoints();
    await tunnel.close();
  }
});
