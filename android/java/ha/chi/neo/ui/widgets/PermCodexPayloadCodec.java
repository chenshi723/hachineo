package ha.chi.neo.ui.widgets;

import ha.chi.neo.ui.model.CodexLoginModels.ApprovalElicitationCard;
import ha.chi.neo.ui.model.CodexLoginModels.ElicitationField;
import ha.chi.neo.ui.model.CodexLoginModels.FieldType;
import ha.chi.neo.ui.model.CodexLoginModels.FileDiffPreview;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.theme.NativeTheme;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PermCodexBridgeHelper 的纯载荷编解码协作者（位于 ui/widgets）：
 * 1) 解析 ApplyPatch changes[].diff / unifiedDiff / missingDiff / diffAvailable；
 * 2) 解析 item/tool/requestUserInput(questions[]) 与 mcpServer/elicitation/request(requestedSchema.properties)；
 * 3) 序列化网关 /api/perm/answer 所需的嵌套 answers 与类型化 content。
 */
final class PermCodexPayloadCodec {
    private static final Pattern BACKTICK_APPROVAL_RE = Pattern.compile(
        "^(?:command\\s+)?`([\\s\\S]+)`\\s+requires\\s+approval(?:\\s*[:：]\\s*([\\s\\S]*))?$",
        Pattern.CASE_INSENSITIVE
    );
    private static final Set<String> IGNORED_ENVELOPE_KEYS = Set.of(
        "serverEpoch", "server_epoch", "bootId", "hasAlways", "humanCheckpoint", "isHumanCheckpoint",
        "guard", "highRiskTokens", "threadId", "turnId", "itemId", "mode", "_meta",
        "requestedSchema", "fields", "codexApprovalElicitation"
    );
    private static final Set<String> MCP_META_KEYS = Set.of(
        "server", "serverName", "tool", "toolName", "title", "reason", "message", "description",
        "tool_description", "toolDescription", "arguments", "args", "params"
    );

    private PermCodexPayloadCodec() {}

    static FileDiffPreview buildDiffPreview(
        String toolName, Map<String, Object> m, LiveStatusModels.PendingPermInfo live
    ) {
        boolean missingExplicit = MiniJson.bool(m, "missingDiff", false)
            || (m.containsKey("diffAvailable") && !MiniJson.bool(m, "diffAvailable", true));

        String unified = PermCardStateHelper.firstStr(m, "unifiedDiff", "diff", "patch");
        List<Object> changes = MiniJson.asArr(m.get("changes"));
        String firstChangePath = "";
        StringBuilder fromChanges = new StringBuilder();
        for (Object item : changes) {
            Map<String, Object> cm = MiniJson.asObj(item);
            String path = PermCardStateHelper.firstStr(cm, "path", "filePath", "file_path");
            String kind = PermCardStateHelper.firstStr(cm, "kind", "type", "action");
            String chDiff = PermCardStateHelper.firstStr(cm, "diff", "patch", "unifiedDiff");
            if (firstChangePath.isEmpty() && !path.isEmpty()) firstChangePath = path;
            if (unified.isEmpty() && !chDiff.isEmpty()) {
                if (fromChanges.length() > 0) fromChanges.append('\n');
                if (!path.isEmpty() && !chDiff.contains(path)) {
                    fromChanges.append("+++ ").append(kind.isEmpty() ? path : (kind + " " + path)).append('\n');
                }
                fromChanges.append(chDiff);
            }
        }
        if (unified.isEmpty() && fromChanges.length() > 0) unified = fromChanges.toString();

        if (!missingExplicit && !unified.isEmpty()) {
            int added = 0;
            int deleted = 0;
            for (String line : unified.split("\\r?\\n", -1)) {
                if (line.startsWith("+") && !line.startsWith("+++")) added++;
                else if (line.startsWith("-") && !line.startsWith("---")) deleted++;
            }
            return FileDiffPreview.unified(unified, added, deleted);
        }

        String grantRoot = PermCardStateHelper.firstStr(m, "grantRoot", "grant_root", "path", "file_path");
        if (grantRoot.isEmpty()) grantRoot = firstChangePath;
        if (grantRoot.isEmpty() && live != null) grantRoot = live.blockedPath();
        if (missingExplicit || PermCodexBridgeHelper.isApplyPatchTool(toolName)) {
            return FileDiffPreview.missingFallback(
                grantRoot,
                MiniJson.bool(m, "outsideWorkspace", false),
                MiniJson.bool(m, "sensitivePath", live != null && live.hasGuard()),
                MiniJson.bool(m, "hasUncommittedGitChanges", false),
                MiniJson.str(m, "snapshotToken", "")
            );
        }
        return null;
    }

