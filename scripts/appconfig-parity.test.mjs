// R-99：AppConfig 生成模板（build.sh）与独立编译桩（java-tests.sh）三向对拍及正反例测试
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import {
  EXPECTED_CODEX_APP_CONFIG,
  EXPECTED_P4_APP_CONFIG,
  checkAppConfigParity,
  extractTestStubAppConfig,
  parseAppConfigJava,
  renderBuildAppConfig,
} from "./check-appconfig-parity.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "..");
const REAL_BUILD = fs.readFileSync(path.join(REPO, "scripts/build.sh"), "utf8");
const REAL_TESTS = fs.readFileSync(path.join(REPO, "scripts/java-tests.sh"), "utf8");

test("正例：真实仓库 build.sh 与 java-tests.sh 通过三向对拍（API + CLI），且固定 P4 禁用位均为 false", () => {
  const res = checkAppConfigParity({ root: REPO });
  assert.equal(res.ok, true, `真实仓库对拍失败:\n${res.errors.join("\n")}`);
  assert.equal(res.fieldCount, EXPECTED_P4_APP_CONFIG.fields.length);
  assert.equal(res.buildFields.BRIDGE_ONLY.value, false);
  assert.equal(res.buildFields.WITH_DEV_BRIDGE.value, false);
  assert.equal(res.buildFields.APP_ENGINE.value, "agy");
  assert.equal(res.codexBuildFields.APP_PKG.value, "ha.chi.codnexture");
  assert.equal(res.codexBuildFields.PORT.value, 9894);
  assert.equal(res.codexBuildFields.APP_LABEL.value, "Codnexture");
  assert.equal(res.codexBuildFields.APP_ENGINE.value, "codex");
  assert.equal(res.codexBuildFields.BRIDGE_ONLY.value, false);
  assert.equal(res.codexBuildFields.WITH_DEV_BRIDGE.value, false);
  assert.equal(res.stubFields.BRIDGE_ONLY.value, false);
  assert.equal(res.stubFields.WITH_DEV_BRIDGE.value, false);
  assert.equal(res.stubFields.APP_ENGINE.value, "agy");
  assert.equal(EXPECTED_CODEX_APP_CONFIG.fields.length, EXPECTED_P4_APP_CONFIG.fields.length);

  const cli = spawnSync(process.execPath, [path.join(HERE, "check-appconfig-parity.mjs")], {
    cwd: REPO,
    encoding: "utf8",
  });
  assert.equal(cli.status, 0, `CLI 应退出 0:\n${cli.stderr}\n${cli.stdout}`);
  assert.match(cli.stdout, /PASS appconfig-parity/);

  // 经由符号链接路径调用 CLI 时也必须真正执行（防 /data/user/0 <-> /data/data 别名静默空过）
  const linkDir = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-appcfg-link-"));
  try {
    const linkScript = path.join(linkDir, "check-appconfig-parity.mjs");
    fs.symlinkSync(path.join(HERE, "check-appconfig-parity.mjs"), linkScript);
    const viaLink = spawnSync(process.execPath, [linkScript, "--root", REPO], {
      cwd: REPO,
      encoding: "utf8",
    });
    assert.equal(viaLink.status, 0, `symlink CLI 应退出 0:\n${viaLink.stderr}\n${viaLink.stdout}`);
    assert.match(viaLink.stdout, /PASS appconfig-parity/);
  } finally {
    fs.rmSync(linkDir, { recursive: true, force: true });
  }
});

test("正例：scripts/build.sh 实跑参数守卫拒绝 --flavor=dev / FLAVOR=dev / --with-dev-bridge / WITH_DEV_BRIDGE=1", () => {
  const buildSh = path.join(REPO, "scripts/build.sh");
  const badInvocations = [
    { args: ["--flavor=dev"], env: {} },
    { args: ["--flavor", "dev"], env: {} },
    { args: ["--with-dev-bridge"], env: {} },
    { args: [], env: { FLAVOR: "dev" } },
    { args: [], env: { WITH_DEV_BRIDGE: "1" } },
    { args: [], env: { WITH_DEV_BRIDGE: "true" } },
    { args: ["--engine=unknown"], env: {} },
    { args: [], env: { ENGINE: "evil" } },
  ];
  for (const inv of badInvocations) {
    const r = spawnSync("sh", [buildSh, ...inv.args], {
      cwd: REPO,
      env: { ...process.env, ...inv.env },
      encoding: "utf8",
    });
    assert.notEqual(r.status, 0, `非法 P4 参数必须非零退出: args=${JSON.stringify(inv.args)} env=${JSON.stringify(inv.env)}`);
  }
});

