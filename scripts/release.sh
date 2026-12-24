#!/system/bin/sh
# ─────────────────────────────────────────────────────────────────────
#  release.sh —— 发布双目标 APK（Q4=A）：按引擎指向各自公开仓（agy -> chenshi723/hachineo，codex -> chenshi723/codnexture）
#                建 GitHub Release（tag v<版本>）并上传 dist/<hachineo|codnexture>.apk 与 -36.apk
#
#  APK 在构建机上签名（发布钥匙不进 CI），所以 Release 也从这里建。
#  认证：优先用 TOKEN 文件（如 ~/.bldtools/gh-token-HachiNeo），没有则回落到 `gh auth token`。
#  用法:  sh scripts/release.sh                         默认 ENGINE=agy（HachiNeo -> chenshi723/hachineo），先分别出 targetSdk 28 / 36 双包
#         ENGINE=codex sh scripts/release.sh            发布 Codnexture（-> chenshi723/codnexture，可用 REPO=... 显式覆盖）
#         NOTES=说明.md NOTES_EN=notes.en.md sh scripts/release.sh   （缺省用 android/assets/whatsnew[-codex]/v<版本>.*.md）
#  规则（Q4=A）：28/36 双产物均必须存在且通过离线清单校验；缺件立即报错退出，绝不静默降级或推断删除远端资产。
#  说明是中英双语：中文在前，--- 之后是 ## English。NOTES_EN 缺省时英文部分只有安装与校验
#  正式版直接发；tag 带后缀（v0.2.0-beta1）的标成预发布，App 内更新检查只认正式版
# ─────────────────────────────────────────────────────────────────────
set -e
if [ -z "${ENGINE:-}" ] && [ -n "${APP_ENGINE:-}" ]; then ENGINE="$APP_ENGINE"; fi
ENGINE=${ENGINE:-agy}
APP_ENGINE="$ENGINE"
case "$ENGINE" in
  agy)
    APP_LABEL="HachiNeo"
    APK_NAME="hachineo.apk"
    APK36_NAME="hachineo-36.apk"
    WN_DIR="whatsnew"
    CL_DIR="changelog"
    DEFAULT_REPO="chenshi723/hachineo"
    ;;
  codex)
    APP_LABEL="Codnexture"
    APK_NAME="codnexture.apk"
    APK36_NAME="codnexture-36.apk"
    WN_DIR="whatsnew-codex"
    CL_DIR="changelog-codex"
    DEFAULT_REPO="chenshi723/codnexture"
    ;;
  *)
    echo "✗ 非法 ENGINE=$ENGINE（仅支持 agy | codex）" >&2
    exit 1
    ;;
esac
ROOT=$(cd "$(dirname "$0")/.." && pwd)
OLDB=/data/user/0/li.dsh.claudecli/files/bldtools
[ -d "$OLDB" ] || OLDB=${BLDTOOLS:-$HOME/.bldtools}
TOKEN=${TOKEN:-$OLDB/gh-token-HachiNeo}
DEVKIT_REPO="chenshi723/hachineo"
REPO=${REPO:-$DEFAULT_REPO}
APK="$ROOT/dist/$APK_NAME"
# 双方案（Q4=A）：targetSdk 28 与 targetSdk 36 两份 APK 均必须齐备
APK36="$ROOT/dist/$APK36_NAME"
if [ -s "$TOKEN" ]; then
  GH_TOKEN_VAL=$(cat "$TOKEN" | tr -d '\r\n')
elif command -v gh >/dev/null 2>&1; then
  GH_TOKEN_VAL=$(gh auth token 2>/dev/null || true)