    static List<ElicitationField> buildFields(Map<String, Object> m, LiveStatusModels.PendingPermInfo live) {
        List<ElicitationField> out = new ArrayList<>();
        List<Object> rawQuestions = MiniJson.asArr(m.get("questions"));
        if (!rawQuestions.isEmpty()) {
            parseQuestionsInto(rawQuestions, out);
            if (!out.isEmpty()) return out;
        }
        Map<String, Object> schema = MiniJson.asObj(m.get("requestedSchema"));
        Map<String, Object> props = MiniJson.asObj(schema.get("properties"));
        if (!props.isEmpty()) {
            parseRequestedSchemaInto(schema, props, out);
            if (!out.isEmpty()) return out;
        }
        parseGenericFieldsInto(MiniJson.asArr(m.get("fields")), out);
        if (out.isEmpty() && live != null && !live.questions().isEmpty()) {
            int idx = 0;
            for (LiveStatusModels.PermQuestion q : live.questions()) {
                List<String> opts = new ArrayList<>();
                for (LiveStatusModels.PermOption o : q.options()) {
                    if (!o.label().isEmpty()) opts.add(o.label());
                }
                FieldType type = opts.isEmpty() ? FieldType.TEXT
                    : (q.multiSelect() ? FieldType.MULTI_SELECT : FieldType.SINGLE_SELECT);
                out.add(new ElicitationField("q_" + idx++, q.question(), type, true, false, opts, ""));
            }
        }
        return out;
    }

