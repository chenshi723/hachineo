package ha.chi.neo;

import ha.chi.neo.ui.model.MiniJson;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Updater 的双引擎（HachiNeo / Codnexture）自更新与渠道护栏助手（从 Updater.java 拆出以严守根文件行数红线）：
 *   1. 按引擎隔离发布证书指纹（C5-01），防止 Codnexture 用 HachiNeo 证书验签自锁或跨品牌误认；
 *   2. 跨多条非草稿 Release 向后扫描目标 APK 资产（C2-04），跳过不含 codnexture*.apk 的主版本 Release；
 *   3. Codex 变体禁用 AGY 渠道/钉版本切换（C5-09），杜绝调起 probeClaudeOnline() / install-agy.mjs；
 *   4. 统一提供按当前应用品牌与 CLI 名称渲染的更新/验签文案（C5-12 / C2-16）。
 */
final class UpdaterCodexHelper {
    /** HachiNeo 发布证书 DER 的 SHA-256（同 Apk.signer）。 */
    static final String SIGNER_HACHINEO = "5417d75989dbd0b0563751ee69a88a3980c0ad531824bddea41bd7cadef40a90";
    /** Codnexture 发布/开发证书 DER 的 SHA-256（来自 ~/.bldtools/codnexture-dev.json 实测）。 */
    static final String SIGNER_CODNEXTURE = "851cb71c65975e230b315f64c3f536841009b781fc4556375a3af25f15530fe6";
    static final String REPO_HACHINEO = "chenshi723/hachineo";
    static final String REPO_CODNEXTURE = "chenshi723/codnexture";

    private static final String[] SIGNERS_HACHINEO = { SIGNER_HACHINEO };
    private static final String[] SIGNERS_CODNEXTURE = { SIGNER_CODNEXTURE };

    private UpdaterCodexHelper() {}

    /** 按引擎返回允许的 APK 发布证书 SHA-256 列表。 */
    static String[] allowedSigners(String engine) {
        return CodexFirstRunHelper.isCodexEngine(engine) ? SIGNERS_CODNEXTURE.clone() : SIGNERS_HACHINEO.clone();
    }

    /** 校验 APK 签名指纹是否属于指定引擎的钉死发布证书（严格隔离 HachiNeo 与 Codnexture）。 */
    static boolean isAllowedSigner(String engine, String sha256) {
        if (sha256 == null) return false;
        String norm = sha256.trim().toLowerCase(Locale.ROOT);
        if (norm.isEmpty()) return false;
        for (String ok : allowedSigners(engine)) {
            if (ok.equals(norm)) return true;
        }
        return false;
    }

    static String apkName(String engine, String flavor) {
        boolean cx = CodexFirstRunHelper.isCodexEngine(engine);
        return "36".equals(flavor)
            ? (cx ? "codnexture-36.apk" : "hachineo-36.apk")
            : (cx ? "codnexture.apk" : "hachineo.apk");
    }

    static String stagedApkPrefix(String engine) {
        return CodexFirstRunHelper.isCodexEngine(engine) ? "codnexture-" : "hachineo-";
    }

    /** AGY 专属的 stable/latest/pinned 渠道切换在 Codex 变体上不适用，必须短路。 */
    static boolean isChannelSetSupported(String engine) {
        return !CodexFirstRunHelper.isCodexEngine(engine);
    }

    /** 按引擎返回应用本体 APK 的 GitHub Releases 仓库（Devkit 仍固定走 HachiNeo 主仓）。 */
    static String appUpdateRepo(String engine) {
        return CodexFirstRunHelper.isCodexEngine(engine) ? REPO_CODNEXTURE : REPO_HACHINEO;
    }

    /** 按引擎隔离应用本体更新清单的 ETag 缓存目录，避免 Codnexture App 源与 HachiNeo Devkit 源碰撞。 */
    static File appFeedCacheDir(File home, String engine) {
        return new File(home, CodexFirstRunHelper.isCodexEngine(engine) ? ".cache/codnexture-app" : ".cache/hachineo");
    }

