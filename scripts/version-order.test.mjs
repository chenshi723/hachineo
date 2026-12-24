// R-98：版本号排序与构建/发版共享契约独立测试（node --test scripts/version-order.test.mjs）
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { baseOf, cmpVer } from "./version-order.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "..");
const VECTORS = JSON.parse(fs.readFileSync(path.join(HERE, "version-order-vectors.json"), "utf8"));

const sign = (n) => (n < 0 ? -1 : n > 0 ? 1 : 0);

test("共享向量对拍：正式版、预发版、固定版本、多段数值、缺段与相等（含对称性与自反性）", () => {
  assert.ok(VECTORS.pairs.length >= 25, "共享向量表应覆盖足够丰富的样本");
  const seenIds = new Set();
  for (const v of VECTORS.pairs) {
    assert.ok(!seenIds.has(v.id), `重复向量 ID: ${v.id}`);
    seenIds.add(v.id);
    const got = cmpVer(v.a, v.b);
    assert.equal(got, v.expected, `[${v.id}] cmpVer(${v.a}, ${v.b}) 期望 ${v.expected}，得到 ${got}`);
    // 对称性：cmpVer(b, a) == -cmpVer(a, b)
    const rev = cmpVer(v.b, v.a);
    assert.equal(rev, v.expected === 0 ? 0 : -v.expected, `[${v.id}] 对称性失败 cmpVer(${v.b}, ${v.a})`);
    // 自反性：cmpVer(a, a) == 0 && cmpVer(b, b) == 0
    assert.equal(cmpVer(v.a, v.a), 0, `[${v.id}] 自反性失败 cmpVer(${v.a}, ${v.a})`);
    assert.equal(cmpVer(v.b, v.b), 0, `[${v.id}] 自反性失败 cmpVer(${v.b}, ${v.b})`);
  }
});

test("有序链传递性：任意 i < j 必有 cmpVer(xs[i], xs[j]) === -1，乱序排序后还原", () => {
  for (const chain of VECTORS.orderedChains) {
    const xs = chain.versions;
    for (let i = 0; i < xs.length; i++) {
      for (let j = 0; j < xs.length; j++) {
        const want = i < j ? -1 : i > j ? 1 : 0;
        assert.equal(sign(cmpVer(xs[i], xs[j])), want, `[${chain.id}] ${xs[i]} vs ${xs[j]}`);
      }
    }
    const shuffled = [...xs].reverse();
    shuffled.sort(cmpVer);
    assert.deepEqual(shuffled, xs, `[${chain.id}] 逆序排序后应精确还原`);
  }
});

test("baseOf 剥离预发布后缀，保留正式版不变", () => {
  assert.equal(baseOf("0.1.17-beta2"), "0.1.17");
  assert.equal(baseOf("0.2.0-rc.1+build.4"), "0.2.0");
  assert.equal(baseOf("0.1.17"), "0.1.17");
  assert.equal(baseOf("2026.11.21.2"), "2026.11.21.2");
});

