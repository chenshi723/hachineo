import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1") {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-auth-test-")));
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(ownTmp, "home");
  process.env.CCAPP_WORKSPACE = path.join(ownTmp, "work");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}

const {
  DEVICE_LOGIN_STATES,
  cancelDeviceCodeLogin,
  clearCodexCredentials,
  clearDeviceCodeLoginFlows,
  handleLoginCompletedNotification,
  hasCodexApiCredentials,
  hasCodexSessionFiles,
  listCodexCredentialFiles,
  loadCodexApiCredentials,
  pollDeviceCodeLogin,
  saveCodexApiCredentials,
  startDeviceCodeLogin,
} = await import("../gw/codex-auth.mjs");

const tmpDirs = [];
function mkTmp(prefix = "codex-auth-") {
  const d = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), prefix)));
  tmpDirs.push(d);
  return d;
}

after(() => {
  clearDeviceCodeLoginFlows();
  for (const d of tmpDirs) {
    try { fs.rmSync(d, { recursive: true, force: true }); } catch { /* 清理临时目录失败可忽略 */ }
  }
  if (ownTmp) {
    try { fs.rmSync(ownTmp, { recursive: true, force: true }); } catch { /* 清理测试 home 失败可忽略 */ }
  }
});

describe("codex-auth.mjs (L1)", () => {
  it("runs ChatGPT Device Code flow with monotonic expiry, weak-network preservation, notification success, and cancel", async () => {
    let monoNow = 1_000_000;
    const nowFn = () => monoNow;
    let cancelledIds = [];
    let accountReadShouldFail = true;
    const mockClient = {
      async accountLoginStart(params) {
        assert.equal(params.type, "chatgptDeviceCode");
        return { loginId: "login_1", userCode: "ABCD-1234", verificationUrl: "https://auth.openai.com/codex/device", expiresInSec: 60 };
      },
      async accountRead() {
        if (accountReadShouldFail) throw new Error("ETIMEDOUT");
        return { account: { type: "chatgpt", email: "user@example.com" } };
      },
      async accountLoginCancel({ loginId }) {
        cancelledIds.push(loginId);
        return {};
      },
    };

    const started = await startDeviceCodeLogin({ client: mockClient, nowFn });
    assert.equal(started.state, DEVICE_LOGIN_STATES.AWAITING_VERIFY);
    assert.equal(started.userCode, "ABCD-1234");
    assert.equal(started.remainingSec, 60);

    // Weak network during poll preserves userCode and sets networkDegraded=true
    monoNow += 15_000;
    const degraded = await pollDeviceCodeLogin("login_1", { client: mockClient, nowFn });
    assert.equal(degraded.state, DEVICE_LOGIN_STATES.AWAITING_VERIFY);
    assert.equal(degraded.networkDegraded, true);
    assert.equal(degraded.userCode, "ABCD-1234");
    assert.equal(degraded.remainingSec, 45);

    // Server push notification transitions to Success
    const done = handleLoginCompletedNotification({ loginId: "login_1", success: true });
    assert.equal(done.state, DEVICE_LOGIN_STATES.SUCCESS);

    // Second flow: test expiry via monotonic clock
    const mockClient2 = {
      ...mockClient,
      async accountLoginStart() {
        return { loginId: "login_2", userCode: "EFGH-5678", verificationUrl: "https://auth.openai.com/codex/device", expiresInSec: 30 };
      },
    };
    await startDeviceCodeLogin({ client: mockClient2, nowFn });
    monoNow += 31_000;
    const expired = await pollDeviceCodeLogin("login_2", { client: mockClient2, nowFn });
    assert.equal(expired.state, DEVICE_LOGIN_STATES.EXPIRED);

    // Third flow: cancel
    const mockClient3 = {
      ...mockClient,
      async accountLoginStart() {
        return { loginId: "login_3", userCode: "IJKL-9012", verificationUrl: "https://auth.openai.com/codex/device", expiresInSec: 120 };
      },
    };
    await startDeviceCodeLogin({ client: mockClient3, nowFn });
    const cancelled = await cancelDeviceCodeLogin("login_3", { client: mockClient3 });
    assert.equal(cancelled.state, DEVICE_LOGIN_STATES.CANCELLED);
    assert.deepEqual(cancelledIds, ["login_3"]);

    // Policy blocked (-32600)
    const blocked = await startDeviceCodeLogin({
      client: { async accountLoginStart() { throw Object.assign(new Error("Blocked by workspace policy"), { code: -32600 }); } },
    });
    assert.equal(blocked.state, DEVICE_LOGIN_STATES.POLICY_BLOCKED);
  });

  it("persists API key credentials at 0600 and discovers session files accurately", () => {
    const codexHome = mkTmp("codex-home-");
    assert.equal(hasCodexSessionFiles([codexHome]), false);

    const saved = saveCodexApiCredentials({
      codexHome,
      apiKey: "sk-proj-testkey1234567890abcdef123456",
      providerId: "relay_one",
      baseUrl: "https://relay.example.com/v1",
    });
    assert.equal(saved.ok, true);
    assert.equal(saved.redactedKey, "[REDACTED:OPENAI_KEY]");
    const st = fs.statSync(saved.file);
    assert.equal(st.mode & 0o777, 0o600);

    const loaded = loadCodexApiCredentials({ codexHome });
    assert.equal(loaded.providerId, "relay_one");
    assert.equal(loaded.apiKey, "sk-proj-testkey1234567890abcdef123456");

    const files = listCodexCredentialFiles([codexHome]);
    assert.ok(files.includes(saved.file));
    // C2-05：仅存在 api-providers.json 时不计作 ChatGPT OAuth 会话文件
    assert.equal(hasCodexApiCredentials({ codexHome }), true);
    assert.equal(hasCodexSessionFiles([codexHome]), false);

    const removed = clearCodexCredentials({ codexHome });
    assert.ok(removed.includes(saved.file));
    assert.equal(hasCodexApiCredentials({ codexHome }), false);
    assert.equal(hasCodexSessionFiles([codexHome]), false);
  });
});
