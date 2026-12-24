// Stage 4A 契约回归测试：静态宿主短说明、无损 TOML 单写者、防复活墓碑、Skills 修订与 MCP 状态分页（[20]–[24][50]）
import "../gw/config.mjs";
import { describe, it } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { CFG } from "../gw/config.mjs";
import { getHostBrief, HOST_BRIEF_VERSION } from "../gw/host-brief.mjs";
import { buildCodexAndroidDeveloperInstructions } from "../gw/codex-instructions.mjs";
import { readTomlStrict } from "../gw/toml-codec.mjs";
import {
  mutateCodexMcpToml,
  mutateCodexSkillOverrideToml,
  readCodexExtensionsSnapshot,
  readMcpTombstones,
} from "../gw/extension-store.mjs";
import { readCodexSkillOverrideDetails } from "../gw/engine-catalog.mjs";
import {
  computeShardConfigFingerprint,
  linkSharedSkills,
  prepareShardDirs,
  rescueOrphanShardMcpServersIfNeeded,
  syncGlobalMcpCredsToShard,
  syncWarmShardLinks,
} from "../gw/codex-pool-dirs.mjs";
import { computeInstructionFilesDigest, computeSkillsDiscoveryDigest } from "../gw/codex-pool-helpers.mjs";
import { createMcpManager } from "../gw/codex-ext.mjs";
import { bindEnginePorts, isEnginePortsBound } from "../gw/engine-port.mjs";
import { CODEX_ENGINE_PORTS } from "../gw/engine-codex-adapter.mjs";
import { listMcp } from "../gw/ext-cli.mjs";

