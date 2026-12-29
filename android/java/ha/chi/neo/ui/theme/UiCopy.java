package ha.chi.neo.ui.theme;

/**
 * 原生 UI 高频公共文案单一入口（统一走 {@link NativeTheme#t}/{@link NativeTheme#f}，
 * 保持与 android/assets/i18n/java-en.json 及 i18n/scan.mjs 双向强校验一致）。
 */
public final class UiCopy {
    private UiCopy() {}

    // ── 通用动作按钮 ──────────────────────────────────────────────────────
    public static String cancel() { return NativeTheme.t("取消"); }
    public static String close() { return NativeTheme.t("关闭"); }
    public static String confirm() { return NativeTheme.t("确定"); }
    public static String delete() { return NativeTheme.t("删除"); }
    public static String save() { return NativeTheme.t("保存"); }
    public static String copy() { return NativeTheme.t("复制"); }
    public static String refresh() { return NativeTheme.t("刷新"); }
    public static String share() { return NativeTheme.t("分享"); }
    public static String done() { return NativeTheme.t("完成"); }
    public static String cont() { return NativeTheme.t("继续"); }
    public static String retry() { return NativeTheme.t("重试"); }
    public static String open() { return NativeTheme.t("打开"); }
    public static String clear() { return NativeTheme.t("清空"); }
    public static String allow() { return NativeTheme.t("允许"); }
    public static String defaultLabel() { return NativeTheme.t("默认"); }
    public static String enable() { return NativeTheme.t("启用"); }
    public static String disable() { return NativeTheme.t("停用"); }
    public static String install() { return NativeTheme.t("安装"); }
    public static String uninstall() { return NativeTheme.t("卸载"); }
    public static String readOnly() { return NativeTheme.t("只读"); }

    // ── 通用状态与错误提示 ────────────────────────────────────────────────
    public static String loading() { return NativeTheme.t("加载中…"); }
    public static String reading() { return NativeTheme.t("读取中…"); }
    public static String saved() { return NativeTheme.t("已保存"); }
    public static String copied() { return NativeTheme.t("已复制"); }
    public static String copied(String label) {
        String clean = label == null ? "" : label.trim();
        return clean.isEmpty() ? copied() : NativeTheme.f("已复制 {0}", clean);
    }
    public static String cancelled() { return NativeTheme.t("已取消"); }
    public static String failed() { return NativeTheme.t("失败"); }
    public static String opFailed() { return NativeTheme.t("操作失败"); }
    public static String readFailed() { return NativeTheme.t("读取失败"); }
    public static String saveFailed() { return NativeTheme.t("保存失败"); }
    public static String unknownError() { return NativeTheme.t("未知错误"); }

    public static String failed(Object reason) { return NativeTheme.f("失败：{0}", safe(reason)); }
    public static String opFailed(Object reason) { return NativeTheme.f("操作失败：{0}", safe(reason)); }
    public static String loadFailed(Object reason) { return NativeTheme.f("加载失败：{0}", safe(reason)); }
    public static String saveFailed(Object reason) { return NativeTheme.f("保存失败：{0}", safe(reason)); }
    public static String deleteFailed(Object reason) { return NativeTheme.f("删除失败：{0}", safe(reason)); }

    // ── 主导航与常用页面标题 ──────────────────────────────────────────────
    public static String navSessions() { return NativeTheme.t("对话"); }
    public static String navProjects() { return NativeTheme.t("项目"); }
    public static String navBookmarks() { return NativeTheme.t("书签"); }
    public static String navExt() { return NativeTheme.t("扩展"); }
    public static String navUsage() { return NativeTheme.t("用量"); }
    public static String navTrash() { return NativeTheme.t("回收站"); }
    public static String navSettings() { return NativeTheme.t("设置"); }

    /** 按页面 ID 解析主导航 / 顶栏标题（抽屉导航、中栏宿主与账户菜单共用单一真相源）。 */
    public static String navPageTitle(String pageId) {
        if (pageId == null) return "";
        return switch (pageId) {
            case "sessions" -> navSessions();
            case "projects" -> navProjects();
            case "bookmarks" -> navBookmarks();
            case "ext" -> navExt();
            case "usage" -> navUsage();
            case "trash" -> navTrash();
            case "settings" -> navSettings();
            default -> pageId;
        };
    }

    // ── 纯 JVM 额度模型文案本地化（供 QuotaPopover / DetailDialog / ContextBar 共用） ─
    public static String localizeQuotaAccountLabel(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        return switch (raw) {
            case "ChatGPT 账户登录 (Codex)" -> NativeTheme.t("ChatGPT 账户登录 (Codex)");
            case "Google Antigravity 订阅登录" -> NativeTheme.t("Google Antigravity 订阅登录");
            default -> raw;
        };
    }

    public static String localizeQuotaBucketLabel(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        if ("5 小时".equals(raw)) return NativeTheme.t("5 小时");
        if ("每周".equals(raw)) return NativeTheme.t("每周");
        if (raw.endsWith(" · 5 小时")) return raw.substring(0, raw.length() - 7) + " · " + NativeTheme.t("5 小时");
        if (raw.endsWith(" · 每周")) return raw.substring(0, raw.length() - 5) + " · " + NativeTheme.t("每周");
        if (raw.startsWith("每周 · ")) return NativeTheme.t("每周") + " · " + raw.substring(5);
        return raw;
    }

    public static String localizeQuotaSummary(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String out = raw;
        if (out.startsWith("AI Credits 剩余：")) {
            return NativeTheme.f("AI Credits 剩余：{0}", out.substring("AI Credits 剩余：".length()));
        }
        if (out.startsWith("本机账本 · 今日 ")) {
            int idx = out.indexOf(" · 累计 ");
            if (idx > "本机账本 · 今日 ".length() && out.endsWith(" tokens")) {
                String td = out.substring("本机账本 · 今日 ".length(), idx);
                String all = out.substring(idx + " · 累计 ".length(), out.length() - " tokens".length());
                return NativeTheme.f("本机账本 · 今日 {0} · 累计 {1} tokens", td, all);
            }
        }
        if (out.startsWith("本机账本 ") && out.endsWith(" tokens")) {
            String inner = out.substring("本机账本 ".length(), out.length() - " tokens".length());
            return NativeTheme.f("本机账本 {0} tokens", localizeQuotaSummary(inner));
        }
        if (out.startsWith("额度 ")) return NativeTheme.f("额度 {0}", out.substring(3));
        if (out.startsWith("余额 ")) return NativeTheme.f("余额 {0}", out.substring(3));
        if (out.startsWith("今日 ")) return NativeTheme.f("今日 {0}", out.substring(3));
        if (out.startsWith("累计 ")) return NativeTheme.f("累计 {0}", out.substring(3));
        out = out.replace("5 小时 ", NativeTheme.t("5 小时") + " ")
            .replace("每周 ", NativeTheme.t("每周") + " ");
        return out;
    }

    private static String safe(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