    static Map<String, Object> serializeUserInputAnswers(
        ApprovalElicitationCard card, Map<String, String> answers
    ) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, String> src = answers == null ? Map.of() : answers;
        if (card != null && !card.fields().isEmpty()) {
            for (ElicitationField f : card.fields()) {
                if (f == null || f.key().isEmpty()) continue;
                List<String> vals = splitAnswerValues(f, src.get(f.key()));
                Map<String, Object> wrap = new LinkedHashMap<>();
                wrap.put("answers", vals);
                out.put(f.key(), wrap);
            }
            return out;
        }
        for (Map.Entry<String, String> e : src.entrySet()) {
            if (e.getKey() == null || e.getKey().isEmpty()) continue;
            List<String> vals = (e.getValue() == null || e.getValue().isEmpty()) ? List.of() : List.of(e.getValue());
            Map<String, Object> wrap = new LinkedHashMap<>();
            wrap.put("answers", vals);
            out.put(e.getKey(), wrap);
        }
        return out;
    }

    static Map<String, Object> serializeElicitationContent(
        ApprovalElicitationCard card, Map<String, String> answers
    ) {
        Map<String, Object> content = new LinkedHashMap<>();
        Map<String, String> src = answers == null ? Map.of() : answers;
        Map<String, FieldType> types = new LinkedHashMap<>();
        if (card != null) {
            for (ElicitationField f : card.fields()) {
                if (f != null && !f.key().isEmpty()) types.put(f.key(), f.type());
            }
        }
        for (Map.Entry<String, String> e : src.entrySet()) {
            String key = e.getKey();
            if (key == null || key.isEmpty()) continue;
            String val = e.getValue() == null ? "" : e.getValue();
            FieldType ft = types.getOrDefault(key, FieldType.TEXT);
            if (ft == FieldType.BOOLEAN) content.put(key, "true".equalsIgnoreCase(val));
            else if (val.isEmpty()) continue;
            else if (ft == FieldType.NUMBER) content.put(key, parseNumberOrString(val));
            else content.put(key, val);
        }
        return content;
    }

    static boolean collectGuardAndRiskTokens(
        Map<String, Object> m, LiveStatusModels.PendingPermInfo live, List<String> highRisk
    ) {
        for (Object item : MiniJson.asArr(m.get("highRiskTokens"))) {
            if (item instanceof String s && !s.trim().isEmpty()) addUnique(highRisk, PermCardStateHelper.formatGuardSummary("", "", s.trim()));
        }
        boolean hasMapGuard = false;
        String mapCat = "", mapWhat = "";
        Object rawGuard = m.get("guard");
        if (rawGuard instanceof Map<?, ?>) {
            Map<String, Object> gm = MiniJson.asObj(rawGuard);
            mapCat = MiniJson.str(gm, "cat", "").trim();
            mapWhat = MiniJson.str(gm, "what", "").trim();
            String risk = MiniJson.str(gm, "risk", MiniJson.str(gm, "severity", "")).trim();
            if (!mapCat.isEmpty() || !mapWhat.isEmpty() || !risk.isEmpty()) {
                hasMapGuard = true;
                if (!"project".equals(mapCat) && !"userconf".equals(mapCat))
                    addUnique(highRisk, PermCardStateHelper.formatGuardSummary(risk, mapCat, mapWhat));
            }
        }
        if (live != null && live.hasGuard()) {
            String lCat = live.guardCat().trim(), lWhat = live.guardWhat().trim();
            if (!"project".equals(lCat) && !"userconf".equals(lCat) && !(hasMapGuard && mapCat.equals(lCat) && mapWhat.equals(lWhat)))
                addUnique(highRisk, PermCardStateHelper.formatGuardSummary("", lCat, lWhat));
        }
        return hasMapGuard;
    }

    static PermElicitationFormView.PresentationOverrides buildPresentationOverrides(
        String baseTool, LiveStatusModels.PendingPermInfo live, Map<String, Object> m
    ) { return buildPresentationOverrides(baseTool, live, m, false); }

    static PermElicitationFormView.PresentationOverrides buildPresentationOverrides(
        String baseTool, LiveStatusModels.PendingPermInfo live, Map<String, Object> m, boolean humanCheckpoint
    ) {
        String guardCat = (live != null && live.hasGuard()) ? live.guardCat()
            : (m != null && m.get("guard") instanceof Map<?, ?> ? MiniJson.str(MiniJson.asObj(m.get("guard")), "cat", "").trim() : "");
        boolean isUserConf = "UserConfig".equalsIgnoreCase(baseTool) || "userconf".equals(guardCat);
        boolean isProjConf = "ProjectConfig".equalsIgnoreCase(baseTool) || "project".equals(guardCat);
        if (isUserConf) guardCat = "userconf";
        else if (isProjConf) guardCat = "project";
        boolean hasGuard = !guardCat.isEmpty() || (live != null && live.hasGuard());
        boolean explicitCheckpoint = (live != null && live.isHumanCheckpoint())
            || (m != null && MiniJson.bool(m, "humanCheckpoint", MiniJson.bool(m, "isHumanCheckpoint", MiniJson.bool(m, "requiredHumanApproval", false))));
        boolean isTurnDedupDeviceGuard = guardCat.startsWith("device:") && !explicitCheckpoint;
        boolean noSession = !isTurnDedupDeviceGuard && (humanCheckpoint || explicitCheckpoint
            || (live != null && !live.hasAlways()) || (m != null && m.containsKey("hasAlways") && !MiniJson.bool(m, "hasAlways", true)));
        String guardDesc = !hasGuard ? ""
            : (!isUserConf && !isProjConf && !"error".equals(guardCat) && noSession
                ? NativeTheme.t("若非你主动要求，可能是网页或文件中的注入指令，建议拒绝。")
                : PermCardStateHelper.guardDescription(guardCat));
        boolean projUncertain = isProjConf && m != null && MiniJson.bool(m, "uncertain", false);
        String approveLbl = isUserConf ? NativeTheme.t("保留改动") : (isProjConf ? NativeTheme.t(projUncertain ? "仅本次允许" : "允许并记住") : "");
        String declineLbl = isUserConf ? NativeTheme.t("撤销改动") : (isProjConf ? NativeTheme.t("不加载") : "");
        var extras = PermElicitationSelectHelper.extractFieldExtras(m, live);
        return (guardDesc.isEmpty() && approveLbl.isEmpty() && declineLbl.isEmpty() && extras.isEmpty())
            ? PermElicitationFormView.PresentationOverrides.NONE
            : new PermElicitationFormView.PresentationOverrides(guardDesc, approveLbl, declineLbl, extras);
    }

    static boolean isRawMcpApprovalElicitation(Map<String, Object> m) {
        if (m == null || m.isEmpty()) return false;
        Map<String, Object> meta = MiniJson.asObj(m.get("_meta"));
        if (!"mcp_tool_call".equalsIgnoreCase(MiniJson.str(meta, "codex_approval_kind", "").trim())) return false;
        return MiniJson.asObj(MiniJson.asObj(m.get("requestedSchema")).get("properties")).isEmpty();
    }

    private static String[] extractMcpServerTool(String baseTool, Map<String, Object> map, Map<String, Object> meta) {
        String srv = PermCardStateHelper.firstStr(map, "server", "serverName").trim();
        String tl = PermCardStateHelper.firstStr(map, "tool", "toolName").trim();
        if (tl.isEmpty()) tl = PermCardStateHelper.firstStr(meta, "tool_name", "toolName").trim();
        String bt = baseTool == null ? "" : baseTool.trim();
        if (bt.toLowerCase(Locale.ROOT).startsWith("mcp:") && (srv.isEmpty() || tl.isEmpty())) {
            String rest = bt.substring(4).trim();
            int slash = rest.indexOf('/');
            if (slash > 0) {
                if (srv.isEmpty()) srv = rest.substring(0, slash).trim();
                if (tl.isEmpty()) tl = rest.substring(slash + 1).trim();
            } else if (srv.isEmpty()) srv = rest;
        }
        return new String[] { srv, tl };
    }

    static String resolveMcpApprovalTitle(String baseTool, Map<String, Object> m) {
        Map<String, Object> map = m == null ? Map.of() : m;
        boolean rawMcp = isRawMcpApprovalElicitation(map);
        boolean isMcpTool = baseTool != null && baseTool.trim().toLowerCase(Locale.ROOT).startsWith("mcp:");
        if (!rawMcp && !isMcpTool) return "";
        String[] st = extractMcpServerTool(baseTool, map, MiniJson.asObj(map.get("_meta")));
        if ("device".equalsIgnoreCase(st[0])) {
            String dev = PermCardStateHelper.displayDeviceToolName(st[1]);
            if (!dev.isEmpty()) return dev;
        }
        if (!rawMcp) return "";
        String target = (!st[0].isEmpty() && !st[1].isEmpty()) ? (st[0] + "/" + st[1]) : (!st[0].isEmpty() ? st[0] : st[1]);
        return !target.isEmpty() ? NativeTheme.f("插件调用：{0}", target) : NativeTheme.t("插件调用");
    }

    static String sanitizeCommandSubtitle(String sub, String command, boolean hasGuardBanner) {
        String s = sub == null ? "" : sub.trim(), cmd = command == null ? "" : command.trim();
        if (s.isEmpty() || cmd.isEmpty()) return s;
        String fallback = hasGuardBanner ? "" : NativeTheme.t("该命令触发安全规则，需要你的确认");
        Matcher bm = BACKTICK_APPROVAL_RE.matcher(s);
        if (bm.matches()) {
            String rest = bm.group(2) == null ? "" : bm.group(2).trim();
            return isGenericApprovalBoilerplate(rest) ? fallback : rest;
        }
        String normSub = s.replaceAll("\\s+", " "), normCmd = cmd.replaceAll("\\s+", " ");
        if (normSub.equals(normCmd) || (normCmd.length() > 90 && normSub.equals(PermCardStateHelper.compactArg(cmd)))) return "";
        int idx = s.indexOf(cmd);
        if (idx >= 0 && cmd.length() >= 8) {
            String before = s.substring(0, idx).replaceAll("[`\"'\\s]+$", "").trim();
            String after = s.substring(idx + cmd.length()).replaceAll("^[`\"'\\s]+", "").trim();
            boolean hasReq = after.toLowerCase(Locale.ROOT).startsWith("requires approval");
            if (hasReq) after = after.replaceFirst("(?i)^requires\\s+approval(?:\\s*[:：]\\s*)?", "").trim();
            String rest = before.isEmpty() ? after : (after.isEmpty() ? before : (before + " " + after));
            if (rest.isEmpty()) return hasReq ? fallback : "";
            return isGenericApprovalBoilerplate(rest) ? fallback : rest;
        }
        return isGenericApprovalBoilerplate(s) ? fallback : s;
    }

    private static boolean isGenericApprovalBoilerplate(String s) {
        if (s == null || s.trim().isEmpty()) return true;
        String lo = s.trim().replaceAll("[.。!！]+$", "").trim().toLowerCase(Locale.ROOT);
        return lo.isEmpty() || "requires approval".equals(lo) || "requires human approval".equals(lo)
            || (lo.length() <= 96 && (lo.endsWith(" requires human approval") || lo.endsWith(" requires approval")));
    }

    static String formatApprovalBody(String baseTool, String rawDetail, Map<String, Object> m, String subtitle) {
        if (PermCardStateHelper.isConfigTool(baseTool)) return PermCardStateHelper.formatConfigDetailText(baseTool, rawDetail, m);
        if (PermCardStateHelper.isPlanTool(baseTool)) return PermCardStateHelper.formatPlanPreview(rawDetail, "");
        String bt = baseTool == null ? "" : baseTool.trim();
        String lower = bt.toLowerCase(Locale.ROOT);
        Map<String, Object> map = m == null ? Map.of() : m;
        String sub = subtitle == null ? "" : subtitle.trim();
        if ("item/permissions/requestapproval".equals(lower)) return formatPermissionsRequestBody(map, sub);
        if (lower.startsWith("mcp:") || isRawMcpApprovalElicitation(map)) return formatMcpRequestBody(bt, map, sub);
        String raw = rawDetail == null ? "" : rawDetail.trim();
        if (raw.isEmpty()) return "";
        if (!PermCardStateHelper.looksLikeJsonBlob(raw)) return raw;
        String kv = formatFlatKeyValues(map, false);
        return !kv.isEmpty() ? kv : PermCardStateHelper.formatResolvedArg(baseTool, "", raw);
    }

    private static String formatPermissionsRequestBody(Map<String, Object> m, String subtitle) {
        StringBuilder sb = new StringBuilder();
        String permLines = formatPermissionsDetail(m.get("permissions"));
        String scope = MiniJson.str(m, "scope", "").trim();
        if (!permLines.isEmpty()) sb.append(permLines);
        else if (!scope.isEmpty()) sb.append(scope);
        String reason = PermCardStateHelper.firstStr(m, "reason", "message").trim();
        if (!reason.isEmpty() && !reason.equals(subtitle) && (sb.length() == 0 || !sb.toString().contains(reason))) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(reason);
        }
        return sb.toString();
    }

    private static String formatPermissionsDetail(Object rawPerms) {
        if (rawPerms instanceof Map<?, ?> pm && !pm.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<?, ?> e : pm.entrySet()) {
                if (e.getKey() == null || e.getValue() == null || Boolean.FALSE.equals(e.getValue())) continue;
                String k = String.valueOf(e.getKey()).trim();
                if (k.isEmpty()) continue;
                if (sb.length() > 0) sb.append('\n');
                String valDesc = summarizePermValue(e.getValue());
                sb.append(valDesc.isEmpty() ? k : (k + ": " + valDesc));
            }
            return sb.toString();
        }
        return PermCardStateHelper.formatPermissionScope(rawPerms);
    }

    private static String summarizePermValue(Object v) {
        if (v instanceof Boolean b) return b ? "enabled" : "";
        if (v instanceof String s) return s.trim();
        if (v instanceof Number) return String.valueOf(v);
        if (v instanceof List<?> list) {
            List<String> items = new ArrayList<>();
            for (Object it : list) {
                String s = it == null ? "" : String.valueOf(it).trim();
                if (!s.isEmpty()) items.add(s);
                if (items.size() >= 6) break;
            }
            return String.join(", ", items);
        }
        if (v instanceof Map<?, ?> sub) {
            List<String> parts = new ArrayList<>();
            for (Map.Entry<?, ?> e : sub.entrySet()) {
                if (e.getKey() == null || e.getValue() == null || Boolean.FALSE.equals(e.getValue())) continue;
                String sk = String.valueOf(e.getKey()).trim();
                String sv = summarizePermValue(e.getValue());
                if (sv.isEmpty() || "enabled".equals(sv)) parts.add(sk);
                else parts.add(sk + "=" + sv);
                if (parts.size() >= 6) break;
            }
            return String.join(", ", parts);
        }
        return "";
    }

    private static String formatMcpRequestBody(String baseTool, Map<String, Object> m, String subtitle) {
        Map<String, Object> meta = MiniJson.asObj(m.get("_meta"));
        String[] st = extractMcpServerTool(baseTool, m, meta);
        String target = (!st[0].isEmpty() && !st[1].isEmpty()) ? (st[0] + "/" + st[1]) : (!st[0].isEmpty() ? st[0] : st[1]);
        String desc = PermCardStateHelper.firstStr(meta, "tool_description", "toolDescription").trim();
        if (desc.isEmpty()) desc = PermCardStateHelper.firstStr(m, "tool_description", "toolDescription", "description").trim();
        String reason = PermCardStateHelper.firstStr(m, "reason", "message").trim();
        Object rawArgs = m.get("arguments");
        if (rawArgs == null) rawArgs = m.get("args") != null ? m.get("args") : m.get("params");
        if (rawArgs == null) rawArgs = meta.get("tool_params") != null ? meta.get("tool_params") : meta.get("toolParams");
        String argLines = rawArgs instanceof Map<?, ?> ? formatFlatKeyValues(MiniJson.asObj(rawArgs), false)
            : (rawArgs != null ? summarizePermValue(rawArgs) : formatFlatKeyValues(m, true));
        StringBuilder sb = new StringBuilder();
        if (!desc.isEmpty() && !desc.equals(subtitle) && !subtitle.contains(desc)) sb.append(desc);
        if (!reason.isEmpty() && !reason.equals(subtitle) && !subtitle.contains(reason) && !reason.equals(desc)) {
            sb.append(sb.length() > 0 ? "\n" : "").append(reason);
        }
        if (!argLines.isEmpty()) sb.append(sb.length() > 0 ? "\n" : "").append(argLines);
        if (sb.length() == 0 && subtitle.isEmpty() && !target.isEmpty()) sb.append(target);
        return sb.toString();
    }

    private static String formatFlatKeyValues(Map<String, Object> m, boolean skipMcpMeta) {
        if (m == null || m.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (Map.Entry<String, Object> e : m.entrySet()) {
            String k = e.getKey() == null ? "" : e.getKey().trim();
            if (k.isEmpty() || e.getValue() == null) continue;
            if (IGNORED_ENVELOPE_KEYS.contains(k) || (skipMcpMeta && MCP_META_KEYS.contains(k))) continue;
            String val = summarizePermValue(e.getValue());
            if (val.isEmpty()) continue;
            if (val.length() > 140) val = val.substring(0, 139) + "…";
            if (sb.length() > 0) sb.append('\n');
            sb.append(k).append(": ").append(val);
            if (++count >= 8) break;
        }
        return sb.toString();
    }

    private static void parseQuestionsInto(List<Object> rawQuestions, List<ElicitationField> out) {
        int idx = 0;
        for (Object item : rawQuestions) {
            Map<String, Object> qm = MiniJson.asObj(item);
            String id = MiniJson.str(qm, "id", "").trim();
            if (id.isEmpty()) id = "q_" + idx;
            idx++;
            String header = MiniJson.str(qm, "header", "").trim();
            String question = PermCardStateHelper.firstStr(qm, "question", "prompt").trim();
            String label = (!header.isEmpty() && !question.isEmpty() && !question.equals(header))
                ? (header + " — " + question)
                : (!question.isEmpty() ? question : (!header.isEmpty() ? header : id));
            List<String> opts = extractOptions(qm.get("options"));
            boolean multi = MiniJson.bool(qm, "multiSelect", MiniJson.bool(qm, "is_multi_select", false));
            boolean req = !qm.containsKey("required") || MiniJson.bool(qm, "required", true);
            boolean secret = MiniJson.bool(
                qm, "isSecret", MiniJson.bool(qm, "secret", MiniJson.bool(qm, "sensitive", false))
            );
            FieldType type = opts.isEmpty() ? FieldType.TEXT
                : (multi ? FieldType.MULTI_SELECT : FieldType.SINGLE_SELECT);
            out.add(new ElicitationField(id, label, type, req, secret, opts, readDefaultValue(qm, "default", "defaultValue")));
        }
    }

    private static void parseRequestedSchemaInto(
        Map<String, Object> schema, Map<String, Object> props, List<ElicitationField> out
    ) {
        Set<String> requiredSet = new HashSet<>();
        for (Object r : MiniJson.asArr(schema.get("required"))) {
            if (r instanceof String s && !s.trim().isEmpty()) requiredSet.add(s.trim());
        }
        for (Map.Entry<String, Object> e : props.entrySet()) {
            String key = e.getKey() == null ? "" : e.getKey().trim();
            if (key.isEmpty()) continue;
            Map<String, Object> spec = MiniJson.asObj(e.getValue());
            String title = MiniJson.str(spec, "title", "").trim();
            String desc = MiniJson.str(spec, "description", "").trim();
            String label = !title.isEmpty() ? title : (!desc.isEmpty() ? desc : key);
            List<String> opts = extractOptions(spec.get("enum"));
            if (opts.isEmpty()) opts = extractOptions(spec.get("options"));
            FieldType type = !opts.isEmpty()
                ? FieldType.SINGLE_SELECT
                : parseFieldType(MiniJson.str(spec, "type", "string"));
            String fmt = MiniJson.str(spec, "format", "").trim().toLowerCase(Locale.ROOT);
            boolean secret = "password".equals(fmt)
                || MiniJson.bool(spec, "writeOnly", false)
                || MiniJson.bool(spec, "secret", false)
                || MiniJson.bool(spec, "sensitive", false);
            out.add(new ElicitationField(
                key, label, type, requiredSet.contains(key), secret, opts, readDefaultValue(spec, "default", "defaultValue")
            ));
        }
    }

    private static void parseGenericFieldsInto(List<Object> rawFields, List<ElicitationField> out) {
        for (Object item : rawFields) {
            Map<String, Object> fm = MiniJson.asObj(item);
            String key = PermCardStateHelper.firstStr(fm, "key", "id", "name").trim();
            if (key.isEmpty()) continue;
            String label = PermCardStateHelper.firstStr(fm, "label", "title", "question");
            if (label.isEmpty()) label = key;
            List<String> opts = extractOptions(fm.get("options"));
            if (opts.isEmpty()) opts = extractOptions(fm.get("enum"));
            boolean multi = MiniJson.bool(fm, "multiSelect", MiniJson.bool(fm, "is_multi_select", false));
            FieldType type = parseFieldType(MiniJson.str(fm, "type", "text"));
            if (!opts.isEmpty() && type == FieldType.TEXT) {
                type = multi ? FieldType.MULTI_SELECT : FieldType.SINGLE_SELECT;
            }
            boolean req = MiniJson.bool(fm, "required", false);
            boolean sens = MiniJson.bool(
                fm, "sensitive", MiniJson.bool(fm, "secret", MiniJson.bool(fm, "isSecret", false))
            );
            out.add(new ElicitationField(key, label, type, req, sens, opts, readDefaultValue(fm, "defaultValue", "default")));
        }
    }

    private static List<String> splitAnswerValues(ElicitationField f, String raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        if (f.type() != FieldType.MULTI_SELECT) return List.of(raw);
        if (f.options().contains(raw)) return List.of(raw);
        List<String> vals = new ArrayList<>();
        for (String part : raw.split(",\\s*")) {
            String t = part.trim();
            if (!t.isEmpty()) vals.add(t);
        }
        return vals;
    }

    private static Object parseNumberOrString(String val) {
        try {
            if (!val.contains(".") && !val.contains("e") && !val.contains("E")) return Long.parseLong(val);
            return Double.parseDouble(val);
        } catch (NumberFormatException ignored) {
            /* 非标准数字回退原字符串 */
            return val;
        }
    }

    private static void addUnique(List<String> list, String value) {
        if (value != null && !value.isEmpty() && !list.contains(value)) list.add(value);
    }

    private static List<String> extractOptions(Object raw) {
        List<String> opts = new ArrayList<>();
        for (Object o : MiniJson.asArr(raw)) {
            if (o instanceof String s && !s.trim().isEmpty()) {
                opts.add(s.trim());
            } else if (o instanceof Map<?, ?>) {
                String lbl = PermCardStateHelper.firstStr(MiniJson.asObj(o), "label", "value", "id").trim();
                if (!lbl.isEmpty()) opts.add(lbl);
            } else if (o instanceof Number || o instanceof Boolean) {
                opts.add(String.valueOf(o));
            }
        }
        return opts;
    }

    private static String readDefaultValue(Map<String, Object> m, String primary, String fallback) {
        Object v = m.get(primary);
        if (v == null) v = m.get(fallback);
        return v == null ? "" : String.valueOf(v);
    }

    private static FieldType parseFieldType(String raw) {
        String s = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (s) {
            case "multiline", "textarea" -> FieldType.MULTILINE;
            case "single_select", "select", "enum" -> FieldType.SINGLE_SELECT;
            case "multi_select", "multiselect" -> FieldType.MULTI_SELECT;
            case "boolean", "bool" -> FieldType.BOOLEAN;
            case "number", "integer", "float" -> FieldType.NUMBER;
            default -> FieldType.TEXT;
        };
    }
}
