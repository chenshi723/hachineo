package ha.chi.neo.ui.model;

import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.function.BiFunction;
import java.util.function.IntFunction;

/**
 * Wave 3 pure-JVM regression tests for ProjectModels, SchedModels, UsageModels,
 * EnergyModels, ExtCoreModels, and ExtManageModels (zero android.* / androidx.* / org.json.* imports).
 */
public final class CenterPagesWave3Test {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkClose(double actual, double expected, double eps, String msg) {
        if (Math.abs(actual - expected) > eps) {
            throw new AssertionError("FAIL: " + msg + " (expected " + expected + ", got " + actual + ")");
        }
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

    private static long utcMs(int year, int month1, int day, int hour, int min) {
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        c.clear();
        c.set(year, month1 - 1, day, hour, min, 0);
        return c.getTimeInMillis();
    }

    public static void main(String[] args) {
        // 1. ProjectModels
        testProjectListAndDetailParsing();
        testProjectInstrMemoryModelsAndSchedBrief();
        testProjectHelpersPatchesCreateAndMerge();

        // 2. SchedModels & SchedRunPolicy (R-129)
        testSchedListDetailPreviewAndCatalogParsing();
        testSchedAllSixFreqModesAndFormatFreq();
        testSchedValidationDirtyPayloadExportCostAndModel();
        testSchedRunPolicyAndFormSession();

        // 3. UsageModels
        testUsageQuarterBucketingTzAndSignature();
        testUsageMonthStatsHeatmapPartialAndAggregates();
        testUsageLoginStatusMultiGroupAndWindows();
        testUsageBillingNiceStepCsvBomAndFormatters();

        // 4. EnergyModels
        testEnergyReportAndSystemParsing();
        testEnergyGapSplittingChargingBandsAndLabels();

        // 5. ExtCoreModels
        testExtCoreModulesDisambiguationChainAndUsedBy();
        testExtCoreComponentsPollStorageAndPurge();
        testExtCoreGhAuthPluginsAndSkills();

        // 6. ExtManageModels
        testExtManageCommandsDualScopesValidationAndPayloads();
        testExtManageMcpParsingFilteringAndKvSplit();
        testExtManageMcpLanLoopbackGuardsAndSecretPreservation();

        System.out.println("PASS CenterPagesWave3Test (" + passed + " assertions)");
    }

    // ── 1. ProjectModels ──────────────────────────────────────────────────

    private static void testProjectListAndDetailParsing() {
        String listJson = "{"
            + "\"workspace\":\"/data/home/workspace\","
            + "\"colors\":[\"#c96442\",\"invalid\",\"#2F6AA8\",\"#fff\"],"
            + "\"projects\":["
            + "  {\"id\":\"p1\",\"name\":\"HachiNeo\",\"path\":\"/ws/HachiNeo\",\"color\":\"#c96442\","
            + "   \"provider\":\"antigravity\",\"model\":\"claude-opus-4-6\",\"effort\":\"high\",\"perm\":\"acceptEdits\","
            + "   \"created\":1700000000123.7,\"exists\":true,\"sessions\":12,\"lastAt\":1700005000999.4,\"memory\":3},"
            + "  {\"id\":\"p2\",\"name\":\"Ghost\",\"path\":\"/ws/ghost\",\"color\":\"bad-hex\","
            + "   \"created\":1700000001000,\"exists\":false,\"sessions\":-4,\"lastAt\":0,\"memory\":-1},"
            + "  {\"id\":\"\",\"name\":\"SkipMe\"}"
            + "]}";
        ProjectModels.ProjectsListData list = ProjectModels.parseProjectsList(listJson);
        check("/data/home/workspace".equals(list.workspace()), "workspace parsed");
        check(List.of("#c96442", "#2F6AA8").equals(list.colors()), "valid hex colors kept, invalid dropped");
        check(list.projects().size() == 2, "empty-id project skipped");

        ProjectModels.ProjectSummary p1 = list.projects().get(0);
        check("p1".equals(p1.id()) && "HachiNeo".equals(p1.name()) && "/ws/HachiNeo".equals(p1.path())
            && "#c96442".equals(p1.color()) && "antigravity".equals(p1.provider())
            && "claude-opus-4-6".equals(p1.model()) && "high".equals(p1.effort()) && "acceptEdits".equals(p1.perm())
            && p1.created() == 1700000000123L && p1.lastAt() == 1700005000999L
            && p1.exists() && p1.sessions() == 12 && p1.memory() == 3,
            "p1 full summary fields");
        check(p1.activityTime() == 1700005000999L, "activityTime prefers lastAt when > 0");

        ProjectModels.ProjectSummary p2 = list.projects().get(1);
        check("".equals(p2.color()) && !p2.exists() && p2.sessions() == 0 && p2.memory() == 0
            && p2.activityTime() == 1700000001000L,
            "p2 clamps negatives, sanitizes bad color, activityTime falls back to created");

        ProjectModels.ProjectsListData emptyColors = ProjectModels.parseProjectsList("{\"colors\":[\"nope\"]}");
        check(ProjectModels.DEFAULT_COLORS.equals(emptyColors.colors()), "invalid colors fall back to DEFAULT_COLORS");

        String detailJson = "{"
            + "\"project\":{\"id\":\"p1\",\"name\":\"HachiNeo\",\"path\":\"/ws/HachiNeo/\",\"color\":\"#3d7a2a\"},"
            + "\"sessions\":["
            + "  {\"id\":\"s1\",\"title\":\"Fix tests\",\"mtime\":1700002000000,\"pinned\":true},"
            + "  {\"id\":\"s2\",\"title\":\"Pinned ts\",\"mtime\":1700001000000,\"pinned\":1700001500000},"
            + "  {\"id\":\"s3\",\"title\":\"Unpinned\",\"mtime\":1700000500000,\"pinned\":false},"
            + "  {\"id\":\"\",\"title\":\"Skip\"}"
            + "],"
            + "\"files\":["
            + "  {\"name\":\".mcp.json\",\"dir\":false,\"size\":256,\"kind\":\"config\"},"
            + "  {\"name\":\"src\",\"dir\":true,\"size\":0,\"kind\":\"dir\"},"
            + "  {\"name\":\"\",\"dir\":false}"
            + "],"
            + "\"mcp\":[\"droidhand\",\"\",\"github\"],"
            + "\"memory\":[{\"file\":\"MEMORY.md\",\"name\":\"Index\",\"isIndex\":true,\"size\":120,\"mtime\":1700003000000}]"
            + "}";
        ProjectModels.ProjectDetail detail = ProjectModels.parseProjectDetail(detailJson);
        check("p1".equals(detail.project().id()) && "/ws/HachiNeo/.mcp.json".equals(detail.mcpFile()),
            "detail project and joined mcpFile strip trailing slash");
        check(detail.sessions().size() == 3
            && detail.sessions().get(0).pinned() == 1L
            && detail.sessions().get(1).pinned() == 1700001500000L
            && detail.sessions().get(2).pinned() == 0L,
            "detail sessions parse boolean and timestamp pinned");
        check(detail.files().size() == 2 && !detail.files().get(0).dir() && detail.files().get(1).dir(),
            "detail files parsed");
        check(List.of("droidhand", "github").equals(detail.mcpServers()), "detail mcpServers parsed");
        check(detail.memoryCount() == 1 && detail.memory().get(0).isIndex(), "detail memory parsed");
        check(detail.hasMcpFile(), "hasMcpFile true with mcpServers");

        // hasMcpFile detects non-dir .mcp.json even with empty mcpServers, ignores directory named .mcp.json
        ProjectModels.ProjectDetail fileOnlyMcp = ProjectModels.parseProjectDetail(
            "{\"project\":{\"id\":\"p1\",\"path\":\"/a\"},\"files\":[{\"name\":\".mcp.json\",\"dir\":false}]}");
        check(fileOnlyMcp.hasMcpFile(), "hasMcpFile true via .mcp.json file");
        ProjectModels.ProjectDetail dirNamedMcp = ProjectModels.parseProjectDetail(
            "{\"project\":{\"id\":\"p1\",\"path\":\"/a\"},\"files\":[{\"name\":\".mcp.json\",\"dir\":true}]}");
        check(!dirNamedMcp.hasMcpFile(), "hasMcpFile false when .mcp.json is a directory");

        ProjectModels.ProjectSummary updatedProj = detail.project().mergePatched(
            new ProjectModels.ProjectSummary("", "Renamed", "", "#2f6aa8", "claude", "opus", "high", "plan", 0, true, 0, 0, 0));
        check("Renamed".equals(detail.withProject(updatedProj).project().name()), "withProject swaps project");

        checkThrowsIae(() -> ProjectModels.parseProjectsList("{bad"), "malformed JSON throws IAE");
    }

    private static void testProjectInstrMemoryModelsAndSchedBrief() {
        ProjectModels.ProjectInstr instr1 = ProjectModels.parseProjectInstr(
            "{\"text\":\"Use Java 17\",\"path\":\"/ws/p1/CLAUDE.md\",\"exists\":true}", "/ws/ignored");
        check("Use Java 17".equals(instr1.text()) && "/ws/p1/CLAUDE.md".equals(instr1.path())
            && instr1.exists() && !instr1.hasError(), "parseProjectInstr explicit path");

        ProjectModels.ProjectInstr instrFallback = ProjectModels.parseProjectInstr(
            "{\"text\":\"\",\"exists\":false}", "/ws/p1/");
        check("/ws/p1/GEMINI.md".equals(instrFallback.path()) && !instrFallback.exists(),
            "parseProjectInstr fallback path joins GEMINI.md");
        check(new ProjectModels.ProjectInstr("", "", false, "read denied").hasError(), "ProjectInstr.hasError");

        List<ProjectModels.MemoryEntry> memList = ProjectModels.parseMemoryList(
            "{\"files\":["
            + "{\"file\":\"MEMORY.md\",\"name\":\"Index\",\"isIndex\":true,\"size\":400,\"mtime\":1700000001000},"
            + "{\"file\":\"prefs.md\",\"name\":\"Prefs\",\"isIndex\":false,\"size\":80,\"mtime\":1700000002000},"
            + "{\"file\":\"\",\"name\":\"Skip\"}"
            + "]}");
        check(memList.size() == 2 && memList.get(0).isIndex() && "prefs.md".equals(memList.get(1).file()),
            "parseMemoryList parses entries and skips empty file");

        ProjectModels.MemoryContent memContent = ProjectModels.parseMemoryContent(
            "{\"file\":\"prefs.md\",\"name\":\"Prefs\",\"isIndex\":false,\"size\":24,\"mtime\":1700000002000,\"text\":\"Always run tests\"}");
        check("prefs.md".equals(memContent.file()) && "Always run tests".equals(memContent.text())
            && memContent.size() == 24L && !memContent.isIndex(), "parseMemoryContent parses all fields");

        String modelsJson = "{"
            + "\"provider\":\"claude\",\"listProvider\":\"claude\",\"globalProvider\":\"antigravity\","
            + "\"providers\":["
            + "  {\"id\":\"claude\",\"label\":\"克劳德\",\"labelEn\":\"Claude\",\"usable\":true,\"hidden\":false,\"defaultModel\":\"claude-sonnet-4-5\"},"
            + "  {\"id\":\"hiddenP\",\"label\":\"Hidden\",\"usable\":true,\"hidden\":true},"
            + "  {\"id\":\"brokenP\",\"label\":\"Broken\",\"usable\":false,\"hidden\":false},"
            + "  {\"id\":\"\"}"
            + "],"
            + "\"models\":["
            + "  {\"id\":\"claude-sonnet-4-5-20250929\",\"name\":\"Sonnet\"},"
            + "  {\"id\":\"gpt-5\"}"
            + "],"
            + "\"effortLevels\":[\"low\",\"high\"]"
            + "}";
        ProjectModels.ProviderModelsOption opt = ProjectModels.parseProviderModels(modelsJson);
        check("claude".equals(opt.provider()) && "antigravity".equals(opt.globalProvider()), "provider metadata");
        check(opt.usableProviders().size() == 1 && "claude".equals(opt.usableProviders().get(0).id()),
            "usableProviders excludes hidden and unusable");
        check("Claude".equals(opt.providerLabel("claude", true))
            && "克劳德".equals(opt.providerLabel("claude", false))
            && "unknown".equals(opt.providerLabel("unknown", true))
            && "".equals(opt.providerLabel("", true)),
            "providerLabel localization and fallback");
        check(opt.models().size() == 2 && "Sonnet 4.5".equals(opt.models().get(0).displayName())
            && "gpt-5".equals(opt.models().get(1).displayName()),
            "ModelChoice.displayName pretty-formats Claude models");
        check(List.of("low", "high").equals(opt.effectiveEffortLevels()), "custom effortLevels preserved");
        check(ProjectModels.DEFAULT_EFFORT_LEVELS.equals(
            ProjectModels.parseProviderModels("{}").effectiveEffortLevels()),
            "empty effortLevels fall back to DEFAULT_EFFORT_LEVELS");

        ProjectModels.SchedBriefData brief = ProjectModels.parseSchedBrief(
            "{\"tasks\":["
            + "{\"id\":\"t1\",\"name\":\"Daily\",\"projectId\":\"p1\",\"on\":true,"
            + " \"freq\":{\"kind\":\"monthly\",\"time\":\"08:00\",\"day\":15,\"days\":[1,3]},\"nextAt\":1700010000000,\"runs\":5},"
            + "{\"id\":\"t2\",\"name\":\"Other\",\"projectId\":\"p2\",\"on\":false,"
            + " \"freq\":{\"kind\":\"monthly\",\"day\":\"last\"},\"nextAt\":0,\"runs\":0}"
            + "],\"sids\":[\"s1\",\"s2\",\"\"]}");
        check(brief.tasks().size() == 2 && brief.sids().equals(Set.of("s1", "s2")), "parseSchedBrief tasks & sids");
        check("15".equals(brief.tasks().get(0).freq().day()) && "last".equals(brief.tasks().get(1).freq().day()),
            "SchedFreq parses numeric and string day");
        check(brief.tasksForProject("p1").size() == 1 && "t1".equals(brief.tasksForProject("p1").get(0).id())
            && brief.tasksForProject("").isEmpty(),
            "tasksForProject filters by projectId");

        ProjectModels.CreateProjectData created = ProjectModels.parseCreateProject(
            "{\"project\":{\"id\":\"p9\",\"name\":\"NewProj\",\"color\":\"#8a5cb8\"},\"instrSkipped\":true}");
        check("p9".equals(created.project().id()) && created.instrSkipped(), "parseCreateProject");
        ProjectModels.ProjectSummary patched = ProjectModels.parsePatchedProject(
            "{\"project\":{\"id\":\"p9\",\"name\":\"PatchedProj\",\"color\":\"#2f8a8a\"}}");
        check("PatchedProj".equals(patched.name()) && "#2f8a8a".equals(patched.color()), "parsePatchedProject");
        check("/ws/here".equals(ProjectModels.parseWherePath("{\"path\":\"/ws/here\"}")), "parseWherePath");
    }

