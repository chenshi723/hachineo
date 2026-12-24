// R-96：宿主命令分派契约回归测试
// 1) devside.mjs 显式开放集合（4 GET + 23 POST = 27）严格 ⊆ Priv.java 42 个 case；
// 2) 真实调用 routeDevside 核验方法约束、参数校验与 15 个未开放内部操作一律 404（绝不自动开放多余操作）；
// 3) 核验 Priv.java 类内拆分 handleUpdate / handleNotification 只返回 JSON，不触碰套接字/审计/鉴权；
// 4) 核验单次 JSON、交互流（exec）与文件描述符交付（usb_open）三种完成协议分离且各自独立提交；
// 5) 核验 device-mcp.mjs 13 工具与 DeviceTools.java 声明一致。
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { Readable } from "node:stream";
import { fileURLToPath } from "node:url";
import { routeDevside } from "../gw/devside.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "../..");

function stripCommentsPreserveStrings(src) {
  let out = "";
  for (let i = 0; i < src.length; ) {
    const c = src[i], d = src[i + 1];
    if (c === "/" && d === "/") {
      while (i < src.length && src[i] !== "\n") { out += " "; i++; }
      continue;
    }
    if (c === "/" && d === "*") {
      out += "  "; i += 2;
      while (i < src.length && !(src[i] === "*" && src[i + 1] === "/")) {
        out += src[i] === "\n" ? "\n" : " ";
        i++;
      }
      if (i < src.length) { out += "  "; i += 2; }
      continue;
    }
    if (c === '"' || c === "'") {
      const q = c;
      out += q; i++;
      while (i < src.length && src[i] !== q) {
        if (src[i] === "\\") { out += src[i] + (src[i + 1] || ""); i += 2; continue; }
        out += src[i++];
      }
      if (i < src.length) out += src[i++];
      continue;
    }
    out += src[i++];
  }
  return out;
}

function extractBraceBlock(code, openBraceIdx) {
  assert.ok(openBraceIdx >= 0 && code[openBraceIdx] === "{", "expected opening brace");
  let depth = 0;
  for (let i = openBraceIdx; i < code.length; i++) {
    const c = code[i];
    if (c === '"' || c === "'") {
      const q = c; i++;
      while (i < code.length && code[i] !== q) {
        if (code[i] === "\\") i += 2;
        else i++;
      }
      continue;
    }
    if (c === "{") depth++;
    else if (c === "}") {
      depth--;
      if (depth === 0) return code.slice(openBraceIdx, i + 1);
    }
  }
  throw new Error("unterminated brace block");
}

function extractMethodBody(javaCode, signatureRe) {
  const m = signatureRe.exec(javaCode);
  assert.ok(m, `method not found: ${signatureRe}`);
  const braceIdx = javaCode.indexOf("{", m.index + m[0].length - 1);
  return extractBraceBlock(javaCode, braceIdx);
}

/** 从 switch(op) { ... } 顶层提取全部字符串 case 标签（支持单标签与 Java 17 逗号多标签）。 */
function extractSwitchCaseStrings(methodBody) {
  const swIdx = methodBody.indexOf("switch (op)");
  assert.ok(swIdx >= 0, "switch (op) not found");
  const swBlock = extractBraceBlock(methodBody, methodBody.indexOf("{", swIdx));
  const cases = [];
  let depth = 0;
  for (let i = 0; i < swBlock.length; i++) {
    const c = swBlock[i];
    if (c === '"' || c === "'") {
      const q = c; i++;
      while (i < swBlock.length && swBlock[i] !== q) {
        if (swBlock[i] === "\\") i += 2;
        else i++;
      }
      continue;
    }
    if (c === "{") { depth++; continue; }
    if (c === "}") { depth--; continue; }
    if (depth === 1 && swBlock.startsWith("case", i) && !/[A-Za-z0-9_$]/.test(swBlock[i - 1] || "") && /\s/.test(swBlock[i + 4] || "")) {
      let j = i + 4;
      while (j < swBlock.length && swBlock[j] !== ":") {
        if (swBlock[j] === '"') {
          let k = j + 1, s = "";
          while (k < swBlock.length && swBlock[k] !== '"') {
            if (swBlock[k] === "\\") { s += swBlock[k + 1] || ""; k += 2; }
            else s += swBlock[k++];
          }
          cases.push(s);
          j = k + 1;
        } else {
          j++;
        }
      }
      i = j;
    }
  }
  return cases;
}

