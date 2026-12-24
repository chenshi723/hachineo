package ha.chi.neo.ui.model;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Wave 2 Slice 2D pure-JVM regression tests for CapsModels, HelpDocModel, ChangelogModels,
 * and SessionsPageLogic (zero android.* / androidx.* / org.json.* imports).
 */
public final class CenterPagesWave2Test {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkThrowsIae(Runnable r, String msg) {
        try {
            r.run();
        } catch (IllegalArgumentException expected) {
            passed++;
            return;
        }
        throw new AssertionError("FAIL (expected IllegalArgumentException): " + msg);
    }

    public static void main(String[] args) throws Exception {
        testCapsParseCapabilitiesAndFallback();
        testCapsSettingsPermStateAndMerge();
        testCapsToolPermPrecedence();
        testCapsMcpListOutputAndCliOutput();
        testCapsFilterCapabilities();

        testHelpPickDocLangAndMeta();
        testHelpParseRealDocs();
        testHelpSyntheticSlugsFencesAndParts();
        testHelpActiveSectionFilterAndFind();

        testChangelogRealDocs();
        testChangelogSyntheticMalformedAndFallbacks();
        testChangelogVersionNormalizationFilterAndFind();

        testSessionsFoldPersistence();
        testSessionsProjectMatchingAndColorSanitization();
        testSessionsLiveBadgePriority();
        testSessionsFiltersFoldedActiveAndMiscClear();
        testSessionsPaginationSearchAndSelectionPruning();
        testSessionsPinPreviewAndShortStamp();
        testSessionsImportParsingTrashAndHelpers();

        System.out.println("PASS CenterPagesWave2Test (" + passed + " assertions)");
    }

    private static String readRepoFileOrFallback(String relativePath, String fallback) throws Exception {
        String rootProp = System.getProperty("repo.root", "");
        if (!rootProp.isEmpty()) {
            Path p = Paths.get(rootProp, relativePath);
            check(Files.isRegularFile(p), "repo file exists under repo.root: " + relativePath);
            return Files.readString(p, StandardCharsets.UTF_8);
        }
        Path cwdPath = Paths.get(relativePath);
        if (Files.isRegularFile(cwdPath)) {
            return Files.readString(cwdPath, StandardCharsets.UTF_8);
        }
        return fallback;
    }

    // ── 1. CapsModels ─────────────────────────────────────────────────────

    private static void testCapsParseCapabilitiesAndFallback() {
        String fullJson = "{"
            + "\"ready\":true,"
            + "\"engine\":\"acp\","
            + "\"provider\":\"antigravity\","
            + "\"model\":\"gemini-3.8-pro\","
            + "\"permissionMode\":\"acceptEdits\","
            + "\"version\":\"1.4.2\","
            + "\"tier\":\"pro\","
            + "\"slashCommands\":["
            + "  \"compact\","
            + "  \"__hidden_str\","
            + "  \"\","
            + "  {\"name\":\"goal\",\"cat\":\"工作流\",\"desc\":\"Run until done\",\"hint\":\"<task>\",\"custom\":\"user\",\"local\":true},"
            + "  {\"name\":\"__hidden_obj\",\"cat\":\"sys\",\"desc\":\"secret\"},"
            + "  {\"name\":\"plain\"}"
            + "],"
            + "\"tools\":[\"Read\",{\"name\":\"Edit\"},\"\",{\"name\":\"\"},\"Bash\"],"
            + "\"skills\":[\"droidhand\",{\"name\":\"refactor\"}],"
            + "\"agents\":[\"hachineo-team-implementer\",{\"name\":\"reviewer\"}],"
            + "\"mcpServers\":["
            + "  \"legacy-srv\","
            + "  {\"name\":\"droidhand\",\"status\":\"connected\",\"type\":\"stdio\",\"target\":\"node dh.mjs\"},"
            + "  {\"name\":\"oauth-srv\",\"status\":\"auth_needed\",\"type\":\"http\",\"target\":\"https://api.example.com\"},"
            + "  {\"name\":\"broken\",\"status\":\"failed\",\"type\":\"sse\",\"target\":\"http://127.0.0.1:9\"},"
            + "  {\"name\":\"\"}"
            + "],"
            + "\"plugins\":[\"hachineo-tool-summary\",{\"name\":\"teamwork\"}],"
            + "\"rules\":{\"allow\":[\"Read\",\"Bash(git:*)\"],\"ask\":[\"WebFetch\"],\"deny\":[\"Bash(rm:*)\"]},"
            + "\"settings\":{\"provider\":\"fallback-prov\",\"model\":\"fallback-model\",\"permissionMode\":\"plan\","
            + "  \"allowedTools\":[\"Read\",\"Grep\"],\"disallowedTools\":[\"KillShell\",\"Bash(rm:*)\"]}"
            + "}";

        CapsModels.CapsData caps = CapsModels.parseCapabilities(fullJson);
        check(caps.ready() && "acp".equals(caps.engine()) && "antigravity".equals(caps.provider())
            && "gemini-3.8-pro".equals(caps.model()) && "acceptEdits".equals(caps.permissionMode())
            && "1.4.2".equals(caps.version()) && "pro".equals(caps.tier()),
            "parseCapabilities root metadata");
        check(!caps.isEmpty(), "full CapsData is not empty");

        check(caps.slashCommands().size() == 3, "hidden __ and empty slashCommands filtered");
        CapsModels.SlashCommand sc0 = caps.slashCommands().get(0);
        check("compact".equals(sc0.name()) && "其他".equals(sc0.cat()) && !sc0.local(), "string slashCommand defaults");
        CapsModels.SlashCommand sc1 = caps.slashCommands().get(1);
        check("goal".equals(sc1.name()) && "工作流".equals(sc1.cat()) && "Run until done".equals(sc1.desc())
            && "<task>".equals(sc1.hint()) && "user".equals(sc1.custom()) && sc1.local(),
            "object slashCommand full fields");
        check("plain".equals(caps.slashCommands().get(2).name()) && "其他".equals(caps.slashCommands().get(2).cat()),
            "object slashCommand default cat");

        check(List.of("Read", "Edit", "Bash").equals(caps.tools()), "tools string + object parsed");
        check(List.of("droidhand", "refactor").equals(caps.skills()), "skills parsed");
        check(List.of("hachineo-team-implementer", "reviewer").equals(caps.agents()), "agents parsed");
        check(List.of("hachineo-tool-summary", "teamwork").equals(caps.plugins()), "plugins parsed");

        check(caps.mcpServers().size() == 4, "mcpServers string + object parsed, empty skipped");
        check("legacy-srv".equals(caps.mcpServers().get(0).name()) && caps.mcpServers().get(0).status().isEmpty(),
            "string mcpServer");
        check(caps.mcpServers().get(1).isHealthy() && !caps.mcpServers().get(1).isFailed()
            && "stdio".equals(caps.mcpServers().get(1).type()) && "node dh.mjs".equals(caps.mcpServers().get(1).target()),
            "connected mcpServer healthy");
        check(caps.mcpServers().get(2).isAuthNeeded() && !caps.mcpServers().get(2).isHealthy(),
            "auth_needed mcpServer");
        check(caps.mcpServers().get(3).isFailed() && !caps.mcpServers().get(3).isHealthy(),
            "failed mcpServer");

        check(List.of("Read", "Bash(git:*)", "Grep").equals(caps.rules().allow()),
            "rules.allow merged & deduplicated with settings.allowedTools");
        check(List.of("WebFetch").equals(caps.rules().ask()), "rules.ask parsed");
        check(List.of("Bash(rm:*)", "KillShell").equals(caps.rules().deny()),
            "rules.deny merged & deduplicated with settings.disallowedTools");
        check(caps.rules().totalCount() == 6, "PermRules.totalCount == 6");

        // Fallback to settings when root provider/model/permissionMode are absent or empty
        CapsModels.CapsData fromSettings = CapsModels.parseCapabilities(
            "{\"provider\":\"\",\"settings\":{\"provider\":\"gemini\",\"model\":\"flash\",\"permissionMode\":\"plan\"}}");
        check("gemini".equals(fromSettings.provider()) && "flash".equals(fromSettings.model())
            && "plan".equals(fromSettings.permissionMode()),
            "parseCapabilities falls back to settings provider/model/permissionMode");

        // Empty / non-object / malformed field fallbacks
        CapsModels.CapsData emptyObj = CapsModels.parseCapabilities("{}");
        check(!emptyObj.ready() && "default".equals(emptyObj.permissionMode()) && emptyObj.isEmpty()
            && emptyObj.rules().totalCount() == 0, "empty JSON object -> default CapsData");
        CapsModels.CapsData nonObj = CapsModels.parseCapabilities("[]");
        check(nonObj.isEmpty() && "default".equals(nonObj.permissionMode()), "non-object JSON array -> default CapsData");
        CapsModels.CapsData nullLiteral = CapsModels.parseCapabilities("null");
        check(nullLiteral.isEmpty() && !nullLiteral.ready(), "JSON null literal -> default CapsData");
        CapsModels.CapsData badFields = CapsModels.parseCapabilities(
            "{\"ready\":\"yes\",\"slashCommands\":\"oops\",\"tools\":42,\"mcpServers\":true,\"rules\":\"bad\",\"settings\":[]}");
        check(!badFields.ready() && badFields.isEmpty() && "default".equals(badFields.permissionMode()),
            "malformed field types fall back safely");
        checkThrowsIae(() -> CapsModels.parseCapabilities(null), "parseCapabilities(null) throws IAE");
        checkThrowsIae(() -> CapsModels.parseCapabilities(""), "parseCapabilities(\"\") throws IAE");
        checkThrowsIae(() -> CapsModels.parseCapabilities("{broken"), "parseCapabilities malformed JSON throws IAE");

        check("逐项确认".equals(CapsModels.modeLabelKey("default"))
            && "自动接受编辑".equals(CapsModels.modeLabelKey("acceptEdits"))
            && "只做计划".equals(CapsModels.modeLabelKey("plan"))
            && "自动判断".equals(CapsModels.modeLabelKey("auto"))
            && "不询问".equals(CapsModels.modeLabelKey("dontAsk"))
            && "全部放行".equals(CapsModels.modeLabelKey("bypassPermissions"))
            && "custom".equals(CapsModels.modeLabelKey("custom"))
            && "".equals(CapsModels.modeLabelKey(null)),
            "modeLabelKey covers all modes + fallback");
    }

    private static void testCapsSettingsPermStateAndMerge() {
        // permissionMode wins over permMode; merges permissions + rules + top-level allow/ask/deny + allowedTools/disallowedTools
        String settingsJson = "{"
            + "\"permissionMode\":\"acceptEdits\","
            + "\"permMode\":\"plan\","
            + "\"permissions\":{\"allow\":[\"Read\"],\"ask\":[\"WebFetch\"],\"deny\":[\"Bash(rm:*)\"]},"
            + "\"rules\":{\"allow\":[\"Edit\"],\"ask\":[\"Bash\"],\"deny\":[\"KillShell\"]},"
            + "\"allow\":[\"Read\",\"Grep\"],"
            + "\"ask\":[\"WebFetch\"],"
            + "\"deny\":[\"Write\"],"
            + "\"allowedTools\":[\"Glob\"],"
            + "\"disallowedTools\":[\"KillShell\",\"MultiEdit\"]"
            + "}";
        CapsModels.PermState ps = CapsModels.parseSettingsPermState(settingsJson);
        check("acceptEdits".equals(ps.permissionMode()), "permissionMode takes precedence over permMode");
        check(List.of("Read", "Edit", "Grep", "Glob").equals(ps.rules().allow()), "settings allow merged & deduped");
        check(List.of("WebFetch", "Bash").equals(ps.rules().ask()), "settings ask merged & deduped");
        check(List.of("Bash(rm:*)", "KillShell", "Write", "MultiEdit").equals(ps.rules().deny()),
            "settings deny merged & deduped");

        // Fallback to permMode when permissionMode is absent/empty
        CapsModels.PermState legacyMode = CapsModels.parseSettingsPermState("{\"permMode\":\"dontAsk\"}");
        check("dontAsk".equals(legacyMode.permissionMode()) && legacyMode.rules().totalCount() == 0,
            "permMode fallback works");
        CapsModels.PermState emptyMode = CapsModels.parseSettingsPermState("{}");
        check("default".equals(emptyMode.permissionMode()), "missing mode defaults to default");

        // mergePermState: settings rules take precedence without resurrecting stale caps rules;
        // omitted permissionMode in settings must not clobber caps.permissionMode()
        CapsModels.CapsData caps = new CapsModels.CapsData(true, "acp", "p", "m", "plan", "1", "",
            List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
            new CapsModels.PermRules(List.of("Read", "Task"), List.of("Bash"), List.of("Write")));
        CapsModels.PermState merged = CapsModels.mergePermState(caps, ps);
        check("acceptEdits".equals(merged.permissionMode()), "mergePermState prefers explicit settingsPerm mode");
        check(List.of("Read", "Edit", "Grep", "Glob").equals(merged.rules().allow()),
            "mergePermState prefers explicit settings allow rules without resurrecting stale caps");
        check(List.of("WebFetch", "Bash").equals(merged.rules().ask()),
            "mergePermState prefers explicit settings ask rules");
        check(List.of("Bash(rm:*)", "KillShell", "Write", "MultiEdit").equals(merged.rules().deny()),
            "mergePermState prefers explicit settings deny rules");

        CapsModels.PermState mergedOmittedMode = CapsModels.mergePermState(caps, emptyMode);
        check("plan".equals(mergedOmittedMode.permissionMode()),
            "omitted settings permissionMode preserves caps.permissionMode()");
        check(List.of("Read", "Task").equals(mergedOmittedMode.rules().allow()),
            "omitted settings rules preserves caps rules");

        // Leading slash stripped on slash commands & P2-7 legacy MCP error-in-command check
        CapsModels.CapsData slashCaps = CapsModels.parseCapabilities(
            "{\"slashCommands\":[\"/help\",\"//compact\",\"/\",\"/__hidden\"]}");
        check(slashCaps.slashCommands().size() == 2
            && "help".equals(slashCaps.slashCommands().get(0).name())
            && "compact".equals(slashCaps.slashCommands().get(1).name()),
            "parseSlashCommands strips leading slashes and skips bare/hidden entries");
        List<CapsModels.McpServer> legacyErrName = CapsModels.parseMcpListOutput(
            "sentry: npx mcp-error-tracker - ✓ Connected\n");
        check(legacyErrName.size() == 1 && "connected".equals(legacyErrName.get(0).status()),
            "legacy MCP status inspects trailing status segment, not command name");

        CapsModels.PermState onlyCaps = CapsModels.mergePermState(caps, null);
        check("plan".equals(onlyCaps.permissionMode()) && onlyCaps.rules().allow().equals(List.of("Read", "Task")),
            "mergePermState with null settingsPerm uses caps");
        CapsModels.PermState onlySettings = CapsModels.mergePermState(null, legacyMode);
        check("dontAsk".equals(onlySettings.permissionMode()), "mergePermState with null caps uses settingsPerm");
        CapsModels.PermState bothNull = CapsModels.mergePermState(null, null);
        check("default".equals(bothNull.permissionMode()) && bothNull.rules().totalCount() == 0,
            "mergePermState(null, null) -> default empty");
    }

