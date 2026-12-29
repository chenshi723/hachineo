package ha.chi.neo.ui.composer;

import android.content.Context;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.List;

/**
 * ComposerModelSheet 辅助逻辑：默认摘要格式化、模型副标题拼接、行高预算与随选态更新。
 */
final class ComposerModelSheetHelper {
    private ComposerModelSheetHelper() {}

    static int computeListMaxHeightPx(NativeTheme theme, int availH, int capH) {
        int sixtyTwoPct = Math.round(availH * 0.62f);
        int innerAvail = Math.max(theme.dp(180), capH - theme.dp(205));
        return Math.max(theme.dp(180), Math.min(sixtyTwoPct, innerAvail));
    }

    static String resolveProviderLabel(ComposerModels.ProviderBrief p) {
        if (p == null) return "";
        boolean zh = NativeHostBridge.lang().startsWith("zh");
        if (!zh && !p.labelEn().isEmpty()) return p.labelEn();
        return !p.label().isEmpty() ? p.label() : (!p.labelEn().isEmpty() ? p.labelEn() : p.id());
    }

    static String globalDefaultSummary(ComposerModels.SessionModelInfo curInfo, ComposerModels.ModelsCatalog cat) {
        String provId = curInfo != null && !curInfo.inheritedProvider().isEmpty()
            ? curInfo.inheritedProvider()
            : (cat != null ? cat.provider() : "");
        String provLbl = provId;
        if (cat != null) {
            for (ComposerModels.ProviderBrief p : cat.providers()) {
                if (p.id().equals(provId)) {
                    String resolved = resolveProviderLabel(p);
                    if (!resolved.isEmpty()) provLbl = resolved;
                    break;
                }
            }
        }
        String model = curInfo != null && !curInfo.inheritedModel().isEmpty()
            ? curInfo.inheritedModel()
            : (cat != null ? cat.defaultModel() : "");
        if (model.isEmpty()) model = UiCopy.defaultLabel();
        String eff = curInfo != null && !curInfo.inheritedEffort().isEmpty()
            ? curInfo.inheritedEffort()
            : (cat != null ? cat.effort() : "");
        StringBuilder sb = new StringBuilder(provLbl);
        if (!model.isEmpty()) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(model);
        }
        if (!eff.isEmpty()) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(eff);
        }
        return sb.toString();
    }

    static TextView makeFollowHintView(
        Context ctx, NativeTheme theme, ComposerModels.SessionModelInfo curInfo, ComposerModels.ModelsCatalog cat
    ) {
        String summary = globalDefaultSummary(curInfo, cat);
        TextView tv = ComposerPopups.makeUiText(
            ctx, theme, NativeTheme.f("跟随默认：{0}", summary), 11.5f, theme.tokens.fg3Decor, false);
        tv.setPadding(theme.dp(2), theme.dp(2), theme.dp(2), theme.dp(2));
        return tv;
    }

    static String formatItemMeta(ComposerModels.ModelItem m) {
        if (m == null) return "";
        StringBuilder sub = new StringBuilder();
        if (!m.name().isEmpty() && !m.name().equals(m.id())) sub.append(m.name());
        if (m.configured()) {
            if (sub.length() > 0) sub.append(" · ");
            sub.append(NativeTheme.t("已配置"));
        }
        if (m.contextWindow() > 0) {
            if (sub.length() > 0) sub.append(" · ");
            sub.append(Math.round(m.contextWindow() / 1024.0)).append("k");
        }
        return sub.toString();
    }

    static boolean shouldShowProviderHint(List<ComposerModels.ProviderBrief> usable, String browseProv) {
        if (usable == null || browseProv == null || browseProv.isEmpty()) return false;
        for (ComposerModels.ProviderBrief p : usable) {
            if (browseProv.equals(p.id())) {
                return "key".equals(p.keyMode());
            }
        }
        return false;
    }

    static ComposerModels.SessionModelInfo withEffortUpdated(
        ComposerModels.SessionModelInfo curInfo, ComposerModels.ModelsCatalog cat, String effort
    ) {
        ComposerModels.SessionModelInfo base = curInfo != null ? curInfo : ComposerModels.SessionModelInfo.EMPTY;
        String prov = !base.provider().isEmpty() ? base.provider() : (cat != null ? cat.provider() : "");
        String inhProv = !base.inheritedProvider().isEmpty() ? base.inheritedProvider() : prov;
        String inhModel = !base.inheritedModel().isEmpty() ? base.inheritedModel() : (cat != null ? cat.defaultModel() : "");
        String inhEff = !base.inheritedEffort().isEmpty() ? base.inheritedEffort() : (cat != null ? cat.effort() : "");
        String effRun = (effort == null || effort.isEmpty()) ? inhEff : effort;
        return new ComposerModels.SessionModelInfo(
            prov, base.model(), base.defaultModel(), effort == null ? "" : effort, effRun,
            true, inhProv, inhModel, inhEff
        );
    }
}