test("反例 1（删字段必红）：build.sh 模板、java-tests.sh 桩任一端或双端同时删字段均必红", () => {
  const dropBuildLabel = REAL_BUILD.replace(/^\s*public static final String APP_LABEL = "\$APP_LABEL";\r?\n/m, "");
  assert.notEqual(dropBuildLabel, REAL_BUILD);
  const r1 = checkAppConfigParity({ buildShSrc: dropBuildLabel, javaTestsShSrc: REAL_TESTS });
  assert.equal(r1.ok, false, "build.sh 删 APP_LABEL 必须失败");
  assert.ok(r1.errors.some((e) => e.includes("APP_LABEL")), JSON.stringify(r1.errors));

  const dropStubPort = REAL_TESTS.replace(/^\s*public static final int PORT = 9893;\r?\n/m, "");
  assert.notEqual(dropStubPort, REAL_TESTS);
  const r2 = checkAppConfigParity({ buildShSrc: REAL_BUILD, javaTestsShSrc: dropStubPort });
  assert.equal(r2.ok, false, "java-tests.sh 删 PORT 必须失败");
  assert.ok(r2.errors.some((e) => e.includes("PORT")), JSON.stringify(r2.errors));

  // 双端同时删同一字段（防止两端同步删字段绕过）
  const dropBothStubLabel = REAL_TESTS.replace(/^\s*public static final String APP_LABEL = "HachiNeo";\r?\n/m, "");
  const r3 = checkAppConfigParity({ buildShSrc: dropBuildLabel, javaTestsShSrc: dropBothStubLabel });
  assert.equal(r3.ok, false, "双端同时删 APP_LABEL 仍必须被独立 P4 预期拦截");
  assert.ok(r3.errors.some((e) => e.includes("APP_LABEL")), JSON.stringify(r3.errors));
});

test("反例 2（错类型 / 多余漂移字段必红）：类型改为 long 或新增未登记字段必红", () => {
  const wrongTypeStub = REAL_TESTS.replace("public static final int PORT = 9893;", "public static final long PORT = 9893;");
  const r1 = checkAppConfigParity({ buildShSrc: REAL_BUILD, javaTestsShSrc: wrongTypeStub });
  assert.equal(r1.ok, false, "PORT 类型漂移必须失败");
  assert.ok(r1.errors.some((e) => e.includes("PORT") && e.includes("类型")), JSON.stringify(r1.errors));

  const extraFieldBuild = REAL_BUILD.replace(
    'public static final String APP_LABEL = "$APP_LABEL";',
    'public static final String APP_LABEL = "$APP_LABEL";\n    public static final boolean EXTRA_FLAG = false;',
  );
  const r2 = checkAppConfigParity({ buildShSrc: extraFieldBuild, javaTestsShSrc: REAL_TESTS });
  assert.equal(r2.ok, false, "build.sh 多出未登记字段必须失败");
  assert.ok(r2.errors.some((e) => e.includes("EXTRA_FLAG")), JSON.stringify(r2.errors));
});

test("反例 3（错默认值必红，含防自证双端同时改错）：PORT 或 APP_PKG 默认值错误均必红", () => {
  const wrongPortStub = REAL_TESTS.replace("public static final int PORT = 9893;", "public static final int PORT = 9999;");
  const r1 = checkAppConfigParity({ buildShSrc: REAL_BUILD, javaTestsShSrc: wrongPortStub });
  assert.equal(r1.ok, false, "stub 错默认值必红");
  assert.ok(r1.errors.some((e) => e.includes("PORT") && e.includes("默认值")), JSON.stringify(r1.errors));

  // 双端同时把 PORT 改成 9999：验证绝不是同一生成器自证
  const wrongPortBuild = REAL_BUILD.replace("APP_PORT=9893", "APP_PORT=9999");
  const r2 = checkAppConfigParity({ buildShSrc: wrongPortBuild, javaTestsShSrc: wrongPortStub });
  assert.equal(r2.ok, false, "双端同时改错 PORT 仍必须被固定 P4 预期拦截");
  assert.ok(r2.errors.some((e) => e.includes("PORT") && e.includes("9999")), JSON.stringify(r2.errors));

  const wrongLabelBuild = REAL_BUILD.replace('APP_LABEL="HachiNeo"', 'APP_LABEL="cccodroid"');
  const r3 = checkAppConfigParity({ buildShSrc: wrongLabelBuild, javaTestsShSrc: REAL_TESTS });
  assert.equal(r3.ok, false, "APP_LABEL 漂移必红");
  assert.ok(r3.errors.some((e) => e.includes("APP_LABEL")), JSON.stringify(r3.errors));
});