    private static void testCapsToolPermPrecedence() {
        CapsModels.PermRules none = CapsModels.PermRules.EMPTY;

        // 1. Default mode: READ_TOOLS allow, EDIT_TOOLS ask, shell/other ask
        check("allow".equals(CapsModels.toolPerm("Read", "default", none)), "default: Read -> allow");
        check("allow".equals(CapsModels.toolPerm("read_file", "default", none)), "default: read_file -> allow");
        check("allow".equals(CapsModels.toolPerm("Grep", "default", none)), "default: Grep -> allow");
        check("allow".equals(CapsModels.toolPerm("run_workflow", "default", none)), "default: run_workflow -> allow");
        check("ask".equals(CapsModels.toolPerm("Edit", "default", none)), "default: Edit -> ask");
        check("ask".equals(CapsModels.toolPerm("write_file", "default", none)), "default: write_file -> ask");
        check("ask".equals(CapsModels.toolPerm("Bash", "default", none)), "default: Bash -> ask");
        check("ask".equals(CapsModels.toolPerm("WebFetch", "default", none)), "default: WebFetch -> ask");
        check("ask".equals(CapsModels.toolPerm("Bash", (CapsModels.PermState) null)), "null PermState -> default");

        // 2. acceptEdits: READ_TOOLS & EDIT_TOOLS allow; shell/other ask
        check("allow".equals(CapsModels.toolPerm("Read", "acceptEdits", none)), "acceptEdits: Read -> allow");
        check("allow".equals(CapsModels.toolPerm("Edit", "acceptEdits", none)), "acceptEdits: Edit -> allow");
        check("allow".equals(CapsModels.toolPerm("edit_file", "acceptEdits", none)), "acceptEdits: edit_file -> allow");
        check("allow".equals(CapsModels.toolPerm("replace_file_content", "acceptEdits", none)),
            "acceptEdits: replace_file_content -> allow");
        check("ask".equals(CapsModels.toolPerm("Bash", "acceptEdits", none)), "acceptEdits: Bash -> ask");
        check("ask".equals(CapsModels.toolPerm("run_command", "acceptEdits", none)), "acceptEdits: run_command -> ask");

        // 3. plan: READ_TOOLS allow; EDIT_TOOLS + Bash/run_command/run_shell deny; other ask
        check("allow".equals(CapsModels.toolPerm("Read", "plan", none)), "plan: Read -> allow");
        check("allow".equals(CapsModels.toolPerm("find_by_name", "plan", none)), "plan: find_by_name -> allow");
        check("deny".equals(CapsModels.toolPerm("Edit", "plan", none)), "plan: Edit -> deny");
        check("deny".equals(CapsModels.toolPerm("write_file", "plan", none)), "plan: write_file -> deny");
        check("deny".equals(CapsModels.toolPerm("Bash", "plan", none)), "plan: Bash -> deny");
        check("deny".equals(CapsModels.toolPerm("run_command", "plan", none)), "plan: run_command -> deny");
        check("deny".equals(CapsModels.toolPerm("run_shell", "plan", none)), "plan: run_shell -> deny");
        check("ask".equals(CapsModels.toolPerm("WebFetch", "plan", none)), "plan: non-edit/non-shell -> ask");

        // 4. bypassPermissions: all tools allow when no blocking rule
        check("allow".equals(CapsModels.toolPerm("Read", "bypassPermissions", none)), "bypass: Read -> allow");
        check("allow".equals(CapsModels.toolPerm("Edit", "bypassPermissions", none)), "bypass: Edit -> allow");
        check("allow".equals(CapsModels.toolPerm("Bash", "bypassPermissions", none)), "bypass: Bash -> allow");
        check("allow".equals(CapsModels.toolPerm("mcp__fs__delete", "bypassPermissions", none)),
            "bypass: mcp tool -> allow");

        // 5. dontAsk: READ_TOOLS allow; everything else deny
        check("allow".equals(CapsModels.toolPerm("Read", "dontAsk", none)), "dontAsk: Read -> allow");
        check("deny".equals(CapsModels.toolPerm("Edit", "dontAsk", none)), "dontAsk: Edit -> deny");
        check("deny".equals(CapsModels.toolPerm("Bash", "dontAsk", none)), "dontAsk: Bash -> deny");
        check("deny".equals(CapsModels.toolPerm("WebFetch", "dontAsk", none)), "dontAsk: WebFetch -> deny");

        // 6. auto: READ_TOOLS allow; others rule
        check("allow".equals(CapsModels.toolPerm("Read", "auto", none)), "auto: Read -> allow");
        check("rule".equals(CapsModels.toolPerm("Edit", "auto", none)), "auto: Edit -> rule");
        check("rule".equals(CapsModels.toolPerm("Bash", "auto", none)), "auto: Bash -> rule");

        // 7. Explicit deny > ask > allow overriding modes and READ_TOOLS
        CapsModels.PermRules precedenceRules = new CapsModels.PermRules(
            List.of("Read", "Edit", "Bash", "Web*"),
            List.of("Read", "Edit"),
            List.of("Read")
        );
        check("deny".equals(CapsModels.toolPerm("Read", "bypassPermissions", precedenceRules)),
            "explicit deny beats ask, allow, READ_TOOLS, and bypassPermissions");
        check("ask".equals(CapsModels.toolPerm("Edit", "bypassPermissions", precedenceRules)),
            "explicit ask beats allow, EDIT_TOOLS, and bypassPermissions");
        check("allow".equals(CapsModels.toolPerm("Bash", "plan", precedenceRules)),
            "explicit allow beats plan mode");
        check("allow".equals(CapsModels.toolPerm("Bash", "dontAsk", precedenceRules)),
            "explicit allow beats dontAsk mode");
        check("allow".equals(CapsModels.toolPerm("WebFetch", "dontAsk", precedenceRules)),
            "trailing wildcard Web* matches WebFetch");
        check("deny".equals(CapsModels.toolPerm("FetchWeb", "dontAsk", precedenceRules)),
            "trailing wildcard Web* does not match FetchWeb");

        // 8. Partial rules Tool(...) precedence
        CapsModels.PermRules partialDenyAsk = new CapsModels.PermRules(
            List.of(), List.of("Edit(src/*)"), List.of("Bash(rm:*)"));
        check("rule".equals(CapsModels.toolPerm("Bash", "bypassPermissions", partialDenyAsk)),
            "partial deny Bash(...) yields rule even under bypassPermissions");
        check("rule".equals(CapsModels.toolPerm("Edit", "bypassPermissions", partialDenyAsk)),
            "partial ask Edit(...) yields rule even under bypassPermissions");

        CapsModels.PermRules partialAllow = new CapsModels.PermRules(
            List.of("Bash(npm test:*)"), List.of(), List.of());
        check("rule".equals(CapsModels.toolPerm("Bash", "default", partialAllow)),
            "partial allow yields rule in default mode");
        check("rule".equals(CapsModels.toolPerm("Bash", "dontAsk", partialAllow)),
            "partial allow yields rule before dontAsk deny");
        check("allow".equals(CapsModels.toolPerm("Bash", "bypassPermissions", partialAllow)),
            "bypassPermissions allows before partial allow");
        check("deny".equals(CapsModels.toolPerm("Bash", "plan", partialAllow)),
            "plan denies Bash before partial allow");

        // 9. MCP server-prefix, exact tool name, and wildcard rules
        CapsModels.PermRules mcpRules = new CapsModels.PermRules(
            List.of("mcp__droidhand", "mcp__fs__read_only", "mcp__git__*"),
            List.of(),
            List.of("mcp__droidhand__dh_act")
        );
        check("allow".equals(CapsModels.toolPerm("mcp__droidhand__dh_observe", "dontAsk", mcpRules)),
            "mcp__<server> rule allows tools on that server");
        check("deny".equals(CapsModels.toolPerm("mcp__droidhand__dh_act", "bypassPermissions", mcpRules)),
            "exact MCP tool deny overrides server-level allow");
        check("deny".equals(CapsModels.toolPerm("mcp__droidhand2__dh_observe", "dontAsk", mcpRules)),
            "mcp__droidhand does not match mcp__droidhand2__...");
        check("allow".equals(CapsModels.toolPerm("mcp__fs__read_only", "dontAsk", mcpRules)),
            "exact MCP tool allow matches exact tool");
        check("deny".equals(CapsModels.toolPerm("mcp__fs__read_only__extra", "dontAsk", mcpRules)),
            "exact MCP tool rule (with second __) does not act as prefix");
        check("allow".equals(CapsModels.toolPerm("mcp__git__status", "dontAsk", mcpRules)),
            "MCP wildcard rule matches");
    }

    private static void testCapsMcpListOutputAndCliOutput() {
        check(CapsModels.parseMcpListOutput(null).isEmpty(), "null stdout -> empty");
        check(CapsModels.parseMcpListOutput("").isEmpty(), "empty stdout -> empty");

        String stdout = ""
            + "E1211 09:00:00.123 logging before google.Init: warning noise\r\n"
            + "\u001B[1mNAME       TYPE             STATUS    TARGET\u001B[0m\r\n"
            + "────────────────────────────────────────────────────────\r\n"
            + "----- ----- -----\n"
            + "\u001B[32mdroidhand\u001B[0m  stdio            ENABLED   node /opt/dh.mjs --v3\r\n"
            + "docs       streamable-http  disabled  https://docs.example.com/mcp\n"
            + "events     SSE              enabled\n"
            + "api        HTTP             DISABLED  http://127.0.0.1:8080\n"
            + "legacy-ok: \u001B[32m✓ Connected\u001B[0m (stdio)\n"
            + "legacy-auth: needs auth (token expired)\n"
            + "legacy-bad: ✗ Failed to connect\n"
            + "legacy-mixed: ✓ connected but error occurred\n"
            + "unrelated: just a note without status keywords\n";

        List<CapsModels.McpServer> servers = CapsModels.parseMcpListOutput(stdout);
        check(servers.size() == 8, "parsed 4 table + 4 legacy MCP servers, got " + servers.size());

        CapsModels.McpServer s0 = servers.get(0);
        check("droidhand".equals(s0.name()) && "stdio".equals(s0.type()) && "enabled".equals(s0.status())
            && "node /opt/dh.mjs --v3".equals(s0.target()) && s0.isHealthy(),
            "ANSI-stripped stdio enabled row");
        CapsModels.McpServer s1 = servers.get(1);
        check("docs".equals(s1.name()) && "streamable-http".equals(s1.type()) && "disabled".equals(s1.status())
            && "https://docs.example.com/mcp".equals(s1.target()) && s1.isFailed(),
            "streamable-http disabled row");
        CapsModels.McpServer s2 = servers.get(2);
        check("events".equals(s2.name()) && "sse".equals(s2.type()) && "enabled".equals(s2.status())
            && s2.target().isEmpty() && s2.isHealthy(),
            "table row without target");
        CapsModels.McpServer s3 = servers.get(3);
        check("api".equals(s3.name()) && "http".equals(s3.type()) && "disabled".equals(s3.status()),
            "case-insensitive type/status lowercased");

        CapsModels.McpServer l0 = servers.get(4);
        check("legacy-ok".equals(l0.name()) && "connected".equals(l0.status()) && l0.isHealthy(),
            "legacy connected line");
        CapsModels.McpServer l1 = servers.get(5);
        check("legacy-auth".equals(l1.name()) && "auth_needed".equals(l1.status()) && l1.isAuthNeeded(),
            "legacy auth_needed line");
        CapsModels.McpServer l2 = servers.get(6);
        check("legacy-bad".equals(l2.name()) && "failed".equals(l2.status()) && l2.isFailed(),
            "legacy failed line");
        CapsModels.McpServer l3 = servers.get(7);
        check("legacy-mixed".equals(l3.name()) && "failed".equals(l3.status()) && l3.isFailed(),
            "legacy line containing both ok and error resolves to failed");

        CapsModels.CliOutput cli = CapsModels.parseCliOutput(
            "{\"cmd\":\"mcp list\",\"out\":\"ok\",\"err\":\"warn\",\"code\":1,\"signal\":\"SIGTERM\",\"timeout\":true}");
        check("mcp list".equals(cli.cmd()) && "ok".equals(cli.out()) && "warn".equals(cli.err())
            && cli.code() == 1 && "SIGTERM".equals(cli.signal()) && cli.timeout(),
            "parseCliOutput parses all fields");
    }