    private static void testProjectHelpersPatchesCreateAndMerge() {
        // sanitizeColor & parseHexColor
        check("#c96442".equals(ProjectModels.sanitizeColor("#c96442")), "sanitizeColor lowercase hex");
        check("#AABBCC".equals(ProjectModels.sanitizeColor("#AABBCC")), "sanitizeColor uppercase hex");
        check("".equals(ProjectModels.sanitizeColor("#fff")), "sanitizeColor rejects 3-digit hex");
        check("".equals(ProjectModels.sanitizeColor("c96442")), "sanitizeColor rejects missing #");
        check("".equals(ProjectModels.sanitizeColor("#12345g")), "sanitizeColor rejects non-hex");
        check("".equals(ProjectModels.sanitizeColor(null)), "sanitizeColor rejects null");
        check(ProjectModels.parseHexColor("#c96442", 0xFF000000) == 0xFFC96442, "parseHexColor valid");
        check(ProjectModels.parseHexColor("bad", 0xFF123456) == 0xFF123456, "parseHexColor fallback");

        // slugName
        check("my-app".equals(ProjectModels.slugName("  My App!  ")), "slugName ASCII lower/hyphen");
        check("项目-alpha_1.0".equals(ProjectModels.slugName("  项目 Alpha_1.0  ")), "slugName keeps CJK, _, .");
        check("project".equals(ProjectModels.slugName("!!! --- !!!")), "slugName symbol-only fallback");
        check("project".equals(ProjectModels.slugName(null)), "slugName null fallback");
        String longName = "a".repeat(55);
        check(ProjectModels.slugName(longName).length() == 40, "slugName truncates to 40 chars");

        // isValidGitUrl
        check(ProjectModels.isValidGitUrl("https://github.com/org/repo.git"), "isValidGitUrl https");
        check(ProjectModels.isValidGitUrl("  http://git.local/repo  "), "isValidGitUrl http trimmed");
        check(ProjectModels.isValidGitUrl("git@github.com:org/repo.git"), "isValidGitUrl git@");
        check(ProjectModels.isValidGitUrl("ssh://git@host/repo.git"), "isValidGitUrl ssh://");
        check(!ProjectModels.isValidGitUrl("ftp://host/repo"), "isValidGitUrl rejects ftp");
        check(!ProjectModels.isValidGitUrl("/local/dir"), "isValidGitUrl rejects local path");
        check(!ProjectModels.isValidGitUrl(""), "isValidGitUrl rejects empty");
        check(!ProjectModels.isValidGitUrl(null), "isValidGitUrl rejects null");

        // joinPath, formatSize, permShortKey, prettyModel, formatProjectSummary
        check("/a/b".equals(ProjectModels.joinPath("/a///", "b")), "joinPath strips trailing slashes");
        check("/CLAUDE.md".equals(ProjectModels.joinPath("/", "CLAUDE.md")), "joinPath root");
        check("".equals(ProjectModels.formatSize(0)) && "512 B".equals(ProjectModels.formatSize(512))
            && "2.0 KB".equals(ProjectModels.formatSize(2048)) && "1.5 MB".equals(ProjectModels.formatSize(1_572_864))
            && "1.50 GB".equals(ProjectModels.formatSize(1_610_612_736L)),
            "formatSize units");
        check("问我".equals(ProjectModels.permShortKey("default"))
            && "接受编辑".equals(ProjectModels.permShortKey("acceptEdits"))
            && "计划".equals(ProjectModels.permShortKey("plan"))
            && "自动".equals(ProjectModels.permShortKey("auto"))
            && "不问就拒".equals(ProjectModels.permShortKey("dontAsk"))
            && "全部放行".equals(ProjectModels.permShortKey("bypassPermissions"))
            && "custom".equals(ProjectModels.permShortKey("custom")),
            "permShortKey mappings");
        check("Opus 4.6".equals(ProjectModels.prettyModel("claude-opus-4-6-20260101")), "prettyModel");

        ProjectModels.ProjectSummary missingProj = new ProjectModels.ProjectSummary(
            "p", "P", "/x", "#c96442", "", "", "", "", 0, false, 3, 0, 0);
        check("3 sessions · 2h ago · Missing".equals(
            ProjectModels.formatProjectSummary(missingProj, "3 sessions", "2h ago", "Missing")),
            "formatProjectSummary appends missingText when !exists");

        // buildFieldPatch: provider change clears model!
        Map<String, Object> provPatch = ProjectModels.buildFieldPatch("provider", "gemini");
        check(provPatch.size() == 2 && "gemini".equals(provPatch.get("provider")) && "".equals(provPatch.get("model")),
            "buildFieldPatch(provider) clears model to empty string");
        Map<String, Object> modelPatch = ProjectModels.buildFieldPatch("model", "gemini-2.5-pro");
        check(modelPatch.size() == 1 && "gemini-2.5-pro".equals(modelPatch.get("model")),
            "buildFieldPatch(model) only sets model");
        check(ProjectModels.buildFieldPatch("", "x").isEmpty(), "buildFieldPatch empty key -> empty map");

        // buildPatchBody
        Map<String, Object> patchBody = ProjectModels.buildPatchBody("  Trimmed  ", "bad-color", "claude", "opus", null, "plan");
        check("Trimmed".equals(patchBody.get("name")) && !patchBody.containsKey("color")
            && "claude".equals(patchBody.get("provider")) && "opus".equals(patchBody.get("model"))
            && !patchBody.containsKey("effort") && "plan".equals(patchBody.get("perm")),
            "buildPatchBody trims name, skips invalid color and null fields");

        // buildCreateBody (3 modes: new, existing, clone + empty fallback to new)
        Map<String, Object> createNew = ProjectModels.buildCreateBody("  Demo ", "new", "", "", "  keep indent\n");
        check("Demo".equals(createNew.get("name")) && "new".equals(createNew.get("mode"))
            && "".equals(createNew.get("path")) && "".equals(createNew.get("url"))
            && "  keep indent\n".equals(createNew.get("instr")),
            "buildCreateBody mode=new preserves instr");
        Map<String, Object> createExisting = ProjectModels.buildCreateBody("Old", "existing", " /ws/old ", "", null);
        check("existing".equals(createExisting.get("mode")) && "/ws/old".equals(createExisting.get("path"))
            && "".equals(createExisting.get("instr")),
            "buildCreateBody mode=existing trims path");
        Map<String, Object> createClone = ProjectModels.buildCreateBody("Repo", "clone", "", " https://github.com/a/b ", "");
        check("clone".equals(createClone.get("mode")) && "https://github.com/a/b".equals(createClone.get("url")),
            "buildCreateBody mode=clone trims gitUrl");
        check("new".equals(ProjectModels.buildCreateBody("X", "", "", "", "").get("mode")),
            "buildCreateBody empty mode defaults to new");

        // mergePatched preserves immutable stats/metadata & non-overridden name/color, allows clearing provider/model
        ProjectModels.ProjectSummary orig = new ProjectModels.ProjectSummary(
            "p1", "OrigName", "/ws/p1", "#c96442", "claude", "opus", "high", "plan", 1000L, true, 7, 2000L, 4);
        check(orig.mergePatched(null) == orig, "mergePatched(null) returns this");
        ProjectModels.ProjectSummary patchClear = new ProjectModels.ProjectSummary(
            "p999", "", "/other", "invalid", "", "", "low", "default", 9999L, false, 0, 0L, 0);
        ProjectModels.ProjectSummary merged = orig.mergePatched(patchClear);
        check("p1".equals(merged.id()) && "OrigName".equals(merged.name()) && "/ws/p1".equals(merged.path())
            && "#c96442".equals(merged.color()) && "".equals(merged.provider()) && "".equals(merged.model())
            && "low".equals(merged.effort()) && "default".equals(merged.perm())
            && merged.created() == 1000L && merged.exists() && merged.sessions() == 7
            && merged.lastAt() == 2000L && merged.memory() == 4,
            "mergePatched preserves id/path/stats and empty name/color while updating provider/model/effort/perm");
    }

    // ── 2. SchedModels ────────────────────────────────────────────────────

    private static void testSchedListDetailPreviewAndCatalogParsing() {
        String listJson = "{"
            + "\"tasks\":["
            + "  {\"id\":\"t1\",\"name\":\"Morning Check\",\"prompt\":\"Check repo\",\"projectId\":\"p1\",\"on\":true,"
            + "   \"created\":1700000000000,\"nextAt\":1700050000000,\"lastFiredAt\":1700010000000,\"runsDone\":4,"
            + "   \"pausedUntil\":1700060000000,\"skipNext\":false,\"skipAt\":0,\"lastSid\":\"s9\",\"lostSid\":\"\","
            + "   \"freq\":{\"kind\":\"weekly\",\"time\":\"08:30\",\"days\":[5,1,3,1,9,0]},"
            + "   \"session\":\"same\",\"perm\":\"custom\",\"tools\":\"Read,Grep\",\"model\":\"claude-sonnet-4-5\","
            + "   \"effort\":\"high\",\"provider\":\"claude\",\"cond\":{\"wifi\":true,\"charging\":true,\"battery\":30},"
            + "   \"busy\":\"skip\",\"limitCost\":1.5,\"limitMin\":20,\"retry\":2,\"missed\":\"run\",\"notify\":\"found\","
            + "   \"quiet\":\"NOTHING\",\"saveSession\":false,\"carryLast\":true,"
            + "   \"until\":{\"kind\":\"count\",\"date\":\"\",\"count\":12},"
            + "   \"last\":{\"st\":\"ok\",\"at\":1700010000000,\"msg\":\"All good\",\"sid\":\"s9\"},\"runs\":4},"
            + "  {\"id\":\"\",\"name\":\"SkipNoId\"}"
            + "],"
            + "\"missed\":[{\"taskId\":\"t1\",\"at\":1700020000000},{\"taskId\":\"\",\"at\":1}],"
            + "\"sids\":[\"s9\",\"s10\"],"
            + "\"budget\":{\"daily\":5.0,\"today\":1.25,\"month\":{\"cost\":18.4,\"runs\":20,\"ok\":17,\"err\":2,\"skip\":1}},"
            + "\"allowLogin\":true,\"loginTasks\":[\"t1\"],\"running\":[\"t1\"],\"fx\":{\"rate\":7.25}"
            + "}";
        SchedModels.SchedList list = SchedModels.parseSchedList(listJson);
        check(list.tasks().size() == 1 && list.findTask("t1") != null && list.findTask("nope") == null,
            "parseSchedList tasks & findTask");
        SchedModels.SchedTask t1 = list.tasks().get(0);
        check("Morning Check".equals(t1.name()) && "p1".equals(t1.projectId()) && t1.on()
            && List.of(1, 3, 5).equals(t1.freq().days()) && "same".equals(t1.session())
            && "custom".equals(t1.perm()) && "Read,Grep".equals(t1.tools())
            && t1.cond().wifi() && t1.cond().charging() && t1.cond().battery() == 30
            && "skip".equals(t1.busy()) && t1.limitCost() == 1.5 && t1.limitMin() == 20 && t1.retry() == 2
            && "run".equals(t1.missed()) && "found".equals(t1.notifyMode()) && "NOTHING".equals(t1.quiet())
            && !t1.saveSession() && t1.carryLast()
            && "count".equals(t1.until().kind()) && t1.until().count() == 12
            && t1.last() != null && "ok".equals(t1.last().st()) && t1.runsCount() == 4,
            "parseSchedList task full fields & days normalized/sorted/clamped");
        check("until".equals(t1.pauseMode(1700055000000L)) && "none".equals(t1.pauseMode(1700060000000L)),
            "pauseMode until vs none");
        check(list.missed().size() == 1 && "t1".equals(list.missed().get(0).taskId()), "missed parsed");
        check(list.budget().daily() == 5.0 && list.budget().today() == 1.25
            && list.budget().month().runs() == 20 && list.budget().month().ok() == 17
            && list.budget().month().err() == 2 && list.budget().month().skip() == 1,
            "budget & month stats parsed");
        check(list.allowLogin() && list.loginTasks().contains("t1") && list.running().contains("t1")
            && list.fxRate() == 7.25, "allowLogin, loginTasks, running, fxRate");

        // Normalization of invalid enums/numbers
        SchedModels.SchedTask normTask = SchedModels.parseTaskResponse(
            "{\"id\":\"t2\",\"skipNext\":true,\"freq\":{\"kind\":\"bogus\",\"hours\":99},"
            + "\"cond\":{\"battery\":42},\"session\":\"bad\",\"perm\":\"bad\",\"busy\":\"bad\","
            + "\"missed\":\"bad\",\"notify\":\"bad\",\"limitCost\":-5,\"limitMin\":0,\"until\":{\"kind\":\"bad\",\"count\":-3}}");
        check("daily".equals(normTask.freq().kind()) && normTask.freq().hours() == 2
            && normTask.cond().battery() == 0 && "new".equals(normTask.session()) && "ro".equals(normTask.perm())
            && "queue".equals(normTask.busy()) && "ask".equals(normTask.missed()) && "all".equals(normTask.notifyMode())
            && normTask.limitCost() == 0.0 && normTask.limitMin() == 15
            && "ever".equals(normTask.until().kind()) && normTask.until().count() == 0
            && "skip".equals(normTask.pauseMode(0L)),
            "SchedTask normalizes out-of-range fields and pauseMode=skip");

        String detailJson = "{"
            + "\"task\":{\"id\":\"t1\",\"name\":\"Morning Check\",\"prompt\":\"Check\"},"
            + "\"runs\":[{\"taskId\":\"t1\",\"at\":1700010000000,\"scheduledAt\":1700009990000,\"runId\":\"r1\","
            + " \"st\":\"ok\",\"msg\":\"done\",\"full\":\"full log output\",\"cost\":0.025,\"dur\":4200,\"sid\":\"s9\",\"attempt\":1,\"trial\":true}],"
            + "\"runsTotal\":9,\"running\":true}";
        SchedModels.TaskDetail td = SchedModels.parseTaskDetail(detailJson);
        check("t1".equals(td.task().id()) && td.runs().size() == 1 && td.runsTotal() == 9 && td.running(),
            "parseTaskDetail root fields");
        SchedModels.RunRecord r0 = td.runs().get(0);
        check("r1".equals(r0.runId()) && r0.trial() && r0.dur() == 4200L && r0.cost() == 0.025
            && r0.expandKey().startsWith("1700010000000:1:"), "RunRecord fields & expandKey");

        SchedModels.PreviewResult prevOk = SchedModels.parsePreview("{\"next\":[1700100000000,0,-5,1700200000000]}");
        check(List.of(1700100000000L, 1700200000000L).equals(prevOk.nextRuns()) && prevOk.error().isEmpty(),
            "parsePreview keeps only positive timestamps");
        SchedModels.PreviewResult prevErr = SchedModels.parsePreview("{\"next\":[],\"error\":\"bad cron\"}");
        check(prevErr.nextRuns().isEmpty() && "bad cron".equals(prevErr.error()), "parsePreview error");

        List<SchedModels.ProjectBrief> projs = SchedModels.parseProjects(
            "{\"projects\":[{\"id\":\"p1\",\"name\":\"App\",\"path\":\"/ws/app\",\"color\":\"#c96442\",\"provider\":\"claude\",\"exists\":true},"
            + "{\"id\":\"p2\",\"color\":\"bad\"}]}");
        check(projs.size() == 2 && "#c96442".equals(projs.get(0).color()) && "".equals(projs.get(1).color())
            && "p2".equals(projs.get(1).name()), "parseProjects sanitizes color & defaults name to id");

        SchedModels.ModelsSnapshot ms = SchedModels.parseModels(
            "{\"provider\":\"claude\",\"listProvider\":\"claude\",\"globalProvider\":\"antigravity\","
            + "\"models\":[{\"id\":\"claude-opus-4-6\",\"name\":\"Opus\"}],"
            + "\"providers\":[{\"id\":\"claude\",\"label\":\"克劳德\",\"labelEn\":\"Claude\",\"login\":true,\"nativeModels\":true,\"usable\":true}]}");
        check(ms.models().size() == 1 && ms.providers().size() == 1
            && "Claude".equals(ms.providers().get(0).displayLabel(true))
            && "克劳德".equals(ms.providers().get(0).displayLabel(false))
            && ms.effortLevels().size() == 4, "parseModels & default effortLevels");
    }

