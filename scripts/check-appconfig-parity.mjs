#!/usr/bin/env node
// check-appconfig-parity.mjs —— 独立三向对拍 AppConfig（支持双引擎 agy + codex）：
//   (A) scripts/build.sh 真实生成的 agy 与 codex 两套 AppConfig.java 模板渲染结果
//   (B) scripts/java-tests.sh 独立维护的编译桩 AppConfig.java
//   (C) 本校验器独立固化的 P4 安全预期（双向固化 agy + codex，绝不共用同一生成器自证，R-99）
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const DEFAULT_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");

/** 独立固化的 agy (HachiNeo) P4 AppConfig 权威预期（不从 build.sh 或 java-tests.sh 派生）。 */
export const EXPECTED_P4_APP_CONFIG = Object.freeze({
  packageName: "ha.chi.neo",
  fields: Object.freeze([
    Object.freeze({ name: "APP_PKG", type: "String", value: "ha.chi.neo" }),
    Object.freeze({ name: "MAIN_PKG", type: "String", value: "ha.chi.neo" }),
    Object.freeze({ name: "PORT", type: "int", value: 9893 }),
    Object.freeze({ name: "BRIDGE_ONLY", type: "boolean", value: false }),
    Object.freeze({ name: "WITH_DEV_BRIDGE", type: "boolean", value: false }),
    Object.freeze({ name: "APP_LABEL", type: "String", value: "HachiNeo" }),
    Object.freeze({ name: "APP_ENGINE", type: "String", value: "agy" }),
  ]),
  forbiddenTrueFlags: Object.freeze(["BRIDGE_ONLY", "WITH_DEV_BRIDGE"]),
});

/** 独立固化的 codex (Codnexture) P4 AppConfig 权威预期（不从 build.sh 派生）。 */
export const EXPECTED_CODEX_APP_CONFIG = Object.freeze({
  packageName: "ha.chi.neo",
  fields: Object.freeze([
    Object.freeze({ name: "APP_PKG", type: "String", value: "ha.chi.codnexture" }),
    Object.freeze({ name: "MAIN_PKG", type: "String", value: "ha.chi.neo" }),
    Object.freeze({ name: "PORT", type: "int", value: 9894 }),
    Object.freeze({ name: "BRIDGE_ONLY", type: "boolean", value: false }),
    Object.freeze({ name: "WITH_DEV_BRIDGE", type: "boolean", value: false }),
    Object.freeze({ name: "APP_LABEL", type: "String", value: "Codnexture" }),
    Object.freeze({ name: "APP_ENGINE", type: "String", value: "codex" }),
  ]),
  forbiddenTrueFlags: Object.freeze(["BRIDGE_ONLY", "WITH_DEV_BRIDGE"]),
});

export const EXPECTED_ENGINE_APP_CONFIGS = Object.freeze({
  agy: EXPECTED_P4_APP_CONFIG,
  codex: EXPECTED_CODEX_APP_CONFIG,
});

