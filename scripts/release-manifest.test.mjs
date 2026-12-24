// R-101（Q4=A）：双产物发布清单、OUT_APK 约定、校验和与双语文案离线合成夹具单测
// 绝对离线：绝不触碰真实发布、远端网络、git push 或打 tag
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import crypto from "node:crypto";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import {
  APK_CONTENT_TYPE,
  RELEASE_POLICY,
  RELEASE_TARGETS,
  buildReleaseManifest,
  computeFileDigest,
  defaultOutApkRelPath,
  formatReleaseBody,
  planReleaseUpload,
} from "./release-manifest.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "..");

function makeFakeApkBytes(tag) {
  // 合法 ZIP 本地文件头魔数 PK\x03\x04 + 区分不同产物的负载字节
  return Buffer.concat([
    Buffer.from([0x50, 0x4b, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00]),
    Buffer.from(`synthetic-apk-${tag}`, "utf8"),
  ]);
}

function sha256Hex(buf) {
  return crypto.createHash("sha256").update(buf).digest("hex");
}

function withTempFixture(fn) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-release-manifest-"));
  try {
    fs.mkdirSync(path.join(dir, "dist"), { recursive: true });
    return fn(dir);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
}

test("OUT_APK 命名约定：默认 28 -> dist/hachineo.apk，36 -> dist/hachineo-36.apk，非法值抛错", () => {
  assert.equal(defaultOutApkRelPath(), "dist/hachineo.apk");
  assert.equal(defaultOutApkRelPath(""), "dist/hachineo.apk");
  assert.equal(defaultOutApkRelPath(28), "dist/hachineo.apk");
  assert.equal(defaultOutApkRelPath("28"), "dist/hachineo.apk");
  assert.equal(defaultOutApkRelPath(36), "dist/hachineo-36.apk");
  assert.equal(defaultOutApkRelPath("36"), "dist/hachineo-36.apk");
  assert.equal(defaultOutApkRelPath(28, "codex"), "dist/codnexture.apk");
  assert.equal(defaultOutApkRelPath(36, "codex"), "dist/codnexture-36.apk");
  assert.throws(() => defaultOutApkRelPath(28, "bad"), /非法 ENGINE/);
  assert.throws(() => defaultOutApkRelPath(0), /非法 TARGET_SDK/);
  assert.throws(() => defaultOutApkRelPath("abc"), /非法 TARGET_SDK/);
  assert.deepEqual(
    RELEASE_TARGETS.map((t) => [t.targetSdk, t.assetName, t.relPath]),
    [
      [28, "hachineo.apk", "dist/hachineo.apk"],
      [36, "hachineo-36.apk", "dist/hachineo-36.apk"],
    ],
  );
});

test("正例：28/36 双件齐备且校验和与元数据一致时通过离线清单校验", () => {
  withTempFixture((rootDir) => {
    const b28 = makeFakeApkBytes("sdk28-v0.8.0");
    const b36 = makeFakeApkBytes("sdk36-v0.8.0");
    const p28 = path.join(rootDir, "dist/hachineo.apk");
    const p36 = path.join(rootDir, "dist/hachineo-36.apk");
    fs.writeFileSync(p28, b28);
    fs.writeFileSync(p36, b36);

    const manifest = buildReleaseManifest({
      rootDir,
      expectedChecksums: {
        "hachineo.apk": { sha256: sha256Hex(b28), size: b28.length },
        "hachineo-36.apk": sha256Hex(b36),
      },
      expectedMetadata: { pkg: "ha.chi.neo", versionName: "0.8.0", versionCode: 80 },
      inspectApk: (filePath, target) => ({
        pkg: "ha.chi.neo",
        name: "0.8.0",
        code: 80,
        sdk: filePath === p36 ? 36 : target.targetSdk,
      }),
    });

    assert.equal(manifest.policy, RELEASE_POLICY);
    assert.equal(manifest.assets.length, 2);
    assert.equal(manifest.byName["hachineo.apk"].sha256, sha256Hex(b28));
    assert.equal(manifest.byName["hachineo.apk"].size, b28.length);
    assert.equal(manifest.byName["hachineo.apk"].targetSdk, 28);
    assert.equal(manifest.byName["hachineo.apk"].contentType, APK_CONTENT_TYPE);
    assert.equal(manifest.byName["hachineo-36.apk"].sha256, sha256Hex(b36));
    assert.equal(manifest.byName["hachineo-36.apk"].size, b36.length);
    assert.equal(manifest.byName["hachineo-36.apk"].targetSdk, 36);
  });
});