    private static void testSchedAllSixFreqModesAndFormatFreq() {
        BiFunction<String, Object[], String> fmt = (tpl, args) -> {
            String s = tpl;
            for (int i = 0; i < args.length; i++) s = s.replace("{" + i + "}", String.valueOf(args[i]));
            return s;
        };
        String[] dayNames = { "", "一", "二", "三", "四", "五", "六", "日" };
        IntFunction<String> dayShort = d -> (d >= 1 && d <= 7) ? dayNames[d] : "";

        // 1. daily
        SchedModels.Freq fDaily = new SchedModels.Freq("daily", "09:30", List.of(), "1", 2, "", "", "", "");
        Map<String, Object> mDaily = fDaily.toMap();
        check(mDaily.size() == 2 && "daily".equals(mDaily.get("kind")) && "09:30".equals(mDaily.get("time")),
            "daily toMap");
        check("每天 09:30".equals(SchedModels.formatFreq(fDaily, fmt, dayShort, "、")), "daily formatFreq");

        // 2. weekly (subset, weekdays, all 7 days)
        SchedModels.Freq fWeekly = new SchedModels.Freq("weekly", "10:15", List.of(5, 1, 3), "1", 2, "", "", "", "");
        Map<String, Object> mWeekly = fWeekly.toMap();
        check(mWeekly.size() == 3 && "weekly".equals(mWeekly.get("kind")) && "10:15".equals(mWeekly.get("time"))
            && List.of(1, 3, 5).equals(mWeekly.get("days")), "weekly toMap");
        check("每周一、三、五 10:15".equals(SchedModels.formatFreq(fWeekly, fmt, dayShort, "、")), "weekly subset formatFreq");

        SchedModels.Freq fWorkdays = new SchedModels.Freq("weekly", "08:30", List.of(1, 2, 3, 4, 5), "1", 2, "", "", "", "");
        check("工作日 08:30".equals(SchedModels.formatFreq(fWorkdays, fmt, dayShort, "、")), "weekly workdays formatFreq");

        SchedModels.Freq fAllWeek = new SchedModels.Freq("weekly", "07:00", List.of(1, 2, 3, 4, 5, 6, 7), "1", 2, "", "", "", "");
        check("每天 07:00".equals(SchedModels.formatFreq(fAllWeek, fmt, dayShort, "、")), "weekly all-7 formatFreq");

        // 3. monthly (numeric day and "last")
        SchedModels.Freq fMonthlyNum = new SchedModels.Freq("monthly", "09:00", List.of(), "15", 2, "", "", "", "");
        Map<String, Object> mMonthlyNum = fMonthlyNum.toMap();
        check(mMonthlyNum.size() == 3 && "monthly".equals(mMonthlyNum.get("kind"))
            && Integer.valueOf(15).equals(mMonthlyNum.get("day")), "monthly numeric day toMap");
        check("每月 15 号 09:00".equals(SchedModels.formatFreq(fMonthlyNum, fmt, dayShort, "、")), "monthly numeric formatFreq");

        SchedModels.Freq fMonthlyLast = new SchedModels.Freq("monthly", "22:00", List.of(), "last", 2, "", "", "", "");
        Map<String, Object> mMonthlyLast = fMonthlyLast.toMap();
        check("last".equals(mMonthlyLast.get("day")), "monthly last toMap");
        check("每月最后一天 22:00".equals(SchedModels.formatFreq(fMonthlyLast, fmt, dayShort, "、")), "monthly last formatFreq");

        SchedModels.Freq fMonthlyBad = new SchedModels.Freq("monthly", "09:00", List.of(), "abc", 2, "", "", "", "");
        check(Integer.valueOf(1).equals(fMonthlyBad.toMap().get("day")), "monthly non-numeric day defaults to 1");

        // 4. every (default window vs explicit window)
        SchedModels.Freq fEveryDef = new SchedModels.Freq("every", "09:00", List.of(), "1", 4, "", "", "", "");
        Map<String, Object> mEveryDef = fEveryDef.toMap();
        check(mEveryDef.size() == 4 && "every".equals(mEveryDef.get("kind"))
            && Integer.valueOf(4).equals(mEveryDef.get("hours"))
            && "08:00".equals(mEveryDef.get("from")) && "23:00".equals(mEveryDef.get("to")),
            "every toMap defaults from=08:00 to=23:00");
        check("每隔 4 小时（00:00–23:59）".equals(SchedModels.formatFreq(fEveryDef, fmt, dayShort, "、")),
            "every formatFreq empty window defaults to 00:00–23:59");

        SchedModels.Freq fEveryWin = new SchedModels.Freq("every", "09:00", List.of(), "1", 3, "09:00", "18:00", "", "");
        check("09:00".equals(fEveryWin.toMap().get("from")) && "18:00".equals(fEveryWin.toMap().get("to")),
            "every explicit window toMap");
        check("每隔 3 小时（09:00–18:00）".equals(SchedModels.formatFreq(fEveryWin, fmt, dayShort, "、")),
            "every explicit window formatFreq");

        // 5. once
        SchedModels.Freq fOnce = new SchedModels.Freq("once", "14:30", List.of(), "1", 2, "", "", "2026-12-25", "");
        Map<String, Object> mOnce = fOnce.toMap();
        check(mOnce.size() == 3 && "once".equals(mOnce.get("kind")) && "14:30".equals(mOnce.get("time"))
            && "2026-12-25".equals(mOnce.get("date")), "once toMap");
        check("仅一次 · 2026-12-25 14:30".equals(SchedModels.formatFreq(fOnce, fmt, dayShort, "、")), "once formatFreq");

        // 6. cron
        SchedModels.Freq fCron = new SchedModels.Freq("cron", "09:00", List.of(), "1", 2, "", "", "", "  30 8 * * 1-5  ");
        Map<String, Object> mCron = fCron.toMap();
        check(mCron.size() == 2 && "cron".equals(mCron.get("kind")) && "30 8 * * 1-5".equals(mCron.get("cron")),
            "cron toMap trims expression");
        check("cron   30 8 * * 1-5  ".equals(SchedModels.formatFreq(fCron, fmt, dayShort, "、")), "cron formatFreq");
        check("每天 09:00".equals(SchedModels.formatFreq(null, fmt, dayShort, "、")), "null freq falls back to DEFAULT");
    }

    private static void testSchedValidationDirtyPayloadExportCostAndModel() {
        SchedModels.TaskDraft blank = SchedModels.TaskDraft.fromTask(null, "2026-12-12");
        check("2026-12-12".equals(blank.freq().date()) && "30 8 * * 1-5".equals(blank.freq().cron())
            && blank.saveSession() && !blank.carryLast(), "fromTask(null) defaults");

        SchedModels.TaskDraft valid = new SchedModels.TaskDraft(
            "Nightly", "Run lint", "p1", SchedModels.Freq.DEFAULT, "new", "ro", "", "", "", "",
            SchedModels.Cond.DEFAULT, "queue", 0.0, 15, 0, "ask", "all", "", true, false, SchedModels.Until.DEFAULT);
        check("".equals(SchedModels.validateDraft(valid, false)), "valid draft passes validation");

        // All 6 validateDraft rules
        // Rule 1: until=count with count < 1
        SchedModels.TaskDraft badCount = new SchedModels.TaskDraft(
            valid.name(), valid.prompt(), valid.projectId(), valid.freq(), valid.session(), valid.perm(),
            valid.tools(), valid.model(), valid.effort(), valid.provider(), valid.cond(), valid.busy(),
            valid.limitCost(), valid.limitMin(), valid.retry(), valid.missed(), valid.notifyMode(),
            valid.quiet(), valid.saveSession(), valid.carryLast(), new SchedModels.Until("count", "", 0));
        check("次数至少填 1".equals(SchedModels.validateDraft(badCount, false)), "validateDraft rule 1: count < 1");

        // Rule 2: until=date with empty date
        SchedModels.TaskDraft badDate = new SchedModels.TaskDraft(
            valid.name(), valid.prompt(), valid.projectId(), valid.freq(), valid.session(), valid.perm(),
            valid.tools(), valid.model(), valid.effort(), valid.provider(), valid.cond(), valid.busy(),
            valid.limitCost(), valid.limitMin(), valid.retry(), valid.missed(), valid.notifyMode(),
            valid.quiet(), valid.saveSession(), valid.carryLast(), new SchedModels.Until("date", "", 10));
        check("到期日要填一个日期".equals(SchedModels.validateDraft(badDate, false)), "validateDraft rule 2: empty until date");

        // Rule 3: blank name or prompt
        SchedModels.TaskDraft badName = new SchedModels.TaskDraft(
            "   ", valid.prompt(), valid.projectId(), valid.freq(), valid.session(), valid.perm(),
            valid.tools(), valid.model(), valid.effort(), valid.provider(), valid.cond(), valid.busy(),
            valid.limitCost(), valid.limitMin(), valid.retry(), valid.missed(), valid.notifyMode(),
            valid.quiet(), valid.saveSession(), valid.carryLast(), valid.until());
        check("名称和要做的事都要填".equals(SchedModels.validateDraft(badName, false)), "validateDraft rule 3a: blank name");
        SchedModels.TaskDraft badPrompt = new SchedModels.TaskDraft(
            valid.name(), " ", valid.projectId(), valid.freq(), valid.session(), valid.perm(),
            valid.tools(), valid.model(), valid.effort(), valid.provider(), valid.cond(), valid.busy(),
            valid.limitCost(), valid.limitMin(), valid.retry(), valid.missed(), valid.notifyMode(),
            valid.quiet(), valid.saveSession(), valid.carryLast(), valid.until());
        check("名称和要做的事都要填".equals(SchedModels.validateDraft(badPrompt, false)), "validateDraft rule 3b: blank prompt");

        // Rule 4: modelsLoading
        check("型号清单还在加载，稍等再保存".equals(SchedModels.validateDraft(valid, true)), "validateDraft rule 4: modelsLoading");

        // Rule 5: weekly with empty days
        SchedModels.TaskDraft badWeekly = new SchedModels.TaskDraft(
            valid.name(), valid.prompt(), valid.projectId(),
            new SchedModels.Freq("weekly", "09:00", List.of(), "1", 2, "", "", "", ""),
            valid.session(), valid.perm(), valid.tools(), valid.model(), valid.effort(), valid.provider(),
            valid.cond(), valid.busy(), valid.limitCost(), valid.limitMin(), valid.retry(), valid.missed(),
            valid.notifyMode(), valid.quiet(), valid.saveSession(), valid.carryLast(), valid.until());
        check("每周至少挑一天".equals(SchedModels.validateDraft(badWeekly, false)), "validateDraft rule 5: weekly empty days");

        // Rule 6: notifyMode=found with empty quiet
        SchedModels.TaskDraft badFound = new SchedModels.TaskDraft(
            valid.name(), valid.prompt(), valid.projectId(), valid.freq(), valid.session(), valid.perm(),
            valid.tools(), valid.model(), valid.effort(), valid.provider(), valid.cond(), valid.busy(),
            valid.limitCost(), valid.limitMin(), valid.retry(), valid.missed(), "found",
            "   ", valid.saveSession(), valid.carryLast(), valid.until());
        check("「只在有发现时」要填没发现时它回的那句话".equals(SchedModels.validateDraft(badFound, false)),
            "validateDraft rule 6: found with empty quiet");

        // isDirty
        SchedModels.TaskDraft copyValid = new SchedModels.TaskDraft(
            "Nightly", "Run lint", "p1", SchedModels.Freq.DEFAULT, "new", "ro", "", "", "", "",
            SchedModels.Cond.DEFAULT, "queue", 0.0, 15, 0, "ask", "all", "", true, false, SchedModels.Until.DEFAULT);
        check(!SchedModels.isDirty(valid, copyValid), "isDirty false for identical drafts");
        check(SchedModels.isDirty(valid, badFound), "isDirty true when notifyMode changed");

        // buildTaskPayload: preserving a deleted projectId omits "projectId" key on PATCH!
        SchedModels.TaskDraft deletedProjDraft = new SchedModels.TaskDraft(
            "  Task A ", " Do work ", "deleted-proj-1", SchedModels.Freq.DEFAULT, "new", "proj", " Read ",
            "claude-opus-4-6", "high", "claude", new SchedModels.Cond(true, false, 15), "queue", 2.0, 30, 1,
            "skip", "found", " NONE ", true, true, new SchedModels.Until("count", "", 5));
        Map<String, Object> patchPreserve = SchedModels.buildTaskPayload(deletedProjDraft, "deleted-proj-1");
        check(!patchPreserve.containsKey("projectId"),
            "buildTaskPayload OMITS projectId key when matching preservedDeletedProjectId");
        check("Task A".equals(patchPreserve.get("name")) && "Do work".equals(patchPreserve.get("prompt"))
            && "Read".equals(patchPreserve.get("tools")) && "NONE".equals(patchPreserve.get("quiet"))
            && "found".equals(patchPreserve.get("notify")),
            "buildTaskPayload trims fields and maps notifyMode -> notify");

        // Switching away from deleted projectId or normal projectId includes the key
        Map<String, Object> patchChanged = SchedModels.buildTaskPayload(valid, "deleted-proj-1");
        check(patchChanged.containsKey("projectId") && "p1".equals(patchChanged.get("projectId")),
            "buildTaskPayload includes new projectId when switched off deleted project");
        Map<String, Object> patchCleared = SchedModels.buildTaskPayload(blank, "deleted-proj-1");
        check(patchCleared.containsKey("projectId") && patchCleared.get("projectId") == null,
            "buildTaskPayload puts null projectId when cleared");

        // exportJson round-trip
        SchedModels.SchedTask exportTask = new SchedModels.SchedTask(
            "t7", "Export Me", "Summarize git log", "p1", false, 0, 0, 0, 0, 0, false, 0, "", "",
            new SchedModels.Freq("weekly", "11:00", List.of(2, 4), "1", 2, "", "", "", ""),
            "same", "proj", "Read", "claude-opus-4-6", "high", "claude",
            new SchedModels.Cond(true, true, 50), "run", 3.5, 25, 2, "run", "fail", "", false, true,
            new SchedModels.Until("date", "2027-01-01", 10), null, 0);
        String exported = exportTask.exportJson();
        Map<String, Object> exportedMap = MiniJson.asObj(MiniJson.parse(exported));
        check(Boolean.FALSE.equals(exportedMap.get("on")) && "Export Me".equals(exportedMap.get("name")),
            "exportJson includes on flag and task fields");
        SchedModels.SchedTask reimported = SchedModels.parseTaskResponse(exported);
        check("Export Me".equals(reimported.name()) && !reimported.on()
            && List.of(2, 4).equals(reimported.freq().days()) && "2027-01-01".equals(reimported.until().date())
            && reimported.cond().battery() == 50 && reimported.carryLast() && !reimported.saveSession(),
            "exportJson round-trips cleanly through parseTaskResponse");

        // formatCost
        check("$0.00".equals(SchedModels.formatCost(0.0, 0.0, false)), "formatCost $0.00");
        check("$0.005".equals(SchedModels.formatCost(0.005, 0.0, false)), "formatCost trims trailing zero to 3 decimals");
        check("$0.0004".equals(SchedModels.formatCost(0.0004, 7.2, false)), "formatCost en stays USD even with fxRate");
        check("$0.10".equals(SchedModels.formatCost(0.1, 0.0, true)), "formatCost zh without fxRate stays USD");
        check("≈ ¥0.72".equals(SchedModels.formatCost(0.1, 7.2, true)), "formatCost zh with fxRate converts to CNY");
        check("≈ ¥14.50".equals(SchedModels.formatCost(2.0, 7.25, true)), "formatCost >= 1.0 uses 2 decimals");
        check("$12.35".equals(SchedModels.formatCost(12.346, 0.0, false)), "formatCost USD >= 1.0 rounds to 2 decimals");

        // prettyModel & isHexColor
        check("Opus 4.6".equals(SchedModels.prettyModel("claude-opus-4-6-20260101")), "prettyModel Opus");
        check("Sonnet 4.5".equals(SchedModels.prettyModel("CLAUDE-SONNET-4-5")), "prettyModel case-insensitive");
        check("Haiku 3.5".equals(SchedModels.prettyModel("claude-haiku-3-5")), "prettyModel Haiku");
        check("Fable 1.0".equals(SchedModels.prettyModel("claude-fable-1-0")), "prettyModel Fable");
        check("gemini-2.5-pro".equals(SchedModels.prettyModel("gemini-2.5-pro")), "prettyModel passthrough");
        check("".equals(SchedModels.prettyModel(null)), "prettyModel null -> empty");
        check(SchedModels.isHexColor("#00ffAA") && !SchedModels.isHexColor("#12345"), "isHexColor");
    }

