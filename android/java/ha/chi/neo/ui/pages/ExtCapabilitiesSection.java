package ha.chi.neo.ui.pages;

import android.content.Context;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.CapsModels;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.net.NativePagesClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.List;

/** 扩展页「工具」权限状态与「子代理」清单分区（<= 450 行）。 */
final class ExtCapabilitiesSection {
    private static final int MP = ExtPageHelper.MP, WC = ExtPageHelper.WC;

    private final ExtPageView page;
    private final LinearLayout toolsRoot, agentsRoot;
    private final PageShellKit.BannerView errBanner;
    private final PageShellKit.SectionHeader toolsHeader, agentsHeader;
    private final PageShellKit.CardList toolsList, agentsList;

    private CapsModels.CapsData capsData;
    private CapsModels.PermState permState = CapsModels.PermState.DEFAULT;
    private String capsErr = "";
    private int seq;

    ExtCapabilitiesSection(Context ctx, NativeTheme t, ExtPageView page) {
        this.page = page;

        toolsRoot = ExtPageHelper.vBox(ctx);
        errBanner = new PageShellKit.BannerView(ctx, t, "warn", "");
        errBanner.setVisibility(View.GONE);
        toolsHeader = new PageShellKit.SectionHeader(ctx, t, "ic_hammer", t.tokens.toolColor, "", "");
        toolsList = new PageShellKit.CardList(ctx, t);
        toolsRoot.addView(toolsHeader);
        toolsRoot.addView(errBanner, ExtPageHelper.llp(MP, WC, 0, 0, 0, t.dp(10)));
        toolsRoot.addView(toolsList, new LinearLayout.LayoutParams(MP, WC));

        agentsRoot = ExtPageHelper.vBox(ctx);
        agentsHeader = new PageShellKit.SectionHeader(ctx, t, "ic_tool_agent", t.accent, "", null);
        agentsList = new PageShellKit.CardList(ctx, t);
        agentsRoot.addView(agentsHeader);
        agentsRoot.addView(agentsList, new LinearLayout.LayoutParams(MP, WC));

        syncStaticCopy();
        render();
    }

    LinearLayout toolsRoot() { return toolsRoot; }
    LinearLayout agentsRoot() { return agentsRoot; }
    int toolsCount() { return capsData != null ? capsData.tools().size() : -1; }
    int agentsCount() { return capsData != null ? capsData.agents().size() : -1; }
    void onLeave() { seq++; }

    void onStreamEvent(NativeStreamEvent event) {
        if (!page.visible || page.destroyed || event == null) return;
        if (event instanceof NativeStreamEvent.CapsUpdated || event instanceof NativeStreamEvent.PermModeChanged) {
            load();
        }
    }

    void onLanguageChanged() {
        syncStaticCopy();
        render();
    }

    void applyTheme(NativeTheme t) {
        errBanner.applyTheme(t);
        toolsHeader.setIcon("ic_hammer", t.tokens.toolColor);
        toolsHeader.applyTheme(t);
        toolsList.applyTheme(t);
        agentsHeader.setIcon("ic_tool_agent", t.accent);
        agentsHeader.applyTheme(t);
        agentsList.applyTheme(t);
        render();
    }

    private void syncStaticCopy() {
        toolsHeader.setTitle(NativeTheme.t("工具"));
        toolsHeader.setAction(NativeTheme.t("权限设置"), () -> {
            if (page.host != null) page.host.openSettings("claude");
        });
        agentsHeader.setTitle(NativeTheme.t("子代理"));
        agentsHeader.setSubtitle(NativeTheme.t("内置子代理（另可在插件或自定义配置中扩展）"));
    }

