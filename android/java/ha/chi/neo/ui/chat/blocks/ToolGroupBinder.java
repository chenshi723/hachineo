package ha.chi.neo.ui.chat.blocks;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.chat.contract.BlockActionSink;
import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.chat.contract.BlockBinder;
import ha.chi.neo.ui.chat.contract.BlockHostCallbacks;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.ToolEntry;
import ha.chi.neo.ui.model.ToolGroupBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ToggleTriangleDrawable;
import ha.chi.neo.ui.widgets.AgentsMiniStripView;
import ha.chi.neo.ui.widgets.BlockShellFrame;
import ha.chi.neo.ui.widgets.ToolGroupHeadHelper;
import ha.chi.neo.ui.widgets.ToolStepViewHelper;

import java.util.List;
import java.util.Objects;

/** 折叠工具/思考步骤组独立绑定器（支持单步解包 .tgroup.single、平级 .tg-head / .tg-body / .agc）。 */
public final class ToolGroupBinder implements BlockBinder<ToolGroupBlock, LinearLayout> {
    private static final class StyleState {
        final LinearLayout headCard, bodyBox;
        final View chevron;
        final TextView title, summary, statusView, thinkBody;
        final BlockShellFrame.CollapsibleContent bodyCollapse = new BlockShellFrame.CollapsibleContent();
        final GradientDrawable headBg = new GradientDrawable();
        final ToolGroupHeadHelper.LeftLineDrawable bodyLineBg = new ToolGroupHeadHelper.LeftLineDrawable();
        final ToggleTriangleDrawable chevronBg = new ToggleTriangleDrawable();
        final ToolStepViewHelper.StepPoolState stepPool = new ToolStepViewHelper.StepPoolState();
        NativeTheme headerTheme;
        String lastStatus;
        NativeTheme lastTheme;
        List<ToolEntry> lastItems;
        String lastCwd = "";
        boolean lastSingleMode;
        BlockHostCallbacks callbacks;
        BlockActionSink actionSink;
        String blockId = "";
        String msgId = "";
        boolean standaloneThink;
        boolean styleThinkMode;
        AgentsMiniStripView agentsStrip;
        String lastTitle = "";
        String lastSummary = "";
        String lastBoundBlockId = "";
        boolean expandedInit;
        boolean lastExpanded;
        final ToolStepViewHelper.StepExpandState stepExpandState = new ToolStepViewHelper.StepExpandState() {
            @Override public boolean isExpanded(String entryId) {
                return callbacks != null && callbacks.isToolStepExpanded(entryId);
            }
            @Override public void setExpanded(String entryId, boolean expanded) {
                if (callbacks != null) callbacks.setToolStepExpanded(entryId, expanded);
            }
        };

        StyleState(
            LinearLayout headCard, View chevron, TextView title, TextView summary,
            TextView statusView, LinearLayout bodyBox, TextView thinkBody
        ) {
            this.headCard = headCard; this.chevron = chevron; this.title = title; this.summary = summary;
            this.statusView = statusView; this.bodyBox = bodyBox; this.thinkBody = thinkBody;
        }
    }

    private NativeTheme theme;
    private boolean virtualizeExpandedSteps;

    public ToolGroupBinder(NativeTheme theme) { this.theme = theme; }
    public void setTheme(NativeTheme theme) { this.theme = theme; }
    public void setVirtualizeExpandedSteps(boolean enabled) { this.virtualizeExpandedSteps = enabled; }

    /** 纯 JVM 可测工具组展示模式（独立思考行 / 单步解包无组头 / 可折叠多步卡片组）。 */
    public enum GroupDisplayMode {
        THINK_ONLY,
        SINGLE_UNWRAP,
        COLLAPSIBLE_GROUP
    }

    public static GroupDisplayMode resolveGroupDisplayMode(ToolGroupBlock tg) {
        if (isStandaloneThinking(tg)) return GroupDisplayMode.THINK_ONLY;
        if (isSingleToolUnwrap(tg)) return GroupDisplayMode.SINGLE_UNWRAP;
        return GroupDisplayMode.COLLAPSIBLE_GROUP;
    }