test("Q4=A 反例：缺 28、缺 36、双缺、空文件、非 ZIP 文件均必报错", () => {
  withTempFixture((rootDir) => {
    const b28 = makeFakeApkBytes("only-28");
    const b36 = makeFakeApkBytes("only-36");
    const p28 = path.join(rootDir, "dist/hachineo.apk");
    const p36 = path.join(rootDir, "dist/hachineo-36.apk");

    // 1. 双缺
    assert.throws(
      () => buildReleaseManifest({ rootDir }),
      (err) => /hachineo\.apk/.test(err.message) && /hachineo-36\.apk/.test(err.message),
    );

    // 2. 只有 28、缺 36 必报错
    fs.writeFileSync(p28, b28);
    assert.throws(
      () => buildReleaseManifest({ rootDir }),
      /缺少必需发布产物 hachineo-36\.apk（targetSdk 36）/,
    );

    // 3. 只有 36、缺 28 必报错
    fs.rmSync(p28);
    fs.writeFileSync(p36, b36);
    assert.throws(
      () => buildReleaseManifest({ rootDir }),
      /缺少必需发布产物 hachineo\.apk（targetSdk 28）/,
    );

    // 4. 0 字节空文件必报错
    fs.writeFileSync(p28, Buffer.alloc(0));
    assert.throws(
      () => buildReleaseManifest({ rootDir }),
      /hachineo\.apk（targetSdk 28）校验失败：文件为空/,
    );

    // 5. 非 ZIP 魔数的假文件必报错
    fs.writeFileSync(p28, Buffer.from("NOT_A_ZIP_ARCHIVE", "utf8"));
    assert.throws(
      () => buildReleaseManifest({ rootDir }),
      /缺少有效 APK\/ZIP 文件头/,
    );
  });
});

test("Q4=A 禁后门反例：任何跳过单 target 的选项均显式拒绝", () => {
  withTempFixture((rootDir) => {
    fs.writeFileSync(path.join(rootDir, "dist/hachineo.apk"), makeFakeApkBytes("28"));
    fs.writeFileSync(path.join(rootDir, "dist/hachineo-36.apk"), makeFakeApkBytes("36"));
    for (const key of ["allowSingleTarget", "skipSdk36", "skipSdk28", "singleTarget", "onlyTarget", "optionalTargets"]) {
      assert.throws(
        () => buildReleaseManifest({ rootDir, [key]: true }),
        new RegExp(`违反 Q4=A 策略.*${key}`),
        `选项 ${key} 必须被硬拒绝`,
      );
    }
  });
});

test("校验和与元数据失败反例：sha256 不匹配、size 不匹配、缺校验和、targetSdk 错配、跨包版本漂移均必红", () => {
  withTempFixture((rootDir) => {
    const b28 = makeFakeApkBytes("28");
    const b36 = makeFakeApkBytes("36");
    fs.writeFileSync(path.join(rootDir, "dist/hachineo.apk"), b28);
    fs.writeFileSync(path.join(rootDir, "dist/hachineo-36.apk"), b36);
    const s28 = sha256Hex(b28);
    const s36 = sha256Hex(b36);

    // 1. 36 的 sha256 不匹配
    assert.throws(
      () => buildReleaseManifest({
        rootDir,
        expectedChecksums: { "hachineo.apk": s28, "hachineo-36.apk": "0".repeat(64) },
      }),
      /hachineo-36\.apk sha256 不匹配/,
    );

    // 2. 28 的字节大小不匹配
    assert.throws(
      () => buildReleaseManifest({
        rootDir,
        expectedChecksums: {
          "hachineo.apk": { sha256: s28, size: b28.length + 1 },
          "hachineo-36.apk": { sha256: s36, size: b36.length },
        },
      }),
      /hachineo\.apk 字节大小不匹配/,
    );

    // 3. expectedChecksums 漏配 36 或格式非法
    assert.throws(
      () => buildReleaseManifest({ rootDir, expectedChecksums: { "hachineo.apk": s28 } }),
      /期望校验和清单缺少 hachineo-36\.apk/,
    );
    assert.throws(
      () => buildReleaseManifest({ rootDir, expectedChecksums: { "hachineo.apk": "badhex", "hachineo-36.apk": s36 } }),
      /期望校验和格式非法/,
    );

    // 4. targetSdk 错配（36 文件实为 28）
    assert.throws(
      () => buildReleaseManifest({
        rootDir,
        inspectApk: () => ({ pkg: "ha.chi.neo", name: "0.8.0", code: 80, sdk: 28 }),
      }),
      /hachineo-36\.apk 的 targetSdk 为 28，应为 36/,
    );

    // 5. 双产物彼此 versionCode 不一致
    assert.throws(
      () => buildReleaseManifest({
        rootDir,
        inspectApk: (_fp, target) => ({
          pkg: "ha.chi.neo",
          name: "0.8.0",
          code: target.targetSdk === 28 ? 80 : 81,
          sdk: target.targetSdk,
        }),
      }),
      /双产物元数据不一致/,
    );
  });
});