    /**
     * 开源版双旗舰（HachiNeo 与 Codnexture）均放行各自独立仓的应用本体自更新。
     */
    static boolean isAppSelfUpdateBlocked(String engine) {
        return false;
    }

    /** 拉取独立应用仓（如 chenshi723/codnexture）的 Releases 列表，支持 ETag 304 与签名静态清单回落。 */
    static JSONArray fetchAppReleases(String apiUrl, String repo, File cacheDir, String[] outErr, boolean[] outRateLimited) {
        UpdateFeed.FetchResult fr = UpdateFeed.fetchGitHub(apiUrl, UpdateFeed.staticFallbackFor(apiUrl, repo), repo, cacheDir, 0);
        if (outErr != null && outErr.length > 0) outErr[0] = fr.error != null ? fr.error : "";
        if (outRateLimited != null && outRateLimited.length > 0) outRateLimited[0] = fr.rateLimited;
        return fr.list;
    }

    /** 应用本体更新列表不可达时统一写入新鲜度与错误状态（绝不触碰 devkit）。 */
    static void onAppFetchError(Updater.Item app, boolean rateLimited, String rawErr) {
        String raw = rawErr != null ? rawErr : "";
        String err = rateLimited ? raw : Tr.t("连不上 GitHub：") + raw;
        long now = System.currentTimeMillis();
        boolean usable = app.current != null && !app.current.isEmpty();
        app.freshness = UpdateFreshness.onRemoteFailure(
            app.freshness, app.current, usable, UpdateFreshness.classifyErrorMessage(err, rateLimited), err, now);
        app.set("error", usable ? app.freshness.statusText() : err);
    }

    static String wrongPkgError() {
        return Tr.f("下载的不是 {0} 安装包", EngineMeta.currentAppLabel());
    }

    static String wrongSignerError() {
        return Tr.f("安装包不是 {0} 发布证书签的，拒绝安装", EngineMeta.currentAppLabel());
    }

    static String devkitIncompatibleError(String tag) {
        return Tr.f("{0} 与本版 {1} 不兼容", tag, EngineMeta.currentAppLabel());
    }

    static String devkitNeedsNewerAppError(String tag) {
        return Tr.f("{0} 需要更新版本的 {1}", tag, EngineMeta.currentAppLabel());
    }

    static String cliUpdateCheckErrorPrefix() {
        return CodexFirstRunHelper.isCodexEngine()
            ? Tr.t("检查 Codex CLI 更新失败：")
            : Tr.t("检查 Antigravity CLI 更新失败：");
    }

    static String cliDowngradePrompt(String ver) {
        return Tr.f("把 {0} 降级到 {1}", EngineMeta.currentCliLabel(), ver);
    }

    /** 单个 Release 资产的不可变描述（供纯 JVM 单测与生产 checkApp 共享）。 */
    static final class AssetInfo {
        final String name;
        final String downloadUrl;
        final long size;
        final String digest;

        AssetInfo(String name, String downloadUrl, long size, String digest) {
            this.name = name == null ? "" : name;
            this.downloadUrl = downloadUrl == null ? "" : downloadUrl;
            this.size = size;
            this.digest = digest == null ? "" : digest;
        }
    }

    /** 单条 Release 记录的纯 Java 视图。 */
    static final class ReleaseInfo {
        final String tag;
        final boolean draft;
        final boolean prerelease;
        final List<AssetInfo> assets;

        ReleaseInfo(String tag, boolean draft, boolean prerelease, List<AssetInfo> assets) {
            this.tag = tag == null ? "" : tag;
            this.draft = draft;
            this.prerelease = prerelease;
            this.assets = assets == null ? new ArrayList<>() : assets;
        }
    }

    /** 多 Release 扫描结果：包含命中的最高版本 Release+Asset，以及遍历到的最新非草稿版本（全空时用于报错）。 */
    static final class AppReleaseMatch {
        final ReleaseInfo release;
        final AssetInfo asset;
        final String tag;
        final String version;
        final String latestSeenVersion;