    private static void testCapsFilterCapabilities() {
        check(CapsModels.filterCapabilities(null, "abc").isEmpty(), "filterCapabilities(null) -> EMPTY");

        CapsModels.CapsData data = new CapsModels.CapsData(
            true, "acp", "antigravity", "gemini", "default", "2.0", "pro",
            List.of(
                new CapsModels.SlashCommand("goal", "Workflow", "Autonomous loop", "<objective>", "", false),
                new CapsModels.SlashCommand("compact", "Session", "Shrink context", "", "", true)
            ),
            List.of("Read", "run_command", "WebFetch"),
            List.of("droidhand-ui", "sql-tune"),
            List.of("team-researcher", "team-reviewer"),
            List.of(
                new CapsModels.McpServer("droidhand", "connected", "stdio", "node dh.mjs"),
                new CapsModels.McpServer("github", "auth_needed", "http", "https://api.github.com")
            ),
            List.of("hachineo-tool-summary", "droidhand-plugin"),
            new CapsModels.PermRules(List.of("Read"), List.of(), List.of())
        );

        check(CapsModels.filterCapabilities(data, "   ") == data, "blank query returns original CapsData");

        // Case-insensitive match across commands, skills, mcp, plugins
        CapsModels.CapsData dh = CapsModels.filterCapabilities(data, "  DROIDHAND ");
        check(dh.ready() && "acp".equals(dh.engine()) && "pro".equals(dh.tier())
            && dh.rules().allow().equals(List.of("Read")), "filterCapabilities preserves metadata & rules");
        check(dh.slashCommands().isEmpty() && dh.tools().isEmpty() && dh.agents().isEmpty(),
            "non-matching categories emptied");
        check(List.of("droidhand-ui").equals(dh.skills()), "skills filtered case-insensitively");
        check(dh.mcpServers().size() == 1 && "droidhand".equals(dh.mcpServers().get(0).name()),
            "mcpServers filtered by name");
        check(List.of("droidhand-plugin").equals(dh.plugins()), "plugins filtered");

        // Match slash command by leading '/', hint, cat, desc
        check(CapsModels.filterCapabilities(data, "/GOAL").slashCommands().size() == 1,
            "command matches with leading slash");
        check(CapsModels.filterCapabilities(data, "objective").slashCommands().size() == 1,
            "command matches by hint");
        check(CapsModels.filterCapabilities(data, "session").slashCommands().size() == 1,
            "command matches by category");

        // Match MCP by status & type; tools & agents case-insensitively
        check(CapsModels.filterCapabilities(data, "AUTH_NEEDED").mcpServers().size() == 1,
            "mcp matches by status");
        check(CapsModels.filterCapabilities(data, "HTTP").mcpServers().size() == 1,
            "mcp matches by type");
        check(List.of("run_command").equals(CapsModels.filterCapabilities(data, "COMMAND").tools()),
            "tools filtered case-insensitively");
        check(List.of("team-reviewer").equals(CapsModels.filterCapabilities(data, "REVIEW").agents()),
            "agents filtered case-insensitively");
        check(CapsModels.filterCapabilities(data, "no-such-item-xyz").isEmpty(),
            "unmatched query yields isEmpty() == true");

        // R-33: Shared CapsModels.filterMcpServers predicate parity & edge cases
        List<CapsModels.McpServer> mcpList = data.mcpServers();
        check(CapsModels.filterMcpServers(null, "droidhand").isEmpty(),
            "filterMcpServers(null, q) -> empty");
        check(CapsModels.filterMcpServers(List.of(), "droidhand").isEmpty(),
            "filterMcpServers(empty, q) -> empty");
        check(CapsModels.filterMcpServers(mcpList, null) == mcpList
            && CapsModels.filterMcpServers(mcpList, "   ") == mcpList,
            "filterMcpServers with null/blank query returns original list");
        List<CapsModels.McpServer> byName = CapsModels.filterMcpServers(mcpList, "  DROIDHAND ");
        check(byName.size() == 1 && "droidhand".equals(byName.get(0).name()),
            "filterMcpServers matches name case-insensitively with trimming");
        List<CapsModels.McpServer> byStatus = CapsModels.filterMcpServers(mcpList, "auth_needed");
        check(byStatus.size() == 1 && "github".equals(byStatus.get(0).name()),
            "filterMcpServers matches status");
        List<CapsModels.McpServer> byType = CapsModels.filterMcpServers(mcpList, "STDIO");
        check(byType.size() == 1 && "droidhand".equals(byType.get(0).name()),
            "filterMcpServers matches type");
        check(CapsModels.filterMcpServers(mcpList, "api.github.com").isEmpty(),
            "filterMcpServers matches only name/status/type (not target)");
        List<CapsModels.McpServer> withNull = java.util.Arrays.asList(null, mcpList.get(0), mcpList.get(1));
        check(CapsModels.filterMcpServers(withNull, "http").size() == 1,
            "filterMcpServers skips null elements safely");
        for (String q : List.of("droidhand", "AUTH_NEEDED", "http", "STDIO", "no-match")) {
            check(CapsModels.filterCapabilities(data, q).mcpServers().equals(CapsModels.filterMcpServers(mcpList, q)),
                "filterMcpServers matches filterCapabilities.mcpServers for query: " + q);
        }
    }

    // ── 2. HelpDocModel ───────────────────────────────────────────────────

    private static void testHelpPickDocLangAndMeta() {
        check("zh".equals(HelpDocModel.pickDocLang(null)), "pickDocLang(null) -> zh");
        check("zh".equals(HelpDocModel.pickDocLang("")), "pickDocLang(\"\") -> zh");
        check("zh".equals(HelpDocModel.pickDocLang("   ")), "pickDocLang(blank) -> zh");
        check("zh".equals(HelpDocModel.pickDocLang("zh")), "pickDocLang(zh) -> zh");
        check("zh".equals(HelpDocModel.pickDocLang("zh-CN")), "pickDocLang(zh-CN) -> zh");
        check("zh".equals(HelpDocModel.pickDocLang("zh_CN")), "pickDocLang(zh_CN) -> zh");
        check("zh".equals(HelpDocModel.pickDocLang("zh-SG")), "pickDocLang(zh-SG) -> zh");
        check("zh".equals(HelpDocModel.pickDocLang("zh-Hans")), "pickDocLang(zh-Hans) -> zh");
        check("zh".equals(HelpDocModel.pickDocLang("zh-Hans-CN")), "pickDocLang(zh-Hans-CN) -> zh");
        check("zh-Hant".equals(HelpDocModel.pickDocLang("zh-Hant")), "pickDocLang(zh-Hant) -> zh-Hant");
        check("zh-Hant".equals(HelpDocModel.pickDocLang("zh-TW")), "pickDocLang(zh-TW) -> zh-Hant");
        check("zh-Hant".equals(HelpDocModel.pickDocLang("zh-HK")), "pickDocLang(zh-HK) -> zh-Hant");
        check("en".equals(HelpDocModel.pickDocLang("en")), "pickDocLang(en) -> en");
        check("fr".equals(HelpDocModel.pickDocLang("fr-FR")), "pickDocLang(fr-FR) -> fr");
        check("es".equals(HelpDocModel.pickDocLang("es-ES")), "pickDocLang(es-ES) -> es");
        check("ru".equals(HelpDocModel.pickDocLang("ru")), "pickDocLang(ru) -> ru");
        check("ja".equals(HelpDocModel.pickDocLang("ja")), "pickDocLang(ja) -> ja");
        check("ko".equals(HelpDocModel.pickDocLang("ko-KR")), "pickDocLang(ko-KR) -> ko");
        check("ar".equals(HelpDocModel.pickDocLang("ar")), "pickDocLang(ar) -> ar");
        check("id".equals(HelpDocModel.pickDocLang("id")), "pickDocLang(id) -> id");
        check("id".equals(HelpDocModel.pickDocLang("in-ID")), "pickDocLang(in-ID) -> id");
        check("en".equals(HelpDocModel.pickDocLang("de")), "pickDocLang(de) -> en");

        check("app/web/help/zh.md".equals(HelpDocModel.helpAssetPath("zh-CN")), "helpAssetPath zh");
        check("app/web/help/zh-Hant.md".equals(HelpDocModel.helpAssetPath("zh-Hant")), "helpAssetPath zh-Hant");
        check("app/web/help/ja.md".equals(HelpDocModel.helpAssetPath("ja-JP")), "helpAssetPath ja");
        check("app/web/help/en.md".equals(HelpDocModel.helpAssetPath("de")), "helpAssetPath unsupported -> en");
        check(HelpDocModel.contributingUrl("zh-Hant").endsWith("CONTRIBUTING.zh-CN.md"),
            "contributingUrl zh-Hant -> CONTRIBUTING.zh-CN.md");
        check(HelpDocModel.contributingUrl("ja").endsWith("CONTRIBUTING.md"),
            "contributingUrl ja -> CONTRIBUTING.md");

        // All 8 topbar icon legend mappings
        check("ic_menu".equals(HelpDocModel.topbarIconName("☰")), "icon ☰");
        check("ic_folder".equals(HelpDocModel.topbarIconName("📁")), "icon 📁");
        check("ic_term".equals(HelpDocModel.topbarIconName(">_")), "icon >_");
        check("ic_tool_web".equals(HelpDocModel.topbarIconName("🌐")), "icon 🌐");
        check("ic_palette".equals(HelpDocModel.topbarIconName("‹›")), "icon ‹›");
        check("ic_more_horiz".equals(HelpDocModel.topbarIconName("⋯")), "icon ⋯");
        check("ic_plus".equals(HelpDocModel.topbarIconName(" ＋ ")), "icon ＋ trimmed");
        check("ic_paperclip".equals(HelpDocModel.topbarIconName("📎")), "icon 📎");
        check("".equals(HelpDocModel.topbarIconName("?")), "unknown symbol -> empty");
        check("".equals(HelpDocModel.topbarIconName(null)), "null symbol -> empty");
    }

    private static void testHelpParseRealDocs() throws Exception {
        String fallbackZh = "# HachiNeo 使用帮助\n\n简介段落。\n\n"
            + "## 快速上手\n\n1. **步骤一**：说明一\n2. **步骤二**：说明二\n3. **步骤三**：说明三\n4. **步骤四**：说明四\n\n"
            + "## 界面一览\n\n| 按钮 | 作用 |\n|---|---|\n"
            + "| 📁 | 文件：看文件 |\n| >_ | 终端：跑命令 |\n| 🌐 | 浏览器：看网页 |\n"
            + "| ‹› | 面板：命令 |\n| ＋ | 新会话 |\n| ⋯ | 展开 |\n\n"
            + "## 权限与安全\n\n| 模式 | 行为 |\n|---|---|\n| 问我 | 先问 |\n\n"
            + "## 已知问题\n\n- 修好了 · 全部 · **问题A**：已修。\n- 有绕法 · 小米 · **问题B**：绕法。\n- 调查中 · 三星 · **问题C**：在查。\n";
        String fallbackEn = "# HachiNeo help\n\nIntro paragraph.\n\n"
            + "## Getting started\n\n1. **Step 1**: one\n2. **Step 2**: two\n3. **Step 3**: three\n4. **Step 4**: four\n\n"
            + "## The screen\n\n| Button | What it does |\n|---|---|\n"
            + "| 📁 | Files: browse |\n| >_ | Terminal: run |\n| 🌐 | Browser: view |\n"
            + "| ‹› | Palette: commands |\n| ＋ | New chat |\n| ⋯ | Expand |\n\n"
            + "## Permissions and safety\n\n| Mode | Behaviour |\n|---|---|\n| Ask | Asks |\n\n"
            + "## Known issues\n\n- Fixed · All · **Issue A**: fixed.\n- Workaround · Xiaomi · **Issue B**: bypass.\n- Investigating · Samsung · **Issue C**: looking.\n";

        String zhRaw = readRepoFileOrFallback("gateway/web/help/zh.md", fallbackZh);
        String enRaw = readRepoFileOrFallback("gateway/web/help/en.md", fallbackEn);

        HelpDocModel.HelpDoc zhDoc = HelpDocModel.parse(zhRaw, "zh-CN");
        HelpDocModel.HelpDoc enDoc = HelpDocModel.parse(enRaw, "en");

        check("zh".equals(zhDoc.lang()) && "en".equals(enDoc.lang()), "parsed doc langs zh/en");
        check(!zhDoc.title().isEmpty() && !enDoc.title().isEmpty(), "real help docs have H1 title");
        check(!zhDoc.introMarkdown().isEmpty() && !enDoc.introMarkdown().isEmpty(), "real help docs have intro");
        check(zhDoc.sections().size() == enDoc.sections().size() && zhDoc.sections().size() >= 4,
            "zh and en help docs have matching section count (" + zhDoc.sections().size() + ")");

        verifyHelpDocStructure(zhDoc, "zh");
        verifyHelpDocStructure(enDoc, "en");

        for (String lang : new String[] { "zh-Hant", "fr", "es", "ru", "ar", "ja", "ko", "id" }) {
            String raw = readRepoFileOrFallback("gateway/web/help/" + lang + ".md", fallbackEn);
            HelpDocModel.HelpDoc doc = HelpDocModel.parse(raw, lang);
            check(lang.equals(doc.lang()), "parsed doc lang " + lang);
            check(!doc.title().isEmpty() && !doc.introMarkdown().isEmpty(), "real help doc " + lang + " has title & intro");
            check(doc.sections().size() == zhDoc.sections().size(),
                "help doc " + lang + " section count matches zh (" + doc.sections().size() + ")");
            verifyHelpDocStructure(doc, lang);
        }
    }

