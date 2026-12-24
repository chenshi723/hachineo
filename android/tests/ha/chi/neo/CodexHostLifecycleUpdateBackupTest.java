package ha.chi.neo;

import android.content.ComponentCallbacks2;
import ha.chi.neo.ui.model.DevkitActionPolicy;
import ha.chi.neo.ui.model.SettingsOpsModels;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tier-2 回归单测（Wave 4 Group 4B / M-19 + M-21 + C5-12）：
 * 覆盖全限定组件名、UpdaterCodexHelper 证书钉死/多 Release 扫描/Codex 渠道护栏、
 * CodexFirstRunHelper semver / .gh-proxy / 卸载标记 / CodexVersionProbe 16KB 校验、
 * CodexLifecycleBridge 内存与网络桥接纯逻辑、PrivateBackupCrypto 放行/排除规则及 FactoryReset Codex 清单。
 */
public final class CodexHostLifecycleUpdateBackupTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testFullyQualifiedComponents();
        testUpdaterCodexHelper();
        testCodexFirstRunAndVersionProbe();
        testCodexLifecycleBridge();
        testPrivateBackupCodexRules();
        testFactoryResetCodexEntries();
        testCodexRebuildAndUpdateActions();
        System.out.println("PASS CodexHostLifecycleUpdateBackupTest (" + passed + " assertions)");
    }

    private static void testFullyQualifiedComponents() throws Exception {
        check("ha.chi.codnexture/ha.chi.neo.MainActivity".equals(EngineMeta.mainActivityComponent("ha.chi.codnexture")),
            "codnexture MainActivity uses fully-qualified class name");
        check("ha.chi.codnexture/ha.chi.neo.GatewayService".equals(EngineMeta.gatewayServiceComponent("ha.chi.codnexture")),
            "codnexture GatewayService uses fully-qualified class name");
        check("ha.chi.neo/ha.chi.neo.MainActivity".equals(EngineMeta.mainActivityComponent("ha.chi.neo")),
            "hachineo MainActivity uses fully-qualified class name");
        check("ha.chi.neo/ha.chi.neo.GatewayService".equals(EngineMeta.gatewayServiceComponent("ha.chi.neo")),
            "hachineo GatewayService uses fully-qualified class name");

        File privIo = new File("android/java/ha/chi/neo/PrivIo.java");
        File sysEvents = new File("android/java/ha/chi/neo/SysEvents.java");
        if (privIo.isFile() && sysEvents.isFile()) {
            String privSrc = Files.readString(privIo.toPath(), StandardCharsets.UTF_8);
            String sysSrc = Files.readString(sysEvents.toPath(), StandardCharsets.UTF_8);
            check(!privSrc.contains("\"/.MainActivity\"") && !privSrc.contains("\"/.GatewayService\""),
                "PrivIo.java no longer uses shorthand /.MainActivity or /.GatewayService");
            check(privSrc.contains("EngineMeta.mainActivityComponent(") && privSrc.contains("EngineMeta.gatewayServiceComponent("),
                "PrivIo.java delegates component names to EngineMeta");
            check(!sysSrc.contains("\"/.MainActivity\""),
                "SysEvents.java no longer uses shorthand /.MainActivity");
            check(sysSrc.contains("EngineMeta.mainActivityComponent("),
                "SysEvents.java delegates MainActivity component name to EngineMeta");
        }
    }

    private static void testUpdaterCodexHelper() {
        check("851cb71c65975e230b315f64c3f536841009b781fc4556375a3af25f15530fe6".equals(UpdaterCodexHelper.SIGNER_CODNEXTURE),
            "SIGNER_CODNEXTURE matches verified codnexture-dev certificate SHA-256");
        check("5417d75989dbd0b0563751ee69a88a3980c0ad531824bddea41bd7cadef40a90".equals(UpdaterCodexHelper.SIGNER_HACHINEO),
            "SIGNER_HACHINEO preserves HachiNeo release certificate SHA-256");

        check(UpdaterCodexHelper.isAllowedSigner("codex", UpdaterCodexHelper.SIGNER_CODNEXTURE),
            "codex accepts Codnexture release cert");
        check(UpdaterCodexHelper.isAllowedSigner("codex", UpdaterCodexHelper.SIGNER_CODNEXTURE.toUpperCase(java.util.Locale.ROOT)),
            "codex signer check is case-insensitive");
        check(!UpdaterCodexHelper.isAllowedSigner("codex", UpdaterCodexHelper.SIGNER_HACHINEO),
            "codex rejects HachiNeo release cert");
        check(UpdaterCodexHelper.isAllowedSigner("agy", UpdaterCodexHelper.SIGNER_HACHINEO),
            "agy accepts HachiNeo release cert");
        check(!UpdaterCodexHelper.isAllowedSigner("agy", UpdaterCodexHelper.SIGNER_CODNEXTURE),
            "agy rejects Codnexture release cert");
        check(!UpdaterCodexHelper.isAllowedSigner("codex", "") && !UpdaterCodexHelper.isAllowedSigner("codex", null),
            "empty/null signer rejected");

        check("codnexture.apk".equals(UpdaterCodexHelper.apkName("codex", "28")), "codex flavor 28 apkName");
        check("codnexture-36.apk".equals(UpdaterCodexHelper.apkName("codex", "36")), "codex flavor 36 apkName");
        check("hachineo.apk".equals(UpdaterCodexHelper.apkName("agy", "28")), "agy flavor 28 apkName");
        check("hachineo-36.apk".equals(UpdaterCodexHelper.apkName("agy", "36")), "agy flavor 36 apkName");
        check("codnexture-".equals(UpdaterCodexHelper.stagedApkPrefix("codex")), "codex staged prefix");
        check("hachineo-".equals(UpdaterCodexHelper.stagedApkPrefix("agy")), "agy staged prefix");

        check(!UpdaterCodexHelper.isChannelSetSupported("codex"), "Codex disables AGY channel/pin set()");
        check(UpdaterCodexHelper.isChannelSetSupported("agy"), "AGY keeps channel/pin set()");

        // Dual-engine open-source self-update repos: both HachiNeo and Codnexture enable self-update from their own repos
        check("chenshi723/hachineo".equals(UpdaterCodexHelper.REPO_HACHINEO), "REPO_HACHINEO constant");
        check("chenshi723/codnexture".equals(UpdaterCodexHelper.REPO_CODNEXTURE), "REPO_CODNEXTURE constant");
        check("chenshi723/hachineo".equals(UpdaterCodexHelper.appUpdateRepo("agy")),
            "appUpdateRepo(agy) -> chenshi723/hachineo");
        check("chenshi723/codnexture".equals(UpdaterCodexHelper.appUpdateRepo("codex")),
            "appUpdateRepo(codex) -> chenshi723/codnexture");

        check(!UpdaterCodexHelper.isAppSelfUpdateBlocked("agy"),
            "HachiNeo open-source enables app self-update");
        check(!UpdaterCodexHelper.isAppSelfUpdateBlocked("codex"),
            "Codnexture open-source enables app self-update from independent repo");

        File fakeHome = new File("/tmp/fake-home");
        File agyCache = UpdaterCodexHelper.appFeedCacheDir(fakeHome, "agy");
        File codexCache = UpdaterCodexHelper.appFeedCacheDir(fakeHome, "codex");
        check(!agyCache.equals(codexCache), "appFeedCacheDir isolates agy and codex ETag caches");
        check(new File(fakeHome, ".cache/hachineo").equals(agyCache), "agy cache dir is .cache/hachineo");
        check(new File(fakeHome, ".cache/codnexture-app").equals(codexCache), "codex cache dir is .cache/codnexture-app");

        check("https://raw.githubusercontent.com/chenshi723/codnexture/main/releases/releases.json".equals(
                UpdateFeed.staticFallbackFor(
                    UpdateFeed.defaultApiUrl("chenshi723/codnexture"), "chenshi723/codnexture")),
            "UpdateFeed.staticFallbackFor maps chenshi723/codnexture default API to signed raw static feed");
        check(UpdateFeed.staticFallbackFor("http://127.0.0.1:9999/mock", "chenshi723/codnexture") == null,
            "UpdateFeed.staticFallbackFor disables static fallback on custom debug feed URL");

        String tagRe = "v\\d+(\\.\\d+)*(?:-[0-9A-Za-z.+-]+)?";
        String releasesJson = "["
            + "{\"tag_name\":\"v9.9.9\",\"draft\":true,\"prerelease\":false,\"assets\":[{\"name\":\"codnexture.apk\",\"browser_download_url\":\"https://example.invalid/draft.apk\",\"size\":10,\"digest\":\"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\"}]},"
            + "{\"tag_name\":\"devkit-2026.12.17\",\"draft\":false,\"prerelease\":false,\"assets\":[]},"
            + "{\"tag_name\":\"v0.9.0\",\"draft\":false,\"prerelease\":false,\"assets\":[{\"name\":\"hachineo.apk\",\"browser_download_url\":\"https://example.invalid/h090.apk\",\"size\":100,\"digest\":\"sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\"}]},"
            + "{\"tag_name\":\"v0.8.5\",\"draft\":false,\"prerelease\":true,\"assets\":["
            + "{\"name\":\"hachineo.apk\",\"browser_download_url\":\"https://example.invalid/h085.apk\",\"size\":90,\"digest\":\"sha256:cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc\"},"
            + "{\"name\":\"codnexture.apk\",\"browser_download_url\":\"https://example.invalid/c085.apk\",\"size\":95,\"digest\":\"sha256:dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd\"},"
            + "{\"name\":\"codnexture-36.apk\",\"browser_download_url\":\"https://example.invalid/c085-36.apk\",\"size\":96,\"digest\":\"sha256:eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee\"}"
            + "]},"
            + "{\"tag_name\":\"v0.8.0\",\"draft\":false,\"prerelease\":false,\"assets\":[{\"name\":\"codnexture.apk\",\"browser_download_url\":\"https://example.invalid/c080.apk\",\"size\":80,\"digest\":\"sha256:ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff\"}]}"
            + "]";

        UpdaterCodexHelper.AppReleaseMatch mCodex = UpdaterCodexHelper.findAppReleaseFromJson(releasesJson, tagRe, "codnexture.apk");
        check(mCodex.found() && "0.8.5".equals(mCodex.version) && "v0.8.5".equals(mCodex.tag)
            && "0.9.0".equals(mCodex.latestSeenVersion) && mCodex.release.prerelease
            && "https://example.invalid/c085.apk".equals(mCodex.asset.downloadUrl),
            "multi-release scan skips draft/devkit/v0.9.0 without codnexture.apk and finds v0.8.5");

        UpdaterCodexHelper.AppReleaseMatch mCodex36 = UpdaterCodexHelper.findAppReleaseFromJson(releasesJson, tagRe, "codnexture-36.apk");
        check(mCodex36.found() && "0.8.5".equals(mCodex36.version) && mCodex36.asset.size == 96L,
            "multi-release scan finds codnexture-36.apk in v0.8.5");

        UpdaterCodexHelper.AppReleaseMatch mAgy = UpdaterCodexHelper.findAppReleaseFromJson(releasesJson, tagRe, "hachineo.apk");
        check(mAgy.found() && "0.9.0".equals(mAgy.version),
            "multi-release scan picks newest v0.9.0 for hachineo.apk");

        UpdaterCodexHelper.AppReleaseMatch mMissing = UpdaterCodexHelper.findAppReleaseFromJson(releasesJson, tagRe, "nonexistent.apk");
        check(!mMissing.found() && "0.9.0".equals(mMissing.latestSeenVersion),
            "missing asset across all releases reports latestSeenVersion for error message");

        UpdaterCodexHelper.AppReleaseMatch mEmpty = UpdaterCodexHelper.findAppReleaseFromJson("[]", tagRe, "codnexture.apk");
        check(!mEmpty.found() && mEmpty.latestSeenVersion.isEmpty(),
            "empty release list returns empty latestSeenVersion");

        // fix3: 未找到目标 APK 资产时，仅在远端版本更新或用户显式请求换 flavor 时报错，避免 unlocked 0.3.4 误亮红错
        check(!UpdaterCodexHelper.shouldReportMissingAsset("0.3.4", "0.3.4", false),
            "same latest release without codnexture-36.apk and no flavor swap => uptodate (no error)");
        check(!UpdaterCodexHelper.shouldReportMissingAsset("0.3.3", "0.3.4", false),
            "older latest release without target apk => uptodate");
        check(!UpdaterCodexHelper.shouldReportMissingAsset("", "0.3.4", false),
            "empty latestSeenVersion => uptodate");
        check(UpdaterCodexHelper.shouldReportMissingAsset("0.3.5", "0.3.4", false),
            "newer release without target apk => error");
        check(UpdaterCodexHelper.shouldReportMissingAsset("0.3.4", "0.3.4", true),
            "same release with explicit flavor swap 28->36 and missing 36 => error");

        // fix3 P2-2: !m.found() / uptodate / 缺 sha256 必须清掉旧 app 下载目标字段，防重试或过期通知误下旧 URL
        Updater.Item stale = new Updater.Item("app", "应用");
        stale.url = "https://example.invalid/old.apk";
        stale.alt = "https://mirror.invalid/old.apk";
        stale.alt2 = "https://dl.invalid/old.apk";
        stale.sha = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        stale.file = new File("/tmp/old.apk");
        stale.size = 42_000L;
        UpdaterCodexHelper.clearDownloadTarget(stale);
        check(stale.url == null && stale.alt == null && stale.alt2 == null && stale.sha == null
            && stale.file == null && stale.size == 0L,
            "clearDownloadTarget wipes stale url/alt/alt2/sha/file/size");
        try {
            String updSrc = Files.readString(new File("android/java/ha/chi/neo/Updater.java").toPath(), StandardCharsets.UTF_8);
            int caStart = updSrc.indexOf("private synchronized void checkApp(JSONArray rels)");
            int caEnd = updSrc.indexOf("static boolean hasZipHeader", caStart);
            String caBody = caStart > 0 && caEnd > caStart ? updSrc.substring(caStart, caEnd) : "";
            int clearCalls = 0;
            for (int p = 0; (p = caBody.indexOf("UpdaterCodexHelper.clearDownloadTarget(app)", p)) >= 0; p += 10) clearCalls++;
            check(clearCalls >= 3, "Updater.checkApp clears stale download fields on !found, uptodate, and missing sha");
        } catch (Exception e) {
            check(false, "read Updater.java failed: " + e);
        }
    }

    private static void testCodexFirstRunAndVersionProbe() throws Exception {
        // 1. Semver comparison & no downgrade nag
        check(CodexFirstRunHelper.compareSemver("0.178.0", "0.177.4") > 0, "0.178.0 > 0.177.4");
        check(CodexFirstRunHelper.compareSemver("0.178.0", "0.178.0") == 0, "0.178.0 == 0.178.0");
        check(CodexFirstRunHelper.compareSemver("0.178.0", "0.180.0") < 0, "0.178.0 < 0.180.0");
        check(CodexFirstRunHelper.compareSemver("0.178.0", "0.178.0-rc.1") > 0, "release > prerelease");
        check(CodexFirstRunHelper.isUpdateAvailable("0.178.0", "0.177.4"), "older local triggers update");
        check(!CodexFirstRunHelper.isUpdateAvailable("0.178.0", "0.178.0"), "equal version is up-to-date");
        check(!CodexFirstRunHelper.isUpdateAvailable("0.178.0", "0.180.0"), "newer local build never nags downgrade");
        check(!CodexFirstRunHelper.isUpdateAvailable("0.178.0-rc.1", "0.178.0"), "prerelease never downgrades release");
        check(CodexFirstRunHelper.isUpdateAvailable("0.178.0", ""), "empty local triggers update");
        check(CodexFirstRunHelper.isUpdateAvailable("0.178.0", "installed"), "unknown local metadata triggers update");

        // 2. Manifest parsing + Ed25519 signature verification (Audit4 P1-8)
        KeyPair kp = generateEd25519KeyPair();
        byte[] testPub = rawEd25519PublicKey(kp);
        byte[] signed1 = signManifestJson(kp, "{\"codex_version\":\"rust-v0.178.2\"}");
        byte[] signed2 = signManifestJson(kp, "{\"version\":\"v0.179.0\"}");
        check("0.178.2".equals(CodexFirstRunHelper.parseManifestVersion(signed1, testPub)),
            "parseManifestVersion handles signed codex_version rust-v prefix");
        check("0.179.0".equals(CodexFirstRunHelper.parseManifestVersion(signed2, testPub)),
            "parseManifestVersion handles signed version v prefix");

        // Unsigned, tampered, and wrong-key manifests MUST be rejected
        boolean rejectedUnsigned = false;
        try {
            CodexFirstRunHelper.parseManifest("{\"codex_version\":\"rust-v0.178.2\"}".getBytes(StandardCharsets.UTF_8), testPub);
        } catch (IOException expected) { rejectedUnsigned = true; }
        check(rejectedUnsigned, "Audit4 P1-8: parseManifest rejects unsigned manifest");

        boolean rejectedWrongKey = false;
        try {
            CodexFirstRunHelper.parseManifest(signed1);
        } catch (IOException expected) { rejectedWrongKey = true; }
        check(rejectedWrongKey, "Audit4 P1-8: parseManifest rejects manifest signed by non-pinned key");

        String tamperedStr = new String(signed1, StandardCharsets.UTF_8).replace("0.178.2", "9.9.9");
        boolean rejectedTampered = false;
        try {
            CodexFirstRunHelper.parseManifest(tamperedStr.getBytes(StandardCharsets.UTF_8), testPub);
        } catch (IOException expected) { rejectedTampered = true; }
        check(rejectedTampered, "Audit4 P1-8: parseManifest rejects tampered manifest");

        Map<String, Object> canonSample = new LinkedHashMap<>();
        canonSample.put("z", "https://a/b");
        canonSample.put("signature", "ignored");
        canonSample.put("a", 123L);
        String canonText = new String(CodexFirstRunHelper.canonicalManifestPayload(canonSample), StandardCharsets.UTF_8);
        check("{\"a\":123,\"z\":\"https://a/b\"}".equals(canonText),
            "Audit4 P1-8: canonicalManifestPayload sorts top-level keys, drops signature, preserves '/'");

        // 3. .gh-proxy candidates + 16KB ELF / min-version validation + uninstall flag gate
        File tmpDir = Files.createTempDirectory("codex-host-4b-").toFile();
        try {
            File filesDir = new File(tmpDir, "files");
            File homeDir = new File(tmpDir, "home");
            File appDir = new File(tmpDir, "app");
            filesDir.mkdirs();
            homeDir.mkdirs();
            appDir.mkdirs();

            List<String> noProxy = CodexFirstRunHelper.buildCandidates(filesDir, CodexFirstRunHelper.CODEX_MANIFEST_URL);
            check(noProxy.size() == 1 && CodexFirstRunHelper.CODEX_MANIFEST_URL.equals(noProxy.get(0)),
                "without .gh-proxy only direct manifest URL returned");

            Files.writeString(new File(filesDir, ".gh-proxy").toPath(), "1\n", StandardCharsets.UTF_8);
            List<String> withProxy = CodexFirstRunHelper.buildCandidates(filesDir, CodexFirstRunHelper.CODEX_MANIFEST_URL);
            check(withProxy.size() == 2
                && CodexFirstRunHelper.CODEX_MANIFEST_URL.equals(withProxy.get(0))
                && withProxy.get(1).startsWith("https://gh-proxy.com/github.com/chenshi723/codex-android-16k/"),
                "with .gh-proxy manifest candidates append gh-proxy.com mirror");

            List<String> baseProxy = CodexFirstRunHelper.buildCandidates(filesDir, CodexFirstRunHelper.CODEX_RELEASE_BASE);
            check(baseProxy.size() == 2
                && CodexFirstRunHelper.CODEX_RELEASE_BASE.equals(baseProxy.get(0))
                && baseProxy.get(1).equals("https://gh-proxy.com/github.com/chenshi723/codex-android-16k/releases/latest/download"),
                "with .gh-proxy release-base candidates append gh-proxy.com mirror");

            // 16KB AArch64 binary + >= 0.177.4 passes probe & validation
            File bin = CodexFirstRunHelper.codexBinary(homeDir);
            bin.getParentFile().mkdirs();
            writeAarch64ElfWithLoad(bin, 16_384L);
            File stateFile = CodexFirstRunHelper.codexInstallStateFile(homeDir);
            Files.writeString(stateFile.toPath(), "{\"codexVersion\":\"0.178.0\"}\n", StandardCharsets.UTF_8);

            CodexVersionProbe.CapabilityReport okRep = CodexFirstRunHelper.probeInstalledCodex(homeDir);
            check(okRep.readyToRun() && okRep.pageSize16kSafe() && okRep.supported(),
                "16KB aligned 0.178.0 binary passes probeInstalledCodex");
            check(CodexFirstRunHelper.validateInstalledCodex(homeDir, true) == null,
                "16KB aligned 0.178.0 binary passes validateInstalledCodex");

            // 4KB aligned binary rejected by probe & validation
            writeAarch64ElfWithLoad(bin, 4_096L);
            CodexVersionProbe.CapabilityReport bad4k = CodexFirstRunHelper.probeInstalledCodex(homeDir);
            check(!bad4k.pageSize16kSafe() && !bad4k.readyToRun(), "4KB aligned binary fails probeInstalledCodex");
            check(CodexFirstRunHelper.validateInstalledCodex(homeDir, true) != null,
                "4KB aligned binary rejected by validateInstalledCodex");

            // 16KB aligned but below min version 0.177.4 rejected
            writeAarch64ElfWithLoad(bin, 16_384L);
            Files.writeString(stateFile.toPath(), "{\"codexVersion\":\"0.177.3\"}\n", StandardCharsets.UTF_8);
            CodexVersionProbe.CapabilityReport oldRep = CodexFirstRunHelper.probeInstalledCodex(homeDir);
            check(oldRep.pageSize16kSafe() && oldRep.parsed() && !oldRep.supported() && !oldRep.readyToRun(),
                "0.177.3 below 0.177.4 fails probeInstalledCodex");
            check(CodexFirstRunHelper.validateInstalledCodex(homeDir, true) != null,
                "0.177.3 rejected by validateInstalledCodex");

            // Uninstall flag & ensureCodexInstalled gate (RED-C-05)
            Env env = allocateEnv(homeDir, filesDir, appDir, true);
            CodexFirstRunHelper.uninstallCodex(env);
            check(!bin.exists() && !stateFile.exists(), "uninstallCodex deletes binary and install state");
            check(new File(filesDir, ".codex-uninstalled").isFile(), "uninstallCodex writes .codex-uninstalled");
            check(CodexFirstRunHelper.isCodexUninstalled(env), "isCodexUninstalled detects .codex-uninstalled");
            check(!CodexFirstRunHelper.ensureCodexInstalled(env, null, null),
                "ensureCodexInstalled skips when uninstalled flag is present");

            Files.writeString(new File(filesDir, ".agy-uninstalled").toPath(), "1\n", StandardCharsets.UTF_8);
            new File(filesDir, ".codex-uninstalled").delete();
            check(CodexFirstRunHelper.isCodexUninstalled(env),
                "isCodexUninstalled also detects legacy .agy-uninstalled via Env.isCliOff");
            Files.writeString(new File(filesDir, ".codex-uninstalled").toPath(), "1\n", StandardCharsets.UTF_8);
            CodexFirstRunHelper.clearUninstallFlags(env);
            check(!new File(filesDir, ".codex-uninstalled").exists()
                && !new File(filesDir, ".agy-uninstalled").exists()
                && !CodexFirstRunHelper.isCodexUninstalled(env),
                "clearUninstallFlags removes both .codex-uninstalled and .agy-uninstalled");
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testCodexLifecycleBridge() {
        check(!CodexLifecycleBridge.shouldTriggerTrim(0), "level 0 does not trigger trim");
        check(!CodexLifecycleBridge.shouldTriggerTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE),
            "TRIM_MEMORY_RUNNING_MODERATE (5) does not trigger trim");
        check(CodexLifecycleBridge.shouldTriggerTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW),
            "TRIM_MEMORY_RUNNING_LOW triggers trim");
        check(CodexLifecycleBridge.shouldTriggerTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL),
            "TRIM_MEMORY_RUNNING_CRITICAL triggers trim");
        check(CodexLifecycleBridge.shouldTriggerTrim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN),
            "TRIM_MEMORY_UI_HIDDEN triggers trim");
        check(CodexLifecycleBridge.shouldTriggerTrim(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND),
            "TRIM_MEMORY_BACKGROUND triggers trim");
        check(CodexLifecycleBridge.shouldTriggerTrim(ComponentCallbacks2.TRIM_MEMORY_MODERATE),
            "TRIM_MEMORY_MODERATE triggers trim");
        check(CodexLifecycleBridge.shouldTriggerTrim(ComponentCallbacks2.TRIM_MEMORY_COMPLETE),
            "TRIM_MEMORY_COMPLETE triggers trim");

        check("none".equals(CodexLifecycleBridge.mapTrimMemoryLevel(5)), "map 5 -> none");
        check("running_low".equals(CodexLifecycleBridge.mapTrimMemoryLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)),
            "map RUNNING_LOW -> running_low");
        check("critical".equals(CodexLifecycleBridge.mapTrimMemoryLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)),
            "map RUNNING_CRITICAL -> critical");
        check("ui_hidden".equals(CodexLifecycleBridge.mapTrimMemoryLevel(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)),
            "map UI_HIDDEN -> ui_hidden");
        check("background".equals(CodexLifecycleBridge.mapTrimMemoryLevel(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)),
            "map BACKGROUND -> background");
        check("moderate".equals(CodexLifecycleBridge.mapTrimMemoryLevel(ComponentCallbacks2.TRIM_MEMORY_MODERATE)),
            "map MODERATE -> moderate");
        check("complete".equals(CodexLifecycleBridge.mapTrimMemoryLevel(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)),
            "map COMPLETE -> complete");

        check("{\"level\":\"background\",\"androidLevel\":40}".equals(
            CodexLifecycleBridge.buildTrimMemoryBody(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)),
            "buildTrimMemoryBody carries semantic level and androidLevel");
        check("{\"level\":\"critical\",\"androidLevel\":15}".equals(
            CodexLifecycleBridge.buildTrimMemoryBody(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)),
            "buildTrimMemoryBody critical payload");
        check("{\"reason\":\"network_change\"}".equals(CodexLifecycleBridge.buildNetworkResetBody("network_change")),
            "buildNetworkResetBody standard payload");
        check("{\"reason\":\"network_change\"}".equals(CodexLifecycleBridge.buildNetworkResetBody(null)),
            "buildNetworkResetBody defaults null to network_change");
        check("{\"reason\":\"wifi_to_5g\"}".equals(CodexLifecycleBridge.buildNetworkResetBody("wifi_\"to_\n5g")),
            "buildNetworkResetBody sanitizes quotes/newlines");

        check(CodexLifecycleBridge.shouldDispatch(0L, 100L, 2000L), "first dispatch allowed");
        check(!CodexLifecycleBridge.shouldDispatch(1000L, 2000L, 2000L), "within cooldown suppressed");
        check(CodexLifecycleBridge.shouldDispatch(1000L, 3000L, 2000L), "after cooldown allowed");
        check(CodexLifecycleBridge.shouldDispatchTrim(1000L, ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            1500L, ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, 2000L),
            "urgent RUNNING_CRITICAL bypasses cooldown after lower level");
        check(!CodexLifecycleBridge.shouldDispatchTrim(1000L, ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            1500L, ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, 2000L),
            "duplicate RUNNING_CRITICAL within cooldown suppressed");
    }

    private static void testPrivateBackupCodexRules() throws Exception {
        check(!PrivateBackupCrypto.excluded("files/home/.cache/ccapp-codex-usage-state.json"),
            "codex usage state json kept in backup");
        check(!PrivateBackupCrypto.excluded("files/home/.cache/ccapp-codex-usage-journal.json"),
            "codex usage journal json kept in backup");
        check(!PrivateBackupCrypto.excluded("files/home/.cache/ccapp-codex-usage-shards"),
            "codex usage shards dir kept in backup");
        check(!PrivateBackupCrypto.excluded("files/home/.cache/ccapp-codex-usage-shards/thr-1.json"),
            "codex usage shard file kept in backup");
        check(!PrivateBackupCrypto.excluded("files/home/.cache/ccapp-agy-usage-state.json"),
            "agy usage state json still kept in backup");
        check(PrivateBackupCrypto.excluded("files/home/.cache/pip/wheel.whl"),
            "ordinary home cache still excluded");

        check(PrivateBackupCrypto.excluded("files/home/.codnexture/shards"),
            ".codnexture/shards dir excluded");
        check(PrivateBackupCrypto.excluded("files/home/.codnexture/shards/s1/home/auth.json"),
            ".codnexture/shards subpaths excluded");
        check(PrivateBackupCrypto.excluded("files/home/.codex/log"),
            ".codex/log dir excluded");
        check(PrivateBackupCrypto.excluded("files/home/.codex/log/app-server.log"),
            ".codex/log subpaths excluded");

        String magicErr = "";
        try {
            PrivateBackupCrypto.expect(new ByteArrayInputStream("BADMAGIC".getBytes(StandardCharsets.US_ASCII)),
                PrivateBackupCrypto.MAGIC);
        } catch (IOException e) {
            magicErr = String.valueOf(e.getMessage());
        }
        check(!magicErr.isEmpty() && !magicErr.contains("HachiNeo"),
            "PrivateBackupCrypto.expect error is brand-neutral");
    }

    private static void testFactoryResetCodexEntries() throws Exception {
        List<String> move = List.of(FactoryReset.MOVE);
        List<String> keys = List.of(FactoryReset.KEYS);
        // R2-C-P0-02: .codnexture/codex-install.json 是 Codex 二进制密码学封签收据，绝不可在恢复初始设置时移走
        check(!move.contains(".codnexture/codex-install.json"),
            "FactoryReset.MOVE must NOT contain .codnexture/codex-install.json");
        check(!keys.contains(".codnexture/codex-install.json"),
            "FactoryReset.KEYS must NOT contain .codnexture/codex-install.json");
        Path resetSrcPath = Path.of("android/java/ha/chi/neo/FactoryReset.java");
        if (Files.isRegularFile(resetSrcPath)) {
            String src = Files.readString(resetSrcPath, StandardCharsets.UTF_8)
                .replaceAll("(?s)/\\*.*?\\*/", "")
                .replaceAll("//[^\\n]*", "");
            check(!src.contains(".codnexture/codex-install.json"),
                "FactoryReset.java non-comment code must NEVER reference .codnexture/codex-install.json");
        }
        String[] requiredMove = {
            ".codex/AGENTS.md",
            ".codex/AGENTS.override.md",
            ".codex/hooks.json",
            ".codex/config.toml",
            ".codex/rules",
            ".codex/skills",
            ".codex/prompts",
            ".agents/skills",
            ".cache/ccapp-codex-usage-state.json",
        };
        for (String rel : requiredMove) {
            check(move.contains(rel), "FactoryReset.MOVE contains " + rel);
        }
        String[] requiredKeys = {
            ".codex/auth.json",
            ".codex/.credentials.json",
            ".codex/api-providers.json",
            ".codnexture/shards",
            ".cache/hachineo-codex-shards",
        };
        for (String rel : requiredKeys) {
            check(keys.contains(rel), "FactoryReset.KEYS contains " + rel);
        }
    }

    private static void testCodexRebuildAndUpdateActions() throws Exception {
        String shaOld = "a".repeat(64);
        String shaNew = "b".repeat(64);

        // 1. RemoteManifest 解析 raw_sha256 / sha256Bin / built_at（含 Ed25519 验签）
        KeyPair kp = generateEd25519KeyPair();
        byte[] testPub = rawEd25519PublicKey(kp);
        CodexFirstRunHelper.RemoteManifest mRaw = CodexFirstRunHelper.parseManifest(
            signManifestJson(kp, "{\"codex_version\":\"codex-cli 0.178.0\",\"raw_sha256\":\""
                + shaNew.toUpperCase(java.util.Locale.US) + "\",\"built_at\":\"2026-12-18T00:00:00Z\"}"),
            testPub);
        check("0.178.0".equals(mRaw.version()), "parseManifest extracts normalized version");
        check(shaNew.equals(mRaw.sha256Bin()), "parseManifest normalizes raw_sha256 to lowercase");
        check("2026-12-18T00:00:00Z".equals(mRaw.builtAt()), "parseManifest extracts built_at");

        CodexFirstRunHelper.RemoteManifest mBin = CodexFirstRunHelper.parseManifest(
            signManifestJson(kp, "{\"version\":\"v0.178.0\",\"sha256Bin\":\"" + shaOld
                + "\",\"builtAt\":\"2026-12-17T12:00:00Z\"}"),
            testPub);
        check("0.178.0".equals(mBin.version()) && shaOld.equals(mBin.sha256Bin()) && "2026-12-17T12:00:00Z".equals(mBin.builtAt()),
            "parseManifest extracts sha256Bin and builtAt");

        check("发现同版本修复构建（2026-12-18T00:00:00Z）".equals(CodexFirstRunHelper.formatRebuildDetail("2026-12-18T00:00:00Z")),
            "Audit4 P2-5: formatRebuildDetail includes builtAt when present");
        check("发现同版本修复构建".equals(CodexFirstRunHelper.formatRebuildDetail("")),
            "Audit4 P2-5: formatRebuildDetail falls back cleanly when builtAt empty");

        // 2. Same-version rebuild detection (Patch 0003 rebuild with same 0.178.0, new sha256)
        check(CodexFirstRunHelper.isSameVersionRebuild("0.178.0", shaNew, "0.178.0", shaOld),
            "same version with different sha256 triggers rebuild update");
        check(!CodexFirstRunHelper.isSameVersionRebuild("0.178.0", shaNew, "0.178.0", shaNew.toUpperCase(java.util.Locale.US)),
            "same version with identical sha256 is up-to-date");
        check(CodexFirstRunHelper.isSameVersionRebuild("0.178.0", shaNew, "0.178.0", ""),
            "same version with missing local sha256 seal offers rebuild update");
        check(!CodexFirstRunHelper.isSameVersionRebuild("0.178.0", "", "0.178.0", shaOld),
            "missing remote sha256 does not falsely trigger rebuild");
        check(!CodexFirstRunHelper.isSameVersionRebuild("0.178.0", shaNew, "0.180.0", shaOld),
            "newer local version never triggers same-version rebuild");

        // 3. installedCodexSha256 reads local codex-install.json
        File tmpDir = Files.createTempDirectory("codex-rebuild-sha-").toFile();
        try {
            File stateFile = CodexFirstRunHelper.codexInstallStateFile(tmpDir);
            stateFile.getParentFile().mkdirs();
            Files.writeString(stateFile.toPath(),
                "{\"codexVersion\":\"0.178.0\",\"sha256Bin\":\"" + shaOld + "\"}\n", StandardCharsets.UTF_8);
            check(shaOld.equals(CodexFirstRunHelper.installedCodexSha256(tmpDir)),
                "installedCodexSha256 reads sha256Bin from codex-install.json");
        } finally {
            deleteRecursively(tmpDir);
        }

        // 4. extractInstallError captures real "✗ " error line instead of opaque rc=1
        String realErr = CodexFirstRunHelper.extractInstallError(List.of(
            "获取 Codex 16KB 发行清单…",
            "多路并发下载 Codex 0.178.0 (15.2 MB)…",
            "✗ Codex CLI 安装失败：HTTP 502 Bad Gateway"
        ));
        check("Codex CLI 安装失败：HTTP 502 Bad Gateway".equals(realErr),
            "extractInstallError prefers last ✗ error line");
        String stderrFallback = CodexFirstRunHelper.extractInstallError(List.of(
            "获取 Codex 16KB 发行清单…",
            "Error: ECONNRESET"
        ));
        check("Error: ECONNRESET".equals(stderrFallback),
            "extractInstallError falls back to last non-progress stderr line");
        check(CodexFirstRunHelper.extractInstallError(List.of("获取 Codex 16KB 发行清单…")).isEmpty(),
            "extractInstallError returns empty when only progress lines exist");
        String esmErr = CodexFirstRunHelper.extractInstallError(List.of(
            "从公开仓下载 16KB Codex CLI…",
            "Error [ERR_MODULE_NOT_FOUND]: Cannot find module '/data/data/ha.chi.codnexture/files/app/gw/install-codex-gen.mjs'",
            "    at finalizeResolution (node:internal/modules/esm/resolve:274:11)",
            "  code: 'ERR_MODULE_NOT_FOUND',",
            "}",
            "Node.js v26.15.0"
        ));
        check(esmErr.startsWith("Error [ERR_MODULE_NOT_FOUND]: Cannot find module"),
            "extractInstallError prefers Error [ERR_*] header over Node.js version footer");
        check(CodexFirstRunHelper.extractInstallError(List.of("Node.js v26.15.0")).isEmpty(),
            "extractInstallError ignores bare Node.js version footer");

        // 5. SettingsOpsModels.UpdateItem.isCli() recognizes "codex"
        SettingsOpsModels.UpdateItem codexErr = new SettingsOpsModels.UpdateItem(
            "codex", "Codex CLI", "0.178.0", "", "error", "HTTP 502", 0L, 0L);
        SettingsOpsModels.UpdateItem codexUp = new SettingsOpsModels.UpdateItem(
            "codex", "Codex CLI", "0.178.0", "0.178.0", "uptodate", "", 0L, 0L);
        SettingsOpsModels.UpdateItem codexUnk = new SettingsOpsModels.UpdateItem(
            "codex", "Codex CLI", "0.178.0", "", "unknown", "", 0L, 0L);
        SettingsOpsModels.UpdateItem codexAvail = new SettingsOpsModels.UpdateItem(
            "codex", "Codex CLI", "0.178.0", "0.178.0", "available", "", 0L, 0L);
        SettingsOpsModels.UpdateItem appErrEmpty = new SettingsOpsModels.UpdateItem(
            "app", "Codnexture", "0.9.0", "", "error", "net", 0L, 0L);
        check(codexErr.isCli() && codexUp.isCli(), "UpdateItem.isCli returns true for codex");
        check(!appErrEmpty.isCli(), "UpdateItem.isCli returns false for app");

        // 6. DevkitActionPolicy error retry & Codex ghost reinstall button policy
        check("重试".equals(DevkitActionPolicy.primaryActionLabelKey(codexErr)),
            "CLI error with non-empty current and empty latest still offers 重试");
        check("更新".equals(DevkitActionPolicy.primaryActionLabelKey(codexAvail)),
            "CLI available offers 更新");
        check("".equals(DevkitActionPolicy.primaryActionLabelKey(appErrEmpty)),
            "App error with empty latest keeps empty primary button");
        check(DevkitActionPolicy.shouldShowCodexReinstall(codexUp, true),
            "Codex CLI uptodate shows ghost 重新安装 button");
        check(DevkitActionPolicy.shouldShowCodexReinstall(codexUnk, true),
            "Codex CLI unknown shows ghost 重新安装 button");
        check(!DevkitActionPolicy.shouldShowCodexReinstall(codexAvail, true),
            "Codex CLI available does not duplicate with ghost reinstall");
        check(!DevkitActionPolicy.shouldShowCodexReinstall(codexErr, true),
            "Codex CLI error shows 重试 instead of ghost reinstall");
        check(!DevkitActionPolicy.shouldShowCodexReinstall(codexUp, false),
            "HachiNeo does not show Codex ghost reinstall");

        // 7. Dual-engine app self-update guard: Updater delegates to appUpdateBlocked()/appRepo() without BetaGate coupling
        Path updaterPath = Path.of("android/java/ha/chi/neo/Updater.java");
        if (Files.isRegularFile(updaterPath)) {
            String uSrc = Files.readString(updaterPath, StandardCharsets.UTF_8);
            check(!uSrc.contains("BetaGateBridge"),
                "Updater must not contain any BetaGateBridge references");
            check(uSrc.contains("private static boolean appUpdateBlocked() { return UpdaterCodexHelper.isAppSelfUpdateBlocked(AppConfig.APP_ENGINE); }")
                    && uSrc.contains("private static String appRepo() { return UpdaterCodexHelper.appUpdateRepo(AppConfig.APP_ENGINE); }"),
                "Updater delegates app-update policy and repo selection to UpdaterCodexHelper");
            check(uSrc.contains("if (!appBlocked) {")
                    && uSrc.contains("UpdaterCodexHelper.fetchAppReleases(feedFor(appRepo()), appRepo(), UpdaterCodexHelper.appFeedCacheDir(env.home, AppConfig.APP_ENGINE)")
                    && uSrc.contains("String gh = \"https://github.com/\" + appRepo() + \"/releases/download/\" + m.tag + \"/\" + name;")
                    && uSrc.contains("if (it == app && appUpdateBlocked())")
                    && uSrc.contains("if (!appUpdateBlocked() && \"available\".equals(app.state))")
                    && uSrc.contains("void installApp() {\n        if (appUpdateBlocked()) return;"),
                "Updater routes app updates via appUpdateBlocked()/appRepo() while keeping Devkit on REPO and Codex CLI active");
            check(uSrc.contains("static synchronized Updater peek() { return inst; }")
                    && uSrc.contains("if (appUpdateBlocked()) { app.latest = app.current; app.url = null; app.set(\"uptodate\", \"\"); }")
                    && uSrc.contains(".put(\"flavor\", appUpdateBlocked() ? \"\" : flavor())")
                    && uSrc.contains("synchronized String setFlavor(String want) {\n        if (appUpdateBlocked()) return null;"),
                "Updater exposes peek(), clears blocked appStaged/uptodate in ctor, and hides/guards flavor when appUpdateBlocked()");
        }
        check(Updater.peek() == null, "Updater.peek() safely returns null before singleton init");
        Path installerPath = Path.of("android/java/ha/chi/neo/Installer.java");
        if (Files.isRegularFile(installerPath)) {
            String iSrc = Files.readString(installerPath, StandardCharsets.UTF_8);
            check(iSrc.contains("Updater.peek()") && !iSrc.contains("Updater.get(null)"),
                "Installer.finish uses Updater.peek() instead of Updater.get(null)");
            check(iSrc.contains("if (CodexFirstRunHelper.isCodexEngine()) CodexFirstRunHelper.uninstallCodex(env);"),
                "Installer.uninstallClaude delegates directly to uninstallCodex without double-writing flag");
        }
        SettingsOpsModels.UpdateStatus blockedStatus = new SettingsOpsModels.UpdateStatus(
            true, true, false, true, true, true, false, "stable", "", "", "auto", "", "", 0L, 0L, "", "", false, List.of(), null);
        check(!blockedStatus.hasFlavor() && !ha.chi.neo.ui.settings.UpdateSettingsPane.resolveVisibility(blockedStatus).flavor(),
            "UpdateSettingsPane hides flavorRow when Updater.status() omits flavor (appUpdateBlocked)");
        SettingsOpsModels.UpdateStatus enabledStatus = new SettingsOpsModels.UpdateStatus(
            true, true, false, true, true, true, false, "stable", "", "28", "auto", "28", "", 0L, 0L, "", "", false, List.of(), null);
        check(enabledStatus.hasFlavor() && ha.chi.neo.ui.settings.UpdateSettingsPane.resolveVisibility(enabledStatus).flavor(),
            "UpdateSettingsPane shows flavorRow when Updater.status() exposes flavor (HachiNeo & Codnexture Group Beta)");
    }

    private static Env allocateEnv(File home, File files, File app, boolean loader) throws Exception {
        Field unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        Object unsafe = unsafeField.get(null);
        Method alloc = unsafe.getClass().getMethod("allocateInstance", Class.class);
        Env env = (Env) alloc.invoke(unsafe, Env.class);
        setField(env, "home", home);
        setField(env, "files", files);
        setField(env, "app", app);
        setField(env, "loader", loader);
        return env;
    }

    private static void setField(Object target, String name, Object val) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, val);
    }

    /** 构造最小合法 AArch64 ELF64 LE 文件（64 字节头 + 1 个 56 字节 PT_LOAD 段表项）。 */
    private static void writeAarch64ElfWithLoad(File dst, long pAlign) throws Exception {
        ByteBuffer buf = ByteBuffer.allocate(120).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(0, (byte) 0x7f);
        buf.put(1, (byte) 'E');
        buf.put(2, (byte) 'L');
        buf.put(3, (byte) 'F');
        buf.put(4, (byte) 2);         // ELFCLASS64
        buf.put(5, (byte) 1);         // ELFDATA2LSB
        buf.put(6, (byte) 1);         // EV_CURRENT
        buf.putShort(18, (short) 183);// EM_AARCH64
        buf.putLong(32, 64L);         // e_phoff
        buf.putShort(54, (short) 56); // e_phentsize
        buf.putShort(56, (short) 1);  // e_phnum
        buf.putInt(64, 1);            // p_type = PT_LOAD
        buf.putLong(64 + 48, pAlign); // p_align
        try (FileOutputStream out = new FileOutputStream(dst)) {
            out.write(buf.array());
        }
    }

    private static KeyPair generateEd25519KeyPair() throws Exception {
        return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    private static byte[] rawEd25519PublicKey(KeyPair kp) {
        byte[] spki = kp.getPublic().getEncoded();
        return Arrays.copyOfRange(spki, spki.length - 32, spki.length);
    }

    private static byte[] signManifestJson(KeyPair kp, String unsignedJson) throws Exception {
        Map<String, Object> parsed = ha.chi.neo.ui.model.MiniJson.asObj(ha.chi.neo.ui.model.MiniJson.parse(unsignedJson));
        byte[] payload = CodexFirstRunHelper.canonicalManifestPayload(parsed);
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(kp.getPrivate());
        s.update(payload);
        String sigB64 = Base64.getEncoder().encodeToString(s.sign());
        int close = unsignedJson.lastIndexOf('}');
        String signed = unsignedJson.substring(0, close) + ",\"signature\":\"" + sigB64 + "\"}";
        return signed.getBytes(StandardCharsets.UTF_8);
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) deleteRecursively(k);
        }
        f.delete();
    }
}