function mkTmp(prefix) {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

function writeFile(fp, content) {
  fs.mkdirSync(path.dirname(fp), { recursive: true });
  fs.writeFileSync(fp, content, { mode: 0o600 });
}

describe("Stage 4A: 宿主短说明、无损 TOML 单写者、Skills 修订与 MCP 状态 [20]–[24][50]", () => {
  it("[20] host-brief.mjs 与 codex-instructions.mjs 默认输出静态短说明，无动态硬件/组件/cwd 抖动且双端零串台", () => {
    const cxZh = getHostBrief({ engine: "codex", locale: "zh", workspace: "/ws", sharedDir: "/sdcard/codnexture" });
    const cxZh2 = getHostBrief({ engine: "codex", locale: "zh", workspace: "/ws", sharedDir: "/sdcard/codnexture" });
    assert.equal(cxZh.version, HOST_BRIEF_VERSION);
    assert.equal(cxZh.templateId, "codnexture-chat-v1");
    assert.equal(cxZh.digest, cxZh2.digest);
    assert.equal(cxZh.text, cxZh2.text);
    assert.doesNotMatch(cxZh.text, /HachiNeo|Antigravity|TOOLS\.md|已装组件|本机硬件/);

    const agyZh = getHostBrief({ engine: "agy", locale: "zh", workspace: "/ws", sharedDir: "/sdcard/hachineo", includeRuntimeSkillHint: true });
    assert.equal(agyZh.templateId, "hachineo-chat-v1");
    assert.match(agyZh.text, /HachiNeo 本机环境/);
    assert.match(agyZh.text, /hachineo-runtime/);
    assert.doesNotMatch(agyZh.text, /Codnexture|codex-chatgpt/);

    const i1 = buildCodexAndroidDeveloperInstructions({ cwd: "/ws/proj-a", workspace: "/ws", sharedDir: "/sdcard/codnexture" });
    const i2 = buildCodexAndroidDeveloperInstructions({ cwd: "/ws/proj-b", workspace: "/ws", sharedDir: "/sdcard/codnexture" });
    assert.equal(i1, i2, "默认 developer_instructions 必须跨 cwd 保持静态一致");
    assert.ok(!i1.includes("proj-a") && !i1.includes("proj-b"));
  });

  it("[21][22][50] computeShardConfigFingerprint 纯只读不触盘；extension-store 支持 expectedRevision 冲突检出、无损保留与墓碑防复活", () => {
    const root = mkTmp("s4a-store-");
    const shardsBase = path.join(root, "shards");
    const userHome = path.join(root, "user-codex");
    const orphanHome = path.join(shardsBase, "111111111111111111111111", "home");
    try {
      fs.mkdirSync(userHome, { recursive: true });
      writeFile(path.join(orphanHome, "config.toml"), [
        "[mcp_servers.orphan_user]",
        'url = "https://orphan.example/mcp"',
        "",
        "[mcp_servers.device]",
        'command = "node"',
        'args = ["/app/bin/device-mcp.mjs"]',
        "",
      ].join("\n"));

      // 1. computeShardConfigFingerprint 绝不执行救援写盘
      const fp1 = computeShardConfigFingerprint({ cwd: root, model: "gpt-5.4" }, { userHome, shardsBaseDir: shardsBase });
      assert.equal(fs.existsSync(path.join(shardsBase, ".mcp-shard-rescue-v1")), false, "指纹计算必须是纯只读的");
      assert.equal(fs.existsSync(path.join(userHome, "config.toml")), false);
      const fpSameModel = computeShardConfigFingerprint({ cwd: root, model: "gpt-6.3-astra" }, { userHome });
      assert.equal(fp1.fingerprint, fpSameModel.fingerprint, "同配置下切换每轮 model 不应抖动热分片指纹");
      const fp2 = computeShardConfigFingerprint({ cwd: root, modelProvider: "codex-relay" }, { userHome });
      assert.notEqual(fp1.fingerprint, fp2.fingerprint, "modelProvider 变更必须反映到分片指纹");

      // 2. 删除墓碑防复活 + 设备 MCP 永不进入全局救援
      const add = mutateCodexMcpToml(userHome, "add", {
        name: "orphan_user",
        url: "https://user.example/mcp",
        enabledTools: [],
      }, { markUserConf: false });
      assert.equal(add.ok, true);
      const snap = readCodexExtensionsSnapshot(userHome);
      assert.equal(snap.ok, true);
      assert.ok(snap.revision.length === 64);

      // expectedRevision 冲突校验
      const conflict = mutateCodexMcpToml(userHome, "edit", {
        name: "orphan_user",
        url: "https://user2.example/mcp",
      }, { expectedRevision: "0".repeat(64), markUserConf: false });
      assert.equal(conflict.ok, false);
      assert.equal(conflict.code, "REVISION_CONFLICT");
      assert.equal(conflict.currentRevision, snap.revision);

      // 删除后写入墓碑
      const rm = mutateCodexMcpToml(userHome, "remove", { name: "orphan_user" }, { expectedRevision: snap.revision, markUserConf: false });
      assert.equal(rm.ok, true);
      assert.equal(readMcpTombstones(userHome).has("orphan_user"), true);

      // 即使此时首次执行旧分片救援：墓碑中的 orphan_user 和临时 device MCP 都绝不被写回全局
      const rescued = rescueOrphanShardMcpServersIfNeeded(shardsBase, userHome);
      assert.deepEqual(rescued.rescued, []);
      const afterSnap = readCodexExtensionsSnapshot(userHome);
      assert.equal(afterSnap.mcp.some((m) => m.name === "orphan_user" || m.name === "device"), false);
    } finally {
      fs.rmSync(root, { recursive: true, force: true });
    }
  });

  it("[22] syncGlobalMcpCredsToShard 以 0600 普通文件同步（严禁软链）且变更触发分片指纹刷新", () => {
    const root = mkTmp("s4a-mcp-creds-");
    const userHome = path.join(root, "user-codex");
    const shardHome = path.join(root, "shard-home");
    try {
      fs.mkdirSync(userHome, { recursive: true });
      fs.mkdirSync(shardHome, { recursive: true });
      const fpBefore = computeShardConfigFingerprint({ cwd: root }, { userHome }).fingerprint;
      writeFile(path.join(userHome, ".credentials.json"), JSON.stringify({ mcp: { demo: { token: "fixture-tok-1" } } }));
      const fpAfter = computeShardConfigFingerprint({ cwd: root }, { userHome }).fingerprint;
      assert.notEqual(fpBefore, fpAfter, "MCP OAuth 凭据文件变化必须刷新分片指纹");

      const synced = syncGlobalMcpCredsToShard(userHome, shardHome);
      assert.equal(synced.synced, true);
      const dst = path.join(shardHome, ".credentials.json");
      const st = fs.lstatSync(dst);
      assert.equal(st.isSymbolicLink(), false, "上游使用 O_NOFOLLOW，绝不能把 .credentials.json 建成软链");
      assert.equal(st.isFile(), true);
      assert.equal(st.mode & 0o777, 0o600);
    } finally {
      fs.rmSync(root, { recursive: true, force: true });
    }
  });

  it("[23] createMcpManager 支持 nextCursor 分页、对象形 tools/runtimeStatus/toolsError 及缺席清理；listMcp 区分 configured 与 ready", async (t) => {
    const mgr = createMcpManager();
    const calls = [];
    let phase = 1;
    const fakeClient = {
      request: async (method, params) => {
        calls.push({ method, params });
        if (phase === 1) {
          if (!params.cursor) {
            return {
              data: [{ name: "srv_a", runtimeStatus: "connected", tools: { search: {}, fetch: {} }, authStatus: "authenticated" }],
              nextCursor: "page-2",
            };
          }
          return {
            data: [{ name: "srv_b", runtimeStatus: "failed", tools: {}, toolsError: "bad token sk-1234567890abcdef12345678" }],
            nextCursor: null,
          };
        }
        return {
          data: [{ name: "srv_a", runtimeStatus: "ready", tools: ["search"] }],
          nextCursor: null,
        };
      },
    };
    const r1 = await mgr.listOnDemand(fakeClient);
    assert.equal(calls.length, 2, "必须遍历 nextCursor 拉取全部分页");
    assert.equal(r1.servers.length, 2);
    const a = r1.servers.find((s) => s.name === "srv_a");
    const b = r1.servers.find((s) => s.name === "srv_b");
    assert.equal(a.status, "ready");
    assert.deepEqual(a.tools, ["search", "fetch"]);
    assert.equal(b.status, "failed");
    assert.ok(b.error && !b.error.includes("sk-1234567890abcdef12345678"), "toolsError 中的密钥必须脱敏");

    // 全量刷新后已移除的 srv_b 必须从缓存清理
    phase = 2;
    const r2 = await mgr.listOnDemand(fakeClient);
    assert.deepEqual(r2.servers.map((s) => s.name), ["srv_a"]);

    // ext-cli listMcp：未获得 live 状态的已配置项报 configured + ok:false + liveVerified:false，仅 live ready 报 ok:true
    const prevCodexHome = process.env.CODEX_HOME;
    const tmpCodex = mkTmp("s4a-listmcp-");
    process.env.CODEX_HOME = tmpCodex;
    writeFile(path.join(tmpCodex, "config.toml"), [
      "[mcp_servers.srv_a]",
      'url = "https://a.example/mcp"',
      "",
      "[mcp_servers.unverified_srv]",
      'command = "echo"',
      'args = ["hi"]',
      "",
    ].join("\n"));
    if (isEnginePortsBound()) bindEnginePorts(null);
    bindEnginePorts({
      ...CODEX_ENGINE_PORTS,
      pool: { ...CODEX_ENGINE_PORTS.pool, mcpManager: () => mgr },
    });
    t.after(() => {
      bindEnginePorts(null);
      if (prevCodexHome === undefined) delete process.env.CODEX_HOME;
      else process.env.CODEX_HOME = prevCodexHome;
      fs.rmSync(tmpCodex, { recursive: true, force: true });
    });

    const list = await listMcp();
    const itemA = list.find((x) => x.name === "srv_a");
    const itemU = list.find((x) => x.name === "unverified_srv");
    assert.equal(itemA.status, "ready");
    assert.equal(itemA.ok, true);
    assert.equal(itemA.liveVerified, true);
    assert.equal(itemU.status, "configured");
    assert.equal(itemU.ok, false, "未做实时验证的已配置 MCP 不得虚报 ok:true");
    assert.equal(itemU.liveVerified, false);
  });

  it("[24] Skills 发现修订摘要、按 path 禁用、热分片重链与祖先目录 AGENTS.md 发现链", () => {
    const root = mkTmp("s4a-skills-");
    const userHome = path.join(root, "user-codex");
    const shardHome = path.join(root, "shard-home");
    const repoRoot = path.join(root, "repo");
    const subCwd = path.join(repoRoot, "packages", "app");
    try {
      fs.mkdirSync(path.join(repoRoot, ".git"), { recursive: true });
      fs.mkdirSync(subCwd, { recursive: true });
      fs.mkdirSync(shardHome, { recursive: true });

      // 1. 祖先目录 AGENTS.md 变化必须改变 instructionsDigest
      const d0 = computeInstructionFilesDigest(userHome, subCwd);
      writeFile(path.join(repoRoot, "AGENTS.md"), "# Repo Root Instructions\n");
      const d1 = computeInstructionFilesDigest(userHome, subCwd);
      assert.notEqual(d0, d1, "父目录仓库根 AGENTS.md 变动必须纳入指令摘要");

      // 2. Skills 新增/修改变动必须改变 skillsDigest（跳过软链 SKILL.md）
      const skDir = path.join(userHome, "skills", "alpha-skill");
      const s0 = computeSkillsDiscoveryDigest(userHome, subCwd);
      writeFile(path.join(skDir, "SKILL.md"), "---\nname: alpha-skill\ndescription: v1\n---\nBody\n");
      const s1 = computeSkillsDiscoveryDigest(userHome, subCwd);
      assert.notEqual(s0, s1);
      writeFile(path.join(skDir, "SKILL.md"), "---\nname: alpha-skill\ndescription: v2\n---\nBody\n");
      const s2 = computeSkillsDiscoveryDigest(userHome, subCwd);
      assert.notEqual(s1, s2);

      // 3. 按 path 禁用 [[skills.config]]，linkSharedSkills 与 prepareShardDirs 均生效
      const skReal = fs.realpathSync(skDir);
      const ovRes = mutateCodexSkillOverrideToml(userHome, { path: skReal }, false, { markUserConf: false });
      assert.equal(ovRes.ok, true);
      const details = readCodexSkillOverrideDetails(CFG.home, userHome);
      assert.equal(details.byPath[skReal], false);

      linkSharedSkills(userHome, shardHome, new Set(), new Set([skReal]));
      assert.equal(fs.existsSync(path.join(shardHome, "skills", "alpha-skill")), false, "按路径禁用的技能不得链入分片");

      // 4. 解除禁用后热分片重链立即生效，且 prepareShardDirs 将 path 禁用写入 config.toml
      syncWarmShardLinks(userHome, shardHome, [], []);
      assert.equal(fs.existsSync(path.join(shardHome, "skills", "alpha-skill")), true, "热分片重链必须同步最新技能软链");

      const shard2 = path.join(root, "shard-2");
      const sqliteDir = path.join(root, "sqlite");
      const prevCodex = process.env.CODEX_HOME;
      process.env.CODEX_HOME = userHome;
      try {
        prepareShardDirs({ codexHome: shard2, codexSqliteHome: sqliteDir }, {}, path.join(root, "shards"), {
          cwd: subCwd,
          trusted: true,
        });
      } finally {
        if (prevCodex === undefined) delete process.env.CODEX_HOME;
        else process.env.CODEX_HOME = prevCodex;
      }
      const shardToml = readTomlStrict(path.join(shard2, "config.toml")).text;
      assert.ok(shardToml.includes(`path = ${JSON.stringify(skReal)}`), "分片 config.toml 必须保留 path 级 [[skills.config]] 禁用");
    } finally {
      fs.rmSync(root, { recursive: true, force: true });
    }
  });
});