test("双语文案与上传计划一致性：文案精确同步双产物名称与 SHA-256，绝不推断删除远端无关资产", () => {
  withTempFixture((rootDir) => {
    const b28 = makeFakeApkBytes("body-28");
    const b36 = makeFakeApkBytes("body-36");
    fs.writeFileSync(path.join(rootDir, "dist/hachineo.apk"), b28);
    fs.writeFileSync(path.join(rootDir, "dist/hachineo-36.apk"), b36);
    const manifest = buildReleaseManifest({ rootDir });

    const body = formatReleaseBody({
      manifest,
      repo: "chenshi723/hachineo",
      devkitTag: "devkit-v1.0.0",
      commit: "1234567890abcdef1234567890abcdef12345678",
      notesZh: "- 修复若干问题",
      notesEn: "- Fixed several issues",
    });

    const [zhPart, enPart] = body.split("\n\n---\n\n");
    assert.ok(zhPart && enPart, "双语文案必须由 --- 分隔中英两段");
    assert.match(zhPart, /\*\*简体中文\*\* · \[English\]\(#english\)/);
    assert.match(enPart, /^## English/m);
    for (const section of [zhPart, enPart]) {
      assert.ok(section.includes("`hachineo.apk`"), "双语文案均须包含 hachineo.apk");
      assert.ok(section.includes("`hachineo-36.apk`"), "双语文案均须包含 hachineo-36.apk");
      assert.ok(section.includes(manifest.byName["hachineo.apk"].sha256), "双语文案均须包含 28 的 sha256");
      assert.ok(section.includes(manifest.byName["hachineo-36.apk"].sha256), "双语文案均须包含 36 的 sha256");
      assert.ok(section.includes("devkit-v1.0.0"), "双语文案均须包含配套 devkit 链接");
      assert.ok(section.includes("1234567890abcdef1234567890abcdef12345678"), "双语文案均须包含源码提交");
    }

    // 传入缺件伪清单给 formatReleaseBody / planReleaseUpload 必报错
    const incompleteManifest = { policy: RELEASE_POLICY, assets: [manifest.assets[0]] };
    assert.throws(() => formatReleaseBody({ manifest: incompleteManifest, repo: "a/b", devkitTag: "d", commit: "c" }), /无效的发布清单/);
    assert.throws(() => planReleaseUpload({ manifest: incompleteManifest, existingAssets: [] }), /无效的发布清单/);

    // 上传计划：仅替换与本次上传同名的远端旧资产，绝不删除其他远端资产
    const existingAssets = [
      { name: "hachineo.apk", url: "https://example.invalid/assets/1" },
      { name: "hachineo-36.apk", url: "https://example.invalid/assets/2" },
      { name: "SHA256SUMS.txt", url: "https://example.invalid/assets/3" },
    ];
    const plan = planReleaseUpload({ manifest, existingAssets });
    assert.deepEqual(plan.uploads.map((u) => u.name), ["hachineo.apk", "hachineo-36.apk"]);
    assert.deepEqual(plan.replaceDeletes.map((a) => a.name), ["hachineo.apk", "hachineo-36.apk"]);
    assert.deepEqual(plan.untouchedRemoteAssets.map((a) => a.name), ["SHA256SUMS.txt"]);
  });
});

test("三脚本接线与语法契约：build.sh/ship.mjs/release.sh 统一 OUT_APK 与 Q4=A 清单，无缺件降级与远端推断删除", () => {
  const buildPath = path.join(REPO, "scripts/build.sh");
  const shipPath = path.join(REPO, "scripts/ship.mjs");
  const releasePath = path.join(REPO, "scripts/release.sh");
  const manifestPath = path.join(REPO, "scripts/release-manifest.mjs");

  assert.equal(spawnSync("sh", ["-n", buildPath], { encoding: "utf8" }).status, 0, "build.sh 语法必须通过");
  assert.equal(spawnSync("sh", ["-n", releasePath], { encoding: "utf8" }).status, 0, "release.sh 语法必须通过");
  assert.equal(spawnSync(process.execPath, ["--check", shipPath], { encoding: "utf8" }).status, 0, "ship.mjs 语法必须通过");
  assert.equal(spawnSync(process.execPath, ["--check", manifestPath], { encoding: "utf8" }).status, 0, "release-manifest.mjs 语法必须通过");

  const buildSrc = fs.readFileSync(buildPath, "utf8");
  const shipSrc = fs.readFileSync(shipPath, "utf8");
  const releaseSrc = fs.readFileSync(releasePath, "utf8");

  // 验证 build.sh 默认 OUT_APK 规则：离线在子 shell 仅抽取 OUT_APK 分支逻辑实跑（不触发任何构建）
  const outBlock = buildSrc.match(/OUT=\$ROOT\/dist\n([\s\S]*?)\n\[ -z "\$KS" \]/);
  assert.ok(outBlock, "build.sh 应包含默认 OUT_APK 推导逻辑");
  const evalOut = (envExtra) => {
    const env = { ...process.env };
    delete env.TARGET_SDK;
    delete env.OUT_APK;
    Object.assign(env, envExtra);
    const r = spawnSync("sh", ["-e", "-c", `ROOT=/repo; OUT=$ROOT/dist\n${outBlock[1]}\nprintf '%s' "$OUT_APK"`], {
      encoding: "utf8",
      env,
    });
    assert.equal(r.status, 0, r.stderr);
    return r.stdout;
  };
  assert.equal(evalOut({}), "/repo/dist/hachineo.apk");
  assert.equal(evalOut({ TARGET_SDK: "28" }), "/repo/dist/hachineo.apk");
  assert.equal(evalOut({ TARGET_SDK: "36" }), "/repo/dist/hachineo-36.apk");
  assert.equal(evalOut({ ENGINE: "codex" }), "/repo/dist/codnexture.apk");
  assert.equal(evalOut({ ENGINE: "codex", TARGET_SDK: "36" }), "/repo/dist/codnexture-36.apk");
  assert.equal(evalOut({ TARGET_SDK: "36", OUT_APK: "/tmp/custom.apk" }), "/tmp/custom.apk");

  // ship.mjs：导入共享模块且不再覆写默认文件后 rename
  assert.match(shipSrc, /from\s+["']\.\/release-manifest\.mjs["']/);
  assert.doesNotMatch(shipSrc, /fs\.renameSync\(\s*APK\s*,\s*APK36\s*\)/, "ship.mjs 不应再靠 renameSync(APK, APK36) 改名");
  assert.match(shipSrc, /TARGET_SDK:\s*"36",\s*OUT_APK:\s*APK36/, "ship.mjs 构建 36 应显式传递 OUT_APK");

  // release.sh：调用共享模块、双件均须存在、不存在缺 36 放行或推断删除远端 36 资产
  assert.match(releaseSrc, /scripts\/release-manifest\.mjs/);
  assert.match(releaseSrc, /\[ -s "\$APK" \]/);
  assert.match(releaseSrc, /\[ -s "\$APK36" \]/);
  assert.doesNotMatch(releaseSrc, /if\s*\(\s*!SHA36\s*\)/, "release.sh 严禁保留缺 36 时删除远端资产分支");
  assert.doesNotMatch(releaseSrc, /没打出来就只发 28/, "release.sh 严禁保留单产物静默降级注释或逻辑");

  // computeFileDigest 独立校验
  withTempFixture((dir) => {
    const f = path.join(dir, "sample.apk");
    const bytes = makeFakeApkBytes("digest");
    fs.writeFileSync(f, bytes);
    const d = computeFileDigest(f, { requireZipHeader: true });
    assert.equal(d.size, bytes.length);
    assert.equal(d.sha256, sha256Hex(bytes));
  });
});
