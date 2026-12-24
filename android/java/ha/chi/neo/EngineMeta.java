package ha.chi.neo;

import java.util.Locale;

/**
 * 不可变引擎元信息（区分 HachiNeo / AGY 与 Codnexture / Codex 变体能力边界）。
 * 优先读取显式 engine 字段（待 AppConfig.APP_ENGINE 合入后自动接管），缺失时按包名与应用名推断。
 */
public record EngineMeta(String engine, String appPkg, String appLabel, int port) {
    public static final String ENGINE_AGY = "agy";
    public static final String ENGINE_CODEX = "codex";
    public static final int DEFAULT_PORT = 9893;

    public EngineMeta {
        appPkg = safeTrim(appPkg);
        appLabel = safeTrim(appLabel);
        engine = resolveEngine(engine, appPkg, appLabel);
        port = port > 0 && port <= 65535 ? port : DEFAULT_PORT;
    }

    /** 根据显式配置构造引擎元信息；engine 为空时按包名与应用名推断。 */
    public static EngineMeta fromConfig(String pkg, int port, String label, String engine) {
        return new EngineMeta(engine, pkg, label, port);
    }

    /** 读取当前构建期 AppConfig 构造元信息。 */
    public static EngineMeta current() {
        return fromConfig(AppConfig.APP_PKG, AppConfig.PORT, AppConfig.APP_LABEL, AppConfig.APP_ENGINE);
    }

    public static boolean currentIsCodex() { return current().isCodex(); }

    public static String currentAppLabel() {
        EngineMeta m = current();
        if (!m.appLabel.isEmpty()) return m.appLabel;
        return m.isCodex() ? "Codnexture" : "HachiNeo";
    }

    public static String currentEngineDisplayName() {
        return current().isCodex() ? "Codex" : "Antigravity";
    }

    public static String currentCliLabel() {
        return current().isCodex() ? "Codex CLI" : "Antigravity CLI";
    }

    public static String currentSlug() {
        return current().isCodex() ? "codnexture" : "hachineo";
    }

    /** 显式全限定组件名（绝不用 pkg + "/.MainActivity" 简写，防 ha.chi.codnexture 展开为不存在类）。 */
    public static String mainActivityComponent(String pkg) {
        String p = safeTrim(pkg);
        if (p.isEmpty()) p = AppConfig.APP_PKG;
        return p + "/ha.chi.neo.MainActivity";
    }

    public static String gatewayServiceComponent(String pkg) {
        String p = safeTrim(pkg);
        if (p.isEmpty()) p = AppConfig.APP_PKG;
        return p + "/ha.chi.neo.GatewayService";
    }

    public static boolean isKnownCompanionPkg(String pkg) {
        String p = safeTrim(pkg);
        return "ha.chi.neo".equals(p) || "ha.chi.codnexture".equals(p);
    }

    public boolean isCodex() {
        return ENGINE_CODEX.equals(engine);
    }

    public boolean isAgy() {
        return ENGINE_AGY.equals(engine);
    }

    /** Codex 变体支持 ChatGPT Device Code 无回调端口登录。 */
    public boolean supportsDeviceCodeLogin() {
        return isCodex();
    }

    /** Codex 变体支持本地 /v1/responses <-> /v1/chat/completions 兼容代理。 */
    public boolean supportsResponsesProxy() {
        return isCodex();
    }

    /** 根据显式引擎标识或包名/标签推断规范化引擎名（仅返回 "codex" 或 "agy"）。 */
    public static String resolveEngine(String explicitEngine, String pkg, String label) {
        String norm = normalizeExplicit(explicitEngine);
        if (!norm.isEmpty()) return norm;
        String pkgLower = safeTrim(pkg).toLowerCase(Locale.ROOT);
        if (pkgLower.contains("codex") || pkgLower.contains("codnexture")) {
            return ENGINE_CODEX;
        }
        String labelLower = safeTrim(label).toLowerCase(Locale.ROOT);
        if (labelLower.contains("codnexture") || labelLower.contains("codex")) {
            return ENGINE_CODEX;
        }
        return ENGINE_AGY;
    }

    private static String normalizeExplicit(String raw) {
        String s = safeTrim(raw).toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return "";
        if ("codex".equals(s) || "codnexture".equals(s) || "codex-app-server".equals(s)) {
            return ENGINE_CODEX;
        }
        if ("agy".equals(s) || "antigravity".equals(s) || "hachineo".equals(s)) {
            return ENGINE_AGY;
        }
        return "";
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }
}