    /** 纯 JVM 可测可逆折叠判定：仅非虚拟化展开的多步组或单步解包才展开行内步骤体 bodyBox。 */
    public static boolean shouldCollapseInlineBody(
        GroupDisplayMode mode, boolean expanded, boolean virtualizeExpandedSteps, boolean hasItems
    ) {
        if (mode == GroupDisplayMode.SINGLE_UNWRAP) return false;
        if (mode == GroupDisplayMode.THINK_ONLY) return true;
        return !expanded || virtualizeExpandedSteps || !hasItems;
    }

    public static boolean isThinkKind(String kind) {
        return ToolGroupHeadHelper.isThinkKind(kind);
    }

    public static boolean isStandaloneThinking(ToolGroupBlock block) {
        return ToolGroupHeadHelper.isStandaloneThinking(block);
    }

    public static boolean isSingleToolUnwrap(ToolGroupBlock block) {
        return ToolGroupHeadHelper.isSingleToolUnwrap(block);
    }

    public static String formatGroupTitle(ToolGroupBlock block) {
        return ToolGroupHeadHelper.formatGroupTitle(block);
    }

    public static String formatGroupSummary(ToolGroupBlock block) {
        return ToolGroupHeadHelper.formatGroupSummary(block);
    }

    public static String formatGroupSummary(ToolGroupBlock block, boolean expanded, String cwd) {
        return ToolGroupHeadHelper.formatGroupSummary(block, expanded, cwd);
    }