    private static void testSchedRunPolicyAndFormSession() {
        SchedModels.SchedTask activeTask = SchedModels.parseTaskResponse(
            "{\"id\":\"t-on\",\"name\":\"CI Check\",\"prompt\":\"Run tests\",\"projectId\":\"p1\",\"on\":true}");
        SchedModels.SchedTask offTask = SchedModels.parseTaskResponse(
            "{\"id\":\"t-off\",\"name\":\"Paused Job\",\"prompt\":\"Check logs\",\"projectId\":\"p1\",\"on\":false,\"pausedUntil\":9999999999999,\"skipNext\":true}");
        SchedModels.SchedTask unsavedTask = new SchedModels.SchedTask(
            "", "New", "Do it", "", true, 0, 0, 0, 0, 0, false, 0, "", "",
            SchedModels.Freq.DEFAULT, "new", "ro", "", "", "", "", SchedModels.Cond.DEFAULT,
            "queue", 0.0, 15, 0, "ask", "all", "", true, false, SchedModels.Until.DEFAULT, null, 0);

        // 1. Unified running snapshot across list & detail
        SchedModels.SchedList listRunning = SchedModels.parseSchedList(
            "{\"tasks\":[{\"id\":\"t-on\",\"name\":\"CI Check\",\"prompt\":\"Run tests\",\"on\":true}],\"running\":[\"t-on\"]}");
        SchedModels.SchedList listIdle = SchedModels.parseSchedList(
            "{\"tasks\":[{\"id\":\"t-on\",\"name\":\"CI Check\",\"prompt\":\"Run tests\",\"on\":true}],\"running\":[]}");
        SchedModels.TaskDetail detailIdle = SchedModels.parseTaskDetail(
            "{\"task\":{\"id\":\"t-on\",\"name\":\"CI Check\",\"prompt\":\"Run tests\",\"on\":true},\"runs\":[],\"runsTotal\":0,\"running\":false}");
        SchedModels.TaskDetail detailRunning = SchedModels.parseTaskDetail(
            "{\"task\":{\"id\":\"t-on\",\"name\":\"CI Check\",\"prompt\":\"Run tests\",\"on\":true},\"runs\":[],\"runsTotal\":0,\"running\":true}");
        check(SchedRunPolicy.isTaskRunning(listRunning, detailIdle, "t-on"),
            "isTaskRunning true when list reports running even if detail snapshot lags");
        check(SchedRunPolicy.isTaskRunning(listIdle, detailRunning, "t-on"),
            "isTaskRunning true when detail reports running even if list snapshot lags");
        check(!SchedRunPolicy.isTaskRunning(listIdle, detailIdle, "t-on"),
            "isTaskRunning false when neither list nor detail reports running");
        check(!SchedRunPolicy.isTaskRunning(listRunning, detailRunning, ""),
            "isTaskRunning false for empty task id");

        // 2. Off / paused task still allows manual trigger and clean trial run (parity with gateway/gw/sched.mjs)
        SchedRunPolicy.RunPermission offManual = SchedRunPolicy.evaluateManualRun(offTask, false, false, false, false, false, false);
        check(offManual.allowed() && offManual.reason() == SchedRunPolicy.RunBlock.NONE && !offManual.busyBlocked(),
            "off & paused task allows manual run from list/detail/menu");
        SchedRunPolicy.RunPermission offTrial = SchedRunPolicy.evaluateManualRun(offTask, false, false, false, false, false, true);
        check(offTrial.allowed() && offTrial.reason() == SchedRunPolicy.RunBlock.NONE,
            "off & paused task allows clean trial run from edit dialog");

        // 3. Busy states (taskRunning / runInFlight / deleting / formSaving) block BOTH manual run and trial run
        for (int mode = 0; mode < 3; mode++) {
            boolean running = mode == 0;
            boolean inFlight = mode == 1;
            boolean deleting = mode == 2;
            SchedRunPolicy.RunPermission pm = SchedRunPolicy.evaluateManualRun(activeTask, running, inFlight, deleting, false, false, false);
            SchedRunPolicy.RunPermission pt = SchedRunPolicy.evaluateManualRun(activeTask, running, inFlight, deleting, false, false, true);
            check(!pm.allowed() && pm.reason() == SchedRunPolicy.RunBlock.BUSY && pm.busyBlocked()
                && "这个任务已经在跑了".equals(pm.reasonKey()),
                "busy mode " + mode + " blocks manual run");
            check(!pt.allowed() && pt.reason() == SchedRunPolicy.RunBlock.BUSY && pt.busyBlocked()
                && "这个任务已经在跑了".equals(pt.reasonKey()),
                "busy mode " + mode + " blocks trial run identically");
        }
        SchedRunPolicy.RunPermission savingBlock = SchedRunPolicy.evaluateManualRun(activeTask, false, false, false, true, false, true);
        check(!savingBlock.allowed() && savingBlock.reason() == SchedRunPolicy.RunBlock.SAVING && savingBlock.busyBlocked()
            && "进行中".equals(savingBlock.reasonKey()),
            "saving blocks trial run with busyBlocked=true");

        // 4. Unsaved task blocked with NO_TASK; dirty draft blocks trial only (not list manual run)
        SchedRunPolicy.RunPermission noTask = SchedRunPolicy.evaluateManualRun(unsavedTask, false, false, false, false, false, false);
        check(!noTask.allowed() && noTask.reason() == SchedRunPolicy.RunBlock.NO_TASK, "unsaved task cannot run");
        SchedRunPolicy.RunPermission dirtyTrial = SchedRunPolicy.evaluateManualRun(activeTask, false, false, false, false, true, true);
        check(!dirtyTrial.allowed() && dirtyTrial.reason() == SchedRunPolicy.RunBlock.UNSAVED_CHANGES && !dirtyTrial.busyBlocked()
            && dirtyTrial.reasonKey().contains("保存"),
            "dirty form blocks trial with UNSAVED_CHANGES (not busyBlocked so click shows guidance toast)");

        // 5. FormSession: validation, saving mutex, save failure preserves draft & shows error/fallback, retry succeeds
        SchedModels.TaskDraft initDraft = SchedModels.TaskDraft.fromTask(offTask, "2026-12-16");
        SchedRunPolicy.FormSession session = new SchedRunPolicy.FormSession(offTask, "", initDraft);
        check(session.isEdit() && !session.isDirty(initDraft), "FormSession edit mode starts clean");
        check(session.evaluateTrialRun(initDraft, false).allowed(), "FormSession allows trial on clean off task");
        check(session.evaluateTrialRun(initDraft, true).busyBlocked(), "FormSession blocks trial when task busy");

        SchedModels.TaskDraft editedDraft = new SchedModels.TaskDraft(
            "Updated Job", "Run full audit", "p1", initDraft.freq(), initDraft.session(), initDraft.perm(),
            initDraft.tools(), initDraft.model(), initDraft.effort(), initDraft.provider(), initDraft.cond(),
            initDraft.busy(), initDraft.limitCost(), initDraft.limitMin(), initDraft.retry(), initDraft.missed(),
            initDraft.notifyMode(), initDraft.quiet(), initDraft.saveSession(), initDraft.carryLast(), initDraft.until());
        check(session.isDirty(editedDraft), "FormSession detects user edits");
        check(session.evaluateTrialRun(editedDraft, false).reason() == SchedRunPolicy.RunBlock.UNSAVED_CHANGES,
            "FormSession blocks trial when edited draft is unsaved");

        // Validation failure while models loading does not enter saving state
        session.setModelsLoading(true);
        SchedRunPolicy.SaveAttempt blockedLoad = session.beginSave(editedDraft);
        check(!blockedLoad.accepted() && !blockedLoad.validationErrorKey().isEmpty() && !session.isSaving(),
            "beginSave rejects while modelsLoading without locking saving flag");
        session.setModelsLoading(false);

        // Save starts -> blocks concurrent save & trial run
        SchedRunPolicy.SaveAttempt started = session.beginSave(editedDraft);
        check(started.accepted() && started.payload() != null && "Updated Job".equals(started.payload().get("name"))
            && session.isSaving(), "beginSave accepts valid edited draft");
        check(!session.beginSave(editedDraft).accepted(), "concurrent beginSave rejected while saving");
        check(session.evaluateTrialRun(editedDraft, false).reason() == SchedRunPolicy.RunBlock.SAVING,
            "trial run blocked while save is in flight");

        // Save failure with explicit server error keeps form open, preserves initialDraft & user draft, re-enables retry
        SchedRunPolicy.SaveOutcome failMsg = session.finishSave(false, null, "cron syntax error");
        check(!failMsg.saved() && failMsg.keepFormOpen() && "cron syntax error".equals(failMsg.errorText())
            && failMsg.errorKey().isEmpty() && !session.isSaving() && session.isDirty(editedDraft)
            && initDraft.equals(session.initialDraft()),
            "save failure surfaces server error, keeps form open, preserves user input");

        // Save failure with empty server error falls back to "保存失败"
        check(session.beginSave(editedDraft).accepted(), "retry save allowed after failure");
        SchedRunPolicy.SaveOutcome failEmpty = session.finishSave(false, null, "   ");
        check(!failEmpty.saved() && failEmpty.keepFormOpen() && "保存失败".equals(failEmpty.errorKey())
            && failEmpty.errorText().isEmpty() && !session.isSaving(),
            "empty server error falls back to 保存失败 and keeps form open");

        // Executor rejection also resets saving and keeps form open with fallback error
        check(session.beginSave(editedDraft).accepted(), "retry save allowed after empty failure");
        SchedRunPolicy.SaveOutcome failRej = session.abortSaveRejected();
        check(!failRej.saved() && failRej.keepFormOpen() && "保存失败".equals(failRej.errorKey()) && !session.isSaving(),
            "abortSaveRejected keeps form open with fallback error");

        // Ok with null task does not falsely claim saved
        check(session.beginSave(editedDraft).accepted(), "retry before null-task response");
        SchedRunPolicy.SaveOutcome nullTaskOut = session.finishSave(true, null, "");
        check(!nullTaskOut.saved() && nullTaskOut.keepFormOpen() && "保存失败".equals(nullTaskOut.errorKey()),
            "ok=true with null task treated as failure rather than crash");

        // Final retry succeeds
        check(session.beginSave(editedDraft).accepted(), "retry save succeeds");
        SchedRunPolicy.SaveOutcome okOut = session.finishSave(true, offTask, "");
        check(okOut.saved() && !okOut.keepFormOpen() && !session.isSaving(), "save success closes form");

        // Closed session suppresses late callbacks and further saves
        session.markClosed();
        check(!session.beginSave(editedDraft).accepted(), "closed session rejects beginSave");
        SchedRunPolicy.SaveOutcome lateFail = session.finishSave(false, null, "late");
        check(!lateFail.saved() && !lateFail.keepFormOpen(), "closed session suppresses late failure toast");

        // 6. Pure-JVM option/label helpers
        List<SchedModels.ProjectBrief> projs = List.of(
            new SchedModels.ProjectBrief("p1", "HachiNeo", "/ws/h", "#c96442", "claude", true));
        List<SchedModels.ProviderBrief> provs = List.of(
            new SchedModels.ProviderBrief("claude", "克劳德", "Claude", true, true, true, false, ""),
            new SchedModels.ProviderBrief("hidden", "Hidden", "Hidden", false, false, true, true, ""));
        check("claude".equals(SchedRunPolicy.effectiveProvider("", "p1", projs))
            && "openai".equals(SchedRunPolicy.effectiveProvider("openai", "p1", projs)),
            "effectiveProvider prefers explicit provider then project provider");
        check(SchedRunPolicy.usableProviders(provs).size() == 1, "usableProviders filters hidden");
        check(SchedRunPolicy.projectOptions(projs, "p-del", s -> s, (tpl, a) -> tpl.replace("{0}", String.valueOf(a))).size() == 3,
            "projectOptions includes workspace, projects, and preserved deleted project");
        check(SchedRunPolicy.providerOptions(provs, "custom-p", true, s -> s).size() == 3,
            "providerOptions preserves current custom provider");
        check(SchedRunPolicy.modelOptions(List.of(new SchedModels.ModelBrief("claude-opus-4-6", "Opus")), "custom-m", s -> s).size() == 3,
            "modelOptions preserves current custom model");
        check(SchedRunPolicy.effortOptions(List.of("low", "high"), "max", s -> s).size() == 4,
            "effortOptions appends custom effort value");
    }

    // ── 3. UsageModels ────────────────────────────────────────────────────

    private static void testUsageQuarterBucketingTzAndSignature() {
        // 2026-05-10 20:30 UTC -> UTC: 2026-05-10 hr 20; Asia/Shanghai (+8): 2026-05-11 hr 04
        long tUtc = utcMs(2026, 5, 10, 20, 30);
        long qKey = tUtc / 900_000L;
        long hKey = utcMs(2026, 5, 10, 10, 0) / 3_600_000L;

        String jsonA = "{"
            + "\"since\":1700000000000,\"imported\":1700000005000,\"off\":false,\"importing\":false,\"now\":1778445000000,"
            + "\"hours\":{\"" + hKey + "\":{\"m\":2,\"t\":4,\"tl\":1,\"i\":1000,\"o\":500,\"c\":250,\"s\":[\"s1\"],"
            + "  \"md\":{\"claude-opus-4-6\":4},\"mt\":{\"claude-opus-4-6\":1500},\"st\":{\"s1\":1500}},\"badKey\":{\"m\":99}},"
            + "\"quarters\":{\"" + qKey + "\":{\"m\":3,\"t\":6,\"tl\":2,\"i\":2000,\"o\":1000,\"c\":1000,\"s\":[\"s1\",\"s2\"],"
            + "  \"md\":{\"claude-sonnet-4-5\":6,\"claude-opus-4-6\":1},\"mt\":{\"claude-sonnet-4-5\":3000},\"st\":{\"s2\":3000}}}"
            + "}";

        // Same payload with reordered map keys and different "now" -> identical SHA-256 signature
        String jsonSame = "{"
            + "\"now\":1778999999999,\"importing\":false,\"off\":false,\"imported\":1700000005000,\"since\":1700000000000,"
            + "\"quarters\":{\"" + qKey + "\":{\"s\":[\"s1\",\"s2\"],\"c\":1000,\"o\":1000,\"i\":2000,\"tl\":2,\"t\":6,\"m\":3,"
            + "  \"md\":{\"claude-opus-4-6\":1,\"claude-sonnet-4-5\":6},\"mt\":{\"claude-sonnet-4-5\":3000},\"st\":{\"s2\":3000}}},"
            + "\"hours\":{\"" + hKey + "\":{\"m\":2,\"t\":4,\"tl\":1,\"i\":1000,\"o\":500,\"c\":250,\"s\":[\"s1\"],"
            + "  \"md\":{\"claude-opus-4-6\":4},\"mt\":{\"claude-opus-4-6\":1500},\"st\":{\"s1\":1500}}}"
            + "}";

        TimeZone utc = TimeZone.getTimeZone("UTC");
        TimeZone shanghai = TimeZone.getTimeZone("Asia/Shanghai");

        UsageModels.UsageData uUtc = UsageModels.parseUsage(jsonA, utc);
        UsageModels.UsageData uSame = UsageModels.parseUsage(jsonSame, utc);
        UsageModels.UsageData uSh = UsageModels.parseUsage(jsonA, shanghai);

        check(uUtc.hasImported() && uUtc.importedMs() == 1700000005000L && uUtc.sinceMs() == 1700000000000L,
            "parseUsage metadata");
        check(uUtc.signature().length() == 64 && uUtc.signature().equals(uSame.signature()),
            "deterministic 64-hex SHA-256 signature insensitive to key order and nowMs");

        // Signature sensitivity to mutations
        UsageModels.UsageData uDiffCount = UsageModels.parseUsage(jsonA.replace("\"tl\":2", "\"tl\":3"), utc);
        UsageModels.UsageData uDiffModel = UsageModels.parseUsage(jsonA.replace("\"claude-opus-4-6\":1", "\"claude-opus-4-6\":2"), utc);
        UsageModels.UsageData uDiffOff = UsageModels.parseUsage(jsonA.replace("\"off\":false", "\"off\":true"), utc);
        check(!uUtc.signature().equals(uDiffCount.signature()), "signature changes when counter changes");
        check(!uUtc.signature().equals(uDiffModel.signature()), "signature changes when model turns change");
        check(!uUtc.signature().equals(uDiffOff.signature()), "signature changes when off flag changes");

        // UTC: both buckets land on 2026-05-10 (hours 10 and 20)
        check(uUtc.days().size() == 1 && uUtc.days().containsKey("2026-05-10"),
            "UTC buckets both hour and quarter into 2026-05-10");
        UsageModels.DayTotals dUtc = uUtc.days().get("2026-05-10");
        check(dUtc.m() == 5L && dUtc.t() == 10L && dUtc.tl() == 3L
            && dUtc.inTok() == 3000L && dUtc.outTok() == 1500L && dUtc.cacheTok() == 1250L
            && dUtc.totalTokens() == 4500L && dUtc.cacheHitPercent() == 42
            && dUtc.sessions().equals(Set.of("s1", "s2"))
            && dUtc.hours24()[10] == 2L && dUtc.hours24()[20] == 3L,
            "UTC day totals, cacheHitPercent, deduped sessions, hours24");

        // Asia/Shanghai (+8): hour bucket at 18:00 on 2026-05-10; quarter bucket at 04:30 on 2026-05-11!
        check(uSh.days().size() == 2 && uSh.days().containsKey("2026-05-10") && uSh.days().containsKey("2026-05-11"),
            "Asia/Shanghai shifts 20:30 UTC quarter bucket to next local day 2026-05-11");
        check(uSh.days().get("2026-05-10").hours24()[18] == 2L
            && uSh.days().get("2026-05-11").hours24()[4] == 3L,
            "Asia/Shanghai local hours24 shifted by +8");
        check(UsageModels.DayTotals.EMPTY.cacheHitPercent() == -1, "cacheHitPercent == -1 when empty");
    }

