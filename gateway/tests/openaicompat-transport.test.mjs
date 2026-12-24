// R-84 回归：openaicompat-transport.mjs 与 openaicompat.mjs 限流/传输/代际生命周期独立单测
// 覆盖：资源单次幂等释放、队列与解压流断连、keep-alive 排空、陈旧连接单次重试、迟到旧代不覆盖新代、sealed 硬禁用
import "../gw/config.mjs";
import test from "node:test";
import assert from "node:assert/strict";
import { EventEmitter } from "node:events";
import { PassThrough } from "node:stream";
import zlib from "node:zlib";
import { _setSealed } from "../gw/edition.mjs";
import { HttpError } from "../gw/openaicompat-codec.mjs";
import {
  UPSTREAM_DRAIN_REUSE_MAX_BYTES,
  createBridgeLimiter,
  createUpstreamTransport,
  drainUpstreamForReuse,
  isStaleSocketError,
  readErrorSnippet,
  wrapUpstreamBody,
} from "../gw/openaicompat-transport.mjs";
import {
  closeOpenAiIngress,
  ensureOpenAiIngress,
  getOpenAiBridgeStats,
  openAiIngressFor,
  updateOpenAiConcurrency,
  updateOpenAiModels,
} from "../gw/openaicompat.mjs";

test("限流器资源严格单次释放：enterRead / acquire / close 重复调用均幂等不漏不借", async () => {
  const limiter = createBridgeLimiter({ maxActive: 2, maxQueue: 4, maxQueueBytes: 1024, queueTimeoutMs: 5000 });

  // 1. 两个并发槽位占满后，重复释放 release1 绝不扣掉 release2 的计数
  const rel1 = await limiter.acquire({ bytes: 10, priority: 0 });
  const rel2 = await limiter.acquire({ bytes: 10, priority: 1 });
  assert.equal(limiter.stats().active, 2);

  rel1();
  rel1();
  rel1();
  assert.equal(limiter.stats().active, 1, "release1 重复调用三次只能释放 1 个槽位");

  // 2. enterRead 重复离开也只扣减一次 reading 计数
  const leave1 = limiter.enterRead(100);
  const leave2 = limiter.enterRead(100);
  assert.equal(limiter.stats().reading, 2);
  leave1();
  leave1();
  leave1();
  assert.equal(limiter.stats().reading, 1, "leaveRead 重复调用三次只能扣减 1 个读者");
  leave2();
  assert.equal(limiter.stats().reading, 0);

  // 3. 排队等待中的项在 close() 时统一 503 拒绝一次；再次 close() 幂等
  const rel3 = await limiter.acquire({ bytes: 10, priority: 0 });
  assert.equal(limiter.stats().active, 2);
  const queuedP = limiter.acquire({ bytes: 200, priority: 1 });
  assert.equal(limiter.stats().queued, 1);
  assert.equal(limiter.stats().queuedBytes, 200);

  limiter.close();
  limiter.close();
  await assert.rejects(queuedP, (err) => err instanceof HttpError && err.status === 503);
  assert.equal(limiter.stats().queued, 0);
  assert.equal(limiter.stats().queuedBytes, 0);
  assert.equal(limiter.stats().closed, true);

  assert.throws(() => limiter.enterRead(10), (err) => err instanceof HttpError && err.status === 503);
  await assert.rejects(() => limiter.acquire({ bytes: 10 }), (err) => err instanceof HttpError && err.status === 503);

  // 关闭后残留的 release 依然安全幂等
  rel2();
  rel3();
  rel3();
  assert.equal(limiter.stats().active, 0);
});

