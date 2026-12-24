#!/usr/bin/env node
// ─────────────────────────────────────────────────────────────────────
//  release-manifest.mjs —— 双目标 APK（targetSdk 28 / 36）离线发布清单、校验和与双语文案共享模块
//
//  规则（Q4=A）：
//  - 正式发布强制要求 targetSdk 28（dist/hachineo.apk）与 targetSdk 36（dist/hachineo-36.apk）双产物齐备并通过校验；
//  - 缺件、空文件、非 ZIP/APK、FUSE 大小漂移、校验和失配或元数据不一致均显式报错；
//  - 严禁由本地缺失推断删除远端资产；严禁默认或隐式跳过单 target 后门；
//  - 本模块纯离线，不触碰任何远端网络、git push、打 tag 或真实发布动作。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";

export const RELEASE_POLICY = "Q4=A:dual-target-required";
export const APK_CONTENT_TYPE = "application/vnd.android.package-archive";
const SHA256_RE = /^[0-9a-f]{64}$/;
const DISALLOWED_SKIP_OPTS = [
  "allowSingleTarget",
  "skipSdk36",
  "skipSdk28",
  "singleTarget",
  "onlyTarget",
  "optionalTargets",
];

export const RELEASE_TARGETS = Object.freeze([
  Object.freeze({
    id: "sdk28",
    targetSdk: 28,
    assetName: "hachineo.apk",
    relPath: "dist/hachineo.apk",
    contentType: APK_CONTENT_TYPE,
  }),
  Object.freeze({
    id: "sdk36",
    targetSdk: 36,
    assetName: "hachineo-36.apk",
    relPath: "dist/hachineo-36.apk",
    contentType: APK_CONTENT_TYPE,
  }),
]);

export const RELEASE_TARGETS_BY_ENGINE = Object.freeze({
  agy: RELEASE_TARGETS,
  codex: Object.freeze([
    Object.freeze({
      id: "sdk28",
      targetSdk: 28,
      assetName: "codnexture.apk",
      relPath: "dist/codnexture.apk",
      contentType: APK_CONTENT_TYPE,
    }),
    Object.freeze({
      id: "sdk36",
      targetSdk: 36,
      assetName: "codnexture-36.apk",
      relPath: "dist/codnexture-36.apk",
      contentType: APK_CONTENT_TYPE,
    }),
  ]),
});

export function releaseTargetsFor(engine = "agy") {
  const key = String(engine || "agy").trim().toLowerCase();
  const targets = RELEASE_TARGETS_BY_ENGINE[key];
  if (!targets) throw new Error(`非法 ENGINE：${engine}（仅支持 agy | codex）`);
  return targets;
}

/** 统一 build.sh / ship.mjs / release.sh 的默认 OUT_APK 相对路径约定 */
export function defaultOutApkRelPath(targetSdk = 28, engine = "agy") {
  const key = String(engine || "agy").trim().toLowerCase();
  if (!RELEASE_TARGETS_BY_ENGINE[key]) {
    throw new Error(`非法 ENGINE：${engine}（仅支持 agy | codex）`);
  }
  const base = key === "codex" ? "codnexture" : "hachineo";
  if (targetSdk === undefined || targetSdk === null || String(targetSdk).trim() === "") {
    return `dist/${base}.apk`;
  }
  const sdk = Number(targetSdk);
  if (!Number.isInteger(sdk) || sdk <= 0) {
    throw new Error(`非法 TARGET_SDK：${targetSdk}`);
  }
  return sdk === 36 ? `dist/${base}-36.apk` : `dist/${base}.apk`;
}

function hasZipLocalHeader(buf) {
  return buf.length >= 4
    && buf[0] === 0x50
    && buf[1] === 0x4b
    && buf[2] === 0x03
    && buf[3] === 0x04;
}