    void load() {
        if (!page.visible || page.destroyed) return;
        final int mySeq = ++seq;
        page.runIo(() -> {
            NativePagesClient.CapsPermBundle bundle = NativePagesClient.fetchCapabilitiesAndPerm(page.appCtx);
            NativePagesClient.CapsResult cr = bundle.caps();
            NativePagesClient.PermStateResult pr = bundle.perm();
            page.postUi(() -> {
                if (mySeq != seq || !page.visible) return;
                if (cr.ok() && cr.data() != null) {
                    capsData = cr.data();
                    capsErr = "";
                } else {
                    capsErr = cr.error() == null || cr.error().isEmpty() ? "?" : cr.error();
                }
                permState = CapsModels.mergePermState(capsData, pr.ok() ? pr.permState() : null);
                render();
                page.syncSummaryAndChrome();
            });
        }, null);
    }

    void render() {
        NativeTheme t = page.theme;
        Context ctx = page.getContext();
        renderBanner(t);
        String modeLabel = NativeTheme.t(CapsModels.modeLabelKey(permState.permissionMode()));
        int ruleCnt = permState.rules().totalCount();
        toolsHeader.setSubtitle(ruleCnt > 0
            ? NativeTheme.f("权限模式：{0} · 规则 {1} 条", modeLabel, ruleCnt)
            : NativeTheme.f("权限模式：{0}", modeLabel));

        CapsModels.CapsData data = capsData != null ? capsData : CapsModels.CapsData.EMPTY;
        renderTools(ctx, t, data.tools());
        renderAgents(ctx, t, data.agents());
    }

    private void renderBanner(NativeTheme t) {
        if (capsErr.isEmpty()) {
            errBanner.setVisibility(View.GONE);
            return;
        }
        boolean firstFail = capsData == null;
        errBanner.setVisibility(View.VISIBLE);
        errBanner.setBanner(firstFail ? "err" : "warn", firstFail
            ? NativeTheme.f("能力清单读取失败：{0}", capsErr)
            : NativeTheme.f("刷新失败，显示的是上次读到的清单：{0}", capsErr));
        errBanner.setAction(UiCopy.retry(), this::load);
    }

    private void renderTools(Context ctx, NativeTheme t, List<String> tools) {
        toolsList.clearRows();
        if (tools.isEmpty()) {
            ExtPageHelper.addNoticeRow(toolsList, ctx, t,
                NativeTheme.t("（暂无数据，先发一条消息即可从 CLI 获取）"));
            return;
        }
        for (String tool : tools) {
            String perm = CapsModels.toolPerm(tool, permState);
            String kind = "allow".equals(perm) ? "ok"
                : ("deny".equals(perm) ? "err" : ("rule".equals(perm) ? "acc" : "neutral"));
            String label = NativeTheme.t("allow".equals(perm) ? "允许"
                : ("deny".equals(perm) ? "拒绝" : ("rule".equals(perm) ? "按规则" : "询问")));
            toolsList.addRow(makeMonoRow(ctx, t, tool, new PageShellKit.StatusPill(ctx, t, kind, label, false)));
        }
    }

    private void renderAgents(Context ctx, NativeTheme t, List<String> agents) {
        agentsList.clearRows();
        if (agents.isEmpty()) {
            ExtPageHelper.addNoticeRow(agentsList, ctx, t,
                NativeTheme.t("（暂无数据，先发一条消息即可从 CLI 获取）"));
            return;
        }
        for (String agent : agents) {
            agentsList.addRow(makeMonoRow(ctx, t, agent, null));
        }
    }

    private static View makeMonoRow(Context ctx, NativeTheme t, String text, View trailing) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBaselineAligned(false);
        row.setPadding(0, t.dp(10), 0, t.dp(10));
        TextView tv = new TextView(ctx);
        tv.setIncludeFontPadding(false);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(13f));
        tv.setTypeface(t.monoTypeface);
        tv.setTextColor(t.fg);
        tv.setMaxLines(2);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setText(text);
        row.addView(tv, new LinearLayout.LayoutParams(0, WC, 1f));
        if (trailing != null) row.addView(trailing, ExtPageHelper.llp(WC, WC, t.dp(8), 0, 0, 0));
        return row;
    }
}