function extractJsStringSet(jsCode, varName) {
  const re = new RegExp(`const\\s+${varName}\\s*=\\s*new\\s+Set\\s*\\(\\s*\\[([\\s\\S]*?)\\]\\s*\\)`);
  const m = re.exec(jsCode);
  assert.ok(m, `Set ${varName} not found`);
  return [...m[1].matchAll(/"([^"]+)"/g)].map((x) => x[1]);
}

function extractObjectKeys(jsCode, varName) {
  const re = new RegExp(`const\\s+${varName}\\s*=\\s*\\{`);
  const m = re.exec(jsCode);
  assert.ok(m, `Object ${varName} not found`);
  const block = extractBraceBlock(jsCode, m.index + m[0].length - 1);
  const keys = [];
  let depth = 0;
  for (let i = 0; i < block.length; i++) {
    const c = block[i];
    if (c === '"' || c === "'") {
      const q = c; i++;
      while (i < block.length && block[i] !== q) {
        if (block[i] === "\\") i += 2;
        else i++;
      }
      continue;
    }
    if (c === "{") { depth++; continue; }
    if (c === "}") { depth--; continue; }
    if (depth === 1) {
      const km = /^([A-Za-z0-9_]+)\s*:/.exec(block.slice(i));
      if (km && !/[A-Za-z0-9_$]/.test(block[i - 1] || "")) {
        keys.push(km[1]);
        i += km[0].length - 1;
      }
    }
  }
  return keys;
}

async function invokeDevside(method, urlPath, bodyObj = null) {
  const payload = bodyObj === null ? "" : JSON.stringify(bodyObj);
  const req = Readable.from(payload ? [Buffer.from(payload, "utf8")] : []);
  req.method = method;
  req.url = urlPath;
  req.headers = bodyObj === null ? {} : { "content-type": "application/json" };

  let status = 200;
  const headers = {};
  let raw = "";
  const res = {
    setHeader(k, v) { headers[String(k).toLowerCase()] = v; },
    getHeader(k) { return headers[String(k).toLowerCase()]; },
    writeHead(code, hdrs = {}) {
      status = code;
      for (const [k, v] of Object.entries(hdrs)) headers[String(k).toLowerCase()] = v;
    },
    end(chunk = "") { raw += typeof chunk === "string" ? chunk : Buffer.from(chunk).toString("utf8"); },
  };

  const u = new URL("http://127.0.0.1" + urlPath);
  const ret = await routeDevside(req, res, u, u.pathname);
  return { status, headers, body: raw ? JSON.parse(raw) : null, ret };
}

