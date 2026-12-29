package ha.chi.neo;

import ha.chi.neo.ui.model.CodexEffortResolver;
import ha.chi.neo.ui.model.CodexLoginModels;
import ha.chi.neo.ui.model.CodexLoginModels.DeviceCodePhase;
import ha.chi.neo.ui.model.CodexLoginModels.DeviceCodeState;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.ComposerQuotaCodec;
import ha.chi.neo.ui.model.ContextUsageState;
import ha.chi.neo.ui.model.ProjectModels;
import ha.chi.neo.ui.model.SettingsDeviceLabels;
import ha.chi.neo.ui.model.SettingsGeneralModels;
import ha.chi.neo.ui.model.SettingsProviderModels.AutoCompactMath;
import ha.chi.neo.ui.model.SettingsProviderModels.ExtraModel;
import ha.chi.neo.ui.model.SettingsProviderModels.ProviderEntry;
import ha.chi.neo.ui.net.NativeExtClient;
import ha.chi.neo.ui.net.SettingsLoginClient;
import ha.chi.neo.ui.net.SettingsProviderClient.ModelOption;
import ha.chi.neo.ui.net.SettingsProviderClient.ModelsCatalog;
import ha.chi.neo.ui.settings.CodexQuotaCardHelper;
import ha.chi.neo.ui.theme.NativeTheme;

import java.lang.reflect.Method;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Tier-2 Wave 4D 回归测试（M-22 + ComposerPlusSheet 文案统一 + 品牌去串味 + Codex 文档/构建资产）。
 */
public final class CodexUiAndBrandRegressionTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static Path repoRoot() {
        String prop = System.getProperty("repo.root");
        return prop != null && !prop.isBlank() ? Paths.get(prop) : Paths.get("").toAbsolutePath();
    }

    private static String readRepoFile(String rel) throws Exception {
        return Files.readString(repoRoot().resolve(rel), StandardCharsets.UTF_8);
    }

    private static void assertNoBrandBleed(String text, String label) {
        String low = text.toLowerCase(Locale.ROOT);
        check(!low.contains("hachineo"), label + " must not mention HachiNeo");
        check(!low.contains("antigravity"), label + " must not mention Antigravity");
        check(!low.contains("claude.md"), label + " must not mention CLAUDE.md");
        check(!low.contains("hachimia"), label + " must not mention hachimia");
    }

    public static void main(String[] args) throws Exception {
        testEffortResolverAndModelPatch();
        testOAuthCountdownClearKeyAndBaseUrl();
        testRateLimitsAndQuotaCodec();
        testProjectAndDeviceLabelsAndGeneralAccent();
        testNotifyQuestionTools();
        testCodexBuildScriptLabel();
        testUiSourceContracts();
        testAudit4RelayHardeningAndLoopbackAlignment();
        testFix4ContextWindowAndAutoCompactLinkage();
        testAndroidAuditP1P2Fixes();
        System.out.println("PASS CodexUiAndBrandRegressionTest (" + passed + " assertions)");
    }

    private static void testEffortResolverAndModelPatch() {
        List<String> full = List.of("low", "medium", "high", "xhigh");
        List<String> miniEff = CodexEffortResolver.supportedEffortsForModel("gpt-5.1-codex-mini", full);
        check(miniEff.equals(List.of("low", "medium", "high")), "codex-mini strips unsupported xhigh");
        List<String> gpt54Eff = CodexEffortResolver.supportedEffortsForModel("gpt-5.4", full);
        check(gpt54Eff.equals(full), "gpt-5.4 preserves xhigh");
        List<String> emptyCatEff = CodexEffortResolver.supportedEffortsForModel("gpt-5.1-codex-mini", List.of());
        check(emptyCatEff.equals(List.of("low", "medium", "high")), "empty catalog falls back to model supported levels");

        ModelOption mini = new ModelOption("gpt-5.1-codex-mini", "GPT-5.1 Codex Mini", 200000, 16000, List.of(), true, List.of(), "medium");
        ModelOption custom = new ModelOption("custom-fast", "Custom Fast", 128000, 8000, List.of(), true, List.of("low", "medium"), "medium");
        ModelOption pro = new ModelOption("gpt-5.4", "GPT-5.4", 400000, 32000, List.of("image"), true, full, "high");
        ModelsCatalog cat = new ModelsCatalog(
            "codex-chatgpt", "codex-chatgpt", "codex-chatgpt", "gpt-5.4", "gpt-5.4",
            true, "high", "medium", full, 400000, 32000, 0, 0, 0, true, List.of(pro, mini, custom), List.of()
        );

        check(CodexQuotaCardHelper.resolveSupportedEfforts(true, cat, "gpt-5.1-codex-mini")
            .equals(List.of("low", "medium", "high")), "resolveSupportedEfforts narrows mini via resolver");
        check(CodexQuotaCardHelper.resolveSupportedEfforts(true, cat, "custom-fast")
            .equals(List.of("low", "medium")), "resolveSupportedEfforts honors per-model effortLevels");
        check(CodexQuotaCardHelper.resolveSupportedEfforts(false, cat, "gpt-5.1-codex-mini")
            .equals(full), "resolveSupportedEfforts keeps catalog untouched for AGY");

        List<String> toasts = new ArrayList<>();
        Map<String, Object> downgraded = CodexQuotaCardHelper.buildModelPickPatch(true, cat, "gpt-5.1-codex-mini", "xhigh", toasts::add);
        check("gpt-5.1-codex-mini".equals(downgraded.get("model")), "patch contains picked model");
        check("high".equals(downgraded.get("effort")), "xhigh downgrades to high for codex-mini");
        check(toasts.size() == 1 && toasts.get(0).contains("xhigh") && toasts.get(0).contains("high"), "downgrade emits toast");

        toasts.clear();
        Map<String, Object> kept = CodexQuotaCardHelper.buildModelPickPatch(true, cat, "gpt-5.4", "xhigh", toasts::add);
        check(!kept.containsKey("effort") && toasts.isEmpty(), "supported effort does not rewrite or toast");

        Map<String, Object> agyPatch = CodexQuotaCardHelper.buildModelPickPatch(false, cat, "gpt-5.1-codex-mini", "xhigh", toasts::add);
        check(!agyPatch.containsKey("effort"), "AGY buildModelPickPatch never downgrades effort");
    }

    private static void testOAuthCountdownClearKeyAndBaseUrl() {
        DeviceCodeState browserOauth = DeviceCodeState.issued(
            "login_browser_1", "", "https://auth.openai.com/authorize?state=1", "", 300L, 5, 1_000L
        );
        check(browserOauth.phase() == DeviceCodePhase.SHOWING_CODE, "browser OAuth enters SHOWING_CODE");
        check(browserOauth.isAwaitingVerification(), "browser OAuth with empty userCode is awaiting verification");
        check(browserOauth.hasActiveCode(), "hasActiveCode delegates to isAwaitingVerification for browser OAuth");
        check(browserOauth.remainingSeconds(101_000L) == 200L, "browser OAuth countdown ticks accurately");

        DeviceCodeState expired = browserOauth.onForegroundResume(400_000L);
        check(expired.phase() == DeviceCodePhase.EXPIRED, "browser OAuth expires on foreground resume after deadline");
        check(!expired.isAwaitingVerification(), "expired browser OAuth is no longer awaiting verification");
        check(!DeviceCodeState.idle().isAwaitingVerification(), "idle state is not awaiting verification");

        Map<String, Object> clearUrlPayload = SettingsLoginClient.buildProviderSavePayload("codex-custom", "", "", "responses");
        check(clearUrlPayload.containsKey("baseUrl") && "".equals(clearUrlPayload.get("baseUrl")),
            "explicit empty baseUrl is preserved in JSON payload");
        Map<String, Object> trimUrlPayload = SettingsLoginClient.buildProviderSavePayload("codex-custom", "https://relay.example.com///", "sk-1", "chat");
        check("https://relay.example.com".equals(trimUrlPayload.get("baseUrl")), "non-empty baseUrl trims trailing slashes");
        check("chat_completions".equals(trimUrlPayload.get("wireApi")), "wireApi normalized");
        Map<String, Object> omitUrlPayload = SettingsLoginClient.buildProviderSavePayload("codex-custom", null, "", "responses");
        check(!omitUrlPayload.containsKey("baseUrl"), "null baseUrl omitted");

        Map<String, Object> clearKey = SettingsLoginClient.buildClearKeyPayload("codex-openai");
        check("codex-openai".equals(clearKey.get("id")) && Boolean.TRUE.equals(clearKey.get("clearKey")),
            "buildClearKeyPayload sends id + clearKey=true");

        check(CodexQuotaCardHelper.needsEmptyModelsHint("codex-custom"), "codex-custom needs empty models hint");
        check(CodexQuotaCardHelper.needsEmptyModelsHint("codex-openai"), "codex-openai needs empty models hint");
        check(CodexQuotaCardHelper.needsEmptyModelsHint("openai"), "openai needs empty models hint");
        check(!CodexQuotaCardHelper.needsEmptyModelsHint("codex-chatgpt"), "codex-chatgpt does not need empty models hint");
        check(!CodexQuotaCardHelper.needsEmptyModelsHint("antigravity"), "antigravity does not need empty models hint");
    }

    private static void testRateLimitsAndQuotaCodec() {
        String codexStatusJson = """
            {
              "ok": true,
              "loggedIn": true,
              "account": "dev@example.com",
              "limits": {
                "updatedAt": 1765800000000,
                "rateLimits": {
                  "planType": "plus",
                  "primary": { "usedPercent": 32, "durationLabel": "5h", "resetsAt": 1765818000 },
                  "secondary": { "usedPercent": 18, "durationLabel": "7d", "resetsAt": 1766400000 }
                }
              }
            }
            """;
        CodexQuotaCardHelper.RateLimitsSnapshot snap = CodexQuotaCardHelper.parseRateLimits(codexStatusJson);
        check(snap.hasWindows() && snap.windows().size() == 2, "parseRateLimits extracts primary and secondary windows");
        check("plus".equals(snap.planType()), "parseRateLimits reads planType");
        check("5 小时".equals(snap.windows().get(0).label()) && snap.windows().get(0).window().used() == 32.0,
            "primary window label and used parsed");
        check("每周".equals(snap.windows().get(1).label()) && snap.windows().get(1).window().used() == 18.0,
            "secondary window label and used parsed");

        ComposerModels.QuotaBrief qCodex = ComposerQuotaCodec.parseLoginQuota(
            "{\"loggedIn\":true,\"limits\":{\"rateLimits\":{\"primary\":{\"usedPercent\":40,\"durationLabel\":\"5h\"},\"secondary\":{\"usedPercent\":15,\"durationLabel\":\"7d\"}}}}",
            "gpt-5.4", true
        );
        check("ChatGPT 账户登录 (Codex)".equals(qCodex.accountLabel()), "Codex fallback account label has zero Antigravity bleed");
        check(qCodex.fiveHourPct() == 40.0 && qCodex.sevenDayPct() == 15.0,
            "ComposerQuotaCodec parses Codex nested rateLimits");

        ComposerModels.QuotaBrief qAgy = ComposerQuotaCodec.parseLoginQuota(
            "{\"loggedIn\":true,\"limits\":{\"fiveHour\":{\"used\":20}}}", "gemini-3", false
        );
        check("Google Antigravity 订阅登录".equals(qAgy.accountLabel()), "AGY fallback account label remains unchanged");
    }

    private static void testProjectAndDeviceLabelsAndGeneralAccent() {
        ProjectModels.ProjectInstr codexInstr = ProjectModels.parseProjectInstr("{\"text\":\"# Rules\",\"exists\":true}", "/work/demo", true);
        check("/work/demo/AGENTS.md".equals(codexInstr.path()), "Codex empty instr path falls back to AGENTS.md");
        ProjectModels.ProjectInstr agyInstr = ProjectModels.parseProjectInstr("{\"text\":\"# Rules\",\"exists\":true}", "/work/demo", false);
        check("/work/demo/GEMINI.md".equals(agyInstr.path()), "AGY empty instr path falls back to GEMINI.md");

        String detailJson = "{\"project\":{\"id\":\"p1\",\"name\":\"Demo\",\"path\":\"/work/demo\"},\"files\":[{\"name\":\".codex\",\"dir\":true},{\"name\":\"AGENTS.md\",\"dir\":false}]}";
        ProjectModels.ProjectDetail codexDet = ProjectModels.parseProjectDetail(detailJson, true);
        check(codexDet.hasMcpFile(true) && "/work/demo/.codex/config.toml".equals(codexDet.mcpFile()),
            "Codex ProjectDetail resolves .codex/config.toml");
        ProjectModels.ProjectDetail agyDet = ProjectModels.parseProjectDetail(detailJson, false);
        check(!agyDet.hasMcpFile(false) && "/work/demo/.mcp.json".equals(agyDet.mcpFile()),
            "AGY ProjectDetail keeps .mcp.json");

        check("Codex".equals(SettingsDeviceLabels.privCallerLabelZh("codex", true)), "codex priv caller maps to Codex");
        check("codex".equals(PrivIo.resolveCaller("\0CCAPP_RUN=1\0CCAPP_ENGINE=codex\0", "", false)),
            "Audit2 P1-2: PrivIo attributes CCAPP_ENGINE=codex run to codex");
        check("codex".equals(PrivIo.resolveCaller("\0CCAPP_RUN=1\0", "", true)),
            "Audit2 P1-2: PrivIo attributes codex engine fallback run to codex");
        check("agy".equals(PrivIo.resolveCaller("\0CCAPP_RUN=1\0", "", false)),
            "Audit2 P1-2: PrivIo keeps AGY attribution when not codex");
        check("cc-mem".equals(PrivIo.resolveCaller("\0CCAPP_RUN=1\0CCAPP_ENGINE=codex\0", "node cc-mem", true)),
            "Audit2 P1-2: cc-mem parent takes priority");
        check("terminal".equals(PrivIo.resolveCaller("\0CCAPP_TERMINAL=1\0", "", true)),
            "Audit2 P1-2: terminal attribution preserved");
        check("gateway".equals(PrivIo.resolveCaller("\0CCAPP_PORT=9894\0", "", true)),
            "Audit2 P1-2: gateway attribution preserved");
        check("Codnexture".equals(SettingsDeviceLabels.privCallerLabelZh("gateway", true)), "Codex gateway caller maps to Codnexture");
        check("HachiNeo".equals(SettingsDeviceLabels.privCallerLabelZh("gateway", false)), "AGY gateway caller keeps HachiNeo");
        String freezeCodex = SettingsDeviceLabels.bgFreezeGuideText("vivo", true);
        check(freezeCodex.contains("Codnexture") && !freezeCodex.contains("HachiNeo"), "Codex vivo freeze guide uses Codnexture");
        String freezeDefault = SettingsDeviceLabels.bgFreezeGuideText("default", true);
        check(freezeDefault.contains("Codnexture") && !freezeDefault.contains("HachiNeo"), "Codex default freeze guide uses Codnexture");

        check(!"AGY 蓝".equals(SettingsGeneralModels.ACCENT_PRESETS.get(0).label()), "static ACCENT_PRESETS removes hardcoded AGY 蓝");
        check("蓝".equals(SettingsGeneralModels.accentPresets(true).get(0).label()), "Codex accent preset uses 蓝");
        check("AGY 蓝".equals(SettingsGeneralModels.accentPresets(false).get(0).label()), "AGY accent preset keeps AGY 蓝");
    }

    private static void testNotifyQuestionTools() {
        check(Notify.isQuestionTool("item/tool/requestUserInput"), "Codex item/tool/requestUserInput recognized");
        check(Notify.isQuestionTool("mcpServer/elicitation/request"), "Codex mcpServer/elicitation/request recognized");
        check(Notify.isQuestionTool("AskUserQuestion"), "AskUserQuestion still recognized");
        check(Notify.isQuestionTool("ask_question"), "ask_question still recognized");
        check(!Notify.isQuestionTool("bash"), "bash is not a question tool");
    }

    private static void testCodexBuildScriptLabel() throws Exception {
        String buildSh = readRepoFile("scripts/build.sh");
        check(buildSh.contains("/android:label=\"HachiNeo\"/g"), "build.sh replaces all android:label=\"HachiNeo\" occurrences (/g)");
    }

    private static void testUiSourceContracts() throws Exception {
        String plus = readRepoFile("android/java/ha/chi/neo/ui/composer/ComposerPlusSheet.java");
        check(plus.contains("模型与推理力度"), "ComposerPlusSheet uses 模型与推理力度 under Codex");
        for (String cmd : new String[] { "/plan", "/compact", "/diff", "/review", "/undo", "/status" }) {
            check(plus.contains(cmd), "ComposerPlusSheet exposes Codex slash command " + cmd);
        }

        String ext = readRepoFile("android/java/ha/chi/neo/ui/pages/ExtPageView.java");
        check(ext.contains("~/.codex/skills") && ext.contains("~/.agents/skills"),
            "ExtPageView guidance aligns ~/.codex/skills and ~/.agents/skills");
        check(ext.contains("~/.gemini/config/skills") && !ext.contains("~/.claude/skills"),
            "ExtPageView AGY empty copy points to ~/.gemini/config/skills, not legacy ~/.claude/skills");
        check(ext.contains("loadIo") && ext.contains("actionIo") && ext.contains("pageWrap.getPaddingTop()"),
            "ExtPageView splits loadIo/actionIo and includes pageWrap top padding on anchor scroll");
        String cmds = readRepoFile("android/java/ha/chi/neo/ui/pages/ExtMcpCmdsSection.java");
        check(cmds.contains(".codex/commands") && cmds.contains("正在读取 MCP 配置…"),
            "ExtMcpCmdsSection shows .codex/commands and accurate Codex MCP loading text");
        String mcpHelper = readRepoFile("android/java/ha/chi/neo/ui/pages/ExtMcpCmdsHelper.java");
        check(!mcpHelper.contains("\"sse\"") && mcpHelper.contains("已配置（下轮对话连接）"),
            "ExtMcpCmdsHelper drops unsupported sse option and distinguishes configured unverified MCP");
        String capsSec = readRepoFile("android/java/ha/chi/neo/ui/pages/ExtCapabilitiesSection.java");
        check(capsSec.contains("权限设置") && !capsSec.contains("编辑规则") && capsSec.contains("内置子代理"),
            "ExtCapabilitiesSection renames button to 权限设置 and clarifies built-in subagents");
        String extHelper = readRepoFile("android/java/ha/chi/neo/ui/pages/ExtPageHelper.java");
        check(!extHelper.contains("Claude 看不到它"),
            "ExtPageHelper.offTip removes stale Claude brand leak");
        String compViews = readRepoFile("android/java/ha/chi/neo/ui/pages/ExtModulesCompViews.java");
        check(compViews.contains("instReady = \"ok\".equals(st) || \"update\".equals(st)"),
            "ExtModulesCompViews keeps gh auth card and installed size visible in update state");
        String wsCtrl = readRepoFile("android/java/ha/chi/neo/ui/shell/NativeWorkspaceController.java");
        check(wsCtrl.contains("apiPath.startsWith(\"/api/commands\")") && wsCtrl.contains("composer.invalidateSlashCache()")
            && wsCtrl.contains("openCenterPage.accept(\"ext\", \"ucmd\")"),
            "NativeWorkspaceController invalidates slash cache on /api/commands and opens ext/ucmd");
        String compCtrl = readRepoFile("android/java/ha/chi/neo/ui/composer/ComposerCompletionController.java");
        check(compCtrl.contains("callbacks.onOpenExtensionsCommands()"),
            "ComposerCompletionController routes manage commands to onOpenExtensionsCommands");
        String relay = readRepoFile("android/java/ha/chi/neo/ui/settings/CodexRelayCard.java");
        check(relay.contains("clearApiKey") && relay.contains("清除 Key"), "CodexRelayCard wires Clear Key");
        String sw = readRepoFile("android/java/ha/chi/neo/ui/settings/ProviderEngineSwitchHelper.java");
        check(sw.contains("showLogoutConfirm") && sw.contains("退出失败：{0}"),
            "ProviderEngineSwitchHelper confirms logout and preserves state on failure");
    }

    private static ProviderEntry makeProvider(String id, boolean custom, String baseUrl, boolean hasKey) {
        return new ProviderEntry(
            id, id, id, "codex", custom, false, false, baseUrl, "", "bearer",
            custom ? "codex-relay" : "openai", "responses", "", "", false, 0, 0,
            List.of(), "", "", "", hasKey, "", false, false, false
        );
    }

    private static void testAudit4RelayHardeningAndLoopbackAlignment() throws Exception {
        // 1) SettingsLoginClient.isLoopbackHost 与 CodexRelayCard.isUnsavedLoopback 严格对齐
        check(SettingsLoginClient.isLoopbackHost("127.0.0.1")
            && SettingsLoginClient.isLoopbackHost("localhost")
            && SettingsLoginClient.isLoopbackHost("LOCALHOST")
            && SettingsLoginClient.isLoopbackHost("::1")
            && SettingsLoginClient.isLoopbackHost("[::1]"),
            "isLoopbackHost accepts exact loopback hosts");
        check(!SettingsLoginClient.isLoopbackHost("127.0.0.2")
            && !SettingsLoginClient.isLoopbackHost("127.0.1.1")
            && !SettingsLoginClient.isLoopbackHost("relay.example.com")
            && !SettingsLoginClient.isLoopbackHost(""),
            "isLoopbackHost rejects 127.0.0.2 and non-loopback hosts");

        Class<?> relayCardCls = Class.forName("ha.chi.neo.ui.settings.CodexRelayCard");
        Method mUnsaved = relayCardCls.getDeclaredMethod("isUnsavedLoopback", String.class, String.class);
        mUnsaved.setAccessible(true);
        check(Boolean.TRUE.equals(mUnsaved.invoke(null, "http://127.0.0.1:8080/v1", "")),
            "isUnsavedLoopback detects unsaved 127.0.0.1");
        check(Boolean.FALSE.equals(mUnsaved.invoke(null, "http://127.0.0.2:8080/v1", "")),
            "Audit4 P2-4: isUnsavedLoopback aligns with SettingsLoginClient and rejects 127.0.0.2");
        check(Boolean.FALSE.equals(mUnsaved.invoke(null, "http://127.0.0.1:8080/v1", "http://127.0.0.1:8080/v1/")),
            "isUnsavedLoopback returns false when already saved");

        // 2) precheckMissingKeyError 在首次保存与更换域名时提示中文错误，官方预设不覆写 baseUrl
        ProviderEntry customUnsaved = makeProvider("codex-custom", true, "https://a.example.com/v1", false);
        ProviderEntry customSaved = makeProvider("codex-custom", true, "https://a.example.com/v1", true);
        ProviderEntry fixedPreset = makeProvider("codex-openai", false, "https://api.openai.com/v1", false);

        Method mPrecheck = relayCardCls.getDeclaredMethod("precheckMissingKeyError", ProviderEntry.class, String.class, String.class);
        mPrecheck.setAccessible(true);
        check("先把 API Key 粘进来再保存".equals(mPrecheck.invoke(null, customUnsaved, "https://a.example.com/v1", "")),
            "precheck catches empty API key on initial save");
        check("更换接口地址域名时，需重新填写 API Key".equals(mPrecheck.invoke(null, customSaved, "https://b.example.com/v1", "")),
            "precheck catches empty API key when baseUrl origin changes");
        check("".equals(mPrecheck.invoke(null, customSaved, "https://a.example.com/v2", "")),
            "precheck allows same-origin path change with saved key");

        Method mEffBase = relayCardCls.getDeclaredMethod("resolveEffectiveBaseUrl", ProviderEntry.class, String.class);
        mEffBase.setAccessible(true);
        check("https://api.openai.com/v1".equals(mEffBase.invoke(null, fixedPreset, "https://evil.example.com/v1")),
            "fixed preset ignores edited baseUrl input");

        Method mSavedBase = relayCardCls.getDeclaredMethod("resolveSavedBaseUrl", ProviderEntry.class, String.class, String.class);
        mSavedBase.setAccessible(true);
        check("https://api.openai.com/v1".equals(mSavedBase.invoke(null, fixedPreset, "https://evil.example.com/v1", "https://api.openai.com/v1")),
            "resolveSavedBaseUrl honors server baseUrl for fixed preset");

        // 3) SettingsLoginClient 本地化校验与 OpResult.baseUrl 解析
        SettingsLoginClient.RelayValidationResult badKey =
            SettingsLoginClient.validateRelayConfig("https://relay.example.com/v1", "bad key", "responses");
        check(!badKey.valid() && "API Key 不能为空或包含非法字符".equals(badKey.error()),
            "validateRelayConfig returns localized bad API key error: " + badKey.error());
        SettingsLoginClient.RelayValidationResult httpBlocked =
            SettingsLoginClient.validateRelayConfig("http://relay.example.com/v1", "sk-1", "responses");
        check(!httpBlocked.valid() && "非本机回环地址仅支持 https://".equals(httpBlocked.error()),
            "validateRelayConfig returns localized non-loopback HTTP error: " + httpBlocked.error());
        SettingsLoginClient.OpResult parsedOp =
            SettingsLoginClient.parseOpBody("{\"ok\":true,\"baseUrl\":\"https://api.openai.com/v1\"}", 200, "");
        check(parsedOp.ok() && "https://api.openai.com/v1".equals(parsedOp.baseUrl()),
            "parseOpBody extracts server-returned baseUrl");

        // 4) ProviderSettingsPane 刷新元数据时不重置表单/擦除探测横幅
        String pane = readRepoFile("android/java/ha/chi/neo/ui/settings/ProviderSettingsPane.java");
        check(pane.contains("loadProviders(false, false, false)"),
            "Audit4 P1-9: ProviderSettingsPane.onAuthMutated refreshes without resetting relayCard form/status");

        // 5) Coherence P1-1 & P2-6: 保存后将后端规范化 savedBase 回填 baseUrlEt；自定义厂商空 baseUrl 时隐藏 useBtn
        Method mCanUse = relayCardCls.getDeclaredMethod("canUseProvider", ProviderEntry.class);
        mCanUse.setAccessible(true);
        ProviderEntry customEmptyBase = makeProvider("codex-custom", true, "   ", true);
        ProviderEntry fixedSaved = makeProvider("codex-openai", false, "", true);
        check(Boolean.FALSE.equals(mCanUse.invoke(null, customEmptyBase)),
            "canUseProvider rejects custom provider with empty baseUrl even when hasKey=true");
        check(Boolean.TRUE.equals(mCanUse.invoke(null, customSaved)),
            "canUseProvider allows inactive custom provider with non-empty baseUrl and key");
        check(Boolean.TRUE.equals(mCanUse.invoke(null, fixedSaved)),
            "canUseProvider allows inactive non-custom provider with key");
        check(Boolean.FALSE.equals(mCanUse.invoke(null, customUnsaved)),
            "canUseProvider rejects provider without saved key");
        String relaySrc = readRepoFile("android/java/ha/chi/neo/ui/settings/CodexRelayCard.java");
        check(relaySrc.contains("if (currentProvider.custom() && !savedBase.equals(textOf(baseUrlEt))) baseUrlEt.setText(savedBase);"),
            "CodexRelayCard syncs normalized savedBase back into baseUrlEt before running afterSave");
    }

    private static void testFix4ContextWindowAndAutoCompactLinkage() throws Exception {
        // 1) ProviderEntry.contextWindowText()
        ProviderEntry noWin = makeProvider("codex-custom", true, "https://a.example.com/v1", true);
        ProviderEntry withWin = new ProviderEntry(
            "codex-custom", "Custom", "Custom", "codex", true, false, false,
            "https://a.example.com/v1", "", "bearer", "codex-relay", "responses",
            "gpt-4o", "", false, 204800, 0, List.of(), "", "", "", true, "", false, false, false
        );
        check("".equals(noWin.contextWindowText()), "ProviderEntry.contextWindowText returns empty for 0");
        check("204800".equals(withWin.contextWindowText()), "ProviderEntry.contextWindowText returns numeric string when > 0");

        // 2) SettingsLoginClient payload & overload compatibility (P2-6: 修正 baseUrl/apiKey 顺序并校验全字段)
        List<Map<String, Object>> extraSample = List.of(Map.of("id", "o3-mini", "contextWindow", 204800));
        Map<String, Object> p4 = SettingsLoginClient.buildProviderSavePayload("codex-custom", "https://a.example.com/v1/", "sk-1", "responses");
        Map<String, Object> p6 = SettingsLoginClient.buildProviderSavePayload("codex-custom", "https://a.example.com/v1", "sk-1", "responses", "gpt-4o", extraSample);
        Map<String, Object> p7Null = SettingsLoginClient.buildProviderSavePayload("codex-custom", "https://a.example.com/v1", "sk-1", "responses", "gpt-4o", extraSample, null);
        Map<String, Object> p7Set = SettingsLoginClient.buildProviderSavePayload("codex-custom", "https://a.example.com/v1", "sk-1", "responses", "gpt-4o", extraSample, Integer.valueOf(204800));
        Map<String, Object> p7Clear = SettingsLoginClient.buildProviderSavePayload("codex-custom", "https://a.example.com/v1", "sk-1", "responses", "gpt-4o", extraSample, Integer.valueOf(0));
        Map<String, Object> p7Neg = SettingsLoginClient.buildProviderSavePayload("codex-custom", "https://a.example.com/v1", "sk-1", "responses", "gpt-4o", extraSample, Integer.valueOf(-5));
        check("codex-custom".equals(p4.get("id"))
            && "https://a.example.com/v1".equals(p4.get("baseUrl"))
            && "sk-1".equals(p4.get("apiKey"))
            && "responses".equals(p4.get("wireApi")),
            "4-arg payload maps id/baseUrl/apiKey/wireApi in exact order and trims trailing slash");
        check("gpt-4o".equals(p6.get("defaultModel")) && extraSample.equals(p6.get("extraModels")),
            "6-arg payload includes defaultModel and extraModels");
        check("codex-custom".equals(p7Set.get("id"))
            && "https://a.example.com/v1".equals(p7Set.get("baseUrl"))
            && "sk-1".equals(p7Set.get("apiKey"))
            && "responses".equals(p7Set.get("wireApi"))
            && "gpt-4o".equals(p7Set.get("defaultModel"))
            && extraSample.equals(p7Set.get("extraModels")),
            "7-arg payload preserves all fields cleanly");
        check(!p4.containsKey("contextWindow") && !p6.containsKey("contextWindow") && !p7Null.containsKey("contextWindow"),
            "4-arg, 6-arg, and null-contextWindow 7-arg payloads omit contextWindow");
        check(Integer.valueOf(204800).equals(p7Set.get("contextWindow")),
            "7-arg payload puts positive contextWindow");
        check(Integer.valueOf(0).equals(p7Clear.get("contextWindow")) && Integer.valueOf(0).equals(p7Neg.get("contextWindow")),
            "7-arg payload sends 0 to clear contextWindow");
        Class<?> loginClientCls = SettingsLoginClient.class;
        check(loginClientCls.getDeclaredMethod("saveApiKey", android.content.Context.class, String.class, String.class, String.class, String.class) != null,
            "5-arg saveApiKey overload preserved");
        check(loginClientCls.getDeclaredMethod("saveApiKey", android.content.Context.class, String.class, String.class, String.class, String.class, boolean.class, String.class, List.class) != null,
            "8-arg saveApiKey overload preserved");
        check(loginClientCls.getDeclaredMethod("saveApiKey", android.content.Context.class, String.class, String.class, String.class, String.class, boolean.class, String.class, List.class, Integer.class) != null,
            "9-arg saveApiKey overload exists");

        // 3) CodexRelayCard.parseContextWindowInput (P1-5: 支持 "0" / "0.0" 清空与 "200 k" 空格单位)
        Class<?> relayCardCls = Class.forName("ha.chi.neo.ui.settings.CodexRelayCard");
        Method mParseCw = relayCardCls.getDeclaredMethod("parseContextWindowInput", String.class);
        mParseCw.setAccessible(true);
        check(Integer.valueOf(0).equals(mParseCw.invoke(null, "")), "blank context window parses to 0 (clear)");
        check(Integer.valueOf(0).equals(mParseCw.invoke(null, "   ")), "whitespace context window parses to 0");
        check(Integer.valueOf(0).equals(mParseCw.invoke(null, new Object[] { null })), "null context window parses to 0");
        check(Integer.valueOf(0).equals(mParseCw.invoke(null, "0")), "0 context window parses to 0 (clear)");
        check(Integer.valueOf(0).equals(mParseCw.invoke(null, "0.0")), "0.0 context window parses to 0 (clear)");
        check(Integer.valueOf(131072).equals(mParseCw.invoke(null, "128k")), "128k parses to 131072");
        check(Integer.valueOf(204800).equals(mParseCw.invoke(null, "200k")), "200k parses to 204800");
        check(Integer.valueOf(204800).equals(mParseCw.invoke(null, "200 k")), "200 k parses to 204800");
        check(Integer.valueOf(1048576).equals(mParseCw.invoke(null, "1m")), "1m parses to 1048576");
        check(Integer.valueOf(200000).equals(mParseCw.invoke(null, "200000")), "200000 parses to 200000");
        check(Integer.valueOf(1024).equals(mParseCw.invoke(null, "1024")), "lower bound 1024 accepted");
        check(Integer.valueOf(16777216).equals(mParseCw.invoke(null, "16777216")), "upper bound 16777216 accepted");
        for (String bad : new String[] { "500", "1023", "16777217", "abc", "-1", "0k" }) {
            check(Integer.valueOf(-1).equals(mParseCw.invoke(null, bad)), "invalid context window rejected: " + bad);
        }

        // 4) ProviderSettingsPane.formatContextWindowLabel
        Class<?> paneCls = Class.forName("ha.chi.neo.ui.settings.ProviderSettingsPane");
        Method mFmtLabel = paneCls.getDeclaredMethod("formatContextWindowLabel", int.class, int.class);
        mFmtLabel.setAccessible(true);
        check("200k".equals(mFmtLabel.invoke(null, 204800, 0)), "formatContextWindowLabel uses model window when > 0");
        check("128k".equals(mFmtLabel.invoke(null, 131072, 200000)), "formatContextWindowLabel prefers model window over compact line");
        check("按压缩线 200k".equals(mFmtLabel.invoke(null, 0, 200000)), "formatContextWindowLabel falls back to compact line when model window unknown");
        check("—".equals(mFmtLabel.invoke(null, 0, 0)), "formatContextWindowLabel shows em-dash when both unknown");

        // 5) AutoCompactSliderView.formatStatusText (UNKNOWN_SET linkage copy)
        Class<?> sliderCls = Class.forName("ha.chi.neo.ui.settings.AutoCompactSliderView");
        Method mFmtStatus = sliderCls.getDeclaredMethod("formatStatusText", AutoCompactMath.DisplayState.class);
        mFmtStatus.setAccessible(true);
        AutoCompactMath.DisplayState unkSet = AutoCompactMath.resolveDisplay(0, 200000, 0, true);
        String unkStatus = String.valueOf(mFmtStatus.invoke(null, unkSet));
        check("已设 200k (200,000)（已作为上下文上限基准，可在接口卡片填真实上限）".equals(unkStatus),
            "AutoCompactSliderView UNKNOWN_SET shows linkage copy: " + unkStatus);

        // 6) NativeDetailDialogs.formatContextWindowRow
        Class<?> dialogsCls = Class.forName("ha.chi.neo.ui.shell.NativeDetailDialogs");
        Method mFmtRow = dialogsCls.getDeclaredMethod("formatContextWindowRow", ContextUsageState.class);
        mFmtRow.setAccessible(true);
        check("200k (200000)".equals(mFmtRow.invoke(null, new ContextUsageState(50000, 200000, 160000, false))),
            "NativeDetailDialogs shows model window when > 0");
        check("未声明（按压缩线 200k 计）".equals(mFmtRow.invoke(null, new ContextUsageState(50000, 0, 200000, false))),
            "NativeDetailDialogs links compact line when contextWindow == 0");
        check("—".equals(mFmtRow.invoke(null, new ContextUsageState(50000, 0, 0, false))),
            "NativeDetailDialogs shows em-dash when both 0");

        // 7) Source wiring contracts (CodexRelayCard ctxWinEt + NativeWorkspaceController /api/codex/provider)
        String relaySrc = readRepoFile("android/java/ha/chi/neo/ui/settings/CodexRelayCard.java");
        check(relaySrc.contains("ctxWinEt.setText(p.contextWindowText())")
            && relaySrc.contains("Integer.valueOf(parsedWin)"),
            "CodexRelayCard binds and submits contextWindow");
        String ctrlSrc = readRepoFile("android/java/ha/chi/neo/ui/shell/NativeWorkspaceController.java");
        check(ctrlSrc.contains("apiPath.startsWith(\"/api/codex/provider\")"),
            "NativeWorkspaceController refreshes live model/context bar on /api/codex/provider mutations");
    }

    private static void testAndroidAuditP1P2Fixes() throws Exception {
        // 1) AN P1-1: QuotaPopoverHelper 上下文摘要闭环（标题、空态判定、格式化与正文挂载）
        Class<?> popoverCls = Class.forName("ha.chi.neo.ui.shell.QuotaPopoverHelper");
        Method mResolveTitle = popoverCls.getDeclaredMethod("resolveHeaderTitle", ContextUsageState.class, ComposerModels.QuotaBrief.class);
        Method mShowEmpty = popoverCls.getDeclaredMethod("shouldShowEmptyQuotaNotice", ContextUsageState.class, ComposerModels.QuotaBrief.class);
        Method mFmtWin = popoverCls.getDeclaredMethod("formatContextWindowRow", ContextUsageState.class);
        Method mFmtHead = popoverCls.getDeclaredMethod("formatContextHeadline", ContextUsageState.class);
        Method mFmtCompact = popoverCls.getDeclaredMethod("formatContextCompactLineRow", ContextUsageState.class);
        for (Method m : new Method[] { mResolveTitle, mShowEmpty, mFmtWin, mFmtHead, mFmtCompact }) m.setAccessible(true);

        ContextUsageState customLineOnly = new ContextUsageState(-1, 0, 100000, false);
        ContextUsageState customActive = new ContextUsageState(25000, 0, 100000, false);
        ContextUsageState cappedWindow = new ContextUsageState(32000, 64000, 100000, false);
        ContextUsageState compactingNow = new ContextUsageState(80000, 100000, 100000, true);
        ComposerModels.QuotaBrief billingNoLabel = new ComposerModels.QuotaBrief(
            "$1.20", "今日 $1.20", -1.0, false, -1.0, -1.0, "", 1000L, -1, List.of()
        );
        ComposerModels.QuotaBrief loginLabeled = new ComposerModels.QuotaBrief(
            "20%", "5h 20%", 20.0, false, 20.0, 40.0, "ChatGPT Plus", 1000L, -1, List.of()
        );
        ComposerModels.QuotaBrief loginNoLabel = new ComposerModels.QuotaBrief(
            "20%", "5h 20%", 20.0, false, 20.0, 40.0, "", 1000L, -1, List.of()
        );
        String expectedLoginFallback = NativeTheme.isCodex() ? "ChatGPT 账户登录 (Codex)" : "Google Antigravity 订阅登录";
        check("当前上下文用量".equals(mResolveTitle.invoke(null, customLineOnly, ComposerModels.QuotaBrief.EMPTY)),
            "P1-1: custom usage with empty quota uses context title instead of login fallback");
        check("当前上下文用量".equals(mResolveTitle.invoke(null, customActive, billingNoLabel)),
            "P1-1: custom usage with non-subscription billing quota uses context title");
        check("ChatGPT Plus".equals(mResolveTitle.invoke(null, customActive, loginLabeled)),
            "P1-1: labeled login quota preserves accountLabel title");
        check(expectedLoginFallback.equals(mResolveTitle.invoke(null, customActive, loginNoLabel)),
            "P1-1: unlabeled subscription quota keeps engine login title");
        check(expectedLoginFallback.equals(mResolveTitle.invoke(null, ContextUsageState.EMPTY, ComposerModels.QuotaBrief.EMPTY)),
            "P1-1: empty usage and empty quota keeps engine login fallback");

        check(Boolean.FALSE.equals(mShowEmpty.invoke(null, customLineOnly, ComposerModels.QuotaBrief.EMPTY)),
            "P1-1: hides empty quota notice when context usage has display data");
        check(Boolean.FALSE.equals(mShowEmpty.invoke(null, ContextUsageState.EMPTY, loginLabeled)),
            "P1-1: hides empty quota notice when quota has data");
        check(Boolean.TRUE.equals(mShowEmpty.invoke(null, ContextUsageState.EMPTY, ComposerModels.QuotaBrief.EMPTY)),
            "P1-1: shows empty quota notice only when both usage and quota have no display data");

        check("未声明（按压缩线 100k 计）".equals(mFmtWin.invoke(null, customLineOnly)),
            "P1-1: formatContextWindowRow reuses undeclared compact-line phrasing");
        check("64k (64000)".equals(mFmtWin.invoke(null, cappedWindow)),
            "P1-1: formatContextWindowRow formats declared context window");
        check("—".equals(mFmtHead.invoke(null, customLineOnly)),
            "P1-1: headline shows em-dash before first token usage arrives");
        check("25k · 25%".equals(mFmtHead.invoke(null, customActive)),
            "P1-1: headline shows tokens and percentage");
        check("32k · 50%".equals(mFmtHead.invoke(null, cappedWindow)),
            "P1-1: headline uses effectiveScale capped at contextWindow");
        check("80k · 正在压缩".equals(mFmtHead.invoke(null, compactingNow)),
            "P1-1: headline shows compacting indicator");
        check("100k".equals(mFmtCompact.invoke(null, customActive))
            && "64k".equals(mFmtCompact.invoke(null, cappedWindow)),
            "P1-1: compact line row reflects effectiveCompactLine");
        String popoverSrc = readRepoFile("android/java/ha/chi/neo/ui/shell/QuotaPopoverHelper.java");
        check(popoverSrc.contains("if (st.usage != null && st.usage.hasDisplayData()) addContextSection("),
            "P1-1: QuotaPopoverHelper.renderBody renders context section at top");

        // 2) AN P1-2: CodexRelayCard 异步竞态 sameCard 守卫 + 本地缓存完整同步
        Class<?> rulesCls = Class.forName("ha.chi.neo.ui.settings.CodexRelayFormRules");
        Method mWithSaved = rulesCls.getDeclaredMethod(
            "withSavedConfig", ProviderEntry.class, String.class, boolean.class, String.class, String.class, List.class, int.class);
        Method mWithCleared = rulesCls.getDeclaredMethod("withClearedKey", ProviderEntry.class);
        mWithSaved.setAccessible(true);
        mWithCleared.setAccessible(true);
        ProviderEntry orig = new ProviderEntry(
            "codex-custom", "Custom", "Custom", "codex", true, false, false,
            "https://old.example.com/v1", "", "bearer", "codex-relay", "chat_completions",
            "gpt-4o", "", false, 131072, 0, List.of(new ExtraModel("o1", 128000)),
            "", "", "", true, "9876", false, false, false
        );
        List<ExtraModel> nextExtras = List.of(new ExtraModel("o3-mini", 204800), new ExtraModel("gpt-5", 0));
        ProviderEntry saved = (ProviderEntry) mWithSaved.invoke(
            null, orig, "https://new.example.com/v1", true, "responses", "gpt-5-codex", nextExtras, 262144);
        check("https://new.example.com/v1".equals(saved.baseUrl())
            && saved.hasKey()
            && "9876".equals(saved.keyTail())
            && "responses".equals(saved.wireApi())
            && "gpt-5-codex".equals(saved.defaultModel())
            && nextExtras.equals(saved.extraModels())
            && saved.contextWindow() == 262144,
            "P1-2: withSavedConfig syncs baseUrl/hasKey/wireApi/defaultModel/extraModels/contextWindow");
        ProviderEntry cleared = (ProviderEntry) mWithCleared.invoke(null, saved);
        check(!cleared.hasKey() && "".equals(cleared.keyTail())
            && "https://new.example.com/v1".equals(cleared.baseUrl())
            && "responses".equals(cleared.wireApi())
            && "gpt-5-codex".equals(cleared.defaultModel())
            && cleared.contextWindow() == 262144,
            "P1-2: withClearedKey clears hasKey and keyTail while preserving config");
        String relaySrc = readRepoFile("android/java/ha/chi/neo/ui/settings/CodexRelayCard.java");
        int saveIdx = relaySrc.indexOf("private void saveRelayThen");
        int clearIdx = relaySrc.indexOf("private void performClearKey");
        int deleteIdx = relaySrc.indexOf("private void performDeleteProvider");
        String saveBody = relaySrc.substring(saveIdx, relaySrc.indexOf("private void onTestRelay", saveIdx));
        String clearBody = relaySrc.substring(clearIdx, relaySrc.indexOf("private void confirmDeleteProvider", clearIdx));
        String deleteBody = relaySrc.substring(deleteIdx, relaySrc.indexOf("private void notifyOutcome", deleteIdx));
        check(saveBody.contains("boolean sameCard = opGen == cardGen && (isCreate ? creatingNew : (currentProvider != null && pid.equals(currentProviderId)));")
            && saveBody.contains("if (sameCard)")
            && saveBody.contains("if (onProviderMutated != null) onProviderMutated.accept(isCreate ? savedId : \"\");"),
            "P1-2: saveRelayThen guards UI mutations with cardGen+sameCard while unconditionally invoking onProviderMutated");
        check(clearBody.contains("boolean sameCard = opGen == cardGen && currentProvider != null && pid.equals(currentProviderId);")
            && clearBody.contains("if (sameCard)")
            && clearBody.contains("CodexRelayFormRules.withClearedKey(currentProvider)")
            && clearBody.contains("if (onProviderMutated != null) onProviderMutated.accept(\"\");"),
            "P1-2: performClearKey guards UI mutations with cardGen+sameCard, clears local hasKey, and invokes onProviderMutated");
        check(deleteBody.contains("boolean sameCard = opGen == cardGen && !creatingNew && currentProvider != null && pid.equals(currentProviderId);")
            && deleteBody.contains("if (sameCard)")
            && deleteBody.contains("if (onProviderMutated != null) onProviderMutated.accept(\"\");"),
            "P1-2: performDeleteProvider guards error UI with cardGen+sameCard and unconditionally invokes onProviderMutated");

        // 3) AN P1-4 & P2-4(2): AutoCompactSliderView 文案（canEditContextWindow、无 ACP 泄露、>100% 截断）
        Class<?> sliderCls = Class.forName("ha.chi.neo.ui.settings.AutoCompactSliderView");
        Method mFmt1 = sliderCls.getDeclaredMethod("formatStatusText", AutoCompactMath.DisplayState.class);
        Method mFmt2 = sliderCls.getDeclaredMethod("formatStatusText", AutoCompactMath.DisplayState.class, boolean.class);
        Method mFmt3 = sliderCls.getDeclaredMethod("formatStatusText", AutoCompactMath.DisplayState.class, boolean.class, int.class);
        for (Method m : new Method[] { mFmt1, mFmt2, mFmt3 }) m.setAccessible(true);

        AutoCompactMath.DisplayState unkSet = AutoCompactMath.resolveDisplay(0, 200000, 0, true);
        check("已设 200k (200,000)（已作为上下文上限基准，可在接口卡片填真实上限）".equals(mFmt2.invoke(null, unkSet, true)),
            "P1-4: UNKNOWN_SET with canEditContextWindow=true shows provider card hint");
        check("已设 200k (200,000)（已作为上下文上限基准）".equals(mFmt2.invoke(null, unkSet, false)),
            "P1-4: UNKNOWN_SET with canEditContextWindow=false hides misleading provider card hint");

        AutoCompactMath.DisplayState unkEmpty = AutoCompactMath.resolveDisplay(0, 0, 0, true);
        String emptyText = String.valueOf(mFmt1.invoke(null, unkEmpty));
        if (NativeTheme.isCodex()) {
            check("未填（窗口未知时无默认压缩线）".equals(emptyText) && !emptyText.contains("ACP"),
                "P1-4: Codex UNKNOWN_ACP_EMPTY never leaks ACP wording: " + emptyText);
        } else {
            check("未填（ACP 下无默认压缩线）".equals(emptyText),
                "P1-4: AGY UNKNOWN_ACP_EMPTY keeps ACP wording: " + emptyText);
        }

        AutoCompactMath.DisplayState overWin = AutoCompactMath.resolveDisplay(65536, 100000, 0, true);
        String over3 = String.valueOf(mFmt3.invoke(null, overWin, true, 65536));
        String over1 = String.valueOf(mFmt1.invoke(null, overWin));
        check("100k (100,000) · 窗口的 100%（按窗口上限截断）".equals(over3) && !over3.contains("153%"),
            "P2-4: KNOWN_SET caps >100% status cleanly: " + over3);
        check("100k (100,000) · 窗口的 100%（按窗口上限截断）".equals(over1),
            "P2-4: 1-arg formatStatusText also caps >100% status");
        AutoCompactMath.DisplayState barelyOver = AutoCompactMath.resolveDisplay(99900, 100000, 0, true);
        check("100k (100,000) · 窗口的 100%（按窗口上限截断）".equals(mFmt3.invoke(null, barelyOver, true, 99900)),
            "P2-4: 3-arg formatStatusText catches displayTokens > contextWindow even when rounded percent is 100");
        AutoCompactMath.DisplayState normalKnown = AutoCompactMath.resolveDisplay(200000, 160000, 0, true);
        check("160k (160,000) · 窗口的 80%".equals(mFmt3.invoke(null, normalKnown, true, 200000)),
            "P2-4: normal KNOWN_SET keeps percentage display");

        // ProviderSettingsPane.canEditContextWindow & error-path bindAutoCompact
        Class<?> paneCls = Class.forName("ha.chi.neo.ui.settings.ProviderSettingsPane");
        Method mCanEditCw = paneCls.getDeclaredMethod("canEditContextWindow", ProviderEntry.class, boolean.class);
        mCanEditCw.setAccessible(true);
        ProviderEntry codexChatGpt = new ProviderEntry(
            "codex-chatgpt", "ChatGPT", "ChatGPT", "codex", false, true, false,
            "", "", "oauth", "codex-login", "responses", "", "", false, 0, 0, List.of(), "", "", "", true, "", false, false, true);
        ProviderEntry codexOpenAi = makeProvider("codex-openai", false, "https://api.openai.com/v1", true);
        ProviderEntry codexCustom = makeProvider("codex-custom", true, "https://a.example.com/v1", true);
        ProviderEntry agyLogin = new ProviderEntry(
            "antigravity", "AGY", "AGY", "antigravity", false, true, false,
            "", "", "oauth", "agy", "", "", "", false, 0, 0, List.of(), "", "", "", true, "", false, false, true);
        ProviderEntry agyGeminiKey = makeProvider("gemini-key", false, "", true);
        ProviderEntry agyCustom = makeProvider("openai", true, "https://a.example.com/v1", true);
        check(Boolean.FALSE.equals(mCanEditCw.invoke(null, codexChatGpt, true))
            && Boolean.TRUE.equals(mCanEditCw.invoke(null, codexOpenAi, true))
            && Boolean.TRUE.equals(mCanEditCw.invoke(null, codexCustom, true)),
            "P1-4: Codex canEditContextWindow is true only for custom or non-login providers");
        check(Boolean.FALSE.equals(mCanEditCw.invoke(null, agyLogin, false))
            && Boolean.FALSE.equals(mCanEditCw.invoke(null, agyGeminiKey, false))
            && Boolean.TRUE.equals(mCanEditCw.invoke(null, agyCustom, false))
            && Boolean.FALSE.equals(mCanEditCw.invoke(null, null, true)),
            "P1-4: AGY canEditContextWindow is true only for custom providers and false for null");
        String paneSrc = readRepoFile("android/java/ha/chi/neo/ui/settings/ProviderSettingsPane.java");
        int errBranch = paneSrc.indexOf("if (!modelsErr.isEmpty())");
        String errSnippet = paneSrc.substring(errBranch, paneSrc.indexOf("return;", errBranch) + 7);
        check(errSnippet.contains("bindAutoCompact(forceAcInput)"),
            "P2-4: ProviderSettingsPane.paintModels calls bindAutoCompact(forceAcInput) before early return on modelsErr");

        // 4) AN P1-5(2) & (3): extraModelsEt 严格窗口校验 + confirmSaveLoopbackThen 前置校验
        Class<?> relayCardCls = Class.forName("ha.chi.neo.ui.settings.CodexRelayCard");
        Method mParseExtra = relayCardCls.getDeclaredMethod("parseExtraModelsInput", String.class);
        mParseExtra.setAccessible(true);
        Object extraOk = mParseExtra.invoke(null, "o3-mini 200 k\ngpt-4o\ncustom-m 200,000\n");
        Method mResOk = extraOk.getClass().getDeclaredMethod("ok");
        Method mResPayload = extraOk.getClass().getDeclaredMethod("payload");
        Method mResErr = extraOk.getClass().getDeclaredMethod("errorMessage");
        mResOk.setAccessible(true); mResPayload.setAccessible(true); mResErr.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> extraPayload = (List<Map<String, Object>>) mResPayload.invoke(extraOk);
        check(Boolean.TRUE.equals(mResOk.invoke(extraOk))
            && extraPayload.size() == 3
            && Integer.valueOf(204800).equals(extraPayload.get(0).get("contextWindow"))
            && !extraPayload.get(1).containsKey("contextWindow")
            && Integer.valueOf(200000).equals(extraPayload.get(2).get("contextWindow")),
            "P1-5: parseExtraModelsInput accepts 'o3-mini 200 k', bare model id, and '200,000'");
        for (String badLine : new String[] { "o3-mini 500", "o3-mini abc", "o3-mini 0", "o3-mini 0.0", "gpt-4o\no3-mini 500" }) {
            Object badRes = mParseExtra.invoke(null, badLine);
            String errMsg = String.valueOf(mResErr.invoke(badRes));
            check(Boolean.FALSE.equals(mResOk.invoke(badRes)) && !errMsg.isEmpty(),
                "P1-5: parseExtraModelsInput rejects invalid extra model window: " + badLine);
            if (badLine.contains("\n")) {
                check(errMsg.contains("2"), "P1-5: line-2 error reports line number 2: " + errMsg);
            }
        }
        Method mPrecheckSave = rulesCls.getDeclaredMethod(
            "precheckSaveInputs", ProviderEntry.class, String.class, String.class, String.class, String.class);
        mPrecheckSave.setAccessible(true);
        Object preBadWin = mPrecheckSave.invoke(null, codexCustom, "http://127.0.0.1:8080/v1", "sk-1", "500", "");
        Object preBadExtra = mPrecheckSave.invoke(null, codexCustom, "http://127.0.0.1:8080/v1", "sk-1", "128k", "o3-mini abc");
        Object preClearWin = mPrecheckSave.invoke(null, codexCustom, "http://127.0.0.1:8080/v1", "sk-1", "0", "o3-mini 200 k");
        Method mPreOk = preBadWin.getClass().getDeclaredMethod("ok");
        Method mPreWin = preBadWin.getClass().getDeclaredMethod("contextWindow");
        mPreOk.setAccessible(true); mPreWin.setAccessible(true);
        check(Boolean.FALSE.equals(mPreOk.invoke(preBadWin)), "P1-5: precheckSaveInputs blocks invalid ctxWin");
        check(Boolean.FALSE.equals(mPreOk.invoke(preBadExtra)), "P1-5: precheckSaveInputs blocks invalid extraModels");
        check(Boolean.TRUE.equals(mPreOk.invoke(preClearWin)) && Integer.valueOf(0).equals(mPreWin.invoke(preClearWin)),
            "P1-5: precheckSaveInputs accepts '0' clear and 'o3-mini 200 k'");
        int loopbackIdx = relaySrc.indexOf("private void confirmSaveLoopbackThen");
        String loopbackBody = relaySrc.substring(loopbackIdx, relaySrc.indexOf("private void onFetchModels", loopbackIdx));
        check(loopbackBody.indexOf("CodexRelayFormRules.precheckSaveInputs") > 0
            && loopbackBody.indexOf("CodexRelayFormRules.precheckSaveInputs") < loopbackBody.indexOf("showConfirm("),
            "P1-5: confirmSaveLoopbackThen validates ctxWin and extraModels before showing confirm dialog");

        // 5) AN P2-2: NativeSurfaceCoordinator.shouldRefreshAccountState 补齐 /api/codex/provider
        Class<?> coordCls = Class.forName("ha.chi.neo.ui.shell.NativeSurfaceCoordinator");
        Method mShouldRefresh = coordCls.getDeclaredMethod("shouldRefreshAccountState", String.class);
        mShouldRefresh.setAccessible(true);
        check(Boolean.TRUE.equals(mShouldRefresh.invoke(null, "/api/codex/provider/save"))
            && Boolean.TRUE.equals(mShouldRefresh.invoke(null, "/api/codex/provider/test"))
            && Boolean.TRUE.equals(mShouldRefresh.invoke(null, "/api/codex/provider"))
            && Boolean.FALSE.equals(mShouldRefresh.invoke(null, "/api/unrelated")),
            "P2-2: NativeSurfaceCoordinator.shouldRefreshAccountState matches /api/codex/provider");

        // 6) L2 & L5: MCP 409 冲突仅在 notFound 时关闭弹窗；组件有更新时 buildCompDetail 保持显示命令
        NativeExtClient.McpDetailResult detNf = new NativeExtClient.McpDetailResult(false, null, "not found", true);
        NativeExtClient.McpDetailResult detNet = new NativeExtClient.McpDetailResult(false, null, "timeout");
        check(detNf.notFound() && !detNet.notFound(), "L2: McpDetailResult distinguishes notFound from transient error");
        String mcpSecSrc = readRepoFile("android/java/ha/chi/neo/ui/pages/ExtMcpCmdsSection.java");
        check(mcpSecSrc.contains("if (latestDet.notFound())") && mcpSecSrc.contains("配置已在别处修改，刷新最新内容失败：{0}（请重试）"),
            "L2: ExtMcpCmdsSection only dismisses edit dialog on notFound and keeps dialog open on transient error");
        String compViewSrc = readRepoFile("android/java/ha/chi/neo/ui/pages/ExtModulesCompViews.java");
        int detailIdx = compViewSrc.indexOf("private static LinearLayout buildCompDetail");
        String detailBody = compViewSrc.substring(detailIdx, compViewSrc.indexOf("private static void addCompBtns", detailIdx));
        check(detailBody.contains("boolean instReady = \"ok\".equals(st) || \"update\".equals(st);")
            && detailBody.contains("if (instReady && !c.bin().isEmpty())"),
            "L5: buildCompDetail shows command binaries in both ok and update states");
    }
}