/** 离线计算单个文件 SHA-256 与字节大小（含 FUSE stat 一致性与可选 ZIP 魔数校验） */
export function computeFileDigest(filePath, { requireZipHeader = false } = {}) {
  if (!filePath || typeof filePath !== "string") {
    throw new Error("文件路径不能为空");
  }
  if (!fs.existsSync(filePath)) {
    throw new Error(`文件不存在：${filePath}`);
  }
  const st = fs.statSync(filePath);
  if (!st.isFile()) {
    throw new Error(`不是普通文件：${filePath}`);
  }
  if (st.size <= 0) {
    throw new Error(`文件为空（0 字节）：${filePath}`);
  }
  const buf = fs.readFileSync(filePath);
  if (buf.length !== st.size) {
    throw new Error(`文件 stat 大小（${st.size}）与实际字节数（${buf.length}）不一致（FUSE 漂移）：${filePath}`);
  }
  if (requireZipHeader && !hasZipLocalHeader(buf)) {
    throw new Error(`文件缺少有效 APK/ZIP 文件头（PK\\x03\\x04）：${filePath}`);
  }
  const sha256 = crypto.createHash("sha256").update(buf).digest("hex");
  return Object.freeze({ size: buf.length, sha256 });
}

function normalizeExpectedChecksum(name, entry) {
  if (typeof entry === "string") {
    const sha256 = entry.trim().toLowerCase();
    if (!SHA256_RE.test(sha256)) {
      throw new Error(`期望校验和格式非法（${name}）：${entry}`);
    }
    return { sha256, size: undefined };
  }
  if (entry && typeof entry === "object") {
    const sha256 = String(entry.sha256 || "").trim().toLowerCase();
    if (!SHA256_RE.test(sha256)) {
      throw new Error(`期望校验和格式非法（${name}）：${entry.sha256}`);
    }
    const size = entry.size === undefined ? undefined : Number(entry.size);
    if (size !== undefined && (!Number.isInteger(size) || size <= 0)) {
      throw new Error(`期望字节数非法（${name}）：${entry.size}`);
    }
    return { sha256, size };
  }
  throw new Error(`缺少期望校验和条目：${name}`);
}

/**
 * 离线构建并强校验 Q4=A 双产物发布清单（targetSdk 28 + 36）。
 * 任一产物缺失、为空、非 ZIP、校验和失配或元数据不一致均直接抛出明确错误。
 */
