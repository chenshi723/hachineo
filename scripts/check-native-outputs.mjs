#!/usr/bin/env node
// ─────────────────────────────────────────────────────────────────────
//  check-native-outputs.mjs —— 离线联检原生产物清单（R-103）
//
//  将 scripts/native-outputs.json 与以下三处实时双向对拍：
//    1. android/native/ 磁盘源文件（6 个 C 源 + 独立非 C 辅助脚本 execpath.cjs）
//    2. scripts/build.sh 的 $CC_ANDROID 编译指令、同源双变体标志、预编译 7zz 校验与复制
//    3. android/java/ha/chi/neo/Env.java 与其余声明消费者
//  严禁将预编译 libcc7zz.so 混入 C 源码编译项；漏映射、同源双变体缺一、标志漂移均必红。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { fileURLToPath } from "node:url";

const DEFAULT_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const SHA256_RE = /^[0-9a-f]{64}$/;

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

/** 合并 shell 行末反斜杠续行，便于准确解析多行 $CC_ANDROID 编译命令 */
function joinShellContinuations(src) {
  const rawLines = String(src || "").split(/\r?\n/);
  const joined = [];
  let buf = "";
  for (const raw of rawLines) {
    const trimmedRight = raw.replace(/[ \t]+$/, "");
    if (!buf && trimmedRight.trimStart().startsWith("#")) {
      continue;
    }
    if (trimmedRight.endsWith("\\")) {
      buf += trimmedRight.slice(0, -1) + " ";
    } else {
      buf += raw;
      joined.push(buf.trim());
      buf = "";
    }
  }
  if (buf.trim()) joined.push(buf.trim());
  return joined.filter(Boolean);
}

