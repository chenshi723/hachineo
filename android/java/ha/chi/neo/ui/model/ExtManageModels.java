package ha.chi.neo.ui.model;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 扩展页管理类纯 JVM 模型、校验器与安全守卫（常用指令双作用域 + MCP 增改/私网检测/凭据保留；零 android/org.json 依赖）。 */
public final class ExtManageModels {
    public static final int MAX_CMD_BODY_BYTES = 64 * 1024;
    private static final Pattern CMD_NAME_RE = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_-]{0,39}$");
    private static final Pattern MCP_NAME_RE = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final Pattern ENV_KV_RE = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*=.*");
    private static final Pattern SCHEME_RE = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*://");
    private static final Pattern HTTP_URL_RE = Pattern.compile("^https?://\\S+$", Pattern.CASE_INSENSITIVE);
    private static final Pattern IPV4_RE = Pattern.compile("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$");

    public record CmdItem(String name, String description, String hint, String body, String extra, boolean editable) {
        public String snippet(int maxChars) {
            String t = body == null ? "" : body.trim();
            return t.length() <= maxChars ? t : t.substring(0, maxChars);
        }
    }

    public record CmdScope(String scope, String dir, String error, List<CmdItem> items) {
        public static final CmdScope EMPTY = new CmdScope("user", "", "", List.of());
    }

    public record CommandsResponse(String workspace, List<CmdScope> scopes) {
        public static final CommandsResponse EMPTY = new CommandsResponse("", List.of());
        public CmdScope scope(String key) {
            for (CmdScope s : scopes) if (s.scope().equals(key)) return s;
            return scopes.isEmpty() ? null : scopes.get(0);
        }
        public int totalCount() { int n = 0; for (CmdScope s : scopes) n += s.items().size(); return n; }
        public String workspaceBaseName() {
            if (workspace == null || workspace.isEmpty()) return "";
            String s = workspace.endsWith("/") && workspace.length() > 1 ? workspace.substring(0, workspace.length() - 1) : workspace;
            int idx = s.lastIndexOf('/');
            return idx >= 0 && idx + 1 < s.length() ? s.substring(idx + 1) : s;
        }
    }

    public record McpItem(
        String name, String target, boolean ok, String status, boolean cloud, boolean user, String hdr, boolean disabled
    ) {
        public boolean isRemote() {
            String t = target == null ? "" : target.trim().toLowerCase(Locale.ROOT);
            return t.startsWith("http://") || t.startsWith("https://");
        }
        public List<String> tags() {
            if (cloud) return List.of("cloud");
            if (disabled) return List.of("off");
            return List.of(ok ? "ok" : "bad", isRemote() ? "remote" : "local");
        }
        public boolean matches(String tag, String lowerQuery) {
            if (tag != null && !tag.isEmpty() && !"all".equals(tag) && !tags().contains(tag)) return false;
            if (lowerQuery == null || lowerQuery.isEmpty()) return true;
            return containsLower(name, lowerQuery) || containsLower(target, lowerQuery)
                || containsLower(status, lowerQuery) || containsLower(hdr, lowerQuery);
        }
    }

    public record McpListResponse(boolean ok, String message, List<McpItem> items, String revision) {
        public McpListResponse(boolean ok, String message, List<McpItem> items) { this(ok, message, items, ""); }
    }
    public record McpDetail(boolean ok, String message, String name, String transport, String target, List<String> envNames, List<String> headerNames, String revision) {
        public McpDetail(boolean ok, String message, String name, String transport, String target, List<String> envNames, List<String> headerNames) {
            this(ok, message, name, transport, target, envNames, headerNames, "");
        }
    }
    public record ParsedKv(List<String> envLike, List<String> hdrLike) { public static final ParsedKv EMPTY = new ParsedKv(List.of(), List.of()); }
    public record McpValidation(boolean ok, String errorKey, String errorArg) { public static final McpValidation VALID = new McpValidation(true, "", ""); }

    private ExtManageModels() {}

    public static CommandsResponse parseCommands(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        List<Object> rawScopes = MiniJson.asArr(root.get("scopes"));
        List<CmdScope> scopes = new ArrayList<>(rawScopes.size());
        for (Object so : rawScopes) {
            Map<String, Object> sm = MiniJson.asObj(so);
            String scope = MiniJson.str(sm, "scope", "");
            if (scope.isEmpty()) continue;
            List<Object> rawItems = MiniJson.asArr(sm.get("items"));
            List<CmdItem> items = new ArrayList<>(rawItems.size());
            for (Object io : rawItems) {
                Map<String, Object> cm = MiniJson.asObj(io);
                String name = MiniJson.str(cm, "name", "");
                if (!name.isEmpty()) items.add(new CmdItem(name, MiniJson.str(cm, "description", ""),
                    MiniJson.str(cm, "hint", ""), MiniJson.str(cm, "body", ""), MiniJson.str(cm, "extra", ""), MiniJson.bool(cm, "editable", false)));
            }
            scopes.add(new CmdScope(scope, MiniJson.str(sm, "dir", ""), MiniJson.str(sm, "error", ""), List.copyOf(items)));
        }
        return new CommandsResponse(MiniJson.str(root, "workspace", ""), List.copyOf(scopes));
    }

    public static String normalizeCommandName(String raw) {
        String s = raw == null ? "" : raw.trim();
        return s.startsWith("/") ? s.substring(1).trim() : s;
    }

    public static String validateCommand(String rawName, String body) {
        if (!CMD_NAME_RE.matcher(normalizeCommandName(rawName)).matches()) return "名字只能用字母、数字、- 和 _，不超过 40 个字符";
        String b = body == null ? "" : body;
        if (b.trim().isEmpty()) return "指令内容不能是空的";
        if (b.getBytes(StandardCharsets.UTF_8).length > MAX_CMD_BODY_BYTES) return "指令内容太长了（上限 64 KB）";
        return "";
    }

    public static Map<String, Object> buildSaveCommandPayload(
        String scope, String dir, String rawName, String oldName, String description, String hint, String body
    ) {
        String name = normalizeCommandName(rawName);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scope", "project".equals(scope) ? "project" : "user");
        out.put("dir", dir == null ? "" : dir);
        out.put("name", name);
        out.put("description", description == null ? "" : description);
        out.put("hint", hint == null ? "" : hint);
        out.put("body", body == null ? "" : body);
        if (oldName != null && !oldName.isEmpty()) { if (!oldName.equals(name)) out.put("oldName", oldName); }
        else out.put("fresh", true);
        return out;
    }

    public static Map<String, Object> buildDeleteCommandPayload(String scope, String dir, String name) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scope", "project".equals(scope) ? "project" : "user");
        out.put("dir", dir == null ? "" : dir);
        out.put("name", name == null ? "" : name);
        return out;
    }

    public static McpListResponse parseMcpList(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        if (root.containsKey("ok") && !MiniJson.bool(root, "ok", true)) return new McpListResponse(false, MiniJson.str(root, "message", ""), List.of());
        List<McpItem> out = new ArrayList<>();
        for (Object o : MiniJson.asArr(root.get("items"))) {
            Map<String, Object> m = MiniJson.asObj(o);
            String name = MiniJson.str(m, "name", "");
            if (!name.isEmpty()) out.add(new McpItem(name, MiniJson.str(m, "target", ""), MiniJson.bool(m, "ok", false),
                MiniJson.str(m, "status", ""), MiniJson.bool(m, "cloud", false), MiniJson.bool(m, "user", false),
                MiniJson.str(m, "hdr", ""), MiniJson.bool(m, "disabled", false)));
        }
        return new McpListResponse(true, "", List.copyOf(out), MiniJson.str(root, "revision", ""));
    }

    public static McpDetail parseMcpDetail(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        if (!MiniJson.bool(root, "ok", false)) return new McpDetail(false, MiniJson.str(root, "message", ""), "", "stdio", "", List.of(), List.of());
        String tr = MiniJson.str(root, "transport", "stdio");
        if (!"http".equals(tr) && !"sse".equals(tr)) tr = "stdio";
        return new McpDetail(true, "", MiniJson.str(root, "name", ""), tr, MiniJson.str(root, "target", ""),
            strList(root.get("envNames")), strList(root.get("headerNames")), MiniJson.str(root, "revision", ""));
    }

    public static List<McpItem> filterMcp(List<McpItem> items, String tag, String query) {
        if (items == null || items.isEmpty()) return List.of();
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<McpItem> out = new ArrayList<>(items.size());
        for (McpItem m : items) if (m.matches(tag, q)) out.add(m);
        return Collections.unmodifiableList(out);
    }

    /** 环境变量 / 请求头切分：含换行按行切，否则按逗号切，区分 KEY=VAL 与 Header: VAL。 */
    public static ParsedKv parseEnvOrHeaders(String raw) {
        if (raw == null || raw.trim().isEmpty()) return ParsedKv.EMPTY;
        String[] parts = raw.indexOf('\n') >= 0 ? raw.split("\n") : raw.split(",");
        List<String> envs = new ArrayList<>(), hdrs = new ArrayList<>();
        for (String p : parts) {
            String s = p.trim();
            if (s.isEmpty()) continue;
            if (ENV_KV_RE.matcher(s).matches()) envs.add(s);
            else if (s.indexOf(':') > 0) hdrs.add(s);
        }
        return new ParsedKv(List.copyOf(envs), List.copyOf(hdrs));
    }

    /** 检测远程 MCP 地址是否为 RFC1918 私网 / 链路本地局域网 IPv4（排除 127.x 回环）。 */
    public static boolean isPrivateOrLanUrl(String target) {
        Matcher m = IPV4_RE.matcher(extractHost(target));
        if (!m.matches()) return false;
        int a = parseOctet(m.group(1)), b = parseOctet(m.group(2)), c = parseOctet(m.group(3)), d = parseOctet(m.group(4));
        if (a < 0 || b < 0 || c < 0 || d < 0 || a == 127) return false;
        return a == 10 || (a == 192 && b == 168) || (a == 172 && b >= 16 && b <= 31) || (a == 169 && b == 254);
    }

    public static boolean isLoopbackUrl(String target) {
        String host = extractHost(target).toLowerCase(Locale.ROOT);
        if ("localhost".equals(host) || "::1".equals(host)) return true;
        Matcher m = IPV4_RE.matcher(host);
        return m.matches() && parseOctet(m.group(1)) == 127 && parseOctet(m.group(2)) >= 0
            && parseOctet(m.group(3)) >= 0 && parseOctet(m.group(4)) >= 0;
    }

    public static String firstRemoteEnvViolation(String transport, ParsedKv kv) {
        return ("stdio".equals(transport) || kv == null || kv.envLike().isEmpty()) ? "" : kv.envLike().get(0);
    }

    public static List<String> droppedHeadersOnStdioSwitch(String transport, List<String> fullHeaders, Set<String> dropHeaders) {
        return "stdio".equals(transport) ? remainingKeys(fullHeaders, dropHeaders) : List.of();
    }

    public static List<String> remainingKeys(List<String> fullKeys, Set<String> dropped) {
        if (fullKeys == null || fullKeys.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(fullKeys.size());
        for (String k : fullKeys) if (dropped == null || !dropped.contains(k)) out.add(k);
        return Collections.unmodifiableList(out);
    }

    public static McpValidation validateMcpForm(String rawName, String transport, String rawTarget, ParsedKv kv) {
        String name = rawName == null ? "" : rawName.trim();
        if (!MCP_NAME_RE.matcher(name).matches() || name.startsWith("-")) return new McpValidation(false, "名字只能用字母、数字、点、下划线、横线", "");
        String tr = ("http".equals(transport) || "sse".equals(transport)) ? transport : "stdio";
        String target = rawTarget == null ? "" : rawTarget.trim();
        if (target.isEmpty()) return new McpValidation(false, "缺少命令或地址", "");
        if (!"stdio".equals(tr) && (target.startsWith("-") || !HTTP_URL_RE.matcher(target).matches())) {
            return new McpValidation(false, "地址要以 http:// 或 https:// 开头", "");
        }
        String badEnv = firstRemoteEnvViolation(tr, kv);
        if (!badEnv.isEmpty()) {
            return new McpValidation(false, "远程 MCP 要填请求头：把 {0} 改成冒号写法，例如 Authorization: Bearer 你的令牌", badEnv);
        }
        return McpValidation.VALID;
    }

    public static Map<String, Object> buildAddMcpPayload(String name, String transport, String target, ParsedKv kv) {
        String tr = ("http".equals(transport) || "sse".equals(transport)) ? transport : "stdio";
        ParsedKv safe = kv == null ? ParsedKv.EMPTY : kv;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name == null ? "" : name.trim());
        out.put("transport", tr);
        out.put("target", target == null ? "" : target.trim());
        out.put("env", safe.envLike());
        out.put("headers", safe.hdrLike());
        return out;
    }

    public static Map<String, Object> buildEditMcpPayload(
        String origName, String newName, String transport, String target,
        ParsedKv kv, Set<String> dropEnv, Set<String> dropHeaders
    ) {
        Map<String, Object> out = buildAddMcpPayload(origName, transport, target, kv);
        out.put("newName", newName == null ? "" : newName.trim());
        out.put("dropEnv", dropEnv == null ? List.of() : new ArrayList<>(dropEnv));
        out.put("dropHeaders", dropHeaders == null ? List.of() : new ArrayList<>(dropHeaders));
        return out;
    }

    public static String stringifyPayload(Map<String, Object> payload) {
        return JsonWriter.stringify(payload == null ? Map.of() : payload);
    }

    private static String extractHost(String target) {
        if (target == null) return "";
        String s = SCHEME_RE.matcher(target.trim()).replaceFirst("");
        int slash = -1;
        for (int i = 0; i < s.length(); i++) { char c = s.charAt(i); if (c == '/' || c == '?' || c == '#') { slash = i; break; } }
        String auth = slash >= 0 ? s.substring(0, slash) : s;
        int at = auth.lastIndexOf('@');
        if (at >= 0) auth = auth.substring(at + 1);
        if (auth.startsWith("[")) { int rb = auth.indexOf(']'); return rb > 1 ? auth.substring(1, rb) : ""; }
        int colon = auth.indexOf(':');
        return colon >= 0 ? auth.substring(0, colon) : auth;
    }

    private static int parseOctet(String s) {
        if (s == null || s.isEmpty() || s.length() > 3) return -1;
        int v = 0;
        for (int i = 0; i < s.length(); i++) { char c = s.charAt(i); if (c < '0' || c > '9') return -1; v = v * 10 + (c - '0'); }
        return v <= 255 ? v : -1;
    }

    private static boolean containsLower(String s, String q) { return s != null && !s.isEmpty() && s.toLowerCase(Locale.ROOT).contains(q); }

    private static List<String> strList(Object raw) {
        List<Object> arr = MiniJson.asArr(raw);
        if (arr.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(arr.size());
        for (Object o : arr) if (o instanceof String s && !s.isEmpty()) out.add(s);
        return List.copyOf(out);
    }
}