test("排队中断连：abort 立即撤出队列并释放 queuedBytes，绝不占用后续槽位", async () => {
  const limiter = createBridgeLimiter({ maxActive: 1, maxQueue: 4, maxQueueBytes: 1000, queueTimeoutMs: 5000 });
  const rel0 = await limiter.acquire({ bytes: 10, priority: 0 });

  const ac = new AbortController();
  const pAborted = limiter.acquire({ bytes: 300, priority: 0, signal: ac.signal });
  const pSurvivor = limiter.acquire({ bytes: 100, priority: 1 });
  assert.equal(limiter.stats().queued, 2);
  assert.equal(limiter.stats().queuedBytes, 400);

  ac.abort();
  await assert.rejects(pAborted, /aborted/);
  assert.equal(limiter.stats().queued, 1);
  assert.equal(limiter.stats().queuedBytes, 100, "断连请求必须立刻归还字节预算");

  rel0();
  const relSurvivor = await pSurvivor;
  assert.equal(limiter.stats().active, 1);
  assert.equal(limiter.stats().queued, 0);
  relSurvivor();
  assert.equal(limiter.stats().active, 0);
});

test("wrapUpstreamBody 与 readErrorSnippet：解压流中途断连/提前关闭不挂死，cleanup 严格单次幂等", async () => {
  // 1. gzip 中途 abort：解压流与原响应流同步销毁，且 cleanup 多次调用幂等
  const raw = new PassThrough();
  raw.headers = { "content-encoding": "gzip" };
  raw.complete = false;
  let destroyCount = 0;
  const origDestroy = raw.destroy.bind(raw);
  raw.destroy = (...args) => { destroyCount++; return origDestroy(...args); };

  const ac = new AbortController();
  const { body, cleanup } = wrapUpstreamBody(raw, ac.signal);
  body.on("error", () => { /* 预期中断错误 */ });
  ac.abort();
  assert.equal(raw.destroyed, true);
  assert.equal(body.destroyed, true);

  const countBeforeCleanup = destroyCount;
  cleanup();
  cleanup();
  cleanup();
  assert.equal(destroyCount, countBeforeCleanup, "cleanup 重复调用不得再次触发 destroy");

  // 2. 上游提前半关闭（complete=false）：gunzip 立即销毁报错
  const raw2 = new PassThrough();
  raw2.headers = { "content-encoding": "gzip" };
  raw2.complete = false;
  const ac2 = new AbortController();
  const w2 = wrapUpstreamBody(raw2, ac2.signal);
  const errP = new Promise((resolve) => w2.body.once("error", resolve));
  raw2.emit("close");
  const sawErr = await errP;
  assert.ok(sawErr && /prematurely/i.test(sawErr.message));
  assert.equal(w2.body.destroyed, true);
  w2.cleanup();

  // 3. readErrorSnippet 解压 gzip 错误体并脱敏密钥
  const raw3 = new PassThrough();
  raw3.headers = { "content-encoding": "gzip" };
  raw3.complete = true;
  const secret = "sk-secret987654321";
  raw3.end(zlib.gzipSync(Buffer.from(JSON.stringify({ error: { message: `bad auth Bearer ${secret}` } }))));
  const { detail, snippet } = await readErrorSnippet(raw3, secret, new AbortController().signal);
  assert.equal(detail.includes(secret), false);
  assert.match(snippet, /bad auth Bearer …/);
});