    private static void testUsageMonthStatsHeatmapPartialAndAggregates() {
        TimeZone utc = TimeZone.getTimeZone("UTC");
        // Now = 2026-05-10 15:00 UTC (Sunday). May 1, 2026 is Friday -> monBasedWeekday = 4.
        // April 2026 has 30 days:
        //   Apr 1..10 (first 10 days): 10 msgs on Apr 5
        //   Apr 20 (after day 10):     90 msgs on Apr 20 (must be excluded from partial May comparison, included in full Apr!)
        // March 2026: 50 msgs on Mar 15
        // May 2026:
        //   May 1 (hr 9):  4 msgs
        //   May 2 (hr 14): 6 msgs
        //   May 3 (hr 14): 8 msgs  -> streak 3, topDay=3 (8 msgs), peakHour=14 (14 msgs)
        //   May 5 (hr 10): 2 msgs  -> streak 1 after gap on May 4; total May = 20 msgs
        //   Models in May: 5 distinct models to verify top-4 slicing
        StringBuilder q = new StringBuilder();
        appendQuarter(q, utcMs(2026, 3, 15, 12, 0), 50, "{\"m1\":50}", true);
        appendQuarter(q, utcMs(2026, 4, 5, 10, 0), 10, "{\"m1\":10}", false);
        appendQuarter(q, utcMs(2026, 4, 20, 10, 0), 90, "{\"m1\":90}", false);
        appendQuarter(q, utcMs(2026, 5, 1, 9, 0), 4, "{\"mA\":50,\"mE\":2}", false);
        appendQuarter(q, utcMs(2026, 5, 2, 14, 0), 6, "{\"mB\":40,\"mC\":30}", false);
        appendQuarter(q, utcMs(2026, 5, 3, 14, 0), 8, "{\"mD\":20,\"mA\":10}", false);
        appendQuarter(q, utcMs(2026, 5, 5, 10, 0), 2, "{\"mE\":3}", false);

        long nowMs = utcMs(2026, 5, 10, 15, 0);
        UsageModels.UsageData data = UsageModels.parseUsage("{\"quarters\":{" + q + "},\"now\":" + nowMs + "}", utc);

        // Current partial month: May 2026 (month0 = 4)
        UsageModels.MonthStats may = UsageModels.monthStats(data, 2026, 4, nowMs, utc);
        check(may.partial(), "May 2026 is partial on May 10");
        check(may.daysInMonth() == 31 && may.cal().size() == 31, "May has 31 calendar days");
        check(may.firstWeekdayMon0() == 4, "May 1, 2026 is Friday -> monBasedWeekday 4");
        check(may.cal().get(0).weekdayMon0() == 4 && !may.cal().get(0).future() && !may.cal().get(0).isToday(),
            "May 1 cal cell");
        check(may.cal().get(9).dayOfMonth() == 10 && may.cal().get(9).weekdayMon0() == 6
            && may.cal().get(9).isToday() && !may.cal().get(9).future(),
            "May 10 is Sunday (mon0=6) and isToday=true, future=false");
        check(may.cal().get(10).dayOfMonth() == 11 && may.cal().get(10).weekdayMon0() == 0
            && may.cal().get(10).future() && !may.cal().get(10).isToday(),
            "May 11 is Monday (mon0=0) and future=true");
        check(may.tot().m() == 20L, "May total msgs == 20");
        check(may.prev().m() == 10L, "partial May compares against Apr 1..10 only (10 msgs, excluding Apr 20)");
        check(Integer.valueOf(100).equals(may.deltaPercent()), "deltaPercent == +100% (20 vs 10)");
        check(may.activeDays() == 4 && may.bestStreak() == 3 && may.topDayOfMonth() == 3 && may.topMsgs() == 8L,
            "activeDays=4, bestStreak=3, topDay=3, topMsgs=8");
        check(may.peakHour() == 14, "peakHour == 14 (6+8=14 msgs)");

        // Top 4 models sorted descending
        List<UsageModels.NameValue> top4 = UsageModels.sortedTop(may.tot().modelTurns(), 4);
        check(top4.size() == 4
            && "mA".equals(top4.get(0).name()) && top4.get(0).value() == 60L
            && "mB".equals(top4.get(1).name()) && top4.get(1).value() == 40L
            && "mC".equals(top4.get(2).name()) && top4.get(2).value() == 30L
            && "mD".equals(top4.get(3).name()) && top4.get(3).value() == 20L,
            "top 4 models sorted descending (mE=5 excluded)");
        check(may.models().size() == 5 && "mE".equals(may.models().get(4).name()), "monthStats.models has all 5 sorted");

        // Full past month: April 2026 (month0 = 3)
        UsageModels.MonthStats apr = UsageModels.monthStats(data, 2026, 3, nowMs, utc);
        check(!apr.partial() && apr.daysInMonth() == 30, "April 2026 is full past month (30 days)");
        check(apr.tot().m() == 100L && apr.prev().m() == 50L && Integer.valueOf(100).equals(apr.deltaPercent()),
            "full April (100) compares against full March (50)");
        check(!apr.cal().get(29).future() && !apr.cal().get(29).isToday(), "past month has no future/today cells");

        // Partial month on Mar 31 vs shorter Feb (28 days): clamps pEnd to full Feb
        long mar31Ms = utcMs(2026, 3, 31, 12, 0);
        UsageModels.UsageData febData = UsageModels.parseUsage(
            "{\"quarters\":{\"" + (utcMs(2026, 2, 28, 12, 0) / 900_000L) + "\":{\"m\":7}}}", utc);
        UsageModels.MonthStats mar = UsageModels.monthStats(febData, 2026, 2, mar31Ms, utc);
        check(mar.partial() && mar.prev().m() == 7L && mar.deltaPercent().equals(-100),
            "partial Mar 31 clamps prev range to end of Feb");

        // todayTotals, currentMonthTotals, last14Days, last12Months
        check(UsageModels.todayTotals(data, utcMs(2026, 5, 3, 20, 0), utc).m() == 8L, "todayTotals on May 3");
        check(UsageModels.currentMonthTotals(data, nowMs, utc).m() == 20L, "currentMonthTotals in May");
        List<UsageModels.DailyPoint> d14 = UsageModels.last14Days(data, nowMs, utc);
        check(d14.size() == 14 && "2026-04-27".equals(d14.get(0).dayKey()) && "2026-05-10".equals(d14.get(13).dayKey())
            && d14.get(6).msgs() == 8L, "last14Days spans 14 days ending on nowMs");
        List<UsageModels.MonthBar> m12 = UsageModels.last12Months(data, nowMs, utc);
        check(m12.size() == 12 && m12.get(11).year() == 2026 && m12.get(11).month0() == 4 && m12.get(11).msgs() == 20L
            && m12.get(10).msgs() == 100L && m12.get(9).msgs() == 50L,
            "last12Months spans 12 months with accurate totals");
    }

    private static void appendQuarter(StringBuilder sb, long tsMs, long m, String mdJson, boolean first) {
        if (!first) sb.append(',');
        sb.append('"').append(tsMs / 900_000L).append("\":{\"m\":").append(m).append(",\"t\":").append(m)
            .append(",\"md\":").append(mdJson).append('}');
    }

    private static void testUsageLoginStatusMultiGroupAndWindows() {
        // Logged out ignores limits even if present
        UsageModels.LoginStatus loggedOut = UsageModels.parseLoginStatus(
            "{\"loggedIn\":false,\"unknown\":true,\"stale\":true,\"email\":\"a@b.c\",\"limits\":{\"credits\":10}}");
        check(!loggedOut.loggedIn() && loggedOut.unknown() && loggedOut.stale() && loggedOut.limits() == null,
            "loggedOut sets limits to null");

        // Multi-group limits (gemini + 3p + empty inactive group)
        String multiJson = "{"
            + "\"loggedIn\":true,\"email\":\"dev@HachiNeo.app\",\"credits\":250,"
            + "\"limits\":{"
            + "  \"at\":1700000000000,\"stale\":false,\"staleReason\":\"\","
            + "  \"groups\":["
            + "    {\"key\":\"gemini\",\"name\":\"Gemini Pool\",\"shortName\":\"Gemini\","
            + "     \"fiveHour\":{\"id\":\"g5\",\"used\":35.6,\"resetsAt\":2000},"
            + "     \"sevenDay\":{\"id\":\"g7\",\"used\":12.0,\"remaining\":88.0,\"resetsAt\":5000}},"
            + "    {\"key\":\"3p\",\"name\":\"Third-Party\",\"shortName\":\"\","
            + "     \"fiveHour\":{\"id\":\"c5\",\"used\":108.4,\"resetsAt\":3000}},"
            + "    {\"key\":\"empty\",\"name\":\"Empty\"}"
            + "  ]"
            + "}}";
        UsageModels.LoginStatus st = UsageModels.parseLoginStatus(multiJson);
        check(st.loggedIn() && "dev@HachiNeo.app".equals(st.email()) && st.limits() != null, "loggedIn parsed");
        UsageModels.QuotaLimits lim = st.limits();
        check(lim.credits() == 250 && lim.hasAnyWindow() && lim.activeGroups().size() == 2,
            "credits fallback from root, inactive group filtered out");

        // selectGroup precedence: wantedKey > curModel heuristic (claude/gpt -> 3p, else gemini) > first active
        check("3p".equals(lim.selectGroup("3p", "gemini-2.5-pro").key()), "selectGroup honors explicit wantedKey");
        check("3p".equals(lim.selectGroup("", "claude-sonnet-4-5").key()), "selectGroup claude -> 3p");
        check("3p".equals(lim.selectGroup(null, "GPT-5").key()), "selectGroup gpt -> 3p");
        check("gemini".equals(lim.selectGroup("", "gemini-2.5-pro").key()), "selectGroup gemini -> gemini");
        check("3p".equals(lim.selectGroup("missing-key", "claude-opus-4-6").key()),
            "selectGroup unknown wantedKey falls back to curModel default");
        check("Third-Party".equals(lim.selectGroup("3p", "").displayName())
            && "Gemini".equals(lim.selectGroup("gemini", "").displayName()),
            "QuotaGroup.displayName prefers shortName then name");

        // Bar clamping & remaining fallback
        UsageModels.QuotaWindow g5 = lim.selectGroup("gemini", "").fiveHour();
        UsageModels.QuotaWindow c5 = lim.selectGroup("3p", "").fiveHour();
        checkClose(g5.remaining(), 64.4, 1e-6, "remaining falls back to 100 - used");
        check(g5.usedPercentRounded() == 36 && c5.usedPercentRounded() == 108 && c5.barPercentClamped() == 100,
            "usedPercentRounded and barPercentClamped");

        // Multi-group windows carry groupPrefix
        List<UsageModels.LabeledWindow> gWins = lim.windows(1000L);
        check(gWins.size() == 3 && "Gemini".equals(gWins.get(0).groupPrefix())
            && "5h".equals(gWins.get(0).windowKind()) && "wk".equals(gWins.get(1).windowKind())
            && "Third-Party".equals(gWins.get(2).groupPrefix()),
            "multi-group windows include group prefixes");

        // Single-pool with modelWeek filtering expired vs unexpired vs resetsAt<=0
        String singleJson = "{"
            + "\"loggedIn\":true,\"limits\":{"
            + "  \"credits\":50,"
            + "  \"fiveHour\":{\"used\":20,\"resetsAt\":2000},"
            + "  \"sevenDay\":{\"used\":40,\"resetsAt\":5000},"
            + "  \"modelWeek\":{"
            + "    \"opus\":{\"used\":75,\"resetsAt\":1500},"
            + "    \"sonnet\":{\"used\":10,\"resetsAt\":0}"
            + "  }"
            + "}}";
        UsageModels.QuotaLimits singleLim = UsageModels.parseLoginStatus(singleJson).limits();
        check(singleLim.credits() == 50 && singleLim.selectGroup("", "") == null, "no groups -> selectGroup null");
        List<UsageModels.LabeledWindow> wBefore = singleLim.windows(1000L);
        check(wBefore.size() == 4 && "Opus".equals(wBefore.get(2).modelSuffix())
            && "Sonnet".equals(wBefore.get(3).modelSuffix()),
            "modelWeek includes unexpired opus and resetsAt=0 sonnet");
        List<UsageModels.LabeledWindow> wAfter = singleLim.windows(1500L);
        check(wAfter.size() == 3 && "wk-sonnet".equals(wAfter.get(2).key()),
            "modelWeek omits expired opus when resetsAt <= nowSec");
    }

    private static void testUsageBillingNiceStepCsvBomAndFormatters() {
        TimeZone utc = TimeZone.getTimeZone("UTC");
        UsageModels.BillingInfo billErr = UsageModels.parseBilling("{\"id\":\"acct1\",\"error\":\"unauthorized\"}", utc);
        check("acct1".equals(billErr.id()) && "unauthorized".equals(billErr.error()) && !billErr.hasAnyData(),
            "parseBilling error branch");

        long nowMs = System.currentTimeMillis();
        long todayMid = UsageModels.localDayStart(nowMs, utc).getTimeInMillis();
        long inTodayBucket = nowMs + 10_000L; // hMs + HOUR_MS > mid even across UTC midnight tick
        long oldBucket = todayMid - 48L * 3_600_000L; // 2 days ago
        String billJson = "{"
            + "\"id\":\"acct1\",\"since\":1700000000000,"
            + "\"tok\":["
            + "  [" + inTodayBucket + ",100,50,25],"
            + "  [" + oldBucket + ",300,150,75],"
            + "  [123,45]"
            + "],"
            + "\"tokOld\":{\"in\":1000,\"out\":500,\"cache\":200}"
            + "}";
        UsageModels.BillingInfo bill = UsageModels.parseBilling(billJson, utc);
        check(bill.error().isEmpty() && bill.hasTok() && bill.hasAnyData()
            && bill.todayIn() == 100L && bill.todayOut() == 50L && bill.todayCache() == 25L && bill.todayTotal() == 175L
            && bill.totalIn() == 1400L && bill.totalOut() == 700L && bill.totalCache() == 300L,
            "parseBilling splits today vs historical + tokOld and skips malformed short rows");

        // niceYStep
        checkClose(UsageModels.niceYStep(0.0), 1.0, 1e-9, "niceYStep(0) -> 1");
        checkClose(UsageModels.niceYStep(4.0), 1.0, 1e-9, "niceYStep(4) -> 1");
        checkClose(UsageModels.niceYStep(5.0), 2.0, 1e-9, "niceYStep(5) -> 2");
        checkClose(UsageModels.niceYStep(9.0), 2.5, 1e-9, "niceYStep(9) -> 2.5");
        checkClose(UsageModels.niceYStep(150.0), 100.0, 1e-9, "niceYStep(150) -> 100");
        checkClose(UsageModels.niceYStep(450.0), 200.0, 1e-9, "niceYStep(450) -> 200");
        checkClose(UsageModels.niceYStep(950.0), 250.0, 1e-9, "niceYStep(950) -> 250");

        // UTF-8 BOM CSV output + sorting + RFC4180 escaping
        String csvJson = "{\"hours\":{"
            + "\"" + (utcMs(2026, 5, 2, 10, 0) / 3_600_000L) + "\":{\"m\":2,\"t\":3,\"tl\":1,\"i\":10,\"o\":20,\"c\":5},"
            + "\"" + (utcMs(2026, 5, 1, 10, 0) / 3_600_000L) + "\":{\"m\":1,\"t\":2,\"tl\":0,\"i\":5,\"o\":6,\"c\":1}"
            + "}}";
        UsageModels.UsageData csvData = UsageModels.parseUsage(csvJson, utc);
        String[] customHeaders = { "Date", "Msgs,Count", "\"Turns\"", "Tools", "In", "Out", "Cache" };
        byte[] bomBytes = UsageModels.buildUsageCsvBytes(csvData, customHeaders);
        check(bomBytes.length > 3 && (bomBytes[0] & 0xFF) == 0xEF
            && (bomBytes[1] & 0xFF) == 0xBB && (bomBytes[2] & 0xFF) == 0xBF,
            "buildUsageCsvBytes starts with UTF-8 BOM EF BB BF");
        String decoded = new String(bomBytes, 3, bomBytes.length - 3, StandardCharsets.UTF_8);
        String[] lines = decoded.split("\n");
        check(lines.length == 3
            && "Date,\"Msgs,Count\",\"\"\"Turns\"\"\",Tools,In,Out,Cache".equals(lines[0])
            && "2026-05-01,1,2,0,5,6,1".equals(lines[1])
            && "2026-05-02,2,3,1,10,20,5".equals(lines[2]),
            "CSV escapes special header chars and sorts rows chronologically");
        check(UsageModels.buildUsageCsv(csvData, new String[] { "short" }).startsWith("日期,消息,回复轮数"),
            "invalid header length falls back to default headers");

        // Compact formatters & model helpers
        check("0".equals(UsageModels.formatCompactTokens(-5)) && "0".equals(UsageModels.formatCompactTokens(0))
            && "999".equals(UsageModels.formatCompactTokens(999))
            && "1K".equals(UsageModels.formatCompactTokens(1_000L))
            && "1.5K".equals(UsageModels.formatCompactTokens(1_500L))
            && "1M".equals(UsageModels.formatCompactTokens(1_000_000L))
            && "1.25M".equals(UsageModels.formatCompactTokens(1_250_000L))
            && "1.2M".equals(UsageModels.formatCompactTokens(1_200_000L))
            && "2.35B".equals(UsageModels.formatCompactTokens(2_345_000_000L)),
            "formatCompactTokens");
        check("1.3M".equals(UsageModels.formatCompactCount(1_250_000L))
            && "2.3B".equals(UsageModels.formatCompactCount(2_345_000_000L)),
            "formatCompactCount uses 1 decimal for M/B");
        check("1,234,567".equals(UsageModels.formatGrouped(1_234_567L)), "formatGrouped");
        check("sonnet-4-5".equals(UsageModels.shortPosterModel("claude-sonnet-4-5-20250929"))
            && "gpt-4o".equals(UsageModels.shortPosterModel("gpt-4o-20241120"))
            && "".equals(UsageModels.shortPosterModel("")),
            "shortPosterModel strips claude- prefix and -YYYYMMDD suffix");
        check("Opus 4.6".equals(UsageModels.prettyModel("claude-opus-4-6-20260101"))
            && "gemini-2.5-pro".equals(UsageModels.prettyModel("gemini-2.5-pro")),
            "UsageModels.prettyModel");
    }

