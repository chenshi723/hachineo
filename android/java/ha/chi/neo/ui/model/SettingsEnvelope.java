package ha.chi.neo.ui.model;

import java.util.Map;

/**
 * 纯 JVM 设置、用量与页面网关响应根对象校验与端点契约判定（零 android.* / org.json.*）。
 * 显式区分「必需 JSON 对象根」（拒绝数组、null、标量）、「可选子对象」与各端点成功/失败响应契约：
 * - 不把普通业务提示 {@code message} 单独视为错误；
 * - 显式拦截 2xx 带 {@code error}、{@code ok:false}、缺必要字段及补算部分失败；
 * - 保留 409 冲突详情与服务端业务提示文案。
 */
public final class SettingsEnvelope {
    private SettingsEnvelope() {}

    /**
     * 端点响应成功/失败契约分类（单处真相源）。
     * 各客户端按端点声明契约与必需字段，不依赖全局默认 ok=true 猜测。
     */
    public enum ResponseContract {
        /** 2xx JSON 对象；{@code ok:false} 或非空 {@code error} 即失败；允许省略 {@code ok}。 */
        OBJECT_NO_ERROR(false, false, true),
        /** 2xx JSON 对象；必须显式 {@code ok:true} 且 {@code error} 为空。 */
        EXPLICIT_OK(true, false, true),
        /** 允许 2xx 空体成功；非空时为 JSON 对象且 {@code ok!=false} 且 {@code error} 为空。 */
        OP_ALLOW_EMPTY(false, true, true),
        /** 2xx JSON 对象；拦截 {@code ok:false} 与缺必需标志键的裸错误包，允许正常状态载荷携带诊断型 {@code error}。 */
        DIAGNOSTIC_PAYLOAD(false, false, false),
        /** 2xx JSON 对象；必须显式 {@code ok:true}，允许成功态携带诊断型 {@code error}（如上次检查超时）。 */
        EXPLICIT_OK_ALLOW_DIAG_ERROR(true, false, false);

        public final boolean requireExplicitOk;
        public final boolean allowEmptyBody;
        public final boolean rejectTopError;

        ResponseContract(boolean requireExplicitOk, boolean allowEmptyBody, boolean rejectTopError) {
            this.requireExplicitOk = requireExplicitOk;
            this.allowEmptyBody = allowEmptyBody;
            this.rejectTopError = rejectTopError;
        }
    }

    /** 端点响应通用判定结果（保留 statusCode、解析后的根对象、业务提示 message、错误码 errorCode 与可读错误 error）。 */
    public record EnvelopeVerdict(
        boolean ok, int statusCode, Map<String, Object> root,
        String message, String errorCode, String error
    ) {
        public boolean isConflict() { return statusCode == 409 || "busy".equals(errorCode); }
    }

    /** /api/usage/import 专用判定结果（拦截 aborted / commitFailed / capacityBlocked / bootstrapFailed / brain 失败）。 */
    public record UsageImportVerdict(
        boolean ok, int statusCode, int files, long prompts, boolean aborted,
        String message, String errorCode, String error
    ) {
        public boolean isConflict() { return statusCode == 409 || "busy".equals(errorCode); }
    }

    /** 按端点契约与全部必需键评估 200 响应体。 */
    public static EnvelopeVerdict evaluate(String body, ResponseContract contract, String... requiredKeys) {
        return evaluate(body, 200, "", contract, requiredKeys);
    }

    /** 按端点契约、HTTP 状态码与全部必需键评估响应体（保留 409 与业务提示 message）。 */
    public static EnvelopeVerdict evaluate(
        String body, int statusCode, String fallbackErr, ResponseContract contract, String... requiredKeys
    ) {
        return evaluateInternal(body, statusCode, fallbackErr, contract, requiredKeys, false);
    }

    /** 按端点契约、HTTP 状态码评估响应体，并要求至少包含 {@code anyOfKeys} 中的一个键。 */
    public static EnvelopeVerdict evaluateAnyKey(
        String body, int statusCode, String fallbackErr, ResponseContract contract, String... anyOfKeys
    ) {
        return evaluateInternal(body, statusCode, fallbackErr, contract, anyOfKeys, true);
    }

