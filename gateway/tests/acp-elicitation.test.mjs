import { reqLang } from "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import { isEnginePortsBound } from "../gw/engine-port.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
import {
  elicitationSchemaToAskInput,
  askAnswersToElicitationContent,
  handleAcpElicitation,
} from "../gw/acp-elicitation.mjs";
import { createTurnHandlers } from "../gw/acp-turn-handlers.mjs";
import { Readable } from "node:stream";
import { createAcpPermissionHandler } from "../gw/run-permissions.mjs";
import { RUNS } from "../gw/runs.mjs";
import { routeRun } from "../gw/run.mjs";

if (!isEnginePortsBound()) bindAgyEnginePorts();

test("ACP elicitation 表单 Schema 转原生 questions[] 并准确还原单选/多选/布尔/数字答案", () => {
  const params = {
    mode: "form",
    message: "请确认部署偏好",
    requestedSchema: {
      type: "object",
      properties: {
        db: {
          type: "string",
          title: "选用哪种数据库？",
          oneOf: [
            { const: "pg", title: "PostgreSQL (推荐)", description: "生产级关系库" },
            { const: "sqlite", title: "SQLite", description: "单文件零配置" },
          ],
        },
        features: {
          type: "array",
          title: "需要启用哪些模块？",
          items: {
            enum: ["auth", "metrics", "cache"],
            enumNames: ["用户鉴权", "监控指标", "缓存层"],
          },
        },
        dryRun: { type: "boolean", title: "是否仅演练？" },
        workers: { type: "integer", title: "并发线程数" },
      },
    },
  };

  const { input, fields } = elicitationSchemaToAskInput(params);
  assert.equal(input.questions.length, 4);
  assert.equal(input.questions[0].multiSelect, false);
  assert.deepEqual(input.questions[0].options, [
    { label: "PostgreSQL (推荐)", description: "生产级关系库" },
    { label: "SQLite", description: "单文件零配置" },
  ]);
  assert.equal(input.questions[1].multiSelect, true);
  assert.equal(input.questions[2].options.length, 2);
  assert.equal(input.questions[3].options.length, 0);

  const content = askAnswersToElicitationContent({
    "选用哪种数据库？": "PostgreSQL (推荐)",
    "需要启用哪些模块？": "用户鉴权, 缓存层",
    "是否仅演练？": "是",
    "并发线程数": "8",
  }, fields);

  assert.deepEqual(content, {
    db: "pg",
    features: ["auth", "cache"],
    dryRun: true,
    workers: 8,
  });
});

test("handleAcpElicitation 与 createAcpPermissionHandler 联合闭环：不标 answersUnsupported 且回传 accept/decline/cancel", async () => {
  const events = [];
  const run = { id: "r-elic-1", sessionId: "s-elic-1", permMode: "default", aborted: false, ended: false };
  const port = {
    runTag: () => "[r-elic-1]",
    publishState: () => {},
    holdLane: () => {},
    setPermMode: () => {},
    abortRun: () => {},
    permView: (p) => p,
  };
  const askPermission = createAcpPermissionHandler({
    run, emit: (ev) => events.push(ev), allowed: [], disallowed: [], port, waitMs: 5000,
  });

  let pending = 0;
  const pAccept = handleAcpElicitation({
    mode: "form",
    message: "选择构建模式",
    requestedSchema: {
      type: "object",
      properties: {
        mode: { type: "string", title: "构建模式", enum: ["debug", "release"] },
      },
    },
  }, { askPermission, run, log: () => {}, bumpPending: (d) => { pending += d; } });

  const reqEv = events.find((e) => e.type === "perm_request");
  assert.ok(reqEv, "应推送 perm_request 给前端");
  assert.equal(reqEv.tool, "ask_question");
  assert.equal(reqEv.answersUnsupported, undefined, "ACP elicitation 必须支持提交回答");
  assert.equal(pending, 1);

  const ok = run.answerPerm(reqEv.id, { behavior: "allow", answers: { "构建模式": "release" } });
  assert.equal(ok, true);
  const resAccept = await pAccept;
  assert.deepEqual(resAccept, { action: "accept", content: { mode: "release" } });
  assert.equal(pending, 0);

  // 拒绝路径 -> decline
  events.length = 0;
  const pDecline = handleAcpElicitation({
    mode: "form",
    message: "补充说明",
    requestedSchema: { type: "object", properties: { note: { type: "string", title: "备注" } } },
  }, { askPermission, run, log: () => {}, bumpPending: (d) => { pending += d; } });
  const reqEv2 = events.find((e) => e.type === "perm_request");
  run.answerPerm(reqEv2.id, { behavior: "deny" });
  assert.deepEqual(await pDecline, { action: "decline" });
  assert.equal(pending, 0);
});