test("drainUpstreamForReuse：正常尾字节归还连接池、超字节/超时/断连立即销毁套接字", async () => {
  // 1. 少量尾字节并正常 end → 不销毁（可复用 keep-alive）
  const s1 = new PassThrough({ autoDestroy: false });
  let s1Destroyed = 0;
  const origS1Destroy = s1.destroy.bind(s1);
  s1.destroy = (...args) => { s1Destroyed++; return origS1Destroy(...args); };
  const p1 = drainUpstreamForReuse(s1, s1, new AbortController().signal, 200);
  s1.write(Buffer.from("tail"));
  s1.end();
  await p1;
  assert.equal(s1Destroyed, 0, "正常短排空结束不得调用 destroy");
  assert.equal(s1.destroyed, false, "正常短排空结束不得销毁套接字");

  // 2. 尾字节超限 (> UPSTREAM_DRAIN_REUSE_MAX_BYTES) → 立刻销毁
  const s2 = new PassThrough();
  const p2 = drainUpstreamForReuse(s2, s2, new AbortController().signal, 200);
  s2.write(Buffer.alloc(UPSTREAM_DRAIN_REUSE_MAX_BYTES + 16, 0x61));
  await p2;
  assert.equal(s2.destroyed, true, "尾字节超预算必须销毁套接字");

  // 3. 排空超时 → 销毁（Node 22 下纯内存 PassThrough 仅剩 unref 定时器会提前退出事件循环）
  const s3 = new PassThrough();
  const keepAlive3 = setTimeout(() => {}, 1000);
  try {
    await drainUpstreamForReuse(s3, s3, new AbortController().signal, 20);
  } finally {
    clearTimeout(keepAlive3);
  }
  assert.equal(s3.destroyed, true, "排空超时必须销毁套接字");

  // 4. 排空期间 abort → 销毁
  const s4 = new PassThrough();
  const ac4 = new AbortController();
  const p4 = drainUpstreamForReuse(s4, s4, ac4.signal, 200);
  ac4.abort();
  await p4;
  assert.equal(s4.destroyed, true, "排空中止必须销毁套接字");
});

test("createUpstreamTransport：陈旧复用连接单次重试、非复用不重试、旧代被 destroyAgents 后绝不重试", async () => {
  assert.equal(isStaleSocketError({ code: "ECONNRESET" }), true);
  assert.equal(isStaleSocketError({ message: "socket hang up" }), true);
  assert.equal(isStaleSocketError({ code: "ECONNREFUSED" }), false);

  function makeFakeHttp(behavior) {
    let calls = 0;
    let agentDestroys = 0;
    class FakeAgent extends EventEmitter {
      destroy() { agentDestroys++; }
    }
    return {
      get calls() { return calls; },
      get agentDestroys() { return agentDestroys; },
      mod: {
        Agent: FakeAgent,
        request(opts, cb) {
          calls++;
          const idx = calls;
          const req = new EventEmitter();
          req.reusedSocket = false;
          req.end = () => {
            queueMicrotask(() => behavior({ idx, opts, req, cb }));
          };
          return req;
        },
      },
    };
  }

  // 场景 A：同代 reusedSocket ECONNRESET → 用 agent:false 重试一次成功
  const fakeA = makeFakeHttp(({ idx, opts, req, cb }) => {
    if (idx === 1) {
      assert.ok(opts.agent !== false, "首次请求走连接池");
      req.reusedSocket = true;
      req.emit("error", Object.assign(new Error("read ECONNRESET"), { code: "ECONNRESET" }));
    } else {
      assert.equal(opts.agent, false, "陈旧连接重试必须走全新无池连接");
      const res = new EventEmitter();
      res.statusCode = 200;
      cb(res);
    }
  });
  const trA = createUpstreamTransport({ httpMod: fakeA.mod, httpsMod: fakeA.mod, writeLog: () => {} });
  const resA = await trA.callUpstream("http://127.0.0.1:9999/v1/chat/completions", "sk-test", { hi: 1 }, new AbortController().signal);
  assert.equal(resA.statusCode, 200);
  assert.equal(fakeA.calls, 2);
  // destroyAgents 幂等：第一次真正销毁池，第二次返回 false 不重复销毁
  assert.equal(trA.destroyAgents(), true);
  assert.equal(trA.destroyAgents(), false);
  assert.equal(fakeA.agentDestroys, 2, "http 与 https 池各仅销毁一次");

  // 场景 B：在途旧代期间调用 destroyAgents() 递增代际 → 旧代 ECONNRESET 绝不得重试
  let triggerErr = null;
  const fakeB = makeFakeHttp(({ req }) => {
    req.reusedSocket = true;
    triggerErr = () => req.emit("error", Object.assign(new Error("read ECONNRESET"), { code: "ECONNRESET" }));
  });
  const trB = createUpstreamTransport({ httpMod: fakeB.mod, httpsMod: fakeB.mod, writeLog: () => {} });
  const callP = trB.callUpstream("http://127.0.0.1:9999/v1/chat/completions", "sk-test", { hi: 1 }, new AbortController().signal);
  await new Promise((r) => setTimeout(r, 10));
  trB.destroyAgents();
  triggerErr();
  await assert.rejects(callP, /ECONNRESET/);
  assert.equal(fakeB.calls, 1, "连接池已换代，旧代失败绝不得发起重试");

  // 场景 C：非复用连接 ECONNRESET → 绝不重试
  const fakeC = makeFakeHttp(({ req }) => {
    req.reusedSocket = false;
    req.emit("error", Object.assign(new Error("read ECONNRESET"), { code: "ECONNRESET" }));
  });
  const trC = createUpstreamTransport({ httpMod: fakeC.mod, httpsMod: fakeC.mod, writeLog: () => {} });
  await assert.rejects(
    trC.callUpstream("http://127.0.0.1:9999/v1/chat/completions", "sk-test", { hi: 1 }, new AbortController().signal),
    /ECONNRESET/,
  );
  assert.equal(fakeC.calls, 1);
  trC.destroyAgents();
});