test("devside.mjs (4 GET + 27 POST = 31) 严格 ⊆ Priv.java (46 case)，域拆分精准对齐", () => {
  const devsideSrc = stripCommentsPreserveStrings(fs.readFileSync(path.join(REPO, "gateway/gw/devside.mjs"), "utf8"));
  const privSrc = stripCommentsPreserveStrings(fs.readFileSync(path.join(REPO, "android/java/ha/chi/neo/Priv.java"), "utf8"));

  const getOps = extractJsStringSet(devsideSrc, "APP_GET_OPS");
  const postOps = extractJsStringSet(devsideSrc, "APP_POST_OPS");
  const fieldOps = extractObjectKeys(devsideSrc, "APP_FIELDS");

  assert.equal(getOps.length, 4, `APP_GET_OPS 应为 4 项，实际 ${getOps.length}: ${getOps}`);
  assert.equal(postOps.length, 27, `APP_POST_OPS 应为 27 项，实际 ${postOps.length}: ${postOps}`);
  assert.equal(new Set(getOps).size, 4, "APP_GET_OPS 不得有重复");
  assert.equal(new Set(postOps).size, 27, "APP_POST_OPS 不得有重复");

  const overlap = getOps.filter((op) => postOps.includes(op));
  assert.deepEqual(overlap, [], "GET 与 POST 操作集合不得重叠");

  const exposed31 = [...getOps, ...postOps];
  assert.equal(exposed31.length, 31);
  for (const op of fieldOps) {
    assert.ok(postOps.includes(op), `APP_FIELDS 中的 ${op} 应属于 APP_POST_OPS`);
  }

  const dispatchBody = extractMethodBody(privSrc, /\bstatic\s+void\s+dispatch\s*\(/);
  const privCases = extractSwitchCaseStrings(dispatchBody);
  assert.equal(privCases.length, 46, `Priv.dispatch 应暴露精确 46 个 case，实际 ${privCases.length}`);
  assert.equal(new Set(privCases).size, 46, "Priv.dispatch 不得有重复 case");

  // 严格子集：31 ⊆ 46
  const privSet = new Set(privCases);
  const missing = exposed31.filter((op) => !privSet.has(op));
  assert.deepEqual(missing, [], `devside 暴露的操作在 Priv.java 缺失: ${missing}`);

  // 15 个非 /api/app/* 的内部/独立路由操作不得自动进入 APP_GET_OPS / APP_POST_OPS
  const exposedSet = new Set(exposed31);
  const hostOnly = privCases.filter((op) => !exposedSet.has(op)).sort();
  assert.deepEqual(hostOnly, [
    "battery",
    "clip_get",
    "clip_set",
    "dev",
    "device_status",
    "exec",
    "keepalive",
    "noask",
    "open_manager",
    "open_url",
    "request",
    "status",
    "to_front",
    "usb_list",
    "usb_open",
  ], "46 - 31 = 15 个宿主非 /api/app/* 操作应精确对应已知内部/专用入口");

  // 类内拆分 handleUpdate (6) 与 handleNotification (8) 职责纯净且精确对齐（Priv 门面委托 PrivCommandExec 实现）
  const privCmdSrc = stripCommentsPreserveStrings(fs.readFileSync(path.join(REPO, "android/java/ha/chi/neo/PrivCommandExec.java"), "utf8"));
  const updWrap = extractMethodBody(privSrc, /\bprivate\s+static\s+JSONObject\s+handleUpdate\s*\(/);
  const notifyWrap = extractMethodBody(privSrc, /\bprivate\s+static\s+JSONObject\s+handleNotification\s*\(/);
  const updBody = extractMethodBody(privCmdSrc, /\bstatic\s+JSONObject\s+handleUpdateOp\s*\(/);
  const notifyBody = extractMethodBody(privCmdSrc, /\bstatic\s+JSONObject\s+handleNotificationOp\s*\(/);
  const updCases = extractSwitchCaseStrings(updBody).sort();
  const notifyCases = extractSwitchCaseStrings(notifyBody).sort();

  assert.deepEqual(updCases, [
    "upd_apply", "upd_check", "upd_repair", "upd_set", "upd_status", "upd_verify",
  ]);
  assert.deepEqual(notifyCases, [
    "island_overlay_settings", "island_preview", "island_promo_settings", "island_set", "island_status",
    "notify_set", "notify_settings", "notify_status",
  ]);

  for (const [name, body] of [
    ["handleUpdate", updWrap],
    ["handleNotification", notifyWrap],
    ["handleUpdateOp", updBody],
    ["handleNotificationOp", notifyBody],
  ]) {
    assert.doesNotMatch(body, /\b(OutputStream|LocalSocket|writeReply|audit|checkHostOpGate)\b/,
      `${name} 仅返回 JSONObject，不得触碰套接字回复、审计或外层鉴权`);
  }
});

test("routeDevside 实测：4 GET / 23 POST 方法隔离，15 个未开放内部操作经 /api/app/* 一律 404", async () => {
  const devsideSrc = stripCommentsPreserveStrings(fs.readFileSync(path.join(REPO, "gateway/gw/devside.mjs"), "utf8"));
  const getOps = extractJsStringSet(devsideSrc, "APP_GET_OPS");
  const postOps = extractJsStringSet(devsideSrc, "APP_POST_OPS");

  // 4 GET 操作拒绝 POST -> 405 Allow: GET
  for (const op of getOps) {
    const r = await invokeDevside("POST", `/api/app/${op}`, {});
    assert.equal(r.status, 405, `POST /api/app/${op} 应返回 405`);
    assert.equal(r.headers.allow, "GET");
  }

  // 23 POST 操作拒绝 GET -> 405 Allow: POST
  for (const op of postOps) {
    const r = await invokeDevside("GET", `/api/app/${op}`);
    assert.equal(r.status, 405, `GET /api/app/${op} 应返回 405`);
    assert.equal(r.headers.allow, "POST");
  }

  // 字段类型不合法返回 400（参数检查仍在网关生效）
  const badType = await invokeDevside("POST", "/api/app/upd_set", { auto: "yes" });
  assert.equal(badType.status, 400);
  assert.equal(badType.body?.ok, false);

  // 15 个非 /api/app/* 宿主操作无论 GET/POST 均返回 404（绝不自动开放多余操作）
  const unexposed = [
    "exec", "usb_open", "usb_list", "dev", "open_url", "clip_set", "clip_get",
    "battery", "device_status", "to_front", "status", "request", "open_manager", "keepalive", "noask",
  ];
  for (const op of unexposed) {
    const rg = await invokeDevside("GET", `/api/app/${op}`);
    assert.equal(rg.status, 404, `GET /api/app/${op} 不得开放`);
    const rp = await invokeDevside("POST", `/api/app/${op}`, {});
    assert.equal(rp.status, 404, `POST /api/app/${op} 不得开放`);
  }
});

test("单次 JSON、交互流（exec）与文件描述符交付（usb_open）完成协议分离且各只回复一次；device-mcp 13 工具与 DeviceTools 对齐", () => {
  const privSrc = stripCommentsPreserveStrings(fs.readFileSync(path.join(REPO, "android/java/ha/chi/neo/Priv.java"), "utf8"));
  const usbSrc = stripCommentsPreserveStrings(fs.readFileSync(path.join(REPO, "android/java/ha/chi/neo/Usb.java"), "utf8"));
  const privCliSrc = stripCommentsPreserveStrings(fs.readFileSync(path.join(REPO, "android/assets/bin/priv.mjs"), "utf8"));
  const devMcpSrc = stripCommentsPreserveStrings(fs.readFileSync(path.join(REPO, "android/assets/bin/device-mcp.mjs"), "utf8"));
  const devToolsSrc = stripCommentsPreserveStrings(fs.readFileSync(path.join(REPO, "android/java/ha/chi/neo/DeviceTools.java"), "utf8"));

  const dispatchBody = extractMethodBody(privSrc, /\bstatic\s+void\s+dispatch\s*\(/);
  assert.match(dispatchBody, /case\s+"exec"\s*:\s*hooks\.onExec\(req,\s*peerPid\);\s*return;/,
    "exec 交互流必须在 onExec 后立即 return，避免穿透到外层单次 JSON 回复");
  assert.match(dispatchBody, /case\s+"usb_open"\s*:\s*hooks\.onUsbOpen\(req\);\s*return;/,
    "usb_open fd 交付必须在 onUsbOpen 后立即 return，避免穿透到外层单次 JSON 回复");
  assert.equal((dispatchBody.match(/\bhooks\.writeReply\s*\(/g) || []).length, 1,
    "dispatch 外层应仅有一处统一 writeReply(resp) 出口");

  const usbOpenBody = extractMethodBody(usbSrc, /\bstatic\s+void\s+open\s*\(/);
  assert.match(usbOpenBody, /setFileDescriptorsForSend[\s\S]*reply\s*\(/,
    "Usb.open 应先挂载 fd 再写单次 JSON 回复");
  assert.match(privCliSrc, /function\s+oneShot\s*\(/, "priv.mjs 保留单次 JSON 协议");
  assert.match(privCliSrc, /function\s+exec\s*\(/, "priv.mjs 保留帧流协议");

  // device-mcp.mjs 13 工具 == DeviceTools.java BASIC (7) + SCREEN (6)
  const mcpTools = extractObjectKeys(devMcpSrc, "TOOLS").sort();
  const basicMatch = /BASIC\s*=\s*\{([^}]+)\}/.exec(devToolsSrc);
  const screenMatch = /SCREEN\s*=\s*\{([^}]+)\}/.exec(devToolsSrc);
  assert.ok(basicMatch && screenMatch, "DeviceTools.BASIC / SCREEN 应存在");
  const javaTools = [
    ...[...basicMatch[1].matchAll(/"([^"]+)"/g)].map((m) => m[1]),
    ...[...screenMatch[1].matchAll(/"([^"]+)"/g)].map((m) => m[1]),
  ].sort();
  assert.equal(mcpTools.length, 13);
  assert.deepEqual(mcpTools, javaTools, "device-mcp.mjs 13 工具必须与 DeviceTools.java 完全一致");
});