test("多字段保留表单总说明、支持本地化布尔文案、自动回填 default 并拦截缺失 required 字段", async () => {
  const { input, fields } = elicitationSchemaToAskInput({
    mode: "form",
    message: "Please confirm release settings",
    requestedSchema: {
      type: "object",
      required: ["env", "retries"],
      properties: {
        env: { type: "string", title: "Target environment", enum: ["staging", "prod"] },
        dryRun: { type: "boolean", title: "Dry run?" },
        retries: { type: "integer", title: "Max retries", default: 3 },
      },
    },
  }, { labels: { yes: "Yes", no: "No", fallbackQuestion: "Please reply" } });

  // 1) 首题自动附带顶层表单说明，且本地化布尔选项为 Yes / No
  assert.equal(input.questions[0].question, "Please confirm release settings\nTarget environment");
  assert.deepEqual(input.questions[1].options, [{ label: "Yes" }, { label: "No" }]);
  assert.equal(input.questions[0].required, true);
  assert.equal(input.questions[2].default, 3);

  // 2) 未填 retries 时自动应用 schema.default = 3，本地化 Yes 还原为 true
  const content = askAnswersToElicitationContent({
    "Please confirm release settings\nTarget environment": "prod",
    "Dry run?": "Yes",
  }, fields);
  assert.deepEqual(content, { env: "prod", dryRun: true, retries: 3 });

  // 3) 空属性表单使用本地化 fallbackQuestion
  const empty = elicitationSchemaToAskInput({ mode: "form", requestedSchema: { type: "object", properties: {} } }, {
    labels: { fallbackQuestion: "Please reply" },
  });
  assert.equal(empty.input.questions[0].question, "Please reply");

  // 4) 必填项 env 漏填时：createAcpPermissionHandler + run.answerPerm 拦截不放行，补齐后放行并自动带出 default
  const events = [];
  const run = { id: "r-elic-req", sessionId: "s-elic-req", permMode: "default", aborted: false, ended: false };
  const port = {
    runTag: () => "[r-elic-req]",
    publishState: () => {},
    holdLane: () => {},
    setPermMode: () => {},
    abortRun: () => {},
    permView: (p) => p,
  };
  const askPermission = createAcpPermissionHandler({
    run, emit: (ev) => events.push(ev), allowed: [], disallowed: [], port, waitMs: 5000,
  });
  const pReq = handleAcpElicitation({
    mode: "form",
    message: "Deploy check",
    requestedSchema: {
      type: "object",
      required: ["env", "retries"],
      properties: {
        env: { type: "string", title: "Target environment" },
        retries: { type: "integer", title: "Max retries", default: 3 },
      },
    },
  }, { askPermission, run, log: () => {} });

  const reqEv = events.find((e) => e.type === "perm_request");
  assert.ok(reqEv);
  // 漏填必填 env：经 /api/perm/answer 返回 422 invalid_answers，且卡片继续待决
  RUNS.set(run.id, run);
  try {
    const req = Readable.from([JSON.stringify({ runId: run.id, id: reqEv.id, behavior: "allow", answers: {} })]);
    req.method = "POST";
    req.headers = { "content-type": "application/json" };
    let statusCode = 0;
    let bodyStr = "";
    const res = {
      writeHead(code) { statusCode = code; },
      end(chunk) { bodyStr += String(chunk || ""); },
    };
    await routeRun(req, res, new URL("http://127.0.0.1/api/perm/answer"), "/api/perm/answer");
    assert.equal(statusCode, 422, `缺必填项应返回 422，实际 ${statusCode}: ${bodyStr}`);
    const body = JSON.parse(bodyStr);
    assert.equal(body.error, "invalid_answers");
    assert.match(body.message, /Target environment/);
    assert.equal(run.perms.has(reqEv.id), true, "缺必填项被拒后权限卡必须保持待决");
  } finally {
    RUNS.delete(run.id);
  }
  // 直接调 answerPerm 同样拦截
  assert.equal(run.answerPerm(reqEv.id, { behavior: "allow", answers: {} }), false);
  // 填上 env，不填 retries（靠 schema.default 补齐）：成功放行
  assert.equal(run.answerPerm(reqEv.id, { behavior: "allow", answers: { "Target environment": "staging" } }), true);
  assert.deepEqual(await pReq, { action: "accept", content: { env: "staging", retries: 3 } });

  // 5) 印尼语与阿拉伯语布尔自由输入也能正确还原
  const boolSpec = elicitationSchemaToAskInput({
    mode: "form",
    requestedSchema: { type: "object", properties: { ok1: { type: "boolean" }, ok2: { type: "boolean" }, ok3: { type: "boolean" }, ok4: { type: "boolean" } } },
  });
  assert.deepEqual(
    askAnswersToElicitationContent({ ok1: "Ya", ok2: "Tidak", ok3: "نعم", ok4: "لا" }, boolSpec.fields),
    { ok1: true, ok2: false, ok3: true, ok4: false }
  );

  // 6) 真实 createTurnHandlers(ctx).onRequest("elicitation/create") + reqLang("en") 全链路闭环
  const enEvents = [];
  const enRun = { id: "r-elic-en-real", sessionId: "s-elic-en-real", permMode: "default", aborted: false, ended: false };
  const enPort = {
    runTag: () => "[r-elic-en-real]",
    publishState: () => {},
    holdLane: () => {},
    setPermMode: () => {},
    abortRun: () => {},
    permView: (p) => p,
  };
  const enAsk = createAcpPermissionHandler({
    run: enRun, emit: (ev) => enEvents.push(ev), allowed: [], disallowed: [], port: enPort, waitMs: 5000,
  });
  const ctx = {
    run: enRun,
    askPermission: enAsk,
    pendingPermCount: 0,
    disallowedTools: [],
    state: { permMode: "default" },
    permMode: "default",
    bgCtrl: { collectSubagentConvs: () => [] },
    emit: (ev) => enEvents.push(ev),
  };

  RUNS.set(enRun.id, enRun);
  try {
    reqLang({ headers: { "x-cc-lang": "en" } });
    const handlers = createTurnHandlers(ctx);
    const elicP = handlers.onRequest("elicitation/create", {
      mode: "form",
      message: "Release confirmation",
      requestedSchema: {
        type: "object",
        required: ["env", "ok"],
        properties: {
          env: { type: "string", title: "Env" },
          ok: { type: "boolean", title: "Proceed?" },
        },
      },
    });

    assert.equal(ctx.pendingPermCount, 1, "elicitation 等待期间 pendingPermCount 必须为 1");
    const enReqEv = enEvents.find((e) => e.type === "perm_request");
    assert.ok(enReqEv, "createTurnHandlers 必须推送 perm_request");
    assert.deepEqual(
      enReqEv.input?.questions?.[1]?.options,
      [{ label: "Yes" }, { label: "No" }],
      "英文界面语言下布尔选项必须经 LAST_LANG 翻译为 Yes / No",
    );

    // POST /api/perm/answer 提交空答案 -> 返回 HTTP 422 且缺失项按英文分隔符拼接为 "Env, Proceed?"
    const badReq = Readable.from([JSON.stringify({ runId: enRun.id, id: enReqEv.id, behavior: "allow", answers: {} })]);
    badReq.method = "POST";
    badReq.headers = { "content-type": "application/json", "x-cc-lang": "en" };
    let badStatus = 0;
    let badBodyStr = "";
    const badRes = {
      writeHead(code) { badStatus = code; },
      end(chunk) { badBodyStr += String(chunk || ""); },
    };
    await routeRun(badReq, badRes, new URL("http://127.0.0.1/api/perm/answer"), "/api/perm/answer");
    assert.equal(badStatus, 422, `空答案必须返回 422，实际 ${badStatus}: ${badBodyStr}`);
    const badBody = JSON.parse(badBodyStr);
    assert.equal(badBody.error, "invalid_answers");
    assert.ok(
      String(badBody.message || "").includes("Env, Proceed?"),
      `英文错误提示必须包含 "Env, Proceed?"，实际: ${badBody.message}`,
    );
    assert.equal(ctx.pendingPermCount, 1);

    // POST /api/perm/answer 提交合法答案 -> 正确解析为 accept + 类型化 content，且 pendingPermCount 归零
    const goodReq = Readable.from([JSON.stringify({
      runId: enRun.id,
      id: enReqEv.id,
      behavior: "allow",
      answers: {
        "Release confirmation\nEnv": "prod",
        "Proceed?": "Yes",
      },
    })]);
    goodReq.method = "POST";
    goodReq.headers = { "content-type": "application/json", "x-cc-lang": "en" };
    let goodStatus = 0;
    let goodBodyStr = "";
    const goodRes = {
      writeHead(code) { goodStatus = code; },
      end(chunk) { goodBodyStr += String(chunk || ""); },
    };
    await routeRun(goodReq, goodRes, new URL("http://127.0.0.1/api/perm/answer"), "/api/perm/answer");
    assert.equal(goodStatus, 200, `合法答案应返回 200，实际 ${goodStatus}: ${goodBodyStr}`);
    assert.deepEqual(await elicP, { action: "accept", content: { env: "prod", ok: true } });
    assert.equal(ctx.pendingPermCount, 0, "elicitation 结算后 pendingPermCount 必须归 0");
  } finally {
    reqLang({ headers: { "x-cc-lang": "zh" } });
    RUNS.delete(enRun.id);
  }
});
