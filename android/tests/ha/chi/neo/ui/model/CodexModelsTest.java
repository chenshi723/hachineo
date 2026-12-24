package ha.chi.neo.ui.model;

import ha.chi.neo.ui.model.CodexEffortResolver.EffortLevel;
import ha.chi.neo.ui.model.CodexEffortResolver.ModelCapability;
import ha.chi.neo.ui.model.CodexEffortResolver.ReasonCode;
import ha.chi.neo.ui.model.CodexEffortResolver.Resolution;
import ha.chi.neo.ui.model.CodexLoginModels.ApprovalElicitationCard;
import ha.chi.neo.ui.model.CodexLoginModels.ApprovalLifecycle;
import ha.chi.neo.ui.model.CodexLoginModels.DeviceCodePhase;
import ha.chi.neo.ui.model.CodexLoginModels.DeviceCodeState;
import ha.chi.neo.ui.model.CodexLoginModels.ElicitationField;
import ha.chi.neo.ui.model.CodexLoginModels.FieldType;
import ha.chi.neo.ui.model.CodexLoginModels.FileDiffPreview;
import ha.chi.neo.ui.model.CodexSessionGuard.BlockReason;
import ha.chi.neo.ui.model.CodexSessionGuard.EngineKind;
import ha.chi.neo.ui.model.CodexSessionGuard.GuardVerdict;
import ha.chi.neo.ui.model.CodexSessionGuard.RevertRequest;
import ha.chi.neo.ui.model.CodexSessionGuard.SessionMeta;
import ha.chi.neo.ui.model.SecretScrubber.Category;
import ha.chi.neo.ui.model.SecretScrubber.ScrubResult;
import ha.chi.neo.ui.model.UsageFormatters.CompactAlertTier;
import ha.chi.neo.ui.model.UsageFormatters.ContextPressure;
import ha.chi.neo.ui.model.UsageFormatters.CreditsSnapshot;
import ha.chi.neo.ui.model.UsageFormatters.RateLimitWindow;

import java.util.List;
import java.util.Map;

/**
 * Tier-1 纯 JVM 单测（零 android.jar）：
 * 覆盖 CodexEffortResolver、CodexSessionGuard、UsageFormatters、SecretScrubber 与 CodexLoginModels。
 */