    // ── 4. EnergyModels ───────────────────────────────────────────────────

    private static void testEnergyReportAndSystemParsing() {
        long t0 = utcMs(2026, 5, 10, 8, 0);
        String reportJson = "{"
            + "\"view\":\"hour\",\"now\":" + (t0 + 7_200_000L) + ",\"since\":" + t0 + ","
            + "\"native\":true,"
            + "\"bars\":["
            + "  {\"t\":" + t0 + ",\"c\":12.5,\"f\":300.0,\"s\":180.0,\"d\":2.5},"
            + "  {\"t\":" + (t0 + 3_600_000L) + ",\"c\":25.0,\"f\":600.0,\"s\":420.0,\"d\":4.0}"
            + "],"
            + "\"levels\":["
            + "  [" + t0 + ",85,false],"
            + "  [" + (t0 + 600_000L) + ",105,1],"
            + "  [0,50,false],"
            + "  [" + (t0 + 1_200_000L) + ",-5,0],"
            + "  [999,50]"
            + "],"
            + "\"battery\":{\"level\":82,\"charging\":false,\"currentUa\":-452300,\"temp\":34.5,\"screen\":true},"
            + "\"sys\":{"
            + "  \"at\":1700000000000,\"cap\":5000,\"used\":800,\"sinceMs\":3600000,\"apps\":42,"
            + "  \"me\":{\"mah\":120.4,\"screen\":45.2,\"cpuMs\":95000,\"fgMs\":600000,\"rank\":2},"
            + "  \"top\":[{\"name\":\"Screen\",\"mah\":320.0,\"me\":false},{\"name\":\"HachiNeo\",\"mah\":120.4,\"me\":true},{\"name\":\"\",\"mah\":5}]"
            + "}}";
        EnergyModels.EnergyReport rep = EnergyModels.parseEnergyReport(reportJson);
        check(EnergyModels.VIEW_HOUR.equals(rep.view()) && rep.nativeLayer() && rep.hasAnyData(),
            "parseEnergyReport view, native layer flag, hasAnyData");
        check(rep.bars().size() == 2 && rep.latestBar().cpuSec() == 25.0, "bars parsed & latestBar");
        EnergyModels.EnergyBar sumAll = rep.sumSelected(-1);
        checkClose(sumAll.cpuSec(), 37.5, 1e-6, "sumSelected(-1) sums cpuSec");
        checkClose(sumAll.dropPct(), 6.5, 1e-6, "sumSelected(-1) sums dropPct");
        checkClose(rep.sumSelected(0).cpuSec(), 12.5, 1e-6, "sumSelected(0) picks index 0");
        checkClose(EnergyModels.maxCpuSec(rep.bars()), 25.0, 1e-6, "maxCpuSec");
        checkClose(EnergyModels.maxDropPct(rep.bars()), 4.0, 1e-6, "maxDropPct");
        checkClose(EnergyModels.maxScreenOrFgSec(rep.bars()), 600.0, 1e-6, "maxScreenOrFgSec");

        // levels clamping & skipping invalid rows
        check(rep.levels().size() == 3
            && rep.levels().get(0).levelPct() == 85f && !rep.levels().get(0).charging()
            && rep.levels().get(1).levelPct() == 100f && rep.levels().get(1).charging()
            && rep.levels().get(2).levelPct() == 0f && !rep.levels().get(2).charging(),
            "levels clamp [0,100], accept bool/numeric charging, skip ts<=0 and short rows");

        // BatteryNow currentUa -> mA
        check(rep.battery() != null && !rep.battery().charging() && rep.battery().screenOn()
            && rep.battery().tempC() == 34.5, "battery fields");
        checkClose(rep.battery().currentMaAbs(), 452.3, 1e-6, "currentMaAbs divides abs(uA) by 1000");
        check("452 mA".equals(rep.battery().formattedMa()), "formattedMa >= 10 rounds integer");
        EnergyModels.BatteryNow smallCur = new EnergyModels.BatteryNow(50, true, 8450, true, 30, false);
        check("8.5 mA".equals(smallCur.formattedMa()), "formattedMa < 10 keeps 1 decimal");
        EnergyModels.BatteryNow noCur = new EnergyModels.BatteryNow(50, false, 0, false, 30, false);
        check(noCur.currentMaAbs() < 0.0 && "".equals(noCur.formattedMa()), "no current -> -1 and empty string");

        // Shizuku sys estimates
        check(rep.sys() != null && rep.sys().capMah() == 5000.0 && rep.sys().usedMah() == 800.0
            && rep.sys().appCount() == 42 && rep.sys().me() != null && rep.sys().me().rank() == 2
            && "15%".equals(rep.sys().mySharePercent()) && rep.sys().top().size() == 2
            && rep.sys().top().get(1).me(),
            "Shizuku sys estimates, mySharePercent, top list skips empty names");

        // native=false, day/week string dayKey bars, and /api/energy/system endpoint
        EnergyModels.EnergyReport nonNative = EnergyModels.parseEnergyReport("{\"view\":\"unknown\",\"native\":false}");
        check(EnergyModels.VIEW_HOUR.equals(nonNative.view()) && !nonNative.nativeLayer() && !nonNative.hasAnyData(),
            "native=false and unknown view normalized to hour");

        EnergyModels.EnergyReport dayRep = EnergyModels.parseEnergyReport(
            "{\"view\":\"day\",\"native\":true,\"bars\":[{\"t\":\"2026-05-09\",\"c\":10,\"f\":60,\"s\":30,\"d\":3.5}]}");
        check(EnergyModels.VIEW_DAY.equals(dayRep.view()) && dayRep.bars().size() == 1
            && "2026-05-09".equals(dayRep.bars().get(0).dayKey()) && dayRep.bars().get(0).timeMs() == 0L,
            "parseEnergyReport view=day parses string dayKey");

        EnergyModels.EnergyReport weekRep = EnergyModels.parseEnergyReport(
            "{\"view\":\"week\",\"native\":true,\"bars\":[{\"t\":\"2026-05-04\",\"c\":40,\"f\":120,\"s\":90,\"d\":11}]}");
        check(EnergyModels.VIEW_WEEK.equals(weekRep.view()) && "2026-05-04".equals(weekRep.bars().get(0).dayKey()),
            "parseEnergyReport view=week parses string dayKey");

        EnergyModels.SystemQueryResult sysOk = EnergyModels.parseSystemResult(
            "{\"ok\":true,\"sys\":{\"at\":1000,\"cap\":4500,\"used\":0,\"me\":{\"mah\":50,\"rank\":0}}}");
        check(sysOk.ok() && sysOk.sys() != null && "—".equals(sysOk.sys().mySharePercent())
            && sysOk.sys().me().rank() == 1, "parseSystemResult ok, usedMah==0 share='—', rank clamped >= 1");

        EnergyModels.SystemQueryResult sysNoData = EnergyModels.parseSystemResult("{\"ok\":true,\"message\":\"empty\"}");
        check(!sysNoData.ok() && "empty".equals(sysNoData.message()), "parseSystemResult ok=true with null sys -> ok=false");

        EnergyModels.SystemQueryResult sysErr = EnergyModels.parseSystemResult("{\"ok\":false,\"error\":\"shizuku denied\"}");
        check(!sysErr.ok() && "shizuku denied".equals(sysErr.message()), "parseSystemResult falls back to error field");
    }

    private static void testEnergyGapSplittingChargingBandsAndLabels() {
        long base = 1_700_000_000_000L;
        long min = 60_000L;
        List<EnergyModels.BatterySample> samples = List.of(
            new EnergyModels.BatterySample(base, 80f, false),
            new EnergyModels.BatterySample(base + 10 * min, 79f, true),
            new EnergyModels.BatterySample(base + 20 * min, 85f, true),
            new EnergyModels.BatterySample(base + 50 * min, 95f, true), // +30m == 1_800_000ms: SAME segment (> gap), but NOT linked in charging band (< gap)!
            new EnergyModels.BatterySample(base + 81 * min, 94f, false), // +31m > 30m: NEW segment (isolated -> dropped!)
            new EnergyModels.BatterySample(base + 120 * min, 90f, true), // +39m > 30m: NEW segment
            new EnergyModels.BatterySample(base + 130 * min, 93f, true), // +10m: linked band 2
            new EnergyModels.BatterySample(base + 140 * min, 96f, false)
        );

        List<List<EnergyModels.BatterySample>> segs = EnergyModels.splitLevelSegments(samples, 0L);
        check(segs.size() == 2 && segs.get(0).size() == 4 && segs.get(1).size() == 3,
            "30-min gap splitting keeps ==30m in segment, splits >30m, drops isolated single sample");

        List<EnergyModels.TimeBand> bands = EnergyModels.extractChargingBands(samples, 0L);
        check(bands.size() == 2
            && bands.get(0).startMs() == base + 10 * min && bands.get(0).endMs() == base + 20 * min
            && bands.get(1).startMs() == base + 120 * min && bands.get(1).endMs() == base + 130 * min,
            "extractChargingBands builds bands for consecutive charging samples with delta < 30m");

        // Isolated single charging point produces no band
        List<EnergyModels.BatterySample> isolatedChg = List.of(
            new EnergyModels.BatterySample(base, 50f, false),
            new EnergyModels.BatterySample(base + 5 * min, 51f, true),
            new EnergyModels.BatterySample(base + 10 * min, 50f, false)
        );
        check(EnergyModels.extractChargingBands(isolatedChg, 0L).isEmpty(), "isolated charging sample yields no band");
        check(EnergyModels.splitLevelSegments(List.of(samples.get(0)), 0L).isEmpty(), "single sample -> empty segments");

        // View intervals, formatters, labels
        check(EnergyModels.labelIntervalForView(EnergyModels.VIEW_HOUR) == 6
            && EnergyModels.labelIntervalForView(EnergyModels.VIEW_DAY) == 2
            && EnergyModels.labelIntervalForView(EnergyModels.VIEW_WEEK) == 3,
            "labelIntervalForView");
        check("0%".equals(EnergyModels.formatPct1(-1)) && "12%".equals(EnergyModels.formatPct1(12.0))
            && "12.5%".equals(EnergyModels.formatPct1(12.46)), "formatPct1");
        check("100 mAh".equals(EnergyModels.formatMah1(100.0)) && "12.3 mAh".equals(EnergyModels.formatMah1(12.34)),
            "formatMah1");
        check("0s".equals(EnergyModels.formatDuration(0)) && "45s".equals(EnergyModels.formatDuration(45_000))
            && "5m 07s".equals(EnergyModels.formatDuration(307_000))
            && "2h 05m".equals(EnergyModels.formatDuration(7_500_000)),
            "formatDuration");

        TimeZone utc = TimeZone.getTimeZone("UTC");
        EnergyModels.EnergyBar hrBar = new EnergyModels.EnergyBar(utcMs(2026, 5, 10, 9, 0), "", 0, 0, 0, 0);
        check("09".equals(EnergyModels.labelForBar(hrBar, EnergyModels.VIEW_HOUR, false, utc))
            && "09:00–10:00".equals(EnergyModels.labelForBar(hrBar, EnergyModels.VIEW_HOUR, true, utc)),
            "labelForBar hour short & long");
        EnergyModels.EnergyBar dayBar = new EnergyModels.EnergyBar(0, "2026-05-28", 0, 0, 0, 0);
        check("5/28".equals(EnergyModels.labelForBar(dayBar, EnergyModels.VIEW_DAY, false, utc))
            && "5/28".equals(EnergyModels.labelForBar(dayBar, EnergyModels.VIEW_DAY, true, utc))
            && "5/28 – 6/3".equals(EnergyModels.labelForBar(dayBar, EnergyModels.VIEW_WEEK, true, utc)),
            "labelForBar day & week cross-month range");
    }

    // ── 5. ExtCoreModels ──────────────────────────────────────────────────

    private static void testExtCoreModulesDisambiguationChainAndUsedBy() {
        check(!ExtCoreModels.parseModules("{\"supported\":true,\"modular\":false}").active(),
            "modular=false -> active() == false");

        String modsJson = "{"
            + "\"supported\":true,\"modular\":true,\"snapshot\":\"2026-05-01\",\"release\":\"v3\",\"free\":2147483648,"
            + "\"items\":["
            + "  {\"id\":\"core\",\"kind\":\"core\",\"required\":true,\"name\":{\"zh\":\"核心\",\"en\":\"Core\"},"
            + "   \"download\":1000,\"installed\":5000,\"state\":\"absent\"},"
            + "  {\"id\":\"lib-ssl\",\"kind\":\"shared\",\"required\":false,\"name\":{\"zh\":\"安全库\",\"en\":\"Crypto Lib\"},"
            + "   \"deps\":[\"core\"],\"download\":100,\"installed\":300,\"state\":\"absent\","
            + "   \"usedBy\":{\"modules\":[\"py\",\"missing-mod\"],\"components\":[\"ffmpeg\"],\"pkgs\":[\"curl\"]}},"
            + "  {\"id\":\"lib-zlib\",\"kind\":\"shared\",\"required\":false,\"name\":{\"zh\":\"压缩 zlib 库\",\"en\":\"zlib library\"},"
            + "   \"download\":50,\"installed\":120,\"state\":\"ok\"},"
            + "  {\"id\":\"lib-net\",\"kind\":\"shared\",\"required\":false,\"name\":{\"zh\":\"网络库\",\"en\":\"Net Lib\"},"
            + "   \"deps\":[\"lib-ssl\",\"lib-zlib\"],\"download\":200,\"installed\":500,\"state\":\"absent\"},"
            + "  {\"id\":\"py\",\"kind\":\"lang\",\"required\":false,\"name\":{\"zh\":\"Python\",\"en\":\"Python\"},"
            + "   \"deps\":[\"lib-net\",\"lib-ssl\"],\"download\":400,\"installed\":1200,\"state\":\"absent\","
            + "   \"progress\":{\"phase\":\"downloading\",\"done\":100,\"total\":400,\"via\":\"mirror\",\"current\":\"py.tar\"}}"
            + "]}";
        ExtCoreModels.ModulesResponse resp = ExtCoreModels.parseModules(modsJson);
        check(resp.active() && "2026-05-01".equals(resp.snapshot()) && "v3".equals(resp.release())
            && resp.freeBytes() == 2147483648L && resp.installedCount() == 1 && resp.items().size() == 5,
            "parseModules active metadata & installedCount");

        // Shared lib-* disambiguation
        ExtCoreModels.ModuleItem libSsl = resp.items().get(1);
        ExtCoreModels.ModuleItem libZlib = resp.items().get(2);
        ExtCoreModels.ModuleItem py = resp.items().get(4);
        check("安全库（ssl）".equals(libSsl.displayLabel(true))
            && "Crypto Lib (ssl)".equals(libSsl.displayLabel(false)),
            "shared lib-* appends disambiguation tag when not in base name");
        check("压缩 zlib 库".equals(libZlib.displayLabel(true))
            && "zlib library".equals(libZlib.displayLabel(false)),
            "shared lib-* does NOT duplicate tag when already contained in name");
        check("Python".equals(py.displayLabel(true)) && py.isBusy() && !libSsl.isBusy(),
            "non-shared module label & isBusy");

        // resolveInstallChain: transitive deps in order, skips required (core) & installed (lib-zlib), deduplicates diamond (lib-ssl)
        List<ExtCoreModels.ModuleItem> chain = ExtCoreModels.resolveInstallChain(resp.items(), "py");
        check(chain.size() == 3
            && "lib-ssl".equals(chain.get(0).id())
            && "lib-net".equals(chain.get(1).id())
            && "py".equals(chain.get(2).id()),
            "resolveInstallChain topological order skipping required/installed and deduplicating diamond");
        check(ExtCoreModels.chainDownloadBytes(chain) == 700L, "chainDownloadBytes sums chain downloads");

        // Cycle safety in resolveInstallChain
        ExtCoreModels.ModuleItem cycA = new ExtCoreModels.ModuleItem(
            "a", "lang", false, ExtCoreModels.LangText.EMPTY, ExtCoreModels.LangText.EMPTY,
            List.of(), List.of("b"), List.of(), List.of(), List.of(), List.of(), 10, 0, 0, "absent", null, "", ExtCoreModels.ModUsedBy.EMPTY, "");
        ExtCoreModels.ModuleItem cycB = new ExtCoreModels.ModuleItem(
            "b", "lang", false, ExtCoreModels.LangText.EMPTY, ExtCoreModels.LangText.EMPTY,
            List.of(), List.of("a"), List.of(), List.of(), List.of(), List.of(), 20, 0, 0, "absent", null, "", ExtCoreModels.ModUsedBy.EMPTY, "");
        List<ExtCoreModels.ModuleItem> cycChain = ExtCoreModels.resolveInstallChain(List.of(cycA, cycB), "a");
        check(cycChain.size() == 2 && "b".equals(cycChain.get(0).id()) && "a".equals(cycChain.get(1).id()),
            "resolveInstallChain handles cyclic deps safely");

        // usedBy label resolution
        List<String> usedByLabels = ExtCoreModels.resolveModUsedByLabels(libSsl, resp.items(), true);
        check(List.of("Python", "missing-mod", "ffmpeg", "pkg curl").equals(usedByLabels),
            "resolveModUsedByLabels resolves module labels, fallback raw ID, components, and pkg prefix");

        ExtCoreModels.ExtOffState offState = ExtCoreModels.parseExtOff("{\"comp\":[\"c1\"],\"mod\":[\"m1\",\"m2\"]}");
        check(offState.comp().equals(Set.of("c1")) && offState.mod().equals(Set.of("m1", "m2")), "parseExtOff");
    }

