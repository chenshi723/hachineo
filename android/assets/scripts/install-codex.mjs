// ─────────────────────────────────────────────────────────────────────
//  install-codex.mjs —— Codnexture (Codex 16KB) 终端与 Android 首装统一 CLI 入口
//
//  用法:
//    node install-codex.mjs [--force] [--release-base <url>]   下载并校验落盘 Codex（分代原子提交）
//    node install-codex.mjs [--force] --local-dir <dir>        从本地已解离线包目录验签校验安装 Codex
//    node install-codex.mjs --check [--release-base <url>]     查询本机安装态与远端清单（JSON）
//    node install-codex.mjs --recheck                          强制重算并核验本机 Codex 二进制安装封签（JSON）
//    node install-codex.mjs --recover                          恢复未完成的安装/卸载事务并输出 JSON
//    node install-codex.mjs --migrate-legacy [--manifest <f>]  用已验签清单导入旧扁平布局（无清单绝不伪造收据）
//    node install-codex.mjs --uninstall                        持久化卸载意图并卸载受管代（绝不碰用户配置）
//
//  向 stdout 输出 "@progress <已下字节> <总字节>"，供 Android Installer.run() 驱动首装进度条。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const modulePath = [
  path.resolve(here, "../gw/install-codex.mjs"),
  path.resolve(here, "../../../gateway/gw/install-codex.mjs"),
].find((p) => fs.existsSync(p));
if (!modulePath) {
  console.error("✗ 找不到 gateway/gw/install-codex.mjs");
  process.exit(1);
}

const inst = await import(pathToFileURL(modulePath).href);

const args = process.argv.slice(2);
let force = false;
let checkOnly = false;
let recheckOnly = false;
let recoverOnly = false;
let migrateLegacyOnly = false;
let manifestFile = "";
let uninstallOnly = false;
let localDir = "";
let releaseBase = process.env.CCAPP_CODEX_RELEASE_BASE || inst.DEFAULT_CODEX_RELEASE_BASE;
let cliCoordPid = 0;
let cliCoordToken = "";
for (let i = 0; i < args.length; i++) {
  const a = args[i];
  if (a === "--force") force = true;
  else if (a === "--check") checkOnly = true;
  else if (a === "--recheck") recheckOnly = true;
  else if (a === "--recover") recoverOnly = true;
  else if (a === "--migrate-legacy") migrateLegacyOnly = true;
  else if (a === "--manifest" && args[i + 1]) manifestFile = args[++i];
  else if (a === "--uninstall") uninstallOnly = true;
  else if (a === "--local-dir" && args[i + 1]) localDir = args[++i];
  else if (a === "--release-base" && args[i + 1]) releaseBase = args[++i];
  else if (a === "--coordinator-pid" && args[i + 1]) cliCoordPid = Number(args[++i]) || 0;
  else if (a === "--coordinator-token" && args[i + 1]) cliCoordToken = String(args[++i] || "");
}

const home = process.env.CCAPP_HOME || process.env.HOME || "";
const filesDir = process.env.CCAPP_PREFIX ? path.dirname(process.env.CCAPP_PREFIX) : (process.env.CCAPP_RUNTIME || "");
const coordinatorPid = cliCoordPid || Number(process.env.CCAPP_INSTALL_COORDINATOR_PID || 0) || 0;
const coordinatorToken = cliCoordToken || process.env.CCAPP_INSTALL_LOCK_TOKEN || "";
const allowLoopback = process.env.CCAPP_TEST === "1";
const testPubKey = allowLoopback && process.env.CCAPP_CODEX_PUBKEY_PEM ? process.env.CCAPP_CODEX_PUBKEY_PEM : "";
const publicKeyPem = !allowLoopback ? inst.CODEX_MANIFEST_PUBKEY_PEM : (testPubKey || undefined);

if (recoverOnly) {
  const res = await inst.recoverCodexInstallTx({ home, filesDir });
  console.log(JSON.stringify(res));
  process.exit(res.repairRequired ? 2 : 0);
}