test("入口代际隔离与热更新：迟到旧代启动绝不覆盖新代，sealed 生产态硬性禁用", async () => {
  _setSealed(false);
  const cfgA = { protocol: "openai", baseUrl: "http://127.0.0.1:18081/v1", apiKey: "sk-key-aaaa-1234", defaultModel: "model-a", maxConcurrency: 4 };
  const cfgB = { protocol: "openai", baseUrl: "http://127.0.0.1:18082/v1", apiKey: "sk-key-bbbb-5678", defaultModel: "model-b", maxConcurrency: 6 };

  try {
    // 发起旧代 A 启动 → 在其 listen 回调到达前同步 closeOpenAiIngress 并启动新代 B
    const pA = ensureOpenAiIngress(cfgA);
    closeOpenAiIngress();
    const pB = ensureOpenAiIngress(cfgB);
    const [rA, rB] = await Promise.all([pA, pB]);

    assert.equal(rA, null, "被新代取代的迟到旧代启动必须自销毁并返回 null");
    assert.ok(rB && rB.port > 0 && rB.model === "model-b", "新代 B 必须成为唯一活跃入口");
    assert.equal(openAiIngressFor(cfgA), null, "旧代 A 不得覆盖当前活跃入口");
    assert.equal(openAiIngressFor(cfgB)?.port, rB.port, "当前入口必须为新代 B");

    // 原地热更新只影响匹配配置，不换端口
    const uWrong = updateOpenAiConcurrency(10, cfgA);
    assert.equal(uWrong.updated, false);
    const uOk = updateOpenAiConcurrency(10, cfgB);
    assert.deepEqual(uOk, { updated: true, maxActive: 10 });
    assert.equal(getOpenAiBridgeStats()?.maxActive, 10);
    assert.equal(openAiIngressFor(cfgB)?.port, rB.port);

    const mOk = updateOpenAiModels({ ...cfgB, extraModels: ["model-b-fast"] });
    assert.equal(mOk.updated, true);
    assert.deepEqual(mOk.models, ["model-b", "model-b-fast"]);
    assert.equal(openAiIngressFor(cfgB, "", "model-b-fast")?.model, "model-b-fast");

    // 重复关闭幂等且清空统计
    closeOpenAiIngress();
    closeOpenAiIngress();
    assert.equal(getOpenAiBridgeStats(), null);

    // 遵循 v0.3.3 正式版现状：sealed()=true 下硬性禁用，不复活任何禁用开关
    _setSealed(true);
    assert.equal(openAiIngressFor(cfgB), null);
    await assert.rejects(() => ensureOpenAiIngress(cfgB), /disabled in release builds/i);
  } finally {
    closeOpenAiIngress();
    _setSealed(false);
  }
});