    private static void testExtCoreComponentsPollStorageAndPurge() {
        check(!ExtCoreModels.parseComponents("{\"supported\":false}").supported(), "unsupported components");

        String compsJson = "{"
            + "\"supported\":true,\"devkit\":\"r2\",\"indexError\":\"\",\"refreshing\":true,\"allowUnsigned\":false,"
            + "\"items\":["
            + "  {\"id\":\"ffmpeg\",\"name\":{\"zh\":\"音视频\",\"en\":\"FFmpeg\"},\"desc\":\"Media tool\","
            + "   \"version\":\"7.1\",\"installedVersion\":\"7.0\",\"bytes\":10485760,\"installed\":20971520,"
            + "   \"available\":true,\"state\":\"ok\",\"category\":\"media\",\"signed\":true,\"verified\":true,"
            + "   \"needs\":{\"gpu\":\"vulkan\"},"
            + "   \"requires\":[{\"id\":\"lib-a\",\"name\":{\"zh\":\"库A\",\"en\":\"LibA\"},\"ok\":true},"
            + "               {\"id\":\"lib-b\",\"name\":{\"zh\":\"库B\",\"en\":\"LibB\"},\"ok\":false}]},"
            + "  {\"id\":\"tool-x\",\"name\":\"ToolX\",\"version\":\"1.0\",\"installed\":5000,\"state\":\"installing\","
            + "   \"category\":\"unknown-cat\",\"signed\":false}"
            + "]}";
        ExtCoreModels.ComponentsResponse comps = ExtCoreModels.parseComponents(compsJson);
        check(comps.supported() && "r2".equals(comps.devkit()) && comps.refreshing() && comps.items().size() == 2,
            "parseComponents metadata");
        ExtCoreModels.ComponentItem c0 = comps.items().get(0);
        ExtCoreModels.ComponentItem c1 = comps.items().get(1);
        check("7.0 → 7.1".equals(c0.versionDisplay()) && "media".equals(c0.effectiveCategory())
            && "vulkan".equals(c0.gpuNeed()) && !c0.isBusy()
            && c0.missingRequires().size() == 1 && "lib-b".equals(c0.missingRequires().get(0).id()),
            "ComponentItem versionDisplay upgrade arrow, category, gpuNeed, missingRequires");
        check("1.0".equals(c1.versionDisplay()) && "other".equals(c1.effectiveCategory())
            && c1.isBusy() && !c1.signed(), "unknown category -> other, installing -> isBusy");

        // Adaptive poll intervals
        check(ExtCoreModels.nextComponentPollDelayMs(true, true, true) == 1000L, "poll: moving -> 1000ms");
        check(ExtCoreModels.nextComponentPollDelayMs(false, true, true) == 1500L, "poll: netErr -> 1500ms");
        check(ExtCoreModels.nextComponentPollDelayMs(false, false, true) == 2000L, "poll: refreshing -> 2000ms");
        check(ExtCoreModels.nextComponentPollDelayMs(false, false, false) == 0L, "poll: idle -> 0ms");

        // Storage breakdown
        ExtCoreModels.ModulesResponse mods = ExtCoreModels.parseModules(
            "{\"supported\":true,\"modular\":true,\"free\":1000000,"
            + "\"items\":[{\"id\":\"m1\",\"installed\":300000,\"state\":\"ok\"},{\"id\":\"m2\",\"installed\":999999,\"state\":\"absent\"}]}");
        ExtCoreModels.StorageSummary storage = ExtCoreModels.StorageSummary.compute(mods, comps);
        check(storage.hasData() && storage.modBytes() == 300_000L && storage.compBytes() == 20_971_520L
            && storage.freeBytes() == 1_000_000L && storage.totalBytes() == 22_271_520L,
            "StorageSummary sums only installed modules & components + freeBytes");

        // Purge info
        Map<String, Object> purgeOk = new LinkedHashMap<>();
        purgeOk.put("data", Map.of("path", "/data/cache/ffmpeg", "bytes", 4096L));
        ExtCoreModels.PurgeInfo pi = ExtCoreModels.parsePurgeInfo(purgeOk);
        check(pi != null && "/data/cache/ffmpeg".equals(pi.path()) && pi.bytes() == 4096L, "parsePurgeInfo positive bytes");
        check(ExtCoreModels.parsePurgeInfo(Map.of("data", Map.of("path", "/x", "bytes", 0L))) == null,
            "parsePurgeInfo zero bytes -> null");
        check(ExtCoreModels.parsePurgeInfo(null) == null, "parsePurgeInfo null -> null");

        // Size & lang helpers
        check(ExtCoreModels.isZhLang("zh-CN") && ExtCoreModels.isZhLang("") && !ExtCoreModels.isZhLang("en-US"), "isZhLang");
        check("1 MB".equals(ExtCoreModels.formatMb(512)) && "2.0 GB".equals(ExtCoreModels.formatMb(2L << 30)), "formatMb");
        check("150 GB".equals(ExtCoreModels.formatGb(150L << 30)), "formatGb >= 100GB drops decimal");
        check("512 B".equals(ExtCoreModels.formatSize(512)) && "1.5 KB".equals(ExtCoreModels.formatSize(1536))
            && "2.0 MB".equals(ExtCoreModels.formatSize(2L << 20))
            && "1.50 GB".equals(ExtCoreModels.formatSize(1_610_612_736L)), "ExtCoreModels.formatSize");
    }

    private static void testExtCoreGhAuthPluginsAndSkills() {
        // /api/gh/auth
        String ghJson = "{"
            + "\"installed\":true,\"error\":\"\","
            + "\"accounts\":["
            + "  {\"login\":\"alice\",\"active\":true,\"ok\":true},"
            + "  {\"login\":\"bob\",\"active\":false,\"ok\":false},"
            + "  {\"login\":\"\",\"active\":true}"
            + "],"
            + "\"job\":{\"state\":\"waiting\",\"code\":\"ABCD-1234\",\"url\":\"\",\"error\":\"\",\"git\":true}"
            + "}";
        ExtCoreModels.GhAuthState gh = ExtCoreModels.parseGhAuth(ghJson);
        check(gh.installed() && gh.accounts().size() == 2 && "alice".equals(gh.accounts().get(0).login())
            && gh.accounts().get(0).active() && gh.accounts().get(0).ok()
            && !gh.accounts().get(1).active() && !gh.accounts().get(1).ok(),
            "parseGhAuth accounts parsed & empty login skipped");
        check(gh.job() != null && gh.job().isPolling() && "ABCD-1234".equals(gh.job().userCode())
            && "https://github.com/login/device".equals(gh.job().effectiveUrl())
            && Boolean.TRUE.equals(gh.job().gitOk()),
            "parseGhAuth waiting device-code job + default effectiveUrl");
        ExtCoreModels.GhAuthState ghDone = ExtCoreModels.parseGhAuth(
            "{\"installed\":true,\"job\":{\"state\":\"done\",\"url\":\"https://gh.corp/device\"}}");
        check(!ghDone.job().isPolling() && "https://gh.corp/device".equals(ghDone.job().effectiveUrl())
            && ghDone.job().gitOk() == null, "done job not polling, custom URL, nullable gitOk");

        // /api/ext/plugins
        ExtCoreModels.PluginsResponse pErr = ExtCoreModels.parsePlugins("{\"ok\":false,\"message\":\"cli missing\"}");
        check(!pErr.ok() && "cli missing".equals(pErr.message()) && pErr.installed().isEmpty(), "parsePlugins error");
        ExtCoreModels.PluginsResponse pOk = ExtCoreModels.parsePlugins(
            "{\"ok\":true,\"installed\":["
            + "{\"id\":\"droidhand@official\",\"version\":\"1.3.0-longcommitsha123456\",\"scope\":\"user\",\"enabled\":true,\"installedAt\":\"2026-05-01\"},"
            + "{\"id\":\"local-only\",\"version\":\"0.1.0\",\"scope\":\"project\",\"enabled\":false}"
            + "]}");
        check(pOk.ok() && pOk.installed().size() == 2, "parsePlugins ok");
        ExtCoreModels.PluginItem pl0 = pOk.installed().get(0);
        check("droidhand".equals(pl0.name()) && "official".equals(pl0.marketplace())
            && pl0.version().length() == 16 && pl0.enabled(),
            "PluginItem splits @marketplace and truncates version to 16 chars");
        check("local-only".equals(pOk.installed().get(1).name()) && "".equals(pOk.installed().get(1).marketplace())
            && !pOk.installed().get(1).enabled(), "PluginItem without @ has empty marketplace");

        // /api/ext/skills (all 4 modes + unknown fallback + import result)
        ExtCoreModels.SkillsResponse skErr = ExtCoreModels.parseSkills("{\"ok\":false,\"message\":\"no dir\"}");
        check(!skErr.ok() && "no dir".equals(skErr.message()), "parseSkills error");
        String skJson = "{"
            + "\"ok\":true,\"dir\":\"/home/.claude/skills\","
            + "\"items\":["
            + "  {\"dir\":\"s1\",\"name\":\"Skill 1\",\"description\":\"中文描述\",\"descEn\":\"English desc\",\"component\":\"ffmpeg\",\"mode\":\"on\"},"
            + "  {\"dir\":\"s2\",\"name\":\"\",\"description\":\"官方技能\",\"official\":true,\"mode\":\"name-only\"},"
            + "  {\"dir\":\"s3\",\"name\":\"Manual\",\"description\":\"手动\",\"mode\":\"user-invocable-only\"},"
            + "  {\"dir\":\"s4\",\"name\":\"Muted\",\"description\":\"关闭\",\"mode\":\"off\"},"
            + "  {\"dir\":\"s5\",\"name\":\"Bogus\",\"description\":\"未知\",\"mode\":\"weird-mode\"}"
            + "]}";
        ExtCoreModels.SkillsResponse skOk = ExtCoreModels.parseSkills(skJson);
        check(skOk.ok() && "/home/.claude/skills".equals(skOk.dir()) && skOk.items().size() == 5, "parseSkills ok");
        check("on".equals(skOk.items().get(0).normalizedMode())
            && "comp".equals(skOk.items().get(0).categoryTag())
            && "中文描述".equals(skOk.items().get(0).effectiveDesc(true))
            && "English desc".equals(skOk.items().get(0).effectiveDesc(false)),
            "skill mode=on, category=comp, localized desc");
        check("name-only".equals(skOk.items().get(1).normalizedMode())
            && "official".equals(skOk.items().get(1).categoryTag())
            && "s2".equals(skOk.items().get(1).name())
            && "官方技能".equals(skOk.items().get(1).effectiveDesc(false)),
            "skill mode=name-only, category=official, empty name falls back to dir, empty descEn falls back to description");
        check("user-invocable-only".equals(skOk.items().get(2).normalizedMode())
            && "user".equals(skOk.items().get(2).categoryTag()), "skill mode=user-invocable-only, category=user");
        check("off".equals(skOk.items().get(3).normalizedMode()), "skill mode=off");
        check("on".equals(skOk.items().get(4).normalizedMode()), "unknown skill mode normalized to on");

        // SkillImportResult (multi dirs + skipped + singular dir fallback)
        ExtCoreModels.SkillImportResult impMulti = ExtCoreModels.parseSkillImport(
            "{\"ok\":true,\"message\":\"imported\",\"dirs\":[\"a\",\"b\"],"
            + "\"skipped\":[{\"name\":\"dup\",\"why\":\"exists\"},{\"name\":\"\",\"why\":\"ignored\"}]}");
        check(impMulti.ok() && List.of("a", "b").equals(impMulti.dirs())
            && impMulti.skipped().size() == 1 && "dup".equals(impMulti.skipped().get(0).name())
            && "exists".equals(impMulti.skipped().get(0).why()),
            "parseSkillImport multi dirs & skipped");
        ExtCoreModels.SkillImportResult impSingle = ExtCoreModels.parseSkillImport(
            "{\"ok\":true,\"dir\":\"only-one\"}");
        check(List.of("only-one").equals(impSingle.dirs()), "parseSkillImport falls back to singular dir");
    }

    // ── 6. ExtManageModels ────────────────────────────────────────────────