public final class CodexModelsTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        testEffortResolver();
        testSessionGuard();
        testUsageFormatters();
        testSecretScrubberAll8AndReDos();
        testLoginAndApprovalModels();
        System.out.println("PASS CodexModelsTest (" + passed + " assertions)");
    }

    private static void testEffortResolver() {
        check(EffortLevel.fromWire("none") == EffortLevel.NONE, "fromWire none");
        check(EffortLevel.fromWire("  XHIGH ") == EffortLevel.XHIGH, "fromWire xhigh case-insensitive");
        check(EffortLevel.fromWire("extra_high") == EffortLevel.XHIGH, "fromWire extra_high alias");
        check(EffortLevel.fromWire("max") == EffortLevel.MAX && EffortLevel.fromWire(" MAX ") == EffortLevel.MAX, "fromWire max");
        check(EffortLevel.fromWire("unknown") == null && EffortLevel.fromWire(null) == null, "fromWire invalid");

        ModelCapability deepseekFlash = new ModelCapability(
            "deepseek-flash", "DeepSeek Flash",
            List.of(EffortLevel.LOW, EffortLevel.HIGH, EffortLevel.MAX),
            EffortLevel.HIGH, false, 1_048_576
        );
        Resolution dsMax = CodexEffortResolver.resolve("max", deepseekFlash);
        check(!dsMax.downgraded() && dsMax.effective() == EffortLevel.MAX && dsMax.reasonCode() == ReasonCode.EXACT_MATCH,
            "deepseek-flash max exact match must not downgrade to low");

        CodexEffortResolver.WireResolution wireMax = CodexEffortResolver.resolveWire("max", "deepseek-flash", List.of("low", "high", "max"));
        check(!wireMax.downgraded() && "max".equals(wireMax.effectiveWire()), "resolveWire max exact match");
        CodexEffortResolver.WireResolution wireMaxDown = CodexEffortResolver.resolveWire("max", "gpt-5-codex", List.of("low", "medium", "high"));
        check(wireMaxDown.downgraded() && "high".equals(wireMaxDown.effectiveWire()) && "max".equals(wireMaxDown.preferredWire()),
            "resolveWire max downgrades to nearest lower high when unsupported");
        CodexEffortResolver.WireResolution wireCustom = CodexEffortResolver.resolveWire("TURBO", "custom-m", List.of("low", "turbo"));
        check(!wireCustom.downgraded() && "turbo".equals(wireCustom.effectiveWire()),
            "resolveWire preserves model-declared custom level case-insensitively");
        CodexEffortResolver.WireResolution wireEmpty = CodexEffortResolver.resolveWire("high", "loading-m", List.of());
        check(!wireEmpty.downgraded() && "high".equals(wireEmpty.effectiveWire()),
            "resolveWire does not falsely downgrade when availableLevels is empty");
        CodexEffortResolver.WireResolution wireDefault = CodexEffortResolver.resolveWire("", "deepseek-flash", List.of("low", "high", "max"));
        check(!wireDefault.downgraded() && "".equals(wireDefault.effectiveWire()), "resolveWire empty keeps default");

        // Default supportedEffortsForModel includes max for custom relay models while keeping known GPT-5.4 / codex-mini caps
        check(List.of("low", "medium", "high", "xhigh", "max")
            .equals(CodexEffortResolver.supportedEffortsForModel("custom-relay-model", List.of())),
            "custom relay model defaults to 5 levels including max");
        check(List.of("low", "medium", "high", "xhigh")
            .equals(CodexEffortResolver.supportedEffortsForModel("gpt-5.4", List.of())),
            "gpt-5.4 keeps 4 levels up to xhigh");
        check(List.of("low", "medium", "high")
            .equals(CodexEffortResolver.supportedEffortsForModel("gpt-5.1-codex-mini", List.of())),
            "codex-mini keeps 3 levels");

        ModelCapability gpt5 = new ModelCapability(
            "gpt-5-codex", "GPT-5 Codex",
            List.of(EffortLevel.LOW, EffortLevel.MEDIUM, EffortLevel.HIGH),
            EffortLevel.MEDIUM, true, 272_000
        );
        Resolution exact = CodexEffortResolver.resolve(EffortLevel.HIGH, gpt5);
        check(!exact.downgraded() && exact.effective() == EffortLevel.HIGH && exact.reasonCode() == ReasonCode.EXACT_MATCH,
            "exact match should not downgrade");

        Resolution down = CodexEffortResolver.resolve(EffortLevel.XHIGH, gpt5);
        check(down.downgraded() && down.effective() == EffortLevel.HIGH
            && down.preferred() == EffortLevel.XHIGH && down.reasonCode() == ReasonCode.DOWNGRADED_NEAREST_LOWER,
            "xhigh downgrades to nearest lower high");

        Resolution noLower = CodexEffortResolver.resolve(EffortLevel.NONE, gpt5);
        check(noLower.downgraded() && noLower.effective() == EffortLevel.MEDIUM
            && noLower.reasonCode() == ReasonCode.FALLBACK_MODEL_DEFAULT,
            "none with no lower supported falls back to model default");

        ModelCapability highOnly = new ModelCapability(
            "o-high", "O High",
            List.of(EffortLevel.MEDIUM, EffortLevel.HIGH),
            EffortLevel.LOW, false, 128_000
        );
        Resolution lowest = CodexEffortResolver.resolve(EffortLevel.MINIMAL, highOnly);
        check(lowest.downgraded() && lowest.effective() == EffortLevel.MEDIUM
            && lowest.reasonCode() == ReasonCode.FALLBACK_LOWEST_SUPPORTED,
            "falls back to lowest supported when default is unsupported");

        ModelCapability emptyCaps = new ModelCapability("lite", "Lite", List.of(), EffortLevel.LOW, false, 64_000);
        Resolution emptyRes = CodexEffortResolver.resolve(EffortLevel.HIGH, emptyCaps);
        check(emptyRes.downgraded() && emptyRes.effective() == EffortLevel.LOW
            && emptyRes.reasonCode() == ReasonCode.FALLBACK_MODEL_DEFAULT,
            "empty supported list falls back to default");

        Resolution unspec = CodexEffortResolver.resolve((EffortLevel) null, gpt5);
        check(!unspec.downgraded() && unspec.effective() == EffortLevel.MEDIUM
            && unspec.reasonCode() == ReasonCode.UNSPECIFIED_PREFERRED,
            "null preferred resolves to model default");

        Map<String, Object> rawModel = MiniJson.asObj(MiniJson.parse(
            "{\"slug\":\"codex-mini\",\"displayName\":\"Codex Mini\",\"supportedEfforts\":[\"minimal\",\"low\"],"
                + "\"defaultEffort\":\"low\",\"supportsVerbosity\":true,\"contextWindowTokens\":200000}"
        ));
        ModelCapability parsed = ModelCapability.fromJson(rawModel);
        check("codex-mini".equals(parsed.slug()) && parsed.supportedEfforts().size() == 2
            && parsed.defaultEffort() == EffortLevel.LOW && parsed.contextWindowTokens() == 200_000,
            "ModelCapability.fromJson parses fields");

        Resolution catRes = CodexEffortResolver.resolveFromCatalog("high", "CODEX-MINI", List.of(gpt5, parsed));
        check(catRes.downgraded() && catRes.effective() == EffortLevel.LOW,
            "resolveFromCatalog matches case-insensitively and downgrades");
    }

    private static void testSessionGuard() {
        SessionMeta codex = new SessionMeta("s1", EngineKind.CODEX, "thr_123", false, "");
        SessionMeta agy = new SessionMeta("s2", EngineKind.AGY, "", false, "");
        SessionMeta readOnlyCodex = new SessionMeta("s3", EngineKind.CODEX, "thr_ro", true, "legacy_1");
        SessionMeta missingTid = new SessionMeta("s4", EngineKind.CODEX, "  ", false, "");

        GuardVerdict rollback = CodexSessionGuard.checkDispatch(codex, "thread/rollback");
        check(!rollback.allowed() && rollback.reason() == BlockReason.DEPRECATED_ROLLBACK_METHOD,
            "deprecated thread/rollback is strictly forbidden");

        GuardVerdict crossEngine = CodexSessionGuard.checkDispatch(agy, "thread/resume");
        check(!crossEngine.allowed() && crossEngine.reason() == BlockReason.ENGINE_MISMATCH,
            "AGY session cannot invoke Codex thread/resume");

        GuardVerdict roBlocked = CodexSessionGuard.checkDispatch(readOnlyCodex, "turn/start");
        check(!roBlocked.allowed() && roBlocked.reason() == BlockReason.READ_ONLY_SESSION,
            "read-only Codex session cannot invoke turn/start");

        GuardVerdict noTid = CodexSessionGuard.checkDispatch(missingTid, "thread/fork");
        check(!noTid.allowed() && noTid.reason() == BlockReason.MISSING_THREAD_ID,
            "missing codexThreadId blocked");

        GuardVerdict okResume = CodexSessionGuard.checkDispatch(codex, "thread/resume");
        check(okResume.allowed() && "thr_123".equals(okResume.threadId()),
            "valid Codex session allowed");

        GuardVerdict badTurn = CodexSessionGuard.checkRevert(codex, "turn 1\n");
        check(!badTurn.allowed() && badTurn.reason() == BlockReason.INVALID_BEFORE_TURN_ID,
            "whitespace/newline in beforeTurnId rejected");

        RevertRequest revert = CodexSessionGuard.buildRevertRequest(codex, "turn_007");
        check("thread/revert".equals(revert.method())
            && "thr_123".equals(revert.toParamsMap().get("threadId"))
            && "turn_007".equals(revert.toParamsMap().get("beforeTurnId")),
            "buildRevertRequest uses thread/revert + beforeTurnId");

        check(!CodexSessionGuard.checkResumeInEngine(agy, EngineKind.CODEX).allowed(),
            "cross-engine resume AGY->CODEX blocked");
        check(CodexSessionGuard.checkResumeInEngine(agy, EngineKind.AGY).allowed(),
            "same-engine resume AGY->AGY allowed");

        check(!CodexSessionGuard.isApprovalExpiredByRestart(42L, 42L), "same epoch active");
        check(CodexSessionGuard.isApprovalExpiredByRestart(42L, 43L), "changed epoch expired");
        check(CodexSessionGuard.isApprovalExpiredByRestart(0L, 42L), "zero epoch treated expired");
        GuardVerdict expVerdict = CodexSessionGuard.checkApprovalEpoch(10L, 11L);
        check(!expVerdict.allowed() && expVerdict.reason() == BlockReason.APPROVAL_EXPIRED_BY_RESTART,
            "checkApprovalEpoch reports restart expiration");
    }

    private static void testUsageFormatters() {
        check("0m".equals(UsageFormatters.formatWindowDuration(0)), "0m");
        check("45m".equals(UsageFormatters.formatWindowDuration(45)), "45m");
        check("5h".equals(UsageFormatters.formatWindowDuration(300)), "5h");
        check("24h".equals(UsageFormatters.formatWindowDuration(1440)), "24h");
        check("7d".equals(UsageFormatters.formatWindowDuration(10080)), "7d");
        check("1d 1h".equals(UsageFormatters.formatWindowDuration(1500)), "1d 1h");
        check("1h 30m".equals(UsageFormatters.formatWindowDuration(90)), "1h 30m");

        RateLimitWindow win = RateLimitWindow.fromJson(
            MiniJson.asObj(MiniJson.parse("{\"windowDurationMins\":300,\"usedPercent\":72,\"resetsAt\":2000}")),
            true
        );
        check("5h".equals(win.durationLabel()) && win.usedPercent() == 72 && win.remainingPercent() == 28 && win.binding(),
            "RateLimitWindow keeps remaining = 100 - used");
        check("0m".equals(UsageFormatters.formatResetCountdown(1000L, 1200L)), "past reset is 0m");
        check("<1m".equals(UsageFormatters.formatResetCountdown(1030L, 1000L)), "sub-minute reset");
        check("3h 15m".equals(UsageFormatters.formatResetCountdown(1000L + 11700L, 1000L)), "3h 15m reset");
        check("2d 4h".equals(UsageFormatters.formatResetCountdown(1000L + 187200L, 1000L)), "2d 4h reset");

        check("--".equals(UsageFormatters.formatCredits(CreditsSnapshot.NONE)), "no credits");
        check("∞".equals(UsageFormatters.formatCredits(new CreditsSnapshot(true, true, ""))), "unlimited credits");
        CreditsSnapshot parsedCred = CreditsSnapshot.fromJson(
            MiniJson.asObj(MiniJson.parse("{\"hasCredits\":true,\"unlimited\":false,\"balance\":42.5}"))
        );
        check("42.50".equals(UsageFormatters.formatCredits(parsedCred)), "numeric credits balance");

        ContextPressure pOk = UsageFormatters.evaluateContextPressure(50_000, 100_000);
        ContextPressure pAdv = UsageFormatters.evaluateContextPressure(72_000, 100_000);
        ContextPressure pWarn = UsageFormatters.evaluateContextPressure(80_000, 100_000);
        ContextPressure pCrit = UsageFormatters.evaluateContextPressure(95_000, 100_000);
        check(pOk.tier() == CompactAlertTier.OK && !pOk.shouldPromptCompact(), "50% OK");
        check(pAdv.tier() == CompactAlertTier.ADVISORY && !pAdv.shouldPromptCompact(), "72% ADVISORY");
        check(pWarn.tier() == CompactAlertTier.WARN && pWarn.shouldPromptCompact(), "80% WARN prompts compact");
        check(pCrit.tier() == CompactAlertTier.CRITICAL && pCrit.shouldPromptCompact(), "95% CRITICAL prompts compact");
        check(!UsageFormatters.shouldPromptCompact(1000, 0), "zero contextWindow safe");
        check("12.4k".equals(UsageFormatters.formatCompactTokens(12_400L))
            && "1M".equals(UsageFormatters.formatCompactTokens(1_000_000L)),
            "formatCompactTokens");
    }

    private static void testSecretScrubberAll8AndReDos() {
        String pem = "-----BEGIN RSA PRIVATE KEY-----\nMIIEpAIBAAKCAQEA1234567890abcdef\n-----END RSA PRIVATE KEY-----";
        String jwt = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkNvZGV4In0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c";
        String blob = String.join("\n",
            "Authorization: Bearer abcdef1234567890_token",
            "Proxy-Authorization: Basic dXNlcjpzZWNyZXRwYXNz",
            "OPENAI=sk-proj-AbCdEfGhIjKlMnOpQrStUvWxYz0123456789",
            "GH1=ghp_0123456789abcdefghijklmnopqrstuvwxyz",
            "GH2=github_pat_11ABCDEFG0123456789_abcdef0123456789",
            "AWS=AKIAIOSFODNN7EXAMPLE",
            "JWT=" + jwt,
            "PROXY=https://alice:topSecret99@proxy.internal:8080/v1",
            pem
        );

        ScrubResult res = SecretScrubber.scrubWithReport(blob);
        check(res.redacted() && res.replacements() >= 9, "all 8 secret categories redacted");
        check(res.matchedCategories().size() == 8, "all 8 Category enum values matched");
        check(res.matchedCategories().contains(Category.BEARER)
            && res.matchedCategories().contains(Category.BASIC)
            && res.matchedCategories().contains(Category.OPENAI_KEY)
            && res.matchedCategories().contains(Category.GITHUB_TOKEN)
            && res.matchedCategories().contains(Category.AWS_KEY)
            && res.matchedCategories().contains(Category.JWT)
            && res.matchedCategories().contains(Category.PEM_PRIVATE_KEY)
            && res.matchedCategories().contains(Category.URL_USERINFO),
            "every one of the 8 categories present");
        String out = res.scrubbed();
        check(!out.contains("abcdef1234567890_token")
            && !out.contains("dXNlcjpzZWNyZXRwYXNz")
            && !out.contains("sk-proj-")
            && !out.contains("ghp_0123")
            && !out.contains("github_pat_")
            && !out.contains("AKIAIOSFODNN7EXAMPLE")
            && !out.contains("eyJhbGci")
            && !out.contains("topSecret99")
            && !out.contains("MIIEpAIBAAKCAQEA"),
            "no raw secret survives scrubbing");
        check(out.contains("https://[REDACTED:URL_AUTH]@proxy.internal:8080/v1"),
            "URL host/path preserved while userinfo redacted");

        String clean = "Normal build log: compiling 12 files in 340ms with zero errors.";
        check(!SecretScrubber.containsSecret(clean) && clean.equals(SecretScrubber.scrub(clean)),
            "benign text unchanged");

        // ReDoS adversarial timing check (100KB non-matching pathological payloads)
        String bigA = "a".repeat(100_000);
        String hostile = "Bearer " + "!".repeat(20_000) + "\nhttps://" + bigA
            + "\neyJ" + bigA + "\n-----BEGIN PRIVATE KEY-----\n" + bigA;
        long t0 = System.nanoTime();
        String scrubbedHostile = SecretScrubber.scrub(hostile);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        check(elapsedMs < 1500L && scrubbedHostile.contains(SecretScrubber.REDACTED_PEM),
            "ReDoS adversarial 100KB payload finishes in linear time (" + elapsedMs + "ms)");
    }

    private static void testLoginAndApprovalModels() {
        long t0 = 10_000L;
        DeviceCodeState issued = DeviceCodeState.issued(
            "da_1", "ABCD-1234", "https://auth.openai.com/device",
            "https://auth.openai.com/device?user_code=ABCD-1234", 300L, 5, t0
        );
        check(issued.phase() == DeviceCodePhase.SHOWING_CODE && issued.hasActiveCode(), "issued phase");
        check(issued.remainingSeconds(t0) == 300L && issued.remainingSeconds(t0 + 125_000L) == 175L,
            "monotonic remainingSeconds calculation");
        check("https://auth.openai.com/device?user_code=ABCD-1234".equals(issued.preferredLaunchUri()),
            "preferredLaunchUri picks verificationUriComplete");

        DeviceCodeState polling = issued.startPolling(t0 + 1_000L);
        DeviceCodeState slowed = polling.onPollPending(t0 + 6_000L, true, true);
        check(slowed.phase() == DeviceCodePhase.POLLING && slowed.intervalSec() == 10
            && slowed.networkDegraded() && "ABCD-1234".equals(slowed.userCode()),
            "slow_down bumps interval and degraded keeps userCode");

        DeviceCodeState paused = slowed.onBackgroundPause();
        check(paused.phase() == DeviceCodePhase.PAUSED_BACKGROUND && paused.hasActiveCode(),
            "background pause retains code");
        // Simulate 200s screen-off sleep -> resume still alive with 100s left
        DeviceCodeState resumedAlive = paused.onForegroundResume(t0 + 200_000L);
        check(resumedAlive.phase() == DeviceCodePhase.POLLING && resumedAlive.remainingSeconds(t0 + 200_000L) == 100L,
            "foreground resume recomputes from monotonic deadline");
        // Simulate sleep past 300s deadline -> immediate EXPIRED
        DeviceCodeState resumedExpired = paused.onForegroundResume(t0 + 305_000L);
        check(resumedExpired.phase() == DeviceCodePhase.EXPIRED && resumedExpired.remainingSeconds(t0 + 305_000L) == 0L,
            "foreground resume past deadline expires immediately");

        DeviceCodeState ok = resumedAlive.onSucceeded("dev@example.com");
        check(ok.phase() == DeviceCodePhase.SUCCEEDED && !ok.hasActiveCode() && "dev@example.com".equals(ok.accountLabel()),
            "succeeded clears code and records account");

        // Approval / Elicitation card (#66955 missing diff + #42622 restart expiration + humanCheckpoint)
        FileDiffPreview missingDiff = FileDiffPreview.missingFallback("/workspace/app", true, true, true, "snap_1");
        ElicitationField tokenField = new ElicitationField("api_token", "API Token", FieldType.TEXT, true, false, List.of(), "");
        ElicitationField noteField = new ElicitationField("note", "Note", FieldType.TEXT, false, false, List.of(), "");
        ApprovalElicitationCard card = new ApprovalElicitationCard(
            "req_9", 7L, ApprovalLifecycle.PENDING, "Write files", "", "", "/workspace",
            true, List.of(), missingDiff, List.of(tokenField, noteField)
        );
        check(!missingDiff.available() && missingDiff.outsideWorkspace() && missingDiff.sensitivePath(),
            "#66955 missing diff fallback flags");
        check(card.containsSensitiveField(), "api_token auto-detected as sensitive field");
        check(!card.canApproveForSession(7L), "humanCheckpoint forbids approve-for-session");
        check(!card.isExpiredByRestart(7L) && card.isExpiredByRestart(8L), "#42622 epoch mismatch expires card");
        check(card.findMissingRequiredLabels(Map.of()).equals(List.of("API Token")), "missing required detected");
        check(card.findMissingRequiredLabels(Map.of("api_token", "val")).isEmpty(), "filled required passes");
    }
}