export function buildReleaseManifest(opts = {}) {
  for (const key of DISALLOWED_SKIP_OPTS) {
    if (opts && opts[key]) {
      throw new Error(`违反 Q4=A 策略（${RELEASE_POLICY}）：正式发布强制要求 targetSdk 28/36 双产物齐全，禁止使用 ${key}`);
    }
  }
  const engine = String(opts.engine || "agy").trim().toLowerCase();
  const targets = releaseTargetsFor(engine);
  const rootDir = opts.rootDir ? path.resolve(opts.rootDir) : process.cwd();
  const assetPaths = opts.assetPaths || null;
  const requireZipHeader = opts.requireZipHeader !== false;
  const expectedChecksums = opts.expectedChecksums || null;
  const expectedMetadata = opts.expectedMetadata || null;
  const inspectApk = typeof opts.inspectApk === "function" ? opts.inspectApk : null;

  const problems = [];
  const assets = [];
  const byName = {};

  for (const target of targets) {
    const filePath = assetPaths && Object.prototype.hasOwnProperty.call(assetPaths, target.assetName)
      ? path.resolve(assetPaths[target.assetName])
      : path.join(rootDir, target.relPath);

    if (!fs.existsSync(filePath)) {
      problems.push(`缺少必需发布产物 ${target.assetName}（targetSdk ${target.targetSdk}）：${filePath}`);
      continue;
    }

    let digest;
    try {
      digest = computeFileDigest(filePath, { requireZipHeader });
    } catch (e) {
      problems.push(`${target.assetName}（targetSdk ${target.targetSdk}）校验失败：${e.message}`);
      continue;
    }

    if (expectedChecksums) {
      if (!Object.prototype.hasOwnProperty.call(expectedChecksums, target.assetName)) {
        problems.push(`期望校验和清单缺少 ${target.assetName}`);
      } else {
        try {
          const want = normalizeExpectedChecksum(target.assetName, expectedChecksums[target.assetName]);
          if (digest.sha256 !== want.sha256) {
            problems.push(`${target.assetName} sha256 不匹配：实际 ${digest.sha256} ≠ 期望 ${want.sha256}`);
          }
          if (want.size !== undefined && digest.size !== want.size) {
            problems.push(`${target.assetName} 字节大小不匹配：实际 ${digest.size} ≠ 期望 ${want.size}`);
          }
        } catch (e) {
          problems.push(e.message);
        }
      }
    }

    let meta = null;
    if (inspectApk) {
      try {
        meta = inspectApk(filePath, target);
      } catch (e) {
        problems.push(`${target.assetName} 元数据检查失败：${e.message}`);
      }
      if (meta) {
        if (meta.sdk !== target.targetSdk) {
          problems.push(`${target.assetName} 的 targetSdk 为 ${meta.sdk}，应为 ${target.targetSdk}`);
        }
        if (expectedMetadata) {
          if (expectedMetadata.pkg && meta.pkg !== expectedMetadata.pkg) {
            problems.push(`${target.assetName} 的包名为 ${meta.pkg}，应为 ${expectedMetadata.pkg}`);
          }
          if (expectedMetadata.versionName && meta.name !== expectedMetadata.versionName) {
            problems.push(`${target.assetName} 的版本名为 ${meta.name}，应为 ${expectedMetadata.versionName}`);
          }
          if (expectedMetadata.versionCode !== undefined && meta.code !== expectedMetadata.versionCode) {
            problems.push(`${target.assetName} 的 versionCode 为 ${meta.code}，应为 ${expectedMetadata.versionCode}`);
          }
        }
      }
    }

    const record = Object.freeze({
      id: target.id,
      targetSdk: target.targetSdk,
      assetName: target.assetName,
      relPath: target.relPath,
      filePath,
      size: digest.size,
      sha256: digest.sha256,
      contentType: target.contentType,
      ...(meta ? { meta: Object.freeze({ ...meta }) } : {}),
    });
    assets.push(record);
    byName[target.assetName] = record;
  }

  // 双产物元数据交叉一致性：28 与 36 必须同包名、同版本名、同 versionCode
  if (assets.length === targets.length && assets.every((a) => a.meta)) {
    const [a28, a36] = assets;
    if (a28.meta.pkg !== a36.meta.pkg || a28.meta.name !== a36.meta.name || a28.meta.code !== a36.meta.code) {
      problems.push(
        `双产物元数据不一致：${a28.assetName}=${a28.meta.pkg} ${a28.meta.name}(${a28.meta.code}) vs ${a36.assetName}=${a36.meta.pkg} ${a36.meta.name}(${a36.meta.code})`,
      );
    }
  }

  if (problems.length > 0) {
    throw new Error(`发布产物清单校验未通过（${RELEASE_POLICY}）：\n  - ${problems.join("\n  - ")}`);
  }

  return Object.freeze({
    policy: RELEASE_POLICY,
    engine,
    assets: Object.freeze(assets),
    byName: Object.freeze(byName),
  });
}

function assertValidManifest(manifest) {
  const targets = releaseTargetsFor(manifest?.engine || "agy");
  if (!manifest || !Array.isArray(manifest.assets) || manifest.assets.length !== targets.length) {
    throw new Error(`无效的发布清单（要求全部 ${targets.length} 个 targetSdk 产物：28/36）`);
  }
  for (let i = 0; i < targets.length; i++) {
    const want = targets[i];
    const got = manifest.assets[i];
    if (!got || got.assetName !== want.assetName || got.targetSdk !== want.targetSdk) {
      throw new Error(`发布清单顺序或资产名漂移：索引 ${i} 期望 ${want.assetName}（sdk ${want.targetSdk}）`);
    }
    if (!SHA256_RE.test(String(got.sha256 || ""))) {
      throw new Error(`发布清单缺少合法 sha256：${got.assetName}`);
    }
    if (!Number.isInteger(got.size) || got.size <= 0) {
      throw new Error(`发布清单缺少合法字节大小：${got.assetName}`);
    }
  }
  return manifest.assets;
}