    private static void testExtManageCommandsDualScopesValidationAndPayloads() {
        String cmdsJson = "{"
            + "\"workspace\":\"/data/home/workspace/HachiNeo/\","
            + "\"scopes\":["
            + "  {\"scope\":\"user\",\"dir\":\"/home/.claude/commands\",\"error\":\"\","
            + "   \"items\":[{\"name\":\"review\",\"description\":\"Code review\",\"hint\":\"<file>\","
            + "              \"body\":\"  Inspect diff carefully and report issues.  \",\"extra\":\"\",\"editable\":true}]},"
            + "  {\"scope\":\"project\",\"dir\":\"/ws/.claude/commands\",\"error\":\"\","
            + "   \"items\":[{\"name\":\"deploy\",\"description\":\"Deploy\",\"hint\":\"\",\"body\":\"Run release\",\"editable\":false},"
            + "              {\"name\":\"\",\"body\":\"skip\"}]}"
            + "]}";
        ExtManageModels.CommandsResponse resp = ExtManageModels.parseCommands(cmdsJson);
        check("HachiNeo".equals(resp.workspaceBaseName()), "workspaceBaseName strips trailing slash");
        check(resp.scopes().size() == 2 && resp.totalCount() == 2, "dual scopes parsed & totalCount");
        check("user".equals(resp.scope("user").scope()) && "project".equals(resp.scope("project").scope())
            && "user".equals(resp.scope("unknown").scope()),
            "scope() lookup & fallback to first scope");
        ExtManageModels.CmdItem c0 = resp.scope("user").items().get(0);
        check("Inspect di".equals(c0.snippet(10)) && c0.editable(), "CmdItem.snippet trims & truncates");

        // normalizeCommandName & validateCommand
        check("review".equals(ExtManageModels.normalizeCommandName("  /review  ")), "normalizeCommandName strips leading /");
        check("".equals(ExtManageModels.validateCommand("/review_pr-1", "Check code")), "valid command passes");
        check("".equals(ExtManageModels.validateCommand("a".repeat(40), "ok")), "40-char command name passes");
        check(!ExtManageModels.validateCommand("a".repeat(41), "ok").isEmpty(), "41-char command name rejected");
        check(!ExtManageModels.validateCommand("-bad", "ok").isEmpty(), "leading hyphen rejected");
        check(!ExtManageModels.validateCommand("_bad", "ok").isEmpty(), "leading underscore rejected");
        check(!ExtManageModels.validateCommand("has space", "ok").isEmpty(), "space in name rejected");
        check(!ExtManageModels.validateCommand("ok", "   \n  ").isEmpty(), "blank body rejected");

        // UTF-8 byte limit (64 KB exact OK, > 64 KB with multibyte CJK rejected even if char count < 65536)
        String exact64k = "a".repeat(ExtManageModels.MAX_CMD_BODY_BYTES);
        check("".equals(ExtManageModels.validateCommand("ok", exact64k)), "exact 64KB body passes");
        String cjkOver64k = "中".repeat(22_000); // 22,000 chars * 3 UTF-8 bytes = 66,000 > 65,536
        check(!ExtManageModels.validateCommand("ok", cjkOver64k).isEmpty(),
            "UTF-8 byte length > 64KB rejected even when char length < 64K");

        // buildSaveCommandPayload (fresh / edit in-place / rename) & buildDeleteCommandPayload
        Map<String, Object> saveFresh = ExtManageModels.buildSaveCommandPayload(
            "project", "/ws/.claude/commands", "/ship-it", "", "Ship", "<env>", "Run checks");
        check("project".equals(saveFresh.get("scope")) && "ship-it".equals(saveFresh.get("name"))
            && Boolean.TRUE.equals(saveFresh.get("fresh")) && !saveFresh.containsKey("oldName"),
            "fresh save sets fresh=true and normalizes leading slash");

        Map<String, Object> saveInPlace = ExtManageModels.buildSaveCommandPayload(
            "other", "/home/cmds", "review", "review", "Desc", "", "Body");
        check("user".equals(saveInPlace.get("scope")) && !saveInPlace.containsKey("fresh")
            && !saveInPlace.containsKey("oldName"),
            "in-place edit sets neither fresh nor oldName and defaults non-project scope to user");

        Map<String, Object> saveRename = ExtManageModels.buildSaveCommandPayload(
            "user", "/home/cmds", "/review2", "review", "Desc", "", "Body");
        check("review2".equals(saveRename.get("name")) && "review".equals(saveRename.get("oldName"))
            && !saveRename.containsKey("fresh"),
            "rename sets oldName and omits fresh");

        Map<String, Object> delPayload = ExtManageModels.buildDeleteCommandPayload("project", "/ws/cmds", "deploy");
        check("project".equals(delPayload.get("scope")) && "/ws/cmds".equals(delPayload.get("dir"))
            && "deploy".equals(delPayload.get("name")), "buildDeleteCommandPayload");
    }

    private static void testExtManageMcpParsingFilteringAndKvSplit() {
        ExtManageModels.McpListResponse errList = ExtManageModels.parseMcpList("{\"ok\":false,\"message\":\"boom\"}");
        check(!errList.ok() && "boom".equals(errList.message()) && errList.items().isEmpty(), "parseMcpList error");

        String listJson = "{"
            + "\"ok\":true,\"items\":["
            + "  {\"name\":\"droidhand\",\"target\":\"node dh.mjs\",\"ok\":true,\"status\":\"connected\",\"user\":true},"
            + "  {\"name\":\"remote-api\",\"target\":\"https://api.example.com/mcp\",\"ok\":false,\"status\":\"auth_needed\",\"hdr\":\"Authorization\"},"
            + "  {\"name\":\"cloud-docs\",\"target\":\"https://cloud.example.com\",\"ok\":true,\"cloud\":true},"
            + "  {\"name\":\"muted-srv\",\"target\":\"http://127.0.0.1:9000\",\"ok\":false,\"disabled\":true},"
            + "  {\"name\":\"\"}"
            + "]}";
        ExtManageModels.McpListResponse list = ExtManageModels.parseMcpList(listJson);
        check(list.ok() && list.items().size() == 4, "parseMcpList skips empty name");
        check(List.of("ok", "local").equals(list.items().get(0).tags()) && !list.items().get(0).isRemote(),
            "local healthy server tags");
        check(List.of("bad", "remote").equals(list.items().get(1).tags()) && list.items().get(1).isRemote(),
            "remote unhealthy server tags");
        check(List.of("cloud").equals(list.items().get(2).tags()), "cloud server tags");
        check(List.of("off").equals(list.items().get(3).tags()), "disabled server tags");

        // filterMcp by tag and query (across name, target, status, hdr)
        check(ExtManageModels.filterMcp(list.items(), "all", "").size() == 4, "filterMcp all");
        check(ExtManageModels.filterMcp(list.items(), "remote", "").size() == 1, "filterMcp remote excludes cloud/off");
        check(ExtManageModels.filterMcp(list.items(), "cloud", "").size() == 1, "filterMcp cloud");
        check(ExtManageModels.filterMcp(list.items(), "off", "").size() == 1, "filterMcp off");
        check(ExtManageModels.filterMcp(list.items(), "all", "AUTHORIZATION").size() == 1
            && "remote-api".equals(ExtManageModels.filterMcp(list.items(), "all", "AUTHORIZATION").get(0).name()),
            "filterMcp matches hdr case-insensitively");
        check(ExtManageModels.filterMcp(list.items(), "ok", "dh.mjs").size() == 1, "filterMcp tag + target query");

        // parseMcpDetail (/api/ext/mcp/get)
        ExtManageModels.McpDetail detErr = ExtManageModels.parseMcpDetail("{\"ok\":false,\"message\":\"not found\"}");
        check(!detErr.ok() && "not found".equals(detErr.message()) && "stdio".equals(detErr.transport()),
            "parseMcpDetail error fallback");
        ExtManageModels.McpDetail detOk = ExtManageModels.parseMcpDetail(
            "{\"ok\":true,\"name\":\"remote-api\",\"transport\":\"http\",\"target\":\"https://api.example.com/mcp\","
            + "\"envNames\":[\"API_TOKEN\",\"REGION\"],\"headerNames\":[\"Authorization\",\"X-Org\"]}");
        check(detOk.ok() && "http".equals(detOk.transport())
            && List.of("API_TOKEN", "REGION").equals(detOk.envNames())
            && List.of("Authorization", "X-Org").equals(detOk.headerNames()),
            "parseMcpDetail parses redacted envNames and headerNames");
        ExtManageModels.McpDetail detWeird = ExtManageModels.parseMcpDetail(
            "{\"ok\":true,\"name\":\"x\",\"transport\":\"grpc\",\"target\":\"cmd\"}");
        check("stdio".equals(detWeird.transport()), "unknown transport normalized to stdio");

        // parseEnvOrHeaders (newline vs comma split, distinguishing KEY=VAL vs Header: VAL)
        ExtManageModels.ParsedKv multi = ExtManageModels.parseEnvOrHeaders(
            "API_KEY=tok:123\nAuthorization: Bearer a=b\n\nX-Trace: 42\nBAD_LINE\nDEBUG_1=true");
        check(List.of("API_KEY=tok:123", "DEBUG_1=true").equals(multi.envLike())
            && List.of("Authorization: Bearer a=b", "X-Trace: 42").equals(multi.hdrLike()),
            "parseEnvOrHeaders newline mode separates env vs headers with colons/equals in values");
        ExtManageModels.ParsedKv comma = ExtManageModels.parseEnvOrHeaders("A=1, B=2, X-Key: v1");
        check(List.of("A=1", "B=2").equals(comma.envLike()) && List.of("X-Key: v1").equals(comma.hdrLike()),
            "parseEnvOrHeaders comma mode");
        check(ExtManageModels.parseEnvOrHeaders("   ").envLike().isEmpty(), "blank raw -> EMPTY");
    }

    private static void testExtManageMcpLanLoopbackGuardsAndSecretPreservation() {
        // isPrivateOrLanUrl (RFC1918 + link-local) vs loopback (127.x / localhost / ::1) vs public URLs
        check(ExtManageModels.isPrivateOrLanUrl("http://10.0.0.1:8080/mcp"), "10.0.0.1 is RFC1918 private");
        check(ExtManageModels.isPrivateOrLanUrl("https://user:pass@172.16.0.1/sse?a=1"), "172.16.0.1 with userinfo is private");
        check(ExtManageModels.isPrivateOrLanUrl("http://172.31.255.254"), "172.31.255.254 is private");
        check(ExtManageModels.isPrivateOrLanUrl("http://192.168.1.42:3000/mcp"), "192.168.1.42 is private");
        check(ExtManageModels.isPrivateOrLanUrl("http://169.254.169.254/latest/meta-data"), "169.254.x.x link-local is private/LAN");

        // Loopback MUST NOT be flagged as LAN/private, MUST be flagged as loopback
        check(!ExtManageModels.isPrivateOrLanUrl("http://127.0.0.1:9893/mcp")
            && ExtManageModels.isLoopbackUrl("http://127.0.0.1:9893/mcp"),
            "127.0.0.1 is loopback, NOT private/LAN");
        check(!ExtManageModels.isPrivateOrLanUrl("http://127.255.0.1/sse")
            && ExtManageModels.isLoopbackUrl("http://127.255.0.1/sse"),
            "127.255.0.1 is loopback, NOT private/LAN");
        check(!ExtManageModels.isPrivateOrLanUrl("http://localhost:3000")
            && ExtManageModels.isLoopbackUrl("http://localhost:3000"),
            "localhost is loopback");
        check(!ExtManageModels.isPrivateOrLanUrl("http://[::1]:8080/mcp")
            && ExtManageModels.isLoopbackUrl("http://[::1]:8080/mcp"),
            "[::1] is loopback");

        // Public & out-of-range boundary IPs
        check(!ExtManageModels.isPrivateOrLanUrl("http://172.15.255.255")
            && !ExtManageModels.isLoopbackUrl("http://172.15.255.255"), "172.15.x is public");
        check(!ExtManageModels.isPrivateOrLanUrl("http://172.32.0.1")
            && !ExtManageModels.isLoopbackUrl("http://172.32.0.1"), "172.32.x is public");
        check(!ExtManageModels.isPrivateOrLanUrl("https://8.8.8.8/mcp"), "8.8.8.8 is public");
        check(!ExtManageModels.isPrivateOrLanUrl("https://mcp.example.com/sse")
            && !ExtManageModels.isLoopbackUrl("https://mcp.example.com/sse"), "public domain");
        check(!ExtManageModels.isPrivateOrLanUrl("http://10.0.0.256/mcp"), "invalid octet > 255 rejected");
        check(!ExtManageModels.isPrivateOrLanUrl(null) && !ExtManageModels.isLoopbackUrl(null), "null safe");

        // firstRemoteEnvViolation & validateMcpForm
        ExtManageModels.ParsedKv envAndHdr = new ExtManageModels.ParsedKv(
            List.of("SECRET=abc", "OTHER=1"), List.of("Authorization: Bearer xyz"));
        check("".equals(ExtManageModels.firstRemoteEnvViolation("stdio", envAndHdr)),
            "stdio permits env entries");
        check("SECRET=abc".equals(ExtManageModels.firstRemoteEnvViolation("http", envAndHdr)),
            "http reports first env violation");
        check("SECRET=abc".equals(ExtManageModels.firstRemoteEnvViolation("sse", envAndHdr)),
            "sse reports first env violation");
        check("".equals(ExtManageModels.firstRemoteEnvViolation("http", new ExtManageModels.ParsedKv(List.of(), List.of("X-A: 1")))),
            "http with headers only has no violation");

        ExtManageModels.McpValidation vEnvErr = ExtManageModels.validateMcpForm(
            "srv", "http", "https://api.example.com/mcp", envAndHdr);
        check(!vEnvErr.ok() && "SECRET=abc".equals(vEnvErr.errorArg()),
            "validateMcpForm rejects env on remote http with offending entry as errorArg");
        check(!ExtManageModels.validateMcpForm("-bad", "stdio", "node a.js", ExtManageModels.ParsedKv.EMPTY).ok(),
            "validateMcpForm rejects leading hyphen name");
        check(!ExtManageModels.validateMcpForm("srv", "stdio", "   ", ExtManageModels.ParsedKv.EMPTY).ok(),
            "validateMcpForm rejects empty target");
        check(!ExtManageModels.validateMcpForm("srv", "sse", "ftp://host", ExtManageModels.ParsedKv.EMPTY).ok(),
            "validateMcpForm rejects non-http(s) remote target");
        check(ExtManageModels.validateMcpForm("srv.1_a-b", "stdio", "node a.js", envAndHdr).ok(),
            "validateMcpForm accepts valid stdio with env");
        check(ExtManageModels.validateMcpForm("srv", "http", "https://api.example.com/mcp",
            new ExtManageModels.ParsedKv(List.of(), List.of("Authorization: Bearer tok"))).ok(),
            "validateMcpForm accepts valid http with headers");

        // droppedHeadersOnStdioSwitch & redacted secret preservation via dropEnv / dropHeaders
        List<String> existingEnvNames = List.of("API_KEY", "ORG_SECRET", "DEBUG");
        List<String> existingHeaderNames = List.of("Authorization", "X-Api-Key", "X-Env");
        Set<String> dropEnv = new LinkedHashSet<>(List.of("DEBUG"));
        Set<String> dropHeaders = new LinkedHashSet<>(List.of("X-Env"));

        check(List.of("Authorization", "X-Api-Key").equals(
            ExtManageModels.droppedHeadersOnStdioSwitch("stdio", existingHeaderNames, dropHeaders)),
            "droppedHeadersOnStdioSwitch warns about remaining non-dropped headers when switching to stdio");
        check(ExtManageModels.droppedHeadersOnStdioSwitch("http", existingHeaderNames, dropHeaders).isEmpty()
            && ExtManageModels.droppedHeadersOnStdioSwitch("sse", existingHeaderNames, dropHeaders).isEmpty(),
            "droppedHeadersOnStdioSwitch empty for http/sse");
        check(List.of("API_KEY", "ORG_SECRET").equals(ExtManageModels.remainingKeys(existingEnvNames, dropEnv)),
            "remainingKeys preserves non-dropped redacted env secrets");

        // Edit payload preserves untouched redacted secrets by sending only new overrides + explicit dropEnv/dropHeaders
        ExtManageModels.ParsedKv addedKv = ExtManageModels.parseEnvOrHeaders("NEW_VAR=1\nX-New: hello");
        Map<String, Object> editPayload = ExtManageModels.buildEditMcpPayload(
            "old-srv", "new-srv", "http", "https://api.example.com/v2", addedKv, dropEnv, dropHeaders);
        String json = ExtManageModels.stringifyPayload(editPayload);
        Map<String, Object> decoded = MiniJson.asObj(MiniJson.parse(json));
        check("old-srv".equals(decoded.get("name")) && "new-srv".equals(decoded.get("newName"))
            && "http".equals(decoded.get("transport")) && "https://api.example.com/v2".equals(decoded.get("target"))
            && List.of("NEW_VAR=1").equals(MiniJson.asArr(decoded.get("env")))
            && List.of("X-New: hello").equals(MiniJson.asArr(decoded.get("headers")))
            && List.of("DEBUG").equals(MiniJson.asArr(decoded.get("dropEnv")))
            && List.of("X-Env").equals(MiniJson.asArr(decoded.get("dropHeaders"))),
            "buildEditMcpPayload + stringifyPayload preserve redacted secrets via selective dropEnv/dropHeaders");

        Map<String, Object> editKeepAll = ExtManageModels.buildEditMcpPayload(
            "old-srv", "old-srv", "sse", "https://api.example.com/sse", null, null, null);
        check(List.of().equals(editKeepAll.get("env")) && List.of().equals(editKeepAll.get("headers"))
            && List.of().equals(editKeepAll.get("dropEnv")) && List.of().equals(editKeepAll.get("dropHeaders")),
            "buildEditMcpPayload with null kv/drop sets preserves all existing redacted secrets");

        Map<String, Object> addPayload = ExtManageModels.buildAddMcpPayload(
            " local-mcp ", "invalid-transport", " node srv.js ", ExtManageModels.parseEnvOrHeaders("K=V"));
        check("local-mcp".equals(addPayload.get("name")) && "stdio".equals(addPayload.get("transport"))
            && "node srv.js".equals(addPayload.get("target")) && List.of("K=V").equals(addPayload.get("env")),
            "buildAddMcpPayload trims name/target and normalizes unknown transport to stdio");
    }
}