if (migrateLegacyOnly) {
  let trustedManifest = null;
  if (manifestFile) {
    try { trustedManifest = JSON.parse(fs.readFileSync(manifestFile, "utf8")); } catch (err) {
      console.error(`✗ 读取清单失败：${err?.message || err}`);
      process.exit(1);
    }
  }
  const res = await inst.migrateLegacyCodexLayout({
    home,
    filesDir,
    trustedManifest,
    allowLoopback,
    ...(publicKeyPem ? { publicKeyPem } : {}),
  });
  console.log(JSON.stringify(res));
  process.exit(res.imported ? 0 : 2);
}

if (uninstallOnly) {
  const res = await inst.uninstallCodexBinary({ home, filesDir });
  console.log(JSON.stringify(res));
  process.exit(res.ok ? 0 : 1);
}

if (recheckOnly) {
  const seal = inst.verifyCodexBinarySeal({ home, recheck: true });
  console.log(JSON.stringify(seal));
  process.exit(seal.ok ? 0 : 1);
}

if (checkOnly) {
  const installed = inst.isCodexInstalled({ home });
  const state = inst.readCodexInstallState({ home });
  const seal = inst.verifyCodexBinarySeal({ home });
  let remote = null;
  let remoteError = "";
  try {
    const m = await inst.fetchCodexManifest({ releaseBase, allowLoopback, ...(publicKeyPem ? { publicKeyPem } : {}) });
    remote = {
      version: m.version,
      tag: m.tag,
      codexVersion: m.codexVersion,
      asset: m.asset,
      sizeZst: m.sizeZst,
      sizeBin: m.sizeBin,
    };
  } catch (err) {
    remoteError = String(err?.message || err);
  }
  console.log(JSON.stringify({ installed, binPath: inst.codexBinaryPath({ home }), state, seal, remote, remoteError }));
  process.exit(0);
}

if (!force && inst.isCodexInstalled({ home }) && inst.verifyCodexBinarySeal({ home }).ok) {
  const st = inst.readCodexInstallState({ home });
  console.log(`✓ Codex CLI 已就绪${st?.version ? ` (${st.version})` : ""}：${inst.codexBinaryPath({ home })}`);
  process.exit(0);
}

let lastEmitAt = 0;
let lastEmitBytes = -1;
const probes = inst.createCodexInstallProbes({
  home,
  ...(publicKeyPem ? { publicKeyPem } : {}),
});
try {
  const result = await inst.installCodexBinary({
    home,
    filesDir,
    force,
    ...(localDir ? { localDir } : {}),
    releaseBase,
    allowLoopback,
    ...probes,
    ...(coordinatorPid > 0 ? { coordinatorPid } : {}),
    ...(coordinatorToken ? { coordinatorToken } : {}),
    ...(publicKeyPem ? { publicKeyPem } : {}),
    concurrency: inst.DEFAULT_CONCURRENCY,
    onStage(stage, info) {
      if (stage === "manifest") console.log(info?.local ? "核验本地 Codex 离线包签名与清单…" : "获取 Codex 16KB 发行清单…");
      else if (stage === "download") {
        const mb = info?.sizeZst ? ` (${(info.sizeZst / 1048576).toFixed(1)} MB)` : "";
        console.log(`多路并发下载 Codex ${info?.version || ""}${mb}…`);
      } else if (stage === "decompress") {
        console.log("校验双 SHA-256 并流式解压 zstd…");
      }
    },
    onProgress({ received, total }) {
      const now = Date.now();
      const done = total > 0 && received >= total;
      if (!done && now - lastEmitAt < 120 && received - lastEmitBytes < 262144) return;
      lastEmitAt = now;
      lastEmitBytes = received;
      if (total > 0) console.log(`@progress ${received} ${total}`);
    },
  });
  console.log(`✓ Codex CLI (${result.version}) 安装完成（${result.mode}, ${(result.bytesBin / 1048576).toFixed(1)} MB）`);
} catch (err) {
  console.error(`✗ Codex CLI 安装失败：${err?.message || err}`);
  process.exit(1);
}