test("scripts/ship.mjs 与 scripts/build.sh 共用 scripts/version-order.mjs，且不强行合并 WhatsNew/changelog 选择器", () => {
  const shipSrc = fs.readFileSync(path.join(REPO, "scripts/ship.mjs"), "utf8");
  const buildSrc = fs.readFileSync(path.join(REPO, "scripts/build.sh"), "utf8");
  const changelogSrc = fs.readFileSync(path.join(REPO, "scripts/changelog.mjs"), "utf8");

  assert.match(shipSrc, /import\s*\{[^}]*\bcmpVer\b[^}]*\}\s*from\s*["']\.\/version-order\.mjs["']/);
  assert.doesNotMatch(shipSrc, /\bconst\s+cmpVer\s*=/, "ship.mjs 不应保留重复手写 cmpVer");
  const shipCheck = spawnSync(process.execPath, ["--check", path.join(REPO, "scripts/ship.mjs")], { encoding: "utf8" });
  assert.equal(shipCheck.status, 0, `ship.mjs 语法检查失败:\n${shipCheck.stderr}`);

  assert.match(buildSrc, /\$ROOT\/scripts\/version-order\.mjs/, "build.sh 应以仓库根绝对路径装入 scripts/version-order.mjs");
  assert.doesNotMatch(buildSrc, /\bconst\s+cmpVer\s*=/, "build.sh 不应保留重复手写 cmpVer");
  const shCheck = spawnSync("sh", ["-n", path.join(REPO, "scripts/build.sh")], { encoding: "utf8" });
  assert.equal(shCheck.status, 0, `build.sh 语法检查失败:\n${shCheck.stderr}`);

  // 确认未将发布日志选择器 changelog.mjs 强行合并
  assert.doesNotMatch(changelogSrc, /version-order\.mjs/, "不应强行合并 changelog.mjs 发布日志选择器");
});

test("离线夹具实跑 build.sh 内嵌 whatsnew 裁剪逻辑：跨目录 cwd 仍可从仓库根绝对路径装入并选出最新 3 版", () => {
  const buildSrc = fs.readFileSync(path.join(REPO, "scripts/build.sh"), "utf8");
  const m = buildSrc.match(/node --input-type=module -e '([\s\S]*?)' "\$ROOT\/scripts\/version-order\.mjs" "\$MANIFEST" "(?:\$A\/assets\/whatsnew|\$WHATSNEW_SRC)" "\$APK_ASSETS\/whatsnew"/);
  assert.ok(m, "build.sh 应包含以绝对路径装入 version-order.mjs 的 whatsnew 筛选片段");
  if (m[0].includes('"$WHATSNEW_SRC"')) {
    assert.match(buildSrc, /WHATSNEW_SRC="\$A\/assets\/whatsnew"/, "使用 WHATSNEW_SRC 时必须默认指向 $A/assets/whatsnew");
  }
  const inlineJs = m[1];

  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-ver-order-"));
  try {
    const manifestPath = path.join(tmp, "AndroidManifest.xml");
    const srcDir = path.join(tmp, "src-whatsnew");
    const dstDir = path.join(tmp, "dst-whatsnew");
    fs.mkdirSync(srcDir, { recursive: true });
    fs.mkdirSync(dstDir, { recursive: true });

    fs.writeFileSync(manifestPath, `<manifest android:versionName="0.1.17" android:versionCode="17"/>`);
    for (const v of ["0.1.9", "0.1.10", "0.1.16", "0.1.17-beta2", "0.1.17-beta10", "0.1.17", "0.1.18-beta1"]) {
      fs.writeFileSync(path.join(srcDir, `v${v}.zh.md`), `# ${v}`);
      fs.writeFileSync(path.join(srcDir, `v${v}.en.md`), `# ${v}`);
    }

    // 故意将 cwd 切到临时目录（非仓库根），验证绝对路径装载稳定工作
    const r = spawnSync(
      process.execPath,
      ["--input-type=module", "-e", inlineJs, path.join(REPO, "scripts/version-order.mjs"), manifestPath, srcDir, dstDir],
      { cwd: tmp, encoding: "utf8" },
    );
    assert.equal(r.status, 0, `build.sh 内嵌筛选脚本执行失败:\n${r.stderr}`);
    const copied = fs.readdirSync(dstDir).sort();
    // curVer=0.1.17：排除未来 0.1.18-beta1，排除已有正式版的 0.1.17-beta2/beta10，保留最新 3 版（0.1.17, 0.1.16, 0.1.10）
    assert.deepEqual(copied, [
      "v0.1.10.en.md", "v0.1.10.zh.md",
      "v0.1.16.en.md", "v0.1.16.zh.md",
      "v0.1.17.en.md", "v0.1.17.zh.md",
    ]);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});