fi
[ -n "$GH_TOKEN_VAL" ] || { echo "✗ 找不到 GitHub Token（既没有 $TOKEN，也没有已登录的 gh CLI）"; exit 1; }
[ -s "$APK" ] || { echo "✗ 缺少 targetSdk 28 产物 $APK，请先运行 ENGINE=$ENGINE sh scripts/build.sh（Q4=A 要求双产物齐全）"; exit 1; }
[ -s "$APK36" ] || { echo "✗ 缺少 targetSdk 36 产物 $APK36，请先运行 ENGINE=$ENGINE TARGET_SDK=36 sh scripts/build.sh（Q4=A 要求双产物齐全）"; exit 1; }
VER=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$ROOT/android/AndroidManifest.xml")
TAG="v$VER"
[ -z "$(git -C "$ROOT" status --porcelain)" ] || { echo "✗ 工作区有未提交的改动，发布要对应一个确定的提交"; exit 1; }
DEVKIT=$(sed -n 's|.*/download/\([^/]*\)/.*|\1|p' "$ROOT/devkit-sources.txt" | head -1)
COMMIT=$(git -C "$ROOT" rev-parse HEAD)
ORIGIN_REPO=$(git -C "$ROOT" remote get-url origin 2>/dev/null | sed -E 's#.*github\.com[:/]([^/]+/[^/.]+)(\.git)?$#\1#' || true)
git -C "$ROOT" fetch -q origin main 2>/dev/null || true
git -C "$ROOT" merge-base --is-ancestor "$COMMIT" origin/main 2>/dev/null || { echo "✗ 提交 ${COMMIT%${COMMIT#???????}} 还没推到 origin/main，先 git push"; exit 1; }

W="$ROOT/android/assets/$WN_DIR"
[ -z "$NOTES" ] && [ -s "$W/$TAG.zh.md" ] && NOTES="$W/$TAG.zh.md"
[ -z "$NOTES_EN" ] && [ -s "$W/$TAG.en.md" ] && NOTES_EN="$W/$TAG.en.md"
[ -z "$NOTES" ] && echo "⚠ 没有更新说明：$W/$TAG.zh.md（App 里也不会弹）"
[ -n "$NOTES" ] && [ -z "$NOTES_EN" ] && echo "⚠ 只给了中文说明（NOTES），没给英文（NOTES_EN）"
grep -q "\"v\":\"$VER\"" "$ROOT/gateway/web/$CL_DIR/zh.json" 2>/dev/null || echo "⚠ 更新日志里没有 $TAG：这个包里的「更新日志」页会缺这一版（先更新 gateway/web/$CL_DIR 后重新打包）"
export ROOT ENGINE APP_ENGINE APP_LABEL APK_NAME APK36_NAME GH_TOKEN_VAL REPO DEVKIT_REPO ORIGIN_REPO TAG COMMIT DEVKIT APK APK36 NOTES NOTES_EN
node --input-type=module -e '
import fs from "node:fs";
import path from "node:path";
import { pathToFileURL } from "node:url";

const { ROOT, ENGINE, APP_LABEL, APK_NAME, APK36_NAME, GH_TOKEN_VAL, REPO, DEVKIT_REPO, ORIGIN_REPO, TAG, COMMIT, DEVKIT, APK, APK36, NOTES, NOTES_EN } = process.env;
const crossRepo = Boolean(ORIGIN_REPO && ORIGIN_REPO !== REPO);
const { buildReleaseManifest, formatReleaseBody, planReleaseUpload } = await import(
  pathToFileURL(path.join(ROOT, "scripts/release-manifest.mjs")).href
);

// 离线强制校验 Q4=A 双产物清单（28/36 缺一或非有效 APK 立即报错，触网前即拦截）
const manifest = buildReleaseManifest({
  rootDir: ROOT,
  engine: ENGINE,
  assetPaths: { [APK_NAME]: APK, [APK36_NAME]: APK36 },
});
const readNotes = (p) => (p ? fs.readFileSync(p, "utf8") : "");
const body = formatReleaseBody({
  manifest,
  engine: ENGINE,
  repo: DEVKIT_REPO,
  devkitTag: DEVKIT,
  commit: COMMIT,
  notesZh: readNotes(NOTES),
  notesEn: readNotes(NOTES_EN),
});