    private static void verifyHelpDocStructure(HelpDocModel.HelpDoc doc, String label) {
        Set<String> slugs = new HashSet<>();
        int stepCount = 0;
        int legendCount = 0;
        int issueCount = 0;
        Set<String> issueKinds = new HashSet<>();
        int permTableLegendCount = 0;

        for (int i = 0; i < doc.sections().size(); i++) {
            HelpDocModel.HelpSection s = doc.sections().get(i);
            check(("h" + i).equals(s.id()), label + " section id h" + i);
            check(!s.slug().isEmpty() && slugs.add(s.slug()), label + " unique non-empty slug: " + s.slug());
            check(!s.parts().isEmpty(), label + " section has parsed parts: " + s.title());
            for (HelpDocModel.SectionPart p : s.parts()) {
                if (p.kind() == HelpDocModel.PartKind.STEPS) {
                    check(i == 0, label + " STEPS only in first section");
                    stepCount += p.steps().size();
                    for (int k = 0; k < p.steps().size(); k++) {
                        HelpDocModel.StepItem st = p.steps().get(k);
                        check(st.number() == k + 1 && !st.title().isEmpty() && !st.description().isEmpty(),
                            label + " step " + (k + 1) + " valid");
                    }
                } else if (p.kind() == HelpDocModel.PartKind.LEGEND) {
                    legendCount += p.legend().size();
                    if (s.title().contains("权限") || s.title().contains("Permissions")) permTableLegendCount++;
                    for (HelpDocModel.LegendItem li : p.legend()) {
                        check(!li.iconName().isEmpty() && li.iconName().equals(HelpDocModel.topbarIconName(li.symbol())),
                            label + " legend icon mapping for " + li.symbol());
                        check(!li.title().isEmpty(), label + " legend item title non-empty");
                    }
                } else if (p.kind() == HelpDocModel.PartKind.ISSUES) {
                    issueCount += p.issues().size();
                    for (HelpDocModel.IssueItem is : p.issues()) {
                        issueKinds.add(is.statusKind());
                        check(!is.status().isEmpty() && !is.vendor().isEmpty()
                            && !is.title().isEmpty() && !is.bodyMarkdown().isEmpty(),
                            label + " issue item fields non-empty");
                    }
                }
            }
        }
        check(stepCount >= 4, label + " has >= 4 quick-start steps, got " + stepCount);
        check(legendCount >= 6, label + " has >= 6 topbar legend items, got " + legendCount);
        check(permTableLegendCount == 0, label + " permissions table not misclassified as LEGEND");
        check(issueCount >= 3 && issueKinds.containsAll(Set.of("ok", "acc", "neutral")),
            label + " issues cover ok/acc/neutral statuses");
    }

    private static void testHelpSyntheticSlugsFencesAndParts() {
        HelpDocModel.HelpDoc empty = HelpDocModel.parse("", "zh-Hant");
        check("zh-Hant".equals(empty.lang()) && empty.title().isEmpty() && empty.sections().isEmpty(),
            "empty markdown produces empty doc with picked lang");
        check(HelpDocModel.parse(null).sections().isEmpty(), "null markdown -> empty sections");

        String md = "\uFEFF# Synthetic Help ###\r\n"
            + "Intro line.\r\n\r\n"
            + "## FAQ\r\n"
            + "1. **First**: do one\r\n"
            + "2. **Second**：do two\r\n\r\n"
            + "### Sub One ###\r\n"
            + "```markdown\r\n"
            + "## Fake Heading Inside Backticks\r\n"
            + "### Fake Subheading\r\n"
            + "1. **Fake Step**: should stay code\r\n"
            + "- Fixed · All · **Fake Issue**: should stay code\r\n"
            + "| 📁 | Fake Legend: ignored |\r\n"
            + "|---|---|\r\n"
            + "| 📁 | Fake Row: ignored |\r\n"
            + "```\r\n"
            + "~~~text\r\n"
            + "## Fake Heading Inside Tildes\r\n"
            + "~~~\r\n"
            + "1. **Second List In Sec0**: stays markdown because stepsUsed\r\n\r\n"
            + "## FAQ\r\n"
            + "1. **Not Steps**: section index 1 ignores STEPS\r\n"
            + "* Workaround · OEM · **Star Bullet**：works too\r\n\r\n"
            + "## FAQ\r\n"
            + "#### Sub Four\r\n"
            + "| Sym | Desc |\r\n|---|---|\r\n| ☰ | Menu：open drawer |\r\n| 📎 | Attach: pick file |\r\n\r\n"
            + "## !!!\r\n"
            + "Symbol-only heading 1.\r\n\r\n"
            + "## ???\r\n"
            + "Symbol-only heading 2.\r\n";

        HelpDocModel.HelpDoc doc = HelpDocModel.parse(md);
        check("Synthetic Help".equals(doc.title()), "BOM & trailing ### stripped from H1");
        check("Intro line.".equals(doc.introMarkdown()), "intro captured before first H2");
        check(doc.sections().size() == 5, "fenced ## headings did not split sections (expected 5, got " + doc.sections().size() + ")");

        // Deduplicated slugs including fallback "sec"
        check("faq".equals(doc.sections().get(0).slug()), "slug 0 == faq");
        check("faq-2".equals(doc.sections().get(1).slug()), "slug 1 == faq-2");
        check("faq-3".equals(doc.sections().get(2).slug()), "slug 2 == faq-3");
        check("sec".equals(doc.sections().get(3).slug()), "symbol-only slug 3 == sec");
        check("sec-2".equals(doc.sections().get(4).slug()), "symbol-only slug 4 == sec-2");

        // Section 0 subsections & fenced code immunity & single STEPS consumption
        HelpDocModel.HelpSection s0 = doc.sections().get(0);
        check(List.of("Sub One").equals(s0.subsections()), "subsection excludes fenced ### and strips trailing ###");
        check(s0.parts().size() == 2 && s0.parts().get(0).kind() == HelpDocModel.PartKind.STEPS
            && s0.parts().get(1).kind() == HelpDocModel.PartKind.MARKDOWN,
            "sec0 has STEPS then MARKDOWN (fenced content + second ordered list kept in MARKDOWN)");
        check(s0.parts().get(0).steps().size() == 2
            && "do one".equals(s0.parts().get(0).steps().get(0).description())
            && "do two".equals(s0.parts().get(0).steps().get(1).description()),
            "steps strip ASCII and CJK colons");
        check(s0.parts().get(1).markdown().contains("## Fake Heading Inside Backticks")
            && s0.parts().get(1).markdown().contains("## Fake Heading Inside Tildes")
            && s0.parts().get(1).markdown().contains("Second List In Sec0"),
            "fenced blocks preserved intact in MARKDOWN");

        // Section 1: no STEPS in section > 0; star-bullet issue parsed
        HelpDocModel.HelpSection s1 = doc.sections().get(1);
        check(s1.parts().size() == 2 && s1.parts().get(0).kind() == HelpDocModel.PartKind.MARKDOWN
            && s1.parts().get(1).kind() == HelpDocModel.PartKind.ISSUES,
            "sec1 ordered list stays MARKDOWN, star bullet becomes ISSUES");
        HelpDocModel.IssueItem issue = s1.parts().get(1).issues().get(0);
        check("acc".equals(issue.statusKind()) && "OEM".equals(issue.vendor())
            && "Star Bullet".equals(issue.title()) && "works too".equals(issue.bodyMarkdown()),
            "star bullet issue fields parsed");

        // Section 2: H4 subsection + LEGEND with ☰ and 📎
        HelpDocModel.HelpSection s2 = doc.sections().get(2);
        check(List.of("Sub Four").equals(s2.subsections()), "H4 captured in subsections");
        check(s2.parts().size() == 2 && s2.parts().get(1).kind() == HelpDocModel.PartKind.LEGEND,
            "legend table parsed after heading");
        List<HelpDocModel.LegendItem> leg = s2.parts().get(1).legend();
        check(leg.size() == 2 && "ic_menu".equals(leg.get(0).iconName()) && "Menu".equals(leg.get(0).title())
            && "open drawer".equals(leg.get(0).description()) && "ic_paperclip".equals(leg.get(1).iconName())
            && "Attach".equals(leg.get(1).title()) && "pick file".equals(leg.get(1).description()),
            "legend splits both fullwidth and ASCII colons");
    }

    private static void testHelpActiveSectionFilterAndFind() {
        // activeSectionIndex boundary cases
        check(HelpDocModel.activeSectionIndex(0, null) == -1, "null tops -> -1");
        check(HelpDocModel.activeSectionIndex(0, new int[0]) == -1, "empty tops -> -1");
        int[] tops = new int[] { 100, 350, 700, 1200 };
        check(HelpDocModel.activeSectionIndex(0, tops) == 0, "top scroll before first section -> 0");
        check(HelpDocModel.activeSectionIndex(100, tops) == 0, "exact first boundary -> 0");
        check(HelpDocModel.activeSectionIndex(349, tops) == 0, "just before second boundary -> 0");
        check(HelpDocModel.activeSectionIndex(350, tops) == 1, "exact second boundary -> 1");
        check(HelpDocModel.activeSectionIndex(520, tops) == 1, "mid scroll -> 1");
        check(HelpDocModel.activeSectionIndex(310, tops, 40, false) == 1, "thresholdPx shifts exact boundary");
        check(HelpDocModel.activeSectionIndex(350, tops, -50, false) == 1, "negative threshold clamped to 0");
        check(HelpDocModel.activeSectionIndex(1500, tops) == 3, "past last boundary -> last index");
        check(HelpDocModel.activeSectionIndex(0, tops, 0, true) == 3, "atBottom=true -> last index even at scrollY=0");

        HelpDocModel.HelpDoc doc = HelpDocModel.parse(
            "# Doc\n\n## Alpha Guide\nContains Shizuku tip.\n\n## Beta Notes\nMentions DroidHand.\n\n## Beta Notes\nDuplicate title.\n");

        // filterSections
        check(HelpDocModel.filterSections(null, "a").isEmpty(), "filterSections(null) -> empty");
        check(HelpDocModel.filterSections(doc, "").size() == 3, "blank query returns all sections");
        check(HelpDocModel.filterSections(doc, "  SHIZUKU ").size() == 1
            && "h0".equals(HelpDocModel.filterSections(doc, "shizuku").get(0).id()),
            "filterSections matches body text case-insensitively");
        check(HelpDocModel.filterSections(doc, "beta").size() == 2, "filterSections matches title");
        check(HelpDocModel.filterSections(doc, "nonexistent").isEmpty(), "filterSections no match -> empty");

        // findSectionIndex
        List<HelpDocModel.HelpSection> secs = doc.sections();
        check(HelpDocModel.findSectionIndex(secs, "h1") == 1, "findSectionIndex by id");
        check(HelpDocModel.findSectionIndex(secs, "#H2") == 2, "findSectionIndex by #ID case-insensitive");
        check(HelpDocModel.findSectionIndex(secs, "#beta-notes-2") == 2, "findSectionIndex by deduplicated #slug");
        check(HelpDocModel.findSectionIndex(secs, "alpha-guide") == 0, "findSectionIndex by slug");
        check(HelpDocModel.findSectionIndex(secs, "Alpha Guide") == 0, "findSectionIndex by title");
        check(HelpDocModel.findSectionIndex(secs, "missing") == -1, "findSectionIndex missing -> -1");
        check(HelpDocModel.findSectionIndex(secs, "   ") == -1, "findSectionIndex blank -> -1");
        check(HelpDocModel.findSectionIndex(null, "h0") == -1, "findSectionIndex null list -> -1");

        // Community metadata & FeedbackNudgePolicy
        check("1137344968".equals(HelpDocModel.COMMUNITY_QQ), "COMMUNITY_QQ points to HachiNeo group");
        check(HelpDocModel.COMMUNITY_CHECKIN.endsWith("/discussions/6"), "COMMUNITY_CHECKIN points to #6");
        check(FeedbackNudgePolicy.isCompletedRunEvent("run_end", false), "run_end non-aborted counts");
        check(FeedbackNudgePolicy.isCompletedRunEvent("done", false), "done non-aborted counts");
        check(!FeedbackNudgePolicy.isCompletedRunEvent("run_end", true), "aborted run does not count");
        check(!FeedbackNudgePolicy.isCompletedRunEvent("run_start", false), "run_start does not count");
        check(!FeedbackNudgePolicy.isCompletedRunEvent(null, false), "null kind does not count");
        check(FeedbackNudgePolicy.nextTurnCount(0, false, "r1", "") == 1, "turn 0 -> 1");
        check(FeedbackNudgePolicy.nextTurnCount(1, false, "r1", "r1") == 1, "duplicate runId ignored");
        check(FeedbackNudgePolicy.nextTurnCount(2, false, "r3", "r2") == 3, "turn 2 -> 3");
        check(FeedbackNudgePolicy.nextTurnCount(3, false, "r4", "r3") == 3, "caps at MIN_TURNS");
        check(FeedbackNudgePolicy.nextTurnCount(1, true, "r2", "r1") == 1, "dismissed freezes count");
        check(FeedbackNudgePolicy.nextTurnCount(-5, false, "r1", "") == 1, "negative count clamped");
        check(!FeedbackNudgePolicy.shouldShow(2, false, false, false, false, false, false, false), "hidden below 3 turns");
        check(!FeedbackNudgePolicy.shouldShow(3, true, false, false, false, false, false, false), "hidden once dismissed");
        check(!FeedbackNudgePolicy.shouldShow(3, false, true, false, false, false, false, false), "hidden when notice active");
        check(!FeedbackNudgePolicy.shouldShow(3, false, false, true, false, false, false, false), "hidden when top banner visible");
        check(!FeedbackNudgePolicy.shouldShow(3, false, false, false, true, false, false, false), "hidden on blank conversation");
        check(!FeedbackNudgePolicy.shouldShow(3, false, false, false, false, true, false, false), "hidden while loadingInitial");
        check(!FeedbackNudgePolicy.shouldShow(3, false, false, false, false, false, true, false), "hidden while liveStreaming");
        check(!FeedbackNudgePolicy.shouldShow(3, false, false, false, false, false, false, true), "hidden with pending perm");
        check(FeedbackNudgePolicy.shouldShow(3, false, false, false, false, false, false, false), "shown when idle at 3 turns");
    }

