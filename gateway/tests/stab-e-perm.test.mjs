// e 组 FIND-043：权限超时由网关标记 expired: true，不冒充用户拒绝，且迟到应答被拒绝不重复发事件。
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { CFG } from "../gw/config.mjs";
import { createMockAcp } from "./fixtures/mock-acp.mjs";

test("FIND-043：真实权限卡超时触发 perm_resolved { behavior: 'deny', expired: true }，迟到 answerPerm 返回 false 且不发第二条事件", () => {
  const cwd = fs.mkdtempSync(path.join(CFG.workspace, "stab-e-perm-"));
  const mock = createMockAcp({
    sessionId: "sess-stab-e-perm",
    promptDelayMs: 80,
    permissionRequest: {
      toolCall: { toolCallId: "tc-stab-exp", title: "run_command", name: "run_command", rawInput: { CommandLine: "echo expire-me" } },
    },
  });
  const gwUrl = new URL("../gw/", import.meta.url).href;
  const ucUrl = new URL("./fixtures/uc-baseline.mjs", import.meta.url).href;
  try {
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", `
      import { Readable } from "node:stream";
      const { PATHS } = await import(${JSON.stringify(gwUrl + "config.mjs")});
      await import(${JSON.stringify(ucUrl)});
      const { SETTINGS } = await import(${JSON.stringify(gwUrl + "settings-store.mjs")});
      const { startRun, routeRun } = await import(${JSON.stringify(gwUrl + "run.mjs")});
      const { RUNS } = await import(${JSON.stringify(gwUrl + "runs.mjs")});
      const { onPublish } = await import(${JSON.stringify(gwUrl + "bus.mjs")});
      const { closeAllAcpClients } = await import(${JSON.stringify(gwUrl + "acp.mjs")});
    (await import(${JSON.stringify(gwUrl + "engine-agy-adapter.mjs")})).bindAgyEnginePorts();

      globalThis.fetch = async () => { throw new Error("blocked"); };
      SETTINGS.titleModel = "off";
      PATHS.agy = ${JSON.stringify(mock.execBin)};
      const keepAlive = setInterval(() => {}, 1000);
      const runId = "stab-e-perm-run";
      const resolved = [];
      let permId = null, capturedAnswer = null, lateAnswerRet = null, answerPermCleared = null;

      onPublish((ev) => {
        if (ev.runId !== runId) return;
        if (ev.type === "perm_request") {
          permId = ev.id;
          capturedAnswer = RUNS.get(runId)?.answerPerm || null;
        } else if (ev.type === "perm_resolved") {
          resolved.push(ev);
          if (resolved.length === 1 && capturedAnswer) {
            queueMicrotask(() => {
              answerPermCleared = RUNS.get(runId)?.answerPerm === null;
              lateAnswerRet = capturedAnswer(permId, { behavior: "allow" });
            });
          }
        }
      });

      await startRun({ id: runId, message: "trigger permission timeout", cwd: ${JSON.stringify(cwd)}, permissionMode: "default" });

      // 回合已结束后再走 /api/perm/answer 也必须被拒且不产生第二条 perm_resolved
      const req = Object.assign(Readable.from([Buffer.from(JSON.stringify({ runId, id: permId, behavior: "allow" }))]), { method: "POST", headers: {} });
      let lateHttpStatus = 0;
      await routeRun(req, { writeHead: (s) => { lateHttpStatus = s; }, end: () => {} }, new URL("http://127.0.0.1/api/perm/answer"), "/api/perm/answer");

      clearInterval(keepAlive);
      closeAllAcpClients();
      console.log(JSON.stringify({ permId, resolved, lateAnswerRet, answerPermCleared, lateHttpStatus }));
      process.exit(0);
    `], {
      env: { ...process.env, CCAPP_PERM_WAIT_MS: "40", CCAPP_TEST: "1" },
      encoding: "utf8",
      timeout: 15_000,
    });
    assert.ifError(r.error);
    assert.equal(r.status, 0, r.stderr || r.stdout);
    const out = JSON.parse(r.stdout.trim().split("\n").pop());
    assert.ok(out.permId, "应先收到 perm_request");
    assert.equal(out.resolved.length, 1, "超时后迟到应答不得发出第二条 perm_resolved");
    assert.equal(out.resolved[0].id, out.permId);
    assert.equal(out.resolved[0].behavior, "deny");
    assert.equal(out.resolved[0].expired, true, "权限超时必须标记 expired: true");
    assert.equal(out.answerPermCleared, true, "超时收口后 run.answerPerm 应被清空");
    assert.equal(out.lateAnswerRet, false, "迟到 answerPerm 必须返回 false");
    assert.equal(out.lateHttpStatus, 409, "迟到 /api/perm/answer 必须返回 409");
    assert.equal(mock.permissionDecisions().at(-1)?.optionId, "reject_once", "超时后网关须向 ACP 回传拒绝");
  } finally {
    mock.cleanup();
    fs.rmSync(cwd, { recursive: true, force: true });
  }
});