    private static EnvelopeVerdict evaluateInternal(
        String body, int statusCode, String fallbackErr, ResponseContract contract, String[] keys, boolean anyKey
    ) {
        ResponseContract c = contract == null ? ResponseContract.OBJECT_NO_ERROR : contract;
        boolean httpOk = statusCode >= 200 && statusCode < 300;
        String fb = UiBlock.safe(fallbackErr);
        boolean hasKeyReq = keys != null && keys.length > 0;
        if (body == null || body.isEmpty()) {
            if (httpOk && c.allowEmptyBody && !hasKeyReq) {
                return new EnvelopeVerdict(true, statusCode, Map.of(), "", "", "");
            }
            return new EnvelopeVerdict(false, statusCode, null, "", "", fb.isEmpty() ? "empty response" : fb);
        }
        Map<String, Object> root;
        try {
            root = requireObjectRoot(body, "invalid json object");
        } catch (Exception e) {
            String parseMsg = e.getMessage() == null || e.getMessage().isEmpty() ? "parse error" : e.getMessage();
            return new EnvelopeVerdict(false, statusCode, null, "", "", !fb.isEmpty() ? fb : parseMsg);
        }
        String msg = MiniJson.str(root, "message", "");
        String errCode = MiniJson.str(root, "error", "");
        String errText = firstNonEmpty(msg, errCode, fb);
        if (!httpOk) {
            return new EnvelopeVerdict(false, statusCode, root, msg, errCode, errText);
        }
        boolean okExplicitFail = c.requireExplicitOk
            ? !MiniJson.bool(root, "ok", false)
            : (root.containsKey("ok") && !MiniJson.bool(root, "ok", false));
        if (okExplicitFail || (c.rejectTopError && !errCode.isEmpty())) {
            return new EnvelopeVerdict(false, statusCode, root, msg, errCode, errText);
        }
        if (hasKeyReq) {
            if (anyKey) {
                boolean matched = false;
                for (String k : keys) {
                    if (k != null && root.containsKey(k)) { matched = true; break; }
                }
                if (!matched) {
                    return new EnvelopeVerdict(false, statusCode, root, msg, errCode,
                        errText.isEmpty() ? "missing required payload" : errText);
                }
            } else {
                for (String k : keys) {
                    if (k != null && !root.containsKey(k)) {
                        return new EnvelopeVerdict(false, statusCode, root, msg, errCode,
                            errText.isEmpty() ? ("missing required field: " + k) : errText);
                    }
                }
            }
        }
        return new EnvelopeVerdict(true, statusCode, root, msg, errCode, "");
    }

    /**
     * 评估 POST /api/usage/import 响应：
     * - 必须为 2xx JSON 对象且显式 {@code ok:true}、顶层 {@code error} 为空；
     * - 顶层或内层 {@code brain} 任一出现 {@code aborted}/{@code commitFailed}/{@code capacityBlocked}/{@code bootstrapFailed}/{@code ok:false}/非空 {@code error} 均判失败；
     * - 成功态携带普通业务提示 {@code message} 不视为错误。
     */
    public static UsageImportVerdict evaluateUsageImport(String body, int statusCode, String fallbackErr) {
        boolean httpOk = statusCode >= 200 && statusCode < 300;
        String fb = UiBlock.safe(fallbackErr);
        if (body == null || body.isEmpty()) {
            return new UsageImportVerdict(false, statusCode, 0, 0L, false, "", "", fb.isEmpty() ? "empty response" : fb);
        }
        Map<String, Object> m;
        try {
            m = requireObjectRoot(body, "invalid import object");
        } catch (Exception e) {
            String pe = e.getMessage() == null || e.getMessage().isEmpty() ? "parse error" : e.getMessage();
            return new UsageImportVerdict(false, statusCode, 0, 0L, false, "", "", !fb.isEmpty() ? fb : pe);
        }
        int files = Math.max(0, MiniJson.numInt(m, "files", 0));
        long prompts = Math.max(0L, MiniJson.numLong(m, "prompts", 0L));
        Map<String, Object> brain = m.get("brain") instanceof Map<?, ?> ? MiniJson.asObj(m.get("brain")) : null;
        boolean aborted = MiniJson.bool(m, "aborted", false) || (brain != null && MiniJson.bool(brain, "aborted", false));
        boolean commitFail = MiniJson.bool(m, "commitFailed", false) || (brain != null && MiniJson.bool(brain, "commitFailed", false));
        boolean capBlocked = MiniJson.bool(m, "capacityBlocked", false) || (brain != null && MiniJson.bool(brain, "capacityBlocked", false));
        boolean bootFail = MiniJson.bool(m, "bootstrapFailed", false) || (brain != null && MiniJson.bool(brain, "bootstrapFailed", false));
        String topErr = MiniJson.str(m, "error", "");
        String topMsg = MiniJson.str(m, "message", "");
        String brainErr = brain == null ? "" : MiniJson.str(brain, "error", "");
        String brainMsg = brain == null ? "" : MiniJson.str(brain, "message", "");
        boolean brainFailed = brain != null
            && ((brain.containsKey("ok") && !MiniJson.bool(brain, "ok", false)) || !brainErr.isEmpty());
        boolean ok = httpOk && MiniJson.bool(m, "ok", false) && topErr.isEmpty()
            && !aborted && !commitFail && !capBlocked && !bootFail && !brainFailed;
        String inferredCode = aborted ? "aborted"
            : (capBlocked ? "capacity_blocked" : (commitFail ? "commit_failed" : (bootFail ? "bootstrap_failed" : "")));
        String errCode = firstNonEmpty(topErr, brainErr, inferredCode);
        String errText = ok ? "" : firstNonEmpty(topMsg, topErr, brainMsg, brainErr, inferredCode, fb);
        return new UsageImportVerdict(ok, statusCode, files, prompts, aborted, topMsg, errCode, errText);
    }