/** 构造与双产物上传清单 100% 一致的中英双语 Release 正文 */
export function formatReleaseBody({ manifest, engine, repo, devkitTag, commit, notesZh = "", notesEn = "" } = {}) {
  const [a28, a36] = assertValidManifest(manifest);
  const resolvedEngine = String(engine || manifest.engine || "agy").trim().toLowerCase();
  releaseTargetsFor(resolvedEngine);
  const cleanRepo = String(repo || "").trim();
  const cleanDevkit = String(devkitTag || "").trim();
  const cleanCommit = String(commit || "").trim();
  if (!cleanRepo) throw new Error("formatReleaseBody 缺少 repo");
  if (!cleanDevkit) throw new Error("formatReleaseBody 缺少 devkitTag");
  if (!cleanCommit) throw new Error("formatReleaseBody 缺少 commit");

  const zhBlock = String(notesZh || "").trim();
  const enBlock = String(notesEn || "").trim();
  const devkitLink = `[${cleanDevkit}](https://github.com/${cleanRepo}/releases/tag/${cleanDevkit})`;
  const cliLabel = resolvedEngine === "codex"
    ? "OpenAI Codex CLI (`codex`)"
    : "Antigravity CLI (`agy`)";

  const zhVerifyLines = [
    `- \`${a28.assetName}\` sha256：\`${a28.sha256}\``,
    `- \`${a36.assetName}\`（targetSdk ${a36.targetSdk}）sha256：\`${a36.sha256}\``,
    `- 配套开发工具包：${devkitLink}`,
    `- 源码提交：${cleanCommit}`,
  ];
  const enVerifyLines = [
    `- \`${a28.assetName}\` sha256: \`${a28.sha256}\``,
    `- \`${a36.assetName}\` (targetSdk ${a36.targetSdk}) sha256: \`${a36.sha256}\``,
    `- Matching toolchain: ${devkitLink}`,
    `- Source commit: ${cleanCommit}`,
  ];

  const zhSection = [
    "**简体中文** · [English](#english)",
    "",
    ...(zhBlock ? [zhBlock, ""] : []),
    "### 安装",
    `下载 \`${a28.assetName}\` 安装（系统提示「与此版本的安卓不兼容」、装不上时，改装 \`${a36.assetName}\`）。首次打开勾选要装的工具包模块（断点续传），再自动安装官方 ${cliLabel}。`,
    "",
    "### 校验",
    ...zhVerifyLines,
  ].join("\n");

  const enSection = [
    "## English",
    "",
    ...(enBlock ? [enBlock, ""] : []),
    "### Install",
    `Download and install \`${a28.assetName}\` (if Android says it isn’t compatible and won’t install it, use \`${a36.assetName}\` instead). On first launch pick toolchain modules (resumable), then the official ${cliLabel} is installed automatically.`,
    "",
    "### Verification",
    ...enVerifyLines,
  ].join("\n");

  return `${zhSection}\n\n---\n\n${enSection}`;
}

/**
 * 离线生成 Release 上传与同名替换计划：
 * - 始终上传 Q4=A 规定的全部双目标产物（hachineo.apk + hachineo-36.apk）；
 * - 仅将与本次上传清单同名的远端旧资产列为 replaceDeletes，绝不因本地缺件推断删除任何远端资产。
 */
export function planReleaseUpload({ manifest, existingAssets = [] } = {}) {
  const assets = assertValidManifest(manifest);
  const uploads = Object.freeze(assets.map((a) => Object.freeze({
    name: a.assetName,
    filePath: a.filePath,
    contentType: a.contentType,
    size: a.size,
    sha256: a.sha256,
    targetSdk: a.targetSdk,
  })));
  const uploadNames = new Set(uploads.map((u) => u.name));
  const replaceDeletes = [];
  const untouchedRemoteAssets = [];
  for (const remote of Array.isArray(existingAssets) ? existingAssets : []) {
    if (!remote || typeof remote !== "object") continue;
    if (uploadNames.has(remote.name)) replaceDeletes.push(remote);
    else untouchedRemoteAssets.push(remote);
  }
  return Object.freeze({
    policy: manifest.policy,
    uploads,
    replaceDeletes: Object.freeze(replaceDeletes),
    untouchedRemoteAssets: Object.freeze(untouchedRemoteAssets),
  });
}