        AppReleaseMatch(ReleaseInfo release, AssetInfo asset, String tag, String version, String latestSeenVersion) {
            this.release = release;
            this.asset = asset;
            this.tag = tag == null ? "" : tag;
            this.version = version == null ? "" : version;
            this.latestSeenVersion = latestSeenVersion == null ? "" : latestSeenVersion;
        }

        boolean found() {
            return release != null && asset != null;
        }
    }

    /**
     * 当所有 Release 均未找到目标 APK 资产时（!m.found()），判定是否应报缺失错误：
     * 仅在远端已有更新版本（seenCmp > 0），或同版本但用户显式要求切换 flavor（seenCmp == 0 && swapWanted）时报错；
     * 若远端最新 Release 与本机同版本或更旧且未请求换包（例如 v0.3.4 仅发了 hachineo APK、未发 codnexture），
     * 视为已是最新（uptodate），避免无故亮红错。
     */
    static boolean shouldReportMissingAsset(String latestSeenVersion, String currentVersion, boolean swapWanted) {
        if (latestSeenVersion == null || latestSeenVersion.isEmpty()) return false;
        String cur = currentVersion == null ? "" : currentVersion;
        int seenCmp = Updater.cmpVer(latestSeenVersion, cur);
        return seenCmp > 0 || (seenCmp == 0 && swapWanted);
    }

    /** 仅当远端确实存在已核实发布版本时才允许判定为远端已核实，绝不把空清单/无版本假报为最新。 */
    static boolean hasVerifiedRemoteRelease(String latestSeenVersion, boolean found) {
        return found || (latestSeenVersion != null && !latestSeenVersion.trim().isEmpty());
    }

    /** 处理 checkApp 未找到目标 APK 资产的情形：区分「缺资产」「同/旧版已核实」与「远端无发布」。 */
    static void onAppReleaseNotFound(Updater.Item app, AppReleaseMatch m, boolean swapWanted, String name) {
        long now = System.currentTimeMillis();
        boolean usable = app.current != null && !app.current.isEmpty();
        if (shouldReportMissingAsset(m.latestSeenVersion, app.current, swapWanted)) {
            app.latest = m.latestSeenVersion;
            app.freshness = UpdateFreshness.onRemoteFailure(
                app.freshness, app.current, usable, UpdateFreshness.ERR_NO_RELEASE, name, now);
            app.set("error", Tr.f("v{0} 里没有 {1}", m.latestSeenVersion, name));
        } else if (hasVerifiedRemoteRelease(m.latestSeenVersion, false)) {
            app.latest = m.latestSeenVersion;
            app.freshness = UpdateFreshness.onRemoteVerified(app.current, usable, m.latestSeenVersion, false, now);
            app.set("uptodate", "");
        } else {
            app.latest = "";
            app.freshness = UpdateFreshness.onNoRelease(app.freshness, app.current, usable, now);
            app.set("error", app.freshness.statusText());
        }
    }

    /** GitHub 不可达时统一写入新鲜度：保留历史 lastVerifiedAt，绝不把本地版本假报为最新。 */
    static void onDevkitGitHubUnreachable(Updater.Item devkit, boolean pinnedInstalled, boolean rateLimited, String err) {
        long now = System.currentTimeMillis();
        String ek = rateLimited ? UpdateFreshness.ERR_RATE_LIMIT : UpdateFreshness.ERR_NETWORK;
        devkit.freshness = UpdateFreshness.onRemoteFailure(devkit.freshness, devkit.current, pinnedInstalled, ek, err, now);
        devkit.latest = devkit.freshness.latestVerified();
        devkit.set("error", pinnedInstalled ? devkit.freshness.statusText() : err);
    }

    /** 清理残留的下载目标字段（!m.found() 报错/最新、uptodate 或缺 sha256 时调用，防重试或过期通知误下旧 URL）。 */
    static void clearDownloadTarget(Updater.Item item) {
        if (item == null) return;
        item.url = item.alt = item.alt2 = item.sha = null;
        item.file = null;
        item.size = 0;
    }