    private static String firstNonEmpty(String... vals) {
        for (String v : vals) {
            if (v != null && !v.isEmpty()) return v;
        }
        return "";
    }

    /**
     * 单次解析 JSON 并要求顶层根值必须为 JSON 对象（Map）；
     * 若为数组、null、标量或畸形 JSON，抛出 {@link IllegalArgumentException}。
     */
    public static Map<String, Object> requireObjectRoot(String json, String errMsg) {
        Object raw = MiniJson.parse(json);
        if (!(raw instanceof Map<?, ?>)) {
            throw new IllegalArgumentException(
                errMsg != null && !errMsg.isEmpty() ? errMsg : "invalid json object");
        }
        return MiniJson.asObj(raw);
    }

    public static Map<String, Object> requireObjectRoot(String json) {
        return requireObjectRoot(json, "invalid json object");
    }

    /** 将可选子对象或外部 Map 规范为非空 Map（null 或非 Map 退空 Map）。 */
    public static Map<String, Object> optionalObject(Object raw) {
        return MiniJson.asObj(raw);
    }

    /**
     * 解析设置载体：若顶层存在对象类型的 {@code settings} 子对象则优先取之，
     * 否则回落到顶层扁平对象（兼容新嵌套与旧扁平响应，及 {@code settings: null} 容错）。
     */
    public static Map<String, Object> settingsPayload(Map<String, Object> root) {
        Map<String, Object> safeRoot = optionalObject(root);
        Object nested = safeRoot.get("settings");
        return nested instanceof Map<?, ?> ? MiniJson.asObj(nested) : safeRoot;
    }

    /** 仅提取显式嵌套的 {@code settings} 子对象；缺失、null 或非对象时返回 {@code null}。 */
    public static Map<String, Object> optionalNestedSettings(Map<String, Object> root) {
        if (root == null) return null;
        Object nested = root.get("settings");
        return nested instanceof Map<?, ?> ? MiniJson.asObj(nested) : null;
    }

    /** 判断扁平响应根对象是否直接携带提供方设置字段（含 {@code hiddenModels} 旧别名）。 */
    public static boolean hasFlatProviderSettings(Map<String, Object> root) {
        if (root == null || root.isEmpty()) return false;
        return root.containsKey("model") || root.containsKey("effort") || root.containsKey("titleModel")
            || root.containsKey("autoCompactWindow") || root.containsKey("hiddenProviders")
            || root.containsKey("hiddenModels");
    }

    /** 读取隐藏提供方列表原始值：优先 {@code hiddenProviders}，回退旧别名 {@code hiddenModels}。 */
    public static Object hiddenProvidersRaw(Map<String, Object> m) {
        if (m == null) return null;
        return m.containsKey("hiddenProviders") ? m.get("hiddenProviders") : m.get("hiddenModels");
    }

    /** 判断响应对象是否显式报错（{@code ok == false} 或非空 {@code error}）。 */
    public static boolean isErrorObject(Map<String, Object> m) {
        if (m == null) return false;
        return (m.containsKey("ok") && !MiniJson.bool(m, "ok", false))
            || !MiniJson.str(m, "error", "").isEmpty();
    }

    /** 提取优先 {@code message}、次选 {@code error} 的原始错误文案。 */
    public static String rawMessageOrError(Map<String, Object> m) {
        if (m == null) return "";
        String msg = MiniJson.str(m, "message", "");
        return msg.isEmpty() ? MiniJson.str(m, "error", "") : msg;
    }
}