const auth = { authorization: "Bearer " + GH_TOKEN_VAL.trim(), accept: "application/vnd.github+json", "x-github-api-version": "2022-11-28" };
const api = async (method, url, reqBody, extra = {}) => {
  const r = await fetch(url, { method, headers: { ...auth, ...extra }, body: reqBody });
  const t = await r.text();
  if (!r.ok) throw new Error(`${method} ${url} → HTTP ${r.status}: ${t.slice(0, 300)}`);
  return t ? JSON.parse(t) : {};
};

let rel;
try { rel = await api("GET", `https://api.github.com/repos/${REPO}/releases/tags/${TAG}`); }
catch { /* tag 尚未创建 Release，转入新建分支 */ }
if (rel) {
  if (!crossRepo) {
    const ref = await api("GET", `https://api.github.com/repos/${REPO}/git/ref/tags/${TAG}`);
    let sha = ref.object.sha;
    if (ref.object.type === "tag") sha = (await api("GET", ref.object.url)).object.sha;
    if (sha !== COMMIT) { console.error("✗ " + TAG + " 已指向 " + sha.slice(0, 12) + "，和这次的提交 " + COMMIT.slice(0, 12) + " 不同：换个版本号，或先手动删掉那个 Release 和 tag"); process.exit(1); }
  }
  rel.patchBody = true;
  console.log("  已有 Release " + TAG + (crossRepo ? "（跨仓公开下载仓模式）" : "（同一提交）") + "，更新附件和正文");
} else {
  const targetCommitish = crossRepo ? "main" : COMMIT;
  rel = await api("POST", `https://api.github.com/repos/${REPO}/releases`, JSON.stringify({ tag_name: TAG, target_commitish: targetCommitish, name: APP_LABEL + " " + TAG, body, prerelease: TAG.includes("-") }));
  console.log("  已建 Release " + TAG + (crossRepo ? "（target=main，跨仓发布）" : ""));
}

const plan = planReleaseUpload({ manifest, existingAssets: rel.assets || [] });
for (const oldAsset of plan.replaceDeletes) {
  await api("DELETE", oldAsset.url);
}
for (const item of plan.uploads) {
  const up = rel.upload_url.replace(/\{.*\}$/, "") + "?name=" + item.name;
  const asset = await api("POST", up, fs.readFileSync(item.filePath), { "content-type": item.contentType });
  console.log("  ✓ " + asset.browser_download_url + "  " + (asset.size / 1048576).toFixed(2) + " MB");
}
if (rel.patchBody) {
  const hasOtherEngineApk = plan.untouchedRemoteAssets.some((a) => /^(hachineo|codnexture)(-36)?\.apk$/i.test(String(a.name || "")));
  let nextBody = body;
  if (hasOtherEngineApk && typeof rel.body === "string" && rel.body.trim()) {
    const startMark = `<!-- ${ENGINE}-assets -->`;
    const endMark = `<!-- /${ENGINE}-assets -->`;
    const a28 = manifest.byName[APK_NAME];
    const a36 = manifest.byName[APK36_NAME];
    const block = [
      startMark,
      `### ${APP_LABEL} APK`,
      `- \`${a28.assetName}\` sha256: \`${a28.sha256}\``,
      `- \`${a36.assetName}\` (targetSdk ${a36.targetSdk}) sha256: \`${a36.sha256}\``,
      endMark,
    ].join("\n");
    const markerRe = new RegExp(`${startMark}[\\s\\S]*?${endMark}`);
    nextBody = markerRe.test(rel.body)
      ? rel.body.replace(markerRe, block)
      : `${rel.body.trimEnd()}\n\n${block}`;
  }
  await api("PATCH", rel.url, JSON.stringify({ body: nextBody }));
  console.log("  ✓ 正文已按这次的包更新");
}
console.log("  " + rel.html_url);
'