function stripJavaComments(src) {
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

function parseShellAssignments(text, vars) {
  for (const rawLine of text.split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line || line.startsWith("#")) continue;
    const m = /^([A-Z][A-Z0-9_]*)=(?:"([^"$`\\]*)"|'([^']*)'|([A-Za-z0-9_.-]+))(?:\s*(?:#.*)?)?$/.exec(line);
    if (m) {
      vars.set(m[1], m[2] ?? m[3] ?? m[4]);
    }
  }
}

/** 从 scripts/build.sh 提取并按指定 engine（"agy" | "codex"）渲染 AppConfig.java 模板（零副作用、不触发打包）。 */
export function renderBuildAppConfig(buildShSrc, engine = "agy") {
  const errors = [];
  const tplMatch = buildShSrc.match(
    /cat\s*>\s*"\$A\/build\/gen\/ha\/chi\/neo\/AppConfig\.java"\s*<<\s*(['"]?)EOF\1\r?\n([\s\S]*?)\r?\nEOF(?:\r?\n|$)/,
  );
  if (!tplMatch) {
    return { rendered: null, errors: ["scripts/build.sh: 未找到 AppConfig.java 生成模板 heredoc"] };
  }
  const quotedDelimiter = Boolean(tplMatch[1]);
  const template = tplMatch[2];

  const beforeTpl = buildShSrc.slice(0, tplMatch.index);
  const vars = new Map();

  // 解析 `case "$ENGINE" in ... esac` 之前/之外的公共常量，再叠加指定 engine 分支常量
  const caseRe = /case\s+"\$ENGINE"\s+in\r?\n([\s\S]*?)\r?\nesac/;
  const caseMatch = caseRe.exec(beforeTpl);
  if (caseMatch) {
    parseShellAssignments(beforeTpl.slice(0, caseMatch.index), vars);
    parseShellAssignments(beforeTpl.slice(caseMatch.index + caseMatch[0].length), vars);
    const branchRe = new RegExp(`(?:^|\\r?\\n)[ \\t]*${engine}\\)\\r?\\n([\\s\\S]*?);;`);
    const branchMatch = branchRe.exec(caseMatch[1]);
    if (!branchMatch) {
      errors.push(`scripts/build.sh: case "$ENGINE" 缺少 ${engine}) 分支`);
    } else {
      parseShellAssignments(branchMatch[1], vars);
    }
  } else {
    if (engine !== "agy") {
      errors.push(`scripts/build.sh: 缺少 case "$ENGINE" 分支以支持 ${engine}`);
    }
    parseShellAssignments(beforeTpl, vars);
  }

  let rendered = template;
  if (!quotedDelimiter) {
    rendered = template.replace(/\$(?:\{([A-Z][A-Z0-9_]*)\}|([A-Z][A-Z0-9_]*))/g, (full, br, bare) => {
      const name = br || bare;
      if (!vars.has(name)) {
        errors.push(`scripts/build.sh(${engine}): AppConfig 模板引用了未固化常量的变量 ${full}`);
        return full;
      }
      return vars.get(name);
    });
  }

  const strayVar = rendered.match(/\$[A-Za-z_{][A-Za-z0-9_{}]*/);
  if (strayVar) {
    errors.push(`scripts/build.sh(${engine}): 渲染后的 AppConfig.java 仍残留未展开变量 ${strayVar[0]}`);
  }
  return { rendered, vars, errors };
}

/** 从 scripts/java-tests.sh 提取独立编译桩 AppConfig.java。 */
export function extractTestStubAppConfig(javaTestsShSrc) {
  const m = javaTestsShSrc.match(
    /cat\s*>\s*"\$STUB_DIR\/AppConfig\.java"\s*<<\s*(['"]?)EOF\1\r?\n([\s\S]*?)\r?\nEOF(?:\r?\n|$)/,
  );
  if (!m) {
    return { stub: null, errors: ["scripts/java-tests.sh: 未找到独立编译桩 AppConfig.java heredoc"] };
  }
  return { stub: m[2], errors: [] };
}

/** 结构化解析 AppConfig.java：提取包名、类声明及所有 public static final 常量字段名/类型/字面值。 */
export function parseAppConfigJava(src, label = "AppConfig.java") {
  const errors = [];
  if (typeof src !== "string" || !src.trim()) {
    return { packageName: null, fields: new Map(), errors: [`${label}: 源码为空`] };
  }
  const clean = stripJavaComments(src);
  const pkgMatch = /\bpackage\s+([a-zA-Z0-9_.]+)\s*;/.exec(clean);
  const packageName = pkgMatch ? pkgMatch[1] : null;
  if (!packageName) errors.push(`${label}: 缺少 package 声明`);

  const clsMatch = /\bpublic\s+final\s+class\s+AppConfig\s*\{([\s\S]*)\}/.exec(clean);
  if (!clsMatch) {
    errors.push(`${label}: 缺少 public final class AppConfig 声明`);
    return { packageName, fields: new Map(), errors };
  }

  const body = clsMatch[1];
  const fields = new Map();
  const fieldRe = /\bpublic\s+static\s+final\s+([A-Za-z0-9_.$<>]+)\s+([A-Z][A-Z0-9_]*)\s*=\s*([^;]+);/g;
  for (const m of body.matchAll(fieldRe)) {
    const [, type, name, rawVal] = m;
    const raw = rawVal.trim();
    if (fields.has(name)) {
      errors.push(`${label}: 重复声明字段 ${name}`);
      continue;
    }
    let value;
    if (type === "String") {
      if (!/^"(?:\\.|[^"\\])*"$/.test(raw)) {
        errors.push(`${label}: String 字段 ${name} 默认值不是合法字符串字面量（实际: ${raw}）`);
        continue;
      }
      try {
        value = JSON.parse(raw);
      } catch {
        /* 合法字符串字面量解析失败时按错误上报 */
        errors.push(`${label}: String 字段 ${name} 字面量解码失败（实际: ${raw}）`);
        continue;
      }
    } else if (type === "int") {
      if (!/^-?\d+$/.test(raw)) {
        errors.push(`${label}: int 字段 ${name} 默认值不是合法整数字面量（实际: ${raw}）`);
        continue;
      }
      value = Number.parseInt(raw, 10);
    } else if (type === "boolean") {
      if (raw !== "true" && raw !== "false") {
        errors.push(`${label}: boolean 字段 ${name} 默认值不是 true/false（实际: ${raw}）`);
        continue;
      }
      value = raw === "true";
    } else {
      value = raw;
    }
    fields.set(name, { name, type, value, raw });
  }

  if (fields.size === 0) {
    errors.push(`${label}: 未解析到任何 public static final 常量字段`);
  }
  return { packageName, fields, errors };
}

function compareSideToExpected(parsed, sideLabel, expected, errors) {
  if (parsed.packageName !== expected.packageName) {
    errors.push(`${sideLabel}: package 漂移（实际 ${parsed.packageName}，期望 ${expected.packageName}）`);
  }
  const expectedMap = new Map(expected.fields.map((f) => [f.name, f]));

  for (const flag of expected.forbiddenTrueFlags) {
    const actual = parsed.fields.get(flag);
    if (!actual) {
      errors.push(`${sideLabel}: P4 安全红线失败——缺少禁用位字段 ${flag}`);
    } else if (actual.type !== "boolean" || actual.value !== false) {
      errors.push(`${sideLabel}: P4 安全红线失败——禁用位 ${flag} 必须为 boolean false（实际: ${actual.type} ${actual.raw}）`);
    }
  }

  for (const exp of expected.fields) {
    const act = parsed.fields.get(exp.name);
    if (!act) {
      errors.push(`${sideLabel}: 缺少必需字段 ${exp.type} ${exp.name}`);
      continue;
    }
    if (act.type !== exp.type) {
      errors.push(`${sideLabel}: 字段 ${exp.name} 类型不一致（实际 ${act.type}，期望 ${exp.type}）`);
    }
    if (act.value !== exp.value) {
      errors.push(`${sideLabel}: 字段 ${exp.name} 默认值不一致（实际 ${JSON.stringify(act.value)}，期望 ${JSON.stringify(exp.value)}）`);
    }
  }

  for (const name of parsed.fields.keys()) {
    if (!expectedMap.has(name)) {
      errors.push(`${sideLabel}: 存在未在 P4 预期契约中登记的多余字段 ${name}`);
    }
  }
}

function compareBuildToStub(buildParsed, stubParsed, errors) {
  if (buildParsed.packageName !== stubParsed.packageName) {
    errors.push(`build.sh vs java-tests.sh: package 不一致（${buildParsed.packageName} vs ${stubParsed.packageName}）`);
  }
  const allNames = new Set([...buildParsed.fields.keys(), ...stubParsed.fields.keys()]);
  for (const name of [...allNames].sort()) {
    const bf = buildParsed.fields.get(name);
    const sf = stubParsed.fields.get(name);
    if (!bf) {
      errors.push(`build.sh vs java-tests.sh: build.sh 缺少字段 ${name}（仅存在于 java-tests.sh 桩）`);
      continue;
    }
    if (!sf) {
      errors.push(`build.sh vs java-tests.sh: java-tests.sh 桩缺少字段 ${name}（build.sh 已声明）`);
      continue;
    }
    if (bf.type !== sf.type) {
      errors.push(`build.sh vs java-tests.sh: 字段 ${name} 类型不一致（build=${bf.type}, stub=${sf.type}）`);
    }
    if (bf.value !== sf.value) {
      errors.push(`build.sh vs java-tests.sh: 字段 ${name} 默认值不一致（build=${JSON.stringify(bf.value)}, stub=${JSON.stringify(sf.value)}）`);
    }
  }
}

/**
 * 运行双引擎（agy + codex）三向 AppConfig 对拍检查。
 * 可传入内存源码 { buildShSrc, javaTestsShSrc } 做反例测试，或传 { root } 扫描仓库真实文件。
 */
export function checkAppConfigParity(opts = {}) {
  const root = path.resolve(opts.root || DEFAULT_ROOT);
  const expectedAgy = opts.expected || EXPECTED_P4_APP_CONFIG;
  const expectedCodex = opts.expectedCodex || EXPECTED_CODEX_APP_CONFIG;
  const buildShSrc = opts.buildShSrc !== undefined
    ? opts.buildShSrc
    : fs.readFileSync(path.join(root, "scripts", "build.sh"), "utf8");
  const javaTestsShSrc = opts.javaTestsShSrc !== undefined
    ? opts.javaTestsShSrc
    : fs.readFileSync(path.join(root, "scripts", "java-tests.sh"), "utf8");

  const errors = [];

  // 校验 build.sh 仍硬拒绝非 main flavor 与 DevBridge 参数
  if (!/\[ "\$FLAVOR" != "main" \]/.test(buildShSrc)) {
    errors.push("scripts/build.sh: 缺少 P4 FLAVOR!=main 硬拒绝守卫");
  }
  if (!/--with-dev-bridge/.test(buildShSrc) || !/\[ "\$WITH_DEV_BRIDGE" != "0" \]/.test(buildShSrc)) {
    errors.push("scripts/build.sh: 缺少 P4 --with-dev-bridge / WITH_DEV_BRIDGE 硬拒绝守卫");
  }

  const buildRenderAgy = renderBuildAppConfig(buildShSrc, "agy");
  errors.push(...buildRenderAgy.errors);
  const buildRenderCodex = renderBuildAppConfig(buildShSrc, "codex");
  errors.push(...buildRenderCodex.errors);
  const stubExtract = extractTestStubAppConfig(javaTestsShSrc);
  errors.push(...stubExtract.errors);

  let buildParsed = null;
  let buildCodexParsed = null;
  let stubParsed = null;
  if (buildRenderAgy.rendered !== null) {
    buildParsed = parseAppConfigJava(buildRenderAgy.rendered, "scripts/build.sh(AppConfig:agy)");
    errors.push(...buildParsed.errors);
  }
  if (buildRenderCodex.rendered !== null) {
    buildCodexParsed = parseAppConfigJava(buildRenderCodex.rendered, "scripts/build.sh(AppConfig:codex)");
    errors.push(...buildCodexParsed.errors);
  }
  if (stubExtract.stub !== null) {
    stubParsed = parseAppConfigJava(stubExtract.stub, "scripts/java-tests.sh(AppConfig stub)");
    errors.push(...stubParsed.errors);
  }

  if (buildParsed && stubParsed) {
    compareBuildToStub(buildParsed, stubParsed, errors);
  }
  if (buildParsed) {
    compareSideToExpected(buildParsed, "scripts/build.sh(AppConfig:agy)", expectedAgy, errors);
  }
  if (buildCodexParsed) {
    compareSideToExpected(buildCodexParsed, "scripts/build.sh(AppConfig:codex)", expectedCodex, errors);
  }
  if (stubParsed) {
    compareSideToExpected(stubParsed, "scripts/java-tests.sh(AppConfig stub)", expectedAgy, errors);
  }

  return {
    ok: errors.length === 0,
    errors,
    fieldCount: buildParsed ? buildParsed.fields.size : 0,
    buildFields: buildParsed ? Object.fromEntries(buildParsed.fields) : {},
    codexBuildFields: buildCodexParsed ? Object.fromEntries(buildCodexParsed.fields) : {},
    stubFields: stubParsed ? Object.fromEntries(stubParsed.fields) : {},
  };
}

function isMainEntry() {
  if (!process.argv[1]) return false;
  const selfPath = fileURLToPath(import.meta.url);
  const argPath = path.resolve(process.argv[1]);
  if (argPath === selfPath) return true;
  try {
    return fs.realpathSync(argPath) === fs.realpathSync(selfPath);
  } catch {
    /* realpath 失败按非主入口处理 */
    return false;
  }
}

if (isMainEntry()) {
  const rootArgIdx = process.argv.indexOf("--root");
  const root = rootArgIdx >= 0 && process.argv[rootArgIdx + 1] ? path.resolve(process.argv[rootArgIdx + 1]) : DEFAULT_ROOT;
  const res = checkAppConfigParity({ root });
  if (!res.ok) {
    console.error(`✗ appconfig-parity 检出 ${res.errors.length} 处漂移或 P4 违规：`);
    for (const e of res.errors) console.error("  - " + e);
    process.exit(1);
  }
  console.log(`PASS appconfig-parity (${res.fieldCount} fields aligned: build.sh[agy+codex] <-> java-tests.sh <-> P4 contract)`);
}