    // ── 3. ChangelogModels ────────────────────────────────────────────────

    private static void testChangelogRealDocs() throws Exception {
        String fallbackZh = "[{\"v\":\"0.2.17\",\"date\":\"2026-12-11\",\"pre\":1,\"md\":\"预发布说明。\"},"
            + "{\"v\":\"0.2.16\",\"date\":\"2026-12-11\",\"md\":\"正式版说明。\"}]";
        String fallbackEn = "[{\"v\":\"0.2.17\",\"date\":\"2026-12-11\",\"pre\":1,\"md\":\"Prerelease notes.\"},"
            + "{\"v\":\"0.2.16\",\"date\":\"2026-12-11\",\"md\":\"Stable release notes.\"}]";

        String zhRaw = readRepoFileOrFallback("gateway/web/changelog/zh.json", fallbackZh);
        String enRaw = readRepoFileOrFallback("gateway/web/changelog/en.json", fallbackEn);

        List<ChangelogModels.ReleaseEntry> zh = ChangelogModels.parseJsonOrThrow(zhRaw);
        List<ChangelogModels.ReleaseEntry> en = ChangelogModels.parseJson(enRaw);
        check(!zh.isEmpty() && zh.size() == en.size(),
            "real changelog zh/en parsed with equal count (" + zh.size() + ")");

        for (int i = 0; i < zh.size(); i++) {
            ChangelogModels.ReleaseEntry z = zh.get(i);
            ChangelogModels.ReleaseEntry e = en.get(i);
            check(!z.version().isEmpty() && !z.version().startsWith("v") && !z.date().isEmpty()
                && !z.summary().isEmpty() && !z.markdown().isEmpty(),
                "zh entry " + i + " fields valid");
            check(z.version().equals(e.version()), "zh/en entry " + i + " version aligned: " + z.version());
            check(("v" + z.version()).equals(z.displayVersion()) && z.version().equals(z.stableKey()),
                "displayVersion & stableKey for " + z.version());
        }

        int idxLatest = ChangelogModels.findVersionIndex(zh, "v" + zh.get(0).version());
        int idx17 = ChangelogModels.findVersionIndex(zh, "v0.2.17");
        int idx16 = ChangelogModels.findVersionIndex(en, "0.2.16+gitsha");
        check(idxLatest == 0 && zh.get(0).prerelease() == en.get(0).prerelease(),
            "latest changelog entry found with v-prefix and zh/en prerelease aligned");
        check(idx17 >= 0, "0.2.17 found with v-prefix");
        check(idx16 >= 0 && !en.get(idx16).prerelease(), "0.2.16 found and not prerelease");
    }

    private static void testChangelogSyntheticMalformedAndFallbacks() {
        check("zh".equals(ChangelogModels.pickDocLang("zh-CN"))
            && "en".equals(ChangelogModels.pickDocLang("zh-Hant")), "ChangelogModels.pickDocLang delegates");
        check("app/web/changelog/zh.json".equals(ChangelogModels.changelogAssetPath("zh"))
            && "app/web/changelog/en.json".equals(ChangelogModels.changelogAssetPath("fr")),
            "changelogAssetPath");

        // Tolerant parseJson on malformed inputs
        check(ChangelogModels.parseJson(null).isEmpty(), "parseJson(null) -> empty");
        check(ChangelogModels.parseJson("   ").isEmpty(), "parseJson(blank) -> empty");
        check(ChangelogModels.parseJson("{}").isEmpty(), "parseJson(object) -> empty");
        check(ChangelogModels.parseJson("[{\"v\":\"1.0\"").isEmpty(), "parseJson(truncated) -> empty");

        // Strict parseJsonOrThrow rejects invalid inputs
        checkThrowsIae(() -> ChangelogModels.parseJsonOrThrow(null), "parseJsonOrThrow(null)");
        checkThrowsIae(() -> ChangelogModels.parseJsonOrThrow(""), "parseJsonOrThrow(empty)");
        checkThrowsIae(() -> ChangelogModels.parseJsonOrThrow("{\"v\":\"1.0\"}"), "parseJsonOrThrow(non-array)");
        checkThrowsIae(() -> ChangelogModels.parseJsonOrThrow("not-json"), "parseJsonOrThrow(bad json)");

        // BOM + fallback keys (version, body, items, boolean pre, skipped empty objects, summary extraction)
        String synthetic = "\uFEFF["
            + "{},"
            + "{\"v\":\"\",\"md\":\"\"},"
            + "{\"version\":\"V1.2.3-rc1\",\"date\":\" 2026-12-01 \",\"pre\":true,\"title\":\"Big Release\","
            + "  \"body\":\"Details body\"},"
            + "{\"v\":\"1.2.2+build9\",\"date\":\"2026-11-20\",\"pre\":0,"
            + "  \"md\":\"## Heading\\n> quote\\n\\nFirst paragraph line 1\\nline 2\\n```\\ncode\\n```\\n\\nSecond para\"},"
            + "{\"v\":\"1.2.1\",\"date\":\"2026-11-10\",\"items\":[\"Alpha item\",\"   \",\"Beta item\"]},"
            + "{\"date\":\"2026-11-01\",\"md\":\"Unversioned hotfix note\"}"
            + "]";

        List<ChangelogModels.ReleaseEntry> list = ChangelogModels.parseJsonOrThrow(synthetic);
        check(list.size() == 4, "empty objects skipped, 4 valid synthetic entries parsed");

        ChangelogModels.ReleaseEntry e0 = list.get(0);
        check("1.2.3-rc1".equals(e0.version()) && "2026-12-01".equals(e0.date()) && e0.prerelease()
            && "Big Release".equals(e0.title()) && "Big Release".equals(e0.summary())
            && "Details body".equals(e0.markdown()),
            "fallback version preserves prerelease tag / body / boolean pre / explicit title summary");

        ChangelogModels.ReleaseEntry e1 = list.get(1);
        check("1.2.2".equals(e1.version()) && !e1.prerelease()
            && "First paragraph line 1 line 2".equals(e1.summary()),
            "extractSummary skips headings/quotes/fences and joins first paragraph");

        ChangelogModels.ReleaseEntry e2 = list.get(2);
        check("- Alpha item\n- Beta item".equals(e2.markdown()) && "- Alpha item - Beta item".equals(e2.summary()),
            "items array converted to markdown bullets");

        ChangelogModels.ReleaseEntry e3 = list.get(3);
        check(e3.version().isEmpty() && e3.displayVersion().isEmpty()
            && e3.stableKey().startsWith("2026-11-01#"),
            "unversioned entry stableKey fallback and empty displayVersion");
    }

    private static void testChangelogVersionNormalizationFilterAndFind() {
        check("0.2.17".equals(ChangelogModels.normalizeVersion("v0.2.17")), "normalize v0.2.17");
        check("0.2.17".equals(ChangelogModels.normalizeVersion("0.2.17+abc")), "normalize 0.2.17+abc");
        check("0.2.17-beta1".equals(ChangelogModels.normalizeVersion("V0.2.17-beta1")), "normalize preserves -beta1");
        check("0.2.17".equals(ChangelogModels.normalizeVersion("0.2.17 (36)")), "normalize 0.2.17 (36)");
        check("1.0.0".equals(ChangelogModels.normalizeVersion("  v 1.0.0\tdev ")), "normalize spaced v + tab suffix");
        check("".equals(ChangelogModels.normalizeVersion(null)), "normalize null -> empty");
        check("".equals(ChangelogModels.normalizeVersion("   ")), "normalize blank -> empty");

        check(ChangelogModels.isCurrentVersion("0.2.17", "v0.2.17+sha999"), "isCurrentVersion matches with v & +meta");
        check(ChangelogModels.isCurrentVersion("V0.2.17-beta1", "0.2.17-beta1 (36)"), "isCurrentVersion exact prerelease match");
        check(!ChangelogModels.isCurrentVersion("V0.2.17-beta1", "0.2.17-beta2"), "isCurrentVersion rejects different prerelease");
        check(!ChangelogModels.isCurrentVersion("V0.2.17-beta1", "0.2.17 (36)"), "isCurrentVersion does not conflate prerelease with stable");
        check(!ChangelogModels.isCurrentVersion("0.2.16", "0.2.17"), "isCurrentVersion rejects different version");
        check(!ChangelogModels.isCurrentVersion("", ""), "isCurrentVersion rejects empty versions");
        check(!ChangelogModels.isCurrentVersion(null, "0.2.17"), "isCurrentVersion rejects null");

        List<ChangelogModels.ReleaseEntry> entries = new ArrayList<>(ChangelogModels.parseJsonOrThrow(
            "[{\"v\":\"0.2.17\",\"date\":\"2026-12-11\",\"title\":\"Pagination\",\"md\":\"Tool pagination\"},"
            + "{\"v\":\"0.2.16\",\"date\":\"2026-12-10\",\"md\":\"Native 144Hz cutover\"}]"));
        // Add a manually constructed entry with empty searchText to verify lazy fallback matching
        entries.add(new ChangelogModels.ReleaseEntry("0.2.15", "2026-12-09", false, "", "OpenAI Bridge", "Body", ""));

        check(ChangelogModels.filterEntries(null, "0.2").isEmpty(), "filterEntries(null) -> empty");
        check(ChangelogModels.filterEntries(entries, "  ").size() == 3, "blank query returns copy of all");
        check(ChangelogModels.filterEntries(entries, "v0.2.17").size() == 1, "filterEntries matches v-prefixed version");
        check(ChangelogModels.filterEntries(entries, "2026-12-10").size() == 1, "filterEntries matches date");
        check(ChangelogModels.filterEntries(entries, "144HZ").size() == 1, "filterEntries matches markdown case-insensitively");
        check(ChangelogModels.filterEntries(entries, "openai").size() == 1,
            "filterEntries falls back when searchText is empty");
        check(ChangelogModels.filterEntries(entries, "missing-xyz").isEmpty(), "filterEntries no match -> empty");

        check(ChangelogModels.findVersionIndex(entries, "v0.2.17") == 0, "findVersionIndex 0.2.17");
        check(ChangelogModels.findVersionIndex(entries, "V0.2.16 (36)") == 1, "findVersionIndex 0.2.16 normalized");
        check(ChangelogModels.findVersionIndex(entries, "0.2.15+abc") == 2, "findVersionIndex 0.2.15 normalized");
        check(ChangelogModels.findVersionIndex(entries, "0.9.9") == -1, "findVersionIndex missing -> -1");
        check(ChangelogModels.findVersionIndex(entries, "") == -1, "findVersionIndex empty -> -1");
        check(ChangelogModels.findVersionIndex(null, "0.2.17") == -1, "findVersionIndex null -> -1");
    }

