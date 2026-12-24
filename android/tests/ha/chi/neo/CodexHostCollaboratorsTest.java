package ha.chi.neo;

import ha.chi.neo.ui.model.CodexLoginModels.ApprovalElicitationCard;
import ha.chi.neo.ui.model.CodexLoginModels.ApprovalLifecycle;
import ha.chi.neo.ui.model.CodexLoginModels.DeviceCodePhase;
import ha.chi.neo.ui.model.CodexLoginModels.FileDiffPreview;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.PermCardBlock;
import ha.chi.neo.ui.model.SettingsProviderModels;
import ha.chi.neo.ui.net.CodexAccountClient;
import ha.chi.neo.ui.net.SettingsLoginClient;
import ha.chi.neo.ui.net.SettingsLoginClient.ConnectionTestResult;
import ha.chi.neo.ui.net.SettingsLoginClient.DeviceCodePollResult;
import ha.chi.neo.ui.net.SettingsLoginClient.DeviceCodeStartResult;
import ha.chi.neo.ui.net.SettingsLoginClient.OpResult;
import ha.chi.neo.ui.net.SettingsLoginClient.PollStatus;
import ha.chi.neo.ui.net.SettingsLoginClient.RelayValidationResult;
import ha.chi.neo.ui.settings.CodexQuotaCardHelper;
import ha.chi.neo.ui.settings.ProviderDeviceCodeCard;
import ha.chi.neo.ui.widgets.PermCodexBridgeHelper;
import ha.chi.neo.ui.widgets.PermElicitationFormView;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tier-2 协作者契约单测（依赖 android.jar + 固定桩 AppConfig，零真机 UI 依赖）：
 * 覆盖 NativeLibEnv、EngineMeta、CodexVersionProbe、SensitiveWindowGuard、
 * SettingsLoginClient、ProviderDeviceCodeCard 与 PermElicitationFormView。
 */
public final class CodexHostCollaboratorsTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testNativeLibEnv();
        testEngineMeta();
        testCodexVersionProbeAndElf16k();
        testSensitiveWindowGuard();
        testSettingsLoginClient();
        testProviderDeviceCodeCardAndElicitationContracts();
        testStage2IntegrationContracts();
        testDevkitCrossPkgEnvAndCodexAccountClient();
        testStage2AuditFixes();
        testMultiCustomCompatibleEndpoints();
        System.out.println("PASS CodexHostCollaboratorsTest (" + passed + " assertions)");
    }

    private static void testNativeLibEnv() throws Exception {
        check("".equals(NativeLibEnv.staticRunLibPath(null)), "null nativeLibDir -> empty");
        check("".equals(NativeLibEnv.staticRunLibPath("   ")), "blank nativeLibDir -> empty");
        String p = NativeLibEnv.staticRunLibPath("/data/app/x/lib/arm64");
        check(p.endsWith("/libccstaticrun.so"), "staticRunLibPath appends libccstaticrun.so");

        Map<String, String> env = new LinkedHashMap<>();
        check(NativeLibEnv.applyStaticRunEnv(env, "/data/app/x/lib/arm64", "/home/codex"),
            "applyStaticRunEnv succeeds");
        check(p.equals(env.get(NativeLibEnv.ENV_STATIC_RUN)), "CCAPP_STATIC_RUN populated");
        check("/home/codex".equals(env.get(NativeLibEnv.ENV_CODEX_BIN)), "CCAPP_CODEX populated");
        check(!NativeLibEnv.applyStaticRunEnv(null, "/tmp"), "null env map returns false");

        File tmpDir = Files.createTempDirectory("codex-nativelib-test-").toFile();
        try {
            File elf = new File(tmpDir, "bin/codex");
            elf.getParentFile().mkdirs();
            Files.write(elf.toPath(), new byte[] { 0x7f, 'E', 'L', 'F', 2, 1, 1, 0 });
            File txt = new File(tmpDir, "not-elf");
            Files.writeString(txt.toPath(), "#!/bin/sh\necho hi\n", StandardCharsets.UTF_8);

            check(NativeLibEnv.isElfBinary(elf), "ELF magic recognized");
            check(!NativeLibEnv.isElfBinary(txt), "script rejected as ELF");
            check(NativeLibEnv.isExecutableElf(elf, true), "loaderMode allows non-chmod ELF file");
            check(elf.equals(NativeLibEnv.probeBinary(List.of(txt, elf), true)), "probeBinary picks first ELF");
            check(elf.equals(NativeLibEnv.probeCodexBinary(null, tmpDir, true)), "probeCodexBinary finds usr/bin/codex");

            List<String> cmd = NativeLibEnv.buildStaticRunCommand("/lib/arm64", elf.getPath(), List.of("--version"));
            check(cmd.size() == 6 && cmd.get(0).endsWith("libccstaticrun.so")
                && "--ccapp-static-exec".equals(cmd.get(1)) && cmd.get(2).equals(elf.getPath())
                && "--".equals(cmd.get(3)) && "codex".equals(cmd.get(4)) && "--version".equals(cmd.get(5)),
                "buildStaticRunCommand builds Mode A argv cleanly");
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testEngineMeta() {
        EngineMeta cur = EngineMeta.current();
        check(cur.isAgy() && !cur.isCodex() && !cur.supportsDeviceCodeLogin() && !cur.supportsResponsesProxy(),
            "stub AppConfig resolves to AGY HachiNeo");
        check(AppConfig.APP_PKG.equals(cur.appPkg()) && AppConfig.PORT == cur.port()
            && AppConfig.APP_LABEL.equals(cur.appLabel()),
            "current() reflects AppConfig fields");

        EngineMeta codexExplicit = EngineMeta.fromConfig("ha.chi.codnexture", 9894, "Codnexture", "codex");
        check(codexExplicit.isCodex() && !codexExplicit.isAgy()
            && codexExplicit.supportsDeviceCodeLogin() && codexExplicit.supportsResponsesProxy()
            && codexExplicit.port() == 9894,
            "explicit codex EngineMeta capabilities");

        EngineMeta codexInferred = EngineMeta.fromConfig("ha.chi.codnexture", 9895, "Codnexture", "");
        check(codexInferred.isCodex() && codexInferred.supportsDeviceCodeLogin(),
            "package/label inference detects codex when explicit engine empty");

        EngineMeta fallbackPort = EngineMeta.fromConfig("ha.chi.neo", -1, "HachiNeo", null);
        check(fallbackPort.isAgy() && fallbackPort.port() == EngineMeta.DEFAULT_PORT,
            "invalid port clamped to DEFAULT_PORT");
    }

    private static void testCodexVersionProbeAndElf16k() throws Exception {
        CodexVersionProbe.SemVer v178 = CodexVersionProbe.parseVersionOutput("codex-cli 0.178.0");
        CodexVersionProbe.SemVer v1774 = CodexVersionProbe.parseVersionOutput("rust-v0.177.4\n");
        CodexVersionProbe.SemVer vPre = CodexVersionProbe.parseVersionOutput("codex 0.177.4-rc.1+abc123");
        CodexVersionProbe.SemVer vOld = CodexVersionProbe.parseVersionOutput("codex-cli 0.177.3");
        check(v178 != null && "0.178.0".equals(v178.formatted()), "parse codex-cli 0.178.0");
        check(v1774 != null && CodexVersionProbe.isVersionSupported(v1774), "0.177.4 meets minimum");
        check(vPre != null && vPre.compareTo(v1774) < 0 && !CodexVersionProbe.isVersionSupported(vPre),
            "prerelease 0.177.4-rc.1 < 0.177.4");
        check(vOld != null && !CodexVersionProbe.isVersionSupported(vOld), "0.177.3 unsupported");
        check(CodexVersionProbe.parseVersionOutput("no version here") == null, "garbage returns null");

        CodexVersionProbe.CapabilityReport okRep = CodexVersionProbe.probeCapabilities("codex-cli 0.178.0", true);
        check(okRep.readyToRun() && okRep.supportsAppServerV2() && okRep.supportsThreadRevert()
            && okRep.supportsGranularApproval() && okRep.pageSize16kSafe(),
            "0.178.0 + 16KB aligned readyToRun");

        CodexVersionProbe.CapabilityReport badAlignRep = CodexVersionProbe.probeCapabilities("codex-cli 0.178.0", false);
        check(badAlignRep.parsed() && badAlignRep.supported() && !badAlignRep.readyToRun(),
            "unaligned ELF fails readyToRun");

        File tmpDir = Files.createTempDirectory("codex-elf16k-test-").toFile();
        try {
            File elf16k = new File(tmpDir, "aligned16k.elf");
            File elf4k = new File(tmpDir, "aligned4k.elf");
            writeMinimalElf64(elf16k, 16_384L);
            writeMinimalElf64(elf4k, 4_096L);
            check(CodexVersionProbe.isElf16kAligned(elf16k), "ELF64 PT_LOAD p_align=16384 passes");
            check(!CodexVersionProbe.isElf16kAligned(elf4k), "ELF64 PT_LOAD p_align=4096 rejected");
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testSensitiveWindowGuard() {
        int[] counts = { 0, 0 }; // [addCount, clearCount]
        SensitiveWindowGuard.FlagTarget targetA = new SensitiveWindowGuard.FlagTarget() {
            @Override public void addSecureFlag() { counts[0]++; }
            @Override public void clearSecureFlag() { counts[1]++; }
        };
        SensitiveWindowGuard.FlagTarget targetB = new SensitiveWindowGuard.FlagTarget() {
            @Override public void addSecureFlag() {}
            @Override public void clearSecureFlag() {}
        };

        check(SensitiveWindowGuard.acquire(targetA) == 1 && counts[0] == 1 && counts[1] == 0,
            "0->1 adds FLAG_SECURE once");
        check(SensitiveWindowGuard.acquire(targetA) == 2 && counts[0] == 1 && counts[1] == 0,
            "1->2 does not re-add FLAG_SECURE");
        check(SensitiveWindowGuard.release(targetA) == 1 && counts[1] == 0,
            "2->1 keeps FLAG_SECURE active");
        check(SensitiveWindowGuard.release(targetA) == 0 && counts[1] == 1,
            "1->0 clears FLAG_SECURE once");
        check(SensitiveWindowGuard.release(targetA) == 0 && counts[1] == 1,
            "redundant release at 0 is safe no-op");

        // Multi-target isolation & forceReleaseAll
        SensitiveWindowGuard.acquire(targetA);
        SensitiveWindowGuard.acquire(targetA);
        SensitiveWindowGuard.acquire(targetB);
        check(SensitiveWindowGuard.refCount(targetA) == 2 && SensitiveWindowGuard.refCount(targetB) == 1,
            "independent ref counts per target");
        SensitiveWindowGuard.forceReleaseAll(targetA);
        check(SensitiveWindowGuard.refCount(targetA) == 0 && counts[1] == 2
            && SensitiveWindowGuard.refCount(targetB) == 1,
            "forceReleaseAll clears targetA without affecting targetB");
        SensitiveWindowGuard.forceReleaseAll(targetA);
        check(counts[1] == 2, "second forceReleaseAll is no-op");
        SensitiveWindowGuard.forceReleaseAll(targetB);

        // Null safety & API 33 clip sensitivity gate
        check(SensitiveWindowGuard.acquire((android.app.Activity) null) == 0, "null activity acquire safe");
        check(SensitiveWindowGuard.release((android.app.Activity) null) == 0, "null activity release safe");
        check(SensitiveWindowGuard.markClipSensitive(null) == null, "null clipData safe");
        check(!SensitiveWindowGuard.shouldMarkClipSensitive(26)
            && !SensitiveWindowGuard.shouldMarkClipSensitive(32)
            && SensitiveWindowGuard.shouldMarkClipSensitive(33)
            && SensitiveWindowGuard.shouldMarkClipSensitive(36),
            "shouldMarkClipSensitive gates on API >= 33");
        check("android.content.extra.IS_SENSITIVE".equals(SensitiveWindowGuard.EXTRA_IS_SENSITIVE_KEY),
            "EXTRA_IS_SENSITIVE_KEY matches Android ClipDescription constant");
    }

    private static void testSettingsLoginClient() {
        check("/api/codex/login/device/poll".equals(SettingsLoginClient.buildDevicePollPath(null)),
            "poll path without id");
        check("/api/codex/login/device/poll?id=da%201%2F2".equals(SettingsLoginClient.buildDevicePollPath(" da 1/2 ")),
            "poll path URL-encodes safely");

        RelayValidationResult okHttps = SettingsLoginClient.validateRelayConfig(
            "https://relay.example.com/v1///", "sk-test-key-1234567890", "responses"
        );
        check(okHttps.valid() && "https://relay.example.com/v1".equals(okHttps.normalizedBaseUrl())
            && !okHttps.requiresLocalResponsesProxy(),
            "valid HTTPS responses relay");

        RelayValidationResult chatRelay = SettingsLoginClient.validateRelayConfig(
            "https://relay.example.com/v1", "sk-test-key-1234567890", "chat_completions"
        );
        check(chatRelay.valid() && chatRelay.requiresLocalResponsesProxy()
            && chatRelay.warnings().contains("requires_local_responses_proxy"),
            "chat_completions relay flags local responses proxy requirement");

        RelayValidationResult loopbackHttp = SettingsLoginClient.validateRelayConfig(
            "http://127.0.0.1:8787/v1", "local-key", "responses"
        );
        check(loopbackHttp.valid() && loopbackHttp.warnings().contains("loopback_plaintext_http"),
            "loopback HTTP allowed with warning");

        check(!SettingsLoginClient.validateRelayConfig("http://relay.example.com/v1", "k", "responses").valid(),
            "remote plaintext HTTP blocked");
        check(!SettingsLoginClient.validateRelayConfig("https://user:pass@relay.example.com/v1", "k", "responses").valid(),
            "embedded credentials blocked");
        check(!SettingsLoginClient.validateRelayConfig("file:///etc/passwd", "k", "responses").valid(),
            "non-http scheme blocked");
        check(!SettingsLoginClient.validateRelayConfig("https://relay.example.com/v1?x=1", "k", "responses").valid(),
            "query string in baseUrl blocked");
        check(!SettingsLoginClient.validateRelayConfig("https://relay.example.com/v1", "bad key\n", "responses").valid(),
            "control/whitespace in apiKey blocked");

        DeviceCodeStartResult startOk = SettingsLoginClient.parseDeviceCodeStartBody(
            "{\"device_auth_id\":\"da_9\",\"user_code\":\"WXYZ-5678\",\"verification_uri\":\"https://auth.openai.com/device\",\"expires_in\":600,\"interval\":5}",
            200, "", 1_000L
        );
        check(startOk.ok() && "WXYZ-5678".equals(startOk.state().userCode())
            && startOk.state().remainingSeconds(1_000L) == 600L,
            "parseDeviceCodeStartBody parses snake_case response");

        DeviceCodePollResult pollSlow = SettingsLoginClient.parseDeviceCodePollBody(
            "{\"status\":\"slow_down\",\"interval\":10}", 200, ""
        );
        check(pollSlow.ok() && pollSlow.status() == PollStatus.SLOW_DOWN && pollSlow.intervalSec() == 10,
            "parseDeviceCodePollBody slow_down");

        DeviceCodePollResult pollErr = SettingsLoginClient.parseDeviceCodePollBody(
            "{\"status\":\"failed\",\"error\":\"Authorization: Bearer superSecretToken12345\"}", 200, ""
        );
        check(pollErr.status() == PollStatus.FAILED && !pollErr.error().contains("superSecretToken12345"),
            "parseDeviceCodePollBody scrubs bearer secret from error");

        ConnectionTestResult testFail = SettingsLoginClient.parseConnectionTestBody(
            "{\"ok\":false,\"status\":401,\"error\":\"invalid key sk-proj-AbCdEfGhIjKlMnOpQrStUvWxYz0123\"}",
            401, ""
        );
        check(!testFail.ok() && testFail.upstreamStatus() == 401 && !testFail.error().contains("sk-proj-"),
            "parseConnectionTestBody scrubs OpenAI key");

        OpResult busyOp = SettingsLoginClient.parseOpBody("{\"error\":\"busy\",\"message\":\"saving\"}", 409, "");
        check(!busyOp.ok() && busyOp.isBusy(), "parseOpBody detects 409 busy");
    }

    private static void testProviderDeviceCodeCardAndElicitationContracts() {
        check("00:00".equals(ProviderDeviceCodeCard.formatCountdown(0L)), "countdown 0s");
        check("04:59".equals(ProviderDeviceCodeCard.formatCountdown(299L)), "countdown 299s");
        check("1:01:05".equals(ProviderDeviceCodeCard.formatCountdown(3665L)), "countdown >1h");
        check("acc".equals(ProviderDeviceCodeCard.statusKindFor(DeviceCodePhase.POLLING))
            && "ok".equals(ProviderDeviceCodeCard.statusKindFor(DeviceCodePhase.SUCCEEDED))
            && "warn".equals(ProviderDeviceCodeCard.statusKindFor(DeviceCodePhase.EXPIRED))
            && "err".equals(ProviderDeviceCodeCard.statusKindFor(DeviceCodePhase.FAILED)),
            "ProviderDeviceCodeCard statusKindFor mapping");
        check(ProviderDeviceCodeCard.isSensitivePhase(DeviceCodePhase.SHOWING_CODE)
            && ProviderDeviceCodeCard.isSensitivePhase(DeviceCodePhase.POLLING)
            && ProviderDeviceCodeCard.isSensitivePhase(DeviceCodePhase.PAUSED_BACKGROUND)
            && !ProviderDeviceCodeCard.isSensitivePhase(DeviceCodePhase.IDLE)
            && !ProviderDeviceCodeCard.isSensitivePhase(DeviceCodePhase.SUCCEEDED),
            "ProviderDeviceCodeCard isSensitivePhase accuracy");

        ApprovalElicitationCard normal = new ApprovalElicitationCard(
            "r1", 5L, ApprovalLifecycle.PENDING, "Patch", "", "", "/ws", false,
            List.of(), FileDiffPreview.unified("+a\n-b", 1, 1), List.of()
        );
        ApprovalElicitationCard checkpoint = new ApprovalElicitationCard(
            "r2", 5L, ApprovalLifecycle.PENDING, "Danger", "", "rm -rf /tmp/x", "/ws", true,
            List.of("rm -rf"), null, List.of()
        );
        check(PermElicitationFormView.shouldEnableActions(normal, 5L)
            && PermElicitationFormView.shouldShowApproveForSession(normal, 5L),
            "normal pending card enables actions and session approve");
        check(!PermElicitationFormView.shouldEnableActions(normal, 6L)
            && !PermElicitationFormView.shouldShowApproveForSession(normal, 6L),
            "#42622 epoch change disables all actions");
        check(PermElicitationFormView.shouldEnableActions(checkpoint, 5L)
            && !PermElicitationFormView.shouldShowApproveForSession(checkpoint, 5L),
            "humanCheckpoint hides approve-for-session while keeping single approve enabled");

        StringBuilder bigDiff = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            if (i > 0) bigDiff.append('\n');
            bigDiff.append("+line ").append(i);
        }
        PermElicitationFormView.DiffSnippet snap = PermElicitationFormView.truncateDiffPreview(bigDiff.toString(), 20);
        check(snap.omittedLines() == 80 && snap.text().split("\n", -1).length == 20,
            "truncateDiffPreview caps lines and reports omitted count");
    }

    private static void testStage2IntegrationContracts() throws Exception {
        // 1) DevkitPlan.isCompatible 对 ha.chi.codnexture 与 ha.chi.neo 的同 compat 清单兼容
        check(DevkitPlan.isCompatible("ha.chi.codnexture", 1, "ha.chi.neo", 1),
            "codnexture accepts main ha.chi.neo compat=1 devkit");
        check(!DevkitPlan.isCompatible("ha.chi.codnexture", 1, "ha.chi.neo", 2),
            "codnexture rejects compat mismatch");
        check(!DevkitPlan.isCompatible("ha.chi.codnexture", 1, "com.evil.pkg", 1),
            "codnexture rejects foreign targetPkg");
        check(!DevkitPlan.isCompatible("com.evil.pkg", 1, "ha.chi.neo", 1),
            "foreign appPkg rejected even for ha.chi.neo target");

        // 2) CodexFirstRunHelper 首装分流与 ELF64 AArch64 校验
        check(CodexFirstRunHelper.isCodexEngine("codex") && !CodexFirstRunHelper.isCodexEngine("agy")
            && !CodexFirstRunHelper.isCodexEngine(null), "CodexFirstRunHelper.isCodexEngine");
        check(GatewayProcGuard.isInstallerCmd("node /app/scripts/install-codex.mjs"),
            "GatewayProcGuard recognizes install-codex installer");
        check(AppConfig.APP_ENGINE.equals(NativeHostBridge.appEngine())
            && !NativeHostBridge.isCodex()
            && AppConfig.APP_LABEL.equals(NativeHostBridge.appLabel()),
            "NativeHostBridge exposes AppConfig engine & label");

        File tmpDir = Files.createTempDirectory("codex-firstrun-test-").toFile();
        try {
            File goodElf = CodexFirstRunHelper.codexBinary(tmpDir);
            goodElf.getParentFile().mkdirs();
            writeAarch64Elf(goodElf, 183);
            File x86Elf = new File(tmpDir, "x86-codex");
            writeAarch64Elf(x86Elf, 62);
            File txt = new File(tmpDir, "script.sh");
            Files.writeString(txt.toPath(), "#!/bin/sh\necho hi\n", StandardCharsets.UTF_8);

            check(CodexFirstRunHelper.isElf64Aarch64File(goodElf), "valid AArch64 ELF passes");
            check(!CodexFirstRunHelper.isElf64Aarch64File(x86Elf), "x86_64 ELF rejected");
            check(!CodexFirstRunHelper.isElf64Aarch64File(txt), "non-ELF script rejected");
        } finally {
            deleteRecursively(tmpDir);
        }

        // 3) PermCodexBridgeHelper 卡片组装、epoch 递增与字段转译
        PermCodexBridgeHelper.setServerEpochForTest(3L);
        check(PermCodexBridgeHelper.currentServerEpoch() == 3L, "setServerEpochForTest");
        check(PermCodexBridgeHelper.bumpServerEpoch() == 4L, "bumpServerEpoch increments");
        PermCardBlock block = new PermCardBlock(
            "blk-1", "msg-1", "assistant", "perm-9", "apply_patch", "edit a.txt",
            "{\"command\":\"echo hi\",\"cwd\":\"/ws\",\"unifiedDiff\":\"+new\\n-old\",\"humanCheckpoint\":true,\"serverEpoch\":4,\"fields\":[{\"key\":\"api_token\",\"label\":\"Token\",\"type\":\"text\",\"required\":true}]}",
            "", false
        );
        LiveStatusModels.PendingPermInfo live = new LiveStatusModels.PendingPermInfo(
            "perm-9", "run-1", "apply_patch", "apply_patch", "edit a.txt", "",
            "", "needs review", List.of(), false, "", "", false, false, List.of()
        );
        ApprovalElicitationCard card = PermCodexBridgeHelper.buildCard(block, live, 4L);
        check("perm-9".equals(card.requestId()) && card.serverEpoch() == 4L
            && card.humanCheckpoint() && card.containsSensitiveField()
            && card.diffPreview() != null && card.diffPreview().available()
            && card.diffPreview().addedLines() == 1 && card.diffPreview().deletedLines() == 1,
            "PermCodexBridgeHelper builds full ApprovalElicitationCard");
        Map<String, Object> allowFields = PermCodexBridgeHelper.buildApproveFields(Map.of("api_token", "x"), true, 4L);
        check("allow_always".equals(allowFields.get("decision")) && Long.valueOf(4L).equals(allowFields.get("serverEpoch")),
            "buildApproveFields includes decision and serverEpoch");
        Map<String, Object> denyFields = PermCodexBridgeHelper.buildDeclineFields(4L);
        check("deny".equals(denyFields.get("decision")), "buildDeclineFields");

        // 无 serverEpoch 负载按 permId 锁定首次捕获 epoch，重启递增后自动过期
        PermCardBlock noEpochBlk = new PermCardBlock("blk-2", "msg-2", "assistant", "perm-no-ep", "bash", "ls", "ls", "", false);
        ApprovalElicitationCard c1 = PermCodexBridgeHelper.buildCard(noEpochBlk, null, 4L);
        PermCodexBridgeHelper.bumpServerEpoch();
        ApprovalElicitationCard c2 = PermCodexBridgeHelper.buildCard(noEpochBlk, null, PermCodexBridgeHelper.currentServerEpoch());
        check(c1.serverEpoch() == 4L && c2.serverEpoch() == 4L && c2.isExpiredByRestart(PermCodexBridgeHelper.currentServerEpoch()),
            "PermCodexBridgeHelper pins first-seen epoch per permId across restarts");
    }

    private static void testDevkitCrossPkgEnvAndCodexAccountClient() throws Exception {
        check(DevkitCrossPkgEnv.isCrossPackage("ha.chi.codnexture", "ha.chi.neo"),
            "ha.chi.codnexture vs ha.chi.neo is cross-package");
        check(!DevkitCrossPkgEnv.isCrossPackage("ha.chi.neo", "ha.chi.neo"),
            "same package is not cross-package");

        File tmpRoot = Files.createTempDirectory("devkit-crosspkg-test-").toFile();
        try {
            File usr = new File(tmpRoot, "files/usr");
            new File(usr, "lib").mkdirs();
            new File(usr, "etc/tls").mkdirs();
            new File(usr, "etc/fonts").mkdirs();
            new File(usr, "etc/ImageMagick-7").mkdirs();
            new File(usr, "libexec/git-core").mkdirs();
            new File(usr, "share/git-core/templates").mkdirs();
            new File(usr, "share/terminfo").mkdirs();
            Files.writeString(new File(usr, "etc/tls/cert.pem").toPath(), "CERT\n", StandardCharsets.UTF_8);
            Files.writeString(new File(usr, "etc/tls/openssl.cnf").toPath(), "CFG\n", StandardCharsets.UTF_8);
            Files.writeString(new File(usr, "etc/fonts/fonts.conf").toPath(), "<fontconfig/>\n", StandardCharsets.UTF_8);

            Map<String, String> crossEnv = new LinkedHashMap<>();
            DevkitCrossPkgEnv.apply(crossEnv, usr, "ha.chi.codnexture", "ha.chi.neo");
            check(!crossEnv.containsKey("LD_LIBRARY_PATH"), "relocatable cross-pkg (ha.chi.codnexture) omits global LD_LIBRARY_PATH");
            check(!DevkitCrossPkgEnv.needsFallbackLdLibraryPath("ha.chi.codnexture", "ha.chi.neo"),
                "ha.chi.codnexture does not need fallback LD_LIBRARY_PATH");
            check(DevkitCrossPkgEnv.needsFallbackLdLibraryPath("com.example.very.long.pkg", "ha.chi.neo"),
                "non-relocatable >18B pkg still needs fallback LD_LIBRARY_PATH");
            Map<String, String> longCrossEnv = new LinkedHashMap<>();
            DevkitCrossPkgEnv.apply(longCrossEnv, usr, "com.example.very.long.pkg", "ha.chi.neo");
            check(new File(usr, "lib").getPath().equals(longCrossEnv.get("LD_LIBRARY_PATH")),
                "non-relocatable >18B cross-pkg keeps fallback LD_LIBRARY_PATH");
            check("1".equals(crossEnv.get("GIT_CONFIG_NOSYSTEM")), "cross GIT_CONFIG_NOSYSTEM");
            check(usr.getPath().equals(crossEnv.get("TERMUX__PREFIX")), "cross TERMUX__PREFIX");
            check(usr.getParentFile().getPath().equals(crossEnv.get("TERMUX__ROOTFS")), "cross TERMUX__ROOTFS");
            String ca = new File(usr, "etc/tls/cert.pem").getPath();
            check(ca.equals(crossEnv.get("SSL_CERT_FILE")) && ca.equals(crossEnv.get("CURL_CA_BUNDLE"))
                && ca.equals(crossEnv.get("REQUESTS_CA_BUNDLE")) && ca.equals(crossEnv.get("GIT_SSL_CAINFO"))
                && ca.equals(crossEnv.get("NODE_EXTRA_CA_CERTS")), "all 5 CA env vars populated");
            check(new File(usr, "etc/tls/openssl.cnf").getPath().equals(crossEnv.get("OPENSSL_CONF")), "OPENSSL_CONF");
            check(new File(usr, "libexec/git-core").getPath().equals(crossEnv.get("GIT_EXEC_PATH")), "GIT_EXEC_PATH");
            check(new File(usr, "share/git-core/templates").getPath().equals(crossEnv.get("GIT_TEMPLATE_DIR")), "GIT_TEMPLATE_DIR");
            check(new File(usr, "share/terminfo").getPath().equals(crossEnv.get("TERMINFO")), "TERMINFO");
            check(new File(usr, "share/terminfo").getPath().equals(crossEnv.get("TERMINFO_DIRS")), "TERMINFO_DIRS");
            check(new File(usr, "etc/fonts/fonts.conf").getPath().equals(crossEnv.get("FONTCONFIG_FILE")), "FONTCONFIG_FILE");
            check(new File(usr, "etc/ImageMagick-7").getPath().equals(crossEnv.get("MAGICK_CONFIGURE_PATH")), "MAGICK_CONFIGURE_PATH");

            Map<String, String> sameEnv = new LinkedHashMap<>();
            DevkitCrossPkgEnv.apply(sameEnv, usr, "ha.chi.neo", "ha.chi.neo");
            check(!sameEnv.containsKey("LD_LIBRARY_PATH") && !sameEnv.containsKey("GIT_CONFIG_NOSYSTEM")
                && !sameEnv.containsKey("TERMUX__PREFIX"), "same-pkg does not force cross-pkg vars");
            check(ca.equals(sameEnv.get("SSL_CERT_FILE")), "same-pkg still preserves CA bundle");
        } finally {
            deleteRecursively(tmpRoot);
        }

        CodexAccountClient.OAuthStartResult oa = CodexAccountClient.parseOAuthStartBody(
            "{\"ok\":true,\"loginId\":\"lg-1\",\"authUrl\":\"https://auth.openai.com/oauth/authorize?x=1\",\"expiresInSec\":600,\"intervalSec\":3}",
            200, ""
        );
        check(oa.ok() && "lg-1".equals(oa.loginId()) && oa.authUrl().startsWith("https://auth.openai.com/") && oa.expiresInSec() == 600L,
            "CodexAccountClient parses OAuth start payload");
        CodexAccountClient.OAuthStartResult oaBad = CodexAccountClient.parseOAuthStartBody("{\"ok\":true}", 200, "");
        check(!oaBad.ok(), "CodexAccountClient rejects incomplete OAuth payload");

        CodexAccountClient.AccountStatusResult st = CodexAccountClient.parseAccountStatusBody(
            "{\"ok\":true,\"loggedIn\":true,\"authMode\":\"chatgpt\",\"accountLabel\":\"user@openai.com\",\"hasApiKey\":false,\"wireApi\":\"responses\"}",
            200, ""
        );
        check(st.ok() && st.loggedIn() && "chatgpt".equals(st.authMode()) && "user@openai.com".equals(st.accountLabel()),
            "CodexAccountClient parses account status payload");
    }

    private static void testStage2AuditFixes() {
        // 1. Updater.apkName follows AppConfig.APP_ENGINE (stub is "agy")
        check("hachineo-36.apk".equals(Updater.apkName("36")), "Updater.apkName(36) matches agy stub");
        check("hachineo.apk".equals(Updater.apkName("28")), "Updater.apkName(28) matches agy stub");

        // 2. Share.secret blocks Codex credential/config/shard files
        check(Share.secret(new File("/data/user/0/ha.chi.codnexture/files/home/.codex/auth.json")),
            "Share.secret blocks ~/.codex/auth.json");
        check(Share.secret(new File("/data/user/0/ha.chi.codnexture/files/home/.codex/.credentials.json")),
            "Share.secret blocks ~/.codex/.credentials.json");
        check(Share.secret(new File("/data/user/0/ha.chi.codnexture/files/home/.codex/config.toml")),
            "Share.secret blocks ~/.codex/config.toml");
        check(Share.secret(new File("/data/user/0/ha.chi.codnexture/files/home/.codex/api-providers.json")),
            "Share.secret blocks ~/.codex/api-providers.json");
        check(Share.secret(new File("/data/user/0/ha.chi.codnexture/files/home/.codnexture/shards/s1/home/auth.json")),
            "Share.secret blocks .codnexture/shards auth.json");
        check(Share.secret(new File("/data/user/0/ha.chi.codnexture/files/home/codnexture-shards/s1/config.toml")),
            "Share.secret blocks codnexture-shards config.toml");
        check(!Share.secret(new File("/data/user/0/ha.chi.codnexture/files/home/workspace/README.md")),
            "Share.secret allows ordinary workspace file");

        // 3. FactoryReset covers Codex config in MOVE and Codex credentials/shards in KEYS
        List<String> move = List.of(FactoryReset.MOVE);
        List<String> keys = List.of(FactoryReset.KEYS);
        check(move.contains(".codex/config.toml") && move.contains(".codex/rules")
            && move.contains(".codex/skills") && move.contains(".codex/prompts"),
            "FactoryReset.MOVE covers Codex config/rules/skills/prompts");
        check(keys.contains(".codex/auth.json") && keys.contains(".codex/.credentials.json")
            && keys.contains(".codex/api-providers.json") && keys.contains(".codnexture/shards"),
            "FactoryReset.KEYS covers Codex credentials and shards");

        // 4. SettingsProviderModels parses wireApi into ProviderEntry
        Map<String, Object> rawProv = new LinkedHashMap<>();
        rawProv.put("id", "codex-custom");
        rawProv.put("label", "Custom Relay");
        rawProv.put("baseUrl", "https://api.deepseek.com/v1");
        rawProv.put("wireApi", "chat_completions");
        rawProv.put("defaultModel", "deepseek-chat");
        rawProv.put("hasKey", true);
        SettingsProviderModels.ProviderEntry parsed = SettingsProviderModels.parseProviderEntry(rawProv);
        check(parsed != null && "chat_completions".equals(parsed.wireApi())
            && "deepseek-chat".equals(parsed.defaultModel()) && parsed.hasKey(),
            "SettingsProviderModels parses wireApi & relay fields");

        // 5. SettingsLoginClient.buildProviderSavePayload omits empty apiKey & preserves id/models/wireApi
        Map<String, Object> payload = SettingsLoginClient.buildProviderSavePayload(
            "codex-custom", "https://api.deepseek.com/v1/", "", "chat_completions",
            "deepseek-chat", List.of(Map.of("id", "deepseek-reasoner"))
        );
        check("codex-custom".equals(payload.get("id")), "payload preserves real providerId");
        check("https://api.deepseek.com/v1".equals(payload.get("baseUrl")), "payload trims trailing slash");
        check(!payload.containsKey("apiKey"), "payload omits blank apiKey so saved key is preserved");
        check("chat_completions".equals(payload.get("wireApi")), "payload preserves wireApi");
        check("deepseek-chat".equals(payload.get("defaultModel")), "payload preserves defaultModel");
        check(payload.get("extraModels") instanceof List<?> xs && xs.size() == 1, "payload preserves extraModels");
    }

    private static void testMultiCustomCompatibleEndpoints() throws Exception {
        // 1. ProviderEntry.isDynamicCodexCustom() 精确区分动态新增兼容接口与内置预设
        Map<String, Object> dynRaw = new LinkedHashMap<>();
        dynRaw.put("id", "codex-custom-a1b2c3d4");
        dynRaw.put("label", "DeepSeek");
        dynRaw.put("group", "codex");
        dynRaw.put("custom", true);
        dynRaw.put("protocol", "codex-relay");
        dynRaw.put("baseUrl", "https://api.deepseek.com/v1");
        dynRaw.put("hasKey", true);
        SettingsProviderModels.ProviderEntry dyn = SettingsProviderModels.parseProviderEntry(dynRaw);
        check(dyn != null && dyn.isDynamicCodexCustom(), "dynamic codex-custom-* entry recognized");

        Map<String, Object> builtinRaw = new LinkedHashMap<>(dynRaw);
        builtinRaw.put("id", "codex-custom");
        SettingsProviderModels.ProviderEntry builtin = SettingsProviderModels.parseProviderEntry(builtinRaw);
        check(builtin != null && !builtin.isDynamicCodexCustom(), "built-in codex-custom is not dynamic removable");

        // 2. CodexQuotaCardHelper.needsEmptyModelsHint 覆盖动态 codex-custom-*
        check(CodexQuotaCardHelper.needsEmptyModelsHint("codex-custom-a1b2c3d4"),
            "needsEmptyModelsHint recognizes dynamic codex-custom-*");

        // 3. SettingsLoginClient.OpResult 解析返回的 providerId，同时兼容 5/6 参构造
        OpResult createdOp = SettingsLoginClient.parseOpBody(
            "{\"ok\":true,\"id\":\"codex-custom-9f8e7d6c\",\"baseUrl\":\"https://api.deepseek.com/v1\",\"message\":\"saved\"}",
            200, ""
        );
        check(createdOp.ok() && "codex-custom-9f8e7d6c".equals(createdOp.providerId())
            && "https://api.deepseek.com/v1".equals(createdOp.baseUrl()),
            "OpResult parses created providerId & baseUrl");
        OpResult legacy5 = new OpResult(true, 200, "ok", "", "");
        check("".equals(legacy5.providerId()) && "".equals(legacy5.baseUrl()), "5-arg OpResult remains backwards compatible");

        // 4. buildProviderSavePayload(create=true, label) & buildProviderTestPayload(draft=true)
        Map<String, Object> createPayload = SettingsLoginClient.buildProviderSavePayload(
            "", "https://api.deepseek.com/v1/", "sk-test", "chat_completions",
            "deepseek-chat", List.of(), Integer.valueOf(128000), " DeepSeek ", true
        );
        check(Boolean.TRUE.equals(createPayload.get("create")), "create payload sets create=true");
        check(!createPayload.containsKey("id"), "create payload omits empty id");
        check("DeepSeek".equals(createPayload.get("label")), "create payload trims label");

        Map<String, Object> draftTest = SettingsLoginClient.buildProviderTestPayload(
            "", "https://api.deepseek.com/v1/", "sk-test", "responses", true
        );
        check(Boolean.TRUE.equals(draftTest.get("draft")) && "".equals(draftTest.get("id")),
            "draft test payload sends draft=true and empty id");

        // 5. CodexRelayFormRules 反射验证新建草稿、编辑标签与新建必填校验
        Class<?> rulesCls = Class.forName("ha.chi.neo.ui.settings.CodexRelayFormRules");
        java.lang.reflect.Method draftM = rulesCls.getDeclaredMethod("draftProviderForNew");
        java.lang.reflect.Method editLblM = rulesCls.getDeclaredMethod("editableLabelFor", SettingsProviderModels.ProviderEntry.class);
        java.lang.reflect.Method precheckM = rulesCls.getDeclaredMethod(
            "precheckSaveInputs", SettingsProviderModels.ProviderEntry.class,
            String.class, String.class, String.class, String.class, boolean.class
        );
        draftM.setAccessible(true); editLblM.setAccessible(true); precheckM.setAccessible(true);
        SettingsProviderModels.ProviderEntry draftProv = (SettingsProviderModels.ProviderEntry) draftM.invoke(null);
        check("".equals(draftProv.id()) && draftProv.custom() && !draftProv.hasKey(), "draftProviderForNew has empty id & no saved key");
        check("DeepSeek".equals(editLblM.invoke(null, dyn)), "editableLabelFor keeps custom user label");
        Map<String, Object> defLblRaw = new LinkedHashMap<>(dynRaw);
        defLblRaw.put("label", "自定义接口 (a1b2c3d4)");
        check("".equals(editLblM.invoke(null, SettingsProviderModels.parseProviderEntry(defLblRaw))),
            "editableLabelFor hides auto-generated fallback label");
        Object noUrlRes = precheckM.invoke(null, draftProv, "", "sk-test", "", "", true);
        java.lang.reflect.Method okM = noUrlRes.getClass().getDeclaredMethod("ok");
        okM.setAccessible(true);
        check(!((Boolean) okM.invoke(noUrlRes)), "creatingNew requires non-empty baseUrl");
    }

    private static void writeAarch64Elf(File dst, int machine) throws Exception {
        ByteBuffer buf = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(0, (byte) 0x7f);
        buf.put(1, (byte) 'E');
        buf.put(2, (byte) 'L');
        buf.put(3, (byte) 'F');
        buf.put(4, (byte) 2);
        buf.put(5, (byte) 1);
        buf.put(6, (byte) 1);
        buf.putShort(18, (short) machine);
        try (FileOutputStream out = new FileOutputStream(dst)) {
            out.write(buf.array());
        }
    }

    /** 构造最小合法 ELF64 LE 文件（64 字节头 + 1 个 56 字节 PT_LOAD 段表项）。 */
    private static void writeMinimalElf64(File dst, long pAlign) throws Exception {
        ByteBuffer buf = ByteBuffer.allocate(120).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(0, (byte) 0x7f);
        buf.put(1, (byte) 'E');
        buf.put(2, (byte) 'L');
        buf.put(3, (byte) 'F');
        buf.put(4, (byte) 2);   // ELFCLASS64
        buf.put(5, (byte) 1);   // ELFDATA2LSB
        buf.put(6, (byte) 1);   // EV_CURRENT
        buf.putLong(32, 64L);   // e_phoff
        buf.putShort(54, (short) 56); // e_phentsize
        buf.putShort(56, (short) 1);  // e_phnum
        // PT_LOAD at offset 64
        buf.putInt(64, 1);            // p_type = PT_LOAD
        buf.putLong(64 + 48, pAlign); // p_align
        try (FileOutputStream out = new FileOutputStream(dst)) {
            out.write(buf.array());
        }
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
