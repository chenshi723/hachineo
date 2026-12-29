package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 纯 JVM 能力清单与工具权限模型（对齐 gateway/gw/caps.mjs、settings.mjs 与 12-model-caps.js，零 android.* / org.json.*）。 */
public final class CapsModels {
    public static final Set<String> READ_TOOLS = Set.of(
        "Read", "Grep", "Glob", "LS", "TodoWrite", "TodoRead", "Task", "Agent", "NotebookRead",
        "ExitPlanMode", "exit_plan_mode", "BashOutput", "KillShell", "TaskCreate", "TaskUpdate",
        "TaskList", "TaskGet", "read_file", "grep_search", "find_by_name", "list_dir",
        "search_web", "ask_question", "update_steps", "manage_task", "manage_subagents",
        "define_subagent", "invoke_subagent", "send_message", "schedule", "run_workflow",
        "view_image", "web_search", "update_plan", "request_user_input", "spawn_agent"
    );
    public static final Set<String> EDIT_TOOLS = Set.of(
        "Edit", "Write", "MultiEdit", "NotebookEdit", "apply_patch",
        "edit_file", "write_file", "replace_file_content", "multi_replace_file_content"
    );

    private static final Pattern ANSI_RE = Pattern.compile("\\x1B\\[[0-9;]*[A-Za-z]");
    private static final Pattern MCP_HDR_RE = Pattern.compile("^NAME\\s+TYPE\\s+STATUS\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern MCP_SEP_RE = Pattern.compile("^[-─=\\s]+$");
    private static final Pattern MCP_GLOG_RE = Pattern.compile("logging before google\\.Init:", Pattern.CASE_INSENSITIVE);
    private static final Pattern MCP_TBL_RE = Pattern.compile("^(\\S+)\\s+(stdio|http|sse|streamable-http)\\s+(enabled|disabled)(?:\\s+(.*))?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern MCP_LEGACY_RE = Pattern.compile("connect|fail|need|auth", Pattern.CASE_INSENSITIVE);
    private static final Pattern MCP_AUTH_RE = Pattern.compile("need\\w*\\s+auth|auth\\w*\\s+req|unauth", Pattern.CASE_INSENSITIVE);
    private static final Pattern MCP_OK_RE = Pattern.compile("✓|✔|\\bconnected\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern MCP_BAD_RE = Pattern.compile("fail|error|✗|✘|disconn", Pattern.CASE_INSENSITIVE);
    private CapsModels() {}

    public record SlashCommand(String name, String cat, String desc, String hint, String custom, boolean local) {
        public SlashCommand { name = stripLeadingSlash(UiBlock.safe(name)); cat = UiBlock.safe(cat); desc = UiBlock.safe(desc); hint = UiBlock.safe(hint); custom = UiBlock.safe(custom); }
    }
    public record McpServer(String name, String status, String type, String target) {
        public McpServer(String name, String status) { this(name, status, "", ""); }
        public McpServer { name = UiBlock.safe(name); status = UiBlock.safe(status); type = UiBlock.safe(type); target = UiBlock.safe(target); }
        public boolean isHealthy() { return "connected".equalsIgnoreCase(status) || "enabled".equalsIgnoreCase(status); }
        public boolean isAuthNeeded() { return "auth_needed".equalsIgnoreCase(status) || MCP_AUTH_RE.matcher(status).find(); }
        public boolean isFailed() { return "disabled".equalsIgnoreCase(status) || "failed".equalsIgnoreCase(status) || MCP_BAD_RE.matcher(status).find(); }
    }
    public record PermRules(List<String> allow, List<String> ask, List<String> deny) {
        public static final PermRules EMPTY = new PermRules(List.of(), List.of(), List.of());
        public PermRules { allow = allow == null ? List.of() : List.copyOf(allow); ask = ask == null ? List.of() : List.copyOf(ask); deny = deny == null ? List.of() : List.copyOf(deny); }
        public int totalCount() { return allow.size() + ask.size() + deny.size(); }
    }
    public record PermState(String permissionMode, PermRules rules, boolean modeExplicit, boolean rulesExplicit) {
        public static final PermState DEFAULT = new PermState("default", PermRules.EMPTY, false, false);
        public PermState(String permissionMode, PermRules rules) { this(permissionMode, rules, permissionMode != null && !permissionMode.isEmpty(), rules != null && rules.totalCount() > 0); }
        public PermState { permissionMode = permissionMode == null || permissionMode.isEmpty() ? "default" : permissionMode; rules = rules == null ? PermRules.EMPTY : rules; }
    }
    public record CliOutput(String cmd, String out, String err, int code, String signal, boolean timeout) {
        public CliOutput { cmd = UiBlock.safe(cmd); out = UiBlock.safe(out); err = UiBlock.safe(err); signal = UiBlock.safe(signal); }
    }

    public record CapsData(
        boolean ready, String engine, String provider, String model, String permissionMode,
        String version, String tier, List<SlashCommand> slashCommands, List<String> tools,
        List<String> skills, List<String> agents, List<McpServer> mcpServers, List<String> plugins, PermRules rules
    ) {
        public static final CapsData EMPTY = new CapsData(false, "", "", "", "default", "", "",
            List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), PermRules.EMPTY);
        public CapsData {
            engine = UiBlock.safe(engine); provider = UiBlock.safe(provider); model = UiBlock.safe(model);
            permissionMode = permissionMode == null || permissionMode.isEmpty() ? "default" : permissionMode;
            version = UiBlock.safe(version); tier = UiBlock.safe(tier);
            slashCommands = slashCommands == null ? List.of() : List.copyOf(slashCommands);
            tools = tools == null ? List.of() : List.copyOf(tools); skills = skills == null ? List.of() : List.copyOf(skills);
            agents = agents == null ? List.of() : List.copyOf(agents); mcpServers = mcpServers == null ? List.of() : List.copyOf(mcpServers);
            plugins = plugins == null ? List.of() : List.copyOf(plugins); rules = rules == null ? PermRules.EMPTY : rules;
        }
        public boolean isEmpty() { return slashCommands.isEmpty() && tools.isEmpty() && skills.isEmpty() && agents.isEmpty() && mcpServers.isEmpty() && plugins.isEmpty(); }
    }
    public static CapsData parseCapabilities(String json) { return parseCapabilitiesFromObject(MiniJson.asObj(MiniJson.parse(json))); }
    public static CapsData parseCapabilitiesFromObject(Map<String, Object> rootObj) {
        Map<String, Object> root = SettingsEnvelope.optionalObject(rootObj), setObj = MiniJson.asObj(root.get("settings"));
        return new CapsData(
            MiniJson.bool(root, "ready", false), MiniJson.str(root, "engine", ""),
            firstNonEmpty(MiniJson.str(root, "provider", ""), MiniJson.str(setObj, "provider", ""), ""),
            firstNonEmpty(MiniJson.str(root, "model", ""), MiniJson.str(setObj, "model", ""), ""),
            firstNonEmpty(MiniJson.str(root, "permissionMode", ""), MiniJson.str(setObj, "permissionMode", ""), "default"),
            MiniJson.str(root, "version", ""), MiniJson.str(root, "tier", ""),
            parseSlashCommands(root.get("slashCommands")), parseNameList(root.get("tools")),
            parseNameList(root.get("skills")), parseNameList(root.get("agents")),
            parseMcpServers(root.get("mcpServers")), parseNameList(root.get("plugins")),
            parsePermRules(root.get("rules"), setObj));
    }

    public static PermState parseSettingsPermState(String json) { return parseSettingsPermStateFromObject(MiniJson.asObj(MiniJson.parse(json))); }
    public static PermState parseSettingsPermStateFromObject(Map<String, Object> rootObj) {
        Map<String, Object> root = SettingsEnvelope.settingsPayload(rootObj);
        String rawMode = firstNonEmpty(MiniJson.str(root, "permissionMode", ""), MiniJson.str(root, "permMode", ""), "");
        boolean modeExplicit = !rawMode.isEmpty(), rulesExplicit = hasExplicitRules(root);
        Map<String, Object> perms = MiniJson.asObj(root.get("permissions")), rulesObj = MiniJson.asObj(root.get("rules"));
        List<String> allow = mergeStrings(parseNameList(perms.get("allow")), parseNameList(rulesObj.get("allow")),
            parseNameList(root.get("allow")), parseNameList(root.get("allowedTools")));
        List<String> ask = mergeStrings(parseNameList(perms.get("ask")), parseNameList(rulesObj.get("ask")), parseNameList(root.get("ask")));
        List<String> deny = mergeStrings(parseNameList(perms.get("deny")), parseNameList(rulesObj.get("deny")),
            parseNameList(root.get("deny")), parseNameList(root.get("disallowedTools")));
        return new PermState(modeExplicit ? rawMode : "default", new PermRules(allow, ask, deny), modeExplicit, rulesExplicit);
    }

    public static PermState mergePermState(CapsData caps, PermState settingsPerm) {
        boolean useSettingsMode = settingsPerm != null && (settingsPerm.modeExplicit() || caps == null);
        boolean useSettingsRules = settingsPerm != null && ((settingsPerm.rulesExplicit() && settingsPerm.rules().totalCount() > 0) || caps == null);
        String mode = useSettingsMode ? settingsPerm.permissionMode() : (caps != null ? caps.permissionMode() : "default");
        PermRules rules = useSettingsRules ? settingsPerm.rules() : (caps != null ? caps.rules() : PermRules.EMPTY);
        return new PermState(mode, rules, useSettingsMode ? settingsPerm.modeExplicit() : caps != null,
            useSettingsRules ? settingsPerm.rulesExplicit() : (caps != null && caps.rules().totalCount() > 0));
    }

    /** 对齐 12-model-caps.js toolPerm：返回 "allow" / "ask" / "deny" / "rule"。 */
    public static String toolPerm(String toolName, PermState permState) {
        PermState ps = permState == null ? PermState.DEFAULT : permState;
        return toolPerm(toolName, ps.permissionMode(), ps.rules());
    }
    public static String toolPerm(String toolName, String mode, PermRules rules) {
        String name = toolName == null ? "" : toolName, m = mode == null || mode.isEmpty() ? "default" : mode;
        PermRules r = rules == null ? PermRules.EMPTY : rules;
        if (matchesRule(r.deny(), name)) return "deny";
        if (matchesRule(r.ask(), name)) return "ask";
        if (matchesPartialRule(r.deny(), name) || matchesPartialRule(r.ask(), name)) return "rule";
        if (matchesRule(r.allow(), name)) return "allow";
        String cat = normalizeToolCategory(name);
        if ("bypassPermissions".equals(m)) return "allow";
        if ("plan".equals(m) && ("edit".equals(cat) || "bash".equals(cat))) return "deny";
        if ("acceptEdits".equals(m) && "edit".equals(cat)) return "allow";
        if (isReadTool(name, cat)) return "allow";
        if (matchesPartialRule(r.allow(), name)) return "rule";
        if ("dontAsk".equals(m)) return "deny";
        if ("auto".equals(m)) return "rule";
        return "ask";
    }
    public static String modeLabelKey(String mode) {
        return switch (mode == null ? "" : mode) {
            case "default" -> "逐项确认"; case "acceptEdits" -> "自动接受编辑"; case "plan" -> "只做计划";
            case "auto" -> "自动判断"; case "dontAsk" -> "不询问"; case "bypassPermissions" -> "全部放行"; default -> mode == null ? "" : mode;
        };
    }
    public static CliOutput parseCliOutput(String json) { return parseCliOutputFromObject(MiniJson.asObj(MiniJson.parse(json))); }
    public static CliOutput parseCliOutputFromObject(Map<String, Object> mObj) {
        Map<String, Object> m = SettingsEnvelope.optionalObject(mObj);
        return new CliOutput(MiniJson.str(m, "cmd", ""), MiniJson.str(m, "out", ""), MiniJson.str(m, "err", ""),
            MiniJson.numInt(m, "code", 0), MiniJson.str(m, "signal", ""), MiniJson.bool(m, "timeout", false));
    }

    /** 解析 GET /api/cli?cmd=mcp%20list 的标准输出（兼容 agy 表格格式与旧冒号格式）。 */
    public static List<McpServer> parseMcpListOutput(String stdout) {
        if (stdout == null || stdout.isEmpty()) return List.of();
        List<McpServer> out = new ArrayList<>();
        for (String rawLine : ANSI_RE.matcher(stdout).replaceAll("").split("\\r?\\n")) {
            String l = rawLine.trim();
            if (l.isEmpty() || MCP_HDR_RE.matcher(l).find() || MCP_SEP_RE.matcher(l).matches() || MCP_GLOG_RE.matcher(l).find()) continue;
            Matcher tbl = MCP_TBL_RE.matcher(l);
            if (tbl.matches()) {
                out.add(new McpServer(tbl.group(1), tbl.group(3).toLowerCase(Locale.ROOT), tbl.group(2).toLowerCase(Locale.ROOT), UiBlock.safe(tbl.group(4)).trim()));
                continue;
            }
            int colon = l.indexOf(':');
            if (colon > 0 && colon + 1 < l.length() && Character.isWhitespace(l.charAt(colon + 1))) {
                String name = l.substring(0, colon).trim(), rest = l.substring(colon + 1).trim();
                if (!MCP_LEGACY_RE.matcher(rest).find()) continue;
                int dash = Math.max(rest.lastIndexOf(" - "), Math.max(rest.lastIndexOf(" – "), rest.lastIndexOf(" — ")));
                String seg = dash >= 0 ? rest.substring(dash + 3).trim() : rest;
                if (dash >= 0 && !MCP_LEGACY_RE.matcher(seg).find() && !MCP_OK_RE.matcher(seg).find() && !MCP_BAD_RE.matcher(seg).find()) seg = rest;
                String status = MCP_AUTH_RE.matcher(seg).find() ? "auth_needed" : (MCP_OK_RE.matcher(seg).find() && !MCP_BAD_RE.matcher(seg).find() ? "connected" : "failed");
                if (!name.isEmpty()) out.add(new McpServer(name, status, "", rest));
            }
        }
        return List.copyOf(out);
    }

    public static List<McpServer> filterMcpServers(List<McpServer> list, String query) {
        if (list == null || list.isEmpty()) return List.of();
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT); if (q.isEmpty()) return list;
        List<McpServer> out = new ArrayList<>();
        for (McpServer m : list) if (m != null && (has(q, m.name()) || has(q, m.status()) || has(q, m.type()))) out.add(m);
        return out;
    }
    public static CapsData filterCapabilities(CapsData data, String query) {
        if (data == null) return CapsData.EMPTY;
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return data;
        List<SlashCommand> cmds = new ArrayList<>();
        for (SlashCommand c : data.slashCommands())
            if (has(q, "/" + c.name()) || has(q, c.desc()) || has(q, c.cat()) || has(q, c.hint())) cmds.add(c);
        return new CapsData(data.ready(), data.engine(), data.provider(), data.model(), data.permissionMode(), data.version(), data.tier(), cmds,
            filterStrings(data.tools(), q), filterStrings(data.skills(), q), filterStrings(data.agents(), q), filterMcpServers(data.mcpServers(), q), filterStrings(data.plugins(), q), data.rules());
    }
    /** 归一化工具类别（与 gateway/gw/codex-turn-approval-payload.mjs 大小写与别名集严格一致，M07）。 */
    public static String normalizeToolCategory(String name) {
        String n = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        return switch (n) {
            case "" -> "unknown";
            case "bash", "commandexecution", "exec_command", "shell", "shell_command", "run_command", "run_shell" -> "bash";
            case "applypatch", "apply_patch", "filechange", "edit", "write", "multiedit", "notebookedit", "edit_file", "write_file", "replace_file_content", "multi_replace_file_content" -> "edit";
            case "websearch", "web_search", "search_web" -> "websearch";
            case "read", "imageview", "view_image", "read_file" -> "read";
            case "grep", "grep_search", "rg" -> "grep";
            case "mcp" -> "mcp";
            default -> (n.startsWith("mcp__") || n.startsWith("mcp:")) ? "mcp" : n;
        };
    }
    private static boolean isReadTool(String name, String cat) {
        return "read".equals(cat) || "grep".equals(cat) || "websearch".equals(cat)
            || (name != null && READ_TOOLS.stream().anyMatch(name::equalsIgnoreCase));
    }
    private static boolean sameToolOrCat(String ruleBase, String tl, String cat) {
        String rl = ruleBase.trim().toLowerCase(Locale.ROOT);
        if (rl.isEmpty()) return false;
        if (rl.equals(tl)) return true;
        String rCat = normalizeToolCategory(rl);
        return !"unknown".equals(rCat) && !("mcp".equals(rCat) && !"mcp".equals(rl)) && rCat.equals(cat);
    }
    private static boolean matchesRule(List<String> list, String name) {
        String tl = name == null ? "" : name.trim().toLowerCase(Locale.ROOT), cat = normalizeToolCategory(name);
        for (String raw : list) {
            String r = raw == null ? "" : raw.trim();
            if (r.isEmpty() || r.indexOf('(') >= 0) continue;
            String rl = r.toLowerCase(Locale.ROOT);
            if (sameToolOrCat(rl, tl, cat) || (rl.endsWith("*") && tl.startsWith(rl.substring(0, rl.length() - 1)))
                || (rl.startsWith("mcp__") && rl.indexOf("__", 5) < 0 && tl.startsWith(rl + "__"))) return true;
        }
        return false;
    }
    private static boolean matchesPartialRule(List<String> list, String name) {
        String tl = name == null ? "" : name.trim().toLowerCase(Locale.ROOT), cat = normalizeToolCategory(name);
        for (String raw : list) {
            String r = raw == null ? "" : raw.trim(); int lp = r.indexOf('(');
            if (lp > 0 && r.endsWith(")") && sameToolOrCat(r.substring(0, lp), tl, cat)) return true;
        }
        return false;
    }
    private static List<SlashCommand> parseSlashCommands(Object raw) {
        List<Object> arr = MiniJson.asArr(raw); if (arr.isEmpty()) return List.of();
        List<SlashCommand> out = new ArrayList<>(arr.size());
        for (Object item : arr) {
            if (item instanceof String s) { String name = stripLeadingSlash(s.trim()); if (!name.isEmpty() && !name.startsWith("__")) out.add(new SlashCommand(name, "其他", "", "", "", false)); }
            else if (item instanceof Map<?, ?>) {
                Map<String, Object> m = MiniJson.asObj(item); String name = stripLeadingSlash(MiniJson.str(m, "name", "").trim());
                if (!name.isEmpty() && !name.startsWith("__")) out.add(new SlashCommand(name, MiniJson.str(m, "cat", "其他"),
                    MiniJson.str(m, "desc", ""), MiniJson.str(m, "hint", ""), MiniJson.str(m, "custom", ""), MiniJson.bool(m, "local", false)));
            }
        }
        return List.copyOf(out);
    }
    private static List<McpServer> parseMcpServers(Object raw) {
        List<Object> arr = MiniJson.asArr(raw); if (arr.isEmpty()) return List.of();
        List<McpServer> out = new ArrayList<>(arr.size());
        for (Object item : arr) {
            if (item instanceof String s && !s.isEmpty()) out.add(new McpServer(s, ""));
            else if (item instanceof Map<?, ?>) {
                Map<String, Object> m = MiniJson.asObj(item); String name = MiniJson.str(m, "name", "");
                if (!name.isEmpty()) out.add(new McpServer(name, MiniJson.str(m, "status", ""), MiniJson.str(m, "type", ""), MiniJson.str(m, "target", "")));
            }
        }
        return List.copyOf(out);
    }
    private static PermRules parsePermRules(Object rawRules, Map<String, Object> setObj) {
        Map<String, Object> r = MiniJson.asObj(rawRules);
        return new PermRules(mergeStrings(parseNameList(r.get("allow")), parseNameList(setObj.get("allowedTools"))),
            parseNameList(r.get("ask")), mergeStrings(parseNameList(r.get("deny")), parseNameList(setObj.get("disallowedTools"))));
    }
    private static List<String> parseNameList(Object raw) {
        List<Object> arr = MiniJson.asArr(raw); if (arr.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(arr.size());
        for (Object item : arr) {
            if (item instanceof String s && !s.isEmpty()) out.add(s);
            else if (item instanceof Map<?, ?>) { String n = MiniJson.str(MiniJson.asObj(item), "name", ""); if (!n.isEmpty()) out.add(n); }
        }
        return List.copyOf(out);
    }
    @SafeVarargs private static List<String> mergeStrings(List<String>... lists) {
        LinkedHashSet<String> set = new LinkedHashSet<>(); for (List<String> l : lists) if (l != null) set.addAll(l);
        return set.isEmpty() ? List.of() : List.copyOf(set);
    }
    private static List<String> filterStrings(List<String> src, String q) {
        List<String> out = new ArrayList<>();
        for (String s : src) if (has(q, s)) out.add(s);
        return out;
    }
    public static String stripLeadingSlash(String s) {
        if (s == null) return "";
        int i = 0, n = s.length();
        while (i < n && s.charAt(i) == '/') i++;
        return i == 0 ? s : s.substring(i);
    }
    private static boolean hasExplicitRules(Map<String, Object> r) {
        return r.get("permissions") instanceof Map<?, ?> || r.get("rules") instanceof Map<?, ?> || r.get("allow") instanceof List<?>
            || r.get("ask") instanceof List<?> || r.get("deny") instanceof List<?> || r.get("allowedTools") instanceof List<?> || r.get("disallowedTools") instanceof List<?>;
    }
    private static boolean has(String q, String s) { return s != null && !s.isEmpty() && s.toLowerCase(Locale.ROOT).contains(q); }
    private static String firstNonEmpty(String a, String b, String fb) { return a != null && !a.isEmpty() ? a : (b != null && !b.isEmpty() ? b : fb); }
}