    // ── 4. SessionsPageLogic ──────────────────────────────────────────────

    private static void testSessionsFoldPersistence() {
        check("cc.sessFold".equals(SessionsPageLogic.FOLD_PREF_KEY)
            && "cc.pinFold".equals(SessionsPageLogic.LEGACY_PIN_FOLD_KEY)
            && SessionsPageLogic.DEFAULT_PAGE_LIMIT == 150
            && SessionsPageLogic.PAGE_STEP == 150,
            "SessionsPageLogic constants");

        Map<String, Boolean> parsed = SessionsPageLogic.parseFoldMap(
            "{\"today\":true,\"m:2025-10\":false,\"bad\":\"str\",\"\":true}", "1");
        check(Boolean.TRUE.equals(parsed.get("today")), "parseFoldMap reads boolean true");
        check(Boolean.FALSE.equals(parsed.get("m:2025-10")), "parseFoldMap reads boolean false");
        check(Boolean.TRUE.equals(parsed.get("pin")), "legacy cc.pinFold=1 sets pin=true when absent");
        check(!parsed.containsKey("bad") && !parsed.containsKey(""), "non-boolean and empty keys ignored");

        // Explicit pin=false in cc.sessFold takes precedence over legacy cc.pinFold="1"
        Map<String, Boolean> explicitPin = SessionsPageLogic.parseFoldMap("{\"pin\":false}", "1");
        check(Boolean.FALSE.equals(explicitPin.get("pin")), "explicit pin=false overrides legacyPinFold=1");

        // Malformed JSON falls back cleanly while still honoring legacy pin fold
        Map<String, Boolean> malformed = SessionsPageLogic.parseFoldMap("{broken", "1");
        check(malformed.size() == 1 && Boolean.TRUE.equals(malformed.get("pin")),
            "malformed cc.sessFold falls back and applies legacyPinFold");
        check(SessionsPageLogic.parseFoldMap("{broken", "0").isEmpty(),
            "malformed cc.sessFold with legacyPinFold=0 -> empty");

        // Serialize + round-trip
        check("{}".equals(SessionsPageLogic.serializeFoldMap(null)), "serializeFoldMap(null) -> {}");
        check("{}".equals(SessionsPageLogic.serializeFoldMap(Map.of())), "serializeFoldMap(empty) -> {}");
        Map<String, Boolean> dirty = new LinkedHashMap<>();
        dirty.put("pin", Boolean.TRUE);
        dirty.put("m:2025-12", Boolean.FALSE);
        dirty.put("", Boolean.TRUE);
        dirty.put("nullVal", null);
        String json = SessionsPageLogic.serializeFoldMap(dirty);
        Map<String, Boolean> rt = SessionsPageLogic.parseFoldMap(json, null);
        check(rt.size() == 2 && Boolean.TRUE.equals(rt.get("pin")) && Boolean.FALSE.equals(rt.get("m:2025-12")),
            "serializeFoldMap round-trip strips empty key and null value");

        // Default collapsed m:* vs explicit override
        check(!SessionsPageLogic.isGroupFolded(null, null) && !SessionsPageLogic.isGroupFolded(null, ""),
            "null/empty group key not folded");
        check(SessionsPageLogic.isGroupFolded(Map.of(), "m:2025-11"), "m:* groups collapsed by default");
        check(!SessionsPageLogic.isGroupFolded(Map.of(), "today")
            && !SessionsPageLogic.isGroupFolded(Map.of(), "week")
            && !SessionsPageLogic.isGroupFolded(Map.of(), "pin")
            && !SessionsPageLogic.isGroupFolded(Map.of(), "misc"),
            "non-m:* groups expanded by default");
        check(!SessionsPageLogic.isGroupFolded(rt, "m:2025-12"), "explicit false unfolds m:* group");
        check(SessionsPageLogic.isGroupFolded(rt, "pin"), "explicit true folds non-m:* group");
    }

    private static void testSessionsProjectMatchingAndColorSanitization() {
        check("/storage/emulated/0".equals(SessionsPageLogic.normalizePath("/sdcard")), "normalize /sdcard");
        check("/storage/emulated/0/work/app".equals(SessionsPageLogic.normalizePath(" /sdcard/work/app/// ")),
            "normalize /sdcard/ prefix and trailing slashes");
        check("/".equals(SessionsPageLogic.normalizePath("/")), "normalize root slash");
        check("".equals(SessionsPageLogic.normalizePath(null)), "normalize null -> empty");

        check("#1a2B3c".equals(SessionsPageLogic.sanitizeHexColor(" #1a2B3c ")), "valid #rrggbb kept");
        check("".equals(SessionsPageLogic.sanitizeHexColor("#fff")), "3-digit hex rejected");
        check("".equals(SessionsPageLogic.sanitizeHexColor("#12345g")), "non-hex char rejected");
        check("".equals(SessionsPageLogic.sanitizeHexColor("123456")), "missing # rejected");
        check("".equals(SessionsPageLogic.sanitizeHexColor("red")), "named color rejected");
        check("".equals(SessionsPageLogic.sanitizeHexColor(null)), "null color -> empty");

        SessionsPageLogic.ProjectRef pRoot = new SessionsPageLogic.ProjectRef("p-root", "", "/storage/emulated/0/work/", "#112233");
        SessionsPageLogic.ProjectRef pSub = new SessionsPageLogic.ProjectRef("p-sub", "Mobile", "/sdcard/work/mobile", "bad-color");
        SessionsPageLogic.ProjectRef pSib = new SessionsPageLogic.ProjectRef("p-sib", "App", "/sdcard/app", "#abcdef");
        check("p-root".equals(pRoot.name()) && "#112233".equals(pRoot.color()), "ProjectRef empty name defaults to id");
        check("Mobile".equals(pSub.name()) && "".equals(pSub.color()), "ProjectRef sanitizes invalid color");

        List<SessionsPageLogic.ProjectRef> projects = List.of(pRoot, pSub, pSib);
        check("p-sub".equals(SessionsPageLogic.findProjectForCwd(projects, "/storage/emulated/0/work/mobile/src").id()),
            "deepest path wins across /sdcard <-> /storage/emulated/0 alias");
        check("p-sub".equals(SessionsPageLogic.findProjectForCwd(projects, "/sdcard/work/mobile").id()),
            "exact path matches deepest project");
        check("p-root".equals(SessionsPageLogic.findProjectForCwd(projects, "/sdcard/work/other").id()),
            "parent path matches when sibling under work");
        check(SessionsPageLogic.findProjectForCwd(projects, "/storage/emulated/0/app2/src") == null,
            "path boundary prevents /app matching /app2");
        check(SessionsPageLogic.findProjectForCwd(projects, "") == null
            && SessionsPageLogic.findProjectForCwd(null, "/sdcard/app") == null,
            "empty cwd or null projects -> null");
    }

    private static void testSessionsLiveBadgePriority() {
        LiveStatusModels.PendingPermInfo perm = new LiveStatusModels.PendingPermInfo(
            "perm-1", "r-1", "Bash", "Bash", "run", "", "", "", List.of(), false, "", "", false, false, List.of());
        LiveStatusModels.BgTaskInfo bg = new LiveStatusModels.BgTaskInfo(
            "bg-1", "shell", "dev server", "", 0L, 1000L, 1000L, 0L, false);

        List<LiveStatusModels.ActiveRunInfo> runs = List.of(
            new LiveStatusModels.ActiveRunInfo("r-perm", "c1", "s-perm", "hi", "/w", "", 100L, false, false, "default", List.of(perm), List.of()),
            new LiveStatusModels.ActiveRunInfo("r-perm-idle", "c2", "s-perm-idle", "hi", "/w", "", 100L, true, false, "default", List.of(perm), List.of()),
            new LiveStatusModels.ActiveRunInfo("r-gen", "c3", "s-gen", "hi", "/w", "", 100L, false, false, "default", List.of(), List.of()),
            new LiveStatusModels.ActiveRunInfo("r-bg", "c4", "s-bg-idle", "hi", "/w", "", 100L, true, false, "default", List.of(), List.of(bg))
        );
        Map<String, List<LiveStatusModels.BgTaskInfo>> acpBg = new LinkedHashMap<>();
        acpBg.put("s-perm", List.of(bg));
        acpBg.put("s-gen", List.of(bg));
        acpBg.put("s-bg-acp", List.of(bg));
        acpBg.put("s-intr", List.of()); // empty list should NOT mark as live/busy

        List<LiveStatusModels.InterruptedRun> intr = List.of(
            new LiveStatusModels.InterruptedRun("i1", "s-perm", "x", "restart", 90L, false, false, false, List.of()),
            new LiveStatusModels.InterruptedRun("i2", "s-gen", "x", "restart", 90L, false, false, false, List.of()),
            new LiveStatusModels.InterruptedRun("i3", "s-bg-idle", "x", "restart", 90L, false, false, false, List.of()),
            new LiveStatusModels.InterruptedRun("i4", "s-bg-acp", "x", "restart", 90L, false, false, false, List.of()),
            new LiveStatusModels.InterruptedRun("i5", "s-intr", "x", "restart", 90L, false, false, false, List.of())
        );

        LiveStatusModels.LiveSnapshot snap = new LiveStatusModels.LiveSnapshot(runs, List.of(), intr, acpBg, 3, "", "", "");
        SessionsPageLogic.LiveSets live = SessionsPageLogic.LiveSets.fromSnapshot(snap);

        check(live.badgeFor("s-perm") == SessionsPageLogic.LiveBadge.WAITING_PERM && live.isLive("s-perm") && live.isBusy("s-perm"),
            "WAITING_PERM beats GENERATING, BG_TASK, INTERRUPTED");
        check(live.badgeFor("s-perm-idle") == SessionsPageLogic.LiveBadge.WAITING_PERM,
            "WAITING_PERM beats idle BG_TASK");
        check(live.badgeFor("s-gen") == SessionsPageLogic.LiveBadge.GENERATING && live.isLive("s-gen") && live.isBusy("s-gen"),
            "GENERATING beats acpBg and INTERRUPTED");
        check(live.badgeFor("s-bg-idle") == SessionsPageLogic.LiveBadge.BG_TASK && live.isLive("s-bg-idle") && live.isBusy("s-bg-idle"),
            "idle run -> BG_TASK beats INTERRUPTED");
        check(live.badgeFor("s-bg-acp") == SessionsPageLogic.LiveBadge.BG_TASK && live.isLive("s-bg-acp") && live.isBusy("s-bg-acp"),
            "non-empty acpBg -> BG_TASK beats INTERRUPTED");
        check(live.badgeFor("s-intr") == SessionsPageLogic.LiveBadge.INTERRUPTED && !live.isLive("s-intr") && !live.isBusy("s-intr"),
            "INTERRUPTED when not running/bg; empty acpBg ignored");
        check(live.badgeFor("s-none") == SessionsPageLogic.LiveBadge.NONE && live.badgeFor("") == SessionsPageLogic.LiveBadge.NONE
            && live.badgeFor(null) == SessionsPageLogic.LiveBadge.NONE,
            "unknown/empty/null sid -> NONE");
    }