test("反例 4（禁用位误开必红）：WITH_DEV_BRIDGE=true 或 BRIDGE_ONLY=true（单端及双端同时误开）均必红", () => {
  // 4a. build.sh 误开 WITH_DEV_BRIDGE_BOOL="true"
  const devBridgeOnBuild = REAL_BUILD.replace('WITH_DEV_BRIDGE_BOOL="false"', 'WITH_DEV_BRIDGE_BOOL="true"');
  assert.notEqual(devBridgeOnBuild, REAL_BUILD);
  const r1 = checkAppConfigParity({ buildShSrc: devBridgeOnBuild, javaTestsShSrc: REAL_TESTS });
  assert.equal(r1.ok, false, "build.sh 误开 WITH_DEV_BRIDGE=true 必红");
  assert.ok(r1.errors.some((e) => e.includes("WITH_DEV_BRIDGE") && e.includes("P4")), JSON.stringify(r1.errors));

  // 4b. java-tests.sh 误开 WITH_DEV_BRIDGE = true
  const devBridgeOnStub = REAL_TESTS.replace("public static final boolean WITH_DEV_BRIDGE = false;", "public static final boolean WITH_DEV_BRIDGE = true;");
  const r2 = checkAppConfigParity({ buildShSrc: REAL_BUILD, javaTestsShSrc: devBridgeOnStub });
  assert.equal(r2.ok, false, "java-tests.sh 误开 WITH_DEV_BRIDGE=true 必红");
  assert.ok(r2.errors.some((e) => e.includes("WITH_DEV_BRIDGE") && e.includes("P4")), JSON.stringify(r2.errors));

  // 4c. 双端同时误开 WITH_DEV_BRIDGE=true（绝不能因为两端相等就放过！）
  const r3 = checkAppConfigParity({ buildShSrc: devBridgeOnBuild, javaTestsShSrc: devBridgeOnStub });
  assert.equal(r3.ok, false, "双端同时误开 WITH_DEV_BRIDGE=true 必红");
  assert.ok(r3.errors.filter((e) => e.includes("WITH_DEV_BRIDGE") && e.includes("P4")).length >= 2, JSON.stringify(r3.errors));

  // 4d. build.sh / java-tests.sh 单端与双端误开 BRIDGE_ONLY=true
  const bridgeOnlyOnBuild = REAL_BUILD.replace('BRIDGE_ONLY="false"', 'BRIDGE_ONLY="true"');
  const bridgeOnlyOnStub = REAL_TESTS.replace("public static final boolean BRIDGE_ONLY = false;", "public static final boolean BRIDGE_ONLY = true;");
  const r4 = checkAppConfigParity({ buildShSrc: bridgeOnlyOnBuild, javaTestsShSrc: REAL_TESTS });
  assert.equal(r4.ok, false, "build.sh 误开 BRIDGE_ONLY=true 必红");
  assert.ok(r4.errors.some((e) => e.includes("BRIDGE_ONLY") && e.includes("P4")), JSON.stringify(r4.errors));

  const r5 = checkAppConfigParity({ buildShSrc: REAL_BUILD, javaTestsShSrc: bridgeOnlyOnStub });
  assert.equal(r5.ok, false, "java-tests.sh 误开 BRIDGE_ONLY=true 必红");
  assert.ok(r5.errors.some((e) => e.includes("BRIDGE_ONLY") && e.includes("P4")), JSON.stringify(r5.errors));

  const r6 = checkAppConfigParity({ buildShSrc: bridgeOnlyOnBuild, javaTestsShSrc: bridgeOnlyOnStub });
  assert.equal(r6.ok, false, "双端同时误开 BRIDGE_ONLY=true 必红");
  assert.ok(r6.errors.filter((e) => e.includes("BRIDGE_ONLY") && e.includes("P4")).length >= 2, JSON.stringify(r6.errors));
});

test("反例 5：未展开 shell 变量残留、重复字段或缺失 heredoc 均必红", () => {
  const unresolvedBuild = REAL_BUILD.replace('APP_PKG = "$APP_PKG";', 'APP_PKG = "$UNSET_VAR";');
  const r1 = renderBuildAppConfig(unresolvedBuild);
  assert.ok(r1.errors.length > 0, "未定义 shell 变量必须报错");

  const dupJava = `
    package ha.chi.neo;
    public final class AppConfig {
      public static final int PORT = 9893;
      public static final int PORT = 9893;
    }
  `;
  const r2 = parseAppConfigJava(dupJava, "dup");
  assert.ok(r2.errors.some((e) => e.includes("重复声明")), JSON.stringify(r2.errors));

  const missingStub = extractTestStubAppConfig("#!/bin/sh\necho hi\n");
  assert.ok(missingStub.errors.length > 0, "缺少桩 heredoc 必须报错");
});