/** 解析 scripts/build.sh 中的原生编译指令、预编译复制、辅助脚本与派生加载器 */
export function parseBuildShNativeOutputs(buildShSrc) {
  const lines = joinShellContinuations(buildShSrc);
  const compiled = [];
  const prebuiltCopies = [];
  const prebuiltShaChecks = new Set();
  const helperCopies = [];
  const derivedLoaders = new Set();

  for (const line of lines) {
    if (/^\$CC_ANDROID\b/.test(line)) {
      const tokens = line.split(/\s+/).filter(Boolean);
      const outIdx = tokens.indexOf("-o");
      const rawOut = outIdx >= 0 ? (tokens[outIdx + 1] || "").replace(/^["']|["']$/g, "") : "";
      const outMatch = /(?:^|\/)(lib[a-z0-9_.-]+\.so)$/i.exec(rawOut);
      const output = outMatch ? outMatch[1] : rawOut;

      const srcTokens = tokens
        .map((t) => t.replace(/^["']|["']$/g, ""))
        .filter((t) => /\.c$/i.test(t) || /7zz/i.test(t) && !t.endsWith(".so"));
      const rawSrc = srcTokens[0] || "";
      const source = rawSrc.replace(/^\$A\//, "android/");

      const flags = tokens.filter((t) => t.startsWith("-") && t !== "-o");
      compiled.push({ output, source, flags, rawLine: line });
      continue;
    }

    const prebuiltCopy = /^cp\s+"?\$A\/prebuilt\/([^"\s]+)"?\s+"?\$NL\/"?$/.exec(line);
    if (prebuiltCopy) {
      prebuiltCopies.push(prebuiltCopy[1]);
    }
    for (const m of line.matchAll(/sha256sum\s+(lib[a-z0-9_.-]+\.so)\b/g)) {
      prebuiltShaChecks.add(m[1]);
    }
    const helperCopy = /^cp\s+"?\$A\/native\/([^"\s]+)"?\s+"?\$A\/assets\/app\/lib\/"?$/.exec(line);
    if (helperCopy) {
      helperCopies.push({ source: `android/native/${helperCopy[1]}`, assetPath: `assets/app/lib/${helperCopy[1]}` });
    }
    for (const m of line.matchAll(/devkit\.mjs"?\s+ldso\b[\s\S]*--out\s+"?[^"\s]*\/(lib[a-z0-9_.-]+\.so)"?/g)) {
      derivedLoaders.add(m[1]);
    }
  }

  return {
    compiled,
    prebuiltCopies,
    prebuiltShaChecks: [...prebuiltShaChecks].sort(),
    helperCopies,
    derivedLoaders: [...derivedLoaders].sort(),
  };
}

/** 解析 Env.java 中所有 nlib("*.so")、nativeLib 拼接与环境变量赋值映射 */
export function parseEnvJavaNativeConsumers(envJavaSrc) {
  const code = stripJavaComments(String(envJavaSrc || ""));
  const nlibs = new Set();
  const varToLibs = new Map();
  const addVarLib = (envVar, libName) => {
    if (!varToLibs.has(envVar)) varToLibs.set(envVar, new Set());
    varToLibs.get(envVar).add(libName);
  };

  // 解析局部变量绑定（如 String ld = new File(nativeLib, "libldlinux.so").getPath(); / String tx = nlib("libccexecshimb.so") + ...）
  const localVarLibs = new Map();
  for (const m of code.matchAll(/\bString\s+([A-Za-z_]\w*)\s*=\s*([^;]+);/g)) {
    const [, varName, expr] = m;
    const libs = new Set();
    for (const lm of expr.matchAll(/\bnlib\s*\(\s*"([^"]+\.so)"\s*\)/g)) libs.add(lm[1]);
    for (const fm of expr.matchAll(/\bnew\s+File\s*\(\s*nativeLib\s*,\s*"([^"]+\.so)"\s*\)/g)) libs.add(fm[1]);
    if (libs.size > 0) localVarLibs.set(varName, libs);
  }

  for (const m of code.matchAll(/\bnlib\s*\(\s*"([^"]+\.so)"\s*\)/g)) {
    nlibs.add(m[1]);
  }
  for (const m of code.matchAll(/\bnew\s+File\s*\(\s*nativeLib\s*,\s*"([^"]+\.so)"\s*\)/g)) {
    nlibs.add(m[1]);
  }

  for (const m of code.matchAll(/\be\.put\s*\(\s*"([A-Z0-9_]+)"\s*,\s*([^;]+)\)\s*;/g)) {
    const [, envVar, expr] = m;
    for (const lm of expr.matchAll(/\bnlib\s*\(\s*"([^"]+\.so)"\s*\)/g)) {
      addVarLib(envVar, lm[1]);
    }
    for (const fm of expr.matchAll(/\bnew\s+File\s*\(\s*nativeLib\s*,\s*"([^"]+\.so)"\s*\)/g)) {
      addVarLib(envVar, fm[1]);
    }
    for (const hm of expr.matchAll(/"lib\/([A-Za-z0-9_.-]+\.[cm]?js)"/g)) {
      addVarLib(envVar, hm[1]);
    }
    for (const [localName, libs] of localVarLibs.entries()) {
      if (new RegExp(`\\b${localName}\\b`).test(expr)) {
        for (const lib of libs) addVarLib(envVar, lib);
      }
    }
  }

  return { nlibs, varToLibs };
}

/** 执行完整离线联检：清单结构 + android/native 源目录 + build.sh 编译/预编译规则 + Env.java 与消费者 */
export function checkNativeOutputs(opts = {}) {
  const root = path.resolve(opts.root || DEFAULT_ROOT);
  const errors = [];
  const err = (msg) => errors.push(msg);

  let manifest = opts.manifest;
  if (!manifest) {
    const manifestPath = opts.manifestPath || path.join(root, "scripts/native-outputs.json");
    if (!fs.existsSync(manifestPath)) {
      return { ok: false, errors: [`缺少原生库清单：${manifestPath}`] };
    }
    manifest = JSON.parse(fs.readFileSync(manifestPath, "utf8"));
  }

  const buildShSrc = opts.buildShSrc !== undefined
    ? opts.buildShSrc
    : fs.readFileSync(path.join(root, "scripts/build.sh"), "utf8");
  const envJavaSrc = opts.envJavaSrc !== undefined
    ? opts.envJavaSrc
    : fs.readFileSync(path.join(root, "android/java/ha/chi/neo/Env.java"), "utf8");
  const nativeDir = path.join(root, "android/native");
  const nativeDirFiles = opts.nativeDirFiles !== undefined
    ? [...opts.nativeDirFiles].sort()
    : (fs.existsSync(nativeDir)
        ? fs.readdirSync(nativeDir, { withFileTypes: true }).filter((e) => e.isFile()).map((e) => e.name).sort()
        : []);
  const checkFilesystem = opts.checkFilesystem !== false;
  const verifyPrebuiltHash = opts.verifyPrebuiltHash !== false;

  const compiled = Array.isArray(manifest.compiled) ? manifest.compiled : [];
  const prebuilt = Array.isArray(manifest.prebuilt) ? manifest.prebuilt : [];
  const nativeHelpers = Array.isArray(manifest.nativeHelpers) ? manifest.nativeHelpers : [];
  const derivedLoaders = Array.isArray(manifest.derivedLoaders) ? manifest.derivedLoaders : [];

  // ── 1. 清单结构与预编译 7zz 严格隔离校验 ──────────────────────────
  const prebuiltNames = new Set();
  for (const p of prebuilt) {
    if (!p || !p.output) { err("prebuilt 条目缺少 output"); continue; }
    if (prebuiltNames.has(p.output)) err(`prebuilt 重复登记：${p.output}`);
    prebuiltNames.add(p.output);
    if (!p.prebuiltPath || !p.sha256Path) err(`prebuilt ${p.output} 缺少 prebuiltPath 或 sha256Path`);
  }
  if (!prebuiltNames.has("libcc7zz.so")) {
    err("prebuilt 必须单列预编译产物 libcc7zz.so（不得省略或移入 compiled）");
  }

  const compiledByOut = new Map();
  const compiledBySrc = new Map();
  for (const c of compiled) {
    if (!c || !c.output || !c.source) { err("compiled 条目缺少 output 或 source"); continue; }
    if (prebuiltNames.has(c.output) || /7zz/i.test(c.output) || /7zz/i.test(c.source) || c.source.startsWith("android/prebuilt/")) {
      err(`预编译产物严禁混入 C 源码编译清单 compiled：output=${c.output}, source=${c.source}`);
      continue;
    }
    if (!/^android\/native\/[A-Za-z0-9_.-]+\.c$/.test(c.source)) {
      err(`compiled 条目 source 必须位于 android/native/*.c：${c.output} -> ${c.source}`);
    }
    if (compiledByOut.has(c.output)) err(`compiled 重复产物名：${c.output}`);
    compiledByOut.set(c.output, c);
    if (!compiledBySrc.has(c.source)) compiledBySrc.set(c.source, []);
    compiledBySrc.get(c.source).push(c);
  }

  for (const [src, variants] of compiledBySrc.entries()) {
    if (variants.length > 1) {
      const seenVar = new Set();
      for (const v of variants) {
        if (!v.variant) err(`同源多变体 ${src} 的产物 ${v.output} 缺少 variant 标注`);
        if (seenVar.has(v.variant)) err(`同源多变体 ${src} 存在重复 variant="${v.variant}"`);
        seenVar.add(v.variant);
      }
    }
  }

  // ── 2. android/native/ 磁盘文件双向对齐 ────────────────────────────
  const helperSources = new Set(nativeHelpers.map((h) => h.source));
  const diskCSources = new Set();
  for (const name of nativeDirFiles) {
    const relPath = `android/native/${name}`;
    if (/7zz/i.test(name) || name.endsWith(".so")) {
      err(`android/native/ 不得混入预编译产物或二进制库：${relPath}`);
      continue;
    }
    if (name.endsWith(".c")) {
      diskCSources.add(relPath);
      if (!compiledBySrc.has(relPath)) {
        err(`android/native/ 发现未在清单 compiled 登记的 C 源文件：${relPath}`);
      }
    } else if (!helperSources.has(relPath)) {
      err(`android/native/ 发现未在清单 nativeHelpers 登记的非 C 文件：${relPath}`);
    }
  }
  for (const src of compiledBySrc.keys()) {
    if (!diskCSources.has(src)) {
      err(`清单 compiled 声明的 C 源文件在 android/native/ 中不存在：${src}`);
    }
  }
  for (const h of nativeHelpers) {
    const base = path.basename(h.source || "");
    if (!nativeDirFiles.includes(base)) {
      err(`清单 nativeHelpers 声明的辅助脚本不存在：${h.source}`);
    }
  }

  // ── 3. scripts/build.sh 编译命令、同源双变体与预编译 7zz 对拍 ──────
  const parsedBuild = parseBuildShNativeOutputs(buildShSrc);
  const buildCompiledByOut = new Map();
  for (const bc of parsedBuild.compiled) {
    if (prebuiltNames.has(bc.output) || /7zz/i.test(bc.output) || /7zz/i.test(bc.source)) {
      err(`scripts/build.sh 严禁将预编译 7zz 混入 $CC_ANDROID 编译命令：${bc.output} <- ${bc.source}`);
      continue;
    }
    if (buildCompiledByOut.has(bc.output)) {
      err(`scripts/build.sh 重复编译同一产物：${bc.output}`);
    }
    buildCompiledByOut.set(bc.output, bc);
    if (!compiledByOut.has(bc.output)) {
      err(`scripts/build.sh 编译了清单未登记的产物：${bc.output} (${bc.source})`);
    }
  }

  for (const [outName, spec] of compiledByOut.entries()) {
    const bc = buildCompiledByOut.get(outName);
    if (!bc) {
      err(`scripts/build.sh 缺少清单声明的编译产物：${outName}（源 ${spec.source}，变体 ${spec.variant}）`);
      continue;
    }
    if (bc.source !== spec.source) {
      err(`产物 ${outName} 源文件漂移：build.sh 为 ${bc.source}，清单为 ${spec.source}`);
    }
    for (const reqFlag of spec.requiredFlags || []) {
      if (!bc.flags.includes(reqFlag)) {
        err(`产物 ${outName}（变体 ${spec.variant}）缺少必需编译标志 ${reqFlag}`);
      }
    }
    for (const badFlag of spec.forbiddenFlags || []) {
      if (bc.flags.includes(badFlag)) {
        err(`产物 ${outName}（变体 ${spec.variant}）包含禁用编译标志 ${badFlag}`);
      }
    }
  }

  // 预编译项在 build.sh 中必须走独立哈希核验 + 复制（而非 $CC_ANDROID 编译）
  const prebuiltCopySet = new Set(parsedBuild.prebuiltCopies);
  const prebuiltShaSet = new Set(parsedBuild.prebuiltShaChecks);
  for (const p of prebuilt) {
    if (!prebuiltCopySet.has(p.output)) {
      err(`scripts/build.sh 缺少预编译产物复制指令：cp "$A/prebuilt/${p.output}" "$NL/"`);
    }
    if (!prebuiltShaSet.has(p.output)) {
      err(`scripts/build.sh 缺少预编译产物 SHA-256 校验：${p.output}`);
    }
    if (checkFilesystem) {
      const binAbs = path.join(root, p.prebuiltPath);
      const shaAbs = path.join(root, p.sha256Path);
      const scriptAbs = p.buildScript ? path.join(root, p.buildScript) : null;
      if (!fs.existsSync(binAbs)) err(`预编译文件不存在：${p.prebuiltPath}`);
      if (!fs.existsSync(shaAbs)) err(`预编译哈希文件不存在：${p.sha256Path}`);
      if (scriptAbs && !fs.existsSync(scriptAbs)) err(`预编译构建脚本不存在：${p.buildScript}`);
      if (verifyPrebuiltHash && fs.existsSync(binAbs) && fs.existsSync(shaAbs)) {
        const want = fs.readFileSync(shaAbs, "utf8").trim().slice(0, 64);
        if (!SHA256_RE.test(want)) {
          err(`${p.sha256Path} 不是合法 64 位十六进制 SHA-256`);
        } else {
          const got = crypto.createHash("sha256").update(fs.readFileSync(binAbs)).digest("hex");
          if (got !== want) {
            err(`预编译产物 ${p.prebuiltPath} SHA-256 漂移：实际 ${got} ≠ 记录 ${want}`);
          }
        }
      }
    }
  }
  for (const copied of parsedBuild.prebuiltCopies) {
    if (!prebuiltNames.has(copied)) {
      err(`scripts/build.sh 从 prebuilt 复制了未登记的库：${copied}`);
    }
  }

  for (const h of nativeHelpers) {
    if (!parsedBuild.helperCopies.some((x) => x.source === h.source && x.assetPath === h.assetPath)) {
      err(`scripts/build.sh 缺少原生辅助脚本复制：${h.source} -> ${h.assetPath}`);
    }
  }
  for (const dl of derivedLoaders) {
    if (!parsedBuild.derivedLoaders.includes(dl.output)) {
      err(`scripts/build.sh 缺少派生加载器构建：${dl.output}`);
    }
  }

  // ── 4. Env.java 与全部消费者双向对拍 ───────────────────────────────
  const parsedEnv = parseEnvJavaNativeConsumers(envJavaSrc);
  const allDeclaredLibs = new Set([
    ...compiledByOut.keys(),
    ...prebuiltNames,
    ...derivedLoaders.map((d) => d.output),
  ]);
  for (const usedLib of parsedEnv.nlibs) {
    if (!allDeclaredLibs.has(usedLib)) {
      err(`Env.java 引用了清单未登记的原生库：${usedLib}`);
    }
  }

  const checkEnvExposure = (itemName, envVars, kindLabel) => {
    for (const v of envVars || []) {
      const bound = parsedEnv.varToLibs.get(v);
      if (!bound || !bound.has(itemName)) {
        err(`Env.java 未将 ${kindLabel} ${itemName} 暴露到预期环境变量 ${v}`);
      }
    }
  };
  for (const c of compiled) checkEnvExposure(c.output, c.envVars, `编译库(${c.source}:${c.variant})`);
  for (const p of prebuilt) checkEnvExposure(p.output, p.envVars, "预编译库");
  for (const h of nativeHelpers) checkEnvExposure(path.basename(h.source), h.envVars, "原生辅助脚本");
  for (const dl of derivedLoaders) checkEnvExposure(dl.output, dl.envVars, "派生加载器");

  if (checkFilesystem) {
    const checkConsumers = (itemName, envVars, consumers) => {
      for (const relFile of consumers || []) {
        const abs = path.join(root, relFile);
        if (!fs.existsSync(abs)) {
          err(`消费者文件不存在：${relFile}（对应 ${itemName}）`);
          continue;
        }
        const content = fs.readFileSync(abs, "utf8");
        const matched = content.includes(itemName) || (envVars || []).some((v) => content.includes(v));
        if (!matched) {
          err(`消费者 ${relFile} 未引用 ${itemName} 或其环境变量 ${(envVars || []).join("/")}`);
        }
      }
    };
    for (const c of compiled) checkConsumers(c.output, c.envVars, c.consumers);
    for (const p of prebuilt) checkConsumers(p.output, p.envVars, p.consumers);
    for (const h of nativeHelpers) checkConsumers(path.basename(h.source), h.envVars, h.consumers);
    for (const dl of derivedLoaders) checkConsumers(dl.output, dl.envVars, dl.consumers);
  }

  return {
    ok: errors.length === 0,
    errors,
    summary: {
      cSources: compiledBySrc.size,
      compiledLibs: compiledByOut.size,
      prebuiltLibs: prebuiltNames.size,
      nativeHelpers: nativeHelpers.length,
      derivedLoaders: derivedLoaders.length,
    },
  };
}

function parseCliArgs(argv) {
  const out = { root: DEFAULT_ROOT };
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === "--root" && argv[i + 1]) out.root = path.resolve(argv[++i]);
  }
  return out;
}

if (process.argv[1] && fs.realpathSync(process.argv[1]) === fs.realpathSync(fileURLToPath(import.meta.url))) {
  const args = parseCliArgs(process.argv.slice(2));
  const res = checkNativeOutputs(args);
  if (!res.ok) {
    console.error(`✗ native-outputs 检出 ${res.errors.length} 处不一致：`);
    for (const e of res.errors) console.error("  - " + e);
    process.exit(1);
  }
  const s = res.summary;
  console.log(
    `PASS native-outputs (${s.cSources} C sources -> ${s.compiledLibs} compiled .so, ${s.prebuiltLibs} prebuilt [7zz], ${s.nativeHelpers} helper, ${s.derivedLoaders} loader)`,
  );
}