    private static void testSessionsFiltersFoldedActiveAndMiscClear() {
        long nowMs = fixedMiddayMs(2026, Calendar.DECEMBER, 11);
        long[] bounds = DrawerLogic.localDayBoundaries(nowMs);
        long todayTs = bounds[0] + 3_600_000L;
        long oldMonthTs = bounds[2] - 40L * 86_400_000L;

        SessionsPageLogic.ProjectRef pApp = new SessionsPageLogic.ProjectRef("app", "MainApp", "/sdcard/app", "#3366ff");
        SessionsPageLogic.ProjectRef pUnused = new SessionsPageLogic.ProjectRef("unused", "Unused", "/sdcard/unused", "#ff0000");
        List<SessionsPageLogic.ProjectRef> projects = List.of(pApp, pUnused);

        SessionSummary sPin = new SessionSummary("s-pin", "Pinned chat", todayTs, 1000L, false, 10, "/storage/emulated/0/app");
        SessionSummary sToday = new SessionSummary("s-today", "Today chat", todayTs, 0L, false, 8, "/sdcard/other");
        SessionSummary sOldActive = new SessionSummary("s-old-active", "Old active", oldMonthTs, 0L, false, 5, "/sdcard/app/sub");
        SessionSummary sOldHidden = new SessionSummary("s-old-hidden", "Old hidden", oldMonthTs, 0L, false, 5, "/sdcard/app");
        SessionSummary sMiscFree = new SessionSummary("s-misc-free", "Misc free", todayTs, 0L, true, 2, "");
        SessionSummary sMiscRun = new SessionSummary("s-misc-run", "Misc running", todayTs, 0L, true, 2, "");
        SessionSummary sMiscBg = new SessionSummary("s-misc-bg", "Misc acpBg", todayTs, 0L, true, 2, "");
        SessionSummary sMiscIntr = new SessionSummary("s-misc-intr", "Misc interrupted", todayTs, 0L, true, 2, "");

        List<SessionSummary> base = List.of(sPin, sToday, sOldActive, sOldHidden, sMiscFree, sMiscRun, sMiscBg, sMiscIntr);
        Set<String> schedSids = Set.of("s-today");

        LiveStatusModels.BgTaskInfo bg = new LiveStatusModels.BgTaskInfo("b1", "sh", "srv", "", 0L, nowMs, nowMs, 0L, false);
        LiveStatusModels.LiveSnapshot snap = new LiveStatusModels.LiveSnapshot(
            List.of(new LiveStatusModels.ActiveRunInfo("r1", "c1", "s-misc-run", "running", "", "", nowMs, false, false, "default", List.of(), List.of())),
            List.of(),
            List.of(new LiveStatusModels.InterruptedRun("i1", "s-misc-intr", "x", "kill", nowMs, false, false, false, List.of())),
            Map.of("s-misc-bg", List.of(bg)),
            3, "", "", ""
        );
        SessionsPageLogic.LiveSets live = SessionsPageLogic.LiveSets.fromSnapshot(snap);

        // Filter chip resolution
        SessionsPageLogic.FilterResolution frAll = SessionsPageLogic.resolveFilters(base, "p:unused", live, projects, schedSids);
        check("all".equals(frAll.effectiveFilter()), "requested empty project chip falls back to all");
        List<String> chipIds = frAll.chips().stream().map(SessionsPageLogic.ChipOption::id).toList();
        check(List.of("all", "live", "pin", "none", "p:app", "sched").equals(chipIds),
            "only populated filter chips emitted, got " + chipIds);
        SessionsPageLogic.ChipOption projChip = frAll.chips().stream().filter(c -> "p:app".equals(c.id())).findFirst().orElseThrow();
        check("MainApp".equals(projChip.label()) && projChip.literalLabel(), "project chip uses literalLabel=true");

        // Each filter kind honors requestedFilter
        for (String flt : List.of("live", "pin", "none", "p:app", "sched")) {
            check(flt.equals(SessionsPageLogic.resolveFilters(base, flt, live, projects, schedSids).effectiveFilter()),
                "resolveFilters keeps valid requestedFilter: " + flt);
        }
        check(SessionsPageLogic.matchesFilter(sMiscRun, "live", live, projects, schedSids)
            && SessionsPageLogic.matchesFilter(sMiscBg, "live", live, projects, schedSids)
            && !SessionsPageLogic.matchesFilter(sMiscIntr, "live", live, projects, schedSids),
            "live filter matches running & acpBg, excludes interrupted");
        check(SessionsPageLogic.matchesFilter(sPin, "pin", live, projects, schedSids)
            && !SessionsPageLogic.matchesFilter(sToday, "pin", live, projects, schedSids),
            "pin filter");
        check(SessionsPageLogic.matchesFilter(sToday, "none", live, projects, schedSids)
            && !SessionsPageLogic.matchesFilter(sPin, "none", live, projects, schedSids),
            "none filter matches sessions outside any project");
        check(SessionsPageLogic.matchesFilter(sOldActive, "p:app", live, projects, schedSids),
            "p:<id> filter matches project subpath");
        check(SessionsPageLogic.matchesFilter(sToday, "sched", live, projects, schedSids)
            && !SessionsPageLogic.matchesFilter(sPin, "sched", live, projects, schedSids),
            "sched filter");

        // Build full view: fold pin explicitly, m:* collapsed by default, active session inside folded m:* stays visible
        Map<String, Boolean> foldMap = Map.of("pin", Boolean.TRUE);
        SessionsPageLogic.BuildResult res = SessionsPageLogic.buildSessionView(
            base, base.size(), "", "s-old-active", "all", "", null, 0, "",
            false, Set.of(), foldMap, snap, projects, schedSids, nowMs, null);

        check(res.liveCount() == 2, "liveCount counts s-misc-run + s-misc-bg");
        // Folded pin hides s-pin (not active); default-folded m:* shows ONLY s-old-active and hides s-old-hidden
        check(!res.visibleIds().contains("s-pin"), "non-active session inside folded pin hidden");
        check(res.visibleIds().contains("s-old-active"), "active session inside default-folded m:* stays visible");
        check(!res.visibleIds().contains("s-old-hidden"), "non-active sibling inside default-folded m:* hidden");
        check(res.visibleIds().contains("s-today"), "unfolded today session visible");

        // Verify active SessionRow metadata (project name/color, active flag, scheduled flag)
        SessionsPageLogic.SessionRow activeRow = null;
        SessionsPageLogic.SessionRow todayRow = null;
        SessionsPageLogic.GroupHeaderRow miscHeader = null;
        for (SessionsPageLogic.Row r : res.rows()) {
            if (r instanceof SessionsPageLogic.SessionRow sr) {
                if ("s-old-active".equals(sr.summary().id())) activeRow = sr;
                if ("s-today".equals(sr.summary().id())) todayRow = sr;
            } else if (r instanceof SessionsPageLogic.GroupHeaderRow gh && "misc".equals(gh.key())) {
                miscHeader = gh;
            }
        }
        check(activeRow != null && activeRow.active() && "MainApp".equals(activeRow.projectName())
            && "#3366ff".equals(activeRow.projectColor()) && !activeRow.scheduled(),
            "active row in folded month group carries project metadata");
        check(todayRow != null && !todayRow.active() && todayRow.scheduled(), "today row marked scheduled");

        // Misc bulk-trash eligible IDs skip active runs & acpBg, keep free & interrupted
        check(List.of("s-misc-free", "s-misc-intr").equals(res.clearableMiscIds()),
            "clearableMiscIds skips active run & acpBg, keeps free & interrupted: " + res.clearableMiscIds());
        check(miscHeader != null && miscHeader.showClearMisc(), "misc header shows clear button when not selecting");

        // In selecting mode, misc clear button is hidden
        SessionsPageLogic.BuildResult selRes = SessionsPageLogic.buildSessionView(
            base, base.size(), "", "s-old-active", "all", "", null, 0, "",
            true, Set.of("s-today"), foldMap, snap, projects, schedSids, nowMs, null);
        boolean clearInSel = selRes.rows().stream()
            .anyMatch(r -> r instanceof SessionsPageLogic.GroupHeaderRow gh && "misc".equals(gh.key()) && gh.showClearMisc());
        check(!clearInSel, "misc header hides clear button in selecting mode");

        // Direct eligibleMiscIds also rejects pinned even if misc=true
        SessionSummary pinnedMisc = new SessionSummary("s-pm", "pm", todayTs, 500L, true, 1, "");
        check(SessionsPageLogic.eligibleMiscIds(List.of(pinnedMisc, sMiscFree, sMiscRun, sMiscBg),
            List.of("s-pm", "s-misc-free", "s-misc-run", "s-misc-bg"), live).equals(List.of("s-misc-free")),
            "eligibleMiscIds excludes pinned, active run, and acpBg");
    }

    private static void testSessionsPinPreviewAndShortStamp() {
        long nowMs = fixedMiddayMs(2026, Calendar.DECEMBER, 11);
        long todayTs = DrawerLogic.localDayBoundaries(nowMs)[0] + 1000L;
        List<SessionSummary> base = new ArrayList<>();
        for (int i = 0; i < 10; i++) base.add(new SessionSummary("p" + i, "pin " + i, todayTs - i, 1000L - i, false, 1, ""));
        base.add(new SessionSummary("t0", "today", todayTs, 0L, false, 1, ""));
        LiveStatusModels.LiveSnapshot empty = LiveStatusModels.LiveSnapshot.EMPTY;

        // 默认：置顶 10 条只列前 5 条 + 「还有 5 个」；当前会话排在第 8 条时额外保留
        SessionsPageLogic.BuildResult res = SessionsPageLogic.buildSessionView(base, base.size(), "", "p7", "all", "", null, 0, "",
            false, Set.of(), Map.of(), empty, List.of(), Set.of(), nowMs, null);
        List<String> pinShown = res.visibleIds().stream().filter(id -> id.startsWith("p")).toList();
        check(List.of("p0", "p1", "p2", "p3", "p4", "p7").equals(pinShown), "pin preview keeps first 5 + active: " + pinShown);
        SessionsPageLogic.ExpandRow ex = res.rows().stream().filter(r -> r instanceof SessionsPageLogic.ExpandRow)
            .map(r -> (SessionsPageLogic.ExpandRow) r).findFirst().orElse(null);
        check(ex != null && ex.hidden() == 4 && !ex.expanded() && SessionsListShape.PIN_EXPAND_KEY.equals(ex.toggleKey()),
            "collapsed pin group emits ExpandRow(hidden=4)");
        check(res.rows().stream().noneMatch(r -> r instanceof SessionsPageLogic.TipRow), "footer tip row removed");

        // 展开后全列，尾部给「收起」
        SessionsPageLogic.BuildResult open = SessionsPageLogic.buildSessionView(base, base.size(), "", "", "all", "", null, 0, "",
            false, Set.of(), Map.of(SessionsListShape.PIN_EXPAND_KEY, Boolean.TRUE), empty, List.of(), Set.of(), nowMs, null);
        check(open.visibleIds().stream().filter(id -> id.startsWith("p")).count() == 10
                && open.rows().stream().anyMatch(r -> r instanceof SessionsPageLogic.ExpandRow er && er.expanded() && er.hidden() == 0),
            "expanded pin group lists all 10 and offers collapse");

        // 多选 / 筛选置顶时不裁剪，全选不会漏
        SessionsPageLogic.BuildResult sel = SessionsPageLogic.buildSessionView(base, base.size(), "", "", "all", "", null, 0, "",
            true, Set.of(), Map.of(), empty, List.of(), Set.of(), nowMs, null);
        SessionsPageLogic.BuildResult pinF = SessionsPageLogic.buildSessionView(base, base.size(), "", "", "pin", "", null, 0, "",
            false, Set.of(), Map.of(), empty, List.of(), Set.of(), nowMs, null);
        check(sel.visibleIds().size() == 11 && pinF.visibleIds().size() == 10
                && sel.rows().stream().noneMatch(r -> r instanceof SessionsPageLogic.ExpandRow)
                && pinF.rows().stream().noneMatch(r -> r instanceof SessionsPageLogic.ExpandRow),
            "selecting mode and pin filter never trim");
        check(SessionsListShape.pinCap("pin", 6, false, false, "all", Map.of()) == SessionsListShape.NO_TRIM
                && SessionsListShape.pinCap("pin", 7, false, false, "all", Map.of()) == SessionsListShape.PIN_PREVIEW
                && SessionsListShape.pinCap("pin", 7, true, false, false, "all", Map.of()) == SessionsListShape.NO_TRIM
                && SessionsListShape.pinCap("pin", 8, true, false, false, "all", Map.of()) == SessionsListShape.PIN_PREVIEW
                && SessionsListShape.pinCap("today", 50, false, false, "all", Map.of()) == SessionsListShape.NO_TRIM
                && SessionsListShape.pinCap("pin", 50, true, false, "all", Map.of()) == SessionsListShape.NO_TRIM,
            "pinCap: <=6 no trim, 7 with active beyond preview no trim, 7+ trims, only pin group, folded no trim");
        // 7 条置顶且当前会话是第 7 条时，不出现只藏 1 条的「还有 1 个」
        List<SessionSummary> sevenPins = new ArrayList<>(base.subList(0, 7));
        SessionsPageLogic.BuildResult noOneMore = SessionsPageLogic.buildSessionView(sevenPins, sevenPins.size(), "", "p6", "all", "", null, 0, "",
            false, Set.of(), Map.of(), empty, List.of(), Set.of(), nowMs, null);
        check(noOneMore.visibleIds().size() == 7 && noOneMore.rows().stream().noneMatch(r -> r instanceof SessionsPageLogic.ExpandRow),
            "7 pinned with active at index 6 shows all 7 instead of hiding 1");

        // 行尾短时间：当天 时:分，今年 月-日，往年 年-月-日
        Calendar c = Calendar.getInstance(); c.setTimeInMillis(nowMs); c.set(Calendar.HOUR_OF_DAY, 3); c.set(Calendar.MINUTE, 40);
        check("03:40".equals(SessionsListShape.formatShortStamp(c.getTimeInMillis(), nowMs)), "short stamp today -> HH:mm");
        c.set(2026, Calendar.MARCH, 2);
        check("03-02".equals(SessionsListShape.formatShortStamp(c.getTimeInMillis(), nowMs)), "short stamp this year -> MM-dd");
        c.set(2025, Calendar.JULY, 9);
        check("2025-07-09".equals(SessionsListShape.formatShortStamp(c.getTimeInMillis(), nowMs)), "short stamp older -> yyyy-MM-dd");
        check("—".equals(SessionsListShape.formatShortStamp(0L, nowMs)) && "2025-07-09 03:40".equals(SessionsListShape.formatStamp(c.getTimeInMillis(), nowMs)),
            "short stamp zero -> dash; full stamp keeps year for older");
    }