    /**
     * 扫描全部非草稿且匹配 appTagRe 的 Release，找出包含目标 assetName 的最高版本 Release。
     * 若最新 Release（例如仅发 HachiNeo APK）缺少 codnexture.apk，会自动向后扫描历史 Release，
     * 仅在所有 Release 均无目标资产时才返回 found()==false 并携带 latestSeenVersion。
     */
    static AppReleaseMatch findAppRelease(List<ReleaseInfo> rels, String appTagRe, String assetName) {
        ReleaseInfo bestRel = null;
        AssetInfo bestAsset = null;
        String bestTag = "";
        String bestVer = "";
        String latestSeenVer = "";
        if (rels != null && assetName != null && !assetName.isEmpty()) {
            for (ReleaseInfo r : rels) {
                if (r == null || r.draft || !r.tag.matches(appTagRe)) continue;
                String ver = r.tag.substring(1);
                if (latestSeenVer.isEmpty() || Updater.cmpVer(ver, latestSeenVer) > 0) {
                    latestSeenVer = ver;
                }
                AssetInfo hit = null;
                for (AssetInfo a : r.assets) {
                    if (a != null && assetName.equals(a.name)) {
                        hit = a;
                        break;
                    }
                }
                if (hit != null && (bestRel == null || Updater.cmpVer(ver, bestVer) > 0)) {
                    bestRel = r;
                    bestAsset = hit;
                    bestTag = r.tag;
                    bestVer = ver;
                }
            }
        }
        return new AppReleaseMatch(bestRel, bestAsset, bestTag, bestVer, latestSeenVer);
    }

    /** 生产入口：将 org.json.JSONArray 转为纯 ReleaseInfo 列表后执行统一扫描逻辑。 */
    static AppReleaseMatch findAppRelease(JSONArray rels, String appTagRe, String assetName) {
        List<ReleaseInfo> list = new ArrayList<>();
        if (rels != null) {
            for (int i = 0; i < rels.length(); i++) {
                JSONObject r = rels.optJSONObject(i);
                if (r == null) continue;
                List<AssetInfo> assets = new ArrayList<>();
                JSONArray as = r.optJSONArray("assets");
                if (as != null) {
                    for (int k = 0; k < as.length(); k++) {
                        JSONObject a = as.optJSONObject(k);
                        if (a == null) continue;
                        assets.add(new AssetInfo(
                            a.optString("name", ""),
                            a.optString("browser_download_url", ""),
                            a.optLong("size", 0L),
                            a.optString("digest", "")
                        ));
                    }
                }
                list.add(new ReleaseInfo(
                    r.optString("tag_name", ""),
                    r.optBoolean("draft", false),
                    r.optBoolean("prerelease", false),
                    assets
                ));
            }
        }
        return findAppRelease(list, appTagRe, assetName);
    }

    /** 纯 JVM / MiniJson 入口：直接从 GitHub Releases JSON 文本解析并扫描，便于主机单测。 */
    static AppReleaseMatch findAppReleaseFromJson(String releasesJson, String appTagRe, String assetName) {
        List<ReleaseInfo> list = new ArrayList<>();
        Object parsed = MiniJson.parse(releasesJson);
        List<Object> arr = MiniJson.asArr(parsed);
        if (arr != null) {
            for (Object item : arr) {
                Map<String, Object> r = MiniJson.asObj(item);
                if (r == null) continue;
                List<AssetInfo> assets = new ArrayList<>();
                List<Object> as = MiniJson.asArr(r.get("assets"));
                if (as != null) {
                    for (Object ao : as) {
                        Map<String, Object> a = MiniJson.asObj(ao);
                        if (a == null) continue;
                        assets.add(new AssetInfo(
                            MiniJson.str(a, "name", ""),
                            MiniJson.str(a, "browser_download_url", ""),
                            MiniJson.numLong(a, "size", 0L),
                            MiniJson.str(a, "digest", "")
                        ));
                    }
                }
                list.add(new ReleaseInfo(
                    MiniJson.str(r, "tag_name", ""),
                    MiniJson.bool(r, "draft", false),
                    MiniJson.bool(r, "prerelease", false),
                    assets
                ));
            }
        }
        return findAppRelease(list, appTagRe, assetName);
    }
}