    @Override
    public LinearLayout createContentView(Context ctx) {
        LinearLayout outer = new LinearLayout(ctx);
        outer.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(theme.dp(14), theme.dp(5), theme.dp(14), theme.dp(5));
        outer.setLayoutParams(lp);

        LinearLayout headCard = new LinearLayout(ctx);
        headCard.setOrientation(LinearLayout.HORIZONTAL);
        headCard.setBaselineAligned(false);
        headCard.setGravity(Gravity.CENTER_VERTICAL);
        headCard.setMinimumHeight(0);
        headCard.setPadding(theme.dp(10), theme.dp(6), theme.dp(10), theme.dp(6));
        outer.addView(headCard, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        View chevron = new View(ctx);
        int chevSz = theme.dp(ToggleTriangleDrawable.BOX_DP);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(chevSz, chevSz);
        clp.setMarginEnd(theme.dp(8));
        headCard.addView(chevron, clp);

        TextView title = new TextView(ctx);
        title.setIncludeFontPadding(false);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
        title.setTypeface(theme.uiBoldTypeface);
        headCard.addView(title);

        TextView summary = new TextView(ctx);
        summary.setIncludeFontPadding(false);
        summary.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
        summary.setTypeface(theme.uiTypeface);
        summary.setMaxLines(1);
        summary.setEllipsize(TextUtils.TruncateAt.END);
        summary.setPadding(theme.dp(8), 0, theme.dp(8), 0);
        headCard.addView(summary, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView status = new TextView(ctx);
        status.setIncludeFontPadding(false);
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
        status.setTypeface(theme.uiTypeface);
        status.setMaxLines(1);
        headCard.addView(status);

        LinearLayout bodyBox = new LinearLayout(ctx);
        bodyBox.setOrientation(LinearLayout.VERTICAL);
        bodyBox.setPadding(theme.dp(8), 0, 0, 0);
        bodyBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.setMarginStart(theme.dp(12));
        blp.topMargin = theme.dp(4);
        outer.addView(bodyBox, blp);

        TextView thinkBody = new TextView(ctx);
        thinkBody.setIncludeFontPadding(false);
        thinkBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
        thinkBody.setTypeface(theme.uiTypeface);
        thinkBody.setPadding(0, theme.dp(2), 0, theme.dp(8));
        thinkBody.setVisibility(View.GONE);
        outer.addView(thinkBody, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        StyleState state = new StyleState(headCard, chevron, title, summary, status, bodyBox, thinkBody);
        chevron.setBackground(state.chevronBg);
        bodyBox.setBackground(state.bodyLineBg);
        View.OnLongClickListener lc = v -> {
            if (state.callbacks != null) state.callbacks.onLongPressMessage(state.msgId);
            return true;
        };
        outer.setOnLongClickListener(lc);
        headCard.setOnLongClickListener(lc);
        thinkBody.setOnLongClickListener(lc);
        outer.setTag(state);
        return outer;
    }

    private AgentsMiniStripView ensureAgentsStrip(LinearLayout outer, StyleState state) {
        if (state.agentsStrip != null) return state.agentsStrip;
        AgentsMiniStripView agentsStrip = new AgentsMiniStripView(outer.getContext(), theme);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        alp.topMargin = theme.dp(6);
        outer.addView(agentsStrip, alp);
        state.agentsStrip = agentsStrip;
        return agentsStrip;
    }

    @Override
    public void bind(LinearLayout outer, ToolGroupBlock block, BlockBindContext ctx) {
        if (!(outer.getTag() instanceof StyleState state)) {
            throw new IllegalStateException("ToolGroupBinder missing StyleState");
        }
        LinearLayout headCard = state.headCard;
        View chevron = state.chevron;
        TextView title = state.title;
        TextView summary = state.summary;
        TextView statusView = state.statusView;
        LinearLayout bodyBox = state.bodyBox;
        TextView thinkBody = state.thinkBody;

        state.callbacks = ctx.callbacks();
        state.actionSink = ctx.actionSink();
        state.blockId = block.blockId();
        state.msgId = block.msgId();
        GroupDisplayMode mode = resolveGroupDisplayMode(block);
        boolean isThinkOnly = mode == GroupDisplayMode.THINK_ONLY;
        boolean isSingleUnwrap = mode == GroupDisplayMode.SINGLE_UNWRAP;
        state.standaloneThink = isThinkOnly;

        boolean themeChanged = state.headerTheme != theme || state.styleThinkMode != isThinkOnly;
        if (themeChanged) {
            state.styleThinkMode = isThinkOnly;
            if (outer.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp) {
                int ml = theme.dp(isThinkOnly ? 16 : 14);
                int mt = theme.dp(isThinkOnly ? 8 : 5);
                int mr = theme.dp(isThinkOnly ? 16 : 14);
                int mb = theme.dp(isThinkOnly ? 8 : 5);
                if (mlp.leftMargin != ml || mlp.topMargin != mt || mlp.rightMargin != mr || mlp.bottomMargin != mb) {
                    mlp.setMargins(ml, mt, mr, mb);
                    outer.setLayoutParams(mlp);
                }
            }
            ToolGroupHeadHelper.applyHeadTheme(
                headCard, state.chevronBg, title, summary, statusView, thinkBody,
                state.headBg, state.bodyLineBg, theme, isThinkOnly
            );
            if (chevron.getLayoutParams() instanceof LinearLayout.LayoutParams clp) {
                int me = theme.dp(isThinkOnly ? 6 : 8);
                if (clp.getMarginEnd() != me) {
                    clp.setMarginEnd(me);
                    chevron.setLayoutParams(clp);
                }
            }
            outer.setBackground(null);
            headCard.setBackground(isThinkOnly ? null : state.headBg);
        }
        state.headerTheme = theme;

        if (isThinkOnly) {
            ToolGroupHeadHelper.applySpinningIcon(statusView, false, theme.fgMuted, theme);
            state.lastStatus = null;
            ToolStepViewHelper.stopSpinners(state.stepPool);
            if (headCard.getVisibility() != View.VISIBLE) headCard.setVisibility(View.VISIBLE);
            ToolEntry te = block.items().get(0);
            String entryKey = !te.id().isEmpty() ? te.id() : block.blockId();
            String nextTitle = NativeTheme.t("思考过程");
            if (!nextTitle.equals(state.lastTitle)) { state.lastTitle = nextTitle; title.setText(nextTitle); }
            String sum = te.summary();
            if (!sum.equals(state.lastSummary)) { state.lastSummary = sum; summary.setText(sum); }
            boolean open = ctx.callbacks() != null && ctx.callbacks().isToolStepExpanded(entryKey);
            state.expandedInit = false;
            state.lastExpanded = false;
            state.lastBoundBlockId = block.blockId();
            state.chevronBg.setExpanded(open);
            state.bodyCollapse.sync(bodyBox, shouldCollapseInlineBody(mode, false, virtualizeExpandedSteps, !block.items().isEmpty()));
            String txt = !te.outputPreview().isEmpty() ? te.outputPreview() : te.summary();
            thinkBody.setText(txt);
            thinkBody.setVisibility(open && !txt.isEmpty() ? View.VISIBLE : View.GONE);
            headCard.setOnClickListener(v -> {
                boolean next = thinkBody.getVisibility() != View.VISIBLE;
                if (state.callbacks != null) state.callbacks.setToolStepExpanded(entryKey, next);
                state.chevronBg.setExpanded(next);
                thinkBody.setVisibility(next && !txt.isEmpty() ? View.VISIBLE : View.GONE);
            });
            if (state.agentsStrip != null) state.agentsStrip.bind(List.of(), theme, null);
            return;
        }

        headCard.setOnClickListener(v -> {
            if (state.callbacks != null) state.callbacks.onToggleToolGroup(state.blockId);
        });
        thinkBody.setVisibility(View.GONE);

        boolean collapseInlineBody;
        if (isSingleUnwrap) {
            ToolGroupHeadHelper.applySpinningIcon(statusView, false, theme.fgMuted, theme);
            state.lastStatus = null;
            if (headCard.getVisibility() != View.GONE) headCard.setVisibility(View.GONE);
            collapseInlineBody = shouldCollapseInlineBody(mode, false, virtualizeExpandedSteps, !block.items().isEmpty());
            state.bodyCollapse.sync(bodyBox, collapseInlineBody);
            applyBodyGuide(bodyBox, state.bodyLineBg, false);
            state.expandedInit = false;
            state.lastExpanded = false;
        } else {
            if (headCard.getVisibility() != View.VISIBLE) headCard.setVisibility(View.VISIBLE);
            String status = ToolGroupHeadHelper.effectiveGroupStatus(block);
            if (themeChanged || !status.equals(state.lastStatus)) {
                state.lastStatus = status;
                ToolGroupHeadHelper.bindStatusView(statusView, status, theme);
            }
            // 虚拟行和组头来自同一份已提交的差分，避免卡片一时消失或重复出现。
            boolean expanded = virtualizeExpandedSteps || ctx.callbacks() == null
                ? block.expanded() : ctx.callbacks().isToolGroupExpanded(block.blockId());
            String nextTitle = formatGroupTitle(block);
            if (!nextTitle.equals(state.lastTitle)) { state.lastTitle = nextTitle; title.setText(nextTitle); }
            String nextSummary = formatGroupSummary(block, expanded, ctx.cwd());
            if (!nextSummary.equals(state.lastSummary)) { state.lastSummary = nextSummary; summary.setText(nextSummary); }
            boolean sameBlock = block.blockId().equals(state.lastBoundBlockId);
            boolean virtExpanded = virtualizeExpandedSteps && expanded && !block.items().isEmpty();
            collapseInlineBody = shouldCollapseInlineBody(mode, expanded, virtualizeExpandedSteps, !block.items().isEmpty());
            if (!state.expandedInit || !sameBlock || state.lastExpanded != expanded) {
                state.expandedInit = true;
                state.lastExpanded = expanded;
                state.lastBoundBlockId = block.blockId();
                state.chevronBg.setExpanded(expanded);
            }
            state.bodyCollapse.sync(bodyBox, collapseInlineBody);
            if (!collapseInlineBody) applyBodyGuide(bodyBox, state.bodyLineBg, true);
            if (outer.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp) {
                int wantBot = virtExpanded ? 0 : theme.dp(5);
                if (mlp.bottomMargin != wantBot) {
                    mlp.bottomMargin = wantBot;
                    outer.setLayoutParams(mlp);
                }
            }
        }

        // 展开时由最后一个虚拟行承载子代理卡；收起或单步解包时跟随组头。
        boolean agentsAfterSteps = virtualizeExpandedSteps && state.lastExpanded && !isSingleUnwrap && !block.items().isEmpty();
        List<DrawerModels.AgentRecord> matchedAgents = !agentsAfterSteps && ctx.callbacks() != null && !block.items().isEmpty()
            ? ctx.callbacks().getAgentsForToolIds(block.toolIds()) : List.of();
        if (!matchedAgents.isEmpty() || state.agentsStrip != null) {
            AgentsMiniStripView strip = !matchedAgents.isEmpty() ? ensureAgentsStrip(outer, state) : state.agentsStrip;
            boolean agExpanded = ctx.callbacks() != null && ctx.callbacks().isAgentsStripExpanded(block.blockId());
            strip.bind(matchedAgents, theme, agExpanded,
                next -> { if (state.callbacks != null) state.callbacks.setAgentsStripExpanded(state.blockId, next); },
                (toolId, agentName) -> {
                    if (state.actionSink != null) state.actionSink.onBlockAction("agent_open", state.blockId, toolId + "|" + agentName);
                },
                url -> {
                    if (state.callbacks != null && url != null && !url.isEmpty()) state.callbacks.onLinkClick(url);
                });
        }

        if (collapseInlineBody) {
            ToolStepViewHelper.stopSpinners(state.stepPool);
            if (ToolStepViewHelper.trimPool(bodyBox, state.stepPool, 4)) {
                state.lastItems = null;
            }
            return;
        }
        List<ToolEntry> items = block.items();
        String cwd = ctx.cwd();
        if (state.lastTheme == theme && items.equals(state.lastItems)
            && Objects.equals(state.lastCwd, cwd) && state.lastSingleMode == isSingleUnwrap) {
            return;
        }

        ToolStepViewHelper.bindStepRows(
            outer.getContext(), bodyBox, state.stepPool, block.blockId(), items, theme, state.stepExpandState,
            null,
            null,
            cwd,
            url -> {
                if (state.callbacks != null && url != null && !url.isEmpty()) state.callbacks.onLinkClick(url);
            }
        );
        state.lastTheme = theme;
        state.lastItems = items;
        state.lastCwd = cwd;
        state.lastSingleMode = isSingleUnwrap;
    }

    private void applyBodyGuide(LinearLayout bodyBox, ToolGroupHeadHelper.LeftLineDrawable lineBg, boolean showGuide) {
        if (showGuide) {
            if (bodyBox.getBackground() != lineBg) bodyBox.setBackground(lineBg);
            bodyBox.setPadding(theme.dp(8), 0, 0, 0);
            if (bodyBox.getLayoutParams() instanceof LinearLayout.LayoutParams blp) {
                int ms = theme.dp(12), tm = theme.dp(6);
                if (blp.getMarginStart() != ms || blp.topMargin != tm) {
                    blp.setMarginStart(ms);
                    blp.topMargin = tm;
                    bodyBox.setLayoutParams(blp);
                }
            }
        } else {
            if (bodyBox.getBackground() != null) bodyBox.setBackground(null);
            bodyBox.setPadding(0, 0, 0, 0);
            if (bodyBox.getLayoutParams() instanceof LinearLayout.LayoutParams blp) {
                if (blp.getMarginStart() != 0 || blp.topMargin != 0) {
                    blp.setMarginStart(0);
                    blp.topMargin = 0;
                    bodyBox.setLayoutParams(blp);
                }
            }
        }
    }

    @Override
    public void bindPayload(LinearLayout outer, ToolGroupBlock block, List<Object> payloads, BlockBindContext ctx) {
        if (BlockBindContext.isSelectionOnlyPayload(payloads)) return;
        bind(outer, block, ctx);
    }

    @Override
    public void unbind(LinearLayout outer) {
        if (!(outer.getTag() instanceof StyleState state)) return;
        ToolGroupHeadHelper.applySpinningIcon(state.statusView, false, 0, null);
        ToolStepViewHelper.stopSpinners(state.stepPool);
        ToolStepViewHelper.trimPool(state.bodyBox, state.stepPool, 4);
        if (state.agentsStrip != null) state.agentsStrip.bind(List.of(), theme, null);
        state.callbacks = null;
        state.actionSink = null;
        state.lastItems = null;
        state.lastStatus = null;
    }
}