    private static void testSessionsPaginationSearchAndSelectionPruning() {
        long nowMs = fixedMiddayMs(2026, Calendar.DECEMBER, 11);
        long[] bounds = DrawerLogic.localDayBoundaries(nowMs);
        long todayTs = bounds[0] + 1000L;

        List<SessionSummary> base = List.of(
            new SessionSummary("s1", "Alpha Fix", todayTs, 100L, false, 4, "/sdcard/p1"),
            new SessionSummary("s2", "Beta Feature", todayTs, 0L, false, 4, "/sdcard/p1"),
            new SessionSummary("s3", "Alpha Notes", todayTs, 0L, false, 4, "/sdcard/p2")
        );
        // 1 unsaved live run merged in -> all.size() = 4, total = 320 + 1 = 321, rem = 317 -> LoadMore(317, 150)
        LiveStatusModels.LiveSnapshot snap = new LiveStatusModels.LiveSnapshot(
            List.of(new LiveStatusModels.ActiveRunInfo("r-new", "c", "s-live-new", "Brand new run", "/sdcard/p1", "", todayTs, false, false, "default", List.of(), List.of())),
            List.of(), List.of(), Map.of(), 3, "", "", ""
        );
        SessionsPageLogic.BuildResult paged = SessionsPageLogic.buildSessionView(
            base, 320, "net glitch", "", "all", "", null, 0, "",
            false, Set.of(), Map.of(), snap, List.of(), Set.of(), nowMs, null);
        check(paged.shownTotal() == 4 && paged.totalCount() == 321 && paged.remaining() == 317,
            "pagination totals account for merged unsaved live run");
        check(paged.rows().get(0) instanceof SessionsPageLogic.BannerRow br && "sess-stale".equals(br.id()),
            "stale load error banner prepended when sessions non-empty");
        SessionsPageLogic.LoadMoreRow lm = paged.rows().stream()
            .filter(r -> r instanceof SessionsPageLogic.LoadMoreRow)
            .map(r -> (SessionsPageLogic.LoadMoreRow) r).findFirst().orElse(null);
        check(lm != null && lm.remaining() == 317 && lm.nextStep() == 150 && "footer:load-more".equals(lm.stableId()),
            "LoadMoreRow clamps nextStep to PAGE_STEP=150");

        // Remaining < 150 -> nextStep == remaining
        SessionsPageLogic.BuildResult tailPage = SessionsPageLogic.buildSessionView(
            base, 45, "", "", "all", "", null, 0, "",
            false, Set.of(), Map.of(), LiveStatusModels.LiveSnapshot.EMPTY, List.of(), Set.of(), nowMs, null);
        SessionsPageLogic.LoadMoreRow lmTail = tailPage.rows().stream()
            .filter(r -> r instanceof SessionsPageLogic.LoadMoreRow)
            .map(r -> (SessionsPageLogic.LoadMoreRow) r).findFirst().orElse(null);
        check(lmTail != null && lmTail.remaining() == 42 && lmTail.nextStep() == 42,
            "LoadMoreRow uses exact remaining when < 150");

        // Empty list with/without load error
        SessionsPageLogic.BuildResult emptyErr = SessionsPageLogic.buildSessionView(
            List.of(), 0, "timeout", "", "all", "", null, 0, "",
            false, Set.of(), Map.of(), null, List.of(), Set.of(), nowMs, null);
        check(emptyErr.rows().size() == 1 && emptyErr.rows().get(0) instanceof SessionsPageLogic.BannerRow bErr
            && "sess-err".equals(bErr.id()) && "retry-sessions".equals(bErr.actionKey()),
            "empty list with loadErr emits sess-err banner");
        SessionsPageLogic.BuildResult emptyOk = SessionsPageLogic.buildSessionView(
            List.of(), 0, "", "", "all", "", null, 0, "",
            false, Set.of(), Map.of(), null, List.of(), Set.of(), nowMs, null);
        check(emptyOk.rows().size() == 1 && emptyOk.rows().get(0) instanceof SessionsPageLogic.EmptyRow er
            && "sess-empty".equals(er.id()),
            "empty list without error emits sess-empty row");

        // Search local title fallback while searchHits == null (with active pin filter)
        SessionsPageLogic.BuildResult localSearch = SessionsPageLogic.buildSessionView(
            base, 3, "", "", "pin", "alpha", null, 0, "",
            true, Set.of("s1", "s3"), Map.of(), null, List.of(), Set.of(), nowMs, null);
        check(localSearch.rows().get(0) instanceof SessionsPageLogic.BannerRow bSearch && "searching".equals(bSearch.id()),
            "pending search emits searching info banner");
        check(List.of("s1").equals(localSearch.visibleIds()),
            "local title fallback respects active filter chip (s1 pinned, s3 excluded)");

        // Server search hits with filter, cap tip, and selection state
        List<DrawerModels.SearchHit> hits = List.of(
            new DrawerModels.SearchHit("s1", "Alpha Fix", "matched ...alpha...", 3, true, todayTs, 0L, 4, "/sdcard/p1"),
            new DrawerModels.SearchHit("s2", "Beta Feature", "alpha in body", 1, false, todayTs, 0L, 4, "/sdcard/p1")
        );
        SessionsPageLogic.BuildResult hitPin = SessionsPageLogic.buildSessionView(
            base, 3, "", "s1", "pin", "alpha", hits, 12, "",
            true, Set.of("s1", "s2"), Map.of(), null, List.of(), Set.of(), nowMs, null);
        check(List.of("s1").equals(hitPin.visibleIds()),
            "server search uses baseSessions byId so pinned s1 passes pin filter even if hit.pinned==0");
        SessionsPageLogic.SessionRow hitRow = (SessionsPageLogic.SessionRow) hitPin.rows().get(0);
        check("matched ...alpha...".equals(hitRow.snippet()) && hitRow.hitCount() == 3 && "alpha".equals(hitRow.query())
            && hitRow.selected() && hitRow.active(),
            "search SessionRow carries snippet, hitCount, query, selected, active");
        check(hitPin.rows().get(1) instanceof SessionsPageLogic.TipRow tr && "search-cap".equals(tr.id()),
            "searchTotal > hits.size() appends search-cap TipRow");

        // Search empty & search error
        SessionsPageLogic.BuildResult hitNone = SessionsPageLogic.buildSessionView(
            base, 3, "", "", "all", "zzz", List.of(), 0, "500",
            false, Set.of(), Map.of(), null, List.of(), Set.of(), nowMs, null);
        check(hitNone.rows().size() == 2
            && hitNone.rows().get(0) instanceof SessionsPageLogic.BannerRow se && "search-err".equals(se.id())
            && hitNone.rows().get(1) instanceof SessionsPageLogic.EmptyRow sn && "search-none".equals(sn.id()),
            "search error banner + search-none empty row");

        // Selection pruning preserves order and drops invisible IDs
        Set<String> selected = new LinkedHashSet<>(List.of("s3", "s1", "s2", "gone"));
        Set<String> pruned = SessionsPageLogic.pruneSelection(selected, List.of("s1", "s3"));
        check(List.of("s3", "s1").equals(new ArrayList<>(pruned)), "pruneSelection keeps visible IDs in original order");
        check(SessionsPageLogic.pruneSelection(null, List.of("s1")).isEmpty()
            && SessionsPageLogic.pruneSelection(selected, List.of()).isEmpty(),
            "pruneSelection null/empty safe");
    }

    private static void testSessionsImportParsingTrashAndHelpers() {
        // 200 OK with titleWarning
        SessionsPageLogic.ImportResult ok = SessionsPageLogic.parseImportResponse(
            200, "{\"ok\":true,\"imported\":[\"a\",\"b\"],\"skipped\":[\"c\"],\"titleWarning\":true}", "");
        check(ok.ok() && List.of("a", "b").equals(ok.imported()) && List.of("c").equals(ok.skipped())
            && ok.titleWarning() && ok.error().isEmpty(),
            "parseImportResponse 200 ok + titleWarning");

        // 200 OK with ok:false and partial imported
        SessionsPageLogic.ImportResult softFail = SessionsPageLogic.parseImportResponse(
            200, "{\"ok\":false,\"imported\":[\"a\"],\"skipped\":[\"b\"],\"message\":\"zip limit\"}", "");
        check(!softFail.ok() && List.of("a").equals(softFail.imported()) && List.of("b").equals(softFail.skipped())
            && !softFail.titleWarning() && "zip limit".equals(softFail.error()),
            "parseImportResponse 200 ok:false preserves partial imported & message");

        // 500 error with partial imported & error field
        SessionsPageLogic.ImportResult partialErr = SessionsPageLogic.parseImportResponse(
            500, "{\"imported\":[\"a1\"],\"error\":\"disk full\"}", "HTTP 500");
        check(!partialErr.ok() && List.of("a1").equals(partialErr.imported()) && "disk full".equals(partialErr.error()),
            "parseImportResponse 500 preserves partial imported & error");

        // Malformed JSON on non-2xx uses transportError; on 200 uses exception message; non-object uses fallback
        SessionsPageLogic.ImportResult bad502 = SessionsPageLogic.parseImportResponse(502, "<html>bad</html>", "Bad Gateway");
        check(!bad502.ok() && bad502.imported().isEmpty() && "Bad Gateway".equals(bad502.error()),
            "parseImportResponse non-2xx malformed JSON -> transportError");
        SessionsPageLogic.ImportResult bad200 = SessionsPageLogic.parseImportResponse(200, "{broken", "");
        check(!bad200.ok() && !bad200.error().isEmpty(), "parseImportResponse 200 malformed JSON -> ok=false");
        SessionsPageLogic.ImportResult arrBody = SessionsPageLogic.parseImportResponse(200, "[]", "");
        check(!arrBody.ok() && "导入失败".equals(arrBody.error()), "parseImportResponse non-object JSON -> default fallback");

        // Trash rows
        List<SessionsPageLogic.Row> emptyTrash = SessionsPageLogic.buildTrashRows(List.of(), "", Set.of(), null);
        check(emptyTrash.size() == 1 && emptyTrash.get(0) instanceof SessionsPageLogic.EmptyRow te
            && "trash-empty".equals(te.id()), "empty trash -> EmptyRow");
        List<SessionsPageLogic.Row> errEmptyTrash = SessionsPageLogic.buildTrashRows(List.of(), "IO error", Set.of(), null);
        check(errEmptyTrash.size() == 1 && errEmptyTrash.get(0) instanceof SessionsPageLogic.BannerRow tb
            && "trash-err".equals(tb.id()) && "retry-trash".equals(tb.actionKey()),
            "empty trash with err -> single BannerRow without EmptyRow");
        List<DrawerModels.TrashItem> tItems = List.of(
            new DrawerModels.TrashItem("t1", "Old chat", 1000L, 2048L, false),
            new DrawerModels.TrashItem("t2", "Restoring chat", 2000L, 4096L, true)
        );
        List<SessionsPageLogic.Row> trashRows = SessionsPageLogic.buildTrashRows(tItems, "stale", Set.of("t2"), null);
        check(trashRows.size() == 3
            && trashRows.get(0) instanceof SessionsPageLogic.BannerRow
            && trashRows.get(1) instanceof SessionsPageLogic.TrashRow tr1 && !tr1.restoring() && "trash:t1".equals(tr1.stableId())
            && trashRows.get(2) instanceof SessionsPageLogic.TrashRow tr2 && tr2.restoring() && "trash:t2".equals(tr2.stableId()),
            "trash rows include banner + restoring state + stableId");

        // Pure utility helpers
        check(Set.of("s1", "s2").equals(SessionsPageLogic.parseSchedSids("{\"sids\":[\"s1\",\"s2\",\"\"]}")),
            "parseSchedSids valid");
        check(SessionsPageLogic.parseSchedSids("{bad").isEmpty() && SessionsPageLogic.parseSchedSids("").isEmpty(),
            "parseSchedSids malformed/empty -> empty");
        check("".equals(SessionsPageLogic.formatSize(0L)) && "512 B".equals(SessionsPageLogic.formatSize(512L))
            && "1.5 KB".equals(SessionsPageLogic.formatSize(1536L))
            && "2.0 MB".equals(SessionsPageLogic.formatSize(2L * 1048576L)),
            "formatSize units");
        check("just".equals(SessionsPageLogic.relativeTimeParts(900_000L, 930_000L).unit())
            && "min".equals(SessionsPageLogic.relativeTimeParts(800_000L, 980_000L).unit())
            && "hour".equals(SessionsPageLogic.relativeTimeParts(0L, 7_200_000L).unit())
            && "day".equals(SessionsPageLogic.relativeTimeParts(0L, 172_800_000L).unit())
            && "date".equals(SessionsPageLogic.relativeTimeParts(0L, 3_000_000_000L).unit()),
            "relativeTimeParts buckets");
        List<int[]> ranges = SessionsPageLogic.findMatchRanges("Foo bar foo", "FOO");
        check(ranges.size() == 2 && ranges.get(0)[0] == 0 && ranges.get(0)[1] == 3
            && ranges.get(1)[0] == 8 && ranges.get(1)[1] == 11,
            "findMatchRanges case-insensitive spans");
        check("a.zip".equals(SessionsPageLogic.baseNameOf("/sdcard/dl/a.zip"))
            && "sessions.zip".equals(SessionsPageLogic.baseNameOf(""))
            && "/sdcard/dl".equals(SessionsPageLogic.parentDirOf("/sdcard/dl/a.zip")),
            "baseNameOf & parentDirOf");
    }

    private static long fixedMiddayMs(int year, int month, int day) {
        Calendar c = Calendar.getInstance();
        c.clear();
        c.set(year, month, day, 12, 0, 0);
        return c.getTimeInMillis();
    }
}
