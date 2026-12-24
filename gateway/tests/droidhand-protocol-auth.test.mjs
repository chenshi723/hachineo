// SPDX-License-Identifier: Apache-2.0
// S3 / F11：DroidHand 三端受保护宿主表单一真源、Protocol v3 握手/能力协商、逐范围单次授权与即时撤销、显式结果状态回归测试
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import readline from "node:readline";
import { spawn, spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import * as deviceMod from "../gw/device.mjs";
import * as deviceOpsMod from "../gw/device-ops.mjs";
import * as dhPrivacyMod from "../../tools/droidhand/mcp/privacy.mjs";
import { BridgeClient } from "../../tools/droidhand/mcp/bridge.mjs";
import { createToolHandlers } from "../../tools/droidhand/mcp/handlers.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(HERE, "..", "..");
const CONTRACT_PATH = path.join(ROOT, "tools/droidhand/tests/contracts/protocol-v3.json");
const PROTECTED_JAVA_PATH = path.join(ROOT, "tools/droidhand/app/src/main/java/com/local/droidhand/ProtectedPackages.java");
const MANAGE_JAVA_PATH = path.join(ROOT, "tools/droidhand/app/src/main/java/com/local/droidhand/ManageRoutes.java");
const SAFETY_JAVA_PATH = path.join(ROOT, "tools/droidhand/app/src/main/java/com/local/droidhand/SafetyPolicy.java");
const A11Y_DH_JAVA_PATH = path.join(ROOT, "tools/droidhand/app/src/main/java/com/local/droidhand/DroidAccessibilityService.java");
const BRIDGE_SVC_JAVA_PATH = path.join(ROOT, "tools/droidhand/app/src/main/java/com/local/droidhand/HttpBridgeService.java");
const APP_ROUTES_JAVA_PATH = path.join(ROOT, "tools/droidhand/app/src/main/java/com/local/droidhand/AppRoutes.java");
const HOST_A11Y_PATH = path.join(ROOT, "android/java/ha/chi/neo/A11y.java");
const HOST_A11Y_PROTECT_PATH = path.join(ROOT, "android/java/ha/chi/neo/A11yProtect.java");
const HOST_DEVTOOLS_PATH = path.join(ROOT, "android/java/ha/chi/neo/DeviceTools.java");
const GRADLE_PATH = path.join(ROOT, "tools/droidhand/app/build.gradle");
const BUILD_APK_PATH = path.join(ROOT, "tools/droidhand/build-apk.sh");
const WORKFLOW_PATH = path.join(ROOT, ".github/workflows/droidhand.yml");

function readUtf8(p) {
  return fs.readFileSync(p, "utf8");
}

function extractJavaSet(src, fieldName) {
  const re = new RegExp(`\\b${fieldName}\\b\\s*=[\\s\\S]*?Arrays\\.asList\\(([\\s\\S]*?)\\)\\s*\\)`, "m");
  const m = src.match(re);
  assert.ok(m, `找不到 Java Set 字段 ${fieldName}`);
  const cleaned = m[1].replace(/\/\*[\s\S]*?\*\//g, "").replace(/\/\/[^\n]*/g, "");
  return new Set([...cleaned.matchAll(/"([^"]+)"/g)].map((x) => x[1]));
}

test("1. 三端 + 宿主受保护包与宿主包列表严格由 protocol-v3.json 单一真源对齐", () => {
  const contract = JSON.parse(readUtf8(CONTRACT_PATH));
  assert.ok(contract.security && typeof contract.security === "object", "protocol-v3.json 缺少 security 单一真源段");
  const sec = contract.security;
  const canonicalProtected = new Set(sec.protected_packages);
  const canonicalHosts = new Set(sec.host_packages);
  const canonicalCompanions = new Set(sec.companion_host_packages);
  const canonicalSystemBlocked = new Set(sec.system_blocked_packages);

  assert.equal(sec.keepass2android_prefix, "keepass2android.");
  assert.equal(sec.protect_current_caller, true);
  assert.equal(sec.unowned_capability_default, "disabled");
  for (const host of ["ha.chi.neo", "ha.chi.codnexture", "ha.chi.mia", "cc.codroid", "cc.fork.v4"]) {
    assert.ok(canonicalHosts.has(host), `host_packages 必须覆盖 ${host}`);
  }
  assert.deepEqual([...canonicalCompanions].sort(), ["ha.chi.codnexture", "ha.chi.neo"]);

  // Java 8 DroidHand ProtectedPackages.java
  const ppSrc = readUtf8(PROTECTED_JAVA_PATH);
  assert.deepEqual(extractJavaSet(ppSrc, "PROTECTED_PACKAGES"), canonicalProtected);
  assert.deepEqual(extractJavaSet(ppSrc, "HOST_PACKAGES"), canonicalHosts);
  assert.deepEqual(extractJavaSet(ppSrc, "SYSTEM_BLOCKED_PACKAGES"), canonicalSystemBlocked);

  // Node MCP mcp/privacy.mjs
  assert.deepEqual(dhPrivacyMod.PROTECTED_PACKAGES, canonicalProtected);
  assert.deepEqual(dhPrivacyMod.HOST_PACKAGES, canonicalHosts);
  assert.deepEqual(dhPrivacyMod.COMPANION_HOST_PACKAGES, canonicalCompanions);
  assert.deepEqual(dhPrivacyMod.SYSTEM_BLOCKED_PACKAGES, canonicalSystemBlocked);
  assert.equal(dhPrivacyMod.isProtectedOrBlocked("com.custom.caller", "com.custom.caller"), true);

  // Host Android A11yProtect.java & A11y.java
  const a11yProtectSrc = readUtf8(HOST_A11Y_PROTECT_PATH);
  assert.deepEqual(extractJavaSet(a11yProtectSrc, "SENSITIVE_APP_PACKAGES"), canonicalProtected);
  const hostA11ySrc = readUtf8(HOST_A11Y_PATH);
  assert.match(hostA11ySrc, /isProtectedHostOrAutomationPackage/, "宿主 A11y.java 必须保护历史宿主与当前调用方");
  for (const legacyHost of ["ha.chi.mia", "cc.codroid", "cc.fork.v4"]) {
    assert.ok(hostA11ySrc.includes(`"${legacyHost}"`), `宿主 A11y.java 缺少历史宿主保护：${legacyHost}`);
  }
  assert.match(hostA11ySrc, /getPackageName\(\)/, "宿主 A11y.java 必须保护当前调用方自身包名");

  // Host Gateway L0 device.mjs
  assert.ok(deviceMod.DEVICE_PROTECTED_PACKAGES instanceof Set, "gateway/gw/device.mjs 缺少 DEVICE_PROTECTED_PACKAGES");
  assert.deepEqual(deviceMod.DEVICE_PROTECTED_PACKAGES, canonicalProtected);
  assert.deepEqual(deviceMod.DEVICE_HOST_PACKAGES, canonicalHosts);
  assert.deepEqual(deviceMod.DEVICE_SYSTEM_BLOCKED_PACKAGES, canonicalSystemBlocked);
  assert.equal(deviceMod.isProtectedDevicePackage("ha.chi.neo"), true);
  assert.equal(deviceMod.isProtectedDevicePackage("ha.chi.codnexture"), true);
  assert.equal(deviceMod.isProtectedDevicePackage("ha.chi.mia"), true);
  assert.equal(deviceMod.isProtectedDevicePackage("cc.codroid"), true);
  assert.equal(deviceMod.isProtectedDevicePackage("cc.fork.v4"), true);
  assert.equal(deviceMod.isProtectedDevicePackage("keepass2android.keepass2android"), true);
  assert.equal(deviceMod.isProtectedDevicePackage("com.acme.current.caller", { currentCallerPkg: "com.acme.current.caller" }), true);
  assert.equal(deviceMod.isProtectedDevicePackage("com.example.normal", { currentCallerPkg: "com.acme.current.caller" }), false);
});

test("2. F11 握手与能力协商：新旧客户端组合、未知/无归属能力默认关闭、坏向量在三端一致拒收", () => {
  assert.equal(typeof deviceMod.negotiateDeviceHandshake, "function", "device.mjs 缺少 negotiateDeviceHandshake");
  assert.equal(typeof deviceOpsMod.negotiateDeviceHandshake, "function", "device-ops.mjs 应透出 negotiateDeviceHandshake");
  assert.equal(typeof dhPrivacyMod.negotiateBridgeHandshake, "function", "mcp/privacy.mjs 缺少 negotiateBridgeHandshake");

  const serverState = {
    protocolVersion: 3,
    buildId: "hachineo-gateway-device-p3",
    features: {
      screen_read: true,
      screenshot: true,
      screen_tap: true,
      screen_swipe: false,
      clipboard_read: true,
      unowned_magic: true, // 即使服务端误宣称，无明确归属的能力也必须默认不可用
    },
  };

  // 2a. 新客户端 + 新服务端：仅开启双方共同证明且有明确归属的能力
  const modern = deviceMod.negotiateDeviceHandshake(
    {
      protocolVersion: 3,
      buildId: "client-3.0",
      features: {
        screen_read: true,
        screenshot: false,
        screen_tap: true,
        screen_swipe: true,
        clipboard_read: true,
        unowned_magic: true,
        unknown_future_cap: true,
      },
    },
    serverState,
  );
  assert.equal(modern.ok, true);
  assert.equal(modern.protocolVersion, 3);
  assert.equal(modern.buildId, "hachineo-gateway-device-p3");
  assert.equal(modern.legacyClient, false);
  assert.equal(modern.features.screen_read, true);
  assert.equal(modern.features.screen_tap, true);
  assert.equal(modern.features.clipboard_read, true);
  assert.equal(modern.features.screenshot, false, "客户端未声明 screenshot，不得开启");
  assert.equal(modern.features.screen_swipe, false, "服务端未就绪 screen_swipe，不得开启");
  assert.equal(modern.features.unowned_magic, undefined, "无明确归属能力不得出现在协商结果中");
  assert.equal(modern.features.unknown_future_cap, undefined, "未知能力默认不可用");

  // 2b. 旧客户端（protocolVersion=2 或缺少 features）：仅开启双方已证明的保守交集，不得静默开放高危/联合能力
  const legacy = deviceMod.negotiateDeviceHandshake(
    { protocolVersion: 2, buildId: "legacy-client-2" },
    {
      protocolVersion: 3,
      buildId: "hachineo-gateway-device-p3",
      features: {
        device_status: true,
        screen_read: true,
        screen_tap: true,
        joint_action: true,
        vscreen: true,
      },
    },
  );
  assert.equal(legacy.ok, true);
  assert.equal(legacy.legacyClient, true);
  assert.equal(legacy.protocolVersion, 2);
  assert.equal(legacy.features.device_status, true);
  assert.equal(legacy.features.joint_action, false, "旧客户端未证明支持联合动作，必须默认关闭");
  assert.equal(legacy.features.vscreen, false, "旧客户端未证明支持虚拟屏，必须默认关闭");

  // 2c. 损坏 / 缺字段 / 未知未来版本向量：Node gateway、DroidHand MCP、Python CLI 全部一致拒收
  const badVectors = [
    null,
    {},
    { protocolVersion: 99, buildId: "future", features: {} },
    { protocolVersion: "3", buildId: "bad-type", features: {} },
    { protocolVersion: 3, buildId: "", features: "corrupt" },
  ];
  for (const vec of badVectors) {
    const gwRes = deviceMod.negotiateDeviceHandshake(vec, serverState);
    assert.equal(gwRes.ok, false, `gateway 应拒绝坏握手向量: ${JSON.stringify(vec)}`);
    assert.equal(gwRes.status, "unsupported");

    const mcpRes = dhPrivacyMod.negotiateBridgeHandshake(vec);
    assert.equal(mcpRes.ok, false, `MCP 应拒绝坏握手向量: ${JSON.stringify(vec)}`);
    assert.equal(mcpRes.status, "unsupported");
  }

  // Python 侧同一坏向量也必须拒绝
  const pyProbe = spawnSync(
    "python3",
    [
      "-B",
      "-c",
      [
        "import json, sys",
        `sys.path.insert(0, ${JSON.stringify(path.join(ROOT, "tools/droidhand"))})`,
        "from droidhand_lib.client import negotiate_bridge_handshake",
        `vecs = json.loads(${JSON.stringify(JSON.stringify(badVectors))})`,
        "out = [negotiate_bridge_handshake(v) for v in vecs]",
        "print(json.dumps(out))",
      ].join("; "),
    ],
    { encoding: "utf8", timeout: 10000 },
  );
  assert.equal(pyProbe.status, 0, pyProbe.stderr || pyProbe.stdout);
  const pyResults = JSON.parse(pyProbe.stdout);
  for (const r of pyResults) {
    assert.equal(r.ok, false);
    assert.equal(r.status, "unsupported");
  }
});

test("3. F11 逐范围单次确认、拒绝、迟到回包、同 ID 重连、切后台/降权/退出/断连/停用即时撤销", () => {
  assert.equal(typeof deviceMod.createDeviceAuthCoordinator, "function", "device.mjs 缺少 createDeviceAuthCoordinator");

  let clock = 1000;
  const coord = deviceMod.createDeviceAuthCoordinator({ now: () => clock, leaseTtlMs: 30_000 });

  // 3a. 未知/无归属范围默认拒绝（unsupported）
  const unknownReq = coord.requestConfirmation({ requestId: "req-unk", scope: "root_shell", connectionId: "conn-1" });
  assert.equal(unknownReq.ok, false);
  assert.equal(unknownReq.status, "unsupported");

  // 3b. 单次同意绝不延展为会话授权，也绝不跨范围复用（screen_read 不能用于 screenshot / screen_tap / joint_action）
  const req1 = coord.requestConfirmation({ requestId: "req-1", scope: "screen_read", connectionId: "conn-1" });
  assert.equal(req1.ok, true);
  assert.equal(req1.status, "waiting_user");
  const okApprove = coord.resolveConfirmation({ requestId: "req-1", approved: true, connectionId: "conn-1", epoch: req1.epoch });
  assert.equal(okApprove.ok, true);

  // 跨范围消费必须失败
  for (const otherScope of ["screenshot", "screen_tap", "screen_swipe", "screen_input", "clipboard_read", "joint_action"]) {
    const cross = coord.consumeScopeLease({ requestId: "req-1", scope: otherScope, connectionId: "conn-1" });
    assert.equal(cross.ok, false, `screen_read 授权不得越权用于 ${otherScope}`);
    assert.equal(cross.status, "cancelled");
  }

  // 同范围第一次消费成功
  const firstUse = coord.consumeScopeLease({ requestId: "req-1", scope: "screen_read", connectionId: "conn-1" });
  assert.equal(firstUse.ok, true);
  assert.equal(firstUse.status, "succeeded");

  // 第二次复用同一授权必须失败（一次同意绝不延展为会话授权）
  const secondUse = coord.consumeScopeLease({ requestId: "req-1", scope: "screen_read", connectionId: "conn-1" });
  assert.equal(secondUse.ok, false, "单次同意不得延展为会话授权");
  assert.equal(secondUse.status, "cancelled");

  // 3c. 拒绝后立即终结且不可事后翻盘
  const reqDeny = coord.requestConfirmation({ requestId: "req-deny", scope: "screen_tap", connectionId: "conn-1" });
  assert.equal(reqDeny.ok, true);
  const denied = coord.resolveConfirmation({ requestId: "req-deny", approved: false, connectionId: "conn-1", epoch: reqDeny.epoch });
  assert.equal(denied.ok, false);
  assert.equal(denied.status, "cancelled");
  const lateFlip = coord.resolveConfirmation({ requestId: "req-deny", approved: true, connectionId: "conn-1", epoch: reqDeny.epoch });
  assert.equal(lateFlip.ok, false);
  assert.equal(lateFlip.status, "cancelled");

  // 3d. 切后台 / 降权 / 退出 / 服务断开 / 用户停用 / 急停：立即撤销待确认与已签发租约，旧回包迟到拒收，重连绝不恢复旧许可
  const revokeEvents = ["background", "downgrade", "exit", "service_disconnect", "user_disable", "kill_switch"];
  for (let i = 0; i < revokeEvents.length; i++) {
    const ev = revokeEvents[i];
    const conn = `conn-ev-${i}`;
    coord.reconnect(conn);
    const pendingId = `req-pending-${ev}`;
    const grantedId = `req-granted-${ev}`;
    const p = coord.requestConfirmation({ requestId: pendingId, scope: "screen_input", connectionId: conn });
    const g = coord.requestConfirmation({ requestId: grantedId, scope: "clipboard_write", connectionId: conn });
    assert.equal(coord.resolveConfirmation({ requestId: grantedId, approved: true, connectionId: conn, epoch: g.epoch }).ok, true);

    const rev = coord.revoke(ev);
    assert.equal(rev.revoked, true);
    assert.equal(rev.reason, ev);

    // 迟到的旧同意回包必须被拒收
    const lateApprove = coord.resolveConfirmation({ requestId: pendingId, approved: true, connectionId: conn, epoch: p.epoch });
    assert.equal(lateApprove.ok, false, `${ev} 后旧请求迟到同意必须拒收`);
    assert.equal(lateApprove.status, "cancelled");

    // 重连（哪怕复用了同一 connectionId）绝不恢复旧租约
    coord.reconnect(conn);
    const afterReconnect = coord.consumeScopeLease({ requestId: grantedId, scope: "clipboard_write", connectionId: conn });
    assert.equal(afterReconnect.ok, false, `${ev} 后重连绝不可恢复旧许可`);
    assert.equal(afterReconnect.status, "cancelled");

    // 同 ID 重连提交新请求必须被拒收
    const sameIdRetry = coord.requestConfirmation({ requestId: grantedId, scope: "clipboard_write", connectionId: conn });
    assert.equal(sameIdRetry.ok, false, `同 ID (${grantedId}) 重连必须被拒收`);
    assert.equal(sameIdRetry.error, "duplicate_request_id");
    assert.equal(sameIdRetry.status, "cancelled");
  }

  // 3e. 超时失效（timed_out）与迟到回包
  coord.reconnect("conn-timeout");
  const reqTo = coord.requestConfirmation({ requestId: "req-timeout", scope: "joint_action", connectionId: "conn-timeout" });
  clock += 31_000;
  const lateTo = coord.resolveConfirmation({ requestId: "req-timeout", approved: true, connectionId: "conn-timeout", epoch: reqTo.epoch });
  assert.equal(lateTo.ok, false);
  assert.equal(lateTo.status, "timed_out");
});

test("4. F11 显式状态区分：预填与通知绝不能标作执行成功（submitted / prefilled / waiting_user / succeeded / cancelled / timed_out / unsupported）", () => {
  assert.equal(typeof deviceMod.classifyDeviceOutcome, "function", "device.mjs 缺少 classifyDeviceOutcome");
  assert.deepEqual(
    deviceMod.DEVICE_OUTCOME_STATUSES,
    ["submitted", "prefilled", "waiting_user", "succeeded", "cancelled", "timed_out", "unsupported"],
  );

  // 4a. 拨号、短信、邮件、日历、分享等「打开并预填」：绝不能当成 succeeded
  for (const act of ["open", "dial", "sms", "email", "calendar_event", "share_file", "share_text", "intent_start", "intent_share"]) {
    const opened = deviceMod.classifyDeviceOutcome(act, { ok: true, shown: "opened" });
    assert.equal(opened.status, "prefilled", `${act} 打开预填必须是 prefilled 而非 succeeded`);
    assert.equal(opened.executed, false);

    const notified = deviceMod.classifyDeviceOutcome(act, { ok: true, shown: "notification" });
    assert.equal(notified.status, "waiting_user", `${act} 后台通知必须标为 waiting_user`);
    assert.equal(notified.executed, false);
  }

  // 4b. 其他全部显式状态
  assert.deepEqual(deviceMod.classifyDeviceOutcome("screen_tap", { ok: false, error: "confirmation_required" }), {
    status: "waiting_user", executed: false,
  });
  assert.deepEqual(deviceMod.classifyDeviceOutcome("screen_tap", { ok: false, error: "dry_run_preview", dry_run: true }), {
    status: "waiting_user", executed: false,
  });
  assert.deepEqual(deviceMod.classifyDeviceOutcome("app_launch", { ok: true, submitted: true }), {
    status: "submitted", executed: false,
  });
  assert.deepEqual(deviceMod.classifyDeviceOutcome("screen_tap", { ok: true, via: "gesture" }), {
    status: "succeeded", executed: true,
  });
  assert.deepEqual(deviceMod.classifyDeviceOutcome("screen_tap", { ok: false, error: "cancelled" }), {
    status: "cancelled", executed: false,
  });
  assert.deepEqual(deviceMod.classifyDeviceOutcome("screen_wait", { ok: false, error: "request_timeout" }), {
    status: "timed_out", executed: false,
  });
  assert.deepEqual(deviceMod.classifyDeviceOutcome("unknown_cap", { ok: false, state: "unsupported" }), {
    status: "unsupported", executed: false,
  });

  // 4c. 宿主 DeviceTools.java 源码合同：launch 前台返回 prefilled + executed=false，后台通知返回 waiting_user + executed=false
  const dtSrc = readUtf8(HOST_DEVTOOLS_PATH);
  assert.match(dtSrc, /STATUS_PREFILLED\s*=\s*"prefilled"/, "DeviceTools.java 缺少 STATUS_PREFILLED");
  assert.match(dtSrc, /STATUS_WAITING_USER\s*=\s*"waiting_user"/, "DeviceTools.java 缺少 STATUS_WAITING_USER");
  assert.match(dtSrc, /"executed",\s*false/, "DeviceTools.java 打开预填/通知必须显式标注 executed=false");
  assert.match(dtSrc, /revokeAllLeases\(/, "DeviceTools.java 缺少租约即时撤销逻辑");
});

test("5. DroidHand Java 桥握手、即时撤销、单调版本升级与 CI 实编合同", () => {
  // 5a. ManageRoutes.health() 输出 protocolVersion, buildId, features
  const manageSrc = readUtf8(MANAGE_JAVA_PATH);
  assert.match(manageSrc, /"protocolVersion"/, "ManageRoutes.health 缺少 protocolVersion");
  assert.match(manageSrc, /"buildId"/, "ManageRoutes.health 缺少 buildId");
  assert.match(manageSrc, /"features"/, "ManageRoutes.health 缺少 features");

  // 5b. SafetyPolicy / DroidAccessibilityService / HttpBridgeService 在急停与断连/销毁时立即撤销待确认令牌
  const safetySrc = readUtf8(SAFETY_JAVA_PATH);
  assert.match(safetySrc, /revokeAllConfirmTokens\(/, "SafetyPolicy 必须支持立即撤销所有确认令牌");
  assert.match(readUtf8(A11Y_DH_JAVA_PATH), /SafetyPolicy\.revokeAllConfirmTokens\(/, "DroidAccessibilityService 断连/销毁必须立即撤销确认令牌");
  assert.match(readUtf8(BRIDGE_SVC_JAVA_PATH), /SafetyPolicy\.revokeAllConfirmTokens\(/, "HttpBridgeService 销毁必须立即撤销确认令牌");

  // 5c. AppRoutes.intentStart / intentShare 标记 prefilled + executed=false
  const appRoutesSrc = readUtf8(APP_ROUTES_JAVA_PATH);
  assert.match(appRoutesSrc, /"prefilled"/, "AppRoutes intentStart/intentShare 必须标注 prefilled");
  assert.match(appRoutesSrc, /"executed",\s*false/, "AppRoutes intentStart/intentShare 必须标注 executed=false");

  // 5d. APK versionCode 严格单调高于历史下游分发最高版本 10（1.3.2）
  const gradleSrc = readUtf8(GRADLE_PATH);
  const buildApkSrc = readUtf8(BUILD_APK_PATH);
  const gCode = Number((gradleSrc.match(/versionCode\s+(\d+)/) || [])[1] || 0);
  const sCode = Number((buildApkSrc.match(/VERSION_CODE="\$\{VERSION_CODE:-(\d+)\}"/) || [])[1] || 0);
  assert.ok(gCode > 10, `app/build.gradle versionCode (${gCode}) 必须严格高于下游已分发版本 10`);
  assert.equal(gCode, sCode, "app/build.gradle 与 build-apk.sh 的 versionCode 必须一致");

  // 5e. CI 工作流必须真实执行 javac --release 8 编译与辅助 APK 校验，不可仅以 dry-run 代替
  const wfSrc = readUtf8(WORKFLOW_PATH);
  assert.match(wfSrc, /javac\b[^\n]*--release\s+8/, "droidhand.yml 必须真实运行 javac --release 8");
  assert.match(wfSrc, /droidhand-protocol-auth\.test\.mjs/, "droidhand.yml 必须运行 droidhand-protocol-auth.test.mjs");
  assert.match(wfSrc, /DeviceTools\.java/, "droidhand.yml 触发路径必须包含 DeviceTools.java");
});

test("6. 端到端假 Priv 套接字回归：device-ops createDeviceBridgeSession 握手/能力关闭/单次租约/预填/撤销重连", async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "dh-e2e-priv-"));
  const sockPath = path.join(dir, "priv.sock");
  let serverEpoch = 1;
  const activeConns = new Map();
  const seenReqIds = new Set();
  const socketCalls = [];

  function privSend(req) {
    return new Promise((resolve) => {
      const s = net.connect({ path: sockPath }, () => s.write(JSON.stringify(req) + "\n"));
      let buf = "";
      s.on("data", (d) => { buf += d; });
      s.on("end", () => resolve(JSON.parse(buf)));
    });
  }

  const srv = net.createServer((c) => {
    let buf = "";
    c.on("data", (d) => {
      buf += d;
      if (!buf.includes("\n")) return;
      const req = JSON.parse(buf);
      socketCalls.push(req);
      if (req.op === "dev_status") {
        c.end(JSON.stringify({
          ok: true, on: true, protocol: 3, protocolVersion: 3, buildId: "host-v3", revocationEpoch: serverEpoch,
          features: { clipboard_write: true, open: true, screen_tap: true, joint_action: false, unowned_cap: true },
        }));
        return;
      }
      if (req.op === "dev_handshake") {
        const feats = {};
        for (const k of Object.keys(deviceMod.DEVICE_CAPABILITY_OWNERS)) {
          feats[k] = Boolean(req.features?.[k] && k !== "joint_action");
        }
        activeConns.set(req.connection_id, { epoch: serverEpoch, feats });
        c.end(JSON.stringify({ ok: true, protocolVersion: 3, buildId: "host-v3", connection_id: req.connection_id, revocation_epoch: serverEpoch, features: feats }));
        return;
      }
      if (req.op === "dev_revoke") {
        serverEpoch += 1;
        activeConns.clear();
        c.end(JSON.stringify({ ok: true, revocation_epoch: serverEpoch }));
        return;
      }
      if (req.op === "dev") {
        const sess = activeConns.get(req.connection_id);
        if (!sess || sess.epoch !== serverEpoch || (req.revocation_epoch && req.revocation_epoch !== serverEpoch)) {
          c.end(JSON.stringify({ ok: false, status: "cancelled", executed: false, error: "session_revoked" }));
          return;
        }
        if (seenReqIds.has(req.request_id)) {
          c.end(JSON.stringify({ ok: false, status: "cancelled", executed: false, error: "duplicate_request_id" }));
          return;
        }
        seenReqIds.add(req.request_id);
        if (req.tool === "open") {
          c.end(JSON.stringify({ ok: true, shown: "opened" }));
          return;
        }
        c.end(JSON.stringify({ ok: true, tool: req.tool }));
        return;
      }
      c.end(JSON.stringify({ ok: false, error: "unknown_op" }));
    });
  });

  await new Promise((r) => srv.listen(sockPath, r));
  try {
    const prompts = [];
    const sess = deviceOpsMod.createDeviceBridgeSession({
      transport: (req) => privSend(req),
      confirm: async (info) => { prompts.push(info.scope); return true; },
      connectionId: "gw-e2e-1",
    });

    const hs = await sess.handshake({
      protocolVersion: 3,
      buildId: "gw-client-3",
      features: { clipboard_write: true, open: true, screen_tap: true, joint_action: true, unowned_cap: true },
    });
    assert.equal(hs.ok, true);
    assert.equal(hs.features.joint_action, false, "服务端未启用 joint_action");
    assert.equal(hs.features.unowned_cap, undefined, "未知能力不得出现在协商结果");

    // 禁用能力在客户端先失败关闭，不触达套接字
    const beforeDisabled = socketCalls.length;
    const disRes = await sess.call("joint_action", {}, { requestId: "req-disabled-1" });
    assert.equal(disRes.status, "unsupported");
    assert.equal(disRes.executed, false);
    assert.equal(socketCalls.length, beforeDisabled);

    // 预填 open 返回 prefilled + executed=false
    const openRes = await sess.call("open", { kind: "url", url: "https://example.invalid" }, { requestId: "req-open-1" });
    assert.equal(openRes.status, "prefilled");
    assert.equal(openRes.executed, false);

    // 同 request_id 不可复用
    const replayRes = await sess.call("clipboard_write", { text: "x" }, { requestId: "req-open-1" });
    assert.equal(replayRes.ok, false);
    assert.equal(replayRes.error, "duplicate_request_id");

    // 切后台 / 急停即时撤销，重连后旧 request_id 仍被拒绝
    await sess.revoke("background");
    const afterRevoke = await sess.call("clipboard_write", { text: "y" }, { requestId: "req-after-rev" });
    assert.equal(afterRevoke.status, "cancelled");
    assert.equal(afterRevoke.error, "session_revoked");

    await sess.handshake({ protocolVersion: 3, buildId: "gw-client-3", features: { clipboard_write: true } });
    const replayAfterReconnect = await sess.call("clipboard_write", { text: "z" }, { requestId: "req-open-1" });
    assert.equal(replayAfterReconnect.error, "duplicate_request_id");
    assert.deepEqual(prompts, ["open"]);
  } finally {
    srv.close();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("7. 端到端真实 device-mcp.mjs 进程回归：v3 握手、禁用能力拦截、预填 executed=false 与服务端撤销", async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "dh-e2e-dmcp-"));
  const sockPath = path.join(dir, "priv.sock");
  const seen = [];
  let forceRevoke = false;
  const mcpPath = path.join(ROOT, "android/assets/bin/device-mcp.mjs");

  const srv = net.createServer((c) => {
    let buf = "";
    c.on("data", (d) => {
      buf += d;
      if (!buf.includes("\n")) return;
      const req = JSON.parse(buf);
      seen.push(req);
      if (req.op === "dev_status") {
        c.end(JSON.stringify({
          ok: true, on: true, protocol: 3, protocolVersion: 3, buildId: "host-v3", revocationEpoch: 4,
          a11y: { mode: "auto", screenshot: true },
          tools: [
            { name: "open", enabled: true },
            { name: "screen_tap", enabled: true, screen: true },
            { name: "screen_swipe", enabled: true, screen: true },
          ],
        }));
        return;
      }
      if (req.op === "dev_handshake") {
        c.end(JSON.stringify({
          ok: true, protocolVersion: 3, buildId: "host-v3",
          connection_id: req.connection_id, revocation_epoch: 4,
          features: { open: true, screen_tap: true, screen_swipe: false },
        }));
        return;
      }
      if (req.op === "dev") {
        if (forceRevoke) {
          c.end(JSON.stringify({ ok: false, status: "cancelled", executed: false, error: "session_revoked" }));
          return;
        }
        if (req.tool === "open") {
          c.end(JSON.stringify({ ok: true, shown: "opened", status: "prefilled", executed: false }));
          return;
        }
        c.end(JSON.stringify({ ok: true, status: "succeeded", executed: true, via: "action" }));
      }
    });
  });

  await new Promise((r) => srv.listen(sockPath, r));
  const p = spawn(process.execPath, [mcpPath], { env: { ...process.env, CCAPP_PRIV_SOCK: sockPath }, stdio: ["pipe", "pipe", "inherit"] });
  const rl = readline.createInterface({ input: p.stdout });
  const waiting = new Map();
  rl.on("line", (l) => { const m = JSON.parse(l); waiting.get(m.id)?.(m); });
  let rpcId = 0;
  const rpc = (method, params) => new Promise((res) => {
    const id = ++rpcId;
    waiting.set(id, res);
    p.stdin.write(JSON.stringify({ jsonrpc: "2.0", id, method, params }) + "\n");
  });

  try {
    await rpc("initialize", {});
    const listed = (await rpc("tools/list", {})).result.tools.map((t) => t.name);
    assert.deepEqual(listed.sort(), ["open", "screen_tap"], "握手关闭 screen_swipe 时 tools/list 不得暴露");

    const beforeDis = seen.length;
    const disCall = (await rpc("tools/call", { name: "screen_swipe", arguments: { x1: 1, y1: 1, x2: 2, y2: 2 } })).result;
    assert.equal(disCall.isError, true);
    assert.equal(JSON.parse(disCall.content[0].text).error, "capability_disabled");
    assert.equal(seen.length, beforeDis, "禁用能力不得发送给宿主");

    const openCall = (await rpc("tools/call", { name: "open", arguments: { kind: "url", url: "https://example.com" } })).result;
    const openJson = JSON.parse(openCall.content[0].text);
    assert.equal(openJson.status, "prefilled");
    assert.equal(openJson.executed, false);
    const openReq = seen.at(-1);
    assert.ok(openReq.connection_id && openReq.request_id && openReq.revocation_epoch === 4);

    forceRevoke = true;
    const revokedCall = (await rpc("tools/call", { name: "screen_tap", arguments: { x: 1, y: 2 } })).result;
    assert.equal(revokedCall.isError, true);
    assert.equal(JSON.parse(revokedCall.content[0].text).error, "session_revoked");

    const beforeAfterRev = seen.length;
    const blockedAfterRev = (await rpc("tools/call", { name: "open", arguments: { kind: "url", url: "https://example.com" } })).result;
    assert.equal(blockedAfterRev.isError, true);
    assert.equal(seen.length, beforeAfterRev, "会话撤销后本地应立即熔断，不再请求宿主");
  } finally {
    p.kill();
    srv.close();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("8. 端到端假 DroidHand HTTP 桥回归：MCP handlers/BridgeClient 与 Python Client 握手、权限拦截、预填与撤销重连", async () => {
  let epoch = 1;
  let killSwitch = false;
  const seenReqIds = new Set();
  const activeConns = new Map();
  const httpLog = [];

  const server = http.createServer((req, res) => {
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", () => {
      const urlObj = new URL(req.url, "http://127.0.0.1");
      const rawBody = Buffer.concat(chunks).toString("utf8");
      const body = rawBody ? JSON.parse(rawBody) : {};
      httpLog.push({ method: req.method, path: urlObj.pathname, body, query: Object.fromEntries(urlObj.searchParams) });
      const send = (code, obj) => {
        res.writeHead(code, { "Content-Type": "application/json" });
        res.end(JSON.stringify(obj));
      };
      if (urlObj.pathname === "/health") {
        return send(200, {
          ok: true, service: "droidhand", version: "1.3.3", protocol: 3, protocolVersion: 3,
          buildId: "droidhand-bridge-1.3.3-p3",
          features: { screen_read: true, screen_tap: true, intent_open: true, vscreen: false, unowned_x: true },
        });
      }
      if (urlObj.pathname === "/handshake") {
        const feats = {
          screen_read: Boolean(body.features?.screen_read),
          screenshot: Boolean(body.features?.screenshot),
          screen_tap: Boolean(body.features?.screen_tap),
          screen_swipe: Boolean(body.features?.screen_swipe),
          screen_input: Boolean(body.features?.screen_input),
          clipboard: Boolean(body.features?.clipboard),
          joint_action: Boolean(body.features?.joint_action),
          vscreen: false,
          ime: false,
          notifications: false,
          intent_open: Boolean(body.features?.intent_open),
          intent_share: Boolean(body.features?.intent_share),
        };
        const cid = body.connection_id || "srv-conn-1";
        activeConns.set(cid, { epoch, feats });
        return send(200, { ok: true, protocolVersion: 3, buildId: "droidhand-bridge-1.3.3-p3", connection_id: cid, revocation_epoch: epoch, features: feats });
      }
      if (urlObj.pathname === "/kill_switch") {
        if (req.method === "POST" && body.active === true) {
          killSwitch = true;
          epoch += 1;
          activeConns.clear();
        } else if (req.method === "POST" && body.active === false) {
          killSwitch = false;
        }
        return send(200, { ok: true, active: killSwitch, revocation_epoch: epoch });
      }
      const cid = body.connection_id || urlObj.searchParams.get("connection_id") || "";
      const rid = body.request_id || urlObj.searchParams.get("request_id") || "";
      const reqEp = Number(body.revocation_epoch || urlObj.searchParams.get("revocation_epoch") || 0);
      if (killSwitch) return send(423, { ok: false, error: "kill_switch_active", status: "cancelled", executed: false });
      const sess = activeConns.get(cid);
      if (!sess || sess.epoch !== epoch || (reqEp > 0 && reqEp !== epoch)) {
        return send(401, { ok: false, error: "session_revoked", status: "cancelled", executed: false });
      }
      if (rid && seenReqIds.has(rid)) {
        return send(409, { ok: false, error: "duplicate_request_id", status: "cancelled", executed: false });
      }
      if (rid) seenReqIds.add(rid);
      if (urlObj.pathname === "/intent/start") return send(200, { ok: true, status: "prefilled", executed: false });
      if (urlObj.pathname === "/screen/tap") return send(200, { ok: true, status: "succeeded", executed: true, tapped: true });
      return send(404, { ok: false, error: "not_found" });
    });
  });

  await new Promise((r) => server.listen(0, "127.0.0.1", r));
  const port = server.address().port;
  const bridge = new BridgeClient({ url: `http://127.0.0.1:${port}`, token: "e2e-tok" });
  const handlers = createToolHandlers({
    bridge,
    privacy: dhPrivacyMod.privacy,
    vscreen: { status: () => bridge.json("/vscreen/status", "GET") },
    memory: { formatHints: () => "", get: () => ({ ok: true }), record: () => ({ ok: true }) },
  });

  try {
    const hRes = await handlers.dh_manage({ op: "health" });
    assert.equal(hRes.isError, false);
    const hBody = JSON.parse(hRes.content[0].text);
    assert.equal(hBody.handshake.features.vscreen, false);
    assert.equal(hBody.handshake.features.unowned_x, undefined);

    const beforeVscreen = httpLog.length;
    const vsRes = await handlers.dh_manage({ op: "vscreen_status" });
    assert.equal(vsRes.isError, true);
    assert.equal(JSON.parse(vsRes.content[0].text).error, "capability_disabled");
    assert.equal(httpLog.length, beforeVscreen, "禁用能力不得发送 HTTP 请求");

    const openRes = await handlers.dh_act({ action: "open", uri: "https://example.com" });
    assert.equal(openRes.isError, false);
    const openJson = JSON.parse(openRes.content[0].text);
    assert.equal(openJson.status, "prefilled");
    assert.equal(openJson.executed, false);
    assert.ok(httpLog.at(-1).body.request_id && httpLog.at(-1).body.connection_id);

    // 急停后立即撤销本地与服务端租约
    await handlers.dh_manage({ op: "kill_switch", active: true });
    const beforeTap = httpLog.length;
    const tapAfterKs = await handlers.dh_act({ action: "tap", x: 10, y: 20 });
    assert.equal(tapAfterKs.isError, true);
    assert.equal(JSON.parse(tapAfterKs.content[0].text).error, "kill_switch");
    assert.equal(httpLog.length, beforeTap, "急停撤销后不得发送动作请求");

    // 解除急停后测试 Python Client 握手、能力禁用、旧 request_id 重放拒收与服务端撤销联动
    await handlers.dh_manage({ op: "kill_switch", active: false });
    const pyCode = [
      "import json, sys",
      `sys.path.insert(0, ${JSON.stringify(path.join(ROOT, "tools/droidhand"))})`,
      "from droidhand_lib.client import Client",
      `c = Client('http://127.0.0.1:${port}', 'e2e-tok')`,
      "hs = c.handshake()",
      "assert hs['ok'] and hs['features']['vscreen'] is False",
      "dis = c.json('/vscreen/status')",
      "assert dis['error'] == 'capability_disabled' and dis['executed'] is False",
      "ok1 = c.json('/screen/tap', 'POST', {'x': 1, 'y': 2, 'request_id': 'py-fixed-1'})",
      "assert ok1['ok'] and ok1['executed'] is True",
      "dup = c.json('/screen/tap', 'POST', {'x': 1, 'y': 2, 'request_id': 'py-fixed-1'})",
      "assert dup['error'] == 'duplicate_request_id'",
      "c.close()",
      "after_close = c.json('/screen/tap', 'POST', {'x': 1, 'y': 2})",
      "assert after_close['error'] in ('closed', 'session_revoked')",
      "print('PY_CLIENT_E2E_OK')",
    ].join("\n");
    const pyCheck = await new Promise((resolve) => {
      const child = spawn("python3", ["-B", "-c", pyCode], { stdio: ["ignore", "pipe", "pipe"] });
      let stdout = "", stderr = "";
      child.stdout.on("data", (d) => { stdout += d; });
      child.stderr.on("data", (d) => { stderr += d; });
      child.on("close", (status) => resolve({ status, stdout, stderr }));
    });
    assert.equal(pyCheck.status, 0, pyCheck.stdout + pyCheck.stderr);
    assert.match(pyCheck.stdout, /PY_CLIENT_E2E_OK/);
  } finally {
    bridge.close();
    server.close();
  }
});

test("9. claude.mjs 降权（setSafeMode(true) / setNoGuardBypass(false)）向宿主发送 dev_revoke(downgrade)", async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "dh-claude-rev-"));
  const sockPath = path.join(dir, "priv.sock");
  const received = [];
  const srv = net.createServer((c) => {
    let buf = "";
    c.on("data", (d) => { buf += d; });
    c.on("end", () => {
      for (const line of buf.split("\n").filter(Boolean)) received.push(JSON.parse(line));
    });
  });
  await new Promise((r) => srv.listen(sockPath, r));
  const prevSock = process.env.CCAPP_PRIV_SOCK;
  process.env.CCAPP_PRIV_SOCK = sockPath;
  const { setNoGuardBypass, routeClaude, safeMode, noGuardBypass } = await import("../gw/claude.mjs");
  const { Readable } = await import("node:stream");
  const wasSafeMode = safeMode();
  const wasNoGuard = noGuardBypass();
  const postSafeMode = async (on) => {
    const req = Readable.from([Buffer.from(JSON.stringify({ on }))]);
    req.method = "POST";
    const res = { writeHead() {}, end() {}, setHeader() {} };
    await routeClaude(req, res, new URL("http://127.0.0.1/api/safe-mode"), "/api/safe-mode");
  };
  try {
    // 1) 关闭 noGuard（降权）触发 dev_revoke
    setNoGuardBypass(false);
    await new Promise((r) => setTimeout(r, 40));
    assert.ok(received.some((m) => m.op === "dev_revoke" && m.reason === "downgrade"), `setNoGuardBypass(false) must emit dev_revoke: ${JSON.stringify(received)}`);

    // 2) 开启 safeMode（降权）同样触发 dev_revoke
    received.length = 0;
    await postSafeMode(true);
    await new Promise((r) => setTimeout(r, 40));
    assert.ok(received.some((m) => m.op === "dev_revoke" && m.reason === "downgrade"), `setSafeMode(true) must emit dev_revoke: ${JSON.stringify(received)}`);
  } finally {
    if (prevSock === undefined) delete process.env.CCAPP_PRIV_SOCK;
    else process.env.CCAPP_PRIV_SOCK = prevSock;
    try {
      await postSafeMode(wasSafeMode);
      if (wasNoGuard && !wasSafeMode) setNoGuardBypass(true);
    } finally {
      srv.close();
      fs.rmSync(dir, { recursive: true, force: true });
    }
  }
});

test("10. device-mcp.mjs 初始化阶段 dev_status 失败时不锁定 handshakeDone，后续 tools/call 自动重试握手", async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "dh-dmcp-retry-"));
  const sockPath = path.join(dir, "priv.sock");
  const mcpPath = path.join(ROOT, "android/assets/bin/device-mcp.mjs");
  const seen = [];
  let srv = null;

  const p = spawn(process.execPath, [mcpPath], { env: { ...process.env, CCAPP_PRIV_SOCK: sockPath }, stdio: ["pipe", "pipe", "inherit"] });
  const rl = readline.createInterface({ input: p.stdout });
  const waiting = new Map();
  rl.on("line", (l) => { const m = JSON.parse(l); waiting.get(m.id)?.(m); });
  let rpcId = 0;
  const rpc = (method, params) => new Promise((res) => {
    const id = ++rpcId;
    waiting.set(id, res);
    p.stdin.write(JSON.stringify({ jsonrpc: "2.0", id, method, params }) + "\n");
  });

  try {
    // 1) initialize 时套接字尚未就绪（ENOENT），dev_status 失败
    await rpc("initialize", {});

    // 2) 稍后宿主套接字启动，tools/call 必须自动重试 ensureHandshake() 并强制执行协商能力表
    srv = net.createServer((c) => {
      let buf = "";
      c.on("data", (d) => {
        buf += d;
        if (!buf.includes("\n")) return;
        const req = JSON.parse(buf);
        seen.push(req);
        if (req.op === "dev_status") {
          c.end(JSON.stringify({ ok: true, on: true, protocol: 3, protocolVersion: 3, buildId: "host-v3", revocationEpoch: 7 }));
        } else if (req.op === "dev_handshake") {
          c.end(JSON.stringify({
            ok: true, protocolVersion: 3, buildId: "host-v3",
            connection_id: req.connection_id, revocation_epoch: 7,
            features: { screen_tap: true, screen_swipe: false },
          }));
        } else if (req.op === "dev") {
          c.end(JSON.stringify({ ok: true, status: "succeeded", executed: true }));
        }
      });
    });
    await new Promise((r) => srv.listen(sockPath, r));

    const blocked = (await rpc("tools/call", { name: "screen_swipe", arguments: { x1: 1, y1: 1, x2: 2, y2: 2 } })).result;
    assert.equal(blocked.isError, true);
    assert.equal(JSON.parse(blocked.content[0].text).error, "capability_disabled");
    assert.ok(seen.some((r) => r.op === "dev_handshake"), "tools/call 必须重试握手");

    const okTap = (await rpc("tools/call", { name: "screen_tap", arguments: { x: 1, y: 2 } })).result;
    assert.equal(okTap.isError, undefined);
    const tapReq = seen.at(-1);
    assert.equal(tapReq.op, "dev");
    assert.equal(tapReq.revocation_epoch, 7);
    assert.ok(tapReq.connection_id && tapReq.request_id);
  } finally {
    p.kill();
    srv?.close();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
