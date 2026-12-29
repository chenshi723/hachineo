package ha.chi.neo.ui.theme;

import ha.chi.neo.ui.model.SessionTitleHelper;

/**
 * 原生会话标题去噪本地化桥（供抽屉、会话管理页与聊天顶栏共用）。
 * 所有中文词条保持静态字面量，便于 i18n/scan.mjs 自动校对中英词典。
 */
public final class UiSessionTitles {
    private UiSessionTitles() {}

    public static String displayTitle(String rawTitle) {
        return SessionTitleHelper.denoiseTitle(rawTitle, UiSessionTitles::trLabel);
    }

    private static String trLabel(String zh) {
        if (zh == null) return "";
        return switch (zh) {
            case "图片附件" -> NativeTheme.t("图片附件");
            case "视频附件" -> NativeTheme.t("视频附件");
            case "音频附件" -> NativeTheme.t("音频附件");
            case "文件附件" -> NativeTheme.t("文件附件");
            case "图片" -> NativeTheme.t("图片");
            case "视频" -> NativeTheme.t("视频");
            case "音频" -> NativeTheme.t("音频");
            case "文件" -> NativeTheme.t("文件");
            default -> zh;
        };
    }
}
