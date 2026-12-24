// M-23（C2-04 / C5-01 / C5-14 / RED-C-07）：Codnexture + HachiNeo 双产品发布流水线、CI、静态清单、镜像巡检、DevBridge 门禁与 Issue 模板回归测试
import { test } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { execFileSync, spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

import {
  buildReleaseManifest,
  defaultOutApkRelPath,
  formatReleaseBody,
  planReleaseUpload,
  releaseTargetsFor,
} from "../../scripts/release-manifest.mjs";
import { APP_ASSET_NAMES, DEFAULT_REPO, compactReleases, parseFeedArgs, resolveOutDir, validateRepo } from "../../scripts/releases-feed.mjs";
import {
  APK_ASSET_RE,
  CODEX_MANIFEST_URL,
  RELEASE_REPOS,
  classifyReleaseApkAssets,
  classifyRepoReleaseAssets,
  validateSignedFeedPayload,
} from "../../scripts/check-mirrors.mjs";
import {
  mergeChangelogLanguage,
  parseChangelogArgs,
  resolveChangelogConfig,
  splitReleaseBody,
} from "../../scripts/changelog.mjs";
import {
  DEFAULT_CERT_PREFIX_BY_ENGINE,
  SHARED_CONTRACT_SUITES,
  checkApkIsolation,
  expectedStatusEngineFor,
  parseReleaseGateArgs,
  prebuildSuitesFor,
} from "../../scripts/release-gate.mjs";
import { engineProfile } from "../gw/engine-catalog.mjs";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
const readRepo = (rel) => fs.readFileSync(path.join(ROOT, rel), "utf8");

function makeFakeApkBytes(tag) {
  return Buffer.concat([
    Buffer.from([0x50, 0x4b, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00]),
    Buffer.from(`synthetic-apk-${tag}`, "utf8"),
  ]);
}

function sha256Hex(buf) {
  return crypto.createHash("sha256").update(buf).digest("hex");
}

function withTempDir(prefix, fn) {
  const base = process.env.CCAPP_TMP || os.tmpdir();
  const dir = fs.mkdtempSync(path.join(base, prefix));
  try {
    return fn(dir);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
}

/** 构造标准无压缩（method=0）ZIP/APK 字节流，供 verify-apk-no-devbridge.mjs 实跑测试 */
function buildStoredZip(entries) {
  const localParts = [];
  const centralParts = [];
  let offset = 0;

  for (const { name, data } of entries) {
    const nameBuf = Buffer.from(name, "utf8");
    const dataBuf = Buffer.isBuffer(data) ? data : Buffer.from(data);

    const local = Buffer.alloc(30 + nameBuf.length);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(20, 4);
    local.writeUInt16LE(0, 6);
    local.writeUInt16LE(0, 8); // store
    local.writeUInt32LE(dataBuf.length, 18);
    local.writeUInt32LE(dataBuf.length, 22);
    local.writeUInt16LE(nameBuf.length, 26);
    local.writeUInt16LE(0, 28);
    nameBuf.copy(local, 30);

    const central = Buffer.alloc(46 + nameBuf.length);
    central.writeUInt32LE(0x02014b50, 0);
    central.writeUInt16LE(20, 4);
    central.writeUInt16LE(20, 6);
    central.writeUInt16LE(0, 8);
    central.writeUInt16LE(0, 10); // store
    central.writeUInt32LE(dataBuf.length, 20);
    central.writeUInt32LE(dataBuf.length, 24);
    central.writeUInt16LE(nameBuf.length, 28);
    central.writeUInt16LE(0, 30);
    central.writeUInt16LE(0, 32);
    central.writeUInt32LE(offset, 42);
    nameBuf.copy(central, 46);

    localParts.push(local, dataBuf);
    centralParts.push(central);
    offset += local.length + dataBuf.length;
  }

  const cdBuf = Buffer.concat(centralParts);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(entries.length, 8);
  eocd.writeUInt16LE(entries.length, 10);
  eocd.writeUInt32LE(cdBuf.length, 12);
  eocd.writeUInt32LE(offset, 16);
  eocd.writeUInt16LE(0, 20);

  return Buffer.concat([...localParts, cdBuf, eocd]);
}

function encodeUleb128(n) {
  const bytes = [];
  let v = n >>> 0;
  do {
    let b = v & 0x7f;
    v >>>= 7;
    if (v !== 0) b |= 0x80;
    bytes.push(b);
  } while (v !== 0);
  return Buffer.from(bytes);
}

/** 构造最小合法 DEX（含 dex\n 魔数与可被 readDexStrings 解析的 string_ids 表） */
function buildMinimalDex(strings) {
  const headerSize = 0x70;
  const stringIdsOff = headerSize;
  const stringDataStart = stringIdsOff + strings.length * 4;
  const dataChunks = [];
  const offsets = [];
  let curOff = stringDataStart;

  for (const s of strings) {
    offsets.push(curOff);
    const utf8 = Buffer.from(s, "utf8");
    const lenBuf = encodeUleb128(s.length);
    const item = Buffer.concat([lenBuf, utf8, Buffer.from([0x00])]);
    dataChunks.push(item);
    curOff += item.length;
  }

  const header = Buffer.alloc(headerSize);
  Buffer.from("dex\n035\0", "ascii").copy(header, 0);
  header.writeUInt32LE(curOff, 0x20); // file_size
  header.writeUInt32LE(headerSize, 0x24); // header_size
  header.writeUInt32LE(0x12345678, 0x28); // endian_tag
  header.writeUInt32LE(strings.length, 0x38); // string_ids_size
  header.writeUInt32LE(strings.length ? stringIdsOff : 0, 0x3c); // string_ids_off

  const idTable = Buffer.alloc(strings.length * 4);
  for (let i = 0; i < offsets.length; i++) {
    idTable.writeUInt32LE(offsets[i], i * 4);
  }

  return Buffer.concat([header, idTable, ...dataChunks]);
}

// ── 1. release-manifest.mjs（Codnexture 双目标清单、中英双语 CLI 文案与跨产品上传计划）──
test("release-manifest: engine=codex 产出 codnexture 双包清单、渲染 OpenAI Codex CLI 文案且不删除 hachineo 资产", () => {
  assert.deepEqual(
    releaseTargetsFor("codex").map((t) => [t.targetSdk, t.assetName, t.relPath]),
    [
      [28, "codnexture.apk", "dist/codnexture.apk"],
      [36, "codnexture-36.apk", "dist/codnexture-36.apk"],
    ],
  );
  assert.equal(defaultOutApkRelPath(28, "codex"), "dist/codnexture.apk");
  assert.equal(defaultOutApkRelPath(36, "codex"), "dist/codnexture-36.apk");

  withTempDir("codex-manifest-", (rootDir) => {
    fs.mkdirSync(path.join(rootDir, "dist"), { recursive: true });
    const b28 = makeFakeApkBytes("codex-28");
    const b36 = makeFakeApkBytes("codex-36");
    const p28 = path.join(rootDir, "dist/codnexture.apk");
    const p36 = path.join(rootDir, "dist/codnexture-36.apk");
    fs.writeFileSync(p28, b28);

    // Q4=A：缺 codnexture-36.apk 必报错
    assert.throws(
      () => buildReleaseManifest({ rootDir, engine: "codex" }),
      /缺少必需发布产物 codnexture-36\.apk（targetSdk 36）/,
    );

    fs.writeFileSync(p36, b36);

    // 包名错配（把 HachiNeo 包当 Codnexture 发）必报错
    assert.throws(
      () => buildReleaseManifest({
        rootDir,
        engine: "codex",
        expectedMetadata: { pkg: "ha.chi.codnexture", versionName: "0.3.5", versionCode: 95 },
        inspectApk: (_fp, target) => ({ pkg: "ha.chi.neo", name: "0.3.5", code: 95, sdk: target.targetSdk }),
      }),
      /codnexture\.apk 的包名为 ha\.chi\.neo，应为 ha\.chi\.codnexture/,
    );

    const manifest = buildReleaseManifest({
      rootDir,
      engine: "codex",
      expectedChecksums: {
        "codnexture.apk": { sha256: sha256Hex(b28), size: b28.length },
        "codnexture-36.apk": { sha256: sha256Hex(b36), size: b36.length },
      },
      expectedMetadata: { pkg: "ha.chi.codnexture", versionName: "0.3.5", versionCode: 95 },
      inspectApk: (_fp, target) => ({ pkg: "ha.chi.codnexture", name: "0.3.5", code: 95, sdk: target.targetSdk }),
    });

    assert.equal(manifest.engine, "codex");
    assert.deepEqual(manifest.assets.map((a) => a.assetName), ["codnexture.apk", "codnexture-36.apk"]);

    // 仅传 manifest（不显式传 engine）即可按 manifest.engine 渲染 OpenAI Codex CLI 文案
    const body = formatReleaseBody({
      manifest,
      repo: "chenshi723/hachineo",
      devkitTag: "devkit-v1.2.3",
      commit: "abcdef0123456789abcdef0123456789abcdef01",
      notesZh: "- Codnexture 更新",
      notesEn: "- Codnexture updates",
    });
    const [zhPart, enPart] = body.split("\n\n---\n\n");
    assert.ok(zhPart && enPart);
    assert.ok(zhPart.includes("再自动安装官方 OpenAI Codex CLI (`codex`)"), "中文安装段应写 OpenAI Codex CLI (`codex`)");
    assert.ok(enPart.includes("then the official OpenAI Codex CLI (`codex`) is installed automatically"), "英文安装段应写 OpenAI Codex CLI (`codex`)");
    assert.doesNotMatch(body, /Antigravity CLI/);
    assert.ok(zhPart.includes("`codnexture.apk`") && zhPart.includes("`codnexture-36.apk`"));
    assert.ok(enPart.includes("`codnexture.apk`") && enPart.includes("`codnexture-36.apk`"));
    assert.ok(body.includes(sha256Hex(b28)) && body.includes(sha256Hex(b36)));

    // 上传 codnexture*.apk 到已有 hachineo*.apk 的同 tag Release：只替换同名 codnexture，绝不删 hachineo
    const plan = planReleaseUpload({
      manifest,
      existingAssets: [
        { name: "hachineo.apk", url: "https://example.invalid/assets/1" },
        { name: "hachineo-36.apk", url: "https://example.invalid/assets/2" },
        { name: "codnexture.apk", url: "https://example.invalid/assets/3" },
        { name: "SHA256SUMS.txt", url: "https://example.invalid/assets/4" },
      ],
    });
    assert.deepEqual(plan.uploads.map((u) => u.name), ["codnexture.apk", "codnexture-36.apk"]);
    assert.deepEqual(plan.replaceDeletes.map((a) => a.name), ["codnexture.apk"]);
    assert.deepEqual(plan.untouchedRemoteAssets.map((a) => a.name), ["hachineo.apk", "hachineo-36.apk", "SHA256SUMS.txt"]);

    // 对照：agy 清单仍保持 Antigravity CLI (`agy`)
    fs.writeFileSync(path.join(rootDir, "dist/hachineo.apk"), makeFakeApkBytes("agy-28"));
    fs.writeFileSync(path.join(rootDir, "dist/hachineo-36.apk"), makeFakeApkBytes("agy-36"));
    const agyManifest = buildReleaseManifest({ rootDir, engine: "agy" });
    const agyBody = formatReleaseBody({
      manifest: agyManifest,
      repo: "chenshi723/hachineo",
      devkitTag: "devkit-v1.2.3",
      commit: "abcdef0123456789abcdef0123456789abcdef01",
    });
    assert.ok(agyBody.includes("再自动安装官方 Antigravity CLI (`agy`)"));
    assert.ok(agyBody.includes("then the official Antigravity CLI (`agy`) is installed automatically"));
    assert.doesNotMatch(agyBody, /OpenAI Codex CLI/);
  });
});

// ── 2. releases-feed.mjs（保留全部 4 个双产品 APK 资产并剔除无关资产）──
test("releases-feed: APP_ASSET_NAMES 与 compactReleases 保留 4 个双产品 APK 并拒绝无关资产", () => {
  assert.deepEqual(
    [...APP_ASSET_NAMES].sort(),
    ["codnexture-36.apk", "codnexture.apk", "hachineo-36.apk", "hachineo.apk"],
  );

  const compacted = compactReleases([
    {
      tag_name: "v0.3.5",
      draft: false,
      prerelease: false,
      assets: [
        { name: "hachineo.apk", size: 1001, digest: "sha256:aaa", browser_download_url: "https://example.invalid/hachineo.apk" },
        { name: "hachineo-36.apk", size: 1002, digest: "sha256:bbb", browser_download_url: "https://example.invalid/hachineo-36.apk" },
        { name: "codnexture.apk", size: 1003, digest: "sha256:ccc", browser_download_url: "https://example.invalid/codnexture.apk" },
        { name: "codnexture-36.apk", size: 1004, digest: "sha256:ddd", browser_download_url: "https://example.invalid/codnexture-36.apk" },
        { name: "SHA256SUMS.txt", size: 99, digest: "", browser_download_url: "https://example.invalid/SHA256SUMS.txt" },
        { name: "codnexture-debug.apk", size: 888, digest: "", browser_download_url: "https://example.invalid/codnexture-debug.apk" },
        { name: "notes.md", size: 42, digest: "", browser_download_url: "https://example.invalid/notes.md" },
      ],
    },
    { tag_name: "v0.3.6", draft: true, prerelease: false, assets: [{ name: "codnexture.apk", size: 1 }] },
    { tag_name: "devkit-v1.0.0", draft: false, prerelease: false, assets: [{ name: "devkit.tar.zst", size: 500 }] },
    { tag_name: "components", draft: false, prerelease: false, assets: [{ name: "components.json", size: 50 }] },
  ]);

  assert.equal(compacted.length, 2);
  assert.equal(compacted[0].tag_name, "v0.3.5");
  assert.deepEqual(
    compacted[0].assets.map((a) => a.name),
    ["hachineo.apk", "hachineo-36.apk", "codnexture.apk", "codnexture-36.apk"],
  );
  assert.equal(compacted[1].tag_name, "devkit-v1.0.0");
  assert.deepEqual(compacted[1].assets, []);
});

test("releases-feed: --repo 校验、--out-dir 隔离（非默认仓绝不污染 hachineo-unified/releases/）与参数解析", () => {
  assert.equal(DEFAULT_REPO, "chenshi723/hachineo");
  assert.equal(validateRepo("chenshi723/codnexture"), "chenshi723/codnexture");
  assert.equal(validateRepo("owner-1.x/repo_2.y"), "owner-1.x/repo_2.y");
  for (const bad of ["", "noshash", "a/b/c", "../evil", "a/..", "a/b;rm", "chenshi723/cod nexture"]) {
    assert.throws(() => validateRepo(bad), /非法 --repo 格式/);
  }

  // 默认仓写到 ROOT/releases；非默认仓未传 --out-dir 时落到 tmpDir（绝不覆盖 ROOT/releases）
  assert.equal(resolveOutDir("chenshi723/hachineo", undefined, "/repo", "/tmp"), path.join("/repo", "releases"));
  const codexDefaultOut = resolveOutDir("chenshi723/codnexture", undefined, "/repo", "/tmp");
  assert.equal(codexDefaultOut, path.join("/tmp", "releases-feed-chenshi723_codnexture"));
  assert.notEqual(codexDefaultOut, path.join("/repo", "releases"));
  assert.equal(resolveOutDir("chenshi723/codnexture", "/custom/out", "/repo", "/tmp"), path.resolve("/custom/out"));
  assert.throws(() => resolveOutDir("chenshi723/codnexture", "   ", "/repo", "/tmp"), /--out-dir 不能为空/);

  const parsedDefault = parseFeedArgs(["--dry"]);
  assert.equal(parsedDefault.repo, "chenshi723/hachineo");
  assert.equal(parsedDefault.dry, true);
  assert.equal(parsedDefault.outDirOpt, undefined);

  const parsedCodex = parseFeedArgs(["--repo", "chenshi723/codnexture", "--out-dir=/tmp/cx-feed", "--input", "in.json"]);
  assert.equal(parsedCodex.repo, "chenshi723/codnexture");
  assert.equal(parsedCodex.outDirOpt, "/tmp/cx-feed");
  assert.equal(parsedCodex.inputFile, "in.json");

  assert.throws(() => parseFeedArgs(["--repo", "bad repo"]), /非法 --repo 格式/);
  assert.throws(() => parseFeedArgs(["--repo"]), /缺少取值/);
  assert.throws(() => parseFeedArgs(["--unknown-flag"]), /未知参数/);

  // CLI 对非法 --repo 必须在读私钥前直接失败
  const badCli = spawnSync(process.execPath, [path.join(ROOT, "scripts/releases-feed.mjs"), "--repo", "bad/repo/extra", "--dry"], {
    cwd: ROOT,
    encoding: "utf8",
  });
  assert.notEqual(badCli.status, 0);
  assert.match(badCli.stderr, /非法 --repo 格式/);
});

// ── 3. verify-apk-no-devbridge.mjs（实跑合成 APK/ZIP 与最小 DEX 拦截 ha.chi.codnexture devbridge）──
test("verify-apk-no-devbridge: 放行洁净 Codnexture APK，拒绝 Manifest 或 DEX 中含 ha.chi.codnexture devbridge / permission.DEV_BRIDGE", () => {
  const verifier = path.join(ROOT, "scripts/verify-apk-no-devbridge.mjs");
  const runVerifier = (apkPath) => spawnSync(process.execPath, [verifier, apkPath, "/nonexistent-aapt2-bin"], {
    cwd: ROOT,
    encoding: "utf8",
  });

  withTempDir("verify-codex-apk-", (dir) => {
    const cleanManifest = Buffer.from("package=ha.chi.codnexture;activity=ha.chi.neo.MainActivity", "utf8");
    const cleanDex = buildMinimalDex([
      "Lha/chi/neo/MainActivity;",
      "ha.chi.codnexture",
      "WITH_DEV_BRIDGE",
      "CCAPP_WITH_DEV_BRIDGE",
    ]);

    // 正例：洁净 Codnexture APK（含良性常量名 WITH_DEV_BRIDGE）必通过
    const cleanApk = path.join(dir, "codnexture-clean.apk");
    fs.writeFileSync(cleanApk, buildStoredZip([
      { name: "AndroidManifest.xml", data: cleanManifest },
      { name: "classes.dex", data: cleanDex },
    ]));
    const okRes = runVerifier(cleanApk);
    assert.equal(okRes.status, 0, `洁净 Codnexture APK 应通过:\n${okRes.stdout}\n${okRes.stderr}`);

    // 反例 1：AndroidManifest.xml（UTF-8）含 ha.chi.codnexture.devbridge
    const badManifestAuth = path.join(dir, "bad-manifest-auth.apk");
    fs.writeFileSync(badManifestAuth, buildStoredZip([
      { name: "AndroidManifest.xml", data: Buffer.from("provider:ha.chi.codnexture.devbridge", "utf8") },
      { name: "classes.dex", data: cleanDex },
    ]));
    const r1 = runVerifier(badManifestAuth);
    assert.equal(r1.status, 1, "Manifest 含 ha.chi.codnexture.devbridge 必拒绝");
    assert.match(r1.stderr, /ha\.chi\.codnexture\.devbridge/);

    // 反例 2：AndroidManifest.xml（UTF-16LE）含 ha.chi.codnexture.permission.DEV_BRIDGE
    const badManifestPerm = path.join(dir, "bad-manifest-perm.apk");
    fs.writeFileSync(badManifestPerm, buildStoredZip([
      { name: "AndroidManifest.xml", data: Buffer.from("ha.chi.codnexture.permission.DEV_BRIDGE", "utf16le") },
      { name: "classes.dex", data: cleanDex },
    ]));
    const r2 = runVerifier(badManifestPerm);
    assert.equal(r2.status, 1, "Manifest 含 ha.chi.codnexture.permission.DEV_BRIDGE 必拒绝");
    assert.match(r2.stderr, /ha\.chi\.codnexture\.permission\.DEV_BRIDGE/);

    // 反例 3：classes.dex 含 ha.chi.codnexture.devbridge
    const badDexAuth = path.join(dir, "bad-dex-auth.apk");
    fs.writeFileSync(badDexAuth, buildStoredZip([
      { name: "AndroidManifest.xml", data: cleanManifest },
      { name: "classes.dex", data: buildMinimalDex(["ha.chi.codnexture.devbridge"]) },
    ]));
    const r3 = runVerifier(badDexAuth);
    assert.equal(r3.status, 1, "DEX 含 ha.chi.codnexture.devbridge 必拒绝");
    assert.match(r3.stderr, /ha\.chi\.codnexture\.devbridge/);

    // 反例 4：classes.dex string_ids 含 ha.chi.codnexture.permission.DEV_BRIDGE
    const badDexPerm = path.join(dir, "bad-dex-perm.apk");
    fs.writeFileSync(badDexPerm, buildStoredZip([
      { name: "AndroidManifest.xml", data: cleanManifest },
      { name: "classes.dex", data: buildMinimalDex(["ha.chi.codnexture.permission.DEV_BRIDGE"]) },
    ]));
    const r4 = runVerifier(badDexPerm);
    assert.equal(r4.status, 1, "DEX 含 ha.chi.codnexture.permission.DEV_BRIDGE 必拒绝");
    assert.match(r4.stderr, /ha\.chi\.codnexture\.permission\.DEV_BRIDGE/);
  });
});

// ── 4. ship.mjs（实跑 --engine=codex 开源无锁构建/续跑保护/dry-run + 双仓契约）──
test("ship.mjs: Codnexture 开源构建无需 BetaGate，续跑守护 codnexture 双包，接线双仓与 PBT/feed/changelog", () => {
  // 4a. 非法引擎立即 exit 2
  const badEngine = spawnSync(process.execPath, [path.join(ROOT, "scripts/ship.mjs"), "0.3.5", "--engine=invalid"], {
    cwd: ROOT,
    encoding: "utf8",
  });
  assert.equal(badEngine.status, 2);
  assert.match(badEngine.stderr, /非法引擎/);

  // 4b. 合成 git 仓库实跑 --engine=codex 续跑防篡改门禁与 dry-run
  withTempDir("ship-codex-", (tmp) => {
    const root = path.join(tmp, "repo");
    const home = path.join(tmp, "home");
    fs.mkdirSync(root, { recursive: true });
    const git = (...a) => execFileSync("git", ["-c", "user.name=t", "-c", "user.email=t@t", ...a], {
      cwd: root,
      encoding: "utf8",
    }).trim();
    fs.mkdirSync(path.join(root, "scripts"));
    fs.mkdirSync(path.join(root, "dist"));
    fs.copyFileSync(path.join(ROOT, "scripts/ship.mjs"), path.join(root, "scripts/ship.mjs"));
    fs.copyFileSync(path.join(ROOT, "scripts/version-order.mjs"), path.join(root, "scripts/version-order.mjs"));
    fs.copyFileSync(path.join(ROOT, "scripts/release-manifest.mjs"), path.join(root, "scripts/release-manifest.mjs"));
    fs.writeFileSync(path.join(root, ".gitignore"), "dist/\n");
    git("init", "-q", "-b", "main");
    git("add", "-A");
    git("commit", "-qm", "base");

    const ver = "9.9.9";
    const apk = path.join(root, "dist/codnexture.apk");
    const apk36 = path.join(root, "dist/codnexture-36.apk");
    fs.writeFileSync(apk, "C28");
    fs.writeFileSync(apk36, "C36");

    const stateDir = path.join(home, ".work/ship", `${ver}-codex`);
    fs.mkdirSync(stateDir, { recursive: true });
    const at = new Date().toISOString();
    const done = { preflight: at, bump: at, changelog: at, commit: at, build: at, verify: at };
    const stateFile = path.join(stateDir, "state.json");
    const writeState = () => fs.writeFileSync(stateFile, JSON.stringify({
      ver,
      engine: "codex",
      done,
      head: git("rev-parse", "HEAD"),
      sha: sha256Hex(fs.readFileSync(apk)),
      size: fs.statSync(apk).size,
      sha36: sha256Hex(fs.readFileSync(apk36)),
      size36: fs.statSync(apk36).size,
    }));
    const cleanBaseEnv = () => {
      const env = { ...process.env, HOME: home };
      delete env.ENGINE;
      delete env.APP_ENGINE;
      return env;
    };
    const runShipWithEnv = (env, ...extraArgs) => spawnSync(
      process.execPath,
      [path.join(root, "scripts/ship.mjs"), ver, ...extraArgs, "--publish"],
      { cwd: root, encoding: "utf8", env },
    );

    // 换掉 codnexture.apk：在 push 前拦截并作废 verify
    writeState();
    fs.writeFileSync(apk, "TAMPERED");
    const r1 = runShipWithEnv(cleanBaseEnv(), "--engine=codex");
    assert.equal(r1.status, 1);
    assert.match(r1.stderr, /push 之前核对：codnexture\.apk 变了/);
    assert.equal(JSON.parse(fs.readFileSync(stateFile, "utf8")).done.verify, undefined);

    // 换掉 codnexture-36.apk（支持空格分隔 --engine codex）：同样拦截
    fs.writeFileSync(apk, "C28");
    writeState();
    fs.writeFileSync(apk36, "TAMPERED36");
    const r2 = runShipWithEnv(cleanBaseEnv(), "--engine", "codex");
    assert.equal(r2.status, 1);
    assert.match(r2.stderr, /push 之前核对：codnexture-36\.apk 变了/);

    // 未篡改 + --dry-run：安全跳过 push/release/check/feed，不触网且不污染 done.feed
    fs.writeFileSync(apk36, "C36");
    writeState();
    const rDry = runShipWithEnv(cleanBaseEnv(), "--engine=codex", "--dry-run");
    assert.equal(rDry.status, 0, rDry.stderr);
    assert.match(rDry.stdout, /--dry-run：跳过签名静态发布清单推送（chenshi723\/codnexture）/);
    assert.equal(JSON.parse(fs.readFileSync(stateFile, "utf8")).done.feed, undefined);

    // 未篡改（非 dry-run）：照常走到 push
    writeState();
    const r3 = runShipWithEnv(cleanBaseEnv(), "--engine=codex");
    assert.doesNotMatch(r3.stderr, /之前核对/);
    assert.match(r3.stdout + r3.stderr, /▸ push/);
  });

  // 4c. 源码不变量：显式组件名、双仓 REPO、零 BetaGate、feed/PBT/changelog 接线、零 Claude Code trailer
  const shipSrc = readRepo("scripts/ship.mjs");
  assert.match(shipSrc, /am start -n \$\{PKG\}\/ha\.chi\.neo\.MainActivity >\/dev\/null 2>&1/);
  assert.doesNotMatch(shipSrc, /\/\.MainActivity/, "ship.mjs 严禁使用相对组件名简写 /.MainActivity");
  assert.match(shipSrc, /dumpsys package \$\{PKG\}/);
  assert.match(shipSrc, /releaseTargetsFor\(ENGINE\)/);
  assert.match(shipSrc, /engine:\s*ENGINE/);
  assert.match(shipSrc, /IS_CODEX \? "chenshi723\/codnexture" : "chenshi723\/hachineo"/);
  assert.doesNotMatch(shipSrc, /BETA_GATE/, "开源版 ship.mjs 严禁残留 BETA_GATE");
  assert.match(shipSrc, /releases-feed\.mjs".*"--publish-public",\s*"--repo",\s*REPO,\s*"--out-dir",\s*path\.join\(W,\s*"feed"\)/);
  assert.match(shipSrc, /verify\/pbt\/run\.sh"\),\s*"--strict"/);
  assert.match(shipSrc, /scripts\/changelog\.mjs"\),\s*"--engine",\s*ENGINE/);
  assert.doesNotMatch(shipSrc, /Co-Authored-By:\s*Claude Code/, "ship.mjs 严禁残留旧 Co-Authored-By: Claude Code trailer");
});

// ── 5. release.sh（语法检查 + 非法 ENGINE 速败 + 双仓 REPO 与 devkitLink 保持 hachineo 契约）──
test("release.sh: POSIX 语法通过，拒绝非法 ENGINE，双仓 REPO 按引擎路由且 devkitLink 保持 chenshi723/hachineo", () => {
  const releasePath = path.join(ROOT, "scripts/release.sh");
  assert.equal(spawnSync("sh", ["-n", releasePath], { encoding: "utf8" }).status, 0);

  const badRes = spawnSync("sh", [releasePath], {
    cwd: ROOT,
    encoding: "utf8",
    env: { ...process.env, ENGINE: "bogus" },
  });
  assert.notEqual(badRes.status, 0);
  assert.match(badRes.stderr, /非法 ENGINE=bogus/);

  const src = readRepo("scripts/release.sh");
  assert.match(src, /ENGINE=\$\{ENGINE:-agy\}/);
  assert.match(src, /APK_NAME="codnexture\.apk"/);
  assert.match(src, /APK36_NAME="codnexture-36\.apk"/);
  assert.match(src, /WN_DIR="whatsnew-codex"/);
  assert.match(src, /CL_DIR="changelog-codex"/);
  assert.match(src, /APP_LABEL="Codnexture"/);
  assert.match(src, /DEFAULT_REPO="chenshi723\/hachineo"/);
  assert.match(src, /DEFAULT_REPO="chenshi723\/codnexture"/);
  assert.match(src, /DEVKIT_REPO="chenshi723\/hachineo"/);
  assert.match(src, /REPO=\$\{REPO:-\$DEFAULT_REPO\}/);
  assert.match(src, /repo:\s*DEVKIT_REPO/);
  assert.match(src, /engine:\s*ENGINE/);
  assert.match(src, /planReleaseUpload\(\{\s*manifest,\s*existingAssets:/);

  // 实跑引擎/仓库推导区块：覆盖 ENGINE / APP_ENGINE / 显式 REPO 覆盖，确认 DEVKIT_REPO 恒为 chenshi723/hachineo
  const headerMatch = src.match(/set -e\n([\s\S]*?)\nAPK="\$ROOT\/dist\/\$APK_NAME"/);
  assert.ok(headerMatch, "release.sh 应包含引擎与仓库推导区块");
  const evalRepo = (extraEnv) => {
    const env = { ...process.env };
    delete env.ENGINE;
    delete env.APP_ENGINE;
    delete env.REPO;
    Object.assign(env, extraEnv);
    const r = spawnSync("sh", ["-e", "-c", `${headerMatch[1]}\nprintf '%s|%s|%s' "$APP_ENGINE" "$REPO" "$DEVKIT_REPO"`], {
      encoding: "utf8",
      env,
    });
    assert.equal(r.status, 0, r.stderr);
    return r.stdout;
  };
  assert.equal(evalRepo({}), "agy|chenshi723/hachineo|chenshi723/hachineo");
  assert.equal(evalRepo({ APP_ENGINE: "agy" }), "agy|chenshi723/hachineo|chenshi723/hachineo");
  assert.equal(evalRepo({ APP_ENGINE: "codex" }), "codex|chenshi723/codnexture|chenshi723/hachineo");
  assert.equal(evalRepo({ ENGINE: "codex" }), "codex|chenshi723/codnexture|chenshi723/hachineo");
  assert.equal(evalRepo({ APP_ENGINE: "codex", REPO: "custom/codex-mirror" }), "codex|custom/codex-mirror|chenshi723/hachineo");
});

// ── 5b. changelog.mjs（--engine agy|codex 路由与清除 pre: 1 契约）──
test("changelog.mjs: 支持 --engine agy|codex，Codnexture 拉取 chenshi723/codnexture 并清除已发布版本 pre: 1", () => {
  const agyCfg = parseChangelogArgs(["--engine", "agy"], {}, ROOT);
  assert.equal(agyCfg.engine, "agy");
  assert.equal(agyCfg.repo, "chenshi723/hachineo");
  assert.equal(agyCfg.whatsnewDir, path.join(ROOT, "android/assets/whatsnew"));
  assert.equal(agyCfg.outDir, path.join(ROOT, "gateway/web/changelog"));

  const codexCfg = parseChangelogArgs(["--engine=codex"], {}, ROOT);
  assert.equal(codexCfg.engine, "codex");
  assert.equal(codexCfg.repo, "chenshi723/codnexture");
  assert.equal(codexCfg.whatsnewDir, path.join(ROOT, "android/assets/whatsnew-codex"));
  assert.equal(codexCfg.outDir, path.join(ROOT, "gateway/web/changelog-codex"));

  assert.throws(() => resolveChangelogConfig("bogus"), /非法 --engine/);
  const badCli = spawnSync(process.execPath, [path.join(ROOT, "scripts/changelog.mjs"), "--engine=bogus"], {
    cwd: ROOT,
    encoding: "utf8",
  });
  assert.equal(badCli.status, 2);
  assert.match(badCli.stderr, /非法 --engine/);

  // 合并逻辑：已发布版本（从 chenshi723/codnexture 拉回）清除旧 pre: 1，新版 whatsnew 补在最前
  withTempDir("changelog-merge-", (dir) => {
    fs.writeFileSync(path.join(dir, "v0.3.7.zh.md"), "旧版说明\n");
    fs.writeFileSync(path.join(dir, "v0.3.8.zh.md"), "新版说明\n");
    const { all, freshCount } = mergeChangelogLanguage({
      existingEntries: [
        { v: "0.3.7", date: "2026-12-21", pre: 1, md: "草稿" },
        { v: "0.3.5", date: "2026-12-20", md: "正式 0.3.5" },
      ],
      releasedEntries: [
        { v: "0.3.7", date: "2026-12-21", md: "正式 0.3.7" },
      ],
      whatsnewDir: dir,
      lang: "zh",
      today: "2026-12-22",
    });
    assert.equal(freshCount, 1);
    assert.deepEqual(all.map((x) => [x.v, x.pre || 0]), [
      ["0.3.8", 1],
      ["0.3.7", 0],
      ["0.3.5", 0],
    ]);
    assert.equal(all[1].md, "正式 0.3.7");
    assert.equal("pre" in all[1], false);
  });

  // Codnexture 端剥离「校验 / Verification」小节，避免跨仓工具包链接泄露 HachiNeo 品牌名进 changelog-codex
  const sampleRelease = [
    "**简体中文** · [English](#english)",
    "",
    "Codnexture 正式更新说明",
    "",
    "### 安装",
    "下载 codnexture.apk",
    "",
    "### 校验",
    "- 配套开发工具包：[devkit-2026.12.14](https://github.com/chenshi723/hachineo/releases/tag/devkit-2026.12.14)",
    "",
    "---",
    "",
    "## English",
    "",
    "Codnexture release notes",
    "",
    "### Install",
    "Download codnexture.apk",
    "",
    "### Verification",
    "- Matching toolchain: [devkit-2026.12.14](https://github.com/chenshi723/hachineo/releases/tag/devkit-2026.12.14)",
  ].join("\n");
  const splitCodex = splitReleaseBody(sampleRelease, { engine: "codex" });
  assert.equal(splitCodex.zh, "Codnexture 正式更新说明");
  assert.equal(splitCodex.en, "Codnexture release notes");
  assert.doesNotMatch(splitCodex.zh + splitCodex.en, /hachineo/i);
  const splitAgy = splitReleaseBody(sampleRelease, { engine: "agy" });
  assert.match(splitAgy.zh, /### 校验/);
  assert.match(splitAgy.en, /### Verification/);
});

// ── 6. check-mirrors.mjs（双仓 latest APK + 双仓签名静态清单 + Codex 16KB manifest 探活）──
test("check-mirrors.mjs: 双仓校验 hachineo 与 codnexture 的 latest APK 与签名静态清单，并探测 Codex 16KB manifest", () => {
  const src = readRepo("scripts/check-mirrors.mjs");
  assert.ok(src.includes("/^(hachineo|codnexture)(-36)?\\.apk$/i"), "必须字面使用 /^(hachineo|codnexture)(-36)?\\.apk$/i");
  assert.equal(CODEX_MANIFEST_URL, "https://github.com/chenshi723/codex-android-16k/releases/latest/download/manifest.json");
  assert.match(src, /r\.status === 404.*codex 16KB manifest/);

  assert.deepEqual(
    RELEASE_REPOS.map((r) => [r.repo, r.expectedAssets, r.latestApiUrl, r.feedJsonUrl, r.feedSigUrl]),
    [
      [
        "chenshi723/hachineo",
        ["hachineo.apk", "hachineo-36.apk"],
        "https://api.github.com/repos/chenshi723/hachineo/releases/latest",
        "https://raw.githubusercontent.com/chenshi723/hachineo/main/releases/releases.json",
        "https://raw.githubusercontent.com/chenshi723/hachineo/main/releases/releases.json.sig",
      ],
      [
        "chenshi723/codnexture",
        ["codnexture.apk", "codnexture-36.apk"],
        "https://api.github.com/repos/chenshi723/codnexture/releases/latest",
        "https://raw.githubusercontent.com/chenshi723/codnexture/main/releases/releases.json",
        "https://raw.githubusercontent.com/chenshi723/codnexture/main/releases/releases.json.sig",
      ],
    ],
  );

  for (const okName of ["hachineo.apk", "hachineo-36.apk", "HachiNeo.apk", "HachiNeo-36.apk", "codnexture.apk", "codnexture-36.apk", "Codnexture-36.apk"]) {
    assert.equal(APK_ASSET_RE.test(okName), true, `${okName} 应当匹配`);
  }
  for (const badName of ["other.apk", "hachineo-28.apk", "codnexture.apk.sig", "codnexture-debug.apk"]) {
    assert.equal(APK_ASSET_RE.test(badName), false, `${badName} 不应匹配`);
  }

  const full = classifyReleaseApkAssets([
    { name: "hachineo.apk" },
    { name: "hachineo-36.apk" },
    { name: "codnexture.apk" },
    { name: "codnexture-36.apk" },
    { name: "SHA256SUMS.txt" },
  ]);
  assert.equal(full.matched.length, 4);
  assert.deepEqual(full.missingHachineo, []);
  assert.deepEqual(full.missingCodnexture, []);

  const legacyOnly = classifyReleaseApkAssets([{ name: "hachineo.apk" }, { name: "hachineo-36.apk" }]);
  assert.deepEqual(legacyOnly.missingHachineo, []);
  assert.deepEqual(legacyOnly.missingCodnexture, ["codnexture.apk", "codnexture-36.apk"]);

  const partialCodex = classifyReleaseApkAssets([
    { name: "hachineo.apk" },
    { name: "hachineo-36.apk" },
    { name: "codnexture.apk" },
  ]);
  assert.deepEqual(partialCodex.missingCodnexture, ["codnexture-36.apk"]);

  const codexRepoOk = classifyRepoReleaseAssets(
    [{ name: "codnexture.apk" }, { name: "codnexture-36.apk" }, { name: "hachineo.apk" }],
    ["codnexture.apk", "codnexture-36.apk"],
  );
  assert.deepEqual(codexRepoOk.missing, []);
  assert.deepEqual(codexRepoOk.matched.map((a) => a.name), ["codnexture.apk", "codnexture-36.apk"]);

  const codexRepoMiss = classifyRepoReleaseAssets([{ name: "codnexture.apk" }], ["codnexture.apk", "codnexture-36.apk"]);
  assert.deepEqual(codexRepoMiss.missing, ["codnexture-36.apk"]);

  const validSig = Buffer.alloc(64, 7).toString("base64");
  const validFeed = JSON.stringify({ v: 1, repo: "chenshi723/codnexture", updated: "2026-12-22T00:00:00Z", releases: [{ tag_name: "v0.3.8" }] });
  assert.deepEqual(validateSignedFeedPayload(validFeed, validSig, "chenshi723/codnexture"), { ok: true, count: 1 });
  assert.equal(validateSignedFeedPayload(validFeed, validSig, "chenshi723/hachineo").ok, false);
  assert.equal(validateSignedFeedPayload(validFeed, Buffer.alloc(16).toString("base64"), "chenshi723/codnexture").ok, false);
  assert.equal(validateSignedFeedPayload("{bad", validSig, "chenshi723/codnexture").ok, false);
});

// ── 6b. release-gate.mjs（--engine agy|codex 证书/隔离/冒烟 + prebuild 四项契约套件）──
test("release-gate.mjs: 支持 --engine agy|codex，含四项跨引擎契约套件，校验 HachiNeo 证书与零 Codex/BetaGate 泄露", () => {
  assert.equal(DEFAULT_CERT_PREFIX_BY_ENGINE.codex, "851cb71c6597");
  assert.equal(DEFAULT_CERT_PREFIX_BY_ENGINE.agy, "5417d75989db");

  const defArgs = parseReleaseGateArgs(["--prebuild"]);
  assert.equal(defArgs.engine, "codex");
  assert.equal(defArgs.certPrefix, "851cb71c6597");
  assert.equal(defArgs.runPrebuild, true);

  const agyArgs = parseReleaseGateArgs(["--engine", "agy", "--verify-apks", "--apk36=dist/hachineo-36.apk"]);
  assert.equal(agyArgs.engine, "agy");
  assert.equal(agyArgs.certPrefix, "5417d75989db");
  assert.equal(agyArgs.runVerifyApks, true);
  assert.equal(agyArgs.apkArgs.apk36, "dist/hachineo-36.apk");

  assert.throws(() => parseReleaseGateArgs(["--engine=unknown"]), /非法 --engine/);

  for (const requiredSuite of ["peer-bridge", "codex-agy-asset-strip-symmetry", "gateway-route-contract", "shared-contract-manifest"]) {
    assert.ok(SHARED_CONTRACT_SUITES.includes(requiredSuite));
    assert.ok(prebuildSuitesFor("codex").includes(requiredSuite), `codex --prebuild 缺少 ${requiredSuite}`);
    assert.ok(prebuildSuitesFor("agy").includes(requiredSuite), `agy --prebuild 缺少 ${requiredSuite}`);
  }

  // AGY 隔离：洁净通过；含 BetaGate 或 Codex 泄露必拒绝
  assert.equal(
    checkApkIsolation({
      engine: "agy",
      locked: false,
      entryNames: ["assets/app/server.mjs", "assets/app/gw/acp.mjs"],
      dexBuf: Buffer.from("Lha/chi/neo/MainActivity;", "ascii"),
    }).ok,
    true,
  );
  assert.equal(
    checkApkIsolation({
      engine: "agy",
      locked: false,
      entryNames: ["assets/app/server.mjs", "assets/app/gw/codex-turn.mjs"],
      dexBuf: Buffer.from("Lha/chi/neo/MainActivity;", "ascii"),
    }).ok,
    false,
  );
  assert.equal(
    checkApkIsolation({
      engine: "agy",
      locked: false,
      entryNames: ["assets/app/server.mjs", "lib/arm64-v8a/libccbetagate.so"],
      dexBuf: Buffer.from("Lha/chi/neo/betagate/BetaGateImpl;", "ascii"),
    }).ok,
    false,
  );
  assert.equal(
    checkApkIsolation({
      engine: "agy",
      locked: true,
      entryNames: ["assets/app/server.mjs.cnx", "lib/arm64-v8a/libccbetagate.so"],
      dexBuf: Buffer.from("Lha/chi/neo/betagate/BetaGateImpl;", "ascii"),
    }).ok,
    false,
  );

  // Codex 隔离：开源版严禁锁版/BetaGate，且零 AGY 资产
  assert.equal(
    checkApkIsolation({
      engine: "codex",
      locked: true,
      entryNames: ["assets/app/server.mjs.cnx", "lib/arm64-v8a/libccbetagate.so"],
      dexBuf: Buffer.from("Lha/chi/neo/betagate/BetaGateImpl;", "ascii"),
    }).ok,
    false,
  );
  assert.equal(
    checkApkIsolation({
      engine: "codex",
      locked: false,
      entryNames: ["assets/app/server.mjs", "lib/arm64-v8a/libccbetagate.so"],
      dexBuf: Buffer.from("Lha/chi/neo/MainActivity;", "ascii"),
    }).ok,
    false,
  );
  assert.equal(
    checkApkIsolation({
      engine: "codex",
      locked: false,
      entryNames: ["assets/app/server.mjs", "assets/app/gw/acp.mjs"],
      dexBuf: Buffer.from("Lha/chi/neo/MainActivity;", "ascii"),
    }).ok,
    false,
  );

  const gateSrc = readRepo("scripts/release-gate.mjs");
  assert.match(gateSrc, /env\.APP_ENGINE = engine;/);
  assert.match(gateSrc, /const expectedStatusEngine = expectedStatusEngineFor\(engine\);/);

  // ── R2 P0-01: GET /api/status 返回 engine 映射必须与 engine-catalog.mjs 的 capsEngine 严格一致 ──
  assert.equal(expectedStatusEngineFor("agy"), engineProfile("agy").capsEngine);
  assert.equal(expectedStatusEngineFor("agy"), "antigravity");
  assert.equal(expectedStatusEngineFor("codex"), engineProfile("codex").capsEngine);
  assert.equal(expectedStatusEngineFor("codex"), "codex");
  assert.equal(expectedStatusEngineFor(), "codex");
  assert.throws(() => expectedStatusEngineFor("bogus"), /非法 --engine/);

  // ── R2 P1-01: CODEX_FORBIDDEN_ASSET_RE 必须完整拦截 openaicompat*、teamwork-guard 与 hachineo-runtime ──
  const codexForbiddenSamples = [
    "assets/app/gw/openaicompat.mjs",
    "assets/app/gw/openaicompat.mjs.cnx",
    "assets/app/gw/openaicompat-codec.mjs",
    "assets/app/gw/openaicompat-codec.mjs.cnx",
    "assets/app/gw/openaicompat-transport.mjs",
    "assets/app/gw/teamwork-guard.mjs",
    "assets/app/gw/teamwork-guard.mjs.cnx",
    "assets/app/runtime/hachineo-runtime",
    "assets/app/runtime/hachineo-runtime/SKILL.md",
  ];
  for (const leaked of codexForbiddenSamples) {
    const unlockedRes = checkApkIsolation({
      engine: "codex",
      locked: false,
      entryNames: ["assets/app/server.mjs", leaked],
      dexBuf: Buffer.from("Lha/chi/neo/MainActivity;", "ascii"),
    });
    assert.equal(unlockedRes.ok, false, `开源 Codnexture APK 必须拦截泄露资产 ${leaked}`);
  }
  assert.equal(
    checkApkIsolation({
      engine: "codex",
      locked: false,
      entryNames: [
        "assets/app/server.mjs",
        "assets/app/gw/codex-turn.mjs",
        "assets/app/runtime/peer-bridge/SKILL.md",
        "assets/app/runtime/tool-intents.json",
      ],
      dexBuf: Buffer.from("Lha/chi/neo/MainActivity;", "ascii"),
    }).ok,
    true,
  );
});

// ── 6c. ship.mjs feed 工作目录隔离（R2 P0-02）──
test("ship.mjs: S.feed() 必须将 releases-feed.mjs --out-dir 指向工作目录 W/feed，绝不在仓库根目录产生未跟踪 releases/", () => {
  withTempDir("ship-feed-outdir-", (tmp) => {
    const root = path.join(tmp, "repo");
    const home = path.join(tmp, "home");
    fs.mkdirSync(path.join(root, "scripts"), { recursive: true });
    fs.mkdirSync(path.join(root, "dist"), { recursive: true });
    fs.copyFileSync(path.join(ROOT, "scripts/ship.mjs"), path.join(root, "scripts/ship.mjs"));
    fs.copyFileSync(path.join(ROOT, "scripts/version-order.mjs"), path.join(root, "scripts/version-order.mjs"));
    fs.copyFileSync(path.join(ROOT, "scripts/release-manifest.mjs"), path.join(root, "scripts/release-manifest.mjs"));
    // 桩 releases-feed.mjs：验证收到的 --out-dir 并写入该目录，绝不落到仓库根 releases/
    fs.writeFileSync(
      path.join(root, "scripts/releases-feed.mjs"),
      [
        'import fs from "node:fs";',
        'import path from "node:path";',
        "const args = process.argv.slice(2);",
        'const i = args.indexOf("--out-dir");',
        'if (i < 0 || !args[i + 1]) { console.error("missing --out-dir"); process.exit(9); }',
        "const outDir = path.resolve(args[i + 1]);",
        "fs.mkdirSync(outDir, { recursive: true });",
        'fs.writeFileSync(path.join(outDir, "invoked.json"), JSON.stringify(args));',
        'fs.writeFileSync(path.join(outDir, "releases.json"), "{\\"v\\":1}\\n");',
        'fs.writeFileSync(path.join(outDir, "releases.json.sig"), "sig\\n");',
      ].join("\n"),
    );
    fs.writeFileSync(path.join(root, ".gitignore"), "dist/\n");
    const git = (...a) => execFileSync("git", ["-c", "user.name=t", "-c", "user.email=t@t", ...a], {
      cwd: root,
      encoding: "utf8",
    }).trim();
    git("init", "-q", "-b", "main");
    git("add", "-A");
    git("commit", "-qm", "base");
    const head = git("rev-parse", "HEAD");
    const ver = "9.9.8";
    const at = new Date().toISOString();
    const doneUpToCheck = {
      preflight: at, bump: at, changelog: at, commit: at, build: at, verify: at, push: at, release: at, check: at,
    };

    const cases = [
      {
        engine: "agy",
        repo: "chenshi723/hachineo",
        apkName: "hachineo.apk",
        apk36Name: "hachineo-36.apk",
        workSubdir: ver,
        extraArgs: [],
        extraEnv: {},
      },
      {
        engine: "codex",
        repo: "chenshi723/codnexture",
        apkName: "codnexture.apk",
        apk36Name: "codnexture-36.apk",
        workSubdir: `${ver}-codex`,
        extraArgs: ["--engine=codex"],
        extraEnv: {},
      },
    ];

    for (const c of cases) {
      const p28 = path.join(root, "dist", c.apkName);
      const p36 = path.join(root, "dist", c.apk36Name);
      fs.writeFileSync(p28, `APK28-${c.engine}`);
      fs.writeFileSync(p36, `APK36-${c.engine}`);
      const workDir = path.join(home, ".work/ship", c.workSubdir);
      fs.mkdirSync(workDir, { recursive: true });
      fs.writeFileSync(path.join(workDir, "state.json"), JSON.stringify({
        ver,
        engine: c.engine,
        done: doneUpToCheck,
        head,
        sha: sha256Hex(fs.readFileSync(p28)),
        size: fs.statSync(p28).size,
        sha36: sha256Hex(fs.readFileSync(p36)),
        size36: fs.statSync(p36).size,
      }));
      const env = { ...process.env, HOME: home, ...c.extraEnv };
      delete env.ENGINE;
      delete env.APP_ENGINE;
      delete env.HACHINEO_SITE;
      delete env.REPO;
      const res = spawnSync(
        process.execPath,
        [path.join(root, "scripts/ship.mjs"), ver, ...c.extraArgs, "--publish"],
        { cwd: root, encoding: "utf8", env },
      );
      assert.equal(res.status, 0, `${c.engine} feed 应成功:\nstdout=${res.stdout}\nstderr=${res.stderr}`);
      const expectedFeedDir = path.join(workDir, "feed");
      const invoked = JSON.parse(fs.readFileSync(path.join(expectedFeedDir, "invoked.json"), "utf8"));
      assert.deepEqual(invoked, ["--publish-public", "--repo", c.repo, "--out-dir", expectedFeedDir]);
      assert.equal(fs.existsSync(path.join(root, "releases")), false, "仓库根目录严禁产生未跟踪 releases/");
      assert.equal(git("status", "--porcelain"), "", "S.feed() 后仓库工作树必须保持洁净");
    }
  });
});

// ── 6d. APP_ENGINE=codex（ENGINE 未设）跨脚本一致回落（R2 P1-05）──
test("APP_ENGINE 回落契约: ENGINE 未设时 ship.mjs / changelog.mjs / build.sh 均一致尊重 APP_ENGINE=codex", () => {
  // 1) changelog.mjs
  const clCodex = parseChangelogArgs([], { APP_ENGINE: "codex" }, ROOT);
  assert.equal(clCodex.engine, "codex");
  assert.equal(clCodex.repo, "chenshi723/codnexture");
  assert.equal(clCodex.whatsnewDir, path.join(ROOT, "android/assets/whatsnew-codex"));
  assert.equal(clCodex.outDir, path.join(ROOT, "gateway/web/changelog-codex"));
  assert.equal(parseChangelogArgs([], { ENGINE: "agy", APP_ENGINE: "codex" }, ROOT).engine, "agy");
  assert.equal(parseChangelogArgs(["--engine=agy"], { APP_ENGINE: "codex" }, ROOT).engine, "agy");
  assert.throws(() => parseChangelogArgs([], { APP_ENGINE: "bogus" }, ROOT), /非法 --engine/);

  // 2) ship.mjs（未传 --engine 且未设 ENGINE 时，APP_ENGINE=codex 必须走 codex 工作目录与 chenshi723/codnexture，绝不回落 agy）
  withTempDir("ship-app-engine-", (tmp) => {
    const root = path.join(tmp, "repo");
    const home = path.join(tmp, "home");
    fs.mkdirSync(path.join(root, "scripts"), { recursive: true });
    fs.mkdirSync(path.join(root, "dist"), { recursive: true });
    fs.copyFileSync(path.join(ROOT, "scripts/ship.mjs"), path.join(root, "scripts/ship.mjs"));
    fs.copyFileSync(path.join(ROOT, "scripts/version-order.mjs"), path.join(root, "scripts/version-order.mjs"));
    fs.copyFileSync(path.join(ROOT, "scripts/release-manifest.mjs"), path.join(root, "scripts/release-manifest.mjs"));
    fs.writeFileSync(path.join(root, ".gitignore"), "dist/\n");
    const git = (...a) => execFileSync("git", ["-c", "user.name=t", "-c", "user.email=t@t", ...a], {
      cwd: root,
      encoding: "utf8",
    }).trim();
    git("init", "-q", "-b", "main");
    git("add", "-A");
    git("commit", "-qm", "base");
    const p28 = path.join(root, "dist/codnexture.apk");
    const p36 = path.join(root, "dist/codnexture-36.apk");
    fs.writeFileSync(p28, "C28");
    fs.writeFileSync(p36, "C36");
    const stateDir = path.join(home, ".work/ship/9.9.9-codex");
    fs.mkdirSync(stateDir, { recursive: true });
    const at = new Date().toISOString();
    fs.writeFileSync(path.join(stateDir, "state.json"), JSON.stringify({
      ver: "9.9.9",
      engine: "codex",
      done: { preflight: at, bump: at, changelog: at, commit: at, build: at, verify: at },
      head: git("rev-parse", "HEAD"),
      sha: sha256Hex(fs.readFileSync(p28)),
      size: fs.statSync(p28).size,
      sha36: sha256Hex(fs.readFileSync(p36)),
      size36: fs.statSync(p36).size,
    }));

    const baseEnv = { ...process.env, HOME: home };
    delete baseEnv.ENGINE;
    delete baseEnv.APP_ENGINE;

    const rCodex = spawnSync(process.execPath, [path.join(root, "scripts/ship.mjs"), "9.9.9", "--publish", "--dry-run"], {
      cwd: root,
      encoding: "utf8",
      env: { ...baseEnv, APP_ENGINE: "codex" },
    });
    assert.equal(rCodex.status, 0, `${rCodex.stdout}\n${rCodex.stderr}`);
    assert.match(rCodex.stdout, /chenshi723\/codnexture/);

    const rBad = spawnSync(process.execPath, [path.join(ROOT, "scripts/ship.mjs"), "9.9.9"], {
      cwd: ROOT,
      encoding: "utf8",
      env: { ...baseEnv, APP_ENGINE: "bogus" },
    });
    assert.equal(rBad.status, 2);
    assert.match(rBad.stderr, /非法引擎/);
  });

  // 3) build.sh（bash 语法检查 + 实跑校验 APP_ENGINE=codex 解析为 codnexture 签名钥匙，ENGINE 与 --engine 优先级更高）
  const buildPath = path.join(ROOT, "scripts/build.sh");
  assert.equal(spawnSync("bash", ["-n", buildPath], { encoding: "utf8" }).status, 0);

  withTempDir("build-app-engine-", (emptyBld) => {
    const cleanBuildEnv = (extra = {}) => {
      const env = { ...process.env, BLDTOOLS: emptyBld };
      delete env.ENGINE;
      delete env.APP_ENGINE;
      delete env.KEY;
      delete env.KS;
      return { ...env, ...extra };
    };

    const rAppCodex = spawnSync("sh", [buildPath], {
      cwd: ROOT,
      encoding: "utf8",
      env: cleanBuildEnv({ APP_ENGINE: "codex" }),
    });
    assert.notEqual(rAppCodex.status, 0);
    assert.match(rAppCodex.stdout + rAppCodex.stderr, /codnexture-dev\.json/, "APP_ENGINE=codex 应解析为 Codnexture 构建钥匙");

    const rEngineWins = spawnSync("sh", [buildPath], {
      cwd: ROOT,
      encoding: "utf8",
      env: cleanBuildEnv({ ENGINE: "agy", APP_ENGINE: "codex" }),
    });
    assert.notEqual(rEngineWins.status, 0);
    assert.match(rEngineWins.stdout + rEngineWins.stderr, /hachineo-release\.json/, "显式 ENGINE=agy 应优先于 APP_ENGINE=codex");

    const rFlagWins = spawnSync("sh", [buildPath, "--engine=agy"], {
      cwd: ROOT,
      encoding: "utf8",
      env: cleanBuildEnv({ APP_ENGINE: "codex" }),
    });
    assert.notEqual(rFlagWins.status, 0);
    assert.match(rFlagWins.stdout + rFlagWins.stderr, /hachineo-release\.json/, "CLI --engine=agy 应优先于 APP_ENGINE=codex");

    const rBad = spawnSync("sh", [buildPath], {
      cwd: ROOT,
      encoding: "utf8",
      env: cleanBuildEnv({ APP_ENGINE: "bogus" }),
    });
    assert.notEqual(rBad.status, 0);
    assert.match(rBad.stderr, /未知引擎变体：ENGINE=bogus/);
  });
});

// ── 7. .github/workflows/apk.yml & Issue Templates（M-23 CI 四包构建/验尸/双证书校验与双产品模板）──
test("apk.yml 与 Issue 模板满足 M-23 全链路双产品契约", () => {
  const yml = readRepo(".github/workflows/apk.yml");
  assert.match(yml, /CODNEXTURE_RELEASE_KEY:\s*\$\{\{\s*secrets\.CODNEXTURE_RELEASE_KEY\s*\}\}/);
  assert.ok(yml.includes("$RUNNER_TEMP/codnexture-key.json"));
  assert.ok(yml.includes("CODNEXTURE_SIGNED=release"));
  assert.ok(yml.includes("CODNEXTURE_SIGNED=test"));
  assert.ok(yml.includes("ENGINE=codex TARGET_SDK=36 OUT_APK=dist/codnexture-36.apk sh scripts/build.sh"));
  assert.ok(yml.includes("ENGINE=codex OUT_APK=dist/codnexture.apk sh scripts/build.sh"));
  assert.ok(yml.includes('rm -f "$RUNNER_TEMP/key.json" "$RUNNER_TEMP/codnexture-key.json"'));
  assert.ok(yml.includes("EXPECT=5417d75989dbd0b0563751ee69a88a3980c0ad531824bddea41bd7cadef40a90"));
  assert.ok(yml.includes("851cb71c65975e230b315f64c3f536841009b781fc4556375a3af25f15530fe6"));
  assert.match(yml, /for a in dist\/hachineo\.apk dist\/hachineo-36\.apk;[\s\S]*verify-apk-no-devbridge\.mjs "\$a" "\$BT\/aapt2"/);
  assert.match(yml, /for a in dist\/codnexture\.apk dist\/codnexture-36\.apk;[\s\S]*verify-apk-no-devbridge\.mjs "\$a" "\$BT\/aapt2"/);
  for (const apk of ["dist/hachineo.apk", "dist/hachineo-36.apk", "dist/codnexture.apk", "dist/codnexture-36.apk"]) {
    assert.ok(yml.includes(apk), `apk.yml 应包含产物 ${apk}`);
  }

  for (const tmpl of [".github/ISSUE_TEMPLATE/bug.yml", ".github/ISSUE_TEMPLATE/device.yml"]) {
    const raw = readRepo(tmpl);
    assert.match(raw, /id:\s*product/);
    assert.ok(raw.includes("HachiNeo (Antigravity / agy)"), `${tmpl} 缺少 HachiNeo 产品选项`);
    assert.ok(raw.includes("Codnexture (OpenAI Codex / codex)"), `${tmpl} 缺少 Codnexture 产品选项`);
    assert.match(raw, /id:\s*version[\s\S]*label:.*Codnexture/);
  }
});
